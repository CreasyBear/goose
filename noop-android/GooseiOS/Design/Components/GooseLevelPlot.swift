import GooseAppState
import GooseBiohack
import SwiftUI

// Estimated levels over one day, and what every plot of a level shares: its points, its scale, and how a value is read. The
// twin of `GooseLevelPlot.kt`: same names, same parameters.

/// One estimated level. No level: the curve breaks.
struct GooseLevelPoint: Hashable, Sendable {
    let at: Int64
    let level: Double?
}

/// What a level is measured in. It writes a level by the row's rule, so a value under a finger matches the row: 0.0042 mg
/// reads `4.2 µg est.`
enum GooseLevelMeasure: Hashable, Sendable {
    case dose(DoseUnit)
    /// In g/dL.
    case bloodAlcohol

    func readout(_ level: Double) -> GooseReadout {
        switch self {
        case .dose(let unit): GooseFormatter.level(level, unit: unit)
        case .bloodAlcohol: GooseFormatter.bloodAlcohol(level)
        }
    }
}

/// One compound's level over a day.
struct GooseLevelCurve {
    let mark: GooseMark
    let name: String
    let measure: GooseLevelMeasure
    /// In order of time.
    let points: [GooseLevelPoint]
    /// The highest level of this compound, when it lies outside `points`. A curve is drawn as a share of its own peak.
    let peak: Double?

    init(mark: GooseMark, name: String, measure: GooseLevelMeasure, points: [GooseLevelPoint], peak: Double? = nil) {
        self.mark = mark
        self.name = name
        self.measure = measure
        self.points = points
        self.peak = peak
    }

    /// The level that stands at the top of the plot: its own peak, and never less than what is drawn.
    var top: Double { max(peak ?? 0, GooseLevelMath.highest(points)) }
}

enum GooseLevelMath {
    /// Under this share of the peak a level is on the base line, and no line is drawn along it.
    private static let floor = 0.005

    static func highest(_ points: [GooseLevelPoint]) -> Double {
        points.reduce(0) { highest, point in
            guard let level = point.level, level.isFinite else { return highest }
            return max(highest, level)
        }
    }

    /// The level at a moment, in a straight line between the two points around it. Nothing outside the points, and nothing
    /// when either of the two is missing.
    static func level(_ points: [GooseLevelPoint], at moment: Int64) -> Double? {
        let next = points.partitionIndex { $0.at >= moment }
        guard next < points.count else { return nil }
        func known(_ index: Int) -> Double? { points[index].level.flatMap { $0.isFinite ? $0 : nil } }
        guard points[next].at != moment else { return known(next) }
        guard next > 0, let before = known(next - 1), let after = known(next) else { return nil }
        let part = Double(moment - points[next - 1].at) / Double(points[next].at - points[next - 1].at)
        return before + (after - before) * part
    }

    /// `points` as shares of `top`. A stretch of zero is left out, but for the point a curve climbs from or falls to.
    static func shares(_ points: [GooseLevelPoint], top: Double) -> [GoosePlotPoint] {
        guard top > 0 else { return [] }
        let shares = points.map { point in point.level.flatMap { $0.isFinite ? max(0, $0) / top : nil } }
        func isUp(_ index: Int) -> Bool { shares.indices.contains(index) && (shares[index] ?? 0) > floor }
        return points.indices.map { index in
            let isDrawn = isUp(index) || isUp(index - 1) || isUp(index + 1)
            return GoosePlotPoint(at: .moment(points[index].at), share: isDrawn ? shares[index] : nil)
        }
    }

    /// Where a curve has its compound's mark: at now, or at its highest point on a past day. Nothing when nothing is left.
    static func marked(_ points: [GooseLevelPoint], now: Int64?) -> (at: Int64, level: Double)? {
        if let now {
            guard let level = Self.level(points, at: now), level > 0 else { return nil }
            return (now, level)
        }
        let top = highest(points)
        guard top > 0, let point = points.first(where: { $0.level == top }) else { return nil }
        return (point.at, top)
    }
}

/// The scale of a plot in a compound's own unit: one unit for all of it, the one its highest value takes. The points are
/// divided by the same factor. Used by `GooseForecast` and by any plot of one compound.
struct GooseLevelScale: Hashable, Sendable {
    /// `mg est.`
    let unitLabel: String
    /// The highest value, in the unit of the label.
    let top: Double
    /// One round value below the top. None on a plot of zeros.
    let guideValue: Double?
    let guideLabel: String?
    private let factor: Double

    init(highest: Double, measure: GooseLevelMeasure) {
        let highest = highest.isFinite ? max(0, highest) : 0
        let shown: GooseLevelMeasure
        switch measure {
        case .dose(let unit):
            let smaller = GooseFormatter.levelUnit(highest, unit: unit)
            factor = unit.toCanonicalFactor / smaller.toCanonicalFactor
            shown = .dose(smaller)
        case .bloodAlcohol:
            factor = 1
            shown = .bloodAlcohol
        }
        let top = highest * factor
        self.top = top
        unitLabel = shown.readout(top).parts.last?.unit ?? ""
        let round = Self.round(below: top)
        // The number alone: the unit label above the plot has the unit and the `est.` A value the formatter would write in
        // another unit gets no line.
        let label = round.map { shown.readout($0) }.flatMap { $0.parts.last }
        guideValue = label?.unit == unitLabel ? round : nil
        guideLabel = label?.unit == unitLabel ? label?.number : nil
    }

    /// The height of a level, from 0 to 1.
    func share(_ level: Double) -> Double { top > 0 ? level * factor / top : 0 }

    var guides: [GooseGuide] {
        guard let guideValue, let guideLabel, top > 0 else { return [] }
        return [GooseGuide(at: guideValue / top, label: guideLabel)]
    }

    /// The largest of 1, 2 and 5, times a power of ten, that is not above `top`.
    private static func round(below top: Double) -> Double? {
        guard top > 0 else { return nil }
        let power = pow(10, log10(top).rounded(.down))
        return [5, 2, 1].map { $0 * power }.first { $0 <= top }
    }
}

extension GooseMark {
    /// The colour of its curve. A compound that was never logged has none yet, and its forecast is white.
    func curveColour(_ theme: GooseSwiftUITheme) -> Color {
        switch self {
        case .place(let place): theme.color(.textTertiary, compoundSlot: place)
        case .noCurve: theme.color(.textTertiary)
        case .neverLogged: theme.color(.textPrimary)
        }
    }
}

/// A compound's mark on its curve, as in the lists: dot, square, ring or square ring. 8 across, with an edge in the colour of
/// the surface. Two compounds of one colour have rows under the plot, and the shape says which of them the curve is.
func drawGooseMark(_ mark: GooseMark, at point: CGPoint, colour: Color, edge: Color, in context: inout GraphicsContext) {
    guard point.x.isFinite, point.y.isFinite else { return }
    var form = 0
    if case .place(let place) = mark { form = (((place / 4) % 4) + 4) % 4 }
    func fill(_ across: CGFloat, _ paint: Color) {
        let box = CGRect(x: point.x - across / 2, y: point.y - across / 2, width: across, height: across)
        context.fill(form % 2 == 0 ? Path(ellipseIn: box) : Path(box), with: .color(paint))
    }
    fill(10, edge)
    fill(8, colour)
    if form >= 2 { fill(4, edge) }
}

/// A curve of levels: full strength up to `splitX`, half after it. Nothing to split on a past day.
func drawGooseLevels(_ line: Path, colour: Color, splitX: CGFloat?, area: GoosePlotArea, in context: inout GraphicsContext) {
    let baseY = area.y(0)
    guard let splitX else {
        drawGlowingCurve(line, colour: colour, baseY: baseY, in: &context)
        return
    }
    var past = context
    past.clip(to: Path(CGRect(x: 0, y: 0, width: max(0, splitX), height: area.size.height)))
    drawGlowingCurve(line, colour: colour, baseY: baseY, in: &past)
    var after = context
    after.clip(to: Path(CGRect(x: splitX, y: 0, width: max(0, area.size.width - splitX), height: area.size.height)))
    drawGlowingCurve(line, colour: colour, strength: 0.5, baseY: baseY, in: &after)
}

/// The levels of several compounds over one day, each as a share of its own peak, or one compound in its own unit. It draws what
/// it is given and chooses nothing. Which compounds one plot draws, and in what order, is the core's rule alone: `GooseLevelChoice`.
///
/// - `curves`: the choice's `drawn`, in its order. The first is drawn on top and read out first.
/// - `others`: the names of the choice's `notDrawn`, in its order. They stand under the plot.
/// - `start`, `end`: 04:00 and the next 04:00. On Sleep planner from 6 hours before bed to 9 hours after it.
/// - `now`: the present moment, on every day. Outside the plot it has no beam. A plot that lies ahead of it, such as tonight's
///   seen at noon, is dim from its left edge. On a past day nothing is dim.
/// - `height`: 138 on Today, 226 in Journal.
/// - `emptyReason`: what stands in the middle when there is no curve.
/// - `loadingText`: while it loads, these words in the middle in place of the bar. See `GooseChartFrame`.
/// - `ownUnit`: the user chose one compound, or has only one on board. With exactly one curve the plot is in that compound's
///   unit, `mg est.`, and its grid values are amounts. The page then gives no `others`.
struct GooseLevelPlot: View {
    static let unit = "% of peak, est."

    let curves: [GooseLevelCurve]
    let others: [String]
    let start: Int64
    let end: Int64
    let zone: PkZone
    /// The now that has a beam.
    let now: Int64?
    private let present: Int64?
    let bed: Int64?
    let marksBed: Bool
    let height: CGFloat
    let emptyReason: GooseMissing
    let loading: Bool
    let loadingText: String?
    let ownUnit: Bool

    init(curves: [GooseLevelCurve], others: [String] = [], start: Int64, end: Int64, zone: PkZone, now: Int64? = nil,
         bed: Int64? = nil, height: CGFloat, emptyReason: GooseMissing = .notLogged, loading: Bool = false,
         loadingText: String? = nil, ownUnit: Bool = false, marksBed: Bool = false) {
        self.curves = curves
        self.others = others
        self.start = start
        self.end = end
        self.zone = zone
        let axis = GooseChartAxis.clock(start: start, end: end, zone: zone)
        self.now = axis.onPlot(now)
        present = now
        self.bed = bed
        self.marksBed = marksBed
        self.height = height
        self.emptyReason = emptyReason
        self.loading = loading
        self.loadingText = loadingText
        self.ownUnit = ownUnit
    }

    var body: some View {
        let axis = GooseChartAxis.clock(start: start, end: end, zone: zone)
        // The curve runs from 0 to its own top either way, so only the words of the scale change.
        let scale = ownUnit && curves.count == 1 ? GooseLevelScale(highest: curves[0].top, measure: curves[0].measure) : nil
        VStack(alignment: .leading, spacing: GooseSpacing.s12) {
            GooseChartFrame(unit: scale?.unitLabel ?? Self.unit, height: height, axis: axis,
                            guides: scale?.guides ?? [GooseGuide(at: 1, label: "100"), GooseGuide(at: 0.5, label: "50")],
                            ticks: axis.ticks(),
                            beams: [now.map { GooseBeam.now($0) }, bed.map { GooseBeam.bed($0, zone: zone) }].compactMap { $0 },
                            read: { Self.read(curves, at: $0, zone: zone) },
                            emptyReason: curves.isEmpty && !loading ? emptyReason : nil, loading: loading,
                            loadingText: loadingText) { area in
                GooseLevelCurves(curves: curves, now: present, area: area, bed: marksBed && !loading ? bed : nil)
            }
            if !others.isEmpty, !loading {
                GooseText(GooseFormatter.notInPlot(others), role: .detail)
                    .padding(.horizontal, GooseSpacing.pageMargin)
            }
        }
    }

    /// Every compound with a level at that moment, whole: its number, its unit and its `est.`
    static func read(_ curves: [GooseLevelCurve], at position: GoosePlotPosition, zone: PkZone) -> GoosePlotReading? {
        guard case .moment(let moment) = position else { return nil }
        let values = curves.compactMap { curve -> (name: String, shown: GooseShown)? in
            guard let level = GooseLevelMath.level(curve.points, at: moment), level > 0 else { return nil }
            return (name: curve.name, shown: .value(curve.measure.readout(level)))
        }
        return values.isEmpty ? nil : GoosePlotReading(title: GooseFormatter.time(moment, zone: zone), values: values)
    }
}

/// The curves of a level plot or a lane, each with its compound's mark where it meets the now beam, or at its highest point on
/// a past day, and 8 inside the plot at least. One that lies ahead has neither yet. The first curve is drawn last, so none covers it.
struct GooseLevelCurves: View {
    @Environment(\.gooseTheme) private var theme
    @Environment(\.goosePlotGround) private var ground

    let curves: [GooseLevelCurve]
    /// The present moment, also when it is not on the plot.
    let now: Int64?
    let area: GoosePlotArea
    var bed: Int64? = nil

    var body: some View {
        let aheadX = area.aheadX(of: now), nowOnPlot = area.onPlot(now)
        Canvas { context, _ in
            for curve in curves.reversed() {
                let shares = GooseLevelMath.shares(curve.points, top: curve.top)
                let colour = curve.mark.curveColour(theme)
                drawGooseLevels(area.line(shares), colour: colour, splitX: aheadX, area: area, in: &context)
                // Sample the visible shares so a gap or a suppressed baseline cannot acquire a dot.
                if let bed = area.onPlot(bed), bed != nowOnPlot {
                    let drawn = zip(curve.points, shares).map { GooseLevelPoint(at: $0.0.at, level: $0.1.share) }
                    if let share = GooseLevelMath.level(drawn, at: bed), share.isFinite, share > 0 {
                        drawGooseMark(curve.mark, at: CGPoint(x: area.x(.moment(bed)), y: area.y(share)),
                                      colour: colour, edge: theme.color(ground), in: &context)
                    }
                }
            }
            // On the beam where there is one. Without a beam the plot is over, or it lies ahead and there is nothing to mark yet.
            for curve in curves.reversed() where nowOnPlot != nil || aheadX == nil {
                guard let marked = GooseLevelMath.marked(curve.points, now: nowOnPlot) else { continue }
                let place = area.markPlace(marked.at)
                let level = GooseLevelMath.level(curve.points, at: place.at) ?? marked.level
                drawGooseMark(curve.mark, at: CGPoint(x: place.x, y: area.y(level / curve.top)),
                              colour: curve.mark.curveColour(theme), edge: theme.color(ground), in: &context)
            }
        }
        .accessibilityHidden(true)
    }
}
