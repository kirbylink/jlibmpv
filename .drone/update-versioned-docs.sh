#!/bin/bash
#
# update-versioned-docs.sh
# -------------------------
# Keeps version references in hand-written documentation in sync with the
# current project version. Invoked by the release pipelines right after the
# "Update VERSION.md" step (issue #53).
#
# The canonical version is read from VERSION.md (refreshed from the pom by the
# pipeline immediately before this runs). As a fallback — for local runs or when
# VERSION.md is missing — it is read from the pom via `mvn help:evaluate`.
#
# Which documents to update, and exactly where, is described in
# .drone/versioned-docs.conf. Every update is an anchored regular expression
# (optionally restricted to a /rangeStart/,/rangeEnd/ block) and declares how
# many times it is expected to match. The script aborts on any drift — an
# anchor not found the expected number of times — so a documentation change
# that breaks an anchor is caught loudly in CI instead of silently leaving a
# stale version behind.
#
# Design notes / alternatives considered (issue #53):
#   * In-place, anchor-based updates keep the documents hand-written and the
#     committed README shows the concrete version (no {{PLACEHOLDER}} leakage
#     into the rendered file).
#   * This generalises what FasterXML/jackson-core does in its "Update README
#     version" GitHub Action (a range-anchored sed on one snippet), but makes
#     it config-driven, multi-document and occurrence-count verified — so
#     BUILD.md, the OTR docs site (DE/EN) or GitHub Pages sources can be added
#     as config entries without touching this script.
#   * A template-rendering approach (the java-warp4j pattern: .drone/*_TEMPLATE.md
#     + a render step) was rejected for now: it moves the source of truth into
#     the templates and turns README.md into a generated artifact. It stays on
#     the table for the larger OTR documentation site if that ever wins out.
#   * Deliberately dependency-free (bash/sed/grep/tr only, no jq): the release
#     image (kirbylink/maven:3-jdk-17) is not guaranteed to ship jq, and the
#     other .drone/*.sh helpers avoid it too. The config is therefore a plain
#     sourced bash fragment rather than JSON.
#
set -euo pipefail

CONFIG="${1:-.drone/versioned-docs.conf}"

# --- 1. Canonical version ----------------------------------------------------
if [ -s VERSION.md ]; then
  VERSION="$(tr -d '[:space:]' < VERSION.md)"
else
  VERSION="$(mvn help:evaluate -Dexpression=project.version -q -DforceStdout 2>/dev/null || true)"
fi
if [ -z "${VERSION:-}" ]; then
  echo "ERROR: could not determine project version (VERSION.md empty, pom fallback failed)" >&2
  exit 1
fi

# User-facing documentation tracks *released* versions, never snapshots. If the
# canonical version is a SNAPSHOT (e.g. a pre-finalize hotfix/dependency run),
# skip the update instead of leaking "X.Y.Z-SNAPSHOT" into the docs.
case "${VERSION}" in
*-SNAPSHOT)
  echo "update-versioned-docs: canonical version is ${VERSION} (a SNAPSHOT);"
  echo "  skipping documentation update — docs track released versions only."
  exit 0
  ;;
esac

echo "update-versioned-docs: target version = ${VERSION}"

if [ ! -f "${CONFIG}" ]; then
  echo "ERROR: config not found: ${CONFIG}" >&2
  exit 1
fi

# --- 2. Load the update definitions -----------------------------------------
# The config calls add_update() once per version reference. Each record is
# stored as a single string with fields joined by the unit-separator character
# (\x1f), which cannot occur in the anchors/replacements below.
US=$'\x1f'
UPDATES=()
add_update() {
  # add_update FILE NAME RANGE_START RANGE_END FIND REPLACE [EXPECTED]
  UPDATES+=("$1${US}$2${US}$3${US}$4${US}$5${US}$6${US}${7:-1}")
}
# shellcheck source=/dev/null
. "${CONFIG}"

if [ "${#UPDATES[@]}" -eq 0 ]; then
  echo "update-versioned-docs: no updates configured, nothing to do"
  exit 0
fi

# --- 3. Apply each update with a drift guard ---------------------------------
for rec in "${UPDATES[@]}"; do
  IFS="$US" read -r FILE NAME RANGE_START RANGE_END FIND REPLACE EXPECTED <<<"$rec"

  if [ ! -f "${FILE}" ]; then
    echo "ERROR: configured document not found: ${FILE} (update: ${NAME})" >&2
    exit 1
  fi

  # Inject the version into the replacement template.
  REPLACE="${REPLACE//__VERSION__/${VERSION}}"

  # Escape the replacement for sed's '|' delimiter: backslash, ampersand, pipe.
  REPLACE_ESC="$(printf '%s' "${REPLACE}" | sed 's/[\\&|]/\\&/g')"

  # Build the view the drift guard counts against, and the sed program:
  # a /start/,/end/ range (jackson-core style) restricts the rewrite to a
  # block; without a range the whole file is used. '/' inside the range bounds
  # is escaped for the sed address.
  if [ -n "${RANGE_START}" ] && [ -n "${RANGE_END}" ]; then
    RANGE_START_ESC="$(printf '%s' "${RANGE_START}" | sed 's|/|\\/|g')"
    RANGE_END_ESC="$(printf '%s' "${RANGE_END}" | sed 's|/|\\/|g')"
    VIEW="$(sed -n "/${RANGE_START_ESC}/,/${RANGE_END_ESC}/p" "${FILE}")"
    SED_PROG="/${RANGE_START_ESC}/,/${RANGE_END_ESC}/ s|${FIND}|${REPLACE_ESC}|g"
  else
    VIEW="$(cat "${FILE}")"
    SED_PROG="s|${FIND}|${REPLACE_ESC}|g"
  fi

  # Drift guard (before): the anchor must currently match exactly EXPECTED
  # times within the view.
  BEFORE="$(printf '%s\n' "${VIEW}" | grep -cE "${FIND}" || true)"
  if [ "${BEFORE}" != "${EXPECTED}" ]; then
    echo "ERROR: anchor drift in ${FILE} [${NAME}]: expected ${EXPECTED} match(es) of /${FIND}/, found ${BEFORE}" >&2
    exit 1
  fi

  # Apply the rewrite.
  sed -E -i "${SED_PROG}" "${FILE}"

  # Drift guard (after): the anchor must still match EXPECTED times — the
  # rewrite must not have removed or duplicated the reference.
  if [ -n "${RANGE_START}" ] && [ -n "${RANGE_END}" ]; then
    VIEW_AFTER="$(sed -n "/${RANGE_START_ESC}/,/${RANGE_END_ESC}/p" "${FILE}")"
  else
    VIEW_AFTER="$(cat "${FILE}")"
  fi
  AFTER="$(printf '%s\n' "${VIEW_AFTER}" | grep -cE "${FIND}" || true)"
  if [ "${AFTER}" != "${EXPECTED}" ]; then
    echo "ERROR: rewrite changed anchor match count in ${FILE} [${NAME}]: expected ${EXPECTED}, now ${AFTER}" >&2
    exit 1
  fi

  echo "  ${FILE} [${NAME}]: ${EXPECTED} reference(s) -> ${VERSION}"
done

# --- 4. Final verification: the new version is present in every document ----
for rec in "${UPDATES[@]}"; do
  FILE="${rec%%"$US"*}"
  if ! grep -qF "${VERSION}" "${FILE}"; then
    echo "ERROR: version ${VERSION} not found in ${FILE} after update" >&2
    exit 1
  fi
done

echo "update-versioned-docs: done"