import Foundation
import WhoopProtocol
import WhoopStore
import StrandAnalytics

extension DailyAnalysis {
    struct ScoredWindow {
        var out: [Computed]
        var dailies: [DailyMetric]
        let cachedSleep: [CachedSleepSession]
        let backfills: [WorkoutBackfill]
        var restPoints: [MetricPoint]
        let chargePoints: [MetricPoint]
        let sleepProvPoints: [MetricPoint]
        let sleepSidecarsByStart: [Int: String]
        let activeChargeModel: ChargeModelVersion
        let editedRows: [CachedSleepSession]
        let windowStart: Int
        let importedWhoopDays: Set<String>
        let workoutsTraceActive: Bool
        let activityShadowLabels: [ActivityDetectionScore.Label]
    }

    func scoreWindow(store: WhoopStore, settings: AnalysisSettings, computedId: String, regDevices: [PairedDevice],
                     regActiveId: String, maxDays: Int, now: Int, nowLocalMidnight: Int, tzOffset: Int,
                     oldestDay: String, newestDay: String, hist: [DailyMetric], up: UserProfile, hrvEpoch: Double,
                     recoveryEpoch: Double, sleepInputs: SleepAnalysisInputs, habitualMidsleepSec: Int?,
                     restInputs: (String) -> AnalyticsEngine.Rest.Inputs, deepHrvWindow: Bool,
                     stepsTraceActive: Bool, resolvedTzByDay: [String: Int],
                     maxHRByDay: [String: MaxHeartRate.Resolved], weightByDay: [String: Double],
                     restingNights: [String: Double],
                     effortWorkoutSpans: [Range<Int>],
                     strengthSessions: [StrengthEffort.Session], dismissedBouts: [Range<Int>], scanned: [DayScan],
                     replay: ReplayedNights, baselineReplay: ChargeBaselineReplay,
                     markPostLoopPhase: (String) -> Void) async -> ScoredWindow? {
        let scoredNights = replay.scoredNights
        let readOwnerByDay = replay.readOwnerByDay
        let resolvedScoreOwnerByDay = replay.resolvedScoreOwnerByDay
        let spo2CandidateByDay = replay.spo2CandidateByDay
        let hrvOverCountByDay = replay.hrvOverCountByDay
        let primarySessionRHRByDay = replay.primarySessionRHRByDay
        let primarySessionRHRCoverageByDay = replay.primarySessionRHRCoverageByDay
        let reusedDaySet = replay.reusedDaySet
        let journalReader = baselineReplay.journalReader
        let userLoggedFeverDays = baselineReplay.userLoggedFeverDays
        let allOwnNightInputs = baselineReplay.allOwnNightInputs
        let chargeBaselines = baselineReplay.chargeBaselines

        // Real (non-detected) workouts in the scored window, used to de-duplicate detected bouts so a
        // user who BOTH has real sessions AND wears the strap doesn't see the same session twice (the
        // per-day merge precedence does not cover the workout table). This covers BOTH directions of
        // the cross-source duplicate (#107): the strap source carries imported WHOOP rows AND manual /
        // re-labelled rows (both written under `deviceId`), and apple-health carries Health imports ,
        // a detected bout overlapping ANY of them is skipped below. Port of the Android dedup block.
        // (`computedId` is bound once above, before the off-actor scan loop.)
        let windowStart = now - maxDays * 86_400 - StreamReadCap.lookbackSeconds
        guard let realWorkouts = await input({
            try await store.workouts(deviceId: deviceId, from: windowStart, to: now, limit: 100_000)
                + store.workouts(deviceId: "apple-health", from: windowStart, to: now, limit: 100_000)
        }) else { return nil }

        markPostLoopPhase("baselines")
        // ── Pass 2: re-score ONLY recovery against the now-seeded baseline (cheap, baseline-dependent);
        // every other field was computed once in pass 1. Recovery stays nil until the HRV baseline is
        // usable (≥ minNightsSeed valid nights) , honest cold-start, via RecoveryScorer's usable gate.
        var out: [Computed] = []
        var dailies: [DailyMetric] = []
        var cachedSleep: [CachedSleepSession] = []
        // #510: backfilled fields for a REAL (non-detected) row a dropped bout collided with, grouped by
        // the deviceId it must be upserted under (see the collision branch below). The detector remains an
        // analytics/enrichment input, but the opt-in confirmation card is now the only creator of a new
        // visible workout; legacy `sport="detected"` rows are preserved rather than reconciled here.
        var backfills: [WorkoutBackfill] = []
        // Rest composite (0–100) per computed night, persisted as the `sleep_performance` metric
        // series so the dashboard's Rest score reflects the new composite, not raw efficiency.
        var restPoints: [MetricPoint] = []
        // W5.4 (#68): Charge provenance & shadow challenger metricSeries points, kept strictly
        // separate from `restPoints` so no per-key `scoreInputProvenance` rows are minted.
        var chargePoints: [MetricPoint] = []
        // W5.3 (#67): Sleep provenance Lane A points + Lane B sidecars (zero migrations).
        var sleepProvPoints: [MetricPoint] = []
        var sleepSidecarsByStart: [Int: String] = [:]
        let freshSleepProvByDay: [String: SleepProvenanceBuilder.Built] = Dictionary(
            scanned.compactMap { scan in scan.sleepProvBuilt.map { (scan.result.daily.day, $0) } },
            uniquingKeysWith: { _, b in b }
        )
        guard let storedSleepProvByDay: [String: [MetricPoint]] = await input({
            try await store.metricPointsByDay(
                deviceId: computedId,
                keys: SleepProvenanceKeys.all,
                from: oldestDay,
                to: newestDay
            )
        }) else { return nil }
        let activeChargeModel = ChargeModelVersion.shippedDefault
        let chargeToday = StoreReader.localDayKey(Date(timeIntervalSince1970: Double(now)))
        let hrvEpochDayStr: String? = hrvEpoch > 0
            ? ChargeProvenanceKeys.isoDay(fromEpochDay: Int(floor(hrvEpoch / 86_400.0)))
            : nil
        let recEpochDayStr: String? = recoveryEpoch > 0
            ? ChargeProvenanceKeys.isoDay(fromEpochDay: Int(floor(recoveryEpoch / 86_400.0)))
            : nil
        // Reuse already-persisted W5.2 / #1118 evidence for reused days; freshly scanned days win.
        var hrvWindowsByDay: [String: Int] = [:]
        guard let storedReusedSleepSessions: [CachedSleepSession] = await input({
            guard !reusedDaySet.isEmpty else { return [] }
            return try await store.sleepSessions(deviceId: computedId, from: windowStart, to: now, limit: 100_000)
        }) else { return nil }
        // How many windows each night's figures rest on. A reused day keeps what was counted when it was scored. A day
        // without an entry was not counted, and that is not zero.
        guard var nightReadingsByDay = await input({
            try await NightReadings.stored(store: store, deviceId: computedId, from: oldestDay, to: newestDay)
                .filter { reusedDaySet.contains($0.key) }
        }) else { return nil }
        /// What was stored beside the scores of these days under `key`. A reused day is written again with it.
        func evidence(_ key: String) async -> [MetricPoint]? {
            await input { try await store.metricSeries(deviceId: computedId, key: key, from: oldestDay, to: newestDay) }
        }
        guard let storedReasons = await evidence("charge_reason"), let storedLowCauses = await evidence("charge_low_causes"),
              let storedValidWindows = await evidence("hrv_lt_windows_valid"), let storedArtefacts = await evidence("hrv_lt_artefact_frac"),
              let storedOvercounts = await evidence("hrv_rr_overcount") else { return nil }
        for scan in scanned { nightReadingsByDay[scan.result.daily.day] = scan.result.nightReadings }
        var hrvCorrFracByDay: [String: Double] = [:]
        var storedOvercountByDay: [String: Bool] = [:]
        let reusedOvercountRefusals = Set(storedReasons
            .filter { $0.value == Double(ChargeReason.hrvRefusedOvercount.rawValue) }.map(\.day))
        let freshOvercountRefusals = Set(scanned.filter { $0.result.mainHrvRefusedOvercount }.map { $0.result.daily.day })
        let freshEstimatedResp = Set(scanned.filter { $0.result.respEstimatedFromRr }.map { $0.result.daily.day })
        let reusedEstimatedResp = Set(storedLowCauses.compactMap { pt -> String? in
            guard let mask = Int(exactly: pt.value), (mask & LowConfidenceCauses.respEstimated) != 0 else { return nil }
            return pt.day
        })
        for pt in storedValidWindows {
            if let count = Int(exactly: pt.value), count >= 0 {
                hrvWindowsByDay[pt.day] = count
            }
        }
        for pt in storedArtefacts {
            hrvCorrFracByDay[pt.day] = pt.value
        }
        for pt in storedOvercounts {
            storedOvercountByDay[pt.day] = pt.value >= 0.5
        }
        for scan in scanned {
            let d = scan.result.daily.day
            if let vs = scan.vitalsShadow {
                hrvWindowsByDay[d] = vs.audit.windowsValid
                hrvCorrFracByDay[d] = vs.audit.artefactFraction
            }
            if let oc = scan.hrvOverCounted {
                storedOvercountByDay[d] = oc
            }
        }
        // User-corrected sleep windows override the detected sleep when scoring a day's sleep aggregates,
        // so Rest + recovery honor the edit , not just the Sleep tab's session view. An edited block
        // substitutes its detected twin (matched by the stable detected startTs) before totals recompute.
        // Scope (#318): this only covers the COMPUTED ("-noop") source , the days noop scores itself. An
        // edit to an IMPORTED (WHOOP-export) night updates the displayed session, but its dashboard
        // recovery/performance come verbatim from the export and are NOT recomputed here (we don't
        // reproduce WHOOP's cloud scoring). That's an accepted limitation, documented on the PR.
        // Read locked edits before scoring; the Android host does not restage committed edits here.
        let editedRows = await repo.selfHealEditedStages(from: windowStart, to: now,
                                                         unchangedDays: reusedDaySet,
                                                         tzOffsetSeconds: tzOffset)
            .filter { !sleepInputs.suppresses($0) }
        markPostLoopPhase("selfHeal")
        let (straps, heartRateOwners) = Self.activityOwners(devices: regDevices, activeId: regActiveId)
        // What was done on a day reads only when each workout began and ended, so the display-only Avg/Max-HR reconcile is skipped:
        // it cost one HR-window query per workout, measured at 17 s of a cold pass, and returns rows with the same bounds either way.
        let activityWorkouts = await repo.workoutRows(days: maxDays + 2, reconcileHrCap: 0)
        markPostLoopPhase("dayActivityRows")
        let activityTrace = DayActivityTraceBuffer()
        let activityTraceSink: (@Sendable (String) -> Void)?
        if stepsTraceActive { activityTraceSink = { activityTrace.append($0) } } else { activityTraceSink = nil }
        var activityInputs = DayActivityWorker.Inputs(straps: straps, heartRateOwners: heartRateOwners, workouts: activityWorkouts,
                                                      effortWorkoutSpans: effortWorkoutSpans, profile: up, maxHRByDay: maxHRByDay,
                                                      now: now)
        activityInputs.dismissedBouts = dismissedBouts
        activityInputs.strengthSessions = strengthSessions
        activityInputs.editedSleeps = editedRows
        activityInputs.weightByDay = weightByDay
        // The nights this pass has just measured count for the days around them.
        activityInputs.restingByDay = restingNights
        // The ceiling each day's energy model used, so a detected bout's calories (which backfill real rows without energy) are priced
        // on the curve the day's workouts are.
        activityInputs.peakMETByDay = await repo.energyPeakMETByDay(fromDay: oldestDay, toDay: newestDay)
        var activityDays: [DayActivityWorker.Day] = scoredNights.map { night in
            let isReused = reusedDaySet.contains(night.daily.day)
            return DayActivityWorker.Day(row: night.daily, sleeps: isReused ? nil : night.cachedSleep,
                                         owner: resolvedScoreOwnerByDay[night.daily.day] ?? regActiveId, isRead: !isReused)
        }
        for kept in replay.keptDays {
            activityDays.append(.init(row: kept.row, sleeps: nil, owner: kept.seen?.owner ?? regActiveId, isRead: kept.seen != nil,
                                      stays: true))
        }
        await dayActivityWorker.forget(before: oldestDay)
        // What could not be read is not absent. The pass ends here, and its days keep their strain, steps and energy: figures of a part
        // of the readings would take their place.
        guard let activities = try? await dayActivityWorker.measure(activityDays, with: activityInputs, store: store,
                                                                    trace: activityTraceSink)
        else { unfinishedPasses += 1; return nil }
        guard !Task.isCancelled else { return nil }
        for line in activityTrace.lines { host.diagnostic(line, domain: .steps) }
        markPostLoopPhase("dayActivity")
        // #299: `editsByStart` is now built PER DAY inside the scoring loop (scoped to the day each edit
        // belongs to), NOT window-wide here. sleepEditedDaily folds any edited row that isn't a twin of THIS
        // day's detected sessions in as a "manual" block, so a window-wide edit set let ONE user edit /
        // hand-logged nap substitute its total onto EVERY night in the window (incl. no-sleep nights) —
        // pinning totalSleepMin to a constant. See the loop below.

        // Provenance sets for the honest By-Day badge + the per-day diagnostic source token. `hist` is the
        // imported daily rows under `deviceId` (the WHOLE imported history, read above for the baseline) ,
        // a non-nil row means a WHOOP export covers that day and WINS the dashboard merge over our computed
        // row (StoreReader.mergeDaily: imports win field-by-field). Apple-Health daily rows are the same for
        // the Apple brand. Both are key-presence sets only (no values leave), so the lookup is O(1) per day
        // and nothing about the imported numbers is exposed. WHOOP wins over Apple, matching the merge's
        // source priority (whoopImport 0 < appleHealth 2 in DailyMetricSource.vitalPriority).
        let importedWhoopDays = Set(hist.map { $0.day })
        // The days that Apple Health covers, for the By-Day badge. Nothing is scored from them (`AppleHealthDay`).
        guard let appleHealthDays = await input({
            Set(try await store.dailyMetrics(deviceId: MetricResolver.appleHealthSource, from: "0000-01-01", to: "9999-12-31").map(\.day))
        }) else { return nil }
        markPostLoopPhase("appleRows")

        // Recovery (Charge) test mode (Group G): read the zero-cost gate ONCE here (a single Bool) before
        // the scoring loop. When false (the default), no Charge term-breakdown trace is built and the score
        // path is byte-identical. When true, each scored night emits its Charge breakdown tagged `.recovery`
        // via `recoveryTrace`, which returns the SAME score `recomputeRecovery` computes (it reuses
        // RecoveryScorer.recovery verbatim), so the headline Charge number is unaffected.
        let recoveryTraceActive = settings.traces(.recovery)
        // CAPTURE-B (#814/#799): the universal dayOwner line rides every export, so its gate is "ANY mode
        // active" (TestCentre.active(.universal) == anyActive). Read once here, like the other gates.
        let universalTraceActive = settings.traces(.universal)
        // Workouts & GPS test mode (#975): read the zero-cost gate ONCE before the scoring loop so the
        // detected-bout persist/drop decision can emit ONE `.workouts` line per derived bout. Without this
        // the auto path produced NO trace at all (the "mode was on but produced NO trace" report), so an
        // "auto workout appeared then vanished" could not be explained from an export. Diagnostic only.
        let workoutsTraceActive = settings.traces(.workouts)
        // Activity-detection yardstick (plan block 3): the wearer's own entries the shadow lines below are
        // matched against, built once. Legacy detected bouts and confirmed suggestions are never ground
        // truth. Hevy and native sessions are not in `realWorkouts`; ActivityBench reads those too.
        let activityShadowLabels: [ActivityDetectionScore.Label] = workoutsTraceActive
            ? ActivityDetectionScore.uniqueLabels(realWorkouts.compactMap { row in
                let source = WorkoutSource.classify(row.source)
                guard source != .detected, source != .confirmed, row.endTs > row.startTs else { return nil }
                return .init(span: .init(start: row.startTs, end: row.endTs), kind: .of(sport: row.sport))
            })
            : []
        /// #299: the edits of ONE day, the one their night ends on, matching the daily's end-day bucket. `endTs` is stable under a
        /// bedtime edit (only the onset/`startTsAdjusted` moves), so end-day is the right key. `effectiveStartTs` (the #318
        /// user-corrected onset) is preserved on the row.
        func edits(of day: String) -> [CachedSleepSession] {
            editedRows.filter { edit in
                let endDay = resolvedTzByDay[day].map { tz in AnalyticsEngine.dayString(edit.endTs, offsetSec: tz) }
                    ?? StoreReader.sleepEndDayKey(edit.endTs)
                return !SleepNight.isBinaryNap(edit) && endDay == day
            }
        }
        var paceMark = DispatchTime.now().uptimeNanoseconds
        for night in scoredNights {
            await Task.yield()
            await host.paceIfBackgrounded(since: &paceMark)
            // A REUSED day (#launch-rescore) must NOT be re-folded. `night.daily` is the row the last scan
            // already persisted, so the edit substitution is baked into it; folding again would apply the
            // same edited block a second time — and because a reused day carries no `detected` sessions,
            // the fold could not even recognise an edit as the twin of its detected session and would add
            // it as a separate "manual" block on top of the total it is already in. Recovery below IS still
            // recomputed for it: that term is baseline-dependent, and a reused day's baseline (the nights
            // before it, AI-34) moves whenever one of those earlier nights was re-scored.
            let isReusedDay = reusedDaySet.contains(night.daily.day)
            var dayEditedRows: [CachedSleepSession] = []
            var daily: DailyMetric
            if isReusedDay {
                daily = night.daily
            } else {
                dayEditedRows = edits(of: night.daily.day)
                let editsByStart = Dictionary(dayEditedRows.map { ($0.startTs, $0) }, uniquingKeysWith: { a, _ in a })
                var unread: [Range<Int>] = []
                if !dayEditedRows.isEmpty {
                    let blocks = night.cachedSleep.filter { editsByStart[$0.startTs] == nil } + dayEditedRows
                    guard let read = await input({
                        try await StoreReader.wearer(of: deviceId, in: store).unreadParts(
                            betweenBlocksOf: blocks, strap: readOwnerByDay[night.daily.day]?.owner ?? deviceId)
                    }) else { return nil }
                    unread = read
                }
                daily = sleepEditedDaily(night.daily, detected: night.cachedSleep, editsByStart: editsByStart,
                                         habitualMidsleepSec: habitualMidsleepSec, unread: unread)
            }
            // Applied to a reused day too, unlike the fold above: this is not an edit being merged in. The worker has the figures that
            // stand for every day of the pass, and they go in the place of what the row had.
            let activity = activities[night.daily.day]
            daily = activity?.applied(to: daily) ?? daily
            // #2042: score Charge from a daily that carries the night's skin-temperature deviation, so the
            // score, the trace, the driver list and the persisted row all consume one temperature. A reused
            // day has no fresh scan, so its persisted absolute stands in for `nightlySkin`.
            // AI-34: the day's own baselines, folded from the nights before it, never the pass-wide newest.
            let dayBaselines = chargeBaselines(daily.day)
            let baselines2 = dayBaselines.profile
            let dayRest = restInputs(daily.day)
            daily = Self.recomputeRecoveryDaily(daily, nightlySkinTempC: night.nightlySkin ?? daily.skinTempC,
                                               baselines: baselines2, restInputs: dayRest)
            let recovery = daily.recovery

            // W5.4 (#68): build immutable per-night Charge provenance + isolated shadow challengers.
            do {
                let restComposite = AnalyticsEngine.Rest.composite(daily: daily, inputs: dayRest)
                let restQuality = restComposite.map { $0 / 100.0 } ?? daily.efficiency
                let restUsedEff = (restComposite == nil && daily.efficiency != nil)
                let folded = dayBaselines.folded
                let hrvTermB = TermBaseline(folded.hrv, domain: .lnMs)
                let rhrTermB = TermBaseline(folded.restingHR, domain: .linear)
                let respTermB = TermBaseline(folded.resp, domain: .linear)
                let skinTermB = TermBaseline(folded.skinTemp, domain: .linear)
                let chargeInputs = ChargeInputs(
                    hrvMs: daily.avgHrv,
                    rhrBpm: daily.restingHr.map(Double.init),
                    respBpm: daily.respRateBpm,
                    restQuality: restQuality,
                    skinTempDevC: daily.skinTempDevC,
                    hrvBaseline: hrvTermB,
                    rhrBaseline: rhrTermB,
                    respBaseline: respTermB,
                    skinTempBaseline: skinTermB,
                    respEstimated: isReusedDay ? reusedEstimatedResp.contains(daily.day)
                        : freshEstimatedResp.contains(daily.day),
                    respRrCoverageFailed: false,
                    restUsedEfficiencyFallback: restUsedEff
                )
                let rawHrvZForFever: Double? = daily.avgHrv.flatMap { h in
                    guard folded.hrv.usable, let lnH = Baselines.hrvLn(ms: h) else { return nil }
                    return RecoveryScorer.zScore(lnH, mean: folded.hrv.baseline, spread: folded.hrv.spread)
                }
                let rawRhrZForFever: Double? = daily.restingHr.flatMap { r in
                    guard folded.restingHR.usable else { return nil }
                    return RecoveryScorer.zScore(folded.restingHR.baseline, mean: Double(r), spread: folded.restingHR.spread)
                }
                let feverUser = userLoggedFeverDays.contains(daily.day)
                let feverNow = RecoveryScorer.isFever(
                    skinTempDevC: daily.skinTempDevC,
                    rhrZ: rawRhrZForFever,
                    hrvZ: rawHrvZForFever,
                    userLoggedFever: feverUser
                )
                let challengerFrom = HealthspanWindow.dayKey(daily.day, plus: -ChargeChallengers.aLongWindowDays)
                let priorChallengerNights: [ChallengerNightInput] = allOwnNightInputs.compactMap { n in
                    guard n.day >= challengerFrom, n.day < daily.day else { return nil }
                    return ChallengerNightInput(
                        day: n.day,
                        hrvMs: n.hrvMs,
                        rhrBpm: n.rhr,
                        respBpm: n.resp,
                        isFever: n.userLoggedFever || dayBaselines.ownFeverDays.contains(n.day)
                    )
                }
                let chA = ChargeChallengers.lnRmssd7v60(day: daily.day, priorNights: priorChallengerNights)
                let chB = ChargeChallengers.madDeadzone(
                    day: daily.day,
                    priorNights: priorChallengerNights,
                    today: ChallengerTodayInput(
                        hrvMs: daily.avgHrv,
                        rhrBpm: daily.restingHr.map(Double.init),
                        respBpm: daily.respRateBpm,
                        restQuality: restQuality,
                        skinTempDevC: daily.skinTempDevC
                    )
                )
                let challengers: ChargeChallengerSummary? = (chA.summary != nil || chB.summary != nil)
                    ? ChargeChallengerSummary(lnRmssd7v60: chA.summary, madDeadzone: chB.summary)
                    : nil
                let hasSleep = (daily.totalSleepMin ?? 0.0) > 0.0 || !night.cachedSleep.isEmpty
                var sleepSettled = true
                if daily.day == chargeToday, hasSleep {
                    let targetTz = resolvedTzByDay[daily.day]
                    let stored = await journalReader.allSleepSessions(from: nowLocalMidnight - 86_400, to: now)
                        .filter { session in
                            let endDay = targetTz.map { tz in AnalyticsEngine.dayString(session.endTs, offsetSec: tz) }
                                ?? StoreReader.sleepEndDayKey(session.endTs)
                            return endDay == daily.day
                        }
                    let sessions: [CachedSleepSession]
                    if isReusedDay {
                        sessions = stored
                    } else {
                        let edits = Dictionary(dayEditedRows.map { ($0.startTs, $0) }, uniquingKeysWith: { a, _ in a })
                        let computed = Self.ownedSessions(night.cachedSleep.map { edits[$0.startTs] ?? $0 }, defaultOwner: computedId)
                        sessions = StoreReader.mergedSleepSessions(imported: stored.filter { !($0.deviceId?.hasSuffix("-noop") ?? true) },
                                                                   computed: computed)
                    }
                    guard let selected = await input({
                        try await SleepNightOverrides.wakeGroup(sessions, reader: journalReader, now: now)
                    }) else { return nil }
                    if !selected.contains(where: \.userEdited),
                       let last = selected.max(by: { $0.endTs < $1.endTs }) {
                        // A night that could not be judged is scored as it stands; the next pass judges it again.
                        sleepSettled = (try? await NightSettlement.judge(last, reader: journalReader, store: store, nowTs: now,
                                                                         fallbackOwner: computedId))?.isSettled ?? true
                    }
                }
                let overcountDiag = hrvOverCountByDay[daily.day] ?? storedOvercountByDay[daily.day] ?? false
                let evidence = ChargeEvidence(
                    hrvWindowsValid: hrvWindowsByDay[daily.day],
                    stagingCoverage: nil,
                    correctedBeatFrac: hrvCorrFracByDay[daily.day]
                )
                let built = ChargeProvenanceBuilder.build(ChargeProvenanceBuilder.Context(
                    day: daily.day,
                    anchorDay: dayBaselines.anchorDay.isEmpty ? nil : dayBaselines.anchorDay,
                    inputs: chargeInputs,
                    model: activeChargeModel,
                    hasSleepSession: hasSleep,
                    sleepSettled: sleepSettled,
                    offWristVeto: false,
                    nightReadings: nightReadingsByDay[daily.day] ?? .notCounted,
                    hrvRefusedOvercount: isReusedDay ? reusedOvercountRefusals.contains(daily.day)
                        : freshOvercountRefusals.contains(daily.day),
                    hrvRefusedLowConfidence: false,
                    hrvOvercountDiagnostic: overcountDiag,
                    seededByImport: dayBaselines.hrv.seededByImport,
                    feverDetected: feverNow,
                    feverUserLogged: feverUser,
                    feverExcludedFromBaseline: feverNow,
                    sleepHrOnly: daily.sleepHrOnly ?? false,
                    hrvEpochDay: hrvEpochDayStr,
                    recoveryEpochDay: recEpochDayStr,
                    evidence: evidence,
                    challengers: challengers
                ))
                // A legacy headline can admit inputs outside the frozen provenance contract.
                // Do not attach a different recomputed score to it.
                if built.provenance.scoreRaw == recovery || built.provenance.scoreRaw == nil {
                    chargePoints.append(contentsOf: built.points)
                }
            }
            // W5.3 (#67): collect per-day sleep provenance (Lane A points + Lane B sidecars).
            if !dayEditedRows.isEmpty {
                let orderedEdits = dayEditedRows.sorted { $0.startTs < $1.startTs }
                let detStart = night.cachedSleep.map(\.effectiveStartTs).min()
                let detEnd = night.cachedSleep.map(\.endTs).max()
                let editInputs: [SleepProvenanceBuilder.SessionInput] = orderedEdits.map { e in
                    let nEp = max(1, (e.endTs - e.effectiveStartTs + 29) / 30)
                    let ep = SleepEpochConfidence(kinds: [SleepEpochKind](repeating: .scored, count: nEp),
                                                  confidence: [Double?](repeating: nil, count: nEp))
                    return .init(detectedStartTs: e.startTs, effectiveStartTs: e.effectiveStartTs,
                                 endTs: e.endTs, stagesJSON: e.stagesJSON ?? "[]", epochs: ep)
                }
                let builtEdit = SleepProvenanceBuilder.build(SleepProvenanceBuilder.Context(
                    day: daily.day,
                    originCode: 3,
                    method: nil,
                    engine: SleepProvenanceConstants.activeEngine,
                    sessions: editInputs,
                    coverage: nil,
                    clock: .unknownLegacy,
                    clockOffsetS: 0,
                    bandVeto: .off,
                    confidenceBasis: 0,
                    detectorStartTs: detStart,
                    detectorEndTs: detEnd
                ))
                sleepProvPoints.append(contentsOf: builtEdit.points)
            } else if isReusedDay {
                if let priorPts = storedSleepProvByDay[daily.day],
                   let decoded = SleepProvenanceKeys.decode(day: daily.day, points: priorPts) {
                    let targetTz = resolvedTzByDay[daily.day]
                    let storedForDay = storedReusedSleepSessions.filter { session in
                        let endDay = targetTz.map { tz in AnalyticsEngine.dayString(session.endTs, offsetSec: tz) }
                            ?? StoreReader.sleepEndDayKey(session.endTs)
                        return endDay == daily.day
                    }
                    guard let split = await input({ try SleepNightOverrides.splitIDs(storedForDay, store: store) }) else { return nil }
                    let mainGrp = SleepNight.mainGroup(storedForDay, offsetSec: targetTz ?? tzOffset,
                                                       habitualMidsleepSec: habitualMidsleepSec, splitMergeSessionIds: split)
                    let ordered = (mainGrp.isEmpty ? storedForDay : mainGrp).sorted { $0.startTs < $1.startTs }
                    let gStart = ordered.map(\.effectiveStartTs).min()
                    let gEnd = ordered.map(\.endTs).max()
                    let gSig = SleepProvenanceBuilder.groupSignature(ordered.map { $0.stagesJSON ?? "[]" })
                    if !ordered.isEmpty,
                       gStart == decoded.provenance.startTs,
                       gEnd == decoded.provenance.endTs,
                       gSig == decoded.signature {
                        sleepProvPoints.append(contentsOf: priorPts)
                    }
                }
            } else if let builtSleep = freshSleepProvByDay[daily.day] {
                sleepProvPoints.append(contentsOf: builtSleep.points)
                for sc in builtSleep.sidecars {
                    sleepSidecarsByStart[sc.startTs] = sc.json
                }
            }
            // Charge term-breakdown trace (Group G): only when the Recovery test mode is on. Emits which
            // term moved Charge and which was nil and forced the renorm, tagged `.recovery`. The trace's
            // score is RecoveryScorer.recovery verbatim, so the `recovery` written above is unchanged.
            if recoveryTraceActive {
                for line in recoveryTraceLines(daily, baselines2, restInputs: dayRest) {
                    host.diagnostic(line, domain: .recovery)
                }
            }
            let skinDev = daily.skinTempDevC
            let source = DaySource.classify(day: daily.day, importedWhoopDays: importedWhoopDays,
                                            appleHealthDays: appleHealthDays)
            // SHARED CONTRACT enrichment: the ordered Charge driver list + the relative skin-temp marker,
            // built from the SAME inputs `recomputeRecovery` reads so the rows can never disagree with the
            // headline. Both are empty/nil pre-baseline (cold-start), matching the score's own null-honesty.
            let drivers = recomputeChargeDrivers(daily, baselines2, restInputs: dayRest)
            let skinRel = RecoveryScorer.skinTempRelative(deviationC: skinDev)
            // Honest per-day Charge confidence (A3): the strap night reads `.solid`/`.building`/`.calibrating`
            // off the HRV baseline state rather than a blanket `.solid`, so a thin/provisional baseline shows
            // EST. not REL. Pure presentation upstream of the UI; the score itself is unchanged.
            let chargeConf = ScoreConfidence.charge(recovery: recovery, hrvBaseline: baselines2.hrv)
            out.append(Computed(day: daily.day, recovery: recovery, strain: daily.strain,
                                sleepMin: daily.totalSleepMin, hrv: daily.avgHrv,
                                rhr: daily.restingHr, source: source, confidence: chargeConf,
                                drivers: drivers, skinTempRel: skinRel))
            // ── Per-day scoring diagnostic (Sleep overhaul §2.5) ─────────────────────────────────────
            // ONE concise, privacy-safe line per scored day into the shareable strap log: the day key, the
            // FINAL computed total-sleep minutes (after any edit substitution), how many sleep blocks the
            // detector matched on the day, and the provenance of the dashboard headline. Counts + a rounded
            // minute only , no HR/HRV/timestamps , so the next report ships PROOF of what was computed per
            // day (the project's log-failures-not-successes blind spot) and lets us settle the "Rest repeats
            // across days" question with data rather than a guess. Gated by the existing strap-log export.
            let tsmLog = daily.totalSleepMin.map { String(Int($0.rounded())) } ?? "nil"
            // #386: the banked stage split + efficiency ride beside the rollup, so a "homepage disagrees
            // with the Sleep tab" report is self-diagnosing from the export alone — totalSleepMin vs the
            // deep+rem+light sum is the identity both screens must agree on, now verifiable per pass, per
            // day, without screenshots. Rounded minutes only (same privacy class as the rest of the line);
            // stages=nil when the day has no banked stage split (an unstaged or imported-total-only day).
            let effLog = daily.efficiency.map { String(format: "%.2f", $0) } ?? "nil"
            host.diagnostic("sleep day=\(daily.day) totalSleepMin=\(tsmLog) "
                            + "stages=\(Self.sleepStagesLogToken(deep: daily.deepMin, rem: daily.remMin, light: daily.lightMin)) "
                            + "eff=\(effLog) "
                            + "matched=\(night.cachedSleep.count) source=\(source.logToken)", domain: nil)
            // #674/#1244: flag a COMPUTED day carrying a sleep total with NO matched session — the folded
            // edited/hand-logged block on a day the detector staged nothing (see sleepDivergenceLogLine).
            // Scoped to computed days: an imported-total-only day legitimately has a total without our
            // sessions, so it is NOT a divergence.
            // `!isReusedDay`: a reused day carries no `cachedSleep` BY CONSTRUCTION (it was not staged this
            // pass), so this test would fire on every reused night and report a divergence that does not
            // exist. The line is about a day this pass staged nothing FOR — not about a day it never looked at.
            let dayImported = importedWhoopDays.contains(daily.day) || appleHealthDays.contains(daily.day)
            if !isReusedDay, !dayImported, let tsm = daily.totalSleepMin, night.cachedSleep.isEmpty {
                host.diagnostic(Self.sleepDivergenceLogLine(day: daily.day,
                                                            totalSleepMin: Int(tsm.rounded()),
                                                            editFold: dayEditedRows.count), domain: nil)
            }
            // #195: one always-on line per scored night with the computed HRV value + the window it used,
            // so an "HRV reads high / deep-sleep window not changing" report is self-diagnosing straight
            // from the strap log — the whole-night vs deep-sleep value, and `avgHrv=nil window=deep` when a
            // deep-window night has no detected deep sleep — without needing the HRV & Autonomic test mode.
            // Counts-only (a rounded ms + the window), PII-free; byte-identical to the Kotlin line.
            let hrvLog = daily.avgHrv.map { String(format: "%.1f", $0) } ?? "nil"
            host.diagnostic("hrv day=\(daily.day) window=\(deepHrvWindow ? "deep" : "whole") avgHrv=\(hrvLog)", domain: nil)
            // #195: the whole-night HRV cleaning summary built in loop 1 (rmssd vs sdnn / cleaning counts).
            // #1008: on an over-count night this carries a second `hrv rrsample …` line, \n-joined at the
            // build site; split it back into one `host.diagnostic` call per line so each is its own log line.
            if let hrvDiagLine = night.hrvDiag {
                for line in hrvDiagLine.split(separator: "\n", omittingEmptySubsequences: true) {
                    host.diagnostic(String(line), domain: nil)
                }
            }
            // ── CAPTURE-B: universal dayOwner self-diagnostic (#814/#799) ────────────────────────────────
            // ONE line per scored day, tagged `.universal` so it rides EVERY Test Centre export regardless
            // of which mode is on. It pins down the read/write split #814 is about: `readId` is the owner
            // this day was actually read+scored from, `writeActiveId` is the registry's active id the
            // Collector writes raw under; when they DIVERGE on a day with HR rows, the dashboard and the
            // strap are reading two different namespaces. `hrRows` is the owner's HR-row count for the night
            // window; `provenance` says what backed the day (strap-measured vs a WHOOP/Apple import).
            // Counts + ids only (ids are local "my-whoop"/"whoop-…"/import tokens, no PII; LiveState also
            // scrubs). Verbatim format so the export parser reads it.
            // Gated on `.universal` (== any Test Centre mode active) so it rides every export but stays OFF
            // the strap log in normal use, matching the sleep/recovery/steps emitters' call-site gate. The
            // gate is one UserDefaults bool; the line is only built when it passes.
            if universalTraceActive {
                let owned = readOwnerByDay[daily.day]
                host.diagnostic(Self.dayOwnerLine(
                    day: daily.day, readId: owned?.owner ?? regActiveId, writeActiveId: regActiveId,
                    hrRows: owned?.hrRows ?? 0, importedWhoop: importedWhoopDays.contains(daily.day),
                    importedApple: appleHealthDays.contains(daily.day)), domain: .universal)
            }
            dailies.append(daily)
            // AI-34: the Rest score is the one pass 1 computed, with this night's own traits, and the traits
            // are stored beside it so every screen rebuilds it with the same need and regularity.
            if let rest = AnalyticsEngine.Rest.composite(daily: daily, inputs: dayRest) {
                restPoints.append(MetricPoint(day: daily.day, key: "sleep_performance", value: rest))
                restPoints.append(contentsOf: Self.restTraitPoints(day: daily.day, inputs: dayRest))
            }
            // #103: persist the SpO₂ candidate @82 nightly mean to metricSeries as "spo2_candidate" so the
            // Blood Oxygen tile can surface it as a "strap estimate (unverified)" fallback when the toggle
            // is ON. Written under the "-noop" computed device ID, never to `spo2Pct` — the candidate has
            // split cross-device evidence and stays behind the experimental display toggle.
            if let cand = spo2CandidateByDay[daily.day] {
                restPoints.append(MetricPoint(day: daily.day, key: "spo2_candidate", value: Double(cand)))
            }
            // #1118: persist the HRV over-count flag (1/0) so the HRV card can mark an over-counted 4.0
            // night's reading "unverified" until the two-channel de-dup lands. 0 written on a clean night
            // (not just absent) so a night that flips clean on re-score clears its prior flag.
            if let oc = hrvOverCountByDay[daily.day] {
                restPoints.append(MetricPoint(day: daily.day, key: "hrv_rr_overcount", value: oc ? 1.0 : 0.0))
            }
            if let windows = nightReadingsByDay[daily.day]?.hrvWindows {
                restPoints.append(MetricPoint(day: daily.day, key: NightReadingKeys.hrvWindows, value: Double(windows)))
            }
            if let windows = nightReadingsByDay[daily.day]?.heartRateWindows {
                restPoints.append(MetricPoint(day: daily.day, key: NightReadingKeys.heartRateWindows, value: Double(windows)))
            }
            // #1169 shadow metric: the primary-session mean RHR, stored beside the shipped floor
            // (daily.restingHr) under the "-noop" computed ID. Instrumentation only — never shown, never
            // scored — so the mean-vs-floor comparison the issue needs can be evaluated from exports later.
            if let v = primarySessionRHRByDay[daily.day] {
                restPoints.append(MetricPoint(day: daily.day, key: "rhr_primary_session", value: v))
            }
            // #1169: its coverage inputs beside the mean — valid-sample count + primary-session duration (s)
            // — so a thin-coverage night can be down-weighted in the later holdout. Raw inputs, not a fraction.
            if let cov = primarySessionRHRCoverageByDay[daily.day] {
                restPoints.append(MetricPoint(day: daily.day, key: "rhr_primary_session_valid_samples", value: Double(cov.validSamples)))
                restPoints.append(MetricPoint(day: daily.day, key: "rhr_primary_session_duration_s", value: cov.durationSec))
            }
            cachedSleep.append(contentsOf: night.cachedSleep)
            // Keep the analytics detector as an enrichment input for real imported/manual workouts, but do
            // not publish its generic bouts. The opt-in Today card is the single confirmation boundary for
            // creating a visible workout; this pass neither creates nor reconciles `sport="detected"` rows.
            // #1545: where the detector lost every candidate workout on this day, emitted BEFORE the
            // per-bout loop so it is present even when that loop runs zero times — which is exactly the
            // report it exists for. The `effort bout` line below explains a bout that exists; a strap log
            // showing 37 days and no workouts at all previously carried nothing to explain the absence.
            let bouts = activity?.bouts ?? []
            if let f = activity?.funnel {
                host.diagnostic(WorkoutDetector.detectionFunnelLine(day: daily.day, funnel: f), domain: nil)
            }
            // One shadow line per bout of the day, shown or not, scored one-to-one against the wearer's
            // entries with the same yardstick ActivityBench prints. Instrumentation only.
            if workoutsTraceActive, !bouts.isEmpty {
                let spans = bouts.map { ActivityDetectionScore.Span(start: $0.start, end: $0.end) }
                let matched = ActivityDetectionScore.match(candidates: spans, labels: activityShadowLabels)
                for (i, bout) in bouts.enumerated() {
                    host.diagnostic(ActivityDetectionScore.shadowLine(
                        day: daily.day, track: "dayBout", ruleVersion: "v0", span: spans[i],
                        avgBpm: Int(bout.avgHR), matchedKind: matched[i].map { activityShadowLabels[$0].kind }),
                        domain: .workouts)
                }
            }
            for s in bouts {
                let durMin = max(0, (s.end - s.start) / 60)
                let avgBpm = Int(s.avgHR)
                // #1545: always-on, one line per detected bout naming what this Effort was SCORED AGAINST.
                // A user reporting "my hard session scored 1.7" cannot currently see the HRmax that set the
                // zone boundaries, where it came from, or whether the strap even saw most of the bout — and
                // those three answers separate the three different causes ("the floor is doing its job",
                // "your HRmax is wrong", "the sensor dropped out"). Reversing the arithmetic out of the
                // displayed score is what diagnosing #1545 actually took. Same privacy class as the sibling
                // `sleep day=` line: a day key, a duration, bpm and percentages.
                host.diagnostic(WorkoutDetector.boutCalibrationLine(
                    day: daily.day, durMin: durMin, hrmax: s.hrmax, hrmaxSource: s.hrmaxSource,
                    avgHRRPct: s.avgHRRPct, hrCoveragePct: s.hrCoveragePct, strain: s.strain), domain: nil)
                // The overlap test is bare time overlap (any source), so a detected bout collapses against a
                // manual session even though their SPORTS differ ("detected" vs the user's sport) , the
                // #975 "two workouts, one vanished" seam. Find the collider so the trace can name its source.
                // Of two workouts the one it shares more time with.
                let hits = realWorkouts.filter { s.start < $0.endTs && $0.startTs < s.end }
                if let hit = hits.max(by: { WorkoutDetector.sharedSeconds(s, $0) < WorkoutDetector.sharedSeconds(s, $1) }) {
                    // #510: the detected bout's own avgHR/calories/maxHR/strain come from the SAME
                    // motion+HR trace the detector used to find this activity's actual boundaries —
                    // often a tighter match than the colliding row's own [startTs,endTs] (e.g. a manual
                    // entry typed in afterward, whose guessed boundaries can clip most of the real
                    // HR-rich period and leave the display-time strap-HR fill's raw window read too
                    // thin, silently showing no HR/calories). Only the row as it was read gets these
                    // figures (`keepWorkedOut`).
                    let backfilled = WorkoutDetector.backfillWorkout(hit, from: s)
                    let didBackfill = backfilled != hit
                    if didBackfill {
                        // realWorkouts merges TWO device groups (see above): the strap's own `deviceId`
                        // (imported WHOOP rows AND manual/re-labelled ones) and "apple-health" — the
                        // Swift WorkoutRow carries no deviceId of its own, so route by that same split.
                        let hitDeviceId = hit.source == "apple-health" ? "apple-health" : deviceId
                        // Two bouts in one workout: the later one's figures stand, as before.
                        backfills.removeAll { $0.deviceId == hitDeviceId && $0.workout.read == hit }
                        backfills.append(WorkoutBackfill(deviceId: hitDeviceId, day: daily.day, workout: .init(
                            read: hit, energyKcal: backfilled.energyKcal,
                            // The detector prices a bout by its heart rate or not at all.
                            energySource: hit.energyKcal == nil && backfilled.energyKcal != nil ? .heartRate : nil,
                            avgHr: backfilled.avgHr, maxHr: backfilled.maxHr, strain: backfilled.strain)))
                    }
                    if workoutsTraceActive {
                        host.diagnostic(WorkoutsTrace.detectedBoutLine(
                            verdict: didBackfill ? "droppedOverlapBackfilled" : "droppedOverlap",
                            durMin: durMin, avgBpm: avgBpm,
                            overlapSource: WorkoutSource.sourceLabel(hit)), domain: .workouts)
                    }
                    continue
                }
                if workoutsTraceActive {
                    host.diagnostic(WorkoutsTrace.detectedBoutLine(
                        verdict: "analyticsOnly", durMin: durMin, avgBpm: avgBpm), domain: .workouts)
                }
            }
        }

        // The days that stay (`StoredDays`). What the user changed on such a night since is in its sums; the rest is as it was.
        for kept in replay.keptDays {
            let edited = Dictionary(edits(of: kept.row.day).map { ($0.startTs, $0) }, uniquingKeysWith: { a, _ in a })
            let night = sleepEditedDaily(kept.row, detected: kept.nights.filter { !$0.userEdited }, editsByStart: edited,
                                         habitualMidsleepSec: habitualMidsleepSec)
            let row = activities[night.day]?.applied(to: night) ?? night
            guard row != kept.stored else { continue }
            dailies.append(row)
            let dayRest = restInputs(row.day)
            if !edited.isEmpty, let rest = AnalyticsEngine.Rest.composite(daily: row, inputs: dayRest) {
                restPoints.append(MetricPoint(day: row.day, key: "sleep_performance", value: rest))
                restPoints.append(contentsOf: Self.restTraitPoints(day: row.day, inputs: dayRest))
            }
        }

        markPostLoopPhase("score2")
        return ScoredWindow(out: out, dailies: dailies, cachedSleep: cachedSleep,
                            backfills: backfills,
                            restPoints: restPoints, chargePoints: chargePoints, sleepProvPoints: sleepProvPoints,
                            sleepSidecarsByStart: sleepSidecarsByStart, activeChargeModel: activeChargeModel,
                            editedRows: editedRows,
                            windowStart: windowStart, importedWhoopDays: importedWhoopDays, workoutsTraceActive: workoutsTraceActive,
                            activityShadowLabels: activityShadowLabels)
    }
}
