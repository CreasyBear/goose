import GooseAppState
import SwiftUI

/// A compound's mark, 8 wide, before its name in every list. The twin of `GooseCompoundMark.kt`.
///
/// Four colours in four shapes: places 0 to 3 are a dot, 4 to 7 a square, 8 to 11 a ring, 12 to 15 a square ring. The
/// seventeenth compound repeats the first mark. A compound with no curve is a grey ring. One that was never logged draws
/// nothing and takes no room, so leave out the gap after it too: see `isDrawn`.
///
/// A screen reader skips it, because the name follows.
struct GooseCompoundMark: View {
    /// The mark is 8 wide.
    static let size: CGFloat = 8
    private static let ringWidth: CGFloat = 2

    @Environment(\.gooseCoreTheme) private var theme

    let mark: GooseMark

    var body: some View {
        if mark.isDrawn {
            shape
                .frame(width: Self.size, height: Self.size)
                .accessibilityHidden(true)
        }
    }

    @ViewBuilder private var shape: some View {
        switch mark {
        case .place(let place):
            let color = theme.color(.textTertiary, compoundSlot: place)
            switch Self.form(place) {
            case 0: Circle().fill(color)
            case 1: Rectangle().fill(color)
            case 2: Circle().strokeBorder(color, lineWidth: Self.ringWidth)
            default: Rectangle().strokeBorder(color, lineWidth: Self.ringWidth)
            }
        case .noCurve: Circle().strokeBorder(theme.color(.textTertiary), lineWidth: Self.ringWidth)
        case .neverLogged: EmptyView()
        }
    }

    /// Which of the four shapes a place has. Places repeat after sixteen.
    private static func form(_ place: Int) -> Int { (((place / 4) % 4) + 4) % 4 }
}

extension GooseMark {
    /// False for a compound that was never logged: nothing stands before its name.
    var isDrawn: Bool { self != .neverLogged }
}
