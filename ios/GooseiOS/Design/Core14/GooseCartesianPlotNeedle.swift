import GooseAppState
import SwiftUI

extension CorePlotGestureGate {
    /// Horizontal dominance arbitration: a drag that moves more across than down scrubs, anything else is page scroll.
    static func linearIntent(translation: CGSize, minimumDistance: CGFloat = linearMinimumDistance) -> PlotScrubIntent {
        guard translation.width.isFinite, translation.height.isFinite else { return .undecided }
        guard hypot(translation.width, translation.height) >= minimumDistance else { return .undecided }
        return abs(translation.width) > abs(translation.height) ? .scrub : .passToScroll
    }
}

/// Where the needle's value callout goes: in the top pill rail when there is one, otherwise at the top of the plot
/// beside the needle on the side with more room. Either way it is never under the finger that holds the needle.
enum CartesianCallout {
    static let gap: CGFloat = 10

    static func frame(size: CGSize, needleX: CGFloat, plot: CGRect, rail: CGRect?, width: CGFloat) -> CGRect {
        let height: CGFloat = 18
        let w = min(width, plot.width)
        if let rail {
            let x = min(max(plot.minX, needleX - w / 2), plot.maxX - w)
            return CGRect(x: x, y: rail.midY - height / 2, width: w, height: height)
        }
        let right = needleX + gap + w <= plot.maxX || needleX < plot.midX
        let x = right ? min(needleX + gap, plot.maxX - w) : max(plot.minX, needleX - gap - w)
        return CGRect(x: x, y: plot.minY + 2, width: w, height: height)
    }
}

/// The shared red scrub needle: one crisp `1.25 pt` line through every synchronized lane, a reticle on each lane's
/// honest value and a floating tabular callout. It lives in its own view so a 120 Hz `PlotSyncCursor` scrub never
/// invalidates the lane canvas or the parent screen.
struct CartesianNeedle: View {
    @Environment(\.gooseCoreTheme) private var theme
    @Environment(\.displayScale) private var displayScale
    let spec: CompositePlotSpec
    let lanes: [CartesianResolvedLane]
    let localScrub: Int64?
    let syncCursor: PlotSyncCursor?
    let enabled: Bool
    let adjust: (Int64) -> Void

    private var playhead: Int64? { localScrub ?? syncCursor?.cursorEpochMs ?? spec.cursor }
    private var scrubbing: Bool { localScrub != nil || syncCursor?.cursorEpochMs != nil }

    var body: some View {
        let cursor = playhead
        let readout = spec.readout(at: cursor, lanes: lanes)
        Canvas { context, size in
            guard size.width.isFinite, size.height.isFinite, size.width > 0, size.height > 0,
                  let cursor, spec.domain.contains(cursor) else { return }
            let (frames, projections) = CartesianGeometry.frames(spec, lanes, size: size)
            guard let plot = frames.plot else { return }
            let x = (floor((plot.minX + plotFraction(cursor, domain: spec.domain) * plot.width) * displayScale) + 0.5) / displayScale
            let needle = theme.color(.coreNeedle)
            context.stroke(coreLine(CGPoint(x: x, y: plot.minY), CGPoint(x: x, y: plot.maxY)), with: .color(needle),
                           style: StrokeStyle(lineWidth: CoreInstrumentMetrics.needleWidth, lineCap: .butt))
            let head = Path { path in
                path.move(to: CGPoint(x: x - 4, y: plot.minY))
                path.addLine(to: CGPoint(x: x + 4, y: plot.minY))
                path.addLine(to: CGPoint(x: x, y: plot.minY + 4))
                path.closeSubpath()
            }
            context.fill(head, with: .color(needle))
            for (lane, projection) in zip(lanes, projections) {
                guard let projection else { continue }
                for reticle in Self.reticles(lane, projection: projection, at: cursor, domain: spec.domain,
                                             focusedSeriesId: spec.effectiveFocusedId(for: lane.lane)) {
                    let marker = CGRect(x: reticle.point.x - 3, y: reticle.point.y - 3, width: 6, height: 6)
                    context.fill(Path(ellipseIn: marker), with: .color(theme.instrument))
                    context.stroke(Path(ellipseIn: marker), with: .color(Self.ringColor(lane.lane.plot, series: reticle.series,
                                                                                         theme: theme)), lineWidth: 1.4)
                }
            }
            guard scrubbing, !readout.isEmpty, plot.width >= 80 else { return }
            let text = context.resolve(Text(readout).font(.system(size: 11, weight: .semibold).monospacedDigit())
                .foregroundStyle(theme.color(.contentPrimary)))
            let measured = text.measure(in: CGSize(width: plot.width - 16, height: 18))
            let pill = CartesianCallout.frame(size: size, needleX: x, plot: plot, rail: frames.rail,
                                              width: measured.width + 14)
            let shape = Path(roundedRect: pill, cornerRadius: pill.height / 2, style: .continuous)
            context.fill(shape, with: .color(theme.elevated))
            context.stroke(shape, with: .color(needle.opacity(0.55)), lineWidth: 1)
            context.draw(text, in: pill.insetBy(dx: 7, dy: (pill.height - measured.height) / 2))
        }
        .allowsHitTesting(false)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(spec.spoken)
        .accessibilityValue(readout)
        .modifier(PlotAdjustable(enabled: enabled, adjust: adjust))
    }
}

extension CartesianNeedle {
    /// One reticle: where it sits, and the series whose colour rings it.
    struct Reticle: Equatable {
        let point: CGPoint
        let series: Int
    }

    /// A reticle's ring. On a stacked-bar lane the reticle marks a segment, so it takes that segment's paint (its
    /// compound slot, as `CartesianLaneRender.color` paints it). Every other reticle keeps its series' role colour,
    /// exactly as before.
    nonisolated static func ringColor(_ model: PlotSpec, series index: Int, theme: GooseSwiftUITheme) -> Color {
        let series = model.lanes[index]
        return model.mode == .stackedBars ? theme.color(series.signal, compoundSlot: series.compoundSlot)
            : theme.color(series.signal)
    }

    /// The reticles a lane shows at `cursor`. Each series gets one on its own honest value, except on a stacked-bar
    /// lane: its y axis is the stack's sum, so a share drawn at its own value would sit on no segment. There the lane
    /// gets one reticle on the top of the bar nearest the needle, ringed in the colour of the segment that tops it.
    /// A stage lane gets none.
    nonisolated static func reticles(_ lane: CartesianResolvedLane, projection: CartesianProjection, at cursor: Int64,
                                     domain: ClosedRange<Int64>, focusedSeriesId: String? = nil) -> [Reticle] {
        let model = lane.lane.plot
        guard model.mode != .stage else { return [] }
        let hits: [(series: Int, utcMs: Int64, value: Double)] = lane.trace.lanes.enumerated().compactMap { index, series in
            if let focused = focusedSeriesId, model.lanes[index].seriesId != focused { return nil }
            guard let sample = lane.trace.reticle(in: series, at: cursor, domain: domain),
                  let value = sample.value else { return nil }
            return (index, sample.utcMs, value)
        }
        guard model.mode == .stackedBars else {
            return hits.map { Reticle(point: CGPoint(x: projection.x($0.utcMs), y: projection.y($0.value)), series: $0.series) }
        }
        let distance = { (utc: Int64) in abs(Double(utc) - Double(cursor)) }
        guard let bar = hits.min(by: { distance($0.utcMs) < distance($1.utcMs) })?.utcMs,
              domain.contains(bar), !lane.trace.isOffWrist(bar) else { return [] }
        // The bar as `GooseCartesianPlotRenderers.bars` stacks it: positives upward, negatives downward, in series
        // order, so the last positive segment is the one on top.
        var positive = 0.0, negative = 0.0
        var top: Int?, bottom: Int?, zeroed: Int?
        for (index, series) in lane.trace.lanes.enumerated() {
            let at = series.partitionIndex { $0.utcMs >= bar }
            guard at < series.count, series[at].utcMs == bar, let value = series[at].value, value.isFinite else { continue }
            zeroed = index
            if value > 0 {
                positive += value
                top = index
            } else if value < 0 {
                negative += value
                bottom = index
            }
        }
        let x = projection.x(bar)
        if let top { return [Reticle(point: CGPoint(x: x, y: projection.y(positive)), series: top)] }
        if let bottom { return [Reticle(point: CGPoint(x: x, y: projection.y(negative)), series: bottom)] }
        // Every share is zero: no bar is drawn, and the reticle rests on the lane's zero.
        if let zeroed { return [Reticle(point: CGPoint(x: x, y: projection.y(0)), series: zeroed)] }
        return []
    }
}
