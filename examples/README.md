# jlibmpv examples

Runnable quick-start examples for jlibmpv. This is the place to look at if you
want to try the library without writing any code.

Currently included:

- **`QuickStart`** -- loads a media file and plays it in a small Swing window.
  Closes the window to stop the player.
- **`InteractivePlayer`** -- same, plus keyboard control over the common player
  operations (play/pause, seek, frame step) and a status bar. Useful as a
  quick reference for how the `MpvPlayer` API is driven.
- **`ClampVerify`** -- self-test of the OpenGL render pipeline. It renders a
  ramp of eight vertical luma bands through the GL path, captures one frame
  in-process from the panel's offscreen framebuffer (no screen capture, no
  timing race), compares each band's brightness against the source, and writes
  the captured frame to a PNG. With no image argument it generates the band
  ramp itself (720x576, luma 0/16/64/128/192/235/255/80), so it runs with a
  single command and no fixture; pass an image to verify that file instead. Use
  it to answer "does the GL pipeline render correctly on this machine" (not
  black, not clamped, not scrambled) in one shot. Exits by itself with 0
  (rendered correctly), 1 (bright bands rendered dark -- a clamp), or 3 (no
  frame rendered).
- **`ScaleVerify`** -- numeric regression probe for upscale scaling artifacts
  (banding / posterization) in the OpenGL render pipeline. It renders a 4:3
  luma/hue ramp at 1:1 and upscaled frame sizes, captures each frame
  in-process and reports banding metrics. A diagnostic rather than a reference
  example; its JavaDoc documents the full option set (`--sw`, `--dither`,
  `--scale`, `--cscale`, `--size`, `--evidence-dir`) and the exit codes.

## Requirements

- JDK 17+ and Maven
- A loadable `libmpv` at runtime (reference version: mpv `v0.41.0`), either
  installed on the system (e.g. `apt install libmpv1`) or provided via an
  explicit path (see below)
- For the OpenGL render path (the default): a GPU with an OpenGL 3.0+ core
  context. The render panel requests a core profile (4.x, falling back to 3.x);
  if only an older context is available (e.g. a VM without 3D acceleration) the
  software render mode (`--sw`) should be used instead. The software render
  mode needs no GPU at all.

## How to find your libmpv

The library resolves `libmpv` at startup through a chain of locators. For the
examples fat jar that chain reduces to:

1. **System property** `-Dmpv.libmpv.path=/absolute/path/to/libmpv` (highest priority)
2. **OS default lookup** -- `libmpv.so` / `mpv.dll` / `libmpv.dylib` on the
   usual search paths (`LD_LIBRARY_PATH` / `PATH` / standard directories)

The full library chain also has a *bundled classpath* step
(`ClasspathNativeLocator`) between the two. The fat jar below does **not**
bundle a `libmpv` (see the note under "Running the fat jar"), so that step finds
nothing and falls through to the OS default lookup. To ship your own `libmpv`
on the classpath, see
[BUILD.md → Bundling libmpv on the classpath](../BUILD.md#bundling-libmpv-on-the-classpath).

On Linux, `apt install libmpv1` (or your distro's equivalent) is the easiest
option. If your system library is missing or too old, download the native
libmpv build for your platform (mpv `v0.41.0`) and pass its path with
`-Dmpv.libmpv.path`.

## Running the fat jar (easiest)

The examples module builds a self-contained fat jar containing jlibmpv, its
dependencies (JNA, JOGL + per-platform natives, slf4j) and the examples
themselves. "Self-contained" here means *everything the examples need to start
except `libmpv`*: the GL rendering stack (JOGL/gluegen natives) is bundled, but
`libmpv` is **not** -- it must still be resolvable on the machine (system
property or OS default, see above). This keeps the jar small and the native
`libmpv` (and its own license) entirely up to you:

```bash
mvn -q package -Dmaven.test.skip=true -pl examples -am
```

Start it with `java -jar`. No classpath file, no local-repository lookups:

```bash
# 1) quick start (default)
java -jar examples/target/jlibmpv-examples.jar /path/to/video.mp4

# 2) software rendering (no GPU required)
java -jar examples/target/jlibmpv-examples.jar --sw /path/to/video.mp4

# 3) the interactive player (keyboard control, status bar)
java -jar examples/target/jlibmpv-examples.jar --interactive /path/to/video.mp4

# combined: interactive player with software rendering
java -jar examples/target/jlibmpv-examples.jar --interactive --sw /path/to/video.mp4

# 4) self-test the GL render pipeline (generates its own band ramp -- no fixture needed)
#    (renders one frame, captures it in-process, prints a verdict, exits by itself)
java -jar examples/target/jlibmpv-examples.jar --clamp
java -jar examples/target/jlibmpv-examples.jar --clamp --evidence /tmp/clamped.png

# 4b) verify a specific band test image instead of the generated ramp
java -jar examples/target/jlibmpv-examples.jar --clamp /path/to/bands.png

# point at an explicit library location (combined with any of the above)
java -Dmpv.libmpv.path=/path/to/libmpv.so \
     -jar examples/target/jlibmpv-examples.jar /path/to/video.mp4

# on Windows: the JOGL GL path needs --add-opens in front of -jar (see Notes below)
java --add-opens java.desktop/sun.awt=ALL-UNNAMED \
     -jar examples/target/jlibmpv-examples.jar /path/to/video.mp4
```

Notes:

- `--sw` and `--interactive` are options of the jar's entry point
  (`io.github.kirbylink.mpv.examples.Examples`), which forwards everything
  else to the selected example.
- If the machine has no usable OpenGL context (VM without 3D acceleration),
  the GL path fails with an actionable error and exits; relaunch with
  `--sw`.
- On Windows the JOGL OpenGL path additionally requires starting the JVM
  with `--add-opens java.desktop/sun.awt=ALL-UNNAMED` (see
  [Troubleshooting](#troubleshooting)).

### InteractivePlayer keys

| Key | Action | `MpvPlayer` method |
|---|---|---|
| Space | play / pause | `togglePlay()` |
| Left / Right | seek 10 s back / forward | `seekRelative(-10)` / `seekRelative(10)` |
| Up / Down | keyframe back / forward | `seekKeyframeBackward()` / `seekKeyframeForward()` |
| , / . | step one frame back / forward | `frameBackStep()` / `frameStep()` |
| Q | stop and exit | `close()` |

All keys sit on the same physical keys of QWERTY, QWERTZ and AZERTY
layouts (arrows, space, comma, period, letter Q), so the bindings work
without re-mapping on international keyboards.

For a production-grade integration of the same API (cutlist / EDL driven
playback, manual cut workflow) see the OTR-Verwaltung project.

## Running with Maven

Run from the **repository root**. The examples module depends on the other
modules, so install them once first (and again after you changed jlibmpv
code):

```bash
mvn -q install -Dmaven.test.skip=true
```

Use `-Dmaven.test.skip=true`, not `-DskipTests`: the latter skips surefire
(unit tests) but **not** failsafe (integration tests), so a plain
`mvn install -DskipTests` would still run the Swing `*IT` tests (which need a
display and a usable GL context). `-Dmaven.test.skip=true` skips compilation
and execution of both, which is what you want for a quick install.

Then start the example. Pick the variant that matches your setup:

```bash
# 1) system libmpv, OpenGL rendering (default)
mvn -q exec:java -pl examples \
    -Dexec.mainClass=io.github.kirbylink.mpv.examples.QuickStart \
    -Dexec.args="/path/to/video.mp4"

# 2) software rendering (no GPU required; uses the SW render API)
mvn -q exec:java -pl examples \
    -Dexec.mainClass=io.github.kirbylink.mpv.examples.QuickStart \
    -Dexec.args="--sw /path/to/video.mp4"

# 3) explicit libmpv location (combined with 1) or 2)
mvn -q exec:java -pl examples \
    -Dexec.mainClass=io.github.kirbylink.mpv.examples.QuickStart \
    -Dexec.args="/path/to/video.mp4" \
    -Dmpv.libmpv.path=/path/to/libmpv.so
```

Notes:

- The media file path is the argument **without** `--sw`. `--sw` is optional
  and simply switches the render API.
- A missing media file argument prints a usage line and exits with code 2.
- `exec:java` resolves the sibling modules from your local Maven repository
  (`~/.m2`), not from the sources -- hence the `mvn install` step.
- **Media paths with spaces do not work with `exec:java`** -- `-Dexec.args`
  is split on whitespace, so a path like `/videos/Split Desires/split.mkv`
  is interpreted as *two* arguments. Use the plain `java` variant below
  (the shell keeps the quoted path intact), or play a file whose path has
  no spaces.

### On Windows (PowerShell)

Same commands, but PowerShell has different quoting and line-continuation
rules:

- Line continuation is a backtick `` ` ``, not a backslash.
- Every `-D` argument needs its own quotes (PowerShell parses unquoted
  `=`/`:` in values unpredictably).
- Keep the media path in quotes too.

```powershell
mvn -q install -Dmaven.test.skip=true

mvn -q exec:java -pl examples `
    "-Dexec.mainClass=io.github.kirbylink.mpv.examples.QuickStart" `
    "-Dexec.args=Z:\videos\Der_Ja-Sager_2018\episode.avi" `
    "-Dmpv.libmpv.path=C:\Users\you\libmpv-2.dll"
```

For the plain `java` variant, remember that the classpath separator on
Windows is `;` (not `:`):

```powershell
java -cp "examples\target\classes;$(Get-Content examples\cp.txt -Raw)" `
     io.github.kirbylink.mpv.examples.QuickStart "Z:\videos\episode.avi"
```

## Running with plain `java`

The `...` below stands for the classpath with all jlibmpv jars and their
dependencies. You can build it with Maven:

```bash
mvn -q dependency:build-classpath -pl examples -Dmdep.outputFile=cp.txt
```

(The file is written into the `examples/` directory, because the property is
resolved relative to the module's basedir.) Then, from the repository root:

```bash
# on a machine with libmpv installed (e.g. `apt install libmpv1`)
java -cp "examples/target/classes:$(cat examples/cp.txt)" \
     io.github.kirbylink.mpv.examples.QuickStart "/path/to/video.mp4"

# software rendering (no GPU required)
java -cp "examples/target/classes:$(cat examples/cp.txt)" \
     io.github.kirbylink.mpv.examples.QuickStart --sw "/path/to/video.mp4"

# or point at an explicit library location
java -Dmpv.libmpv.path=/path/to/libmpv.so \
     -cp "examples/target/classes:$(cat examples/cp.txt)" \
     io.github.kirbylink.mpv.examples.QuickStart "/path/to/video.mp4"
```

**Always put the media path in quotes** if it contains spaces or shell
special characters like `(` -- otherwise the shell aborts with
`Syntaxfehler beim unerwarteten Wort »(«` (or its English equivalent) before
Java even starts. Example for a real-world path:

```bash
java -Dmpv.libmpv.path=/path/to/libmpv.so \
     -cp "examples/target/classes:$(cat examples/cp.txt)" \
     io.github.kirbylink.mpv.examples.QuickStart "/home/me/Videos/Split Desires (2019)/split_desires.mkv"
```

## Troubleshooting

| Symptom | Cause / fix |
|---|---|
| Shell error `Syntaxfehler beim unerwarteten Wort »(«` (or "unexpected token") | The media path has spaces or parentheses and is not quoted. Wrap the path in `"double quotes"`. |
| `UnsatisfiedLinkError` / "no libmpv in loader" | libmpv not found. Install it or pass `-Dmpv.libmpv.path`. |
| `NoClassDefFoundError: com/sun/jna/...` | Sibling modules not in the local repository, or a stale parent POM. Re-run `mvn -q install -Dmaven.test.skip=true`. |
| GL path fails in CI / headless / under Xvfb | Xvfb provides no usable GL context. Use `--sw` there; on a real display with a GPU the GL path works. |
| "At least OpenGL 2.1 or OpenGL ES 2.0 required" (mpv error -18) | Your environment exposes only GL 1.1 (typical for RDP / VMs without 3D acceleration). Use `--sw`. |
| `GLException: Unable to determine GraphicsConfiguration` (Windows) | JOGL 2.x reflects into encapsulated `sun.awt.*` internals on JDK 9+. Restart with `--add-opens java.desktop/sun.awt=ALL-UNNAMED`. |
| The window closes and the JVM keeps running | Expected until you close the window; closing it calls `player.close()` and exits. |