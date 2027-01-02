import GooseAppState
import SwiftUI

/// A lane with its prepared trace and value bounds (memoized by `CorePlotTraceCache`).
struct CartesianResolvedLane {
    let lane: CompositePlotSpec.Lane
    let trace: CorePlotTrace
    let yBounds: ClosedRange<Double>?

    var visible: Bool { lane.hasData && yBounds != nil }
}

enum CartesianGeometry {
    @MainActor
    static func resolve(_ spec: CompositePlotSpec) -> [CartesianResolvedLane] {
        spec.lanes.map { lane in
            let cached = CorePlotTraceCache.resolve(lane.plot)
            return CartesianResolvedLane(lane: lane, trace: cached.trace, yBounds: cached.yBounds)
        }
    }

    static func frames(_ spec: CompositePlotSpec, _ lanes: [CartesianResolvedLane], size: CGSize)
        -> (GooseCartesianPlotLayout.Frames, [CartesianProjection?]) {
        let frames = GooseCartesianPlotLayout.frames(
            size: size, slots: lanes.map { .init(weight: $0.lane.weight, hasData: $0.visible) },
            rail: spec.showsRail, ruler: spec.showsRuler)
        let projections = zip(lanes, frames.lanes).map { lane, rect -> CartesianProjection? in
            guard let rect, let bounds = lane.yBounds else { return nil }
            let captioned = GooseCartesianPlotLayout.isCaptioned(rect, title: lane.lane.title)
            return CartesianProjection(domain: spec.domain, rect: GooseCartesianPlotLayout.valueRect(
                rect, mode: lane.lane.plot.mode, captioned: captioned), yBounds: bounds)
        }
        return (frames, projections)
    }
}

public struct GooseCompositePlot: View {
    @Environment(\.gooseCoreTheme) private var theme
    @Environment(\.displayScale) private var displayScale
    @State private var scrubMs: Int64?
    @State private var lastSent: Int64??
    #if !GOOSE_CORE14_WIDGET
    @State private var detents = PlotDetentFeedback()
    #endif
    private let spec: CompositePlotSpec
    private let lanes: [CartesianResolvedLane]
    private let syncCursor: PlotSyncCursor?
    private let send: Send

    public init(spec: CompositePlotSpec, syncCursor: PlotSyncCursor? = nil, send: @escaping Send) {
        self.spec = spec
        self.lanes = CartesianGeometry.resolve(spec)
        self.syncCursor = syncCursor
        self.send = send
    }

    private var scrubEnabled: Bool {
        (spec.action?.enabled ?? (syncCursor != nil)) && spec.domain.lowerBound <= spec.domain.upperBound
    }

    public var body: some View {
        GeometryReader { proxy in
            ZStack {
                Canvas { context, size in draw(context, size) }
                    .accessibilityHidden(true)
                CartesianNeedle(spec: spec, lanes: lanes, localScrub: scrubMs, syncCursor: syncCursor,
                                enabled: scrubEnabled, adjust: adjust)
            }
            .contentShape(Rectangle())
            .modifier(PlotScrubModifier(kind: .cartesian, enabled: scrubEnabled, size: proxy.size,
                                        onScrub: { scrub(at: $0, size: proxy.size) }, onEnd: endScrub))
        }
        .frame(minHeight: 44, idealHeight: spec.lanes.count > 1 ? 96 * CGFloat(spec.lanes.count) : 130)
    }

    private func draw(_ context: GraphicsContext, _ size: CGSize) {
        guard size.width.isFinite, size.height.isFinite, size.width > 0, size.height > 0 else { return }
        let (frames, projections) = CartesianGeometry.frames(spec, lanes, size: size)
        for (index, lane) in lanes.enumerated() {
            guard let projection = projections[index], let rect = frames.lanes[index] else { continue }
            GooseCartesianPlotRenderers.draw(CartesianLaneRender(model: lane.lane.plot, trace: lane.trace,
                                                                 projection: projection, style: lane.lane.style,
                                                                 theme: theme, displayScale: displayScale,
                                                                 focusedSeriesId: spec.effectiveFocusedId(for: lane.lane)),
                                             in: context)
            if let caption = lane.lane.caption, spec.shouldDrawCaption(for: lane.lane),
               GooseCartesianPlotLayout.isCaptioned(rect, title: lane.lane.title) {
                // Lane caption (name and unit) owns the strip above the lane's data: never struck through, never clipped.
                let strip = GooseCartesianPlotLayout.captionRect(rect)
                context.draw(Text(caption).font(GooseCartesianPlotCaption.font)
                    .foregroundStyle(Color(goose: lane.lane.captionInk(theme))),
                             at: CGPoint(x: strip.minX + GooseCartesianPlotCaption.inset, y: strip.midY), anchor: .leading)
            }
        }
        if let plot = frames.plot {
            GooseCartesianPlotRenderers.markers(spec.markers, domain: spec.domain, plot: plot, rail: frames.rail,
                                                context: context, theme: theme, displayScale: displayScale)
        }
        if let ruler = frames.ruler {
            let layout = GooseCartesianPlotRuler.layout(domain: spec.domain, width: ruler.width, format: spec.axisFormat,
                                                        timeZone: spec.timeZone, explicit: spec.axisLabels)
            GooseCartesianPlotRuler.draw(layout, in: ruler, context: context, theme: theme, displayScale: displayScale)
        }
    }

    private func scrub(at point: CGPoint, size: CGSize) {
        guard size.width.isFinite, size.width > 0, point.x.isFinite,
              let utc = plotInstant(point.x / size.width, domain: spec.domain) else { return }
        scrubMs = utc
        syncCursor?.cursorEpochMs = utc
        let offWrist = lanes.contains { $0.trace.isOffWrist(utc) }
        #if !GOOSE_CORE14_WIDGET
        detents.detent(lanes.lazy.compactMap { lane in
            lane.trace.lanes.first.flatMap { lane.trace.reticle(in: $0, at: utc, domain: spec.domain)?.utcMs }
        }.first)
        #endif
        let cursor: Int64? = offWrist ? nil : utc
        guard lastSent != .some(cursor) else { return }
        lastSent = .some(cursor)
        if let event = spec.action?.event(.scrub(cursor)) { send(event) }
    }

    private func endScrub() {
        if lastSent != nil, let event = spec.action?.event(.scrub(nil)) { send(event) }
        lastSent = nil
        scrubMs = nil
        syncCursor?.cursorEpochMs = nil
        #if !GOOSE_CORE14_WIDGET
        detents.reset()
        #endif
    }

    private func adjust(_ direction: Int64) {
        let span = Decimal(spec.domain.upperBound) - Decimal(spec.domain.lowerBound)
        let current = syncCursor?.cursorEpochMs ?? spec.cursor ?? (direction > 0 ? spec.domain.lowerBound : spec.domain.upperBound)
        let next = Decimal(current) + span / 24 * Decimal(direction)
        let utc = NSDecimalNumber(decimal: min(Decimal(spec.domain.upperBound), max(Decimal(spec.domain.lowerBound), next))).int64Value
        syncCursor?.cursorEpochMs = utc
        let offWrist = lanes.contains { $0.trace.isOffWrist(utc) }
        if let event = spec.action?.event(.scrub(offWrist ? nil : utc)) { send(event) }
    }
}
