import Foundation

/// Personal-baseline banding for the Health Monitor's vital tiles.
///
/// In-range is judged against the user's OWN trailing baseline (the Winsorized EWMA
/// the rest of `Baselines` builds) once that baseline is trusted — `Baselines.minNightsTrust`
/// (14) valid nights and not stale. Until then, and again whenever a wear gap makes the
/// baseline stale, the fixed population range is the fallback.
///
/// `MetricCfg`'s physiological bounds stay an absolute outer guard either way. They are
/// deliberately NOT used as the in-range band: doing so would resurrect the exact false
/// positive this fixes — a perfectly normal personal HRV of 35 ms reading permanently
/// out-of-range against the 40–120 population band. The bounds only catch values that are
/// implausible for any human (e.g. an HRV of 300 ms), which no personal spread should excuse.
///
/// APPROXIMATE — informational, not a diagnosis.
public enum VitalBands {

    package enum Band: String, Equatable, Sendable { case inRange, outOfRange, noData }

    /// Directional vital evaluation (`favorable | inRange | adverse | noData`).
    public enum DirectionalStatus: String, Equatable, Sendable, Codable {
        case favorable, inRange, adverse, noData
    }

    /// Physiological directionality of a vital sign.
    package enum Direction: String, Equatable, Sendable {
        /// Higher is favorable (e.g. HRV): only `z < -sigmaK` is adverse; `z > +sigmaK` is favorable.
        case higherIsBetter
        /// Lower is favorable (e.g. RHR, Resp): only `z > +sigmaK` is adverse; `z < -sigmaK` is favorable.
        case lowerIsBetter
        /// Symmetric (e.g. Skin Temp): `|z| > sigmaK` is adverse in either direction.
        case twoSided
    }

    /// Named vital metric with canonical log-transform and directionality rules.
    public enum Metric: String, Equatable, Sendable {
        case hrv, restingHR, respiration, skinTemp, spo2
    }

    /// Classify the already resolved usual range without estimating a second baseline.
    public static func status(metric: Metric, value: Double, low: Double, high: Double) -> DirectionalStatus {
        guard value.isFinite, low.isFinite, high.isFinite, low <= high else { return .noData }
        if (low...high).contains(value) { return .inRange }
        switch metric {
        case .hrv, .spo2: return value > high ? .favorable : .adverse
        case .restingHR, .respiration: return value < low ? .favorable : .adverse
        case .skinTemp: return .adverse
        }
    }

    /// How the band was judged — drives the tile's caption wording.
    package enum Basis: String, Equatable, Sendable { case personal, population }

    package struct Result: Equatable, Sendable {
        package let band: Band
        package let status: DirectionalStatus
        package let basis: Basis
        /// Valid nights backing the personal baseline (0 when none).
        package let nights: Int
        package init(band: Band, basis: Basis, nights: Int, status: DirectionalStatus? = nil) {
            self.band = band
            self.basis = basis
            self.nights = nights
            if let status {
                self.status = status
            } else {
                switch band {
                case .inRange: self.status = .inRange
                case .outOfRange: self.status = .adverse
                case .noData: self.status = .noData
                }
            }
        }
    }

    /// |z| at or below this is in-range vs the personal baseline — about 95% of the user's
    /// own normal nights.
    package static let sigmaK: Double = 2.0

    /// Band a named vital metric with canonical `ln(ms)` transform (for HRV) and directional rules:
    /// HRV (`z < -2.0` adverse, `z > +2.0` favorable), RHR & Resp (`z > +2.0` adverse, `z < -2.0` favorable),
    /// Skin Temp two-sided (`|z| > 2.0` adverse).
    package static func band(metric: Metric,
                            value: Double?,
                            history: [Double?],
                            populationRange: ClosedRange<Double>) -> Result {
        switch metric {
        case .hrv:
            return band(value: value, history: history, populationRange: populationRange,
                        cfg: Baselines.hrvLnCfg, direction: .higherIsBetter, logTransform: true)
        case .restingHR:
            return band(value: value, history: history, populationRange: populationRange,
                        cfg: Baselines.restingHRCfg, direction: .lowerIsBetter, logTransform: false)
        case .respiration:
            return band(value: value, history: history, populationRange: populationRange,
                        cfg: Baselines.respCfg, direction: .lowerIsBetter, logTransform: false)
        case .skinTemp:
            let cfg: MetricCfg = value.map(isAbsoluteSkinTemp) == true
                ? (Baselines.metricCfg["skin_temp"] ?? skinTempDeviationCfg)
                : skinTempDeviationCfg
            let matchedHistory = value.map { skinTempHistory(matching: $0, in: history) } ?? history
            return band(value: value, history: matchedHistory, populationRange: populationRange,
                        cfg: cfg, direction: .twoSided, logTransform: false)
        case .spo2:
            return band(value: value, history: history, populationRange: populationRange,
                        cfg: nil, direction: .higherIsBetter, logTransform: false)
        }
    }

    /// Band a single vital `value`.
    package static func band(value: Double?,
                            history: [Double?],
                            populationRange: ClosedRange<Double>,
                            cfg: MetricCfg?,
                            direction: Direction = .twoSided,
                            logTransform: Bool = false) -> Result {
        guard let value else { return Result(band: .noData, basis: .population, nights: 0, status: .noData) }
        guard let cfg else {
            let inPop = populationRange.contains(value)
            return Result(band: inPop ? .inRange : .outOfRange,
                          basis: .population, nights: 0,
                          status: inPop ? .inRange : .adverse)
        }

        let effectiveLog = logTransform || cfg == Baselines.hrvLnCfg || cfg == Baselines.readinessHRVLnCfg
        let evalValue: Double
        let evalHistory: [Double?]
        let rejectOutliers: Bool
        if effectiveLog {
            guard let lnV = Baselines.hrvLn(ms: value) else {
                return Result(band: .outOfRange, basis: .population, nights: 0, status: .adverse)
            }
            evalValue = lnV
            evalHistory = history.map { $0.flatMap(Baselines.hrvLn(ms:)) }
            rejectOutliers = false
        } else {
            evalValue = value
            evalHistory = history
            rejectOutliers = true
        }

        let state = Baselines.foldHistory(evalHistory, cfg: cfg, rejectHardOutliers: rejectOutliers)
        guard cfg.minVal <= evalValue && evalValue <= cfg.maxVal else {
            return Result(band: .outOfRange, basis: .population, nights: state.nValid, status: .adverse)
        }
        if state.trusted {
            let z = Baselines.deviation(evalValue, state: state).z
            switch direction {
            case .higherIsBetter:
                if z < -sigmaK {
                    return Result(band: .outOfRange, basis: .personal, nights: state.nValid, status: .adverse)
                }
                if z > sigmaK {
                    return Result(band: .inRange, basis: .personal, nights: state.nValid, status: .favorable)
                }
                return Result(band: .inRange, basis: .personal, nights: state.nValid, status: .inRange)
            case .lowerIsBetter:
                if z > sigmaK {
                    return Result(band: .outOfRange, basis: .personal, nights: state.nValid, status: .adverse)
                }
                if z < -sigmaK {
                    return Result(band: .inRange, basis: .personal, nights: state.nValid, status: .favorable)
                }
                return Result(band: .inRange, basis: .personal, nights: state.nValid, status: .inRange)
            case .twoSided:
                if abs(z) > sigmaK {
                    return Result(band: .outOfRange, basis: .personal, nights: state.nValid, status: .adverse)
                }
                return Result(band: .inRange, basis: .personal, nights: state.nValid, status: .inRange)
            }
        }
        let inPop = populationRange.contains(value)
        return Result(band: inPop ? .inRange : .outOfRange,
                      basis: .population, nights: state.nValid,
                      status: inPop ? .inRange : .adverse)
    }

    // MARK: - Skin temp (mixed semantics: absolute °C from CSV import vs ±°C on-device deviation)

    /// A skin-temp value >= 20 °C is read as an ABSOLUTE skin temperature; smaller magnitudes
    /// are read as a ±°C deviation. The WHOOP CSV export stores absolute °C in its skin-temp
    /// column while NOOP's on-device pipeline stores a deviation from the personal baseline, so
    /// a merged series is bimodal. The displayed value picks which kind its history keeps.
    /// Heuristic but physically safe: no real wrist skin temp is below 20 °C, and no real
    /// nightly deviation reaches ±20 °C.
    public static func isAbsoluteSkinTemp(_ v: Double) -> Bool { v >= 20.0 }

    /// Keep only history entries of the SAME kind (absolute vs deviation) as the displayed
    /// `value`; entries of the other kind become nil (missing nights) so the baseline that
    /// `band` folds isn't computed across two incompatible scales.
    package static func skinTempHistory(matching value: Double, in history: [Double?]) -> [Double?] {
        let absolute = isAbsoluteSkinTemp(value)
        return history.map { v in
            guard let v else { return nil }
            return isAbsoluteSkinTemp(v) == absolute ? v : nil
        }
    }

    /// Deviation-semantics config for on-device skin-temp rows: ±°C around the personal mean,
    /// guarded to a physically sane ±8 °C. (The standard `skin_temp` config in `Baselines`
    /// is the ABSOLUTE-°C one, used for CSV-imported rows.)
    static let skinTempDeviationCfg = MetricCfg(
        minVal: -8.0, maxVal: 8.0, floorSpread: 0.3, halfLifeB: 14.0, halfLifeS: 21.0)

    // MARK: - Calendar padding

    /// Calendar-align (day, value) rows keyed "yyyy-MM-dd" into a nightly series with nil for
    /// every absent day, so the baseline's staleness logic actually sees wear gaps. Stored rows
    /// simply skip days the strap wasn't worn; without padding, a user returning after two months
    /// would be banded against an ancient still-"trusted" baseline. Malformed day keys are dropped.
    /// Pure: fixed UTC math over the day keys only (no device clock).
    static func calendarSeries(_ rows: [(day: String, value: Double?)]) -> [Double?] {
        let f = DateFormatter()
        f.dateFormat = "yyyy-MM-dd"
        f.locale = Locale(identifier: "en_US_POSIX")
        f.timeZone = TimeZone(secondsFromGMT: 0)
        var cal = Calendar(identifier: .gregorian)
        cal.timeZone = TimeZone(secondsFromGMT: 0)!
        let dates = rows.compactMap { f.date(from: $0.day) }
        guard let first = dates.min(), let last = dates.max() else { return [] }
        // Last write wins for a duplicated day key, matching the dictionary the Kotlin port builds.
        var byDay: [String: Double?] = [:]
        for r in rows where f.date(from: r.day) != nil { byDay[r.day] = r.value }
        var out: [Double?] = []
        var d = first
        while d <= last {
            out.append(byDay[f.string(from: d)] ?? nil)
            guard let next = cal.date(byAdding: .day, value: 1, to: d) else { break }
            d = next
        }
        return out
    }
}
