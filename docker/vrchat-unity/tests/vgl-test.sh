#!/bin/bash
# BOXP-920 CD-11: 本番イメージの GPU 描画（VirtualGL）部品の試験。期待値は仕様 gpu-trial-spec.md §7.1 の例から決める。
# - vrchat-unity-vgl の -d 指定の決め方と、render ノードが無いときは vglrun を使わず素のまま起動すること
# - supervisord.conf・openbox メニュー・Dockerfile の unityhub.desktop が Hub をラッパ経由で起動すること
# - 閲覧専用 x11vnc だけが -nosel（操作用はクリップボードを残す）
# - firefox-novgl が LD_PRELOAD と VGL_* を外すこと
set -uo pipefail
here="$(cd "$(dirname "$0")/.." && pwd)"
fail=0
ok() { echo "ok: $1"; }
ng() {
  echo "FAIL: $1"
  fail=1
}
check() {
  local name="$1"
  shift
  if "$@"; then ok "$name"; else ng "$name"; fi
}
t="$(mktemp -d)"
trap 'rm -rf "$t"' EXIT
vgl="$here/rootfs/usr/local/bin/vrchat-unity-vgl"

# shellcheck source=/dev/null
if ! . "$vgl" 2>/dev/null || ! declare -F vgl_device >/dev/null; then
  ng "vrchat-unity-vgl does not define vgl_device"
else
  mkdir -p "$t/a/dri" "$t/a/sys/renderD128/device/drm/card0" "$t/a/sys/renderD128/device/drm/renderD128"
  : >"$t/a/dri/renderD128"
  : >"$t/a/dri/card0"
  check "render+card -> card0" [ "$(vgl_device "$t/a/dri" "$t/a/sys")" = "$t/a/dri/card0" ]
  mkdir -p "$t/b/dri" "$t/b/sys"
  check "no render -> none" [ "$(vgl_device "$t/b/dri" "$t/b/sys")" = none ]
  check "missing /dev/dri -> none" [ "$(vgl_device "$t/nodir" "$t/b/sys")" = none ]
  mkdir -p "$t/c/dri" "$t/c/sys/renderD128/device/drm/card1"
  : >"$t/c/dri/renderD128"
  check "card missing in container -> egl" [ "$(vgl_device "$t/c/dri" "$t/c/sys")" = egl ]
  mkdir -p "$t/d/dri" "$t/d/sys/renderD129/device/drm/card1"
  : >"$t/d/dri/renderD129"
  : >"$t/d/dri/card1"
  check "renderD129+card1 -> card1" [ "$(vgl_device "$t/d/dri" "$t/d/sys")" = "$t/d/dri/card1" ]
fi

bash "$vgl" >/dev/null 2>&1
check "no args -> rc 2" [ "$?" = 2 ]

# 実行の分岐: 偽 vglrun と偽コマンドで、どちらが exec されたかを見る。
mkdir -p "$t/bin"
printf '#!/bin/bash\necho "VGLRUN $*"\n' >"$t/bin/vglrun"
printf '#!/bin/bash\necho "DIRECT $*"\n' >"$t/bin/cmd"
chmod +x "$t/bin/vglrun" "$t/bin/cmd"
out="$(VRCHAT_UNITY_DRI="$t/b/dri" VRCHAT_UNITY_DRM_SYS="$t/b/sys" VRCHAT_UNITY_VGLRUN="$t/bin/vglrun" bash "$vgl" "$t/bin/cmd" --x 2>/dev/null)"
check "no GPU -> exec directly" [ "$out" = "DIRECT --x" ]
out="$(VRCHAT_UNITY_DRI="$t/a/dri" VRCHAT_UNITY_DRM_SYS="$t/a/sys" VRCHAT_UNITY_VGLRUN="$t/bin/vglrun" bash "$vgl" "$t/bin/cmd" --x 2>/dev/null)"
check "GPU -> vglrun -d card0" [ "$out" = "VGLRUN -d $t/a/dri/card0 $t/bin/cmd --x" ]
out="$(VRCHAT_UNITY_DRI="$t/c/dri" VRCHAT_UNITY_DRM_SYS="$t/c/sys" VRCHAT_UNITY_VGLRUN="$t/bin/vglrun" bash "$vgl" "$t/bin/cmd" 2>/dev/null)"
check "render without card -> vglrun -d egl" [ "$out" = "VGLRUN -d egl $t/bin/cmd" ]

sv="$here/rootfs/etc/vrchat-unity/supervisord.conf"
check "supervisord hub via vgl" grep -qx 'command=/usr/local/bin/vrchat-unity-vgl /usr/bin/unityhub --no-sandbox --disable-gpu' "$sv"
check "only hub line uses vgl" [ "$(grep -c 'vrchat-unity-vgl' "$sv")" = 1 ]
check "viewonly x11vnc has -nosel" grep -qE '^command=/usr/bin/x11vnc .*-viewonly.* -nosel( |$)' "$sv"
check "interactive x11vnc keeps clipboard" [ "$(grep -E '^command=/usr/bin/x11vnc .*-rfbport 5900' "$sv" | grep -c -- '-nosel')" = 0 ]
check "only one -nosel" [ "$(grep -c -- '-nosel' "$sv")" = 1 ]
check "openbox menu hub via vgl" grep -q '<command>/usr/local/bin/vrchat-unity-vgl /usr/bin/unityhub --no-sandbox --disable-gpu</command>' "$here/rootfs/etc/xdg/openbox/menu.xml"
check "desktop entry hub via vgl" grep -q 'Exec=/usr/local/bin/vrchat-unity-vgl /usr/bin/unityhub --no-sandbox --disable-gpu %U' "$here/Dockerfile"
check "Dockerfile installs VirtualGL with sha256" grep -q 'VIRTUALGL_SHA256=df3f7788ce41b182a47c0d298e5cd6d2d63579522cb41825970b7726e825485e' "$here/Dockerfile"
check "firefox symlink -> novgl" grep -q 'ln -sfn /usr/local/libexec/firefox-novgl /usr/local/bin/firefox' "$here/Dockerfile"

nv="$here/rootfs/usr/local/libexec/firefox-novgl"
if [ -f "$nv" ]; then
  sed 's#/opt/firefox/firefox#'"$t"'/fakefox#' "$nv" >"$t/novgl"
  # shellcheck disable=SC2016 # 偽 firefox の中で展開させる
  printf '#!/bin/bash\necho "LD=${LD_PRELOAD-unset} VGL=${VGL_DISPLAY-unset} ARG=$1"\n' >"$t/fakefox"
  chmod +x "$t/novgl" "$t/fakefox"
  out="$(LD_PRELOAD=libvglfaker.so VGL_DISPLAY=/dev/dri/card0 bash "$t/novgl" https://example.invalid/)"
  check "firefox-novgl strips vgl env" [ "$out" = "LD=unset VGL=unset ARG=https://example.invalid/" ]
else
  ng "firefox-novgl missing"
fi

if [ "$fail" = 0 ]; then echo "all ok"; else exit 1; fi
