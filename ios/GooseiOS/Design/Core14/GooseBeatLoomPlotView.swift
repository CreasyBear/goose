import GooseAppState
import SwiftUI

/// 1-hour R-R oscilloscope with glowing cyan trace, `>2.5s` diagonal hatch gap breaks (never bridged),
/// crimson `#FF453A` playhead, synchronized 30s `Awake / REM / Light / Deep` stage ribbon, and optional
/// comparison lane. Pure Cartesian SwiftUI Canvas — zero DB imports, zero exposure math.
public struct GooseBeatLoomPlotSpec: Sendable, Equatable {
    public enum SleepStage: String, Sendable, Equatable {
        case awake = "Awake"
        case rem = "REM"
        case light = "Light"
        case deep = "Deep"

        var label: String { rawValue }

        var color: Core21Color {
            switch self {
            case .awake: .caffeineAmber
            case .rem: .oxygenBpc
            case .light: .neutralSilver
            case .deep: .sleepPeriwinkle
            }
        }
        public var fillOpacity: Double {
            switch self {
            case .awake: 0.56
            case .rem: 0.58
            case .light: 0.34
            case .deep: 0.60
            }
        }
    }

    public struct BeatSample: Sendable, Equatable {
        public let minuteOffset: Double
        public let rrMs: Double
        public init(minuteOffset: Double, rrMs: Double) { self.minuteOffset = minuteOffset; self.rrMs = rrMs }
    }

    public struct GapSpan: Sendable, Equatable {
        public let startMinute: Double
        public let endMinute: Double
        public let label: String?
        public init(startMinute: Double, endMinute: Double, label: String? = nil) { self.startMinute = startMinute; self.endMinute = endMinute; self.label = label }
    }

    public struct StageSegment: Sendable, Equatable {
        public let startMinute: Double
        public let endMinute: Double
        public let stage: SleepStage
        public init(startMinute: Double, endMinute: Double, stage: SleepStage) { self.startMinute = startMinute; self.endMinute = endMinute; self.stage = stage }
    }

    public let windowMinutes: Double
    public let minRrMs: Double
    public let maxRrMs: Double
    public let beats: [BeatSample]
    public let comparisonBeats: [BeatSample]
    public let gaps: [GapSpan]
    public let comparisonGaps: [GapSpan]
    public let stages: [StageSegment]
    public let selectedMinute: Double?
    public let selectedLabel: String?
    public let comparisonLabel: String?
    public let axisLabels: [(minute: Double, label: String)]
    public let spoken: String
    public init(
        windowMinutes: Double = 60.0,
        minRrMs: Double = 700.0,
        maxRrMs: Double = 1400.0,
        beats: [BeatSample],
        comparisonBeats: [BeatSample] = [],
        gaps: [GapSpan] = [],
        comparisonGaps: [GapSpan] = [],
        stages: [StageSegment] = [],
        selectedMinute: Double? = nil,
        selectedLabel: String? = nil,
        comparisonLabel: String? = nil,
        axisLabels: [(minute: Double, label: String)] = [],
        spoken: String
    ) {
        self.windowMinutes = max(1, windowMinutes)
        self.minRrMs = minRrMs
        self.maxRrMs = max(minRrMs + 50, maxRrMs)
        self.beats = beats
        self.comparisonBeats = comparisonBeats
        self.gaps = gaps
        self.comparisonGaps = comparisonGaps
        self.stages = stages
        self.selectedMinute = selectedMinute
        self.selectedLabel = selectedLabel
        self.comparisonLabel = comparisonLabel
        self.axisLabels = axisLabels
        self.spoken = spoken
    }

    public static func == (lhs: Self, rhs: Self) -> Bool {
        lhs.windowMinutes == rhs.windowMinutes && lhs.minRrMs == rhs.minRrMs && lhs.maxRrMs == rhs.maxRrMs &&
        lhs.beats == rhs.beats && lhs.comparisonBeats == rhs.comparisonBeats && lhs.gaps == rhs.gaps &&
        lhs.comparisonGaps == rhs.comparisonGaps && lhs.stages == rhs.stages && lhs.selectedMinute == rhs.selectedMinute &&
        lhs.selectedLabel == rhs.selectedLabel && lhs.comparisonLabel == rhs.comparisonLabel &&
        lhs.spoken == rhs.spoken && lhs.axisLabels.count == rhs.axisLabels.count &&
        zip(lhs.axisLabels, rhs.axisLabels).allSatisfy { $0.minute == $1.minute && $0.label == $1.label }
    }

    public func isInsideGap(_ minute: Double) -> Bool {
        gaps.contains { minute > $0.startMinute && minute < $0.endMinute }
    }

    public func isInsideComparisonGap(_ minute: Double) -> Bool {
        comparisonGaps.contains { minute > $0.startMinute && minute < $0.endMinute }
    }
}

public struct GooseBeatLoomPlotView: View {
    @Environment(\.gooseCoreTheme) private var theme
    private let spec: GooseBeatLoomPlotSpec
    private let height: CGFloat
    private let onScrubMinute: ((Double?) -> Void)?
    public init(spec: GooseBeatLoomPlotSpec, height: CGFloat = 216, onScrubMinute: ((Double?) -> Void)? = nil) {
        self.spec = spec
        self.height = height
        self.onScrubMinute = onScrubMinute
    }

    public var body: some View {
        GooseSurface(tier: .graphCanvas, wash: .none, cornerMark: false, cornerRadius: GooseRadius.coreField) {
            GeometryReader { geo in
                Canvas { context, size in
                    drawOscilloscope(context: &context, size: size)
                }
                .contentShape(Rectangle())
                .gooseScrub(isEnabled: onScrubMinute != nil, onChanged: { location in
                    guard let onScrubMinute else { return }
                    let padL: CGFloat = 34, padR: CGFloat = 10
                    let w = max(1, geo.size.width - padL - padR)
                    let frac = min(1, max(0, (location.x - padL) / w))
                    onScrubMinute(Double(frac) * spec.windowMinutes)
                }, onEnded: { _ in
                    onScrubMinute?(nil)
                })
            }
            .frame(maxWidth: .infinity)
            .frame(height: height)
            .background(theme.recessCanvas)
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(spec.spoken)
    }

    private func drawOscilloscope(context: inout GraphicsContext, size: CGSize) {
        let hasSelLabel = spec.selectedLabel != nil
        let padL: CGFloat = 40, padR: CGFloat = 12, padT: CGFloat = hasSelLabel ? 24 : 16
        let pw = max(1, size.width - padL - padR)
        let hasCompare = !spec.comparisonBeats.isEmpty
        let oscH: CGFloat = hasCompare ? size.height * (hasSelLabel ? 0.40 : 0.42) : max(70, size.height - (hasSelLabel ? 86 : 78))
        let stageY = padT + oscH + 9
        let stageH: CGFloat = 22
        let cmpTop = stageY + stageH + 7
        let cmpH: CGFloat = max(0, size.height - cmpTop - 20)
        let cmpHeaderH: CGFloat = hasCompare ? 20 : 0
        let cmpPlotTop = cmpTop + cmpHeaderH
        let cmpPlotH: CGFloat = max(0, cmpH - cmpHeaderH)

        func xOf(_ minVal: Double) -> CGFloat { padL + CGFloat(minVal / spec.windowMinutes) * pw }
        func yOf(_ rr: Double, top: CGFloat, spanH: CGFloat) -> CGFloat {
            let f = min(1, max(0, (rr - spec.minRrMs) / (spec.maxRrMs - spec.minRrMs)))
            return top + spanH - CGFloat(f) * spanH
        }

        context.fill(Path(CGRect(origin: .zero, size: size)), with: .color(theme.recessCanvas))

        // Horizontal ms hairlines rounded to clean 50/100/200 ms steps covering the full upper ceiling (e.g. 1,300)
        let span = spec.maxRrMs - spec.minRrMs
        let tickStep: Double = span >= 650 ? 200 : (span >= 320 ? 100 : 50)
        var ticks: [Double] = []
        var cur = (spec.minRrMs / tickStep).rounded(.up) * tickStep
        while cur <= spec.maxRrMs + 0.01 && ticks.count < 7 { ticks.append(cur); cur += tickStep }
        if ticks.isEmpty { ticks = [spec.minRrMs, (spec.minRrMs + spec.maxRrMs) / 2, spec.maxRrMs] }
        for ms in ticks {
            let y = yOf(ms, top: padT, spanH: oscH)
            var rule = Path(); rule.move(to: CGPoint(x: padL, y: y)); rule.addLine(to: CGPoint(x: size.width - padR, y: y))
            context.stroke(rule, with: .color(Color.white.opacity(0.055)), lineWidth: 1)
            let lbl = context.resolve(Text(Int(ms.rounded()).formatted(.number.grouping(.automatic)))
                .font(.system(size: 9, design: .monospaced)).foregroundStyle(theme.inkTertiary))
            context.draw(lbl, at: CGPoint(x: padL - 6, y: y), anchor: .trailing)
        }
        // Dense beat-to-beat oscilloscope envelope + smooth luminous cyan wave (strictly split across gaps)
        let gapThresholdMin = 2.5 / 60.0, cyan = theme.core21Color(.oxygenBpc)
        GooseBeatLoomHelpers.drawOscilloscopeTrace(
            beats: spec.beats, spec: spec, padL: padL, pw: pw, top: padT, spanH: oscH,
            color: cyan, in: &context, pureOled: theme.pureOled
        )

        // Synchronized 30s stage ribbon
        for seg in spec.stages {
            let sx = xOf(seg.startMinute), sw = max(1, xOf(seg.endMinute) - sx)
            let rect = CGRect(x: sx, y: stageY, width: sw, height: stageH)
            context.fill(Path(roundedRect: rect, cornerRadius: 3), with: .color(theme.core21Color(seg.stage.color, opacity: seg.stage.fillOpacity)))
            if sw > 24 {
                let stageTitle = seg.stage.label
                let lbl = context.resolve(Text(stageTitle).font(.system(size: 8.6, weight: .semibold)).foregroundStyle(theme.inkPrimary))
                context.draw(lbl, at: CGPoint(x: rect.midX, y: rect.midY), anchor: .center)
            }
        }

        // Synchronized Yesterday `Compare sync` dual-waveform lane (20pt header band reserved above curve)
        if hasCompare && cmpPlotH > 18 {
            let cmpColor = theme.core21Color(.recoveryMint)
            GooseBeatLoomHelpers.drawOscilloscopeTrace(
                beats: spec.comparisonBeats, spec: spec, padL: padL, pw: pw, top: cmpPlotTop, spanH: cmpPlotH,
                color: cmpColor, in: &context, pureOled: theme.pureOled, isComparison: true
            )
            GooseBeatLoomHelpers.drawCompareYAxis(
                spec: spec, padL: padL, cmpPlotTop: cmpPlotTop, cmpPlotH: cmpPlotH, in: &context, theme: theme
            )
            let rawTag = spec.comparisonLabel ?? "Compare sync"
            let parts = rawTag.components(separatedBy: "  ")
            let leftTag = parts.first ?? rawTag
            let rightTag = parts.count > 1 ? parts.dropFirst().joined(separator: "  ") : nil
            let headerY = cmpTop + cmpHeaderH * 0.5
            context.draw(context.resolve(Text(leftTag).font(.system(size: 7.8, weight: .semibold, design: .monospaced))
                .foregroundStyle(cmpColor.opacity(0.92))), at: CGPoint(x: padL + 2, y: headerY), anchor: .leading)
            if let rightTag {
                context.draw(context.resolve(Text(rightTag).font(.system(size: 7.5, weight: .medium, design: .monospaced))
                    .foregroundStyle(cmpColor.opacity(0.76))), at: CGPoint(x: size.width - padR - 2, y: headerY), anchor: .trailing)
            }
        }

        // Hatched >2.5s gaps drawn LAST over obsidian cutout: Today's gaps stay on Today/stages, Yesterday's on compare.
        GooseBeatLoomHelpers.drawGapCutouts(
            spec.gaps, comparisonGaps: spec.comparisonGaps, windowMinutes: spec.windowMinutes, padL: padL, padR: padR, padT: padT,
            size: size, oscH: oscH, stageY: stageY, stageH: stageH, cmpTop: cmpPlotTop, cmpH: cmpPlotH,
            in: &context, theme: theme
        )

        // Crimson playhead + node
        if let selMin = spec.selectedMinute {
            let px = xOf(selMin)
            GooseCore21CanvasHelpers.drawPlayheadShaft(x: px, topY: padT - 4, bottomY: stageY + stageH + 2, in: &context,
                                                       color: theme.core21Color(.needleCrimson), showsCap: false, pureOled: theme.pureOled)
            if !spec.isInsideGap(selMin),
               let hit = spec.beats.filter({ !spec.isInsideGap($0.minuteOffset) && abs($0.minuteOffset - selMin) <= gapThresholdMin })
                   .min(by: { abs($0.minuteOffset - selMin) < abs($1.minuteOffset - selMin) }) {
                let py = yOf(hit.rrMs, top: padT, spanH: oscH)
                GooseCore21CanvasHelpers.drawNode(at: CGPoint(x: px, y: py), in: &context,
                                                  ringColor: theme.core21Color(.needleCrimson), coreColor: theme.recessCanvas,
                                                  radius: 3.6, strokeWidth: 1.8)
            }
            if let label = spec.selectedLabel {
                GooseBeatLoomHelpers.drawPrimaryPlayheadPill(
                    label, px: px, padL: padL, pw: pw, padT: padT, in: &context, theme: theme
                )
            }
            if hasCompare {
                GooseBeatLoomHelpers.drawComparePlayhead(
                    selectedMinute: selMin, spec: spec, padL: padL, pw: pw,
                    cmpTop: cmpTop, cmpHeaderH: cmpHeaderH, cmpPlotTop: cmpPlotTop, cmpPlotH: cmpPlotH,
                    in: &context, theme: theme
                )
            }
        }

        for tick in spec.axisLabels {
            let anchor: UnitPoint = tick.minute <= 0 ? .leading : (tick.minute >= spec.windowMinutes ? .trailing : .center)
            let lbl = context.resolve(Text(tick.label).font(.system(size: 9, design: .monospaced)).foregroundStyle(theme.inkTertiary))
            context.draw(lbl, at: CGPoint(x: xOf(tick.minute), y: size.height - 9), anchor: anchor)
        }
    }
}

#Preview("GooseBeatLoomPlotView") {
    let beats = (0..<64).map { i in
        GooseBeatLoomPlotSpec.BeatSample(minuteOffset: Double(i) * 0.8, rrMs: 1040 + 135 * sin(Double(i) * 0.19))
    }
    GooseBeatLoomPlotView(spec: GooseBeatLoomPlotSpec(
        beats: beats,
        gaps: [.init(startMinute: 51.25, endMinute: 60.0, label: "8:45")],
        stages: [.init(startMinute: 0, endMinute: 18, stage: .deep), .init(startMinute: 18, endMinute: 38, stage: .rem),
                 .init(startMinute: 38, endMinute: 51.25, stage: .light)],
        selectedMinute: 38.4, selectedLabel: "1,256 ms",
        spoken: "One hour beat interval oscilloscope"
    ))
    .padding()
    .background(Core21Color.obsidianGraph.color)
}
