import Foundation
import WhoopProtocol
import WhoopStore
import StrandAnalytics

extension DailyAnalysis {
    func performAnalyzeRecent(maxDays: Int, force: Bool, skipIfUnchanged: Bool,
                                      allowDayReuse: Bool, reason: AnalysisReason,
                                      affectedUTCInterval: Range<Int>?, triggerLabel: String?) async {
        // Progress starts the moment the pass does and is cleared on EVERY exit — including the early
        // `return`s below (no store, missing metric config) and a thrown error. A progress card left on
        // screen by a pass that already gave up would be the same lie as the spinner it replaces.
        let progressStartedAt = Date()
        let progressStartedUptime = ProcessInfo.processInfo.systemUptime
        let abandon = runningPassAbandon ?? RescorePassAbandon()
        analysisProgress = AnalysisProgress(stage: .preparing, completedDays: 0, totalDays: maxDays,
                                            startedAt: progressStartedAt, lastStepAt: progressStartedAt,
                                            startedUptime: progressStartedUptime)
        defer { analysisProgress = nil }
        let unfinishedBefore = unfinishedPasses
        // One snapshot of the wearer's settings for the whole pass, and the platform it reports to.
        let host = self.host
        let settings = host.analysisSettings()
        // Wherever the pass ends: one in which a read or a write failed certifies nothing, and takes back what an earlier one
        // certified for the same inputs. What failed is not in the inputs, so nothing else would ever have it done again.
        defer { if !certifies(since: unfinishedBefore) { host.store(nil, forKey: Self.analyzeWatermarkKey) } }
        // #899-A: a concurrent pass already holds the lock. A NON-forced idle tick is safe to drop (the
        // in-flight pass already covers the same window). But a FORCED call is a real update path (a
        // post-backfill rescore after a sync) , dropping it would leave a freshly-synced night unscored
        // until the next cycle. Re-arm instead: flag it so the running pass's `defer` re-invokes once.
        guard let store = await repo.storeHandle() else {
            note = messages(.noStore); unfinishedPasses += 1; return
        }
        guard Baselines.metricCfg["hrv"] != nil,
              let rhrCfg = Baselines.metricCfg["resting_hr"],
              Baselines.metricCfg["resp"] != nil,
              Baselines.metricCfg["skin_temp"] != nil else { unfinishedPasses += 1; return }

        // #836 (idle-tick gate): re-scoring a 21-day window re-reads ~21×54 h of raw HR and re-runs
        // analyzeDay over it. After a big Apple Health import (a reporter's: 2.1 M rows, ~190 k HR/day) that
        // is multi-second, memory-heavy work, and the 15-minute steady-state tick (AppModel) repeats it
        // every tick even when NOTHING new landed — the ongoing lag/crash in #836. A cheap whole-history HR
        // fingerprint (count+maxTs, indexed, no rows materialized) lets a NON-forced caller short-circuit
        // when the raw stream is byte-for-byte unchanged since the last successful run. All-or-nothing: it
        // never produces a PARTIAL pass, so the window-wide reconciliation (stale-day eviction, detected-
        // workout delete) is untouched and no computed history is dropped. Every real update path (sync
        // backfill, import, sleep/workout edit, baseline recalibrate, timestamp heal) calls with the default
        // `force: true` and always rescores, so a skipped tick can never hide new data.
        // The gate's change-detector, in its third form. Two things went wrong before it:
        //
        //  1. `hrFingerprint(deviceId:)` was scoped to ONE source, and `deviceId` here is the canonical
        //     "my-whoop" constant handed over at init and never re-pointed, while the WRITE side follows
        //     the device registry. On any install whose active device is a real strap the fingerprint
        //     FROZE while data kept arriving (observed: a `maxTs` four weeks stale in the very pass that
        //     read 101k HR samples for TODAY), so the gate said "nothing changed" forever and the
        //     re-score it guards silently stopped running.
        //  2. `syncedRowCount()` fixed the blindness by counting every sensor-input table instead — but
        //     it answers "did anything change" by walking 15.3 M rows / 1.7 GB, measured at 11 s per call
        //     on a real library, and it runs HERE, above every gate, so even an idle tick that then
        //     short-circuits and does no work at all pays it in full.
        //
        // `sensorWriteSeq()` is one indexed row. It is bumped inside the transaction of every sensor
        // mutation in the app (ingest, timestamp heal, per-device delete, serial re-point), and it is
        // MONOTONE, so unlike a row count it cannot return to an earlier value after a delete-then-
        // resync and go blind the way (1) did. See `WhoopStore.bumpSensorWriteSeq`.
        let sensorRevision = try? await store.sensorWriteSeq()
        // Aux retention deletes oldest rows without stamping the sensor revision.
        let auxFloors = try? await store.v18AuxMinTimestampByKnownSource(includingDeviceId: deviceId)
        let now = Int(Date().timeIntervalSince1970)
        let sleepInputs: SleepAnalysisInputs
        do {
            sleepInputs = try await SleepAnalysisInputs.read(
                store: store, deviceIds: [deviceId] + repo.sleepAnalysisDeviceIds,
                from: now - (maxDays + 3) * 86_400, to: now + 86_400,
                settingsDismissals: repo.dismissedSleepWindows())
        } catch {
            host.diagnostic("score inputs unavailable", domain: nil)
            unfinishedPasses += 1
            return
        }
        let dismissedBouts = repo.dismissedDetectedWorkoutWindows()
        let workoutDismissalKey = dismissedBouts.map { "\($0.lowerBound):\($0.upperBound)" }.sorted().joined(separator: ",")
        let scoringVersion = 2
        let wmKey: String
        if let sensorRevision, let auxFloors {
            wmKey = "\(sensorRevision)|sleep-policy-\(scoringVersion)|recipe-\(AnalysisRecipe.currentVersion)|\(auxFloors.map(String.init).joined(separator: ","))"
                + "|\(sleepInputs.watermark)|\(workoutDismissalKey)"
        } else {
            wmKey = ""
        }
        let storedWatermark = host.storedString(Self.analyzeWatermarkKey)
        // (The hrSample partition census lives in `AppModel`'s launch sequence, not here: this function is
        // reached only after the launch waits, so a census here never appeared on a slow launch.)
        if !force, !wmKey.isEmpty,
           storedWatermark == wmKey {
            return
        }
        // #1196/#1146: a FORCED post-offload pass can opt into the same fingerprint gate. An empty/duplicate
        // offload (fingerprint already == the watermark the last successful run advanced) has no new HR to
        // score, so a re-score would reproduce IDENTICAL rows; skip the whole pass rather than churn the
        // window. Over a flapping-link offload storm that churn made the reactive Trends/streak reads
        // flicker between full and empty — a scare that looked like data loss (#1196). Scoped via
        // `skipIfUnchanged` to the post-offload caller (refreshAfterCompletedBackfill) ONLY, so an
        // import/edit/settings/recalibrate re-score — which changes scores WITHOUT changing the HR
        // fingerprint — always runs. Twin of the Android WhoopBleClient post-offload `newData` gate.
        if force, skipIfUnchanged, !wmKey.isEmpty, storedWatermark == wmKey {
            // #2238: name the caller that actually skipped. This label was hardcoded while the post-offload
            // path was the only one opting in; the resume opts in now, and a skip reported under someone
            // else's name is the same wrong-caller trail #1538 lost three nights to.
            let skipped = triggerLabel ?? "post-offload"
            host.diagnostic("re-score: trigger=\(skipped) newData=no — skipped (nothing changed since last run)", domain: nil)
            return
        }
        // Attribute the re-score that is ABOUT TO RUN. `trigger=post-offload` was previously logged only on
        // the SKIP path above, so a post-offload pass that actually RAN was labelled `forced` — in the strap
        // log it was indistinguishable from a settings edit or a recalibrate. #1538 lost three nights to
        // that: every one of the reporter's stalled background passes read `trigger=forced`, which pointed
        // the investigation at the wrong caller entirely. `skipIfUnchanged` is scoped to the post-offload
        // caller ONLY (see the gate directly above), so it is an exact witness for that trigger.
        //
        // A non-forced pass is the AppModel idle tick, which previously emitted NO trigger line at all when
        // it ran — a `re-score: done` with nothing before it. Every completed pass now carries one, so the
        // log can be read by pairing trigger→done instead of by inference.
        //
        // A completed offload / edit / recalibrate always re-scores past the gate above, so an empty or
        // duplicate offload still pays for a full maxDays pass over the whole raw store (#1146).
        // `newData=no` means the fingerprint already equals the watermark the last run advanced: a re-score
        // driven by the trigger, not by data (#1005 background battery). Diagnostic only; the pass runs
        // either way. Twin of the Android WhoopBleClient / AppViewModel attribution.
        // #2238: a caller that knows its own name says so. `skipIfUnchanged` was an exact witness for
        // "post-offload" while that was the only caller opting in; the #1538 resume opts in too now.
        let trigger = triggerLabel ?? (!force ? "idle" : (skipIfUnchanged ? "post-offload" : "forced"))
        let hadNew = wmKey.isEmpty || storedWatermark != wmKey
        host.diagnostic("re-score: trigger=\(trigger) "
                        + "newData=\(hadNew ? "yes" : "no (nothing changed since last run)")", domain: nil)

        // #1005: time the whole pass — the trigger line above records WHY; this records how many nights
        // and how long (the CPU cost per run), so a re-score STORM is visible in the strap log.
        // Uptime, not `Date()`: the elapsed figure below is banked as what a pass COSTS, and a wall clock
        // also counts every minute the process spent suspended mid-pass. One overnight pass suspended by a
        // sleeping phone banked 19 003 s, which then deferred every background re-score after it.
        let reScoreStart = DispatchTime.now().uptimeNanoseconds
        // #1538: the pass is now past every gate and will do real work. Mark it started durably, so that a
        // process killed mid-pass leaves evidence a LATER process can read — the killed process itself gets
        // no chance to record anything. Cleared beside the watermark at the end; persistence failures
        // also leave this mark outstanding so a later pass can retry. `RescoreBackgroundPolicy` stops
        // re-attempting a pass that cannot
        // finish in the background, which is the livelock in #1538.
        // #1681: keep the token this debt was stamped with. At the end of the pass it is what tells our
        // own debt apart from one a LATER trigger recorded while we were running - the latter must
        // survive us, because the data it was recorded for arrived after we had already read our inputs.
        //
        // This is the SAME discipline the watermark beside it already used and the owed flag did not:
        // capture the value at the start, compare against it at the end, never re-read. `wmKey` is read
        // once at the top and the pass writes back THAT value, so HR arriving mid-pass leaves the
        // watermark behind and the next trigger re-scores. The owed flag was the one piece of per-pass
        // state that skipped the capture and just cleared, which is exactly where #1681 lived. The
        // Kotlin post-offload gate makes the same point in its own words: "captured before the run,
        // written only on success".
        let passTicket = host.passWillStart()
        currentPassIncrementalStats = PostLoopIncrementalStats()
        if !allowDayReuse { invalidatePostLoopCaches() }
        defer {
            lastPassIncrementalStats = currentPassIncrementalStats
            cumulativeIncrementalStats.accumulate(currentPassIncrementalStats)
        }

        // For energy and step ticks only: its age may be the assumed one. The maximum heart rate comes from
        // `maxHRByDay` below, worked out from the real age or missing.
        var energyBody = profile.body.forEnergy(basalFormula: .revisedHarrisBenedict, maxHR: nil).profile
        energyBody.stepTicksPerStep = profile.stepTicksPerStep
        let up = energyBody

        // (The pass-global max HR that used to live here is now resolved per day — see `hrmaxByDay`.)
        // Device wall-clock offset (seconds east of UTC) for the sleep detector's daytime
        // false-sleep guard (#90): the stager places each window's center on the LOCAL clock
        // so only genuinely-daytime windows face the stricter nap bar. (Computed once; a DST
        // boundary inside the window is a negligible edge case for an hour-of-day band.)
        let tzOffset = HostTimeZone.offsetSec(forEpoch: now)

        let importedIds = StoreReader.resolveSourceIDs(for: .imported, activeDeviceId: deviceId, registeredWhoopIds: [])
        // Read imported rows across active strap + canonical "my-whoop" (never computed "-noop" rows),
        // so a live strap ("whoop-<serial>") sees 900-day imported baselines stored under "my-whoop".
        guard let hist: [DailyMetric] = await input({
            var byDay: [String: DailyMetric] = [:]
            for id in importedIds {
                for m in try await store.dailyMetrics(deviceId: id.value, from: "0000-01-01", to: "9999-12-31") {
                    byDay[m.day] = byDay[m.day].map { StoreReader.coalesceDay($0, m) } ?? m
                }
            }
            return byDay.values.sorted { $0.day < $1.day }
        }) else { return }
        // HRV baseline honours the manual "Recalibrate baseline" epoch (noop.hrvBaselineEpoch); the
        // resting-HR baseline honours the Charge-wide sibling (noop.recoveryBaselineEpoch). Persist and
        // read through `host` (SQLite `coreHostState` on Android) so DailyAnalysis and CoreRead share
        // the exact same source of truth across cold launches.
        let persistedHrvEpoch = host.storedString(Baselines.hrvBaselineEpochKey).flatMap(Double.init) ?? 0
        let persistedRecoveryEpoch = host.storedString(Baselines.recoveryBaselineEpochKey).flatMap(Double.init) ?? 0
        let hrvEpoch = settings.hrvBaselineEpoch > 0 ? settings.hrvBaselineEpoch : persistedHrvEpoch
        let recoveryEpoch = settings.recoveryBaselineEpoch > 0 ? settings.recoveryBaselineEpoch : persistedRecoveryEpoch
        if settings.hrvBaselineEpoch > 0, settings.hrvBaselineEpoch != persistedHrvEpoch {
            host.store(settings.hrvBaselineEpoch, forKey: Baselines.hrvBaselineEpochKey)
        }
        if settings.recoveryBaselineEpoch > 0, settings.recoveryBaselineEpoch != persistedRecoveryEpoch {
            host.store(settings.recoveryBaselineEpoch, forKey: Baselines.recoveryBaselineEpochKey)
        }
        let hrvBase1 = Baselines.foldHistory(hist.map { $0.avgHrv.flatMap(Baselines.hrvLn(ms:)) },
                                             dayKeys: hist.map { $0.day }, cfg: ChargeBaselines.hrvCfg,
                                             baselineEpoch: hrvEpoch, rejectHardOutliers: false)
        let rhrBase1 = Baselines.foldHistory(hist.map { $0.restingHr.map(Double.init) }, dayKeys: hist.map { $0.day },
                                             cfg: rhrCfg, baselineEpoch: recoveryEpoch)
        let baselines1 = AnalyticsEngine.ProfileBaselines(hrv: hrvBase1, restingHR: rhrBase1)

        // Device-registry snapshot for per-day owner resolution (invariant I2 , a day's scores come from
        // exactly ONE source). Read once before the loop: the paired-device list + the active id are
        // stable for the run. With only the seeded 'my-whoop' row paired (the default and every
        // single-WHOOP install) the active strap is `deviceId`, so `resolveDayOwner` below returns
        // `deviceId` for every day and the per-day reads are byte-identical to the pre-I2 behaviour.
        let registry = store.deviceRegistry
        // #1567: `try?` used to swallow this read, and an empty device list is NOT a neutral outcome —
        // every day then resolves to `.whoop5` (see `skinTempFamily(forOwner:devices:)`), so a WHOOP 4.0's
        // raw skin-temp ADC is read as centidegrees, misses the 28–42 °C worn gate, and the night yields
        // nothing. `regDevices` also supplies the owner's model/brand below, and without it a day would be scored
        // from another strap than the one that was worn. So the pass ends there.
        guard let regDevices = await input({ try registry.all() }),
              let active = await input({ try registry.activeDeviceId() }) else {
            host.diagnostic(AnalyticsEngine.registryUnavailableLine(importedDeviceId: deviceId), domain: nil)
            return
        }
        let regActiveId = active ?? deviceId
        // The wearer behind this strap. The pass writes under `deviceId` alone. What it learned about the person before
        // today (baselines, nights, resting rate, maximum heart rate) it reads from every strap they have worn.
        let wearer = StoreReader.wearer(of: deviceId, in: store, known: repo.sleepAnalysisDeviceIds)
        // Rows under the canonical alias belong to whichever strap the alias inherited from. When the active
        // strap is a WHOOP 5, the alias is read with the WHOOP 5 transport precedence too (#2046).
        let activeWhoop5RR = (try? await store.isWhoop5RRSource(deviceId: regActiveId)) ?? false

        // Floor `now` to LOCAL midnight (#277) so each `dayStart` lands on a local-day boundary and the
        // day keys are LOCAL calendar days, consistent with the dashboard's local "today" lookup. A
        // west-of-UTC user's evening crosses midnight UTC; bucketing by UTC put it in the next UTC day,
        // which the local read never found (Toronto/UTC-4 report).
        let nowLocalMidnight = Self.midnightLocal(now, offsetSec: tzOffset)

        // ── Learned habitual midsleep (#547) ──────────────────────────────────
        // Compute the user's habitual midsleep ONCE per run from the trailing sleep history so the
        // main-night scored pick aligns to their REAL bedtime (a late/shift sleeper), not a fixed clock
        // band. Read the stored sleep sessions (imported WHOOP-export + computed "-noop", of every strap) over the
        // analysis window, make one HistoryBlock per session keyed by the LOCAL calendar day of its
        // midpoint, and let the learner pick the longest block per day (so naps drop out automatically).
        // Returns nil under `habitualMinDays` of history → cold-start: every `analyzeDay`/`sleepEditedDaily`
        // call below stays on the overnight-band bonus. The same value threads into both seams so analytics
        // and the Sleep tab resolve to the identical block. (#547)
        let learningWindowStart = nowLocalMidnight - maxDays * 86_400 - StreamReadCap.lookbackSeconds
        let habitualDeviceIds = (wearer.sourceIDs(for: .raw) + wearer.sourceIDs(for: .computed)).map(\.value)
        guard let (habitualMidsleepSec, sleepNights) = await input({ try await Self.computeHabitualSleep(
            store: store, deviceIds: habitualDeviceIds,
            windowStart: learningWindowStart,
            windowEnd: now, finishedBefore: nowLocalMidnight, offsetSec: tzOffset,
            nightsLookbackDays: AnalyticsEngine.Rest.needWindowDays, dismissedSleep: sleepInputs.dismissals)
        }) else { return }
        // Wave 0 (SL1/T1), per night since AI-34: personal sleep REGULARITY + population-anchored NEED,
        // learned for EACH night from the nights before it (`Rest.inputs(forDay:nights:age:)`) and threaded
        // to that night's analyzeDay, its stored Rest score, its stored traits (`sleep_need_min`,
        // `sleep_consistency`) and its Charge sleep term. Before AI-34 both were learned once per run from
        // whatever the read window held and applied to every night, and pass 2 stored a Rest score rebuilt
        // with 8 h and a neutral regularity instead. Both still degrade honestly on thin history
        // (consistency → nil → neutral term; need → population default), so cold-start is unchanged.
        let sleepAge = profile.age
        let restInputs: @Sendable (String) -> AnalyticsEngine.Rest.Inputs = { day in
            AnalyticsEngine.Rest.inputs(forDay: day, nights: sleepNights, age: sleepAge)
        }

        // ── FIX 1 (main-actor jank): run the ENTIRE per-day enumeration OFF the main actor ───────────
        // Every `await store.…` read inside this loop has its continuation RESUME on the main actor
        // (the engine is `@MainActor`), so on a fresh-import 4000-day pass the ~32 000 read-resumes
        // monopolise the main actor for ~1 minute and SwiftUI can't render. The per-day reads + scoring
        // touch NO `@Published`/`repo`/`profile` state , only the captured immutable inputs, the
        // `WhoopStore` actor, the nonisolated `registry`, and the pure `resolveDayOwner` /
        // `bandSleepStateSamples` / `AnalyticsEngine.analyzeDay`. So we hoist the whole loop into ONE
        // `Task.detached(priority:.utility)` whose continuations resume OFF the main actor, then hop back
        // here only to fold the results into `@Published`-feeding state and `refresh()` once at the end.
        // The per-day SCORING ORDER, the `hr.count >= 200` skip, and the maxDays semantics are unchanged;
        // only the executor the reads resume on changes. Diagnostic (#691) lines are computed inside (pure
        // inputs) and returned so they can be replayed through `host.diagnostic` here, in the SAME order.
        let ownerFallbackId = wearer.sourceIDs(for: .raw).first?.value ?? deviceId
        let computedId = wearer.sourceIDs(for: .computed).first?.value ?? (ownerFallbackId + "-noop")
        // Sleep & Rest test mode (E5): read the zero-cost gate ONCE here (a single Bool) and capture it
        // into the detached loop. When false (the default), no per-day trace sink is built and analyzeDay
        // runs its byte-identical default path. When true, each day collects its gate-trace + Rest line,
        // replayed below through `host.diagnostic` tagged `.sleep` in per-day order.
        let sleepTraceActive = settings.traces(.sleep)
        // HRV & Autonomic test mode (#141): read the zero-cost gate ONCE. When true, each day collects the
        // nightly per-window RMSSD (by stage) + the whole-night/deep-only/last-SWS summary, replayed below
        // tagged `.hrv`. When false (the default), no HRV trace is built and analyzeDay's path is unchanged.
        let hrvTraceActive = settings.traces(.hrv)
        // HRV window (#141): read ONCE. When the user picked WHOOP-style, the nightly HRV is RMSSD over deep
        // sleep only; default whole-night otherwise. Captured into the detached loop, threaded to analyzeDay.
        let deepHrvWindow = settings.deepHrvWindow
        // Steps test mode: read the zero-cost gate ONCE here (a single Bool) and capture it into the detached
        // loop. When false (the default), no raw-counter trace is built per day. When true, each day collects
        // the 5/MG cumulative @57 series + wrap-aware deltas + dropped deltas, replayed below tagged `.steps`.
        // The trace recomputes the SAME wrap-aware sum analyzeDay already did, so the steps total is unchanged.
        let stepsTraceActive = settings.traces(.steps)
        // #103/queue-11a: read the SpO₂ candidate display toggle ONCE here (off the detached executor,
        // matching the other toggle reads above). When ON, each night's candidate mean (WHOOP:
        // `spo2_candidate_82`; Oura: ceiling@100 `0x6F`, see the per-day block below) is written to
        // metricSeries as "spo2_candidate" under the "-noop" device ID, so the Blood Oxygen tile can
        // surface it as a "strap estimate (unverified)" fallback. Default OFF per the derived-biosignal
        // rule (CLAUDE.md) — neither candidate is a validated calibration.
        let spo2CandidateDisplayOn = settings.spo2CandidateDisplay
        // Deliberate semantic invalidation seam. Bump only when unchanged inputs intentionally produce a
        // different score. Profile/toggle values are stored separately in a stable textual signature.
        // Preload stored fingerprints & persisted rows BEFORE resolving per-day windows, widened by ±1 day
        // around `[firstDay, lastDay]` so edge nights near a -8 h westward timezone jump never vanish and
        // each historical day retains its original captured `tzOffset`.
        let firstDay = Self.dayKeyBound(nowLocalMidnight, maxDays: maxDays, tzOffset: tzOffset)
        let lastDay = AnalyticsEngine.dayString(nowLocalMidnight, offsetSec: tzOffset)
        let preloadFromDay = HealthspanWindow.dayKey(firstDay, plus: -1)
        let preloadToDay = HealthspanWindow.dayKey(lastDay, plus: 1)
        guard let storedFingerprints = try? await store.dayScanFingerprints(deviceId: computedId, from: preloadFromDay, to: preloadToDay),
              let persistedRows = try? await store.dailyMetrics(deviceId: computedId, from: preloadFromDay, to: preloadToDay) else {
            host.diagnostic("score inputs unavailable", domain: nil)
            unfinishedPasses += 1
            return
        }
        let persistedRowsByDay = Dictionary(persistedRows.map { ($0.day, $0) }, uniquingKeysWith: { _, last in last })
        guard let storedDays = try? await StoredDays.read(rows: persistedRowsByDay, sleepInputs: sleepInputs, store: store,
                                                          computedId: computedId, from: now - (maxDays + 3) * 86_400, to: now) else {
            host.diagnostic("score inputs unavailable", domain: nil)
            unfinishedPasses += 1
            return
        }
        let resolvedTzByDay: [String: Int] = storedFingerprints.reduce(into: [:]) { out, entry in
            if let recorded = Self.recordedTzOffset(fromSemanticSignature: entry.value.semanticSignature) {
                out[entry.key] = recorded
            }
        }
        // Every night stored or imported before this pass, for the days that have none of their own. The scan puts the
        // nights it measures in their place.
        let nightsAround: NightsAround
        do {
            var own: [DailyMetric] = [], others: [DailyMetric] = []
            // The last one wins a day, and the strap in use goes first.
            for id in wearer.sourceIDs(for: .computed).reversed() {
                let rows = try await store.dailyMetrics(deviceId: id.value, from: "0000-01-01", to: "9999-12-31")
                if id.value == computedId { own = rows } else { others += rows }
            }
            let elsewhere = StoreReader.measuredResting(imported: hist, computed: others)
            nightsAround = NightsAround(byDay: elsewhere.merging(StoreReader.measuredResting(imported: [], computed: own)) { $1 },
                                        elsewhere: elsewhere)
        } catch {
            host.diagnostic("score inputs unavailable", domain: nil)
            unfinishedPasses += 1
            return
        }
        // Every day this pass will walk, in the same derivation the loop below uses, so the per-day
        // weight map is keyed identically to the days it is looked up by.
        let scanDayKeys = (0..<maxDays).map {
            Self.resolveScanDay(daysBefore: $0, nowLocalMidnight: nowLocalMidnight,
                                nowOffset: tzOffset, resolvedTzByDay: resolvedTzByDay).day
        }
        // Newest first, so `.first` is today and `.last` the window's oldest day.
        let newestScanDay = scanDayKeys.first ?? AnalyticsEngine.dayString(nowLocalMidnight,
                                                                          offsetSec: tzOffset)
        // ONE read of the weigh-in history (NOOP's own log unioned with Apple Health — `WeightSeries.merge`),
        // resolved to a weight per day before the detached loop and captured into it as a plain value. The
        // `+ 100` days match `EnergySeries`: the resolver is a 10-day EWMA with a 90-day carry, so it needs
        // history older than the scan window to answer for the window's first day.
        let weightObservations: [CausalWeightObservation] = await repo
            .weightSeries(days: max(maxDays + 100, 100))
            .compactMap { point in
                WeightSeries.date(forDay: point.day).map {
                    CausalWeightObservation(timestamp: Int($0.timeIntervalSince1970),
                                            weightKg: point.value,
                                            source: point.source == .manual ? .manual : .health)
                }
            }
        let profileWeightKg = up.weightKg
        let weightByDay = Self.weightByDay(days: scanDayKeys, observations: weightObservations,
                                           fallbackKg: profileWeightKg)
        // The max-HR override's effective-from history — see `hrmaxByDay`. Read whole (a handful of rows
        // however long the install has run), because resolving the window's OLDEST day needs the entry in
        // force before it, which by definition predates the window.
        let profileHrmax = profile.hrMaxOverride
        // R5-11: on an install whose wearer never set a max HR, a positive entry is a workout peak the app
        // forwarded (v0.2.0), not a setting. Those days score as unset, so their signatures move and they re-derive;
        // the zeros are stored only when the pass completes (below), every entry included, a future-dated one too.
        let healHrmaxJournal = settings.hrMaxNeverManual && profileHrmax == 0
        // The setting and the peaks are the wearer's, so both are read from every strap. Without them no day has its
        // own maximum heart rate, and a journal that looks empty would be written over: the pass ends.
        let storedHrmax: [MetricPoint], storedPeaks: [MetricPoint]
        do {
            storedHrmax = try await wearer.computedSeriesChecked(key: Self.hrmaxEffectiveKey, from: "0000-01-01",
                                                                 to: healHrmaxJournal ? "9999-12-31" : newestScanDay)
            storedPeaks = try await wearer.computedSeriesChecked(key: Self.workoutPeakKey, from: "0000-01-01",
                                                                 to: newestScanDay)
        } catch {
            host.diagnostic("score inputs unavailable", domain: nil)
            unfinishedPasses += 1
            return
        }
        var hrmaxJournal = storedHrmax.map { (day: $0.day, value: Int($0.value.rounded())) }
        var healedHrmaxToWrite: [MetricPoint] = []
        if healHrmaxJournal {
            healedHrmaxToWrite = hrmaxJournal.filter { $0.value > 0 }
                .map { MetricPoint(day: $0.day, key: Self.hrmaxEffectiveKey, value: 0) }
            hrmaxJournal = hrmaxJournal.filter { $0.day <= newestScanDay }.map { (day: $0.day, value: 0) }
        }
        // Seed once, at the OLDEST day this pass walks, with the value the install already has. Every day
        // then resolves to it, the signature stays byte-identical to the pass-global form it replaces, and
        // the changeover costs no re-derivation — unlike the weight fix, which had to pay for one.
        //
        // Afterwards: append when the setting no longer agrees with the newest entry. Written HERE rather
        // than from a Settings observer on purpose — an observer that misses a change (the app is killed
        // before it fires) would leave the new value never taking effect at all, while a comparison the
        // pass makes every time cannot. The cost is that the effective day is the day a pass NOTICES the
        // change: set it at 23:50 with no pass until tomorrow and the change day keeps the old value.
        var hrmaxToWrite: [MetricPoint] = []
        if hrmaxJournal.isEmpty {
            let seedDay = scanDayKeys.last ?? newestScanDay
            hrmaxJournal = [(day: seedDay, value: profileHrmax)]
            hrmaxToWrite = [MetricPoint(day: seedDay, key: Self.hrmaxEffectiveKey,
                                        value: Double(profileHrmax))]
        } else if hrmaxJournal.max(by: { $0.day < $1.day })?.value != profileHrmax {
            hrmaxJournal.append((day: newestScanDay, value: profileHrmax))
            hrmaxToWrite = [MetricPoint(day: newestScanDay, key: Self.hrmaxEffectiveKey,
                                        value: Double(profileHrmax))]
        }
        if !hrmaxToWrite.isEmpty {
            _ = try? await store.upsertMetricSeries(hrmaxToWrite, deviceId: computedId)
        }
        let hrmaxByDay = Self.hrmaxByDay(days: scanDayKeys, journal: hrmaxJournal,
                                         fallback: profileHrmax)
        // #2438 step 0: the level each day is scored with, measured from the workout peaks of the days
        // BEFORE it (`MaxHeartRate.measuredLevels`). Read whole like the journal: a day's level can rest on
        // peaks up to `MaxHeartRate.windowDays` before the window and on a level confirmed long before that.
        let workoutPeaks = storedPeaks.reduce(into: [String: Double]()) { $0[$1.day] = $1.value }
        let measuredByDay = MaxHeartRate.measuredLevels(days: scanDayKeys, peaks: workoutPeaks,
                                                        age: Double(profile.age))
        let maxHRByDay = scanDayKeys.reduce(into: [String: MaxHeartRate.Resolved]()) { out, day in
            out[day] = MaxHeartRate.resolve(overrideBpm: hrmaxByDay[day] ?? profileHrmax, age: Double(profile.age),
                                            measured: measuredByDay[day]?.bpm)
        }
        // Today's level for the readers outside the pass (profile, zones, live Effort, coach, Settings).
        host.store(measuredByDay[newestScanDay]?.stored, forKey: MaxHeartRate.measuredLevelKey)
        // #2438 step 1: the recorded and imported workouts of the window, read once. Each day's Effort
        // counts heart rate below 50 % HRR only inside them and inside the bouts that day detects.
        let effortWorkoutSpans = await Self.effortWorkoutSpans(
            services: repo, from: nowLocalMidnight - (maxDays + 2) * 86_400, to: nowLocalMidnight + 2 * 86_400)
        // Workouts are an Effort input since AI-32, and nothing in a day's input revision sees them: a workout
        // imported from Apple Health, Hevy or a file after its day was scored left the day reused with the old
        // Effort. Each day's workout time and dismissals go into its signature instead.
        let workoutSignatureByDay = (0..<maxDays).reduce(into: [String: String]()) { out, offset in
            let resolved = Self.resolveScanDay(daysBefore: offset, nowLocalMidnight: nowLocalMidnight,
                                               nowOffset: tzOffset, resolvedTzByDay: resolvedTzByDay)
            out[resolved.day] = Self.effortWorkoutSignature(
                day: GooseDay(iso: resolved.day)?.ranges ?? [], spans: effortWorkoutSpans, dismissed: dismissedBouts)
        }
        // Lab (#2438): the load rated strength sessions add to the day they start on. A day's value is part of
        // its signature, so rating a session or turning the switch re-derives exactly the days it moves.
        let strengthSessions: [StrengthEffort.Session] = settings.effortStrengthBonus
            ? await StrengthEffort.read(services: repo, store: store,
                                        from: nowLocalMidnight - (maxDays + 2) * 86_400,
                                        to: nowLocalMidnight + 2 * 86_400)
            : []
        let strengthLoadByDay = Self.strengthLoadByDay(strengthSessions)
        // `weight` and `hrmax` are deliberately NOT in these two lists — both are per DAY, spliced in by
        // `semanticSignature(forDay:)` below. Everything that remains is genuinely pass-global: it holds
        // for every day in the window or for none, which is what makes a single miss on one of these
        // explain the whole window at once.
        //
        // Split in two rather than appended, so `hrmax` keeps its EXACT position in the string. The
        // signature is compared as raw text, so moving a field to the end would change every day's
        // signature and cost the full re-derivation this change exists to avoid. (`semanticSignatureDiff`
        // parses into a dictionary and is order-blind, so only the match is sensitive to this — which is
        // precisely the half that is easy to get wrong unnoticed.)
        let semanticSignatureHead = [
            "height=\(profile.heightCm.bitPattern)",
            "age=\(profile.age)",
            "sex=\(String(describing: profile.sex))",
        ].joined(separator: "|")
        let stepTicksSignature = "stepTicks=\(profile.stepTicksPerStep.bitPattern)"
        let semanticSignatureTail = [
            // A day scored by another recipe is never reused, so a rebuild that was cut off goes on where it stopped and
            // the recent days follow a new recipe with the first pass, rebuild or not.
            "recipe=\(AnalysisRecipe.currentVersion)",
            "sleepMethod=\(settings.sleepStagerMethod.rawValue)",
            "motionAwareWake=\(settings.motionAwareWake ? 1 : 0)",
            "deepHrv=\(deepHrvWindow ? 1 : 0)",
            "spo2Candidate=\(spo2CandidateDisplayOn ? 1 : 0)",
            // The Effort recipe each computed day was scored with (`strain_recipe`): moving it re-derives every day
            // with raw heart rate once (`CoreAnalysis` recipe pass) and never an imported row. v1 wrote `curve2438`.
            "effortMethod=\(StrainScorer.effortRecipeId)",
            "hrvEpoch=\(hrvEpoch)",
            "recoveryEpoch=\(recoveryEpoch)",
        ].joined(separator: "|")
        // The signature a day is COMPARED against and the one it is WRITTEN with have to come from here,
        // both of them, and both add `restingMark` to it. They already had to agree; now that `hrmax`/`tz`/`weight` vary by day, a second
        // copy of this assembly would fail silently. `tz=\(dayTzOffset)` stays in its exact pipe position.
        let semanticSignature: @Sendable (String, Int, Int, Int) -> String = { day, dayTzOffset, from, to in
            "\(semanticSignatureHead)|hrmax=\(hrmaxByDay[day] ?? profileHrmax)"
                + "/\(maxHRByDay[day]?.wholeBpm ?? 0)|\(stepTicksSignature)"
                + "|tz=\(dayTzOffset)|\(semanticSignatureTail)"
                + "|sleepEdits=\(sleepInputs.signature(day: day, from: from, to: to))"
                + "|weight=\((weightByDay[day] ?? profileWeightKg).bitPattern)"
                // Only on a day with strength load, so every other day keeps its signature.
                + (strengthLoadByDay[day].map { "|strength=\($0.bitPattern)" } ?? "")
                // Only on a day with workout time or a dismissed bout, likewise.
                + (workoutSignatureByDay[day].map { "|workouts=\($0)" } ?? "")
        }
        // Per-day reuse preconditions (`storedFingerprints`, `persistedRowsByDay`, `resolvedTzByDay`)
        // were preloaded above across `[preloadFromDay, preloadToDay]` before constructing day signatures.
        let reuseAllowed = allowDayReuse
        // The learned traits THIS pass will score with, quantised once. A reused day must have been
        // scored against the same ones — they feed `analyzeDay` and therefore the stored Rest score, and
        // no amount of raw-input matching can see them move.
        let traitSignature: @Sendable (String) -> DayScanFingerprint.TraitSignature = { day in
            let inputs = restInputs(day)
            return DayScanFingerprint.TraitSignature(consistency: inputs.consistency, needHours: inputs.needHours,
                                                     midsleepSec: habitualMidsleepSec)
        }
        // Per-day progress out of the detached loop. `self` is captured WEAKLY and touched only inside the
        // main-actor hop — the loop body itself still reads nothing isolated, which is the invariant FIX 1
        // above depends on. The hop is one `Task` per day (~15 s apart), so it cannot contend with the scan.
        let publishScanStep: @Sendable (Int, Int) -> Void = { [weak self] completedDays, reusedSoFar in
            Task { @MainActor in
                self?.noteAnalysisProgress(AnalysisProgress(stage: .scanning,
                                                            completedDays: completedDays,
                                                            reusedDays: reusedSoFar,
                                                            totalDays: maxDays,
                                                            startedAt: progressStartedAt,
                                                            lastStepAt: Date(),
                                                            startedUptime: progressStartedUptime))
            }
        }
        let nightInputs = NightScoringInputs(settings: settings, sleepInputs: sleepInputs, up: up,
                                             baselines1: baselines1, regDevices: regDevices,
                                             activeWhoop5RR: activeWhoop5RR, nowLocalMidnight: nowLocalMidnight,
                                             habitualMidsleepSec: habitualMidsleepSec, restInputs: restInputs,
                                             computedId: computedId, sleepTraceActive: sleepTraceActive,
                                             hrvTraceActive: hrvTraceActive, deepHrvWindow: deepHrvWindow,
                                             spo2CandidateDisplayOn: spo2CandidateDisplayOn,
                                             nightsAround: nightsAround)
        let batch = await scanWindow(store: store, host: host, abandon: abandon, maxDays: maxDays, now: now,
                                     registry: registry, regDevices: regDevices, regActiveId: regActiveId,
                                     ownerFallbackId: ownerFallbackId, tzOffset: tzOffset,
                                     nowLocalMidnight: nowLocalMidnight, scoringVersion: scoringVersion,
                                     persistedRowsByDay: persistedRowsByDay, storedDays: storedDays,
                                     storedFingerprints: storedFingerprints, resolvedTzByDay: resolvedTzByDay,
                                     affectedUTCInterval: affectedUTCInterval,
                                     semanticSignature: semanticSignature, traitSignature: traitSignature,
                                     reuseAllowed: reuseAllowed, publishScanStep: publishScanStep,
                                     nightInputs: nightInputs)

        guard let (scanned, skippedDayLines, reusedDays, reuseMissesByDay, firstSemanticMismatch, keptDays) = batch else {
            host.diagnostic("score inputs unavailable", domain: nil)
            unfinishedPasses += 1
            return
        }

        // #1538: the pass after the day loop was never measured. The cost line above brackets the loop and
        // is emitted the moment it returns, so a pass whose time went somewhere later reported a small
        // prep/score and no account of the rest — which is where the steps calibration was re-folding sixty
        // days of gravity every pass, unseen. Stamp each phase as it completes; `AnalysisPhaseTally` renders
        // them in execution order beside `re-score: done`. `Date()` matches the clock the loop's own tally
        // uses, and the formatter floors a backwards clock step at zero.
        var postLoopPhases: [(name: String, seconds: Double)] = []
        var postLoopMark = Date()
        func markPostLoopPhase(_ name: String) {
            let now = Date()
            postLoopPhases.append((name: name, seconds: now.timeIntervalSince(postLoopMark)))
            postLoopMark = now
        }

        // From here on every score takes its resting rate from the nights as this pass leaves them.
        let restingNights = nightsAround.replacing(scanned.map(\.result.daily)).byDay
        guard var replay = await replayNights(store: store, computedId: computedId, maxDays: maxDays,
                                              progressStartedAt: progressStartedAt, scanned: scanned,
                                              skippedDayLines: skippedDayLines, reusedDays: reusedDays, keptDays: keptDays,
                                              storedFingerprints: storedFingerprints,
                                              persistedRowsByDay: persistedRowsByDay,
                                              reuseMissesByDay: reuseMissesByDay,
                                              firstSemanticMismatch: firstSemanticMismatch) else {
            unfinishedPasses += 1
            return
        }
        markPostLoopPhase("dayReplay")
        let oldestDay = AnalyticsEngine.dayString(nowLocalMidnight - (maxDays - 1) * 86_400,
                                                  offsetSec: tzOffset)
        let newestDay = AnalyticsEngine.dayString(nowLocalMidnight, offsetSec: tzOffset)
        guard let baselineReplay = await prepareChargeBaselines(store: store, settings: settings,
                                                                oldestDay: oldestDay, newestDay: newestDay,
                                                                hist: hist, hrvEpoch: hrvEpoch,
                                                                recoveryEpoch: recoveryEpoch,
                                                                wearer: wearer, replay: replay) else { return }

        guard var window = await scoreWindow(store: store, settings: settings, computedId: computedId,
                                             regDevices: regDevices, regActiveId: regActiveId, maxDays: maxDays,
                                             now: now, nowLocalMidnight: nowLocalMidnight, tzOffset: tzOffset,
                                             oldestDay: oldestDay, newestDay: newestDay, hist: hist, up: up,
                                             hrvEpoch: hrvEpoch, recoveryEpoch: recoveryEpoch,
                                             sleepInputs: sleepInputs, habitualMidsleepSec: habitualMidsleepSec,
                                             restInputs: restInputs, deepHrvWindow: deepHrvWindow,
                                             stepsTraceActive: stepsTraceActive, resolvedTzByDay: resolvedTzByDay,
                                             maxHRByDay: maxHRByDay, weightByDay: weightByDay,
                                             restingNights: restingNights,
                                             effortWorkoutSpans: effortWorkoutSpans,
                                             strengthSessions: strengthSessions, dismissedBouts: dismissedBouts,
                                             scanned: scanned, replay: replay, baselineReplay: baselineReplay,
                                             markPostLoopPhase: markPostLoopPhase) else { return }

        guard let foldedDays = await foldWearableImportRecoveries(
            store: store,
            oldestDay: oldestDay,
            newestDay: newestDay,
            restInputs: restInputs,
            replay: &replay,
            window: &window
        ) else { return }

        if abandon.isRaised {
            host.diagnostic("re-score: dropped before its writes, writing nothing: a data delete is waiting "
                            + "and re-scores when done", domain: nil)
            return
        }

        let hasStayingCandidates = keptDays.contains { $0.seen != nil }
        if window.dailies.isEmpty,
           !hasStayingCandidates,
           window.cachedSleep.isEmpty,
           window.backfills.isEmpty,
           storedDays.folded.isEmpty,
           activeRebuildPublicationContext == nil {
            if !healedHrmaxToWrite.isEmpty {
                _ = try? await store.upsertMetricSeries(healedHrmaxToWrite, deviceId: computedId)
            }
            publishResults(window.out)
            return
        }

        guard let healedSleepOverlaps = await persistAndHealSleep(store: store, settings: settings,
                                                                  computedId: computedId, now: now,
                                                                  maxDays: maxDays,
                                                                  windowStart: window.windowStart,
                                                                  sleepInputs: sleepInputs,
                                                                  scoredNights: replay.scoredNights,
                                                                  regDevices: regDevices,
                                                                  resolvedTzByDay: resolvedTzByDay,
                                                                  scanned: scanned,
                                                                  scannedDays: replay.scannedDays,
                                                                  cachedSleep: window.cachedSleep,
                                                                  sleepSidecarsByStart: window.sleepSidecarsByStart,
                                                                  editedRows: window.editedRows,
                                                                  markPostLoopPhase: markPostLoopPhase) else { return }
        // #1735/#2187: never delete/reinsert legacy detected history during scoring. A disabled toggle,
        // rescoring pass, missing stream or failed insert must not erase a workout the user already saw.
        // #510: still write back what an analytics bout filled in on real (manual/imported) rows, one write
        // per owning deviceId. The day of a bout whose workout did not get its figures is read again by the next pass.
        var daysToReadAgain = Set<String>()
        for (devId, fills) in Dictionary(grouping: window.backfills, by: \.deviceId) {
            do {
                let kept = try await store.keepWorkedOut(fills.map(\.workout), deviceId: devId)
                if kept.count < fills.count { unfinishedPasses += 1 }
                daysToReadAgain.formUnion(fills.filter { !kept.contains($0.workout) }.map(\.day))
            } catch {
                host.diagnostic("workout figures not saved: \(error)", domain: .workouts)
                unfinishedPasses += 1
                daysToReadAgain.formUnion(fills.map(\.day))
            }
        }

        guard let publication = await persistScoreWindow(
            store: store,
            settings: settings,
            wearer: wearer,
            computedId: computedId,
            oldestDay: oldestDay,
            newestDay: newestDay,
            tzOffset: tzOffset,
            now: now,
            nowLocalMidnight: nowLocalMidnight,
            scoringVersion: scoringVersion,
            scanDayKeys: scanDayKeys,
            ownerFallbackId: ownerFallbackId,
            registry: registry,
            regDevices: regDevices,
            regActiveId: regActiveId,
            resolvedTzByDay: resolvedTzByDay,
            storedFingerprints: storedFingerprints,
            keptDays: keptDays,
            foldedDays: foldedDays,
            daysToReadAgain: daysToReadAgain,
            traitSignature: traitSignature,
            abandon: abandon,
            hrvEpoch: hrvEpoch,
            recoveryEpoch: recoveryEpoch,
            healedHrmaxToWrite: healedHrmaxToWrite,
            scanned: scanned,
            storedDays: storedDays,
            replay: &replay,
            window: &window,
            chargeBaselines: baselineReplay.chargeBaselines,
            allowDayReuse: allowDayReuse,
            markPostLoopPhase: markPostLoopPhase
        ) else { return }

        await persistStepEstimates(store: store, computedId: computedId, newestDay: newestDay, registry: registry,
                                   regDevices: regDevices, regActiveId: regActiveId,
                                   stepsTraceActive: stepsTraceActive, dailies: window.dailies)
        markPostLoopPhase("steps")
        markPostLoopPhase("sleepHeal")
        // #137: a manually-started workout is scored from sparse live HR at save time , near-zero
        // calories/strain on a 5/MG. Now that offloaded HR may cover the window, re-score the
        // under-sampled ones from that denser data.
        // #950: against the wearer's MEASURED resting HR of the workout's own day, the nights of this pass included, so
        // a workout's Effort and its day's are taken against the same rate.
        let nightsNow = restingNights.merging(
            StoreReader.measuredResting(imported: [], computed: window.dailies)) { _, new in new }
        // The analytics profile, so a rescored session's basal share is the wearer's chosen formula,
        // as the live save and the day model price it.
        await rescoreManualWorkouts(store: store, profile: profile.analyticsProfile(),
                                    restingByDay: nightsNow, allowDayReuse: allowDayReuse,
                                    reusedDays: replay.reusedDaySet, now: now)

        // Fork: healthspan age, experimental and off by default (DailyAnalysis+Healthspan.swift). Here, after
        // this pass stored its sleep sessions and step estimates, so the newest night's consistency and a WHOOP
        // 4.0's newest estimated day count in this pass rather than the next; before the refresh below, so the
        // AgeLess screen reloads with them.
        if settings.healthspan {
            let manualVO2 = profile.enteredVO2max()
            let bodyFat = await cachedHealthspanBodyFat(store: store, allowDayReuse: allowDayReuse,
                                                        newestDay: newestDay)
            // A first run writes weeks back a year, each reading six months of VO₂max; later runs only the
            // pass window's weeks. Steps reach one more week back, to the first window's oldest day.
            let firstRun = (try? await Self.healthspanHasHistory(wearer: wearer, newestDay: newestDay)) == false
            let lookback = (firstRun ? 365 : maxDays + 7) + HealthspanWindow.ageWindowDays
            let longSessions = await repo.agelessLongSessions(days: lookback)
            let stepsFrom = HealthspanWindow.dayKey(newestDay, plus: -(lookback + 7))
            let steps = Dictionary(await repo.resolvedSteps(from: stepsFrom, to: newestDay).values
                .map { ($0.day, $0.value) }, uniquingKeysWith: { first, _ in first })
            await runHealthspanPassIncremental(wearer: wearer, computedId: computedId,
                                               age: profile.age, sex: profile.sex, hrMaxOverride: profile.hrMaxOverride,
                                               measuredMaxHR: measuredMaxHeartRate,
                                               oldestDay: oldestDay, newestDay: newestDay, tzOffset: tzOffset,
                                               manualVO2max: manualVO2, longSessions: longSessions, bodyFat: bodyFat,
                                               steps: steps, allowDayReuse: allowDayReuse, reusedDays: replay.reusedDaySet)
        }
        markPostLoopPhase("ageless")

        publishResults(window.out)

        // Reload the dashboard caches so the freshly computed scores show up immediately. A heal-only
        // pass (#899 dedup deleted stale session rows but no daily changed) must refresh too, so the
        // Sleep tab stops showing the removed duplicates right away.
        if !window.dailies.isEmpty || healedSleepOverlaps { await repo.refresh(days: 120) }

        let persistedDays = publication.persistedDays
        let committedScanFingerprintCount = publication.scanFingerprintsCount

        markPostLoopPhase("activity")
        // Activity detection (plan blocks 5 and 6): the recent days' suggestions, stored for the Today prompt,
        // the inbox, the logging sheet and notifications. Shown, never scored; off unless the wearer turned it on.
        if host.storedBool(ActivitySuggestions.enabledKey),
           let found = try? await ActivitySuggestions.refresh(store: store, deviceId: deviceId, computedId: computedId,
                                                              hrMax: maxHeartRateToday.wholeBpm, now: now),
           window.workoutsTraceActive {
            let spans = found.map { ActivityDetectionScore.Span(start: $0.start, end: $0.end) }
            let matched = ActivityDetectionScore.match(candidates: spans, labels: window.activityShadowLabels)
            for (i, c) in found.enumerated() {
                host.diagnostic(ActivityDetectionScore.shadowLine(
                    day: GooseDay(of: c.start).iso, track: c.track.rawValue,
                    ruleVersion: ActivityCandidates.ruleVersion, span: spans[i], avgBpm: c.avgBpm ?? 0,
                    matchedKind: matched[i].map { window.activityShadowLabels[$0].kind }), domain: .workouts)
            }
        }

        markPostLoopPhase("workouts")
        // Fork: a workout recorded while the strap link was down was saved without heart rate; once a sync
        // has brought the strap's own trace for it, its average, peak and Effort come from that trace
        // (`Repository.fillRecordedWorkoutHeartRate`). On partial dirty passes, skip immutable clean-day
        // workouts that already have persisted fills (or were already checked on this retained engine).
        let registeredWhoopIds = regDevices.filter {
            $0.brand.caseInsensitiveCompare("WHOOP") == .orderedSame
        }.map(\.id)
        await fillRecordedWorkoutHeartRateIncremental(
            store: store, activeStrapId: regActiveId, registeredWhoopIds: registeredWhoopIds,
            from: nowLocalMidnight - maxDays * 86_400, to: now + 86_400,
            allowDayReuse: allowDayReuse, reusedDays: replay.reusedDaySet)
        // #836/#sleep-sync: record the complete raw-analysis fingerprint this run scored against, so a later
        // NON-forced tick can short-circuit while it's unchanged. Written ONLY at the end of a completed run (never on an
        // early guard-return), so an interrupted/failed run can't advance the watermark past unscored data.
        // A pass about a span leaves the days outside it alone, also when they have new data, so it certifies nothing.
        if certifies(since: unfinishedBefore), !wmKey.isEmpty, affectedUTCInterval == nil, committedScanFingerprintCount == scanned.count {
            var learnedInputsMoved = false
            if replay.scannedDays.contains(where: { $0 < newestScanDay }) {
                guard let learned = await input({ try await Self.computeHabitualSleep(
                    store: store, deviceIds: (wearer.sourceIDs(for: .raw) + wearer.sourceIDs(for: .computed)).map(\.value),
                    windowStart: learningWindowStart, windowEnd: now, finishedBefore: nowLocalMidnight,
                    offsetSec: tzOffset, nightsLookbackDays: AnalyticsEngine.Rest.needWindowDays,
                    dismissedSleep: sleepInputs.dismissals)
                }) else { return }
                learnedInputsMoved = persistedDays.contains { day in
                    let inputs = AnalyticsEngine.Rest.inputs(forDay: day, nights: learned.nights, age: sleepAge)
                    return DayScanFingerprint.TraitSignature(consistency: inputs.consistency, needHours: inputs.needHours,
                                                             midsleepSec: learned.midsleepSec) != traitSignature(day)
                }
            }
            // A cold scan can create the history it needed. Do not certify its old learned inputs.
            host.store(learnedInputsMoved ? nil : wmKey, forKey: Self.analyzeWatermarkKey)
        }
        if !healedHrmaxToWrite.isEmpty, committedScanFingerprintCount == scanned.count {
            _ = try? await store.upsertMetricSeries(healedHrmaxToWrite, deviceId: computedId)
        }
        markPostLoopPhase("tail")
        host.diagnostic(AnalysisPhaseTally.logLine(scope: "postLoop", postLoopPhases), domain: nil)
        // #1538: clear the started-mark and bank how long a COMPLETED pass costs on this install. The
        // measurement is what lets `RescoreBackgroundPolicy` tell an install that finishes comfortably in a
        // background wake from one that never could, instead of guessing from a constant — the cost varies
        // by more than an order of magnitude with history size.
        let elapsed = Double(DispatchTime.now().uptimeNanoseconds &- reScoreStart) / 1_000_000_000
        let passReport = host.passDidFinish(passTicket, elapsedSeconds: elapsed)
        host.diagnostic(passReport.costLine, domain: nil)
        if !passReport.settled {
            host.diagnostic("re-score: completed, but a newer rescore request remains owed (#1681)", domain: nil)
        }
        host.diagnostic("re-score: done — scored \(replay.scoredNights.count) night(s) in \(Int(elapsed * 1000)) ms (#1005)", domain: nil)
    }
}
