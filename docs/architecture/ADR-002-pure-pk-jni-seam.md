# ADR-002: Single Swift Pharmacokinetics Arithmetic Owner & Pure `pk.*` JNI Seam

- **Status:** Accepted (`v0.3`)
- **Date:** 2026-12-26
- **Amends:** [`ADR-001`](./ADR-001-clean-room-pharmacokinetics.md) §2 Decision 1 (level arithmetic ownership only)
- **Companion Documents:**
  - Mathematical Model Specification & Compound Ledger: [`PK_MODELS.md`](./PK_MODELS.md)
  - 3-Plane Data Architecture: [`DATA_SYSTEM.md`](./DATA_SYSTEM.md)

---

## 1. Context

[`ADR-001`](./ADR-001-clean-room-pharmacokinetics.md) §2 Decision 1 placed both the pharmacokinetic domain types/catalogue and the numerical solvers in `:biohack-core` (`org.jetbrains.kotlin.jvm`). Once iOS and Android converged on a single shared Swift core (`GooseBiohack` and `GooseAppState`), keeping a second Kotlin copy of the solvers created cross-platform drift (for example, per-route absorption overrides compiled into the Swift catalogue, volume-dose `heldMg` handling, and lookback windows).

At the same time, six Android call sites compute levels synchronously inside Compose `remember` scopes (keystroke dose previews, timeline cutoff scrubbing, the 36-hour band, and offline sentence parsing) or inside `:biohack-core` where no Android or JNI dependency exists. Existing `biohack.*` ops cannot serve those callers: every `biohack.*` op is `suspend`, crosses `Dispatchers.IO`, acquires the `goose_biohack.sqlite` file gate, and is rightly forbidden on the main thread by `tools/perf/p07_main_thread.py`.

A pharmacokinetic level, however, is pure arithmetic over values the caller already holds in memory: doses, a compound specification, meal timestamps, body context, time zone transitions, and evaluation instants.

---

## 2. Decision

### 1. One Level Arithmetic Owner in Swift

Pharmacokinetic level, curve, clearance, steady-state, washout, dose-preview, and biometric-overlay arithmetic has **one** implementation: `GooseBiohack` / `GooseAppState` in Swift. The duplicated Kotlin arithmetic solvers in `:biohack-core` are removed.

Android reaches that single Swift implementation through two doors:

1. **Store-backed `biohack.*` ops** (off-main `suspend` callers): the core opens `goose_biohack.sqlite` under the file gate, reads persisted records, and evaluates the shared Swift functions.
2. **Pure `pk.*` calls** (`NoopCoreJNI/Sources/NoopCore/CorePk.swift` via `CoreRuntime.callPure` in `:ble-native` and `CorePk` / `:app` adapters): everything required is passed in the JSON arguments, no SQLite store or `ShadowSession` is touched, no `CoreStoreLatch` or `BiohackFileGate` lock is acquired, no ambient clock or time zone is read, and the answer returns synchronously on the calling thread.

### 2. Scope of `:biohack-core` (Amending ADR-001 Decision 1)

[`ADR-001`](./ADR-001-clean-room-pharmacokinetics.md) §2 Decision 1 remains in force for **value types, the shared compound catalogue, ethanol constants/disclaimers, overlap/reconstitution/matching utilities, and pure text parsers** in `:biohack-core`, which stays 100% pure JVM Kotlin with zero Android or JNI dependencies.

- Where a `:biohack-core` parser needs a caffeine bedtime assessment (`JournalSentenceParser`, `ConciergeIntentRouter`), it receives a required functional assessor argument with no default; `:app` injects the pure `CorePk` call, and pure-JVM parser unit tests inject deterministic stubs.
- `:app` hosts thin pure-call adapters in `com.noop.biohack.pk` and `com.noop.biohack.PkCoreAdapter` that forward to `CorePk` without changing UI package imports, and never falls back to a second Kotlin solver if the native library is unloaded (`CorePkUnavailable`).

### 3. Main-Thread Static Guard Boundary (`P07`)

`tools/perf/p07_main_thread.py` continues to forbid `CoreRuntime.call`, `SwiftCore.call`, `goose.*`, and `biohack.*` ops on `Main` / `@Composable` scopes, and explicitly permits `CoreRuntime.callPure` **only** for `pk.*` operations (flagging any non-`pk.*` op routed through `callPure` or any `pk.*` op routed through blocking `call` on main). Interactive drag paths cache pre-sampled series across the window where the caller shape permits so finger movement does not cross JNI on every step.
