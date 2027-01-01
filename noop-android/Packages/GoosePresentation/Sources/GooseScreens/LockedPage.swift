import SwiftUI

/// Only presentation values cross into the renderer. A native hold has no representation here.
public struct RecoveryRead: Sendable {
    public enum Logs: Sendable {
        case unavailable, missing, failed, entries([String])
    }
    public enum Update: Sendable {
        case working(String), paused(String), failed(String)
        case snapshot(revision: String, day: String, zone: String)
    }
    public enum Content: Sendable {
        case locked(failedAt: String?)
        case safeMode(enabled: Bool, logs: Logs, backup: Bool)
        case update(Update, diagnostics: Bool)
        case restart(title: String, detail: String)
    }
    public let generation: Int64
    public let content: Content
    public let enabled: Bool
    public let notice: String?

    public init(generation: Int64, content: Content, enabled: Bool, notice: String? = nil) {
        self.generation = generation
        self.content = content
        self.enabled = enabled
        self.notice = notice
    }
}

struct RecoveryCard<Actions: View>: View {
    let title, detail: String
    @ViewBuilder var actions: () -> Actions

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text(title).font(FoodType.rowTitle).accessibilityAddTraits(.isHeader)
            Text(detail).font(FoodType.body).foregroundStyle(FoodTokens.textSecondary())
            actions()
        }.foregroundStyle(FoodTokens.textPrimary).padding(16)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(FoodTokens.raised, in: RoundedRectangle(cornerRadius: 20))
    }
}

public enum LockedPageIntent { case retry(Int64), checkStatus(Int64) }

public struct LockedPage: View {
    let read: RecoveryRead
    let send: (LockedPageIntent) -> Void

    public init(read: RecoveryRead, send: @escaping (LockedPageIntent) -> Void) {
        self.read = read
        self.send = send
    }

    public var body: some View {
        if case let .locked(failedAt) = read.content {
            VStack(alignment: .leading, spacing: 24) {
                RecoveryCard(title: failedAt == nil ? "Your data did not open" : "Your data is still locked",
                             detail: "Unlock this phone, then try again.") {
                    if let failedAt {
                        Text("Not opened at \(failedAt). Nothing was changed.")
                            .font(FoodType.body).foregroundStyle(FoodTokens.low)
                            .accessibilityIdentifier("arrival.retryFailed")
                    }
                    FoodCapsuleButton(title: read.enabled ? "Try again" : "Checking…", kind: .main,
                                      enabled: read.enabled, accessibilityId: "arrival.retry") { send(.retry(read.generation)) }
                    FoodCapsuleButton(title: "Check lock status", kind: .secondary,
                                      enabled: read.enabled, accessibilityId: "arrival.status") { send(.checkStatus(read.generation)) }
                }
                Text("Until it opens").font(FoodType.sectionTitle)
                LabeledContent("Logging", value: "Paused")
            }.foregroundStyle(FoodTokens.textPrimary)
        }
    }
}
