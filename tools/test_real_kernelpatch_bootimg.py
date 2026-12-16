#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-2.0-or-later
"""Exercise real KernelPatch host tools against the checked-in ARM64 boot image.

This is an integration test, not a mocked shell test. It uses the real kpimg
built by the workflow and a private temporary copy of the cattail boot fixture.
No device partitions are opened or modified.
"""
import argparse
import hashlib
import pathlib
import shutil
import subprocess
import tempfile


def run(argv, cwd, expected=0):
    result = subprocess.run(
        [str(x) for x in argv], cwd=cwd, text=True,
        stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=180,
    )
    if result.returncode != expected:
        raise RuntimeError(
            f"command failed ({result.returncode}, expected {expected}): "
            f"{' '.join(map(str, argv))}\n{result.stdout}"
        )
    return result.stdout


def require_file(path):
    if not path.is_file() or path.stat().st_size == 0:
        raise RuntimeError(f"expected non-empty output: {path}")


def sha256(path):
    h = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            h.update(block)
    return h.hexdigest()


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--kptools", required=True, type=pathlib.Path)
    parser.add_argument("--kpimg", required=True, type=pathlib.Path)
    parser.add_argument("--boot-image", required=True, type=pathlib.Path)
    args = parser.parse_args()

    tool = args.kptools.resolve()
    kpimg = args.kpimg.resolve()
    fixture = args.boot_image.resolve()
    for item in (tool, kpimg, fixture):
        require_file(item)

    with tempfile.TemporaryDirectory(prefix="apatch-kp-real-") as tmp:
        root = pathlib.Path(tmp)
        source = root / "boot-original.img"
        shutil.copyfile(fixture, source)
        original_hash = sha256(source)

        # Mirror boot_patch.sh's unpack -> ARM64 validation -> kernel patch flow.
        run([tool, "unpack", source], root)
        kernel = root / "kernel"
        require_file(kernel)
        arch = run([tool, "detect-arch", kernel], root).strip()
        if arch != "arm64":
            raise RuntimeError(f"fixture kernel must be ARM64, detected {arch}")

        flags = run([tool, "-i", kernel, "-f"], root)
        if "CONFIG_KALLSYMS=y" not in flags:
            raise RuntimeError("fixture kernel does not expose CONFIG_KALLSYMS=y")

        patched = root / "kernel.patched"
        # Exercise APatch's root-superkey mode rather than relying on the
        # implicit default, so the integration covers the production CLI.
        run([
            tool, "-p", "-i", kernel, "-S", "arm32-integration-test-key",
            "-k", kpimg, "-o", patched,
        ], root)
        require_file(patched)
        patched_info = run([tool, "-i", patched, "-l"], root)
        if "patched=true" not in patched_info:
            raise RuntimeError(f"patched kernel metadata not detected:\n{patched_info}")

        # Exercise the same kptools unpatch operation used by boot_unpatch.sh.
        unpatched = root / "kernel.unpatched"
        run([tool, "-u", "-i", patched, "-o", unpatched], root)
        require_file(unpatched)
        unpatched_info = run([tool, "-i", unpatched, "-l"], root)
        if "patched=false" not in unpatched_info:
            raise RuntimeError(f"unpatched kernel still reports patched:\n{unpatched_info}")
        if sha256(unpatched) != sha256(kernel):
            raise RuntimeError(
                "KernelPatch unpatch did not restore the exact pre-patch kernel bytes"
            )

        # Repack into a separate image and verify that the source fixture stayed immutable.
        repacked = root / "boot-unpatched.img"
        run([tool, "repack", source, "-i", unpatched, "-o", repacked], root)
        require_file(repacked)
        if sha256(source) != original_hash:
            raise RuntimeError("kptools modified the original boot fixture in place")

        # Independently unpack the repacked image and confirm the ARM64 kernel is present.
        verify_dir = root / "verify"
        verify_dir.mkdir()
        run([tool, "unpack", repacked], verify_dir)
        require_file(verify_dir / "kernel")
        verify_arch = run([tool, "detect-arch", verify_dir / "kernel"], verify_dir).strip()
        if verify_arch != "arm64":
            raise RuntimeError(f"repacked boot image kernel ABI changed: {verify_arch}")
        if sha256(verify_dir / "kernel") != sha256(unpatched):
            raise RuntimeError(
                "repacked boot image does not contain the exact unpatched kernel bytes"
            )

        print("REAL KERNELPATCH BOOT IMAGE INTEGRATION: PASS")
        print(f"original_sha256={original_hash}")
        print(f"patched_kernel_bytes={patched.stat().st_size}")
        print(f"unpatched_kernel_bytes={unpatched.stat().st_size}")
        print(f"repacked_boot_bytes={repacked.stat().st_size}")


if __name__ == "__main__":
    main()
