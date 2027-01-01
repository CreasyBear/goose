# Goose Platform Architecture Taxonomy — Unified UX / DX / AX Spine

> **Architectural Decision:** One canonical **6-Domain Hierarchy (`D0`–`D5`)** governs the entire ~1,680-file repository across **User Experience (UX)**, **Developer Experience (DX)**, and **Agent Experience (AX)**, backed by a machine-verified register ([`FEATURE_REGISTER.json`](./FEATURE_REGISTER.json)) and State Machine Atlas ([`STATE_MACHINES.md`](./STATE_MACHINES.md)).

---

## 1. The 6-Domain Hierarchy (One Spine for Everything)

| Domain | Name | UX Surface | DX Code Boundary | Hard AX Invariant |
|---|---|---|---|---|
| **`D0`** | **Acquisition, MG BLE & Radio Safety** | Strap Hub (`More → Strap Hub`) | `com.noop.ble`, `com.noop.ble.ledger`, `com.noop.protocol`, `Packages/WhoopProtocol` | Forbidden opcodes (`29, 32, 33, 155–159`, DFU/erase) blocked; ACK 23 OFF by default; BT-off stops FGS cleanly. |
| **`D1`** | **Storage, Lossless Raw Archive & Provenance** | Settings Import, Local Backup & Export | `com.noop.data`, `com.noop.data.raw`, `com.noop.ingest`, `Packages/WhoopStore`, `Packages/StrandImport` | `fsync`-before-ACK durability; byte-identical export round-trip; idempotent MAC/serial redaction. |
| **`D2`** | **Core Physiology & Sleep** | Today (3 rings), Sleep tab, Recovery/Strain deep dives, 24h Timeline | `com.noop.analytics`, `com.noop.sleep`, `Packages/StrandAnalytics` | Causal-only baselines (zero future leakage); abstention over hallucination; non-destructive sleep edits. |
| **`D3`** | **Health Monitor & MG Diagnostics** | `Trends → Health Monitor`, MG ECG, Live HR/Stress | `com.noop.vitals`, `GooseEcgScreen` (`ui/device/EcgArchiveScreen.kt`), `GooseEcgViewerScreen` (`ui/device/EcgViewerScreen.kt`), `GooseTrendsHealthScreen` (`ui/trends/GooseTrendsHealthScreen.kt`), `Packages/WhoopStore` | Hard guard against fabricating SpO₂ `%` from uncalibrated opticals; non-diagnostic ECG with explicit SQI. |
| **`D4`** | **Biohacking Lab, Sailing & Biomarkers** | Subtle Today pill, `Trends → Biohacking`, `More → Lab / Sailing` | `com.noop.biohack` (the former `GooseLabScreen.kt` and `GooseSailingBiomarkersScreen.kt` have been removed) | Frozen `E-ID`/`H-ID`/`T-ID` protocols; causal prior-30d detrend + 3d block-bootstrap CIs; negative results kept. |
| **`D5`** | **Companion Shell, Mac Bio-Profile & Governance** | Goose 4-tab shell, collapsible `Developer / Legacy`, Mac MCP | `com.noop.ui` (shell: `GooseRoot.kt`), `tools/bio-profile`, `tools/architecture`, `scripts/check`, `Packages/NoopLocalAccess` | `0 0 0 0` network traffic; zero personal health rows in git/GitHub/Plane-1 brain; strict licence hygiene. |

---

## 2. How This Elevates All Three Experiences Simultaneously

### A. User Experience (UX) — Progressive Disclosure Without Bloat
Every capability in [`FEATURE_REGISTER.json`](./FEATURE_REGISTER.json) carries a strict **`ux_tier`**:
1. **`PRIMARY_RING`** — Today's 3 calm WHOOP rings (`Sleep`, `Recovery`, `0–21 Strain`). Zero clutter permitted here.
2. **`CORE_TAB`** — The 4 primary bottom tabs (`Today`, `Sleep`, `Trends/Health Monitor`, `More`).
3. **`DEEP_DIVE`** — 1-tap drill-ins (`Score Breakdown`, `Edit Sleep`, `Full-Day 24h Timeline`, `MG ECG`, `Stress`).
4. **`LAB_AND_PERFORMANCE`** — Biohacking power tools (`N-of-1 Stack Lab`, `Pharmacokinetics`, `Sailing Telemetry`, `Biomarker Vault`) reachable via a single subtle Today pill or Trends/More without crowding daily recovery.
5. **`UTILITY_AND_SAFETY`** — Hardware & data sovereignty (`WHOOP MG Strap Hub`, `900-Day WHOOP Import`, `Local Backup & Export`).
6. **`MAC_LOCAL_AGENT`** — Heavy multi-year stats, holdout calibration, and conversational analysis offloaded to your private Mac SQLite warehouse + read-only MCP (replacing Forge's shallow in-app chatbot).
7. **`QUARANTINED_LEGACY`** — 109 unused NOOP Forge files (gym/Hevy/food/gamification) and non-WHOOP brands (`Oura`/`Polar`), locked behind `Settings → Developer / Legacy`.

### B. Developer Experience (DX) — Clear Plane Ownership & Refactor Compass
Every capability declares its exact **`dx_plane`**:
- **`SWIFT_CANONICAL`** — Shared `libNoopCore.so` source of truth (`WhoopStore`, `WhoopProtocol`, `StrandAnalytics`, `StrandImport`). Kept close to upstream `DX23876/noop` for surgical BLE cherry-picks.
- **`KOTLIN_PURE`** — Zero-Android-context, deterministic pure-Kotlin engines (`com.noop.data.raw`, `com.noop.ble.ledger`, `com.noop.sleep`, `com.noop.vitals`, calibrated `com.noop.analytics` engines) running fast JVM tests. Across the 11 Gradle modules in `noop-android/android/settings.gradle.kts`, four pure-JVM modules carry no Android on the classpath so the compiler holds the boundary (`:biohack-core`, `:protocol-oura`, `:mg-core`, `:ble-clock`), alongside six Android BLE library modules (`:ble-gatt`, `:ble-os`, `:ble-native`, `:ble-link`, `:ble-offload`, `:ble-control`) and `:app`.
- **`KOTLIN_HOST`** — Thin Android platform adapters (`WhoopBleClient`, `Backfiller`, `WhoopConnectionService`, `GooseRoot`). `SM-01`–`SM-04` are wired as explicit typed reducers across `:ble-*` modules, with `WhoopBleClient.kt` frozen as a `<= 376`-line facade by `tools/perf/source_guard.py`.
- **`DUAL_TWIN`** — Capabilities spanning Swift core + Kotlin host/UI; must be guarded by parity vectors or converge to one engine.
- **`PYTHON_LOCAL`** — Zero-dependency stdlib Python tools (`tools/bio-profile/`, `tools/mac_bridge/`, `tools/calibration/`, `tools/perf/`, `tools/architecture/`).
- **`QUARANTINED_DONOR`** — Untouched upstream donor files preserved only for clean compilation or vetted module reuse.

### C. Agent Experience (AX) — Zero-Hallucination Retrieval & Epistemic Rigor
Instead of grepping ~1,680 files across 38 packages, any agent or worker starts with **two reads**:
1. [`FEATURE_REGISTER.json`](./FEATURE_REGISTER.json) — exact domain, code paths, test suites, state machine IDs, status, and **Evidence Tier** (`REAL_MG_VERIFIED` > `OWNER_EXPORT_CALIBRATED` > `SYNTHETIC_CI_PROVEN` > `DONOR_UNVERIFIED` / `GOVERNANCE_ENFORCED`).
2. [`STATE_MACHINES.md`](./STATE_MACHINES.md) — exact states, invariants, illegal transitions, and implicit-state hazards before touching BLE, storage, physiology, or UI code.

---

## 3. Anti-Entropy Governance Rules

1. **No Unregistered Features:** Any new engine, screen, or protocol feature must add/update an entry in [`FEATURE_REGISTER.json`](./FEATURE_REGISTER.json) with its `domain`, `ux_tier`, `dx_plane`, `evidence_tier`, and test paths.
2. **No New Implicit State Machines:** New multi-step flows must declare an explicit `sealed interface` / `enum class` transition reducer with unit-tested refusal cases (modeled on `LinkStateMachine` and `Nof1ProtocolEngine`), never scattered `@Volatile Boolean` flags.
3. **Machine-Verified Register:** Run `python3 tools/architecture/verify_register.py` to prove zero dead file paths, zero orphaned state machine references, and zero personal data leakage.
4. **3-Plane Memory Isolation:**
   - **Plane 1 (out-of-repo shared notes):** Cross-bot owner north stars & architectural decisions only (zero personal health data).
   - **Plane 2 (`docs/architecture/`):** This repo-scoped feature register, taxonomy, and state map.
   - **Plane 3 (`~/.local/share/goose-bio-profile/`):** Strictly local personal health warehouse & calibration reports (never committed).
