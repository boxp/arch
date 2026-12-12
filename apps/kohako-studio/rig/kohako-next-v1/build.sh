#!/usr/bin/env bash
# BOXP-1179 段2: 素材正本（部品 PNG 一式）から kohako-next-v1 を 1 回で組む入口。
# v1→v11r の差分の積み重ねは使わない。画像素材はリポジトリに入れない（PARTS は vault 外の素材正本）。
set -euo pipefail
: "${OUT:?set OUT}" "${PARTS:?set PARTS}" "${P2L:?set P2L}" "${GRADLE_CACHE:?set GRADLE_CACHE}"
case "$OUT" in '' | /)
  echo 'unsafe OUT' >&2
  exit 1
  ;;
esac
[ "$(git -C "$P2L" rev-parse HEAD)" = 6fe868a20c7bf12586fa8ce0a05982f099faa865 ] || {
  echo 'psd2live pin mismatch' >&2
  exit 1
}
# 固定版に手を入れた作業ツリーでは組まない（追跡ファイルの変更・未追跡ファイルを拒否。ビルド出力は .gitignore 側）
[ -z "$(git -C "$P2L" status --porcelain --untracked-files=normal)" ] || {
  echo 'psd2live working tree is not clean' >&2
  exit 1
}
mkdir -p "$OUT" "$GRADLE_CACHE"
OUT=$(realpath "$OUT")
PARTS=$(realpath -e "$PARTS")
P2L=$(realpath "$P2L")
GRADLE_CACHE=$(realpath "$GRADLE_CACHE")
RIG=$(cd "$(dirname "$0")" && pwd)
inside() { case "$1/" in "$2"/*) return 0 ;; *) return 1 ;; esac; }
for target in "$OUT/layout" "$OUT/out"; do
  for input in "$PARTS" "$P2L" "$GRADLE_CACHE" "$RIG"; do
    if inside "$input" "$target" || inside "$target" "$input"; then
      echo "input $input overlaps output $target" >&2
      exit 1
    fi
  done
done
# 入力の照合（create_layout.py でも行うが、Docker に渡す前に止める）
(cd "$PARTS" && sha256sum -c --quiet "$RIG/parts.sha256")
PY=python:3.12-slim@sha256:4840d514c583a4d3d8cad3940e68dee6f0f6f3635c12fcd0a3d74c21a5b93a54
JDK=eclipse-temurin:21@sha256:ebfbb18d11ff163ee83b21258acf12248af48d22a0fdfdc68fa1a1516c05976a
ID=$(od -An -N8 -tx1 /dev/urandom | tr -d ' \n')
SERVER=boxp1179-next1-$ID
VOL=boxp1179-next1-vol-$ID
TRANSFER=boxp1179-next1-transfer-$ID
exec 9>"${TMPDIR:-/tmp}/boxp441-mcp18767.lock"
flock 9
cleanup() {
  docker cp "$TRANSFER:/tmp/next1/layout/." "$OUT/layout" >/dev/null 2>&1 || true
  docker cp "$TRANSFER:/tmp/next1/out/." "$OUT/out" >/dev/null 2>&1 || true
  docker rm -f "$SERVER" "$TRANSFER" >/dev/null 2>&1 || true
  docker volume rm "$VOL" >/dev/null 2>&1 || true
}
trap cleanup EXIT
rm -rf -- "$OUT/layout" "$OUT/out"
mkdir -p "$OUT/layout" "$OUT/out"
docker volume create "$VOL" >/dev/null
docker create --name "$TRANSFER" -v "$VOL:/tmp/next1" "$PY" true >/dev/null
docker cp "$P2L" "$TRANSFER:/tmp/next1/psd2live"
docker cp "$GRADLE_CACHE" "$TRANSFER:/tmp/next1/gradle-cache"
docker cp "$RIG" "$TRANSFER:/tmp/next1/rig"
docker cp "$PARTS" "$TRANSFER:/tmp/next1/parts"
docker run --rm -v "$VOL:/tmp/next1" -e PARTS=/tmp/next1/parts -e OUT=/tmp/next1/layout -e MARKER="${MARKER:-0}" "$PY" sh -ec 'pip -q install numpy==2.5.4 pillow==13.0.0; python /tmp/next1/rig/create_layout.py'
TOKEN=$(od -An -N16 -tx1 /dev/urandom | tr -d ' \n')
docker run -d --log-driver none --name "$SERVER" --network host -v "$VOL:/tmp/next1" -w /tmp/next1/psd2live -e GRADLE_USER_HOME=/tmp/next1/gradle-cache "$JDK" ./gradlew -Ppsd2live.prebuiltRuntime=false run --args="mcp --port 18767 --token $TOKEN --store /tmp/next1/mcp-store --profile full" >/dev/null
docker run --rm --network host -v "$VOL:/tmp/next1" -e OUT=/tmp/next1/out -e LAYOUT=/tmp/next1/layout -e P2L=/tmp/next1/psd2live -e PSD2LIVE_MCP_TOKEN="$TOKEN" "$PY" python /tmp/next1/rig/build.py
docker stop "$SERVER" >/dev/null
docker run --rm -v "$VOL:/tmp/next1" -w /tmp/next1/psd2live -e GRADLE_USER_HOME=/tmp/next1/gradle-cache "$JDK" ./gradlew -q -Ppsd2live.prebuiltRuntime=false run --args="export /tmp/next1/out/kohako-next-v1.psd2live --target p2lrt --output /tmp/next1/out --name kohako-next-v1"
docker cp "$TRANSFER:/tmp/next1/layout/." "$OUT/layout"
docker cp "$TRANSFER:/tmp/next1/out/." "$OUT/out"
sha256sum "$OUT/out/kohako-next-v1.p2lrt"
