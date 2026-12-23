#!/bin/sh
# Shared GitHub mirror sync for every pipeline that publishes to the mirror:
# the standalone "Sync GitHub Mirror" pipeline plus the inline sync steps of
# the release, hotfix and dependency-update pipelines.
#
# Contract: origin (= Gitea) is configured (Drone checkout, or the manual
# `git init` + fetch of the standalone pipeline). This script refreshes
# branches and tags itself; callers only invoke it.
#
# Plain, non-force pushes only: a diverged GitHub fails loudly (safety net).
# The plumbing tags (release-start/release-finish/hotfix-start/hotfix-finish)
# are CI control refs that Gitea re-arms on every release. Git refuses to
# update an existing remote tag without --force, so a stale copy on GitHub
# would wedge every later mirror sync; the GitHub copies are therefore
# deleted first and recreated 1:1 by the plain --tags push below.
set -e

git fetch --tags

if ! git remote get-url github >/dev/null 2>&1; then
  git remote add github "git@github.com:kirbylink/${DRONE_REPO_NAME}.git"
fi

for tag in release-start release-finish hotfix-start hotfix-finish; do
  if git ls-remote --exit-code --tags github "refs/tags/$tag" >/dev/null 2>&1; then
    git push github ":refs/tags/$tag"
  fi
done

git push github origin/main:refs/heads/main origin/develop:refs/heads/develop
git push github --tags