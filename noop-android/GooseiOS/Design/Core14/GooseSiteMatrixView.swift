import GooseAppState
import SwiftUI

/// Braun/Slava 6-zone injection site coordinate matrix (`R / L` front-view chirality).
/// Recessed cooling cells with 7-pip LED cooldown bars, neutral ready cell, edge-lit mint-washed
/// recommended cell with dot-matrix rest days — ZERO anatomical torso graphics.
public struct GooseSiteZoneSpec: Identifiable, Sendable, Equatable {
    public let id: String
    public let code: String
    public let name: String
    public let daysSinceUsed: Int?
    public let cooldownDays: Int
    public let isReady: Bool
    public let isRecommended: Bool

    public init(
        id: String,
        code: String,
        name: String,
        daysSinceUsed: Int?,
        cooldownDays: Int = 7,
        isReady: Bool,
        isRecommended: Bool = false
    ) {
        self.id = id
        self.code = code
        self.name = name
        self.daysSinceUsed = daysSinceUsed.map { max(0, $0) }
        self.cooldownDays = max(1, cooldownDays)
        self.isReady = isReady
        self.isRecommended = isRecommended
    }

    public var remainingCooldownDays: Int {
        guard let daysSinceUsed else { return 0 }
        return max(0, cooldownDays - daysSinceUsed)
    }

    public var restLabel: String {
        guard let daysSinceUsed else { return "—" }
        return "\(daysSinceUsed)d"
    }

    public var spokenRest: String {
        guard let daysSinceUsed else { return "never used" }
        return "\(daysSinceUsed) days rest"
    }
}

public struct GooseSiteMatrixSpec: Sendable, Equatable {
    public let zones: [GooseSiteZoneSpec]
    public let leftHeader: String
    public let rightHeader: String
    public let selectedZoneId: String?
    public let spoken: String

    public init(
        zones: [GooseSiteZoneSpec],
        leftHeader: String = "R · Viewer left",
        rightHeader: String = "Viewer right · L",
        selectedZoneId: String? = nil,
        spoken: String = "Six-zone injection site rotation matrix"
    ) {
        self.zones = zones
        self.leftHeader = leftHeader
        self.rightHeader = rightHeader
        self.selectedZoneId = selectedZoneId
        self.spoken = spoken
    }
}

public struct GooseSiteMatrixView: View {
    @Environment(\.gooseCoreTheme) private var theme
    private let spec: GooseSiteMatrixSpec
    private let onSelectZone: ((GooseSiteZoneSpec) -> Void)?

    public init(spec: GooseSiteMatrixSpec, onSelectZone: ((GooseSiteZoneSpec) -> Void)? = nil) {
        self.spec = spec
        self.onSelectZone = onSelectZone
    }

    private let columns = [
        GridItem(.flexible(), spacing: 8),
        GridItem(.flexible(), spacing: 8),
    ]

    public var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack {
                Text(spec.leftHeader)
                Spacer(minLength: 8)
                Text(spec.rightHeader)
            }
            .font(.system(size: 9.5, weight: .medium, design: .monospaced))
            .foregroundStyle(theme.inkTertiary)
            .padding(.horizontal, 2)

            LazyVGrid(columns: columns, spacing: 8) {
                ForEach(spec.zones) { zone in
                    cell(zone)
                }
            }
        }
        .accessibilityElement(children: .contain)
        .accessibilityLabel(spec.spoken)
    }

    @ViewBuilder
    private func cell(_ zone: GooseSiteZoneSpec) -> some View {
        let isSelected = spec.selectedZoneId == zone.id
        let body = VStack(alignment: .leading, spacing: 6) {
            HStack(alignment: .center) {
                Text(zone.code)
                    .font(.system(size: 11, weight: .bold, design: .monospaced))
                    .foregroundStyle(zone.isReady ? theme.inkPrimary : theme.inkSecondary)
                Spacer(minLength: 4)
                if zone.isRecommended {
                    HStack(alignment: .lastTextBaseline, spacing: 2) {
                        GooseNumeral(
                            value: zone.daysSinceUsed.map(String.init) ?? GooseFormat.missing,
                            unit: nil,
                            type: .focal(22),
                            spoken: zone.spokenRest,
                            numericColor: theme.core21Color(.recoveryMint),
                            glow: true
                        )
                        if zone.daysSinceUsed != nil {
                            Text("d")
                                .font(.system(size: 13, weight: .bold, design: .monospaced))
                                .foregroundStyle(theme.core21Color(.recoveryMint))
                        }
                    }
                } else {
                    Text(zone.restLabel)
                        .font(.system(size: zone.isReady ? 16 : 15, weight: zone.isReady ? .bold : .semibold, design: .monospaced))
                        .foregroundStyle(zone.isReady ? theme.inkPrimary : theme.inkSecondary)
                }
            }

            cooldownPips(for: zone)

            HStack {
                Text(zone.name)
                    .font(.system(size: 9.5))
                    .foregroundStyle(theme.inkTertiary)
                    .lineLimit(1)
                Spacer(minLength: 4)
                statusLabel(for: zone)
            }
        }
        .padding(.horizontal, 11)
        .padding(.vertical, 10)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(backgroundView(for: zone, isSelected: isSelected))
        .clipShape(RoundedRectangle(cornerRadius: 14, style: .continuous))
        .overlay {
            if zone.isRecommended || zone.isReady || isSelected {
                RoundedRectangle(cornerRadius: 14, style: .continuous)
                    .strokeBorder(borderColor(for: zone, isSelected: isSelected),
                                  lineWidth: zone.isRecommended || isSelected ? 1.15 : 0.8)
            }
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel("\(zone.name), \(zone.code)")
        .accessibilityValue(zone.isRecommended ? "Recommended, ready, \(zone.spokenRest)" :
            (zone.isReady ? "Ready, \(zone.spokenRest)" :
                "Cooling, \(zone.remainingCooldownDays) days remaining"))

        if let onSelectZone {
            Button { onSelectZone(zone) } label: { body }
                .buttonStyle(.plain)
        } else {
            body
        }
    }

    private func cooldownPips(for zone: GooseSiteZoneSpec) -> some View {
        let total = max(1, zone.cooldownDays)
        return HStack(spacing: 3) {
            ForEach(0..<total, id: \.self) { index in
                let lit = zone.daysSinceUsed.map { index < $0 } ?? zone.isReady
                let color: Color = lit
                    ? (zone.isReady ? theme.core21Color(.recoveryMint) : theme.core21Color(.caffeineAmber))
                    : theme.core21Color(.inkTertiary, opacity: 0.22)
                RoundedRectangle(cornerRadius: 2, style: .continuous)
                    .fill(color)
                    .frame(height: 4)
                    .frame(maxWidth: .infinity)
            }
        }
    }

    private func statusLabel(for zone: GooseSiteZoneSpec) -> some View {
        let text: String
        let color: Color
        if zone.isRecommended {
            text = "REC · READY"
            color = theme.core21Color(.recoveryMint)
        } else if zone.isReady {
            text = "READY"
            color = theme.inkSecondary
        } else {
            text = "COOL · \(zone.remainingCooldownDays)d"
            color = theme.inkTertiary
        }
        return Text(text)
            .font(.system(size: 9.2, weight: zone.isRecommended ? .bold : .medium, design: .monospaced))
            .foregroundStyle(color)
            .lineLimit(1)
    }

    @ViewBuilder
    private func backgroundView(for zone: GooseSiteZoneSpec, isSelected: Bool) -> some View {
        if zone.isRecommended {
            ZStack {
                theme.recessCanvas.opacity(0.6)
                theme.elevated.opacity(0.85)
                if !theme.pureOled {
                    RadialGradient(
                        colors: [theme.core21Color(.recoveryMint, opacity: 0.20), .clear],
                        center: .topTrailing,
                        startRadius: 0,
                        endRadius: 120
                    )
                }
            }
        } else if zone.isReady || isSelected {
            theme.elevated
        } else {
            theme.recessCanvas
        }
    }

    private func borderColor(for zone: GooseSiteZoneSpec, isSelected: Bool) -> Color {
        if zone.isRecommended {
            return theme.core21Color(.recoveryMint, opacity: 0.62)
        }
        if isSelected {
            return theme.inkSecondary.opacity(0.55)
        }
        return zone.isReady ? Color.white.opacity(0.14) : .clear
    }
}

#Preview("GooseSiteMatrixView") {
    GooseSiteMatrixView(spec: GooseSiteMatrixSpec(zones: [
        .init(id: "ur", code: "UR", name: "Abdomen UR", daysSinceUsed: 3, isReady: false),
        .init(id: "ul", code: "UL", name: "Abdomen UL", daysSinceUsed: 4, isReady: false),
        .init(id: "lr", code: "LR", name: "Abdomen LR", daysSinceUsed: 2, isReady: false),
        .init(id: "ll", code: "LL", name: "Abdomen LL", daysSinceUsed: 0, isReady: false),
        .init(id: "rq", code: "RQ", name: "Right Quad", daysSinceUsed: 9, isReady: true),
        .init(id: "lq", code: "LQ", name: "Left Quad", daysSinceUsed: 10, isReady: true, isRecommended: true),
    ]))
    .padding()
    .background(Core21Color.obsidianGraph.color)
}
