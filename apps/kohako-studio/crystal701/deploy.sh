#!/bin/sh
# shellcheck disable=SC2029 # $dest などはこちら側で展開して送る（意図どおり）
# BOXP-888: golyat-4 へ配る。DIST に bin/{bb,ffmpeg,resvg}（静的版）・fonts/・base/kohako-idle-home.mp4 を置いて実行する。
# 使い方: DIST=/path/to/dist HOST=boxp@192.168.10.107 ./deploy.sh [--enable-timer]
set -eu
here=$(cd "$(dirname "$0")" && pwd)
: "${DIST:?DIST is required}"
: "${HOST:=boxp@192.168.10.107}"
dest=/home/boxp/crystal701
ssh "$HOST" "mkdir -p $dest/bin $dest/fonts $dest/base $dest/state $dest/app && chmod 700 $dest"
for b in bb ffmpeg resvg; do
  ssh "$HOST" "test -x $dest/bin/$b" || scp -q "$DIST/bin/$b" "$HOST:$dest/bin/$b"
done
# 下地＝端末から外す kohako-idle-home.mp4 の写し（R6）。sha256 が一致しなければ止める。
idle_sha=f8247d389c492d093bfae643bd59d5efb99b9bf02ea25bd05bebfd8c9f6608a9
ssh "$HOST" "test -f $dest/base/kohako-idle-home.mp4" || scp -q "$DIST/base/kohako-idle-home.mp4" "$HOST:$dest/base/"
ssh "$HOST" "echo '$idle_sha  $dest/base/kohako-idle-home.mp4' | sha256sum -c - && chmod 400 $dest/base/kohako-idle-home.mp4"
scp -q "$DIST"/fonts/*.ttf "$HOST:$dest/fonts/"
ssh "$HOST" "rm -rf $dest/app/src"
scp -qr "$here/src" "$HOST:$dest/app/src"
scp -q "$here"/systemd/crystal701-clock.service "$here"/systemd/crystal701-clock.timer "$HOST:$dest/app/"
if [ "${1:-}" = "--enable-timer" ]; then
  ssh "$HOST" "sudo -n install -m 644 $dest/app/crystal701-clock.service $dest/app/crystal701-clock.timer /etc/systemd/system/ \
    && sudo -n systemctl daemon-reload && sudo -n systemctl enable --now crystal701-clock.timer && systemctl list-timers crystal701-clock.timer"
fi
