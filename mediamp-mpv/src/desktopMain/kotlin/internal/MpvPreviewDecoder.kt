/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * Use of this source code is governed by the Apache License version 2 license, which can be found at the following link.
 *
 * https://github.com/open-ani/mediamp/blob/main/LICENSE
 */

package org.openani.mediamp.mpv.internal

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.openani.mediamp.internal.IO_
import org.openani.mediamp.io.SeekableInput
import org.openani.mediamp.mpv.MPVHandle
import org.openani.mediamp.mpv.MPVLog
import org.openani.mediamp.mpv.RenderUpdateListener
import org.openani.mediamp.source.MediaData
import org.openani.mediamp.source.SeekableInputMediaData
import org.openani.mediamp.source.UriMediaData

private const val FRAME_PREVIEW_LOAD_TARGET_PREFIX = "mediamp://frame_preview/"

/**
 * A minimal, headless mpv instance dedicated to frame-preview extraction.
 *
 * Unlike the full `MpvMediampPlayer`, this registers no event listener, observes no
 * properties and creates no player features: the frame-preview session drives the handle
 * directly and polls the few properties it needs, so property-change events would only
 * add JNI upcall traffic on every seek. The demuxer cache is also kept tiny — this
 * instance only ever decodes single keyframes while paused, and the player's default
 * cache would read ahead tens of MB after every scrub seek, which is hostile to
 * torrent-backed [SeekableInputMediaData] sources.
 *
 * @param httpProxy the main player's `http-proxy`. This instance opens its own connections, so
 *   it has to take the same route: the media may only be reachable through the proxy.
 */
internal class MpvPreviewDecoder(
    context: Any,
    private val ringBackend: MpvSurfaceBackend,
    provisioning: MpvRenderContextProvisioning,
    private val httpProxy: String?,
) : AutoCloseable {
    val handle = MPVHandle(context)

    /** Input opened for stream_cb media; owned and closed by this decoder. */
    private var openInput: SeekableInput? = null
    private var loadTarget: String? = null

    /**
     * Await context job for [openInput]'s blocking reads (e.g. a torrent input awaiting an
     * undownloaded piece). Decoder-lifetime — the coroutine calling [loadPaused] completes
     * long before preview reads stop, so its job must not be the await context. Cancelled
     * first in [close]: a blocked read holds the native stream lock that `handle.destroy()`
     * needs to join mpv's threads.
     */
    private val inputAwaitJob = SupervisorJob()

    init {
        try {
            configure()
            // Environment-bound backends attach the main player's render environment
            // before the decoder's own render context can exist.
            provisioning.prepare(handle.ptr)
            check(ringBackend.createRenderContext(handle.ptr)) {
                "Failed to create the mpv render context for frame preview"
            }
        } catch (e: Throwable) {
            handle.close()
            throw e
        }
    }

    private fun configure() {
        // Mirrored from JvmMpvMediampPlayer.configureNativeHandle — keep the two in sync.
        // Only options that affect decoding or frame correctness are kept; playback-only
        // options (ao, volume-max, input bindings) are intentionally absent.
        handle.option("config", "no")
        handle.option("profile", "fast")
        handle.option("vo", "libmpv")
        // HDR -> SDR tone-mapping, same as the main player (see there for the full
        // rationale) — without it HDR sources produce near-black thumbnails.
        handle.option("gpu-dumb-mode", "no")
        handle.option("hwdec", "auto")
        handle.option("hwdec-codecs", "h264,hevc,mpeg4,mpeg2video,vp8,vp9,av1")
        // Prefer libdav1d for software AV1 — same rationale as the main player (see
        // JvmMpvMediampPlayer.configureNativeHandle).
        handle.option("vd", "libdav1d")
        // workaround for <https://github.com/mpv-player/mpv/issues/14651>
        handle.option("vd-lavc-film-grain", "cpu")

        // Preview-specific: no audio/subtitles, start paused, and bound how much data a
        // single keyframe seek may pull in (the player default of 64 MB would be read
        // ahead after every scrub position).
        handle.option("aid", "no")
        handle.option("sid", "no")
        handle.option("pause", "yes")
        handle.option("demuxer-max-bytes", "${8 * 1024 * 1024}")
        handle.option("demuxer-max-back-bytes", "${4 * 1024 * 1024}")
        if (!httpProxy.isNullOrEmpty()) handle.option("http-proxy", httpProxy)

        handle.initialize()

        handle.option("save-position-on-quit", "no")
        handle.option("force-window", "no")
        handle.option("idle", "yes")
        handle.option("keep-open", "always")
    }

    /**
     * Loads [data] into mpv with playback paused (mirrors the media-loading part of
     * `JvmMpvMediampPlayer.openImpl`). Never closes [data] — it is owned by the
     * main player; only the input opened here for stream_cb media is owned by this
     * decoder. Idempotent: a retry after a failed first-frame wait re-issues loadfile.
     */
    suspend fun loadPaused(data: MediaData): Boolean {
        val target = loadTarget ?: when (data) {
            is UriMediaData -> {
                val headers = data.headers.toMutableMap()
                headers.remove("User-Agent")?.let { handle.option("user-agent", it) }
                headers.remove("Referer")?.let { handle.option("referrer", it) }
                val headerFields = headers.entries.joinToString(",") { (key, value) -> "$key: $value" }
                handle.option("http-header-fields", headerFields)
                data.uri
            }

            is SeekableInputMediaData -> {
                val input = data.createInput(Dispatchers.IO_ + inputAwaitJob)
                val registered = try {
                    handle.registerSeekableInput(input, FRAME_PREVIEW_LOAD_TARGET_PREFIX + data.uri)
                } catch (t: Throwable) {
                    input.close()
                    throw t
                }
                openInput = input
                registered
            }
        }.also { loadTarget = it }

        handle.setPropertyBoolean("pause", true)
        return handle.command("loadfile", target, "replace")
    }

    fun setRenderUpdateListener(listener: RenderUpdateListener?): Boolean =
        handle.setRenderUpdateListener(listener)

    /** See [MpvSurfaceBackend.setSurfaceConfig]; the preview ring is always headless. */
    fun requestSurface(width: Int, height: Int): Boolean =
        ringBackend.setSurfaceConfig(handle.ptr, width, height, 0L)

    /** See [MpvSurfaceBackend.readSurfacePixels]. */
    fun readSurfacePixels(dims: IntArray): IntArray? =
        ringBackend.readSurfacePixels(handle.ptr, dims)

    override fun close() {
        // Unblock a read still waiting for data before handle.destroy() joins mpv's
        // threads (a blocked read holds the native stream lock).
        inputAwaitJob.cancel()
        val instanceHandle = handle.ptr
        MPVLog.info(instanceHandle, "preview decoder teardown: starting")
        val renderTeardownSucceeded = runNativeTeardownSequence(
            prepare = {
                val releaseRenderResources = {
                    handle.setRenderUpdateListener(null)
                    ringBackend.setSurfaceConfig(instanceHandle, 0, 0, 0L)
                    ringBackend.destroyRenderContext(instanceHandle)
                    Unit
                }
                if (ringBackend === OpenGLSurfaceRingBackend) {
                    // Preview decoders borrow the same Skiko GLX share group as the main
                    // player. Their private context must obey the same swap/destroy barrier.
                    runOnAwtEventThreadAndWait(releaseRenderResources)
                } else {
                    releaseRenderResources()
                }
            },
            stop = { handle.command("stop") },
            destroy = { handle.destroy() },
            close = { handle.close() },
            onPrepareFailure = {
                MPVLog.error(
                    instanceHandle,
                    "preview render teardown barrier failed; native handle destruction aborted after requesting playback stop",
                    it,
                )
            },
        )
        if (renderTeardownSucceeded) {
            try {
                openInput?.close()
            } catch (_: Exception) {
            }
            openInput = null
        }
        MPVLog.info(instanceHandle, "preview decoder teardown: finished (handle destroyed=$renderTeardownSucceeded)")
    }
}
