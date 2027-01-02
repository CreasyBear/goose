import CoreText
import UIKit
import GooseAppState
import struct GooseAppState.TrendsRead
import GooseBiohack
import StrandCore
import SwiftUI

/// The unified `Exposure × Physiology` instrument as pure values: one shared day axis, a top exposure ribbon (each
/// compound's Core daily mean as a share of its own peak in the window) and one lane per scored physiology metric.
///
/// Three honesty rules hold here and are pinned by `TrendsContractTests`:
///   1. A lane with no scored day in the window (SpO₂ on a strap that never reported it) is collapsed out of the plot
///      and named in a footnote; it never draws an empty box or a flat zero line.
///   2. A missing day is a `nil` sample, so the plot engine breaks the line and hatches the hole; it is never `0` and
///      never bridged.
///   3. Personal bands are drawn only once the baseline is calibrated; before that, no band is invented.
struct ExposurePhysiologyModel: Sendable {
    static let dayMs: Int64 = 86_400_000

    struct PhysioLane: Sendable, Identifiable {
        let key: String
        let lane: GooseTrendLane?
        let title: String
        let unit: String
        let role: GooseColorRole
        let values: [Float]
        let rolling7: [Float]

        init(key: String, lane: GooseTrendLane?, title: String, unit: String, role: GooseColorRole,
             values: [Float], rolling7: [Float] = []) {
            self.key = key
            self.lane = lane
            self.title = title
            self.unit = unit
            self.role = role
            self.values = values
            self.rolling7 = rolling7
        }
        var id: String { key }
        var scoredDays: Int { values.filter(\.isFinite).count }
        /// The unit each plotted sample carries, so the in-plot scrub callout reads `Sleep 429 min`, never a bare `429`.
        /// Sleep is stored in minutes and has no word unit of its own (its header reads `7h 9m`).
        var sampleUnit: String { lane == .sleep ? "min" : unit }
        var hasData: Bool { scoredDays > 0 }

        func text(at index: Int) -> String? {
            guard index >= 0, index < values.count, values[index].isFinite else { return nil }
            let v = Double(values[index])
            if let lane { return GooseTrendLaneWords.value(v, lane) }
            return GooseFormat.strain(v)
        }

        /// The lane header's number: the latest scored day of the window with its unit (`99 ms`, `42 bpm`, `7h 47m`,
        /// `88%`, `14.0/21`), or `—` when no day in the window is scored.
        var headerValue: String {
            guard let latest = values.lastIndex(where: \.isFinite), let text = text(at: latest) else { return GooseFormat.missing }
            return lane == nil ? "\(text)\(unit)" : text
        }

        /// The window's high and low, for the scale column at the lane's right edge; nil when no day is scored.
        var scale: LaneScale? {
            let finite = values.filter(\.isFinite)
            guard let high = finite.max(), let low = finite.min() else { return nil }
            return LaneScale(high: Double(high), low: Double(low), highText: Self.scaleText(Double(high), lane),
                             lowText: Self.scaleText(Double(low), lane))
        }

        /// A bound as the narrow scale column prints it: `56`, `7.2h` (sleep is stored in minutes), `14.3` (strain).
        static func scaleText(_ value: Double, _ lane: GooseTrendLane?) -> String {
            guard let lane else { return GooseFormat.strain(value) ?? GooseFormat.missing }
            if lane == .sleep { return GooseFormat.number(value / 60, digits: 1).map { "\($0)h" } ?? GooseFormat.missing }
            return GooseFormat.number(value) ?? GooseFormat.missing
        }
    }

    /// One lane's scale: the high and the low of the visible window, as values (to place them) and as words.
    struct LaneScale: Equatable, Sendable {
        let high: Double
        let low: Double
        let highText: String
        let lowText: String
    }

    struct ExposureSeries: Sendable, Identifiable {
        let compoundId: String
        let role: GooseSeriesTint
        /// Share of the window's own peak, `0…100`; `nil` where Core has no value for the day.
        let percent: [Double?]
        let troughPercent: [Double?]
        let peakPercent: [Double?]
        let doseDays: Set<Int>
        let phaseBands: [ProgramPhaseBand]
        var id: String { compoundId }
    }

    let days: Int
    let startDay: PkLocalDate
    let physiology: [PhysioLane]
    let exposure: [ExposureSeries]
    let compounds: [String]
    let roles: [String: GooseSeriesTint]
    let shiftMarkers: [TrendsCanvasMarker]
    let showsBands: Bool
    let baselineComparisons: [BaselineComparisonSnapshot]
    let focusedCompoundId: String?
    /// The days that are not over, from the core: a value of one is drawn and worded as unfinished.
    let openDays: CoreRead.OpenDays?
    /// Where a day's score on a lane comes from, in words, by lane id and ISO day (`scoreSourceWords`).
    let sourceWords: [String: [String: String]]
    /// What a score lane says for a day without a value that waits for its first pass, by ISO day (`waitingWords`).
    let waitingWords: [String: String]

    init(trends: TrendsSnapshot, read: TrendsRead? = nil, days: Int, compounds: [String], roles: [String: GooseSeriesTint], calibrated: Bool,
         shifts: [TrendsCanvasMarker] = [], baselineComparisons: [BaselineComparisonSnapshot] = [],
         programPhaseBandsByCompound: [String: [ProgramPhaseBand]] = [:], focusedCompoundId: String? = nil,
         openDays: CoreRead.OpenDays? = nil, sourceWords: [String: [String: String]] = [:],
         waitingWords: [String: String] = [:]) {
        self.days = days
        self.openDays = openDays
        self.sourceWords = sourceWords
        self.waitingWords = waitingWords
        let lanes = read?.lanes ?? trends.lanes(days: days)
        startDay = lanes.first.flatMap { PkLocalDate(iso: $0.startDayIso) }
            ?? PkLocalDate(iso: trends.endDayIso)?.plusDays(Int64(1 - days)) ?? PkLocalDate(epochDay: 0)
        func lane(_ l: GooseTrendLane) -> PhysioLane? {
            lanes.first { $0.lane == l }.map {
                PhysioLane(key: l.rawValue, lane: l, title: GooseTrendLaneWords.shortLabel(l), unit: GooseTrendLaneWords.unit(l),
                           role: TrendsScreen.role(l), values: $0.values.values, rolling7: $0.rolling7.values)
            }
        }
        // The day-load lane is Strain, labelled as Strain.
        let strain = (read?.strain ?? trends.series.first { $0.metric == .strain && $0.days == days }).map {
            PhysioLane(key: GooseTrendMetric.strain.rawValue, lane: nil, title: GooseGlossary.strain, unit: "/21",
                       role: .signalStrain, values: $0.values.values, rolling7: $0.rolling7.values)
        }
        physiology = [lane(.hrv), lane(.restingHr), lane(.sleep), lane(.recovery), strain, lane(.spo2)].compactMap { $0 }
        exposure = (read?.overlays ?? trends.overlays.filter { $0.days == days }).map { overlay in
            let key = TrendsCompoundColors.key(overlay.compoundId)
            let meanRaw = overlay.pkMeanCanonical.values
            let peakRaw = overlay.pkPeakCanonical?.values ?? []
            let troughRaw = overlay.pkTroughCanonical?.values ?? []
            let windowPeak = (peakRaw + meanRaw).filter(\.isFinite).max() ?? 0
            func pct(_ raw: [Float]) -> [Double?] {
                raw.map { v in
                    guard v.isFinite else { return nil }
                    return windowPeak > 0 ? Double(v / windowPeak) * 100 : 0
                }
            }
            let hasRange = peakRaw.count == meanRaw.count && troughRaw.count == meanRaw.count
            let bands = overlay.programPhaseBands ?? programPhaseBandsByCompound[key] ?? []
            return ExposureSeries(compoundId: key,
                                  role: TrendsCompoundColors.role(overlay.compoundId, in: roles),
                                  percent: pct(meanRaw),
                                  troughPercent: hasRange ? pct(troughRaw) : [],
                                  peakPercent: hasRange ? pct(peakRaw) : [],
                                  doseDays: Set(overlay.doseDays ?? []),
                                  phaseBands: bands)
        }
        self.compounds = TrendsCompoundColors.unique(compounds + exposure.map(\.compoundId))
        self.roles = roles
        shiftMarkers = shifts
        showsBands = calibrated
        self.baselineComparisons = baselineComparisons
        self.focusedCompoundId = focusedCompoundId.map(TrendsCompoundColors.key)
    }

    /// The index of the lane's day that is not final yet, when the window draws a value for it.
    func openIndex(_ lane: PhysioLane) -> Int? {
        guard let openDays, let iso = lane.lane == nil ? openDays.strainDay : openDays.nightDay,
              let day = PkLocalDate(iso: iso) else { return nil }
        let index = Int(day.epochDay - startDay.epochDay)
        return index >= 0 && index < lane.values.count && lane.values[index].isFinite ? index : nil
    }

    /// The word beside an open value: today's strain is what it has so far, and a night is still settling.
    static func openWord(_ lane: PhysioLane) -> String { lane.lane == nil ? "so far" : "Settling" }

    /// Where that day's score comes from, when the day says so (SHARED-043).
    func sourceWord(_ lane: PhysioLane, at index: Int) -> String? {
        sourceWords[lane.key]?[startDay.plusDays(Int64(index)).description]
    }

    /// What a lane says for a day it has no value of. Recovery and Strain are the lanes a pass fills.
    func missingWords(_ lane: PhysioLane, at index: Int) -> String {
        guard lane.key == GooseTrendLane.recovery.rawValue || lane.key == GooseTrendMetric.strain.rawValue else { return Self.noData }
        return waitingWords[startDay.plusDays(Int64(index)).description] ?? Self.noData
    }

    /// The words that follow a value of that day: that it is not final, and where it came from.
    func suffix(_ lane: PhysioLane, at index: Int) -> String {
        [openIndex(lane) == index ? Self.openWord(lane) : nil, sourceWord(lane, at: index)].compactMap { $0 }
            .map { " · \($0)" }.joined()
    }

    /// The lane's values a band or an average may use: the open day left out.
    func finished(_ lane: PhysioLane) -> [Float] {
        guard let open = openIndex(lane) else { return lane.values.filter(\.isFinite) }
        return lane.values.enumerated().filter { $0.offset != open && $0.element.isFinite }.map(\.element)
    }

    var count: Int { physiology.first?.values.count ?? days }
    var activeLanes: [PhysioLane] { physiology.filter(\.hasData) }
    var collapsedLanes: [PhysioLane] { physiology.filter { !$0.hasData } }
    /// Every drawn lane's scale, by lane id (the composite lane id is the physiology key).
    var laneScales: [String: LaneScale] {
        Dictionary(uniqueKeysWithValues: activeLanes.compactMap { lane in lane.scale.map { (lane.key, $0) } })
    }
    func ms(_ index: Int) -> Int64 { startDay.epochDay * Self.dayMs + Int64(index) * Self.dayMs }
    var domain: ClosedRange<Int64> { ms(0)...ms(max(1, count - 1)) }

    /// `SpO₂ — not recorded in this 21-day window`: the one line that replaces a collapsed lane, its header dash included.
    var collapseNote: String? {
        let names = collapsedLanes.map { "\($0.title) \($0.headerValue)" }
        guard !names.isEmpty else { return nil }
        return "\(names.joined(separator: ", ")) not recorded in this \(days)-day window"
    }

    func series(_ compoundId: String) -> ExposureSeries? {
        exposure.first { $0.compoundId == TrendsCompoundColors.key(compoundId) }
    }

    func samples(_ values: [Double?], source: String, unit: String) -> [PlotSpec.Sample] {
        values.enumerated().map { PlotSpec.Sample(utcMs: ms($0.offset), value: $0.element, source: source, unit: unit) }
    }

    /// The physiology lane: `rolling7` primary curve + `rawSamples` daily dots (2.5 pt semantic `Signal` ink) +
    /// Core `baselineComparisons` IQR band when calibrated.
    func plot(_ lane: PhysioLane) -> PlotSpec {
        let rawValues = lane.values.map { $0.isFinite ? Double($0) : nil }
        let curveValues: [Double?] = lane.rolling7.count == lane.values.count && lane.rolling7.contains(where: \.isFinite)
            ? lane.rolling7.map { $0.isFinite ? Double($0) : nil }
            : rawValues
        let finite = finished(lane)
        var bands: [PlotSpec.EnvelopeBand] = []
        if let comparison = baselineComparisons.first(where: { $0.key == lane.key }),
           comparison.isCalibrated,
           let lo = comparison.baseline.p25 ?? comparison.bandLow,
           let hi = comparison.baseline.p75 ?? comparison.bandHigh,
           lo.isFinite, hi.isFinite {
            bands = [PlotSpec.EnvelopeBand(points: [.init(epochMs: domain.lowerBound, low: lo, high: hi),
                                                   .init(epochMs: domain.upperBound, low: lo, high: hi)],
                                           signal: lane.role, alpha: 0.12)]
        } else if baselineComparisons.isEmpty, showsBands, finite.count >= 4 {
            let band = TrendsScreen.personalBand(finite)
            bands = [PlotSpec.EnvelopeBand(points: [.init(epochMs: domain.lowerBound, low: band.low, high: band.high),
                                                   .init(epochMs: domain.upperBound, low: band.low, high: band.high)],
                                           signal: lane.role, alpha: 0.12)]
        }
        return PlotSpec(mode: .line, domain: domain,
                        lanes: [PlotSpec.Lane(samples: samples(curveValues, source: lane.key, unit: lane.sampleUnit),
                                              signal: lane.role, showsEndpoint: true,
                                              rawSamples: samples(rawValues, source: lane.key, unit: lane.sampleUnit))],
                        spoken: lane.title, envelopeBands: bands, axisFormat: .calendarDays)
    }

    /// The exposure lane: compound mean curves with trough-to-peak `EnvelopeBand`, `focusedSeriesId` isolation,
    /// and real `programPhaseBands` (only for the focused or lone compound). Nil when nothing is drawn.
    func exposurePlot(hidden: Set<String>) -> PlotSpec? {
        let drawn = exposure.filter { !hidden.contains($0.compoundId) }
        guard !drawn.isEmpty else { return nil }
        let lanes = drawn.map { series -> PlotSpec.Lane in
            let bandPoints = zip(series.troughPercent.indices, zip(series.troughPercent, series.peakPercent)).compactMap {
                (idx, pair) -> PlotSpec.BandPoint? in
                guard let lo = pair.0, let hi = pair.1, lo.isFinite, hi.isFinite else { return nil }
                return PlotSpec.BandPoint(epochMs: ms(idx), low: min(lo, hi), high: max(lo, hi))
            }
            let envelope = bandPoints.isEmpty ? nil : PlotSpec.EnvelopeBand(points: bandPoints, signal: series.role.role, alpha: 0.16)
            return PlotSpec.Lane(samples: samples(series.percent, source: series.compoundId, unit: "%"),
                                 tint: series.role, seriesId: series.compoundId, envelope: envelope)
        }
        let activeBandsSource: ExposureSeries? = {
            if let focusedCompoundId { return drawn.first { $0.compoundId == focusedCompoundId } }
            return drawn.count == 1 ? drawn.first : nil
        }()
        let phaseBands: [PlotSpec.PhaseBand] = (activeBandsSource?.phaseBands ?? []).compactMap { band in
            let lo = max(0, band.startDayIdx)
            let hi = min(count - 1, band.endDayIdx)
            guard lo <= hi else { return nil }
            return PlotSpec.PhaseBand(epochMsRange: ms(lo)...(ms(hi) + Self.dayMs), label: band.label, isCycleOff: band.isCycleOff)
        }
        return PlotSpec(mode: .line, domain: domain, lanes: lanes, spoken: "Exposure",
                        axisFormat: .calendarDays, focusedSeriesId: focusedCompoundId, phaseBands: phaseBands)
    }

    static let exposureLaneId = "exposure"

    /// A compound named directly on the exposure lane, over the day of its window peak.
    struct ExposureLeader: Equatable, Sendable {
        let compoundId: String
        let name: String
        let tint: GooseSeriesTint
        let peakMs: Int64
    }

    /// The drawn compounds with the most exposure in the window, largest first: the sum of their daily shares, the one
    /// measure the lane draws that compares across compounds (canonical amounts do not share a unit). Ties go by id, so
    /// the pick is stable. A compound with no exposure in the window is never named.
    func exposureLeaders(hidden: Set<String>, limit: Int = 3) -> [ExposureLeader] {
        let ranked = exposure.filter { !hidden.contains($0.compoundId) }
            .compactMap { series -> (series: ExposureSeries, total: Double, peak: Int)? in
                let total = series.percent.compactMap { $0 }.reduce(0, +)
                guard total > 0, let peak = series.percent.indices.max(by: {
                    (series.percent[$0] ?? -1) < (series.percent[$1] ?? -1)
                }) else { return nil }
                return (series, total, peak)
            }
            .sorted { $0.total != $1.total ? $0.total > $1.total : $0.series.compoundId < $1.series.compoundId }
        return ranked.prefix(max(0, limit)).map {
            ExposureLeader(compoundId: $0.series.compoundId, name: TrendsCompoundColors.name($0.series.compoundId),
                           tint: $0.series.role, peakMs: ms($0.peak))
        }
    }

    func spec(hidden: Set<String>) -> CompositePlotSpec {
        var lanes: [CompositePlotSpec.Lane] = []
        if let exposure = exposurePlot(hidden: hidden) {
            lanes.append(.init(id: Self.exposureLaneId, title: "Exposure", unit: "% peak", plot: exposure,
                               weight: 1.2, style: .pkEnvelope))
        }
        // The caption strip prints `title · unit`; the header puts the latest value (unit included) in the unit slot, so
        // the lane reads `HRV · 99 ms` while the scrub callout, which prints the title alone, stays `HRV 62 ms`.
        lanes += activeLanes.map { .init(id: $0.key, title: $0.title, unit: $0.headerValue, plot: plot($0)) }
        let markers = shiftMarkers.compactMap { marker -> PlotSpec.VerticalMarker? in
            guard marker.dayIndex >= 0, marker.dayIndex < count else { return nil }
            return .init(epochMs: ms(marker.dayIndex), label: marker.deltaLabel.map { "Shift \($0)" }, signal: .signalAmber,
                         dashed: true, pillAtTop: true)
        }
        return CompositePlotSpec(domain: domain, lanes: lanes, markers: markers, axisFormat: .calendarDays,
                                 timeZone: .gmt, spoken: "Exposure and physiology, last \(days) days",
                                 focusedSeriesId: focusedCompoundId)
    }

    /// The day under a scrub instant.
    func index(forCursor utcMs: Int64) -> Int? {
        guard count > 0 else { return nil }
        let raw = (Double(utcMs) - Double(ms(0))) / Double(Self.dayMs)
        return min(max(Int(raw.rounded()), 0), count - 1)
    }

    /// The scrub readout: every scored lane's value, `No data` where the day is missing, and every drawn compound's
    /// exposure kept even when the physiology is missing.
    func readout(at index: Int, hidden: Set<String> = []) -> TrendsScrubReadout? {
        guard index >= 0, index < count else { return nil }
        var day = GooseFormat.isoDay(startDay.plusDays(Int64(index)).description)
        let physio = activeLanes.map { lane in
            lane.text(at: index).map { "\(lane.title) \($0)\(suffix(lane, at: index))" }
                ?? "\(lane.title) \(missingWords(lane, at: index))"
        }
        if activeLanes.allSatisfy({ $0.text(at: index) == nil }) { day += " · \(Self.noData)" }
        let doses = exposure.filter { !hidden.contains($0.compoundId) }.compactMap { series -> String? in
            let value = index < series.percent.count ? series.percent[index] : nil
            let dosed = series.doseDays.contains(index)
            guard value != nil || dosed else { return nil }
            let level = value.flatMap { GooseFormat.number($0) }.map { "\($0)%" } ?? Self.noData
            return "\(TrendsCompoundColors.name(series.compoundId)) \(level)\(dosed ? " · dose" : "")"
        }
        return TrendsScrubReadout(day: day, values: (physio + doses).joined(separator: " · "))
    }

    static let noData = "No data"
}

/// Layout shared by secondary composite fixtures. The Trends strips have no text over their samples.
enum CompositeLabelLayout {
    static let scaleRole = GooseTypeRole.axisTabular
    static let nameRole = GooseTypeRole.caption
    static func face(_ role: GooseTypeRole) -> Font { GooseFonts.font(role.spec, fixedSize: role.spec.size) }
    /// One scale line: the axis role's own line height.
    static let lineHeight = CGFloat(GooseTypeRole.axisTabular.spec.lineHeight)
    /// Clear space between the plot's right edge and the widest scale label.
    static let gap: CGFloat = 4
    /// The narrowest the scale column ever is.
    static let minimumGutter: CGFloat = 40

    /// The scale column's width: the widest high or low any lane shows, measured in the scale face, plus the gap;
    /// never under `minimumGutter`. A sleep high of `12.3h` widens the column instead of being cut.
    static func gutterWidth(_ scales: [ExposurePhysiologyModel.LaneScale]) -> CGFloat {
        gutterWidth(scales, measure: { scaleTextWidth($0) })
    }

    static func gutterWidth(_ scales: [ExposurePhysiologyModel.LaneScale], measure: (String) -> CGFloat) -> CGFloat {
        let widest = scales.flatMap { [$0.highText, $0.lowText] }.map(measure).max() ?? 0
        return max(minimumGutter, ceil(widest) + gap)
    }

    /// The width `text` takes in the scale face (`scaleFont`), measured by the system text engine.
    static func scaleTextWidth(_ text: String) -> CGFloat {
        ceil((text as NSString).size(withAttributes: [.font: scaleFont]).width)
    }

    /// The scale face as the system text engine measures it: the axis role's own registered face, weight (`wght`
    /// axis) and tabular figures at its token size, as `face(scaleRole)` draws it. Built once: it never changes.
    private static let scaleFont: UIFont = {
        let spec = scaleRole.spec
        // `GooseFonts.faceName` names the variable faces (Inter, Roboto Mono) by family, the static ones by PostScript
        // name; the descriptor matches each by the attribute it is.
        let faceKey: UIFontDescriptor.AttributeName
        switch spec.family {
        case .inter, .robotoMono: faceKey = .family
        case .spaceGrotesk, .plusJakartaSans: faceKey = .name
        }
        var attributes: [UIFontDescriptor.AttributeName: Any] = [
            faceKey: GooseFonts.faceName(spec.family, weight: spec.weight),
            UIFontDescriptor.AttributeName(rawValue: kCTFontVariationAttribute as String): [weightAxisTag: spec.weight],
        ]
        if spec.features.contains("tnum") {
            attributes[.featureSettings] = [[UIFontDescriptor.FeatureKey.type: kNumberSpacingType,
                                             UIFontDescriptor.FeatureKey.selector: kMonospacedNumbersSelector]]
        }
        return UIFont(descriptor: UIFontDescriptor(fontAttributes: attributes), size: CGFloat(spec.size))
    }()

    /// The OpenType `wght` variation axis tag.
    private static let weightAxisTag = 0x7767_6874

    struct Mark: Equatable {
        let text: String
        let y: CGFloat
    }

    /// Where each lane's high and low sit: at the y the plot draws that value, kept inside the lane's frame and one
    /// line apart, so two labels never touch and never cross into the next lane. A flat lane prints one label.
    static func scaleMarks(_ spec: CompositePlotSpec, _ lanes: [CartesianResolvedLane], plot: CGSize,
                           scales: [String: ExposurePhysiologyModel.LaneScale]) -> [Mark] {
        let (frames, projections) = CartesianGeometry.frames(spec, lanes, size: plot)
        let half = lineHeight / 2
        var marks: [Mark] = []
        for (index, lane) in spec.lanes.enumerated() {
            guard let scale = scales[lane.id], index < frames.lanes.count, index < projections.count,
                  let frame = frames.lanes[index], let projection = projections[index] else { continue }
            let top = frame.minY + half
            let high = min(max(projection.y(scale.high), top), max(top, frame.maxY - half - lineHeight))
            marks.append(Mark(text: scale.highText, y: high))
            guard scale.lowText != scale.highText else { continue }
            let low = min(max(projection.y(scale.low), high + lineHeight), frame.maxY - half)
            guard low - high >= lineHeight else { continue }
            marks.append(Mark(text: scale.lowText, y: low))
        }
        return marks
    }
}

/// Where the three largest compounds are named on the exposure lane: in the caption strip or a row down the bar area,
/// never over a bar, a gap hatch, a marker line or another name. Pure geometry in the plot's own frames, so a test
/// can place the names without drawing them.
extension CompositeLabelLayout {
    /// A compound name on the exposure lane: the pill it sits in, and the leader it names.
    struct NameMark: Equatable {
        let leader: ExposurePhysiologyModel.ExposureLeader
        let rect: CGRect
    }

    /// The pill a compound name sits in: one caption line (the role's own line height), wide enough for the name and
    /// its inset. It fits the plot's 16 pt caption strip exactly.
    static let pillHeight = CGFloat(GooseTypeRole.caption.spec.lineHeight)
    static let pillInset: CGFloat = 4
    /// Clear space between two names in one row, and after the lane's own caption.
    static let nameSpacing: CGFloat = 6
    /// Clear space either side of a marker line (1 pt wide, snapped to the pixel grid).
    static let markerClearance: CGFloat = 2

    /// The names to draw: all of them at rest, none while a scrub is live.
    static func shownLeaders(_ leaders: [ExposurePhysiologyModel.ExposureLeader],
                             scrubAt cursor: Int64?) -> [ExposurePhysiologyModel.ExposureLeader] {
        cursor == nil ? leaders : []
    }

    /// Where the compound names sit on the exposure lane, largest compound first. A name is placed whenever a free
    /// span wide enough exists anywhere in the lane, and it never covers a bar or another name:
    /// 1. the lane's caption strip (no data is drawn there), right of `Exposure · % of window peak`, at the free spot
    ///    nearest the day of its peak;
    /// 2. else the rows down the bar area, at the free span nearest its peak day: the span centred on the peak when it
    ///    is free, else the nearest one (an upper row wins a tie). A row is blocked over every day whose stack rises
    ///    into it, over every gap hatch, and around every name already there;
    /// 3. else nowhere: the chip row below stays the legend.
    /// A marker line (a shift) crosses the strip and every row, so no name sits on one either.
    ///
    /// `width` measures a name; `captionWidth` the lane's caption in the plot's caption face (`width` when nil).
    static func nameMarks(_ spec: CompositePlotSpec, _ lanes: [CartesianResolvedLane], plot: CGSize,
                          leaders: [ExposurePhysiologyModel.ExposureLeader], width: (String) -> CGFloat,
                          captionWidth: ((String) -> CGFloat)? = nil) -> [NameMark] {
        guard !leaders.isEmpty,
              let index = spec.lanes.firstIndex(where: { $0.id == ExposurePhysiologyModel.exposureLaneId }) else { return [] }
        let (frames, projections) = CartesianGeometry.frames(spec, lanes, size: plot)
        guard index < frames.lanes.count, index < projections.count, index < lanes.count,
              let frame = frames.lanes[index], let projection = projections[index] else { return [] }
        let lane = spec.lanes[index]
        let values = projection.rect
        let bounds = values.minX...values.maxX
        let tops = stackTops(lane.plot)
        // Half the distance between two day centres: wider than any bar the engine draws on a day.
        let dayCount = lane.plot.lanes.map(\.samples.count).max() ?? 1
        let halfDay = values.width / CGFloat(max(1, dayCount - 1)) / 2

        /// The x spans a pill whose bottom edge is at `bottom` may not enter: every day whose bar top rises above it.
        func bars(below bottom: CGFloat) -> [ClosedRange<CGFloat>] {
            tops.compactMap { utc, total in
                guard projection.y(total) < bottom + 1 else { return nil }
                let x = projection.x(utc)
                return (x - halfDay)...(x + halfDay)
            }
        }
        func spaced(_ taken: [ClosedRange<CGFloat>]) -> [ClosedRange<CGFloat>] {
            taken.map { ($0.lowerBound - nameSpacing)...($0.upperBound + nameSpacing) }
        }
        // What else the plot draws on this lane: the gap hatch across the bar area (`GooseCartesianPlotRenderers
        // .gapHatch`), and each marker line, from the top of the whole plot to its foot (`.markers`).
        let hatches = hatchSpans(lane.plot, lanes[index].trace, projection: projection)
        let lines = markerSpans(spec, projection: projection)

        typealias Row = (midY: CGFloat, taken: [ClosedRange<CGFloat>], bars: [ClosedRange<CGFloat>])
        var strip: Row?
        if GooseCartesianPlotLayout.isCaptioned(frame, title: lane.title) {
            let rect = GooseCartesianPlotLayout.captionRect(frame)
            if rect.height >= pillHeight, let caption = lane.caption {
                let captionEnd = rect.minX + GooseCartesianPlotCaption.inset + (captionWidth?(caption) ?? width(caption))
                strip = (rect.midY, [rect.minX...captionEnd], lines)
            }
        }
        var rows: [Row] = []
        var y = values.minY + pillHeight / 2
        while y + pillHeight / 2 <= values.maxY {
            rows.append((y, [], bars(below: y + pillHeight / 2) + hatches + lines))
            y += pillHeight
        }

        var marks: [NameMark] = []
        func place(_ leader: ExposurePhysiologyModel.ExposureLeader, _ span: ClosedRange<CGFloat>, midY: CGFloat) {
            marks.append(NameMark(leader: leader, rect: CGRect(x: span.lowerBound, y: midY - pillHeight / 2,
                                                               width: span.upperBound - span.lowerBound, height: pillHeight)))
        }
        for leader in leaders {
            let w = width(leader.name) + pillInset * 2
            guard w <= values.width else { continue }
            let ideal = projection.x(leader.peakMs)
            if let current = strip,
               let free = nearestFree(width: w, to: ideal, within: bounds, blocked: spaced(current.taken) + current.bars) {
                strip = (current.midY, current.taken + [free], current.bars)
                place(leader, free, midY: current.midY)
                continue
            }
            var best: (row: Int, span: ClosedRange<CGFloat>, distance: CGFloat)?
            for (r, row) in rows.enumerated() {
                guard let free = nearestFree(width: w, to: ideal, within: bounds, blocked: spaced(row.taken) + row.bars)
                else { continue }
                let distance = abs((free.lowerBound + free.upperBound) / 2 - ideal)
                if best.map({ distance < $0.distance }) ?? true { best = (r, free, distance) }
            }
            guard let best else { continue }
            rows[best.row].taken.append(best.span)
            place(leader, best.span, midY: rows[best.row].midY)
        }
        return marks
    }

    /// The span `width` wide inside `bounds`, clear of every `blocked` interval, whose centre is nearest `ideal`; nil
    /// when no gap is wide enough. Touching a blocked interval's edge is clear.
    static func nearestFree(width: CGFloat, to ideal: CGFloat, within bounds: ClosedRange<CGFloat>,
                            blocked: [ClosedRange<CGFloat>]) -> ClosedRange<CGFloat>? {
        guard width > 0, bounds.upperBound - bounds.lowerBound >= width else { return nil }
        var gaps: [ClosedRange<CGFloat>] = []
        var cursor = bounds.lowerBound
        for block in blocked.sorted(by: { $0.lowerBound < $1.lowerBound }) {
            guard cursor < bounds.upperBound else { break }
            if block.lowerBound > cursor { gaps.append(cursor...min(block.lowerBound, bounds.upperBound)) }
            cursor = max(cursor, block.upperBound)
        }
        if cursor < bounds.upperBound { gaps.append(cursor...bounds.upperBound) }
        var best: (span: ClosedRange<CGFloat>, distance: CGFloat)?
        for gap in gaps where gap.upperBound - gap.lowerBound >= width {
            let centre = min(max(ideal, gap.lowerBound + width / 2), gap.upperBound - width / 2)
            let distance = abs(centre - ideal)
            if best.map({ distance < $0.distance }) ?? true { best = ((centre - width / 2)...(centre + width / 2), distance) }
        }
        return best?.span
    }

    /// The x spans the plot hatches over a lane, clipped to its value rect: where Core has no value for a day.
    static func hatchSpans(_ plot: PlotSpec, _ trace: CorePlotTrace,
                           projection: CartesianProjection) -> [ClosedRange<CGFloat>] {
        let rect = projection.rect
        return GooseCartesianPlotRenderers.hatchSpans(plot, trace).compactMap { gap in
            let left = max(rect.minX, projection.x(gap.lowerBound)), right = min(rect.maxX, projection.x(gap.upperBound))
            return right > left ? left...right : nil
        }
    }

    /// The x span of each marker line inside the domain, with `markerClearance` either side.
    static func markerSpans(_ spec: CompositePlotSpec, projection: CartesianProjection) -> [ClosedRange<CGFloat>] {
        spec.markers.filter { spec.domain.contains($0.epochMs) }.map { marker in
            let x = projection.x(marker.epochMs)
            return (x - markerClearance)...(x + markerClearance)
        }
    }

    /// The top of each day's drawn exposure: sum for stacked bars, or the peak curve/envelope value for overlaid lines.
    static func stackTops(_ plot: PlotSpec) -> [Int64: Double] {
        var tops: [Int64: Double] = [:]
        for series in plot.lanes {
            for sample in series.samples where plot.domain.contains(sample.utcMs) {
                guard let value = sample.value, value.isFinite, value > 0 else { continue }
                if plot.mode == .stackedBars {
                    tops[sample.utcMs, default: 0] += value
                } else {
                    tops[sample.utcMs] = max(tops[sample.utcMs] ?? 0, value)
                }
            }
            if plot.mode != .stackedBars, let points = series.envelope?.points {
                for point in points where plot.domain.contains(point.epochMs) {
                    guard point.high.isFinite, point.high > 0 else { continue }
                    tops[point.epochMs] = max(tops[point.epochMs] ?? 0, point.high)
                }
            }
        }
        return tops
    }
}
