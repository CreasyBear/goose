// `twin/SchmittHysteresisResolver.kt`: asymmetric Schmitt triggers, dwell locks and the solar-backdrop deadband that stop
// the twin flickering when a reading oscillates near a threshold.

import StrandAnalytics

public enum SchmittHysteresisResolver {
    public static let honkDurationMs: Int64 = 750
    public static let honkRefractoryMs: Int64 = 750

    public static let z4EnterSustainMs: Int64 = 8_000
    public static let z4ExitSustainMs: Int64 = 15_000
    public static let z4ExitDeltaBpm = 6
    public static let opticalRelockMs: Int64 = 10_000

    public static let wiredCaffEnterMg = 28.0
    public static let wiredCaffExitMg = 22.0
    public static let peakCaffEnterMg = 85.0
    public static let peakCaffExitMg = 65.0
    public static let espressoPropEnterMg = 65.0
    public static let espressoPropExitMg = 45.0

    /// Where red ends and green begins is `RecoveryScorer.band`'s to say, for the whole twin. The exits are the twin's own.
    public static let lowChargeEnterPct = RecoveryScorer.bandYellowFrom
    public static let lowChargeExitPct = 36.0
    public static let greenChargeEnterPct = RecoveryScorer.bandGreenFrom
    public static let greenChargeExitPct = 64.0

    public static let mealEnterMaxSec: Int64 = 3_600
    public static let mealExitMinSec: Int64 = 4_500

    public static let breathLingerMaxSec: Int64 = 300

    public static let idlePerchStillMs: Int64 = 14_000
    public static let idleBlinkBurstMs: Int64 = 1_500
    public static let idleCycleMs: Int64 = idlePerchStillMs + idleBlinkBurstMs

    /// High-activating trigger: latches on at `>= enterAtOrAbove`, clears at `<= exitAtOrBelow`.
    package static func schmittHigh(prev: Bool, value: Double, enterAtOrAbove: Double, exitAtOrBelow: Double) throws -> Bool {
        try pkRequire(exitAtOrBelow < enterAtOrAbove,
                      "Schmitt deadband requires exitAtOrBelow (\(exitAtOrBelow)) < enterAtOrAbove (\(enterAtOrAbove))")
        return high(prev, value, enterAtOrAbove, exitAtOrBelow)
    }

    /// Low-activating trigger: latches on at `< enterBelow`, clears at `>= exitAtOrAbove`.
    package static func schmittLow(prev: Bool, value: Double?, enterBelow: Double, exitAtOrAbove: Double) throws -> Bool {
        try pkRequire(enterBelow < exitAtOrAbove,
                      "Schmitt low deadband requires enterBelow (\(enterBelow)) < exitAtOrAbove (\(exitAtOrAbove))")
        return low(prev, value, enterBelow, exitAtOrAbove)
    }

    /// `schmittHigh` without the deadband check, for the engine's own constants.
    static func high(_ prev: Bool, _ value: Double, _ enter: Double, _ exit: Double) -> Bool {
        if !value.isFinite { return false }
        return prev ? value > exit : value >= enter
    }

    static func low(_ prev: Bool, _ value: Double?, _ enter: Double, _ exit: Double) -> Bool {
        guard let value, value.isFinite else { return false }
        return prev ? value < exit : value < enter
    }

    /// Post-meal latch: enters at `0..3599 s`, holds until `>= 4500 s`.
    static func schmittMealElapsed(prev: Bool, elapsedSec: Int64?) -> Bool {
        guard let elapsedSec, elapsedSec >= 0 else { return false }
        return prev ? elapsedSec < mealExitMinSec : elapsedSec < mealEnterMaxSec
    }

    /// Wrap-aware pre-bed window for `BATEMAN_WIRED_EYE`: always in the sleep window, otherwise from
    /// `min(22:00, plannedBed - 60 m)` (clamped to `>= 20:00`) through `05:29`.
    static func isInNightPreBedWindow(localMinuteOfDay: Int, plannedBedtimeMinuteOfDay: Int, inSleepWindow: Bool) -> Bool {
        if inSleepWindow { return true }
        let effectiveStart: Int
        switch plannedBedtimeMinuteOfDay {
        case 1080...1259: effectiveStart = 20 * 60
        case 1260...1379: effectiveStart = plannedBedtimeMinuteOfDay - 60
        default: effectiveStart = 22 * 60
        }
        return localMinuteOfDay >= effectiveStart || localMinuteOfDay < 330
    }

    public static func minDwellMs(_ state: TwinStateId) -> Int64 { state.minDwellMs }

    static func explicitPriority(_ state: TwinStateId) -> Int { state.priority }

    /// Upward preemption is immediate; relaxing to a lower priority waits for the current state's minimum dwell.
    static func resolveDwellLockedState(current: TwinStateId, rawTarget: TwinStateId, stateEnteredAtMs: Int64,
                                               nowMs: Int64) -> TwinStateId {
        if rawTarget == current { return current }
        if explicitPriority(rawTarget) < explicitPriority(current) { return rawTarget }
        let dwellElapsed = nowMs >= stateEnteredAtMs ? nowMs &- stateEnteredAtMs : Int64.max
        return dwellElapsed >= minDwellMs(current) ? rawTarget : current
    }

    /// The `96x96` porthole backdrop with a 15-minute solar deadband.
    static func resolveBackdropWithHysteresis(prev: TwinBackdropId, localMinuteOfDay: Int, sailingStateActive: Bool,
                                                     sleepOrRestActive: Bool) -> TwinBackdropId {
        if sailingStateActive && !sleepOrRestActive { return .openWaterRegatta }
        if sleepOrRestActive { return .nightCampfireCove }
        let m = localMinuteOfDay
        switch prev {
        case .dawnCove: return (300...494).contains(m) ? .dawnCove : nominalSolarBackdrop(m)
        case .dayCove: return (465...1064).contains(m) ? .dayCove : nominalSolarBackdrop(m)
        case .duskCove: return (1035...1244).contains(m) ? .duskCove : nominalSolarBackdrop(m)
        case .nightCampfireCove: return m >= 1215 || m <= 329 ? .nightCampfireCove : nominalSolarBackdrop(m)
        case .openWaterRegatta: return nominalSolarBackdrop(m)
        }
    }

    static func nominalSolarBackdrop(_ localMinuteOfDay: Int) -> TwinBackdropId {
        switch localMinuteOfDay {
        case 315...479: .dawnCove
        case 480...1049: .dayCove
        case 1050...1229: .duskCove
        default: .nightCampfireCove
        }
    }
}
