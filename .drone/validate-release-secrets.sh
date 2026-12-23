#!/bin/sh
# Pre-flight validation for the four release secrets.
#
# Runs as an early step of the release-finish pipeline, BEFORE
# gitflow:release-finish creates the v-tag, merges main and bumps develop.
# A missing or malformed secret must abort the build here - while there are
# still no release side effects to undo - not only at the final deploy step.
#
# Required environment (set by the calling step via from_secret):
#   GPG_PRIVATE_KEY        ASCII-armored private signing key
#   GPG_PASSPHRASE         passphrase of the signing key (single line)
#   CENTRAL_TOKEN_USER     Sonatype Central Portal token user
#   CENTRAL_TOKEN_PASSWORD Sonatype Central Portal token password
set -e

fail() {
  echo "ERROR: $1" >&2
  exit 1
}

# 1) All four secrets must be present and non-empty.
[ -n "$GPG_PRIVATE_KEY" ]        || fail "secret 'gpg_private_key' is empty or missing"
[ -n "$GPG_PASSPHRASE" ]         || fail "secret 'gpg_passphrase' is empty or missing"
[ -n "$CENTRAL_TOKEN_USER" ]     || fail "secret 'central_token_user' is empty or missing"
[ -n "$CENTRAL_TOKEN_PASSWORD" ] || fail "secret 'central_token_password' is empty or missing"

# 2) gnupg is not part of the build image (only in the builder stage of the
#    Dockerfile); install it for this check, same as the deploy step does.
if ! command -v gpg >/dev/null 2>&1; then
  apt-get update -qq
  apt-get install -y -qq --no-install-recommends gnupg
fi

# 3) Isolated keyring so validation never touches the developer's key or any
#    other key. Cleaned up on any exit path.
GNUPGHOME=$(mktemp -d)
export GNUPGHOME
chmod 700 "$GNUPGHOME"
trap 'rm -rf "$GNUPGHOME"' EXIT

# 4) The passphrase must be a single line; strip trailing newlines that a paste
#    into the Drone secret textarea may have added.
PASSPHRASE=$(printf '%s' "$GPG_PASSPHRASE")

# 5) Import the key and verify a secret key is actually present. A truncated or
#    corrupted paste yields no secret key even when gpg --import does not fail
#    loudly, so verify the result instead of trusting the import's exit code.
printf '%s\n' "$GPG_PRIVATE_KEY" | gpg --batch --import || true
if ! gpg --batch --with-colons --list-secret-keys 2>/dev/null | grep -q '^sec'; then
  fail "the GPG private key import produced no secret key - check that 'gpg_private_key' contains the complete ASCII-armored key (BEGIN/END PGP PRIVATE KEY BLOCK)"
fi
KEY_FPR=$(gpg --batch --with-colons --list-secret-keys 2>/dev/null | awk -F: '$1=="fpr"{print $10; exit}')

# 6) Validate the passphrase by creating a throwaway signature. A wrong or
#    whitespace-corrupted passphrase fails here instead of at the final deploy.
TMPFILE=$(mktemp)
printf 'jlibmpv release secret validation' > "$TMPFILE"
if ! gpg --batch --yes --pinentry-mode loopback --passphrase "$PASSPHRASE" \
     --sign --output /dev/null "$TMPFILE"; then
  rm -f "$TMPFILE"
  fail "the passphrase does not match the signing key - check 'gpg_passphrase' (a trailing newline or a typo would cause this)"
fi
rm -f "$TMPFILE"

echo "Release secrets validated OK: signing key $KEY_FPR present, passphrase accepted, Central token credentials set."