#!/usr/bin/env bash
# Tests for verify-orange-pi-image-kernel.sh (BOXP-839). Case numbers are the examples
# in Obsidian Projects/CVE-2026-99999/orange-pi-image-kernel-spec.md section 1.
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
script="$here/verify-orange-pi-image-kernel.sh"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
failures=0

package() { # root name package-version kernel
  cat >>"$1/var/lib/dpkg/status" <<STATUS
Package: $2
Status: install ok installed
Architecture: arm64
Maintainer: test <test@example.com>
Source: linux-$4
Version: $3
Description: fixture

STATUS
}

# A complete root filesystem for kernel $2.
rootfs() {
  local root="$work/$1" release="$2-current-sunxi64"
  mkdir -p "$root/var/lib/dpkg" "$root/boot/dtb-$release/allwinner" "$root/lib/modules/$release"
  touch "$root/boot/vmlinuz-$release" "$root/boot/uInitrd-$release" \
    "$root/boot/dtb-$release/allwinner/sun50i-h618-orangepi-zero3.dtb" \
    "$root/lib/modules/$release/modules.dep"
  ln -s "vmlinuz-$release" "$root/boot/Image"
  ln -s "uInitrd-$release" "$root/boot/uInitrd"
  ln -s "dtb-$release" "$root/boot/dtb"
  package "$root" linux-image-current-sunxi64 26.11.4 "$2"
  package "$root" linux-dtb-current-sunxi64 26.11.4 "$2"
  echo "$root"
}

check() { # case pass|fail root expected-message
  local result=pass output
  output="$("$script" "$3" 2>&1)" || result=fail
  if [[ "$result" == "$2" && "$output" == *"$4"* ]]; then
    echo "ok   $1"
  else
    echo "FAIL $1: expected $2 with '$4', got $result: $output"
    failures=$((failures + 1))
  fi
}

root="$(rootfs v1 6.18.65)"
check V1 pass "$root" "6.18.65"

root="$(rootfs v2 6.12.35)"
check V2 fail "$root" "older than"

root="$(rootfs v3 6.18.56)"
check V3 fail "$root" "older than"

root="$(rootfs v4 6.18.57)"
check V4 pass "$root" "6.18.57"

root="$(rootfs v5 6.18.65)"
touch "$root/boot/vmlinuz-6.12.35-current-sunxi64"
ln -sfn vmlinuz-6.12.35-current-sunxi64 "$root/boot/Image"
check V5 fail "$root" "/boot/Image"

root="$(rootfs v6 6.18.65)"
rm "$root/boot/uInitrd-6.18.65-current-sunxi64"
check V6 fail "$root" "/boot/uInitrd"

root="$(rootfs v7 6.18.65)"
rm "$root/boot/dtb-6.18.65-current-sunxi64/allwinner/sun50i-h618-orangepi-zero3.dtb"
check V7 fail "$root" "orangepi-zero3.dtb"

root="$(rootfs v8 6.18.65)"
sed -i '0,/^Version: 26.11.4$/s//Version: 26.11.10/' "$root/var/lib/dpkg/status"
check V8 fail "$root" "differ"

root="$(rootfs v9 6.18.65)"
mkdir "$root/lib/modules/6.12.35-current-sunxi64"
check V9 fail "$root" "another kernel"

root="$(rootfs v10 6.18.65)"
: >"$root/var/lib/dpkg/status"
check V10 fail "$root" "not installed"

root="$(rootfs v11 6.18.100)"
check V11 pass "$root" "6.18.100"

((failures == 0))
