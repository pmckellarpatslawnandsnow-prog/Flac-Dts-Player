# FLAC & DTS Player (Android)

A small Android music player for `.flac` and `.dts` files (also handles DTS-HD,
DTS in `.wav`/`.mka`/`.mkv`, and most other audio, since it is built on libVLC).

## Features
- Pick one or many files (Storage Access Framework, so no storage permission needed)
- "Open with…" from any file manager
- Playlist with tap-to-play and remove
- Play/pause, next/previous, seek bar
- Background playback with a notification (play/pause/next/prev)
- Pauses for calls and other apps (audio focus) and when headphones unplug
- DTS is decoded in software to stereo/PCM, so it plays on phone speakers and
  headphones without a DTS receiver

## Build option 1: Android Studio
1. Open this folder in Android Studio (Ladybug 2024.2 or newer).
2. Let Gradle sync, then **Run ▶** to a connected phone, or
   **Build › Build App Bundle(s)/APK(s) › Build APK(s)**.

## Build option 2: GitHub (no local setup)
1. Push this folder to a new GitHub repo.
2. The **Build APK** workflow runs automatically (Actions tab).
3. Download the `FlacDtsPlayer-apk` artifact, unzip, and install the APK on
   your phone (allow "install unknown apps" for your browser/file manager).

## Build option 3: command line
With the Android SDK installed and `ANDROID_HOME` set:
```
./gradlew assembleRelease
# APK: app/build/outputs/apk/release/app-release.apk
```

## Notes
- Requires Android 7.0+ (API 24).
- The APK is ~70–90 MB because libVLC bundles native decoders for 3 CPU ABIs.
  To shrink it, keep only `arm64-v8a` in `app/build.gradle.kts` (fine for
  almost every phone from the last ~8 years).
- The release build is signed with the debug key so it installs right away.
  Add your own signing config before distributing it.
- libVLC is LGPL-2.1; keep that in mind if you publish the app.
