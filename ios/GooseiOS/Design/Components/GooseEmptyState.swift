import GooseAppState
import SwiftUI

/// Nothing here yet: what is missing, one sentence on what fills it, and one button. It stands on the page, not in a card.
/// The twin of `GooseEmptyState.kt`.
struct GooseEmptyState: View {
    let title: String
    let sentence: String
    var button: GooseAction?

    var body: some View {
        VStack(alignment: .leading, spacing: GooseSpacing.s16) {
            VStack(alignment: .leading, spacing: GooseSpacing.s4) {
                GooseText(title, role: .rowTitle)
                if !sentence.isEmpty {
                    GooseText(sentence, role: .body)
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .accessibilityElement(children: .combine)
            if let button {
                GooseButton(button, kind: .secondary)
                    .frame(maxWidth: .infinity)
            }
        }
    }
}
