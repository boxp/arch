#!/usr/bin/env bash
# Armbian build extension: replace the kernel of the pinned armbian/build (6.12.35, affected by
# CVE-2026-99999) with the fixed packages from apt.armbian.com (BOXP-839).
# Only linux-image and linux-dtb change; u-boot and the BSP stay as built. The version is the
# one that shanghai-1..3 run. If the repository no longer has it, the build fails.

# Tracked by the custom manager in renovate.json5 (no automerge).
FIXED_KERNEL_VERSION="26.11.13"

# Runs after customize-image.sh, once the Armbian repository is enabled and apt is updated.
function post_armbian_repo_customize_image__fixed_kernel() {
  display_alert "Installing the fixed kernel" "${FIXED_KERNEL_VERSION}" "info"
  chroot_sdcard_apt_get_install \
    "linux-image-current-sunxi64=${FIXED_KERNEL_VERSION}" \
    "linux-dtb-current-sunxi64=${FIXED_KERNEL_VERSION}"

  # The final update_initramfs looks for /lib/modules/*${IMAGE_INSTALLED_KERNEL_VERSION}*,
  # which still names the kernel that was just replaced.
  declare kernel_source
  # shellcheck disable=SC2016 # dpkg-query expands the field
  kernel_source="$(chroot_sdcard_with_stdout dpkg-query -W -f='${source:Package}' linux-image-current-sunxi64)"
  [[ "${kernel_source}" == linux-* ]] ||
    exit_with_error "Cannot read the kernel version" "${kernel_source}"
  declare -g IMAGE_INSTALLED_KERNEL_VERSION="${kernel_source#linux-}"
  display_alert "Kernel in the image" "${IMAGE_INSTALLED_KERNEL_VERSION}" "info"
}
