import GooseAppState
import SwiftUI

/// The question a tap asks when the store cannot bring back what it takes away (SHARED-045). Every word of it that is the
/// same everywhere is here, so one edit changes them all.
enum GooseAskFirstWords {
    static let cannotUndo = "This cannot be undone."
    static let delete = "Delete"
    static let keep = "Keep"

    /// Before a form that is not saved is closed.
    static let discard = "Discard"
    static let keepEditing = "Keep editing"
    static let notSavedYet = "It is not saved yet."
    static func discardTitle(_ name: String) -> String { "Discard \(name)?" }

    static func deleteTitle(_ name: String) -> String { "Delete \(name)?" }
}

/// Asked in place of the button that was tapped: what goes, what goes with it, and that it is for good.
struct GooseAskFirst: View {
    let title: String
    /// What goes with it and what stays, in whole sentences.
    let detail: String
    var confirm = GooseAskFirstWords.delete
    /// The confirm and keep buttons are `<id>.confirm` and `<id>.keep`.
    let id: String
    let onConfirm: @MainActor () -> Void
    let onKeep: @MainActor () -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: GooseSpacing.s12) {
            VStack(alignment: .leading, spacing: GooseSpacing.s4) {
                Text(title).gooseType(.labelMedium, color: .contentPrimary)
                Text("\(detail) \(GooseAskFirstWords.cannotUndo)").gooseType(.label, color: .contentSecondary)
            }
            .fixedSize(horizontal: false, vertical: true)
            .accessibilityElement(children: .combine)
            HStack(spacing: GooseSpacing.s16) {
                GoosePill(model: PillSpec(kind: .glass, actions: [CoreAction("\(id).keep", GooseAskFirstWords.keep)])) { _ in onKeep() }
                    .accessibilityIdentifier("\(id).keep")
                Spacer(minLength: GooseSpacing.s8)
                GoosePill(model: PillSpec(kind: .destructive, actions: [CoreAction("\(id).confirm", confirm)])) { _ in onConfirm() }
                    .accessibilityIdentifier("\(id).confirm")
            }
        }
    }
}
