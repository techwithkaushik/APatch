# APatch ARM32 APK test tool

Run this against an APK built from the `arm32-port` branch:

```sh
python3 tools/apatch_arm32_apk_check.py app/build/outputs/apk/debug/app-debug.apk
```

The checker opens the APK as a ZIP and validates, without installing or changing it:

- `lib/armeabi-v7a/libkptools.so`
- `lib/armeabi-v7a/libkpatch.so`
- `lib/armeabi-v7a/libbusybox.so`
- `lib/armeabi-v7a/libbootctl.so`
- `assets/kpimg` with `KP1158` magic and ARM32-only architecture flags

It exits non-zero and reports `NOT READY` if a required file is absent or has the wrong architecture. A structurally valid APK is not proof of a working boot-image patcher or successful root activation. Do not flash an APK-generated image until the complete ARM32 kpimg and loader path are implemented and separately validated.
