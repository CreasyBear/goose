import Foundation

/// Diagnostic evidence from paired sleep measurements, independent of the Charge score.
public enum ChargeSaturationEvidence {
    /// One night, one common set of quality-accepted sleep windows for both quantities.
    package struct MatchedNight: Sendable {
        package let rmssdMs: Double
        package let meanRrMs: Double

        package init(rmssdMs: Double, meanRrMs: Double) {
            self.rmssdMs = rmssdMs
            self.meanRrMs = meanRrMs
        }

        fileprivate var valid: Bool {
            let cfg = Baselines.hrvCfg
            return (cfg.minVal...cfg.maxVal).contains(rmssdMs) && (300...2000).contains(meanRrMs)
        }
        fileprivate var ratio: Double { log(rmssdMs) / (meanRrMs / 1000) }
    }

    package enum Reason: Equatable, Sendable { case invalidMatchedNight, insufficientBaseline, flatRatioBaseline }
    package enum Verdict: Equatable, Sendable {
        case unavailable(Reason), clear, watch, likelyParasympatheticSaturation
    }
    public struct Result: Equatable, Sendable {
        /// Natural logarithm of RMSSD expressed in ms, divided by mean RR expressed in seconds.
        package let lnRmssdToRrRatio: Double?
        package let ratioZScore: Double?
        package let saturationVerdict: Verdict
        package let swc7DaySummary: HRVReadinessResult?
    }

    public struct Summary: Codable, Equatable, Sendable {
        package let saturationVerdict: String
        package let ratioZScore: Double?
        package let swc7DaySummary: HRVReadinessResult?
        public init(_ result: Result) {
            switch result.saturationVerdict {
            case .clear: saturationVerdict = "clear"
            case .watch: saturationVerdict = "watch"
            case .likelyParasympatheticSaturation: saturationVerdict = "likelyParasympatheticSaturation"
            case let .unavailable(reason): saturationVerdict = String(describing: reason)
            }
            ratioZScore = result.ratioZScore
            swc7DaySummary = result.swc7DaySummary
        }
    }

    /// History contains one matched measurement per prior night, oldest first, excluding current.
    /// Compare current against the last 60 valid pairs. Require log HRV below, and RR above,
    /// their respective half-SD bands. With both present, ratio z < -1 is likely and otherwise
    /// watch. Decline is relative to the personal baseline, not a fitted time trend.
    package static func evaluate(current: MatchedNight, history: [MatchedNight]) -> Result {
        guard current.valid else {
            return Result(lnRmssdToRrRatio: nil, ratioZScore: nil,
                          saturationVerdict: .unavailable(.invalidMatchedNight), swc7DaySummary: nil)
        }
        let valid = history.filter(\.valid).suffix(HRVReadiness.longWindow)
        let swc = HRVReadiness.evaluate(avgHrv: valid.map { $0.rmssdMs } + [current.rmssdMs])
        func result(_ verdict: Verdict, z: Double? = nil) -> Result {
            Result(lnRmssdToRrRatio: current.ratio, ratioZScore: z, saturationVerdict: verdict, swc7DaySummary: swc)
        }
        guard valid.count >= HRVReadiness.minNights else { return result(.unavailable(.insufficientBaseline)) }
        let ratios = valid.map(\.ratio)
        let sd = RecoveryForecaster.sampleSD(ratios)
        guard sd > HRVReadiness.longSDFloor else { return result(.unavailable(.flatRatioBaseline)) }
        let z = (current.ratio - RecoveryForecaster.mean(ratios)) / sd
        let logs = valid.map { log($0.rmssdMs) }
        let rr = valid.map(\.meanRrMs)
        func halfWidth(_ series: [Double]) -> Double {
            HRVReadiness.swcK * max(RecoveryForecaster.sampleSD(series), HRVReadiness.longSDFloor)
        }
        let low = log(current.rmssdMs) < RecoveryForecaster.mean(logs) - halfWidth(logs)
        let elevated = current.meanRrMs > RecoveryForecaster.mean(rr) + halfWidth(rr)
        guard low && elevated else { return result(.clear, z: z) }
        return result(z < -1 ? .likelyParasympatheticSaturation : .watch, z: z)
    }
}
