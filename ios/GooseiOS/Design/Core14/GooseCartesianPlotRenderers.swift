import GooseAppState
import SwiftUI

/// Everything one lane needs to paint itself: its pre-computed series, the prepared trace and its projection.
struct CartesianLaneRender {
    let model: PlotSpec
    let trace: CorePlotTrace
    let projection: CartesianProjection
    let style: CompositePlotSpec.Style
    let theme: GooseSwiftUITheme
    let displayScale: CGFloat
    let focusedSeriesId: String?

    init(model: PlotSpec, trace: CorePlotTrace, projection: CartesianProjection, style: CompositePlotSpec.Style,
         theme: GooseSwiftUITheme, displayScale: CGFloat, focusedSeriesId: String? = nil) {
        self.model = model
        self.trace = trace
        self.projection = projection
        self.style = style
        self.theme = theme
        self.displayScale = displayScale
        self.focusedSeriesId = focusedSeriesId
    }

    var hair: CGFloat { 1 / max(1, displayScale) }
    var effectiveFocusedId: String? { focusedSeriesId ?? model.focusedSeriesId }

    func isSeriesFocused(_ index: Int) -> Bool {
        guard let focused = effectiveFocusedId else { return true }
        return model.lanes[index].seriesId == focused
    }

    var hasFocusedSeries: Bool {
        effectiveFocusedId.map { id in model.lanes.contains { $0.seriesId == id } } ?? true
    }

    var shouldDrawPhaseBands: Bool {
        guard !model.phaseBands.isEmpty else { return false }
        if let focused = effectiveFocusedId { return model.lanes.contains { $0.seriesId == focused } }
        return model.lanes.filter { !$0.comparison }.count <= 1
    }

    var focusedSeriesTint: GooseSeriesTint? {
        if let focused = effectiveFocusedId, let match = model.lanes.first(where: { $0.seriesId == focused }) {
            return match.tint
        }
        return model.lanes.first(where: { !$0.comparison })?.tint ?? model.lanes.first?.tint
    }

    /// Series `index`'s colour: its compound palette slot when it has one (12 distinct compounds), else its role.
    func color(_ index: Int, opacity: Double = 1) -> Color {
        let series = model.lanes[index]
        let alpha = isSeriesFocused(index) ? opacity : opacity * GooseMotionTokens.focusPeerAlpha
        return theme.color(series.signal, compoundSlot: series.compoundSlot, opacity: alpha)
    }
}

/// Canvas renderers for Cartesian `(x, y)` marks. No angles, no arc sweeps, no PK or baseline maths: they draw
/// exactly the values Swift Core supplied, and draw a hatch, never a line, where a value is missing.
enum GooseCartesianPlotRenderers {
    static func draw(_ lane: CartesianLaneRender, in context: GraphicsContext) {
        var context = context
        context.clip(to: Path(lane.projection.rect.insetBy(dx: 0, dy: -2)))
        grid(lane, context)
        phaseBands(lane, context)
        quartiles(lane, context)
        envelopes(lane, context)
        rawSamples(lane, context)
        switch lane.model.mode {
        case .stackedBars, .distribution: bars(lane, context, stacked: lane.model.mode == .stackedBars)
        case .stage: stageBlocks(lane, context)
        case .scatter: scatter(lane, context)
        case .line, .circular24h:
            if lane.style == .pkEnvelope { pkEnvelope(lane, context) }
            line(lane, context)
            endpoints(lane, context)
        }
        gapHatch(lane, context)
    }

    static func grid(_ lane: CartesianLaneRender, _ context: GraphicsContext) {
        let rect = lane.projection.rect
        var path = Path()
        for index in 0...4 {
            let y = (floor((rect.minY + CGFloat(index) * rect.height / 4) * lane.displayScale) + 0.5) / lane.displayScale
            path.move(to: CGPoint(x: rect.minX, y: y))
            path.addLine(to: CGPoint(x: rect.maxX, y: y))
        }
        context.stroke(path, with: .color(lane.theme.color(.coreDivider)), lineWidth: lane.hair)
    }

    static func quartiles(_ lane: CartesianLaneRender, _ context: GraphicsContext) {
        guard let band = lane.model.quartiles, band.lowerBound.isFinite, band.upperBound.isFinite else { return }
        let p = lane.projection
        let rect = CGRect(x: p.rect.minX, y: p.y(band.upperBound), width: p.rect.width,
                          height: p.y(band.lowerBound) - p.y(band.upperBound))
        let first = lane.model.lanes.first
        context.fill(Path(rect), with: .color(lane.theme.color(first?.signal ?? .coreMark, compoundSlot: first?.compoundSlot,
                                                               opacity: 0.12)))
    }

    /// Envelope bands (IQR, PK concentration range): a soft area between low and high, split at every gap.
    static func envelopes(_ lane: CartesianLaneRender, _ context: GraphicsContext) {
        if lane.hasFocusedSeries {
            for band in lane.trace.bands { fillBand(band, lane, context, compoundSlot: band.compoundSlot) }
        }
        for (index, series) in lane.model.lanes.enumerated() where lane.isSeriesFocused(index) {
            guard let envelope = series.envelope else { continue }
            let prepared = CorePlotTrace.prepareBand(envelope, domain: lane.model.domain, gaps: lane.trace.gaps)
            fillBand(prepared, lane, context, compoundSlot: series.compoundSlot)
        }
    }

    private static func fillBand(_ band: CorePlotTrace.PreparedBand, _ lane: CartesianLaneRender,
                                 _ context: GraphicsContext, compoundSlot: Int? = nil) {
        let p = lane.projection
        let fill = lane.theme.color(band.signal, compoundSlot: compoundSlot, opacity: band.alpha)
        for segment in band.segments {
            guard let first = segment.points.first else { continue }
            if segment.points.count == 1 {
                let top = min(p.y(first.high), p.y(first.low))
                context.fill(Path(CGRect(x: p.x(first.epochMs) - 0.5, y: top, width: 1,
                                         height: max(lane.hair, abs(p.y(first.low) - p.y(first.high))))), with: .color(fill))
                continue
            }
            var area = Path()
            area.move(to: CGPoint(x: p.x(first.epochMs), y: p.y(first.high)))
            for point in segment.points.dropFirst() { area.addLine(to: CGPoint(x: p.x(point.epochMs), y: p.y(point.high))) }
            for point in segment.points.reversed() { area.addLine(to: CGPoint(x: p.x(point.epochMs), y: p.y(point.low))) }
            area.closeSubpath()
            context.fill(area, with: .color(fill))
        }
    }

    /// Connected runs of one series: finite, same source and unit, never across a gap or a missing sample.
    static func runs(_ lane: CartesianLaneRender, _ series: [PlotSpec.Sample]) -> [[PlotSpec.Sample]] {
        var runs: [[PlotSpec.Sample]] = []
        for range in GooseCartesianPlotLayout.gapSplitRanges(series) {
            for sample in series[range] where !lane.trace.isOffWrist(sample.utcMs) {
                if let last = runs.last?.last, lane.trace.canConnect(last, sample) {
                    runs[runs.count - 1].append(sample)
                } else {
                    runs.append([sample])
                }
            }
            runs.append([])
        }
        return runs.filter { !$0.isEmpty }
    }

    static func line(_ lane: CartesianLaneRender, _ context: GraphicsContext) {
        let p = lane.projection
        for (index, series) in lane.trace.lanes.enumerated() {
            let spec = lane.model.lanes[index]
            var path = Path()
            for run in runs(lane, series) {
                path.move(to: CGPoint(x: p.x(run[0].utcMs), y: p.y(run[0].value ?? 0)))
                for sample in run.dropFirst() { path.addLine(to: CGPoint(x: p.x(sample.utcMs), y: p.y(sample.value ?? 0))) }
            }
            context.stroke(path, with: .color(lane.color(index)),
                           style: StrokeStyle(lineWidth: 1.6, lineCap: .round, lineJoin: .round,
                                              dash: spec.comparison ? [4, 4] : []))
        }
    }

    /// PK envelope: a smooth vertical wash from the curve down to the lane floor under a crisp stroke.
    static func pkEnvelope(_ lane: CartesianLaneRender, _ context: GraphicsContext) {
        let p = lane.projection
        for (index, series) in lane.trace.lanes.enumerated()
        where !lane.model.lanes[index].comparison && lane.isSeriesFocused(index) {
            for run in runs(lane, series) where run.count > 1 {
                var area = Path()
                area.move(to: CGPoint(x: p.x(run[0].utcMs), y: p.rect.maxY))
                for sample in run { area.addLine(to: CGPoint(x: p.x(sample.utcMs), y: p.y(sample.value ?? 0))) }
                area.addLine(to: CGPoint(x: p.x(run[run.count - 1].utcMs), y: p.rect.maxY))
                area.closeSubpath()
                context.fill(area, with: .linearGradient(
                    Gradient(colors: [lane.color(index, opacity: 0.32), lane.color(index, opacity: 0.03)]),
                    startPoint: CGPoint(x: 0, y: p.rect.minY), endPoint: CGPoint(x: 0, y: p.rect.maxY)))
            }
        }
    }

    /// Sleep stages as full-row rounded blocks, one row per stage level, each block lasting until the next sample.
    static func stageBlocks(_ lane: CartesianLaneRender, _ context: GraphicsContext) {
        let p = lane.projection
        let levels = max(1, (p.yBounds.upperBound - p.yBounds.lowerBound).rounded() + 1)
        let row = p.rect.height / levels
        for (index, series) in lane.trace.lanes.enumerated() {
            let color = lane.color(index)
            for run in runs(lane, series) {
                // Consecutive samples at one level are one stage episode: one block, not a chain of slivers.
                var spans: [(Int64, Int64, Double)] = []
                for (from, to) in zip(run, run.dropFirst()) {
                    guard let value = from.value else { continue }
                    if let last = spans.last, last.2 == value, last.1 == from.utcMs {
                        spans[spans.count - 1].1 = to.utcMs
                    } else {
                        spans.append((from.utcMs, to.utcMs, value))
                    }
                }
                for (start, end, value) in spans {
                    let level = (value - p.yBounds.lowerBound).rounded()
                    let left = p.x(start), right = p.x(end)
                    guard right > left else { continue }
                    let block = CGRect(x: left, y: p.rect.maxY - (level + 1) * row + 0.75,
                                       width: max(lane.hair, right - left - 0.5), height: max(lane.hair, row - 1.5))
                    let corner = min(3, block.height / 3, block.width / 2)
                    context.fill(Path(roundedRect: block, cornerRadius: corner, style: .continuous), with: .color(color))
                }
            }
        }
    }

    static func bars(_ lane: CartesianLaneRender, _ context: GraphicsContext, stacked: Bool) {
        for (index, rects) in barRects(lane, stacked: stacked).enumerated() {
            var path = Path()
            for rect in rects { path.addRect(rect) }
            context.fill(path, with: .color(lane.color(index)))
        }
    }

    /// Each series' bar rectangles. A bar is as wide as its series has samples in the domain allows. A missing value
    /// draws no bar (the hatch shows the hole) and a value of exactly zero draws none either, so a stack never grows
    /// a hairline for a series that is not there; both keep their slot, so the neighbours keep their width.
    static func barRects(_ lane: CartesianLaneRender, stacked: Bool) -> [[CGRect]] {
        let p = lane.projection
        var positive: [Int64: Double] = [:], negative: [Int64: Double] = [:]
        return lane.trace.lanes.map { series in
            let inDomain = series.filter { lane.model.domain.contains($0.utcMs) }
            let width = max(1, p.rect.width / CGFloat(max(1, inDomain.count)) * 0.72)
            var rects: [CGRect] = []
            for sample in inDomain {
                guard let value = sample.value, value.isFinite, value != 0,
                      !lane.trace.isOffWrist(sample.utcMs) else { continue }
                let base = stacked ? (value >= 0 ? positive[sample.utcMs, default: 0] : negative[sample.utcMs, default: 0]) : 0
                let top = base + value
                let x = p.x(sample.utcMs)
                rects.append(CGRect(x: x - width / 2, y: min(p.y(top), p.y(base)), width: width,
                                    height: max(lane.hair, abs(p.y(top) - p.y(base)))))
                if stacked {
                    if value >= 0 { positive[sample.utcMs] = top } else { negative[sample.utcMs] = top }
                }
            }
            return rects
        }
    }

    static func endpoints(_ lane: CartesianLaneRender, _ context: GraphicsContext) {
        let p = lane.projection
        for (index, series) in lane.trace.lanes.enumerated()
        where lane.model.lanes[index].showsEndpoint && lane.isSeriesFocused(index) {
            guard let sample = series.last(where: {
                lane.model.domain.contains($0.utcMs) && !lane.trace.isOffWrist($0.utcMs) && $0.value?.isFinite == true
            }), let value = sample.value else { continue }
            let x = min(p.rect.maxX - 4, max(p.rect.minX + 4, p.x(sample.utcMs)))
            let marker = Path(ellipseIn: CGRect(x: x - 3, y: p.y(value) - 3, width: 6, height: 6))
            context.fill(marker, with: .color(lane.theme.instrument))
            context.stroke(marker, with: .color(lane.color(index)), lineWidth: 1.4)
        }
    }

    /// Off-wrist spans and missing values get an honest diagonal hatch across the lane: a visible hole, no line.
    static func gapHatch(_ lane: CartesianLaneRender, _ context: GraphicsContext) {
        let p = lane.projection
        let rect = p.rect
        for gap in hatchSpans(lane.model, lane.trace) {
            let left = max(rect.minX, p.x(gap.lowerBound)), right = min(rect.maxX, p.x(gap.upperBound))
            guard right > left else { continue }
            drawDiagonalHatch(in: CGRect(x: left, y: rect.minY, width: right - left, height: rect.height),
                              context: context, color: lane.theme.color(.coreMark), lineWidth: lane.hair)
        }
    }

    /// The instants `gapHatch` hatches across a lane's value rect: every gap and off-wrist span, plus every missing run
    /// between two finite samples (a stage lane's blocks show their own holes).
    static func hatchSpans(_ model: PlotSpec, _ trace: CorePlotTrace) -> [ClosedRange<Int64>] {
        let missing = model.mode == .stage ? [] : trace.lanes.flatMap { GooseCartesianPlotLayout.missingSpans($0) }
        return CorePlotTrace.merge(trace.gaps + missing)
    }
}
