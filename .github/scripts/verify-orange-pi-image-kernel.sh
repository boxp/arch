#!/usr/bin/env bash
# Verify that a built Orange Pi Zero 3 image boots a kernel with the CVE-2026-99999 fix
# (BOXP-839). Run before the image is uploaded, so that re-imaging a control plane node
# never brings back a vulnerable kernel.
#
# Usage: verify-orange-pi-image-kernel.sh <image.img.xz | root-directory>
# An image is mounted read-only (needs sudo); a directory is checked as it is.
set -euo pipefail

# First fixed release of the 6.18 series (CNA).
min_kernel=6.18.57
family=current-sunxi64
board_dtb=allwinner/sun50i-h618-orangepi-zero3.dtb

fail() {
  echo "❌ $*" >&2
  exit 1
}

check_root() {
  local root="$1" version dtb_version kernel release link target
  package_field() {
    dpkg-query --admindir="$root/var/lib/dpkg" -W -f="\${db:Status-Status} $2" "$1" 2>/dev/null |
      sed -n 's/^installed //p'
  }

  # shellcheck disable=SC2016 # dpkg-query expands these fields
  {
    version="$(package_field "linux-image-$family" '${Version}')" || true
    dtb_version="$(package_field "linux-dtb-$family" '${Version}')" || true
    kernel="$(package_field "linux-image-$family" '${source:Package}')" || true
  }
  [[ -n "$version" && "$kernel" == linux-* ]] || fail "linux-image-$family is not installed"
  [[ "$version" == "$dtb_version" ]] ||
    fail "package versions differ: image $version, dtb ${dtb_version:-none}"

  kernel="${kernel#linux-}"
  dpkg --compare-versions "$kernel" ge "$min_kernel" ||
    fail "kernel $kernel is older than $min_kernel (CVE-2026-99999)"

  release="$kernel-$family"
  for link in Image:vmlinuz uInitrd:uInitrd dtb:dtb; do
    target="$(readlink "$root/boot/${link%%:*}" || true)"
    [[ "$target" == "${link##*:}-$release" && -e "$root/boot/$target" ]] ||
      fail "/boot/${link%%:*} does not lead to ${link##*:}-$release (target: ${target:-none})"
  done
  [[ -f "$root/boot/dtb-$release/$board_dtb" ]] || fail "missing $board_dtb for $release"
  [[ -f "$root/lib/modules/$release/modules.dep" ]] || fail "missing modules.dep for $release"

  local other
  other="$(find "$root/boot" "$root/lib/modules/" -maxdepth 1 \
    \( -name 'vmlinuz-*' -o -name "*-$family" -path '*/modules/*' \) \
    ! -name "vmlinuz-$release" ! -name "$release")"
  [[ -z "$other" ]] || fail "files of another kernel remain: $other"

  echo "✅ The image boots kernel $release (package $version, minimum $min_kernel)"
}

[[ $# -eq 1 && -e "$1" ]] || fail "usage: $0 <image.img.xz | root-directory>"

if [[ -d "$1" ]]; then
  check_root "$1"
  exit 0
fi

work="$(mktemp -d)"
loop=""
cleanup() {
  mountpoint -q "$work/root" && sudo umount "$work/root"
  [[ -z "$loop" ]] || sudo losetup -d "$loop"
  rm -rf "$work"
}
trap cleanup EXIT
mkdir "$work/root"
xz -dc "$1" | dd of="$work/image" bs=4M conv=sparse status=none
loop="$(sudo losetup --find --show --read-only --partscan "$work/image")"
sudo udevadm settle
# noload: do not replay the ext4 journal, the image stays untouched.
sudo mount -o ro,noload "${loop}p1" "$work/root"
check_root "$work/root"
