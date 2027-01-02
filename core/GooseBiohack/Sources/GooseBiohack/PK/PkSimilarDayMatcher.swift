import Foundation

/// Swift port of `biohack-core` `PkSimilarDayMatcher.kt` ("Other times like this"): up to `defaultMaxMatches` past days
/// with comparable dose and timing, for side-by-side reading only. No statistics, no verdicts.
/// D34 B2: Kotlin `compoundSpec: PkCompoundSpec? = PkCompoundCatalog.findByIdOrAlias(...)`, as an explicit enum so `nil`
/// can never silently mean "look it up".
package enum PkSpecOption: Sendable, Hashable {
    case catalogLookup
    case none
    case value(PkCompoundSpec)
}

public enum PkSimilarDayMatcher {
    public static let defaultLookbackDays = 180
    public static let defaultMaxMatches = 4
    public static let acutePrimaryMinMatches = 3
    public static let acutePrimaryTimeToleranceMin = 90
    public static let standardDoseToleranceFraction = 0.35
    public static let weeklyDoseToleranceFraction = 0.10
    public static let ethanolDoseToleranceGrams = 14.0
    public static let weeklyLongActingHalfLifeHours = 24.0

    private static let minutesPerDay = 1_440
    private static let timeScoreDivisorMin = 180.0
    private static let toleranceEpsilon = 1e-9

    public enum DiurnalBucket: String, Sendable, Hashable, CaseIterable {
        case morning = "MORNING", afternoon = "AFTERNOON", evening = "EVENING"

        public var label: String {
            switch self {
            case .morning: "morning"
            case .afternoon: "afternoon"
            case .evening: "evening"
            }
        }
    }

    static func diurnalBucketForMinuteOfDay(_ minuteOfDay: Int) -> DiurnalBucket {
        minuteOfDay < 12 * 60 ? .morning : (minuteOfDay < 16 * 60 ? .afternoon : .evening)
    }

    private struct ScoredCandidate {
        let match: PkSimilarDayMatch
        let candidateDay: PkLocalDate
        let isPrimaryTier: Bool
        let score: Double
    }

    private static func canonicalCompoundId(_ rawId: String) -> String {
        PkCompoundCatalog.findByIdOrAlias(rawId)?.id ?? rawId.kotlinTrimmed.lowercased(with: Locale(identifier: "en_US_POSIX"))
    }

    private static func circularTimeDiffMinutes(_ a: Int, _ b: Int) -> Int {
        let raw = abs(a - b)
        return min(raw, minutesPerDay - raw)
    }

    /// Kotlin `candidateComparator`: primary tier first, lower score, later day, later dose, then id. `< 0` means `a`
    /// sorts first.
    private static func compare(_ a: ScoredCandidate, _ b: ScoredCandidate) -> Int {
        if a.isPrimaryTier != b.isPrimaryTier { return a.isPrimaryTier ? -1 : 1 }
        if kotlinDoubleLess(a.score, b.score) { return -1 }
        if kotlinDoubleLess(b.score, a.score) { return 1 }
        if a.candidateDay != b.candidateDay { return b.candidateDay < a.candidateDay ? -1 : 1 }
        let ea = a.match.referenceDose.takenAtEpochSec, eb = b.match.referenceDose.takenAtEpochSec
        if ea != eb { return eb < ea ? -1 : 1 }
        let ia = a.match.referenceDose.id, ib = b.match.referenceDose.id
        if ia == ib { return 0 }
        return String.kotlinLess(ia, ib) ? -1 : 1
    }

    /// Up to `maxMatches` past days with similar dose and timing, within `maxLookbackDays` before the target's day. A dose's day
    /// is the 04:00 one on its own clock, also in `outcomesByDayIso`.
    /// `compoundSpec` defaults to the catalog spec for the target; pass `.none` to force none (D34 B2).
    package static func findSimilarDays(targetDose: DoseEvent, candidateDoses: [DoseEvent],
                                       outcomesByDayIso: [String: PkDayBodyOutcome], compoundSpec: PkSpecOption = .catalogLookup,
                                       zone: PkZone = .utc, maxLookbackDays: Int = defaultLookbackDays,
                                       maxMatches: Int = defaultMaxMatches) throws -> [PkSimilarDayMatch] {
        let spec: PkCompoundSpec?
        switch compoundSpec {
        case .catalogLookup: spec = PkCompoundCatalog.findByIdOrAlias(targetDose.compoundId)
        case .none: spec = nil
        case .value(let v): spec = v
        }
        try pkRequire(maxLookbackDays > 0, "maxLookbackDays must be > 0")
        try pkRequire(maxMatches > 0, "maxMatches must be > 0")

        if targetDose.doseUnknown { return [] }
        let targetCanonical = DoseQuantity(targetDose.doseAmount, targetDose.doseUnit).toCanonical()
        if !targetCanonical.isFinite || targetCanonical <= 0.0 { return [] }

        let targetCanonicalId = canonicalCompoundId(targetDose.compoundId)
        let targetFamily = targetDose.doseUnit.family
        let targetZone = targetDose.captureZoneOr(zone)
        let targetDay = DoseDueSlots.logicalDay(nowSec: targetDose.takenAtEpochSec, zone: targetZone)
        let targetHM = targetZone.hourMinute(atEpoch: targetDose.takenAtEpochSec)
        let targetMinuteOfDay = targetHM.hour * 60 + targetHM.minute
        let targetBucket = diurnalBucketForMinuteOfDay(targetMinuteOfDay)

        let resolvedSpec = spec ?? PkCompoundCatalog.findByIdOrAlias(targetCanonicalId)
        var isEthanol = targetCanonicalId == PkCompoundCatalog.ethanol.id
        if case .saturableEthanol = resolvedSpec?.model { isEthanol = true }
        let effectiveHalfLife = targetDose.overrideHalfLifeHours ?? resolvedSpec?.halfLifeHours
            ?? (targetDose.halfLifeHours > 0.0 ? targetDose.halfLifeHours : nil)
        let isWeeklyLongActing = !isEthanol && (effectiveHalfLife.map { $0 > weeklyLongActingHalfLifeHours } ?? false)

        let ethanolToleranceCanonical = ethanolDoseToleranceGrams * DoseUnit.g.toCanonicalFactor
        let weeklyTierLabel = "Other \(DoseQuantity(targetDose.doseAmount, targetDose.doseUnit).exactText) weeks"

        var bestPrimaryByDay: [PkLocalDate: ScoredCandidate] = [:]
        var bestFallbackByDay: [PkLocalDate: ScoredCandidate] = [:]
        var fallbackOrder: [PkLocalDate] = []  // Kotlin iterates its LinkedHashMap in insertion order.
        var primaryOrder: [PkLocalDate] = []

        for candidate in candidateDoses {
            if candidate.id == targetDose.id || candidate.doseUnknown { continue }
            if canonicalCompoundId(candidate.compoundId) != targetCanonicalId { continue }
            if candidate.doseUnit.family != targetFamily { continue }

            let candCanonical = DoseQuantity(candidate.doseAmount, candidate.doseUnit).toCanonical()
            if !candCanonical.isFinite || candCanonical <= 0.0 { continue }

            let candZone = candidate.captureZoneOr(zone)
            let candDay = DoseDueSlots.logicalDay(nowSec: candidate.takenAtEpochSec, zone: candZone)
            if candDay == targetDay { continue }

            let daysBack = targetDay.epochDay - candDay.epochDay
            if daysBack < 1 || daysBack > Int64(maxLookbackDays) { continue }

            guard let outcome = outcomesByDayIso[candDay.description] else { continue }

            let doseDiffPct = (candCanonical - targetCanonical) / targetCanonical
            let doseMatches: Bool
            if isEthanol {
                doseMatches = abs(candCanonical - targetCanonical) <= ethanolToleranceCanonical + 1e-6
            } else if isWeeklyLongActing {
                doseMatches = abs(doseDiffPct) <= weeklyDoseToleranceFraction + toleranceEpsilon
            } else {
                doseMatches = abs(doseDiffPct) <= standardDoseToleranceFraction + toleranceEpsilon
            }
            if !doseMatches { continue }

            let candHM = candZone.hourMinute(atEpoch: candidate.takenAtEpochSec)
            let candMinuteOfDay = candHM.hour * 60 + candHM.minute
            let timeDiffMin = circularTimeDiffMinutes(candMinuteOfDay, targetMinuteOfDay)
            let score = abs(doseDiffPct) + (Double(timeDiffMin) / timeScoreDivisorMin)

            func entry(_ label: String, primary: Bool) -> ScoredCandidate {
                ScoredCandidate(match: PkSimilarDayMatch(referenceDose: candidate, matchTierLabel: label, timeDiffMinutes: timeDiffMin,
                                                         doseDiffPct: doseDiffPct, outcome: outcome),
                                candidateDay: candDay, isPrimaryTier: primary, score: score)
            }

            if isWeeklyLongActing || timeDiffMin <= acutePrimaryTimeToleranceMin {
                let e = entry(isWeeklyLongActing ? weeklyTierLabel : "Similar dose & time", primary: true)
                if let existing = bestPrimaryByDay[candDay] {
                    if compare(e, existing) < 0 { bestPrimaryByDay[candDay] = e }
                } else {
                    bestPrimaryByDay[candDay] = e
                    primaryOrder.append(candDay)
                }
            } else if diurnalBucketForMinuteOfDay(candMinuteOfDay) == targetBucket {
                let e = entry("Same \(targetBucket.label) window", primary: false)
                if let existing = bestFallbackByDay[candDay] {
                    if compare(e, existing) < 0 { bestFallbackByDay[candDay] = e }
                } else {
                    bestFallbackByDay[candDay] = e
                    fallbackOrder.append(candDay)
                }
            }
        }

        var pool = primaryOrder.compactMap { bestPrimaryByDay[$0] }
        if !(isWeeklyLongActing || bestPrimaryByDay.count >= acutePrimaryMinMatches) {
            for day in fallbackOrder where bestPrimaryByDay[day] == nil {
                if let fallback = bestFallbackByDay[day] { pool.append(fallback) }
            }
        }

        // Kotlin `sortedWith` is stable.
        return pool.enumerated()
            .sorted { let c = compare($0.element, $1.element); return c != 0 ? c < 0 : $0.offset < $1.offset }
            .prefix(maxMatches)
            .map(\.element.match)
    }
}
