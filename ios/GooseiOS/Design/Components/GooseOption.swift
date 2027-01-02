import GooseAppState
import SwiftUI

/// A 44 high pill on Pressed, 12 on each side of its label. The chosen one has a white outline. The twin of `GooseOption.kt`.
///
/// For recent items and a suggestion on a sheet, and for the compounds or measurements under the plots of an Analysis page,
/// where each has its mark. A suggestion fills only what it names. `label` is a whole name and wraps: a name too long for
/// the line has the line to itself.
struct GooseOption: View {
    /// The height, and the least a finger needs both ways.
    static let height: CGFloat = 44

    let label: String
    let chosen: Bool
    var mark: GooseMark?
    var enabled = true
    let press: () -> Void

    var body: some View {
        Button(action: press) {
            HStack(spacing: GooseSpacing.s8) {
                if let mark, mark.isDrawn { GooseCompoundMark(mark: mark) }
                GooseText(label, role: .choice, color: enabled ? .textPrimary : .textTertiary)
                    .multilineTextAlignment(.center)
            }
            .padding(.horizontal, GooseSpacing.s12)
            .padding(.vertical, GooseSpacing.s8)
            .frame(minWidth: Self.height, minHeight: Self.height)
            .goosePillShape(fill: enabled ? .pressed : .raised, outlined: chosen)
        }
        .buttonStyle(GoosePressStyle())
        .disabled(!enabled)
        .accessibilityAddTraits(chosen ? .isSelected : [])
    }
}

extension View {
    /// The shape an option and an answer share: a filled pill, with the outline that says it is chosen.
    func goosePillShape(fill: GooseColorRole?, outlined: Bool) -> some View {
        modifier(GoosePillShape(fill: fill, outlined: outlined))
    }
}

private struct GoosePillShape: ViewModifier {
    private static let outlineWidth: CGFloat = 1.5

    @Environment(\.gooseCoreTheme) private var theme

    let fill: GooseColorRole?
    let outlined: Bool

    func body(content: Content) -> some View {
        content
            .background { if let fill { Capsule().fill(theme.color(fill)) } }
            .overlay { if outlined { Capsule().strokeBorder(theme.color(.textPrimary), lineWidth: Self.outlineWidth) } }
            .contentShape(Capsule())
    }
}
