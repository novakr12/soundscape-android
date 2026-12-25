<p align="center">
  <img src="screenshots/logo.svg" width="96" alt="Soundscape for Android logo">
</p>

<h1 align="center">Soundscape for Android</h1>

Android app for [Soundscape](https://github.com/novakr12/soundscape) (requires Android 8.0+).

## Features

- **Native background playback**: ExoPlayer audio engine with gapless playback, waveform seekbar, ReplayGain, 10-band equalizer, sleep timer, visualizer, queue editing, radio, and saving queues as Navidrome playlists.
- **Offline downloads**: download albums and playlists (with optional Wi-Fi-only mode), play offline from the Downloads screen, and sync offline plays when reconnected.
- **Data saving**: optional Opus 160 or 128 on mobile data and for new downloads; Wi-Fi always plays the original.
- **Android Auto**: browse new albums, playlists, shuffle, and downloads, with voice search in the car.
- **Remote sync & lock screen**: appear in Soundscape **Devices**, hand off playback, and see and control the device you follow from the media notification and lock screen, also while the app is in the background.
- **Immersive UI & notifications**: full-screen Theater Mode, dark/light theme and system bar sync, accent-matched launcher icon, notifications (followers, releases, milestones, weekly recap, streak reminder), and in-app update checks.
- **Discord status**: optional Rich Presence via the local Discord app RPC (no Discord login needed).

Configure app options in Soundscape under **Settings → This app**, or long-press the app icon for **Settings**, **Downloads**, or **Change server**.

## Install

Download `soundscape-<version>.apk` from [Releases](https://github.com/novakr12/soundscape-android/releases) on your phone and open it to install (newer versions update in place). On first launch, enter your Soundscape server address, log in, and approve the connection.

To enable Android Auto for sideloaded installs, open Android Auto settings on your phone, tap **Version** 10 times, then enable **Unknown sources** under menu → **Developer settings**.

## Build

Requires JDK 17+ and the Android SDK (`ANDROID_HOME` or `sdk.dir` in `local.properties`):

```bash
./gradlew testDebugUnitTest lintDebug assembleDebug
```

The APK is written to `app/build/outputs/apk/debug/`.

## Releasing

Generate a signing keystore once (keep it private):

```bash
keytool -genkeypair -v -keystore soundscape-release.keystore -alias soundscape -keyalg RSA -keysize 4096 -validity 10000
```

Configure GitHub Actions repository secrets (`SOUNDSCAPE_KEYSTORE_BASE64`, `SOUNDSCAPE_KEYSTORE_PASSWORD`, `SOUNDSCAPE_KEY_ALIAS`, `SOUNDSCAPE_KEY_PASSWORD`), bump `versionCode` and `versionName` in `app/build.gradle.kts`, and push a matching `v<version>` tag to build, sign, and publish the release APK.

## License

[AGPL-3.0-or-later](LICENSE)
