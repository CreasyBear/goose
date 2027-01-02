import GooseAppState
import GooseBiohack
import SwiftUI

/// One heart rate reading.
struct GooseBeat {
    let at: Int64
    let bpm: Double
}

/// A stretch without readings, and why.
struct GooseNightGap {
    let from: Int64
    let until: Int64
    let reason: GooseMissing
}

/// From the lightest to the deepest, which is also from the top to the bottom.
enum GooseNightStageKind: Int, CaseIterable {
    case awake, rem, light, deep

    var text: String {
        switch self {
        case .awake: "Awake"
        case .rem: "REM"
        case .light: "Light"
        case .deep: "Deep"
        }
    }

    var role: GooseColorRole {
        switch self {
        case .awake: .nightAwake
        case .rem: .nightRem
        case .light: .nightLight
        case .deep: .nightDeep
        }
    }
}

struct GooseNightStage {
    let kind: GooseNightStageKind
    let from: Int64
    let until: Int64
}

enum GooseNightHeartForm {
    /// One line in order of time, with a key. On Recovery.
    case strip
    /// Four named levels, so that depth can be compared. On Sleep and Timeline.
    case levels
}

/// The readings of a night as the lines that may be drawn.
enum GooseNightLines {
    /// Readings further apart than this are not joined: the strap was off or silent.
    static let longestSilence: Int64 = 15 * 60

    /// The readings between `start` and `end` in runs. A run ends at a gap and at a long silence, so nothing is ever drawn
    /// across either.
    static func runs(_ beats: [GooseBeat], gaps: [GooseNightGap], start: Int64, end: Int64) -> [[GooseBeat]] {
        var runs: [[GooseBeat]] = []
        for beat in beats.filter({ $0.at >= start && $0.at <= end && $0.bpm.isFinite && $0.bpm > 0 }).sorted(by: { $0.at < $1.at }) {
            if let last = runs.last?.last, beat.at - last.at <= longestSilence,
               !gaps.contains(where: { $0.from < beat.at && $0.until > last.at }) {
                runs[runs.count - 1].append(beat)
            } else {
                runs.append([beat])
            }
        }
        return runs
    }
}

/// Heart rate from sleep to wake, then the sleep stages, then the times. The twin of `GooseNightHeart.kt`: same name, same
/// parameters.
///
/// - `beats`: this night's own readings, never another's. `lowest` is one of them.
/// - `stages`: empty while the night is settling. Then the line is drawn, and `Settling` stands where the stages will be.
/// - With no beats and no stages the frame is empty and says why: the reason of the first gap, else `Settling`.
/// - `zone`: where the user slept.
///
/// The plot says no unit. The line over it does, "Heart rate, beats per minute", which is the page's.
struct GooseNightHeart: View {
    private static let heartHeight: Double = 136
    /// A stage in the strip, and in the levels.
    private static let stripHeight: Double = 8, barHeight: Double = 12
    /// The corners of a stage. In the strip each is a piece of its own: this much off each end, and never narrower than `least`,
    /// so that a short waking can be seen.
    private static let corner: CGFloat = 2, offEachEnd: CGFloat = 0.75, least: CGFloat = 2

    @Environment(\.gooseTheme) private var theme
    @Environment(\.goosePlotGround) private var plotGround
    /// One line of `axis`.
    @ScaledMetric(relativeTo: .caption) private var line: Double = 16

    private let gaps: [GooseNightGap]
    private let stages: [GooseNightStage]
    private let form: GooseNightHeartForm
    private let lowest: GooseBeat?
    private let start: Int64
    private let end: Int64
    private let zone: PkZone
    private let runs: [[GooseBeat]]

    init(beats: [GooseBeat], gaps: [GooseNightGap] = [], stages: [GooseNightStage], form: GooseNightHeartForm,
         lowest: GooseBeat? = nil, start: Int64, end: Int64, zone: PkZone) {
        self.gaps = gaps
        let end = max(end, start + 1)
        self.stages = Self.coalesceStages(stages, start: start, end: end)
        self.form = form
        self.lowest = lowest
        self.start = start
        self.end = end
        self.zone = zone
        runs = GooseNightLines.runs(beats, gaps: gaps, start: start, end: end)
    }

    private static func coalesceStages(_ stages: [GooseNightStage], start: Int64, end: Int64) -> [GooseNightStage] {
        var out: [GooseNightStage] = []
        for stage in stages where stage.until > start && stage.from < end && stage.until > stage.from {
            let clamped = GooseNightStage(kind: stage.kind, from: max(stage.from, start), until: min(stage.until, end))
            if let last = out.last, last.kind == clamped.kind, clamped.from <= last.until {
                out[out.count - 1] = GooseNightStage(kind: last.kind, from: last.from, until: max(last.until, clamped.until))
            } else {
                out.append(clamped)
            }
        }
        return out
    }

    var body: some View {
        let scale = GooseHeartScale(runs.flatMap { $0 }.map(\.bpm) + (lowest.map { [$0.bpm] } ?? []))
        let height = Self.heartHeight + stageRoom, floor = stageRoom / height
        VStack(alignment: .leading, spacing: GooseSpacing.s12) {
            GooseChartFrame(
                // The page's line over it says it: "Heart rate, beats per minute".
                unit: "",
                // The times stand in it too.
                height: height + gooseFrameLine,
                axis: .clock(start: start, end: end, zone: zone),
                guides: runs.isEmpty ? [] : scale.guides.map {
                    GooseGuide(at: floor + scale.share($0) * (1 - floor), label: Self.bpm($0).number)
                },
                ticks: times,
                read: reading,
                emptyReason: runs.isEmpty && stages.isEmpty ? gaps.first?.reason ?? .settling : nil,
                spoken: Self.bpm(0).unit
            ) { area in
                plot(area, scale: scale, floor: floor)
            }
            if hasStageKey || hasHatching {
                key.padding(.horizontal, GooseSpacing.pageMargin)
            }
        }
    }

    private var hasStageKey: Bool { form == .strip && !stages.isEmpty }

    /// Without a beat there is no line that a gap could break.
    private var hasHatching: Bool {
        !runs.isEmpty && gaps.contains { $0.reason == .notWorn && $0.until > start && $0.from < end }
    }

    // MARK: - Drawing

    /// The pitch of the levels: a name, the bar under it, and the space to the next name.
    private var pitch: Double { line + GooseSpacing.s4 + Self.barHeight + GooseSpacing.s8 }

    /// What stands under the heart rate.
    private var stageRoom: Double {
        switch form {
        case .strip: GooseSpacing.s12 + max(Self.stripHeight, stages.isEmpty ? line : 0) + GooseSpacing.s8
        case .levels: GooseSpacing.s24 + pitch * Double(GooseNightStageKind.allCases.count)
        }
    }

    @ViewBuilder
    private func plot(_ area: GoosePlotArea, scale: GooseHeartScale, floor: Double) -> some View {
        let heartBase = area.y(floor)
        ZStack(alignment: .topLeading) {
            Canvas { context, _ in
                drawHeart(area, scale: scale, floor: floor, in: &context)
                drawStages(area, heartBase: heartBase, in: &context)
            }
            ForEach(gaps.indices, id: \.self) { index in
                let from = area.x(.moment(max(gaps[index].from, start))), until = area.x(.moment(min(gaps[index].until, end)))
                if !runs.isEmpty, gaps[index].reason == .notWorn, until - from > line * 4 {
                    GoosePlotLabel(x: (from + until) / 2, y: heartBase / 2) {
                        GooseText(gaps[index].reason.text, role: .axis, color: .textSecondary)
                    }
                }
            }
            if let lowest, !runs.isEmpty {
                GoosePlotLabel(x: area.x(.moment(lowest.at)), y: y(lowest.bpm, area, scale, floor) + GooseSpacing.s8, edge: .top) {
                    GooseText(words(lowest), role: .axis, color: .textPrimary)
                }
            }
            if runs.isEmpty {
                GoosePlotLabel(x: area.size.width / 2, y: heartBase / 2) {
                    GooseText((gaps.first?.reason ?? .notEnoughHeartRate).text, role: .axis)
                }
            }
            if stages.isEmpty {
                GoosePlotLabel(x: area.size.width / 2, y: (heartBase + area.y(0)) / 2) {
                    GooseText(GooseMissing.settling.text, role: .axis)
                }
            } else if form == .levels {
                ForEach(GooseNightStageKind.allCases, id: \.self) { kind in
                    GooseText(kind.text, role: .axis, color: .textSecondary)
                        .fixedSize()
                        .offset(x: GooseSpacing.pageMargin, y: levelTop(kind, area, heartBase) - CGFloat(GooseSpacing.s4 + line))
                }
            }
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(spoken)
    }

    private func y(_ bpm: Double, _ area: GoosePlotArea, _ scale: GooseHeartScale, _ floor: Double) -> CGFloat {
        area.y(floor + scale.share(bpm) * (1 - floor))
    }

    private func drawHeart(_ area: GoosePlotArea, scale: GooseHeartScale, floor: Double, in context: inout GraphicsContext) {
        let base = area.y(floor), white = theme.color(.textPrimary)
        if !runs.isEmpty {
            for gap in gaps where gap.reason == .notWorn {
                let from = area.x(.moment(max(gap.from, start))), until = area.x(.moment(min(gap.until, end)))
                drawGooseNotWorn(CGRect(x: from, y: 0, width: until - from, height: base), colour: theme.color(.textTertiary), in: &context)
            }
        }
        for run in runs {
            let points = run.map { CGPoint(x: area.x(.moment($0.at)), y: y($0.bpm, area, scale, floor)) }
            if points.count == 1 {
                context.fill(Path(ellipseIn: CGRect(x: points[0].x - 1, y: points[0].y - 1, width: 2, height: 2)), with: .color(white))
            } else {
                var path = Path()
                path.addLines(points)
                drawGlowingCurve(path, colour: white, baseY: base, in: &context)
            }
        }
        if let lowest, !runs.isEmpty {
            let x = area.x(.moment(lowest.at)), top = y(lowest.bpm, area, scale, floor)
            // Down through the stages, so the stage it fell in can be read.
            if !stages.isEmpty {
                var down = Path()
                down.move(to: CGPoint(x: x, y: top))
                down.addLine(to: CGPoint(x: x, y: area.y(0)))
                context.stroke(down, with: .color(theme.color(.line)), lineWidth: 1)
            }
            let dot = Path(ellipseIn: CGRect(x: x - 4, y: top - 4, width: 8, height: 8))
            context.fill(dot, with: .color(white))
            context.stroke(dot, with: .color(theme.color(plotGround)), lineWidth: 2)
        }
    }

    /// The frame keeps a little room at the top for itself, so the levels share what is really under the heart rate.
    private func levelTop(_ kind: GooseNightStageKind, _ area: GoosePlotArea, _ heartBase: CGFloat) -> CGFloat {
        let room = Double(area.y(0) - heartBase) - GooseSpacing.s16
        let step = min(pitch, room / Double(GooseNightStageKind.allCases.count))
        return heartBase + CGFloat(GooseSpacing.s16 + step * Double(kind.rawValue) + line + GooseSpacing.s4)
    }

    /// Both forms draw each stage from its start to its end, so both add up to the time in bed. The strip takes the gap between two
    /// from both of them.
    private func drawStages(_ area: GoosePlotArea, heartBase: CGFloat, in context: inout GraphicsContext) {
        guard !stages.isEmpty else { return }
        if form == .levels {
            for kind in GooseNightStageKind.allCases {
                let middle = levelTop(kind, area, heartBase) + Self.barHeight / 2
                context.fill(Path(CGRect(x: 0, y: middle - 0.5, width: area.size.width, height: 1)), with: .color(theme.color(.faintLine)))
            }
        }
        var previousEnd: CGFloat = -.infinity
        for stage in stages {
            let from = area.x(.moment(max(stage.from, start))), until = area.x(.moment(min(stage.until, end)))
            let rect: CGRect = switch form {
            case .strip:
                Self.piece(from: from, until: until, after: previousEnd, maxRight: area.size.width,
                           y: heartBase + GooseSpacing.s12, height: Self.stripHeight)
            case .levels: CGRect(x: from, y: levelTop(stage.kind, area, heartBase), width: until - from, height: Self.barHeight)
            }
            if form == .strip { previousEnd = rect.maxX }
            context.fill(Path(roundedRect: rect, cornerRadius: min(Self.corner, rect.width / 2)), with: .color(theme.color(stage.kind.role)))
        }
    }

    private static func piece(from: CGFloat, until: CGFloat, after previousEnd: CGFloat, maxRight: CGFloat,
                              y: CGFloat, height: CGFloat) -> CGRect {
        let width = max(least, until - from - 2 * offEachEnd)
        let idealX = (from + until - width) / 2
        let minX = previousEnd.isFinite ? previousEnd + 2 * offEachEnd : idealX
        let x = min(max(idealX, minX), max(minX, maxRight - width))
        return CGRect(x: x, y: y, width: width, height: height)
    }

    /// The pieces of the strip, 12 wide, one after the other and on in the next line.
    private var key: some View {
        GooseFlowLayout(spacing: GooseSpacing.s16, lineSpacing: GooseSpacing.s8) {
            if hasStageKey {
                ForEach(GooseNightStageKind.allCases, id: \.self) { kind in
                    HStack(spacing: GooseSpacing.s8) {
                        RoundedRectangle(cornerRadius: Self.corner).fill(theme.color(kind.role)).frame(width: 12, height: Self.stripHeight)
                        GooseText(kind.text, role: .detail)
                    }
                    // The plot says each stage with its length.
                    .accessibilityHidden(true)
                }
            }
            if hasHatching { GooseNotWornKey(role: .detail) }
        }
    }

    // MARK: - Words

    private static func bpm(_ number: Double) -> GooseReadoutPart {
        GooseFormatter.heartRate(bpm: number).parts.first ?? GooseReadoutPart(number: GooseFormatter.noValue)
    }

    /// `51 bpm at 02:43`
    private func words(_ beat: GooseBeat) -> String {
        "\(GooseFormatter.heartRate(bpm: beat.bpm).text) at \(GooseFormatter.time(beat.at, zone: zone))"
    }

    /// The two ends and the whole hours between them, five at most and in large text three.
    private var times: [GooseTick] {
        let most = line > 21 ? 1 : 3
        return ([start] + Self.hours(from: start, to: end, zone: zone, most: most) + [end]).map {
            GooseTick(at: .moment($0), label: GooseFormatter.time($0, zone: zone))
        }
    }

    /// Whole hours on the clock of `zone`, evenly apart, that keep clear of the times at both ends.
    static func hours(from start: Int64, to end: Int64, zone: PkZone, most: Int) -> [Int64] {
        let offset = Int64(zone.offsetSec(atEpoch: start)), clear = (end - start) * 18 / 100
        for step in [1, 2, 3, 4, 6, 12].map({ Int64($0 * 3_600) }) {
            let first = ((start + offset) / step + 1) * step - offset
            let inside = stride(from: first, to: end, by: Int(step)).filter { $0 >= start + clear && $0 <= end - clear }
            if inside.count <= most { return inside }
        }
        return []
    }

    private func reading(at position: GoosePlotPosition) -> GoosePlotReading? {
        guard case .moment(let moment) = position, !gaps.contains(where: { $0.from < moment && $0.until > moment }) else { return nil }
        guard let beat = runs.flatMap({ $0 }).min(by: { abs($0.at - moment) < abs($1.at - moment) }),
              abs(beat.at - moment) <= GooseNightLines.longestSilence / 2 else { return nil }
        var values: [(name: String, shown: GooseShown)] = [(name: "", shown: .value(GooseFormatter.heartRate(bpm: beat.bpm)))]
        if let stage = stages.first(where: { $0.from <= moment && $0.until > moment }) {
            values.append((name: "", shown: .value(GooseReadout(parts: [GooseReadoutPart(number: stage.kind.text)]))))
        }
        return GoosePlotReading(title: GooseFormatter.time(moment, zone: zone), values: values)
    }

    private var spoken: String {
        var said = [GooseFormatter.timeRange(start: start, end: end, zone: zone)]
        if runs.isEmpty {
            said.append((gaps.first?.reason ?? (stages.isEmpty ? .settling : .notEnoughHeartRate)).text)
        } else if let lowest {
            said.append(GooseReadout(parts: [GooseReadoutPart(number: words(lowest))]).spoken)
        }
        if stages.isEmpty {
            if !runs.isEmpty { said.append(GooseMissing.settling.text) }
        } else {
            let seconds = GooseNightStageKind.allCases.map { kind in
                stages.filter { $0.kind == kind }.reduce(0) { $0 + Int(min($1.until, end) - max($1.from, start)) }
            }
            said += zip(GooseNightStageKind.allCases, GooseFormatter.minutesOfWhole(seconds: seconds)).map { "\($0.text) \($1.spoken)" }
        }
        return said.joined(separator: ", ")
    }
}

/// The scale of a night's heart rate, in round numbers, with room under the lowest reading for its name.
struct GooseHeartScale {
    let low: Double
    let high: Double
    /// `low`, at the base of the curve, and two at most over it: 40, 50 and 60.
    let guides: [Double]

    init(_ bpm: [Double]) {
        let least = bpm.min() ?? 50, most = bpm.max() ?? 60, span = max(most - least, 10)
        let steps: [Double] = [10, 20, 50]
        func floor(_ step: Double) -> Double { max(0, ((least - span * 0.3) / step).rounded(.down) * step) }
        let high = most + span * 0.1
        let step = steps.first { (high - floor($0)) / $0 <= 4 } ?? 100
        low = floor(step)
        self.high = high
        let bottom = low
        guides = [0, 1, 2].map { bottom + $0 * step }.filter { $0 <= high }
    }

    func share(_ bpm: Double) -> Double { (bpm - low) / (high - low) }
}

/// What the hatching means. It stands with every plot that has any, because a short gap has no room for its words.
struct GooseNotWornKey: View {
    @Environment(\.gooseTheme) private var theme

    let role: GooseTypeRole

    var body: some View {
        HStack(spacing: GooseSpacing.s8) {
            Canvas { context, size in
                drawGooseNotWorn(CGRect(origin: .zero, size: size), colour: theme.color(.textTertiary), in: &context)
            }
            .frame(width: 16, height: 10)
            GooseText(GooseMissing.notWorn.text, role: role)
        }
    }
}

/// Fills a stretch in which the strap was not worn. `GooseNotWornKey` explains it.
func drawGooseNotWorn(_ rect: CGRect, colour: Color, in context: inout GraphicsContext) {
    guard rect.width > 0, rect.height > 0 else { return }
    context.fill(Path(rect), with: .color(colour.opacity(0.07)))
    var hatch = Path()
    for offset in stride(from: rect.minX - rect.height, to: rect.maxX, by: 6) {
        hatch.move(to: CGPoint(x: offset, y: rect.maxY))
        hatch.addLine(to: CGPoint(x: offset + rect.height, y: rect.minY))
    }
    context.drawLayer { layer in
        layer.clip(to: Path(rect))
        layer.stroke(hatch, with: .color(colour.opacity(0.4)), lineWidth: 1)
    }
}
