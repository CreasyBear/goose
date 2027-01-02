import GooseAppState
import SwiftUI

/// Where a value will stand once it has loaded: a flat bar. It does not move, and it is never a number. The twin of
/// `GoosePlaceholder.kt`.
struct GoosePlaceholder: View {
    static let height: CGFloat = 14

    let width: CGFloat

    @Environment(\.gooseCoreTheme) private var theme

    var body: some View {
        Rectangle()
            .fill(theme.color(.raised))
            .frame(width: width, height: Self.height)
            .accessibilityElement()
            .accessibilityLabel("Loading")
    }
}
