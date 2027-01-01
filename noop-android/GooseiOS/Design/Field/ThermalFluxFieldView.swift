import GooseAppState
import Observation
import SwiftUI

/// A cumulative energy curve: `(dayFraction, kcal)` points, as `ThermalFluxField` takes them.
struct FluxPoint: Equatable, Sendable {
    let fraction: Float
    let kcal: Float

    init(_ fraction: Float, _ kcal: Float) {
        self.fraction = fraction
        self.kcal = kcal
    }
}

/// The pure maths of `ThermalFluxField.kt` (lines 60-182), ported value for value.
enum ThermalFluxMath {
    static let minInterfaceY: Float = 0.12
    static let maxInterfaceY: Float = 0.88
    /// The plotted day runs 6 AM to 11 PM.
    static let axisStartHour = 6
    static let axisEndHour = 23
    static var axisHours: Int { axisEndHour - axisStartHour }

    /// `computeFluxInterfaceY`.
    static func interfaceY(intake: Float, burn: Float) -> Float {
        guard intake.isFinite, burn.isFinite else { return 0.5 }
        let total = max(intake, 0) + max(burn, 0)
        return total > 0 ? min(max(max(intake, 0) / total, minInterfaceY), maxInterfaceY) : 0.5
    }

    /// `computeEquilibriumRatio`: rounded in/out percentages summing to 100.
    static func equilibriumRatio(intake: Float, burn: Float) -> (inPct: Int, outPct: Int) {
        guard intake.isFinite, burn.isFinite else { return (50, 50) }
        let total = max(intake, 0) + max(burn, 0)
        guard total > 0 else { return (50, 50) }
        let inPct = min(max(Int((max(intake, 0) / total * 100 + 0.5).rounded(.down)), 0), 100)
        return (inPct, 100 - inPct)
    }

    /// `computeFluxScaleMaxKcal`: the axis ceiling, a whole step above the larger total.
    static func scaleMaxKcal(intake: Float, burn: Float) -> Int {
        let raw = max(intake.isFinite ? max(intake, 0) : 0, burn.isFinite ? max(burn, 0) : 0)
        if raw <= 0 { return 2000 }
        let step = raw <= 400 ? 100 : (raw <= 3000 ? 200 : 500)
        return max(Int((Double(raw) / Double(step)).rounded(.up)), 1) * step
    }

    /// `sanitizeCumulativeSeries`: finite, clamped, sorted, running-max, de-duplicated by x within 1e-4.
    static func sanitize(_ points: [FluxPoint]) -> [FluxPoint] {
        let sorted = points.compactMap { p -> FluxPoint? in
            guard p.fraction.isFinite, p.kcal.isFinite else { return nil }
            return FluxPoint(min(max(p.fraction, 0), 1), max(p.kcal, 0))
        }.enumerated().sorted { ($0.element.fraction, $0.offset) < ($1.element.fraction, $1.offset) }.map(\.element)
        var out: [FluxPoint] = []
        var runningMax: Float = 0
        for p in sorted {
            runningMax = max(runningMax, p.kcal)
            if let last = out.last, abs(last.fraction - p.fraction) < 1e-4 {
                out[out.count - 1] = FluxPoint(p.fraction, runningMax)
            } else {
                out.append(FluxPoint(p.fraction, runningMax))
            }
        }
        return out
    }

    /// `resolveFluxIntakeCurve`: starts at 0 kcal, ends at the day total.
    static func intakeCurve(total: Float, series: [FluxPoint]) -> [FluxPoint] {
        let safeTotal = total.isFinite ? max(total, 0) : 0
        let clean = sanitize(series)
        guard let first = clean.first else { return [] }
        var out: [FluxPoint] = []
        if first.fraction > 0 { out.append(FluxPoint(0, 0)) }
        out += clean
        let endKcal = max(out[out.count - 1].kcal, safeTotal)
        if out[out.count - 1].fraction < 1 { out.append(FluxPoint(1, endKcal)) }
        return out
    }

    /// `resolveFluxBurnCurve`: starts flat at its first value, no synthetic projection.
    static func burnCurve(series: [FluxPoint]) -> [FluxPoint] {
        let clean = sanitize(series)
        guard let first = clean.first else { return [] }
        return (first.fraction > 0 ? [FluxPoint(0, first.kcal)] : []) + clean
    }

    /// `evaluateFluxStepAt`: meals land as steps.
    static func stepAt(_ curve: [FluxPoint], _ fraction: Float) -> Float {
        guard let first = curve.first else { return 0 }
        let f = min(max(fraction, 0), 1)
        return curve.last { $0.fraction <= f + 1e-4 }?.kcal ?? first.kcal
    }

    /// `evaluateFluxLinearAt`: burn accrues continuously.
    static func linearAt(_ curve: [FluxPoint], _ fraction: Float) -> Float {
        guard let first = curve.first, let last = curve.last else { return 0 }
        let f = min(max(fraction, 0), 1)
        if f <= first.fraction { return first.kcal }
        if f >= last.fraction { return last.kcal }
        for i in 1..<curve.count where f <= curve[i].fraction {
            let a = curve[i - 1], b = curve[i]
            let alpha = min(max((f - a.fraction) / max(b.fraction - a.fraction, 1e-5), 0), 1)
            return a.kcal + (b.kcal - a.kcal) * alpha
        }
        return last.kcal
    }

    /// Seconds of day at a plot fraction (6 AM + fraction of 17 h).
    static func secondsOfDay(_ fraction: Float) -> Int {
        let total = axisStartHour * 3600 + Int((Double(fraction) * Double(axisHours) * 3600).rounded(.toNearestOrAwayFromZero))
        return min(max(total, 0), 86_399)
    }
}

/// Everything the flux instrument draws, resolved once per input change.
struct ThermalFluxModel: Equatable, Sendable {
    let intake: Float
    let burn: Float
    let intakeCurve: [FluxPoint]
    let burnCurve: [FluxPoint]
    let isProjectedBurn: Bool
    let nowFraction: Float?
    let scaleMax: Int

    init(intakeKcal: Float, burnKcal: Float, intakeSeries: [FluxPoint], burnSeries: [FluxPoint], isProjectedBurn: Bool,
         nowFraction: Float? = nil) {
        intake = intakeKcal.isFinite ? max(intakeKcal, 0) : 0
        burn = burnKcal.isFinite ? max(burnKcal, 0) : 0
        intakeCurve = ThermalFluxMath.intakeCurve(total: intake, series: intakeSeries)
        burnCurve = ThermalFluxMath.burnCurve(series: burnSeries)
        self.isProjectedBurn = isProjectedBurn
        self.nowFraction = nowFraction.map { min(max($0, 0), 1) }
        let peakIntake = max(intake, intakeCurve.map(\.kcal).max() ?? 0)
        let peakBurn = max(burn, burnCurve.map(\.kcal).max() ?? 0)
        scaleMax = ThermalFluxMath.scaleMaxKcal(intake: peakIntake, burn: peakBurn)
    }

    var hasIntakeCurve: Bool { intakeCurve.count >= 2 }
    var hasBurnCurve: Bool { burnCurve.count >= 2 }
    var hasTimeSeries: Bool { hasIntakeCurve || hasBurnCurve }

    func x(_ fraction: Float, width: Double) -> Double { Double(min(max(fraction, 0), 1)) * width }

    func y(_ kcal: Float, height: Double) -> Double {
        height * (1 - min(max(Double(kcal) / Double(max(scaleMax, 1)), 0), 1))
    }

    var restReadout: String {
        let i = GooseAccessibilityFormat.kcal(intake), b = GooseAccessibilityFormat.kcal(burn)
        switch (hasIntakeCurve, hasBurnCurve) {
        case (true, true): return "Eaten \(i) kcal · Burned \(b) kcal"
        case (true, false): return "Eaten \(i) · Burned \(b) · day total"
        case (false, true): return "Eaten \(i) day total · Burned \(b) kcal"
        case (false, false): return "Eaten \(i) · Burned \(b) · day totals"
        }
    }

    func scrubReadout(_ fraction: Float, locale: Locale = .autoupdatingCurrent) -> String {
        let clock = GooseAccessibilityFormat.clock(secondsOfDay: ThermalFluxMath.secondsOfDay(fraction), locale: locale)
        let eaten = GooseAccessibilityFormat.kcal(ThermalFluxMath.stepAt(intakeCurve, fraction))
        let burned = GooseAccessibilityFormat.kcal(ThermalFluxMath.linearAt(burnCurve, fraction))
        switch (hasIntakeCurve, hasBurnCurve) {
        case (true, true): return "\(clock) · Eaten \(eaten) · Burned \(burned) kcal"
        case (true, false): return "\(clock) · Eaten \(eaten) kcal · Burned \(GooseAccessibilityFormat.kcal(burn)) day total"
        default: return "\(clock) · Burned \(burned) kcal · Eaten \(GooseAccessibilityFormat.kcal(intake)) day total"
        }
    }

    var accessibilitySummary: String {
        let r = ThermalFluxMath.equilibriumRatio(intake: intake, burn: burn)
        return "Day energy balance \(r.inPct) percent eaten to \(r.outPct) percent burned. \(restReadout)"
    }
}

/// Scrub position of one flux plot; read only by the reticle layer and the readout line.
@Observable
@MainActor
final class FluxScrub {
    var fraction: Float?
}

/// `ThermalFluxField`: warm stepped intake vs cool strap-measured burn over 6 AM-11 PM, with tap/drag scrubbing.
struct ThermalFluxFieldView: View {
    let model: ThermalFluxModel

    @State private var scrub = FluxScrub()
    @State private var touch = FluxScrubTouch()
    /// The plot's width (the tick column sits to its right), so the hour labels land under their gridlines.
    @State private var plotWidth = 0.0
    @Environment(\.gooseTheme) private var theme

    init(intakeKcal: Float, burnKcal: Float, intakeSeries: [FluxPoint] = [], burnSeries: [FluxPoint] = [],
         isProjectedBurn: Bool = false, nowFraction: Float? = nil) {
        model = ThermalFluxModel(intakeKcal: intakeKcal, burnKcal: burnKcal, intakeSeries: intakeSeries,
                                 burnSeries: burnSeries, isProjectedBurn: isProjectedBurn, nowFraction: nowFraction)
    }

    var body: some View {
        VStack(alignment: .leading, spacing: GooseSpacing.s4) {
            HStack(spacing: GooseSpacing.s8) {
                HStack(spacing: GooseSpacing.s16) {
                    key(.signalFoodWarm, "Eaten")
                    key(.signalBurnCool, "Burned")
                }
                .accessibilityElement(children: .combine)
                .accessibilityLabel("Eaten and Burned series key")
                Spacer(minLength: GooseSpacing.s8)
                Text("kcal").gooseType(.coordinate, color: .contentSecondary)
            }
            if scrub.fraction != nil || !model.hasTimeSeries {
                FluxReadout(model: model, scrub: scrub)
            }
            HStack(alignment: .top, spacing: GooseSpacing.s8) {
                GeometryReader { geo in
                    ZStack {
                        FluxPlotLayer(model: model).equatable()
                        FluxReticleLayer(model: model, scrub: scrub)
                    }
                    .contentShape(Rectangle())
                    .gooseScrub(isEnabled: model.hasTimeSeries, onChanged: { scrubMoved(to: $0, width: geo.size.width) },
                                onEnded: { scrubEnded(cancelled: $0, width: geo.size.width) })
                }
                .onGeometryChange(for: Double.self, of: { $0.size.width }) { plotWidth = $0 }
                FluxTickColumn(scaleMax: model.scaleMax)
            }
            // A hair over the 148 pt floor: at a 1/3 pt origin the reported frame can round to 147.99998.
            .frame(minHeight: 150)
            .accessibilityElement(children: .ignore)
            .accessibilityLabel(model.accessibilitySummary)
            if model.hasTimeSeries {
                FluxHourLabels(plotWidth: plotWidth)
            }
        }
    }

    private func key(_ role: GooseColorRole, _ label: String) -> some View {
        HStack(spacing: GooseSpacing.s8) {
            Circle().fill(theme.color(role)).frame(width: 6, height: 6)
            Text(label).gooseType(.coordinate, color: .contentSecondary)
        }
    }

    private func scrubMoved(to location: CGPoint, width: Double) {
        if let dragged = touch.moved(to: location, width: width) { scrub.fraction = dragged }
    }

    private func scrubEnded(cancelled: Bool, width: Double) {
        scrub.fraction = touch.ended(cancelled: cancelled, width: width, current: scrub.fraction)
    }
}

/// `6 am`, `12 pm`, `6 pm`, `11 pm`, each centred under its gridline (fractions 0, 6/17, 12/17, 1 of the plot) and
/// slid inward only as far as the row's edges need (D55-R2 B6).
private struct FluxHourLabels: View {
    let plotWidth: Double
    @ScaledMetric(relativeTo: .caption) private var rowHeight = GooseTypeRole.coordinate.spec.lineHeight
    @Environment(\.gooseTheme) private var theme

    var body: some View {
        let color = theme.color(.contentSecondary)
        Canvas { context, size in
            let hours = Double(ThermalFluxMath.axisHours)
            for hour in [6, 12, 18, 23] {
                let text = context.resolve(Text(GooseAccessibilityFormat.hour(hour)).font(GooseFonts.font(.coordinate))
                    .foregroundStyle(color))
                let w = text.measure(in: size).width
                let gx = Double(hour - ThermalFluxMath.axisStartHour) / hours * plotWidth
                context.draw(text, at: CGPoint(x: min(max(gx, w / 2), size.width - w / 2), y: 0), anchor: .top)
            }
        }
        .frame(height: rowHeight)
        // Axis labels stop growing at xxxLarge, so at AX sizes they still fit between gridlines a narrow plot leaves.
        .dynamicTypeSize(...DynamicTypeSize.xxxLarge)
        .accessibilityHidden(true)
    }
}

/// One touch on the flux plot (ThermalFluxField.kt:428-449), pure so it can be pinned by tests (review-R6-04c N3): a
/// tap toggles a cursor (a tap within 4% of it clears it); a horizontal drag past `DragGesture`'s 10 pt scrubs; a
/// vertical stroke, or a touch the scroll view takes, leaves the cursor as it was.
struct FluxScrubTouch: Equatable {
    static let dragThreshold = 10.0
    static let clearFraction: Float = 0.04

    private(set) var start: CGPoint?
    private(set) var dragged = false

    /// The cursor fraction to show once the touch is a horizontal drag, else nil (still deciding, or vertical).
    mutating func moved(to location: CGPoint, width: Double) -> Float? {
        guard let start else {
            self.start = location
            return nil
        }
        let dx = location.x - start.x, dy = location.y - start.y
        if dragged || (hypot(dx, dy) >= Self.dragThreshold && abs(dx) > abs(dy)) {
            dragged = true
            return Self.fraction(location.x, width: width)
        }
        return nil
    }

    /// The cursor after the touch ends, given the one showing (`current`).
    mutating func ended(cancelled: Bool, width: Double, current: Float?) -> Float? {
        defer {
            start = nil
            dragged = false
        }
        guard !cancelled, let start, !dragged else { return current }
        let tapped = Self.fraction(start.x, width: width)
        if let current, abs(current - tapped) < Self.clearFraction { return nil }
        return tapped
    }

    static func fraction(_ x: Double, width: Double) -> Float { Float(min(max(x / max(width, 1), 0), 1)) }
}

private struct FluxReadout: View {
    let model: ThermalFluxModel
    let scrub: FluxScrub

    var body: some View {
        let scrubbing = model.hasTimeSeries ? scrub.fraction : nil
        // Wraps at accessibility sizes rather than cutting "1,417 k…" (D55 A10).
        Text(scrubbing.map { model.scrubReadout($0) } ?? model.restReadout)
            .gooseType(.axisTabular, color: scrubbing == nil ? .contentSecondary : .contentPrimary)
            .fixedSize(horizontal: false, vertical: true)
    }
}

/// Grid, fills, lines and day-total markers. Equatable on the model, so scrubbing never re-draws it.
private struct FluxPlotLayer: View, Equatable {
    let model: ThermalFluxModel

    @Environment(\.gooseTheme) private var theme
    @Environment(\.displayScale) private var displayScale

    nonisolated static func == (a: Self, b: Self) -> Bool { a.model == b.model }

    var body: some View {
        let warm = theme.color(.signalFoodWarm)
        let cool = theme.color(.signalBurnCool)
        let grid = theme.highContrast ? theme.color(.borderGraticule, opacity: 0.50) : theme.color(.borderGraticuleFaint)
        let fillAlpha = theme.highContrast ? 0.22 : 0.14
        let lineWidth = theme.highContrast ? 2.0 : 1.5
        Canvas { context, size in
            let w = max(size.width, 1), h = max(size.height, 1)
            let hairline = 1 / displayScale
            context.fill(Path(CGRect(origin: .zero, size: size)), with: .color(theme.color(.surfaceInstrument)))
            for gy in [h * 0.25, h * 0.50, h * 0.75, h] {
                context.stroke(line(0, gy, w, gy), with: .color(grid), lineWidth: hairline)
            }
            if model.hasTimeSeries {
                let hours = Double(ThermalFluxMath.axisHours)
                for fx in [0, 6 / hours, 12 / hours, 1] {
                    let gx = (fx * w * displayScale).rounded() / displayScale
                    context.stroke(line(gx, 0, gx, h), with: .color(grid), lineWidth: hairline)
                }
            }
            let gradientEnd = CGPoint(x: 0, y: h)
            func fill(_ path: Path, _ color: Color) {
                context.fill(path, with: .linearGradient(Gradient(colors: [color.opacity(fillAlpha), color.opacity(0)]),
                                                         startPoint: .zero, endPoint: gradientEnd))
            }
            let stroke = StrokeStyle(lineWidth: lineWidth, lineCap: .round)
            let observedIntake = intakePaths(w, h)
            if model.hasBurnCurve {
                let (linePath, fillPath) = burnPaths(w, h)
                fill(fillPath, cool)
                if model.hasIntakeCurve { fill(observedIntake.fill, warm) }
                context.stroke(linePath, with: .color(cool), style: stroke)
                if let projection = projectionPath(w, h) {
                    context.stroke(projection, with: .color(cool.opacity(0.65)),
                                   style: StrokeStyle(lineWidth: lineWidth, lineCap: .round, dash: [4, 4]))
                }
            } else {
                if model.hasIntakeCurve { fill(observedIntake.fill, warm) }
                totalMarker(&context, kcal: model.burn, color: cool, w: w, h: h, lineWidth: lineWidth)
            }
            if model.hasIntakeCurve {
                context.stroke(observedIntake.line, with: .color(warm), style: stroke)
                if let nf = model.nowFraction, nf < 0.995 {
                    let nx = (model.x(nf, width: w) * displayScale).rounded() / displayScale
                    context.stroke(
                        line(nx, 0, nx, h),
                        with: .color(theme.color(.lineNow, opacity: 0.45)),
                        style: StrokeStyle(lineWidth: hairline, dash: [3, 3])
                    )
                    let ey = model.y(ThermalFluxMath.stepAt(model.intakeCurve, nf), height: h)
                    context.fill(Path(ellipseIn: CGRect(x: nx - 2.8, y: ey - 2.8, width: 5.6, height: 5.6)), with: .color(warm))
                }
            } else {
                totalMarker(&context, kcal: model.intake, color: warm, w: w, h: h, lineWidth: lineWidth)
            }
        }
        .allowsHitTesting(false)
    }

    private func line(_ x0: Double, _ y0: Double, _ x1: Double, _ y1: Double) -> Path {
        var p = Path()
        p.move(to: CGPoint(x: x0, y: y0))
        p.addLine(to: CGPoint(x: x1, y: y1))
        return p
    }

    /// Stepped intake up to `nowFraction` (when present) so solid `Eaten` never projects into future unelapsed hours.
    private func intakePaths(_ w: Double, _ h: Double) -> (line: Path, fill: Path) {
        let limit = model.nowFraction ?? 1.0
        var clipped: [FluxPoint] = []
        for pt in model.intakeCurve where pt.fraction <= limit + 1e-4 {
            clipped.append(FluxPoint(min(pt.fraction, limit), pt.kcal))
        }
        let endKcal = ThermalFluxMath.stepAt(model.intakeCurve, limit)
        if clipped.isEmpty {
            clipped = [FluxPoint(0, 0), FluxPoint(limit, endKcal)]
        } else if let last = clipped.last, last.fraction < limit - 1e-4 {
            clipped.append(FluxPoint(limit, endKcal))
        }
        var line = Path(), fill = Path()
        let start = CGPoint(x: model.x(clipped[0].fraction, width: w), y: model.y(clipped[0].kcal, height: h))
        line.move(to: start)
        fill.move(to: CGPoint(x: start.x, y: h))
        fill.addLine(to: start)
        var prevY = start.y
        for p in clipped.dropFirst() {
            let x = model.x(p.fraction, width: w), y = model.y(p.kcal, height: h)
            for path in [CGPoint(x: x, y: prevY), CGPoint(x: x, y: y)] {
                line.addLine(to: path)
                fill.addLine(to: path)
            }
            prevY = y
        }
        fill.addLine(to: CGPoint(x: model.x(clipped[clipped.count - 1].fraction, width: w), y: h))
        fill.closeSubpath()
        return (line, fill)
    }

    private func burnPaths(_ w: Double, _ h: Double) -> (line: Path, fill: Path) {
        let c = model.burnCurve
        var line = Path(), fill = Path()
        let start = CGPoint(x: model.x(c[0].fraction, width: w), y: model.y(c[0].kcal, height: h))
        line.move(to: start)
        fill.move(to: CGPoint(x: start.x, y: h))
        fill.addLine(to: start)
        for p in c.dropFirst() {
            let pt = CGPoint(x: model.x(p.fraction, width: w), y: model.y(p.kcal, height: h))
            line.addLine(to: pt)
            fill.addLine(to: pt)
        }
        fill.addLine(to: CGPoint(x: model.x(c[c.count - 1].fraction, width: w), y: h))
        fill.closeSubpath()
        return (line, fill)
    }

    /// The dashed run from the last strap sample to the projected day total.
    private func projectionPath(_ w: Double, _ h: Double) -> Path? {
        guard model.isProjectedBurn, let last = model.burnCurve.last, last.fraction < 0.98, model.burn > last.kcal else { return nil }
        var p = Path()
        p.move(to: CGPoint(x: model.x(last.fraction, width: w), y: model.y(last.kcal, height: h)))
        p.addLine(to: CGPoint(x: w, y: model.y(model.burn, height: h)))
        return p
    }

    /// Totals-only: an honest right-edge day-total marker instead of a synthetic ramp.
    private func totalMarker(_ context: inout GraphicsContext, kcal: Float, color: Color, w: Double, h: Double, lineWidth: Double) {
        guard kcal > 0 else { return }
        let y = model.y(kcal, height: h)
        context.stroke(line(max(w - 10, 0), y, w, y), with: .color(color.opacity(0.72)),
                       style: StrokeStyle(lineWidth: lineWidth, lineCap: .round))
        let r = 3.5
        context.fill(Path(ellipseIn: CGRect(x: w - r, y: y - r, width: r * 2, height: r * 2)), with: .color(color))
    }
}

/// The scrub cursor: one 2-px hairline plus a dot on each curve. The only canvas a drag re-draws.
private struct FluxReticleLayer: View {
    let model: ThermalFluxModel
    let scrub: FluxScrub

    @Environment(\.gooseTheme) private var theme
    @Environment(\.displayScale) private var displayScale

    var body: some View {
        if model.hasTimeSeries, let f = scrub.fraction {
            let primary = theme.color(.contentPrimary, opacity: 0.75)
            let warm = theme.color(.signalFoodWarm), cool = theme.color(.signalBurnCool)
            Canvas { context, size in
                let w = max(size.width, 1), h = max(size.height, 1)
                let sx = (model.x(f, width: w) * displayScale).rounded() / displayScale
                var rule = Path()
                rule.move(to: CGPoint(x: sx, y: 0))
                rule.addLine(to: CGPoint(x: sx, y: h))
                context.stroke(rule, with: .color(primary), lineWidth: 2 / displayScale)
                let r = 3.5
                func dot(_ kcal: Float, _ color: Color) {
                    let y = model.y(kcal, height: h)
                    context.fill(Path(ellipseIn: CGRect(x: sx - r, y: y - r, width: r * 2, height: r * 2)), with: .color(color))
                }
                if model.hasBurnCurve { dot(ThermalFluxMath.linearAt(model.burnCurve, f), cool) }
                if model.hasIntakeCurve { dot(ThermalFluxMath.stepAt(model.intakeCurve, f), warm) }
            }
            .allowsHitTesting(false)
        }
    }
}

private struct FluxTickColumn: View {
    let scaleMax: Int

    var body: some View {
        VStack(alignment: .trailing) {
            Text(GooseAccessibilityFormat.groupedInt(scaleMax))
            Spacer(minLength: 0)
            Text(GooseAccessibilityFormat.groupedInt(scaleMax / 2))
            Spacer(minLength: 0)
            Text("0")
        }
        .gooseType(.axisTabular, color: .contentSecondary)
        .lineLimit(1)
        .fixedSize(horizontal: true, vertical: false)
        .accessibilityHidden(true)
    }
}
