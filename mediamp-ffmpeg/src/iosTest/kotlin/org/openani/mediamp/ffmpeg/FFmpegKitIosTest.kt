/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * Use of this source code is governed by the Apache License version 2 license, which can be found at the following link.
 *
 * https://github.com/open-ani/mediamp/blob/main/LICENSE
 */

package org.openani.mediamp.ffmpeg

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import platform.Foundation.NSData
import platform.Foundation.NSFileManager
import platform.Foundation.NSString
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.NSUUID
import platform.Foundation.dataWithContentsOfFile
import platform.Foundation.isEqualToData
import platform.Foundation.writeToFile
import kotlin.concurrent.Volatile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

/**
 * Runs real FFmpeg commands through the framework the test executable links against, in the
 * simulator.
 */
@OptIn(ExperimentalForeignApi::class)
class FFmpegKitIosTest {
    private val workDir: String = NSTemporaryDirectory() + "mediamp-ffmpeg-" + NSUUID().UUIDString

    private fun runInWorkDir(block: suspend kotlinx.coroutines.CoroutineScope.(kit: FFmpegKit) -> Unit) {
        val files = NSFileManager.defaultManager
        files.createDirectoryAtPath(workDir, withIntermediateDirectories = true, attributes = null, error = null)
        try {
            runBlocking { withTimeout(120.seconds) { block(FFmpegKit()) } }
        } finally {
            files.removeItemAtPath(workDir, error = null)
        }
    }

    private val testInput = listOf(
        "-f", "lavfi", "-i", "testsrc2=size=320x180:rate=24:duration=1",
        "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000:duration=1",
    )

    private suspend fun encode(kit: FFmpegKit, name: String, videoFilter: String?): NSData {
        val output = "$workDir/$name"
        val log = mutableListOf<String>()
        val result = kit.execute(
            buildList {
                addAll(listOf("-hide_banner", "-nostdin", "-y"))
                addAll(testInput)
                if (videoFilter != null) addAll(listOf("-vf", videoFilter))
                addAll(listOf("-c:v", "mpeg4", "-q:v", "5", "-threads", "1", "-c:a", "aac", "-bitexact"))
                addAll(listOf("-fflags", "+bitexact", "-f", "mp4", output))
            },
        ) { log += it.line }
        assertTrue(result.isSuccess, "ffmpeg failed with ${result.exitCode}:\n${log.joinToString("\n")}")
        return NSData.dataWithContentsOfFile(output) ?: error("no output at $output")
    }

    @Suppress("CAST_NEVER_SUCCEEDS")
    private fun writeScript(name: String, start: String, end: String): String {
        val path = "$workDir/$name"
        val script = """
            [Script Info]
            ScriptType: v4.00+
            PlayResX: 320
            PlayResY: 180

            [V4+ Styles]
            Format: Name, Fontname, Fontsize, PrimaryColour, OutlineColour, BorderStyle, Outline, Alignment
            Style: Default,PingFang SC,40,&H00FFFFFF,&H00000000,1,2,5

            [Events]
            Format: Layer, Start, End, Style, Text
            Dialogue: 0,$start,$end,Default,{\move(320,90,0,90)}弹幕 burned in
        """.trimIndent()
        check((script as NSString).writeToFile(path, atomically = true, encoding = NSUTF8StringEncoding, error = null))
        return path
    }

    @Test
    fun `the subtitles filter draws the script's events with a system font`() = runInWorkDir { kit ->
        val visible = writeScript("visible.ass", start = "0:00:00.00", end = "0:00:05.00")
        val notYet = writeScript("later.ass", start = "0:01:00.00", end = "0:01:05.00")

        val plain = encode(kit, "plain.mp4", videoFilter = null)
        val withoutEvents = encode(kit, "later.mp4", "subtitles=filename=$notYet")
        val withEvents = encode(kit, "visible.mp4", "subtitles=filename=$visible")

        assertTrue(plain.isEqualToData(withoutEvents), "a script with no event on screen must leave the picture alone")
        assertFalse(plain.isEqualToData(withEvents), "the event was not drawn")
    }

    @Test
    fun `transcodes to hls segments with videotoolbox`() = runInWorkDir { kit ->
        val log = mutableListOf<String>()

        val result = kit.execute(
            listOf(
                "-hide_banner", "-nostdin", "-y",
                "-f", "lavfi", "-i", "testsrc2=size=640x360:rate=24:duration=3",
                "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000:duration=3",
                "-fps_mode", "cfr", "-c:v", "h264_videotoolbox", "-allow_sw", "1",
                "-b:v", "1M", "-g", "240", "-force_key_frames", "expr:gte(t,n_forced*1)",
                "-c:a", "aac", "-ac", "2",
                "-f", "hls", "-hls_time", "1", "-hls_list_size", "0", "-hls_flags", "temp_file",
                "-hls_segment_filename", "$workDir/seg%03d.ts", "$workDir/index.m3u8",
            ),
        ) { log += it.line }

        assertTrue(result.isSuccess, "ffmpeg failed with ${result.exitCode}:\n${log.joinToString("\n")}")
        val segments = NSFileManager.defaultManager.contentsOfDirectoryAtPath(workDir, error = null)
            .orEmpty().map { it.toString() }.filter { it.endsWith(".ts") }
        assertEquals(3, segments.size, "expected one segment per second, found $segments")
    }

    @Test
    fun `cancelling a running command returns promptly and leaves ffmpeg usable`() = runInWorkDir { kit ->
        val started = CompletableDeferred<Unit>()
        val failure = Failure()
        val job = launch(Dispatchers.Default) {
            try {
                kit.execute(
                    listOf(
                        "-hide_banner", "-nostdin", "-re",
                        "-f", "lavfi", "-i", "testsrc2=size=320x180:rate=24",
                        "-c:v", "mpeg4", "-f", "null", "-",
                    ),
                ) { started.complete(Unit) }
            } catch (e: CancellationException) {
                failure.value = e
                throw e
            }
        }
        started.await()
        delay(500)

        val stopTime = measureTime { job.cancelAndJoin() }

        assertTrue(failure.value is CancellationException)
        assertTrue(stopTime < 5.seconds, "took $stopTime to stop")
        assertTrue(kit.execute(listOf("-hide_banner", "-version")).isSuccess, "the next command must run normally")
    }

    private class Failure {
        @Volatile
        var value: Throwable? = null
    }
}
