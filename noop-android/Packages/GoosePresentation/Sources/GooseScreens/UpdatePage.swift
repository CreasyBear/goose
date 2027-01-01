import SwiftUI

public enum UpdatePageIntent { case refresh(Int64), diagnostics(Int64) }

public struct UpdatePage: View {
    let read: RecoveryRead
    let send: (UpdatePageIntent) -> Void

    public init(read: RecoveryRead, send: @escaping (UpdatePageIntent) -> Void) {
        self.read = read
        self.send = send
    }

    public var body: some View {
        if case let .update(status, diagnostics) = read.content {
            VStack(alignment: .leading, spacing: 16) {
                switch status {
                case .working(let detail):
                    RecoveryCard(title: "Updating your data", detail: detail) { ProgressView() }
                case .paused(let detail):
                    RecoveryCard(title: "Update paused", detail: detail) { refresh("Try again") }
                case .failed(let detail):
                    RecoveryCard(title: "Couldn’t update your data", detail: detail) { refresh("Try again") }
                case let .snapshot(revision, day, zone):
                    RecoveryCard(title: "Local snapshot", detail: "Refresh the trends from your recorded entries.") {
                        refresh("Refresh local snapshot")
                    }
                    VStack(spacing: 16) {
                        LabeledContent("Revision", value: revision)
                        LabeledContent("Snapshot day", value: day)
                        LabeledContent("Time zone", value: zone)
                    }.accessibilityIdentifier("dataUpdate.ledger")
                }
                if let notice = read.notice { Text(notice).font(FoodType.body) }
                if diagnostics {
                    FoodCapsuleButton(title: "Diagnostics", kind: .secondary) { send(.diagnostics(read.generation)) }
                }
            }.foregroundStyle(FoodTokens.textPrimary)
        }
    }

    private func refresh(_ title: String) -> some View {
        FoodCapsuleButton(title: title, kind: .main, enabled: read.enabled,
                          accessibilityId: "dataUpdate.rebuild") { send(.refresh(read.generation)) }
    }
}
