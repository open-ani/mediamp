/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * Use of this source code is governed by the Apache License version 2 license, which can be found at the following link.
 *
 * https://github.com/open-ani/mediamp/blob/main/LICENSE
 */

package org.openani.mediamp.mpv.internal

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger

/**
 * Applies the native `pause` level off the machine thread, in issue order.
 *
 * mpv applies a `pause` change on its core thread, and the synchronous property API returns
 * only after it did. Unpausing restarts the audio output there, which takes tens of
 * milliseconds on CoreAudio once the audio unit has been stopped for idling. The machine thread
 * is the UI thread, so it must not wait for that.
 *
 * Until a queued write is applied, the native level lags behind the intent the machine has
 * already committed. That lag is the adapter's own doing, not an observation for intent
 * reconciliation (spec §5): if reported, it is re-commanded, or adopted as an external change
 * once a coincidentally matching report has cleared the *applying* flag. The transport is
 * therefore reported once per burst of commands, after the last one ([issue]'s `onSettled`),
 * and the event listener holds its own transport reports back while [hasPending].
 *
 * @param dispatcher runs one task at a time, in dispatch order.
 * @param setPaused the blocking native write.
 */
internal class MpvTransportCommands(
    parentJob: Job?,
    private val dispatcher: CoroutineDispatcher,
    private val setPaused: (paused: Boolean) -> Unit,
) {
    private val scope = CoroutineScope(SupervisorJob(parentJob) + dispatcher)
    private val pending = AtomicInteger(0)

    /** Whether a command from [issue] has not been applied yet. */
    val hasPending: Boolean get() = pending.get() > 0

    /**
     * Queues the write and returns without waiting for it. [onSettled] runs after the write,
     * unless a later command is already queued: then only that command's runs.
     */
    fun issue(paused: Boolean, onSettled: () -> Unit) {
        pending.incrementAndGet()
        scope.launch {
            try {
                setPaused(paused)
            } finally {
                if (pending.decrementAndGet() == 0) onSettled()
            }
        }
    }

    /**
     * Applies the level after every command issued so far and suspends until it is applied.
     * For the open handoff: a command still queued for the previous session must not land
     * after the level the new file is loaded with.
     */
    suspend fun apply(paused: Boolean) {
        withContext(dispatcher) { setPaused(paused) }
    }

    /** Drops the commands that have not started. */
    fun cancel() {
        scope.cancel()
    }
}
