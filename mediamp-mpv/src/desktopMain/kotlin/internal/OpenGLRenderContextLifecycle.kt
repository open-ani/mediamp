/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * Use of this source code is governed by the Apache License version 2 license, which can be found at the following link.
 *
 * https://github.com/open-ani/mediamp/blob/main/LICENSE
 */

package org.openani.mediamp.mpv.internal

import org.openani.mediamp.mpv.MPVLog
import org.openani.mediamp.mpv.utils.OpenGLRenderEnvironment
import org.openani.mediamp.mpv.utils.OpenGLRenderSnapshot
import org.openani.mediamp.mpv.utils.SkiaOpenGLInterop
import org.openani.mediamp.mpv.utils.SkiaRenderDeviceInterop

/**
 * Linux GLX lifecycle: the producer context must join Skiko's live GLX share group, so it
 * can only be created after [attachRenderEnvironment]. `vo=libmpv` requires the render context
 * before `loadfile`, so files loaded earlier play with `vo=null` until the attach.
 */
internal class OpenGLRenderContextLifecycle(
    private val backend: OpenGLSurfaceRingBackend,
    private val host: MpvRenderContextHost,
) : MpvRenderContextLifecycle {

    private var attachedEnvironment: OpenGLRenderEnvironment? = null

    override fun initialize() {
        // Prefer the two Linux paths mediamp validates: NVIDIA can keep decoded
        // frames on-GPU through CUDA/OpenGL, while Intel/AMD use stable VAAPI
        // decode with a system-memory copy. Only then try mpv's safe auto list.
        check(host.handle.setPropertyString("hwdec", "nvdec,vaapi-copy,auto-safe"))
        // No producer context yet: it can only join the live Skiko GLX environment,
        // which is attached from the first draw pass.
    }

    override fun createEagerly(): Boolean = false

    override fun ensureReadyForLoad(): Boolean =
        attachedEnvironment != null && backend.createRenderContext(host.handle.ptr)

    override val deferredReadiness: Boolean get() = true

    override fun createDrawResolver(interop: SkiaRenderDeviceInterop): MpvSurfaceDrawResolver =
        OpenGLSurfaceDrawResolver(interop as SkiaOpenGLInterop, this, host)

    override fun captureProvisioning(): MpvRenderContextProvisioning? {
        val environment = attachedEnvironment ?: return null
        return MpvRenderContextProvisioning { handlePtr ->
            check(backend.attachRenderEnvironment(handlePtr, environment)) {
                "Could not attach the main player's GLX environment to the preview decoder"
            }
        }
    }

    /** The currently attached GLX environment, or null before the first attach. */
    fun currentRenderEnvironment(): OpenGLRenderEnvironment? = attachedEnvironment

    /**
     * Attaches Skiko's current GLX share environment. A new identity is a device
     * recreation: native code must discard its old producer context/share group before
     * the next `createRenderContext`, and the ring recreates its consumer wrappers on
     * the next published generation.
     */
    fun attachRenderEnvironment(environment: OpenGLRenderEnvironment): Boolean {
        if (attachedEnvironment?.identity == environment.identity) {
            return backend.createRenderContext(host.handle.ptr)
                .also { if (it) host.onRenderContextReady() }
        }
        if (attachedEnvironment != null) {
            // mpv's render.h states that freeing mpv_render_context while video is active
            // forcibly disables video. Replacing Skiko's GLX share group therefore cannot
            // be handled by merely destroying and recreating context B: recovery would
            // require a separately verified video-output reload that preserves position,
            // pause state, selected track, and hwdec state.
            check(!host.hasActivePlaybackSession()) {
                "Skiko replaced its GLX share context during active playback. " +
                    "Transparent mpv video-output recovery is not supported."
            }
            // The native OpenGL renderer owns its GLX context and must release it before
            // accepting a new Skiko share context. The old GLX context owns its stale
            // FBOs; closing Skia wrappers below makes their texture references disappear.
            host.invalidateSurfaceRingForEnvironmentChange()
            backend.destroyRenderContext(host.handle.ptr)
        }
        val attached = backend.attachRenderEnvironment(host.handle.ptr, environment)
        if (attached) {
            attachedEnvironment = environment
            if (backend.createRenderContext(host.handle.ptr)) host.onRenderContextReady()
        }
        return attached
    }
}

/**
 * Linux GLX draw resolver: Skiko may replace its redrawer (and with it the GLX share
 * group) at runtime, so every draw re-reads the live snapshot and re-attaches when the
 * identity changed.
 */
internal class OpenGLSurfaceDrawResolver(
    private val renderSnapshot: () -> OpenGLRenderSnapshot,
    private val currentRenderEnvironment: () -> OpenGLRenderEnvironment?,
    private val attachRenderEnvironment: (OpenGLRenderEnvironment) -> Boolean,
    private val handlePtr: () -> Long,
) : MpvSurfaceDrawResolver {
    constructor(
        interop: SkiaOpenGLInterop,
        lifecycle: OpenGLRenderContextLifecycle,
        host: MpvRenderContextHost,
    ) : this(
        renderSnapshot = interop::renderSnapshot,
        currentRenderEnvironment = lifecycle::currentRenderEnvironment,
        attachRenderEnvironment = lifecycle::attachRenderEnvironment,
        handlePtr = { host.handle.ptr },
    )

    // Deduplicates per-frame error logs while the GLX context stays unavailable (e.g.
    // Skiko's software renderer); cleared once a draw pass succeeds so later failures
    // surface again.
    private val loggedStates = mutableSetOf<String>()

    override val rendererName: String get() = OpenGLSurfaceRingBackend.rendererName

    override fun resolveDrawPass(renderContextReady: Boolean): MpvSurfaceDrawPass? {
        val snapshot = runCatching(renderSnapshot)
            .onFailure { logOnce("snapshot", it) }
            .getOrNull() ?: return null
        val environment = snapshot.environment
        val attached = if (renderContextReady &&
            currentRenderEnvironment()?.identity == environment.identity
        ) {
            true
        } else {
            runCatching { attachRenderEnvironment(environment) }
                .onFailure { logOnce("attach", it) }
                .getOrDefault(false)
        }
        if (!attached) return null
        loggedStates.clear()
        return MpvSurfaceDrawPass(snapshot.directContext) { environment.shareContext }
    }

    private fun logOnce(stage: String, throwable: Throwable) {
        val causes = generateSequence(throwable) { it.cause }.joinToString()
        if (loggedStates.add("$stage: $causes")) {
            MPVLog.error(handlePtr(), "Linux GLX render context unavailable; video stays black", throwable)
        }
    }
}
