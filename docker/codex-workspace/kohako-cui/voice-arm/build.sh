#!/bin/sh
# kohako-voice を作り、dist/kohako-voice に置く。要る物は docker だけ。同じ入力からは同じファイルができる（CI が確かめる）。
set -eu
cd "$(dirname "$0")"
image=$(docker build -q .)
box=$(docker create "$image")
trap 'docker rm "$box" >/dev/null' EXIT
docker cp -q "$box:/kohako-voice" ../dist/kohako-voice
ls -l ../dist/kohako-voice
