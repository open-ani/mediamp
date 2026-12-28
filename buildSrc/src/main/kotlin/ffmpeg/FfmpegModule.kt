package ffmpeg

import org.gradle.api.Project

fun Project.configureMediampFfmpegModule() {
    val context = FfmpegBuildContext(
        this,
        ffmpegPatches = listOf(
            "fix-prepare-cli-args-on-win-and-clean-up.patch",
            // Builds on the re-entrancy reset of the patch above.
            "embedded-run-control.patch",
            "subtitles-default-font.patch",
            "mediacodec-encoder-restart.patch",
        ).map(project.projectDir::resolve),
    )
    registerHostFfmpegTasks(context)
    val desktopRuntimeJarTasks = registerDesktopRuntimeJarTasks(context)
    val appleXcframeworkArtifact = registerAppleXcframeworkArtifact(context)
    val prepareTask = registerAndroidJniPackaging(context)
    wireAndroidJniPackaging(context, prepareTask)
    configureRuntimePublishing(context, desktopRuntimeJarTasks, appleXcframeworkArtifact)
}
