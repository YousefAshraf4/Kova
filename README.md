<p align="center"><img src="brand/kova-icon.svg" width="112" alt="Kova logo"></p>

# Kova

A video and photo compressor that runs entirely on your phone. No ads, no account, no tracking, and no internet permission.

<p align="center"><img src="docs/screens.png" alt="Kova on a phone: choosing a preset, comparing with the original, and the results" width="900"></p>

**[Download the APK](https://github.com/YousefAshraf4/Kova/releases)**. It needs Android 10 or newer on a 64-bit ARM phone.

Kova is young. It has been tried on very few phones, so please [report](https://github.com/YousefAshraf4/Kova/issues) what goes wrong.

## What it does

- **Presets for videos and photos.** Balanced makes small files quickly, Same quality aims for no visible loss, Small is for chats, and Fit to a size stays under a limit you set.
- **Compare before you save.** The original and the result play side by side with a draggable divider.
- **Trim, crop, rotate, change the speed**, split into parts, and even out the sound.
- **Keeps what the camera wrote:** place, date, camera, lens and colour profile.
- **Keeps HDR:** HLG, HDR10, HDR10+ and Dolby Vision 8, or converts it for ordinary screens.
- **Never touches the original.** Kova deletes it only when you ask, after Kova and then Android ask you to confirm.
- **Never makes a file bigger.** When nothing can be saved, it keeps the original.
- **Works with the screen off**, and can pause in the middle of a video.

Videos are written as H.264, H.265, AV1 or VP9 in MP4, MOV, MKV or WebM. Photos can be JPEG, HEIC, PNG, WebP or BMP.
Results are ordinary files that other apps can open.

## How it works

Kova doesn't use one fixed strength, because every video and photo needs a different one. It compresses a few short pieces first,
measures them, and picks the settings from that. The details and measurements are in [docs/how-it-works.md](docs/how-it-works.md).

The video engine is [FFmpeg](https://ffmpeg.org) with x264, x265, SVT-AV1 and others, compiled from source with a small patch.
See [engine/README.md](engine/README.md).

## Build it

You need JDK 21, the Android SDK (platform 36) and NDK 28.2.13676358.

1. Get the engine. Either download `kova-engine-arm64.zip` from the [releases](https://github.com/YousefAshraf4/Kova/releases) and unzip it in
   this folder, or compile it as described in [engine/README.md](engine/README.md). It belongs in
   `androidApp/src/main/jniLibs/arm64-v8a/libffmpeg.so`.
2. Build the app:

       ./gradlew :androidApp:assembleDebug

   The APK appears in `androidApp/build/outputs/apk/debug`.

For a release build, put a `keystore.properties` with `storeFile`, `storePassword`, `keyAlias` and `keyPassword` in this folder and
run `./gradlew :androidApp:assembleRelease`. An APK signed with your own key can't update one from the releases page. Uninstall that one first.

For the emulator, build the engine for `x86_64` and add `-Pabi=x86_64`.

There is also an early desktop version, which needs ffmpeg on the PATH: `./gradlew :desktopApp:run`.
It isn't packaged for Windows or macOS yet.

## Test it

    ./gradlew :core:jvmTest

These also run when they are given a folder of files:

| Variable | Folder |
|---|---|
| `KOVA_MEDIA` | made by `engine/make-test-media.sh` from any video with sound, 13 seconds or longer |
| `KOVA_MANY` | made by `engine/make-many-media.sh`, takes minutes |
| `KOVA_PHOTOS` | any photos, `engine/make-test-photos.py` makes awkward ones |

Point `KOVA_FFMPEG` at an ffmpeg built like the phone's. Don't judge picture quality on an emulator without hardware
acceleration: its simulated processor gets one of x265's routines wrong.

## Layout

| Folder | What it holds |
|---|---|
| `core` | Settings, probing, ffmpeg arguments, size maths, retries. No Android and no screens. |
| `ui` | Every screen, and the queue, in Compose Multiplatform |
| `androidApp` | Pickers, gallery, notification, and the launcher that starts ffmpeg |
| `desktopApp` | The same for a computer |
| `engine` | Scripts and the patch for ffmpeg |

A new platform implements `Platform` (in `ui`) and `Engine` (in `core`).

## Licence

Kova is free software under the [GNU General Public License, version 3](LICENSE). You may use, study, change and share it.
If you distribute it, changed or not, you must offer the source under the same licence. It comes without any warranty.

Kova builds on the work of many others. They and their licences are listed in [THIRD-PARTY.md](THIRD-PARTY.md).
