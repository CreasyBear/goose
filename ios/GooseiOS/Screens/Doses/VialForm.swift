import GooseAppState
import GooseBiohack
import GooseCore
import SwiftUI

/// A vial, new or saved: page type 4, a form. Every figure is the core's answer for what is typed (`BiohackStore.vialDraft`), asked again
/// with each change: the draw, the strength, what is left, the doses left, the last day, the name. One save writes the vial and its dose.
/// Shared across Supply (`VialsPage`) and Quick Log (`VialBenchEditor`). The twin of `VialForm.kt`.
struct VialForm: View {
    enum WriteBinding: Equatable {
        /// Supply sheet: pins the active session, store identity and generation when the form opens.
        case openingSession
        /// Quick Log pane or test host: bound to an explicitly supplied opening context (`nil` = unbound).
        case explicit(GooseCaptureWriteContext?)
    }

    private enum Pane: Equatable { case compound, unit, left, dose, mixed, useBy, name }

    private enum Prompt: Equatable {
        case close
        case coreAsk(VialBenchPreview.Request)
        case largeDose(VialBenchPreview.Request, GooseLargeAmount)
    }

    private struct JournalStamp: Sendable {
        let revision: UInt64
        let deleted: Set<String>
    }

    private struct ReadKey: Equatable {
        let draft: VialDraft
        let context: GooseCaptureWriteContext?
        let serial: Int
        let retry: Int
    }

    /// The answer, with the revision-checked request and draft that it is about.
    private struct Answered {
        let request: VialBenchPreview.Request
        let revision: UInt64
        let draft: VialDraft
        let now: VialDraftAnswer
        /// The saved vial before this edit.
        let before: VialDraftAnswer?
        /// The same dose from the vial that the core compares with.
        let other: VialDraftAnswer?
        let programs: [ProgramOverview]
    }

    private struct PaneViewSpec {
        let title: String
        let hasContent: Bool
        let content: AnyView
        let sections: [GooseSection]
        let hasFooter: Bool
        let footer: AnyView
    }

    /// Nothing for a new vial.
    let lot: InventoryLot?
    /// The compound it was opened from. Without one the form asks for it first.
    let opener: String?
    /// Compounds the user deleted. The picker does not offer them.
    let deleted: Set<String>
    let binding: WriteBinding
    let embedded: Bool
    var isTyped: Binding<Bool>
    let close: () -> Void

    @Environment(GooseAppModel.self) private var model
    @Environment(GooseNoticeBoard.self) private var notices: GooseNoticeBoard?
    @State private var pinnedContext: GooseCaptureWriteContext?
    @State private var didPinContext = false
    @State private var draft: VialDraft
    @State private var amount: String
    @State private var water: String
    @State private var previewState = VialBenchPreview()
    @State private var answered: Answered?
    @State private var journalDeletedIds: Set<String> = []
    @State private var pane: Pane?
    // What stands in the field of an open pane, until its button takes it.
    @State private var typed = ""
    @State private var dose = DoseAmountEntry(unit: .mg)
    @State private var month: PkLocalDate?
    @State private var search = ""
    @State private var prompt: Prompt?
    @State private var confirmedAskRequest: VialBenchPreview.Request?
    @State private var confirmedLargeRequest: VialBenchPreview.Request?
    @State private var working = false
    @State private var retry = 0
    @State private var needsReconciliation = false
    @State private var problem: String?

    private let opened: VialDraft
    private let openedAmount: String
    private let openedWater: String

    init(lot: InventoryLot?, compoundId: String?, deleted: Set<String>, close: @escaping () -> Void) {
        self.init(lot: lot, compoundId: compoundId, deleted: deleted, binding: .openingSession, embedded: false,
                  isTyped: .constant(false), close: close)
    }

    init(lot: InventoryLot?, compoundId: String?, deleted: Set<String>, binding: WriteBinding, embedded: Bool,
         isTyped: Binding<Bool>, close: @escaping () -> Void) {
        self.lot = lot
        let canonicalOpener = compoundId.map(JournalPage.canonical).flatMap { $0.isEmpty ? nil : $0 }
        let initialCompound = lot != nil ? (compoundId ?? lot?.compoundId) : canonicalOpener
        self.opener = initialCompound
        self.deleted = deleted
        self.binding = binding
        self.embedded = embedded
        self.isTyped = isTyped
        self.close = close
        let unit = lot.flatMap { DoseUnit(code: $0.unitLabel) }
        let initialAmount = lot.map { Self.plain($0.initialAmount) } ?? ""
        let initialWater = lot?.diluentMl.map(Self.plain) ?? ""
        opened = VialDraft(vialId: lot?.id, compoundId: initialCompound, amount: lot?.initialAmount, unit: unit, diluentMl: lot?.diluentMl)
        openedAmount = initialAmount
        openedWater = initialWater
        _draft = State(initialValue: opened)
        _amount = State(initialValue: initialAmount)
        _water = State(initialValue: initialWater)
    }

    /// A stored number as it was typed, with every digit.
    private static func plain(_ number: Double) -> String { DoseQuantity(number, .mg).exactAmountText }
    private static func number(_ text: String) -> Double? { DoseAmountEntry(text: text, unit: .mg).quantity?.amount }

    // MARK: Context and what the core said

    private var activeContext: GooseCaptureWriteContext? {
        switch binding {
        case .explicit(let context):
            return context
        case .openingSession:
            if didPinContext { return pinnedContext }
            guard !model.isFixtureLaunch, !model.isSwitchingSample else { return nil }
            return GooseCaptureWriteContext(session: model.mode, storesId: model.store.id, generation: model.sources.modeGeneration)
        }
    }

    private var boundBundle: GooseSnapshotBundle? { activeContext?.currentBundle(in: model) }
    private var bound: Bool { boundBundle != nil }
    private var displayBundle: GooseSnapshotBundle? { boundBundle ?? model.presentBundle }

    private var isContextStale: Bool {
        guard !model.isFixtureLaunch else { return false }
        switch binding {
        case .explicit:
            return !bound
        case .openingSession:
            guard let ctx = activeContext else { return true }
            return model.isSwitchingSample
                || model.mode != ctx.session
                || model.sources.modeGeneration != ctx.generation
                || model.store.id != ctx.storesId
        }
    }

    private var effectiveDeleted: Set<String> { deleted.union(journalDeletedIds) }

    private func isCompoundDeleted(_ id: String?) -> Bool {
        guard let id, !id.isEmpty else { return false }
        return effectiveDeleted.contains(id) || effectiveDeleted.contains(JournalPage.canonical(id))
    }

    private var today: PkLocalDate { Self.day(boundBundle?.today.dayIso) ?? model.today }
    private var now: VialDraftAnswer? { answered?.now }
    private var isNew: Bool { lot == nil }
    private var amountTrimmed: String { amount.trimmingCharacters(in: .whitespacesAndNewlines) }
    private var waterTrimmed: String { water.trimmingCharacters(in: .whitespacesAndNewlines) }
    private var amountIsInvalid: Bool { !amountTrimmed.isEmpty && Self.number(amount) == nil }
    private var waterIsInvalid: Bool { !waterTrimmed.isEmpty && Self.number(water) == nil }

    private var isChanged: Bool {
        draft != opened || amount != openedAmount || water != openedWater
    }

    private var hasPaneDraftChange: Bool {
        switch pane {
        case nil, .compound, .unit, .mixed:
            return false
        case .left:
            return typed != (now?.left.map(Self.plain) ?? "")
        case .dose:
            let initial = now?.dose.map { DoseAmountEntry($0) } ?? DoseAmountEntry(unit: spec?.defaultDose.unit ?? .mg)
            return dose != initial
        case .useBy:
            return typed != (now.map { String($0.useWithinDays) } ?? "")
        case .name:
            return typed != (now?.name ?? "")
        }
    }

    private var hasUnsavedChanges: Bool { isChanged || hasPaneDraftChange }

    private var selectedCompoundId: String? {
        let candidate = now?.compoundId ?? draft.compoundId
        if isNew, isCompoundDeleted(candidate) { return nil }
        return candidate
    }

    private var spec: PkCompoundSpec? { selectedCompoundId.flatMap { displayBundle?.compounds.spec($0) } }
    private var compound: String? { selectedCompoundId.map { spec?.name ?? GooseAppModel.compoundName($0) } }
    private var mark: GooseMark? { selectedCompoundId.flatMap { id in displayBundle.map { RecoveryBoard.mark(JournalPage.canonical(id), $0) } } }
    private var name: String { now?.name ?? lot?.label ?? "New vial" }
    private var doseShown: GooseReadout? { now?.dose.map { GooseFormatter.amount($0.amount, unit: $0.unit) } }
    private var saveIdentifier: String { embedded ? "vialBench.save" : "vialForm.save" }

    private var readKey: ReadKey {
        let validContext: GooseCaptureWriteContext? = {
            guard !model.isFixtureLaunch, let ctx = activeContext,
                  !model.isSwitchingSample,
                  model.mode == ctx.session,
                  model.store.id == ctx.storesId,
                  model.sources.modeGeneration == ctx.generation else { return nil }
            return ctx
        }()
        return ReadKey(draft: draft, context: validContext, serial: model.bundleSerial, retry: retry)
    }

    /// A vial's strength is in mg or IU to the mL, whatever unit its amount was typed in. With an amount that cannot be, there is none.
    private static func draw(_ answer: VialDraftAnswer) -> GooseDraw {
        let holds = answer.leastAmount == nil
        return GooseFormatter.draw(units: holds ? answer.draw?.units : nil, milliliters: holds ? answer.draw?.milliliters : nil, vial: answer.name,
                                   strength: holds ? answer.strengthPerMl : nil, strengthUnit: answer.unit.family.canonicalUnit)
    }

    private static func day(_ iso: String?) -> PkLocalDate? { iso.flatMap(PkLocalDate.init(iso:)) }

    private func pinOpeningContextIfNeeded() {
        guard case .openingSession = binding, !didPinContext else { return }
        didPinContext = true
        if !model.isFixtureLaunch, !model.isSwitchingSample {
            pinnedContext = GooseCaptureWriteContext(session: model.mode, storesId: model.store.id,
                                                     generation: model.sources.modeGeneration)
        }
    }

    private func refresh(_ input: ReadKey) async {
        let request = previewState.begin(input.draft)
        guard let ctx = input.context, !model.isFixtureLaunch,
              !model.isSwitchingSample, model.mode == ctx.session,
              model.store.id == ctx.storesId, model.sources.modeGeneration == ctx.generation else {
            return
        }
        do {
            let beforeStamp = try await model.readJournal { journal in
                JournalStamp(revision: try await journal.journalRevision(),
                             deleted: try await journal.deletedCompoundIds())
            }
            try Task.checkCancellation()
            guard readKey == input else { return }
            let now = try await model.readVialDraft(input.draft)
            var before: VialDraftAnswer?, other: VialDraftAnswer?
            if let id = input.draft.vialId {
                before = try await model.readVialDraft(VialDraft(vialId: id, dose: now.doseAmount, doseUnit: now.doseUnit))
            }
            if let compare = now.compareWith {
                other = try await model.readVialDraft(VialDraft(vialId: compare.vialId, dose: now.doseAmount, doseUnit: now.doseUnit))
            }
            let programs = (try? await model.readProgramOverview()) ?? []
            let afterRevision = try await model.readJournal { try await $0.journalRevision() }
            try Task.checkCancellation()
            guard readKey == input else { return }
            guard beforeStamp.revision == afterRevision else {
                answered = nil
                previewState.fail(.changed, request: request)
                return
            }
            journalDeletedIds = beforeStamp.deleted
            if isNew, let candidate = input.draft.compoundId,
               deleted.union(beforeStamp.deleted).contains(candidate)
               || deleted.union(beforeStamp.deleted).contains(JournalPage.canonical(candidate)) {
                answered = nil
                draft.compoundId = nil
                return
            }
            previewState.receive(now, revision: beforeStamp.revision, request: request)
            answered = Answered(request: request, revision: beforeStamp.revision, draft: input.draft, now: now,
                                before: before, other: other, programs: programs)
        } catch {
            guard !Task.isCancelled, readKey == input else { return }
            answered = nil
            previewState.fail(.unavailable, request: request)
        }
    }

    // MARK: The page

    var body: some View {
        Group {
            if embedded {
                embeddedBody
            } else {
                sheetBody
            }
        }
        .onAppear { pinOpeningContextIfNeeded() }
        .task(id: readKey) { await refresh(readKey) }
        .onChange(of: hasUnsavedChanges, initial: true) { _, dirty in isTyped.wrappedValue = dirty }
        .onChange(of: draft) { _, _ in
            if case .coreAsk = prompt { prompt = nil }
            if case .largeDose = prompt { prompt = nil }
        }
    }

    private var sheetBody: some View {
        GooseCapturePage(title: name, question: question, pane: shownPane, dismiss: { leave() }, recent: {
            headerLine
        }, usual: compoundSections, figure: {
            if let now, selectedCompoundId != nil { figure(now) }
        }, fields: {
            fields
        }, settings: {
            rows
        }, last: {
            if let lot {
                GooseButton(label: GooseFormatter.deleteButton(lot.label), kind: .destructive, enabled: bound && !working && !model.writing) {
                    delete(lot)
                }
                .accessibilityIdentifier("vialForm.delete")
            }
        }, footer: {
            // Give the pinned footer its own bounds so Save doesn't inherit the spoken summary's area.
            footerView
                .accessibilityElement(children: .contain)
                .accessibilityIdentifier("vialForm.footer")
        })
        .accessibilityIdentifier("sheet.vial")
    }

    private var embeddedBody: some View {
        VStack(alignment: .leading, spacing: GooseSpacing.s24) {
            if let openPane = activePaneSpec {
                VStack(alignment: .leading, spacing: GooseSpacing.s16) {
                    HStack(spacing: GooseSpacing.s12) {
                        GooseButton(GooseAction(label: "Back to vial") { pane = nil }, kind: .quiet, icon: .back)
                            .accessibilityIdentifier("vialForm.paneBack")
                        Spacer(minLength: 0)
                        GooseText(openPane.title, role: .rowTitle)
                            .accessibilityAddTraits(.isHeader)
                    }
                    if openPane.hasContent { openPane.content }
                    ForEach(openPane.sections.indices, id: \.self) { index in
                        openPane.sections[index].drawn(inSheet: true)
                    }
                    if openPane.hasFooter { openPane.footer }
                }
            } else {
                if let question {
                    GooseCard(title: question.title, lines: question.sentences, buttons: question.buttons,
                              saved: question.saved, working: working) {
                        if !question.compare.isEmpty { GooseCompareRow(values: question.compare) }
                    }
                    .accessibilityIdentifier("vialForm.question")
                }
                VStack(alignment: .leading, spacing: GooseSpacing.s24) {
                    headerLine
                    ForEach(compoundSections.indices, id: \.self) { index in
                        compoundSections[index].drawn(inSheet: true)
                    }
                    if let now, selectedCompoundId != nil { figure(now) }
                    fields
                    GooseRows(inSheet: true) { rows }
                }
                .disabled(question != nil || working)
                .opacity(question == nil ? 1 : 0.6)
                if question == nil {
                    footerView
                }
            }
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("vialBench.editor")
    }

    private var headerLine: some View {
        HStack(spacing: GooseSpacing.s8) {
            if let mark { GooseCompoundMark(mark: mark) }
            GooseText(isNew ? now.map { GooseFormatter.newVial($0.name, compound: compound) } ?? "New vial" : compound ?? "", role: .detail)
        }
        .accessibilityElement(children: .combine)
    }

    private var compoundSections: [GooseSection] {
        guard isNew else { return [] }
        return [GooseSection {
            GooseListRow(title: "Compound", mark: mark, kind: .link(compound ?? "Choose"), inSheet: true, enabled: !working) {
                pane = .compound
            }
            .accessibilityIdentifier("vialForm.compound")
        }]
    }

    private var footerProblem: String? {
        if isContextStale { return "Close this form and reopen it on the selected data source." }
        if let previewProblem = previewState.problem { return previewProblem.rawValue }
        return problem
    }

    private var footerRetry: GooseAction? {
        guard !isContextStale, previewState.problem != nil else { return nil }
        return GooseAction(label: "Try again") { problem = nil; retry += 1 }
    }

    private var footerView: some View {
        let displayed = answered
        return GooseSheetFooter(
            lines: showsSavedLines ? lines : [],
            problem: footerProblem,
            retry: footerRetry,
            buttons: [
                GooseSheetButton(
                    action: GooseAction(label: missing ?? "Save vial", enabled: canSave) { tapSave(displayed) },
                    kind: .main,
                    identifier: saveIdentifier
                ),
            ],
            working: working
        )
    }

    private func figure(_ now: VialDraftAnswer) -> some View {
        let draw = Self.draw(now)
        return GooseFigure(shown: draw.hasDraw ? .value(draw.value) : .missing(.notRecorded), label: GooseFormatter.drawLabel(dose: doseShown, vial: now.name), size: .medium,
                           supporting: .reading(label: "Strength", shown: draw.strength.map { .value($0) } ?? .missing(.notRecorded), line: draw.hasDraw ? draw.line : draw.value.text))
            .accessibilityIdentifier("vialForm.draw")
    }

    private var amountError: String? {
        guard !amountTrimmed.isEmpty else { return nil }
        if let now, let least = now.leastAmount { return GooseFormatter.alreadyDrawn(least, unit: now.unit) }
        if amountIsInvalid { return "Enter an amount above 0" }
        return nil
    }

    private var waterError: String? {
        guard !waterTrimmed.isEmpty else { return nil }
        return waterIsInvalid ? "Enter water above 0" : nil
    }

    private var fields: some View {
        let isOn = selectedCompoundId != nil && !working
        let shownUnit = now?.unit.symbol ?? draft.unit?.symbol ?? spec?.unitFamily.canonicalUnit.symbol
        return VStack(alignment: .leading, spacing: GooseSpacing.s16) {
            GooseFieldPair {
                GooseField(label: "In the full vial", text: amount, unit: isOn ? shownUnit : nil,
                           error: amountError, kind: .number, enabled: isOn,
                           id: "vialForm.amount") {
                    amount = $0
                    let trimmed = $0.trimmingCharacters(in: .whitespacesAndNewlines)
                    // Nothing typed when the form opened empty is nil; on a saved amount it clears the stored figure.
                    (draft.amount, draft.leftByHand) = (Self.number($0) ?? (opened.amount == nil && trimmed.isEmpty ? nil : 0), nil)
                }
                .accessibilityIdentifier("vialForm.amount")
            } second: {
                GooseField(label: "Water added", text: water, unit: isOn ? DoseUnit.ml.symbol : nil,
                           error: waterError, kind: .number, enabled: isOn, id: "vialForm.water") {
                    water = $0
                    let trimmed = $0.trimmingCharacters(in: .whitespacesAndNewlines)
                    draft.diluentMl = Self.number($0) ?? (opened.diluentMl == nil && trimmed.isEmpty ? nil : 0)
                }
                .accessibilityIdentifier("vialForm.water")
            }
            VStack(alignment: .leading, spacing: GooseSpacing.s4) {
                if let now, !waterIsInvalid, now.leastAmount == nil,
                   let mixed = GooseFormatter.mixedStrength(now.amount, unit: now.unit, waterMilliliters: draft.diluentMl) {
                    GooseText(mixed, role: .body, color: .textPrimary)
                }
                GooseText("What it held when it was mixed, not what is left", role: .detail)
            }
            if let line = strengthLine {
                VStack(alignment: .leading, spacing: GooseSpacing.s4) {
                    SupplyDotLine(text: line, tone: .middle)
                    if !isNew { GooseText("Doses already taken do not change", role: .detail) }
                }
                .accessibilityIdentifier("vialForm.strength")
            }
            if let now, !waterIsInvalid, let trouble = Self.draw(now).problem { SupplyDotLine(text: trouble, tone: .middle) }
        }
    }

    /// A saved vial beside itself before the change. A new one beside the vial the core names.
    private var strengthLine: String? {
        guard let answered, !waterIsInvalid, answered.now.leastAmount == nil else { return nil }
        let draw = Self.draw(answered.now)
        if let before = answered.before { return GooseFormatter.strengthChanged(was: Self.draw(before), now: draw, dose: doseShown) }
        return answered.other.flatMap { GooseFormatter.strengthDiffers(last: Self.draw($0), now: draw, dose: doseShown) }
    }

    // MARK: Rows

    @ViewBuilder private var rows: some View {
        let isOn = selectedCompoundId != nil && !working
        let nonVolumeUnits = (spec?.units() ?? []).filter { $0 != .ml }
        // A saved vial keeps the unit it is counted in.
        if isNew, nonVolumeUnits.count > 1 {
            GooseListRow(title: "Unit", kind: .link(now?.unit.symbol ?? draft.unit?.symbol ?? spec?.unitFamily.canonicalUnit.symbol),
                         inSheet: true, enabled: isOn) { pane = .unit }
                .accessibilityIdentifier("vialForm.unit")
        }
        GooseListRow(title: "Left now", detail: dosesLeft, note: now.flatMap { now in now.leftBefore.map { GooseFormatter.leftWas($0, drawn: now.drawn, unit: now.unit) } },
                     kind: .link(left), inSheet: true, enabled: isOn && (now?.amount ?? 0) > 0 && !amountIsInvalid) {
            typed = now?.left.map(Self.plain) ?? ""
            pane = .left
        }
        .accessibilityIdentifier("vialForm.left")
        if now?.doseFrom == .program {
            GooseListRow(title: "One dose", detail: programDoseDetail, kind: .fact(readout: doseShown), inSheet: true)
                .accessibilityIdentifier("vialForm.dose")
        } else {
            GooseListRow(title: "One dose", detail: doseShown == nil ? nil : "No program. Used only for this draw", kind: .link(doseShown?.text ?? "Not set"), inSheet: true,
                         enabled: isOn) {
                dose = now?.dose.map { DoseAmountEntry($0) } ?? DoseAmountEntry(unit: spec?.defaultDose.unit ?? .mg)
                pane = .dose
            }
            .accessibilityIdentifier("vialForm.dose")
        }
        if now?.strengthPerMl == nil, (!isNew || Self.number(amount) != nil), !waterIsInvalid {
            // It is mixed by saving it again with its water.
            GooseListRow(title: "Mixed", kind: .fact("Not mixed"), inSheet: true)
                .accessibilityIdentifier("vialForm.mixed")
        } else {
            GooseListRow(title: "Mixed", kind: .link(Self.day(now?.mixedDayIso).map { GooseFormatter.shortDate($0, today: today) }), inSheet: true, enabled: !working) {
                month = nil
                pane = .mixed
            }
            .accessibilityIdentifier("vialForm.mixed")
            GooseListRow(title: "Use by", detail: now.map { GooseFormatter.afterMixing(days: $0.useWithinDays) },
                         kind: .link(Self.day(now?.lastDayIso).map { GooseFormatter.shortDate($0, today: today) }), inSheet: true, enabled: !working) {
                typed = now.map { String($0.useWithinDays) } ?? ""
                pane = .useBy
            }
            .accessibilityIdentifier("vialForm.useBy")
        }
        GooseListRow(title: "Name", kind: .link(now?.name), inSheet: true, enabled: !working) {
            typed = now?.name ?? ""
            pane = .name
        }
        .accessibilityIdentifier("vialForm.name")
    }

    private var left: String {
        guard let now else { return isNew ? GooseFormatter.fullVial(nil) : GooseFormatter.noValue }
        let full = now.amount.flatMap { $0 > 0 ? GooseFormatter.amount($0, unit: now.unit) : nil }
        if isNew, draft.leftByHand == nil { return GooseFormatter.fullVial(full) }
        return now.left.map { GooseFormatter.amountLeft($0, unit: now.unit).text } ?? GooseFormatter.noValue
    }

    private var dosesLeft: String? {
        !waterIsInvalid && now?.leastAmount == nil ? now?.dosesLeft.map { GooseFormatter.dosesLeft($0.count, useBy: Self.day($0.useByIso), today: today) } : nil
    }

    private var programDoseDetail: String {
        if let ref = now?.program,
           let overview = answered?.programs.first(where: {
               $0.id == (ref.programId ?? ref.scheduleId) || $0.doses.contains(where: { $0.scheduleId == ref.scheduleId })
           }),
           overview.steps.count > 1, overview.trialParts.isEmpty, overview.doses.count == 1,
           let step = overview.steps.first(where: \.isNow) {
            return GooseFormatter.stepOfProgram(step: step.number, of: overview.steps.count)
        }
        return "From its program"
    }

    private var showsSavedLines: Bool {
        guard bound, !needsReconciliation, !amountIsInvalid, !waterIsInvalid,
              let now, !now.missing.contains(.compound), !now.missing.contains(.amount),
              !(isNew && isCompoundDeleted(now.compoundId)),
              now.leastAmount == nil, now.nameTakenBy == nil else { return false }
        return previewState.answered(for: draft) != nil && answered?.draft == draft
    }

    // MARK: Validation, confirmations and save

    /// The first thing that Save waits for, in the order of the lines above it.
    private var missing: String? {
        if needsReconciliation { return "Check Supply first" }
        guard let now else {
            if isNew && (draft.compoundId == nil || isCompoundDeleted(draft.compoundId)) { return "Choose a compound" }
            if amountTrimmed.isEmpty || amountIsInvalid { return "Enter the amount" }
            if waterIsInvalid { return "Enter water above 0" }
            return "Save vial"
        }
        if now.missing.contains(.compound) || (isNew && isCompoundDeleted(now.compoundId)) { return "Choose a compound" }
        if amountIsInvalid || now.missing.contains(.amount) { return "Enter the amount" }
        if let least = now.leastAmount { return GooseFormatter.enterAtLeast(least, unit: now.unit) }
        if waterIsInvalid { return "Enter water above 0" }
        if now.nameTakenBy != nil { return "Enter another name" }
        if !isNew, !isChanged { return "No changes yet" }
        // The figures on the page have to be those of what is typed, at the checked revision.
        return previewState.answered(for: draft) != nil && answered?.draft == draft ? nil : "Save vial"
    }

    private var canSave: Bool {
        bound && !working && !model.writing && !needsReconciliation && missing == nil && previewState.answered(for: draft) != nil
    }

    private var lines: [String] {
        guard let now, let amount = now.amount, let compound else { return [] }
        let isMixed = now.strengthPerMl != nil
        return GooseFormatter.savedVial(GooseSavedVial(
            name: now.name, amount: amount, unit: now.unit, compound: compound, waterMilliliters: isMixed ? draft.diluentMl : nil, dose: doseShown, draw: Self.draw(now),
            mixed: isMixed ? Self.day(now.mixedDayIso) : nil, useBy: isMixed ? Self.day(now.lastDayIso) : nil, left: now.left ?? amount), today: today)
    }

    private func largeDose(for answered: Answered) -> GooseLargeAmount? {
        let now = answered.now
        guard now.doseFrom == .own,
              let target = now.dose,
              let compoundId = now.compoundId,
              let bundle = boundBundle ?? displayBundle else { return nil }
        if !isNew, let previousDose = answered.before?.dose, previousDose.isSameAmount(as: target) {
            return nil
        }
        let strength = now.strengthPerMl.flatMap {
            VialStrength(DoseQuantity($0, now.unit.family.canonicalUnit), inMilliliters: 1)
        }
        let compoundName = bundle.compounds.spec(compoundId)?.name ?? GooseAppModel.compoundName(compoundId)
        return GooseLargeAmount.weigh(target, of: compoundId, name: compoundName,
                                      history: JournalPage.allDoses(bundle),
                                      compounds: bundle.compounds, strength: strength)
    }

    private func tapSave(_ displayed: Answered?) {
        guard canSave,
              let checked = previewState.answered(for: draft),
              let displayed, displayed.request == checked.request, displayed.revision == checked.revision,
              displayed.now == checked.answer,
              let answered, answered.request == checked.request else {
            problem = "The vial or data source changed. Check it before saving."
            return
        }
        if checked.answer.ask != .none, confirmedAskRequest != checked.request {
            problem = nil
            prompt = .coreAsk(checked.request)
            return
        }
        if let large = largeDose(for: answered), confirmedLargeRequest != checked.request {
            problem = nil
            prompt = .largeDose(checked.request, large)
            return
        }
        commitSave(checked)
    }

    private func commitSave(_ checked: VialBenchPreview.Checked) {
        guard canSave,
              let context = activeContext,
              context.currentBundle(in: model) != nil,
              checked.request.draft == draft else {
            problem = "The vial or data source changed. Check it before saving."
            return
        }
        let model = self.model, notices = self.notices
        let changed = answered.flatMap { answered in
            answered.before.flatMap { GooseFormatter.strengthChanged(was: Self.draw($0), now: Self.draw(answered.now)) }
        }
        prompt = nil
        working = true
        problem = nil
        // The vial and the dose it draws are one save, under one Undo (`BiohackStore.saveVial`), bound to source, generation and revision.
        guard let write = model.write(source: context.session, failure: "Vial was not saved", { store, mode in
            guard mode == context.session,
                  store.id == context.storesId,
                  model.sources.modeGeneration == context.generation else {
                throw CancellationError()
            }
            _ = try await checked.save(in: store)
            return nil
        }) else {
            working = false
            problem = "Nothing was saved: another save is still running."
            return
        }
        Task {
            switch await write.value {
            case .saved:
                await model.settle()
                working = false
                guard activeContext?.currentBundle(in: model) != nil else { return }
                isTyped.wrappedValue = false
                if embedded {
                    draft = opened
                    (amount, water) = (openedAmount, openedWater)
                    pane = nil
                    close()
                } else {
                    close()
                    await SupplyNotices.saved("vial", in: model, board: notices, changes: [changed].compactMap { $0 })
                }
            case .failed(let message):
                // Retire the old Save and both prompts before the refresh task can run.
                previewState = VialBenchPreview()
                answered = nil
                confirmedAskRequest = nil
                confirmedLargeRequest = nil
                working = false
                problem = message
                retry += 1
            case .partial(let message):
                working = false
                if isNew {
                    // A new lot has no stored id yet. A second submission could duplicate the first.
                    needsReconciliation = true
                    problem = message + " Check Supply before adding another vial."
                } else {
                    problem = message
                    retry += 1
                }
            }
        }
    }

    /// At once. The doses drawn from it still name it and its strength.
    private func delete(_ lot: InventoryLot) {
        guard !working, !model.writing,
              let context = activeContext,
              context.currentBundle(in: model) != nil else {
            problem = "The vial or data source changed. Check it before deleting."
            return
        }
        let model = self.model, notices = self.notices, id = lot.id, title = GooseFormatter.deleted(lot.label)
        let expectedRevision = answered?.revision
        guard let write = model.write(source: context.session, failure: "Not deleted", { store, mode in
            guard mode == context.session,
                  store.id == context.storesId,
                  model.sources.modeGeneration == context.generation else {
                throw CancellationError()
            }
            try await store.withJournal(.liveJournal) { journal, _ in
                if let expectedRevision {
                    let actual = try await journal.journalRevision()
                    guard expectedRevision == actual else {
                        throw GooseCore.ScheduleEditorError.staleRevision(expected: expectedRevision, actual: actual)
                    }
                }
                guard try await journal.deleteInventoryLot(id) else { throw GooseStoreError.notFound }
            }
            return nil
        }) else {
            problem = "Nothing was deleted: another save is still running."
            return
        }
        working = true
        problem = nil
        Task {
            switch await write.value {
            case .saved:
                await model.settle()
                working = false
                guard activeContext?.currentBundle(in: model) != nil else { return }
                isTyped.wrappedValue = false
                close()
                await SupplyNotices.saved("vial", in: model, board: notices, title: title, telling: { operation in
                    [GooseFormatter.dosesStillName(operation.counts["loggedDoses"] ?? 0)].compactMap { $0 }
                })
            case .failed(let message), .partial(let message):
                working = false
                problem = message
                retry += 1
            }
        }
    }

    // MARK: Questions

    private func leave() {
        guard !working else { return }
        if hasUnsavedChanges { prompt = .close } else { close() }
    }

    private static let full = "The amount is what the vial held when it was mixed, not what is left. Nothing is saved yet."

    private var question: GooseSheetQuestion? {
        switch prompt {
        case nil:
            return nil
        case .close:
            return GooseSheetQuestion(title: "Close without saving?", sentences: [isNew ? "The vial is not saved yet." : "The vial stays as it was."], buttons: [
                GooseSheetButton(action: GooseAction(label: isNew ? "Discard vial" : "Discard changes") {
                    isTyped.wrappedValue = false
                    close()
                }, kind: .destructive),
                GooseSheetButton(action: GooseAction(label: "Keep editing") { prompt = nil }, kind: .main),
            ])
        case .coreAsk(let request):
            guard let answered, answered.request == request else { return nil }
            let now = answered.now, draw = Self.draw(now)
            let buttons = [
                GooseSheetButton(action: GooseAction(label: draw.strength.map { GooseFormatter.saveStrengthButton($0) } ?? "Save vial") {
                    confirmedAskRequest = request
                    prompt = nil
                    tapSave(answered)
                }, kind: .secondary),
                GooseSheetButton(action: GooseAction(label: "Change amount") { prompt = nil }, kind: .main),
            ]
            switch now.ask {
            case .none: return nil
            case .amountIsWhatIsLeft:
                return GooseSheetQuestion(title: GooseFormatter.fullVialQuestion(amount: GooseFormatter.amount(now.amount, unit: now.unit)), sentences: [Self.full], saved: lines, buttons: buttons)
            case .farStrength:
                guard let compare = now.compareWith, let strength = now.strengthPerMl else { return nil }
                // The vial itself, before this change, has no name of its own here.
                let isItself = compare.vialId == draft.vialId, other = answered.other.map(Self.draw)
                func shown(_ draw: GooseDraw?) -> GooseShown { draw?.strength.map { .value($0) } ?? .missing(.notRecorded) }
                return GooseSheetQuestion(
                    title: GooseFormatter.strengthQuestion(now: strength, was: compare.strengthPerMl, unit: compare.strengthUnit, vial: isItself ? nil : compare.name) ?? "Save this strength?",
                    sentences: [Self.full], compare: [
                        GooseSheetCompare(label: isItself ? "Saved before" : compare.name, shown: shown(other), line: other?.detail(dose: doseShown, withStrength: false)),
                        GooseSheetCompare(label: isItself ? "Typed now" : GooseFormatter.typedNow(now.name), shown: shown(draw), line: draw.detail(dose: doseShown, withStrength: false)),
                    ], saved: lines, buttons: buttons)
            }
        case .largeDose(let request, let large):
            guard let answered, answered.request == request else { return nil }
            let now = answered.now
            func drawLine(for quantity: DoseQuantity) -> String? {
                guard let perMl = now.strengthPerMl,
                      let strength = VialStrength(DoseQuantity(perMl, now.unit.family.canonicalUnit), inMilliliters: 1),
                      let drawn = PendingSyringeDraw(quantity, strength: strength, lotId: draft.vialId ?? "", lotLabel: now.name) else {
                    return nil
                }
                return QuickLogQuestion.drawn(drawn, vial: now.name).detail(dose: nil)
            }
            return GooseSheetQuestion(
                title: large.title,
                sentences: ["It is saved as the dose this vial draws. Nothing is saved yet."],
                compare: [
                    GooseSheetCompare(label: "Usual", shown: .value(GooseLargeAmount.readout(large.large.usual)),
                                      line: drawLine(for: large.large.usual)),
                    GooseSheetCompare(label: "Typed now", shown: .value(GooseLargeAmount.readout(large.typed)),
                                      line: drawLine(for: large.typed)),
                ],
                saved: lines,
                buttons: [
                    GooseSheetButton(action: GooseAction(label: "Save \(GooseLargeAmount.readout(large.typed).text)") {
                        confirmedLargeRequest = request
                        prompt = nil
                        tapSave(answered)
                    }, kind: .secondary),
                    GooseSheetButton(action: GooseAction(label: GooseLargeAmountQuestion.change) {
                        prompt = nil
                        dose = DoseAmountEntry(large.typed)
                        pane = .dose
                    }, kind: .main),
                ]
            )
        }
    }

    // MARK: Panes

    /// One field and one button that takes what is typed.
    private func typedPaneSpec(_ title: String, footer label: String, enabled: Bool, take: @escaping () -> Void,
                               @ViewBuilder content: () -> some View, sections: [GooseSection] = []) -> PaneViewSpec {
        PaneViewSpec(
            title: title,
            hasContent: true,
            content: AnyView(content()),
            sections: sections,
            hasFooter: true,
            footer: AnyView(GooseSheetFooter(lines: [], buttons: [GooseSheetButton(action: GooseAction(label: label, enabled: enabled) {
                take()
                pane = nil
            }, kind: .main)]))
        )
    }

    private var shownPane: GooseCapturePane? {
        guard let active = activePaneSpec else { return nil }
        let paneMark = active.title == "Compound" ? nil : mark
        switch (active.hasContent, active.hasFooter) {
        case (true, true):
            return GooseCapturePane(title: active.title, line: name, mark: paneMark, back: { pane = nil },
                                    content: { active.content }, sections: active.sections, footer: { active.footer })
        case (true, false):
            return GooseCapturePane(title: active.title, line: name, mark: paneMark, back: { pane = nil },
                                    content: { active.content }, sections: active.sections)
        case (false, true):
            return GooseCapturePane(title: active.title, line: name, mark: paneMark, back: { pane = nil },
                                    content: {}, sections: active.sections, footer: { active.footer })
        case (false, false):
            return GooseCapturePane(title: active.title, line: name, mark: paneMark, back: { pane = nil },
                                    content: {}, sections: active.sections)
        }
    }

    private var activePaneSpec: PaneViewSpec? {
        switch pane {
        case nil: return nil
        case .compound: return compoundPaneSpec
        case .unit:
            let currentUnit = now?.unit ?? draft.unit ?? spec?.unitFamily.canonicalUnit ?? .mg
            return PaneViewSpec(title: "Unit", hasContent: false, content: AnyView(EmptyView()), sections: [GooseSection {
                ForEach((spec?.units() ?? []).filter { $0 != .ml }, id: \.self) { unit in
                    GooseListRow(title: unit.symbol, kind: .pick(chosen: unit == currentUnit), inSheet: true) {
                        // The vial stays the vial: a typed amount is written in the new unit.
                        var entry = DoseAmountEntry(text: amount, unit: currentUnit)
                        entry.pickedUnit = unit
                        amount = entry.text
                        (draft.unit, draft.amount, draft.leftByHand) = (unit, Self.number(entry.text), nil)
                        pane = nil
                    }
                }
            }], hasFooter: false, footer: AnyView(EmptyView()))
        case .left:
            let value = Self.number(typed), most = now?.amount ?? 0
            let isZero = Double(typed.trimmingCharacters(in: .whitespacesAndNewlines).replacingOccurrences(of: ",", with: ".")) == 0
            let isTooMuch = (value ?? 0) > most
            return typedPaneSpec("Left now", footer: value == nil && !isZero ? "Enter what is left" : "Use this amount", enabled: (value != nil || isZero) && !isTooMuch, take: {
                draft.leftByHand = value ?? 0
            }, content: {
                VStack(alignment: .leading, spacing: GooseSpacing.s16) {
                    GooseField(label: "Left now", text: typed, unit: now?.unit.symbol, error: isTooMuch ? "Enter no more than the full vial held" : nil, kind: .number,
                               id: "vialForm.left.amount") { typed = $0 }
                        .accessibilityIdentifier("vialForm.left.amount")
                    GooseText("Doses already logged do not change.", role: .detail)
                }
            })
        case .dose:
            let doseUnits = (spec?.units() ?? [dose.unit]).filter { $0 != .ml }
            return typedPaneSpec("One dose", footer: dose.quantity == nil ? "Enter the dose" : "Use this dose", enabled: dose.quantity != nil, take: {
                (draft.dose, draft.doseUnit) = (dose.quantity?.amount, dose.unit)
            }, content: {
                VStack(alignment: .leading, spacing: GooseSpacing.s16) {
                    GooseField(label: "One dose", text: dose.text, unit: dose.unit.symbol, kind: .number, id: "vialForm.dose.amount") { dose.text = $0 }
                        .accessibilityIdentifier("vialForm.dose.amount")
                    GooseText("It is used only for the draw of this vial.", role: .detail)
                }
            }, sections: [GooseSection("Unit") {
                ForEach(doseUnits, id: \.self) { unit in
                    GooseListRow(title: unit.symbol, kind: .pick(chosen: unit == dose.unit), inSheet: true) { dose.pickedUnit = unit }
                }
            }])
        case .mixed:
            let chosen = Self.day(now?.mixedDayIso) ?? today
            return PaneViewSpec(title: "Mixed", hasContent: true, content: AnyView(
                GooseMonth(month: month ?? chosen, chosen: chosen, today: today, choose: {
                    draft.mixedDayIso = $0.description == answered?.before?.mixedDayIso ? nil : $0.description
                    pane = nil
                }, turn: { month = $0 })
            ), sections: [], hasFooter: false, footer: AnyView(EmptyView()))
        case .useBy:
            let days = Int(typed.trimmingCharacters(in: .whitespaces)).flatMap { $0 > 0 ? $0 : nil }
            return typedPaneSpec("Use by", footer: days == nil ? "Enter the days" : "Use this", enabled: days != nil, take: { draft.useWithinDays = days == answered?.before?.useWithinDays ? nil : days }, content: {
                VStack(alignment: .leading, spacing: GooseSpacing.s16) {
                    GooseField(label: "Days it is good for", text: typed, unit: "days", error: typed.isEmpty || days != nil ? nil : "Enter a whole number above 0", kind: .number,
                               id: "vialForm.days") { typed = $0 }
                        .accessibilityIdentifier("vialForm.days")
                    GooseText("The day it was mixed is day 0. It can be used through all of its last day.", role: .detail)
                }
            })
        case .name:
            let trimmed = typed.trimmingCharacters(in: .whitespacesAndNewlines), isLong = trimmed.count > 20
            return typedPaneSpec("Name", footer: trimmed.isEmpty ? "Enter a name" : "Use this name", enabled: !trimmed.isEmpty && !isLong, take: { draft.name = trimmed == lot?.label ? nil : trimmed }, content: {
                VStack(alignment: .leading, spacing: GooseSpacing.s16) {
                    GooseField(label: "Name", text: typed, error: isLong ? "20 characters at most" : now?.nameTakenBy.map { GooseFormatter.nameTaken($0) }, id: "vialForm.name.text") { typed = $0 }
                        .accessibilityIdentifier("vialForm.name.text")
                    GooseText("What is written on the vial. Doses from it show the new name too.", role: .detail)
                }
            })
        }
    }

    /// Every compound that is injected, the user's own first, excluding deleted compounds.
    private var compoundPaneSpec: PaneViewSpec {
        let words = search.trimmingCharacters(in: .whitespacesAndNewlines)
        let all = (displayBundle?.compounds.allSpecs ?? []).filter {
            !isCompoundDeleted($0.id)
                && (InjectionSiteRotationAdvisor.requiresRotation(route: $0.defaultRoute) || $0.defaultRoute == .ivBolus)
        }
        let found = words.isEmpty ? all : all.filter { spec in
            spec.name.localizedCaseInsensitiveContains(words) || spec.aliases.contains { $0.localizedCaseInsensitiveContains(words) }
        }
        return PaneViewSpec(title: "Compound", hasContent: true, content: AnyView(
            VStack(alignment: .leading, spacing: GooseSpacing.s16) {
                GooseField(label: "Search", text: search, placeholder: "Search compounds", kind: .search, id: "vialForm.search") { search = $0 }
                    .accessibilityIdentifier("vialForm.search")
                if found.isEmpty { GooseEmptyState(title: "No injected compound by that name", sentence: "Add it in All compounds, with an injected route.") }
            }
        ), sections: found.isEmpty ? [] : [GooseSection {
            ForEach(found, id: \.id) { spec in
                GooseListRow(title: spec.name, mark: displayBundle.map { RecoveryBoard.mark(spec.id, $0) },
                             kind: .pick(chosen: spec.id == selectedCompoundId), inSheet: true) {
                    // What was typed for one compound is never kept for another.
                    if spec.id != selectedCompoundId {
                        draft = VialDraft(compoundId: spec.id, name: draft.name, mixedDayIso: draft.mixedDayIso, useWithinDays: draft.useWithinDays)
                        (amount, water) = ("", "")
                    }
                    search = ""
                    pane = nil
                }
            }
        }], hasFooter: false, footer: AnyView(EmptyView()))
    }
}
