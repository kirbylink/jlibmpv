# jlibmpv

Java bindings for the [libmpv](https://mpv.io/manual/stable/#libmpv) in-process video
player, built on top of [JNA](https://github.com/java-native-access/jna).

`jlibmpv` embeds an [mpv](https://mpv.io) player directly into a Java process: create a
handle, load a file (or an EDL list of segments), and render the frames either into a
Swing `GLCanvas` (OpenGL) or into a software pixel buffer (no GPU required).

> **Licensing note.** The Java code in this repository is MIT-licensed and does **not**
> bundle any native binaries. The native `libmpv` library it talks to is
> **dual-licensed** under [LGPL-2.1-or-later](https://www.gnu.org/licenses/lgpl-2.1.html)
> and [GPL-3.0-or-later](https://www.gnu.org/licenses/gpl-3.0.html) — which one applies
> depends on how the native build was made — and must be provided at runtime by you (or
> by your application). The [`mpv-natives`](https://github.com/kirbylink/mpv-natives)
> assets, fetchable via the opt-in `RemoteNativeLocator`, are built on the LGPL path, so
> they can be embedded into any application. This keeps the library itself free of both.

## Modules

| Artifact | Description |
|---|---|
| `jlibmpv-core` | The player handle, JNA bridge to `libmpv`, frame-accurate option helpers, event listeners. No GUI dependencies. |
| `jlibmpv-edl` | Parsing of MPV EDL files and derivation of preview/cut geometry. Pure Java. |
| `jlibmpv-swing` | Swing integration: a JOGL-backed render panel that draws the player into a `JComponent`. |
| `jlibmpv-examples` | Runnable quick-start examples. |

## Installation

jlibmpv is published to **Maven Central**. Add the modules you need — typically
`jlibmpv-core` (player handle and JNA bridge), plus `jlibmpv-swing` for the
Swing render panel and `jlibmpv-edl` for EDL parsing. The `jlibmpv-examples`
module is a showcase and is not published.

**Maven**

```xml
<dependency>
  <groupId>io.github.kirbylink</groupId>
  <artifactId>jlibmpv-core</artifactId>
  <version>0.1.0</version>
</dependency>
```

**Gradle**

```groovy
implementation 'io.github.kirbylink:jlibmpv-core:0.1.0'
```

## Requirements

- **JDK 17+**
- A loadable `libmpv` at runtime (see below). Reference version: mpv `v0.41.0`
  (client API 131077).
- For the OpenGL render path (Swing): an OpenGL 3.0+ core context. The render
  panel requests a core profile (4.x, falling back to 3.x); on a context older
  than 3.0 (e.g. a virtual machine without 3D acceleration) it logs a warning
  and renders a black window, so the software render mode is the better choice
  there.
- On Windows, the OpenGL render path additionally requires the JVM to be started
  with `--add-opens java.desktop/sun.awt=ALL-UNNAMED` (see [OpenGL on
  Windows](#opengl-on-windows-the---add-opens-jvm-flag)). The software render mode
  never needs the flag.

## Getting `libmpv`

The library locates the native library through a `MpvLibraryLocator` (see the core module
Javadoc). Out of the box it checks:

1. the system property `-Dmpv.libmpv.path=/path/to/libmpv`,
2. a `libmpv` bundled on the classpath (native classifier jars, see `ClasspathNativeLocator`),
3. the default platform locations (e.g. `libmpv.so` / `mpv.dll` / `libmpv.dylib`).

On Linux a package manager usually suffices (`apt install libmpv1`), on macOS
`brew install mpv`.

Alternatively, the opt-in `RemoteNativeLocator` downloads a self-built,
self-contained `libmpv` from the [`mpv-natives`](https://github.com/kirbylink/mpv-natives)
releases (pinned to the same mpv version the bindings are validated against),
verifies its SHA-256 against the release `checksums.txt`, and caches it under
`~/.jlibmpv/natives-remote/<version>/` — no download or checksum on subsequent
starts. It is **not** part of the default chain, so `MpvPlayer.create()` never
touches the network. Currently only x86_64/amd64 assets are published (Linux,
Windows); ARM64 and 32-bit builds get an empty result and must resolve
`libmpv` another way. macOS ships a universal binary:

```java
var player = MpvPlayer.create(new RemoteNativeLocator()); // pinned version
// or an explicit mpv version:
var player = MpvPlayer.create(new RemoteNativeLocator("0.41.0"));
```

## Usage (in-process player + Swing)

```java
var player = MpvPlayer.create();          // locates libmpv via the default locators
player.setStartPaused(true);
player.initialize();
player.loadFile("/path/to/movie.mkv");

var panel = new MpvRenderPanel(player);   // JOGL canvas
player.addTimeListener(pos -> System.out.println("position: " + pos));

var frame = new JFrame("jlibmpv") {{
  setDefaultCloseOperation(EXIT_ON_CLOSE);
  add(panel);
  pack();
  setLocationRelativeTo(null);
  setVisible(true);
}};
panel.start();
```

Closing the frame should call `panel.stop()` and then `player.close()` so that the render
context is freed on its owning GL thread before the handle is destroyed.

### Software rendering (no GPU)

The same API works with the software render API, which decodes into a CPU pixel
buffer and needs no GPU or OpenGL:

```java
var player = MpvPlayer.create(
    new MpvConfig().renderApi(MpvConfig.RenderApi.SOFTWARE));
player.setStartPaused(true);
player.initialize();
player.loadFile("/path/to/movie.mkv");

var panel = new MpvSwImagePanel(player);  // Java2D, no GL
panel.start();
```

This is the mode for headless machines, virtual machines without 3D
acceleration, and CI.

## OpenGL on Windows: the `--add-opens` JVM flag

The software render mode above is portable across platforms and needs no
special start-up. The OpenGL render path is the same, **except on Windows**.

The GL path renders through JOGL, which on Windows reflects into the
JDK-internal, module-encapsulated `sun.awt.*` classes to map the WGL pixel
formats that the GPU driver advertises onto AWT `GraphicsConfiguration`s.
Since JDK 9 that package is encapsulated, so without the flag JOGL cannot
introspect the hardware pixel formats and the render context fails to create,
throwing `GLException: Unable to determine GraphicsConfiguration` while the
window is being shown (before any GL callback runs).

The remedy is a **JVM start-up option** that the embedding application supplies:

```
java --add-opens java.desktop/sun.awt=ALL-UNNAMED -jar your-app.jar
```

For a library this flag cannot be set from its own code: it is fixed at JVM
start-up, there is no runtime API for it, and a manifest `Add-Opens` would only
open the library's *own* packages (the wrong direction). So the flag belongs to
whatever launcher starts the JVM:

- `java -jar` / `java -cp` — put it in front of `-jar` / `-cp`.
- a packaged application (`jpackage`, a `.bat`/`.sh` launcher, an IDE run
  configuration, `warp`) — add it to the generated launch command.

Notes on scope and platforms:

- **Only the OpenGL path, only Windows.** The software render mode never touches
  `sun.awt` and needs no flag on any platform.
- **macOS** does not fail on a missing flag, but it prints noisy
  `Caught AppContextInfo (Bug 1004)` stack traces to `stderr` (JOGL catches them
  and falls back). The flag suppresses the noise; the video still plays either
  way.
- **Linux (X11/GLX)** needs no flag at all.
- A missing flag is **not** the same as "no usable GPU". On Windows it always
  yields the hard failure above, regardless of how capable the GPU is; on a VM
  without 3D acceleration you will additionally hit the "OpenGL too old"
  warning once the flag is present. In both cases the software render mode works
  around it.

In short: document the flag next to whatever launches the JVM, and keep the
software render mode available as the GPU-free fallback.

## Trying it out

The `examples` module ships a runnable `QuickStart` player. Its
[README](examples/README.md) explains how to start it with Maven or plain
`java`, how `libmpv` is located, and how to use the GPU-free `--sw` render
mode.

## Building

```sh
mvn verify
```

Runs unit tests, integration tests (`*IT`), JaCoCo reports and Checkstyle. GUI integration
tests need a display; on a headless machine use a virtual framebuffer:

```sh
xvfb-run -a -s "-screen 0 1920x1080x24" mvn verify
```

See [BUILD.md](BUILD.md) for more.

## CI

This repository is developed on Gitea (CI: Drone, `.drone.yml`) and mirrored to GitHub.
GitHub CI is driven by the workflows in `.github/workflows/`; the Gitea-specific `.drone.yml`
is not part of the GitHub mirror.

## License

[MIT](LICENSE). The native `libmpv` binary (dual-licensed LGPL-2.1-or-later / GPL-3.0-or-later)
is **not** distributed with this library.