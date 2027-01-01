import GooseAppState
import SwiftUI

/// Yes and No, two pills 44 high and at least 56 wide, 8 apart. The twin of `GooseAnswer.kt`.
///
/// - Not answered (`nil`): both filled, neither outlined.
/// - Answered: the chosen one has the outline of `GooseOption`, the other loses its fill and turns tertiary.
/// - A tap on the chosen one clears the answer. A tap saves at once: `change` gets what to store.
///
/// `spoken` is the question. A screen reader says it before each of the two.
struct GooseAnswer: View {
    /// The height, and the least a finger needs both ways.
    private static let height: CGFloat = 44
    private static let width: CGFloat = 56

    let answer: Bool?
    let spoken: String
    var enabled = true
    let change: (Bool?) -> Void

    var body: some View {
        HStack(spacing: GooseSpacing.s8) {
            pill("Yes", value: true)
            pill("No", value: false)
        }
        .accessibilityElement(children: .contain)
    }

    private func pill(_ word: String, value: Bool) -> some View {
        let chosen = answer == value
        let filled = answer == nil || chosen
        return Button { change(chosen ? nil : value) } label: {
            GooseText(word, role: .choice, color: enabled && filled ? .textPrimary : .textTertiary, spoken: "\(spoken), \(word)")
                .padding(.horizontal, GooseSpacing.s12)
                .padding(.vertical, GooseSpacing.s8)
                .frame(minWidth: Self.width, minHeight: Self.height)
                .goosePillShape(fill: filled ? .raised : nil, outlined: chosen)
        }
        .buttonStyle(GoosePressStyle())
        .disabled(!enabled)
        .accessibilityAddTraits(chosen ? .isSelected : [])
    }
}
