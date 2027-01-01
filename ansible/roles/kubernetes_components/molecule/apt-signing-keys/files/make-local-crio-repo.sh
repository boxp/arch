#!/usr/bin/env bash
# Builds a signed flat repository whose key has already expired on the node but
# was extended by the publisher (same key ID), the state expected after
# 2027-04-22 for the real CRI-O key.
set -euo pipefail

repo="$1"
expired_key="$2"

export GNUPGHOME
GNUPGHOME="$(mktemp -d)"
trap 'gpgconf --kill all || true; rm -rf "$GNUPGHOME"' EXIT

mkdir -p "$repo"
gpg --batch --quiet --faked-system-time 20250101T000000 --passphrase '' \
  --quick-generate-key 'crio-test <crio-test@example.invalid>' rsa3072 sign 1y
fpr="$(gpg --batch --with-colons --list-keys | awk -F: '/^fpr/ {print $10; exit}')"
gpg --batch --armor --export "$fpr" >"$expired_key"

gpg --batch --quiet --passphrase '' --quick-set-expire "$fpr" 5y
gpg --batch --armor --export "$fpr" >"$repo/Release.key"

: >"$repo/Packages"
{
  echo "Origin: crio-test"
  echo "Date: $(date -Ru)"
  echo "SHA256:"
  echo " $(sha256sum "$repo/Packages" | cut -d' ' -f1) 0 Packages"
} >"$repo/Release"
gpg --batch --quiet --passphrase '' --local-user "$fpr" --clearsign \
  --output "$repo/InRelease" "$repo/Release"
chmod -R a+rX "$repo"
