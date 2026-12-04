#!/bin/bash
# BOXP-920 CD-10: 検証用イメージの段階3 の部品の試験（仕様 gpu-trial-spec.md §6.2 の例から期待値を決める）。
# - vrchat-unity-vgl の -d 指定の決め方
# - Dockerfile の sed が本番イメージの supervisord.conf・openbox メニュー・unityhub.desktop の行に当たること
# - firefox-novgl が LD_PRELOAD と VGL_* を外すこと
set -uo pipefail
here="$(cd "$(dirname "$0")/.." && pwd)"
repo="$(cd "$here/../.." && pwd)"
fail=0
ok() { echo "ok: $1"; }
ng() {
  echo "FAIL: $1"
  fail=1
}
# check NAME CMD...: CMD が成功なら ok、失敗なら FAIL。
check() {
  local name="$1"
  shift
  if "$@"; then ok "$name"; else ng "$name"; fi
}
t="$(mktemp -d)"
trap 'rm -rf "$t"' EXIT

# shellcheck source=/dev/null
if ! . "$here/rootfs/usr/local/bin/vrchat-unity-vgl" 2>/dev/null || ! declare -F vgl_device >/dev/null; then
  ng "vrchat-unity-vgl does not define vgl_device"
else
  # 例1: renderD128 と card0 あり → /dev/dri/card0
  mkdir -p "$t/a/dri" "$t/a/sys/renderD128/device/drm/card0" "$t/a/sys/renderD128/device/drm/renderD128"
  : >"$t/a/dri/renderD128"
  : >"$t/a/dri/card0"
  check "render+card -> card0" [ "$(vgl_device "$t/a/dri" "$t/a/sys")" = "$t/a/dri/card0" ]
  # 例2: render ノードが無い → egl
  mkdir -p "$t/b/dri" "$t/b/sys"
  check "no render -> egl" [ "$(vgl_device "$t/b/dri" "$t/b/sys")" = egl ]
  # 例3: sysfs に card1 があるがコンテナに /dev/dri/card1 が無い → egl
  mkdir -p "$t/c/dri" "$t/c/sys/renderD128/device/drm/card1"
  : >"$t/c/dri/renderD128"
  check "card missing in container -> egl" [ "$(vgl_device "$t/c/dri" "$t/c/sys")" = egl ]
  # 例4: renderD129 だけ（別の番号）と card1 → /dev/dri/card1
  mkdir -p "$t/d/dri" "$t/d/sys/renderD129/device/drm/card1"
  : >"$t/d/dri/renderD129"
  : >"$t/d/dri/card1"
  check "renderD129+card1 -> card1" [ "$(vgl_device "$t/d/dri" "$t/d/sys")" = "$t/d/dri/card1" ]
fi

# 引数なしは使い方を出して 2 で終わる（vglrun を呼ばない）。
bash "$here/rootfs/usr/local/bin/vrchat-unity-vgl" >/dev/null 2>&1
rc=$?
check "no args -> rc 2" [ "$rc" = 2 ]

# Dockerfile の sed を本番 rootfs の写しに当てて、置き換わることを確かめる。
mkdir -p "$t/img/etc/vrchat-unity" "$t/img/etc/xdg/openbox" "$t/img/usr/share/applications"
cp "$repo/docker/vrchat-unity/rootfs/etc/vrchat-unity/supervisord.conf" "$t/img/etc/vrchat-unity/"
cp "$repo/docker/vrchat-unity/rootfs/etc/xdg/openbox/menu.xml" "$t/img/etc/xdg/openbox/"
# unityhub.desktop の Exec 行は本番 Dockerfile の sed が作る値。
grep -o 'Exec=/usr/bin/unityhub --no-sandbox --disable-gpu %U' "$repo/docker/vrchat-unity/Dockerfile" | head -n1 >"$t/img/usr/share/applications/unityhub.desktop"
script="$(awk '/^COPY rootfs\/ \/$/{f=1;next} f&&/^RUN /{sub(/^RUN /,"");p=1} p{print} p&&!/\\$/{exit}' "$here/Dockerfile")"
script="$(printf '%s\n' "$script" | sed -e "s#/etc/vrchat-unity/#$t/img/etc/vrchat-unity/#g; s#/etc/xdg/openbox/#$t/img/etc/xdg/openbox/#g; s#/usr/share/applications/#$t/img/usr/share/applications/#g" \
  -e 's#chmod 0755 /usr/local/bin/vrchat-unity-vgl /usr/local/libexec/firefox-novgl#true#; s#ln -sfn /usr/local/libexec/firefox-novgl /usr/local/bin/firefox#true#')"
if [ -n "$script" ] && bash -c "$script"; then
  ok "Dockerfile seds apply to production files"
else
  ng "Dockerfile seds apply to production files"
fi
check "supervisord hub via vgl" grep -q '^command=/usr/local/bin/vrchat-unity-vgl /usr/bin/unityhub' "$t/img/etc/vrchat-unity/supervisord.conf"
check "only hub line changed" [ "$(grep -c 'vrchat-unity-vgl' "$t/img/etc/vrchat-unity/supervisord.conf")" = 1 ]
# 閲覧専用 x11vnc はクリップボードをやり取りしない（-nosel、仕様 §6.2）。操作用 x11vnc は変えない。
check "viewonly x11vnc has -nosel" grep -qE '^command=/usr/bin/x11vnc .*-viewonly.* -nosel( |$)' "$t/img/etc/vrchat-unity/supervisord.conf"
check "interactive x11vnc keeps clipboard" [ "$(grep -E '^command=/usr/bin/x11vnc .*-rfbport 5900' "$t/img/etc/vrchat-unity/supervisord.conf" | grep -c -- '-nosel')" = 0 ]
check "only one -nosel" [ "$(grep -c -- '-nosel' "$t/img/etc/vrchat-unity/supervisord.conf")" = 1 ]

# firefox-novgl: LD_PRELOAD と VGL_* を外して exec する（exec 先を偽物にして環境を見る）。
sed 's#/opt/firefox/firefox#'"$t"'/fakefox#' "$here/rootfs/usr/local/libexec/firefox-novgl" >"$t/novgl"
# shellcheck disable=SC2016 # 偽 firefox の中で展開させる
printf '#!/bin/bash\necho "LD=${LD_PRELOAD-unset} VGL=${VGL_DISPLAY-unset} ARG=$1"\n' >"$t/fakefox"
chmod +x "$t/novgl" "$t/fakefox"
out="$(LD_PRELOAD=libvglfaker.so VGL_DISPLAY=/dev/dri/card0 bash "$t/novgl" https://example.invalid/)"
check "firefox-novgl strips vgl env" [ "$out" = "LD=unset VGL=unset ARG=https://example.invalid/" ]

if [ "$fail" = 0 ]; then
  echo "all ok"
else
  echo "some FAIL"
  exit 1
fi
