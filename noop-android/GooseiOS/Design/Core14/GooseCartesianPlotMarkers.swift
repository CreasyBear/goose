import GooseAppState
import SwiftUI

extension GooseCartesianPlotRenderers {
    /// Vertical event markers crossing every lane, their labels as pills in the top rail (or at the plot foot).
    static func markers(_ markers: [PlotSpec.VerticalMarker], domain: ClosedRange<Int64>, plot: CGRect, rail: CGRect?,
                        context: GraphicsContext, theme: GooseSwiftUITheme, displayScale: CGFloat) {
        func lineX(_ marker: PlotSpec.VerticalMarker) -> CGFloat {
            (floor((plot.minX + plotFraction(marker.epochMs, domain: domain) * plot.width) * displayScale) + 0.5) / displayScale
        }
        func label(_ marker: PlotSpec.VerticalMarker) -> GraphicsContext.ResolvedText? {
            guard let label = marker.label, !label.isEmpty, plot.width >= 24 else { return nil }
            return context.resolve(Text(label).font(.system(size: 11, weight: .semibold).monospacedDigit())
                .foregroundStyle(theme.color(marker.signal, compoundSlot: marker.compoundSlot)))
        }
        // The rail's pills, placed together so none covers another (`railPillLefts`, Android's rule): a pill close to
        // the next (`Bed` 90 minutes after `Now` on a day's chart) is nudged beside it; one that cannot fit loses its
        // label, never half of it. A marker's line always draws.
        let railed = markers.indices.filter { markers[$0].pillAtTop && domain.contains(markers[$0].epochMs) && label(markers[$0]) != nil }
        let railWidths = railed.map { i -> CGFloat in
            let size = label(markers[i])!.measure(in: CGSize(width: plot.width, height: 40))
            return min(plot.width - 4, size.width + 10)
        }
        let railLefts = railPillLefts(centers: railed.map { lineX(markers[$0]) - (plot.minX + 2) }, widths: railWidths,
                                      width: plot.width - 4, gap: 2)
        var pillLeft: [Int: CGFloat] = [:]
        for (k, i) in railed.enumerated() { if let left = railLefts[k] { pillLeft[i] = plot.minX + 2 + left } }
        for (index, marker) in markers.enumerated() where domain.contains(marker.epochMs) {
            let x = lineX(marker)
            let color = theme.color(marker.signal, compoundSlot: marker.compoundSlot)
            context.stroke(coreLine(CGPoint(x: x, y: plot.minY), CGPoint(x: x, y: plot.maxY)), with: .color(color),
                           style: StrokeStyle(lineWidth: 1, dash: marker.dashed ? [3, 3] : []))
            guard let text = label(marker) else { continue }
            if marker.pillAtTop && pillLeft[index] == nil { continue }
            let size = text.measure(in: CGSize(width: plot.width, height: 40))
            let width = min(plot.width - 4, size.width + 10), height = min(GooseCartesianPlotLayout.pillRail, size.height + 4)
            let top = marker.pillAtTop ? (rail.map { $0.midY - height / 2 } ?? plot.minY + 2) : plot.maxY - height - 2
            let pill = CGRect(x: pillLeft[index] ?? min(plot.maxX - width - 2, max(plot.minX + 2, x - width / 2)), y: top,
                              width: width, height: height)
            let shape = Path(roundedRect: pill, cornerRadius: height / 2, style: .continuous)
            context.fill(shape, with: .color(theme.instrument))
            context.stroke(shape, with: .color(theme.color(marker.signal, compoundSlot: marker.compoundSlot, opacity: 0.45)),
                           lineWidth: 1 / max(1, displayScale))
            context.draw(text, at: CGPoint(x: pill.midX, y: pill.midY), anchor: .center)
        }
    }

    /// Where each top-rail pill starts, so no pill covers another: pills of `widths` centred on `centers` inside
    /// `0...width`, at least `gap` apart. Each starts centred on its marker, clamped to the rail; one that would cover the
    /// pill before it (in time) moves right beside it; a run pushed past the right edge moves back left as a block. When
    /// they cannot all fit, the latest in time loses its label (nil) and the rest are placed again. Android's
    /// `railPillLefts` is the same rule.
    static func railPillLefts(centers: [CGFloat], widths: [CGFloat], width: CGFloat, gap: CGFloat) -> [CGFloat?] {
        var kept = centers.indices.sorted { centers[$0] == centers[$1] ? $0 < $1 : centers[$0] < centers[$1] }
        while !kept.isEmpty {
            var lefts = [CGFloat](repeating: 0, count: kept.count)
            var edge: CGFloat?
            for (k, i) in kept.enumerated() {
                let wanted = min(max(0, centers[i] - widths[i] / 2), max(0, width - widths[i]))
                lefts[k] = edge.map { max(wanted, $0 + gap) } ?? wanted
                edge = lefts[k] + widths[i]
            }
            var limit = width
            for k in kept.indices.reversed() {
                lefts[k] = min(lefts[k], limit - widths[kept[k]])
                limit = lefts[k] - gap
            }
            if lefts[0] >= -0.5 {
                var out = [CGFloat?](repeating: nil, count: centers.count)
                for (k, i) in kept.enumerated() { out[i] = max(0, lefts[k]) }
                return out
            }
            kept.removeLast()
        }
        return [CGFloat?](repeating: nil, count: centers.count)
    }

    /// Shared diagonal hatch helper used by both off-wrist gap hatches and cycle-off phase bands.
    static func drawDiagonalHatch(in rect: CGRect, context: GraphicsContext, color: Color, lineWidth: CGFloat) {
        guard rect.width > 0, rect.height > 0 else { return }
        var hatch = context
        hatch.clip(to: Path(rect))
        var stripes = Path()
        for origin in stride(from: rect.minX - rect.height, through: rect.maxX, by: 6) {
            stripes.move(to: CGPoint(x: origin, y: rect.maxY))
            stripes.addLine(to: CGPoint(x: origin + rect.height, y: rect.minY))
        }
        hatch.stroke(stripes, with: .color(color), lineWidth: lineWidth)
    }

    /// Program phase bands: drawn ONLY for a single/focused series so cycle-off hatches never stamp onto peers.
    static func phaseBands(_ lane: CartesianLaneRender, _ context: GraphicsContext) {
        guard lane.shouldDrawPhaseBands else { return }
        let p = lane.projection
        let rect = p.rect
        let focusedTint = lane.focusedSeriesTint
        for band in lane.model.phaseBands {
            let left = max(rect.minX, p.x(band.epochMsRange.lowerBound))
            let right = min(rect.maxX, p.x(band.epochMsRange.upperBound))
            guard right > left else { continue }
            let bandRect = CGRect(x: left, y: rect.minY, width: right - left, height: rect.height)
            if band.isCycleOff {
                drawDiagonalHatch(in: bandRect, context: context, color: lane.theme.color(.coreMark), lineWidth: lane.hair)
            } else {
                let role = focusedTint?.role ?? .coreMark
                context.fill(Path(bandRect),
                             with: .color(lane.theme.color(role, compoundSlot: focusedTint?.compoundSlot, opacity: 0.06)))
            }
        }
    }

    /// Raw daily/sample observations drawn as 2.5 pt dots at `rawSampleAlpha` behind the lane curve from `n = 1`,
    /// strictly in semantic `Signal` role ink (never compound-slot ink).
    static func rawSamples(_ lane: CartesianLaneRender, _ context: GraphicsContext) {
        for (index, spec) in lane.model.lanes.enumerated() {
            guard let raw = spec.rawSamples, !raw.isEmpty else { continue }
            let alpha = lane.isSeriesFocused(index) ? GooseMotionTokens.rawSampleAlpha : GooseMotionTokens.focusPeerAlpha
            drawDots(raw, in: lane, signal: spec.signal, opacity: alpha, context: context)
        }
    }

    /// Scatter plot mode: draws lane samples as 2.5 pt signal-ink dots.
    static func scatter(_ lane: CartesianLaneRender, _ context: GraphicsContext) {
        for (index, series) in lane.trace.lanes.enumerated() {
            let spec = lane.model.lanes[index]
            let alpha = lane.isSeriesFocused(index) ? GooseMotionTokens.rawSampleAlpha : GooseMotionTokens.focusPeerAlpha
            drawDots(series, in: lane, signal: spec.signal, opacity: alpha, context: context)
        }
    }

    private static func drawDots(_ samples: [PlotSpec.Sample], in lane: CartesianLaneRender,
                                 signal: GooseColorRole, opacity: Double, context: GraphicsContext) {
        let p = lane.projection
        var path = Path()
        for sample in samples {
            guard lane.model.domain.contains(sample.utcMs),
                  let value = sample.value, value.isFinite, !lane.trace.isOffWrist(sample.utcMs) else { continue }
            let x = min(p.rect.maxX - 1.25, max(p.rect.minX + 1.25, p.x(sample.utcMs)))
            let y = min(p.rect.maxY - 1.25, max(p.rect.minY + 1.25, p.y(value)))
            path.addEllipse(in: CGRect(x: x - 1.25, y: y - 1.25, width: 2.5, height: 2.5))
        }
        guard !path.isEmpty else { return }
        context.fill(path, with: .color(lane.theme.color(signal, opacity: opacity)))
    }
}
