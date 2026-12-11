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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.openani.mediamp.InternalMediampApi
import org.openani.mediamp.MediaStatus
import org.openani.mediamp.PlaybackEvent
import org.openani.mediamp.mpv.utils.MpvTestMedia
import org.openani.mediamp.mpv.utils.awaitPauseLevel
import org.openani.mediamp.source.MediaExtraFiles
import org.openani.mediamp.source.UriMediaData
import java.io.File
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * `play()` and `pause()` must not wait for mpv on the machine thread, which is the UI thread,
 * and the native level lagging behind the intent in the meantime must not reach intent
 * reconciliation as an observation.
 *
 * mpv applies `pause` in well under a millisecond here, so the tests hold every write at a
 * gate ([GatedTransportPlayer.allowWrites]) to keep it in flight for as long as they need.
 */
class MpvTransportOffMachineThreadTest {

    @OptIn(InternalMediampApi::class)
    private class GatedTransportPlayer(
        parentCoroutineContext: CoroutineContext,
        mainDispatcher: CoroutineDispatcher,
    ) : JvmMpvMediampPlayer(Any(), parentCoroutineContext, mainDispatcher) {
        private val writePermits = Semaphore(0)
        private val executor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "mpv-test-gated-transport").apply { isDaemon = true }
        }

        override val transportCommandDispatcher: CoroutineDispatcher = Executor { write ->
            executor.execute {
                writePermits.acquire()
                write.run()
            }
        }.asCoroutineDispatcher()

        // No render context: the file opens with vo=null, which needs no frame consumer.
        override fun ensureRenderContextForLoad(): Boolean = false

        /** Lets the next [count] `pause` writes reach mpv, in the order they were issued. */
        fun allowWrites(count: Int) = writePermits.release(count)

        /**
         * Lets every write through from now on and stops accepting new ones. A write left
         * queued behind the gate would never complete, and neither would the test's scope.
         */
        fun openGate() {
            writePermits.release(Int.MAX_VALUE / 2)
            executor.shutdown()
        }
    }

    private class Session(
        val player: GatedTransportPlayer,
        val clip: File,
        /** Every [PlaybackEvent.ExternalPlayWhenReadyChanged] value published so far. */
        val externalChanges: List<Boolean>,
        val seekCompleted: CompletableDeferred<Unit>,
    ) {
        val handle: MPVHandle get() = player.handle

        fun newMediaData() = UriMediaData(clip.absolutePath, emptyMap(), MediaExtraFiles.EMPTY)
    }

    /** Runs [block] on the machine thread with the clip opened paused. */
    @OptIn(InternalMediampApi::class)
    private fun runTransportTest(block: suspend CoroutineScope.(Session) -> Unit) {
        if (!MpvTestMedia.prepareOrSkip(TAG)) return
        val clip = MpvTestMedia.generateClip(seconds = 30)
            ?: run {
                MpvTestMedia.skip(TAG, "ffmpeg unavailable or clip generation failed")
                return
            }

        // The machine checks command threads by physical identity: own exactly one thread.
        val mainDispatcher = Executors.newSingleThreadExecutor { r ->
            Thread(r, "mpv-test-main").apply { isDaemon = true }
        }.asCoroutineDispatcher()
        mainDispatcher.use {
            runBlocking(mainDispatcher) {
                val player = GatedTransportPlayer(coroutineContext, mainDispatcher)
                val externalChanges = mutableListOf<Boolean>()
                val seekCompleted = CompletableDeferred<Unit>()
                // Subscribe before issuing commands (events has no replay).
                val eventsJob = launch(start = CoroutineStart.UNDISPATCHED) {
                    player.events.collect { event ->
                        when (event) {
                            is PlaybackEvent.ExternalPlayWhenReadyChanged -> externalChanges += event.value
                            is PlaybackEvent.SeekCompleted -> seekCompleted.complete(Unit)
                            else -> {}
                        }
                    }
                }
                val session = Session(player, clip, externalChanges, seekCompleted)
                try {
                    // A headless audio device may accept samples without consuming them,
                    // wedging the clock (see MpvHeadlessEofTest).
                    player.handle.setPropertyString("ao", "null")

                    player.allowWrites(1) // the open applies its own level
                    withTimeout(15_000) { player.setMediaData(session.newMediaData(), playWhenReady = false) }
                    assertEquals(MediaStatus.Ready, player.state.value.mediaStatus)
                    assertTrue(player.handle.getPropertyBoolean("pause"))

                    withTimeout(60_000) { block(session) }
                } finally {
                    eventsJob.cancel()
                    player.close()
                    player.openGate()
                }
            }
        }
    }

    @Test
    fun `play and pause return before mpv has applied them`() = runTransportTest { session ->
        val player = session.player
        val handle = session.handle

        player.play()
        // The intent is committed while the write is still held at the gate.
        assertTrue(player.state.value.playWhenReady)
        assertTrue(handle.getPropertyBoolean("pause"), "play() must not wait for the native write")

        player.allowWrites(1)
        handle.awaitPauseLevel(paused = false)
        withTimeout(10_000) { player.currentPositionMillis.first { it > 300 } }
        assertTrue(player.state.value.playWhenReady)

        player.pause()
        assertFalse(player.state.value.playWhenReady)
        assertFalse(handle.getPropertyBoolean("pause"), "pause() must not wait for the native write")

        player.allowWrites(1)
        handle.awaitPauseLevel(paused = true)
        delay(SETTLE_MILLIS)
        assertFalse(player.state.value.playWhenReady)
        assertEquals(emptyList(), session.externalChanges)
    }

    @Test
    fun `a level passed through while writes are queued is not adopted as an external change`() =
        runTransportTest { session ->
            val player = session.player
            val handle = session.handle

            player.play() // held at the gate
            player.pause() // queued behind it: the intent is paused again
            // The seek completes while mpv is still paused. Its snapshot matches the intent,
            // which ends the machine's applying window before either write has landed.
            player.seekTo(2_000)
            withTimeout(10_000) { session.seekCompleted.await() }

            // The first write lands: mpv is playing although the intent is paused.
            player.allowWrites(1)
            handle.awaitPauseLevel(paused = false)
            delay(SETTLE_MILLIS)
            assertEquals(emptyList(), session.externalChanges)
            assertFalse(player.state.value.playWhenReady)

            // The second write lands: mpv settles on the intent.
            player.allowWrites(1)
            handle.awaitPauseLevel(paused = true)
            delay(SETTLE_MILLIS)
            assertEquals(emptyList(), session.externalChanges)
            assertFalse(player.state.value.playWhenReady)
        }

    @Test
    fun `a command still queued for the previous media lands before the next open applies its level`() =
        runTransportTest { session ->
            val player = session.player
            val handle = session.handle

            player.play() // held at the gate
            // Undispatched: the previous media is unloaded and the open is under way before
            // this line returns.
            val reopen = async(start = CoroutineStart.UNDISPATCHED) {
                player.setMediaData(session.newMediaData(), playWhenReady = false)
            }
            // The open's own level is queued behind the play command and cannot overtake it.
            delay(SETTLE_MILLIS)
            assertFalse(reopen.isCompleted, "the open must wait for the command queued before it")

            player.allowWrites(2) // the queued play, then the open's own level
            withTimeout(15_000) { reopen.await() }
            assertEquals(MediaStatus.Ready, player.state.value.mediaStatus)

            delay(SETTLE_MILLIS)
            assertTrue(handle.getPropertyBoolean("pause"), "the new media must stay paused")
            assertFalse(player.state.value.playWhenReady)
            assertEquals(emptyList(), session.externalChanges)
        }

    private companion object {
        const val TAG = "MpvTransportOffMachineThreadTest"

        /** Time for a native change to be reported and processed by the machine. */
        const val SETTLE_MILLIS = 300L
    }
}
