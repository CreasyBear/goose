<p align="center">
  <img src="docs/screenshots/goose-logo.png" width="84" alt="goose: a goose head across a full moon">
</p>

<h1 align="center">goose</h1>

<p align="center"><strong>The pharmacokinetic fork of NOOP Forge. Watch your WHOOP numbers change with what you take and eat.</strong></p>
<p align="center">
  <a href="#download"><img src="https://img.shields.io/badge/Android%20only%20at%20this%20stage-1F6A50?style=flat-square" alt="Android only at this stage"></a>
  <br>
  <sub>Pair a strap over Bluetooth, or explore the demo with synthetic data.</sub>
</p>

<p align="center">
  <img src="https://img.shields.io/badge/Android%20Only%20%28API%2026%2B%29-334155?style=flat-square" alt="Android Only (API 26+)">
  <img src="https://img.shields.io/badge/Local--First-1F6A50?style=flat-square" alt="Local-First">
  <img src="https://img.shields.io/badge/Zero%20Default%20Network-1F6A50?style=flat-square" alt="Zero Default Network">
  <img src="https://img.shields.io/badge/WHOOP%204.0%20%C2%B7%205.0%20%C2%B7%20MG-334155?style=flat-square" alt="WHOOP 4.0 · 5.0 · MG">
  <a href="#verification"><img src="https://img.shields.io/badge/8%2C876%20Tests-334155?style=flat-square" alt="8,876 Tests"></a>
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
  <img src="docs/screenshots/goose_github_showcase.png" width="100%" alt="goose on Android, showing Today, Doses, Food, Sleep, Trends, and Pocket Pond">
  <br>
  <sub>goose 0.2.2 on Android. Every screen uses synthetic demo data.</sub>
</p>

### Walkthrough

https://github.com/user-attachments/assets/1db07b00-da68-4657-8850-bdb380bae96e

<sub>22-second walkthrough of Today, the pharmacokinetic waterfall, What-If dose preview, and overnight comparison. Every screen uses synthetic demo data.</sub>

## Download

[v0.2.2](https://github.com/CreasyBear/goose/releases/tag/v0.2.2) is the current signed release build. Both APKs are R8-minified release builds for **64-bit ARM (`arm64-v8a`) devices running Android 8.0 (API 26) or later**.

| Download | App | Use it for |
| --- | --- | --- |
| [goose-v0.2.2-arm64.apk](https://github.com/CreasyBear/goose/releases/download/v0.2.2/goose-v0.2.2-arm64.apk) | **goose** (`io.github.creasybear.goose`) | Pair a WHOOP 4.0, 5.0, or MG and keep your data on your phone. |
| [goose-v0.2.2-demo-arm64.apk](https://github.com/CreasyBear/goose/releases/download/v0.2.2/goose-v0.2.2-demo-arm64.apk) | **goose Demo** (`io.github.creasybear.goose.demo`) | Explore with preloaded synthetic data. No strap required. |
| [SHA256SUMS.txt](https://github.com/CreasyBear/goose/releases/download/v0.2.2/SHA256SUMS.txt) | | Verify each APK against its published SHA-256 digest. |

### Verify and install

1. Download one APK and `SHA256SUMS.txt`. On macOS or Linux, open a terminal in the download folder and run the command for your APK.

   ```bash
   # goose
   grep -F 'goose-v0.2.2-arm64.apk' SHA256SUMS.txt | shasum -a 256 -c

   # goose Demo
   grep -F 'goose-v0.2.2-demo-arm64.apk' SHA256SUMS.txt | shasum -a 256 -c
   ```

   Continue when your APK shows `OK`. On Windows, run `Get-FileHash -Algorithm SHA256 .\goose-v0.2.2-arm64.apk` in PowerShell (or `.\goose-v0.2.2-demo-arm64.apk` for the demo) and compare the result with the matching line in `SHA256SUMS.txt`.

2. Open the verified APK on your phone. If Android prompts for permission, tap **Settings** and enable **Allow from this source** for the browser or file manager that opened it. You can also find the setting under **Apps → Special app access → Install unknown apps**. The path varies by phone.
3. Return to the installer and tap **Install**. If Play Protect offers to scan the APK, run the scan. If Android blocks installation, check the reason shown and keep Play Protect enabled. After installation, you can turn **Allow from this source** off again. [Google Play Protect help](https://support.google.com/googleplay/answer/2812853/)
4. Open **goose** (or **goose Demo**) from the app list. In goose, grant the requested Bluetooth permissions and follow the pairing prompts. In the demo, start exploring Today.

**Overnight sync on Samsung One UI.** If the connection drops when the screen is off, open **Settings → Apps → goose → Battery → Unrestricted**. Keep the silent foreground-service notification enabled so you can see when goose is maintaining the Bluetooth connection.

### Upgrading from v0.2.1

v0.2.2 uses the same `io.github.creasybear.goose` package ID and signing certificate as v0.2.1, so it installs directly over v0.2.1. No backup or restore is needed.

On the first launch after updating, goose re-scores your history once with the new daily Strain recipe (`effort.curve2438.v2`), which counts waking heart rate below 50% HRR outside workouts at a 0.30 weight. Imported WHOOP rows are left untouched. Keep the app open briefly while it finishes.

### Upgrading from v0.2.0

v0.2.1 uses the same `io.github.creasybear.goose` package ID and signing certificate as v0.2.0, so it installs directly over v0.2.0. No backup or restore is needed.

On the first launch after updating, goose runs a one-time history re-score that repairs any days previously scored at 0.0 Strain. Keep the app open briefly while it finishes.

### Upgrading from v0.1.0-rc-h15 (goose Staging)

The v0.1.0-rc-h15 preview shipped as debug builds named **goose Staging**. v0.2.2 is a signed release build under a different package, `io.github.creasybear.goose`, so it installs side by side with goose Staging and does not take over its data automatically.

1. In **goose Staging**, open **Settings → Local Backup & Export → Export Local Backup (.noopbak)** and save the file.
2. Install **goose** v0.2.2, then open **Settings → Backup, exports & import → Restore encrypted local backup** and choose that `.noopbak` file. goose checks the file, restores it, and restarts.
3. Once your data shows in goose, pair your strap there and uninstall goose Staging, so only one app talks to the strap.

## Why Goose

I wore a WHOOP for about 1,400 days. I loved what the strap could measure overnight, but the official app still left me wanting more detail for a subscription that cost me around $600 a year.

NOOP and NOOP Forge showed me that a shared, local-first core could work. With Gemini Carbon and Neon, Claude, and Codex, I built the Android app I wanted to use. Food and dose logging sit alongside the charts they affect, so I can see how a day fits together without opening a separate tool. [NOOP](https://github.com/ryanbr/noop) · [NOOP Forge](https://github.com/DX23876/noop_forge)

If you're coming from NOOP or trying a local WHOOP companion for the first time, the demo is the quickest way to get a feel for goose.

## Features

goose 0.2.2 uses a Space Grotesk type system on an OLED black (`#030406`) canvas. A persistent five-door dock (**Today · Doses · Food · Trends · More**) keeps every main page one tap away.

### Today: midnight to midnight

Today runs as one continuous timeline from **12 AM to 12 AM**, with heart rate, sleep, meals, and estimated dose exposure on the same time axis. Drag a what-if dose onto the timeline to preview its estimated effect before you log it, and log a due dose with one tap. Recovery, sleep, and day strain sit underneath with changes against your prior seven days. [Today screenshot](docs/screenshots/01-today.png) · [Today timeline screenshot](docs/screenshots/07-today-timeline.png)

**Silly Goose** lives in Today's 24-hour dial and is on by default. It reacts to your physiology through the day. Long-press it to open the full-screen Pocket Pond. [Pocket Pond screenshot](docs/screenshots/08-pocket-pond.png)

### Doses and pharmacokinetics

The Doses page shows a vertical and horizontal pharmacokinetic waterfall of what is estimated to be active in you now and at bedtime, a countdown to the next due dose, and how past doses lined up with your overnight numbers. Mark a dose **Taken** from the dose notification or the home-screen widget without opening the app.

The **443-compound offline catalog** includes 20 modeled clinical profiles that draw on sources such as FDA DailyMed and PubChem, plus 423 CC0 1.0 dose.wiki reference entries. Model outputs are estimates for your journal. Piru inspired the vertical timeline UX; Goose contains zero Piru GPL code. [Doses screenshot](docs/screenshots/03-doses-pk.png) · [PK models](docs/architecture/PK_MODELS.md) · [PK design decision](docs/architecture/ADR-001-clean-room-pharmacokinetics.md)

### Food and energy balance

Search **11,842 CC0 USDA FoodData Central foods** offline. Log a meal from the **Snap · Speak · Repeat** dock: scan a barcode or read a label with on-device optical character recognition, describe it by voice, or repeat a recent meal. The energy field shows intake against the burn measured by your strap, and **Plan** sets your macro targets. [Food screenshot](docs/screenshots/04-food-logger.png)

### Sleep, recovery, and planning

The Sleep page breaks down a night by stage, need, and debt. The **Sleep Planner** offers three bed-by tiers built from your sleep need and debt, and **Smart Wake** rings inside the wake window you choose. Recovery, the Physiological Deviation view, and Rest Mode flag changes from your own baseline. [Sleep screenshot](docs/screenshots/02-sleep.png)

### Training, goals, and trends

Workout detail shows heart-rate zones, splits, and strain. Goals (**AgeLess**, **Rhythm**, and **Momentum**) and Healthspan track where you are heading. Trends and Diagnostics hold the long view, including the N-of-1 Lab and the non-diagnostic Lead I ECG journal with a Poincaré plot and an A4 PDF export at **25 mm/s · 10 mm/mV**. [Workout screenshot](docs/screenshots/05-workout-detail.png) · [Trends screenshot](docs/screenshots/06-trends.png)

### Widgets

**Seven Glance home-screen widgets** bring key readings to the home screen, including a doses widget that logs a dose in one tap. By default, compound names and amounts stay hidden on the widget, in the notification shade, and on the lock screen.

## Hardware and safety

WHOOP 4.0 syncs end to end over Bluetooth. On WHOOP 5.0 and MG, live heart rate works today, while deeper metrics and opt-in Clasp ECG capture are still experimental and maturing.

| Strap | Status in 0.2.2 | Health data boundaries |
| --- | --- | --- |
| **WHOOP 4.0** | Direct BLE pairing, heart rate, R–R intervals, battery, and history sync end to end. | Optical channels are raw signals. Goose requires a calibrated source for a percentage SpO₂ reading. |
| **WHOOP 5.0** | Direct BLE pairing and live heart rate. History and deeper metrics are experimental. | The candidate SpO₂ field stays outside the default vitals view. |
| **WHOOP MG** | Direct BLE pairing and live heart rate on the 5.0 family path. History, deeper metrics, and Clasp ECG are experimental, and Clasp ECG is separately gated. | Calibrated SpO₂ is still unavailable from the MG wire decode. When available and authorised, Health Connect supplies an `HC`-badged reading. |

The BLE send policy blocks opcodes `29`, `32`, `33`, and `155–159`, along with firmware update (DFU), erase, and reset commands. The block applies even when you enable experimental features. [BLE send policy](noop-android/android/app/src/main/java/com/noop/protocol/CommandSendPolicy.kt)

### Firmware: read this before you cancel

Goose was developed and tested on a WHOOP MG running firmware **50.38.1.0**. Community captures on firmware **50.43.x** report that the strap stops releasing history and live heart rate unless a WHOOP-signed membership token is on the band. The token is reportedly valid for about 45 days after your membership lapses. Goose has not been verified on 50.43.x. [OpenStrap edge #673](https://github.com/OpenStrap/edge/issues/673) · [NOOP #2890](https://github.com/ryanbr/noop/issues/2890)

- If you are still on 50.38.x or earlier, don't open the official WHOOP app again. It can push a firmware update silently.
- Goose never sends firmware, DFU, erase, or reset commands. It can't update your strap or roll it back.

Persistent strap setting writes, history acknowledgement (ACK `23`), Clasp ECG, and Raw IMU capture are **off by default** and each requires an explicit opt-in. With history ACK off, Goose can peek at history without draining it from the strap.

## Privacy

**Zero outbound network by default.** The v0.2.2 release gate recorded `0 0 0 0` for received bytes, received packets, transmitted bytes, and transmitted packets during normal use of the rebuilt demo. [v0.2.2 release](https://github.com/CreasyBear/goose/releases/tag/v0.2.2) · [Network gate](scripts/release_rc.sh)

Strap telemetry moves over Bluetooth to your phone. Goose stores core data in `noop-core.sqlite` and biohacking logs in `goose_biohack.sqlite`. USDA food search, dose.wiki reference data and PK estimates, and ECG PDF rendering all run on-device. The release APK disables Android cloud backup (`allowBackup=false`); use the local `.noopbak` backup instead.

Health Connect sync requires your opt-in and Android permissions. The optional AI Coach uses a provider you configure with your own key or a server on your local network. Experimental self-hosted push also requires configuration. [Data system](docs/architecture/DATA_SYSTEM.md)

## Architecture

The Kotlin and Jetpack Compose app uses seven `:ble-*` modules for Bluetooth transport, link control, and offload. `:mg-core` holds MG-specific logic, `:biohack-core` contains the local biohacking engines, and `:app` owns the Android UI and services. NOOP Forge's shared SwiftCore runs on Android as `libNoopCore.so`. Kotlin calls it through the Java Native Interface (JNI) to score, analyse, and persist core data. [Gradle modules](noop-android/android/settings.gradle.kts) · [Data system](docs/architecture/DATA_SYSTEM.md) · [Design](docs/architecture/DESIGN.md)

### Build the APKs

Install JDK 17 or 21, Android SDK Platform 36, Android NDK r30, and the Swift 6.4.1 toolchain with its matching Swift SDK for Android. Set `ANDROID_HOME` to your Android SDK directory. The SwiftCore build script documents the native toolchain and environment overrides. [SwiftCore build script](noop-android/android/swift-core/build-swift-core.sh)

```bash
cd noop-android/android
./gradlew :app:assembleFullDebug :app:assembleDemoDebug
```

Find the APKs under `noop-android/android/app/build/outputs/apk/`. The Gradle `full` flavor is the live app.

### Verification

The v0.2.2 release run reported **8,876 JUnit cases** across 11 Gradle modules (8,307 in `:app`), with zero failures. Run `./scripts/check unit` for the Android unit gate and `./scripts/check swift-core` for the host `NoopCoreCheck`. With the release toolchain and an ARM64 Android emulator configured, `./scripts/release_rc.sh --release` runs the nine release gates and stages both release APKs, checksums, and a gate receipt. [Release certification script](scripts/release_rc.sh)

## License

Goose is source-available under the **PolyForm Noncommercial License 1.0.0**. Bundled components retain their own terms. [LICENSE](LICENSE) · [NOTICE](NOTICE) · [ATTRIBUTION.md](noop-android/ATTRIBUTION.md)

- **NOOP and NOOP Forge** provided the local-first foundation and the shared SwiftCore Android uses. Both are licensed under PolyForm Noncommercial 1.0.0. [ryanbr/noop](https://github.com/ryanbr/noop) · [DX23876/noop_forge](https://github.com/DX23876/noop_forge)
- **USDA FoodData Central** supplies the bundled food and nutrient data under CC0 1.0. [USDA data terms](https://fdc.nal.usda.gov/faq/)
- **dose.wiki** supplies CC0 1.0 compound reference fields for the offline catalog. [dose.wiki reuse terms](https://dose.wiki/docs/license)
- **Piru** inspired the vertical timeline UX; Goose contains zero Piru GPL code. [Piru](https://github.com/kageroumado/piru) · [PK design decision](docs/architecture/ADR-001-clean-room-pharmacokinetics.md)

**Not affiliated with WHOOP, Inc.** Goose uses the WHOOP name to identify compatible hardware.

**Not a medical device.** ECGs, vitals, and PK estimates are non-diagnostic and for personal records. [DISCLAIMER.md](noop-android/DISCLAIMER.md)
