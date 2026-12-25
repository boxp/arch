#!/bin/sh
# BOXP-1422: 素材の更新時刻を中身のハッシュから決め、中身が同じなら層の digest が変わらないようにする。
# 時刻を全部同じにしないのは、nginx の ETag が「更新時刻-大きさ」なので、同じ大きさの差し替えを 304 で見逃すため。
# usage: stable-mtime.sh <dir>...
set -eu
base=1000000000
find "$@" -type f -exec sha256sum {} + | while read -r hash file; do
  touch -d "@$((base + 0x$(printf %.7s "$hash")))" "$file"
done
find "$@" -type d -exec touch -d "@$base" {} +
