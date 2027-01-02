import GooseAppState
import GooseBiohack
import SwiftUI
import struct StrandCore.GooseClock
import UIKit

/// What is open over the Log sheet, inside it. A pane has one job.
enum QuickLogPane: Hashable {
    case compounds, newCompound, recipes, recipeName
    case route, site, vial, newVial, taken
    case more, release, food

    /// The names other pages open the sheet with.
    init?(named name: String) {
        switch name {
        case "More options": self = .more
        case "Time": self = .taken
        case "Compounds": self = .compounds
        case "Supply & Vial": self = .vial
        case "Site rotation": self = .site
        default: return nil
        }
    }
}

/// Log dose: page type 4, a capture sheet, built around `PendingDoseCommit`. Display-vs-save divergence is structurally impossible:
/// the lines above the button are those of the exact values a tap saves. The draw, what a vial still gives, the level and what is
/// usual are the core's; this page shows them and works none of them out.
struct QuickLogSheet: View {
    let target: GooseEntryTarget
    let captureMode: Binding<GooseCaptureMode>?
    var source: GooseDataMode { writeGate.originalSession(for: target, in: model) }

    @Environment(GooseAppModel.self) var model
    @Environment(\.dismiss) private var dismiss

    @State private var writeGate = GooseCaptureWriteGate()

    /// The entry held by the capture sheet, so a switch to Food and back keeps it; nil where this sheet stands alone.
    private let held: Binding<QuickLogDraft>?
    private let initialRecipeId: String?
    /// The entry as the sheet was opened with it. Closing asks once it differs.
    private let opened: QuickLogDraft
    /// The phone could not keep the entry while the app was away, so it is only in this open sheet.
    private let isNotHeld: Bool
    @State private var own: QuickLogDraft
    @State var panes: [QuickLogPane]
    @State private var ask: Ask?
    @State private var failure: String?
    @State private var pending = false
    @State private var committed = false
    @State private var zoneChanges = 0
    @State private var trace = GooseCaptureTrace()

    // The figure.
    @State private var isTyping = false
    @State private var comparing = false
    @State private var fine = false
    @State private var refusesDigits = false
    @State private var showsUnits = false
    @State private var figureFrame = CGRect.zero
    @State private var sameDose: SameDose?
    @State private var draws = ShownDraws()
    /// The amount that sets the ruler's steps. The ruler itself does not change it, so its ticks stay under the finger.
    @State private var rulerBase: Double?
    /// The bedtime of the past day the dose is of. `known` is nothing when nobody knows it.
    @State private var pastBed: (day: PkLocalDate, known: Int64?)?

    // The panes.
    @State var isVialTyped = false
    @State var search = ""
    @State var ownCompound = GooseOwnCompoundDraft()
    @State var ownCompoundFailure: String?
    @State var recipeName = ""
    @State var picked: GooseTimeChoice?
    /// A vial that was tapped and cannot give the dose. The card at the top of the pane is about it.
    @State var refusedLotId: String?
    @State private var supply = Supply()

    /// Your usual doses, on the sheet as it opens.
    static let usualLimit = 4
    /// The recent ones beside the compound that is being set.
    private static let recentLimit = 3

    private enum Ask {
        case close
        /// A new vial is typed and not saved. The step is what the user was about to do.
        case vial(VialStep)
        case large(QuickLogSave)
        case taken(QuickLogRefusal)
    }

    private enum VialStep { case back, close }

    /// The dose before its unit was changed. It is said for as long as nothing else changes.
    private struct SameDose {
        let was: GooseReadout
        let now: DoseAmountEntry
    }

    /// The last draw that was on the sheet, to say what a change of the vial does to it. "No vial" in between hides nothing.
    private struct ShownDraws {
        struct Key: Equatable {
            let compoundId: String, entry: DoseAmountEntry, unknown: Bool, lotId: String?, draw: GooseDraw
        }

        private(set) var last: GooseDraw?
        private(set) var was: GooseDraw?

        mutating func follow(_ before: Key?, _ now: Key) {
            let shown = now.draw.hasDraw ? now.draw : nil
            if let before, before.compoundId == now.compoundId, before.entry == now.entry, before.unknown == now.unknown {
                guard before.lotId != now.lotId else { return last = shown ?? last }
                was = last
                last = shown ?? last
            } else {
                // Another dose has another draw, and nobody has to be told.
                (was, last) = (nil, shown)
            }
        }
    }

    /// What the journal says is left in each vial of the compound: how many doses, and whether the count can be too high.
    struct Supply: Equatable {
        var left: [String: DosesLeft] = [:]
        var notes: [String: SupplyNote] = [:]
    }

    nonisolated static func resolvedToday(source: GooseDataMode, zone: TimeZone, now: Date) -> PkLocalDate {
        GooseStoreCoordinator.today(source, now: now, in: zone)
    }

    init(target: GooseEntryTarget, captureMode: Binding<GooseCaptureMode>? = nil,
         entry: Binding<QuickLogDraft>? = nil, opened: QuickLogDraft? = nil,
         initialPane: String? = nil, initialLot: InventoryLotStatus? = nil, initialRecipeId: String? = nil, isNotHeld: Bool = false,
         clock: GooseClock = .live()) {
        self.target = target
        self.captureMode = captureMode
        held = entry
        self.initialRecipeId = initialRecipeId
        self.isNotHeld = isNotHeld
        let fresh = opened ?? QuickLogDraft(target: target, now: clock.snapshot().instant, lot: initialLot)
        self.opened = fresh
        _own = State(initialValue: fresh)
        _panes = State(initialValue: initialPane.flatMap(QuickLogPane.init(named:)).map { [$0] } ?? [])
    }

    // MARK: What it holds

    private var entryBinding: Binding<QuickLogDraft> { held ?? $own }
    var entry: QuickLogDraft {
        get { entryBinding.wrappedValue }
        nonmutating set { entryBinding.wrappedValue = newValue }
    }
    var dose: GooseQuickDoseDraft {
        get { entry.dose }
        nonmutating set { entry.dose = newValue }
    }

    var writeContext: GooseCaptureWriteContext? { writeGate.context(for: target, in: model) }
    private var boundBundle: GooseSnapshotBundle? { writeGate.currentBundle(for: target, in: model) }
    private var activeSession: GooseDataMode {
        model.isFixtureLaunch ? target.source : writeGate.originalSession(for: target, in: model)
    }

    var bundle: GooseSnapshotBundle? {
        if model.isFixtureLaunch {
            guard let present = model.presentBundle, present.mode == target.source else { return nil }
            return present
        }
        return boundBundle
    }
    var zone: PkZone { .timeZone(target.zone) }
    var now: Date { model.sessionNow() }
    var nowSec: Int64 { Int64(now.timeIntervalSince1970) }
    /// The day that began at 04:00.
    var today: PkLocalDate { Self.resolvedToday(source: activeSession, zone: target.zone, now: now) }
    var history: [GooseDoseRecord] { bundle.map(JournalPage.allDoses) ?? [] }
    var compounds: GooseCompoundResolver { bundle?.compounds ?? GooseCompoundResolver() }
    /// The store's own vials, closed ones too, so the core can say why one cannot be used.
    var vials: [InventoryLot] { bundle?.vials ?? [] }
    var presets: [PkPreset] { bundle?.vialPresets ?? [] }
    private var listed: [InventoryLotStatus] { bundle?.substances.inventoryLots ?? [] }
    /// When the doses are taken, as far as anybody knows now.
    var takenSec: Int64 { entry.atSec(target: target, now: now) }

    private var frozen: Bool { pending || committed }
    /// The page is of another person than the sheet was opened for, or the phone's clock moved to another zone.
    private var shut: String? {
        _ = zoneChanges
        if !model.isFixtureLaunch, boundBundle == nil { return GooseFormatter.journalNotRead }
        let mode = activeSession
        guard GooseEntryTime.fixedZone(mode).identifier != target.zone.identifier else { return nil }
        return GooseEntryTime.refusal(GoosePastInstant(nowSec, zone: target.zone), mode: mode, now: now, allowsToday: true)
    }

    var spec: PkCompoundSpec? { compounds.spec(dose.compoundId) }
    /// Only an injection has a site and a vial, and only once the route is known.
    var isInjected: Bool { dose.asksRoute != true && InjectionSiteRotationAdvisor.requiresRotation(route: dose.route) }
    var units: [DoseUnit] {
        compounds.offeredUnits(dose.compoundId, from: vials.first { $0.id == dose.selectedLotId }, holding: dose.unit)
    }
    func mark(_ compoundId: String) -> GooseMark? { bundle.map { RecoveryBoard.mark(compoundId, $0) } }
    /// Above every pane: `For 0.25 mg Semaglutide (SC Weekly)`.
    var paneLine: String? { dose.compoundId.isEmpty ? nil : GooseFormatter.forDose(dose.readout, compound: dose.compoundName) }

    private var slotContext: GooseSlotContext? {
        if model.isFixtureLaunch { return GooseSlotContext(bundle, of: target.source) }
        return GooseSlotContext(for: target, in: model, gate: writeGate)
    }

    func commitResult(for item: GooseQuickDoseDraft, in draft: QuickLogDraft? = nil) -> Result<PendingDoseCommit, QuickLogRefusal> {
        (draft ?? entry).commit(for: item, target: target, lots: vials, presets: presets, listed: listed, compounds: compounds,
                                context: slotContext, now: now)
    }

    private var offer: QuickLogOffer {
        entry.offer(target: target, lots: vials, presets: presets, listed: listed, compounds: compounds, context: slotContext, now: now)
    }

    /// The vials the core says can give this dose, the one to use first on top, each with the doses left.
    var usableVials: [DueDoseLot] {
        guard isInjected, let quantity = dose.doseUnknown ? nil : dose.entry.quantity else { return [] }
        return DoseDueSlots.usableLots(compoundId: dose.compoundId, quantity: quantity, route: dose.route, lots: vials, presets: presets,
                                       atSec: takenSec, zone: zone)
    }

    func vialName(_ id: String, _ label: String) -> String { GooseVialBench.name(id, label, among: vials) }

    /// The draw of the dose from the vial it names, or that there is none. A vial that cannot give it is still named, because the
    /// refusal is about that one.
    var draw: GooseDraw {
        guard isInjected, let id = dose.selectedLotId, let lot = vials.first(where: { $0.id == id }) else {
            return GooseFormatter.draw(units: nil, milliliters: nil, vial: nil, strength: nil)
        }
        let name = vialName(lot.id, lot.label)
        if !dose.doseUnknown, let quantity = dose.entry.quantity, let drawn = PendingSyringeDraw(quantity, from: lot) {
            return QuickLogQuestion.drawn(drawn, vial: name)
        }
        return GooseFormatter.draw(units: nil, milliliters: nil, vial: name, strength: lot.strength?.perMl, strengthUnit: lot.strength?.unit ?? .mg)
    }

    /// Why the vial of the dose being set cannot give it.
    func vialRefusal(_ own: Result<PendingDoseCommit, QuickLogRefusal>) -> GooseVialRefusal? {
        guard case .failure(let refusal) = own, let vial = refusal.vial else { return nil }
        return GooseVialRefusal(vial, lots: vials, zone: zone)
    }

    // MARK: The usual doses

    /// The doses this person takes most around this hour. A compound already in the stack is not offered again: a second dose of
    /// it is chosen by hand.
    private var usuals: [GooseDoseRecord] {
        guard let bundle else { return [] }
        let staged = Set(entry.staged.map { DoseDueSlots.canonicalCompoundId($0.compoundId) })
        return GooseUsualDoses.rank(doses: bundle.inputs.substances.doses, nowEpochSec: nowSec, timeZone: target.zone,
                                    limit: Self.usualLimit + staged.count)
            .filter { !staged.contains(DoseDueSlots.canonicalCompoundId($0.compoundId)) }
    }

    /// What the user usually takes of the compound, or what Goose does. It stands beside the empty field and never in it.
    private var usualDose: UsualDose? { habit(of: dose.compoundId).usual.flatMap { $0.amount > 0 ? $0 : nil } }

    func habit(of compoundId: String) -> CompoundHabit {
        CompoundHabit(compoundId: compoundId, doses: history.map { DoseDueSlots.DoseEvidence($0) }, spec: compounds.spec(compoundId))
    }

    func choose(_ spec: PkCompoundSpec) {
        var next = dose
        next.choose(spec, habit: habit(of: spec.id))
        dose = next
        (search, rulerBase, sameDose) = ("", nil, nil)
    }

    private func take(_ usual: GooseDoseRecord) {
        var next = dose
        next.applyUsual(usual)
        next.ownName = compounds.spec(usual.compoundId)?.name
        dose = next
        (search, rulerBase, sameDose) = ("", next.amount, nil)
    }

    // MARK: The page

    var body: some View {
        let own = commitResult(for: dose), offer = self.offer, forecast = self.forecast(own)
        return GooseCapturePage(
            title: "Log", name: dose.compoundId.isEmpty ? nil : dose.compoundName, question: question,
            pane: panes.last.map { pane($0, own: own) }, dismiss: close,
            kinds: { kinds },
            stack: stack,
            recent: { recent },
            usual: usualSections,
            figure: { if !dose.compoundId.isEmpty { amountAndPreview(forecast) } },
            ruler: { if hasAmount { ruler } },
            settings: { if !dose.compoundId.isEmpty { settings(own) } },
            footer: { footer(own, offer: offer) }
        )
        .allowsHitTesting(!showsUnits)
        .accessibilityHidden(showsUnits)
        .overlay { if showsUnits { unitMenu } }
        .onChange(of: dose.compoundId) { _, _ in
            comparing = false
            fine = false
        }
        .onChange(of: vialKey, initial: true) { _, _ in
            guard !frozen else { return }
            if let bundle { entry.nameOwnCompounds(bundle.compounds) }
            entry.offerVials(lots: vials, presets: presets, atSec: takenSec)
        }
        .onChange(of: drawKey, initial: true) { before, now in draws.follow(before == now ? nil : before, now) }
        .task(id: supplyKey) { await readSupply() }
        .task(id: takenDay) { await readPastBed() }
        .onReceive(NotificationCenter.default.publisher(for: .NSSystemTimeZoneDidChange)) { _ in zoneChanges += 1 }
        .onAppear(perform: begin)
        .onDisappear { trace.dismissed() }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("screen.quickLog")
    }

    @ViewBuilder private var kinds: some View {
        if let captureMode {
            GooseChoice(options: GooseCaptureMode.allCases.map { GooseChoiceOption(id: "capture.mode.\($0.key)", label: $0.label, enabled: !frozen) },
                        selected: "capture.mode.\(captureMode.wrappedValue.key)") { id in
                if let next = GooseCaptureMode.allCases.first(where: { id == "capture.mode.\($0.key)" }) { captureMode.wrappedValue = next }
            }
        }
    }

    private func begin() {
        trace.open()
        if rulerBase == nil { rulerBase = dose.amount }
        if let initialRecipeId, entry.openedRecipeId != initialRecipeId,
           let recipe = bundle?.substances.stackRecipes.first(where: { $0.id == initialRecipeId }) {
            entry.openedRecipeId = initialRecipeId
            stageRecipe(recipe)
        }
    }

    /// Every way of closing comes here. Something that was typed is never dropped without a yes.
    private func close() {
        guard !pending else { return }
        if isVialTyped {
            ask = .vial(.close)
        } else if !committed, entry.isChanged(since: opened) {
            isTyping = false
            ask = .close
        } else {
            dismiss()
        }
    }

    // MARK: What it watches

    /// Everything the offered vial depends on: a change to any of it asks the core again.
    private struct VialKey: Equatable {
        let compoundId: String, staged: Int, entry: DoseAmountEntry, unknown: Bool, route: Route, minute: Int64, vials: [InventoryLot]
    }

    private var vialKey: VialKey {
        VialKey(compoundId: dose.compoundId, staged: entry.staged.count, entry: dose.entry, unknown: dose.doseUnknown, route: dose.route,
                minute: takenSec / 60, vials: vials)
    }

    private var drawKey: ShownDraws.Key {
        .init(compoundId: dose.compoundId, entry: dose.entry, unknown: dose.doseUnknown, lotId: dose.selectedLotId, draw: draw)
    }

    private struct SupplyKey: Equatable { let compoundId: String, serial: Int }
    private var supplyKey: SupplyKey { SupplyKey(compoundId: dose.compoundId, serial: model.bundleSerial) }

    /// The doses left in each open vial of the compound. Without an answer the row says nothing about them.
    private func readSupply() async {
        guard let context = writeContext, context.currentBundle(in: model) != nil else { return supply = Supply() }
        let id = dose.compoundId, at = nowSec, zone = self.zone, key = BiohackStoreValidation.normalizeCompoundKey(id)
        guard !id.isEmpty, vials.contains(where: { BiohackStoreValidation.normalizeCompoundKey($0.compoundId) == key }) else { return supply = Supply() }
        let read = try? await model.readJournal { journal -> Supply in
            let schedules = try await journal.listSchedules(), presets = try await journal.listPresets(compoundId: nil)
            let history = try await journal.supplyHistory(schedules, nowEpochSec: at, zone: zone)
            var supply = Supply(notes: try await journal.supplyNotes().vials)
            for lot in try await journal.listInventoryLots(compoundId: nil, activeOnly: true)
            where BiohackStoreValidation.normalizeCompoundKey(lot.compoundId) == key {
                supply.left[lot.id] = try LotSupplyEvaluator.supply(lot: lot, presets: presets, schedules: schedules, history: history,
                                                                    nowEpochSec: at, zone: zone).dosesLeft
            }
            return supply
        }
        guard !Task.isCancelled, context.currentBundle(in: model) != nil else { return }
        supply = read ?? Supply()
    }

    /// `4 doses left, use by Sun 17 Jan`
    func dosesLeft(in lotId: String) -> String? {
        supply.left[lotId].map { GooseFormatter.dosesLeft($0.count, useBy: $0.useByIso.flatMap(PkLocalDate.init(iso:)), today: today) }
    }

    func leftIn(_ lotId: String) -> DosesLeft? { supply.left[lotId] }

    /// What a count cannot follow, beside that count.
    func supplyNote(_ lotId: String) -> String? {
        switch supply.notes[lotId] {
        case .mayBeOff: "A dose with no known amount is not counted"
        case .cannotFollow: "Doses take nothing off this count"
        case nil: nil
        }
    }
}

// MARK: - The stack and what is offered

extension QuickLogSheet {
    private var stack: [GooseSection] {
        guard !entry.rows.isEmpty else { return [] }
        let isSetting = !dose.isBlank, count = entry.staged.count + (isSetting ? 1 : 0)
        let save = entry.staged.isEmpty ? nil : GooseAction(label: entry.newRecipeName ?? "Save as recipe",
                                                            spoken: entry.newRecipeName.map(GooseFormatter.savesRecipe), enabled: !frozen) {
            recipeName = entry.newRecipeName ?? ""
            panes.append(.recipeName)
        }
        return [GooseSection("In this stack", count: count, action: save, rows: {
            ForEach(entry.rows) { row in
                if row.isRemoved { removedRow(row) } else { stackRow(row.dose) }
            }
            if isSetting {
                GooseListRow(title: dose.compoundName, detail: GooseFormatter.doseNumber(count, setBelow: true), mark: mark(dose.compoundId),
                             kind: dose.isFilled && !dose.doseUnknown ? .reading(.value(dose.readout)) : .fact(), inSheet: true,
                             action: GooseAction(label: "Take out", spoken: "Take \(GooseFormatter.dose(dose.readout, compound: dose.compoundName)) out of the stack", enabled: !frozen) {
                                 entry.removeDose()
                                 rulerBase = nil
                             }, actionIcon: .close)
            }
            if count > 0 { takenRow(doses: count) }
        })]
    }

    private func removedRow(_ row: QuickLogDraft.Row) -> some View {
        GooseListRow(title: GooseFormatter.removedDose(row.dose.readout, compound: row.dose.compoundName), kind: .fact(), inSheet: true, isRemoved: true,
                     action: GooseAction(label: "Put back", enabled: !frozen) { entry.putBack(row.id) })
    }

    /// An injection has its site, its vial and its draw in the list, so a wrong vial is seen here and not only above the button.
    private func stackRow(_ item: GooseQuickDoseDraft) -> some View {
        var lines: [String] = [], problem: String?
        switch commitResult(for: item) {
        case .success(let commit):
            if InjectionSiteRotationAdvisor.requiresRotation(route: item.route) {
                lines = [GooseFormatter.site(item.selectedSite?.rawValue) ?? "Not recorded",
                         item.vialsExpired == true && item.selectedLotId == nil ? "No vial. Every open vial has expired"
                            : commit.draw.map { QuickLogQuestion.drawn($0).short } ?? commit.savedDose.draw?.label ?? "No vial, no draw"]
            }
        case .failure(let refusal): problem = refusal.message
        }
        return GooseListRow(title: item.compoundName, detail: lines.first, note: lines.count > 1 ? lines[1] : nil, mark: mark(item.compoundId),
                            kind: item.doseUnknown ? .fact(GooseFormatter.amountNotRecorded) : .reading(.value(item.readout)), inSheet: true,
                            problem: problem,
                            action: GooseAction(label: "Take out", spoken: "Take \(GooseFormatter.dose(item.readout, compound: item.compoundName)) out of the stack", enabled: !frozen) {
                                entry.removeStaged(item.requestId)
                            }, actionIcon: .close)
    }

    /// Before anything is chosen: search. Afterwards the compound that is being set, and the ones that are recent.
    @ViewBuilder private var recent: some View {
        let isStack = !entry.rows.isEmpty
        VStack(alignment: .leading, spacing: 0) {
            if isStack { GooseSectionHeader(title: GooseFormatter.doseNumber(entry.staged.count + 1)) }
            if let day = target.pastDay {
                GooseText(GooseFormatter.dayTitle(day, today: today), role: .detail)
                    .accessibilityIdentifier("entry.day")
                if dose.compoundId.isEmpty { takenRow(doses: 1) }
            }
            if dose.compoundId.isEmpty { searchField } else { options }
        }
    }

    var searchField: some View {
        GooseField(label: GooseFormatter.searchCompounds(compounds.allSpecs.count), text: search, placeholder: "Search compounds", kind: .search,
                   enabled: !frozen, id: "quickLog.search") { search = $0 }
    }

    /// As many as stand on one line at the user's text size, and always "All".
    private var options: some View {
        let id = DoseDueSlots.canonicalCompoundId(dose.compoundId)
        let others = usuals.filter { DoseDueSlots.canonicalCompoundId($0.compoundId) != id }.prefix(Self.recentLimit - 1)
        return ViewThatFits(in: .horizontal) {
            ForEach((0...others.count).reversed(), id: \.self) { count in
                HStack(spacing: GooseSpacing.s8) {
                    GooseOption(label: dose.compoundName, chosen: true, enabled: !frozen) {}
                    ForEach(others.prefix(count), id: \.id) { usual in
                        GooseOption(label: compoundName(usual.compoundId), chosen: false, enabled: !frozen) { take(usual) }
                    }
                    all
                }
                .fixedSize()
            }
            VStack(alignment: .leading, spacing: GooseSpacing.s12) {
                GooseOption(label: dose.compoundName, chosen: true, enabled: !frozen) {}
                all
            }
        }
    }

    private var all: some View {
        GooseOption(label: "All", chosen: false, enabled: !frozen) { panes.append(.compounds) }
            .accessibilityIdentifier("quickLog.compound")
    }

    func compoundName(_ id: String) -> String { compounds.spec(id)?.name ?? GooseAppModel.compoundName(id) }

    private var usualSections: [GooseSection] {
        guard dose.compoundId.isEmpty else { return [] }
        if !search.trimmingCharacters(in: .whitespaces).isEmpty { return foundSections }
        let usuals = Array(self.usuals.prefix(Self.usualLimit)), recipes = bundle?.substances.stackRecipes ?? []
        let everything = GooseSection(rows: {
            GooseListRow(title: "All compounds", kind: .link(GooseFormatter.count(compounds.allSpecs.count)), inSheet: true) { panes.append(.compounds) }
                .accessibilityIdentifier("quickLog.compound")
            GooseListRow(title: "Recipes", kind: .link(recipes.isEmpty ? "None" : GooseFormatter.count(recipes.count)), inSheet: true) {
                panes.append(.recipes)
            }
        })
        guard !usuals.isEmpty else { return [everything] }
        return [GooseSection("Your usual doses", rows: {
            ForEach(usuals, id: \.id) { usual in
                let route = usual.route ?? compounds.spec(usual.compoundId)?.defaultRoute ?? .oral
                GooseListRow(title: compoundName(usual.compoundId), detail: GooseFormatter.routeAndVial(route, vial: onlyVial(for: usual, route: route)),
                             mark: mark(usual.compoundId), kind: .link(readout: GooseFormatter.amount(usual.amount, unit: usual.unit)),
                             inSheet: true) { take(usual) }
                    .accessibilityIdentifier("quickLog.usual.\(usual.id)")
            }
        }), everything]
    }

    /// The one vial that can give this dose now. With several the user picks later, so none is named here.
    private func onlyVial(for usual: GooseDoseRecord, route: Route) -> String? {
        DoseDueSlots.drawLot(compoundId: usual.compoundId, quantity: DoseQuantity(usual.amount, usual.unit), route: route, lots: vials,
                             presets: presets, atSec: takenSec, zone: zone).map { vialName($0.lotId, $0.label) }
    }
}

// MARK: - The figure, the preview and the ruler

extension QuickLogSheet {
    private var hasAmount: Bool {
        !dose.compoundId.isEmpty && !dose.doseUnknown && dose.asksUnit != true && dose.entry.quantity != nil
    }

    private func amountAndPreview(_ forecast: QuickLogForecast?) -> some View {
        VStack(alignment: .leading, spacing: GooseSpacing.s16) {
            figure(forecast)
            preview(forecast)
        }
        .background {
            if isTyping, panes.isEmpty {
                GeometryReader { geometry in
                    AmountReveal(viewportHeight: geometry.bounds(of: .scrollView)?.height,
                                 hasAmount: hasAmount)
                        .accessibilityHidden(true)
                }
            }
        }
    }

    /// The accessory can appear before the pad. The first forecast can already fit
    /// then, and keep exactly the same size while the sheet's viewport shrinks.
    private struct AmountReveal: UIViewRepresentable {
        let viewportHeight: CGFloat?
        let hasAmount: Bool

        func makeUIView(context: Context) -> Target {
            let target = Target()
            target.isUserInteractionEnabled = false
            return target
        }

        func updateUIView(_ target: Target, context: Context) {
            target.viewportHeight = viewportHeight
            target.hasAmount = hasAmount
        }

        func sizeThatFits(_ proposal: ProposedViewSize, uiView: Target, context: Context) -> CGSize? {
            guard let width = proposal.width, let height = proposal.height else { return nil }
            return CGSize(width: width, height: height)
        }

        final class Target: UIView {
            private struct Layout: Equatable {
                let viewport: CGFloat
                let content: CGFloat
                let hasAmount: Bool
            }

            private var measured: Layout?
            var viewportHeight: CGFloat? {
                didSet { if viewportHeight != oldValue { setNeedsLayout() } }
            }
            var hasAmount = false {
                didSet { if hasAmount != oldValue { setNeedsLayout() } }
            }
            private weak var sheet: UIScrollView?
            private var userScrolled = false

            override func didMoveToWindow() {
                super.didMoveToWindow()
                sheet?.panGestureRecognizer.removeTarget(self, action: #selector(panned))
                sheet = nil
                measured = nil
                guard window != nil else { return }
                var parent = superview
                while let view = parent, !(view is UIScrollView) { parent = view.superview }
                sheet = parent as? UIScrollView
                sheet?.panGestureRecognizer.addTarget(self, action: #selector(panned))
                setNeedsLayout()
            }

            @objc private func panned() { userScrolled = true }

            override func layoutSubviews() {
                super.layoutSubviews()
                // Read the enclosing bounds after the sheet has placed both the
                // scroll view and the pinned confirmation for this layout pass.
                guard !userScrolled, !bounds.isEmpty else { return }
                DispatchQueue.main.async { [weak self] in self?.reveal() }
            }

            private func reveal() {
                guard !userScrolled, let scroll = sheet,
                      !scroll.isTracking, !scroll.isDragging, !scroll.isDecelerating else { return }
                let visible = scroll.bounds.inset(by: scroll.adjustedContentInset)
                guard !visible.isEmpty else { return }
                // A change in scroll position alone must never trigger another reveal.
                let layout = Layout(viewport: visible.height, content: bounds.height, hasAmount: hasAmount)
                guard measured != layout else { return }
                measured = layout
                var target = convert(bounds, to: scroll)
                target.size.height += CGFloat(GooseSpacing.s24) // GooseSheetScroll's fade
                // Align an empty figure at the top to make room for its forecast.
                // Keep it first if larger text needs more than one viewport.
                guard target.minY < visible.minY || target.maxY > visible.maxY else { return }
                target.size.height = hasAmount ? min(visible.height, target.height) : visible.height
                scroll.scrollRectToVisible(target, animated: false)
            }
        }
    }

    private func figure(_ forecast: QuickLogForecast?) -> some View {
        VStack(alignment: .leading, spacing: GooseSpacing.s12) {
            GooseFigure(shown: shownAmount, size: .medium, supporting: supporting(forecast), unitMenu: dose.doseUnknown ? nil : unitAction,
                        edit: GooseAction(label: "Amount", spoken: "Change the amount", enabled: !frozen && !dose.doseUnknown) { isTyping = true })
                .gooseMenuAnchor($figureFrame)
                .background {
                    GooseFigureKeyboard(isOpen: $isTyping, text: dose.amountText, spoken: "Amount", refused: { refusesDigits = $0 }, change: typed)
                        .frame(width: 1, height: 1)
                        .opacity(0.02)
                }
                .accessibilityElement(children: .contain)
                .accessibilityIdentifier("quickLog.figure")
            if refusesDigits { look(GooseFormatter.tooManyDigits) }
            if let issue = dose.amountIssue {
                look(issue).accessibilityIdentifier("quickLog.preview")
            }
            if let sameDose, sameDose.now == dose.entry {
                GooseText(GooseFormatter.sameDose(sameDose.was, drawKept: draw.hasDraw), role: .detail, color: .textPrimary)
            }
            if let line = takenLine ?? changedDraw { look(line) }
            if isInjected, let problem = draw.problem { look(problem) }
            if !dose.doseUnknown, dose.amountText.isEmpty, let usual = usualDose { suggestion(usual) }
        }
    }

    private var shownAmount: GooseShown {
        guard !dose.doseUnknown, !dose.amountText.trimmingCharacters(in: .whitespaces).isEmpty else { return .missing(.notRecorded) }
        // Nobody said in which unit yet, so none stands beside the number.
        guard dose.asksUnit != true else { return .value(GooseReadout(parts: dose.readout.parts.map { GooseReadoutPart(number: $0.number) })) }
        return .value(dose.readout)
    }

    private var unitAction: GooseAction {
        GooseAction(label: dose.asksUnit == true ? "Choose a unit" : dose.unit.symbol, spoken: "Unit, \(dose.asksUnit == true ? "not chosen" : dose.unit.symbol)",
                    enabled: !frozen) {
            isTyping = false
            UIApplication.shared.sendAction(#selector(UIResponder.resignFirstResponder), to: nil, from: nil, for: nil)
            showsUnits = true
        }
    }

    private var unitMenu: some View {
        let quantity = dose.asksUnit == true ? nil : dose.entry.quantity
        let rows = units.map { unit -> GooseMenuRow in
            let same = quantity.flatMap { try? $0.convertTo(unit) }.map { GooseFormatter.amount($0.amount, unit: unit).parts[0].number }
            return GooseMenuRow(id: unit.rawValue, title: unit.symbol, trailing: quantity == nil ? nil : same ?? "Clears the amount",
                                chosen: dose.asksUnit != true && !dose.doseUnknown && unit == dose.unit)
        } + [GooseMenuRow(id: "none", title: GooseFormatter.amountNotRecorded, detail: "Saves the dose with no number", chosen: dose.doseUnknown)]
        return GooseMenu(rows: rows, anchor: figureFrame, select: { id in
            if let unit = DoseUnit(rawValue: id) { pickUnit(unit) } else { dose.leaveOutAmount() }
        }, dismiss: { showsUnits = false })
    }

    private func pickUnit(_ unit: DoseUnit) {
        let was = dose.readout, before = dose.asksUnit == true ? nil : dose.entry.quantity
        guard dose.asksUnit == true || unit != dose.unit else { return }
        dose.chooseUnit(unit)
        rulerBase = dose.amount
        sameDose = before != nil && dose.amount != nil ? SameDose(was: was, now: dose.entry) : nil
    }

    private func typed(_ text: String) {
        dose.amountText = text
        (rulerBase, sameDose) = (dose.amount, nil)
    }

    /// For an injection always the draw: a level there could be read as an amount to draw. For anything else the level at bed.
    private func supporting(_ forecast: QuickLogForecast?) -> GooseSupporting? {
        if isInjected { return .draw(draw) }
        guard dose.asksRoute != true, !dose.doseUnknown else { return nil }
        guard let spec, GoosePkSampling.isDrawn(spec) else { return .reading(label: "Level at bed", shown: .missing(.noCurve), line: nil) }
        guard let forecast, let bed = forecast.bed, let level = forecast.atBed else { return nil }
        let limit = forecast.limit(of: spec)
        let label = isBedAssumed ? GooseFormatter.levelTitleAt(bed, zone: zone) : GooseFormatter.levelTitle(bed, atBed: true, zone: zone)
        return .reading(label: label, shown: .value(level), line: limit?.words, tone: limit?.tone ?? .none, toneAt: .line)
    }

    /// `Already taken from Vial B, which has expired. Its last day was Mon 14 Dec`
    private var takenLine: String? {
        guard isInjected, dose.wasTakenFromExpired(lots: vials, atSec: takenSec, zone: zone), let lot = vials.first(where: { $0.id == dose.selectedLotId }),
              let last = VialRule.lastDay(of: lot, zone: zone) else { return nil }
        return GooseFormatter.takenFromExpired(vialName(lot.id, lot.label), lastDay: last, today: today)
    }

    private var changedDraw: String? {
        guard isInjected, !dose.doseUnknown, let was = draws.was else { return nil }
        return GooseFormatter.drawChanged(was: was, now: draw, dose: dose.readout)
    }

    private func look(_ words: String) -> some View {
        HStack(alignment: .top, spacing: GooseSpacing.s8) {
            GooseToneDot(tone: .middle, role: .body)
            GooseText(words, role: .body, color: .textPrimary)
        }
        .accessibilityElement(children: .combine)
    }

    /// One tap takes it, and it fills only the amount and its unit.
    private func suggestion(_ usual: UsualDose) -> some View {
        HStack(spacing: GooseSpacing.s12) {
            GooseOption(label: GooseFormatter.amount(usual.amount, unit: usual.unit).text, chosen: false, enabled: !frozen) {
                dose.takeAmount(usual.quantity)
                rulerBase = usual.amount
            }
            GooseText(usual.source == .yours ? "Your usual dose" : "Usual in Goose", role: .detail)
        }
    }

    // MARK: The preview

    /// The stored doses of the compound that a curve can be made of, and in words those it cannot.
    private func existing(_ spec: PkCompoundSpec) -> (doses: [PkDoseInput], leftOut: DosesLeftOut?) {
        let id = DoseDueSlots.canonicalCompoundId(spec.id)
        func isSame(_ compoundId: String) -> Bool { DoseDueSlots.canonicalCompoundId(compoundId).caseInsensitiveCompare(id) == .orderedSame }
        let logged = history.filter { isSame($0.compoundId) }.compactMap { try? $0.pkInput() }
        // Doses of the same save are in the body too.
        let staged = entry.staged.filter { isSame($0.compoundId) && !$0.doseUnknown }.compactMap { $0.draftPkInput(at: takenSec) }
        return spec.usable(logged + staged)
    }

    private func forecast(_ own: Result<PendingDoseCommit, QuickLogRefusal>) -> QuickLogForecast? {
        guard let spec, let bundle, hasAmount, dose.asksRoute != true, entry.time != .unset,
              var input = dose.draftPkInput(at: takenSec) else { return nil }
        // A volume counts as what it held, by the strength of its own vial.
        if input.quantity.family == .volume, case .success(let commit) = own, let held = commit.draw?.holds { input.quantity = held }
        guard let measured = input.measured(for: spec), let bed else { return nil }
        return QuickLogForecast(spec: spec, existing: existing(spec).doses, dose: measured, meals: bundle.inputs.today.mealEpochsSec,
                                bed: bed.epochSec, body: bundle.inputs.today.bodyContext)
    }

    private var takenDay: PkLocalDate { DoseDueSlots.logicalDay(nowSec: takenSec, zone: zone) }

    /// The core's bedtime of the day the dose is taken on. That of today is in the bundle, and that of a past day is read once. Nothing
    /// until it is there: a level at an assumed one would be another number a moment later.
    private var bed: (epochSec: Int64, assumed: String?)? {
        let window = TodaySnapshot.window(nowEpochSec: takenSec, zone: zone), known: Int64?
        if window.day == today {
            known = bundle?.inputs.today.plannedBedtimeEpochSec
        } else if let pastBed, pastBed.day == window.day {
            known = pastBed.known
        } else {
            return nil
        }
        return TodaySnapshot.bedtime(windowStart: window.start, windowEnd: window.end, zone: zone, planned: known)
    }

    private var isBedAssumed: Bool { bed?.assumed != nil }

    /// A bedtime that could not be read is one that nobody knows, and the core then assumes it.
    private func readPastBed() async {
        guard let context = writeContext, context.currentBundle(in: model) != nil else { return }
        let day = takenDay
        guard day != today, pastBed?.day != day else { return }
        let known = try? await model.readBedtime(on: day).known
        if !Task.isCancelled, context.currentBundle(in: model) != nil { pastBed = (day, known) }
    }

    @ViewBuilder private func preview(_ forecast: QuickLogForecast?) -> some View {
        if dose.doseUnknown {
            VStack(alignment: .leading, spacing: GooseSpacing.s16) {
                VStack(alignment: .leading, spacing: GooseSpacing.s4) {
                    GooseText(GooseFormatter.amountNotRecorded, role: .rowTitle)
                    GooseText("The dose is listed with its time. It adds no level, and it is never counted as zero.", role: .body)
                }
                GooseButton(label: "Enter an amount", kind: .secondary, enabled: !frozen) {
                    dose.doseUnknown = false
                    isTyping = true
                }
            }
        } else if hasAmount, let spec, let bundle, dose.asksRoute != true, entry.time != .unset {
            let when = entry.time == .now ? GooseDosePreviewPlan.demo(nowSec: nowSec).summary
                : GooseFormatter.doseDateTime(takenSec, zone: zone, today: today)
            let summary = when + ", " + dose.readout.text
            let height = GooseCaptureMetrics.previewHeight(collapsed: isTyping)
            VStack(alignment: .leading, spacing: GooseSpacing.s8) {
                Group {
                    if let forecast, !isTyping {
                        edgeToEdge {
                            GooseForecast(mark: mark(spec.id) ?? .noCurve, measure: forecast.measure,
                                          without: comparing ? forecast.without : [], with: forecast.with,
                                          low: forecast.low, high: forecast.high, start: forecast.start, end: forecast.end,
                                          zone: zone, now: nowSec, bed: isBedAssumed ? nil : forecast.bed,
                                          byDay: forecast.byDay, height: height)
                        }
                        .frame(maxWidth: .infinity, minHeight: height, alignment: .leading)
                        .accessibilityElement(children: .contain)
                    } else {
                        // The summary occupies the padded line even when its digits are short.
                        GooseText(dose.readout, role: .detail)
                            .frame(maxWidth: .infinity, minHeight: height, alignment: .leading)
                            .accessibilityElement(children: .ignore)
                            .contentShape(.accessibility, Rectangle())
                            .accessibilityAddTraits(.isStaticText)
                    }
                }
                .accessibilityLabel("Dose preview")
                .accessibilityValue(Text(verbatim: summary))
                .accessibilityIdentifier("quickLog.preview")
                if let forecast {
                    if let line = forecast.line(zone: zone, today: today) { GooseText(line, role: .detail) }
                    if !isTyping {
                        ForEach(assumptions(spec, forecast, body: bundle.inputs.today.bodyContext), id: \.self) { GooseText($0, role: .detail) }
                        GooseButton(label: "Compare with baseline", kind: .quiet) { comparing.toggle() }
                            .accessibilityAddTraits(comparing ? .isSelected : [])
                            .accessibilityIdentifier("quickLog.compare")
                    }
                } else {
                    GooseText(GoosePkSampling.isDrawn(spec) ? "Estimate unavailable" : GooseForecast.noCurve, role: .body)
                }
            }
        }
    }

    /// What the curve rests on that nobody told Goose, and what it could not count. In the core's words.
    private func assumptions(_ spec: PkCompoundSpec, _ forecast: QuickLogForecast, body: PkBodyContext) -> [String] {
        [existing(spec).leftOut?.text, isBedAssumed ? forecast.bed.map { GooseFormatter.assumesBedtime($0, zone: zone) } : nil, body.weightAssumed(for: [spec]), spec.estimateNote].compactMap { $0 }
    }

    // MARK: The ruler

    private var ruler: some View {
        let coarse = Self.rulerStep(for: rulerBase ?? usualDose?.quantity.amount(in: dose.unit) ?? 1)
        let step = fine ? coarse / 4 : coarse
        return VStack(spacing: GooseSpacing.s8) {
            GooseRuler(value: dose.amount, tick: step / 5, buttonStep: step, range: (step / 5)...(coarse * 400), unit: dose.unit.symbol,
                              format: { GooseFormatter.amount($0, unit: dose.unit) }, enabled: !frozen, spoken: "Amount") { next in
                isTyping = false
                dose.amountText = DoseQuantity(next, dose.unit).exactAmountText
                sameDose = nil
            }
            .accessibilityElement(children: .contain)
            .accessibilityValue(Text(verbatim: dose.readout.text))
            .accessibilityIdentifier("quickLog.ruler")
            GooseButton(label: "Fine 0.25×", kind: .quiet, enabled: !frozen) { fine.toggle() }
                .accessibilityAddTraits(fine ? .isSelected : [])
        }
    }

    /// A button moves by about a fifth of the amount, on a round number: 25 at 120, 50 at 250, 0.05 at 0.25. A tick is a fifth of that.
    nonisolated static func rulerStep(for amount: Double) -> Double {
        guard amount.isFinite, amount > 0 else { return 1 }
        let tens = pow(10, floor(log10(amount) + 1e-9)), first = amount / tens
        let step = first < 2.5 - 1e-9 ? tens / 4 : first < 5 - 1e-9 ? tens / 2 : tens
        // As the decimal it is written with, so that every tick is a round number too.
        return Double(String(format: "%.12g", step)) ?? step
    }
}

private extension DoseQuantity {
    /// The number in another unit of the same kind.
    func amount(in unit: DoseUnit) -> Double? { (try? convertTo(unit))?.amount }
}

// MARK: - The rows

extension QuickLogSheet {
    @ViewBuilder private func settings(_ own: Result<PendingDoseCommit, QuickLogRefusal>) -> some View {
        GooseListRow(title: "Route", detail: dose.asksRoute == true ? spec.map { GooseFormatter.usualRoute($0.defaultRoute) } : nil,
                     kind: .link(dose.asksRoute == true ? "Choose" : GooseFormatter.route(dose.route)), inSheet: true, enabled: !frozen) { open(.route) }
            .accessibilityIdentifier("quickLog.route")
        if isInjected {
            siteRow
            vialRow(own)
        }
        if entry.rows.isEmpty { takenRow(doses: 1) }
        GooseListRow(title: "Note and more", kind: .link(GooseFormatter.noteAndMore(alsoSaved)), inSheet: true, enabled: !frozen) { open(.more) }
            .accessibilityIdentifier("quickLog.options")
    }

    func open(_ pane: QuickLogPane) {
        isTyping = false
        refusedLotId = nil
        picked = nil
        panes.append(pane)
    }

    func back() { if !panes.isEmpty { panes.removeLast() } }

    /// Back from the form of a new vial. What was typed there is never dropped without a yes.
    func leaveVial() { if isVialTyped { ask = .vial(.back) } else { back() } }

    /// Back at the figure with the keyboard open.
    func changeAmount() { isTyping = true }

    /// What is saved with the dose besides the rest, in the core's words.
    private var alsoSaved: [String] {
        if case .success(let commit) = commitResult(for: dose) { return commit.alsoSaved }
        return dose.note.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? [] : ["with a note"]
    }

    var sites: SiteRotationSheet.Pane { SiteRotationSheet.pane(route: dose.route, doses: history, nowEpochSec: nowSec, zone: zone) }

    private var siteRow: some View {
        let detail = dose.selectedSite.map { site in
            SiteRotationSheet.lastDay(site, doses: history, nowEpochSec: nowSec, zone: zone).map { GooseFormatter.siteLastUsed($0, today: today) }
                ?? SiteRotationSheet.notUsed
        } ?? GooseFormatter.siteNext(sites.suggested?.rawValue ?? "")
        let isResting = dose.selectedSite.flatMap { sites.detail(of: $0)?.isResting } ?? false
        return GooseListRow(title: "Site", detail: detail, detailTone: isResting ? .middle : .none, kind: .link(GooseFormatter.site(dose.selectedSite?.rawValue) ?? "Not recorded"), inSheet: true,
                            enabled: !frozen) { open(.site) }
    }

    @ViewBuilder private func vialRow(_ own: Result<PendingDoseCommit, QuickLogRefusal>) -> some View {
        let usable = usableVials.filter { $0.closedDayIso == nil }
        let detail = vialDetail(own, usable: usable)
        GooseListRow(title: "Vial", detail: detail.words, detailTone: detail.tone, note: dose.selectedLotId.flatMap(supplyNote),
                     kind: .link(GooseQuickDoseDraft.vialWords(dose, vials: vials, listed: [], usable: usable.count)), inSheet: true,
                     enabled: !frozen) { open(.vial) }
    }

    /// It has the dot of what is wrong with the vial, and none while it can give the dose.
    private func vialDetail(_ own: Result<PendingDoseCommit, QuickLogRefusal>, usable: [DueDoseLot]) -> (words: String?, tone: GooseTone) {
        if let id = dose.selectedLotId {
            if dose.doseUnknown { return ("Kept on the record, not drawn down", .none) }
            if let refusal = vialRefusal(own) {
                let words = switch refusal.reason {
                case .expired: GooseFormatter.hasExpired(refusal.vial)
                case .tooLittle: GooseFormatter.tooLittleLeft(refusal.vial)
                case .other(let words): words
                }
                return (words, .low)
            }
            if let lot = vials.first(where: { $0.id == id }), VialRule.hasExpired(lot, atSec: takenSec, zone: zone), let left = expired(lot) {
                return (left, .low)
            }
            let closed = usableVials.first { $0.lotId == id }?.closedDayIso.flatMap(PkLocalDate.init(iso:))
            return (closed.map { GooseFormatter.closedOn($0, today: today) } ?? dosesLeft(in: id), .none)
        }
        if usable.count > 0 { return (GooseFormatter.canBeUsed(usable.count), .none) }
        // Why there is none, by the vial that ran out last.
        let gone = ownVials.filter { VialRule.hasExpired($0, atSec: takenSec, zone: zone) }
            .compactMap { lot in VialRule.lastDay(of: lot, zone: zone).map { (lot, $0) } }.max { $0.1 < $1.1 }
        return (gone.map { GooseFormatter.vialExpired(vialName($0.0.id, $0.0.label), lastDay: $0.1, today: today) }, .low)
    }

    /// The vials of this compound that are not deleted and not closed.
    var ownVials: [InventoryLot] {
        let key = BiohackStoreValidation.normalizeCompoundKey(dose.compoundId)
        return vials.filter { $0.isActiveDraw && $0.deletedAtEpochSec == nil && BiohackStoreValidation.normalizeCompoundKey($0.compoundId) == key }
    }

    /// `Expired, use by Mon 14 Dec, 0.75 mg left`
    func expired(_ lot: InventoryLot) -> String? {
        guard let last = VialRule.lastDay(of: lot, zone: zone), let unit = DoseUnit(code: lot.unitLabel) else { return nil }
        return GooseFormatter.expiredWithLeft(last, left: GooseFormatter.amountLeft(lot.remainingAmount, unit: unit), today: today)
    }

    /// One row for all the doses of the save.
    private func takenRow(doses: Int) -> some View {
        let words: String, detail: String?
        switch entry.time {
        case .now where target.pastDay == nil: (words, detail) = ("Now", listedUnder.map { GooseFormatter.listedUnder($0, today: today) })
        case .at(let moment):
            (words, detail) = (GooseFormatter.doseDateTime(moment, zone: zone, today: today), listedUnder.map { GooseFormatter.listedUnder($0, today: today) })
        case .now, .unset: (words, detail) = ("Choose a time", entry.wasDue.map { GooseFormatter.wasDue($0, zone: zone) })
        }
        let spoken = entry.time == .unset ? "No time" : words + (detail.map { ", \($0)" } ?? "")
        return GooseListRow(title: "Taken", detail: detail, kind: .link(GooseFormatter.takenTogether(words, doses: doses)), inSheet: true,
                            enabled: !frozen) { open(.taken) }
            .accessibilityLabel(Text(verbatim: "Taken, " + spoken))
            .accessibilityIdentifier("capture.takenRow")
    }

    /// The day the doses are listed under, when their date is another one: from 00:00 to 04:00 it is still the day before.
    private var listedUnder: PkLocalDate? {
        let day = DoseDueSlots.logicalDay(nowSec: takenSec, zone: zone)
        return day == PkLocalDate(epochSec: takenSec, zone: zone) ? nil : day
    }
}

// MARK: - The footer, the questions and the save

extension QuickLogSheet {
    private func footer(_ own: Result<PendingDoseCommit, QuickLogRefusal>, offer: QuickLogOffer) -> some View {
        var add: GooseAction?
        var isWhole = false
        if case .success = own { isWhole = true }
        var openVials: (() -> Void)?
        if vialRefusal(own) != nil {
            openVials = { open(.vial) }
        } else if dose.isBlank || isWhole,
                  let waiting = entry.staged.first(where: { $0.asksWhichVial(lots: vials, presets: presets, atSec: takenSec, zone: zone) }) {
            // Several vials can give a dose of the stack. It goes on the form again, because only the form has the pane.
            openVials = {
                entry.setAgain(waiting.requestId)
                rulerBase = dose.amount
                open(.vial)
            }
        }
        if !dose.compoundId.isEmpty {
            add = GooseAction(label: entry.staged.isEmpty ? "Add to stack" : "Add another", enabled: isWhole && !frozen && shut == nil) {
                isTyping = false
                entry.stageDose()
                rulerBase = nil
            }
        }
        return QuickLogCommitBar(offer: offer, notes: frozen ? [] : notes, listedUnder: listedUnder, today: today,
                                 problem: failure ?? shut ?? (isNotHeld ? GooseFormatter.typedDoseNotKept : nil),
                                 pending: pending, isShut: shut != nil || committed, add: add,
                                 openVials: openVials, save: { tap(offer) })
    }

    /// What the save does besides what its doses say.
    private var notes: [String] {
        entry.notes(context: slotContext, takenSec: takenSec, nowSec: nowSec, zone: target.zone).map(\.text)
            + (entry.newRecipeName.map { [GooseFormatter.savesRecipe($0)] } ?? [])
    }

    private var question: GooseSheetQuestion? {
        switch ask {
        case nil: return nil
        case .close:
            var names: [String] = []
            for item in entry.saving {
                guard let id = item.selectedLotId, let lot = vials.first(where: { $0.id == id }) else { continue }
                let name = vialName(id, lot.label)
                if !names.contains(name) { names.append(name) }
            }
            return QuickLogQuestion.close(entry, vials: names, discard: { dismiss() }, keep: { ask = nil })
        case .vial(let step):
            return QuickLogQuestion.vial(discard: {
                (ask, isVialTyped) = (nil, false)
                back()
                if case .close = step { close() }
            }, keep: { ask = nil })
        case .large(let save):
            let lines = QuickLogCommitBar.lines(save.commits, notes: notes, listedUnder: listedUnder, today: today)
            return QuickLogQuestion.large(save.large, commits: save.commits, saved: lines, log: {
                ask = nil
                self.save(confirmed: true)
            }, change: {
                ask = nil
                isTyping = true
            })
        case .taken(let refusal):
            let vial = refusal.vial.flatMap { GooseVialRefusal($0, lots: vials, zone: zone) }
            return QuickLogQuestion.taken(from: vial?.vial ?? "this vial", why: refusal.message, yes: {
                ask = nil
                if let id = refusal.vial?.lotId { entry.confirmTaken(from: id) }
            }, no: { ask = nil })
        }
    }

    private func tap(_ offer: QuickLogOffer) {
        isTyping = false
        if case .asksIfTaken(let refusal) = offer { ask = .taken(refusal) } else { save() }
    }

    func stageRecipe(_ recipe: GooseStackRecipeSummary) {
        // A golden fixture has no journal to read it from.
        guard !model.isFixtureLaunch else { return entry.stage(Self.recipeDrafts(recipe.signature), recipe: recipe.name) }
        guard let context = writeContext, context.currentBundle(in: model) != nil else {
            failure = GooseFormatter.journalNotRead
            return
        }
        let id = recipe.id, at = takenSec, zone = self.zone
        Task {
            let found = try? await model.readJournal { journal -> (name: String, doses: [RecipeDose])? in
                guard let stored = try await journal.listStackRecipes(activeOnly: false).first(where: { $0.id == id }) else { return nil }
                return (stored.name, try await RecipeDoses.look(stored, store: journal, atSec: at, zone: zone))
            }
            guard !Task.isCancelled, context.currentBundle(in: model) != nil, let found else {
                failure = GooseFormatter.journalNotRead
                return
            }
            entry.stage(Self.recipeDrafts(found.doses), recipe: found.name)
        }
    }

    /// The doses of a stored recipe as the core finds it today (`RecipeDoses.look`): none is left out. One whose compound is
    /// gone is kept and marked, so the stack says so and does not save it. Vials are offered with those of every other dose
    /// (`offerVials`), and the core refuses an amount its compound cannot be measured in.
    static func recipeDrafts(_ doses: [RecipeDose]) -> [GooseQuickDoseDraft] {
        doses.map { dose in
            var draft = GooseQuickDoseDraft()
            draft.pickCompound(dose.compoundId)
            draft.entry = DoseAmountEntry(dose.quantity)
            draft.route = dose.route
            draft.formulation = dose.formulation
            draft.ownName = dose.compoundName
            draft.compoundIsGone = dose.problem == .compoundGone
            draft.vialsExpired = dose.problem == .onlyVialExpired
            return draft
        }
    }

    /// The doses a recipe's signature names, `compound:amount:unit` each. One whose unit is not known is left out, never
    /// logged in another unit.
    static func recipeDrafts(_ signature: String) -> [GooseQuickDoseDraft] {
        signature.split(separator: "|").compactMap { part in
            let fields = part.split(separator: ":").map(String.init)
            guard fields.count >= 2 else { return nil }
            var draft = GooseQuickDoseDraft()
            draft.pickCompound(fields[0])
            var unit = draft.unit
            if fields.count < 3, PkCompoundCatalog.findByIdOrAlias(fields[0]) == nil { return nil }
            if fields.count >= 3 {
                guard let stored = DoseUnit(code: fields[2]) else { return nil }
                unit = stored
            }
            draft.entry = DoseAmountEntry(text: fields[1], unit: unit)
            return draft
        }
    }

    /// One tap: the entry is read again at this moment, so Now is the time of the tap and never that of the last redraw.
    /// Built again when a large amount is confirmed, so "now" is the moment of that answer.
    private func save(confirmed: Bool = false) {
        guard !frozen else { return }
        guard shut == nil, let context = writeContext, let activeBundle = context.currentBundle(in: model) else {
            failure = GooseFormatter.doseNotSaved(GooseFormatter.journalNotRead)
            return
        }
        let save: QuickLogSave
        switch entry.save(target: target, lots: vials, presets: presets, listed: listed, history: history, compounds: compounds,
                          schedules: activeBundle.inputs.today.schedules, context: slotContext, now: now) {
        case .success(let built): save = built
        case .failure(let refusal):
            if refusal.asksIfTaken { ask = .taken(refusal) } else { failure = GooseFormatter.doseNotSaved(refusal.message) }
            return
        }
        guard let first = save.commits.first else { return }
        failure = nil
        if !confirmed, !save.large.isEmpty {
            ask = .large(save)
            return
        }
        guard context.currentBundle(in: model) != nil else {
            failure = GooseFormatter.doseNotSaved(GooseFormatter.journalNotRead)
            return
        }
        let started = save.isStack
            ? model.commitPendingStack(save.commits, stackName: save.recipeName, source: context.session, past: save.past, allowsToday: true)
            : model.commitPendingDose(first, source: context.session, past: save.past, allowsToday: true)
        guard let write = started else {
            failure = GooseFormatter.doseNotSaved("Another save is running, or the time is no longer valid")
            return
        }
        pending = true
        Task {
            let result = await write.value
            pending = false
            switch result {
            case .saved:
                committed = true
                trace.committed()
                let summary = PendingDoseCommit.formatReceiptSummary(doses: save.commits.compactMap { try? $0.event(tapMs: $0.nowMs) })
                let when = save.past.flatMap { GooseFormatter.repeatedDoseTime($0.epochSec, zone: first.zone, loggedOffsetSec: $0.offsetSec) }
                AccessibilityNotification.Announcement(GooseFormatter.doseLogged(summary + (when.map { " at " + $0 } ?? ""))).post()
                dismiss()
            case .failed(let message): failure = GooseFormatter.doseNotSaved(Self.reason(message, of: save))
            case .partial(let message): failure = message
            }
        }
    }

    /// The core's own reason in what a write answered. `nil` when the phone could not write at all.
    private static func reason(_ message: String, of save: QuickLogSave) -> String? {
        let about = save.isStack ? "Stack did not save: " : "\(save.commits[0].sentence()) failed: "
        let why = message.hasPrefix(about) ? String(message.dropFirst(about.count)) : message
        return why == GooseFormatter.journalNotWritten ? nil : why
    }
}

// MARK: - Shared with other pages

extension QuickLogSheet {
    nonisolated static func matches(_ usual: GooseDoseRecord, compoundId: String, amount: Double?, unit: DoseUnit) -> Bool {
        usual.compoundId == compoundId && usual.unit == unit && amount.map { abs($0 - usual.amount) < 1e-6 } == true
    }

    nonisolated static func text(_ value: Double) -> String { QuickLogFormatting.text(value) }
}
