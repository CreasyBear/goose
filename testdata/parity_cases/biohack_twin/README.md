# R6-01b-6b twin + journal golden fixtures

Kotlin-generated expectations for the Swift `GooseBiohack/Twin` and `GooseBiohack/Journal` ports. The generator is the JVM test
`android/biohack-core/src/test/kotlin/com/noop/biohack/TwinAndJournalGoldenFixtureTest.kt`, which runs the real `biohack-core`
sources (`twin/*`, `JournalSentenceParser`, `SailingTelemetryEngine`). Each case carries its own inputs; Swift tests only read
these files and never generate an expectation.

Regenerate (JVM only, no APK, no emulator), from `noop-android/android`:

```sh
GOOSE_WRITE_TWIN_GOLDEN=1 ./gradlew :biohack-core:test --tests '*TwinAndJournalGolden*'
```

Without the variable the same test re-derives both files and compares them with the committed ones by parsed value
(`GoldenJson.assertSameValues`), so a Kotlin change cannot leave the Swift goldens silently stale.

- Doubles are JSON numbers, or `"NaN"` / `"Infinity"` / `"-Infinity"`; `Float`s are their raw IEEE bits (`toRawBits()`).
- Parity (R6 §1.6 H7): discrete outputs exact; doubles `|Δ| < 5e-7` or relative `<= 1e-12`; `Float`s within 1 ULP (the pond
  replay and rasters are in fact bit-exact).
- Generated on JDK 21: `Instant.parse` accepts numeric offsets (JDK 12+) and regex `\b` is ASCII (JDK 19+).
- Everything is synthetic (seeded `kotlin.random.Random`, invented phrases, dates and sessions); no owner data.
