import GooseAppState
import GooseBiohack
import struct StrandCore.GooseClock
import SwiftUI

/// A recipe, changed or deleted: page type 4, a form. Its name, then one row for each dose, each with its pane. A stack that was logged
/// from it keeps what was logged. The twin of `RecipeForm.kt`.
struct RecipeForm: View {
    private struct Item: Equatable, Identifiable {
        let id: Int
        let compoundId: String
        let name: String
        var entry: DoseAmountEntry
        var route: Route
        /// Taken out, and still there to be put back until the sheet closes.
        var isOut = false
    }

    let recipe: RecipesPage.Recipe
    /// The names of the other recipes.
    let taken: [String]
    let close: () -> Void

    @Environment(GooseAppModel.self) private var model
    @Environment(GooseNoticeBoard.self) private var notices: GooseNoticeBoard?
    @State private var name: String
    @State private var items: [Item]
    @State private var open: Int?
    @State private var asksToClose = false
    @State private var working = false
    @State private var problem: String?

    private let original: [Item]

    init(recipe: RecipesPage.Recipe, taken: [String], close: @escaping () -> Void) {
        self.recipe = recipe
        self.taken = taken
        self.close = close
        original = recipe.doses.map { dose in
            Item(id: dose.index, compoundId: dose.compoundId, name: dose.compoundName ?? GooseAppModel.compoundName(dose.compoundId), entry: DoseAmountEntry(dose.quantity),
                 route: dose.route)
        }
        _name = State(initialValue: recipe.stored.name)
        _items = State(initialValue: original)
    }

    var body: some View {
        GooseCapturePage(title: recipe.stored.name, question: question, pane: pane, dismiss: { leave() }, fields: {
            GooseField(label: "Name", text: name, error: isTaken ? "Another recipe has this name" : nil, id: "recipe.name") { name = $0 }
                .accessibilityIdentifier("recipe.name")
        }, settings: {
            ForEach(items) { item in row(item) }
        }, last: {
            GooseButton(label: GooseFormatter.deleteButton(recipe.stored.name), kind: .destructive, enabled: !working) { delete() }
                .accessibilityIdentifier("recipe.delete")
        }, footer: {
            GooseSheetFooter(lines: isChanged ? ["Stacks already logged stay as they are"] : [], problem: problem, buttons: [
                GooseSheetButton(action: GooseAction(label: missing ?? (isChanged ? "Save recipe" : "No changes yet"), enabled: missing == nil && isChanged) { save() }, kind: .main),
            ], working: working)
        })
        .accessibilityIdentifier("sheet.recipe")
    }

    // MARK: What it holds

    private var typedName: String { name.trimmingCharacters(in: .whitespacesAndNewlines) }
    private var isTaken: Bool { taken.contains { $0.compare(typedName, options: .caseInsensitive) == .orderedSame } }
    private var isChanged: Bool { typedName != recipe.stored.name || items != original }

    /// What Save waits for.
    private var missing: String? {
        if typedName.isEmpty { return "Enter a name" }
        if isTaken { return "Enter another name" }
        let kept = items.filter { !$0.isOut }
        if kept.isEmpty { return "Keep at least one dose" }
        if let wrong = kept.first(where: { $0.entry.quantity == nil }) { return "Enter the dose of \(wrong.name)" }
        return nil
    }

    private func readout(_ item: Item) -> GooseReadout { GooseFormatter.amount(typed: item.entry.text, unit: item.entry.unit) }
    private func mark(_ item: Item) -> GooseMark? { model.presentBundle.map { RecoveryBoard.mark(JournalPage.canonical(item.compoundId), $0) } }

    @ViewBuilder private func row(_ item: Item) -> some View {
        if item.isOut {
            GooseListRow(title: GooseFormatter.removedDose(readout(item), compound: item.name), kind: .fact(), inSheet: true,
                         action: GooseAction(label: "Put back", spoken: "Put back \(item.name)") { change(item.id) { $0.isOut = false } })
        } else {
            GooseListRow(title: item.name, detail: GooseFormatter.route(item.route), mark: mark(item),
                         kind: .link(item.entry.quantity == nil ? "Enter an amount" : readout(item).text), inSheet: true) { open = item.id }
                .accessibilityIdentifier("recipe.dose.\(item.id)")
        }
    }

    private func change(_ id: Int, _ edit: (inout Item) -> Void) {
        guard let place = items.firstIndex(where: { $0.id == id }) else { return }
        edit(&items[place])
    }

    // MARK: One dose

    private var pane: GooseCapturePane? {
        guard let open, let item = items.first(where: { $0.id == open }) else { return nil }
        let units = model.presentBundle?.compounds.offeredUnits(item.compoundId, holding: item.entry.unit) ?? [item.entry.unit]
        return GooseCapturePane(title: "Dose", line: item.name, mark: mark(item), back: { self.open = nil }, content: {
            GooseField(label: "Amount", text: item.entry.text, unit: item.entry.unit.symbol, error: item.entry.quantity == nil ? "Enter a number above 0" : nil,
                       kind: .number, id: "recipe.amount.\(item.id)") { typed in change(item.id) { $0.entry.text = typed } }
        }, sections: [
            GooseSection("Unit", rows: {
                ForEach(units, id: \.self) { unit in
                    GooseListRow(title: unit.symbol, kind: .pick(chosen: unit == item.entry.unit), inSheet: true) { change(item.id) { $0.entry.pickedUnit = unit } }
                }
            }),
            GooseSection("Route", rows: {
                ForEach(Route.allCases, id: \.self) { route in
                    GooseListRow(title: GooseFormatter.route(route), kind: .pick(chosen: route == item.route), inSheet: true) { change(item.id) { $0.route = route } }
                }
            }),
        ], footer: {
            GooseSheetFooter(lines: [], buttons: [
                GooseSheetButton(action: GooseAction(label: "Take out of the recipe", spoken: "Take \(item.name) out of the recipe") {
                    change(item.id) { $0.isOut = true }
                    self.open = nil
                }, kind: .secondary),
            ])
        })
    }

    // MARK: Leaving, saving

    private func leave() {
        guard !working else { return }
        if isChanged { asksToClose = true } else { close() }
    }

    private var question: GooseSheetQuestion? {
        guard asksToClose else { return nil }
        return GooseSheetQuestion(title: "Close without saving?", sentences: ["The recipe stays as it was."], buttons: [
            GooseSheetButton(action: GooseAction(label: "Discard changes") { close() }, kind: .destructive),
            GooseSheetButton(action: GooseAction(label: "Keep editing") { asksToClose = false }, kind: .main),
        ])
    }

    private func save() {
        guard !working, missing == nil else { return }
        let stored = recipe.stored, name = typedName, now = model.sessionSnapshot().epochSeconds
        let kept = items.filter { !$0.isOut }
        let changed: StackRecipeRecord
        do {
            let doses = try kept.compactMap { item -> StackRecipeItem? in
                guard let quantity = item.entry.quantity, stored.items.indices.contains(item.id) else { return nil }
                // What the form does not show stays: how it is released, its preset, its site rule, its place in time.
                var dose = stored.items[item.id]
                (dose.doseAmount, dose.doseUnit, dose.route) = (quantity.amount, quantity.unit, item.route)
                return dose
            }
            changed = try StackRecipeRecord(id: stored.id, name: name, timingLabel: stored.timingLabel, defaultHourMin: stored.defaultHourMin,
                                            routeDefaults: stored.routeDefaults, items: doses, active: stored.active, pinned: stored.pinned,
                                            createdAtEpochSec: stored.createdAtEpochSec, updatedAtEpochSec: now)
        } catch {
            problem = GooseAppModel.reason(error)
            return
        }
        write { try await $0.saveStackRecipe(changed) } then: { await SupplyNotices.saved("recipe", in: $0, board: $1) }
    }

    /// At once, with its Undo. The stacks that were logged from it stay.
    private func delete() {
        let id = recipe.id, title = GooseFormatter.deleted(recipe.stored.name)
        write {
            guard try await $0.deleteStackRecipe(id) else { throw GooseStoreError.notFound }
        } then: { await SupplyNotices.saved("recipe", in: $0, board: $1, title: title, changes: ["Stacks already logged stay"]) }
    }

    private func write(_ work: @escaping @Sendable (SqliteBiohackStore) async throws -> Void,
                       then say: @escaping @MainActor (GooseAppModel, GooseNoticeBoard?) async -> Void) {
        let model = self.model, notices = self.notices
        guard !working, let write = model.write(source: model.mode, failure: "Not saved", { store, _ in
            try await store.withJournal(.liveJournal) { journal, _ in try await work(journal) }
            return nil
        }) else { return }
        working = true
        problem = nil
        Task {
            switch await write.value {
            case .saved:
                close()
                await say(model, notices)
            case .failed(let message), .partial(let message):
                working = false
                problem = message
            }
        }
    }
}
