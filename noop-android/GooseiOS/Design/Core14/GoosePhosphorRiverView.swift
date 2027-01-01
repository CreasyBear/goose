import GooseAppState
import SwiftUI

/// Frozen: old callers only, no fixes. New screens use `GooseLevelPlot` and `GooseLane`.
///
/// Dual-mode native exposure plot:
/// - `.phosphorOverlay`: luminous v0.2.2 dual-pass curves over `#040507` glass with `14pt` headroom,
///   vertical `bed` and crimson `now` shafts, hatched unmeasured gap, and zero-level baseline breaks.
/// - `.riverLanes`: stacked individual compound lanes (uncollided zero-overlap view).
/// Pure Cartesian SwiftUI Canvas — zero exposure math, zero DB imports.
public struct GoosePhosphorRiverSpec: Sendable, Equatable {
    public enum DisplayMode: String, CaseIterable, Identifiable, Sendable {
        case phosphorOverlay
        case riverLanes
        public var id: String { rawValue }
    }

    public struct Series: Identifiable, Sendable, Equatable {
        public let id: String; public let label: String
        public let readout: String; public let color: GooseSeriesTint
        /// Normalized `[0...1]` or raw non-negative values sampled across `[0...domainHours]`; `nil` breaks line.
        public let samples: [(hour: Double, value: Double?)]
        /// Visual ceiling fraction (`<= 1.0`) to keep stacked peaks separated in overlay mode.
        public let ceilingFraction: Double

        public init(
            id: String,
            label: String,
            readout: String,
            color: GooseSeriesTint,
            samples: [(hour: Double, value: Double?)],
            ceilingFraction: Double = 0.92
        ) {
            self.id = id; self.label = label
            self.readout = readout; self.color = color
            self.samples = samples; self.ceilingFraction = min(1.0, max(0.25, ceilingFraction))
        }

        public static func == (lhs: Self, rhs: Self) -> Bool {
            lhs.id == rhs.id && lhs.label == rhs.label && lhs.readout == rhs.readout &&
            lhs.color == rhs.color && lhs.ceilingFraction == rhs.ceilingFraction &&
            lhs.samples.count == rhs.samples.count &&
            zip(lhs.samples, rhs.samples).allSatisfy { $0.hour == $1.hour && $0.value == $1.value }
        }
    }

    public let mode: DisplayMode; public let domainHours: Double
    public let nowHour: Double; public let nowLabel: String
    /// False on a day that is over: the whole curve is past, with no now line and no forecast.
    public let showsNow: Bool
    public let bedHour: Double?; public let bedTag: String?
    public let bedAxisLabel: String?; public let gapLabel: String?
    public let axisTicks: [(hour: Double, label: String)]; public let series: [Series]
    public let showsLegend: Bool; public let maxFocusedCurves: Int
    public let omittedSummary: String?; public let spoken: String

    public init(mode: DisplayMode = .phosphorOverlay, domainHours: Double = 24.0, nowHour: Double = 22.5,
                nowLabel: String = "", showsNow: Bool = true, bedHour: Double? = nil, bedTag: String? = nil,
                bedAxisLabel: String? = nil, gapLabel: String? = nil,
                axisTicks: [(hour: Double, label: String)] = [(2, "6 am"), (8, "12 pm"), (14, "6 pm")],
                series: [Series], showsLegend: Bool = true, maxFocusedCurves: Int = 4,
                omittedSummary: String? = nil, spoken: String) {
        self.mode = mode; self.domainHours = max(1, domainHours)
        self.nowHour = min(max(0, nowHour), max(1, domainHours)); self.nowLabel = nowLabel
        self.showsNow = showsNow
        self.bedHour = bedHour; self.bedTag = bedTag; self.bedAxisLabel = bedAxisLabel
        self.gapLabel = gapLabel; self.axisTicks = axisTicks; self.series = series
        self.showsLegend = showsLegend; self.maxFocusedCurves = max(1, maxFocusedCurves)
        self.omittedSummary = omittedSummary; self.spoken = spoken
    }

    public static func == (lhs: Self, rhs: Self) -> Bool {
        lhs.mode == rhs.mode && lhs.domainHours == rhs.domainHours && lhs.nowHour == rhs.nowHour &&
        lhs.nowLabel == rhs.nowLabel && lhs.showsNow == rhs.showsNow && lhs.bedHour == rhs.bedHour && lhs.bedTag == rhs.bedTag &&
        lhs.bedAxisLabel == rhs.bedAxisLabel && lhs.gapLabel == rhs.gapLabel &&
        lhs.showsLegend == rhs.showsLegend && lhs.maxFocusedCurves == rhs.maxFocusedCurves &&
        lhs.omittedSummary == rhs.omittedSummary && lhs.spoken == rhs.spoken &&
        lhs.series == rhs.series && lhs.axisTicks.count == rhs.axisTicks.count &&
        zip(lhs.axisTicks, rhs.axisTicks).allSatisfy { $0.hour == $1.hour && $0.label == $1.label }
    }
}

public struct GoosePhosphorRiverView: View {
    @Environment(\.gooseCoreTheme) private var theme
    private let spec: GoosePhosphorRiverSpec
    private let height: CGFloat
    @State private var pinnedHour: Double?

    public init(spec: GoosePhosphorRiverSpec, height: CGFloat = 196) {
        self.spec = spec; self.height = height
    }

    private var spokenLabel: String {
        guard let pinnedHour else { return spec.spoken }
        let h = Int(pinnedHour)
        let m = Int(((pinnedHour - Double(h)) * 60).rounded())
        return "\(spec.spoken). Pinned at +\(String(format: "%d:%02d", h, m))"
    }

    public var body: some View {
        let selection = GoosePhosphorRiverHelpers.focusSelection(
            from: spec.series, maxFocusedCurves: spec.maxFocusedCurves)
        let omittedLine = GoosePhosphorRiverHelpers.omittedCaption(
            explicit: spec.omittedSummary, omitted: selection.omitted)
        VStack(alignment: .leading, spacing: 8) {
            if spec.showsLegend && spec.mode == .phosphorOverlay {
                legend(selection.focused)
            }
            GooseSurface(tier: .graphCanvas, wash: .none, cornerMark: false, cornerRadius: GooseRadius.coreField) {
                GeometryReader { proxy in
                    Canvas { context, size in
                        switch spec.mode {
                        case .phosphorOverlay:
                            drawOverlay(series: selection.focused, context: &context, size: size)
                        case .riverLanes:
                            GoosePhosphorRiverHelpers.drawRiverLanes(
                                spec: spec, series: selection.focused,
                                context: &context, size: size, theme: theme
                            )
                        }
                        if let pinnedHour, spec.mode == .phosphorOverlay {
                            let padL: CGFloat = 14, padR: CGFloat = 14, padT: CGFloat = 28, padB: CGFloat = 28
                            let pw = max(1, size.width - padL - padR)
                            let px = padL + CGFloat(min(max(0, pinnedHour / spec.domainHours), 1)) * pw
                            var shaft = Path()
                            shaft.move(to: CGPoint(x: px, y: padT - 6))
                            shaft.addLine(to: CGPoint(x: px, y: size.height - padB))
                            context.stroke(shaft, with: .color(theme.inkPrimary.opacity(0.65)),
                                           style: StrokeStyle(lineWidth: 1, dash: [2, 2]))
                        }
                    }
                    .contentShape(Rectangle())
                    .onTapGesture { location in
                        let padL: CGFloat = 14, padR: CGFloat = 14
                        let pw = max(1, proxy.size.width - padL - padR)
                        let hour = Double(min(max(0, (location.x - padL) / pw), 1)) * spec.domainHours
                        if let existing = pinnedHour, abs(existing - hour) < spec.domainHours * 0.06 {
                            pinnedHour = nil
                        } else {
                            pinnedHour = hour
                        }
                    }
                }
                .frame(maxWidth: .infinity)
                .frame(height: height)
                .background(spec.mode == .phosphorOverlay ? theme.recessCanvas : theme.obsidianGraph)
            }
            if let omittedLine {
                Text(omittedLine)
                    .font(.system(size: 10, weight: .medium, design: .monospaced))
                    .foregroundStyle(theme.inkTertiary)
                    .lineLimit(1)
                    .padding(.horizontal, 2)
            }
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(spokenLabel)
    }

    private func legend(_ items: [GoosePhosphorRiverSpec.Series]) -> some View {
        Group {
            if items.count <= 2 {
                HStack(spacing: 12) { ForEach(items) { legendItem($0) } }
            } else {
                LazyVGrid(columns: [GridItem(.flexible(), alignment: .leading),
                                    GridItem(.flexible(), alignment: .leading)], spacing: 4) {
                    ForEach(items) { legendItem($0) }
                }
            }
        }
        .padding(.horizontal, 2)
    }

    private func legendItem(_ item: GoosePhosphorRiverSpec.Series) -> some View {
        let hue = item.color
        return HStack(spacing: 4) {
            Circle().fill(theme.color(hue)).frame(width: 6, height: 6)
                .shadow(color: theme.pureOled ? .clear : theme.color(hue, opacity: 0.7), radius: 2.5)
            Text(item.label).foregroundStyle(theme.inkSecondary).lineLimit(1)
            Text(item.readout).foregroundStyle(theme.inkTertiary).lineLimit(1).minimumScaleFactor(0.8)
        }
        .font(.system(size: 10, weight: .medium, design: .monospaced))
    }

    private func drawOverlay(series: [GoosePhosphorRiverSpec.Series], context: inout GraphicsContext, size: CGSize) {
        let padL: CGFloat = 14, padR: CGFloat = 14, padT: CGFloat = 28, padB: CGFloat = 28
        let pw = max(1, size.width - padL - padR), ph = max(1, size.height - padT - padB), baseY = padT + ph
        func xOf(_ hr: Double) -> CGFloat { padL + CGFloat(hr / spec.domainHours) * pw }
        context.fill(Path(CGRect(origin: .zero, size: size)), with: .color(theme.recessCanvas))
        for frac in [0.25, 0.55, 0.85] as [CGFloat] {
            var rule = Path(); let y = padT + ph * frac
            rule.move(to: CGPoint(x: padL, y: y)); rule.addLine(to: CGPoint(x: size.width - padR, y: y))
            context.stroke(rule, with: .color(Color.white.opacity(0.045)), lineWidth: 1)
        }
        // Subtle projected-window tint past `nowHour` (future time is not an off-wrist gap)
        let xNow = xOf(spec.nowHour)
        let gapRect = CGRect(x: xNow, y: padT - 6, width: max(0, size.width - padR - xNow), height: ph + 6)
        context.fill(Path(gapRect), with: .color(Color.white.opacity(0.025)))
        if spec.series.count > 1 {
            context.draw(context.resolve(Text("Normalized % peak").font(.system(size: 7.4, design: .monospaced))
                .foregroundStyle(theme.inkTertiary.opacity(0.75))), at: CGPoint(x: padL, y: padT - 10), anchor: .leading)
        }

        // Luminous bed shaft
        if let bedHour = spec.bedHour {
            let xBed = xOf(bedHour)
            var shaft = Path(); shaft.move(to: CGPoint(x: xBed, y: padT - 12)); shaft.addLine(to: CGPoint(x: xBed, y: baseY))
            GooseCore21CanvasHelpers.strokePhosphor(shaft, in: &context, color: theme.core21Color(.melatoninLavender),
                                                    coreWidth: 1.1, haloWidth: 2.6, haloBlur: 3.0, tightBlur: 0.8,
                                                    haloOpacity: 0.30, tightOpacity: 0.35, dash: [3, 3], pureOled: theme.pureOled)
            if let bedTag = spec.bedTag {
                let nowPillX = min(size.width - 24, xNow - 1)
                let bedPillX = abs(xBed - nowPillX) < 62 ? max(46, min(xBed, nowPillX - 62)) : xBed
                GooseCore21CanvasHelpers.drawPillTag(bedTag, at: CGPoint(x: bedPillX, y: 10), in: &context,
                                                     textColor: theme.core21Color(.melatoninLavender),
                                                     background: theme.recessCanvas.opacity(0.90),
                                                     border: theme.core21Color(.melatoninLavender, opacity: 0.42))
            }
            if let bedAxis = spec.bedAxisLabel, abs(xBed - xNow) >= 44 {
                let lbl = context.resolve(Text(bedAxis).font(.system(size: 9.2, weight: .semibold, design: .monospaced))
                    .foregroundStyle(theme.core21Color(.melatoninLavender)))
                context.draw(lbl, at: CGPoint(x: xBed, y: size.height - 10), anchor: .center)
            }
        }

        // Dual-pass phosphor curves split strictly at `nowHour`: solid measured past, dashed projected future
        let usableH = max(1, ph - 14)
        for item in series {
            let peak = max(item.samples.compactMap(\.value).max() ?? 0, 1e-9)
            let hue = theme.color(item.color)
            func yVal(_ v: Double) -> CGFloat { baseY - CGFloat(v / peak) * (usableH * CGFloat(item.ceilingFraction)) }
            let pastPts: [CGPoint?] = item.samples.filter { $0.hour <= spec.nowHour + 0.001 }.map { s in
                guard let v = s.value, v.isFinite, v > 0 else { return nil }
                return CGPoint(x: min(xNow, xOf(s.hour)), y: yVal(v))
            }
            let pastSegs = GooseCore21CanvasHelpers.brokenSegments(pastPts)
            for (segIdx, segment) in pastSegs.enumerated() {
                let line = GooseCore21CanvasHelpers.brokenPath(segment.map { Optional($0) })
                context.fill(GooseCore21CanvasHelpers.areaPath(segment, baselineY: baseY), with: .linearGradient(
                    Gradient(colors: [hue.opacity(0.22), hue.opacity(0.03), .clear]),
                    startPoint: CGPoint(x: 0, y: padT), endPoint: CGPoint(x: 0, y: baseY)))
                GooseCore21CanvasHelpers.strokePhosphor(line, in: &context, color: hue, coreWidth: 1.75, pureOled: theme.pureOled)
                if segIdx == pastSegs.count - 1, let end = segment.last {
                    GooseCore21CanvasHelpers.drawNode(at: end, in: &context, ringColor: theme.recessCanvas,
                                                      coreColor: hue, radius: series.count > 4 ? 2.5 : 3.2, strokeWidth: 0.9)
                }
            }
            let futureSamples = item.samples.filter { $0.hour >= spec.nowHour - 0.05 }
            if spec.showsNow, futureSamples.count >= 2 && (futureSamples.last?.hour ?? 0) > spec.nowHour + 2.0 {
                let fPts: [CGPoint?] = futureSamples.map { s in
                    guard let v = s.value, v.isFinite, v > 0 else { return nil }
                    return CGPoint(x: xOf(s.hour), y: yVal(v))
                }
                context.stroke(GooseCore21CanvasHelpers.brokenPath(fPts), with: .color(hue.opacity(0.62)),
                               style: StrokeStyle(lineWidth: 1.3, lineCap: .round, dash: [4, 4]))
            }
        }
        // Crimson `now` shaft on top + `NOW` pill + `02:30` anchored directly beneath `xNow`
        if spec.showsNow {
            GooseCore21CanvasHelpers.drawPlayheadShaft(x: xNow, topY: padT - 10, bottomY: baseY, in: &context,
                                                       color: theme.core21Color(.needleCrimson), pureOled: theme.pureOled)
            let nowPillX = min(size.width - padR - 18, max(padL + 18, xNow))
            GooseCore21CanvasHelpers.drawPillTag("NOW", at: CGPoint(x: nowPillX, y: 10), in: &context,
                                                 textColor: theme.core21Color(.needleCrimson),
                                                 background: theme.recessCanvas.opacity(0.92),
                                                 border: theme.core21Color(.needleCrimson, opacity: 0.55), fontSize: 8.4)
        }
        for tick in spec.axisTicks {
            let lbl = context.resolve(Text(tick.label).font(.system(size: 9.5, design: .monospaced)).foregroundStyle(theme.inkTertiary))
            context.draw(lbl, at: CGPoint(x: xOf(tick.hour), y: size.height - 10), anchor: .center)
        }
        if spec.showsNow {
            let nowAxisX = min(size.width - padR - 16, max(padL + 18, xNow))
            let nowAxis = context.resolve(Text(spec.nowLabel).font(.system(size: 9.2, weight: .semibold, design: .monospaced))
                .foregroundStyle(theme.core21Color(.needleCrimson)))
            context.draw(nowAxis, at: CGPoint(x: nowAxisX, y: size.height - 10), anchor: .center)
        }
        if let gapLabel = spec.gapLabel, gapRect.width > 18 {
            let gPillX = min(size.width - padR - 14, max(xNow + 16, gapRect.midX))
            GooseCore21CanvasHelpers.drawPillTag(gapLabel, at: CGPoint(x: gPillX, y: padT + 30), in: &context,
                                                 textColor: theme.inkSecondary,
                                                 background: theme.recessCanvas.opacity(0.94),
                                                 border: theme.core21Color(.neutralSilver, opacity: 0.44),
                                                 fontSize: 7.8, height: 14, cornerRadius: 4)
        }
    }
}

#Preview("GoosePhosphorRiverView") {
    let samples: [(Double, Double?)] = stride(from: 0.0, through: 22.5, by: 0.5).map { h in
        (h, h < 3 ? 0.08 : 0.25 + 0.65 * abs(sin(h * 0.24)))
    }
    GoosePhosphorRiverView(spec: GoosePhosphorRiverSpec(
        nowHour: 22.5, nowLabel: "02:30", bedHour: 19.0, bedTag: "bed · — mg", bedAxisLabel: "23:00",
        series: [.init(id: "caf", label: "Caffeine", readout: "42.2 mg", color: GooseSeriesTint(role: .textTertiary, compoundSlot: 0), samples: samples)],
        spoken: "Active exposure curves"
    ))
    .padding()
    .background(Core21Color.obsidianGraph.color)
}
