#!/bin/sh
# Shared deploy logic for the release, hotfix and dependency-update pipelines.
#
# Deploys the current checkout to GitHub Packages and - when ALL release
# secrets are present - signs the artifacts with GPG and publishes them to
# Maven Central (Sonatype Central Portal) as well.
#
# The checkout MUST be the release tag (a non-SNAPSHOT version); the calling
# pipeline step is responsible for fetching and checking it out.
#
# Required environment (set by the calling step via from_secret):
#   GITHUB_TOKEN           PAT with write:packages (GitHub Packages deploy)
#   GPG_PRIVATE_KEY        ASCII-armored private signing key
#   GPG_PASSPHRASE         passphrase of the signing key (single line)
#   CENTRAL_TOKEN_USER     Sonatype Central Portal token user
#   CENTRAL_TOKEN_PASSWORD Sonatype Central Portal token password
#
# GPG and Central are all-or-nothing: the central `publish` goal runs in the
# deploy phase BEFORE the distributionManagement deploy, so a failed Central
# publish would block the GitHub Packages deploy too. The `release` profile is
# therefore only activated when every secret is present; otherwise the deploy
# falls back to GitHub Packages only, unsigned, with a warning.
set -e

SETTINGS_SRC=/usr/share/maven/ref/settings-docker.xml
SETTINGS_OUT=/tmp/settings-deploy.xml

# Escape a value for use in a sed replacement (delimiter `|`). Values must not
# contain newlines (tokens/passphrases never do).
esc() { printf '%s' "$1" | sed -e 's/[&\\|]/\\&/g'; }

cp "$SETTINGS_SRC" "$SETTINGS_OUT"

# GitHub Packages server (always).
sed -i "s|</servers>|  <server>\n    <id>github</id>\n    <username>kirbylink</username>\n    <password>$(esc "$GITHUB_TOKEN")</password>\n  </server>\n</servers>|" "$SETTINGS_OUT"

# Tests already ran in the preceding pipeline steps; keep javadoc/source jars
# (Maven Central requires them).
DEPLOY_FLAGS="-B -V -s $SETTINGS_OUT -DskipTests=true -DskipITs=true -Dskip.surefire.tests=true"

if [ -n "$GPG_PRIVATE_KEY" ] && [ -n "$GPG_PASSPHRASE" ] \
  && [ -n "$CENTRAL_TOKEN_USER" ] && [ -n "$CENTRAL_TOKEN_PASSWORD" ]; then
  echo "All release secrets present: signing with GPG and publishing to Maven Central."

  # The build image has no gnupg (it is only installed in the builder stage of
  # the Dockerfile); install it for this deploy.
  apt-get update -qq
  apt-get install -y -qq --no-install-recommends gnupg

  # The passphrase must be a single line; strip trailing newlines that a paste
  # into the Drone secret textarea may have added.
  GPG_PASSPHRASE=$(printf '%s' "$GPG_PASSPHRASE")

  printf '%s\n' "$GPG_PRIVATE_KEY" | gpg --batch --import || true
  # Verify the import actually produced a usable secret key before Maven signs;
  # a truncated paste would otherwise fail obscurely during the signing phase.
  if ! gpg --batch --with-colons --list-secret-keys 2>/dev/null | grep -q '^sec'; then
    echo "ERROR: GPG private key import produced no secret key." >&2
    echo "       Check that the gpg_private_key secret holds the complete" >&2
    echo "       ASCII-armored key (BEGIN/END PGP PRIVATE KEY BLOCK)." >&2
    exit 1
  fi
  # maven-gpg-plugin 3.x picks this up and adds --batch --pinentry-mode
  # loopback --passphrase-fd 0 automatically (see root pom, `release` profile).
  export MAVEN_GPG_PASSPHRASE="$GPG_PASSPHRASE"

  # Maven Central server (Sonatype Central Portal token auth).
  sed -i "s|</servers>|  <server>\n    <id>central</id>\n    <username>$(esc "$CENTRAL_TOKEN_USER")</username>\n    <password>$(esc "$CENTRAL_TOKEN_PASSWORD")</password>\n  </server>\n</servers>|" "$SETTINGS_OUT"

  mvn deploy -Prelease $DEPLOY_FLAGS
else
  echo "WARNING: GPG/Central secrets are missing - deploying to GitHub Packages only (unsigned)."
  echo "         Create the secrets gpg_private_key, gpg_passphrase, central_token_user"
  echo "         and central_token_password to enable Maven Central publishing."

  mvn deploy $DEPLOY_FLAGS
fi
