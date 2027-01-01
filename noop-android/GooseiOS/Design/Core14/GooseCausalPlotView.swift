import GooseAppState
import SwiftUI

/// Honest causal distribution plot:
/// - When `!spec.isCalibrated` (`nWith < requiredNights`), renders the hard `BUILDING n/14` suppression
///   state with ZERO KDE curve, ZERO Δ, ZERO CI, and ZERO p-value.
/// - When `spec.isCalibrated`, renders dual-pass luminous Silverman KDE curves + raw jitter dots +
///   median vertical lines + optional collapsible statistical diagnostics disclosure slot.
/// Pure Cartesian SwiftUI Canvas — zero DB imports, zero statistical calculation here.
public struct GooseCausalPlotSpec: Sendable, Equatable {
    public let title: String
    public let withCount: Int
    public let withoutCount: Int
    public let gapCount: Int
    public let requiredCount: Int
    public let accentColor: Core21Color
    /// A compound's own tint, painted instead of `accentColor`.
    public let accentTint: GooseSeriesTint?
    public let baselineColor: Core21Color
    public let domainMin: Double
    public let domainMax: Double
    public let minAxisLabel: String
    public let maxAxisLabel: String
    /// Calibrated summary headline (e.g. `"68 WITH · 20 WITHOUT · Δ −8.5 ms"`). Ignored when `!isCalibrated`.
    public let calibratedHeadline: String?
    /// Pre-computed KDE density points (`[0...1]` or raw density). Ignored when `!isCalibrated`.
    public let withDensity: [Double]
    public let withoutDensity: [Double]
    public let withJitterSamples: [Double]
    public let withoutJitterSamples: [Double]
    public let withMedian: Double?
    public let withoutMedian: Double?
    public let outcomeLabel: String?
    public let ciSummaryLine: String?
    public let diagnosticsSummary: String?
    public let spoken: String

    public init(
        title: String, withCount: Int, withoutCount: Int, gapCount: Int = 0, requiredCount: Int = 14,
        accentColor: Core21Color = .caffeineAmber, accentTint: GooseSeriesTint? = nil, baselineColor: Core21Color = .recoveryMint,
        domainMin: Double = 40, domainMax: Double = 82, minAxisLabel: String = "40 ms", maxAxisLabel: String = "82 ms",
        calibratedHeadline: String? = nil, withDensity: [Double] = [], withoutDensity: [Double] = [],
        withJitterSamples: [Double] = [], withoutJitterSamples: [Double] = [],
        withMedian: Double? = nil, withoutMedian: Double? = nil,
        outcomeLabel: String? = nil, ciSummaryLine: String? = nil, diagnosticsSummary: String? = nil, spoken: String
    ) {
        self.title = title; self.withCount = max(0, withCount); self.withoutCount = max(0, withoutCount)
        self.gapCount = max(0, gapCount); self.requiredCount = max(1, requiredCount)
        self.accentColor = accentColor; self.accentTint = accentTint; self.baselineColor = baselineColor
        self.domainMin = domainMin; self.domainMax = max(domainMin + 1e-6, domainMax)
        self.minAxisLabel = minAxisLabel; self.maxAxisLabel = maxAxisLabel
        self.calibratedHeadline = calibratedHeadline; self.withDensity = withDensity; self.withoutDensity = withoutDensity
        self.withJitterSamples = withJitterSamples; self.withoutJitterSamples = withoutJitterSamples
        self.withMedian = withMedian; self.withoutMedian = withoutMedian
        self.outcomeLabel = outcomeLabel; self.ciSummaryLine = ciSummaryLine
        self.diagnosticsSummary = diagnosticsSummary; self.spoken = spoken
    }

    /// Hard calibration gate: suppresses all effect-size & KDE rendering below `requiredCount`.
    public var isCalibrated: Bool {
        withCount >= requiredCount && !withDensity.isEmpty && !withoutDensity.isEmpty
    }
}

public struct GooseCausalPlotView<Diagnostics: View>: View {
    @Environment(\.gooseCoreTheme) private var theme
    private let spec: GooseCausalPlotSpec
    private let height: CGFloat
    private let diagnostics: () -> Diagnostics

    public init(
        spec: GooseCausalPlotSpec,
        height: CGFloat = 166,
        @ViewBuilder diagnostics: @escaping () -> Diagnostics
    ) {
        self.spec = spec
        self.height = height
        self.diagnostics = diagnostics
    }

    public var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            GooseSurface(tier: .graphCanvas, wash: .none, cornerMark: false, cornerRadius: GooseRadius.coreField) {
                Group {
                    if spec.isCalibrated {
                        Canvas { context, size in
                            drawCalibrated(context: &context, size: size)
                        }
                    } else {
                        buildingSuppression
                    }
                }
                .frame(maxWidth: .infinity)
                .frame(height: height)
                .background(theme.recessCanvas)
                .clipShape(RoundedRectangle(cornerRadius: GooseRadius.coreField, style: .continuous))
            }

            if spec.isCalibrated && Diagnostics.self != EmptyView.self {
                GooseDisclosureSlot("Statistical diagnostics", summary: spec.diagnosticsSummary) {
                    diagnostics()
                }
            }
        }
        .accessibilityElement(children: spec.isCalibrated ? .contain : .ignore)
        .accessibilityLabel(spec.spoken)
    }

    private var accent: Color { spec.accentTint.map { theme.color($0) } ?? theme.core21Color(spec.accentColor) }

    private var buildingSuppression: some View {
        let hue = accent
        let remaining = max(0, spec.requiredCount - spec.withCount)
        return ZStack {
            RoundedRectangle(cornerRadius: 12, style: .continuous)
                .fill(Color.white.opacity(0.02))
                .overlay {
                    RoundedRectangle(cornerRadius: 12, style: .continuous)
                        .strokeBorder(hue.opacity(0.24), style: StrokeStyle(lineWidth: 1, dash: [4, 4]))
                }
                .padding(14)

            VStack(spacing: 8) {
                let badge = spec.outcomeLabel.map { "\($0.uppercased()) · BUILDING \(spec.withCount) / \(spec.requiredCount)" }
                    ?? "BUILDING \(spec.withCount) / \(spec.requiredCount)"
                Text(badge)
                    .font(.system(size: 11, weight: .bold, design: .monospaced))
                    .foregroundStyle(hue)
                Text("\(remaining) more night\(remaining == 1 ? "" : "s") before curve unlocks")
                    .font(.system(size: 10.2))
                    .foregroundStyle(theme.inkTertiary)
                HStack(spacing: 4) {
                    ForEach(0..<spec.requiredCount, id: \.self) { idx in
                        RoundedRectangle(cornerRadius: 3, style: .continuous)
                            .fill(idx < spec.withCount ? hue : theme.core21Color(.inkTertiary, opacity: 0.18))
                            .frame(width: 11, height: 10)
                    }
                }
                .padding(.vertical, 4)
                Text("\(spec.withCount) with · \(spec.withoutCount) without · \(spec.gapCount) gaps")
                    .font(.system(size: 9.5, design: .monospaced))
                    .foregroundStyle(theme.inkSecondary)
                Text("Effect estimate suppressed until n ≥ \(spec.requiredCount)")
                    .font(.system(size: 8.8, design: .monospaced))
                    .foregroundStyle(theme.inkTertiary)
            }
        }
    }

    private func drawCalibrated(context: inout GraphicsContext, size: CGSize) {
        let padL: CGFloat = 20, padR: CGFloat = 20, padT: CGFloat = spec.ciSummaryLine == nil ? 30 : 42, padB: CGFloat = 44
        let pw = max(1, size.width - padL - padR), ph = max(1, size.height - padT - padB)
        let baseY = padT + ph, span = spec.domainMax - spec.domainMin
        let maxD = max(spec.withDensity.max() ?? 0, spec.withoutDensity.max() ?? 0, 1e-9) * 1.18

        func xOf(_ v: Double) -> CGFloat { padL + CGFloat(min(1, max(0, (v - spec.domainMin) / span))) * pw }
        func yOf(_ d: Double) -> CGFloat { baseY - CGFloat(d / maxD) * ph }

        context.fill(Path(CGRect(origin: .zero, size: size)), with: .color(theme.recessCanvas))
        let withHue = accent, baseHue = theme.core21Color(spec.baselineColor)
        if let outcome = spec.outcomeLabel {
            let oTxt = context.resolve(Text(outcome).font(.system(size: 10.5, weight: .bold)).foregroundStyle(theme.inkPrimary))
            context.draw(oTxt, at: CGPoint(x: padL, y: 12), anchor: .leading)
        }
        // Color-coded WITH (amber) vs WITHOUT (mint) legend pills
        let pillY: CGFloat = 12
        let woX = size.width - padR - 46
        context.fill(Path(ellipseIn: CGRect(x: woX - 38, y: pillY - 3, width: 6, height: 6)), with: .color(baseHue))
        let woLbl = context.resolve(Text("\(spec.withoutCount) WITHOUT").font(.system(size: 8.6, weight: .semibold, design: .monospaced)).foregroundStyle(baseHue))
        context.draw(woLbl, at: CGPoint(x: woX - 29, y: pillY), anchor: .leading)
        context.fill(Path(ellipseIn: CGRect(x: woX - 102, y: pillY - 3, width: 6, height: 6)), with: .color(withHue))
        let wLbl = context.resolve(Text("\(spec.withCount) WITH").font(.system(size: 8.6, weight: .semibold, design: .monospaced)).foregroundStyle(withHue))
        context.draw(wLbl, at: CGPoint(x: woX - 93, y: pillY), anchor: .leading)
        if let ci = spec.ciSummaryLine {
            let ciTxt = context.resolve(Text(ci).font(.system(size: 8.6, weight: .medium, design: .monospaced)).foregroundStyle(theme.inkSecondary))
            context.draw(ciTxt, at: CGPoint(x: padL, y: 26), anchor: .leading)
        } else if let headline = spec.calibratedHeadline {
            let txt = context.resolve(Text(headline).font(.system(size: 9.0, weight: .semibold, design: .monospaced)).foregroundStyle(withHue))
            context.draw(txt, at: CGPoint(x: padL, y: 24), anchor: .leading)
        }

        let layers: [([Double], [Double], Double?, Color, CGFloat)] = [
            (spec.withoutDensity, spec.withoutJitterSamples, spec.withoutMedian, baseHue, baseY + 10),
            (spec.withDensity, spec.withJitterSamples, spec.withMedian, withHue, baseY + 20),
        ]
        for (density, samples, median, hue, jitY) in layers {
            guard density.count >= 2 else { continue }
            let pts: [CGPoint] = density.enumerated().map { idx, d in
                CGPoint(x: padL + CGFloat(idx) / CGFloat(density.count - 1) * pw, y: yOf(d))
            }
            let line = GooseCore21CanvasHelpers.brokenPath(pts.map { Optional($0) })
            context.fill(GooseCore21CanvasHelpers.areaPath(pts, baselineY: baseY), with: .color(hue.opacity(0.16)))
            GooseCore21CanvasHelpers.strokePhosphor(line, in: &context, color: hue, coreWidth: 1.8,
                                                    haloWidth: 2.8, haloBlur: 2.2, tightBlur: 0.7, pureOled: theme.pureOled)
            let stride = max(1, samples.count / 24)
            for (i, sample) in samples.enumerated() where i.isMultiple(of: stride) {
                let pt = CGPoint(x: xOf(sample), y: jitY + CGFloat((i % 5) - 2) * 0.9)
                context.fill(Path(ellipseIn: CGRect(x: pt.x - 1.5, y: pt.y - 1.5, width: 3.0, height: 3.0)), with: .color(hue.opacity(0.75)))
            }
            if let med = median {
                var rule = Path(); rule.move(to: CGPoint(x: xOf(med), y: padT + 4)); rule.addLine(to: CGPoint(x: xOf(med), y: baseY))
                context.stroke(rule, with: .color(hue), style: StrokeStyle(lineWidth: 1.1, dash: [2, 2]))
            }
        }
        let loTxt = context.resolve(Text(spec.minAxisLabel).font(.system(size: 8.6, design: .monospaced)).foregroundStyle(theme.inkTertiary))
        context.draw(loTxt, at: CGPoint(x: padL, y: size.height - 6), anchor: .leading)
        let hiTxt = context.resolve(Text(spec.maxAxisLabel).font(.system(size: 8.6, design: .monospaced)).foregroundStyle(theme.inkTertiary))
        context.draw(hiTxt, at: CGPoint(x: size.width - padR, y: size.height - 6), anchor: .trailing)
    }
}

public extension GooseCausalPlotView where Diagnostics == EmptyView {
    init(spec: GooseCausalPlotSpec, height: CGFloat = 166) {
        self.init(spec: spec, height: height, diagnostics: { EmptyView() })
    }
}

#Preview("GooseCausalPlotView") {
    VStack(spacing: 12) {
        GooseCausalPlotView(spec: .init(title: "Melatonin ER", withCount: 8, withoutCount: 80, gapCount: 2,
                                        accentColor: .melatoninLavender, spoken: "Building 8 of 14"))
        GooseCausalPlotView(
            spec: .init(
                title: "Caffeine", withCount: 68, withoutCount: 20,
                calibratedHeadline: "68 WITH · 20 WITHOUT · Δ −8.5 ms",
                withDensity: [0.05, 0.18, 0.55, 0.92, 0.72, 0.35, 0.12, 0.03],
                withoutDensity: [0.02, 0.08, 0.25, 0.55, 0.88, 0.95, 0.45, 0.12],
                withJitterSamples: [52, 56, 58, 60, 62], withoutJitterSamples: [62, 65, 67, 69, 71],
                withMedian: 58, withoutMedian: 66.5,
                diagnosticsSummary: "Adjusted OLS", spoken: "Calibrated caffeine distribution"
            )
        ) {
            Text("Adjusted diagnostics detail")
                .font(.system(size: 10, design: .monospaced))
                .foregroundStyle(Core21Color.inkTertiary.color)
        }
    }
    .padding()
    .background(Core21Color.obsidianGraph.color)
}
