#!/usr/bin/env bash
# Run with the Studio web dependencies installed, or pass a directory containing node_modules.
set -euo pipefail
root=$(cd "$(dirname "$0")/../.." && pwd)
check="$root/docker/codex-workspace/task-board/studio-bundle-check.mjs"
fixture=$(mktemp -d)
trap 'rm -rf "$fixture"' EXIT
ln -s "${1:-$root/apps/kohako-studio/web}/node_modules" "$fixture/node_modules"
cd "$fixture"
mkdir public dist
echo keep > dist/marker
echo asset > public/asset
echo '<p>ok</p>' > index.html
# Positive control on the tiny fixture only. A normal build copies the asset.
node node_modules/vite/bin/vite.js build --outDir control
cmp public/asset control/asset
test -s control/index.html
node "$check"
test "$(cat dist/marker)" = keep
test ! -e dist/asset
test ! -e dist/index.html
echo '<script type="module" src="./missing.js"></script>' > index.html
if node "$check" >/dev/null 2>&1; then exit 1; fi
