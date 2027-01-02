import SwiftUI

public enum TermsPageIntent { case close, accept }

public struct TermsPage: View {
    let read: SetupRead
    let send: (TermsPageIntent) -> Void

    public init(read: SetupRead, send: @escaping (TermsPageIntent) -> Void) {
        self.read = read
        self.send = send
    }

    private static let points: [(String, String)] = [
        ("Independent: not affiliated with WHOOP",
         "Goose is an unofficial project: not affiliated with, endorsed by, or sponsored by WHOOP, Inc."),
        ("Using Goose may breach WHOOP's Terms of Service",
         "Use it only with a device you own, to read your own data. Whether to use it is your decision, and your risk alone."),
        ("Experimental: at your own risk",
         "Goose communicates with your strap over an unofficial, independently mapped protocol. There is residual risk to the device and its data."),
        ("Not a medical device, not medical advice",
         "Every metric is an unvalidated approximation. Do not use Goose to diagnose, treat, or make any health decision."),
        ("No warranty; liability limited",
         "Goose is free and provided as-is, with no warranty. Liability is limited to the maximum extent permitted by local law."),
    ]

    private static let attestations: [String] = [
        "I am not a WHOOP employee, contractor, or affiliate, and I am not using Goose on WHOOP's behalf.",
        "I own the WHOOP device I will use with Goose and will only use it to access my own data at my own risk.",
        "I understand Goose is unofficial and experimental, provided as-is with no warranty, and is not medical advice.",
        "To the fullest extent allowed by law, I will not hold the Goose project or its contributors liable for loss or damage.",
    ]

    public var body: some View {
        VStack(alignment: .leading, spacing: 16) {
            Text(read.version).font(FoodType.body)
            ForEach(Array(Self.points.enumerated()), id: \.offset) { _, point in
                VStack(alignment: .leading, spacing: 6) {
                    Text(point.0).font(FoodType.rowTitle).accessibilityAddTraits(.isHeader)
                    Text(point.1).font(FoodType.body).foregroundStyle(FoodTokens.textSecondary())
                }
            }
            Text("Please confirm each of these").font(FoodType.sectionTitle)
            ForEach(Self.attestations, id: \.self) { Text($0).font(FoodType.body) }
            if let notice = read.notice {
                Text(notice).foregroundStyle(FoodTokens.low)
            }
            FoodCapsuleButton(title: read.consent, kind: .main, accessibilityId: "terms.accept") { send(.accept) }
            FoodCapsuleButton(title: "Close", kind: .secondary, accessibilityId: "terms.close") { send(.close) }
        }.foregroundStyle(FoodTokens.textPrimary)
    }
}
