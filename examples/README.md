# jlibmpv examples

Runnable quick-start examples for jlibmpv. This is the place to look at if you
want to try the library without writing any code.

Currently included:

- **`QuickStart`** — loads a media file and plays it in a small Swing window.
  Closes the window to stop the player.

## Requirements

- JDK 17+ and Maven
- A loadable `libmpv` at runtime (reference version: mpv `v0.41.0`), either
  installed on the system (e.g. `apt install libmpv1`) or provided via an
  explicit path (see below)
- For the OpenGL render path (the default): a GPU with OpenGL ≥ 2.1 (or
  OpenGL ES 2.0). The software render mode (`--sw`) needs no GPU at all.

## How to find your libmpv

The library resolves `libmpv` at startup through a chain of locators:

1. **System property** `-Dmpv.libmpv.path=/absolute/path/to/libmpv` (highest priority)
2. **OS default lookup** — `libmpv.so` / `mpv.dll` / `libmpv.dylib` on the
   usual search paths (`LD_LIBRARY_PATH` / `PATH` / standard directories)

On Linux, `apt install libmpv1` (or your distro's equivalent) is the easiest
option. If your system library is missing or too old, download the native
libmpv build for your platform (mpv `v0.41.0`) and pass its path with
`-Dmpv.libmpv.path`.

## Running with Maven (recommended)

Run from the **repository root**. The examples module depends on the other
modules, so install them once first (and again after you changed jlibmpv
code):

```bash
mvn -q install -DskipTests
```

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
  (`~/.m2`), not from the sources — hence the `mvn install` step.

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
     io.github.kirbylink.mpv.examples.QuickStart /path/to/video.mp4

# software rendering (no GPU required)
java -cp "examples/target/classes:$(cat examples/cp.txt)" \
     io.github.kirbylink.mpv.examples.QuickStart --sw /path/to/video.mp4

# or point at an explicit library location
java -Dmpv.libmpv.path=/path/to/libmpv.so \
     -cp "examples/target/classes:$(cat examples/cp.txt)" \
     io.github.kirbylink.mpv.examples.QuickStart /path/to/video.mp4
```

## Troubleshooting

| Symptom | Cause / fix |
|---|---|
| `UnsatisfiedLinkError` / "no libmpv in loader" | libmpv not found. Install it or pass `-Dmpv.libmpv.path`. |
| `NoClassDefFoundError: com/sun/jna/...` | Sibling modules not in the local repository, or a stale parent POM. Re-run `mvn -q install -DskipTests`. |
| GL path fails in CI / headless / under Xvfb | Xvfb provides no usable GL context. Use `--sw` there; on a real display with a GPU the GL path works. |
| "At least OpenGL 2.1 or OpenGL ES 2.0 required" (mpv error -18) | Your environment exposes only GL 1.1 (typical for RDP / VMs without 3D acceleration). Use `--sw`. |
| The window closes and the JVM keeps running | Expected until you close the window; closing it calls `player.close()` and exits. |