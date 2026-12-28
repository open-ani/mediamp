/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * Use of this source code is governed by the Apache License version 2 license, which can be found at the following link.
 *
 * https://github.com/open-ani/mediamp/blob/main/LICENSE
 */

package org.openani.mediamp.ffmpeg

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A native FFmpeg call occupies its thread until `main` returns. Here a command instead
 * suspends on a gate the test opens, so the turn is held without blocking a thread and the
 * test decides when the "command" returns.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FFmpegExecutionQueueTest {
    private var cancelRequests = 0
    private var cancelCleared = 0
    private val queue = FFmpegExecutionQueue(
        requestCancel = { cancelRequests++ },
        clearCancel = { cancelCleared++ },
    )

    @Test
    fun `runs one command at a time in arrival order`() = runTest {
        val order = mutableListOf<String>()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val gates = List(3) { CompletableDeferred<Unit>() }

        // Each caller holds its turn until its gate opens.
        val jobs = List(3) { index ->
            launch(start = CoroutineStart.UNDISPATCHED) {
                queue.executeHolding(dispatcher, gates[index]) { order += "start$index" }
                order += "end$index"
            }
        }
        runCurrent()
        assertEquals(listOf("start0"), order)
        assertEquals(2, queue.pending.value)

        gates[0].complete(Unit)
        runCurrent()
        assertEquals(listOf("start0", "end0", "start1"), order)
        assertEquals(1, queue.pending.value)

        gates[1].complete(Unit)
        gates[2].complete(Unit)
        jobs.forEach { it.join() }
        assertEquals(listOf("start0", "end0", "start1", "end1", "start2", "end2"), order)
        assertEquals(0, queue.pending.value)
    }

    @Test
    fun `a call that does not have to wait is never counted as pending`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val observed = mutableListOf<Int>()
        val collector = launch(start = CoroutineStart.UNDISPATCHED) { queue.pending.collect { observed += it } }

        assertEquals(7, queue.execute(dispatcher) { 7 })
        runCurrent()
        collector.cancelAndJoin()

        assertEquals(listOf(0), observed)
    }

    @Test
    fun `cancelling a running command asks it to stop and waits for it to return`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val gate = CompletableDeferred<Unit>()
        var returned = false
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                queue.executeHolding(dispatcher, gate) {}
            } finally {
                returned = true
            }
        }
        runCurrent()
        assertEquals(0, cancelRequests)

        job.cancel()
        runCurrent()
        assertEquals(1, cancelRequests)
        assertFalse(returned, "execute must not return while the command is still running")

        // The next caller cannot start while the cancelled command has not returned.
        var nextStarted = false
        val next = launch(start = CoroutineStart.UNDISPATCHED) { queue.execute(dispatcher) { nextStarted = true } }
        runCurrent()
        assertFalse(nextStarted)
        assertEquals(1, queue.pending.value)

        gate.complete(Unit)
        job.join()
        next.join()
        assertTrue(returned)
        assertTrue(job.isCancelled)
        assertTrue(nextStarted)
    }

    @Test
    fun `a call cancelled while waiting for its turn never runs`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val gate = CompletableDeferred<Unit>()
        val running = launch(start = CoroutineStart.UNDISPATCHED) { queue.executeHolding(dispatcher, gate) {} }
        runCurrent()

        var waitingRan = false
        val waiting = launch(start = CoroutineStart.UNDISPATCHED) { queue.execute(dispatcher) { waitingRan = true } }
        runCurrent()
        assertEquals(1, queue.pending.value)

        waiting.cancelAndJoin()
        assertEquals(0, queue.pending.value)
        assertEquals(0, cancelRequests, "the running command belongs to someone else")

        gate.complete(Unit)
        running.join()
        runCurrent()
        assertFalse(waitingRan)
    }

    @Test
    fun `a pending cancel request is cleared before the next command starts`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val gate = CompletableDeferred<Unit>()
        val job = launch(start = CoroutineStart.UNDISPATCHED) { queue.executeHolding(dispatcher, gate) {} }
        runCurrent()
        job.cancel()
        gate.complete(Unit)
        job.join()
        assertEquals(1, cancelRequests)
        val clearedBefore = cancelCleared

        var clearedWhenStarted = -1
        queue.execute(dispatcher) { clearedWhenStarted = cancelCleared }

        assertEquals(clearedBefore + 1, clearedWhenStarted)
    }

    @Test
    fun `a failing command releases the turn and reports its failure`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)

        assertFailsWith<IllegalStateException> {
            queue.execute(dispatcher) { error("boom") }
        }

        assertEquals(1, queue.execute(dispatcher) { 1 })
    }

    @Test
    fun `cancellation is reported even when the command finished normally`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val gate = CompletableDeferred<Unit>()
        var failure: Throwable? = null
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                queue.executeHolding(dispatcher, gate) {}
            } catch (e: CancellationException) {
                failure = e
                throw e
            }
        }
        runCurrent()

        job.cancel()
        gate.complete(Unit) // FFmpeg exits with a success code although it was asked to stop
        job.join()

        assertTrue(failure is CancellationException)
    }
}

/** Runs [body] as the command and keeps the turn until [gate] completes. */
private suspend fun FFmpegExecutionQueue.executeHolding(
    dispatcher: CoroutineDispatcher,
    gate: CompletableDeferred<Unit>,
    body: () -> Unit,
) {
    executeSuspending(dispatcher) {
        body()
        gate.await()
    }
}
