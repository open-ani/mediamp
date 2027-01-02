/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * Use of this source code is governed by the Apache License version 2 license, which can be found at the following link.
 *
 * https://github.com/open-ani/mediamp/blob/main/LICENSE
 */

package org.openani.mediamp.mpv

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.openani.mediamp.AbstractMediampPlayer
import org.openani.mediamp.InternalForInheritanceMediampApi
import org.openani.mediamp.InternalMediampApi
import org.openani.mediamp.OpenResult
import org.openani.mediamp.PlaybackErrorCode
import org.openani.mediamp.PlaybackException
import org.openani.mediamp.PlaybackSessionHandle
import org.openani.mediamp.TransportSnapshot
import org.openani.mediamp.features.AudioLevelController
import org.openani.mediamp.features.Buffering
import org.openani.mediamp.features.NetworkStats
import org.openani.mediamp.features.FramePreview
import org.openani.mediamp.features.MediaMetadata
import org.openani.mediamp.features.PlaybackSpeed
import org.openani.mediamp.features.PlayerFeatures
import org.openani.mediamp.features.Screenshots
import org.openani.mediamp.features.VideoAspectRatio
import org.openani.mediamp.features.buildPlayerFeatures
import org.openani.mediamp.internal.Arch
import org.openani.mediamp.internal.IO_
import org.openani.mediamp.internal.Platform
import org.openani.mediamp.internal.currentPlatform
import org.openani.mediamp.metadata.MediaProperties
import org.openani.mediamp.mpv.internal.AsyncClosingFramePreview
import org.openani.mediamp.mpv.internal.MPV_END_FILE_REASON_EOF
import org.openani.mediamp.mpv.internal.MPV_END_FILE_REASON_ERROR
import org.openani.mediamp.mpv.internal.MpvSessionAdapter
import org.openani.mediamp.mpv.internal.MpvTransportCommands
import org.openani.mediamp.mpv.internal.mpvErrorToPlaybackException
import org.openani.mediamp.mpv.internal.runNativeTeardownSequence
import org.openani.mediamp.source.MediaData
import org.openani.mediamp.source.SeekableInputMediaData
import org.openani.mediamp.source.UriMediaData
import kotlin.concurrent.thread
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTimedValue

private const val SEEKABLE_INPUT_LOAD_TARGET_PREFIX = "mediamp://seekble_input_media/"

/** How long [JvmMpvMediampPlayer.closeImpl] waits for the frame preview's teardown before its own. */
private val FRAME_PREVIEW_TEARDOWN_TIMEOUT = 10.seconds

private fun buildSeekableInputLoadTarget(data: SeekableInputMediaData): String {
    return SEEKABLE_INPUT_LOAD_TARGET_PREFIX + data.uri
}

/**
 * Sets the video decoding options shared by the player and the frame preview decoder.
 */
internal fun configureVideoDecoding(handle: MPVHandle) {
    handle.option("hwdec", "auto")
    if (currentPlatform().let { it is Platform.Windows && it.arch == Arch.AARCH64 }) {
        // TODO: restore multi-threaded hwdec once FFmpeg fixes the race this works
        // around: dxva2/d3d11va hwaccels attach the decoder interface ref to
        // frame->buf[1] in end_frame, and FFmpeg frame threading copies that frame
        // concurrently (update_thread_context DPB copy). The AVBufferRef publication
        // is unfenced, so on ARM64's weak memory model the copy can observe the
        // pointer before the ref contents, yielding a blank ref and crashing
        // av_buffer_replace (NULL AVBuffer->refcount). x86 TSO hides this.
        handle.option("hwdec-threads", "1")
    }
    handle.option("hwdec-codecs", "h264,hevc,mpeg4,mpeg2video,vp8,vp9,av1")
    // FFmpeg 8 removed the native AV1 software decoder: the remaining "av1" decoder
    // is a hwaccel-only shim (upstream registers it after the external decoders with
    // "hwaccel hooks only, so prefer external decoders"). Software AV1 therefore goes
    // through libdav1d, which is statically linked into our desktop FFmpeg builds.
    // State the preference explicitly so decoder selection does not silently depend
    // on FFmpeg's registration order; harmless on runtimes without libdav1d, and the
    // hwdec path is unaffected (it binds hwaccels to the native "av1" decoder).
    handle.option("vd", "libdav1d")
    // workaround for <https://github.com/mpv-player/mpv/issues/14651>
    handle.option("vd-lavc-film-grain", "cpu")
}

/**
 * The shared JVM (desktop + Android) mpv backend.
 *
 * All state transitions are owned by [AbstractMediampPlayer] (the single-writer machine of
 * `docs/playback-state-v2.md`); this class only implements the backend SPI and reports native
 * facts through the per-session [PlaybackSessionHandle]:
 *
 * - The Ready point of an open is `MPV_EVENT_FILE_LOADED`; `loadfile` is issued during
 *   [openImpl] with the requested `pause` level and start position applied natively first,
 *   so a bad source fails inside `setMediaData` (spec §3 — v1's defer-loadfile-to-resume is
 *   abolished).
 * - Transport levels (`pause`, `paused-for-cache`) are reported level-triggered, plus a
 *   read-after-command report once the `pause` writes of [playImpl]/[pauseImpl] have been
 *   applied (spec §5). The writes run off the machine thread, see [MpvTransportCommands].
 * - `eof-reached` rising edge is the Ended fact; the keep-open auto-pause it entails is part
 *   of that fact and never reported as a transport change.
 * - Machine-issued seeks are completed by the `MPV_EVENT_SEEK` → `MPV_EVENT_PLAYBACK_RESTART`
 *   pair with latest-generation attribution (see [MpvSessionAdapter]): a restart with no
 *   machine-attributable `SEEK` before it — the initial-load restart, or the open's own
 *   `start=` positioning — completes nothing. A synchronously rejected `seek` command
 *   synthesizes its completion so the seek gate can never wedge.
 * - `END_FILE` events are attributed by playlist entry id: a queued `END_FILE` of a
 *   previously unloaded file (episode switch) cannot fail or end the session that
 *   replaced it.
 *
 * Capability notes (spec §6): mpv cannot measure data starvation while user-paused
 * (`paused-for-cache` does not engage at pause) — the `paused-stall` capability is degraded;
 * `isStalled` is authoritative only while the native transport is playing. On Linux and Windows the
 * render context needs an attached surface: a file opened before it exists plays with `vo=null`
 * and gets its video output when the surface attaches (see [ensureRenderContextForLoad]).
 *
 * @param configureOptions optional hook invoked once during construction, after Mediamp's
 *   default mpv options are set and right before `mpv_initialize`, so options set here win and
 *   options that can only be set before initialization are still accepted. Use
 *   [MPVHandle.option] to customize the native player, e.g. buffering:
 *   ```
 *   configureOptions = { handle ->
 *       handle.option("demuxer-max-bytes", "${256 * 1024 * 1024}")
 *       handle.option("cache-secs", "120")
 *   }
 *   ```
 *   Do not call [MPVHandle.initialize] or [MPVHandle.close] here. Mediamp relies on its
 *   render/output options (`vo`, `gpu-context`) and re-applies `idle`/`keep-open` after
 *   initialization; overriding the former may break video output.
 */
@kotlin.OptIn(InternalMediampApi::class, InternalForInheritanceMediampApi::class)
abstract class JvmMpvMediampPlayer(
    context: Any,
    parentCoroutineContext: CoroutineContext,
    mainDispatcher: CoroutineDispatcher = Dispatchers.Main,
    private val configureOptions: ((MPVHandle) -> Unit)? = null,
) : AbstractMediampPlayer(
    parentCoroutineContext = parentCoroutineContext,
    mainDispatcher = mainDispatcher,
) {
    internal val handle by lazy { MPVHandle(context) }

    override val impl: Any get() = handle

    /**
     * The active media session as seen by the persistent event listener; `null` while no
     * session is bound. Written on the machine thread, read from the mpv event thread.
     */
    @Volatile
    private var sessionAdapter: MpvSessionAdapter? = null

    /**
     * The highest playlist entry id observed so far (mpv ids are monotonically increasing).
     * Written only on the mpv event thread; read on the machine thread at [openImpl] to seed
     * the new session's stale-`END_FILE` ceiling (see [MpvSessionAdapter.isStaleEndFile]).
     */
    @Volatile
    private var maxSeenPlaylistEntryId = 0L

    /**
     * Set once [closeImpl] starts native teardown: the event listener stops dispatching and
     * late per-session resource closers must not touch the handle (the native destructor
     * closes all stream_cb registrations itself).
     */
    @Volatile
    private var nativeTeardownStarted = false

    /**
     * Parent of the per-session await jobs passed to [SeekableInputMediaData.createInput]
     * in [openImpl]. Cancelled first thing in [closeImpl]: a read still blocked in an await
     * context holds the native stream lock, which the stream close inside `handle.destroy()`
     * needs — the read must be unblocked before native teardown can join mpv's threads.
     */
    private val inputAwaitParent = SupervisorJob(parentCoroutineContext[Job])

    /**
     * Runs [restoreDeferredVideoOutput] on the machine thread, ordered with [openImpl]:
     * [renderContextBecameReady] is called from UI and render threads.
     */
    private val videoOutputScope =
        CoroutineScope(SupervisorJob(parentCoroutineContext[Job]) + mainDispatcher)

    /**
     * The configured `vo` that `vo=null` replaces while the render context does not exist, or
     * `null` when the configured output is in place. Machine-thread confined.
     */
    private var deferredVideoOutput: String? = null

    /**
     * Where the blocking `pause` writes run: one task at a time, in dispatch order. Tests
     * substitute a slow one to hold a write in flight.
     */
    internal open val transportCommandDispatcher: CoroutineDispatcher
        get() = Dispatchers.IO_.limitedParallelism(1)

    // Lazy: reads the overridable dispatcher, which must not happen during construction.
    private val transportCommands by lazy {
        MpvTransportCommands(parentCoroutineContext[Job], transportCommandDispatcher) { paused ->
            handle.setPropertyBoolean("pause", paused)
        }
    }

    private val audioLevelController = MpvAudioLevelController(handle)
    private val buffering = MpvBuffering(state)
    private val networkStats = MpvNetworkStats()
    private val screenshots = MpvScreenshots { path -> takeScreenshotImpl(path) }
    private val videoAspectRatio = MpvVideoAspectRatio(handle)
    private val mediaMetadata = MpvMediaMetadata(handle)
    private val framePreview: FramePreview? = createMpvFramePreview(this, context, parentCoroutineContext)

    override val features: PlayerFeatures = buildPlayerFeatures {
        add(PlaybackSpeed.Key, machinePlaybackSpeed())
        add(AudioLevelController.Key, audioLevelController)
        add(Buffering.Key, buffering)
        add(NetworkStats.Key, networkStats)
        add(Screenshots.Key, screenshots)
        add(VideoAspectRatio.Key, videoAspectRatio)
        add(MediaMetadata, mediaMetadata)
        framePreview?.let { add(FramePreview.Key, it) }
    }

    private val eventListener = object : EventListener {
        private val debugProps = System.getProperty("mediamp.mpv.debug.props") != null
        private fun dbg(kind: String, name: String, value: Any?) {
            if (debugProps) System.err.println("[mpv-prop] $kind $name = $value (adapter=${sessionAdapter != null})")
        }

        override fun onPropertyChange(name: String) {
            if (nativeTeardownStarted) return
            dbg("none", name, null)
            when (name) {
                "track-list" -> mediaMetadata.refreshTracks()
                "chapter-list" -> mediaMetadata.refreshChapters()
                "video-params" -> refreshVideoSize()
            }
        }

        override fun onPropertyChange(name: String, value: Boolean) {
            if (nativeTeardownStarted) return
            dbg("bool", name, value)
            when (name) {
                "pause" -> {
                    val adapter = sessionAdapter ?: return
                    // The keep-open auto-pause at EOF is part of the Ended fact and must not
                    // be reported as a transport change (spec §5). eof-reached is read live
                    // because mpv may deliver this notification before the eof-reached one.
                    if (value && (adapter.eofReached || handle.getPropertyBoolean("eof-reached"))) return
                    reportTransportChange(adapter)
                }

                "demuxer-cache-idle" -> networkStats.onCacheIdle(value)

                "paused-for-cache" -> {
                    sessionAdapter?.let { reportTransportChange(it) }
                }

                "mute" -> audioLevelController.onMuteChanged(value)

                "eof-reached" -> {
                    val adapter = sessionAdapter ?: return
                    if (adapter.onEofReachedChanged(value)) {
                        adapter.session.notifyEnded()
                    }
                }
            }
        }

        override fun onPropertyChange(name: String, value: Long) {
            if (nativeTeardownStarted) return
            when (name) {
                "cache-buffering-state" -> buffering.bufferedPercentage.value = value.toInt().coerceIn(0, 100)
                "cache-speed" -> networkStats.onCacheSpeed(value)
            }
        }

        override fun onPropertyChange(name: String, value: Double) {
            if (nativeTeardownStarted) return
            dbg("double", name, value)
            when (name) {
                "time-pos" -> {
                    // Stale pre-seek reports are dropped by the machine's seek gating.
                    sessionAdapter?.session?.notifyPosition((value * 1000).toLong().coerceAtLeast(0L))
                }

                "demuxer-cache-time" -> {
                    buffering.bufferedPositionMillis.value = (value * 1000).toLong().coerceAtLeast(0L)
                }

                "duration" -> {
                    val adapter = sessionAdapter ?: return
                    adapter.lastDurationMillis = (value * 1000).toLong().takeIf { it > 0 } // unknown -> null
                    adapter.session.notifyProperties(adapter.mediaProperties())
                }

                "volume" -> audioLevelController.onVolumeChanged(value)
            }
        }

        override fun onPropertyChange(name: String, value: String) {
            if (nativeTeardownStarted) return
            when (name) {
                "media-title" -> {
                    val adapter = sessionAdapter ?: return
                    adapter.lastTitle = value
                    adapter.session.notifyProperties(adapter.mediaProperties())
                }
            }
        }

        override fun onEvent(event: Int) {
            if (nativeTeardownStarted) return
            val adapter = sessionAdapter ?: return
            when (event) {
                MPVEvent.FILE_LOADED -> {
                    readVideoSize(adapter)
                    adapter.onFileLoaded()
                    adapter.pendingOpen?.complete(Unit)
                }

                MPVEvent.SEEK -> adapter.onSeekEvent()

                MPVEvent.PLAYBACK_RESTART -> {
                    // Seek completion — but only when a machine-issued generation was
                    // stamped by a preceding MPV_EVENT_SEEK: mpv also fires
                    // playback-restart at initial file load and after the open's own
                    // `start=` positioning. mpv coalesces rapid seeks into one restart;
                    // the stamped generation is the latest issued at SEEK-processing time,
                    // closing every superseded generation at once (spec §5).
                    val generation = adapter.onPlaybackRestart()
                    if (generation != 0) {
                        adapter.session.notifySeekCompleted(
                            generation,
                            currentNativePositionMillis(),
                            liveTransportSnapshot(),
                        )
                    }
                }
            }
        }

        override fun onStartFile(playlistEntryId: Long) {
            if (nativeTeardownStarted) return
            if (playlistEntryId > maxSeenPlaylistEntryId) {
                maxSeenPlaylistEntryId = playlistEntryId
            }
            // Fallback binding for natives that could not resolve `playlist/0/id` in
            // openImpl; normally a no-op re-store of the same id.
            sessionAdapter?.bindEntryId(playlistEntryId)
        }

        override fun onEndFile(reason: Int, mpvError: Int, playlistEntryId: Long) {
            if (nativeTeardownStarted) return
            val adapter = sessionAdapter ?: return
            if (playlistEntryId > maxSeenPlaylistEntryId) {
                maxSeenPlaylistEntryId = playlistEntryId
            }
            // Entry-id attribution: a queued END_FILE of a previously unloaded file (e.g.
            // the END_FILE(STOP) that `stop` emits for the old episode) must not fail the
            // open, end, or error the session that replaced it.
            if (adapter.isStaleEndFile(playlistEntryId)) return
            when (reason) {
                MPV_END_FILE_REASON_ERROR -> {
                    val error = mpvErrorToPlaybackException(mpvError)
                    // Before FILE_LOADED this fails the open (setMediaData throws, spec §3);
                    // after it, it is an asynchronous mid-session failure.
                    if (adapter.pendingOpen?.completeExceptionally(error) != true) {
                        adapter.session.notifyError(error)
                    }
                }

                MPV_END_FILE_REASON_EOF -> {
                    // keep-open=always normally reports natural EOF via 'eof-reached'; this
                    // covers configurations where the file still unloads at EOF.
                    if (adapter.pendingOpen?.completeExceptionally(
                            PlaybackException(
                                PlaybackErrorCode.INTERNAL,
                                "mpv unloaded the file (EOF) before it finished opening",
                            ),
                        ) != true
                    ) {
                        adapter.session.notifyEnded()
                    }
                }

                else -> {
                    // STOP/QUIT/REDIRECT: mid-session these are machine-initiated (stop/close)
                    // and already handled; during an open the file can no longer reach
                    // FILE_LOADED, so fail the open. (When the machine itself cancelled the
                    // open, the awaiting coroutine is already cancelled and this is a no-op.)
                    adapter.pendingOpen?.completeExceptionally(
                        PlaybackException(
                            PlaybackErrorCode.INTERNAL,
                            "mpv unloaded the file before it finished opening (reason=$reason)",
                        ),
                    )
                }
            }
        }
    }

    internal open fun setRenderUpdateListener(listener: RenderUpdateListener?): Boolean {
        return handle.setRenderUpdateListener(listener)
    }

    /**
     * Writes the current video frame to [path] as an image. The default uses mpv's
     * screenshot command, which cannot convert hwdec frames on all builds; platform
     * subclasses may override with a native readback.
     */
    protected open suspend fun takeScreenshotImpl(path: String): Boolean {
        return handle.command("screenshot-to-file", path, "video")
    }

    init {
        // Resolve the native handle now: if its creation fails, nMake throws with nothing
        // to release. If any later configuration step fails (e.g. initialize() throwing),
        // close the handle so a failed construction never leaks the native mpv instance,
        // then rethrow for the caller to handle.
        val nativeHandle = handle
        try {
            configureNativeHandle(nativeHandle)
        } catch (e: Throwable) {
            nativeHandle.close()
            throw e
        }
    }

    private fun configureNativeHandle(handle: MPVHandle) {
        handle.setEventListener(eventListener)

        handle.option("config", "no")
        handle.option("profile", "fast")

        when (currentPlatform()) {
            is Platform.Android -> {
                handle.option("gpu-context", "android")
                handle.option("opengl-es", "yes")
                handle.option("ao", "audiotrack,opensles")
                handle.option("vo", "gpu-next")
            }

            is Platform.Windows -> {
                // The desktop render path drives either the libmpv D3D11 render API on
                // its own ID3D11Device (render_d3d11.cpp) or, when Compose renders with
                // Skiko's OpenGL backend, the OpenGL render API on a private offscreen
                // WGL context with CPU readback (render_opengl_win.cpp). gpu-context is
                // not used with vo=libmpv either way.
                handle.option("ao", "wasapi")
                handle.option("vo", "libmpv")
            }

            is Platform.MacOS -> {
                // The render API provides its own offscreen CGL context (render_macos.mm);
                // gpu-context is not used with vo=libmpv.
                handle.option("ao", "coreaudio")
                handle.option("vo", "libmpv")
                // https://github.com/open-ani/animeko/issues/3283
                // https://github.com/open-ani/animeko/issues/3285
                handle.option("audio-format", "float")
            }

            is Platform.Linux -> {
                // The desktop GLX bridge creates libmpv's OpenGL render context only after
                // Skiko exposes its live share context; ao is picked at playback time.
                handle.option("ao", "pulse,alsa")
                handle.option("vo", "libmpv")
            }

            else -> {}
        }

        when (currentPlatform()) {
            is Platform.Windows, is Platform.MacOS, is Platform.Linux -> {
                // The desktop render API draws into an 8-bit SDR texture; force the full
                // color-management path so HDR sources get tone-mapped instead of passed
                // through near-black (check_dumb_mode() never inspects the colorspace).
                // Keep target-prim/target-trc at "auto": it tone-maps HDR while passing
                // SDR through untouched. Do not set target-trc=srgb — that re-grades SDR
                // BT.1886 content to the sRGB curve, visibly darkening the whole picture
                // compared to other players.
                handle.option("gpu-dumb-mode", "no")
            }

            else -> {}
        }

        configureVideoDecoding(handle)
        handle.option("input-default-bindings", "no")
        handle.option("volume-max", "200")

        // Limit demuxer cache since the defaults are too high for mobile devices
        val cacheMegs = if (limitDemuxer()) 32 else 64
        handle.option("demuxer-max-bytes", "${cacheMegs * 1024 * 1024}")
        handle.option("demuxer-max-back-bytes", "${cacheMegs * 1024 * 1024}")

        // Last before initialize(), so user options win over the defaults above and
        // pre-initialization-only options can still be set.
        configureOptions?.invoke(handle)

        handle.initialize()

        handle.option("save-position-on-quit", "no")
        handle.option("force-window", "no")
        handle.option("idle", "yes")
        handle.option("keep-open", "always")

        handle.observeProperty("eof-reached", MPVFormat.MPV_FORMAT_FLAG)
        handle.observeProperty("time-pos", MPVFormat.MPV_FORMAT_DOUBLE)
        handle.observeProperty("duration", MPVFormat.MPV_FORMAT_DOUBLE)
        handle.observeProperty("pause", MPVFormat.MPV_FORMAT_FLAG)
        handle.observeProperty("paused-for-cache", MPVFormat.MPV_FORMAT_FLAG)
        handle.observeProperty("volume", MPVFormat.MPV_FORMAT_DOUBLE)
        handle.observeProperty("mute", MPVFormat.MPV_FORMAT_FLAG)
        handle.observeProperty("cache-buffering-state", MPVFormat.MPV_FORMAT_INT64)
        handle.observeProperty("demuxer-cache-time", MPVFormat.MPV_FORMAT_DOUBLE)
        handle.observeProperty("cache-speed", MPVFormat.MPV_FORMAT_INT64)
        handle.observeProperty("demuxer-cache-idle", MPVFormat.MPV_FORMAT_FLAG)
        handle.observeProperty("media-title", MPVFormat.MPV_FORMAT_STRING)
        handle.observeProperty("track-list", MPVFormat.MPV_FORMAT_NONE)
        handle.observeProperty("chapter-list", MPVFormat.MPV_FORMAT_NONE)
        handle.observeProperty("video-params", MPVFormat.MPV_FORMAT_NONE)
        handle.observeProperty("hwdec-current", MPVFormat.MPV_FORMAT_NONE)

    }

    @InternalMediampApi
    fun attachRenderSurface(surface: Any): Boolean {
        return attachSurface(handle.ptr, surface)
    }

    @InternalMediampApi
    fun detachRenderSurface(): Boolean {
        return detachSurface(handle.ptr)
    }

    /**
     * Whether the producer render context may exist for `loadfile` right now. Platform
     * subclasses whose render context is unavailable until an external render environment is
     * attached (Linux/GLX or Windows redrawer selection) return `false`; [openImpl] then loads
     * with `vo=null` until [renderContextBecameReady] (spec §6, `surface-independent-open`).
     */
    protected open fun ensureRenderContextForLoad(): Boolean = true

    /**
     * Environment-bound render backends reject render-environment replacement while a
     * playback session is active.
     */
    protected fun hasActivePlaybackSession(): Boolean = sessionAdapter != null

    /** Restores the video output of a file opened before the render context existed. Any thread. */
    protected fun renderContextBecameReady() {
        videoOutputScope.launch { restoreDeferredVideoOutput() }
    }

    /**
     * With `vo=libmpv`, `loadfile` before the render context exists disables the video track
     * for the whole file (spec §6), yet opening must not wait for a surface: audio-only players
     * never attach one. Such a file plays with `vo=null` instead. Machine thread.
     */
    private fun prepareVideoOutputForLoad() {
        if (ensureRenderContextForLoad()) {
            restoreDeferredVideoOutput()
            return
        }
        if (deferredVideoOutput != null) return
        val configured = handle.getPropertyString("vo") ?: return
        if (handle.setPropertyString("vo", "null")) {
            deferredVideoOutput = configured
            MPVLog.info(
                handle.ptr,
                "No render context before loadfile; using vo=null until a surface attaches.",
            )
        }
    }

    /** Machine thread. */
    private fun restoreDeferredVideoOutput() {
        val configured = deferredVideoOutput ?: return
        if (nativeTeardownStarted || !ensureRenderContextForLoad()) return
        // Changing `vo` under a loaded file makes mpv restart the decoder at the demuxer's
        // current position, mid-GOP: hardware decoding fails on the missing references and mpv
        // decodes the rest of the file in software. The video track is deselected around the
        // change instead; reselecting it refreshes the demuxer, so decoding restarts at a
        // keyframe. Writing back `options/vid` keeps the selection mode (`auto` or a track id).
        val videoTrack = handle.getPropertyString("options/vid")?.takeIf { it != "no" }
        if (videoTrack != null) handle.setPropertyString("vid", "no")
        val restored = handle.setPropertyString("vo", configured)
        if (videoTrack != null) handle.setPropertyString("vid", videoTrack)
        if (restored) {
            deferredVideoOutput = null
            MPVLog.info(handle.ptr, "Render context ready; restored vo=$configured.")
        }
    }

    // region SPI

    override suspend fun openImpl(
        data: MediaData,
        session: PlaybackSessionHandle,
        playWhenReady: Boolean,
        startPositionMillis: Long,
    ): OpenResult {
        // Linux/GLX and Windows cannot create the producer render context before the first
        // surface attach. The file then opens with vo=null; eager platforms (macOS Metal) and
        // headless modes load with the configured video output.
        prepareVideoOutputForLoad()

        buffering.reset()
        networkStats.reset()
        var sessionResources: AutoCloseable? = null
        val loadTarget: String = when (data) {
            is UriMediaData -> {
                networkStats.isNetworkMedia = isNetworkUri(data.uri)
                val headers = data.headers.toMutableMap()
                headers.remove("User-Agent")?.let { handle.option("user-agent", it) }
                headers.remove("Referer")?.let { handle.option("referrer", it) }
                val headerFields = headers.entries.joinToString(",") { (key, value) -> "$key: $value" }
                handle.option("http-header-fields", headerFields)
                data.uri
            }

            is SeekableInputMediaData -> {
                val target = buildSeekableInputLoadTarget(data)
                // The input's reads run on mpv demux threads for the whole session, and a
                // read that must wait for data (e.g. a torrent input awaiting an
                // undownloaded piece) blocks inside the await context passed here. This
                // open coroutine's own job completes right after the open, so it must not
                // be that context: every later wait would fail instantly with "Parent job
                // is Completed" and surface as a spurious EOF. Hand the input a
                // session-lifetime job instead.
                val awaitJob = SupervisorJob(inputAwaitParent)
                val input = try {
                    data.createInput(Dispatchers.IO_ + awaitJob)
                } catch (t: Throwable) {
                    awaitJob.cancel()
                    throw t
                }
                val registered = try {
                    handle.registerSeekableInput(input, target)
                } catch (t: Throwable) {
                    awaitJob.cancel()
                    input.close()
                    throw t
                }
                // The native registry owns (and closes) the SeekableInput. Once close()
                // started native teardown the registry is torn down wholesale and the
                // handle must not be touched anymore.
                sessionResources = AutoCloseable {
                    // Cancel before unregistering: a blocked read holds the native stream
                    // lock that the stream close behind unregistration waits for.
                    awaitJob.cancel()
                    if (!nativeTeardownStarted) {
                        runCatching { handle.unregisterSeekableInput(registered) }
                    }
                }
                registered
            }
        }

        val adapter = MpvSessionAdapter(
            session,
            openStartSeekExpected = startPositionMillis > 0,
            staleEntryIdCeiling = maxSeenPlaylistEntryId,
        )
        val opened = CompletableDeferred<Unit>()
        adapter.pendingOpen = opened
        try {
            // Apply the requested intent natively BEFORE loadfile (spec §5 open handoff):
            // the file starts in the requested transport state instead of being toggled
            // afterwards. Ordered after the commands still queued for the previous session.
            transportCommands.apply(paused = !playWhenReady)
            sessionAdapter = adapter

            // The start position is applied as part of the open itself (spec §3) — it is
            // not a seek and involves no seek generation. mpv clamps it into the file.
            val loaded = if (startPositionMillis > 0) {
                handle.command(
                    "loadfile", loadTarget, "replace", "-1",
                    "start=${formatSeconds(startPositionMillis / 1000.0)}",
                )
            } else {
                handle.command("loadfile", loadTarget, "replace")
            }
            if (!loaded) {
                throw PlaybackException(
                    PlaybackErrorCode.INTERNAL,
                    "mpv rejected the 'loadfile' command for $loadTarget",
                )
            }
            // The entry id of the just-loaded file, read synchronously (`loadfile ...
            // replace` leaves exactly this entry in the playlist): authoritative binding
            // for END_FILE attribution even before this session's START_FILE event is
            // delivered. 0 on failure -> the START_FILE fallback binds instead.
            adapter.bindEntryId(handle.getPropertyInt("playlist/0/id").toLong())

            // Ready point (spec §3): MPV_EVENT_FILE_LOADED — the source is accepted and
            // metadata is available. An END_FILE arriving first fails the open with a
            // mapped PlaybackException.
            opened.await()

            val durationMillis = (handle.getPropertyDouble("duration") * 1000).toLong().takeIf { it > 0 }
            val title = handle.getPropertyString("media-title")
            adapter.lastDurationMillis = durationMillis
            adapter.lastTitle = title
            readVideoSize(adapter)
            val atEnd = handle.getPropertyBoolean("eof-reached")
            if (atEnd) {
                // Already at EOF (start position at/beyond the end): this IS the Ended fact;
                // suppress the redundant rising-edge notification.
                adapter.eofReached = true
            }
            return OpenResult(
                sessionResources = sessionResources,
                initialSnapshot = liveTransportSnapshot(),
                atEnd = atEnd,
                initialProperties = adapter.mediaProperties(),
            )
        } catch (e: Throwable) {
            // Open failure or suspend-cancellation: unload whatever loadfile started and
            // release the adapter-owned per-session resources (the machine only owns them
            // once OpenResult is returned). The machine releases the MediaData itself.
            if (sessionAdapter === adapter) {
                sessionAdapter = null
            }
            runCatching { handle.command("stop") }
            runCatching { sessionResources?.close() }
            throw e
        }
    }

    override fun playImpl() = issueTransportCommand(paused = false)

    override fun pauseImpl() = issueTransportCommand(paused = true)

    /**
     * Read-after-command (spec §5): the actual native transport level is reported once the
     * write has been applied — even when it was a native no-op or failed — reconciliation
     * converges on observations, never on expectations. The report belongs to the session the
     * command was issued for, so it is dropped when that session is gone by then.
     */
    private fun issueTransportCommand(paused: Boolean) {
        val adapter = sessionAdapter
        transportCommands.issue(paused) {
            if (!nativeTeardownStarted) {
                adapter?.session?.reportTransport(liveTransportSnapshot())
            }
        }
    }

    override fun seekImpl(positionMillis: Long, seekGeneration: Int) {
        val adapter = sessionAdapter ?: return
        adapter.onSeekIssued(seekGeneration)
        val targetSeconds = positionMillis.coerceAtLeast(0L) / 1000.0
        if (!handle.command("seek", formatSeconds(targetSeconds), "absolute+exact")) {
            // Synchronous refusal (unseekable/live media): the seek gate must never wedge
            // (spec §5) — synthesize the completion at the actual native position, stamped
            // with the issued generation.
            if (adapter.onSeekRejected(seekGeneration)) {
                adapter.session.notifySeekCompleted(
                    seekGeneration,
                    currentNativePositionMillis(),
                    liveTransportSnapshot(),
                )
            }
        }
    }

    override fun setRateImpl(rate: Float) {
        handle.setPropertyDouble("speed", rate.toDouble())
    }

    override fun stopImpl() {
        sessionAdapter = null
        handle.command("stop")
        mediaMetadata.clear()
        buffering.reset()
        networkStats.reset()
    }

    /**
     * Called synchronously on the machine thread when close starts, before any asynchronous
     * native teardown is launched. Desktop uses this to reject late Compose surface calls.
     */
    protected open fun nativeTeardownStarting() {}

    /**
     * Runs on the teardown thread immediately before the mpv handle is destroyed.
     *
     * Platform implementations may block here while serializing graphics-resource release
     * with their UI/render thread. Throwing prevents handle destruction, but the native
     * player still receives a stop request so failed graphics cleanup does not silently
     * skip transport shutdown.
     */
    protected open fun prepareNativeTeardown() {}

    override fun closeImpl() {
        nativeTeardownStarted = true
        nativeTeardownStarting()
        // Unblock reads still parked in a session await context before the teardown thread
        // joins mpv's demux threads (a blocked read holds the native stream lock).
        inputAwaitParent.cancel()
        videoOutputScope.cancel()
        transportCommands.cancel()
        sessionAdapter = null
        (framePreview as? AutoCloseable)?.close()
        mediaMetadata.clear()
        buffering.reset()
        networkStats.reset()
        val instanceHandle = handle.ptr
        // Released is already committed and the session detached; do the heavy native
        // teardown off the machine thread (spec §4): mpv destruction joins the native event
        // thread, which used to hang the UI thread (v1 defect M8). Daemon so that a wedged
        // native join can never keep a naturally-exiting JVM alive: while the app runs the
        // thread completes normally, and once the JVM is exiting anyway the OS reclaims
        // whatever a killed teardown would have released.
        thread(name = "mediamp-mpv-teardown", isDaemon = true) {
            awaitFramePreviewTeardown(instanceHandle)
            runNativeTeardownSequence(
                prepare = { prepareNativeTeardown() },
                stop = { handle.command("stop") },
                destroy = { handle.destroy() },
                close = { handle.close() },
                onPrepareFailure = {
                    MPVLog.error(
                        instanceHandle,
                        "platform render teardown barrier failed; native handle destruction aborted after requesting playback stop",
                        it,
                    )
                },
            )
        }
    }

    /**
     * Waits for the frame preview's native teardown (started by its `close()` in [closeImpl])
     * before this player's own. The preview decoder is a second mpv instance with its own
     * render context; tearing both down concurrently is the suspected trigger of a native
     * deadlock on the Windows OpenGL fallback path (two WGL producers destroying their hidden
     * windows while Skiko renders on the AWT thread). Bounded so a wedged preview teardown
     * cannot keep this player's teardown from ever running; either outcome is logged so a
     * hang report shows which teardown stalled.
     */
    private fun awaitFramePreviewTeardown(instanceHandle: Long) {
        val preview = framePreview as? AsyncClosingFramePreview ?: return
        val (finished, elapsed) = measureTimedValue { preview.awaitClosed(FRAME_PREVIEW_TEARDOWN_TIMEOUT) }
        if (finished) {
            MPVLog.info(instanceHandle, "frame preview teardown finished in $elapsed; starting player teardown")
        } else {
            MPVLog.error(
                instanceHandle,
                "frame preview teardown did not finish within $FRAME_PREVIEW_TEARDOWN_TIMEOUT; " +
                    "starting player teardown anyway",
            )
        }
    }
    // endregion

    /**
     * Reports a native transport change observed by the event listener. Held back while
     * transport commands are pending: the level is then still on its way to the machine's
     * intent, and the last pending command reports where it settled.
     */
    private fun reportTransportChange(adapter: MpvSessionAdapter) {
        if (transportCommands.hasPending) return
        adapter.session.reportTransport(liveTransportSnapshot())
    }

    /**
     * A fresh transport observation read directly from mpv (thread-safe from any thread).
     *
     * `paused-for-cache` is mpv's only starvation signal and does not engage while
     * user-paused: the `paused-stall` capability is degraded (spec §6). It is authoritative
     * while the transport is playing, so a stall with play intent is never reported as
     * `isStalled = false`.
     */
    private fun liveTransportSnapshot(): TransportSnapshot = TransportSnapshot(
        nativePlayWhenReady = !handle.getPropertyBoolean("pause"),
        isStalled = handle.getPropertyBoolean("paused-for-cache"),
    )

    private fun currentNativePositionMillis(): Long =
        (handle.getPropertyDouble("time-pos") * 1000).toLong().coerceAtLeast(0L)

    private fun refreshVideoSize() {
        val adapter = sessionAdapter ?: return
        readVideoSize(adapter)
        adapter.session.notifyProperties(adapter.mediaProperties())
    }

    private fun readVideoSize(adapter: MpvSessionAdapter) {
        adapter.lastVideoWidth = handle.getPropertyInt("dwidth").takeIf { it > 0 }
            ?: handle.getPropertyInt("width").takeIf { it > 0 }
        adapter.lastVideoHeight = handle.getPropertyInt("dheight").takeIf { it > 0 }
            ?: handle.getPropertyInt("height").takeIf { it > 0 }
    }

    /**
     * Returns the media currently loaded, or `null`.
     * Used by the frame-preview decoder to mirror the main player's media.
     */
    internal fun currentMediaDataOrNull(): MediaData? = mediaData.value
}

private fun MpvSessionAdapter.mediaProperties(): MediaProperties = MediaProperties(
    title = lastTitle,
    durationMillis = lastDurationMillis,
    videoWidth = lastVideoWidth,
    videoHeight = lastVideoHeight,
)

/**
 * Creates the platform [FramePreview] implementation for this player, or `null` when the
 * platform has no frame-preview support (e.g. Android, which uses ExoPlayer in practice).
 *
 * Called during the player's construction: implementations must only capture references and
 * must not call back into [player] until the first frame request.
 */
internal expect fun createMpvFramePreview(
    player: JvmMpvMediampPlayer,
    context: Any,
    parentCoroutineContext: CoroutineContext,
): FramePreview?

private fun formatSeconds(seconds: Double): String {
    // mpv parses decimal seconds; String.format would be locale-sensitive.
    return ((seconds * 1000).toLong() / 1000.0).toBigDecimal().toPlainString()
}

expect fun limitDemuxer(): Boolean
