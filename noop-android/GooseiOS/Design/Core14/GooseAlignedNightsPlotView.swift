import GooseAppState
import SwiftUI

/// 21-night luminous periwinkle spaghetti fan aligned at `0h` sleep onset with crisp white latest trace
/// and glowing yellow HR nadir ring + pill readout (`-3h / 0h / +8h` cleanly inset).
/// Pure Cartesian SwiftUI Canvas — zero DB imports, zero exposure math.
public struct GooseAlignedNightsPlotSpec: Sendable, Equatable {
    public let minRelativeHours: Double
    public let maxRelativeHours: Double
    public let minBpm: Double
    public let maxBpm: Double
    public let yAxisTicks: [Int]
    public let historicalCurves: [[Double?]]
    public let latestCurve: [Double?]
    public let nadirRelativeHours: Double?
    public let nadirBpm: Double?
    public let nadirPillText: String?
    public let spoken: String

    public init(
        minRelativeHours: Double = -3.0,
        maxRelativeHours: Double = 8.0,
        minBpm: Double = 40.0,
        maxBpm: Double = 85.0,
        yAxisTicks: [Int] = [40, 55, 70, 85],
        historicalCurves: [[Double?]],
        latestCurve: [Double?],
        nadirRelativeHours: Double? = nil,
        nadirBpm: Double? = nil,
        nadirPillText: String? = nil,
        spoken: String
    ) {
        self.minRelativeHours = minRelativeHours
        self.maxRelativeHours = max(minRelativeHours + 1, maxRelativeHours)
        self.minBpm = minBpm
        self.maxBpm = max(minBpm + 1, maxBpm)
        self.yAxisTicks = yAxisTicks
        self.historicalCurves = historicalCurves
        self.latestCurve = latestCurve
        self.nadirRelativeHours = nadirRelativeHours
        self.nadirBpm = nadirBpm
        self.nadirPillText = nadirPillText
        self.spoken = spoken
    }
}

public struct GooseAlignedNightsPlotView: View {
    @Environment(\.gooseCoreTheme) private var theme
    private let spec: GooseAlignedNightsPlotSpec
    private let height: CGFloat

    public init(spec: GooseAlignedNightsPlotSpec, height: CGFloat = 216) {
        self.spec = spec
        self.height = height
    }

    public var body: some View {
        GooseSurface(tier: .graphCanvas, wash: .none, cornerMark: false, cornerRadius: GooseRadius.coreField) {
            Canvas { context, size in
                drawPlot(context: &context, size: size)
            }
            .frame(maxWidth: .infinity)
            .frame(height: height)
            .background(theme.recessCanvas)
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(spec.spoken)
    }

    private func drawPlot(context: inout GraphicsContext, size: CGSize) {
        let padL: CGFloat = 18, padR: CGFloat = 34, padT: CGFloat = 24, padB: CGFloat = 24
        let pw = max(1, size.width - padL - padR)
        let ph = max(1, size.height - padT - padB)
        let hSpan = spec.maxRelativeHours - spec.minRelativeHours
        let ySpan = spec.maxBpm - spec.minBpm

        func xOf(_ hr: Double) -> CGFloat { padL + CGFloat((hr - spec.minRelativeHours) / hSpan) * pw }
        func yOf(_ bpm: Double) -> CGFloat {
            let clamped = min(spec.maxBpm, max(spec.minBpm, bpm))
            return padT + ph - CGFloat((clamped - spec.minBpm) / ySpan) * ph
        }

        context.fill(Path(CGRect(origin: .zero, size: size)), with: .color(theme.recessCanvas))

        // Horizontal BPM hairlines + right axis ticks + bpm unit clear of top tick
        let unitLbl = context.resolve(Text("bpm").font(.system(size: 8.2, design: .monospaced)).foregroundStyle(theme.inkTertiary))
        context.draw(unitLbl, at: CGPoint(x: size.width - padR + 6, y: 10), anchor: .leading)
        for bpm in spec.yAxisTicks {
            let y = yOf(Double(bpm))
            var rule = Path(); rule.move(to: CGPoint(x: padL, y: y)); rule.addLine(to: CGPoint(x: size.width - padR, y: y))
            context.stroke(rule, with: .color(Color.white.opacity(0.055)), lineWidth: 1)
            let lbl = context.resolve(Text("\(bpm)").font(.system(size: 9.5, design: .monospaced)).foregroundStyle(theme.inkTertiary))
            context.draw(lbl, at: CGPoint(x: size.width - padR + 6, y: y), anchor: .leading)
        }
        // Compact Latest / Usual legend at top-left
        var legLatest = Path(); legLatest.move(to: CGPoint(x: padL + 2, y: 10)); legLatest.addLine(to: CGPoint(x: padL + 14, y: 10))
        context.stroke(legLatest, with: .color(theme.inkPrimary), style: StrokeStyle(lineWidth: 2.0, lineCap: .round))
        context.draw(context.resolve(Text("Latest").font(.system(size: 8.4, weight: .semibold)).foregroundStyle(theme.inkSecondary)),
                     at: CGPoint(x: padL + 18, y: 10), anchor: .leading)
        var legUsual = Path(); legUsual.move(to: CGPoint(x: padL + 54, y: 10)); legUsual.addLine(to: CGPoint(x: padL + 66, y: 10))
        context.stroke(legUsual, with: .color(theme.core21Color(.sleepPeriwinkle, opacity: 0.72)), style: StrokeStyle(lineWidth: 1.4, lineCap: .round))
        context.draw(context.resolve(Text("Usual").font(.system(size: 8.4)).foregroundStyle(theme.inkTertiary)),
                     at: CGPoint(x: padL + 70, y: 10), anchor: .leading)

        // `0h` Sleep Onset dashed vertical rail
        let x0 = xOf(0.0)
        var rail = Path(); rail.move(to: CGPoint(x: x0, y: padT)); rail.addLine(to: CGPoint(x: x0, y: padT + ph))
        context.stroke(rail, with: .color(theme.core21Color(.sleepPeriwinkle, opacity: 0.72)),
                       style: StrokeStyle(lineWidth: 1.2, dash: [3, 3]))

        // Historical 21-night periwinkle spaghetti fan
        let fanColor = theme.core21Color(.sleepPeriwinkle, opacity: 0.28)
        for curve in spec.historicalCurves {
            guard curve.count >= 2 else { continue }
            let pts: [CGPoint?] = curve.enumerated().map { idx, value in
                guard let v = value, v.isFinite else { return nil }
                let hr = spec.minRelativeHours + (Double(idx) / Double(curve.count - 1)) * hSpan
                return CGPoint(x: xOf(hr), y: yOf(v))
            }
            context.stroke(GooseCore21CanvasHelpers.brokenPath(pts), with: .color(fanColor),
                           style: StrokeStyle(lineWidth: 1.05, lineJoin: .round))
        }

        // Crisp `#ECEFF3` median V-trough / latest trace with subtle glow
        if spec.latestCurve.count >= 2 {
            let latestPts: [CGPoint?] = spec.latestCurve.enumerated().map { idx, value in
                guard let v = value, v.isFinite else { return nil }
                let hr = spec.minRelativeHours + (Double(idx) / Double(curveCount(spec.latestCurve) - 1)) * hSpan
                return CGPoint(x: xOf(hr), y: yOf(v))
            }
            GooseCore21CanvasHelpers.strokePhosphor(
                GooseCore21CanvasHelpers.brokenPath(latestPts),
                in: &context, color: theme.inkPrimary, coreWidth: 2.0,
                haloWidth: 3.0, haloBlur: 2.2, tightBlur: 0.8,
                haloOpacity: 0.20, tightOpacity: 0.35, pureOled: theme.pureOled
            )
        }

        // Glowing yellow HR Nadir ring with callout pill anchored CLEANLY BELOW the dot
        if let nHr = spec.nadirRelativeHours, let nBpm = spec.nadirBpm {
            let snapped: (hr: Double, bpm: Double) = {
                guard spec.latestCurve.count >= 2 else { return (nHr, nBpm) }
                let indexed = spec.latestCurve.enumerated().compactMap { idx, v -> (Double, Double)? in
                    guard let v, v.isFinite else { return nil }
                    return (spec.minRelativeHours + (Double(idx) / Double(spec.latestCurve.count - 1)) * hSpan, v)
                }
                return indexed.min(by: { $0.1 < $1.1 }) ?? (nHr, nBpm)
            }()
            let nPt = CGPoint(x: xOf(snapped.hr), y: yOf(snapped.bpm))
            let yellow = theme.core21Color(.indexYellow)
            GooseCore21CanvasHelpers.drawNode(at: nPt, in: &context, ringColor: yellow, coreColor: theme.recessCanvas,
                                              radius: 5.2, strokeWidth: 2.2, glow: true, pureOled: theme.pureOled)
            if let pill = spec.nadirPillText {
                let pillY = min(padT + ph - 10, max(nPt.y + 18, nPt.y + 16))
                let clampedX = min(size.width - padR - 64, max(padL + 64, nPt.x))
                GooseCore21CanvasHelpers.drawPillTag(pill, at: CGPoint(x: clampedX, y: pillY), in: &context,
                                                     textColor: yellow, background: theme.recessCanvas.opacity(0.94),
                                                     border: yellow.opacity(0.50), height: 16, cornerRadius: 5)
            }
        }

        // Cleanly inset x-axis bounds (`-3h / 0h · Sleep onset / +8h`)
        let leftLbl = context.resolve(Text("\(Int(spec.minRelativeHours))h")
            .font(.system(size: 9.5, design: .monospaced)).foregroundStyle(theme.inkTertiary))
        context.draw(leftLbl, at: CGPoint(x: xOf(spec.minRelativeHours), y: size.height - 9), anchor: .leading)
        let zeroLbl = context.resolve(Text("0h · Sleep onset")
            .font(.system(size: 9.2, weight: .semibold, design: .monospaced)).foregroundStyle(theme.core21Color(.sleepPeriwinkle)))
        context.draw(zeroLbl, at: CGPoint(x: max(padL + 62, x0), y: size.height - 9), anchor: .center)
        let rightLbl = context.resolve(Text("+\(Int(spec.maxRelativeHours))h")
            .font(.system(size: 9.5, design: .monospaced)).foregroundStyle(theme.inkTertiary))
        context.draw(rightLbl, at: CGPoint(x: xOf(spec.maxRelativeHours), y: size.height - 9), anchor: .trailing)
    }
    private func curveCount(_ values: [Double?]) -> Int { max(2, values.count) }
}

#Preview("GooseAlignedNightsPlotView") {
    let latest: [Double?] = (0..<45).map { i in
        let t = -3.0 + Double(i) * (11.0 / 44.0)
        return t < 0 ? 74.0 - (t + 3.0) * 4.2 : 47.0 + pow(t - 2.33, 2) * 1.15
    }
    GooseAlignedNightsPlotView(spec: GooseAlignedNightsPlotSpec(
        historicalCurves: [latest.map { $0.map { $0 + 5 } }, latest.map { $0.map { $0 - 3 } }],
        latestCurve: latest,
        nadirRelativeHours: 2.33,
        nadirBpm: 47.0,
        nadirPillText: "47 bpm · 2h 20m",
        spoken: "21 nights aligned at sleep onset"
    ))
    .padding()
    .background(Core21Color.obsidianGraph.color)
}
