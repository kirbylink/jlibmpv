---
name: Pull Request
about: Create a pull request to propose changes to the project
title: ''
labels: ''
assignees: ''

---

## Description

Please include a summary of the change and which issue is fixed. Please also include relevant motivation and context. List any dependencies that are required for this change.

Fixes # (issue)

## Type of change

Please delete options that are not relevant.

- [ ] Bug fix (non-breaking change which fixes an issue)
- [ ] New feature (non-breaking change which adds functionality)
- [ ] Breaking change (fix or feature that would cause existing functionality to not work as expected)
- [ ] This change requires a documentation update

## Modules affected

Please delete modules that are not touched.

- [ ] `core`
- [ ] `edl`
- [ ] `swing`
- [ ] `examples`
- [ ] build / CI / docs (no module code)

## How Has This Been Tested?

<!--
**Unit Tests:**
- Add a unit test for the `doSomething` method to ensure invalid inputs are handled correctly.

**Integration Tests:**
- Run the Swing *IT tests under a virtual framebuffer:
  xvfb-run -a -s "-screen 0 1920x1080x24" mvn verify

**Manual Tests:**
- Run the quick start example:
  java ... io.github.kirbylink.mpv.examples.QuickStart /path/to/video.mp4
-->

## Checklist:

- [ ] My code follows the style guidelines of this project
- [ ] I have performed a self-review of my own code
- [ ] I have made corresponding changes to the documentation
- [ ] My changes generate no new warnings
- [ ] I have added tests that prove my fix is effective or that my feature works
- [ ] New and existing unit tests pass locally with my changes
- [ ] Any dependent changes have been merged and published in downstream modules