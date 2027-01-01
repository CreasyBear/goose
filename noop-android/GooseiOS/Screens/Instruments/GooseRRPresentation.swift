import GooseAppState
import GooseBiohack
import SwiftUI

/// Today's entry to R-R Intervals: the sheet Today presents is `RRIntervalsSheet` on the day's bundle. This type also
/// holds what that page reads before any store answers: the hour it opens on, the sample scenario's own hour, and the
/// cursor's cross-section as words. Value-driven: it never touches SQLite on `@MainActor` and never makes up a beat.
enum GooseRRPresentation {
    struct ContactPrintDisplay: Equatable, Sendable {
        let clockText: String
        let stageBadge: String
        let isNoSignal: Bool
        let isDemo: Bool
        let primaryHrText: String
        let compareHrText: String?
        let primaryRmssdText: String
        let compareRmssdText: String?
        let primaryClearanceLabel: String
        let primaryClearanceValue: String
        let compareClearanceText: String?
    }

    // MARK: - Pure Data & Formatting Helpers (Unit-Testable)

    nonisolated static func makeTraces(bundle: GooseSnapshotBundle) -> (primary: MicroNightTrace, compare: MicroNightTrace?) {
        let startSec = resolveWindowStartSec(bundle: bundle)
        let doses = bundle.inputs.today.doses
        let meals = bundle.inputs.today.mealEpochsSec

        // Value-driven: never touches SQLite on @MainActor and never synthesizes fake R-R beats or comparison nights.
        let clearance = liveClearanceSeries(windowStartSec: startSec, doses: doses,
                                            compounds: bundle.compounds, mealEpochsSec: meals)
        let subtitle: String
        if let rhr = bundle.today.metrics.restingHrBpm, let hrv = bundle.today.metrics.hrvMs {
            subtitle = "Summary RHR \(Int(rhr.rounded())) bpm · HRV \(Int(hrv.rounded())) ms · R-R unrecorded"
        } else {
            subtitle = "No beat-to-beat R-R recorded"
        }
        var trace = GooseSpacetimeMicroEngine.buildFromRaw(
            title: "Last Night",
            subtitle: subtitle,
            windowStartSec: startSec,
            windowDurationSec: GooseSpacetimeMicroEngine.defaultWindowSec,
            rawRr: [],
            epochs: [],
            clearance: clearance,
            isDemo: false
        )
        trace.gaps = [MicroSignalGap(startOffsetSec: 0, endOffsetSec: GooseSpacetimeMicroEngine.defaultWindowSec)]
        return (trace, nil)
    }

    nonisolated static func resolveWindowStartSec(
        bundle: GooseSnapshotBundle,
        variant: SampleVariant? = nil
    ) -> Int64 {
        let pkZone = bundle.inputs.today.zone.pkZone
        let dayStart = bundle.today.streamWindowStartEpochSec
        let activeVariant = variant ?? bundle.sampleVariant
        if activeVariant == .area5 {
            return DoseDueSlots.localHour(8, ofDayAt: dayStart, zone: pkZone)
        }
        let defaultTwoAm = DoseDueSlots.localHour(2, ofDayAt: dayStart, zone: pkZone)
        guard bundle.mode == .live, bundle.persistedSampleVariant == nil else { return defaultTwoAm }

        if let arc = bundle.today.sleepArc, arc.endEpochSec - arc.startEpochSec >= 3_600 {
            if let nadir = bundle.today.milestones.first(where: { $0.kind == .nadir })?.epochSec {
                let aligned = ((nadir - 1_800) / 900) * 900
                return min(max(aligned, arc.startEpochSec), arc.endEpochSec - 3_600)
            }
            return min(arc.startEpochSec + 2 * 3_600, arc.endEpochSec - 3_600)
        }
        return defaultTwoAm
    }

    /// The overnight caffeine strip, for every reader of a night's traces. Core solves it, of the doses it can use, against
    /// the wearer's own caffeine spec, so one dose with no usable amount leaves the others' line standing.
    nonisolated static func liveClearanceSeries(
        windowStartSec: Int64,
        doses: [GooseDoseRecord],
        compounds: GooseCompoundResolver,
        mealEpochsSec: [Int64]
    ) -> MicroClearanceSeries? {
        let epochs61 = (0...60).map { windowStartSec + Int64($0) * 60 }
        guard let solved = GooseCompoundLevels.levels(compoundId: PkCompoundCatalog.caffeine.id, doses: doses,
                                                      compounds: compounds, meals: mealEpochsSec, at: epochs61),
              solved.levels.contains(where: { $0 > 0.1 }) else { return nil }
        return MicroClearanceSeries(label: "CAF", unit: "mg", samples: solved.levels, isAlcohol: false)
    }

    nonisolated static func formatContactPrint(
        _ cp: MicroContactPrint,
        isDemo: Bool,
        timeZone: TimeZone
    ) -> ContactPrintDisplay {
        let clock = clockHHMMSS(cp.epochSec, timeZone: timeZone)
        let isNoSignal = cp.isNoSignalGap || (cp.primaryHrBpm == nil && cp.primaryRmssdMs == nil)
        let badge = isNoSignal ? "no signal" : cp.stage.label

        let pHr: String = {
            guard !cp.isNoSignalGap, let hr = cp.primaryHrBpm, let num = GooseFormat.number(hr) else { return "no signal" }
            return "\(num) bpm"
        }()
        let cHr: String? = {
            guard let chr = cp.compareHrBpm, let cNum = GooseFormat.number(chr) else { return nil }
            if !cp.isNoSignalGap, let phr = cp.primaryHrBpm, let delta = GooseFormat.signed(phr - chr, digits: 0) {
                return "\(cNum) (\(delta))"
            }
            return "\(cNum) bpm"
        }()

        let pRmssd: String = {
            guard !cp.isNoSignalGap, let r = cp.primaryRmssdMs, let num = GooseFormat.number(r) else { return "no signal" }
            return "\(num) ms"
        }()
        let cRmssd: String? = {
            guard let cr = cp.compareRmssdMs, let cNum = GooseFormat.number(cr) else { return nil }
            if !cp.isNoSignalGap, let pr = cp.primaryRmssdMs, let delta = GooseFormat.signed(cr - pr, digits: 0) {
                return "\(cNum) (\(delta))"
            }
            return "\(cNum) ms"
        }()

        let pLoadLabel = cp.primaryLoadLabel ?? "CAF"
        let pLoadVal: String = {
            guard let v = cp.primaryLoad, let unit = cp.primaryLoadUnit else { return GooseFormat.missing }
            return "\(GooseRROscilloscopePlot.formatClearanceNumber(v, unit: unit)) \(unit)"
        }()

        let cLoadText: String? = {
            guard let v = cp.compareLoad, let label = cp.compareLoadLabel, let unit = cp.compareLoadUnit else { return nil }
            let formatted = GooseRROscilloscopePlot.formatClearanceNumber(v, unit: unit)
            return unit == "%" ? "\(label) \(formatted)%" : "\(label) \(formatted) \(unit)"
        }()

        return ContactPrintDisplay(
            clockText: clock,
            stageBadge: badge,
            isNoSignal: isNoSignal,
            isDemo: isDemo,
            primaryHrText: pHr,
            compareHrText: cHr,
            primaryRmssdText: pRmssd,
            compareRmssdText: cRmssd,
            primaryClearanceLabel: pLoadLabel,
            primaryClearanceValue: pLoadVal,
            compareClearanceText: cLoadText
        )
    }

    /// The selected day stays fixed while the hour steps through elapsed time. Include both
    /// abbreviations at a transition to distinguish the two occurrences of a repeated hour.
    static func windowText(startSec: Int64, timeZone: TimeZone) -> String {
        let end = startSec + Int64(GooseSpacetimeMicroEngine.defaultWindowSec)
        let date = Date(timeIntervalSince1970: Double(startSec))
        let until = Date(timeIntervalSince1970: Double(end))
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "en_GB")
        formatter.timeZone = timeZone
        formatter.dateFormat = "EEE d MMM"
        let first = timeZone.abbreviation(for: date) ?? ""
        let last = timeZone.abbreviation(for: until) ?? ""
        let start = GooseFormat.clock24(startSec, timeZone) + (first == last ? "" : " " + first)
        return formatter.string(from: date) + " · " + start + " – " + GooseFormat.clock24(end, timeZone) + " " + last
    }

    nonisolated static func clockHHMMSS(_ epochSec: Int64, timeZone: TimeZone) -> String {
        var cal = Calendar(identifier: .gregorian)
        cal.timeZone = timeZone
        let comps = cal.dateComponents([.hour, .minute, .second], from: Date(timeIntervalSince1970: TimeInterval(epochSec)))
        return String(format: "%02d:%02d:%02d", comps.hour ?? 0, comps.minute ?? 0, comps.second ?? 0)
    }
}
