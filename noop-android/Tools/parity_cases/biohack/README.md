# R6-01b-5 unified 1,000-trace parity pack

`traces_1000.json` holds 1,000 synthetic traces and the outputs the real Kotlin `biohack-core` code computes for them. The
generator is the JVM test `android/biohack-core/src/test/kotlin/com/noop/biohack/Biohack1000TraceParityGenTest.kt` (seed
`0x60075E`). Swift recomputes every trace from its inputs with `GooseBiohack/Parity/BiohackTraceParity.swift`, run by
`GooseBiohackTests` (`Biohack1000TraceParityTests`) and by `NoopCoreCheck biohack` (`scripts/check swift-core`).

Regenerate (JVM only, no APK, no emulator), from `noop-android/android`:

```sh
GOOSE_WRITE_BIOHACK_PARITY=1 ./gradlew :biohack-core:test --tests '*Biohack1000Trace*'
```

Without the variable the same test re-derives the pack and compares it with the committed file by parsed value
(`GoldenJson.assertSameValues`), so a Kotlin engine change cannot leave the Swift side silently stale.

- Each trace: 1-40 doses over 1-21 days (all 20 catalog compounds across the pack; random routes, formulations, fed states,
  meals, units and half-life overrides), one of three zone tables (UTC, `Australia/Sydney` straddling its DST gap or overlap,
  `America/Santiago` straddling its midnight gap) exported from JDK tzdata into the header, 0-3 titration schedules with
  forecasts, and 10-120 journal days feeding Journal impact (Newey-West, moving-block bootstrap B = 200-500 or 2,000, BY),
  Welch/AR(1)-VIF/Holm, Silverman KDE (`Float`), the unlock ledger, SplitMix64 rolls, the twin state machine, Schmitt
  hysteresis and the pond engine.
- Encoding: enums are ordinals into the `enums` header (Swift maps them by name); `Float`s are raw IEEE bits; long prose is
  `[length, String.hashCode()]`; dose and meal times are minute offsets from the trace's `t0`. An engine that throws is `"ERR"`.
- Parity (R6 §1.6 H7): discrete outputs exact; doubles `|Δ| < 5e-7` or relative `<= 1e-12`; `Float`s within 1 ULP. A trace whose
  `bw` list names a section (an output within 1e-9 of a threshold) reports that section's discrete mismatches as `boundaryWatch`.
- Size budget 5 MiB; sizes skew small (u²) with every 50th trace at the maximum of each range.
- Everything is synthetic (seeded `kotlin.random.Random`); no owner data.
