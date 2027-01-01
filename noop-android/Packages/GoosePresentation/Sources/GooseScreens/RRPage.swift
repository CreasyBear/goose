import SwiftUI
import GooseDesignSystem

public enum RRPageIntent { case earlier, later }

/// The host keeps the session-owned plot and the playback cursor alive between hour changes.
public struct RRPage: View {
    public struct Read {
        let window: String
        let canStepLater: Bool

        public init(window: String, canStepLater: Bool) {
            self.window = window
            self.canStepLater = canStepLater
        }
    }

    private let read: Read
    private let send: (RRPageIntent) -> Void

    public init(read: Read, send: @escaping (RRPageIntent) -> Void) {
        self.read = read
        self.send = send
    }

    public var body: some View {
        HStack {
            Button { send(.earlier) } label: {
                Image(systemName: "chevron.left").frame(width: 44, height: 44)
            }.accessibilityLabel("Earlier hour").accessibilityIdentifier("rr.previousHour")
            Text(read.window).font(FoodType.detail).monospacedDigit()
                .multilineTextAlignment(.center).frame(maxWidth: .infinity)
            Button { send(.later) } label: {
                Image(systemName: "chevron.right").frame(width: 44, height: 44)
            }.accessibilityLabel("Later hour").accessibilityIdentifier("rr.nextHour")
                .disabled(!read.canStepLater)
        }.foregroundStyle(FoodTokens.textPrimary)
    }
}
