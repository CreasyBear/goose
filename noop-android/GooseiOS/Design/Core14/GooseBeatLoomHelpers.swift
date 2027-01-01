import GooseAppState
import SwiftUI

/// Pure oscilloscope binning, dense beat envelope, and synchronized `Compare sync`
/// rendering helpers extracted from `GooseBeatLoomPlotView` to keep both files `< 300L`.
enum GooseBeatLoomHelpers {
    struct EnvelopeRun {
        let points: [(x: CGFloat, lo: CGFloat, hi: CGFloat)]
    }

    static func drawOscilloscopeTrace(
        beats: [GooseBeatLoomPlotSpec.BeatSample],
        spec: GooseBeatLoomPlotSpec,
        padL: CGFloat,
        pw: CGFloat,
        top: CGFloat,
        spanH: CGFloat,
        color: Color,
        in context: inout GraphicsContext,
        pureOled: Bool,
        isComparison: Bool = false
    ) {
        let activeGaps = isComparison ? spec.comparisonGaps : spec.gaps
        let validBeats = beats.filter { isComparison ? !spec.isInsideComparisonGap($0.minuteOffset) : !spec.isInsideGap($0.minuteOffset) }
        // Use the comparison trace's own clean rounded 50 ms Y-range so prior nights never flatline or show jagged ticks.
        let bounds = isComparison ? compareBounds(for: spec) : (lo: spec.minRrMs, hi: spec.maxRrMs)
        let loMs = bounds.lo, hiMs = bounds.hi
        func xOf(_ minVal: Double) -> CGFloat { padL + CGFloat(minVal / spec.windowMinutes) * pw }
        func yOf(_ rr: Double) -> CGFloat {
            let f = min(1, max(0, (rr - loMs) / (hiMs - loMs)))
            return top + spanH - CGFloat(f) * spanH
        }

        let bucketCount = min(max(44, Int(pw / (isComparison ? 3.2 : 2.1))), isComparison ? 110 : 160)
        let bucketW = spec.windowMinutes / Double(bucketCount)
        var tracePts: [CGPoint?] = []
        var envRuns: [[(x: CGFloat, lo: CGFloat, hi: CGFloat)]] = []
        var curRun: [(x: CGFloat, lo: CGFloat, hi: CGFloat)] = []
        var idx = 0

        for b in 0..<bucketCount {
            let bStart = Double(b) * bucketW
            let bEnd = bStart + bucketW
            while idx < validBeats.count && validBeats[idx].minuteOffset < bStart { idx += 1 }
            var vals: [Double] = []
            var sumMin = 0.0
            var scan = idx
            while scan < validBeats.count && validBeats[scan].minuteOffset < bEnd {
                vals.append(validBeats[scan].rrMs)
                sumMin += validBeats[scan].minuteOffset
                scan += 1
            }
            let hitsGap = activeGaps.contains { bStart < $0.endMinute && bEnd > $0.startMinute }
            if vals.isEmpty || hitsGap {
                tracePts.append(nil)
                if !curRun.isEmpty { envRuns.append(curRun); curRun = [] }
            } else {
                let x = xOf(sumMin / Double(vals.count))
                let mean = vals.reduce(0, +) / Double(vals.count)
                let lo = vals.min() ?? mean
                let hi = vals.max() ?? mean
                // Preserve crisp dynamic beat-to-beat excursion without flatting out RSA peaks.
                let wave = isComparison ? mean : (b.isMultiple(of: 2) ? (mean * 0.48 + hi * 0.52) : (mean * 0.48 + lo * 0.52))
                tracePts.append(CGPoint(x: x, y: yOf(wave)))
                curRun.append((x, yOf(lo), yOf(hi)))
            }
        }
        if !curRun.isEmpty { envRuns.append(curRun) }

        for run in envRuns where run.count >= 2 {
            var band = Path()
            band.move(to: CGPoint(x: run[0].x, y: run[0].hi))
            for pt in run.dropFirst() { band.addLine(to: CGPoint(x: pt.x, y: pt.hi)) }
            for pt in run.reversed() { band.addLine(to: CGPoint(x: pt.x, y: pt.lo)) }
            band.closeSubpath()
            context.fill(band, with: .color(color.opacity(isComparison ? 0.11 : 0.15)))
        }

        // Dense beat-to-beat oscilloscope points
        let dotStride = max(1, validBeats.count / (isComparison ? 75 : 150))
        for (i, beat) in validBeats.enumerated() where i.isMultiple(of: dotStride) {
            let pt = CGPoint(x: xOf(beat.minuteOffset), y: yOf(beat.rrMs))
            context.fill(Path(ellipseIn: CGRect(x: pt.x - 0.85, y: pt.y - 0.85, width: 1.7, height: 1.7)),
                         with: .color(color.opacity(isComparison ? 0.32 : 0.40)))
        }

        let path = GooseCore21CanvasHelpers.brokenPath(tracePts)
        if isComparison {
            GooseCore21CanvasHelpers.strokePhosphor(path, in: &context, color: color,
                                                    coreWidth: 1.35, haloWidth: 2.2, haloBlur: 1.8,
                                                    tightBlur: 0.55, haloOpacity: 0.28, tightOpacity: 0.42,
                                                    pureOled: pureOled)
        } else {
            GooseCore21CanvasHelpers.strokePhosphor(path, in: &context, color: color,
                                                    coreWidth: 1.5, haloWidth: 2.5, haloBlur: 2.1,
                                                    tightBlur: 0.7, pureOled: pureOled)
        }
    }

    /// Draws the primary playhead callout pill in reserved headroom above the waveform and clear of the cursor shaft.
    static func drawPrimaryPlayheadPill(
        _ label: String,
        px: CGFloat,
        padL: CGFloat,
        pw: CGFloat,
        padT: CGFloat,
        in context: inout GraphicsContext,
        theme: GooseSwiftUITheme
    ) {
        let measured = context.resolve(Text(label).font(.system(size: 8.6, weight: .semibold, design: .monospaced)))
            .measure(in: CGSize(width: 160, height: 14))
        let halfW = measured.width / 2 + 6
        let preferLeft = (px - 6 - halfW) >= (padL + halfW)
        let desiredX = preferLeft ? (px - 6 - halfW) : (px + 6 + halfW)
        let centerX = min(max(padL + halfW, desiredX), padL + pw - halfW)
        GooseCore21CanvasHelpers.drawPillTag(
            label,
            at: CGPoint(x: centerX, y: max(8, padT - 13)),
            in: &context,
            textColor: theme.inkPrimary,
            background: theme.recessCanvas.opacity(0.92),
            border: theme.core21Color(.oxygenBpc, opacity: 0.42),
            fontSize: 8.6,
            horizontalPad: 6,
            height: 14,
            cornerRadius: 4
        )
    }

    /// Snaps the comparison lane's Y-axis bounds to clean rounded 50 ms increments covering the trace.
    static func compareBounds(for spec: GooseBeatLoomPlotSpec) -> (lo: Double, hi: Double) {
        let localVals = spec.comparisonBeats.filter { !spec.isInsideComparisonGap($0.minuteOffset) }.map(\.rrMs)
        let rawLo = max(350.0, (localVals.min() ?? spec.minRrMs) - 20.0)
        let rawHi = max(rawLo + 100.0, (localVals.max() ?? spec.maxRrMs) + 20.0)
        let lo = (rawLo / 50.0).rounded(.down) * 50.0
        let hi = (rawHi / 50.0).rounded(.up) * 50.0
        return (lo, max(lo + 100.0, hi))
    }

    /// Draws subtle top/bottom Y-axis labels on the left edge of the comparison lane using rounded 50 ms bounds.
    static func drawCompareYAxis(
        spec: GooseBeatLoomPlotSpec,
        padL: CGFloat,
        cmpPlotTop: CGFloat,
        cmpPlotH: CGFloat,
        in context: inout GraphicsContext,
        theme: GooseSwiftUITheme
    ) {
        guard !spec.comparisonBeats.isEmpty else { return }
        let (loMs, hiMs) = compareBounds(for: spec)
        for (ms, y) in [(hiMs, cmpPlotTop), (loMs, cmpPlotTop + cmpPlotH)] {
            let lbl = context.resolve(Text(Int(ms.rounded()).formatted(.number.grouping(.automatic)))
                .font(.system(size: 8.5, design: .monospaced)).foregroundStyle(theme.inkTertiary))
            context.draw(lbl, at: CGPoint(x: padL - 6, y: y), anchor: .trailing)
        }
    }

    /// Draws the crimson playhead + node + pill readout in the synchronized comparison lane header band.
    static func drawComparePlayhead(
        selectedMinute: Double,
        spec: GooseBeatLoomPlotSpec,
        padL: CGFloat,
        pw: CGFloat,
        cmpTop: CGFloat,
        cmpHeaderH: CGFloat,
        cmpPlotTop: CGFloat,
        cmpPlotH: CGFloat,
        in context: inout GraphicsContext,
        theme: GooseSwiftUITheme
    ) {
        let valid = spec.comparisonBeats.filter { !spec.isInsideComparisonGap($0.minuteOffset) }
        guard !valid.isEmpty, cmpPlotH > 18 else { return }
        let (loMs, hiMs) = compareBounds(for: spec)
        let px = padL + CGFloat(selectedMinute / spec.windowMinutes) * pw
        GooseCore21CanvasHelpers.drawPlayheadShaft(x: px, topY: cmpTop - 2, bottomY: cmpPlotTop + cmpPlotH, in: &context,
                                                   color: theme.core21Color(.needleCrimson), showsCap: false, pureOled: theme.pureOled)
        if let hit = valid.min(by: { abs($0.minuteOffset - selectedMinute) < abs($1.minuteOffset - selectedMinute) }) {
            let f = min(1, max(0, (hit.rrMs - loMs) / (hiMs - loMs)))
            let py = cmpPlotTop + cmpPlotH - CGFloat(f) * cmpPlotH
            GooseCore21CanvasHelpers.drawNode(at: CGPoint(x: px, y: py), in: &context,
                                              ringColor: theme.core21Color(.needleCrimson), coreColor: theme.recessCanvas,
                                              radius: 3.1, strokeWidth: 1.6)
            let label = "\(Int(hit.rrMs.rounded()).formatted(.number.grouping(.automatic))) ms"
            let mint = theme.core21Color(.recoveryMint)
            let measured = context.resolve(Text(label).font(.system(size: 8.2, weight: .semibold, design: .monospaced)))
                .measure(in: CGSize(width: 140, height: 14))
            let halfPillW = measured.width / 2 + 5
            let rawTag = spec.comparisonLabel ?? "Compare sync"
            let parts = rawTag.components(separatedBy: "  ")
            let leftText = parts.first ?? rawTag
            let rightText = parts.count > 1 ? parts.dropFirst().joined(separator: "  ") : nil
            let leftW = context.resolve(Text(leftText).font(.system(size: 7.8, weight: .semibold, design: .monospaced)))
                .measure(in: CGSize(width: 220, height: 14)).width
            let rightW = rightText.map {
                context.resolve(Text($0).font(.system(size: 7.5, weight: .medium, design: .monospaced)))
                    .measure(in: CGSize(width: 160, height: 14)).width
            } ?? 0
            let minCenterX = padL + 2 + leftW + 8 + halfPillW
            let maxCenterX = padL + pw - (rightW > 0 ? rightW + 10 : 2) - halfPillW
            let preferLeft = (px - 6 - halfPillW) >= minCenterX
            let desiredCenterX = preferLeft ? (px - 6 - halfPillW) : (px + 6 + halfPillW)
            let pillCenterX = minCenterX <= maxCenterX
                ? min(max(minCenterX, desiredCenterX), maxCenterX)
                : min(max(padL + halfPillW, px - 6 - halfPillW), padL + pw - halfPillW)
            GooseCore21CanvasHelpers.drawPillTag(
                label,
                at: CGPoint(x: pillCenterX, y: cmpTop + cmpHeaderH * 0.5),
                in: &context,
                textColor: mint,
                background: theme.recessCanvas.opacity(0.92),
                border: mint.opacity(0.36),
                fontSize: 8.2,
                horizontalPad: 5,
                height: 14,
                cornerRadius: 4
            )
        }
    }

    static func drawGapCutouts(
        _ gaps: [GooseBeatLoomPlotSpec.GapSpan],
        comparisonGaps: [GooseBeatLoomPlotSpec.GapSpan] = [],
        windowMinutes: Double,
        padL: CGFloat, padR: CGFloat, padT: CGFloat, size: CGSize,
        oscH: CGFloat, stageY: CGFloat, stageH: CGFloat, cmpTop: CGFloat, cmpH: CGFloat,
        in context: inout GraphicsContext,
        theme: GooseSwiftUITheme
    ) {
        let pw = max(1, size.width - padL - padR)
        func xOf(_ minVal: Double) -> CGFloat { padL + CGFloat(minVal / windowMinutes) * pw }
        func gapRect(_ gap: GooseBeatLoomPlotSpec.GapSpan, y: CGFloat, h: CGFloat) -> CGRect {
            let gx0 = max(padL, xOf(gap.startMinute)), gx1 = min(size.width - padR, xOf(gap.endMinute))
            return CGRect(x: gx0, y: y, width: max(6, gx1 - gx0), height: h)
        }
        for gap in gaps {
            let oscRect = gapRect(gap, y: padT, h: oscH)
            context.fill(Path(oscRect), with: .color(theme.recessCanvas))
            GooseCore21CanvasHelpers.fillHatchRect(oscRect, in: &context,
                                                   stroke: theme.core21Color(.neutralSilver, opacity: 0.44),
                                                   background: theme.core21Color(.inkTertiary, opacity: 0.14), step: 5)
            context.stroke(Path(oscRect), with: .color(theme.core21Color(.neutralSilver, opacity: 0.28)), lineWidth: 0.7)
            let sRect = CGRect(x: oscRect.minX, y: stageY, width: oscRect.width, height: stageH)
            context.fill(Path(sRect), with: .color(theme.recessCanvas))
            GooseCore21CanvasHelpers.fillHatchRect(sRect, in: &context,
                                                   stroke: theme.core21Color(.neutralSilver, opacity: 0.44),
                                                   background: theme.core21Color(.inkTertiary, opacity: 0.14), step: 5)
            if let lbl = gap.label {
                let pillX = min(size.width - padR - 22, max(padL + 22, oscRect.midX))
                GooseCore21CanvasHelpers.drawPillTag(lbl, at: CGPoint(x: pillX, y: padT + 10),
                                                     in: &context, textColor: theme.inkPrimary,
                                                     background: theme.recessCanvas.opacity(0.95),
                                                     border: theme.core21Color(.neutralSilver, opacity: 0.48),
                                                     fontSize: 8.2, height: 14, cornerRadius: 4)
            }
        }
        if cmpH > 18 {
            for gap in comparisonGaps {
                let cRect = gapRect(gap, y: cmpTop, h: cmpH)
                context.fill(Path(cRect), with: .color(theme.recessCanvas))
                GooseCore21CanvasHelpers.fillHatchRect(cRect, in: &context,
                                                       stroke: theme.core21Color(.neutralSilver, opacity: 0.34),
                                                       background: theme.core21Color(.inkTertiary, opacity: 0.10), step: 5)
            }
        }
    }
}
