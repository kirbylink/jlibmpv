#!/bin/sh
# Shared deploy logic for the release, hotfix and dependency-update pipelines.
#
# Deploys the current checkout to Maven Central (Sonatype Central Portal),
# signing all artifacts with GPG first. Maven Central is the only publish
# target; there is no fallback repository.
#
# The checkout MUST be the release tag (a non-SNAPSHOT version); the calling
# pipeline step is responsible for fetching and checking it out.
#
# Required environment (set by the calling step via from_secret):
#   GPG_PRIVATE_KEY        ASCII-armored private signing key
#   GPG_PASSPHRASE         passphrase of the signing key (single line)
#   CENTRAL_TOKEN_USER     Sonatype Central Portal token user
#   CENTRAL_TOKEN_PASSWORD Sonatype Central Portal token password
#
# All four secrets are required. The release pipeline validates them up front
# (validate-release-secrets.sh); this script re-checks them so the hotfix and
# dependency-update pipelines - which have no separate validation step - fail
# loudly instead of silently publishing nothing.
set -e

SETTINGS_SRC=/usr/share/maven/ref/settings-docker.xml
SETTINGS_OUT=/tmp/settings-deploy.xml

# Escape a value for use in a sed replacement (delimiter `|`). Values must not
# contain newlines (tokens/passphrases never do).
esc() { printf '%s' "$1" | sed -e 's/[&\\|]/\\&/g'; }

# Maven Central is the only publish target: abort loudly if any secret is
# missing rather than falling back to a repository that no longer exists.
if [ -z "$GPG_PRIVATE_KEY" ] || [ -z "$GPG_PASSPHRASE" ] \
  || [ -z "$CENTRAL_TOKEN_USER" ] || [ -z "$CENTRAL_TOKEN_PASSWORD" ]; then
  echo "ERROR: Maven Central publishing requires all release secrets:" >&2
  echo "       gpg_private_key, gpg_passphrase, central_token_user and" >&2
  echo "       central_token_password. Aborting - nothing was published." >&2
  exit 1
fi
echo "All release secrets present: signing with GPG and publishing to Maven Central."

cp "$SETTINGS_SRC" "$SETTINGS_OUT"

# Tests already ran in the preceding pipeline steps; keep javadoc/source jars
# (Maven Central requires them).
DEPLOY_FLAGS="-B -V -s $SETTINGS_OUT -DskipTests=true -DskipITs=true -Dskip.surefire.tests=true"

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
