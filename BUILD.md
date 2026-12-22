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

## Bundling `libmpv` on the classpath

Optionally, ship your own `libmpv` as a classpath resource and let the
`ClasspathNativeLocator` (the chain's middle step) extract and load it. This is
the way to make a self-contained distribution that needs no system package and
no network access.

Place the shared library in `src/main/resources` under the per-platform path
`natives/<os>/<arch>/` — Maven copies everything under `src/main/resources` to
the classpath root, so the resource ends up exactly where the locator looks:

```
src/main/resources/natives/linux/amd64/libmpv.so
src/main/resources/natives/windows/amd64/libmpv-2.dll
src/main/resources/natives/macos/arm64/libmpv.dylib
```

Each platform accepts two directory spellings for the same architecture
(`amd64` / `x86_64` on Linux and Windows, `arm64` / `aarch64` on Linux, plus
`macosx/...` alongside `macos/...` on macOS); the file name must be the platform
shared-library name (`libmpv.so` / `libmpv-2.dll` / `libmpv.dylib`). At runtime
the locator extracts
the resource to a private per-user file under `~/.jlibmpv/natives/` (shared
libraries cannot be `dlopen`ed straight from a jar) and hands that path to JNA.
Only the entry matching the running OS/arch is used; the rest are inert.

On macOS you may instead drop a **universal** dylib (one file carrying both
`arm64` and `x86_64`) at `natives/macos/libmpv.dylib` — no architecture
subdirectory. The `.dylib` is the only native format among the supported targets
that can hold several architectures in one file, so this avoids duplicating the
same file per architecture; the locator only reaches that location when no
per-arch resource is present. Linux (`.so`) and Windows (`.dll`) have no such
single-file multi-arch format and must keep the per-arch directories.

If you bundle the library this way, you become responsible for its license. The native
`libmpv` is dual-licensed LGPL-2.1-or-later / GPL-3.0-or-later, which one applies depends
on how the build was made (a `-Dgpl=false` build is LGPL and may ship into any
application, a GPL build carries copyleft), so make sure the build you ship is one you are
allowed to redistribute. jlibmpv itself never bundles a `libmpv` (see the note above).

## Publishing

Releases are automated in Drone CI (`.drone.yml`): the release / hotfix /
dependency-update pipelines run `mvn deploy` via `.drone/deploy-maven.sh` and publish to:

- **GitHub Packages** (`https://maven.pkg.github.com/kirbylink/jlibmpv`) — the always-configured
  deploy target, authenticated with the `github_token` PAT. This Drone secret is new and must
  be created before the pipelines can deploy (it is not provisioned yet).
- **Maven Central** (Sonatype Central Portal) — only when all four release secrets exist
  (`gpg_private_key`, `gpg_passphrase`, `central_token_user`, `central_token_password`). The
  deploy then runs `mvn deploy -Prelease`, which GPG-signs every artifact and publishes to
  Central. Without them the deploy falls back to GitHub Packages only (unsigned) and logs a
  warning.

The `release` profile in `pom.xml` gates both the signing and the Central publish; ordinary
local builds are unaffected:

```sh
mvn verify     # no signing, no publishing
```

The `examples` module is never published (it is a fat-jar showcase): `maven.deploy.skip=true`
in `examples/pom.xml` skips the GitHub Packages deploy, and `excludeArtifacts` in the
`release` profile skips the Central publish.