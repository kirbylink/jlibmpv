#!/bin/sh
#
# update-versioned-docs.sh
# -------------------------
# Keeps version references in hand-written documentation in sync with the
# current project version. Invoked by the release pipelines right after the
# "Update VERSION.md" step (issue #53).
#
# The canonical version is read from VERSION.md (refreshed from the pom by the
# pipeline immediately before this runs). As a fallback - for local runs or when
# VERSION.md is missing - it is read from the pom via `mvn help:evaluate`.
#
# Which documents to update, and exactly where, is described in
# .drone/versioned-docs.conf. Every update is an anchored regular expression
# (optionally restricted to a /rangeStart/,/rangeEnd/ block) and declares how
# many times it is expected to match. The script aborts on any drift - an
# anchor not found the expected number of times - so a documentation change
# that breaks an anchor is caught loudly in CI instead of silently leaving a
# stale version behind.
#
# NOTE - the "previous" version is never needed: each FIND pattern matches the
# version *slot* (e.g. any X.Y.Z inside the jlibmpv-core <dependency> block)
# and the rewrite overwrites whatever sits there with the canonical version.
# So 0.1.0 -> 0.2.0, 0.1.1 -> 0.2.0, 1.2.3 -> 0.2.0 ... all work identically;
# the script neither reads nor cares about the old value.
#
# Design notes / alternatives considered (issue #53):
#   * In-place, anchor-based updates keep the documents hand-written and the
#     committed README shows the concrete version (no {{PLACEHOLDER}} leakage
#     into the rendered file).
#   * This generalises what FasterXML/jackson-core does in its "Update README
#     version" GitHub Action (a range-anchored sed on one snippet), but makes
#     it config-driven, multi-document and occurrence-count verified - so
#     BUILD.md, the OTR docs site (DE/EN) or GitHub Pages sources can be added
#     as config entries without touching this script.
#   * A template-rendering approach (the java-warp4j pattern: .drone/*_TEMPLATE.md
#     + a render step) was rejected for now: it moves the source of truth into
#     the templates and turns README.md into a generated artifact. It stays on
#     the table for the larger OTR documentation site if that ever wins out.
#   * Deliberately dependency-free AND strict POSIX sh (only sh/sed/grep/tr, no
#     jq, no bash-only syntax): the release image (kirbylink/maven:3-jdk-17) is
#     not guaranteed to ship jq, its /bin/sh is dash (not bash), and the other
#     .drone/*.sh helpers are POSIX sh too. The config is therefore a plain
#     sourced sh fragment that calls update_reference() once per version ref.
#
set -e

CONFIG="${1:-.drone/versioned-docs.conf}"

# --- 1. Canonical version ----------------------------------------------------
if [ -s VERSION.md ]; then
  VERSION="$(tr -d '[:space:]' < VERSION.md)"
else
  VERSION="$(mvn help:evaluate -Dexpression=project.version -q -DforceStdout 2>/dev/null || true)"
fi
if [ -z "${VERSION}" ]; then
  echo "ERROR: could not determine project version (VERSION.md empty, pom fallback failed)" >&2
  exit 1
fi

# User-facing documentation tracks *released* versions, never snapshots. If the
# canonical version is a SNAPSHOT (e.g. a pre-finalize hotfix/dependency run),
# skip the update instead of leaking "X.Y.Z-SNAPSHOT" into the docs.
case "${VERSION}" in
*-SNAPSHOT)
  echo "update-versioned-docs: canonical version is ${VERSION} (a SNAPSHOT);"
  echo "  skipping documentation update - docs track released versions only."
  exit 0
  ;;
esac

echo "update-versioned-docs: target version = ${VERSION}"

if [ ! -f "${CONFIG}" ]; then
  echo "ERROR: config not found: ${CONFIG}" >&2
  exit 1
fi

# --- 2. Apply the configured updates -----------------------------------------
# Escape a value for use in a sed replacement (delimiter `|`): backslash,
# ampersand and pipe. (Same helper as .drone/deploy-maven.sh.)
esc() { printf '%s' "$1" | sed -e 's/[&\\|]/\\&/g'; }

UPDATE_COUNT=0

# update_reference FILE NAME RANGE_START RANGE_END FIND REPLACE [EXPECTED]
# Applies one version reference to its document. RANGE_START/RANGE_END may be
# empty (whole file); EXPECTED defaults to 1 and acts as the drift guard.
update_reference() {
  FILE="$1"
  NAME="$2"
  RANGE_START="$3"
  RANGE_END="$4"
  FIND="$5"
  REPLACE="$6"
  EXPECTED="${7:-1}"
  UPDATE_COUNT=$((UPDATE_COUNT + 1))

  if [ ! -f "$FILE" ]; then
    echo "ERROR: configured document not found: $FILE (update: $NAME)" >&2
    exit 1
  fi

  # Inject the canonical version into the replacement template.
  REPLACE="$(printf '%s' "$REPLACE" | sed -e "s|__VERSION__|$(esc "$VERSION")|g")"

  # Build the view the drift guard counts against, and the sed program:
  # a /start/,/end/ range restricts the rewrite to a block; without a range the
  # whole file is used. '/' inside the range bounds is escaped for the sed addr.
  if [ -n "$RANGE_START" ] && [ -n "$RANGE_END" ]; then
    RANGE_START_ESC="$(printf '%s' "$RANGE_START" | sed -e 's|/|\\/|g')"
    RANGE_END_ESC="$(printf '%s' "$RANGE_END" | sed -e 's|/|\\/|g')"
    VIEW="$(sed -n "/${RANGE_START_ESC}/,/${RANGE_END_ESC}/p" "$FILE")"
    SED_PROG="/${RANGE_START_ESC}/,/${RANGE_END_ESC}/ s|${FIND}|$(esc "$REPLACE")|g"
  else
    VIEW="$(cat "$FILE")"
    SED_PROG="s|${FIND}|$(esc "$REPLACE")|g"
  fi

  # Drift guard (before): the anchor must currently match exactly EXPECTED
  # times within the view.
  BEFORE="$(printf '%s\n' "$VIEW" | grep -cE "$FIND" || true)"
  if [ "$BEFORE" != "$EXPECTED" ]; then
    echo "ERROR: anchor drift in $FILE [$NAME]: expected $EXPECTED match(es) of /$FIND/, found $BEFORE" >&2
    exit 1
  fi

  # Apply the rewrite.
  sed -E -i "$SED_PROG" "$FILE"

  # Drift guard (after): the anchor must still match EXPECTED times - the
  # rewrite must not have removed or duplicated the reference.
  if [ -n "$RANGE_START" ] && [ -n "$RANGE_END" ]; then
    VIEW_AFTER="$(sed -n "/${RANGE_START_ESC}/,/${RANGE_END_ESC}/p" "$FILE")"
  else
    VIEW_AFTER="$(cat "$FILE")"
  fi
  AFTER="$(printf '%s\n' "$VIEW_AFTER" | grep -cE "$FIND" || true)"
  if [ "$AFTER" != "$EXPECTED" ]; then
    echo "ERROR: rewrite changed anchor match count in $FILE [$NAME]: expected $EXPECTED, now $AFTER" >&2
    exit 1
  fi

  # Final check: the new version is present in the document.
  if ! grep -qF "$VERSION" "$FILE"; then
    echo "ERROR: version $VERSION not found in $FILE after update" >&2
    exit 1
  fi

  echo "  $FILE [$NAME]: $EXPECTED reference(s) -> $VERSION"
}

# The config calls update_reference() once per version reference.
# shellcheck shell=sh source=/dev/null
. "$CONFIG"

if [ "$UPDATE_COUNT" -eq 0 ]; then
  echo "update-versioned-docs: no updates configured, nothing to do"
  exit 0
fi

echo "update-versioned-docs: done"