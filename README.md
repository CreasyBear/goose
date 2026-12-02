# Goose

**Android only at this stage.** Goose uses the shared SwiftCore from NOOP Forge.

I wore a WHOOP for about 1,400 days. I kept wondering what the strap could really do while the official app gave me less than I wanted for a subscription that felt steep. Then NOOP and NOOP Forge showed that a shared, local-first core could work. With Gemini Carbon and Neon, Claude, and Codex alongside me, I built the Android app I'd wanted to use. That's Goose.

Goose is free to sideload and runs on your phone. It is independent and is not affiliated with WHOOP Inc. Its health and pharmacokinetic views are informational only and non-diagnostic.

## Screenshots

![Goose on Android, shown with synthetic demo data](docs/screenshots/goose_github_showcase.png)

## What you can do

- **Read sleep, recovery, and strain together.** See your overnight resting heart-rate low, a seven-night sleep-midpoint corridor, and changes from your baseline on the Physiological Deviation Radar. Enable Rest Mode in one tap. Track cardio and muscular training load separately, with strength PRs, estimated one-rep max trends, and bounce-back days by sport. Open the daily profile as a full-screen landscape chart with no surrounding controls and a 120 fps design target.
- **Log a stack and follow estimated exposure.** Concept C adds an 8 dp luminance strip to the horizontal day and sleep charts. Open it for a vertical pharmacokinetic waterfall spanning 06:00 to 02:00 the next day. Arm the preview, then drag to see an estimate of bedtime clearance. Check off a stack in one tap and track inventory. The 443-compound offline catalog includes 20 modeled profiles and 423 dose.wiki reference entries. Piru inspired the interface. Goose implements it independently without GPL code.
- **Log food offline.** Search 11,842 USDA FoodData Central foods in the full-screen logger, scan a barcode or read a label with on-device OCR, and adjust portions with serving steppers. See macros in the plate dock as you go. Use Recents or copy yesterday. Undo a capture within five seconds to reverse the food log and its linked pharmacokinetic entry together.
- **Review your ECGs and see where vitals come from.** Export an A4 Lead I ECG strip at 25 mm/s and 10 mm/mV. Inspect a Poincaré plot and annotated PQRST beats, compare two recordings over time, and see when an SpO₂ reading comes from Health Connect. ECG output is for review and personal records.
- **Move between screens without waiting for a reload.** Nordic Slate and Skunk Works shape the interface. A write-through cache keeps the last view ready when you switch pages. Add one of six Nordic Slate Glance widgets or use the long-press app shortcuts. The Silly Goose Digital Twin and full-window Pocket Pond are opt-in.

## Local by default

The RC-H15 certification measured `0 0 0 0` outbound network counters during normal app use. The four BLE gates for history acknowledgements, persistent strap writes, Clasp ECG, and IMU capture start off. The Android certification reported 8,065 automated test cases across 11 Gradle modules, with zero failures and six skips.

## Sideload quick-start

1. On a 64-bit ARM device with Android 8.0 or later, download the live debug APK to pair a strap. Pick the demo debug APK to explore with synthetic data. [Goose GitHub Releases](https://github.com/CreasyBear/goose/releases)
2. Open the APK. If Android prompts you, enable **Allow from this source** for the browser or file manager you used.
3. Tap **Install**. Turn off **Allow from this source** afterward if you enabled it in step 2.
4. Open Goose. In the full app, grant the requested Bluetooth permission and follow the strap pairing prompts. The demo works without a strap.
5. On Samsung One UI, if background sync pauses, open **Settings → Apps → Goose → Battery → Unrestricted**.

## Licence and credits

Goose is source-available under the [PolyForm Noncommercial License 1.0.0](noop-android/LICENSE). See the [required notices](noop-android/NOTICE) and [component attribution](noop-android/ATTRIBUTION.md) for upstream and bundled material.

Goose derives from [ryanbr/noop](https://github.com/ryanbr/noop) and [DX23876/noop_forge](https://github.com/DX23876/noop_forge). The offline nutrition catalog includes [USDA FoodData Central](https://fdc.nal.usda.gov/faq/) data under CC0 1.0. The compound reference catalog includes [dose.wiki](https://www.dose.wiki/docs/license) data under CC0 1.0.
