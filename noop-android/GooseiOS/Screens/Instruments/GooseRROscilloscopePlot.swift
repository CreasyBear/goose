import GooseAppState
import SwiftUI

/// One hour of beat-to-beat R-R intervals in milliseconds (316 pt tall):
/// - Single full-height track at rest, or dual stacked tracks (`Today` white above `Prior night` cyan `signalLabActive`) when comparing.
/// - Honest `> 2.5 s` signal dropout blocks (`instrumentGap` fill + dashed vertical edges + centered duration label, zero interpolation).
/// - `#FF564C` (`instrumentNeedle`) playhead / scrub hairline with inward triangular caps.
/// - 10 pt 30-second sleep-stage ribbon (`stageUnknown` preserved, never coerced to `Light`) + 60-tick hour ruler.
struct GooseRROscilloscopePlot: View {
    static let height: CGFloat = 312
    static let yAxisGutterWidth: CGFloat = 38

    let primary: MicroNightTrace
    /// The prior night, already shifted onto this hour; nil when it is not compared.
    let compare: MicroNightTrace?
    let timeZone: TimeZone
    /// The scrubbed, pinned or playing position in the hour, or nil at rest.
    let cursorOffsetSec: Double?
    /// What the plot says when it has no beats to draw.
    let emptyText: String
    let onScrub: (_ offsetSec: Double) -> Void
    let onScrubEnded: (_ pinnedOffsetSec: Double?) -> Void

    @Environment(\.gooseTheme) private var theme
    @State private var pin = GooseScrubPin()

    var body: some View {
        let dur = max(primary.windowDurationSec, 1)
        GeometryReader { geo in
            let plotWidth = max(geo.size.width - Self.yAxisGutterWidth, 1)
            Canvas { gc, size in
                draw(gc, size)
            }
            .contentShape(Rectangle())
            .gooseScrub(onChanged: { location in
                pin.moved(to: location)
                onScrub(Double(min(max(location.x, 0), plotWidth) / plotWidth) * dur)
            }, onEnded: { cancelled in
                // A tap pins the cursor and its readout; a drag or a scroll clears them on lift.
                onScrubEnded(pin.ended(cancelled: cancelled, width: plotWidth).map { Double(min(max($0.x, 0), plotWidth) / plotWidth) * dur })
            })
        }
        .frame(height: Self.height)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel("R-R intervals, \(primary.beats.count) beats, \(primary.gaps.count) gaps")
    }

    // MARK: - Drawing

    private func draw(_ gc: GraphicsContext, _ size: CGSize) {
        let w = size.width
        let plotW = max(w - Self.yAxisGutterWidth, 40)
        let h = size.height
        let font = GooseFonts.font(GooseTypeRole.coordinate.spec, fixedSize: 10.5)
        let hair = GooseSpacing.surfaceHairlineWidth
        let rim = theme.color(.surfaceHairlineRim)
        let graticuleFaint = theme.color(.borderGraticuleFaint)
        let inkPrimary = theme.color(.contentPrimary)
        let inkSecondary = theme.color(.contentSecondary)
        let inkTertiary = theme.color(.contentTertiary)
        let cyan = theme.color(.signalLabActive)
        let needle = theme.color(.instrumentNeedle)
        let gapFill = theme.color(.instrumentGap)
        let dur = max(primary.windowDurationSec, 1)

        func x(_ offsetSec: Double) -> CGFloat { CGFloat(min(max(offsetSec / dur, 0), 1)) * plotW }
        func label(_ string: String, _ color: Color) -> GraphicsContext.ResolvedText {
            gc.resolve(Text(string).font(font).monospacedDigit().foregroundStyle(color))
        }

        // Bottom 30s sleep stage ribbon + 60-tick hour ruler + clock labels + stage legend
        let legendBottom = h
        let clockBottom = h - 18
        let rulerTop = clockBottom - 24
        let stageTop = rulerTop - 12
        let stageHeight: CGFloat = 8
        let tracksBottom = stageTop - 8

        // Sleep stages ribbon (`stageUnknown` preserved, gaps cut out)
        for epoch in primary.epochs {
            let x0 = x(epoch.offsetSec)
            let x1 = x(epoch.offsetSec + epoch.durationSec)
            let rect = CGRect(x: x0, y: stageTop, width: max(x1 - x0 - 0.5, 1), height: stageHeight)
            gc.fill(Path(roundedRect: rect, cornerRadius: 1.5), with: .color(theme.color(Self.stageRole(epoch.stage))))
        }
        for gap in primary.gaps {
            let gx0 = x(gap.startOffsetSec)
            let gx1 = max(x(gap.endOffsetSec), gx0 + 2)
            gc.fill(Path(CGRect(x: gx0, y: stageTop - 1, width: gx1 - gx0, height: stageHeight + 2)), with: .color(theme.color(.surfaceInstrument)))
        }

        // 60-tick graduated minute ruler + 15-min clock labels
        for minute in 0...60 {
            let mx = CGFloat(Double(minute) / 60.0) * plotW
            let isQuarter = minute % 15 == 0
            let isFive = minute % 5 == 0
            let tickLen: CGFloat = isQuarter ? 7 : (isFive ? 5 : 3)
            gc.fill(
                Path(CGRect(x: mx - hair / 2, y: rulerTop, width: hair, height: tickLen)),
                with: .color(isQuarter ? inkSecondary : graticuleFaint)
            )
        }
        for quarter in 0...4 {
            let offset = dur * Double(quarter) / 4.0
            let clock = Self.clockHHMM(primary.windowStartSec + Int64(offset.rounded()), timeZone: timeZone)
            let anchor: UnitPoint = quarter == 0 ? .bottomLeading : (quarter == 4 ? .bottomTrailing : .bottom)
            let lx: CGFloat = quarter == 0 ? 0 : (quarter == 4 ? plotW : x(offset))
            gc.draw(label(clock, inkTertiary), at: CGPoint(x: lx, y: clockBottom), anchor: anchor)
        }

        // Stage legend row beneath clock labels (`30s stages   ● Deep  ● REM  ● Light`)
        gc.draw(label("30s stages", inkTertiary), at: CGPoint(x: 0, y: legendBottom), anchor: .bottomLeading)
        let legendItems: [(String, GooseColorRole)] = {
            var seen: [MicroSleepStage] = []
            for ep in primary.epochs where !seen.contains(ep.stage) { seen.append(ep.stage) }
            if seen.isEmpty || seen == [.unknown] {
                return [("Unstaged", .stageUnknown)]
            }
            return [
                (GooseGlossary.stageDeep, .stageDeep),
                (GooseGlossary.stageRem, .stageRem),
                (GooseGlossary.stageLight, .stageLight),
            ]
        }()
        var legendRight = plotW
        for item in legendItems.reversed() {
            let txt = label(item.0, inkSecondary)
            let tw = txt.measure(in: size).width
            gc.draw(txt, at: CGPoint(x: legendRight, y: legendBottom), anchor: .bottomTrailing)
            let dotX = legendRight - tw - 7
            gc.fill(Path(ellipseIn: CGRect(x: dotX - 2.5, y: legendBottom - 8.5, width: 5, height: 5)),
                    with: .color(theme.color(item.1)))
            legendRight = dotX - 10
        }

        // Empty state
        guard !primary.beats.isEmpty else {
            let emptyBox = CGRect(x: 0, y: 4, width: plotW, height: max(tracksBottom - 8, 40))
            gc.stroke(Path(roundedRect: emptyBox, cornerRadius: GooseRadius.compactCard, style: .continuous), with: .color(rim), lineWidth: hair)
            gc.draw(label(emptyText, inkTertiary), at: CGPoint(x: emptyBox.midX, y: emptyBox.midY), anchor: .center)
            return
        }

        let maxPoints = Int(max(plotW, 180))
        let visualCursor = cursorOffsetSec ?? Self.defaultRestPlayheadOffset(for: primary)

        if let compare, !compare.beats.isEmpty {
            // Dual stacked tracks: Primary (top) & Prior Night (bottom)
            let headerH: CGFloat = 15
            let gapBetweenTracks: CGFloat = 8
            let usableTrackH = max((tracksBottom - headerH * 2 - gapBetweenTracks) / 2, 46)

            let topHeaderY: CGFloat = 0
            let topBox = CGRect(x: 0, y: topHeaderY + headerH, width: plotW, height: usableTrackH)
            let botHeaderY = topBox.maxY + gapBetweenTracks
            let botBox = CGRect(x: 0, y: botHeaderY + headerH, width: plotW, height: usableTrackH)

            let primaryCount = GooseAccessibilityFormat.groupedInt(primary.beats.count)
            gc.draw(
                label("\(primary.isDemo ? "Sample" : "Tonight") · \(primaryCount) beats", inkSecondary),
                at: CGPoint(x: 0, y: topHeaderY),
                anchor: .topLeading
            )
            gc.draw(label("ms", inkTertiary), at: CGPoint(x: w, y: topHeaderY), anchor: .topTrailing)

            let compareCount = GooseAccessibilityFormat.groupedInt(compare.beats.count)
            gc.draw(
                label("Prior night · \(compareCount) beats", cyan),
                at: CGPoint(x: 0, y: botHeaderY),
                anchor: .topLeading
            )
            if let visualCursor, let cBeat = Self.beat(in: compare, at: visualCursor) {
                gc.draw(
                    label("\(GooseFormat.number(cBeat.rrMs) ?? "") ms", inkSecondary),
                    at: CGPoint(x: w, y: botHeaderY),
                    anchor: .topTrailing
                )
            }

            drawSingleTrack(
                gc: gc,
                size: size,
                box: topBox,
                gutterRightX: w,
                trace: primary,
                color: inkPrimary,
                lineWidth: 1.35,
                maxPoints: maxPoints,
                showGapLabels: true,
                x: x,
                label: label,
                rim: rim,
                graticuleFaint: graticuleFaint,
                inkTertiary: inkTertiary,
                gapFill: gapFill
            )
            drawSingleTrack(
                gc: gc,
                size: size,
                box: botBox,
                gutterRightX: w,
                trace: compare,
                color: cyan,
                lineWidth: 1.25,
                maxPoints: maxPoints,
                showGapLabels: false,
                x: x,
                label: label,
                rim: rim,
                graticuleFaint: graticuleFaint,
                inkTertiary: inkTertiary,
                gapFill: gapFill
            )

            if let visualCursor {
                drawPlayhead(
                    gc: gc,
                    cx: x(visualCursor),
                    topY: topBox.minY,
                    bottomY: rulerTop - 2,
                    needle: needle
                )
                drawBeatRing(gc: gc, trace: primary, box: topBox, cursorOffsetSec: visualCursor, color: inkPrimary, x: x)
                drawBeatRing(gc: gc, trace: compare, box: botBox, cursorOffsetSec: visualCursor, color: cyan, x: x)
            }
        } else {
            // Single full-height track
            let headerH: CGFloat = 15
            let box = CGRect(x: 0, y: headerH, width: plotW, height: max(tracksBottom - headerH, 80))
            let primaryCount = GooseAccessibilityFormat.groupedInt(primary.beats.count)
            gc.draw(
                label("\(primary.isDemo ? "Sample" : "Tonight") · \(primaryCount) beats", inkSecondary),
                at: CGPoint(x: 0, y: 0),
                anchor: .topLeading
            )
            gc.draw(label("R-R ms", inkTertiary), at: CGPoint(x: w, y: 0), anchor: .topTrailing)

            drawSingleTrack(
                gc: gc,
                size: size,
                box: box,
                gutterRightX: w,
                trace: primary,
                color: inkPrimary,
                lineWidth: 1.35,
                maxPoints: maxPoints,
                showGapLabels: true,
                x: x,
                label: label,
                rim: rim,
                graticuleFaint: graticuleFaint,
                inkTertiary: inkTertiary,
                gapFill: gapFill
            )

            if let visualCursor {
                drawPlayhead(
                    gc: gc,
                    cx: x(visualCursor),
                    topY: box.minY,
                    bottomY: rulerTop - 2,
                    needle: needle
                )
                drawBeatRing(gc: gc, trace: primary, box: box, cursorOffsetSec: visualCursor, color: inkPrimary, x: x)
            }
        }
    }

    /// Resting synchronized playhead offset near 61% of the hour, shifted cleanly outside any `> 2.5 s` dropout gap.
    private static func defaultRestPlayheadOffset(for trace: MicroNightTrace) -> Double? {
        guard !trace.beats.isEmpty else { return nil }
        let dur = max(trace.windowDurationSec, 1)
        let target = dur * 0.61
        if beat(in: trace, at: target) != nil { return target }
        // The middle beat of the window, by the engine's own definition of a middle.
        let middle = GooseBaselineStats.lowerMedian(trace.beats.map(\.offsetSec)).map { [$0] } ?? []
        for candidate in [dur * 0.36, dur * 0.84] + middle {
            if beat(in: trace, at: candidate) != nil { return candidate }
        }
        return trace.beats.first?.offsetSec
    }

    private func trackYMapper(beats: [MicroRrBeat], box: CGRect) -> ((Double) -> CGFloat)? {
        let vals = beats.map(\.rrMs)
        guard let lo = vals.min(), let hi = vals.max() else { return nil }
        let pad = max((hi - lo) * 0.10, 20)
        let floor = lo - pad
        let span = max(hi - lo + 2 * pad, 1)
        let top = box.minY + 6
        let bot = box.maxY - 6
        return { rrMs in
            bot - CGFloat((rrMs - floor) / span) * max(bot - top, 1)
        }
    }

    private func drawSingleTrack(
        gc: GraphicsContext,
        size: CGSize,
        box: CGRect,
        gutterRightX: CGFloat,
        trace: MicroNightTrace,
        color: Color,
        lineWidth: CGFloat,
        maxPoints: Int,
        showGapLabels: Bool,
        x: (Double) -> CGFloat,
        label: (String, Color) -> GraphicsContext.ResolvedText,
        rim: Color,
        graticuleFaint: Color,
        inkTertiary: Color,
        gapFill: Color
    ) {
        let hair = GooseSpacing.surfaceHairlineWidth
        gc.fill(Path(roundedRect: box, cornerRadius: GooseRadius.panel, style: .continuous), with: .color(theme.void.opacity(0.45)))
        gc.stroke(Path(roundedRect: box, cornerRadius: GooseRadius.panel, style: .continuous), with: .color(rim), lineWidth: hair)

        guard let y = trackYMapper(beats: trace.beats, box: box),
              let lo = trace.beats.map(\.rrMs).min(),
              let hi = trace.beats.map(\.rrMs).max() else { return }

        // Subtle vertical 15-min grid + horizontal R-R ticks with dedicated right gutter labels
        for q in 1...3 {
            let gx = box.minX + box.width * CGFloat(q) / 4.0
            gc.fill(Path(CGRect(x: gx, y: box.minY, width: hair, height: box.height)), with: .color(graticuleFaint))
        }
        var lastDrawnY: CGFloat = -.greatestFiniteMagnitude
        for tick in Self.gridTicks(lo: lo, hi: hi) {
            let ty = y(tick)
            guard ty > box.minY + 7, ty < box.maxY - 7 else { continue }
            gc.fill(Path(CGRect(x: box.minX, y: ty, width: box.width, height: hair)), with: .color(graticuleFaint))
            if abs(ty - lastDrawnY) >= 13 {
                gc.draw(label(GooseFormat.number(tick) ?? "", inkTertiary), at: CGPoint(x: gutterRightX, y: ty), anchor: .trailing)
                lastDrawnY = ty
            }
        }

        stroke(gc, trace.beats, color: color, lineWidth: lineWidth, maxPoints: maxPoints, x: x, y: y)

        // Honest `> 2.5 s` dropout gap blocks (`instrumentGap` fill + dashed vertical edges, zero synthetic bridge)
        for gap in trace.gaps {
            let x0 = max(x(gap.startOffsetSec), box.minX)
            let x1 = min(max(x(gap.endOffsetSec), x0 + 3), box.maxX)
            let band = CGRect(x: x0, y: box.minY + hair, width: max(x1 - x0, 2), height: max(box.height - hair * 2, 1))
            gc.fill(Path(band), with: .color(gapFill))

            var leftEdge = Path()
            leftEdge.move(to: CGPoint(x: band.minX, y: band.minY))
            leftEdge.addLine(to: CGPoint(x: band.minX, y: band.maxY))
            var rightEdge = Path()
            rightEdge.move(to: CGPoint(x: band.maxX, y: band.minY))
            rightEdge.addLine(to: CGPoint(x: band.maxX, y: band.maxY))
            let dashStyle = StrokeStyle(lineWidth: 1.0, dash: [3, 3])
            gc.stroke(leftEdge, with: .color(theme.color(.contentTertiary).opacity(0.65)), style: dashStyle)
            gc.stroke(rightEdge, with: .color(theme.color(.contentTertiary).opacity(0.65)), style: dashStyle)

            if showGapLabels {
                let text = label(Self.gapLabel(gap), theme.color(.contentPrimary))
                if text.measure(in: size).width + 8 <= band.width {
                    gc.draw(text, at: CGPoint(x: band.midX, y: band.midY), anchor: .center)
                }
            }
        }
    }

    private func drawPlayhead(
        gc: GraphicsContext,
        cx: CGFloat,
        topY: CGFloat,
        bottomY: CGFloat,
        needle: Color
    ) {
        gc.fill(Path(CGRect(x: cx - 0.675, y: topY, width: 1.35, height: max(bottomY - topY, 1))), with: .color(needle))
        var topCap = Path()
        topCap.move(to: CGPoint(x: cx - 4, y: topY))
        topCap.addLine(to: CGPoint(x: cx + 4, y: topY))
        topCap.addLine(to: CGPoint(x: cx, y: topY + 6))
        topCap.closeSubpath()
        gc.fill(topCap, with: .color(needle))

        var botCap = Path()
        botCap.move(to: CGPoint(x: cx - 4, y: bottomY))
        botCap.addLine(to: CGPoint(x: cx + 4, y: bottomY))
        botCap.addLine(to: CGPoint(x: cx, y: bottomY - 6))
        botCap.closeSubpath()
        gc.fill(botCap, with: .color(needle))
    }

    private func drawBeatRing(
        gc: GraphicsContext,
        trace: MicroNightTrace,
        box: CGRect,
        cursorOffsetSec: Double,
        color: Color,
        x: (Double) -> CGFloat
    ) {
        guard let y = trackYMapper(beats: trace.beats, box: box),
              let beat = Self.beat(in: trace, at: cursorOffsetSec) else { return }
        let ring = Path(ellipseIn: CGRect(x: x(beat.offsetSec) - 3.5, y: y(beat.rrMs) - 3.5, width: 7, height: 7))
        gc.fill(ring, with: .color(theme.color(.surfaceInstrument)))
        gc.stroke(ring, with: .color(color), lineWidth: 1.75)
    }

    /// One night's trace. While every beat fits on the plot it is the beats themselves, joined; past that each run is
    /// drawn as its range (the shortest to the longest interval in each slice of time) under a line through the means.
    private func stroke(
        _ gc: GraphicsContext,
        _ beats: [MicroRrBeat],
        color: Color,
        lineWidth: CGFloat,
        maxPoints: Int,
        x: (Double) -> CGFloat,
        y: (Double) -> CGFloat
    ) {
        var line = Path()
        var band = Path()
        let total = beats.count
        for segment in GooseSpacetimeMicroEngine.runs(beats) {
            let budget = GooseSpacetimeMicroEngine.envelopeBudget(runBeats: segment.count, totalBeats: total, maxPoints: maxPoints)
            let buckets = GooseSpacetimeMicroEngine.envelope(segment, maxBuckets: budget)
            guard let first = buckets.first, let last = buckets.last else { continue }
            if buckets.count == 1, first.count == 1 {
                gc.fill(
                    Path(ellipseIn: CGRect(x: x(first.startOffsetSec) - 1, y: y(first.meanMs) - 1, width: 2, height: 2)),
                    with: .color(color)
                )
                continue
            }
            func px(_ bucket: MicroEnvelopeBucket) -> CGFloat {
                bucket == first ? x(bucket.startOffsetSec) : (bucket == last ? x(bucket.endOffsetSec) : x(bucket.midOffsetSec))
            }
            line.move(to: CGPoint(x: px(first), y: y(first.meanMs)))
            for bucket in buckets.dropFirst() { line.addLine(to: CGPoint(x: px(bucket), y: y(bucket.meanMs))) }
            guard buckets.contains(where: { $0.count > 1 }) else { continue }
            band.move(to: CGPoint(x: px(first), y: y(first.highMs)))
            for bucket in buckets.dropFirst() { band.addLine(to: CGPoint(x: px(bucket), y: y(bucket.highMs))) }
            for bucket in buckets.reversed() { band.addLine(to: CGPoint(x: px(bucket), y: y(bucket.lowMs))) }
            band.closeSubpath()
        }
        gc.fill(band, with: .color(color.opacity(0.24)))
        gc.stroke(line, with: .color(color), style: StrokeStyle(lineWidth: lineWidth, lineJoin: .round))
    }

    // MARK: - Geometry (pure)

    /// The measured beat at `offsetSec`: the nearest one, unless the position is inside a gap or more than 2.5 s from
    /// any beat.
    nonisolated static func beat(in trace: MicroNightTrace, at offsetSec: Double) -> MicroRrBeat? {
        let beats = trace.beats
        guard !beats.isEmpty, !trace.isSignalGap(at: offsetSec) else { return nil }
        var lo = 0, hi = beats.count - 1
        while lo < hi {
            let mid = (lo + hi) / 2
            if beats[mid].offsetSec < offsetSec { lo = mid + 1 } else { hi = mid }
        }
        var best = beats[lo]
        if lo > 0, abs(beats[lo - 1].offsetSec - offsetSec) < abs(best.offsetSec - offsetSec) { best = beats[lo - 1] }
        return abs(best.offsetSec - offsetSec) <= GooseSpacetimeMicroEngine.gapThresholdSec ? best : nil
    }

    /// Three round R-R values inside the plotted range.
    nonisolated static func gridTicks(lo: Double, hi: Double) -> [Double] {
        let steps: [Double] = [25, 50, 100, 150, 200, 250, 500]
        let step = steps.first { (hi - lo) / $0 <= 3 } ?? 500
        let first = (lo / step).rounded(.up) * step
        return stride(from: first, through: hi, by: step).prefix(3).map { $0 }
    }

    /// `No signal · 4m 54s` for a minute or more, `gap 3.4 s` under one.
    nonisolated static func gapLabel(_ gap: MicroSignalGap) -> String {
        let seconds = max(gap.endOffsetSec - gap.startOffsetSec, 0)
        guard seconds >= 60 else { return "gap \(GooseFormat.number(seconds, digits: 1) ?? "") s" }
        let whole = Int(seconds.rounded())
        return "No signal · \(whole / 60)m \(String(format: "%02d", whole % 60))s"
    }

    nonisolated static func stageRole(_ stage: MicroSleepStage) -> GooseColorRole {
        switch stage {
        case .deep: .stageDeep
        case .rem: .stageRem
        case .light: .stageLight
        case .awake: .stageAwake
        case .unknown: .stageUnknown
        }
    }

    nonisolated static func formatClearanceNumber(_ value: Double, unit: String) -> String {
        if unit == "%" {
            return GooseFormat.number(value, digits: 2) ?? "0.00"
        }
        return GooseFormat.number(value, digits: value < 1 && value > 0.05 ? 1 : 0) ?? "0"
    }

    /// The one shared `HH:mm` (`GooseAccessibilityFormat.clock`, compiled into the app and the widget).
    nonisolated static func clockHHMM(_ epochSec: Int64, timeZone: TimeZone) -> String {
        GooseAccessibilityFormat.clock(Date(timeIntervalSince1970: TimeInterval(epochSec)), timeZone: timeZone)
    }
}
