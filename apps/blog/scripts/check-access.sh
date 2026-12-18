#!/usr/bin/env bash
# BOXP-1297: 各パスが Cloudflare Access の内側（HTTP 302 -> https://boxp.cloudflareaccess.com/...）にあることを確かめる。
#   scripts/check-access.sh BASE_URL PATH...
# 1 つでも外（200 など）なら exit 1。応答の中身は出さない。
set -euo pipefail

base=${1:?usage: check-access.sh BASE_URL PATH...}
shift
if [ "$#" -eq 0 ]; then
  echo "no path given" >&2
  exit 2
fi
failed=0
for path in "$@"; do
  url="${base%/}${path}"
  out=$(curl -sS -m 20 -o /dev/null -w '%{http_code} %{redirect_url}' "$url" || true)
  code=${out%% *}
  redirect=${out#* }
  redirect_base=${redirect%%\?*}
  echo "Access check ${url}: HTTP ${code} -> ${redirect_base:-none}"
  if [ "$code" != 302 ]; then
    failed=1
    continue
  fi
  case "$redirect_base" in
    https://boxp.cloudflareaccess.com/*) ;;
    *) failed=1 ;;
  esac
done
if [ "$failed" != 0 ]; then
  echo "FAIL: not every path is behind Cloudflare Access" >&2
  exit 1
fi
