# ARM32 userspace port status

This branch targets Android devices with a 32-bit ARM userspace (armeabi-v7a) running on a supported 64-bit ARM kernel.

## Current build layout

- The Manager APK, JNI library, APD, kptools, compatibility kpatch, BusyBox, and bootctl are built or packaged as ARM32 ELF binaries.
- The device kernel payload (kpimg) remains the ARM64 Android build. Android userspace ABI and kernel architecture are separate: a 32-bit Android userspace can run on an ARM64 kernel.
- KernelPatch release payloads are fetched from techwithkaushik/KernelPatch using the pinned KernelPatch version.
- The ARM32 Manager build verifies ELF class/machine for native executables and verifies SHA-256 for the selected kpimg, ARM32 kptools, and ARM32 compatibility kpatch release assets.
- Build only the ARM32 APK on this branch with -PapatchAbi=armeabi-v7a.

## Kernel compatibility

The KernelPatch implementation remains an ARM64 kernel patcher. The ARM32 port here is for the Android userspace tools and syscall-compatibility path; it does not make an ARM32 kernel payload. Do not use an ARM64 kpimg on a genuine 32-bit ARM kernel.

A successful CI build verifies packaging and compile-time ABI checks only. It does not prove that a patched boot image will boot or that APD boot stages, module operations, or package permissions work on a device.

## Build

```sh
./gradlew -PapatchAbi=armeabi-v7a clean assembleDebug assembleRelease
```

Do not build or publish an ARM64 Manager APK from this branch for the current ARM32 userspace target.
