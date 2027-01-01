import GooseAppState
import GooseBiohack
import SwiftUI

/// A preview authorizes only the exact draft it answered. The request identity also separates
/// A → B → A and retries after a failed read.
struct VialBenchPreview: Sendable {
    struct Request: Equatable, Sendable {
        let draft: VialDraft
        let id = UUID()
    }

    struct Checked: Equatable, Sendable {
        let request: Request
        let answer: VialDraftAnswer
        let revision: UInt64

        /// Both Supply and Quick Log submit the original request with its displayed figures.
        func save(in store: GooseStoreCoordinator) async throws -> InventoryLot {
            try await store.saveVial(request.draft, confirmation: VialConfirmation(answer: answer, revision: revision))
        }
    }

    enum Problem: String, Sendable {
        case unavailable = "The vial preview could not be loaded. Nothing has been saved."
        case changed = "The journal changed. Check the vial again before saving."
    }

    private var request: Request?
    private var checked: Checked?
    private(set) var problem: Problem?

    mutating func begin(_ draft: VialDraft) -> Request {
        let next = Request(draft: draft)
        request = next
        checked = nil
        problem = nil
        return next
    }

    mutating func receive(_ answer: VialDraftAnswer, revision: UInt64, request: Request) {
        guard self.request == request else { return }
        self.request = nil
        checked = Checked(request: request, answer: answer, revision: revision)
    }

    mutating func fail(_ problem: Problem, request: Request) {
        guard self.request == request else { return }
        self.request = nil
        self.problem = problem
        checked = nil
    }

    /// Revision-checked core answer for `draft`, including unmixed or program-dosed vials that `BiohackStore.saveVial` accepts.
    func answered(for draft: VialDraft) -> Checked? {
        guard let checked, checked.request.draft == draft else { return nil }
        return checked
    }

    /// Mixed bench preview with explicit dose, positive shelf life, concentration and syringe draw.
    func ready(for draft: VialDraft) -> Checked? {
        guard let checked = answered(for: draft),
              draft.dose != nil, (draft.useWithinDays ?? 0) > 0,
              checked.answer.missing.isEmpty, checked.answer.nameTakenBy == nil,
              checked.answer.leastAmount == nil, checked.answer.strengthPerMl != nil,
              checked.answer.draw != nil else { return nil }
        return checked
    }
}

/// Quick Log keeps the capture session that opened this pane, including in Sample, while sharing the Supply vial form.
struct VialBenchEditor: View {
    let compoundId: String?
    let context: GooseCaptureWriteContext?
    /// Whether something is typed that is not saved, for the sheet around it to ask about before it closes.
    var isTyped: Binding<Bool> = .constant(false)
    let saved: () -> Void

    var body: some View {
        VialForm(lot: nil, compoundId: compoundId, deleted: [], binding: .explicit(context), embedded: true,
                 isTyped: isTyped, close: saved)
    }
}
