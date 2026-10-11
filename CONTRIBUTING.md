# Contributing to jlibmpv

Thanks for considering a contribution to **jlibmpv**.

## Ground rules

- Follow the existing code style: **Google Java Style** (2-space indent, 120-char lines),
  enforced by Checkstyle (`google_checks.xml`). All public classes and methods carry
  JavaDoc.
- Keep the **core module GUI-free**. `jlibmpv-core` must not depend on Swing, JOGL or any
  other toolkit; put toolkit-specific code in the corresponding module (`swing`, later
  `javafx`).
- **Never bundle native `libmpv` binaries into a jar.** The library stays MIT and depends
  on the `libmpv` (dual-licensed LGPL-2.1-or-later / GPL-3.0-or-later) being supplied at
  runtime. See `README.md`.
- Add or update unit tests for any new behaviour. Use JUnit 5, Mockito for mocking and
  AssertJ for assertions. Keep tests platform-independent (mock `Path` rather than relying
  on OS-specific separators).

## Branches & commits

- Development happens on `develop`; `main` holds releasable state. Open a pull request
  against the appropriate branch.
- Use [Conventional Commits](https://www.conventionalcommits.org/). Reserve `feat` and
  `fix` for changes a real end-user will see in the changelog; use neutral types
  (`refactor`, `chore`, `test`, `build`, `ci`, `docs`) for internal work.

## Verifying your change

```sh
mvn verify
```

For GUI integration tests on a headless machine:

```sh
xvfb-run -a -s "-screen 0 1920x1080x24" mvn verify
```

## CI

The repository is developed on Gitea and mirrored to GitHub. Drone runs on Gitea
(`.drone.yml`); GitHub runs the workflows in `.github/workflows/`. The `.drone.yml` file is
intentionally present on both hosts — it is inert on GitHub.