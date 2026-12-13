# Geminid Meteor Hunter

[![CI](https://github.com/thisisankit27/Geminid/actions/workflows/ci.yml/badge.svg)](https://github.com/thisisankit27/Geminid/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/thisisankit27/Geminid)](https://github.com/thisisankit27/Geminid/releases/latest)
[![Downloads](https://img.shields.io/github/downloads/thisisankit27/Geminid/total?label=downloads&color=2ecc8f)](https://github.com/thisisankit27/Geminid/releases)

A native Android app (Kotlin, Camera2, Jetpack Compose / Material 3) that photographs the night sky unattended, all night: fully manual exposure, ISO, focus and white balance, interval shooting, a foreground service that keeps running with the screen off, thermal/battery/storage watchdogs and crash recovery.

Built and tested on a **moto g(60)** (Android 12, Snapdragon 732G); see [docs/HARDWARE_REPORT.md](docs/HARDWARE_REPORT.md) for everything measured on it. Since v1.0.1 also tested on a **moto g05** (Android 15, MediaTek Helio G81).

**Other phones:** Camera2 advertises 32 s exposures on both phones, but light only adds up proportionally to 0.68 s (g60) and 0.5 s (g05). On a phone that hasn't been measured, the app therefore stacks sub-frames of at most 0.5 s (the photo's total exposure is unchanged) and the Hardware Lab sweep can measure the real limit. Cameras without Camera2 manual sensor control are refused with a message rather than silently auto-exposed.

**Website:** [geminid.vibethroughcode.com](https://geminid.vibethroughcode.com), with the download right on the page. **Download:** the APK is also on the [latest release](https://github.com/thisisankit27/Geminid/releases/latest). Android 10 or newer.

## The one big hardware limit

Camera2 on this phone cannot take a single exposure longer than **0.68 s**. The sensor driver advertises 32 s (that's what the stock camera uses), but no Camera2 request, vendor tag or session parameter available to apps unlocks it. Above 0.68 s the frames silently come back black.

So the app builds long exposures by **stacking**: a 10 s photo is 16 back-to-back 0.625 s sub-frames from a continuous sensor stream, combined in the app with a linear tone curve. Each photo states this in the UI, in its EXIF description and in the capture log (for example, "16 × 0.625 s stacked (sum) = 10 s"). It is never presented as a single exposure.

Stack modes:

| Mode | Use |
|---|---|
| **Sum** | Same brightness as one long exposure. Night Sky / Default. |
| **Lighten** | Keeps each pixel's brightest value. A meteor stays at full brightness while sky noise doesn't build up. Best for meteors and star trails. |
| **Average** | Brightness of one sub-frame with much less noise. |

## Tonight: setting up on the terrace

1. Connect the charger. Open **Geminid Meteor Hunter**.
2. Allow camera and notifications. Tap **Allow unrestricted battery use** if the app shows it (Motorola can restrict background apps).
3. The app uses the **rear** camera, so lay the phone **screen-down** (on a soft cloth) with the back camera pointing at the sky (Gemini is in the east after dark and high overhead after midnight; meteors appear all over the sky).
4. Pick a preset. **Meteor** (10 s lighten stacks back to back, ISO 1600, 4000 K) is the best choice for catching Geminids. **Default** is 10 s, ISO 800, infinity focus, auto WB, every 12 s.
5. Focus stays at **∞**. Tap **Focus check** and look at a bright star or a distant light in the 100 % centre crop. On this lens ∞ already sits at the lens's far end.
6. White balance: Auto works. **Kelvin ~4000 K** gives consistent colour across the night under city light (better for a timelapse).
7. Set the session length (default 6 h), then press **START SHOOTING**.
8. Turn the screen off with the power button, or use **DARK SCREEN** (black at minimum brightness). Shooting continues either way.

Photos go to `Pictures/GeminidMeteorHunter/<date of the evening>/IMG_000001.jpg …`. After midnight the folder keeps the evening's date, so one night stays in one folder. Numbering continues from the highest existing number, so nothing is ever overwritten, and the app never deletes photos.

Approximate storage: 2–7 MB per JPEG, depending on how bright the scene is. The Meteor preset gives 360 photos/hour (up to ~2 GB/hour). Optional DNG adds 24 MB per photo (~8.6 GB/hour with Meteor), so turn it on only if you have the space.

**DNG files** hold the sensor's raw data from the same sub-frames: the per-pixel **maximum** in Lighten mode, or the per-pixel **mean** in Sum/Average mode. A DNG therefore has the brightness of one 0.625 s sub-frame (that is the exposure time in its metadata), with much less noise in mean mode. Its description says which combination it holds.

## What happens during the night

| Event | What the app does |
|---|---|
| Screen turns off / app in background | Keeps shooting (foreground service of type `camera` + partial wake lock). Verified on the phone; see "Test results" below. |
| Phone gets hot (thermal SEVERE or battery ≥ 45 °C) | Pauses and closes the camera, notifies you, resumes automatically once ≤ MODERATE and < 40 °C. |
| Charger unplugged | Notifies you. Stops cleanly at 15 % battery. |
| Storage < 2 GB | Warns. Below 500 MB it stops cleanly. |
| Camera error / disconnect / stall (no frames) | Drops the photo in progress, reopens the camera with back-off (2–30 s). Pauses after 5 failures in a row and notifies you. |
| A sub-frame fails | That photo is discarded and counted as failed; the next one starts. |
| Android kills the app | Nothing restarts by itself. On next launch you get **Session interrupted: Resume / Finish**. |

You can control the session from the notification too (Pause/Resume, Stop). In the app, Stop asks for confirmation.

Each session also writes `session.json` and an append-only `captures.csv` (one row per photo: time, frames, sub-exposure, the exposure/ISO/focus the camera reported, noise floor, save time, size) to the app's private storage:

```
adb shell run-as com.geminid.hunter ls files/sessions/
adb shell run-as com.geminid.hunter cat files/sessions/<id>/captures.csv
```

## Test results (on the moto g(60), 13 Dec 2026)

| Test | Result |
|---|---|
| **15-minute continuous run**, Default preset (10 s = 16 × 0.625 s, ISO 800, every 12 s), screen turned **off** from minute 3 | 72 photos, 0 failed, 0 sub-frames lost. Shooting continued at the same rate with the screen off and the phone dozing. Every photo's capture metadata: 0.625 s × 16, ISO 800, focus 0.22 D. Memory flat (Java heap ~86 MB), thermal status 0, battery ~31 °C. Saves 160–270 ms. Ended by itself at "Planned duration reached". |
| Interval accuracy, 10 s every 12 s | Gaps of 11.875 s and 12.5 s (photos start on a 0.625 s sub-frame boundary), averaging 11.98 s with no drift over time. |
| Meteor preset, 10 s every 10 s | Back-to-back, exactly 10.00 s apart: no gaps in sky coverage. |
| Lighten + Kelvin 4000 K + DNG, ISO 1600, 5 s every 5 s | 8 photos + 8 DNGs (24 MB each), ~5 s apart, all with correct metadata. |
| Pause / Resume / Stop (app and notification), photo-limit auto-stop | Work. Stop asks for confirmation in the app. |
| Process killed mid-session | No automatic restart; next launch shows the Resume / Finish dialog. |
| EXIF | Date/time, ISO, total exposure, make/model, focal length, f-number, manual exposure/WB, "flash did not fire", orientation, and a description of the stack. |
| Timelapse export | H.264 1080×1440, 24 fps MP4 in `Movies/GeminidMeteorHunter/`, colours and orientation correct. |

Not tested: a full 6-hour night, thermal pause outdoors (the phone never got warm indoors), and the low-storage stop.

## Android and Motorola limitations, explained

- **Long exposure**: see above and the hardware report. Not fixable from an app.
- **ISO 3200**: the sensor's range is 100–1600, so 3200 isn't offered.
- **Exposure compensation**: AE compensation only acts on auto exposure, which this app never uses. The "Brightness" control is a digital gain on the finished photo and is recorded as exposure bias in EXIF.
- **Focus "infinity"**: Camera2 calibration on this lens is APPROXIMATE, and the lens reports 0.22 D as its farthest position. Requests from 0 to 0.22 D land there.
- **Camera in the background**: Android only allows it through a foreground service of type `camera` started while the app is visible. That's why START must be pressed with the app open; it can't be scheduled.
- **Doze**: doesn't start while the phone is charging. Unplugged, the partial wake lock and foreground service keep the session running, but Motorola's battery manager may still interfere unless battery use is set to "unrestricted".
- **No WorkManager**: frame timing comes from the camera's own continuous stream, not from scheduled jobs.
- **Screen brightness**: the app only dims its own window (Dark screen). It never changes system settings.

## Timelapse

At the end of a session the summary offers **Export timelapse**: an H.264 1080×1440 MP4 at 24 fps, saved to `Movies/GeminidMeteorHunter/`. It runs only when no session is active.

## Hardware Lab

Open it from *Camera hardware report → Open Hardware Lab* (not available during a session).
- **Linearity sweep**: measures the longest exposure that still collects proportionally more light, and stores it as the app's sub-exposure limit. Run this on any new phone.
- **Vendor-tag exposure probe**: tries every known vendor mechanism for long exposures and reports what the sensor actually did.

## Build and install

Requires the Android SDK (compileSdk 37) and JDK 17+. The Gradle wrapper is included.

```
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Debug builds accept test intents (ignored in release builds):

```
adb shell am start -n com.geminid.hunter/.MainActivity \
  --es debug_settings '{"exposureSec":10,"iso":800,"intervalSec":12,"durationMin":15}' --ez debug_start true
adb shell am start -n com.geminid.hunter/.lab.LabActivity --ez autorun true --ez sweep true --ei iso 1600
```

## Continuous integration and releases

- **CI** ([ci.yml](.github/workflows/ci.yml)) runs on every push to `main` and every pull request. It builds the debug APK, runs lint (new issues fail the build; existing warnings are in `app/lint-baseline.xml`) and the unit tests, and uploads the debug APK as an artifact.
- **Release** ([release.yml](.github/workflows/release.yml)) runs when a tag `v*` is pushed. It checks that the tag matches `versionName`, builds a release APK signed with the key from the repository secrets, verifies the signature, and publishes a GitHub Release with the APK and its SHA-256. The notes come from `.github/release-notes/<tag>.md`; if that file doesn't exist, GitHub generates them.

- **Website** ([pages.yml](.github/workflows/pages.yml)) deploys `site/` (plain HTML/CSS/JS, no build step) to GitHub Pages on every push to `main` that touches it, and again after each release. It copies the latest release's APK into `site/downloads/` and writes `latest.json` (version, size, SHA-256), which the page reads, so the download button always serves the newest signed APK from the same origin.

To cut a release: bump `versionCode` and `versionName` in `app/build.gradle.kts`, add `.github/release-notes/vX.Y.Z.md`, merge, then:

```
git tag vX.Y.Z && git push origin vX.Y.Z
```

Signing uses four repository secrets: `GMH_KEYSTORE_BASE64`, `GMH_KEYSTORE_PASSWORD`, `GMH_KEY_ALIAS` and `GMH_KEY_PASSWORD`. To build a signed release locally, export `GMH_KEYSTORE_FILE` plus those three passwords/alias, then run `./gradlew assembleRelease`. Without them, the release APK is unsigned. The keystore is never committed.

## Code map

```
camera/   CameraCapabilities   runtime limits + measured limits per device
          CameraEngine         device, session, ImageReaders; separate pipeline and capture-callback threads
          RequestFactory       fully manual repeating request (AE/AF off, flash off, linear tone curve)
          FrameStacker         sum / lighten / average accumulation, sRGB encoding, previews
          WhiteBalance         Kelvin → gains + colour matrix from the sensor's DNG calibration
          VendorKeys           Qualcomm/Motorola vendor tags (used only by the Lab)
service/  SessionController    capture engine: frame assignment, scheduling, watchdogs, saving
          ShootingService      foreground service, wake lock, notifications, thermal/battery policy
session/  ShootSettings, presets, SessionRepository (session.json + captures.csv), UI state
storage/  PhotoWriter          MediaStore + EXIF + DNG
export/   TimelapseExporter    MediaCodec H.264 + MediaMuxer
lab/      Hardware Lab         exposure probe and linearity sweep
ui/       Compose UI
```
