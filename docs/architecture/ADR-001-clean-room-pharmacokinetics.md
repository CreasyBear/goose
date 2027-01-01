# ADR-001: Clean-Room Pharmacokinetics Engine & WHOOP MG Biometric Coupling (`RC-H9`)

- **Status:** Accepted (`RC-H9`)
- **Date:** 2026-12-01
- **Target Release Train:** `RC-H9`
- **Base Commit Reference:** `origin/main @ b77b0a854a98177f09854b5d6d25048650f0a381`
- **Companion Documents:**
  - Mathematical Model Specification & Compound Ledger: [`PK_MODELS.md`](./PK_MODELS.md)
  - 3-Plane Data Architecture: [`DATA_SYSTEM.md`](./DATA_SYSTEM.md)

---

## 1. Context & Problem Statement

Goose previously implemented pharmacokinetic estimation in two minimal first-order exponential decay utilities:

1. `:biohack-core` — `com.noop.biohack.Pharmacokinetics` (`noop-android/android/biohack-core/src/main/kotlin/com/noop/biohack/Pharmacokinetics.kt`):
   - Computed single-dose decay solely as `doseMg * 0.5.pow(elapsedHours / halfLifeHours)`.
   - Stored a `timeToPeakHours` field on `CompoundPkProfile` that was unused in decay calculations — every dose jumped instantaneously from `0` to `100%` systemic load at `t = 0` (modeling an intravenous bolus rather than oral or subcutaneous absorption).
   - Assigned ungrounded plasma half-lives to homeostatic or tissue-stored supplements (`CREATINE = 3.0 h`, `MAGNESIUM_THREONATE = 6.0 h`, `OMEGA_3 = 12.0 h`), implying exponential overnight clearance where physiology is governed by muscle saturation, renal clamping, or erythrocyte membrane incorporation.
   - Evaluated caffeine bedtime risk (`assessCaffeineAtBedtime`) over only the current calendar day's doses, ignoring multi-day carry-over and multi-week accumulation.
2. `:app` — `com.noop.analytics.CaffeineDecay` (`noop-android/android/app/src/main/java/com/noop/analytics/CaffeineDecay.kt`, since removed):
   - Cross-platform Kotlin mirror of the donor's Swift `Strand/Data/CaffeineLog.swift` (not in this repository), deliberately pinned to cross-platform parity for the legacy caffeine hint contract.

### Why the Scalar Exponential Model Breaks Down

| Domain / Scenario | Legacy `0.5^(t/t½)` Behavior | Physiological Reality & Failure Mode |
|---|---|---|
| **Oral Absorption (`Tmax`)** | Instantaneous peak at `t = 0` (`C(0) = D`). | Oral caffeine (`Tmax ≈ 0.75 h`), L-theanine (`0.75 h`), nicotine pouches (`0.5 h`), and fed-state ingestion (`Tmax` shifted 1.5–2×) exhibit a rising absorption phase. Instantaneous spikes misstate acute peak timing and overestimate early elimination. |
| **Weekly SC GLP-1 / GIP Depots** | No depot compartment, no bioavailability `F`, no multi-week lookback window. | Semaglutide SC (`Tmax = 24–72 h`, `t½ ≈ 168 h`, `F = 0.89`) and Tirzepatide SC (`Tmax = 8–72 h`, `t½ ≈ 120 h`, `F = 0.80`) absorb slowly from subcutaneous tissue and accumulate for **4–5 weeks** (`R = 2.0×` for semaglutide, `1.61×` for tirzepatide) before reaching steady state, often across step-wise 4-week titrations. |
| **Alcohol (Ethanol) Elimination** | No kinetic model (`alcoholUnits` is an inert scalar on `MetabolicDayLog`). Treating it with a half-life would be pharmacologically wrong. | Hepatic alcohol dehydrogenase (ADH) saturates at very low BAC (`Km ≈ 0.009 g/dL`). Clearance is **zero-order / Michaelis-Menten** (`β ≈ 0.015 g/dL/h`, `Vmax ≈ 8.5 g/h/70 kg`), scaled by body water (`Widmark r` + weight). Half-life math cannot project an honest `"Cleared by HH:MM"` time. |
| **Multi-Compound Stacks & Unit Mixing** | `DoseEvent` hardcoded `doseMg: Double` and `residualMgAt` summed arbitrary compounds when unfiltered. | Summing `4000 IU` Vitamin D3, `500 µg` Semaglutide, and `200 mg` Caffeine in raw scalar units causes silent unit-family corruption (`IU + mg`, `µg` vs `mg`). |
| **Extended / Bimodal Formulations** | Cannot represent delayed or dual-phase release. | Extended-release melatonin (Circadin-class 2 mg) maintains a nocturnal plateau over 4–5 h despite a 45-minute plasma half-life; immediate-release Bateman decay collapses in 2 h. |
| **N-of-1 Lab Washout & Steady-State Windows** | `FrozenTrialProtocol` defaulted to a static `washoutDays = 7` regardless of compound. | 7 days is excessive for caffeine (`5.06 × t½ ≈ 1.2 d`), grossly insufficient for creatine muscle washout (`30–42 d`), and unsafe for weekly GLP-1s (`tirzepatide ≈ 26 d`, `semaglutide ≈ 37 d`), silently contaminating crossover baselines. |
| **WHOOP MG Biometric Coupling** | Meal timing linked to `computeNocturnalRhrNadirOffsetHours`, while PK curves were isolated from longitudinal RHR/HRV trends. | GLP-1 initiation and dose titrations produce well-documented resting heart rate elevations (`+1–4 bpm` trial means; `+3–8 bpm` common individual shifts) and delayed gastric emptying that shifts nocturnal RHR nadir. |

---

## 2. Architectural Decisions

### Decision 1 — Module Placement: Pure Kotlin JVM Engine in `:biohack-core`

- **Decision:** Build the entire clean-room pharmacokinetics engine, mathematical solvers, unit-family type system, cited compound parameter ledger, steady-state & forecast projectors, and N-of-1 washout advisor inside `noop-android/android/biohack-core` (`package com.noop.biohack.pk` with backward-compatible bridges in `com.noop.biohack.Pharmacokinetics`).
- **Rationale:**
  - `:biohack-core/build.gradle.kts` enforces pure JVM Kotlin (`org.jetbrains.kotlin.jvm`, Java 17, pinned `en_US` locale, zero Android/AndroidX/Compose/SQLite/`org.json` dependencies). The compiler structurally rejects platform leakage.
  - Pure deterministic math runs in **< 1 second** under `./gradlew :biohack-core:test`, enabling exhaustive numerical reference vector tests, L'Hôpital boundary tests, and monotonicity/mass-conservation property tests without Robolectric or emulator overhead.
  - Keeps `com.noop.analytics.CaffeineDecay` untouched so upstream Swift `CaffeineLog.swift` cross-platform parity tests remain byte-identical. (Both have since been removed.)
- **Consequence:** All timestamp inputs are explicit `Long` epoch-seconds (or `Double` elapsed hours) and body-profile inputs (`weightKg`, `sex`, `mealEpochsSec`) are passed in as immutable value objects — zero `Instant.now()`, `ZoneId.systemDefault()`, or `SharedPreferences` reads inside `:biohack-core`.

---

### Decision 2 — Storage Plane: Extend `goose_biohack.sqlite` (`BiohackStore`), Zero `noop-core.sqlite` Migrations

- **Decision:** Persist all extended PK dose records, recurring/titration schedules, custom user compounds, and curve-display preferences exclusively inside **`goose_biohack.sqlite`** (`com.noop.biohack.BiohackStore` / `SqliteBiohackStore`, bumping `DB_VERSION = 1 → 2` in Lane 2 with strictly additive schema migration). Make **zero** schema migrations or RPC edits to `noop-core.sqlite` (`v92-ts-source` / `libNoopCore.so`).
- **Rationale:**
  - Preserves Goose's canonical 3-Plane Data Architecture ([`DATA_SYSTEM.md`](./DATA_SYSTEM.md)): `noop-core.sqlite` remains the untouched SwiftCore wearable physiology store, while `goose_biohack.sqlite` owns biohacking stacks, doses, N-of-1 protocols, metabolic logs, sailing telemetry, and biomarkers.
  - **Automatic `.noopbak` Backup Inclusion:** `CoreBackup.stageExportSidecars` already snapshots `goose_biohack.sqlite` transactionally via `VACUUM INTO` (with API 26–29 `PRAGMA wal_checkpoint(TRUNCATE)` fallback) and restores it cleanly via `restoreSqliteSidecar`.
  - **Backward-Compatible Biohack Vault JSON Backup:** Bump `BiohackJsonCodec.BACKUP_SCHEMA_VERSION` from `1` to `2` while accepting both `schemaVersion == 1` and `schemaVersion == 2` on import so existing v1 vault exports restore losslessly.
  - **Existing Maintenance & Mac Bridge Preservation:** Keeping `dose_logs` table shape `(id, takenAt, payload)` intact and continuing to populate `doseMg` preserves Mac Bridge `bio_dose_day_mat` ingestion unmodified.
  - **P07 Main-Thread Compliance:** All `BiohackStore` reads/writes continue to run strictly inside `withContext(Dispatchers.IO)`.

---

### Decision 3 — Strict Licence Hygiene & Provenance Boundary

- **Decision:** Implement 100% clean-room textbook pharmacokinetics equations and a curated, primary-source-cited Compound Parameter Ledger in original Kotlin. Strictly prohibit copying any code, SQLite DDL, JSON/CSV rows, parameter dumps, or prose from `GPL-3.0` (`kageroumado/piru`) or `CC BY-SA` wikis.
- **Provenance Contract on Every Ledger Entry:**
  - Every `PkCompoundSpec` in `:biohack-core` carries a structured `PkProvenance` record containing:
    - `sourceTier`: `FDA_DAILYMED`, `PEER_REVIEWED_CLINICAL`, `PUBCHEM_REFERENCE`, `TEXTBOOK_PHARMACOLOGY`, `USER_CUSTOM`, or `USER_OVERRIDE`.
    - `citation`: Primary bibliographic citation (e.g., FDA DailyMed Prescribing Information §12.3, Nehlig 2018, Holford 1987).
    - `parameterRanges`: Documented population inter-individual ranges (e.g., caffeine `t½` range `2.5–10 h`, typical adult `5.5 h`) so the UI never pretends a population median is a personal laboratory measurement.
  - Zero third-party source code or database assets are vendored.

---

### Decision 4 — Epistemic Refusal Boundaries (What We Model vs. Refuse to Fabricate)

Goose's engineering identity is **physiological honesty**. We enforce a hard boundary between **quantitative modeling** and **explicit epistemic refusal**:

#### A. What We Model Quantitatively (Grounded First-Principles Equations)
1. **1-Compartment Oral / Subcutaneous Bateman Model** (absorption rate `ka` solved from `(Tmax, t½)`, elimination `ke = ln(2)/t½`, bioavailability `F`, L'Hôpital singular guard `|ka - ke| < 1e-6`, both `A_central(t)` active systemic pool and `A_total(t)` depot+central total remaining).
2. **Linear Multi-Dose Superposition & Steady-State Accumulation** over arbitrary historical horizons (up to 90–180 days for weekly GLP-1s), including accumulation factor `R = 1/(1 - e^(-ke*τ))`, steady-state peak/trough, titration step transitions, and time to 90% / 95% / 97% steady state.
3. **Zero-Order & Michaelis-Menten Saturable Elimination (Ethanol)** using Widmark body-water distribution (`weightKg`, `sex`) and capacity-limited hepatic ADH clearance (`β = 0.015 g/dL/h` conservative zero-order + Holford Michaelis-Menten `Vmax = 8.5 g/h/70 kg, Km = 0.009 g/dL`), outputting `"Cleared by HH:MM"` using conservative `max(Widmark, MM)` with **no half-life**.
4. **Extended / Bimodal Release** (`f_IR` Bateman + `f_ER` zero-order delayed infusion over `[t_lag, t_lag + T_rel]`, e.g., prolonged-release melatonin).
5. **Fed-vs-Fasted Absorption Lag** wired to `CoreFood.day(dayKey)` meal timestamps (shifting `Tmax` and `t_lag` while conserving total AUC `D·F/ke` for compounds with documented food-delay kinetics).
6. **Tissue Saturation Progress (Creatine)** modeled explicitly as a 28-day maintenance / 7-day loading intramuscular saturation accumulator with a 30–42 day depletion washout (never a 3-hour plasma decay curve).
7. **PK-Grounded Washout & Steady-State Windows** (`4.32 × t½` for 95%, exact Bateman `A_total < 3%` for washout) feeding directly into `Nof1ProtocolEngine`.

#### B. What We Explicitly Refuse to Fabricate (Typed Refusals / Qualitative Notes Only)
| Refused Claim | Why We Refuse | What Goose Shows Instead |
|---|---|---|
| **Individual CYP450 Fold-Change Multipliers** | Population CYP1A2/CYP2A6/CYP3A4 induction/inhibition spans 2–5× across genotypes and doses; multiplying a scalar creates illusory precision. | **Qualitative readout-only modifier note** attached to the compound card. Users may optionally set an explicit per-compound `USER_OVERRIDE` personal half-life, clearly tagged as personal override. |
| **Plasma Exponential Half-Life Curves for Tissue-Stored / Clamped Micronutrients** | Vitamin D3, Omega-3 EPA/DHA, Electrolytes (`Na+`), and Magnesium do not follow acute 1-compartment plasma decay. | Model returns `PkCurveResult.NonKinetic` (`halfLifeHours = null`). UI shows intake cadence, absorption window (where relevant), tissue saturation progress (Creatine), or links to `BiomarkerVault` / `SailingTelemetryEngine`. |
| **Receptor Occupancy (`Ki`, `EC50`), Brain Concentration, or Subjective Effect Scores** | Systemic amount `A_central(t)` does not map deterministically to receptor occupancy without BBB transport and tolerance state. | All Y-axis outputs are strictly **estimated bioavailable systemic load (`mg`/`µg`)**, **estimated BAC (`g/dL`)**, or **% of Peak / % of Steady State**. |
| **Diagnostic / Prescriptive Medical Dosing Advice** | Goose is an offline personal telemetry instrument, not a medical device or prescriber. | Strictly descriptive telemetry (`"Estimated systemic load"`, `"Label titration cadence"`, `"Washout <3% by YYYY-MM-DD"`). Ethanol explicitly carries *"Population estimate — not a sobriety or driving test."* |
| **Unknown-Dose Fabrication** | Preserves `CaffeineDecay` honesty contract: never invent a default mg when `doseUnknown == true`. | Flagged separately without adding fabricated mass to summed curves. |

---

### Decision 5 — WHOOP MG Biometric Coupling Architecture

Every PK output joins cleanly onto Goose's existing local telemetry planes with **zero** new SwiftCore RPCs or `noop-core.sqlite` changes:

1. **Nocturnal RHR Nadir Delay Coupling:** Pairs measured nocturnal RHR nadir offset (`<= 4.0 h` early vs `>= 4.5 h` delayed) with bedtime caffeine `A_central(bedtime)`, ethanol clearance delta relative to sleep onset, and factual GLP-1 peak-window gastric-emptying notes (`0–72 h` post-injection).
2. **30-Day / 90-Day Multi-Week Accumulation vs. WHOOP MG RHR & HRV Overlay:** Queries doses with `lookback = max(45 days, 6 × maxHalfLife)` prior to `windowStart`, aligns daily PK peak/trough/mean against `CoreRead.Metric.RestingHr` and `CoreRead.Metric.Hrv`, and quantifies pre-titration vs. post-step deltas.
3. **PK-Grounded N-of-1 Lab Washout & Steady-State Gating:** `PkEngine.adviseTrialProtocol` computes `recommendedWashoutDays` (exact Bateman `< 3%` or tissue washout) and `steadyStateRampDays` (`4.32 × t½` for 95% SS or tissue saturation days) without mutating frozen `FrozenTrialProtocol` records.
4. **Today Screen Calmness Preservation:** Stage 1 hero paint stays untouched; PK readouts live in Stage 2 rhythm text and 1-tap Layer B drill-down.

---

### Decision 6 — Locked Product & UX Design Choices

1. **Navigation Entry (Lane 3):** Keep the 4-tab dock untouched; reach `GoosePkScreen` in 1 tap from `GooseLabScreen`, `+` Quick-Log, and a hairline row in Health Monitor (`30D–90D MG OVERLAY`).
2. **Ethanol Clearance Display:** Compute both Widmark zero-order (`β = 0.015 g/dL/h`) and Holford Michaelis-Menten (`Vmax = 8.5 g/h/70 kg, Km = 0.009 g/dL`); render the smooth Michaelis-Menten curve; project `"Cleared by HH:MM"` using conservative `max(Widmark, MM)`.
3. **Caffeine Default & User Override:** Keep `t½ = 5.5 h` (`Tmax = 0.75 h`, `F = 0.99`) adult default + support explicit optional per-compound `USER_OVERRIDE` half-life (tagged clearly as personal override; never fabricated CYP fold multipliers).
4. **Multi-Compound 24h Y-Axis:** Exact units (`mg` / `µg` / `g/dL`) for 1 compound; non-stacked normalized `% of Peak` hairline overlay when 2+ compounds are viewed simultaneously.
5. **GLP-1 Titration Schedules:** Only confirmed logged doses drive historical curves; optional dashed 14-day future forecast tail (`"Projected if adherent"`) clearly separated from confirmed history.

---

## 3. Backward Compatibility & Legacy Preservation

1. **`Pharmacokinetics.kt` Public API Preservation:**
   - Existing callers (`GooseTodayScreen`, `GooseLabScreen`, `GooseTimingComponents`, `GooseJournalCheckIn`, `ConciergeCardExecutor`, `BiohackStore`, and `:app` unit tests) retain full source and behavioral compatibility on `Pharmacokinetics.assessCaffeineAtBedtime`, `classifyMealTiming`, `resolveMealTiming`, and `DoseEvent`.
   - `Pharmacokinetics.assessCaffeineAtBedtimeBateman(...)` and `com.noop.biohack.pk.PkEngine` provide the upgraded Bateman 1-compartment API with fed-lag support, depot/central split, and clearance timestamps for Lane 2/3 adoption.
   - `DoseEvent` gains strictly additive default-valued optional fields (`doseAmount`, `doseUnit`, `route`, `formulation`, `fedState`, `scheduleId`, `doseUnknown`, `note`, `overrideHalfLifeHours`) preserving all 6 original constructor parameters.
2. **Mac Bridge & `.noopbak` Preservation:**
   - `dose_logs` retains `(id, takenAt, payload)` with `doseMg` populated, keeping `tools/mac_bridge` ingestion green.

---

## 4. Risks & Mitigations

| Risk | Severity | Mitigation |
|---|---|---|
| **Numerical instability when `ka ≈ ke`** | High | Guard threshold `abs(ka - ke) < 1e-6` switches cleanly to exact L'Hôpital limit `D·F·k·t·e^(-kt)` and `D·F·(1 + kt)·e^(-kt)`; verified down to `ε = 1e-12` (`V06`). |
| **Newton-Raphson non-convergence for extreme `(Tmax, t½)`** | High | Solve in log-ratio space `u = ln(ka/ke)` using monotone `g(u) = u/(e^u - 1) - ke·Tmax` with certified bracket `[lo, hi]` and safeguarded Newton-bisection fallback (converges to `1e-12` in `<= 12` iterations for all `Tmax > 0`, including flip-flop kinetics). |
| **Truncated left-edge steady-state curve on 30d/90d charts** | Medium | Enforce `recommendedLookbackSec(maxHalfLifeHours) = ceil(max(45 days, 6 × maxHalfLife))` prior to `windowStart`. |
| **Unit confusion on microgram compounds** | High | Typed `DoseQuantity(amount, unit)` with strict `UnitFamily` (`MASS`, `VOLUME`, `ACTIVITY`). Cross-family arithmetic throws `IllegalArgumentException` (`V12`). |
| **Accidental medical-claim or CYP-multiplier fabrication** | Medium | Static epistemic guard tests scan PK sources and ledger text for prohibited claims (`PK-F09`). |

---

## 5. Summary of Architectural Invariants

1. **Zero Android/Compose/SQLite imports in `:biohack-core`** (compiler-enforced).
2. **Zero `noop-core.sqlite` SwiftCore migrations** (`v92-ts-source` byte-identical).
3. **Zero GPL-3.0 (`piru`) or CC BY-SA code/schema/data copied** (100% clean-room + primary-source cited ledger).
4. **Zero fabricated CYP multipliers, receptor occupancy, tissue-store plasma half-lives, or medical dosing prescriptions**.
5. **Zero outbound network calls** (`0 0 0 0` bytes/packets).
6. **Zero Today screen clutter**.
