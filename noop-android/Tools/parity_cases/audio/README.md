# Audio parity cases

`piezo_pcm_160.json` pins the procedural piezo synth (`GoosePiezoSynth.kt` on Android, `GooseAppState/Audio/GoosePiezoSynth.swift`
on iOS) across platforms: 8 patches x 20 param sets, Int16 sample-for-sample.

- **Kotlin is the source of truth.** `PiezoSynthParityGenTest.kt` writes the file from the live Kotlin synth and, on every run,
  recomputes all 160 cases against it (sample count, SHA-256, stored samples, then byte-identity of the whole file).
  `PiezoSynthParityTests.swift` requires the same 160/160 from the Swift port. Never Swift-generated expectations.
- **`sha256`** is lowercase hex over the raw little-endian Int16 samples, for every case. Full `pcm` arrays are stored only
  for param set 0 (`null`, the patch's own defaults) and 19 (every field set), per patch, to keep the file small.
- **Param sets** cover the 10-350 ms duration clamp from both sides, pitch scale clamps, duty, formant and gain clamps,
  peak position, and infinities (CLASSIC_HONK falls back to defaults; the other patches clamp). No NaN: Kotlin's
  `roundToInt` throws on it for every patch but CLASSIC_HONK.

Change the synth in Kotlin, then regenerate and run both suites:
`GOOSE_WRITE_AUDIO_PARITY=1 android/gradlew -p android :app:testDemoDebugUnitTest --tests 'com.noop.ui.twin.PiezoSynthParityGenTest'`.
