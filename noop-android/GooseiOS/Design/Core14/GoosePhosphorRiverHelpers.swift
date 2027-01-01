import GooseAppState
import SwiftUI

/// Frozen with `GoosePhosphorRiverView`: old callers only. New screens use `GooseLevelPlot` and `GooseLane`.
/// Pure focus selection for `GoosePhosphorRiverView`
/// so dense multi-compound stacks (`07`/`08`) render Doop's legible top-4 focus quartet
/// (`Caffeine`, `BPC-157`, `Sema`, `Melatonin ER`) plus an honest `Omitted (N)` summary line.
enum GoosePhosphorRiverHelpers {
    /// Preferred focus ordering matching Doop `doses-now`.
    private static let priorityTokens: [String] = [
        "caffeine", "bpc", "sema", "melatonin"
    ]

    static func focusSelection(
        from series: [GoosePhosphorRiverSpec.Series],
        maxFocusedCurves: Int
    ) -> (focused: [GoosePhosphorRiverSpec.Series], omitted: [GoosePhosphorRiverSpec.Series]) {
        guard maxFocusedCurves > 0, series.count > maxFocusedCurves else {
            return (series, [])
        }
        var picked: [GoosePhosphorRiverSpec.Series] = []
        var usedIds = Set<String>()

        for token in priorityTokens where picked.count < maxFocusedCurves {
            if let match = series.first(where: { item in
                guard !usedIds.contains(item.id) else { return false }
                let hay = "\(item.id) \(item.label)".lowercased()
                return hay.contains(token)
            }) {
                picked.append(match)
                usedIds.insert(match.id)
            }
        }
        for item in series where picked.count < maxFocusedCurves && !usedIds.contains(item.id) {
            picked.append(item)
            usedIds.insert(item.id)
        }
        let omitted = series.filter { !usedIds.contains($0.id) }
        return (picked, omitted)
    }

    /// The colour of each compound drawn: the one of the place it is given, and grey for one with no place. Its name and its
    /// order on the page change nothing.
    static func hues(for ids: [String], places: [String: Int]) -> [String: GooseSeriesTint] {
        Dictionary(ids.map { ($0, GooseSeriesTint(role: .textTertiary, compoundSlot: places[$0])) },
                   uniquingKeysWith: { first, _ in first })
    }

    static func omittedCaption(
        explicit: String?,
        omitted: [GoosePhosphorRiverSpec.Series]
    ) -> String? {
        if let explicit, !explicit.isEmpty { return explicit }
        guard !omitted.isEmpty else { return nil }
        let names = omitted.prefix(3).map(\.label).joined(separator: " · ")
        let suffix = omitted.count > 3 ? " +\(omitted.count - 3)" : ""
        return "Omitted (\(omitted.count)): \(names)\(suffix)"
    }

    static func drawRiverLanes(
        spec: GoosePhosphorRiverSpec,
        series: [GoosePhosphorRiverSpec.Series],
        context: inout GraphicsContext,
        size: CGSize,
        theme: GooseSwiftUITheme
    ) {
        let padL: CGFloat = 8, padR: CGFloat = 8, pw = max(1, size.width - padL - padR)
        let laneH = size.height / CGFloat(max(1, series.count))
        let xNow = padL + CGFloat(spec.nowHour / spec.domainHours) * pw
        context.fill(Path(CGRect(origin: .zero, size: size)), with: .color(theme.obsidianGraph))
        context.fill(Path(CGRect(x: xNow, y: 0, width: max(0, size.width - padR - xNow), height: size.height)),
                     with: .color(Color.white.opacity(0.025)))
        for (index, item) in series.enumerated() {
            let y0 = CGFloat(index) * laneH, yBase = y0 + laneH - 8
            if index > 0 {
                var sep = Path(); sep.move(to: CGPoint(x: 0, y: y0)); sep.addLine(to: CGPoint(x: size.width, y: y0))
                context.stroke(sep, with: .color(Color.white.opacity(0.06)), lineWidth: 1)
            }
            let peak = max(item.samples.compactMap(\.value).max() ?? 0, 1e-9)
            let hue = theme.color(item.color)
            let pts: [CGPoint?] = item.samples.filter { $0.hour <= spec.nowHour + 0.001 }.map { s in
                guard let v = s.value, v.isFinite, v > 0 else { return nil }
                return CGPoint(x: min(xNow, padL + CGFloat(s.hour / spec.domainHours) * pw), y: yBase - CGFloat(v / peak) * max(4, laneH - 24))
            }
            let segs = GooseCore21CanvasHelpers.brokenSegments(pts)
            for (si, seg) in segs.enumerated() {
                context.fill(GooseCore21CanvasHelpers.areaPath(seg, baselineY: yBase), with: .color(hue.opacity(0.14)))
                context.stroke(GooseCore21CanvasHelpers.brokenPath(seg.map { Optional($0) }), with: .color(hue), style: StrokeStyle(lineWidth: 1.7, lineJoin: .round))
                if si == segs.count - 1, let end = seg.last {
                    context.fill(Path(ellipseIn: CGRect(x: end.x - 2.6, y: end.y - 2.6, width: 5.2, height: 5.2)), with: .color(hue))
                }
            }
            context.draw(context.resolve(Text(item.label).font(.system(size: 10.2, weight: .semibold)).foregroundStyle(hue)),
                         at: CGPoint(x: padL + 2, y: y0 + 10), anchor: .leading)
            context.draw(context.resolve(Text(item.readout).font(.system(size: 9.8, design: .monospaced)).foregroundStyle(theme.inkSecondary)),
                         at: CGPoint(x: max(padL + 60, xNow - 6), y: y0 + 10), anchor: .trailing)
        }
        guard spec.showsNow else { return }
        GooseCore21CanvasHelpers.drawPlayheadShaft(x: xNow, topY: 0, bottomY: size.height, in: &context,
                                                   color: theme.core21Color(.needleCrimson), lineWidth: 1.2, showsCap: false, pureOled: theme.pureOled)
    }
}
