/*
 * Copyright (C) 2024-2025 OpenAni and contributors.
 *
 * Use of this source code is governed by the Apache License version 2 license, which can be found at the following link.
 *
 * https://github.com/open-ani/mediamp/blob/main/LICENSE
 */

package org.openani.mediamp.ffmpeg

import kotlinx.coroutines.flow.StateFlow

/**
 * Cross-platform entry point for executing the FFmpeg command-line tool.
 *
 * On JVM Desktop, the runtime is loaded from the configured directory or extracted from the runtime JAR.
 * On Android, the binary is bundled in the APK's native libs directory.
 * On iOS, the binary is bundled in the app's framework.
 */
public expect class FFmpegKit() {
    public companion object {
        /**
         * Number of [execute] calls that are waiting because another command is running.
         *
         * A process runs one FFmpeg command at a time, in the order the calls were made. A
         * caller that keeps a command running for a long time, such as a live transcode,
         * can watch this to notice that someone else needs FFmpeg and cancel its own call
         * to let them through.
         */
        public val pendingExecutions: StateFlow<Int>

        /**
         * Set a process-wide FFmpeg log handler.
         *
         * The handler receives parsed FFmpeg log lines emitted via `av_log_set_callback`.
         * Pass `null` to clear the handler.
         */
        public fun setLogHandler(handler: FFmpegLogHandler?)

        /**
         * Configure the desktop JVM runtime directory used to resolve FFmpeg native libraries.
         *
         * Desktop callers must invoke either this function or [useDefaultRuntimeLibraryDirectory] before first use.
         * Non-desktop platforms ignore this setting.
         */
        public fun setRuntimeLibraryDirectory(path: String, extractRuntimeLibrary: Boolean = true)

        /**
         * Configure desktop JVM FFmpeg runtime loading to use a temporary extraction directory.
         *
         * Desktop callers must invoke either this function or [setRuntimeLibraryDirectory] before first use.
         * Non-desktop platforms ignore this setting.
         */
        public fun useDefaultRuntimeLibraryDirectory()
    }

    /**
     * Execute an FFmpeg command and wait for it to complete.
     *
     * If another command is running, this call first waits for its turn (see
     * [pendingExecutions]).
     *
     * Cancelling the calling coroutine stops the command: FFmpeg is asked to return as soon
     * as possible, including when it is blocked reading its input or still opening it, and
     * this function throws [kotlinx.coroutines.CancellationException] once FFmpeg has
     * actually returned. Output files of a cancelled command are left incomplete. A call
     * cancelled while still waiting for its turn never starts FFmpeg.
     *
     * @param args command-line arguments passed to the ffmpeg executable
     *             (e.g. `listOf("-i", "input.ts", "-c", "copy", "output.mp4")`)
     * @return the result containing the exit code
     */
    public suspend fun execute(args: List<String>): FFmpegResult

    /**
     * Same as [execute], additionally delivering the log lines of this command to
     * [logHandler]. The process-wide handler set by [setLogHandler] still receives them.
     *
     * [logHandler] is called on FFmpeg's threads, one line at a time, never concurrently.
     */
    public suspend fun execute(args: List<String>, logHandler: FFmpegLogHandler?): FFmpegResult
}
