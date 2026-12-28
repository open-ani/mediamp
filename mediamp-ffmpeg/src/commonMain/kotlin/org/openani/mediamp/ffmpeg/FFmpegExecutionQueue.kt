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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

/**
 * The FFmpeg command-line tool keeps its state in process globals, so a process runs one
 * command at a time. This queue grants the turns in arrival order and carries the
 * cancellation protocol shared by all platforms.
 *
 * @param requestCancel asks the running native command to return as soon as possible.
 * The request must stay in effect for a command that has not reached its main loop yet,
 * until [clearCancel] is called.
 * @param clearCancel drops a pending cancel request. Called before each command starts.
 */
internal class FFmpegExecutionQueue(
    private val requestCancel: () -> Unit,
    private val clearCancel: () -> Unit,
) {
    /** [Mutex] wakes its waiters first come, first served. */
    private val turn = Mutex()

    private val _pending = MutableStateFlow(0)
    val pending: StateFlow<Int> = _pending.asStateFlow()

    /**
     * Runs [command] on [dispatcher] once it is this caller's turn.
     *
     * [command] blocks its thread for as long as FFmpeg runs and cannot be abandoned
     * half-way, so cancelling the caller only *asks* it to stop: this function still waits
     * for [command] to return before it rethrows the [CancellationException], and only
     * then gives the turn to the next caller. A caller cancelled while waiting for its turn
     * leaves the queue without running anything.
     */
    suspend fun <T> execute(dispatcher: CoroutineDispatcher, command: () -> T): T =
        executeSuspending(dispatcher) { command() }

    /** [execute] for a command that may suspend; exists so tests can hold a turn without a thread. */
    internal suspend fun <T> executeSuspending(dispatcher: CoroutineDispatcher, command: suspend () -> T): T {
        if (!turn.tryLock()) {
            _pending.update { it + 1 }
            try {
                turn.lock()
            } finally {
                _pending.update { it - 1 }
            }
        }
        try {
            clearCancel()
            val result = CompletableDeferred<Result<T>>()
            // Not a child of the caller: the command has to run to its end even when the
            // caller is cancelled, and its failure is reported through `result`.
            CoroutineScope(dispatcher).launch {
                result.complete(runCatching { command() })
            }
            return try {
                result.await()
            } catch (e: CancellationException) {
                requestCancel()
                withContext(NonCancellable) { result.await() }
                throw e
            }.getOrThrow()
        } finally {
            turn.unlock()
        }
    }
}
