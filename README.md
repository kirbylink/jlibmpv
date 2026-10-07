# jlibmpv

Java bindings for the [libmpv](https://mpv.io/manual/stable/#libmpv) in-process video
player, built on top of [JNA](https://github.com/java-native-access/jna).

`jlibmpv` embeds an [mpv](https://mpv.io) player directly into a Java process: create a
handle, load a file (or an EDL list of segments), and render the frames either into a
Swing `GLCanvas` (OpenGL) or into a software pixel buffer (no GPU required).

> **Licensing note.** The Java code in this repository is MIT-licensed and does **not**
> bundle any native binaries. The native `libmpv` library it talks to is
> [GPL-3.0](https://www.gnu.org/licenses/gpl-3.0.html) licensed and must be provided at
> runtime by you (or by your application). This keeps the library itself free of the GPL.

## Modules

| Artifact | Description |
|---|---|
| `jlibmpv-core` | The player handle, JNA bridge to `libmpv`, frame-accurate option helpers, event listeners. No GUI dependencies. |
| `jlibmpv-edl` | Parsing of MPV EDL files and derivation of preview/cut geometry. Pure Java. |
| `jlibmpv-swing` | Swing integration: a JOGL-backed render panel that draws the player into a `JComponent`. |
| `jlibmpv-examples` | Runnable quick-start examples. |

## Requirements

- **JDK 17+**
- A loadable `libmpv` at runtime (see below). Reference version: mpv `v0.41.0`
  (client API 131077).
- For the OpenGL render path (Swing): an OpenGL 3.0+ core context. The render
  panel requests a core profile (4.x, falling back to 3.x); on a context older
  than 3.0 (e.g. a virtual machine without 3D acceleration) it logs a warning
  and renders a black window, so the software render mode is the better choice
  there.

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
The `.drone.yml` file is inert on GitHub — GitHub CI is driven by the workflows in
`.github/workflows/`.

## License

[MIT](LICENSE). The native `libmpv` binary is GPL-3.0 and is **not** distributed with this
library.