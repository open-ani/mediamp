/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * Use of this source code is governed by the Apache License version 2 license, which can be found at the following link.
 *
 * https://github.com/open-ani/mediamp/blob/main/LICENSE
 */

package nativebuild

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class MachOLoadCommandsTest {
    @Test
    fun readsStrongAndWeakDylibLoads() {
        val machO = thinMachO64(
            dylibCommand(0xc, "@loader_path/libavutil.60.dylib"),
            segmentLikeCommand(),
            dylibCommand(0x80000018.toInt(), "/usr/lib/libhvf.dylib"),
            dylibCommand(0xc, "/usr/lib/libSystem.B.dylib"),
        )

        assertEquals(
            listOf(
                MachODylibLoad("@loader_path/libavutil.60.dylib", weak = false),
                MachODylibLoad("/usr/lib/libhvf.dylib", weak = true),
                MachODylibLoad("/usr/lib/libSystem.B.dylib", weak = false),
            ),
            parseMachODylibLoads(machO),
        )
    }

    @Test
    fun readsEverySliceOfUniversalBinaries() {
        val arm64 = thinMachO64(dylibCommand(0xc, "/usr/lib/libhvf.dylib"))
        val x86 = thinMachO64(dylibCommand(0x80000018.toInt(), "/usr/lib/libhvf.dylib"))

        assertEquals(
            listOf(
                MachODylibLoad("/usr/lib/libhvf.dylib", weak = false),
                MachODylibLoad("/usr/lib/libhvf.dylib", weak = true),
            ),
            parseMachODylibLoads(fatBinary(arm64, x86)),
        )
    }

    @Test
    fun ignoresFilesThatAreNotMachO() {
        assertNull(parseMachODylibLoads("not a binary".toByteArray()))
        // A Java class file starts with the same bytes as a universal binary.
        val classFile = byteArrayOf(0xca.toByte(), 0xfe.toByte(), 0xba.toByte(), 0xbe.toByte(), 0, 0, 0, 65) +
            ByteArray(16)
        assertNull(parseMachODylibLoads(classFile))
    }

    @Test
    fun reportsOnlyStrongLoadsOfWeakOnlyLibraries() {
        val jar = jarOf(
            "libavdevice.62.dylib" to thinMachO64(dylibCommand(0xc, "/usr/lib/libhvf.dylib")),
            "libavfilter.11.dylib" to thinMachO64(dylibCommand(0x80000018.toInt(), "/usr/lib/libhvf.dylib")),
            "libavutil.60.dylib" to thinMachO64(dylibCommand(0xc, "/usr/lib/libSystem.B.dylib")),
            "ffmpeg-natives.txt" to "libavutil.60.dylib\n".toByteArray(),
        )

        assertEquals(
            listOf("libavdevice.62.dylib: /usr/lib/libhvf.dylib"),
            findStrongLoadsOfWeakOnlyLibraries(jar, MACOS_WEAK_ONLY_SYSTEM_LIBRARIES),
        )
    }

    @Test
    fun failsWhenTheJarHoldsNoMachOFile() {
        val jar = jarOf("ffmpeg-natives.txt" to "libavutil.60.dylib\n".toByteArray())

        assertFailsWith<IllegalArgumentException> {
            findStrongLoadsOfWeakOnlyLibraries(jar, MACOS_WEAK_ONLY_SYSTEM_LIBRARIES)
        }
    }

    private fun dylibCommand(command: Int, name: String): ByteArray {
        val nameBytes = name.toByteArray() + byteArrayOf(0)
        val size = (24 + nameBytes.size + 7) / 8 * 8
        return ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(command)
            .putInt(size)
            .putInt(24) // name offset
            .putInt(2) // timestamp
            .putInt(0x10000) // current version
            .putInt(0x10000) // compatibility version
            .put(nameBytes)
            .array()
    }

    /** An unrelated load command (LC_SEGMENT_64 with no sections) between the dylib commands. */
    private fun segmentLikeCommand(): ByteArray =
        ByteBuffer.allocate(72).order(ByteOrder.LITTLE_ENDIAN).putInt(0x19).putInt(72).array()

    private fun thinMachO64(vararg commands: ByteArray): ByteArray {
        val header = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0xfeedfacf.toInt())
            .putInt(0x0100000c) // CPU_TYPE_ARM64
            .putInt(0)
            .putInt(6) // MH_DYLIB
            .putInt(commands.size)
            .putInt(commands.sumOf { it.size })
            .putInt(0)
            .putInt(0)
            .array()
        return commands.fold(header) { acc, command -> acc + command }
    }

    private fun fatBinary(vararg slices: ByteArray): ByteArray {
        val headerSize = 8 + slices.size * 20
        val header = ByteBuffer.allocate(headerSize).order(ByteOrder.BIG_ENDIAN)
            .putInt(0xcafebabe.toInt())
            .putInt(slices.size)
        var offset = headerSize
        slices.forEach { slice ->
            header.putInt(0x0100000c).putInt(0).putInt(offset).putInt(slice.size).putInt(0)
            offset += slice.size
        }
        return slices.fold(header.array()) { acc, slice -> acc + slice }
    }

    private fun jarOf(vararg entries: Pair<String, ByteArray>): java.io.File {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            entries.forEach { (name, content) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(content)
                zip.closeEntry()
            }
        }
        return Files.createTempFile("macos-runtime", ".jar").toFile().apply {
            deleteOnExit()
            writeBytes(bytes.toByteArray())
        }
    }
}
