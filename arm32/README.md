# ARM32 port status

This branch is an experimental porting workspace. It is not a supported root release.

## Current work

- Gradle can select `-PapatchAbi=armeabi-v7a` without changing the default ARM64 build.
- The JNI library is compiled for the selected Android ABI.
- APD is cross-compiled for `armv7-linux-androideabi`.
- The ARM32 build job verifies that the APK contains ARM32 JNI/APD binaries and no ARM64 native libraries.
- ARM64-only KernelPatch payload downloads are intentionally skipped for ARM32 builds.

## Blocking upstream architecture work

The pinned KernelPatch version is 0.14.0. Its published Android release contains `kpimg-android` and `kptools-android`, but does not publish ARM32 variants. The upstream kernel payload sources currently contain AArch64-specific assembly, AArch64 linker layout and AArch64 Linux headers; an x86-64 payload is also present, but there is no ARM32 kernel payload implementation.

Therefore an ARM32 APK from this branch is only a build/compatibility artifact. It must not be used to patch or flash a device. KernelPatch's ARMv7 bootstrap, cache maintenance, setjmp/longjmp, hook/trampoline implementation, linker script, kptools ELF/boot-image handling, and KPM ABI must be ported and tested before root functionality can be enabled.

## Build

```sh
./gradlew -PapatchAbi=armeabi-v7a clean assembleDebug
```

The normal build remains ARM64 by default:

```sh
./gradlew clean assembleDebug
```

## Safety rule

Do not install this experimental APK for rooting and do not flash any generated image. A successful APK build does not mean that the kernel payload supports ARM32.
