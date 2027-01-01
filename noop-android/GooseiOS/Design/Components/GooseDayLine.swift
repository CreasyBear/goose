import GooseAppState
import GooseBiohack
import SwiftUI

/// One reading of a `GooseDayLine`. No value: the line breaks. `millis` are the thousandths after `at`, for beats, which can
/// share a second.
struct GooseDayLineReading: Hashable, Sendable {
    let at: Int64
    let value: Double?
    let millis: Int

    init(at: Int64, value: Double?, millis: Int = 0) {
        self.at = at
        self.value = value
        self.millis = millis
    }

    /// In thousandths of a second.
    var moment: Int64 { at * 1_000 + Int64(millis) }

    fileprivate func isShown(on line: GooseDayLineSeries, _ axis: GooseChartAxis, now: Int64?) -> Bool {
        axis.shows(moment, now: now, workedOutFrom: line.estimatedFrom)
    }
}

/// One line of a `GooseDayLine`.
///
/// - `name`: for the key. Two lines each need one: a colour alone says nothing.
/// - `readings`: in order of time, each as it was recorded.
/// - `colour`: white, `.textPrimary`. Strain for a session, for strain and for burned.
/// - `inSteps`: for what is added at once, such as a meal. Each value is the total from its moment on, and stands until the
///   next one. So a long silence does not break it, nor does a strap that was off. Any other gap does.
/// - `estimatedFrom`: from here on the values are worked out, such as the battery. Give one at that moment: a silence before it
///   is not bridged. Only these are drawn after now, at half strength. Without it the line stops at now.
struct GooseDayLineSeries {
    let name: String?
    let readings: [GooseDayLineReading]
    let colour: GooseColorRole
    let inSteps: Bool
    let estimatedFrom: Int64?

    init(name: String?, readings: [GooseDayLineReading], colour: GooseColorRole, inSteps: Bool = false, estimatedFrom: Int64? = nil) {
        self.name = name
        self.readings = readings
        self.colour = colour
        self.inSteps = inSteps
        self.estimatedFrom = estimatedFrom
    }
}

enum GooseDayLineHeight: CGFloat {
    /// In a `GooseStack`, under a row with its name and value.
    case strip = 44
    case plot = 138
    /// Under the figure of the page.
    case large = 226
}

/// A line as it is drawn: the readings that belong together, and nothing between them.
///
/// A reading after now is drawn only where the values are worked out. See `GooseChartAxis.shows`. Two readings are joined unless
/// something between them is not known: a gap, a silence that is too long, or the time from now until the values are worked out.
/// All of it is reckoned in thousandths of a second, because beats have them.
struct GooseDayLineStretches {
    struct Point: Hashable, Sendable {
        let at: Int64
        let millis: Int
        let value: Double

        /// `moment` in thousandths of a second.
        init(moment: Int64, value: Double) {
            at = moment / 1_000
            millis = Int(moment % 1_000)
            self.value = value
        }

        var moment: Int64 { at * 1_000 + Int64(millis) }
    }

    /// Where this line is not known: its gaps, each with its first moment and without its last, and the moments at which it was
    /// given without a value.
    private let gaps: [Range<Int64>]
    private let missing: Set<Int64>
    let all: [[Point]]

    init(_ line: GooseDayLineSeries, gaps: [GooseNightGap], longestSilence: Int64, axis: GooseChartAxis, now: Int64?) {
        let workedOutFrom = line.estimatedFrom.map { $0 * 1_000 } ?? .max, present = now.map { $0 * 1_000 } ?? .max
        // A total does not change because the strap was off. Any other gap says that the total itself is not known.
        let gaps = gaps.filter { !line.inSteps || $0.reason != .notWorn }.compactMap(\.moments)
        let shownReadings = line.readings.filter { $0.isShown(on: line, axis, now: now) }
        let missing = Set(shownReadings.filter { ($0.value?.isFinite ?? false) == false }.map(\.moment))
        var stretches: [[Point]] = []
        var current: [Point] = []
        func close() {
            if !current.isEmpty { stretches.append(current) }
            current = []
        }
        /// Until when a total stands after `held`, at the latest until `next`.
        func stands(_ held: Int64, until next: Int64) -> Int64 {
            let known = held >= workedOutFrom || workedOutFrom <= present ? next : min(next, present)
            return gaps.filter { $0.lowerBound < next && $0.upperBound > held }.reduce(known) { min($0, max($1.lowerBound, held)) }
        }
        /// Draws the total on to `next`. False when it is not known until there, and the line breaks.
        func hold(until next: Int64) -> Bool {
            guard line.inSteps, let held = current.last else { return true }
            let until = stands(held.moment, until: next)
            if until > held.moment { current.append(Point(moment: until, value: held.value)) }
            return until >= next
        }
        func isJoined(_ before: Int64, _ next: Int64) -> Bool {
            if gaps.contains(where: { $0.lowerBound < next && $0.upperBound > before }) { return false }
            if before >= workedOutFrom { return true }
            return next - before <= longestSilence * 1_000 && (next <= present || workedOutFrom <= present)
        }
        for reading in shownReadings {
            guard !missing.contains(reading.moment), let value = reading.value, value.isFinite else {
                _ = hold(until: reading.moment)
                close()
                continue
            }
            if let before = current.last,
               !(line.inSteps ? hold(until: reading.moment) : isJoined(before.moment, reading.moment)) { close() }
            current.append(Point(moment: reading.moment, value: value))
        }
        if let held = current.last, case .clock(_, let end, _) = axis {
            _ = hold(until: held.moment >= workedOutFrom ? end * 1_000 : min(end * 1_000, present))
        }
        close()
        all = stretches
        self.gaps = gaps
        self.missing = missing
    }

    /// The value where the line passes `second`. Nothing where it does not, and nothing where it is not known, also when the line
    /// is drawn up to that very moment.
    func value(at second: Int64) -> Double? {
        let moment = second * 1_000
        guard !missing.contains(moment), !gaps.contains(where: { $0.contains(moment) }) else { return nil }
        guard let stretch = all.last(where: { $0[0].moment <= moment }),
              let index = stretch.lastIndex(where: { $0.moment <= moment }) else { return nil }
        let before = stretch[index]
        guard before.moment != moment else { return before.value }
        guard index + 1 < stretch.count else { return nil }
        let after = stretch[index + 1]
        return before.value + (after.value - before.value) * Double(moment - before.moment) / Double(after.moment - before.moment)
    }
}

private extension GooseNightGap {
    /// From its first moment up to its last, in thousandths of a second. The last is no longer in it.
    var moments: Range<Int64>? { until > from ? from * 1_000..<until * 1_000 : nil }
}

/// The scale of a `GooseDayLine`, and the values its lines stand at.
struct GooseDayLineScale {
    let low: Double
    let high: Double
    /// Two at most.
    let guides: [Double]

    /// `fixed` for a measurement with a scale of its own. Otherwise it runs from a round number under the lowest of `values`
    /// to one over the highest. The lines stand at round numbers, or at both ends of `target` where there is room for both
    /// labels: `room` is the height from the lowest to the highest.
    init(_ values: [Double], fixed: ClosedRange<Double>?, target: ClosedRange<Double>?, room: Double,
         labelRoom: Double = Self.defaultLabelRoom) {
        var least = fixed?.lowerBound ?? values.min() ?? 0, most = fixed?.upperBound ?? values.max() ?? 0
        if most <= least {
            // One value all day. It stands near the middle, and a scale that begins at 0 keeps its 0.
            least = least >= 0 ? max(0, least - 3) : least - 3
            most += 3
        }
        let power = pow(10, log10((most - least) / 3).rounded(.down))
        // Counted in steps. A reading on a round number still has room for its glow, and only a scale from 0 begins at a value.
        func under(_ step: Double) -> Double {
            fixed != nil || least == 0 ? (least / step + 1e-9).rounded(.down) : (least / step - 1e-9).rounded(.up) - 1
        }
        func over(_ step: Double) -> Double { (most / step + 1e-9).rounded(.down) + (fixed == nil ? 1 : 0) }
        let step = [1, 2, 5, 10, 20].map { $0 * power }.first { over($0) - under($0) <= 3 } ?? 50 * power
        let low = fixed == nil ? under(step) * step : least, high = fixed == nil ? over(step) * step : most
        self.low = low
        self.high = high
        if let target, target.lowerBound > low, target.upperBound <= high,
           (target.upperBound - target.lowerBound) / (high - low) * room >= labelRoom {
            guides = [target.lowerBound, target.upperBound]
        } else {
            guides = [1, 2].map { (under(step) + $0) * step }.filter { $0 <= high + step * 1e-9 }
        }
    }

    /// Between two lines, so that neither label covers the other line.
    private static let defaultLabelRoom: Double = 24

    /// The height of a value, from 0 to 1.
    func share(_ value: Double) -> Double { (value - low) / (high - low) }
}

/// What was measured along one clock, as a line: a day, an hour, a session, or the days since a charge. The twin of
/// `GooseDayLine.kt`: same name, same parameters. A night with its sleep stages is a `GooseNightHeart`.
///
/// - `lines`: one, or two that share a unit and a scale. The first is drawn on top. Two have a key under the plot, also
///   under a strip.
/// - `unit`: `bpm`, or `%, est. after now` where a line goes on after now. A strip leaves it to the row above it.
/// - `scale`: where the measurement has one, such as 0 to 3 for stress.
/// - `target`: a soft band.
/// - `gaps`: each breaks the line, for both lines. What is missing in one of two is a reading without a value. Where the strap
///   was off it is hatched, "Not worn", and a line in steps goes on.
/// - `longestSilence`: in seconds. Two readings further apart are not joined: 15 minutes over a day, 30 seconds live.
/// - `valuesAtLeft`: for a line that only climbs.
/// - `now`: the present moment, on every day. Outside the clock it has no beam. A clock that lies ahead of it shows only what is
///   worked out. A live page gives the moment of its latest reading, so that the line meets the beam with its dot.
/// - `guide`: writes a value of the scale, from the formatter.
/// - `read`: what a finger reads at a moment. Nothing there: "No reading".
/// - `emptyReason`: what stands in the middle when nothing was measured.
/// - `readEach`: for beats. The readings of the first line are then read one by one, and this says what stands at one, by its
///   place in `readings`. `read` knows only a second, and two beats can share it. Which one a finger reaches: `GoosePlotStops`.
///
/// In a `GooseStack` the beams and the times are the stack's.
struct GooseDayLine: View {
    @ScaledMetric(relativeTo: .caption) private var line: Double = 16

    let lines: [GooseDayLineSeries]
    let unit: String
    let scale: ClosedRange<Double>?
    let target: ClosedRange<Double>?
    let gaps: [GooseNightGap]
    let longestSilence: Int64
    let valuesAtLeft: Bool
    let start: Int64
    let end: Int64
    let zone: PkZone
    /// The now that has a beam.
    let now: Int64?
    private let present: Int64?
    let bed: Int64?
    let height: GooseDayLineHeight
    let guide: (Double) -> String
    let read: (Int64) -> [(name: String, shown: GooseShown)]
    let emptyReason: GooseMissing
    let loading: Bool
    let readEach: ((Int) -> [(name: String, shown: GooseShown)])?

    init(lines: [GooseDayLineSeries], unit: String, scale: ClosedRange<Double>? = nil, target: ClosedRange<Double>? = nil,
         gaps: [GooseNightGap] = [], longestSilence: Int64 = 900, valuesAtLeft: Bool = false, start: Int64, end: Int64,
         zone: PkZone, now: Int64? = nil, bed: Int64? = nil, height: GooseDayLineHeight = .plot,
         guide: @escaping (Double) -> String, read: @escaping (Int64) -> [(name: String, shown: GooseShown)],
         emptyReason: GooseMissing, loading: Bool = false,
         readEach: ((Int) -> [(name: String, shown: GooseShown)])? = nil) {
        self.lines = Array(lines.prefix(2))
        self.unit = unit
        self.scale = scale
        self.target = target
        // One that begins at the end of the clock counts too: there nothing is known any more.
        self.gaps = gaps.filter { $0.until > start && $0.from <= end }
        self.longestSilence = longestSilence
        self.valuesAtLeft = valuesAtLeft
        self.start = start
        self.end = end
        self.zone = zone
        let axis = GooseChartAxis.clock(start: start, end: end, zone: zone)
        self.now = axis.onPlot(now)
        present = now
        self.bed = bed
        self.height = height
        self.guide = guide
        self.read = read
        self.emptyReason = emptyReason
        self.loading = loading
        self.readEach = readEach
    }

    var body: some View {
        let axis = GooseChartAxis.clock(start: start, end: end, zone: zone)
        let isStrip = height == .strip
        let drawn = lines.map {
            GooseDayLineStretches($0, gaps: gaps, longestSilence: longestSilence, axis: axis, now: present)
        }
        let values = drawn.flatMap { $0.all.joined().map(\.value) }
        let isEmpty = values.isEmpty || loading
        let ends = target.map { [$0.lowerBound, $0.upperBound] } ?? []
        // The top line, the times and the label of the highest line take the rest.
        let shown = GooseDayLineScale(values + ends, fixed: scale, target: target, room: Double(height.rawValue) - 56,
                                      labelRoom: line + 8)
        // Without a reading only a scale of its own has values to write. A strip has room for one.
        let guides = values.isEmpty && scale == nil ? [] : shown.guides.suffix(isStrip ? 1 : 2)
        VStack(alignment: .leading, spacing: GooseSpacing.s12) {
            GooseChartFrame(unit: isStrip ? "" : unit, height: height.rawValue, axis: axis,
                            guides: guides.map { GooseGuide(at: shown.share($0), label: guide($0)) },
                            ticks: isStrip ? [] : axis.ticks(),
                            beams: beams, read: reading, emptyReason: values.isEmpty && !loading ? emptyReason : nil,
                            loading: loading, spoken: spoken, stops: stops) { area in
                ZStack(alignment: .topLeading) {
                    ForEach(Array(offWrist.enumerated()), id: \.offset) { _, gap in
                        GoosePlotGap(area: area, from: .moment(max(gap.from, start)), to: .moment(min(gap.until, end)), reason: gap.reason)
                    }
                    GooseDayLines(lines: lines, drawn: drawn, scale: shown, target: target, now: area.onPlot(present),
                                  aheadX: area.aheadX(of: present), area: area)
                }
            }
            .environment(\.gooseGuidesAtLeft, valuesAtLeft)
            if !isEmpty, lines.count == 2 || !offWrist.isEmpty { key }
        }
    }

    /// A strip has no line above it for their names.
    private var beams: [GooseBeam] {
        var beams: [GooseBeam] = []
        if let now { beams.append(height == .strip ? GooseBeam(at: .moment(now), kind: .now) : .now(now)) }
        if let bed { beams.append(height == .strip ? GooseBeam(at: .moment(bed), kind: .bed) : .bed(bed, zone: zone)) }
        return beams
    }

    /// `Eaten, Burned, est., kcal`
    private var spoken: String {
        let words = lines.compactMap(\.name) + [unit]
        return words.filter { !$0.isEmpty }.joined(separator: ", ")
    }

    private var offWrist: [GooseNightGap] { gaps.filter { $0.reason == .notWorn && $0.from < end } }

    /// The names of two lines, and what the hatching means: a short gap has no room for its words.
    private var key: some View {
        GooseFlowLayout(spacing: GooseSpacing.s16, lineSpacing: GooseSpacing.s4) {
            if lines.count == 2 {
                ForEach(Array(lines.enumerated()), id: \.offset) { _, line in
                    // Every colour has its entry. Without a name it says what is measured.
                    GooseDayLineKey(text: line.name ?? unit, colour: line.colour)
                }
            }
            if !offWrist.isEmpty { GooseDayLineKey(text: GooseMissing.notWorn.text, colour: nil) }
        }
        .padding(.horizontal, GooseSpacing.pageMargin)
        // The reading says each name with its value, and each gap says its own words.
        .accessibilityHidden(true)
    }

    private func reading(at position: GoosePlotPosition) -> GoosePlotReading? {
        guard case .moment(let moment) = position else { return nil }
        return GoosePlotReading(title: title(moment), values: readEach == nil ? read(moment) : [])
    }

    private func title(_ moment: Int64) -> String {
        GooseChartAxis.clock(start: start, end: end, zone: zone)
            .label(.moment(moment), today: present.map { PkLocalDate(epochSec: $0, zone: zone) })
    }

    /// The readings of the first line that are on the plot and have a value, each at its own time.
    private var stops: GoosePlotStops? {
        guard let readEach, let line = lines.first else { return nil }
        let axis = GooseChartAxis.clock(start: start, end: end, zone: zone)
        let shown = line.readings.indices.filter {
            let reading = line.readings[$0]
            return reading.value?.isFinite == true && reading.isShown(on: line, axis, now: present)
        }
        return GoosePlotStops(moments: shown.map { line.readings[$0].moment }, reach: longestSilence * 1_000,
                              gaps: gaps.compactMap(\.moments)) { stop in
            GoosePlotReading(title: title(line.readings[shown[stop]].at), values: readEach(shown[stop]))
        }
    }
}

/// One entry of the key: a dot in the colour of its line, or the hatching of a gap.
private struct GooseDayLineKey: View {
    @Environment(\.gooseTheme) private var theme

    let text: String
    /// Nothing for the hatching.
    let colour: GooseColorRole?

    var body: some View {
        HStack(spacing: GooseSpacing.s8) {
            if let colour {
                Circle().fill(theme.color(colour)).frame(width: 8, height: 8)
            } else {
                Canvas { context, size in
                    GooseCore21CanvasHelpers.fillHatchRect(CGRect(origin: .zero, size: size), in: &context, stroke: theme.color(.line),
                                                           background: .clear, step: 4, lineWidth: 1)
                }
                .frame(width: 16, height: 10)
            }
            GooseText(text, role: .detail)
        }
    }
}

/// The band of the target, the lines, and a dot where a line meets the now beam. The first line is drawn last, so the other
/// does not cover it.
private struct GooseDayLines: View {
    @Environment(\.gooseTheme) private var theme
    @Environment(\.goosePlotGround) private var ground

    let lines: [GooseDayLineSeries]
    let drawn: [GooseDayLineStretches]
    let scale: GooseDayLineScale
    let target: ClosedRange<Double>?
    let now: Int64?
    /// Where the part after now begins.
    let aheadX: CGFloat?
    let area: GoosePlotArea

    var body: some View {
        Canvas { context, _ in
            if let target {
                let top = area.y(min(1, scale.share(target.upperBound))), bottom = area.y(max(0, scale.share(target.lowerBound)))
                context.fill(Path(CGRect(x: 0, y: top, width: area.size.width, height: max(0, bottom - top))),
                             with: .color(theme.color(.textTertiary, opacity: 0.17)))
            }
            for (line, stretches) in zip(lines, drawn).reversed() {
                let points = stretches.all.map { stretch in
                    stretch.map { CGPoint(x: area.x(.moment($0.at), millis: $0.millis), y: area.y(scale.share($0.value))) }
                }
                drawGooseLevels(area.line(along: points), colour: theme.color(line.colour),
                                splitX: aheadX, area: area, in: &context)
            }
            for (line, stretches) in zip(lines, drawn).reversed() {
                guard let dot = dot(stretches) else { continue }
                drawGooseDot(at: dot, colour: theme.color(line.colour), edge: theme.color(ground), in: &context)
            }
        }
        .accessibilityHidden(true)
    }

    /// Where the line passes the now beam. One that stopped before it, however little, has none: nothing was measured now.
    private func dot(_ stretches: GooseDayLineStretches) -> CGPoint? {
        guard let now, let value = stretches.value(at: now) else { return nil }
        return CGPoint(x: area.x(.moment(now)), y: area.y(scale.share(value)))
    }
}
