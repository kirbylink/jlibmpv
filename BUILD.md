# Building jlibmpv

## Prerequisites

- JDK 17+ (the build targets Java 17 via `<maven.compiler.release>`)
- Maven 3.9+

## Build

```sh
mvn verify
```

`verify` runs, in order: compile, unit tests (`*Test`), integration tests (`*IT`),
JaCoCo coverage reports and Checkstyle.

### Headless / CI (GUI integration tests)

Some integration tests drive real Swing components and therefore need a display. On a
headless machine or in CI use a virtual framebuffer:

```sh
xvfb-run -a -s "-screen 0 1920x1080x24" mvn verify
```

Pass a screen size large enough for the dialog under test; the Xvfb default (640x480) is
too small and makes clicks fail with “component out of the boundaries of the screen”.

## Run the examples

The `examples` module will contain runnable quick-starts. They require a loadable `libmpv`
at runtime — point the JVM at it with `-Dmpv.libmpv.path=/path/to/libmpv` (or rely on the
default platform locations).

## Native library (libmpv)

The Java code does not bundle the native `libmpv` binary. Provide one at runtime:

- Linux: `apt install libmpv1` (or your distro's equivalent)
- macOS: `brew install mpv`
- any OS / no-GPU: see the `mpv-natives` companion project

The active location is resolved by the `MpvLibraryLocator` chain (system property
`-Dmpv.libmpv.path` first, then the default platform locations).

## Publishing

Release artifacts are published to GitHub Packages. The repository credentials live in
`~/.m2/settings.xml` under the server id `github` and the repository is declared in the
`github` Maven profile (activated with `-Pgithub`), deliberately keeping the `pom.xml`
free of any publish target:

```sh
mvn -Pgithub deploy
```