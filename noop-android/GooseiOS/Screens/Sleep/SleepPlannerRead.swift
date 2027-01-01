import Foundation
import GooseAppState
import GooseBiohack
import StrandAnalytics

/// How much of what tonight needs the user plans to sleep. Both phones have the same three.
enum SleepTarget: Int, CaseIterable, Identifiable {
    case peak = 100
    case perform = 85
    case getBy = 70

    static let key = "goose.sleepPlanner.targetPercent"

    var id: Int { rawValue }
    /// The share of a need, in whole minutes, as Android has it (`WindDownPlan.sleepMinutes`).
    func minutes(of need: Double) -> Double { (need.rounded() * Double(rawValue) / 100).rounded() }

    var text: String {
        switch self {
        case .peak: "Peak"
        case .perform: "Perform"
        case .getBy: "Get by"
        }
    }

    /// The one the user chose, and all of the need while nobody did.
    static func chosen(in defaults: UserDefaults = .standard) -> SleepTarget {
        strictInt(defaults.object(forKey: key)).flatMap(SleepTarget.init(rawValue:)) ?? .peak
    }

    /// Exports `goose.sleepPlanner.targetPercent` in portable v2 only when explicitly set to `70`, `85`, or `100` (`DC-DUR-044`).
    static func exportPortable(from defaults: UserDefaults = .standard) -> Int? {
        guard let raw = strictInt(defaults.object(forKey: key)),
              let target = SleepTarget(rawValue: raw) else { return nil }
        return target.rawValue
    }

    /// Applies portable v2 `goose.sleepPlanner.targetPercent` (`70`, `85`, or `100`) without touching local permissions or alarms (`DC-DUR-044`).
    @discardableResult
    static func applyPortable(_ raw: Any?, to defaults: UserDefaults = .standard) -> Bool {
        guard let value = strictInt(raw), let target = SleepTarget(rawValue: value) else { return false }
        defaults.set(target.rawValue, forKey: key)
        return true
    }

    private static func strictInt(_ raw: Any?) -> Int? {
        guard let num = raw as? NSNumber, CFGetTypeID(num) != CFBooleanGetTypeID() else { return nil }
        let dbl = num.doubleValue
        guard dbl.isFinite, dbl.rounded(.towardZero) == dbl,
              dbl >= Double(Int.min), dbl <= Double(Int.max) else { return nil }
        return num.intValue
    }
}

/// Which of the formatter's words belongs to what the core answered about tonight. No number is made here.
extension SleepWords {
    /// From 6 hours before bed to 9 after it.
    static func tonightsPlot(bed: Int64) -> (start: Int64, end: Int64) { (bed - 6 * 3_600, bed + 9 * 3_600) }

    /// The next time after `bed` that the clock shows `minute`.
    static func wake(after bed: Int64, minute: Int, zone: PkZone) -> Int64 {
        func wake(_ day: PkLocalDate) -> Int64 { zone.epochSec(ofLocalSeconds: day.epochDay * 86_400 + Int64(minute) * 60) }
        let evening = PkLocalDate(epochSec: bed, zone: zone), first = wake(evening)
        return first > bed ? first : wake(evening.plusDays(1))
    }

    /// One part of what tonight needs, as its row shows it.
    struct NeedPart: Identifiable {
        let title: String
        let detail: String?
        let shown: GooseShown
        var id: String { title }
    }

    /// The parts add up to the last one.
    static func parts(_ need: TonightNeed) -> [NeedPart] {
        func length(_ minutes: Double) -> GooseShown { .value(GooseFormatter.duration(minutes: minutes)) }
        return [
            NeedPart(title: "Your own need",
                     detail: need.baseIsDefault ? GooseFormatter.defaultNeed(minutes: need.baseMinutes, ownAfter: AnalyticsEngine.Rest.minNeedNights)
                         : "Before anything is added", shown: length(need.baseMinutes)),
            NeedPart(title: "Added for strain", detail: nil, shown: need.strainMinutes.map(length) ?? .missing(.notMeasured)),
            NeedPart(title: "Added for sleep debt", detail: need.debtPartMinutes.map { $0 > 0 ? "A third of it, 45 min at most" : "Too little to pay back" },
                     shown: need.debtPartMinutes.map(length) ?? .missing(.tooFewNights(have: need.nights, need: SleepDebt.minimumNights))),
            NeedPart(title: "Taken off for naps", detail: need.napMinutes > 0 ? "Today's naps" : "None today", shown: length(need.napMinutes)),
            NeedPart(title: "Tonight's need", detail: "All of these together", shown: length(need.totalMinutes)),
        ]
    }
}
