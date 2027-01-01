import GooseAppState
import GooseBiohack
import SwiftUI

/// The level before a dose, with it, and without it: the preview on the Log sheet. The twin of `GooseForecast.kt`: same name,
/// same parameters.
///
/// - `with`, `without`: the level with the dose about to be saved, and without it. No `with`: the compound has no model, and
///   one sentence stands here in place of the plot. Saving still works.
/// - `low`, `high`: the model's own spread, at the same moments as each other. Without both there is no band. Never a share
///   of the level.
/// - `now`: the present moment. Outside `start` to `end` it has no beam and no dot.
/// - `byDay`: a weekly compound. Dates stand in place of times, and there is no bedtime.
/// - `line`: `Range at bed 106 to 190 mg est. This dose adds 95 mg est.`, whole, from the formatter, with the numbers of these
///   same points.
struct GooseForecast: View {
    static let noCurve = "There is no curve for this compound."

    @Environment(\.gooseTheme) private var theme

    let mark: GooseMark
    let measure: GooseLevelMeasure
    let without: [GooseLevelPoint]
    let with: [GooseLevelPoint]?
    let low: [GooseLevelPoint]?
    let high: [GooseLevelPoint]?
    let start: Int64
    let end: Int64
    let zone: PkZone
    /// The now that has a beam.
    let now: Int64?
    private let present: Int64?
    let bed: Int64?
    let byDay: Bool
    let line: String?
    let height: CGFloat

    init(mark: GooseMark, measure: GooseLevelMeasure, without: [GooseLevelPoint], with: [GooseLevelPoint]?,
         low: [GooseLevelPoint]? = nil, high: [GooseLevelPoint]? = nil, start: Int64, end: Int64, zone: PkZone, now: Int64?,
         bed: Int64? = nil, byDay: Bool = false, line: String? = nil, height: CGFloat = 136) {
        self.mark = mark
        self.measure = measure
        self.without = without
        self.with = with
        self.low = low
        self.high = high
        self.start = start
        self.end = end
        self.zone = zone
        let axis = GooseChartAxis.clock(start: start, end: end, zone: zone)
        self.now = axis.onPlot(now)
        present = now
        self.bed = byDay ? nil : bed.flatMap { axis.holds(.bed($0, zone: zone)) ? $0 : nil }
        self.byDay = byDay
        self.line = line
        self.height = height
    }

    var body: some View {
        if let with {
            let axis = GooseChartAxis.clock(start: start, end: end, zone: zone)
            let highest = [with, without, high ?? []].map(GooseLevelMath.highest).max() ?? 0
            let scale = GooseLevelScale(highest: highest, measure: measure)
            VStack(alignment: .leading, spacing: GooseSpacing.s12) {
                GooseChartFrame(unit: scale.unitLabel, height: height, axis: axis, guides: scale.guides,
                                ticks: axis.ticks(byDay: byDay),
                                beams: [now.map { GooseBeam.now($0) }, bed.map { GooseBeam.bed($0, zone: zone) }].compactMap { $0 },
                                read: { read(with, at: $0) }) { area in
                    Canvas { context, _ in draw(with, scale: scale, area: area, in: &context) }.accessibilityHidden(true)
                }
                if let line {
                    GooseText(line, role: .body).padding(.horizontal, GooseSpacing.pageMargin)
                }
            }
            .environment(\.goosePlotGround, .sheet)
        } else {
            GooseText(Self.noCurve, role: .body).padding(.horizontal, GooseSpacing.pageMargin)
        }
    }

    /// The level with the dose, by the row's rule and not the axis: 0.0042 mg reads `4.2 µg est.`
    private func read(_ with: [GooseLevelPoint], at position: GoosePlotPosition) -> GoosePlotReading? {
        guard case .moment(let moment) = position, let level = GooseLevelMath.level(with, at: moment) else { return nil }
        let title = byDay ? GooseFormatter.axisDate(PkLocalDate(epochSec: moment, zone: zone)) : GooseFormatter.time(moment, zone: zone)
        return GoosePlotReading(title: title, values: [(name: "", shown: .value(measure.readout(level)))])
    }

    private func draw(_ with: [GooseLevelPoint], scale: GooseLevelScale, area: GoosePlotArea, in context: inout GraphicsContext) {
        guard scale.top > 0 else { return }
        let colour = mark.curveColour(theme), grey = theme.color(.textSecondary), edge = theme.color(.sheet)
        // The scale's own factor, on the points as they come: both are shares of one top.
        let top = GooseLevelMath.highest(with + without + (high ?? []))
        if let low, let high {
            context.fill(GooseForecastShape.band(low: low, high: high, scale: scale, area: area), with: .color(colour.opacity(0.18)))
        }
        context.stroke(area.line(GooseLevelMath.shares(GooseForecastShape.apart(without, from: with, top: top), top: top)),
                       with: .color(grey), style: StrokeStyle(lineWidth: 1.5, lineCap: .round, lineJoin: .round, dash: [4, 4]))
        drawGooseLevels(area.line(GooseLevelMath.shares(with, top: top)), colour: colour,
                        splitX: area.aheadX(of: present), area: area, in: &context)
        func dot(_ points: [GooseLevelPoint], _ moment: Int64, _ colour: Color) {
            guard let level = GooseLevelMath.level(points, at: moment), level > 0 else { return }
            drawGooseDot(at: CGPoint(x: area.x(.moment(moment)), y: area.y(scale.share(level))), colour: colour, edge: edge,
                         in: &context)
        }
        if let now = area.onPlot(present) { dot(with, now, colour) }
        if let bed {
            dot(without, bed, grey)
            dot(with, bed, colour)
        }
    }
}

/// The two shapes only a forecast has.
enum GooseForecastShape {
    /// `without` where it is not the same as `with`: before the dose there is one line, not two on top of each other.
    static func apart(_ without: [GooseLevelPoint], from with: [GooseLevelPoint], top: Double) -> [GooseLevelPoint] {
        let differs = without.map { point -> Bool in
            guard let level = point.level, let other = GooseLevelMath.level(with, at: point.at) else { return point.level != nil }
            return abs(other - level) > top * 0.002
        }
        func isApart(_ index: Int) -> Bool { differs.indices.contains(index) && differs[index] }
        return without.indices.map { index in
            let isDrawn = isApart(index) || isApart(index - 1) || isApart(index + 1)
            return GooseLevelPoint(at: without[index].at, level: isDrawn ? without[index].level : nil)
        }
    }

    /// The room between the model's low and high. It breaks where either is missing.
    static func band(low: [GooseLevelPoint], high: [GooseLevelPoint], scale: GooseLevelScale, area: GoosePlotArea) -> Path {
        var path = Path()
        var above: [CGPoint] = []
        var below: [CGPoint] = []
        func end() {
            if above.count > 1 {
                path.addLines(above + below.reversed())
                path.closeSubpath()
            }
            above = []
            below = []
        }
        for (from, to) in zip(low, high) {
            guard from.at == to.at, let lowest = from.level, let highest = to.level, lowest.isFinite, highest.isFinite else {
                end()
                continue
            }
            let x = area.x(.moment(from.at))
            above.append(CGPoint(x: x, y: area.y(scale.share(max(0, highest)))))
            below.append(CGPoint(x: x, y: area.y(scale.share(max(0, lowest)))))
        }
        end()
        return path
    }
}
