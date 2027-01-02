# Goose Platform Architecture Taxonomy — Unified UX / DX / AX Spine

> **Architectural Decision:** One canonical **6-Domain Hierarchy (`D0`–`D5`)** governs the repository across **User Experience (UX)**, **Developer Experience (DX)**, and **Agent Experience (AX)**, backed by a machine-verified register ([`FEATURE_REGISTER.json`](./FEATURE_REGISTER.json)) and State Machine Atlas ([`STATE_MACHINES.md`](./STATE_MACHINES.md)).

---

## 1. The 6-Domain Hierarchy

| Domain | Name | UX Surface | DX Code Boundary | Hard AX Invariant |
|---|---|---|---|---|
| **`D0`** | **Acquisition, MG BLE & Radio Safety** | Strap Hub (`More → Strap Hub`) | `com.noop.ble`, `com.noop.ble.ledger`, `com.noop.protocol`, `GooseiOS/Transport`, `Packages/WhoopProtocol` | Forbidden opcodes (`25, 29, 32, 33, 36–38, 45, 83, 99, 142–144, 155–159`) blocked; ACK 23 OFF by default; BT-off stops FGS cleanly. |
| **`D1`** | **Storage, Lossless Raw Archive & Provenance** | Settings Import, Local Backup & Export | `com.noop.data`, `com.noop.data.raw`, `com.noop.ingest`, `Packages/WhoopStore`, `Packages/StrandImport` | `fsync`-before-ACK durability; transactional `.noopbak` round-trip; idempotent MAC/serial redaction. |
| **`D2`** | **Core Physiology & Sleep** | `Today`, Sleep & Recovery/Strain drill-downs, 24h Timeline | `Packages/StrandAnalytics`, `Packages/StrandCore`, `com.noop.analytics`, `com.noop.sleep` | Causal-only baselines (zero future leakage); abstention over hallucination; non-destructive sleep edits owned by Swift core. |
| **`D3`** | **Health Monitor & MG Diagnostics** | `Trends → Health Monitor`, MG ECG, Live HR/Stress | `com.noop.vitals`, `EcgArchiveScreen`/`EcgViewerScreen`, `GooseiOS/Screens/More`, `Packages/WhoopStore` | Hard guard against fabricating SpO₂ `%` from uncalibrated opticals; non-diagnostic ECG with explicit SQI. |
| **`D4`** | **Biohacking, Doses, Food & N-of-1 Lab** | `Journal` (`Doses · Food · Behaviours`), `Trends` | `core/GooseBiohack`, `com.noop.biohack`, `android/ui` | Frozen `E-ID`/`H-ID`/`T-ID` protocols; causal detrend + block-bootstrap CIs; negative results preserved. |
| **`D5`** | **Companion Shell, Mac Bio-Profile & Governance** | 4-tab shell (`Today · Journal · Trends · More`) + Quick-Log FAB, Mac MCP | `GooseRoot.kt`, `GooseiOS/App`, `tools/bio-profile`, `tools/architecture`, `scripts/check`, `Packages/NoopLocalAccess` | `0 0 0 0` default network traffic; zero personal health rows in git/GitHub/shared notes; strict licence hygiene. |

---

## 2. Three Surfaces of One Spine

### A. User Experience (UX) — Progressive Disclosure
Every capability in [`FEATURE_REGISTER.json`](./FEATURE_REGISTER.json) carries an explicit **`ux_tier`**:
1. **`PRIMARY_RING`** — Primary `Today` readiness and biological-day orientation.
2. **`CORE_TAB`** — The 4 primary tabs (`Today`, `Journal`, `Trends`, `More`) plus Quick-Log FAB.
3. **`DEEP_DIVE`** — 1-tap drill-ins (Recovery breakdown, Sleep night & edits, 24h/36h timelines, MG ECG, Stress, Aligned Nights).
4. **`LAB_AND_PERFORMANCE`** — Biohacking, pharmacokinetic dosing, N-of-1 trials, and bloodwork markers.
5. **`UTILITY_AND_SAFETY`** — Strap Hub, WHOOP/Health archive import, transactional `.noopbak` backup, and Sample Data sandbox.
6. **`MAC_LOCAL_AGENT`** — Heavy multi-year stats, holdout calibration, and read-only MCP offloaded to private Mac storage.
7. **`QUARANTINED_LEGACY`** — Retired legacy donor surfaces kept out of the live Goose shell (see [`forge_escape_allowlist.json`](./forge_escape_allowlist.json)).

### B. Developer Experience (DX) — Clear Plane Ownership
Every capability declares its **`dx_plane`**:
- **`SWIFT_CANONICAL`** — Shared unified Swift core (`libgoose_core.so` on Android over JNI, native Swift packages on iOS): `WhoopStore`, `WhoopProtocol`, `StrandAnalytics`, `StrandCore`, `StrandImport`, `GooseBiohack`, `GooseAppState`, `GoosePresentation`, `NoopCoreJNI`.
- **`KOTLIN_PURE`** — Pure-JVM Kotlin modules with no Android classpath (see [`settings.gradle.kts`](../../android/settings.gradle.kts) for the live module roster).
- **`KOTLIN_HOST`** — Thin Android platform adapters (`WhoopBleClient`, `WhoopConnectionService`, `GooseRoot`, Compose UI modules). `SM-01`–`SM-04` run as typed reducers across `:ble-*`, with `WhoopBleClient.kt` guarded by [`tools/perf/source_guard.py`](../../tools/perf/source_guard.py).
- **`DUAL_TWIN`** — Capabilities spanning Swift core and host adapters/UI, guarded by parity vectors or converging to single Swift ownership (e.g. [`ADR-002`](./ADR-002-pure-pk-jni-seam.md)).
- **`PYTHON_LOCAL`** — Zero-dependency stdlib Python tools under [`tools/`](../../tools/).
- **`QUARANTINED_DONOR`** — Upstream donor compatibility code kept isolated from Goose core surfaces.

### C. Agent Experience (AX) — Machine-Verified Orientation
Start with two canonical sources before changing BLE, storage, physiology, or UI code:
1. [`FEATURE_REGISTER.json`](./FEATURE_REGISTER.json) — domain, live code/test paths, state machine IDs, and **Evidence Tier** (`REAL_MG_VERIFIED` > `OWNER_EXPORT_CALIBRATED` > `SYNTHETIC_CI_PROVEN` > `DONOR_UNVERIFIED` / `GOVERNANCE_ENFORCED`).
2. [`STATE_MACHINES.md`](./STATE_MACHINES.md) — states, invariants, and illegal transitions.

---

## 3. Anti-Entropy Governance Rules

1. **No Unregistered Features:** Any new engine, screen, or protocol feature updates [`FEATURE_REGISTER.json`](./FEATURE_REGISTER.json) with its `domain`, `ux_tier`, `dx_plane`, `evidence_tier`, and live test paths.
2. **No New Implicit State Machines:** New multi-step flows declare an explicit typed transition reducer with unit-tested refusal cases rather than scattered mutable boolean flags.
3. **Machine-Verified Register:** Run `python3 tools/architecture/verify_register.py` (wired into [`scripts/check`](../../scripts/check)) to verify zero dead paths, valid markdown links, exact `STATE_MACHINES.md` bijection, and zero orphaned `scripts/` entrypoints.
4. **3-Plane Memory Isolation:**
   - **Plane 1 (out-of-repo shared notes):** Cross-session goals and architectural decisions only (zero personal health data).
   - **Plane 2 (`docs/architecture/`):** Repo-scoped feature register, taxonomy, invariants, and state atlas.
   - **Plane 3 (owner-local private storage):** Personal health warehouse and calibration reports outside git.
