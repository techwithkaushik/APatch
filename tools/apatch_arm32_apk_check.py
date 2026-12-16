#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-2.0-or-later
"""Read-only validator for an APatch ARM32 APK. Never installs or modifies it."""
import argparse
import struct
import sys
import zipfile

REQUIRED_LIBS = (
    "libkptools.so",
    "libkpatch.so",
    "libbusybox.so",
    "libbootctl.so",
)
ABI = "armeabi-v7a"


def check_arm_elf(data: bytes, name: str) -> None:
    if len(data) < 20 or data[:4] != b"\x7fELF":
        raise ValueError(f"{name}: missing/truncated ELF header")
    if data[4] != 1:
        raise ValueError(f"{name}: expected ELFCLASS32")
    if data[5] != 1:
        raise ValueError(f"{name}: expected little-endian ELF")
    machine = struct.unpack_from("<H", data, 18)[0]
    if machine != 40:
        raise ValueError(f"{name}: expected EM_ARM (40), got {machine}")
    if data[6] != 1:
        raise ValueError(f"{name}: unsupported ELF identification version")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", help="APatch APK to inspect; read-only")
    parser.add_argument(
        "--kernel-abi",
        choices=("arm64-v8a", "armeabi-v7a"),
        default="arm64-v8a",
        help="KernelPatch payload architecture (independent of the APK ABI; default: arm64-v8a)",
    )
    args = parser.parse_args()
    errors = []
    try:
        with zipfile.ZipFile(args.apk) as apk:
            names = set(apk.namelist())
            for lib in REQUIRED_LIBS:
                path = f"lib/{ABI}/{lib}"
                if path not in names:
                    errors.append(f"MISSING {path}")
                    continue
                try:
                    check_arm_elf(apk.read(path), path)
                    print(f"PASS {path}: ELF32 little-endian EM_ARM")
                except (ValueError, zipfile.BadZipFile) as exc:
                    errors.append(str(exc))

            kpimg_path = "assets/kpimg"
            if kpimg_path not in names:
                errors.append(f"MISSING {kpimg_path}")
            else:
                kpimg = apk.read(kpimg_path)
                if len(kpimg) < 64:
                    errors.append("assets/kpimg: truncated payload")
                elif kpimg[:6] != b"KP1158":
                    errors.append("assets/kpimg: KP1158 magic mismatch")
                else:
                    arch_flags = kpimg[16] & 0x0C
                    expected_flags = 0x08 if args.kernel_abi == "armeabi-v7a" else 0x00
                    if arch_flags != expected_flags:
                        errors.append(
                            f"assets/kpimg: expected {args.kernel_abi} architecture flags "
                            f"0x{expected_flags:02x}, found 0x{arch_flags:02x}"
                        )
                    else:
                        print(
                            f"PASS assets/kpimg: KP1158 {args.kernel_abi} architecture flag"
                        )
    except (OSError, zipfile.BadZipFile) as exc:
        print(f"ERROR cannot read APK: {exc}", file=sys.stderr)
        return 2

    if errors:
        print("\nARM32 APK VALIDATION: NOT READY")
        for error in errors:
            print(f"FAIL {error}")
        return 1
    print("\nARM32 APK VALIDATION: payload structure checks passed.")
    print("This does not prove that the payload can patch or boot a device.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
