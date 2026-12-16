# APatch ARM32 userspace APK test tool

Run this against an APK built from the `arm32-port` branch. The Android
userspace ABI and KernelPatch payload ABI are independent.

For an ARM32 Android userspace that patches an ARM64 kernel (the cattail
configuration):

```sh
python3 tools/apatch_arm32_apk_check.py --kernel-abi arm64-v8a app/build/outputs/apk/debug/app-debug.apk
```

For an ARM32 Android userspace and an ARM32 kernel:

```sh
python3 tools/apatch_arm32_apk_check.py --kernel-abi armeabi-v7a app/build/outputs/apk/debug/app-debug.apk
```

The checker opens the APK as a ZIP and validates:

- `lib/armeabi-v7a/libkptools.so`
- `lib/armeabi-v7a/libkpatch.so`
- `lib/armeabi-v7a/libbusybox.so`
- `lib/armeabi-v7a/libbootctl.so`
- `assets/kpimg` with `KP1158` magic and the selected kernel-architecture flags

The APK ABI determines the ELF class/machine for native tools. The
`--kernel-abi` option independently determines the expected kpimg architecture
(`0x00` ARM64, `0x08` ARM32).

The GitHub Actions configuration matrix checks all four userspace/kernel ABI
pairings at Gradle configuration level. The current ARM32 APK job remains an
experimental app/JNI smoke build and deliberately skips real KernelPatch
payload downloads until all required ARM32 native tools and the ARM32 kernel
payload are available.

A structurally valid APK is not proof of a working boot-image patcher or
successful root activation. Do not flash an APK-generated image until the
complete payload, runtime selection, patching and recovery paths have been
implemented and separately validated.
