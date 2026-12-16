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
      *" -l")
        if [ "${KPTOOLS_PATCHED:-false}" = true ]; then
          echo 'patched=true'
        else
          echo 'patched=false'
        fi
        ;;
      *) exit 2 ;;
    esac
    ;;
  -p)
    printf 'patched-arm64-kernel\\n' > kernel
    ;;
  -u)
    if [ "${KPTOOLS_UNPATCH_FAIL:-0}" != 0 ]; then
      exit "$KPTOOLS_UNPATCH_FAIL"
    fi
    printf 'unpatched-arm64-kernel\\n' > "$5"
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

    def _run_script(self, script, *args, extra_env=None):
        env = os.environ.copy()
        env["PATH"] = f"{self.bin}:{env.get('PATH', '')}"
        env["KPTOOLS_LOG"] = str(self.log)
        if extra_env:
            env.update(extra_env)
        return subprocess.run(
            ["/bin/sh", f"./{script}", *args],
            cwd=self.work,
            env=env,
            text=True,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            timeout=15,
        )

    def run_patch(self, *args):
        return self._run_script("boot_patch.sh", *args)

    def run_unpatch(self, *args, extra_env=None):
        return self._run_script("boot_unpatch.sh", *args, extra_env=extra_env)

    def test_patch_only_does_not_forward_install_boolean_to_kptools(self):
        result = self.run_patch("su", "boot.img", "false")
        self.assertEqual(result.returncode, 0, result.stdout)
        self.assertTrue((self.work / "new-boot.img").is_file())
        self.assertEqual((self.work / "ori.img").read_bytes(), b"original-boot-image")
        calls = self.log.read_text().splitlines()
        patch_calls = [line for line in calls if line.startswith("-p ")]
        self.assertEqual(len(patch_calls), 1)
        self.assertNotIn("false", patch_calls[0])

    def test_patch_replaces_empty_backup_before_modifying_kernel(self):
        (self.work / "ori.img").write_bytes(b"")
        (self.work / "ori.img.tmp").write_bytes(b"stale-partial-backup")

        result = self.run_patch("su", "boot.img", "false")

        self.assertEqual(result.returncode, 0, result.stdout)
        self.assertEqual((self.work / "ori.img").read_bytes(), b"original-boot-image")
        self.assertFalse((self.work / "ori.img.tmp").exists())

    def test_patch_refuses_backup_path_that_is_not_a_file(self):
        (self.work / "ori.img").mkdir()

        result = self.run_patch("su", "boot.img", "false")

        self.assertNotEqual(result.returncode, 0)
        self.assertIn("not a regular file", result.stdout)
        self.assertFalse((self.work / "kernel.ori").exists())

    def test_flash_true_refuses_regular_file_target(self):
        result = self.run_patch("su", "boot.img", "true")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("target is not a block or character device", result.stdout)

    def test_unpatch_restores_pristine_backup_not_patched_output(self):
        (self.work / "ori.img").write_bytes(b"pristine-original")
        (self.work / "boot.img").write_bytes(b"currently-patched-image")
        (self.work / "kernel").write_bytes(b"patched-kernel")
        (self.work / "new-boot.img").write_bytes(b"stale-patched-repack")
        shutil.copy2(ASSETS / "boot_unpatch.sh", self.work / "boot_unpatch.sh")

        result = self.run_unpatch("boot.img", extra_env={"KPTOOLS_PATCHED": "true"})

        self.assertEqual(result.returncode, 0, result.stdout)
        self.assertEqual((self.work / "boot.img").read_bytes(), b"pristine-original")
        self.assertIn("restoring it", result.stdout)
        calls = self.log.read_text().splitlines()
        self.assertFalse(any(line.startswith("-u ") for line in calls))

    def test_unpatch_without_backup_uses_kptools_unpatch_and_repack(self):
        (self.work / "kernel").write_bytes(b"patched-kernel")
        shutil.copy2(ASSETS / "boot_unpatch.sh", self.work / "boot_unpatch.sh")

        result = self.run_unpatch("boot.img", extra_env={"KPTOOLS_PATCHED": "true"})

        self.assertEqual(result.returncode, 0, result.stdout)
        self.assertEqual((self.work / "boot.img").read_bytes(), b"repacked\n")
        calls = self.log.read_text().splitlines()
        self.assertTrue(any(line.startswith("-u --image kernel.ori --out kernel") for line in calls))
        self.assertTrue(any(line.startswith("repack boot.img") for line in calls))

    def test_unpatch_failure_does_not_restore_or_overwrite_target(self):
        original_target = b"still-patched-target"
        (self.work / "boot.img").write_bytes(original_target)
        (self.work / "kernel").write_bytes(b"patched-kernel")
        shutil.copy2(ASSETS / "boot_unpatch.sh", self.work / "boot_unpatch.sh")

        result = self.run_unpatch(
            "boot.img",
            extra_env={"KPTOOLS_PATCHED": "true", "KPTOOLS_UNPATCH_FAIL": "7"},
        )

        self.assertEqual(result.returncode, 7, result.stdout)
        self.assertEqual((self.work / "boot.img").read_bytes(), original_target)
        self.assertFalse((self.work / "new-boot.img").exists())


    def test_empty_original_backup_is_rejected_without_touching_target(self):
        original_target = b"still-patched-target"
        (self.work / "boot.img").write_bytes(original_target)
        (self.work / "ori.img").write_bytes(b"")
        (self.work / "kernel").write_bytes(b"patched-kernel")
        shutil.copy2(ASSETS / "boot_unpatch.sh", self.work / "boot_unpatch.sh")

        result = self.run_unpatch("boot.img", extra_env={"KPTOOLS_PATCHED": "true"})

        self.assertNotEqual(result.returncode, 0)
        self.assertIn("backup is empty", result.stdout)
        self.assertEqual((self.work / "boot.img").read_bytes(), original_target)

    def test_manager_stages_persistent_original_backup_for_unpatcher(self):
        engine = (ROOT / "app/src/main/java/me/bmax/apatch/ui/page/patch/utils/PatchEngine.kt").read_text()
        job = engine[engine.index("suspend fun doUnpatch"):engine.index("suspend fun doPatch")]
        self.assertIn('"test -s /data/adb/ap/ori.img"', job)
        self.assertIn('"cp /data/adb/ap/ori.img ori.img"', job)
        self.assertIn('"test -s ori.img"', job)
        self.assertLess(job.index('"test -s /data/adb/ap/ori.img"'), job.index('"cp /data/adb/ap/ori.img ori.img"'))
        self.assertLess(job.index('"cp /data/adb/ap/ori.img ori.img"'), job.index('"./busybox sh ./boot_unpatch.sh $bootDev"'))
        self.assertNotIn('"cp /data/adb/ap/ori.img new-boot.img"', engine)

    def test_unpatch_failure_stops_before_apatch_data_cleanup(self):
        engine = (ROOT / "app/src/main/java/me/bmax/apatch/ui/page/patch/utils/PatchEngine.kt").read_text()
        job = engine[engine.index("val result = shell.newJob().add(", engine.index("suspend fun doUnpatch")):]
        job = job[:job.index(").to(logs, stderr).exec()")]
        self.assertIn('"set -e"', job)
        unpatch = job.index('"./busybox sh ./boot_unpatch.sh $bootDev"')
        apd_cleanup = job.index('"rm -f ${APApplication.APD_PATH}"')
        folder_cleanup = job.index('"rm -rf ${APApplication.APATCH_FOLDER}"')
        self.assertLess(unpatch, apd_cleanup)
        self.assertLess(apd_cleanup, folder_cleanup)

    def test_legacy_backup_migration_never_overwrites_valid_backup(self):
        engine = (ROOT / "app/src/main/java/me/bmax/apatch/ui/page/patch/utils/PatchEngine.kt").read_text()
        migration = engine[engine.index("private fun migrateOriImage"):engine.index("suspend fun doUnpatch")]
        self.assertIn('if (dst.isFile && dst.length() > 0L)', migration)
        self.assertIn('"ori.img.migrate.tmp"', migration)
        self.assertIn('tmp.length() != src.length()', migration)
        self.assertIn('throw IOException("Cannot safely preserve the original boot image backup", e)', migration)
        self.assertNotIn('}.onFailure {', migration)
        self.assertIn('if (!dst.isFile || dst.length() != sourceLength)', migration)


if __name__ == "__main__":
    unittest.main()
