#!/usr/bin/env bash
# BOXP-1379: 作業中のリポジトリの aqua の設定にある版で、呼ばれた名前の道具を実行する。
set -euo pipefail
# aqua の案内は出さず、失敗だけを出す。
export AQUA_LOG_LEVEL="${AQUA_LOG_LEVEL:-error}"
tool="${0##*/}"
# aqua は設定に無い道具を PATH から探してこの shim を返す。そのまま実行すると自分を呼び続ける。
path="$(aqua which "$tool")" || path=""
if [[ -z "$path" || "$(readlink -f "$path")" == "$(readlink -f "$0")" ]]; then
  echo "$tool: このリポジトリの aqua の設定に無い" >&2
  exit 127
fi
exec aqua exec -- "$tool" "$@"
