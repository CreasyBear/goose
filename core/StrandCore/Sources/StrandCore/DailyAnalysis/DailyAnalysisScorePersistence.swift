import Foundation
import WhoopProtocol
import WhoopStore
import StrandAnalytics

extension DailyAnalysis {
    /// What `storeVitality` keeps, one point a week each.
    nonisolated static let vitalityKeys = ["vitality", "body_age"]
    /// What a week's Fitness Age keeps (`fitnessAgeRows`).
    nonisolated static let fitnessAgeKeys = ["fitness_age", "vo2max_est"]

    /// Stores the Vitality and Body Age of the week `satKey` opens. Both are counted from the wearer's age. Without
    /// one there is neither, and a pair stored while the age was made up goes.
    static func storeVitality(last7: [DailyMetric], age: Int, satKey: String, store: WhoopStore,
                              computedId: String) async throws {
        try await storeWeek(age > 0 ? vitalityRows(last7: last7, age: age, satKey: satKey) : [], keys: vitalityKeys, satKey: satKey,
                            store: store, computedId: computedId)
    }

    struct ScorePublicationOutcome: Sendable {
        let persistedDays: Set<String>
        let scanFingerprintsCount: Int
    }

    func foldWearableImportRecoveries(
        store: WhoopStore,
        oldestDay: String,
        newestDay: String,
        restInputs: (String) -> AnalyticsEngine.Rest.Inputs,
        replay: inout ReplayedNights,
        window: inout ScoredWindow
    ) async -> Set<String>? {
        let importedWhoopDays = window.importedWhoopDays
        let keptByDay = Dictionary(replay.keptDays.map { ($0.row.day, $0.row) }, uniquingKeysWith: { a, _ in a })
        let keptNights = Set(keptByDay.values.filter {
            $0.recovery != nil || $0.avgHrv != nil || $0.restingHr != nil
        }.map(\.day))
        var importScoredDays = Set(window.dailies.map { $0.day }).union(importedWhoopDays).union(keptNights)
        var foldedDays = Set<String>()
        for source in MetricResolver.wearableImportSources {
            guard let rows = await input({
                try await store.dailyMetrics(deviceId: source, from: oldestDay, to: newestDay).sorted { $0.day < $1.day }
            }) else { return nil }
            guard !rows.isEmpty else { continue }
            let byDay = Dictionary(rows.map { ($0.day, $0) }, uniquingKeysWith: { a, _ in a })
            for w in Self.importRecoveries(rows: rows, scoredDays: importScoredDays) {
                guard let recovery = w.recovery, let row = byDay[w.day] else { continue }
                let folded = row.with(recovery: recovery, skinTempDevC: row.skinTempDevC,
                                      skinTempC: row.skinTempC)
                let scored = keptByDay[w.day].map { folded.fillingNilFields(from: $0) } ?? folded
                window.dailies.append(scored)
                importScoredDays.insert(w.day)
                foldedDays.insert(w.day)
                replay.resolvedScoreOwnerByDay[w.day] = source
                let dayRest = restInputs(w.day)
                if let rest = AnalyticsEngine.Rest.composite(daily: scored, inputs: dayRest) {
                    window.restPoints.append(MetricPoint(day: w.day, key: "sleep_performance", value: rest))
                    window.restPoints.append(contentsOf: Self.restTraitPoints(day: w.day, inputs: dayRest))
                }
                window.out.append(Computed(day: w.day, recovery: recovery, strain: scored.strain,
                                           sleepMin: scored.totalSleepMin, hrv: scored.avgHrv, rhr: scored.restingHr,
                                           source: .computed, confidence: w.confidence))
            }
        }
        return foldedDays
    }

    func persistScoreWindow(
        store: WhoopStore,
        settings: AnalysisSettings,
        wearer: StoreReader,
        computedId: String,
        oldestDay: String,
        newestDay: String,
        tzOffset: Int,
        now: Int,
        nowLocalMidnight: Int,
        scoringVersion: Int,
        scanDayKeys: [String],
        ownerFallbackId: String,
        registry: DeviceRegistryStore,
        regDevices: [PairedDevice],
        regActiveId: String,
        resolvedTzByDay: [String: Int],
        storedFingerprints: [String: DayScanFingerprint],
        keptDays: [StoredDays.Kept],
        foldedDays: Set<String>,
        daysToReadAgain: Set<String>,
        traitSignature: @Sendable (String) -> DayScanFingerprint.TraitSignature,
        abandon: RescorePassAbandon,
        hrvEpoch: Double,
        recoveryEpoch: Double,
        healedHrmaxToWrite: [MetricPoint],
        scanned: [DayScan],
        storedDays: StoredDays,
        replay: inout ReplayedNights,
        window: inout ScoredWindow,
        chargeBaselines: (String) -> DayChargeBaselines,
        allowDayReuse: Bool,
        markPostLoopPhase: (String) -> Void
    ) async -> ScorePublicationOutcome? {
        let chargePoints = window.chargePoints
        let sleepProvPoints = window.sleepProvPoints
        let activeChargeModel = window.activeChargeModel
        let reusedDaySet = replay.reusedDaySet

        let faPriorDaily = await repo.dailyMetrics(fromDay: oldestDay, toDay: newestDay)

        var provenanceByCell: [String: ScoreInputProvenanceRow] = [:]
        if !reusedDaySet.isEmpty {
            do {
                let retained = try await store.scoreProvenanceRows(
                    deviceId: computedId,
                    from: oldestDay,
                    to: newestDay,
                    keys: [
                        "spo2_candidate", "hrv_rr_overcount", "rhr_primary_session",
                        "rhr_primary_session_valid_samples", "rhr_primary_session_duration_s",
                    ]
                )
                for row in retained where reusedDaySet.contains(row.day) {
                    provenanceByCell["\(row.day)\u{1F}\(row.key)"] = row
                }
            } catch {
                host.diagnostic("score inputs unavailable", domain: nil)
                unfinishedPasses += 1
                return nil
            }
        }
        for daily in window.dailies {
            guard let source = replay.resolvedScoreOwnerByDay[daily.day] else { continue }
            if daily.recovery != nil {
                provenanceByCell["\(daily.day)\u{1F}recovery"] =
                    ScoreInputProvenanceRow(day: daily.day, key: "recovery", sourceId: source)
            }
            if daily.strain != nil {
                provenanceByCell["\(daily.day)\u{1F}strain"] =
                    ScoreInputProvenanceRow(day: daily.day, key: "strain", sourceId: source)
            }
        }
        for point in window.restPoints {
            guard let source = replay.resolvedScoreOwnerByDay[point.day] else { continue }
            provenanceByCell["\(point.day)\u{1F}\(point.key)"] =
                ScoreInputProvenanceRow(day: point.day, key: point.key, sourceId: source)
        }

        if abandon.isRaised {
            host.diagnostic("re-score: dropped before its writes, writing nothing: a data delete is waiting "
                            + "and re-scores when done", domain: nil)
            return nil
        }

        let rebuildCtx = activeRebuildPublicationContext
        let dailyByDay = Dictionary(window.dailies.map { ($0.day, $0) }, uniquingKeysWith: { _, last in last })
        let allPoints = window.restPoints + chargePoints + sleepProvPoints
        let pointsByDay = Dictionary(grouping: allPoints, by: \.day)
        let provenanceByDay = Dictionary(grouping: provenanceByCell.values, by: \.day)
        let scannedByDay = Dictionary(scanned.map { ($0.result.daily.day, $0) }, uniquingKeysWith: { _, last in last })
        let keptByDay = Dictionary(keptDays.map { ($0.row.day, $0) }, uniquingKeysWith: { _, last in last })
        let keepingSet = Set(replay.keptDays.lazy.filter { !$0.nightDeleted }.map(\.row.day)).subtracting(foldedDays)
        let staleFoldedToDelete = storedDays.folded
            .subtracting(dailyByDay.keys)
            .filter { $0 >= oldestDay && $0 <= newestDay }
        let replaceMetricKeys = [DayActivityWorker.retiredOnsetKey] + Self.nightMetricKeys

        var orderedDaySet = Set(scanDayKeys)
        orderedDaySet.formUnion(dailyByDay.keys)
        orderedDaySet.formUnion(staleFoldedToDelete)
        orderedDaySet.formUnion(daysToReadAgain)
        orderedDaySet.formUnion(keptDays.compactMap { $0.seen != nil ? $0.row.day : nil })
        var cursorDay = oldestDay
        while cursorDay <= newestDay {
            orderedDaySet.insert(cursorDay)
            let next = HealthspanWindow.dayKey(cursorDay, plus: 1)
            if next <= cursorDay { break }
            cursorDay = next
        }
        // Newest-to-oldest order so contiguous rebuild day publication advances monotonically from `today` backwards.
        let orderedDays = orderedDaySet.sorted(by: >)

        var skippedDayInputRevisions: [String: Int] = [:]
        if rebuildCtx != nil {
            for (offset, day) in scanDayKeys.enumerated()
            where dailyByDay[day] == nil && keptByDay[day] == nil && !reusedDaySet.contains(day) {
                let resolved = Self.resolveScanDay(
                    daysBefore: offset,
                    nowLocalMidnight: nowLocalMidnight,
                    nowOffset: tzOffset,
                    resolvedTzByDay: resolvedTzByDay
                )
                let (from, to) = Self.sleepReadWindow(
                    dayStart: resolved.dayStart,
                    nowLocalMidnight: nowLocalMidnight,
                    now: now
                )
                let owner = await Self.resolveDayOwner(
                    day: day, from: from, to: to, store: store,
                    devices: regDevices, activeId: regActiveId,
                    registry: registry, fallbackDeviceId: ownerFallbackId
                )
                if let ownerProbe = try? await store.analysisInputRevision(deviceId: owner, from: from, to: to),
                   let compProbe = try? await store.analysisInputRevision(deviceId: computedId, from: from, to: to) {
                    skippedDayInputRevisions[day] = max(ownerProbe.inputRevision, compProbe.inputRevision)
                }
            }
        }

        let hadScoredDailies = !window.dailies.isEmpty
        var heldBackDays = Set<String>()
        var committedScanFingerprintsCount = 0

        for day in orderedDays {
            let dayMetric = dailyByDay[day]
            let isStaleFolded = staleFoldedToDelete.contains(day)
            let isInWindow = day >= oldestDay && day <= newestDay
            let isKeptUnfolded = keepingSet.contains(day)
            let dayPoints = pointsByDay[day] ?? []
            let dayProv = provenanceByDay[day] ?? []
            let scan = scannedByDay[day]
            let shouldReadAgain = daysToReadAgain.contains(day)

            let vitalsWrite: (owner: String, points: [MetricPoint])?
            if let scan, let outcome = scan.vitalsShadow {
                let shadowOwner = StoreReader.resolveSourceIDs(
                    for: .computed, activeDeviceId: scan.readOwner, registeredWhoopIds: []
                ).first?.value ?? (scan.readOwner + "-noop")
                vitalsWrite = (shadowOwner, Self.vitalsShadowPoints(outcome, day: day))
            } else {
                vitalsWrite = nil
            }

            let fingerprintToWrite: DayScanFingerprint?
            let isScannedFingerprint: Bool
            if shouldReadAgain {
                fingerprintToWrite = nil
                isScannedFingerprint = false
            } else if let scan,
                      let dayMetric,
                      scan.vitalsShadow != nil,
                      let probe = scan.inputProbe,
                      let signature = scan.inputSignature {
                fingerprintToWrite = DayScanFingerprint(
                    day: day,
                    ownerId: scan.readOwner,
                    hrCount: 0,
                    hrMaxTs: 0,
                    nightlySkinC: scan.result.nightlySkinTempC,
                    traits: traitSignature(day),
                    inputRevision: probe.inputRevision,
                    deviceRevision: probe.deviceRevision,
                    scoringVersion: scoringVersion,
                    semanticSignature: signature + Self.restingMark(
                        night: dayMetric.restingHr,
                        given: scan.restingGiven
                    )
                )
                isScannedFingerprint = true
            } else if let kept = keptByDay[day], let seen = kept.seen {
                fingerprintToWrite = DayScanFingerprint(
                    day: day,
                    ownerId: seen.owner,
                    hrCount: 0,
                    hrMaxTs: 0,
                    nightlySkinC: storedFingerprints[day]?.nightlySkinC,
                    traits: traitSignature(day),
                    inputRevision: seen.probe.inputRevision,
                    deviceRevision: seen.probe.deviceRevision,
                    scoringVersion: scoringVersion,
                    semanticSignature: seen.signature + StoredDays.mark
                )
                isScannedFingerprint = false
            } else {
                fingerprintToWrite = nil
                isScannedFingerprint = false
            }

            let hasScoreOrWindowWork = hadScoredDailies && isInWindow
            let hasExplicitDayMutation = dayMetric != nil
                || isStaleFolded
                || !dayPoints.isEmpty
                || !dayProv.isEmpty
                || vitalsWrite != nil
                || shouldReadAgain
                || fingerprintToWrite != nil
                || (rebuildCtx != nil && scanDayKeys.contains(day))
            guard hasScoreOrWindowWork || hasExplicitDayMutation else { continue }

            do {
                let rebuildPublication: WhoopStore.RebuildDayPublicationCommit?
                if let rebuildCtx, !shouldReadAgain, scanDayKeys.contains(day) {
                    let pubKind: RebuildDayPublicationKind
                    let pubRev: Int
                    if foldedDays.contains(day) {
                        pubKind = .foldedImport
                        pubRev = 0
                    } else if dayMetric != nil
                        || fingerprintToWrite != nil
                        || reusedDaySet.contains(day)
                        || keptByDay[day] != nil {
                        pubKind = .scoredOrKept
                        pubRev = fingerprintToWrite?.inputRevision
                            ?? storedFingerprints[day]?.inputRevision
                            ?? 0
                    } else {
                        pubKind = .skippedNoRow
                        pubRev = skippedDayInputRevisions[day] ?? 0
                    }
                    let cursorKey = Self.dayPublishedCursorName(computedId: computedId, day: day)
                    let cursorVal = Self.encodeDayPublicationValue(
                        recipe: rebuildCtx.target,
                        kind: pubKind,
                        inputRevision: pubRev
                    )
                    let maxDays = rebuildCtx.daysTotal
                    let today = rebuildCtx.today
                    let target = rebuildCtx.target
                    rebuildPublication = WhoopStore.RebuildDayPublicationCommit(
                        dayPublishedCursorPrefix: Self.dayPublishedCursorPrefix,
                        cursorKey: cursorKey,
                        cursorValue: cursorVal,
                        target: target,
                        today: today,
                        maxDays: maxDays,
                        oldestCandidate: maxDays > 0 ? HealthspanWindow.dayKey(today, plus: -(maxDays - 1)) : today,
                        dayAtOffset: { offset in HealthspanWindow.dayKey(today, plus: -offset) },
                        decodePublication: { raw in
                            Self.decodeDayPublicationValue(raw).map { ($0.recipe, $0.kind.rawValue, $0.inputRevision) }
                        },
                        rebuildDaysCursor: AnalysisRecipe.rebuildDaysCursor,
                        rebuiltPositionForCount: { count in
                            AnalysisRecipe.rebuiltDaysPosition(target: target, days: count)
                        }
                    )
                } else {
                    rebuildPublication = nil
                }
                let checkHeldBack = hasScoreOrWindowWork || dayMetric != nil
                let outcome = try await store.persistScoredDayTransaction(
                    computedId: computedId,
                    day: day,
                    dayMetric: dayMetric,
                    deleteStaleFoldedDaily: isStaleFolded,
                    clearNightMetricsAndProvenance: hasScoreOrWindowWork && !isKeptUnfolded,
                    replaceMetricKeys: replaceMetricKeys,
                    dayPoints: dayPoints,
                    dayProvenance: dayProv,
                    vitalsShadowWrite: vitalsWrite.map {
                        (owner: $0.owner, clearKeys: Self.optionalVitalsShadowKeys, points: $0.points)
                    },
                    deleteFingerprint: shouldReadAgain,
                    fingerprintToWrite: fingerprintToWrite,
                    isScannedFingerprint: isScannedFingerprint,
                    checkHeldBack: checkHeldBack,
                    isNightBroughtBack: { ctx in try storedDays.nightsBack(ctx).contains(day) },
                    rebuildPublication: rebuildPublication
                )

                if outcome.heldBack {
                    heldBackDays.insert(day)
                } else if outcome.committedScanFp {
                    committedScanFingerprintsCount += 1
                }
            } catch {
                host.diagnostic("score persistence failed", domain: nil)
                unfinishedPasses += 1
                return nil
            }
        }

        if !heldBackDays.isEmpty {
            window.dailies.removeAll { heldBackDays.contains($0.day) }
        }

        guard hadScoredDailies else {
            if !healedHrmaxToWrite.isEmpty {
                _ = try? await store.upsertMetricSeries(healedHrmaxToWrite, deviceId: computedId)
            }
            publishResults(window.out)
            return nil
        }

        host.diagnostic("score persistence committed", domain: nil)
        // W5.4 (#68): persist global provenance metadata in coreHostState (zero DB migrations).
        if !window.dailies.isEmpty {
            if store.coreHostStateString(forKey: "charge.model.active") != activeChargeModel.rawValue {
                store.setCoreHostState(activeChargeModel.rawValue, forKey: "charge.model.active")
            }
            store.setCoreHostState("1", forKey: "charge.provenance.schema")
            let latestEpochSec = max(hrvEpoch, recoveryEpoch)
            if latestEpochSec > 0 {
                let epochDay = ChargeProvenanceKeys.isoDay(fromEpochDay: Int(floor(latestEpochSec / 86_400.0)))
                let existingSnapJson = store.coreHostStateString(forKey: "charge.baselines.recalSnapshot")
                let existingEpochDay: String? = existingSnapJson.flatMap { raw in
                    guard let data = raw.data(using: .utf8),
                          let snap = try? JSONDecoder().decode(ChargeRecalSnapshot.self, from: data) else { return nil }
                    return snap.epochDay
                }
                if existingEpochDay != epochDay {
                    let newestFold = chargeBaselines(newestDay).folded
                    func metric(_ state: BaselineState) -> ChargeRecalSnapshot.Metric? {
                        guard state.nValid > 0 else { return nil }
                        return .init(mu: state.baseline, sd: state.spread, n: state.nValid, st: state.status.rawValue)
                    }
                    let snap = ChargeRecalSnapshot(
                        epochDay: epochDay, hrv: metric(newestFold.hrv), rhr: metric(newestFold.restingHR),
                        resp: metric(newestFold.resp), skin: metric(newestFold.skinTemp)
                    )
                    let enc = JSONEncoder()
                    enc.outputFormatting = [.sortedKeys]
                    if let data = try? enc.encode(snap), let text = String(data: data, encoding: .utf8) {
                        store.setCoreHostState(text, forKey: "charge.baselines.recalSnapshot")
                    }
                }
            }
        }
        markPostLoopPhase("persist")
        // ── Fitness Age (Phase 2) , weekly, keyed to the week's Saturday ────────────────────────────
        // Roll the wearer's last 7 computed days, whichever strap they were worn on, into the Nes/HUNT inputs and upsert a weekly Fitness Age (+ an
        // optional VO₂max when a waist is set) under the same "-noop" source. Idempotent on the Saturday
        // key, so the number refines through the week and finalises on Saturday. Engine = FitnessAgeEngine
        // (StrandAnalytics), fully unit-tested; the body term cancels so the headline needs no body metric.
        guard let ownDays = await input({ try await wearer.unionComputedDailyMetricsChecked(from: oldestDay, to: newestDay) }) else {
            return nil
        }
        let fa7 = ownDays.sorted { $0.day < $1.day }.suffix(7)
        // The Fitness Age gate + compute read the PERSISTED/MERGED last-7 days , the SAME history the
        // readiness card + dashboard show , NOT this pass's freshly scored `window.dailies`. A recompute only
        // re-scores nights whose raw HR still lives in the store, so a nightly wearer whose card reads
        // "7 of 7 nights" could still leave the engine seeing <4 RHR nights on `window.dailies`, and Fitness Age
        // never computed (Vitality did , it needs only 3 of ANY input, which is why Body Age showed but
        // Fitness Age did not). Kept SEPARATE from `fa7` so Vitality (below), which already computes, is
        // untouched. Gate on the UNION of the pre-rewrite persisted history and THIS pass's fresh scores
        // (by day, fresh wins), so an RHR night counts whether it survives in the store, was just scored,
        // or came from an import. The gate + compute live in `fitnessAgeRows`, shared with the manual
        // "refresh Fitness Age" button so the two can never drift.
        var faGateByDay: [String: DailyMetric] = [:]
        for d in faPriorDaily { faGateByDay[d.day] = d }
        for d in ownDays { faGateByDay[d.day] = d }
        let faGate7 = Array(faGateByDay.values.sorted { $0.day < $1.day }.suffix(7))
        let faPts = Self.fitnessAgeRows(
            gateDays: faGate7, age: profile.age, sex: profile.sex, waistCm: profile.waistCm,
            heightCm: profile.heightCm, weightKg: profile.weightKg, computedId: computedId,
            satKey: DailyAnalysis.saturdayKey(onOrBefore: newestDay), maxHR: maxHeartRateToday.bpm)
        do {
            try await Self.storeWeek(faPts, keys: Self.fitnessAgeKeys, satKey: DailyAnalysis.saturdayKey(onOrBefore: newestDay),
                                     provenance: Self.vo2MaxProvenance(points: faPts, waistCm: profile.waistCm),
                                     store: store, computedId: computedId)
        } catch { unfinishedPasses += 1 }

        // ── Vitality / Body Age (Phase 7) , weekly, keyed to the week's Saturday ────────────────────
        // Roll the last 7 days' wearable signals into the mortality-hazard model and upsert a weekly
        // Vitality (0–100) + Body Age. VitalityEngine gates on ≥3 inputs, so a sparse week writes nothing.
        // (VO₂max is omitted here , fitness is already its own Fitness Age headline; Vitality leans on
        // resting HR, sleep duration + regularity, HRV-vs-age-norm, and steps.)
        do {
            try await Self.storeVitality(last7: Array(fa7), age: profile.age,
                                         satKey: DailyAnalysis.saturdayKey(onOrBefore: newestDay),
                                         store: store, computedId: computedId)
        } catch { unfinishedPasses += 1 }
        // Fork: each day's sustained workout peak, which the next pass reads for the measured maximum heart
        // rate (MaxHRPeakSeries.swift, `MaxHeartRate.measuredLevels`). Banked after the days are scored, so a
        // workout this pass detected counts from the next day on, never for its own day.
        await bankWorkoutPeaks(store: store, strapId: deviceId, computedId: computedId,
                               oldestDay: oldestDay, newestDay: newestDay, tzOffset: tzOffset,
                               allowDayReuse: allowDayReuse, reusedDays: reusedDaySet)
        // Fork: daily-rhythm readout (CosinorAge beta), once per local day (DailyAnalysis+RhythmAge.swift).
        if settings.rhythmAge {
            await runRhythmAgePassIncremental(store: store, strapId: deviceId, computedId: computedId, age: profile.age,
                                              sex: profile.sex, day: newestDay, tzOffset: tzOffset,
                                              allowDayReuse: allowDayReuse)
        }

        // ── Stress proxy (#R-stress-chart), DAILY, gap-filled under the canonical "my-whoop" source ─────
        // Written under `MetricResolver.whoopSource` (NOT the "-noop" computed sibling every other block here
        // uses) because that's the id BOTH readers actually check: `StressView` reads
        // `repo.series(key: "stress", source: "my-whoop")`, and `plot_metric`'s generic fallback reads the
        // same source — neither ever looks at a "-noop" id for this key. Gap-filled, never overwritten: a
        // day that already has a stress value (an import, or a previous pass) keeps it, so a live day's
        // number is stable across passes and an imported day is never silently replaced by a differently-
        // windowed recomputation.
        //
        // The one exception is a manual "Recalibrate baseline": the days whose window reaches back across
        // it are re-read against the nights after it (`StressMath.proxyRepairs`), NOOP's own rows only, so the
        // Stress score stops comparing against the baseline the wearer just reset.
        let daysForStress = Array((faGateByDay.values.sorted { $0.day < $1.day }))
        if !daysForStress.isEmpty {
            let stressCut = settings.stressCut
            let existingStress = Dictionary(
                ((try? await store.metricSeries(deviceId: MetricResolver.whoopSource, key: "stress",
                                                 from: oldestDay, to: newestDay)) ?? [])
                    .map { ($0.day, $0.value) }, uniquingKeysWith: { _, b in b })
            var stressRows = StressMath.proxyRows(days: daysForStress, cut: stressCut)
                .filter { existingStress[$0.day] == nil }
            var staleStressDays: [String] = []
            if stressCut != .none {
                let imported = Set(((try? await store.dailyMetrics(deviceId: MetricResolver.whoopSource,
                                                                   from: oldestDay, to: newestDay)) ?? [])
                    .map(\.day))
                let repair = StressMath.proxyRepairs(days: daysForStress, cut: stressCut,
                                                     existing: existingStress, importedDays: imported)
                let filled = Set(stressRows.map(\.day))
                stressRows += repair.upserts.filter { !filled.contains($0.day) }
                staleStressDays = repair.deletions
            }
            if !stressRows.isEmpty {
                _ = try? await store.upsertMetricSeries(stressRows, deviceId: MetricResolver.whoopSource)
            }
            for day in staleStressDays {
                _ = try? await store.deleteMetricSeriesPoint(deviceId: MetricResolver.whoopSource, day: day, key: "stress")
            }
        }

        markPostLoopPhase("weekly")
        return ScorePublicationOutcome(
            persistedDays: Set(window.dailies.map(\.day)),
            scanFingerprintsCount: committedScanFingerprintsCount
        )
    }

    private nonisolated static let optionalVitalsShadowKeys = [
        "rr_gap_observed", "rr_gap_missing", "rr_gap_ambiguous", "rr_gap_mnar", "hrv_lt_mean_rr",
        "hrv_lt_rmssd", "hrv_lt_jitter_r1", "hrv_rr_hr_ratio", "rhr_low5", "rhr_low30",
    ]

    private nonisolated static func vitalsShadowPoints(_ outcome: NightlyVitals.Outcome, day: String) -> [MetricPoint] {
        let a = outcome.audit
        let values: [(String, Double?)] = [
            ("rr_gap_observed", outcome.gapAudit.map { Double($0.observedBeats) }),
            ("rr_gap_missing", outcome.gapAudit.map { Double($0.estimatedMissingBeats) }),
            ("rr_gap_ambiguous", outcome.gapAudit.map { Double($0.ambiguousEdgeCount) }),
            ("rr_gap_mnar", outcome.gapAudit.map { $0.mnarRiskFlag ? 1 : 0 }),
            ("hrv_lt_mean_rr", outcome.matchedMeanRrMs),
            ("hrv_lt_rmssd", outcome.hrvMs),
            ("hrv_lt_reason", Double(outcome.hrvReason.rawValue)),
            ("hrv_lt_rule", Double(a.ruleVersion)),
            ("hrv_lt_artefact_frac", a.artefactFraction),
            ("hrv_lt_beats_in", Double(a.beatsIn)),
            ("hrv_lt_beats_used", Double(a.beatsUsed)),
            ("hrv_lt_n_ectopic", Double(a.nEctopic)),
            ("hrv_lt_n_missed", Double(a.nMissed)),
            ("hrv_lt_n_extra", Double(a.nExtra)),
            ("hrv_lt_n_longshort", Double(a.nLongShort)),
            ("hrv_lt_n_range", Double(a.nRangeRejected)),
            ("hrv_lt_windows_valid", Double(a.windowsValid)),
            ("hrv_lt_windows_total", Double(a.windowsTotal)),
            ("hrv_lt_gated_s", Double(a.gatedSeconds)),
            ("hrv_lt_mask_coverage", a.maskCoverage),
            ("hrv_lt_jitter_r1", a.jitterR1),
            ("hrv_rr_scale", a.rrScale),
            ("hrv_rr_hr_ratio", a.rrHrRatio),
            ("rhr_low5", outcome.rhrLow5),
            ("rhr_low30", outcome.rhrLow30),
            ("rhr_reason", Double(outcome.rhrReason.rawValue)),
        ]
        return values.compactMap { key, value in
            guard let value, value.isFinite else { return nil }
            return MetricPoint(day: day, key: key, value: value)
        }
    }
}
