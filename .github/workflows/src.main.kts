#!/usr/bin/env kotlin

/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * Use of this source code is governed by the Apache License version 2 license, which can be found at the following link.
 *
 * https://github.com/open-ani/mediamp/blob/main/LICENSE
 */

// 也可以在 IDE 里右键 Run

@file:CompilerOptions("-Xmulti-dollar-interpolation", "-Xdont-warn-on-error-suppression")
@file:Suppress("UNSUPPORTED_FEATURE", "UNSUPPORTED")

@file:Repository("https://repo.maven.apache.org/maven2/")
@file:DependsOn("io.github.typesafegithub:github-workflows-kt:3.0.1")
@file:Repository("https://bindings.krzeminski.it")

// Build
@file:DependsOn("actions:checkout:v4")
@file:DependsOn("gmitch215:setup-java:6d2c5e1f82f180ae79f799f0ed6e3e5efb4e664d")
@file:DependsOn("org.jetbrains:annotations:23.0.0")
@file:DependsOn("actions:github-script:v7")
@file:DependsOn("gradle:actions__setup-gradle:v3")
@file:DependsOn("nick-fields:retry:v2")
@file:DependsOn("timheuer:base64-to-file:v1.1")
@file:DependsOn("actions:upload-artifact:v4")
@file:DependsOn("actions:download-artifact:v4")

// Release
@file:DependsOn("dawidd6:action-get-tag:v1")
@file:DependsOn("bhowell2:github-substring-action:v1.0.0")
@file:DependsOn("softprops:action-gh-release:v1")
@file:DependsOn("snow-actions:qrcode:v1.0.0")


import Secrets.GITHUB_REPOSITORY
import io.github.typesafegithub.workflows.actions.actions.Checkout
import io.github.typesafegithub.workflows.actions.actions.DownloadArtifact
import io.github.typesafegithub.workflows.actions.actions.GithubScript
import io.github.typesafegithub.workflows.actions.actions.UploadArtifact
import io.github.typesafegithub.workflows.actions.bhowell2.GithubSubstringAction_Untyped
import io.github.typesafegithub.workflows.actions.dawidd6.ActionGetTag_Untyped
import io.github.typesafegithub.workflows.actions.gmitch215.SetupJava_Untyped
import io.github.typesafegithub.workflows.actions.gradle.ActionsSetupGradle
import io.github.typesafegithub.workflows.actions.nickfields.Retry_Untyped
import io.github.typesafegithub.workflows.actions.softprops.ActionGhRelease
import io.github.typesafegithub.workflows.domain.ActionStep
import io.github.typesafegithub.workflows.domain.CommandStep
import io.github.typesafegithub.workflows.domain.Concurrency
import io.github.typesafegithub.workflows.domain.Job
import io.github.typesafegithub.workflows.domain.JobOutputs
import io.github.typesafegithub.workflows.domain.Mode
import io.github.typesafegithub.workflows.domain.Permission
import io.github.typesafegithub.workflows.domain.RunnerType
import io.github.typesafegithub.workflows.domain.actions.CustomAction
import io.github.typesafegithub.workflows.domain.triggers.PullRequest
import io.github.typesafegithub.workflows.domain.triggers.Push
import io.github.typesafegithub.workflows.domain.triggers.WorkflowDispatch
import io.github.typesafegithub.workflows.dsl.JobBuilder
import io.github.typesafegithub.workflows.dsl.expressions.contexts.GitHubContext
import io.github.typesafegithub.workflows.dsl.expressions.contexts.SecretsContext
import io.github.typesafegithub.workflows.dsl.expressions.expr
import io.github.typesafegithub.workflows.dsl.workflow
import io.github.typesafegithub.workflows.yaml.ConsistencyCheckJobConfig
import org.intellij.lang.annotations.Language

check(KotlinVersion.CURRENT.isAtLeast(2, 0, 0)) {
    "This script requires Kotlin 2.0.0 or later"
}

enum class OS {
    WINDOWS,
    UBUNTU,
    MACOS;

    override fun toString(): String = name.lowercase()
}

enum class Arch {
    X64,
    AARCH64;

    override fun toString(): String = name.lowercase()
}

//enum class AndroidArch(
//    val id: String,
//) {
//    ARM64_V8A("arm64-v8a"),
//    X86_64("x86_64"),
//    ARMEABI_V7A("armeabi-v7a"),
//    UNIVERSAL("universal"),
//    ;
//}

object AndroidArch {
    const val ARM64_V8A = "arm64-v8a"
    const val X86_64 = "x86_64"
    const val ARMEABI_V7A = "armeabi-v7a"
    const val UNIVERSAL = "universal"

    val entriesWithoutUniversal = listOf(ARM64_V8A, X86_64, ARMEABI_V7A)
    val entriesWithUniversal = entriesWithoutUniversal + UNIVERSAL
}

// Build 和 Release 共享这个
// Configuration for a Runner
class MatrixInstance(
    // 定义属性为 val, 就会生成到 yml 的 `matrix` 里.

    /**
     * 用于 matrix 的 id
     */
    val runner: Runner,
    /**
     * 显示的名字, 不能变更, 否则会导致 PR Rules 失效
     */
    val name: String = runner.name,
    /**
     * GitHub Actions 的规范名称, e.g. `ubuntu-20.04`, `windows-2019`.
     */
    val runsOn: Set<String> = runner.labels,

    /**
     * 只在脚本内部判断 OS 使用, 不影响 github 调度机器
     * @see OS
     */
    val os: OS = runner.os,
    /**
     * 只在脚本内部判断 OS 使用, 不影响 github 调度机器
     * @see Arch
     */
    val arch: Arch = runner.arch,

    /**
     * `false` = GitHub Actions 的免费机器
     */
    val selfHosted: Boolean = runner is Runner.SelfHosted,
    /**
     * 有一台机器是 true 就行
     */
    val uploadApk: Boolean,
    /**
     * Compose for Desktop 的 resource 标识符, e.g. `windows-x64`
     */
    val composeResourceTriple: String,
    val runTests: Boolean = true,
    /**
     * 每种机器必须至少有一个是 true, 否则 release 时传不全
     */
    val uploadDesktopInstallers: Boolean = true,
    /**
     * 追加到所有 Gradle 命令的参数. 无需 quote
     */
    val extraGradleArgs: List<String> = emptyList(),
    /**
     * Self hosted 机器已经配好了环境, 无需安装
     */
    val installNativeDeps: Boolean = !selfHosted,
    val buildIosFramework: Boolean = false,
    val buildAllAndroidAbis: Boolean = true,
    val ffmpegBuildVariant: String? = null,
    /**
     * mpv 原生构建家族 (`mediamp.mpv.buildvariant`). null = 不设置属性 (Gradle 侧默认全家族注册).
     * 注意 mpv 没有 ios 目标; Android 交叉编译管线未就绪, 发布时勿包含 android.
     */
    val mpvBuildVariant: String? = null,

    // Gradle command line args
    gradleHeap: String = "4g",
    kotlinCompilerHeap: String = "4g",
    /**
     * 只能在内存比较大的时候用.
     */
    gradleParallel: Boolean = selfHosted,
) {
    @Suppress("unused")
    val gradleArgs = buildList {

        /**
         * Windows 上必须 quote, Unix 上 quote 或不 quote 都行. 所以我们统一 quote.
         */
        fun quote(s: String): String {
            if (s.startsWith("\"")) {
                return s  // already quoted
            }
            return "\"$s\""
        }

        add(quote("--scan"))
        add(quote("--no-configuration-cache"))
        add(quote("-Porg.gradle.daemon.idletimeout=60000"))
        add(quote("-Pkotlin.native.ignoreDisabledTargets=true"))
        add(quote("-Dfile.encoding=UTF-8"))

        if (os == OS.WINDOWS) {
            add(quote("-DCMAKE_TOOLCHAIN_FILE=C:/vcpkg/scripts/buildsystems/vcpkg.cmake"))
            add(quote("-DBoost_INCLUDE_DIR=C:/vcpkg/installed/x64-windows/include"))
        }

        add(quote("-Dorg.gradle.jvmargs=-Xmx${gradleHeap}"))
        add(quote("-Dkotlin.daemon.jvm.options=-Xmx${kotlinCompilerHeap}"))

        if (gradleParallel) {
            add(quote("--parallel"))
        }

        extraGradleArgs.forEach {
            add(quote(it))
        }

        ffmpegBuildVariant?.let {
            add(quote("-Pmediamp.ffmpeg.buildvariant=$it"))
        }

        mpvBuildVariant?.let {
            add(quote("-Pmediamp.mpv.buildvariant=$it"))
        }
    }.joinToString(" ")

    init {
        if (buildAllAndroidAbis) {
            require(!gradleArgs.contains(ANI_ANDROID_ABIS)) { "You must not set `-P${ANI_ANDROID_ABIS}` when you want to build all Android ABIs" }
        } else {
            require(gradleArgs.contains(ANI_ANDROID_ABIS)) { "You must set `-P${ANI_ANDROID_ABIS}` when you don't want to build all Android ABIs" }
        }
    }
}

@Suppress("PropertyName")
val ANI_ANDROID_ABIS = "ani.android.abis"

sealed class Runner(
    val id: String,
    val name: String,
    val os: OS,
    val arch: Arch,
    // GitHub Actions labels, e.g. `windows-2019`, `macos-13`, `self-hosted`, `Windows`, `X64`
    val labels: Set<String>,
) {
    // Intermediate sealed classes
    sealed class GithubHosted(
        id: String,
        displayName: String,
        os: OS,
        arch: Arch,
        labels: Set<String>
    ) : Runner(id, displayName, os, arch, labels)

    sealed class SelfHosted(
        id: String,
        displayName: String,
        os: OS,
        arch: Arch,
        labels: Set<String>
    ) : Runner(id, displayName, os, arch, labels)

    // Objects under GithubHosted
    object GithubWindowsServer2019 : GithubHosted(
        id = "github-windows-2019",
        displayName = "Windows Server 2019 x86_64 (GitHub)",
        os = OS.WINDOWS,
        arch = Arch.X64,
        labels = setOf("windows-2019"),
    )

    object GithubWindowsServer2022 : GithubHosted(
        id = "github-windows-2022",
        displayName = "Windows Server 2022 x86_64 (GitHub)",
        os = OS.WINDOWS,
        arch = Arch.X64,
        labels = setOf("windows-2022"),
    )

    object GithubWindows11Arm64 : GithubHosted(
        id = "github-windows-11-arm64",
        displayName = "Windows 11 AArch64 (GitHub)",
        os = OS.WINDOWS,
        arch = Arch.AARCH64,
        labels = setOf("windows-11-arm"),
    )

    object GithubMacOS14 : GithubHosted(
        id = "github-macos-14",
        displayName = "macOS 14 AArch64 (GitHub)",
        os = OS.MACOS,
        arch = Arch.AARCH64,
        labels = setOf("macos-14"),
    )

    object GithubMacOS15Intel : GithubHosted(
        id = "github-macos-15-intel",
        displayName = "macOS 15 x86_64 (GitHub)",
        os = OS.MACOS,
        arch = Arch.X64,
        labels = setOf("macos-15-intel"),
    )

    object GithubMacOS15AppleSilicon : GithubHosted(
        id = "github-macos-15-apple",
        displayName = "macOS 15 AArch64 (GitHub)",
        os = OS.MACOS,
        arch = Arch.AARCH64,
        labels = setOf("macos-15"),
    )

    // Linux native dependency closure baseline; keep in sync with MINIMUM_LINUX_GLIBC_VERSION.
    object GithubUbuntu2404 : GithubHosted(
        id = "github-ubuntu-2404",
        displayName = "Ubuntu 24.04 x86_64 (GitHub)",
        os = OS.UBUNTU,
        arch = Arch.X64,
        labels = setOf("ubuntu-24.04"),
    )


    // Objects under SelfHosted
    object SelfHostedWindows10 : SelfHosted(
        id = "self-hosted-windows-10",
        displayName = "Windows 10 x86_64 (Self-Hosted)",
        os = OS.WINDOWS,
        arch = Arch.X64,
        labels = setOf("self-hosted", "Windows", "X64"),
    )

    // Optimus laptop for the GPU render matrix (docs/gpu-test-runner.md).
    object SelfHostedWindowsHybridGpu : SelfHosted(
        id = "self-hosted-windows-gpu-hybrid",
        displayName = "Windows x86_64 hybrid GPU (Self-Hosted)",
        os = OS.WINDOWS,
        arch = Arch.X64,
        labels = setOf("self-hosted", "Windows", "X64", "gpu-hybrid"),
    )

    object SelfHostedMacOS15 : SelfHosted(
        id = "self-hosted-macos-15",
        displayName = "macOS 15 AArch64 (Self-Hosted)",
        os = OS.MACOS,
        arch = Arch.AARCH64,
        labels = setOf("self-hosted", "macOS", "ARM64"),
    )

//    companion object {
//        val entries: List<Runner> = listOf(
//            GithubWindowsServer2019,
//            GithubWindowsServer2022,
//            GithubMacOS13,
//            GithubMacOS14,
//            GithubUbuntu2004,
//            SelfHostedWindows10,
//            SelfHostedMacOS15,
//        )
//    }

    override fun toString(): String = id
}

val Runner.isSelfHosted: Boolean
    get() = this is Runner.SelfHosted

// Machines for Build and Release
val buildMatrixInstances = listOf(
    MatrixInstance(
        runner = Runner.GithubWindowsServer2022,
        name = "Windows Server 2022 x86_64",
        uploadApk = false,
        composeResourceTriple = "windows-x64",
        gradleHeap = "4g",
        uploadDesktopInstallers = true,
        ffmpegBuildVariant = "windows",
        mpvBuildVariant = "windows",
        extraGradleArgs = listOf(
            "-P$ANI_ANDROID_ABIS=x86_64",
            // The Windows runner assembles the production runtime and must not silently skip mpv smoke tests.
            "-Pmediamp.mpv.test.required=true",
        ),
        buildAllAndroidAbis = false,
    ),
    MatrixInstance(
        runner = Runner.GithubWindows11Arm64,
        uploadApk = false,
        composeResourceTriple = "windows-arm64",
        gradleHeap = "4g",
        uploadDesktopInstallers = true,
        ffmpegBuildVariant = "windows",
        mpvBuildVariant = "windows",
        extraGradleArgs = listOf(
            "-P$ANI_ANDROID_ABIS=arm64-v8a",
            "-Pmediamp.mpv.test.required=true",
        ),
        buildAllAndroidAbis = false,
    ),
    MatrixInstance(
        runner = Runner.GithubUbuntu2404,
        name = "Ubuntu 24.04 x86_64",
        uploadApk = false,
        composeResourceTriple = "linux-x64",
        gradleHeap = "4g",
        uploadDesktopInstallers = true,
        ffmpegBuildVariant = "linux",
        mpvBuildVariant = "linux",
        extraGradleArgs = emptyList(),
        buildAllAndroidAbis = true,
    ),
    MatrixInstance(
        runner = Runner.GithubMacOS15Intel,
        uploadApk = true, // all ABIs
        composeResourceTriple = "macos-x64",
        buildIosFramework = false,
        gradleHeap = "4g",
        ffmpegBuildVariant = "ios,macos",
        mpvBuildVariant = "macos",
        extraGradleArgs = listOf(),
        buildAllAndroidAbis = true,
    ),
    MatrixInstance(
        runner = Runner.SelfHostedMacOS15,
        uploadApk = true, // upload arm64-v8a once finished
        composeResourceTriple = "macos-arm64",
        uploadDesktopInstallers = true,
        ffmpegBuildVariant = "ios,macos,android",
        // android 的 mpv NDK meson 交叉编译尚未修好, 发布时只构建 macos, 修好后加回 android
        mpvBuildVariant = "macos",
        extraGradleArgs = listOf(
            "-P$ANI_ANDROID_ABIS=arm64-v8a", // speed up testing
            // self-hosted 环境齐全: mpv smoke 测试环境缺失时必须 fail 而不是静默跳过
            "-Pmediamp.mpv.test.required=true",
        ),
        kotlinCompilerHeap = "4g",
        gradleParallel = true,
        buildAllAndroidAbis = false,
    ),
)

class BuildJobOutputs : JobOutputs()

fun getBuildJobBody(matrix: MatrixInstance): JobBuilder<BuildJobOutputs>.() -> Unit = {
    uses(action = Checkout(submodules_Untyped = "recursive", lfs = true))

    with(WithMatrix(matrix)) {
        freeSpace()
        installJdk17ForWindowsArm64()
        installJbr21()
        chmod777()
        installDependencies()
        setupGradle()

        gradleCheck()
        renderPathMatrix()
        buildFfmpegArtifacts()
        uploadWindowsArm64Runtime()
        verifyAppleXcframeworkPublication()
        buildMpvArtifacts()
        verifyMpvPublication()

        cleanupTempFiles()
    }
}

object ArtifactNames {
    fun ffmpegRuntimeJar(platformId: String) = "mediamp-ffmpeg-runtime-$platformId"
    fun ffmpegAppleXcframeworkZip() = "mediamp-ffmpeg-runtime-ios-xcframework"
    fun mpvRuntimeJar(platformId: String) = "mediamp-mpv-runtime-$platformId"
}

workflow(
    name = "Build",
    on = listOf(
        // Including: 
        // - pushing directly to main
        // - pushing to a branch that has an associated PR
        Push(pathsIgnore = listOf("**/*.md")),
        PullRequest(pathsIgnore = listOf("**/*macosDmg.md")),
    ),
    // A new push to a PR (or any non-main branch) cancels the runs it supersedes. Runs on
    // main get a unique group each, so they are never cancelled nor queued behind each other.
    // `event_name` keeps the push run and the pull_request run of one commit apart.
    concurrency = Concurrency(
        group = "build-" + expr { "github.event_name" } + "-" +
                expr { "github.ref == 'refs/heads/main' && github.run_id || github.ref" },
        cancelInProgress = true,
    ),
    sourceFile = __FILE__,
    targetFileName = "build.yml",
    consistencyCheckJobConfig = ConsistencyCheckJobConfig.Disabled,
) {
    // Expands job matrix at compile-time so that we set job-level `if` condition. 
    buildMatrixInstances.map { matrix ->
        matrix to job(
            id = "build_${matrix.runner.id}",
            name = """Build (${matrix.name})""",
            runsOn = RunnerType.Labelled(matrix.runsOn),
            permissions = mapOf(
                Permission.Actions to Mode.Write, // Upload artifacts
            ),
            `if` = if (matrix.selfHosted) {
                // For self-hosted runners, only run if it's our main repository (not a fork).
                // For security concerns, all external contributors will need approval to run the workflow.
                expr { github.isAnimekoRepository }
            } else {
                null // always
            },
            outputs = BuildJobOutputs(),
            block = getBuildJobBody(matrix),
        )
    }
}

// The GPU test machine (a hybrid-GPU laptop, docs/gpu-test-runner.md): runs only the render path matrix.
val gpuRenderMatrixInstance = MatrixInstance(
    runner = Runner.SelfHostedWindowsHybridGpu,
    uploadApk = false,
    composeResourceTriple = "windows-x64",
    uploadDesktopInstallers = false,
    ffmpegBuildVariant = "windows",
    mpvBuildVariant = "windows",
    extraGradleArgs = listOf(
        "-P$ANI_ANDROID_ABIS=x86_64",
        "-Pmediamp.mpv.test.required=true",
    ),
    buildAllAndroidAbis = false,
    gradleParallel = false,
)

workflow(
    name = "GPU Render Matrix",
    on = listOf(
        // One machine: branches run only once they have a PR (pull_request), so a commit is not run twice.
        Push(branches = listOf("main"), pathsIgnore = listOf("**/*.md")),
        PullRequest(pathsIgnore = listOf("**/*.md")),
        WorkflowDispatch(
            inputs = mapOf(
                "tier" to WorkflowDispatch.Input(
                    description = "Highest render path scenario tier to run",
                    required = true,
                    type = WorkflowDispatch.Type.Choice,
                    options = listOf("ci", "gpu", "hybrid"),
                    default = "hybrid",
                ),
            ),
        ),
    ),
    // As in Build: a new push to a PR cancels the run it supersedes; every commit on main gets
    // its own group and waits for the machine.
    concurrency = Concurrency(
        group = "gpu-render-matrix-" + expr { "github.event_name" } + "-" +
                expr { "github.ref == 'refs/heads/main' && github.run_id || github.ref" },
        cancelInProgress = true,
    ),
    sourceFile = __FILE__,
    targetFileName = "gpu-render-matrix.yml",
    consistencyCheckJobConfig = ConsistencyCheckJobConfig.Disabled,
) {
    val matrix = gpuRenderMatrixInstance
    job(
        id = "render_path_matrix",
        name = "Render path matrix (${matrix.name})",
        runsOn = RunnerType.Labelled(matrix.runsOn),
        permissions = mapOf(
            Permission.Actions to Mode.Write, // Upload artifacts
        ),
        // Pull requests from forks run too: their changes need the GPU coverage as much as ours.
        // The runner is a personal machine with a signed-in desktop, so the repository's fork
        // pull request approval setting is what keeps unreviewed code off it.
        `if` = expr { github.isAnimekoRepository },
        // A healthy run takes under half an hour, and Gradle bounds every scenario on its own.
        // This only keeps the machine from being held for GitHub's default six hours.
        timeoutMinutes = 120,
        // Keep the machine's global git config from starting fsmonitor daemons: they outlive the
        // job and hold its directories open.
        env = mapOf(
            "GIT_CONFIG_COUNT" to "1",
            "GIT_CONFIG_KEY_0" to "core.fsmonitor",
            "GIT_CONFIG_VALUE_0" to "false",
        ),
    ) {
        uses(action = Checkout(submodules_Untyped = "recursive", lfs = true))
        with(WithMatrix(matrix)) {
            installJbr21()
            installDependencies()
            setupGradle()
            // push and pull_request runs have no inputs.
            renderPathMatrix(tier = expr("inputs.tier || 'hybrid'"), strict = true, continueOnError = false)
        }
    }
}

operator fun List<Pair<MatrixInstance, Job<BuildJobOutputs>>>.get(runner: Runner): Job<BuildJobOutputs> {
    return first { it.first.runner == runner }.second
}

operator fun List<MatrixInstance>.get(runner: Runner): MatrixInstance {
    return first { it.runner == runner }
}

workflow(
    name = "Release",
    permissions = mapOf(
        Permission.Actions to Mode.Write,
        Permission.Contents to Mode.Write, // Releases
    ),
    on = listOf(
        // Only commiter with write-access can trigger this
        Push(tags = listOf("v*")),
    ),
    sourceFile = __FILE__,
    targetFileName = "release.yml",
    consistencyCheckJobConfig = ConsistencyCheckJobConfig.Disabled,
) {
    val createRelease = job(
        id = "create-release",
        name = "Create Release",
        runsOn = RunnerType.UbuntuLatest,
        outputs = object : JobOutputs() {
            var uploadUrl by output()
            var id by output()
        },
    ) {
        uses(action = Checkout(lfs = true)) // No need to be recursive

        val gitTag = getGitTag()

        val releaseNotes = run(
            name = "Generate Release Notes",
            command = shell(
                $$"""
                  # Specify the file path
                  FILE_PATH="ci-helper/release-template.md"
        
                  # Read the file content
                  file_content=$(cat "$FILE_PATH")
        
                  modified_content="$file_content"
                  # Replace 'string_to_find' with 'string_to_replace_with' in the content
                  modified_content="${modified_content//\$GIT_TAG/$${expr { gitTag.tagExpr }}}"
                  modified_content="${modified_content//\$TAG_VERSION/$${expr { gitTag.tagVersionExpr }}}"
        
                  # Output the result as a step output
                  echo "result<<EOF" >> $GITHUB_OUTPUT
                  echo "$modified_content" >> $GITHUB_OUTPUT
                  echo "EOF" >> $GITHUB_OUTPUT
            """.trimIndent(),
            ),
        )

        val createRelease = uses(
            name = "Create Release",
            action = ActionGhRelease(
                tagName = expr { gitTag.tagExpr },
                name = expr { gitTag.tagVersionExpr },
                body = expr { releaseNotes.outputs["result"] },
                draft = true,
                prerelease_Untyped = expr { contains(gitTag.tagExpr, "'-'") },
            ),
            env = mapOf("GITHUB_TOKEN" to expr { secrets.GITHUB_TOKEN }),
        )

        jobOutputs.uploadUrl = createRelease.outputs.uploadUrl
        jobOutputs.id = createRelease.outputs.id
    }

    fun addJob(
        matrix: MatrixInstance,
        needs: List<Job<*>> = emptyList(),
        additionalSteps: JobBuilder<*>.(matrix: MatrixInstance) -> Unit = {},
    ) = job(
        id = "release_${matrix.runner.id}",
        name = matrix.name,
        needs = listOf(createRelease) + needs,
        runsOn = RunnerType.Labelled(matrix.runsOn),
        `if` = if (matrix.selfHosted) expr { github.isAnimekoRepository } else null, // Don't run on forks
        outputs = object : JobOutputs() {},
        block = { ->
            with(WithMatrix(matrix)) {
                uses(action = Checkout(submodules_Untyped = "recursive", lfs = true))

                val gitTag = getGitTag()

                freeSpace()
                installJdk17ForWindowsArm64()
                installJbr21()
                chmod777()
                installDependencies()
                setupGradle()

                runGradle(
                    name = "Update Release Version Name",
                    tasks = arrayOf(
                        "updateReleaseVersionNameFromGit",
                        "\"-DCI_TAG=${expr { gitTag.tagExpr }}\"",
                    ),
                    env = mapOf(
                        "GITHUB_TOKEN" to expr { secrets.GITHUB_TOKEN },
                        "GITHUB_REPOSITORY" to expr { secrets.GITHUB_REPOSITORY },
                        "CI_RELEASE_ID" to expr { createRelease.outputs.id },
                        "CI_TAG" to expr { gitTag.tagExpr },
                    ),
                )

                // no check
                additionalSteps(matrix)

                cleanupTempFiles()
            }
        },
    )

    val win = addJob(buildMatrixInstances[Runner.GithubWindowsServer2022]) {
        with(WithMatrix(it)) {
            uploadFfmpegRuntimeJar(
                task = ":mediamp-ffmpeg:ffmpegRuntimeJarWindowsX64",
                artifactName = ArtifactNames.ffmpegRuntimeJar("windows-x64"),
                path = "mediamp-ffmpeg/build/libs/mediamp-ffmpeg-runtime-*-windows-x64.jar",
            )
            uploadMpvRuntimeJar()
        }
    }
    val winArm64 = addJob(buildMatrixInstances[Runner.GithubWindows11Arm64]) {
        with(WithMatrix(it)) {
            uploadFfmpegRuntimeJar(
                task = ":mediamp-ffmpeg:ffmpegRuntimeJarWindowsArm64",
                artifactName = ArtifactNames.ffmpegRuntimeJar("windows-arm64"),
                path = "mediamp-ffmpeg/build/libs/mediamp-ffmpeg-runtime-*-windows-arm64.jar",
            )
            uploadMpvRuntimeJar()
        }
    }
    val linux = addJob(buildMatrixInstances[Runner.GithubUbuntu2404]) {
        with(WithMatrix(it)) {
            uploadFfmpegRuntimeJar(
                task = ":mediamp-ffmpeg:ffmpegRuntimeJarLinuxX64",
                artifactName = ArtifactNames.ffmpegRuntimeJar("linux-x64"),
                path = "mediamp-ffmpeg/build/libs/mediamp-ffmpeg-runtime-*-linux-x64.jar",
            )
            uploadMpvRuntimeJar()
        }
    }
    val macX8664 = addJob(buildMatrixInstances[Runner.GithubMacOS15Intel]) {
        with(WithMatrix(it)) {
            uploadFfmpegRuntimeJar(
                task = ":mediamp-ffmpeg:ffmpegRuntimeJarMacosX64",
                artifactName = ArtifactNames.ffmpegRuntimeJar("macos-x64"),
                path = "mediamp-ffmpeg/build/libs/mediamp-ffmpeg-runtime-*-macos-x64.jar",
            )
            uploadMpvRuntimeJar()
        }
    }

    addJob(buildMatrixInstances[Runner.SelfHostedMacOS15], needs = listOf(win, winArm64, linux, macX8664)) { matrix ->
        with(WithMatrix(matrix)) {
            uploadFfmpegAppleXcframeworkZip()
            listOf("windows-x64", "windows-arm64", "linux-x64", "macos-x64").forEach { platformId ->
                uses(
                    action = DownloadArtifact(
                        name = ArtifactNames.ffmpegRuntimeJar(platformId),
                        path = "mediamp-ffmpeg/build/prebuilt-runtime-jars/$platformId",
                    ),
                )
            }
            run(command = "ls -R mediamp-ffmpeg/build/prebuilt-runtime-jars || true")
            // mpv runtime prebuilt jars (macos-arm64 在本机由 publish 触发 mpvAssembleMacosArm64 构建)
            listOf("windows-x64", "windows-arm64", "linux-x64", "macos-x64").forEach { platformId ->
                uses(
                    action = DownloadArtifact(
                        name = ArtifactNames.mpvRuntimeJar(platformId),
                        path = "mediamp-mpv/build/prebuilt-runtime-jars/$platformId",
                    ),
                )
            }
            run(command = "ls -R mediamp-mpv/build/prebuilt-runtime-jars || true")
            runGradle(
                name = "Publish",
                tasks = arrayOf("publish"),
                env = mavenCentralPublishEnv(),
            )
        }
    }
}

data class GitTag(
    /**
     * The full git tag, e.g. `v1.0.0`
     */
    val tagExpr: String,
    /**
     * The tag version, e.g. `1.0.0`
     */
    val tagVersionExpr: String,
)

fun JobBuilder<*>.getGitTag(): GitTag {
    val tag = uses(
        name = "Get Tag",
        action = ActionGetTag_Untyped(),
    )

    val tagVersion = uses(
        action = GithubSubstringAction_Untyped(
            value_Untyped = expr { tag.outputs.tag },
            indexOfStr_Untyped = "v",
            defaultReturnValue_Untyped = expr { tag.outputs.tag },
        ),
    )

    return GitTag(
        tagExpr = tag.outputs.tag,
        tagVersionExpr = tagVersion.outputs["substring"],
    )
}

class WithMatrix(
    val matrix: MatrixInstance
) {
    fun JobBuilder<*>.runGradle(
        name: String? = null,
        `if`: String? = null,
        @Language("shell", prefix = "./gradlew ") vararg tasks: String,
        env: Map<String, String> = emptyMap(),
        continueOnError: Boolean? = null,
    ): CommandStep = run(
        name = name,
        `if` = `if`,
        continueOnError = continueOnError,
        command = shell(
            buildString {
                append("./gradlew ")
                tasks.joinTo(this, " ")
                append(' ')
                append(matrix.gradleArgs)
            },
        ),
        env = env,
    )

    /**
     * GitHub Actions 上给的硬盘比较少, 我们删掉一些不必要的文件来腾出空间.
     */
    fun JobBuilder<*>.freeSpace() {
        if (matrix.isMacOS && !matrix.selfHosted) {
            run(
                name = "Free space for macOS",
                command = shell($$"""chmod +x ./ci-helper/free-space-macos.sh && ./ci-helper/free-space-macos.sh"""),
                continueOnError = true,
            )
        }
    }

    fun JobBuilder<*>.installJbr21() {
        // For mac
        val jbrUrl = "https://cache-redirector.jetbrains.com/intellij-jbr/jbrsdk_jcef-21.0.5-osx-aarch64-b631.8.tar.gz"
        val jbrChecksumUrl =
            "https://cache-redirector.jetbrains.com/intellij-jbr/jbrsdk_jcef-21.0.5-osx-aarch64-b631.8.tar.gz.checksum"

        val jbrFilename = jbrUrl.substringAfterLast('/')

        when (matrix.runner.os to matrix.runner.arch) {
            OS.MACOS to Arch.AARCH64 -> {
                val jbrLocationExpr = run(
                    name = "Resolve JBR location",
                    command = shell(
                        $$"""
            # Expand jbrLocationExpr
            jbr_location_expr=$(eval echo $${expr { runner.tool_cache } + "/" + jbrFilename})
            echo "jbrLocation=$jbr_location_expr" >> $GITHUB_OUTPUT
            """.trimIndent(),
                    ),
                ).outputs["jbrLocation"]

                run(
                    name = "Get JBR 21 for macOS AArch64",
                    command = shell(
                        $$"""
        jbr_location="$jbrLocation"
        checksum_url="$$jbrChecksumUrl"
        checksum_file="checksum.tmp"
        wget -q -O $checksum_file $checksum_url

        expected_checksum=$(awk '{print $1}' $checksum_file)
        file_checksum=""
        
        if [ -f "$jbr_location" ]; then
            file_checksum=$(shasum -a 512 "$jbr_location" | awk '{print $1}')
        fi
        
        if [ "$file_checksum" != "$expected_checksum" ]; then
            wget -q --tries=3 $$jbrUrl -O "$jbr_location"
            file_checksum=$(shasum -a 512 "$jbr_location" | awk '{print $1}')
        fi
        
        if [ "$file_checksum" != "$expected_checksum" ]; then
            echo "Checksum verification failed!" >&2
            rm -f $checksum_file
            exit 1
        fi
        
        rm -f $checksum_file
        file "$jbr_location"
    """.trimIndent(),
                    ),
                    env = mapOf(
                        "jbrLocation" to expr { jbrLocationExpr },
                    ),
                )

                uses(
                    name = "Setup JBR 21 for macOS AArch64",
                    action = SetupJava_Untyped(
                        distribution_Untyped = "jdkfile",
                        javaVersion_Untyped = "21",
                        jdkFile_Untyped = expr { jbrLocationExpr },
                    ),
                    env = mapOf("GITHUB_TOKEN" to expr { secrets.GITHUB_TOKEN }),
                )
            }

            else -> {
                // For Windows + Ubuntu
                uses(
                    name = "Setup JBR 21 for other OS",
                    action = SetupJava_Untyped(
                        distribution_Untyped = "jetbrains",
                        javaVersion_Untyped = "21",
                    ),
                    env = mapOf("GITHUB_TOKEN" to expr { secrets.GITHUB_TOKEN }),
                )
            }
        }

        run(
            command = shell($$"""echo "jvm.toolchain.version=21" >> local.properties"""),
        )
    }

    fun JobBuilder<*>.installJdk17ForWindowsArm64() {
        if (matrix.isWindowsAArch64) {
            uses(
                name = "Setup JDK 17 for Windows ARM64",
                action = SetupJava_Untyped(
                    distribution_Untyped = "microsoft",
                    javaVersion_Untyped = "17",
                ),
                env = mapOf("GITHUB_TOKEN" to expr { secrets.GITHUB_TOKEN }),
            )
        }
    }

    fun JobBuilder<*>.installGitLfs() {
        when (matrix.os) {
            OS.WINDOWS -> {
                run(
                    name = "Install Git LFS",
                    command = shell("choco install git-lfs"),
                )
            }

            OS.UBUNTU -> {
                run(
                    name = "Install Git LFS",
                    command = shell("sudo apt-get install git-lfs"),
                )
            }

            OS.MACOS -> {
                run(
                    name = "Install Git LFS",
                    command = shell("brew install git-lfs"),
                )
            }
        }
    }

    fun JobBuilder<*>.installNativeDeps() {
        // Windows
        if (matrix.isWindows and matrix.installNativeDeps) {
            uses(
                name = "Setup vcpkg cache",
                action = GithubScript(
                    script = """
                core.exportVariable('ACTIONS_CACHE_URL', process.env.ACTIONS_CACHE_URL || '');
                core.exportVariable('ACTIONS_RUNTIME_TOKEN', process.env.ACTIONS_RUNTIME_TOKEN || '');
            """.trimIndent(),
                ),
            )
            run(
                name = "Install Native Dependencies for Windows",
                command = "./ci-helper/install-deps-windows.cmd",
                env = mapOf("VCPKG_BINARY_SOURCES" to "clear;x-gha,readwrite"),
            )
        }

        if (matrix.isMacOS and matrix.installNativeDeps) {
            // MacOS
            run(
                name = "Install Native Dependencies for MacOS",
                command = shell($$"""chmod +x ./ci-helper/install-deps-macos-ci.sh && ./ci-helper/install-deps-macos-ci.sh"""),
            )
        }
    }

    fun JobBuilder<*>.chmod777() {
        if (matrix.isUnix) {
            run(
                command = "chmod -R 777 .",
            )
        }
    }

    fun JobBuilder<*>.setupGradle() {
        uses(
            name = "Setup Gradle",
            action = ActionsSetupGradle(
                cacheDisabled = true,
            ),
        )
        uses(
            name = "Clean and download dependencies",
            action = Retry_Untyped(
                maxAttempts_Untyped = "3",
                timeoutMinutes_Untyped = "60",
                command_Untyped = """./gradlew """ + matrix.gradleArgs,
            ),
        )
    }

    fun JobBuilder<*>.installDependencies() {
        if (matrix.isWindowsAArch64) {
            val msys2 = uses(
                name = "Setup MSYS2 clangarm64",
                action = CustomAction(
                    actionOwner = "msys2",
                    actionName = "setup-msys2",
                    actionVersion = "v2",
                    inputs = mapOf(
                        "msystem" to "CLANGARM64",
                        "update" to "true",
                        "install" to """
                            git
                            mingw-w64-clang-aarch64-clang
                            mingw-w64-clang-aarch64-lld
                            mingw-w64-clang-aarch64-libass
                            mingw-w64-clang-aarch64-libplacebo
                            mingw-w64-clang-aarch64-meson
                            mingw-w64-clang-aarch64-ninja
                            mingw-w64-clang-aarch64-pkgconf
                            mingw-w64-clang-aarch64-nasm
                            mingw-w64-clang-aarch64-openssl
                            mingw-w64-clang-aarch64-ca-certificates
                            mingw-w64-clang-aarch64-python-certifi
                            mingw-w64-clang-aarch64-python
                            mingw-w64-clang-aarch64-shaderc
                            mingw-w64-clang-aarch64-spirv-cross
                        """.trimIndent(),
                    ),
                ),
            )
            run(
                name = "Configure MSYS2 root",
                command = shell(
                    $$"""
                    $msys2Dir = '$${expr { msys2.outputs["msys2-location"] }}'.Replace('\', '/')
                    "msys2.dir=$msys2Dir" >> local.properties
                    """.trimIndent(),
                ),
            )
        }
        if (matrix.isWindows && matrix.isX64 && matrix.hasMpvBuildVariant("windows")) {
            // mpv 的 Windows 构建走 MSYS2 UCRT64 (packages 与 MpvSupport.windowsTarget 对齐)
            val packages = listOf(
                "git",
                "mingw-w64-ucrt-x86_64-ca-certificates",
                "mingw-w64-ucrt-x86_64-gcc",
                "mingw-w64-ucrt-x86_64-libass",
                "mingw-w64-ucrt-x86_64-libplacebo",
                "mingw-w64-ucrt-x86_64-meson",
                "mingw-w64-ucrt-x86_64-ninja",
                "mingw-w64-ucrt-x86_64-pkgconf",
                "mingw-w64-ucrt-x86_64-python-certifi",
                "mingw-w64-ucrt-x86_64-python",
                "mingw-w64-ucrt-x86_64-shaderc",
                "mingw-w64-ucrt-x86_64-spirv-cross",
            ).joinToString(" ")
            // A machine whose own MSYS2 at C:\msys64 (the build's default msys2.dir) already has these
            // packages builds with it: installing a fresh MSYS2 per run fails whenever a mirror stalls,
            // as on the GPU laptop. GitHub's image ships C:\msys64 without them, so hosted runners
            // still install one. FFmpeg and dav1d add their own packages in the build either way.
            val existingMsys2 = run(
                name = "Find MSYS2 ucrt64 for mpv",
                command = buildList {
                    add(
                        $$"""
                        $pacman = 'C:\msys64\usr\bin\pacman.exe'
                        $found = $false
                        if (Test-Path $pacman) {
                            # Missing packages are reported on stderr.
                            & $pacman -Q @('$${packages}' -split ' ') | Out-Null
                            $found = $LASTEXITCODE -eq 0
                        }
                        "found=$("$found".ToLower())" >> $env:GITHUB_OUTPUT
                        """.trimIndent(),
                    )
                    // Tells whoever maintains the machine how to make the next runs skip the install.
                    if (matrix.selfHosted) {
                        add(
                            $$"""
                            if (-not $found) {
                                Write-Host "::notice::C:\msys64 is missing or lacks some of: $${packages}. This run installs a temporary MSYS2; to build with C:\msys64 instead, install them there once: pacman -S --needed --noconfirm $${packages}"
                            }
                            """.trimIndent(),
                        )
                    }
                    add("exit 0") // the probe's exit code is not the step's
                }.joinToString("\n"),
            )
            val installMsys2 = "${existingMsys2.outputs["found"]} != 'true'"
            val msys2 = uses(
                name = "Setup MSYS2 ucrt64 for mpv",
                `if` = installMsys2,
                action = CustomAction(
                    actionOwner = "msys2",
                    actionName = "setup-msys2",
                    actionVersion = "v2",
                    inputs = mapOf(
                        "msystem" to "UCRT64",
                        "update" to "true",
                        "install" to packages,
                    ),
                ),
            )
            run(
                name = "Configure MSYS2 root",
                `if` = installMsys2,
                command = shell(
                    $$"""
                    $msys2Dir = '$${expr { msys2.outputs["msys2-location"] }}'.Replace('\', '/')
                    "msys2.dir=$msys2Dir" >> local.properties
                    """.trimIndent(),
                ),
            )
        }
        if (matrix.isMacOSX64) {
            // Homebrew 不为 Intel macOS 构建 bottle. 必须排在所有 brew install 之前, 原因见脚本.
            run(
                name = "Pin Homebrew formulae for macOS Intel",
                command = shell($$"""chmod +x ./ci-helper/pin-homebrew-core-macos-x64.sh && ./ci-helper/pin-homebrew-core-macos-x64.sh"""),
            )
            run(
                name = "Install dependencies for macOS",
                command = shell($$"""brew install nasm"""),
            )
        }
        if (matrix.isMacOS && matrix.hasMpvBuildVariant("macos") && matrix.installNativeDeps) {
            // mpv 的 meson 构建 + macOS dylib 闭包捆绑 (libass/libplacebo 及其依赖树从本机收集)
            run(
                name = "Install mpv build dependencies for macOS",
                command = shell($$"""brew install meson ninja libass libplacebo"""),
            )
        }
        if (matrix.isUbuntu && matrix.ffmpegBuildVariant != null) {
            run(
                name = "Install FFmpeg Dependencies for Ubuntu",
                command = shell("""chmod +x ./ci-helper/install-ffmpeg-deps-ubuntu.sh && ./ci-helper/install-ffmpeg-deps-ubuntu.sh"""),
            )
        }
        if (matrix.isUbuntu && matrix.hasMpvBuildVariant("linux")) {
            run(
                name = "Install mpv Dependencies for Ubuntu",
                command = shell("""chmod +x ./ci-helper/install-mpv-deps-ubuntu.sh && ./ci-helper/install-mpv-deps-ubuntu.sh"""),
            )
        }
    }

    fun JobBuilder<*>.gradleCheck() {
        if (matrix.runTests) {
            val tasks = if (matrix.isWindowsAArch64) {
                // Kotlin/Native does not publish a Windows AArch64 host distribution, so the root
                // check task cannot configure its Native targets on this runner. The mpv desktop
                // suite is architecture-neutral and exercises the freshly built ARM64 runtime.
                ":mediamp-mpv:desktopTest"
            } else {
                "check"
            }
            uses(
                name = "Check",
                action = Retry_Untyped(
                    maxAttempts_Untyped = "2",
                    timeoutMinutes_Untyped = "60",
                    command_Untyped = "./gradlew $tasks " + matrix.gradleArgs,
                ),
            )
        }
    }

    /**
     * Render path matrix: one JVM per scenario plays a clip of known colours in a real Compose
     * window and checks the captured frames. The result table goes to the job summary, the
     * captures to an artifact.
     * GitHub's Windows runners have no GPU and run only the ci tier; Skiko usually falls back from
     * the requested API there, and the table shows where each scenario actually landed.
     * Non-blocking on hosted runners until the results are stable; the GPU test machine
     * ([gpuRenderMatrixInstance]) runs every scenario in strict mode.
     */
    fun JobBuilder<*>.renderPathMatrix(
        tier: String? = null,
        strict: Boolean = false,
        continueOnError: Boolean = true,
    ) {
        if (!matrix.isWindows || !matrix.runTests || matrix.mpvBuildVariant == null) return
        runGradle(
            name = "Render path matrix",
            tasks = listOfNotNull(
                "--continue",
                // Pre-quoted: PowerShell splits an unquoted -Pa.b=c into separate arguments.
                tier?.let { "\"-Pmediamp.mpv.renderpath.tier=$it\"" },
                "\"-Pmediamp.mpv.renderpath.strict=true\"".takeIf { strict },
                ":mediamp-mpv:renderPathMatrix",
            ).toTypedArray(),
            continueOnError = true.takeIf { continueOnError },
        )
        uses(
            name = "Upload render path matrix",
            `if` = "always()",
            action = UploadArtifact(
                name = "render-path-matrix-${matrix.runner.id}",
                path_Untyped = "mediamp-mpv/build/render-path-matrix/",
                overwrite = true,
                ifNoFilesFound = UploadArtifact.BehaviorIfNoFilesFound.Warn,
            ),
        )
    }

    fun JobBuilder<*>.buildFfmpegArtifacts() {
        if (matrix.ffmpegBuildVariant != null) {
            runGradle(
                name = "Build FFmpeg artifacts",
                tasks = arrayOf(":mediamp-ffmpeg:ffmpegBuildAll"),
            )
        }
    }

    fun JobBuilder<*>.uploadWindowsArm64Runtime() {
        if (matrix.isWindowsAArch64) {
            uploadFfmpegRuntimeJar(
                task = ":mediamp-ffmpeg:ffmpegRuntimeJarWindowsArm64",
                artifactName = ArtifactNames.ffmpegRuntimeJar("windows-arm64"),
                path = "mediamp-ffmpeg/build/libs/mediamp-ffmpeg-runtime-*-windows-arm64.jar",
            )
        }
    }

    fun JobBuilder<*>.verifyAppleXcframeworkPublication() {
        if (matrix.isMacOSAArch64 && matrix.hasFfmpegBuildVariant("ios")) {
            runGradle(
                name = "Verify Apple XCFramework publication",
                tasks = arrayOf(
                    "-Dmaven.repo.local=mediamp-ffmpeg/build/maven-local",
                    ":mediamp-ffmpeg:publishFfmpegRuntimeIosXcframeworkPublicationToMavenLocal",
                ),
            )
        }
    }

    fun mavenCentralPublishEnv(): Map<String, String> = mapOf(
        "ORG_GRADLE_PROJECT_mavenCentralUsername" to expr { secrets["ORG_GRADLE_PROJECT_mavenCentralUsername"]!! },
        "ORG_GRADLE_PROJECT_mavenCentralPassword" to expr { secrets["ORG_GRADLE_PROJECT_mavenCentralPassword"]!! },
        "ORG_GRADLE_PROJECT_signingInMemoryKey" to expr { secrets["ORG_GRADLE_PROJECT_signingInMemoryKey"]!! },
        "ORG_GRADLE_PROJECT_signingInMemoryKeyId" to expr { secrets["ORG_GRADLE_PROJECT_signingInMemoryKeyId"]!! },
        "ORG_GRADLE_PROJECT_signingInMemoryKeyPassword" to expr { secrets["ORG_GRADLE_PROJECT_signingInMemoryKeyPassword"]!! },
    )

    fun JobBuilder<*>.publishFfmpegToMavenCentral(vararg tasks: String) {
        runGradle(
            name = "Publish FFmpeg artifacts",
            tasks = tasks,
            env = mavenCentralPublishEnv(),
        )
    }

    fun JobBuilder<*>.uploadFfmpegRuntimeJar(
        task: String,
        artifactName: String,
        path: String,
    ): ActionStep<UploadArtifact.Outputs> {
        runGradle(
            name = "Build FFmpeg runtime jar",
            tasks = arrayOf(task),
        )
        return uses(
            name = "Upload FFmpeg runtime jar",
            action = UploadArtifact(
                name = artifactName,
                path_Untyped = path,
                overwrite = true,
                ifNoFilesFound = UploadArtifact.BehaviorIfNoFilesFound.Error,
            ),
        )
    }

    fun JobBuilder<*>.uploadFfmpegAppleXcframeworkZip(): ActionStep<UploadArtifact.Outputs> {
        runGradle(
            name = "Build FFmpeg Apple XCFramework zip",
            tasks = arrayOf(":mediamp-ffmpeg:ffmpegAppleXcframeworkZip"),
        )
        return uses(
            name = "Upload FFmpeg Apple XCFramework zip",
            action = UploadArtifact(
                name = ArtifactNames.ffmpegAppleXcframeworkZip(),
                path_Untyped = "mediamp-ffmpeg/build/distributions/mediamp-ffmpeg-runtime-ios-xcframework-*.zip",
                overwrite = true,
                ifNoFilesFound = UploadArtifact.BehaviorIfNoFilesFound.Error,
            ),
        )
    }

    /**
     * mpv 在当前 host 上的 runtime jar 任务.
     */
    fun mpvHostRuntimeJarInfo(): Pair<String, String>? = when {
        matrix.isWindows && matrix.isX64 -> ":mediamp-mpv:mpvRuntimeJarWindowsX64" to "windows-x64"
        matrix.isWindows && matrix.isAArch64 -> ":mediamp-mpv:mpvRuntimeJarWindowsArm64" to "windows-arm64"
        matrix.isUbuntu && matrix.isX64 -> ":mediamp-mpv:mpvRuntimeJarLinuxX64" to "linux-x64"
        matrix.isMacOS && matrix.isX64 -> ":mediamp-mpv:mpvRuntimeJarMacosX64" to "macos-x64"
        matrix.isMacOSAArch64 -> ":mediamp-mpv:mpvRuntimeJarMacosArm64" to "macos-arm64"
        else -> null
    }

    /**
     * Build 流程: 仅验证 mpv 原生构建不挂 (不上传).
     */
    fun JobBuilder<*>.buildMpvArtifacts() {
        if (matrix.mpvBuildVariant == null) return
        val (task, _) = mpvHostRuntimeJarInfo() ?: return
        runGradle(
            name = "Build mpv runtime jar",
            tasks = arrayOf(task),
        )
        // 零配置合同验证: runtime jar 上 classpath, 不调 prepareLibraries, 独立 JVM
        runGradle(
            name = "Verify mpv zero-config loading",
            tasks = arrayOf(":mediamp-mpv:zeroConfigTest"),
        )
    }

    /**
     * Build 流程: 验证 mpv 的 Maven 发布链路 (KMP 模块 + 当前平台 runtime publication + 聚合工件),
     * 发布到隔离的本地 repo, 不污染 runner 的 ~/.m2.
     */
    fun JobBuilder<*>.verifyMpvPublication() {
        if (matrix.mpvBuildVariant == null) return
        runGradle(
            name = "Verify mpv Maven publication",
            tasks = arrayOf(
                // 预引号: PowerShell 会把未引号的 -Dmaven.repo.local=... 分词拆坏
                "\"-Dmaven.repo.local=mediamp-mpv/build/maven-local\"",
                if (matrix.isWindowsAArch64) {
                    // windows-11-arm does not provide an Android SDK; validate only the ARM64 runtime publication.
                    ":mediamp-mpv:publishMpvRuntimeWindowsArm64PublicationToMavenLocal"
                } else {
                    ":mediamp-mpv:publishToMavenLocal"
                },
            ),
        )
    }

    /**
     * Release 流程: 构建并上传 mpv runtime jar, 供 publish job 作为 prebuilt jar 消费.
     */
    fun JobBuilder<*>.uploadMpvRuntimeJar(): ActionStep<UploadArtifact.Outputs>? {
        if (matrix.mpvBuildVariant == null) return null
        val (task, platformId) = mpvHostRuntimeJarInfo() ?: return null
        runGradle(
            name = "Build mpv runtime jar",
            tasks = arrayOf(task),
        )
        return uses(
            name = "Upload mpv runtime jar",
            action = UploadArtifact(
                name = ArtifactNames.mpvRuntimeJar(platformId),
                path_Untyped = "mediamp-mpv/build/libs/mediamp-mpv-runtime-*-$platformId.jar",
                overwrite = true,
                ifNoFilesFound = UploadArtifact.BehaviorIfNoFilesFound.Error,
            ),
        )
    }

    fun JobBuilder<*>.cleanupTempFiles() {
        if (matrix.selfHosted and matrix.isMacOSAArch64) {
            run(
                name = "Cleanup temp files",
                command = shell("""chmod +x ./ci-helper/cleanup-temp-files-macos.sh && ./ci-helper/cleanup-temp-files-macos.sh"""),
                continueOnError = true,
            )
        }
    }
}

/// ENV

object Secrets {
    val SecretsContext.GITHUB_REPOSITORY by SecretsContext.propertyToExprPath
}


/// EXTENSIONS

val GitHubContext.isAnimekoRepository
    get() = """$repository == 'open-ani/mediamp'"""

val MatrixInstance.isX64 get() = arch == Arch.X64
val MatrixInstance.isAArch64 get() = arch == Arch.AARCH64

val MatrixInstance.isMacOS get() = os == OS.MACOS
val MatrixInstance.isWindows get() = os == OS.WINDOWS
val MatrixInstance.isUbuntu get() = os == OS.UBUNTU
val MatrixInstance.isUnix get() = (os == OS.UBUNTU) or (os == (OS.MACOS))

val MatrixInstance.isMacOSAArch64 get() = (os == OS.MACOS) and (arch == Arch.AARCH64)
val MatrixInstance.isMacOSX64 get() = (os == OS.MACOS) and (arch == Arch.X64)
val MatrixInstance.isWindowsAArch64 get() = (os == OS.WINDOWS) and (arch == Arch.AARCH64)
fun MatrixInstance.hasFfmpegBuildVariant(variant: String): Boolean {
    return ffmpegBuildVariant?.split(',')?.map { it.trim() }?.any { it == variant } == true
}

fun MatrixInstance.hasMpvBuildVariant(variant: String): Boolean {
    return mpvBuildVariant?.split(',')?.map { it.trim() }?.any { it == variant } == true
}

// only for highlighting (though this does not work in KT 2.1.0)
fun shell(@Language("shell") command: String) = command

infix fun String.and(other: String) = "($this) && ($other)"
infix fun String.or(other: String) = "($this) || ($other)"

// 由于 infix 优先级问题, 这里要求使用传统调用方式.
fun String.eq(other: OS) = this.eq(other.toString())
fun String.eq(other: String) = "($this == '$other')"
fun String.eq(other: Boolean) = "($this == $other)"
fun String.neq(other: String) = "($this != '$other')"
fun String.neq(other: Boolean) = "($this != $other)"

operator fun String.not() = "!($this)"
