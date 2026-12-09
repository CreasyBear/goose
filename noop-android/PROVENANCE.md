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
- Divergence, link wire (wo-link-wire): `WhoopBleClient` (`ble/WhoopBleClient.kt`) feeds `LinkStateMachine` (`ble/LinkStateMachine.kt`) on scan start, connect request, GATT connect, OS bond-state broadcast (`onBondStateChanged`), the hello / confirmed-write result (encrypted success or failure), data flow and disconnect, keeps the newest 256 ledger entries (`linkLedger`) and publishes the state label as `LiveState.linkState`. The 5/MG live-HR path (`parseStandardHr`) no longer sets `bonded` when 0x2A37 heart rate flows, and `bonded` stays false on a refused-hello link. A new `LiveState.hrLinked` (set there, cleared at every teardown) with `LiveState.linkEstablished` (bonded or hrLinked) is what sync eligibility (`requestSync`), the keep-alive (started on that HR transition as before), the strap-alarm reconcile and last-device save (`AppViewModel`), zone coaching and the connected displays (Breathe, Automations, Today, Data sources) read, so a 5/MG link whose hello is refused but whose HR flows behaves as before; history follow-ups (`maybeAutoContinueBackfill`, the 5/MG zero-frame retry, via `WhoopBleClient.historyLinkUp`), the (re)link edge (`strapLinkRisingEdge`, whose actions run through `onStrapLinkState`, called by the `AppViewModel` state collector), and the Live (including the manual Sync button and connection help), Onboarding, Data sources, Health and Today (pull-to-sync, `todayPullToSyncEnabled(linkEstablished, ...)`) connected/sync displays read the same fact. Every send gate still reads `bonded`; accepted residue that therefore sends less on a refused-hello link: `reconcileRealtime` re-arm, `renameStrap`, strap-sharing read/write, `setStandardHrService`, `setEcgRawDataGate`, the Live `getBattery`, and the UI controls that read `bonded` (Intervals, HRV snapshot, notification buzz, Smart Alarm, Settings strap rename and ECG, Test Centre ECG, workout start, ground-truth collector status). Unbonded-probe success (`concludeUnbondedProbe`) now sets `hrLinked` instead of `bonded`: behaviour change, bonded-only writes stay locked after an unencrypted probe offload while sync, the offload and displays still run. `disconnect()` and the scan timeout record `Disconnected`. `DataStalled` is not wired (left for #88). A direct reconnect is not recorded as a distinct event: `linkConnecting` records an injected `scan-started` then `connect-requested`, because the machine accepts connect-requested only from scanning (changing that is a `LinkStateMachine` change, not done here); the hello-ack and WHOOP4 confirmed-write sites that set `bonded` follow as stated below. Send gates and the handshake are untouched. Owner decision (Joel, 21 Nov 2026, "pairing"): on the 5/MG hello-ack branch `bonded` and `encryptedBond` now follow the encrypted result (OS bond attests it); a hello acknowledged with no Android bond leaves both false, sets `hrLinked` so arriving HR displays, and sends no TOGGLE_REALTIME_HR on that ack, while `keepAliveFire`'s #1865 lapsed-stream re-arm also requires `bonded` (`reconcileRealtime` and every settings write were already `bonded`-gated). The paired path is unchanged. Proved in `LinkWireTest` by asserting state and the writes the synthetic strap received. Direct reconnect is recorded without a scan-started event and `DataStalled` is not wired here (left for #88); neither is claimed fixed. Pairing follow-up (Joel, 21 Nov 2026, item 43 disposition): every strap-alarm write of a reconcile (`SET_ALARM_TIME` / `DISABLE_ALARM`, a stored strap setting) goes through `applyStrapAlarm` (`AppViewModel.kt`), which returns unless `LiveState.bonded` is true; the daily re-arm tick, the smart-alarm and phone-alarm setters and the pairing edge all reach it via `reconcileStrapAlarm`, so an unpaired link is never written and a deferred change is applied on the pairing edge (`strapPairingRisingEdge`: `bonded` became true, including pairing achieved after HR was already flowing; state in `StrapLinkSeen`). Last-device save stays on the link-established edge. A strap BLE_BONDED notification (`onStrapEventBond`) promotes a link only when it is live (not `replayedOffload`) and the OS reports this link's device `BOND_BONDED`; the refused-hello link, the unbonded-probe link and a hello acked with no Android bond are therefore never promoted by the event. No frame is added: an unpaired link sends fewer (no alarm write, no stream re-arm, no lapsed re-arm), the paired path is unchanged. `LinkWireTest` asserts the actual outbound writes with paired positive controls and delivers BLE_BONDED through `handleFrame` on the hello-no-OS-bond, refused-hello and probe-success links and as a replayed record. Direct reconnect and `DataStalled` limitations above stand; neither is claimed fixed.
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
- Also imported: `Packages/` and `Strand/Resources/Localizable.xcstrings`, same paths. The 194 symlinks under `Packages/NoopCoreJNI/{Sources/NoopCore/Shared,Tests/NoopCoreTests}` are kept as symlinks (manifest hash is the git blob of the link target), except `WhoopImporter.swift` (Wave 1A) and `DaytimeStressMode.swift` + `LiveEffortScore.swift` (Wave 1 audit fix) under `Packages/NoopCoreJNI/Sources/NoopCore/Shared/` which were materialized as regular files. 193 originally pointed into `Strand/` (182) and `StrandTests/` (11); those 193 files are imported byte-identical at their donor paths (wo-import-strand), nothing else from either directory. The remaining link points at `Packages/StrandDesign`.

`scripts/check provenance` verifies every file under `noop-android/` other than this one against the manifest below (git blob hash, no extra, no missing), and that every symbolic link resolves to a file inside `noop-android/` that the manifest lists. `scripts/check licence` compares the notice files against the Required Notice lines below.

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
android/app/src/main/java/com/noop/ui/goose/GooseTheme.kt
android/app/src/main/java/com/noop/ui/goose/GooseComponents.kt
android/app/src/test/java/com/noop/ui/goose/GooseUiLogicTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseWhoopBridgeTest.kt
android/app/src/test/java/com/noop/ble/BluetoothRadioOffTest.kt
Packages/NoopCoreJNI/Sources/NoopCore/OffloadQuiet.swift
Packages/NoopCoreJNI/Tests/NoopCoreTests/OffloadQuietTests.swift
android/app/src/main/java/com/noop/data/ActiveDeviceResolution.kt
android/app/src/test/java/com/noop/data/ActiveDeviceResolutionTest.kt
android/app/src/main/java/com/noop/data/raw/RawOutboxCodec.kt
android/app/src/main/java/com/noop/data/raw/RawOutbox.kt
android/app/src/main/java/com/noop/data/raw/RawBundleExport.kt
android/app/src/test/java/com/noop/data/raw/RawOutboxCodecTest.kt
android/app/src/test/java/com/noop/data/raw/RawOutboxStoreTest.kt
android/app/src/test/java/com/noop/data/raw/RawOutboxDurabilityAckTest.kt
android/app/src/test/java/com/noop/data/raw/RawBundleExportRoundTripTest.kt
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
android/app/src/test/java/com/noop/ble/OffloadStateMachineTest.kt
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
android/app/src/test/java/com/noop/ui/goose/GooseForgeSurfaceInventoryTest.kt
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
android/app/src/main/java/com/noop/ble/offload/CommittedChunk.kt
android/app/src/main/java/com/noop/ble/offload/EndToken.kt
android/app/src/main/java/com/noop/ble/offload/ExternalTrimDetector.kt
android/app/src/main/java/com/noop/ble/offload/HistoryAck23.kt
android/app/src/main/java/com/noop/ble/offload/HistoryOffloadLedger.kt
android/app/src/main/java/com/noop/ble/offload/HistoryServedLatch.kt
android/app/src/main/java/com/noop/ble/offload/ImplausibleTsCause.kt
android/app/src/main/java/com/noop/ble/offload/OffloadEndClassifier.kt
android/app/src/main/java/com/noop/ble/offload/OffloadSummary.kt
android/app/src/main/java/com/noop/ble/offload/RawChunkArchiveSink.kt
android/app/src/main/java/com/noop/ble/offload/SqliteHistoryOffloadLedger.kt
android/app/src/test/java/com/noop/ble/SyntheticStrapHistory.kt
android/app/src/test/java/com/noop/ble/SyntheticStrapHistoryTest.kt
android/app/src/test/java/com/noop/ble/offload/BackfillerCursorSplitTest.kt
android/app/src/test/java/com/noop/ble/offload/BackfillerFaultInjectionTest.kt
android/app/src/test/java/com/noop/ble/offload/CommittedChunkTest.kt
android/app/src/test/java/com/noop/ble/offload/EndTokenTest.kt
android/app/src/test/java/com/noop/ble/offload/ExpectedCountCheckTest.kt
android/app/src/test/java/com/noop/ble/offload/ExternalTrimDetectorTest.kt
android/app/src/test/java/com/noop/ble/offload/HistoryAck23SourceGuardTest.kt
android/app/src/test/java/com/noop/ble/offload/HistoryOffloadLedgerTest.kt
android/app/src/test/java/com/noop/ble/offload/HistoryOffloadScenarioFixturesTest.kt
android/app/src/test/java/com/noop/ble/offload/HistoryServedLatchTest.kt
android/app/src/test/java/com/noop/ble/offload/ImplausibleTsCauseTest.kt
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
android/app/src/main/java/com/noop/analytics/DailyGapCensus.kt
android/app/src/test/java/com/noop/analytics/DailyGapCensusTest.kt
android/app/src/main/java/com/noop/data/export/AcquisitionExport.kt
android/app/src/test/java/com/noop/data/export/AcquisitionExportTest.kt
android/app/src/test/resources/acquisition_export/schema.json
Packages/StrandAnalytics/Sources/StrandAnalytics/HRVArtefacts.swift
Packages/StrandAnalytics/Sources/StrandAnalytics/NightlyVitals.swift
Packages/StrandAnalytics/Tests/StrandAnalyticsTests/HRVArtefactsTests.swift
Packages/StrandAnalytics/Tests/StrandAnalyticsTests/NightlyVitalsTests.swift
android/app/src/main/java/com/noop/analytics/HrvArtefacts.kt
android/app/src/main/java/com/noop/analytics/NightlyVitals.kt
android/app/src/test/java/com/noop/analytics/HrvArtefactsTest.kt
android/app/src/test/java/com/noop/analytics/NightlyVitalsTest.kt
android/app/src/test/resources/core_parity/HRVAnalyzer.hrv_rhr.json
android/app/src/test/java/com/noop/ui/goose/GooseShellReturnTest.kt
Packages/StrandAnalytics/Sources/StrandAnalytics/StrainScorer+Provenance.swift
Packages/StrandAnalytics/Sources/StrandAnalytics/WorkoutTrim.swift
android/app/src/main/java/com/noop/analytics/EffortScore.kt
android/app/src/main/java/com/noop/analytics/WorkoutTrim.kt
android/app/src/main/java/com/noop/core/CoreWorkoutEffort.kt
android/app/src/test/resources/core_parity/HeartRateRecovery.strict60.json
android/app/src/test/resources/core_parity/StrainScorer.strain.json
android/app/src/test/resources/core_parity/StrainScorer.sustainedPeak.json
android/app/src/test/resources/core_parity/WorkoutTrim.trim.json
Packages/StrandAnalytics/Sources/StrandAnalytics/ChargeModel.swift
Packages/StrandAnalytics/Sources/StrandAnalytics/ChargeProvenance.swift
Packages/StrandAnalytics/Sources/StrandAnalytics/ChargeChallengers.swift
android/app/src/main/java/com/noop/analytics/ChargeModel.kt
android/app/src/main/java/com/noop/analytics/ChargeProvenance.kt
android/app/src/main/java/com/noop/analytics/ChargeChallengers.kt
android/app/src/main/java/com/noop/analytics/ChargeProvenanceCsv.kt
android/app/src/main/java/com/noop/core/CoreChargeProvenance.kt
android/app/src/test/java/com/noop/analytics/ChargeProvenanceCsvTest.kt
android/app/src/test/resources/charge_provenance/schema.json
android/app/src/test/resources/core_parity/ChargeModel.recoveryV1.json
android/app/src/test/resources/core_parity/ChargeProvenance.build.json
android/app/src/test/resources/core_parity/ChargeChallengers.lnRmssd7v60.json
android/app/src/test/resources/core_parity/ChargeChallengers.madDeadzone.json
Packages/NoopCoreJNI/Sources/NoopCore/CoreRead+SleepProvenance.swift
Packages/StrandAnalytics/Sources/StrandAnalytics/SleepChallengers.swift
Packages/StrandAnalytics/Sources/StrandAnalytics/SleepProvenance.swift
android/app/src/main/java/com/noop/analytics/SleepAccuracyStatement.kt
android/app/src/main/java/com/noop/analytics/SleepProvenance.kt
android/app/src/main/java/com/noop/analytics/SleepStagedCsv.kt
android/app/src/main/java/com/noop/core/CoreSleepProvenance.kt
android/app/src/test/java/com/noop/analytics/SleepAccuracyStatementTest.kt
android/app/src/test/java/com/noop/analytics/SleepStagedCsvTest.kt
android/app/src/test/resources/core_parity/SleepAbComparison.diff.json
android/app/src/test/resources/core_parity/SleepClock.assign.json
android/app/src/test/resources/core_parity/SleepEpochConfidence.classify.json
android/app/src/test/resources/core_parity/SleepEpochConfidence.posterior.json
android/app/src/test/resources/core_parity/SleepEpochSidecar.codec.json
android/app/src/test/resources/core_parity/SleepNapStaging.twoClass.json
android/app/src/test/resources/core_parity/SleepProvenance.build.json
android/app/src/test/resources/core_parity/SleepRegularity.midsleep.json
android/app/src/test/resources/core_parity/SleepRegularity.sri.json
android/app/src/test/resources/core_parity/SleepStreamCoverage.compute.json
android/app/src/test/resources/sleep_provenance/schema.json
android/app/src/main/java/com/noop/ui/goose/GooseChartHud.kt
android/app/src/main/java/com/noop/ui/goose/GooseChartModels.kt
android/app/src/main/java/com/noop/ui/goose/GooseChartPrimitives.kt
android/app/src/main/java/com/noop/ui/goose/GooseChartScrubMath.kt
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
android/protocol-oura/build.gradle.kts
android/protocol-oura/src/main/kotlin/com/noop/oura/Auth.kt
android/protocol-oura/src/main/kotlin/com/noop/oura/Commands.kt
android/protocol-oura/src/main/kotlin/com/noop/oura/Decoders.kt
android/protocol-oura/src/main/kotlin/com/noop/oura/EventTags.kt
android/protocol-oura/src/main/kotlin/com/noop/oura/Framing.kt
android/protocol-oura/src/main/kotlin/com/noop/oura/HypnogramAssembler.kt
android/protocol-oura/src/main/kotlin/com/noop/oura/OuraActivityDumpLine.kt
android/protocol-oura/src/main/kotlin/com/noop/oura/OuraAuthWatchdog.kt
android/protocol-oura/src/main/kotlin/com/noop/oura/OuraDriver.kt
android/protocol-oura/src/main/kotlin/com/noop/oura/OuraEvents.kt
android/protocol-oura/src/main/kotlin/com/noop/oura/OuraGatt.kt
android/protocol-oura/src/main/kotlin/com/noop/oura/OuraHistoryDrain.kt
android/protocol-oura/src/main/kotlin/com/noop/oura/OuraIbiHr.kt
android/protocol-oura/src/main/kotlin/com/noop/oura/OuraMotionDumpLine.kt
android/protocol-oura/src/main/kotlin/com/noop/oura/OuraRealStepsDumpLine.kt
android/protocol-oura/src/main/kotlin/com/noop/oura/OuraRingEpochScan.kt
android/protocol-oura/src/main/kotlin/com/noop/oura/OuraSleepSessionMapping.kt
android/protocol-oura/src/main/kotlin/com/noop/oura/OuraWear.kt
android/protocol-oura/src/main/kotlin/com/noop/oura/RingGen.kt
android/protocol-oura/src/test/kotlin/com/noop/oura/AuthTest.kt
android/protocol-oura/src/test/kotlin/com/noop/oura/DecoderGoldenTest.kt
android/protocol-oura/src/test/kotlin/com/noop/oura/FramingTest.kt
android/protocol-oura/src/test/kotlin/com/noop/oura/HypnogramAssemblerTest.kt
android/protocol-oura/src/test/kotlin/com/noop/oura/OuraActivityDumpLineTest.kt
android/protocol-oura/src/test/kotlin/com/noop/oura/OuraAuthWatchdogTest.kt
android/protocol-oura/src/test/kotlin/com/noop/oura/OuraDriverTest.kt
android/protocol-oura/src/test/kotlin/com/noop/oura/OuraFeatureStatusTest.kt
android/protocol-oura/src/test/kotlin/com/noop/oura/OuraHistoryDrainTest.kt
android/protocol-oura/src/test/kotlin/com/noop/oura/OuraIbiHrTest.kt
android/protocol-oura/src/test/kotlin/com/noop/oura/OuraRealStepsDumpLineTest.kt
android/protocol-oura/src/test/kotlin/com/noop/oura/OuraRingEpochScanTest.kt
android/protocol-oura/src/test/kotlin/com/noop/oura/OuraSleepSessionMappingTest.kt
android/protocol-oura/src/test/kotlin/com/noop/oura/OuraSpO2ChannelOracleTest.kt
android/protocol-oura/src/test/kotlin/com/noop/oura/OuraTestHex.kt
android/protocol-oura/src/test/kotlin/com/noop/oura/OuraWearTest.kt
android/protocol-oura/src/test/kotlin/com/noop/oura/RingGenProductInfoTest.kt
android/protocol-oura/src/test/kotlin/com/noop/oura/SleepPeriodInfoTest.kt
Packages/NoopCoreJNI/Sources/NoopCore/CoreClaspCapture.swift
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
Packages/NoopCoreJNI/Sources/NoopCore/CoreSleepActions.swift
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
android/app/src/main/java/com/noop/ui/JournalRecurringDefaults.kt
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
android/app/src/main/java/com/noop/analytics/SleepEvidence.kt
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
android/app/src/main/java/com/noop/core/CoreDiagnostics.kt
android/app/src/main/java/com/noop/core/CoreProjectFeedback.kt
android/app/src/main/java/com/noop/core/CoreRawDonation.kt
android/app/src/main/java/com/noop/core/CoreReaderState.kt
android/app/src/main/java/com/noop/core/CoreRestMode.kt
android/app/src/main/java/com/noop/core/CoreRouteExport.kt
android/app/src/main/java/com/noop/core/CoreShadowHost.kt
android/app/src/main/java/com/noop/core/CoreTimelineHints.kt
android/app/src/main/java/com/noop/core/CoreWorkoutVoice.kt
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
android/ble-offload/src/main/java/com/noop/ble/OffloadStateMachine.kt
android/ble-offload/src/main/java/com/noop/ble/Whoop5EmptyOffloadTracker.kt
android/ble-offload/src/main/java/com/noop/ble/offload/HistoryController.kt
android/ble-offload/src/main/java/com/noop/ble/offload/HistoryCoreEndProof.kt
android/ble-offload/src/test/java/com/noop/ble/BackfillPolicyTest.kt
android/ble-offload/src/test/java/com/noop/ble/EmptySyncTrackerTest.kt
android/ble-offload/src/test/java/com/noop/ble/OffloadReducerInternalTest.kt
android/ble-offload/src/test/java/com/noop/ble/Whoop5EmptyOffloadTrackerTest.kt
android/ble-offload/src/test/java/com/noop/core/HistoryReceiptBridgeTest.kt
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
android/app/src/main/java/com/noop/analytics/StatsMath.kt
android/app/src/main/java/com/noop/core/Coroutines.kt
android/app/src/main/java/com/noop/core/CsvFormat.kt
android/app/src/main/java/com/noop/core/DayKey.kt
android/app/src/test/java/com/noop/analytics/StatsMathTest.kt
android/app/src/test/java/com/noop/core/CoroutinesTest.kt
android/app/src/test/java/com/noop/core/CsvFormatTest.kt
android/app/src/test/java/com/noop/core/DayKeyTest.kt
android/app/src/main/java/com/noop/ble/StrapLogArchive.kt
android/app/src/main/java/com/noop/prefs/ProfileStore.kt
android/app/src/main/java/com/noop/prefs/TrainingDismissalPrefs.kt
android/app/src/main/java/com/noop/prefs/UnitPrefs.kt
Packages/StrandCore/Sources/StrandCore/RescoreBackgroundPolicy.swift
Packages/NoopCoreJNI/Sources/NoopCore/CoreAnalysisBackground.swift
Packages/NoopCoreJNI/Tests/NoopCoreTests/CorePostOffloadPassTests.swift
android/app/src/main/java/com/noop/core/CoreForeground.kt
android/app/src/test/java/com/noop/core/CoreForegroundTest.kt
android/ble-native/src/test/java/com/noop/core/CoreShadowPassLogTest.kt
android/app/src/main/java/com/noop/food/FoodCaptureSupport.kt
android/app/src/test/java/com/noop/core/CoreFoodNameLocalizationTest.kt
android/app/src/test/java/com/noop/food/FoodDataPrefsDefaultsTest.kt
android/app/src/test/java/com/noop/food/FoodPhotoEncoderTest.kt
android/app/src/test/java/com/noop/food/FoodVoiceParserTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseNocturnalNadirMathTest.kt
android/biohack-core/src/main/kotlin/com/noop/biohack/JournalSentenceParser.kt
android/biohack-core/src/test/kotlin/com/noop/biohack/JournalSentenceParserTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseFoodEnergyModelsTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseJournalCheckInLogicTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseCoachUiLogicTest.kt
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
android/app/src/test/java/com/noop/protocol/HistoricalSinglePassDecodeTest.kt
Packages/NoopCoreJNI/Sources/NoopCore/CoreHydratedStore.swift
android/app/src/main/java/com/noop/core/CoreHydratedStore.kt
android/app/src/test/java/com/noop/core/CoreHydratedStoreTest.kt
android/app/src/test/java/com/noop/data/mg/ClaspAgreementReaderTest.kt
android/app/src/test/java/com/noop/ingest/RawSensorExportTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseZeroConfigSettingsTest.kt
android/app/src/main/java/com/noop/concierge/ConciergeCaptureQueue.kt
android/app/src/main/java/com/noop/concierge/ConciergeTier1Gate.kt
android/app/src/test/java/com/noop/concierge/AiCoachVisionWireTest.kt
android/app/src/test/java/com/noop/concierge/ConciergeCaptureQueueTest.kt
android/app/src/test/java/com/noop/concierge/ConciergeTier1GateTest.kt
android/biohack-core/src/main/kotlin/com/noop/concierge/ConciergeCardValidator.kt
android/biohack-core/src/main/kotlin/com/noop/concierge/ConciergeCommandParser.kt
android/biohack-core/src/main/kotlin/com/noop/concierge/ConciergeIntentRouter.kt
android/biohack-core/src/main/kotlin/com/noop/concierge/ConciergeModels.kt
android/biohack-core/src/test/kotlin/com/noop/concierge/ConciergeTwentyFixtureTest.kt
android/app/src/main/java/com/noop/concierge/ConciergeAudioRecorder.kt
android/app/src/main/java/com/noop/concierge/ConciergeCardExecutor.kt
android/app/src/test/java/com/noop/concierge/AiCoachAudioWireTest.kt
android/app/src/test/java/com/noop/concierge/ConciergeCardExecutorTest.kt
Packages/StrandCore/Sources/StrandCore/Food/FoodEverydayCatalog.swift
Packages/StrandCore/Sources/StrandCore/Resources/food-usda.json
Packages/StrandCore/Sources/StrandCore/Resources/food-usda.tsv
android/app/src/test/java/com/noop/ui/goose/GooseScrollCoreAndConciergeFlagTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseTodayChargeLoadTest.kt
android/biohack-core/src/main/kotlin/com/noop/biohack/pk/PkCompoundCatalog.kt
android/biohack-core/src/main/kotlin/com/noop/biohack/pk/PkEngine.kt
android/biohack-core/src/main/kotlin/com/noop/biohack/pk/PkEthanolModel.kt
android/biohack-core/src/main/kotlin/com/noop/biohack/pk/PkForecast.kt
android/biohack-core/src/main/kotlin/com/noop/biohack/pk/PkModels.kt
android/biohack-core/src/main/kotlin/com/noop/biohack/pk/PkSolver.kt
android/biohack-core/src/main/kotlin/com/noop/biohack/pk/PkSteadyState.kt
android/biohack-core/src/test/kotlin/com/noop/biohack/pk/PkPropertyAndLedgerTest.kt
android/biohack-core/src/test/kotlin/com/noop/biohack/pk/PkReferenceVectorsTest.kt
android/app/src/main/java/com/noop/biohack/PkSnapshotLoader.kt
android/app/src/test/java/com/noop/biohack/PkSnapshotLoaderTest.kt
android/app/src/test/java/com/noop/biohack/SqliteBiohackMigrationV1ToV2Test.kt
android/app/src/test/java/com/noop/ui/goose/GooseLabPkWashoutTest.kt
android/app/src/test/java/com/noop/ui/goose/GoosePkModelsAndEpistemicTest.kt
android/biohack-core/src/main/kotlin/com/noop/biohack/pk/PkFoodBridge.kt
android/biohack-core/src/main/kotlin/com/noop/biohack/pk/PkSimilarDayMatcher.kt
android/biohack-core/src/test/kotlin/com/noop/biohack/pk/PkFoodBridgeTest.kt
android/biohack-core/src/test/kotlin/com/noop/biohack/pk/PkRibbonEnvelopeTest.kt
android/biohack-core/src/test/kotlin/com/noop/biohack/pk/PkSimilarDayMatcherTest.kt
android/app/src/main/assets/pk-dosewiki-cc0.json
android/app/src/main/assets/pk-dosewiki-cc0.tsv
android/app/src/main/java/com/noop/biohack/PkCatalogRegistry.kt
android/biohack-core/src/main/kotlin/com/noop/biohack/pk/DoseWikiCatalogParser.kt
android/biohack-core/src/test/kotlin/com/noop/biohack/pk/DoseWikiCatalogParserTest.kt
android/app/src/main/java/com/noop/biohack/DemoPkScenarios.kt
android/app/src/main/java/com/noop/biohack/PkFoodSyncEngine.kt
android/app/src/test/java/com/noop/biohack/BiohackStoreV3MigrationTest.kt
android/app/src/test/java/com/noop/biohack/PkFoodSyncEngineTest.kt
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
android/app/src/test/java/com/noop/ui/goose/GooseWaveBActivityTrendsEcgTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseUnifiedDayProfileChartTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseReorgBWaveCTest.kt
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
android/app/src/test/java/com/noop/ui/goose/GooseStrengthProgressionModelsTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseTrainingLoadPrescriptionTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseTrainingSessionResolverTest.kt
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
android/app/src/main/res/layout/coach_brief_widget_preview.xml
android/app/src/main/res/layout/goals_widget_preview.xml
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
android/app/src/test/java/com/noop/ui/goose/GooseSystemEdgePhaseATest.kt
android/app/src/test/java/com/noop/ui/goose/GooseTelemetryHardeningTest.kt
android/app/src/test/java/com/noop/widget/GooseWidgetNordicSlateTest.kt
android/app/src/test/java/com/noop/ui/goose/GoosePkLuminanceMathTest.kt
android/app/src/test/java/com/noop/ui/goose/GoosePkVerticalWaterfallMathTest.kt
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
android/biohack-core/src/main/kotlin/com/noop/biohack/DoseSupplyEffect.kt
android/app/src/test/java/com/noop/ui/goose/DoseGoldenTest.kt
android/app/src/test/resources/dose-goldens/empty-1x.png
android/app/src/test/resources/dose-goldens/empty-2x.png
android/app/src/test/resources/dose-goldens/failed-1x.png
android/app/src/test/resources/dose-goldens/failed-2x.png
android/app/src/test/resources/dose-goldens/loading-1x.png
android/app/src/test/resources/dose-goldens/loading-2x.png
android/app/src/test/resources/dose-goldens/partial-1x.png
android/app/src/test/resources/dose-goldens/partial-2x.png
android/app/src/test/resources/dose-goldens/pending-1x.png
android/app/src/test/resources/dose-goldens/pending-2x.png
android/app/src/test/resources/dose-goldens/retry-1x.png
android/app/src/test/resources/dose-goldens/retry-2x.png
android/app/src/test/resources/dose-goldens/unavailable-1x.png
android/app/src/test/resources/dose-goldens/unavailable-2x.png
android/app/src/test/resources/dose-goldens/undoing-1x.png
android/app/src/test/resources/dose-goldens/undoing-2x.png
android/app/src/test/resources/dose-goldens/unknown-stock-1x.png
android/app/src/test/resources/dose-goldens/unknown-stock-2x.png
android/app/src/test/java/com/noop/ui/goose/DoseCalendarRecreationTest.kt
android/app/src/test/resources/dose-goldens/coffee-result-1x.png
android/app/src/test/resources/dose-goldens/coffee-result-2x.png
android/app/src/test/resources/dose-goldens/food-saving-1x.png
android/app/src/test/resources/dose-goldens/food-saving-2x.png
android/app/src/test/resources/dose-goldens/food-write-failed-1x.png
android/app/src/test/resources/dose-goldens/food-write-failed-2x.png
android/app/src/test/resources/dose-goldens/retry-preset-1x.png
android/app/src/test/resources/dose-goldens/retry-preset-2x.png
android/app/src/test/java/com/noop/ui/goose/DoseImmediateRecreationTest.kt
android/app/src/main/java/com/noop/core/DoseArchive.kt
android/app/src/test/java/com/noop/ui/goose/FoodReviewRegressionTest.kt
android/app/src/main/java/com/noop/biohack/PendingFoodWrite.kt
android/app/src/test/java/com/noop/ui/goose/FoodCrossStoreTest.kt
android/app/src/main/java/com/noop/data/NamedWeekReader.kt
android/app/src/test/java/com/noop/ui/goose/NamedWeekScreenTest.kt
android/app/src/test/java/com/noop/ui/goose/NamedWeekTest.kt
android/app/src/test/java/com/noop/biohack/DoseNightResolutionTest.kt
android/app/src/test/java/com/noop/ui/goose/DosePageLayoutTest.kt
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
android/app/src/main/java/com/noop/ui/goose/GooseChartDoseMarks.kt
android/app/src/test/java/com/noop/ui/goose/GooseChartDoseLaneUiTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseS7TrendsCalendarSubdayTest.kt
android/app/src/test/java/com/noop/ui/goose/RecoveryHealthPageTest.kt
android/app/src/test/java/com/noop/ui/goose/StackDetailRenderTest.kt
android/biohack-core/src/main/kotlin/com/noop/biohack/DoseStack.kt
android/app/src/main/java/com/noop/data/SleepWeekReader.kt
android/app/src/test/java/com/noop/ui/goose/SleepNightPagesTest.kt
android/app/src/test/java/com/noop/biohack/WayOutLegacyDoseDeleteProofTest.kt
android/app/src/test/java/com/noop/core/WayOutBackupRefusalProofTest.kt
android/app/src/test/java/com/noop/data/RouteNightTest.kt
android/app/src/test/java/com/noop/data/WayOutWorkoutSecondEditProofTest.kt
android/app/src/test/java/com/noop/ui/goose/WayOutCaptureReplayProofTest.kt
android/app/src/test/java/com/noop/ui/goose/WayOutJournalImpactAnchorProofTest.kt
android/app/src/test/java/com/noop/ui/goose/WayOutBehaviour2Test.kt
android/app/src/test/java/com/noop/ui/goose/GooseNumbersAgreeTest.kt
android/app/src/test/java/com/noop/ui/goose/SubstancesDayPageTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseNightSpo2CarryTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseNumbersTwoTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseTrendsRowSummaryTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseTrendsSecondPassTest.kt
android/app/src/test/java/com/noop/ui/goose/DoseWeekSeriesTest.kt
android/app/src/test/java/com/noop/data/DemoSeederWorkoutHrTest.kt
android/app/src/test/java/com/noop/ui/goose/WorkoutZonesAgreeTest.kt
android/app/src/test/java/com/noop/ui/goose/TodayLogJumpTest.kt
android/app/src/test/java/com/noop/ui/goose/TodayLogKeepsScrollTest.kt
android/app/src/test/java/com/noop/ui/goose/TodayHoldSnapshotTest.kt
android/app/src/test/java/com/noop/analytics/SleepTotalsEditTest.kt
android/app/src/test/java/com/noop/biohack/DueDoseRelogTest.kt
android/app/src/test/java/com/noop/ui/goose/WorkoutHoldSnapshotTest.kt
android/app/src/main/java/com/noop/stability/ProcessExitLog.kt
android/app/src/test/java/com/noop/ble/RadioRestoreDecisionTest.kt
android/app/src/test/java/com/noop/stability/ProcessExitLogTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseStrainTargetOneSourceTest.kt
android/app/src/main/java/com/noop/analytics/SleepEditBase.kt
android/app/src/main/java/com/noop/analytics/SleepEditWindow.kt
android/app/src/main/java/com/noop/core/CoreSleepEditBase.kt
android/app/src/test/java/com/noop/analytics/SleepEditBaseTest.kt
android/app/src/test/java/com/noop/analytics/SleepEditTrustTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseSpineApiTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseStrainDayZonesTest.kt
Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreNumbersAgreeTests.swift
Packages/StrandCore/Tests/StrandCoreTests/HostTimeZoneFoodTests.swift
android/app/src/test/java/com/noop/ui/goose/GooseNumbersAgreeR4Test.kt
android/app/src/main/assets/licenses/RobotoMono-OFL.txt
android/app/src/main/java/com/noop/ui/goose/GooseDates.kt
android/app/src/main/res/font/roboto_mono.ttf
android/app/src/test/java/com/noop/ui/goose/GooseSpineSystemTest.kt
android/app/src/test/java/com/noop/ui/goose/CaptureLogicalDayTest.kt
android/app/src/test/java/com/noop/ui/goose/DoseCaptureLayoutTest.kt
android/app/src/test/java/com/noop/ui/goose/GooseTodayHeroLayoutTest.kt
android/app/src/test/java/com/noop/ui/goose/MetricHistoryPageLayoutTest.kt
android/app/src/test/java/com/noop/ui/goose/RecoveryPageLayoutTest.kt
android/app/src/test/java/com/noop/ui/goose/StrainPageLayoutTest.kt
android/app/src/test/java/com/noop/ui/goose/TrendsPageLayoutTest.kt
android/app/src/test/java/com/noop/ui/goose/WorkoutPageLayoutTest.kt
android/app/src/main/java/com/noop/ui/glossary/GooseGlossary.kt
android/app/src/main/java/com/noop/ui/glossary/GooseMethodWorking.kt
android/app/src/main/java/com/noop/ui/glossary/GooseSourceLabel.kt
android/app/src/test/java/com/noop/ui/glossary/GooseGlossaryBoundaryTest.kt
android/app/src/main/java/com/noop/ui/NotifPrefs.kt
android/app/src/main/java/com/noop/ui/designsystem/Controls.kt
android/app/src/main/java/com/noop/ui/designsystem/Formatters.kt
android/app/src/main/java/com/noop/ui/designsystem/Rows.kt
android/app/src/main/java/com/noop/ui/designsystem/Shells.kt
android/app/src/main/java/com/noop/ui/designsystem/Telemetry.kt
android/app/src/main/java/com/noop/ui/designsystem/Tokens.kt
android/app/src/test/java/com/noop/ui/designsystem/GooseDesignSystemBoundaryTest.kt
android/app/src/main/java/com/noop/ui/designsystem/HypnogramTelemetry.kt
android/app/src/main/java/com/noop/ui/sleep/GooseNocturnalNadirMath.kt
android/app/src/main/java/com/noop/ui/sleep/GooseSleepActions.kt
android/app/src/main/java/com/noop/ui/sleep/GooseSleepCircadianMath.kt
android/app/src/main/java/com/noop/ui/sleep/GooseSleepEpochScrubMath.kt
android/app/src/main/java/com/noop/ui/sleep/GooseSleepProvenanceText.kt
android/app/src/main/java/com/noop/ui/sleep/SleepCircadianScreen.kt
android/app/src/main/java/com/noop/ui/sleep/SleepNapsPage.kt
android/app/src/main/java/com/noop/ui/sleep/SleepNightLinks.kt
android/app/src/main/java/com/noop/ui/sleep/SleepNightPage.kt
android/app/src/main/java/com/noop/ui/sleep/SleepNightPlot.kt
android/app/src/main/java/com/noop/ui/sleep/SleepNightScreen.kt
android/app/src/main/java/com/noop/ui/sleep/SleepPlannerLogic.kt
android/app/src/main/java/com/noop/ui/sleep/SleepPlannerScreen.kt
android/app/src/main/java/com/noop/ui/sleep/SleepRecords.kt
android/app/src/main/java/com/noop/ui/sleep/SleepSheets.kt
android/app/src/main/java/com/noop/ui/sleep/SleepSource.kt
android/app/src/main/java/com/noop/ui/sleep/SleepTrackCalibration.kt
android/app/src/main/java/com/noop/ui/sleep/SleepUiState.kt
android/app/src/main/java/com/noop/ui/sleep/SleepWeekScreen.kt
android/app/src/main/java/com/noop/ui/today/CaptureOption.kt
android/app/src/main/java/com/noop/ui/today/CaptureReversal.kt
android/app/src/main/java/com/noop/ui/today/CaptureSaveFailure.kt
android/app/src/main/java/com/noop/ui/today/CaptureTimeAndFoodModels.kt
android/app/src/main/java/com/noop/ui/today/ConciergeCameraDialog.kt
android/app/src/main/java/com/noop/ui/today/ConciergeComposerState.kt
android/app/src/main/java/com/noop/ui/today/ConciergeComposerUi.kt
android/app/src/main/java/com/noop/ui/today/ConciergeRouterIo.kt
android/app/src/main/java/com/noop/ui/today/DayClockChart.kt
android/app/src/main/java/com/noop/ui/today/DayClockMath.kt
android/app/src/main/java/com/noop/ui/today/DayClockScreen.kt
android/app/src/main/java/com/noop/ui/today/DayClockSeriesBuilder.kt
android/app/src/main/java/com/noop/ui/today/DayProfileModels.kt
android/app/src/main/java/com/noop/ui/today/DayTimelineLoader.kt
android/app/src/main/java/com/noop/ui/today/DoseStackAndPreviewModels.kt
android/app/src/main/java/com/noop/ui/today/GooseDayOnBoardMath.kt
android/app/src/main/java/com/noop/ui/today/GooseUnifiedDayProfileMath.kt
android/app/src/main/java/com/noop/ui/today/JournalImpactList.kt
android/app/src/main/java/com/noop/ui/today/JournalScreen.kt
android/app/src/main/java/com/noop/ui/today/LiveHrScreen.kt
android/app/src/main/java/com/noop/ui/today/MethodDisclosure.kt
android/app/src/main/java/com/noop/ui/today/PlateAndFoodRankModels.kt
android/app/src/main/java/com/noop/ui/today/QuickLogSheet.kt
android/app/src/main/java/com/noop/ui/today/TodayActivities.kt
android/app/src/main/java/com/noop/ui/today/TodayCoachLogic.kt
android/app/src/main/java/com/noop/ui/today/TodayCoachPortal.kt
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
android/app/src/main/java/com/noop/ui/recovery/BunkMotion.kt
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
android/app/src/main/java/com/noop/ui/recovery/StressDaySeries.kt
android/app/src/main/java/com/noop/ui/recovery/StressScreen.kt
android/app/src/main/java/com/noop/ui/recovery/VitalDeviationJournal.kt
android/app/src/main/java/com/noop/ui/recovery/VitalDeviationMath.kt
android/app/src/main/java/com/noop/ui/recovery/VitalDeviationSignals.kt
android/app/src/main/java/com/noop/ui/recovery/VitalDeviationTrajectory.kt
android/app/src/main/java/com/noop/ui/recovery/VitalRangeMath.kt
android/app/src/main/java/com/noop/ui/recovery/VitalsInRange.kt
android/app/src/main/java/com/noop/ui/recovery/VitalsInRangeHost.kt
android/app/src/main/java/com/noop/ui/strain/ActivityConfirmation.kt
android/app/src/main/java/com/noop/ui/strain/EverydayMetrics.kt
android/app/src/main/java/com/noop/ui/strain/ExerciseProgressionModel.kt
android/app/src/main/java/com/noop/ui/strain/LiftProgressionSeries.kt
android/app/src/main/java/com/noop/ui/strain/LiveWorkoutScreen.kt
android/app/src/main/java/com/noop/ui/strain/ManualWorkoutSheet.kt
android/app/src/main/java/com/noop/ui/strain/MuscleFreshness.kt
android/app/src/main/java/com/noop/ui/strain/PreviousHistory.kt
android/app/src/main/java/com/noop/ui/strain/PreviousHistoryScreen.kt
android/app/src/main/java/com/noop/ui/strain/SailingScreen.kt
android/app/src/main/java/com/noop/ui/strain/SportBounceBack.kt
android/app/src/main/java/com/noop/ui/strain/SportBounceBackModels.kt
android/app/src/main/java/com/noop/ui/strain/SportBounceBackText.kt
android/app/src/main/java/com/noop/ui/strain/SportCost.kt
android/app/src/main/java/com/noop/ui/strain/StartWorkoutSheet.kt
android/app/src/main/java/com/noop/ui/strain/StrainDayContent.kt
android/app/src/main/java/com/noop/ui/strain/StrainDayCurve.kt
android/app/src/main/java/com/noop/ui/strain/StrainDayData.kt
android/app/src/main/java/com/noop/ui/strain/StrainDayScreen.kt
android/app/src/main/java/com/noop/ui/strain/StrengthHighlights.kt
android/app/src/main/java/com/noop/ui/strain/StrengthModels.kt
android/app/src/main/java/com/noop/ui/strain/StrengthProgression.kt
android/app/src/main/java/com/noop/ui/strain/StrengthSetText.kt
android/app/src/main/java/com/noop/ui/strain/StrengthSparkValues.kt
android/app/src/main/java/com/noop/ui/strain/TrainingContext.kt
android/app/src/main/java/com/noop/ui/strain/TrainingLoad.kt
android/app/src/main/java/com/noop/ui/strain/TrainingLoadMapper.kt
android/app/src/main/java/com/noop/ui/strain/TrainingLoadModels.kt
android/app/src/main/java/com/noop/ui/strain/TrainingPrescription.kt
android/app/src/main/java/com/noop/ui/strain/TrainingSessionResolver.kt
android/app/src/main/java/com/noop/ui/strain/WorkoutDetailLoad.kt
android/app/src/main/java/com/noop/ui/strain/WorkoutDetailScreen.kt
android/app/src/main/java/com/noop/ui/strain/WorkoutDetailSnapshot.kt
android/app/src/main/java/com/noop/ui/strain/WorkoutHrMath.kt
android/app/src/main/java/com/noop/ui/strain/WorkoutHrSeries.kt
android/app/src/main/java/com/noop/ui/strain/WorkoutModality.kt
android/app/src/main/java/com/noop/ui/strain/WorkoutRecords.kt
android/app/src/main/java/com/noop/ui/strain/WorkoutReferenceStatus.kt
android/app/src/main/java/com/noop/ui/strain/WorkoutSessionContent.kt
android/app/src/main/java/com/noop/ui/strain/WorkoutZoneMath.kt
android/app/src/main/java/com/noop/ui/device/AboutScreen.kt
android/app/src/main/java/com/noop/ui/device/BackupArchiveActions.kt
android/app/src/main/java/com/noop/ui/device/BackupExportScreen.kt
android/app/src/main/java/com/noop/ui/device/BackupExportState.kt
android/app/src/main/java/com/noop/ui/device/BackupFolderSchedule.kt
android/app/src/main/java/com/noop/ui/device/BackupPublication.kt
android/app/src/main/java/com/noop/ui/device/CoachDraftPreview.kt
android/app/src/main/java/com/noop/ui/device/CoachModals.kt
android/app/src/main/java/com/noop/ui/device/CoachScreen.kt
android/app/src/main/java/com/noop/ui/device/CoachSettingsScreen.kt
android/app/src/main/java/com/noop/ui/device/CoachSetup.kt
android/app/src/main/java/com/noop/ui/device/CoachTranscript.kt
android/app/src/main/java/com/noop/ui/device/DataSourcesScreen.kt
android/app/src/main/java/com/noop/ui/device/DataSourcesState.kt
android/app/src/main/java/com/noop/ui/device/DeviceTelemetry.kt
android/app/src/main/java/com/noop/ui/device/DevicesScreen.kt
android/app/src/main/java/com/noop/ui/device/DiagnosticsScreen.kt
android/app/src/main/java/com/noop/ui/device/DiagnosticsSensors.kt
android/app/src/main/java/com/noop/ui/device/DiagnosticsSystem.kt
android/app/src/main/java/com/noop/ui/device/EcgArchiveScreen.kt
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
android/app/src/main/java/com/noop/ui/device/StrapHubSections.kt
android/app/src/main/java/com/noop/ui/device/StrapHubState.kt
android/app/src/main/java/com/noop/ui/device/WelcomeScreen.kt
android/app/src/main/java/com/noop/ui/trends/HealthMonitorModels.kt
android/app/src/main/java/com/noop/ui/trends/HealthMonitorScreen.kt
android/app/src/main/java/com/noop/ui/trends/LongitudinalOverlayMath.kt
android/app/src/main/java/com/noop/ui/trends/MetricCatalog.kt
android/app/src/main/java/com/noop/ui/trends/MetricChartSeries.kt
android/app/src/main/java/com/noop/ui/trends/MetricDetailLoad.kt
android/app/src/main/java/com/noop/ui/trends/MetricHistoryDetails.kt
android/app/src/main/java/com/noop/ui/trends/MetricHistoryOverlays.kt
android/app/src/main/java/com/noop/ui/trends/MetricHistoryScreen.kt
android/app/src/main/java/com/noop/ui/trends/MetricRawPoints.kt
android/app/src/main/java/com/noop/ui/trends/MetricSeriesLoader.kt
android/app/src/main/java/com/noop/ui/trends/TrendsAggregator.kt
android/app/src/main/java/com/noop/ui/trends/TrendsExplorerScreen.kt
android/app/src/main/java/com/noop/ui/trends/TrendsModels.kt
android/app/src/main/java/com/noop/ui/biohack/AcceptedDose.kt
android/app/src/main/java/com/noop/ui/biohack/BloodworkModels.kt
android/app/src/main/java/com/noop/ui/biohack/BloodworkScreen.kt
android/app/src/main/java/com/noop/ui/biohack/DoseActivityModels.kt
android/app/src/main/java/com/noop/ui/biohack/DoseCustomAndOverride.kt
android/app/src/main/java/com/noop/ui/biohack/DoseDetailContent.kt
android/app/src/main/java/com/noop/ui/biohack/DoseDetailScreen.kt
android/app/src/main/java/com/noop/ui/biohack/DoseDetailSections.kt
android/app/src/main/java/com/noop/ui/biohack/DoseLoggerComponents.kt
android/app/src/main/java/com/noop/ui/biohack/DoseLoggerController.kt
android/app/src/main/java/com/noop/ui/biohack/DoseLoggerScreen.kt
android/app/src/main/java/com/noop/ui/biohack/DoseNightAndHistoryBlocks.kt
android/app/src/main/java/com/noop/ui/biohack/DoseScheduleBuilder.kt
android/app/src/main/java/com/noop/ui/biohack/DoseStackAndCabinetBody.kt
android/app/src/main/java/com/noop/ui/biohack/DoseSupplyAndVial.kt
android/app/src/main/java/com/noop/ui/biohack/DoseWriteOwner.kt
android/app/src/main/java/com/noop/ui/biohack/ExperimentsDayStack.kt
android/app/src/main/java/com/noop/ui/biohack/ExperimentsLoaders.kt
android/app/src/main/java/com/noop/ui/biohack/ExperimentsModels.kt
android/app/src/main/java/com/noop/ui/biohack/ExperimentsProtocol.kt
android/app/src/main/java/com/noop/ui/biohack/ExperimentsScreen.kt
android/app/src/main/java/com/noop/ui/biohack/IntakeCaptureSheet.kt
android/app/src/main/java/com/noop/ui/biohack/IntakeCommitExecutor.kt
android/app/src/main/java/com/noop/ui/biohack/IntakeRecovery.kt
android/app/src/main/java/com/noop/ui/biohack/IntakeStagingModels.kt
android/app/src/main/java/com/noop/ui/biohack/JournalCaffeineRead.kt
android/app/src/main/java/com/noop/ui/biohack/JournalCheckIn.kt
android/app/src/main/java/com/noop/ui/biohack/JournalCheckInModels.kt
android/app/src/main/java/com/noop/ui/biohack/JournalCoachRefinement.kt
android/app/src/main/java/com/noop/ui/biohack/JournalConfirmSheet.kt
android/app/src/main/java/com/noop/ui/biohack/JournalDoseFields.kt
android/app/src/main/java/com/noop/ui/biohack/JournalImpactDetailScreen.kt
android/app/src/main/java/com/noop/ui/biohack/JournalImpactInputs.kt
android/app/src/main/java/com/noop/ui/biohack/JournalImpactModels.kt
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
android/app/src/main/java/com/noop/ui/biohack/SubstancesOverlayScreen.kt
android/app/src/main/java/com/noop/ui/biohack/SubstancesScreen.kt
android/app/src/main/java/com/noop/ui/biohack/SubstancesUiState.kt
android/app/src/main/java/com/noop/ui/biohack/SubstancesWeekScreen.kt
android/app/src/main/java/com/noop/ui/biohack/WaterfallMath.kt
android/app/src/main/java/com/noop/ui/designsystem/WaterfallTelemetry.kt
android/app/src/main/java/com/noop/ui/nutrition/ConciergeActionReviewSheet.kt
android/app/src/main/java/com/noop/ui/nutrition/DietPlanLoader.kt
android/app/src/main/java/com/noop/ui/nutrition/DietPlanModels.kt
android/app/src/main/java/com/noop/ui/nutrition/DietPlanScreen.kt
android/app/src/main/java/com/noop/ui/nutrition/DietPlanSetupSheet.kt
android/app/src/main/java/com/noop/ui/nutrition/EnergyBalanceOverlays.kt
android/app/src/main/java/com/noop/ui/nutrition/EnergyBalanceScreen.kt
android/app/src/main/java/com/noop/ui/nutrition/FoodCaptureSheet.kt
android/app/src/main/java/com/noop/ui/nutrition/FoodDayModels.kt
android/app/src/main/java/com/noop/ui/nutrition/FoodDayRemoval.kt
android/app/src/main/java/com/noop/ui/nutrition/FoodDayScreen.kt
android/app/src/main/java/com/noop/ui/nutrition/FoodEditRecovery.kt
android/app/src/main/java/com/noop/ui/nutrition/FoodEnergyMajors.kt
android/app/src/main/java/com/noop/ui/nutrition/FoodEnergyModels.kt
android/app/src/main/java/com/noop/ui/nutrition/FoodLoggerCatalogList.kt
android/app/src/main/java/com/noop/ui/nutrition/FoodLoggerController.kt
android/app/src/main/java/com/noop/ui/nutrition/FoodLoggerScreen.kt
android/app/src/main/java/com/noop/ui/nutrition/FoodPlateSummary.kt
android/app/src/main/java/com/noop/ui/nutrition/FoodPortionEditor.kt
android/app/src/main/java/com/noop/ui/nutrition/FoodRemoval.kt
android/app/src/main/java/com/noop/ui/nutrition/FoodSettingsSheet.kt
android/app/src/main/java/com/noop/ui/nutrition/FoodSubViews.kt
android/app/src/main/java/com/noop/ui/nutrition/FoodUiState.kt
android/app/src/main/java/com/noop/ui/nutrition/FoodWeekScreen.kt
android/app/src/main/java/com/noop/ui/nutrition/NutrientsScreen.kt
android/app/src/main/java/com/noop/ui/nutrition/NutritionClock.kt
android/app/src/main/java/com/noop/ui/nutrition/NutritionDaySummary.kt
android/app/src/main/java/com/noop/ui/nutrition/PlateActionEditor.kt
android/app/src/main/java/com/noop/ui/nutrition/PlatePromptsAndModels.kt
android/app/src/test/java/com/noop/ui/goose/WaveDSources.kt
android/app/src/main/java/com/noop/ui/GooseCore6StateMachines.kt
android/app/src/main/java/com/noop/ui/GooseDeepLinkBus.kt
android/app/src/main/java/com/noop/ui/GooseDrilldownRouter.kt
android/app/src/main/java/com/noop/ui/GooseLandscapeProfileState.kt
android/app/src/main/java/com/noop/ui/GooseLandscapeSystemBars.kt
android/app/src/main/java/com/noop/ui/GooseRoot.kt
android/app/src/main/java/com/noop/ui/GooseScreenSnapshotBinding.kt
android/app/src/main/java/com/noop/ui/GooseScreenSnapshotCache.kt
android/app/src/main/java/com/noop/ui/GooseUi.kt
android/app/src/main/java/com/noop/ui/biohack/GooseTimingComponents.kt
android/app/src/main/java/com/noop/ui/biohack/IntakeStagingState.kt
android/app/src/main/java/com/noop/ui/designsystem/GooseBrandVectors.kt
android/app/src/main/java/com/noop/ui/designsystem/GooseNamedWeek.kt
android/app/src/main/java/com/noop/ui/designsystem/NamedWeek.kt
android/app/src/main/java/com/noop/ui/designsystem/UndoTouchGuard.kt
android/app/src/main/java/com/noop/ui/today/GooseBacklogText.kt
android/app/src/main/java/com/noop/ui/trends/GooseBaselines.kt
android/app/src/test/java/com/noop/perf/R2ScalingBenchmarkTest.kt
android/app/src/main/java/com/noop/ui/designsystem/GooseCompoundColors.kt
android/app/src/main/java/com/noop/ui/designsystem/WaterfallModels.kt
android/app/src/main/java/com/noop/ui/device/DataUpdateScreen.kt
android/app/src/main/java/com/noop/ui/device/OnboardingScreen.kt
android/app/src/main/java/com/noop/ui/device/StrapChoicePrompt.kt
android/app/src/main/java/com/noop/ui/device/TermsGate.kt
android/app/src/main/java/com/noop/ui/device/UpdatesInboxScreen.kt
android/app/src/main/java/com/noop/ui/today/WhatsNewSheet.kt
android/app/src/main/assets/licenses/PlusJakartaSans-OFL.txt
android/app/src/main/assets/licenses/SpaceGrotesk-OFL.txt
android/app/src/main/java/com/noop/ui/designsystem/Motion.kt
android/app/src/main/java/com/noop/ui/designsystem/Odometer.kt
android/app/src/main/java/com/noop/ui/designsystem/field/ApertureDial.kt
android/app/src/main/java/com/noop/ui/designsystem/field/CausalInterferometer.kt
android/app/src/main/java/com/noop/ui/designsystem/field/EmissionSpectrometer.kt
android/app/src/main/java/com/noop/ui/designsystem/field/GooseFieldShader.kt
android/app/src/main/java/com/noop/ui/designsystem/field/PulseDock.kt
android/app/src/main/java/com/noop/ui/designsystem/field/ReticleOverlay.kt
android/app/src/main/java/com/noop/ui/designsystem/field/SpectralField.kt
android/app/src/main/java/com/noop/ui/designsystem/field/ThermalFluxField.kt
android/app/src/main/res/font/plus_jakarta_sans_medium.ttf
android/app/src/main/res/font/plus_jakarta_sans_regular.ttf
android/app/src/main/res/font/space_grotesk_light.ttf
android/app/src/main/res/font/space_grotesk_regular.ttf
android/app/src/test/java/com/noop/ui/designsystem/NeuralCortexPrimitivesTest.kt
android/app/src/test/java/com/noop/biohack/BiohackR3Slice2UnitTest.kt
android/app/src/test/java/com/noop/ui/biohack/BiohackFieldAndD07UiTest.kt
android/app/src/test/java/com/noop/ui/biohack/BiohackInterferometerAndClearanceTest.kt
android/app/src/test/java/com/noop/ui/nutrition/NutritionCanonicalAndInstrumentsTest.kt
android/biohack-core/src/test/kotlin/com/noop/biohack/pk/PkD04ForecastAndTzTest.kt
android/app/src/main/java/com/noop/ui/GooseRootDestinations.kt
android/app/src/main/java/com/noop/ui/GooseRootDrilldowns.kt
android/app/src/main/java/com/noop/ui/GooseRootRoutes.kt
android/app/src/main/java/com/noop/ui/GooseRootTabs.kt
android/app/src/main/java/com/noop/ui/today/TodayTimeStreamEngine.kt
android/app/src/main/java/com/noop/ui/today/TodayTimeStreamGroup.kt
android/app/src/test/java/com/noop/prefs/R3ZeroConfigPrefsTest.kt
android/app/src/test/java/com/noop/ui/GooseWorkflowsW01ToW18Test.kt
android/app/src/test/java/com/noop/ui/device/R3DeviceSettingsAboutTest.kt
android/app/src/test/java/com/noop/ui/recovery/R3RecoveryZeroDebtTest.kt
android/app/src/test/java/com/noop/ui/sleep/R3SleepZeroMonoTest.kt
android/app/src/test/java/com/noop/ui/strain/R3StrainWorkoutZonesTest.kt
android/app/src/test/java/com/noop/ui/today/TodayNeuralTimeStreamTest.kt
android/app/src/test/java/com/noop/ui/trends/R3TrendsZeroDebtTest.kt
android/app/src/test/java/com/noop/ui/twin/GooseTwinDialApertureTest.kt
Packages/StrandAnalytics/Tests/StrandAnalyticsTests/NightlyHrvJitterGateTests.swift
Packages/StrandCore/Tests/StrandCoreTests/DailyAnalysisTzJumpTests.swift
android/app/src/test/java/com/noop/ui/biohack/DoseMidnightPickerTest.kt
android/app/src/test/java/com/noop/ui/device/R4DeviceProvenanceAndCapabilityTest.kt
android/app/src/test/java/com/noop/ui/recovery/R4RecoveryAxisAndRestModeTest.kt
android/app/src/test/java/com/noop/ui/sleep/R4SleepNightPolishTest.kt
android/app/src/test/java/com/noop/ui/strain/R4StrainWorkoutAxisAndCopyTest.kt
android/app/src/test/java/com/noop/ui/trends/R4TrendsAxisLegendAndWeekdayTest.kt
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
android/app/src/main/java/com/noop/ui/goals/GoalEditor.kt
android/app/src/main/java/com/noop/ui/goals/GoalsBridge.kt
android/app/src/main/java/com/noop/ui/goals/GoalsScreen.kt
android/app/src/main/java/com/noop/ui/goals/GoalsWords.kt
android/app/src/main/java/com/noop/ui/goals/MomentumMessage.kt
android/app/src/main/java/com/noop/ui/healthspan/HealthspanCopy.kt
android/app/src/main/java/com/noop/ui/healthspan/HealthspanScreen.kt
android/app/src/test/java/com/noop/core/CoreAgeLessTest.kt
android/app/src/test/java/com/noop/core/HealthspanFixtures.kt
android/app/src/test/java/com/noop/ui/goals/FakeGoalsBridge.kt
android/app/src/test/java/com/noop/ui/goals/GoalsScreenTest.kt
android/app/src/test/java/com/noop/ui/goals/MomentumMessageTest.kt
android/app/src/test/java/com/noop/ui/healthspan/HealthspanScreenTest.kt
android/app/src/test/java/com/noop/ui/trends/TrendsHealthspanDoorTest.kt
android/app/src/test/java/com/noop/alarm/SmartAlarmDirectBootTest.kt
android/app/src/test/java/com/noop/NoopApplicationDirectBootTest.kt
android/app/src/test/java/com/noop/ui/designsystem/GooseSpineR5Test.kt
android/app/src/main/res/values/strings_goals.xml
android/app/src/test/java/com/noop/core/CoreGoalRoomTest.kt
android/app/src/test/java/com/noop/ui/goals/GoalPaceGoldenTest.kt
android/app/src/test/java/com/noop/ui/goals/GoalsLiteralScanTest.kt
android/app/src/test/java/com/noop/ui/goals/TextCutAssert.kt
android/app/src/main/java/com/noop/ui/strain/WorkoutSplitMath.kt
android/app/src/main/java/com/noop/ui/strain/WorkoutSplits.kt
android/app/src/test/java/com/noop/ingest/HealthConnectHeightTest.kt
android/app/src/test/java/com/noop/ingest/HealthExportBackoffTest.kt
android/app/src/test/java/com/noop/ui/device/DataSourcesDetachedImportTest.kt
android/app/src/test/java/com/noop/ui/strain/LiveWorkoutSplitsTest.kt
android/app/src/test/java/com/noop/ui/strain/StrainA8BoundsTest.kt
android/app/src/test/java/com/noop/ui/strain/WorkoutDetailSnapshotKeyTest.kt
android/app/src/test/java/com/noop/ui/strain/WorkoutSplitMathTest.kt
android/app/src/test/java/com/noop/ui/device/DataSourcesR5CutTest.kt
android/app/src/test/java/com/noop/ui/strain/WorkoutR5RedesignGoldenTest.kt
android/app/src/main/java/com/noop/ui/biohack/DoseReminderSettings.kt
android/app/src/main/java/com/noop/widget/WidgetRevision.kt
android/app/src/main/res/drawable/ic_widget_goose.xml
android/app/src/main/res/drawable/ic_widget_taken.xml
android/app/src/main/res/drawable/ic_widget_undo.xml
android/app/src/main/res/values/strings_doses_widget.xml
android/app/src/test/java/com/noop/ui/biohack/DoseReminderAnswerTest.kt
android/app/src/test/java/com/noop/widget/DosesWidgetModelTest.kt
android/app/src/test/java/com/noop/widget/WidgetRevisionTest.kt
android/app/src/main/java/com/noop/ui/sleep/SleepPlannerRuler.kt
android/app/src/test/java/com/noop/alarm/WakeReadbackRebootTest.kt
android/app/src/test/java/com/noop/alarm/WindDownPlanTest.kt
android/app/src/test/java/com/noop/ui/device/StrapHubBatteryAndEcgTest.kt
android/app/src/test/java/com/noop/ui/sleep/SleepPlannerR5Test.kt
Tools/parity_cases/device_raw_sources.json
android/app/src/test/java/com/noop/ui/R5SpineDebtClosuresTest.kt
android/app/src/test/java/com/noop/ui/R5SpineNavigationTest.kt
android/app/src/test/java/com/noop/ui/biohack/DoseTakenUndoTest.kt
android/app/src/main/baseline-prof.txt
android/app/src/test/java/com/noop/ui/R508CertificationFixesTest.kt
android/app/src/main/res/drawable/goose_logo_mark.xml
android/app/src/test/java/com/noop/ui/strain/R514bUnifiedStrainPropertyTest.kt
android/app/src/test/java/com/noop/analytics/R514cStrainRecipeTest.kt
```

`android/app/src/test/java/com/noop/ble/SyntheticStrap.kt` (with `SyntheticStrapGattOps.kt`, the fake `GattOps` that connects it to the client) is a Kotlin re-expression, not an import, of scenarios in the simulated strap at `third_party/whoop-rs-sim/src/sim.rs` (whoop-rs commit 36e5be95e67e4f9eb78a1af062ee3fa26bdd8221, Apache-2.0; licence and NOTICE kept in `third_party/whoop-rs-sim/`). Taken from it: the xorshift64 noise (`Noise`), the resting-rate swing (`heart_rate`), and the R-R spread of +-25 ms around 60000/bpm (`realtime_hr_frame`). Taken from `docs/donor-facts.md`: F10 (CLIENT_HELLO), F15 (2A37 needs no bond), F18 (MG R-R in milliseconds).

## Manifest

Format: `<git blob sha1>  <path relative to noop-android/, identical to the donor path>`.

```manifest
720079d351b66ac09da57bd75824527d3bc8315e  ATTRIBUTION.md
0e22e11b08d88580b04393283947ef250f6efd13  DISCLAIMER.md
abb6d913f4667199ebb9e908063debc5393a0735  LICENSE
118893334446ed95f8acfa122f0c894e2d505c2b  NOTICE
22800285c12f87d3e26f092395b9547671ce47bd  Packages/MuscleMap/LICENSE
e80ed6ea0414db37023a3aacf670c93cc59e9c98  Packages/MuscleMap/Package.swift
56fe1d17bced168d7369c6b92645f1210b39a080  Packages/MuscleMap/Sources/MuscleMap/Core/PathBuilder.swift
77828e84b231cad31cd5eddca930cf249a1e9ca7  Packages/MuscleMap/Sources/MuscleMap/Core/SVGPathCommand.swift
4826c859faa8129cf08216f29b88cea1fac7c85b  Packages/MuscleMap/Sources/MuscleMap/Core/SVGPathParser.swift
fb1f33329d8cb31509b866d4cb48bdfa3d59f133  Packages/MuscleMap/Sources/MuscleMap/Data/BodyAnatomy.swift
c81432cbd9a39afda3b6fde1b5abc310ef6c92dc  Packages/MuscleMap/Sources/MuscleMap/Data/BodyPathData.swift
25249a00a1ae38dc1986f1735bad63255cd44ec2  Packages/MuscleMap/Sources/MuscleMap/Data/FemaleBackPaths.swift
684b5df445082de98771b81bbd7b43bf72cf7204  Packages/MuscleMap/Sources/MuscleMap/Data/FemaleFrontPaths.swift
327c94069d8587561c65036aea7efba0997a3242  Packages/MuscleMap/Sources/MuscleMap/Data/MaleBackPaths.swift
724db80b4e2b7b9cb83ca336d9a5d0d68a4d4a53  Packages/MuscleMap/Sources/MuscleMap/Data/MaleFrontPaths.swift
303c8aea211a98b1759ab60adb188787becbc4fb  Packages/MuscleMap/Sources/MuscleMap/Data/Muscle.swift
e525ba2d085c20b294c1cb2cf2bbac1e109da3f0  Packages/MuscleMap/Sources/MuscleMap/Data/MuscleSelection.swift
f09707f4a7e13eabe80aa0ee8d6b4f78fb674766  Packages/MuscleMap/Sources/MuscleMap/Data/MuscleSide.swift
047e8b12a995c3f98075c85ef99bc488e7cf56b9  Packages/MuscleMap/Sources/MuscleMap/Extensions/Bundle+MuscleMap.swift
1dae8b2dd4d047150610a2adfd973f153f6c7cf8  Packages/MuscleMap/Sources/MuscleMap/Extensions/Color+Extensions.swift
fadbac2f000b116c2e9f89f9a0a930bfdc7183eb  Packages/MuscleMap/Sources/MuscleMap/Heatmap/ColorInterpolation.swift
096b257dd09e06a03967d3f89a8ef1984673cb25  Packages/MuscleMap/Sources/MuscleMap/Heatmap/HeatmapColorScale.swift
a2e9f9a3bda266509360aed1f2086545fc83f30d  Packages/MuscleMap/Sources/MuscleMap/Heatmap/HeatmapConfiguration.swift
78051c6ac0412ee237e300cc2f5f01d2a2564ac1  Packages/MuscleMap/Sources/MuscleMap/Heatmap/MuscleFill.swift
aff0009619bdbede0f63f9166511d79f93cb0392  Packages/MuscleMap/Sources/MuscleMap/Heatmap/MuscleIntensity.swift
80b0d75d60daca85863e217a4a7ddb87c275b236  Packages/MuscleMap/Sources/MuscleMap/MuscleMap.docc/GettingStarted.md
37ab36dfffd25795c377d870225920ad878eac3a  Packages/MuscleMap/Sources/MuscleMap/MuscleMap.docc/HeatmapGuide.md
850f7331810951613076455b157f27b2e49b11f5  Packages/MuscleMap/Sources/MuscleMap/MuscleMap.docc/MuscleMap.md
af2a16987a573e845522fa14f37d56229db1b608  Packages/MuscleMap/Sources/MuscleMap/MuscleMap.docc/UIKitIntegration.md
5f58788de09c7bd3f32d1a4d026f79a1bbd9099b  Packages/MuscleMap/Sources/MuscleMap/Rendering/BodyRenderer.swift
1ce32167494ddf89220d66829275216a83f1f521  Packages/MuscleMap/Sources/MuscleMap/Rendering/PathCache.swift
dae4a3dad87ee6dffc5da9a067cb7561b6a4ded9  Packages/MuscleMap/Sources/MuscleMap/Resources/ar.lproj/Localizable.strings
635419572f0bd891ed9a4ba90a8f485bd05857af  Packages/MuscleMap/Sources/MuscleMap/Resources/de.lproj/Localizable.strings
e8155bdb8df539f21aba03653eb3f339f63842d8  Packages/MuscleMap/Sources/MuscleMap/Resources/en.lproj/Localizable.strings
67e8b9164ac3f4bdf1d26308298802e05e957f15  Packages/MuscleMap/Sources/MuscleMap/Resources/es.lproj/Localizable.strings
ba62cb70e7f3e5994762ed1108a3bfce8c830b3d  Packages/MuscleMap/Sources/MuscleMap/Resources/fr.lproj/Localizable.strings
07b71b5f5e3bec1a94455b6995e4ca348eb3e9f4  Packages/MuscleMap/Sources/MuscleMap/Resources/it.lproj/Localizable.strings
c5db5f9658a3358eda2727ef6012a8e4dcdab993  Packages/MuscleMap/Sources/MuscleMap/Resources/ja.lproj/Localizable.strings
e846550ef38ab21fa91716092fb44e8a088b946f  Packages/MuscleMap/Sources/MuscleMap/Resources/ko.lproj/Localizable.strings
aa0f71e656cd9e34ee1dc3722aa1e3820bd394ba  Packages/MuscleMap/Sources/MuscleMap/Resources/pl.lproj/Localizable.strings
3fc80c54935e10be9f9c3b17ab705963bdf8834e  Packages/MuscleMap/Sources/MuscleMap/Resources/pt-BR.lproj/Localizable.strings
24d250972a2c8e8255a46bca8345d672391f1ff9  Packages/MuscleMap/Sources/MuscleMap/Resources/pt-PT.lproj/Localizable.strings
ee2708749b716a7e2bb7fadd1b092ff22c3d339f  Packages/MuscleMap/Sources/MuscleMap/Resources/ru.lproj/Localizable.strings
956745e5e271e76310acbb54a08703d49a2ff97b  Packages/MuscleMap/Sources/MuscleMap/Resources/tr.lproj/Localizable.strings
fcb8e54a7298d01f581c888a2981d5dfa05d7b43  Packages/MuscleMap/Sources/MuscleMap/Resources/zh-Hans.lproj/Localizable.strings
623738743f6304007958c6279741b005309f1122  Packages/MuscleMap/Sources/MuscleMap/Resources/zh-Hant.lproj/Localizable.strings
e1379960ab09ef29b295324554c4f79c58a88c2f  Packages/MuscleMap/Sources/MuscleMap/Views/AnimatedBodyView.swift
7e469a0039ac8370f6722d9d0b29032afa827a38  Packages/MuscleMap/Sources/MuscleMap/Views/BodyAccessibilityOverlay.swift
b01d7114aa6db6262d136ac07694516061c06b61  Packages/MuscleMap/Sources/MuscleMap/Views/BodyView.swift
9866d184479e0788456253cb20ced2ce60b5cfbd  Packages/MuscleMap/Sources/MuscleMap/Views/BodyViewStyle.swift
b32c53e21ff0c6fb69c0c3f137005a39a7a878fb  Packages/MuscleMap/Sources/MuscleMap/Views/HeatmapLegendUIView.swift
5ab4cb1d1d802954b5eff003cf7ffb319f3a1147  Packages/MuscleMap/Sources/MuscleMap/Views/HeatmapLegendView.swift
514dfdad79518bd96909a6e625a3afd540a9db8e  Packages/MuscleMap/Sources/MuscleMap/Views/InteractiveBodyOverlay.swift
c7473b337b78899690f590198f157de91bb3bc91  Packages/MuscleMap/Sources/MuscleMap/Views/MuscleMapView.swift
e7c2ac74bc3c4551260514df0170ff83c8d7aca2  Packages/MuscleMap/Sources/MuscleMap/Views/MuscleTooltip.swift
9011b921a063c8365ae6042d94a5507f8e44ee72  Packages/MuscleMap/Sources/MuscleMap/Views/SelectionHistory.swift
369cde8b95998539ba395213d799cddc4d4490de  Packages/MuscleMap/Sources/MuscleMap/Views/ZoomableBodyContainer.swift
866fbb5877ab88ec42df28852f0c84d240292fe8  Packages/MuscleMap/Tests/MuscleMapTests/AccessibilityTests.swift
77f0f1d1231a06ce268a244cd2192f87ad3081fd  Packages/MuscleMap/Tests/MuscleMapTests/AnimationTests.swift
940c48f989c871067ccadaf2d99d8c968e243447  Packages/MuscleMap/Tests/MuscleMapTests/BodyPathDataTests.swift
ce7f217632e06261209f6c16f8c9ec65c673391f  Packages/MuscleMap/Tests/MuscleMapTests/BodyViewStyleTests.swift
e710a72b7e1ddb7165df7fa6ce536e5df78ca10c  Packages/MuscleMap/Tests/MuscleMapTests/HeatmapTests.swift
ddae095b311bf209bcb2c99decfba51db944cbaa  Packages/MuscleMap/Tests/MuscleMapTests/InteractiveTests.swift
11ce34152a893c913699fb6a795ce70692828545  Packages/MuscleMap/Tests/MuscleMapTests/LocalizationTests.swift
62d3bf698fe41320befb2daf849073219a479819  Packages/MuscleMap/Tests/MuscleMapTests/MuscleFillTests.swift
db1fc65d981ab492e2b442e3b218ba8c3c6f217f  Packages/MuscleMap/Tests/MuscleMapTests/MuscleTests.swift
7e2bd06bd3bfdfee10ba3390378c9cc4c426bcdc  Packages/MuscleMap/Tests/MuscleMapTests/PathBuilderTests.swift
c7729b4a20645aeb0de65f52d41efc9fb4039a3a  Packages/MuscleMap/Tests/MuscleMapTests/PathCacheTests.swift
03378bbc01fb83e68d4ea6785a6a5c07e90518cc  Packages/MuscleMap/Tests/MuscleMapTests/SVGPathParserTests.swift
69d39e472dd61ef6e851029fd57d24f25ed7dc75  Packages/MuscleMap/Tests/MuscleMapTests/SubGroupTests.swift
6499d099cb81fbbe2bffc75354921df1023fe13d  Packages/MuscleMap/Tests/MuscleMapTests/UIKitWrapperTests.swift
1e18b7faafbb8df5718f6d70de13df265be64715  Packages/NoopCoreJNI/Package.resolved
5a526c911cfc0399f80fc4d15f10e003be2fdec9  Packages/NoopCoreJNI/Package.swift
1d696574b595c10de58c29b30d35a8f4533283f8  Packages/NoopCoreJNI/Sources/CJNI/cjni.c
01add1f24f7b2a4a820f0acefe2cb915863447e2  Packages/NoopCoreJNI/Sources/CJNI/include/cjni.h
882f79b460f8e15c16d9c7963901e90ecb233bd9  Packages/NoopCoreJNI/Sources/NoopCore/AnalysisRuns.swift
fa2c2153649f6e7c1a864ec2722bb8dd0f11c31f  Packages/NoopCoreJNI/Sources/NoopCore/AndroidLocalizationShim.swift
ebb79d760b567865c5883ecbb4be8b52236731b0  Packages/NoopCoreJNI/Sources/NoopCore/Bridge.swift
dc94704045fc1a9023c281e53df0411e149ef282  Packages/NoopCoreJNI/Sources/NoopCore/CombineShim.swift
be39215faf80617949440deedf4de752ee29f41c  Packages/NoopCoreJNI/Sources/NoopCore/CoreActivity.swift
445beaa3979a197d7410b762ea6c0075edc394ca  Packages/NoopCoreJNI/Sources/NoopCore/CoreAgeLess.swift
2a684797dcd9265c436eccc4651bfc49dbe5431c  Packages/NoopCoreJNI/Sources/NoopCore/CoreAnalysis.swift
c73c07f0dcc341bc008182e69b4c3368ea2565e9  Packages/NoopCoreJNI/Sources/NoopCore/CoreBackup.swift
7c38eed8c9673f7fee04ac6004fde7953b03a0bb  Packages/NoopCoreJNI/Sources/NoopCore/CoreBody.swift
2184d0aa083fea66c1afbeedecfd0a6e2a8843df  Packages/NoopCoreJNI/Sources/NoopCore/CoreCall.swift
df27ca5d889c079c0f3a6752fe0d87bc18220445  Packages/NoopCoreJNI/Sources/NoopCore/CoreCoach.swift
4db921b8f6851fd0f93b3457d4ce25a5c83d7550  Packages/NoopCoreJNI/Sources/NoopCore/CoreCoachData.swift
754e59ba4dd52c8c8eac63683b9f2f6818347eb9  Packages/NoopCoreJNI/Sources/NoopCore/CoreCoachDrafts.swift
dc526d5d8fcf91dff61f93fccace1557a182d3a0  Packages/NoopCoreJNI/Sources/NoopCore/CoreCoachHost.swift
c3c2df568b220eed7e1aec2c4f15e0a3b76ce223  Packages/NoopCoreJNI/Sources/NoopCore/CoreCycle.swift
f11a11209cd8851552d26672323e0f4b7d87b726  Packages/NoopCoreJNI/Sources/NoopCore/CoreDefaults.swift
f45f609af77fb46e716d4c732e4666f969a2450f  Packages/NoopCoreJNI/Sources/NoopCore/CoreDemo.swift
95e48cdf16c5f56f36072dc849f2cd2752f451a3  Packages/NoopCoreJNI/Sources/NoopCore/CoreDietPlan.swift
2a804c7f00cb09a702ce087dab8664a7b0288066  Packages/NoopCoreJNI/Sources/NoopCore/CoreDonation.swift
ad5154a692cf60e553c7e3ea803bed26772b421f  Packages/NoopCoreJNI/Sources/NoopCore/CoreEcg.swift
cec39bdadf982e07dcfd36e9e784a2a88276eae9  Packages/NoopCoreJNI/Sources/NoopCore/CoreEnergyDetail.swift
f96c751ad5afae94f7a945acb65b721accd195df  Packages/NoopCoreJNI/Sources/NoopCore/CoreEnergyPlan.swift
31b169dc915083ac51afe66c666d6581cf866451  Packages/NoopCoreJNI/Sources/NoopCore/CoreExerciseMedia.swift
5a1414f2421acc4bba63054dbbc45266205dc943  Packages/NoopCoreJNI/Sources/NoopCore/CoreExerciseProvider.swift
50f187e287a953fd8497cf75ef111c2e91f8b374  Packages/NoopCoreJNI/Sources/NoopCore/CoreFood.swift
852d8539c07ab7275b8a7b74c725b596cca865e7  Packages/NoopCoreJNI/Sources/NoopCore/CoreGoalEditor.swift
acb37d071190f7c2a8aa5fe03678bd415c7a6c3f  Packages/NoopCoreJNI/Sources/NoopCore/CoreGoalEnergy.swift
f51aa1d2af50393255d2eb9aab6b16c28e27dbf1  Packages/NoopCoreJNI/Sources/NoopCore/CoreGoalNotices.swift
bbb34806130fec4e0bdb35ce7567d9e852f27b16  Packages/NoopCoreJNI/Sources/NoopCore/CoreGoalOnboarding.swift
ed4bbfd4cfce0b1b87ed34e969d85396932ca635  Packages/NoopCoreJNI/Sources/NoopCore/CoreGoalReview.swift
edd470f3b096dc5924ae122e5fddadf4ed573970  Packages/NoopCoreJNI/Sources/NoopCore/CoreGoalState.swift
8d7328f628cdfff0c1500ddd2e83a7ec08a72c2e  Packages/NoopCoreJNI/Sources/NoopCore/CoreGoals.swift
e840e340f1ffae61f7c3cbba17be868575ba5da4  Packages/NoopCoreJNI/Sources/NoopCore/CoreHevy.swift
79b65208fc0e4ef836a7956fcf1f8297d1f08c24  Packages/NoopCoreJNI/Sources/NoopCore/CoreHevyClient.swift
08740dc8d9c6c121027b643cb719cfd841c04c3d  Packages/NoopCoreJNI/Sources/NoopCore/CoreHevyRoutines.swift
688a136d0f665cd17f7f20fe35885ba99b60acd8  Packages/NoopCoreJNI/Sources/NoopCore/CoreImport.swift
0f6ae427f50f06d5d1d67d05d2ab08333ede3f1c  Packages/NoopCoreJNI/Sources/NoopCore/CoreLongTermGoals.swift
7c4649cfb07d1b7cd271a0fdf47e94ea3dddf763  Packages/NoopCoreJNI/Sources/NoopCore/CoreMath.swift
0dc4415096b26c8743f7323573c89eafb87a5b3c  Packages/NoopCoreJNI/Sources/NoopCore/CoreMetricDetail.swift
ac64175c25ead6483ee2382dbc1cc6cb1da10764  Packages/NoopCoreJNI/Sources/NoopCore/CoreMomentum.swift
88997eb5638d03b63a7b6075a881b782ed35accf  Packages/NoopCoreJNI/Sources/NoopCore/CorePlans.swift
90fa5fcc5059fa3f864ec32653f04d3dbffcd308  Packages/NoopCoreJNI/Sources/NoopCore/CorePrefs.swift
c0b01344383667d374a22d45e201dd3b8b234ca8  Packages/NoopCoreJNI/Sources/NoopCore/CoreProject.swift
c86f261b65d9bda2ad782fbfdfb0b4bf1801eb78  Packages/NoopCoreJNI/Sources/NoopCore/CoreRead.swift
af8b9fb7c322814d91d23fdacb187e6f30eebab4  Packages/NoopCoreJNI/Sources/NoopCore/CoreRhythmAge.swift
3cacc312e84dc5dbe53ceea8255df9e2a8d5d725  Packages/NoopCoreJNI/Sources/NoopCore/CoreRouteExport.swift
5ae59f809b01eca06464c3394c1757ba91722faf  Packages/NoopCoreJNI/Sources/NoopCore/CoreSleepDebt.swift
9ed79c2f7c5fa9bfa1558335ad9b99befbd37ed5  Packages/NoopCoreJNI/Sources/NoopCore/CoreSql.swift
8c39c835123829d1e01d6aef4e3b02a6e27abe9d  Packages/NoopCoreJNI/Sources/NoopCore/CoreStress.swift
07ede99480edfae3dd4de166036d091b5547298f  Packages/NoopCoreJNI/Sources/NoopCore/CoreTodayStatus.swift
7915b6e65959288fe5fbfbdc8e4be7c7ff108e6f  Packages/NoopCoreJNI/Sources/NoopCore/CoreTraining.swift
34445409a58776d8fccd0d911777cddf32a88b9a  Packages/NoopCoreJNI/Sources/NoopCore/CoreTrainingHistory.swift
b829912efbf83d375c65f91a9a6107baaa30c73c  Packages/NoopCoreJNI/Sources/NoopCore/CoreTrainingLibrary.swift
49e5e01b1d59dc98b798c312a154654aeb3988c7  Packages/NoopCoreJNI/Sources/NoopCore/CoreTrainingLoad.swift
10e4e7e73c8065b14c74d596604116ba97a8a5e1  Packages/NoopCoreJNI/Sources/NoopCore/CoreTrainingReports.swift
5868134baf73bdbf8b7036b3ae2e39895d6811df  Packages/NoopCoreJNI/Sources/NoopCore/CoreTrainingSession.swift
06f7e54e4f006ea782e8e318efeb659594e91d64  Packages/NoopCoreJNI/Sources/NoopCore/CoreUserInputs.swift
0928d6345c955c950d1532f1af40dc53bd322f60  Packages/NoopCoreJNI/Sources/NoopCore/CoreWorkoutVoice.swift
b47b2d9554809db73c5c58c8ea87423efb0eb5b4  Packages/NoopCoreJNI/Sources/NoopCore/JNIExports.swift
b35300f93e6f72187058303ef63a3d54790d874a  Packages/NoopCoreJNI/Sources/NoopCore/ShadowSession.swift
44010e1e3cd6f27bb6cbee74050da3178f35414a  Packages/NoopCoreJNI/Sources/NoopCore/Shared/AICoach+Context.swift
2690412386e8814ff73cd357db263b7e212a247a  Packages/NoopCoreJNI/Sources/NoopCore/Shared/AICoach+PlanTools.swift
8dd07d1fe86eaee092d490681dda38f426f2bbfc  Packages/NoopCoreJNI/Sources/NoopCore/Shared/AICoach.swift
f2cb63a087f1c0f1bbe6c90e53098a56f59401d5  Packages/NoopCoreJNI/Sources/NoopCore/Shared/AIProvider.swift
3828c0fcccaeef978fc1d3ac40388261e4e0ec62  Packages/NoopCoreJNI/Sources/NoopCore/Shared/ActivityStatus.swift
b33b40ebe390d44a03a82a7a3c1a936ef79f86b3  Packages/NoopCoreJNI/Sources/NoopCore/Shared/AgeLessGoalLink.swift
700677f145a43d5c59a6d31040b89a7a67019360  Packages/NoopCoreJNI/Sources/NoopCore/Shared/Anthropic.swift
db30553fb0bd3f0dc912492faa3af49485c1a5a6  Packages/NoopCoreJNI/Sources/NoopCore/Shared/AnthropicCaching.swift
8922e13b3393cee48dc37d3633b36c86d65ed241  Packages/NoopCoreJNI/Sources/NoopCore/Shared/AnthropicStreaming.swift
84828adfe1f3997ef98f09ab14449a72d6d171bd  Packages/NoopCoreJNI/Sources/NoopCore/Shared/AnthropicTools.swift
6be79984f3d4299e85ff10b765d402ef9044b376  Packages/NoopCoreJNI/Sources/NoopCore/Shared/AppLanguage.swift
e9f8eab0e1b6783040a486fccffba17018ef4496  Packages/NoopCoreJNI/Sources/NoopCore/Shared/AppleHealthImport.swift
04ba10d3dd3d00a8fa4b73fc68572c4adaf7a7d3  Packages/NoopCoreJNI/Sources/NoopCore/Shared/BaseCardStatement.swift
09b3167cb8caf38daa73d31e3463e9ce53b5a964  Packages/NoopCoreJNI/Sources/NoopCore/Shared/BodyPreparation.swift
20c546386f1b64dc46e1fe3574ce038d08fec620  Packages/NoopCoreJNI/Sources/NoopCore/Shared/CaffeineLog.swift
dc76db84fec882db157fffc2298a1e57788630e2  Packages/NoopCoreJNI/Sources/NoopCore/Shared/CardioPreparation.swift
fe2538297d5cd5b4b70b8dc630d38ef988ec37e0  Packages/NoopCoreJNI/Sources/NoopCore/Shared/CarriedRecovery.swift
2092d3a1a091348868fa8d3392d96c05bc13b47d  Packages/NoopCoreJNI/Sources/NoopCore/Shared/ChargeBand.swift
20ff479ec81d33638ed0e5b91d8fe0cfb9c3508a  Packages/NoopCoreJNI/Sources/NoopCore/Shared/CoachAppHooks.swift
639292e57f0c6d9b70dd2840e125b3abff9570d5  Packages/NoopCoreJNI/Sources/NoopCore/Shared/CoachBriefStamp.swift
e44d9a34bb146e1c586d2988c857580f34ab06b5  Packages/NoopCoreJNI/Sources/NoopCore/Shared/CoachCardContext.swift
2bed4e9a71f3d7df25e154ff696332b2d9aa76ad  Packages/NoopCoreJNI/Sources/NoopCore/Shared/CoachCardData.swift
f19e21aff080b93c54e13e9e4c71a9b9817b306e  Packages/NoopCoreJNI/Sources/NoopCore/Shared/CoachCardTool.swift
f0589c94215e392c98357631ebae4d30c877dbc4  Packages/NoopCoreJNI/Sources/NoopCore/Shared/CoachChartData.swift
9a3d18239c60e450581e9e77705010afafc9e91a  Packages/NoopCoreJNI/Sources/NoopCore/Shared/CoachChatLabels.swift
9af43e9aa6ca2554be4974e1c4741bd6793b4073  Packages/NoopCoreJNI/Sources/NoopCore/Shared/CoachCheckInWake.swift
bdf8742a85f81787c1f0c30f51b6bb0078537758  Packages/NoopCoreJNI/Sources/NoopCore/Shared/CoachDataCatalog.swift
ccb9e6e662afea4b22e407429496b9fbb2db30d3  Packages/NoopCoreJNI/Sources/NoopCore/Shared/CoachDataReading.swift
55dbca2f935f82cbb941e9ba9e4ba447af040332  Packages/NoopCoreJNI/Sources/NoopCore/Shared/CoachDietPlanTool.swift
788e1a1a791899f3639fac58e0c5b02297cfe68d  Packages/NoopCoreJNI/Sources/NoopCore/Shared/CoachFeaturePrefs.swift
5d302f586b88964bb0d33f0409e401222b3f0bed  Packages/NoopCoreJNI/Sources/NoopCore/Shared/CoachFoodEstimate.swift
cc667d4714820668209ad72655c859e476ccc21a  Packages/NoopCoreJNI/Sources/NoopCore/Shared/CoachFoodLogging.swift
203ff23b1aa6103ac3a612463f95db40637603b5  Packages/NoopCoreJNI/Sources/NoopCore/Shared/CoachGoal.swift
4071ec55809c55e8ea69ea7d7dbe3dc1f0ad7f94  Packages/NoopCoreJNI/Sources/NoopCore/Shared/CoachGoalNudgeStamps.swift
93cf5d6980cd27db86f222fef48a977285746ef4  Packages/NoopCoreJNI/Sources/NoopCore/Shared/CoachGoalSetupProposal.swift
0ef2ef8fb3b97e1f536f509f253189d1f24b2f59  Packages/NoopCoreJNI/Sources/NoopCore/Shared/CoachGoalSetupTool.swift
0aa8ac6f7bb188601280c70a48b6eb959edc0fd6  Packages/NoopCoreJNI/Sources/NoopCore/Shared/CoachHistoryBudget.swift
5523b5c7c99d61d23102dcc33ca9ff0dc92bbba9  Packages/NoopCoreJNI/Sources/NoopCore/Shared/CoachIdentityValues.swift
345f076549087deb35f5a8c336d7ff3ea12d107e  Packages/NoopCoreJNI/Sources/NoopCore/Shared/CoachJournalPatternAnalyzer.swift
ccc37a93f62523bc7fa023210031132a2d49068d  Packages/NoopCoreJNI/Sources/NoopCore/Shared/CoachLocalContextPlanner.swift
b587dcb521456cc2069941fbf487a92ed4ed4f92  Packages/NoopCoreJNI/Sources/NoopCore/Shared/CoachLocalQueryRouter.swift
60294dcc5bc57528999c40bbe3c144976263f393  Packages/NoopCoreJNI/Sources/NoopCore/Shared/CoachMemory.swift
5ee2a97e4b4a87a04f7b1b4021cbad996d0c39f0  Packages/NoopCoreJNI/Sources/NoopCore/Shared/CoachMemoryIndex.swift
c72ae8eacc9370224d64f89279bf2efaf7141eea  Packages/NoopCoreJNI/Sources/NoopCore/Shared/CoachMetricHistory.swift
ede7e31dbf5cd832d9229aba48b30dcb182262e8  Packages/NoopCoreJNI/Sources/NoopCore/Shared/CoachMuscleDose.swift
98aad5757c324929291b8f5e83d9c26886b2a6a7  Packages/NoopCoreJNI/Sources/NoopCore/Shared/CoachNapContext.swift
569c7aaa654d9ea4708ea7c85f8fcfe288fa13d3  Packages/NoopCoreJNI/Sources/NoopCore/Shared/CoachOutputBudget.swift
ef1f80e8aaa5dc68af6e6c7180462aa4ecd1c387  Packages/NoopCoreJNI/Sources/NoopCore/Shared/CoachPersona.swift
d57f9222588103f5ca5c4f615cbf6b0056401de4  Packages/NoopCoreJNI/Sources/NoopCore/Shared/CoachPlanStore.swift
26481e12bae8828f4b66d9615099e1ae8bcc1cf4  Packages/NoopCoreJNI/Sources/NoopCore/Shared/CoachPreset.swift
0081271d108a6ca3a4aa7b50c4fed40ec5cbf69c  Packages/NoopCoreJNI/Sources/NoopCore/Shared/CoachQuestionRouting.swift
a23be8c7718b7131c092e3b256e9f2b8db6804f3  Packages/NoopCoreJNI/Sources/NoopCore/Shared/CoachRecommendationAdaptation.swift
36b7df3aae6c155d6db2d0567d86ba04870a409c  Packages/NoopCoreJNI/Sources/NoopCore/Shared/CoachReplyLanguage.swift
ad2db90beab4bc54c48cd503d62c2d3718b54fab  Packages/NoopCoreJNI/Sources/NoopCore/Shared/CoachStreaming.swift
919c65bb78c5943199416fd81a3b0048c596cc84  Packages/NoopCoreJNI/Sources/NoopCore/Shared/CoachTools.swift
8789bdd8cd6ceb5d90105a48bc72c617617586e6  Packages/NoopCoreJNI/Sources/NoopCore/Shared/CoachTrainingLoad+Screen.swift
74bdc3d5249817ec47bda5d844fabaf4e14d05ad  Packages/NoopCoreJNI/Sources/NoopCore/Shared/CoachTrainingLoad.swift
10cf95a4076d1155f89a8a41ec353478572b5b60  Packages/NoopCoreJNI/Sources/NoopCore/Shared/CoachTrainingPreferences.swift
266a3f06ede61f4b0ab2ed697698341548e57665  Packages/NoopCoreJNI/Sources/NoopCore/Shared/CoachTranscriptStore.swift
06343592a4311d01a8862f0d9b61ba8d47630340  Packages/NoopCoreJNI/Sources/NoopCore/Shared/CoachUsageLog.swift
121d471de66ba93be60e6a8fe9c169ae99034405  Packages/NoopCoreJNI/Sources/NoopCore/Shared/CoachVerbosity.swift
76b9b1139635befef02e79431b3f53a8db9178d5  Packages/NoopCoreJNI/Sources/NoopCore/Shared/Custom.swift
e5e526e28044be366d0d617347cc8c6b3eb95170  Packages/NoopCoreJNI/Sources/NoopCore/Shared/CycleAwarenessPrefs.swift
08e3e22d7d9d6b847457854e1cc5fca0230f1f0a  Packages/NoopCoreJNI/Sources/NoopCore/Shared/CycleReading.swift
fd9c146a2c90d52133b934b635e27110640059bf  Packages/NoopCoreJNI/Sources/NoopCore/Shared/DailyGoalSlot.swift
40fd63eebe5574a2a40bc62f64ea7aa39bd64f04  Packages/NoopCoreJNI/Sources/NoopCore/Shared/DaytimeStressMode.swift
e02ca74fb55fdc89e0f4b8e94378a8689caa66a7  Packages/NoopCoreJNI/Sources/NoopCore/Shared/DietTrainingPlan.swift
4b740593c04b228d76bf45cbbe7d8d3451f21cf2  Packages/NoopCoreJNI/Sources/NoopCore/Shared/DoseJournal.swift
baa8826650cb49fc7cb766ed67194459ecf9f501  Packages/NoopCoreJNI/Sources/NoopCore/Shared/DriverUsualRange.swift
e2c92cd44335675fd67a73dab785dfeffd65e8d2  Packages/NoopCoreJNI/Sources/NoopCore/Shared/EnergyUsualDay.swift
0aa4ed525a222f026426c68e6288c7bc87c73103  Packages/NoopCoreJNI/Sources/NoopCore/Shared/ExerciseMuscleGroup.swift
9fb424e68d50ac6384f1e826dc5ac2ba5bcbbf7b  Packages/NoopCoreJNI/Sources/NoopCore/Shared/ForgeCoachNotes.swift
2eb0f094cf6253e645092376671686cadbc967f7  Packages/NoopCoreJNI/Sources/NoopCore/Shared/ForgeNoteFigures.swift
9e5bc2827d101a64c9e5949c33e89c21f3d82538  Packages/NoopCoreJNI/Sources/NoopCore/Shared/ForgeTimeline.swift
376e9d959350db88dd7055c271c6bfaee8d18f3c  Packages/NoopCoreJNI/Sources/NoopCore/Shared/Gemini.swift
533152719e53701b2addba623b1d12b284a16c37  Packages/NoopCoreJNI/Sources/NoopCore/Shared/GeminiTools.swift
3a8dca011b94e560617ea4a201adc6f4287e0105  Packages/NoopCoreJNI/Sources/NoopCore/Shared/GoalActionDisplay.swift
c8e1e0e60e0b432d7e20e68b1e64f47069af4d09  Packages/NoopCoreJNI/Sources/NoopCore/Shared/GoalActions.swift
e9f379c10d6411b3bf071684e307093c779174b4  Packages/NoopCoreJNI/Sources/NoopCore/Shared/GoalBackupBundle.swift
5d8c6a78f121bf6fdb031f30cbfd1687dabea119  Packages/NoopCoreJNI/Sources/NoopCore/Shared/GoalCatalog.swift
ed128ca15d7fcd9c4204c17d434e4007cadf8b62  Packages/NoopCoreJNI/Sources/NoopCore/Shared/GoalConflictRules.swift
5f2f4c9e4356ba869a6a1c118e8627a7e5a0a0d1  Packages/NoopCoreJNI/Sources/NoopCore/Shared/GoalConflicts.swift
ef75b7464e6f4a7fe041f554413220435c51fe3c  Packages/NoopCoreJNI/Sources/NoopCore/Shared/GoalContext.swift
c653de458cdb527c29ef1984557ac36d977b3767  Packages/NoopCoreJNI/Sources/NoopCore/Shared/GoalContextLines.swift
4a4cefc7e23817e08ac59c5f2939e6e5417ed074  Packages/NoopCoreJNI/Sources/NoopCore/Shared/GoalDeadline.swift
a107a815b149551fa6a1ca841c2f3d95cd54b4c4  Packages/NoopCoreJNI/Sources/NoopCore/Shared/GoalEventPlan.swift
6cd0b75b0457c1ac07a927d6049aba41dba062df  Packages/NoopCoreJNI/Sources/NoopCore/Shared/GoalFeasibility.swift
7d43f5e5b114619455e82b12da2c6f3c1e88dc5c  Packages/NoopCoreJNI/Sources/NoopCore/Shared/GoalFormat.swift
9b148e0bfef8ef72441a1e4d991e81341191bc03  Packages/NoopCoreJNI/Sources/NoopCore/Shared/GoalInputLoader.swift
9a64bce8824829c267bd77366b138b036d6d082c  Packages/NoopCoreJNI/Sources/NoopCore/Shared/GoalJourney.swift
70cb452d13398a7a382a2e8b372450e0991a44d3  Packages/NoopCoreJNI/Sources/NoopCore/Shared/GoalLevelReader.swift
836e1e9667ea93392ce40896c4493a53667b2c8a  Packages/NoopCoreJNI/Sources/NoopCore/Shared/GoalMaintenanceMomentum.swift
5f2c82a9709bb44a971ca14c267642e234f05add  Packages/NoopCoreJNI/Sources/NoopCore/Shared/GoalMeasureSpec.swift
3bffe56f71bd1c3d2ce45248332d8654f298df0e  Packages/NoopCoreJNI/Sources/NoopCore/Shared/GoalMeasurement.swift
0763b099cbc754f565af890bd20f000075892e71  Packages/NoopCoreJNI/Sources/NoopCore/Shared/GoalMeasurements.swift
c177b615365fb36476624d31a008260d3cab6553  Packages/NoopCoreJNI/Sources/NoopCore/Shared/GoalMissedQuestions.swift
03124d4ebca20e53e3a8a06031effa342e9c3405  Packages/NoopCoreJNI/Sources/NoopCore/Shared/GoalMotivationModel.swift
b5613a662b704c4b7886048c22a8ccfd0403ddd5  Packages/NoopCoreJNI/Sources/NoopCore/Shared/GoalOnboardingDraft.swift
6a6612ba5ca77dd6900b0188f02b069bc690b518  Packages/NoopCoreJNI/Sources/NoopCore/Shared/GoalPreferenceStorage.swift
dfec926b9a6481543f0f16800c6d2e498248cc64  Packages/NoopCoreJNI/Sources/NoopCore/Shared/GoalSafetyGate.swift
851ce8770faac46b89bf557eacf74bcacfc6f05a  Packages/NoopCoreJNI/Sources/NoopCore/Shared/GoalSpotlight.swift
f68cff540b51956bcee4a4e75c94d61ddccce37f  Packages/NoopCoreJNI/Sources/NoopCore/Shared/GoalTrackingEngine.swift
7199845ef7e6dff043cc6e1cfda3865e2a6a8f16  Packages/NoopCoreJNI/Sources/NoopCore/Shared/GoalTrackingModel.swift
c231b864a5cee2db3ccdc719c7d58bc6e72e4f11  Packages/NoopCoreJNI/Sources/NoopCore/Shared/GoalVolumeGate.swift
b744da223e3806c4dd6fb30fc32e71980f615caa  Packages/NoopCoreJNI/Sources/NoopCore/Shared/HealthspanSnapshot.swift
3f5d07a4c46f904235cf4f7e4c19b6d007ba2e73  Packages/NoopCoreJNI/Sources/NoopCore/Shared/HevyAPIClient.swift
f50db0921b170c694819f6540daf3398755f0e00  Packages/NoopCoreJNI/Sources/NoopCore/Shared/HevyCredentials.swift
482315e9e228674f080874674ad17ee223acad15  Packages/NoopCoreJNI/Sources/NoopCore/Shared/HevyError.swift
ee56ab0072def3112bfb4b0f2478b0db21b9dc1d  Packages/NoopCoreJNI/Sources/NoopCore/Shared/HevyFormat.swift
16d2b19cc10eb45f4b5f70069f7ed7e8f3938ac0  Packages/NoopCoreJNI/Sources/NoopCore/Shared/HevyRoutineDraft.swift
05f8f0a66e6e908941285d3f3fb9a6f7ebd41c67  Packages/NoopCoreJNI/Sources/NoopCore/Shared/HevyRoutineProposal.swift
8e690ef29d647ad5fe1d353aca1118f1d6e3fb87  Packages/NoopCoreJNI/Sources/NoopCore/Shared/HevyRoutineTool.swift
7ff8afc51b531988b43a9210f9f3a51d1c6c10eb  Packages/NoopCoreJNI/Sources/NoopCore/Shared/HevyRoutineWriter.swift
a13f78e0fb5d663be33e41d62be6d2216054177a  Packages/NoopCoreJNI/Sources/NoopCore/Shared/HevyWorkoutProposal.swift
e4cc286f5e9d9598932e92da167ba5dd927f960a  Packages/NoopCoreJNI/Sources/NoopCore/Shared/HevyWorkoutTool.swift
5685c198e61bf0bbd3b178dcc05f9d6e0e01c805  Packages/NoopCoreJNI/Sources/NoopCore/Shared/HevyWorkoutWriter.swift
08a387947adfd90b495c044d6b6be026e3ef692d  Packages/NoopCoreJNI/Sources/NoopCore/Shared/JournalCatalog.swift
5d0a26949b108ed8470e1423242e63f585da1be5  Packages/NoopCoreJNI/Sources/NoopCore/Shared/JourneyExplain.swift
4193d259e4cd26fcd90831737e61dce43d14ffa1  Packages/NoopCoreJNI/Sources/NoopCore/Shared/LabBookFormat.swift
70c8dd1af0ae4733a6b1018cee8e972057fab73e  Packages/NoopCoreJNI/Sources/NoopCore/Shared/LiftFormat.swift
eeed43177e35b04a3fdf8e457f24b7e48aff5656  Packages/NoopCoreJNI/Sources/NoopCore/Shared/LiftMuscleNames.swift
b48e925a148905e4587db5db1afb0e07fbb5b71a  Packages/NoopCoreJNI/Sources/NoopCore/Shared/LiftSessionEngine.swift
dc9760568b719e276f2ff3a9088aa653e3b3a46c  Packages/NoopCoreJNI/Sources/NoopCore/Shared/LiftSessionPersistence.swift
e5e8e56ce3f337bd3e746635d0c1b412af9ff4d7  Packages/NoopCoreJNI/Sources/NoopCore/Shared/LiveEffortScore.swift
3c741df466ba17e59cd0c54c13901077dc99c414  Packages/NoopCoreJNI/Sources/NoopCore/Shared/LocalizedCatalogValue.swift
f895c90ab4fd4204990d501f02eb81b75d184a09  Packages/NoopCoreJNI/Sources/NoopCore/Shared/LongTermGoalCoach.swift
94789e1d03e94b9bfa40a5b7cfaffc2a3ff940ea  Packages/NoopCoreJNI/Sources/NoopCore/Shared/LongTermGoalContent.swift
aac0c218856f8764613c8e2e5325bc4028cb7c7a  Packages/NoopCoreJNI/Sources/NoopCore/Shared/LongTermGoalDraft.swift
8e04e66ce727802e7221883ad74d88f7364357e7  Packages/NoopCoreJNI/Sources/NoopCore/Shared/LongTermGoalReader.swift
6e6e4a9c01b65fb237d1f8c0c001b54de3d4c6a6  Packages/NoopCoreJNI/Sources/NoopCore/Shared/MeasureTileReading.swift
ca97990eeaa847564e24b879734c3de66bd76d3e  Packages/NoopCoreJNI/Sources/NoopCore/Shared/MemoryMaintainer.swift
44657d1a99fe739093602e07b31d2e117a924eb4  Packages/NoopCoreJNI/Sources/NoopCore/Shared/MetricCatalog.swift
c770ac1df6bfb7256c913e75f04b67547f7dcfac  Packages/NoopCoreJNI/Sources/NoopCore/Shared/MetricDetailInsights.swift
57ea390cb96b9bd78584764f6a5c5d11745aa170  Packages/NoopCoreJNI/Sources/NoopCore/Shared/MilestoneLedger.swift
ff43822751c6e964c2a17efa4c196cc3246957b1  Packages/NoopCoreJNI/Sources/NoopCore/Shared/MomentumBuilder.swift
1c819e10f1ba7dffbdcc186d141e03df9b582bdf  Packages/NoopCoreJNI/Sources/NoopCore/Shared/MomentumCopy.swift
5c01f2175cae8ca40e3aa90cd35d022fce9a4b9b  Packages/NoopCoreJNI/Sources/NoopCore/Shared/MomentumResolver.swift
5e05db62dcfaa98fbddcc23fa4f706fca78df6bd  Packages/NoopCoreJNI/Sources/NoopCore/Shared/MoodStoreValues.swift
bab525fe32a573eaa10e6d63f6e0af63984b607c  Packages/NoopCoreJNI/Sources/NoopCore/Shared/MorningSuggestionState.swift
dd19db3adf2ccdef412c844c01b962b553cac9f8  Packages/NoopCoreJNI/Sources/NoopCore/Shared/MuscleAnalyticsSnapshot.swift
b2718ef5ee5a570b8ebeba645a0167dc6aa58dba  Packages/NoopCoreJNI/Sources/NoopCore/Shared/OpenAI.swift
ca2024bacd4ff03ab749fc195a878a856e305158  Packages/NoopCoreJNI/Sources/NoopCore/Shared/OpenAICompatibleStreaming.swift
ef1c56437fe20dcf6659c5ba2cb605f053f8511e  Packages/NoopCoreJNI/Sources/NoopCore/Shared/OpenAICompatibleTools.swift
0ae3b8c83028895aa0422ced73d7fa3243b00c04  Packages/NoopCoreJNI/Sources/NoopCore/Shared/OpenRouter.swift
da2e970979f77b4467b5f2c9810a53243ae91ea1  Packages/NoopCoreJNI/Sources/NoopCore/Shared/PeriodGoal.swift
d265ce14027095aff8872bc13c6881bc4b476dc8  Packages/NoopCoreJNI/Sources/NoopCore/Shared/PeriodGoalMaintenance.swift
f56fbecd3cb9ab14999945e884df1dec70797838  Packages/NoopCoreJNI/Sources/NoopCore/Shared/PeriodGoalTracker.swift
315c6bed3ae0632ed3cbf962e83c37d7101383d0  Packages/NoopCoreJNI/Sources/NoopCore/Shared/PlanConsequence.swift
ecf08443319c2bb0ef240ab9b197bd9000c46ba1  Packages/NoopCoreJNI/Sources/NoopCore/Shared/PlanProposal.swift
f14c1c9e580a4a22203de6f435bb1ca66d070a4b  Packages/NoopCoreJNI/Sources/NoopCore/Shared/PlanTodaySelection.swift
2bd5d56d5821f3b0612c57e17b2b3d95fd7266c7  Packages/NoopCoreJNI/Sources/NoopCore/Shared/PlanWorkoutMatcher.swift
507a4b2e5eb22bfd11e0c4352a0f474ff70692af  Packages/NoopCoreJNI/Sources/NoopCore/Shared/PlanWorkoutReference.swift
8cddba4d8726c7f42e8e96a7d9afd2a1bb7566f1  Packages/NoopCoreJNI/Sources/NoopCore/Shared/PreservedJSON.swift
3f3e8c88a43b783ca64006cf5c1c43a0ec13d348  Packages/NoopCoreJNI/Sources/NoopCore/Shared/ProactiveCoach.swift
83fb50bb35b516d2c08af0ab90f80d1c9861bc1a  Packages/NoopCoreJNI/Sources/NoopCore/Shared/ResolvedStrengthHistory.swift
5dad0c9bb33c9795279559875abdff05387f1a68  Packages/NoopCoreJNI/Sources/NoopCore/Shared/RhythmAgeSnapshot.swift
75b0b5d8bc1cba6d30fdc9fb99cdd120f66c2021  Packages/NoopCoreJNI/Sources/NoopCore/Shared/SecretVault.swift
bed3b240c3f840c67111d9c431c6f333c75eaa93  Packages/NoopCoreJNI/Sources/NoopCore/Shared/SessionRPEEntry.swift
7f1aef347376ea759f83802d6e949f3f952f79e5  Packages/NoopCoreJNI/Sources/NoopCore/Shared/SkinTempBackfillWalker.swift
460aa47538cdc7a2dfd307e9071ec0e05d92eb9b  Packages/NoopCoreJNI/Sources/NoopCore/Shared/StrengthDetails.swift
837951e5300d6fa2e910a30313c21a4ed66d9d76  Packages/NoopCoreJNI/Sources/NoopCore/Shared/StrengthDraftBuilder.swift
df11cda5a122bdc987608025fd5d8a64ec5b83d0  Packages/NoopCoreJNI/Sources/NoopCore/Shared/StrengthPlanGate.swift
ad7b985d2c4b9533e0ee4cf1b0b6188961727d33  Packages/NoopCoreJNI/Sources/NoopCore/Shared/StrengthPreparation.swift
a7a9f5c619240dd2a3ccedf52b27afee7e7c4590  Packages/NoopCoreJNI/Sources/NoopCore/Shared/StrengthSessionHighlights.swift
a0e0710dab1d6e568db09cd73d85dd77d97cab42  Packages/NoopCoreJNI/Sources/NoopCore/Shared/StrengthWeeklyVolume.swift
a44df33564ce77202780b13113dbdfba0c488735  Packages/NoopCoreJNI/Sources/NoopCore/Shared/TolerantStoredList.swift
b091c0da9214a15b84f794703b7964c453896043  Packages/NoopCoreJNI/Sources/NoopCore/Shared/ToolConsent.swift
a38b22d5bc3ccaee82102489a3d28137c164a117  Packages/NoopCoreJNI/Sources/NoopCore/Shared/TrainingActivityDay.swift
d9e8fb681a3acc279f1004954d8558d761622f4e  Packages/NoopCoreJNI/Sources/NoopCore/Shared/TrainingDisplayNames.swift
ea31b38d3d0e939701f9ab6884d7b6d177b890ad  Packages/NoopCoreJNI/Sources/NoopCore/Shared/TrainingHistoryPreparation.swift
2a3b9dd94cbad4fa0d85059b73097f82fa62f911  Packages/NoopCoreJNI/Sources/NoopCore/Shared/TrainingLibraryPreparation.swift
31fbbaad245cc757f2ffa0d41c0b88b766679c06  Packages/NoopCoreJNI/Sources/NoopCore/Shared/TrainingLoadLanes.swift
f73bd0d9a2bd288e494e5b82f57b338563c3a9f6  Packages/NoopCoreJNI/Sources/NoopCore/Shared/TrainingLoadPreparation.swift
906aa01599240abe5cd31e2ebaf0a826c215ddd9  Packages/NoopCoreJNI/Sources/NoopCore/Shared/TrainingPerformanceHistory.swift
8e224d057338661dd2a4bedb0abb1fcf15c95783  Packages/NoopCoreJNI/Sources/NoopCore/Shared/TrainingPreferences.swift
649213a54f5e429233b45938bcef36a42d63e6b9  Packages/NoopCoreJNI/Sources/NoopCore/Shared/TrendsReportData.swift
b8ff45c6d749065d364a45468072430f628fbf6a  Packages/NoopCoreJNI/Sources/NoopCore/Shared/Units.swift
4fee9d6d333c8c049a96271c9ea2a802b41cb5bb  Packages/NoopCoreJNI/Sources/NoopCore/Shared/WearableImporter.swift
2c3d38c4ebb1b3c21431fa7024be1377a691f5ed  Packages/NoopCoreJNI/Sources/NoopCore/Shared/WhoopImporter.swift
6c2e1aaa5fe78f8220c028f291d9ac08c25353c9  Packages/NoopCoreJNI/Sources/NoopCore/Shared/WorkoutEnergyDisplay.swift
62eb13f81565b4096077aa61399f11489b96cb9f  Packages/NoopCoreJNI/Sources/NoopCore/Shared/WorkoutSourceDisplay.swift
e87a2b59e3d12c18098b7114ca4340810f35f91b  Packages/NoopCoreJNI/Sources/NoopCore/Shared/WorkoutZones.swift
2f1cd382ba364dc4d11a6c8f9d45ff0c444520ac  Packages/NoopCoreJNI/Sources/NoopCore/Shared/XiaomiImporter.swift
db524c331655714c7ddb20cb0abff47f3dde3699  Packages/NoopCoreJNI/Tests/NoopCoreTests/BackupFixtureTests.swift
2aa544746366fc784eea2d37f0c9e40a135ca9dd  Packages/NoopCoreJNI/Tests/NoopCoreTests/BridgeTests.swift
44963dd817db5588944ac13e60e5d40c3e0ad174  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoachGoalLifecycleTests.swift
80645e2f1c4b0b8b486ffa1cdc9722a2ceace6f9  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoachGoalMilestoneRouteTests.swift
25a2e5958dad4bb057651c4c93620aa3510457bf  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoachGoalTests.swift
993a1a42a5e3853d7af40da10e00cebd180d4883  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreAgeLessTests.swift
224424a7f3e964d7b42186458fbd2451a5bbedbb  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreBackupTests.swift
d4a79d21f776283de0812e22041943bbffe030ca  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreBodyTests.swift
14330a6020ea8465addd476a6b0fff8576fcf161  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreCoachDataTests.swift
8cca7b2a1661fbfd0099ba1b6173cb0cfc42885a  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreCycleTests.swift
05af59f068b789b35a15b981597793534b133f5c  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreDeviceDataTests.swift
3b6934ab35f7c3ce2adecf404a3be6ca4f3d9bf9  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreDietAdviceTests.swift
5148c6423276e90d10dd032bfd497114d7714ae0  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreDietProgressTests.swift
f483c1ba6db3b4425a3323edba18f9d9a57b7d53  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreEcgTests.swift
73dc6498615d24bb1c21a4e723e7070e9f5aa461  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreEnergyDetailTests.swift
55603e2369d5350fef1e4e01669eff5d9c6ebd39  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreEnergyPlanTests.swift
440c88ade8623ac6447616dc0e144975aede0fc6  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreExerciseMediaTests.swift
28e23b1af6266b0581f98844df86750313bd658e  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreExerciseProviderTests.swift
fa9653a6f3cc9cb0810a1c3c618a3216c89143fd  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreFirstRunTests.swift
9f0807b60e6a1aa08642481467da89bdcc6e7466  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreGoalBackupTests.swift
d0e04fcca79c3558c31f3238125a62e5662cb45b  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreGoalEditorTests.swift
dc7bdad9d03db91a7aa564eab57f732ab8cbe905  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreGoalEnergyTests.swift
af76a6282423fa7d10908c0486ba34bc94c798d1  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreGoalHabitsTests.swift
953a184a23d5eecec918bcca356cbb45818f36be  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreGoalNoticesTests.swift
1a69b4de815af3bb40e89606fa6624db1c2fc265  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreGoalReadLanesTests.swift
70e88e66a3e655a0a094c8a5e7f69de8930d8196  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreGoalStateTests.swift
ecc533299955cb86f7e94c86023bfc5c899949fb  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreGoalsTests.swift
94029d0d24805e95fe1b1fed77909124137d5e16  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreHevyTests.swift
8d56d10086c5359dda03ee7a418a1ea1eee72aba  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreInputLanesTests.swift
b09edf3c7bcfec68439110b64c72d6a1356406ec  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreLiftingImportTests.swift
d86ef0b54847eb42c80e80f83c9f2f7cad87c1bb  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreLiveEffortTests.swift
5ae0c83e0665456cfdcce36c28f938d13f7e4451  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreLocalizationTests.swift
8639da459cda27a16f66b20ed4868fc795683929  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreLongTermGoalsTests.swift
df1646161b027fbf410254b6a43c416fad73d09b  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreMomentumTests.swift
4ec608d11ce984bf6a494920707ad64cbfd1149b  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreMuscleGroupTests.swift
46571f3e146351393020709ecdeccd7db737be5f  Packages/NoopCoreJNI/Tests/NoopCoreTests/CorePlanTests.swift
b5f3107239a97684d334f2f0210412b09b964baf  Packages/NoopCoreJNI/Tests/NoopCoreTests/CorePrefsTests.swift
98f54732b469123a0f64d1d4853743e80a80f248  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreReadTests.swift
25720d6a1df882af8d18431d531a6e5281d329ef  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreSkinTempBackfillTests.swift
5e23f64555f29553bd7150162bc5ac9ef7f20c73  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreSleepDebtTests.swift
a7c43ccf09270ca114ed72368d4aa4c25e5960b8  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreStrapChoiceTests.swift
444e89d171ecd8fca8580f3f9fb39ec50da1d23c  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreStressTests.swift
756f24a318e3421e7a52ea56d138163d7bd97195  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreTodayStatusTests.swift
31881ee7bb25ffc573dabacd80a73ea204385fdd  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreTrainingHistoryTests.swift
8715eabadb5cb24fb78688596b7acca3d62398f0  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreTrainingLibraryTests.swift
b4d4bb2e2471b3658bd529c071f0a46174887d4f  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreTrainingPairTests.swift
d2ec84905b17473270bafaeca49cd46a112e72c7  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreTrainingReportsTests.swift
4b67736002d5062dbe9bd651281ce64133a11a48  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreTrainingSessionTests.swift
dfb28f146a1b7f29396154e6ca3c6246519877b3  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreTrainingTests.swift
e331515eb6a52b598a648a1ae01e0aaef0c423e1  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreUserInputsTests.swift
4c9078bbecc262c70a058711de02b09c1526225a  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreWhoopMergeTests.swift
c36bdbd952cf9e108945a2220cf9077db6a6f6ec  Packages/NoopCoreJNI/Tests/NoopCoreTests/CoreWorkoutFinishTests.swift
e2cdffa2dd9fa69ba6f3bf7ce2e7cd5ae86314df  Packages/NoopCoreJNI/Tests/NoopCoreTests/DriverUsualRangeTests.swift
f1c72882d403d9371012f6320f1d2e72b60e193c  Packages/NoopCoreJNI/Tests/NoopCoreTests/EnergyUsualDayTests.swift
e0a552ef59c989614f76196525ffdad17b9c1a47  Packages/NoopCoreJNI/Tests/NoopCoreTests/Fixtures/android-v1.noopbak
395b1914361ad8f685fbfa1704d4ef0cd759b297  Packages/NoopCoreJNI/Tests/NoopCoreTests/Fixtures/apple-v1.noopbak
d8cab7ca28175bb298cb6a1aec60c82cfb230b45  Packages/NoopCoreJNI/Tests/NoopCoreTests/GoalActionsTests.swift
c1c937754fb5e31d62957e9963e36d87f6816808  Packages/NoopCoreJNI/Tests/NoopCoreTests/GoalCatalogModelTests.swift
a7b454de49d1f178866c0d2991346f8b48890588  Packages/NoopCoreJNI/Tests/NoopCoreTests/GoalMeasurementsTests.swift
9e8e20c668e1bf819a163a4f685f35c2a5ad1c4d  Packages/NoopCoreJNI/Tests/NoopCoreTests/GoalPreferenceImageTests.swift
19b0920431d2cb06e1400ecd66bc3d6c9953a5a2  Packages/NoopCoreJNI/Tests/NoopCoreTests/GoalSafetyGateTests.swift
562a6926caeaee7c9ae9c5d6138a0924a57d8fe5  Packages/NoopCoreJNI/Tests/NoopCoreTests/GoalTrackingEngineTests.swift
b6a66bc1f82edf4d54a542e450432c77275eec61  Packages/NoopCoreJNI/Tests/NoopCoreTests/GoalTrackingModelTests.swift
00e3e81e0cf8d7caf7d3cb36b7489a4cf677b3b5  Packages/NoopCoreJNI/Tests/NoopCoreTests/GoalVolumeGateTests.swift
6f281dc354df655a2a39419cd5ee31bd1e0a6728  Packages/NoopCoreJNI/Tests/NoopCoreTests/HardSetsGoalTests.swift
af6f9ee615b10626dbea341e85aa66a84c9f6b53  Packages/NoopCoreJNI/Tests/NoopCoreTests/HealthConnectWorkoutFillTests.swift
c584add035e0fe5814b4d81b7a6a8f7ff364bfd7  Packages/NoopCoreJNI/Tests/NoopCoreTests/LoadedHevyImportTests.swift
6ca3f2b4f72e75d2a0fa4f658492a5758c972bb3  Packages/NoopCoreJNI/Tests/NoopCoreTests/LongTermGoalReaderTests.swift
50a1fd828e5334a56c737bbb0f6a74aade46f566  Packages/NoopCoreJNI/Tests/NoopCoreTests/MeasureTileReadingTests.swift
796874290e5e4548ee35a64de2933e188e6a3b76  Packages/NoopCoreJNI/Tests/NoopCoreTests/MetricDetailInsightsTests.swift
229403b95f0b78ddb84ba36e2878777d58fe1f0b  Packages/NoopCoreJNI/Tests/NoopCoreTests/PeriodGoalTests.swift
e662bd957ef32ed307850e495602c9e139d23999  Packages/NoopCoreJNI/Tests/NoopCoreTests/RealDataLabPassTests.swift
2853bd03473e3470059a9a8817b8efdf261db12b  Packages/NoopCoreJNI/Tests/NoopCoreTests/ShadowSessionTests.swift
a93aeb9864de3bf160ef44927c8d486bf26d7edf  Packages/NoopCoreJNI/Tests/NoopCoreTests/StrengthWeeklyVolumeTests.swift
fd559f8d7ebcc3b6fe4c77adf6ff47690b9ba2ac  Packages/NoopLocalAccess/Package.resolved
1684c1d02c6abdaf676df54d0c61a8668b7e31e4  Packages/NoopLocalAccess/Package.swift
82fef2efc70f8832c47e0e83fc03a7f7329d3204  Packages/NoopLocalAccess/README.md
dd4cdc32cd6ba97c0ae3a09f50c1dd467c7236c7  Packages/NoopLocalAccess/Sources/NoopLocalAccessCore/CLIQuery.swift
70f5e9ebb35d256391ff6d05624e3b7320111682  Packages/NoopLocalAccess/Sources/NoopLocalAccessCore/JSONValue.swift
f569e51039b761ee90d1b53fbd6df9c4f6b6f327  Packages/NoopLocalAccess/Sources/NoopLocalAccessCore/LocalAccessCore.swift
32bd04a42e1fae064c4d4cd6d96e483e6016661e  Packages/NoopLocalAccess/Sources/NoopLocalAccessCore/MCPServer.swift
27db7d8c35d80b850f1bb1a5f8a7e17e6bde96e6  Packages/NoopLocalAccess/Sources/NoopLocalAccessCore/ToolDispatcher.swift
24c4cec6daab3a484e9fffd71310a0a699e4976d  Packages/NoopLocalAccess/Sources/noop-local-access/main.swift
8483d56e17b0ef13b0d5cb4e55e67d4b0ae9077e  Packages/NoopLocalAccess/Tests/NoopLocalAccessCoreTests/CLIQueryTests.swift
2d3fff6b87bc2a64659a7c2c1481cdde4bc43356  Packages/NoopLocalAccess/Tests/NoopLocalAccessCoreTests/DatabasePathResolverTests.swift
cfb0d9d14a920d2728ef2f30cdbab43086b4e547  Packages/NoopLocalAccess/Tests/NoopLocalAccessCoreTests/MCPServerTests.swift
eb0984b6eb6d18f3d29183e9be140525476c531d  Packages/NoopLocalAccess/Tests/NoopLocalAccessCoreTests/ReadonlyNoopStoreTests.swift
c87602d081e89f073c155dde2a4ed69bd5d93e6e  Packages/NoopLocalAccess/Tests/NoopLocalAccessCoreTests/TemporaryDatabase.swift
e4468f24e455a737b6a84c0f0d32291b44213b24  Packages/OuraProtocol/Package.swift
7d3c9153c7a079880eb0fe3332edc4c788f94374  Packages/OuraProtocol/Sources/OuraProtocol/ActivityEstimate.swift
8cc51f9723a897ef73b9cced89f96593dc008a90  Packages/OuraProtocol/Sources/OuraProtocol/Auth.swift
cc5249c66354c0b0f6c2ad58f32e768aaff1ed1c  Packages/OuraProtocol/Sources/OuraProtocol/Commands.swift
b8ed4a8e4535c129713297f0a18df20a86722b85  Packages/OuraProtocol/Sources/OuraProtocol/Decoders.swift
9e5e171284bababbaeb763606edf0245c7ca61b2  Packages/OuraProtocol/Sources/OuraProtocol/EventTags.swift
f4f3e58dd17fa2c09713ea3fbdb08be782ce86c6  Packages/OuraProtocol/Sources/OuraProtocol/Framing.swift
38bdb14f53a023972d79868fdcb7cc03951e7e13  Packages/OuraProtocol/Sources/OuraProtocol/HypnogramAssembler.swift
963673ad53ab70864a651b91c8b116001d6511ea  Packages/OuraProtocol/Sources/OuraProtocol/OuraAuthWatchdog.swift
9636c2b71e613a6513c05269aaa630eb17bb3219  Packages/OuraProtocol/Sources/OuraProtocol/OuraDriver.swift
b3d39ae9e64a299be936fe58df331758c242522a  Packages/OuraProtocol/Sources/OuraProtocol/OuraEvents.swift
4ef94eca7e73f06ea222cab571caa8c69f137297  Packages/OuraProtocol/Sources/OuraProtocol/OuraGatt.swift
6853c878f2bcaeadf5958f893fdabdee88c14461  Packages/OuraProtocol/Sources/OuraProtocol/OuraHistoryDrain.swift
0dda05d8b9a76990fecf4d4799da5eaa26743d1d  Packages/OuraProtocol/Sources/OuraProtocol/OuraIbiHr.swift
f47f3737431211298f016ea492f11d3a2ea697dd  Packages/OuraProtocol/Sources/OuraProtocol/OuraWear.swift
fd0c09b164ac6ecea290d511f1695af6e469fbee  Packages/OuraProtocol/Sources/OuraProtocol/RingGen.swift
0f30c8e353f2247ab5979225547e6094db9d86bd  Packages/OuraProtocol/Sources/OuraProtocol/UserInfo.swift
b795d65343fceda1e2029be00ff7de527d5149b2  Packages/OuraProtocol/Sources/oura-decode/main.swift
67be5e9a04ad9b5cdf075386939ac050f43e803a  Packages/OuraProtocol/Tests/OuraProtocolTests/ActivityEstimateTests.swift
0cbb4ceee5cad5ac8606ee51a2b3b2a7d4ea2afe  Packages/OuraProtocol/Tests/OuraProtocolTests/AuthTests.swift
0f15a073533d1b1de0a0129461d94af43a77dcf3  Packages/OuraProtocol/Tests/OuraProtocolTests/DecoderGoldenTests.swift
a57f14a484ae09e9daefcdcdfaa8b0f878ae8ee0  Packages/OuraProtocol/Tests/OuraProtocolTests/FramingTests.swift
b8f178a7112a87dda3c840517e306e439574b381  Packages/OuraProtocol/Tests/OuraProtocolTests/HypnogramAssemblerTests.swift
0709d566c62e7fa48de95f1ee4f8bbc59df185fb  Packages/OuraProtocol/Tests/OuraProtocolTests/IbiChannelTests.swift
0d98e8272e38486a0f7e7810d8dc874329122d0e  Packages/OuraProtocol/Tests/OuraProtocolTests/OuraAuthWatchdogTests.swift
5f4628e12e6b202197ef4dcbf5887399a203017e  Packages/OuraProtocol/Tests/OuraProtocolTests/OuraDriverTests.swift
fdc91bd0de4181c7a2bc6015a59044f413b64cff  Packages/OuraProtocol/Tests/OuraProtocolTests/OuraFeatureModeWriteTests.swift
4a0e4d9c419820769f1fd32be237b85268e2cc40  Packages/OuraProtocol/Tests/OuraProtocolTests/OuraFeatureStatusTests.swift
6fd6a5d7fffc0b2e9edbf7f6267191aa67324ec2  Packages/OuraProtocol/Tests/OuraProtocolTests/OuraHistoryDrainTests.swift
1e0402a7818bf7c73669277dc6cdc26cb009a95b  Packages/OuraProtocol/Tests/OuraProtocolTests/OuraIbiHrTests.swift
3b3b7a096b72bd336c7a01abb82f7c4be19a6903  Packages/OuraProtocol/Tests/OuraProtocolTests/OuraSpO2ChannelTests.swift
29048a8a6405788ca8e694a82708a9dfad4b0071  Packages/OuraProtocol/Tests/OuraProtocolTests/OuraWearTests.swift
72ad9c3a855e14263d2ed069ba5d5084d35fc9ef  Packages/OuraProtocol/Tests/OuraProtocolTests/RingGenProductInfoTests.swift
8a3f46cdb2e6172d15401c89aa8e9c32b8a0c55f  Packages/OuraProtocol/Tests/OuraProtocolTests/SleepPeriodInfoTests.swift
ba0d2d705189e578c67dce223b2b46ff392a4cb1  Packages/OuraProtocol/Tests/OuraProtocolTests/UserInfoTests.swift
a549a5f949828e824031c8d114871a25d971952d  Packages/PolarProtocol/Package.swift
e4639d6719038fd3d9dab7422589f928ef785402  Packages/PolarProtocol/Sources/PolarProtocol/PmdControl.swift
190fe2a6e22a5f1a49cf16ab8cd0c8baf47193f6  Packages/PolarProtocol/Sources/PolarProtocol/PmdDecoder.swift
d1ad3effeb6ec9fdf2dcf2cd715e2da131be7e0e  Packages/PolarProtocol/Sources/PolarProtocol/PolarModel.swift
fe547190e75b19f3a5cf29eeffc2cc26d7a6b702  Packages/PolarProtocol/Tests/PolarProtocolTests/PmdControlTests.swift
29ee27eb57958a3610e1ea99864ce7d91d476427  Packages/PolarProtocol/Tests/PolarProtocolTests/PmdDecoderTests.swift
7a9f56ffce70b263bdac3b56b95644ba2dd9fa97  Packages/PolarProtocol/Tests/PolarProtocolTests/PolarModelTests.swift
fd559f8d7ebcc3b6fe4c77adf6ff47690b9ba2ac  Packages/SemanticMemory/Package.resolved
e1b0cc45a336ffacfa5f9705944ba5d7a4cda39c  Packages/SemanticMemory/Package.swift
ea569730111da5752aea8e48910267c611628d01  Packages/SemanticMemory/Sources/SemanticMemory/SemanticIndexStore.swift
2271301ba70a61a54c06deceb02120aa7037377a  Packages/SemanticMemory/Sources/SemanticMemory/SemanticRanking.swift
b7598c89ae15acd763f69d986efce9011d9a298a  Packages/SemanticMemory/Sources/SemanticMemory/SemanticTypes.swift
efb0ef12d621b396939acd290942b7042e10b7c0  Packages/SemanticMemory/Tests/SemanticMemoryTests/SemanticMemoryTests.swift
fd559f8d7ebcc3b6fe4c77adf6ff47690b9ba2ac  Packages/StrandAnalytics/Package.resolved
e35d4273f0d5987362376165a86124e7ab93aafd  Packages/StrandAnalytics/Package.swift
636eaa3c851536d39fc97f6af30ddd8b27c48a32  Packages/StrandAnalytics/Sources/StrandAnalytics/ActivityCandidates.swift
e28b0a919ae137002e55711df67fa9cc2eb69240  Packages/StrandAnalytics/Sources/StrandAnalytics/ActivityCostEngine.swift
7b413cbc1af9157b49c1d585c32cd413e8d9846b  Packages/StrandAnalytics/Sources/StrandAnalytics/ActivityDetectionScore.swift
cf61ea8a8ab07a023cd2b835892e796df9e064f2  Packages/StrandAnalytics/Sources/StrandAnalytics/ActivityHeatmap.swift
aae8c9babe6ee45a2ebf86784a6b485a6a0fb05e  Packages/StrandAnalytics/Sources/StrandAnalytics/ActivityMETCatalog.swift
0dc77a93cd148c639bcec963d2767417c4c14699  Packages/StrandAnalytics/Sources/StrandAnalytics/ActivityShapeEngine.swift
d12dc3735b8d36fb9bdb33f88534290b21809a8c  Packages/StrandAnalytics/Sources/StrandAnalytics/AdaptiveExpenditureEngine.swift
9d533a876c70898b6db621134b992b3db28b90af  Packages/StrandAnalytics/Sources/StrandAnalytics/AlarmReadback.swift
29778d3b995220058873eab09b8cbc8bd8815e55  Packages/StrandAnalytics/Sources/StrandAnalytics/AnalysisPhaseTally.swift
705db064ccdd52a61e74ac8e796b85bb339a49f2  Packages/StrandAnalytics/Sources/StrandAnalytics/AnalyticsEngine.swift
2d563eea12f9f44e76b866af14a4d4b26e5ef1fe  Packages/StrandAnalytics/Sources/StrandAnalytics/AnalyticsMemo.swift
37f7e3155029a38bdba0c7e3e11de1d700dd6775  Packages/StrandAnalytics/Sources/StrandAnalytics/AnalyzeRecentDayCache.swift
800b44456e05f9d4e9f6ff49b8f25bd6616f3324  Packages/StrandAnalytics/Sources/StrandAnalytics/AutoWorkoutDetector+Trace.swift
2a38810229e666c79c8f6b55fa0ee972ccd27151  Packages/StrandAnalytics/Sources/StrandAnalytics/AutoWorkoutDetector.swift
a4242cf017e894b15d9bcac8b89393ca6d245624  Packages/StrandAnalytics/Sources/StrandAnalytics/BarometricElevation.swift
f0715817b416e444597a1129cadbf262cd7bb7b7  Packages/StrandAnalytics/Sources/StrandAnalytics/BasalFormula.swift
95c2eee28b402b087db7bc797d343934cff291ad  Packages/StrandAnalytics/Sources/StrandAnalytics/Baselines+Trace.swift
e6134cbb13ef61b4255393b70dac45ecffbfb151  Packages/StrandAnalytics/Sources/StrandAnalytics/Baselines.swift
6277d90586716cfdb46265270995b9b568b25104  Packages/StrandAnalytics/Sources/StrandAnalytics/BatteryEstimator.swift
71ef1bedd036815dda56e64bbcf0f2cb9d09baed  Packages/StrandAnalytics/Sources/StrandAnalytics/BehaviorInsights.swift
49fa817cb24575654d3420403b91f395dd482f2e  Packages/StrandAnalytics/Sources/StrandAnalytics/BodyMetrics.swift
7fa03d24064a302c39aa280773a7da2e1e9ad791  Packages/StrandAnalytics/Sources/StrandAnalytics/BodyweightTimeline.swift
d962b60da896f2225065ed7bf92bce538f74ec46  Packages/StrandAnalytics/Sources/StrandAnalytics/BreathPacer.swift
97fb7485e6d62d7bd63f3012d02c9948b47f6f62  Packages/StrandAnalytics/Sources/StrandAnalytics/BreathProtocol.swift
a51c621148970d1e75323c70774a263914ee8001  Packages/StrandAnalytics/Sources/StrandAnalytics/BreathProtocolCatalog.swift
7305ea38cc6e658223b950e5218eed7d6c0715d3  Packages/StrandAnalytics/Sources/StrandAnalytics/CaptureAccumulator.swift
350874cd73c16634e87c4e3b7de0d2d73ffb90df  Packages/StrandAnalytics/Sources/StrandAnalytics/CaptureCompleteness.swift
965e1db969fea1c07b09cd5dc153ee97d71ce192  Packages/StrandAnalytics/Sources/StrandAnalytics/CardioEvidence.swift
ad2a1215e923e52b38cd83af54783e4ccb5977d8  Packages/StrandAnalytics/Sources/StrandAnalytics/CardioFitness.swift
5b454e4e32b5e5490ce935fc2f94c057c56dc4c3  Packages/StrandAnalytics/Sources/StrandAnalytics/CardioLoadReadout.swift
47694194d8f631123974f06a26d46a6b3cf2b7aa  Packages/StrandAnalytics/Sources/StrandAnalytics/CardioSession.swift
1e47d5220ec628cd350328c621b3be920abc96a4  Packages/StrandAnalytics/Sources/StrandAnalytics/ChargeBaselines.swift
6d42b7f517523daf82928350f6408d3fd4b8b926  Packages/StrandAnalytics/Sources/StrandAnalytics/ChargeDrivers.swift
1e9e90e450d9e3f6a73cf465f00403fa6e1b6990  Packages/StrandAnalytics/Sources/StrandAnalytics/CircadianEngine.swift
cdaeb41f5c3d9aeee4f318d8ac67d7fc9333182a  Packages/StrandAnalytics/Sources/StrandAnalytics/CircadianTrace.swift
35538623fc29f2f1ebe48b56862b6218a0cf2f85  Packages/StrandAnalytics/Sources/StrandAnalytics/CircumferenceProgress.swift
07e1ef1457da5cb8759d25d6c2e01a873c4bb2da  Packages/StrandAnalytics/Sources/StrandAnalytics/ClockFormat.swift
62e5c82de79ebd3fc7feaf619f7a011df5ff9901  Packages/StrandAnalytics/Sources/StrandAnalytics/CoachSuggestions.swift
053078a4d1c36264b1fba53c40a15ec0a75fe079  Packages/StrandAnalytics/Sources/StrandAnalytics/ComparisonEngine.swift
5b229c8909061ad48bd1e2590dac176c509e9a66  Packages/StrandAnalytics/Sources/StrandAnalytics/ConnectionReadout.swift
995aa46c0089e6c74a2482dc22c9f0ad15a498b1  Packages/StrandAnalytics/Sources/StrandAnalytics/CorrelationEngine.swift
cc176286dd5044c22fe682e96870a4ea6d71e056  Packages/StrandAnalytics/Sources/StrandAnalytics/CosinorAgeEngine.swift
5fcb3042bbac58b865e7b48dce3786bd9618f9e9  Packages/StrandAnalytics/Sources/StrandAnalytics/CyclePhaseEngine.swift
464e6b5373e8f374961375e6e064d2b9acb3dd66  Packages/StrandAnalytics/Sources/StrandAnalytics/CycleTrainingPattern.swift
e485e712d10304bee6716ec44a3310764d780b4a  Packages/StrandAnalytics/Sources/StrandAnalytics/DayCycle.swift
22e148f2dde3b091cbecb5ffbcc590de33424f6c  Packages/StrandAnalytics/Sources/StrandAnalytics/DayOwnerResolver.swift
8d798cabe913016e4d86d5784206f93395d4ed6f  Packages/StrandAnalytics/Sources/StrandAnalytics/DaytimeBaselines.swift
4e1bead4668e57db88c7fdd24211561e239e099e  Packages/StrandAnalytics/Sources/StrandAnalytics/DaytimeStress.swift
70c6e73b4cb164b0a6440f984abcef41cb66de9f  Packages/StrandAnalytics/Sources/StrandAnalytics/DisplayTrace.swift
17ca80761d1b44278fa5fd6c2509774a25a25d29  Packages/StrandAnalytics/Sources/StrandAnalytics/DoseResponseEngine.swift
05981574998c9384ee3eb02f257ee9e050bd6029  Packages/StrandAnalytics/Sources/StrandAnalytics/DoseResponsePriors.swift
708b9fa86276525170b14368d6f64fab718aa1c6  Packages/StrandAnalytics/Sources/StrandAnalytics/EcgAnalysis.swift
100c44626aa2703ed4ae764c9fa9c45b1d3508b0  Packages/StrandAnalytics/Sources/StrandAnalytics/EffectRanker.swift
2ea853e50c3e051a50ee01efe35522505cfa0b65  Packages/StrandAnalytics/Sources/StrandAnalytics/EffortFeasibility.swift
de6f62fb8ef523e62567ccf823e26b9a1a427a4b  Packages/StrandAnalytics/Sources/StrandAnalytics/ElevationProfile.swift
3dc02f7d0aba1745b7fed2dae18ab6486d495eb0  Packages/StrandAnalytics/Sources/StrandAnalytics/EnergyBurnRate.swift
ec6b7f597231499403f471936c842563d419e6e7  Packages/StrandAnalytics/Sources/StrandAnalytics/EnergyCalibrationEngine.swift
684c6b68b92165ac917896de164e79d063de260c  Packages/StrandAnalytics/Sources/StrandAnalytics/EnergyEngine.swift
1e27806e9eeff8cfe628500845e6133aaca1c11f  Packages/StrandAnalytics/Sources/StrandAnalytics/EnergyPlanning.swift
f5bba19006682be7df6baabe86d412e7a66d3cc0  Packages/StrandAnalytics/Sources/StrandAnalytics/EnergyValidation.swift
6cddd3710f50dd493479631f0c99dd840c2c60c8  Packages/StrandAnalytics/Sources/StrandAnalytics/ExerciseVO2max.swift
6a8d448de250551e82018ff1b75f32113af32062  Packages/StrandAnalytics/Sources/StrandAnalytics/FertileWindow.swift
cb72cec78a37dfbb2ab8e8320ef31b2134c812f8  Packages/StrandAnalytics/Sources/StrandAnalytics/FitnessAgeEngine.swift
e0671d2b2aa4d563a33992a1d308e654e6691be8  Packages/StrandAnalytics/Sources/StrandAnalytics/FusionResolver.swift
64edf228fae804a2bfe4b3c3dcef940b56114d43  Packages/StrandAnalytics/Sources/StrandAnalytics/FusionTypes.swift
e658f147a57dd9384f95f85e928deb0eb8c3e88e  Packages/StrandAnalytics/Sources/StrandAnalytics/GoalMeasure.swift
dec5ceb25dad727eda77b2d6b14c1b5f6066b957  Packages/StrandAnalytics/Sources/StrandAnalytics/GoalMilestones.swift
522cfa9c45cec1dda36958502fbd411be5f1e7db  Packages/StrandAnalytics/Sources/StrandAnalytics/GoalMotivation.swift
c0ac4d0bbd2ce7c1983063badcc10a07f29dd0c8  Packages/StrandAnalytics/Sources/StrandAnalytics/GuidedCaptureProgress.swift
42a7a5c0a39d63794d67c3775cfef7e2c96b0ae1  Packages/StrandAnalytics/Sources/StrandAnalytics/HRCeilingAlertEngine.swift
b6670bb5adf97fb9527cc1f8f0024a25c26324f8  Packages/StrandAnalytics/Sources/StrandAnalytics/HRDownPacer.swift
c68b9004f66f8cdfd528eb14e014d1e14aa5f85f  Packages/StrandAnalytics/Sources/StrandAnalytics/HRVAnalyzer+Trace.swift
1469db2f84f925996c747c157ee163578a17881a  Packages/StrandAnalytics/Sources/StrandAnalytics/HRVAnalyzer.swift
f53e10ac0b5c30dbbff6a26671084238cf5f61d6  Packages/StrandAnalytics/Sources/StrandAnalytics/HRVFreqDomain.swift
4e981666adb9b3d9f91412f744b5b84533d3b212  Packages/StrandAnalytics/Sources/StrandAnalytics/HRVReadiness.swift
d4b1ca5bbb33c0ba3b69a014e40f62cec202b1c5  Packages/StrandAnalytics/Sources/StrandAnalytics/HRZoneTrainingEngine.swift
667cfa5d0bcbd51c23f5a62fc5e317d0d5c582f9  Packages/StrandAnalytics/Sources/StrandAnalytics/HRZones.swift
2f9b62980d8a40025ac5172424bfe388f0f8f722  Packages/StrandAnalytics/Sources/StrandAnalytics/HealthspanBasis.swift
b5bd1430599803d5bbb60b423f7caca9e479836d  Packages/StrandAnalytics/Sources/StrandAnalytics/HealthspanDetail.swift
575ab3e8a749d5a2fb93ef8d1d013df435d1f082  Packages/StrandAnalytics/Sources/StrandAnalytics/HealthspanEngine.swift
91830040d5debdef915fa1490e70f2fa1f595c96  Packages/StrandAnalytics/Sources/StrandAnalytics/HealthspanPresentation.swift
162bda6f5127d008dda334dbb262440a90de0baa  Packages/StrandAnalytics/Sources/StrandAnalytics/HealthspanVO2.swift
2b9ab00c665ea2765d6097e6b72857896f120c4c  Packages/StrandAnalytics/Sources/StrandAnalytics/HealthspanWindow.swift
bebe212002a4653e219a5e0fc54b57d8a748c1fb  Packages/StrandAnalytics/Sources/StrandAnalytics/HeartRateRecovery.swift
d648e76b24c492fa7e012ab5b35a0ec34e7b1344  Packages/StrandAnalytics/Sources/StrandAnalytics/HydrationGoal.swift
26abdc57c1a2d9318c15e4385ff6939692ef80ae  Packages/StrandAnalytics/Sources/StrandAnalytics/IllnessDistance.swift
55d31a29a40e9577db3eff3c1a9eba9d6657da46  Packages/StrandAnalytics/Sources/StrandAnalytics/IllnessSignalEngine.swift
dfb3fe3115d613de5c0920e0c74e70725c4661b6  Packages/StrandAnalytics/Sources/StrandAnalytics/ImuFeatureExtractor.swift
f37d6ea71e19222cb7e2cf17e03a37af54cc3ec9  Packages/StrandAnalytics/Sources/StrandAnalytics/LabBookProjection.swift
1556c5d3803c5890321740b7ed56d380b4368758  Packages/StrandAnalytics/Sources/StrandAnalytics/LaneEngine.swift
8f8319e4989f77408fb53fb584029bffef3ebb51  Packages/StrandAnalytics/Sources/StrandAnalytics/LaneOutlook.swift
347f7c0347a73abdd22845811c369f0abaf20840  Packages/StrandAnalytics/Sources/StrandAnalytics/LiftMetrics.swift
64ea3b0b7f2c6fd7864dfc2953ad5b3505ed6576  Packages/StrandAnalytics/Sources/StrandAnalytics/LivePersistTrace.swift
4eeca89a98c5ac8d00e4c59f832fd7c990d69b9e  Packages/StrandAnalytics/Sources/StrandAnalytics/LiveSessionEngine.swift
fe4e1e1013ac31f8b602c03d5b57c520328e2757  Packages/StrandAnalytics/Sources/StrandAnalytics/LocalDayWindows.swift
648ebba09cf35f3b4257f37eee8a97b6a02511f2  Packages/StrandAnalytics/Sources/StrandAnalytics/LongTermGoalMath.swift
3f70151b89b712d0f25bb23074b8e0ea2141880d  Packages/StrandAnalytics/Sources/StrandAnalytics/ManualWorkoutRescore.swift
39379a90a3e0baf231fcab65755522f03eef34c0  Packages/StrandAnalytics/Sources/StrandAnalytics/MaxHeartRate.swift
94429006597d674dad8551644795aec15c5d430f  Packages/StrandAnalytics/Sources/StrandAnalytics/MetricArbitrationPolicy.swift
4a50aab1ef424fd3dc982b5d51aead1421efcea5  Packages/StrandAnalytics/Sources/StrandAnalytics/MomentumFeed.swift
bcae508c9c93cb9958dea8caaaff7a1251b4fff8  Packages/StrandAnalytics/Sources/StrandAnalytics/MuscleBalanceMetric.swift
ba6359fff1b6a04e6d5c02eedb4bba6d189aa7c7  Packages/StrandAnalytics/Sources/StrandAnalytics/MuscleFatigueMetric.swift
c8b6e94efc502bb5337a322ed2ad9c65e721dba8  Packages/StrandAnalytics/Sources/StrandAnalytics/MuscleMetricModels.swift
ebdfd14188cd085bed46369bfdfb218b979bdffe  Packages/StrandAnalytics/Sources/StrandAnalytics/MuscleStimulus.swift
463a2a6bc97f462f85762c55eebac980eed7816f  Packages/StrandAnalytics/Sources/StrandAnalytics/MuscleStrengthMetric.swift
a20809f30edd0b1d2f98afd297907abce86bf262  Packages/StrandAnalytics/Sources/StrandAnalytics/NapDetector.swift
92cb5bb41f8fe60b3649b0b5e787396f32ca3a39  Packages/StrandAnalytics/Sources/StrandAnalytics/NavyBodyFat.swift
16199a7af027377b8b5f04149fdc9e01e4d6efa1  Packages/StrandAnalytics/Sources/StrandAnalytics/NightStandDown.swift
20ac074993844ee2a211f71c51f8801a55bcbd57  Packages/StrandAnalytics/Sources/StrandAnalytics/PeriodGoalPace.swift
bef0ee3d13e35e740a9c19655f5b39867c18c196  Packages/StrandAnalytics/Sources/StrandAnalytics/PersonalNormal.swift
c7362ed4485a5a77a9b7d21494bcd6eb4655d41d  Packages/StrandAnalytics/Sources/StrandAnalytics/PhysiologicalSteps.swift
a486d021d60f5c1972073d3e4da589d5ed63a3db  Packages/StrandAnalytics/Sources/StrandAnalytics/PreSleepHeartRateFeedback.swift
d7160f73dd8d5e5252a3393ec53d572900f14ddb  Packages/StrandAnalytics/Sources/StrandAnalytics/PrimarySessionRestingHR.swift
5f7bd960489b07e28232a99315e86074de45337d  Packages/StrandAnalytics/Sources/StrandAnalytics/RangeReport.swift
95728465d58d9c875b4e58cff20f4f4a052ca7f2  Packages/StrandAnalytics/Sources/StrandAnalytics/ReadinessEngine.swift
abc5418143adb7167ba2a0d1160f3db9f75552a3  Packages/StrandAnalytics/Sources/StrandAnalytics/ReadinessTrainingLoad.swift
d7b1c530368a9368beb5b4c206af3633eb13e742  Packages/StrandAnalytics/Sources/StrandAnalytics/RecoveryForecast.swift
a6ec97123340ff195ee9bfb37a99402f380a0857  Packages/StrandAnalytics/Sources/StrandAnalytics/RecoveryScorer+Trace.swift
15a7cb9048c9b43b5ccedccab3e8878ff808695d  Packages/StrandAnalytics/Sources/StrandAnalytics/RecoveryScorer.swift
c5215b9f6f2c726fc86ee39ad905011642813b9e  Packages/StrandAnalytics/Sources/StrandAnalytics/ResonanceEngine.swift
8c6bb2c12f4bcffcb6fbfb19ded7664ff85da0b0  Packages/StrandAnalytics/Sources/StrandAnalytics/RestSubScoreTrace.swift
d8fd21a0e5ab647b04d608aae7cbb8231bb4207c  Packages/StrandAnalytics/Sources/StrandAnalytics/RhythmAge.swift
c4c83d761fe52f0892987396893d588c9aa6bfef  Packages/StrandAnalytics/Sources/StrandAnalytics/RhythmExport.swift
2108bbf7339367d88cd501321e8f149efd0d7123  Packages/StrandAnalytics/Sources/StrandAnalytics/RhythmScreener.swift
0d3fef9edc59e6067d89956b55098d8c3c8e18e7  Packages/StrandAnalytics/Sources/StrandAnalytics/RrEmissionStats.swift
b5d5978e42922f7866ae9a92a44d37fcb7ff5f74  Packages/StrandAnalytics/Sources/StrandAnalytics/ScoreConfidence.swift
d953d1374ef0a2b5c78d072283a54233cf943baf  Packages/StrandAnalytics/Sources/StrandAnalytics/SedentaryDetector.swift
41550def5d343b27205e57ab1b5e7b1b989ddfa6  Packages/StrandAnalytics/Sources/StrandAnalytics/SessionRatingPolicy.swift
61f29be71c9dd04f78c3745c3e2bea384d5bfc60  Packages/StrandAnalytics/Sources/StrandAnalytics/SkinTempBackfill.swift
965e0a294367781ccc7fba12c24dc547a82f5f7c  Packages/StrandAnalytics/Sources/StrandAnalytics/SkinTempDisplay.swift
fbe95a40255d3888ed24f38c57bfbb4022d7e8c8  Packages/StrandAnalytics/Sources/StrandAnalytics/SleepAwareStepCounter.swift
861fa0bb931e8ccc86376c9e5ba28e6dc10b1fc8  Packages/StrandAnalytics/Sources/StrandAnalytics/SleepDebt.swift
e789be07134fd1c23f1e4b510d793d9140f95935  Packages/StrandAnalytics/Sources/StrandAnalytics/SleepEditGuard.swift
c0cf65227e57c1e68e5b62e6df0b76b89a5dc4d9  Packages/StrandAnalytics/Sources/StrandAnalytics/SleepGroupEdit.swift
ce8118586aefe3284eb9b7e4b6ddbb96dc3bb451  Packages/StrandAnalytics/Sources/StrandAnalytics/SleepHeartRateContrast.swift
48b675d9b3e9f06770a5d62e2296c1a74d94c1a0  Packages/StrandAnalytics/Sources/StrandAnalytics/SleepNightLabel.swift
caea6795c178be00045a51e4965bb8bacdd854c0  Packages/StrandAnalytics/Sources/StrandAnalytics/SleepOnsetPolicy.swift
006e69dc01ee60ee93b431a7cd9f7cb2d1e846fd  Packages/StrandAnalytics/Sources/StrandAnalytics/SleepReadout.swift
3a0df8f07be88382a008f5e94e92d53e481850c0  Packages/StrandAnalytics/Sources/StrandAnalytics/SleepSkipSummary.swift
2431957d4a8cacbebc1f1b0a6bbf30efd6f583fc  Packages/StrandAnalytics/Sources/StrandAnalytics/SleepStageTotals.swift
2e7518f668f7e5692851eb403873c256378f73e7  Packages/StrandAnalytics/Sources/StrandAnalytics/SleepStageVocabulary.swift
83ec9737f8fa42752dfdfc121f37db2fd6623553  Packages/StrandAnalytics/Sources/StrandAnalytics/SleepStager+Trace.swift
6cc92258e8496b4a0ea0b0a22ac8d0fd45a98b94  Packages/StrandAnalytics/Sources/StrandAnalytics/SleepStager.swift
430549e50dc5cfa9b78a73bd16a6e807295b269d  Packages/StrandAnalytics/Sources/StrandAnalytics/SleepStagerMethod.swift
fbf32e430f1208fe37616b8cf6d5010fd4240274  Packages/StrandAnalytics/Sources/StrandAnalytics/SleepStagerV2.swift
069db26ec6fa016817499400e99cdd77e803d0ba  Packages/StrandAnalytics/Sources/StrandAnalytics/SleepTimingConsistency.swift
77be895352b43b4e64d21bfd86a95baee06cc0bd  Packages/StrandAnalytics/Sources/StrandAnalytics/SleepWindowReclip.swift
28c6720fd412eb631deb0df7a17e24ad2d0cb439  Packages/StrandAnalytics/Sources/StrandAnalytics/SleepWindowSettledness.swift
1029e9defa8234c1aa6e9d589373e125488d3651  Packages/StrandAnalytics/Sources/StrandAnalytics/SlidingStreamWindow.swift
0cd2e65504dcc2dc8e6a8b4a5a8c78ee718c1ba6  Packages/StrandAnalytics/Sources/StrandAnalytics/Spo2Display.swift
97e33ded2172bafd5fea6fa171d218af1b3ee8b0  Packages/StrandAnalytics/Sources/StrandAnalytics/Spo2ReTrace.swift
d8c99148f61299b60e5d5fa1e8aad9119df9a73f  Packages/StrandAnalytics/Sources/StrandAnalytics/SpotHrvReading.swift
d50ac9fd5eb5d5cae1cca9df720b9ae6da656ba6  Packages/StrandAnalytics/Sources/StrandAnalytics/SseDeltas.swift
f5de8a77cc456271124ecc65a20e3c68424dbc60  Packages/StrandAnalytics/Sources/StrandAnalytics/StagePercentages.swift
21603c60b5db8c465f453a322b9e169ec0beefd9  Packages/StrandAnalytics/Sources/StrandAnalytics/StepsCounter.swift
a7c5c2c2539e8d0f4a93884ee0c40b6a18b87e5d  Packages/StrandAnalytics/Sources/StrandAnalytics/StepsDetailDensity.swift
a77ba227b333a333562d312303c3758d32826f32  Packages/StrandAnalytics/Sources/StrandAnalytics/StepsEstimateEngine+Trace.swift
3b2c872608f3245c041336cb038421a10c3c624c  Packages/StrandAnalytics/Sources/StrandAnalytics/StepsEstimateEngine.swift
36809e2811c3fc87ed86ac4132c5135d7ff72a0e  Packages/StrandAnalytics/Sources/StrandAnalytics/StepsMotionCache.swift
b14482bf0c0d28bf27ff5ddaff2797da4a30591f  Packages/StrandAnalytics/Sources/StrandAnalytics/StoreProbeTally.swift
ece490562717ee0e9937372b7c81091445bd5213  Packages/StrandAnalytics/Sources/StrandAnalytics/StrainScorer.swift
03efc2a7b20a05d3badd64395c2ea848a758b57c  Packages/StrandAnalytics/Sources/StrandAnalytics/StrandAnalytics.swift
ac3010806fb294bfc29b85daf50dc8026708cc16  Packages/StrandAnalytics/Sources/StrandAnalytics/StrapComparison.swift
ba7da9f1b144882cdcc7492a7026752419ec48b1  Packages/StrandAnalytics/Sources/StrandAnalytics/StreakCalculator.swift
208508ffe0125ca9f038292f32c88e5338b302af  Packages/StrandAnalytics/Sources/StrandAnalytics/StreamReadCap.swift
56ac1e2df6e9e42e45775d1c3daeac048a2e0240  Packages/StrandAnalytics/Sources/StrandAnalytics/StrengthBalance.swift
742a376b517f26e82dbd0e0d6b87dee724bf36ac  Packages/StrandAnalytics/Sources/StrandAnalytics/StrengthDetail.swift
25a38204b54ac4b3d8374f18a34ee318fdbeeb4c  Packages/StrandAnalytics/Sources/StrandAnalytics/StrengthOverview.swift
819f38d3ec3485d83f815a54963633970db6d6da  Packages/StrandAnalytics/Sources/StrandAnalytics/StrengthProgress.swift
2f8a416c525befa9a560652113bc69b6091a830a  Packages/StrandAnalytics/Sources/StrandAnalytics/StrengthSession.swift
5a900041e8940bbcf80e2ff35a9de04cb8d7c42d  Packages/StrandAnalytics/Sources/StrandAnalytics/StrengthVolume.swift
8b17dac8c0333000f4211e9303c676440ffd7e6d  Packages/StrandAnalytics/Sources/StrandAnalytics/StressIndex.swift
d8ad4c6a4737a4ff0a7d3d1ccc453acb487f6011  Packages/StrandAnalytics/Sources/StrandAnalytics/StressOnsetDetector.swift
5f1ab1f216b3221836db19b28ebb0f6382d59aed  Packages/StrandAnalytics/Sources/StrandAnalytics/StrideLength.swift
302f8de851a1f871dffecd9f971cf6c7c13bf3cb  Packages/StrandAnalytics/Sources/StrandAnalytics/TestCentreLayout.swift
a1a12d03e92045b2b90dffeba9ae2c921e505284  Packages/StrandAnalytics/Sources/StrandAnalytics/TestDomain.swift
a75bdf0ea4311b909f1651649361a887c7255517  Packages/StrandAnalytics/Sources/StrandAnalytics/TestModeRegistry.swift
29aaf5ccdaaaf46af2b2a3661c05be221e3eaa2a  Packages/StrandAnalytics/Sources/StrandAnalytics/TimelineFeed.swift
18ff04e0bc13cb72464024802c8a7646208e28de  Packages/StrandAnalytics/Sources/StrandAnalytics/TrainingActivity.swift
c7f6ba97712bb33c547765d3e6c239a768916702  Packages/StrandAnalytics/Sources/StrandAnalytics/TrainingHistory.swift
58e84bc8953352268e0c141c2c8eedbc220d882b  Packages/StrandAnalytics/Sources/StrandAnalytics/TrainingLoad.swift
09c7f7bf6d05e8d95c908f6c6915deea8f2acf0d  Packages/StrandAnalytics/Sources/StrandAnalytics/TrainingLoadEngine.swift
e1964aa1d17a2f866561292fbb8636aeb53eb5ee  Packages/StrandAnalytics/Sources/StrandAnalytics/TrainingStatus.swift
f170ee51e38d7c302fdd813bb3b6cd1c06be7de7  Packages/StrandAnalytics/Sources/StrandAnalytics/TrendWindowChange.swift
b3b0d69990d56ca9ce82869f429fa92a00d15b93  Packages/StrandAnalytics/Sources/StrandAnalytics/UniversalTrace.swift
2d371a49ad7a6419788240c6c376016cd4abaf61  Packages/StrandAnalytics/Sources/StrandAnalytics/VitalBands.swift
fdd872d6833b95710c553b3c20cf13728379c51d  Packages/StrandAnalytics/Sources/StrandAnalytics/VitalityEngine.swift
26c8bcd0c17020ab8277fe027bed8e97d7920b7b  Packages/StrandAnalytics/Sources/StrandAnalytics/WakeMotionRefinement.swift
695424473ae5ee22ad68948f9e842d71e8acc148  Packages/StrandAnalytics/Sources/StrandAnalytics/WatchRecovery.swift
c981a280704246d24d36049e3257d2e24d69b890  Packages/StrandAnalytics/Sources/StrandAnalytics/WeeklyDigest.swift
17ca993f82413719f32f3c5af99404dc5a7029d7  Packages/StrandAnalytics/Sources/StrandAnalytics/WeightTrendSummary.swift
1ffbe9c6442b8d4947b722892b3a5b2342c1c7d6  Packages/StrandAnalytics/Sources/StrandAnalytics/WhoopEnergyModel.swift
08966b68398bf1943f3ae18667212997a72efa61  Packages/StrandAnalytics/Sources/StrandAnalytics/WindowedStreamPlan.swift
b2b3039de20314b98d7c56cd6d7e3aa2e5c76db9  Packages/StrandAnalytics/Sources/StrandAnalytics/WorkoutAutoPauseEngine.swift
061762ab34713eb5a0e763e53feeb6e10a785e34  Packages/StrandAnalytics/Sources/StrandAnalytics/WorkoutDetector.swift
aa3c365f980d5868496a90cc1dfe0b967a727f50  Packages/StrandAnalytics/Sources/StrandAnalytics/WorkoutEnergyEstimate.swift
c2f70e7dd7ad1b8507518e521f051a3b07223f91  Packages/StrandAnalytics/Sources/StrandAnalytics/WorkoutFeedbackSchedule.swift
03c3116c25723e16a0bb2ee07b36d6f271cc9ca8  Packages/StrandAnalytics/Sources/StrandAnalytics/WorkoutFreshReading.swift
dcd17fa5224c67522dd0b2e0af541a6f92c4e9c0  Packages/StrandAnalytics/Sources/StrandAnalytics/WorkoutGuidance.swift
6a53e9b3c10cef2d51dc1561fa1e064d236985d5  Packages/StrandAnalytics/Sources/StrandAnalytics/WorkoutHeartRateFill.swift
f683810b06a28d30e918b6f635017d4957ae0b62  Packages/StrandAnalytics/Sources/StrandAnalytics/WorkoutPacer.swift
a64056b22349eb685a8570d2b0f282b1f00a2bb4  Packages/StrandAnalytics/Sources/StrandAnalytics/WorkoutPersonalBest.swift
b212d1db1bf4d2cf2dee920f4c2be354f21fad4b  Packages/StrandAnalytics/Sources/StrandAnalytics/WorkoutRangeAlertEngine.swift
53e25eb56e197d32e164b7a2379d515fa47e3ebe  Packages/StrandAnalytics/Sources/StrandAnalytics/WorkoutRecordingEvents.swift
419c44d821d7f0e3f7d93a9aeaf91fa91b80c2b3  Packages/StrandAnalytics/Sources/StrandAnalytics/WorkoutRecordingTimeline.swift
3a44c34789b18e017451399ff35f4385726bda79  Packages/StrandAnalytics/Sources/StrandAnalytics/WorkoutTypeClassifier.swift
325c0be2a922d234c0a85147c1a1070944af2586  Packages/StrandAnalytics/Sources/StrandAnalytics/WristWearRecovery.swift
a3ce0646a917c4d05f3fa05e458d14427fb36d1a  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/ActivityCandidatesTests.swift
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
0290e0fdc7c1b201fc5168c2da9806ffce7e1950  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/AnalyticsEngineDayWindowSkewTests.swift
6e97b6bf70b52107a66975f7f9cd3b8e38c91afc  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/AnalyticsEngineDstMembershipTests.swift
7df8b49f40830c83eb6e1206fb47b1219e56997d  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/AnalyticsEngineHrOnlyDayTests.swift
508b150e798d2c47b60de4c051a20bf07350464e  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/AnalyticsEnginePrimaryRestingHRTests.swift
4be7cacbe351e82664d751ba96a49137c31a7b0a  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/AnalyticsEngineProvidedSleepTests.swift
3e6dbd418c9c8f779843f5b2b60319814c940f21  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/AnalyticsEngineRefusedMainNightHrvTests.swift
c56cfb4aaa916fadc1b209d640d32339a5718b40  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/AnalyticsEngineRestTraceContractTests.swift
5ec6a7758a3a4ef579a89e6a14eb9bf79840efef  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/AnalyticsEngineSleepNeedFloorTests.swift
70bd0004c0e45b4fd94cea207fba81d2d7b90cfc  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/AnalyticsEngineTests.swift
510cae0cb34f2623500daabe9487a4f0c519de95  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/AnalyzeDayCostTests.swift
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
a2fa1c77ab3e3fbd6cf497010ecf94a351a87377  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/BehaviorInsightsTests.swift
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
26db42f10d76dcdab32dce2551dd407ca58e5297  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/ChargeBaselinesTests.swift
97a3e31194f158dc8b3a21aeea5eaf7e30a343c5  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/ChargeDriversTests.swift
88cb32be18a3cd7507b695f424752286ef8ef3a6  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/CircadianEngineTests.swift
6ffb83a2a3d0e949aa70afac1bfffdb4dc5e3611  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/CircadianTraceTests.swift
58d1ae844974119155999dd39f6cc408551efab1  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/CircumferenceProgressTests.swift
84f157b066deb7ee91cb3b29713a35ba0ad8e4eb  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/ClockFormatLocaleTests.swift
3388e14882f9fdada42b66fc4154aedcad035ce3  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/ClockFormatTests.swift
222404bcc251cddf4555ee5f47e648fac02cc4e7  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/CoachSuggestionsTests.swift
1dda0044acf362acd641a05b2f9bf60cfb9aab39  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/ComparisonEngineTests.swift
9b3fe086976cafc387fb7b18533e9377c7a7fe06  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/ConnectionReadoutTests.swift
c9f3e6dfe825ea5f2b99b664cb675809cf5c7a77  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/CoreParityOracleTests.swift
7e4eac446378d351472cf8acc45f5e2af8565912  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/CorrelationEngineTests.swift
8876899fe5362d89af2f41fb11da84f367fe4f6f  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/CosinorAgeEngineTests.swift
f87c7c37a3d7f2580b8cb741093cfc985dc319ff  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/CyclePhaseEngineTests.swift
ce601999a963cbf15da8c8a061592cd277011c15  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/CycleTrainingPatternTests.swift
88e8974d2d6ff360a084498599bc146d8b2afd0d  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/DayBoutHrMaxAgreementTests.swift
7bad38ac085f335adbc7d9bd4364098cc58a5a1d  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/DayCacheMissReasonTests.swift
00db7a2198eaf7cb339127c87bfab8e547702e70  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/DayCaloriesTests.swift
5ca845f8b8971983a48d1ca6d904a528ea5b9993  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/DayCycleTests.swift
1a02d427b6b279257ae417104ab77fd4e4dc8f15  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/DayOwnerReadIntegrationTests.swift
9112212942569f0ab99328f90535cd796cec930b  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/DayOwnerResolverEquivalenceTests.swift
db41d76be5679cc2e8b0f9f2d8907d2237f878ac  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/DayOwnerResolverTests.swift
68e5795a398920ae0d919525810159af76a463f2  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/DaySliceFromNightTests.swift
97f57a99f867f5f61245e31efd0988471cb78c2e  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/DaytimeBaselinesTests.swift
5aa95fa18e5a6a1a3be1b075bd969ebc3c1a9682  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/DaytimeStressTests.swift
de3e839b6e9e5a4a77f63a064fe85bd7cd782547  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/DetectionFunnelTests.swift
f0cbdbc918a7df43115d81f59cebb5b71c67ee65  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/DeviceEraEpochTests.swift
878a9ddc58ff5292e0b9cf17f87a1b7199971c6e  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/DisplayTraceTests.swift
490febe18e045475fea7ad9cce4d72713421a23a  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/DoseResponseEngineTests.swift
38d601001b293c6181779cde0b8a40e31e9e35f5  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/EcgAnalysisTests.swift
2bc744d746ca7caed59871041bf96d8fd4f0069c  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/EcgPeakTimingTests.swift
3738dd8c5e02ee412b6c417b30036562a32ea9f9  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/EffectRankerTests.swift
39816846814c1d23007ada55af81b9a2a4bb78c2  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/EffectiveEffortTests.swift
222f8df4cbea71fc747462bc9e2feb58745da933  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/EffortCurveTests.swift
f9cf836bc20b223ba917827b0cf4f5d471255743  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/EffortDayCalibrationTests.swift
6674532159f91a215843cf70307c29dba2d2199a  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/EffortFeasibilityTests.swift
7039f984da6d74540a9d8ea043e95429ce29a760  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/EffortScoreFunnelTests.swift
76d7a48cdd8c3634328169b65826cd6a10ae6fcf  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/EffortSpansTests.swift
a07ce8c516eba167f46628e641984e46ce4fcc84  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/ElevationProfileTests.swift
4b746ab72e3789f3c212e11e6165e08781ede104  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/EnergyBurnRateTests.swift
14237d979676cff114ff2fb1e46167d8142e46e2  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/EnergyCalibrationEngineTests.swift
66443d973ed12419fc27412a6d8d3a4b4c8c843d  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/EnergyEngineTests.swift
c5c5034b64c4b2e4d59512be2d0038390c58bab5  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/EnergyPlanningTests.swift
785dae923a8c4033ab24f22df3c594ff5f6b6807  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/EnergyValidationTests.swift
cfdfbc500f05d7d536dbfb44d0c0b246afed375b  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/ExerciseVO2maxTests.swift
5b8fa3a707134f70325e6af4b03d95ee7e688e3f  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/FertileWindowTests.swift
6732b39e04b953c299dc4e32a594761009123034  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/FitnessAgeEngineTests.swift
63ba7523b7f4170dcd1fbb678f17edc5e5b8cfbc  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/FusionResolverTests.swift
a8fbdadc0e07e142d6060f49732ed76d0e9c4884  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/GoalMeasureTests.swift
bf368d393924fe7efcbbe0cc9d721e88c2bf070b  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/GoalMilestonesTests.swift
09793449d82862a6a39500d27b25ccec6fb91d18  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/GoalMotivationTests.swift
90f4260d971ccab8b6063b64e62e9857c3d8d4b9  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/GuidedCaptureProgressTests.swift
eced4823461ad9311219abd34baa78cdd42b3af5  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/HRCeilingAlertEngineTests.swift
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
7d9c3b12f37820c05ab13035521b1317a10d456a  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/HRZoneTrainingEngineTests.swift
bac2f676195dc26ce53943eaee2186c4395aeda7  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/HRZonesTests.swift
448ead23c305fb18000a6bd578037fe2d3509952  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/HealthspanBasisTests.swift
9565c52f887a05f7e7f302590a7d87511b5daec7  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/HealthspanDetailTests.swift
c67ba00c43daefdb137a9a8191dfc2a5df83fb6f  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/HealthspanEngineTests.swift
8a1c8b780a1e0b144693ebc12ec11f0eacb39120  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/HealthspanPresentationTests.swift
459f5ee358858c92f4155e73067a51e431773da7  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/HealthspanVO2Tests.swift
75d9a107ea4f81752910e7a01cb704dbab85a493  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/HealthspanWindowTests.swift
8a80ed8efe61607b1cb776d9b35990b4c30c65df  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/HeartRateRecoveryTests.swift
fd0178b99e6a3aa1d0ae598cc122027e98395ce3  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/HrOnlyPhysiologyIsolationTests.swift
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
a96c7861ea15d7c27f42e0574fdeaa23dfdee44c  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/LiftMetricsStoreAgreementTests.swift
e2ea19c28a5b16165a84077d9c4fdc2419026271  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/LiftMetricsTests.swift
7a806e850dce775c5310f4f54e53327241fe4005  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/LinkBankedSummaryTests.swift
8b4fe498cb1c71f66aa0d4cc00045160c59f2b57  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/Live5NoGravityRestChainTests.swift
6c28f59a2f01665dd143eaacb9fa96a0aa214bc5  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/LivePersistTraceTests.swift
49deb045adc9d2d95ad67b4fc8069fee80dbe61d  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/LiveSessionEngineTests.swift
561860469345cb6851dc6f510151a30d3169a2b5  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/LocalDayWindowsTests.swift
31f2af6e6979a5b825f7b0e776e41747b75c652a  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/LongTermGoalMathTests.swift
c5b784846ae94cdd772ba0067ee779e466b556c4  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/ManualWorkoutRescoreRestingHrTests.swift
6ed263dc38abe844def1d411cfb52efdef0bd13b  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/ManualWorkoutRescoreTests.swift
f8608df66a540d6fd36332ce2ac45a1cb86226c9  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/MaxHeartRateTests.swift
e6c9ccb6aeda0ebcbf55911c64f41c757920cd8f  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/MomentumFeedTests.swift
3d8b7ec3e22d25c9a93ffc1432bb86f69f15c32d  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/MotionCorroboratedWakeTests.swift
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
c0be7bedd1fa7f8f3e36399a5138ef0d696a9e76  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/OuraRespScoringExclusionTests.swift
07c3d3287a92a9c246a3a84dd4e23160340e7332  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/PeriodGoalPaceTests.swift
6c14b714abd549b32f6049f29455e03738b84e1a  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/PersonalNormalTests.swift
0dd4ad071a20e74ed70b46d208e3fcfe99f4f36e  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/PreSleepHeartRateFeedbackTests.swift
926b8515c20700da37f0fff4ae756abf51f7b1e2  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/PrimaryNightRestingHRDailyTests.swift
fc40ce9dd7e2be6adbbe21d1771e7fdb9a163f84  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/PrimarySessionRestingHRTests.swift
e98339facdeb539a2ab6b8995dd98eaeb1544fa6  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/RD1LogDomainTests.swift
2da22551dbc8ab3838a21eb78239c73eb8a3c749  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/RD2SpineTests.swift
1fd5f7d27f8d20fabc7c7f72378ae6b77c0a020b  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/RDConfidenceTests.swift
cb50da34566faeff71e0d6fea31a760d669fef76  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/RangeReportDisplayUnitsTests.swift
3a78da7a7de4c2a5a69508c85ada391ca88cc53a  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/RangeReportTests.swift
cc5d175933dd9773ae5cd477cc7444e857345386  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/ReadinessEngineTests.swift
019addd94efe392dff4feedecb6a6ddf2e06ffde  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/ReadinessMonotonyTests.swift
a9f49b0807b47b523d13127f3663791f2860eafa  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/ReadinessTrainingLoadTests.swift
f46e31d17b21dc9bb442207377b63a1ccc4d600a  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/RecoveryCalibrationTests.swift
a3576b66040f1d4ce28f5dc29883f6fdb0375d54  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/RecoveryForecastTests.swift
d24aab2ebba7c65c5d2dcb3c3131bb54c819bf31  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/RecoveryOptionalBaselineUsableTests.swift
b38f5b40bf1948e54d1af5fcccc280ff95d07ab0  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/RecoveryRhrBaselineUsableTests.swift
fdde125581f1c9ceb68dba2c26a3875e2203138d  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/RecoverySaturationGuardTests.swift
c92264f3c40df5ae7d8bb39ff2d68b672014b9c3  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/RecoveryScorerTests.swift
9f389d55f8b148dadefdcf6ee42b14ec96c6f70c  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/RecoveryScorerTraceTests.swift
8e9cd331399154fe23ba9ee4241f019c1d8b138a  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/RegistryUnavailableLineTests.swift
4366c8fb4f031ce17e552d8a38b8ce7a40d29055  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/ResonanceEngineTests.swift
6dd0129bd740c14342b5ff323c0d8a29b7e177f1  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/RespRateGapAwareTests.swift
0e8d6f28d4310ba74b42f7b840f1b3ab73f34c61  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/RespRateRsaTests.swift
f5a54c8ad7dc2a4f688b41ef6512650815ae082f  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/RestNeedTests.swift
d118ff1743ea9f0e985ecdb21ca566cf27d211a0  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/RestSubScoreTraceTests.swift
dcb0d2a0e41a28ea1561e43a90a5bfdd1b982bf1  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/RestWiringImpactTests.swift
ec5b5c4a1a52d75fcc01af51dedf7e316d6d0472  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/RhrBinGateDiagnosticTests.swift
283fa33f037e915792cd87c3b334c5abefddea5a  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/RhythmAgeTests.swift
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
c758d4d4d50a8c5c098753bb6ba8f5c3fac0fe5b  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SleepConservativeOnsetTests.swift
b1720de22389b6ca037f5e093fb7318c7ea5edce  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SleepDebtTests.swift
5a2b0f71089e56b3fe230dee028d19e46b408aca  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SleepEditGuardTests.swift
16908bddf538e63095c66c0f7da623f5d6ee313d  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SleepFragmentedNightTests.swift
0c90a62dfc4b5e6dba39792a68697f34996b1f27  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SleepGroupEditTests.swift
8426954b50c3c907b7ca3d0c6f0d2fedbf2ae8cc  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SleepHeartRateContrastTests.swift
46b6c98d0809dffa35e7ab448df3ba6636d00111  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SleepMergeAcrossGapTests.swift
41ffb46410dcc89ef0dd774269c93d9ff48776b2  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SleepNightLabelTests.swift
9113015f7a93a39f472701b61ce9c6f08ea36ca1  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SleepOffWristTrimTests.swift
fbee16a68ac5d96efdadae21dd44e6214996150a  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SleepReadoutTests.swift
e90f095f703f971e32ca7be7a7b7a6504e667739  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SleepSkipSummaryTests.swift
89407502aa8b32d4dd3af461f9c0eb805729cce2  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SleepStageTotalsTests.swift
85ca6a720adfed4a8d4be08f5331580b64c879c2  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SleepStageVocabularyTests.swift
ac82c1831dbbab365d524f07cb7f4a72d7481386  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SleepStagerActiveBridgeTests.swift
e5693ec932efc4d7559049118a3b7a65bfa03153  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SleepStagerCacheFingerprintTests.swift
af4f141d4105fcb0fadd3755fc9f3c74ffa1750e  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SleepStagerHrConfirmTests.swift
68731afed107a456e8140d60e4c63047b9c2c7f1  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SleepStagerHrOnlyAnchorTests.swift
8c3d2685dd9083fed3d12f8c2fc6c13a45f06601  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SleepStagerHrOnlySessionsTests.swift
5278d38cdff8fcc38a366e69595c14409f768a02  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SleepStagerHrOnlySpineTests.swift
002b8651e247104bb616b0e09d244f90930ef92d  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SleepStagerHrOnlyTraceTests.swift
80ce1762c292f08742b15d915ec647489bb5b7b9  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SleepStagerMethodTests.swift
697ff3e8bffe493a30903939b7ec6e70d0878898  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SleepStagerRespDFTTableTests.swift
fff28ddae08a2ab4730640f4cdf90ce6a61d3c0c  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SleepStagerRespEvidenceTests.swift
afd692527672ab92ec778a5b858ddcff29f34ba6  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SleepStagerTests.swift
e9f4c1f633d9dbcdb7416b0781c867dadfff3548  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SleepStagerTraceTests.swift
a6229b43c0a05c587bec3dd96506056fe78c335d  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SleepStagerV2DeepLatencyTests.swift
a23129f1cb8c08ede99ca2f64c20c7893d4063e2  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SleepStagerV2Tests.swift
171e4ebfe58ac4646f4340f4b3f212ad9e77518b  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SleepTimingConsistencyTests.swift
dbace81633b55a1f6dd236aab30a6ac03d4d096c  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SleepWindowReclipTests.swift
f8f7413c4f7dc92181ab00aa633e2d5d0d093bb9  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/SleepWindowSettlednessTests.swift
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
bcc9ac8225357f0bc5effa9724f9ce586ddc3225  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/StepsEstimateEngineTraceTests.swift
22aa3dc3208e1f6f549e1c5b06208b2eade48b45  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/StepsMotionCacheTests.swift
91cf3c2c8b909affac57302d36be4892044aea4d  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/StoreProbeTallyTests.swift
35d06edbe87e8e96b83b08767fd214b14ea1fd27  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/StrainBanisterDenominatorTests.swift
dc021102f1b606d5e1a16ddf6d85f0e27badeb1e  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/StrainDenominatorDomainTests.swift
866eec437158f9508ce81400dcdb91e41fa3299f  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/StrainSampleDurationTests.swift
d4e62442a375329fed1abd0ddd38556843438fe2  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/StrainScorerTests.swift
92478898a845eb4629d5963fcd9050d578d71869  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/StrapComparisonTests.swift
7871e22d1878d3a72eaa85e08b5e618980f124c0  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/StreakCalculatorTests.swift
26baf206bffb259cbc4376892f52a8cc38f4aca2  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/StreamReadCapTests.swift
74d14843a82d72248206510daa220c82c7035258  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/StrengthBalanceTests.swift
1f81285687cb9a35900e77ecec51838da8241002  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/StrengthDetailTests.swift
5538952513f878510becac443cef76b8d496a3bf  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/StrengthEffortLoadTests.swift
1ebae892ea097fdb94cb0bc9a9bb4d153f2e1f90  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/StrengthOverviewTests.swift
813f41058cdbab8d13d1c71df7c4c68d7bb3da2d  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/StrengthProgressTests.swift
7827825a247116f1f9531f88f8ade178272d459a  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/StrengthSessionTests.swift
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
cc168199f46e15bd09b4c8332dcdc104dcac260d  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/WatchRecoveryTests.swift
3f293e3d27aa1d7b4006fdc9d5d9fd0043a0b078  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/WeeklyDigestTests.swift
9d08c63ff021c443fbbbd208393795e292446003  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/WeightTrendSummaryTests.swift
3d876ad57404f842194f9627985f413d467cf67f  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/WhoopEnergyModelTests.swift
88f40d0623672f2203b62fa40d945d16eefff600  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/WindowedStreamPlanTests.swift
ce122b41a7bfd8ee042577deb52cc9de23974797  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/WorkoutDetectorBackfillTests.swift
b68d6f899c3d796dbae286b1ae2e80111fc24c39  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/WorkoutDetectorTests.swift
66d9e6e6049630876b49a333e90b7c3850faca4e  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/WorkoutEnergyEstimateTests.swift
405a27425a682c57b33e9d7860c7b8974f557141  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/WorkoutFeedbackTests.swift
75061b294da67e2c428dee8e09b811ce5ba2948b  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/WorkoutGuidanceTests.swift
06cad2b31895d82347c21956d5120d8138f07ed2  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/WorkoutHeartRateFillTests.swift
6e02312d7ac88e4770f417f38ed9ed8184610785  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/WorkoutPersonalBestTests.swift
166bc04191eeaf31e055477f0e35b85ea22d8537  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/WorkoutRecordingTimelineTests.swift
8148308306baf70c158f2ac119e740aa0b9e352a  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/WorkoutTypeClassifierTests.swift
7ce2dcb2ad8cb6fb00e169fad56d88f2fbe33267  Packages/StrandAnalytics/Tests/StrandAnalyticsTests/WristWearRecoveryTests.swift
56fe86a1bc9c8452001ba41556fcbbf9eda101e6  Packages/StrandCore/Package.resolved
d679b47da0d30eaa4557ee10878073e416758fd8  Packages/StrandCore/Package.swift
219a924fccc4ee107d3fcf7703c9048350a48b57  Packages/StrandCore/Sources/StrandCore/ActivitySuggestions.swift
a7f7f7bfa1a92f3092a987047299935ba37164b3  Packages/StrandCore/Sources/StrandCore/AnalysisDataServices.swift
9b4c7c034cc703a491223a15cb4067f848e03654  Packages/StrandCore/Sources/StrandCore/AnalysisHost.swift
4dc67a776775234c977b4bb2c8ffecf1041932b8  Packages/StrandCore/Sources/StrandCore/AnalysisProgress.swift
83a07b22fd66e018c8cb8227bd626b31349120eb  Packages/StrandCore/Sources/StrandCore/AnalysisRecipe.swift
1d7726fc9473ddc58c6825b12cf793b21f8e9bfe  Packages/StrandCore/Sources/StrandCore/Backfiller.swift
7cfef62feb3d48ed7174289610b42bf5771be78f  Packages/StrandCore/Sources/StrandCore/BackupArchive.swift
b38d722ace11ae513552c524f74e1fb33acbcf5a  Packages/StrandCore/Sources/StrandCore/BodyMetricsReader.swift
6d883a53d4a2e8185bcb8cea34d3b35406fd9b1b  Packages/StrandCore/Sources/StrandCore/CardioLoadPricing.swift
b305234e85b4181d7f3ddeade8afa7e1b3dc95f6  Packages/StrandCore/Sources/StrandCore/ClockCorrelation.swift
34700772af8482eed0c79e2537d0b808d69b38b3  Packages/StrandCore/Sources/StrandCore/ClockPolicy.swift
ac20dcad30c7952a92ffaa326a572f25678585f7  Packages/StrandCore/Sources/StrandCore/Collector.swift
5d9b954db4bbce84c068c0c1342c4e3e02369311  Packages/StrandCore/Sources/StrandCore/DailyAnalysis+Healthspan.swift
ac73ff657daf3dd1d5e4fa8ac7269fe293ed5f0e  Packages/StrandCore/Sources/StrandCore/DailyAnalysis+MaxHRPeak.swift
564e64d254307b51df5abfc179cd0ac2bd0ad8cc  Packages/StrandCore/Sources/StrandCore/DailyAnalysis+RhythmAge.swift
be12c273ce784886157ab4be022ec6af76d7bed8  Packages/StrandCore/Sources/StrandCore/DailyAnalysis.swift
f1f2417a5e803e88a7ee34940cf06b2c5524f4c0  Packages/StrandCore/Sources/StrandCore/DayCycleIntelligenceIntegration.swift
fa076cb61d1a313fc05db4fde09781f730eec30e  Packages/StrandCore/Sources/StrandCore/EditedSleepHeal.swift
f19141b6f260bdec8de95d9eb4839fcc6a692273  Packages/StrandCore/Sources/StrandCore/EnergyCorrections.swift
e66619d38c8c4c9ed17efafdca995ca18425fd2a  Packages/StrandCore/Sources/StrandCore/EnergyModelRefresh.swift
b19b9c651ad9a02c40006006265146257923aae4  Packages/StrandCore/Sources/StrandCore/EnergySummaryPreparation.swift
50685369fb7bbfd239d9a731d20dfcdd8c3c171b  Packages/StrandCore/Sources/StrandCore/EnergySummaryStoreReads.swift
8dedeb247abb5ed29c4b497c7c84d045dabd4da9  Packages/StrandCore/Sources/StrandCore/ExerciseDBProviderClient.swift
aae3f92f983eb8d2297abe48af09f519c1ecc4f8  Packages/StrandCore/Sources/StrandCore/ExerciseMediaPack.swift
a2e932f6fbcd0d5aa3d54ddb8f5a1d71f59f51c7  Packages/StrandCore/Sources/StrandCore/ExploreSeries.swift
6c3823f88f50314768c34d8138e5fb7df5116b80  Packages/StrandCore/Sources/StrandCore/Food/FoodCatalog.swift
f859d95877bfc2e748874d6df925874399f2830b  Packages/StrandCore/Sources/StrandCore/Food/FoodCountries.swift
d66e638a23ce4085052dba13b7baa7e664bcc47a  Packages/StrandCore/Sources/StrandCore/Food/FoodDaySentence.swift
cc47f002e77a8880a60da845268f4b8fa90bc193  Packages/StrandCore/Sources/StrandCore/Food/FoodDemoSeed.swift
5453144ea5561ec47dadbc8fb3c3dd27776b6924  Packages/StrandCore/Sources/StrandCore/Food/FoodEnergy.swift
12604068d541d3367bf2c131a3c9443f8060fdd2  Packages/StrandCore/Sources/StrandCore/Food/FoodEstimate.swift
142bd611d848bd179a52d3b65274ff6172e62885  Packages/StrandCore/Sources/StrandCore/Food/FoodGroupMotif.swift
30cb195c5d58aa37a33d182e7cd0500192a9231c  Packages/StrandCore/Sources/StrandCore/Food/FoodLog.swift
3dbcdf7cdae4523fd4705676b8b0108ad8c111fe  Packages/StrandCore/Sources/StrandCore/Food/FoodNutrient.swift
0191ff3ce4e516c2ca7a87843842d72e3777b2be  Packages/StrandCore/Sources/StrandCore/Food/FoodNutrientReport.swift
a7cc39a0a97800e8a9df89c188303d3cec87bffa  Packages/StrandCore/Sources/StrandCore/Food/FoodOnline.swift
cf791886d494778d30999e8fa669daff7042992a  Packages/StrandCore/Sources/StrandCore/Food/FoodPhotoStore.swift
0e7b34bf9b2e5d1da705cf6ebff5ae8de95cf008  Packages/StrandCore/Sources/StrandCore/Food/FoodRepeat.swift
e0280626566de43ab2e1268b9e5879b5a9134319  Packages/StrandCore/Sources/StrandCore/Food/FoodScore.swift
ea076d77a1906f17a5918807d275d2b8d9a9fe48  Packages/StrandCore/Sources/StrandCore/Food/FoodSearchText.swift
7ae859f27397cd1989e4d865783c544524725904  Packages/StrandCore/Sources/StrandCore/Food/FoodTargets.swift
0b6ede0729625c2fbbd7d5c40572750bafb658b2  Packages/StrandCore/Sources/StrandCore/Food/FoodWeek.swift
edc7371e89ceda48e03cd508b22b12707238054b  Packages/StrandCore/Sources/StrandCore/Food/Plan/DietActiveDay.swift
577dad662017b3b64231bc37e9f937adb669ecfe  Packages/StrandCore/Sources/StrandCore/Food/Plan/DietAdvice.swift
3e524e155fc577cfaf002dccb731a9b18dcf2423  Packages/StrandCore/Sources/StrandCore/Food/Plan/DietDayResolver.swift
2eab73d3109eee773646ac05b5cab6b96b905d40  Packages/StrandCore/Sources/StrandCore/Food/Plan/DietExpenditure.swift
66be15ae08276f931e48020ef8efa1ee8731b082  Packages/StrandCore/Sources/StrandCore/Food/Plan/DietForecast.swift
f48da1e04993e4594d27922b7f3063bb0e8fa5e3  Packages/StrandCore/Sources/StrandCore/Food/Plan/DietForm.swift
b722b55f1b5ab936a36f5224b27d38c52c7dc027  Packages/StrandCore/Sources/StrandCore/Food/Plan/DietPlan.swift
d0e806b3ccf8b5ce1b0fe83b3dd1cee5d180e36a  Packages/StrandCore/Sources/StrandCore/Food/Plan/DietPlanChange.swift
ec0d0ee3ad8e98d0e90e62c2a6e94a832e0fcbb8  Packages/StrandCore/Sources/StrandCore/Food/Plan/DietProgram.swift
96caf733f5de34f9a7f809a479c85b62d6028bea  Packages/StrandCore/Sources/StrandCore/Food/Plan/DietProgress.swift
91c0c821b3962c059bbcad5a79148716039ddac1  Packages/StrandCore/Sources/StrandCore/Food/Plan/DietProteinSources.swift
e1a156204ab14d204ad427b5c785ab9fb694db59  Packages/StrandCore/Sources/StrandCore/Food/Plan/DietTargets.swift
512e603ca40d47baa66ec2c1320065a61fcf8c17  Packages/StrandCore/Sources/StrandCore/HevyRoutineExerciseMatcher.swift
b5b43e89cef189b55ab51bd81b95bd4c0069f269  Packages/StrandCore/Sources/StrandCore/HevyRoutinePreparation.swift
06de5fddae7790d78694415d057f86a081aabf47  Packages/StrandCore/Sources/StrandCore/HevySyncEngine.swift
794461d25c89b45f1de116ab9f16a802757cbfa2  Packages/StrandCore/Sources/StrandCore/HydrationRead.swift
7838e5de799c640ee44c4c54dd45ca9d77326126  Packages/StrandCore/Sources/StrandCore/JournalRead.swift
7e26dc9820a6b7866ee3f2a5db70ed778fe81917  Packages/StrandCore/Sources/StrandCore/LiftingHistoryImport.swift
3ae4860c95e173106615c0513b713c48a22a08df  Packages/StrandCore/Sources/StrandCore/MetricResolver.swift
dc1215eb454c5f74b0b2d3899cd6fcb0c105d808  Packages/StrandCore/Sources/StrandCore/NativeTrainingProjection.swift
45134c6ac29eb20b207ebde1d67396d5678c274c  Packages/StrandCore/Sources/StrandCore/NutritionReads.swift
61bbcf6a35820358770d45ae0ad164ba61fc33d0  Packages/StrandCore/Sources/StrandCore/ProjectFeed.swift
c050c7862a50f141d15dfe5665b225b4000e56d1  Packages/StrandCore/Sources/StrandCore/ProjectReport.swift
996250fdbb4628c568ac00ce2020ef24526e8fd2  Packages/StrandCore/Sources/StrandCore/ProjectService.swift
268f1b667ffc803b18096e5ccd69f20485bd8041  Packages/StrandCore/Sources/StrandCore/PrunePolicy.swift
aa710bc6e510aa1b83a15a9f8858734959d820ec  Packages/StrandCore/Sources/StrandCore/RawCaptureWindow.swift
3e728f0d20b952e7a0c13ab072b7eae0962f8a04  Packages/StrandCore/Sources/StrandCore/RawDonation.swift
68ed9dd35e17e55d2e5f42f6283346027756d82a  Packages/StrandCore/Sources/StrandCore/RawHistoryArchive.swift
b839a6378a5a9ecf06482765855609bba0bb7c96  Packages/StrandCore/Sources/StrandCore/Resources/food-bls.json
14cd2a618ec64a94c447ea718d927bd099c1a078  Packages/StrandCore/Sources/StrandCore/Resources/food-bls.tsv
c630b30b5c24a3f71c8a7779e9b52de2f26b407d  Packages/StrandCore/Sources/StrandCore/RestTraitLookup.swift
54537672246be37ccd7fcc39f5822e947ffc1960  Packages/StrandCore/Sources/StrandCore/ScoreProvenance.swift
e948ccfc232d0e7df81f330e484896f998da0d8c  Packages/StrandCore/Sources/StrandCore/SessionRatingReminders.swift
4670c2f9d63e75ee2a95e96407ca9f74f6432cba  Packages/StrandCore/Sources/StrandCore/SleepNight.swift
5aaba3b9439b2467038f239f7fb6df3c98e7c560  Packages/StrandCore/Sources/StrandCore/StepsSource.swift
077e203f1a61b64e03193787d3373542d398fcd0  Packages/StrandCore/Sources/StrandCore/StoreReader.swift
b42a44164941aa0727d32aae2e8e6599f0febec8  Packages/StrandCore/Sources/StrandCore/StrandCore.swift
fcda75450ec57d0c5ee661aca27e96e722d9a6f0  Packages/StrandCore/Sources/StrandCore/StreamedBytes.swift
22c22603fe619fda7d23e3993efea330e5c79279  Packages/StrandCore/Sources/StrandCore/StrengthEffort.swift
3e0adc2539279477fcbe2dfbfce0cbafd6e3d835  Packages/StrandCore/Sources/StrandCore/StressMath.swift
44eb785060f56a3871da20763185922be947512e  Packages/StrandCore/Sources/StrandCore/TrainingSessionFusion.swift
de6c0bae29008629852653bc9d886f5d839b0dc5  Packages/StrandCore/Sources/StrandCore/TrainingVO2max.swift
b48852b8edc95e3c7d6db2a0206eae17258776b4  Packages/StrandCore/Sources/StrandCore/WeightSeries.swift
acce975adcd343bd3ceb5ee86a25f601bd1f6c96  Packages/StrandCore/Sources/StrandCore/WorkoutCatalog.swift
27a259d84edfbd91ce399bcdc9d558ae330d006c  Packages/StrandCore/Sources/StrandCore/WorkoutHeartRateFills.swift
fec2eecfddc0974c32d245299ed8fc682597cc99  Packages/StrandCore/Sources/StrandCore/WorkoutPhysiology.swift
1d2f2aba76d47689ee691b2b28ed545b7fbca500  Packages/StrandCore/Sources/StrandCore/WorkoutSource.swift
bd23288f707269740dd47e42cea5dedbbe4abf38  Packages/StrandCore/Sources/StrandCore/WorkoutVoiceDecider.swift
b49d96ebd8386a984014ee57b47936c3a13ab0c0  Packages/StrandCore/Tests/StrandCoreTests/ActivitySuggestionsTests.swift
be0406618d74840acc35a46c331ddb12c26e6344  Packages/StrandCore/Tests/StrandCoreTests/AnalysisRecipeTests.swift
569831f9d38059e661ea787c19c8cf569faebd99  Packages/StrandCore/Tests/StrandCoreTests/AnalysisReviewAI35CoreTests.swift
72b2392cbf708734563b4ef53f232d631250b3b3  Packages/StrandCore/Tests/StrandCoreTests/AnalysisSettingsTests.swift
5e114daf3fcafb47e1e24ae6b46d0dd40366da6e  Packages/StrandCore/Tests/StrandCoreTests/BackfillMetaForgeryTests.swift
8c19e76d2b27b66eb55cc02cab4050c2adc6ada6  Packages/StrandCore/Tests/StrandCoreTests/BackfillerHexDumpBudgetTests.swift
aa641fbc5997ff8da0fa6e768a94a55dde007ab0  Packages/StrandCore/Tests/StrandCoreTests/BackfillerRejectedArchiveOrderingTests.swift
49979060a6f2544f6651cf69c59d1f303fd7424b  Packages/StrandCore/Tests/StrandCoreTests/BackfillerSessionTallyTests.swift
fce040fcd5f23cf758047995d001976ff59021d8  Packages/StrandCore/Tests/StrandCoreTests/BackfillerStaleSessionTests.swift
ed60a2b32d769b6a72b64bf3ad8123a53d191c71  Packages/StrandCore/Tests/StrandCoreTests/BackupArchiveTests.swift
6596e04fbac28c1a20402ea03f5fd0b4f3326069  Packages/StrandCore/Tests/StrandCoreTests/CardioTraceCoverageTests.swift
927408daee4d46a352155c9e5a52d41c54a5e3f1  Packages/StrandCore/Tests/StrandCoreTests/CollectorStandardHRContactTests.swift
7d3fca20d1aa0a1684a1995d915ab125e61c4055  Packages/StrandCore/Tests/StrandCoreTests/DailyAnalysisSmokeTests.swift
3f9cc03e450f13d8a57a321b1210c2e98b8a8158  Packages/StrandCore/Tests/StrandCoreTests/DayCycleWorkerTests.swift
330ade671be910ebfb808077c66da5ef5f397469  Packages/StrandCore/Tests/StrandCoreTests/DietDayResolverTests.swift
cc1fcaa6390b9ddb911a37de00598dbaadca84b3  Packages/StrandCore/Tests/StrandCoreTests/DietPlanTests.swift
fc09c8bf2e962ae710a73e1d819129a5defcea5b  Packages/StrandCore/Tests/StrandCoreTests/DietRecompTests.swift
39487a3165d18e7989857fa47b84ffe903d416b6  Packages/StrandCore/Tests/StrandCoreTests/DietTrackerTests.swift
e0b7873d37037bd09779e303a41927242ab34f92  Packages/StrandCore/Tests/StrandCoreTests/EnergySummaryPreparationTests.swift
f29b4cd62fd977745235f5205ec7580b92577bb4  Packages/StrandCore/Tests/StrandCoreTests/ExerciseDBProviderClientTests.swift
29e32777dd20df5e685d551a8c080909a2ccff24  Packages/StrandCore/Tests/StrandCoreTests/ExerciseMediaPackTests.swift
bc035cd5fbfbddcba76797931d720c53d5f2ac42  Packages/StrandCore/Tests/StrandCoreTests/FoodCatalogTests.swift
215b928b5411633d9213892c8189f9d9320faa31  Packages/StrandCore/Tests/StrandCoreTests/FoodEnergyTests.swift
9bb442cfd68fd26b9d0a5aa889606c5ba2b145f4  Packages/StrandCore/Tests/StrandCoreTests/FoodMealPictureTests.swift
9c4d050e4df917022eba8f22334d71a57882c235  Packages/StrandCore/Tests/StrandCoreTests/FoodPhotoStoreTests.swift
9f1a3aaca305f764cf201a7fd596e82d21198205  Packages/StrandCore/Tests/StrandCoreTests/FoodScoreTests.swift
351a1754b6303277bfe0f4597f0f18d4970817ec  Packages/StrandCore/Tests/StrandCoreTests/GoalSourceReadTests.swift
07a7a962c22932dc8af8c071cfe7e2f9bd696b51  Packages/StrandCore/Tests/StrandCoreTests/GravityReadUnionTests.swift
2f32f80ee8f4ff70de441936e7a062596ac07b51  Packages/StrandCore/Tests/StrandCoreTests/HevySyncEngineTests.swift
45515d734d9f660489b0e226f5acee17c6278d1d  Packages/StrandCore/Tests/StrandCoreTests/LiftingHistoryImportTests.swift
56ad2bd716f57b1c69eb962a34dfc7d3a70ac788  Packages/StrandCore/Tests/StrandCoreTests/MetricResolverTests.swift
c4a6a8134ff770836bd4758cc71593742efd5d90  Packages/StrandCore/Tests/StrandCoreTests/NativeTrainingProjectionTests.swift
2624a74f063266ba048f27c965270852e391c2ca  Packages/StrandCore/Tests/StrandCoreTests/ProjectFeedTests.swift
656d9dc73a72b27c8223ef839a2af5e58ccad6a3  Packages/StrandCore/Tests/StrandCoreTests/ProjectServiceTests.swift
7738907237985f33d844ed42c806c1c9e6e95eb0  Packages/StrandCore/Tests/StrandCoreTests/RawDonationTests.swift
0896e630ecabe7849ac9ccaa2ba3ed178397d21c  Packages/StrandCore/Tests/StrandCoreTests/RawHistoryArchiveEvictionTests.swift
cb76d01b7d5dd360d65e0be64bc7a52f34166444  Packages/StrandCore/Tests/StrandCoreTests/RawHistoryArchiveReplayTests.swift
e36a228f366dfe60a496b6bb97181163e5e5d96d  Packages/StrandCore/Tests/StrandCoreTests/ReadSpineUnionTests.swift
214dc7896ec42704ba78474586dc9c2e00688593  Packages/StrandCore/Tests/StrandCoreTests/ScoreProvenanceTests.swift
da8b1e7fe219d0f02cf3650b0e176c8241bc1d09  Packages/StrandCore/Tests/StrandCoreTests/SessionRatingRemindersTests.swift
2c7a4ae1dc188ef47aee5743ef76031495545e5b  Packages/StrandCore/Tests/StrandCoreTests/SleepNightTests.swift
fab39f6bf0efdf64046b6887a31649340e761a97  Packages/StrandCore/Tests/StrandCoreTests/StrandCoreLinkTests.swift
900c7fe3cc4efbdb48601e9723289aa87f446ca9  Packages/StrandCore/Tests/StrandCoreTests/StreamedBytesTests.swift
8ac515b6cca706478614f4545b1808e649448b1d  Packages/StrandCore/Tests/StrandCoreTests/StrengthEffortTests.swift
9f88cc7286f5ea6fb91b8026ae7bb2cfbd2c273d  Packages/StrandCore/Tests/StrandCoreTests/StressMathTests.swift
8012c7bbf7519247ca970f5ef8b4ed0f54be1662  Packages/StrandCore/Tests/StrandCoreTests/TrainingCardioLoadWindowTests.swift
44812f083d82a3d2749e8a75b3d71878260453c7  Packages/StrandCore/Tests/StrandCoreTests/TrainingSessionResolverTests.swift
e3fb72df1dbcbf66f8cd8a1764d31d9d63456efc  Packages/StrandCore/Tests/StrandCoreTests/WeightDisplayTierTests.swift
c88a8ccde626add611a833c790584d3e6dd99fae  Packages/StrandCore/Tests/StrandCoreTests/WeightSeriesHealthConnectTests.swift
b0a2cbf03d3c6cec589154486f1ede5a85e8223f  Packages/StrandCore/Tests/StrandCoreTests/WeightSeriesMergeTests.swift
159089311f79e72600f264080d28419d613528ee  Packages/StrandCore/Tests/StrandCoreTests/WorkoutNamespaceTests.swift
08708234281a4edf4df5137e2a0511bd8ec3d8dc  Packages/StrandCore/Tests/StrandCoreTests/WorkoutPeakBankingTests.swift
fd42f63130331c3a247e264fbf621b049808700d  Packages/StrandCore/Tests/StrandCoreTests/WorkoutPhysiologyTests.swift
9d119e96c9c9c8d7d3a29cd6818f8433fd92a38e  Packages/StrandCore/Tests/StrandCoreTests/WorkoutSourceTests.swift
131a7412b000b7e0c4ce4f3e0fd9214b02b72cef  Packages/StrandCore/Tests/StrandCoreTests/WorkoutVoiceDeciderTests.swift
1278aa42eca31594c2b7ff9f2d6663bd1be5c08d  Packages/StrandDesign/Package.swift
a3622e27449695f74aa8281740a4a6e1c557f859  Packages/StrandDesign/Sources/StrandDesign/ActivityStatusColors.swift
20515206890bc9895d115ada92e76e88f264d8e9  Packages/StrandDesign/Sources/StrandDesign/AppGroupResolver.swift
34fe4e530aa2f23ee768a4f8c234d9fb1d800a46  Packages/StrandDesign/Sources/StrandDesign/Appearance.swift
4a4a704d2913314f359c88243c2570fc9052d42b  Packages/StrandDesign/Sources/StrandDesign/AppleInspiredColors.swift
7d7a807d55c275173892b3aa32c4a97f2262c5c2  Packages/StrandDesign/Sources/StrandDesign/AppleSystemColors.swift
e19c863ba61a487b154d9eb9687fbafca319609d  Packages/StrandDesign/Sources/StrandDesign/BevelGauge.swift
b93b60f8f25e6227073a87f32db059bd3ab5237b  Packages/StrandDesign/Sources/StrandDesign/BrandMark.swift
a16c13fdcb6647e60d130df2c7439487f140ebe2  Packages/StrandDesign/Sources/StrandDesign/ChargeBand.swift
8c179cf3962f02f005394ac0034841c00666dd4d  Packages/StrandDesign/Sources/StrandDesign/ChartAudioGraph.swift
ca00a80e037be2731c4cc54b3865d1fb7e9a0182  Packages/StrandDesign/Sources/StrandDesign/ChartAxisDays.swift
9b9f05ff810b7d4b5bc8145c1bb9282d71a202de  Packages/StrandDesign/Sources/StrandDesign/ChartDifferentiation.swift
cced3536936f62aaf55c644ceb756611c7ee61af  Packages/StrandDesign/Sources/StrandDesign/ChartHover.swift
25603a65ebd182b3dae54f988fd9739e042b4a51  Packages/StrandDesign/Sources/StrandDesign/CoachBreathHalo.swift
4537194380ecb9dd7bc1602e40920f1f0d233ac9  Packages/StrandDesign/Sources/StrandDesign/CoachIconColors.swift
ebdfdb9f9b5ea7fb31e22e48ca468213f1e20c53  Packages/StrandDesign/Sources/StrandDesign/Components.swift
3a4f4a75f3bc7ca43d70c9e55f979544e64f1809  Packages/StrandDesign/Sources/StrandDesign/DayNavBar.swift
8120a610679b7fa17722ea8a0e52327e81e40f9d  Packages/StrandDesign/Sources/StrandDesign/DomainTheme.swift
2de9feb09a63781baaa54d5e6214e7fc8ca8d0af  Packages/StrandDesign/Sources/StrandDesign/ForgeMark.swift
1e0a83bc919e3e917a0f13ebd171be27c2d4c151  Packages/StrandDesign/Sources/StrandDesign/GlowRing.swift
35ae2235887eefef5878b5c253062ec9cc089a40  Packages/StrandDesign/Sources/StrandDesign/GoalVisuals.swift
d849f1329dc6b6286ee35cf88d25b4f26c3994aa  Packages/StrandDesign/Sources/StrandDesign/Haptics.swift
627adbe5e032e340be3869766163a96827e1bded  Packages/StrandDesign/Sources/StrandDesign/Hypnogram.swift
ab66b526ffc5bab0c47eca5d6c22ee7918bf7455  Packages/StrandDesign/Sources/StrandDesign/LegibleText.swift
fc57e30aee11f3f14c30aa2ca7a8e62c8112eb27  Packages/StrandDesign/Sources/StrandDesign/LongTermGoalVisuals.swift
57939a2c01fb2954eb5350b5d138e8ded2026e73  Packages/StrandDesign/Sources/StrandDesign/MoreRowAppleHealthColors.swift
52b01c1107e2bb0c5187b58d8fbde16bd65795a5  Packages/StrandDesign/Sources/StrandDesign/Motion.swift
e41234f3eeca953469c642b0823d0b8330471e89  Packages/StrandDesign/Sources/StrandDesign/MotionTrace.swift
910cd758479e1a87818eed093ef796d29ff8c209  Packages/StrandDesign/Sources/StrandDesign/MuscleLoadMap.swift
c8a2401418a10a4bd974e86a3fb330110e9b02fb  Packages/StrandDesign/Sources/StrandDesign/NoopButton.swift
e227958e1b6d9f159c1353771e0f3100a2b4b13b  Packages/StrandDesign/Sources/StrandDesign/NoopCardChrome.swift
c8eaa01c00a7bdc22400d9d06b7bf8729fd8c956  Packages/StrandDesign/Sources/StrandDesign/NoopLiquidGlassSearchField.swift
742c1ceb475af916eaa2a5b77bae128b1a3c6fe7  Packages/StrandDesign/Sources/StrandDesign/NoopMotion.swift
79175ec6e79073041fba04164260ce31f2524899  Packages/StrandDesign/Sources/StrandDesign/NoopVisualStyle.swift
bd7a23d182d2f49e6b8e979f71911b88373175fa  Packages/StrandDesign/Sources/StrandDesign/OrganicScoreMotion.swift
bcc45bea844a84618ab95869b4f532bf34a5645c  Packages/StrandDesign/Sources/StrandDesign/OrganicScorePreparation.swift
e5a93ead15192d5f76cf8aae51b461d84e85d04d  Packages/StrandDesign/Sources/StrandDesign/OrganicScoreVisualModel.swift
4580af673435d931329ddb1ca4d98b095303c11d  Packages/StrandDesign/Sources/StrandDesign/OverviewHRChart.swift
787f96c584ca9cc3e537693ee8a631e2a6db59c1  Packages/StrandDesign/Sources/StrandDesign/Palette.swift
8d96eeff08e20313865aeb7d34c5b0a70e228834  Packages/StrandDesign/Sources/StrandDesign/PipBar.swift
3d2bd63b5f84180b7f47197a4a9ae6074aa551fe  Packages/StrandDesign/Sources/StrandDesign/RecoveryRing.swift
0a8cde08bf76842f771a9ddb53d41a9a40505230  Packages/StrandDesign/Sources/StrandDesign/Resources/Localizable.xcstrings
16dcb28e084a54b377f1de03832ef61c0f7f6993  Packages/StrandDesign/Sources/StrandDesign/Resources/MuscleMapPaths.LICENSE
6c9a320bec0120abafcc41f2b211cb2106ef21a7  Packages/StrandDesign/Sources/StrandDesign/Resources/MuscleMapPaths.json
725fa46d63166e01bb1f0d4688d0218176b4eef9  Packages/StrandDesign/Sources/StrandDesign/SceneHeroBackground.swift
91b8dc1b038e2b663c36aa6962443e2f96f6eedc  Packages/StrandDesign/Sources/StrandDesign/SettingsIconColors.swift
5498ebf677111f0dac964ca05ffa164857b7a246  Packages/StrandDesign/Sources/StrandDesign/Sparkline.swift
b49bff90e55de82759a55bd5d621ff1e67c0cd4c  Packages/StrandDesign/Sources/StrandDesign/SportIcon.swift
f9614c32afcbea6c57a59fb6cc026cd64a76527d  Packages/StrandDesign/Sources/StrandDesign/StatePill.swift
59ce9aa9c3009af0647de81f27d51c9f68f96249  Packages/StrandDesign/Sources/StrandDesign/StrainGauge.swift
b5bf9c5574b7191a7b8bb09dd3150ce5bf9dcebd  Packages/StrandDesign/Sources/StrandDesign/StrandCard.swift
c0a03290033b77a2f58ef7b3bb28aab590a00c74  Packages/StrandDesign/Sources/StrandDesign/StrandDesign.swift
d0804e86bb568bae0a25c7d8fd3f90db891e5dbf  Packages/StrandDesign/Sources/StrandDesign/StrengthWorkoutCompanion.swift
11587e3bc78d41823537edf925d91dce2918b85f  Packages/StrandDesign/Sources/StrandDesign/TimeOfDayBackground.swift
7be64058a7cea6565f5ceb4f8c7402e62f3b9c53  Packages/StrandDesign/Sources/StrandDesign/TodayComponents.swift
63a15112b4e4382aa101231f6b803c0c388b0bab  Packages/StrandDesign/Sources/StrandDesign/TrendChart.swift
b9bf63ac3da7a64ee53d68eb0e37f86afe173267  Packages/StrandDesign/Sources/StrandDesign/TypicalRangeBar.swift
5eac04e3a742266bc47528114367b4204aed347a  Packages/StrandDesign/Sources/StrandDesign/Typography.swift
46f7aab2db28fe582f31457498087f518bdc4bbf  Packages/StrandDesign/Sources/StrandDesign/WatchScoreSnapshot.swift
5ed28aa69f6b939492f22c0120244dfb4065a97f  Packages/StrandDesign/Sources/StrandDesign/YearHeatStrip.swift
935a929045cc154afd78de54c7ddedf049cc8b57  Packages/StrandDesign/Tests/StrandDesignTests/AppGroupResolverTests.swift
533dc3a0143c4085366b9a3e73a40828a360f2d2  Packages/StrandDesign/Tests/StrandDesignTests/AppleHealthAppearanceTests.swift
fd171ca68e2e0c6d9e377974a82d1b701122710e  Packages/StrandDesign/Tests/StrandDesignTests/BackgroundImagePrefsTests.swift
8e875e851434aefbde5721b2cbf374a29d8c2aa3  Packages/StrandDesign/Tests/StrandDesignTests/BrandSleepRampTests.swift
71169cdbd85af9b96b7798a6865ccbabe1fedf1d  Packages/StrandDesign/Tests/StrandDesignTests/ChargeBandTests.swift
493d0b9f5cda2dd8a4fe9e0e623490740292ab9d  Packages/StrandDesign/Tests/StrandDesignTests/ChartAudioGraphTests.swift
d26c6386f55bb8ef51f098e9c60edb6e2a4d8e01  Packages/StrandDesign/Tests/StrandDesignTests/ChartAxisDaysTests.swift
69285b464292781c12ad082ac72256a8d50bf302  Packages/StrandDesign/Tests/StrandDesignTests/ChartDownsampleTests.swift
e0cfaa47de4a5134d8a2f51742cb3f0f490408d0  Packages/StrandDesign/Tests/StrandDesignTests/ChartTimeTicksTests.swift
abd30fe01da1e7ec62618c53cfb50e2d85ff2272  Packages/StrandDesign/Tests/StrandDesignTests/ChromeContrastTests.swift
e19b6078522aea8436ecfbd243c250060fb74d39  Packages/StrandDesign/Tests/StrandDesignTests/DynamicColorParseOnceTests.swift
4af702548f2b87fd5b372111272bb43ca8a21407  Packages/StrandDesign/Tests/StrandDesignTests/HrGapRunsTests.swift
9aeba889fb1f171370cb6b9832286a0075ec21d1  Packages/StrandDesign/Tests/StrandDesignTests/HrGapSegmentsTests.swift
07f17efc259530c70006ccf2301d7d5ede90af7c  Packages/StrandDesign/Tests/StrandDesignTests/HypnogramTimeLabelTests.swift
2d991958dd65f7246110ec2c356a55b75ffb9125  Packages/StrandDesign/Tests/StrandDesignTests/LaneColorTests.swift
48e84b946ae27a1c3bc6b81f53efdb7e160cc14b  Packages/StrandDesign/Tests/StrandDesignTests/LegibleTextTests.swift
8ab7c0a65c1cd039d6ffb84b892841bc4726a138  Packages/StrandDesign/Tests/StrandDesignTests/MotionTracePeakTests.swift
9360e852f9c18a0b9532d625337b36b9e9854e81  Packages/StrandDesign/Tests/StrandDesignTests/MuscleLoadMapTests.swift
c4a815fc568f4d0ab9ec544d1650e0ae088e9cf0  Packages/StrandDesign/Tests/StrandDesignTests/NoopCardChromeTests.swift
cbf9fba5010b63eeaa607a5834251c31bda52f17  Packages/StrandDesign/Tests/StrandDesignTests/OrganicScoreGeometryTests.swift
2b66e9eb19781748a39491c2d79bf0e2d176e8c1  Packages/StrandDesign/Tests/StrandDesignTests/OrganicScoreMotionFilterTests.swift
275426b3bcf605664c0f02afab326690880f7bc3  Packages/StrandDesign/Tests/StrandDesignTests/OrganicScorePreparationTests.swift
5c2c3d60f0ddedc13603a1d29c3bd6bed31739c3  Packages/StrandDesign/Tests/StrandDesignTests/OrganicScoreVisualModelTests.swift
1a7ca217c1ef662267c8e9ba01261b8b5d789bd4  Packages/StrandDesign/Tests/StrandDesignTests/OverviewHRChartAnnotationTests.swift
4a9910d0d62d1403298e4da61b1d3915ff5fbdc9  Packages/StrandDesign/Tests/StrandDesignTests/PaletteChartStyleTests.swift
d2400bd20d30d823604785ae2822b818ad4a16a0  Packages/StrandDesign/Tests/StrandDesignTests/PlaceholderTests.swift
20d8b870dee322cd93d8c37d0e18f5fbacd80be7  Packages/StrandDesign/Tests/StrandDesignTests/QuietMotionCoverageTests.swift
a0e9f5a4a3763e6eb0f91d9d01869bc1e5342e14  Packages/StrandDesign/Tests/StrandDesignTests/SceneMotifTests.swift
0e6c77c41dea2f4ffe8310af52da0f6f3806ec00  Packages/StrandDesign/Tests/StrandDesignTests/SleepChartStyleTests.swift
4900f25c236eb15923690df005de56f8f3bd1c35  Packages/StrandDesign/Tests/StrandDesignTests/SportColorRoleTests.swift
83657ad3e6bfa37d2d3c316e1a664027e2521d75  Packages/StrandDesign/Tests/StrandDesignTests/StepsBarAxisTests.swift
fcd3c8307662f5823e0f8c7d81c6136fc7e775c3  Packages/StrandDesign/Tests/StrandDesignTests/StrengthWorkoutCompanionTests.swift
e74810d21829e348e8ebc073dfc7e7f70ffbff7d  Packages/StrandDesign/Tests/StrandDesignTests/WindowObscuredGateTests.swift
281e8556b485fc386aee1a923ff2d86b2286aed3  Packages/StrandDesign/Tests/StrandDesignTests/WorkoutTypeIconTests.swift
460daeaf15a98b1a8cc48c0bfe7cf58407f6fcdb  Packages/StrandDesign/tokens.json
b2ef5d5aab530d780e3a9a3e49cdb2d0cb2f4a21  Packages/StrandImport/Package.resolved
a3e2e1f8faf4d3acb5aa01e58aca4963039255fc  Packages/StrandImport/Package.swift
3535982be4217f0214cf1f38b8a75bd82f04f0d7  Packages/StrandImport/Sources/StrandImport/ActivityFileImporter.swift
31284d19e0e2000df6129859d2b3fe5680815281  Packages/StrandImport/Sources/StrandImport/AppleHealthAggregator.swift
2f97b38fd297ab6c9540ee92f8c5d215cc8e2eb5  Packages/StrandImport/Sources/StrandImport/AppleHealthImporter.swift
0058fea0ab3152a413bc96de0b5a30b5c7399369  Packages/StrandImport/Sources/StrandImport/CSVParsing.swift
4867b5f83e8c66f5a554b2df55ddc3e29adfc6bc  Packages/StrandImport/Sources/StrandImport/CorelibsCompat.swift
140dc379ecc25f172ca2d2690d4af2a4f6624303  Packages/StrandImport/Sources/StrandImport/FitParser.swift
ac3f35399a111299e3a0e2500b98464ae21115fd  Packages/StrandImport/Sources/StrandImport/FitbitExportParser.swift
c755c74ef28f1b89f58328815fc4da42c8fb3bcf  Packages/StrandImport/Sources/StrandImport/GarminExportParser.swift
29b1ab9806d20d39d2999904de017230564d5e2c  Packages/StrandImport/Sources/StrandImport/GpxParser.swift
c858c2d7dcd140531d85a5859ab156560efc74d6  Packages/StrandImport/Sources/StrandImport/HealthSleepResolver.swift
555c4a3b7f8ee41fb5cc2f625a33bf8793553931  Packages/StrandImport/Sources/StrandImport/HealthWriteback.swift
38e13a38b41b5cdca18347731284d742d45485e5  Packages/StrandImport/Sources/StrandImport/HevyAPI.swift
851faa59275875234785b6d46236496b5e0fc93b  Packages/StrandImport/Sources/StrandImport/HevyApiParser.swift
e90fc2e87bb38096c9ca562be56f96c925688d51  Packages/StrandImport/Sources/StrandImport/ImportColumnCoverage.swift
7a039e4feb81862a09fbd21aa65e0c46236ef831  Packages/StrandImport/Sources/StrandImport/ImportCoordinator.swift
940b7861cf44bd67fd4bf36426c3d28bb05e7723  Packages/StrandImport/Sources/StrandImport/ImportModels.swift
d3d6259fb89bed2cd7af2779bc2c5098975849e0  Packages/StrandImport/Sources/StrandImport/ImportTrace.swift
2461d86c938d6505e90db5b9c06e72b9faf86ea8  Packages/StrandImport/Sources/StrandImport/LabMarker.swift
162b41619b4e6a3aa50fa39d6d2f8276c7f2e32b  Packages/StrandImport/Sources/StrandImport/LabMarkerCsvImport.swift
2d993a8dd0a1b68d1ee4a59ae53f3aefc5bcd369  Packages/StrandImport/Sources/StrandImport/LabReferenceRanges.swift
78d1fb4c0870463c781dd3fc59eeaea889a2bf40  Packages/StrandImport/Sources/StrandImport/LabReportTextImport.swift
af57e6d02f9221e7b9c852194ddc6f27bf323d2d  Packages/StrandImport/Sources/StrandImport/LiftProgramSheetImporter.swift
e60d4a0fb5a8cbb86f4a5db003cbba6bd4ee31a9  Packages/StrandImport/Sources/StrandImport/LiftingImporter.swift
5dce1fbf63672c8c8b0d76ef10288959cfc9e546  Packages/StrandImport/Sources/StrandImport/MarkerCatalog.swift
b0fbeff4fa2172b7307bcf99afe983e5d8ddd705  Packages/StrandImport/Sources/StrandImport/MuscleGroups.swift
a5b0d1770c619eca0bd99e836611f6455d1dbf89  Packages/StrandImport/Sources/StrandImport/NutritionCsvImport.swift
15d6737ae05b02ae482e1fa0f86b997db6a9e4ae  Packages/StrandImport/Sources/StrandImport/NutritionLabelParser.swift
204f11a1890ab9699dc12014572a0a1cdd01e9f2  Packages/StrandImport/Sources/StrandImport/OuraApiModels.swift
f7e4d12ac4c4b50f037e53c61ddc154091a9070a  Packages/StrandImport/Sources/StrandImport/OuraApiParser+Daily.swift
c205da5cf61c5b18e9820abebb98b36abf4222a5  Packages/StrandImport/Sources/StrandImport/OuraApiParser+Events.swift
7989223765532b15494a123a5fe29dd7fee1af97  Packages/StrandImport/Sources/StrandImport/OuraApiParser.swift
efbca7925e16dabd9c7b98ea68bf6e9f152da0e7  Packages/StrandImport/Sources/StrandImport/OuraExportParser.swift
3bb692ddb5d9f422642f62c4f443c23066fed54b  Packages/StrandImport/Sources/StrandImport/OuraHypnogram.swift
457ff5cc58329b9fef1a47fb10fe2fc0435e71ce  Packages/StrandImport/Sources/StrandImport/RouteExporter.swift
f841ccbc482ff2a7b98c15a997155c2dc763ed87  Packages/StrandImport/Sources/StrandImport/StrandImport.swift
40d9040afab5aa48e2e51f73a1fca57863bfbba0  Packages/StrandImport/Sources/StrandImport/TcxParser.swift
c99cd464b8abcf35f5721e81d1aa46521cc67700  Packages/StrandImport/Sources/StrandImport/WearableExportImporter.swift
b594bc9ed904cd657aea14bbbdd200067a3a8f5e  Packages/StrandImport/Sources/StrandImport/WhoopBiomarkerExportParser.swift
a3e59f5f1c037af51b1b3e8fdb5a6eecc167fe90  Packages/StrandImport/Sources/StrandImport/WhoopCsvExporter.swift
3db451bc3bf473256716c8b8220625c5ab27fe43  Packages/StrandImport/Sources/StrandImport/WhoopDayKeying.swift
2497a461389017f80df43049be58323bf1b0f5a2  Packages/StrandImport/Sources/StrandImport/WhoopExportImporter.swift
5daf371e6967b3bb5c1d42abea7c4f00a97653d4  Packages/StrandImport/Sources/StrandImport/XiaomiBandImporter.swift
6e0326ca46445c992eeb526b88f9b6db60e9c08f  Packages/StrandImport/Sources/StrandImport/XlsxSheet.swift
2999af94bbcbd1ca4cc948e6e19858d075deb490  Packages/StrandImport/Tests/StrandImportTests/ActivityFileImporterTests.swift
4b39b8138e9e27ac393385102fe2a7db48c8b5ef  Packages/StrandImport/Tests/StrandImportTests/AppleHealthAggregatorTests.swift
13d50e5452e12f792815d12748ed9e98ef41fd3a  Packages/StrandImport/Tests/StrandImportTests/AppleHealthImporterTests.swift
8e3b1a8d81d70eea5932e44b28def1db5b09eec8  Packages/StrandImport/Tests/StrandImportTests/HealthSleepResolverTests.swift
df94223ae2d7fcd9e0ec2f23383587f5027ff572  Packages/StrandImport/Tests/StrandImportTests/HealthWritebackTests.swift
bc94d25eda4bdfdda1719b763e42f0feea797b76  Packages/StrandImport/Tests/StrandImportTests/Helpers.swift
9f1d24cf7b5a749858a8448173258a5432008201  Packages/StrandImport/Tests/StrandImportTests/HevyAPITests.swift
27ab07c67ad367e6c61c4c2c3bd8289a2a0b24d1  Packages/StrandImport/Tests/StrandImportTests/HevyApiParserTests.swift
743248aa6ab0092f443842aaba7839f7a1e8bba7  Packages/StrandImport/Tests/StrandImportTests/ImportByteBudgetTests.swift
4284e8ce62e6a2fad8b26bdaf0ee894a63a9d1d9  Packages/StrandImport/Tests/StrandImportTests/ImportColumnCoverageTests.swift
d8835fb6ec6b497628ee4ee9c96e8acc5791d1ab  Packages/StrandImport/Tests/StrandImportTests/ImportCoordinatorTests.swift
efef8ab228969c0dd5875fbf7c2f8eb7aab15366  Packages/StrandImport/Tests/StrandImportTests/ImportTraceTests.swift
f34d110c9c16a38082661f9c9e02e024f6b84168  Packages/StrandImport/Tests/StrandImportTests/LabMarkerCsvImportTests.swift
99f82ec8a5032fde0e424112fa7df93d6012bccf  Packages/StrandImport/Tests/StrandImportTests/LabReferenceRangesTests.swift
5444ddc9fec1436c2480696a608d1e37fdfd64e9  Packages/StrandImport/Tests/StrandImportTests/LabReportTextImportTests.swift
9cd8387378bb8b41952922bc189aaffb855ce406  Packages/StrandImport/Tests/StrandImportTests/LiftProgramSheetImporterTests.swift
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
06ed0c27ea68bfb94b775aa45737c0c3e29c468d  Packages/StrandImport/Tests/StrandImportTests/WearableExportImporterTests.swift
16662a1963ff21adf11470f038dcf09e78e8f5e5  Packages/StrandImport/Tests/StrandImportTests/WhoopBiomarkerExportParserTests.swift
c54ea8dce1baa10568274f630216f7ad47582b60  Packages/StrandImport/Tests/StrandImportTests/WhoopCsvExporterTests.swift
651684a05cbfa1a1fcebaf4a391392bb3f14961e  Packages/StrandImport/Tests/StrandImportTests/WhoopDayKeyingTests.swift
00dd6838764050e53d2774863ef5867a416171f6  Packages/StrandImport/Tests/StrandImportTests/WhoopExportImporterTests.swift
7fd71f4aa0b67b3654826fa409b24a3cf890f4e4  Packages/StrandImport/Tests/StrandImportTests/XiaomiBandImporterTests.swift
d1c35a45e4f1258f4d86239efaa269416e7f42a0  Packages/StrandTraining/Package.swift
3c7900d0b89c5f34d34ccc32488c558ec6b64989  Packages/StrandTraining/Sources/StrandTraining/BlockPrescription.swift
4f1a7e9345a2032093e357bb17b73d4cbba20e7d  Packages/StrandTraining/Sources/StrandTraining/BlockReport.swift
e31b3389f5d084b42383d2d485a22f9c1f8b6aa3  Packages/StrandTraining/Sources/StrandTraining/BundledExerciseCatalog.swift
280e4190d1fa9fbaffd7a3148f16f2e2ce01210b  Packages/StrandTraining/Sources/StrandTraining/ExerciseAnatomyCatalog.swift
a2afe6f842a1f76d4c30b42f534dffdb5f3858f8  Packages/StrandTraining/Sources/StrandTraining/ExerciseCatalogSeed.swift
2c979702e1184c4bb506dfa57348045391e554af  Packages/StrandTraining/Sources/StrandTraining/ExerciseContent.swift
dfa70f5a0116182638349646faebeb7c78bb19d2  Packages/StrandTraining/Sources/StrandTraining/PlanBuilder.swift
ef280d339e82b19dc06769e901569c966875245b  Packages/StrandTraining/Sources/StrandTraining/PlanReview.swift
6ad49478f73847012a89ab992c7320efb32d3952  Packages/StrandTraining/Sources/StrandTraining/PlateCalculator.swift
ccdd99d072a55e60a2dcc03d761f02aeaae55ecd  Packages/StrandTraining/Sources/StrandTraining/ProgressionEngine.swift
254319fcb9e63ca3b9497b3a9d7647ae1be85eaf  Packages/StrandTraining/Sources/StrandTraining/Resources/exercise-catalog.json
839737011c4665c022944d3a3ff532b8a0dfd214  Packages/StrandTraining/Sources/StrandTraining/RoutineEditing.swift
443c0737522cd64c996cbac5bc60a118dc80e653  Packages/StrandTraining/Sources/StrandTraining/RoutineFromWorkout.swift
b170a727597049fd9ca399b466e15e2707333309  Packages/StrandTraining/Sources/StrandTraining/SessionEstimate.swift
f171a714998311de4f11389c80df672077883906  Packages/StrandTraining/Sources/StrandTraining/TrainingBlockState.swift
ac753f8caf408ba01e57ca5ab3e23d465e74857e  Packages/StrandTraining/Sources/StrandTraining/TrainingCatalog.swift
796b7ac5626bb4b56e6803b9606de21d866040ed  Packages/StrandTraining/Sources/StrandTraining/TrainingEquipmentCatalog.swift
bed6eb0d24b1364b9d0efb1f2b6117a6d535cbc7  Packages/StrandTraining/Sources/StrandTraining/TrainingExchange.swift
c573227f34eb15ce9830a16d3ddc5201503fd08f  Packages/StrandTraining/Sources/StrandTraining/TrainingModels.swift
04f67937f000e8b064047ae44985cb303a7c715b  Packages/StrandTraining/Sources/StrandTraining/TrainingPlan.swift
1f28db67008d29642197d6693a30531920f642fa  Packages/StrandTraining/Sources/StrandTraining/TrainingProgram.swift
bec3da2b8dd50bdf4cedb93e47b53a43f63ebed5  Packages/StrandTraining/Sources/StrandTraining/TrainingProgramCatalog.swift
b35cd1f6ed3c7cf87ac3cd71ea3903afcbfd34be  Packages/StrandTraining/Sources/StrandTraining/TrainingRoutineImport.swift
a4c08c0af3dbfdef813d7d79a8078885ea6218bf  Packages/StrandTraining/Sources/StrandTraining/TrainingSources.swift
bbc6ce6a51cbbf676ae415dafdac4759a62d63a1  Packages/StrandTraining/Sources/StrandTraining/WarmupPlanner.swift
779561b4c59926f80964dfc0ddf23962bfabd52e  Packages/StrandTraining/Sources/StrandTraining/WeightIncrement.swift
6789b1a64bcde27a600ce3bf7f05c5c0e2edc17d  Packages/StrandTraining/Sources/StrandTraining/WorkoutEngine.swift
6dce6fa38553320e512f146786d12b1f274da744  Packages/StrandTraining/Sources/StrandTraining/WorkoutSetFlow.swift
ee0e603fe7b1b1438e70d38e253ba32b7fd6bf51  Packages/StrandTraining/Sources/StrandTraining/WorkoutTimerCoordinator.swift
ff03a9178e0e6582aba6b32641af4cb20c843d1b  Packages/StrandTraining/Tests/StrandTrainingTests/BlockPrescriptionTests.swift
f6f7351a655b6b4ed6344d160593455720ef771a  Packages/StrandTraining/Tests/StrandTrainingTests/BlockReportTests.swift
1ae063cfef8430340520de66bcfe030145132062  Packages/StrandTraining/Tests/StrandTrainingTests/BundledExerciseCatalogTests.swift
5365df611bceca7630aa1e2c72313385f1a0072c  Packages/StrandTraining/Tests/StrandTrainingTests/CopySetAndColumnsTests.swift
e24c88659b6fd655b5e38f53fdc32d78189692c7  Packages/StrandTraining/Tests/StrandTrainingTests/ExerciseCatalogIdentityTests.swift
14d5af797c9e3282c7f3c3e9bcb0c1fb967447bd  Packages/StrandTraining/Tests/StrandTrainingTests/ExerciseCatalogSeedTests.swift
fdb1143f76bc000f462dd670e9ae773ad3cd8b6a  Packages/StrandTraining/Tests/StrandTrainingTests/LoadedMeasurementTests.swift
7438be5319bb605feb5a2572ec9f9ca056db2a9b  Packages/StrandTraining/Tests/StrandTrainingTests/PlanBuilderTests.swift
f9c24833a88471952232c0b0eeb55cb8571e321d  Packages/StrandTraining/Tests/StrandTrainingTests/PlanReviewTests.swift
62dff91d6ac88ab8abf158583cce066fcf10246a  Packages/StrandTraining/Tests/StrandTrainingTests/ProgressionApplyTests.swift
ede560c8209785493076c917ff45cb648c9bd62a  Packages/StrandTraining/Tests/StrandTrainingTests/RemoveSetTests.swift
36fc90db0b88270c9c5e64b176a42dc711f70ff4  Packages/StrandTraining/Tests/StrandTrainingTests/RoutineFromWorkoutTests.swift
1acf82b3595942224e14773e812f2a88c94ee836  Packages/StrandTraining/Tests/StrandTrainingTests/RoutineScheduleEditingTests.swift
f7d9642d618a4f75bfc8bc7d45d752d56617d791  Packages/StrandTraining/Tests/StrandTrainingTests/RoutineTargetUpdateTests.swift
bda497e11b7a851cf3c2c640a464854bb627df9e  Packages/StrandTraining/Tests/StrandTrainingTests/StrandTrainingTests.swift
748c37b6e1d3c7af5d76a8d13632d66449dbc04f  Packages/StrandTraining/Tests/StrandTrainingTests/TrainingProgramCatalogTests.swift
54626f4c0f1646d1bb001a5bbe19a342271ff12e  Packages/StrandTraining/Tests/StrandTrainingTests/TrainingProgramTests.swift
5f39fe2f9c18a3846d00a2fd3bc37123ac9f02ba  Packages/StrandTraining/Tests/StrandTrainingTests/TrainingRoutineImportTests.swift
d18fef43ee2653cbe469f1b46a69d03125e30c77  Packages/StrandTraining/Tests/StrandTrainingTests/WorkoutEntryTests.swift
663ca5be68e1d224b7dcfce15288e05592420f30  Packages/StrandTraining/Tests/StrandTrainingTests/WorkoutSetFlowTests.swift
ea7950f075cb275ff9fbc97068e0a6cc34a30df8  Packages/WhoopProtocol/Package.swift
0777fcaee7ba3b6108a28be0dbb972d9c5d12b1c  Packages/WhoopProtocol/Sources/WhoopProtocol/BadClockDiagnostics.swift
f203fb5ec3cecc17d3db9bcd93a2efa2595e8e2e  Packages/WhoopProtocol/Sources/WhoopProtocol/BatteryPackInfo.swift
e4a7d17ee34bc319f465d09d0825566894722924  Packages/WhoopProtocol/Sources/WhoopProtocol/BodyLocationProbe.swift
53fb4ffcf76865ab42607e56409fe5a4a8c770cc  Packages/WhoopProtocol/Sources/WhoopProtocol/ChunkClockDiag.swift
3a05639cdfbea42761339601f6fd19b95371bf0d  Packages/WhoopProtocol/Sources/WhoopProtocol/DataRange.swift
46bb186b8737905a0ae5cb53aa69b80a1ccd0674  Packages/WhoopProtocol/Sources/WhoopProtocol/DeviceConfigReadProbe.swift
fd38279f0c59568e641d9ee1d735ff5a9522183c  Packages/WhoopProtocol/Sources/WhoopProtocol/DeviceConfigWriteGate.swift
11323f72d78cf35773d9e1a382cd8c65cf21ac57  Packages/WhoopProtocol/Sources/WhoopProtocol/DeviceFamily.swift
75991a637c08375e96f359667f7f9cb6f9d9b851  Packages/WhoopProtocol/Sources/WhoopProtocol/EcgCommandAcknowledgement.swift
e23bf9c9de205e8d8ced20a02fd8513257be4b09  Packages/WhoopProtocol/Sources/WhoopProtocol/EcgReadingCompletion.swift
5b7d536da600598c9747d3c3644dd0cf2d8cc236  Packages/WhoopProtocol/Sources/WhoopProtocol/ExtendedBatteryProbe.swift
c0bcb7a3a7eb33942efc977cf4cf907b5809beef  Packages/WhoopProtocol/Sources/WhoopProtocol/FTMSDecode.swift
5442ac93b52d153e4f7ed5d8b1517a76da1911e9  Packages/WhoopProtocol/Sources/WhoopProtocol/FeatureFlagProbe.swift
8c338ff9c4d830337e9278c4bcf8f42da31d7285  Packages/WhoopProtocol/Sources/WhoopProtocol/FirmwareGateDiagnostic.swift
4d62b55a0e556916e90595948039119c55e025f5  Packages/WhoopProtocol/Sources/WhoopProtocol/FitnessSensorDecode.swift
ae929d0af4e5839a80e757a385248d291dd3ea46  Packages/WhoopProtocol/Sources/WhoopProtocol/FrameDiagnostics.swift
03e9bcdb62c2c3d31f3ec2491535722192563a21  Packages/WhoopProtocol/Sources/WhoopProtocol/Framing.swift
7e381685bde9f6102fba26ba17ed590d81bb9100  Packages/WhoopProtocol/Sources/WhoopProtocol/GenericHrProfileGate.swift
404ddc99926eb82d61223f0ba6ce5c93807cb95a  Packages/WhoopProtocol/Sources/WhoopProtocol/HapticClock.swift
c07bcae3715ffc8b65c3b8a5c3eab3b69120f776  Packages/WhoopProtocol/Sources/WhoopProtocol/HapticPayloads.swift
fce5ae417c1ecc4789125c107a14d4109f141fd2  Packages/WhoopProtocol/Sources/WhoopProtocol/HelloIdentityProbe.swift
0c66df3504381abfe928e8686e600529e3cb0532  Packages/WhoopProtocol/Sources/WhoopProtocol/Hex.swift
ee317cafef8499831b8feee3c7ce336cd1a88e3a  Packages/WhoopProtocol/Sources/WhoopProtocol/HistoricalLayoutSupport.swift
feec33d4533e3552fd51b2afdc604a3d19824fdd  Packages/WhoopProtocol/Sources/WhoopProtocol/HistoricalMeta.swift
cc19e39c1f61459e307a2fdd362613ae0e2289ef  Packages/WhoopProtocol/Sources/WhoopProtocol/HistoricalStreams.swift
6c641eadd08b6dc32552fa9f2066cf26dc0e2eb2  Packages/WhoopProtocol/Sources/WhoopProtocol/Interpreter.swift
c32531edd51284f72505820ac0d6178eca8b37ae  Packages/WhoopProtocol/Sources/WhoopProtocol/LiveSessionHaptics.swift
e82886f4a09f8fca679d240fb98742ea147740ea  Packages/WhoopProtocol/Sources/WhoopProtocol/OpticalExperimentAnalysis.swift
1234568a1afa94a9047e2d2c8b23da2593f037b7  Packages/WhoopProtocol/Sources/WhoopProtocol/OuraRedrainCollapse.swift
93cf5af1bd5e11a36b8ff1d4ff8067cabae1c651  Packages/WhoopProtocol/Sources/WhoopProtocol/PostHooks.swift
ba39f05f0bdfb45339a5fb7e14ecbe09d7311ac0  Packages/WhoopProtocol/Sources/WhoopProtocol/PpgHr.swift
d30bb3a5e91749de7627a3c3e534014f514b3f50  Packages/WhoopProtocol/Sources/WhoopProtocol/PuffinCapture.swift
9d058bb270d29337f546674f81899584683aed3e  Packages/WhoopProtocol/Sources/WhoopProtocol/R22Disable.swift
6217864f74604e2e660fc5c95607397ee2b05f04  Packages/WhoopProtocol/Sources/WhoopProtocol/ReTools.swift
0b854df9b43f5666ce5ba936bdbca19e917bbc7f  Packages/WhoopProtocol/Sources/WhoopProtocol/Resources/whoop_protocol.json
6910c43ee3989381a17192b95f442d50fdcbd8f3  Packages/WhoopProtocol/Sources/WhoopProtocol/RrBatchTimestamps.swift
a17a84965a923058b2985cb3e4e6024a612b245d  Packages/WhoopProtocol/Sources/WhoopProtocol/ScanAdvertisementSummary.swift
6220c3a9cd8d1addb30c79b2c1dd67166461e48b  Packages/WhoopProtocol/Sources/WhoopProtocol/Schema.swift
874ab3794f1f2b005c44a8d8c8110ad700d79677  Packages/WhoopProtocol/Sources/WhoopProtocol/SetClockPayload.swift
599f7327cea0444c3db26a66579050995ec4fb07  Packages/WhoopProtocol/Sources/WhoopProtocol/StrapClaim.swift
969397438ad7793a136741332a889e05fad03fcb  Packages/WhoopProtocol/Sources/WhoopProtocol/StrapSharing.swift
22a935fe72d0307f1faba1275baa63fd53533d1e  Packages/WhoopProtocol/Sources/WhoopProtocol/Streams.swift
bc07b5feb8145d5589ac6c2feacc8cbedb1f3fe4  Packages/WhoopProtocol/Sources/WhoopProtocol/Values.swift
ca44572c8a86521b232d580849da12438fc49d45  Packages/WhoopProtocol/Sources/WhoopProtocol/VersionCheck.swift
50d38d5d7e9ab47cdb800283f12a1ef9425b2064  Packages/WhoopProtocol/Sources/WhoopProtocol/Whoop4HelloSerial.swift
053c85730cde3584c962bb528fd4291a71d360a9  Packages/WhoopProtocol/Sources/WhoopProtocol/Whoop5Config.swift
f0f8b84e0d7f2857ec439aa4c3aa6e55ae612c8f  Packages/WhoopProtocol/Sources/WhoopProtocol/Whoop5Ecg.swift
658d74590aefb0d459cbd414c1327a45a3b36c5c  Packages/WhoopProtocol/Sources/WhoopProtocol/Whoop5EcgProbe.swift
2f6419b20054fcc5b3f775149298e4c8ba1822d2  Packages/WhoopProtocol/Sources/WhoopProtocol/Whoop5EcgReading.swift
984fdf6cd19a3ab42ffddcd2a4830879e6a81df7  Packages/WhoopProtocol/Sources/WhoopProtocol/Whoop5RR.swift
b4192317822ad2facb8653f9b27b26e5036dc0b7  Packages/WhoopProtocol/Sources/WhoopProtocol/Whoop5RawImu.swift
001757973605affac389803c5442227d2b330292  Packages/WhoopProtocol/Sources/WhoopProtocol/Whoop5RawOptical.swift
e02877bda28a233720edac42d622a19cac27613b  Packages/WhoopProtocol/Sources/WhoopProtocol/Whoop5Variant.swift
8a6cd729a9b315c047d771d988a08c63486fba6c  Packages/WhoopProtocol/Sources/whoop-decode/main.swift
0a4750c07b0700320dbaba970411b21525a0d7e4  Packages/WhoopProtocol/Sources/whoop-optical-experiment/main.swift
17a3e7a987cb7db2b1b47c6cec04ffa85c92cb64  Packages/WhoopProtocol/Sources/whoop-re/main.swift
20c57f16c946de1bda1e2890917ff12bdfebadb6  Packages/WhoopProtocol/Tests/WhoopProtocolTests/BadClockDiagnosticsTests.swift
b1a2e10e99dde9ae22472471c47504794d28369d  Packages/WhoopProtocol/Tests/WhoopProtocolTests/BatteryPackInfoTests.swift
1363948b38e340e76cd4572fd4b90d181b1e7584  Packages/WhoopProtocol/Tests/WhoopProtocolTests/BiometricStreamsParityTests.swift
4c4ecfd0d20109c05ebae43c8966d8d24c778f09  Packages/WhoopProtocol/Tests/WhoopProtocolTests/BodyLocationProbeTests.swift
fa69c9e30e06f3674dc0381f14a02d42ee5cc4ae  Packages/WhoopProtocol/Tests/WhoopProtocolTests/ChunkClockDiagTests.swift
a1dc11f6c0f7f082498bc3b2a8a9e3133776637e  Packages/WhoopProtocol/Tests/WhoopProtocolTests/DataRangeTests.swift
c8713ef9fd541527ae1ce4418346578755016549  Packages/WhoopProtocol/Tests/WhoopProtocolTests/DecoderOracleTests.swift
c7a723993c9807c1fe4043375e67e162f3d0191a  Packages/WhoopProtocol/Tests/WhoopProtocolTests/DeepCaptureChannelsTests.swift
7a13b6cff4e0e9abd6ca102fb0ec63ab6b0cb596  Packages/WhoopProtocol/Tests/WhoopProtocolTests/DeviceConfigReadProbeTests.swift
f59effe3c8cd7a951643baaf4dcdaad378885d2a  Packages/WhoopProtocol/Tests/WhoopProtocolTests/DeviceConfigWriteGateTests.swift
a6390ec5b9688c9ef7a7e2f6f9810c86519949b8  Packages/WhoopProtocol/Tests/WhoopProtocolTests/DeviceFamilyFramingTests.swift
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
b75ba014b1511ed9ffe71948ae0fd7c970cfbea7  Packages/WhoopProtocol/Tests/WhoopProtocolTests/FrameIntegrityTests.swift
8e3804c7414055ed96b7376410a057e068c26d5a  Packages/WhoopProtocol/Tests/WhoopProtocolTests/FramingTests.swift
bed4d97fb7b016923ef71e2e739219c3348d735c  Packages/WhoopProtocol/Tests/WhoopProtocolTests/GenericHrProfileGateTests.swift
30f5a4843d96c9a14047850d7cc7e21138e151bc  Packages/WhoopProtocol/Tests/WhoopProtocolTests/HapticClockTests.swift
e429cf1f646117efead3db16c74db28f33687879  Packages/WhoopProtocol/Tests/WhoopProtocolTests/HelloIdentityProbeTests.swift
0a7d7213bac684792bdc9ddc8814ccdf7c10941a  Packages/WhoopProtocol/Tests/WhoopProtocolTests/HexTests.swift
185de527501b460a744c73f3de43de747ea43116  Packages/WhoopProtocol/Tests/WhoopProtocolTests/HistoricalLayoutSupportTests.swift
642537f83621db469b4cc59f4e4167e100121ae6  Packages/WhoopProtocol/Tests/WhoopProtocolTests/HistoricalMetaTests.swift
471c15af28b5fd29980e5ee9bf237a828fa573b4  Packages/WhoopProtocol/Tests/WhoopProtocolTests/HistoricalStreamsParityTests.swift
0912c36cd1b5069e80479a624dc199d9f522a5e0  Packages/WhoopProtocol/Tests/WhoopProtocolTests/HistoricalTimestampGateTests.swift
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
cd312a9d8f8206b35c47ca28f9f0e454e2aff74b  Packages/WhoopProtocol/Tests/WhoopProtocolTests/ReassemblerTests.swift
a58619a1df1d0b53fc394a0d8f0faf0cdf62ea7d  Packages/WhoopProtocol/Tests/WhoopProtocolTests/RegistryModelFamilyTests.swift
5d50d38de0da01a2fb3300c2b4b1a1be0b18a86a  Packages/WhoopProtocol/Tests/WhoopProtocolTests/RejectedHistoryTests.swift
0ff861a11143c9895298aa6465adfc0ccc9284d6  Packages/WhoopProtocol/Tests/WhoopProtocolTests/Resources/biometric_streams_golden.json
0cf9e396f56135681ad9a0de7a496ec2fc6bbac1  Packages/WhoopProtocol/Tests/WhoopProtocolTests/Resources/decoder_oracle.json
0429b1c3eb596754bed240969d752efd4205765b  Packages/WhoopProtocol/Tests/WhoopProtocolTests/Resources/frame_integrity_oracle.json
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
9d1ac30a56c552a2dcb7979db20fc8f77d4f4907  Packages/WhoopProtocol/Tests/WhoopProtocolTests/UnmappedHistoricalLayoutTests.swift
a99f7d14031f878f82b6bcd0432035db3feca293  Packages/WhoopProtocol/Tests/WhoopProtocolTests/ValuesTests.swift
72676950434a5a9011f8aa6bf16c3b38198486a2  Packages/WhoopProtocol/Tests/WhoopProtocolTests/VersionCheckTests.swift
7122ab0fadb0ede6df01712fccced3ff4c85b3b4  Packages/WhoopProtocol/Tests/WhoopProtocolTests/Whoop4HelloSerialTests.swift
ab5a596efa677ba7126aa9c5e28a49dd10b44146  Packages/WhoopProtocol/Tests/WhoopProtocolTests/Whoop4HistoricalV24HardwareTests.swift
c5bad91e4324bbf0228b6091230d14976fc020d1  Packages/WhoopProtocol/Tests/WhoopProtocolTests/Whoop4HistoricalV25PpgTests.swift
91d60dc75601114cdeb4f070adcb0b514d1c1744  Packages/WhoopProtocol/Tests/WhoopProtocolTests/Whoop4HistoricalV25Tests.swift
9ec783eb25f9d95102e395e85d4b9b087f435633  Packages/WhoopProtocol/Tests/WhoopProtocolTests/Whoop4ResponseResultTests.swift
2cc6376748114d9d90bfc95344d07a591f07a179  Packages/WhoopProtocol/Tests/WhoopProtocolTests/Whoop5CommandResponseTests.swift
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
1f537d73094972139f3fc15f62dba2d8fc68d2ce  Packages/WhoopProtocol/Tests/WhoopProtocolTests/Whoop5RawOpticalTests.swift
fc3fc0aab96a17a631fa2452a5f8d1f769eb89b0  Packages/WhoopProtocol/Tests/WhoopProtocolTests/Whoop5RealtimeTests.swift
3ec73fb17d642cfc8e13cdcf7805ed64e8fd4807  Packages/WhoopProtocol/Tests/WhoopProtocolTests/Whoop5VariantTests.swift
fd559f8d7ebcc3b6fe4c77adf6ff47690b9ba2ac  Packages/WhoopStore/Package.resolved
ac407dbc43b2a97af0842c77e2a77074565511e0  Packages/WhoopStore/Package.swift
4c4075a24420cd976b3bb92b9322927a45039556  Packages/WhoopStore/Sources/WhoopStore/ActivityCandidateStore.swift
55eee19fce499aab3e53b4896a5d58beb86da73c  Packages/WhoopStore/Sources/WhoopStore/ActivitySuggestionAnswerStore.swift
fcaf277a1500c31b7119223ea1e502aaddb7fcb2  Packages/WhoopStore/Sources/WhoopStore/AnalysisInputRevision.swift
42e256a6499eb53bd7324f138c21bd44a19c7635  Packages/WhoopStore/Sources/WhoopStore/AppleStepHourStore.swift
9d065afa0b3d085dd228dc3698f99bfd9a1f1703  Packages/WhoopStore/Sources/WhoopStore/BackupProvenance.swift
81a7ad60a447c982a6d300eaba99351b83b38961  Packages/WhoopStore/Sources/WhoopStore/BackupSettings.swift
53fb4d36289ef41fd78b255a92565431b659ad90  Packages/WhoopStore/Sources/WhoopStore/BackupSnapshot.swift
d92f7225ba8db35ca3977df11227f5ab3cc086fd  Packages/WhoopStore/Sources/WhoopStore/BodyWeightStore.swift
4553bb7a10216c930bc9ebfa7c99b94b13bb68a7  Packages/WhoopStore/Sources/WhoopStore/ClockRef.swift
47b9d204652a6d4117dc014f901258c228c0ff6a  Packages/WhoopStore/Sources/WhoopStore/Cursors.swift
cde946384ceb3d3943d16d14349334f5da53ef59  Packages/WhoopStore/Sources/WhoopStore/Database.swift
ee8a2c0899aa8e7244621d48f41f2e9854c9dc0b  Packages/WhoopStore/Sources/WhoopStore/DatabaseIntegrity.swift
5b2d2f78168823c1b865b60ba6be415307ab1685  Packages/WhoopStore/Sources/WhoopStore/DayScanFingerprint.swift
24970ed3cb886702871da5f117b27ad7a769bfe7  Packages/WhoopStore/Sources/WhoopStore/DeviceBrandCatalog.swift
e7f1dd41ceb6365d0df4b5d13c336c067dcc1c10  Packages/WhoopStore/Sources/WhoopStore/DeviceRegistryStore.swift
c00c246d525a31a76261c0f536be95cef7b639a3  Packages/WhoopStore/Sources/WhoopStore/DismissedSleepSpans.swift
5a98f5f69af564d7a5792f46067dd4182ce38413  Packages/WhoopStore/Sources/WhoopStore/EcgReadingStore.swift
5e253cca2603b5ed3253dcf5a9335fe85a8f51fa  Packages/WhoopStore/Sources/WhoopStore/EnergyCalibrationModelStore.swift
83825c88c804c43cdc4192277d08211617987834  Packages/WhoopStore/Sources/WhoopStore/EnergyCalibrationStore.swift
19e0ef8af66a92dd9dd1f54c3e7c72e462672812  Packages/WhoopStore/Sources/WhoopStore/FoodLogStore.swift
0ee0189943b0664e6b2411d18a84c5c791b0064f  Packages/WhoopStore/Sources/WhoopStore/GoalPreferenceState.swift
e2698bee8f6a6048c80fc7e747363369aef19a4b  Packages/WhoopStore/Sources/WhoopStore/HealthBodyMeasurementsStore.swift
4607902b980d5f6dddd24c9c378af6249b674f84  Packages/WhoopStore/Sources/WhoopStore/HealthImportSnapshotStore.swift
bbe88f7d332acba8e071f7d63d1da9efc6b9effe  Packages/WhoopStore/Sources/WhoopStore/HealthSyncState.swift
8a446c756561e02065a2324382fc9fb84aa1e0ec  Packages/WhoopStore/Sources/WhoopStore/HealthSyncStore.swift
1cac1fbf5f9fbf50c12fe2bd5188458770bb6631  Packages/WhoopStore/Sources/WhoopStore/HevyModels.swift
97cf075247fc9e6def6552785a11e0f714f2cc02  Packages/WhoopStore/Sources/WhoopStore/HevyStore.swift
6d921cd892a90d1715267dd4fc34fcdecece94d9  Packages/WhoopStore/Sources/WhoopStore/HostInputLanes.swift
98a37f692b897917e22943e566f83acabb96b5fd  Packages/WhoopStore/Sources/WhoopStore/HostInputOwnership.swift
d955bf361eb6d9cf9b7220748c2f71a40e4468e8  Packages/WhoopStore/Sources/WhoopStore/HypnogramCoverage.swift
8bfa21ee6e8382a4a3ca1f14cd9df6174124ba30  Packages/WhoopStore/Sources/WhoopStore/JournalWorkoutAppleCache.swift
f5f8fc9305b94e218111cf5ee99e2975fe65dfec  Packages/WhoopStore/Sources/WhoopStore/LabMarkerStore.swift
268b5e33de39799692c5d6545cb79855ab910ae5  Packages/WhoopStore/Sources/WhoopStore/LiftLogStore.swift
68d6f6e4d963cce9f4ebe9a9e8525a154ecd74c9  Packages/WhoopStore/Sources/WhoopStore/LiftMuscle.swift
7d9181ef1681cb73b259440541e6df9927982397  Packages/WhoopStore/Sources/WhoopStore/LiveSessionStore.swift
68ed7adb53dbd31eed60cb5bc1a5ae90b8f9b744  Packages/WhoopStore/Sources/WhoopStore/MetricSeriesStore.swift
fe3dfe680fdfa145f44c737a80e20c5bf0ffdab4  Packages/WhoopStore/Sources/WhoopStore/MetricsCache.swift
13e36dec4524a21d2a3b6a59fd5ab44ec07dfe05  Packages/WhoopStore/Sources/WhoopStore/MuscleRecoveryStore.swift
9d6f5a2ba8853c8405facc7804dbea4e55e15fa9  Packages/WhoopStore/Sources/WhoopStore/NativeTrainingStore.swift
77cb662edcb8167c6d2836da10e5b294e6e94b85  Packages/WhoopStore/Sources/WhoopStore/OuraActivityDumpLine.swift
4ac6aa15f083c65e49c69cc1e592bedae409d67b  Packages/WhoopStore/Sources/WhoopStore/OuraMotionDumpLine.swift
617d7b3ca6f213af32643c88412a9db975b13ae6  Packages/WhoopStore/Sources/WhoopStore/OuraRawDumpLine.swift
3154a837e095986b65b99c9fdb8054127af04451  Packages/WhoopStore/Sources/WhoopStore/OuraRawStore.swift
723887d56a7193c06d14a51190ee95a40b742b72  Packages/WhoopStore/Sources/WhoopStore/OuraRealStepsDumpLine.swift
da46bed2aecd7b0698efbbe622822ff3b53180ad  Packages/WhoopStore/Sources/WhoopStore/OuraRespScale.swift
5e1d62c50f61e02bbb968c67d8f43997123541a3  Packages/WhoopStore/Sources/WhoopStore/OuraRingEpochScan.swift
d134ce00cebfd8ca7884b0a421df49fb746eca9c  Packages/WhoopStore/Sources/WhoopStore/OuraSerialIdentity.swift
d7376d54468d0f1f08ee2a36fba1159cd45019e5  Packages/WhoopStore/Sources/WhoopStore/OuraSidecarGenerations.swift
a8de0e8cde3d65c65411cde8c6b71234f54bf34d  Packages/WhoopStore/Sources/WhoopStore/OuraSleepSessionMapping.swift
4f35988de6a08a30ff893f2b2b7701697c90252a  Packages/WhoopStore/Sources/WhoopStore/OuraStreamMapping.swift
70445f329e1b4ede7b5b6df090d5d21a7b08f79b  Packages/WhoopStore/Sources/WhoopStore/PairedDevice.swift
1a361430ffeb221ac823c1e25ee2c3b3aa4b872a  Packages/WhoopStore/Sources/WhoopStore/RRTransportReconciler.swift
c717bac61eeef8fa0a530536e8e341fa476dd530  Packages/WhoopStore/Sources/WhoopStore/RawOutbox.swift
a5ff84963bb98eb2e5571eb62d539cfab6fcbfaa  Packages/WhoopStore/Sources/WhoopStore/Reads.swift
a919dfb104acfd5533469794d2195c3bbc8d407b  Packages/WhoopStore/Sources/WhoopStore/RestoredStrapIdentity.swift
9416f8966eb831919c0d8ed454516d75e602ca7e  Packages/WhoopStore/Sources/WhoopStore/RoomStoreAdoption.swift
ce0431767c559e30bcd8b45870a163bb0354d4c4  Packages/WhoopStore/Sources/WhoopStore/ScoreInputProvenanceStore.swift
d55d851927eecd33b6a850333cc60ffd712244ac  Packages/WhoopStore/Sources/WhoopStore/SleepMerge.swift
9123ed83d88a18088b491977ee1d13ecbd985b71  Packages/WhoopStore/Sources/WhoopStore/SleepSessionDedup.swift
492d2390c7fd4028d04119b9649c1c50593e09b5  Packages/WhoopStore/Sources/WhoopStore/SourceIdentity.swift
6920f50cda105e9e48f0f6e2150de615fce7b0f7  Packages/WhoopStore/Sources/WhoopStore/StandardHRMapping.swift
866a60d421fc0e26cef177ff27841bc04ed89eaf  Packages/WhoopStore/Sources/WhoopStore/StepMinuteReads.swift
0b824ef54626603c032ccd69284d1448dfd8ed09  Packages/WhoopStore/Sources/WhoopStore/StoreProbeCounts.swift
1f61b6fcf7d017fb7694b2d94ac64f95d5caca46  Packages/WhoopStore/Sources/WhoopStore/StreamStore.swift
b4d47483594db0fb5299b9caf75cbdf32bc85792  Packages/WhoopStore/Sources/WhoopStore/TimestampHeal.swift
e1daccaa0c2d7ed6b6d0984d397d20308c96efaa  Packages/WhoopStore/Sources/WhoopStore/TrainingExerciseAnatomyAliasStore.swift
88faae3893d3992e164eda181f2e0e637158d346  Packages/WhoopStore/Sources/WhoopStore/TrainingProgramStore.swift
6f222775c36b10b9f6a0988126df4769946cfd99  Packages/WhoopStore/Sources/WhoopStore/TrainingSessionLoadStore.swift
be38ad5f4a5c685dd1027c0d77e692eeee026e26  Packages/WhoopStore/Sources/WhoopStore/TrainingSessionRatingStore.swift
dc42671824eaa803a93ede8d941ca1e741fe4e42  Packages/WhoopStore/Sources/WhoopStore/TrainingSessionStore.swift
18eb7b73b571393920e5b7503c9c94d8aebb9a07  Packages/WhoopStore/Sources/WhoopStore/UpstreamMigrationBridge.swift
f424dab22a61242b1f3ec3de93793eb02f35e7bc  Packages/WhoopStore/Sources/WhoopStore/V18Aux.swift
1702aea37cf2dcc70d00454cdc7cc63303cc78df  Packages/WhoopStore/Sources/WhoopStore/Whoop5RRReadPolicy.swift
a877592b4a295ab3168ce819c2765521befeb7ea  Packages/WhoopStore/Sources/WhoopStore/WhoopDailyEnergyStore.swift
95b95b62c8021796b8d38b4ebcec620c22c7d0c4  Packages/WhoopStore/Sources/WhoopStore/WhoopLiveCapabilities.swift
b8a067b0c6c281a4e64a9f4abf3e9f2e880451c9  Packages/WhoopStore/Sources/WhoopStore/WhoopRowFold.swift
5f97b1e7448b79631e959b6c643b926dcf45e21a  Packages/WhoopStore/Sources/WhoopStore/WhoopSerialIdentity.swift
27247f3eade5317b3b40360ff1926680e00641a9  Packages/WhoopStore/Sources/WhoopStore/WhoopStore.swift
a726bda0042cd6146b8d585fb1afa3194d4ece0d  Packages/WhoopStore/Sources/WhoopStore/WorkoutElevationStore.swift
b271391da4a2a63eb9e3781bde744a0f9495ae05  Packages/WhoopStore/Sources/WhoopStore/WorkoutEnergySourceStore.swift
4f8e257df0b6b1b23249ec866e411678134b1017  Packages/WhoopStore/Sources/WhoopStore/WorkoutHeartRateFillStore.swift
e0197e13d95e70c8fd3e9cf747f3888caebf5216  Packages/WhoopStore/Sources/WhoopStore/WorkoutRecordingStore.swift
28a941f205b2cb81ae018e88d80347aecf89d9e7  Packages/WhoopStore/Tests/WhoopStoreTests/ActivityCandidateStoreTests.swift
1eac8fdc07f34078dbf93c083e9ec9c10bd97f87  Packages/WhoopStore/Tests/WhoopStoreTests/ActivitySuggestionAnswerStoreTests.swift
b457ded32e138d881f31d18e7a3e67026a647c70  Packages/WhoopStore/Tests/WhoopStoreTests/AnalysisInputChangeTests.swift
8b3989a0006f30a2ccdc33302d5d7b2f066226d2  Packages/WhoopStore/Tests/WhoopStoreTests/AndroidDaoColumnsTests.swift
a3bedb49cbf7958ac4776e11c0d46d6dc27e9949  Packages/WhoopStore/Tests/WhoopStoreTests/AppleStepHourStoreTests.swift
823ae93522f925f655b940f64d6655721556b022  Packages/WhoopStore/Tests/WhoopStoreTests/BackupProvenanceTests.swift
855655e37c4e14f678fb88af5dd14bfcc3cab588  Packages/WhoopStore/Tests/WhoopStoreTests/BackupSettingsTests.swift
aea9545713bd0b2a444ec4f1924ef10466e06f75  Packages/WhoopStore/Tests/WhoopStoreTests/BiometricStreamTests.swift
3f1196a812c179c6b85b5ecc360c6fcd5b0f87f9  Packages/WhoopStore/Tests/WhoopStoreTests/BodyWeightStoreTests.swift
e0b2decdf62a8153ab152c7ce855453b28d79413  Packages/WhoopStore/Tests/WhoopStoreTests/CursorConditionalWriteTests.swift
da919771901ea87ba13d608011a646f05b50b843  Packages/WhoopStore/Tests/WhoopStoreTests/CursorTests.swift
752601e119be70610e8e31803ecf6fabc8ebfb5b  Packages/WhoopStore/Tests/WhoopStoreTests/DailyMetricLastVitalsDayTests.swift
756f592a7210e5b72dce3569563857cba1b830b9  Packages/WhoopStore/Tests/WhoopStoreTests/DailySkinTempAbsoluteTests.swift
01d3244be1714de196ab90ecb719fb892a08dd08  Packages/WhoopStore/Tests/WhoopStoreTests/DatabaseIntegrityTests.swift
c50eccfa60b2dcaa48d4bdacab5136d3a627f2cb  Packages/WhoopStore/Tests/WhoopStoreTests/DatabasePoolConcurrencyTests.swift
0fb02ab19d11235f231f422fefa65dcdd0c2dc16  Packages/WhoopStore/Tests/WhoopStoreTests/DayScanFingerprintTests.swift
1fcc9e40385d0a61b5bbb93d5ffc191c64887e5f  Packages/WhoopStore/Tests/WhoopStoreTests/DayScanReuseEquivalenceTests.swift
1f45117dac26ee69c7af508e8d6acdc64be6ab91  Packages/WhoopStore/Tests/WhoopStoreTests/DayStreamFingerprintOneWalkTests.swift
25f4f8819cbfaf4f3e5d9570ac0f007b8c085986  Packages/WhoopStore/Tests/WhoopStoreTests/DeepCaptureChannelsTests.swift
baa0c8025be627857f7c0c0eb4db5b8fbe1af686  Packages/WhoopStore/Tests/WhoopStoreTests/DeviceBrandCatalogTests.swift
eadaf8d3c018e697277a25e62debb7a27202e8a8  Packages/WhoopStore/Tests/WhoopStoreTests/DeviceRegistryStoreTests.swift
2f64fef06063e7a830691cdbc8425134d5e403ed  Packages/WhoopStore/Tests/WhoopStoreTests/DismissedSleepDedupInteractionTests.swift
2227077103cc790a67fd6165efba3c2af6491b46  Packages/WhoopStore/Tests/WhoopStoreTests/DismissedSleepSpansTests.swift
a5acdbc2e4538079055e2a1c0205f7cd3010630d  Packages/WhoopStore/Tests/WhoopStoreTests/EcgReadingStoreTests.swift
b387d7780496bace468b198cf2f2a3d738f46029  Packages/WhoopStore/Tests/WhoopStoreTests/EcgWaveformSampleTests.swift
276332deeab245c092357d291ee25af6df5d0a17  Packages/WhoopStore/Tests/WhoopStoreTests/EnergyCalibrationModelStoreTests.swift
099afcf1690d6019aca9606d01607315be53eace  Packages/WhoopStore/Tests/WhoopStoreTests/EnergyCalibrationStoreTests.swift
1b60e1a63f57fa2735f4f72af81f301f109f77ff  Packages/WhoopStore/Tests/WhoopStoreTests/FoodLogStoreTests.swift
743201b7f6fc97401813d845d97b31584ce5907c  Packages/WhoopStore/Tests/WhoopStoreTests/ForeignDatabaseQuarantineTests.swift
71c33537c4fafa47eafa558d274822753492ba8b  Packages/WhoopStore/Tests/WhoopStoreTests/GoalPreferenceStateTests.swift
20c38a42622d1c9cd5a976642660d95792bd9800  Packages/WhoopStore/Tests/WhoopStoreTests/GravityWitnessTests.swift
b813397745133ace3a677878c87eb11385d68f78  Packages/WhoopStore/Tests/WhoopStoreTests/HealthSyncStoreTests.swift
59718f912da7721ed274397e5edc92697bcc6592  Packages/WhoopStore/Tests/WhoopStoreTests/HevyMuscleGroupTaxonomyTests.swift
f56c054c610a11a0260b1224dae37284686db6b4  Packages/WhoopStore/Tests/WhoopStoreTests/HevyStoreTests.swift
f2454b56083b414a6d147087244d129fe4e1780a  Packages/WhoopStore/Tests/WhoopStoreTests/HostInputLanesTests.swift
7dac46608f4bd99dadf794d6b9ebc2236917423f  Packages/WhoopStore/Tests/WhoopStoreTests/HostInputOwnershipTests.swift
c6682befe3b1f1ba6f081bab0d886ded47ec690f  Packages/WhoopStore/Tests/WhoopStoreTests/HypnogramCoverageTests.swift
c35754065f836b7ecb2dec052e04479a2b10bd7b  Packages/WhoopStore/Tests/WhoopStoreTests/InsertTests.swift
5b627810cac891e4b5c95a93af514407cc125849  Packages/WhoopStore/Tests/WhoopStoreTests/JournalWorkoutAppleCacheTests.swift
09e0388ac2d189b50a725a09ec1eecca67c7b485  Packages/WhoopStore/Tests/WhoopStoreTests/LabMarkerStoreTests.swift
5d93d3e475f6662c5b6a9a3f2b91a9f62d2566d7  Packages/WhoopStore/Tests/WhoopStoreTests/LatestSampleTests.swift
7d701cc052aa44ab6f072b4733bb2b16e814ab27  Packages/WhoopStore/Tests/WhoopStoreTests/LiftLogStoreTests.swift
ef01e832157649adc0b27695589a89d0f48b031e  Packages/WhoopStore/Tests/WhoopStoreTests/LiveSessionStoreTests.swift
ce9cbdb1b08d5383c905605ca4972e00be6c3472  Packages/WhoopStore/Tests/WhoopStoreTests/MetricSeriesStoreTests.swift
0af3a7068704e778a0e0d7700385347cbffdc7d5  Packages/WhoopStore/Tests/WhoopStoreTests/MetricsCacheTests.swift
9cb1bd11393d904e04bea07cd6d4636818317d3e  Packages/WhoopStore/Tests/WhoopStoreTests/MigrationTests.swift
0b5acba21e348ad535747d92c276f918d131f585  Packages/WhoopStore/Tests/WhoopStoreTests/MuscleRecoveryStoreTests.swift
34710bcc241853590519efc54f8f7e46e25529d1  Packages/WhoopStore/Tests/WhoopStoreTests/NativeCompletionRatingTests.swift
3e970c60152f1f71eeaf32d8d577840b1cbf2215  Packages/WhoopStore/Tests/WhoopStoreTests/NativeTrainingStoreTests.swift
79ee1f8136e2155d3cacce8f46bc32b4ac514067  Packages/WhoopStore/Tests/WhoopStoreTests/OuraActivityDumpLineTests.swift
77a4558cecca4a223f12617d318b2e214bdaee0a  Packages/WhoopStore/Tests/WhoopStoreTests/OuraMotionDumpLineTests.swift
4a728455f5c0fd2d3a19222ff8e84e41624054ec  Packages/WhoopStore/Tests/WhoopStoreTests/OuraRawDumpLineTests.swift
843261d94e2156cbf9ef7be1c1eae2c0e44a4794  Packages/WhoopStore/Tests/WhoopStoreTests/OuraRawStoreTests.swift
badfe2816ac214ee5c8fcd50c1fcfe9e2886721a  Packages/WhoopStore/Tests/WhoopStoreTests/OuraRealStepsDumpLineTests.swift
1f8edae98e5414d6d18a01dd187863a9d4538736  Packages/WhoopStore/Tests/WhoopStoreTests/OuraRespScaleTests.swift
f3a53a1d14a94a8577906ae7f7acec109986cb1f  Packages/WhoopStore/Tests/WhoopStoreTests/OuraRingEpochScanTests.swift
dbad703941e92fb4d9f3a29f8b3245f237bac932  Packages/WhoopStore/Tests/WhoopStoreTests/OuraSerialIdentityTests.swift
7ea6ff4727e563a892f60b1f7847af3df6f831d3  Packages/WhoopStore/Tests/WhoopStoreTests/OuraSidecarGenerationsTests.swift
541038e3568f122086434ed5f1e3f5185e3f4356  Packages/WhoopStore/Tests/WhoopStoreTests/OuraSleepSessionMappingTests.swift
37d47fbcddbecf753d99bbbc57a1854d69d135a8  Packages/WhoopStore/Tests/WhoopStoreTests/OuraStreamMappingTests.swift
15ee37a58894c7c00e7870607f718813bf4f5e7c  Packages/WhoopStore/Tests/WhoopStoreTests/PairedDeviceTests.swift
32f18b290fcd6868fb3b484f140ac8f5e9bd1b17  Packages/WhoopStore/Tests/WhoopStoreTests/PpgHrSampleTests.swift
97972c93794028dc2622f8abcea6254b1a017bdc  Packages/WhoopStore/Tests/WhoopStoreTests/PpgWaveformSampleTests.swift
97b624e0a9291441a49f9a6897e6e32576f12964  Packages/WhoopStore/Tests/WhoopStoreTests/PruneTests.swift
313f977cf403748f1a38abc907bd3cd465ce1bf5  Packages/WhoopStore/Tests/WhoopStoreTests/RRTransportReconcilerTests.swift
0f7105cb053b83c7e06dbe622317c49500239ae6  Packages/WhoopStore/Tests/WhoopStoreTests/RawOutboxTests.swift
2f2221652ed9bad1a9eade4fc6ec0b665303f416  Packages/WhoopStore/Tests/WhoopStoreTests/ReadOnlyStoreTests.swift
a32a8cd9687c230416fcbe7744c53c01322260f4  Packages/WhoopStore/Tests/WhoopStoreTests/ReadTests.swift
4baed4dc9ecfeb26db1a063bc3697f9e24bdaddd  Packages/WhoopStore/Tests/WhoopStoreTests/Resources/schema_oracle.json
ec73b0b84447b2a82a102f0f757c22f4158275f1  Packages/WhoopStore/Tests/WhoopStoreTests/Resources/upstream_v11_5_0_store.sql
71f54ce0ba4767b408e2b0b87d72bf33fd04780f  Packages/WhoopStore/Tests/WhoopStoreTests/Resources/upstream_v11_7_0_store.sql
6fe06f34acf5e49367f4a4205c5d099b3246493f  Packages/WhoopStore/Tests/WhoopStoreTests/RoomStoreAdoptionTests.swift
aebc876c9a85fb22461463a82126f806b57a0f11  Packages/WhoopStore/Tests/WhoopStoreTests/RrFutureQuarantineTests.swift
3ef48cd3b7a7362f01b6b8b02b5993a56d382d45  Packages/WhoopStore/Tests/WhoopStoreTests/RrSourceChannelTests.swift
88cbf9c87eb987b4d9cb462de9d78933aa56db6e  Packages/WhoopStore/Tests/WhoopStoreTests/ScaffoldTests.swift
2673ebf8d3bde368b4b49f0d518f9243a8d0d99a  Packages/WhoopStore/Tests/WhoopStoreTests/SchemaOracleTests.swift
38499cac8a7ae0f43ea420c33975ba0deffa05ca  Packages/WhoopStore/Tests/WhoopStoreTests/ScoreInputProvenanceStoreTests.swift
fe48bb19100982915cc3c7f67d845b92ab173797  Packages/WhoopStore/Tests/WhoopStoreTests/SensorWriteSeqTests.swift
90c65607f410c9c499ab7622764f82e3e4e052dd  Packages/WhoopStore/Tests/WhoopStoreTests/SleepDeleteUndoStoreTests.swift
0c5f4b23df2fa7e0f43744c94b3591bff383af59  Packages/WhoopStore/Tests/WhoopStoreTests/SleepMergeTests.swift
af3bf14d8dd34ed93cfb4457b78c218df7ab0a23  Packages/WhoopStore/Tests/WhoopStoreTests/SleepMotionStateTests.swift
eeb5859f1b4847e3f072e6e43bac1ec9eb714d23  Packages/WhoopStore/Tests/WhoopStoreTests/SleepSessionDedupTests.swift
20dddd32c0c90a780b0095b6434e340e1b846586  Packages/WhoopStore/Tests/WhoopStoreTests/SleepStateSampleTests.swift
05bc1bf87af894e88f824a7154a07a7dd234051c  Packages/WhoopStore/Tests/WhoopStoreTests/SourceIdentityTests.swift
ef930de74b5589fed812503adf37955e1cbc281f  Packages/WhoopStore/Tests/WhoopStoreTests/StandardHRMappingTests.swift
e5da67ae106b925ab52750a8ea14ce0d58abfd19  Packages/WhoopStore/Tests/WhoopStoreTests/StepSampleTests.swift
7417fa8e8e57cee335d298b019f7c9311583e260  Packages/WhoopStore/Tests/WhoopStoreTests/StoreProbeCountsTests.swift
78107de755b9617b90ce7469a66a8b58ef28a1b8  Packages/WhoopStore/Tests/WhoopStoreTests/SupersededDetectedSleepTests.swift
02e62958e8d0262046d9a00a77b793709356021a  Packages/WhoopStore/Tests/WhoopStoreTests/TimestampHealTests.swift
862b4dddefdeac236db0a0b8b99fa01b7a4ad03c  Packages/WhoopStore/Tests/WhoopStoreTests/TrainingExerciseAnatomyAliasStoreTests.swift
e89766912fa2c4bf74cf97cb1a095f42dd563478  Packages/WhoopStore/Tests/WhoopStoreTests/TrainingProgramStoreTests.swift
089b127542aa1fd6f39a9693d3ae6e3dc31e8c3a  Packages/WhoopStore/Tests/WhoopStoreTests/TrainingSessionLoadStoreTests.swift
7718c27d3be69904ca3106c951543a3cf2cf3673  Packages/WhoopStore/Tests/WhoopStoreTests/TrainingSessionRatingStoreTests.swift
18e2cd96858288c2703a742c9457d41cf7632c14  Packages/WhoopStore/Tests/WhoopStoreTests/TrainingSessionStoreTests.swift
4da051ccd83a57963e2aff78fdabfdd30aa4f2de  Packages/WhoopStore/Tests/WhoopStoreTests/UpstreamStoreUpgradeTests.swift
226239bed17469da48df5570304fbaab4da901df  Packages/WhoopStore/Tests/WhoopStoreTests/Whoop5RRStoreTests.swift
3f309bc43bd8ffe81b34d72c220f1efe9344f180  Packages/WhoopStore/Tests/WhoopStoreTests/Whoop5RrFillTests.swift
ddd5fe7902351f62dab5cac087e5333794fda963  Packages/WhoopStore/Tests/WhoopStoreTests/WhoopDailyEnergyStoreTests.swift
6935dc80e4b96e09eace9b9be09584be9aa6b26f  Packages/WhoopStore/Tests/WhoopStoreTests/WhoopLiveCapabilitiesTests.swift
a0ebfd4479f6bb435b7b7678c6d1330fd4ed912b  Packages/WhoopStore/Tests/WhoopStoreTests/WhoopRowFoldTests.swift
00455f8b29bb8687059051fb0653bd301529a5c4  Packages/WhoopStore/Tests/WhoopStoreTests/WhoopSerialIdentityTests.swift
01a0357c1c43ab1fad4b16416894b61c8f8a0c77  Packages/WhoopStore/Tests/WhoopStoreTests/WorkoutElevationStoreTests.swift
789b8912f2b090029ca29fd0a42f8f7c6d89c446  Packages/WhoopStore/Tests/WhoopStoreTests/WorkoutHeartRateFillStoreTests.swift
5d7ac921d8fded8b83b8de0c6536c7c3c51d9fe7  Packages/WhoopStore/Tests/WhoopStoreTests/WorkoutRecordingStoreTests.swift
8e1911f7c87962afa9ba534a2a138226654e4738  Strand/AI/AICoach+Context.swift
4a4b6742f0c605d2d247eb593eb9c41b4a50b137  Strand/AI/AICoach+PlanTools.swift
038120ddba88d979a5b447dda7b1b4a480a061be  Strand/AI/AICoach.swift
247641ced0a41c77ddbb93a520f25f31d64185d1  Strand/AI/AIProvider.swift
99a401b93bd673572b3c71a0ae272ed176203e15  Strand/AI/CoachAppHooks.swift
bb978a07ddaeb2da6f079de69d8fcabd6a7be6c3  Strand/AI/CoachBriefStamp.swift
acba4cdb00f42545491b7000e4b9eda48ee1739d  Strand/AI/CoachCardContext.swift
f1cceda905b8d416e7dce2fa3a6b46a5adc2efd3  Strand/AI/CoachCardData.swift
21c14a2164313f00254b7d55eecb10e717914d08  Strand/AI/CoachCardTool.swift
ae0b310b859054467cf0d3cabbb65d59a8aebea0  Strand/AI/CoachChartData.swift
01c45c1b4334404f797de21b57869af48e9b4fef  Strand/AI/CoachChatLabels.swift
4a342ede09c4bb215b4cd22c8a7e0f6735f65cb9  Strand/AI/CoachCheckInWake.swift
5aa28e086e896bfcc994a6857a56483c7c3c60a0  Strand/AI/CoachDataCatalog.swift
c1352f3d612bd4379da0b7f1e3242d6c34c2b5a1  Strand/AI/CoachDataReading.swift
44c2608ee5533bf5ec3a02ddab9d1c37eb88d550  Strand/AI/CoachDietPlanTool.swift
c3eaa4e6059b433ced2f971a593a74bcca347a59  Strand/AI/CoachFeaturePrefs.swift
3e019267f2f9aa3ccc9c68fcc15495ae259c8e56  Strand/AI/CoachFoodEstimate.swift
bd7385ac08fcca20b1cf1bc360bb341910c893b9  Strand/AI/CoachFoodLogging.swift
d178ae2975d94cc1403a13b1c52ac27d98031c9c  Strand/AI/CoachGoal.swift
ff21ba4743224ef713c059ac27111e9f99f2cd8a  Strand/AI/CoachGoalNudgeStamps.swift
c03342510554d20e70ebf3a4818bc2a14322025e  Strand/AI/CoachGoalSetupProposal.swift
cb9e9274750afcfecedcc202021c820b3261a72f  Strand/AI/CoachGoalSetupTool.swift
d2d3cccfd64167e2bbfb642ec6400d3bfbffce21  Strand/AI/CoachHistoryBudget.swift
5d358129028c0fa56f819d4218b7105290bbf9c2  Strand/AI/CoachIdentityValues.swift
89892687b15a2f8b49f50fd12da811c18285e0c0  Strand/AI/CoachJournalPatternAnalyzer.swift
d8093797009758bcdf64ba4e7f4c6e6ca16507b1  Strand/AI/CoachLocalContextPlanner.swift
0621dd34d3aa6ce0abf3262934c4b0c2754cfa3d  Strand/AI/CoachLocalQueryRouter.swift
927cdefc28bd439af5537e73bac16452ae8dfac0  Strand/AI/CoachMemory.swift
ec2918ea83e9e2d2db60f4dc4e4828b909556faa  Strand/AI/CoachMemoryIndex.swift
1a62115e1c7ab6b59fc40aded7bb1e208c962c4d  Strand/AI/CoachMetricHistory.swift
bfdc08b5907074cf0b5b45adf6c15c8c375671b5  Strand/AI/CoachMuscleDose.swift
f2d072d52a3bbac455f8439722fce957fce9be42  Strand/AI/CoachNapContext.swift
1ea4ad847b0eeb24590b183091f2d7c2898f4d24  Strand/AI/CoachPersona.swift
3cb5358eed06ac5d6a4d7db9ce9fa16873f9b027  Strand/AI/CoachPlanStore.swift
f94c904ba6bdb89c20e0937333cf0bd2c98ce543  Strand/AI/CoachPreset.swift
4e850250e912d52b085515dd90225fb97ba93186  Strand/AI/CoachQuestionRouting.swift
beb3ec52efe30aaedec3286cf7b1ce489ad38342  Strand/AI/CoachRecommendationAdaptation.swift
a2adde215a1780e798df2a27cc306b7e7f6bcc14  Strand/AI/CoachReplyLanguage.swift
f98c0cb9b32ff0dd4d99e4f313944fa50ea83e16  Strand/AI/CoachStreaming.swift
d1d07faab0ee8bd1dc78831dd35051fe884b27a4  Strand/AI/CoachTools.swift
b143c20ed34087290e42a1f670be414d82425469  Strand/AI/CoachTrainingLoad+Screen.swift
ee905fec352d7671f9945904ad895503c744e2d7  Strand/AI/CoachTrainingLoad.swift
8020d75c2fcc2b53554d924ef8408150d354e9e0  Strand/AI/CoachTrainingPreferences.swift
4b3e0deb140d623c35e54bb0d2d00e2ce90f8c0d  Strand/AI/CoachTranscriptStore.swift
25b9d6a1e2e8270711cc3e3c97a4ab8ce357040e  Strand/AI/CoachUsageLog.swift
781f7864824a6ba5251fbbf5e2a4f79f2c189067  Strand/AI/CoachVerbosity.swift
0dc71faa21e0b0a9025166c0716df276cc52e439  Strand/AI/CycleAwarenessPrefs.swift
960f527fbed2c41a0df324964f7a45271b280473  Strand/AI/DailyGoalSlot.swift
fad022835b83df81d442f00a67567b2325a49f15  Strand/AI/DoseJournal.swift
654e5c7d5e60400697e89493487f202919a9ebfc  Strand/AI/GoalActionDisplay.swift
46477454fc7de34e89340b5868a308205eebd975  Strand/AI/GoalActions.swift
bd9008adf390ca6294febf695d8e331512a539b5  Strand/AI/GoalCatalog.swift
0f2e902e8a81d463bc9c6f14f4189be7bfd968af  Strand/AI/GoalConflictRules.swift
6280f51a6e66d35c2b446ecdf95ae46693bf3ae4  Strand/AI/GoalContext.swift
d7a8883434532f24308e30e3ccb1fd3f56db4753  Strand/AI/GoalContextLines.swift
9b31759562b973ca8daecc5efdd6e484b107b2a7  Strand/AI/GoalDeadline.swift
7cbe0eefffff2c4a52fd9a93fa7a269b4eb51b0b  Strand/AI/GoalEventPlan.swift
d9c109057964afe2edb74155eaf8c9b994e4f47a  Strand/AI/GoalFeasibility.swift
2266eac5885fce65b830174348a3dbb22424eaa8  Strand/AI/GoalFormat.swift
666f47ed8bb198389ef26c7064eca8961a247769  Strand/AI/GoalInputLoader.swift
6c19a86f30c27dbe9efe9f805cd3fe2b53e14e45  Strand/AI/GoalJourney.swift
7712c49aaf87ea4c6c34693f02f24f624c06ee85  Strand/AI/GoalLevelReader.swift
bc806fe6d2b969a5a673e3637ad87e725a926d0e  Strand/AI/GoalMaintenanceMomentum.swift
8121b502f2852c82b390f1a25e67adb9057cd7ca  Strand/AI/GoalMeasureSpec.swift
82595b509d7048d5dd788312ae7c442bea1d8ce1  Strand/AI/GoalMeasurement.swift
b07c62be11b2727e8e88ade5027bb0c7085e1e3d  Strand/AI/GoalMeasurements.swift
728d67951d1854150858cece8f457bfd2966b83d  Strand/AI/GoalMissedQuestions.swift
87f5a49b15ffba1dcf1d5c24766f3d563411e5df  Strand/AI/GoalMotivationModel.swift
aaea7c9959f3e3d792910745137435f6b2c1f6f4  Strand/AI/GoalOnboardingDraft.swift
a3e19172c9f81a73594cf7a697ae5613e6938fac  Strand/AI/GoalSafetyGate.swift
0a05927e1bd8dc60c56461f6c15d0d1066a18236  Strand/AI/GoalTrackingEngine.swift
dd8f513fd5c24e1642ea92e361d5409bd8e9d37d  Strand/AI/GoalTrackingModel.swift
aec9ac8e6e618df4475e33a021aac21b54955c34  Strand/AI/GoalVolumeGate.swift
9d212097544a0a82cb0ac78e135b98aa86035f75  Strand/AI/HevyFormat.swift
b64e1edcaae478b80d7965fa54ffe383e1fec835  Strand/AI/HevyRoutineDraft.swift
130f0b51d0d5fcc56b5ab2bfc988bd8621784b17  Strand/AI/HevyRoutineProposal.swift
184d5aef5572adb89a5c69a90de79fe57c2e5259  Strand/AI/HevyRoutineTool.swift
ae5bcaefdef60900b0b489eee8d81823640db0f0  Strand/AI/HevyWorkoutProposal.swift
bd9cd59f0d749aaa28ba6132a39af00ea9567194  Strand/AI/HevyWorkoutTool.swift
76c9ff67133f7fae7c32992436f266a7e3bf2f96  Strand/AI/JourneyExplain.swift
b0b8b0ccd2b8e6dec860d375731175583692fe5b  Strand/AI/LabBookFormat.swift
84cd36368da9762f8884163ac42152d60c75eb56  Strand/AI/LongTermGoalCoach.swift
8b26158e1d8b4174efc7f085cceb77c79863c1a9  Strand/AI/LongTermGoalContent.swift
07d8a50477b2e3808303f5cdd6af7b469eeebfac  Strand/AI/LongTermGoalDraft.swift
3df3e132c8cb4d00f1896882c672b7c3142367e7  Strand/AI/LongTermGoalReader.swift
3e375213e7762943ca621c8afc21edc67cda1721  Strand/AI/MemoryMaintainer.swift
541d6ce9d385ea2580ad439110b15eeeba176189  Strand/AI/MilestoneLedger.swift
9a190c809ca2769fb54e5f8ddacf05b553a70a9b  Strand/AI/MorningSuggestionState.swift
8eb20d7b439435fe52eca56fc146156483906931  Strand/AI/PeriodGoal.swift
e350fb09e8b1cfe882436e277af283026ab5800c  Strand/AI/PeriodGoalMaintenance.swift
d2ec20a87b6990d4a29d7c4aa60fc0bcf8e88391  Strand/AI/PeriodGoalTracker.swift
6d1af8d962c901e79bec625e41aba9d4c58c237a  Strand/AI/PlanConsequence.swift
f8f8e28917590b50850d6e5eb8aadeeae5f19daf  Strand/AI/PlanProposal.swift
8dc9ac30fe05d9c941547e7bbfca4533f55b532d  Strand/AI/PlanTodaySelection.swift
edb569880664c6bb465be12a40000ece8e44b9af  Strand/AI/PlanWorkoutMatcher.swift
035b1522245b05599a37d8033ce5787df0c114cc  Strand/AI/PlanWorkoutReference.swift
1c76d2de4a1484af7e48ed66fbcb52e470f0d4d6  Strand/AI/PreservedJSON.swift
703629ebcbfb9e41c8e08b79e0f2ebc1d5eb093e  Strand/AI/ProactiveCoach.swift
ae65c2d57eb989a7282b15260df1d2d67cdef5eb  Strand/AI/Providers/Anthropic.swift
faaaa80d3657b4259a75b45514574a6b408ba172  Strand/AI/Providers/AnthropicCaching.swift
48b4a6d2a38a98b25a1bf7c67e718c3a3246e3f7  Strand/AI/Providers/AnthropicStreaming.swift
0f30e7eead7444290a9cd9c0a71a0a3246a977d2  Strand/AI/Providers/AnthropicTools.swift
d1073e9d1f464648dc9eebb7d2f3b5675e05e760  Strand/AI/Providers/CoachOutputBudget.swift
e2a8db2e8d3f11740b36ed86672bfb6f74dc9d30  Strand/AI/Providers/Custom.swift
e4c644e32f207c2fe5a4b2c89336a52e296b24fc  Strand/AI/Providers/Gemini.swift
68429c522400900dfaeb8355fa24a55419948e2f  Strand/AI/Providers/GeminiTools.swift
6762c59e7db0dccb0dc2caa7d6789944135c8885  Strand/AI/Providers/OpenAI.swift
446adfb65ee51b63462626e6de8c638619b1e006  Strand/AI/Providers/OpenAICompatibleStreaming.swift
c3fd66f064e65146262f868cd849a5bd21eda11d  Strand/AI/Providers/OpenAICompatibleTools.swift
7d74f850163e5eb1e9da2629e06aab8b5027f8e6  Strand/AI/Providers/OpenRouter.swift
f3d3fbf2258bb7dbe7e09b852ac6ee1efcbdcd09  Strand/AI/SecretVault.swift
d5d52587cd23fbb33c95bc873939be2b25268de0  Strand/AI/StrengthPlanGate.swift
9b5e197d16434155b7208fad9ac1aea721c4c822  Strand/AI/TolerantStoredList.swift
3f41f10188e8023d6f5d342d009b113516e10abf  Strand/AI/ToolConsent.swift
ded3d291c4f0d74befc96bfe437e2769bbfe595b  Strand/AI/TrendsReportData.swift
533b98ba23c2edff69c185b44b181e6498c56434  Strand/AI/WorkoutEnergyDisplay.swift
ca13208839a85aefda868feff8475aa70f342a38  Strand/App/AppLanguage.swift
5d230408c9bb3d28a57bd08cb939b282a5c7787b  Strand/Data/ActivityStatus.swift
519f07fe1affaf85cb8e1eaa2382e0a70acee6ef  Strand/Data/AppleHealthImport.swift
78b535f68245e569b3760cede1ab990827d25f84  Strand/Data/BaseCardStatement.swift
6e8e785b75823514404883bba8e4457144e817e9  Strand/Data/BodyPreparation.swift
fc4671164871e6c6e7d342aa7c56f02ff500af27  Strand/Data/CaffeineLog.swift
4ab334209c0aa0e8954c54cfe4a39aac97e23c9e  Strand/Data/CardioPreparation.swift
7dc1fbe176780e13b7731b1aa3836d4ac4647779  Strand/Data/CarriedRecovery.swift
2e766e048412bac0568e63453e926579eb79e822  Strand/Data/CycleReading.swift
1024d61704268eeb2d08bd13f9dd2418bbbbc174  Strand/Data/DaytimeStressMode.swift
f21e345d6fd4b90d1b6ced6bf1f8d2dac0e85bc1  Strand/Data/DietTrainingPlan.swift
3762eb22d4a4061e7edf52a74504593fc4f6f4a1  Strand/Data/DriverUsualRange.swift
fd9c648b094208054cb50670b6a761107e88ed1b  Strand/Data/EnergyUsualDay.swift
6606a183c5ccca0de00417f413dfbeaaa8f35722  Strand/Data/ExerciseMuscleGroup.swift
a6cb5dfd3db9f29f5fb7ad40d415459ccc7d925f  Strand/Data/GoalBackupBundle.swift
102cdcde33ae6bc1fc42a48035068c93fd4c4747  Strand/Data/GoalPreferenceStorage.swift
c98b0f89ea54d4fd4d16ce3bcd77db4df3085e0c  Strand/Data/HealthspanSnapshot.swift
8b185c2dc657c677d04713b359d304ac0aa0eb7f  Strand/Data/JournalCatalog.swift
a628186047226d6b9601796fa36d751280ce646a  Strand/Data/LiftFormat.swift
7b4a8abc15b3ecd075550998bfe5bd0b79e090fc  Strand/Data/LiftMuscleNames.swift
3e33e6e490872257c076d8efdf2f6dfc0444d025  Strand/Data/LiftSessionEngine.swift
f98fd457eae5ef2e6c622ce87bc31626f3621aa5  Strand/Data/LiftSessionPersistence.swift
af823f5df473906c30381f56c7d4445c58b7c2d7  Strand/Data/LiveEffortScore.swift
242142caf65c5f49dd2ab3c2c748d8ce26ab1d3c  Strand/Data/MeasureTileReading.swift
5d946c2738ff955b17b20eabcece8cd53dcdeda7  Strand/Data/MetricCatalog.swift
006142d43466e64b8d3f4298fae262a7706ff248  Strand/Data/MetricDetailInsights.swift
0b66cb139dcd60a1beb72566f9c803dae3cb3b7d  Strand/Data/MomentumBuilder.swift
601fbcc0b691006bfd7b17bcfa3188fad9a76817  Strand/Data/MomentumCopy.swift
7ddd63f01646a0a65131a211f8ef07b2177dd78a  Strand/Data/MomentumResolver.swift
0dfa86409c2409177479bd4d44aad394cfe249af  Strand/Data/MoodStoreValues.swift
f696906f66bed42ebeeec41bd48405f647f4adde  Strand/Data/MuscleAnalyticsSnapshot.swift
33708918e462f02fa29e88d9b31820177be6a3ce  Strand/Data/ResolvedStrengthHistory.swift
cd62aa7bc37b7fc6e366259098379405616d51c7  Strand/Data/RhythmAgeSnapshot.swift
b16264f84822e8adfc0de2d92d6a8d40f3d5aa1e  Strand/Data/SessionRPEEntry.swift
5bc1c23b4adfdb5b6549bf984f398931b2b2bb28  Strand/Data/SkinTempBackfillWalker.swift
ef01103036e40b4d40d049ba6b26521b4b1f5dbc  Strand/Data/StrengthDetails.swift
d2271d3f3ee03681e4386c863f716569d6f99aac  Strand/Data/StrengthDraftBuilder.swift
211ef4a918e520c92f86a67b680cbfc16f50bc4e  Strand/Data/StrengthPreparation.swift
5bf55c0d4b47290ca241597f429c65f6277f351c  Strand/Data/StrengthSessionHighlights.swift
d9c976d55bd143a3c11bc82f88de424495feba2f  Strand/Data/StrengthWeeklyVolume.swift
d678c1365dce51ebb4c85c9f7a0305503cd0b643  Strand/Data/TrainingActivityDay.swift
8e99c937c9a960b413c823ea4a1a59be3b948d6a  Strand/Data/TrainingDisplayNames.swift
c529e96d4aa6e7d1a712ae6d68a51049096ef16e  Strand/Data/TrainingHistoryPreparation.swift
1e3cc5e973ecaf793ee58f1df274476f16f76cb4  Strand/Data/TrainingLibraryPreparation.swift
158adb7a55761dd46c27a3d549ef91062f531bfa  Strand/Data/TrainingLoadPreparation.swift
95e38186bce32b880ee1097d3337ab772b0540f1  Strand/Data/TrainingPerformanceHistory.swift
b5e270907564b2e15c971f7b96f938aaae8e7b72  Strand/Data/TrainingPreferences.swift
c93f7830edb71eda4419e48371b2dbf337186299  Strand/Data/Units.swift
02524d97a343930a34deb47a9d6cbe99f6e3e5aa  Strand/Data/WearableImporter.swift
ccc95301e820e131389f36b8dd22decaa62d103a  Strand/Data/WhoopImporter.swift
9690903f096ecd51f752aacdfbfd17afcb463f02  Strand/Data/WorkoutSource.swift
f8e21d64b6d8165136f5549df3f7204993ab1a37  Strand/Data/WorkoutZones.swift
c6ebf9b7e3b3193283a0aec9703d031b36982134  Strand/Data/XiaomiImporter.swift
3145d4862afaf20c64233e030f85d8ada434d4f9  Strand/Forge/ForgeCoachNotes.swift
f44a085fdf8d6b81e4f84b91ce1114654093fac6  Strand/Forge/ForgeNoteFigures.swift
919aeb88fa53ce8516a6d19704e5a51873c821c5  Strand/Forge/ForgeTimeline.swift
fa5b854d33531a1045e296d6d6331d635295c69f  Strand/Hevy/HevyAPIClient.swift
ea4a6b528160cc71af14771a31b1cb4772c5cc5f  Strand/Hevy/HevyCredentials.swift
a2ca3681ec5f3ba42a16a8b44e2879f6233e5969  Strand/Hevy/HevyError.swift
af9c8b09d2f8d6d614fa38edecd9ca842d640291  Strand/Hevy/HevyRoutineWriter.swift
f45e4cec7f62591b65a13b174f3c38929b42a806  Strand/Hevy/HevyWorkoutWriter.swift
56c5820b70733e9b3b0f34ceb596669eb5567eda  Strand/Resources/Localizable.xcstrings
e6e77ab3e3a02d44d3895a63ff04721cc2375af4  Strand/Screens/AgeLessGoalLink.swift
a0459b30cd51873998da9f3f1c151d5f62427ff6  Strand/Screens/Goals/GoalConflicts.swift
d96a8d0cca11f43856f9ddcfe242e1e300555a48  Strand/Screens/Goals/GoalSpotlight.swift
6d755dcd4c9223c25d9210de5568de7f675eaeeb  Strand/Screens/TrainingLoadLanes.swift
17c824e57fe14b3a221e5f1b7d70d2ba88a63923  Strand/System/LocalizedCatalogValue.swift
e6cf2a9d0e7930a6da576ca080429e0a74477017  StrandTests/CoachGoalLifecycleTests.swift
9051819e875f009e1f2296ef5ba6ae2b8a0bc899  StrandTests/CoachGoalMilestoneRouteTests.swift
2756222bba66d5f2b0b8121aea77038783d216e6  StrandTests/CoachGoalTests.swift
348fb9c751b5ef230c0d3673ad2b801e197f39dd  StrandTests/GoalActionsTests.swift
506ab8d7c6f8374177766ebc82ca188ffa7c0536  StrandTests/GoalCatalogModelTests.swift
ca98f37285c19293f326e7b9a4f2a386cb349da5  StrandTests/GoalSafetyGateTests.swift
a08c31989a67a03756a80bd97263771ddf6b05a5  StrandTests/GoalTrackingEngineTests.swift
57b99120aff0808fa656de787d119501a9216abd  StrandTests/GoalVolumeGateTests.swift
57ff6686f863d5558130457f582a2b3c3b16781c  StrandTests/HardSetsGoalTests.swift
d5cec0c4649e53aeb54558fa995d94815ee11d91  StrandTests/LongTermGoalReaderTests.swift
33d519d9da945ab391484f909548fb3fd041ed27  StrandTests/PeriodGoalTests.swift
30341aa1b78066ce97ef7145683a4de793e6d304  android/.gitignore
207db5537c9f8845c092b829a7ae0bae82b18743  android/README.md
56711fd6d097d76fd375433bceb54c8027c051f3  android/app/build.gradle.kts
66eb972e32d6bceba204dcb697adbff05762ef1d  android/app/gradle.lockfile
451d72a12331c40e7cd9e73846f6ed95f15c8083  android/app/proguard-rules.pro
f0185aa914612ec667cd8e82b8f42e3a2c55cef4  android/app/src/androidTest/java/com/noop/core/CoreDaoBridgeTest.kt
790cef7d7d9c60415df0f5dd07401310c72b6d16  android/app/src/androidTest/java/com/noop/core/CoreStrapReplayTest.kt
a84a3fb65f85c14580991ed31eaaa3f15e449c06  android/app/src/debug/AndroidManifest.xml
d250ffceaefe44e10f90ec87ebccc7c3bbf2ab11  android/app/src/demo/res/values/strings.xml
0919bb05ca5041172335ba3c5ff9418a57e6aea9  android/app/src/main/AndroidManifest.xml
21f6aff961064c2e429f570995e446bcdd555422  android/app/src/main/assets/licenses/Inter-OFL.txt
d645695673349e3947e8e5ae42332d0ac3164cd7  android/app/src/main/assets/licenses/SwiftCrypto-LICENSE.txt
a7756f296965da0369ee69f4fef6d5cd1488b3d2  android/app/src/main/assets/licenses/SwiftCrypto-NOTICE.txt
22800285c12f87d3e26f092395b9547671ce47bd  android/app/src/main/assets/musclemap/LICENSE
a74f30db9b212fc6e810aa29f17894a9752b3edd  android/app/src/main/assets/musclemap/body.json
97ed7b2b60f2771c07040660ef0f6daf596dc7bf  android/app/src/main/assets/tessdata/deu.traineddata
bbef4675053b5b468cdb477053e28b1c698ba08e  android/app/src/main/assets/tessdata/eng.traineddata
79a1be8e0f3bd38b12387ebc7a81f72d6796ff8a  android/app/src/main/java/com/noop/BuildIdentity.kt
68b4225f85fb233ed24f05039785c4dbbaef2163  android/app/src/main/java/com/noop/CrashCapture.kt
54b74651ac332eaa487d89f58308ca42ce1621a7  android/app/src/main/java/com/noop/NoopApplication.kt
d9bcd0d320fa8f230b512e8466f5317211a836eb  android/app/src/main/java/com/noop/ai/AiCoach.kt
9a956193d92c88525dbb136e30f53d53211f6596  android/app/src/main/java/com/noop/ai/AiKeyStore.kt
9158a97df9bcf1ece9b8068c8a62d6624dfb1e80  android/app/src/main/java/com/noop/ai/AiProvider.kt
1918ee4af2ec0fde90f4ff3b77aae891ca420c01  android/app/src/main/java/com/noop/ai/ChatMsg.kt
434713d37bf6595c04ad677a1a5c1f4f72afda99  android/app/src/main/java/com/noop/alarm/SleepWindowWatcher.kt
fd7a84bc96e34f4f2d64b96e6f50153cd422a729  android/app/src/main/java/com/noop/alarm/SmartAlarmBootReceiver.kt
6fa901b9430c6fb50f100d3bce37092a8b3a8efc  android/app/src/main/java/com/noop/alarm/SmartAlarmReceiver.kt
bc37c68363b4d9c80b4db57c8aa11d5621d95a2c  android/app/src/main/java/com/noop/alarm/SmartAlarmScheduler.kt
e03195b6fa78206a077254c69ee71890d318f60b  android/app/src/main/java/com/noop/alarm/SmartAlarmStore.kt
afa34d81c5cc41bdb6dd84834473088d2390e822  android/app/src/main/java/com/noop/alarm/WindDownScheduler.kt
261b0b85820f96f814f93ee2975b5baa30774257  android/app/src/main/java/com/noop/alarm/WindDownStore.kt
4c13937a4e795c643222ee10c1cb61b2788795e2  android/app/src/main/java/com/noop/analytics/ActivityCostEngine.kt
b5371afe9dc6b60a41b225e5b1b041e21b6a5381  android/app/src/main/java/com/noop/analytics/ActivityHeatmap.kt
a4562fac1e10bed0ca85bde823656fc8b8c3f0a5  android/app/src/main/java/com/noop/analytics/AdaptiveExpenditureEngine.kt
4dc803065756c91b80bf12580bce4dd9419f5dc0  android/app/src/main/java/com/noop/analytics/AlarmReadback.kt
739fdfa36947596dabca6022698dd71b1d09b3e2  android/app/src/main/java/com/noop/analytics/AnalysisPhaseTally.kt
c1cfd5de9debdad7ac6d7eceb65d31d53800ebad  android/app/src/main/java/com/noop/analytics/Analytics.kt
cac275ab404c1e8741b4d1fdb196f9cd971723d2  android/app/src/main/java/com/noop/analytics/AnalyticsEngine.kt
360dd701d36264e8444523c5640e8e1686d0ea2a  android/app/src/main/java/com/noop/analytics/AnalyticsModels.kt
812d6e9ae8c6827731f48d83afd0311e34a390a4  android/app/src/main/java/com/noop/analytics/AnalyzeRecentDayCache.kt
7b098a24f46ae4c6c28838376a5cc94dd8b70d83  android/app/src/main/java/com/noop/analytics/Baselines.kt
07d341d3b7e1b1a27cf530513151d9de48acdd20  android/app/src/main/java/com/noop/analytics/BaselinesTrace.kt
513b4538955cf208be01a55214058e73e80a7f7f  android/app/src/main/java/com/noop/analytics/BatteryEstimator.kt
2ab7185e9fd190ed8859cfb713da8e210677131f  android/app/src/main/java/com/noop/analytics/BatterySocLine.kt
22799870ede8eaa83821579c55378496348199e0  android/app/src/main/java/com/noop/analytics/BreathPacer.kt
531f8dc0a1755bc5a5128b7515cfac362546715a  android/app/src/main/java/com/noop/analytics/BreathProtocol.kt
e3ff96a622c968a38685767c9fb7d92512acc994  android/app/src/main/java/com/noop/analytics/BreathProtocolCatalog.kt
d8d583fd29d60135f860db51a193b381a79bd56f  android/app/src/main/java/com/noop/analytics/CaffeineDecay.kt
2b7c227dcb56a12baaf7afaeee94fc49b3995d2c  android/app/src/main/java/com/noop/analytics/ChargeBaselines.kt
73eaab83cbd477c63dfcbda72b0ea6dcfc1213b9  android/app/src/main/java/com/noop/analytics/CircadianEngine.kt
821f524c1caf13a1e2a2d1a9af9c1233d82f2c80  android/app/src/main/java/com/noop/analytics/ClockFormat.kt
858aa6129ad8f988cddf5bbb27c396a4bbd66a7e  android/app/src/main/java/com/noop/analytics/CoachSuggestions.kt
5119fd73f637c6ed5644dcca9570b8a1ebf3c700  android/app/src/main/java/com/noop/analytics/ConnectionReadout.kt
54788d05e22a45ad61e5494f91e82e80de6e9a90  android/app/src/main/java/com/noop/analytics/CyclePhaseEngine.kt
3f96e1a9d785a8b87391e0239db805ad910c8d7f  android/app/src/main/java/com/noop/analytics/DayCycle.kt
fe70628ce4114d83dfdfe9f457344701a736113e  android/app/src/main/java/com/noop/analytics/DayCycleIntelligenceIntegration.kt
8cff8ab679b92a4e371e554caa5ea49bb5d739c2  android/app/src/main/java/com/noop/analytics/DayOwnerResolver.kt
a07bfdb590fd071cb07b0176c8ab3435d4f48912  android/app/src/main/java/com/noop/analytics/DaytimeBaselines.kt
61469814c610ed1a2779f83a354cbe2958309904  android/app/src/main/java/com/noop/analytics/DaytimeStress.kt
f9be532420162a4079b7bda1b78b1722c6dbbea8  android/app/src/main/java/com/noop/analytics/DismissedSleepGuard.kt
2f32506ba5ae988ee0dcffc3fa7acfc9ac4ec941  android/app/src/main/java/com/noop/analytics/DisplayTrace.kt
d1b3518e0ebc787f75d48e98f87bf01209b83298  android/app/src/main/java/com/noop/analytics/DoseResponseEngine.kt
d9b11aec2a36c5f3b9b38ae1866a66be37b74a72  android/app/src/main/java/com/noop/analytics/DoseResponsePriors.kt
128ceb131c59c48317c936589beed329de7396aa  android/app/src/main/java/com/noop/analytics/EffectRanker.kt
f07d6b719fa5971cf660f66a955c8d8213dc586c  android/app/src/main/java/com/noop/analytics/FitnessAgeEngine.kt
323cf55ba38ade68d23594acf398e8a5ed5f831f  android/app/src/main/java/com/noop/analytics/FusionResolver.kt
a10cd438da688a18cfe35ba31e9d22d43d290712  android/app/src/main/java/com/noop/analytics/FusionTypes.kt
35bc26e0c3f57a97b99c2f20835187ec0836bf75  android/app/src/main/java/com/noop/analytics/GuidedCaptureProgress.kt
f5eefabe1073d2c1e33a9d10098db4ea10b2d1ce  android/app/src/main/java/com/noop/analytics/HRVReadiness.kt
db0161ae4b44459ffb9dfb736f99c3c4888fb86d  android/app/src/main/java/com/noop/analytics/HeartRateRecovery.kt
da3e0617dd037b4d613a12ef30ee5cea9b536a0d  android/app/src/main/java/com/noop/analytics/HrDownPacer.kt
0d6316d25149ffec2412999c14b1d753ac9a1394  android/app/src/main/java/com/noop/analytics/HrZones.kt
2a8a17c995d6002e53b033d08cecdd5665517084  android/app/src/main/java/com/noop/analytics/HrvAnalyzer.kt
1722b1e4bf65015e381f7528eb842dfdedd2c205  android/app/src/main/java/com/noop/analytics/HrvAnalyzerTrace.kt
05ca9667c5e0530d3bcabd9eeab1b94d029dbb63  android/app/src/main/java/com/noop/analytics/HrvFreqDomain.kt
471c4f164fa317470b16b18be80fc6541c27bcef  android/app/src/main/java/com/noop/analytics/HydrationGoal.kt
d4898d03c006349b5814e2b83446d00276e8930f  android/app/src/main/java/com/noop/analytics/HydrationStore.kt
695d3c606e5e1200b260b8a15609b1f3094052b4  android/app/src/main/java/com/noop/analytics/HypnogramCoverage.kt
433e209321488ddbfc5dbecb661fb6cf453d4044  android/app/src/main/java/com/noop/analytics/IllnessDistance.kt
d0efd7234e2d027f2e416f5ca7076639a75eb0eb  android/app/src/main/java/com/noop/analytics/IllnessSignalEngine.kt
5a9f4591da3b7950b572e6e19ee7a20fccea4d1f  android/app/src/main/java/com/noop/analytics/ImportTrace.kt
72ed624293a8fc370ba128712a26b3efa76d358e  android/app/src/main/java/com/noop/analytics/ImuFeatureExtractor.kt
77180957a815e00d19f492f8766b96023220e923  android/app/src/main/java/com/noop/analytics/IntelligenceEngine.kt
52a52e523ffc34f839067d67a5807297f8e28bdf  android/app/src/main/java/com/noop/analytics/IntelligencePersistence.kt
6c03e1ccef3b6161e4411433a226a24c9b4a62ae  android/app/src/main/java/com/noop/analytics/LabBookProjection.kt
7865efdd8427ac074005ff75332348672568c693  android/app/src/main/java/com/noop/analytics/LiftMetrics.kt
32099118131b3d2dbdd1a1e16fac0db3a258842e  android/app/src/main/java/com/noop/analytics/LiveSessionEngine.kt
f2182d7ed5e6cec1f4280072494ccf20f93ef10f  android/app/src/main/java/com/noop/analytics/LocalDayWindows.kt
fa66def5efff289da53a2be40d8df1acb1f447b4  android/app/src/main/java/com/noop/analytics/ManualWorkoutRescore.kt
747cb4a99ec511e869ae12275e6964a76e50fce9  android/app/src/main/java/com/noop/analytics/MarkerCatalog.kt
f81917f57b650ce42878500718084eeeacaf4def  android/app/src/main/java/com/noop/analytics/MetricArbitrationPolicy.kt
6351cc5974c3ec56af31b5f78a033de3f7ad9307  android/app/src/main/java/com/noop/analytics/NapDetector.kt
21d7fecbd63e7ff1ad8cc8748c3c021f405ac4fd  android/app/src/main/java/com/noop/analytics/NapPrefs.kt
8e7c40579ebadff020841ff286bcf9e95c2a5fcd  android/app/src/main/java/com/noop/analytics/PhysiologicalStepCycleEngine.kt
e62c2ded7309e788ccc09a2f8dfc8a7ddb098b7d  android/app/src/main/java/com/noop/analytics/PhysiologicalSteps.kt
d120d3fdb230d9ef5247a4209afb6c8507d5dcd8  android/app/src/main/java/com/noop/analytics/PreSleepHeartRateFeedback.kt
9d5d1875241bd7aca5e95f719828c8d4aa92451c  android/app/src/main/java/com/noop/analytics/PrimarySessionRestingHR.kt
a9cc39f9902b778c68ac075283e8cb10d8367faf  android/app/src/main/java/com/noop/analytics/ProfileWeightSync.kt
e2c628e53eee2034b5a66579acadedee315d97ab  android/app/src/main/java/com/noop/analytics/RangeReport.kt
21bae19a9fc103bae077b1bf4d8c331ba1561ecc  android/app/src/main/java/com/noop/analytics/ReadinessEngine.kt
d37f0ae67104f1524b99011d6185d38622b2f51a  android/app/src/main/java/com/noop/analytics/ReadinessTrainingLoad.kt
8a233c32fdc49dc10e996ec821e57223a00eebbd  android/app/src/main/java/com/noop/analytics/RecoveryDrivers.kt
85b5a9144d26560b6723d023f187f64fe44329a5  android/app/src/main/java/com/noop/analytics/RecoveryForecast.kt
e0ffef16c9d75db9a0cff79b1026b28f2e345f25  android/app/src/main/java/com/noop/analytics/RecoveryScorer.kt
c272fe028371e67f7991650209035f7484f4fc6b  android/app/src/main/java/com/noop/analytics/RecoveryScorerTrace.kt
47ba59f82e4526558c35e9f74dbc7736ad28f006  android/app/src/main/java/com/noop/analytics/RegistryDayOwnerSource.kt
caaeb67e07722a8920c2cc6c4c4d504f0d23c719  android/app/src/main/java/com/noop/analytics/ResonanceEngine.kt
28d0e747b44d845b910660b805ebb772386720ba  android/app/src/main/java/com/noop/analytics/RestTraitLookup.kt
c27298f3e486e01a2d640c48fbd16cfbdbcc160e  android/app/src/main/java/com/noop/analytics/RhythmExport.kt
0b3ad174df480dff8b2296e2f4f85d994e84c3b2  android/app/src/main/java/com/noop/analytics/RhythmScreener.kt
16307d6ef486baf1af52d2e0918f39cdb390bc20  android/app/src/main/java/com/noop/analytics/RouteMath.kt
2737eb339e3d756e3b482a9b36ea34cedcb5e3ef  android/app/src/main/java/com/noop/analytics/RrEmissionStats.kt
2234a7b74bc4ecfa50ddea90d0449b81509656b7  android/app/src/main/java/com/noop/analytics/ScoreConfidence.kt
d9a2810119c0604e70e49753f61eef618469dafd  android/app/src/main/java/com/noop/analytics/SedentaryDetector.kt
4789a8b0168000a5915a3c7d4816b79df0c51091  android/app/src/main/java/com/noop/analytics/SkinTempDisplay.kt
d71373b8f2fe314132d0ecdcfed9272116011ef1  android/app/src/main/java/com/noop/analytics/SleepAwareStepCounter.kt
6ed915e9a8a602dabb8f76c9f3a79791c0f59a1e  android/app/src/main/java/com/noop/analytics/SleepDebt.kt
0ca6debab5f1c8a51a1005f4590fceb4c3f37d96  android/app/src/main/java/com/noop/analytics/SleepEditGuard.kt
04f1933f9bb2a208d1b03a273a9748b5440f8970  android/app/src/main/java/com/noop/analytics/SleepGroupEdit.kt
1b5e0adf4b82155f92bc77e2edb76786045be07d  android/app/src/main/java/com/noop/analytics/SleepHeartRateContrast.kt
efc0a5560d20f9f8ab22ecf2b1bfeab6396afdb9  android/app/src/main/java/com/noop/analytics/SleepMark.kt
e18d01c4275366e12952975207ea969dd6a48bbb  android/app/src/main/java/com/noop/analytics/SleepReadout.kt
f8422f52224cec3beb0be075cd2aab629908f7c9  android/app/src/main/java/com/noop/analytics/SleepSessionDedup.kt
74dbdc12bf6c3bff251556f4e1fdfee7f22d9172  android/app/src/main/java/com/noop/analytics/SleepSkipSummary.kt
96d52edbdf1a3f8b5dc9260be7bf011b94a4b5b7  android/app/src/main/java/com/noop/analytics/SleepStageHealer.kt
25f2ded2b29e90526b13d441fccab48dfd6c4735  android/app/src/main/java/com/noop/analytics/SleepStageTotals.kt
07aec1a0d1c363f0c186e87621438d3e5a718f72  android/app/src/main/java/com/noop/analytics/SleepStageVocabulary.kt
78b40a9a63e48d616d4749a089024f7bf401aadd  android/app/src/main/java/com/noop/analytics/SleepStager.kt
ec2299c7e717980f74519abebdcc0a926cc56fe8  android/app/src/main/java/com/noop/analytics/SleepStagerTrace.kt
f245592a7aeaf3e85f2eaaa268e943ddd5adbe40  android/app/src/main/java/com/noop/analytics/SleepStagerV2.kt
5df4cefe1b582cc24f9b31ed0f32174e098dd6f9  android/app/src/main/java/com/noop/analytics/SleepWindowReclip.kt
1c653b1e2af05945bda8a2f104130ea6a9b424af  android/app/src/main/java/com/noop/analytics/SlidingStreamWindow.kt
3b9a989897527d36485fed65ce3b2baf98d26670  android/app/src/main/java/com/noop/analytics/Spo2ReTrace.kt
e5b64d2113f026038b001469f9246de19290a739  android/app/src/main/java/com/noop/analytics/SpotHrvReading.kt
c5e0d86b71773dd6dd3efb2a590ab0111e5073ab  android/app/src/main/java/com/noop/analytics/SseDeltas.kt
057a396aabc4edcd3f1154fae582fe38f190d721  android/app/src/main/java/com/noop/analytics/StagePercentages.kt
3e979fb6e254f6477a09ec02e5c5eda33b1d6242  android/app/src/main/java/com/noop/analytics/StagerCache.kt
3261b7988d37edd1aa0c5769b8fde2a500684365  android/app/src/main/java/com/noop/analytics/StepsCounter.kt
44d1076a0d31bda7fdd2ad184c6ec0ce5b8efb88  android/app/src/main/java/com/noop/analytics/StepsDetailDensity.kt
99e28551e4526335eb653c1a985f86d017c80b36  android/app/src/main/java/com/noop/analytics/StepsEstimateEngine.kt
31e6526c5493ba1df75d5ca8c72f5164e598d3fc  android/app/src/main/java/com/noop/analytics/StepsEstimateEngineTrace.kt
81cbeaa5a00e0784fa88b620cad2de616ceb2fb3  android/app/src/main/java/com/noop/analytics/StepsMotionCache.kt
6f9780a67d2e121786bf3523edf7b7f3df78049f  android/app/src/main/java/com/noop/analytics/StoreProbeTally.kt
23eab537e2d6509398dc4a93525a6b8713bef2fc  android/app/src/main/java/com/noop/analytics/StrainScorer.kt
0e04a1db137c270a9b1c7e3d4c731822d43b3fa0  android/app/src/main/java/com/noop/analytics/StrapComparison.kt
37513e5c0642075cadbb4a66c0e245ec6324548d  android/app/src/main/java/com/noop/analytics/StreakCalculator.kt
eff359a8de02c166af7b3c00bba4e8f58a926803  android/app/src/main/java/com/noop/analytics/StreamReadCap.kt
d70cdad6f3026c1839f178862bb2885b6702e1cd  android/app/src/main/java/com/noop/analytics/StressIndex.kt
78495b3ebbb4d83e324e326c0d1d70a5a5c768b7  android/app/src/main/java/com/noop/analytics/StressOnsetDetector.kt
1a21ce9dfce7c402b3add77b7d7c9f42630acd95  android/app/src/main/java/com/noop/analytics/TrainingLoadEngine.kt
2a137822997b9b62036c1b2fdf277737559bc9a3  android/app/src/main/java/com/noop/analytics/V5HealthSignals.kt
c6457f23870dfdf50265dc616ac44eb40b376c0d  android/app/src/main/java/com/noop/analytics/VitalBands.kt
97856b748f782c1d680f50442eef16403aed7a81  android/app/src/main/java/com/noop/analytics/VitalityEngine.kt
779553682d9afbb3d7fedeccd5f4bb7876627288  android/app/src/main/java/com/noop/analytics/WakeMotionRefinement.kt
6c9d19aa9d92add9455a3cbc6c73a4581d59cd2d  android/app/src/main/java/com/noop/analytics/WatchRecovery.kt
46cc4f2f0ba5c884bc15d0afd34a37735d24ecf2  android/app/src/main/java/com/noop/analytics/WeeklyDigest.kt
57b464eca44b27db2f76564c3daefe3b9baff90f  android/app/src/main/java/com/noop/analytics/WindowedStreamPlan.kt
e05ee3152f4b8a82cd80bba9c885176b56ea710f  android/app/src/main/java/com/noop/analytics/WorkoutDetector.kt
aed3a3925b07ac5628c75f09cf8625cd2d31fdf0  android/app/src/main/java/com/noop/analytics/WorkoutSport.kt
c77c5182a7920618eb90b6c05b3c9c9d5b264b3d  android/app/src/main/java/com/noop/analytics/WorkoutTypeClassifier.kt
8b3ab5438877e8f87265815074a10691e321b2aa  android/app/src/main/java/com/noop/analytics/WorkoutsTrace.kt
5f1d142ca4cc46eeb16724c56a879a1abf038b63  android/app/src/main/java/com/noop/analytics/WristWearRecovery.kt
69949531a6d68b6097babb69bc497a8780eaed1f  android/app/src/main/java/com/noop/ble/BackfillDrainGate.kt
d609e15b811cfff4294c8362a416725f140275a4  android/app/src/main/java/com/noop/ble/Backfiller.kt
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
850584e5e2f0c70242521ca0451149e8cb8b0b45  android/app/src/main/java/com/noop/ble/FtmsSource.kt
6a888b965318eb97614127798c481fbc4fc3a2f4  android/app/src/main/java/com/noop/ble/GarminBroadcast.kt
20f3384d332d19364fded3a974d77ec438a1b62f  android/app/src/main/java/com/noop/ble/GattCapability.kt
cfcccfb9221e0e8822fd3de4a1f8b6340f120fc0  android/app/src/main/java/com/noop/ble/HelloSuppression.kt
ed0b85b99216b66c3f47dca579c05ad43a2dcafb  android/app/src/main/java/com/noop/ble/HrBroadcaster.kt
2ea56d146382d1367b3a16fff18358eb3409b432  android/app/src/main/java/com/noop/ble/HuamiHeartRate.kt
4b4b01e6b89b12a0f383d9b4254703f1e09a2c3f  android/app/src/main/java/com/noop/ble/HuamiHrSource.kt
132d6a52dec6a5b06c2c8ccfcb236c18153dab56  android/app/src/main/java/com/noop/ble/LastSyncAttribution.kt
babbb82329692358fcdbf94d106245eb9bcd95d6  android/app/src/main/java/com/noop/ble/LiveHrSource.kt
d66dd8d481a0c0c98e10334ec97b4f648d05eea2  android/app/src/main/java/com/noop/ble/OuraActivityDump.kt
3ebe77b18fd3ab515e7674c4acc6da017aeac462  android/app/src/main/java/com/noop/ble/OuraInstallKeyStore.kt
42d750fa28393a7119fef71ee480d7cd97683f44  android/app/src/main/java/com/noop/ble/OuraLiveSource.kt
6f8376c08a478468b87e2808b601dd4d0fcce55f  android/app/src/main/java/com/noop/ble/OuraMotionDump.kt
e1bb68686bde601d62b6e1b3f855f06fbc66fade  android/app/src/main/java/com/noop/ble/OuraRealStepsDump.kt
ce77b5a2ce053fe82071836ad3a2ea9e6f06b3bf  android/app/src/main/java/com/noop/ble/PendingSyncDiagnostic.kt
36133fa304b5fa7024238ae5d4f2b4f75ff9a6e9  android/app/src/main/java/com/noop/ble/PostBackfillPacing.kt
2469b03481a537f1ea11c78ee8bc8e8867faad6c  android/app/src/main/java/com/noop/ble/PostBondTimeoutLoopDetector.kt
510e9de21f40d15e54618523e16c361b9895809d  android/app/src/main/java/com/noop/ble/PuffinDeepBufferLog.kt
a3ffde74517001ef9455046614461bc06cde888f  android/app/src/main/java/com/noop/ble/PuffinExperiment.kt
ff4296c0df74ed2533ae3f452dd6204435d910fb  android/app/src/main/java/com/noop/ble/RawHistoryArchive.kt
4b60398b9255c10b29109636724cce6b1bcffe92  android/app/src/main/java/com/noop/ble/ScanAdvertisementSummary.kt
ce2c2d40874f453f2583d049060baaed1f4d3c33  android/app/src/main/java/com/noop/ble/SourceCoordinator.kt
62b307b5eae6e85f1b4fbfcee55ec5425fb8d957  android/app/src/main/java/com/noop/ble/SourceIdentity.kt
fbab12a515b857dd8a60ac7ed10ca7d5e9ec5054  android/app/src/main/java/com/noop/ble/StaleBondRemoval.kt
2c46fae791d7a9ba47688c891c474ee5454b99e7  android/app/src/main/java/com/noop/ble/StalledLinkDiagnostics.kt
425d12cfb58df4e8ce522f4e034d6240fff1111c  android/app/src/main/java/com/noop/ble/StandardHeartRate.kt
d86d9a63dccb49ad22d0e8f47c9fad0998158f5a  android/app/src/main/java/com/noop/ble/StandardHrHostReceivedTrace.kt
dd9bdb001003f8528ffedbcecedfd68738dce5cd  android/app/src/main/java/com/noop/ble/StandardHrSource.kt
e076c933cd479d151bee87f63a60954909f67313  android/app/src/main/java/com/noop/ble/UnbondedOffloadProbe.kt
0db2dee2acd4e66715a8310f34c1161eb9dad024  android/app/src/main/java/com/noop/ble/WhoopBleClient.kt
6dabc52f2aa2fa25f8f6df3bd06b359bf602ba0e  android/app/src/main/java/com/noop/ble/WhoopConnectionService.kt
f01fc910fae76829fe36249eea9c830294d67a07  android/app/src/main/java/com/noop/ble/WhoopModel.kt
4a6bd7c75933ff33a50a4dcf5a7f876288e71e57  android/app/src/main/java/com/noop/core/CoreActivity.kt
bf46d94284c97cddef8139d44ddea855e5647672  android/app/src/main/java/com/noop/core/CoreAgeLess.kt
d7fb3fc356307ac775d735fa1776e087caeff279  android/app/src/main/java/com/noop/core/CoreBackup.kt
fad3bb655a070ad041e5aa297dfa30e753d52bea  android/app/src/main/java/com/noop/core/CoreBle.kt
bc8b244460eb3bbdb6027d436750a8505be2c003  android/app/src/main/java/com/noop/core/CoreBody.kt
0c95713e700fa4ee69c445761db60225d185454f  android/app/src/main/java/com/noop/core/CoreChargeRange.kt
c4286b7daabc70a4bfc6fb57695db79141e2c789  android/app/src/main/java/com/noop/core/CoreCoach.kt
1be86822eb170d1f6bd994c2bf6c109f6c336db3  android/app/src/main/java/com/noop/core/CoreCoachDrafts.kt
6e25c672851fd797cbe837c1f0be309344deb8f2  android/app/src/main/java/com/noop/core/CoreCycle.kt
9bc8601515a0f1ad48e9507b4f3a30677c290e01  android/app/src/main/java/com/noop/core/CoreDailyRows.kt
6997ebffe97bc35d8c8660d1e2e479ab66cffb85  android/app/src/main/java/com/noop/core/CoreDb.kt
294040bfe6cb684474288cca43f0a25ca2270b49  android/app/src/main/java/com/noop/core/CoreDeviceData.kt
f6369f712144ec0b7a3a358b91ae263886478a1d  android/app/src/main/java/com/noop/core/CoreDietPlan.kt
b3d4c80db5c9c55a35bdef720f05867d3e5fba65  android/app/src/main/java/com/noop/core/CoreEcg.kt
73659fa1bc788d5aa51a7db723aae1d8ea29745b  android/app/src/main/java/com/noop/core/CoreEnergyDetail.kt
a22b0ef51818eaf2e90a2e8dd9a4f977250dc00f  android/app/src/main/java/com/noop/core/CoreEnergyPlan.kt
c3332fbeb2c9f34b692eee85f8ee2d2feacc7e85  android/app/src/main/java/com/noop/core/CoreExerciseMedia.kt
ca94780c1cae734b50131b7bafcbb009fc379929  android/app/src/main/java/com/noop/core/CoreExerciseProvider.kt
eec659da83c3bddb9298f7cc080996b82571702f  android/app/src/main/java/com/noop/core/CoreFeatures.kt
76165530cd3a015d8720653d508f8176a62d8620  android/app/src/main/java/com/noop/core/CoreFood.kt
bb58e7c0db75e16509c20cb5e8b3809614747216  android/app/src/main/java/com/noop/core/CoreGoalEditor.kt
f2bdff0f3f9c9bd554ebfe7455b28b8fba57ab2b  android/app/src/main/java/com/noop/core/CoreGoalOnboarding.kt
3df22ef6c1386f1825429b996bb1fc5f8ddecede  android/app/src/main/java/com/noop/core/CoreGoalProfile.kt
06aee211fec9c4def076ee40ff7f855f48c9f020  android/app/src/main/java/com/noop/core/CoreGoals.kt
044f75e938431c93909cbd4412fba5c22966e94a  android/app/src/main/java/com/noop/core/CoreHevyImport.kt
f5368e770f0427f139bf674ca4b7266c9f12c336  android/app/src/main/java/com/noop/core/CoreImport.kt
770a4720a2a47310caaeff789133a2aa2addd9af  android/app/src/main/java/com/noop/core/CoreInputLanes.kt
2920deacae915c8a4b144a88ae767d4bac29fdc6  android/app/src/main/java/com/noop/core/CoreLabMarkers.kt
72868e7c7c4b9a29f80659a8b97fa1a57e888d4b  android/app/src/main/java/com/noop/core/CoreLiftingImport.kt
e54e73cb458cc746d2e1bb0f1a25908083fc7ac7  android/app/src/main/java/com/noop/core/CoreLongTermGoals.kt
acc3630dd4cba52550376f056cf400a26733d969  android/app/src/main/java/com/noop/core/CoreMath.kt
bc27226940df8aa0546249ebac3e283275e947f7  android/app/src/main/java/com/noop/core/CoreMetricDetail.kt
9a5d2bd120191976008f6d15979fe52e9200180f  android/app/src/main/java/com/noop/core/CoreMomentum.kt
cf3574f51e37eb32709bd22b485f3c592794fbd6  android/app/src/main/java/com/noop/core/CoreNap.kt
8eb0dee25fc35e07d4a31fe21bafe92e2a9279ba  android/app/src/main/java/com/noop/core/CorePlans.kt
704502ff026b5ba43ea334f2570e365f8121f86c  android/app/src/main/java/com/noop/core/CorePrefs.kt
9ba0269bbf720d6428bda94e8c5de9b8bc78057c  android/app/src/main/java/com/noop/core/CoreRead.kt
0d332ef92565ec82869e74b72d24fafdcae4921b  android/app/src/main/java/com/noop/core/CoreResolvedSeries.kt
79c6f0cb3c78d3a0f9bc9457d9057f88e046bfe6  android/app/src/main/java/com/noop/core/CoreRhythmAge.kt
aea7fe57126194b4e5429242e21a9f376f5ead26  android/app/src/main/java/com/noop/core/CoreRoomAdoption.kt
f575d13823dcee5cc99848dd08f510e243e358a4  android/app/src/main/java/com/noop/core/CoreSleepDebt.kt
9e015f462e18736f82c50af9ac5163216e901d49  android/app/src/main/java/com/noop/core/CoreSleepSessions.kt
bb5876348d46912ddf54362299ef54a2b4ff32bf  android/app/src/main/java/com/noop/core/CoreStoredInputs.kt
03c17decd2c167e7f423ee1ab758afc1b2a63b50  android/app/src/main/java/com/noop/core/CoreStress.kt
cebcd751d47468442825d54a3550f27c130105af  android/app/src/main/java/com/noop/core/CoreTile.kt
476267ec1c44360e296beb260410492426494f63  android/app/src/main/java/com/noop/core/CoreTodayStatus.kt
bea418390696b9d75d508879791324f5734e41f1  android/app/src/main/java/com/noop/core/CoreTraining.kt
06dfe882dd81a771191d3acad55aaee2c815bc8e  android/app/src/main/java/com/noop/core/CoreTrainingHistory.kt
5acf0bcc4174de7c71343c0d2eadf8e5bf59d932  android/app/src/main/java/com/noop/core/CoreTrainingLibrary.kt
a6770f6308ffb70828abdc51283fc120f605868e  android/app/src/main/java/com/noop/core/CoreTrainingLoad.kt
19389bf6bad5e4ec39f7d7480671752280f0d905  android/app/src/main/java/com/noop/core/CoreTrainingReminders.kt
548a95f7f231baa777e3c6225648845587cf51ad  android/app/src/main/java/com/noop/core/CoreTrainingReports.kt
4b89a58e085c6f26d5fc8c615d37763c5937bbae  android/app/src/main/java/com/noop/core/CoreTrainingSession.kt
f85e833640e9e19637a511f1435d822df8aad53c  android/app/src/main/java/com/noop/core/CoreUserInputs.kt
cb5247a154cec65584ad5d43636c4a4929b57f95  android/app/src/main/java/com/noop/core/CoreWorkoutRows.kt
0a55a80f1eacb4afab4702c57694c7ff692acb13  android/app/src/main/java/com/noop/data/BackupProvenance.kt
762fb231b92e82e91c17cf3aef4f56f709a1f3bc  android/app/src/main/java/com/noop/data/BackupSettings.kt
2017f00ae6d7a504ec465b2199b6784019fb83a7  android/app/src/main/java/com/noop/data/CoreWhoopDao.kt
04a715989db75e0493dbc0715c082d192ef7c772  android/app/src/main/java/com/noop/data/CycleTrackingStore.kt
9216e46d5d80cb1c618f4d72a611d6e96a6d5973  android/app/src/main/java/com/noop/data/DaoAnnotations.kt
92aec4c454b26b4745a4a14a37731ffb88d0cb02  android/app/src/main/java/com/noop/data/DataBackup.kt
c75ba255673fc11c5261b252d832763c428bdece  android/app/src/main/java/com/noop/data/DemoSeeder.kt
e645a3a41ec4c32a0e079346c8e4d43aaed09d56  android/app/src/main/java/com/noop/data/DeviceBrandCatalog.kt
ed4fe4efc763c8a992ce932f7e5f105a844109b1  android/app/src/main/java/com/noop/data/DeviceRegistry.kt
637c55f64e98e023094388df7f1d7231e4e1c1de  android/app/src/main/java/com/noop/data/DeviceRegistryDao.kt
61f1d9fc86232e49ebf503b71ee9623dff670aab  android/app/src/main/java/com/noop/data/Entities.kt
9d166576d589fffe27bfa8ce31c94d6694503d77  android/app/src/main/java/com/noop/data/ImportSummary.kt
fd2cbc7aaf735ce2c58661f17b17d8f390d890b7  android/app/src/main/java/com/noop/data/LiftMuscle.kt
db18e9b721254a11d1a1626ad7e31ed5d665dade  android/app/src/main/java/com/noop/data/MoodStore.kt
83ccc1ce46849a6d1f5b53680c7a61a5c7a7999a  android/app/src/main/java/com/noop/data/NapStore.kt
80b52b24f6ff9b25a0cde402b4d329e5fc658909  android/app/src/main/java/com/noop/data/OuraRedrainCollapse.kt
3d740766d59899b1d6e449deed08d6d9511717df  android/app/src/main/java/com/noop/data/OuraRespScale.kt
2cccff5da147f5aa685dbd87d18295880050d815  android/app/src/main/java/com/noop/data/OuraSerialIdentity.kt
eae153f633683a8b2bd7bc3c2cf11d17bce8bca6  android/app/src/main/java/com/noop/data/OuraStreamMapping.kt
708df6ccca5e9f148ce703b4fb2c8cafc9a14c2d  android/app/src/main/java/com/noop/data/PairedDevice.kt
42eb877aae673f2fdea3c3b6fb8fb810adb4106e  android/app/src/main/java/com/noop/data/SecurePrefs.kt
6c3336c078921b1bd8a2ee9b86608e3d4f29ccf7  android/app/src/main/java/com/noop/data/SleepSessionUpsertPolicy.kt
7db4f87542391476850f782298b95a581416f0f4  android/app/src/main/java/com/noop/data/StandardHrMapping.kt
05096b9395c933fe15e44fb0a0921f5a666c5400  android/app/src/main/java/com/noop/data/StorageFootprint.kt
64b163bcc59d7b6595aaf370486f2e405391733a  android/app/src/main/java/com/noop/data/StreamPersistence.kt
1e012ec2e1318d3516d2fc6825bd976f265f92a7  android/app/src/main/java/com/noop/data/V18AuxCodec.kt
b7cc9ae1eb97aed0719499e399718fff28d6fdb9  android/app/src/main/java/com/noop/data/WhoopDao.kt
41b6f075a6a05e6d84e722805966a78d96b6359a  android/app/src/main/java/com/noop/data/WhoopDatabase.kt
1f3e65a9883dc2dad1ca3cac1b309464865bb44f  android/app/src/main/java/com/noop/data/WhoopLiveCapabilities.kt
4da35ffbb1378860fb4c296cbf3cde6c513defe1  android/app/src/main/java/com/noop/data/WhoopRepository.kt
9622ccd25ba32f95c4aeca5ef453e05e1e5626d6  android/app/src/main/java/com/noop/data/WhoopSerialIdentity.kt
2a5341fac95db5c7ea5ab597d0fec92b39bce87b  android/app/src/main/java/com/noop/ingest/ActivityFileImporter.kt
23b6f9100c6cd72a5413827c516eedbf01e4303e  android/app/src/main/java/com/noop/ingest/AppleHealthImporter.kt
aad0819f58913cf81620ff6791263c871a473f77  android/app/src/main/java/com/noop/ingest/CaptureImporter.kt
d7045b1d75496e904c20d4d9c85489a68e6960e4  android/app/src/main/java/com/noop/ingest/CsvParser.kt
33f068a2c634485fc6dcbd457907380b66eece5c  android/app/src/main/java/com/noop/ingest/DebugHealthConnectSeed.kt
5acdbbddf17fd6acc5665c323496c586b4258c9e  android/app/src/main/java/com/noop/ingest/ExerciseTypes.kt
c3613d6d1491637d888213323ea5fd372522dfbe  android/app/src/main/java/com/noop/ingest/FoodHealthConnect.kt
c883e80650ea4a511ef802748cd77219e620bd64  android/app/src/main/java/com/noop/ingest/HealthConnectImporter.kt
38e278141ca66baef74a3aff0cc7e814e4eba757  android/app/src/main/java/com/noop/ingest/HealthConnectLedger.kt
13c5d23ad8484e67d5fe7d97ca44070df7694f73  android/app/src/main/java/com/noop/ingest/HealthConnectWriter.kt
e1ec6a445e5078ce6d92f65042d1d2cf68db9159  android/app/src/main/java/com/noop/ingest/HealthExportPlan.kt
1392ab881bfdf66fa6328aadd9a3e554db6e6521  android/app/src/main/java/com/noop/ingest/HevyApi.kt
37af77ed4ee838fc6cf99277675edecca7d65217  android/app/src/main/java/com/noop/ingest/ImportColumnCoverage.kt
6fb1997a000e6b0afec42fbc3e721074f800cc31  android/app/src/main/java/com/noop/ingest/ImportProgress.kt
8fc81890c0fa63bd36ae5a7bc02a9c91a7ad8a3b  android/app/src/main/java/com/noop/ingest/LabMarkerCsvImport.kt
4ab394d8bc4a4458e8695d16b76887844f65958e  android/app/src/main/java/com/noop/ingest/LiftingImporter.kt
c607e6b1c3572e7035e6cc2f7b9fc19778f94b7c  android/app/src/main/java/com/noop/ingest/MuscleGroups.kt
d4139ac9e237727b252a104ca0935e9420a9203f  android/app/src/main/java/com/noop/ingest/NutritionCsvImporter.kt
8c60789a45cc8f035364777603ec605fbf230ce4  android/app/src/main/java/com/noop/ingest/RawSensorExport.kt
cb131a25e6723ac37357c518b0ff9cf3bb100edc  android/app/src/main/java/com/noop/ingest/RouteExport.kt
6ad577255eae13d56a5f1396f00bdbafbfe39e9f  android/app/src/main/java/com/noop/ingest/StreamCap.kt
44318d84841bbb5a0b2d702f366d218d0a8dfca8  android/app/src/main/java/com/noop/ingest/WearableExportImporter.kt
cd2e4083aa207ab42f14a410d3dec8e4a2e60a4e  android/app/src/main/java/com/noop/ingest/WhoopBiomarkerExportParser.kt
022b58306d2ece57e6a449bfaf3ac7b2ed575315  android/app/src/main/java/com/noop/ingest/WhoopCsvExporter.kt
1271f55266327d776546ec4d7365d62cd464c102  android/app/src/main/java/com/noop/ingest/WhoopCsvImporter.kt
3232fa406959f260edc992ee6ad64ef9faf94c30  android/app/src/main/java/com/noop/ingest/XiaomiBandImporter.kt
e2467e591ea45796b378fb97296614fea8752ef2  android/app/src/main/java/com/noop/location/GpsSession.kt
199e15ee8fcdfce7900cf6cc3703d7af9a4fa4ee  android/app/src/main/java/com/noop/location/LocationTracker.kt
7d1334e2007e3b69d52856dde0ad487a19024bf6  android/app/src/main/java/com/noop/location/RoutePointStore.kt
8fe48709118563aa5683b621ed7e1320fc871418  android/app/src/main/java/com/noop/notif/ActivitySuggestionNotifier.kt
de9be432af86c68cd7c3fa365c4de3cebea62e06  android/app/src/main/java/com/noop/notif/BatteryAlertNotifier.kt
5fb240b983ac1d78b871b1dc7d331ee11743d5f5  android/app/src/main/java/com/noop/notif/BodyMeasurementReminder.kt
08c62a3beb947d25879cf25e155fe31a2b925404  android/app/src/main/java/com/noop/notif/CallAlertController.kt
46da87aaf0595c3339487635e5639d5bd2ca9d8f  android/app/src/main/java/com/noop/notif/CallAlertPolicy.kt
2575c3a3287e631df92beee45f3388a8218ac055  android/app/src/main/java/com/noop/notif/GoalNoticeNotifier.kt
2911f1667223791faee9a07fafbdcdb085120c43  android/app/src/main/java/com/noop/notif/IllnessAlertNotifier.kt
05027325fb1d42af90f9fefed6d3967e9b327889  android/app/src/main/java/com/noop/notif/InactivityNotifier.kt
03f0beefc6037adb46e0a811539ab6ccf306c19f  android/app/src/main/java/com/noop/notif/NoopNotificationListener.kt
a63c1e95ec9389cc5ea239337218cc906dde7f72  android/app/src/main/java/com/noop/notif/PhoneCallReceiver.kt
52fa1663fdd39ec018ae5268e156eb542e096e24  android/app/src/main/java/com/noop/notif/ScheduledReportNotifier.kt
7aebc3d089d1e3a11b856a80a8a38588a6a4fd96  android/app/src/main/java/com/noop/notif/SessionRatingReminderWorker.kt
d407ed246f869c793189fe1e31acdb35cda22fae  android/app/src/main/java/com/noop/notif/SmartAlarmNotifier.kt
2ad04deb986d058f28455d4a2ae3ae392b68c1ae  android/app/src/main/java/com/noop/notif/StaleBatteryWorker.kt
68fb21b46b5e8386bf2f3fdb9b5c8764fb8e70d3  android/app/src/main/java/com/noop/notif/StrainTargetNotifier.kt
457e04b947b6c2918ed0bcf581ca3bdbdcbdc59d  android/app/src/main/java/com/noop/notif/VoipCallClassifier.kt
d09ef23baf6b94d90db7e153f52410c4e0431e6a  android/app/src/main/java/com/noop/polar/PmdControl.kt
94e58832faf2be8b75aa95688b394677166f05b9  android/app/src/main/java/com/noop/polar/PmdDecoder.kt
9c4612f5d047b8577ffcaa6a44338627f1257176  android/app/src/main/java/com/noop/polar/PolarModel.kt
bf40ce1c7deac53500283d2dd58f8310ab732eba  android/app/src/main/java/com/noop/protocol/AlarmPayload.kt
fcf2dd9500a169a1ca258f760eab999d79b60ee0  android/app/src/main/java/com/noop/protocol/BackfillCaptureJsonl.kt
8ae614cafc3403465239f7f71b6d8e4f2b32785f  android/app/src/main/java/com/noop/protocol/BackfillCaptureSummary.kt
6a73912303eaeb4ef6763271027d93a258f39947  android/app/src/main/java/com/noop/protocol/BadClockDiagnostics.kt
e79c293cde12fb848cc1d788106c755f232e49c5  android/app/src/main/java/com/noop/protocol/BatteryPackInfo.kt
160beb5d184c1e752e2af427956e9797846e2920  android/app/src/main/java/com/noop/protocol/ChunkClockDiag.kt
2525482293f7afac300b08afbf0455973a975411  android/app/src/main/java/com/noop/protocol/Crc.kt
d0cf8402f01cfa05ea56d013cb1cf59d10967bcf  android/app/src/main/java/com/noop/protocol/DataRange.kt
a085893bc2512d37ab6208db12265b1bb66f08b2  android/app/src/main/java/com/noop/protocol/DeviceConfigReadProbe.kt
e183156d8fe8815a7d02bb5480b784d1eb02e1d2  android/app/src/main/java/com/noop/protocol/DeviceConfigWriteGate.kt
f76ea0daec37038344a7fe2e0188a1e4649bc757  android/app/src/main/java/com/noop/protocol/DeviceFamily.kt
9b34098810c4457680990c6b8853a6ef07eb02b2  android/app/src/main/java/com/noop/protocol/EcgResearchAllowList.kt
58fb699e5ac455b34547f4d477dd04704266bc14  android/app/src/main/java/com/noop/protocol/EcgResearchLog.kt
7fc31f2129cd110f4e1c536488fab36100b69117  android/app/src/main/java/com/noop/protocol/EcgResearchStats.kt
658a7423c2ec0fae003c22f58bda6ef4dcb8149a  android/app/src/main/java/com/noop/protocol/Enums.kt
21f138ddab4eeebeb7889442158a9f4b02dff0ef  android/app/src/main/java/com/noop/protocol/FeatureFlagProbe.kt
b6b6427aa1aa66cd701bd5b6acf16445e6fb0409  android/app/src/main/java/com/noop/protocol/FirmwareGateDiagnostic.kt
3a492ae8f21c79db005acc1d205bee643eb15898  android/app/src/main/java/com/noop/protocol/Framing.kt
b419985e795f2b7fbae74103825f3cb30c1d42cd  android/app/src/main/java/com/noop/protocol/GenericHrProfileGate.kt
825c7e871175d8ea29d3015cb21e4df43ce2f225  android/app/src/main/java/com/noop/protocol/HapticClock.kt
17026b377a011afa4de9cb74bd77ed11cc3c439e  android/app/src/main/java/com/noop/protocol/HelloIdentityProbe.kt
668b60e3615c4abb2a334375397dffabdbf3320c  android/app/src/main/java/com/noop/protocol/Hex.kt
d529f2f6b597aad614709afc734f766366372d0a  android/app/src/main/java/com/noop/protocol/HistoricalLayoutSupport.kt
f36d7bc144923631527e85c69ceff21201c8e2a8  android/app/src/main/java/com/noop/protocol/HistoricalStreams.kt
f8a32465e2bd79ce3e9b8789cfda522a82545223  android/app/src/main/java/com/noop/protocol/LiveSessionHaptics.kt
247d78b18e45398845e949adf646cd06ff63f04b  android/app/src/main/java/com/noop/protocol/ParsedFrame.kt
5ca422b0001068c5c5a0eebf03f710943f416f4e  android/app/src/main/java/com/noop/protocol/PpgHr.kt
a73c7882415ec9e5175458b8d7e18de0903f1e39  android/app/src/main/java/com/noop/protocol/R22Disable.kt
e368775efe0a97fa13859a1488aec2bd984c7166  android/app/src/main/java/com/noop/protocol/SetClockPayload.kt
7705bd88462fc7dd40a60103ccd39a678de3ed03  android/app/src/main/java/com/noop/protocol/StrapSharing.kt
c7eaceefb29516cf2bcaebef412057b4e4efcb8c  android/app/src/main/java/com/noop/protocol/Streams.kt
f8220398db3deb0e175acd8f1732656e7b4e9d1b  android/app/src/main/java/com/noop/protocol/Whoop4HelloSerial.kt
955546266a9cd448fa12eef7f35f213833d6fb53  android/app/src/main/java/com/noop/protocol/Whoop5Config.kt
2beb95b7c446f5d4283ea5b182b710f79c6c2bea  android/app/src/main/java/com/noop/protocol/Whoop5Ecg.kt
896df70c7a0c0612870002d95fe231dfda07a6fd  android/app/src/main/java/com/noop/protocol/Whoop5EcgProbe.kt
165e12fda37e060e2d82ee916ca65fd657e65b3b  android/app/src/main/java/com/noop/protocol/Whoop5RR.kt
78e7923c677e4699a0aa4423c810eab84a4d6aa9  android/app/src/main/java/com/noop/protocol/Whoop5RawImu.kt
33a213bdcf222b4d7428fb8524b95b5ce41fda4a  android/app/src/main/java/com/noop/protocol/Whoop5RawOptical.kt
e0e59f80a531b809da9013bcf29da0e1502b1952  android/app/src/main/java/com/noop/protocol/Whoop5Variant.kt
765a4478a3dd04c19bdaaa574853226424430d0a  android/app/src/main/java/com/noop/push/EndpointScopedProgressStore.kt
7494bd30fa6ec8da64b6862e132bb4f716fc90e5  android/app/src/main/java/com/noop/push/PushCapabilities.kt
9d7dce42814196b0e925b39f103e7dd33a0bd078  android/app/src/main/java/com/noop/push/PushCoordinator.kt
0c6b0264fcbb9ae8d97102bbf920cdb1ccef5dd8  android/app/src/main/java/com/noop/push/PushDao.kt
15651b4f67f03aa32cd5c4510960f242e14fcd45  android/app/src/main/java/com/noop/push/PushEndpointPolicy.kt
9e21a1f15722def33f163b5b187fa8245e17b982  android/app/src/main/java/com/noop/push/PushFailure.kt
9f26262d833f47aaceae14cb737a292736bfecc4  android/app/src/main/java/com/noop/push/PushHttpTransport.kt
c42c69dc7e6d56872fc2640d15ad4382965abe67  android/app/src/main/java/com/noop/push/PushModels.kt
212d415b9f3b820c7f801f61596ef691ad77aca7  android/app/src/main/java/com/noop/push/PushProtocol.kt
fd00967bd299980cf1d09f7ef9fada2974380fa4  android/app/src/main/java/com/noop/push/PushRunSignal.kt
e8119ed1918f97c87d367cef00349a56414ce387  android/app/src/main/java/com/noop/push/PushWorkerGate.kt
ad234458975a9a287685652c4934686a77006b12  android/app/src/main/java/com/noop/push/SelfHostedPushScheduler.kt
caddcdb18d5c368b16783de49c47c66a3361b786  android/app/src/main/java/com/noop/push/SelfHostedPushSettings.kt
d1a97537f3f198982c0284146747de4bcc84f327  android/app/src/main/java/com/noop/push/SelfHostedPushWorker.kt
8f0d0c81e909d20c4ecf5e305f185d1a87070314  android/app/src/main/java/com/noop/push/SharedPrefsPushProgressStore.kt
5bdeb6de34ddb45238725cdb9e05f8532ad06fe4  android/app/src/main/java/com/noop/testcentre/AndroidDiagnostics.kt
d802416efc7f0793a5527bad8f971e10bfa80f1d  android/app/src/main/java/com/noop/testcentre/BatteryGuidedCapture.kt
f6d0c6574fc34640fd16508f25895fc0e591c796  android/app/src/main/java/com/noop/testcentre/BundleRobustness.kt
23b21075fa6dc7bff053ad2ec4a1ee47d708cb2f  android/app/src/main/java/com/noop/testcentre/CaptureAccumulator.kt
f87ebf0bef22caaf170d16b87e420583bdfdc4eb  android/app/src/main/java/com/noop/testcentre/DeviceInventory.kt
2dd63f20c3ce1934e559e8e611ebeb5f883b2060  android/app/src/main/java/com/noop/testcentre/DisplayPerformanceMonitor.kt
1c3e0e51d298cd45d54157713c5d307891d2e3bb  android/app/src/main/java/com/noop/testcentre/DisplayScreenshot.kt
7ffaf14bb4ed56ee6811c793a5fa37aa6c06363a  android/app/src/main/java/com/noop/testcentre/GroundTruthCollector.kt
41169f7f878bf313d97a43a02967b159d27c2901  android/app/src/main/java/com/noop/testcentre/ImuSessionFileStore.kt
a64118b3d69e7531d0c8364a40042bfa18ebf1fe  android/app/src/main/java/com/noop/testcentre/ReportCompleteness.kt
72c8561f612e508a1f986e1a13248efee21b0a78  android/app/src/main/java/com/noop/testcentre/ReportReviewGate.kt
ff9338964146fd6ec396d1859a1dcf92803e8155  android/app/src/main/java/com/noop/testcentre/TestBundleAssembler.kt
d8a0adf5503c71331e0af3d1d101d8b2244b1dfb  android/app/src/main/java/com/noop/testcentre/TestBundleMeta.kt
d071866dfde1612a7feb77d8f3d616aa23e02895  android/app/src/main/java/com/noop/testcentre/TestCentre.kt
ac7fbf84ba61f1782c84adfdc1adcf63a9e67eff  android/app/src/main/java/com/noop/testcentre/TestCentreLayout.kt
053ff3633d85ef323bc9e7ba288951fb8f80b777  android/app/src/main/java/com/noop/testcentre/TestDomain.kt
5e8c7b7c8f02c5e4c55ec7bc8f3a90d289f6cabb  android/app/src/main/java/com/noop/testcentre/TestModeRegistry.kt
3f8dc972704c31d39266d4a3d2d7ebe4a54f20be  android/app/src/main/java/com/noop/testcentre/TestReportFlow.kt
af13625688eb4c73728fbb83a823984d8a7de96b  android/app/src/main/java/com/noop/ui/ActiveDayCycle.kt
8916e504ccfeb436b4749761aac44726a0464fa4  android/app/src/main/java/com/noop/ui/ActiveWorkoutClock.kt
aed0f883569f7a8b4aeb61dce8ecfde1ee5beab9  android/app/src/main/java/com/noop/ui/ActiveWorkoutStore.kt
db45d0b225ce485f60031e85d4842dc6f91c1f70  android/app/src/main/java/com/noop/ui/AppChangelog.kt
9d90ca1796c2ae992b165db828e88490c5b8d500  android/app/src/main/java/com/noop/ui/AppLanguage.kt
5613370c261def39bdecb2e32154fc9805080982  android/app/src/main/java/com/noop/ui/AppRoot.kt
dcea83194071d844b196deea7389f980fc33f908  android/app/src/main/java/com/noop/ui/AppViewModel.kt
50a80b5c449683849956a38078c96c3063867d14  android/app/src/main/java/com/noop/ui/AutoWorkoutPrefs.kt
1fea494e74d2f30b5463e26bc942ffd6eb01c297  android/app/src/main/java/com/noop/ui/BackgroundImage.kt
36b2fc00c0e36c8953db2f52404b87dc9104c8e4  android/app/src/main/java/com/noop/ui/BackupSync.kt
fb633f9b295924ea1f1847cec639055881a8392f  android/app/src/main/java/com/noop/ui/BiofeedbackPrefs.kt
7bc5e20b00bd100fb769d6418ec7d53d1e4b10f2  android/app/src/main/java/com/noop/ui/BlePermissions.kt
e09f97cb7b27fbe01f34f1966d7414627d7a5498  android/app/src/main/java/com/noop/ui/ClockPrefs.kt
044c4b35ed150ce044e8da949cb860cb10525be7  android/app/src/main/java/com/noop/ui/CoachBriefScheduler.kt
48e9253dca0a43594771228a77e0b6086a4b858e  android/app/src/main/java/com/noop/ui/CoachReminders.kt
b20cb55ac3dd8b1137fd424447ba4c40d060ea77  android/app/src/main/java/com/noop/ui/CoachTodayPrefs.kt
2940422afe3cd60faae81e8187b422cb72a1db06  android/app/src/main/java/com/noop/ui/CoachViewModel.kt
1852bad4b6b0d8f2571cc22e6f2d3f6a66356a9a  android/app/src/main/java/com/noop/ui/CoachVoiceInput.kt
8b6974c8c8a51e195d4da9161285e726e1949b6e  android/app/src/main/java/com/noop/ui/DebugExportScheduler.kt
877071652a2d38c90c8d7d5459a748bd7f560dd9  android/app/src/main/java/com/noop/ui/HapticPrefs.kt
822bc963e51ca7f3e73a0df6f55675924c3d1373  android/app/src/main/java/com/noop/ui/HealthConnectWeightSync.kt
4580af1c4662d0ff29407344a63d7e4a16928ea0  android/app/src/main/java/com/noop/ui/HealthVitalsLogic.kt
ee1c173321b6fd90c39978cd531fe4f9da27042e  android/app/src/main/java/com/noop/ui/InactivityPrefs.kt
bd5d91dd46ff3f570cb9195ea559c45e6c2dae96  android/app/src/main/java/com/noop/ui/JournalCatalog.kt
2a08542a0bc7d5e397592082b168067bd2d4faf9  android/app/src/main/java/com/noop/ui/JournalLog.kt
ec05b52f24c0ce8cd7b1a32d57f577f3c57066c0  android/app/src/main/java/com/noop/ui/LiveConsoleReadout.kt
57ba877e76606f0d0d2f254e8dda4b12f1d5bd16  android/app/src/main/java/com/noop/ui/LogExport.kt
c915eb36f36ba20330cbf4c86a42045f3edddb31  android/app/src/main/java/com/noop/ui/LogicalDay.kt
a4c2c90a8b6fbc743ff19a5ed2b85986f7c36148  android/app/src/main/java/com/noop/ui/MainActivity.kt
0475858b9bc919e778ee8e403cbceecc05a2e1f5  android/app/src/main/java/com/noop/ui/ProfileAvatar.kt
b57d86ceb77048dcf6c7a8486ee6110f1e3cdd05  android/app/src/main/java/com/noop/ui/RawDonationRecorder.kt
128400f9a04af086381ff0656c5bc84a201f1358  android/app/src/main/java/com/noop/ui/StrapLogBuffer.kt
ff56c0e141af879454a0ae72b3315280b98b7eaa  android/app/src/main/java/com/noop/ui/StressDaytimeMode.kt
f0511c4569ff64e79d7a62d80765026ad7a28f6a  android/app/src/main/java/com/noop/ui/StressNudgeCenter.kt
1ad3ae7cf6399857e0c9ff01f2e75b3e8b5f9fc9  android/app/src/main/java/com/noop/ui/TodayMetricsLogic.kt
2088d31dd00e442c38c33985e809373f87547f3f  android/app/src/main/java/com/noop/ui/Units.kt
e1dedad5f68659b89178ba50f0629d5840448590  android/app/src/main/java/com/noop/ui/UpdateStore.kt
703877601bf85fe17d24357fe4132b4eb2baa784  android/app/src/main/java/com/noop/ui/WhoopMergeRunner.kt
8f51022044c2d538ca7bbf40377b5e0924a3c72b  android/app/src/main/java/com/noop/ui/WorkoutEditing.kt
e58eed6af7da6226341b2e081a6cbabcd5230854  android/app/src/main/java/com/noop/ui/WorkoutVoice.kt
aee86803a8d250bdde30a059eb07d571badeca25  android/app/src/main/java/com/noop/update/UpdateAvailability.kt
b4caba3ff514117cd3d5505682b6734b2a357026  android/app/src/main/java/com/noop/update/UpdateCheck.kt
3411f8a63c01752ffa7e3e04c06b295f22faa0f8  android/app/src/main/java/com/noop/widget/CoachBriefGlanceWidget.kt
9c69fb2b738401d6bf5a55f0210bcce72e005f8b  android/app/src/main/java/com/noop/widget/CoachBriefWidgetReceiver.kt
57b6e549b83e109105136a09c6c4dbe376f06e0e  android/app/src/main/java/com/noop/widget/GoalsGlanceWidget.kt
9ee06c7cef7afdec18f4f82e985306c4c7da5143  android/app/src/main/java/com/noop/widget/HrGlanceWidget.kt
1138b026bc2a6fcac67a5dcd31570830b94c1ac2  android/app/src/main/java/com/noop/widget/HrTrace.kt
fc6b88a0e497fe88536904579450aac74fa9ace9  android/app/src/main/java/com/noop/widget/HrTraceRenderer.kt
be0f3b948c602f7d2a1c0832ff1cc581191445eb  android/app/src/main/java/com/noop/widget/HrWidgetReceiver.kt
b1193655f64fd7dfedce64b152fab950e9b96792  android/app/src/main/java/com/noop/widget/NoopCompactGlanceWidget.kt
efdc00ca73ac2b6ced469dc7be17e2aaf600624b  android/app/src/main/java/com/noop/widget/NoopCompactWidgetReceiver.kt
81d31e19ec2076cb26f4884dcc8ae06d23631164  android/app/src/main/java/com/noop/widget/NoopGlanceWidget.kt
805e313398cb994353af88bd97f29ac8101e915c  android/app/src/main/java/com/noop/widget/NoopWidgetReceiver.kt
a661795399454018aafbaabdd303e105f5154639  android/app/src/main/java/com/noop/widget/StressGlanceWidget.kt
7ffd3243451058ce5228354a181ee771d57fbb83  android/app/src/main/java/com/noop/widget/StressTrace.kt
ebd069ec9a760b706424cfdea1c8e0986567cd14  android/app/src/main/java/com/noop/widget/StressTraceRenderer.kt
0e5e20e93dad1a28c9f379590655e7bcd56f809d  android/app/src/main/java/com/noop/widget/StressWidgetProducer.kt
abcba01bdc9f48f9a14bc10ea9d23532235b818a  android/app/src/main/java/com/noop/widget/StressWidgetReceiver.kt
8cd7f5d6d43031f33188352c08f78f81419f4237  android/app/src/main/java/com/noop/widget/StressWidgetRefresh.kt
bc2f171e5c9d9c62876f75c1840397545209a255  android/app/src/main/java/com/noop/widget/WidgetSnapshot.kt
761aa199cfea331c1b0d55ce383cd417ec1ee7c4  android/app/src/main/java/com/noop/widget/WidgetTelemetry.kt
3261157b61a2ae15378debe2539a3e2e9459de8e  android/app/src/main/java/com/noop/widget/WidgetTheme.kt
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
48b5d48889e57867f8210fdd1140eced9b24d602  android/app/src/main/res/drawable-nodpi/coach_marv_avatar.png
a970114c08ceeb1b6c83fea97ea878f9ca25d7e0  android/app/src/main/res/drawable-nodpi/coach_svea_avatar.png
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
30ae29bf7f971eefc8204dc00db414ba52778a28  android/app/src/main/res/drawable-nodpi/forge_alps1.webp
afa0a0f3964414c79f0f11b6f8f58f9844a64b51  android/app/src/main/res/drawable-nodpi/forge_alps10.webp
7463977cadc6d4d20b8b3624d281bc57f134cd88  android/app/src/main/res/drawable-nodpi/forge_alps2.webp
d555c1038322f5139c2409cd01f6b6011c2f7506  android/app/src/main/res/drawable-nodpi/forge_alps3.webp
3540440bb10c117234cfa277eab002da1f521d78  android/app/src/main/res/drawable-nodpi/forge_alps4.webp
92f2846add44de3407ba7e033dda473c07602afa  android/app/src/main/res/drawable-nodpi/forge_alps5.webp
826d190f42143c2c0e0dbab9ceafa6af030e1612  android/app/src/main/res/drawable-nodpi/forge_alps6.webp
9d549650faebdec4aad0df611541bb63a88727f7  android/app/src/main/res/drawable-nodpi/forge_alps7.webp
b94b3a909ddf29c7c0da1ee2fc81f99fdcc604a4  android/app/src/main/res/drawable-nodpi/forge_alps8.webp
81a2e2f03a220a8d7be78b8fd5bd2cf2fa77bf1e  android/app/src/main/res/drawable-nodpi/forge_alps9.webp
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
c509fa466928e0e90615bab151bad1bc262a5a05  android/app/src/main/res/values-de/strings.xml
ff914b5502b79609b97cee75ecc38db598ffac6f  android/app/src/main/res/values-es/steps_view.xml
6fefd2cc85d082c1425520924ea79d2614a7803b  android/app/src/main/res/values-es/strings.xml
05f99961097384bd0a5dadb9ead9010caec15954  android/app/src/main/res/values-fr/steps_view.xml
3638d328e37fc66b6bcf1bb27177624d9d7e580c  android/app/src/main/res/values-fr/strings.xml
bb8b8a078c8456022f0b2b7583503e2966ba9be6  android/app/src/main/res/values-it/steps_view.xml
2d36d9fd481e13ca7b084467e899926340850a11  android/app/src/main/res/values-it/strings.xml
5cb22c6b8c0ba15b1dedeb315bc289e65b5a0658  android/app/src/main/res/values-pl/steps_view.xml
9230c954f3a459b5f9de90889236f8c0a02c0b48  android/app/src/main/res/values-pl/strings.xml
bedc42884e1e8292418c157b14c11771046e3820  android/app/src/main/res/values-pt-rPT/steps_view.xml
6cb1b2ba493087184a8febbac49f7f796345ba2e  android/app/src/main/res/values-pt-rPT/strings.xml
b7dd1b31b6a90ff0044dc611892dfa3d432f10dd  android/app/src/main/res/values-ru/steps_view.xml
e0a5f4321837dbd42f935c21fbcc594c1a62ff8d  android/app/src/main/res/values-ru/strings.xml
701592ce3a255751f936e811fa5133fd540233d9  android/app/src/main/res/values-zh/steps_view.xml
ecdc67af9c4904f5a9bf344ad31d086f3a868ce5  android/app/src/main/res/values-zh/strings.xml
f3709d05a51b4335115e1d26272ec78a01bcb506  android/app/src/main/res/values/colors.xml
74b4ecbb76296a605dd440e200dfa688051b1c40  android/app/src/main/res/values/steps_view.xml
4591ea51c3afee73c4081e1c26b92183a06cfc86  android/app/src/main/res/values/strings.xml
6c2e2a13233d73c2c480211452017c2445a4b714  android/app/src/main/res/values/themes.xml
c206c2a2cd152865a8f97af87f351ee3eae46bd8  android/app/src/main/res/xml/coach_brief_widget_info.xml
52193322bd292c60143fcbbfaa9ba5a013a3a3a9  android/app/src/main/res/xml/data_extraction_rules.xml
a9faaad430aa23c2eaa85bf2344ad3d63ca34151  android/app/src/main/res/xml/file_paths.xml
40574733d86349c827df6e55c9d04b32a3a4fc3b  android/app/src/main/res/xml/goals_widget_info.xml
562646e5a0ab28072ede8cdba003a9fbedbbfa78  android/app/src/main/res/xml/hr_widget_info.xml
b74873aff6891913de883520c19243490d4eb5ba  android/app/src/main/res/xml/network_security_config.xml
a6647c2a271e7e956763dc4700f31fc992a5dec6  android/app/src/main/res/xml/noop_compact_widget_info.xml
5fd0b7578ba6f48ee59fe46bb9a1605d32616256  android/app/src/main/res/xml/noop_widget_info.xml
67f6d8cbdbccaab9ab727e06071783e9d26a8e07  android/app/src/main/res/xml/stress_widget_info.xml
5ae10752826a27271681ccf109abccfe1252f2f3  android/app/src/test/java/com/noop/BuildIdentityTest.kt
d62a124371cdc47b937ae0275fc2ac0d71a38ae7  android/app/src/test/java/com/noop/CrashCaptureTest.kt
7fb625963fa282a351c712b77d1a474ecec641d7  android/app/src/test/java/com/noop/ai/AiCoachContextTest.kt
39b669dd9210198c5a0ee4575c7eeb7eb836104b  android/app/src/test/java/com/noop/ai/AiCoachCustomUrlTest.kt
8689582237f3fa295c7e74db9f74f3846b75fe59  android/app/src/test/java/com/noop/ai/AiCoachEmptyReplyTest.kt
da6e235982a4d9c6dac53e107127271d44d302ae  android/app/src/test/java/com/noop/ai/AiCoachStressLineTest.kt
5c09cefc93322cd3347a7376cbc246a453665adc  android/app/src/test/java/com/noop/ai/AiCoachVisibleWorkoutsTest.kt
4f9d5ad90834d7f7bc9c27099070c7ccdc67c8a6  android/app/src/test/java/com/noop/ai/AiCoachWorkoutBlockTest.kt
3f8e0c65c3a26194c456b1f249ae1b3d4c2f4b88  android/app/src/test/java/com/noop/ai/AiKeyRejectionTest.kt
63c98d270c434ba0b101d856c713cc9ad5da4568  android/app/src/test/java/com/noop/ai/CustomModelCatalogTest.kt
97efeafec6994d2b0fa1ed5b87c8957866c4b7d7  android/app/src/test/java/com/noop/ai/CustomUrlLocalityTest.kt
7fedadda0716c5ef3181796d1287e44d663034f9  android/app/src/test/java/com/noop/ai/GeminiModelParseTest.kt
339552b4fcf166a9d8fd996d4eb61677f4642742  android/app/src/test/java/com/noop/alarm/PhoneAlarmWeekdayTest.kt
b1bc9d5e0abfa058d3efc9e388427f823910a985  android/app/src/test/java/com/noop/alarm/SleepWindowWatcherTest.kt
ea54fb191bba6148362d8628a2069d967fcfef6b  android/app/src/test/java/com/noop/analytics/ActivityCostEngineTest.kt
7206a84076f7d1bac870ecf2c26c59400f7d809f  android/app/src/test/java/com/noop/analytics/ActivityHeatmapTest.kt
6b7c400be37cd9c1ea347d3d1187c7b96ff4753a  android/app/src/test/java/com/noop/analytics/AdaptiveExpenditureEngineTest.kt
842e9cde853099fb501888563949b3b88fe1f82a  android/app/src/test/java/com/noop/analytics/AlarmReadbackTest.kt
ffe54a3a90576ca7aceb3f1c8a765ba42b5ee365  android/app/src/test/java/com/noop/analytics/AnalysisPhaseTallyTest.kt
338b24af7db094647f482512b1bbc60ffc3fde2f  android/app/src/test/java/com/noop/analytics/AnalyticsEngineDayBoundsTest.kt
50617a234b23b9ead3cf595fa821bb9410aa4853  android/app/src/test/java/com/noop/analytics/AnalyticsEngineDaySliceTest.kt
d6d42bf1b61681de2d0232572dd1c25f33cc2177  android/app/src/test/java/com/noop/analytics/AnalyticsEngineDayWindowSkewTest.kt
450a464ee4a60491e61e0ce152666784d3522510  android/app/src/test/java/com/noop/analytics/AnalyticsEngineDstMembershipTest.kt
dd9d3442943b036d45091264a37f7b1461b3258b  android/app/src/test/java/com/noop/analytics/AnalyticsEngineHrOnlyDayTest.kt
103590bb0435d340029b5623ff3b724d14964fc7  android/app/src/test/java/com/noop/analytics/AnalyticsEngineProvidedSleepTest.kt
d393a40c242db3611903271a6e7e7a3ecd7e06cc  android/app/src/test/java/com/noop/analytics/AnalyticsEngineRefusedMainNightHrvTest.kt
72fdb90f8884213edea9423a3774e1e1e67e7965  android/app/src/test/java/com/noop/analytics/AnalyticsEngineRestTraceContractTest.kt
0e1c35c1f6d5e9d121ea9045489a6d28c7046ff0  android/app/src/test/java/com/noop/analytics/AnalyticsEngineSleepNeedFloorTest.kt
bea612470b61dcda670e20063c4874ce7cf5740d  android/app/src/test/java/com/noop/analytics/AnalyticsTest.kt
8c2d5f17df241d04d8315bb15e33793f6e01f415  android/app/src/test/java/com/noop/analytics/AnalyzeRecentDayCacheTest.kt
a946f723778378eaf2d84bc3ab9d3797e759accd  android/app/src/test/java/com/noop/analytics/BanisterBaselineTest.kt
d15506d6688af73e8982482cdde171861b106f57  android/app/src/test/java/com/noop/analytics/BanisterParityOracleTest.kt
447c20023e49153eb3910df481e91197dc35b357  android/app/src/test/java/com/noop/analytics/BaselineSeedingTest.kt
8a407912ccdbe3dd86d9c3f3961a3c0ce70efa7a  android/app/src/test/java/com/noop/analytics/BaselinesSigmaDaytimeTest.kt
677de59bf92d8ed4d6a389a0304bea43c1d732d9  android/app/src/test/java/com/noop/analytics/BaselinesTraceTest.kt
732e1d751cfded0e5d21bf18fc68b445d3d4e32c  android/app/src/test/java/com/noop/analytics/BatteryCriticalAlertTest.kt
fcb16b80bea8dabe7ab271d31203edcc96988e3e  android/app/src/test/java/com/noop/analytics/BatteryEstimatorTest.kt
fa60ec5fbce4d13bcb1a5cc071134b6b6b4f382e  android/app/src/test/java/com/noop/analytics/BatteryEstimatorTraceTest.kt
90d227178e2980ccc6c6372bf60d751ffb35ebe1  android/app/src/test/java/com/noop/analytics/BatteryRuntimeAlertTest.kt
01286895ce7a98d3e8d6dd21d49c57947c32a60b  android/app/src/test/java/com/noop/analytics/BatterySocLineFormatTest.kt
c36e43bbc84bd84610cc64a5ee70b73f5fe8e1f5  android/app/src/test/java/com/noop/analytics/BoutCalibrationDiagnosticTest.kt
2ff616bb2f5078d9e37034b3595f31bfe9ec9203  android/app/src/test/java/com/noop/analytics/BreathPacerTest.kt
ff205945bbd5b447123d227b4357b8e473af70d7  android/app/src/test/java/com/noop/analytics/BreathProtocolPlayerTest.kt
4dbc60c86d9067647ae8c7649abc273d24d09b2e  android/app/src/test/java/com/noop/analytics/BridgedNightGroupsTest.kt
43c751f6f45b20bea0be58b6f051957895248dd8  android/app/src/test/java/com/noop/analytics/CaffeineCutoffTest.kt
e92588d3961a549c0a94cd19bf58c4d5b10077b5  android/app/src/test/java/com/noop/analytics/CaffeineDecayTest.kt
2f0247bf3db6c147f7766a7418b4c30f77e36afd  android/app/src/test/java/com/noop/analytics/ChargeBaselinesTest.kt
f813ca27ed5dafb5e7c085b1bc4bd791b53c0fb9  android/app/src/test/java/com/noop/analytics/ChargeEffortRestScoringTest.kt
47eac3dea4f59afae28ccaf0af36bfd9744b4ca2  android/app/src/test/java/com/noop/analytics/CircadianEngineTest.kt
b43feb87f2e4aefa962e26ad087309ab02db87de  android/app/src/test/java/com/noop/analytics/ClockFormatTest.kt
dc68fcd67dfa7be7854c4aabea18a0d551223fd0  android/app/src/test/java/com/noop/analytics/CoachSuggestionsTest.kt
c29e8a23f4fe41489516bcc09ac884cd5ab5f09e  android/app/src/test/java/com/noop/analytics/ConnectionReadoutTest.kt
561e464bf654a868a353656c079122e1b23716e1  android/app/src/test/java/com/noop/analytics/CoreParityTest.kt
91562b74c921488dea0f3aa997c694e5e8831976  android/app/src/test/java/com/noop/analytics/CyclePhaseEngineTest.kt
428c8b394a0d251f3a9ed804fa1f2fff64a7f670  android/app/src/test/java/com/noop/analytics/DayBoutHrMaxAgreementTest.kt
38b5c2360cc26a8e5b09273c23207c7b302e1b91  android/app/src/test/java/com/noop/analytics/DayCacheConfigFieldTest.kt
a771450531ef97b1b6c007b637ff4afcff3cb94e  android/app/src/test/java/com/noop/analytics/DayCacheMissReasonTest.kt
8422dd5a6e4b4f46780be738c3d91202c711410b  android/app/src/test/java/com/noop/analytics/DayCaloriesTest.kt
9af0b889f3a5b04dfc8ac6c53307a72f41a48dda  android/app/src/test/java/com/noop/analytics/DayCycleResolverTest.kt
2734355cbaa801a585b0266fa3e4f7b7163b9a8b  android/app/src/test/java/com/noop/analytics/DayOwnerResolverEquivalenceTest.kt
f4d41d345dbbbd76b625f8190ef0b9d1bbcfe5de  android/app/src/test/java/com/noop/analytics/DayOwnerResolverTest.kt
7a545c8b98a6c493c26503c9d85ed60ebcf9bf3f  android/app/src/test/java/com/noop/analytics/DayOwnerSingleCandidateShortCircuitTest.kt
8caf4f0bae465c52efc10f76ed4868f5197e3ba3  android/app/src/test/java/com/noop/analytics/DaytimeBaselinesTest.kt
997fdfb9bd6fbb51e2cbe1f95bedcda9012188f2  android/app/src/test/java/com/noop/analytics/DaytimeStressTest.kt
e46525f6187fe75aad2adf40bb981ed1a939a2de  android/app/src/test/java/com/noop/analytics/DetectionFunnelTest.kt
c3faee746bfa84b26028403b778518fedd43d637  android/app/src/test/java/com/noop/analytics/DeviceEraEpochTest.kt
010e175bc7371b8193a2b40c4e2467026fc25dbd  android/app/src/test/java/com/noop/analytics/DismissedSleepDedupInteractionTest.kt
df9617744f7ecdaa63b1bccbdf765ef9afd95360  android/app/src/test/java/com/noop/analytics/DismissedSleepGuardTest.kt
e01560a18c24a0d76148b20ff773456904fc6dcf  android/app/src/test/java/com/noop/analytics/DisplayTraceTest.kt
2bc62990b7ed3cd2b265d36d30547944f3ad409d  android/app/src/test/java/com/noop/analytics/DoseResponseEngineTest.kt
7b6ba40f3417fed7a7231df1c99eaf1f7850458b  android/app/src/test/java/com/noop/analytics/DuplicatePairRatioTest.kt
57b83d7c07113a9a14da9889c7bcfd954d71956e  android/app/src/test/java/com/noop/analytics/EffectRankerTest.kt
ae1c6b703e75c421a761ff57bcd19c58b56f44fd  android/app/src/test/java/com/noop/analytics/EffectiveEffortTest.kt
6869b71a21488cb9fb18b4ce67e407d9cbfc4f99  android/app/src/test/java/com/noop/analytics/EffortDayCalibrationTest.kt
c6c346c7a17ee59302cd89efeaa87ed9d2fd1d40  android/app/src/test/java/com/noop/analytics/EffortMethodThreadingTest.kt
5a7c08eb711cafc0f731bdc3bb9af781bce55060  android/app/src/test/java/com/noop/analytics/EffortScoreFunnelTest.kt
c6baa31921c5ba1f18ccfd37fb4eb6603cf20d5f  android/app/src/test/java/com/noop/analytics/FitnessAgeEngineTest.kt
82ea91d9decc0803b1e7caff8c244e67e8c8366e  android/app/src/test/java/com/noop/analytics/FusionResolverTest.kt
223eda0d8bb1497b4df9e6fd98c15c17c95b8a7a  android/app/src/test/java/com/noop/analytics/GuidedCaptureProgressTest.kt
fe61383563657645be934cff76b3ae56de2b24df  android/app/src/test/java/com/noop/analytics/HRVReadinessTest.kt
bbc5ea48c6ea80de6906d55a2ba57d81cbbf9284  android/app/src/test/java/com/noop/analytics/HeartRateRecoveryTest.kt
b2cd73c0aa1a992ee800841a67a9564919bc3557  android/app/src/test/java/com/noop/analytics/HrDownPacerTest.kt
741054a3607ed47ee332eb1bfb8c534cb268050e  android/app/src/test/java/com/noop/analytics/HrOnlyPhysiologyIsolationTest.kt
e0e060a31f0466b71082796dd6525142bf71772f  android/app/src/test/java/com/noop/analytics/HrZonesTest.kt
8ca887500590cace997e5033deeacf9b608a4056  android/app/src/test/java/com/noop/analytics/HrvAnalyzerGateTest.kt
afbf7ba95a3e4a31cd496f1d3f7ad5fe1d1bbd1a  android/app/src/test/java/com/noop/analytics/HrvAnalyzerRollingTest.kt
1d2c9fb7ad32d10ac40d6a5f4b20972c9f6bb6d4  android/app/src/test/java/com/noop/analytics/HrvAnalyzerSampleOrdTest.kt
7ccde4ab747eb18eeae4c54b4e8d2cfaa16e5f40  android/app/src/test/java/com/noop/analytics/HrvAnalyzerSdnnIndexTest.kt
7b138d082daed7602a8893484175f625222cb470  android/app/src/test/java/com/noop/analytics/HrvAnalyzerTraceTest.kt
79ec45c69740b8c2d3651f5c9d6383883e1e6bbe  android/app/src/test/java/com/noop/analytics/HrvArtifactDensityTest.kt
cc27cfc21ab9d67641e18e716ee8cf01e34046a4  android/app/src/test/java/com/noop/analytics/HrvBaselineRecalibrationTest.kt
f0f0f5e14c22914c61dc715a09cb2d0cef7349ee  android/app/src/test/java/com/noop/analytics/HrvCleaningPreservationTest.kt
01c5a130d30a0ddea0ac8de115daa1cee3e55f33  android/app/src/test/java/com/noop/analytics/HrvCollapseOverCountTest.kt
61f932d2a2a819467d835c4b2d3556891fc98c2e  android/app/src/test/java/com/noop/analytics/HrvDiagnosticRowsTest.kt
443299a75a930f64ff9cc868d10ea67ecaedb014  android/app/src/test/java/com/noop/analytics/HrvFreqDomainTest.kt
c22f32e17124f2f00de3e8a2112bc307b30d7f47  android/app/src/test/java/com/noop/analytics/HrvGapAwareTest.kt
6c9acb8988b75f897f2017f8fa04e4b537fee6a5  android/app/src/test/java/com/noop/analytics/HrvOverCountGateTest.kt
7e62141699aaf27089c19c48827ae9222fc41c0d  android/app/src/test/java/com/noop/analytics/HrvRrCoverageTest.kt
597bed5fa8612f158eee1badafb9901dccfdf2aa  android/app/src/test/java/com/noop/analytics/HrvWindowSweepOracleTest.kt
3664ab95f871a32dfb089fd9dfba677b3c795b94  android/app/src/test/java/com/noop/analytics/HydrationGoalTest.kt
e2ecda72d3ba0f4b7c9cdc4a13f337ee997e5637  android/app/src/test/java/com/noop/analytics/HydrationImportTest.kt
7426ef072a02e531f6d22f36b6cb95dbb3939afb  android/app/src/test/java/com/noop/analytics/HydrationRemoveTest.kt
1ac3b043a370e8b3de35f2069aa61dbddca77f7f  android/app/src/test/java/com/noop/analytics/HypnogramCoverageTest.kt
8ca1579bd6f1919a0338e95802349ed7c83214a9  android/app/src/test/java/com/noop/analytics/IllnessDistanceTest.kt
9c55e2371078ccc128ae6fc126cac5f98b68a061  android/app/src/test/java/com/noop/analytics/IllnessSignalEngineTest.kt
c44f15be4a67164e064b55957ecb224758c7fc9e  android/app/src/test/java/com/noop/analytics/ImportColumnCoverageTest.kt
a093e92b580184df14cd02c1e965cca2c90852ab  android/app/src/test/java/com/noop/analytics/ImportTraceTest.kt
a713497aa33f5421b837c4ccfb0611a20d25b65b  android/app/src/test/java/com/noop/analytics/ImuFeatureExtractorTest.kt
7a253c8f2e2c26c9e6adba7e9c7f12e4db8fbd6d  android/app/src/test/java/com/noop/analytics/IntelligenceDayOwnerLineTest.kt
abd429ece90b3eabcbcedcc60bf3506be1060413  android/app/src/test/java/com/noop/analytics/IntelligenceDaySourceTokenTest.kt
f8d5cc11a61eb49759ededb2e87988e2265a831a  android/app/src/test/java/com/noop/analytics/IntelligenceEngineJacocoBudgetTest.kt
fa7b2edffc7febae7db5b56a7412f734326d0ba3  android/app/src/test/java/com/noop/analytics/IntelligenceEngineWorkoutBackfillTest.kt
46d50cae5ad7f69f8f6332730f4e8975de565876  android/app/src/test/java/com/noop/analytics/IntelligenceHealDeviceScopeTest.kt
0e42998a735f0af69dc4c432d5ca58afcfe84924  android/app/src/test/java/com/noop/analytics/IntelligenceRhrFloorMeanTest.kt
82d979a2d6a1bdf2b93e0087e440a6d8c3d8a917  android/app/src/test/java/com/noop/analytics/IntelligenceSleepDetectNoNightTest.kt
c55e60472eef17b9defd247c5492a9fd7baa9f43  android/app/src/test/java/com/noop/analytics/IntelligenceSleepDivergenceTest.kt
6b1bf5a6a46a9c41f876a6a8b96f8240051e2b51  android/app/src/test/java/com/noop/analytics/IntelligenceWatchRecoveryTest.kt
dc5908e3d1386d4873805ee53e922a2e1eb7c5ef  android/app/src/test/java/com/noop/analytics/Issue259PreOnsetClampTest.kt
f62c9c9f4b095513ceed8e1d24f3216a86eb36ac  android/app/src/test/java/com/noop/analytics/Issue299EditDayScopeTest.kt
7955377ef6736d8eb83bd135c2647e4d3042cb16  android/app/src/test/java/com/noop/analytics/Issue547ImportInflationRepro.kt
81affee08bab92dbe906789b0ee61586bb0af7d3  android/app/src/test/java/com/noop/analytics/Issue547RepeatRepro.kt
d1d0d70196632879593cf84c355fef8280c65f54  android/app/src/test/java/com/noop/analytics/LabBookProjectionTest.kt
c08b7f9cedd42e8bbb48c80333b748696b1049d0  android/app/src/test/java/com/noop/analytics/LiftMetricsParityOracleTest.kt
b578d890fa8147938817b2c391b270536b81ceee  android/app/src/test/java/com/noop/analytics/LinkBankedSummaryTest.kt
a7fcf993ecc5bbfd305c7c54e1961e4e87028b22  android/app/src/test/java/com/noop/analytics/LiveSessionEngineTest.kt
6b4b27c51ef610d899211a08ffc8632b778fcc27  android/app/src/test/java/com/noop/analytics/LocalDayBucketingTest.kt
d826ae295935fc8a5812c718d39dad24a8f31b78  android/app/src/test/java/com/noop/analytics/LocalDayWindowsTest.kt
8e291a58a9ed92881336809bc798e96edf2ef4f2  android/app/src/test/java/com/noop/analytics/MainNightConsistencyTest.kt
671ba28f3f38bda1970b17624ea1434426ab7b7f  android/app/src/test/java/com/noop/analytics/ManualNapTest.kt
e72d311d28ac3d867a9bb546256f5f3db8cb0382  android/app/src/test/java/com/noop/analytics/ManualWorkoutRescoreRestingHrTest.kt
bef0838ad5b8458bc055a6a54e9754bd3addcf11  android/app/src/test/java/com/noop/analytics/ManualWorkoutRescoreTest.kt
d0240b07e96040637287ef9c40d288cc0d754500  android/app/src/test/java/com/noop/analytics/MotionCorroboratedWakeTest.kt
e9fdeed72ae49af5b772404086efb54d55059da5  android/app/src/test/java/com/noop/analytics/NapDetectorTest.kt
2b5b2d7ce3cafc5f95d1fa2b53c313117506d5d9  android/app/src/test/java/com/noop/analytics/NightlySpo2RawTest.kt
7ccf15e118ceb6fe4aad4db7b0f590794f7a0e13  android/app/src/test/java/com/noop/analytics/NightsSinceNewestValidNightTest.kt
8a98f7f258bc11d7acd567b34d7d05ef7c652b8d  android/app/src/test/java/com/noop/analytics/OuraRespScoringExclusionTest.kt
8670c2ad88f5d94d8b7c8dac7b408e3d6ebefcb3  android/app/src/test/java/com/noop/analytics/OwnerSourceSkinTempScaleTest.kt
23525c11c60d626fc5f451dec556c0227bd65520  android/app/src/test/java/com/noop/analytics/PhysiologicalStepsTest.kt
d4dfe86d329d10629e671f3fd037ad3467622fce  android/app/src/test/java/com/noop/analytics/PreSleepHeartRateFeedbackTest.kt
8b684874ad99474718f66fd726d370abee3a90f0  android/app/src/test/java/com/noop/analytics/PrimaryNightRestingHRDailyTest.kt
845fed30c206e07b7f3e966a2527a3f70c29a4e7  android/app/src/test/java/com/noop/analytics/PrimarySessionRestingHRTest.kt
cf9712dafab664db1ca439586e50853e93d96415  android/app/src/test/java/com/noop/analytics/ProfileWeightSyncTest.kt
c6d94f9f391583c3c61af61a8e9a0a75353bdcc7  android/app/src/test/java/com/noop/analytics/RD1LogDomainTest.kt
6bc9a3148d2d1681718b50493f035a21d2184581  android/app/src/test/java/com/noop/analytics/RD2SpineTest.kt
1c16b5e45f5a76f3d9ae0873b0485b323cb1a8db  android/app/src/test/java/com/noop/analytics/RDConfidenceTest.kt
0b0589ddac1d406b364eb71ac84a4d66e7bd7b16  android/app/src/test/java/com/noop/analytics/RangeReportDisplayUnitsTest.kt
a4b05bbdffed7488c47bd302b8e6811ef9ea01fe  android/app/src/test/java/com/noop/analytics/RangeReportTest.kt
8ec5241498b3ce30ea17d335564df52b1dc7bc8c  android/app/src/test/java/com/noop/analytics/ReScoreCensusTest.kt
eb2682cde761b6e2c7856bcb7b832f76335c8006  android/app/src/test/java/com/noop/analytics/ReadinessEngineTest.kt
302c55f8d696185cfbfac9d1ce3ebd2f9829ac1a  android/app/src/test/java/com/noop/analytics/ReadinessTrainingLoadTest.kt
015d7264f5840fa7726debfcfa78480bf618fd5b  android/app/src/test/java/com/noop/analytics/RecentHrvCoverageTest.kt
3bed7d8a758c34649359017263fc51f5d1236db2  android/app/src/test/java/com/noop/analytics/RecoveryDriversTest.kt
a447ab402d950630ccc705aacf313558f43b5caa  android/app/src/test/java/com/noop/analytics/RecoveryForecastTest.kt
a5907b038e6a128b7a3049eaf8b04526fcddd44b  android/app/src/test/java/com/noop/analytics/RecoveryIndexActivityBalanceTest.kt
e1458ed9cc3ece6b73e002ca44ad1d527d464859  android/app/src/test/java/com/noop/analytics/RecoveryOptionalBaselineUsableTest.kt
b71fa7775b5bd31181e3cc57c98e445d334867d8  android/app/src/test/java/com/noop/analytics/RecoveryRequiredHrvBaselineTest.kt
a63ad1b7b3debc966aae8f7cdf8aaf3ae2dab734  android/app/src/test/java/com/noop/analytics/RecoveryRhrBaselineUsableTest.kt
972afdee8346feee74e70ff37f2789bdf043d160  android/app/src/test/java/com/noop/analytics/RecoverySaturationGuardTest.kt
8e1e99499811e764aa0785b491edd2851c98bcb0  android/app/src/test/java/com/noop/analytics/RecoveryScorerTraceTest.kt
589ee267914c77eeed9ffabc967342dab5aa17ea  android/app/src/test/java/com/noop/analytics/RegistryDayOwnerSourceTest.kt
f42cf87956cd845a04bfb1b36a1b359cb754b3ff  android/app/src/test/java/com/noop/analytics/RescoreUnchangedInputsTest.kt
7a306cfedec733e55d5f7dbd084d14ad240cbf4e  android/app/src/test/java/com/noop/analytics/ResonanceEngineTest.kt
5147bb619318515f778ee8330bda001afcd3c217  android/app/src/test/java/com/noop/analytics/RespRateGapAwareTest.kt
d1cb8baa3663f8bb13f447678bb76d0437daa21c  android/app/src/test/java/com/noop/analytics/RespRateLogLineTest.kt
64053b0b786d5f31fac52e724c1b4384a6b9b5de  android/app/src/test/java/com/noop/analytics/RespRateRsaTest.kt
4fac8c5c861a778dd28be4183541a521bc916c94  android/app/src/test/java/com/noop/analytics/RestNeedTest.kt
95d0148793e407000dfc1294dd0093d84cedfcc6  android/app/src/test/java/com/noop/analytics/RestWiringImpactTest.kt
48850bd18c49510bd7b8aa0a0e3ed5e9c7c4bb47  android/app/src/test/java/com/noop/analytics/RhrBinGateDiagnosticTest.kt
f218722fe70750aac8a59a037464c7a548547a72  android/app/src/test/java/com/noop/analytics/RhythmExportTest.kt
1141f51798ec99f3aac952b5ec1230d86580f136  android/app/src/test/java/com/noop/analytics/RhythmScreenerTest.kt
7ed6911b234167a249953ed7acb65a3753864ed3  android/app/src/test/java/com/noop/analytics/RouteMathTest.kt
71792bd6c36f0e6a46169d2ae944d2bd5009cf83  android/app/src/test/java/com/noop/analytics/RrCoverageVerdictTest.kt
3a879363626b4184472ac0abbdad781b212b0974  android/app/src/test/java/com/noop/analytics/RrEmissionStatsTest.kt
2c30621dfd685613e64c81a2f42a8f6d0d679881  android/app/src/test/java/com/noop/analytics/ScoreConfidenceCacheSigTest.kt
b806299938a35a3c23ee24235aed15d2007ae24a  android/app/src/test/java/com/noop/analytics/SedentaryDetectorTest.kt
f9a9c9e1f4827455ec2d4115bfd9fd19f7d080b7  android/app/src/test/java/com/noop/analytics/SkinTempAnalyticsTest.kt
e70dde20340f1e030cf1ca4620742b26a49be868  android/app/src/test/java/com/noop/analytics/SkinTempDisplayTest.kt
1b0b923d336fd91e6816eeffdd0f3236e12f1850  android/app/src/test/java/com/noop/analytics/SkinTempLeadReadingTest.kt
7e8c708db847ce55120083117f950094531d226f  android/app/src/test/java/com/noop/analytics/SleepAwareStepCounterTest.kt
e14f1ff90ca31ae699756431dc1e3f574345e10e  android/app/src/test/java/com/noop/analytics/SleepDebtTest.kt
fbe857fee23e9b58455d54ec426f01911f0e4b26  android/app/src/test/java/com/noop/analytics/SleepDeleteTombstonePolicyTest.kt
f293685d684a44d0332a28148b547cf9101b8935  android/app/src/test/java/com/noop/analytics/SleepEditDurabilityTest.kt
f7cb841923060357ebf7dfe72b131c0096ef2be0  android/app/src/test/java/com/noop/analytics/SleepEditGuardTest.kt
ce252b76286ce28b1c8e1f642a9a5102bd36d0c5  android/app/src/test/java/com/noop/analytics/SleepFragmentedNightTest.kt
30692c8bfe0206dc116401ae66f6cf2d4a4d6590  android/app/src/test/java/com/noop/analytics/SleepGroupEditTest.kt
f94e805c1e1246e4200731fac0918762ff087d18  android/app/src/test/java/com/noop/analytics/SleepHeartRateContrastTest.kt
7bb27eddc96fa52d05cd74ca8c3e0261582436fe  android/app/src/test/java/com/noop/analytics/SleepMarkTest.kt
311b83657beaa9fddb08b0380305af62e0b70c1d  android/app/src/test/java/com/noop/analytics/SleepMotionLineTest.kt
747231f118b3fac580e0d5bf33c26123e34f809c  android/app/src/test/java/com/noop/analytics/SleepReadWindowTest.kt
7e7b2ced9f758618541462c42d138a106ad68879  android/app/src/test/java/com/noop/analytics/SleepReadoutTest.kt
dd330247ab191b008b236f0aff73dc307a9578e8  android/app/src/test/java/com/noop/analytics/SleepSessionDedupTest.kt
16b90e99b6ceca046f31d7994367852dc878b474  android/app/src/test/java/com/noop/analytics/SleepSkipSummaryTest.kt
57b04f748618bf1b8eb3c63aecd3eb4c0f172ab6  android/app/src/test/java/com/noop/analytics/SleepStageHealTest.kt
10a9b055908cc854fc196c3913c23e9f70662f94  android/app/src/test/java/com/noop/analytics/SleepStageVocabularyTest.kt
ce54d487714903c93336b7fe8fbda1cf596a5e90  android/app/src/test/java/com/noop/analytics/SleepStagerActiveBridgeTest.kt
c033a1b5a36a243101f2b658f416ab1e3bd0296a  android/app/src/test/java/com/noop/analytics/SleepStagerBandVetoTest.kt
5e28b439fd02e8a10b1b51322d016abee031b621  android/app/src/test/java/com/noop/analytics/SleepStagerCacheFingerprintTest.kt
25cb0fda8e7fc718238748f6f00d82665cec9846  android/app/src/test/java/com/noop/analytics/SleepStagerDaytimeGuardTest.kt
cfc84ef6af82d9bd6ba106ff97ddf545de51f4bb  android/app/src/test/java/com/noop/analytics/SleepStagerDetectMemoTest.kt
94ba0e05d48c607bf9cd44630f074fd582d307a7  android/app/src/test/java/com/noop/analytics/SleepStagerFragmentMergeTest.kt
b85842ca8e0a139abc4a49b0cb35ac5a4ec13460  android/app/src/test/java/com/noop/analytics/SleepStagerHrConfirmTest.kt
a6667c74b766d140b686eaffbe1fcfcd40955d59  android/app/src/test/java/com/noop/analytics/SleepStagerHrOnlyAnchorTest.kt
081a33f8d8d83f15c0414c3152e6fb7a83f4d1f0  android/app/src/test/java/com/noop/analytics/SleepStagerHrOnlySessionsTest.kt
6c759806ecdbf1565f580cfd9a75c026256bcdd1  android/app/src/test/java/com/noop/analytics/SleepStagerHrOnlySpineTest.kt
815cab6cdf870117f32a49b516de074c7cb50d4f  android/app/src/test/java/com/noop/analytics/SleepStagerHrOnlyTraceTest.kt
e99eddd1dadd0f24f717cf782f8dff63b1b391bd  android/app/src/test/java/com/noop/analytics/SleepStagerNightContinuationTest.kt
1ad7c2d74bcd1b4bb64ba62e55bed3fd8694d77d  android/app/src/test/java/com/noop/analytics/SleepStagerOffWristTest.kt
03a6d3a4ddc17d9fe41375ef269db5f093620b48  android/app/src/test/java/com/noop/analytics/SleepStagerPhase2Test.kt
6d9ba75be628e435f337d930aaa1609acf13c186  android/app/src/test/java/com/noop/analytics/SleepStagerRemFunnelTest.kt
8e2b88fc4ad049ce5c2ae48deab2006966f34c55  android/app/src/test/java/com/noop/analytics/SleepStagerRespDftTableTest.kt
ec67d99f9aaa8d2414ba834753de548791bc8d8d  android/app/src/test/java/com/noop/analytics/SleepStagerRespEvidenceTest.kt
663dd39f24491a2a017f25216c8dd5f37418c595  android/app/src/test/java/com/noop/analytics/SleepStagerSparseGravityTest.kt
13ee10c346e41548966f2288ccbd68ffac59e9fb  android/app/src/test/java/com/noop/analytics/SleepStagerTraceTest.kt
20a193550841c0531713b8247d0e50d2f586d738  android/app/src/test/java/com/noop/analytics/SleepStagerV2Test.kt
ff110f362ddbb15038600df8337213115e8780d8  android/app/src/test/java/com/noop/analytics/SleepStagerWindowEndpointTest.kt
8f29dad7268e20247def871379839f215131366d  android/app/src/test/java/com/noop/analytics/SleepWearHistoryWindowTest.kt
fff57d40cb9abb491b4ee65f7b6dca087ce2e76b  android/app/src/test/java/com/noop/analytics/SleepWindowReclipTest.kt
b57c0b278aaf14c3daa8f509d02945143b9e1330  android/app/src/test/java/com/noop/analytics/SlidingStreamWindowTest.kt
cec6566afa756bf69d392df185521b2c7e3051fd  android/app/src/test/java/com/noop/analytics/Spo2CandidateNightlyTest.kt
ada0f060e378016e74a0dd4edbabbdcfab330fc7  android/app/src/test/java/com/noop/analytics/Spo2CeilingNightlyTest.kt
0d897e12efc55a9ca344c93db0f8f6f70a01d183  android/app/src/test/java/com/noop/analytics/Spo2ReTraceTest.kt
db80494dceeaa2e34013827b7d752d621323b800  android/app/src/test/java/com/noop/analytics/SpotHrvReadingTest.kt
f58713058d03505164b8a68f567d044bf1deeb00  android/app/src/test/java/com/noop/analytics/SseDeltasTest.kt
8e6c76d354569072e683a24c7fa67cfbbc046862  android/app/src/test/java/com/noop/analytics/StagePercentagesTest.kt
e5f70b138bcee1185c0b56b655e2540dfedae20f  android/app/src/test/java/com/noop/analytics/StepCycleIntegrationPolicyTest.kt
4a0d86438774cf4346a66cb394d933eb55cedfe9  android/app/src/test/java/com/noop/analytics/StepsAnalyticsTest.kt
a671c82dca8c89b132ccb72317ea183f1b5e1f46  android/app/src/test/java/com/noop/analytics/StepsCounterTest.kt
493b64d3967630fb607ff15b200e55a3dbeffb1e  android/app/src/test/java/com/noop/analytics/StepsDetailDensityTest.kt
555f639b470eabd1e1eea093e46c1b833f505a69  android/app/src/test/java/com/noop/analytics/StepsEstimateEngineTest.kt
cb51e68ac378012d387b507cd845eb260b053bc1  android/app/src/test/java/com/noop/analytics/StepsEstimateEngineTraceTest.kt
b5404896f22f580c1cf9703d3aa1d1543952b249  android/app/src/test/java/com/noop/analytics/StepsMotionCacheTest.kt
47da81c14fd1708c5384c3569d0b3f49aa36f873  android/app/src/test/java/com/noop/analytics/StoreProbeTallyTest.kt
1ea6709d5f326aed5188cb7ebd793c267ec58ae0  android/app/src/test/java/com/noop/analytics/StrainBanisterDenominatorTest.kt
68575c88c81661c93f7b7840005dc46458893f6e  android/app/src/test/java/com/noop/analytics/StrainRestingHrTest.kt
1e2aab67a030c18a8ddc5b6e3755e491e7b602b5  android/app/src/test/java/com/noop/analytics/StrainSampleDurationTest.kt
de6d98a24c43f44970ae7c62f9ecc06601878a3f  android/app/src/test/java/com/noop/analytics/StrainScorerDenominatorDomainTest.kt
78b52f938573c700e476766edba3bf0cfe47ed12  android/app/src/test/java/com/noop/analytics/StrapComparisonTest.kt
19c5194f284474d184db641df4eae89c04ed7fa4  android/app/src/test/java/com/noop/analytics/StreakCalculatorTest.kt
9acbb635a38ef4a1916db6ec00e94f4e6c4f030e  android/app/src/test/java/com/noop/analytics/StreamReadCapTest.kt
e9128124226503e8c2932be995b3a6865293c4f1  android/app/src/test/java/com/noop/analytics/StressIndexTest.kt
648f1f458cf9ad0675be2248e69cce192e8b2ef6  android/app/src/test/java/com/noop/analytics/StressOnsetDetectorTest.kt
754108c7b2be3247a15edee696f6da8500b3aa09  android/app/src/test/java/com/noop/analytics/TestReadoutTest.kt
6caae29921dd206bab3b8c6c99c916a5da19828a  android/app/src/test/java/com/noop/analytics/TrainingLoadEngineTest.kt
de5dca9966eba1ac2ebd02308970039c1ec6fa02  android/app/src/test/java/com/noop/analytics/V5HealthSignalsTest.kt
ec62b447b9c24e5081aef3d53a080bf1188ed47c  android/app/src/test/java/com/noop/analytics/VendorRespRateTest.kt
2220e86cf10e7d2439a2caaff35e276f5cfb7e1d  android/app/src/test/java/com/noop/analytics/VitalBandsTest.kt
4774c2488149d31ed681b855626979758628f3de  android/app/src/test/java/com/noop/analytics/VitalCarryStalenessTest.kt
7b42ec2d32e608d772683212d75ea75dcaaeb7a1  android/app/src/test/java/com/noop/analytics/VitalityEngineTest.kt
1a92e86461643d21ad3b78d7ce94e3b1ea3eea3b  android/app/src/test/java/com/noop/analytics/Vo2MaxWaistProfileTest.kt
12f34ae1ba2da7f07ce339eb69b53f5a17a3c2e0  android/app/src/test/java/com/noop/analytics/Vo2maxCaloriesTest.kt
6b154047373f12949a0814d96550a35f7256e508  android/app/src/test/java/com/noop/analytics/Vo2maxFallbackTest.kt
77ef88c8093ee6427b2a31b292895e690238c8e3  android/app/src/test/java/com/noop/analytics/WakeMotionRefinementTest.kt
9d24df349149317a4988570585d16deed8597cda  android/app/src/test/java/com/noop/analytics/WatchRecoveryTest.kt
a76ccf86b90ee2d0669bf564212e5b6a6abb7c94  android/app/src/test/java/com/noop/analytics/WeeklyDigestTest.kt
ffe062f60c0f42e592d38293256ed5713e54a683  android/app/src/test/java/com/noop/analytics/WindowedStreamPlanTest.kt
7cb855d966e529e467c0147b7b4279145cd257dd  android/app/src/test/java/com/noop/analytics/WorkoutDetectorTest.kt
1e13254cb837552eac3f7bea9da7fda9b7289b27  android/app/src/test/java/com/noop/analytics/WorkoutSportTest.kt
73a60cd2127b0473b4af72005d931b362d37745f  android/app/src/test/java/com/noop/analytics/WorkoutTypeClassifierTest.kt
0955ead495984892c8de22bba60358d334d21a3b  android/app/src/test/java/com/noop/analytics/WorkoutsTraceTest.kt
6938cf18956b2ec758a72e11da093540fe1083f1  android/app/src/test/java/com/noop/analytics/WristWearRecoveryTest.kt
9987bf04b13b36d2046b6fbc829decd806790633  android/app/src/test/java/com/noop/analytics/agreement/HrvFreqAgreementTest.kt
f3d37ba6e5e6393c77b8a13157798d8eb3922fd8  android/app/src/test/java/com/noop/analytics/agreement/HrvGoldAgreementTest.kt
16a374bbfbf39c3de33e48ac1450d83a9a5ad78d  android/app/src/test/java/com/noop/analytics/agreement/HrvOpticalRobustnessTest.kt
4aee590171fbb9844c7f17ac46f548ca293d4876  android/app/src/test/java/com/noop/analytics/agreement/RealDataRundownTest.kt
bbc02fa1da97eb97edc6697b27b48f2c7240a486  android/app/src/test/java/com/noop/analytics/agreement/RecoveryAgreementTest.kt
a8cee0b4a67997adbbdaa6dd6959d507365afcd9  android/app/src/test/java/com/noop/analytics/agreement/RrVersionRundownTest.kt
93c74a7d45456069f9b3270609a3167cc6e590ba  android/app/src/test/java/com/noop/ble/AdvertisingNameProbeTest.kt
198b0500b8558549b5e3b66eafe927f0a98463a2  android/app/src/test/java/com/noop/ble/AlarmReadbackDecodeTest.kt
0a7a42b8442ee2bc4db30e2c143e2e41bd21a26d  android/app/src/test/java/com/noop/ble/BackfillContinuationTest.kt
6eed1fdb95d1040f6c6f61d5dc39d24d9a5bd27a  android/app/src/test/java/com/noop/ble/BackfillDrainGateTest.kt
ee870e5251018aaae01346ac23d4ef5ba7d05344  android/app/src/test/java/com/noop/ble/BackfillerSessionTallyTest.kt
b2160f692490531f8a2a1cef996cb52a8913d897  android/app/src/test/java/com/noop/ble/BackgroundHealthTest.kt
26770c5c3c592b7c2940d38e251bfa7bc9d4f3e2  android/app/src/test/java/com/noop/ble/BatteryPackProbeRedactionTest.kt
3634c27e40772b10cda8172b46c262abe4b7a439  android/app/src/test/java/com/noop/ble/BatterySourceTest.kt
6a777e3fccf3d5d548c4d08e8381fa4958a265b3  android/app/src/test/java/com/noop/ble/BleStatusLabelsTest.kt
1a4b565244f43b98307e8e038e759bdeb44d435a  android/app/src/test/java/com/noop/ble/BodyLocationProbeFormatTest.kt
eace0b9c0a49877585a9fd14b240769077a55030  android/app/src/test/java/com/noop/ble/BondLoopSalvageProbeTest.kt
c8c64aea2d8a543002d7c17591b760f1cd8f9585  android/app/src/test/java/com/noop/ble/BondRefusalCoverageTest.kt
b5fe5f8680a6d4bad49947d73d0e2d1e4ed95a0f  android/app/src/test/java/com/noop/ble/BondRefusalGiveUpTest.kt
a72dd2e5d8efef776a3571e73286b1f7e528ef83  android/app/src/test/java/com/noop/ble/BondStateTraceTest.kt
63f1ddbb3664f27a9eac2a1a40b99a819f856d6d  android/app/src/test/java/com/noop/ble/BusyRetryDuplicateWriteTest.kt
693c3178890183ff548a4a5d64aaecbfdcd9bb12  android/app/src/test/java/com/noop/ble/ChargingAndReleaseTest.kt
e25eb2881219e80696fe1d4422592db292b26e9a  android/app/src/test/java/com/noop/ble/ClientHelloAckParityTest.kt
9922cd6f853ed8c10db096d04a1207268a55a140  android/app/src/test/java/com/noop/ble/ClientHelloAckTest.kt
1649e199cb38127cba0a9ca81dc176e559dca1bf  android/app/src/test/java/com/noop/ble/ClientHelloDeclinedLineTest.kt
b98a415bd0f0d99b7ddc0fb3f3eb7c415b660fdc  android/app/src/test/java/com/noop/ble/ClientHelloEncryptionSplitTest.kt
01f68acc481003f652d8aad9f095625243e3adc0  android/app/src/test/java/com/noop/ble/ClientHelloOutcomeTest.kt
d7a8d87eca6cef24dda5031cc4836ac8d1ec0858  android/app/src/test/java/com/noop/ble/ConnectionDownReasonTest.kt
3760ad0ddb2389f50d7c8131eeec77c525c0a597  android/app/src/test/java/com/noop/ble/ConnectionPriorityTest.kt
befb30b8012a3f393fe90c0886e4686246b9cee0  android/app/src/test/java/com/noop/ble/ContinuousHrvWindowTest.kt
3f26a4224eb55cf4e83f558f108cc799ba26ad96  android/app/src/test/java/com/noop/ble/DataRangeScanTest.kt
de95d69ebb8bfd9faaacf60f768a8a5523fe4981  android/app/src/test/java/com/noop/ble/DisUnbondedReadTest.kt
a77bfecb9da1b3701ca8710d39d240c1704eb5b1  android/app/src/test/java/com/noop/ble/EmptyBankingClassifierTest.kt
e70d2dcda33b1fcfe2c4f96b1280ee499c4d2cf4  android/app/src/test/java/com/noop/ble/EstablishTimeoutTrackerTest.kt
dfb2d57045980f83681646590d5e7070522e50aa  android/app/src/test/java/com/noop/ble/EstablishedWhoopModelTest.kt
241ace07f97a05aa51854a15a8d72d6f77b92b2d  android/app/src/test/java/com/noop/ble/EventCensusPackAddressRedactionTest.kt
33210c7994008f0cda416fa82e0aaf4344d71c78  android/app/src/test/java/com/noop/ble/ExperimentalDriversTest.kt
6cf99654226fd6668c3dde077ad7ebb162b632f3  android/app/src/test/java/com/noop/ble/ExplicitBondTest.kt
0c9ad7270a6db213fa3fad61f194d4b0ea582c59  android/app/src/test/java/com/noop/ble/ExtendedBatteryProbeFormatTest.kt
9b1f824197e9dc69a40be8ae422d6eca354538e6  android/app/src/test/java/com/noop/ble/FirmwareAttributionTest.kt
1253dbd88510d7e46096f6debcd35d2f128334c9  android/app/src/test/java/com/noop/ble/FitnessMachineTest.kt
b58c5cb508b072906d92d5ca02f3d7dcf4c4219f  android/app/src/test/java/com/noop/ble/FitnessSensorTest.kt
3d68fdb948279a3339d04e973cf9b45533beb162  android/app/src/test/java/com/noop/ble/FrameGateTest.kt
74614c9dd874bf330c7a2eef89867fc6d5bcd373  android/app/src/test/java/com/noop/ble/FrameRejectDiagnosticsTest.kt
be003d691a715e3be5543a644f0ee4972be93f4d  android/app/src/test/java/com/noop/ble/FrameTimingSummaryTest.kt
1371b5d6dac5943962c621ed2165ab658191d9e9  android/app/src/test/java/com/noop/ble/GattCapabilityTest.kt
b2a4044aee14b76485ac1ffb19409590c03d40cd  android/app/src/test/java/com/noop/ble/GattCrashSafetyTest.kt
963b3db64818c276e5f6774a448b656499d18eff  android/app/src/test/java/com/noop/ble/GattTreeParityTest.kt
9ef7e238ec9877f1182ad4ec751e6f879a3f83a5  android/app/src/test/java/com/noop/ble/GattTreeTest.kt
bd8139133415603aff140d62ce891179a621a145  android/app/src/test/java/com/noop/ble/HelloSuppressionTest.kt
30af9621c8b247ea96cf78bc3b80b8c4e79e8929  android/app/src/test/java/com/noop/ble/HrBroadcasterEncodeTest.kt
8b8bd93a31905b8122fa820eb40d64785c190b79  android/app/src/test/java/com/noop/ble/LapsedRealtimeReArmTest.kt
84faf29dd48361001282632205c16a68c1bf84ae  android/app/src/test/java/com/noop/ble/LastSyncAttributionTest.kt
d14cfc5d2fd77615a69e5d6acedb2aca6355424a  android/app/src/test/java/com/noop/ble/LowRefreshCadenceTest.kt
bae8e1d4d7924745f0762256555b51e83190fe77  android/app/src/test/java/com/noop/ble/MtuServiceDiscoverySequencingTest.kt
865d5bb66afb469e9151520c536740afd27f09c1  android/app/src/test/java/com/noop/ble/NeverBondedSelfDropGiveUpTest.kt
94ca9b7e0e3da166589955fb7e9456e0254b9016  android/app/src/test/java/com/noop/ble/NotifyDayStateCacheTest.kt
c7c83120679e66983dcbfd0deb79f1cd619df6b2  android/app/src/test/java/com/noop/ble/OffloadThroughputTest.kt
bb06c81962a7d6559f6c6a17838e4f76e05fa8cc  android/app/src/test/java/com/noop/ble/OuraInterruptedDrainCursorTest.kt
aeb6def0362d3d9979518ae7b62b4600d5c6aa2f  android/app/src/test/java/com/noop/ble/OuraLiveSourceProductInfoLogRedactionTest.kt
8ee4561b64a679505acb0fddc787e2a94dc348e8  android/app/src/test/java/com/noop/ble/OuraNamelessRingDiscoveryTest.kt
2dab5a90986dcaa065af5991de167cbb5c9c1a89  android/app/src/test/java/com/noop/ble/OuraSleepWindowPairingTest.kt
430edd7208b6363f0c06a0c5a13c28e212151fae  android/app/src/test/java/com/noop/ble/PassiveReconnectDecisionTest.kt
7b4c40e8af3271449687acf2ebf702bfa176e3bc  android/app/src/test/java/com/noop/ble/PassiveReconnectWaitTest.kt
a8f12b2e0f0dc28ccf3c219c8b2982fe6e967195  android/app/src/test/java/com/noop/ble/PendingSyncDiagnosticTest.kt
8d2ce7f08890cbfc61c205cd9d22574dd690d150  android/app/src/test/java/com/noop/ble/PiiRedactionTest.kt
6f8e4ec483fe78a7c379978d9683ede9978b908a  android/app/src/test/java/com/noop/ble/PostBackfillPacingTest.kt
1b9a279048dec9530b94893e89cb53c586f41d47  android/app/src/test/java/com/noop/ble/PostBondTimeoutLoopDetectorTest.kt
08fc93f8544ad027d9e3d098fc6b81fd4d625691  android/app/src/test/java/com/noop/ble/PreferredPhyTest.kt
be95dfb1e4eb8604887c52d541c5ede800996a6a  android/app/src/test/java/com/noop/ble/PresentScanKeepsConnectionTest.kt
dc086bf044941fd4f513a4103379f9ebe8dfe8cd  android/app/src/test/java/com/noop/ble/PuffinDeepBufferLogTest.kt
aa1938b9878021016320f2af843dbfd18ff8cc0f  android/app/src/test/java/com/noop/ble/RawHistoryArchiveEvictionTest.kt
e6e3acd30808fc81eed5eb878f7a26366670573c  android/app/src/test/java/com/noop/ble/RawHistoryArchiveTest.kt
df5510664d8235aa513bc4dcf3ad5fa23e06b141  android/app/src/test/java/com/noop/ble/RealtimeReArmOnDropTest.kt
afd09c7a3abd5d4350beeabfffafccb9cf8e6dc7  android/app/src/test/java/com/noop/ble/RejectHexDumpBudgetTest.kt
55306e34de5e61f16c39b0a2d8353731c881cd0b  android/app/src/test/java/com/noop/ble/RssiReadingBandTest.kt
2fd0c5bc787cb1361e5207f84c99cb02030ae085  android/app/src/test/java/com/noop/ble/ScanAdvertisementSummaryTest.kt
88c024195be5dc7906bb30ea434962a3822a7f66  android/app/src/test/java/com/noop/ble/ScanFailureRecoveryTest.kt
7bf65d09005b85977adde2e9086880f35a20b1d8  android/app/src/test/java/com/noop/ble/ScanPowerBackoffTest.kt
a7ef31a0fd18705285b244d1c523f8824954bdec  android/app/src/test/java/com/noop/ble/SourceCoordinatorAdoptionTest.kt
785b3d3400c88d74efc82edc8dad58912c357b7c  android/app/src/test/java/com/noop/ble/SourceIdentityTest.kt
ccaacdd4381dc0a07d8363238bef31e3303e7c15  android/app/src/test/java/com/noop/ble/StaleBondRemovalTest.kt
b285fee2a591576d1090e383f12f4de80841244e  android/app/src/test/java/com/noop/ble/StalledLinkDiagnosticsTest.kt
e57c56bc412217e1820cc868f21a018bf5ca5a46  android/app/src/test/java/com/noop/ble/StandardHeartRateTest.kt
6ad1ce5e1008a5bea837efea784bafc45bafee53  android/app/src/test/java/com/noop/ble/StandardHrHostReceivedTraceTest.kt
9b1dbc19fdc17e0c8ec7581e09d7e248fba69642  android/app/src/test/java/com/noop/ble/StandardHrNotifyLineTest.kt
39b181426d5b52d048b9d26bd00a384117e999ca  android/app/src/test/java/com/noop/ble/StandardHrProximityTest.kt
0e0557cd9f6fefd3f369959ab5c4011727fa1e30  android/app/src/test/java/com/noop/ble/StandardHrSensorFormatTest.kt
34c7484e5b30a5fe12445f091fdf18c51666a2f4  android/app/src/test/java/com/noop/ble/StrapClockAttributionTest.kt
8c076316f8d5dccc202c304b84f2641b7f8c131e  android/app/src/test/java/com/noop/ble/StrapEventRoutingTest.kt
09c6b50ea159ba49d803bf35916174eae01bf14d  android/app/src/test/java/com/noop/ble/StrapLogDomainTagTest.kt
cf7434162520141b3eef55d9f1dc09b670c2f9b1  android/app/src/test/java/com/noop/ble/SuccessfulOffloadHookTest.kt
b284c09b9300e2f6d446df6ce5672a2f989de822  android/app/src/test/java/com/noop/ble/SyncNowGateTest.kt
b34ff85894deaa2fdb687517b8b209ed407ddd85  android/app/src/test/java/com/noop/ble/SystemInitiatedConnectTest.kt
36b49cbd0cbfec686c528bda6ff85216bc85d104  android/app/src/test/java/com/noop/ble/TimeoutSyncErrorTest.kt
ec69458f4bdb2d13ad8c48a0c10d5751510f945f  android/app/src/test/java/com/noop/ble/TrimCursorCommitDurabilityTest.kt
7d1d6fc78f78c0137395a1ed7d8ea7c3c6abeaaa  android/app/src/test/java/com/noop/ble/UnbondedOffloadProbeTest.kt
e83b8c2a85cbb34d1b68cb434dbe23419d8886c1  android/app/src/test/java/com/noop/ble/Whoop4AlarmPayloadTest.kt
c0f371bbbc038d62fcf330612527acb78634da31  android/app/src/test/java/com/noop/ble/Whoop5EventFramePredicateTest.kt
e078932b81ff456b60488a5259c29d320379668e  android/app/src/test/java/com/noop/ble/Whoop5OffloadTest.kt
7db3be4cc9658536a3ad7de93bf4b22c611c8a67  android/app/src/test/java/com/noop/ble/WhoopModelFallbackTest.kt
9b60ebae8bb9ce67cca8f34e90a00a1917b731da  android/app/src/test/java/com/noop/core/CoreBackupTest.kt
1314fd77def072103067c6cd788627f9ffa12913  android/app/src/test/java/com/noop/core/CoreCoachPlanTest.kt
182bc7acfebf2f2379c1107558aa55529808f9ec  android/app/src/test/java/com/noop/core/CoreDailyRowsTest.kt
19f9c7b6cbb7ca0df89519eeb4db015aa9b09eb7  android/app/src/test/java/com/noop/core/CoreDietPlanTest.kt
1931b161063259ebf465d0921ddaeeb2117891ef  android/app/src/test/java/com/noop/core/CoreExerciseProviderTest.kt
ca882771ccb20d65985f0127e435ae18380a5fcd  android/app/src/test/java/com/noop/core/CoreGoalEditorTest.kt
c003cb357da53db729f7d0de1a8460edded1700b  android/app/src/test/java/com/noop/core/CoreGoalHostSettingsTest.kt
d21a1eb0c4931b86b999c3460f96a0747d1de9d0  android/app/src/test/java/com/noop/core/CoreGoalsTest.kt
83894d9aacaa6f0893577684825a821a26e037a9  android/app/src/test/java/com/noop/core/CoreHevyImportTest.kt
7902bb50cfd7624af07e66856d7528830e051815  android/app/src/test/java/com/noop/core/CoreLiftingImportTest.kt
e2974c5de38c3f72c41bf05366e9c603e1d79e48  android/app/src/test/java/com/noop/core/CoreLongTermGoalsTest.kt
648e439aae52f9d9758058d582b776bd2e42b975  android/app/src/test/java/com/noop/core/CoreMomentumTest.kt
e2251745a9cbee62a6091808526f0622e38a72ca  android/app/src/test/java/com/noop/core/CoreReadTest.kt
2cd2b5c1ab322ac10b68007953cac6aea743adea  android/app/src/test/java/com/noop/core/CoreRoomAdoptionTest.kt
19d2bc10b5e1522d9ab2b1635d4b409ffc361d28  android/app/src/test/java/com/noop/core/CoreShadowDevicesTest.kt
f727be57fa843855889af1807a33f3328dde7af9  android/app/src/test/java/com/noop/core/CoreSleepSessionsTest.kt
88a13a4a32e154996eb66e2b92f0589d21d98fab  android/app/src/test/java/com/noop/core/CoreStoredReadsTest.kt
255a41d1be4b05a32699701ff3544882c180e6e8  android/app/src/test/java/com/noop/core/CoreStressTest.kt
35d963af25e815548df69db57a296582c7703951  android/app/src/test/java/com/noop/core/CoreTrainingHistoryTest.kt
6f4cff532bde573f30456e62641d28d522836db7  android/app/src/test/java/com/noop/core/CoreTrainingLibraryTest.kt
3057b3b89809bb4d318fd03942cb0fce28b4438e  android/app/src/test/java/com/noop/core/CoreTrainingRemindersTest.kt
b14e4f269da5d156c748228c281f5fbeaa074c86  android/app/src/test/java/com/noop/core/CoreTrainingReportsTest.kt
c29e1ba250ac8566708838f64af07066127be18e  android/app/src/test/java/com/noop/core/CoreTrainingSessionTest.kt
04b2eef23c4f820894609d91131f0cf6033697ad  android/app/src/test/java/com/noop/core/CoreWorkoutRowsTest.kt
5e36190f30dc2fb3e9c9bf4597ce0d2da16c391e  android/app/src/test/java/com/noop/data/AllSleepSessionsUnionTest.kt
db5e2d9a3b5e4d159e0d00fc559c539988efbc96  android/app/src/test/java/com/noop/data/AutoWorkoutDismissedUnionTest.kt
4ac65d946016b0f12a04cd08b426e46448259fea  android/app/src/test/java/com/noop/data/BackupProvenanceTest.kt
896b8f4487f781e824bfeda408030858845e7a33  android/app/src/test/java/com/noop/data/BackupSettingsCodecTest.kt
bdca4e7a5d2ec7850e55877185928cfe6774c1bf  android/app/src/test/java/com/noop/data/CycleTrackingStoreTest.kt
c27031f0402016a1a5698c360be7b6a63f0fc6bf  android/app/src/test/java/com/noop/data/DailySkinTempAbsoluteCarryTest.kt
4bc4ec230dd006e0596c3dc755c5583e76544de4  android/app/src/test/java/com/noop/data/DataBackupFacadeTest.kt
cbe9ed05ce35f85dc86dd10ac6f60fc7d0384932  android/app/src/test/java/com/noop/data/DeviceBrandCatalogTest.kt
547eb125a405ed91080c639e6ec61256f67294f2  android/app/src/test/java/com/noop/data/DeviceRawSourceParityTest.kt
3731b71e06baf98f9ff1a1bbedb992d7997aa27a  android/app/src/test/java/com/noop/data/DeviceRegistryTest.kt
c70fd59c10d1073c205c8951e8964fc67aecb0ee  android/app/src/test/java/com/noop/data/DynAccelDiagTest.kt
f6b5004a2f9f33f91477dcb6bac328deffb7fb46  android/app/src/test/java/com/noop/data/EditMergePrecedenceTest.kt
835a9c64f1f2f0fa46ef4f6b8fa496c8025427ab  android/app/src/test/java/com/noop/data/GravityReadUnionTest.kt
33de35c8151234674a32fab1a1b6649ba5c929bc  android/app/src/test/java/com/noop/data/HistoryHealPredicateTest.kt
4579083b196034210be44e6987724411ff609c7f  android/app/src/test/java/com/noop/data/HrFingerprintTest.kt
228d431abf4b3ff47d8954826246a244e11b8636  android/app/src/test/java/com/noop/data/HrFrontierQueryShapeTest.kt
a2b875e834739b1b0e45cb86dcc67c5ebe2fdeaa  android/app/src/test/java/com/noop/data/HrReadUnionTest.kt
6255b8f1d87f8bf8e12f475689411012c1bcffaf  android/app/src/test/java/com/noop/data/HrUnionFingerprintTest.kt
31361e6a09f4e8bd8ac28277dfe24478eb1094ff  android/app/src/test/java/com/noop/data/Issue993BareSleepTotalMergeTest.kt
3c4f70f7ecee5e9ef76929ea62aa52f49f96ba85  android/app/src/test/java/com/noop/data/LiftMuscleParityOracleTest.kt
2c69524103e96812da75c81ad90537be0d9c3afc  android/app/src/test/java/com/noop/data/MergeSleepLocalDayTest.kt
f4c29faef643ec39e92ff1965c3efb970e31ebd4  android/app/src/test/java/com/noop/data/MoodStoreTest.kt
6bab6646cec813f260436e6b11edbead9ae74f1d  android/app/src/test/java/com/noop/data/MultiWhoopSourceUnionTest.kt
6cb6f71f418639a5dc3b0c2da25c1f03442618cf  android/app/src/test/java/com/noop/data/NapStoreTest.kt
7a2a709b81878120b9bbc20eadba4062e5c017f9  android/app/src/test/java/com/noop/data/OuraOneChannelReadSqliteTest.kt
aaf54b4c9eeefc9e7cb99003566ca32a0ee24e38  android/app/src/test/java/com/noop/data/OuraRedrainCollapseTest.kt
11fb192f94a170a454ea925425ca46dc49561aef  android/app/src/test/java/com/noop/data/OuraRespScaleTest.kt
75f291aea1021d34d17f1164ba99aab2d0fa8ef0  android/app/src/test/java/com/noop/data/OuraSerialIdentityTest.kt
8f51400ed8b2226f7c312f97734306423620bc4c  android/app/src/test/java/com/noop/data/OuraStreamMappingTest.kt
c6983d24a6841634bc9f40ab93c47c8388316bbe  android/app/src/test/java/com/noop/data/RawTimelineRepositoryDaoTest.kt
a5332a9a160f199f8c63b76b6e996fad77ef4cda  android/app/src/test/java/com/noop/data/RawTimelineUnionTest.kt
e3f9a13145f5bca23fd545660047f75b042a0ac3  android/app/src/test/java/com/noop/data/ReadSpineUnionTest.kt
55b893b009dbfa2761d6e059851a34fc854ce573  android/app/src/test/java/com/noop/data/ReadoutDataRevisionTest.kt
dae3249bbec1e2ba4ee04fbf5d528c961d282267  android/app/src/test/java/com/noop/data/RecentDaysMergeOrderTest.kt
f94cc0058f055777ee18948301df6897bb709d33  android/app/src/test/java/com/noop/data/ResolvedSeriesActiveStrapTest.kt
3fb7e344b58b962a7fcd07807eabf532d8dea152  android/app/src/test/java/com/noop/data/ResolverUnionTest.kt
d9e3e668df225ed7778fc3916564f948f926878f  android/app/src/test/java/com/noop/data/RrSourceChannelTest.kt
6a30278ecf6dacf123b9a2e12fbec36af3af36b4  android/app/src/test/java/com/noop/data/SleepSessionUpsertPolicyTest.kt
bb1e9a147e5bb962fe7033257fc0b86f615a87b0  android/app/src/test/java/com/noop/data/StandardHrMappingTest.kt
f5940bf1bac6d4d715249ff2939777cb3794a042  android/app/src/test/java/com/noop/data/StepDataRevisionIndexTest.kt
3286698df79b84c18b6b0ced8151850dd127ad28  android/app/src/test/java/com/noop/data/StorageFootprintTermTest.kt
023d8d491e84270d8a8231870c191fbc24720cfc  android/app/src/test/java/com/noop/data/StreamPersistenceSpo2SkinTempTest.kt
48eb799163a7b7f3defc6212adb73e3050381f21  android/app/src/test/java/com/noop/data/Whoop5RRSqliteTest.kt
d81d270b9836ddc08a462304b74f51d592eb1876  android/app/src/test/java/com/noop/data/WhoopLiveCapabilitiesTest.kt
b6d622b3352c4f33a3805fc605976f9bab324b3d  android/app/src/test/java/com/noop/data/WhoopRepositoryTransactionTest.kt
4b8c3dceed1b966e3461d0347ddbd38e716a5c0e  android/app/src/test/java/com/noop/data/WhoopSerialIdentityTest.kt
f296db82bcde065d017b95956b2c1f62c6b55b5c  android/app/src/test/java/com/noop/data/WorkoutHrDeviceKeyTest.kt
240c791c11c1796e1f5fb521f8c0d373bc499536  android/app/src/test/java/com/noop/data/WorkoutReplacementDataSafetyTest.kt
7a7a051fa8b4dbd407375af318d0da297c41a9c0  android/app/src/test/java/com/noop/ingest/ActivityFileImporterTest.kt
e87b6fd5c62065349707abb56f66c3d9b4c2f619  android/app/src/test/java/com/noop/ingest/AppleHealthImporterToleranceTest.kt
ba7253bdd4b01573d168bbda6d73052cbac3fbbb  android/app/src/test/java/com/noop/ingest/CaptureImporterTest.kt
d9adcfc3afe54da58a2d97a04ea178e93722bb95  android/app/src/test/java/com/noop/ingest/HealthConnectActiveKcalTest.kt
73cfd4c2dc98e64634e66e4e2df34d3278c3bb22  android/app/src/test/java/com/noop/ingest/HealthConnectCoveredDaysTest.kt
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
eaadbb8cd463d761268dfaed3ac5e324626950f6  android/app/src/test/java/com/noop/ingest/HealthConnectWorkoutTest.kt
a121bc12ea7af2a9bd0bdf96624d5b216affb3cc  android/app/src/test/java/com/noop/ingest/HealthConnectZoneOffsetTest.kt
66dd3f4b7d70edcef3fa96410044e2ed0e2a92ee  android/app/src/test/java/com/noop/ingest/HealthExportPlanTest.kt
02cd47659790df84ef4919896e37d7d0d6f29b14  android/app/src/test/java/com/noop/ingest/HevyApiTest.kt
a7e20e6bdf9823e3eb05f42538ae2ea000e40607  android/app/src/test/java/com/noop/ingest/ImportByteBudgetTest.kt
3810f60fa5368d3aa64af518bdf964e16edc70b5  android/app/src/test/java/com/noop/ingest/ImportProgressTest.kt
3d128247a2b663d714378fde3f90832476321f0f  android/app/src/test/java/com/noop/ingest/LabMarkerCsvImportTest.kt
59fc0a9ebf23bf3c06e423fcee80520468ee7eb9  android/app/src/test/java/com/noop/ingest/LiftingImporterTest.kt
2b5315e6bd442bbd91ef721531fd1de336de65d6  android/app/src/test/java/com/noop/ingest/MuscleGroupsTest.kt
829c00e51a8162bd029ba78c8eab1fa0dc06ea25  android/app/src/test/java/com/noop/ingest/NutritionCsvImporterTest.kt
3238e030de11aa25d1d4e8a080b9b70c27758130  android/app/src/test/java/com/noop/ingest/RouteExportTest.kt
6205dc862a566a64e52b85f0c3a4b24e11983a87  android/app/src/test/java/com/noop/ingest/StreamCapTest.kt
49a44daf1d85bdf4f9a82e752c9bd862e9a702f3  android/app/src/test/java/com/noop/ingest/WearableExportImporterTest.kt
519aede5dfd78caf566744bb459ee1dad9daadf2  android/app/src/test/java/com/noop/ingest/WhoopBiomarkerExportParserTest.kt
81f7deb99f44e9f3540454892da57224e6e7113b  android/app/src/test/java/com/noop/ingest/WhoopCsvExporterTest.kt
01f08d698fb9420f62ddd02f29d89b2e4ad34a99  android/app/src/test/java/com/noop/ingest/WhoopCsvImporterTest.kt
f5ddf81218f163bef961b96a0f706e2c78c07fb9  android/app/src/test/java/com/noop/ingest/WhoopCycleSeriesTest.kt
00661f7a0995b0f5469ddff468608af9a0ca8b12  android/app/src/test/java/com/noop/ingest/WritebackResultTest.kt
f9bbefe79d44a0a82e4cbc105bae6e60106d248f  android/app/src/test/java/com/noop/location/RoutePointStoreTest.kt
aac6b3a621bdec9213ee5c6cab2bf1daae05d2ee  android/app/src/test/java/com/noop/location/TrackFilterTest.kt
6417b189e247742413c46f56394fe9ec36215608  android/app/src/test/java/com/noop/notif/BatteryAlertPolicyTest.kt
8f23ec839d9ade72a199053c14bca636ec875c90  android/app/src/test/java/com/noop/notif/CallAlertPolicyTest.kt
164f1276c942d524eb9848861ab1237159a996f3  android/app/src/test/java/com/noop/notif/GoalNoticeEveningMinuteTest.kt
0bc2e00a3105f105261d99f0db8bcb4dc803fb3a  android/app/src/test/java/com/noop/notif/GoalNoticePassTest.kt
241100b94f5dd50e980a43371f7b24855d9c3968  android/app/src/test/java/com/noop/notif/IllnessAlertPolicyTest.kt
2fa81b5425fc99b604d58f3be9cf29c0822eb353  android/app/src/test/java/com/noop/notif/ScheduledReportPolicyTest.kt
61c1bfec80f0c484e8bf02bab56fde60da6ab6dc  android/app/src/test/java/com/noop/notif/StaleBatteryAlertPolicyTest.kt
133875b21e0860757a49bf2b234444ead4b06aff  android/app/src/test/java/com/noop/notif/StrainTargetPolicyTest.kt
135a75e83f5b6f22f3162ec68cdccff43a148969  android/app/src/test/java/com/noop/notif/VoipCallClassifierTest.kt
00e137feec4efe463bad01bc57b2426ac52c7477  android/app/src/test/java/com/noop/polar/PmdControlTest.kt
e0a08c674e8d5fc0299b3b4b5821a94d1516b174  android/app/src/test/java/com/noop/polar/PmdDecoderTest.kt
d72481aab1a1cd7f8b0f17fc93e6550c1effbe39  android/app/src/test/java/com/noop/polar/PolarModelTest.kt
14ed81aa7560b8023dd09a683f9cc18c0f8d14f4  android/app/src/test/java/com/noop/protocol/AlarmPayloadTest.kt
d7100727e535952425e671dae95c20ea567d7975  android/app/src/test/java/com/noop/protocol/BackfillCaptureJsonlTest.kt
06b1d8cf116b6ff19d21a7b95eda74ab8ccf18ae  android/app/src/test/java/com/noop/protocol/BackfillCaptureSummaryTest.kt
c597bca3f1b8643863e80a01eac021aff5d89d27  android/app/src/test/java/com/noop/protocol/BadClockDiagnosticsTest.kt
af72b369ba30fc2827d254ba0ed1b484f533720b  android/app/src/test/java/com/noop/protocol/BatteryPackInfoTest.kt
f857c40d7ce91897260c6c93ba81e5730cfba484  android/app/src/test/java/com/noop/protocol/BroadcastHrConfigTest.kt
1981dcfd84ae1f88ea30821ae0c629a34eda98c4  android/app/src/test/java/com/noop/protocol/ChunkClockDiagTest.kt
79d9c569e8444bc587f87bb7f56ed57a89744b9c  android/app/src/test/java/com/noop/protocol/CommandCatalogueTest.kt
6ae2bec878ce4566fb17258d650eb1e0d88afa46  android/app/src/test/java/com/noop/protocol/CrcTest.kt
0a16cac453eb9cdffdfed42ad763351104546ddc  android/app/src/test/java/com/noop/protocol/DecoderOracleTest.kt
8c025d0f1548aacd0aab2aeecc8e8bebb74115aa  android/app/src/test/java/com/noop/protocol/DeepCaptureChannelsTest.kt
63808d61b6a0a5388070eed2876b6e2db5cf72d1  android/app/src/test/java/com/noop/protocol/DeviceConfigReadProbeTest.kt
0fd8bdc1403998060361c2129991e3a2e134b8f2  android/app/src/test/java/com/noop/protocol/DeviceConfigWriteGateTest.kt
6c7c2f3f8579ad675fd266bb364f34a5bd543cfc  android/app/src/test/java/com/noop/protocol/EcgBpmEstimatorTest.kt
9be5d007783ff6677dd7382f15dc92084bfedeeb  android/app/src/test/java/com/noop/protocol/EcgResearchAllowListTest.kt
bbdeafe81fddfe2def979c89be454f67b7d763a7  android/app/src/test/java/com/noop/protocol/EcgResearchLogTest.kt
c69fa1483fc217e7525f93c640b453a960181063  android/app/src/test/java/com/noop/protocol/EcgResearchStatsTest.kt
004cd30ebf920df5847c885c27db4736e9f35fb8  android/app/src/test/java/com/noop/protocol/EventCatalogueTest.kt
901cc764e463aa803781cd85c6dc97d345c13b94  android/app/src/test/java/com/noop/protocol/FeatureFlagProbeTest.kt
d7423d2e95898be4b7b95132af0f9492289a3fda  android/app/src/test/java/com/noop/protocol/FirmwareGateDiagnosticTest.kt
f75a6fc127fc0ca51ce653827c4fd1e1943a2f87  android/app/src/test/java/com/noop/protocol/FrameIntegrityOracleTest.kt
64eb88784eff098ffebe86b9fd7d8911114ba968  android/app/src/test/java/com/noop/protocol/FrameIntegrityTest.kt
0138b746df2122e1a9e0c81e0659c6aa44921733  android/app/src/test/java/com/noop/protocol/FramingTest.kt
cdaceff8f35b7e45e678b99ad807ad0e9a371b84  android/app/src/test/java/com/noop/protocol/GenericHrProfileGateTest.kt
183bfdbb3c943946c3e2f5ebc2369e110eddf429  android/app/src/test/java/com/noop/protocol/HapticClockTest.kt
1a293f1cbaf0f6591f96a141260fba55853e9876  android/app/src/test/java/com/noop/protocol/HelloIdentityProbeTest.kt
170c5520d65a63d478884e2ff7d8c53289b99201  android/app/src/test/java/com/noop/protocol/HexTest.kt
76fd6c3c2ea2f3faa44a4a8cc02d7e1babd9107e  android/app/src/test/java/com/noop/protocol/HistoricalFallbackTest.kt
52bec9b6d87ae5422eec6f41843f0bf607143fea  android/app/src/test/java/com/noop/protocol/HistoricalLayoutSupportTest.kt
80ffd650ef0245dbb3d49a328957fcb62bc5a2da  android/app/src/test/java/com/noop/protocol/HistoricalStreamsClockCorrectionTest.kt
05a636f2f445408d646b30580c6c06d4343f466f  android/app/src/test/java/com/noop/protocol/HistoricalStreamsUnhandledTypeTest.kt
f6945f207c65a1d048c16e27d5d3ba46ed820bf3  android/app/src/test/java/com/noop/protocol/LiveRealtimeClockAnchorTest.kt
e0116a963f0b63d15e8260d05339c736398f513b  android/app/src/test/java/com/noop/protocol/LiveSessionHapticsTest.kt
be095403a9b8a2de802b17daecdb520d2543f61c  android/app/src/test/java/com/noop/protocol/MaverickHapticBodyTest.kt
5a1b008fe247deea0d9b21deca59cef6004d88a5  android/app/src/test/java/com/noop/protocol/PpgHrTest.kt
2d6d8286cd90d35a804aaccc15fe69c92c5eb676  android/app/src/test/java/com/noop/protocol/PpgWaveformCensusTest.kt
bbe9918872c63972ee60b1c364bfa9e986ba205e  android/app/src/test/java/com/noop/protocol/R22DisableTest.kt
99d2008c79b251a5720810127860f67d53dd56e5  android/app/src/test/java/com/noop/protocol/RegistryModelFamilyTest.kt
c1dac0489046ed74d876338370fddcb26b844686  android/app/src/test/java/com/noop/protocol/RejectedHistoricalRecordsTest.kt
3e23bc4d8a238afd8b57471000cc8c46ac768a98  android/app/src/test/java/com/noop/protocol/SetClockPayloadTest.kt
116f8e7fe55ab241fe45953df9b3e28a4e3497d8  android/app/src/test/java/com/noop/protocol/SkinTempConversionTest.kt
8b78848343ec901696ebe4450afee5df85690ea1  android/app/src/test/java/com/noop/protocol/StrapSharingTest.kt
6498d5eee618328e153e9e3206b0db51de9f5082  android/app/src/test/java/com/noop/protocol/UnmappedHistoricalLayoutTest.kt
64c7c2221a6c608f433a897e13b23ea3c74d0e43  android/app/src/test/java/com/noop/protocol/Whoop4HelloSerialTest.kt
dcbbb98d057ee9736bc14e969f2de6d9c654bd2e  android/app/src/test/java/com/noop/protocol/Whoop4HistoricalV25PpgTest.kt
8160527714cc53fe280e2d5822f990fe72f660a0  android/app/src/test/java/com/noop/protocol/Whoop4HistoricalV25Test.kt
7b3970ff7dbb2de2288bf4dcccedda922b4b433b  android/app/src/test/java/com/noop/protocol/Whoop4ResponseResultTest.kt
989cba8800d2dfdf21a11e50ce78dc7c605b7c4e  android/app/src/test/java/com/noop/protocol/Whoop5BurstIndexWidthTest.kt
4623bd0ec395325af1deb5a8f1bacbe1ea6b2ddc  android/app/src/test/java/com/noop/protocol/Whoop5ConfigTest.kt
ad0b07e6f30b6cd344786f290a85f68cfd231fe2  android/app/src/test/java/com/noop/protocol/Whoop5EcgHistoricalStorageTest.kt
599f7b6e7927d2e79f113178b90908a2817af63c  android/app/src/test/java/com/noop/protocol/Whoop5EcgProbeTest.kt
bf0cea7a8c7e97d694d7f05bbbf10b0c779b9f5f  android/app/src/test/java/com/noop/protocol/Whoop5EcgProbeWindowTest.kt
6d5b0d94a0186c02c453cebd32c85a7b2395d40a  android/app/src/test/java/com/noop/protocol/Whoop5EcgR16Test.kt
c6c5ddbb23ce37cce26a43d79aa1ab67d4aab553  android/app/src/test/java/com/noop/protocol/Whoop5EcgRawRecordTest.kt
b306a047ae81f01b741d01743986660b47308550  android/app/src/test/java/com/noop/protocol/Whoop5EcgTest.kt
d80b20ab39d19c67d73df817305da3ec7c4f41f0  android/app/src/test/java/com/noop/protocol/Whoop5HistoricalDecodeTest.kt
d717f5de86792f70e1a2675064e20624b942046f  android/app/src/test/java/com/noop/protocol/Whoop5PpgWaveformStreamTest.kt
6ee1f0e47e0acc06a56f75ccde7ac88eadd79b14  android/app/src/test/java/com/noop/protocol/Whoop5RRTest.kt
fd59219b8afe093b619b9efd467fdf1e9d84af48  android/app/src/test/java/com/noop/protocol/Whoop5RawImuTest.kt
573190a970bc3c8e4180ce1954e7ba4f0949bab0  android/app/src/test/java/com/noop/protocol/Whoop5RawOpticalTest.kt
a3a7fa9ae3869618278e23fb3cd719c4e157a67c  android/app/src/test/java/com/noop/protocol/Whoop5VariantTest.kt
96fed25879d3d3d4ec30b982318798b732e52de2  android/app/src/test/java/com/noop/protocol/WhoopGattServiceFamilyTest.kt
d1f91fb96a24ab0f9a8d1f59ffda746e7651e5a2  android/app/src/test/java/com/noop/push/EndpointScopedProgressStoreTest.kt
c0f2f499fbeb1456daad14812f3c1beb89e7dfcc  android/app/src/test/java/com/noop/push/PushCoordinatorTest.kt
f30b7a1f227794c6424f3c6d84f653020523a2d2  android/app/src/test/java/com/noop/push/PushCursorTest.kt
da0fc3825d715d249f9c5505bd1b059f3ccb0833  android/app/src/test/java/com/noop/push/PushDaoPreflightTest.kt
388e0258925b2530f4447af44b01dcf36082d0e6  android/app/src/test/java/com/noop/push/PushEndpointPolicyTest.kt
a40c9ae17c29134ab755259f9b950b0c336967bc  android/app/src/test/java/com/noop/push/PushHttpTransportPolicyTest.kt
f882f1a71575be7606258f956579559d695e61b5  android/app/src/test/java/com/noop/push/PushProtocolTest.kt
45967c23c9ab18034074acb0ae064dc64f1f8f72  android/app/src/test/java/com/noop/push/PushRunSignalTest.kt
98dc9248a6b5b6e99e4240befe8b09fe6e5134aa  android/app/src/test/java/com/noop/push/PushTransportFailureTest.kt
9cc86f81b08346de4eed34a29b3b038d9e65f4ca  android/app/src/test/java/com/noop/push/PushWorkerGateTest.kt
1c0fcaeb99459a86c65c88c0258ed9a4fa028f2e  android/app/src/test/java/com/noop/push/SelfHostedPushSchedulerTest.kt
f3ee5b9f78c7698d3188263f37b9bcdbbdb3c3b8  android/app/src/test/java/com/noop/push/SelfHostedPushSettingsTest.kt
a9915afc1194f77d33e12a0e7d871158beb9a0ff  android/app/src/test/java/com/noop/push/SelfHostedPushWorkerPolicyTest.kt
11f4b8b9a7a8adced7bb5a02e98660d4da835df2  android/app/src/test/java/com/noop/testcentre/AlarmReadbackFrameLineTest.kt
0f1943fc4f4577ceb5548158e4ac109a0c166040  android/app/src/test/java/com/noop/testcentre/AndroidDiagnosticsTest.kt
6d4b50171344fcd5c93ff6a418c36a1c65b962b8  android/app/src/test/java/com/noop/testcentre/AutoDetectStateLineTest.kt
bd94e00f7131b5a0acb683c9876ede13f57f9dd4  android/app/src/test/java/com/noop/testcentre/BatteryGuidedCaptureTest.kt
37acb10e20c9da4ffdbd4832500b4f419d18e4ca  android/app/src/test/java/com/noop/testcentre/BundleRobustnessTest.kt
40610fe5006bd19f487f9ebf551a72f5df4182f6  android/app/src/test/java/com/noop/testcentre/CaptureAccumulatorTest.kt
85f03e0afdf406a77498626a44fef5674c256458  android/app/src/test/java/com/noop/testcentre/CircadianVerdictTest.kt
f58afedab09f79567c5647a48584fae55d6d2e0f  android/app/src/test/java/com/noop/testcentre/DeviceInventoryTest.kt
39df9f93a5541170a752a39a912ce0b04405a21d  android/app/src/test/java/com/noop/testcentre/DisplayPerformanceMonitorTest.kt
bbdcb0140f54190bc35586a0caf43b499f6d5b15  android/app/src/test/java/com/noop/testcentre/HeaderRedactionTest.kt
0122ac0341db3246d30520196e8c9e4aab5ee633  android/app/src/test/java/com/noop/testcentre/OrphanedSamplesLineTest.kt
ec1a2b8700fdb51091b6b37ab98b207c64183344  android/app/src/test/java/com/noop/testcentre/PipelineFreshnessLinesTest.kt
f0bcb29f439d2f9052fb80d8d48e42705a6f6f2a  android/app/src/test/java/com/noop/testcentre/RawCaptureExportContractTest.kt
347f3692559de3bb8afaac0b945a1b2030f0dcf2  android/app/src/test/java/com/noop/testcentre/ReportCompletenessContractTest.kt
b29d520bd8152b854a61a110a53a9b86691e7c42  android/app/src/test/java/com/noop/testcentre/ReportReviewGateTest.kt
7d953a38dd9980b7635c58ed28a174e3c6c39eb9  android/app/src/test/java/com/noop/testcentre/StrapProvidesLineTest.kt
9ce82f286f7255baed632cd812a78a45106677ec  android/app/src/test/java/com/noop/testcentre/TestBundleAssemblerTest.kt
7eaf36f05f3524c9dd6ce66d23367b5150bef72b  android/app/src/test/java/com/noop/testcentre/TestBundleMetaTest.kt
4fd3190332abaa2e43159d575b56a324c4576ab6  android/app/src/test/java/com/noop/testcentre/TestCentreLayoutTest.kt
8017b5f9e779ba287a98d44dcbae36d4df3ec320  android/app/src/test/java/com/noop/testcentre/TestCentreTest.kt
2128f8535791703dd18ba1358e265b0020747dca  android/app/src/test/java/com/noop/testcentre/TestDomainTest.kt
2b32f9668c249dd8365606b281304ddd030b11f8  android/app/src/test/java/com/noop/testcentre/TestModeRegistryParityTest.kt
bc042ed099068de4d0f7500ec9fb3e30fd752427  android/app/src/test/java/com/noop/testcentre/TestReportFlowGatedTest.kt
7f29937ea6618f511cfdac8dec3148d0b0ce642b  android/app/src/test/java/com/noop/testcentre/TestReportFlowTest.kt
7b04551e17871622b8a7365c21b1e757416a4eb8  android/app/src/test/java/com/noop/ui/ActiveCycleStepsResolverTest.kt
6fe22a4b447f05465a703259666a0df786e6f50e  android/app/src/test/java/com/noop/ui/ActiveWorkoutClockTest.kt
80a9633856e962be20e7699f7c5dbc500c4e7a05  android/app/src/test/java/com/noop/ui/ActiveWorkoutIndicatorTest.kt
c4edb926803efe7ca8079ae31c242ee317c0957f  android/app/src/test/java/com/noop/ui/ActiveWorkoutPersistenceTest.kt
38726daa63599880325359d6ce5657c3592587f3  android/app/src/test/java/com/noop/ui/ActiveWorkoutTargetZoneTest.kt
9249347dc0555eb867c7793b518d7ba1ef909768  android/app/src/test/java/com/noop/ui/AppLanguageTest.kt
4f046ccc2eb85905c84fef2361e783269c1d7c00  android/app/src/test/java/com/noop/ui/BackgroundImagePrefsParityTest.kt
b3128760515a9ba1a03950d87f88dab8e238a6bd  android/app/src/test/java/com/noop/ui/BackupSyncTest.kt
e2febf2de392b3b14bd42f1094b58f89f7ad7172  android/app/src/test/java/com/noop/ui/CheckInLockedPaceTest.kt
b514878f3e9078a4b9491aa37b526e3cc60afcb1  android/app/src/test/java/com/noop/ui/CircadianBinsTest.kt
8310c14b8f91bef3ee1dd086c3560547d56e36fd  android/app/src/test/java/com/noop/ui/CoachCatalogueStaleTest.kt
cbab964548c2169c63151ec6685ed95408b90f33  android/app/src/test/java/com/noop/ui/CoachConversationDayTest.kt
7035cf35943ed2b17cb791ba032d8537a964ae9e  android/app/src/test/java/com/noop/ui/CoachStaleTranscriptSurfaceTest.kt
648cd0f3bad6572b7ba83cee892c911c097df41a  android/app/src/test/java/com/noop/ui/CoachStreamPacingTest.kt
ad615d6bb9821d7244d80384f8a4c423f8e8ee5a  android/app/src/test/java/com/noop/ui/ContinuousHrvOvernightDefaultTest.kt
128f95855bf748d4f57695a3b95b87a9c75336b7  android/app/src/test/java/com/noop/ui/DebugExportSchedulerTest.kt
1e11090db3c257cecaa9f9222454a6ec35c55414  android/app/src/test/java/com/noop/ui/DuplicateAsManualTest.kt
75847c24f3ad945bee606ac9a1a2d37439107724  android/app/src/test/java/com/noop/ui/EmptyRawCaptureTest.kt
393b5a265c919f982048e2d65b94ee91828b0381  android/app/src/test/java/com/noop/ui/GermanLocalizationTest.kt
29e8a0b975c2ccebb48001283800c529bf4668d2  android/app/src/test/java/com/noop/ui/HealthConnectWeightSyncTest.kt
29c4db1e29149141112f83a09dd2b76ce4d7d4b4  android/app/src/test/java/com/noop/ui/HrWindowTest.kt
0bae15cd3fb2e0772c8d01f0a462150a68afd444  android/app/src/test/java/com/noop/ui/HrvBlankOverCountTest.kt
ee141a0693f0a312e6632470a67d2faa47f6dc01  android/app/src/test/java/com/noop/ui/IdleThrottlePrefTest.kt
f748c81432b1948fdb37a26c2679671c04d813d3  android/app/src/test/java/com/noop/ui/JournalCatalogTest.kt
b58d33940850c92e66751b8f064c018ee62f4b50  android/app/src/test/java/com/noop/ui/JournalLogTest.kt
1ef4a5d9f211f47e02f86290b9456f0d1706d4f2  android/app/src/test/java/com/noop/ui/LastHrvRowTest.kt
9d7d6abfc16db890cc179da30c9fa841b7c93346  android/app/src/test/java/com/noop/ui/LastRespRowTest.kt
073ae4a45eaf4f50616e355ed7765aa46e39afae  android/app/src/test/java/com/noop/ui/LastSkinTempReadingRowTest.kt
93595829e6833750a5161faecb3587e40982213b  android/app/src/test/java/com/noop/ui/LastWorkoutsFeedTest.kt
56c9e037860ff3df9d130a38eeead5eab8a7f6e5  android/app/src/test/java/com/noop/ui/LiveConsoleReadoutTest.kt
fe6b3a2faef42cb5434441c90903268ce8206a6e  android/app/src/test/java/com/noop/ui/LogExportCrashSectionTest.kt
eea070ade0a75b83412074cba98ba2ff3b97bfac  android/app/src/test/java/com/noop/ui/LogExportNameTest.kt
5923e43ce43681f20d3326196626dceddf7d69fd  android/app/src/test/java/com/noop/ui/LogExportRetentionTest.kt
54b1183015983c319ae143b877fdf2b91d9fb5c3  android/app/src/test/java/com/noop/ui/LogExportZipTest.kt
5cf1dc71fc2618d12beb0b77b429dab61bdd08d2  android/app/src/test/java/com/noop/ui/LogicalDayTest.kt
f7dcbe1f5f8254c462da006b39cc0558c537153d  android/app/src/test/java/com/noop/ui/ManualWorkoutSpanTest.kt
2bf46256833df67266ad54f3cc762b92227bd4b3  android/app/src/test/java/com/noop/ui/NoCaptureMsgTest.kt
24fbe566b0f528d35c953c27919441741fa5eaa0  android/app/src/test/java/com/noop/ui/OnboardingUnitsPickerTest.kt
1b6e306e3f28cd77a540ab0546e253c7e3ac3779  android/app/src/test/java/com/noop/ui/ProfileAvatarExifTest.kt
4e6a81116092ff7b88253298ae4d5e583a2da970  android/app/src/test/java/com/noop/ui/ProfileStoreAgeMigrationTest.kt
ab708e3e93db71e0d970584e9b8447f40d51abfd  android/app/src/test/java/com/noop/ui/RawSensorDeviceScopeAuditTest.kt
64c4984dc64f21f998ee7fe5bbb77a9b45ea0bb6  android/app/src/test/java/com/noop/ui/ResolvedSeriesCallSiteAuditTest.kt
322e8a66e99345989680cf776e5ec08206d41062  android/app/src/test/java/com/noop/ui/SelectedModelSeedTest.kt
582a36674570eebe3fbb46f504a3e6410b8ad427  android/app/src/test/java/com/noop/ui/SkinTempAbsoluteDisplayTest.kt
7094af4c96ff550d5c8659d9be060c34e8e2f4a6  android/app/src/test/java/com/noop/ui/SkinTempFallbackNoteTest.kt
aabaaf93528621ad7ff71f407a0069f769269a3f  android/app/src/test/java/com/noop/ui/SleepEditRescoreTest.kt
e4b32bd048eaff46b8f736528a7d36ac8f7ea1e7  android/app/src/test/java/com/noop/ui/SmartAlarmDayOverrideTest.kt
9d9dcac6e71301ad0a3dc278795231d9a8c0fadc  android/app/src/test/java/com/noop/ui/Spo2MissingCaptionTest.kt
a9f390926abb4643a4e47b70fdb7a8f262256624  android/app/src/test/java/com/noop/ui/StepCalibrationTest.kt
9937fbec56ff1e7d0ad50b0cb709f3397f4a3778  android/app/src/test/java/com/noop/ui/StrapAlarmReconcileTest.kt
0a8f56f17c0d08057c88e3789ad33e32f8757fb4  android/app/src/test/java/com/noop/ui/StrapLogArchiveTest.kt
f63cbcb263e0a114f2d2ce88da52ab8654d7c254  android/app/src/test/java/com/noop/ui/StrapLogBufferTest.kt
47b6df5599c30895aed93dd79722cf9e3391a431  android/app/src/test/java/com/noop/ui/StressLensCacheTest.kt
936de778315a866001e23666ff72881372f06a0c  android/app/src/test/java/com/noop/ui/StressLocalDayWindowTest.kt
bf50cc0adb7562e4e2da4cb77c3e913e901b4c11  android/app/src/test/java/com/noop/ui/TodayGaugeStylePrefTest.kt
da5bb9ecd45a2a9e45ac521a7e0c91edea02d4a9  android/app/src/test/java/com/noop/ui/TodayResolverEffortScaleTest.kt
1b5339162bb76e8cec370b6fa458217a908115a0  android/app/src/test/java/com/noop/ui/UnitFormatterTest.kt
9c06647d1ea3a45f3ada2e588f5341c61c458f70  android/app/src/test/java/com/noop/ui/UpdateDeepLinkTest.kt
000d3497ecd2aaa4a2f9544a846035134b8d1d41  android/app/src/test/java/com/noop/ui/WhoopMergeRunnerTest.kt
c7bc2feca94e783512aca17d21854b181239fe1e  android/app/src/test/java/com/noop/ui/WidgetAnchorTest.kt
8da7e94ef98d2cadc70d29408d21dc45ce79f0b0  android/app/src/test/java/com/noop/ui/WorkoutEditDeviceIdTest.kt
4443da682cbfa26029427202d4fc3855f2f40195  android/app/src/test/java/com/noop/ui/WorkoutEditingTest.kt
2cf1b7a522c7467b1381969cf18fc5f77d104e46  android/app/src/test/java/com/noop/ui/ZoneCoachTest.kt
8160a1e4523ed4f5dc388a241bc2c37b83cf8fcd  android/app/src/test/java/com/noop/update/ForkUpdateCheckTest.kt
a1e7e70f86bc98a354f17e4dba340cc7771b82a8  android/app/src/test/java/com/noop/update/UpdateAvailabilityTest.kt
e269872f81852bb3d5ac68db73931b65e2215e20  android/app/src/test/java/com/noop/update/UpdateCheckTest.kt
931a89ccad22233b8d86b8299d4d3ffa02717611  android/app/src/test/java/com/noop/widget/HrTraceTest.kt
e975c8b3556fa8f116f72fa4a22d2245c91f6420  android/app/src/test/java/com/noop/widget/PushGateTests.kt
7147c6a3c193719216f3504f89a80cebb7f2390d  android/app/src/test/java/com/noop/widget/RenderedGateTest.kt
4ebb495b9851d9466748431b886c7e774a7a2e3e  android/app/src/test/java/com/noop/widget/StressTraceTest.kt
892f55f390599cf5e3580363cd98b32f7f66aa4d  android/app/src/test/java/com/noop/widget/StressWidgetBackgroundScoringTest.kt
dc668486f4e8c9656987c88b2cdffb0312b035d3  android/app/src/test/java/com/noop/widget/StressWidgetRefreshTest.kt
84f5f169ad2b5d77f743152f3500f07107a734c1  android/app/src/test/java/com/noop/widget/StressWidgetStoredGateTest.kt
9f57d7f927949a81514f68594fecbe7f2e073cda  android/app/src/test/java/com/noop/widget/StressWidgetUnionCacheTest.kt
4cb666346b033f33430229f60d8a4c51a6aa2a32  android/app/src/test/java/com/noop/widget/WidgetHrDisplayTest.kt
72cefc74a444527a6b99cf7260020331faaa024e  android/app/src/test/java/com/noop/widget/WidgetTelemetryTest.kt
ac8a0c8e6159af37b7142fec0192b666d6b019b8  android/app/src/test/resources/core_parity/ActivityCostEngine.evaluate.json
6a270785010790b159badfb96fce57056816368e  android/app/src/test/resources/core_parity/ActivityHeatmap.build.json
6c771769d847d7ad0961273222d0e94d6c0a9172  android/app/src/test/resources/core_parity/Baselines.json
70b7f0b64a4f3c4fb5ebfab90ce42a13ba12e10e  android/app/src/test/resources/core_parity/BatteryEstimator.estimate.json
a2428ce6df3c3c84d9280806602b17e50649a176  android/app/src/test/resources/core_parity/BreathPacer.schedule.json
dc17aca859fc1be05e408227d76a2afb432428dc  android/app/src/test/resources/core_parity/ChargeBaselines.resolve.json
5a921cd08bbbdd82c4f53ddfb1e2094dc040d63d  android/app/src/test/resources/core_parity/ChargeDrivers.chargeDrivers.json
f9e10a74153c2adc3809ed90aa2eea4ca9169ec9  android/app/src/test/resources/core_parity/CircadianEngine.bodyClock.json
b02a271b4d5b8bd7048302d206c892a9915260f8  android/app/src/test/resources/core_parity/CoachSuggestions.suggestions.json
499336492cf187da70228955cad1d889be9b4126  android/app/src/test/resources/core_parity/DaytimeBaselines.json
d1667baef96a3e98b857948923ee438588d7c14e  android/app/src/test/resources/core_parity/DaytimeStress.analyze.json
45a51bc23250e7624cb07e7c9f6e52cacb9d0697  android/app/src/test/resources/core_parity/DoseResponseEngine.estimate.json
7af12a50a2a62c8fa09f80365dc64bd2d785a682  android/app/src/test/resources/core_parity/EffectRanker.rank.json
7342e2dbeed892450db1d7902be44d07c4eee01e  android/app/src/test/resources/core_parity/FitnessAgeEngine.json
7231acb406516b6e92f84612e9f06cea3e67363f  android/app/src/test/resources/core_parity/FusionResolver.resolve.json
06ebfe1412f44853a8db930dd71fe9a2d5a361f7  android/app/src/test/resources/core_parity/HRVAnalyzer.rmssdRaw.json
09b9c8b16175725d2b10e13cfd62f9a378016701  android/app/src/test/resources/core_parity/HRVFreqDomain.freqDomain.json
3595829d87b76e2197267207a4a8c6d036829584  android/app/src/test/resources/core_parity/HRVReadiness.evaluate.json
8c254f7a30f732e2bf36d91bc84b3cdc632d39da  android/app/src/test/resources/core_parity/HRZones.json
a95691b6031f28148057255adb82ec9c906d8272  android/app/src/test/resources/core_parity/HeartRateRecovery.calculate.json
db0710716b91172840f2e9eb25949a6a69774e2b  android/app/src/test/resources/core_parity/HydrationGoal.dailyGoal.json
b8ce30061f547725d64f96f3e505eb53cbcaff95  android/app/src/test/resources/core_parity/HypnogramCoverage.isHoled.json
068af29c08353070ec10e29ada83d93c5e7fae56  android/app/src/test/resources/core_parity/IllnessSignalEngine.evaluate.json
4ca6b893663b75d9b6cb1c417de4a1070eb6df0c  android/app/src/test/resources/core_parity/ImuFeatureExtractor.extract.json
05b06fee743550855174cc3009c00eea2a4a4557  android/app/src/test/resources/core_parity/RecoveryForecaster.forecast.json
c73eb43e4cee52b7d27a606fb9c0bfd776efd498  android/app/src/test/resources/core_parity/RhythmScreener.json
efc2f37ac10bbfbe1d16609ead063544a55a27f5  android/app/src/test/resources/core_parity/SedentaryDetector.json
04567dec4285883151dbf3cf8f988edce5a9a54a  android/app/src/test/resources/core_parity/SleepDebt.json
366c011008c88071b67b7cd9d55117f80a895f55  android/app/src/test/resources/core_parity/SleepEdits.json
7307c3e054549fb58f6faf49c1fb1d182e480db0  android/app/src/test/resources/core_parity/SleepStageTotals.groups.json
392236d9e39d1ae514c507df55f9c22ebd6ed6d4  android/app/src/test/resources/core_parity/SleepStageTotals.mainNightIndex.json
60b8b8ce022ccef4f79eb66fbe1ca37e3655c03c  android/app/src/test/resources/core_parity/SleepWindowReclip.reclip.json
c9cc2568e52ab96d07b345cd227d47f5c9db32f1  android/app/src/test/resources/core_parity/StagePercentages.wholePercentages.json
015aa1d938423633e768a8bd7450ae767bea6b3d  android/app/src/test/resources/core_parity/StepsCounter.stepsInWindow.json
1e68c1b05799d2f3ca6e82c55ee8b8cd7d9b51c5  android/app/src/test/resources/core_parity/StepsEstimateEngine.estimate.json
ff119260f8a790520ef35e59ae81e0729f6c10e2  android/app/src/test/resources/core_parity/StrapComparison.compare.json
14481c29fb9a2466bc0bedb28a102d2fc9bddb0b  android/app/src/test/resources/core_parity/StreakCalculator.streaks.json
1d1f962442dc6bba030aab9a1bf8d05c2148e1ef  android/app/src/test/resources/core_parity/StressIndex.components.json
018259839177fa04a745226279bbe85b042a7323  android/app/src/test/resources/core_parity/StressOnsetDetector.json
3775a82b7a166ac9e2bf1b1c1bf8ac5ca4aab0d2  android/app/src/test/resources/core_parity/TrainingLoadEngine.evaluate.json
52cf4701d9ef2c712297c3fc9f4a36d62c2a43a2  android/app/src/test/resources/core_parity/VitalityEngine.json
987f1f1405db48ab08c5cc5f1e21ee9a6c531bb8  android/app/src/test/resources/core_parity/WeeklyDigestEngine.build.json
47f92f040bfc4751b817faedf1ad6d18d72e7a21  android/app/src/test/resources/core_parity/WorkoutDetector.activitySeries.json
0cf9e396f56135681ad9a0de7a496ec2fc6bbac1  android/app/src/test/resources/decoder_oracle.json
0429b1c3eb596754bed240969d752efd4205765b  android/app/src/test/resources/frame_integrity_oracle.json
4836e2b8e21f491afc525a718e6cc48e7fa23ce0  android/app/src/test/resources/goals/long-term-draft.json
12ba38d12298e8dfdafd7b7c086837096b93e4e6  android/app/src/test/resources/goals/long-term-journey.json
596ab14e89dbc989dbffab4cc8cecccb766b44ac  android/app/src/test/resources/goals/long-term-page.json
339fdb31cd1a0782d29069f5fa7793433f43e841  android/app/src/test/resources/goals/snapshot.json
0785beda9f17285cf997fb91c3e1ef757bb43841  android/app/src/test/resources/local_day_windows_oracle.json
ab3163e7a7dca37e78049d7adc1e36326dead3df  android/app/src/test/resources/r20_optical_oracle.json
51b24f1bacd105a4beafe944c37d4bcffd5c3501  android/app/src/test/resources/raw_data_collector_parity.json
c8f45afde07d5fe0762a03e43bcea9d7d2f00eb6  android/app/src/test/resources/roomSchemas/com.noop.data.WhoopDatabase/39.json
ac2f2a66499af81dfec89854f205ae92151680be  android/app/src/test/resources/roomSchemas/com.noop.data.WhoopDatabase/40.json
c5ac724ab1b0f1ffa69eb702d39a1d034aceab5a  android/app/src/test/resources/roomSchemas/com.noop.data.WhoopDatabase/41.json
4392294ce2c171b3949c3b402e2e3c809f379da8  android/app/src/test/resources/roomSchemas/com.noop.data.WhoopDatabase/42.json
97647f55bf0669baf209b80918279f2d092e23e6  android/app/src/test/resources/schema_oracle.json
f654714729812b89cfb11d2c63c4e37fff870690  android/app/src/test/resources/steps_detail_density_oracle.json
7f6d09b74408e314a72946497a558416044d6ef6  android/app/src/test/resources/stress/day.json
807f266eccf630a8dd10990f5fb08da41c674292  android/app/src/test/resources/training/cardio-zones.json
2734b75ac9da99fc7a803af59552bcc09d01fbaf  android/app/src/test/resources/training/cardio.json
aee9fd14099af5155d45025ea4d3d1bf574c61fe  android/app/src/test/resources/training/exercise-detail.json
c2cc3b509289525b85dafb4b0b250dd0070b46e9  android/app/src/test/resources/training/exercise-provider.json
989320c1292b19cb67df202ba36155426448a515  android/app/src/test/resources/training/hevy-routines.json
d8cefc3efa6a6255cad7c752a8ca3cb5abffc3cc  android/app/src/test/resources/training/hevy-status.json
f50ac9569cc67aa40efdce995302e1849828d47e  android/app/src/test/resources/training/history.json
35e8106f7a92d407509caf430365796038e9c927  android/app/src/test/resources/training/library-draft.json
2d895200f28719a2dde263fe1d56d5412e794926  android/app/src/test/resources/training/library.json
f0e90fed02c7cf1446415516dcbb1508b43d2a0a  android/app/src/test/resources/training/lifting-import.json
26d1db22435f54c5bb1cd39c0bfe11413634cf19  android/app/src/test/resources/training/rating-reminders.json
ab7a07c849112df307dd8253caea875c0c297b14  android/app/src/test/resources/training/session-cardio.json
2446bc24b68a63c865ea05d5a4307b9ff90fbf8b  android/app/src/test/resources/training/session-native.json
028b4e1f3190488ee8f7621b682edb0d81d62ca2  android/app/src/test/resources/training/session-rated.json
5dc454bc17309b9098a957933511b7547f2e4eb1  android/app/src/test/resources/training/session-strength.json
82dca1fd2eef055336b82506b765601a1955db2f  android/app/src/test/resources/training/strength-details.json
ef740b810fb2129ddaa431e0f033299c4fd97dbe  android/app/src/test/resources/training/strength.json
d468c96f9f6a577516ad08f3cac31c1549224fb5  android/app/src/test/resources/whoop5_rr_oracle.json
d1037a0030f469ca69837a34f8e6bb7fedc12571  android/app/src/test/resources/whoop5_rr_paired_capture.json
eec714271df9e6635e6d4d8198bc09e6e18d3e3c  android/build.gradle.kts
5d424ce43c30a76906f5325c4a735c27c16799ba  android/gradle.properties
88093cbf3400c1787660476379e2930e44b29717  android/gradle/verification-metadata.xml
e6441136f3d4ba8a0da8d277868979cfbc8ad796  android/gradle/wrapper/gradle-wrapper.jar
381baa9cef1ec07446a51ca31613dc686fd1e214  android/gradle/wrapper/gradle-wrapper.properties
1aa94a4269074199e6ed2c37e8db3e0826030965  android/gradlew
7101f8e4676fcad8adc961e929ea3bcb37b5262f  android/gradlew.bat
e2a173a8fe589ca79ca02ffe24e1f3747cea2803  android/settings.gradle.kts
afc534662190c33a0e69c774d15306ea4675cee8  android/swift-core/build-swift-core.sh
f4672dcc2d645df7beb48f36e3ac3664e78383ad  android/swift-core/check-apk-resources.py
440a8ce3d12188332c3487dd3442a13c3c220803  android/swift-core/patch_dependencies.py
c861b41c343a625a8d505ed484f0af8b64a52987  project.yml
```
