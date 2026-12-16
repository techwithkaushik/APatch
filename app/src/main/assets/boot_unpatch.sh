#!/system/bin/sh
#######################################################################################
# APatch Boot Image Unpatcher
#######################################################################################

ARCH=$(getprop ro.product.cpu.abi)

# Load utility functions
. ./util_functions.sh

echo "****************************"
echo " APatch Boot Image Unpatcher"
echo "****************************"

BOOTIMAGE=$1

[ -n "$BOOTIMAGE" ] && [ -e "$BOOTIMAGE" ] || { echo "- Target boot image is missing: ${BOOTIMAGE:-<empty>}"; exit 1; }

echo "- Target image: $BOOTIMAGE"

command -v ./kptools >/dev/null 2>&1 || { >&2 echo "- Command kptools not found!"; exit 1; }

if [ ! -f kernel ]; then
  echo "- Unpacking boot image"
  set -x
  ./kptools unpack "$BOOTIMAGE" "$@"
  unpack_rc=$?
  set +x
  if [ "$unpack_rc" -ne 0 ]; then
    >&2 echo "- Unpack error: $unpack_rc"
    exit "$unpack_rc"
  fi
fi

PATCH_INFO=$(./kptools -i kernel -l)
list_rc=$?
if [ "$list_rc" -ne 0 ]; then
  >&2 echo "- Failed to inspect kernel patch metadata: $list_rc"
  exit "$list_rc"
fi

if printf '%s\n' "$PATCH_INFO" | grep -q 'patched=false'; then
  echo "- No KernelPatch payload found; nothing to unpatch"
  exit 0
fi

echo "- kernel has been patched"
RESTORE_IMAGE="new-boot.img"
if [ -f "ori.img" ]; then
  if [ ! -s "ori.img" ]; then
    >&2 echo "- Original ori.img backup is empty; refusing to restore."
    exit 1
  fi
  # boot_patch.sh saves the pristine input image here before the first patch.
  # Never treat new-boot.img (the patched repack output) as the original backup.
  echo "- Found original ori.img backup; restoring it"
  RESTORE_IMAGE="ori.img"
else
  mv kernel kernel.ori || {
    >&2 echo "- Cannot preserve the patched kernel before unpatching"
    exit 1
  }
  echo "- Unpatching kernel"
  ./kptools -u --image kernel.ori --out kernel "$@"
  unpatch_rc=$?
  if [ "$unpatch_rc" -ne 0 ]; then
    >&2 echo "- Unpatch error: $unpatch_rc"
    exit "$unpatch_rc"
  fi

  if [ ! -s kernel ]; then
    >&2 echo "- Unpatch completed without producing a non-empty kernel."
    exit 1
  fi

  # Never allow a stale output from an earlier run to be restored.
  rm -f new-boot.img
  echo "- Repacking boot image"
  ./kptools repack "$BOOTIMAGE"
  repack_rc=$?
  if [ "$repack_rc" -ne 0 ]; then
    >&2 echo "- Repack error: $repack_rc"
    exit "$repack_rc"
  fi
fi

if [ ! -s "$RESTORE_IMAGE" ]; then
  >&2 echo "- Restore image was not created: $RESTORE_IMAGE"
  exit 1
fi

echo "- Restoring boot image from $RESTORE_IMAGE"
flash_image "$RESTORE_IMAGE" "$BOOTIMAGE"
flash_rc=$?
case "$flash_rc" in
  0) ;;
  1) >&2 echo "- Restore failed: image exceeds target partition size"; exit 1 ;;
  2) >&2 echo "- Restore failed: target partition is read-only"; exit 1 ;;
  *) >&2 echo "- Restore failed: $flash_rc"; exit "$flash_rc" ;;
esac

echo "- Boot image restore successful"
exit 0
