#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-2.0-or-later
"""Host-side regression tests for the ARM32 userspace boot patch shell flow."""
import os
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
ASSETS = ROOT / "app/src/main/assets"


class BootPatchScriptTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.work = Path(self.tmp.name)
        self.bin = self.work / "bin"
        self.bin.mkdir()
        self._write_executable(self.bin / "getprop", "#!/bin/sh\necho armeabi-v7a\n")
        self._write_executable(
            self.work / "kptools",
            """#!/bin/sh
set -eu
printf '%s\\n' "$*" >> "$KPTOOLS_LOG"
case "$1" in
  unpack)
    printf 'arm64-kernel\\n' > kernel
    ;;
  detect-arch)
    echo arm64
    ;;
  detect-kpimg-arch)
    echo arm64
    ;;
  repack)
    printf 'repacked\\n' > new-boot.img
    ;;
  -i)
    case "$*" in
      *" -f") echo 'CONFIG_KALLSYMS=y CONFIG_KALLSYMS_ALL=y' ;;
      *" -l") echo 'patched=false' ;;
      *) exit 2 ;;
    esac
    ;;
  -p)
    printf 'patched-arm64-kernel\\n' > kernel
    ;;
  *) echo "unexpected kptools invocation: $*" >&2; exit 90 ;;
esac
""",
        )
        (self.work / "kpimg").write_bytes(b"KP1158" + bytes(58))
        (self.work / "boot.img").write_bytes(b"original-boot-image")
        shutil.copy2(ASSETS / "boot_patch.sh", self.work / "boot_patch.sh")
        shutil.copy2(ASSETS / "util_functions.sh", self.work / "util_functions.sh")
        self.log = self.work / "kptools.log"

    def tearDown(self):
        self.tmp.cleanup()

    @staticmethod
    def _write_executable(path: Path, content: str):
        path.write_text(content)
        path.chmod(0o755)

    def run_patch(self, *args):
        env = os.environ.copy()
        env["PATH"] = f"{self.bin}:{env.get('PATH', '')}"
        env["KPTOOLS_LOG"] = str(self.log)
        return subprocess.run(
            ["/bin/sh", "./boot_patch.sh", *args],
            cwd=self.work,
            env=env,
            text=True,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            timeout=15,
        )

    def test_patch_only_does_not_forward_install_boolean_to_kptools(self):
        result = self.run_patch("su", "boot.img", "false")
        self.assertEqual(result.returncode, 0, result.stdout)
        self.assertTrue((self.work / "new-boot.img").is_file())
        self.assertEqual((self.work / "ori.img").read_bytes(), b"original-boot-image")
        calls = self.log.read_text().splitlines()
        patch_calls = [line for line in calls if line.startswith("-p ")]
        self.assertEqual(len(patch_calls), 1)
        self.assertNotIn("false", patch_calls[0])

    def test_flash_true_refuses_regular_file_target(self):
        result = self.run_patch("su", "boot.img", "true")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("target is not a block or character device", result.stdout)


if __name__ == "__main__":
    unittest.main()
