#!/usr/bin/env bash
# BOXP-1036: BFF イメージを新しく作るかを決める（Projects/kohako-home/image-split-spec.md）。
# 使い方: bff-image-needed.sh <image> <tree-tag>   出力: true（作る）| false（作らない）
# <image>:<tree-tag> と <image>:latest が同じ digest を指す時だけ false。照会に失敗したら true（作る側へ倒す）。
# KOHAKO_DIGEST_CMD: 「<image>:<tag> を受けて digest を 1 行出す」コマンド（テスト用の差し替え）。
set -euo pipefail
[ $# -eq 2 ] || {
  echo "usage: $0 <image> <tree-tag>" >&2
  exit 2
}
image=$1 tree_tag=$2
digest() {
  if [ -n "${KOHAKO_DIGEST_CMD:-}" ]; then
    "$KOHAKO_DIGEST_CMD" "$1"
  else
    docker buildx imagetools inspect --format '{{.Manifest.Digest}}' "$1"
  fi
}
tree=$(digest "$image:$tree_tag" 2>/dev/null) || tree=
latest=$(digest "$image:latest" 2>/dev/null) || latest=
if [ -n "$tree" ] && [ "$tree" = "$latest" ]; then echo false; else echo true; fi
