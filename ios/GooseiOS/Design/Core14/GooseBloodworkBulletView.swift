import GooseAppState
import SwiftUI

/// Reference-band bloodwork bullet gauge supporting `OPTIMAL`, `STANDARD`, `OUT_OF_RANGE`,
/// and `QUALITATIVE` pill readouts. Pure presentation primitive — zero DB imports, zero raw hex.
public struct GooseBloodworkBulletSpec: Sendable, Equatable {
    public enum Status: String, Sendable, Equatable {
        case optimal = "OPTIMAL"
        case standard = "STANDARD"
        case outOfRange = "OUT_OF_RANGE"
        case qualitative = "QUALITATIVE"

        public var displayLabel: String {
            switch self {
            case .optimal: "Optimal"
            case .standard: "Standard"
            case .outOfRange: "Out of range"
            case .qualitative: "Qualitative"
            }
        }

        func color(_ theme: GooseSwiftUITheme) -> Color {
            switch self {
            case .optimal: theme.core21Color(.recoveryMint)
            case .standard: theme.core21Color(.indexYellow)
            case .outOfRange: theme.core21Color(.dangerRose)
            case .qualitative: theme.core21Color(.oxygenBpc)
            }
        }
    }

    public let label: String
    public let valueText: String
    public let status: Status
    /// Normalized `[0...1]` marker position along the bullet track; `nil` for qualitative results.
    public let fraction: Double?
    /// Normalized `[low...high]` optimal reference band inside `[0...1]`.
    public let optimalRange: ClosedRange<Double>
    public let minLabel: String?
    public let maxLabel: String?
    public let spoken: String

    public init(
        label: String,
        valueText: String,
        status: Status,
        fraction: Double?,
        optimalRange: ClosedRange<Double> = 0.32...0.72,
        minLabel: String? = nil,
        maxLabel: String? = nil,
        spoken: String? = nil
    ) {
        self.label = label
        self.valueText = valueText
        self.status = status
        self.fraction = fraction.map { min(1.0, max(0.0, $0)) }
        self.optimalRange = optimalRange
        self.minLabel = minLabel
        self.maxLabel = maxLabel
        self.spoken = spoken ?? "\(label), \(valueText), \(status.displayLabel.lowercased())"
    }
}

public struct GooseBloodworkBulletView: View {
    @Environment(\.gooseCoreTheme) private var theme
    private let spec: GooseBloodworkBulletSpec

    public init(spec: GooseBloodworkBulletSpec) {
        self.spec = spec
    }

    public var body: some View {
        let tint = spec.status.color(theme)
        VStack(alignment: .leading, spacing: 5) {
            HStack(spacing: 8) {
                Text(spec.label)
                    .font(.system(size: 11.5, weight: .medium))
                    .foregroundStyle(theme.inkPrimary)
                    .lineLimit(1)
                Spacer(minLength: 8)
                Text(spec.valueText)
                    .font(.system(size: 11.5, weight: .medium, design: .monospaced))
                    .foregroundStyle(theme.inkPrimary)
                Text(spec.status.displayLabel)
                    .font(.system(size: 9.2, weight: .semibold))
                    .foregroundStyle(tint)
                    .padding(.horizontal, 6)
                    .padding(.vertical, 2)
                    .background(tint.opacity(0.14), in: Capsule())
            }

            if let fraction = spec.fraction, spec.status != .qualitative {
                Canvas { context, size in
                    guard size.width > 0, size.height > 0 else { return }
                    let track = Path(roundedRect: CGRect(x: 0, y: 6, width: size.width, height: 8), cornerRadius: 4)
                    context.fill(track, with: .color(Color.white.opacity(0.07)))

                    let lo = max(0, min(1, spec.optimalRange.lowerBound))
                    let hi = max(lo, min(1, spec.optimalRange.upperBound))
                    let ox1 = size.width * CGFloat(lo)
                    let ox2 = size.width * CGFloat(hi)
                    let bandW = max(6, ox2 - ox1)
                    let bandColor = theme.core21Color(.recoveryMint)
                    context.fill(Path(roundedRect: CGRect(x: ox1, y: 6, width: bandW, height: 8), cornerRadius: 4),
                                 with: .color(bandColor.opacity(0.28)))
                    let innerInset = min(4, bandW * 0.2)
                    context.fill(Path(roundedRect: CGRect(x: ox1 + innerInset, y: 8, width: max(2, bandW - innerInset * 2), height: 4), cornerRadius: 2),
                                 with: .color(bandColor.opacity(0.52)))

                    let vx = min(size.width - 1.5, max(1.5, size.width * CGFloat(fraction)))
                    var needle = Path()
                    needle.move(to: CGPoint(x: vx, y: 1))
                    needle.addLine(to: CGPoint(x: vx, y: 19))
                    context.stroke(needle, with: .color(tint), style: StrokeStyle(lineWidth: 2.6, lineCap: .round))
                }
                .frame(height: 20)
                if spec.minLabel != nil || spec.maxLabel != nil {
                    HStack {
                        Text(spec.minLabel ?? "").font(.system(size: 8.5, design: .monospaced)).foregroundStyle(theme.inkTertiary)
                        Spacer()
                        Text(spec.maxLabel ?? "").font(.system(size: 8.5, design: .monospaced)).foregroundStyle(theme.inkTertiary)
                    }
                }
            }
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(spec.spoken)
    }
}

#Preview("GooseBloodworkBulletView") {
    VStack(spacing: 14) {
        GooseBloodworkBulletView(spec: .init(label: "ApoB", valueText: "68 mg/dL", status: .optimal, fraction: 0.44))
        GooseBloodworkBulletView(spec: .init(label: "hs-CRP", valueText: "2.8 mg/L", status: .outOfRange, fraction: 0.86, optimalRange: 0.08...0.48))
        GooseBloodworkBulletView(spec: .init(label: "Lp(a) screen", valueText: "Negative", status: .qualitative, fraction: nil))
    }
    .padding()
    .background(Core21Color.obsidianGraph.color)
}
