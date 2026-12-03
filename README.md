<p align="center">
  <img src="docs/screenshots/goose-logo.png" width="84" alt="goose: a goose head across a full moon">
</p>

<h1 align="center">goose</h1>

<p align="center"><strong>The pharmacokinetic fork of NOOP Forge. Watch your WHOOP numbers change with what you take.</strong></p>
<p align="center">
  <a href="#download"><img src="https://img.shields.io/badge/Android%20only%20at%20this%20stage-1F6A50?style=flat-square" alt="Android only at this stage"></a>
  <br>
  <sub>Pair a strap over Bluetooth, or explore the public preview with synthetic data.</sub>
</p>

<p align="center">
  <img src="https://img.shields.io/badge/Android%20Only%20%28API%2026%2B%29-334155?style=flat-square" alt="Android Only (API 26+)">
  <img src="https://img.shields.io/badge/Local--First-1F6A50?style=flat-square" alt="Local-First">
  <img src="https://img.shields.io/badge/Zero%20Default%20Network-1F6A50?style=flat-square" alt="Zero Default Network">
  <img src="https://img.shields.io/badge/WHOOP%204.0%20%C2%B7%205.0%20%C2%B7%20MG-334155?style=flat-square" alt="WHOOP 4.0 · 5.0 · MG">
  <a href="#architecture"><img src="https://img.shields.io/badge/8%2C065%20Tests-334155?style=flat-square" alt="8,065 Tests"></a>
  <a href="#license"><img src="https://img.shields.io/badge/PolyForm%20Noncommercial%201.0.0-334155?style=flat-square" alt="PolyForm Noncommercial 1.0.0"></a>
</p>

<p align="center">
  <a href="#download">Download</a> ·
  <a href="#why-goose">Why Goose</a> ·
  <a href="#features">Features</a> ·
  <a href="#hardware-and-safety">Hardware &amp; Safety</a> ·
  <a href="#privacy">Privacy</a> ·
  <a href="#architecture">Architecture</a> ·
  <a href="#license">Attribution &amp; License</a>
</p>

<p align="center">
  <img src="docs/screenshots/goose_github_showcase.png" width="100%" alt="Goose on Android, showing Today, Sleep, Body Load, Food Logger, Training, ECG, Pocket Pond, and the landscape Daily Profile">
  <br>
  <sub>RC-H15 on Android. Every screen uses synthetic demo data.</sub>
</p>

## Download

[v0.1.0-rc-h15](https://github.com/CreasyBear/goose/releases/tag/v0.1.0-rc-h15) is the first public Android preview. Both APKs are debug builds for **64-bit ARM (`arm64-v8a`) devices running Android 8.0 or later**.

| Download | Use it for |
| --- | --- |
| [Live APK](https://github.com/CreasyBear/goose/releases/download/v0.1.0-rc-h15/goose-rc-ad96b8a-live-debug.apk) | Pair a WHOOP 4.0, 5.0, or MG and collect strap data locally. |
| [Demo APK](https://github.com/CreasyBear/goose/releases/download/v0.1.0-rc-h15/goose-rc-ad96b8a-demo-debug.apk) | Explore with synthetic data. The demo works without a strap. |
| [SHA256SUMS.txt](https://github.com/CreasyBear/goose/releases/download/v0.1.0-rc-h15/SHA256SUMS.txt) | Verify the APK against the published SHA-256 digest. |

### Verify and install

1. Download one APK and `SHA256SUMS.txt`. On macOS or Linux, open a terminal in the download folder and run the command for your APK.

   ```bash
   # Live
   grep -F 'goose-rc-ad96b8a-live-debug.apk' SHA256SUMS.txt | shasum -a 256 -c

   # Demo
   grep -F 'goose-rc-ad96b8a-demo-debug.apk' SHA256SUMS.txt | shasum -a 256 -c
   ```

   Continue when your APK shows `OK`. On Windows, run `Get-FileHash -Algorithm SHA256 .\goose-rc-ad96b8a-live-debug.apk` in PowerShell. Substitute the demo filename if you downloaded that build. Compare the result with the matching line in `SHA256SUMS.txt`.

2. Open the verified APK on your phone. If Android prompts for permission, tap **Settings** and enable **Allow from this source** for the browser or file manager that opened it. You can also find the setting under **Apps → Special app access → Install unknown apps**. The path varies by phone.
3. Return to the installer and tap **Install**. If Play Protect offers to scan the APK, run the scan. If Android blocks installation, check the reason shown and keep Play Protect enabled. After installation, you can turn **Allow from this source** off again. [Google Play Protect help](https://support.google.com/googleplay/answer/2812853/)
4. Open **goose Staging** from the app list. In the live build, grant the requested Bluetooth permissions and follow the pairing prompts. In the demo, start exploring Today.

**Overnight sync on Samsung One UI.** If the connection drops when the screen is off, open **Settings → Apps → goose Staging → Battery → Unrestricted**. Keep the silent foreground-service notification enabled so you can see when Goose is maintaining the Bluetooth connection.

## Why Goose

I wore a WHOOP for about 1,400 days. I loved what the strap could measure overnight, but the official app still left me wanting more detail for a subscription that cost me around $600 a year.

NOOP and NOOP Forge showed me that a shared, local-first core could work. With Gemini Carbon and Neon, Claude, and Codex, I built the Android app I wanted to use. Goose pairs the quiet Nordic Slate interface with cached page switches. Food and dose logging sit alongside the charts they affect, so I can see how a day fits together without opening a separate tool. [NOOP](https://github.com/ryanbr/noop) · [NOOP Forge](https://github.com/DX23876/noop_forge)

If you're coming from NOOP or trying a local WHOOP companion for the first time, the demo is the quickest way to get a feel for Goose.

## Features

### Today, sleep, and circadian rhythm

Start with the **Charge** ring, then check the nocturnal resting heart-rate nadir ring for your overnight low. The seven-night circadian midpoint corridor shows how regularly you sleep. The Physiological Deviation Radar flags changes from your own baseline, with Rest Mode one tap away.

Rotate the Daily Profile into landscape for a full-screen 24-hour chart. It hides the surrounding app controls and targets 120 frames per second on capable devices. [Daily Profile screenshot](docs/screenshots/07-landscape-profile.png)

### Dose logging and pharmacokinetics

An 8 dp luminance strip on horizontal Day and Sleep views shows estimated exposure at a glance. Open it for a vertical waterfall from **06:00 to 02:00 the next day**. Arm a logged dose, then drag its time to see how much is still estimated to be active at bedtime. Nothing changes until you tap **Save time**. Check off a stack in one tap and track inventory and reconstitution.

The **443-compound offline catalog** includes 20 modeled clinical profiles that draw on sources such as FDA DailyMed and PubChem, plus 423 CC0 1.0 dose.wiki reference entries. Model outputs are estimates for your journal. Piru inspired the vertical timeline. Goose implemented it independently through a clean-room process and includes zero Piru GPL code. [Body Load screenshot](docs/screenshots/03-pk-waterfall.png) · [PK models](docs/architecture/PK_MODELS.md)

### Full-screen nutrition logger

Search **11,842 CC0 USDA FoodData Central foods** offline. Scan a barcode or read a label with on-device optical character recognition, adjust portions with serving steppers, and watch the plate dock update your macros. Use Recents, Favorites, or Copy Yesterday to log a repeat meal.

The date-keyed undo window lasts five seconds. Undo reverses the food entry and its linked pharmacokinetic event together. [Food Logger screenshot](docs/screenshots/04-food-logger.png)

### ECG journal and vitals

Review a Poincaré (Lorenz) plot of successive R–R intervals, inspect median PQRST fiducials on the waveform, or compare two strips over time. Export a Lead I strip as an A4 PDF at **25 mm/s · 10 mm/mV** for your records. ECG views and exports are **non-diagnostic**.

SpO₂ values imported from Health Connect carry an `HC` badge so you can see where the reading came from. [ECG screenshot](docs/screenshots/06-ecg-poincare.png)

### Training, strength, and per-sport recovery

Dual-Lane Load tracks cardio and muscular work separately and gives you a daily load prescription. Import a Hevy CSV to see earned personal-record badges, estimated one-rep-max (e1RM) sparklines, and muscle freshness. Per-sport bounce-back days use two evidence tiers. With fewer than three qualifying sessions (`n < 3`), Goose shows insufficient history. [Training screenshot](docs/screenshots/05-strain-training.png)

### Silly Goose and Pocket Pond

The **Silly Goose Digital Twin** is off by default. Opt in for a dithered pixel-art companion that responds to your physiology. Long-press it to open the edge-to-edge Pocket Pond. [Pocket Pond screenshot](docs/screenshots/08-pocket-pond.png)

### Nordic Slate and Skunk Works

A write-through cache (`GooseScreenSnapshotCache`) lets page switches display the last snapshot immediately. Six Nordic Slate Glance widgets bring key readings to the home screen. Long-press the app icon for **Log Food**, **Log Dose**, **ECG**, and **Today**. Notification channels let you keep connection status visible and quiet.

## Hardware and safety

| Strap | Live preview | Health data boundaries |
| --- | --- | --- |
| **WHOOP 4.0** | Direct BLE pairing, heart rate, R–R intervals, battery, and supported history. | Optical channels are raw signals. Goose requires a calibrated source for a percentage SpO₂ reading. |
| **WHOOP 5.0** | Direct BLE pairing, heart rate, R–R intervals, battery, and supported history. | The candidate SpO₂ field stays outside the default vitals view. |
| **WHOOP MG** | Direct BLE pairing and supported history on the 5.0 family path. Clasp ECG is separately gated. | Calibrated SpO₂ is still unavailable from the MG wire decode. When available and authorised, Health Connect supplies an `HC`-badged reading. |

The BLE send policy blocks opcodes `29`, `32`, `33`, and `155–159`, along with firmware update (DFU), erase, and reset commands. The block applies even when you enable experimental features. [BLE send policy](noop-android/android/app/src/main/java/com/noop/protocol/CommandSendPolicy.kt)

### Firmware: read this before you cancel

Goose was validated end to end on a WHOOP MG running firmware **50.38.1.0**. Community captures on firmware **50.43.x** report that the strap stops releasing history and live heart rate unless a WHOOP-signed membership token is on the band. The token is reportedly valid for about 45 days after your membership lapses. Goose has not been verified on 50.43.x. [OpenStrap edge #673](https://github.com/OpenStrap/edge/issues/673) · [NOOP #2890](https://github.com/ryanbr/noop/issues/2890)

- If you are still on 50.38.x or earlier, don't open the official WHOOP app again. It can push a firmware update silently.
- Goose never sends firmware, DFU, erase, or reset commands. It can't update your strap or roll it back.

Persistent strap setting writes, history acknowledgement (ACK `23`), Clasp ECG, and Raw IMU capture are **off by default** and each requires an explicit opt-in. With history ACK off, Goose can peek at history without draining it from the strap.

## Privacy

**Zero outbound network by default.** The public RC-H15 release gate recorded `0 0 0 0` for received bytes, received packets, transmitted bytes, and transmitted packets during normal use of the rebuilt demo. It also sampled zero non-loopback sockets. [RC-H15 release](https://github.com/CreasyBear/goose/releases/tag/v0.1.0-rc-h15) · [Network gate](scripts/check)

Strap telemetry moves over Bluetooth to your phone. Goose stores core data in `noop-core.sqlite` and biohacking logs in `goose_biohack.sqlite`. USDA food search, dose.wiki reference data and PK estimates, and ECG PDF rendering all run on-device.

Health Connect sync requires your opt-in and Android permissions. The optional AI Coach uses a provider you configure with your own key or a server on your local network. Experimental self-hosted push also requires configuration. [Data system](docs/architecture/DATA_SYSTEM.md)

## Architecture

The Kotlin and Jetpack Compose app uses seven `:ble-*` modules for Bluetooth transport, link control, and offload. `:mg-core` holds MG-specific logic, `:biohack-core` contains the local biohacking engines, and `:app` owns the Android UI and services. NOOP Forge's shared SwiftCore runs on Android as `libNoopCore.so`. Kotlin calls it through the Java Native Interface (JNI) to score, analyse, and persist core data. [Gradle modules](noop-android/android/settings.gradle.kts) · [Data system](docs/architecture/DATA_SYSTEM.md)

### Build the debug APKs

Install JDK 17 or 21, Android SDK Platform 36, Android NDK r30, and the Swift 6.4.1 toolchain with its matching Swift SDK for Android. Set `ANDROID_HOME` to your Android SDK directory. The SwiftCore build script documents the native toolchain and environment overrides. [SwiftCore build script](noop-android/android/swift-core/build-swift-core.sh)

```bash
cd noop-android/android
./gradlew :app:assembleFullDebug :app:assembleDemoDebug
```

Find the APKs under `noop-android/android/app/build/outputs/apk/`. The Gradle `full` flavor is the live app.

### Verification

RC-H15 reported **8,065 JUnit cases** across 11 Gradle modules, with zero failures and six skipped donor-dependent parity tests. Run `./scripts/check unit` for the Android unit gate and `./scripts/check swift-core` for the host `NoopCoreCheck`. With the release toolchain and ARM64 Android emulator configured, `./scripts/release_rc.sh` runs the release gates and stages both APKs, checksums, and a gate receipt. [Release certification script](scripts/release_rc.sh)

## License

Goose is source-available under the **PolyForm Noncommercial License 1.0.0**. Bundled components retain their own terms. [LICENSE](LICENSE) · [NOTICE](NOTICE) · [ATTRIBUTION.md](noop-android/ATTRIBUTION.md)

- **NOOP and NOOP Forge** provided the local-first foundation and the shared SwiftCore Android uses. Both are licensed under PolyForm Noncommercial 1.0.0. [ryanbr/noop](https://github.com/ryanbr/noop) · [DX23876/noop_forge](https://github.com/DX23876/noop_forge)
- **USDA FoodData Central** supplies the bundled food and nutrient data under CC0 1.0. [USDA data terms](https://fdc.nal.usda.gov/faq/)
- **dose.wiki** supplies CC0 1.0 compound reference fields for the offline catalog. [dose.wiki reuse terms](https://dose.wiki/docs/license)
- **Piru** inspired the vertical timeline UX. Goose built its timeline and models in a clean-room implementation. [Piru](https://github.com/kageroumado/piru) · [Clean-room design decision](docs/architecture/ADR-001-clean-room-pharmacokinetics.md)

**Not affiliated with WHOOP, Inc.** Goose uses the WHOOP name to identify compatible hardware.

**Not a medical device.** ECGs, vitals, and PK estimates are non-diagnostic and for personal records. [DISCLAIMER.md](noop-android/DISCLAIMER.md)
