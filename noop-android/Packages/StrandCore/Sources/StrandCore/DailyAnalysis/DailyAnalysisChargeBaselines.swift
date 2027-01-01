import Foundation
import WhoopProtocol
import WhoopStore
import StrandAnalytics

extension DailyAnalysis {
    /// The four Charge baselines `scoredDay` is scored against, and the histories they were folded from
    /// (for the trace and W5.4 provenance). The respiration device era is decided over the nights the
    /// baseline can see, so a strap switch after `scoredDay` cannot cut nights out of its baseline.
    struct DayChargeBaselines {
        let profile: AnalyticsEngine.ProfileBaselines
        let folded: ChargeBaselines.FeverGuardedState
        let anchorDay: String
        let ownFeverDays: Set<String>
        let hrv: ChargeBaselines.History, restingHR: ChargeBaselines.History
        let resp: ChargeBaselines.History, skin: ChargeBaselines.History
    }

    struct ChargeBaselineReplay {
        let journalReader: StoreReader
        let userLoggedFeverDays: Set<String>
        let allOwnNightInputs: [ChargeBaselines.NightInput]
        let chargeBaselines: (String) -> DayChargeBaselines
    }

    func prepareChargeBaselines(store: WhoopStore, settings: AnalysisSettings, oldestDay: String,
                                newestDay: String, hist: [DailyMetric], hrvEpoch: Double, recoveryEpoch: Double,
                                wearer: StoreReader, replay: ReplayedNights) async -> ChargeBaselineReplay? {
        let scoredNights = replay.scoredNights
        let nightlyHrvByDay = replay.nightlyHrvByDay
        let nightlyRhrByDay = replay.nightlyRhrByDay
        let nightlyRespByDay = replay.nightlyRespByDay
        let nightlySkinByDay = replay.nightlySkinByDay
        let resolvedScoreOwnerByDay = replay.resolvedScoreOwnerByDay
        // The baseline belongs to the wearer: a strap that got a new id, or a second strap, goes on with it. So the
        // stored nights of every strap count, also those inside this pass's window. Under its own id the pass writes the
        // rows in the window, so there it reads only the nights before, and the ones that stay (`StoredDays`).
        // `CoreRead.evaluateChargeContext` explains the score from the same nights.
        let priorOwnFrom = HealthspanWindow.dayKey(oldestDay, plus: -ChargeBaselines.windowDays)
        let priorOwnTo = HealthspanWindow.dayKey(oldestDay, plus: -1)
        var storedOwnByDay: [String: DailyMetric] = [:]
        // A night with too little in it is no measure for others (`NightReadings.isUsual`). What this pass counted goes first.
        var unusual: Set<String>
        do {
            let computedIds = wearer.sourceIDs(for: .computed).map(\.value)
            let ownComputedId = StoreReader.resolveSourceIDs(for: .computed, activeDeviceId: deviceId, registeredWhoopIds: [])
                .first?.value ?? (deviceId + "-noop")
            unusual = try await NightReadings.unusualDays(store: store, deviceIds: computedIds, from: priorOwnFrom, to: newestDay)
                .subtracting(replay.countedNights.keys)
                .union(replay.countedNights.filter { !$0.value.isUsual }.keys)
            for id in computedIds {
                let to = id == ownComputedId ? priorOwnTo : newestDay
                for row in try await store.dailyMetrics(deviceId: id, from: priorOwnFrom, to: to) {
                    storedOwnByDay[row.day] = storedOwnByDay[row.day].map { StoreReader.coalesceDay($0, row) } ?? row
                }
            }
        } catch {
            // Nights that could not be read are not a baseline that is still building.
            host.diagnostic("score inputs unavailable", domain: nil)
            unfinishedPasses += 1
            return nil
        }
        for kept in replay.keptDays {
            storedOwnByDay[kept.row.day] = storedOwnByDay[kept.row.day].map { StoreReader.coalesceDay(kept.row, $0) } ?? kept.row
        }
        let storedOwnRows = storedOwnByDay.values.filter { !unusual.contains($0.day) }.sorted { $0.day < $1.day }
        func importedNights(_ value: (DailyMetric) -> Double?) -> [(day: String, value: Double?)] {
            hist.map { (day: $0.day, value: value($0)) }
        }
        /// This pass's fresh nights, and the stored own nights where it measured none.
        /// Both sources pass through `transform` so log-domain metrics (HRV in `ln(RMSSD)`) stay in the
        /// exact same domain across the entire 90-day baseline window (`RC-H4.1a`).
        func ownNights(_ byDay: [String: Double?],
                       stored: (DailyMetric) -> Double?,
                       transform: (Double) -> Double? = { $0 }) -> [(day: String, value: Double?)] {
            var merged: [String: Double?] = [:]
            for row in storedOwnRows { merged[row.day] = stored(row).flatMap(transform) }
            for (day, value) in byDay where !unusual.contains(day) {
                let measured = value.flatMap(transform)
                if measured != nil || !merged.keys.contains(day) { merged.updateValue(measured, forKey: day) }
            }
            return merged.map { (day: $0.key, value: $0.value) }
        }

        // Which SOURCE measured each night's respiration — the input `Baselines.deviceEraEpoch` (#459)
        // needs, and respiration is a metric that requires it: a WHOOP export reports its OWN measured rate
        // (~16.1 for this history) while an Oura ring reports the rate its firmware measured (~14.6), and
        // NOOP's own RSA estimate is a third method again. Pooling them in one baseline turns a strap SWITCH
        // into a ~3σ illness-ward step against a ~0.52 bpm spread — a device artifact scored as physiology,
        // which is exactly the failure #459 named for HRV (Oura RMSSD ~120-155 ms vs WHOOP ~72-112 ms).
        //
        // `resolvedScoreOwnerByDay` — THIS PASS's freshly resolved per-day owner (`resolveDayOwner`,
        // straight off `DayOwnerResolver`, BEFORE any re-homing) — is the only per-night source this pass
        // knows, and it covers every own night the window holds. The imported rows in `hist` are stored
        // under `deviceId` (the import id) and are tagged `deviceId`, which buckets to WHOOP; the days this
        // engine scores are written under `computedId`, never into `hist`.
        var respSourceByDay: [String: String] = [:]
        for (day, owner) in resolvedScoreOwnerByDay { respSourceByDay[day] = owner }
        let respCandidateDays = Set(hist.map(\.day)).union(nightlyRespByDay.keys).sorted()
        // rhr/resp/skin honour the Charge-wide recalibration epoch (noop.recoveryBaselineEpoch); 0 = no-op,
        // so the manual Recalibrate re-anchors the whole Charge build-up (HRV + resting HR + resp + skin)
        // together. The respiration baseline is additionally scoped to the CURRENT device era.
        // `deviceEraEpoch` returns 0.0 for a single-brand history — every WHOOP-origin id (import, strap,
        // the "-noop" computed sibling, the Apple/HC riders) buckets to one brand — so a WHOOP-only user is
        // unaffected; `max` keeps whichever cut is LATER, since both mean "ignore nights before this".
        // KNOWN GAP, and pre-existing: the bucket is per BRAND, so it does not separate an imported WHOOP
        // vendor rate from NOOP's own RSA estimate on WHOOP nights; since #2525 the two meet only while the
        // import seeds. #459's primitive is likewise still unwired for the HRV and resting-HR baselines it
        // was written for; that is #459's own scope, not this change's.
        // `hrvEpoch` and `recoveryEpoch` were resolved once at the top of the pass (with `host` persistence
        // so DailyAnalysis and CoreRead always share the same recalibration epochs).
        let journalHistoryFrom = HealthspanWindow.dayKey(oldestDay, plus: -ChargeBaselines.windowDays - 7)
        let userLoggedFeverDays: Set<String>, datedExclusions: BaselineExclusionSet
        do {
            (userLoggedFeverDays, datedExclusions) = try await JournalRead.baselinePolicy(reader: wearer,
                                                                                          from: journalHistoryFrom, to: newestDay)
        } catch {
            host.diagnostic("score inputs unavailable", domain: nil)
            unfinishedPasses += 1
            return nil
        }
        let chargeHrvCfg = ChargeBaselines.hrvCfg, chargeRhrCfg = ChargeBaselines.restingHRCfg
        let chargeRespCfg = ChargeBaselines.respCfg, chargeSkinCfg = ChargeBaselines.skinTempCfg
        // Built once for the pass; each day's baseline below only filters them by its own window.
        let importedHrv = importedNights { $0.avgHrv.flatMap(Baselines.hrvLn(ms:)) }
        let importedRhr = importedNights { $0.restingHr.map(Double.init) }
        let importedResp = importedNights { $0.respRateBpm }
        let ownHrv = ownNights(nightlyHrvByDay, stored: { $0.avgHrv }, transform: Baselines.hrvLn(ms:))
        let ownRhr = ownNights(nightlyRhrByDay) { $0.restingHr.map(Double.init) }
        let ownResp = ownNights(nightlyRespByDay) { $0.respRateBpm }
        // Skin temperature has no imported counterpart (imported rows carry skinTempDevC, not the raw mean),
        // so its history is the own nights alone.
        let ownSkin = ownNights(nightlySkinByDay) { $0.skinTempC }
        var importedSkinDevByDay: [String: Double] = [:]
        for row in hist {
            if let dev = row.skinTempDevC { importedSkinDevByDay[row.day] = dev }
        }
        for row in storedOwnRows {
            if let dev = row.skinTempDevC, importedSkinDevByDay[row.day] == nil {
                importedSkinDevByDay[row.day] = dev
            }
        }

        // Build own-only NightInputs once for causal fever pre-classification (C02) and shadow challengers.
        var ownNightMap: [String: (hrv: Double?, rhr: Double?, resp: Double?, skinC: Double?, skinDev: Double?)] = [:]
        for row in storedOwnRows {
            ownNightMap[row.day] = (row.avgHrv, row.restingHr.map(Double.init), row.respRateBpm, row.skinTempC, row.skinTempDevC)
        }
        for night in scoredNights where !unusual.contains(night.daily.day) {
            let d = night.daily.day
            let hrv: Double? = nightlyHrvByDay[d] ?? night.daily.avgHrv
            let rhr: Double? = nightlyRhrByDay[d] ?? night.daily.restingHr.map(Double.init)
            let resp: Double? = nightlyRespByDay[d] ?? night.daily.respRateBpm
            let skinC: Double? = nightlySkinByDay[d] ?? night.nightlySkin ?? night.daily.skinTempC
            // The same nights the four histories below are made of (`ownNights`).
            let stored = storedOwnByDay[d]
            ownNightMap[d] = (hrv ?? stored?.avgHrv, rhr ?? stored?.restingHr.map(Double.init),
                              resp ?? stored?.respRateBpm, skinC ?? stored?.skinTempC,
                              night.daily.skinTempDevC ?? stored?.skinTempDevC)
        }
        let allOwnNightInputs: [ChargeBaselines.NightInput] = ownNightMap.keys.sorted().map { d in
            let v = ownNightMap[d]!
            return ChargeBaselines.NightInput(
                day: d, hrvMs: v.hrv, rhr: v.rhr, resp: v.resp,
                skinTempC: v.skinC, skinTempDevC: v.skinDev ?? importedSkinDevByDay[d],
                userLoggedFever: userLoggedFeverDays.contains(d)
            )
        }

        var chargeBaselinesByDay: [String: DayChargeBaselines] = [:]
        func chargeBaselines(forDay scoredDay: String) -> DayChargeBaselines {
            if let cached = chargeBaselinesByDay[scoredDay] { return cached }
            // An unparseable day yields "", which `history` reads as no history at all (unusable baselines).
            let anchor = ChargeBaselines.anchorDay(forScoredDay: scoredDay) ?? ""
            let respEraEpoch = Baselines.deviceEraEpoch(respCandidateDays.filter { $0 <= anchor }
                .map { (day: $0, sourceId: respSourceByDay[$0] ?? deviceId) })
            let respEpoch = max(recoveryEpoch, respEraEpoch)
            let ownFever = ChargeBaselines.ownFeverDays(
                ownNights: allOwnNightInputs, anchorDay: anchor,
                hrvEpoch: hrvEpoch, recoveryEpoch: recoveryEpoch, respEpoch: respEpoch, exclusions: datedExclusions
            )
            let hrvHistory = ChargeBaselines.history(imported: importedHrv, own: ownHrv, anchorDay: anchor,
                                                     cfg: chargeHrvCfg, baselineEpoch: hrvEpoch,
                                                     excludedDays: ownFever, exclusions: datedExclusions)
            let rhrHistory = ChargeBaselines.history(imported: importedRhr, own: ownRhr, anchorDay: anchor,
                                                     cfg: chargeRhrCfg, baselineEpoch: recoveryEpoch,
                                                     excludedDays: ownFever, exclusions: datedExclusions)
            let respHistory = ChargeBaselines.history(imported: importedResp, own: ownResp, anchorDay: anchor,
                                                      cfg: chargeRespCfg, baselineEpoch: respEpoch,
                                                      excludedDays: ownFever, exclusions: datedExclusions)
            let skinHistory = ChargeBaselines.history(imported: [], own: ownSkin, anchorDay: anchor,
                                                      cfg: chargeSkinCfg, baselineEpoch: recoveryEpoch,
                                                      excludedDays: ownFever, exclusions: datedExclusions)
            var hrvMsByDay: [String: Double] = [:]
            for (k, v) in zip(hrvHistory.dayKeys, hrvHistory.values) {
                if let v { hrvMsByDay[k] = Baselines.hrvMs(fromLn: v) }
            }
            var rhrByDay: [String: Double] = [:]
            for (k, v) in zip(rhrHistory.dayKeys, rhrHistory.values) {
                if let v { rhrByDay[k] = v }
            }
            var respByDay: [String: Double] = [:]
            for (k, v) in zip(respHistory.dayKeys, respHistory.values) {
                if let v { respByDay[k] = v }
            }
            var skinByDay: [String: Double] = [:]
            for (k, v) in zip(skinHistory.dayKeys, skinHistory.values) {
                if let v { skinByDay[k] = v }
            }
            let allDays = Set(hrvHistory.dayKeys)
                .union(rhrHistory.dayKeys)
                .union(respHistory.dayKeys)
                .union(skinHistory.dayKeys)
                .sorted()
            let nightInputs = allDays.map { d in
                ChargeBaselines.NightInput(
                    day: d, hrvMs: hrvMsByDay[d], rhr: rhrByDay[d], resp: respByDay[d],
                    skinTempC: skinByDay[d], skinTempDevC: importedSkinDevByDay[d],
                    userLoggedFever: userLoggedFeverDays.contains(d)
                )
            }
            let folded = ChargeBaselines.foldWithFeverGuard(
                nightInputs, hrvEpoch: hrvEpoch, recoveryEpoch: recoveryEpoch, respEpoch: respEpoch,
                anchorDay: anchor, exclusions: datedExclusions
            )
            let profile = AnalyticsEngine.ProfileBaselines(
                hrv: folded.hrv,
                restingHR: folded.restingHR,
                resp: folded.resp.usable ? folded.resp : nil,
                skinTemp: folded.skinTemp.usable ? folded.skinTemp : nil)
            let built = DayChargeBaselines(profile: profile, folded: folded, anchorDay: anchor,
                                           ownFeverDays: ownFever, hrv: hrvHistory,
                                           restingHR: rhrHistory, resp: respHistory, skin: skinHistory)
            chargeBaselinesByDay[scoredDay] = built
            return built
        }
        // #1614: the per-night HRV fold, traced. HRV ONLY, deliberately: it is Charge's dominant driver
        // and the one whose spread the score divides by, so tracing all four baselines would quadruple
        // the log for the three that are not the question being asked. Capped at the last 14 nights,
        // which is enough to see whether the spread is lifting without an established user's history
        // burying the rest of the export. The whole history is still folded, so the state is unchanged
        // and the trace cannot describe a baseline the scorer is not using. #2525 adds one line naming
        // what each of the four baselines was folded from (own nights, or own nights still seeded by the
        // import), read off the same histories the folds below consume. Since AI-34 every day has its own
        // baseline; the trace describes the newest day's, the one today's Charge is scored against.
        if settings.traces(.recovery) {
            let newest = chargeBaselines(forDay: newestDay)
            host.diagnostic(ChargeBaselines.logLine(anchorDay: newest.anchorDay, hrv: newest.hrv,
                                                    restingHR: newest.restingHR, resp: newest.resp,
                                                    skin: newest.skin), domain: .recovery)
            let traced = Baselines.foldHistoryTrace(newest.hrv.values, dayKeys: newest.hrv.dayKeys, cfg: chargeHrvCfg,
                                                    metric: "hrv",
                                                    baselineEpoch: hrvEpoch,
                                                    tail: 14)
            for line in traced.lines { host.diagnostic(line, domain: .recovery) }
        }

        return ChargeBaselineReplay(journalReader: wearer, userLoggedFeverDays: userLoggedFeverDays,
                                    allOwnNightInputs: allOwnNightInputs, chargeBaselines: chargeBaselines(forDay:))
    }
}
