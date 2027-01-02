<p align="center">
  <img src="assets_src/brand/goose-logo.png" width="84" alt="goose: a goose head across a full moon">
</p>

<h1 align="center">goose</h1>

<p align="center"><strong>The pharmacokinetic fork of NOOP Forge. Watch your WHOOP numbers change with what you take and eat.</strong></p>
<p align="center">
  <a href="#download"><img src="https://img.shields.io/badge/Android%20%26%20iOS%20(v0.3.1)-1F6A50?style=flat-square" alt="Android and iOS (v0.3.1)"></a>
  <br>
  <sub>Pair a WHOOP strap directly over Bluetooth, or explore offline with the built-in Sample Data sandbox.</sub>
</p>

<p align="center">
  <img src="https://img.shields.io/badge/Android%208.0%2B%20(arm64--v8a)-334155?style=flat-square" alt="Android 8.0+ (arm64-v8a)">
  <img src="https://img.shields.io/badge/iOS%2017%2B%20(AltStore%20%2F%20SideStore)-334155?style=flat-square" alt="iOS 17+ (AltStore / SideStore)">
  <img src="https://img.shields.io/badge/Local--First-1F6A50?style=flat-square" alt="Local-First">
  <img src="https://img.shields.io/badge/Zero%20Default%20Network-1F6A50?style=flat-square" alt="Zero Default Network">
  <img src="https://img.shields.io/badge/WHOOP%204.0%20%C2%B7%205.0%20%C2%B7%20MG-334155?style=flat-square" alt="WHOOP 4.0 · 5.0 · MG">
  <a href="#verification"><img src="https://img.shields.io/badge/16%2C319%2B%20Passing%20Tests-334155?style=flat-square" alt="16,319+ Passing Tests"></a>
  <a href="#license"><img src="https://img.shields.io/badge/PolyForm%20Noncommercial%201.0.0-334155?style=flat-square" alt="PolyForm Noncommercial 1.0.0"></a>
</p>

<p align="center">
  <a href="#download">Download</a> ·
  <a href="#why-goose">Why Goose</a> ·
  <a href="#features">Features</a> ·
  <a href="#hardware-and-safety">Hardware &amp; Safety</a> ·
  <a href="#privacy">Privacy</a> ·
  <a href="#architecture">Architecture</a> ·
  <a href="#verification">Verification</a> ·
  <a href="#license">Attribution &amp; Licence</a>
</p>

## Download

[v0.3.1](https://github.com/CreasyBear/goose/releases/tag/v0.3.1) ships both **Android** (R8-minified signed Release APK for 64-bit ARM `arm64-v8a` devices running Android 8.0 / API 26 or later) and **iOS** (unsigned Release IPA for iOS 17+ via AltStore or SideStore).

| Download | Platform &amp; ID | Use it for |
| --- | --- | --- |
| [goose-0.3.1-android.apk](https://github.com/CreasyBear/goose/releases/download/v0.3.1/goose-0.3.1-android.apk) | **Android** (`io.github.creasybear.goose`) | Signed Release APK for `arm64-v8a` Android 8.0+. Installs directly over `v0.2.0` to `v0.3.0`. |
| [goose-0.3.1-ios-unsigned.ipa](https://github.com/CreasyBear/goose/releases/download/v0.3.1/goose-0.3.1-ios-unsigned.ipa) | **iOS 17+** (`io.github.creasybear.goose`) | Unsigned Release IPA for AltStore / SideStore. Keeps 1 extension (`GooseiOSWidgets.appex`, within SideStore's free 2 App ID limit). |
| [SHA256SUMS.txt](https://github.com/CreasyBear/goose/releases/download/v0.3.1/SHA256SUMS.txt) | Checksums | Verify the APK and IPA against their published SHA-256 digests. |

**AltStore / SideStore source URL (iOS):**

```text
https://raw.githubusercontent.com/CreasyBear/goose/main/altstore-source.json
```

**Sample Data sandbox (replaces the separate Demo APK):** The separate `goose Demo` APK was retired in `v0.3.0`. Both the Android and iOS apps include an isolated **in-app Sample Data sandbox** backed by a synthetic profile (`Try Sample Data` on first launch, or **More → Your data → Sample data**). Turning Sample Data on never writes to your live databases, preferences, notifications, or widgets.

### Verify downloads

Download your package (`goose-0.3.1-android.apk` or `goose-0.3.1-ios-unsigned.ipa`) alongside `SHA256SUMS.txt`.

On macOS or Linux, run:

```bash
# Android APK
grep -F 'goose-0.3.1-android.apk' SHA256SUMS.txt | shasum -a 256 -c

# iOS unsigned IPA
grep -F 'goose-0.3.1-ios-unsigned.ipa' SHA256SUMS.txt | shasum -a 256 -c
```

Continue only when the file prints `OK`. On Windows PowerShell, run:

```powershell
Get-FileHash -Algorithm SHA256 .\goose-0.3.1-android.apk
# or:
Get-FileHash -Algorithm SHA256 .\goose-0.3.1-ios-unsigned.ipa
```

and compare the hash with the matching line in `SHA256SUMS.txt`.

### Install on Android

1. Open the verified `goose-0.3.1-android.apk` on your phone. If Android prompts for permission, tap **Settings** and enable **Allow from this source** for your browser or file manager (also under **Apps → Special app access → Install unknown apps**).
2. Return to the installer and tap **Install**. If Play Protect offers to scan the APK, run the scan and keep Play Protect enabled. You can turn **Allow from this source** back off afterwards. [Google Play Protect help](https://support.google.com/googleplay/answer/2812853/)
3. Open **goose**. Pair a strap over Bluetooth, import a WHOOP/Health Connect history, or tap **Try Sample Data** to explore without a strap.

**Overnight sync on Samsung One UI.** If the connection drops when the screen is off, open **Settings → Apps → goose → Battery → Unrestricted**. Keep the silent foreground-service notification enabled so you can see when goose is maintaining the Bluetooth link.

### Install on iOS (AltStore / SideStore)

Goose for iOS ships as an **unsigned Release IPA** with no Apple Team ID and no embedded provisioning profile. AltStore or SideStore provisions your own Apple ID and re-signs both the app and its single widget extension (`GooseiOSWidgets.appex`, using 2 App IDs total, within SideStore's free Apple ID limit).

1. **Via source (recommended for updates):** Add `https://raw.githubusercontent.com/CreasyBear/goose/main/altstore-source.json` in **AltStore** or **SideStore** (**Sources → +**) and install **Goose**.
2. **Direct IPA:** Download and verify `goose-0.3.1-ios-unsigned.ipa`, then open it in AltStore or SideStore and choose **Keep App Extensions** so the Dose Widget and Live Activity remain active.
3. Open **Goose**, grant Bluetooth permission when pairing a strap (or tap **Try Sample Data** to explore safely offline).

### Upgrading (`v0.2.0` to `v0.3.0` → `v0.3.1`)

`v0.3.1` uses the exact same `io.github.creasybear.goose` package ID and v2+v3 release signing certificate (`e2261d1e9ae429f4d6f496fe4b43f5a29cad7944a62ac1f68aa76f6624d5f513`) as `v0.2.0` through `v0.3.0`. It installs directly over your existing app without requiring a manual backup and restore. Exporting a `.noopbak` backup beforehand is still good practice before any upgrade.

**Recovering a stuck `v0.3.0` WHOOP 5.0 / MG history hold:** If `v0.3.0` left your strap showing `"Part of the history did not arrive whole"`, update to `v0.3.1`, open **Strap**, tap **Clear stuck sync hold**, confirm, and tap **Sync now**. Clearing the hold removes only the stuck hold cursor and preserves all stored data.

If you are still on the older `v0.1.0-rc-h15` debug preview (**goose Staging**), export an encrypted `.noopbak` backup from goose Staging first, install `goose-0.3.1-android.apk`, restore the `.noopbak` file under **More → Backup, exports & import**, then pair your strap in goose and uninstall goose Staging so only one app talks to the strap.

## Why Goose

NOOP and NOOP Forge proved that a local-first WHOOP companion built around a shared Swift core could work without a cloud account. Goose builds on that foundation with pharmacokinetic dosing, offline food logging, causal N-of-1 analytics, and native Android and iOS clients sharing the same unified Swift core so physiology, scores, and compound curves agree across platforms. [NOOP](https://github.com/ryanbr/noop) · [NOOP Forge](https://github.com/DX23876/noop_forge)

If you want to explore the interface before pairing a strap, tap **Try Sample Data** on first launch.

## Features

Goose `v0.3.1` runs on an OLED black (`#030406`) canvas with a unified **4-tab navigation shell (`Today · Journal · Trends · More`)** plus a **Quick-Log FAB** across Android and iOS, powered by the shared Swift `GooseCore` engine.

### Today: unified 24-hour timeline &amp; live physiology

- Continuous midnight-to-midnight timeline combining heart rate, sleep, meals, workouts, and estimated pharmacokinetic dose exposure on one time axis, with synchronised cross-chart scrubbing and **What-If** dose previews.
- Recovery (Charge), Sleep, Day Strain, and daytime autonomic stress cards with 7-day baseline comparisons, Sleep Planner bed-by tiers, Smart Wake, and Rest Mode.
- **Silly Goose** lives inside Today's dial and opens the full-screen Pocket Pond on long-press.

### Journal: doses, pharmacokinetics &amp; offline food

- **Pharmacokinetic dosing:** 36-hour exposure timelines, active-now and at-bedtime estimates, schedule and vial/supply management, one-tap logging from notifications or widgets, and **15-minute undo** for deleted doses, meals, workouts, nights, naps, recordings, journal entries, and custom foods.
- **Offline compound catalogue:** **20 curated clinical PK compounds** modelled from public reference literature plus **423 CC0 1.0 dose.wiki entries** (**439** entries shown in All Compounds). PK curves are personal journal estimates, not clinical guidance. [PK models](docs/architecture/PK_MODELS.md) · [PK design decision](docs/architecture/ADR-001-clean-room-pharmacokinetics.md)
- **Offline food &amp; energy balance:** Search **11,842 CC0 USDA FoodData Central** foods and **7,140 German BLS** foods completely offline, with intake plotted against strap-measured burn and macro targets.

### Trends, diagnostics &amp; N-of-1 Lab

- Longitudinal physiology trends, dose-response and **N-of-1** experiment tracking, and workout detail with heart-rate zones, splits, and strain.
- **Opt-in Clasp ECG** capture (WHOOP MG) with a durable ECG archive, Poincaré plot, and **A4 PDF export** (`25 mm/s · 10 mm/mV`). Non-diagnostic and for personal records only.
- **Opt-in Raw IMU / Motion** capture for personal research and offline export.

### Widgets &amp; Live Activity

- **Android (5 Glance widgets):** `Noop`, `NoopCompact`, `Hr`, `Doses` (one-tap dose logging), and `Stress`.
- **iOS (1 extension, `GooseiOSWidgets.appex`):** Home/Lock Screen Dose Widget with one-tap AppIntent logging, plus Lock Screen &amp; Dynamic Island **Live Activity**.
- Compound names and amounts stay private by default on widgets and lock screens.

### Security, backup &amp; platform health integration

- **Transactional `.noopbak` encrypted backup &amp; restore:** All-or-nothing restore with integrity verification and automatic rollback on failure, plus WHOOP and Apple Health export archive import.
- **Opt-in Face ID / biometric App Lock** on-device.
- **Opt-in Apple Health (iOS) / Health Connect (Android):** Read and writeback stay off until explicitly authorised and happen strictly on-device.

## Hardware and safety

| Strap | Status in v0.3.1 | Health data boundaries |
| --- | --- | --- |
| **WHOOP 4.0** | Direct BLE pairing, live heart rate, R-R intervals, battery, and end-to-end history sync. | Optical channels are raw signals; percentage SpO₂ requires an authorised calibrated source. |
| **WHOOP 5.0** | Direct BLE pairing, live heart rate, R-R intervals, battery, and hardened Puffin `DATA_05` history sync with empty-END retransmission recovery and opt-in stuck-hold reset. | Candidate wire SpO₂ fields remain quarantined outside default vitals. |
| **WHOOP MG** | Direct BLE pairing, live heart rate, hardened Puffin `DATA_05` history sync (verified on WHOOP MG hardware including empty-END hold recovery and opt-in stuck-hold reset), plus opt-in Clasp ECG and opt-in Raw IMU capture. | Calibrated SpO₂ comes from **Health Connect / Apple Health** when authorised, not from unvalidated MG wire candidates. |

### Hard-blocked BLE opcodes &amp; opt-in gates

Both Android and iOS enforce the same single-owner BLE send policy before any frame can reach Bluetooth:

- **Unconditionally blocked opcodes** (`25`, `29`, `32`, `33`, `36` to `38`, `45`, `83`, `99`, `142` to `144`, `155` to `159`): force-trim, reboot, power-cycle, set-read-pointer, firmware load / DFU, fuel-gauge reset, and undocumented opcodes `155` to `159` are hard-blocked even when experimental toggles are enabled. [Android send policy](noop-android/android/app/src/main/java/com/noop/protocol/CommandSendPolicy.kt) · [iOS send policy](noop-android/GooseiOS/Transport/GooseTransportAdapters.swift)
- **Off by default (explicit opt-in required):** History acknowledgement (**ACK `23`**, where with ACK off Goose peeks at history without draining it from the strap), persistent strap setting writes (`77`, `119`, `120`, `140`), **Clasp ECG**, and **Raw IMU** capture all ship disabled and require explicit confirmation.

### Firmware `50.43.x` warning: read before opening the official app

Goose is developed and tested on WHOOP MG firmware **`50.38.1.0`** / **`50.39.1.0`**. Community reports on firmware **`50.43.x`** indicate that the strap restricts history and live heart rate unless a WHOOP-signed membership token is present on the band. Goose has **not** been verified on `50.43.x`. [OpenStrap edge #673](https://github.com/OpenStrap/edge/issues/673) · [NOOP #2890](https://github.com/ryanbr/noop/issues/2890)

- If your strap is on **`50.38.x` or earlier**, **do not open the official WHOOP app**, as it can push a firmware update silently.
- Goose never sends firmware, DFU, erase, or reset commands. It cannot update your strap or roll firmware back.

## Privacy

- **Zero outbound network by default.** No accounts, no telemetry, no crash reporters, no update checks, and no cloud sync. The dual-observer release gate recorded `0 0 0 0` (`0` received bytes, `0` received packets, `0` transmitted bytes, `0` transmitted packets) and `0` non-loopback `/proc/net` sockets across first-run onboarding, the Sample Data sandbox, and all four main tabs (`Today · Journal · Trends · More`), while a `192.0.2.1` negative-control probe moved the same counters `0 0 0 0 -> 0 0 1440 24`.
- **All storage stays on-device.** Strap telemetry moves directly from strap to phone over Bluetooth and is stored locally in SQLite (`noop-core.sqlite` and `goose_biohack.sqlite`). Food search (USDA + BLS), compound reference lookups, pharmacokinetic modelling, and ECG PDF rendering all run offline on your phone.
- **No cloud backups.** Android release builds set `allowBackup="false"` and `fullBackupContent="false"`; use local encrypted `.noopbak` exports instead.
- **Optional integrations require explicit opt-in:** Apple Health / Health Connect, optional local-network or bring-your-own-key AI Coach, and experimental self-hosted push are all off by default. [Data system](docs/architecture/DATA_SYSTEM.md)

## Architecture

Goose shares one unified Swift core across Android and iOS:

- **Shared Swift Core (`noop-android/Packages/`):** `WhoopProtocol`, `WhoopStore`, `StrandAnalytics`, `StrandCore`, `StrandImport`, `GooseBiohack`, `GooseAppState`, `GoosePresentation`, and `NoopCoreJNI`.
- **Android (`noop-android/android/`, 16 Gradle modules):** Kotlin + Jetpack Compose + Glance app (`:app`, `:biohack-core`, `:mg-core`, seven `:ble-*` modules, `:readmodel`, `:design`, `:core-bridge`, `:data`, `:ui`, `:screen-probe`) calling the compiled Swift core (`libgoose_core.so`) over JNI. [Gradle modules](noop-android/android/settings.gradle.kts) · [SwiftCore build script](noop-android/android/swift-core/build-swift-core.sh)
- **iOS (`noop-android/GooseiOS*/`):** Native SwiftUI app (`GooseiOS`), shared helpers (`GooseiOSShared`), and one widget/Live Activity extension (`GooseiOSWidgets`), generated from [GooseiOS.yml](noop-android/GooseiOS.yml) and packaged unsigned by [ios_package_unsigned.sh](scripts/ios_package_unsigned.sh).
- **Architecture docs:** [Data system](docs/architecture/DATA_SYSTEM.md) · [Design](docs/architecture/DESIGN.md) · [PK models](docs/architecture/PK_MODELS.md)

### Building from source

**Android:** Install JDK 17 or 21, Android SDK Platform 36, Android NDK r30, and Swift 6.4.1 with the matching Swift SDK for Android (`ANDROID_HOME` set). See [build-swift-core.sh](noop-android/android/swift-core/build-swift-core.sh) for toolchain overrides.

```bash
cd noop-android/android
./gradlew :app:assembleFullDebug
```

**iOS:** On macOS with Xcode and XcodeGen installed:

```bash
cd noop-android && xcodegen generate --spec GooseiOS.yml
cd .. && scripts/ios_package_unsigned.sh /tmp/goose-ios-out
```

## Verification

Goose `v0.3.1` (Build 12) builds on the `v0.3.0` certification baseline (**16,319+ passing unit tests**, **61/61** host core parity checks, and **1,000/1,000** biohack parity traces) with full cross-platform verification of WHOOP 5.0 / MG sync hold recovery, atomic SQLite durability transactions, and clean release packaging:

- **Static &amp; distribution guards (`./scripts/check`):** Provenance integrity (`scripts/sync_provenance.py --check` across all 3 vendored trees), iOS source guard (`tools/perf/ios_source_guard.py`: `0` violations, `96/96` self-tests), distribution &amp; AltStore self-tests (`./scripts/check distribution`: `test_export_and_altstore.py` and `test_ios_ci_scripts.py`), licence &amp; FTO checks, public export leak gate (`scripts/export_public.sh`), and binary path-hygiene scan (`0` local `/Users/` home or workspace paths across all `1,525` Android APK entries and `102` iOS IPA entries).
- **Shared Swift Core (`swift test` and `./scripts/check swift-core`):** Targeted Build 12 history durability, hold-recovery, range-fencing, and transaction-isolation suites (**95/95** passed, `0` failed) plus `StrandCoreTests` (**662** passed, `0` failed), building on `NoopCoreCheck` (`61/61` passed), the `1,000/1,000`-trace Kotlin-to-Swift biohack parity pack (`0` mismatches), and **7,673+** passing SwiftPM tests.
- **Android (Gradle unit suites, `OneWriterForABlockTest` JNI, R8 smoke &amp; hardware verification):** **111/111** passing BLE module tests (`:ble-clock`, `:ble-gatt`, `:ble-os`, `:ble-link`, `:ble-native`, `:ble-offload`, `:ble-control`), **42/42** `:mg-core` tests, **302/302** `:app` BLE/storage/policy tests across both `FullDebug` and `DemoDebug`, **8/8 passing** `OneWriterForABlockTest` native SQLite JNI tests on ARM64 Android 15 against the 8-symbol `libgoose_core.so`, R8 release cold-launch smoke (`0` crashes), 16 KB ELF LOAD alignment on `libgoose_core.so` and `libsqlite3.so`, and end-to-end hardware verification on Samsung + WHOOP MG.
- **iOS (`GooseiOSTests` strict concurrency &amp; `scripts/ios_package_unsigned.sh`):** **26/26** passing `StrapHistoryAckDrainContractTests` and `LiveWaitingTests` Simulator tests under `SWIFT_STRICT_CONCURRENCY=complete` (building on **983+** passing `GooseiOSTests`) and Release unsigned IPA verification (`adhoc`, `TeamIdentifier=not set`, `0` provisioning profiles, `0` `get-task-allow`, HealthKit + App Group entitlements intact, lowercase SideStore identifiers).

Published binary sizes and SHA-256 digests are listed alongside the release assets in the [v0.3.1 GitHub Release](https://github.com/CreasyBear/goose/releases/tag/v0.3.1) and `SHA256SUMS.txt`.

## License

Goose is source-available under the **PolyForm Noncommercial License 1.0.0**. Bundled third-party components retain their own licences. [LICENSE](LICENSE) · [NOTICE](NOTICE) · [ATTRIBUTION.md](noop-android/ATTRIBUTION.md)

- **NOOP and NOOP Forge** provided the local-first foundation and shared Swift core, licensed under PolyForm Noncommercial 1.0.0 (`Copyright 2026 NoopApp`; `Copyright 2026 DX23876 (NOOP Forge)`). [ryanbr/noop](https://github.com/ryanbr/noop) · [DX23876/noop_forge](https://github.com/DX23876/noop_forge)
- **USDA FoodData Central** (CC0 1.0) and **German BLS** supply the offline food and nutrient reference databases. [USDA data terms](https://fdc.nal.usda.gov/faq/)
- **dose.wiki** supplies CC0 1.0 compound reference fields for the offline catalogue. [dose.wiki reuse terms](https://dose.wiki/docs/license)
- **Piru** inspired the vertical timeline UX; Goose contains zero Piru GPL code. [Piru](https://github.com/kageroumado/piru) · [PK design decision](docs/architecture/ADR-001-clean-room-pharmacokinetics.md)

**Not affiliated with WHOOP, Inc.** Goose uses the WHOOP name solely to identify compatible hardware.

**Not a medical device.** ECG recordings, vitals, scores, and pharmacokinetic estimates are non-diagnostic and for personal records only. [DISCLAIMER.md](noop-android/DISCLAIMER.md)
