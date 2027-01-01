import GooseAppState
import SwiftUI

/// Hardware telemetry mini-instruments inside the Core-21 obsidian canvas well:
/// - `GooseBatterySparkView` (14d SoC curve + drain readout)
/// - `GooseEcgTemplateView` (median P-QRS-T complex template)
/// - `GooseImuAcfView` (signed IMU autocorrelation bars)
/// Pure Cartesian SwiftUI Canvases — zero DB imports, zero raw hex literals.
public struct GooseBatterySparkView: View {
    @Environment(\.gooseCoreTheme) private var theme
    private let samples: [Double?]
    private let headline: String
    private let slopeLabel: String
    private let accent: Core21Color
    private let height: CGFloat

    public init(
        samples: [Double?],
        headline: String,
        slopeLabel: String,
        accent: Core21Color = .recoveryMint,
        height: CGFloat = 68
    ) {
        self.samples = samples
        self.headline = headline
        self.slopeLabel = slopeLabel
        self.accent = accent
        self.height = height
    }

    public var body: some View {
        GooseSurface(tier: .graphCanvas, wash: .none, cornerMark: false, cornerRadius: GooseRadius.coreField) {
            Canvas { context, size in
                let padL: CGFloat = 8, padR: CGFloat = 8, padT: CGFloat = 20, padB: CGFloat = 14
                let pw = max(1, size.width - padL - padR)
                let ph = max(1, size.height - padT - padB)
                let hue = theme.core21Color(accent)
                context.fill(Path(CGRect(origin: .zero, size: size)), with: .color(theme.recessCanvas))

                if samples.count >= 2 {
                    let lo = max(0, (samples.compactMap { $0 }.min() ?? 0) - 5)
                    let hi = min(100, (samples.compactMap { $0 }.max() ?? 100) + 5)
                    let span = max(1, hi - lo)
                    let pts: [CGPoint?] = samples.enumerated().map { idx, val in
                        guard let v = val, v.isFinite else { return nil }
                        let x = padL + CGFloat(idx) / CGFloat(samples.count - 1) * pw
                        let y = padT + ph - CGFloat((v - lo) / span) * ph
                        return CGPoint(x: x, y: y)
                    }
                    for segment in GooseCore21CanvasHelpers.brokenSegments(pts) {
                        context.fill(GooseCore21CanvasHelpers.areaPath(segment, baselineY: size.height), with: .color(hue.opacity(0.14)))
                        context.stroke(GooseCore21CanvasHelpers.brokenPath(segment.map { Optional($0) }),
                                       with: .color(hue), style: StrokeStyle(lineWidth: 1.7, lineJoin: .round))
                    }
                }
                let head = context.resolve(Text(headline).font(.system(size: 8.6, weight: .semibold, design: .monospaced)).foregroundStyle(hue))
                context.draw(head, at: CGPoint(x: 8, y: 10), anchor: .leading)
                let slope = context.resolve(Text(slopeLabel).font(.system(size: 7.8, design: .monospaced)).foregroundStyle(theme.inkTertiary))
                context.draw(slope, at: CGPoint(x: size.width - 8, y: size.height - 7), anchor: .trailing)
            }
            .frame(maxWidth: .infinity)
            .frame(height: height)
            .background(theme.recessCanvas)
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel("Battery drain, \(headline), \(slopeLabel)")
    }
}

public struct GooseEcgTemplateView: View {
    @Environment(\.gooseCoreTheme) private var theme
    private let samples: [Double]
    private let headline: String
    private let accent: Core21Color
    private let height: CGFloat

    public init(
        samples: [Double],
        headline: String,
        accent: Core21Color = .oxygenBpc,
        height: CGFloat = 68
    ) {
        self.samples = samples
        self.headline = headline
        self.accent = accent
        self.height = height
    }

    public var body: some View {
        GooseSurface(tier: .graphCanvas, wash: .none, cornerMark: false, cornerRadius: GooseRadius.coreField) {
            Canvas { context, size in
                let padL: CGFloat = 8, padR: CGFloat = 8, padT: CGFloat = 18, padB: CGFloat = 10
                let pw = max(1, size.width - padL - padR)
                let ph = max(1, size.height - padT - padB)
                let hue = theme.core21Color(accent)
                context.fill(Path(CGRect(origin: .zero, size: size)), with: .color(theme.recessCanvas))

                let midY = padT + ph * 0.65
                var baseline = Path(); baseline.move(to: CGPoint(x: padL, y: midY)); baseline.addLine(to: CGPoint(x: size.width - padR, y: midY))
                context.stroke(baseline, with: .color(Color.white.opacity(0.06)), lineWidth: 1)

                if samples.count >= 2 {
                    let lo = samples.min() ?? -1
                    let hi = samples.max() ?? 1
                    let span = max(1e-6, hi - lo)
                    let pts: [CGPoint?] = samples.enumerated().map { idx, v in
                        guard v.isFinite else { return nil }
                        let x = padL + CGFloat(idx) / CGFloat(samples.count - 1) * pw
                        let y = padT + ph - CGFloat((v - lo) / span) * ph
                        return CGPoint(x: x, y: y)
                    }
                    GooseCore21CanvasHelpers.strokePhosphor(GooseCore21CanvasHelpers.brokenPath(pts), in: &context,
                                                            color: hue, coreWidth: 1.7, haloWidth: 2.6, haloBlur: 2.0,
                                                            tightBlur: 0.7, pureOled: theme.pureOled)
                }
                let head = context.resolve(Text(headline).font(.system(size: 8.6, weight: .semibold, design: .monospaced)).foregroundStyle(hue))
                context.draw(head, at: CGPoint(x: 8, y: 10), anchor: .leading)
            }
            .frame(maxWidth: .infinity)
            .frame(height: height)
            .background(theme.recessCanvas)
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel("ECG median beat, \(headline)")
    }
}

public struct GooseImuAcfView: View {
    @Environment(\.gooseCoreTheme) private var theme
    private let coefficients: [Double]
    private let headline: String
    private let positiveColor: Core21Color
    private let negativeColor: Core21Color
    private let height: CGFloat

    public init(
        coefficients: [Double],
        headline: String,
        positiveColor: Core21Color = .sleepPeriwinkle,
        negativeColor: Core21Color = .caffeineAmber,
        height: CGFloat = 68
    ) {
        self.coefficients = coefficients
        self.headline = headline
        self.positiveColor = positiveColor
        self.negativeColor = negativeColor
        self.height = height
    }

    public var body: some View {
        GooseSurface(tier: .graphCanvas, wash: .none, cornerMark: false, cornerRadius: GooseRadius.coreField) {
            Canvas { context, size in
                let padL: CGFloat = 10, padR: CGFloat = 10
                let zeroY = size.height * 0.62
                let maxBarH = min(20, size.height * 0.34)
                context.fill(Path(CGRect(origin: .zero, size: size)), with: .color(theme.recessCanvas))

                var zeroLine = Path(); zeroLine.move(to: CGPoint(x: padL - 2, y: zeroY)); zeroLine.addLine(to: CGPoint(x: size.width - padR + 2, y: zeroY))
                context.stroke(zeroLine, with: .color(Color.white.opacity(0.12)), lineWidth: 1)

                if !coefficients.isEmpty {
                    let slot = (size.width - padL - padR) / CGFloat(coefficients.count)
                    let barW = max(2, min(6, slot * 0.56))
                    for (idx, value) in coefficients.enumerated() where value.isFinite {
                        let clamped = max(-1, min(1, value))
                        let bh = max(1.5, abs(CGFloat(clamped)) * maxBarH)
                        let x = padL + CGFloat(idx) * slot + (slot - barW) / 2
                        let y = clamped >= 0 ? zeroY - bh : zeroY
                        let hue = theme.core21Color(clamped >= 0 ? positiveColor : negativeColor, opacity: 0.88)
                        context.fill(Path(roundedRect: CGRect(x: x, y: y, width: barW, height: bh), cornerRadius: 1.5),
                                     with: .color(hue))
                    }
                }
                let head = context.resolve(Text(headline).font(.system(size: 8.6, weight: .semibold, design: .monospaced))
                    .foregroundStyle(theme.core21Color(positiveColor)))
                context.draw(head, at: CGPoint(x: 8, y: 10), anchor: .leading)
            }
            .frame(maxWidth: .infinity)
            .frame(height: height)
            .background(theme.recessCanvas)
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel("IMU autocorrelation, \(headline)")
    }
}

#Preview("GooseHardwareTelemetryView") {
    HStack(spacing: 8) {
        GooseBatterySparkView(samples: [96, 94, 91, 89, 86], headline: "86% · ~5.4d", slopeLabel: "−14%/24h")
        GooseEcgTemplateView(samples: [0, 0.1, 0, -0.2, 1.0, -0.35, 0, 0.25, 0], headline: "PR 156 · QRS 88")
        GooseImuAcfView(coefficients: [1.0, 0.65, 0.1, -0.35, -0.4, -0.1, 0.25, 0.3], headline: "IMU ACF · 1.8 Hz")
    }
    .padding()
    .background(Core21Color.obsidianGraph.color)
}
