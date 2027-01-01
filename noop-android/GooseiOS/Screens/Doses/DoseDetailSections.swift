import GooseAppState
import GooseBiohack
import struct StrandCore.GooseClock
import SwiftUI

// The parts of a dose's page that are pages and sheets of their own: every dose of a compound, the edit of one, and how it felt. The twin
// is `DoseDetailSections.kt`.

// MARK: - Every dose of a compound

/// Pushed by the page of the compound.
enum DoseHistoryRoute: Hashable {
    case list(String, DoseHistory.Source)
    case record(String, DoseHistory.Selection)
}

enum DoseHistory {
    struct Source: Hashable {
        let store: UUID
        let session: UInt64
        let generation: UInt64
    }

    struct Selection: Hashable {
        let id: String
        let day: PkLocalDate
        let source: Source

        init(_ dose: GooseDoseRecord, zone: PkZone, source: Source) {
            id = dose.id
            day = dose.logicalDay(or: zone)
            self.source = source
        }

        /// Keep the phone's date rules (including DST) unless they would put
        /// the selected marker on the other side of the captured 04:00 boundary.
        func plotZone(for dose: GooseDoseRecord, on day: PkLocalDate, phone: PkZone) -> PkZone {
            DoseDueSlots.logicalDay(nowSec: dose.takenAtEpochSec, zone: phone) == day ? phone : dose.captureZone(or: phone)
        }

        func record(in history: [GooseDoseRecord]?, showing day: PkLocalDate, zone: PkZone, now: Int64) -> GooseDoseRecord? {
            guard let record = history?.first(where: { $0.id == id }), record.takenAtEpochSec <= now,
                  record.logicalDay(or: zone) == day else { return nil }
            return record
        }

        func movedDay(in history: [GooseDoseRecord]?, from previous: PkLocalDate, showing day: PkLocalDate,
                      zone: PkZone, today: PkLocalDate) -> PkLocalDate? {
            guard day == previous, let record = history?.first(where: { $0.id == id }) else { return nil }
            let next = record.logicalDay(or: zone)
            return next != previous && next <= today ? next : nil
        }
    }

    /// A history push borrows Journal's day. The presenting page takes back its own
    /// selection on return, including whether it was following Today.
    struct Origin {
        let source: Source
        let day: PkLocalDate
        let inherited: Bool

        @MainActor func restore(_ model: GooseAppModel) {
            guard source == Source(model), !model.isSwitchingSample else { return }
            if inherited && day == model.selectedDay { model.leavePage() }
            else if model.pageDay != day { model.stepPage(day.epochDay - model.pageDay.epochDay) }
        }
    }

    @MainActor static func open(_ dose: GooseDoseRecord, zone: PkZone, source: Source,
                                model: GooseAppModel, navigator: GooseNavigator?) -> Origin? {
        let selection = Selection(dose, zone: zone, source: source)
        guard let navigator, !model.isSwitchingSample, source == Source(model),
              selection.day <= model.journalToday else { return nil }
        let origin = Origin(source: source, day: model.pageDay, inherited: model.pageOverride == nil)
        if selection.day != model.pageDay { model.stepPage(selection.day.epochDay - model.pageDay.epochDay) }
        navigator.path.append(DoseHistoryRoute.record(JournalPage.canonical(dose.compoundId), selection))
        return origin
    }

    /// Every dose of one compound, the latest first.
    static func history(_ doses: [GooseDoseRecord], of compoundId: String) -> [GooseDoseRecord] {
        doses.filter { JournalPage.canonical($0.compoundId) == JournalPage.canonical(compoundId) }
            .sorted { ($0.takenAtEpochSec, $0.id) > ($1.takenAtEpochSec, $1.id) }
    }

    /// How many days after today a history of `days` days goes on: 5 after 30, so that "Now" has the room it has in the render.
    static func daysAhead(_ days: Int) -> Int { min(15, max(1, days / 6)) }

    /// Every dose in the journal, however old (DOSES-082).
    nonisolated static func stored(_ journal: SqliteBiohackStore) async throws -> [GooseDoseRecord] {
        try await journal.listAllDoses().map(GooseLiveInputs.dose)
    }
}

extension DoseHistory.Source {
    @MainActor init(_ model: GooseAppModel) {
        self.init(store: model.store.id, session: model.sources.modeGeneration, generation: model.store.admission.generation)
    }
}

/// One dose under its date and time: how it was taken, where, and how much. It opens that dose.
struct DoseHistoryRow: View {
    let dose: GooseDoseRecord
    let bundle: GooseSnapshotBundle?
    let zone: PkZone
    let today: PkLocalDate
    let open: () -> Void

    var body: some View {
        // All doses reaches beyond the snapshot's finite table of clock changes.
        GooseListRow(title: GooseFormatter.doseDateTime(dose.takenAtEpochSec, zone: bundle.map { PkZone.timeZone($0.timeZone) } ?? zone,
                                                         today: today, loggedOffsetSec: dose.utcOffsetSeconds),
                     detail: GooseFormatter.routeAndSite(dose.route, code: dose.injectionSite?.rawValue),
                     kind: .value(dose.unreadable == true ? .missing(.notLoaded) : .value(JournalPage.amount(dose))), open: open)
            .accessibilityIdentifier("doseDetail.dose.\(dose.id)")
    }
}

/// All doses of a compound: page type 5.
struct DoseHistoryPage: View {
    let compoundId: String
    var routeSource: DoseHistory.Source? = nil

    @Environment(GooseAppModel.self) private var model
    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?
    @Environment(\.dismiss) private var dismiss
    @State private var all = RecoveryRead<[GooseDoseRecord]>.loading
    @State private var origin: DoseHistory.Origin?

    private struct Row: Identifiable {
        let dose: GooseDoseRecord
        var id: String { dose.id }
    }

    var body: some View {
        let source = routeSource ?? DoseHistory.Source(model)
        let bundle = model.presentBundle, zone = bundle?.inputs.today.zone.pkZone ?? .timeZone(model.sessionSnapshot().zone)
        let rows = source == DoseHistory.Source(model) ? (all.answer ?? []).map { Row(dose: $0) } : []
        // A long list is in months, each with its year.
        let months = Dictionary(grouping: rows) { row -> Int in
            let day = PkLocalDate(epochSec: row.dose.takenAtEpochSec, zone: row.dose.captureZone(or: zone)).components
            return day.year * 12 + day.month - 1
        }
        GooseLibraryPage(
            header: GooseHeader(title: GooseAppModel.compoundName(compoundId), titleShrinks: true, back: GooseAction(label: "Back") { dismiss() }),
            card: {
                if all.hasFailed {
                    GooseCard(title: "The doses did not load", lines: ["Goose could not read them from the phone. They are still there."],
                              buttons: [GooseSheetButton(action: GooseAction(label: "Try again") { model.refresh() }, kind: .main)])
                }
            },
            groups: months.keys.sorted(by: >).map { month in
                GooseLibraryGroup(GooseFormatter.month(year: month / 12, month: month % 12 + 1), items: months[month] ?? [])
            },
            row: { row in
                DoseHistoryRow(dose: row.dose, bundle: bundle, zone: zone, today: model.today) {
                    origin = DoseHistory.open(row.dose, zone: zone, source: source, model: model, navigator: navigator)
                }
            },
            empty: {
                if case .done = all { GooseEmptyState(title: "No doses logged", sentence: "What you log of it shows here.") }
            }
        )
        .onAppear {
            origin?.restore(model)
            origin = nil
        }
        .task(id: "\(compoundId)|\(model.bundleSerial)|\(model.mode.rawValue)") {
            guard source == DoseHistory.Source(model) else { return }
            let id = compoundId
            let read: RecoveryRead<[GooseDoseRecord]>
            if model.isFixtureLaunch {
                read = .done(DoseHistory.history(bundle?.inputs.today.doses ?? [], of: id))
            } else {
                do { read = .done(DoseHistory.history(try await model.readJournal { try await DoseHistory.stored($0) }, of: id)) } catch { read = .notLoaded }
            }
            if !Task.isCancelled, source == DoseHistory.Source(model) { all = read }
        }
        .accessibilityIdentifier("screen.previousDoses")
    }
}

// MARK: - What a write changed

/// A draw as a page writes it. The units, the volume and the strength are the core's, and the formatter keeps them together.
enum DoseDrawing {
    /// Nothing is drawn without a vial. With one, what `quantity` is from it.
    static func draw(_ quantity: DoseQuantity?, from lot: InventoryLot?, among vials: [InventoryLot]) -> GooseDraw {
        guard let lot else { return GooseFormatter.draw(units: nil, milliliters: nil, vial: nil, strength: nil) }
        let drawn = quantity.flatMap { PendingSyringeDraw($0, from: lot) }
        return GooseFormatter.draw(units: drawn?.units, milliliters: drawn?.milliliters, vial: GooseVialBench.name(lot.id, lot.label, among: vials),
                                   strength: lot.strength?.perMl, strengthUnit: lot.strength?.unit ?? .mg)
    }
}

/// What a notice about a dose says of its vial, and its one Undo.
@MainActor
enum DoseNotices {
    /// The vial as it is after the write, or nothing for a dose that names none.
    static func vial(_ lotId: String?, in model: GooseAppModel) async -> (name: String, left: Double, unit: DoseUnit)? {
        guard let lotId, let read = try? await model.readJournal({ journal in
            (try await journal.getInventoryLot(lotId), try await journal.listInventoryLots(compoundId: nil, activeOnly: false))
        }), let lot = read.0, lot.deletedAtEpochSec == nil, let unit = DoseUnit(code: lot.unitLabel) else { return nil }
        return (GooseVialBench.name(lot.id, lot.label, among: read.1), lot.remainingAmount, unit)
    }

    /// Takes back the tap with this id, by the core's own list. Nothing when it worked, else the words that say why not.
    static func undo(_ operationId: String, in model: GooseAppModel, board: GooseNoticeBoard?,
                     source: DoseHistory.Source? = nil) async -> String? {
        // The journal takes one write at a time, and the 5 seconds of the notice are not held against this one.
        while model.writing {
            do { try await Task.sleep(for: .milliseconds(50)) } catch { return nil }
        }
        do {
            guard source == nil || source == DoseHistory.Source(model),
                  let operation = try await model.undoable().first(where: { $0.id == operationId }),
                  source == nil || source == DoseHistory.Source(model) else { return GooseAppModel.reason(GooseStoreError.undoIsOver) }
            guard let write = model.undo(operation) else { return nil }
            switch await write.value {
            case .saved:
                await model.settle()
                guard source == nil || source == DoseHistory.Source(model) else { return nil }
                board?.show(title: JournalUndo.undone(operation))
                return nil
            case .failed(let message), .partial(let message): return message
            }
        } catch { return GooseAppModel.reason(error) }
    }
}

// MARK: - Edit

/// What the form holds. Every field starts with what is stored.
struct DoseEdit: Equatable, Sendable {
    var entry: DoseAmountEntry
    var isUnknown: Bool
    /// An amount recorded in the user's own unit (`2 scoops`), kept until a unit choice replaces or clears it.
    var journalQuantity: JournalQuantity?
    var route: Route?
    var site: InjectionSite?
    var lotId: String?
    /// The preset of the vial that was picked here.
    var presetId: String?
    var takenAt: Int64
    var note: String
    /// The half-life of this one dose, in hours as typed. Empty for the compound's own.
    var halfLife: String

    init(_ dose: GooseDoseRecord, note: String, bundle: GooseSnapshotBundle) {
        let usual = bundle.compounds.spec(dose.compoundId)?.defaultDose.unit
        let words = dose.unreadable == true ? nil : dose.journalQuantity
        let unknown = dose.doseUnknown == true || words != nil
        isUnknown = unknown
        journalQuantity = words
        // A dose with no numeric amount is stored with a unit that nobody chose.
        entry = unknown ? DoseAmountEntry(unit: usual ?? dose.unit) : DoseAmountEntry(DoseQuantity(dose.amount, dose.unit))
        route = dose.route
        site = dose.injectionSite
        lotId = dose.lotId
        presetId = dose.presetId
        takenAt = dose.takenAtEpochSec
        self.note = note
        halfLife = dose.overrideHalfLifeHours.map { DoseQuantity($0, .mg).exactAmountText } ?? ""
    }

    var hasWords: Bool { isUnknown && journalQuantity != nil }
    var quantity: DoseQuantity? { isUnknown ? nil : entry.quantity }
    var readout: GooseReadout {
        if let journalQuantity, isUnknown { return journalQuantity.readout }
        return isUnknown ? GooseFormatter.amount(nil, unit: nil) : GooseFormatter.amount(typed: entry.text, unit: entry.unit)
    }
    var figure: GooseShown {
        if hasWords { return .value(readout) }
        if isUnknown { return .missing(.notRecorded) }
        return quantity == nil ? .missing(.notLogged) : .value(readout)
    }
    var unitMenuLabel: String {
        if hasWords, let unit = journalQuantity?.unit { return unit }
        return isUnknown ? "Choose a unit" : entry.unit.symbol
    }
    var missing: String? {
        if !isUnknown, quantity == nil { return "Enter an amount" }
        if halfLifeIsWrong { return "Enter the half-life" }
        return nil
    }
    var takesSite: Bool { route.map(InjectionSiteRotationAdvisor.requiresRotation) ?? false }
    var isDrawn: Bool { takesSite || route == .ivBolus }

    /// The hours typed for this dose, or nothing for the compound's own.
    var ownHalfLife: Double? { DoseAmountEntry(text: halfLife, unit: .mg).quantity?.amount }
    /// Something is typed that is no number above zero.
    var halfLifeIsWrong: Bool { !halfLife.trimmingCharacters(in: .whitespaces).isEmpty && ownHalfLife == nil }

    mutating func chooseUnit(_ unit: DoseUnit?) {
        journalQuantity = nil
        guard let unit else {
            isUnknown = true
            return
        }
        isUnknown = false
        entry.pickedUnit = unit
        // More digits than a field takes would not be the same dose any more.
        if !GooseFormatter.takesDigits(entry.text, before: "") { entry.text = "" }
    }

    func savedLines(compound: String, vials: [InventoryLot] = [], vial: InventoryLot? = nil,
                    zone: PkZone, today: PkLocalDate, loggedOffsetSec: Int?, labelZone: PkZone? = nil) -> [String] {
        guard missing == nil else { return [] }
        let selectedLot: InventoryLot? = if isDrawn, let lotId {
            vials.first { $0.id == lotId } ?? (vial?.id == lotId ? vial : nil)
        } else {
            nil
        }
        let doseZone = loggedOffsetSec.map(PkZone.fixed(offsetSec:)) ?? zone
        let draw = selectedLot.map { DoseDrawing.draw(quantity, from: $0, among: vials) }
        return GooseFormatter.savedSentence([GooseSavedDose(
            amount: readout, compound: compound, route: route, site: takesSite ? site?.rawValue : nil, draw: draw,
            vialExpired: selectedLot.map { VialRule.hasExpired($0, atSec: takenAt, zone: doseZone) } ?? false)],
            takenAt: takenAt, zone: labelZone ?? zone, today: today, loggedOffsetSec: loggedOffsetSec)
    }

    /// Writes the form over the stored dose, and names what it means to change. The core keeps every key that is not named.
    func write(over dose: inout DoseEvent) -> Set<String> {
        var keys: Set<String> = ["note", "overrideHalfLifeHours", "doseUnknown"]
        if let quantity {
            (dose.doseAmount, dose.doseUnit, dose.doseUnknown) = (quantity.amount, quantity.unit, false)
            dose.doseMg = quantity.family == .mass ? quantity.toCanonical() : 0
            if dose.journalQuantity != nil || journalQuantity == nil {
                dose.journalQuantity = nil
                keys.insert("journalQuantity")
            }
        } else if isUnknown, let journalQuantity {
            (dose.doseAmount, dose.doseMg, dose.doseUnknown) = (0, 0, true)
            dose.journalQuantity = journalQuantity
        } else {
            if !dose.doseUnknown {
                (dose.doseAmount, dose.doseMg, dose.doseUnknown) = (0, 0, true)
            }
            if dose.journalQuantity != nil {
                dose.journalQuantity = nil
                keys.insert("journalQuantity")
            }
        }
        if let route {
            dose.route = route
            keys.formUnion(["route", "injectionSite", "lotId", "presetId"])
            let isOtherSite = dose.injectionSite != (takesSite ? site : nil)
            dose.injectionSite = takesSite ? site : nil
            if isOtherSite {
                dose.injectionSiteSource = dose.injectionSite == nil ? nil : InjectionSiteProvenance.userPicked.rawValue
                keys.insert("injectionSiteSource")
            }
            let lot = isDrawn ? lotId : nil
            // Another vial brings its own preset.
            if dose.lotId != lot { (dose.lotId, dose.presetId) = (lot, lot == nil ? nil : presetId) }
        }
        if dose.takenAtEpochSec != takenAt {
            // Another time is one on this phone's clock, and the store writes which.
            (dose.takenAtEpochSec, dose.utcOffsetSeconds) = (takenAt, nil)
        }
        dose.note = note.trimmingCharacters(in: .whitespacesAndNewlines)
        dose.overrideHalfLifeHours = ownHalfLife
        return keys
    }
}

/// The steps of the ruler for one dose, from the dose itself: a button moves by about a fifth of it.
enum DoseRulerScale {
    static func step(for amount: Double) -> Double {
        guard amount.isFinite, amount > 0 else { return 1 }
        let goal = amount / 5, power = pow(10, log10(goal).rounded(.down))
        // The nearest of 1, 2.5 and 5 times a power of ten.
        return [1, 2.5, 5, 10].map { $0 * power }.min { abs(log($0 / goal)) < abs(log($1 / goal)) } ?? power
    }
}

/// Edit dose: page type 4, without the kind, the recent items and the plot. The amount and its draw, what was there before, then the rows
/// in the order of the saved sentence, each with its pane. Nothing is written before "Save changes", and closing with changes asks.
struct DoseEditSheet: View {
    private enum Pane { case route, site, vial, taken, note }

    private enum Asking {
        case close
        case large(GooseLargeAmount)
        /// The core counts too little in the vial, or its last day was over.
        case fromVial(DoseRefusal)
    }

    let dose: GooseDoseRecord
    let name: String
    let bundle: GooseSnapshotBundle
    let stored: DoseReads
    /// Every dose there is, for the sites and for what is usual.
    let history: [GooseDoseRecord]
    let now: Int64
    let source: DoseHistory.Source
    let close: () -> Void

    @Environment(GooseAppModel.self) private var model
    @Environment(GooseNoticeBoard.self) private var notices: GooseNoticeBoard?
    @State private var edit: DoseEdit
    @State private var pane: Pane?
    @State private var asking: Asking?
    @State private var typing = false
    @State private var choosesUnit = false
    @State private var figureFrame = CGRect.zero
    @State private var pickedTime = GooseTimeChoice.empty
    @State private var working = false
    @State private var problem: String?

    private let original: DoseEdit

    init(dose: GooseDoseRecord, name: String, bundle: GooseSnapshotBundle, stored: DoseReads, history: [GooseDoseRecord],
         now: Int64, source: DoseHistory.Source, close: @escaping () -> Void) {
        self.dose = dose
        self.name = name
        self.bundle = bundle
        self.stored = stored
        self.history = history
        self.now = now
        self.source = source
        self.close = close
        let original = DoseEdit(dose, note: stored.note.answer ?? "", bundle: bundle)
        self.original = original
        _edit = State(initialValue: original)
    }

    var body: some View {
        GooseCapturePage(title: "Edit dose", name: name, question: question, pane: shownPane, dismiss: { leave() }, recent: {
            HStack(spacing: GooseSpacing.s8) {
                GooseCompoundMark(mark: mark)
                GooseText(name, role: .detail)
            }
            .accessibilityElement(children: .combine)
        }, figure: {
            GooseFigure(shown: figure, size: .medium, supporting: isDrawn ? .draw(draw) : nil,
                        unitMenu: GooseAction(label: edit.unitMenuLabel) { choosesUnit = true },
                        edit: GooseAction(label: "Type the amount", enabled: !edit.isUnknown) { typing = true })
                .gooseMenuAnchor($figureFrame)
                .accessibilityIdentifier("doseDetail.edit.amount")
        }, fields: {
            if typing, !edit.isUnknown {
                GooseField(label: "Amount", text: edit.entry.text, unit: edit.entry.unit.symbol, error: edit.quantity == nil ? "Enter a number" : nil, kind: .number,
                           id: "amount.\(dose.id)") { edit.entry.text = $0 }
            }
        }, ruler: {
            VStack(alignment: .leading, spacing: GooseSpacing.s16) {
                if !edit.isUnknown { ruler }
                if let line = changeLine {
                    HStack(alignment: .top, spacing: GooseSpacing.s8) {
                        if edit.lotId != original.lotId { GooseToneDot(tone: .middle, role: .detail) }
                        GooseText(line, role: .detail)
                    }
                }
            }
        }, settings: {
            GooseListRow(title: "Route", kind: .link(GooseFormatter.route(edit.route)), inSheet: true) { pane = .route }
            if edit.takesSite {
                GooseListRow(title: "Site", kind: .link(GooseFormatter.site(edit.site?.rawValue) ?? GooseMissing.notRecorded.text), inSheet: true) { pane = .site }
            }
            if isDrawn { GooseListRow(title: "Vial", kind: .link(draw.vial), inSheet: true) { pane = .vial } }
            GooseListRow(title: "Taken", kind: .link(when), inSheet: true) {
                pickedTime = .at(edit.takenAt)
                pane = .taken
            }
            GooseListRow(title: "Note and more", detail: edit.note.isEmpty ? nil : edit.note, kind: .link(edit.note.isEmpty && edit.halfLife.isEmpty ? "None" : nil), inSheet: true) {
                pane = .note
            }
        }, footer: {
            GooseSheetFooter(lines: lines, problem: problem, buttons: [
                GooseSheetButton(action: GooseAction(label: missing ?? (edit == original ? "No changes yet" : "Save changes"),
                                                     spoken: missing == nil && edit != original ? repeatedTime.map { "Save changes, \($0)" } : nil,
                                                     enabled: missing == nil && edit != original) { save() }, kind: .main),
            ], working: working)
        })
        .overlay {
            if choosesUnit { GooseMenu(rows: units, anchor: figureFrame, select: { choose($0) }, dismiss: { choosesUnit = false }) }
        }
        .accessibilityIdentifier("sheet.editDose")
    }

    // MARK: What is drawn from what

    private var zone: PkZone { bundle.inputs.today.zone.pkZone }
    private var today: PkLocalDate { DoseDueSlots.logicalDay(nowSec: now, zone: zone) }
    private var mark: GooseMark { RecoveryBoard.mark(JournalPage.canonical(dose.compoundId), bundle) }
    private var isDrawn: Bool { edit.isDrawn }
    /// The clock where the dose was taken. Another time is on this phone's.
    private var offset: Int? { edit.takenAt == original.takenAt ? dose.utcOffsetSeconds : nil }
    private var doseZone: PkZone { offset.map(PkZone.fixed(offsetSec:)) ?? zone }
    private var labelZone: PkZone { .timeZone(bundle.timeZone) }
    private var repeatedTime: String? { GooseFormatter.repeatedDoseTime(edit.takenAt, zone: labelZone, loggedOffsetSec: offset) }
    private var when: String { GooseFormatter.doseDateTime(edit.takenAt, zone: labelZone, today: today, loggedOffsetSec: offset) }
    private var figure: GooseShown { edit.figure }

    private func lot(_ id: String?) -> InventoryLot? {
        guard let id else { return nil }
        return stored.vials.first { $0.id == id } ?? (stored.vial?.id == id ? stored.vial : nil)
    }

    private var draw: GooseDraw { DoseDrawing.draw(edit.quantity, from: isDrawn ? lot(edit.lotId) : nil, among: stored.vials) }
    private var drawBefore: GooseDraw { DoseDrawing.draw(original.quantity, from: lot(original.lotId), among: stored.vials) }

    /// What the edit does to the vial. Another vial names both draws, and the same one says how much more or less it gives.
    private var changeLine: String? {
        if edit.lotId != original.lotId, isDrawn { return GooseFormatter.drawChanged(was: drawBefore, now: draw, dose: edit.readout) }
        guard edit.quantity != original.quantity || edit.journalQuantity != original.journalQuantity else { return nil }
        let source = lot(original.lotId), unit = source.flatMap { DoseUnit(code: $0.unitLabel) }
        func taken(_ quantity: DoseQuantity?) -> Double? { quantity.flatMap { quantity in source.flatMap { PendingSyringeDraw(quantity, from: $0) } }?.holds.amount }
        let change = taken(edit.quantity).flatMap { after in taken(original.quantity).map { after - $0 } } ?? 0
        return GooseFormatter.beforeEdit(original.readout, draw: drawBefore, change: isDrawn ? change : 0, unit: unit ?? .mg)
    }

    /// Everything the button saves, in the core's order.
    private var lines: [String] {
        edit.savedLines(compound: name, vials: stored.vials, vial: stored.vial, zone: zone, today: today,
                        loggedOffsetSec: offset, labelZone: labelZone)
    }

    /// What the button waits for.
    private var missing: String? { edit.missing }

    private var ruler: some View {
        let base = original.quantity.flatMap { try? $0.convertTo(edit.entry.unit).amount } ?? bundle.compounds.spec(dose.compoundId)
            .flatMap { try? $0.defaultDose.convertTo(edit.entry.unit).amount } ?? 1
        let step = DoseRulerScale.step(for: base), unit = edit.entry.unit
        return GooseRuler(value: edit.quantity?.amount, tick: step / 5, buttonStep: step, range: step / 5...max(base * 20, step * 20), unit: unit.symbol,
                          format: { GooseFormatter.amount($0, unit: unit) }, spoken: "Amount") { edit.entry = DoseAmountEntry(DoseQuantity($0, unit)) }
    }

    // MARK: The unit

    private static let unknown = "unknown"

    private var units: [GooseMenuRow] {
        let hasWords = edit.hasWords
        let offered = bundle.compounds.offeredUnits(dose.compoundId, from: isDrawn ? lot(edit.lotId) : nil, holding: edit.entry.unit)
        return offered.map { unit in
            var other = edit.entry
            other.pickedUnit = unit
            let clears = (other.quantity == nil && edit.quantity != nil) || hasWords
            return GooseMenuRow(id: unit.rawValue, title: unit.symbol, detail: clears ? "Clears the amount" : nil,
                                trailing: clears || other.quantity == nil ? nil : GooseFormatter.amount(typed: other.text, unit: unit).text,
                                chosen: !edit.isUnknown && unit == edit.entry.unit)
        } + [GooseMenuRow(id: Self.unknown, title: GooseFormatter.amountNotRecorded, detail: "Saves the dose with no number", chosen: edit.isUnknown && !hasWords)]
    }

    private func choose(_ id: String) {
        edit.chooseUnit(DoseUnit(rawValue: id))
        if edit.isUnknown { typing = false }
    }

    // MARK: Panes

    private var shownPane: GooseCapturePane? {
        guard let pane else { return nil }
        let line = GooseFormatter.forDose(edit.readout, compound: name), back = { self.pane = nil }
        switch pane {
        case .route:
            return GooseCapturePane(title: "Route", line: line, mark: mark, back: back, content: {}, sections: [GooseSection {
                ForEach(Route.allCases, id: \.self) { route in
                    GooseListRow(title: GooseFormatter.route(route), kind: .pick(chosen: route == edit.route), inSheet: true) {
                        edit.route = route
                        back()
                    }
                }
            }])
        case .site:
            let siteRoute = edit.route ?? .subcutaneous
            return GooseCapturePane(title: "Site", line: line, mark: mark, back: back, content: {}, sections: [GooseSection {
                ForEach(DoseSites.all(history.filter { $0.id != dose.id }, route: siteRoute, at: edit.takenAt, zone: zone, today: today)) { site in
                    GooseListRow(title: site.name, detail: site.detail, kind: .pick(chosen: site.id == edit.site), inSheet: true) {
                        edit.site = site.id
                        back()
                    }
                }
                GooseListRow(title: GooseMissing.notRecorded.text, kind: .pick(chosen: edit.site == nil), inSheet: true) {
                    edit.site = nil
                    back()
                }
            }])
        case .vial:
            return GooseCapturePane(title: "Vial", line: line, mark: mark, back: back, content: {}, sections: [GooseSection {
                ForEach(vials, id: \.id) { lot in
                    let draw = DoseDrawing.draw(edit.quantity, from: lot, among: stored.vials)
                    GooseListRow(title: draw.vial, detail: draw.detail, note: mixed(lot), kind: .pick(chosen: lot.id == edit.lotId), inSheet: true) {
                        (edit.lotId, edit.presetId) = (lot.id, lot.presetId)
                        back()
                    }
                }
                GooseListRow(title: "No vial", detail: "No draw is shown and no vial goes down", kind: .pick(chosen: edit.lotId == nil), inSheet: true) {
                    (edit.lotId, edit.presetId) = (nil, nil)
                    back()
                }
            }])
        case .taken:
            let zone = self.zone
            var moment: Int64?
            if case .at(let picked) = pickedTime { moment = picked }
            return GooseCapturePane(title: "Taken", line: line, mark: mark, back: back, content: {
                GooseTimePicker(choice: .at(edit.takenAt), day: today, today: today, zone: zone, now: now,
                                listedUnder: { DoseDueSlots.logicalDay(nowSec: $0, zone: zone) }, offersNow: false,
                                formatMoment: { GooseFormatter.doseDateTime($0, zone: labelZone, today: today,
                                                                            loggedOffsetSec: $0 == original.takenAt ? dose.utcOffsetSeconds : nil) }) { pickedTime = $0 }
            }, footer: {
                GooseSheetFooter(lines: [], buttons: [GooseSheetButton(action: GooseAction(
                    label: moment.map { GooseFormatter.useDoseTimeButton($0, zone: labelZone, today: today,
                                                                        loggedOffsetSec: $0 == original.takenAt ? dose.utcOffsetSeconds : nil) } ?? "Choose a time", enabled: moment != nil) {
                        if let moment { edit.takenAt = moment }
                        back()
                    }, kind: .main)])
            })
        case .note:
            return GooseCapturePane(title: "Note and more", line: line, mark: mark, back: back, content: {
                VStack(alignment: .leading, spacing: GooseSpacing.s16) {
                    GooseField(label: "Note", text: edit.note, kind: .sentence, id: "note.\(dose.id)") { edit.note = $0 }
                        .accessibilityIdentifier("doseDetail.edit.note")
                    GooseField(label: "Half-life for this dose", text: edit.halfLife, unit: "h", error: edit.halfLifeIsWrong ? "Enter a number" : nil, kind: .number,
                               id: "halfLife.\(dose.id)") { edit.halfLife = $0 }
                        .accessibilityIdentifier("doseDetail.edit.override")
                    GooseText("Leave it empty to use the half-life of the compound.", role: .detail)
                }
            })
        }
    }

    /// The vials that can give this dose at its time, those that are open first, and the one it is saved with.
    private var vials: [InventoryLot] {
        guard let editRoute = edit.route,
              let quantity = edit.quantity ?? original.quantity ?? bundle.compounds.spec(dose.compoundId)?.defaultDose else { return [] }
        let usable = DoseDueSlots.usableLots(compoundId: dose.compoundId, quantity: quantity, route: editRoute, lots: stored.vials, presets: stored.presets,
                                             atSec: edit.takenAt, zone: doseZone).compactMap { lot($0.lotId) }
        guard let own = lot(original.lotId), !usable.contains(where: { $0.id == own.id }) else { return usable }
        return [own] + usable
    }

    private func mixed(_ lot: InventoryLot) -> String? {
        func day(_ moment: Int64) -> PkLocalDate { DoseDueSlots.logicalDay(nowSec: moment, zone: zone) }
        if !lot.isActiveDraw, let closed = lot.closedAtEpochSec { return GooseFormatter.closedOn(day(closed), today: today) }
        return lot.reconstitutedAtEpochSec.map { GooseFormatter.vialListed(name, mixed: day($0), today: today) }
    }

    // MARK: Questions

    private func leave() {
        guard !working else { return }
        if edit == original { close() } else { asking = .close }
    }

    private var question: GooseSheetQuestion? {
        switch asking {
        case nil: return nil
        case .close:
            return GooseSheetQuestion(title: "Close without saving?", sentences: [GooseFormatter.discardEdit(original.readout, vial: lot(original.lotId).map(\.label))], buttons: [
                GooseSheetButton(action: GooseAction(label: "Discard changes") { close() }, kind: .destructive),
                GooseSheetButton(action: GooseAction(label: "Keep editing") { asking = nil }, kind: .main),
            ])
        case .large(let large):
            func draw(_ quantity: DoseQuantity) -> String? { isDrawn ? DoseDrawing.draw(quantity, from: lot(edit.lotId), among: stored.vials).short : nil }
            return GooseSheetQuestion(title: large.title, sentences: ["Nothing is saved yet."], compare: [
                GooseSheetCompare(label: "Usual", shown: .value(GooseLargeAmount.readout(large.large.usual)), line: draw(large.large.usual)),
                GooseSheetCompare(label: "Typed", shown: .value(GooseLargeAmount.readout(large.typed)), line: draw(large.typed)),
            ], saved: lines, buttons: [
                GooseSheetButton(action: GooseAction(label: GooseFormatter.saveStrengthButton(edit.readout)) { save(confirmed: true) }, kind: .secondary),
                GooseSheetButton(action: GooseAction(label: GooseLargeAmountQuestion.change) { asking = nil }, kind: .main),
            ])
        case .fromVial(let refusal):
            let vial = draw.vial
            let day = refusal.lotDayIso.flatMap(PkLocalDate.init(iso:))
            return GooseSheetQuestion(title: refusal.reason == .expiredLot ? GooseFormatter.hasExpired(vial) : GooseFormatter.tooLittleLeft(vial),
                                      sentences: [refusal.reason == .expiredLot ? day.map { "\(GooseFormatter.lastDay($0, today: today))." } : nil, "Nothing is saved yet."].compactMap { $0 },
                                      saved: lines, buttons: [
                GooseSheetButton(action: GooseAction(label: GooseFormatter.tookFromButton(vial)) { save(confirmed: true, takenFromVial: true) }, kind: .secondary),
                GooseSheetButton(action: GooseAction(label: "Choose another vial") {
                    asking = nil
                    pane = .vial
                }, kind: .main),
            ])
        }
    }

    // MARK: Save

    private func save(confirmed: Bool = false, takenFromVial: Bool = false) {
        let source = self.source, model = self.model
        guard !working, missing == nil, source == DoseHistory.Source(model) else { return }
        asking = nil
        problem = nil
        if !confirmed, let quantity = edit.quantity, quantity != original.quantity {
            // An amount in mL is compared by what it holds.
            let vial = isDrawn ? lot(edit.lotId) : nil, mass = quantity.family == .volume ? vial.flatMap { PendingSyringeDraw(quantity, from: $0) }?.holds : nil
            if let large = GooseLargeAmount.weigh(quantity, of: dose.compoundId, name: name, history: history, compounds: bundle.compounds, mass: mass,
                                                  strength: vial?.strength, except: dose.id) {
                asking = .large(large)
                return
            }
        }
        let edit = self.edit, savedTime = repeatedTime, refusal = Refused(), notices = self.notices
        guard let write = model.journal.editDose(id: dose.id, takenFromVial: takenFromVial, source: bundle.mode, refused: { refusal.reason = $0 }, { edit.write(over: &$0) })
        else { return }
        working = true
        Task {
            defer { working = false }
            let result = await write.value
            guard source == DoseHistory.Source(model) else { return }
            guard result == .saved else {
                if let reason = refusal.reason, reason.asksIfTaken, !takenFromVial {
                    asking = .fromVial(reason)
                } else if case .failed(let message) = result {
                    problem = message
                }
                return
            }
            await model.settle()
            guard source == DoseHistory.Source(model) else { return }
            let saved = GooseFormatter.dose(edit.readout, compound: name) + (savedTime.map { " at " + $0 } ?? "")
            // The newest change of a dose in the core's list is this one.
            let operation = try? await model.undoable().first { $0.kind == "dose.changed" }
            let vial = await DoseNotices.vial(edit.lotId ?? original.lotId, in: model).map { GooseFormatter.vialHasLeft($0.name, left: $0.left, unit: $0.unit) }
            guard source == DoseHistory.Source(model) else { return }
            let undo: GooseNoticeBoard.Undo? = operation.map { operation in { await DoseNotices.undo(operation.id, in: model, board: notices, source: source) } }
            notices?.show(id: operation?.id ?? UUID().uuidString, title: GooseFormatter.savedNotice(saved), detail: undo == nil ? vial : GooseFormatter.withUndo([vial].compactMap { $0 }),
                          undo: undo)
            close()
        }
    }

    /// The core's reason, handed back while the write runs.
    @MainActor private final class Refused { var reason: DoseRefusal? }
}

/// The places an injection can go, as a pane lists them: all twelve, every time. The Log sheet can ask for the same list.
enum DoseSites {
    struct Site: Identifiable {
        let id: InjectionSite
        let name: String
        let detail: String
    }

    private static let recentDays: Int64 = 7

    /// The one the core suggests on top, then the ones that rested longest, then those of the last 7 days. Every compound's injections count.
    static func all(_ doses: [GooseDoseRecord], route: Route, at moment: Int64, zone: PkZone, today: PkLocalDate) -> [Site] {
        let taken = doses.filter { $0.takenAtEpochSec <= moment }
        let uses = SiteUse.of(taken, zone: zone), day = DoseDueSlots.logicalDay(nowSec: moment, zone: zone)
        let next = InjectionSiteRotationAdvisor.recommendNextSite(route: route, uses: uses, nowEpochSec: moment)?.recommendedSite
        var last: [InjectionSite: PkLocalDate] = [:]
        for use in uses {
            guard let site = use.site else { continue }
            let on = DoseDueSlots.logicalDay(nowSec: use.takenAtSec, zone: use.zone)
            last[site] = max(last[site] ?? on, on)
        }
        func order(_ site: InjectionSite) -> Int64 { site == next ? Int64.min : last[site]?.epochDay ?? Int64.min + 1 }
        return InjectionSite.allCases.filter(\.isParenteral).enumerated().sorted { (order($0.element), $0.offset) < (order($1.element), $1.offset) }.map { _, site in
            let on = last[site]
            let used = on.flatMap { day.epochDay - $0.epochDay <= 90 ? GooseFormatter.siteUsed($0, today: today) : nil }
            let isRecent = on.map { day.epochDay - $0.epochDay < recentDays } ?? false
            return Site(id: site, name: GooseFormatter.site(site.rawValue) ?? GooseMissing.notRecorded.text,
                        detail: site == next && !isRecent ? "Suggested" : used ?? "Not used in 90 days")
        }
    }
}

// MARK: - How it felt

/// The notes about a dose that were made after it, each with its own time, and a new one. A note is about how it felt: it changes nothing
/// of the dose.
struct DoseFeltSheet: View {
    let dose: GooseDoseRecord
    let name: String
    let zone: PkZone
    let today: PkLocalDate
    let source: DoseHistory.Source
    let close: () -> Void

    @Environment(GooseAppModel.self) private var model
    @State private var notes = RecoveryRead<[DoseSessionNote]>.loading
    @State private var mood: DoseNoteMood?
    @State private var strength: Int?
    @State private var text = ""
    @State private var asksToClose = false
    @State private var working = false
    @State private var problem: String?
    /// Kept until the note is saved, so a tap that arrives twice is one note.
    @State private var noteId = "note:\(UUID().uuidString.lowercased())"

    private var isEmpty: Bool { mood == nil && strength == nil && text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }

    var body: some View {
        GooseCapturePage(title: "How it felt", question: asksToClose ? GooseSheetQuestion(title: "Close without saving?", sentences: ["The note is not saved yet."], buttons: [
            GooseSheetButton(action: GooseAction(label: "Discard note") { close() }, kind: .destructive),
            GooseSheetButton(action: GooseAction(label: "Keep editing") { asksToClose = false }, kind: .main),
        ]) : nil, dismiss: { if isEmpty { close() } else if !working { asksToClose = true } }, stack: stored, recent: {
            GooseText(GooseFormatter.forDose(JournalPage.amount(dose), compound: name), role: .detail)
        }, fields: {
            GooseField(label: "Note", text: text, kind: .sentence, id: noteId) { text = $0 }
                .accessibilityIdentifier("doseDetail.felt.text")
        }, settings: {
            GooseListRow(title: "Strength", detail: "From 1 to 5", kind: .count(strength, lowest: 1, step: 1, unit: nil) { strength = min(5, max(1, $0)) }, inSheet: true)
            ForEach(DoseNoteMood.allCases, id: \.self) { one in
                GooseListRow(title: one.label, kind: .pick(chosen: mood == one), inSheet: true) { mood = mood == one ? nil : one }
            }
        }, footer: {
            GooseSheetFooter(lines: [], problem: problem, buttons: [
                GooseSheetButton(action: GooseAction(label: isEmpty ? "Enter a note" : "Save note", enabled: !isEmpty) { save() }, kind: .main),
            ], working: working)
        })
        .task { await read() }
        .accessibilityIdentifier("sheet.doseFelt")
    }

    private var stored: [GooseSection] {
        if notes.hasFailed { return [GooseSection("Notes") { GooseListRow(title: "Notes", kind: .reading(.missing(.notLoaded)), inSheet: true) }] }
        guard let all = notes.answer, !all.isEmpty else { return [] }
        return [GooseSection("Notes", count: all.count) {
            ForEach(all, id: \.id) { note in
                GooseListRow(title: GooseFormatter.dateTime(note.recordedAtEpochSec, zone: zone, today: today), detail: note.mood?.label, note: note.text.isEmpty ? nil : note.text,
                             kind: .fact(note.intensity.map(GooseFormatter.feltStrength) ?? ""), inSheet: true)
            }
        }]
    }

    private func read() async {
        guard source == DoseHistory.Source(model) else { return }
        let id = dose.id
        let next: RecoveryRead<[DoseSessionNote]>
        if model.isFixtureLaunch { next = .done([]) } else {
            do { next = .done(try await model.readJournal { try await $0.getDoseNotes(id) }) } catch { next = .notLoaded }
        }
        if !Task.isCancelled, source == DoseHistory.Source(model) { notes = next }
    }

    private func save() {
        guard !isEmpty, !working, source == DoseHistory.Source(model) else { return }
        let id = noteId, doseId = dose.id, mood = self.mood, strength = self.strength, text = self.text.trimmingCharacters(in: .whitespacesAndNewlines)
        // The moment of the tap.
        let at = model.sessionSnapshot().epochSeconds
        guard let write = model.write(source: model.mode, failure: "The note was not saved", { store, _ in
            try await store.withJournal(.liveJournal) { journal, _ in
                try await journal.insertDoseNote(try DoseSessionNote(id: id, doseId: doseId, recordedAtEpochSec: at, mood: mood, intensity: strength, text: text))
            }
            return nil
        }) else { return }
        working = true
        problem = nil
        Task {
            let result = await write.value
            working = false
            guard source == DoseHistory.Source(model) else { return }
            if case .failed(let message) = result { problem = message } else { close() }
        }
    }
}
