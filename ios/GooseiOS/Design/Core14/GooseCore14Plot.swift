import GooseAppState
import SwiftUI

/// Backwards-compatible dispatcher for every existing `GoosePlot(model:)` call site.
///
/// `.circular24h` routes to the polar engine (`GoosePolarDial`), every other mode to the Cartesian engine
/// (`GooseCompositePlot` with one lane). This file holds no geometry of its own: it only translates a `PlotSpec`
/// into the engine's spec, so screens keep compiling unchanged until they adopt the engines directly.
public struct GoosePlot<T: View>: View {
    private let model: PlotSpec
    private let syncCursor: PlotSyncCursor?
    private let twin: () -> T
    private let send: Send

    public init(model: PlotSpec, syncCursor: PlotSyncCursor? = nil,
                @ViewBuilder twin: @escaping () -> T, send: @escaping Send) {
        self.model = model
        self.syncCursor = syncCursor
        self.twin = twin
        self.send = send
    }

    public var body: some View {
        if model.mode == .circular24h {
            GoosePolarDial(spec: GoosePolarDialSpec(legacy: model), syncCursor: syncCursor, center: twin, send: send)
        } else {
            GooseCompositePlot(spec: CompositePlotSpec(legacy: model), syncCursor: syncCursor, send: send)
                .padding(.horizontal, 4)
        }
    }
}

extension GoosePolarDialSpec {
    /// A legacy circular `PlotSpec` keeps its own geometry: positions linear over its domain, clockwise from the top,
    /// and the face it was engraved with (`12` top, `06` right, `00` bottom, `18` left). Screens that adopt
    /// `GoosePolarDial` directly get the `00`-top horology face and wall-clock projection instead.
    @MainActor
    init(legacy model: PlotSpec) {
        let trace = CorePlotTraceCache.resolve(model).trace
        var arcs: [Arc] = []
        for (ring, lane) in trace.lanes.enumerated() {
            let signal = model.lanes[ring].signal
            for (from, to) in zip(lane, lane.dropFirst())
            where from.value?.isFinite == true && to.value?.isFinite == true && trace.canConnect(from, to) {
                let start = max(model.domain.lowerBound, from.utcMs), end = min(model.domain.upperBound, to.utcMs)
                guard end > start else { continue }
                if let last = arcs.last, last.ring == ring, last.endMs == start {
                    arcs[arcs.count - 1] = Arc(startMs: last.startMs, endMs: end, ring: ring, signal: signal,
                                               label: last.label, value: last.value)
                } else {
                    let value = from.unit.isEmpty ? nil
                        : "\((from.value ?? 0).formatted(.number.precision(.fractionLength(0...1)))) \(from.unit)"
                    arcs.append(Arc(startMs: start, endMs: end, ring: ring, signal: signal,
                                    label: from.source.isEmpty ? nil : from.source.capitalized, value: value))
                }
            }
        }
        let config = model.circularDialConfig
        let face = Face(hourAtTop: 12, clockwise: false, labelEveryHours: 6, ticks: config?.ticks ?? 120,
                        majorEvery: config?.majorEvery ?? 5)
        let ticks = model.eventTimes.map { Tick(epochMs: $0, signal: .signalPkCaffeine) }
            + model.verticalMarkers.map { Tick(epochMs: $0.epochMs, signal: $0.signal, radial: true, dashed: $0.dashed) }
        self.init(domain: model.domain, projection: .domainLinear, face: face, arcs: arcs, ticks: ticks,
                  gaps: trace.gaps, cursorMs: model.cursor, ambient: config?.ambientGlowSignal,
                  ambientAlpha: config?.ambientGlowAlpha ?? 0, clockLabel: config?.clockLabel, spoken: model.spoken,
                  action: model.action)
    }
}
