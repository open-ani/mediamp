/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * Use of this source code is governed by the Apache License version 2 license, which can be found at the following link.
 *
 * https://github.com/open-ani/mediamp/blob/main/LICENSE
 */

package org.openani.mediamp.mpv.internal

import org.openani.mediamp.mpv.MPVHandle
import org.openani.mediamp.mpv.MPVLog
import org.openani.mediamp.mpv.MPVLogMessage
import org.openani.mediamp.mpv.utils.OpenGLRenderEnvironment
import org.openani.mediamp.mpv.utils.OpenGLRenderSnapshot
import java.awt.Canvas
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OpenGLSurfaceDrawResolverTest {
    private val logs = mutableListOf<MPVLogMessage>()

    @BeforeTest
    fun setUp() {
        logs.clear()
        MPVHandle.setLogHandler { message ->
            if (message.instanceHandle == TEST_HANDLE_PTR) {
                synchronized(logs) { logs += message }
            }
        }
    }

    @AfterTest
    fun tearDown() {
        MPVHandle.setLogHandler(null)
    }

    private fun testSnapshot(shareContext: Long = 11L): OpenGLRenderSnapshot = OpenGLRenderSnapshot(
        environment = OpenGLRenderEnvironment(
            component = Canvas(),
            shareContext = shareContext,
            drawable = 22L,
            window = 33L,
        ),
        directContext = null,
    )

    @Test
    fun `repeated identical snapshot failures log once with stack trace`() {
        val resolver = OpenGLSurfaceDrawResolver(
            renderSnapshot = {
                error("Unsupported Skiko redrawer org.jetbrains.skiko.renderer.SoftwareRenderer")
            },
            currentRenderEnvironment = { null },
            attachRenderEnvironment = { false },
            handlePtr = { TEST_HANDLE_PTR },
        )

        repeat(100) {
            assertNull(resolver.resolveDrawPass(renderContextReady = false))
        }

        assertEquals(1, logs.size)
        val entry = logs.single()
        assertEquals(MPVLog.ERROR, entry.level)
        assertTrue(entry.line.contains("Linux GLX render context unavailable; video stays black"))
        assertTrue(entry.line.contains("IllegalStateException"))
        assertTrue(entry.line.contains("SoftwareRenderer"))
        assertTrue(entry.line.contains(OpenGLSurfaceDrawResolverTest::class.java.simpleName))
    }

    @Test
    fun `snapshot failure logs again when cause changes and suppresses repeats`() {
        var nextFailure: () -> Throwable = { IllegalStateException("no redrawer yet") }
        val resolver = OpenGLSurfaceDrawResolver(
            renderSnapshot = { throw nextFailure() },
            currentRenderEnvironment = { null },
            attachRenderEnvironment = { false },
            handlePtr = { TEST_HANDLE_PTR },
        )

        repeat(5) { assertNull(resolver.resolveDrawPass(renderContextReady = false)) }
        assertEquals(1, logs.size)

        // Different message on the same exception type.
        nextFailure = { IllegalStateException("Unsupported Skiko redrawer SoftwareRenderer") }
        repeat(5) { assertNull(resolver.resolveDrawPass(renderContextReady = false)) }
        assertEquals(2, logs.size)

        // Different exception type with the same message.
        nextFailure = { IllegalArgumentException("Unsupported Skiko redrawer SoftwareRenderer") }
        repeat(5) { assertNull(resolver.resolveDrawPass(renderContextReady = false)) }
        assertEquals(3, logs.size)

        // Same outer wrapper exception, different nested cause.
        nextFailure = { RuntimeException("reflection failed", IllegalStateException("cause A")) }
        repeat(5) { assertNull(resolver.resolveDrawPass(renderContextReady = false)) }
        assertEquals(4, logs.size)

        nextFailure = { RuntimeException("reflection failed", IllegalStateException("cause B")) }
        repeat(5) { assertNull(resolver.resolveDrawPass(renderContextReady = false)) }
        assertEquals(5, logs.size)

        // Returning to an already logged cause without a successful draw in between stays quiet.
        nextFailure = { IllegalStateException("no redrawer yet") }
        repeat(5) { assertNull(resolver.resolveDrawPass(renderContextReady = false)) }
        assertEquals(5, logs.size)
    }

    @Test
    fun `a successful draw pass resets snapshot failure deduplication`() {
        var failing = true
        var attachedEnv: OpenGLRenderEnvironment? = null
        val snapshot = testSnapshot()
        val resolver = OpenGLSurfaceDrawResolver(
            renderSnapshot = {
                if (failing) error("SkiaLayer has no redrawer yet")
                snapshot
            },
            currentRenderEnvironment = { attachedEnv },
            attachRenderEnvironment = { env ->
                attachedEnv = env
                true
            },
            handlePtr = { TEST_HANDLE_PTR },
        )

        repeat(5) { assertNull(resolver.resolveDrawPass(renderContextReady = false)) }
        assertEquals(1, logs.size)

        failing = false
        val drawPass = assertNotNull(resolver.resolveDrawPass(renderContextReady = false))
        assertEquals(snapshot.environment.shareContext, drawPass.renderDevicePtr())
        assertEquals(1, logs.size)

        failing = true
        repeat(5) { assertNull(resolver.resolveDrawPass(renderContextReady = true)) }
        assertEquals(2, logs.size)
    }

    @Test
    fun `unattached draw pass does not reset snapshot failure deduplication`() {
        var failing = true
        val snapshot = testSnapshot()
        val resolver = OpenGLSurfaceDrawResolver(
            renderSnapshot = {
                if (failing) error("SkiaLayer has no redrawer yet")
                snapshot
            },
            currentRenderEnvironment = { null },
            attachRenderEnvironment = { false },
            handlePtr = { TEST_HANDLE_PTR },
        )

        repeat(3) { assertNull(resolver.resolveDrawPass(renderContextReady = false)) }
        assertEquals(1, logs.size)

        // Snapshot succeeds, but attach returns false so the draw pass still fails.
        failing = false
        assertNull(resolver.resolveDrawPass(renderContextReady = false))
        assertEquals(1, logs.size)

        failing = true
        repeat(3) { assertNull(resolver.resolveDrawPass(renderContextReady = false)) }
        assertEquals(1, logs.size)
    }

    @Test
    fun `attach failures deduplicate per distinct cause and reset after success`() {
        var attachedEnv: OpenGLRenderEnvironment? = null
        var snapshot = testSnapshot(shareContext = 11L)
        var attachFailure: (() -> Throwable)? = {
            IllegalStateException("Skiko replaced its GLX share context during active playback.")
        }
        val resolver = OpenGLSurfaceDrawResolver(
            renderSnapshot = { snapshot },
            currentRenderEnvironment = { attachedEnv },
            attachRenderEnvironment = { env ->
                attachFailure?.let { throw it() }
                attachedEnv = env
                true
            },
            handlePtr = { TEST_HANDLE_PTR },
        )

        repeat(20) { assertNull(resolver.resolveDrawPass(renderContextReady = false)) }
        assertEquals(1, logs.size)
        val first = logs.single()
        assertEquals(MPVLog.ERROR, first.level)
        assertTrue(first.line.contains("Linux GLX render context unavailable; video stays black"))
        assertTrue(first.line.contains("Skiko replaced its GLX share context during active playback."))
        assertTrue(first.line.contains(OpenGLSurfaceDrawResolverTest::class.java.simpleName))

        // Different attach failure logs once more.
        attachFailure = { RuntimeException("native attach failed") }
        repeat(5) { assertNull(resolver.resolveDrawPass(renderContextReady = false)) }
        assertEquals(2, logs.size)

        // Succeeding clears the deduplication state.
        attachFailure = null
        assertNotNull(resolver.resolveDrawPass(renderContextReady = false))
        assertEquals(2, logs.size)

        // Environment identity changes and the original failure happens again -> logs again once.
        snapshot = testSnapshot(shareContext = 22L)
        attachFailure = {
            IllegalStateException("Skiko replaced its GLX share context during active playback.")
        }
        repeat(5) { assertNull(resolver.resolveDrawPass(renderContextReady = true)) }
        assertEquals(3, logs.size)
    }

    @Test
    fun `identical exception messages in snapshot and attach stages are logged separately`() {
        var failSnapshot = true
        val snapshot = testSnapshot()
        val resolver = OpenGLSurfaceDrawResolver(
            renderSnapshot = {
                if (failSnapshot) error("context unavailable")
                snapshot
            },
            currentRenderEnvironment = { null },
            attachRenderEnvironment = { error("context unavailable") },
            handlePtr = { TEST_HANDLE_PTR },
        )

        repeat(3) { assertNull(resolver.resolveDrawPass(renderContextReady = false)) }
        assertEquals(1, logs.size)

        failSnapshot = false
        repeat(3) { assertNull(resolver.resolveDrawPass(renderContextReady = false)) }
        assertEquals(2, logs.size)
    }

    private companion object {
        const val TEST_HANDLE_PTR = 0x1234L
    }
}
