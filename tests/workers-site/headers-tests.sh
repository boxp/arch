#!/usr/bin/env bash
# BOXP-1073: tests for scripts/workers-headers.sh. Expected results come from the observed behaviour,
# not from the script: Pages adds X-Content-Type-Options: nosniff and
# Referrer-Policy: strict-origin-when-cross-origin to every response; Workers Static Assets does not, and
# when _headers has two "/*" blocks only one of them applies (wrangler dev 4.170.0 showed the COOP/COEP
# block dropped), so the two headers must join the existing "/*" block.
set -euo pipefail

root=$(cd "$(dirname "$0")/../.." && pwd)
subject="$root/scripts/workers-headers.sh"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
failures=0

check() {
  local name=$1 file=$2 want=$3
  if [ "$(cat "$file")" = "$want" ]; then echo "PASS $name"; else
    echo "FAIL $name"
    diff <(printf '%s\n' "$want") "$file" || true
    failures=$((failures + 1))
  fi
}

both=$'  X-Content-Type-Options: nosniff\n  Referrer-Policy: strict-origin-when-cross-origin'

# video-rotator: one "/*" block with COOP/COEP; the headers join it, the block stays single.
printf '%s\n' '/*' '  Cross-Origin-Opener-Policy: same-origin' '  Cross-Origin-Embedder-Policy: require-corp' >"$work/a"
"$subject" "$work/a" >/dev/null
check "joins the existing /* block" "$work/a" "/*
$both
  Cross-Origin-Opener-Policy: same-origin
  Cross-Origin-Embedder-Policy: require-corp"
check "one /* block only" <(grep -cx '/\*' "$work/a") 1

# Running twice changes nothing.
cp "$work/a" "$work/a1"
"$subject" "$work/a" >/dev/null
check "idempotent" "$work/a" "$(cat "$work/a1")"

# No _headers: a new "/*" block.
"$subject" "$work/none" >/dev/null
check "creates the block" "$work/none" "/*
$both"

# _headers without a "/*" block: other rules stay, a "/*" block is added.
printf '%s\n' '/assets/*' '  Cache-Control: public, max-age=31536000, immutable' >"$work/b"
"$subject" "$work/b" >/dev/null
check "adds /* next to other rules" "$work/b" "/assets/*
  Cache-Control: public, max-age=31536000, immutable
/*
$both"

# A header already set (any case) is not added twice.
printf '%s\n' '/*' '  referrer-policy: no-referrer' >"$work/c"
"$subject" "$work/c" >/dev/null
check "keeps an explicit value" "$work/c" "/*
  X-Content-Type-Options: nosniff
  referrer-policy: no-referrer"

echo "failures: $failures"
[ "$failures" = 0 ]
