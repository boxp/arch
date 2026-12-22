#!/usr/bin/env bash
# BOXP-1379: 作業中のリポジトリの aqua の設定にある版で、呼ばれた名前の道具を実行する。
# 設定に無い道具・設定の無い場所では aqua がエラーで終わる（別の版で代用しない）。
set -euo pipefail
# aqua の案内は出さず、失敗だけを出す。
export AQUA_LOG_LEVEL="${AQUA_LOG_LEVEL:-error}"
exec aqua exec -- "${0##*/}" "$@"
