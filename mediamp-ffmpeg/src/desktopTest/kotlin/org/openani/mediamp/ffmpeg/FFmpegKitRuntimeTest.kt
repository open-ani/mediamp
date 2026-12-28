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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

/**
 * Runs real FFmpeg commands through [FFmpegKit] against the runtime built for this host.
 *
 * The runtime directory comes from the `mediamp.ffmpeg.test.runtime.dir` system property,
 * which the build sets when the host's FFmpeg target is enabled. Without it (a build that
 * skips native targets) the tests have nothing to run against and pass vacuously.
 */
class FFmpegKitRuntimeTest {
    private val runtimeDir: File? = System.getProperty("mediamp.ffmpeg.test.runtime.dir")
        ?.let(::File)
        ?.takeIf { it.isDirectory }

    private val workDir: File = createTempDirectory("mediamp-ffmpeg-test").toFile()

    private fun runWithRuntime(block: suspend CoroutineScope.(kit: FFmpegKit) -> Unit) {
        val dir = runtimeDir ?: return println("FFmpeg runtime not built for this host, skipping")
        loadRuntime(dir)
        try {
            runBlocking { withTimeout(120.seconds) { block(FFmpegKit()) } }
        } finally {
            workDir.deleteRecursively()
        }
    }

    /** A one-second test picture and tone; small enough that software encoding is instant. */
    private val testInput = listOf(
        "-f", "lavfi", "-i", "testsrc2=size=320x180:rate=24:duration=1",
        "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000:duration=1",
    )

    /** Encodes [testInput] to one MP4, deterministically, optionally through [videoFilter]. */
    private suspend fun encode(kit: FFmpegKit, name: String, videoFilter: String?): ByteArray {
        val output = workDir.resolve(name)
        val args = buildList {
            addAll(listOf("-hide_banner", "-nostdin", "-y"))
            addAll(testInput)
            if (videoFilter != null) addAll(listOf("-vf", videoFilter))
            // Fixed quantizer, one thread, no timestamps in the container: equal pictures
            // give equal bytes.
            addAll(listOf("-c:v", "mpeg4", "-q:v", "5", "-threads", "1", "-c:a", "aac", "-bitexact"))
            addAll(listOf("-fflags", "+bitexact", "-f", "mp4", output.absolutePath))
        }
        val log = CopyOnWriteArrayList<String>()
        val result = kit.execute(args) { log += it.line }
        assertTrue(result.isSuccess, "ffmpeg failed with ${result.exitCode}:\n${log.joinToString("\n")}")
        return output.readBytes()
    }

    private fun writeScript(name: String, start: String, end: String): File =
        workDir.resolve(name).apply {
            writeText(
                """
                [Script Info]
                ScriptType: v4.00+
                PlayResX: 320
                PlayResY: 180

                [V4+ Styles]
                Format: Name, Fontname, Fontsize, PrimaryColour, OutlineColour, BorderStyle, Outline, Alignment
                Style: Default,Arial,40,&H00FFFFFF,&H00000000,1,2,5

                [Events]
                Format: Layer, Start, End, Style, Text
                Dialogue: 0,$start,$end,Default,{\move(320,90,0,90)}burned in
                """.trimIndent(),
            )
        }

    @Test
    fun `the subtitles filter draws the script's events into the picture`() = runWithRuntime { kit ->
        val font = systemFontFile() ?: return@runWithRuntime println("No font file found on this machine, skipping")
        val visible = writeScript("visible.ass", start = "0:00:00.00", end = "0:00:05.00")
        val notYet = writeScript("later.ass", start = "0:01:00.00", end = "0:01:05.00")
        fun filter(script: File) = "subtitles=filename=${filterPath(script)}:default_font=${filterPath(font)}"

        val plain = encode(kit, "plain.mp4", videoFilter = null)
        val withoutEvents = encode(kit, "later.mp4", filter(notYet))
        val withEvents = encode(kit, "visible.mp4", filter(visible))

        assertContentEquals(plain, withoutEvents, "a script with no event on screen must leave the picture alone")
        assertFalse(plain.contentEquals(withEvents), "the event was not drawn")
    }

    @Test
    fun `this platform's h264 encoders are part of the runtime`() = runWithRuntime { kit ->
        for (encoder in platformH264Encoders()) {
            val log = CopyOnWriteArrayList<String>()

            kit.execute(listOf("-hide_banner", "-h", "encoder=${encoder.name}")) { log += it.line }

            assertFalse(log.any { "is not recognized" in it }, "${encoder.name} is missing from the runtime")
        }
    }

    @Test
    fun `transcodes to hls segments with this platform's h264 encoder`() = runWithRuntime { kit ->
        val encoder = platformH264Encoders().first()
        val playlist = workDir.resolve("index.m3u8")
        val log = CopyOnWriteArrayList<String>()

        val result = kit.execute(
            buildList {
                addAll(listOf("-hide_banner", "-nostdin", "-y"))
                addAll(encoder.globalOptions)
                addAll(listOf("-f", "lavfi", "-i", "testsrc2=size=640x360:rate=24:duration=3"))
                addAll(listOf("-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000:duration=3"))
                encoder.uploadFilter?.let { addAll(listOf("-vf", it)) }
                addAll(listOf("-fps_mode", "cfr", "-c:v", encoder.name))
                addAll(encoder.options)
                addAll(listOf("-b:v", "1M", "-g", "240", "-force_key_frames", "expr:gte(t,n_forced*1)"))
                addAll(listOf("-c:a", "aac", "-ac", "2"))
                addAll(listOf("-f", "hls", "-hls_time", "1", "-hls_list_size", "0", "-hls_flags", "temp_file"))
                addAll(listOf("-hls_segment_filename", workDir.resolve("seg%03d.ts").absolutePath))
                add(playlist.absolutePath)
            },
        ) { log += it.line }

        val output = log.joinToString("\n")
        // Whether an encoder can be *used* depends on the machine: a GPU and its driver on
        // Linux, the Media Foundation feature on Windows Server and N editions.
        if (!result.isSuccess && !encoder.alwaysUsable) {
            return@runWithRuntime println("${encoder.name} is not usable on this machine:\n$output")
        }
        assertTrue(result.isSuccess, "ffmpeg failed with ${result.exitCode}:\n$output")
        val segments = workDir.listFiles { file -> file.extension == "ts" }.orEmpty()
        assertEquals(3, segments.size, "expected one segment per second:\n$output")
        assertTrue(segments.all { it.length() > 0 })
        assertEquals(3, playlist.readLines().count { it.startsWith("#EXTINF") })
    }

    @Test
    fun `cancelling a running command returns promptly and leaves ffmpeg usable`() = runWithRuntime { kit ->
        val started = CompletableDeferred<Unit>()
        var failure: Throwable? = null
        val job = launch(Dispatchers.Default) {
            try {
                kit.execute(endlessCommand) { started.complete(Unit) }
            } catch (e: CancellationException) {
                failure = e
                throw e
            }
        }
        started.await()
        delay(500) // let it get past opening its input and into the transcode loop

        val stopTime = measureTime { job.cancelAndJoin() }

        assertTrue(failure is CancellationException)
        assertTrue(stopTime < 5.seconds, "took $stopTime to stop")
        assertTrue(kit.execute(listOf("-hide_banner", "-version")).isSuccess, "the next command must run normally")
    }

    @Test
    fun `cancelling a command that is still opening its input returns promptly`() = runWithRuntime { kit ->
        StallingHttpServer(body = ByteArray(0)).use { server ->
            val job = launch(Dispatchers.Default) {
                kit.execute(listOf("-hide_banner", "-nostdin", "-i", server.url, "-f", "null", "-"))
            }
            server.awaitRequest()
            delay(300) // FFmpeg is now waiting for a response that never comes

            val stopTime = measureTime { job.cancelAndJoin() }

            assertTrue(stopTime < 5.seconds, "took $stopTime to stop")
        }
    }

    @Test
    fun `cancelling a command that is blocked reading its input returns promptly`() = runWithRuntime { kit ->
        val stream = workDir.resolve("stream.ts")
        val made = kit.execute(
            listOf("-hide_banner", "-nostdin", "-y") + testInput +
                listOf("-c:v", "mpeg4", "-q:v", "5", "-c:a", "aac", "-f", "mpegts", stream.absolutePath),
        )
        assertTrue(made.isSuccess)
        val bytes = stream.readBytes()

        // The whole stream but its last packets: FFmpeg opens it, starts transcoding, and
        // then waits for the rest.
        StallingHttpServer(body = bytes.copyOf(bytes.size - 2 * 188)).use { server ->
            val transcoding = CompletableDeferred<Unit>()
            val job = launch(Dispatchers.Default) {
                kit.execute(
                    listOf(
                        "-hide_banner", "-nostdin", "-probesize", "32k", "-analyzeduration", "0",
                        "-i", server.url, "-c", "copy", "-f", "null", "-",
                    ),
                ) { if ("Stream mapping" in it.line) transcoding.complete(Unit) }
            }
            transcoding.await()
            delay(500) // long enough to have read everything the server gave

            val stopTime = measureTime { job.cancelAndJoin() }

            assertTrue(stopTime < 5.seconds, "took $stopTime to stop")
        }
    }

    @Test
    fun `a command cancelled before it started does not affect the following one`() = runWithRuntime { kit ->
        val job = launch(Dispatchers.Default) { kit.execute(endlessCommand) }
        job.cancelAndJoin()

        val encoded = encode(kit, "after-cancel.mp4", videoFilter = null)

        assertTrue(encoded.isNotEmpty())
    }

    @Test
    fun `a call made while another command runs is pending until that one returns`() = runWithRuntime { kit ->
        val started = CompletableDeferred<Unit>()
        val running = launch(Dispatchers.Default) { kit.execute(endlessCommand) { started.complete(Unit) } }
        started.await()

        val queued = async(Dispatchers.Default) { kit.execute(listOf("-hide_banner", "-version")) }
        FFmpegKit.pendingExecutions.first { it == 1 }
        assertTrue(queued.isActive)

        running.cancelAndJoin()

        assertTrue(queued.await().isSuccess)
        assertEquals(0, FFmpegKit.pendingExecutions.value)
    }

    @Test
    fun `log lines go to the command's own handler and to the process-wide one`() = runWithRuntime { kit ->
        val global = CopyOnWriteArrayList<String>()
        val own = CopyOnWriteArrayList<String>()
        FFmpegKit.setLogHandler { global += it.line }
        try {
            // No output file: FFmpeg describes the input, then fails.
            val result = kit.execute(listOf("-hide_banner", "-nostdin") + testInput) { own += it.line }

            assertFalse(result.isSuccess)
            assertTrue(own.any { "At least one output file must be specified" in it }, own.joinToString("\n"))
            assertTrue(own.any { "Input #0, lavfi" in it }, own.joinToString("\n"))
            assertEquals(own.toList(), global.toList())
        } finally {
            FFmpegKit.setLogHandler(null)
        }
    }

    /** Never ends by itself: an unbounded source read at its native rate. */
    private val endlessCommand = listOf(
        "-hide_banner", "-nostdin", "-re",
        "-f", "lavfi", "-i", "testsrc2=size=320x180:rate=24",
        "-c:v", "mpeg4", "-f", "null", "-",
    )

    private class H264Encoder(
        val name: String,
        val globalOptions: List<String> = emptyList(),
        val options: List<String> = emptyList(),
        /** Filter chain that moves software frames to where the encoder takes them from. */
        val uploadFilter: String? = null,
        val alwaysUsable: Boolean = false,
    )

    /** The encoders this host's runtime is built with, the one to try first leading. */
    private fun platformH264Encoders(): List<H264Encoder> {
        val os = System.getProperty("os.name").lowercase()
        return when {
            // -allow_sw: virtual machines have no hardware encoder.
            "mac" in os -> listOf(
                H264Encoder("h264_videotoolbox", options = listOf("-allow_sw", "1"), alwaysUsable = true),
            )

            "win" in os -> listOf(H264Encoder("h264_mf"))

            else -> listOf(
                H264Encoder(
                    "h264_vaapi",
                    globalOptions = listOf("-vaapi_device", "/dev/dri/renderD128"),
                    uploadFilter = "format=nv12,hwupload",
                ),
                H264Encoder("h264_nvenc"),
            )
        }
    }

    /**
     * Answers one HTTP request with [body] and then neither sends more nor closes the
     * connection, like a source that stopped delivering.
     */
    private class StallingHttpServer(private val body: ByteArray) : AutoCloseable {
        private val socket = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        private val requested = CompletableDeferred<Unit>()
        private val connections = CopyOnWriteArrayList<Socket>()
        val url: String = "http://127.0.0.1:${socket.localPort}/stream.ts"

        private val acceptor = thread(isDaemon = true) {
            try {
                while (true) {
                    val connection = socket.accept().also { connections += it }
                    val reader = connection.getInputStream().bufferedReader()
                    while (reader.readLine().orEmpty().isNotEmpty()) Unit
                    requested.complete(Unit)
                    if (body.isNotEmpty()) {
                        connection.getOutputStream().run {
                            write("HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\n\r\n".toByteArray())
                            write(body)
                            flush()
                        }
                    }
                }
            } catch (_: IOException) {
                // closed
            }
        }

        suspend fun awaitRequest() = requested.await()

        override fun close() {
            socket.close()
            connections.forEach(Socket::close)
            acceptor.join()
        }
    }

    private companion object {
        private var loadedFrom: File? = null

        @Synchronized
        fun loadRuntime(dir: File) {
            if (loadedFrom == null) {
                preloadLinuxLibraries(dir)
                FFmpegKit.setRuntimeLibraryDirectory(dir.absolutePath, extractRuntimeLibrary = false)
                loadedFrom = dir
            }
        }

        /**
         * The Linux build stores each FFmpeg library under its link name (`libavcodec.so`),
         * while the libraries and the JNI wrapper ask for each other by soname
         * (`libavcodec.so.62`) and carry no search path of their own: loading the wrapper from
         * this directory finds none of them. Loading the libraries first, each after the ones
         * it depends on, makes the directory usable, because the dynamic linker answers a
         * request for a soname with a library it has already loaded.
         */
        private fun preloadLinuxLibraries(dir: File) {
            if ("linux" !in System.getProperty("os.name").lowercase()) return
            for (name in listOf("avutil", "swresample", "swscale", "avcodec", "avformat", "avfilter", "avdevice")) {
                System.load(dir.resolve("lib$name.so").absolutePath)
            }
        }

        /**
         * A path as a filter option value: backslashes become slashes, and the characters
         * the filter graph syntax gives a meaning to (the colon of a drive letter, quotes)
         * are escaped for both of its parsing levels.
         */
        fun filterPath(file: File): String = file.absolutePath
            .replace('\\', '/')
            .replace(":", "\\\\:")
            .replace("'", "\\\\\\'")

        fun systemFontFile(): File? = listOf(
            "/System/Library/Fonts/Supplemental/Arial.ttf",
            "/System/Library/Fonts/Helvetica.ttc",
            "C:/Windows/Fonts/arial.ttf",
            "/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf",
            "/usr/share/fonts/TTF/DejaVuSans.ttf",
            "/usr/share/fonts/dejavu/DejaVuSans.ttf",
            "/usr/share/fonts/truetype/liberation/LiberationSans-Regular.ttf",
        ).map(::File).firstOrNull(File::isFile)
            ?: File("/usr/share/fonts").walkTopDown().firstOrNull { it.extension in setOf("ttf", "otf", "ttc") }
    }
}
