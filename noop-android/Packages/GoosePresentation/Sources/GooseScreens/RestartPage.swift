import SwiftUI

public enum RestartPageIntent { case restart(Int64) }

public struct RestartPage: View {
    let read: RecoveryRead
    let send: (RestartPageIntent) -> Void

    public init(read: RecoveryRead, send: @escaping (RestartPageIntent) -> Void) {
        self.read = read
        self.send = send
    }

    public var body: some View {
        if case let .restart(title, detail) = read.content {
            RecoveryCard(title: title, detail: detail) {
                FoodCapsuleButton(title: "Restart Goose", kind: .main, enabled: read.enabled,
                                  accessibilityId: "arrival.restart") { send(.restart(read.generation)) }
            }
        }
    }
}
