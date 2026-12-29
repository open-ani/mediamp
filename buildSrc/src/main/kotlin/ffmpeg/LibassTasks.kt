/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * Use of this source code is governed by the Apache License version 2 license, which can be found at the following link.
 *
 * https://github.com/open-ani/mediamp/blob/main/LICENSE
 */

package ffmpeg

import Os
import nativebuild.AndroidAbi
import nativebuild.androidNdkHostTag
import nativebuild.copyTreeRecursively
import nativebuild.makePkgConfigRelocatable
import nativebuild.pathForShell
import nativebuild.recreateDirectory
import nativebuild.resolveNdkDir
import nativebuild.shellQuote
import nativebuild.shellScriptWithExports
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations
import java.io.File
import javax.inject.Inject

internal fun missingLibassSourceTreeMessage(sourceDir: File): String = """
    libass source tree is missing at ${sourceDir.absolutePath}.

    The libass sources are a git submodule and have not been checked out.

    If you already cloned this repository, run:
      git submodule update --init --recursive mediamp-ffmpeg/libass

    For a fresh checkout, clone with submodules:
      git clone --recursive git@github.com:open-ani/mediamp.git
""".trimIndent()

/**
 * libass's three library dependencies as Meson wrap files, keyed by their path under the
 * staged libass source tree. Each pins one upstream release tarball by hash; the entries
 * are WrapDB's, which add nothing to the upstream sources (all three ship their own Meson
 * build). Meson downloads them while configuring libass.
 */
internal val libassDependencyWraps: Map<String, String> = mapOf(
    "subprojects/freetype2.wrap" to """
        [wrap-file]
        directory = freetype-2.15.0
        source_url = https://download.savannah.gnu.org/releases/freetype/freetype-2.15.0.tar.xz
        source_fallback_url = https://wrapdb.mesonbuild.com/v2/freetype2_2.15.0-1/get_source/freetype-2.15.0.tar.xz
        source_filename = freetype-2.15.0.tar.xz
        source_hash = 93cd47eb719c325107f2d3cf087d06299e944c3b48a40b55537302304dea1dd5

        [provide]
        dependency_names = freetype2
    """.trimIndent(),
    "subprojects/fribidi.wrap" to """
        [wrap-file]
        directory = fribidi-1.0.18
        source_url = https://github.com/fribidi/fribidi/releases/download/v1.0.18/fribidi-1.0.18.tar.xz
        source_fallback_url = https://wrapdb.mesonbuild.com/v2/fribidi_1.0.18-1/get_source/fribidi-1.0.18.tar.xz
        source_filename = fribidi-1.0.18.tar.xz
        source_hash = 1de5e8073d035388b71d0b2d452b1da1f8caeea8a7702997b401fe1b6250727f

        [provide]
        dependency_names = fribidi
    """.trimIndent(),
    "subprojects/harfbuzz.wrap" to """
        [wrap-file]
        directory = harfbuzz-13.0.1
        source_url = https://github.com/harfbuzz/harfbuzz/releases/download/13.0.1/harfbuzz-13.0.1.tar.xz
        source_fallback_url = https://wrapdb.mesonbuild.com/v2/harfbuzz_13.0.1-1/get_source/harfbuzz-13.0.1.tar.xz
        source_filename = harfbuzz-13.0.1.tar.xz
        source_hash = 3553d943401c34ab9b8c75f35cdb8452ca660233b0e9d4a22395ce5245484bd7

        [provide]
        dependency_names = harfbuzz
    """.trimIndent(),
)

/**
 * `meson setup` arguments shared by every target: static libraries only, the three
 * dependencies always from the pinned wraps (never from the build machine), and every
 * optional feature of theirs that would add a further dependency switched off.
 *
 * HarfBuzz is C++ but is built so that it needs no C++ runtime (its default), which is what
 * lets FFmpeg link the result with the C compiler driver on every platform.
 */
internal val libassCommonMesonArgs: List<String> = listOf(
    "--buildtype=release",
    "--default-library=static",
    // Debian/Ubuntu meson defaults libdir to the multiarch subdirectory; FFmpeg's
    // configure looks in a flat lib/.
    "--libdir=lib",
    "--force-fallback-for=freetype2,fribidi,harfbuzz",
    "-Dfontconfig=disabled",
    "-Dlibunibreak=disabled",
    // A target without Core Text or DirectWrite (Linux, Android) still builds: callers
    // name a font file through the subtitles filter's default_font option.
    "-Drequire-system-font-provider=false",
    "-Dtest=disabled",
    "-Dcompare=disabled",
    "-Dprofile=disabled",
    "-Dfuzz=disabled",
    "-Dcheckasm=disabled",
    "-Dfreetype2:zlib=disabled",
    "-Dfreetype2:png=disabled",
    "-Dfreetype2:bzip2=disabled",
    "-Dfreetype2:brotli=disabled",
    "-Dfreetype2:harfbuzz=disabled",
    "-Dfreetype2:tests=disabled",
    "-Dharfbuzz:icu=disabled",
    "-Dharfbuzz:chafa=disabled",
    "-Dharfbuzz:raster=disabled",
    "-Dharfbuzz:vector=disabled",
    "-Dharfbuzz:subset=disabled",
    "-Dharfbuzz:utilities=disabled",
    "-Dharfbuzz:introspection=disabled",
    "-Dharfbuzz:docs=disabled",
    "-Dfribidi:bin=false",
    "-Dfribidi:docs=false",
    "-Dfribidi:tests=false",
)

/**
 * Builds libass with FreeType, FriBidi and HarfBuzz as static libraries and installs them
 * into one prefix. FFmpeg links them statically into `libavfilter` for the `subtitles`
 * filter, so the runtime layout does not change: no extra shared library to ship.
 *
 * A single task (stage + setup + compile + install), like [Dav1dBuildTask]: it is the
 * cache boundary for the FFmpeg build, which keys on this install directory.
 */
@CacheableTask
abstract class LibassBuildTask : DefaultTask() {
    /** libass submodule source content. */
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sourceDir: DirectoryProperty

    /** Wrap files written into the staged source, relative path to content. */
    @get:Input
    abstract val wrapFiles: MapProperty<String, String>

    @get:Input
    abstract val mesonArgs: ListProperty<String>

    /**
     * Libraries to link weakly wherever the installed pkg-config files pass them on:
     * `-l<name>` becomes `-Wl,-weak-l<name>`. FreeType links the system's libhvf with a plain
     * `-lhvf`; see [FfmpegBuildTarget.libassWeakLinkedLibraries].
     */
    @get:Input
    abstract val weakLinkedLibraries: ListProperty<String>

    /**
     * Meson cross file for cross-compiled targets, absent for native builds. It names
     * machine-level tool locations (NDK, Xcode), which is as acceptable in the cache key
     * as it is in FFmpeg's configure flags.
     */
    @get:Input
    @get:Optional
    abstract val crossFileContent: Property<String>

    @get:Input
    abstract val shell: Property<String>

    @get:Input
    abstract val envVars: MapProperty<String, String>

    @get:Input
    abstract val hostOsName: Property<String>

    @get:Input
    abstract val msys2Packages: ListProperty<String>

    @get:Input
    abstract val msysSubsystem: Property<String>

    /** See [nativebuild.ToolchainFingerprintValueSource]. */
    @get:Input
    abstract val toolchainFingerprint: Property<String>

    /** Staged source and Meson scratch directory; not an input or output. */
    @get:Internal
    abstract val buildDirPath: DirectoryProperty

    /** Downloaded wrap tarballs, shared by all targets so each is fetched once. */
    @get:Internal
    abstract val packageCacheDir: DirectoryProperty

    @get:OutputDirectory
    abstract val installDir: DirectoryProperty

    @get:OutputFile
    abstract val buildStamp: RegularFileProperty

    /** Tool location, not content input: versions are captured by the toolchain fingerprint. */
    @get:Internal
    abstract val msys2Dir: DirectoryProperty

    @get:Inject
    abstract val execOperations: ExecOperations

    @TaskAction
    fun run() {
        val source = sourceDir.get().asFile
        val buildRoot = buildDirPath.get().asFile
        val stagedSource = buildRoot.resolve("source")
        val mesonBuildDir = buildRoot.resolve("meson")
        val install = installDir.get().asFile
        val windowsMsys = hostOsName.get() == "Windows"

        require(source.resolve("meson.build").isFile) {
            missingLibassSourceTreeMessage(source)
        }

        val env = envVars.get().toMutableMap()
        if (windowsMsys) {
            val msys2Root = msys2Dir.orNull?.asFile
                ?: error("MSYS2 directory must be configured for Windows libass builds.")
            val packages = msys2Packages.get()
            if (packages.isNotEmpty()) {
                logger.lifecycle("Ensuring MSYS2 packages: ${packages.joinToString()}")
                execOperations.exec {
                    commandLine(
                        shell.get(),
                        "-l",
                        "-c",
                        "pacman -S --needed --noconfirm ${packages.joinToString(" ")}",
                    )
                    environment(envVars.get())
                    workingDir = msys2Root
                }
            }
            // Meson downloads the wraps with MSYS2's Python, which needs to be pointed at
            // MSYS2's CA bundle.
            val subsystem = msysSubsystem.get()
            val certFile = msys2Root.resolve("$subsystem/etc/ssl/cert.pem")
            val certDir = msys2Root.resolve("$subsystem/etc/ssl/certs")
            if (certFile.isFile) env["SSL_CERT_FILE"] = pathForShell(certFile, windowsMsys)
            if (certDir.isDirectory) env["SSL_CERT_DIR"] = pathForShell(certDir, windowsMsys)
        }

        // The wraps unpack next to the source, so build from a copy and keep the submodule
        // checkout clean.
        recreateDirectory(buildRoot)
        recreateDirectory(install)
        copyTreeRecursively(source, stagedSource)
        wrapFiles.get().forEach { (relativePath, content) ->
            val file = stagedSource.resolve(relativePath)
            file.parentFile.mkdirs()
            file.writeText(content.trim() + "\n")
        }
        val packageCache = packageCacheDir.get().asFile.apply { mkdirs() }
        env["MESON_PACKAGE_CACHE_DIR"] = pathForShell(packageCache, windowsMsys)

        val crossFile = crossFileContent.orNull?.takeIf { it.isNotBlank() }?.let { content ->
            buildRoot.resolve("crossfile.txt").also { it.writeText(content + "\n") }
        }
        // Meson validates --prefix against the *target* system's path rules on cross
        // builds, so a Windows host cannot pass its own absolute path when targeting
        // Android. Cross builds therefore configure prefix=/ and install with --destdir;
        // the installed layout is the same, and the pkg-config files are made relative to
        // their own location below either way. MSYS2 would rewrite a bare `/` argument
        // into the msys root's Windows path, hence the exclusion.
        if (crossFile != null && windowsMsys) {
            env["MSYS2_ARG_CONV_EXCL"] = "--prefix="
        }

        val setupArgs = buildList {
            add("setup")
            add(pathForShell(mesonBuildDir, windowsMsys))
            add(pathForShell(stagedSource, windowsMsys))
            if (crossFile != null) {
                add("--prefix=/")
                add("--cross-file")
                add(pathForShell(crossFile, windowsMsys))
            } else {
                add("--prefix")
                add(pathForShell(install, windowsMsys))
            }
            addAll(mesonArgs.get())
        }.joinToString(" ") { shellQuote(it) }
        val quotedBuildDir = shellQuote(pathForShell(mesonBuildDir, windowsMsys))
        val installCommand = if (crossFile != null) {
            "meson install -C $quotedBuildDir --destdir ${shellQuote(pathForShell(install, windowsMsys))}"
        } else {
            "meson install -C $quotedBuildDir"
        }

        execOperations.exec {
            commandLine(
                shell.get(),
                "-l",
                "-c",
                shellScriptWithExports(
                    env,
                    "meson $setupArgs && meson compile -C $quotedBuildDir && $installCommand",
                ),
            )
            environment(env)
        }

        require(install.resolve("lib/pkgconfig/libass.pc").isFile) {
            "libass install did not produce lib/pkgconfig/libass.pc under ${install.absolutePath}"
        }
        makePkgConfigRelocatable(install, logger)
        weakLinkPkgConfigLibraries(install.resolve("lib/pkgconfig"), weakLinkedLibraries.get())
        buildStamp.get().asFile.writeText(System.currentTimeMillis().toString())
        logger.lifecycle("libass installed to: ${install.absolutePath}")
    }
}

/**
 * Rewrites every `-l<name>` of [libraries] in the `.pc` files of [pkgConfigDir] to
 * `-Wl,-weak-l<name>`, so whatever links through these files loads the library weakly.
 */
internal fun weakLinkPkgConfigLibraries(pkgConfigDir: File, libraries: List<String>) {
    if (libraries.isEmpty() || !pkgConfigDir.isDirectory) return
    pkgConfigDir.listFiles()
        ?.filter { it.isFile && it.extension == "pc" }
        .orEmpty()
        .forEach { pcFile ->
            val original = pcFile.readText()
            val rewritten = weakLinkLibrariesInPkgConfig(original, libraries)
            if (rewritten != original) pcFile.writeText(rewritten)
        }
}

/** Replaces each whole `-l<name>` token of [libraries] in [content] with `-Wl,-weak-l<name>`. */
internal fun weakLinkLibrariesInPkgConfig(content: String, libraries: List<String>): String =
    libraries.fold(content) { text, library ->
        Regex("""(?<=^|\s)-l${Regex.escape(library)}(?=\s|$)""", RegexOption.MULTILINE)
            .replace(text, "-Wl,-weak-l$library")
    }

// ---------------------------------------------------------------------------------------
// Meson cross files
// ---------------------------------------------------------------------------------------

/**
 * Cross builds must not see the build machine's pkg-config packages: a dependency Meson
 * finds there (libpng, say) would be compiled against with the target compiler.
 */
private const val EMPTY_PKG_CONFIG_LIBDIR = "/nonexistent-mediamp-pkgconfig"

/** Meson cross file for one iOS slice, driving the SDK's clang through `xcrun`. */
internal fun iosMesonCrossFile(sdk: String, versionMinFlag: String): String {
    val args = "['-arch', 'arm64', '$versionMinFlag']"
    return """
        [binaries]
        c = ['xcrun', '--sdk', '$sdk', 'clang']
        cpp = ['xcrun', '--sdk', '$sdk', 'clang++']
        ar = ['xcrun', '--sdk', '$sdk', 'ar']
        strip = ['xcrun', '--sdk', '$sdk', 'strip']
        ranlib = ['xcrun', '--sdk', '$sdk', 'ranlib']
        pkg-config = 'pkg-config'

        [built-in options]
        c_args = $args
        cpp_args = $args
        c_link_args = $args
        cpp_link_args = $args

        [properties]
        pkg_config_libdir = ['$EMPTY_PKG_CONFIG_LIBDIR']
        needs_exe_wrapper = true

        [host_machine]
        system = 'darwin'
        subsystem = '${if (sdk == "iphonesimulator") "ios-simulator" else "ios"}'
        cpu_family = 'aarch64'
        cpu = 'aarch64'
        endian = 'little'
    """.trimIndent()
}

/**
 * Meson cross file for one Android ABI.
 *
 * On a Windows host the NDK's per-target compiler wrappers are `.cmd` scripts, which Meson
 * cannot use as a compiler, so the generic `clang.exe` is used with an explicit `--target`.
 */
internal fun FfmpegBuildContext.androidMesonCrossFile(abi: AndroidAbi): String {
    val ndkDir = project.resolveNdkDir()
    val hostTag = androidNdkHostTag(hostOs)
    val prebuilt = ndkDir.resolve("toolchains/llvm/prebuilt/$hostTag")
    val binDir = prebuilt.resolve("bin")
    val exeSuffix = if (hostOs == Os.Windows) ".exe" else ""
    val targetTriple = "${abi.clangTriple}${abi.apiLevel}"

    fun mesonPath(file: File): String = file.absolutePath.replace("\\", "/")
    fun compiler(name: String): String = if (hostOs == Os.Windows) {
        "['${mesonPath(binDir.resolve("$name$exeSuffix"))}', '--target=$targetTriple']"
    } else {
        "'${mesonPath(binDir.resolve("$targetTriple-$name"))}'"
    }

    val cpuFamily = when (abi.abi) {
        "armeabi-v7a" -> "arm"
        "arm64-v8a" -> "aarch64"
        "x86" -> "x86"
        "x86_64" -> "x86_64"
        else -> error("Unsupported Android ABI: ${abi.abi}")
    }
    val cpu = when (abi.abi) {
        "armeabi-v7a" -> "armv7"
        "arm64-v8a" -> "armv8-a"
        "x86" -> "i686"
        "x86_64" -> "x86_64"
        else -> error("Unsupported Android ABI: ${abi.abi}")
    }
    val sysrootFlag = "--sysroot=${mesonPath(prebuilt.resolve("sysroot"))}"

    return """
        [binaries]
        c = ${compiler("clang")}
        cpp = ${compiler("clang++")}
        ar = '${mesonPath(binDir.resolve("llvm-ar$exeSuffix"))}'
        nm = '${mesonPath(binDir.resolve("llvm-nm$exeSuffix"))}'
        strip = '${mesonPath(binDir.resolve("llvm-strip$exeSuffix"))}'
        ranlib = '${mesonPath(binDir.resolve("llvm-ranlib$exeSuffix"))}'
        pkg-config = 'pkg-config'

        [built-in options]
        c_args = ['-fPIC', '$sysrootFlag']
        cpp_args = ['-fPIC', '$sysrootFlag']
        c_link_args = ['$sysrootFlag']
        cpp_link_args = ['$sysrootFlag']

        [properties]
        pkg_config_libdir = ['$EMPTY_PKG_CONFIG_LIBDIR']
        needs_exe_wrapper = true

        [host_machine]
        system = 'android'
        cpu_family = '$cpuFamily'
        cpu = '$cpu'
        endian = 'little'
    """.trimIndent()
}
