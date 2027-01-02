import Foundation
import WhoopStore

// ChargeBaselines.swift — which nights the Charge baselines are folded from (#2525).
//
// Charge scores a night against personal baselines for HRV, resting HR, respiration and skin
// temperature. Before #2525 those baselines were folded from the WHOLE imported vendor history plus only
// the nights of the current scan window (21 by default). The wearer's own older nights dropped out on
// every pass while the import never did, so an import kept roughly a third of the weight for good, pinned
// to the wearer's state at the end of their subscription however old that was.
//
// The rule here is a correction of which nights count, not a new scoring method:
//   - Only nights inside a fixed calendar window (`windowDays`, counted back from the anchor day) count.
//     The window is the scan window's own 21 days, so a wearer with no import folds exactly the nights the
//     21-day pass always folded; what changes is that an imported night ages out like an own one, and
//     that a full-history repair pass folds the same 21 days instead of the whole history.
//   - The wearer's own (NOOP-computed) nights are the baseline. Imported vendor nights only SEED it: they
//     take part while the own nights alone would not yet make a trusted baseline (`handoffNights`, the
//     model's own `minNightsTrust`), and drop out entirely once they would. The two sources are different
//     algorithms, so they are never mixed past the cold start.
//   - The rule keeps no state. Every call decides from the nights it is given.
//
// AI-34 (2026-11-10, fork) changes WHEN a baseline is taken, not how it is folded:
//   - Each scored day reads the nights BEFORE it (`anchorDay(forScoredDay:)`), never its own night and never
//     a later one. Before AI-34 one baseline was folded from the 21 nights ending today and every day of
//     the pass, after a rebuild the whole history, was scored against it: stored Charge matched today's
//     baseline (r 0.984) far better than the day's own (r 0.803), so a July night was judged against a
//     November resting HR and the history moved every time a new night arrived.
//   - The window is 90 days and the Charge configs learn their spread faster while young (`cfg(_:)`). On
//     the same real history the resting-HR z-scores had a standard deviation of 1.45 with prior nights over
//     21 days and 1.05 with this rule, where a calibrated spread gives 1.0.
//
// Pure and database-free; the engine feeds it this pass's fresh values plus the stored rows before the
// pass, the dashboard the stored rows. Dated exclusions apply to handoff counts and the nightly fold.
public enum ChargeBaselines {

    /// Calendar days of nightly history a Charge baseline reads, counted back from the anchor day and
    /// including it. The anchor is the day before the scored day (`anchorDay(forScoredDay:)`), so these are
    /// the 90 nights before it. 90 rather than the scan window's 21 because the spread folds at a 21-night
    /// half-life and needs that long to settle; the centre's 14-night half-life makes nights older than
    /// about six weeks nearly weightless, so the longer window barely moves it (AI-34).
    package static let windowDays: Int = 90

    /// Spread half-life (nights) of a Charge baseline while it is young (`earlyHalfLifeS = 7.0`).
    static let earlySpreadHalfLife: Double = 7.0

    /// The Charge fold of a metric's config: the same bounds, floor and half-lives, plus the early spread
    /// half-life. Charge's baselines fold through this; every other fold keeps the shared config unchanged.
    static func cfg(_ base: MetricCfg) -> MetricCfg {
        MetricCfg(minVal: base.minVal, maxVal: base.maxVal, floorSpread: base.floorSpread,
                  halfLifeB: base.halfLifeB, halfLifeS: base.halfLifeS, earlyHalfLifeS: earlySpreadHalfLife)
    }

    /// Charge configs for the four baselines it reads. HRV folds in `ln(RMSSD)` (`Baselines.hrvLnCfg`).
    package static var hrvCfg: MetricCfg { Baselines.hrvLnCfg }
    package static var restingHRCfg: MetricCfg { cfg(Baselines.restingHRCfg) }
    package static var respCfg: MetricCfg { cfg(Baselines.respCfg) }
    package static var skinTempCfg: MetricCfg { cfg(Baselines.metricCfg["skin_temp"]!) }

    /// One chronological night's inputs for zero-lookahead fever-guarded baseline folding.
    package struct NightInput: Equatable, Sendable {
        package let day: String
        package let hrvMs: Double?
        package let rhr: Double?
        package let resp: Double?
        package let skinTempC: Double?
        package let skinTempDevC: Double?
        package let userLoggedFever: Bool

        package init(day: String, hrvMs: Double?, rhr: Double?, resp: Double? = nil,
                    skinTempC: Double? = nil, skinTempDevC: Double? = nil,
                    userLoggedFever: Bool = false) {
            self.day = day
            self.hrvMs = hrvMs
            self.rhr = rhr
            self.resp = resp
            self.skinTempC = skinTempC
            self.skinTempDevC = skinTempDevC
            self.userLoggedFever = userLoggedFever
        }
    }

    /// Snapshot of all four EWMA baselines after folding a chronological sequence with fever skip-and-hold.
    package struct FeverGuardedState: Equatable, Sendable {
        package let hrv: BaselineState
        package let restingHR: BaselineState
        package let resp: BaselineState
        package let skinTemp: BaselineState
        package let feverDays: Set<String>

        package init(hrv: BaselineState, restingHR: BaselineState, resp: BaselineState,
                    skinTemp: BaselineState, feverDays: Set<String>) {
            self.hrv = hrv
            self.restingHR = restingHR
            self.resp = resp
            self.skinTemp = skinTemp
            self.feverDays = feverDays
        }
    }

    /// Fold a chronological series of nights (`oldest -> newest`) using `ln(RMSSD)` for HRV
    /// (`rejectHardOutliers: false`) and zero-lookahead `RecoveryScorer.isFever(...)` skip-and-hold so
    /// febrile nights never drag HRV, RHR, resp, or skin-temp baselines down.
    /// When `anchorDay` is provided, calendar age (`nightsSinceUpdate`) reflects the civil-day gap
    /// from each baseline's last accepted night to `anchorDay` identically whether missing nights are
    /// absent rows or explicit nils (C01).
    package static func foldWithFeverGuard(
        _ nights: [NightInput],
        hrvEpoch: Double = 0,
        recoveryEpoch: Double = 0,
        respEpoch: Double? = nil,
        anchorDay: String? = nil,
        exclusions: BaselineExclusionSet = .empty
    ) -> FeverGuardedState {
        let effRespEpoch = respEpoch ?? recoveryEpoch
        func beforeEpoch(_ day: String, _ epoch: Double) -> Bool {
            guard epoch > 0, let d = Baselines.isoEpochDay(day) else { return false }
            return Double(d) * 86_400.0 < epoch
        }

        var hrvState: BaselineState?
        var rhrState: BaselineState?
        var respState: BaselineState?
        var skinState: BaselineState?
        var hrvLastDay: Int?
        var rhrLastDay: Int?
        var respLastDay: Int?
        var skinLastDay: Int?
        var feverDays = Set<String>()

        for night in nights.sorted(by: { $0.day < $1.day }) {
            let dayNum = ChargeProvenanceKeys.isoEpochDay(night.day)
            let derivedSkinDev: Double? = {
                if let c = night.skinTempC, let s = skinState, s.usable {
                    return Baselines.roundedDelta2dp(c, state: s)
                }
                return night.skinTempDevC
            }()
            let hrvZ: Double? = {
                guard let h = night.hrvMs, let lnH = Baselines.hrvLn(ms: h),
                      let s = hrvState, s.usable else { return nil }
                return RecoveryScorer.zScore(lnH, mean: s.baseline, spread: s.spread)
            }()
            let rhrZ: Double? = {
                guard let r = night.rhr, let s = rhrState, s.usable else { return nil }
                return RecoveryScorer.zScore(s.baseline, mean: r, spread: s.spread)
            }()
            let reasons = exclusions.reasons(forDay: night.day)
            let fever = RecoveryScorer.isFever(
                skinTempDevC: derivedSkinDev,
                rhrZ: rhrZ,
                hrvZ: hrvZ,
                userLoggedFever: night.userLoggedFever || reasons.contains(.fever)
            )
            if fever { feverDays.insert(night.day) }
            if fever || !reasons.isEmpty {
                // Skip-and-hold all four baselines (center & spread preserved unchanged).
                if !beforeEpoch(night.day, hrvEpoch) {
                    hrvState = Baselines.update(hrvState, value: nil, cfg: hrvCfg, rejectHardOutliers: false)
                }
                if !beforeEpoch(night.day, recoveryEpoch) {
                    rhrState = Baselines.update(rhrState, value: nil, cfg: restingHRCfg)
                    skinState = Baselines.update(skinState, value: nil, cfg: skinTempCfg)
                }
                if !beforeEpoch(night.day, effRespEpoch) {
                    respState = Baselines.update(respState, value: nil, cfg: respCfg)
                }
                continue
            }

            if !beforeEpoch(night.day, hrvEpoch) {
                let prevN = hrvState?.nValid ?? 0
                let lnVal = night.hrvMs.flatMap(Baselines.hrvLn(ms:))
                hrvState = Baselines.update(hrvState, value: lnVal, cfg: hrvCfg, rejectHardOutliers: false)
                if let s = hrvState, s.nValid > prevN, let d = dayNum { hrvLastDay = d }
            }
            if !beforeEpoch(night.day, recoveryEpoch) {
                let prevRhrN = rhrState?.nValid ?? 0
                rhrState = Baselines.update(rhrState, value: night.rhr, cfg: restingHRCfg)
                if let s = rhrState, s.nValid > prevRhrN, let d = dayNum { rhrLastDay = d }

                let prevSkinN = skinState?.nValid ?? 0
                skinState = Baselines.update(skinState, value: night.skinTempC, cfg: skinTempCfg)
                if let s = skinState, s.nValid > prevSkinN, let d = dayNum { skinLastDay = d }
            }
            if !beforeEpoch(night.day, effRespEpoch) {
                let prevRespN = respState?.nValid ?? 0
                respState = Baselines.update(respState, value: night.resp, cfg: respCfg)
                if let s = respState, s.nValid > prevRespN, let d = dayNum { respLastDay = d }
            }
        }

        let anchorNum = anchorDay.flatMap(ChargeProvenanceKeys.isoEpochDay)
        func applyCalendarAge(_ state: BaselineState?, lastAcceptedDay: Int?) -> BaselineState? {
            guard let s = state, let anchorNum, let last = lastAcceptedDay, s.nValid > 0 else { return state }
            let calAge = max(0, anchorNum - last)
            let effAge = max(s.nightsSinceUpdate, calAge)
            guard effAge != s.nightsSinceUpdate else { return s }
            return BaselineState(
                baseline: s.baseline,
                spread: s.spread,
                nValid: s.nValid,
                nightsSinceUpdate: effAge,
                status: Baselines.computeStatus(nValid: s.nValid, nightsSinceUpdate: effAge)
            )
        }

        func fallback(_ cfg: MetricCfg) -> BaselineState {
            BaselineState(baseline: (cfg.minVal + cfg.maxVal) / 2.0, spread: cfg.floorSpread,
                          nValid: 0, nightsSinceUpdate: 0, status: .calibrating)
        }
        return FeverGuardedState(
            hrv: applyCalendarAge(hrvState, lastAcceptedDay: hrvLastDay) ?? fallback(hrvCfg),
            restingHR: applyCalendarAge(rhrState, lastAcceptedDay: rhrLastDay) ?? fallback(restingHRCfg),
            resp: applyCalendarAge(respState, lastAcceptedDay: respLastDay) ?? fallback(respCfg),
            skinTemp: applyCalendarAge(skinState, lastAcceptedDay: skinLastDay) ?? fallback(skinTempCfg),
            feverDays: feverDays
        )
    }

    /// The anchor of the baseline a day's Charge is scored against: the day BEFORE `day`, so the night being
    /// scored and every later night stay out of it. nil for an unparseable key, which leaves the caller an
    /// empty history (an unusable baseline, never one read from nights it cannot place).
    package static func anchorDay(forScoredDay day: String) -> String? {
        guard Baselines.isoEpochDay(day) != nil else { return nil }
        return HealthspanWindow.dayKey(day, plus: -1)
    }

    /// One metric's nightly history, oldest first. Values retain quarantined observations.
    /// Fold dated histories with `foldWithFeverGuard` using the same baseline exclusion policy.
    package struct History: Equatable, Sendable {
        /// `yyyy-MM-dd` keys, ascending, parallel to `values`.
        package let dayKeys: [String]
        /// The nightly values; nil is a night that exists but carried no value (skip-and-hold).
        package let values: [Double?]
        /// True while imported vendor nights still take part (the own nights are not yet trusted on
        /// their own and the window holds at least one imported night outside dated quarantine).
        package let seededByImport: Bool
        /// Valid own nights on or after the epoch inside the window: the count the handoff is decided on.
        package let ownValidNights: Int
        /// Imported nights outside dated quarantine (0 once the own nights have taken over).
        let importedNights: Int

        package init(dayKeys: [String], values: [Double?], seededByImport: Bool,
                    ownValidNights: Int, importedNights: Int) {
            self.dayKeys = dayKeys
            self.values = values
            self.seededByImport = seededByImport
            self.ownValidNights = ownValidNights
            self.importedNights = importedNights
        }
    }

    /// Build one metric's Charge history from the imported and own nights (#2525).
    ///
    /// - Parameters:
    ///   - imported: imported vendor nights as `(day, value)`; a nil value is a night the import covers
    ///     without that metric. A repeated day keeps its last value.
    ///   - own: NOOP-computed nights, same shape. A repeated day keeps its last value.
    ///   - anchorDay: the `yyyy-MM-dd` day the window ends on (the scoring pass's local today).
    ///   - cfg: the metric's baseline configuration, used to count the valid own nights exactly as the
    ///     fold will.
    ///   - baselineEpoch: the epoch (seconds) the caller's fold will drop earlier nights by: the manual
    ///     recalibration epoch, or a later device-era cut. Own nights before it do not count toward the
    ///     handoff, because the fold will not use them.
    ///   - excludedDays: fever days identified from own observations, for the own-history count.
    ///   - exclusions: dated holds for both own and imported nights.
    ///   - windowDays: see `windowDays`.
    ///   - handoffNights: valid own nights at which the imported nights stop taking part.
    ///
    /// Days are filtered with pure civil-day arithmetic (no time zone), keeping only days on or before the
    /// anchor and fewer than `windowDays` days before it. An unparseable key is dropped; an unparseable
    /// anchor yields an empty history, so a caller can only ever under-state a baseline, never read one
    /// from nights it cannot place. While seeding, an imported value wins a day both sources cover; an own
    /// night fills a day the import does not cover or covers without a value (the precedence of the
    /// dashboard's `mergeDaily` and of the engine merge before #2525, so a blank imported row can never
    /// shadow a night the strap measured). Kotlin twin: `ChargeBaselines.history`.
    package static func history(imported: [(day: String, value: Double?)],
                               own: [(day: String, value: Double?)],
                               anchorDay: String,
                               cfg: MetricCfg,
                               baselineEpoch: Double,
                               windowDays: Int = ChargeBaselines.windowDays,
                               handoffNights: Int = Baselines.minNightsTrust,
                               excludedDays: Set<String> = [],
                               exclusions: BaselineExclusionSet = .empty) -> History {
        let empty = History(dayKeys: [], values: [], seededByImport: false, ownValidNights: 0, importedNights: 0)
        guard windowDays > 0, let anchor = Baselines.isoEpochDay(anchorDay) else { return empty }
        let inWindow: (String) -> Bool = { day in
            guard let d = Baselines.isoEpochDay(day) else { return false }
            return d <= anchor && anchor - d < windowDays
        }

        var ownByDay: [String: Double?] = [:]
        for night in own where inWindow(night.day) { ownByDay[night.day] = night.value }
        let ownKeys = ownByDay.keys.sorted()
        let ownValues = ownKeys.map { ownByDay[$0]! }
        func excludedFromOwnHandoff(_ day: String) -> Bool {
            excludedDays.contains(day) || exclusions.isExcluded(day: day)
        }
        let ownValuesForCount = zip(ownKeys, ownValues).map { day, value in
            excludedFromOwnHandoff(day) ? nil : value
        }
        let ownValid = Baselines.foldHistory(ownValuesForCount, dayKeys: ownKeys, cfg: cfg,
                                             baselineEpoch: baselineEpoch,
                                             rejectHardOutliers: cfg != Self.hrvCfg).nValid

        var importedByDay: [String: Double?] = [:]
        for night in imported where inWindow(night.day) { importedByDay[night.day] = night.value }

        // Handed off, or nothing to seed with: the own nights are the whole history.
        if ownValid >= handoffNights || importedByDay.isEmpty {
            return History(dayKeys: ownKeys, values: ownValues, seededByImport: false,
                           ownValidNights: ownValid, importedNights: 0)
        }

        // Seeding: every imported night in the window, then the own nights on the days it leaves open. The
        // map's values are Optional, so `merged[day]` is `.some(nil)` for an imported night without a value:
        // that slot is open too, and the own night fills it. An own night without a value still registers
        // the day (a missing night), exactly as it would with no import.
        var merged = importedByDay
        for (day, value) in ownByDay {
            if let existing = merged[day], existing != nil { continue }   // an imported value wins
            merged[day] = value
        }
        let keys = merged.keys.sorted()
        // Keep hold rows for calendar age and fever diagnostics in the final fold.
        let importSeedCount = importedByDay.keys.lazy.filter { !exclusions.isExcluded(day: $0) }.count
        return History(dayKeys: keys, values: keys.map { merged[$0]! }, seededByImport: importSeedCount > 0,
                       ownValidNights: ownValid, importedNights: importSeedCount)
    }

    /// Logged or inferred own fever days inside the window, classified against quarantined baselines.
    package static func ownFeverDays(
        ownNights: [NightInput],
        anchorDay: String,
        hrvEpoch: Double = 0,
        recoveryEpoch: Double = 0,
        respEpoch: Double? = nil,
        windowDays: Int = ChargeBaselines.windowDays,
        exclusions: BaselineExclusionSet = .empty
    ) -> Set<String> {
        guard windowDays > 0, let anchor = Baselines.isoEpochDay(anchorDay) else { return [] }
        let filtered = ownNights.filter { n in
            guard let d = Baselines.isoEpochDay(n.day) else { return false }
            return d <= anchor && anchor - d < windowDays
        }
        guard !filtered.isEmpty else { return [] }
        return foldWithFeverGuard(
            filtered, hrvEpoch: hrvEpoch, recoveryEpoch: recoveryEpoch, respEpoch: respEpoch,
            anchorDay: anchorDay, exclusions: exclusions
        ).feverDays
    }

    /// The Charge baselines the dashboard reads, resolved from the stored daily rows with the same rule the
    /// engine's pass-2 fold applies (#2525), so the "What shaped it" rows, the calibration count and the
    /// confidence tier describe the baseline the Charge headline was scored against.
    package struct Resolved: Equatable, Sendable {
        package let hrvHistory: History
        let restingHRHistory: History
        let respHistory: History
        package let hrv: BaselineState
        package let restingHR: BaselineState
        package let resp: BaselineState
        package let skinTemp: BaselineState?
        package let feverDays: Set<String>

        package init(hrvHistory: History, restingHRHistory: History, respHistory: History,
                    hrv: BaselineState, restingHR: BaselineState, resp: BaselineState,
                    skinTemp: BaselineState? = nil, feverDays: Set<String> = []) {
            self.hrvHistory = hrvHistory
            self.restingHRHistory = restingHRHistory
            self.respHistory = respHistory
            self.hrv = hrv
            self.restingHR = restingHR
            self.resp = resp
            self.skinTemp = skinTemp
            self.feverDays = feverDays
        }
    }

    /// Resolve the HRV, resting-HR and respiration baselines `scoredDay`'s Charge is scored against, from
    /// stored rows: `imported` are the imported vendor rows, `own` the NOOP-computed ("-noop") rows. Only the
    /// nights before `scoredDay` take part (`anchorDay(forScoredDay:)`). HRV folds on `hrvEpoch`, resting HR
    /// and respiration on `recoveryEpoch`, exactly as the engine does. The engine additionally cuts
    /// respiration at a device-era boundary (#459), which needs a per-night source the stored rows do not
    /// carry; the two agree for every single-brand history. Kotlin twin: `ChargeBaselines.resolve`.
    package static func resolve(imported: [DailyMetric], own: [DailyMetric], scoredDay: String,
                               hrvEpoch: Double, recoveryEpoch: Double,
                               userLoggedFeverDays: Set<String> = [],
                               exclusions: BaselineExclusionSet = .empty) -> Resolved {
        let hrvCfg = Self.hrvCfg, rhrCfg = Self.restingHRCfg, respCfg = Self.respCfg
        let anchorDay = anchorDay(forScoredDay: scoredDay) ?? ""
        let datedExclusions = exclusions.includingLoggedFeverDays(userLoggedFeverDays)
        let ownInputs = own.map { row in
            NightInput(day: row.day, hrvMs: row.avgHrv, rhr: row.restingHr.map(Double.init),
                       resp: row.respRateBpm, skinTempC: row.skinTempC, skinTempDevC: row.skinTempDevC)
        }
        let ownFever = ownFeverDays(
            ownNights: ownInputs, anchorDay: anchorDay,
            hrvEpoch: hrvEpoch, recoveryEpoch: recoveryEpoch, exclusions: datedExclusions
        )
        let hrvHistory = history(imported: imported.map { (day: $0.day, value: $0.avgHrv.flatMap(Baselines.hrvLn(ms:))) },
                                 own: own.map { (day: $0.day, value: $0.avgHrv.flatMap(Baselines.hrvLn(ms:))) },
                                 anchorDay: anchorDay, cfg: hrvCfg, baselineEpoch: hrvEpoch,
                                 excludedDays: ownFever, exclusions: datedExclusions)
        let rhrHistory = history(imported: imported.map { (day: $0.day, value: $0.restingHr.map(Double.init)) },
                                 own: own.map { (day: $0.day, value: $0.restingHr.map(Double.init)) },
                                 anchorDay: anchorDay, cfg: rhrCfg, baselineEpoch: recoveryEpoch,
                                 excludedDays: ownFever, exclusions: datedExclusions)
        let respHistory = history(imported: imported.map { (day: $0.day, value: $0.respRateBpm) },
                                  own: own.map { (day: $0.day, value: $0.respRateBpm) },
                                  anchorDay: anchorDay, cfg: respCfg, baselineEpoch: recoveryEpoch,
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
        var skinCByDay: [String: Double] = [:]
        var skinDevByDay: [String: Double] = [:]
        for row in imported + own {
            if let c = row.skinTempC { skinCByDay[row.day] = c }
            if let d = row.skinTempDevC { skinDevByDay[row.day] = d }
        }
        let allDays = Set(hrvHistory.dayKeys)
            .union(rhrHistory.dayKeys)
            .union(respHistory.dayKeys)
            .sorted()
        let nights = allDays.map { day in
            NightInput(day: day, hrvMs: hrvMsByDay[day], rhr: rhrByDay[day], resp: respByDay[day],
                       skinTempC: skinCByDay[day], skinTempDevC: skinDevByDay[day])
        }
        let folded = foldWithFeverGuard(nights, hrvEpoch: hrvEpoch, recoveryEpoch: recoveryEpoch,
                                        anchorDay: anchorDay, exclusions: datedExclusions)
        return Resolved(
            hrvHistory: hrvHistory, restingHRHistory: rhrHistory, respHistory: respHistory,
            hrv: folded.hrv, restingHR: folded.restingHR, resp: folded.resp,
            skinTemp: folded.skinTemp, feverDays: folded.feverDays)
    }

    /// The Recovery test-mode line naming what each Charge baseline was folded from this pass. Per metric,
    /// `own/N` means the own nights alone, N of them valid; `seed/N+M` means N valid own nights still seeded
    /// by M imported nights. It reports only the composition the engine decided, not why the wearer's values
    /// moved. Kotlin twin: `ChargeBaselines.logLine`, byte-identical.
    package static func logLine(anchorDay: String, hrv: History, restingHR: History, resp: History,
                               skin: History, windowDays: Int = ChargeBaselines.windowDays) -> String {
        let part: (History) -> String = { h in
            h.seededByImport ? "seed/\(h.ownValidNights)+\(h.importedNights)" : "own/\(h.ownValidNights)"
        }
        return "charge baseline anchor=\(anchorDay) window=\(windowDays)d hrv=\(part(hrv)) " +
            "rhr=\(part(restingHR)) resp=\(part(resp)) skin=\(part(skin))"
    }
}
