# Changelog

All notable changes to this project are documented in this file, based on
[Keep a Changelog](https://keepachangelog.com/).

The format is based on [Semantic Versioning](https://semver.org/).

## [Unreleased]

## [0.1.0] - 2026-12-23
### Added
- Initial project structure: Maven multi-module build (`core`, `edl`, `swing`, `examples`).
- `jlibmpv-core`: `MpvFrameAccurateFlags` (frame-accurate MPV option helpers).
- `jlibmpv-edl`: `EdlSegments` (MPV EDL parsing and preview/cut geometry) with unit tests.
- Build: Checkstyle (Google), JaCoCo (unit + integration), Surefire/Failsafe test split,  source and Javadoc jar packaging.
- CI: Drone pipeline for Gitea, GitHub Actions workflow for GitHub, SonarQube analysis.
- Software rendering: `MpvConfig.RenderApi.SOFTWARE` plus `MpvSwImagePanel` (Java2D display  without GPU/OpenGL), a paced software render loop in `MpvPlayer`, and a `--sw` mode in the  QuickStart example.
- `RemoteNativeLocator`: opt-in locator that downloads a self-contained `libmpv` build from  the `mpv-natives` release, verifies its SHA-256, and caches it under  `~/.jlibmpv/natives-remote/`. Not part of the default locator chain, so the default  `MpvPlayer.create()` never touches the network. Currently publishes x86_64/amd64 assets  (Linux, Windows) plus a universal macOS binary.
- `ClasspathNativeLocator` resolves a `libmpv` bundled on the classpath under  `natives/<os>/<arch>/` and, on macOS, also accepts a **universal** dylib (one  file carrying both `arm64` and `x86_64`) at `natives/macos/libmpv.dylib`  without an architecture subdirectory, so a self-contained distribution does  not have to duplicate the same file per architecture. Per-arch resources take  precedence.
- Runnable examples fat jar with an interactive player (`InteractivePlayer`): a single  `java -jar` entry point that plays a given file and maps the common player operations  (play/pause, seek, frame step) onto keyboard keys, doubling as a living API reference.
- When the OpenGL video pipeline fails to start (for example no usable OpenGL context,  or a failed render-context creation), `MpvRenderPanel` reports the failure on the EDT  through a settable `StartupFailureHandler` instead of leaving a black window. The  library never terminates the JVM by itself — the host application decides what to do  (show a message and stay up, fall back to software rendering, or, for a standalone  process, exit). The examples install a "log and exit" handler.
- Aspect-ratio-preserving video scaling in `MpvRenderPanel`: when the window size  differs from the frame size, the frame is scaled and centered (letterboxed/pillarboxed)  into the window instead of being stretched or cropped. It renders into a window-sized  offscreen framebuffer and blits the fit region, so the aspect-corrected display size  (`MpvPlayer.getDisplaySize()`) drives the fit, reproducing mpv's own  letterbox/pillarbox decision. New `MpvPlayer` API: `getVideoSize()` (native  frame size), `getDisplaySize()` (aspect-corrected display size) and the  `MpvPlayer.VideoSize` record.
- add software rendering API with Java2D panel
- add RemoteNativeLocator for self-contained mpv-natives releases

### Changed
- present the mpv frame via an offscreen framebuffer

### Fixed
- let the application decide what to do on a GL startup failure
- decode native strings from libmpv as UTF-8
- force LC_NUMERIC=C on macOS before creating an mpv handle

[unreleased]: https://git.phoenix.ipv64.de/David/jlibmpv.git/compare/main...HEAD
[0.1.0]: https://git.phoenix.ipv64.de/David/jlibmpv.git/releases/tag/0.1.0
