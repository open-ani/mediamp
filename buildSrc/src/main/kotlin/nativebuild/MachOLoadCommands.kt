/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * Use of this source code is governed by the Apache License version 2 license, which can be found at the following link.
 *
 * https://github.com/open-ani/mediamp/blob/main/LICENSE
 */

package nativebuild

import org.gradle.api.DefaultTask
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.SetProperty
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipFile

/**
 * System libraries that macOS runtimes may only load weakly, because they are newer than the
 * deployment target (macOS 12.0). A strong `LC_LOAD_DYLIB` on one of them makes dyld refuse to
 * load the library, and with it mpv or FFmpeg, on every older macOS.
 *
 * - `/usr/lib/libhvf.dylib`: rasterizes HVF glyphs for FreeType, shipped since macOS 15.4.
 */
internal val MACOS_WEAK_ONLY_SYSTEM_LIBRARIES: Set<String> = setOf("/usr/lib/libhvf.dylib")

/** A dylib a Mach-O image depends on, and whether the dependency is weak. */
internal data class MachODylibLoad(val path: String, val weak: Boolean)

private const val MH_MAGIC = 0xfeedface.toInt()
private const val MH_MAGIC_64 = 0xfeedfacf.toInt()
private const val MH_CIGAM = 0xcefaedfe.toInt()
private const val MH_CIGAM_64 = 0xcffaedfe.toInt()
private const val FAT_MAGIC = 0xcafebabe.toInt()
private const val FAT_MAGIC_64 = 0xcafebabf.toInt()

private const val LC_LOAD_DYLIB = 0xc
private const val LC_LAZY_LOAD_DYLIB = 0x20
private const val LC_LOAD_WEAK_DYLIB = 0x80000018.toInt()
private const val LC_REEXPORT_DYLIB = 0x8000001f.toInt()
private const val LC_LOAD_UPWARD_DYLIB = 0x80000023.toInt()

/**
 * Reads the dylib load commands of a Mach-O file, of every slice for a universal binary.
 * Returns null if [bytes] is not a Mach-O file. Parsing the load commands directly, rather
 * than reading `otool` output, lets the check run on any build host.
 */
internal fun parseMachODylibLoads(bytes: ByteArray): List<MachODylibLoad>? {
    if (bytes.size < 8) return null
    val magic = ByteBuffer.wrap(bytes, 0, 4).order(ByteOrder.BIG_ENDIAN).int
    return when (magic) {
        FAT_MAGIC, FAT_MAGIC_64 -> {
            val header = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
            val count = header.getInt(4)
            // Java class files share FAT_MAGIC; they have a small minor/major version here
            // instead of an architecture count.
            if (count <= 0 || count > 64) return null
            val entrySize = if (magic == FAT_MAGIC_64) 32 else 20
            (0 until count).flatMap { index ->
                val entry = 8 + index * entrySize
                if (entry + entrySize > bytes.size) return null
                val offset: Long
                val size: Long
                if (magic == FAT_MAGIC_64) {
                    offset = header.getLong(entry + 8)
                    size = header.getLong(entry + 16)
                } else {
                    offset = header.getInt(entry + 8).toLong() and 0xffffffffL
                    size = header.getInt(entry + 12).toLong() and 0xffffffffL
                }
                if (offset + size > bytes.size) return null
                parseThinMachO(bytes.copyOfRange(offset.toInt(), (offset + size).toInt())) ?: return null
            }
        }

        else -> parseThinMachO(bytes)
    }
}

private fun parseThinMachO(bytes: ByteArray): List<MachODylibLoad>? {
    if (bytes.size < 28) return null
    val order = when (ByteBuffer.wrap(bytes, 0, 4).order(ByteOrder.BIG_ENDIAN).int) {
        MH_MAGIC, MH_MAGIC_64 -> ByteOrder.BIG_ENDIAN
        MH_CIGAM, MH_CIGAM_64 -> ByteOrder.LITTLE_ENDIAN
        else -> return null
    }
    val buffer = ByteBuffer.wrap(bytes).order(order)
    val is64 = buffer.getInt(0) == MH_MAGIC_64
    val commandCount = buffer.getInt(16)
    var position = if (is64) 32 else 28
    val loads = mutableListOf<MachODylibLoad>()
    repeat(commandCount) {
        if (position + 8 > bytes.size) return null
        val command = buffer.getInt(position)
        val commandSize = buffer.getInt(position + 4)
        if (commandSize < 8 || position + commandSize > bytes.size) return null
        when (command) {
            LC_LOAD_DYLIB, LC_LAZY_LOAD_DYLIB, LC_LOAD_WEAK_DYLIB, LC_REEXPORT_DYLIB, LC_LOAD_UPWARD_DYLIB -> {
                val nameOffset = buffer.getInt(position + 8)
                if (nameOffset < 8 || nameOffset >= commandSize) return null
                val nameStart = position + nameOffset
                val nameEnd = (nameStart until position + commandSize)
                    .firstOrNull { bytes[it] == 0.toByte() } ?: (position + commandSize)
                loads += MachODylibLoad(
                    path = String(bytes, nameStart, nameEnd - nameStart, Charsets.UTF_8),
                    weak = command == LC_LOAD_WEAK_DYLIB,
                )
            }
        }
        position += commandSize
    }
    return loads
}

/**
 * Returns one line per Mach-O entry of [runtimeJar] that strongly loads one of [weakOnlyLibraries].
 * Fails if the jar holds no Mach-O file at all, so a packaging change cannot silently skip the check.
 */
internal fun findStrongLoadsOfWeakOnlyLibraries(
    runtimeJar: File,
    weakOnlyLibraries: Set<String>,
): List<String> {
    require(runtimeJar.isFile) { "macOS runtime jar not found at ${runtimeJar.absolutePath}" }
    val violations = mutableListOf<String>()
    var machOCount = 0
    ZipFile(runtimeJar).use { zip ->
        zip.entries().asSequence()
            .filterNot { it.isDirectory }
            .forEach { entry ->
                val loads = parseMachODylibLoads(zip.getInputStream(entry).use { it.readBytes() })
                    ?: return@forEach
                machOCount++
                loads.filter { !it.weak && it.path in weakOnlyLibraries }
                    .forEach { violations += "${entry.name}: ${it.path}" }
            }
    }
    require(machOCount > 0) { "No Mach-O files found in ${runtimeJar.absolutePath}" }
    return violations
}

/**
 * Fails the build if a macOS runtime jar loads a library from [MACOS_WEAK_ONLY_SYSTEM_LIBRARIES]
 * without `LC_LOAD_WEAK_DYLIB`. Such a runtime only loads on macOS versions that ship the library.
 */
abstract class VerifyMacosWeakSystemLibrariesTask : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val runtimeJar: RegularFileProperty

    @get:Input
    abstract val weakOnlyLibraries: SetProperty<String>

    @TaskAction
    fun verify() {
        val jar = runtimeJar.get().asFile
        val libraries = weakOnlyLibraries.get()
        val violations = findStrongLoadsOfWeakOnlyLibraries(jar, libraries)
        require(violations.isEmpty()) {
            "macOS runtime loads libraries that older macOS versions do not have without LC_LOAD_WEAK_DYLIB. " +
                "dyld refuses to load these files there:\n" + violations.joinToString("\n")
        }
        logger.lifecycle("Verified that ${jar.name} loads ${libraries.joinToString()} only weakly")
    }
}
