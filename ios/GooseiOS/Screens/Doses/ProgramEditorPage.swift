import GooseAppState
import GooseBiohack
import GooseCore
import SwiftUI

enum ProgramEditIntent {
    case close
    case finishTyping
    case open(ProgramEditorStart)
    case save(ProgramEditorDraft)
    case delete
    case add(NewCompound)
}

struct ProgramEditorPresentation {
    enum Progress: String {
        case checking = "Checking program"
        case saving = "Saving program"
        case deleting = "Deleting program"
        case adding = "Adding compound"
        case closing = "Closing editor"
    }

    struct Row: Identifiable {
        let id: String
        let title: String
        let detail: String
    }

    let snapshot: ProgramEditorRead
    let opened: ProgramEditorDraft?
    let rows: [Row]
    let compounds: GooseCompoundResolver
    let added: CompoundAdded?
    let suggestions: [GooseDoseRecord]
    let keyboardOpen: Bool
    let slots: [String: Int]
    let timeZone: TimeZone
    let deleteName: String?
    let progress: Progress?
    var pending: Bool { progress != nil }
    let writable: Bool
    let failure: String?
}

struct ProgramEditorPage: View {
    let start: ProgramEditorStart
    let read: ProgramEditorPresentation
    let send: (ProgramEditIntent) -> Void

    var body: some View {
        if let opened = read.opened {
            ProgramFields(opened: opened, read: read, send: send)
        } else {
            GooseLibraryPage(header: GooseHeader(title: "Programs"), finder: {
                HStack {
                    GooseButton(label: "Close", kind: .quiet) { send(.close) }
                        .accessibilityIdentifier("schedule.list.close")
                    Spacer()
                    GooseButton(label: "New program", kind: .quiet, icon: .plus) { send(.open(.new)) }
                        .accessibilityIdentifier("schedule.new")
                }
            }, card: {
                if let message = read.failure ?? read.snapshot.editableReason {
                    GooseProblemLine(text: message)
                }
                if case .edit = start, let name = read.deleteName {
                    GooseButton(label: GooseFormatter.deleteProgramButton(name), kind: .destructive,
                                enabled: read.writable, working: read.pending) { send(.delete) }
                        .accessibilityIdentifier("schedule.delete")
                }
            }, groups: [GooseLibraryGroup(items: read.rows)], row: { row in
                GooseListRow(title: row.title, detail: row.detail, kind: .link()) { send(.open(.edit(id: row.id))) }
                    .accessibilityIdentifier("schedule.row.\(row.id)")
            }, empty: {
                GooseText("No programs yet", role: .body)
            })
        }
    }
}

private struct ProgramFields: View {
    private enum Pane { case compound, route, release, unit, cadence, custom }
    let opened: ProgramEditorDraft
    let read: ProgramEditorPresentation
    let send: (ProgramEditIntent) -> Void
    @State private var draft: ProgramEditorDraft
    @State private var pane: Pane?
    @State private var search = ""
    @State private var custom = GooseOwnCompoundDraft()
    @State private var onReview: Bool
    @State private var discarding = false

    init(opened: ProgramEditorDraft, read: ProgramEditorPresentation, send: @escaping (ProgramEditIntent) -> Void) {
        self.opened = opened
        self.read = read
        self.send = send
        _draft = State(initialValue: opened)
        _onReview = State(initialValue: opened.base.id != nil)
    }

    private var changed: Bool { draft != opened || !custom.name.isEmpty || !custom.halfLife.isEmpty || !custom.usual.isEmpty || custom.unit != nil || custom.route != nil }
    private var spec: PkCompoundSpec? {
        if let added = read.added?.compound, added.id == draft.base.compoundId { return added }
        return read.compounds.spec(draft.base.compoundId)
    }

    var body: some View {
        GooseCapturePage(title: opened.base.id == nil ? "New program" : "Edit program", pane: shownPane, dismiss: {
            if changed { discarding = true } else { send(.close) }
        }, kinds: {
            GooseChoice(options: ProgramEditorShape.allCases.map { .init(id: $0.tab, label: $0.tab) },
                        selected: draft.kind.tab) { tab in
                guard let shape = ProgramEditorShape.allCases.first(where: { $0.tab == tab }) else { return }
                draft.kind = shape
                if shape == .steppedTitration && draft.steps.isEmpty { addStep() }
                onReview = false
            }
        }, recent: {
            VStack(alignment: .leading, spacing: GooseSpacing.s8) {
                GooseListRow(title: spec?.name ?? CompoundName.unknown, kind: .link("All"), inSheet: true) { pane = .compound }
                    .accessibilityIdentifier("schedule.compound")
                if opened.base.id == nil, !onReview, !read.suggestions.isEmpty {
                    GooseText("Your usual doses", role: .detail)
                    ForEach(read.suggestions, id: \.id) { dose in
                        if let item = read.compounds.spec(dose.compoundId) {
                            GooseListRow(title: item.name, detail: GooseFormatter.route(dose.route ?? item.defaultRoute),
                                kind: .link(readout: GooseFormatter.amount(dose.amount, unit: dose.unit)), inSheet: true) {
                                draft.chooseUsual(dose)
                            }
                        }
                    }
                }
            }
        }, fields: {
            VStack(alignment: .leading, spacing: GooseSpacing.s16) {
                if draft.kind == .steppedTitration {
                    steps
                } else {
                    amount("One dose", $draft.base.dose, id: "schedule.amount")
                }
                switch draft.kind {
                case .dailyStack: extras
                case .steppedTitration: EmptyView()
                case .onOffCycle:
                    GooseFieldPair {
                        length("Days on", $draft.onDays, id: "schedule.cycle.on")
                    } second: {
                        length("Days off", $draft.offDays, id: "schedule.cycle.off")
                    }
                case .nOf1Trial:
                    length("Before · No dose", $draft.baselineDays, id: "schedule.trial.baseline")
                    length("During · Take dose", $draft.activeDays, id: "schedule.trial.active")
                    length("After · No dose", $draft.washoutDays, id: "schedule.trial.washout")
                }
            }
        }, settings: {
            GooseListRow(title: "Unit", kind: .link(draft.base.unit.symbol), inSheet: true) { pane = .unit }
            GooseListRow(title: "Route", kind: .link((draft.base.route ?? spec?.defaultRoute)?.label ?? "Choose"),
                         inSheet: true) { pane = .route }
                .accessibilityIdentifier("schedule.route")
            GooseListRow(title: "Release", kind: .link((draft.base.formulation ?? spec?.defaultFormulation)?.label ?? "Choose"),
                         inSheet: true) { pane = .release }
            GooseListRow(title: "How often", kind: .link(draft.base.recurrence.label), inSheet: true) { pane = .cadence }
                .accessibilityIdentifier("schedule.repeat")
            GooseTimeFields(hour: $draft.base.hour, minute: $draft.base.minute)
            Toggle("Active", isOn: $draft.base.active)
                .gooseType(.labelMedium, color: .contentPrimary)
                .frame(minHeight: GooseSpacing.touchTarget)
                .accessibilityIdentifier("schedule.active")
        }, last: {
            VStack(alignment: .leading, spacing: GooseSpacing.s16) {
                if onReview { review }
                if let name = read.deleteName {
                    GooseButton(label: GooseFormatter.deleteProgramButton(name), kind: .destructive, enabled: read.writable) {
                        send(.delete)
                    }
                    .accessibilityIdentifier("schedule.delete")
                }
            }
        }, footer: { footer })
        .disabled(read.pending)
        .interactiveDismissDisabled(changed || read.pending)
        .alert(read.snapshot.lossQuestion, isPresented: $discarding) {
            Button(GooseAskFirstWords.discard, role: .destructive) { send(.close) }
            Button(GooseAskFirstWords.keepEditing, role: .cancel) {}
        } message: { Text(GooseAskFirstWords.notSavedYet) }
        .onChange(of: read.added) { _, result in
            guard let result else { return }
            choose(result.compound)
            custom = GooseOwnCompoundDraft()
        }
    }

    private var footer: some View {
        let action = GooseCaptureAction(title: onReview ? "Save program" : "Review",
            isEnabled: draft.problem == nil && read.writable,
            identifier: onReview ? "schedule.save" : "schedule.next") {
                if onReview { send(.save(draft)) } else { onReview = true }
            }
        return VStack(spacing: GooseSpacing.s8) {
            if let problem = read.failure ?? draft.problem?.message {
                GooseProblemLine(text: problem).accessibilityIdentifier("schedule.error")
            }
            if read.keyboardOpen {
                GooseButton(label: "Done", kind: .quiet) { send(.finishTyping) }
                    .accessibilityIdentifier("entry.keyboardDone")
            } else if onReview {
                GooseText(draft.base.summary, role: .detail)
            }
            GooseButton(label: action.title, kind: .main, enabled: action.isEnabled, working: read.pending) { action.action() }
                .accessibilityValue(Text(verbatim: read.progress?.rawValue ?? ""))
                .accessibilityIdentifier(action.identifier)
        }
    }

    private func amount(_ title: String, _ dose: Binding<DoseAmountEntry>, id: String) -> some View {
        GooseField(label: title, text: dose.wrappedValue.text, unit: dose.wrappedValue.unit.symbol, kind: .number, id: id) {
            dose.wrappedValue.text = $0
        }
        .accessibilityIdentifier(id)
    }

    private func length(_ title: String, _ count: Binding<Int>, unit: String = "days", id: String) -> some View {
        GooseField(label: title, text: count.wrappedValue > 0 ? String(count.wrappedValue) : "", unit: unit,
                   kind: .number, id: id) { count.wrappedValue = Int($0) ?? 0 }
            .accessibilityIdentifier(id)
    }

    private func addStep() {
        draft.steps.append(.init(dose: DoseAmountEntry(unit: draft.base.unit), weeks: 4))
    }

    @ViewBuilder private var steps: some View {
        GooseFieldPair {
            amount("Step 1, each dose", $draft.base.dose, id: "schedule.amount")
        } second: {
            length("Move up after", $draft.firstLength.count, unit: draft.firstLength.unit, id: "schedule.step.0.weeks")
        }
        ForEach(draft.steps.indices, id: \.self) { index in
            let key = "schedule.step.\(index + 1)"
            GooseFieldPair {
                amount("Step \(index + 2), each dose", $draft.steps[index].dose, id: key + ".amount")
            } second: {
                length("Step length", $draft.steps[index].length.count,
                       unit: draft.steps[index].length.unit, id: key + ".weeks")
            }
            if draft.steps.count > 1 {
                GooseButton(label: "Remove step \(index + 2)", kind: .quiet) { draft.steps.remove(at: index) }
            }
        }
        GooseButton(label: "Add step", kind: .quiet, icon: .plus) { addStep() }
            .accessibilityIdentifier("schedule.step.add")
        GooseText("A step ends when its doses are logged.", role: .detail)
    }

    @ViewBuilder private var extras: some View {
        ForEach($draft.extras) { $extra in
            let usual = read.compounds.spec(extra.compoundId)
            Picker("Compound", selection: Binding(get: { extra.compoundId }, set: { id in
                guard let spec = read.compounds.spec(id) else { return }
                extra = .init(id: extra.id, compoundId: spec.id, dose: GooseCompoundResolver.usualEntry(of: spec))
            })) {
                ForEach(read.compounds.allSpecs, id: \.id) { Text($0.name).tag($0.id) }
            }
            amount("Dose", $extra.dose, id: "schedule.extra.\(extra.id).amount")
            Picker("Route", selection: $extra.route) {
                Text(usual?.defaultRoute.label ?? "Choose").tag(Route?.none)
                ForEach(Route.allCases, id: \.self) { Text($0.label).tag(Optional($0)) }
            }
            Picker("Release", selection: $extra.formulation) {
                Text(usual?.defaultFormulation.label ?? "Choose").tag(Formulation?.none)
                ForEach(Formulation.allCases, id: \.self) { Text($0.label).tag(Optional($0)) }
            }
            GooseButton(label: "Remove compound", kind: .quiet) {
                let id = extra.id
                draft.extras.removeAll { $0.id == id }
            }
        }
        Menu {
            ForEach(read.compounds.allSpecs, id: \.id) { item in
                Button(item.name) {
                    draft.extras.append(.init(id: UUID().uuidString, compoundId: item.id,
                                              dose: GooseCompoundResolver.usualEntry(of: item)))
                }
            }
        } label: { GooseText("Add compound", role: .body).frame(minHeight: GooseSpacing.touchTarget) }
        .accessibilityIdentifier("schedule.extra.add")
    }

    @ViewBuilder private var review: some View {
        ForEach(Array(draft.takenAs(read.compounds).enumerated()), id: \.offset) { _, line in
            GooseText(line, role: .body)
        }
        ForEach(draft.reviewParts, id: \.self) { GooseText($0, role: .detail) }
        let stored = read.snapshot.schedules.first { $0.id == draft.base.id }
        let start = draft.base.startDay(replacing: stored, now: read.snapshot.nowEpochSec, zone: read.snapshot.zone.pkZone)
        GooseListRow(title: "Start date", kind: .fact(GooseFormatter.longDate(start)), inSheet: true)
        if let preview = draft.preview(compounds: read.compounds, zone: read.snapshot.zone.pkZone,
                                       now: read.snapshot.nowEpochSec, replacing: stored) {
            GooseText(GooseFormatter.counted(preview.plannedDoses.count, "dose") + " in this preview", role: .detail)
            if preview.overallPeakCanonical > 0 {
                GooseText(GooseFormatter.amount(preview.overallPeakCanonical, unit: preview.displayUnit), role: .value)
                GooseText("Estimated peak", role: .detail)
            }
            GooseCompositePlot(spec: JournalPage.horizonPlot(preview, title: spec?.name ?? CompoundName.unknown,
                role: JournalPage.role(draft.base.compoundId, slots: read.slots),
                now: preview.startEpochSec, timeZone: read.timeZone)) { _ in }
                .frame(height: 168)
                .accessibilityIdentifier("schedule.preview")
            if let note = spec?.estimateNote { GooseText(note, role: .detail) }
        } else if draft.problem == nil {
            GooseText("No curve is available for this plan.", role: .detail)
        }
    }

    private func choose(_ item: PkCompoundSpec) {
        draft.pickCompound(item.id, dose: GooseCompoundResolver.usualEntry(of: item))
        pane = nil
        search = ""
    }

    private func choices<Item: Hashable>(_ title: String, items: [Item], selection: Item?,
                                          label: @escaping (Item) -> String, set: @escaping (Item) -> Void) -> GooseCapturePane {
        GooseCapturePane(title: title, back: { pane = nil }, content: { EmptyView() }, sections: [
            GooseSection(rows: {
                ForEach(items, id: \.self) { item in
                    GooseListRow(title: label(item), kind: .pick(chosen: item == selection), inSheet: true) {
                        set(item)
                        pane = nil
                    }
                }
            })
        ])
    }

    private var shownPane: GooseCapturePane? {
        switch pane {
        case nil: return nil
        case .unit:
            return choices("Unit", items: read.compounds.offeredUnits(draft.base.compoundId, holding: draft.base.unit),
                           selection: draft.base.unit, label: { $0.symbol }) { draft.pickedUnit = $0 }
        case .route:
            return choices("Route", items: Route.allCases, selection: draft.base.route ?? spec?.defaultRoute,
                           label: { $0.label }) { draft.base.route = $0 }
        case .release:
            return choices("Release", items: Formulation.allCases, selection: draft.base.formulation ?? spec?.defaultFormulation,
                           label: { $0.label }) { draft.base.formulation = $0 }
        case .cadence:
            return choices("How often", items: ProgramCadence.allCases, selection: draft.base.recurrence,
                           label: { $0.label }) { draft.base.recurrence = $0 }
        case .compound:
            let all = read.compounds.allSpecs
            let found = all.filter { item in
                search.isEmpty || item.name.localizedCaseInsensitiveContains(search)
                    || item.aliases.contains { $0.localizedCaseInsensitiveContains(search) }
            }
            return GooseCapturePane(title: "Choose compound", back: { pane = nil }, content: {
                GooseField(label: GooseFormatter.searchCompounds(all.count), text: search, placeholder: "Search compounds",
                           kind: .search, id: "schedule.search") { search = $0 }
            }, sections: [GooseSection(rows: {
                ForEach(found, id: \.id) { item in
                    GooseListRow(title: item.name, detail: item.defaultRoute.label,
                                 kind: .pick(chosen: draft.base.compoundId == item.id), inSheet: true) { choose(item) }
                }
                GooseListRow(title: "Add a compound", kind: .link(), inSheet: true) {
                    custom.name = search
                    pane = .custom
                }
            })])
        case .custom:
            return GooseCapturePane(title: "New compound", back: { pane = .compound }, content: {
                VStack(alignment: .leading, spacing: GooseSpacing.s16) {
                    GooseField(label: "Name", text: custom.name, id: "schedule.custom.name") { custom.name = $0 }
                    GooseField(label: "Half-life", text: custom.halfLife, unit: "h", kind: .number,
                               id: "schedule.custom.halfLife") { custom.halfLife = $0 }
                    Picker("Unit", selection: $custom.unit) {
                        Text("Choose").tag(DoseUnit?.none)
                        ForEach(DoseUnit.allCases, id: \.self) { Text($0.symbol).tag(Optional($0)) }
                    }
                    GooseField(label: "Usual dose", text: custom.usual, unit: custom.unit?.symbol, kind: .number,
                               id: "schedule.custom.usual") { custom.usual = $0 }
                    Picker("Route", selection: $custom.route) {
                        Text("Choose").tag(Route?.none)
                        ForEach(Route.allCases, id: \.self) { Text($0.label).tag(Optional($0)) }
                    }
                }
            }, footer: {
                GooseSheetFooter(lines: [custom.compound?.assumes].compactMap { $0 }, problem: read.failure ?? custom.problem,
                    buttons: [GooseSheetButton(action: GooseAction(label: "Use compound",
                        enabled: custom.problem == nil && read.writable) {
                        if let compound = custom.compound { send(.add(compound)) }
                    }, kind: .main)], working: read.pending)
            })
        }
    }
}

private extension ProgramEditorShape {
    var tab: String {
        switch self {
        case .dailyStack: "Same dose"
        case .steppedTitration: "Steps"
        case .onOffCycle: "On and off"
        case .nOf1Trial: "Trial"
        }
    }
}
