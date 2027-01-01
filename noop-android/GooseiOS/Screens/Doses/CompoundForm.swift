import GooseAppState
import GooseBiohack
import struct StrandCore.GooseClock
import SwiftUI

// The two sheets of the library: a compound that is there, and a new one. The twins are in `CompoundForm.kt`.

/// Every write of the two sheets: one tap, one write, one Undo.
@MainActor
private enum CompoundWrites {
    /// Nil when it was saved, else the words that say why not.
    static func run(_ model: GooseAppModel, _ work: @escaping @Sendable (SqliteBiohackStore) async throws -> Void) async -> String? {
        guard let write = model.write(source: model.mode, failure: "Not saved", { store, _ in
            try await store.withJournal(.liveJournal) { journal, _ in try await work(journal) }
            return nil
        }) else { return GooseFormatter.stepDidNotWork }
        switch await write.value {
        case .saved: return nil
        case .failed(let message), .partial(let message): return message
        }
    }
}

// MARK: - A compound that is there

/// What Goose knows of a compound: its usual dose, how it is taken, its half-life and where that is from. The half-life can be the user's
/// own for any compound with a curve. One that the user added can be changed and deleted. A compound of Goose's own has no Delete.
struct CompoundSheet: View {
    private enum Pane { case dose, route, halfLife }

    let spec: PkCompoundSpec
    let hasDoses: Bool
    /// Opens the Log sheet with it, or nothing while no day can be logged on.
    let log: (() -> Void)?
    let openDoses: () -> Void
    let close: () -> Void

    @Environment(GooseAppModel.self) private var model
    @Environment(GooseNoticeBoard.self) private var notices: GooseNoticeBoard?
    @State private var name: String
    @State private var usual: DoseAmountEntry
    @State private var route: Route
    @State private var hours: String
    @State private var pane: Pane?
    @State private var asksToClose = false
    @State private var working = false
    @State private var problem: String?

    private let openedUsual: DoseAmountEntry
    private let openedHours: String

    init(spec: PkCompoundSpec, hasDoses: Bool, log: (() -> Void)?, openDoses: @escaping () -> Void, close: @escaping () -> Void) {
        self.spec = spec
        self.hasDoses = hasDoses
        self.log = log
        self.openDoses = openDoses
        self.close = close
        openedUsual = GooseCompoundResolver.usualEntry(of: spec)
        openedHours = spec.halfLifeHours.map { DoseQuantity($0, .mg).exactAmountText } ?? ""
        _name = State(initialValue: spec.name)
        _usual = State(initialValue: openedUsual)
        _route = State(initialValue: spec.defaultRoute)
        _hours = State(initialValue: openedHours)
    }

    private var isOwn: Bool { spec.category == .custom }
    /// The compound without the user's own half-life.
    private var base: PkCompoundSpec? {
        model.presentBundle?.compounds.customCompounds.first { $0.id == spec.id } ?? PkCompoundCatalog.findByIdOrAlias(spec.id)
    }
    private var hasOwnHalfLife: Bool { model.presentBundle?.compounds.overrides.contains { JournalPage.canonical($0.compoundId) == spec.id } ?? false }
    private var typedName: String { name.trimmingCharacters(in: .whitespacesAndNewlines) }
    private var isChanged: Bool { isOwn && (typedName != spec.name || usual != openedUsual || route != spec.defaultRoute) }
    private var usualIsWrong: Bool { !usual.text.trimmingCharacters(in: .whitespaces).isEmpty && usual.quantity == nil }
    private var mark: GooseMark? { model.presentBundle.map { RecoveryBoard.mark(spec.id, $0) } }

    private var missing: String? {
        if typedName.isEmpty { return "Enter a name" }
        if usualIsWrong { return "Enter the usual dose" }
        return nil
    }

    var body: some View {
        GooseCapturePage(title: spec.name, question: question, pane: shownPane, dismiss: { leave() }, fields: {
            if isOwn {
                GooseField(label: "Name", text: name, id: "compound.name") { name = $0 }.accessibilityIdentifier("compound.name")
            }
        }, settings: {
            let dose = usual.quantity.map { GooseFormatter.amount($0.amount, unit: $0.unit) }
            GooseListRow(title: "Usual dose", detail: isOwn || dose == nil ? nil : "Usual in Goose",
                         kind: isOwn ? .link(dose?.text ?? "Not set") : .fact(dose == nil ? "Not set" : "", readout: dose), inSheet: true,
                         open: isOwn ? { pane = .dose } : nil)
                .accessibilityIdentifier("compound.usual")
            GooseListRow(title: "Route", detail: isOwn ? nil : "Usual in Goose",
                         kind: isOwn ? .link(GooseFormatter.route(route)) : .fact(GooseFormatter.route(route)), inSheet: true, open: isOwn ? { pane = .route } : nil)
            if let halfLife = spec.halfLifeHours {
                GooseListRow(title: "Half-life", detail: hasOwnHalfLife ? "Yours" : range, kind: .link(GooseFormatter.halfLife(hours: halfLife).text), inSheet: true) {
                    pane = .halfLife
                }
                .accessibilityIdentifier("compound.halfLife")
            } else {
                GooseListRow(title: "Half-life", kind: .reading(.missing(.noCurve)), inSheet: true)
            }
            if !spec.provenance.citation.isEmpty {
                GooseListRow(title: "Where this came from", detail: spec.provenance.citation, kind: .fact(), inSheet: true)
            }
            if hasDoses { GooseListRow(title: "Its doses", kind: .link(), inSheet: true) { openDoses() } }
        }, last: {
            if isOwn {
                GooseButton(label: GooseFormatter.deleteButton(spec.name), kind: .destructive, enabled: !working) { delete() }
                    .accessibilityIdentifier("compound.delete")
            }
        }, footer: {
            GooseSheetFooter(lines: isChanged ? ["Doses already logged do not change"] : [], problem: problem, buttons: buttons, working: working)
        })
        .accessibilityIdentifier("sheet.compound")
    }

    private var range: String? {
        guard let hours = spec.halfLifeHours, let range = spec.provenance.halfLifeRangeHours, range.contains(hours), range.lowerBound < range.upperBound else { return nil }
        return GooseFormatter.halfLifeRange(low: range.lowerBound, high: range.upperBound)
    }

    private var buttons: [GooseSheetButton] {
        if isChanged {
            return [GooseSheetButton(action: GooseAction(label: missing ?? "Save compound", enabled: missing == nil) { save() }, kind: .main)]
        }
        return [GooseSheetButton(action: GooseAction(label: "Log dose", spoken: "Log \(spec.name)", enabled: log != nil && !model.writing) { log?() }, kind: .main)]
    }

    // MARK: Panes

    private var shownPane: GooseCapturePane? {
        let back = { self.pane = nil }
        switch pane {
        case nil: return nil
        case .dose:
            return GooseCapturePane(title: "Usual dose", line: spec.name, mark: mark, back: back, content: {
                GooseField(label: "Usual dose", text: usual.text, unit: usual.unit.symbol, error: usualIsWrong ? "Enter a number above 0" : nil, kind: .number,
                           id: "compound.usual.amount") { usual.text = $0 }
            }, sections: [GooseSection("Unit", rows: {
                // A unit of another kind would leave its doses, programs and vials with a compound that cannot be measured.
                ForEach(spec.units(), id: \.self) { unit in
                    GooseListRow(title: unit.symbol, kind: .pick(chosen: unit == usual.unit), inSheet: true) { usual.pickedUnit = unit }
                }
            })])
        case .route:
            return GooseCapturePane(title: "Route", line: spec.name, mark: mark, back: back, content: {}, sections: [GooseSection(rows: {
                ForEach(Route.allCases, id: \.self) { one in
                    GooseListRow(title: GooseFormatter.route(one), kind: .pick(chosen: one == route), inSheet: true) {
                        route = one
                        back()
                    }
                }
            })])
        case .halfLife:
            return halfLifePane
        }
    }

    private var halfLifePane: GooseCapturePane {
        let typed = DoseAmountEntry(text: hours, unit: .mg).quantity?.amount
        let refused = typed.flatMap(Self.refused)
        let own = base?.halfLifeHours
        var buttons = [GooseSheetButton(action: GooseAction(label: typed == nil ? "Enter the half-life" : hours == openedHours ? "No changes yet" : "Save half-life",
                                                            enabled: typed != nil && refused == nil && hours != openedHours) { saveHalfLife(typed) }, kind: .main)]
        if hasOwnHalfLife {
            buttons.insert(GooseSheetButton(action: GooseAction(label: isOwn ? "Use the first one" : "Use Goose's") { clearHalfLife() }, kind: .secondary), at: 0)
        }
        return GooseCapturePane(title: "Half-life", line: spec.name, mark: mark, back: {
            hours = openedHours
            problem = nil
            pane = nil
        }, content: {
            VStack(alignment: .leading, spacing: GooseSpacing.s16) {
                GooseField(label: "Hours until half is gone", text: hours, unit: "h", error: hours.isEmpty || typed != nil ? refused : "Enter a number above 0", kind: .number,
                           id: "compound.halfLife.hours") { hours = $0 }
                    .accessibilityIdentifier("compound.halfLife.hours")
                if let typed, refused == nil { GooseText(GooseFormatter.halfLife(hours: typed), role: .body) }
            }
        }, sections: hasOwnHalfLife ? [GooseSection(rows: {
            GooseListRow(title: isOwn ? "As you added it" : "In Goose", kind: .reading(own.map { .value(GooseFormatter.halfLife(hours: $0)) } ?? .missing(.notRecorded)), inSheet: true)
        })] : [], footer: {
            GooseSheetFooter(lines: ["Every level of it is drawn again, also of doses already logged"], problem: problem, buttons: buttons, working: working)
        })
    }

    /// The core's own limits for a half-life, in its words. They are those of a compound that is added.
    private static func refused(_ hours: Double) -> String? {
        do {
            _ = try NewCompound(requestId: "half-life", name: "half-life", unit: .mg, route: .oral, halfLifeHours: hours).spec()
            return nil
        } catch { return GooseAppModel.reason(error) }
    }

    // MARK: Leaving, saving

    private func leave() {
        guard !working else { return }
        if isChanged || (pane == .halfLife && hours != openedHours) { asksToClose = true } else { close() }
    }

    private var question: GooseSheetQuestion? {
        guard asksToClose else { return nil }
        return GooseSheetQuestion(title: "Close without saving?", sentences: ["The compound stays as it was."], buttons: [
            GooseSheetButton(action: GooseAction(label: "Discard changes") { close() }, kind: .destructive),
            GooseSheetButton(action: GooseAction(label: "Keep editing") { asksToClose = false }, kind: .main),
        ])
    }

    private func save() {
        guard missing == nil, var changed = base else { return }
        // Its id stays, so every dose, program and vial still names it.
        changed.name = typedName
        changed.defaultRoute = route
        changed.defaultDose = usual.quantity ?? DoseQuantity(0, usual.unit)
        write(kind: "compound") { [changed] in try await $0.upsertCustomCompound(changed) }
    }

    private func saveHalfLife(_ typed: Double?) {
        guard let typed else { return }
        let id = spec.id, now = model.sessionSnapshot().epochSeconds
        write(kind: "halfLife") {
            try await $0.upsertCompoundOverride(try PkCompoundOverride(compoundId: id, overrideHalfLifeHours: typed, updatedAtEpochSec: now))
        }
    }

    private func clearHalfLife() {
        let id = spec.id
        write(kind: "halfLife", title: GooseFormatter.savedNotice(spec.name)) { _ = try await $0.deleteCompoundOverride(id) }
    }

    /// At once, with its programs and its vials. The notice says what went and how many doses stay.
    private func delete() {
        let id = spec.id
        let vials = (model.presentBundle?.vials ?? []).filter { JournalPage.canonical($0.compoundId) == id && $0.deletedAtEpochSec == nil }.map(\.label)
        write(kind: "compound", title: GooseFormatter.deleted(spec.name), changes: { operation in
            [GooseFormatter.wentWith(programs: operation.counts["programs"] ?? 0, vials: vials, doses: operation.counts["loggedDoses"] ?? 0)].compactMap { $0 }
        }) {
            guard try await $0.deleteCustomCompound(id) else { throw GooseStoreError.notFound }
        }
    }

    private func write(kind: String, title: String? = nil, changes: @escaping (UndoableOperation) -> [String] = { _ in [] },
                       _ work: @escaping @Sendable (SqliteBiohackStore) async throws -> Void) {
        guard !working else { return }
        let model = self.model, notices = self.notices
        working = true
        problem = nil
        Task {
            if let message = await CompoundWrites.run(model, work) {
                working = false
                problem = message
                return
            }
            close()
            await SupplyNotices.saved(kind, in: model, board: notices, title: title, telling: changes)
        }
    }
}

// MARK: - A new compound

/// A compound of the user's own. Nothing is filled in: no dose, no unit, no route and no half-life (LIBRARY-045).
struct NewCompoundSheet: View {
    private enum Pane { case unit, route, dose }

    /// There is one of that name already, and this opens it.
    let open: (PkCompoundSpec) -> Void
    let close: () -> Void

    @Environment(GooseAppModel.self) private var model
    @Environment(GooseNoticeBoard.self) private var notices: GooseNoticeBoard?
    @State private var draft: GooseOwnCompoundDraft
    @State private var pane: Pane?
    @State private var asksToClose = false
    @State private var working = false
    @State private var problem: String?
    @State private var known: PkCompoundSpec?

    init(name: String, open: @escaping (PkCompoundSpec) -> Void, close: @escaping () -> Void) {
        self.open = open
        self.close = close
        _draft = State(initialValue: GooseOwnCompoundDraft(name: name))
    }

    private var isTyped: Bool { !(draft.name + draft.halfLife + draft.usual).isEmpty || draft.unit != nil || draft.route != nil }

    var body: some View {
        let missing = draft.problem.map { $0.hasSuffix(".") ? String($0.dropLast()) : $0 }
        GooseCapturePage(title: "New compound", question: question, pane: shownPane, dismiss: { leave() }, fields: {
            VStack(alignment: .leading, spacing: GooseSpacing.s16) {
                GooseField(label: "Name", text: draft.name, id: "compound.new.name") {
                    draft.name = $0
                    known = nil
                }
                .accessibilityIdentifier("compound.new.name")
                GooseField(label: "Half-life", text: draft.halfLife, unit: "h", kind: .number, id: "compound.new.halfLife") { draft.halfLife = $0 }
                GooseText("With no half-life it is logged without a curve.", role: .detail)
            }
        }, settings: {
            GooseListRow(title: "Unit", kind: .link(draft.unit?.symbol ?? "Choose"), inSheet: true) { pane = .unit }
            GooseListRow(title: "Route", kind: .link(draft.route.map { GooseFormatter.route($0) } ?? "Choose"), inSheet: true) { pane = .route }
            GooseListRow(title: "Usual dose", kind: .link(draft.usualDose.map { GooseFormatter.amount($0.amount, unit: $0.unit).text } ?? "Not set"), inSheet: true) {
                pane = draft.unit == nil ? .unit : .dose
            }
        }, footer: {
            GooseSheetFooter(lines: [draft.compound?.assumes].compactMap { $0 }, problem: known.map { GooseFormatter.nameTaken($0.name) } ?? problem,
                             retry: known.map { spec in GooseAction(label: "Open", spoken: "Open \(spec.name)") { open(spec) } }, buttons: [
                GooseSheetButton(action: GooseAction(label: missing ?? "Add compound", enabled: missing == nil) { save() }, kind: .main),
            ], working: working)
        })
        .accessibilityIdentifier("sheet.newCompound")
    }

    private var shownPane: GooseCapturePane? {
        let back = { self.pane = nil }, line = draft.name.isEmpty ? nil : draft.name
        switch pane {
        case nil: return nil
        case .unit:
            return GooseCapturePane(title: "Unit", line: line, back: back, content: {}, sections: [GooseSection(rows: {
                ForEach(DoseUnit.allCases, id: \.self) { unit in
                    GooseListRow(title: unit.symbol, kind: .pick(chosen: draft.unit == unit), inSheet: true) {
                        // An amount typed in one unit is never read in another.
                        var entry = DoseAmountEntry(text: draft.usual, unit: draft.unit ?? unit)
                        entry.pickedUnit = unit
                        (draft.unit, draft.usual) = (unit, entry.text)
                        back()
                    }
                }
            })])
        case .route:
            return GooseCapturePane(title: "Route", line: line, back: back, content: {}, sections: [GooseSection(rows: {
                ForEach(Route.allCases, id: \.self) { route in
                    GooseListRow(title: GooseFormatter.route(route), kind: .pick(chosen: draft.route == route), inSheet: true) {
                        draft.route = route
                        back()
                    }
                }
            })])
        case .dose:
            return GooseCapturePane(title: "Usual dose", line: line, back: back, content: {
                VStack(alignment: .leading, spacing: GooseSpacing.s16) {
                    GooseField(label: "Usual dose", text: draft.usual, unit: draft.unit?.symbol, error: draft.usual.isEmpty || draft.usualDose != nil ? nil : "Enter a number above 0",
                               kind: .number, id: "compound.new.usual") { draft.usual = $0 }
                    GooseText("It is offered when you log it, and never filled in.", role: .detail)
                }
            })
        }
    }

    private func leave() {
        guard !working else { return }
        if isTyped { asksToClose = true } else { close() }
    }

    private var question: GooseSheetQuestion? {
        guard asksToClose else { return nil }
        return GooseSheetQuestion(title: "Close without saving?", sentences: ["The compound is not saved yet."], buttons: [
            GooseSheetButton(action: GooseAction(label: "Discard compound") { close() }, kind: .destructive),
            GooseSheetButton(action: GooseAction(label: "Keep editing") { asksToClose = false }, kind: .main),
        ])
    }

    private func save() {
        guard !working, let new = draft.compound, draft.problem == nil else { return }
        final class Answer: @unchecked Sendable { var added: CompoundAdded? }
        let model = self.model, notices = self.notices, answer = Answer()
        working = true
        problem = nil
        Task {
            let failed = await CompoundWrites.run(model) { answer.added = try await $0.addCompound(new) }
            working = false
            if let failed {
                problem = failed
                return
            }
            switch answer.added {
            case .exists(let spec): known = spec
            case .added:
                close()
                await SupplyNotices.saved("compound", in: model, board: notices)
            case nil: problem = GooseFormatter.stepDidNotWork
            }
        }
    }
}
