# PROVENANCE

Imported, unmodified, from the donor app NOOP.

- Source repository: https://github.com/DX23876/noop
- Source paths: `android/` (placed at `noop-android/android/`), plus `project.yml`, `LICENSE`, `NOTICE`, `ATTRIBUTION.md`, `DISCLAIMER.md` from the repository root (placed at `noop-android/`). `noop-android/` is the donor repository root as far as imported; every path under it is the same path in the donor repository.
- Commit: 6bb6c1d75bdfcce074b9dc10459e78dedecc76e9
- Licence: see `LICENSE`; notices in `NOTICE`, `ATTRIBUTION.md`, `DISCLAIMER.md`
- Divergences from the pin: `android/app/build.gradle.kts` (wo-private-build-only), and identity (wo-identity, below). Removed the whole `signingConfigs` block (the `keystore.properties` release config and the debug-keystore override), the `keystore.properties` reading and `java.util.Properties` import, and the release build type's signing selection and "refusing to build without keystore.properties" guard. A release APK is now unsigned; debug and demo variants build as before. The donor has no keystore, `maven-publish`, publish/upload task or deploy hook in the imported tree (`.github/` was not imported).
- Divergence, identity (wo-identity): `applicationId` `io.github.dx23876.noop` is now `io.github.creasybear.goose` in `android/app/build.gradle.kts` (the `.debug`, `.staging`, `.demo` suffixes are kept; the one content-provider authority is `${applicationId}.fileprovider`, so it follows), and the launcher label `app_name` is now `goose` (`android/app/src/main/res/values/strings.xml` and its es, fr, it, pl, pt-rPT, zh translations), `goose Demo` (`src/demo/res/values/strings.xml`). Comments in those files that named the old id or label were updated with them. Licence notices are untouched: they still name the donor. Other `DX23876` / `io.github.dx23876` strings (source links, update-check endpoint, fork comments, test fixtures) are not identity strings and are not changed here.
- Divergence, release identity (R5-09): `android/app/build.gradle.kts` sets `versionName` to goose's own `0.2.0` instead of reading `project.yml`'s `MARKETING_VERSION` (`project.yml` is untouched), and `versionCode` to 2.
- Divergence, no update check (wo-net-update): `android/app/src/main/java/com/noop/update/UpdateCheck.kt` no longer opens a connection (the `api.github.com/repos/DX23876/noop/releases` endpoint, the `HttpURLConnection` code and its imports are removed; `check` returns `Result.Failed`, the pure helpers are kept), and `.../update/UpdateAvailability.kt` sets `DEFAULT_ENABLED = false` and `UpdateWatch.runIfDue` keeps only the stale-announcement prune (no stamp, fetch or post). The donor's feed fetch is `project.page` (compiled Swift core: `ProjectFeed.swift` GETs `docs/roadmap.json` and `docs/app-feed.json`; the feed's `service` becomes the relay address), called from `rememberProjectPage` in `android/app/src/main/java/com/noop/ui/forge/ForgeRoadmap.kt`. That call is removed: a new `loadProjectPage` reads `project.cached` only, so no service address is configured on a fresh install and `canWrite` (report, vote, suggest) stays false. The Swift core is unchanged. Added files (not in the donor, listed in the `added` block): `android/app/src/test/java/com/noop/update/NoUpdateNetworkTest.kt`, `android/app/src/test/java/com/noop/ui/forge/ProjectPageNoFeedTest.kt`.
- Divergence, strap-forbidden (wo-strap-forbidden): `REBOOT_STRAP` (29) and `POWER_CYCLE_STRAP` (32) are removed from `CommandNumber` (`protocol/Enums.kt`), with `RebootProbeVariant`, `WhoopBleClient.rebootStrap`/`rebootProbe` and their reboot trail and `rebootInProgress` state, the Devices Restart and 4.0 reboot-probe actions (`ui/DevicesScreen.kt`) and `AppViewModel.rebootStrap`/`rebootProbe`; `WhoopBleClient.send` refuses any opcode in the new `protocol/CommandSendPolicy.kt` for every device family. `CommandNames` is unchanged, so the opcodes stay legible in logs. `RebootProbeVariantTest.kt` is deleted and `CommandCatalogueTest.kt` drops its two reboot rows.
- Divergence, strap-ack (wo-strap-ack): history acknowledgement (HISTORICAL_DATA_RESULT, 23) is off in a fresh install. `NoopPrefs.historyAckEnabled` (`ui/MainActivity.kt`, default false) gates `WhoopBleClient.ackHistoricalChunk` and `send` (`ble/WhoopBleClient.kt`); the only way on is the confirmation dialog in `ui/TestCentreScreen.kt` via `AppViewModel.setHistoryAckEnabled`. `coreBankedForAck` is a test seam over the donor's core-banked check. Added `HistoryAckGateTest.kt`.
- Divergence, strap-settings (wo-strap-settings): persistent setting writes (rename 77 and 140, SET_DEVICE_CONFIG 119, SET_CONFIG 120, listed in `protocol/CommandSendPolicy.kt`) are refused by `WhoopBleClient.send` unless `NoopPrefs.strapSettingWritesEnabled` (`ui/MainActivity.kt`, default false) is on; the only way on is the confirmation dialog in `ui/TestCentreScreen.kt` via `AppViewModel.setStrapSettingWritesEnabled`. `renameStrap` reports the refusal. The two connect-time Broadcast HR re-applies and the pending-OFF replay in `runConnectHandshake`/`beginBackfill` are removed, so no setting write happens on connect. Added `StrapSettingWritesGateTest.kt`.
- Divergence, write-watchdog (wo-write-watchdog): a queued with-response write that gets no ATT completion within `WhoopBleClient.WRITE_RESPONSE_WATCHDOG_MS` (3 s) is released so the write queue continues; the frame is not re-sent, and a late completion only frees the slot like any other. While the released write may still be outstanding at the stack, a BUSY refusal of the next frame holds it (no retry budget spent, `releasedWriteOutstanding`) instead of dropping it. No opcode is added. Added `WriteWatchdogTest.kt`; `SyntheticStrap.kt` gains `withheldResponses`.
- Divergence, never-send (wo-never-send): `CommandSendPolicy.FORBIDDEN` (`protocol/CommandSendPolicy.kt`) gains 33 (`SET_READ_POINTER`, its `CommandNames` name) and 155-159 (named `UNDOCUMENTED_155`..`159`; the pin has no schema name for them). `CommandNumber` held no 33 or 155-159 at the pin (`BLE_REALTIME_HR_ON(33)` is an `EventNumber`, not a command, and is not sent), so nothing is removed from it; `CommandSendPolicyTest` fails if any forbidden opcode becomes a `CommandNumber` member. `CommandNames` is unchanged.
- Divergence, one standard-HR parser (wo-std-hr-parser): `WhoopBleClient.parseStandardHr` no longer parses 0x2A37 inline; it calls `StandardHeartRate.parse` (`ble/StandardHeartRate.kt`), the parser `StandardHrSource` already used, and takes `rrRawTicks` on WHOOP 5 (milliseconds) or `rr` otherwise. `StandardHeartRate.parse` now returns null for an Energy-Expended flag with fewer than 2 bytes and for a dangling odd R-R byte instead of reading past or dropping it. Valid frames decode as before. Added `StandardHrParserTest.kt` and `StandardHrLivePathTest.kt` (the client's live path: truncations change nothing, R-R unit by family).
- Divergence, reconnect policy (wo-reconnect-policy): the disconnect path of `WhoopBleClient` (`ble/WhoopBleClient.kt`) takes its delay and attempt-count step from `ReconnectPolicy.decide` (`ble/ReconnectPolicy.kt`, added, with `ReconnectPolicyTest.kt` and `ReconnectWiringTest.kt`, which drives the client disconnect path) instead of inline `nextReconnectDelayMs`/`RECONNECT_DELAY_MS`; the 3-60 s values are unchanged, and the policy's status and silence inputs do not alter any decision yet.
- Divergence, link wire (wo-link-wire): `WhoopBleClient` (`ble/WhoopBleClient.kt`) feeds `LinkStateMachine` (`ble/LinkStateMachine.kt`) on scan start, connect request, GATT connect, OS bond-state broadcast (`onBondStateChanged`), the hello / confirmed-write result (encrypted success or failure), data flow and disconnect, keeps the newest 256 ledger entries (`linkLedger`) and publishes the state label as `LiveState.linkState`. The 5/MG live-HR path (`parseStandardHr`) no longer sets `bonded` when 0x2A37 heart rate flows, and `bonded` stays false on a refused-hello link. A new `LiveState.hrLinked` (set there, cleared at every teardown) with `LiveState.linkEstablished` (bonded or hrLinked) is what sync eligibility (`requestSync`), the keep-alive (started on that HR transition as before), the strap-alarm reconcile and last-device save (`AppViewModel`), zone coaching and the connected displays (Breathe, Automations, Today, Data sources) read, so a 5/MG link whose hello is refused but whose HR flows behaves as before; history follow-ups (`maybeAutoContinueBackfill`, the 5/MG zero-frame retry, via `WhoopBleClient.historyLinkUp`), the (re)link edge (`strapLinkRisingEdge`, whose actions run through `onStrapLinkState`, called by the `AppViewModel` state collector), and the Live (including the manual Sync button and connection help), Onboarding, Data sources, Health and Today (pull-to-sync, `todayPullToSyncEnabled(linkEstablished, ...)`) connected/sync displays read the same fact. Every send gate still reads `bonded`; accepted residue that therefore sends less on a refused-hello link: `reconcileRealtime` re-arm, `renameStrap`, strap-sharing read/write, `setStandardHrService`, `setEcgRawDataGate`, the Live `getBattery`, and the UI controls that read `bonded` (Intervals, HRV snapshot, notification buzz, Smart Alarm, Settings strap rename and ECG, Test Centre ECG, workout start, ground-truth collector status). Unbonded-probe success (`concludeUnbondedProbe`) now sets `hrLinked` instead of `bonded`: behaviour change, bonded-only writes stay locked after an unencrypted probe offload while sync, the offload and displays still run. `disconnect()` and the scan timeout record `Disconnected`. `DataStalled` is not wired (left for #88). A direct reconnect is not recorded as a distinct event: `linkConnecting` records an injected `scan-started` then `connect-requested`, because the machine accepts connect-requested only from scanning (changing that is a `LinkStateMachine` change, not done here); the hello-ack and WHOOP4 confirmed-write sites that set `bonded` follow as stated below. Send gates and the handshake are untouched. Owner decision (21 Nov 2026, "pairing"): on the 5/MG hello-ack branch `bonded` and `encryptedBond` now follow the encrypted result (OS bond attests it); a hello acknowledged with no Android bond leaves both false, sets `hrLinked` so arriving HR displays, and sends no TOGGLE_REALTIME_HR on that ack, while `keepAliveFire`'s #1865 lapsed-stream re-arm also requires `bonded` (`reconcileRealtime` and every settings write were already `bonded`-gated). The paired path is unchanged. Proved in `LinkWireTest` by asserting state and the writes the synthetic strap received. Direct reconnect is recorded without a scan-started event and `DataStalled` is not wired here (left for #88); neither is claimed fixed. Pairing follow-up (owner, 21 Nov 2026, item 43 disposition): every strap-alarm write of a reconcile (`SET_ALARM_TIME` / `DISABLE_ALARM`, a stored strap setting) goes through `applyStrapAlarm` (`AppViewModel.kt`), which returns unless `LiveState.bonded` is true; the daily re-arm tick, the smart-alarm and phone-alarm setters and the pairing edge all reach it via `reconcileStrapAlarm`, so an unpaired link is never written and a deferred change is applied on the pairing edge (`strapPairingRisingEdge`: `bonded` became true, including pairing achieved after HR was already flowing; state in `StrapLinkSeen`). Last-device save stays on the link-established edge. A strap BLE_BONDED notification (`onStrapEventBond`) promotes a link only when it is live (not `replayedOffload`) and the OS reports this link's device `BOND_BONDED`; the refused-hello link, the unbonded-probe link and a hello acked with no Android bond are therefore never promoted by the event. No frame is added: an unpaired link sends fewer (no alarm write, no stream re-arm, no lapsed re-arm), the paired path is unchanged. `LinkWireTest` asserts the actual outbound writes with paired positive controls and delivers BLE_BONDED through `handleFrame` on the hello-no-OS-bond, refused-hello and probe-success links and as a replayed record. Direct reconnect and `DataStalled` limitations above stand; neither is claimed fixed.
- Divergence, goose-ui: Traditional WHOOP 4-tab + center `+` shell (`com.noop.ui.goose.*`, default ON via `GooseUi.enabled`, switchable back to Forge in Settings or `--ez goose_ui false`). Single entry hook in `ui/MainActivity.kt`; all donor Forge/classic screens remain intact behind `Forge Extras` and Settings. Added `ui/goose/*.kt` and `GooseUiLogicTest.kt`.
- Divergence, ble-radio-off: `WhoopConnectionService.kt` releases its `connectedDevice` foreground service cleanly on `STATE_TURNING_OFF`/`STATE_OFF`, refuses to start while Bluetooth is disabled, and exposes `serviceActive`; `WhoopBleClient.kt` cancels scans/reconnects and disconnects/closes pending non-connected GATTs cleanly on radio off and `disconnect()`; `AppViewModel.kt` gates background service promotion and launch auto-reconnect on Bluetooth enabled; `GooseStrapMoreSettings.kt` exposes the Background Connection switch and an always-available Disconnect action. Added `ble/BluetoothRadioOffTest.kt`.
- Divergence, upstream-ble-sync-backport: Surgical backport of `DX23876/noop` commits `12d5583ac` (Swift `NoopCore` daily pass yields to strap offload via `OffloadQuiet.swift`), `f8781bac4` (deterministic active-device ordering in `DeviceRegistryStore.swift`, `CoreWhoopDao.kt`, `DeviceRegistryDao.kt`), `9f218338a` (WHOOP merge moves running process onto surviving entry via `ActiveDeviceResolution.kt`), and `4d714ad7e` + `1a8e84150` + `234d5aef5` (Android BLE CCCD subscribe/write-queue coordination, per-characteristic retry budget, atomic-sequence descriptor timeout, and unfinished-handshake keep-alive recovery via `CccdDrainPolicy.kt` while keeping `wo-link-wire`'s `linkEstablished` guard). Also adds a confirmation-gated History ACK (23) toggle (still default OFF) on `GooseStrapMoreSettings.kt`.
- Divergence, raw-outbox (issue #65): Ported `Packages/WhoopStore/Sources/WhoopStore/RawOutbox.swift` to Android Kotlin under `com.noop.data.raw` (`RawOutboxCodec.kt` with `[count u32 LE]{[len u32 LE][bytes]}` framing + raw-DEFLATE `Deflater`/`Inflater` binary parity with Apple `COMPRESSION_ZLIB`; `RawOutbox.kt` with WAL + `PRAGMA synchronous=FULL` + `PRAGMA wal_checkpoint(FULL)` `SqliteRawOutbox` and `InMemoryRawOutbox`; `RawBundleExport.kt` emitting deterministic `manifest.json`, `frames.jsonl.gz`, `decoded.csv`, and Open mHealth-aligned `schema.json` with identifier redaction). Wired `rawBatchSink` in `ble/Backfiller.kt` and `rawOutbox` in `ble/WhoopBleClient.kt` so raw history chunks commit durably before trim-cursor advance or ACK 23 (preserving default-off ACK 23). Added `RawOutboxCodecTest.kt`, `RawOutboxStoreTest.kt`, `RawOutboxDurabilityAckTest.kt`, and `RawBundleExportRoundTripTest.kt`.
- Divergence, goose-phase2a-bridge-ui: Wires the 900-day WHOOP CSV/ZIP history bridge (`WhoopCsvImporter` / `CoreImport`) directly into Goose Settings via `AppViewModel.importWhoopHistory`/`whoopBridgeState` and displays `WHOOP CSV Import` (`whoop_csv_import`) vs `MG Live` (`goose_mg_live`) day provenance badges while preserving Goose's 0–21 Day Strain scale. Reuses existing vetted PolyForm NC Forge modules directly inside Goose dark theme (`ForgeSleepEditing`, `ForgeTodayTimeline`, `ForgeChargeBreakdown`, `ForgeEcg`, `ForgeBackup`) without modifying donor Forge screens, and quarantines the legacy `Open NOOP Forge` switcher and legacy menus into a collapsible `Developer / Legacy` section at the bottom of Goose Settings. Added `ui/goose/GooseWhoopBridgeTest.kt`.
- Divergence, mg-link-ledger (issues #89–#97): Added BLE link-diagnostics layer under `com.noop.ble.ledger` (`LinkLedger.kt` with `LinkLedgerRecord`, SQLite/WAL `SqliteLinkLedger`, `InMemoryLinkLedger`, `LinkSessionAccumulator`, and idempotent MAC/serial-redacted canonical JSON export; `FirmwareCapabilityStore.kt` tracking capability snapshots per `(redactedDeviceId, firmwareVersion)` with `firmware_changed` detection; `TimestampProvenance.kt` with `TsSource` (`STRAP_HISTORY`, `PHONE_LIVE_RX`, `WHOOP_CSV_IMPORT`) and millisecond phone-receipt tagging; `ClockOffsetCalculator.kt` computing RTT-midpoint `(t_send + t_recv)/2 - t_strap` post-`SET_CLOCK` readback offsets; `RrUnitVerifier.kt` distinguishing `MS_1000` (`1.000`) vs `TICKS_1024` (`1.024`) vs `INCONCLUSIVE` over gap-free windows with HR consistency checks). Added minimal non-intrusive diagnostic hooks in `ble/WhoopBleClient.kt` (zero new BLE commands; `RawOutbox` hooks and default-off ACK 23 unchanged). Added synthetic scenario JSON fixtures under `test/resources/ledger/` (`connect.json`, `bond_refusal.json`, `silent_history.json`, `reconnect.json`) and unit tests under `test/java/com/noop/ble/ledger/`.
- Divergence, goose-phase6a-biohack-lab: Adds the 100% offline biohacking platform layer under `com.noop.biohack.*` (`Nof1ProtocolEngine.kt`, `BlockBootstrapStats.kt`, `Pharmacokinetics.kt`, `SailingTelemetryEngine.kt`, `BiomarkerVault.kt`, `BiohackStore.kt`) and dark-craft Goose UI surfaces (`GooseLabScreen.kt`, `GooseSailingBiomarkersScreen.kt`) with clean entry points wired in `GooseRoot.kt`, `GooseTodayScreen.kt` (subtle active-experiment chip without disturbing the 3 rings), `GooseTrendsHealthScreen.kt`, and `GooseStrapMoreSettings.kt`. The N-of-1 protocol lifecycle (Evidence Ledger `E-ID`, Competing Hypotheses `H-ID`, Frozen Trial Protocols `T-ID`, strict washout discipline, confounder override guards, and negative result preservation) adopts the conceptual design patterns of `AyushRajSinghParihar/weaponized-curiosity` (MIT, commit `0b6d2d300d75af92326ee7c7555494855384d3e3`), implemented cleanly from scratch in Kotlin with zero external dependencies and zero outbound network calls. Added unit tests under `test/java/com/noop/biohack/`.
- Divergence, goose-phase4a-vitals-ecg (issues #72–#73): Adds the pure-Kotlin Health Monitor & MG-exclusive ECG signal-processing layer under `com.noop.vitals.*` with zero external dependencies and explicit epistemic honesty (abstain/flag rather than fabricate values on noisy, ramping, or uncalibrated sensors): `MgEcgPipeline.kt` (`#73`: R16/R17 packet stitching with sequence-gap detection, dropped-sample accounting, and CRC-32 checksum verification; pure-Kotlin 2nd-order Butterworth 0.5–40 Hz bandpass + configurable 50/60 Hz biquad notch; Pan-Tompkins/Hamilton QRS R-peak detector; Signal Quality Index `PASS`/`MARGINAL`/`REJECT_NOISY` with non-diagnostic rhythm regularity summary and `"Not a medical diagnosis"` disclaimer; offline EDF binary writer/parser and PhysioNet WFDB `.hea` + Format-16 `.dat` exporter with standard 16-bit signed checksum) and `Spo2HonestyGuard.kt` (`#72`: `LeonardSEO/wearable5.0` MIT commit `4361d069784b28bfcfd6ae278868e6d0fdb74820` pattern `spo2Windows` aggregator, explicit `VALID_CALIBRATED`/`ABSENT`/`ZERO_VALID`/`TOGGLE_OFF`/`IMPORTED_CSV_ONLY` night states, and hard compile/runtime guard isolating uncalibrated raw optical `relativeR` from `spo2Pct`). Added unit tests `MgEcgPipelineTest.kt` and `Spo2HonestyGuardTest.kt` under `test/java/com/noop/vitals/`.
- Divergence, offload-state-machine (SM-03): Extracted pure typed `OffloadStateMachine.kt` (`OffloadState`, `OffloadEvent`, `OffloadAction`, `OffloadTransition`) enforcing the structural fsync-before-ACK-23 and stall-latch invariants, and wired it into `ble/Backfiller.kt` replacing the scattered `isBackfilling`, `chunkOpen`, and `persistStalled` boolean phase flags while preserving read-only compatibility getters, `currentOffloadState()`, and default-off ACK 23. Added `ble/OffloadStateMachine.kt` and `test/java/com/noop/ble/OffloadStateMachineTest.kt`.
- Divergence, range-backlog (W3.2): Android uses `DataRangeReply.kt` for verified `GET_DATA_RANGE` replies and exposes the sampled page backlog and labelled minutes estimate in Goose Today. The legacy Kotlin and Swift scanners are unchanged; this readout adds no strap requests or changes to ACK 23.
- Divergence, ble-state-machines (item #23, SM-01/SM-02/SM-04): Replaced the 9 scattered mutable BLE probe fields and raw `advertisingNameWriteArmed` boolean in `ble/WhoopBleClient.kt` with pure typed `ble/BleProbeStateMachine.kt` (`ActiveBleProbe` enforcing strict mutual exclusion across FeatureFlags, DeviceConfig, and R22Disable plus monotonic step tokens and disconnect cleanup, and `WriteArmingGate` with single-use consume and unconditional disconnect/radio-off disarm); completed `SM-01` `LinkStateMachine` wiring in `WhoopBleClient.kt` (`currentLinkState()`, `BondRequested`, `BondRefused`, `DataStalled`, `Disconnected("bluetooth-off")`, `linkTransitionObserver`, and `activeLinkSession` sync) and updated `LinkStateMachine.kt` KDoc; extracted pure typed `ble/ConnectionServiceStateMachine.kt` (`SM-04`) and wired `ble/WhoopConnectionService.kt` to delegate all start/stop/Bluetooth-off/workout-location FGS transitions to it. Zero new BLE opcodes or default-on strap writes. Added `ble/BleProbeStateMachine.kt`, `ble/ConnectionServiceStateMachine.kt`, `ble/BleProbeStateMachineTest.kt`, and `ble/ConnectionServiceStateMachineTest.kt`.
- Divergence, goose-stability-pass (item #24, SM-15): Added zero-duplication self-healing maintenance, bounded retention, quarantined-scheduler suppression, Biohack Vault offline JSON backup/restore, crash-loop Safe Mode, and a dark-craft System Health card under `com.noop.stability.*`: `GooseMaintenanceEngine.kt` + charging-only daily `GooseMaintenanceWorker.kt` (wiring `SqliteRawOutbox.pruneRaw`, `LinkLedgerStore.pruneOldRecords` 2,000/90d cap, shared `SqliteMaintenance` `wal_checkpoint(TRUNCATE)`/`PRAGMA optimize`/`PRAGMA quick_check` on `SqliteRawOutbox`/`SqliteLinkLedger`/`SqliteBiohackStore`, 7d temp sweep in `cacheDir/logs/` & `cacheDir/xiaomi-*`, >=200 MB disk floor, and PII-free `goose_system_health.json`); `GooseSchedulerPolicy.kt` silencing retired/quarantined Forge/cloud schedulers (`SelfHostedPushScheduler`, `CoachBriefScheduler`, `CoachReminders`, `CoreExerciseMedia`) in Goose mode and gating `StressWidgetRefresh` on pinned widget count via `AppWidgetManager`; deterministic SHA-256 checksummed idempotent `exportBackupJson`/`importBackupJson` on `BiohackStore.kt` wired into `GooseLocalBackupScreen`; `CrashLoopGuard.kt` extending existing `CrashCapture.kt` (`>=3` crashes within 60 s -> Safe Mode skipping optional workers in `NoopApplication.kt` + calm recovery banner); and `SystemHealthEvaluator.kt` surfaced in `GooseSettingsScreen` off the main thread. Added `stability/*.kt` and unit tests under `test/java/com/noop/stability/` and `test/java/com/noop/biohack/BiohackBackupRoundTripTest.kt`.
- Divergence, goose-ui-craft-overhaul (item #26): Overhauled `com.noop.ui.goose.*` to the locked `C -> A -> B Progressive Precision` design system and Behavioral Architecture (`docs/architecture/DESIGN.md`) using bundled SIL OFL 1.1 `res/font/inter.ttf` optical weights (300–700) and tabular monospace (zero raw Roboto fallback, zero network calls, zero proprietary assets): Layer C Editorial Dawn core shell (obsidian `#080809` canvas, solid sticky top bar + clipped tab viewport preventing scroll bleed, opaque-bottom vertical dock scrim, floating `#F5141518` pill dock with Option C warm-glass active tab highlight, per-tab scroll preservation, tap-active-tab-to-top, top-bar `+` quick log, directional swipe `< Date >` stepping with zero-flicker continuity), Layer A Obsidian Athletic inline summary (whisper meters with strain target-band ticks, 3-column hairline autonomic strip, Today-only `GooseDailyRhythm` contextual slot collapsing inside optimal strain band, priority-ordered `GooseBehavioralBannerResolver` matrix, unified `GooseEmptyState`/`GooseStatusStrip`, hairline rows without tinted icon squares, collision-proof calibrated `Canvas` telemetry charts), and Layer B Braun/Leica telemetry drill-downs (`#090A0B`, `0.5dp` structural grid rules, bottom gesture-bar insets + subtle bottom-edge fade scrims across every scrollable surface, 10/20-segment chronograph micro-tick bars, calibrated oscilloscope traces, dashed mono key-value tables, tactile `Modifier.goosePressable` spring feedback, equal-altitude tab crossfade + push/pop drill-down transitions, 1-tap `GooseTelemetryGridScreen.kt`, and native Layer B `GooseEcgScreen` replacing legacy `ForgeEcg`). Pass 6 also fixes demo-only timezone alignment and sleep arithmetic consistency (`CoreShadow.kt` passes `tzOffsetSec` to `CoreCall.swift` -> `CoreDemo.swift`; `DemoSeeder.kt` seeds sleep+workout-aligned local-timezone demo HR under `my-whoop-demo-hr` via `seedIfEmpty`/`seedRecentHrIfEmpty` under a `Mutex` and exact `asleep + awake == endTs - startTs` sleep stage totals without blocking `CoreRead.open()` or altering real-device HR timestamp provenance). All existing navigation routes, `SM-01`–`SM-15` state machines, `System Health`, `Safe Mode`, `Biohack Vault (.json)`, and `scripts/check emulator-demo` selectors are preserved. Added `ui/goose/GooseTelemetryGridScreen.kt`.
- Divergence, goose-core6-w1a-swiftcore: Canonical SwiftCore foundation and Phase B biometric hardening across `Packages/StrandCore/`, `Packages/WhoopStore/`, `Packages/StrandAnalytics/`, `Packages/StrandImport/`, and `Packages/NoopCoreJNI/`. Adds `Packages/StrandCore/Sources/StrandCore/HostTimeZone.swift` (DST-safe IANA/transition timezone plumbing), `Packages/WhoopStore/Sources/WhoopStore/CoreHostStateStore.swift`, and the Xcode-free `Packages/NoopCoreJNI/Sources/NoopCoreCheck/NoopCoreCheck.swift` verification runner; materializes `Packages/NoopCoreJNI/Sources/NoopCore/Shared/WhoopImporter.swift` as a regular file for Android/core import hardening.
- Divergence, goose-core6-w1b-kotlin: Removes 9 unwired orphan Kotlin physiology/sleep/vitals engines (`HrvRhrEngine.kt`, `ChargeProvenanceEngine.kt`, `EffortValidityEngine.kt`, `StressEngine.kt`, `TempRespEngine.kt`, `HsmmSleepStager.kt`, `AdaptiveSleepWindow.kt`, `SleepEditLayer.kt`, `SleepBenchmarkMetrics.kt`), their 9 unit test files, and 2 synthetic fixtures so SwiftCore is the single canonical physiology engine; hardens licence hygiene (`ATTRIBUTION.md`, `docs/donor-facts.md`, `scripts/check`); adds directional vitals & journal impact (`biohack/JournalImpactEngine.kt`, `ui/goose/GooseTrendsAggregator.kt`) plus unit tests (`JournalImpactEngineTest.kt`, `HealthVitalsLogicTest.kt`, `JournalIsolationTest.kt`, `GooseTokenBoundaryTest.kt`, `GooseTrendsAggregatorTest.kt`).
- Divergence, goose-core6-w1-audit-fix: Resolves Wave 1 adversarial audit findings across `Packages/` (log-domain ln-HRV baseline detection in `RecoveryScorer.swift` & `ChargeDrivers.swift` without the `hrvMs > 5.6` sign-inversion cliff; `HostTimeZone` IANA/per-day/per-instant timezone plumbing in `DaytimeStressMode.swift`, `CoreStress.swift`, `LiveEffortScore.swift`, `CoreSleepDebt.swift`, `SleepNight.swift`, `DailyAnalysis.swift`, `CoreRead.swift`, `CoreCoachData.swift`, `CardioLoadPricing.swift`, `EnergyModelRefresh.swift`, and `CoreAnalysis.swift`; 2D Mahalanobis single-night gating in `IllnessSignalEngine.swift`; `JournalRead.swift` fever-day & `CoreHostStateStore.swift` recalibration parity; `EffectRanker.swift` Benjamini & Hochberg (1995) citation; regression tests in `NoopCoreCheck.swift`), materializing `Packages/NoopCoreJNI/Sources/NoopCore/Shared/DaytimeStressMode.swift` and `LiveEffortScore.swift` as regular files.
- Divergence, goose-core6-w2-ui: Wires Wave 1 SwiftCore RPCs & continuity contracts into Android (`CoreShadow.kt` DST-safe IANA/transition timezone payload + `syncTimeZone` + `rescoreAfterEdit` + commit-ordered `dataRevision`; `NoopApplication.kt` `ACTION_TIMEZONE_CHANGED` receiver; `CoreRead.kt` additive fields; `CoreChargeDrivers.kt`; `CoreStress.kt` day-scoped `stress.day` + maskReason; `CoreJournal.kt` isolated `noop-journal` RPCs; `CoreIntegrity.kt`; `WhoopBleClient.kt` & `AppViewModel.kt` SwiftCore offload/edit rescoring; `GooseMaintenanceEngine.kt` `db.integrityCheck`; `Bridge.swift`/`CoreBackup.kt`/`BackupSettings.kt` `.noopbak` sidecar bundling for `goose_biohack.sqlite`, `defaults.plist`, and `goose_prefs.json`), eliminates all 13 Core-6 Forge/Classic bounces (`GooseNoForgeBounceGuardTest`) and dead taps across `com.noop.ui.goose.*` by moving quarantined utilities to `ui/GooseLegacyBridge.kt` and implementing native Layer B Recovery Breakdown, Sleep/Nap editors, Workout Start/Live/Manual+RPE/Detail (`GooseWorkouts.kt`), Date-Scoped Timeline, Daytime Stress & Breathwork (`GooseStressBreathe.kt`), Health Monitor SpO2/Illness/Directional bands, Journal Check-In/Impact, and Strap Hub backup-first merge (`SM-06`, `SM-16..SM-20`), plus Kotlin ln-HRV log-domain fold parity (`Baselines.kt`, `VitalBands.kt`, `HealthVitalsLogic.kt`).
- Divergence, w12-mg-identity (WBS W1.2; issues #63, #89, #97, #103, #119): the Android MG hello control path rejects bad envelopes before decoding and never copies or inspects the identity block. Kotlin owns the result; Android does not forward cmd 145 to the Swift collector because the upstream Swift interpreter still reads the serial. The raw capture keeps a bounded prefix, redacted JSON omits the internal device key, and the ledger keeps only a three-character DIS serial prefix. One off-thread writer checkpoints link identity and commits firmware change/count with link close. The same default SQLite helper coordinates live and maintenance access with `.noopbak` snapshot/restore. `Packages/NoopCoreJNI` allows the optional ledger sidecar through the Android bridge and tests that bridge end to end; Store migrations and the Apple interpreter are unchanged.
- Divergence, clock-offset and rr-unit (WBS W4.2 + W4.3; issues #95, #96): upgraded `ClockOffsetCalculator.kt` (`LinkClock`, half-up subsecond rounding, `resp_seq`-keyed monotonic RTT tracking, WHOOP 5/MG type-38 and result-code filtering), `RrUnitVerifier.kt` (tumbling 300 s window, `fullyReported` missing-beat/gap/wear-boundary gate, report-only with `Whoop5RR.kt` untouched), `LinkLedger.kt` (`DB_VERSION = 4` additive `clockStatus`, `rrWindowMs`, `rrBeatCount` columns, all-or-none R-R invariant, version-aware `restoreFrom` probe), `WhoopBleClient.kt` (accepted-write stamping in `drainWriteQueue`, monotonic clock injection, mid-link checkpointing, and live `0x2A37`/contact/`WRIST_OFF` invalidation; only existing `SET_CLOCK` and `GET_CLOCK` are sent with zero new BLE writes), and the Braun/Leica Strap Hub `TIME BASE` panel (`GooseUi.kt`, `GooseStrapMoreSettings.kt`). Added `GooseStrapTimeBaseReadoutTest.kt`.
- Divergence, optional-cdm (wo-cdm, #106): added optional, owner-enabled (default OFF) Android CompanionDeviceManager association and presence observation on API 31+ (`com.noop.ble.companion`: pure-Kotlin `SM-21` `CompanionPresenceController`, API 31+ `AndroidCompanionDeviceBackend` using an Activity-context chooser and `CompanionBackends.create` API/feature gate, and fail-closed `StrapCompanionService` gated via `@bool/enable_companion_device_service`), fail-closed `NoopPrefs.companionPresence` (excluded from `.noopbak`), lazy `NoopApplication.companion`, one guarded `WhoopBleClient.onCompanionAppeared` entry point (zero changes to `ReconnectPolicy`/`ReconnectBackoff`, zero new BLE writes, zero network), `AppViewModel` wiring with disable-on-archive, and the Strap Hub `Companion Presence` switch row (`GooseUi.kt`, `GooseStrapMoreSettings.kt`). Added `CompanionPresenceControllerTest.kt`, `CompanionPresenceApiLevelTest.kt`, `CompanionReconnectWiringTest.kt`, and `GooseStrapCompanionReadoutTest.kt`.
- Divergence, w24-stream-arm (WBS W2.4; issues #104, #105): headless ledger-only selective stream re-arm recording and realtime-armed intervals beside sleep with zero `Packages/**`, zero `noop-core.sqlite`, zero UI edits, zero new opcodes, and zero send-decision coupling from `#105`. Added pure Kotlin `ble/ledger/StreamArm.kt` (`ArmStream`, `StreamRequest`, `StreamArm`, `ArmRequestRecord`, `RawArmedInterval`, `ReArmDiff`, `StreamArmLog`, `StreamArmCodec`, `StreamArmTracker`, `censorOrphan`) and `ble/ledger/ArmedIntervals.kt` (`ArmedInterval`, `SleepWindow`, `SleepOverlapResult`, `TotalSleepOverlapResult`, `ArmedIntervals`); extended `protocol/Framing.kt` (`Reassembler.feedTimed` carrying `firstFragmentElapsedMs` while preserving `feed` source compatibility), `ble/ledger/LinkLedger.kt` (`DB_VERSION = 5` additive local-private `streamArmJson`, `restoreFrom` across `v1..v5`, conservative `lastObsMs` orphan censoring, `LinkLedgerExport.toRedactedJson()` byte-for-byte unchanged), and `ble/WhoopBleClient.kt` (stack-acceptance recording in `drainWriteQueue`, unsent `TOGGLE_REALTIME_HR` queue collapsing, WHOOP 4.0 connect/keep-alive duplicate-ON guard, in-memory `lastArmedStreamsByDevice`, bonded gate on `startGroundTruthImuCapture`, and `clearGroundTruthImuWant`). Extended `SyntheticStrap.kt` (opt-in `simulateStreams`, default off) and `SyntheticStrapGattOps.kt` (`stop()`). Added `StreamArmTest.kt`, `ArmedIntervalsTest.kt`, and `ReArmRecordClientTest.kt`.
- Divergence, w24-stream-arm (WBS W2.4; issues #104, #105): added headless selective stream re-arm recording and sleep-overlap calculations in `ble/ledger/StreamArm.kt` and `ble/ledger/ArmedIntervals.kt`. `WhoopBleClient.kt` records acceptance at the GATT write boundary and collapses unsent realtime HR edges; `protocol/Framing.kt` preserves fragment ingress through reassembly, and `Whoop5RawImu.kt` shares its shape check with the observer. `LinkLedger.kt` stores the bounded private stream log in schema v5; the redacted export excludes it. Added `StreamArmTest.kt`, `ArmedIntervalsTest.kt`, and `ReArmRecordClientTest.kt`, with opt-in stream simulation in `SyntheticStrap.kt` and `SyntheticStrapGattOps.kt`. No UI, Swift, new opcodes, or sleep-to-transport feedback.
- Divergence, w44-ts-source (WBS W4.4; issues #92, #93, #94, #101): additive GRDB migration `v92-ts-source` adds snake_case `ts_source` (`DEFAULT 'unknown-legacy'`, 5-value `CHECK`: `phone-receipt`, `strap-clock-corrected`, `strap-clock-raw`, `imported`, `unknown-legacy`) and `recv_ms` (positive integer, required for `phone-receipt`, `NULL` for `unknown-legacy`) on `hrSample` and `rrInterval`, plus ordinary-ROWID side table `hrSampleAlt (deviceId, ts, ts_source, bpm, recv_ms)` registered in `DeviceRegistryStore.deviceScopedTables`, `TimestampHeal`, `RoomStoreAdoption.sharedTables`, `DeviceRegistryDao`/`DeviceRegistry`, and `schema_oracle.json`. Compile-time required `WriteClock` (no legacy case, no default) in Swift (`TimestampSource.swift`, `StreamStore.swift`, `StandardHRMapping.swift`, `OuraStreamMapping.swift`, `Collector.swift`, `Backfiller.swift`, `RawHistoryArchive.swift`, `CoreDemo.swift`) and Kotlin (`TsStorageSource.kt`, `WhoopDao.kt`, `CoreWhoopDao.kt` hand-edited because `Tools/gen_core_dao.py` is not vendored, `WhoopRepository.kt`, `WhoopBleClient.kt` single-read `recv_ms`, `StandardHrSource.kt`, `HuamiHrSource.kt`, `SourceCoordinator.kt`, `Backfiller.kt`, `RawHistoryArchive.kt`, `CaptureImporter.kt`, `ActivityFileImporter.kt`, `DemoSeeder.kt`, `AppViewModel.kt`); `CoreWhoopDao.kt` `insertHr`/`insertRr` use `ON CONFLICT(...) DO NOTHING` so constraint violations raise rather than silently dropping; write-once provenance preserved across R-R promotions; order-independent `hrSampleAlt` coexistence (never over `unknown-legacy` primary) with derived `hrDifferingSeconds` SQL read (zero `noop_link_ledger.db` bump, zero UI edits). Added `TimestampSource.swift`, `TimestampSourceTests.swift`, `InsertClockTestSupport.swift` (test-only helpers), `TsStorageSource.kt`, `TsSourceStoreTest.kt`, `LiveWriterTsSourceTest.kt`, and `NoopCoreCheck` Case 12.
- Divergence, peek mode vs opt-in ACK 23 standalone drain (wo-offload-peek, #64): 100% Kotlin-only offload ledger and durability-first ACK 23 architecture with zero `Packages/**`, `noop-core.sqlite`, `LinkLedger.kt`, or `GooseUi.kt` edits. Added `com.noop.ble.offload` (`CommittedChunk.kt` with private-constructor non-forgeable `CommittedChunk`/`WithheldChunk` minted solely by `ChunkCommitter.commit` after all 5 durability barriers; `HistoryAck23.kt` with private-constructor `Ack23Payload`, `[0x01]+token` positive and `[0x00, 0x00]` failure codec with zero production failure callers; `EndToken.kt` bounded by `Framing.payloadLimit` plus empty production `EndTokenLayoutRegistry` emitting `"unavailable"` and `ExpectedCountCheck`; `RawChunkArchiveSink.kt` + content-hashed `RawOutboxChunkArchive` `batchId = "hist-$deviceId-$trim-$digest8"`; `HistoryOffloadLedger.kt` + `SqliteHistoryOffloadLedger.kt` on standalone `noop_history_offload.db` v1 with WAL + `PRAGMA synchronous=FULL`, read-only `HistoryOffloadLedgerReader` seam, and `goose-offload-ledger-v1` redacted JSON export; `OffloadSummary.kt`, `ImplausibleTsCause.kt`, `OffloadEndClassifier.kt`, `HistoryServedLatch.kt`, `ExternalTrimDetector.kt`). Wired into `Backfiller.kt` (split `last_end_seen` / `last_ack_sent` cursors migrating legacy `strap_trim` to `last_end_seen` only, `ack23Enabled` default `{ false }`), `WhoopBleClient.kt` (passes `ack23Enabled = { historyAckAllowed() }`, unconditionally refuses direct `send(HISTORICAL_DATA_RESULT, ...)`, makes `sendHistoryAck(Ack23Payload)` sole opcode-23 owner with enqueue-time and queue-drain-time gate + generation fencing, stamps `lastSyncAt` only on `ACK && history_complete` and `lastPeekAt` on peek, fixes `GET_DATA_RANGE` `ZERO_BODY` handling, issues one bounded 2 s read-only post-attempt `GET_DATA_RANGE` for `range_after`, and sends best-effort `ABORT_HISTORICAL_TRANSMITS (20)` on cancel/disconnect/shutdown), `NoopPrefs` (`KEY_LAST_PEEK_AT`), `SystemHealthEvaluator.kt`, `GooseMaintenanceEngine.kt`, and Strap Hub `HISTORY` panel (`ui/goose/GooseStrapHistory.kt`, `ui/goose/GooseStrapMoreSettings.kt`). Added `test/java/com/noop/ble/SyntheticStrapHistory.kt` (Kotlin re-expression of the Apache-2.0 offload simulator model in `third_party/whoop-rs-sim/src/sim.rs`, commit `36e5be95e67e4f9eb78a1af062ee3fa26bdd8221`), 7 synthetic fixtures under `test/resources/offload/`, and unit/Robolectric tests.
- Divergence, w25-gap-census (WBS W2.5; issue #102): pure headless Kotlin daily live-HR gap census (`analytics/DailyGapCensus.kt` and `test/java/com/noop/analytics/DailyGapCensusTest.kt`) with zero `Packages/**`, zero database migrations, zero BLE/UI edits, and zero Android framework dependencies. Computes DST-safe `LocalDayWindows` live-HR (`phone-receipt` only) gaps with midnight duration conservation, fail-closed wear/host-idle event pairing, connected-interval-subtracted link-ledger cause attribution with strict disconnect-reason allowlisting, and 5-cause precedence (`off-wrist > app-killed > phone-asleep > link-down > unknown`), keeping `phone-asleep` synthetic-proven until a host Doze/device-idle emitter exists.
- Divergence, w45-acquisition-export (WBS W4.5; issue #107, migration-free part of #65): `AcquisitionExport.kt` streams a deterministic acquisition ZIP from read-only v92 HR/R-R projections and existing redacted ledgers. JSON text is checked for raw and decoded MAC/serial patterns before writing. `GooseStrapMoreSettings.kt` stages the complete ZIP privately before copying to supported local SAF providers with best-effort destination cleanup. No Swift, database schema, BLE or network changes. `AcquisitionExportTest.kt`, `test/resources/acquisition_export/schema.json` and `TsSourceStoreTest.kt` cover the ZIP and storage contract.
- Divergence, w52-hrv-rhr (WBS W5.2; issue #66): always-on shadow nightly HRV (clean-room Lipponen & Tarvainen 2019 artefact classifier and immutable-footprint gap-aware corrector) and named decimal RHR (`rhr_low5`, `rhr_low30`) engine in Swift (`Packages/StrandAnalytics/Sources/StrandAnalytics/HRVArtefacts.swift`, `NightlyVitals.swift`) and Kotlin (`android/app/src/main/java/com/noop/analytics/HrvArtefacts.kt`, `NightlyVitals.kt`), wired strictly as shadow `metricSeries` keys under `<owner>-noop` in `Packages/StrandCore/Sources/StrandCore/DailyAnalysis.swift` with stale-shadow clearing on refusal. Zero `noop-core.sqlite` migrations, zero JNI/C-ABI/BLE/network changes, unit-neutral `rrScale = 1.0`, and zero impact on shipped `daily.avgHrv`, `daily.restingHr`, `ChargeBaselines`, or `my-whoop` rows (proven by `NoopCoreCheck` Case 13). Updates stale header comment in `HRVAnalyzer.swift` and honest PPG-derived HRV note in `NoopLimitationsScreen.kt`. Added Swift/Kotlin unit test suites (`HRVArtefactsTests.swift`, `NightlyVitalsTests.swift`, `HrvArtefactsTest.kt`, `NightlyVitalsTest.kt`) and dual-side parity oracle `android/app/src/test/resources/core_parity/HRVAnalyzer.hrv_rhr.json` (verified by `CoreParityOracleTests.swift`, `NoopCoreCheck.swift`, and `CoreParityTest.kt`).
- Divergence, goose-shell-return (item #65): removes the one-way `"Open NOOP Forge"` full-shell switch from `GooseStrapMoreSettings.kt` and replaces `GooseLegacyBridge.switchToLegacyForge` with `GooseLegacyBridge.returnToGoose` (`GooseUi.setEnabled(context, true)` + `ForgeUi.restart(context)`), wired as a 1-tap `"Return to Goose UI"` escape hatch in `ForgeSettings.kt` (`Hub` and `NewDesignHub`) and Classic `SettingsScreen.kt` (top banner when stranded and About switch row). Hosted utility sub-pages remain intact. Added `GooseShellReturnTest.kt` and extended `GooseNoForgeBounceGuardTest.kt`.
- Divergence, w54-charge-provenance-replay (WBS W5.4; issue #68): freezes canonical Swift Phase B Recovery/Charge as `recovery-v1` with deterministic SHA-256 constants fingerprint, explicit baseline domain tagging, 12-code typed missing-Charge reasons, finite-perturbation `±1σ` sensitivities, and two strictly isolated shadow challengers (`lnRmssd7v60`, `madDeadzone`) across Swift (`ChargeModel.swift`, `ChargeProvenance.swift`, `ChargeChallengers.swift`) and pure Kotlin twins (`ChargeModel.kt`, `ChargeProvenance.kt`, `ChargeChallengers.kt`), pinned by 4 dual-side parity oracle JSONs verified in both `NoopCoreCheck` (Case 14) and `CoreParityTest` (`chargeOraclesCannotDisappear`). Zero SQLite/GRDB migrations (`v92-ts-source` unchanged): persists `charge_*` and `challenger_*` keys atomically via `DailyAnalysis.swift` (`persistComputedScores(replaceMetricKeys:)`) and `coreHostState` (`charge.model.active`, `charge.provenance.schema`, `charge.baselines.recalSnapshot`), adds read-only RPCs `read.chargeProvenance` and `read.chargeProvenanceRange` (leaving `read.day`, `charge.drivers`, `charge.usualRange` byte-identical), seeds synthetic provenance states in `CoreDemo.swift`, fixes `RecoveryScorer+Trace.swift` discordance logging & counterfactual saturation, fixes `ChargeBaselines.swift` C01 calendar-age & C02 fever-excluded handoff, fixes `NoopCoreCheck.swift` `expectClose` NaN rejection, fixes `GooseDeepDives.kt` `"Heart rate variability"` -> `"hrv"` routing and `GooseActionFlows.kt` journal fever threshold, enhances `GooseChargeBreakdownSheet` + Recovery `BASELINES` panel via pure `GooseChargeProvenanceText.kt`, and adds local SAF-only `Charge Provenance CSV` export (`ChargeProvenanceCsv.kt`, `charge_provenance/schema.json`, `ChargeProvenanceCsvTest.kt`). Legacy `RecoveryScorer.kt`, `ChargeBaselines.kt`, `RecoveryDrivers.kt`, and `ChargeDrivers.chargeDrivers.json` remain untouched.
- Divergence, rc-h4-1a-daily-driver (RC-H4.1 Slice 1): fixes the raw-ms vs `ln(RMSSD)` domain mismatch in `StrandCore/DailyAnalysis.swift` `ownNights` (and unions `StoreReader.computedReadIds` for `priorOwnRows`); surgically backports the Health Connect delta export ledger from `DX23876/noop` commits `961d0d40d` and `ed6693fa0` (`WhoopStore/HealthSyncState.swift`, `NoopCore/CoreHealthExport.swift`, `CoreCall.swift` `health.planExports`/`commitExports`/`invalidateExports`, `ingest/HealthExportLedger.kt` via `CoreRuntime.call`, `HealthConnectWriter.kt`, `MainActivity.kt` `KEY_HC_FULL_WRITE_AT`, `AppViewModel.kt`, `WhoopHistoryStore.kt`) with zero SQLite migrations, omitting upstream's connect-time `broadcastHr`/`LinkOnce` hunk to preserve default-OFF `strapSettingWritesEnabled`, and adding Health Connect SDK record range guards (`HRV`, `RHR`, `SpO2`, `Resp`, `VO2 max`), chunked daily vital inserts, and PII-safe exception/SDK-frame telemetry; fixes all 3 WHOOP MG ECG turn-on probe report copy bugs across `WhoopConfigProbes.kt`, `WhoopCaptureCoordinator.kt`, `WhoopFrameDecoder.kt`, `Whoop5EcgProbe.kt`, and Swift twin `Whoop5EcgProbe.swift`. Added `CoreHealthExport.swift`, `CoreHealthExportTests.swift`, `HealthExportLedger.kt`, `HealthExportLedgerTest.kt`, `HealthConnectWriterTest.kt`, and `EcgProbeReportCopyTest.kt`.
- Divergence, rc-h4-1b-background-pacing (RC-H4.1 Slice 2): surgically backports `DX23876/noop` PolyForm NC commits `4a008ff21` and `b1ac9f2aa` for post-offload day reuse, skip-if-unchanged, `getrusage` CPU telemetry, and background pacing/spacing with zero SQLite migrations (reusing existing SQLite `coreHostState` for `DailyAnalysis.analyzeWatermarkKey` via `CoreAnalysis.Host` with per-store isolation): adds `StrandCore/RescoreBackgroundPolicy.swift` (`backgroundSpacingSeconds = 1800`, 10s/10s CPU pacing), makes `DailyAnalysis.analyzeWatermarkKey` public, adds `CoreAnalysis.Settings.afterOffload`, `CoreAnalysis.PassLog` + `re-score: cost cpu=...` (`analysis.passLog`), `CoreAnalysis.Background` (`analysis.background`), and Goose's non-hanging `ShadowSession.AnalysisReceipt` deferral guard (settling blocked `analyzeAndWait` receipts immediately with `false` and clearing `owed.completions` before stashing `owed`); exposes `CoreRuntime.passLogSink` and `CoreRuntime.flushPassLog` on `:ble-native` without adding public top-level symbols, adds off-Main daemon-executor `CoreForeground.kt` installed in `NoopApplication.kt`, wires `afterOffload = true` and strap-log pass-log drain in `WhoopHistoryStore.kt` / `WhoopClientAssembly.kt` / `CoreAnalysis.kt`. Added `RescoreBackgroundPolicy.swift`, `CoreAnalysisBackground.swift`, `CorePostOffloadPassTests.swift`, `CoreForeground.kt`, `CoreForegroundTest.kt`, and `CoreShadowPassLogTest.kt`.
- Divergence, r6-01b1-pkgs (R6-01b-1): adds the pure-Swift `Packages/GooseBiohack` (GRDB 6.29.3 + StrandCore) and `Packages/GooseAppState` (GooseBiohack + StrandCore, no GRDB) skeleton packages under strict concurrency, and links both into `Packages/NoopCoreJNI/Package.swift` target `NoopCore` as path dependencies. No new remote dependency: `Packages/NoopCoreJNI/Package.resolved` is unchanged; the two new `Package.resolved` files copy its pins.
- Divergence, r6-01b2-catalog (R6-01b-2): the 20 clinical compound specs move out of `android/biohack-core/.../pk/PkCompoundCatalog.kt` into `Tools/compounds.json` (`catalogFormat` 1; each entry in the `BiohackJsonCodec.encodeCustomCompound` schema, no colours). `:biohack-core` copies it onto its classpath (`build.gradle.kts` `processResources`) and decodes it with stdlib-only `PkCompoundCatalogJson.kt`; the named constants (`CAFFEINE`, ...) become id lookups, so callers are unchanged. `PkCompoundCatalogJsonTest.kt` proves the file equal, field by field and byte for byte, to the frozen hand-written specs (`LegacyPkCompoundCatalog.kt`, test only). `Packages/GooseBiohack/Sources/GooseBiohack/Catalog/` gets the Swift models, `PkCompoundCatalog`, a `DoseWikiCatalogParser` port, and `CompoundsJSON.swift`, generated from the same JSON by the repo-root `tools/gen_compounds_swift.py` and gated by `scripts/check compounds-catalog` (run by `ios-guard`).
- Divergence, r6-01b3-pk (R6-01b-3): ports the 12 `biohack-core` PK engine files (`PkModels`, `PkSolver`, `PkEngine`, `PkEthanolModel`, `PkSteadyState`, `PkForecast`, `PkOverlapNotes`, `PkFoodBridge`, `PkReconstitutionMath`, `PkSimilarDayMatcher`, `DoseNight`, `Pharmacokinetics` with `DoseEvent`/`DoseStack`) to `Packages/GooseBiohack/Sources/GooseBiohack/PK/` as 13 Swift files (12 PK engine ports + PkKotlinCompat) in pure Swift, keeping the Kotlin operation order, tolerances, iteration caps and Java `Math.round` / `toLong` / `%.Nf` HALF_UP semantics; local days resolve only through an injected `PkZone` (fixed offset, transition table or explicit `TimeZone`), never the ambient zone. `Catalog/PkCompoundCodec.swift` now throws `DecodingError` on reversed ranges and on every Kotlin `init { require(...) }` invariant (`validate()` in `PK/PkModels.swift`). Swift Testing ports of the PK JVM tests, with exact `KaSolveResult.iterations` fixtures generated on the host JVM, live in `Tests/GooseBiohackTests/Pk*.swift`.
- Divergence, r6-01b4a-store (R6-01b-4a): ports `app/.../biohack/BiohackStore.kt` (interface, `BiohackJsonCodec`, `BiohackStoreValidation`, `InMemoryBiohackStore`, `SqliteBiohackStore`), `DoseCaptureRecord.kt` and `PendingFoodWrite.kt`, plus the record types they persist, to `Packages/GooseBiohack/Sources/GooseBiohack/Store/` in pure Swift: `async` actor stores, GRDB 6.29.3 (`DatabasePool` / `DatabaseQueue`, foreign keys on), the exact `goose_biohack.sqlite` v1–v5 DDL migrated on `PRAGMA user_version` (no `grdb_migrations`), `android_metadata` left untouched, files newer than v5 refused before any write, `onOpen` offset backfill on an injected `PkZone`, `VACUUM INTO` snapshots, and an `org.json`-compatible JSON layer (`OrgJson.swift`) so payload bytes match Android. `exportBackupJson` / `importBackupJson` (vault SHA, backup archive) are left to R6-01b-4b. Also closes R6-01b-3 review D34 B1 (32-bit Kotlin `Int` bounds; `PkForecast` saturates or throws instead of trapping on Int64 overflow), B2 (`PkThresholdOption` / `PkSpecOption` replace `Double??` / `PkCompoundSpec??`) and B3 (`JournalQuantity.isValid` checks ASCII bytes).
- Divergence, r6-01b4b-archive (R6-01b-4b): adds `Packages/GooseBiohack/Sources/GooseBiohack/Archive/` in pure Swift: a FIPS 180-4 `Sha256`, `JavaDoubleToString` (Android libcore / pre-JDK-19 `Double.toString` digit generation, now also behind `OrgJson`), `JavaCanonicalJSON` (`BiohackJsonCodec.canonicalizeJsonValue` / `jsonQuote`), `BiohackVaultCodec` (`exportVaultJson` / `parseAndVerifyVaultJson`, so both stores implement `exportBackupJson` / `importBackupJson` and all 73 `BiohackStore` methods), `GooseBackupPrefsCodec`, `FoodCutDigest` (`CoreBackup.journalFoodCut`, REAL read as `CursorWindow` `%g`) and `NoopBakArchive` (`DoseArchive.validate` / `resume` / `resumeOrSetAside`, export sidecars). Closes R6-01b-4a review D35 R2-B1 (a newer WAL file is refused without a checkpoint: a read-only connection takes the shared lock before the probe closes, since `sqlite3_db_config` is variadic and unavailable to Swift), R2-B2 (open bounded by a 2 s monotonic deadline, lock waits included), R2-B3 (interrupt rethrow test), R2-B4 (backfill read inside its `BEGIN IMMEDIATE`) and R2-B5. `Tools/parity_cases/biohack_store/` holds synthetic golden fixtures generated by the real Kotlin sources on the JVM (`generator/regenerate.sh`).
- Divergence, r6-01b6b-twin (R6-01b-6b): ports the 11 `android/biohack-core/.../twin/*` files to `Packages/GooseBiohack/Sources/GooseBiohack/Twin/` and `JournalSentenceParser.kt` + `SailingTelemetryEngine.kt` to `.../Journal/` in pure Swift (Kotlin `Float` world maths kept as `Float`, `Stats/SplitMix64` reused, the twin enums the store codec already held in `Store/TwinVaultState.swift` reused; Kotlin regexes run through ICU with Java's ASCII `\d \s \w \b` restored). `Tools/parity_cases/biohack_twin/` holds synthetic golden fixtures generated by the real Kotlin sources on the JVM (`TwinAndJournalGoldenFixtureTest.kt`); `StatsGoldenFixtureTest.kt` now re-checks all four `biohack_stats` fixtures by parsed value (D37 B2).
- Divergence, r6-01b5-parity (R6-01b-5): adds the unified 1,000-trace Kotlin->Swift parity pack `Tools/parity_cases/biohack/` (synthetic, generated by the real `biohack-core` sources on the JVM by `Biohack1000TraceParityGenTest.kt`, seed `0x60075E`) and its Swift checker `Packages/GooseBiohack/Sources/GooseBiohack/Parity/BiohackTraceParity.swift`, run by `GooseBiohackTests` and by `NoopCoreCheck biohack` from `scripts/check swift-core`. Closes the open R6-01 review debt: D34 B5 (`PkLocalDate.atStartOfDay` returns the gap transition instant), B6 (`PkFoodBridge` `\s` is Java's ASCII set), B7 (comment), D36 B3 (`GooseBiohack` declares ZIPFoundation 0.9.20 directly; `Package.resolved` unchanged), R2-B1 (`regenerate.sh` finds the `version "` line past `Picked up ...`), D37 B1 (`DailyTrialObservation.confounders` keeps first-seen order, set equality), D38 B1 (`Instant.parse` offsets capped at ±18:00), B2 (ledger keys compare as UTF-16) and B7 (`biohack_stats/README.md`).
- Divergence, r6-04a-ios-adopt (R6-04a): the donor `project.yml` is deleted (it named 17 paths that never existed; arch §0 fact 1) and replaced by `GooseiOS.yml` (targets `GooseiOS`, `GooseiOSWidgets`, `GooseiOSTests`, iOS 17) with `Config/Goose.xcconfig` (`BUNDLE_ID_PREFIX = io.github.creasybear`). New `GooseiOS/`, `GooseiOSShared/`, `GooseiOSWidgets/`, `GooseiOSTests/` and `Tools/prepare-ios-sideload-app.sh` adopt iOS plumbing from a second upstream, listed in "Upstream iOS adoption" below. `GooseiOS/Resources/Fonts/` copies the six OFL fonts from `android/app/src/main/res/font/` byte for byte, and `GooseiOS/Resources/Licenses/` copies `LICENSE`, `NOTICE`, `ATTRIBUTION.md` and the OFL / swift-crypto notices from `android/app/src/main/assets/licenses/`. Deferred to R6-04a-2 (they need local-package API that differs from upstream, or upstream app-layer types): `up:Strand/BLE/{BLEManager,FrameRouter,LiveState,SourceCoordinator}.swift`, `up:StrandiOS/Health/{HealthKitBridge,HealthWritebackBackgroundScheduler}.swift`, and the nine BLE source files that need `LiveState` (`FTMSSource`, `HrBroadcaster`, `HuamiHRSource`, `OuraLiveSource`, `PuffinFrameRecorder`, `StandardHRSource`, `LiveHRSource`, `PuffinDeepBufferLog`, `PuffinEventLog`). `PuffinExperiment.swift` and `Strand/App/GpsWorkoutRecorder.swift` are not adopted.
- Divergence, r6-03a-tokens (R6-03a): the goose design tokens (`GoosePrimitives` and `GooseTokens` roles with the Pure OLED and High Contrast variants and the Material scrim, `GooseType` roles and font families, `GooseSpacing`, `GooseShapes` radii, `GooseMotion`, the 12-slot compound palette, fixed slots and UTF-16 FNV-1a constants, `GooseSourceLabel` footer labels and `GooseGlossary` terms) are moved, not copied, into `spec/design-tokens.json`: the repo-root `tools/gen_design_tokens.py` parses the frozen Kotlin sources (failing on any symbol it cannot read) and also writes `Packages/GooseAppState/Sources/GooseAppState/Design/GooseDesignTokens.swift` and the synthetic `Tools/parity_cases/design/compound_slots_1000.json`, all gated by `scripts/check design-tokens` (run by `ios-guard`). The one value not in Kotlin is the iOS footer label `Apple Health` for `HEALTH_CONNECT` (R6 iOS architecture §2.2). `GooseCompoundSlotResolver.swift` ports `GooseCompoundColors.canonicalKey`/`slotFor` with Kotlin `trim()` whitespace, UTF-16 key comparison and `Int32` wrap. `DesignTokensParityTest.kt` (JVM, reads the live Kotlin objects) and `DesignTokensParityTests.swift` each prove the JSON both ways and 1000/1000 fixture slots.
- Divergence, r6-04a2-ble-health (R6-04a-2): adopts the BLE and HealthKit files R6-04a deferred, adapted to the local `Packages/` APIs without editing them (rows below). CoreBluetooth moves off the main queue (arch §0.7 b): `BLEManager` and `StandardHRSource` create their centrals on the serial `io.github.creasybear.goose.ble.queue`, and the new `BLEDelegateRelay` (`GooseiOS/Transport/GooseTransportAdapters.swift`) replays each callback on the main actor in arrival order, copying `characteristic.value` on the BLE queue first so a fast offload cannot overwrite a frame before it is handled; the restore id is `io.github.creasybear.goose.ble.central` (§0.7 a). Upstream app-layer types are replaced by compact Goose stand-ins in the same file (`TestCentre` and `PuffinExperiment` read off, `InactivityPrefs` off, `StorePaths` keeps the strap store in the app's own Application Support, `DeviceRegistry` with off-main registry writes), `GooseiOS/App/GooseHost.swift` (nonisolated `stamped`/`postInactivity`/`appVersion` for upstream `AppModel`/`AppChangelog`) and `GooseiOS/Health/GooseHealthRepository.swift` (the strap-store reads `HealthKitBridge` needs, for upstream `Repository`). Trimmed, not adopted: Oura (`OuraLiveSource`, the ring wear/battery state, the Oura branches of `SourceCoordinator`), the FTMS, Huami and Polar-debug sources, the Puffin capture logs, `IntelligenceEngine`'s re-heal flag, `HealthSyncStats`, GPS routes, hydration and caffeine import, and `HrBroadcaster` (nothing references it). `HealthKitBridge` reads or writes Health only while `HealthAccess.status()` is `.available` and scores a workout with the frozen static `StrainScorer.strain(_:maxHR:lowIntensity:)`. `GooseiOS.yml` adds the local `StrandImport` package (`HealthWriteback`). `ATTRIBUTION.md` (and its bundled copy) gains the `inter.ttf` SHA-256.
- Divergence, r6-04a2-strap-forbidden (R6-04a-2 round 2, D0; the iOS twin of `wo-strap-forbidden` and `wo-never-send`): `GooseiOS/Transport/Commands.swift` drops `WhoopCommand.rebootStrap` (29), `powerCycleStrap` (32) and `RebootProbeVariant`; `BLEManager.swift` drops `rebootStrap()`, `rebootProbe(_:)`, `sendRebootFrame`, the reboot trail and its timers, and `.rebootStrap` from the WHOOP 5 allowlist; `LiveState.swift` drops `rebootInProgress`. `BLEManager.send` refuses, before any framing and for every family, each opcode in `GooseBleSendPolicy.forbiddenOpcodes` (`GooseiOS/Transport/GooseTransportAdapters.swift`), the same 18 as Android `CommandSendPolicy.FORBIDDEN` (25, 29, 32, 33, 36-38, 45, 83, 99, 142-144, 155-159). The only other `writeValue` calls in `GooseiOS/Transport` send fixed frames (the WHOOP 4 bond `GET_BATTERY_LEVEL` and the family client hello). `FrameRouter`'s log-only reboot-ack line is kept unchanged. Round 2 also: `HealthAccess` owns the one Health share-type list (moved from `HealthKitBridge`) and reports `.available` when any of those types is granted (upstream's resume rule); the background write-back task id is the fixed literal `io.github.creasybear.goose.healthwriteback` in both `HealthWritebackBackgroundScheduler.swift` and `GooseiOS/Resources/Info.plist`, so a SideStore bundle-id rewrite cannot split them; `GooseHealthRepository` shares one in-flight store open and logs a failed one; `DeviceRegistry` runs its write-and-reload steps one after another.
- Divergence, r6-03b-metal-canvas (R6-03b): new `GooseiOS/Design/` ports the Neural-Cortex instruments to iOS 17 on top of `GooseAppState` tokens and `GooseBiohack` maths, reading the frozen Kotlin as reference only. `Design/Field/GooseField.metal` is `GOOSE_FIELD_AGSL` (`GooseFieldShader.kt:758-990`) as a SwiftUI `[[stitchable]]` colour effect: the AGSL data texture becomes a `.floatArray` of the shader's own coarse+fine decode (`PkFieldPacker.swift`, `512 x 2 x 4 = 4,096` floats because Kotlin `FIELD_SAMPLE_COUNT` is 512; the R6 brief's `256`/`2,048` is an arithmetic slip), `inversesqrt` becomes `rsqrt`, and `fragCoord` is `position * displayScale` so every pixel constant keeps its Android meaning; the tonemap is the code's `(col * 1.4) / (1.0 + col * 1.15)` at `:986`, not the KDoc. `SpectralFieldView`, `ThermalFluxFieldView`, `CausalInterferometerView`, `GooseTwinDialApertureView` and `GoosePondSceneView` port `SpectralField.kt`, `ThermalFluxField.kt`, `CausalInterferometer.kt`, `GooseTwinDialAperture.kt` and `GoosePondScene.kt` (extended with props, combo whispers, gesture particles, landmarks, cameos, wakes and weather in r6-03b2-twin-pond below). `GooseSwiftUITheme.swift` is the only colour/type/motion adapter. `GooseiOSTests/FieldShaderContractTests.swift` (swift-testing) pins packing, shader ABI, tonemap parity, token mapping, the Monument clamp and paused timelines.
- Divergence, r6-03b2-twin-pond (R6-03b-2, D45-1): `GooseiOS/Resources/Twin/goose_twin_atlas.png` and `goose_pond_tiles.png` are byte-identical copies of the Android `drawable-nodpi` atlases (the project's own generated art, `tools/build_goose_twin_atlas.py` / `build_goose_pond_atlas.py`), bundled as a `Twin` folder resource in `GooseiOS.yml` and decoded by `GooseRaster.loadAtlasPng` from the stored bytes (no colour management). `GooseTwinDialInteraction.swift` and `GoosePondLivingWorld.swift` port the rest of `GooseTwinDialAperture.kt` and `GoosePondScene.kt`: socketed and state props, state motes, eye micro-life, honk / combo / pet / portal bursts, the 3-tap combo and its whisper (`compileDeadpanComboWhisper` without the 24 h scrub branch, as `FieldFocusState` has no iOS port), the crouch-then-leap long press, and the pond's landmarks, reticles, flora, cameos, dinghy, swim V-wakes and Still/Breeze/Rain weather (Kotlin has no other weather). Gesture piezo cues leave `Design/` through `onPiezoCue: (GoosePiezoPatch) -> Void` for the host to play (R6-04b). Not ported: the 400 ms rim colour crossfade, the pond's drag caustic wake, feed crumbs and particles (host-session state in `GoosePondWorldOverlay.kt`).
- Divergence, r6-04b-ios-screens (R6-04b; D43, D44-1, D47, D37 B6): new `GooseiOS/App/` composition root (`GooseAppModel`, the off-main `GooseStoreCoordinator` actor owning `goose_biohack.sqlite` in the App Group store directory with GRDB suspension notifications posted on `scenePhase == .background`, `GooseSnapshotBundle`/`GooseLiveInputs` building the five `GooseAppState` snapshots from the demo seed or the phone's stores, `GooseTwinHost` stepping `GooseTwinStateMachine`/`GoosePondWorldEngine`, and `GooseStrapLink`, the only `BLEManager` construction, reached from More or a remembered pairing, never at cold launch) and new `GooseiOS/Screens/{Today,Doses,Food,Trends,More,Common}` (Goose's own screens; the Kotlin screens were read as reference only). The temporary `GooseTheme`/`GooseAppHost` are deleted. Strap writes: `BLEManager.send` also refuses history ack 23 and the persistent setting writes 77/119/120/140 unless the owner turned on `goose.ble.history_ack_enabled` / `goose.ble.persistent_writes_enabled` (both default off, Android `NoopPrefs.historyAckEnabled` / `CommandSendPolicy.PERSISTENT_SETTING_WRITES` parity, the verified 120 undo of a disable run still allowed), and `ackHistoricalChunk` and the `Backfiller` ack closure skip the ack while it is off; `Info.plist` drops the unused `$(PRODUCT_BUNDLE_IDENTIFIER).rescore` task id. `GoosePiezoPlayer` refuses non-finite custom params and always restarts its node. Design fixes: blank combo lines whisper nothing, a combo without a handler replays the honk path, the honk cue resolves after the host's post-tap step, Kotlin `maxOf` NaN, an exact frame-change `TimelineSchedule` for the dial, pond display-rate redraws only while a touch ripple ages, no throwaway interferometer box. `GooseiOS.yml` adds the `GooseiOSUITests` XCUITest bundle (not an app extension).
- Divergence, r6-ios-health-startup (PR #322): Goose-original. `GooseAppModel` no longer reads Apple Health status in `init`; `HealthAccess.currentStatus()` runs the blocking HealthKit status call on a private serial queue, and the model shows "Checking" until one automatic read (at most one in flight plus one coalesced follow-up) or an explicit request lands, newest first; a request answer overtaken by a foreground read asks for one fresh read after it. New files: `GooseiOS/App/GooseUITestHealthGate.swift` (Debug-only UI-test hold, released by a Darwin notification), `GooseiOSTests/GooseHealthStatusStartupTests.swift` and `GooseiOSUITests/GooseHealthStartupUITests.swift` (synthetic, demo seed only). `HealthKitBridge` and `HealthWritebackBackgroundScheduler` are unchanged.
- Also imported: `Packages/` and `Strand/Resources/Localizable.xcstrings`, same paths. The 194 symlinks under `Packages/NoopCoreJNI/{Sources/NoopCore/Shared,Tests/NoopCoreTests}` are kept as symlinks (manifest hash is the git blob of the link target), except `WhoopImporter.swift` (Wave 1A) and `DaytimeStressMode.swift` + `LiveEffortScore.swift` (Wave 1 audit fix) under `Packages/NoopCoreJNI/Sources/NoopCore/Shared/` which were materialized as regular files. 193 originally pointed into `Strand/` (182) and `StrandTests/` (11); those 193 files are imported byte-identical at their donor paths (wo-import-strand), nothing else from either directory. The remaining link points at `Packages/StrandDesign`.

`scripts/check provenance` verifies every file under `noop-android/` other than this one against the manifest below (git blob hash, no extra, no missing), and that every symbolic link resolves to a file inside `noop-android/` that the manifest lists. `scripts/check licence` compares the notice files against the Required Notice lines below.

## Upstream iOS adoption (R6-04a)

- Source repository: https://github.com/ryanbr/noop (PolyForm Noncommercial 1.0.0 lineage, same `LICENSE`/`NOTICE` as the donor; the adopted files carry no per-file header)
- Commit: 2a1de7609843b095505274ad6fc811757210be80
- Each row: local path, upstream path, upstream git blob sha1, change. The local blob hash of every file is in the manifest below.

| Local | Upstream | Upstream blob | Change |
|---|---|---|---|
| `GooseiOS/Transport/BackfillPolicy.swift` | `up:Strand/BLE/BackfillPolicy.swift` | `2dca7386b069c10019e575db4087ab8bd788da1e` | verbatim |
| `GooseiOS/Transport/ClientHelloOutcome.swift` | `up:Strand/BLE/ClientHelloOutcome.swift` | `2aa0ab992426007d5b15b09d684d6ca48c3a9566` | verbatim |
| `GooseiOS/Transport/Commands.swift` | `up:Strand/BLE/Commands.swift` | `e5b76c46718af2eb798be9d2df3f5a305a792068` | adapted (R6-04a-2 round 2, D0): `rebootStrap` (29), `powerCycleStrap` (32) and `RebootProbeVariant` removed |
| `GooseiOS/Transport/DisUnbondedRead.swift` | `up:Strand/BLE/DisUnbondedRead.swift` | `c0ec3eb30dc5dc8b3bed97bacf2a6054f81ace38` | verbatim |
| `GooseiOS/Transport/ExperimentalBrand.swift` | `up:Strand/BLE/ExperimentalBrand.swift` | `f810a7a847c71915cd19ef35f8b321d40e024aab` | verbatim |
| `GooseiOS/Transport/FirmwareAttribution.swift` | `up:Strand/BLE/FirmwareAttribution.swift` | `2fe40bf3533d9e5d6f59b18e0a3e4f0d27ba5539` | verbatim |
| `GooseiOS/Transport/GarminBroadcast.swift` | `up:Strand/BLE/GarminBroadcast.swift` | `aab27b04d18427994dedeb4a9536f630ced0d409` | verbatim |
| `GooseiOS/Transport/GattCapability.swift` | `up:Strand/BLE/GattCapability.swift` | `57e34b87447399f64350808ac1d0441d1bb82deb` | verbatim |
| `GooseiOS/Transport/HelloSuppression.swift` | `up:Strand/BLE/HelloSuppression.swift` | `a7593d495319a0eb404fc4b317ca5c126b6e9375` | verbatim |
| `GooseiOS/Transport/HuamiHeartRate.swift` | `up:Strand/BLE/HuamiHeartRate.swift` | `9c221a0dfb8f9d2351d49261f7d4d4aa93c14a3a` | verbatim |
| `GooseiOS/Transport/LastSyncAttribution.swift` | `up:Strand/BLE/LastSyncAttribution.swift` | `0dab1929b97dbc27ba829ca8e821d6f6e01e872c` | verbatim |
| `GooseiOS/Transport/LiveHeartRateReadability.swift` | `up:Strand/BLE/LiveHeartRateReadability.swift` | `2feb754908d2eafe7d876664b93f1345b021764a` | verbatim |
| `GooseiOS/Transport/OuraActivityDump.swift` | `up:Strand/BLE/OuraActivityDump.swift` | `e63af143448b1fc9c4a80cf9f6c3ed034acebc4c` | verbatim |
| `GooseiOS/Transport/OuraMotionDump.swift` | `up:Strand/BLE/OuraMotionDump.swift` | `039812a3a6a6fa5bb7a164d738a0a417cda74b25` | verbatim |
| `GooseiOS/Transport/OuraRawDump.swift` | `up:Strand/BLE/OuraRawDump.swift` | `de9d135a04163f2e8fce78d9b5e159ed6a796b2e` | verbatim |
| `GooseiOS/Transport/OuraRealStepsDump.swift` | `up:Strand/BLE/OuraRealStepsDump.swift` | `012d5d5143c5090f432d55cf92c5aa4e498acdbf` | verbatim |
| `GooseiOS/Transport/PendingConnectReplay.swift` | `up:Strand/BLE/PendingConnectReplay.swift` | `8e78f500c968c48f50811a9d3484b5a6ef0ca4ad` | verbatim |
| `GooseiOS/Transport/PendingSyncDiagnostic.swift` | `up:Strand/BLE/PendingSyncDiagnostic.swift` | `ab84f4d8a8ed963e1c202d21f7ab61b36430f734` | verbatim |
| `GooseiOS/Transport/StandardHeartRate.swift` | `up:Strand/BLE/StandardHeartRate.swift` | `c1c57e8a57a5bfeda65ce21d5aa0e579d35c9ea0` | verbatim |
| `GooseiOS/Transport/StrapLogArchive.swift` | `up:Strand/BLE/StrapLogArchive.swift` | `cbf112dc8c9d8f56336e193341f19f26963a06d6` | verbatim |
| `GooseiOS/Transport/StuckStrapDetector.swift` | `up:Strand/BLE/StuckStrapDetector.swift` | `c99a31cb0d999463e2f5ea52187b1d028ba07334` | verbatim |
| `GooseiOS/Transport/Whoop4BondAck.swift` | `up:Strand/BLE/Whoop4BondAck.swift` | `0e0bcf5571b6c31fd66bfe1ded278b4501660066` | verbatim |
| `GooseiOS/Transport/WhoopModel.swift` | `up:Strand/BLE/WhoopModel.swift` | `fb2be8a1126f3d7979a9b4467518322ffe479dd5` | verbatim |
| `GooseiOSShared/WidgetSnapshot.swift` | `up:StrandiOSShared/WidgetSnapshot.swift` | `d7fab6051fe8e1701beb754cab4d95fe767c5716` | adapted: HR/stress trace fields and helpers dropped (`HrTrace`/`StressTrace` not adopted); fallback group `group.io.github.creasybear.goose`; storage key `goose.widget.snapshot`; assert only under `#if DEBUG`; `resolveSuiteName` public; `storeDirectory()` private-container fallback added; `sharedDefaults()` added (R6-04b) |
| `GooseiOSShared/GooseDoseActivityAttributes.swift` | `up:StrandiOSShared/LiveActivityAttributes.swift` | `b7798294ad7e2055bb318fc49f64618ae8d85909` | pattern only: new Goose type in the same Codable, optional-with-default shape |
| `GooseiOSWidgets/GooseWidgetBundle.swift` | `up:StrandiOSWidgets/NOOPWidgetBundle.swift` | `b688369f1d7c1b41a13984c346832be885356c40` | pattern only: `@main` WidgetBundle with one Goose placeholder widget |
| `GooseiOSWidgets/Info.plist` | `up:StrandiOSWidgets/Info.plist` | `af3e062e39baad362d44a990d97700ab4a08dead` | `CFBundleDisplayName` NOOP to Goose |
| `GooseiOSWidgets/GooseiOSWidgets.entitlements` | `up:StrandiOSWidgets/NOOPWidgets.entitlements` | `1f522971693d40443637228e8bf297c7489d2120` | verbatim, renamed |
| `GooseiOS/Resources/Info.plist` | `up:StrandiOS/Resources/Info.plist` | `10b0a7681c3512c9b4493e73041c8dd5449433e8` | adapted: Goose name, `goose` URL scheme, no coach/Oura/location/microphone/speech/file-sharing keys, `UIAppFonts`; `BGTaskSchedulerPermittedIdentifiers` lists the fixed `io.github.creasybear.goose.healthwriteback` |
| `GooseiOS/Resources/GooseiOS.entitlements` | `up:StrandiOS/Resources/NOOP.entitlements` | `a1745ec7d384550764213dc2b1692e8044a8e2a6` | adapted: no `healthkit.background-delivery`, matching the sideload script |
| `Tools/prepare-ios-sideload-app.sh` | `up:Tools/prepare-ios-sideload-app.sh` | `b7bbe82c658881f60d8c96e9668b5896fcbb8b6b` | one line changed: `WIDGET=$APP/PlugIns/GooseiOSWidgets.appex` |
| `GooseiOS.yml` | `up:project.yml` | `a9b2225bd1159e7c72e659598a26d2dffaa94be1` | pattern only: new spec |
| `GooseiOS/Transport/BLEManager.swift` | `up:Strand/BLE/BLEManager.swift` | `495ec15fda516ebf7ae72851a38477d3131f54dd` | adapted: restore id `io.github.creasybear.goose.ble.central`; centrals on `GooseBLE.queue` through `BLEDelegateRelay` (conforms to `BLERelayTarget`, `didUpdateValueFor` takes the value copied on the BLE queue, `p.delegate` is the relay); `import StrandCore`; `ingestStandardHR(atRecvMs:)`; `GooseHost` for `AppModel.postInactivity`/`AppChangelog.currentVersion`; Puffin capture logs and the `IntelligenceEngine` re-heal call dropped; `pendingManualSyncTTL` nonisolated (Swift 6.3 default-argument isolation); D0: reboot API and trail removed, `send` refuses `GooseBleSendPolicy.forbiddenOpcodes` first; D43 (R6-04b): `send` also refuses 23 and 77/119/120/140 behind the owner opt-ins, and both history-ack sites skip while the ack is off |
| `GooseiOS/Transport/FrameRouter.swift` | `up:Strand/BLE/FrameRouter.swift` | `ac43f2b3e6e4c453a1960c5cbb9fef61e76d1f1f` | adapted: `AppModel.stamped` to `GooseHost.stamped` |
| `GooseiOS/Transport/LiveState.swift` | `up:Strand/BLE/LiveState.swift` | `266740857a7b0560f9657527d4266462802ffe04` | adapted: `OuraProtocol` import and the Oura ring wear/battery state dropped; `AppModel.stamped` to `GooseHost.stamped`; the iOS log-header lines from `IOSDiagnostics`/`HealthSyncStats` (not adopted) dropped; `rebootInProgress` removed |
| `GooseiOS/Transport/SourceCoordinator.swift` | `up:Strand/BLE/SourceCoordinator.swift` | `fd296556bfaf9f9191a970f28eff3091aacb4e84` | adapted: Oura, FTMS, Huami and Polar-debug branches dropped (every non-WHOOP kind runs `StandardHRSource`); strap rows stored with `clock: .phoneReceipt` |
| `GooseiOS/Transport/StandardHRSource.swift` | `up:Strand/BLE/StandardHRSource.swift` | `d8c302a702f94d43851882036fe02595c9002213` | adapted: central on `GooseBLE.queue` through `BLEDelegateRelay` (was `queue: nil`, the main queue); Polar debug line and `PolarProtocol` import dropped; buffered rows carry the receive time |
| `GooseiOS/Transport/LiveHRSource.swift` | `up:Strand/BLE/LiveHRSource.swift` | `0c27e9a2b54aca9a577900c75038b49aa53e8e31` | adapted: only the `StandardHRSource` conformance |
| `GooseiOS/Transport/GooseTransportAdapters.swift` | `up:Strand/System/TestCentre.swift`, `up:Strand/Data/InactivityPrefs.swift`, `up:Strand/Collect/StorePaths.swift`, `up:Strand/Data/DeviceRegistry.swift`, `up:Strand/BLE/PuffinExperiment.swift` | `8259a379`, `85bb57ea`, `ebe77fe8`, `032d70a1`, `7b3a2e13` | pattern only: compact Goose stand-ins plus the new `GooseBLE.queue` and `BLEDelegateRelay` |
| `GooseiOS/Health/HealthKitBridge.swift` | `up:StrandiOS/Health/HealthKitBridge.swift` | `cb844c587f7471eda56bf454196dd023f7c20103` | adapted: gated on `HealthAccess.status() == .available`; `GooseHealthRepository` for `Repository`; frozen local `StrainScorer.strain(_:maxHR:lowIntensity: .counted)` for the method/sex call; GPS routes, hydration, caffeine and `HealthSyncStats` dropped (and their read/share types); the share-type list moved to `HealthAccess.shareTypes` |
| `GooseiOS/Health/HealthWritebackBackgroundScheduler.swift` | `up:StrandiOS/Health/HealthWritebackBackgroundScheduler.swift` | `398ac5e4a4e6b01c2ef1e461b87d6a0eab7504c4` | adapted: fallback id `io.github.creasybear.goose`; `HealthWritebackSchedulePolicy` (`2b4735ca`) inlined; no request unless `HealthAccess` is `.available`; task id is the fixed literal `io.github.creasybear.goose.healthwriteback` |
| `GooseiOS/Health/HealthExportMerge.swift` | `up:Strand/Health/HealthExportMerge.swift` | `65e5eb1a9a268948a709d58cad117d5944d568f7` | verbatim |
| `GooseiOS/Health/GooseHealthRepository.swift` | `up:Strand/Data/Repository.swift` | `3b05714075bcdcfa5adc219ca7622799fffc18c4` | pattern only: the five reads `HealthKitBridge` calls |

## Required Notice lines

The two lines as they appear, byte for byte, in the donor `LICENSE` and `NOTICE`:

```required-notice
Required Notice: Copyright 2026 NoopApp
Required Notice: Copyright 2026 DX23876 (NOOP Forge) – https://github.com/DX23876/noop
```

## Added files

Files under `noop-android/` that are not in the donor; `scripts/check provenance` requires each to exist and exempts it from the manifest.

```added
android/app/src/test/java/com/noop/update/NoUpdateNetworkTest.kt
android/app/src/main/java/com/noop/protocol/CommandSendPolicy.kt
android/app/src/test/java/com/noop/protocol/CommandSendPolicyTest.kt
android/app/src/test/java/com/noop/ble/SendForbiddenCommandsTest.kt
android/app/src/test/java/com/noop/ble/HistoryAckGateTest.kt
android/app/src/test/java/com/noop/ble/StrapSettingWritesGateTest.kt
android/app/src/test/java/com/noop/net/NetworkDefaultsTest.kt
android/app/src/test/java/com/noop/ble/SyntheticStrap.kt
android/app/src/test/java/com/noop/ble/SyntheticStrapTest.kt
android/app/src/test/java/com/noop/ble/SyntheticStrapGattOps.kt
android/app/src/test/java/com/noop/ble/SyntheticStrapClientTest.kt
android/app/src/test/java/com/noop/ble/WriteWatchdogTest.kt
android/app/src/test/java/com/noop/ble/StandardHrParserTest.kt
android/app/src/test/java/com/noop/ble/StandardHrLivePathTest.kt
android/app/src/main/java/com/noop/protocol/HelloDecoder.kt
android/app/src/test/java/com/noop/protocol/HelloDecoderTest.kt
android/app/src/test/java/com/noop/ble/LinkWireTest.kt
android/app/src/test/java/com/noop/ble/ReconnectWiringTest.kt
android/app/src/test/resources/linkstate/connect.json
android/app/src/test/resources/linkstate/bond-refusal.json
android/app/src/test/resources/linkstate/silent-history.json
android/app/src/test/resources/linkstate/reconnect.json
android/app/src/test/resources/linkstate/wire-bond-refused.json
android/app/src/test/resources/linkstate/wire-bond-accepted.json
android/app/src/test/resources/linkstate/wire-hello-without-os-bond.json
android/app/src/test/java/com/noop/ui/goose/GooseUiLogicTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseWhoopBridgeTest.kt
android/app/src/test/java/com/noop/ble/BluetoothRadioOffTest.kt
android/app/src/main/java/com/noop/data/ActiveDeviceResolution.kt
android/app/src/test/java/com/noop/data/ActiveDeviceResolutionTest.kt
android/app/src/main/java/com/noop/data/raw/RawOutboxCodec.kt
android/app/src/main/java/com/noop/data/raw/RawOutbox.kt
android/app/src/main/java/com/noop/data/raw/RawBundleExport.kt
android/app/src/test/java/com/noop/data/raw/RawOutboxCodecTest.kt
android/app/src/test/java/com/noop/data/raw/RawOutboxStoreTest.kt
android/app/src/test/java/com/noop/data/raw/RawOutboxDurabilityAckTest.kt
android/app/src/main/java/com/noop/ble/ledger/LinkLedger.kt
android/app/src/main/java/com/noop/ble/ledger/FirmwareCapabilityStore.kt
android/app/src/main/java/com/noop/ble/ledger/TimestampProvenance.kt
android/app/src/main/java/com/noop/ble/ledger/ClockOffsetCalculator.kt
android/app/src/main/java/com/noop/ble/ledger/RrUnitVerifier.kt
android/app/src/test/java/com/noop/ble/ledger/LinkLedgerStoreTest.kt
android/app/src/test/java/com/noop/ble/ledger/LinkLedgerScenarioFixturesTest.kt
android/app/src/test/java/com/noop/ble/ledger/FirmwareCapabilityStoreTest.kt
android/app/src/test/java/com/noop/ble/ledger/TimestampProvenanceTest.kt
android/app/src/test/java/com/noop/ble/ledger/ClockOffsetCalculatorTest.kt
android/app/src/test/java/com/noop/ble/ledger/RrUnitVerifierTest.kt
android/app/src/test/resources/ledger/connect.json
android/app/src/test/resources/ledger/bond_refusal.json
android/app/src/test/resources/ledger/silent_history.json
android/app/src/test/resources/ledger/reconnect.json
android/app/src/main/java/com/noop/biohack/BiohackStore.kt
android/app/src/test/java/com/noop/biohack/Nof1ProtocolEngineTest.kt
android/app/src/test/java/com/noop/biohack/BiomarkerVaultTest.kt
android/app/src/main/java/com/noop/vitals/MgEcgPipeline.kt
android/app/src/main/java/com/noop/vitals/Spo2HonestyGuard.kt
android/app/src/test/java/com/noop/vitals/MgEcgPipelineTest.kt
android/app/src/test/java/com/noop/vitals/Spo2HonestyGuardTest.kt
android/app/src/main/java/com/noop/ble/BleProbeStateMachine.kt
android/app/src/test/java/com/noop/ble/BleProbeStateMachineTest.kt
android/app/src/main/java/com/noop/stability/GooseMaintenanceEngine.kt
android/app/src/main/java/com/noop/stability/GooseMaintenanceWorker.kt
android/app/src/main/java/com/noop/stability/GooseSchedulerPolicy.kt
android/app/src/main/java/com/noop/stability/CrashLoopGuard.kt
android/app/src/main/java/com/noop/stability/SystemHealthEvaluator.kt
android/app/src/test/java/com/noop/stability/GooseMaintenanceEngineTest.kt
android/app/src/test/java/com/noop/stability/CrashLoopGuardTest.kt
android/app/src/test/java/com/noop/stability/SystemHealthEvaluatorTest.kt
android/app/src/test/java/com/noop/stability/GooseSchedulerPolicyTest.kt
android/app/src/test/java/com/noop/biohack/BiohackBackupRoundTripTest.kt
Packages/NoopCoreJNI/Sources/NoopCoreCheck/NoopCoreCheck.swift
Packages/StrandCore/Sources/StrandCore/HostTimeZone.swift
Packages/WhoopStore/Sources/WhoopStore/CoreHostStateStore.swift
android/app/src/test/java/com/noop/ui/HealthVitalsLogicTest.kt
android/app/src/test/java/com/noop/ui/JournalIsolationTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseTokenBoundaryTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseTrendsAggregatorTest.kt
android/app/src/main/java/com/noop/core/CoreChargeDrivers.kt
android/app/src/main/java/com/noop/core/CoreIntegrity.kt
android/app/src/main/java/com/noop/core/CoreJournal.kt
android/app/src/test/java/com/noop/ui/goose/GooseCore6StateMachinesTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseNoForgeBounceGuardTest.kt
android/app/src/test/java/com/noop/ble/HelloSinkPrivacyTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseStrapIdentityReadoutTest.kt
android/app/src/test/resources/ledger/dis_ambiguous.json
android/app/src/test/resources/ledger/dis_no_serial.json
android/app/src/test/resources/ledger/hello_109.json
android/app/src/test/resources/ledger/hello_pending_only.json
android/app/src/main/java/com/noop/ble/ledger/PacketInventory.kt
android/app/src/main/java/com/noop/ble/ledger/PacketSensorMap.kt
android/app/src/test/java/com/noop/ble/PacketInventoryClientTest.kt
android/app/src/test/java/com/noop/ble/ledger/PacketInventoryTest.kt
android/app/src/test/java/com/noop/ble/ledger/PacketSensorMapTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseStrapPacketReadoutTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseStrapTimeBaseReadoutTest.kt
android/app/src/test/resources/ledger/packet_inventory.json
android/app/src/test/resources/ledger/pre_w13_connect.json
android/app/src/main/java/com/noop/protocol/DataRangeReply.kt
android/app/src/test/java/com/noop/protocol/DataRangeReplyTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseBacklogTextTest.kt
android/app/src/test/resources/datarange/golden_vectors.json
android/app/src/main/java/com/noop/analytics/BatteryModeSlope.kt
android/app/src/main/java/com/noop/data/BatteryProvenance.kt
android/app/src/test/java/com/noop/analytics/BatteryModeSlopeTest.kt
android/app/src/test/java/com/noop/data/BatteryProvenanceTest.kt
android/app/src/test/java/com/noop/protocol/BatterySourceTagTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseStrapDrainReadoutTest.kt
android/app/src/main/java/com/noop/ble/companion/AndroidCompanionDeviceBackend.kt
android/app/src/main/java/com/noop/ble/companion/CompanionPresence.kt
android/app/src/main/java/com/noop/ble/companion/StrapCompanionService.kt
android/app/src/main/res/values-v31/bools.xml
android/app/src/main/res/values/bools.xml
android/app/src/test/java/com/noop/ble/companion/CompanionPresenceApiLevelTest.kt
android/app/src/test/java/com/noop/ble/companion/CompanionPresenceControllerTest.kt
android/app/src/test/java/com/noop/ble/companion/CompanionReconnectWiringTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseStrapCompanionReadoutTest.kt
android/app/src/main/java/com/noop/ble/ledger/ArmedIntervals.kt
android/app/src/main/java/com/noop/ble/ledger/StreamArm.kt
android/app/src/test/java/com/noop/ble/ReArmRecordClientTest.kt
android/app/src/test/java/com/noop/ble/ledger/ArmedIntervalsTest.kt
android/app/src/test/java/com/noop/ble/ledger/StreamArmTest.kt
Packages/NoopCoreJNI/Tests/NoopCoreTests/InsertClockTestSupport.swift
Packages/StrandAnalytics/Tests/StrandAnalyticsTests/InsertClockTestSupport.swift
Packages/StrandCore/Tests/StrandCoreTests/InsertClockTestSupport.swift
Packages/WhoopStore/Sources/WhoopStore/TimestampSource.swift
Packages/WhoopStore/Tests/WhoopStoreTests/InsertClockTestSupport.swift
Packages/WhoopStore/Tests/WhoopStoreTests/TimestampSourceTests.swift
android/app/src/main/java/com/noop/data/TsStorageSource.kt
android/app/src/test/java/com/noop/ble/LiveWriterTsSourceTest.kt
android/app/src/test/java/com/noop/data/TsSourceStoreTest.kt
android/app/src/main/java/com/noop/ble/offload/EndToken.kt
android/app/src/main/java/com/noop/ble/offload/ExternalTrimDetector.kt
android/app/src/main/java/com/noop/ble/offload/HistoryAck23.kt
android/app/src/main/java/com/noop/ble/offload/HistoryOffloadLedger.kt
android/app/src/main/java/com/noop/ble/offload/HistoryServedLatch.kt
android/app/src/main/java/com/noop/ble/offload/OffloadEndClassifier.kt
android/app/src/main/java/com/noop/ble/offload/OffloadSummary.kt
android/app/src/main/java/com/noop/ble/offload/RawChunkArchiveSink.kt
android/app/src/main/java/com/noop/ble/offload/SqliteHistoryOffloadLedger.kt
android/app/src/test/java/com/noop/ble/SyntheticStrapHistory.kt
android/app/src/test/java/com/noop/ble/SyntheticStrapHistoryTest.kt
android/app/src/test/java/com/noop/ble/offload/EndTokenTest.kt
android/app/src/test/java/com/noop/ble/offload/ExternalTrimDetectorTest.kt
android/app/src/test/java/com/noop/ble/offload/HistoryAck23SourceGuardTest.kt
android/app/src/test/java/com/noop/ble/offload/HistoryOffloadLedgerTest.kt
android/app/src/test/java/com/noop/ble/offload/HistoryOffloadScenarioFixturesTest.kt
android/app/src/test/java/com/noop/ble/offload/HistoryServedLatchTest.kt
android/app/src/test/java/com/noop/ble/offload/OffloadEndClassifierTest.kt
android/app/src/test/java/com/noop/ble/offload/OffloadSummaryTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseStrapHistoryReadoutTest.kt
android/app/src/test/java/com/noop/ui/goose/PeekNeverSaysHistorySyncedTest.kt
android/app/src/test/resources/offload/complete.json
android/app/src/test/resources/offload/crc_bad_chunk.json
android/app/src/test/resources/offload/empty_history.json
android/app/src/test/resources/offload/implausible_rtc.json
android/app/src/test/resources/offload/peek.json
android/app/src/test/resources/offload/store_failure.json
android/app/src/test/resources/offload/transcript_multichunk.json
android/app/src/main/java/com/noop/data/export/AcquisitionExport.kt
android/app/src/test/java/com/noop/data/export/AcquisitionExportTest.kt
android/app/src/test/resources/acquisition_export/schema.json
Packages/StrandAnalytics/Sources/StrandAnalytics/HRVArtefacts.swift
Packages/StrandAnalytics/Sources/StrandAnalytics/NightlyVitals.swift
Packages/StrandAnalytics/Tests/StrandAnalyticsTests/HRVArtefactsTests.swift
Packages/StrandAnalytics/Tests/StrandAnalyticsTests/NightlyVitalsTests.swift
android/app/src/main/java/com/noop/analytics/HrvArtefacts.kt
android/app/src/test/java/com/noop/analytics/HrvArtefactsTest.kt
Packages/StrandAnalytics/Sources/StrandAnalytics/StrainScorer+Provenance.swift
Packages/StrandAnalytics/Sources/StrandAnalytics/WorkoutTrim.swift
android/app/src/main/java/com/noop/analytics/EffortScore.kt
android/app/src/main/java/com/noop/analytics/WorkoutTrim.kt
android/app/src/main/java/com/noop/core/CoreWorkoutEffort.kt
Packages/StrandAnalytics/Sources/StrandAnalytics/ChargeModel.swift
Packages/StrandAnalytics/Sources/StrandAnalytics/ChargeProvenance.swift
Packages/StrandAnalytics/Sources/StrandAnalytics/ChargeChallengers.swift
android/app/src/main/java/com/noop/analytics/ChargeModel.kt
android/app/src/main/java/com/noop/analytics/ChargeProvenance.kt
android/app/src/main/java/com/noop/analytics/ChargeProvenanceCsv.kt
android/app/src/main/java/com/noop/core/CoreChargeProvenance.kt
android/app/src/test/java/com/noop/analytics/ChargeProvenanceCsvTest.kt
android/app/src/test/resources/charge_provenance/schema.json
Packages/StrandAnalytics/Sources/StrandAnalytics/SleepChallengers.swift
Packages/StrandAnalytics/Sources/StrandAnalytics/SleepProvenance.swift
android/app/src/main/java/com/noop/analytics/SleepProvenance.kt
android/app/src/main/java/com/noop/analytics/SleepStagedCsv.kt
android/app/src/main/java/com/noop/core/CoreSleepProvenance.kt
android/app/src/test/java/com/noop/analytics/SleepStagedCsvTest.kt
android/app/src/test/resources/sleep_provenance/schema.json
android/app/src/test/java/com/noop/ui/goose/GooseChartScrubMathTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseSurfaceChartMathTest.kt
android/app/src/main/java/com/noop/data/SqliteStorageLifecycle.kt
android/app/src/main/java/com/noop/data/StorageLifecycle.kt
android/app/src/test/java/com/noop/data/StorageLifecycleFalsifierTest.kt
android/app/src/main/java/com/noop/core/CoreReadCache.kt
android/app/src/test/java/com/noop/perf/ColdSubscriptionAndRevisionFanOutTest.kt
android/app/src/test/java/com/noop/perf/MainThreadBoundaryTest.kt
android/app/src/test/java/com/noop/perf/SleepDedupAndPagingPerfTest.kt
android/app/src/test/java/com/noop/perf/WalContentionAndScopeGuardTest.kt
android/app/src/test/java/com/noop/perf/WarmReplayAndInvalidationCacheTest.kt
android/app/src/main/java/com/noop/ble/EcgCaptureStopLatch.kt
android/app/src/main/java/com/noop/ble/MgCommandGate.kt
android/app/src/main/java/com/noop/ble/MgConfigSnapshotStore.kt
android/app/src/test/java/com/noop/ble/MgWave1SafetyFalsifierTest.kt
android/app/src/test/java/com/noop/vitals/MgEcgHonestyFalsifierTest.kt
android/biohack-core/build.gradle.kts
android/biohack-core/src/main/kotlin/com/noop/biohack/BiomarkerVault.kt
android/biohack-core/src/main/kotlin/com/noop/biohack/BlockBootstrapStats.kt
android/biohack-core/src/main/kotlin/com/noop/biohack/FalseDiscoveryRate.kt
android/biohack-core/src/main/kotlin/com/noop/biohack/JournalImpactEngine.kt
android/biohack-core/src/main/kotlin/com/noop/biohack/Nof1ProtocolEngine.kt
android/biohack-core/src/main/kotlin/com/noop/biohack/Pharmacokinetics.kt
android/biohack-core/src/main/kotlin/com/noop/biohack/SailingTelemetryEngine.kt
android/biohack-core/src/test/kotlin/com/noop/biohack/BlockBootstrapStatsTest.kt
android/biohack-core/src/test/kotlin/com/noop/biohack/JournalImpactEngineTest.kt
android/biohack-core/src/test/kotlin/com/noop/biohack/PharmacokineticsTest.kt
android/biohack-core/src/test/kotlin/com/noop/biohack/SailingTelemetryEngineTest.kt
android/app/src/main/java/com/noop/ble/ClaspEcgController.kt
android/app/src/main/java/com/noop/ble/MgPassiveRecon.kt
android/app/src/main/java/com/noop/data/mg/ClaspAgreementReader.kt
android/app/src/main/java/com/noop/data/mg/ClaspEcgArchive.kt
android/app/src/main/java/com/noop/data/mg/ClaspEcgRawJournal.kt
android/app/src/main/java/com/noop/data/mg/MgWaveIndexStore.kt
android/app/src/test/java/com/noop/data/mg/MgWave2FalsifierTest.kt
android/mg-core/build.gradle.kts
android/mg-core/src/main/kotlin/com/noop/mgcore/BunkModeMotionProxy.kt
android/mg-core/src/main/kotlin/com/noop/mgcore/ClaspEcgSessionReducer.kt
android/mg-core/src/main/kotlin/com/noop/mgcore/EcgAgreement.kt
android/mg-core/src/main/kotlin/com/noop/mgcore/EcgExportFormatter.kt
android/mg-core/src/main/kotlin/com/noop/mgcore/EcgHonestyContract.kt
android/mg-core/src/main/kotlin/com/noop/mgcore/EcgSignalAnalysis.kt
android/mg-core/src/main/kotlin/com/noop/mgcore/MgCapabilityLadder.kt
android/mg-core/src/test/kotlin/com/noop/mgcore/SignalAnalysisTest.kt
android/mg-core/src/test/kotlin/com/noop/mgcore/Wave2SafetyTest.kt
android/app/src/main/java/com/noop/data/mg/ClaspReadingWindow.kt
android/app/src/test/java/com/noop/data/mg/ClaspClosureTest.kt
android/mg-core/src/main/kotlin/com/noop/mgcore/CaptureTransferLease.kt
android/mg-core/src/test/kotlin/com/noop/mgcore/AgreementEligibilityTest.kt
android/mg-core/src/test/kotlin/com/noop/mgcore/TransferLeaseTest.kt
android/app/src/main/java/com/noop/ble/ImuSessionController.kt
android/app/src/main/java/com/noop/ble/offload/HighRateChunkArchive.kt
android/app/src/main/java/com/noop/data/mg/ImuArchive.kt
android/app/src/test/java/com/noop/data/mg/ImuSidecarTest.kt
android/mg-core/src/main/kotlin/com/noop/mgcore/ImuPayload.kt
android/mg-core/src/main/kotlin/com/noop/mgcore/ImuSession.kt
android/mg-core/src/test/kotlin/com/noop/mgcore/ImuSessionTest.kt
android/app/src/main/java/com/noop/testcentre/ImuHistoryRepair.kt
android/app/src/main/java/com/noop/ble/CapturePriorityReconnect.kt
android/app/src/main/java/com/noop/ble/HistoryEndDiagnostic.kt
android/app/src/main/java/com/noop/ble/offload/MgHistoryHead.kt
android/app/src/main/java/com/noop/protocol/HistoryMetadata.kt
android/app/src/test/java/com/noop/ui/goose/GooseLabMorePolishTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseSleepPolishTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseStrapMgUiTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseTodayDrilldownUiTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseTrendsHealthPolishTest.kt
Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreSleepActionsTests.swift
Packages/NoopCoreJNI/Tests/NoopCoreTests/JNITextTests.swift
Packages/StrandAnalytics/Sources/StrandAnalytics/BaselineExclusions.swift
Packages/StrandAnalytics/Sources/StrandAnalytics/ChargeSaturationEvidence.swift
Packages/StrandAnalytics/Sources/StrandAnalytics/NightlyRrGapAudit.swift
Packages/StrandAnalytics/Sources/StrandAnalytics/WorkoutDecoupling.swift
Packages/StrandAnalytics/Tests/StrandAnalyticsTests/BaselinesQuarantineAndClampTests.swift
Packages/StrandAnalytics/Tests/StrandAnalyticsTests/S3HrvSaturationDriftTests.swift
Packages/StrandCore/Sources/StrandCore/SleepNightOverrides.swift
Packages/StrandCore/Tests/StrandCoreTests/SleepNightOverridesTests.swift
android/app/src/main/java/com/noop/ble/companion/CompanionStartup.kt
android/app/src/main/java/com/noop/core/ActivitySuggestions.kt
android/app/src/main/java/com/noop/core/SleepActions.kt
android/app/src/test/java/com/noop/ble/companion/CompanionStartupTest.kt
android/app/src/test/java/com/noop/core/ActivitySuggestionsTest.kt
android/app/src/test/java/com/noop/core/SleepActionsTest.kt
android/app/src/test/java/com/noop/ingest/HealthConnectStepsWindowTest.kt
android/app/src/test/java/com/noop/ui/JournalRecurringDefaultsTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseJournalImpactInputsTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseRestModeTest.kt
android/app/src/test/java/com/noop/ui/goose/SamsungBackgroundSettingsTest.kt
android/biohack-core/src/main/kotlin/com/noop/biohack/JournalCovariateBalance.kt
android/biohack-core/src/test/kotlin/com/noop/biohack/JournalCovariateBalanceTest.kt
Packages/NoopCoreJNI/Sources/NoopCore/OffloadReceipts.swift
Packages/NoopCoreJNI/Tests/NoopCoreTests/IncrementalAnalysisTests.swift
Packages/StrandAnalytics/Sources/StrandAnalytics/SleepEvidence.swift
android/app/src/main/java/com/noop/ble/StrapResumeReceiver.kt
android/app/src/test/java/com/noop/ble/CaptureLeaseHardeningTest.kt
android/app/src/test/java/com/noop/ble/GattOperationQueueTest.kt
android/app/src/test/java/com/noop/ble/StrapOperationalTruthTest.kt
android/app/src/test/java/com/noop/ble/StrapResumeTest.kt
android/mg-core/src/test/kotlin/com/noop/mgcore/CaptureTransferLeaseTest.kt
android/app/src/main/java/com/noop/biohack/BiomarkerCoreBridge.kt
android/app/src/main/java/com/noop/ble/GroundTruthImuStatus.kt
android/app/src/main/java/com/noop/ble/LiveState.kt
android/app/src/main/java/com/noop/ble/RadioObserverHost.kt
android/app/src/main/java/com/noop/ble/StrapMaintenanceHost.kt
android/app/src/main/java/com/noop/ble/WhoopBleProtocolPolicies.kt
android/app/src/main/java/com/noop/ble/WhoopCaptureArchive.kt
android/app/src/main/java/com/noop/ble/WhoopCaptureCoordinator.kt
android/app/src/main/java/com/noop/ble/WhoopClientAssembly.kt
android/app/src/main/java/com/noop/ble/WhoopCommandSender.kt
android/app/src/main/java/com/noop/ble/WhoopConfigProbes.kt
android/app/src/main/java/com/noop/ble/WhoopDeviceCommands.kt
android/app/src/main/java/com/noop/ble/WhoopFrameDecoder.kt
android/app/src/main/java/com/noop/ble/WhoopHistoryAckSender.kt
android/app/src/main/java/com/noop/ble/WhoopHistoryStore.kt
android/app/src/main/java/com/noop/ble/WhoopLinkConnection.kt
android/app/src/main/java/com/noop/ble/WhoopLinkDiagnostics.kt
android/app/src/main/java/com/noop/ble/WhoopLiveEffects.kt
android/app/src/main/java/com/noop/ble/WhoopLivePersistence.kt
android/app/src/main/java/com/noop/ble/WhoopLiveProjection.kt
android/app/src/main/java/com/noop/ble/WhoopSharingController.kt
android/app/src/main/java/com/noop/ble/WhoopStrapLog.kt
android/app/src/main/java/com/noop/ble/WhoopTargetSelection.kt
android/app/src/main/java/com/noop/core/CoreAnalysis.kt
android/app/src/main/java/com/noop/core/CoreRawDonation.kt
android/app/src/main/java/com/noop/core/CoreReaderState.kt
android/app/src/main/java/com/noop/core/CoreRestMode.kt
android/app/src/main/java/com/noop/core/CoreShadowHost.kt
android/app/src/test/java/com/noop/TestBleApplication.kt
android/app/src/test/java/com/noop/biohack/BiomarkerCoreBridgeTest.kt
android/app/src/test/java/com/noop/ble/BleExecutionSeamTest.kt
android/app/src/test/java/com/noop/ble/BleTestLoop.kt
android/app/src/test/java/com/noop/ble/Wave3BleActorIntegrationTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseNutritionPanelTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseSleepPlannerTest.kt
android/biohack-core/src/test/kotlin/com/noop/biohack/BiomarkerVaultCoreHelpersTest.kt
android/biohack-core/src/test/kotlin/com/noop/biohack/Nof1ProtocolPromotionTest.kt
android/ble-clock/build.gradle.kts
android/ble-clock/src/main/kotlin/com/noop/ble/clock/LinkClock.kt
android/ble-clock/src/test/kotlin/com/noop/ble/clock/LinkClockTest.kt
android/ble-control/build.gradle.kts
android/ble-control/src/main/AndroidManifest.xml
android/ble-control/src/main/java/com/noop/ble/ConnectionServiceStateMachine.kt
android/ble-control/src/main/java/com/noop/ble/control/StrapControl.kt
android/ble-control/src/main/java/com/noop/ble/control/StrapMaintenance.kt
android/ble-control/src/main/java/com/noop/ble/control/StrapOperationalTruth.kt
android/ble-control/src/test/java/com/noop/ble/ConnectionServiceStateMachineTest.kt
android/ble-control/src/test/java/com/noop/ble/StrapMaintenanceTest.kt
android/ble-control/src/test/java/com/noop/ble/control/StrapControlTruthTest.kt
android/ble-gatt/build.gradle.kts
android/ble-gatt/src/main/AndroidManifest.xml
android/ble-gatt/src/main/java/com/noop/ble/gatt/GattOperationQueue.kt
android/ble-gatt/src/main/java/com/noop/ble/gatt/GattOps.kt
android/ble-gatt/src/main/java/com/noop/ble/gatt/GattQueue.kt
android/ble-gatt/src/main/java/com/noop/ble/gatt/RealGattOps.kt
android/ble-gatt/src/test/java/com/noop/ble/gatt/GattQueueUnitTest.kt
android/ble-link/build.gradle.kts
android/ble-link/src/main/AndroidManifest.xml
android/ble-link/src/main/java/com/noop/ble/BondWatchdogBackoff.kt
android/ble-link/src/main/java/com/noop/ble/CccdDrainPolicy.kt
android/ble-link/src/main/java/com/noop/ble/LinkStateMachine.kt
android/ble-link/src/main/java/com/noop/ble/ReconnectBackoff.kt
android/ble-link/src/main/java/com/noop/ble/ReconnectPolicy.kt
android/ble-link/src/main/java/com/noop/ble/link/LinkController.kt
android/ble-link/src/main/java/com/noop/ble/link/LinkDiscovery.kt
android/ble-link/src/test/java/com/noop/ble/BondWatchdogBackoffTest.kt
android/ble-link/src/test/java/com/noop/ble/CccdDrainPolicyTest.kt
android/ble-link/src/test/java/com/noop/ble/LinkStateMachineTest.kt
android/ble-link/src/test/java/com/noop/ble/ReconnectBackoffTest.kt
android/ble-link/src/test/java/com/noop/ble/ReconnectPolicyTest.kt
android/ble-link/src/test/resources/linkstate/bond-refusal.json
android/ble-link/src/test/resources/linkstate/connect.json
android/ble-link/src/test/resources/linkstate/reconnect.json
android/ble-link/src/test/resources/linkstate/silent-history.json
android/ble-link/src/test/resources/linkstate/wire-bond-accepted.json
android/ble-link/src/test/resources/linkstate/wire-bond-refused.json
android/ble-link/src/test/resources/linkstate/wire-hello-without-os-bond.json
android/ble-native/build.gradle.kts
android/ble-native/src/main/AndroidManifest.xml
android/ble-native/src/main/java/com/noop/core/CoreRuntime.kt
android/ble-native/src/main/java/com/noop/core/CoreShadow.kt
android/ble-native/src/main/java/com/noop/core/StrapNativeSession.kt
android/ble-native/src/main/java/com/noop/core/SwiftCore.kt
android/ble-native/src/test/java/com/noop/core/CoreShadowAckTest.kt
android/ble-offload/build.gradle.kts
android/ble-offload/src/main/AndroidManifest.xml
android/ble-offload/src/main/java/com/noop/ble/BackfillPolicy.kt
android/ble-offload/src/main/java/com/noop/ble/EmptySyncTracker.kt
android/ble-offload/src/main/java/com/noop/ble/Whoop5EmptyOffloadTracker.kt
android/ble-offload/src/main/java/com/noop/ble/offload/HistoryController.kt
android/ble-offload/src/main/java/com/noop/ble/offload/HistoryCoreEndProof.kt
android/ble-offload/src/test/java/com/noop/ble/BackfillPolicyTest.kt
android/ble-offload/src/test/java/com/noop/ble/EmptySyncTrackerTest.kt
android/ble-offload/src/test/java/com/noop/ble/Whoop5EmptyOffloadTrackerTest.kt
android/ble-os/build.gradle.kts
android/ble-os/src/main/AndroidManifest.xml
android/ble-os/src/main/java/com/noop/ble/BleScanBudget.kt
android/ble-os/src/main/java/com/noop/ble/os/BluetoothRadioAndBondObserver.kt
android/ble-os/src/main/java/com/noop/ble/os/RadioAndBondSource.kt
android/ble-os/src/test/java/com/noop/ble/BleScanBudgetTest.kt
Packages/NoopCoreJNI/Sources/NoopCore/CoreHealthExport.swift
Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreHealthExportTests.swift
android/app/src/main/java/com/noop/ingest/HealthExportLedger.kt
android/app/src/test/java/com/noop/ble/EcgProbeReportCopyTest.kt
android/app/src/test/java/com/noop/ingest/HealthConnectWriterTest.kt
android/app/src/test/java/com/noop/ingest/HealthExportLedgerTest.kt
android/app/src/main/java/com/noop/prefs/NoopPrefs.kt
android/app/src/test/java/com/noop/ble/EcgPrefsMigrationTest.kt
android/app/src/main/java/com/noop/core/Coroutines.kt
android/app/src/main/java/com/noop/core/CsvFormat.kt
android/app/src/main/java/com/noop/core/DayKey.kt
android/app/src/test/java/com/noop/core/CoroutinesTest.kt
android/app/src/test/java/com/noop/core/CsvFormatTest.kt
android/app/src/test/java/com/noop/core/DayKeyTest.kt
android/app/src/main/java/com/noop/ble/StrapLogArchive.kt
android/app/src/main/java/com/noop/prefs/ProfileStore.kt
android/app/src/main/java/com/noop/prefs/TrainingDismissalPrefs.kt
android/app/src/main/java/com/noop/prefs/UnitPrefs.kt
Packages/StrandCore/Sources/StrandCore/RescoreBackgroundPolicy.swift
Packages/NoopCoreJNI/Tests/NoopCoreTests/CorePostOffloadPassTests.swift
android/app/src/main/java/com/noop/core/CoreForeground.kt
android/app/src/test/java/com/noop/core/CoreForegroundTest.kt
android/ble-native/src/test/java/com/noop/core/CoreShadowPassLogTest.kt
android/app/src/main/java/com/noop/food/FoodCaptureSupport.kt
android/app/src/test/java/com/noop/core/CoreFoodNameLocalizationTest.kt
android/app/src/test/java/com/noop/food/FoodDataPrefsDefaultsTest.kt
android/app/src/test/java/com/noop/food/FoodPhotoEncoderTest.kt
android/app/src/test/java/com/noop/food/FoodVoiceParserTest.kt
android/biohack-core/src/main/kotlin/com/noop/biohack/JournalSentenceParser.kt
android/biohack-core/src/test/kotlin/com/noop/biohack/JournalSentenceParserTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseFoodEnergyModelsTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseJournalCheckInLogicTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseFoodPlanModelsTest.kt
android/app/src/test/java/com/noop/ui/AppViewModelInitOrderTest.kt
android/app/src/test/java/com/noop/ble/ConsoleAndDataRangeGateTest.kt
android/app/src/test/java/com/noop/ble/WhoopLivePersistenceContactTest.kt
android/app/src/test/java/com/noop/ble/offload/HighRateChunkArchiveRetentionTest.kt
android/app/src/test/java/com/noop/core/CoreBackupSingleFlightTest.kt
Packages/WhoopStore/Tests/WhoopStoreTests/Phase2CBackupAndRrTests.swift
android/app/src/test/java/com/noop/ble/StrapLogRevisionThrottleTest.kt
android/app/src/test/java/com/noop/ingest/HealthConnectIncrementalSyncTest.kt
android/app/src/test/java/com/noop/widget/WidgetSnapshotStoreTest.kt
Packages/StrandCore/Tests/StrandCoreTests/DirtyDayPostLoopParityTests.swift
Packages/WhoopStore/Sources/CWhoopZlib/CWhoopZlib.c
Packages/WhoopStore/Sources/CWhoopZlib/include/CWhoopZlib.h
Packages/WhoopStore/Sources/WhoopStore/ColdBlockCodec.swift
Packages/WhoopStore/Tests/WhoopStoreTests/ColdBlockCodecTests.swift
android/app/src/test/java/com/noop/ble/offload/AsyncLedgerOrderingTest.kt
Packages/NoopCoreJNI/Sources/NoopCore/CoreHydratedStore.swift
android/app/src/main/java/com/noop/core/CoreHydratedStore.kt
android/app/src/test/java/com/noop/core/CoreHydratedStoreTest.kt
android/app/src/test/java/com/noop/data/mg/ClaspAgreementReaderTest.kt
android/app/src/test/java/com/noop/ingest/RawSensorExportTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseZeroConfigSettingsTest.kt
android/app/src/main/java/com/noop/concierge/ConciergeCaptureQueue.kt
android/app/src/test/java/com/noop/concierge/ConciergeCaptureQueueTest.kt
android/biohack-core/src/main/kotlin/com/noop/concierge/ConciergeCardValidator.kt
android/biohack-core/src/main/kotlin/com/noop/concierge/ConciergeCommandParser.kt
android/biohack-core/src/main/kotlin/com/noop/concierge/ConciergeIntentRouter.kt
android/biohack-core/src/main/kotlin/com/noop/concierge/ConciergeModels.kt
android/biohack-core/src/test/kotlin/com/noop/concierge/ConciergeTwentyFixtureTest.kt
android/app/src/main/java/com/noop/concierge/ConciergeAudioRecorder.kt
android/app/src/main/java/com/noop/concierge/ConciergeCardExecutor.kt
android/app/src/test/java/com/noop/concierge/ConciergeCardExecutorTest.kt
Packages/StrandCore/Sources/StrandCore/Food/FoodEverydayCatalog.swift
Packages/StrandCore/Sources/StrandCore/Resources/food-usda.json
Packages/StrandCore/Sources/StrandCore/Resources/food-usda.tsv
android/app/src/test/java/com/noop/ui/goose/GooseScrollCoreAndConciergeFlagTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseTodayChargeLoadTest.kt
android/biohack-core/src/main/kotlin/com/noop/biohack/pk/PkEthanolModel.kt
android/biohack-core/src/main/kotlin/com/noop/biohack/pk/PkModels.kt
android/biohack-core/src/test/kotlin/com/noop/biohack/pk/PkPropertyAndLedgerTest.kt
android/biohack-core/src/test/kotlin/com/noop/biohack/pk/PkReferenceVectorsTest.kt
android/app/src/main/java/com/noop/biohack/PkSnapshotLoader.kt
android/app/src/test/java/com/noop/biohack/PkSnapshotLoaderTest.kt
android/app/src/test/java/com/noop/biohack/SqliteBiohackMigrationV1ToV2Test.kt
android/app/src/test/java/com/noop/ui/goose/GooseLabPkWashoutTest.kt
android/app/src/test/java/com/noop/ui/goose/GoosePkModelsAndEpistemicTest.kt
android/biohack-core/src/main/kotlin/com/noop/biohack/pk/PkSimilarDayMatcher.kt
android/biohack-core/src/test/kotlin/com/noop/biohack/pk/PkSimilarDayMatcherTest.kt
android/app/src/main/assets/pk-dosewiki-cc0.json
android/app/src/main/assets/pk-dosewiki-cc0.tsv
android/biohack-core/src/test/kotlin/com/noop/biohack/pk/DoseWikiCatalogParserTest.kt
android/app/src/main/java/com/noop/biohack/DemoPkScenarios.kt
android/app/src/test/java/com/noop/biohack/BiohackStoreV3MigrationTest.kt
android/app/src/test/java/com/noop/biohack/PkSnapshotLoaderContextTest.kt
android/app/src/test/java/com/noop/ui/goose/GoosePkActivityUiModelTest.kt
android/app/src/test/java/com/noop/ui/goose/GoosePkSurfaceWiringTest.kt
android/app/src/main/res/drawable-nodpi/goose_twin_atlas.png
android/biohack-core/src/main/kotlin/com/noop/biohack/twin/GooseTwinAtlasLut.kt
android/biohack-core/src/test/kotlin/com/noop/biohack/twin/GooseTwinAtlasLutTest.kt
android/app/src/test/java/com/noop/biohack/BiohackStoreV4ErgonomicsTest.kt
android/app/src/test/java/com/noop/ui/goose/GoosePkErgonomicsAndPolishTest.kt
android/biohack-core/src/main/kotlin/com/noop/biohack/pk/PkOverlapNotes.kt
android/biohack-core/src/main/kotlin/com/noop/biohack/pk/PkReconstitutionMath.kt
android/biohack-core/src/test/kotlin/com/noop/biohack/pk/PkOverlapNotesTest.kt
android/biohack-core/src/test/kotlin/com/noop/biohack/pk/PkReconstitutionMathTest.kt
android/app/src/test/java/com/noop/biohack/GooseTwinStorePersistenceTest.kt
android/biohack-core/src/main/kotlin/com/noop/biohack/twin/ActivityUnlockLedger.kt
android/biohack-core/src/main/kotlin/com/noop/biohack/twin/GooseQuipCompiler.kt
android/biohack-core/src/main/kotlin/com/noop/biohack/twin/GooseTwinModels.kt
android/biohack-core/src/main/kotlin/com/noop/biohack/twin/GooseTwinStateMachine.kt
android/biohack-core/src/main/kotlin/com/noop/biohack/twin/SchmittHysteresisResolver.kt
android/biohack-core/src/main/kotlin/com/noop/biohack/twin/WorkoutProvenanceVerifier.kt
android/biohack-core/src/test/kotlin/com/noop/biohack/twin/ActivityUnlockLedgerTest.kt
android/biohack-core/src/test/kotlin/com/noop/biohack/twin/GooseQuipCompilerTest.kt
android/biohack-core/src/test/kotlin/com/noop/biohack/twin/GooseTwinStateMachineTest.kt
android/biohack-core/src/test/kotlin/com/noop/biohack/twin/SchmittHysteresisResolverTest.kt
android/biohack-core/src/test/kotlin/com/noop/biohack/twin/WorkoutProvenanceVerifierTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseUnifiedDayProfileChartTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseIntakeNavigationAndSheetContractTest.kt
android/app/src/test/java/com/noop/ui/goose/IntakeStagingStateMachineTest.kt
android/app/src/test/java/com/noop/ui/goose/PkEmptyStateAndVisibilityDisciplineTest.kt
android/app/src/test/java/com/noop/ui/goose/PkReconstitutionMathPropertyTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseCaptureBytecodeAndGuardTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseCaptureOverhaulTest.kt
android/app/src/main/java/com/noop/ecg/CoreEcgAnalysisParser.kt
android/app/src/main/java/com/noop/ecg/EcgClinicalPdfRenderer.kt
android/app/src/test/java/com/noop/ui/goose/GooseCardiacVitalsCircadianTest.kt
android/mg-core/src/main/kotlin/com/noop/mg/ecg/EcgPdfStripLayout.kt
android/mg-core/src/main/kotlin/com/noop/mg/ecg/EcgPoincareAnalysis.kt
android/mg-core/src/main/kotlin/com/noop/mg/ecg/EcgStripComparison.kt
android/mg-core/src/test/kotlin/com/noop/mg/ecg/EcgCardiacJournalTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseSportBounceBackTest.kt
android/app/src/main/res/drawable-nodpi/goose_pond_tiles.png
android/biohack-core/src/main/kotlin/com/noop/biohack/twin/GoosePondAtlasLut.kt
android/biohack-core/src/main/kotlin/com/noop/biohack/twin/GoosePondWorldEngine.kt
android/biohack-core/src/main/kotlin/com/noop/biohack/twin/GoosePondWorldModels.kt
android/biohack-core/src/test/kotlin/com/noop/biohack/twin/GoosePondAtlasLutTest.kt
android/biohack-core/src/test/kotlin/com/noop/biohack/twin/GoosePondWorldEngineTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseLandscapeFullscreenTest.kt
android/app/src/main/java/com/noop/SharePreview.kt
android/app/src/main/java/com/noop/notif/NotifStyle.kt
android/app/src/main/res/drawable/bg_goose_widget_preview.xml
android/app/src/main/res/drawable/ic_launcher_background_slate.xml
android/app/src/main/res/drawable/ic_shortcut_dose.xml
android/app/src/main/res/drawable/ic_shortcut_ecg.xml
android/app/src/main/res/drawable/ic_shortcut_food.xml
android/app/src/main/res/drawable/ic_shortcut_today.xml
android/app/src/main/res/drawable/ic_stat_goose.xml
android/app/src/main/res/layout/hr_widget_preview.xml
android/app/src/main/res/layout/noop_compact_widget_preview.xml
android/app/src/main/res/layout/noop_widget_preview.xml
android/app/src/main/res/layout/stress_widget_preview.xml
android/app/src/main/res/values-v29/themes.xml
android/app/src/main/res/values-v31/themes.xml
android/app/src/main/res/values/widget_previews.xml
android/app/src/main/res/xml/shortcuts.xml
android/app/src/test/check_shortcut_packages.py
android/app/src/test/java/com/noop/notif/GooseNotificationHygieneTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseBrandAssetsContractTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseCaptureHardeningTest.kt
android/app/src/test/java/com/noop/ui/goose/GoosePaletteContrastTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseShortcutRoutingTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseTelemetryHardeningTest.kt
android/app/src/test/java/com/noop/widget/GooseWidgetNordicSlateTest.kt
android/app/src/test/java/com/noop/ui/goose/GoosePkLuminanceMathTest.kt
android/app/src/androidTest/java/com/noop/ui/goose/twin/GoosePondWindowTest.kt
android/app/src/main/java/com/noop/biohack/BiohackMutationSignal.kt
android/app/src/test/java/com/noop/biohack/BiohackMutationSignalTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseMotionSpecTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseScreenSnapshotBindingTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseScreenSnapshotCacheTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseSnapshotKeysTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseSnapshotPrewarmTest.kt
android/biohack-core/src/main/kotlin/com/noop/biohack/twin/GoosePondSceneProjection.kt
android/biohack-core/src/test/kotlin/com/noop/biohack/twin/GoosePondSceneProjectionTest.kt
android/app/lint-baseline.xml
android/app/src/test/java/com/noop/ui/goose/DoseDetailContentTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseUiDisciplineTest.kt
android/app/src/test/resources/goose-ui-discipline.tsv
android/app/src/test/java/com/noop/ui/goose/GooseRouteRoundTripTest.kt
android/app/src/main/java/com/noop/biohack/DoseCaptureRecord.kt
android/app/src/test/java/com/noop/biohack/DoseCaptureLedgerTest.kt
android/app/src/test/java/com/noop/ui/goose/DoseCaptureOwnerTest.kt
android/app/src/test/java/com/noop/ui/goose/DoseCorrectionStateTest.kt
android/app/src/test/java/com/noop/ui/goose/DoseWriteOwnerTest.kt
android/app/src/test/java/com/noop/ui/goose/DoseCalendarRecreationTest.kt
android/app/src/test/java/com/noop/ui/goose/DoseImmediateRecreationTest.kt
android/app/src/main/java/com/noop/core/DoseArchive.kt
android/app/src/test/java/com/noop/ui/goose/FoodReviewRegressionTest.kt
android/app/src/main/java/com/noop/data/NamedWeekReader.kt
android/app/src/test/java/com/noop/ui/goose/NamedWeekScreenTest.kt
android/app/src/test/java/com/noop/ui/goose/NamedWeekTest.kt
android/app/src/test/java/com/noop/biohack/DoseNightResolutionTest.kt
android/biohack-core/src/main/kotlin/com/noop/biohack/pk/DoseNight.kt
android/biohack-core/src/test/kotlin/com/noop/biohack/pk/DoseNightTest.kt
android/app/src/test/java/com/noop/ui/goose/TodayDoseLoggingTest.kt
android/app/src/main/java/com/noop/data/FoodHistoryReader.kt
android/app/src/test/java/com/noop/ui/goose/FoodDayScreenTest.kt
android/app/src/main/java/com/noop/ingest/DoseCsvSnapshot.kt
android/app/src/test/java/com/noop/ingest/DoseZipDestinationTest.kt
android/app/src/test/java/com/noop/ui/goose/CsvBackupRowsTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseRealisticFixture.kt
docs/UI-STANDARD.md
android/app/src/test/java/com/noop/ui/goose/FoodWeekEnergyPlanTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseLocalBackupDoseOptionTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseDayOnBoardMathTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseDayProfileDoseMarksTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseDayVisitReturnTest.kt
android/app/src/test/java/com/noop/ui/goose/PreviousHistoryTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseChartDoseLaneUiTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseS7TrendsCalendarSubdayTest.kt
android/app/src/test/java/com/noop/ui/goose/RecoveryHealthPageTest.kt
android/app/src/test/java/com/noop/ui/goose/StackDetailRenderTest.kt
android/biohack-core/src/main/kotlin/com/noop/biohack/DoseStack.kt
android/app/src/main/java/com/noop/data/SleepWeekReader.kt
android/app/src/test/java/com/noop/biohack/WayOutLegacyDoseDeleteProofTest.kt
android/app/src/test/java/com/noop/core/WayOutBackupRefusalProofTest.kt
android/app/src/test/java/com/noop/data/RouteNightTest.kt
android/app/src/test/java/com/noop/ui/goose/WayOutCaptureReplayProofTest.kt
android/app/src/test/java/com/noop/ui/goose/WayOutJournalImpactAnchorProofTest.kt
android/app/src/test/java/com/noop/ui/goose/WayOutBehaviour2Test.kt
android/app/src/test/java/com/noop/ui/goose/GooseNumbersAgreeTest.kt
android/app/src/test/java/com/noop/ui/goose/SubstancesDayPageTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseNightSpo2CarryTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseNumbersTwoTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseTrendsRowSummaryTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseTrendsSecondPassTest.kt
android/app/src/test/java/com/noop/ui/goose/WorkoutZonesAgreeTest.kt
android/app/src/test/java/com/noop/ui/goose/TodayLogJumpTest.kt
android/app/src/test/java/com/noop/ui/goose/TodayHoldSnapshotTest.kt
android/app/src/test/java/com/noop/biohack/DueDoseRelogTest.kt
android/app/src/test/java/com/noop/ui/goose/WorkoutHoldSnapshotTest.kt
android/app/src/main/java/com/noop/stability/ProcessExitLog.kt
android/app/src/test/java/com/noop/ble/RadioRestoreDecisionTest.kt
android/app/src/test/java/com/noop/stability/ProcessExitLogTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseStrainTargetOneSourceTest.kt
android/app/src/main/java/com/noop/analytics/SleepEditWindow.kt
android/app/src/test/java/com/noop/analytics/SleepEditTrustTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseSpineApiTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseStrainDayZonesTest.kt
Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreNumbersAgreeTests.swift
Packages/StrandCore/Tests/StrandCoreTests/HostTimeZoneFoodTests.swift
android/app/src/main/assets/licenses/RobotoMono-OFL.txt
android/app/src/main/res/font/roboto_mono.ttf
android/app/src/test/java/com/noop/ui/goose/GooseSpineSystemTest.kt
android/app/src/test/java/com/noop/ui/goose/CaptureLogicalDayTest.kt
android/app/src/test/java/com/noop/ui/goose/DoseCaptureLayoutTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseTodayHeroLayoutTest.kt
android/app/src/test/java/com/noop/ui/goose/MetricHistoryPageLayoutTest.kt
android/app/src/test/java/com/noop/ui/goose/RecoveryPageLayoutTest.kt
android/app/src/test/java/com/noop/ui/goose/TrendsPageLayoutTest.kt
android/app/src/main/java/com/noop/ui/glossary/GooseGlossary.kt
android/app/src/main/java/com/noop/ui/glossary/GooseMethodWorking.kt
android/app/src/main/java/com/noop/ui/glossary/GooseSourceLabel.kt
android/app/src/test/java/com/noop/ui/glossary/GooseGlossaryBoundaryTest.kt
android/app/src/main/java/com/noop/ui/designsystem/Tokens.kt
android/app/src/test/java/com/noop/ui/designsystem/GooseDesignSystemBoundaryTest.kt
android/app/src/main/java/com/noop/ui/sleep/GooseSleepActions.kt
android/app/src/main/java/com/noop/ui/sleep/GooseSleepEpochScrubMath.kt
android/app/src/main/java/com/noop/ui/sleep/GooseSleepProvenanceText.kt
android/app/src/main/java/com/noop/ui/sleep/SleepNapsPage.kt
android/app/src/main/java/com/noop/ui/sleep/SleepNightPage.kt
android/app/src/main/java/com/noop/ui/sleep/SleepNightScreen.kt
android/app/src/main/java/com/noop/ui/sleep/SleepPlannerLogic.kt
android/app/src/main/java/com/noop/ui/sleep/SleepPlannerScreen.kt
android/app/src/main/java/com/noop/ui/sleep/SleepSheets.kt
android/app/src/main/java/com/noop/ui/sleep/SleepTrackCalibration.kt
android/app/src/main/java/com/noop/ui/sleep/SleepUiState.kt
android/app/src/main/java/com/noop/ui/today/TodayHero.kt
android/app/src/main/java/com/noop/ui/today/TodayModels.kt
android/app/src/main/java/com/noop/ui/today/TodayScreen.kt
android/app/src/main/java/com/noop/ui/today/TodayUiState.kt
android/app/src/main/java/com/noop/ui/twin/GoosePiezoSynth.kt
android/app/src/main/java/com/noop/ui/twin/GoosePondHud.kt
android/app/src/main/java/com/noop/ui/twin/GoosePondScene.kt
android/app/src/main/java/com/noop/ui/twin/GoosePondWorldOverlay.kt
android/app/src/main/java/com/noop/ui/twin/GooseSymbioteCoachSlab.kt
android/app/src/main/java/com/noop/ui/twin/GooseTwinDialAperture.kt
android/app/src/main/java/com/noop/ui/twin/GooseTwinTodayHost.kt
android/app/src/test/java/com/noop/ui/twin/GoosePiezoSynthPcmTest.kt
android/app/src/test/java/com/noop/ui/twin/GoosePondBytecodeGuardTest.kt
android/app/src/test/java/com/noop/ui/twin/GoosePondSceneRasterParityTest.kt
android/app/src/test/java/com/noop/ui/twin/GoosePondWorldContractTest.kt
android/app/src/test/java/com/noop/ui/twin/GooseTwinComposeContractTest.kt
android/app/src/main/java/com/noop/ui/recovery/BreatheScreen.kt
android/app/src/main/java/com/noop/ui/recovery/HealthScreen.kt
android/app/src/main/java/com/noop/ui/recovery/RecoveryContributors.kt
android/app/src/main/java/com/noop/ui/recovery/RecoveryDetails.kt
android/app/src/main/java/com/noop/ui/recovery/RecoveryDrivers.kt
android/app/src/main/java/com/noop/ui/recovery/RecoveryHeadline.kt
android/app/src/main/java/com/noop/ui/recovery/RecoveryHistory.kt
android/app/src/main/java/com/noop/ui/recovery/RecoveryProvenanceText.kt
android/app/src/main/java/com/noop/ui/recovery/RecoveryScreen.kt
android/app/src/main/java/com/noop/ui/recovery/RestMode.kt
android/app/src/main/java/com/noop/ui/recovery/Spo2Data.kt
android/app/src/main/java/com/noop/ui/recovery/StressScreen.kt
android/app/src/main/java/com/noop/ui/recovery/VitalDeviationJournal.kt
android/app/src/main/java/com/noop/ui/recovery/VitalDeviationMath.kt
android/app/src/main/java/com/noop/ui/recovery/VitalDeviationSignals.kt
android/app/src/main/java/com/noop/ui/recovery/VitalDeviationTrajectory.kt
android/app/src/main/java/com/noop/ui/recovery/VitalsInRange.kt
android/app/src/main/java/com/noop/ui/recovery/VitalsInRangeHost.kt
android/app/src/main/java/com/noop/ui/strain/ActivityConfirmation.kt
android/app/src/main/java/com/noop/ui/strain/EverydayMetrics.kt
android/app/src/main/java/com/noop/ui/strain/LiveWorkoutScreen.kt
android/app/src/main/java/com/noop/ui/strain/PreviousHistory.kt
android/app/src/main/java/com/noop/ui/strain/PreviousHistoryScreen.kt
android/app/src/main/java/com/noop/ui/strain/StrainDayContent.kt
android/app/src/main/java/com/noop/ui/strain/StrainDayData.kt
android/app/src/main/java/com/noop/ui/strain/StrainDayScreen.kt
android/app/src/main/java/com/noop/ui/strain/WorkoutDetailLoad.kt
android/app/src/main/java/com/noop/ui/strain/WorkoutDetailScreen.kt
android/app/src/main/java/com/noop/ui/strain/WorkoutDetailSnapshot.kt
android/app/src/main/java/com/noop/ui/strain/WorkoutHrMath.kt
android/app/src/main/java/com/noop/ui/strain/WorkoutHrSeries.kt
android/app/src/main/java/com/noop/ui/strain/WorkoutReferenceStatus.kt
android/app/src/main/java/com/noop/ui/strain/WorkoutZoneMath.kt
android/app/src/main/java/com/noop/ui/device/AboutScreen.kt
android/app/src/main/java/com/noop/ui/device/BackupArchiveActions.kt
android/app/src/main/java/com/noop/ui/device/BackupExportState.kt
android/app/src/main/java/com/noop/ui/device/BackupFolderSchedule.kt
android/app/src/main/java/com/noop/ui/device/BackupPublication.kt
android/app/src/main/java/com/noop/ui/device/DataSourcesScreen.kt
android/app/src/main/java/com/noop/ui/device/DataSourcesState.kt
android/app/src/main/java/com/noop/ui/device/DevicesScreen.kt
android/app/src/main/java/com/noop/ui/device/DiagnosticsScreen.kt
android/app/src/main/java/com/noop/ui/device/DiagnosticsSensors.kt
android/app/src/main/java/com/noop/ui/device/DiagnosticsSystem.kt
android/app/src/main/java/com/noop/ui/device/EcgCaptureSheet.kt
android/app/src/main/java/com/noop/ui/device/EcgContext.kt
android/app/src/main/java/com/noop/ui/device/EcgExport.kt
android/app/src/main/java/com/noop/ui/device/EcgLens.kt
android/app/src/main/java/com/noop/ui/device/EcgMath.kt
android/app/src/main/java/com/noop/ui/device/EcgViewerScreen.kt
android/app/src/main/java/com/noop/ui/device/HealthConnectPrivacyActivity.kt
android/app/src/main/java/com/noop/ui/device/ImuSessionScreen.kt
android/app/src/main/java/com/noop/ui/device/MgCapabilityLadder.kt
android/app/src/main/java/com/noop/ui/device/SamsungBackgroundSettings.kt
android/app/src/main/java/com/noop/ui/device/SettingsProfile.kt
android/app/src/main/java/com/noop/ui/device/SettingsScreen.kt
android/app/src/main/java/com/noop/ui/device/SettingsSystemHealth.kt
android/app/src/main/java/com/noop/ui/device/StrapHistory.kt
android/app/src/main/java/com/noop/ui/device/StrapHubModels.kt
android/app/src/main/java/com/noop/ui/device/StrapHubScreen.kt
android/app/src/main/java/com/noop/ui/device/WelcomeScreen.kt
android/app/src/main/java/com/noop/ui/trends/HealthMonitorModels.kt
android/app/src/main/java/com/noop/ui/trends/LongitudinalOverlayMath.kt
android/app/src/main/java/com/noop/ui/trends/MetricCatalog.kt
android/app/src/main/java/com/noop/ui/trends/MetricChartSeries.kt
android/app/src/main/java/com/noop/ui/trends/MetricDetailLoad.kt
android/app/src/main/java/com/noop/ui/trends/MetricHistoryOverlays.kt
android/app/src/main/java/com/noop/ui/trends/MetricHistoryScreen.kt
android/app/src/main/java/com/noop/ui/trends/MetricRawPoints.kt
android/app/src/main/java/com/noop/ui/trends/MetricSeriesLoader.kt
android/app/src/main/java/com/noop/ui/trends/TrendsAggregator.kt
android/app/src/main/java/com/noop/ui/trends/TrendsExplorerScreen.kt
android/app/src/main/java/com/noop/ui/trends/TrendsModels.kt
android/app/src/main/java/com/noop/ui/biohack/AcceptedDose.kt
android/app/src/main/java/com/noop/ui/biohack/BloodworkModels.kt
android/app/src/main/java/com/noop/ui/biohack/DoseActivityModels.kt
android/app/src/main/java/com/noop/ui/biohack/DoseDetailScreen.kt
android/app/src/main/java/com/noop/ui/biohack/DoseDetailSections.kt
android/app/src/main/java/com/noop/ui/biohack/DoseLoggerController.kt
android/app/src/main/java/com/noop/ui/biohack/DoseWriteOwner.kt
android/app/src/main/java/com/noop/ui/biohack/IntakeCommitExecutor.kt
android/app/src/main/java/com/noop/ui/biohack/IntakeRecovery.kt
android/app/src/main/java/com/noop/ui/biohack/IntakeStagingModels.kt
android/app/src/main/java/com/noop/ui/biohack/ModelClock.kt
android/app/src/main/java/com/noop/ui/biohack/OnBoardLanesMath.kt
android/app/src/main/java/com/noop/ui/biohack/StackDetailScreen.kt
android/app/src/main/java/com/noop/ui/biohack/SubstanceDayChartModel.kt
android/app/src/main/java/com/noop/ui/biohack/SubstanceDayScrub.kt
android/app/src/main/java/com/noop/ui/biohack/SubstanceFormat.kt
android/app/src/main/java/com/noop/ui/biohack/SubstanceModels.kt
android/app/src/main/java/com/noop/ui/biohack/SubstanceNotes.kt
android/app/src/main/java/com/noop/ui/biohack/SubstanceOverlayModel.kt
android/app/src/main/java/com/noop/ui/biohack/SubstancePicker.kt
android/app/src/main/java/com/noop/ui/biohack/SubstancePresets.kt
android/app/src/main/java/com/noop/ui/biohack/SubstanceSurfaceContext.kt
android/app/src/main/java/com/noop/ui/biohack/SubstanceSurfaceWiring.kt
android/app/src/main/java/com/noop/ui/biohack/SubstancesCalendarScreen.kt
android/app/src/main/java/com/noop/ui/biohack/SubstancesDayScreen.kt
android/app/src/main/java/com/noop/ui/biohack/SubstancesLibraryScreen.kt
android/app/src/main/java/com/noop/ui/biohack/SubstancesScreen.kt
android/app/src/main/java/com/noop/ui/biohack/SubstancesUiState.kt
android/app/src/main/java/com/noop/ui/nutrition/FoodEditRecovery.kt
android/app/src/main/java/com/noop/ui/GooseCore6StateMachines.kt
android/app/src/main/java/com/noop/ui/GooseDeepLinkBus.kt
android/app/src/main/java/com/noop/ui/GooseLandscapeProfileState.kt
android/app/src/main/java/com/noop/ui/GooseLandscapeSystemBars.kt
android/app/src/main/java/com/noop/ui/GooseRoot.kt
android/app/src/main/java/com/noop/ui/biohack/IntakeStagingState.kt
android/app/src/main/java/com/noop/ui/designsystem/GooseBrandVectors.kt
android/app/src/main/java/com/noop/ui/designsystem/UndoTouchGuard.kt
android/app/src/main/java/com/noop/ui/trends/GooseBaselines.kt
android/app/src/test/java/com/noop/perf/R2ScalingBenchmarkTest.kt
android/app/src/main/java/com/noop/ui/designsystem/GooseCompoundColors.kt
android/app/src/main/java/com/noop/ui/device/OnboardingScreen.kt
android/app/src/main/java/com/noop/ui/device/TermsGate.kt
android/app/src/main/java/com/noop/ui/device/UpdatesInboxScreen.kt
android/app/src/main/assets/licenses/PlusJakartaSans-OFL.txt
android/app/src/main/assets/licenses/SpaceGrotesk-OFL.txt
android/app/src/main/java/com/noop/ui/designsystem/Motion.kt
android/app/src/main/java/com/noop/ui/designsystem/Odometer.kt
android/app/src/main/java/com/noop/ui/designsystem/field/CausalInterferometer.kt
android/app/src/main/java/com/noop/ui/designsystem/field/GooseFieldShader.kt
android/app/src/main/java/com/noop/ui/designsystem/field/ReticleOverlay.kt
android/app/src/main/java/com/noop/ui/designsystem/field/SpectralField.kt
android/app/src/main/java/com/noop/ui/designsystem/field/ThermalFluxField.kt
android/app/src/main/res/font/plus_jakarta_sans_medium.ttf
android/app/src/main/res/font/plus_jakarta_sans_regular.ttf
android/app/src/main/res/font/space_grotesk_light.ttf
android/app/src/main/res/font/space_grotesk_regular.ttf
android/app/src/test/java/com/noop/ui/designsystem/NeuralCortexPrimitivesTest.kt
android/app/src/test/java/com/noop/ui/biohack/BiohackFieldAndD07UiTest.kt
android/app/src/test/java/com/noop/ui/biohack/BiohackInterferometerAndClearanceTest.kt
android/app/src/test/java/com/noop/ui/nutrition/NutritionCanonicalAndInstrumentsTest.kt
android/app/src/main/java/com/noop/ui/today/TodayTimeStreamEngine.kt
android/app/src/test/java/com/noop/prefs/R3ZeroConfigPrefsTest.kt
android/app/src/test/java/com/noop/ui/GooseWorkflowsW01ToW18Test.kt
android/app/src/test/java/com/noop/ui/device/R3DeviceSettingsAboutTest.kt
android/app/src/test/java/com/noop/ui/recovery/R3RecoveryZeroDebtTest.kt
android/app/src/test/java/com/noop/ui/sleep/R3SleepZeroMonoTest.kt
android/app/src/test/java/com/noop/ui/today/TodayNeuralTimeStreamTest.kt
android/app/src/test/java/com/noop/ui/trends/R3TrendsZeroDebtTest.kt
android/app/src/test/java/com/noop/ui/twin/GooseTwinDialApertureTest.kt
Packages/StrandAnalytics/Tests/StrandAnalyticsTests/NightlyHrvJitterGateTests.swift
Packages/StrandCore/Tests/StrandCoreTests/DailyAnalysisTzJumpTests.swift
android/app/src/test/java/com/noop/ui/biohack/DoseMidnightPickerTest.kt
android/app/src/test/java/com/noop/biohack/BiohackStoreOffsetStampTest.kt
android/app/src/main/java/com/noop/ui/designsystem/CurveGeometry.kt
android/app/src/test/java/com/noop/ui/designsystem/CurveGeometryTest.kt
android/app/src/main/java/com/noop/notif/DoseDueNotifier.kt
android/app/src/main/java/com/noop/widget/DoseDueLoop.kt
android/app/src/main/java/com/noop/widget/DosesGlanceWidget.kt
android/app/src/main/java/com/noop/widget/DosesWidgetReceiver.kt
android/app/src/main/java/com/noop/widget/GooseWidgetDeepLinks.kt
android/app/src/main/res/xml/doses_widget_info.xml
android/app/src/test/java/com/noop/notif/DoseDueNotifierTest.kt
android/app/src/test/java/com/noop/widget/DoseDueSlotsTest.kt
android/app/src/test/java/com/noop/widget/DoseLoopPlanTest.kt
android/app/src/test/java/com/noop/widget/GooseWidgetDeepLinksTest.kt
android/app/src/test/java/com/noop/widget/DoseDueLoopAndroidTest.kt
android/app/src/main/java/com/noop/alarm/SmartWake.kt
android/app/src/main/java/com/noop/alarm/WakeReadback.kt
android/app/src/main/java/com/noop/ui/device/SettingsWristAlerts.kt
android/app/src/test/java/com/noop/alarm/SmartAlarmSingleFireTest.kt
android/app/src/test/java/com/noop/alarm/SmartWakeStateMachineTest.kt
android/app/src/test/java/com/noop/ble/MgStrapAlarmGateTest.kt
android/app/src/test/java/com/noop/ui/device/StrapHubHeadroomTest.kt
android/app/src/test/java/com/noop/ui/device/WristAlertPrefsCoverageTest.kt
android/app/src/test/java/com/noop/ui/sleep/SleepCoachTest.kt
android/app/src/main/java/com/noop/ui/healthspan/HealthspanCopy.kt
android/app/src/main/java/com/noop/ui/healthspan/HealthspanScreen.kt
android/app/src/test/java/com/noop/core/CoreAgeLessTest.kt
android/app/src/test/java/com/noop/core/HealthspanFixtures.kt
android/app/src/test/java/com/noop/ui/healthspan/HealthspanScreenTest.kt
android/app/src/test/java/com/noop/ui/trends/TrendsHealthspanDoorTest.kt
android/app/src/test/java/com/noop/alarm/SmartAlarmDirectBootTest.kt
android/app/src/test/java/com/noop/NoopApplicationDirectBootTest.kt
android/app/src/main/res/values/strings_goals.xml
android/app/src/main/java/com/noop/ui/strain/WorkoutSplitMath.kt
android/app/src/main/java/com/noop/ui/strain/WorkoutSplits.kt
android/app/src/test/java/com/noop/ingest/HealthConnectHeightTest.kt
android/app/src/test/java/com/noop/ingest/HealthExportBackoffTest.kt
android/app/src/test/java/com/noop/ui/device/DataSourcesDetachedImportTest.kt
android/app/src/test/java/com/noop/ui/strain/StrainA8BoundsTest.kt
android/app/src/test/java/com/noop/ui/strain/WorkoutSplitMathTest.kt
android/app/src/main/java/com/noop/ui/biohack/DoseReminderSettings.kt
android/app/src/main/java/com/noop/widget/WidgetRevision.kt
android/app/src/main/res/drawable/ic_widget_goose.xml
android/app/src/main/res/drawable/ic_widget_taken.xml
android/app/src/main/res/drawable/ic_widget_undo.xml
android/app/src/main/res/values/strings_doses_widget.xml
android/app/src/test/java/com/noop/ui/biohack/DoseReminderAnswerTest.kt
android/app/src/test/java/com/noop/widget/DosesWidgetModelTest.kt
android/app/src/test/java/com/noop/widget/WidgetRevisionTest.kt
android/app/src/test/java/com/noop/alarm/WakeReadbackRebootTest.kt
android/app/src/test/java/com/noop/alarm/WindDownPlanTest.kt
android/app/src/test/java/com/noop/ui/device/StrapHubBatteryAndEcgTest.kt
Tools/parity_cases/device_raw_sources.json
android/app/src/test/java/com/noop/ui/biohack/DoseTakenUndoTest.kt
android/app/src/main/baseline-prof.txt
android/app/src/main/res/drawable/goose_logo_mark.xml
Packages/GooseAppState/Sources/GooseAppState/GooseAppState.swift
Packages/GooseAppState/Tests/GooseAppStateTests/GooseAppStateTests.swift
Packages/GooseBiohack/Sources/GooseBiohack/GooseBiohack.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/GooseBiohackTests.swift
Packages/GooseBiohack/Sources/GooseBiohack/Catalog/CompoundsJSON.swift
Packages/GooseBiohack/Sources/GooseBiohack/Catalog/DoseWikiCatalogParser.swift
Packages/GooseBiohack/Sources/GooseBiohack/Catalog/PkCatalogModels.swift
Packages/GooseBiohack/Sources/GooseBiohack/Catalog/PkCompoundCatalog.swift
Packages/GooseBiohack/Sources/GooseBiohack/Catalog/PkCompoundCodec.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/DoseWikiCatalogParserTests.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/PkCompoundCatalogTests.swift
Tools/compounds.json
android/biohack-core/src/test/kotlin/com/noop/biohack/pk/LegacyPkCompoundCatalog.kt
android/biohack-core/src/test/kotlin/com/noop/biohack/pk/PkCompoundCatalogJsonTest.kt
Packages/GooseBiohack/Sources/GooseBiohack/PK/DoseNight.swift
Packages/GooseBiohack/Sources/GooseBiohack/PK/Pharmacokinetics.swift
Packages/GooseBiohack/Sources/GooseBiohack/PK/PkEngine.swift
Packages/GooseBiohack/Sources/GooseBiohack/PK/PkEthanolModel.swift
Packages/GooseBiohack/Sources/GooseBiohack/PK/PkFoodBridge.swift
Packages/GooseBiohack/Sources/GooseBiohack/PK/PkForecast.swift
Packages/GooseBiohack/Sources/GooseBiohack/PK/PkKotlinCompat.swift
Packages/GooseBiohack/Sources/GooseBiohack/PK/PkModels.swift
Packages/GooseBiohack/Sources/GooseBiohack/PK/PkOverlapNotes.swift
Packages/GooseBiohack/Sources/GooseBiohack/PK/PkReconstitutionMath.swift
Packages/GooseBiohack/Sources/GooseBiohack/PK/PkSimilarDayMatcher.swift
Packages/GooseBiohack/Sources/GooseBiohack/PK/PkSolver.swift
Packages/GooseBiohack/Sources/GooseBiohack/PK/PkSteadyState.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/PkCodecGuardTests.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/PkConcurrencyTests.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/PkEngineTests.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/PkFoodBridgeTests.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/PkLegacyAndMathTests.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/PkOverlapAndSimilarDayTests.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/PkSolverTests.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/PkTestSupport.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/PkTimeZoneTests.swift
Packages/GooseBiohack/Sources/GooseBiohack/Store/BiohackJsonCodec.swift
Packages/GooseBiohack/Sources/GooseBiohack/Store/BiohackSchema.swift
Packages/GooseBiohack/Sources/GooseBiohack/Store/BiohackStore.swift
Packages/GooseBiohack/Sources/GooseBiohack/Store/BiohackStoreModels.swift
Packages/GooseBiohack/Sources/GooseBiohack/Store/BiohackStoreValidation.swift
Packages/GooseBiohack/Sources/GooseBiohack/Store/OrgJson.swift
Packages/GooseBiohack/Sources/GooseBiohack/Store/PendingFoodWrite.swift
Packages/GooseBiohack/Sources/GooseBiohack/Store/SqliteBiohackStore.swift
Packages/GooseBiohack/Sources/GooseBiohack/Store/TwinVaultState.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/BiohackJsonCodecTests.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/BiohackSchemaTests.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/BiohackStoreTests.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/D34RegressionTests.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/StoreTestSupport.swift
Packages/GooseBiohack/Sources/GooseBiohack/Archive/BiohackVaultCodec.swift
Packages/GooseBiohack/Sources/GooseBiohack/Archive/FoodCutDigest.swift
Packages/GooseBiohack/Sources/GooseBiohack/Archive/GooseBackupPrefsCodec.swift
Packages/GooseBiohack/Sources/GooseBiohack/Archive/JavaCanonicalJSON.swift
Packages/GooseBiohack/Sources/GooseBiohack/Archive/JavaDoubleToString.swift
Packages/GooseBiohack/Sources/GooseBiohack/Archive/NoopBakArchive.swift
Packages/GooseBiohack/Sources/GooseBiohack/Archive/Sha256.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/ArchiveGoldenTests.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/D35RegressionTests.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/VaultGoldenTests.swift
Tools/parity_cases/biohack_store/food_cut_golden.json
Tools/parity_cases/biohack_store/generator/Gen.kt
Tools/parity_cases/biohack_store/generator/README.md
Tools/parity_cases/biohack_store/generator/regenerate.sh
Tools/parity_cases/biohack_store/generator/shim/android/content/ContentValues.java
Tools/parity_cases/biohack_store/generator/shim/android/content/Context.java
Tools/parity_cases/biohack_store/generator/shim/android/database/Cursor.java
Tools/parity_cases/biohack_store/generator/shim/android/database/SQLException.java
Tools/parity_cases/biohack_store/generator/shim/android/database/sqlite/SQLiteCursor.java
Tools/parity_cases/biohack_store/generator/shim/android/database/sqlite/SQLiteDatabase.java
Tools/parity_cases/biohack_store/generator/shim/android/database/sqlite/SQLiteException.java
Tools/parity_cases/biohack_store/generator/shim/android/database/sqlite/SQLiteOpenHelper.java
Tools/parity_cases/biohack_store/generator/shim/android/os/Build.java
Tools/parity_cases/biohack_store/generator/shim/android/util/Log.java
Tools/parity_cases/biohack_store/schema_golden_v1_v5.json
Tools/parity_cases/biohack_store/vault_golden_1000.json
Tools/parity_cases/biohack_store/android_synthetic_noopbak.zip
Packages/GooseBiohack/Sources/GooseBiohack/Stats/BiomarkerVault.swift
Packages/GooseBiohack/Sources/GooseBiohack/Stats/BlockBootstrapStats.swift
Packages/GooseBiohack/Sources/GooseBiohack/Stats/CausalInterferometerMath.swift
Packages/GooseBiohack/Sources/GooseBiohack/Stats/DoseSupplyEffect.swift
Packages/GooseBiohack/Sources/GooseBiohack/Stats/FalseDiscoveryRate.swift
Packages/GooseBiohack/Sources/GooseBiohack/Stats/JournalCovariateBalance.swift
Packages/GooseBiohack/Sources/GooseBiohack/Stats/JournalImpactEngine.swift
Packages/GooseBiohack/Sources/GooseBiohack/Stats/KotlinXorWow.swift
Packages/GooseBiohack/Sources/GooseBiohack/Stats/Nof1ProtocolEngine.swift
Packages/GooseBiohack/Sources/GooseBiohack/Stats/SplitMix64.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/InterferometerGoldenTests.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/KotlinRandomGoldenTests.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/StatsGoldenSupport.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/StatsGoldenTests.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/StatsPortedTests.swift
Tools/parity_cases/biohack_stats/README.md
Tools/parity_cases/biohack_stats/interferometer_golden.json
Tools/parity_cases/biohack_stats/splitmix64_golden.json
Tools/parity_cases/biohack_stats/stats_golden.json
Tools/parity_cases/biohack_stats/xorwow_golden.json
android/biohack-core/src/main/kotlin/com/noop/biohack/CausalInterferometerMath.kt
android/biohack-core/src/test/kotlin/com/noop/biohack/StatsGoldenFixtureTest.kt
Packages/GooseBiohack/Sources/GooseBiohack/Journal/JavaRegex.swift
Packages/GooseBiohack/Sources/GooseBiohack/Journal/JournalSentenceParser.swift
Packages/GooseBiohack/Sources/GooseBiohack/Journal/SailingTelemetryEngine.swift
Packages/GooseBiohack/Sources/GooseBiohack/Twin/ActivityUnlockLedger.swift
Packages/GooseBiohack/Sources/GooseBiohack/Twin/GoosePondAtlasLut.swift
Packages/GooseBiohack/Sources/GooseBiohack/Twin/GoosePondSceneProjection.swift
Packages/GooseBiohack/Sources/GooseBiohack/Twin/GoosePondWorldEngine.swift
Packages/GooseBiohack/Sources/GooseBiohack/Twin/GoosePondWorldModels.swift
Packages/GooseBiohack/Sources/GooseBiohack/Twin/GooseQuipCompiler.swift
Packages/GooseBiohack/Sources/GooseBiohack/Twin/GooseTwinAtlasLut.swift
Packages/GooseBiohack/Sources/GooseBiohack/Twin/GooseTwinModels.swift
Packages/GooseBiohack/Sources/GooseBiohack/Twin/GooseTwinStateMachine.swift
Packages/GooseBiohack/Sources/GooseBiohack/Twin/SchmittHysteresisResolver.swift
Packages/GooseBiohack/Sources/GooseBiohack/Twin/WorkoutProvenanceVerifier.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/JournalSailingGoldenTests.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/JournalSailingPortedTests.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/TwinGoldenSupport.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/TwinGoldenTests.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/TwinPondPortedTests.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/TwinPortedTests.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/TwinQuipPortedTests.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/TwinStateMachinePortedTests.swift
Tools/parity_cases/biohack_twin/README.md
Tools/parity_cases/biohack_twin/journal_sailing_golden.json
Tools/parity_cases/biohack_twin/twin_golden.json
android/biohack-core/src/test/kotlin/com/noop/biohack/GoldenJson.kt
android/biohack-core/src/test/kotlin/com/noop/biohack/TwinAndJournalGoldenFixtureTest.kt
Packages/GooseBiohack/Tests/GooseBiohackTests/Biohack1000TraceParityTests.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/R601DebtRegressionTests.swift
Packages/NoopCoreJNI/Sources/NoopCoreCheck/BiohackParityCheck.swift
Tools/parity_cases/biohack/README.md
Tools/parity_cases/biohack/traces_1000.json
Config/Goose.xcconfig
GooseiOS.yml
GooseiOS/App/GooseApp.swift
GooseiOS/App/GooseHost.swift
GooseiOS/App/RootTabView.swift
GooseiOS/Health/HealthAccess.swift
GooseiOS/Resources/Fonts/inter.ttf
GooseiOS/Resources/Fonts/plus_jakarta_sans_medium.ttf
GooseiOS/Resources/Fonts/plus_jakarta_sans_regular.ttf
GooseiOS/Resources/Fonts/roboto_mono.ttf
GooseiOS/Resources/Fonts/space_grotesk_light.ttf
GooseiOS/Resources/Fonts/space_grotesk_regular.ttf
GooseiOS/Resources/GooseiOS.entitlements
GooseiOS/Resources/Info.plist
GooseiOS/Resources/Licenses/ATTRIBUTION.md
GooseiOS/Resources/Licenses/Inter-OFL.txt
GooseiOS/Resources/Licenses/LICENSE
GooseiOS/Resources/Licenses/NOTICE
GooseiOS/Resources/Licenses/PlusJakartaSans-OFL.txt
GooseiOS/Resources/Licenses/RobotoMono-OFL.txt
GooseiOS/Resources/Licenses/SpaceGrotesk-OFL.txt
GooseiOS/Resources/Licenses/SwiftCrypto-LICENSE.txt
GooseiOS/Resources/Licenses/SwiftCrypto-NOTICE.txt
GooseiOS/Transport/BackfillPolicy.swift
GooseiOS/Transport/ClientHelloOutcome.swift
GooseiOS/Transport/Commands.swift
GooseiOS/Transport/DisUnbondedRead.swift
GooseiOS/Transport/FirmwareAttribution.swift
GooseiOS/Transport/HelloSuppression.swift
GooseiOS/Transport/LastSyncAttribution.swift
GooseiOS/Transport/LiveHeartRateReadability.swift
GooseiOS/Transport/PendingConnectReplay.swift
GooseiOS/Transport/PendingSyncDiagnostic.swift
GooseiOS/Transport/StandardHeartRate.swift
GooseiOS/Transport/StrapLogArchive.swift
GooseiOS/Transport/StuckStrapDetector.swift
GooseiOS/Transport/Whoop4BondAck.swift
GooseiOS/Transport/WhoopModel.swift
GooseiOSShared/GooseDoseActivityAttributes.swift
GooseiOSShared/WidgetSnapshot.swift
GooseiOSTests/GooseiOSContractTests.swift
GooseiOSWidgets/GooseWidgetBundle.swift
GooseiOSWidgets/GooseiOSWidgets.entitlements
GooseiOSWidgets/Info.plist
Tools/prepare-ios-sideload-app.sh
Packages/GooseAppState/Sources/GooseAppState/Design/GooseCompoundSlotResolver.swift
Packages/GooseAppState/Sources/GooseAppState/Design/GooseDesignTokens.swift
Packages/GooseAppState/Sources/GooseAppState/Design/GooseDesignTypes.swift
Packages/GooseAppState/Tests/GooseAppStateTests/DesignTokensParityTests.swift
Tools/parity_cases/design/README.md
Tools/parity_cases/design/compound_slots_1000.json
android/app/src/test/java/com/noop/ui/designsystem/DesignTokensParityTest.kt
spec/design-tokens.json
Packages/GooseBiohack/Sources/GooseBiohackParity/BiohackTraceParity.swift
Packages/NoopCoreJNI/Sources/NoopCore/CoreGooseBench.swift
Packages/NoopCoreJNI/Sources/NoopCoreCheck/BiohackBenchCheck.swift
android/app/src/androidTest/java/com/noop/core/GooseSnapshotLatencyBenchTest.kt
GooseiOS/Health/HealthExportMerge.swift
GooseiOS/Health/HealthKitBridge.swift
GooseiOS/Health/HealthWritebackBackgroundScheduler.swift
GooseiOS/Transport/BLEManager.swift
GooseiOS/Transport/FrameRouter.swift
GooseiOS/Transport/GooseTransportAdapters.swift
GooseiOS/Transport/LiveHRSource.swift
GooseiOS/Transport/LiveState.swift
GooseiOS/Transport/SourceCoordinator.swift
GooseiOS/Transport/StandardHRSource.swift
GooseiOS/Audio/GoosePiezoPlayer.swift
Packages/GooseAppState/Sources/GooseAppState/Audio/GoosePiezoSynth.swift
Packages/GooseAppState/Tests/GooseAppStateTests/PiezoSynthParityTests.swift
Tools/parity_cases/audio/README.md
Tools/parity_cases/audio/piezo_pcm_160.json
android/app/src/test/java/com/noop/ui/twin/PiezoSynthParityGenTest.kt
GooseiOS/Design/Field/CausalInterferometerView.swift
GooseiOS/Design/Field/GoosePondSceneView.swift
GooseiOS/Design/Field/GooseRaster.swift
GooseiOS/Design/Field/GooseTwinDialApertureView.swift
GooseiOS/Design/Field/ThermalFluxFieldView.swift
GooseiOS/Design/GooseSwiftUITheme.swift
GooseiOSTests/FieldShaderContractTests.swift
Packages/GooseAppState/Sources/GooseAppState/Demo/GooseDemoScenario.swift
Packages/GooseAppState/Sources/GooseAppState/Inputs/GooseRecords.swift
Packages/GooseAppState/Sources/GooseAppState/Snapshots/CoreSnapshots.swift
Packages/GooseAppState/Sources/GooseAppState/Snapshots/DoseDetailSnapshot.swift
Packages/GooseAppState/Sources/GooseAppState/Snapshots/FoodDaySnapshot.swift
Packages/GooseAppState/Sources/GooseAppState/Snapshots/GoosePkSampling.swift
Packages/GooseAppState/Sources/GooseAppState/Snapshots/GooseScheduleSlots.swift
Packages/GooseAppState/Sources/GooseAppState/Snapshots/SubstancesSnapshot.swift
Packages/GooseAppState/Sources/GooseAppState/Snapshots/TodaySnapshot.swift
Packages/GooseAppState/Sources/GooseAppState/Snapshots/TrendsSnapshot.swift
Packages/GooseAppState/Sources/GooseAppState/Wire/Float32Base64.swift
Packages/GooseAppState/Tests/GooseAppStateTests/SnapshotTests.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/R602bDebtRegressionTests.swift
Packages/NoopCoreJNI/Sources/NoopCore/CoreGoose.swift
Packages/NoopCoreJNI/Sources/NoopCoreCheck/GooseSnapshotCheck.swift
GooseiOS/Design/Field/GoosePondLivingWorld.swift
GooseiOS/Design/Field/GooseTwinDialInteraction.swift
GooseiOS/Resources/Twin/goose_pond_tiles.png
GooseiOS/Resources/Twin/goose_twin_atlas.png
GooseiOSTests/TwinPondContractTests.swift
android/app/compose-stability.conf
android/app/src/main/java/com/noop/core/CoreGoose.kt
android/app/src/main/java/com/noop/core/CoreGooseWire.kt
android/app/src/main/java/com/noop/ui/today/TodayCoreStream.kt
android/app/src/test/java/com/noop/biohack/BundledCompoundCatalogTest.kt
android/app/src/test/java/com/noop/core/CoreGooseWireTest.kt
android/app/src/test/java/com/noop/stability/ComposeStabilityConfTest.kt
android/app/src/test/java/com/noop/ui/today/TodayCoreFallbackTest.kt
android/app/src/test/java/com/noop/ui/today/TodayCoreStreamParityTest.kt
android/app/src/test/resources/goose_core/today_core_A_input.json
android/app/src/test/resources/goose_core/today_core_A_output.json
android/app/src/test/resources/goose_core/today_core_B_input.json
android/app/src/test/resources/goose_core/today_core_B_output.json
android/app/src/test/java/com/noop/core/CoreGooseDispatcherTest.kt
GooseiOS/App/GooseAppModel.swift
GooseiOS/App/GooseLiveInputs.swift
GooseiOS/App/GooseSnapshotBundle.swift
GooseiOS/App/GooseStoreCoordinator.swift
GooseiOS/App/GooseStrapLink.swift
GooseiOS/App/GooseTwinHost.swift
GooseiOS/Screens/Common/GooseScreenKit.swift
GooseiOS/Screens/Doses/DoseDetailScreen.swift
GooseiOS/Screens/Doses/DosesScreen.swift
GooseiOS/Screens/Doses/QuickLogSheet.swift
GooseiOS/Screens/More/MoreScreen.swift
GooseiOS/Screens/Today/PocketPondSheet.swift
GooseiOS/Screens/Today/TodayScreen.swift
GooseiOS/Screens/Trends/TrendsScreen.swift
GooseiOSTests/GooseScreensContractTests.swift
GooseiOSUITests/GooseDemoWalkthroughUITests.swift
android/app/src/test/java/com/noop/ui/today/TodayCoreCheckInTwinParityTest.kt
android/app/src/test/resources/goose_core/dose_detail_core_A_input.json
android/app/src/test/resources/goose_core/dose_detail_core_A_output.json
android/app/src/test/resources/goose_core/dose_detail_core_B_input.json
android/app/src/test/resources/goose_core/dose_detail_core_B_output.json
android/app/src/test/resources/goose_core/substances_core_A_input.json
android/app/src/test/resources/goose_core/substances_core_A_output.json
android/app/src/test/resources/goose_core/substances_core_B_input.json
android/app/src/test/resources/goose_core/substances_core_B_output.json
android/app/src/test/resources/goose_core/substances_core_C_input.json
android/app/src/test/resources/goose_core/substances_core_C_output.json
android/app/src/test/resources/goose_core/today_core_C_input.json
android/app/src/test/resources/goose_core/today_core_C_output.json
android/app/src/test/resources/goose_core/today_core_D_input.json
android/app/src/test/resources/goose_core/today_core_D_output.json
GooseiOS/App/GooseWhoopStoreHandle.swift
GooseiOSShared/GooseColor.swift
GooseiOSShared/GooseDarwinSync.swift
GooseiOSShared/GooseDoseWidgetState.swift
GooseiOSShared/GooseWidgetActionRunner.swift
GooseiOSTests/GooseWidgetContractTests.swift
GooseiOSWidgets/GooseDoseWidget.swift
GooseiOSWidgets/Intents/GooseDoseIntents.swift
Packages/GooseBiohack/Sources/GooseBiohack/Commit/DoseDueSlots.swift
Packages/GooseBiohack/Sources/GooseBiohack/Commit/IntakeCommit.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/IntakeCommitTests.swift
android/app/src/test/resources/goose_core/food_day_A_input.json
android/app/src/test/resources/goose_core/food_day_A_output.json
android/app/src/test/resources/goose_core/food_day_B_input.json
android/app/src/test/resources/goose_core/food_day_B_output.json
android/app/src/test/resources/goose_core/today_core_E_input.json
android/app/src/test/resources/goose_core/today_core_E_output.json
android/app/src/test/resources/goose_core/trends_A_input.json
android/app/src/test/resources/goose_core/trends_A_output.json
android/app/src/test/resources/goose_core/trends_B_input.json
android/app/src/test/resources/goose_core/trends_B_output.json
GooseiOS/App/GooseLiveActivityController.swift
GooseiOSShared/GooseDoseLiveActivityBuilder.swift
GooseiOSTests/GooseLiveActivityContractTests.swift
GooseiOSWidgets/LiveActivity/GooseDoseLiveActivity.swift
GooseiOSWidgets/LiveActivity/GooseDoseLiveActivityIntent.swift
GooseiOS/Design/GooseScrubGesture.swift
GooseiOSTests/VisualPolishContractTests.swift
GooseiOSTests/CoreLinkTests.swift
Tools/parity_cases/goose_ui/.gitkeep
GooseiOS/App/GooseNavigator.swift
GooseiOSTests/GooseNavigatorTests.swift
GooseiOSTests/GooseShellDateTests.swift
GooseiOSTests/GooseStrainUnitsTests.swift
GooseiOSUITests/GooseBackHistoryUITests.swift
GooseiOSUITests/GooseDateStepperUITests.swift
GooseiOSUITests/GooseFoodSourceUITests.swift
GooseiOSUITests/GooseSelectedDayTabsUITests.swift
Packages/NoopCoreJNI/Sources/NoopCoreCheck/NightOracle.swift
Tools/parity_cases/night_oracle/README.md
Tools/parity_cases/night_oracle/expected.json
Tools/parity_cases/night_oracle/known_baseline_gaps.json
Tools/parity_cases/night_oracle/manifest.json
Tools/parity_cases/night_oracle/scenario.json
Tools/parity_cases/night_oracle/seed.sql
android/app/src/test/java/com/noop/core/NightOracleTest.kt
GooseiOSTests/HealthQueryTimeoutTests.swift
Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreAnalysisF5Tests.swift
Packages/StrandCore/Sources/StrandCore/SleepAnalysisInputs.swift
android/app/src/test/java/com/noop/ble/EcgCaptureStopLatchTest.kt
android/app/src/test/java/com/noop/ingest/HealthConnectPersistenceTest.kt
Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreWriteTests.swift
android/app/src/main/java/com/noop/core/CoreWrite.kt
android/app/src/test/java/com/noop/core/CoreWriteTest.kt
Packages/StrandCore/Sources/StrandCore/DailyAnalysis/DailyAnalysis.swift
Packages/StrandCore/Sources/StrandCore/DailyAnalysis/DailyAnalysisChargeBaselines.swift
Packages/StrandCore/Sources/StrandCore/DailyAnalysis/DailyAnalysisDayReuse.swift
Packages/StrandCore/Sources/StrandCore/DailyAnalysis/DailyAnalysisDeviceOwnership.swift
Packages/StrandCore/Sources/StrandCore/DailyAnalysis/DailyAnalysisDiagnostics.swift
Packages/StrandCore/Sources/StrandCore/DailyAnalysis/DailyAnalysisFitnessAge.swift
Packages/StrandCore/Sources/StrandCore/DailyAnalysis/DailyAnalysisMaintenance.swift
Packages/StrandCore/Sources/StrandCore/DailyAnalysis/DailyAnalysisNightScan.swift
Packages/StrandCore/Sources/StrandCore/DailyAnalysis/DailyAnalysisPass.swift
Packages/StrandCore/Sources/StrandCore/DailyAnalysis/DailyAnalysisRecovery.swift
Packages/StrandCore/Sources/StrandCore/DailyAnalysis/DailyAnalysisScorePersistence.swift
Packages/StrandCore/Sources/StrandCore/DailyAnalysis/DailyAnalysisScoreWindow.swift
Packages/StrandCore/Sources/StrandCore/DailyAnalysis/DailyAnalysisSleep.swift
Packages/StrandCore/Sources/StrandCore/DailyAnalysis/DailyAnalysisSleepPersistence.swift
Packages/StrandCore/Sources/StrandCore/DailyAnalysis/DailyAnalysisStepEstimates.swift
Packages/StrandCore/Sources/StrandCore/DailyAnalysis/DailyAnalysisWindows.swift
Packages/StrandCore/Sources/StrandCore/DailyAnalysis/DailyAnalysisWorkouts.swift
Packages/StrandCore/Sources/StrandCore/DailyAnalysis/UnescalatedTask.swift
android/app/src/main/java/com/noop/ui/AppViewModelActiveWorkout.kt
android/app/src/main/java/com/noop/ui/AppViewModelAlarms.kt
android/app/src/main/java/com/noop/ui/AppViewModelBleSync.kt
android/app/src/main/java/com/noop/ui/AppViewModelCapture.kt
android/app/src/main/java/com/noop/ui/AppViewModelCoaching.kt
android/app/src/main/java/com/noop/ui/AppViewModelDaily.kt
android/app/src/main/java/com/noop/ui/AppViewModelDevices.kt
android/app/src/main/java/com/noop/ui/AppViewModelHealthConnect.kt
android/app/src/main/java/com/noop/ui/AppViewModelSleepEdit.kt
android/app/src/main/java/com/noop/ui/AppViewModelWorkoutHistory.kt
Packages/NoopCoreJNI/Sources/NoopCore/CoreNightFunnels.swift
Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreNightFunnelsTests.swift
android/app/src/main/java/com/noop/analytics/DayTimeCodec.kt
android/app/src/main/java/com/noop/analytics/NapModels.kt
android/app/src/test/java/com/noop/analytics/DayTimeCodecDayBoundsTest.kt
android/app/src/test/java/com/noop/analytics/DayTimeCodecStagesTest.kt
Packages/GooseBiohack/Sources/GooseBiohack/Units/CanonicalUnits.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/CanonicalUnitsTests.swift
Packages/StrandCore/Sources/StrandCore/Time/GooseTime.swift
Packages/StrandCore/Tests/StrandCoreTests/GooseTimeTests.swift
Packages/WhoopStore/Sources/WhoopStore/MetrologyEpochStore.swift
Packages/WhoopStore/Sources/WhoopStore/OriginKind.swift
Packages/WhoopStore/Tests/WhoopStoreTests/MetrologyAndSnapshotGateTests.swift
Packages/GooseAppState/Sources/GooseAppState/Snapshots/RecordRefs.swift
Packages/GooseAppState/Tests/GooseAppStateTests/RecordRefsTests.swift
Packages/NoopCoreJNI/Tests/NoopCoreTests/NightRefProjectionTests.swift
android/app/src/test/java/com/noop/ui/sleep/NightRefSleepActionsTest.kt
Packages/GooseAppState/Sources/GooseAppState/Analyst/ObservatoryQuery.swift
Packages/GooseAppState/Sources/GooseAppState/Capture/CaptureRanker.swift
Packages/GooseAppState/Sources/GooseAppState/Capture/SmartCaptureParser.swift
Packages/GooseAppState/Sources/GooseAppState/Provenance/ProvenanceTrace.swift
Packages/GooseAppState/Tests/GooseAppStateTests/CaptureEngineTests.swift
Packages/GooseAppState/Tests/GooseAppStateTests/ObservatoryQueryTests.swift
Packages/GooseAppState/Tests/GooseAppStateTests/ProvenanceTraceTests.swift
Packages/NoopCoreJNI/Sources/NoopCore/CoreCapture.swift
Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreCaptureTests.swift
Packages/StrandAnalytics/Sources/StrandAnalytics/Changepoint/PeltDetector.swift
Packages/StrandAnalytics/Tests/StrandAnalyticsTests/AthleticLowHrWakeAuditTests.swift
Packages/StrandAnalytics/Tests/StrandAnalyticsTests/PeltDetectorTests.swift
android/app/src/main/java/com/noop/core/CoreCapture.kt
GooseiOS/Screens/Common/GooseEntryTime.swift
GooseiOSTests/GoosePastEntryTests.swift
GooseiOSUITests/GoosePastDayLogUITests.swift
GooseiOSUITests/GooseUITestFoodStore.swift
GooseiOS/App/GooseUITestHealthGate.swift
GooseiOSTests/GooseHealthStatusStartupTests.swift
GooseiOSUITests/GooseHealthStartupUITests.swift
Packages/GooseAppState/Sources/GooseAppState/Spacetime/PhaseLockEngine.swift
Packages/GooseAppState/Sources/GooseAppState/Spacetime/SpacetimeMicroEngine.swift
Packages/GooseAppState/Tests/GooseAppStateTests/SpacetimeEnginesTests.swift
android/app/src/test/java/com/noop/ui/designsystem/SpacetimeEnginesTest.kt
GooseiOSTests/SpacetimeMicroTrendsTests.swift
Packages/GooseAppState/Sources/GooseAppState/Analyst/RegimeShifts.swift
Packages/GooseAppState/Sources/GooseAppState/Calibration/GooseCalibrationStage.swift
Packages/GooseAppState/Sources/GooseAppState/Provenance/SourceMergePolicy.swift
Packages/GooseAppState/Sources/GooseAppState/Spacetime/PhaseOutputMode.swift
Packages/GooseAppState/Tests/GooseAppStateTests/GooseCalibrationStageTests.swift
Packages/GooseAppState/Tests/GooseAppStateTests/PhaseOutputModeTests.swift
Packages/GooseAppState/Tests/GooseAppStateTests/RegimeShiftsScalingBenchTests.swift
Packages/GooseAppState/Tests/GooseAppStateTests/RegimeShiftsTests.swift
Packages/GooseAppState/Tests/GooseAppStateTests/SourceMergePolicyTests.swift
Packages/GooseAppState/Tests/GooseAppStateTests/SourceMergeScalingBenchTests.swift
Packages/GooseAppState/Tests/GooseAppStateTests/Spo2SchemaTests.swift
Packages/GooseBiohack/Sources/GooseBiohack/Twin/TwinStateReadout.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/TwinStateReadoutTests.swift
android/app/src/main/java/com/noop/ui/today/GooseCalibrationStage.kt
android/app/src/main/java/com/noop/ui/today/GooseSourceMerge.kt
android/app/src/main/java/com/noop/ui/twin/TwinStateReadout.kt
android/app/src/test/java/com/noop/ui/goose/SpacetimeRenderTests/SpacetimeRenderTestHelpers.kt
android/app/src/test/java/com/noop/ui/today/GooseCalibrationStageTest.kt
android/app/src/test/java/com/noop/ui/today/GooseSourceMergeScalingBenchTest.kt
android/app/src/test/java/com/noop/ui/today/GooseSourceMergeTest.kt
android/app/src/test/java/com/noop/ui/twin/TwinStateReadoutTest.kt
GooseiOS/App/GooseAppDelegate.swift
GooseiOS/App/GooseWriterAdmission.swift
Packages/GooseAppState/Sources/GooseAppState/Calendar/DayWindow.swift
Packages/GooseAppState/Tests/GooseAppStateTests/DayWindowR1aTests.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/DoseSlotR1aTests.swift
android/app/src/test/java/com/noop/ui/GooseR1aAndroidContractsTest.kt
GooseiOS/App/GooseAnalysisRunner.swift
GooseiOS/App/GooseBackupExport.swift
GooseiOS/App/GooseRoutes.swift
GooseiOS/App/GooseStoreCoordinator+Import.swift
GooseiOS/App/GooseStoreCoordinator+LiveRead.swift
GooseiOS/Health/GooseHealthLink.swift
GooseiOS/Import/GooseImportService.swift
GooseiOS/Screens/Common/GooseSourceRows.swift
GooseiOS/Screens/Journal/JournalScreen.swift
GooseiOS/Screens/More/AboutLicencesView.swift
GooseiOS/Screens/More/StrapAdvancedBleSafetyView.swift
GooseiOSShared/GooseStoreFileLock.swift
GooseiOSTests/GooseBackupExportTests.swift
GooseiOSTests/GooseHealthLinkTests.swift
GooseiOSTests/GooseImportServiceTests.swift
GooseiOSTests/GooseRawToGlassTests.swift
GooseiOSTests/GooseTwinParityTests.swift
GooseiOSTests/GooseWriterAdmissionTests.swift
Packages/WhoopStore/Sources/WhoopStore/RrProvenanceStore.swift
android/app/src/main/java/com/noop/ui/device/GooseSourceRows.kt
android/app/src/main/java/com/noop/ui/journal/JournalHost.kt
android/app/src/main/java/com/noop/ui/today/GooseSampleSandbox.kt
android/app/src/test/java/com/noop/ui/GooseAndroidDataTruthTest.kt
android/app/src/test/java/com/noop/ui/GooseAndroidShellNavTest.kt
GooseiOS/Screens/Setup/SetupScreen.swift
GooseiOSTests/GooseColdStartTests.swift
GooseiOSUITests/GooseBackupFilesUITests.swift
GooseiOSUITests/GooseColdStartUITests.swift
android/app/src/test/java/com/noop/ui/GooseAndroidArrivalTest.kt
GooseiOS/Screens/Doses/DoseScheduleEditorSheet.swift
GooseiOSTests/GooseHeroCaptureTests.swift
GooseiOSTests/GooseSecondaryLoopTests.swift
GooseiOSUITests/GooseHeroCaptureUITests.swift
GooseiOSUITests/GooseJournalCaptureTestSupport.swift
android/app/src/main/java/com/noop/ui/designsystem/GooseCaptureSheetPrimitives.kt
android/app/src/main/java/com/noop/ui/designsystem/GoosePlaybackOutputStore.kt
android/app/src/main/java/com/noop/ui/trends/AlignedNightsDetail.kt
android/app/src/test/java/com/noop/ui/GooseAndroidHeroCaptureTest.kt
android/app/src/test/java/com/noop/ui/GooseAndroidSecondaryLoopTest.kt
GooseiOS/App/GooseCapturePresentation.swift
GooseiOS/App/GooseGoldenFixtureBoot.swift
GooseiOS/App/GooseJournalController.swift
GooseiOS/App/GoosePrefsStore.swift
GooseiOS/App/GooseSnapshotStore.swift
GooseiOS/App/GooseSourcesController.swift
GooseiOS/Design/Core14/GooseCore14Controls.swift
GooseiOS/Design/Core14/GooseCore14Models.swift
GooseiOS/Design/Core14/GooseCore14Motion.swift
GooseiOS/Design/Core14/GooseCore14Plot.swift
GooseiOS/Design/Core14/GooseCore14ScaleAndMeter.swift
GooseiOS/Design/Core14/GooseCore14ShellAndSheet.swift
GooseiOS/Design/Core14/GooseCore14SurfaceAndType.swift
GooseiOS/Design/GooseDotMatrixNumeralView.swift
GooseiOS/Screens/Activity/ActivityQuickCaptureSheet.swift
GooseiOS/Screens/Doses/DosesCalendarScreen.swift
GooseiOS/Screens/Doses/GooseCaptureSupport.swift
GooseiOS/Screens/Doses/GooseSupplyPane.swift
GooseiOS/Screens/More/BloodworkVaultScreen.swift
GooseiOS/Screens/More/DayReviewAndSettingsScreen.swift
GooseiOS/Screens/More/GooseBloodworkVault.swift
GooseiOS/Screens/More/HardwareTelemetryScreen.swift
GooseiOS/Screens/More/HealthspanScreen.swift
GooseiOS/Screens/More/StrapHubAndDevicesScreen.swift
GooseiOS/Screens/Recovery/HealthMonitorScreen.swift
GooseiOS/Screens/Recovery/RecoveryDetailScreen.swift
GooseiOS/Screens/Recovery/StressAndBreatheScreen.swift
GooseiOS/Screens/Sleep/SleepHistoryAndPlannerScreen.swift
GooseiOS/Screens/Strain/StrainAndWorkoutsScreen.swift
GooseiOS/Screens/Today/TodayModels.swift
GooseiOS/Screens/Trends/AlignedNightsCard.swift
GooseiOS/Screens/Trends/MetricHistoryScreen.swift
GooseiOS/Transport/BleCentralSession.swift
GooseiOS/Transport/BleGattTransport.swift
GooseiOS/Transport/WhoopOffloadCoordinator.swift
GooseiOSTests/GoldenFixtureBootTests.swift
GooseiOSTests/GooseCore14PlotParityTests.swift
GooseiOSTests/GooseCore14PrimitivesTests.swift
GooseiOSTests/GooseStoreCoordinatorLiveReadTests.swift
GooseiOSTests/NoLegacyUiFallbackTests.swift
GooseiOSTests/Whoop5TransportTests.swift
Packages/GooseAppState/Sources/GooseAppState/Bridge/BiomarkerBridge.swift
Packages/GooseAppState/Sources/GooseAppState/Snapshots/GooseCompoundResolver.swift
Packages/GooseAppState/Sources/GooseAppState/Snapshots/GooseGoldenSnapshot.swift
Packages/GooseAppState/Sources/GooseAppState/Snapshots/PkOverlaySnapshot.swift
Packages/GooseAppState/Tests/GooseAppStateTests/GoldenSnapshotFixtureTests.swift
Packages/GooseAppState/Tests/GooseAppStateTests/GooseAppStateV6Tests.swift
Packages/GooseAppState/Tests/GooseAppStateTests/GooseCore14TokenTests.swift
Packages/GooseBiohack/Sources/GooseBiohack/Commit/AdherenceCalendar.swift
Packages/GooseBiohack/Sources/GooseBiohack/Commit/InjectionSiteAdvisor.swift
Packages/GooseBiohack/Sources/GooseBiohack/PK/PkDailyExposureSummary.swift
Packages/GooseBiohack/Sources/GooseBiohack/PK/PkHorizonEngine.swift
Packages/GooseBiohack/Sources/GooseBiohack/Stats/ProgramResponseRollup.swift
Packages/GooseBiohack/Sources/GooseBiohack/Stats/TrialAutoObserver.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/Pk100xEnginesTests.swift
Packages/NoopCoreJNI/Sources/NoopCore/CoreBiohack.swift
Packages/NoopCoreJNI/Sources/NoopCore/NoopCoreExports.swift
Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreDataIntegrityTests.swift
Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreFoodRangeTests.swift
Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreHydratedHrRangeTests.swift
Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreWave2bBridgeTests.swift
Packages/NoopCoreJNI/Tests/NoopCoreTests/NoopbakSnapshotRoundTripTests.swift
Packages/NoopCoreJNI/Tests/NoopCoreTests/SyntheticArchiveGeneratorTests.swift
Packages/StrandAnalytics/Sources/StrandAnalytics/AndroidLocalizationShim.swift
Packages/StrandAnalytics/Sources/StrandAnalytics/DriverUsualRange.swift
Packages/StrandAnalytics/Sources/StrandAnalytics/EnergyUsualDay.swift
Packages/StrandAnalytics/Sources/StrandAnalytics/MeasureTileReading.swift
Packages/StrandAnalytics/Sources/StrandAnalytics/MetricCatalog.swift
Packages/StrandAnalytics/Sources/StrandAnalytics/MetricDetailInsights.swift
Packages/StrandAnalytics/Sources/StrandAnalytics/Units.swift
Packages/StrandCore/Sources/StrandCore/AnalysisRuns.swift
Packages/StrandCore/Sources/StrandCore/AppleHealthImport.swift
Packages/StrandCore/Sources/StrandCore/BodyPreparation.swift
Packages/StrandCore/Sources/StrandCore/CombineShim.swift
Packages/StrandCore/Sources/StrandCore/CoreAgeLess.swift
Packages/StrandCore/Sources/StrandCore/CoreAnalysis.swift
Packages/StrandCore/Sources/StrandCore/CoreAnalysisBackground.swift
Packages/StrandCore/Sources/StrandCore/CoreBackup.swift
Packages/StrandCore/Sources/StrandCore/CoreBody.swift
Packages/StrandCore/Sources/StrandCore/CoreClaspCapture.swift
Packages/StrandCore/Sources/StrandCore/CoreCycle.swift
Packages/StrandCore/Sources/StrandCore/CoreDemo.swift
Packages/StrandCore/Sources/StrandCore/CoreDietPlan.swift
Packages/StrandCore/Sources/StrandCore/CoreEcg.swift
Packages/StrandCore/Sources/StrandCore/CoreEnergyDetail.swift
Packages/StrandCore/Sources/StrandCore/CoreEnergyPlan.swift
Packages/StrandCore/Sources/StrandCore/CoreMetricDetail.swift
Packages/StrandCore/Sources/StrandCore/CoreRead+SleepProvenance.swift
Packages/StrandCore/Sources/StrandCore/CoreRead.swift
Packages/StrandCore/Sources/StrandCore/CoreRhythmAge.swift
Packages/StrandCore/Sources/StrandCore/CoreSleepActions.swift
Packages/StrandCore/Sources/StrandCore/CoreSleepDebt.swift
Packages/StrandCore/Sources/StrandCore/CoreStress.swift
Packages/StrandCore/Sources/StrandCore/CoreWrite.swift
Packages/StrandCore/Sources/StrandCore/CycleReading.swift
Packages/StrandCore/Sources/StrandCore/DaytimeStressMode.swift
Packages/StrandCore/Sources/StrandCore/DietTrainingPlan.swift
Packages/StrandCore/Sources/StrandCore/GoalBackupBundle.swift
Packages/StrandCore/Sources/StrandCore/GoalPreferenceStorage.swift
Packages/StrandCore/Sources/StrandCore/HealthspanSnapshot.swift
Packages/StrandCore/Sources/StrandCore/JournalCatalog.swift
Packages/StrandCore/Sources/StrandCore/LiveEffortScore.swift
Packages/StrandCore/Sources/StrandCore/LocalizedCatalogValue.swift
Packages/StrandCore/Sources/StrandCore/ResolvedStrengthHistory.swift
Packages/StrandCore/Sources/StrandCore/RhythmAgeSnapshot.swift
Packages/StrandCore/Sources/StrandCore/SkinTempBackfillWalker.swift
Packages/StrandCore/Sources/StrandCore/TrainingLoadLanes.swift
Packages/StrandCore/Sources/StrandCore/WearableImporter.swift
Packages/StrandCore/Sources/StrandCore/WhoopImporter.swift
Packages/StrandCore/Sources/StrandCore/WorkoutZones.swift
Packages/StrandCore/Tests/StrandCoreTests/Fixtures/rating-reminders.json
Packages/WhoopProtocol/Sources/WhoopProtocol/BleConnectionHeuristics.swift
Packages/WhoopProtocol/Sources/WhoopProtocol/ContinuousHrvSchedule.swift
Packages/WhoopProtocol/Sources/WhoopProtocol/HelloLockState.swift
Packages/WhoopProtocol/Sources/WhoopProtocol/OffloadHeuristics.swift
Packages/WhoopProtocol/Sources/WhoopProtocol/Whoop5Firmware5044.swift
Packages/WhoopProtocol/Tests/WhoopProtocolTests/BleHeuristicsTests.swift
Packages/WhoopProtocol/Tests/WhoopProtocolTests/PublicTransportSurfaceTests.swift
Packages/WhoopStore/Sources/WhoopStore/NativeWorkoutSummaryReads.swift
android/app/src/main/java/com/noop/BleProcessLifecycleHost.kt
android/app/src/main/java/com/noop/ProcessWriterAdmission.kt
android/app/src/main/java/com/noop/StartupIdentityAndBarrier.kt
android/app/src/main/java/com/noop/ble/BleBondAndProbeCoordinator.kt
android/app/src/main/java/com/noop/ble/BleGattSession.kt
android/app/src/main/java/com/noop/ble/BleKeepAliveAndReconnect.kt
android/app/src/main/java/com/noop/ble/BleScanCoordinator.kt
android/app/src/main/java/com/noop/core/CoreBiohack.kt
android/app/src/main/java/com/noop/core/CoreGooseSpacetime.kt
android/app/src/main/java/com/noop/data/BackupSync.kt
android/app/src/main/java/com/noop/data/CoreFoodRange.kt
android/app/src/main/java/com/noop/data/GoldenFixtureLoader.kt
android/app/src/main/java/com/noop/data/GoldenSnapshotContract.kt
android/app/src/main/java/com/noop/data/GooseScreenSnapshotCache.kt
android/app/src/main/java/com/noop/data/GooseStoreGateway.kt
android/app/src/main/java/com/noop/data/HrNightBuckets.kt
android/app/src/main/java/com/noop/data/JournalStore.kt
android/app/src/main/java/com/noop/data/LogExportFormats.kt
android/app/src/main/java/com/noop/data/StreamModels.kt
android/app/src/main/java/com/noop/data/ToolsAndMoreStore.kt
android/app/src/main/java/com/noop/data/TrendsAndPhysiologyStore.kt
android/app/src/main/java/com/noop/data/WhoopSampleQueryStore.kt
android/app/src/main/java/com/noop/data/WhoopSleepAndWorkoutStore.kt
android/app/src/main/java/com/noop/data/WhoopStreamWriter.kt
android/app/src/main/java/com/noop/domain/AppLanguage.kt
android/app/src/main/java/com/noop/domain/AppLaunchIntent.kt
android/app/src/main/java/com/noop/domain/AutoWorkoutPrefs.kt
android/app/src/main/java/com/noop/domain/BackgroundFillMode.kt
android/app/src/main/java/com/noop/domain/ChartDoseMarks.kt
android/app/src/main/java/com/noop/domain/GooseChartModels.kt
android/app/src/main/java/com/noop/domain/GooseChartScrubMath.kt
android/app/src/main/java/com/noop/domain/GooseClock.kt
android/app/src/main/java/com/noop/domain/GooseDomainModels.kt
android/app/src/main/java/com/noop/domain/GooseLogic.kt
android/app/src/main/java/com/noop/domain/JournalCatalog.kt
android/app/src/main/java/com/noop/domain/JournalLog.kt
android/app/src/main/java/com/noop/domain/LiveConsoleReadout.kt
android/app/src/main/java/com/noop/domain/PairedDeviceHelpers.kt
android/app/src/main/java/com/noop/domain/StressDaytimeMode.kt
android/app/src/main/java/com/noop/domain/StressNudgeCenter.kt
android/app/src/main/java/com/noop/domain/UnitFormatter.kt
android/app/src/main/java/com/noop/domain/WorkoutEditing.kt
android/app/src/main/java/com/noop/ingest/HealthConnectWeightSync.kt
android/app/src/main/java/com/noop/prefs/BiofeedbackPrefs.kt
android/app/src/main/java/com/noop/prefs/InactivityPrefs.kt
android/app/src/main/java/com/noop/prefs/NotifPrefs.kt
android/app/src/main/java/com/noop/protocol/Whoop5Firmware5044.kt
android/app/src/main/java/com/noop/ui/DeviceUiHelpers.kt
android/app/src/main/java/com/noop/ui/GooseShellHosts.kt
android/app/src/main/java/com/noop/ui/OnDeviceVoiceInput.kt
android/app/src/main/java/com/noop/ui/UiString.kt
android/app/src/main/java/com/noop/ui/biohack/DoseCaptureDeck.kt
android/app/src/main/java/com/noop/ui/biohack/DoseCaptureModels.kt
android/app/src/main/java/com/noop/ui/biohack/DoseCompoundPanes.kt
android/app/src/main/java/com/noop/ui/biohack/DoseSchedulePane.kt
android/app/src/main/java/com/noop/ui/biohack/DoseSupplyPane.kt
android/app/src/main/java/com/noop/ui/capture/GooseCaptureDeck.kt
android/app/src/main/java/com/noop/ui/designsystem/GooseCore14Controls.kt
android/app/src/main/java/com/noop/ui/designsystem/GooseCore14Models.kt
android/app/src/main/java/com/noop/ui/designsystem/GooseCore14Motion.kt
android/app/src/main/java/com/noop/ui/designsystem/GooseCore14Plot.kt
android/app/src/main/java/com/noop/ui/designsystem/GooseCore14ScaleAndMeter.kt
android/app/src/main/java/com/noop/ui/designsystem/GooseCore14ShellAndSheet.kt
android/app/src/main/java/com/noop/ui/designsystem/GooseCore14SurfaceAndType.kt
android/app/src/main/java/com/noop/ui/designsystem/GooseCoreTelemetryEngines.kt
android/app/src/main/java/com/noop/ui/designsystem/GooseDates.kt
android/app/src/main/java/com/noop/ui/designsystem/GooseTokenDefinitions.kt
android/app/src/main/java/com/noop/ui/presenter/CapturePresenter.kt
android/app/src/main/java/com/noop/ui/presenter/GooseDockNavigation.kt
android/app/src/main/java/com/noop/ui/presenter/GooseIntakeGateway.kt
android/app/src/main/java/com/noop/ui/presenter/GooseRouter.kt
android/app/src/main/java/com/noop/ui/presenter/JournalPresenter.kt
android/app/src/main/java/com/noop/ui/presenter/PhysiologyPresenter.kt
android/app/src/main/java/com/noop/ui/presenter/SnapshotBinding.kt
android/app/src/main/java/com/noop/ui/presenter/TimelineAndRrPresenter.kt
android/app/src/main/java/com/noop/ui/presenter/TodayPresenter.kt
android/app/src/main/java/com/noop/ui/presenter/ToolsAndMorePresenter.kt
android/app/src/main/java/com/noop/ui/presenter/TrendsPresenter.kt
android/app/src/main/java/com/noop/ui/trends/AlignedNightsHelpers.kt
android/app/src/main/java/com/noop/ui/trends/TrendsExplorerLoad.kt
android/app/src/main/java/com/noop/ui/trends/TrendsRegimeShifts.kt
android/app/src/test/java/com/noop/biohack/BiohackStoreWindowAndDowngradeTest.kt
android/app/src/test/java/com/noop/core/CoreBiohackTest.kt
android/app/src/test/java/com/noop/core/CoreGooseSpacetimeTest.kt
android/app/src/test/java/com/noop/core/M3JournalStoreAndCoreBiohackTest.kt
android/app/src/test/java/com/noop/data/CoreFoodRangeTest.kt
android/app/src/test/java/com/noop/data/DataIntegrityLaneBTest.kt
android/app/src/test/java/com/noop/data/GoldenSnapshotParityTest.kt
android/app/src/test/java/com/noop/domain/GooseClockTest.kt
android/app/src/test/java/com/noop/ui/M2DiffAndroidFixTest.kt
android/app/src/test/java/com/noop/ui/NoopbakRestoreContractTest.kt
android/app/src/test/java/com/noop/ui/biohack/BloodworkRangeFractionsTest.kt
android/app/src/test/java/com/noop/ui/designsystem/GooseCore14PlotInteractionAndSpecTest.kt
android/app/src/test/java/com/noop/ui/designsystem/GooseCore14PrimitivesTest.kt
android/app/src/test/java/com/noop/ui/designsystem/GooseCore14TokenTest.kt
android/app/src/test/java/com/noop/ui/designsystem/GooseDotMatrixNumeralTest.kt
android/app/src/test/java/com/noop/ui/goose/RetainedTabHostTest.kt
android/app/src/test/java/com/noop/ui/presenter/GooseRouterBackAndScrollTest.kt
android/app/src/test/java/com/noop/ui/presenter/M4PhysiologyAndRolloverTest.kt
android/app/src/test/java/com/noop/ui/trends/TrendsExplorerLoaderTest.kt
android/app/src/test/java/com/noop/widget/GooseWidgetCore14Test.kt
android/ble-link/src/main/java/com/noop/ble/BondWatchdogStateMachine.kt
android/ble-link/src/main/java/com/noop/ble/UnbondedProbeStateMachine.kt
android/ble-link/src/test/java/com/noop/ble/BondWatchdogStateMachineTest.kt
android/ble-link/src/test/java/com/noop/ble/UnbondedProbeStateMachineTest.kt
android/ble-native/src/test/java/com/noop/core/SwiftCoreActorTest.kt
spec/golden-snapshots/00_zero_compounds.json
spec/golden-snapshots/01_twelve_simultaneous_multi_route.json
spec/golden-snapshots/02_sparse_90d_gaps_missing_spo2.json
spec/golden-snapshots/03_dst_transition_week.json
spec/golden-snapshots/04_uncalibrated_night2_baseline.json
spec/golden-snapshots/05_late_night_0215_log.json
Packages/GooseAppState/Sources/GooseAppState/Snapshots/ExplicitNullEncoding.swift
Packages/GooseAppState/Sources/GooseAppState/Snapshots/GooseBaselineSnapshots.swift
Packages/GooseAppState/Sources/GooseAppState/Snapshots/GooseDosePreviewEngine.swift
Packages/GooseAppState/Tests/GooseAppStateTests/GoldenSnapshotNullContractTests.swift
Packages/NoopCoreJNI/Sources/NoopCore/CoreClock.swift
Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreClockInjectionTest.swift
android/app/src/main/java/com/noop/biohack/DemoClearanceSeries.kt
android/app/src/main/java/com/noop/biohack/LogicalDay.kt
android/app/src/main/java/com/noop/biohack/TwinCaffeineReadout.kt
android/app/src/main/java/com/noop/data/GoldenFixtureBoot.kt
android/app/src/test/java/com/noop/domain/GooseClockInjectionTest.kt
android/app/src/test/java/com/noop/ui/GoldenFixtureBootTest.kt
android/biohack-core/src/main/kotlin/com/noop/biohack/pk/GooseSeriesStats.kt
spec/golden-snapshots/enum-contract.json
Packages/NoopCoreJNI/Tests/NoopCoreTests/TodayCoreAndroidAnswerTests.swift
android/app/src/main/java/com/noop/biohack/BiologicalDayWindow.kt
android/app/src/test/java/com/noop/ui/today/TodayGoldenWindowTest.kt
android/app/src/test/resources/goose_core/today_core_F_input.json
android/app/src/test/resources/goose_core/today_core_F_output.json
android/app/src/test/resources/goose_core/today_core_G_input.json
android/app/src/test/resources/goose_core/today_core_G_output.json
android/biohack-core/src/main/kotlin/com/noop/biohack/pk/PeltChangePoints.kt
Packages/GooseAppState/Sources/GooseAppState/Spacetime/MicroTraceStats.swift
Packages/GooseAppState/Tests/GooseAppStateTests/MicroTraceStatsTests.swift
android/app/src/main/java/com/noop/analytics/SportBounceBack.kt
android/app/src/main/java/com/noop/analytics/SportBounceBackModels.kt
android/app/src/main/java/com/noop/analytics/SportBounceBackText.kt
android/app/src/main/java/com/noop/analytics/spacetime/SpacetimeMicroEngine.kt
android/app/src/test/java/com/noop/analytics/UiMathEngineMovesTest.kt
android/app/src/test/java/com/noop/ui/GoldenFixtureProcessTest.kt
android/app/src/test/java/com/noop/JvmUnitTestNoopApplication.kt
android/app/src/test/resources/robolectric.properties
GooseiOS/App/GooseCompoundTints.swift
GooseiOS/Design/Core14/GooseCartesianPlot.swift
GooseiOS/Design/Core14/GooseCartesianPlotLayout.swift
GooseiOS/Design/Core14/GooseCartesianPlotNeedle.swift
GooseiOS/Design/Core14/GooseCartesianPlotRenderers.swift
GooseiOS/Design/Core14/GooseCartesianPlotRuler.swift
GooseiOS/Design/Core14/GoosePlotCore.swift
GooseiOS/Design/Core14/GoosePlotScrubGesture.swift
GooseiOS/Design/Core14/GoosePolarDial.swift
GooseiOS/Screens/Common/AdherenceGrid.swift
GooseiOS/Screens/Common/DueStackRow.swift
GooseiOS/Screens/Common/ProgramCard.swift
GooseiOS/Screens/Today/TodayDueNow.swift
GooseiOS/Screens/Today/TodayHeader.swift
GooseiOS/Screens/Trends/AlignedNightsCompound.swift
GooseiOS/Screens/Trends/AlignedNightsMath.swift
GooseiOS/Screens/Trends/BloodworkExposureCard.swift
GooseiOS/Screens/Trends/ExposurePhysiologyCard.swift
GooseiOS/Screens/Trends/ExposurePhysiologyModel.swift
GooseiOS/Screens/Trends/MatchedNightsCard.swift
GooseiOS/Screens/Trends/ProgramRollupsCard.swift
GooseiOS/Screens/Trends/TrendsSupport.swift
GooseiOSTests/GeometryEngineTests.swift
Packages/GooseAppState/Sources/GooseAppState/Snapshots/BehaviourDoseDerivation.swift
Packages/GooseAppState/Tests/GooseAppStateTests/StageCSeamTests.swift
android/app/src/main/java/com/noop/biohack/BiohackPrograms.kt
android/app/src/main/java/com/noop/biohack/BiohackWireKeys.kt
android/app/src/main/java/com/noop/data/JournalCoreReads.kt
android/app/src/main/java/com/noop/ui/capture/CaptureRecipeQuickLog.kt
android/app/src/main/java/com/noop/ui/designsystem/AdherenceGrid.kt
android/app/src/main/java/com/noop/ui/designsystem/DueStackRow.kt
android/app/src/main/java/com/noop/ui/designsystem/GooseCartesianPlot.kt
android/app/src/main/java/com/noop/ui/designsystem/GooseCartesianPlotLayout.kt
android/app/src/main/java/com/noop/ui/designsystem/GooseCartesianPlotNeedle.kt
android/app/src/main/java/com/noop/ui/designsystem/GooseCartesianPlotRenderers.kt
android/app/src/main/java/com/noop/ui/designsystem/GooseCartesianPlotRuler.kt
android/app/src/main/java/com/noop/ui/designsystem/GoosePolarDial.kt
android/app/src/main/java/com/noop/ui/designsystem/ProgramCard.kt
android/app/src/main/java/com/noop/ui/recovery/RecoveryLastNightInstrument.kt
android/app/src/main/java/com/noop/ui/trends/ExposurePhysiologyModel.kt
android/app/src/test/java/com/noop/ui/ViewModelStoreRule.kt
android/app/src/test/java/com/noop/ui/designsystem/GeometryEngineTest.kt
android/app/src/debug/java/com/noop/ui/GoldenFixtureActivity.kt
android/app/src/debug/java/com/noop/ui/GoldenFixtureAppHost.kt
android/app/src/debug/java/com/noop/ui/GoldenFixtureScreen.kt
android/app/src/debug/java/com/noop/ui/biohack/GoldenFixtureJournal.kt
android/app/src/debug/java/com/noop/ui/today/TodayFixtureScreen.kt
android/app/src/debug/java/com/noop/ui/trends/TrendsFixtureScreen.kt
android/app/src/main/java/com/noop/biohack/BiohackJsonCodec.kt
android/app/src/main/java/com/noop/biohack/BiohackStoreProvider.kt
android/app/src/main/java/com/noop/biohack/BiohackStoreValidation.kt
android/app/src/main/java/com/noop/biohack/BiohackTrialStoreOps.kt
android/app/src/main/java/com/noop/biohack/GooseTwinStateJsonCodec.kt
android/app/src/main/java/com/noop/biohack/InMemoryBiohackStore.kt
android/app/src/main/java/com/noop/biohack/PkScheduleSlots.kt
android/app/src/main/java/com/noop/ui/biohack/JournalPages.kt
android/app/src/main/java/com/noop/ui/capture/CaptureOption.kt
android/app/src/main/java/com/noop/ui/capture/CaptureReversal.kt
android/app/src/main/java/com/noop/ui/capture/CaptureSaveFailure.kt
android/app/src/main/java/com/noop/ui/capture/CaptureTimeAndFoodModels.kt
android/app/src/main/java/com/noop/ui/capture/DosePreviewModels.kt
android/app/src/main/java/com/noop/ui/capture/DoseStackAndPreviewModels.kt
android/app/src/main/java/com/noop/ui/concierge/ConciergeRouterIo.kt
android/app/src/main/java/com/noop/ui/daytimeline/DayClockChart.kt
android/app/src/main/java/com/noop/ui/daytimeline/DayClockMath.kt
android/app/src/main/java/com/noop/ui/daytimeline/DayClockScreen.kt
android/app/src/main/java/com/noop/ui/daytimeline/DayClockSeriesBuilder.kt
android/app/src/main/java/com/noop/ui/daytimeline/DayProfileModels.kt
android/app/src/main/java/com/noop/ui/daytimeline/DayTimelineLoader.kt
android/app/src/main/java/com/noop/ui/daytimeline/GooseDayOnBoardMath.kt
android/app/src/main/java/com/noop/ui/daytimeline/GooseUnifiedDayProfileMath.kt
android/app/src/main/java/com/noop/ui/designsystem/GooseLiveWaveform.kt
android/app/src/main/java/com/noop/ui/device/GooseMoreScreen.kt
android/app/src/main/java/com/noop/ui/device/WhatsNewSheet.kt
android/app/src/main/java/com/noop/ui/glossary/MethodDisclosure.kt
android/app/src/main/java/com/noop/ui/instruments/RrOscilloscopeScreen.kt
android/app/src/main/java/com/noop/ui/instruments/Timeline36hScreen.kt
android/app/src/main/java/com/noop/ui/journal/JournalModels.kt
android/app/src/main/java/com/noop/ui/journal/JournalSources.kt
android/app/src/main/java/com/noop/ui/recovery/LiveHrScreen.kt
android/app/src/main/java/com/noop/ui/today/TodayDialModels.kt
android/app/src/main/java/com/noop/ui/today/TodayDialSources.kt
android/app/src/main/java/com/noop/ui/today/TodayDoseWriteController.kt
android/app/src/main/java/com/noop/ui/trends/TrendsBloodwork.kt
android/app/src/main/java/com/noop/ui/trends/TrendsCompounds.kt
android/app/src/main/java/com/noop/ui/trends/TrendsExposure.kt
android/app/src/main/java/com/noop/ui/trends/TrendsHistory.kt
android/app/src/main/java/com/noop/ui/trends/TrendsInstruments.kt
android/app/src/main/java/com/noop/ui/trends/TrendsReadings.kt
android/app/src/test/java/com/noop/analytics/StrainRecipeTest.kt
android/app/src/test/java/com/noop/biohack/BiohackOverlayAndScheduleTest.kt
android/app/src/test/java/com/noop/data/FileExportPublicationDestination.kt
android/app/src/test/java/com/noop/ui/CoreSeamTest.kt
android/app/src/test/java/com/noop/ui/CraftRegressionTest.kt
android/app/src/test/java/com/noop/ui/DayFiguresRegressionTest.kt
android/app/src/test/java/com/noop/ui/SampleModeRegressionTest.kt
android/app/src/test/java/com/noop/ui/SpineDebtRegressionTest.kt
android/app/src/test/java/com/noop/ui/SpineNavigationTest.kt
android/app/src/test/java/com/noop/ui/biohack/DoseCaptureDrawerTest.kt
android/app/src/test/java/com/noop/ui/biohack/DoseCaptureTimeGateTest.kt
android/app/src/test/java/com/noop/ui/biohack/JournalContractTest.kt
android/app/src/test/java/com/noop/ui/designsystem/CraftContractTest.kt
android/app/src/test/java/com/noop/ui/designsystem/RrScreenTestTags.kt
android/app/src/test/java/com/noop/ui/device/DataSourcesTest.kt
android/app/src/test/java/com/noop/ui/device/DeviceProvenanceAndCapabilityTest.kt
android/app/src/test/java/com/noop/ui/device/GooseMoreContractTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseActivityTrendsEcgTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseOverlayFoodAndBloodworkTest.kt
android/app/src/test/java/com/noop/ui/goose/MovedGooseSources.kt
android/app/src/test/java/com/noop/ui/goose/NumbersAgreeTest.kt
android/app/src/test/java/com/noop/ui/presenter/PresenterRegressionTest.kt
android/app/src/test/java/com/noop/ui/presenter/RrOscilloscopePreviewHost.kt
android/app/src/test/java/com/noop/ui/recovery/RecoveryAxisAndRestModeTest.kt
android/app/src/test/java/com/noop/ui/sleep/SleepPlannerTest.kt
android/app/src/test/java/com/noop/ui/strain/UnifiedStrainPropertyTest.kt
android/app/src/test/java/com/noop/ui/strain/WorkoutDetailGoldenTest.kt
android/app/src/test/java/com/noop/ui/today/TodayContractTest.kt
android/app/src/test/java/com/noop/ui/today/TodayNumeralAndVitalsTest.kt
android/app/src/test/java/com/noop/ui/trends/TrendsAxisLegendAndWeekdayTest.kt
android/app/src/test/java/com/noop/ui/trends/TrendsContractTest.kt
android/app/src/test/java/com/noop/ui/trends/TrendsRegimeShiftsTest.kt
android/app/src/test/java/com/noop/core/CoreShadowHostResourcesTest.kt
Packages/NoopCoreJNI/Tests/NoopCoreTests/Fixtures/cursor-text.json
Packages/NoopCoreJNI/Tests/NoopCoreTests/Fixtures/reads-while-store-latched.txt
android/app/src/debug/java/com/noop/core/RestoreFaultReceiver.kt
android/app/src/test/java/com/noop/biohack/BiohackFileGateTest.kt
android/app/src/test/java/com/noop/core/CoreStoreFileTest.kt
android/app/src/test/java/com/noop/core/CoreStoreLatchTest.kt
android/app/src/androidTest/java/com/noop/biohack/JournalGateTwoThreadStressTest.kt
android/app/src/main/java/com/noop/ui/designsystem/GooseBatterySaverCadence.kt
android/app/src/main/java/com/noop/ui/designsystem/GoosePlotMarkLane.kt
android/app/src/main/java/com/noop/ui/designsystem/GoosePlotScrubFeel.kt
android/app/src/main/java/com/noop/ui/designsystem/GoosePolarRadialGeometry.kt
android/app/src/main/java/com/noop/ui/designsystem/GoosePowerState.kt
android/app/src/main/java/com/noop/ui/designsystem/GooseStoredUnits.kt
android/app/src/main/java/com/noop/ui/designsystem/LegibleInk.kt
android/app/src/main/java/com/noop/ui/today/TodayUnsettledRefresh.kt
android/app/src/main/java/com/noop/ui/twin/GooseTwinPageExtras.kt
android/app/src/test/java/com/noop/ui/daytimeline/DayClockPlotSpecTest.kt
android/app/src/test/java/com/noop/ui/designsystem/CartesianPlotMarksTest.kt
android/app/src/test/java/com/noop/ui/designsystem/GooseBatterySaverCadenceTest.kt
android/app/src/test/java/com/noop/ui/designsystem/GooseLiveWaveformTest.kt
android/app/src/test/java/com/noop/ui/designsystem/GoosePlotDispatchTest.kt
android/app/src/test/java/com/noop/ui/designsystem/GoosePlotLaneInkAndProjectionTest.kt
android/app/src/test/java/com/noop/ui/designsystem/GoosePlotScrubFeelGestureTest.kt
android/app/src/test/java/com/noop/ui/designsystem/GoosePlotScrubFeelTest.kt
android/app/src/test/java/com/noop/ui/designsystem/GoosePolarDialGeometryTest.kt
android/app/src/test/java/com/noop/ui/designsystem/GoosePondBatterySaverTest.kt
android/app/src/test/java/com/noop/ui/designsystem/GooseStoredStateTest.kt
android/app/src/test/java/com/noop/ui/designsystem/LegibleInkTest.kt
android/app/src/test/java/com/noop/ui/designsystem/StrainWeekPlotSpecTest.kt
android/app/src/test/java/com/noop/ui/designsystem/WashedCardGroundsTest.kt
android/app/src/test/java/com/noop/ui/nutrition/NutritionPlotLineTest.kt
android/app/src/test/java/com/noop/ui/presenter/TodayScrubMappingTest.kt
android/app/src/test/java/com/noop/ui/today/SampleStrainScaleTest.kt
android/app/src/test/java/com/noop/ui/today/TodayDialHeroTest.kt
android/app/src/test/java/com/noop/ui/today/TodaySleepNeedTest.kt
android/app/src/test/java/com/noop/ui/today/TodayUnsettledRefreshTest.kt
android/app/src/test/java/com/noop/ui/twin/GooseTwinPageWhisperTest.kt
android/app/src/test/java/com/noop/ui/trends/ExposurePhysiologyLanesTest.kt
android/app/src/test/java/com/noop/ui/trends/ExposurePhysiologyLiveStrainTest.kt
android/app/src/test/java/com/noop/ui/trends/ExposurePhysiologyPlotLabelsTest.kt
android/app/src/test/java/com/noop/ui/trends/TrendsCompoundLegendTest.kt
android/app/src/test/java/com/noop/ui/trends/TrendsInstrumentRowsTest.kt
android/app/src/test/java/com/noop/ui/trends/TrendsWordsTest.kt
Packages/GooseAppState/Tests/GooseAppStateTests/PkBodyContextSnapshotTests.swift
Packages/GooseBiohack/Sources/GooseBiohack/PK/PkPresentationWrappers.swift
Packages/GooseBiohack/Sources/GooseBiohack/PK/Spo2DeviationRule.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/PkBodyContextResolverTests.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/PkPresentationWrappersTests.swift
Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreBiohackBodyArgsTests.swift
Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreBiohackMealWindowTests.swift
Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreBiohackPkOpsTests.swift
Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreBiohackWireFixtureTests.swift
Packages/NoopCoreJNI/Tests/NoopCoreTests/Fixtures/pk-caffeineAtBedtime-args.json
Packages/NoopCoreJNI/Tests/NoopCoreTests/Fixtures/pk-caffeineAtBedtime-response.json
Packages/NoopCoreJNI/Tests/NoopCoreTests/Fixtures/pk-caffeineOnBoard-args.json
Packages/NoopCoreJNI/Tests/NoopCoreTests/Fixtures/pk-caffeineOnBoard-response.json
Packages/NoopCoreJNI/Tests/NoopCoreTests/Fixtures/pk-dosePreview-args.json
Packages/NoopCoreJNI/Tests/NoopCoreTests/Fixtures/pk-dosePreview-response.json
Packages/NoopCoreJNI/Tests/NoopCoreTests/Fixtures/pk-mealTiming-args.json
Packages/NoopCoreJNI/Tests/NoopCoreTests/Fixtures/pk-mealTiming-response.json
Packages/NoopCoreJNI/Tests/NoopCoreTests/Fixtures/pk-reconstituteVial-args.json
Packages/NoopCoreJNI/Tests/NoopCoreTests/Fixtures/pk-reconstituteVial-response.json
Packages/NoopCoreJNI/Tests/NoopCoreTests/Fixtures/pk-regimeShifts-args.json
Packages/NoopCoreJNI/Tests/NoopCoreTests/Fixtures/pk-regimeShifts-response.json
Packages/NoopCoreJNI/Tests/NoopCoreTests/Fixtures/pk-spo2Deviation-args.json
Packages/NoopCoreJNI/Tests/NoopCoreTests/Fixtures/pk-spo2Deviation-response.json
Packages/NoopCoreJNI/Tests/NoopCoreTests/Fixtures/pk-steadyState-args.json
Packages/NoopCoreJNI/Tests/NoopCoreTests/Fixtures/pk-steadyState-response.json
Packages/NoopCoreJNI/Tests/NoopCoreTests/Fixtures/pk-trialProtocolAdvice-args.json
Packages/NoopCoreJNI/Tests/NoopCoreTests/Fixtures/pk-trialProtocolAdvice-response.json
android/app/src/main/java/com/noop/core/CoreBodyContext.kt
android/app/src/main/java/com/noop/ui/designsystem/GooseCompactSwitch.kt
android/app/src/main/java/com/noop/ui/designsystem/GooseDateStepper.kt
android/app/src/test/java/com/noop/biohack/PkDayStrainScaleTest.kt
android/app/src/test/java/com/noop/core/CoreBiohackPkWireTest.kt
android/app/src/test/java/com/noop/core/CoreBodyContextProfileTest.kt
android/app/src/test/java/com/noop/core/CoreBodyContextTest.kt
android/app/src/test/java/com/noop/data/JournalDayStrainScaleTest.kt
android/app/src/test/java/com/noop/data/PondStrainSeriesTest.kt
android/app/src/test/java/com/noop/domain/StrainScaleBoundaryTest.kt
android/app/src/test/java/com/noop/ui/biohack/DosesSampleHeadlineTest.kt
android/app/src/test/java/com/noop/ui/biohack/JournalRowsLayoutTest.kt
android/app/src/test/java/com/noop/ui/designsystem/GooseDateStepperTest.kt
android/app/src/test/java/com/noop/ui/designsystem/StrainWeekWorkoutStrainTest.kt
android/app/src/test/java/com/noop/ui/goose/FoodDateBarTest.kt
android/app/src/test/java/com/noop/ui/nutrition/FoodEditorTimeTextTest.kt
android/app/src/test/java/com/noop/ui/today/SampleEffortSeriesScaleTest.kt
android/app/src/test/java/com/noop/ui/today/SampleWorkoutStrainScaleTest.kt
android/app/src/test/java/com/noop/ui/twin/TwinLedgerStrainScaleTest.kt
android/app/src/main/java/com/noop/ui/biohack/DosesLoadChart.kt
android/app/src/test/java/com/noop/StartupWarmRetryTest.kt
android/app/src/test/java/com/noop/ble/ScoringPassAdmissionOrderTest.kt
android/app/src/test/java/com/noop/core/BoundedWriterAcquisitionTest.kt
android/app/src/test/java/com/noop/data/BackupSyncBoundedAcquisitionTest.kt
android/app/src/test/java/com/noop/ui/biohack/DosesLoadPlotTest.kt
android/app/src/test/java/com/noop/ui/journal/DosesLoadModelTest.kt
Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreGooseTodayBodyArgsTests.swift
Packages/NoopCoreJNI/Tests/NoopCoreTests/Fixtures/pk-snapshot24h-response.json
Packages/NoopCoreJNI/Tests/NoopCoreTests/Fixtures/pk-substancesCore-args.json
Packages/NoopCoreJNI/Tests/NoopCoreTests/Fixtures/pk-todayCore-body-args.json
android/app/src/main/java/com/noop/biohack/SampleBody.kt
android/app/src/main/java/com/noop/ui/today/TodayCaffeineAtBed.kt
android/app/src/test/java/com/noop/ui/biohack/DosesOneEngineTest.kt
android/app/src/test/java/com/noop/ui/biohack/JournalCaffeinePreviewTest.kt
android/app/src/test/java/com/noop/ui/today/TodayCaffeineAtBedTest.kt
android/app/src/main/java/com/noop/core/CoreStoreAvailability.kt
android/app/src/test/java/com/noop/ble/SourceCoordinatorLateStoreTest.kt
android/app/src/test/java/com/noop/core/CoreDbObserveLateStoreTest.kt
android/app/src/test/java/com/noop/core/CoreStoreAvailabilityTest.kt
android/app/src/test/java/com/noop/ui/RecentDaysLateStoreTest.kt
android/app/src/test/java/com/noop/ui/device/GooseArrivalStoreTest.kt
GooseiOS/App/GooseClockGates.swift
GooseiOS/App/GooseCommitRebuildGate.swift
GooseiOS/App/GooseScoringTrigger.swift
GooseiOS/Screens/Instruments/AlignedNightsDetailScreen.swift
GooseiOS/Screens/Instruments/GooseBedtimeCutoffBar.swift
GooseiOS/Screens/Instruments/GooseRROscilloscopePlot.swift
GooseiOS/Screens/Instruments/GooseRRPlayback.swift
GooseiOS/Screens/Instruments/GooseRRPresentation.swift
GooseiOS/Screens/Instruments/GooseTimelineEventsBand.swift
GooseiOS/Screens/Instruments/GooseTimelineLaneBand.swift
GooseiOS/Screens/Instruments/GooseTimelineRuler.swift
GooseiOS/Screens/Instruments/GooseTimelineSleepHrBand.swift
GooseiOS/Screens/Instruments/NightBreakdownScreen.swift
GooseiOS/Screens/Instruments/RRIntervalsSheet.swift
GooseiOS/Screens/Instruments/RegimeShiftDetailScreen.swift
GooseiOS/Screens/Instruments/Timeline36hScreen.swift
GooseiOS/Screens/Journal/JournalModels.swift
GooseiOS/Screens/Trends/TrendsCompoundColors.swift
GooseiOS/Screens/Trends/TrendsExposureStrip.swift
GooseiOS/Screens/Trends/TrendsHistory.swift
GooseiOSTests/CartesianPlotMarksTests.swift
GooseiOSTests/CoreSeamContractTests.swift
GooseiOSTests/CraftContractTests.swift
GooseiOSTests/CraftRegressionTests.swift
GooseiOSTests/DataIntegrityRegressionTests.swift
GooseiOSTests/DotMatrixGlyphTableTests.swift
GooseiOSTests/FoodBehavioursAndTelemetryTests.swift
GooseiOSTests/GooseClockGateTests.swift
GooseiOSTests/GooseCommitRebuildGateTests.swift
GooseiOSTests/GooseCommitWiringTests.swift
GooseiOSTests/GooseDisplayPrimitivesTests.swift
GooseiOSTests/GooseNumberRoleTests.swift
GooseiOSTests/GooseScoringTriggerTests.swift
GooseiOSTests/JournalContractTests.swift
GooseiOSTests/JournalNowTests.swift
GooseiOSTests/LivePkBodyTests.swift
GooseiOSTests/LivePkMealsTests.swift
GooseiOSTests/ShellAndCaptureContractTests.swift
GooseiOSTests/StoreLifecycleContractTests.swift
GooseiOSTests/TodayContractTests.swift
GooseiOSTests/TodayDialWellTests.swift
GooseiOSTests/TrendsContractTests.swift
GooseiOSTests/TrendsExposurePhysiologyTests.swift
GooseiOSTests/ZeroParityAndAntiFabricationTests.swift
GooseiOS/Design/Field/GooseScrubPin.swift
spec/golden-snapshots/06_alcohol_with_body.json
android/app/src/main/java/com/noop/ui/designsystem/GooseLevelFormat.kt
GooseiOSTests/AndroidArchiveRestoreTests.swift
GooseiOSTests/DoseCaptureOffsetTests.swift
GooseiOSTests/ImportFailureLineTests.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/WalModeArchiveMemberTests.swift
android/app/src/test/java/com/noop/ui/TextLayoutCuts.kt
android/app/src/main/java/com/noop/ui/designsystem/GooseCartesianPlotReading.kt
android/app/src/main/java/com/noop/ui/designsystem/GooseCartesianPlotSpec.kt
android/app/src/test/java/com/noop/ui/biohack/OnBoardDeckPage.kt
android/app/src/main/java/com/noop/stability/WorkManagerAccess.kt
android/app/src/test/java/com/noop/stability/WorkManagerAccessTest.kt
android/app/src/main/java/com/noop/ui/designsystem/GooseFittedDotMatrixNumeral.kt
GooseiOS/Design/Core14/GooseCartesianPlotMarkers.swift
GooseiOS/Design/Core14/GooseCartesianPlotSpec.swift
GooseiOS/App/GooseFocusState.swift
Packages/NoopCoreJNI/Tests/NoopCoreTests/DoorBundleSizeTest.swift
android/app/src/test/java/com/noop/data/JournalCoreReadsDoorBundleTest.kt
android/app/src/test/java/com/noop/ui/presenter/TrendsPresenterParityTest.kt
GooseiOS/Screens/Common/GooseUndoList.swift
Packages/NoopCoreJNI/Sources/NoopCore/CoreStoreFile.swift
android/app/src/main/java/com/noop/ui/journal/GooseNamedWeek.kt
GooseiOS/App/GooseThreePatientBoot.swift
GooseiOS/Design/Core14/GooseAdherenceHeatmapView.swift
GooseiOS/Design/Core14/GooseAlignedNightsPlotView.swift
GooseiOS/Design/Core14/GooseBeatLoomHelpers.swift
GooseiOS/Design/Core14/GooseBeatLoomPlotView.swift
GooseiOS/Design/Core14/GooseBloodworkBulletView.swift
GooseiOS/Design/Core14/GooseCausalPlotView.swift
GooseiOS/Design/Core14/GooseCore21CanvasHelpers.swift
GooseiOS/Design/Core14/GooseHardwareTelemetryView.swift
GooseiOS/Design/Core14/GoosePhosphorRiverHelpers.swift
GooseiOS/Design/Core14/GoosePhosphorRiverView.swift
GooseiOS/Design/Core14/GooseSiteMatrixView.swift
GooseiOS/Screens/Doses/CaptureExpiredLotRefusalView.swift
GooseiOS/Screens/Doses/DoseDetailSections.swift
GooseiOS/Screens/Doses/QuickLogCommitBar.swift
GooseiOS/Screens/Doses/QuickLogDraftBody.swift
GooseiOS/Screens/Doses/QuickLogPanes.swift
GooseiOS/Screens/Doses/QuickLogTimeRows.swift
GooseiOS/Screens/Doses/SiteRotationSheet.swift
GooseiOS/Screens/Doses/VialBenchEditor.swift
GooseiOS/Screens/Instruments/RRIntervalsCore21.swift
GooseiOS/Screens/More/ProfileView.swift
GooseiOS/Screens/More/SystemMaintenanceViews.swift
GooseiOS/Screens/Sleep/SleepPlannerView.swift
GooseiOSTests/GooseGate4ACaptureTests.swift
GooseiOSTests/GooseSecondaryCaptureBatch1Tests.swift
GooseiOSTests/GooseSecondaryCaptureBatch2Tests.swift
GooseiOSTests/GooseSecondaryCaptureBatch3Tests.swift
GooseiOSTests/Loop2HonestyTests.swift
Packages/GooseAppState/Sources/GooseAppState/Snapshots/V4Snapshots.swift
Packages/GooseAppState/Tests/GooseAppStateTests/V4SnapshotContractTests.swift
Packages/GooseBiohack/Sources/GooseBiohack/Commit/PendingDoseCommit.swift
Packages/NoopCoreJNI/Sources/NoopCore/CoreBiohackCrudOps.swift
Packages/NoopCoreJNI/Sources/NoopCore/CoreBiohackV3Ops.swift
Packages/NoopCoreJNI/Sources/NoopCore/CoreContracts.swift
Packages/NoopCoreJNI/Sources/NoopCore/CoreGooseV3Ops.swift
Packages/NoopCoreJNI/Sources/NoopCoreCheck/PatientSeeder.swift
Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreV3CrudRoundTripTests.swift
Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreV3DoseLifecycleTests.swift
Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreV3OpsContractTests.swift
Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreV3PureOpsTests.swift
Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreV3ReadOpsTests.swift
Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreV3VaultAndMigrationTests.swift
android/app/src/androidTest/java/com/noop/biohack/CoreStoreContractIT.kt
android/app/src/androidTest/java/com/noop/biohack/NoopbakRoundTripIT.kt
android/app/src/androidTest/java/com/noop/biohack/PatientSeeder.kt
android/app/src/androidTest/java/com/noop/biohack/V022UpgradeIT.kt
android/app/src/main/java/com/noop/biohack/BiohackStoreHandle.kt
android/app/src/main/java/com/noop/biohack/CoreBiohackStore.kt
android/app/src/main/java/com/noop/ui/biohack/SiteRotationSheet.kt
android/app/src/main/java/com/noop/ui/capture/CaptureExpiredLotRefusal.kt
android/app/src/main/java/com/noop/ui/designsystem/GooseCore21Primitives.kt
android/app/src/main/java/com/noop/ui/designsystem/GooseCore21StageWidgets.kt
android/app/src/main/java/com/noop/ui/designsystem/GooseGate10Widgets.kt
android/app/src/main/java/com/noop/ui/designsystem/GooseSleepPlannerControls.kt
android/app/src/main/java/com/noop/ui/designsystem/instruments/Core21CanvasWell.kt
android/app/src/main/java/com/noop/ui/designsystem/instruments/GooseAdherenceHeatmap.kt
android/app/src/main/java/com/noop/ui/designsystem/instruments/GooseAlignedNightsPlot.kt
android/app/src/main/java/com/noop/ui/designsystem/instruments/GooseBeatLoomHelpers.kt
android/app/src/main/java/com/noop/ui/designsystem/instruments/GooseBeatLoomPlot.kt
android/app/src/main/java/com/noop/ui/designsystem/instruments/GooseBloodworkBullet.kt
android/app/src/main/java/com/noop/ui/designsystem/instruments/GooseCausalPlot.kt
android/app/src/main/java/com/noop/ui/designsystem/instruments/GooseHardwareTelemetry.kt
android/app/src/main/java/com/noop/ui/designsystem/instruments/GoosePhosphorRiver.kt
android/app/src/main/java/com/noop/ui/designsystem/instruments/GoosePhosphorRiverHelpers.kt
android/app/src/main/java/com/noop/ui/designsystem/instruments/GooseProgramHorizon.kt
android/app/src/main/java/com/noop/ui/designsystem/instruments/GooseSiteMatrix.kt
android/app/src/main/java/com/noop/ui/designsystem/instruments/GooseTrendsHelpers.kt
android/app/src/main/java/com/noop/ui/instruments/RrOscilloscopeCore21.kt
android/app/src/main/java/com/noop/ui/instruments/Timeline36hCore21.kt
android/app/src/main/java/com/noop/ui/recovery/VitalBandsBridge.kt
android/app/src/main/java/com/noop/ui/trends/TrendsDeltasDetailScreen.kt
android/app/src/sharedTest/java/com/noop/biohack/BiohackStoreContract.kt
android/app/src/test/java/com/noop/biohack/CoreBiohackStoreUpdateDoseTest.kt
android/app/src/test/java/com/noop/biohack/FakeCoreBiohackContractTest.kt
android/app/src/test/java/com/noop/biohack/FakeCoreBiohackSeam.kt
android/app/src/test/java/com/noop/core/SiteRotationContractDecodeTest.kt
android/app/src/test/java/com/noop/ui/Part4WearableTruthTest.kt
android/app/src/test/java/com/noop/ui/designsystem/Core21InstrumentsContractTest.kt
android/app/src/test/java/com/noop/ui/goose/SpacetimeRenderTests/S24V03RealFixtures.kt
android/app/src/test/java/com/noop/ui/goose/SpacetimeRenderTests/S24V03RealScreenHelpers.kt
android/app/src/test/java/com/noop/ui/goose/SpacetimeRenderTests/S24V03Secondary11RenderTest.kt
android/app/src/test/java/com/noop/ui/goose/SpacetimeRenderTests/S24V03SecondaryBatch1RenderTest.kt
android/app/src/test/java/com/noop/ui/goose/SpacetimeRenderTests/S24V03SecondaryBatch2RenderTest.kt
android/app/src/test/java/com/noop/ui/goose/SpacetimeRenderTests/S24V03SecondaryBatch3RenderTest.kt
android/app/src/test/java/com/noop/ui/recovery/TestVitalBandsOracle.kt
android/app/src/test/java/com/noop/ui/trends/TestHealthMonitorBullets.kt
spec/golden-snapshots/v4/00_zero_compounds.json
spec/golden-snapshots/v4/01_twelve_simultaneous_multi_route.json
spec/golden-snapshots/v4/02_sparse_90d_gaps_missing_spo2.json
spec/golden-snapshots/v4/03_dst_transition_week.json
spec/golden-snapshots/v4/04_uncalibrated_night2_baseline.json
spec/golden-snapshots/v4/05_late_night_0215_log.json
spec/golden-snapshots/v4/06_alcohol_with_body.json
spec/golden-snapshots/v4/07_dense_mixed_models.json
spec/golden-snapshots/v4/08_channel_overflow_18c.json
spec/golden-snapshots/v4/enum-contract.json
testdata/patients/a.seed.json
testdata/patients/b.seed.json
testdata/patients/c.seed.json
testdata/patients/facts-schema.json
android/app/src/test/java/com/noop/biohack/DoseSiteLotWiringTest.kt
android/app/src/androidTest/java/com/noop/biohack/V022PostUpgradeWriteIT.kt
android/app/src/androidTest/java/com/noop/core/StrapToScreenIT.kt
android/app/src/androidTest/java/com/noop/ui/GateAWalkthroughSeeder.kt
GooseiOSUITests/GooseFourPatientWalkthroughUITests.swift
android/app/src/test/java/com/noop/ui/goose/RefactorClosureRegressionTest.kt
GooseiOS/App/GooseDayRead.swift
GooseiOS/Screens/Doses/QuickLogDraft.swift
GooseiOSTests/DoseEntryTests.swift
GooseiOSTests/GooseDayReadTests.swift
GooseiOSTests/GooseTodayStateTests.swift
Packages/GooseAppState/Tests/GooseAppStateTests/DoseRecordZoneTests.swift
Packages/GooseAppState/Tests/GooseAppStateTests/DoseUnitLevelTests.swift
Packages/GooseAppState/Tests/GooseAppStateTests/DueGroupSplitTests.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/DoseAfterMidnightTests.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/DoseDueStateTests.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/DoseStackCommitTests.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/DoseSupplyEditTests.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/DoseTakeDueTests.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/ExactDoseAmountTests.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/PendingDoseCheckTests.swift
android/app/src/test/java/com/noop/ui/biohack/DoseDetailTappedDoseTest.kt
android/app/src/test/java/com/noop/ui/biohack/DosesPageRulesTest.kt
android/app/src/test/java/com/noop/ui/presenter/CaptureDeckControllerTest.kt
GooseiOS/Design/Components/GooseComponentTypes.swift
GooseiOS/Design/Components/GooseText.swift
Packages/GooseAppState/Tests/GooseAppStateTests/DoseNightSnapshotTests.swift
Packages/GooseBiohack/Sources/GooseBiohack/Format/GooseFormatter.swift
Packages/GooseBiohack/Sources/GooseBiohack/Format/GooseStrapState.swift
Packages/GooseBiohack/Sources/GooseBiohack/PK/DoseAmountEntry.swift
Packages/GooseBiohack/Sources/GooseBiohack/PK/ScheduleProgress.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/DoseAmountEntryTests.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/DoseNightTests.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/GooseFormatterTests.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/ScheduleProgressTests.swift
Packages/StrandCore/Sources/StrandCore/NightSettlement.swift
Tools/parity_cases/format/goose_formatter.json
android/app/src/main/java/com/noop/biohack/PkLevelUnit.kt
android/app/src/main/java/com/noop/core/CoreDoseRules.kt
android/app/src/main/java/com/noop/data/DueReads.kt
android/app/src/main/java/com/noop/data/NutritionLabelColumns.kt
android/app/src/main/java/com/noop/data/SchedulePhaseReads.kt
android/app/src/main/java/com/noop/domain/GooseClockText.kt
android/app/src/main/java/com/noop/ui/designsystem/components/GooseComponentTypes.kt
android/app/src/main/java/com/noop/ui/designsystem/components/GooseText.kt
android/app/src/main/java/com/noop/ui/today/DueRows.kt
android/app/src/test/java/com/noop/data/CannedDue.kt
android/app/src/test/java/com/noop/data/NutritionLabelColumnsTest.kt
android/app/src/test/java/com/noop/ui/AppViewModelWorkoutSaveTest.kt
android/app/src/test/java/com/noop/ui/biohack/LogicalTodayTest.kt
android/app/src/test/java/com/noop/ui/biohack/ScheduleOfferedOnlyWhenDueTest.kt
android/app/src/test/java/com/noop/ui/designsystem/GooseClockOnATwelveHourPhoneTest.kt
android/app/src/test/java/com/noop/ui/designsystem/GooseSpacetimeDialScrollTest.kt
android/app/src/test/java/com/noop/ui/recovery/RecoveryTruthTest.kt
android/app/src/test/java/com/noop/ui/today/TodayTruthTest.kt
android/biohack-core/src/main/kotlin/com/noop/biohack/format/GooseFormatter.kt
android/biohack-core/src/main/kotlin/com/noop/biohack/format/GooseStrapState.kt
android/biohack-core/src/test/kotlin/com/noop/biohack/format/GooseFormatterTest.kt
Packages/GooseAppState/Tests/GooseAppStateTests/NothingDueTests.swift
Packages/GooseBiohack/Sources/GooseBiohack/Commit/DoseRefusal.swift
Packages/GooseBiohack/Sources/GooseBiohack/Commit/VialRule.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/VialRuleTests.swift
GooseiOS/Screens/Common/GooseAskFirst.swift
Packages/GooseBiohack/Sources/GooseBiohack/Format/GooseFormatterDoses.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/CompoundPlacesTests.swift
android/app/src/main/java/com/noop/core/CoreCompoundPlaces.kt
android/app/src/main/java/com/noop/ui/biohack/LossQuestion.kt
android/app/src/main/java/com/noop/ui/biohack/VialChoice.kt
android/app/src/main/java/com/noop/ui/biohack/VialsInWords.kt
android/app/src/test/java/com/noop/ui/biohack/LossQuestionTest.kt
android/biohack-core/src/main/kotlin/com/noop/biohack/format/GooseFormatterDoses.kt
GooseiOS/Design/Components/GooseAmountBar.swift
GooseiOS/Design/Components/GooseAnalysisPage.swift
GooseiOS/Design/Components/GooseAnswer.swift
GooseiOS/Design/Components/GooseBeam.swift
GooseiOS/Design/Components/GooseButton.swift
GooseiOS/Design/Components/GooseCapturePage.swift
GooseiOS/Design/Components/GooseCard.swift
GooseiOS/Design/Components/GooseChartFrame.swift
GooseiOS/Design/Components/GooseChip.swift
GooseiOS/Design/Components/GooseChoice.swift
GooseiOS/Design/Components/GooseCompoundMark.swift
GooseiOS/Design/Components/GooseContributorRow.swift
GooseiOS/Design/Components/GooseDetailPage.swift
GooseiOS/Design/Components/GooseDial.swift
GooseiOS/Design/Components/GooseDock.swift
GooseiOS/Design/Components/GooseEmptyState.swift
GooseiOS/Design/Components/GooseEventLine.swift
GooseiOS/Design/Components/GooseField.swift
GooseiOS/Design/Components/GooseFigure.swift
GooseiOS/Design/Components/GooseForecast.swift
GooseiOS/Design/Components/GooseHeader.swift
GooseiOS/Design/Components/GooseHistoryPlot.swift
GooseiOS/Design/Components/GooseHomePage.swift
GooseiOS/Design/Components/GooseJournalPage.swift
GooseiOS/Design/Components/GooseLane.swift
GooseiOS/Design/Components/GooseLevelPlot.swift
GooseiOS/Design/Components/GooseLibraryPage.swift
GooseiOS/Design/Components/GooseListRow.swift
GooseiOS/Design/Components/GooseMenu.swift
GooseiOS/Design/Components/GooseMetricRow.swift
GooseiOS/Design/Components/GooseMonth.swift
GooseiOS/Design/Components/GooseNightHeart.swift
GooseiOS/Design/Components/GooseNightPlot.swift
GooseiOS/Design/Components/GooseNotice.swift
GooseiOS/Design/Components/GooseOption.swift
GooseiOS/Design/Components/GoosePage.swift
GooseiOS/Design/Components/GoosePlaceholder.swift
GooseiOS/Design/Components/GoosePondBand.swift
GooseiOS/Design/Components/GooseProblemLine.swift
GooseiOS/Design/Components/GooseRangeTrack.swift
GooseiOS/Design/Components/GooseRuler.swift
GooseiOS/Design/Components/GooseSectionHeader.swift
GooseiOS/Design/Components/GooseSettingsPage.swift
GooseiOS/Design/Components/GooseSheet.swift
GooseiOS/Design/Components/GooseSheetFooter.swift
GooseiOS/Design/Components/GooseStack.swift
GooseiOS/Design/Components/GooseStepper.swift
GooseiOS/Design/Components/GooseSwitch.swift
GooseiOS/Design/Components/GooseTimePicker.swift
GooseiOS/Design/Components/GooseTrendLaneView.swift
GooseiOS/Screens/Common/GooseLargeAmount.swift
GooseiOSTests/GooseChartFrameTests.swift
GooseiOSTests/GooseDialTests.swift
GooseiOSTests/GoosePlotsOverDaysTests.swift
GooseiOSTests/GooseSheetAsksTests.swift
Packages/GooseAppState/Sources/GooseAppState/Sample/GooseSamplePerson.swift
Packages/GooseAppState/Sources/GooseAppState/Snapshots/GooseLevelChoice.swift
Packages/GooseAppState/Tests/GooseAppStateTests/GooseLevelChoiceTests.swift
Packages/GooseAppState/Tests/GooseAppStateTests/SamplePersonDoseTests.swift
Packages/GooseBiohack/Sources/GooseBiohack/Store/UndoLog.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/UndoAndUpgradeTripwireTests.swift
Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreSampleTests.swift
android/app/src/main/java/com/noop/sample/SampleContext.kt
android/app/src/main/java/com/noop/ui/SampleActivity.kt
android/app/src/main/java/com/noop/ui/biohack/LargeAmount.kt
android/app/src/main/java/com/noop/ui/designsystem/components/GooseAmountBar.kt
android/app/src/main/java/com/noop/ui/designsystem/components/GooseAnalysisPage.kt
android/app/src/main/java/com/noop/ui/designsystem/components/GooseAnswer.kt
android/app/src/main/java/com/noop/ui/designsystem/components/GooseBeam.kt
android/app/src/main/java/com/noop/ui/designsystem/components/GooseButton.kt
android/app/src/main/java/com/noop/ui/designsystem/components/GooseCapturePage.kt
android/app/src/main/java/com/noop/ui/designsystem/components/GooseCard.kt
android/app/src/main/java/com/noop/ui/designsystem/components/GooseChartFrame.kt
android/app/src/main/java/com/noop/ui/designsystem/components/GooseChip.kt
android/app/src/main/java/com/noop/ui/designsystem/components/GooseChoice.kt
android/app/src/main/java/com/noop/ui/designsystem/components/GooseCompoundMark.kt
android/app/src/main/java/com/noop/ui/designsystem/components/GooseContributorRow.kt
android/app/src/main/java/com/noop/ui/designsystem/components/GooseDetailPage.kt
android/app/src/main/java/com/noop/ui/designsystem/components/GooseDial.kt
android/app/src/main/java/com/noop/ui/designsystem/components/GooseDock.kt
android/app/src/main/java/com/noop/ui/designsystem/components/GooseEmptyState.kt
android/app/src/main/java/com/noop/ui/designsystem/components/GooseEventLine.kt
android/app/src/main/java/com/noop/ui/designsystem/components/GooseField.kt
android/app/src/main/java/com/noop/ui/designsystem/components/GooseFigure.kt
android/app/src/main/java/com/noop/ui/designsystem/components/GooseForecast.kt
android/app/src/main/java/com/noop/ui/designsystem/components/GooseHeader.kt
android/app/src/main/java/com/noop/ui/designsystem/components/GooseHistoryPlot.kt
android/app/src/main/java/com/noop/ui/designsystem/components/GooseHomePage.kt
android/app/src/main/java/com/noop/ui/designsystem/components/GooseJournalPage.kt
android/app/src/main/java/com/noop/ui/designsystem/components/GooseLane.kt
android/app/src/main/java/com/noop/ui/designsystem/components/GooseLevelPlot.kt
android/app/src/main/java/com/noop/ui/designsystem/components/GooseLibraryPage.kt
android/app/src/main/java/com/noop/ui/designsystem/components/GooseListRow.kt
android/app/src/main/java/com/noop/ui/designsystem/components/GooseMenu.kt
android/app/src/main/java/com/noop/ui/designsystem/components/GooseMetricRow.kt
android/app/src/main/java/com/noop/ui/designsystem/components/GooseMonth.kt
android/app/src/main/java/com/noop/ui/designsystem/components/GooseNightHeart.kt
android/app/src/main/java/com/noop/ui/designsystem/components/GooseNightPlot.kt
android/app/src/main/java/com/noop/ui/designsystem/components/GooseNotice.kt
android/app/src/main/java/com/noop/ui/designsystem/components/GooseOption.kt
android/app/src/main/java/com/noop/ui/designsystem/components/GoosePage.kt
android/app/src/main/java/com/noop/ui/designsystem/components/GoosePlaceholder.kt
android/app/src/main/java/com/noop/ui/designsystem/components/GoosePondBand.kt
android/app/src/main/java/com/noop/ui/designsystem/components/GooseProblemLine.kt
android/app/src/main/java/com/noop/ui/designsystem/components/GooseRangeTrack.kt
android/app/src/main/java/com/noop/ui/designsystem/components/GooseRuler.kt
android/app/src/main/java/com/noop/ui/designsystem/components/GooseSectionHeader.kt
android/app/src/main/java/com/noop/ui/designsystem/components/GooseSettingsPage.kt
android/app/src/main/java/com/noop/ui/designsystem/components/GooseSheet.kt
android/app/src/main/java/com/noop/ui/designsystem/components/GooseSheetFooter.kt
android/app/src/main/java/com/noop/ui/designsystem/components/GooseStack.kt
android/app/src/main/java/com/noop/ui/designsystem/components/GooseStepper.kt
android/app/src/main/java/com/noop/ui/designsystem/components/GooseSwitch.kt
android/app/src/main/java/com/noop/ui/designsystem/components/GooseTimePicker.kt
android/app/src/main/java/com/noop/ui/designsystem/components/GooseTrendLaneView.kt
android/app/src/main/java/com/noop/ui/designsystem/components/GooseUndoList.kt
android/app/src/test/java/com/noop/ui/biohack/LargeAmountTest.kt
android/app/src/test/java/com/noop/ui/designsystem/GooseChartFrameTest.kt
android/app/src/test/java/com/noop/ui/designsystem/components/GooseDialTest.kt
android/app/src/test/java/com/noop/ui/designsystem/components/GoosePlotsOverDaysTest.kt
android/app/src/test/java/com/noop/ui/designsystem/components/GooseSheetAsksTest.kt
spec/sample-person.json
GooseiOS/App/GooseBody.swift
GooseiOS/App/GooseRecordWords.swift
GooseiOS/App/GooseRunningWorkout.swift
GooseiOS/Transport/StrapClock.swift
GooseiOSTests/GooseRecordWiringTests.swift
GooseiOSTests/StrapClockTests.swift
Packages/GooseAppState/Tests/GooseAppStateTests/ProgramShareTests.swift
Packages/GooseAppState/Tests/GooseAppStateTests/UsualRangeTests.swift
Packages/GooseBiohack/Sources/GooseBiohack/Commit/NewCompound.swift
Packages/GooseBiohack/Sources/GooseBiohack/Commit/ProgramDraft.swift
Packages/GooseBiohack/Sources/GooseBiohack/Commit/RecipeDoses.swift
Packages/GooseBiohack/Tests/Fixtures/journal-v6-sample.sql
Packages/GooseBiohack/Tests/GooseBiohackTests/NewCompoundTests.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/ProgramDraftTests.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/ProgramTimesTests.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/RecipeDosesTests.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/SiteRotationTests.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/SlotResultTests.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/SupplyCountTests.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/UpdateKeepsDaysTests.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/VialInIUTests.swift
Packages/NoopCoreJNI/Sources/NoopCore/CoreDataOps.swift
Packages/NoopCoreJNI/Sources/NoopCore/CoreRecordOps.swift
Packages/NoopCoreJNI/Sources/NoopCore/CoreScoreOps.swift
Packages/NoopCoreJNI/Sources/NoopCore/OffloadWatch.swift
Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreBodyDetailsTests.swift
Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreDeletedVialTests.swift
Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreRecordOpsTests.swift
Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreRecordScoringTests.swift
Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreSupplyCountTests.swift
Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreVialInIUTests.swift
Packages/NoopCoreJNI/Tests/NoopCoreTests/OffloadWatchTests.swift
Packages/NoopCoreJNI/Tests/NoopCoreTests/StrapSyncTests.swift
Packages/StrandAnalytics/Sources/StrandAnalytics/BodyDetails.swift
Packages/StrandAnalytics/Sources/StrandAnalytics/LiveReading.swift
Packages/StrandAnalytics/Sources/StrandAnalytics/TonightNeed.swift
Packages/StrandAnalytics/Tests/StrandAnalyticsTests/BodyDetailsTests.swift
Packages/StrandAnalytics/Tests/StrandAnalyticsTests/LiveReadingTests.swift
Packages/StrandAnalytics/Tests/StrandAnalyticsTests/TonightNeedTests.swift
Packages/StrandCore/Sources/StrandCore/ClockQuestion.swift
Packages/StrandCore/Sources/StrandCore/CoreTonightNeed.swift
Packages/StrandCore/Sources/StrandCore/HistoryAnswer.swift
Packages/StrandCore/Sources/StrandCore/HistoryBlock.swift
Packages/StrandCore/Sources/StrandCore/RawHistoryArchives.swift
Packages/StrandCore/Tests/StrandCoreTests/HistoryKeptBeforeAckTests.swift
Packages/StrandCore/Tests/StrandCoreTests/HistoryRebuildTests.swift
Packages/StrandCore/Tests/StrandCoreTests/LeftOutCountTests.swift
Packages/StrandCore/Tests/StrandCoreTests/RawHistoryArchivesTests.swift
Packages/StrandCore/Tests/StrandCoreTests/StrapClockTests.swift
Packages/WhoopProtocol/Tests/WhoopProtocolTests/LeftOutTests.swift
Packages/WhoopStore/Tests/WhoopStoreTests/HistoryCursorDurabilityTests.swift
android/app/src/androidTest/java/com/noop/biohack/TraySaveIT.kt
android/app/src/androidTest/java/com/noop/ble/LiveBeatSecondsTest.kt
android/app/src/androidTest/java/com/noop/ble/OneWriterForABlockTest.kt
android/app/src/main/java/com/noop/ble/SourceReadings.kt
android/app/src/main/java/com/noop/ble/StrapClock.kt
android/app/src/main/java/com/noop/ble/offload/RawCopyReadBack.kt
android/app/src/main/java/com/noop/core/CoreHeartZones.kt
android/app/src/main/java/com/noop/core/CoreHistoryRebuild.kt
android/app/src/main/java/com/noop/core/CoreLive.kt
android/app/src/main/java/com/noop/core/CoreReadFaults.kt
android/app/src/main/java/com/noop/core/CoreRecord.kt
android/app/src/main/java/com/noop/core/CoreTonightNeed.kt
android/app/src/main/java/com/noop/core/CoreUsualRange.kt
android/app/src/main/java/com/noop/core/CoreWearerBody.kt
android/app/src/main/java/com/noop/ui/biohack/DoseDrafts.kt
android/app/src/main/java/com/noop/ui/biohack/DoseUnits.kt
android/app/src/main/java/com/noop/ui/recovery/ScoreNotices.kt
android/app/src/test/java/com/noop/biohack/ProgramZoneTest.kt
android/app/src/test/java/com/noop/ble/HrBroadcasterFreshRateTest.kt
android/app/src/test/java/com/noop/ble/StrapClockTest.kt
android/app/src/test/java/com/noop/ble/StrapIdentityTest.kt
android/app/src/test/java/com/noop/ble/offload/RawCopyReadBackTest.kt
android/app/src/test/java/com/noop/core/CoreWearerBodyTest.kt
android/app/src/test/java/com/noop/data/DueNamesTest.kt
android/app/src/test/java/com/noop/ui/biohack/DoseDraftsTest.kt
android/app/src/test/java/com/noop/ui/device/StrapSyncStatusTest.kt
android/app/src/test/java/com/noop/ui/strain/CannedZones.kt
android/ble-native/src/main/java/com/noop/core/StrapBlockAnswer.kt
android/ble-native/src/test/java/com/noop/core/StrapBlockAnswerTest.kt
android/app/src/main/java/com/noop/core/CoreShownScores.kt
GooseiOS/App/GooseStoreCoordinator+JournalWayOut.swift
GooseiOS/Screens/Setup/JournalHoldPage.swift
GooseiOSTests/JournalWayOutOnThePhoneTests.swift
Packages/GooseBiohack/Sources/GooseBiohack/Store/JournalFile.swift
Packages/GooseBiohack/Sources/GooseBiohack/Store/JournalHold.swift
Packages/GooseBiohack/Tests/Fixtures/journal-v5-sample.sql
Packages/GooseBiohack/Tests/GooseBiohackTests/JournalWayOutTests.swift
Packages/StrandAnalytics/Sources/StrandAnalytics/OffWristSpan.swift
Packages/StrandAnalytics/Tests/StrandAnalyticsTests/OffWristSpanTests.swift
Packages/StrandCore/Sources/StrandCore/OffWristTime.swift
Packages/StrandCore/Tests/StrandCoreTests/TableNightTests.swift
Packages/WhoopProtocol/Sources/WhoopProtocol/SkinContact.swift
Packages/WhoopProtocol/Tests/WhoopProtocolTests/SkinContactTests.swift
android/app/src/androidTest/java/com/noop/biohack/V5Journal.kt
android/app/src/androidTest/java/com/noop/ble/LiveReadingsReachTheStoreTest.kt
android/app/src/androidTest/java/com/noop/core/LiveHeartAgeTest.kt
android/app/src/main/java/com/noop/biohack/JournalWayOut.kt
android/app/src/main/java/com/noop/ble/StrapAlarm.kt
android/app/src/main/java/com/noop/core/CoreLiveStore.kt
android/app/src/main/java/com/noop/core/LiveHeartReadings.kt
android/app/src/main/java/com/noop/ui/device/JournalHoldPage.kt
android/app/src/test/java/com/noop/ble/LiveHeartReadersTest.kt
android/app/src/test/java/com/noop/ble/LiveReadingsHandedOverTest.kt
android/app/src/test/java/com/noop/ble/LiveStoreStandIn.kt
android/app/src/test/java/com/noop/core/LiveHeartReadingsTest.kt
Packages/GooseAppState/Sources/GooseAppState/Snapshots/DoseNights.swift
Packages/GooseAppState/Sources/GooseAppState/Snapshots/GooseOnBoard.swift
Packages/GooseAppState/Tests/GooseAppStateTests/DoseNightsTests.swift
Packages/GooseAppState/Tests/GooseAppStateTests/GooseOnBoardTests.swift
Packages/WhoopStore/Tests/WhoopStoreTests/BlockEdgeBeatsTests.swift
Packages/GooseBiohack/Sources/GooseBiohack/Store/RestoreHold.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/RestoreHoldTests.swift
Packages/NoopCoreJNI/Tests/NoopCoreTests/DosesLeftOutTests.swift
Packages/NoopCoreJNI/Tests/NoopCoreTests/Fixtures/pk-caffeineAtBedtime-leftout-response.json
android/app/src/androidTest/java/com/noop/ui/JournalShutStartIT.kt
android/app/src/main/java/com/noop/core/RestoreWayOut.kt
android/app/src/main/java/com/noop/data/export/ChosenDocument.kt
android/app/src/main/java/com/noop/data/export/ExportUndoLog.kt
android/app/src/main/java/com/noop/ui/device/RestoreHoldPage.kt
android/app/src/test/java/com/noop/data/export/ChosenDocumentTest.kt
android/app/src/main/java/com/noop/ProcessComposeState.kt
android/app/src/test/java/com/noop/ProcessComposeStateTest.kt
GooseiOS/Transport/GooseDisk.swift
GooseiOS/Transport/LiveWaiting.swift
GooseiOS/Transport/RawRecordingStop.swift
GooseiOSTests/LiveWaitingTests.swift
GooseiOSTests/RawRecordingStopTests.swift
Packages/GooseAppState/Sources/GooseAppState/Meals/MealDoses.swift
Packages/GooseAppState/Sources/GooseAppState/Snapshots/DoseNightList.swift
Packages/GooseAppState/Sources/GooseAppState/Snapshots/MonthChange.swift
Packages/GooseAppState/Tests/GooseAppStateTests/MealDosesTests.swift
Packages/GooseBiohack/Sources/GooseBiohack/Stats/DaysNotLoaded.swift
Packages/GooseBiohack/Sources/GooseBiohack/Store/MealDosePlan.swift
Packages/GooseBiohack/Sources/GooseBiohack/Store/MealRemoval.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/UnreadableDoseTests.swift
Packages/NoopCoreJNI/Sources/NoopCore/CoreClockOps.swift
Packages/NoopCoreJNI/Tests/NoopCoreTests/ClockCaseTests.swift
Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreClockOpsTests.swift
Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreMealDosesTests.swift
Packages/StrandAnalytics/Sources/StrandAnalytics/MeanStretch.swift
Packages/StrandCore/Sources/StrandCore/Time/GooseDay.swift
Packages/StrandCore/Sources/StrandCore/Time/ZoneHistory.swift
Packages/StrandCore/Tests/StrandCoreTests/ClockTestSupport.swift
Packages/StrandCore/Tests/StrandCoreTests/GooseDayTests.swift
Packages/StrandCore/Tests/StrandCoreTests/LiveReadingBoundTests.swift
Packages/StrandCore/Tests/StrandCoreTests/ZoneHistoryTests.swift
Packages/WhoopProtocol/Tests/WhoopProtocolTests/LiveEventTimeTests.swift
Packages/WhoopStore/Tests/WhoopStoreTests/SameEventTwiceTests.swift
android/app/src/main/java/com/noop/biohack/JournalWords.kt
android/app/src/main/java/com/noop/ble/StrapSetting.kt
android/app/src/main/java/com/noop/ble/UnaskedRawStop.kt
android/app/src/main/java/com/noop/core/LiveWaiting.kt
android/app/src/main/java/com/noop/data/StoreFile.kt
android/app/src/main/java/com/noop/data/mg/CaptureFacts.kt
android/app/src/main/java/com/noop/ui/device/RestoreQuestion.kt
android/app/src/main/java/com/noop/ui/device/StoredFlag.kt
android/app/src/main/java/com/noop/ui/device/StrapAlarmOnPage.kt
android/app/src/main/java/com/noop/ui/today/AskAgain.kt
android/app/src/main/java/com/noop/widget/GooseWidgetReceiver.kt
android/app/src/test/java/com/noop/biohack/JournalLostAnswerTest.kt
android/app/src/test/java/com/noop/ble/LinkEndIsSaidTest.kt
android/app/src/test/java/com/noop/ble/LiveReadingsOnDiskTest.kt
android/app/src/test/java/com/noop/ble/ReadAgainTest.kt
android/app/src/test/java/com/noop/core/BackupWithoutDosesTest.kt
android/app/src/test/java/com/noop/location/GpsNoRouteTest.kt
android/app/src/test/java/com/noop/prefs/TsHealMarkTest.kt
android/app/src/test/java/com/noop/ui/PairingNoticeTest.kt
android/app/src/test/java/com/noop/ui/biohack/CheckInNotWholeTest.kt
android/app/src/test/java/com/noop/ui/biohack/FixtureImpactTabs.kt
android/app/src/test/java/com/noop/ui/device/StoredFlagTest.kt
GooseiOS/App/GooseWristAlarm.swift
GooseiOSTests/WristAlarmWireTests.swift
Packages/StrandCore/Sources/StrandCore/StrapAlarm.swift
Packages/StrandCore/Tests/StrandCoreTests/StrapAlarmTests.swift
GooseiOS/Design/Components/GooseBreath.swift
GooseiOS/Design/Components/GooseDatePicker.swift
GooseiOS/Design/Components/GooseSection.swift
Packages/GooseBiohack/Sources/GooseBiohack/Format/GooseBodyNumber.swift
android/app/src/main/java/com/noop/ui/designsystem/GooseDoorIsActive.kt
android/app/src/main/java/com/noop/ui/designsystem/components/GooseBreath.kt
android/app/src/main/java/com/noop/ui/designsystem/components/GooseDatePicker.kt
android/app/src/main/java/com/noop/ui/designsystem/components/GooseSection.kt
android/app/src/test/java/com/noop/ui/goose/RetainedDoorLifecycleTest.kt
android/biohack-core/src/main/kotlin/com/noop/biohack/format/GooseBodyNumber.kt
GooseiOS/App/GooseAppLock.swift
GooseiOS/App/GooseInSample.swift
GooseiOS/App/GooseSampleSession.swift
GooseiOS/App/GooseStrapPairing.swift
GooseiOS/Design/Components/GooseDayLine.swift
GooseiOS/Design/GooseVibration.swift
GooseiOS/Health/HealthSaves.swift
GooseiOS/Resources/Licenses/GRDB-LICENSE.txt
GooseiOS/Resources/Licenses/SwiftASN1-NOTICE.txt
GooseiOS/Resources/Licenses/ZIPFoundation-LICENSE.txt
GooseiOS/Screens/Doses/CompoundForm.swift
GooseiOS/Screens/Doses/CompoundsPage.swift
GooseiOS/Screens/Doses/ProgramPage.swift
GooseiOS/Screens/Doses/ProgramsPage.swift
GooseiOS/Screens/Doses/RecipeForm.swift
GooseiOS/Screens/Doses/RecipesPage.swift
GooseiOS/Screens/Doses/SupplyParts.swift
GooseiOS/Screens/Doses/VialForm.swift
GooseiOS/Screens/Doses/VialsPage.swift
GooseiOS/Screens/More/WristAlertsScreen.swift
GooseiOS/Screens/Sleep/SleepHistoryRead.swift
GooseiOS/Screens/Sleep/SleepNapsScreen.swift
GooseiOS/Screens/Sleep/SleepNightRead.swift
GooseiOS/Screens/Sleep/SleepPlannerRead.swift
GooseiOS/Screens/Strain/LiveWorkoutScreen.swift
GooseiOS/Screens/Strain/SessionsScreen.swift
GooseiOS/Screens/Strain/StrainDay.swift
GooseiOS/Screens/Strain/WorkoutScreen.swift
GooseiOSTests/GooseAppLockTests.swift
GooseiOSTests/GooseSampleSessionTests.swift
GooseiOSTests/SamplePerson.swift
GooseiOSTests/StrapPairingTests.swift
GooseiOSTests/TodayCaffeineAtBedTests.swift
GooseiOSUITests/GooseTodayPage.swift
Packages/GooseAppState/Sources/GooseAppState/Snapshots/GooseBedtime.swift
Packages/GooseAppState/Sources/GooseAppState/Undo/CanBeUndone.swift
Packages/GooseAppState/Tests/GooseAppStateTests/CanBeUndoneTests.swift
Packages/GooseAppState/Tests/GooseAppStateTests/GooseBedtimeTests.swift
Packages/GooseBiohack/Sources/GooseBiohack/Commit/DoseSnoozes.swift
Packages/GooseBiohack/Sources/GooseBiohack/Commit/ProgramOverview.swift
Packages/GooseBiohack/Sources/GooseBiohack/Commit/VialDraft.swift
Packages/GooseBiohack/Sources/GooseBiohack/Format/GooseFormatterActivity.swift
Packages/GooseBiohack/Sources/GooseBiohack/Format/GooseFormatterGoose.swift
Packages/GooseBiohack/Sources/GooseBiohack/Format/GooseFormatterNights.swift
Packages/GooseBiohack/Sources/GooseBiohack/Format/GooseFormatterSettings.swift
Packages/GooseBiohack/Sources/GooseBiohack/Format/GooseFormatterStrap.swift
Packages/GooseBiohack/Sources/GooseBiohack/Format/GooseStrapAlarm.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/DoseSnoozeTests.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/ProgramOverviewTests.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/TakeAsPrinted.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/VialDraftTests.swift
Packages/GoosePresentation/Package.swift
Packages/GoosePresentation/Sources/GooseDesignSystem/GooseDesignSystem.swift
Packages/GoosePresentation/Sources/GooseScreenInterfaces/ScreenContracts.swift
Packages/GoosePresentation/Sources/GooseScreens/GooseScreens.swift
Packages/HostProbe/Package.swift
Packages/HostProbe/Sources/HostProbe/Probe.swift
Packages/NoopCoreJNI/Sources/NoopCore/CorePk.swift
Packages/NoopCoreJNI/Sources/NoopCore/CoreStrapAlarm.swift
Packages/NoopCoreJNI/Sources/NoopCore/CoreUndoOps.swift
Packages/NoopCoreJNI/Tests/NoopCoreTests/CorePkTests.swift
Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreStrapAlarmTests.swift
Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreUndoOpsTests.swift
Packages/Package.resolved
Packages/Package.swift
Packages/ScreenProbe/Package.swift
Packages/ScreenProbe/Sources/ScreenProbe/Probe.swift
Packages/Sources/GooseCore/GooseCore.swift
Packages/Sources/GooseCore/WeekBaselines.swift
Packages/Sources/GooseFixtureSupport/GooseFixtureSupport.swift
Packages/StrandAnalytics/Sources/StrandAnalytics/GivenFigures.swift
Packages/StrandAnalytics/Sources/StrandAnalytics/ImportRecovery.swift
Packages/StrandAnalytics/Sources/StrandAnalytics/MeasuredEnough.swift
Packages/StrandAnalytics/Sources/StrandAnalytics/StrainTarget.swift
Packages/StrandAnalytics/Tests/StrandAnalyticsTests/ImportRecoveryTests.swift
Packages/StrandAnalytics/Tests/StrandAnalyticsTests/PhysiologicalStepsTests.swift
Packages/StrandAnalytics/Tests/StrandAnalyticsTests/RrCoverageWhereReadTests.swift
Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SleepStagerV2RespIsInertTests.swift
Packages/StrandAnalytics/Tests/StrandAnalyticsTests/StrainTargetTests.swift
Packages/StrandCore/Sources/StrandCore/CoreBedtime.swift
Packages/StrandCore/Sources/StrandCore/CoreUndo.swift
Packages/StrandCore/Sources/StrandCore/DailyAnalysis/DailyAnalysisStoredDays.swift
Packages/StrandCore/Sources/StrandCore/DayActivityWorker.swift
Packages/StrandCore/Sources/StrandCore/NightReadings+Store.swift
Packages/StrandCore/Sources/StrandCore/SessionRatings.swift
Packages/StrandCore/Sources/StrandCore/StoreMemo.swift
Packages/StrandCore/Sources/StrandCore/StrapFrameCount.swift
Packages/StrandCore/Sources/StrandCore/StrapTimesStore.swift
Packages/StrandCore/Sources/StrandCore/Time/GooseClock.swift
Packages/StrandCore/Sources/StrandCore/WorkoutTrace.swift
Packages/StrandCore/Tests/StrandCoreTests/DayActivityWorkerTests.swift
Packages/StrandCore/Tests/StrandCoreTests/MeasuredMaximumTests.swift
Packages/StrandCore/Tests/StrandCoreTests/NightHoursTests.swift
Packages/StrandCore/Tests/StrandCoreTests/StrapFrameCountTests.swift
Packages/StrandCore/Tests/StrandCoreTests/WatchDayTests.swift
Packages/StrandCore/Tests/StrandCoreTests/WhoopImportGapsTests.swift
Packages/StrandCore/Tests/StrandCoreTests/WorkoutTraceTests.swift
Packages/WhoopProtocol/Sources/WhoopProtocol/StrapTimes.swift
Packages/WhoopProtocol/Tests/WhoopProtocolTests/StrapTimesTests.swift
Packages/WhoopStore/Sources/WhoopStore/AppleHealthDay.swift
Packages/WhoopStore/Sources/WhoopStore/StrapClockRows.swift
Packages/WhoopStore/Sources/WhoopStore/UndoCopies.swift
Packages/WhoopStore/Tests/WhoopStoreTests/AppleHealthDayTests.swift
Packages/WhoopStore/Tests/WhoopStoreTests/UndoCopiesTests.swift
android/app/src/androidTest/java/com/noop/core/StrapAlarmCallTest.kt
android/app/src/androidTest/java/com/noop/ui/biohack/ProgramStudioPersistenceIT.kt
android/app/src/main/assets/licenses/GRDB-LICENSE.txt
android/app/src/main/assets/licenses/LICENSE
android/app/src/main/assets/licenses/OkHttp-PublicSuffix-NOTICE.txt
android/app/src/main/assets/licenses/SwiftASN1-NOTICE.txt
android/app/src/main/assets/licenses/ZIPFoundation-LICENSE.txt
android/app/src/main/java/com/noop/alarm/PlannedBedtime.kt
android/app/src/main/java/com/noop/biohack/Bedtime.kt
android/app/src/main/java/com/noop/biohack/PkCoreAdapter.kt
android/app/src/main/java/com/noop/biohack/pk/PkDosePreviewCurves.kt
android/app/src/main/java/com/noop/biohack/pk/PkEngine.kt
android/app/src/main/java/com/noop/biohack/pk/PkEpochSeries.kt
android/app/src/main/java/com/noop/biohack/pk/PkForecast.kt
android/app/src/main/java/com/noop/biohack/pk/PkPresentationCurves.kt
android/app/src/main/java/com/noop/biohack/pk/PkSteadyState.kt
android/app/src/main/java/com/noop/ble/HistorySync.kt
android/app/src/main/java/com/noop/core/CoreBedtime.kt
android/app/src/main/java/com/noop/core/CorePk.kt
android/app/src/main/java/com/noop/core/CoreUndo.kt
android/app/src/main/java/com/noop/export/EarlierDocument.kt
android/app/src/main/java/com/noop/ingest/HealthConnectSaves.kt
android/app/src/main/java/com/noop/protocol/PlausibleTime.kt
android/app/src/main/java/com/noop/sample/InSample.kt
android/app/src/main/java/com/noop/ui/PhoneAppLock.kt
android/app/src/main/java/com/noop/ui/biohack/CalendarPage.kt
android/app/src/main/java/com/noop/ui/biohack/CompoundForm.kt
android/app/src/main/java/com/noop/ui/biohack/CompoundsPage.kt
android/app/src/main/java/com/noop/ui/biohack/DoseNightParts.kt
android/app/src/main/java/com/noop/ui/biohack/ProgramPage.kt
android/app/src/main/java/com/noop/ui/biohack/ProgramsPage.kt
android/app/src/main/java/com/noop/ui/biohack/RecipeForm.kt
android/app/src/main/java/com/noop/ui/biohack/RecipesPage.kt
android/app/src/main/java/com/noop/ui/biohack/SupplyPages.kt
android/app/src/main/java/com/noop/ui/biohack/SupplyParts.kt
android/app/src/main/java/com/noop/ui/biohack/VialForm.kt
android/app/src/main/java/com/noop/ui/biohack/VialsPage.kt
android/app/src/main/java/com/noop/ui/designsystem/components/GooseDayLine.kt
android/app/src/main/java/com/noop/ui/device/BackupDoorRow.kt
android/app/src/main/java/com/noop/ui/device/StrapBattery.kt
android/app/src/main/java/com/noop/ui/device/StrapPageParts.kt
android/app/src/main/java/com/noop/ui/device/WakeAlarm.kt
android/app/src/main/java/com/noop/ui/device/WristAlert.kt
android/app/src/main/java/com/noop/ui/journal/JournalDoses.kt
android/app/src/main/java/com/noop/ui/journal/JournalDosesPage.kt
android/app/src/main/java/com/noop/ui/presenter/SupplyReads.kt
android/app/src/main/java/com/noop/ui/sleep/GooseTimePickerDialog.kt
android/app/src/main/java/com/noop/ui/sleep/SleepHistoryRead.kt
android/app/src/main/java/com/noop/ui/sleep/SleepHistoryScreen.kt
android/app/src/main/java/com/noop/ui/sleep/SleepNightRead.kt
android/app/src/main/java/com/noop/ui/sleep/SleepPlannerRead.kt
android/app/src/main/java/com/noop/ui/strain/LogActivitySheet.kt
android/app/src/main/java/com/noop/ui/strain/SessionWrites.kt
android/app/src/main/java/com/noop/ui/strain/SessionsScreen.kt
android/app/src/main/java/com/noop/ui/today/TodayDueNow.kt
android/app/src/main/java/com/noop/ui/today/TodayPageModels.kt
android/app/src/main/java/com/noop/ui/today/TodayPond.kt
android/app/src/main/java/com/noop/ui/today/TodayReads.kt
android/app/src/test/java/com/noop/SharePreviewTest.kt
android/app/src/test/java/com/noop/alarm/PlannedBedtimeTest.kt
android/app/src/test/java/com/noop/analytics/DayCycleModeTest.kt
android/app/src/test/java/com/noop/biohack/DoseReminderSnoozeTest.kt
android/app/src/test/java/com/noop/biohack/SaveKeptJournalTest.kt
android/app/src/test/java/com/noop/ble/GattParseFastPathTest.kt
android/app/src/test/java/com/noop/ble/HistoryAckOffered.kt
android/app/src/test/java/com/noop/ble/HistoryCoreStandIn.kt
android/app/src/test/java/com/noop/ble/HistorySyncTest.kt
android/app/src/test/java/com/noop/ble/StrapAlarmTest.kt
android/app/src/test/java/com/noop/ble/offload/EndOfSyncRecordTest.kt
android/app/src/test/java/com/noop/core/Biohack1000TraceParityGenTest.kt
android/app/src/test/java/com/noop/core/CorePkTest.kt
android/app/src/test/java/com/noop/core/CoreUndoTest.kt
android/app/src/test/java/com/noop/data/DamagedStoreTest.kt
android/app/src/test/java/com/noop/domain/LatinDigitsTest.kt
android/app/src/test/java/com/noop/ingest/HealthConnectSavesTest.kt
android/app/src/test/java/com/noop/sample/SampleStaysInsideTest.kt
android/app/src/test/java/com/noop/ui/device/NearbyStrapLineTest.kt
android/app/src/test/java/com/noop/ui/device/SampleWayOutTest.kt
android/app/src/test/java/com/noop/ui/device/StrapPageTest.kt
android/app/src/test/java/com/noop/ui/device/WakeAlarmTest.kt
android/app/src/test/java/com/noop/ui/recovery/RecoveryPageFixture.kt
android/app/src/test/java/com/noop/ui/sleep/SleepHistoryPageTest.kt
android/app/src/test/java/com/noop/ui/sleep/SleepNightPageTest.kt
android/app/src/test/java/com/noop/ui/strain/LiveSessionTest.kt
android/app/src/test/java/com/noop/ui/strain/LogActivityTest.kt
android/app/src/test/java/com/noop/ui/strain/StrainDayTest.kt
android/app/src/test/java/com/noop/ui/today/TodayDoorsTest.kt
android/app/src/test/java/com/noop/ui/today/TodayDueNowTest.kt
android/app/src/test/java/com/noop/ui/today/TodayTestDay.kt
android/biohack-core/src/main/kotlin/com/noop/biohack/format/GooseFormatterActivity.kt
android/biohack-core/src/main/kotlin/com/noop/biohack/format/GooseFormatterGoose.kt
android/biohack-core/src/main/kotlin/com/noop/biohack/format/GooseFormatterNights.kt
android/biohack-core/src/main/kotlin/com/noop/biohack/format/GooseFormatterSettings.kt
android/biohack-core/src/main/kotlin/com/noop/biohack/format/GooseFormatterStrap.kt
android/biohack-core/src/main/kotlin/com/noop/biohack/format/GooseStrapAlarm.kt
android/core-bridge/build.gradle.kts
android/core-bridge/src/main/kotlin/com/noop/core/StorePort.kt
android/core-bridge/src/main/kotlin/com/noop/core/StoreTransfers.kt
android/design/build.gradle.kts
android/design/src/main/kotlin/com/noop/ui/designsystem/GooseDotMatrixText.kt
android/readmodel/build.gradle.kts
android/readmodel/src/main/kotlin/com/noop/readmodel/LoadState.kt
android/readmodel/src/main/kotlin/com/noop/readmodel/MetricId.kt
android/screen-probe/build.gradle.kts
android/screen-probe/src/main/kotlin/com/noop/screenprobe/Probe.kt
android/ui/build.gradle.kts
Packages/NoopCoreJNI/Sources/NoopCore/CoreStorePort.swift
Packages/StrandCore/Sources/StrandCore/StrapOperationalTruth.swift
android/design/src/main/kotlin/com/noop/ui/UiString.kt
android/design/src/main/kotlin/com/noop/ui/designsystem/GooseCore14Models.kt
android/design/src/main/kotlin/com/noop/ui/designsystem/GooseCore14Widget.kt
android/design/src/main/kotlin/com/noop/ui/designsystem/GooseTokenDefinitions.kt
android/design/src/main/kotlin/com/noop/ui/designsystem/Tokens.kt
android/design/src/main/kotlin/com/noop/ui/designsystem/components/GooseText.kt
android/app/src/test/java/com/noop/ui/strain/SessionWritesTest.kt
android/biohack-core/src/main/kotlin/com/noop/biohack/pk/ClinicalCatalog.kt
android/core-bridge/src/main/kotlin/com/noop/core/SupplyPort.kt
android/data/build.gradle.kts
android/data/src/main/kotlin/com/noop/data/StoreRepository.kt
android/readmodel/src/main/kotlin/com/noop/readmodel/JournalState.kt
android/readmodel/src/main/kotlin/com/noop/readmodel/SupplyState.kt
android/ui/src/main/kotlin/com/noop/ui/JournalControls.kt
android/ui/src/main/kotlin/com/noop/ui/JournalLog.kt
GooseiOS/Screens/Doses/ProgramEditorPage.swift
GooseiOS/Screens/Sleep/SleepEditSheet.swift
GooseiOSTests/GooseReminderTests.swift
Packages/NoopCoreJNI/Sources/NoopCore/CoreBatteryTimeline.swift
Packages/Sources/GooseCore/ProgramEditor.swift
Packages/Sources/GooseCore/SleepEditor.swift
android/core-bridge/src/main/kotlin/com/noop/core/EditorPort.kt
android/core-bridge/src/main/kotlin/com/noop/core/HrNightBuckets.kt
android/readmodel/src/main/kotlin/com/noop/readmodel/ProgramEditorRead.kt
android/readmodel/src/main/kotlin/com/noop/readmodel/SleepEditorRead.kt
android/ui/src/main/kotlin/com/noop/ui/biohack/ProgramEditorPage.kt
android/ui/src/main/kotlin/com/noop/ui/sleep/SleepEditSheet.kt
GooseiOS/App/BehavioursBindings.swift
GooseiOS/App/FoodBindings.swift
Packages/GoosePresentation/Sources/GooseScreenInterfaces/BehavioursContracts.swift
Packages/GoosePresentation/Sources/GooseScreenInterfaces/FoodContracts.swift
Packages/GoosePresentation/Sources/GooseScreens/BehaviourImpactPage.swift
Packages/GoosePresentation/Sources/GooseScreens/BehavioursPage.swift
Packages/GoosePresentation/Sources/GooseScreens/DietPlanPage.swift
Packages/GoosePresentation/Sources/GooseScreens/DietQualityPage.swift
Packages/GoosePresentation/Sources/GooseScreens/FoodCapturePage.swift
Packages/GoosePresentation/Sources/GooseScreens/FoodDayPage.swift
Packages/GoosePresentation/Sources/GooseScreens/FoodEnergyPage.swift
Packages/GoosePresentation/Sources/GooseScreens/FoodSettingsPage.swift
Packages/GoosePresentation/Sources/GooseScreens/FoodWeekPage.swift
Packages/GoosePresentation/Sources/GooseScreens/MealDetailPage.swift
Packages/GoosePresentation/Sources/GooseScreens/MealEditPage.swift
Packages/GoosePresentation/Sources/GooseScreens/QuickNotePage.swift
Packages/GoosePresentation/Sources/GooseScreens/TrialsPage.swift
Packages/Sources/GooseCore/GooseCore+Behaviours.swift
Packages/Sources/GooseCore/GooseCore+Food.swift
android/app/src/main/java/com/noop/BehavioursBindings.kt
android/app/src/main/java/com/noop/FoodBindings.kt
android/core-bridge/src/main/kotlin/com/noop/corebridge/BehavioursAdapter.kt
android/core-bridge/src/main/kotlin/com/noop/corebridge/FoodAdapter.kt
android/readmodel/src/main/kotlin/com/noop/readmodel/BehavioursContracts.kt
android/readmodel/src/main/kotlin/com/noop/readmodel/FoodContracts.kt
android/readmodel/src/main/kotlin/com/noop/readmodel/FoodViews.kt
android/ui/src/main/kotlin/com/noop/ui/BehaviourImpactPage.kt
android/ui/src/main/kotlin/com/noop/ui/BehavioursPage.kt
android/ui/src/main/kotlin/com/noop/ui/DietPlanPage.kt
android/ui/src/main/kotlin/com/noop/ui/DietQualityPage.kt
android/ui/src/main/kotlin/com/noop/ui/FoodCapturePage.kt
android/ui/src/main/kotlin/com/noop/ui/FoodDayPage.kt
android/ui/src/main/kotlin/com/noop/ui/FoodEnergyPage.kt
android/ui/src/main/kotlin/com/noop/ui/FoodSettingsPage.kt
android/ui/src/main/kotlin/com/noop/ui/FoodWeekPage.kt
android/ui/src/main/kotlin/com/noop/ui/MealDetailPage.kt
android/ui/src/main/kotlin/com/noop/ui/MealEditPage.kt
android/ui/src/main/kotlin/com/noop/ui/QuickNotePage.kt
android/ui/src/main/kotlin/com/noop/ui/TrialsPage.kt
android/app/src/androidTest/java/com/noop/core/JournalInterruptionIT.kt
android/app/src/androidTest/java/com/noop/ui/UnknownNoteIT.kt
Packages/WhoopStore/Tests/WhoopStoreTests/FoodIntakeRecoveryTests.swift
android/app/src/androidTest/java/com/noop/core/FoodIntakeRecoveryIT.kt
android/app/src/test/java/com/noop/ui/presenter/JournalDayNavigationTest.kt
GooseiOSTests/FoodDayNutrientTests.swift
Packages/NoopCoreJNI/Tests/NoopCoreTests/FoodEnergySessionTests.swift
android/app/src/test/java/com/noop/ui/BehavioursRouteScrollTest.kt
android/app/src/test/java/com/noop/ui/goose/FoodEnergyBindingTest.kt
android/app/src/test/java/com/noop/ui/presenter/RrInitialWindowTest.kt
GooseiOSTests/FoodEnergyElapsedTests.swift
Packages/StrandCore/Tests/StrandCoreTests/ElapsedEnergyTests.swift
android/app/src/test/java/com/noop/ui/goose/FoodElapsedProjectionTest.kt
android/app/src/test/java/com/noop/ui/goose/FoodGoalSourceTest.kt
GooseiOSTests/FoodWeekNavigationTests.swift
GooseiOSUITests/GooseFoodWeekUITests.swift
android/app/src/test/java/com/noop/ui/goose/FoodWeekNavigationTest.kt
Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreFoodQualityTests.swift
android/app/src/test/java/com/noop/ui/FoodWeekBackTest.kt
GooseiOS/Transport/MGECGRecordingOwner.swift
GooseiOSTests/BloodMarkerLimitTests.swift
GooseiOSTests/ECGRecordingOwnerTests.swift
GooseiOSUITests/MarkerAndECGUITests.swift
GooseiOSUITests/MeasurementIdentityUITests.swift
GooseiOSUITests/TimelineNavigationUITests.swift
Packages/GooseAppState/Sources/GooseAppState/GooseCore+MarkersAndECG.swift
Packages/GooseAppState/Sources/GooseAppState/GooseCore+MetricHistory.swift
Packages/GooseAppState/Sources/GooseAppState/GooseCore+Timeline.swift
Packages/GooseAppState/Sources/GooseAppState/GooseCore+Trends.swift
Packages/GooseAppState/Sources/GooseAppState/GooseCore+Vitals.swift
Packages/GoosePresentation/Sources/GooseScreens/AlignedNightsPage.swift
Packages/GoosePresentation/Sources/GooseScreens/BreathePage.swift
Packages/GoosePresentation/Sources/GooseScreens/DeltasPage.swift
Packages/GoosePresentation/Sources/GooseScreens/DoseWeekPage.swift
Packages/GoosePresentation/Sources/GooseScreens/ECGArchivePage.swift
Packages/GoosePresentation/Sources/GooseScreens/ECGCapturePage.swift
Packages/GoosePresentation/Sources/GooseScreens/ECGDetailPage.swift
Packages/GoosePresentation/Sources/GooseScreens/HealthspanPage.swift
Packages/GoosePresentation/Sources/GooseScreens/LatestCaffeineSheet.swift
Packages/GoosePresentation/Sources/GooseScreens/LevelsPage.swift
Packages/GoosePresentation/Sources/GooseScreens/LiveHRPage.swift
Packages/GoosePresentation/Sources/GooseScreens/MarkerLibrary.swift
Packages/GoosePresentation/Sources/GooseScreens/MetricPage.swift
Packages/GoosePresentation/Sources/GooseScreens/MonitorPage.swift
Packages/GoosePresentation/Sources/GooseScreens/RRControls.swift
Packages/GoosePresentation/Sources/GooseScreens/RRPage.swift
Packages/GoosePresentation/Sources/GooseScreens/RegimePage.swift
Packages/GoosePresentation/Sources/GooseScreens/StressPage.swift
Packages/GoosePresentation/Sources/GooseScreens/TimelinePage.swift
Packages/GoosePresentation/Sources/GooseScreens/TrendsPage.swift
Packages/Sources/GooseCore/GooseCore+MarkersAndECG.swift
Packages/Sources/GooseCore/GooseCore+MetricHistory.swift
Packages/Sources/GooseCore/GooseCore+Timeline.swift
Packages/Sources/GooseCore/GooseCore+Trends.swift
Packages/Sources/GooseCore/GooseCore+Vitals.swift
android/app/src/androidTest/java/com/noop/MarkerAndECGIT.kt
android/app/src/androidTest/java/com/noop/MeasurementIdentityIT.kt
android/app/src/androidTest/java/com/noop/TimelineNavigationIT.kt
android/app/src/main/java/com/noop/ui/biohack/MarkerLibraryRoute.kt
android/app/src/main/java/com/noop/ui/device/ECGArchiveRoute.kt
android/app/src/test/java/com/noop/prefs/StressBaselinePreferenceTest.kt
android/app/src/test/java/com/noop/ui/biohack/BloodMarkerLimitTest.kt
android/app/src/test/java/com/noop/ui/recovery/MonitorOxygenSourceTest.kt
android/app/src/test/java/com/noop/ui/trends/TrendsChangesSourceTest.kt
android/core-bridge/src/main/kotlin/com/noop/corebridge/MarkersAndECGAdapter.kt
android/core-bridge/src/main/kotlin/com/noop/corebridge/MetricHistoryAdapter.kt
android/core-bridge/src/main/kotlin/com/noop/corebridge/TimelineAdapter.kt
android/core-bridge/src/main/kotlin/com/noop/corebridge/TrendsAdapter.kt
android/core-bridge/src/main/kotlin/com/noop/corebridge/VitalsAdapter.kt
android/ui/src/main/kotlin/com/noop/ui/AlignedNightsPage.kt
android/ui/src/main/kotlin/com/noop/ui/BreathePage.kt
android/ui/src/main/kotlin/com/noop/ui/DayClockPage.kt
android/ui/src/main/kotlin/com/noop/ui/DeltasPage.kt
android/ui/src/main/kotlin/com/noop/ui/DoseWeekPage.kt
android/ui/src/main/kotlin/com/noop/ui/ECGArchivePage.kt
android/ui/src/main/kotlin/com/noop/ui/ECGCapturePage.kt
android/ui/src/main/kotlin/com/noop/ui/ECGDetailPage.kt
android/ui/src/main/kotlin/com/noop/ui/HealthspanPage.kt
android/ui/src/main/kotlin/com/noop/ui/LatestCaffeineSheet.kt
android/ui/src/main/kotlin/com/noop/ui/LevelsPage.kt
android/ui/src/main/kotlin/com/noop/ui/LiveHRPage.kt
android/ui/src/main/kotlin/com/noop/ui/MarkerLibrary.kt
android/ui/src/main/kotlin/com/noop/ui/MetricPage.kt
android/ui/src/main/kotlin/com/noop/ui/MonitorPage.kt
android/ui/src/main/kotlin/com/noop/ui/RRControls.kt
android/ui/src/main/kotlin/com/noop/ui/RRPage.kt
android/ui/src/main/kotlin/com/noop/ui/RegimePage.kt
android/ui/src/main/kotlin/com/noop/ui/StressPage.kt
android/ui/src/main/kotlin/com/noop/ui/TimelinePage.kt
android/ui/src/main/kotlin/com/noop/ui/TrendsPage.kt
android/app/src/main/java/com/noop/ui/recovery/MonitorVitals.kt
android/app/src/test/java/com/noop/ui/ViewModelStoreRuleTest.kt
android/app/src/test/java/com/noop/ui/recovery/MonitorVitalsTest.kt
android/app/src/test/java/com/noop/ui/recovery/VitalsPageTest.kt
android/app/src/test/java/com/noop/ui/trends/TrendsChangesSheetTest.kt
GooseiOS/App/SetupBindings.swift
GooseiOS/App/WidgetsBindings.swift
GooseiOSShared/WidgetContent.swift
GooseiOSUITests/ColdRouteRecoveryUITests.swift
Packages/GooseAppState/Sources/GooseAppState/GooseCore+DataAndRecovery.swift
Packages/GooseAppState/Sources/GooseAppState/GooseCore+Diagnostics.swift
Packages/GooseAppState/Sources/GooseAppState/GooseCore+Setup.swift
Packages/GooseAppState/Sources/GooseAppState/GooseCore+Widgets.swift
Packages/GoosePresentation/Sources/GooseScreenInterfaces/SetupContracts.swift
Packages/GoosePresentation/Sources/GooseScreenInterfaces/WidgetsContracts.swift
Packages/GoosePresentation/Sources/GooseScreens/BackupPage.swift
Packages/GoosePresentation/Sources/GooseScreens/BluetoothSafetyPage.swift
Packages/GoosePresentation/Sources/GooseScreens/DiagnosticsPage.swift
Packages/GoosePresentation/Sources/GooseScreens/HealthPrivacyPage.swift
Packages/GoosePresentation/Sources/GooseScreens/LockedPage.swift
Packages/GoosePresentation/Sources/GooseScreens/MotionPage.swift
Packages/GoosePresentation/Sources/GooseScreens/RestartPage.swift
Packages/GoosePresentation/Sources/GooseScreens/SafeModePage.swift
Packages/GoosePresentation/Sources/GooseScreens/SetupPage.swift
Packages/GoosePresentation/Sources/GooseScreens/SourcesPage.swift
Packages/GoosePresentation/Sources/GooseScreens/TermsPage.swift
Packages/GoosePresentation/Sources/GooseScreens/UpdatePage.swift
Packages/Sources/GooseCore/GooseCore+DataAndRecovery.swift
Packages/Sources/GooseCore/GooseCore+Diagnostics.swift
Packages/Sources/GooseCore/GooseCore+Setup.swift
Packages/Sources/GooseCore/GooseCore+Widgets.swift
android/app/src/androidTest/java/com/noop/ColdRouteRecoveryIT.kt
android/app/src/main/java/com/noop/LiveAccess.kt
android/app/src/main/java/com/noop/notif/UndoNoticeDelivery.kt
android/app/src/main/java/com/noop/ui/LaunchViewModel.kt
android/app/src/test/java/com/noop/LiveAccessTest.kt
android/app/src/test/java/com/noop/SourceWriterAdmissionTest.kt
android/app/src/test/java/com/noop/biohack/JournalRestoreSessionTest.kt
android/app/src/test/java/com/noop/widget/WidgetLaunchShadow.kt
android/core-bridge/src/main/kotlin/com/noop/corebridge/DataAndRecoveryAdapter.kt
android/core-bridge/src/main/kotlin/com/noop/corebridge/DiagnosticsAdapter.kt
android/core-bridge/src/main/kotlin/com/noop/corebridge/SetupAdapter.kt
android/core-bridge/src/main/kotlin/com/noop/corebridge/WidgetsAdapter.kt
android/design/src/main/kotlin/com/noop/design/WidgetRenderer.kt
android/readmodel/src/main/kotlin/com/noop/readmodel/SetupContracts.kt
android/readmodel/src/main/kotlin/com/noop/readmodel/WidgetsContracts.kt
android/ui/src/main/kotlin/com/noop/ui/BackupPage.kt
android/ui/src/main/kotlin/com/noop/ui/BluetoothSafetyPage.kt
android/ui/src/main/kotlin/com/noop/ui/CrashRecoveryPage.kt
android/ui/src/main/kotlin/com/noop/ui/DiagnosticsPage.kt
android/ui/src/main/kotlin/com/noop/ui/HealthPrivacyPage.kt
android/ui/src/main/kotlin/com/noop/ui/LockedPage.kt
android/ui/src/main/kotlin/com/noop/ui/MotionPage.kt
android/ui/src/main/kotlin/com/noop/ui/RestartPage.kt
android/ui/src/main/kotlin/com/noop/ui/SafeModePage.kt
android/ui/src/main/kotlin/com/noop/ui/SetupPage.kt
android/ui/src/main/kotlin/com/noop/ui/SourcesPage.kt
android/ui/src/main/kotlin/com/noop/ui/TermsPage.kt
android/ui/src/main/kotlin/com/noop/ui/UpdatePage.kt
Packages/NoopCoreJNI/Tests/NoopCoreTests/JournalAgeTests.swift
GooseiOSTests/BloodworkCsvImportContractTests.swift
GooseiOSTests/GooseDoseWidgetContrastTests.swift
GooseiOSTests/GooseDoseWidgetRouteTests.swift
GooseiOSTests/VialFormConfirmationTests.swift
GooseiOSTests/VialPrecisionTests.swift
GooseiOSTests/WordedDoseJournalAndEditTests.swift
GooseiOSUITests/DoseDetailWidgetDraftUITests.swift
GooseiOSUITests/GooseDoseWidgetRouteUITests.swift
GooseiOSUITests/VialEditorRoutesUITests.swift
Packages/GooseAppState/Tests/GooseAppStateTests/WordedDoseRecordProjectionTests.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/DoseRouteOriginTests.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/VialConfirmationTests.swift
Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreCaptureStoreBoundaryTests.swift
Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreFoodPortionTests.swift
Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreStorePortWriteBoundaryTests.swift
Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreVialConfirmationTests.swift
Packages/NoopCoreJNI/Tests/NoopCoreTests/DoseRouteUpdateAndProjectionTests.swift
Packages/NoopCoreJNI/Tests/NoopCoreTests/WordedDoseCoreProjectionTests.swift
Packages/WhoopStore/Sources/WhoopStore/CaptureTransactions.swift
Packages/WhoopStore/Sources/WhoopStore/LabMarkerCsvStore.swift
Packages/WhoopStore/Sources/WhoopStore/StorePortTransactions.swift
Packages/WhoopStore/Sources/WhoopStore/StoreSnapshots.swift
Packages/WhoopStore/Sources/WhoopStore/StoreTransactions.swift
Packages/WhoopStore/Tests/WhoopStoreTests/CaptureTransactionIsolationTests.swift
Packages/WhoopStore/Tests/WhoopStoreTests/LabMarkerCsvStoreTests.swift
Packages/WhoopStore/Tests/WhoopStoreTests/SleepOverrideIdentityTransferTests.swift
Packages/WhoopStore/Tests/WhoopStoreTests/StorePortTransactionIsolationTests.swift
Packages/WhoopStore/Tests/WhoopStoreTests/StoreTransactionIsolationTests.swift
android/app/src/androidTest/java/com/noop/ui/presenter/VialConfirmationIT.kt
android/app/src/main/java/com/noop/ble/SerialCaptureHandoff.kt
android/app/src/main/java/com/noop/data/mg/ClaspJournalQueue.kt
android/app/src/test/java/com/noop/biohack/BloodworkImportOutcomeTest.kt
android/app/src/test/java/com/noop/biohack/DoseRouteOriginTest.kt
android/app/src/test/java/com/noop/ble/DeviceQueueErasureTest.kt
android/app/src/test/java/com/noop/ble/SerialCaptureRecoveryTest.kt
android/app/src/test/java/com/noop/data/mg/ClaspJournalQueueTest.kt
android/app/src/test/java/com/noop/ingest/HealthConnectExerciseOffsetTest.kt
android/app/src/test/java/com/noop/ui/DeviceErasureTest.kt
android/app/src/test/java/com/noop/ui/biohack/BloodworkDrawHistoryTest.kt
android/app/src/test/java/com/noop/ui/biohack/ScheduledDoseTimeTest.kt
android/app/src/test/java/com/noop/ui/biohack/VialPrecisionTest.kt
android/app/src/test/java/com/noop/ui/designsystem/GooseConfirmModalTest.kt
android/app/src/test/java/com/noop/widget/DietPlanWidgetLinkTest.kt
android/app/src/test/java/com/noop/widget/WidgetLinkDeliveryTest.kt
android/app/src/test/java/com/noop/ui/MainActivityWidgetLaunchTest.kt
android/app/src/main/res/layout/doses_widget_preview.xml
android/app/src/androidTest/java/com/noop/core/CoreShadowHostResourcesTest.kt
Packages/WhoopStore/Tests/WhoopStoreTests/PreparedImportAnalysisTests.swift
android/app/src/test/java/com/noop/ui/biohack/WordedDoseReadoutTest.kt
android/app/src/test/java/com/noop/ui/journal/WordedDoseRepeatTest.kt
android/app/src/androidTest/java/com/noop/ui/biohack/WordedDoseReplacementIT.kt
android/app/src/test/java/com/noop/ui/biohack/WordedDoseReplacementTest.kt
android/app/src/test/java/com/noop/ui/journal/JournalRepeatRefreshTest.kt
Packages/WhoopStore/Tests/WhoopStoreTests/DeviceUndoTests.swift
GooseiOSTests/PlainStrapHandoffTests.swift
android/app/src/test/java/com/noop/ble/LiveWaitingSyncTest.kt
GooseiOSShared/GooseJournalContainerMarker.swift
GooseiOSShared/GooseNotificationReconciler.swift
GooseiOSUITests/GooseDoseCalendarUITests.swift
Packages/GooseAppState/Tests/GooseAppStateTests/SampleSleepTests.swift
Packages/GooseBiohack/Tests/GooseBiohackTests/TrialVerdictWriteTests.swift
Packages/NoopCoreJNI/Tests/NoopCoreTests/DoorBundleAdherenceTests.swift
android/app/src/androidTest/java/com/noop/ui/TrialAnswerIT.kt
android/app/src/androidTest/java/com/noop/ui/biohack/StackRouteConfirmationIT.kt
android/app/src/androidTest/java/com/noop/ui/presenter/ProgramCalendarNavigationIT.kt
android/app/src/androidTest/java/com/noop/ui/presenter/SampleCalendarIT.kt
android/app/src/androidTest/java/com/noop/ui/presenter/SampleVialDetailIT.kt
android/app/src/main/java/com/noop/ble/offload/NotifyChannel.kt
android/app/src/main/java/com/noop/ui/WorkoutHeartInbox.kt
android/app/src/test/java/com/noop/ui/FoodEnergyWindowTest.kt
android/app/src/test/java/com/noop/ui/TrialPhaseGateTest.kt
android/app/src/test/java/com/noop/ui/WorkoutHeartHandoffTest.kt
android/app/src/test/java/com/noop/ui/biohack/BloodMarkerHeaderTest.kt
android/app/src/test/java/com/noop/ui/biohack/CalendarReadFailureTest.kt
android/app/src/test/java/com/noop/ui/biohack/DoseDetailDayTest.kt
android/app/src/test/java/com/noop/ui/biohack/DoseFoldHistoryTest.kt
android/app/src/test/java/com/noop/ui/biohack/DoseHistoryNavigationTest.kt
android/app/src/test/java/com/noop/ui/device/EcgDiagnosticsMotionWearerCopyAndLayoutTest.kt
android/app/src/test/java/com/noop/ui/goose/DietPlanWeighInTest.kt
android/app/src/test/java/com/noop/ui/goose/DietQualityIdentityTest.kt
android/app/src/test/java/com/noop/ui/goose/FoodEnergyHistoryTest.kt
android/app/src/test/java/com/noop/ui/goose/MetricHistoryAccessTest.kt
android/app/src/test/java/com/noop/ui/goose/MetricHistoryNavigationTest.kt
android/app/src/test/java/com/noop/ui/goose/QuickNoteReviewTest.kt
android/app/src/test/java/com/noop/ui/goose/RrLayoutTest.kt
android/app/src/test/java/com/noop/ui/nutrition/MealEditActionsTest.kt
android/app/src/test/java/com/noop/ui/nutrition/QuickNoteActionsTest.kt
android/app/src/test/java/com/noop/ui/presenter/SampleBloodMarkersTest.kt
android/app/src/test/java/com/noop/ui/recovery/RestModeSessionClockTest.kt
android/app/src/test/java/com/noop/ui/sleep/SleepEditorAdmissionTest.kt
android/app/src/test/java/com/noop/ui/trends/TrendsDeltasAccessTest.kt
android/app/src/test/java/com/noop/widget/DoseFormWidgetHoldTest.kt
android/biohack-core/src/test/kotlin/com/noop/biohack/format/DoseFoldTimeTest.kt
android/ble-native/src/test/java/com/noop/core/HistoryAdmissionOriginTest.kt
android/core-bridge/src/main/kotlin/com/noop/corebridge/TrialJsonCodec.kt
```

`android/app/src/test/java/com/noop/ble/SyntheticStrap.kt` (with `SyntheticStrapGattOps.kt`, the fake `GattOps` that connects it to the client) is a Kotlin re-expression, not an import, of scenarios in the simulated strap at `third_party/whoop-rs-sim/src/sim.rs` (whoop-rs commit 36e5be95e67e4f9eb78a1af062ee3fa26bdd8221, Apache-2.0; licence and NOTICE kept in `third_party/whoop-rs-sim/`). Taken from it: the xorshift64 noise (`Noise`), the resting-rate swing (`heart_rate`), and the R-R spread of +-25 ms around 60000/bpm (`realtime_hr_frame`). Taken from `docs/donor-facts.md`: F10 (CLIENT_HELLO), F15 (2A37 needs no bond), F18 (MG R-R in milliseconds).

## Manifest

Format: `<git blob sha1>  <path relative to noop-android/, identical to the donor path>`.

```manifest
2677f4817734abdf2d0eada272ad10395659f6dc  ATTRIBUTION.md
0e22e11b08d88580b04393283947ef250f6efd13  DISCLAIMER.md
abb6d913f4667199ebb9e908063debc5393a0735  LICENSE
71bbf4cca61789449b056d1d63e47c5b5094ae9a  NOTICE
37f173cd93725f329c7e3be92497c1e22b933566  Packages/NoopCoreJNI/Sources/CJNI/cjni.c
fd9b6d2f52c5c95c3efc0aaaf3e2b65053ff9a95  Packages/NoopCoreJNI/Sources/CJNI/include/cjni.h
e2af8314966c2ebf18d5f10b6a3b50c42af810e8  Packages/NoopCoreJNI/Sources/NoopCore/Bridge.swift
b3ed7a91f5443da1ccacb0c40ffa3638e9a42d80  Packages/NoopCoreJNI/Sources/NoopCore/CoreActivity.swift
8ba0bc73abde2272fbd5bff17cf555275e8aed99  Packages/NoopCoreJNI/Sources/NoopCore/CoreCall.swift
f11a11209cd8851552d26672323e0f4b7d87b726  Packages/NoopCoreJNI/Sources/NoopCore/CoreDefaults.swift
02cb3bf8a414da2c04d8d1ecf22fd18dd1fcb584  Packages/NoopCoreJNI/Sources/NoopCore/CoreDonation.swift
30808519c1141b9f67e98263ac3f7a43c11b8f8e  Packages/NoopCoreJNI/Sources/NoopCore/CoreFood.swift
143e844cf6f1ee2b4af077415979c61a7a8dd66e  Packages/NoopCoreJNI/Sources/NoopCore/CoreImport.swift
1130a2fd42fea2eba9afe3f4bdc66a85aeffac18  Packages/NoopCoreJNI/Sources/NoopCore/CoreMath.swift
90fa5fcc5059fa3f864ec32653f04d3dbffcd308  Packages/NoopCoreJNI/Sources/NoopCore/CorePrefs.swift
abcb72eb6d4ae39e8e68f1cbb7c427c18e49070b  Packages/NoopCoreJNI/Sources/NoopCore/CoreProject.swift
3cacc312e84dc5dbe53ceea8255df9e2a8d5d725  Packages/NoopCoreJNI/Sources/NoopCore/CoreRouteExport.swift
0fccf84ac809ade338cf8f410958b87d2c786506  Packages/NoopCoreJNI/Sources/NoopCore/CoreUserInputs.swift
4e73a23e52c521d60f5340652826ab3e307c3c1c  Packages/NoopCoreJNI/Sources/NoopCore/JNIExports.swift
8660814d19072d1c1d94fab06f96f566b6b0157d  Packages/NoopCoreJNI/Sources/NoopCore/ShadowSession.swift
db524c331655714c7ddb20cb0abff47f3dde3699  Packages/NoopCoreJNI/Tests/NoopCoreTests/BackupFixtureTests.swift
e1193dd015401c91fb63070367427fd983fab6be  Packages/NoopCoreJNI/Tests/NoopCoreTests/BridgeTests.swift
eb837578f11233fab7007871572f1fe92bbfb258  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreAgeLessTests.swift
5db85cb0bbfcade58febf6b12511cc3a7202cc15  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreBackupTests.swift
6558ded2d85e76e6f50c0a539ddcc191e478a747  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreBodyTests.swift
549f229302630ff870171cb9986fee291db80d60  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreCycleTests.swift
05af59f068b789b35a15b981597793534b133f5c  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreDeviceDataTests.swift
3b6934ab35f7c3ce2adecf404a3be6ca4f3d9bf9  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreDietAdviceTests.swift
5148c6423276e90d10dd032bfd497114d7714ae0  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreDietProgressTests.swift
4457582482112f7ecdee2d29d87a0968d33c9cdb  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreEcgTests.swift
4a66e9ec7bf407989befee52c8d8f9630d58d9eb  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreEnergyDetailTests.swift
b9c72e651e4f841328e27e7d26f694d288201d56  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreEnergyPlanTests.swift
a0f98ba3bb4518c9be8f4463c0a8e3a15621619a  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreFirstRunTests.swift
0f1e318e292d0d3a369ab5bf478d243dcca65d50  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreGoalBackupTests.swift
8d56d10086c5359dda03ee7a418a1ea1eee72aba  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreInputLanesTests.swift
a0c0fc2ad0a576906b8047f714a9fcb84915269a  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreLiveEffortTests.swift
5ae0c83e0665456cfdcce36c28f938d13f7e4451  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreLocalizationTests.swift
b5f3107239a97684d334f2f0210412b09b964baf  Packages/NoopCoreJNI/Tests/NoopCoreTests/CorePrefsTests.swift
85d4b7ae5841e1b5e596e5ee25092b824f8d76d6  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreReadTests.swift
25720d6a1df882af8d18431d531a6e5281d329ef  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreSkinTempBackfillTests.swift
d18b6102a0f511bba5c964b246b2dcb3a3267b2c  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreSleepDebtTests.swift
a7c43ccf09270ca114ed72368d4aa4c25e5960b8  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreStrapChoiceTests.swift
b305736e6b7aa3709c7656e1850b09378854b859  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreStressTests.swift
409e9170d795847b7b8ce4d9740f09e874007f29  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreUserInputsTests.swift
4da2a653101d18659090dd2d47ab103c499f4a82  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreWhoopMergeTests.swift
e2cdffa2dd9fa69ba6f3bf7ce2e7cd5ae86314df  Packages/NoopCoreJNI/Tests/NoopCoreTests/DriverUsualRangeTests.swift
5d9b52bdf1174a744a072bdeecee0bd1f969ffe5  Packages/NoopCoreJNI/Tests/NoopCoreTests/EnergyUsualDayTests.swift
e0a552ef59c989614f76196525ffdad17b9c1a47  Packages/NoopCoreJNI/Tests/NoopCoreTests/Fixtures/android-v1.noopbak
395b1914361ad8f685fbfa1704d4ef0cd759b297  Packages/NoopCoreJNI/Tests/NoopCoreTests/Fixtures/apple-v1.noopbak
9e8e20c668e1bf819a163a4f685f35c2a5ad1c4d  Packages/NoopCoreJNI/Tests/NoopCoreTests/GoalPreferenceImageTests.swift
489c18c174012cf65880905cd3fce8b5c5c2e0d8  Packages/NoopCoreJNI/Tests/NoopCoreTests/HealthConnectWorkoutFillTests.swift
50a1fd828e5334a56c737bbb0f6a74aade46f566  Packages/NoopCoreJNI/Tests/NoopCoreTests/MeasureTileReadingTests.swift
5e321db520d76329ae0c6c7c96c0bb1cb6863a67  Packages/NoopCoreJNI/Tests/NoopCoreTests/MetricDetailInsightsTests.swift
67f9782a912e0e02d283c6edf6feffb0802374e0  Packages/NoopCoreJNI/Tests/NoopCoreTests/RealDataLabPassTests.swift
1c5058bcef63e0ce2524d53204a4cd9c78f1bad7  Packages/NoopCoreJNI/Tests/NoopCoreTests/ShadowSessionTests.swift
fd559f8d7ebcc3b6fe4c77adf6ff47690b9ba2ac  Packages/NoopLocalAccess/Package.resolved
6ab2810d4f72e03ac5851390a635c3255c0d36fa  Packages/NoopLocalAccess/Package.swift
82fef2efc70f8832c47e0e83fc03a7f7329d3204  Packages/NoopLocalAccess/README.md
dd4cdc32cd6ba97c0ae3a09f50c1dd467c7236c7  Packages/NoopLocalAccess/Sources/NoopLocalAccessCore/CLIQuery.swift
70f5e9ebb35d256391ff6d05624e3b7320111682  Packages/NoopLocalAccess/Sources/NoopLocalAccessCore/JSONValue.swift
8f5120a6e1ce76482782c73f7ab7559919b207f4  Packages/NoopLocalAccess/Sources/NoopLocalAccessCore/LocalAccessCore.swift
32bd04a42e1fae064c4d4cd6d96e483e6016661e  Packages/NoopLocalAccess/Sources/NoopLocalAccessCore/MCPServer.swift
27db7d8c35d80b850f1bb1a5f8a7e17e6bde96e6  Packages/NoopLocalAccess/Sources/NoopLocalAccessCore/ToolDispatcher.swift
24c4cec6daab3a484e9fffd71310a0a699e4976d  Packages/NoopLocalAccess/Sources/noop-local-access/main.swift
8483d56e17b0ef13b0d5cb4e55e67d4b0ae9077e  Packages/NoopLocalAccess/Tests/NoopLocalAccessCoreTests/CLIQueryTests.swift
2d3fff6b87bc2a64659a7c2c1481cdde4bc43356  Packages/NoopLocalAccess/Tests/NoopLocalAccessCoreTests/DatabasePathResolverTests.swift
cfb0d9d14a920d2728ef2f30cdbab43086b4e547  Packages/NoopLocalAccess/Tests/NoopLocalAccessCoreTests/MCPServerTests.swift
eb0984b6eb6d18f3d29183e9be140525476c531d  Packages/NoopLocalAccess/Tests/NoopLocalAccessCoreTests/ReadonlyNoopStoreTests.swift
c87602d081e89f073c155dde2a4ed69bd5d93e6e  Packages/NoopLocalAccess/Tests/NoopLocalAccessCoreTests/TemporaryDatabase.swift
da3e52787ccd2dbf1c1c19849bd14f83825298ce  Packages/StrandAnalytics/Sources/StrandAnalytics/ActivityCandidates.swift
cda24444f30a58380bc9d9a9e1582a5926077cb0  Packages/StrandAnalytics/Sources/StrandAnalytics/ActivityCostEngine.swift
741e1ff0876d639e3262eca8f74b2b8a7712ec03  Packages/StrandAnalytics/Sources/StrandAnalytics/ActivityDetectionScore.swift
cf49ad912a09227ba2bceb9db56208805a4f5cad  Packages/StrandAnalytics/Sources/StrandAnalytics/ActivityHeatmap.swift
d7666b6af64509f8a6779e7a11cd4e78292476c9  Packages/StrandAnalytics/Sources/StrandAnalytics/ActivityMETCatalog.swift
c2c5aa7c02d5a998005f92e49d29944eda955394  Packages/StrandAnalytics/Sources/StrandAnalytics/ActivityShapeEngine.swift
a8300d66d37f8f3feca5a782b3c940364e016bd7  Packages/StrandAnalytics/Sources/StrandAnalytics/AdaptiveExpenditureEngine.swift
085e8a16ed3288e04008e4ab4931a7f4dacfca0a  Packages/StrandAnalytics/Sources/StrandAnalytics/AlarmReadback.swift
8dbfe92fbd6a6c16e82f2e71eab3ae5394c31494  Packages/StrandAnalytics/Sources/StrandAnalytics/AnalysisPhaseTally.swift
caabf8685214461047bdbaaaae3c206c09404646  Packages/StrandAnalytics/Sources/StrandAnalytics/AnalyticsEngine.swift
2d563eea12f9f44e76b866af14a4d4b26e5ef1fe  Packages/StrandAnalytics/Sources/StrandAnalytics/AnalyticsMemo.swift
8a168f4bb7b917a3064c56edeb9f9affcaca2952  Packages/StrandAnalytics/Sources/StrandAnalytics/AnalyzeRecentDayCache.swift
3566d26ad4c449552fd6cca410def906fd098c40  Packages/StrandAnalytics/Sources/StrandAnalytics/AutoWorkoutDetector+Trace.swift
9e29561a8b6379317dd613f758393d08f999c775  Packages/StrandAnalytics/Sources/StrandAnalytics/AutoWorkoutDetector.swift
19191e1c710743a09fd97c223e86b2b45b3c08c3  Packages/StrandAnalytics/Sources/StrandAnalytics/BarometricElevation.swift
9f6420b42da3a6e47568c499ea07e7ab8a5921ab  Packages/StrandAnalytics/Sources/StrandAnalytics/BasalFormula.swift
92b1639e5286549befbbc34911520324c4e0966b  Packages/StrandAnalytics/Sources/StrandAnalytics/Baselines+Trace.swift
c2444147ec339b456318c2c20247b6bb60a8cda7  Packages/StrandAnalytics/Sources/StrandAnalytics/Baselines.swift
71bbe209d90e30b5d3b0e1819387b99a94fe76aa  Packages/StrandAnalytics/Sources/StrandAnalytics/BatteryEstimator.swift
4747210a60d9c7e61759b065bee0fba9b2b4adb4  Packages/StrandAnalytics/Sources/StrandAnalytics/BehaviorInsights.swift
d2abe27b5cc21b4aa51c1daae7debfe5061a355e  Packages/StrandAnalytics/Sources/StrandAnalytics/BodyMetrics.swift
60ba1e567d7320f5d4983cfb315eefab928389fa  Packages/StrandAnalytics/Sources/StrandAnalytics/BodyweightTimeline.swift
c85da91c73f5455f04c54d818575c9b9abf670fc  Packages/StrandAnalytics/Sources/StrandAnalytics/BreathPacer.swift
055e18cf41a7d1ec46341d9a81122c64c4e04950  Packages/StrandAnalytics/Sources/StrandAnalytics/BreathProtocol.swift
8bec4b988aac4d978dfbc9bde5e5ad6bd813612e  Packages/StrandAnalytics/Sources/StrandAnalytics/BreathProtocolCatalog.swift
79b137428b33d9c37c0c10a65529e7562e85fb97  Packages/StrandAnalytics/Sources/StrandAnalytics/CaptureAccumulator.swift
3011c0a3c5cecb5ef43f91f10148879bee62774f  Packages/StrandAnalytics/Sources/StrandAnalytics/CaptureCompleteness.swift
d9a584a2a8efb8333360a0730f585b94568ed5eb  Packages/StrandAnalytics/Sources/StrandAnalytics/CardioEvidence.swift
1d866f3b5156d7bb972d4470dfbca3c48a4352cc  Packages/StrandAnalytics/Sources/StrandAnalytics/CardioFitness.swift
495733e79083660cdd0da7cebea002ae4d8c3fab  Packages/StrandAnalytics/Sources/StrandAnalytics/CardioLoadReadout.swift
a85b58ceb5da6e80d8a7bf3b05673ae25f5ec8d3  Packages/StrandAnalytics/Sources/StrandAnalytics/CardioSession.swift
ec492a36d53feab0ee644fa10aa419ed14030694  Packages/StrandAnalytics/Sources/StrandAnalytics/ChargeBaselines.swift
5d8934308e36658cf2d35018cb87556cce3673a3  Packages/StrandAnalytics/Sources/StrandAnalytics/ChargeDrivers.swift
74ee2a9406079f072ded37e125355b7fcea074e6  Packages/StrandAnalytics/Sources/StrandAnalytics/CircadianEngine.swift
a1ad8a834a46ebdc788561a18a13fecdf44d9b1d  Packages/StrandAnalytics/Sources/StrandAnalytics/CircadianTrace.swift
6c5380b685f5b47b533cf810b530143d4496079c  Packages/StrandAnalytics/Sources/StrandAnalytics/CircumferenceProgress.swift
f63ef1f94fc15be11a5bbe30669d99bbd5cdbcab  Packages/StrandAnalytics/Sources/StrandAnalytics/ClockFormat.swift
bb6f20a6242b69ea762d2f1dadf24ef7b851d432  Packages/StrandAnalytics/Sources/StrandAnalytics/CoachSuggestions.swift
45c845114b1d2e0e706e330559e50b1da69b502c  Packages/StrandAnalytics/Sources/StrandAnalytics/ComparisonEngine.swift
7580f6085b6a62c2aa8ae03dbf06073ee33159de  Packages/StrandAnalytics/Sources/StrandAnalytics/ConnectionReadout.swift
d4a7a1badd1493da83363e4092b4df75ec70809d  Packages/StrandAnalytics/Sources/StrandAnalytics/CorrelationEngine.swift
422de12f13220fcb5ce603c56109f2b096d704e6  Packages/StrandAnalytics/Sources/StrandAnalytics/CosinorAgeEngine.swift
de359ca49d602b3bbbb7cd53ab5550e6f5d8f247  Packages/StrandAnalytics/Sources/StrandAnalytics/CyclePhaseEngine.swift
a4961ba0644b7a0baac4af7baa4457082d654803  Packages/StrandAnalytics/Sources/StrandAnalytics/CycleTrainingPattern.swift
1b64b48336922a97f8c55e9c7d1f51e87ec99233  Packages/StrandAnalytics/Sources/StrandAnalytics/DayOwnerResolver.swift
f41cd233763ca20ca9dcdec3090726ec98553978  Packages/StrandAnalytics/Sources/StrandAnalytics/DaytimeBaselines.swift
66e54a86810a05a0a3fe61bd30848b87f3291d94  Packages/StrandAnalytics/Sources/StrandAnalytics/DaytimeStress.swift
2875b24d4ffec0994c9a3e4a0c8c7175784f1b01  Packages/StrandAnalytics/Sources/StrandAnalytics/DisplayTrace.swift
19e4a362ce068f26ec88c318edf84efb76b9bf12  Packages/StrandAnalytics/Sources/StrandAnalytics/DoseResponseEngine.swift
7bddc12018fabbb1858e202524976cfc3cbb494f  Packages/StrandAnalytics/Sources/StrandAnalytics/DoseResponsePriors.swift
b958ad898236feb9873d519c3949bbd379a8ba84  Packages/StrandAnalytics/Sources/StrandAnalytics/EcgAnalysis.swift
f9bc81216763a71aca78150bcc164346a293db0f  Packages/StrandAnalytics/Sources/StrandAnalytics/EffectRanker.swift
5ac164f7105a6863e8cbccb14976121983d01e3e  Packages/StrandAnalytics/Sources/StrandAnalytics/EffortFeasibility.swift
ebffc39ae644031e01dc48708fd04c810aabbd5f  Packages/StrandAnalytics/Sources/StrandAnalytics/ElevationProfile.swift
5ccbf3deb46accdcf8253e5f287a0f88240c635e  Packages/StrandAnalytics/Sources/StrandAnalytics/EnergyBurnRate.swift
78bbc1f572cf22c21bb8062d03518240ffb7ee32  Packages/StrandAnalytics/Sources/StrandAnalytics/EnergyCalibrationEngine.swift
10a8437802a62c4449d932e875027a81a2e72737  Packages/StrandAnalytics/Sources/StrandAnalytics/EnergyEngine.swift
5eba6a317a2810b29897ac985645360617b1279d  Packages/StrandAnalytics/Sources/StrandAnalytics/EnergyPlanning.swift
806435d2b5a7262070286e2eb89043a386dd441e  Packages/StrandAnalytics/Sources/StrandAnalytics/EnergyValidation.swift
9486a0d05a463d3e4afa3347bbbe582ea175ff7d  Packages/StrandAnalytics/Sources/StrandAnalytics/ExerciseVO2max.swift
53e86ba135d62feb5610f0a1ab06544f78a0448e  Packages/StrandAnalytics/Sources/StrandAnalytics/FertileWindow.swift
4ec861ba529c080d413ce68d89bb47c585d4e389  Packages/StrandAnalytics/Sources/StrandAnalytics/FitnessAgeEngine.swift
906ce563c90aaa028cce0741d70279fcde0ab9a5  Packages/StrandAnalytics/Sources/StrandAnalytics/FusionResolver.swift
0f9a354709f7e974a8b1424d842363ae43fba7eb  Packages/StrandAnalytics/Sources/StrandAnalytics/FusionTypes.swift
f5804239641cf8b2ca6b55156f6704a1a275fba4  Packages/StrandAnalytics/Sources/StrandAnalytics/GoalMeasure.swift
a5611cadc047983efa19bc1d79887a98b974e083  Packages/StrandAnalytics/Sources/StrandAnalytics/GoalMilestones.swift
0db82f2d049c2fdf70caa168c2724145deba27c4  Packages/StrandAnalytics/Sources/StrandAnalytics/GoalMotivation.swift
7f2f5be7bde401232dce9a86a86a7e9753ece6e1  Packages/StrandAnalytics/Sources/StrandAnalytics/GuidedCaptureProgress.swift
81ec6c777975f79db9ca0b6dae9e100d542d692e  Packages/StrandAnalytics/Sources/StrandAnalytics/HRCeilingAlertEngine.swift
a829b5bd3781249c2c9efe06ef3e0e86b7480e20  Packages/StrandAnalytics/Sources/StrandAnalytics/HRDownPacer.swift
f0e9619659f14c86d6e773cc9048799e9e576ba3  Packages/StrandAnalytics/Sources/StrandAnalytics/HRVAnalyzer+Trace.swift
59600512aeb8670a0d687f2eb0fed3bee4cf8f65  Packages/StrandAnalytics/Sources/StrandAnalytics/HRVAnalyzer.swift
9242e6985babcf3e8f2aeda1e92da54d2284c5b9  Packages/StrandAnalytics/Sources/StrandAnalytics/HRVFreqDomain.swift
c4d4f652427db315067cc96fa5e96fb7ede281b0  Packages/StrandAnalytics/Sources/StrandAnalytics/HRVReadiness.swift
f24f8f9f808a9d8dc50d782119ba616f2dc19760  Packages/StrandAnalytics/Sources/StrandAnalytics/HRZoneTrainingEngine.swift
735b63aebe30948843a6fd3c485d2215cdd26d02  Packages/StrandAnalytics/Sources/StrandAnalytics/HRZones.swift
7ee1170028fce9f4330b15b202e310b89e547ab8  Packages/StrandAnalytics/Sources/StrandAnalytics/HealthspanBasis.swift
5885794fdd80b3c5d728c88970f14a6732974e63  Packages/StrandAnalytics/Sources/StrandAnalytics/HealthspanDetail.swift
5f2ac7427cbe0c5bfc7a514caf68d5d36e53cda4  Packages/StrandAnalytics/Sources/StrandAnalytics/HealthspanEngine.swift
9d08f0a6160060c6ce8c5b4734822a1973c25170  Packages/StrandAnalytics/Sources/StrandAnalytics/HealthspanPresentation.swift
b8629de2183dc98c8e496754333249a1a2046acf  Packages/StrandAnalytics/Sources/StrandAnalytics/HealthspanVO2.swift
71034dade78c6217dbce90172f9072296813347b  Packages/StrandAnalytics/Sources/StrandAnalytics/HealthspanWindow.swift
124284db0cbd5e73f2122d39c51d4672dcb48a43  Packages/StrandAnalytics/Sources/StrandAnalytics/HeartRateRecovery.swift
0b2b5b5cf98e7257416f5d5779441ec3b6b261a7  Packages/StrandAnalytics/Sources/StrandAnalytics/HydrationGoal.swift
6b5740a337b5e37f7589ad55004cf817632efd10  Packages/StrandAnalytics/Sources/StrandAnalytics/IllnessDistance.swift
c72a20f9e5389be9c39e989fe16ead25f7dbcb1e  Packages/StrandAnalytics/Sources/StrandAnalytics/IllnessSignalEngine.swift
112d0e7bd7e271488e226b5bc2dd53cc86f1220b  Packages/StrandAnalytics/Sources/StrandAnalytics/ImuFeatureExtractor.swift
5c3301bc66c7eecda99e940ab995982695b34171  Packages/StrandAnalytics/Sources/StrandAnalytics/LabBookProjection.swift
98b29e3bfec59cd610fa2cae7da3784b42ae4c9a  Packages/StrandAnalytics/Sources/StrandAnalytics/LaneEngine.swift
e7788a237bab1c8917ae95eb1cc7a4fe0785eada  Packages/StrandAnalytics/Sources/StrandAnalytics/LaneOutlook.swift
d8483394b1ed43d6b4fedd079795d5b71cd5c0ae  Packages/StrandAnalytics/Sources/StrandAnalytics/LiftMetrics.swift
445278c9364fd5401302e15bd6c694467476c74c  Packages/StrandAnalytics/Sources/StrandAnalytics/LivePersistTrace.swift
eeb76095e102a91457fbed5e0f1a0e98e22bcaf8  Packages/StrandAnalytics/Sources/StrandAnalytics/LiveSessionEngine.swift
7967f93d6df010e4dadd0781e5a6f7f598898443  Packages/StrandAnalytics/Sources/StrandAnalytics/LocalDayWindows.swift
e0aee93add06eb6f558cd8967f089f26accd1719  Packages/StrandAnalytics/Sources/StrandAnalytics/LongTermGoalMath.swift
8b8c9baa1f0deeb8038ac735d37df8781a8d3195  Packages/StrandAnalytics/Sources/StrandAnalytics/ManualWorkoutRescore.swift
74a026252cf19ec5b137b2bf1d656656a88cfdf6  Packages/StrandAnalytics/Sources/StrandAnalytics/MaxHeartRate.swift
03f79d299383f2720c53158ad079459bcfba9d52  Packages/StrandAnalytics/Sources/StrandAnalytics/MetricArbitrationPolicy.swift
55ecaecdf2efcd5df7fdba83730e54ccc8eaf110  Packages/StrandAnalytics/Sources/StrandAnalytics/MomentumFeed.swift
a1ba989f93c1d5a47a516686705062e3ff58c6e8  Packages/StrandAnalytics/Sources/StrandAnalytics/MuscleBalanceMetric.swift
f8d46978845b7238c87a962bfffa5fe7d73831cc  Packages/StrandAnalytics/Sources/StrandAnalytics/MuscleFatigueMetric.swift
cb77b07e2b1f0b73adcb20f67a29ef3c52f310cb  Packages/StrandAnalytics/Sources/StrandAnalytics/MuscleMetricModels.swift
bdbb2f5755a8a5d647b4e800a6bfb67e81969822  Packages/StrandAnalytics/Sources/StrandAnalytics/MuscleStimulus.swift
319e010dc6b91ee8477dc75a146e9d5d087f475a  Packages/StrandAnalytics/Sources/StrandAnalytics/MuscleStrengthMetric.swift
bae250176a0661b7848d1e6bc0c803340250327e  Packages/StrandAnalytics/Sources/StrandAnalytics/NapDetector.swift
1a1be6ef0f9bdecc2e5093d3e36bd76ec175d097  Packages/StrandAnalytics/Sources/StrandAnalytics/NavyBodyFat.swift
26f0c42d3dd94eafce72a2213cfe7ecd67cbdadf  Packages/StrandAnalytics/Sources/StrandAnalytics/NightStandDown.swift
d31edee840aefa6d59719ca37b217803aa51086b  Packages/StrandAnalytics/Sources/StrandAnalytics/PeriodGoalPace.swift
1d4d0927e171ea1c8b3bbd324d042189fec36086  Packages/StrandAnalytics/Sources/StrandAnalytics/PersonalNormal.swift
1b7f84db4125ca97f2f70844114d6c8df8bb7bda  Packages/StrandAnalytics/Sources/StrandAnalytics/PhysiologicalSteps.swift
1ef1bad0e9aad0880662287f3268eba2ee25ed14  Packages/StrandAnalytics/Sources/StrandAnalytics/PreSleepHeartRateFeedback.swift
05b9f761779de5053cec65bfb242641d84adb26b  Packages/StrandAnalytics/Sources/StrandAnalytics/PrimarySessionRestingHR.swift
fab317853bff5a25706920af3d2867d891ea3d85  Packages/StrandAnalytics/Sources/StrandAnalytics/RangeReport.swift
3c2c6ad46801fceba81274cb6ec988aa29245d5f  Packages/StrandAnalytics/Sources/StrandAnalytics/ReadinessEngine.swift
288764cc3293391311ec3c42e0692300a6807c74  Packages/StrandAnalytics/Sources/StrandAnalytics/ReadinessTrainingLoad.swift
a3cfec710676a0fa031fa4effddef836785f62d7  Packages/StrandAnalytics/Sources/StrandAnalytics/RecoveryForecast.swift
0fecf8ab2be058de7cb222d25c401d1abb3925d8  Packages/StrandAnalytics/Sources/StrandAnalytics/RecoveryScorer+Trace.swift
a6fd40e4c0578a1f2735f867d237b7277c124eba  Packages/StrandAnalytics/Sources/StrandAnalytics/RecoveryScorer.swift
3a3b60a6c45bfec4d8ecd618fd8eab079558401c  Packages/StrandAnalytics/Sources/StrandAnalytics/ResonanceEngine.swift
e3b22cfff1d05848734ecb0bbfbfc2c184f32902  Packages/StrandAnalytics/Sources/StrandAnalytics/RestSubScoreTrace.swift
aa0e480a907986edea787ba2a2a7d88790f07db3  Packages/StrandAnalytics/Sources/StrandAnalytics/RhythmAge.swift
8663808ea29629fccea3b8eb7996238999e0d4d9  Packages/StrandAnalytics/Sources/StrandAnalytics/RhythmExport.swift
405651580bca81558e85e0ba8b40c4cacef4a270  Packages/StrandAnalytics/Sources/StrandAnalytics/RhythmScreener.swift
e081efbb7a0fecf46a2b822b7ca3ca0a19d29063  Packages/StrandAnalytics/Sources/StrandAnalytics/RrEmissionStats.swift
b3826b488333bbab6ea3fb6b52e5c910e1c9cc2a  Packages/StrandAnalytics/Sources/StrandAnalytics/ScoreConfidence.swift
c4ab00af6b3e817ec2a9c46489a43ec6a5418c2d  Packages/StrandAnalytics/Sources/StrandAnalytics/SedentaryDetector.swift
0ae01ac95c1f1c7215c0e3be0e3d5058284f9c74  Packages/StrandAnalytics/Sources/StrandAnalytics/SessionRatingPolicy.swift
6cf94c1481fcd721aab9062288934123495b2466  Packages/StrandAnalytics/Sources/StrandAnalytics/SkinTempBackfill.swift
b6e5eb9fb0949e214a653ea9e2166fdf93fc89ad  Packages/StrandAnalytics/Sources/StrandAnalytics/SkinTempDisplay.swift
b994db6da81cb2383dab5a5542584fe8c78f5919  Packages/StrandAnalytics/Sources/StrandAnalytics/SleepAwareStepCounter.swift
87a7e66760fb04e613cfd8686a96f781f1d9531e  Packages/StrandAnalytics/Sources/StrandAnalytics/SleepDebt.swift
4cec8f706e7d36386ccc77eec394fd5a5b2788e9  Packages/StrandAnalytics/Sources/StrandAnalytics/SleepEditGuard.swift
a6e2fc35995f2a379d0b098890f923d62c3937da  Packages/StrandAnalytics/Sources/StrandAnalytics/SleepGroupEdit.swift
1b637f28d2dab1c2b6c20b4dcdd9eb6c4bc7a8a7  Packages/StrandAnalytics/Sources/StrandAnalytics/SleepHeartRateContrast.swift
ca7c1863616e746da19465acc2c886e6009a51e0  Packages/StrandAnalytics/Sources/StrandAnalytics/SleepNightLabel.swift
caea6795c178be00045a51e4965bb8bacdd854c0  Packages/StrandAnalytics/Sources/StrandAnalytics/SleepOnsetPolicy.swift
2dfb6e4305307103ea4548fa1f60de3bfdc399ca  Packages/StrandAnalytics/Sources/StrandAnalytics/SleepReadout.swift
09b4b20626cc8d81403197194274329ffc91d052  Packages/StrandAnalytics/Sources/StrandAnalytics/SleepSkipSummary.swift
caf8c717832317774fb743d434b369aa5c628d54  Packages/StrandAnalytics/Sources/StrandAnalytics/SleepStageTotals.swift
4e932ac299079499afb679af3a82b7de2fa18d97  Packages/StrandAnalytics/Sources/StrandAnalytics/SleepStageVocabulary.swift
54785718d99843f28c170504093bf9e11581d177  Packages/StrandAnalytics/Sources/StrandAnalytics/SleepStager+Trace.swift
113d004ac26b5bbc5490e5251fd3c99ed5ee6cd5  Packages/StrandAnalytics/Sources/StrandAnalytics/SleepStager.swift
c3229b65e0f5e9ce45b093ede57721d28ed8d394  Packages/StrandAnalytics/Sources/StrandAnalytics/SleepStagerMethod.swift
caa43b26760bce8ec6462f5103d221bfb8fbf5ae  Packages/StrandAnalytics/Sources/StrandAnalytics/SleepStagerV2.swift
d75bcc8bb5f74330b240c40a9a35ef86b676c2ab  Packages/StrandAnalytics/Sources/StrandAnalytics/SleepTimingConsistency.swift
c553deae4eca542bdce9351be6f5b71e719ed508  Packages/StrandAnalytics/Sources/StrandAnalytics/SleepWindowReclip.swift
f64d651a429e15d320d79d9c0b66b06b36119259  Packages/StrandAnalytics/Sources/StrandAnalytics/SleepWindowSettledness.swift
bc7a1052498e4a765f8f99fa10f169ea0cfc8794  Packages/StrandAnalytics/Sources/StrandAnalytics/SlidingStreamWindow.swift
8697b1b2dd2446f4c150742237fb32583155eca0  Packages/StrandAnalytics/Sources/StrandAnalytics/Spo2Display.swift
f727431cefc402a7757d05fdbeb4489ce42e4b42  Packages/StrandAnalytics/Sources/StrandAnalytics/Spo2ReTrace.swift
b38f93f6ff593464054f10d25a4304ebbfa93a4d  Packages/StrandAnalytics/Sources/StrandAnalytics/SpotHrvReading.swift
fcca819ed87c7cb71f0678de771f5ed785d5692b  Packages/StrandAnalytics/Sources/StrandAnalytics/SseDeltas.swift
ac9b783eb149e23938ee150d39a24198470e8e2c  Packages/StrandAnalytics/Sources/StrandAnalytics/StagePercentages.swift
3981c89e138c87de5cae77a49b6d5f699358a26e  Packages/StrandAnalytics/Sources/StrandAnalytics/StepsCounter.swift
ef597f6eee007e19b7a7fd620c0fed1c1b46882b  Packages/StrandAnalytics/Sources/StrandAnalytics/StepsDetailDensity.swift
5b808558021cfd2b8d9658b2123634138a1f5351  Packages/StrandAnalytics/Sources/StrandAnalytics/StepsEstimateEngine+Trace.swift
44dd06f5e8df5706da1b0c6885b6eebb80f90277  Packages/StrandAnalytics/Sources/StrandAnalytics/StepsEstimateEngine.swift
10db802921f40ac59ea100307f45f5e6ab2bd437  Packages/StrandAnalytics/Sources/StrandAnalytics/StepsMotionCache.swift
779e833f68a2de77a409b27e955a68d20910675b  Packages/StrandAnalytics/Sources/StrandAnalytics/StoreProbeTally.swift
c2e0a36033cf83d7600c18e74db3911b53e63a40  Packages/StrandAnalytics/Sources/StrandAnalytics/StrainScorer.swift
6c76d0165fa2cc7ccc4702a79f42c63c7a840435  Packages/StrandAnalytics/Sources/StrandAnalytics/StrandAnalytics.swift
3d99d40deeb2b1a446a8905cf24882c74ebf6193  Packages/StrandAnalytics/Sources/StrandAnalytics/StrapComparison.swift
a0ef81a5914cc10f62a3e073e08f65721f5f7c84  Packages/StrandAnalytics/Sources/StrandAnalytics/StreakCalculator.swift
fc4527fab246ec281e2de1b53b7e56edbfd7378c  Packages/StrandAnalytics/Sources/StrandAnalytics/StreamReadCap.swift
2f00f129513dadacc62f86e5e3064d98d297dc19  Packages/StrandAnalytics/Sources/StrandAnalytics/StrengthBalance.swift
d0c7f8d3e5beb397833b536bfd78c6be90e91af9  Packages/StrandAnalytics/Sources/StrandAnalytics/StrengthDetail.swift
8de37f31e74e886bcc7b0762947587b3f31b63a8  Packages/StrandAnalytics/Sources/StrandAnalytics/StrengthOverview.swift
dcffb3f542aef75731ad75113981be93e92e7928  Packages/StrandAnalytics/Sources/StrandAnalytics/StrengthProgress.swift
f743b3c1d518abca38774469ba096221f5cc22a7  Packages/StrandAnalytics/Sources/StrandAnalytics/StrengthSession.swift
ba7801ecbd7f6053056c185006dd29cae94d91a5  Packages/StrandAnalytics/Sources/StrandAnalytics/StrengthVolume.swift
efb2921f67555990859d209e3a3a25bbcb4e3de6  Packages/StrandAnalytics/Sources/StrandAnalytics/StressIndex.swift
976b1333df58b41987309d831e3ced6e300ef5eb  Packages/StrandAnalytics/Sources/StrandAnalytics/StressOnsetDetector.swift
f39a06917ac1a8435abbf1169f1a6f2e841ef012  Packages/StrandAnalytics/Sources/StrandAnalytics/StrideLength.swift
7fe0d0472d7f577c8e2e5f34d869e24de79042ce  Packages/StrandAnalytics/Sources/StrandAnalytics/TestCentreLayout.swift
d1f4f6bda52728e1569ee012145f8054e1830c58  Packages/StrandAnalytics/Sources/StrandAnalytics/TestDomain.swift
5a37d8c64a8f0f2d8da4a50fadf05114ee1f5384  Packages/StrandAnalytics/Sources/StrandAnalytics/TestModeRegistry.swift
aa4c3f7edbefae715e23e9b8a93e5ca9e19d7d7c  Packages/StrandAnalytics/Sources/StrandAnalytics/TimelineFeed.swift
37a1fbab7171bb0997fbb324c420d381fa7afacc  Packages/StrandAnalytics/Sources/StrandAnalytics/TrainingActivity.swift
c93d85bc9eb43d6a82097a11bfa4ba5390c04151  Packages/StrandAnalytics/Sources/StrandAnalytics/TrainingHistory.swift
206f0381eaffd089aba16afe0298984d0e55a424  Packages/StrandAnalytics/Sources/StrandAnalytics/TrainingLoad.swift
fb16c3784d5872546a99788f60c5d143be0a195c  Packages/StrandAnalytics/Sources/StrandAnalytics/TrainingLoadEngine.swift
51c9531c96373803ff7ebff938919e721e729f22  Packages/StrandAnalytics/Sources/StrandAnalytics/TrainingStatus.swift
b82fd67663139d0690ae067372bc3a196fb4d961  Packages/StrandAnalytics/Sources/StrandAnalytics/TrendWindowChange.swift
ef3ca4ae1ff6a3dc4c81fdadc2aa112587051fbc  Packages/StrandAnalytics/Sources/StrandAnalytics/UniversalTrace.swift
ad36c59eb7f7313679178f4069ae1bbdc88ce540  Packages/StrandAnalytics/Sources/StrandAnalytics/VitalBands.swift
ed662e425cce0c39f0faf4768d539a838a1e50a1  Packages/StrandAnalytics/Sources/StrandAnalytics/VitalityEngine.swift
58b6f1c5a702980a36f95e4c90013687ff4a23c5  Packages/StrandAnalytics/Sources/StrandAnalytics/WakeMotionRefinement.swift
b8117e717e289f17790182ab39932f8fe2467c0e  Packages/StrandAnalytics/Sources/StrandAnalytics/WeeklyDigest.swift
d014eeb00099090cdbe58a64a67204b9be49e014  Packages/StrandAnalytics/Sources/StrandAnalytics/WeightTrendSummary.swift
2bdc302b98170b3db0931b5de9ea19b17b8b7187  Packages/StrandAnalytics/Sources/StrandAnalytics/WhoopEnergyModel.swift
f59bd2dd73c9b87ab4ae879e77e52fb4c5b3c5d4  Packages/StrandAnalytics/Sources/StrandAnalytics/WindowedStreamPlan.swift
d2ab5bc293fa26631b4fdf538ee1d6892b7175bc  Packages/StrandAnalytics/Sources/StrandAnalytics/WorkoutAutoPauseEngine.swift
4391d452e37d56abb9bf1678f18b12eb0e9eb9ab  Packages/StrandAnalytics/Sources/StrandAnalytics/WorkoutDetector.swift
c2fce5e21b7f27fbda4839338915e1e1ddd1620a  Packages/StrandAnalytics/Sources/StrandAnalytics/WorkoutEnergyEstimate.swift
a7e47e12b0179f251a25d2f1e389b54542cb26ea  Packages/StrandAnalytics/Sources/StrandAnalytics/WorkoutFeedbackSchedule.swift
45e2b89a1ffffe7185f130fc50b863a330a9e542  Packages/StrandAnalytics/Sources/StrandAnalytics/WorkoutFreshReading.swift
89b58126ddf6b84a23168a2e25ae9ba54560cf7b  Packages/StrandAnalytics/Sources/StrandAnalytics/WorkoutGuidance.swift
9c410bdb57fcbd422b14a762d8cf90b3f5810da6  Packages/StrandAnalytics/Sources/StrandAnalytics/WorkoutHeartRateFill.swift
52476da6792b3945aa9c96e082c6b124c6cc6432  Packages/StrandAnalytics/Sources/StrandAnalytics/WorkoutPacer.swift
0ca4a188ae400a15e91b10a9833fff00c4531da7  Packages/StrandAnalytics/Sources/StrandAnalytics/WorkoutPersonalBest.swift
1092439da31d4d9719fc6538d40397a009771ab5  Packages/StrandAnalytics/Sources/StrandAnalytics/WorkoutRangeAlertEngine.swift
6f6d6c5f95cc693d6bcb8c18127960e313377972  Packages/StrandAnalytics/Sources/StrandAnalytics/WorkoutRecordingEvents.swift
a807e64ed481847153041e76496790e37f6d0484  Packages/StrandAnalytics/Sources/StrandAnalytics/WorkoutRecordingTimeline.swift
879f3f91d8e4a383c1918006287847262cac142b  Packages/StrandAnalytics/Sources/StrandAnalytics/WorkoutTypeClassifier.swift
fa7c1c6a74b2f6bc7eb2e1fdabf493636638a5e0  Packages/StrandAnalytics/Sources/StrandAnalytics/WristWearRecovery.swift
68a295e93e0a3185b6fbbaf05ee5e932d79a34dc  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/ActivityCandidatesTests.swift
40a828cf02408c1a80af6ab9b8f0d9ea859feb41  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/ActivityCostEngineTests.swift
786d7aace253514847e3d20798fbeb8061381ab8  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/ActivityDetectionScoreTests.swift
b9ce0d42e8d208bbaf803fe2358f9fc1d14ddc44  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/ActivityHeatmapTests.swift
2c97895af9babeedf0ae5dc6b0fcff6d788f405c  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/ActivityMETCatalogTests.swift
86583e464d05f8eee94d29ac15369bb87b0b7487  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/ActivityShapeEngineTests.swift
f4e2c65a58d7057de5742b26b0187e87826e6f81  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/AdaptiveExpenditureEngineTests.swift
db31ca01da8bf4561621f3c723a9f680fb7e1dc0  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/AlarmReadbackTests.swift
5f3ea99736f10a6981212ffc1a7d2ffe385e17d7  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/AnalysisPhaseTallyTests.swift
a7329f71b1a4509c350467416030908e7a45e31e  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/AnalysisReviewAI35Tests.swift
2fa2a629883159a81ce5993fc3ba89e022332dcc  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/AnalyticsEngineDayBoundsTests.swift
6e97b6bf70b52107a66975f7f9cd3b8e38c91afc  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/AnalyticsEngineDstMembershipTests.swift
7df8b49f40830c83eb6e1206fb47b1219e56997d  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/AnalyticsEngineHrOnlyDayTests.swift
8fb2a3d2d7f2e1897b16a44ea6feec5885ec5188  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/AnalyticsEnginePrimaryRestingHRTests.swift
090c7fe8929de073e77af64a10dd77334cf30a9a  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/AnalyticsEngineProvidedSleepTests.swift
1fb5d938f13a86f2f87e29dfb9d39bdedf28e4d9  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/AnalyticsEngineRefusedMainNightHrvTests.swift
5ceb193a673aeff17b137ce6ecc6fbe3f230e968  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/AnalyticsEngineRestTraceContractTests.swift
5ec6a7758a3a4ef579a89e6a14eb9bf79840efef  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/AnalyticsEngineSleepNeedFloorTests.swift
aa9b04316e0cdaf028b50b42c8f91848e8243cb1  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/AnalyticsEngineTests.swift
78eba1945974ecc1fff05f16253fc3cceb630591  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/AnalyzeDayCostTests.swift
e06ce1c7fa998762e18297a0509bacd8adfd617d  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/AnalyzeRecentDayCacheStreamWitnessTests.swift
f9b8910b21092c879ec26ef0ed73c43bf4b20ff0  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/AnalyzeRecentDayCacheTests.swift
703b76e32a9358ade13e4471e5d9276fbe6d678e  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/AutoWorkoutDetectorTests.swift
d1114c2f5a617ad866dd3b6f716efdbadb3c5fd4  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/AutoWorkoutDetectorTraceTests.swift
f88a0cc873130246ec7e847ace7d084a4789d829  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/BackupSettingsLinuxTests.swift
3b953003709c11bfca078f20d08abf2f80d498ee  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/BarometricElevationTests.swift
3042bae79a62ea54c59ed12f74ec904e6041d401  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/BasalFormulaTests.swift
6cb0f046aa5bb099edecc75a2437378b151c7627  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/BaselineEpochDiagnosticTests.swift
4d9a98c381a570da0ad599e2a53f86bc0d125c44  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/BaselinesRecentHrvCoverageTests.swift
516110ab9be319325d5a85a54a6123162403a4d3  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/BaselinesTests.swift
4fce6d05f76be29b7c69a82fd74d9316847845b3  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/BaselinesTraceTests.swift
6e41ed7976e9d17374e2028c510492e6182a5c5b  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/BatteryCriticalAlertTests.swift
5da0c2bab31d03f23c5547eeeb1dc0135fa4cec3  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/BatteryEstimatorTests.swift
71e0eafb4ebede3a2768f16604a50fa54062bab5  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/BatteryEstimatorTraceTests.swift
3d15303e3358643d51803caecc266ec20c8d198d  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/BatteryRegistryTests.swift
cee4480cab0fe7c939a83b246ad3c36c8f1aae9f  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/BatteryRuntimeAlertTests.swift
af584201d96c2faa978821d3a922492bd129ab03  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/BehaviorInsightsTests.swift
97e779e864042af45b6c394b1f46e5f5af8ca81c  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/BodyMetricsTests.swift
291f1e8588c4312d40fbf740875325366e34bc0d  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/BodyweightTimelineTests.swift
c0ca41e4ac6741da1286bb6986e15d5f8e67691c  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/BoutCalibrationDiagnosticTests.swift
b5386993a6ef032c37101187908becc4dcf9811b  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/BreathPacerTests.swift
f5d74d254f89251eae4d2decf1a4424f70b43b43  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/BreathProtocolPlayerTests.swift
6957798cf6a55918c0b07ef450bf4768ba9d44a1  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/BridgedNightGroupsTests.swift
11ae1f90b2158a80f3347794e4788f5a6fe6f991  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/CaptureAccumulatorTests.swift
e36aea3eaf2cf80aff7a4137309a804b9ffe399b  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/CaptureCompletenessTests.swift
cf85a3084770a7e1983b5baacf4643a978856a6b  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/CardioEvidenceTests.swift
401fdfe38f812dc9183a4058bfc46506cd078afb  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/CardioFitnessTests.swift
a481d27d960aea5a24d4e74ec3d63cb66251594f  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/CardioLoadAxisTests.swift
34291a36db7f144eddbac0ca734d7499af34ab01  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/CardioLoadReadoutTests.swift
041dbaa3292cab42c7c6d59318d8b7d0fd1954b7  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/CardioSessionTests.swift
26822db4d83c022214cfb2ba1cea1168a5a3336b  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/ChargeBaselinesTests.swift
b779871515ea2e2ad7c54aa8dff098cae317204f  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/ChargeDriversTests.swift
88cb32be18a3cd7507b695f424752286ef8ef3a6  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/CircadianEngineTests.swift
6ffb83a2a3d0e949aa70afac1bfffdb4dc5e3611  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/CircadianTraceTests.swift
58d1ae844974119155999dd39f6cc408551efab1  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/CircumferenceProgressTests.swift
84f157b066deb7ee91cb3b29713a35ba0ad8e4eb  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/ClockFormatLocaleTests.swift
3388e14882f9fdada42b66fc4154aedcad035ce3  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/ClockFormatTests.swift
222404bcc251cddf4555ee5f47e648fac02cc4e7  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/CoachSuggestionsTests.swift
1dda0044acf362acd641a05b2f9bf60cfb9aab39  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/ComparisonEngineTests.swift
9b3fe086976cafc387fb7b18533e9377c7a7fe06  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/ConnectionReadoutTests.swift
7e4eac446378d351472cf8acc45f5e2af8565912  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/CorrelationEngineTests.swift
8876899fe5362d89af2f41fb11da84f367fe4f6f  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/CosinorAgeEngineTests.swift
f87c7c37a3d7f2580b8cb741093cfc985dc319ff  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/CyclePhaseEngineTests.swift
ce601999a963cbf15da8c8a061592cd277011c15  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/CycleTrainingPatternTests.swift
88e8974d2d6ff360a084498599bc146d8b2afd0d  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/DayBoutHrMaxAgreementTests.swift
7bad38ac085f335adbc7d9bd4364098cc58a5a1d  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/DayCacheMissReasonTests.swift
00db7a2198eaf7cb339127c87bfab8e547702e70  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/DayCaloriesTests.swift
3e9d59a2f550ed131cb78fb565d4106b9b41e26b  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/DayOwnerReadIntegrationTests.swift
9112212942569f0ab99328f90535cd796cec930b  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/DayOwnerResolverEquivalenceTests.swift
db41d76be5679cc2e8b0f9f2d8907d2237f878ac  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/DayOwnerResolverTests.swift
527ca4bf4001b0167f8e9f8040fbfc722238c4d7  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/DaytimeBaselinesTests.swift
f15e97e811e02f7557fc25fd347bef2e35db5e58  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/DaytimeStressTests.swift
de3e839b6e9e5a4a77f63a064fe85bd7cd782547  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/DetectionFunnelTests.swift
f0cbdbc918a7df43115d81f59cebb5b71c67ee65  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/DeviceEraEpochTests.swift
878a9ddc58ff5292e0b9cf17f87a1b7199971c6e  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/DisplayTraceTests.swift
490febe18e045475fea7ad9cce4d72713421a23a  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/DoseResponseEngineTests.swift
38d601001b293c6181779cde0b8a40e31e9e35f5  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/EcgAnalysisTests.swift
2bc744d746ca7caed59871041bf96d8fd4f0069c  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/EcgPeakTimingTests.swift
3738dd8c5e02ee412b6c417b30036562a32ea9f9  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/EffectRankerTests.swift
39816846814c1d23007ada55af81b9a2a4bb78c2  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/EffectiveEffortTests.swift
b91a9ed9dd044b07f183ef1317ceaf4324696937  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/EffortCurveTests.swift
13d2120736959e6ed00c50be8eca75acedf471cc  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/EffortDayCalibrationTests.swift
5eae2451a12200f058efaac2fd771aac89cf819c  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/EffortFeasibilityTests.swift
7039f984da6d74540a9d8ea043e95429ce29a760  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/EffortScoreFunnelTests.swift
76d7a48cdd8c3634328169b65826cd6a10ae6fcf  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/EffortSpansTests.swift
a07ce8c516eba167f46628e641984e46ce4fcc84  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/ElevationProfileTests.swift
eba5b825f4a51cd98b451681e255778c113c56f3  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/EnergyBurnRateTests.swift
767c0c73c76eeb056cc629c1db5af8c5342f0e1b  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/EnergyCalibrationEngineTests.swift
66443d973ed12419fc27412a6d8d3a4b4c8c843d  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/EnergyEngineTests.swift
665cf834bccbf7751cd70b0b29e621f63fcb6a05  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/EnergyPlanningTests.swift
785dae923a8c4033ab24f22df3c594ff5f6b6807  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/EnergyValidationTests.swift
cfdfbc500f05d7d536dbfb44d0c0b246afed375b  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/ExerciseVO2maxTests.swift
5b8fa3a707134f70325e6af4b03d95ee7e688e3f  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/FertileWindowTests.swift
715edc3532f9097d44aa4cd7b87d18fcc57539c3  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/FitnessAgeEngineTests.swift
63ba7523b7f4170dcd1fbb678f17edc5e5b8cfbc  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/FusionResolverTests.swift
a8fbdadc0e07e142d6060f49732ed76d0e9c4884  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/GoalMeasureTests.swift
bf368d393924fe7efcbbe0cc9d721e88c2bf070b  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/GoalMilestonesTests.swift
09793449d82862a6a39500d27b25ccec6fb91d18  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/GoalMotivationTests.swift
90f4260d971ccab8b6063b64e62e9857c3d8d4b9  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/GuidedCaptureProgressTests.swift
4541df927b68f293d6cc1843b94c4644b9b749b7  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/HRCeilingAlertEngineTests.swift
4ec9e6ad96b6de0b7f9485ee391a93f9c93c2101  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/HRDownPacerTests.swift
80e6481cead1540720b22805fee42ce046dad737  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/HRVAnalyzerDuplicatePairTests.swift
45e1ff6361c83297efcb9ed699de81610259d8ac  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/HRVAnalyzerSampleOrdTests.swift
b1dbdabda410d0396bf3a13996fb04dfea4d0325  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/HRVAnalyzerSdnnQualityTests.swift
f9418daf7ffa742fb7f7a5742652bbab09756a83  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/HRVAnalyzerTests.swift
808a934c51d57c71a8799fbfb7055181b0dd7a0e  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/HRVAnalyzerTraceTests.swift
e94d048f13390d6cda097ea020369f7427f360ce  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/HRVBeatSeriesExportTests.swift
57c83d83158d2dd8afa81e3e5007619e3e5f1005  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/HRVCleanProvenanceTests.swift
fcfcb96b44d4d6f2e5d5e8185d92ed28b694ea4a  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/HRVCleaningPreservationTests.swift
0c36b4297f656f0b3a603d554d8af1c0442a5249  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/HRVFreqDomainTests.swift
98efda343b9a3b4fafedf6644f643b4f0ecc8028  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/HRVReadinessTests.swift
cc6461316ff5d596dd0d445a36e366030cb6c1ae  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/HRZoneTrainingEngineTests.swift
6c4eec5c5338365b401c8024138f2f10ea6f861b  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/HRZonesTests.swift
448ead23c305fb18000a6bd578037fe2d3509952  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/HealthspanBasisTests.swift
9565c52f887a05f7e7f302590a7d87511b5daec7  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/HealthspanDetailTests.swift
2f04004f8795d1969c83e05caed2b68a267c9ac9  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/HealthspanEngineTests.swift
8a1c8b780a1e0b144693ebc12ec11f0eacb39120  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/HealthspanPresentationTests.swift
459f5ee358858c92f4155e73067a51e431773da7  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/HealthspanVO2Tests.swift
f4bd8765509171bfe13e854d00cac10dd511f257  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/HealthspanWindowTests.swift
8a80ed8efe61607b1cb776d9b35990b4c30c65df  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/HeartRateRecoveryTests.swift
0920d35d271a9ea58a9cf1c90a6c99293b015059  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/HrOnlyPhysiologyIsolationTests.swift
c84d5c0a434fd884c16102b5a4eea4243b356919  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/HrvCollapseOverCountTests.swift
f8a86d5fb284762ebeafc54c27da828324d39c26  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/HrvDiagnosticRowsTests.swift
02351bb5fc6b683feae09e4ead558eb86dda90b2  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/HrvGapAwareTests.swift
631c2c993bfb34b63ab01507f55f218a476d3ce8  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/HrvOverCountGateTests.swift
4f993377993321470a21fffdc1ff2d20df90f22d  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/HrvWindowSweepOracleTests.swift
068fd015bbb9055a9a854c7d9eaa0664b312a218  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/HydrationGoalTests.swift
eea4ee5bdfae645ae009d5b885d33627d28a7e3d  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/IllnessDistanceTests.swift
8cdc4101fc32ad12f6a3982799722b46d7eb34d6  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/IllnessSignalEngineTests.swift
bee7ccf09f4fa2e30c08c331bf38d683903561a3  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/ImuFeatureExtractorTests.swift
fcbddc0c33365fdc3328b7375852785238976619  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/LabBookProjectionTests.swift
21a6ef5f14500e4b27bed7c4d04a45f475a0d48d  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/LaneEngineTests.swift
f322def4d05bc7bfbdac541ec63b08f037196504  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/LaneOutlookTests.swift
0eac3376f67cb997a58eb466da128f0e0c15c736  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/LiftMetricsStoreAgreementTests.swift
e2ea19c28a5b16165a84077d9c4fdc2419026271  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/LiftMetricsTests.swift
7a806e850dce775c5310f4f54e53327241fe4005  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/LinkBankedSummaryTests.swift
e452dc08476e37fdc45c87bf7d77f9ffca61d353  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/Live5NoGravityRestChainTests.swift
6c28f59a2f01665dd143eaacb9fa96a0aa214bc5  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/LivePersistTraceTests.swift
49deb045adc9d2d95ad67b4fc8069fee80dbe61d  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/LiveSessionEngineTests.swift
561860469345cb6851dc6f510151a30d3169a2b5  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/LocalDayWindowsTests.swift
31f2af6e6979a5b825f7b0e776e41747b75c652a  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/LongTermGoalMathTests.swift
636cf2665ef17716de40bbf25ea7db02806a0459  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/ManualWorkoutRescoreRestingHrTests.swift
36f0d064d73592301a2f50b002000f7908730659  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/ManualWorkoutRescoreTests.swift
eb640183d42557d91fe9f610b570666776f92fcf  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/MaxHeartRateTests.swift
e6c9ccb6aeda0ebcbf55911c64f41c757920cd8f  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/MomentumFeedTests.swift
fbf04f268b02ad430afd4b3c4032bbd25b745806  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/MotionCorroboratedWakeTests.swift
6d3b8dc654c08cff5a5dffed6bbc0278314e7e03  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/MuscleMetricTests.swift
901fef2c3f5a609afb8282a49a7b336d2a4118b4  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/MuscleStimulusTests.swift
e978d94336194ea7521b93fa43294220a20eb99c  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/NapDetectorTests.swift
b108c66f8023b8b31830d21ff7113353c6a214ca  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/NavyBodyFatTests.swift
654843b737a954a08ee3f4deb96cec7baf7ddb91  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/NightStandDownTests.swift
0429b1c3eb596754bed240969d752efd4205765b  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/Oracles/frame_integrity_oracle.json
0785beda9f17285cf997fb91c3e1ef757bb43841  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/Oracles/local_day_windows_oracle.json
c8f45afde07d5fe0762a03e43bcea9d7d2f00eb6  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/Oracles/roomSchemas/com.noop.data.WhoopDatabase/39.json
ac2f2a66499af81dfec89854f205ae92151680be  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/Oracles/roomSchemas/com.noop.data.WhoopDatabase/40.json
f654714729812b89cfb11d2c63c4e37fff870690  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/Oracles/steps_detail_density_oracle.json
d468c96f9f6a577516ad08f3cac31c1549224fb5  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/Oracles/whoop5_rr_oracle.json
d1037a0030f469ca69837a34f8e6bb7fedc12571  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/Oracles/whoop5_rr_paired_capture.json
9352d965f729855e5bcb02182d6227ec4b87be4c  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/OuraRespScoringExclusionTests.swift
07c3d3287a92a9c246a3a84dd4e23160340e7332  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/PeriodGoalPaceTests.swift
6c14b714abd549b32f6049f29455e03738b84e1a  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/PersonalNormalTests.swift
0dd4ad071a20e74ed70b46d208e3fcfe99f4f36e  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/PreSleepHeartRateFeedbackTests.swift
926b8515c20700da37f0fff4ae756abf51f7b1e2  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/PrimaryNightRestingHRDailyTests.swift
fc40ce9dd7e2be6adbbe21d1771e7fdb9a163f84  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/PrimarySessionRestingHRTests.swift
dafbac3c6f38cc399d7339aaef4b24c573108e52  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/RD1LogDomainTests.swift
2da22551dbc8ab3838a21eb78239c73eb8a3c749  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/RD2SpineTests.swift
1fd5f7d27f8d20fabc7c7f72378ae6b77c0a020b  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/RDConfidenceTests.swift
cb50da34566faeff71e0d6fea31a760d669fef76  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/RangeReportDisplayUnitsTests.swift
3a78da7a7de4c2a5a69508c85ada391ca88cc53a  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/RangeReportTests.swift
cc5d175933dd9773ae5cd477cc7444e857345386  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/ReadinessEngineTests.swift
019addd94efe392dff4feedecb6a6ddf2e06ffde  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/ReadinessMonotonyTests.swift
a9f49b0807b47b523d13127f3663791f2860eafa  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/ReadinessTrainingLoadTests.swift
f46e31d17b21dc9bb442207377b63a1ccc4d600a  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/RecoveryCalibrationTests.swift
a3576b66040f1d4ce28f5dc29883f6fdb0375d54  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/RecoveryForecastTests.swift
b34f61a975942ac7286ba07898984aad97e9c675  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/RecoveryOptionalBaselineUsableTests.swift
b38f5b40bf1948e54d1af5fcccc280ff95d07ab0  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/RecoveryRhrBaselineUsableTests.swift
2f7d61adbb142ebe338d9497e78ffd65117ce7bc  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/RecoverySaturationGuardTests.swift
4bb1ce3b43ba885a637a995259deef8813c509c4  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/RecoveryScorerTests.swift
af96b315edf7f3b742e6a2e84b442cb091d2304b  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/RecoveryScorerTraceTests.swift
8e9cd331399154fe23ba9ee4241f019c1d8b138a  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/RegistryUnavailableLineTests.swift
4366c8fb4f031ce17e552d8a38b8ce7a40d29055  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/ResonanceEngineTests.swift
6dd0129bd740c14342b5ff323c0d8a29b7e177f1  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/RespRateGapAwareTests.swift
0e8d6f28d4310ba74b42f7b840f1b3ab73f34c61  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/RespRateRsaTests.swift
548559df8e69fc8e496214d9044200765a076c72  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/RestNeedTests.swift
0159808ea9e2ece270be84acd53b3256129e2b31  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/RestSubScoreTraceTests.swift
dcb0d2a0e41a28ea1561e43a90a5bfdd1b982bf1  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/RestWiringImpactTests.swift
ec5b5c4a1a52d75fcc01af51dedf7e316d6d0472  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/RhrBinGateDiagnosticTests.swift
bf80a2e390e488da565707f84b39ce5d4c07859b  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/RhythmAgeTests.swift
7f7f0824d83a586f3811dfe10b689bcc27c0ec5e  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/RhythmExportTests.swift
ba7935407e760347d609ea447413a3b0813366c4  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/RhythmScreenerTests.swift
7e1949611b3d77416f728ef575ef586e13374f46  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/RrCoverageVerdictTests.swift
a723262eb64439981c64551430e6b4c741612997  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/RrEmissionStatsTests.swift
82b9bebdb8ceac35702235999f52abfc3605fb3e  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/ScoreConfidenceCacheSigTests.swift
8ed8a5af49f39ebf639215c9d306680ddc68b7c4  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SedentaryDetectorTests.swift
1ba72c0281bba7eb32778da7227cad3c3b923ab9  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SessionHeldSuffixTests.swift
6f639c71d31f3f71ba8bc44fd38800344d2d4ec7  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SessionRatingPolicyTests.swift
a0dff53b77a95042b6c797fd95d5c81c547a6996  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SkinTempAnalyticsTests.swift
69a6e977b7620928b90e9e3f64e72d9d5e30dcac  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SkinTempDisplayTests.swift
1e714f1f181970a0796ebc1fd448c0fb1a3bfe00  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SleepAwareStepCounterTests.swift
eb37d35bad1a777fc2bb46dd9796da022e075933  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SleepConservativeOnsetTests.swift
d71891a156f526ea30eeeecba4fc364301602656  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SleepDebtTests.swift
24f419acf2637c23e6cf3705a70855f19d81f075  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SleepEditGuardTests.swift
16908bddf538e63095c66c0f7da623f5d6ee313d  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SleepFragmentedNightTests.swift
0c90a62dfc4b5e6dba39792a68697f34996b1f27  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SleepGroupEditTests.swift
8426954b50c3c907b7ca3d0c6f0d2fedbf2ae8cc  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SleepHeartRateContrastTests.swift
46b6c98d0809dffa35e7ab448df3ba6636d00111  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SleepMergeAcrossGapTests.swift
41ffb46410dcc89ef0dd774269c93d9ff48776b2  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SleepNightLabelTests.swift
9113015f7a93a39f472701b61ce9c6f08ea36ca1  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SleepOffWristTrimTests.swift
fbee16a68ac5d96efdadae21dd44e6214996150a  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SleepReadoutTests.swift
e90f095f703f971e32ca7be7a7b7a6504e667739  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SleepSkipSummaryTests.swift
92ce3f5181a37ab5f9f48d34aaececb058b13d94  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SleepStageTotalsTests.swift
85ca6a720adfed4a8d4be08f5331580b64c879c2  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SleepStageVocabularyTests.swift
ac82c1831dbbab365d524f07cb7f4a72d7481386  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SleepStagerActiveBridgeTests.swift
81a80e8bdddacfce32f904b4b0c878abc50e578f  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SleepStagerCacheFingerprintTests.swift
af4f141d4105fcb0fadd3755fc9f3c74ffa1750e  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SleepStagerHrConfirmTests.swift
68731afed107a456e8140d60e4c63047b9c2c7f1  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SleepStagerHrOnlyAnchorTests.swift
8c3d2685dd9083fed3d12f8c2fc6c13a45f06601  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SleepStagerHrOnlySessionsTests.swift
5278d38cdff8fcc38a366e69595c14409f768a02  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SleepStagerHrOnlySpineTests.swift
002b8651e247104bb616b0e09d244f90930ef92d  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SleepStagerHrOnlyTraceTests.swift
45b15e0ba281496c24df078c63ce363db7a04e34  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SleepStagerMethodTests.swift
697ff3e8bffe493a30903939b7ec6e70d0878898  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SleepStagerRespDFTTableTests.swift
a70ab2a92ea1db0dd643fc841807fce63487144f  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SleepStagerTests.swift
e9f4c1f633d9dbcdb7416b0781c867dadfff3548  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SleepStagerTraceTests.swift
a6229b43c0a05c587bec3dd96506056fe78c335d  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SleepStagerV2DeepLatencyTests.swift
c44860c06085d4533ea878ab0b7ec3c265069cd3  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SleepStagerV2Tests.swift
171e4ebfe58ac4646f4340f4b3f212ad9e77518b  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SleepTimingConsistencyTests.swift
dbace81633b55a1f6dd236aab30a6ac03d4d096c  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SleepWindowReclipTests.swift
0f1b3c7c4abc31dd981f86c0009543c43bac2d32  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SleepWindowSettlednessTests.swift
71503278e15e849d0791216c5fab1ddd6674ed26  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SlidingStreamWindowTests.swift
b42ddd4edc9a362ce16771712b3d6e94877c3e56  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SparseBridgeAttemptTests.swift
583b9db6d43109553c2fc0373591d1a4fbfc79a4  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/Spo2CandidateNightlyTests.swift
c1d4df69eaf170077d4da0dc6d63ff65d0b3ceee  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/Spo2CeilingNightlyTests.swift
b2dc3ae00d920e23a0ea2f59ac990508dcc26231  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/Spo2DisplayTests.swift
a4f4bfec208f2ef661f9ef952339e8e5bfbbe48d  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/Spo2ReTraceTests.swift
004edf389ab40cebfa5d81f02b944b4fa0181c45  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SpotHrvReadingTests.swift
8ac0b6864ee8f306a7078f746a7ab093507c42d9  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SseDeltasTests.swift
89c9cfe52d70cfdcfd010edc240fcfc4f6ca3bc8  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/StagePercentagesTests.swift
d0d2576eac2e67d0218a22e7abcfe7cafc935da1  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/StandardHRHostReceivedTraceTests.swift
4b4c561c5932f0c354cbd1d8978621251be3a3d3  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/StepsCounterTests.swift
21faf0266692b0d350c4eecc4e84c2ccdfdb09a3  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/StepsDailyTests.swift
58129cd8a782d5adbcb1a244623a203bd8752527  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/StepsDetailDensityTests.swift
f7a62da6bade430324dc8721242e9530abba3a4b  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/StepsEstimateEngineTests.swift
dbd241bebb3bec799d69ca79992b2d0ef68675a0  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/StepsEstimateEngineTraceTests.swift
22aa3dc3208e1f6f549e1c5b06208b2eade48b45  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/StepsMotionCacheTests.swift
91cf3c2c8b909affac57302d36be4892044aea4d  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/StoreProbeTallyTests.swift
35d06edbe87e8e96b83b08767fd214b14ea1fd27  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/StrainBanisterDenominatorTests.swift
dc021102f1b606d5e1a16ddf6d85f0e27badeb1e  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/StrainDenominatorDomainTests.swift
c337a59e65c69aa3c4e1dc014b322d21faa5aff5  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/StrainSampleDurationTests.swift
6122930bc844daba57d9826d4b4bf826dea8d2f2  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/StrainScorerTests.swift
92478898a845eb4629d5963fcd9050d578d71869  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/StrapComparisonTests.swift
7871e22d1878d3a72eaa85e08b5e618980f124c0  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/StreakCalculatorTests.swift
26baf206bffb259cbc4376892f52a8cc38f4aca2  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/StreamReadCapTests.swift
74d14843a82d72248206510daa220c82c7035258  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/StrengthBalanceTests.swift
1f81285687cb9a35900e77ecec51838da8241002  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/StrengthDetailTests.swift
5538952513f878510becac443cef76b8d496a3bf  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/StrengthEffortLoadTests.swift
1ebae892ea097fdb94cb0bc9a9bb4d153f2e1f90  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/StrengthOverviewTests.swift
813f41058cdbab8d13d1c71df7c4c68d7bb3da2d  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/StrengthProgressTests.swift
57284bd52456b66274ab3befbc7df273c570b99f  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/StrengthSessionTests.swift
84f38ce992fe270cb83ee5fe99ddf0876da51af8  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/StrengthVolumeTests.swift
1978e71bc7c6ab32a7e189630ec894ee2624c82e  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/StressIndexTests.swift
6cab669ef757e295e53197cb3b239f0276b9e10e  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/StressOnsetDetectorTests.swift
1d768493baf663769b82d808b7848b556743190d  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/StrideLengthTests.swift
d4e7d1cd5933c3263aa41fce5eee97fa0ff9494a  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/TestCentreLayoutTests.swift
21df76657c32fa87f826ac85496a3237c6a17b60  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/TestDomainTests.swift
ce685d27ea0b8791c5c34f6bd830f85ba6b0d909  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/TestModeRegistryTests.swift
7f4b876ee9cfe2ce2763de9a21df6836033d16a4  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/TimelineFeedTests.swift
9b150cb130148a68c5917bbc19828155e3c3dc72  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/TrainingActivityTests.swift
b74a1b720d4b210308269786c5e8667ba8212e70  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/TrainingHistoryTests.swift
5d5dc41ab3f994f2be0babbebf8aa45278b2c748  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/TrainingLoadEngineTests.swift
00d000193454271e3f1d86f391383e12b51fb199  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/TrainingLoadTests.swift
2c0b713ac94b0978c735878c7bc4f2a186579a9b  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/TrainingStatementTests.swift
e730a3effb43662b75f91cce0deb98be88cd104a  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/TrainingStatusTests.swift
1ca858aeec6cb01b4b459c16f7cf4c3c23d86d42  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/TrendWindowChangeTests.swift
35b0472283b1cf37d8474d482e574f772c2f5be5  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/UniversalTraceTests.swift
e6bb68c515fb797df28be69c04d2af8c72a272a8  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/UserProfileCacheKeyTests.swift
98d744f2628807029c2fb271a7a4dedf29472f78  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/VendorRespRateTests.swift
fd82eca6a32a9d348e589cbea051b93f781a8cab  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/VitalBandsTests.swift
2897a009bb6fa03cdbe87d0d7a98b5cfd0967c5f  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/VitalCarryStalenessTests.swift
2553876dce9cfb17f59185b6fffff30a05f42b1b  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/VitalityEngineTests.swift
7e2bb2202456a760262dc22100c6082e15683066  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/Vo2maxCaloriesTests.swift
72c3b36a2b3025d6d60497963c474ffc733c73ca  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/WakeMotionRefinementTests.swift
3f293e3d27aa1d7b4006fdc9d5d9fd0043a0b078  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/WeeklyDigestTests.swift
1337a7b6a919d05a95dc3861862cf52e42cce343  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/WeightTrendSummaryTests.swift
88acdd8570346b6336cdaf7bc2c366dac756899f  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/WhoopEnergyModelTests.swift
88f40d0623672f2203b62fa40d945d16eefff600  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/WindowedStreamPlanTests.swift
3cf57c7bd3a048b3d15e00f2eb0f392952a9c457  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/WorkoutDetectorBackfillTests.swift
e90892ff1b5f303a3f39f0d01a7c333a97f0ec70  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/WorkoutDetectorTests.swift
4ce8d24b8cc1b100b91a83ad951b647b7bdcf5ad  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/WorkoutEnergyEstimateTests.swift
405a27425a682c57b33e9d7860c7b8974f557141  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/WorkoutFeedbackTests.swift
75061b294da67e2c428dee8e09b811ce5ba2948b  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/WorkoutGuidanceTests.swift
b283b005a864850826ea5cac36f3fc832cb0e9a6  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/WorkoutHeartRateFillTests.swift
6e02312d7ac88e4770f417f38ed9ed8184610785  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/WorkoutPersonalBestTests.swift
238f2e82e4fe40e3ae4300caa5c4009bd22a88c9  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/WorkoutRecordingTimelineTests.swift
8148308306baf70c158f2ac119e740aa0b9e352a  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/WorkoutTypeClassifierTests.swift
7ce2dcb2ad8cb6fb00e169fad56d88f2fbe33267  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/WristWearRecoveryTests.swift
b7781ba81ac626f74ccd78788ac2134fca26b9e4  Packages/StrandCore/Sources/StrandCore/ActivitySuggestions.swift
da422143e92afb1913fc25f0de6a6bbfcbe64e91  Packages/StrandCore/Sources/StrandCore/AnalysisDataServices.swift
a82b8c8230d5d49fb7e513ed67f0a113c8bcfaf4  Packages/StrandCore/Sources/StrandCore/AnalysisHost.swift
9bab2d299019803092a9201bbbf838dccec7533c  Packages/StrandCore/Sources/StrandCore/AnalysisProgress.swift
53e899b3f43bc26445784a61110f49cbcd3426ee  Packages/StrandCore/Sources/StrandCore/AnalysisRecipe.swift
6b17b0c367203e5170af47d2ee7efe874979941e  Packages/StrandCore/Sources/StrandCore/Backfiller.swift
1e4978b4260937f89a19aaef2a4b74df637776c1  Packages/StrandCore/Sources/StrandCore/BackupArchive.swift
b546af8003fe944a15493276c02af6f40cbf5e51  Packages/StrandCore/Sources/StrandCore/BodyMetricsReader.swift
f26094d0d2535db9ce7c35685028d527cfead25d  Packages/StrandCore/Sources/StrandCore/CardioLoadPricing.swift
7c239c7f1fb8bfe9552f2489ec09506353dec2c3  Packages/StrandCore/Sources/StrandCore/ClockCorrelation.swift
96a9cc12519a0fc1ef6b793a6eeb9ba80e38ac37  Packages/StrandCore/Sources/StrandCore/ClockPolicy.swift
270102463dad9c5bed09b753afd0f3791bc2e851  Packages/StrandCore/Sources/StrandCore/Collector.swift
e2c269a6101e6b3b364fb55879fb06796d396f39  Packages/StrandCore/Sources/StrandCore/DailyAnalysis+Healthspan.swift
4ff40acc73f100ce85f1d26b9b2fd86b54e08944  Packages/StrandCore/Sources/StrandCore/DailyAnalysis+MaxHRPeak.swift
9c1b4f8893af23fcc4a27d0416ed3ac44226115a  Packages/StrandCore/Sources/StrandCore/DailyAnalysis+RhythmAge.swift
e6801f8d6a3965c06141ccca55b33375cfec9e70  Packages/StrandCore/Sources/StrandCore/EditedSleepHeal.swift
b5ed26dca0370b7e25c02678dec38248a4e83b55  Packages/StrandCore/Sources/StrandCore/EnergyCorrections.swift
42b1dcf1b2a7c2ac38063b513314328985fa14a0  Packages/StrandCore/Sources/StrandCore/EnergyModelRefresh.swift
265521b5d4ee45a14fcc16bcec44de99fe475446  Packages/StrandCore/Sources/StrandCore/EnergySummaryPreparation.swift
839901af7e86977d86a91fb78f8ee0b7990b0960  Packages/StrandCore/Sources/StrandCore/EnergySummaryStoreReads.swift
d93d34018dbd3b12ead6e4598e40bbb23574587f  Packages/StrandCore/Sources/StrandCore/ExerciseMediaPack.swift
24deb13887a4189598d1f45962b3ad603439fd07  Packages/StrandCore/Sources/StrandCore/ExploreSeries.swift
2b4f446ae702bc548ba5f4ddc2fb1ff383fe2b4b  Packages/StrandCore/Sources/StrandCore/Food/FoodCatalog.swift
263793560251f16ac639e4e76432c46bd85c2dc7  Packages/StrandCore/Sources/StrandCore/Food/FoodCountries.swift
f41421f7f6fcc905958bafd4fcd8ebef0a966efb  Packages/StrandCore/Sources/StrandCore/Food/FoodDaySentence.swift
0b6632890d61dc2865dd9a5be194770b73a3e27a  Packages/StrandCore/Sources/StrandCore/Food/FoodDemoSeed.swift
4a12e77526e46cdd155c89eeb6fa09348637b7f2  Packages/StrandCore/Sources/StrandCore/Food/FoodEnergy.swift
fbe611c482e2ccd1b0d112a6155bab1b83f383ff  Packages/StrandCore/Sources/StrandCore/Food/FoodEstimate.swift
142bd611d848bd179a52d3b65274ff6172e62885  Packages/StrandCore/Sources/StrandCore/Food/FoodGroupMotif.swift
61d186b821fe02a9832ccd26ecc6f4d1ecae5ff5  Packages/StrandCore/Sources/StrandCore/Food/FoodLog.swift
3dbcdf7cdae4523fd4705676b8b0108ad8c111fe  Packages/StrandCore/Sources/StrandCore/Food/FoodNutrient.swift
8820a56a263addd8cb3735b3941ae7ff4bee086b  Packages/StrandCore/Sources/StrandCore/Food/FoodNutrientReport.swift
dea0ce6fb1f4381f6987ef1b6db2a4361971db5a  Packages/StrandCore/Sources/StrandCore/Food/FoodOnline.swift
cf791886d494778d30999e8fa669daff7042992a  Packages/StrandCore/Sources/StrandCore/Food/FoodPhotoStore.swift
e6d6d3c2cdc14bc74070087b8b4772bd649eb3f0  Packages/StrandCore/Sources/StrandCore/Food/FoodRepeat.swift
dab9ef3346ca2febc23c19996b80b8acd08b2e64  Packages/StrandCore/Sources/StrandCore/Food/FoodScore.swift
89adb388d00f5882a588b0796e5c6311db2da62b  Packages/StrandCore/Sources/StrandCore/Food/FoodSearchText.swift
7ae859f27397cd1989e4d865783c544524725904  Packages/StrandCore/Sources/StrandCore/Food/FoodTargets.swift
3b216fb5711d795a3cf551883bcb6cf170f69b32  Packages/StrandCore/Sources/StrandCore/Food/FoodWeek.swift
94fb28ec247f9c71a73e67dcd92fe23869cebd8d  Packages/StrandCore/Sources/StrandCore/Food/Plan/DietActiveDay.swift
d9f4e0765cc176f3f91574597b5405b7af88c004  Packages/StrandCore/Sources/StrandCore/Food/Plan/DietAdvice.swift
3e524e155fc577cfaf002dccb731a9b18dcf2423  Packages/StrandCore/Sources/StrandCore/Food/Plan/DietDayResolver.swift
f5fa1882f1337fde149f28a19a3ef36d35f3d81b  Packages/StrandCore/Sources/StrandCore/Food/Plan/DietExpenditure.swift
eb905d615567e9f8ca7617e06abe6f38417ee6e2  Packages/StrandCore/Sources/StrandCore/Food/Plan/DietForecast.swift
f48da1e04993e4594d27922b7f3063bb0e8fa5e3  Packages/StrandCore/Sources/StrandCore/Food/Plan/DietForm.swift
b722b55f1b5ab936a36f5224b27d38c52c7dc027  Packages/StrandCore/Sources/StrandCore/Food/Plan/DietPlan.swift
d0e806b3ccf8b5ce1b0fe83b3dd1cee5d180e36a  Packages/StrandCore/Sources/StrandCore/Food/Plan/DietPlanChange.swift
7ee7553e07ab5cc613e491e3270fe8d5ffc54536  Packages/StrandCore/Sources/StrandCore/Food/Plan/DietProgram.swift
d805d204684e62d827cf30ff2c8548de3567aa2c  Packages/StrandCore/Sources/StrandCore/Food/Plan/DietProgress.swift
a94ecdb5f7f97b45a0a00f8d845fa2f8772d0f38  Packages/StrandCore/Sources/StrandCore/Food/Plan/DietProteinSources.swift
e1a156204ab14d204ad427b5c785ab9fb694db59  Packages/StrandCore/Sources/StrandCore/Food/Plan/DietTargets.swift
e3fc0c621571ee5a792e40cc8850874c709a7c81  Packages/StrandCore/Sources/StrandCore/HevySyncEngine.swift
e386b756f303953bcaba477a2f0cd3b330936f98  Packages/StrandCore/Sources/StrandCore/HydrationRead.swift
5fcbbfd76db6114c91e4f9bda562e25cfe657abc  Packages/StrandCore/Sources/StrandCore/JournalRead.swift
c27f487517e6db108645e80b262e459c4f860585  Packages/StrandCore/Sources/StrandCore/LiftingHistoryImport.swift
253420b3f3ae5deb98ea6bfc6c651e50e14ceae6  Packages/StrandCore/Sources/StrandCore/MetricResolver.swift
45134c6ac29eb20b207ebde1d67396d5678c274c  Packages/StrandCore/Sources/StrandCore/NutritionReads.swift
bb2029a9a167ff9b1a07177522618fcd42f986bb  Packages/StrandCore/Sources/StrandCore/ProjectFeed.swift
a09d4fae94b45faf14cab6c8e0f6b7fa35b5eb0c  Packages/StrandCore/Sources/StrandCore/ProjectReport.swift
5770416432ffe6d048186b5f509adeb31a7fcaa7  Packages/StrandCore/Sources/StrandCore/ProjectService.swift
268f1b667ffc803b18096e5ccd69f20485bd8041  Packages/StrandCore/Sources/StrandCore/PrunePolicy.swift
aa710bc6e510aa1b83a15a9f8858734959d820ec  Packages/StrandCore/Sources/StrandCore/RawCaptureWindow.swift
994beb3981081770f13198ae714cff9c590c2622  Packages/StrandCore/Sources/StrandCore/RawDonation.swift
e712d2f66a120cde56dc38288eb3fcffde0fcad1  Packages/StrandCore/Sources/StrandCore/RawHistoryArchive.swift
b839a6378a5a9ecf06482765855609bba0bb7c96  Packages/StrandCore/Sources/StrandCore/Resources/food-bls.json
14cd2a618ec64a94c447ea718d927bd099c1a078  Packages/StrandCore/Sources/StrandCore/Resources/food-bls.tsv
16c344578ce5e1b7fe751f18daace278c3d85978  Packages/StrandCore/Sources/StrandCore/RestTraitLookup.swift
358269bd3679b41d0642c8fc3b32d14b6f27bd06  Packages/StrandCore/Sources/StrandCore/ScoreProvenance.swift
2acd1386b7b8d66d0f840d14959ca1f7d8f2106f  Packages/StrandCore/Sources/StrandCore/SessionRatingReminders.swift
d0ac5175b3d2aeb66ae4e2efe7cf036bc8a3fac8  Packages/StrandCore/Sources/StrandCore/SleepNight.swift
5aaba3b9439b2467038f239f7fb6df3c98e7c560  Packages/StrandCore/Sources/StrandCore/StepsSource.swift
bc70afcb06735927353b9676d91787cdd2d6ce97  Packages/StrandCore/Sources/StrandCore/StoreReader.swift
b42a44164941aa0727d32aae2e8e6599f0febec8  Packages/StrandCore/Sources/StrandCore/StrandCore.swift
fcda75450ec57d0c5ee661aca27e96e722d9a6f0  Packages/StrandCore/Sources/StrandCore/StreamedBytes.swift
af68e7a7ce1ee21fe2580e51ae030db2c79af4ef  Packages/StrandCore/Sources/StrandCore/StrengthEffort.swift
735fd0df1ac35ec58cb6089903b40f640baa3ea2  Packages/StrandCore/Sources/StrandCore/StressMath.swift
62fc58141c0085fd41dab3d67709090bf0276188  Packages/StrandCore/Sources/StrandCore/TrainingSessionFusion.swift
d136660c5b46481dfdc0fb827563af73ed1a551d  Packages/StrandCore/Sources/StrandCore/TrainingVO2max.swift
b48852b8edc95e3c7d6db2a0206eae17258776b4  Packages/StrandCore/Sources/StrandCore/WeightSeries.swift
acce975adcd343bd3ceb5ee86a25f601bd1f6c96  Packages/StrandCore/Sources/StrandCore/WorkoutCatalog.swift
fc54a43af5ca9869726eb1150793c2d8e481fbc5  Packages/StrandCore/Sources/StrandCore/WorkoutHeartRateFills.swift
733cdfb92fd873e8200d0e9098455826aefbfe80  Packages/StrandCore/Sources/StrandCore/WorkoutPhysiology.swift
9c202afbaf293290bfb59013c74aee1013ce91fe  Packages/StrandCore/Sources/StrandCore/WorkoutSource.swift
d4655f731a04af8cdb206ef4822e3dc6025c93b4  Packages/StrandCore/Sources/StrandCore/WorkoutVoiceDecider.swift
3a2ae6c37719e0201dd3e7ff01ed3ce550929b4c  Packages/StrandCore/Tests/StrandCoreTests/ActivitySuggestionsTests.swift
64fb902f58f5d5fd6b0863bafacc09dfce61711d  Packages/StrandCore/Tests/StrandCoreTests/AnalysisRecipeTests.swift
569831f9d38059e661ea787c19c8cf569faebd99  Packages/StrandCore/Tests/StrandCoreTests/AnalysisReviewAI35CoreTests.swift
6a7068e9f8897356e20c785d6cb1122ea52edc88  Packages/StrandCore/Tests/StrandCoreTests/AnalysisSettingsTests.swift
9aa7580b067dacf8de937b0d4cdce7fbfa5e6b54  Packages/StrandCore/Tests/StrandCoreTests/BackfillMetaForgeryTests.swift
8c19e76d2b27b66eb55cc02cab4050c2adc6ada6  Packages/StrandCore/Tests/StrandCoreTests/BackfillerHexDumpBudgetTests.swift
34455b910359cc8841ced66a63211fc614f3fdf3  Packages/StrandCore/Tests/StrandCoreTests/BackfillerRejectedArchiveOrderingTests.swift
d04cacf8e5ba45f8f49492f6ba4a4ca91f09b87c  Packages/StrandCore/Tests/StrandCoreTests/BackfillerSessionTallyTests.swift
ed3fcd90dfa6970ab300137389ebc9ed74359ba5  Packages/StrandCore/Tests/StrandCoreTests/BackfillerStaleSessionTests.swift
95f4f8784a70e0e633b7319f56de278a904590a6  Packages/StrandCore/Tests/StrandCoreTests/BackupArchiveTests.swift
6596e04fbac28c1a20402ea03f5fd0b4f3326069  Packages/StrandCore/Tests/StrandCoreTests/CardioTraceCoverageTests.swift
c1276470c3542a2d42687a06b2c7cb23157d96db  Packages/StrandCore/Tests/StrandCoreTests/CollectorStandardHRContactTests.swift
af72b0035150a7375fbaa462260e86ffdfa7a08c  Packages/StrandCore/Tests/StrandCoreTests/DailyAnalysisSmokeTests.swift
330ade671be910ebfb808077c66da5ef5f397469  Packages/StrandCore/Tests/StrandCoreTests/DietDayResolverTests.swift
c8c2120803f70c0b2c136b3e3728cc075cd4c6cd  Packages/StrandCore/Tests/StrandCoreTests/DietPlanTests.swift
20b6f046add8550de7dac3958b79c52768aacbb8  Packages/StrandCore/Tests/StrandCoreTests/DietRecompTests.swift
c98dc54e5464168288162ab105c7d9ca565a358d  Packages/StrandCore/Tests/StrandCoreTests/DietTrackerTests.swift
e0b7873d37037bd09779e303a41927242ab34f92  Packages/StrandCore/Tests/StrandCoreTests/EnergySummaryPreparationTests.swift
29e32777dd20df5e685d551a8c080909a2ccff24  Packages/StrandCore/Tests/StrandCoreTests/ExerciseMediaPackTests.swift
e7b926a3f5c2794ce27e9d156f67f5db81520361  Packages/StrandCore/Tests/StrandCoreTests/FoodCatalogTests.swift
215b928b5411633d9213892c8189f9d9320faa31  Packages/StrandCore/Tests/StrandCoreTests/FoodEnergyTests.swift
9bb442cfd68fd26b9d0a5aa889606c5ba2b145f4  Packages/StrandCore/Tests/StrandCoreTests/FoodMealPictureTests.swift
9c4d050e4df917022eba8f22334d71a57882c235  Packages/StrandCore/Tests/StrandCoreTests/FoodPhotoStoreTests.swift
307a2c758ca16645cfe4fe20907be4626a48c969  Packages/StrandCore/Tests/StrandCoreTests/FoodScoreTests.swift
351a1754b6303277bfe0f4597f0f18d4970817ec  Packages/StrandCore/Tests/StrandCoreTests/GoalSourceReadTests.swift
07a7a962c22932dc8af8c071cfe7e2f9bd696b51  Packages/StrandCore/Tests/StrandCoreTests/GravityReadUnionTests.swift
2f32f80ee8f4ff70de441936e7a062596ac07b51  Packages/StrandCore/Tests/StrandCoreTests/HevySyncEngineTests.swift
45515d734d9f660489b0e226f5acee17c6278d1d  Packages/StrandCore/Tests/StrandCoreTests/LiftingHistoryImportTests.swift
a8b4f0e823600f9346757d0d7ad5ca69f038c2cc  Packages/StrandCore/Tests/StrandCoreTests/MetricResolverTests.swift
2624a74f063266ba048f27c965270852e391c2ca  Packages/StrandCore/Tests/StrandCoreTests/ProjectFeedTests.swift
656d9dc73a72b27c8223ef839a2af5e58ccad6a3  Packages/StrandCore/Tests/StrandCoreTests/ProjectServiceTests.swift
7738907237985f33d844ed42c806c1c9e6e95eb0  Packages/StrandCore/Tests/StrandCoreTests/RawDonationTests.swift
de4514442f02a49e75f15a727d13daf5220f58d9  Packages/StrandCore/Tests/StrandCoreTests/RawHistoryArchiveEvictionTests.swift
739f0f2496e567017fda872c4cfbeaa29c82a773  Packages/StrandCore/Tests/StrandCoreTests/RawHistoryArchiveReplayTests.swift
a0620014f647d70290d753b031557ae2dfb199b8  Packages/StrandCore/Tests/StrandCoreTests/ReadSpineUnionTests.swift
214dc7896ec42704ba78474586dc9c2e00688593  Packages/StrandCore/Tests/StrandCoreTests/ScoreProvenanceTests.swift
0796801e787585098dc25e2b6c1646d9a59a505a  Packages/StrandCore/Tests/StrandCoreTests/SessionRatingRemindersTests.swift
2c7a4ae1dc188ef47aee5743ef76031495545e5b  Packages/StrandCore/Tests/StrandCoreTests/SleepNightTests.swift
b468ed7cfb7167e282c56c890812988c144c38f6  Packages/StrandCore/Tests/StrandCoreTests/StrandCoreLinkTests.swift
900c7fe3cc4efbdb48601e9723289aa87f446ca9  Packages/StrandCore/Tests/StrandCoreTests/StreamedBytesTests.swift
1f32fa0dc1300f5f4150cee3ed04b63d1cc35aef  Packages/StrandCore/Tests/StrandCoreTests/StrengthEffortTests.swift
5c81799f65fd12c2b56ab3ccf0db6e8795d091d6  Packages/StrandCore/Tests/StrandCoreTests/StressMathTests.swift
8012c7bbf7519247ca970f5ef8b4ed0f54be1662  Packages/StrandCore/Tests/StrandCoreTests/TrainingCardioLoadWindowTests.swift
44812f083d82a3d2749e8a75b3d71878260453c7  Packages/StrandCore/Tests/StrandCoreTests/TrainingSessionResolverTests.swift
e3fb72df1dbcbf66f8cd8a1764d31d9d63456efc  Packages/StrandCore/Tests/StrandCoreTests/WeightDisplayTierTests.swift
c88a8ccde626add611a833c790584d3e6dd99fae  Packages/StrandCore/Tests/StrandCoreTests/WeightSeriesHealthConnectTests.swift
b0a2cbf03d3c6cec589154486f1ede5a85e8223f  Packages/StrandCore/Tests/StrandCoreTests/WeightSeriesMergeTests.swift
159089311f79e72600f264080d28419d613528ee  Packages/StrandCore/Tests/StrandCoreTests/WorkoutNamespaceTests.swift
064a795b8c210c1bab2b8b90e3dbbfdd8f374034  Packages/StrandCore/Tests/StrandCoreTests/WorkoutPeakBankingTests.swift
3bfc4b73ff753d5f4e9d6b7f7c24a4bf2b6ce2dd  Packages/StrandCore/Tests/StrandCoreTests/WorkoutPhysiologyTests.swift
93e3f561c3c8a3e7e239fc85f5cf03d0f698621e  Packages/StrandCore/Tests/StrandCoreTests/WorkoutSourceTests.swift
131a7412b000b7e0c4ce4f3e0fd9214b02b72cef  Packages/StrandCore/Tests/StrandCoreTests/WorkoutVoiceDeciderTests.swift
0a8cde08bf76842f771a9ddb53d41a9a40505230  Packages/StrandDesign/Sources/StrandDesign/Resources/Localizable.xcstrings
c770477f928e93c2c9c1fa4303b796cd44229822  Packages/StrandImport/Sources/StrandImport/ActivityFileImporter.swift
7cb1a9597481f998115000d87392ea102ae783d2  Packages/StrandImport/Sources/StrandImport/AppleHealthAggregator.swift
6e9a3066c6054b8e0e4017380b6bdeace0b4b11b  Packages/StrandImport/Sources/StrandImport/AppleHealthImporter.swift
25174f6fa72a15d816bbc4453e47ce2a7e9e087a  Packages/StrandImport/Sources/StrandImport/CSVParsing.swift
4867b5f83e8c66f5a554b2df55ddc3e29adfc6bc  Packages/StrandImport/Sources/StrandImport/CorelibsCompat.swift
0b53f109696c80fc3ff16ecc789fe1aa1cee27d3  Packages/StrandImport/Sources/StrandImport/FitParser.swift
53df66aff86d6d2d0648377b2633eab6d7fec78c  Packages/StrandImport/Sources/StrandImport/FitbitExportParser.swift
8da86388f4098996ebff6bc049a3907eacfbf011  Packages/StrandImport/Sources/StrandImport/GarminExportParser.swift
29b1ab9806d20d39d2999904de017230564d5e2c  Packages/StrandImport/Sources/StrandImport/GpxParser.swift
b06c64c2843d5f444ced0750b26b613178b6b346  Packages/StrandImport/Sources/StrandImport/HealthSleepResolver.swift
56068ae45a9286ede1d5c4dff97c158653e417d5  Packages/StrandImport/Sources/StrandImport/HealthWriteback.swift
c07ee16bb2b4ffa101bc65052b796831b684550e  Packages/StrandImport/Sources/StrandImport/HevyAPI.swift
8b46ecc0713f41bc04adc891529794c3b89ccde6  Packages/StrandImport/Sources/StrandImport/HevyApiParser.swift
a67f3b1e25e3cd467da145e7138733d69fff8a90  Packages/StrandImport/Sources/StrandImport/ImportColumnCoverage.swift
9f9c3a11736b907c3f2ff9f032f343fc59df4346  Packages/StrandImport/Sources/StrandImport/ImportCoordinator.swift
7db99300100584fc6f7bda8e2d06b766813d8782  Packages/StrandImport/Sources/StrandImport/ImportModels.swift
e5d3c0818ef07ec973b6d48048e3eee06b84a18d  Packages/StrandImport/Sources/StrandImport/ImportTrace.swift
df876d00d093c99d2c8c5cb493c9e60de770506d  Packages/StrandImport/Sources/StrandImport/LabMarker.swift
178cd45ba16993c7e12b576febefacfe2f921992  Packages/StrandImport/Sources/StrandImport/LabMarkerCsvImport.swift
81939b2a4af8f13b2ae06179e8145df13ff88f49  Packages/StrandImport/Sources/StrandImport/LabReferenceRanges.swift
4aee9fb58fd221d1c5508dd59afa4015315fedb8  Packages/StrandImport/Sources/StrandImport/LabReportTextImport.swift
e63c5866745b92d2202abdf98de2a2ad6997fa58  Packages/StrandImport/Sources/StrandImport/LiftProgramSheetImporter.swift
2a56b53cd5efae6542878327f0c1b0733d66c25a  Packages/StrandImport/Sources/StrandImport/LiftingImporter.swift
4b2f9a16d6dc53fbc6e4fd93b45ba92977d2848d  Packages/StrandImport/Sources/StrandImport/MarkerCatalog.swift
3d41303495e81fdc570f4bdd1690dc23be0ae26f  Packages/StrandImport/Sources/StrandImport/MuscleGroups.swift
de48da837838d7dd76759876188aa33e95864931  Packages/StrandImport/Sources/StrandImport/NutritionCsvImport.swift
15d6737ae05b02ae482e1fa0f86b997db6a9e4ae  Packages/StrandImport/Sources/StrandImport/NutritionLabelParser.swift
62dc267ae7769394788321be4ca7952a335b62d9  Packages/StrandImport/Sources/StrandImport/OuraApiModels.swift
14d38c1274f530bc2a32369f78fbed2c3de5613e  Packages/StrandImport/Sources/StrandImport/OuraApiParser+Daily.swift
1aa651cbb84bda36e77018b9f3054b329f67b9e6  Packages/StrandImport/Sources/StrandImport/OuraApiParser+Events.swift
e55fa57c46a01deb5f752fbc5c84a9175aa5891f  Packages/StrandImport/Sources/StrandImport/OuraApiParser.swift
18da2a32a9d461bc16acaf0527a3031e4660446a  Packages/StrandImport/Sources/StrandImport/OuraExportParser.swift
3a097ac2acb4358f341f1291545cf013a785952a  Packages/StrandImport/Sources/StrandImport/OuraHypnogram.swift
839ca436bea8143ef0b6bb5524709a2826b659cc  Packages/StrandImport/Sources/StrandImport/RouteExporter.swift
3112d58f3dc526d8ad269a4bda3311ceaac63b96  Packages/StrandImport/Sources/StrandImport/StrandImport.swift
40d9040afab5aa48e2e51f73a1fca57863bfbba0  Packages/StrandImport/Sources/StrandImport/TcxParser.swift
253fe6daf2d563c6db4447df80b1c88599e50cd8  Packages/StrandImport/Sources/StrandImport/WearableExportImporter.swift
8dd5c21156c55ffd896253a1c258aaee001b863f  Packages/StrandImport/Sources/StrandImport/WhoopBiomarkerExportParser.swift
f2609b1419f07b923d511dbcb3c777a5ff314101  Packages/StrandImport/Sources/StrandImport/WhoopCsvExporter.swift
3db451bc3bf473256716c8b8220625c5ab27fe43  Packages/StrandImport/Sources/StrandImport/WhoopDayKeying.swift
d0c60b52ba2111611fd9621da3e847853ae84d24  Packages/StrandImport/Sources/StrandImport/WhoopExportImporter.swift
978980310f4405be844307710cf79871cf347df4  Packages/StrandImport/Sources/StrandImport/XiaomiBandImporter.swift
0907721f34ddbaffa2df498ad78930b3b1f4d4e4  Packages/StrandImport/Sources/StrandImport/XlsxSheet.swift
2999af94bbcbd1ca4cc948e6e19858d075deb490  Packages/StrandImport/Tests/StrandImportTests/ActivityFileImporterTests.swift
416452abb7ab1519c76ed4d1c402381ac36c532a  Packages/StrandImport/Tests/StrandImportTests/AppleHealthAggregatorTests.swift
6ce3acea6721bfaed17aab068c3736053e38beda  Packages/StrandImport/Tests/StrandImportTests/AppleHealthImporterTests.swift
8e3b1a8d81d70eea5932e44b28def1db5b09eec8  Packages/StrandImport/Tests/StrandImportTests/HealthSleepResolverTests.swift
4def142749de17aef055f1a66fedbd38308fb31d  Packages/StrandImport/Tests/StrandImportTests/HealthWritebackTests.swift
bc94d25eda4bdfdda1719b763e42f0feea797b76  Packages/StrandImport/Tests/StrandImportTests/Helpers.swift
9f1d24cf7b5a749858a8448173258a5432008201  Packages/StrandImport/Tests/StrandImportTests/HevyAPITests.swift
27ab07c67ad367e6c61c4c2c3bd8289a2a0b24d1  Packages/StrandImport/Tests/StrandImportTests/HevyApiParserTests.swift
743248aa6ab0092f443842aaba7839f7a1e8bba7  Packages/StrandImport/Tests/StrandImportTests/ImportByteBudgetTests.swift
4284e8ce62e6a2fad8b26bdaf0ee894a63a9d1d9  Packages/StrandImport/Tests/StrandImportTests/ImportColumnCoverageTests.swift
59c991858d211ce7626903649c311513e7ba92e6  Packages/StrandImport/Tests/StrandImportTests/ImportCoordinatorTests.swift
efef8ab228969c0dd5875fbf7c2f8eb7aab15366  Packages/StrandImport/Tests/StrandImportTests/ImportTraceTests.swift
7518c7f3f485f1e0551a8541f35ef9b754419153  Packages/StrandImport/Tests/StrandImportTests/LabMarkerCsvImportTests.swift
99f82ec8a5032fde0e424112fa7df93d6012bccf  Packages/StrandImport/Tests/StrandImportTests/LabReferenceRangesTests.swift
5444ddc9fec1436c2480696a608d1e37fdfd64e9  Packages/StrandImport/Tests/StrandImportTests/LabReportTextImportTests.swift
8a36e72db693b50760655fde64a9df3d1824d3ee  Packages/StrandImport/Tests/StrandImportTests/LiftProgramSheetImporterTests.swift
61d7e6ff011f7f67b2b362fb0be351f3b4b4b8b7  Packages/StrandImport/Tests/StrandImportTests/LiftingImporterTests.swift
70f479c7e94a60f25d9e8ff178ce72659045f9d6  Packages/StrandImport/Tests/StrandImportTests/MarkerCatalogBodyTests.swift
e01b2dce41525a1ba90370a1af177cbdde538394  Packages/StrandImport/Tests/StrandImportTests/MuscleGroupsTests.swift
8b274afe19f19fc803ef43b54498e4c0ab8bc503  Packages/StrandImport/Tests/StrandImportTests/NutritionCsvImportTests.swift
87087f23d2774aeb929016284e979b5848340582  Packages/StrandImport/Tests/StrandImportTests/NutritionLabelParserTests.swift
a3ec71ba60b445db3d8157f547baf33eb2aa225e  Packages/StrandImport/Tests/StrandImportTests/OuraApiParserDailyTests.swift
8ed904ed65f14eed06979dcbc5319f70b59a8c01  Packages/StrandImport/Tests/StrandImportTests/OuraApiParserEventsTests.swift
0cd6bc7e42348399cc16e3b5c66b1ea058f2d724  Packages/StrandImport/Tests/StrandImportTests/OuraApiParserSleepTests.swift
45bfd853722bb5abc7c9327dd2207a9d3dd626db  Packages/StrandImport/Tests/StrandImportTests/OuraExportParserTests.swift
f4614484b86eea728854af222aa312915904629c  Packages/StrandImport/Tests/StrandImportTests/OuraHypnogramTests.swift
a76dddce3a5334bff736fe4a34cc87678d61fe87  Packages/StrandImport/Tests/StrandImportTests/PlaceholderTests.swift
852dffdd0a524393cbfcb5466ccbd4fb39f6ecad  Packages/StrandImport/Tests/StrandImportTests/Resources/journal_entries.csv
c5924b5ff16e9aae6572ae9562e6abd2b6814e78  Packages/StrandImport/Tests/StrandImportTests/Resources/lift_program_filled.csv
5cef2c1ccada074038110af493e3a6486057e24d  Packages/StrandImport/Tests/StrandImportTests/Resources/lift_program_filled.xlsx
cb570dc0ee890c38c3507ef0c8b6bd0c46e15d03  Packages/StrandImport/Tests/StrandImportTests/Resources/lift_program_tabs_reordered.xlsx
3354d6f93e20ee4915a2cf8db4b8fd1e0bc1a1da  Packages/StrandImport/Tests/StrandImportTests/Resources/physiological_cycles.csv
f01e289ac84b42c4172667f85700523bb02ca5a8  Packages/StrandImport/Tests/StrandImportTests/Resources/physiological_cycles_fahrenheit.csv
6287d8025aa03f4ad4c6625a6df44ab707b61241  Packages/StrandImport/Tests/StrandImportTests/Resources/sample_health_data.xml
e194120d614b3c11d62715a87df4dcd6a0a495f6  Packages/StrandImport/Tests/StrandImportTests/Resources/sleeps.csv
012d3fedca1e9591dfc6d56c1a61cc17abb88812  Packages/StrandImport/Tests/StrandImportTests/Resources/workouts.csv
b60f1e67a9a0e86e2cd5195b9bf7197d0d085c90  Packages/StrandImport/Tests/StrandImportTests/RouteExporterTests.swift
105a45224ab9d4a47710f68d021495a66a634010  Packages/StrandImport/Tests/StrandImportTests/WearableExportImporterTests.swift
16662a1963ff21adf11470f038dcf09e78e8f5e5  Packages/StrandImport/Tests/StrandImportTests/WhoopBiomarkerExportParserTests.swift
6e4141aa10ad8464a2b1862bad04f4573d6678ed  Packages/StrandImport/Tests/StrandImportTests/WhoopCsvExporterTests.swift
651684a05cbfa1a1fcebaf4a391392bb3f14961e  Packages/StrandImport/Tests/StrandImportTests/WhoopDayKeyingTests.swift
d4db2a6a1e9565e9b9a2ef137f802024d1a986fe  Packages/StrandImport/Tests/StrandImportTests/WhoopExportImporterTests.swift
7fd71f4aa0b67b3654826fa409b24a3cf890f4e4  Packages/StrandImport/Tests/StrandImportTests/XiaomiBandImporterTests.swift
ba5ad558299ffdbb764e6d406573a2b8ab9fb82a  Packages/WhoopProtocol/Sources/WhoopProtocol/BadClockDiagnostics.swift
93b7aea1b6438e59e5dba7df7d63d791519d7678  Packages/WhoopProtocol/Sources/WhoopProtocol/BatteryPackInfo.swift
7f22dc4e652ac12a7d073a97c3eb0fcf537477f8  Packages/WhoopProtocol/Sources/WhoopProtocol/BodyLocationProbe.swift
e9ce60553f192f5aab7a682a98d79991f4bf5ed3  Packages/WhoopProtocol/Sources/WhoopProtocol/ChunkClockDiag.swift
e188a6d759bd03f09e79feb6295be9e8da3708ee  Packages/WhoopProtocol/Sources/WhoopProtocol/DataRange.swift
46bb186b8737905a0ae5cb53aa69b80a1ccd0674  Packages/WhoopProtocol/Sources/WhoopProtocol/DeviceConfigReadProbe.swift
ae1faa469d16606e1f3a9179c7e9e58b1bac44fa  Packages/WhoopProtocol/Sources/WhoopProtocol/DeviceConfigWriteGate.swift
2bf38762984aafc51c9fb40228c1c4d6259c844c  Packages/WhoopProtocol/Sources/WhoopProtocol/DeviceFamily.swift
36495d5f9e220cfa12b4ca96bd95783f4ceeb7fb  Packages/WhoopProtocol/Sources/WhoopProtocol/EcgCommandAcknowledgement.swift
e23bf9c9de205e8d8ced20a02fd8513257be4b09  Packages/WhoopProtocol/Sources/WhoopProtocol/EcgReadingCompletion.swift
f57d5e01ba2b401f74fe4eb31e93cf00c14e81d7  Packages/WhoopProtocol/Sources/WhoopProtocol/ExtendedBatteryProbe.swift
c0bcb7a3a7eb33942efc977cf4cf907b5809beef  Packages/WhoopProtocol/Sources/WhoopProtocol/FTMSDecode.swift
7bffb2976f38db5c0d592faaef9d61a4c0f24c0a  Packages/WhoopProtocol/Sources/WhoopProtocol/FeatureFlagProbe.swift
f3710e86df2da7b999ede4a25ed290ea4436d767  Packages/WhoopProtocol/Sources/WhoopProtocol/FirmwareGateDiagnostic.swift
4d62b55a0e556916e90595948039119c55e025f5  Packages/WhoopProtocol/Sources/WhoopProtocol/FitnessSensorDecode.swift
ae929d0af4e5839a80e757a385248d291dd3ea46  Packages/WhoopProtocol/Sources/WhoopProtocol/FrameDiagnostics.swift
70ba5300cefe0d65d891c49246bc5e0e2269f7de  Packages/WhoopProtocol/Sources/WhoopProtocol/Framing.swift
ef8385362f72e4437734bce6b4452e9f835c1b39  Packages/WhoopProtocol/Sources/WhoopProtocol/GenericHrProfileGate.swift
404ddc99926eb82d61223f0ba6ce5c93807cb95a  Packages/WhoopProtocol/Sources/WhoopProtocol/HapticClock.swift
c07bcae3715ffc8b65c3b8a5c3eab3b69120f776  Packages/WhoopProtocol/Sources/WhoopProtocol/HapticPayloads.swift
fce5ae417c1ecc4789125c107a14d4109f141fd2  Packages/WhoopProtocol/Sources/WhoopProtocol/HelloIdentityProbe.swift
0c66df3504381abfe928e8686e600529e3cb0532  Packages/WhoopProtocol/Sources/WhoopProtocol/Hex.swift
7a34b16d85fc2cc6f3d7554233a645ce6fad7027  Packages/WhoopProtocol/Sources/WhoopProtocol/HistoricalLayoutSupport.swift
feec33d4533e3552fd51b2afdc604a3d19824fdd  Packages/WhoopProtocol/Sources/WhoopProtocol/HistoricalMeta.swift
1f47092e5783422a8f0c215512d94e08af9770be  Packages/WhoopProtocol/Sources/WhoopProtocol/HistoricalStreams.swift
e47199eb0b4a5779db9fcb9e7b04afda4b6345c0  Packages/WhoopProtocol/Sources/WhoopProtocol/Interpreter.swift
1b6954ed2c2a2d09c37dd5fc1143e4616c3cb5fe  Packages/WhoopProtocol/Sources/WhoopProtocol/LiveSessionHaptics.swift
13337e3eb1863e7cdd88fa56a9fa8e83b864767d  Packages/WhoopProtocol/Sources/WhoopProtocol/OpticalExperimentAnalysis.swift
ecb5ddf6d89dd9bc603a8342248dfe12fc0d24eb  Packages/WhoopProtocol/Sources/WhoopProtocol/OuraRedrainCollapse.swift
5f717c297d5faae0ce9ab56b8cf8dcd5af2060bc  Packages/WhoopProtocol/Sources/WhoopProtocol/PostHooks.swift
ba39f05f0bdfb45339a5fb7e14ecbe09d7311ac0  Packages/WhoopProtocol/Sources/WhoopProtocol/PpgHr.swift
b49697f3aeab7d852dcc6da9ceb06ffce4244f6f  Packages/WhoopProtocol/Sources/WhoopProtocol/PuffinCapture.swift
9d058bb270d29337f546674f81899584683aed3e  Packages/WhoopProtocol/Sources/WhoopProtocol/R22Disable.swift
fb68b2a2f0183ab3f81fe77ed73ed326104b3dc4  Packages/WhoopProtocol/Sources/WhoopProtocol/ReTools.swift
7917a869dec161d6e73b42dbcc31d5a6142a5337  Packages/WhoopProtocol/Sources/WhoopProtocol/Resources/whoop_protocol.json
c2a18cfbb58181b2321ce0460236fab3ce4191f7  Packages/WhoopProtocol/Sources/WhoopProtocol/RrBatchTimestamps.swift
7e48d45f94acb4b0f233b6d27ce7b92b63194dd0  Packages/WhoopProtocol/Sources/WhoopProtocol/ScanAdvertisementSummary.swift
e7174c5d8be752729be73f21bca5052c568f643e  Packages/WhoopProtocol/Sources/WhoopProtocol/Schema.swift
874ab3794f1f2b005c44a8d8c8110ad700d79677  Packages/WhoopProtocol/Sources/WhoopProtocol/SetClockPayload.swift
e8dc0d4193827134286ca5a9dc2cf1524ab1bfda  Packages/WhoopProtocol/Sources/WhoopProtocol/StrapClaim.swift
7d0d4a901e5e42f717dc9db9abb2f9bdeab84614  Packages/WhoopProtocol/Sources/WhoopProtocol/StrapSharing.swift
44fcf5db7e6b8cdec30a4966b92391d610613a48  Packages/WhoopProtocol/Sources/WhoopProtocol/Streams.swift
6b8b56fd8070dc879379ee3f8ad0497310f2c7fa  Packages/WhoopProtocol/Sources/WhoopProtocol/Values.swift
4f20a4e71d2170eeea08f0ed097012da47035150  Packages/WhoopProtocol/Sources/WhoopProtocol/VersionCheck.swift
50d38d5d7e9ab47cdb800283f12a1ef9425b2064  Packages/WhoopProtocol/Sources/WhoopProtocol/Whoop4HelloSerial.swift
053c85730cde3584c962bb528fd4291a71d360a9  Packages/WhoopProtocol/Sources/WhoopProtocol/Whoop5Config.swift
f0f8b84e0d7f2857ec439aa4c3aa6e55ae612c8f  Packages/WhoopProtocol/Sources/WhoopProtocol/Whoop5Ecg.swift
3cfca19356bc01bb3d717788b973b55ab874ed22  Packages/WhoopProtocol/Sources/WhoopProtocol/Whoop5EcgProbe.swift
2f6419b20054fcc5b3f775149298e4c8ba1822d2  Packages/WhoopProtocol/Sources/WhoopProtocol/Whoop5EcgReading.swift
fd0937855bbe2ba7c7f7ed33aa83d7e420428cdc  Packages/WhoopProtocol/Sources/WhoopProtocol/Whoop5RR.swift
b4192317822ad2facb8653f9b27b26e5036dc0b7  Packages/WhoopProtocol/Sources/WhoopProtocol/Whoop5RawImu.swift
ade45443363a8086ca99e419500d84cdaa2658e0  Packages/WhoopProtocol/Sources/WhoopProtocol/Whoop5RawOptical.swift
e02877bda28a233720edac42d622a19cac27613b  Packages/WhoopProtocol/Sources/WhoopProtocol/Whoop5Variant.swift
8a6cd729a9b315c047d771d988a08c63486fba6c  Packages/WhoopProtocol/Sources/whoop-decode/main.swift
0a4750c07b0700320dbaba970411b21525a0d7e4  Packages/WhoopProtocol/Sources/whoop-optical-experiment/main.swift
17a3e7a987cb7db2b1b47c6cec04ffa85c92cb64  Packages/WhoopProtocol/Sources/whoop-re/main.swift
20c57f16c946de1bda1e2890917ff12bdfebadb6  Packages/WhoopProtocol/Tests/WhoopProtocolTests/BadClockDiagnosticsTests.swift
30510755dc6c7b3f1928685dbb51ec035aae41d0  Packages/WhoopProtocol/Tests/WhoopProtocolTests/BatteryPackInfoTests.swift
1363948b38e340e76cd4572fd4b90d181b1e7584  Packages/WhoopProtocol/Tests/WhoopProtocolTests/BiometricStreamsParityTests.swift
4c4ecfd0d20109c05ebae43c8966d8d24c778f09  Packages/WhoopProtocol/Tests/WhoopProtocolTests/BodyLocationProbeTests.swift
fa69c9e30e06f3674dc0381f14a02d42ee5cc4ae  Packages/WhoopProtocol/Tests/WhoopProtocolTests/ChunkClockDiagTests.swift
a1dc11f6c0f7f082498bc3b2a8a9e3133776637e  Packages/WhoopProtocol/Tests/WhoopProtocolTests/DataRangeTests.swift
904c721d4a432beffb30005b2617cc38b9ec5a94  Packages/WhoopProtocol/Tests/WhoopProtocolTests/DecoderOracleTests.swift
c7a723993c9807c1fe4043375e67e162f3d0191a  Packages/WhoopProtocol/Tests/WhoopProtocolTests/DeepCaptureChannelsTests.swift
7a13b6cff4e0e9abd6ca102fb0ec63ab6b0cb596  Packages/WhoopProtocol/Tests/WhoopProtocolTests/DeviceConfigReadProbeTests.swift
f59effe3c8cd7a951643baaf4dcdaad378885d2a  Packages/WhoopProtocol/Tests/WhoopProtocolTests/DeviceConfigWriteGateTests.swift
e46711beccaa2170c330de7075b26ea3d895abe2  Packages/WhoopProtocol/Tests/WhoopProtocolTests/DeviceFamilyFramingTests.swift
7cf1133df89dc76e2d9610d5ae2bc3141eded747  Packages/WhoopProtocol/Tests/WhoopProtocolTests/DynAccelDiagTests.swift
729dcc164eabc0f49a35b8f1ead51657ec225149  Packages/WhoopProtocol/Tests/WhoopProtocolTests/EcgCommandAcknowledgementTests.swift
130e7bfe2590df686d4da120e115e4221dac7590  Packages/WhoopProtocol/Tests/WhoopProtocolTests/EcgReadingCompletionTests.swift
ab834509dc366fccc1365fb2517113985ee884b8  Packages/WhoopProtocol/Tests/WhoopProtocolTests/ExtendedBatteryProbeTests.swift
39fc76cf41c9615f5fe45d2dc62b0da3c6fc4d28  Packages/WhoopProtocol/Tests/WhoopProtocolTests/FTMSDecodeTests.swift
c9cad4a67ae2eafc889554394763f0a7f32567bd  Packages/WhoopProtocol/Tests/WhoopProtocolTests/FastPathParityTests.swift
137e99c186b6dba16d6c6b4623c669d73f0713c8  Packages/WhoopProtocol/Tests/WhoopProtocolTests/FeatureFlagProbeTests.swift
657bd66577953ea21bf5daf9ace1ae350d84c1d1  Packages/WhoopProtocol/Tests/WhoopProtocolTests/FirmwareGateDiagnosticTests.swift
c4ac05617ddb673bb59f06c0daa817eacc502b12  Packages/WhoopProtocol/Tests/WhoopProtocolTests/FitnessSensorDecodeTests.swift
80ae06181581c270b38ff65e48776da1d33a9486  Packages/WhoopProtocol/Tests/WhoopProtocolTests/FrameDiagnosticsTests.swift
a67023efd7e805ac139ca558eaf89d1d4863b1a7  Packages/WhoopProtocol/Tests/WhoopProtocolTests/FrameIntegrityOracleTests.swift
10f9492df1c0c00843e30683eb2fcf0b2df3b0b4  Packages/WhoopProtocol/Tests/WhoopProtocolTests/FrameIntegrityTests.swift
8e3804c7414055ed96b7376410a057e068c26d5a  Packages/WhoopProtocol/Tests/WhoopProtocolTests/FramingTests.swift
bed4d97fb7b016923ef71e2e739219c3348d735c  Packages/WhoopProtocol/Tests/WhoopProtocolTests/GenericHrProfileGateTests.swift
30f5a4843d96c9a14047850d7cc7e21138e151bc  Packages/WhoopProtocol/Tests/WhoopProtocolTests/HapticClockTests.swift
e429cf1f646117efead3db16c74db28f33687879  Packages/WhoopProtocol/Tests/WhoopProtocolTests/HelloIdentityProbeTests.swift
0a7d7213bac684792bdc9ddc8814ccdf7c10941a  Packages/WhoopProtocol/Tests/WhoopProtocolTests/HexTests.swift
185de527501b460a744c73f3de43de747ea43116  Packages/WhoopProtocol/Tests/WhoopProtocolTests/HistoricalLayoutSupportTests.swift
642537f83621db469b4cc59f4e4167e100121ae6  Packages/WhoopProtocol/Tests/WhoopProtocolTests/HistoricalMetaTests.swift
ccd6b825570e3d7b007c587037cdb13f0e224022  Packages/WhoopProtocol/Tests/WhoopProtocolTests/HistoricalStreamsParityTests.swift
d974f36a0ffd8784358353b2be7005b886a38760  Packages/WhoopProtocol/Tests/WhoopProtocolTests/HistoricalTimestampGateTests.swift
5ea4fcbb63527f18d82709e7db1d30caec0a0666  Packages/WhoopProtocol/Tests/WhoopProtocolTests/HistoricalV24Tests.swift
f3f0119718738d0ed7bbdf74ec42ec99baf1cc59  Packages/WhoopProtocol/Tests/WhoopProtocolTests/InterpreterEnvelopeTests.swift
60b1789a2120252cd31ac762a75c642aa98175ec  Packages/WhoopProtocol/Tests/WhoopProtocolTests/LiveSessionHapticsTests.swift
d6b1fe942aa3e2a197484b7cc8c13bbe35272477  Packages/WhoopProtocol/Tests/WhoopProtocolTests/OpticalExperimentAnalysisTests.swift
bf42a2789ad4e864063f4b3894d51f09ce13061a  Packages/WhoopProtocol/Tests/WhoopProtocolTests/OuraRedrainCollapseTests.swift
f114aa15205a83abe8cfed08e5e8bc1d61d11cd8  Packages/WhoopProtocol/Tests/WhoopProtocolTests/ParityTests.swift
94ece18c308e9a774c0d07e2af4f0cee8958a4b9  Packages/WhoopProtocol/Tests/WhoopProtocolTests/PostHooksTests.swift
c3ba42fc565c91528b5c0d2e8fdca43a764edf9a  Packages/WhoopProtocol/Tests/WhoopProtocolTests/PpgHrTests.swift
71e8145e403ef5ad97f7f80c8260e001b53e9ade  Packages/WhoopProtocol/Tests/WhoopProtocolTests/PuffinCaptureTests.swift
7ac53b189e90ddeeda65fa7a8ec24e0152618c45  Packages/WhoopProtocol/Tests/WhoopProtocolTests/R22DisableTests.swift
77b5351bce57e66d96ce20b7079d28dc1cfed304  Packages/WhoopProtocol/Tests/WhoopProtocolTests/RRStableSortTests.swift
cd29a06322d07277fb306152cd409369e9dd92fd  Packages/WhoopProtocol/Tests/WhoopProtocolTests/ReToolsTests.swift
f673284390d294ca145610015416a0ad8ad07417  Packages/WhoopProtocol/Tests/WhoopProtocolTests/ReassemblerTests.swift
a58619a1df1d0b53fc394a0d8f0faf0cdf62ea7d  Packages/WhoopProtocol/Tests/WhoopProtocolTests/RegistryModelFamilyTests.swift
5d50d38de0da01a2fb3300c2b4b1a1be0b18a86a  Packages/WhoopProtocol/Tests/WhoopProtocolTests/RejectedHistoryTests.swift
0ff861a11143c9895298aa6465adfc0ccc9284d6  Packages/WhoopProtocol/Tests/WhoopProtocolTests/Resources/biometric_streams_golden.json
7f838c69bbac7c9949485c27bd3781dd12731828  Packages/WhoopProtocol/Tests/WhoopProtocolTests/Resources/decoder_oracle.json
1f49223893a0804ba98655227108841ad7f1efb7  Packages/WhoopProtocol/Tests/WhoopProtocolTests/Resources/frame_integrity_oracle.json
65b1778360b2f08e40359fc95cf346c585b5a816  Packages/WhoopProtocol/Tests/WhoopProtocolTests/Resources/frames.json
eff168a8be48eb2c8dd60055ab8e938cc2c824cf  Packages/WhoopProtocol/Tests/WhoopProtocolTests/Resources/golden.json
c6a73c7aeec74e59cc27865707bd04445ccfb5f3  Packages/WhoopProtocol/Tests/WhoopProtocolTests/Resources/historical_frames.json
0c06ea98329ea8411640567a64d6fbe485c54e2d  Packages/WhoopProtocol/Tests/WhoopProtocolTests/Resources/historical_golden.json
ab3163e7a7dca37e78049d7adc1e36326dead3df  Packages/WhoopProtocol/Tests/WhoopProtocolTests/Resources/r20_optical_oracle.json
fb8901057fd9d471926227fbbe3bfcc2eaa3fc76  Packages/WhoopProtocol/Tests/WhoopProtocolTests/Resources/streams_golden.json
d468c96f9f6a577516ad08f3cac31c1549224fb5  Packages/WhoopProtocol/Tests/WhoopProtocolTests/Resources/whoop5_rr_oracle.json
0d1becb2ff3ace0635cdb74c79e8e44c44846ee6  Packages/WhoopProtocol/Tests/WhoopProtocolTests/RrBatchTimestampsTests.swift
02c635ddac254aecbbb8f619308ffb5640591cae  Packages/WhoopProtocol/Tests/WhoopProtocolTests/ScanAdvertisementSummaryTests.swift
4fee84e970a82aae8b0e93ceb3399ac41c63fbcc  Packages/WhoopProtocol/Tests/WhoopProtocolTests/SchemaTests.swift
57278b8f2e953910046e6cef59453f658d9b4d3c  Packages/WhoopProtocol/Tests/WhoopProtocolTests/SetClockPayloadTests.swift
523fda90533f1a45262fc5095db1f38b81376aa3  Packages/WhoopProtocol/Tests/WhoopProtocolTests/SkinTempConversionTests.swift
a0f735540b46ea4e4823f5dab2286e7d57fde90d  Packages/WhoopProtocol/Tests/WhoopProtocolTests/SmokeTests.swift
d73a64f99a6d38cf12ca0e21f6a70cbbaa4d74dd  Packages/WhoopProtocol/Tests/WhoopProtocolTests/StandardHRContactTests.swift
99baeb9e9c084b3cbb49c02caabb1c6db5532c4e  Packages/WhoopProtocol/Tests/WhoopProtocolTests/StrapClaimTests.swift
94e1494f4b846ca20e8119926ab5ebf7fa9ed17d  Packages/WhoopProtocol/Tests/WhoopProtocolTests/StrapSharingTests.swift
503e4dd539c14e5b7667fa2849d39fd4939b2842  Packages/WhoopProtocol/Tests/WhoopProtocolTests/StreamsParityTests.swift
9ceadfd58613ec16c48423803b730ae5d2d90694  Packages/WhoopProtocol/Tests/WhoopProtocolTests/StreamsTests.swift
1c2e8310b5d2334967098fcd5bd6389f2dbac5f2  Packages/WhoopProtocol/Tests/WhoopProtocolTests/UnhandledPacketTypeTests.swift
05f9f1da1794e418739c8754c5efceefdfdf068b  Packages/WhoopProtocol/Tests/WhoopProtocolTests/UnmappedHistoricalLayoutTests.swift
a99f7d14031f878f82b6bcd0432035db3feca293  Packages/WhoopProtocol/Tests/WhoopProtocolTests/ValuesTests.swift
72676950434a5a9011f8aa6bf16c3b38198486a2  Packages/WhoopProtocol/Tests/WhoopProtocolTests/VersionCheckTests.swift
7122ab0fadb0ede6df01712fccced3ff4c85b3b4  Packages/WhoopProtocol/Tests/WhoopProtocolTests/Whoop4HelloSerialTests.swift
ab5a596efa677ba7126aa9c5e28a49dd10b44146  Packages/WhoopProtocol/Tests/WhoopProtocolTests/Whoop4HistoricalV24HardwareTests.swift
c5bad91e4324bbf0228b6091230d14976fc020d1  Packages/WhoopProtocol/Tests/WhoopProtocolTests/Whoop4HistoricalV25PpgTests.swift
91d60dc75601114cdeb4f070adcb0b514d1c1744  Packages/WhoopProtocol/Tests/WhoopProtocolTests/Whoop4HistoricalV25Tests.swift
9ec783eb25f9d95102e395e85d4b9b087f435633  Packages/WhoopProtocol/Tests/WhoopProtocolTests/Whoop4ResponseResultTests.swift
eaaeb3a7e6180a5e511422732400b1e9ab6ccd87  Packages/WhoopProtocol/Tests/WhoopProtocolTests/Whoop5CommandResponseTests.swift
8866d1a319b0813c7fc361fa78f1133e1d08432d  Packages/WhoopProtocol/Tests/WhoopProtocolTests/Whoop5ConfigTests.swift
5287eef21f1ba8400993e49b2ee80f9774539826  Packages/WhoopProtocol/Tests/WhoopProtocolTests/Whoop5ConsoleLogsTests.swift
8da7fc08be4c7e119a9b620cce7452cf7dd345bd  Packages/WhoopProtocol/Tests/WhoopProtocolTests/Whoop5EcgHistoricalStorageTests.swift
718b79e0c80648af5bbbda6f5ab9a0047202ed48  Packages/WhoopProtocol/Tests/WhoopProtocolTests/Whoop5EcgProbeWindowTests.swift
48ba51f64070eee85c630959cb9765e125b30959  Packages/WhoopProtocol/Tests/WhoopProtocolTests/Whoop5EcgR16Tests.swift
27cd2e351b89426033840a2d1d0c2fded8e76f99  Packages/WhoopProtocol/Tests/WhoopProtocolTests/Whoop5EcgRawRecordTests.swift
6637ed2f54caae255814de2abde76292166a68e3  Packages/WhoopProtocol/Tests/WhoopProtocolTests/Whoop5EcgReadingTests.swift
e5cfd23dcbaa8fcb9d5452d9cb3d7acc326cc0d1  Packages/WhoopProtocol/Tests/WhoopProtocolTests/Whoop5EcgTests.swift
8f174d752aad087edc28aef6928dbe92e0118ac1  Packages/WhoopProtocol/Tests/WhoopProtocolTests/Whoop5EventTests.swift
4add1e6c93216dadb6cc4eb4c5c2d9cf0a217e49  Packages/WhoopProtocol/Tests/WhoopProtocolTests/Whoop5HistoricalTests.swift
321e4696b1d1f3aab6e1ee74f2473b8ef9ce11e6  Packages/WhoopProtocol/Tests/WhoopProtocolTests/Whoop5HistoricalV2021Tests.swift
1f981970708175749438f1148a6ff9f50e0c644d  Packages/WhoopProtocol/Tests/WhoopProtocolTests/Whoop5PpgWaveformTests.swift
12e617e3222fd0bc741fe7dfd56fa7e07c17a1d4  Packages/WhoopProtocol/Tests/WhoopProtocolTests/Whoop5RRTests.swift
32bfefb99612fffa8ef89a65b990f65781dac191  Packages/WhoopProtocol/Tests/WhoopProtocolTests/Whoop5RawImuTests.swift
156a234ce64fc5bd94ddb9549ed6e62110724941  Packages/WhoopProtocol/Tests/WhoopProtocolTests/Whoop5RawOpticalTests.swift
fc3fc0aab96a17a631fa2452a5f8d1f769eb89b0  Packages/WhoopProtocol/Tests/WhoopProtocolTests/Whoop5RealtimeTests.swift
3ec73fb17d642cfc8e13cdcf7805ed64e8fd4807  Packages/WhoopProtocol/Tests/WhoopProtocolTests/Whoop5VariantTests.swift
4c4075a24420cd976b3bb92b9322927a45039556  Packages/WhoopStore/Sources/WhoopStore/ActivityCandidateStore.swift
206f5997134e2ff5c5afed33e15bf480f921f561  Packages/WhoopStore/Sources/WhoopStore/ActivitySuggestionAnswerStore.swift
44f34df7fa858388a7f2e7610ee3da29fc6c1dcb  Packages/WhoopStore/Sources/WhoopStore/AnalysisInputRevision.swift
42e256a6499eb53bd7324f138c21bd44a19c7635  Packages/WhoopStore/Sources/WhoopStore/AppleStepHourStore.swift
cff3c09184e80a34cabf3db95779df90b032f904  Packages/WhoopStore/Sources/WhoopStore/BackupProvenance.swift
95cf47a8612d2acce5e506d8c9496309b9c7f68c  Packages/WhoopStore/Sources/WhoopStore/BackupSettings.swift
b3b2a5fa623550cf7942b3108dff3f666d47572b  Packages/WhoopStore/Sources/WhoopStore/BackupSnapshot.swift
d92f7225ba8db35ca3977df11227f5ab3cc086fd  Packages/WhoopStore/Sources/WhoopStore/BodyWeightStore.swift
2a6af70bcb679aa37ba2e04721075d1d45341404  Packages/WhoopStore/Sources/WhoopStore/ClockRef.swift
1716be056403923255d6fce3edaf980bd599fff1  Packages/WhoopStore/Sources/WhoopStore/Cursors.swift
6b352892084ff2e7e1d226594c3039c8265e9565  Packages/WhoopStore/Sources/WhoopStore/Database.swift
ee8a2c0899aa8e7244621d48f41f2e9854c9dc0b  Packages/WhoopStore/Sources/WhoopStore/DatabaseIntegrity.swift
0767ae96d21e23ea6dbadab487c155491d58cfb4  Packages/WhoopStore/Sources/WhoopStore/DayScanFingerprint.swift
0b96543bb53127981cb16d0f4789c8b94ab79385  Packages/WhoopStore/Sources/WhoopStore/DeviceBrandCatalog.swift
cc3d390b4c1f72e37c0884befc06b973b0b7643e  Packages/WhoopStore/Sources/WhoopStore/DeviceRegistryStore.swift
288206bfa9282c6abeca65728c24d29dc5e5f589  Packages/WhoopStore/Sources/WhoopStore/DismissedSleepSpans.swift
320d36d9cc4b9c4a8fb3650cb5b5340c3f0e6869  Packages/WhoopStore/Sources/WhoopStore/EcgReadingStore.swift
5e253cca2603b5ed3253dcf5a9335fe85a8f51fa  Packages/WhoopStore/Sources/WhoopStore/EnergyCalibrationModelStore.swift
83825c88c804c43cdc4192277d08211617987834  Packages/WhoopStore/Sources/WhoopStore/EnergyCalibrationStore.swift
76fbb9b61d879bdcaaf4ee1830322c9048b29e0e  Packages/WhoopStore/Sources/WhoopStore/FoodLogStore.swift
0ee0189943b0664e6b2411d18a84c5c791b0064f  Packages/WhoopStore/Sources/WhoopStore/GoalPreferenceState.swift
e2698bee8f6a6048c80fc7e747363369aef19a4b  Packages/WhoopStore/Sources/WhoopStore/HealthBodyMeasurementsStore.swift
dfcb44d563ce004471f81e1f99546a3e552c18be  Packages/WhoopStore/Sources/WhoopStore/HealthImportSnapshotStore.swift
bbe88f7d332acba8e071f7d63d1da9efc6b9effe  Packages/WhoopStore/Sources/WhoopStore/HealthSyncState.swift
dc3775dffd5eb5e132d0519891b6408b835dcdd3  Packages/WhoopStore/Sources/WhoopStore/HealthSyncStore.swift
1cac1fbf5f9fbf50c12fe2bd5188458770bb6631  Packages/WhoopStore/Sources/WhoopStore/HevyModels.swift
26b947dd5cd8e02a4591c1bd2e38a20ec12829a8  Packages/WhoopStore/Sources/WhoopStore/HevyStore.swift
6d921cd892a90d1715267dd4fc34fcdecece94d9  Packages/WhoopStore/Sources/WhoopStore/HostInputLanes.swift
98a37f692b897917e22943e566f83acabb96b5fd  Packages/WhoopStore/Sources/WhoopStore/HostInputOwnership.swift
f3a2e23caa40c033604f1a31ac0060f582de1a71  Packages/WhoopStore/Sources/WhoopStore/HypnogramCoverage.swift
9b272faf9d0136c2879e856687d8c691e49f8159  Packages/WhoopStore/Sources/WhoopStore/JournalWorkoutAppleCache.swift
f5f8fc9305b94e218111cf5ee99e2975fe65dfec  Packages/WhoopStore/Sources/WhoopStore/LabMarkerStore.swift
3780a320e538155d012b8a0bd37b1eda81320592  Packages/WhoopStore/Sources/WhoopStore/LiftLogStore.swift
68d6f6e4d963cce9f4ebe9a9e8525a154ecd74c9  Packages/WhoopStore/Sources/WhoopStore/LiftMuscle.swift
d64943c8a6605bae3e7d747fb085cc6e1cdfe498  Packages/WhoopStore/Sources/WhoopStore/LiveSessionStore.swift
68ed7adb53dbd31eed60cb5bc1a5ae90b8f9b744  Packages/WhoopStore/Sources/WhoopStore/MetricSeriesStore.swift
9b9294de3214bf0f289f9d6850915c7fca80fb93  Packages/WhoopStore/Sources/WhoopStore/MetricsCache.swift
13e36dec4524a21d2a3b6a59fd5ab44ec07dfe05  Packages/WhoopStore/Sources/WhoopStore/MuscleRecoveryStore.swift
6067c62e939fa0c01de45f1a0d09c62f925c0367  Packages/WhoopStore/Sources/WhoopStore/OuraActivityDumpLine.swift
feec1314ad7f36fda59abcd59e36b74facfb2f8d  Packages/WhoopStore/Sources/WhoopStore/OuraMotionDumpLine.swift
a6a3447d83599283d5aaa9245cf679eed09651e7  Packages/WhoopStore/Sources/WhoopStore/OuraRawDumpLine.swift
3154a837e095986b65b99c9fdb8054127af04451  Packages/WhoopStore/Sources/WhoopStore/OuraRawStore.swift
890e1d6b8b20ae19aeceb8db54d56e9511af4f35  Packages/WhoopStore/Sources/WhoopStore/OuraRealStepsDumpLine.swift
1eb759573a7902c6f6b0c4a326eb5f370ba4c541  Packages/WhoopStore/Sources/WhoopStore/OuraRespScale.swift
2c7888543d5ac005b1e2bea23058727175361cf9  Packages/WhoopStore/Sources/WhoopStore/OuraRingEpochScan.swift
e518ff945ba453e7673ab0ba702f6da7d8b2843b  Packages/WhoopStore/Sources/WhoopStore/OuraSerialIdentity.swift
5e04009b4019f705a3a46f814d0c858e152f812d  Packages/WhoopStore/Sources/WhoopStore/OuraSidecarGenerations.swift
70445f329e1b4ede7b5b6df090d5d21a7b08f79b  Packages/WhoopStore/Sources/WhoopStore/PairedDevice.swift
b0742f869d5c17962f3987134e3b66364253a871  Packages/WhoopStore/Sources/WhoopStore/RRTransportReconciler.swift
f314680dff640d36fb8e3e0772f9cea808767849  Packages/WhoopStore/Sources/WhoopStore/RawOutbox.swift
5556d30c7605d235c8a770df22e1f9be22f8a413  Packages/WhoopStore/Sources/WhoopStore/Reads.swift
bb1f8c4f9e1cdb73b5217e2fb04942fbb7ba2824  Packages/WhoopStore/Sources/WhoopStore/RestoredStrapIdentity.swift
2b3b1752d243b243c598e7e0fd5ad0a9df3e1aad  Packages/WhoopStore/Sources/WhoopStore/RoomStoreAdoption.swift
78cb7566b36dbecf90eb1bfeab8cd14f42517dba  Packages/WhoopStore/Sources/WhoopStore/ScoreInputProvenanceStore.swift
c994b861957551948375aea38ff885ff1ef96fe3  Packages/WhoopStore/Sources/WhoopStore/SleepMerge.swift
279b0cbb622b538d929ee81cdf87188ad8b8d3d5  Packages/WhoopStore/Sources/WhoopStore/SleepSessionDedup.swift
492d2390c7fd4028d04119b9649c1c50593e09b5  Packages/WhoopStore/Sources/WhoopStore/SourceIdentity.swift
044c9784378caa2eb2dbcdae989662af05beb8ac  Packages/WhoopStore/Sources/WhoopStore/StandardHRMapping.swift
866a60d421fc0e26cef177ff27841bc04ed89eaf  Packages/WhoopStore/Sources/WhoopStore/StepMinuteReads.swift
3c8e1aed82849a998238e2cc8c7bd3d6fd78a1fe  Packages/WhoopStore/Sources/WhoopStore/StoreProbeCounts.swift
a609c4d65efc2e8e6d157fab2553ae717a5cd01e  Packages/WhoopStore/Sources/WhoopStore/StreamStore.swift
b4d47483594db0fb5299b9caf75cbdf32bc85792  Packages/WhoopStore/Sources/WhoopStore/TimestampHeal.swift
6f222775c36b10b9f6a0988126df4769946cfd99  Packages/WhoopStore/Sources/WhoopStore/TrainingSessionLoadStore.swift
755c22a6c0e2c9894f212f708c5f01b4e20d65ed  Packages/WhoopStore/Sources/WhoopStore/TrainingSessionRatingStore.swift
dc42671824eaa803a93ede8d941ca1e741fe4e42  Packages/WhoopStore/Sources/WhoopStore/TrainingSessionStore.swift
18eb7b73b571393920e5b7503c9c94d8aebb9a07  Packages/WhoopStore/Sources/WhoopStore/UpstreamMigrationBridge.swift
75740d221f94ae5b571a3bc5d611ce01d57c6182  Packages/WhoopStore/Sources/WhoopStore/V18Aux.swift
1702aea37cf2dcc70d00454cdc7cc63303cc78df  Packages/WhoopStore/Sources/WhoopStore/Whoop5RRReadPolicy.swift
a877592b4a295ab3168ce819c2765521befeb7ea  Packages/WhoopStore/Sources/WhoopStore/WhoopDailyEnergyStore.swift
0c0c2de349ef80b79b3a7e2250849eebbdb77f56  Packages/WhoopStore/Sources/WhoopStore/WhoopLiveCapabilities.swift
79c731323d4d0e623617d96834835694f9058493  Packages/WhoopStore/Sources/WhoopStore/WhoopRowFold.swift
0be410f1e24e1afe8f6a290a9f905af983365d0b  Packages/WhoopStore/Sources/WhoopStore/WhoopSerialIdentity.swift
175bc763139c71325c8ba25c8cbe899f2322e533  Packages/WhoopStore/Sources/WhoopStore/WhoopStore.swift
a726bda0042cd6146b8d585fb1afa3194d4ece0d  Packages/WhoopStore/Sources/WhoopStore/WorkoutElevationStore.swift
0b3f7387657cbd0bd6b89637c2b2f5f658eff72b  Packages/WhoopStore/Sources/WhoopStore/WorkoutEnergySourceStore.swift
4f8e257df0b6b1b23249ec866e411678134b1017  Packages/WhoopStore/Sources/WhoopStore/WorkoutHeartRateFillStore.swift
71c1c5cba393b52591c0c8abed2d1a80e0856cdc  Packages/WhoopStore/Sources/WhoopStore/WorkoutRecordingStore.swift
28a941f205b2cb81ae018e88d80347aecf89d9e7  Packages/WhoopStore/Tests/WhoopStoreTests/ActivityCandidateStoreTests.swift
1eac8fdc07f34078dbf93c083e9ec9c10bd97f87  Packages/WhoopStore/Tests/WhoopStoreTests/ActivitySuggestionAnswerStoreTests.swift
b457ded32e138d881f31d18e7a3e67026a647c70  Packages/WhoopStore/Tests/WhoopStoreTests/AnalysisInputChangeTests.swift
406bd2a42c2d80e7f4270f81e77f5dace4ebe89f  Packages/WhoopStore/Tests/WhoopStoreTests/AndroidDaoColumnsTests.swift
a3bedb49cbf7958ac4776e11c0d46d6dc27e9949  Packages/WhoopStore/Tests/WhoopStoreTests/AppleStepHourStoreTests.swift
823ae93522f925f655b940f64d6655721556b022  Packages/WhoopStore/Tests/WhoopStoreTests/BackupProvenanceTests.swift
0d6c89b6b4baf912f177622f8f7e1a841285f1a8  Packages/WhoopStore/Tests/WhoopStoreTests/BackupSettingsTests.swift
aea9545713bd0b2a444ec4f1924ef10466e06f75  Packages/WhoopStore/Tests/WhoopStoreTests/BiometricStreamTests.swift
3f1196a812c179c6b85b5ecc360c6fcd5b0f87f9  Packages/WhoopStore/Tests/WhoopStoreTests/BodyWeightStoreTests.swift
e0b2decdf62a8153ab152c7ce855453b28d79413  Packages/WhoopStore/Tests/WhoopStoreTests/CursorConditionalWriteTests.swift
053b912ae424c0e19c1e4d146d2e554f881bc739  Packages/WhoopStore/Tests/WhoopStoreTests/CursorTests.swift
752601e119be70610e8e31803ecf6fabc8ebfb5b  Packages/WhoopStore/Tests/WhoopStoreTests/DailyMetricLastVitalsDayTests.swift
756f592a7210e5b72dce3569563857cba1b830b9  Packages/WhoopStore/Tests/WhoopStoreTests/DailySkinTempAbsoluteTests.swift
01d3244be1714de196ab90ecb719fb892a08dd08  Packages/WhoopStore/Tests/WhoopStoreTests/DatabaseIntegrityTests.swift
8b325d5ac8c92a8e56d4551b6983231f801027bc  Packages/WhoopStore/Tests/WhoopStoreTests/DatabasePoolConcurrencyTests.swift
0fb02ab19d11235f231f422fefa65dcdd0c2dc16  Packages/WhoopStore/Tests/WhoopStoreTests/DayScanFingerprintTests.swift
1fcc9e40385d0a61b5bbb93d5ffc191c64887e5f  Packages/WhoopStore/Tests/WhoopStoreTests/DayScanReuseEquivalenceTests.swift
1f45117dac26ee69c7af508e8d6acdc64be6ab91  Packages/WhoopStore/Tests/WhoopStoreTests/DayStreamFingerprintOneWalkTests.swift
25f4f8819cbfaf4f3e5d9570ac0f007b8c085986  Packages/WhoopStore/Tests/WhoopStoreTests/DeepCaptureChannelsTests.swift
baa0c8025be627857f7c0c0eb4db5b8fbe1af686  Packages/WhoopStore/Tests/WhoopStoreTests/DeviceBrandCatalogTests.swift
300a049a1e037963cc632e192e01aa3eec4c4eec  Packages/WhoopStore/Tests/WhoopStoreTests/DeviceRegistryStoreTests.swift
52a0e08ead42d6ce4183ce596feb606989afb629  Packages/WhoopStore/Tests/WhoopStoreTests/DismissedSleepDedupInteractionTests.swift
17bbea77d44421c82d80a30e4fb3221a4e5c9766  Packages/WhoopStore/Tests/WhoopStoreTests/DismissedSleepSpansTests.swift
a5acdbc2e4538079055e2a1c0205f7cd3010630d  Packages/WhoopStore/Tests/WhoopStoreTests/EcgReadingStoreTests.swift
b387d7780496bace468b198cf2f2a3d738f46029  Packages/WhoopStore/Tests/WhoopStoreTests/EcgWaveformSampleTests.swift
276332deeab245c092357d291ee25af6df5d0a17  Packages/WhoopStore/Tests/WhoopStoreTests/EnergyCalibrationModelStoreTests.swift
099afcf1690d6019aca9606d01607315be53eace  Packages/WhoopStore/Tests/WhoopStoreTests/EnergyCalibrationStoreTests.swift
006d4cf67c8673ffd25eee9bedfe0ac7ef9d8237  Packages/WhoopStore/Tests/WhoopStoreTests/FoodLogStoreTests.swift
743201b7f6fc97401813d845d97b31584ce5907c  Packages/WhoopStore/Tests/WhoopStoreTests/ForeignDatabaseQuarantineTests.swift
71c33537c4fafa47eafa558d274822753492ba8b  Packages/WhoopStore/Tests/WhoopStoreTests/GoalPreferenceStateTests.swift
20c38a42622d1c9cd5a976642660d95792bd9800  Packages/WhoopStore/Tests/WhoopStoreTests/GravityWitnessTests.swift
8d2697e841d501a8be5d929437eef2b77d97e8cd  Packages/WhoopStore/Tests/WhoopStoreTests/HealthSyncStoreTests.swift
59718f912da7721ed274397e5edc92697bcc6592  Packages/WhoopStore/Tests/WhoopStoreTests/HevyMuscleGroupTaxonomyTests.swift
f56c054c610a11a0260b1224dae37284686db6b4  Packages/WhoopStore/Tests/WhoopStoreTests/HevyStoreTests.swift
f2454b56083b414a6d147087244d129fe4e1780a  Packages/WhoopStore/Tests/WhoopStoreTests/HostInputLanesTests.swift
7dac46608f4bd99dadf794d6b9ebc2236917423f  Packages/WhoopStore/Tests/WhoopStoreTests/HostInputOwnershipTests.swift
c6682befe3b1f1ba6f081bab0d886ded47ec690f  Packages/WhoopStore/Tests/WhoopStoreTests/HypnogramCoverageTests.swift
c35754065f836b7ecb2dec052e04479a2b10bd7b  Packages/WhoopStore/Tests/WhoopStoreTests/InsertTests.swift
df3a6e454001bac2982b70d09873dd1b2828a685  Packages/WhoopStore/Tests/WhoopStoreTests/JournalWorkoutAppleCacheTests.swift
7a9d0b528ade4d6e69349c547e2bc27d89ddff08  Packages/WhoopStore/Tests/WhoopStoreTests/LabMarkerStoreTests.swift
5d93d3e475f6662c5b6a9a3f2b91a9f62d2566d7  Packages/WhoopStore/Tests/WhoopStoreTests/LatestSampleTests.swift
7d701cc052aa44ab6f072b4733bb2b16e814ab27  Packages/WhoopStore/Tests/WhoopStoreTests/LiftLogStoreTests.swift
ef01e832157649adc0b27695589a89d0f48b031e  Packages/WhoopStore/Tests/WhoopStoreTests/LiveSessionStoreTests.swift
ce9cbdb1b08d5383c905605ca4972e00be6c3472  Packages/WhoopStore/Tests/WhoopStoreTests/MetricSeriesStoreTests.swift
9762c7812f69cc235a825f5fffe765d193c465dc  Packages/WhoopStore/Tests/WhoopStoreTests/MetricsCacheTests.swift
980ef0bdc54ddaf17f83b2f5fb19432e579124b3  Packages/WhoopStore/Tests/WhoopStoreTests/MigrationTests.swift
0b5acba21e348ad535747d92c276f918d131f585  Packages/WhoopStore/Tests/WhoopStoreTests/MuscleRecoveryStoreTests.swift
79ee1f8136e2155d3cacce8f46bc32b4ac514067  Packages/WhoopStore/Tests/WhoopStoreTests/OuraActivityDumpLineTests.swift
77a4558cecca4a223f12617d318b2e214bdaee0a  Packages/WhoopStore/Tests/WhoopStoreTests/OuraMotionDumpLineTests.swift
4a728455f5c0fd2d3a19222ff8e84e41624054ec  Packages/WhoopStore/Tests/WhoopStoreTests/OuraRawDumpLineTests.swift
843261d94e2156cbf9ef7be1c1eae2c0e44a4794  Packages/WhoopStore/Tests/WhoopStoreTests/OuraRawStoreTests.swift
badfe2816ac214ee5c8fcd50c1fcfe9e2886721a  Packages/WhoopStore/Tests/WhoopStoreTests/OuraRealStepsDumpLineTests.swift
1f8edae98e5414d6d18a01dd187863a9d4538736  Packages/WhoopStore/Tests/WhoopStoreTests/OuraRespScaleTests.swift
f3a53a1d14a94a8577906ae7f7acec109986cb1f  Packages/WhoopStore/Tests/WhoopStoreTests/OuraRingEpochScanTests.swift
dbad703941e92fb4d9f3a29f8b3245f237bac932  Packages/WhoopStore/Tests/WhoopStoreTests/OuraSerialIdentityTests.swift
7ea6ff4727e563a892f60b1f7847af3df6f831d3  Packages/WhoopStore/Tests/WhoopStoreTests/OuraSidecarGenerationsTests.swift
15ee37a58894c7c00e7870607f718813bf4f5e7c  Packages/WhoopStore/Tests/WhoopStoreTests/PairedDeviceTests.swift
32f18b290fcd6868fb3b484f140ac8f5e9bd1b17  Packages/WhoopStore/Tests/WhoopStoreTests/PpgHrSampleTests.swift
97972c93794028dc2622f8abcea6254b1a017bdc  Packages/WhoopStore/Tests/WhoopStoreTests/PpgWaveformSampleTests.swift
97b624e0a9291441a49f9a6897e6e32576f12964  Packages/WhoopStore/Tests/WhoopStoreTests/PruneTests.swift
dca073dd8b2027f2cea8197154ef60de3f0fa7ba  Packages/WhoopStore/Tests/WhoopStoreTests/RRTransportReconcilerTests.swift
cdcfe34e338f58be625cc2b3537bd0214656a8ef  Packages/WhoopStore/Tests/WhoopStoreTests/RawOutboxTests.swift
1cb3d924304b61ba50a6155aeb5d9c067fe75055  Packages/WhoopStore/Tests/WhoopStoreTests/ReadOnlyStoreTests.swift
8a75cf689572b3f4695091df60d62d9d28f43c52  Packages/WhoopStore/Tests/WhoopStoreTests/ReadTests.swift
7536b998b45b50fd439a4161658b23c25577fcdb  Packages/WhoopStore/Tests/WhoopStoreTests/Resources/schema_oracle.json
ec73b0b84447b2a82a102f0f757c22f4158275f1  Packages/WhoopStore/Tests/WhoopStoreTests/Resources/upstream_v11_5_0_store.sql
71f54ce0ba4767b408e2b0b87d72bf33fd04780f  Packages/WhoopStore/Tests/WhoopStoreTests/Resources/upstream_v11_7_0_store.sql
5c2b998f88cfa9f4880e0c39d2ee9336209f5ab3  Packages/WhoopStore/Tests/WhoopStoreTests/RoomStoreAdoptionTests.swift
aebc876c9a85fb22461463a82126f806b57a0f11  Packages/WhoopStore/Tests/WhoopStoreTests/RrFutureQuarantineTests.swift
6e01dff3412fa027f5a9d49f6df1164b1a69d0e7  Packages/WhoopStore/Tests/WhoopStoreTests/RrSourceChannelTests.swift
d8f6b86b2ebb83e5c524c135bab648d31bf4e7ba  Packages/WhoopStore/Tests/WhoopStoreTests/ScaffoldTests.swift
62a2ea298b81862516fa32acee33b89f7a3de15b  Packages/WhoopStore/Tests/WhoopStoreTests/SchemaOracleTests.swift
39d780d2a24e39b4d2e76178a63ea9ebaf9a263f  Packages/WhoopStore/Tests/WhoopStoreTests/ScoreInputProvenanceStoreTests.swift
fe48bb19100982915cc3c7f67d845b92ab173797  Packages/WhoopStore/Tests/WhoopStoreTests/SensorWriteSeqTests.swift
90c65607f410c9c499ab7622764f82e3e4e052dd  Packages/WhoopStore/Tests/WhoopStoreTests/SleepDeleteUndoStoreTests.swift
0c5f4b23df2fa7e0f43744c94b3591bff383af59  Packages/WhoopStore/Tests/WhoopStoreTests/SleepMergeTests.swift
1a3175571743828baa9db0b88c71ceda761eb9f0  Packages/WhoopStore/Tests/WhoopStoreTests/SleepMotionStateTests.swift
0070ad51939dac19ec4fd7bbed03470c19293fff  Packages/WhoopStore/Tests/WhoopStoreTests/SleepSessionDedupTests.swift
20dddd32c0c90a780b0095b6434e340e1b846586  Packages/WhoopStore/Tests/WhoopStoreTests/SleepStateSampleTests.swift
05bc1bf87af894e88f824a7154a07a7dd234051c  Packages/WhoopStore/Tests/WhoopStoreTests/SourceIdentityTests.swift
5163a3d199afa53e49c7c18a2727506cd897eab5  Packages/WhoopStore/Tests/WhoopStoreTests/StandardHRMappingTests.swift
e5da67ae106b925ab52750a8ea14ce0d58abfd19  Packages/WhoopStore/Tests/WhoopStoreTests/StepSampleTests.swift
7417fa8e8e57cee335d298b019f7c9311583e260  Packages/WhoopStore/Tests/WhoopStoreTests/StoreProbeCountsTests.swift
78107de755b9617b90ce7469a66a8b58ef28a1b8  Packages/WhoopStore/Tests/WhoopStoreTests/SupersededDetectedSleepTests.swift
02e62958e8d0262046d9a00a77b793709356021a  Packages/WhoopStore/Tests/WhoopStoreTests/TimestampHealTests.swift
089b127542aa1fd6f39a9693d3ae6e3dc31e8c3a  Packages/WhoopStore/Tests/WhoopStoreTests/TrainingSessionLoadStoreTests.swift
e8cd0b9309b4d5fcde7aee0c00486f2e23104b6e  Packages/WhoopStore/Tests/WhoopStoreTests/TrainingSessionRatingStoreTests.swift
18e2cd96858288c2703a742c9457d41cf7632c14  Packages/WhoopStore/Tests/WhoopStoreTests/TrainingSessionStoreTests.swift
4da051ccd83a57963e2aff78fdabfdd30aa4f2de  Packages/WhoopStore/Tests/WhoopStoreTests/UpstreamStoreUpgradeTests.swift
bc9a1f051606b283995f01eb4c20ac7948de451e  Packages/WhoopStore/Tests/WhoopStoreTests/Whoop5RRStoreTests.swift
3f309bc43bd8ffe81b34d72c220f1efe9344f180  Packages/WhoopStore/Tests/WhoopStoreTests/Whoop5RrFillTests.swift
ddd5fe7902351f62dab5cac087e5333794fda963  Packages/WhoopStore/Tests/WhoopStoreTests/WhoopDailyEnergyStoreTests.swift
6935dc80e4b96e09eace9b9be09584be9aa6b26f  Packages/WhoopStore/Tests/WhoopStoreTests/WhoopLiveCapabilitiesTests.swift
2d7f5993cdb7395bd21c7118e622debac98c8ac5  Packages/WhoopStore/Tests/WhoopStoreTests/WhoopRowFoldTests.swift
00455f8b29bb8687059051fb0653bd301529a5c4  Packages/WhoopStore/Tests/WhoopStoreTests/WhoopSerialIdentityTests.swift
a7167adea387b81f501f1e183260a7e4b582b271  Packages/WhoopStore/Tests/WhoopStoreTests/WorkoutElevationStoreTests.swift
789b8912f2b090029ca29fd0a42f8f7c6d89c446  Packages/WhoopStore/Tests/WhoopStoreTests/WorkoutHeartRateFillStoreTests.swift
eca135a04862fede30954c1260356db0f7e882f1  Packages/WhoopStore/Tests/WhoopStoreTests/WorkoutRecordingStoreTests.swift
30341aa1b78066ce97ef7145683a4de793e6d304  android/.gitignore
14bf308facc576cb24462e4b8f4a3a6c94312603  android/README.md
2a7adcf47f059277fc75a5f4c1eb09222ba9393c  android/app/build.gradle.kts
01ef0ec7deeb4304669849b595788d8b24c6df0b  android/app/gradle.lockfile
451d72a12331c40e7cd9e73846f6ed95f15c8083  android/app/proguard-rules.pro
9208fd9049ec58e7466db267ca8171de6d9f46e8  android/app/src/androidTest/java/com/noop/core/CoreDaoBridgeTest.kt
866ae4b51a54e7fe072df61d9fec083f01f9e3fa  android/app/src/androidTest/java/com/noop/core/CoreStrapReplayTest.kt
8b104fc92167ed979959254bfa5153ace4738a07  android/app/src/debug/AndroidManifest.xml
d250ffceaefe44e10f90ec87ebccc7c3bbf2ab11  android/app/src/demo/res/values/strings.xml
6a5809c4ac90b1e55a039848d1335759b1c926c9  android/app/src/main/AndroidManifest.xml
21f6aff961064c2e429f570995e446bcdd555422  android/app/src/main/assets/licenses/Inter-OFL.txt
d645695673349e3947e8e5ae42332d0ac3164cd7  android/app/src/main/assets/licenses/SwiftCrypto-LICENSE.txt
a7756f296965da0369ee69f4fef6d5cd1488b3d2  android/app/src/main/assets/licenses/SwiftCrypto-NOTICE.txt
22800285c12f87d3e26f092395b9547671ce47bd  android/app/src/main/assets/musclemap/LICENSE
a74f30db9b212fc6e810aa29f17894a9752b3edd  android/app/src/main/assets/musclemap/body.json
97ed7b2b60f2771c07040660ef0f6daf596dc7bf  android/app/src/main/assets/tessdata/deu.traineddata
bbef4675053b5b468cdb477053e28b1c698ba08e  android/app/src/main/assets/tessdata/eng.traineddata
79a1be8e0f3bd38b12387ebc7a81f72d6796ff8a  android/app/src/main/java/com/noop/BuildIdentity.kt
0a7b1f048a870bd60a39eccf67d89492aab0d262  android/app/src/main/java/com/noop/CrashCapture.kt
f1fe5c9b27358065eaf2dd155dc8354bc43fb96e  android/app/src/main/java/com/noop/NoopApplication.kt
434713d37bf6595c04ad677a1a5c1f4f72afda99  android/app/src/main/java/com/noop/alarm/SleepWindowWatcher.kt
1d93b30219d3524a8f36ea381935d3fc1840dd8c  android/app/src/main/java/com/noop/alarm/SmartAlarmBootReceiver.kt
73b82ea9289d829354a54138cc9e0abaca7e3c74  android/app/src/main/java/com/noop/alarm/SmartAlarmReceiver.kt
db898f42d01857fb4916e174eb11d742880219f3  android/app/src/main/java/com/noop/alarm/SmartAlarmScheduler.kt
b8c99e4a1527fc8cce140676ec3ce1c8612b41f9  android/app/src/main/java/com/noop/alarm/SmartAlarmStore.kt
e6f83959ad65de57be88d535e77285a9a87f6429  android/app/src/main/java/com/noop/alarm/WindDownScheduler.kt
9f93c6a2128f1c9c6f7f191599711c64ae6348de  android/app/src/main/java/com/noop/alarm/WindDownStore.kt
4c13937a4e795c643222ee10c1cb61b2788795e2  android/app/src/main/java/com/noop/analytics/ActivityCostEngine.kt
35238c6eee1b2abd39a1d3bc2bd831361acded17  android/app/src/main/java/com/noop/analytics/Analytics.kt
60e92e43520576752c5affaa1ff19d31f34b3dbb  android/app/src/main/java/com/noop/analytics/AnalyticsModels.kt
cdc02af876f3bbfae67f30cabd1155f4db0f3789  android/app/src/main/java/com/noop/analytics/Baselines.kt
b306aacf2e88d8f214b2bdc436bafdd631a0fe84  android/app/src/main/java/com/noop/analytics/BatteryEstimator.kt
2ab7185e9fd190ed8859cfb713da8e210677131f  android/app/src/main/java/com/noop/analytics/BatterySocLine.kt
22799870ede8eaa83821579c55378496348199e0  android/app/src/main/java/com/noop/analytics/BreathPacer.kt
1488d1b7a2ff61da1eae3f7378489cded234e1a3  android/app/src/main/java/com/noop/analytics/BreathProtocol.kt
e3ff96a622c968a38685767c9fb7d92512acc994  android/app/src/main/java/com/noop/analytics/BreathProtocolCatalog.kt
e9a6603ae09767cb48ff86fecc6c12a999da13c1  android/app/src/main/java/com/noop/analytics/ChargeBaselines.kt
a498a7cde1ba72fd2be6e9532e181e33604662f1  android/app/src/main/java/com/noop/analytics/CircadianEngine.kt
f4c546ed9c95207bf520194aa3ee126fb21953bc  android/app/src/main/java/com/noop/analytics/ConnectionReadout.kt
23a847e7e48e34311ad8e9a2062a8b9b176b7537  android/app/src/main/java/com/noop/analytics/CyclePhaseEngine.kt
ae8091c18ea6644ac2d2372f0411b5f305920bae  android/app/src/main/java/com/noop/analytics/DayCycle.kt
bfccfa31e2beb9013e187fa8ed098796f5bc7fcb  android/app/src/main/java/com/noop/analytics/DaytimeStress.kt
2f32506ba5ae988ee0dcffc3fa7acfc9ac4ec941  android/app/src/main/java/com/noop/analytics/DisplayTrace.kt
f07d6b719fa5971cf660f66a955c8d8213dc586c  android/app/src/main/java/com/noop/analytics/FitnessAgeEngine.kt
2ab98c005b15f2cf99716bd957ce775464d3730a  android/app/src/main/java/com/noop/analytics/FusionTypes.kt
a8e5c5670d8d7335ba875ea597f1fc1f58afb710  android/app/src/main/java/com/noop/analytics/HRVReadiness.kt
191a054e131242ee50b5055c845591f4eabd8fb9  android/app/src/main/java/com/noop/analytics/HeartRateRecovery.kt
3b00fca21d976079aed4750e8c3ce60c098ca135  android/app/src/main/java/com/noop/analytics/HydrationStore.kt
695d3c606e5e1200b260b8a15609b1f3094052b4  android/app/src/main/java/com/noop/analytics/HypnogramCoverage.kt
433e209321488ddbfc5dbecb661fb6cf453d4044  android/app/src/main/java/com/noop/analytics/IllnessDistance.kt
d0efd7234e2d027f2e416f5ca7076639a75eb0eb  android/app/src/main/java/com/noop/analytics/IllnessSignalEngine.kt
5a9f4591da3b7950b572e6e19ee7a20fccea4d1f  android/app/src/main/java/com/noop/analytics/ImportTrace.kt
72ed624293a8fc370ba128712a26b3efa76d358e  android/app/src/main/java/com/noop/analytics/ImuFeatureExtractor.kt
6c03e1ccef3b6161e4411433a226a24c9b4a62ae  android/app/src/main/java/com/noop/analytics/LabBookProjection.kt
747cb4a99ec511e869ae12275e6964a76e50fce9  android/app/src/main/java/com/noop/analytics/MarkerCatalog.kt
21d7fecbd63e7ff1ad8cc8748c3c021f405ac4fd  android/app/src/main/java/com/noop/analytics/NapPrefs.kt
a9cc39f9902b778c68ac075283e8cb10d8367faf  android/app/src/main/java/com/noop/analytics/ProfileWeightSync.kt
0983daca401229b37e3d28638bfbff9cb9185cb6  android/app/src/main/java/com/noop/analytics/ReadinessEngine.kt
4467b8cb06fb2cf05aefb7d35ff3c70c688d9eed  android/app/src/main/java/com/noop/analytics/ResonanceEngine.kt
28d0e747b44d845b910660b805ebb772386720ba  android/app/src/main/java/com/noop/analytics/RestTraitLookup.kt
16307d6ef486baf1af52d2e0918f39cdb390bc20  android/app/src/main/java/com/noop/analytics/RouteMath.kt
2737eb339e3d756e3b482a9b36ea34cedcb5e3ef  android/app/src/main/java/com/noop/analytics/RrEmissionStats.kt
2234a7b74bc4ecfa50ddea90d0449b81509656b7  android/app/src/main/java/com/noop/analytics/ScoreConfidence.kt
6c411fab16cb884e6efc18a93dfaba38277666e6  android/app/src/main/java/com/noop/analytics/SedentaryDetector.kt
5342a68da113b0d86d59571ad6fd984c7f1a4171  android/app/src/main/java/com/noop/analytics/SkinTempDisplay.kt
55c1a9c682887d4d9e3fa01cac089a9b5de1874e  android/app/src/main/java/com/noop/analytics/SleepDebt.kt
efc0a5560d20f9f8ab22ecf2b1bfeab6396afdb9  android/app/src/main/java/com/noop/analytics/SleepMark.kt
198cac58c602e6461a30fdefd71e82ded144f182  android/app/src/main/java/com/noop/analytics/SleepStageTotals.kt
3261b7988d37edd1aa0c5769b8fde2a500684365  android/app/src/main/java/com/noop/analytics/StepsCounter.kt
6f9780a67d2e121786bf3523edf7b7f3df78049f  android/app/src/main/java/com/noop/analytics/StoreProbeTally.kt
4a23b50c5328a5cf419c7d8126c06368d59292ba  android/app/src/main/java/com/noop/analytics/StrainScorer.kt
37513e5c0642075cadbb4a66c0e245ec6324548d  android/app/src/main/java/com/noop/analytics/StreakCalculator.kt
fbd5a23dcf4b28cd65bdbe70ec24f8c52c880a28  android/app/src/main/java/com/noop/analytics/StressOnsetDetector.kt
f023aae9d27e30f3bc3b0fa0834b0c27b6a968a6  android/app/src/main/java/com/noop/analytics/V5HealthSignals.kt
8ae4cdceaa9d3d631bdb1feed2ada6c2e98e09f4  android/app/src/main/java/com/noop/analytics/VitalBands.kt
87e688cc073cc1a21f7183c8c9052632703b80c1  android/app/src/main/java/com/noop/analytics/WakeMotionRefinement.kt
472f1a3d631102f21fb266d8556aa9f72844c702  android/app/src/main/java/com/noop/analytics/WorkoutDetector.kt
aed3a3925b07ac5628c75f09cf8625cd2d31fdf0  android/app/src/main/java/com/noop/analytics/WorkoutSport.kt
8b3ab5438877e8f87265815074a10691e321b2aa  android/app/src/main/java/com/noop/analytics/WorkoutsTrace.kt
69949531a6d68b6097babb69bc497a8780eaed1f  android/app/src/main/java/com/noop/ble/BackfillDrainGate.kt
e6e5c880f5bc44d305d3b09742a76d868fc58ac6  android/app/src/main/java/com/noop/ble/BackgroundHealth.kt
61ed945a2392c994f6f26c814f42e7c7fa80dd86  android/app/src/main/java/com/noop/ble/BatterySource.kt
eb9f3e5f09bf437d36120b27bda8cc6c0be77f0f  android/app/src/main/java/com/noop/ble/BleStatusLabels.kt
3accb9b4f9e84b0e38499a7f0fb788fffa500072  android/app/src/main/java/com/noop/ble/BondRefusalGiveUp.kt
d3f25cee53ca297492902283c97fde13951f54eb  android/app/src/main/java/com/noop/ble/BondStateTrace.kt
2a1878659e640b05dfbf9e3fa93da1f5101b32d6  android/app/src/main/java/com/noop/ble/BondStateTraceHelpers.kt
ad6649f91e8c8b1f2335b2f76eadb7d2336a873c  android/app/src/main/java/com/noop/ble/ClientHelloOutcome.kt
ea8675ba3b46e51a40d79800d97de4fb7f48e733  android/app/src/main/java/com/noop/ble/DisUnbondedRead.kt
605351a78caeb2556f618f11300b2b6e8b85def2  android/app/src/main/java/com/noop/ble/EstablishTimeoutTracker.kt
c6f3cb09b49e399309b6c9be0da6555d42c44f3a  android/app/src/main/java/com/noop/ble/ExperimentalBrand.kt
f2dad7241861ba2d4f12394d4cae9f48e883658b  android/app/src/main/java/com/noop/ble/ExplicitBond.kt
984b07fb90e6850cb2c8dd5e6a3a53826897c278  android/app/src/main/java/com/noop/ble/FirmwareAttribution.kt
36c219d3d849b48df62b8f78733bab2c46196902  android/app/src/main/java/com/noop/ble/FitnessMachine.kt
4fe9e0dc889ee1a143e47021c2ba7eb8ca51c7de  android/app/src/main/java/com/noop/ble/FitnessSensor.kt
1480eaf408dbeb4a208c6eb69a8627c1af4abcf4  android/app/src/main/java/com/noop/ble/FrameRejectTally.kt
4569dc716737614b7b80d1e672c6cf04c05913d9  android/app/src/main/java/com/noop/ble/FtmsSource.kt
6a888b965318eb97614127798c481fbc4fc3a2f4  android/app/src/main/java/com/noop/ble/GarminBroadcast.kt
20f3384d332d19364fded3a974d77ec438a1b62f  android/app/src/main/java/com/noop/ble/GattCapability.kt
cfcccfb9221e0e8822fd3de4a1f8b6340f120fc0  android/app/src/main/java/com/noop/ble/HelloSuppression.kt
ca22e3520d02112b98dcd839c58616702fbf13c1  android/app/src/main/java/com/noop/ble/HrBroadcaster.kt
2ea56d146382d1367b3a16fff18358eb3409b432  android/app/src/main/java/com/noop/ble/HuamiHeartRate.kt
75967e88de75485176ea0556e0fa92e128a026eb  android/app/src/main/java/com/noop/ble/HuamiHrSource.kt
132d6a52dec6a5b06c2c8ccfcb236c18153dab56  android/app/src/main/java/com/noop/ble/LastSyncAttribution.kt
babbb82329692358fcdbf94d106245eb9bcd95d6  android/app/src/main/java/com/noop/ble/LiveHrSource.kt
1c718adb5a59f8a9ad73e26f207b8c0d92cec847  android/app/src/main/java/com/noop/ble/PendingSyncDiagnostic.kt
2469b03481a537f1ea11c78ee8bc8e8867faad6c  android/app/src/main/java/com/noop/ble/PostBondTimeoutLoopDetector.kt
510e9de21f40d15e54618523e16c361b9895809d  android/app/src/main/java/com/noop/ble/PuffinDeepBufferLog.kt
dcec552079179e57213d44b3a65f12d05618a3df  android/app/src/main/java/com/noop/ble/PuffinExperiment.kt
4b60398b9255c10b29109636724cce6b1bcffe92  android/app/src/main/java/com/noop/ble/ScanAdvertisementSummary.kt
12faad4fcd09287e0b19a9787dcc4725dbb480ef  android/app/src/main/java/com/noop/ble/SourceCoordinator.kt
62b307b5eae6e85f1b4fbfcee55ec5425fb8d957  android/app/src/main/java/com/noop/ble/SourceIdentity.kt
fbab12a515b857dd8a60ac7ed10ca7d5e9ec5054  android/app/src/main/java/com/noop/ble/StaleBondRemoval.kt
a90e61213bb3b97981da75092ea3c78cc7e1d8a9  android/app/src/main/java/com/noop/ble/StalledLinkDiagnostics.kt
425d12cfb58df4e8ce522f4e034d6240fff1111c  android/app/src/main/java/com/noop/ble/StandardHeartRate.kt
d86d9a63dccb49ad22d0e8f47c9fad0998158f5a  android/app/src/main/java/com/noop/ble/StandardHrHostReceivedTrace.kt
aced7b15665c4e8afd6d1fad3d06560da66aadf4  android/app/src/main/java/com/noop/ble/StandardHrSource.kt
e076c933cd479d151bee87f63a60954909f67313  android/app/src/main/java/com/noop/ble/UnbondedOffloadProbe.kt
53a52d14f167e469e558ad0ec871f0cafb7f5aee  android/app/src/main/java/com/noop/ble/WhoopBleClient.kt
9c6fc4d2dc43a399908d6b7af6d55e64ef4d1f77  android/app/src/main/java/com/noop/ble/WhoopConnectionService.kt
f01fc910fae76829fe36249eea9c830294d67a07  android/app/src/main/java/com/noop/ble/WhoopModel.kt
4a6bd7c75933ff33a50a4dcf5a7f876288e71e57  android/app/src/main/java/com/noop/core/CoreActivity.kt
e6a9f41f783d4dc5f1c77c2f48646a4cfcadd2f6  android/app/src/main/java/com/noop/core/CoreAgeLess.kt
6be313ab3e8c90dff3bd21a896506a14f1677f6c  android/app/src/main/java/com/noop/core/CoreBackup.kt
5976fe7549b0e6d57dc2c0836c75dc98f0a7e48f  android/app/src/main/java/com/noop/core/CoreBle.kt
00cf3a02273e621296e093cb518c389390c787b5  android/app/src/main/java/com/noop/core/CoreBody.kt
0c95713e700fa4ee69c445761db60225d185454f  android/app/src/main/java/com/noop/core/CoreChargeRange.kt
6e25c672851fd797cbe837c1f0be309344deb8f2  android/app/src/main/java/com/noop/core/CoreCycle.kt
430f4aea5d1b0c45acbfaca055dd1e714625f584  android/app/src/main/java/com/noop/core/CoreDailyRows.kt
674bfd9b98bf36d536480b8d2ac9bce917705575  android/app/src/main/java/com/noop/core/CoreDeviceData.kt
c0e017b696c774679c5e0c00ad2db01ee17ea893  android/app/src/main/java/com/noop/core/CoreDietPlan.kt
a3daa0e85ebe0ed7f8288dc08c2367e5f7debe7f  android/app/src/main/java/com/noop/core/CoreEcg.kt
a8dcb92eb401ce4a5dddfb69e16edfe9963b9838  android/app/src/main/java/com/noop/core/CoreEnergyDetail.kt
644c5d6c8d79ed62f90808b3cfafe9856710a5d0  android/app/src/main/java/com/noop/core/CoreEnergyPlan.kt
eec659da83c3bddb9298f7cc080996b82571702f  android/app/src/main/java/com/noop/core/CoreFeatures.kt
7a5b34eb5f98c436fc5f1df1589aa695e55ddeef  android/app/src/main/java/com/noop/core/CoreFood.kt
375193f2be35160ba119ec7144a547d85e6c463c  android/app/src/main/java/com/noop/core/CoreImport.kt
ab82403c62fde9f0bed8296be004721773007c5d  android/app/src/main/java/com/noop/core/CoreInputLanes.kt
2920deacae915c8a4b144a88ae767d4bac29fdc6  android/app/src/main/java/com/noop/core/CoreLabMarkers.kt
72868e7c7c4b9a29f80659a8b97fa1a57e888d4b  android/app/src/main/java/com/noop/core/CoreLiftingImport.kt
29dc8154095ccd72324b6d17a9cec6f0dc7fade2  android/app/src/main/java/com/noop/core/CoreMath.kt
5ca9bf467c5f65fd7d8e4950ef82afca68a53886  android/app/src/main/java/com/noop/core/CoreMetricDetail.kt
72b0bb43cc00b3901018f0817662b167a9edc435  android/app/src/main/java/com/noop/core/CoreNap.kt
55cc484fff755f46205456e3a0cbea9b9a432a1e  android/app/src/main/java/com/noop/core/CoreRead.kt
0d332ef92565ec82869e74b72d24fafdcae4921b  android/app/src/main/java/com/noop/core/CoreResolvedSeries.kt
79c6f0cb3c78d3a0f9bc9457d9057f88e046bfe6  android/app/src/main/java/com/noop/core/CoreRhythmAge.kt
9dc2d8f3c5801f66467ec8584617cb4718c41cc0  android/app/src/main/java/com/noop/core/CoreRoomAdoption.kt
cf0adad64fd453bc1e1f2ba2ed197b6ed2ffe731  android/app/src/main/java/com/noop/core/CoreSleepDebt.kt
5ca3cc559dc1e9487c771b3c3747bc438ca00f14  android/app/src/main/java/com/noop/core/CoreSleepSessions.kt
f982de8d1e8940eb316c03d471fda2b84be50adb  android/app/src/main/java/com/noop/core/CoreStoredInputs.kt
4445bdf312512c2ea3e306fce2e833f3299a2fb0  android/app/src/main/java/com/noop/core/CoreStress.kt
77b8e69b467e0d14f2dc0a71b4caa7b51058b7f3  android/app/src/main/java/com/noop/core/CoreUserInputs.kt
df22ef4f7b6715cb1ba260691f81ca03c2b1182f  android/app/src/main/java/com/noop/core/CoreWorkoutRows.kt
29bf0ff4f113c4b21ab858afa5eac336cab57fa0  android/app/src/main/java/com/noop/data/BackupProvenance.kt
3249c507f6c7356cd36c36e783b361f23beb67e0  android/app/src/main/java/com/noop/data/BackupSettings.kt
04a715989db75e0493dbc0715c082d192ef7c772  android/app/src/main/java/com/noop/data/CycleTrackingStore.kt
ea48de6b6325141cad396f65f3468aa866dd6627  android/app/src/main/java/com/noop/data/DaoAnnotations.kt
e33da4717068178c2833255c9bb4f415f00c3e54  android/app/src/main/java/com/noop/data/DataBackup.kt
c4ebfc2e55963284df79b922d3b2ac0288cd4f4d  android/app/src/main/java/com/noop/data/DemoSeeder.kt
e645a3a41ec4c32a0e079346c8e4d43aaed09d56  android/app/src/main/java/com/noop/data/DeviceBrandCatalog.kt
001f32ff5a6d81d75f8e1248aecc68abafef3cf9  android/app/src/main/java/com/noop/data/DeviceRegistry.kt
fc4c48dcab23585bf2da99b9a3fd594c49241fda  android/app/src/main/java/com/noop/data/DeviceRegistryDao.kt
7426b030c03cdbf174eafff18349598c569a613d  android/app/src/main/java/com/noop/data/Entities.kt
9d166576d589fffe27bfa8ce31c94d6694503d77  android/app/src/main/java/com/noop/data/ImportSummary.kt
db18e9b721254a11d1a1626ad7e31ed5d665dade  android/app/src/main/java/com/noop/data/MoodStore.kt
83ccc1ce46849a6d1f5b53680c7a61a5c7a7999a  android/app/src/main/java/com/noop/data/NapStore.kt
708df6ccca5e9f148ce703b4fb2c8cafc9a14c2d  android/app/src/main/java/com/noop/data/PairedDevice.kt
42eb877aae673f2fdea3c3b6fb8fb810adb4106e  android/app/src/main/java/com/noop/data/SecurePrefs.kt
6c3336c078921b1bd8a2ee9b86608e3d4f29ccf7  android/app/src/main/java/com/noop/data/SleepSessionUpsertPolicy.kt
dac0c1169ad44c86cebad4ea3c236fd160a33ff0  android/app/src/main/java/com/noop/data/StandardHrMapping.kt
5bbb95605bc9838f9351039809030d44fd28d626  android/app/src/main/java/com/noop/data/StorageFootprint.kt
340621c2a6ac28de688cd1a4a93348fcd27a26b4  android/app/src/main/java/com/noop/data/StreamPersistence.kt
1e012ec2e1318d3516d2fc6825bd976f265f92a7  android/app/src/main/java/com/noop/data/V18AuxCodec.kt
95f6788a865267472f8457f9d22431f2fac49333  android/app/src/main/java/com/noop/data/WhoopDao.kt
3625e069cc1a8f889d70913249a4072a56619005  android/app/src/main/java/com/noop/data/WhoopDatabase.kt
659ed7847dbf588311ecb36eda54a1747529b7bf  android/app/src/main/java/com/noop/data/WhoopLiveCapabilities.kt
90eecaa7ba34e775500519a1803f3a4dbe168727  android/app/src/main/java/com/noop/data/WhoopRepository.kt
9622ccd25ba32f95c4aeca5ef453e05e1e5626d6  android/app/src/main/java/com/noop/data/WhoopSerialIdentity.kt
e99e1e6533cce62c650fb6053b113d49f564ccda  android/app/src/main/java/com/noop/ingest/ActivityFileImporter.kt
8ec4f2fa2a5c6f6b70434b522f68647957075fc0  android/app/src/main/java/com/noop/ingest/AppleHealthImporter.kt
01e1f564ac76b0dc9055a8334d70f380ede677a3  android/app/src/main/java/com/noop/ingest/CsvParser.kt
5acdbbddf17fd6acc5665c323496c586b4258c9e  android/app/src/main/java/com/noop/ingest/ExerciseTypes.kt
3d11d286a765788147678da2d404933224ff8efc  android/app/src/main/java/com/noop/ingest/FoodHealthConnect.kt
ad953de3f5e4e2cb1c0e776305d450b3f76b6dce  android/app/src/main/java/com/noop/ingest/HealthConnectImporter.kt
38e278141ca66baef74a3aff0cc7e814e4eba757  android/app/src/main/java/com/noop/ingest/HealthConnectLedger.kt
1624aef65c6cecf08e9b5573fdf6f7a4ec8e47aa  android/app/src/main/java/com/noop/ingest/HealthConnectWriter.kt
c543d36b80ae0a861e39d8f1f07eedb8555d06e0  android/app/src/main/java/com/noop/ingest/HealthExportPlan.kt
05429ae3ccf2be8aa392e972445f3f1aaf988841  android/app/src/main/java/com/noop/ingest/ImportColumnCoverage.kt
da1516ca3a2959fbb3f93883692894d530db3f6e  android/app/src/main/java/com/noop/ingest/ImportProgress.kt
75246f29abdd05417292804d05f70b0c0a151b5a  android/app/src/main/java/com/noop/ingest/LabMarkerCsvImport.kt
4ab394d8bc4a4458e8695d16b76887844f65958e  android/app/src/main/java/com/noop/ingest/LiftingImporter.kt
d4139ac9e237727b252a104ca0935e9420a9203f  android/app/src/main/java/com/noop/ingest/NutritionCsvImporter.kt
80507bf1d89a663d31f08b5c3703521971ca8788  android/app/src/main/java/com/noop/ingest/RawSensorExport.kt
6ad577255eae13d56a5f1396f00bdbafbfe39e9f  android/app/src/main/java/com/noop/ingest/StreamCap.kt
2e8438dc3b39655364474382cd6119135c3856a9  android/app/src/main/java/com/noop/ingest/WearableExportImporter.kt
131050c2db9794fff406ba2a7c2ad28a4484009d  android/app/src/main/java/com/noop/ingest/WhoopBiomarkerExportParser.kt
632856ca40488b2820cfadb4d7cd3caaa13d8403  android/app/src/main/java/com/noop/ingest/WhoopCsvExporter.kt
47bc5a6cca995f52f1e4107c1527dada301560de  android/app/src/main/java/com/noop/ingest/WhoopCsvImporter.kt
0aaf151cf9a9910b35d3dd9f12740fdd5713bcaf  android/app/src/main/java/com/noop/location/GpsSession.kt
de5fc5671e35b6192137e588c203801de1f9c850  android/app/src/main/java/com/noop/location/LocationTracker.kt
f5509a6d639864b9c9b505643e38383467835e50  android/app/src/main/java/com/noop/location/RoutePointStore.kt
e228f8b49e1a71ff64d23538eeb89dd11b55bebc  android/app/src/main/java/com/noop/notif/ActivitySuggestionNotifier.kt
f337c948e4b6362082520c4828285a724c5c47b3  android/app/src/main/java/com/noop/notif/BatteryAlertNotifier.kt
1c0b3c8009684bfdd8e77e8a46a300124cfd772c  android/app/src/main/java/com/noop/notif/BodyMeasurementReminder.kt
db9a32c4a636c9c0c452b78f333c53dca0ddb7cf  android/app/src/main/java/com/noop/notif/CallAlertController.kt
46da87aaf0595c3339487635e5639d5bd2ca9d8f  android/app/src/main/java/com/noop/notif/CallAlertPolicy.kt
c6a2dfab647ed73e547b595a2d05603f68431cf7  android/app/src/main/java/com/noop/notif/IllnessAlertNotifier.kt
5ec5927b2ae4677747c5b80183c58b19e163f656  android/app/src/main/java/com/noop/notif/InactivityNotifier.kt
d4a2420fe7a69917300a703902ff84d1f58218c2  android/app/src/main/java/com/noop/notif/NoopNotificationListener.kt
a63c1e95ec9389cc5ea239337218cc906dde7f72  android/app/src/main/java/com/noop/notif/PhoneCallReceiver.kt
410961d57d67dc2e11ca4919d797c08ed12fce51  android/app/src/main/java/com/noop/notif/ScheduledReportNotifier.kt
b73d78ef465bafbd6e329dddb22c27f10c24d212  android/app/src/main/java/com/noop/notif/SmartAlarmNotifier.kt
8ee89ef3c4416ec8de0e2dcb6f93423ea0b007de  android/app/src/main/java/com/noop/notif/StaleBatteryWorker.kt
546118303a4d0a0acf85dbf7af153d2ed468c2a7  android/app/src/main/java/com/noop/notif/StrainTargetNotifier.kt
457e04b947b6c2918ed0bcf581ca3bdbdcbdc59d  android/app/src/main/java/com/noop/notif/VoipCallClassifier.kt
bf40ce1c7deac53500283d2dd58f8310ab732eba  android/app/src/main/java/com/noop/protocol/AlarmPayload.kt
6be21eb7b60f0e53865fb80cf5324dcebe5a17e4  android/app/src/main/java/com/noop/protocol/BackfillCaptureJsonl.kt
8ae614cafc3403465239f7f71b6d8e4f2b32785f  android/app/src/main/java/com/noop/protocol/BackfillCaptureSummary.kt
4e8dd9183a79b33ca2169cee240bd474977801cc  android/app/src/main/java/com/noop/protocol/BatteryPackInfo.kt
2525482293f7afac300b08afbf0455973a975411  android/app/src/main/java/com/noop/protocol/Crc.kt
d0cf8402f01cfa05ea56d013cb1cf59d10967bcf  android/app/src/main/java/com/noop/protocol/DataRange.kt
a085893bc2512d37ab6208db12265b1bb66f08b2  android/app/src/main/java/com/noop/protocol/DeviceConfigReadProbe.kt
e183156d8fe8815a7d02bb5480b784d1eb02e1d2  android/app/src/main/java/com/noop/protocol/DeviceConfigWriteGate.kt
f76ea0daec37038344a7fe2e0188a1e4649bc757  android/app/src/main/java/com/noop/protocol/DeviceFamily.kt
9b34098810c4457680990c6b8853a6ef07eb02b2  android/app/src/main/java/com/noop/protocol/EcgResearchAllowList.kt
58fb699e5ac455b34547f4d477dd04704266bc14  android/app/src/main/java/com/noop/protocol/EcgResearchLog.kt
7fc31f2129cd110f4e1c536488fab36100b69117  android/app/src/main/java/com/noop/protocol/EcgResearchStats.kt
fe8dfef1a5e1c2cb6c10266a2f274ca3813a0bba  android/app/src/main/java/com/noop/protocol/Enums.kt
21f138ddab4eeebeb7889442158a9f4b02dff0ef  android/app/src/main/java/com/noop/protocol/FeatureFlagProbe.kt
2eda8a471f4949fda60ec006f7db746c85d3695e  android/app/src/main/java/com/noop/protocol/FirmwareGateDiagnostic.kt
93c257a537923a2944eee8bc24967bed05c5c97f  android/app/src/main/java/com/noop/protocol/Framing.kt
b419985e795f2b7fbae74103825f3cb30c1d42cd  android/app/src/main/java/com/noop/protocol/GenericHrProfileGate.kt
825c7e871175d8ea29d3015cb21e4df43ce2f225  android/app/src/main/java/com/noop/protocol/HapticClock.kt
17026b377a011afa4de9cb74bd77ed11cc3c439e  android/app/src/main/java/com/noop/protocol/HelloIdentityProbe.kt
a459c9bb810a9529f57052a939821570f43249ca  android/app/src/main/java/com/noop/protocol/Hex.kt
f8a32465e2bd79ce3e9b8789cfda522a82545223  android/app/src/main/java/com/noop/protocol/LiveSessionHaptics.kt
da8825abb66557220b0a69e515f8dd5be05b169e  android/app/src/main/java/com/noop/protocol/ParsedFrame.kt
a73c7882415ec9e5175458b8d7e18de0903f1e39  android/app/src/main/java/com/noop/protocol/R22Disable.kt
a3743b34ead5de5ebd13f29fa7e6eba39f0c5145  android/app/src/main/java/com/noop/protocol/SetClockPayload.kt
3ce16f6afaf20926f31e587042a0ece07380d7a0  android/app/src/main/java/com/noop/protocol/StrapSharing.kt
a71f0efc7d9cd6521eb42589e0d3452820ed1b03  android/app/src/main/java/com/noop/protocol/Streams.kt
f8220398db3deb0e175acd8f1732656e7b4e9d1b  android/app/src/main/java/com/noop/protocol/Whoop4HelloSerial.kt
955546266a9cd448fa12eef7f35f213833d6fb53  android/app/src/main/java/com/noop/protocol/Whoop5Config.kt
2beb95b7c446f5d4283ea5b182b710f79c6c2bea  android/app/src/main/java/com/noop/protocol/Whoop5Ecg.kt
896df70c7a0c0612870002d95fe231dfda07a6fd  android/app/src/main/java/com/noop/protocol/Whoop5EcgProbe.kt
165e12fda37e060e2d82ee916ca65fd657e65b3b  android/app/src/main/java/com/noop/protocol/Whoop5RR.kt
78e7923c677e4699a0aa4423c810eab84a4d6aa9  android/app/src/main/java/com/noop/protocol/Whoop5RawImu.kt
e0e59f80a531b809da9013bcf29da0e1502b1952  android/app/src/main/java/com/noop/protocol/Whoop5Variant.kt
765a4478a3dd04c19bdaaa574853226424430d0a  android/app/src/main/java/com/noop/push/EndpointScopedProgressStore.kt
08412815a789372f65f90f368c02cce80d377efa  android/app/src/main/java/com/noop/push/PushCapabilities.kt
9d7dce42814196b0e925b39f103e7dd33a0bd078  android/app/src/main/java/com/noop/push/PushCoordinator.kt
c484afc2e59ea7df7829126b7dfd0f431b2e17a7  android/app/src/main/java/com/noop/push/PushDao.kt
15651b4f67f03aa32cd5c4510960f242e14fcd45  android/app/src/main/java/com/noop/push/PushEndpointPolicy.kt
cd630512b54bd1f050f0b68c148c3b574997be70  android/app/src/main/java/com/noop/push/PushFailure.kt
63a464b6b75cf043b10e22c009e7149e137f7a3f  android/app/src/main/java/com/noop/push/PushHttpTransport.kt
c42c69dc7e6d56872fc2640d15ad4382965abe67  android/app/src/main/java/com/noop/push/PushModels.kt
212d415b9f3b820c7f801f61596ef691ad77aca7  android/app/src/main/java/com/noop/push/PushProtocol.kt
fd00967bd299980cf1d09f7ef9fada2974380fa4  android/app/src/main/java/com/noop/push/PushRunSignal.kt
e8119ed1918f97c87d367cef00349a56414ce387  android/app/src/main/java/com/noop/push/PushWorkerGate.kt
8ea69d3368761abf36d31ba02ec5f52693a54504  android/app/src/main/java/com/noop/push/SelfHostedPushScheduler.kt
caddcdb18d5c368b16783de49c47c66a3361b786  android/app/src/main/java/com/noop/push/SelfHostedPushSettings.kt
51341821020200a92e64730d2b061efcda97437c  android/app/src/main/java/com/noop/push/SelfHostedPushWorker.kt
8f0d0c81e909d20c4ecf5e305f185d1a87070314  android/app/src/main/java/com/noop/push/SharedPrefsPushProgressStore.kt
86808094d598ed8e940661a338586628b8ae5e3b  android/app/src/main/java/com/noop/testcentre/AndroidDiagnostics.kt
f6d0c6574fc34640fd16508f25895fc0e591c796  android/app/src/main/java/com/noop/testcentre/BundleRobustness.kt
9129707a2f88df42d3d4bec8fc52c950ef758632  android/app/src/main/java/com/noop/testcentre/CaptureAccumulator.kt
f87ebf0bef22caaf170d16b87e420583bdfdc4eb  android/app/src/main/java/com/noop/testcentre/DeviceInventory.kt
8f377c25af90577562ebd3c817e49caf32f8750f  android/app/src/main/java/com/noop/testcentre/DisplayPerformanceMonitor.kt
1c3e0e51d298cd45d54157713c5d307891d2e3bb  android/app/src/main/java/com/noop/testcentre/DisplayScreenshot.kt
bd3f85e423491313b4c02111467cfe2e401ac8e2  android/app/src/main/java/com/noop/testcentre/ImuSessionFileStore.kt
a64118b3d69e7531d0c8364a40042bfa18ebf1fe  android/app/src/main/java/com/noop/testcentre/ReportCompleteness.kt
72c8561f612e508a1f986e1a13248efee21b0a78  android/app/src/main/java/com/noop/testcentre/ReportReviewGate.kt
0cbb7fb77884e9f0f5d6f61d2b034a7f10b465ad  android/app/src/main/java/com/noop/testcentre/TestBundleAssembler.kt
d8a0adf5503c71331e0af3d1d101d8b2244b1dfb  android/app/src/main/java/com/noop/testcentre/TestBundleMeta.kt
1b2639e15d4406b906e633b45e826a52b42a46f5  android/app/src/main/java/com/noop/testcentre/TestCentre.kt
ac7fbf84ba61f1782c84adfdc1adcf63a9e67eff  android/app/src/main/java/com/noop/testcentre/TestCentreLayout.kt
053ff3633d85ef323bc9e7ba288951fb8f80b777  android/app/src/main/java/com/noop/testcentre/TestDomain.kt
5e8c7b7c8f02c5e4c55ec7bc8f3a90d289f6cabb  android/app/src/main/java/com/noop/testcentre/TestModeRegistry.kt
1e27165a36f969d610ac8942aec0f4d07f34ea89  android/app/src/main/java/com/noop/testcentre/TestReportFlow.kt
8916e504ccfeb436b4749761aac44726a0464fa4  android/app/src/main/java/com/noop/ui/ActiveWorkoutClock.kt
efd4b76bb340911e8d01f44a7a344f9e872fd267  android/app/src/main/java/com/noop/ui/AppChangelog.kt
162731b94c0cc0fe36c3201029dacfb55234ca89  android/app/src/main/java/com/noop/ui/AppViewModel.kt
eac693fb5a9153828926346602489fe18a0529dd  android/app/src/main/java/com/noop/ui/BackgroundImage.kt
58b4427f30bf595ac82b316e0eb7f9e2f1c2fd30  android/app/src/main/java/com/noop/ui/BlePermissions.kt
6f2ef2da2ab941f712e3b50099637cd4ee5d4483  android/app/src/main/java/com/noop/ui/DebugExportScheduler.kt
877071652a2d38c90c8d7d5459a748bd7f560dd9  android/app/src/main/java/com/noop/ui/HapticPrefs.kt
565e788a1570f3f07e90613afb49deb9a735fe9d  android/app/src/main/java/com/noop/ui/HealthVitalsLogic.kt
2679bde52cc22d7789c0d9ff796880fa0059cc1a  android/app/src/main/java/com/noop/ui/JournalCatalog.kt
a1b19d5e040d5a41d14b0da83658baab56d764f1  android/app/src/main/java/com/noop/ui/JournalLog.kt
aadd68df862b0151d1b92672d8a64fdccada782d  android/app/src/main/java/com/noop/ui/LogExport.kt
a6508b709edb88535e6e9a29de6e8a7cdd3489b4  android/app/src/main/java/com/noop/ui/MainActivity.kt
a55ce7ff13ccdb98de941693da71981ed41db277  android/app/src/main/java/com/noop/ui/ProfileAvatar.kt
b57d86ceb77048dcf6c7a8486ee6110f1e3cdd05  android/app/src/main/java/com/noop/ui/RawDonationRecorder.kt
128400f9a04af086381ff0656c5bc84a201f1358  android/app/src/main/java/com/noop/ui/StrapLogBuffer.kt
c042b84dc83c10cd7fb05eeb8832138593385c9f  android/app/src/main/java/com/noop/ui/StressDaytimeMode.kt
722f1f8df8b572997a070fadfe4eccbfe694ecd6  android/app/src/main/java/com/noop/ui/TodayMetricsLogic.kt
74dd2e1567b82ff527ce948d3fc7246a93ed9f86  android/app/src/main/java/com/noop/ui/UpdateStore.kt
6c1ce5c6822b84b63f7f6e4f7a55cbdb1045c8d9  android/app/src/main/java/com/noop/ui/WhoopMergeRunner.kt
a869fa9df83fd85facc651807ac091d5884571bc  android/app/src/main/java/com/noop/ui/WorkoutVoice.kt
aee86803a8d250bdde30a059eb07d571badeca25  android/app/src/main/java/com/noop/update/UpdateAvailability.kt
b4caba3ff514117cd3d5505682b6734b2a357026  android/app/src/main/java/com/noop/update/UpdateCheck.kt
7e3351be3a819c325e394e1d87b83a905d34ac1d  android/app/src/main/java/com/noop/widget/HrGlanceWidget.kt
06ca48b716935861b44ed72a09316a7626db0c8b  android/app/src/main/java/com/noop/widget/HrTrace.kt
21517f0dfe294706917fd6ff6aec6cd3018b6036  android/app/src/main/java/com/noop/widget/HrWidgetReceiver.kt
4a0b04411649a282a86e8c5b645e387bfa6eb4cd  android/app/src/main/java/com/noop/widget/NoopCompactGlanceWidget.kt
bdae7cb073448b5e15b7a3426c49de78ccc3dc16  android/app/src/main/java/com/noop/widget/NoopCompactWidgetReceiver.kt
787f8301c42420a29800c315d9f568f674540123  android/app/src/main/java/com/noop/widget/NoopGlanceWidget.kt
1c5869724221a4cad489a771c76625a680163382  android/app/src/main/java/com/noop/widget/NoopWidgetReceiver.kt
1d5227d03c9ffe4c978e5c305883b27b6cca0239  android/app/src/main/java/com/noop/widget/StressGlanceWidget.kt
781522b682ce7f991c9534e9db9548df9fa579e2  android/app/src/main/java/com/noop/widget/StressTrace.kt
03ddf2e19e1ce775e58c49dfcae9f341cb84da50  android/app/src/main/java/com/noop/widget/StressWidgetProducer.kt
529219117e056502253de6a74f3bdb97f2803af2  android/app/src/main/java/com/noop/widget/StressWidgetReceiver.kt
b00d07e3855f697e61a47e62c3a332b0cb853210  android/app/src/main/java/com/noop/widget/StressWidgetRefresh.kt
87ac94086aa6bccf68f94a5aec54fc6771ac8073  android/app/src/main/java/com/noop/widget/WidgetSnapshot.kt
761aa199cfea331c1b0d55ce383cd417ec1ee7c4  android/app/src/main/java/com/noop/widget/WidgetTelemetry.kt
d704021ea4e110d115aa00ab9d9d084ad05445df  android/app/src/main/java/com/noop/widget/WidgetTheme.kt
a4882ba42e1b5ed217daf5dab33fd03ae5ed0b0b  android/app/src/main/res/drawable-night-nodpi/diet_explain_hold.webp
f27f2edbf79e86f0b51119694dea612bf2b32f69  android/app/src/main/res/drawable-night-nodpi/diet_explain_pace.webp
16a893c5f5324ff5f90dd1cf5ff7e7a908035c01  android/app/src/main/res/drawable-night-nodpi/diet_explain_path.webp
36266e5630963ad225ffb3e00b550ec2ff4b2e11  android/app/src/main/res/drawable-night-nodpi/diet_form_balanced.webp
3cc2db8c673040725fafd0ba383e274eeba0e9fb  android/app/src/main/res/drawable-night-nodpi/diet_form_dash.webp
6291044e7eb3cf715c03861b6a50d80a5e1e8eac  android/app/src/main/res/drawable-night-nodpi/diet_form_fasting.webp
2a71f3f1ed78a6827ea177ef141b8e504209baf5  android/app/src/main/res/drawable-night-nodpi/diet_form_flexitarian.webp
ba9192cc08fbb47c37d83b6db09998d6a2ce1c95  android/app/src/main/res/drawable-night-nodpi/diet_form_highprotein.webp
d1d5cf1f99def5e3ce70ffa5061d7d23f6de433c  android/app/src/main/res/drawable-night-nodpi/diet_form_keto.webp
fcc831bacd1c5b1f67c84b9e96164ac557a85cb7  android/app/src/main/res/drawable-night-nodpi/diet_form_lowcarb.webp
44001b90bbbb142cfd831bc8d7a26a9ec4be0087  android/app/src/main/res/drawable-night-nodpi/diet_form_lowfat.webp
6c189ecf22173cffa42a701d03c41299153a23d8  android/app/src/main/res/drawable-night-nodpi/diet_form_mediterranean.webp
d6eea03fde5b70421b172c0e008a18a68ed5d84e  android/app/src/main/res/drawable-night-nodpi/diet_form_pescatarian.webp
75246ddfec34a1825b0126f4ab6dd738a6f583d2  android/app/src/main/res/drawable-night-nodpi/diet_form_vegan.webp
38b8ab964ad2a1015a9d27fa0bbc525221ec3037  android/app/src/main/res/drawable-night-nodpi/diet_form_vegetarian.webp
37355c8756890cd814ce4aff8458eb8ee8325712  android/app/src/main/res/drawable-night-nodpi/diet_goal_gain.webp
d84b4b47fe0a82366cbc113b17db6236b85c9ea8  android/app/src/main/res/drawable-night-nodpi/diet_goal_gain_f.webp
e1407ba5474cbfdb207963e9e74af85d2cc24dff  android/app/src/main/res/drawable-night-nodpi/diet_goal_gain_m.webp
0c80cc5a8d6531944cadea52064f04918a6ad114  android/app/src/main/res/drawable-night-nodpi/diet_goal_lose.webp
83591938eb57d0dabec7b46ccd6e08d01e3da63a  android/app/src/main/res/drawable-night-nodpi/diet_goal_lose_f.webp
ba448bff3d41bf684c51f09d03fda6308f51da0e  android/app/src/main/res/drawable-night-nodpi/diet_goal_lose_m.webp
54aa0e5daf90bafa2367c7843e9ca2470db2b1a5  android/app/src/main/res/drawable-night-nodpi/diet_goal_maintain.webp
a8b49968946ce52ceb734f32826daefd54a9b3a8  android/app/src/main/res/drawable-night-nodpi/diet_goal_maintain_f.webp
06a67e6a37e997c0438358f7b6237693a51806fd  android/app/src/main/res/drawable-night-nodpi/diet_goal_maintain_m.webp
5f6ca7dfa7d1752dec8a1140d8f7ef071c7c6577  android/app/src/main/res/drawable-night-nodpi/diet_goal_recomp.webp
46a9415d381856abd8c6a81cfc4ca7a5e553aa42  android/app/src/main/res/drawable-night-nodpi/diet_goal_recomp_f.webp
75e9b4810a6038a8779cefbe59a4b13a8caa41c9  android/app/src/main/res/drawable-night-nodpi/diet_goal_recomp_m.webp
e983a430bf5b816e33acd308d61ce47311fcd186  android/app/src/main/res/drawable-night-nodpi/diet_stage_goal.webp
d58ed1d675b441253bd51aeda6b92293c6e6886c  android/app/src/main/res/drawable-night-nodpi/diet_stage_half.webp
2f9cff29111aaec98bb7d744aa704d5ac60725c1  android/app/src/main/res/drawable-night-nodpi/diet_stage_hold.webp
2ddf4dcf5ae143955db226bfe04ff7f8330f752b  android/app/src/main/res/drawable-night-nodpi/diet_stage_quarter.webp
ad499f5baaebdabb664cd5ccaa415c6daba33349  android/app/src/main/res/drawable-night-nodpi/diet_stage_recomp.webp
4d554d55b40d7eab0c674c7ab6b499b28ef8f137  android/app/src/main/res/drawable-night-nodpi/diet_stage_start.webp
7693b9298dcbd0880cfc38e7db6a5514e7a888e9  android/app/src/main/res/drawable-night-nodpi/diet_stage_three_quarter.webp
ddf34189c2d480e99116ff740d08522b28257f26  android/app/src/main/res/drawable-night-nodpi/food_hero.webp
5efeda9c610aca5fdb145742d1f6dd14dbfb6a7b  android/app/src/main/res/drawable-night-nodpi/food_motif_alcohol.webp
36e84d0f6cc686f6c7bb023ea60714e696633e25  android/app/src/main/res/drawable-night-nodpi/food_motif_bread.webp
4c9dd091d80ef65d94341e004f31b9189337c3fe  android/app/src/main/res/drawable-night-nodpi/food_motif_dairy.webp
c4711f6663c147cb1602af2f3de00f2987e652e1  android/app/src/main/res/drawable-night-nodpi/food_motif_dishes.webp
bae8e64078bbf28af4e184e522af155105880529  android/app/src/main/res/drawable-night-nodpi/food_motif_drinks.webp
748b4fcb7e492e15497bc8a4c5b53e24168d71ed  android/app/src/main/res/drawable-night-nodpi/food_motif_eggs.webp
db8005c44f2520615214a58cb422e6d6cf67a743  android/app/src/main/res/drawable-night-nodpi/food_motif_fats.webp
068f63a0fb846a2906d44dba25ade97f63396a0a  android/app/src/main/res/drawable-night-nodpi/food_motif_fish.webp
fae71e09b53544dc31a800e9b9dfcb3064bbb92c  android/app/src/main/res/drawable-night-nodpi/food_motif_fruit.webp
e0be50683e66798379ab64f3b7670757bb890d7d  android/app/src/main/res/drawable-night-nodpi/food_motif_grains.webp
73f04a9b31fead2ee6a3a094a052f3e329b83bcb  android/app/src/main/res/drawable-night-nodpi/food_motif_legumes.webp
e1cc084d55ba7eebf177d524a812d94e8c96e307  android/app/src/main/res/drawable-night-nodpi/food_motif_meat.webp
31ef71ccd265111b92835baea704e177a0efc859  android/app/src/main/res/drawable-night-nodpi/food_motif_poultry.webp
a7be5ca34c4fdf64455d0c13260232f738b44d25  android/app/src/main/res/drawable-night-nodpi/food_motif_salt.webp
4a5e17b1dd9aaee5667fec65803d880ba7d0e656  android/app/src/main/res/drawable-night-nodpi/food_motif_sweets.webp
276afdfe60170815b4d44c71b590a16948394edd  android/app/src/main/res/drawable-night-nodpi/food_motif_vegetables.webp
531228dcedd73736a06f34820434705de55e6628  android/app/src/main/res/drawable-night-nodpi/food_score_hero.webp
d1b074bb7d64c222422686531da8a4f7569838a2  android/app/src/main/res/drawable-nodpi/diet_explain_hold.webp
340b203018f3a4370b861a4fa49ff5e3f07c38c8  android/app/src/main/res/drawable-nodpi/diet_explain_pace.webp
8979a4cab1b291cdc964a82b799c076567c45859  android/app/src/main/res/drawable-nodpi/diet_explain_path.webp
0b89487e2d616e1e571d0102224eac57b7ca0f74  android/app/src/main/res/drawable-nodpi/diet_form_balanced.webp
6601aa5e0fa342ba896216b4f354e668ed2f800b  android/app/src/main/res/drawable-nodpi/diet_form_dash.webp
4bca8aca1f1ca793e5a755372f1b8ea6337c9995  android/app/src/main/res/drawable-nodpi/diet_form_fasting.webp
4c6195a65ae0dfbf2c2c24f486a1ded1cab16585  android/app/src/main/res/drawable-nodpi/diet_form_flexitarian.webp
9a3359c7fc6b94701dcaec2aa6edd24c743be304  android/app/src/main/res/drawable-nodpi/diet_form_highprotein.webp
dff56feebf0a21edf493cc860393e380dd3790a1  android/app/src/main/res/drawable-nodpi/diet_form_keto.webp
6ba6c35506f5c5c19368419a3e4a316f4a3520ae  android/app/src/main/res/drawable-nodpi/diet_form_lowcarb.webp
5758a983fc03f5e6ab379a0e6675d0214334f82a  android/app/src/main/res/drawable-nodpi/diet_form_lowfat.webp
e16fd5b94fa545d9f2c0649accbd50c87f635e4b  android/app/src/main/res/drawable-nodpi/diet_form_mediterranean.webp
4a5e3a41928a5ed7557d6f520a202e7fc0f386aa  android/app/src/main/res/drawable-nodpi/diet_form_pescatarian.webp
c3727abc8846fffe90712bcb35baca40176edfe9  android/app/src/main/res/drawable-nodpi/diet_form_vegan.webp
e3dc6fedadfe066beb464e1487ffa94e6461baec  android/app/src/main/res/drawable-nodpi/diet_form_vegetarian.webp
0ecaabbcdd6644ba8354b2ed7bbaab1022d91612  android/app/src/main/res/drawable-nodpi/diet_goal_gain.webp
73f88f674e2890c66325d8c303ba03885f437b33  android/app/src/main/res/drawable-nodpi/diet_goal_gain_f.webp
bbfc239a456da7a0cce5df5481f42e251a760566  android/app/src/main/res/drawable-nodpi/diet_goal_gain_m.webp
0d9876f1afb34d03b0b636f96f5d9f67e3587427  android/app/src/main/res/drawable-nodpi/diet_goal_lose.webp
52810837ce3624c5e406c32037b8970b7e73f9c5  android/app/src/main/res/drawable-nodpi/diet_goal_lose_f.webp
b75812e5e23546b781873d408ae8880f42ce738e  android/app/src/main/res/drawable-nodpi/diet_goal_lose_m.webp
641762407e1307ccd8a35c2bc3cce56d251b968e  android/app/src/main/res/drawable-nodpi/diet_goal_maintain.webp
d7c42f084e99bbf52810a1dda883f17a9096fe72  android/app/src/main/res/drawable-nodpi/diet_goal_maintain_f.webp
f6cb8310b8fdd244c78f7fb5458e2ff114fe85d6  android/app/src/main/res/drawable-nodpi/diet_goal_maintain_m.webp
81d91de7a47d3e9744e892dcc67649aa70608e07  android/app/src/main/res/drawable-nodpi/diet_goal_recomp.webp
265906f62130601cb66314c1281be183cdc688a8  android/app/src/main/res/drawable-nodpi/diet_goal_recomp_f.webp
352052c95b70484abc47cea414783f993991c8fa  android/app/src/main/res/drawable-nodpi/diet_goal_recomp_m.webp
68f3cc006116161dcd03d61e97eb985219b63fbe  android/app/src/main/res/drawable-nodpi/diet_stage_goal.webp
bc10b55ca5f6a21e5a873f348c76bae13355e382  android/app/src/main/res/drawable-nodpi/diet_stage_half.webp
eaf7436ec8c36e024beec7c9b693bb85a407072f  android/app/src/main/res/drawable-nodpi/diet_stage_hold.webp
33532566afe6d036bc4084ad5249d241ba23956f  android/app/src/main/res/drawable-nodpi/diet_stage_quarter.webp
4a9b1f0c545a2976f54a1081d9382f9a05c1564f  android/app/src/main/res/drawable-nodpi/diet_stage_recomp.webp
41c56189907d2a8ad93aa5b7fc3a0a06eb0166dc  android/app/src/main/res/drawable-nodpi/diet_stage_start.webp
80129ce9f5e2e96e62c7dc54051e0cbd1fb90997  android/app/src/main/res/drawable-nodpi/diet_stage_three_quarter.webp
af448b7bc75e335c11b8378907359dac9265a56d  android/app/src/main/res/drawable-nodpi/food_hero.webp
3d253195f1e9b9a89ec648d62c8299b9466b8eb9  android/app/src/main/res/drawable-nodpi/food_motif_alcohol.webp
41b690b20c2d419336f47fea032cff786f6589ce  android/app/src/main/res/drawable-nodpi/food_motif_bread.webp
55ca7f6200cbbe9a679f2848c162edc1bf0a8e7b  android/app/src/main/res/drawable-nodpi/food_motif_dairy.webp
5fe29cd2d7a277452a271a2b126fba7709690037  android/app/src/main/res/drawable-nodpi/food_motif_dishes.webp
f23b19decbcef70d823f29c10f48bf30395da3c5  android/app/src/main/res/drawable-nodpi/food_motif_drinks.webp
76429c2bc371ba58bcf4d5ab4373da0085f508be  android/app/src/main/res/drawable-nodpi/food_motif_eggs.webp
87887bf89eca3d7ccd9b2a4c1d010cf354fc64d6  android/app/src/main/res/drawable-nodpi/food_motif_fats.webp
7fc1cacfadeeba9808c116cf4d8fc8b7283c7af2  android/app/src/main/res/drawable-nodpi/food_motif_fish.webp
942b5e118e78f1ab457048ebb51e6106a5ebb36a  android/app/src/main/res/drawable-nodpi/food_motif_fruit.webp
bbba6fc260f22f232ce85b7afed1bd5ea1961d2b  android/app/src/main/res/drawable-nodpi/food_motif_grains.webp
b1724dfba69ad523a872cc8436151c44ecbf4ff0  android/app/src/main/res/drawable-nodpi/food_motif_legumes.webp
222f57f822d9affcf959ba2ea7e1205de4d9c1c6  android/app/src/main/res/drawable-nodpi/food_motif_meat.webp
098f08b3b7f01d9cbac83ff9329f8807e5b6ff6e  android/app/src/main/res/drawable-nodpi/food_motif_poultry.webp
66cb53f5848316d411e2bcf7429198ed184e7ce2  android/app/src/main/res/drawable-nodpi/food_motif_salt.webp
7aac063964e1577945361d1d1dc8127f107b5754  android/app/src/main/res/drawable-nodpi/food_motif_sweets.webp
8db51043af2cbce4dc561200ee81ce04ee0bc042  android/app/src/main/res/drawable-nodpi/food_motif_vegetables.webp
2e608c3362b3b68cbc070903dffe28e03a6db7c1  android/app/src/main/res/drawable-nodpi/food_score_hero.webp
bcdcdb0b2e13560fb2770e291295dd11af82bece  android/app/src/main/res/drawable-nodpi/scene1.webp
2dbd2a3e8dfd27564f8fe63690e3ebac5bf0a9aa  android/app/src/main/res/drawable-nodpi/scene10.webp
f1743fe094c5d0a319e467f58b20fce106ca95f8  android/app/src/main/res/drawable-nodpi/scene2.webp
226a5cdb1d2cca81a0ac643668c6ade2d82f6afc  android/app/src/main/res/drawable-nodpi/scene3.webp
dc3689a307cfdfa6f8eb45a21c6635eaa0ee899c  android/app/src/main/res/drawable-nodpi/scene4.webp
666a2de69661cea08a47c7dfba9166315324b4de  android/app/src/main/res/drawable-nodpi/scene5.webp
dc78be887e4f9ef1f55ea0d83a40dc04c7594264  android/app/src/main/res/drawable-nodpi/scene6.webp
a7dce9da4b863f389e90c073399893a74bd0be37  android/app/src/main/res/drawable-nodpi/scene7.webp
f212afca7b6b311a2c26429a30b44d0da07a9376  android/app/src/main/res/drawable-nodpi/scene8.webp
18d3e0e029bfe37e3d7f1245ab5f9a40cef69063  android/app/src/main/res/drawable-nodpi/scene9.webp
1100021db08c0f055c1debc65978c86eb1d287c3  android/app/src/main/res/drawable-nodpi/scene_helping.webp
3bab4d8b9919d194f1065935d50eb7cacdd5b3cc  android/app/src/main/res/drawable-nodpi/scene_problems.webp
ea98a61efd31d1133ce0870ea822fdac1dfb9791  android/app/src/main/res/drawable-nodpi/scene_roadmap.webp
452fba3ea6f7cbd366758123696ddb7260c6954a  android/app/src/main/res/drawable-nodpi/scene_wishes.webp
1208f98dcc76bfbbcbe6a01657c3a3a589879e17  android/app/src/main/res/drawable/ic_launcher_background.xml
b7e0e99ef262220a29e691956e65b64fe4a8dcf3  android/app/src/main/res/drawable/ic_launcher_foreground.xml
a94b8938f783f51128008753dd3895bc0777392a  android/app/src/main/res/drawable/ic_launcher_monochrome.xml
4873a991b5455731252e0804beb5398380abdbcc  android/app/src/main/res/drawable/ic_stat_heart.xml
3b86f138068b192026ca1158e8992a3c5f3297c1  android/app/src/main/res/drawable/ic_widget_charge.xml
1f499320c25175c80550ee7fbb0e3b065e55d30c  android/app/src/main/res/drawable/ic_widget_effort.xml
ac170c46b7386f4cb2ac71b38fe8c553808ccd0d  android/app/src/main/res/drawable/ic_widget_rest.xml
4323658eee4afcfde8e3d1078d926ad381797e43  android/app/src/main/res/drawable/ic_widget_strap_battery.xml
047c92f6e2212473dc436020afed689527076d44  android/app/src/main/res/font/inter.ttf
35b22aa95fbfd40a663ec70148ba7f7ecd4c82e9  android/app/src/main/res/layout/noop_widget_error.xml
8fde45638ac86d7eaeea3d6cc170ab0bf8587dd4  android/app/src/main/res/mipmap-anydpi-v26/ic_launcher.xml
9d7b5a51d9bb1ce71e974619c21bebb3dcc26ece  android/app/src/main/res/mipmap-anydpi-v26/ic_launcher_navy.xml
8fde45638ac86d7eaeea3d6cc170ab0bf8587dd4  android/app/src/main/res/mipmap-anydpi-v26/ic_launcher_round.xml
748b7b153227628d3b6cc2cc9becb329a3008533  android/app/src/main/res/values-de/steps_view.xml
5676dcaed2d13924463f78cd5d90802c9910d2ed  android/app/src/main/res/values-de/strings.xml
ff914b5502b79609b97cee75ecc38db598ffac6f  android/app/src/main/res/values-es/steps_view.xml
42a7425cbd17fe2d9678d4fe51f21234f4548abb  android/app/src/main/res/values-es/strings.xml
05f99961097384bd0a5dadb9ead9010caec15954  android/app/src/main/res/values-fr/steps_view.xml
2de2cc4087e60ec4edaa1cbb5b6376e3b8bbe2dc  android/app/src/main/res/values-fr/strings.xml
bb8b8a078c8456022f0b2b7583503e2966ba9be6  android/app/src/main/res/values-it/steps_view.xml
bc405faed20974eb75a9b63adde4ba54c4cf3a98  android/app/src/main/res/values-it/strings.xml
5cb22c6b8c0ba15b1dedeb315bc289e65b5a0658  android/app/src/main/res/values-pl/steps_view.xml
9a168c30d91a1eb193aad04221805fcac5e9d7b8  android/app/src/main/res/values-pl/strings.xml
bedc42884e1e8292418c157b14c11771046e3820  android/app/src/main/res/values-pt-rPT/steps_view.xml
cef0fb8423a2295c3a7dc471ba318430426ec0a4  android/app/src/main/res/values-pt-rPT/strings.xml
b7dd1b31b6a90ff0044dc611892dfa3d432f10dd  android/app/src/main/res/values-ru/steps_view.xml
568453ec6479716575342255095fc3090ca1e126  android/app/src/main/res/values-ru/strings.xml
701592ce3a255751f936e811fa5133fd540233d9  android/app/src/main/res/values-zh/steps_view.xml
1a1ae306708418e54bf0c7cb60cfbd04799c98ab  android/app/src/main/res/values-zh/strings.xml
f3709d05a51b4335115e1d26272ec78a01bcb506  android/app/src/main/res/values/colors.xml
74b4ecbb76296a605dd440e200dfa688051b1c40  android/app/src/main/res/values/steps_view.xml
0584e123af7a43fbf12e1281c96933b78c4e1fd4  android/app/src/main/res/values/strings.xml
6c2e2a13233d73c2c480211452017c2445a4b714  android/app/src/main/res/values/themes.xml
52193322bd292c60143fcbbfaa9ba5a013a3a3a9  android/app/src/main/res/xml/data_extraction_rules.xml
a9faaad430aa23c2eaa85bf2344ad3d63ca34151  android/app/src/main/res/xml/file_paths.xml
562646e5a0ab28072ede8cdba003a9fbedbbfa78  android/app/src/main/res/xml/hr_widget_info.xml
b74873aff6891913de883520c19243490d4eb5ba  android/app/src/main/res/xml/network_security_config.xml
a6647c2a271e7e956763dc4700f31fc992a5dec6  android/app/src/main/res/xml/noop_compact_widget_info.xml
5fd0b7578ba6f48ee59fe46bb9a1605d32616256  android/app/src/main/res/xml/noop_widget_info.xml
67f6d8cbdbccaab9ab727e06071783e9d26a8e07  android/app/src/main/res/xml/stress_widget_info.xml
f3c8a5157400be71b4af0c3f3ab058800f2dad8a  android/app/src/test/java/com/noop/BuildIdentityTest.kt
3c4ef98e1ae446947709184df2ec930a168dfcaa  android/app/src/test/java/com/noop/CrashCaptureTest.kt
4d974eff9b28a4d0fd515218e28c2ec1d28ef2a7  android/app/src/test/java/com/noop/alarm/PhoneAlarmWeekdayTest.kt
b1bc9d5e0abfa058d3efc9e388427f823910a985  android/app/src/test/java/com/noop/alarm/SleepWindowWatcherTest.kt
ea54fb191bba6148362d8628a2069d967fcfef6b  android/app/src/test/java/com/noop/analytics/ActivityCostEngineTest.kt
336e2e812e9202bedec1cf03b6ce45984196ee58  android/app/src/test/java/com/noop/analytics/AnalyticsTest.kt
a946f723778378eaf2d84bc3ab9d3797e759accd  android/app/src/test/java/com/noop/analytics/BanisterBaselineTest.kt
d15506d6688af73e8982482cdde171861b106f57  android/app/src/test/java/com/noop/analytics/BanisterParityOracleTest.kt
b0517ac320b1d58cdb10f7b3533ab6218f2b2ca5  android/app/src/test/java/com/noop/analytics/BaselinesSigmaDaytimeTest.kt
732e1d751cfded0e5d21bf18fc68b445d3d4e32c  android/app/src/test/java/com/noop/analytics/BatteryCriticalAlertTest.kt
fcb16b80bea8dabe7ab271d31203edcc96988e3e  android/app/src/test/java/com/noop/analytics/BatteryEstimatorTest.kt
fa60ec5fbce4d13bcb1a5cc071134b6b6b4f382e  android/app/src/test/java/com/noop/analytics/BatteryEstimatorTraceTest.kt
90d227178e2980ccc6c6372bf60d751ffb35ebe1  android/app/src/test/java/com/noop/analytics/BatteryRuntimeAlertTest.kt
01286895ce7a98d3e8d6dd21d49c57947c32a60b  android/app/src/test/java/com/noop/analytics/BatterySocLineFormatTest.kt
c36e43bbc84bd84610cc64a5ee70b73f5fe8e1f5  android/app/src/test/java/com/noop/analytics/BoutCalibrationDiagnosticTest.kt
2ff616bb2f5078d9e37034b3595f31bfe9ec9203  android/app/src/test/java/com/noop/analytics/BreathPacerTest.kt
381554ddafff4e046c58d00dd5dea8acb4a2ea0e  android/app/src/test/java/com/noop/analytics/BreathProtocolPlayerTest.kt
4dbc60c86d9067647ae8c7649abc273d24d09b2e  android/app/src/test/java/com/noop/analytics/BridgedNightGroupsTest.kt
1687d2f5fee663a67518f6138db0b60dab098218  android/app/src/test/java/com/noop/analytics/ChargeBaselinesTest.kt
d7d3aa41c1bcd3ddcac494e8fdf5efb9c32f4d80  android/app/src/test/java/com/noop/analytics/ChargeEffortRestScoringTest.kt
47eac3dea4f59afae28ccaf0af36bfd9744b4ca2  android/app/src/test/java/com/noop/analytics/CircadianEngineTest.kt
2776403ff59dab21d4ad59e35d988dce1c13ffc3  android/app/src/test/java/com/noop/analytics/ConnectionReadoutTest.kt
91562b74c921488dea0f3aa997c694e5e8831976  android/app/src/test/java/com/noop/analytics/CyclePhaseEngineTest.kt
0dbda1a0abf70fe907947df787ed71695839a6d9  android/app/src/test/java/com/noop/analytics/DayBoutHrMaxAgreementTest.kt
cf01aa8dee23a7d88286ea39bad79ba9ce21d76d  android/app/src/test/java/com/noop/analytics/DayCaloriesTest.kt
e46525f6187fe75aad2adf40bb981ed1a939a2de  android/app/src/test/java/com/noop/analytics/DetectionFunnelTest.kt
c263b2bc6944f912ada91994ec154f88b6639562  android/app/src/test/java/com/noop/analytics/DeviceEraEpochTest.kt
e01560a18c24a0d76148b20ff773456904fc6dcf  android/app/src/test/java/com/noop/analytics/DisplayTraceTest.kt
ae1c6b703e75c421a761ff57bcd19c58b56f44fd  android/app/src/test/java/com/noop/analytics/EffectiveEffortTest.kt
dd4d7d34b6a0dbf8a2dc3db198279282ceb6445d  android/app/src/test/java/com/noop/analytics/EffortDayCalibrationTest.kt
7d11a506e859bd1883fa41129665b0b7d611b367  android/app/src/test/java/com/noop/analytics/EffortScoreFunnelTest.kt
c6baa31921c5ba1f18ccfd37fb4eb6603cf20d5f  android/app/src/test/java/com/noop/analytics/FitnessAgeEngineTest.kt
fe61383563657645be934cff76b3ae56de2b24df  android/app/src/test/java/com/noop/analytics/HRVReadinessTest.kt
bbc5ea48c6ea80de6906d55a2ba57d81cbbf9284  android/app/src/test/java/com/noop/analytics/HeartRateRecoveryTest.kt
fb08950de95aadcb31f98769eb8794a00f0ddad4  android/app/src/test/java/com/noop/analytics/HrvBaselineRecalibrationTest.kt
e2ecda72d3ba0f4b7c9cdc4a13f337ee997e5637  android/app/src/test/java/com/noop/analytics/HydrationImportTest.kt
7426ef072a02e531f6d22f36b6cb95dbb3939afb  android/app/src/test/java/com/noop/analytics/HydrationRemoveTest.kt
1ac3b043a370e8b3de35f2069aa61dbddca77f7f  android/app/src/test/java/com/noop/analytics/HypnogramCoverageTest.kt
8ca1579bd6f1919a0338e95802349ed7c83214a9  android/app/src/test/java/com/noop/analytics/IllnessDistanceTest.kt
9c55e2371078ccc128ae6fc126cac5f98b68a061  android/app/src/test/java/com/noop/analytics/IllnessSignalEngineTest.kt
b477031d5981bc34ac3b7d9b8871801e2babec90  android/app/src/test/java/com/noop/analytics/ImportColumnCoverageTest.kt
a093e92b580184df14cd02c1e965cca2c90852ab  android/app/src/test/java/com/noop/analytics/ImportTraceTest.kt
a713497aa33f5421b837c4ccfb0611a20d25b65b  android/app/src/test/java/com/noop/analytics/ImuFeatureExtractorTest.kt
a27e6091e258bacb2169a20c6a7740d96520e84f  android/app/src/test/java/com/noop/analytics/Issue259PreOnsetClampTest.kt
d1d0d70196632879593cf84c355fef8280c65f54  android/app/src/test/java/com/noop/analytics/LabBookProjectionTest.kt
b578d890fa8147938817b2c391b270536b81ceee  android/app/src/test/java/com/noop/analytics/LinkBankedSummaryTest.kt
b7ea9c3dd7beaa9a3bc06310ec8d5e4243138b27  android/app/src/test/java/com/noop/analytics/LocalDayBucketingTest.kt
8cbf104832ba7b13d866c36dd3ffd7633573603e  android/app/src/test/java/com/noop/analytics/MainNightConsistencyTest.kt
7ccf15e118ceb6fe4aad4db7b0f590794f7a0e13  android/app/src/test/java/com/noop/analytics/NightsSinceNewestValidNightTest.kt
cf9712dafab664db1ca439586e50853e93d96415  android/app/src/test/java/com/noop/analytics/ProfileWeightSyncTest.kt
c6d94f9f391583c3c61af61a8e9a0a75353bdcc7  android/app/src/test/java/com/noop/analytics/RD1LogDomainTest.kt
1c16b5e45f5a76f3d9ae0873b0485b323cb1a8db  android/app/src/test/java/com/noop/analytics/RDConfidenceTest.kt
eb2682cde761b6e2c7856bcb7b832f76335c8006  android/app/src/test/java/com/noop/analytics/ReadinessEngineTest.kt
015d7264f5840fa7726debfcfa78480bf618fd5b  android/app/src/test/java/com/noop/analytics/RecentHrvCoverageTest.kt
7a306cfedec733e55d5f7dbd084d14ad240cbf4e  android/app/src/test/java/com/noop/analytics/ResonanceEngineTest.kt
7ed6911b234167a249953ed7acb65a3753864ed3  android/app/src/test/java/com/noop/analytics/RouteMathTest.kt
3a879363626b4184472ac0abbdad781b212b0974  android/app/src/test/java/com/noop/analytics/RrEmissionStatsTest.kt
2c30621dfd685613e64c81a2f42a8f6d0d679881  android/app/src/test/java/com/noop/analytics/ScoreConfidenceCacheSigTest.kt
b806299938a35a3c23ee24235aed15d2007ae24a  android/app/src/test/java/com/noop/analytics/SedentaryDetectorTest.kt
e70dde20340f1e030cf1ca4620742b26a49be868  android/app/src/test/java/com/noop/analytics/SkinTempDisplayTest.kt
1b0b923d336fd91e6816eeffdd0f3236e12f1850  android/app/src/test/java/com/noop/analytics/SkinTempLeadReadingTest.kt
fe08756693a3c977308564fc4e20198ddf8d8b18  android/app/src/test/java/com/noop/analytics/SleepDebtTest.kt
083a4b54e780d32b3ce3318c139fdc92ccbe365e  android/app/src/test/java/com/noop/analytics/SleepEditDurabilityTest.kt
7bb27eddc96fa52d05cd74ca8c3e0261582436fe  android/app/src/test/java/com/noop/analytics/SleepMarkTest.kt
a671c82dca8c89b132ccb72317ea183f1b5e1f46  android/app/src/test/java/com/noop/analytics/StepsCounterTest.kt
47da81c14fd1708c5384c3569d0b3f49aa36f873  android/app/src/test/java/com/noop/analytics/StoreProbeTallyTest.kt
1ea6709d5f326aed5188cb7ebd793c267ec58ae0  android/app/src/test/java/com/noop/analytics/StrainBanisterDenominatorTest.kt
68575c88c81661c93f7b7840005dc46458893f6e  android/app/src/test/java/com/noop/analytics/StrainRestingHrTest.kt
1e2aab67a030c18a8ddc5b6e3755e491e7b602b5  android/app/src/test/java/com/noop/analytics/StrainSampleDurationTest.kt
de6d98a24c43f44970ae7c62f9ecc06601878a3f  android/app/src/test/java/com/noop/analytics/StrainScorerDenominatorDomainTest.kt
19c5194f284474d184db641df4eae89c04ed7fa4  android/app/src/test/java/com/noop/analytics/StreakCalculatorTest.kt
648f1f458cf9ad0675be2248e69cce192e8b2ef6  android/app/src/test/java/com/noop/analytics/StressOnsetDetectorTest.kt
de5dca9966eba1ac2ebd02308970039c1ec6fa02  android/app/src/test/java/com/noop/analytics/V5HealthSignalsTest.kt
aefda2c31d316a0ebd2b3e49798a2e4d1ddfbe31  android/app/src/test/java/com/noop/analytics/VendorRespRateTest.kt
1d703bd2f592134d0638c690fb3b17a4556db3b8  android/app/src/test/java/com/noop/analytics/VitalBandsTest.kt
4774c2488149d31ed681b855626979758628f3de  android/app/src/test/java/com/noop/analytics/VitalCarryStalenessTest.kt
12f34ae1ba2da7f07ce339eb69b53f5a17a3c2e0  android/app/src/test/java/com/noop/analytics/Vo2maxCaloriesTest.kt
7cb855d966e529e467c0147b7b4279145cd257dd  android/app/src/test/java/com/noop/analytics/WorkoutDetectorTest.kt
1e13254cb837552eac3f7bea9da7fda9b7289b27  android/app/src/test/java/com/noop/analytics/WorkoutSportTest.kt
0955ead495984892c8de22bba60358d334d21a3b  android/app/src/test/java/com/noop/analytics/WorkoutsTraceTest.kt
dd051c7f61d75828a5e5fc5eb8f411affb76dc9f  android/app/src/test/java/com/noop/ble/AdvertisingNameProbeTest.kt
01e70b9f22143dd37761b74ca2bed6d3675588b0  android/app/src/test/java/com/noop/ble/BackfillContinuationTest.kt
6eed1fdb95d1040f6c6f61d5dc39d24d9a5bd27a  android/app/src/test/java/com/noop/ble/BackfillDrainGateTest.kt
b2160f692490531f8a2a1cef996cb52a8913d897  android/app/src/test/java/com/noop/ble/BackgroundHealthTest.kt
1970baa0794a08c63a66256f4a750a0367ce2da8  android/app/src/test/java/com/noop/ble/BatteryPackProbeRedactionTest.kt
3634c27e40772b10cda8172b46c262abe4b7a439  android/app/src/test/java/com/noop/ble/BatterySourceTest.kt
6a777e3fccf3d5d548c4d08e8381fa4958a265b3  android/app/src/test/java/com/noop/ble/BleStatusLabelsTest.kt
f4528481c1b25cfd5f7e95c4396f3fef2f2d2fe0  android/app/src/test/java/com/noop/ble/BodyLocationProbeFormatTest.kt
002fa21bc206ac93e39c2bb87d64eb4b85f613eb  android/app/src/test/java/com/noop/ble/BondLoopSalvageProbeTest.kt
c8c64aea2d8a543002d7c17591b760f1cd8f9585  android/app/src/test/java/com/noop/ble/BondRefusalCoverageTest.kt
4bcdf3ee81c10672c84ed46428dc11ff4a498dfd  android/app/src/test/java/com/noop/ble/BondRefusalGiveUpTest.kt
a72dd2e5d8efef776a3571e73286b1f7e528ef83  android/app/src/test/java/com/noop/ble/BondStateTraceTest.kt
e85e62304b6c00684cf5464875d8cbd72e6a9d84  android/app/src/test/java/com/noop/ble/BusyRetryDuplicateWriteTest.kt
bb88ed9a0cce1d4d909ff7fdfaadbe4a30e8d97c  android/app/src/test/java/com/noop/ble/ChargingAndReleaseTest.kt
e25eb2881219e80696fe1d4422592db292b26e9a  android/app/src/test/java/com/noop/ble/ClientHelloAckParityTest.kt
9922cd6f853ed8c10db096d04a1207268a55a140  android/app/src/test/java/com/noop/ble/ClientHelloAckTest.kt
1649e199cb38127cba0a9ca81dc176e559dca1bf  android/app/src/test/java/com/noop/ble/ClientHelloDeclinedLineTest.kt
b98a415bd0f0d99b7ddc0fb3f3eb7c415b660fdc  android/app/src/test/java/com/noop/ble/ClientHelloEncryptionSplitTest.kt
c899113aa8cbad1f763e94ac4dce2a6b178f7374  android/app/src/test/java/com/noop/ble/ClientHelloOutcomeTest.kt
b37e7f3b0414ce2a9d648eb363fae6f5d2d5c013  android/app/src/test/java/com/noop/ble/ConnectionDownReasonTest.kt
9c6b1216fce00ae185f6e1dc5e61b10740f6a15f  android/app/src/test/java/com/noop/ble/ConnectionPriorityTest.kt
8d58d9db05fde556863075ee887957aad88c160c  android/app/src/test/java/com/noop/ble/ContinuousHrvWindowTest.kt
112d5429ae3d9b74a0d5a4331b7b7f88bf93abdc  android/app/src/test/java/com/noop/ble/DataRangeScanTest.kt
de95d69ebb8bfd9faaacf60f768a8a5523fe4981  android/app/src/test/java/com/noop/ble/DisUnbondedReadTest.kt
6c18519e7c49d4fb1176c04ffa45fd8eedb20e2d  android/app/src/test/java/com/noop/ble/EmptyBankingClassifierTest.kt
e70d2dcda33b1fcfe2c4f96b1280ee499c4d2cf4  android/app/src/test/java/com/noop/ble/EstablishTimeoutTrackerTest.kt
dfb2d57045980f83681646590d5e7070522e50aa  android/app/src/test/java/com/noop/ble/EstablishedWhoopModelTest.kt
6785f10268adc5dbe9ec1f41d79a80cd8eb1047f  android/app/src/test/java/com/noop/ble/EventCensusPackAddressRedactionTest.kt
33210c7994008f0cda416fa82e0aaf4344d71c78  android/app/src/test/java/com/noop/ble/ExperimentalDriversTest.kt
6cf99654226fd6668c3dde077ad7ebb162b632f3  android/app/src/test/java/com/noop/ble/ExplicitBondTest.kt
8cb3a6dbb940b9c8fd9ee5b61f3d0ec5ea1a399c  android/app/src/test/java/com/noop/ble/ExtendedBatteryProbeFormatTest.kt
9b1f824197e9dc69a40be8ae422d6eca354538e6  android/app/src/test/java/com/noop/ble/FirmwareAttributionTest.kt
1253dbd88510d7e46096f6debcd35d2f128334c9  android/app/src/test/java/com/noop/ble/FitnessMachineTest.kt
b80cdfdb2c92fa2e8b2588b351a6961f528fea1a  android/app/src/test/java/com/noop/ble/FitnessSensorTest.kt
e89053320e42886a4d27f27576cfa60d34936004  android/app/src/test/java/com/noop/ble/FrameGateTest.kt
9a9f685a15472ed73b7bc0a699e3f065bdf122c0  android/app/src/test/java/com/noop/ble/FrameRejectDiagnosticsTest.kt
970ec27de7c6f29ce05938a610e8777deb6d830b  android/app/src/test/java/com/noop/ble/FrameTimingSummaryTest.kt
1371b5d6dac5943962c621ed2165ab658191d9e9  android/app/src/test/java/com/noop/ble/GattCapabilityTest.kt
06d347c647cfab3ed37c88b3233408a1c53577f3  android/app/src/test/java/com/noop/ble/GattCrashSafetyTest.kt
963b3db64818c276e5f6774a448b656499d18eff  android/app/src/test/java/com/noop/ble/GattTreeParityTest.kt
9ef7e238ec9877f1182ad4ec751e6f879a3f83a5  android/app/src/test/java/com/noop/ble/GattTreeTest.kt
bd8139133415603aff140d62ce891179a621a145  android/app/src/test/java/com/noop/ble/HelloSuppressionTest.kt
30af9621c8b247ea96cf78bc3b80b8c4e79e8929  android/app/src/test/java/com/noop/ble/HrBroadcasterEncodeTest.kt
e29cac6da8ab821edd262f9c50d530faae4c7e29  android/app/src/test/java/com/noop/ble/LapsedRealtimeReArmTest.kt
84faf29dd48361001282632205c16a68c1bf84ae  android/app/src/test/java/com/noop/ble/LastSyncAttributionTest.kt
afbacea35eb235c756781edfc9bd11fb91b5752d  android/app/src/test/java/com/noop/ble/LowRefreshCadenceTest.kt
9b5b88c9f8ea2494f1a38228487d8bd64e01f2f9  android/app/src/test/java/com/noop/ble/MtuServiceDiscoverySequencingTest.kt
76aa474cdc889b9683c20028878778c45df46748  android/app/src/test/java/com/noop/ble/NeverBondedSelfDropGiveUpTest.kt
fa4975d8bf383362dfc1d25d2289d47fa66e8f68  android/app/src/test/java/com/noop/ble/NotifyDayStateCacheTest.kt
c664b4240af174c0ce562662a8fb88de3094f0d1  android/app/src/test/java/com/noop/ble/OffloadThroughputTest.kt
13a25dac33e180e9f11d354c2678db79cedabf55  android/app/src/test/java/com/noop/ble/PassiveReconnectDecisionTest.kt
89aec395ef18496734ef329abc0cf03ca9ec7598  android/app/src/test/java/com/noop/ble/PassiveReconnectWaitTest.kt
a8f12b2e0f0dc28ccf3c219c8b2982fe6e967195  android/app/src/test/java/com/noop/ble/PendingSyncDiagnosticTest.kt
8d2ce7f08890cbfc61c205cd9d22574dd690d150  android/app/src/test/java/com/noop/ble/PiiRedactionTest.kt
1b9a279048dec9530b94893e89cb53c586f41d47  android/app/src/test/java/com/noop/ble/PostBondTimeoutLoopDetectorTest.kt
907c4c6d73628174d705126ac0dd0266681da62c  android/app/src/test/java/com/noop/ble/PreferredPhyTest.kt
8f4c456a0de539c41eb884137fcf7d8352e34c85  android/app/src/test/java/com/noop/ble/PresentScanKeepsConnectionTest.kt
dc086bf044941fd4f513a4103379f9ebe8dfe8cd  android/app/src/test/java/com/noop/ble/PuffinDeepBufferLogTest.kt
93cf5910addc8481e9ea8915a0fad0aa307a37ee  android/app/src/test/java/com/noop/ble/RealtimeReArmOnDropTest.kt
55306e34de5e61f16c39b0a2d8353731c881cd0b  android/app/src/test/java/com/noop/ble/RssiReadingBandTest.kt
2fd0c5bc787cb1361e5207f84c99cb02030ae085  android/app/src/test/java/com/noop/ble/ScanAdvertisementSummaryTest.kt
0883e6cd635c34e4046b741b7811093665a21ec1  android/app/src/test/java/com/noop/ble/ScanFailureRecoveryTest.kt
96dc1018a732239335c9a7a9d55577462a689dff  android/app/src/test/java/com/noop/ble/ScanPowerBackoffTest.kt
66320ebf95de2c6e21736ae571b31cd847a32798  android/app/src/test/java/com/noop/ble/SourceCoordinatorAdoptionTest.kt
785b3d3400c88d74efc82edc8dad58912c357b7c  android/app/src/test/java/com/noop/ble/SourceIdentityTest.kt
4da1944e6d5ff28077781ac93da667f75f99c5a2  android/app/src/test/java/com/noop/ble/StaleBondRemovalTest.kt
e255dab804a17d6b65964d4455380d484c505e02  android/app/src/test/java/com/noop/ble/StalledLinkDiagnosticsTest.kt
48c43c331194d33fddc6511ff0c27fa312e3ad6f  android/app/src/test/java/com/noop/ble/StandardHeartRateTest.kt
6ad1ce5e1008a5bea837efea784bafc45bafee53  android/app/src/test/java/com/noop/ble/StandardHrHostReceivedTraceTest.kt
a310dd5173b26d61c682ac55ec64036a6b0bb1ef  android/app/src/test/java/com/noop/ble/StandardHrNotifyLineTest.kt
39b181426d5b52d048b9d26bd00a384117e999ca  android/app/src/test/java/com/noop/ble/StandardHrProximityTest.kt
0e0557cd9f6fefd3f369959ab5c4011727fa1e30  android/app/src/test/java/com/noop/ble/StandardHrSensorFormatTest.kt
34c7484e5b30a5fe12445f091fdf18c51666a2f4  android/app/src/test/java/com/noop/ble/StrapClockAttributionTest.kt
30df6b097b2fe13fbedb2100ee8718642f04aff6  android/app/src/test/java/com/noop/ble/StrapEventRoutingTest.kt
f256f29a2ce08768d297db6fdbcebe579d2c1f6c  android/app/src/test/java/com/noop/ble/StrapLogDomainTagTest.kt
d58eeec610360e9a711d20abbd5e74728faa2951  android/app/src/test/java/com/noop/ble/SuccessfulOffloadHookTest.kt
0c3c2ad7054d1faa8ba58cdae034a107876f2c5f  android/app/src/test/java/com/noop/ble/SyncNowGateTest.kt
1e96b4d9b99311802200d3c5dbcdd6e197872ca2  android/app/src/test/java/com/noop/ble/SystemInitiatedConnectTest.kt
cd605fbb48f06f8a006a03afd1fd3fbd0b00dbe9  android/app/src/test/java/com/noop/ble/TimeoutSyncErrorTest.kt
7d1d6fc78f78c0137395a1ed7d8ea7c3c6abeaaa  android/app/src/test/java/com/noop/ble/UnbondedOffloadProbeTest.kt
e83b8c2a85cbb34d1b68cb434dbe23419d8886c1  android/app/src/test/java/com/noop/ble/Whoop4AlarmPayloadTest.kt
ed187c44b6a4da3159621bac3f29a7e60fc42923  android/app/src/test/java/com/noop/ble/Whoop5EventFramePredicateTest.kt
d87b03b6b9eed47d4c9ac49d920bb2563989c73c  android/app/src/test/java/com/noop/ble/Whoop5OffloadTest.kt
7db3be4cc9658536a3ad7de93bf4b22c611c8a67  android/app/src/test/java/com/noop/ble/WhoopModelFallbackTest.kt
c48125f1f456c0ef750040169741358a4549e673  android/app/src/test/java/com/noop/core/CoreBackupTest.kt
182bc7acfebf2f2379c1107558aa55529808f9ec  android/app/src/test/java/com/noop/core/CoreDailyRowsTest.kt
19f9c7b6cbb7ca0df89519eeb4db015aa9b09eb7  android/app/src/test/java/com/noop/core/CoreDietPlanTest.kt
d115cb8905934eaaa06f1d8b4680649d6a19308f  android/app/src/test/java/com/noop/core/CoreGoalHostSettingsTest.kt
7902bb50cfd7624af07e66856d7528830e051815  android/app/src/test/java/com/noop/core/CoreLiftingImportTest.kt
e3f9a3113c6d349b7efcbf6300b37e8b41d920fb  android/app/src/test/java/com/noop/core/CoreReadTest.kt
681a2d6a89122d49d89d43ba46843f196a3faa17  android/app/src/test/java/com/noop/core/CoreRoomAdoptionTest.kt
19d2bc10b5e1522d9ab2b1635d4b409ffc361d28  android/app/src/test/java/com/noop/core/CoreShadowDevicesTest.kt
f727be57fa843855889af1807a33f3328dde7af9  android/app/src/test/java/com/noop/core/CoreSleepSessionsTest.kt
88a13a4a32e154996eb66e2b92f0589d21d98fab  android/app/src/test/java/com/noop/core/CoreStoredReadsTest.kt
0934963a9fa02f10d9cfff0be3912c4f3b4a9e11  android/app/src/test/java/com/noop/core/CoreStressTest.kt
04b2eef23c4f820894609d91131f0cf6033697ad  android/app/src/test/java/com/noop/core/CoreWorkoutRowsTest.kt
5e36190f30dc2fb3e9c9bf4597ce0d2da16c391e  android/app/src/test/java/com/noop/data/AllSleepSessionsUnionTest.kt
db5e2d9a3b5e4d159e0d00fc559c539988efbc96  android/app/src/test/java/com/noop/data/AutoWorkoutDismissedUnionTest.kt
568cacd4757c2ae64c03bb474df6dac8b17f98da  android/app/src/test/java/com/noop/data/BackupProvenanceTest.kt
896b8f4487f781e824bfeda408030858845e7a33  android/app/src/test/java/com/noop/data/BackupSettingsCodecTest.kt
bdca4e7a5d2ec7850e55877185928cfe6774c1bf  android/app/src/test/java/com/noop/data/CycleTrackingStoreTest.kt
c27031f0402016a1a5698c360be7b6a63f0fc6bf  android/app/src/test/java/com/noop/data/DailySkinTempAbsoluteCarryTest.kt
a52e1b1c9534e1a3f33fdb03252071f6cd4274e8  android/app/src/test/java/com/noop/data/DataBackupFacadeTest.kt
cbe9ed05ce35f85dc86dd10ac6f60fc7d0384932  android/app/src/test/java/com/noop/data/DeviceBrandCatalogTest.kt
4cbe9eec1dd735820c5756c5a0983199a51a27df  android/app/src/test/java/com/noop/data/DeviceRawSourceParityTest.kt
e9955d35c2886abbacef5a00ec0e93f9e8f55c1b  android/app/src/test/java/com/noop/data/DeviceRegistryTest.kt
f2c3fa56fe83d90bb83b9874f5c7b8f53d40a7fe  android/app/src/test/java/com/noop/data/EditMergePrecedenceTest.kt
835a9c64f1f2f0fa46ef4f6b8fa496c8025427ab  android/app/src/test/java/com/noop/data/GravityReadUnionTest.kt
c9334dc9863ba8632d9a7a9fc4c7860009c30ac0  android/app/src/test/java/com/noop/data/HrFingerprintTest.kt
b9cdc35498d14e336dfb1f8cd524ba5a1f319cf9  android/app/src/test/java/com/noop/data/HrFrontierQueryShapeTest.kt
a2b875e834739b1b0e45cb86dcc67c5ebe2fdeaa  android/app/src/test/java/com/noop/data/HrReadUnionTest.kt
6255b8f1d87f8bf8e12f475689411012c1bcffaf  android/app/src/test/java/com/noop/data/HrUnionFingerprintTest.kt
31361e6a09f4e8bd8ac28277dfe24478eb1094ff  android/app/src/test/java/com/noop/data/Issue993BareSleepTotalMergeTest.kt
10ee922a08572c1ff4d18f6a03fdf4db7a2f2267  android/app/src/test/java/com/noop/data/MergeSleepLocalDayTest.kt
f4c29faef643ec39e92ff1965c3efb970e31ebd4  android/app/src/test/java/com/noop/data/MoodStoreTest.kt
6bab6646cec813f260436e6b11edbead9ae74f1d  android/app/src/test/java/com/noop/data/MultiWhoopSourceUnionTest.kt
6cb6f71f418639a5dc3b0c2da25c1f03442618cf  android/app/src/test/java/com/noop/data/NapStoreTest.kt
c6983d24a6841634bc9f40ab93c47c8388316bbe  android/app/src/test/java/com/noop/data/RawTimelineRepositoryDaoTest.kt
a5332a9a160f199f8c63b76b6e996fad77ef4cda  android/app/src/test/java/com/noop/data/RawTimelineUnionTest.kt
e3f9a13145f5bca23fd545660047f75b042a0ac3  android/app/src/test/java/com/noop/data/ReadSpineUnionTest.kt
55b893b009dbfa2761d6e059851a34fc854ce573  android/app/src/test/java/com/noop/data/ReadoutDataRevisionTest.kt
dae3249bbec1e2ba4ee04fbf5d528c961d282267  android/app/src/test/java/com/noop/data/RecentDaysMergeOrderTest.kt
f94cc0058f055777ee18948301df6897bb709d33  android/app/src/test/java/com/noop/data/ResolvedSeriesActiveStrapTest.kt
7a272b1fb34cba0d4868592e3fc9ecb6b2238b9b  android/app/src/test/java/com/noop/data/ResolverUnionTest.kt
6a30278ecf6dacf123b9a2e12fbec36af3af36b4  android/app/src/test/java/com/noop/data/SleepSessionUpsertPolicyTest.kt
3877e3e4707ad6514d69d84504d95bde9446c429  android/app/src/test/java/com/noop/data/StandardHrMappingTest.kt
f5940bf1bac6d4d715249ff2939777cb3794a042  android/app/src/test/java/com/noop/data/StepDataRevisionIndexTest.kt
b57c0847ef4cb0995e9ce6036efd5ffcd44229c2  android/app/src/test/java/com/noop/data/StorageFootprintTermTest.kt
d81d270b9836ddc08a462304b74f51d592eb1876  android/app/src/test/java/com/noop/data/WhoopLiveCapabilitiesTest.kt
b6d622b3352c4f33a3805fc605976f9bab324b3d  android/app/src/test/java/com/noop/data/WhoopRepositoryTransactionTest.kt
f722924e34dd962877d43e52631608ab8a71755d  android/app/src/test/java/com/noop/data/WhoopSerialIdentityTest.kt
f296db82bcde065d017b95956b2c1f62c6b55b5c  android/app/src/test/java/com/noop/data/WorkoutHrDeviceKeyTest.kt
7a7a051fa8b4dbd407375af318d0da297c41a9c0  android/app/src/test/java/com/noop/ingest/ActivityFileImporterTest.kt
d9adcfc3afe54da58a2d97a04ea178e93722bb95  android/app/src/test/java/com/noop/ingest/HealthConnectActiveKcalTest.kt
8909cb7dc8500c7b44d4aa0ccc07c4781dbf1f65  android/app/src/test/java/com/noop/ingest/HealthConnectCoveredDaysTest.kt
f6c7b2a9ac30b6dd7fb76eaf13226a1d9cbb17d6  android/app/src/test/java/com/noop/ingest/HealthConnectDerivedBmiTest.kt
cb2f7c21aaa50f9230f6f17006eb9b8c8212343d  android/app/src/test/java/com/noop/ingest/HealthConnectExerciseRouteTest.kt
a5930e67ab429f8f7e6b714e4b4db51ccab4ea09  android/app/src/test/java/com/noop/ingest/HealthConnectGrantGapTest.kt
73f9d57d460578b3cf3186fab0e53272140e9cd0  android/app/src/test/java/com/noop/ingest/HealthConnectKcalIndexTest.kt
4718d321a80bf0398bb9c54dc8bb9393a251a24e  android/app/src/test/java/com/noop/ingest/HealthConnectLedgerTest.kt
025672c21db567369a8c70ed70e3c19e1201dde6  android/app/src/test/java/com/noop/ingest/HealthConnectPermissionCategoryTest.kt
3ace4375bec87580a158c830afabe98a41e1edb7  android/app/src/test/java/com/noop/ingest/HealthConnectRouteImportTest.kt
cc03d13f9c226857c525f6977ff8163bc4739857  android/app/src/test/java/com/noop/ingest/HealthConnectSelfWriteSkipTest.kt
9033038962a8decc533d44c9f293a5ab2cc0448b  android/app/src/test/java/com/noop/ingest/HealthConnectStepsDeOverlapTest.kt
96926eba16e5c86cb3032e5842f8ed8363e4e0d5  android/app/src/test/java/com/noop/ingest/HealthConnectVo2MaxExportTest.kt
72566d8f0d3df0bc51d8cca943c45c5cbc2fba66  android/app/src/test/java/com/noop/ingest/HealthConnectWorkoutTest.kt
a121bc12ea7af2a9bd0bdf96624d5b216affb3cc  android/app/src/test/java/com/noop/ingest/HealthConnectZoneOffsetTest.kt
af3974188e935500cab8994ee79df2bb3db10cff  android/app/src/test/java/com/noop/ingest/HealthExportPlanTest.kt
3810f60fa5368d3aa64af518bdf964e16edc70b5  android/app/src/test/java/com/noop/ingest/ImportProgressTest.kt
c027d6a6f19b5dc9135f4c2b069704e2ddd16f66  android/app/src/test/java/com/noop/ingest/LabMarkerCsvImportTest.kt
59fc0a9ebf23bf3c06e423fcee80520468ee7eb9  android/app/src/test/java/com/noop/ingest/LiftingImporterTest.kt
829c00e51a8162bd029ba78c8eab1fa0dc06ea25  android/app/src/test/java/com/noop/ingest/NutritionCsvImporterTest.kt
6205dc862a566a64e52b85f0c3a4b24e11983a87  android/app/src/test/java/com/noop/ingest/StreamCapTest.kt
227680c3dbdbdf50cfb7503f0b4dfcc509c816b2  android/app/src/test/java/com/noop/ingest/WhoopBiomarkerExportParserTest.kt
fcc9e5de43529365585f3f2be600344d63f0bf83  android/app/src/test/java/com/noop/ingest/WhoopCsvExporterTest.kt
00661f7a0995b0f5469ddff468608af9a0ca8b12  android/app/src/test/java/com/noop/ingest/WritebackResultTest.kt
f9bbefe79d44a0a82e4cbc105bae6e60106d248f  android/app/src/test/java/com/noop/location/RoutePointStoreTest.kt
aac6b3a621bdec9213ee5c6cab2bf1daae05d2ee  android/app/src/test/java/com/noop/location/TrackFilterTest.kt
6417b189e247742413c46f56394fe9ec36215608  android/app/src/test/java/com/noop/notif/BatteryAlertPolicyTest.kt
8f23ec839d9ade72a199053c14bca636ec875c90  android/app/src/test/java/com/noop/notif/CallAlertPolicyTest.kt
241100b94f5dd50e980a43371f7b24855d9c3968  android/app/src/test/java/com/noop/notif/IllnessAlertPolicyTest.kt
2fa81b5425fc99b604d58f3be9cf29c0822eb353  android/app/src/test/java/com/noop/notif/ScheduledReportPolicyTest.kt
61c1bfec80f0c484e8bf02bab56fde60da6ab6dc  android/app/src/test/java/com/noop/notif/StaleBatteryAlertPolicyTest.kt
133875b21e0860757a49bf2b234444ead4b06aff  android/app/src/test/java/com/noop/notif/StrainTargetPolicyTest.kt
135a75e83f5b6f22f3162ec68cdccff43a148969  android/app/src/test/java/com/noop/notif/VoipCallClassifierTest.kt
14ed81aa7560b8023dd09a683f9cc18c0f8d14f4  android/app/src/test/java/com/noop/protocol/AlarmPayloadTest.kt
d7100727e535952425e671dae95c20ea567d7975  android/app/src/test/java/com/noop/protocol/BackfillCaptureJsonlTest.kt
06b1d8cf116b6ff19d21a7b95eda74ab8ccf18ae  android/app/src/test/java/com/noop/protocol/BackfillCaptureSummaryTest.kt
0463b1a1d57a0aad3ceeae80b5f836f747a58f7c  android/app/src/test/java/com/noop/protocol/BatteryPackInfoTest.kt
f857c40d7ce91897260c6c93ba81e5730cfba484  android/app/src/test/java/com/noop/protocol/BroadcastHrConfigTest.kt
79d9c569e8444bc587f87bb7f56ed57a89744b9c  android/app/src/test/java/com/noop/protocol/CommandCatalogueTest.kt
6ae2bec878ce4566fb17258d650eb1e0d88afa46  android/app/src/test/java/com/noop/protocol/CrcTest.kt
adca754862967e30c7ceaef556a79460564de814  android/app/src/test/java/com/noop/protocol/DecoderOracleTest.kt
cb87d4925096276e046bcf0db686ff05cd0cfb41  android/app/src/test/java/com/noop/protocol/DeepCaptureChannelsTest.kt
63808d61b6a0a5388070eed2876b6e2db5cf72d1  android/app/src/test/java/com/noop/protocol/DeviceConfigReadProbeTest.kt
0fd8bdc1403998060361c2129991e3a2e134b8f2  android/app/src/test/java/com/noop/protocol/DeviceConfigWriteGateTest.kt
6c7c2f3f8579ad675fd266bb364f34a5bd543cfc  android/app/src/test/java/com/noop/protocol/EcgBpmEstimatorTest.kt
9be5d007783ff6677dd7382f15dc92084bfedeeb  android/app/src/test/java/com/noop/protocol/EcgResearchAllowListTest.kt
bbdeafe81fddfe2def979c89be454f67b7d763a7  android/app/src/test/java/com/noop/protocol/EcgResearchLogTest.kt
c69fa1483fc217e7525f93c640b453a960181063  android/app/src/test/java/com/noop/protocol/EcgResearchStatsTest.kt
735a131ab25fec9cce77d6620a4dbb9f4b547fe2  android/app/src/test/java/com/noop/protocol/EventCatalogueTest.kt
901cc764e463aa803781cd85c6dc97d345c13b94  android/app/src/test/java/com/noop/protocol/FeatureFlagProbeTest.kt
204246ad7a2bad00ca9bc8e733480f8c1fe82314  android/app/src/test/java/com/noop/protocol/FirmwareGateDiagnosticTest.kt
b05b9b4d3aa8ffdc819a6a1a128a52c7f2f96601  android/app/src/test/java/com/noop/protocol/FrameIntegrityOracleTest.kt
238e162f8a658ce1374208ee71a37c6d97947c7a  android/app/src/test/java/com/noop/protocol/FrameIntegrityTest.kt
03da516320e5e4c5a2fb98c1236e4f1efbe741c7  android/app/src/test/java/com/noop/protocol/FramingTest.kt
cdaceff8f35b7e45e678b99ad807ad0e9a371b84  android/app/src/test/java/com/noop/protocol/GenericHrProfileGateTest.kt
183bfdbb3c943946c3e2f5ebc2369e110eddf429  android/app/src/test/java/com/noop/protocol/HapticClockTest.kt
1a293f1cbaf0f6591f96a141260fba55853e9876  android/app/src/test/java/com/noop/protocol/HelloIdentityProbeTest.kt
ad44e8218edb530316ea78a43e966924aa457e21  android/app/src/test/java/com/noop/protocol/HexTest.kt
e0116a963f0b63d15e8260d05339c736398f513b  android/app/src/test/java/com/noop/protocol/LiveSessionHapticsTest.kt
be095403a9b8a2de802b17daecdb520d2543f61c  android/app/src/test/java/com/noop/protocol/MaverickHapticBodyTest.kt
bbe9918872c63972ee60b1c364bfa9e986ba205e  android/app/src/test/java/com/noop/protocol/R22DisableTest.kt
99d2008c79b251a5720810127860f67d53dd56e5  android/app/src/test/java/com/noop/protocol/RegistryModelFamilyTest.kt
3e23bc4d8a238afd8b57471000cc8c46ac768a98  android/app/src/test/java/com/noop/protocol/SetClockPayloadTest.kt
116f8e7fe55ab241fe45953df9b3e28a4e3497d8  android/app/src/test/java/com/noop/protocol/SkinTempConversionTest.kt
8b78848343ec901696ebe4450afee5df85690ea1  android/app/src/test/java/com/noop/protocol/StrapSharingTest.kt
64c7c2221a6c608f433a897e13b23ea3c74d0e43  android/app/src/test/java/com/noop/protocol/Whoop4HelloSerialTest.kt
7b3970ff7dbb2de2288bf4dcccedda922b4b433b  android/app/src/test/java/com/noop/protocol/Whoop4ResponseResultTest.kt
4623bd0ec395325af1deb5a8f1bacbe1ea6b2ddc  android/app/src/test/java/com/noop/protocol/Whoop5ConfigTest.kt
599f7b6e7927d2e79f113178b90908a2817af63c  android/app/src/test/java/com/noop/protocol/Whoop5EcgProbeTest.kt
bf0cea7a8c7e97d694d7f05bbbf10b0c779b9f5f  android/app/src/test/java/com/noop/protocol/Whoop5EcgProbeWindowTest.kt
6d5b0d94a0186c02c453cebd32c85a7b2395d40a  android/app/src/test/java/com/noop/protocol/Whoop5EcgR16Test.kt
c6c5ddbb23ce37cce26a43d79aa1ab67d4aab553  android/app/src/test/java/com/noop/protocol/Whoop5EcgRawRecordTest.kt
b306a047ae81f01b741d01743986660b47308550  android/app/src/test/java/com/noop/protocol/Whoop5EcgTest.kt
7a255dd1243b62310b334e6e7b3601688d734582  android/app/src/test/java/com/noop/protocol/Whoop5RRTest.kt
fd59219b8afe093b619b9efd467fdf1e9d84af48  android/app/src/test/java/com/noop/protocol/Whoop5RawImuTest.kt
a3a7fa9ae3869618278e23fb3cd719c4e157a67c  android/app/src/test/java/com/noop/protocol/Whoop5VariantTest.kt
96fed25879d3d3d4ec30b982318798b732e52de2  android/app/src/test/java/com/noop/protocol/WhoopGattServiceFamilyTest.kt
d1f91fb96a24ab0f9a8d1f59ffda746e7651e5a2  android/app/src/test/java/com/noop/push/EndpointScopedProgressStoreTest.kt
c0f2f499fbeb1456daad14812f3c1beb89e7dfcc  android/app/src/test/java/com/noop/push/PushCoordinatorTest.kt
f30b7a1f227794c6424f3c6d84f653020523a2d2  android/app/src/test/java/com/noop/push/PushCursorTest.kt
adc7d3d1450a39478685ba9e6c7406847a0fd39e  android/app/src/test/java/com/noop/push/PushDaoPreflightTest.kt
388e0258925b2530f4447af44b01dcf36082d0e6  android/app/src/test/java/com/noop/push/PushEndpointPolicyTest.kt
4dff0fa5f137bfc9289763840c2bf69934f62ac1  android/app/src/test/java/com/noop/push/PushHttpTransportPolicyTest.kt
f882f1a71575be7606258f956579559d695e61b5  android/app/src/test/java/com/noop/push/PushProtocolTest.kt
45967c23c9ab18034074acb0ae064dc64f1f8f72  android/app/src/test/java/com/noop/push/PushRunSignalTest.kt
98dc9248a6b5b6e99e4240befe8b09fe6e5134aa  android/app/src/test/java/com/noop/push/PushTransportFailureTest.kt
9cc86f81b08346de4eed34a29b3b038d9e65f4ca  android/app/src/test/java/com/noop/push/PushWorkerGateTest.kt
1c0fcaeb99459a86c65c88c0258ed9a4fa028f2e  android/app/src/test/java/com/noop/push/SelfHostedPushSchedulerTest.kt
f3ee5b9f78c7698d3188263f37b9bcdbbdb3c3b8  android/app/src/test/java/com/noop/push/SelfHostedPushSettingsTest.kt
a9915afc1194f77d33e12a0e7d871158beb9a0ff  android/app/src/test/java/com/noop/push/SelfHostedPushWorkerPolicyTest.kt
0f1943fc4f4577ceb5548158e4ac109a0c166040  android/app/src/test/java/com/noop/testcentre/AndroidDiagnosticsTest.kt
6d4b50171344fcd5c93ff6a418c36a1c65b962b8  android/app/src/test/java/com/noop/testcentre/AutoDetectStateLineTest.kt
37acb10e20c9da4ffdbd4832500b4f419d18e4ca  android/app/src/test/java/com/noop/testcentre/BundleRobustnessTest.kt
40610fe5006bd19f487f9ebf551a72f5df4182f6  android/app/src/test/java/com/noop/testcentre/CaptureAccumulatorTest.kt
85f03e0afdf406a77498626a44fef5674c256458  android/app/src/test/java/com/noop/testcentre/CircadianVerdictTest.kt
f58afedab09f79567c5647a48584fae55d6d2e0f  android/app/src/test/java/com/noop/testcentre/DeviceInventoryTest.kt
39df9f93a5541170a752a39a912ce0b04405a21d  android/app/src/test/java/com/noop/testcentre/DisplayPerformanceMonitorTest.kt
bbdcb0140f54190bc35586a0caf43b499f6d5b15  android/app/src/test/java/com/noop/testcentre/HeaderRedactionTest.kt
0122ac0341db3246d30520196e8c9e4aab5ee633  android/app/src/test/java/com/noop/testcentre/OrphanedSamplesLineTest.kt
ec1a2b8700fdb51091b6b37ab98b207c64183344  android/app/src/test/java/com/noop/testcentre/PipelineFreshnessLinesTest.kt
bae1c44944e22dc3ad38bcd2bb4c0f0e5092e33c  android/app/src/test/java/com/noop/testcentre/RawCaptureExportContractTest.kt
347f3692559de3bb8afaac0b945a1b2030f0dcf2  android/app/src/test/java/com/noop/testcentre/ReportCompletenessContractTest.kt
b29d520bd8152b854a61a110a53a9b86691e7c42  android/app/src/test/java/com/noop/testcentre/ReportReviewGateTest.kt
7d953a38dd9980b7635c58ed28a174e3c6c39eb9  android/app/src/test/java/com/noop/testcentre/StrapProvidesLineTest.kt
9ce82f286f7255baed632cd812a78a45106677ec  android/app/src/test/java/com/noop/testcentre/TestBundleAssemblerTest.kt
7eaf36f05f3524c9dd6ce66d23367b5150bef72b  android/app/src/test/java/com/noop/testcentre/TestBundleMetaTest.kt
4fd3190332abaa2e43159d575b56a324c4576ab6  android/app/src/test/java/com/noop/testcentre/TestCentreLayoutTest.kt
8017b5f9e779ba287a98d44dcbae36d4df3ec320  android/app/src/test/java/com/noop/testcentre/TestCentreTest.kt
2128f8535791703dd18ba1358e265b0020747dca  android/app/src/test/java/com/noop/testcentre/TestDomainTest.kt
294ecf6c2f5ef660a71cc87e3cfc0c981571d045  android/app/src/test/java/com/noop/testcentre/TestModeRegistryParityTest.kt
bc042ed099068de4d0f7500ec9fb3e30fd752427  android/app/src/test/java/com/noop/testcentre/TestReportFlowGatedTest.kt
7f29937ea6618f511cfdac8dec3148d0b0ce642b  android/app/src/test/java/com/noop/testcentre/TestReportFlowTest.kt
423cff8e7ad89a1138826baffdbbbdd4f96eda42  android/app/src/test/java/com/noop/ui/ActiveWorkoutClockTest.kt
3aa38e7f44c9018f75d34691a54f3774155c66da  android/app/src/test/java/com/noop/ui/ActiveWorkoutIndicatorTest.kt
9163a2211f34dcc025a27d199e23bf48189e19e0  android/app/src/test/java/com/noop/ui/AppLanguageTest.kt
4f046ccc2eb85905c84fef2361e783269c1d7c00  android/app/src/test/java/com/noop/ui/BackgroundImagePrefsParityTest.kt
82cac1a531e41bef97bcbec7876527d133fb9a1c  android/app/src/test/java/com/noop/ui/BackupSyncTest.kt
ad3412fcf991b4c035e3a1fa3e286e7122a55f66  android/app/src/test/java/com/noop/ui/CheckInLockedPaceTest.kt
b514878f3e9078a4b9491aa37b526e3cc60afcb1  android/app/src/test/java/com/noop/ui/CircadianBinsTest.kt
ad615d6bb9821d7244d80384f8a4c423f8e8ee5a  android/app/src/test/java/com/noop/ui/ContinuousHrvOvernightDefaultTest.kt
128f95855bf748d4f57695a3b95b87a9c75336b7  android/app/src/test/java/com/noop/ui/DebugExportSchedulerTest.kt
56aa515cc9a89b1e53e88991d8b8ee51eb4bc2c4  android/app/src/test/java/com/noop/ui/DuplicateAsManualTest.kt
75847c24f3ad945bee606ac9a1a2d37439107724  android/app/src/test/java/com/noop/ui/EmptyRawCaptureTest.kt
393b5a265c919f982048e2d65b94ee91828b0381  android/app/src/test/java/com/noop/ui/GermanLocalizationTest.kt
bf35882aaf95bd487e42c6c11b45073447accf9d  android/app/src/test/java/com/noop/ui/HealthConnectWeightSyncTest.kt
0bae15cd3fb2e0772c8d01f0a462150a68afd444  android/app/src/test/java/com/noop/ui/HrvBlankOverCountTest.kt
ee141a0693f0a312e6632470a67d2faa47f6dc01  android/app/src/test/java/com/noop/ui/IdleThrottlePrefTest.kt
e14c2f39ed71d12d4552f3994bec5e14b50a3b8a  android/app/src/test/java/com/noop/ui/JournalCatalogTest.kt
9e1f9fb1ea18dc65531f68ccaa6c8d2f4984e204  android/app/src/test/java/com/noop/ui/JournalLogTest.kt
a2129b3c037bded6249f098762a48b076f4affb1  android/app/src/test/java/com/noop/ui/LastHrvRowTest.kt
27c4f8c3449460795acfcfaeed097410f9e4271a  android/app/src/test/java/com/noop/ui/LastSkinTempReadingRowTest.kt
1e8d0454c27227807d5ddaa757254d510fdb7d34  android/app/src/test/java/com/noop/ui/LastWorkoutsFeedTest.kt
9de5503eff0a31958633f53c5504a2ecaaa8aabf  android/app/src/test/java/com/noop/ui/LiveConsoleReadoutTest.kt
fe6b3a2faef42cb5434441c90903268ce8206a6e  android/app/src/test/java/com/noop/ui/LogExportCrashSectionTest.kt
eea070ade0a75b83412074cba98ba2ff3b97bfac  android/app/src/test/java/com/noop/ui/LogExportNameTest.kt
5923e43ce43681f20d3326196626dceddf7d69fd  android/app/src/test/java/com/noop/ui/LogExportRetentionTest.kt
54b1183015983c319ae143b877fdf2b91d9fb5c3  android/app/src/test/java/com/noop/ui/LogExportZipTest.kt
81772abb689e6bb8ac95e261758d22104f83af9d  android/app/src/test/java/com/noop/ui/LogicalDayTest.kt
2bf46256833df67266ad54f3cc762b92227bd4b3  android/app/src/test/java/com/noop/ui/NoCaptureMsgTest.kt
a6d29c46a2c52548740c989b4590a8df43b30347  android/app/src/test/java/com/noop/ui/OnboardingUnitsPickerTest.kt
1b6e306e3f28cd77a540ab0546e253c7e3ac3779  android/app/src/test/java/com/noop/ui/ProfileAvatarExifTest.kt
57ad96b9e60d8c963848a78f2a995ed55f1f0124  android/app/src/test/java/com/noop/ui/ProfileStoreAgeMigrationTest.kt
d04605d4e18e8130f2fce240e53d7672a76588e6  android/app/src/test/java/com/noop/ui/RawSensorDeviceScopeAuditTest.kt
8e7e69aadef12a295b1db3631bb14c1f46605c79  android/app/src/test/java/com/noop/ui/ResolvedSeriesCallSiteAuditTest.kt
322e8a66e99345989680cf776e5ec08206d41062  android/app/src/test/java/com/noop/ui/SelectedModelSeedTest.kt
582a36674570eebe3fbb46f504a3e6410b8ad427  android/app/src/test/java/com/noop/ui/SkinTempAbsoluteDisplayTest.kt
f39fccdf455c76e51ec993f4d45f9253b1667df2  android/app/src/test/java/com/noop/ui/SkinTempFallbackNoteTest.kt
ca1b4f98a30f520c47051139c3bb168c7a74f9f2  android/app/src/test/java/com/noop/ui/Spo2MissingCaptionTest.kt
a9f390926abb4643a4e47b70fdb7a8f262256624  android/app/src/test/java/com/noop/ui/StepCalibrationTest.kt
0a8f56f17c0d08057c88e3789ad33e32f8757fb4  android/app/src/test/java/com/noop/ui/StrapLogArchiveTest.kt
f63cbcb263e0a114f2d2ce88da52ab8654d7c254  android/app/src/test/java/com/noop/ui/StrapLogBufferTest.kt
f1ee0ed358fccd6a4a2f503854804094903d4f09  android/app/src/test/java/com/noop/ui/StressLocalDayWindowTest.kt
bf50cc0adb7562e4e2da4cb77c3e913e901b4c11  android/app/src/test/java/com/noop/ui/TodayGaugeStylePrefTest.kt
e546768d2f80d3c2025ae36da8c53f03bf136193  android/app/src/test/java/com/noop/ui/TodayResolverEffortScaleTest.kt
af8e36602c15391c8a8b2f08ab8f82e347e1d57b  android/app/src/test/java/com/noop/ui/UnitFormatterTest.kt
9c06647d1ea3a45f3ada2e588f5341c61c458f70  android/app/src/test/java/com/noop/ui/UpdateDeepLinkTest.kt
ef44f1dedf785e374a8de24cc4892bcdeb255d3a  android/app/src/test/java/com/noop/ui/WhoopMergeRunnerTest.kt
5647cb80327d8f4e248eae91745288901e11e252  android/app/src/test/java/com/noop/ui/WidgetAnchorTest.kt
61bb8ab0636d5053edfdcf7c875973908f0740fc  android/app/src/test/java/com/noop/ui/WorkoutEditingTest.kt
2cf1b7a522c7467b1381969cf18fc5f77d104e46  android/app/src/test/java/com/noop/ui/ZoneCoachTest.kt
8160a1e4523ed4f5dc388a241bc2c37b83cf8fcd  android/app/src/test/java/com/noop/update/ForkUpdateCheckTest.kt
a1e7e70f86bc98a354f17e4dba340cc7771b82a8  android/app/src/test/java/com/noop/update/UpdateAvailabilityTest.kt
e269872f81852bb3d5ac68db73931b65e2215e20  android/app/src/test/java/com/noop/update/UpdateCheckTest.kt
931a89ccad22233b8d86b8299d4d3ffa02717611  android/app/src/test/java/com/noop/widget/HrTraceTest.kt
ced34a4ecada227b42de33764e01c27bddb79dbe  android/app/src/test/java/com/noop/widget/PushGateTests.kt
b0be15ef4e6e211f67f0fd37ca2e527569b362a4  android/app/src/test/java/com/noop/widget/RenderedGateTest.kt
4ebb495b9851d9466748431b886c7e774a7a2e3e  android/app/src/test/java/com/noop/widget/StressTraceTest.kt
67941c5cd43a38aebf4940e40277da3b4e8c5814  android/app/src/test/java/com/noop/widget/StressWidgetBackgroundScoringTest.kt
dc668486f4e8c9656987c88b2cdffb0312b035d3  android/app/src/test/java/com/noop/widget/StressWidgetRefreshTest.kt
a39a76d0fb3fd4ba3b37cbcecb9cca6d30a28c41  android/app/src/test/java/com/noop/widget/StressWidgetStoredGateTest.kt
fdc46972de0f96e1c14d1f1df1d572d03a06dab2  android/app/src/test/java/com/noop/widget/StressWidgetUnionCacheTest.kt
4cb666346b033f33430229f60d8a4c51a6aa2a32  android/app/src/test/java/com/noop/widget/WidgetHrDisplayTest.kt
72cefc74a444527a6b99cf7260020331faaa024e  android/app/src/test/java/com/noop/widget/WidgetTelemetryTest.kt
7f838c69bbac7c9949485c27bd3781dd12731828  android/app/src/test/resources/decoder_oracle.json
1f49223893a0804ba98655227108841ad7f1efb7  android/app/src/test/resources/frame_integrity_oracle.json
0785beda9f17285cf997fb91c3e1ef757bb43841  android/app/src/test/resources/local_day_windows_oracle.json
51b24f1bacd105a4beafe944c37d4bcffd5c3501  android/app/src/test/resources/raw_data_collector_parity.json
c8f45afde07d5fe0762a03e43bcea9d7d2f00eb6  android/app/src/test/resources/roomSchemas/com.noop.data.WhoopDatabase/39.json
ac2f2a66499af81dfec89854f205ae92151680be  android/app/src/test/resources/roomSchemas/com.noop.data.WhoopDatabase/40.json
c5ac724ab1b0f1ffa69eb702d39a1d034aceab5a  android/app/src/test/resources/roomSchemas/com.noop.data.WhoopDatabase/41.json
4392294ce2c171b3949c3b402e2e3c809f379da8  android/app/src/test/resources/roomSchemas/com.noop.data.WhoopDatabase/42.json
97647f55bf0669baf209b80918279f2d092e23e6  android/app/src/test/resources/schema_oracle.json
f654714729812b89cfb11d2c63c4e37fff870690  android/app/src/test/resources/steps_detail_density_oracle.json
25fbd5e91c7ed30b41e3c9dc7342f7101e1f07b1  android/app/src/test/resources/stress/day.json
f0e90fed02c7cf1446415516dcbb1508b43d2a0a  android/app/src/test/resources/training/lifting-import.json
d468c96f9f6a577516ad08f3cac31c1549224fb5  android/app/src/test/resources/whoop5_rr_oracle.json
ce3de748dd69720c0ee361eacfefd07ffda52ea6  android/build.gradle.kts
5d424ce43c30a76906f5325c4a735c27c16799ba  android/gradle.properties
1fb11a8b91a76835bb22d18a4af607ef575d8e80  android/gradle/verification-metadata.xml
e6441136f3d4ba8a0da8d277868979cfbc8ad796  android/gradle/wrapper/gradle-wrapper.jar
381baa9cef1ec07446a51ca31613dc686fd1e214  android/gradle/wrapper/gradle-wrapper.properties
1aa94a4269074199e6ed2c37e8db3e0826030965  android/gradlew
7101f8e4676fcad8adc961e929ea3bcb37b5262f  android/gradlew.bat
df180f0ef7c75d21196dd1e5b60c0186537e4b21  android/settings.gradle.kts
b3bbde2cef16ca136fe288046cf7ef7e6df31f7e  android/swift-core/build-swift-core.sh
e425dd3b6d4e8b4dbbf5e058f8686f3e4b78ce0c  android/swift-core/check-apk-resources.py
440a8ce3d12188332c3487dd3442a13c3c220803  android/swift-core/patch_dependencies.py
```
