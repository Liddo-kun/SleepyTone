<h1 align="center">SleepyTone</h1>

<p align="center">
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-MIT-green.svg" alt="License: MIT"></a>
  <a href="https://developer.android.com/"><img src="https://img.shields.io/badge/platform-Android-blue.svg" alt="Platform: Android"></a>
  <a href="https://github.com/Liddo-kun/chromatone/releases"><img src="https://img.shields.io/github/v/release/Liddo-kun/chromatone?label=release" alt="GitHub release"></a>
</p>

<p align="center">
  Ambient noise and sound mixer for sleep, focus, and relaxation.<br>
  <b>No ads. No tracking. No internet required.</b>
</p>

<p align="center">
  <img src="docs/screenshot.png" width="300"/>
</p>

---

## What is SleepyTone?

SleepyTone mixes procedural noise generators with ambient sound loops through a single audio pipeline, giving you glitch-free layering with per-source volume control.

**25 sounds to mix:**

| Noise Generators | Ambient Loops |
|---|---|
| White, Pink, Brown | Rain, Window Rain, Thunder |
| Green, Blue, Violet | Ocean, Creek, Fire |
| | Crickets, Toads, Whale (x2) |
| | Fan, AC, Airplane |
| | Cat Purring, Purring 2 |
| | 5 Hz Brainwave, LF Hum (x2) |
| | Melody |

All noise is generated on-device. Ambient loops are decoded once and cached for instant playback on subsequent launches.

---

## Features

- **Sound mixing** -- combine any number of sources with individual volume sliders; the selection is remembered, so Play starts last night's mix
- **Volume** -- sound goes out on the alarm stream; the in-app slider and the volume keys (while the app is open) control it
- **Sleep timer** -- set up to 8 hours, countdown visible in the header
- **Background playback** -- runs as a foreground service, keeps playing when you leave the app; swipe it out of recents to close it completely
- **Dark UI** -- designed for bedtime use
- **Offline** -- everything runs locally, no network calls
- **Light on the device** -- low CPU and memory use while playing, minimal battery drain (the APK is ~46 MB because the ambient loops ship inside it)

---

## Install

Download the latest APK from [Releases](https://github.com/Liddo-kun/chromatone/releases) and sideload it. Android 8.0+ (API 26) required.

## Build from source

```sh
git clone https://github.com/Liddo-kun/chromatone.git
cd chromatone
SLEEPYTONE_KEYSTORE=/path/to/release.jks SLEEPYTONE_KEY_PASSWORD=... ./gradlew assembleRelease
```

The signed APK is output to the project root as `chromatone-release.apk`. The keystore is not part of the repository; its key alias is `sleepytone`. Android only installs an update over an existing copy if both are signed with the same key, so keep the keystore somewhere safe.

---

## Privacy

- No analytics, no tracking, no network code
- No data leaves your device
- Only requires foreground-service and notification permissions
- Opted out of Android backup: a backup pass kills the app mid-playback, and the settings are trivial to redo
- Open source -- review the code anytime

---

## License

MIT License. See [LICENSE](LICENSE) for details.
