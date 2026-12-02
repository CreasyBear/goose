# Goose Platform State Machine Atlas (Explicit & Surfaced Implicit Machines)

> **Audit Summary:** Across the Goose platform, Goose runs **25 tracked state machines** (`SM-01..SM-25`): **23 Explicit** typed reducers (including BLE `SM-01..SM-05`, `SM-21` CompanionDeviceManager association & presence, `SM-22` Peek vs Opt-In ACK 23 Durability-First Chunk Commit & Offload Ledger, `SM-23` IMU producer & verified stop, `SM-24` high-rate session coverage, `SM-25` pure-JVM Silly Goose Digital Twin physiological state machine, Core-6 `SM-16` Sleep, `SM-17` Recovery + Fever, `SM-18` Strain/Workouts & Daytime Stress, `SM-19` Trends & Health Monitor, `SM-20` Daily Journal & Impact, plus `SM-06` native Strap Hub backup-first merge) and **2 Medium-Risk** storage/reconciliation flows (`SM-07`, `SM-08`). **Zero Core-6 Forge/Classic bounces remain (`SM-14`).**

---

## 1. Master State Machine Risk & Hardening Table

| ID | Domain | State Machine | Classification | Hardening Priority | Primary Source |
|---|---|---|---|---|---|
| **`SM-01`** | `D0` | BLE Link Lifecycle (Wired into `WhoopBleClient`) | **EXPLICIT** | `P2` Maintain (wired!) | [`LinkStateMachine.kt`](../../noop-android/android/ble-link/src/main/java/com/noop/ble/LinkStateMachine.kt) |
| **`SM-02`** | `D0` | BLE Probe Mutual Exclusion & Write-Arming Gate | **EXPLICIT** | `P2` Maintain (resolved!) | [`BleProbeStateMachine.kt`](../../noop-android/android/app/src/main/java/com/noop/ble/BleProbeStateMachine.kt) |
| **`SM-03`** | `D0` | History Offload, Drain Lease & ACK 23 Durability | **EXPLICIT** | `P2` Maintain (resolved!) | [`OffloadStateMachine.kt`](../../noop-android/android/ble-offload/src/main/java/com/noop/ble/OffloadStateMachine.kt) |
| **`SM-04`** | `D0` | Foreground Service & BT Radio Lifecycle | **EXPLICIT** | `P2` Maintain (resolved!) | [`ConnectionServiceStateMachine.kt`](../../noop-android/android/ble-control/src/main/java/com/noop/ble/ConnectionServiceStateMachine.kt) |
| **`SM-05`** | `D0` | R-R Unit Settlement & Firmware Capability Gate | **EXPLICIT** | `P2` Run on live MG capture | [`RrUnitVerifier.kt`](../../noop-android/android/app/src/main/java/com/noop/ble/ledger/RrUnitVerifier.kt) |
| **`SM-06`** | `D1` | Single-WHOOP Device Fold (Backup-First) | **EXPLICIT** | `P2` Maintain | [`WhoopMergeRunner.kt`](../../noop-android/android/app/src/main/java/com/noop/ui/WhoopMergeRunner.kt) |
| **`SM-07`** | `D1` | RawOutbox WAL Durability & Bundle Round-Trip | **IMPLICIT (MEDIUM)** | `P2` Maintain | [`RawOutbox.kt`](../../noop-android/android/app/src/main/java/com/noop/data/raw/RawOutbox.kt) |
| **`SM-08`** | `D1` | Multi-Source Provenance & History Reconciliation | **IMPLICIT (MEDIUM)** | `P1` Formalize conflict policy | [`GooseUi.kt`](../../noop-android/android/app/src/main/java/com/noop/ui/goose/GooseUi.kt) |
| **`SM-09`** | `D2` | Recovery / Charge Causal Scoring, Provenance & Shadow Challengers | **EXPLICIT** | `P2` Keep Swift/Kotlin parity | [`ChargeModel.swift`](../../noop-android/Packages/StrandAnalytics/Sources/StrandAnalytics/ChargeModel.swift) |
| **`SM-10`** | `D2` | Sleep Staging Provenance, Abstention, Binary Naps & Immutable Edit Guard | **EXPLICIT** | `P2` Real MG night benchmark | [`SleepProvenance.swift`](../../noop-android/Packages/StrandAnalytics/Sources/StrandAnalytics/SleepProvenance.swift) |
| **`SM-11`** | `D3` | MG ECG Stitch, Filter, SQI & Clinical Export | **EXPLICIT** | `P1` Wire live MG BLE capture | [`MgEcgPipeline.kt`](../../noop-android/android/app/src/main/java/com/noop/vitals/MgEcgPipeline.kt) |
| **`SM-12`** | `D3` | SpO₂ Honesty & Directional Vitals Gate | **EXPLICIT** | `P2` Test live MG `v18Aux` | [`Spo2HonestyGuard.kt`](../../noop-android/android/app/src/main/java/com/noop/vitals/Spo2HonestyGuard.kt) |
| **`SM-13`** | `D4` | N-of-1 Weaponized-Curiosity Protocol Lifecycle | **EXPLICIT** | `P2` Live owner trials | [`Nof1ProtocolEngine.kt`](../../noop-android/android/biohack-core/src/main/kotlin/com/noop/biohack/Nof1ProtocolEngine.kt) |
| **`SM-14`** | `D5` | Goose Navigation Shell (Zero Core-6 Forge Bounces) & Quarantine | **EXPLICIT** | `P2` Maintain (guard-tested!) | [`GooseRoot.kt`](../../noop-android/android/app/src/main/java/com/noop/ui/goose/GooseRoot.kt) |
| **`SM-15`** | `D5` | Crash-Loop Safe Mode & Daily Maintenance Lifecycle | **EXPLICIT** | `P2` Maintain | [`CrashLoopGuard.kt`](../../noop-android/android/app/src/main/java/com/noop/stability/CrashLoopGuard.kt) |
| **`SM-16`** | `D2` | Sleep Settledness, Confidence/Tracks Overlay, SRI & Native Edit/Nap | **EXPLICIT** | `P2` Maintain | [`GooseCore6StateMachines.kt`](../../noop-android/android/app/src/main/java/com/noop/ui/goose/GooseCore6StateMachines.kt) |
| **`SM-17`** | `D2` | Recovery / Charge Canonical Scoring, Breakdown & Fever Rule | **EXPLICIT** | `P2` Maintain | [`GooseCore6StateMachines.kt`](../../noop-android/android/app/src/main/java/com/noop/ui/goose/GooseCore6StateMachines.kt) |
| **`SM-18`** | `D2` | Strain, Native Workouts, DST Trace Gaps & Daytime Stress Curve | **EXPLICIT** | `P2` Maintain | [`GooseCore6StateMachines.kt`](../../noop-android/android/app/src/main/java/com/noop/ui/goose/GooseCore6StateMachines.kt) |
| **`SM-19`** | `D5` | Multi-Scale Trends & Health Monitor (Directional + SpO2 + Illness) | **EXPLICIT** | `P2` Maintain | [`GooseTrendsAggregator.kt`](../../noop-android/android/app/src/main/java/com/noop/ui/goose/GooseTrendsAggregator.kt) |
| **`SM-20`** | `D4` | Daily Journal Check-In Isolation & Longitudinal Impact Ranking | **EXPLICIT** | `P2` Maintain | [`GooseCore6StateMachines.kt`](../../noop-android/android/app/src/main/java/com/noop/ui/goose/GooseCore6StateMachines.kt) |
| **`SM-21`** | `D0` | Optional CompanionDeviceManager Association & Presence Observation | **EXPLICIT** | `P2` Maintain | [`CompanionPresence.kt`](../../noop-android/android/app/src/main/java/com/noop/ble/companion/CompanionPresence.kt) |
| **`SM-22`** | `D0` | Peek vs Opt-In ACK 23 Chunk Commit, Offload Ledger & History-Served Latch | **EXPLICIT** | `P2` Maintain (W3.3) | [`CommittedChunk.kt`](../../noop-android/android/app/src/main/java/com/noop/ble/offload/CommittedChunk.kt) |
| **`SM-23`** | `D0` | IMU Producer and Verified Stop | **EXPLICIT** | `P2` Maintain | [`ImuSession.kt`](../../noop-android/android/mg-core/src/main/kotlin/com/noop/mgcore/ImuSession.kt) |
| **`SM-24`** | `D1` | High-Rate Session Coverage | **EXPLICIT** | `P2` Maintain | [`ImuSession.kt`](../../noop-android/android/mg-core/src/main/kotlin/com/noop/mgcore/ImuSession.kt) |
| **`SM-25`** | `D4` | Silly Goose Digital Twin Physiological State Machine & Schmitt Hysteresis | **EXPLICIT** | `P2` Maintain | [`GooseTwinStateMachine.kt`](../../noop-android/android/biohack-core/src/main/kotlin/com/noop/biohack/twin/GooseTwinStateMachine.kt) |

---

## 2. Critical State Machine Diagrams & Invariants

### A. Hardware & Acquisition (`D0`): `SM-01` + `SM-02` + `SM-03` + `SM-04`

#### `SM-01` — Pure BLE Link Lifecycle (`LinkStateMachine.kt`)
```mermaid
stateDiagram-v2
    [*] --> Down
    Down --> Scanning: ScanStarted
    Scanning --> Connecting: ConnectRequested
    Connecting --> ConnectedUnbonded: GattConnected
    ConnectedUnbonded --> Bonding: BondRequested
    ConnectedUnbonded --> BondedEncrypted: OsBondState(true) + EncryptedResult(ok)
    Bonding --> BondedEncrypted: OsBondState(true) + EncryptedResult(ok)
    Bonding --> Down: BondRefused
    BondedEncrypted --> Streaming: DataFlowing
    Streaming --> Degraded: DataStalled
    Degraded --> Streaming: DataFlowing
    Streaming --> Down: Disconnected
    Degraded --> Down: Disconnected
    BondedEncrypted --> Down: Disconnected
```
- **Wired & Guarded (`RC-H4`):** `LinkStateMachine` (`:ble-link`), `BleProbeStateMachine` (`SM-02`), `OffloadStateMachine` (`:ble-offload`, `SM-03`), and `ConnectionServiceStateMachine` (`:ble-control`, `SM-04`) are all wired into the dedicated `HandlerThread("goose-ble-gatt")` actor behind `WhoopBleClient.kt` (frozen at `<= 376` lines with zero mutable backing fields, enforced by `tools/perf/source_guard.py`).

#### `SM-03` — History Offload, Drain Lease & Durability-First ACK 23 (`Backfiller.kt` + `BackfillDrainGate.kt` + `SqliteRawOutbox`)
```mermaid
stateDiagram-v2
    [*] --> Idle
    Idle --> DrainLeased: BackfillTrigger + BackfillDrainGate.enqueue()
    DrainLeased --> ChunkOpen: GET_DATA_RANGE (65B)
    ChunkOpen --> RawOutboxFsync: End-of-chunk frames received
    RawOutboxFsync --> PersistStalled: fsync/write failed (NO ACK, NO CURSOR ADVANCE)
    RawOutboxFsync --> Ack23Gate: WAL synchronous=FULL + wal_checkpoint(FULL) OK
    Ack23Gate --> PeekOnlyComplete: ACK 23 OFF (local cursor only)
    Ack23Gate --> CommittedAdvance: All durability barriers pass and GATT accepts opcode 23
    CommittedAdvance --> PacingNextChunk: More chunks & PostBackfillPacing allows
    PacingNextChunk --> ChunkOpen: Next chunk request
    CommittedAdvance --> Complete: Caught up
    PersistStalled --> Idle: Reset generation lease
    PeekOnlyComplete --> Idle: Release lease
    Complete --> Idle: Release lease
```
- **Cursor split:** `last_end_seen` follows local durability for a validated END. `last_ack_sent` requires GATT stack acceptance, not queue admission or ATT completion. Legacy `strap_trim` only seeds `last_end_seen`. Peek and ACK completion have separate per-strap timestamps.

#### `SM-22` — Peek vs Opt-In ACK 23 Chunk Commit, Offload Ledger & History-Served Latch (`com.noop.ble.offload.*`)
```mermaid
stateDiagram-v2
    [*] --> AttemptOpen: beginBackfill (range_before + generation fence)
    AttemptOpen --> ChunkEvaluating: HISTORY_END (EndToken bounded by Framing.payloadLimit)
    ChunkEvaluating --> Withheld: Durability failure or invalid END token (0 cmd-23; PersistStalled)
    ChunkEvaluating --> ChunkEvaluating: Qualified shortfall within retry budget (0 cmd-23)
    ChunkEvaluating --> Committed: All 5 barriers satisfied
    Committed --> PeekRecorded: ACK 23 OFF (last_end_seen only, 0 cmd-23, no last_ack_sent)
    Committed --> AckDispatched: ACK 23 ON -> HistoryAck23.positive(CommittedChunk) -> sendHistoryAck
    AckDispatched --> AckSent: SENT (last_ack_sent + lastAckedTrim advanced)
    AckDispatched --> AckRefusedOrHeld: Gate revoked, stale attempt or transport declined
    PeekRecorded --> PostRangeProbe: End classified (history_complete | strap_ended[>=4 END repeats] | app_timeout | aborted | link_lost | no_start)
    AckSent --> PostRangeProbe: End classified
    Withheld --> PostRangeProbe: store_failure
    PostRangeProbe --> LedgerClosed: Bounded 2s GET_DATA_RANGE (range_after) + HistoryServedLatch + ExternalTrimDetector + OffloadSummary
```
- **ACK 23 boundary:** `CommittedChunk`, `WithheldChunk`, and `Ack23Payload` have private constructors and no `copy()`. The generic sender refuses opcode 23. The typed sender checks the link, attempt and consent generation before queueing and before submission. `SENT` is stack acceptance; it does not establish remote trim.
- **History-served latch:** `NO` requires three consecutive empty attempts with live HR, a known firmware and verified backlog above six pages. An aborted, failed or caught-up attempt does not qualify. Decoded history gives `YES`; firmware changes reset the evidence.

#### `SM-04` — Foreground Service & Bluetooth-Off Lifecycle (`ConnectionServiceStateMachine.kt` + `WhoopConnectionService.kt`)
```mermaid
stateDiagram-v2
    [*] --> Stopped
    Stopped --> RunningConnectedDevice: User foreground connect + bg toggle ON
    RunningConnectedDevice --> RunningConnectedDeviceAndLocation: Live workout GPS active
    RunningConnectedDeviceAndLocation --> RunningConnectedDevice: Live workout ended
    RunningConnectedDevice --> Stopped: BT ACTION_STATE_CHANGED (TURNING_OFF/OFF)
    RunningConnectedDeviceAndLocation --> Stopped: BT ACTION_STATE_CHANGED (TURNING_OFF/OFF)
    RunningConnectedDevice --> Stopped: User toggles Background OFF
```

#### `SM-21` — Optional CompanionDeviceManager Association & Presence (`CompanionPresence.kt`)
- States: `OFF` | `UNSUPPORTED` | `PENDING` | `ASSOCIATED` | `OBSERVING` | `REFUSED`.
- Default `OFF` and fail-closed: zero manager acquisition, chooser, or presence work without explicit owner opt-in; degrades cleanly to `UNSUPPORTED` on API `<= 30` or devices lacking `FEATURE_COMPANION_DEVICE_SETUP`; MAC addresses and OS exception text never enter app-owned logs.

#### `SM-23` — IMU Producer and Verified Stop (`ImuSession.kt`)
- States: `IDLE` → `ARMING` → `RECORDING` → `STOP_PENDING` → `IDLE`.
- History, ECG, native IMU sessions, and legacy captures share one mutually exclusive lease. Every owned 81/106 ON/OFF write carries its `IMU_SESSION` lease token; durable `gooseImuStopOwner` is saved before any native ON write and cleared only via `clearOwnerIfMatching` after verified OFF replies and a quiet window commit `STOP_PENDING` → `IDLE`.

---

### B. Storage, Backup & Provenance (`D1`): `SM-06` + `SM-07` + `SM-08` + `SM-24`

#### `SM-24` — High-Rate Session Coverage (`ImuSession.kt` + `ImuSidecarTest.kt`)
- States: `OPEN` → `SEALED` → `EXPORTED` → `PRUNED` (or `CORRUPT`).
- Startup recovers each session row independently: orphaned open sessions seal as partial at the last intact block (keeping corrupt tails beside the payload), unreadable headers stay `CORRUPT` until owner deletion, and pruning requires an export receipt matching the sealed payload digest.

#### `SM-06` — Single-WHOOP Backup-First Fold (`WhoopMergeRunner.kt`)
```mermaid
stateDiagram-v2
    [*] --> Idle
    Idle --> BackupStep: Core offers duplicate WHOOP entries
    BackupStep --> Failed_BACKUP: .noopbak write fails (ZERO mutations)
    BackupStep --> Working: .noopbak written -> bind keeper -> retarget live link
    Working --> Working: Fold chunk (moved += n)
    Working --> Failed_CORE: Core fold error (crash-safe at chunk boundary)
    Working --> Idle: Fold finished + reload registry
```

#### `SM-08` — Multi-Source Provenance Reconciliation (`WHOOP CSV` vs `MG Live` vs `Mac Warehouse`)
```mermaid
stateDiagram-v2
    [*] --> Empty
    Empty --> WhoopCsvImported: Import WHOOP ZIP/CSV (0-21 Strain preserved)
    Empty --> MgLiveAuthoritative: First MG Live night synced
    WhoopCsvImported --> MergedWithProvenance: MG Live days arrive (tagged MG Live; history stays WHOOP CSV Import)
    MergedWithProvenance --> MacWarehouseSynced: Export .noopbak or RawBundleExport (SHA-256) -> Mac SQLite + MCP
```

---

### C. Physiology, Sleep & Vitals Honesty (`D2` + `D3`): `SM-09` + `SM-10` + `SM-11` + `SM-12` + `SM-17`

#### `SM-10` — Sleep Staging Provenance, Abstention, Binary Naps & Immutable Edit Overlay (`SleepProvenance.swift` + `SleepStager.kt` + `SleepEditGuard.kt`)
```mermaid
stateDiagram-v2
    [*] --> WindowDetected: Sleep window detected
    WindowDetected --> StagedNight: Sufficient coverage & RR quality
    WindowDetected --> Abstained: Low coverage / off-wrist / signal loss (rendered distinct via stageUnknown)
    WindowDetected --> NapDetected: Short daytime nap
    StagedNight --> UserEditedOverlay: User trims bed/wake (stored separately)
    StagedNight --> UserDismissedSpan: User dismisses false span
    UserEditedOverlay --> UserEditedOverlay: Strap re-sync preserves user override
```

#### `SM-17` — Fever Confounder Handling & Banner Scoring (`IllnessSignalEngine.kt` + `JournalImpactEngine.kt`)
```mermaid
stateDiagram-v2
    [*] --> NormalScoring
    NormalScoring --> ScoredWithConfounderBanner: Fever / illness signal detected (daily score preserved + confounder banner shown; excluded from journal/N-of-1 attribution)
    ScoredWithConfounderBanner --> NormalScoring: Fever resolved
```

#### `SM-11` & `SM-12` — MG ECG Pipeline & SpO₂ Honesty Gate (`MgEcgPipeline.kt` + `Spo2HonestyGuard.kt`)
```mermaid
stateDiagram-v2
    [*] --> ReceivingR16R17
    ReceivingR16R17 --> PacketLossRejected: Sequence gap detected (no silent interpolation)
    ReceivingR16R17 --> FilteredDsp: 0.5-40 Hz Butterworth + 50/60 Hz notch
    FilteredDsp --> SqiFailed: Poor SNR / lead-off / baseline drift
    FilteredDsp --> SqiPassedNonDiagnostic: Pan-Tompkins QRS + HR + non-diagnostic rhythm summary
    SqiPassedNonDiagnostic --> ExportedEdfWfdb: Clinical EDF / WFDB offline export
```
- **`SM-12` SpO₂ Hard Guard:** `Spo2NightState` checks `!spo2ToggleEnabled` (`TOGGLE_OFF`) before `spo2Windows`, exposes `ageDays` on `IMPORTED_CSV_ONLY`, and blocks uncalibrated `v18AuxSample` optical ratios from emitting `spo2Pct`. Directional `VitalDirection` maps favorable HRV/RHR to `FAVORABLE` so `outOfRangeCount` counts strictly `ADVERSE`.

---

### D. Biohacking, Companion UI & Stability (`D4` + `D5`): `SM-13` + `SM-14` + `SM-15`

#### `SM-13` — N-of-1 Weaponized-Curiosity Protocol Lifecycle (`Nof1ProtocolEngine.kt`)
```mermaid
stateDiagram-v2
    [*] --> HYPOTHESIS: Draft compound, dose, timing, primary metric, H0
    HYPOTHESIS --> BASELINE_GATE: Freeze protocol (immutable)
    BASELINE_GATE --> ACTIVE_STACK: >= 7 clean baseline nights
    ACTIVE_STACK --> WASHOUT: >= 14 active nights logged
    WASHOUT --> VERDICT_AUDIT: Half-life washout complete (3d block bootstrap + 30d detrend)
    VERDICT_AUDIT --> CONFIRMED: 95% CI excludes 0 in expected direction + low confounders
    VERDICT_AUDIT --> INCONCLUSIVE: 95% CI spans 0
    VERDICT_AUDIT --> NEGATIVE: Significant adverse shift (preserved permanently)
    VERDICT_AUDIT --> CONFOUNDED: >25% confounder overlap (alcohol/fever/late meal)
```

#### `SM-14` — Goose UI Navigation & Zero Core-6 Forge Quarantine (`GooseRoot.kt`)
- **4 Calm Tabs:** `Today` | `Sleep` | `Trends` (`Trends` / `Health Monitor`) | `More` + Center `+` Quick-Action Sheet.
- **Zero Core-6 Forge/Classic Bounces (`GooseNoForgeBounceGuardTest`):** All 6 core tracker screens, breakdown sheets, sleep/nap editors, live & manual workouts, workout detail, day timeline, daytime stress, breathwork, journal, and `.noopbak` backup/merge render 100% natively inside `com.noop.ui.goose.*` with zero `ForgeTheme` or `HostedClassicSubpage` references.
- **Quarantine Boundary:** Utility panels and legacy Forge live strictly behind `com.noop.ui.GooseLegacyBridge` outside `com.noop.ui.goose`.

#### `SM-16` — Sleep Settledness, Hatched Unknown & Native Edit/Nap (`GooseCore6StateMachines.kt` + `GooseSleepScreen.kt`)
- States: `Loading` → `Settling(!sleepSettled)` | `Unworn(clean empty state)` | `Scored(hypnogram | STAGE TOTALS · WHOOP CSV)`.
- `HypnogramStage.UNKNOWN` renders as a hatched `stageUnknown` ribbon (`"UNSCORED"` on scrub; never aliased to `LIGHT`). Native Edit Sleep / Add Nap / Delete trigger `analysis.rescoreAfterEdit` and atomically bump `CoreShadow.dataRevision`.

#### `SM-18` — Strain, Native Workouts, DST Trace & Daytime Stress (`GooseWorkouts.kt` + `GooseStressBreathe.kt`)
- Native `GooseStartWorkoutSheet`, `GooseLiveWorkoutScreen` (persisted via `ActiveWorkoutStore`), `GooseManualWorkoutSheet` (optional RPE `1..10` for strength-lifting), and `GooseWorkoutDetailScreen`.
- DST-safe local day bounds (`GooseTelemetryMath.localDayBoundsEpoch`), off-wrist gap polyline breaks (`dt > 900s`), and sleep-anchored `CoreStress.day` curve with `"WORKOUT · MASKED"` shading and direct link to native `GooseBreatheScreen`.

#### `SM-20` — Daily Journal Check-In & Longitudinal Impact (`GooseActionFlows.kt` + `CoreJournal.kt`)
- Check-In writes strictly to isolated `"noop-journal"` via `CoreJournal` so `SKIP` never deletes imported WHOOP CSV entries.
- Impact evaluates `JournalImpactEngine` (detrended 30d baseline, fever exclusion, 3-day block bootstrap 95% CI, BH-FDR `q=0.10`): `min(nYes, nNo) >= 10` renders diverging bar (`ImpactRanked`, colored only when CI excludes 0); `1..9` renders silent 10-tick progress (`ImpactBuilding`).

#### `SM-15` — Crash-Loop Safe Mode & Daily Maintenance Lifecycle (`CrashLoopGuard.kt` + `GooseMaintenanceEngine.kt` + `GooseSchedulerPolicy.kt`)
```mermaid
stateDiagram-v2
    [*] --> Normal
    Normal --> Normal: CrashObserved (< 3 crashes in 60s)
    Normal --> SafeMode: CrashObserved (>= 3 crashes <= 60s)
    Normal --> Normal: MaintenanceRequested (charging daily -> prune RawOutbox/LinkLedger, WAL truncate, quick_check, sweep >7d cache)
    SafeMode --> SafeMode: MaintenanceRequested (refused; optional workers skipped)
    SafeMode --> Normal: ExitSafeMode (clear timestamps + re-arm maintenance/stale-battery/pinned widgets)
```
- **Zero-Duplication Invariants:** Extends existing `CrashCapture` (no duplicate handler), wires `SqliteRawOutbox.pruneRaw`, adds 2,000/90d retention to `LinkLedger`, silences quarantined Forge/cloud schedulers in Goose mode, and keeps `StressWidgetRefresh` active strictly when `pinnedWidgetCount > 0`.

#### `SM-25` — Silly Goose Digital Twin Physiological State Machine (`GooseTwinStateMachine.kt` + `SchmittHysteresisResolver.kt`)
```mermaid
stateDiagram-v2
    [*] --> IDLE_PERCH
    IDLE_PERCH --> OFF_WRIST: P0 wearStatus == OFF_WRIST (0 fps [ GONE HONKIN' ])
    OFF_WRIST --> IDLE_PERCH: 10s sustained optical relock or SCORED
    IDLE_PERCH --> Z4_Z5_SPRINT: P1 liveBpm >= Z4 for >= 8s or workoutZone >= 4
    Z4_Z5_SPRINT --> IDLE_PERCH: liveBpm <= Z4-6 for >= 15s & 20s dwell
    IDLE_PERCH --> BREATHWORK_FLOAT: P2 breathPacerActive or < 300s post-session
    IDLE_PERCH --> SAILING_REGATTA: P3 sailingActiveNow or verified sailing daytime
    IDLE_PERCH --> BATEMAN_WIRED_EYE: P4 night/pre-bed & max(caffNow,caffBed) >= 28 mg
    BATEMAN_WIRED_EYE --> SLEEP_LOAF: caffeine <= 22 mg (60s dwell) or morning wake
    IDLE_PERCH --> SLEEP_LOAF: P5 restMode || inSleepWindow || charge < 34% (exit >= 36%)
    IDLE_PERCH --> POST_MEAL_PECK_GULP: P6 meal < 60m (exit >= 75m & 5m dwell)
    IDLE_PERCH --> CAFFEINE_PEAK: P7 caffNow >= 85 mg (exit <= 65 mg & 30s dwell)
```
- **Pure-JVM & Anti-Flicker Invariants:** Lives 100% inside `:biohack-core` (`0` Android/Compose/SQLite/network imports). Higher priorities preempt immediately; downward relaxations respect per-state minimum dwell locks (`10s..300s`). `HONK_JUMP` overlays `750 ms` with `750 ms` refractory without disturbing underlying state or revealing an `OFF_WRIST` goose. Orthogonal confounder props stack simultaneously across 6 Chroma-Sockets + derived eye bridge (`HEAD+(1,+2)`). Persisted compactly (`~584 B` JSON) in additive `goose_twin_state` inside `goose_biohack.sqlite` (`DB_VERSION = 3` unchanged, `.noopbak` portable).
