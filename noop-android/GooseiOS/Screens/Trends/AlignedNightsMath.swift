import GooseAppState
import GooseBiohack
import SwiftUI

/// Pure visual Y-domain (`40–85 bpm`) for Aligned Nights.
struct GooseAlignedNightsVisualDomain: Equatable, Sendable {
    static let asleepMinBpm: Float = 40
    static let asleepMaxBpm: Float = 85
    static let cardTicks: [Int] = [85, 70, 55, 40]

    let minBpm: Float
    let maxBpm: Float
    let exceedsUpper: Bool
    let exceedsLower: Bool

    nonisolated static func resolve(_ result: PhaseLockResult) -> Self {
        var over = false
        var under = false
        for curve in result.historicalCurves {
            for v in curve where v.isFinite {
                if v > asleepMaxBpm { over = true }
                if v < asleepMinBpm { under = true }
            }
        }
        for v in result.latestCurve where v.isFinite {
            if v > asleepMaxBpm { over = true }
            if v < asleepMinBpm { under = true }
        }
        return Self(minBpm: asleepMinBpm, maxBpm: asleepMaxBpm, exceedsUpper: over, exceedsLower: under)
    }

    nonisolated func clamp(_ bpm: Float) -> Float {
        min(max(bpm, minBpm), maxBpm)
    }
}

/// Pure Aligned Nights math and Core-14 `PlotSpec` builder (replacing the legacy `GoosePhaseLockCard` canvas).
enum AlignedNightsMath {
    struct NadirReadout: Equatable, Sendable {
        let deltaLabel: String?
        let isLate: Bool
        let isZero: Bool
        let bpmLabel: String
    }

    static let title = "Aligned Nights"
    static let entryRowHeight: CGFloat = 52
    static let plotHeight: CGFloat = 132
    static let triggerRowHeight: CGFloat = 44
    nonisolated static let triggers = PhaseLockTrigger.allCases
    static let labeledAxisHours: [(hour: Int, label: String)] = [
        (-3, "-3h"), (0, "0"), (2, "+2h"), (4, "+4h"), (6, "+6h"), (8, "+8h"),
    ]

    nonisolated static func inWindow(_ nights: [PhaseLockNight], through day: String, days: Int) -> [PhaseLockNight] {
        guard let end = PkLocalDate(iso: day), days > 0 else { return [] }
        let first = end.plusDays(Int64(1 - days)).description
        return nights.filter { first <= $0.dayIso && $0.dayIso <= day }.sorted { $0.dayIso < $1.dayIso }
    }

    nonisolated static func compute(
        trends: TrendsSnapshot,
        days: Int,
        today: TodaySnapshot,
        inputs: TodayInputs,
        timeZone: TimeZone = .gmt,
        measuredNights: [PhaseLockNight]? = nil,
        mode: GooseDataMode = .demo,
        trigger: PhaseLockTrigger
    ) -> PhaseLockResult {
        if let measuredNights, !measuredNights.isEmpty {
            let sliced = inWindow(measuredNights, through: trends.endDayIso, days: days)
            return measuredAlignment(nights: sliced, trigger: trigger)
        }
        if mode == .live {
            return GoosePhaseLockEngine.align(nights: [], trigger: trigger, isSummaryAnchor: false)
        }
        return GoosePhaseLockEngine.buildFromTrends(
            trends: trends, days: days, today: today,
            doses: inputs.doses, mealEpochsSec: inputs.mealEpochsSec,
            zone: inputs.zone.pkZone, trigger: trigger
        )
    }

    nonisolated static func measuredAlignment(nights: [PhaseLockNight], trigger: PhaseLockTrigger) -> PhaseLockResult {
        var result = GoosePhaseLockEngine.align(nights: [], trigger: trigger)
        result.totalNightCount = nights.count
        var priorNadirs: [Int] = []
        for (index, night) in nights.enumerated() {
            let aligned = GoosePhaseLockEngine.align(nights: [night], trigger: trigger)
            guard aligned.validNightCount > 0 else { continue }
            result.validNightCount += 1
            let isLatest = index == nights.count - 1
            if isLatest {
                result.latestCurve = aligned.latestCurve
            } else {
                result.historicalCurves.append(aligned.latestCurve)
            }
            guard let bpm = sleepNadirBpm(night), let minutes = aligned.latestNadirRelMin else { continue }
            if isLatest {
                result.latestNadirBpm = bpm
                result.latestNadirRelMin = minutes
            } else {
                priorNadirs.append(minutes)
            }
        }
        // Core's own median, so the card and the aligned-night engine agree on what "typical" means.
        if let median = GooseBaselineStats.lowerMedian(priorNadirs.map(Double.init)) {
            result.medianNadirRelMin = Int(median)
            result.nadirDeltaMin = result.latestNadirRelMin.map { $0 - Int(median) }
        }
        return result
    }

    nonisolated static func nadirReadout(_ result: PhaseLockResult) -> NadirReadout {
        let bpmText = result.latestNadirBpm.flatMap { GooseFormat.number($0) }.map { "\($0) bpm" } ?? GooseFormat.missing
        guard bpmText != GooseFormat.missing, let delta = result.nadirDeltaMin else {
            return NadirReadout(deltaLabel: nil, isLate: false, isZero: true, bpmLabel: bpmText)
        }
        if delta == 0 {
            return NadirReadout(deltaLabel: "±0m", isLate: false, isZero: true, bpmLabel: bpmText)
        } else if delta > 0 {
            return NadirReadout(deltaLabel: "+\(delta)m late", isLate: true, isZero: false, bpmLabel: bpmText)
        } else {
            return NadirReadout(deltaLabel: "\(delta)m early", isLate: false, isZero: false, bpmLabel: bpmText)
        }
    }

    private nonisolated static func sleepNadirBpm(_ night: PhaseLockNight) -> Double? {
        guard let at = night.nadirEpochSec else { return nil }
        let bucketSamples = night.hrSamples.filter { $0.epochSec >= at && $0.epochSec < at + 900 && (25...220).contains($0.bpm) }
        if let bucketMean = GooseBaselineStats.mean(bucketSamples.map(\.bpm)) { return bucketMean }
        return night.hrSamples.first { $0.epochSec == at && (25...220).contains($0.bpm) }?.bpm
    }

    nonisolated static func validityFooter(_ result: PhaseLockResult) -> String {
        let noun = result.validNightCount == 1 ? "night" : "nights"
        let base = "\(result.validNightCount) \(noun) locked to \(result.trigger.label) · \(result.validNightCount)/\(result.totalNightCount) valid"
        return result.isSummaryAnchor ? "\(base) · daily anchors" : base
    }

    /// Core-14 `PlotSpec` on a relative-hour domain `[-3h, +8h]` with anchor marker at `0h` and historical IQR envelope.
    nonisolated static func plotSpec(_ result: PhaseLockResult, id: String = "phaseLock.scrub") -> PlotSpec {
        let bins = PhaseLockResult.binCount
        let minRelMs = Int64(PhaseLockResult.minRelHours * 3_600_000)
        let maxRelMs = Int64(PhaseLockResult.maxRelHours * 3_600_000)
        let stepMs = (maxRelMs - minRelMs) / Int64(max(bins - 1, 1))
        let domain = GooseAlignedNightsVisualDomain.resolve(result)

        var bandPoints: [PlotSpec.BandPoint] = []
        var medianSamples: [PlotSpec.Sample] = []
        var latestSamples: [PlotSpec.Sample] = []
        for idx in 0..<bins {
            let utcMs = minRelMs + Int64(idx) * stepMs
            let histVals = result.historicalCurves.compactMap { curve -> Double? in
                guard idx < curve.count else { return nil }
                let v = curve[idx]
                return v.isFinite ? Double(domain.clamp(v)) : nil
            }.sorted()
            // The ribbon's quartiles are Core's, the same definition the fixtures and Android are pinned to.
            if let q = GooseBaselineStats.quartiles(histVals) {
                bandPoints.append(PlotSpec.BandPoint(epochMs: utcMs, low: q.p25, high: q.p75))
                medianSamples.append(PlotSpec.Sample(utcMs: utcMs, value: q.median, source: "median", unit: "bpm"))
            }
            if idx < result.latestCurve.count, result.latestCurve[idx].isFinite {
                let latestV = Double(domain.clamp(result.latestCurve[idx]))
                latestSamples.append(PlotSpec.Sample(utcMs: utcMs, value: latestV, source: "latest", unit: "bpm"))
            } else {
                latestSamples.append(PlotSpec.Sample(utcMs: utcMs, value: nil, source: "latest", unit: "bpm"))
            }
        }
        var lanes: [PlotSpec.Lane] = []
        if !medianSamples.isEmpty {
            lanes.append(PlotSpec.Lane(samples: medianSamples, signal: .signalSleep, comparison: true))
        }
        if !latestSamples.isEmpty {
            lanes.append(PlotSpec.Lane(samples: latestSamples, signal: .contentPrimary, showsEndpoint: true))
        }
        var markers: [PlotSpec.VerticalMarker] = [
            PlotSpec.VerticalMarker(epochMs: 0, label: "0", signal: .signalSleep, dashed: true, pillAtTop: true),
        ]
        if let relMin = result.latestNadirRelMin {
            let nadirMs = Int64(relMin) * 60_000
            if (minRelMs...maxRelMs).contains(nadirMs) {
                markers.append(PlotSpec.VerticalMarker(epochMs: nadirMs, label: "Nadir", signal: .instrumentIndex, dashed: false, pillAtTop: false))
            }
        }
        return PlotSpec(
            mode: .line,
            domain: minRelMs...maxRelMs,
            lanes: lanes,
            spoken: "Aligned nights heart rate curve",
            action: CoreAction(id, "Scrub aligned nights"),
            axisLabels: labeledAxisHours.map(\.label),
            verticalMarkers: markers,
            envelopeBands: bandPoints.isEmpty ? [] : [PlotSpec.EnvelopeBand(points: bandPoints, signal: .signalSleep, alpha: 0.16)],
            axisFormat: .relativeHours(originEpochMs: 0),
            showsAxisLabels: true
        )
    }

    /// Core-21 `GooseAlignedNightsPlotSpec`: 21-night periwinkle spaghetti fan + crisp white latest trace +
    /// glowing yellow HR nadir ring & pill chip, breaking honestly on non-finite readings.
    nonisolated static func alignedNightsPlotSpec(
        _ result: PhaseLockResult,
        historicalOverride: [[Double?]]? = nil,
        spoken: String = "Aligned nights heart rate curve"
    ) -> GooseAlignedNightsPlotSpec {
        let historical: [[Double?]] = historicalOverride ?? result.historicalCurves.map { curve in
            curve.map { $0.isFinite ? Double($0) : nil }
        }
        let latest: [Double?] = result.latestCurve.map { $0.isFinite ? Double($0) : nil }
        let nadirHr = result.latestNadirRelMin.map { Double($0) / 60.0 }
        let nadirBpm = result.latestNadirBpm.flatMap { $0.isFinite ? $0 : nil }
        let nadirPill: String? = {
            guard let bpm = nadirBpm, let relMin = result.latestNadirRelMin else { return nil }
            let bpmText = GooseFormat.number(bpm) ?? "\(Int(bpm.rounded()))"
            return "\(bpmText) bpm · \(AlignedNightsReading.relative(relMin))"
        }()
        return GooseAlignedNightsPlotSpec(
            minRelativeHours: Double(PhaseLockResult.minRelHours),
            maxRelativeHours: Double(PhaseLockResult.maxRelHours),
            minBpm: Double(GooseAlignedNightsVisualDomain.asleepMinBpm),
            maxBpm: Double(GooseAlignedNightsVisualDomain.asleepMaxBpm),
            yAxisTicks: [40, 55, 70, 85],
            historicalCurves: historical,
            latestCurve: latest,
            nadirRelativeHours: nadirHr,
            nadirBpm: nadirBpm,
            nadirPillText: nadirPill,
            spoken: spoken
        )
    }
}
