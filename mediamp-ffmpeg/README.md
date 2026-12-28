# mediamp-ffmpeg

`mediamp-ffmpeg` is a Kotlin Multiplatform wrapper around the FFmpeg command-line tool.

The published artifacts provide a common `FFmpegKit` API, but the runtime packaging behavior differs by platform.

## Coordinates

Core API:

```kotlin
implementation("org.openani.mediamp:mediamp-ffmpeg:<version>")
```

Desktop runtime artifacts:

```kotlin
runtimeOnly("org.openani.mediamp:mediamp-ffmpeg-runtime-macos-arm64:<version>")
runtimeOnly("org.openani.mediamp:mediamp-ffmpeg-runtime-macos-x64:<version>")
runtimeOnly("org.openani.mediamp:mediamp-ffmpeg-runtime-linux-x64:<version>")
runtimeOnly("org.openani.mediamp:mediamp-ffmpeg-runtime-windows-x64:<version>")
```

If your desktop Gradle variant resolution is configured correctly, the matching runtime JAR may be selected automatically. If runtime extraction fails at startup, add the platform-specific runtime dependency explicitly.

iOS runtime:

```bash
./gradlew :mediamp-ffmpeg:ffmpegCreateAppleXcframework
```

Published Apple runtime artifact:

```text
org.openani.mediamp:mediamp-ffmpeg-runtime-ios-xcframework:<version>@zip
```

The Apple runtime is built as `MediampFFmpegKit.xcframework` and published as a Maven `zip` artifact. This repository wires Kotlin/Native cinterop against the locally generated framework for the iOS targets in `mediamp-ffmpeg`. Automatic external consumption is not finalized yet, so the published zip is meant for manual resolution or a future consumer plugin rather than a direct `implementation(...)` dependency.

For consumer-side wiring of the published Apple runtime, see [ios-embed-framework.md](ios-embed-framework.md).

## What gets published

`mediamp-ffmpeg` gives you the cross-platform Kotlin API.

Platform runtime behavior:

- Android: native FFmpeg binaries are packaged into the AAR and then into the APK.
- Desktop JVM: FFmpeg binaries are packaged in a separate runtime JAR.
- iOS: FFmpeg is linked into a locally generated Apple XCFramework and invoked through Kotlin/Native cinterop.

## API

Main entry point:

```kotlin
import org.openani.mediamp.ffmpeg.FFmpegKit

val kit = FFmpegKit()
```

Run a command and wait for completion:

```kotlin
val result = kit.execute(
    listOf("-hide_banner", "-version"),
)

println(result.exitCode)
println(result.isSuccess)
```

Receive FFmpeg logs via `av_log_set_callback`:

```kotlin
FFmpegKit.setLogHandler { message ->
    println("ffmpeg[level=${message.level}] ${message.line}")
}
```

A command can also be given a log handler of its own. It receives that command's lines only; the process-wide handler still receives them as well:

```kotlin
val result = kit.execute(listOf("-hide_banner", "-i", "input.mkv")) { message ->
    println(message.line)
}
```

`FFmpegResult` contains:

- `exitCode`
- `isSuccess`

### One command at a time

FFmpeg's command-line tool keeps its state in process globals, so a process can run only one command at a time. `execute` calls made while a command is running wait for their turn and are served in the order they were made.

`FFmpegKit.pendingExecutions` is the number of calls that are waiting. A caller that keeps one command running for a long time, such as a live transcode, should watch it and cancel its own call when the value becomes positive: otherwise a short job elsewhere in the application (remuxing a finished download, say) waits for as long as the transcode runs.

### Cancellation

Cancelling the coroutine that called `execute` stops the command. FFmpeg is asked to return as soon as possible, also when it is blocked reading from the network or still opening its input, and `execute` throws `CancellationException` only after FFmpeg has actually returned. The next command therefore never overlaps with a cancelled one.

A cancelled command does not finish its output: the last segment or the container trailer may be missing, so treat what it was writing when it stopped as incomplete. A call cancelled while still waiting for its turn never starts FFmpeg.

While running inside the application's process, FFmpeg leaves the process's signal handlers and standard input alone; cancellation is the only way to stop it.

## Android usage

Android requires one-time initialization before the first FFmpeg call:

```kotlin
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        FFmpegKit.initialize(this)
    }
}
```

Then use it normally:

```kotlin
val result = FFmpegKit().execute(listOf("-hide_banner", "-version"))
```

Notes:

- `FFmpegKit.initialize(context)` must be called before `execute`.
- If `libffmpegkitjni.so` is present in `nativeLibraryDir`, Android loads it with `System.loadLibrary("ffmpegkitjni")`.

## Desktop JVM usage

Desktop must explicitly choose a runtime library directory strategy before first use.

Use a custom runtime directory:

```kotlin
FFmpegKit.setRuntimeLibraryDirectory("D:/mediamp-runtime/ffmpeg")
```

Or use the default temporary extraction directory:

```kotlin
FFmpegKit.useDefaultRuntimeLibraryDirectory()
```

```kotlin
val result = FFmpegKit().execute(listOf("-hide_banner", "-version"))
```

Runtime behavior:

- Desktop callers must invoke exactly one of `FFmpegKit.setRuntimeLibraryDirectory(path)` or `FFmpegKit.useDefaultRuntimeLibraryDirectory()` before first use.
- The library extracts FFmpeg binaries from the runtime JAR on first use when the chosen runtime directory does not already contain the wrapper library.
- Desktop JVM loads the JNI wrapper first and relies on platform-native dependency resolution from the extracted runtime directory.
- On Windows it temporarily adds the extraction directory to the DLL search path while loading the JNI wrapper.
- On macOS runtime libraries are rewritten to `@loader_path/...` so loading the JNI wrapper resolves the bundled FFmpeg dylibs.
- On Linux desktop builds embed `RUNPATH=$ORIGIN` so loading the JNI wrapper resolves the bundled FFmpeg shared libraries.
- Desktop runtimes built from this repository include FFmpeg `http` / `https` / `tls` protocol support.

If you see an error like `ffmpeg-natives.txt not found on classpath`, the platform runtime JAR is missing from the runtime classpath.

## iOS usage

```kotlin
val result = FFmpegKit().execute(listOf("-hide_banner", "-version"))
```

Build the Apple runtime before compiling or linking the iOS targets:

```bash
./gradlew :mediamp-ffmpeg:ffmpegCreateAppleXcframework
```

This produces `build/apple-xcframework/MediampFFmpegKit.xcframework` from two generated slices:

- `ios-arm64`
- `ios-arm64-simulator`

Repository-local behavior:

- `mediamp-ffmpeg` configures Kotlin/Native cinterop against the generated `MediampFFmpegKit.framework` slices.
- `FFmpegKit` calls `ffmpegkit_execute` and `ffmpegkit_set_log_callback` directly through cinterop.
- `FFmpegKit.initialize(path)` is kept for source compatibility on iOS, but it is now a no-op.

The old Apple runtime JAR model and loose `.dylib` embedding flow are no longer used by this module.

## Transcoding

Besides remuxing, the bundled FFmpeg can decode a video, draw subtitles into the picture and encode the result as H.264 in HLS segments. The pieces are the same on every platform except for the encoder.

### Subtitles

The `subtitles` filter renders ASS and SRT with libass, which is linked statically into `libavfilter` together with FreeType, FriBidi and HarfBuzz.

Fonts are looked up by the family names in the script through Core Text on macOS and iOS and through DirectWrite on Windows. Linux and Android builds have no system font lookup. There, and as a last resort everywhere, the filter's `default_font` option names a font file to use for every family that cannot be resolved:

```
-vf "subtitles=filename=/path/to/script.ass:default_font=/system/fonts/NotoSansCJK-Regular.ttc"
```

Without it, no text is drawn on Linux and Android. Of a font collection (`.ttc`), the first face is used. The option is an addition of this build (`subtitles-default-font.patch`), not part of upstream FFmpeg.

### H.264 encoders

The runtime carries no encoder library of its own; it uses the one each system provides. This keeps the runtime LGPL.

| Platform | Encoder | Notes |
|----------|---------|-------|
| macOS, iOS | `h264_videotoolbox` | Add `-allow_sw 1` to fall back to the software encoder where there is no hardware one (virtual machines, the simulator). |
| Android | `h264_mediacodec` | Give it `-pix_fmt nv12`; not every device accepts `yuv420p`. It cannot place a key frame on request: `-force_key_frames` has no effect, and key frames follow `-g`, rounded to whole seconds of the output frame rate. |
| Windows | `h264_mf` | Media Foundation. Missing on N editions and on Windows Server without the Media Foundation feature. |
| Linux | `h264_vaapi`, `h264_nvenc` | VAAPI needs `-vaapi_device <render node>` and `format=nv12,hwupload` at the end of the filter chain. NVENC needs `-forced-idr 1` for `-force_key_frames` to produce frames a segment can start with. There is no software encoder. |

Whether an encoder can actually be used is a property of the machine (a GPU and its driver, an optional system component), so try it with a short command before relying on it.

FFmpeg's default distance between key frames is 12 frames for all of these encoders. Set `-g` to the segment length in frames, and on every platform but Android pin the key frames to the segment boundaries with `-force_key_frames`.

### Other pieces

- Muxers: `hls` (MPEG-TS segments) and `null`.
- Hardware decoding: `-hwaccel videotoolbox` on macOS and iOS (on iOS for H.264 and HEVC only), and the `h264_mediacodec`, `hevc_mediacodec`, `vp9_mediacodec` and `av1_mediacodec` decoders on Android.
- Android can read plain `http://` URLs, which is enough for a stream served on the loopback interface. `https://` is not available there.

## Recommended dependency patterns

KMP shared module:

```kotlin
kotlin {
    sourceSets {
        commonMain.dependencies {
            implementation("org.openani.mediamp:mediamp-ffmpeg:<version>")
        }
    }
}
```

iOS app:

```kotlin
// Repository-local Apple flow:
// 1. Build the Apple runtime
//    ./gradlew :mediamp-ffmpeg:ffmpegCreateAppleXcframework
// 2. Compile/link the iOS targets in this repo
// 3. Embed MediampFFmpegKit.xcframework if you wrap this module in an Xcode app
```

Android app:

```kotlin
dependencies {
    implementation("org.openani.mediamp:mediamp-ffmpeg:<version>")
}
```

Desktop JVM app with explicit runtime:

```kotlin
dependencies {
    implementation("org.openani.mediamp:mediamp-ffmpeg:<version>")
    runtimeOnly("org.openani.mediamp:mediamp-ffmpeg-runtime-macos-arm64:<version>")
}
```

## Known limitations

- Apple runtime is published as an XCFramework zip, but external automatic consumption is not finalized yet; consumers still need their own unzip and cinterop wiring.
- Consumer-side Apple wiring is documented in [ios-embed-framework.md](ios-embed-framework.md), but it is still a manual integration flow.
- Desktop runtime resolution may need an explicit platform runtime dependency in non-standard Gradle setups.
- This wrapper currently exposes the FFmpeg CLI model, not a typed transcoding API.
