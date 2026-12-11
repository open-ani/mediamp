/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * Use of this source code is governed by the Apache License version 2 license, which can be found at the following link.
 *
 * https://github.com/open-ani/mediamp/blob/main/LICENSE
 */

package org.openani.mediamp.mpv.internal

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MpvTransportCommandsTest {
    private val dispatcher: ExecutorCoroutineDispatcher = Executors.newSingleThreadExecutor { r ->
        Thread(r, "mpv-test-transport").apply { isDaemon = true }
    }.asCoroutineDispatcher()

    /** The levels written so far, in order. */
    private val written: MutableList<Boolean> = Collections.synchronizedList(mutableListOf())

    /** Entered by every write; counted down by the test to let writes through. */
    private val writeStarted = CountDownLatch(1)
    private val writesAllowed = CountDownLatch(1)

    private val commands = MpvTransportCommands(parentJob = null, dispatcher) { paused ->
        writeStarted.countDown()
        check(writesAllowed.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) { "the test never allowed the write" }
        written += paused
    }

    @AfterTest
    fun tearDown() {
        writesAllowed.countDown()
        commands.cancel()
        dispatcher.close()
    }

    private fun CountDownLatch.awaitOrFail(what: String) {
        assertTrue(await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "timed out waiting for $what")
    }

    @Test
    fun `issue returns while the write is still blocked`() {
        val settled = CountDownLatch(1)

        commands.issue(paused = false) { settled.countDown() }

        // issue() has returned although the write cannot complete yet.
        writeStarted.awaitOrFail("the write to start")
        assertTrue(commands.hasPending)
        assertEquals(emptyList(), written.toList())
        assertEquals(1, settled.count, "must not settle before the write is applied")

        writesAllowed.countDown()
        settled.awaitOrFail("the command to settle")
        assertEquals(listOf(false), written.toList())
        assertFalse(commands.hasPending)
    }

    @Test
    fun `writes are applied in issue order and only the last command of a burst settles`() {
        val settledCommands: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val lastSettled = CountDownLatch(1)

        commands.issue(paused = false) { settledCommands += "first" }
        commands.issue(paused = true) { settledCommands += "second" }
        commands.issue(paused = false) {
            settledCommands += "third"
            lastSettled.countDown()
        }
        writeStarted.awaitOrFail("the first write to start")

        writesAllowed.countDown()
        lastSettled.awaitOrFail("the burst to settle")
        assertEquals(listOf(false, true, false), written.toList())
        assertEquals(listOf("third"), settledCommands.toList())
        assertFalse(commands.hasPending)
    }

    @Test
    fun `apply is ordered after the commands issued before it`() = runBlocking {
        commands.issue(paused = false) {}
        writeStarted.awaitOrFail("the issued write to start")

        // Undispatched: apply() is queued behind the blocked write before this line returns.
        val applied = async(start = CoroutineStart.UNDISPATCHED) { commands.apply(paused = true) }
        assertFalse(applied.isCompleted)
        assertEquals(emptyList(), written.toList())

        writesAllowed.countDown()
        withTimeout(TIMEOUT_SECONDS * 1000) { applied.await() }
        assertEquals(listOf(false, true), written.toList())
    }

    @Test
    fun `cancel drops the commands that have not started`() {
        commands.issue(paused = false) {}
        commands.issue(paused = true) {}
        writeStarted.awaitOrFail("the first write to start")

        commands.cancel()
        writesAllowed.countDown()

        // Returns once the dispatcher has run everything that was queued before it.
        runBlocking(dispatcher) {}
        assertEquals(listOf(false), written.toList())
    }

    private companion object {
        const val TIMEOUT_SECONDS = 10L
    }
}
