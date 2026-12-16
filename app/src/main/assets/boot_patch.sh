#!/system/bin/sh
#######################################################################################
# APatch Boot Image Patcher
#######################################################################################
#
# Usage: boot_patch.sh <superkey> <bootimage> [ARGS_PASS_TO_KPTOOLS]
#
# This script should be placed in a directory with the following files:
#
# File name          Type          Description
#
# boot_patch.sh      script        A script to patch boot image for APatch.
#                  (this file)      The script will use files in its same
#                                  directory to complete the patching process.
# bootimg            binary        The target boot image
# kpimg              binary        KernelPatch core Image
# kptools            executable    The KernelPatch tools binary to inject kpimg to kernel Image
#
#######################################################################################

ARCH=$(getprop ro.product.cpu.abi)

# Load utility functions
. ./util_functions.sh

echo "****************************"
echo " APatch Boot Image Patcher"
echo "****************************"

SUPERKEY="$1"
BOOTIMAGE=$2
FLASH_TO_DEVICE=false
if [ "$3" = "true" ] || [ "$3" = "false" ]; then
  FLASH_TO_DEVICE=$3
  shift 3
else
  shift 2
fi

[ -z "$SUPERKEY" ] && { >&2 echo "- SuperKey empty!"; exit 1; }
[ -e "$BOOTIMAGE" ] || { >&2 echo "- $BOOTIMAGE does not exist!"; exit 1; }

# Check for dependencies

command -v ./kptools >/dev/null 2>&1 || { >&2 echo "- Command kptools not found!"; exit 1; }
[ -f ./kpimg ] || { >&2 echo "- KernelPatch image (kpimg) not found!"; exit 1; }

if [ ! -f kernel ]; then
echo "- Unpacking boot image"

set -x
./kptools unpack "$BOOTIMAGE" "$@"
patch_rc=$?
set +x
  if [ $patch_rc -ne 0 ]; then
    >&2 echo "- Unpack error: $patch_rc"
    exit "$patch_rc"
  fi
fi

# ARM32 userspace build; this release intentionally patches ARM64 kernels only.
KERNEL_ARCH=$(./kptools detect-arch kernel)
arch_rc=$?
if [ $arch_rc -ne 0 ] || [ "$KERNEL_ARCH" != "arm64" ]; then
  >&2 echo "- Unsupported kernel architecture: ${KERNEL_ARCH:-unknown}; ARM64 kernel required."
  exit 1
fi

KPIMG_ARCH=$(./kptools detect-kpimg-arch kpimg)
kpimg_rc=$?
if [ $kpimg_rc -ne 0 ] || [ "$KPIMG_ARCH" != "arm64" ]; then
  >&2 echo "- KernelPatch payload architecture mismatch: ${KPIMG_ARCH:-unknown}; refusing to patch."
  exit 1
fi

if ! ./kptools -i kernel -f | grep -q CONFIG_KALLSYMS=y; then
	echo "- Patcher has Aborted!"
	echo "- APatch requires CONFIG_KALLSYMS to be Enabled."
	echo "- But your kernel seems NOT enabled it."
	exit 1
fi

PATCH_INFO=$(./kptools -i kernel -l)
list_rc=$?
if [ "$list_rc" -ne 0 ]; then
  >&2 echo "- Failed to inspect kernel patch metadata: $list_rc"
  exit "$list_rc"
fi

if printf '%s\n' "$PATCH_INFO" | grep -q 'patched=false'; then
  echo "- Backing up original boot image"
  if [ -e "ori.img" ] && [ ! -f "ori.img" ]; then
    >&2 echo "- Original boot backup path exists but is not a regular file."
    exit 1
  fi
  if [ ! -s "ori.img" ]; then
    rm -f "ori.img.tmp" || {
      >&2 echo "- Failed to remove stale original boot backup temporary file"
      exit 1
    }
    cp "$BOOTIMAGE" "ori.img.tmp" || {
      >&2 echo "- Failed to create original boot image backup"
      rm -f "ori.img.tmp"
      exit 1
    }
    if [ ! -s "ori.img.tmp" ]; then
      >&2 echo "- Original boot image backup is empty."
      rm -f "ori.img.tmp"
      exit 1
    fi
    mv -f "ori.img.tmp" "ori.img" || {
      >&2 echo "- Failed to finalize original boot image backup"
      exit 1
    }
  fi
elif [ ! -s "ori.img" ]; then
  >&2 echo "- Kernel is already patched but the original ori.img backup is missing."
  >&2 echo "- Refusing to update a patch without a recoverable original image."
  exit 1
fi

mv kernel kernel.ori || {
  >&2 echo "- Failed to preserve extracted kernel before patching"
  exit 1
}

echo "- Patching kernel"

# Do not trace the kptools invocation: shell xtrace would expose the
# user's SuperKey in the patch log. Keep the original argument and exit flow.
if [ "$SUPERKEY" = "su" ]; then
  ./kptools -p -i kernel.ori -k kpimg -o kernel "$@"
else
  ./kptools -p -i kernel.ori -S "$SUPERKEY" -k kpimg -o kernel "$@"
fi
patch_rc=$?

if [ $patch_rc -ne 0 ]; then
  >&2 echo "- Patch kernel error: $patch_rc"
  exit "$patch_rc"
fi

echo "- Repacking boot image"
./kptools repack "$BOOTIMAGE"
repack_rc=$?

if ! ./kptools -i kernel.ori -f | grep -q CONFIG_KALLSYMS_ALL=y; then
	echo "- Detected CONFIG_KALLSYMS_ALL is not set!"
	echo "- APatch has patched but maybe your device won't boot."
	echo "- Make sure you have original boot image backup."
fi

if [ "$repack_rc" -ne 0 ]; then
  >&2 echo "- Repack error: $repack_rc"
  exit "$repack_rc"
fi

if [ "$FLASH_TO_DEVICE" = "true" ]; then
  if [ ! -f "new-boot.img" ]; then
    >&2 echo "- Flash requested, but new-boot.img was not created."
    exit 1
  fi
  if [ ! -b "$BOOTIMAGE" ] && [ ! -c "$BOOTIMAGE" ]; then
    >&2 echo "- Refusing to flash: target is not a block or character device."
    exit 1
  fi

  echo "- Flashing new boot image"
  flash_image new-boot.img "$BOOTIMAGE"
  flash_rc=$?
  case "$flash_rc" in
    0) ;;
    1) >&2 echo "- Flash error: image exceeds target partition size"; exit 1 ;;
    2) >&2 echo "- Flash error: target partition is read-only"; exit 1 ;;
    *) >&2 echo "- Flash error: $flash_rc"; exit "$flash_rc" ;;
  esac
  echo "- Successfully Flashed!"
else
  [ -f "new-boot.img" ] || { >&2 echo "- Patch output new-boot.img was not created."; exit 1; }
  echo "- Successfully Patched!"
fi

