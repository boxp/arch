#!/usr/bin/env bash
# BOXP-1073: keep the headers Cloudflare Pages added by itself when a site moves to Workers Static Assets.
#
#   workers-headers.sh DIST/_headers
#
# Pages adds X-Content-Type-Options: nosniff and Referrer-Policy: strict-origin-when-cross-origin to every
# response; Workers Static Assets does not. Adds each one the file does not set yet to the "/*" block.
# Workers applies only one of two "/*" blocks, so the headers join the existing block instead of a new one.
# Creates the file (or the block) when missing. Running it again changes nothing. Prints the result.
set -euo pipefail

headers=${1:?usage: workers-headers.sh DIST/_headers}
add=()
grep -qi '^[[:space:]]*X-Content-Type-Options:' "$headers" 2>/dev/null || add+=('  X-Content-Type-Options: nosniff')
grep -qi '^[[:space:]]*Referrer-Policy:' "$headers" 2>/dev/null || add+=('  Referrer-Policy: strict-origin-when-cross-origin')

if ((${#add[@]})); then
  if grep -qx '/\*' "$headers" 2>/dev/null; then
    extra=$(printf '%s\n' "${add[@]}")
    awk -v extra="$extra" '{ print } $0 == "/*" && !done { print extra; done = 1 }' "$headers" >"$headers.new"
    mv "$headers.new" "$headers"
  else
    printf '%s\n' '/*' "${add[@]}" >>"$headers"
  fi
fi
cat "$headers"
