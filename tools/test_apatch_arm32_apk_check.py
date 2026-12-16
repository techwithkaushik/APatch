#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-2.0-or-later
"""Regression tests for the read-only ARM32 APK validator."""
import contextlib
import io
import os
import struct
import sys
import tempfile
import unittest
import zipfile
from unittest.mock import patch

import apatch_arm32_apk_check as checker


def make_arm32_pie(interpreter: bytes = b"/system/bin/linker\0") -> bytes:
    data = bytearray(84 + len(interpreter))
    data[:4] = b"\x7fELF"
    data[4:7] = bytes((1, 1, 1))
    struct.pack_into("<HH", data, 16, 3, 40)  # ET_DYN, EM_ARM
    struct.pack_into("<I", data, 28, 52)      # e_phoff
    struct.pack_into("<HH", data, 42, 32, 1)  # e_phentsize, e_phnum
    struct.pack_into("<II", data, 52, 3, 84)  # PT_INTERP, p_offset
    struct.pack_into("<I", data, 68, len(interpreter))
    data[84:] = interpreter
    return bytes(data)


def make_kpimg(flags: int = 0) -> bytes:
    data = bytearray(64)
    data[:6] = b"KP1158"
    data[16] = flags
    return bytes(data)


class ApkCheckerTests(unittest.TestCase):
    def create_apk(self, path: str, *, kpimg_flags: int = 0, add_arm64: bool = False,
                   bad_elf: bool = False, interpreter: bytes = b"/system/bin/linker\0") -> None:
        elf = bytearray(make_arm32_pie(interpreter))
        if bad_elf:
            elf[4] = 2
        with zipfile.ZipFile(path, "w") as apk:
            for lib in checker.REQUIRED_LIBS:
                apk.writestr(f"lib/{checker.ABI}/{lib}", bytes(elf))
            apk.writestr("assets/kpimg", make_kpimg(kpimg_flags))
            if add_arm64:
                apk.writestr("lib/arm64-v8a/libfake.so", b"not-an-arm32-tool")

    def run_checker(self, path: str, kernel_abi: str = "arm64-v8a") -> int:
        output = io.StringIO()
        with patch.object(sys, "argv", ["apatch_arm32_apk_check.py", path,
                                        "--kernel-abi", kernel_abi]):
            with contextlib.redirect_stdout(output):
                return checker.main()

    def test_arm32_tools_and_arm64_kpimg_pass_without_bootctl(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            apk = os.path.join(tmp, "valid.apk")
            self.create_apk(apk)
            self.assertEqual(self.run_checker(apk), 0)

    def test_wrong_elf_class_fails(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            apk = os.path.join(tmp, "bad-elf.apk")
            self.create_apk(apk, bad_elf=True)
            self.assertEqual(self.run_checker(apk), 1)

    def test_wrong_kernel_payload_architecture_fails(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            apk = os.path.join(tmp, "wrong-kpimg.apk")
            self.create_apk(apk, kpimg_flags=0x08)
            self.assertEqual(self.run_checker(apk, "arm64-v8a"), 1)

    def test_arm64_userspace_library_is_rejected(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            apk = os.path.join(tmp, "mixed-abi.apk")
            self.create_apk(apk, add_arm64=True)
            self.assertEqual(self.run_checker(apk), 1)

    def test_invalid_interpreter_fails(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            apk = os.path.join(tmp, "bad-interpreter.apk")
            self.create_apk(apk, interpreter=b"/system/bin/linker64\\0")
            self.assertEqual(self.run_checker(apk), 1)

    def test_unterminated_interpreter_fails(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            apk = os.path.join(tmp, "unterminated-interpreter.apk")
            self.create_apk(apk, interpreter=b"/system/bin/linker")
            self.assertEqual(self.run_checker(apk), 1)



if __name__ == "__main__":
    unittest.main()
