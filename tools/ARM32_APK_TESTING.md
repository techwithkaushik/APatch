# APatch ARM32 userspace / ARM64 kernel validation

This port targets Android devices with a 32-bit ARM userspace and an ARM64
Linux kernel. The APK ABI and KernelPatch payload ABI are intentionally
independent.

## Build target

The GitHub Actions workflow `.github/workflows/arm32-build.yml` builds:

- APatch APK, JNI and APD for `armeabi-v7a`
- KernelPatch `kptools` for Android ARM32
- BusyBox 1.36.1 for Android ARM32, with ash and standalone applets
- Legacy `kpatch` client for Android ARM32
- KernelPatch `kpimg` for the ARM64 kernel

The workflow packages the ARM64 `kpimg` into the ARM32 APK and verifies its
`KP1158` header and architecture flags. It also checks that the packaged
userspace executables are ELF32, little-endian ARM PIE files using
`/system/bin/linker`.

## Read-only APK validation

For the cattail-style configuration:

```sh
python3 tools/apatch_arm32_apk_check.py --kernel-abi arm64-v8a app/build/outputs/apk/debug/app-debug.apk
```

The checker requires ARM32 `kptools`, BusyBox and legacy `kpatch`. It checks
their ELF class, machine, PIE type and Android interpreter. It rejects ARM64
userspace libraries in the ARM32 APK. The `bootctl` binary is optional; when
absent, inactive-slot installation is hidden and normal patching remains
available.

The checker validates APK structure only. On-device `PatchEngine.prepareEnv()`
also runs BusyBox ash and asks ARM32 `kptools` to read the bundled ARM64
`kpimg` before enabling patch operations. This detects executable ABI,
linker and payload parsing failures before patching.

## Scope and safety

This port does **not** build an ARM32 kernel hook payload. The required
configuration is ARM32 Android userspace tools patching an ARM64 kernel with
an ARM64 `kpimg`.

A passing APK structure check or successful tool probe is not proof that a
device boot image was patched correctly, that the patched image boots, or
that root activation and hiding work. Those require separate runtime tests
with a recoverable test image and verified backups. Do not flash an image
solely because APK validation passed.
