# Changelog

All notable changes to this project are documented in this file, based on
[Keep a Changelog](https://keepachangelog.com/).

The format is based on [Semantic Versioning](https://semver.org/).

## [Unreleased]

### Added

- Initial project structure: Maven multi-module build (`core`, `edl`, `swing`, `examples`).
- `jlibmpv-core`: `MpvFrameAccurateFlags` (frame-accurate MPV option helpers).
- `jlibmpv-edl`: `EdlSegments` (MPV EDL parsing and preview/cut geometry) with unit tests.
- Build: Checkstyle (Google), JaCoCo (unit + integration), Surefire/Failsafe test split,
  source and Javadoc jar packaging.
- CI: Drone pipeline for Gitea, GitHub Actions workflow for GitHub, SonarQube analysis.
- Software rendering: `MpvConfig.RenderApi.SOFTWARE` plus `MpvSwImagePanel` (Java2D display
  without GPU/OpenGL), a paced software render loop in `MpvPlayer`, and a `--sw` mode in the
  QuickStart example.