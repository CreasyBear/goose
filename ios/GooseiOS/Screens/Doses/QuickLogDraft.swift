import Foundation
import GooseAppState
import GooseBiohack
import GooseCore

/// Why the sheet cannot save, in the words it shows.
struct QuickLogRefusal: Error, Equatable {
    let message: String
    /// The core's refusal, when it is about a vial: the Vial pane says it with the way forward.
    private(set) var vial: DoseRefusal?
    /// All that stands against the save is "Was it taken from this vial?", and a yes would save it.
    private(set) var asksIfTaken = false
    /// The dose of the save it is about.
    var requestId: String?

    init(_ message: String) { self.message = message }
    /// Goose counts too little in one vial for all the doses of a stack that name it.
    init(_ message: String, short: DoseRefusal, requestId: String) {
        (self.message, vial, asksIfTaken, self.requestId) = (message, short, short.asksIfTaken, requestId)
    }

    static func == (one: QuickLogRefusal, other: QuickLogRefusal) -> Bool { one.message == other.message }

    /// `listed` are the vials the sheet shows. A preview reads no journal, so a vial it was not given has no name in the
    /// refusal: the name the form shows for it is the one to say.
    init(_ blocked: PendingDoseBlockedError, vials: [InventoryLot] = [], listed: [InventoryLotStatus] = []) {
        message = blocked.refusals.first.map { refusal -> String in
            var named = refusal
            if named.lotLabel == nil, let id = named.lotId { named.lotLabel = listed.first { $0.id == id }?.label }
            return named.words(among: vials)
        } ?? "Complete the dose details"
        vial = blocked.refusals.first.flatMap { $0.lotId == nil ? nil : $0 }
        asksIfTaken = !blocked.refusals.isEmpty && blocked.asksIfTaken
    }

    /// The same with the compound's name in front, for one dose of several.
    func naming(_ compound: String) -> QuickLogRefusal {
        var named = QuickLogRefusal("\(compound): \(message)")
        (named.vial, named.asksIfTaken, named.requestId) = (vial, asksIfTaken, requestId)
        return named
    }

    /// A vial whose last day is over gives no dose that is taken now: it was not taken from it yet.
    var withoutQuestion: QuickLogRefusal {
        var plain = self
        plain.asksIfTaken = false
        return plain
    }
}

/// Everything one tap on Save stores, built from one reading of the clock.
struct QuickLogSave: Equatable {
    let commits: [PendingDoseCommit]
    /// The picked time, or nil for now.
    let past: GoosePastInstant?
    let isStack: Bool
    /// The name to save the stack under as a new recipe, or nil when it is not to become one.
    let recipeName: String?
    /// The doses in it far above the usual, to be asked about before it is saved.
    let large: [GooseLargeAmount]
}

/// What the sheet's one Save button offers.
enum QuickLogOffer: Equatable {
    case dose(PendingDoseCommit)
    /// The staged doses, and the one being set with them.
    case stack([PendingDoseCommit])
    /// Why nothing can be saved, in the words of the button while it is off.
    case blocked(String)
    /// A dose of the stack was already taken from a vial that Goose counts as empty or expired, or it was not. The page asks.
    case asksIfTaken(QuickLogRefusal)
}

/// When the doses of the sheet were taken.
enum QuickLogTime: Equatable, Codable {
    /// The moment of the tap that saves.
    case now
    /// A moment the user set.
    case at(Int64)
    /// Nobody set one yet. On a past day there is no "now".
    case unset
}

/// A scheduled dose that was not taken, with what logging it late must store: the slot it fills and the scheduled route.
struct GooseMissedSlot: Equatable {
    let slot: GooseDueCheckIn
    let route: Route?
    let formulation: Formulation?
    let programId: String?

    var ref: PendingDoseSlotRef {
        PendingDoseSlotRef(scheduleId: slot.scheduleId, slotKey: slot.slotKey, programId: programId ?? "", scheduleStepIndex: slot.stepIndex)
    }
    var quantity: DoseQuantity { DoseQuantity(slot.doseAmount, slot.doseUnit) }

    /// The slots `day` still has open by `nowSec`, earliest first. One put off in the widget is still open; a skipped one is not.
    static func due(on day: PkLocalDate, in bundle: GooseSnapshotBundle, nowSec: Int64) -> [GooseMissedSlot] {
        missed(on: day, in: bundle, nowSec: nowSec, requireSingle: false)
    }

    private static func missed(on day: PkLocalDate, in bundle: GooseSnapshotBundle, nowSec: Int64,
                               requireSingle: Bool) -> [GooseMissedSlot] {
        let schedules = bundle.inputs.today.schedules
        guard !schedules.isEmpty else { return [] }
        return GooseScheduleSlots.missed(day: day, zone: bundle.inputs.today.zone.pkZone, schedules: schedules,
                                         doses: JournalPage.allDoses(bundle), through: nowSec,
                                         skipped: bundle.inputs.dismissedSlotKeys, requireSingle: requireSingle)
            .compactMap { slot -> GooseMissedSlot? in
                guard let schedule = schedules.first(where: { $0.id == slot.scheduleId }) else { return nil }
                let step = schedule.steps.first { $0.stepIndex == slot.stepIndex }
                return GooseMissedSlot(slot: slot, route: step?.route ?? schedule.route,
                                       formulation: step?.formulation ?? schedule.formulation, programId: schedule.programId)
            }
    }

    /// The one slot `day` still has open by `nowSec`, or nil when it has none or several: which of several was missed is
    /// the user's to say, never a guess (DOSES-073).
    static func only(on day: PkLocalDate, in bundle: GooseSnapshotBundle, nowSec: Int64) -> GooseMissedSlot? {
        missed(on: day, in: bundle, nowSec: nowSec, requireSingle: true).first
    }

}

/// The store-bound write authorisation pinned when a capture sheet opens: the active session, the concrete store
/// coordinator identity (`storesId`), and the sample-switch generation (`modeGeneration`). Any change to session, store
/// identity, or generation — including a round-trip switch back — invalidates the context permanently.
struct GooseCaptureWriteContext: Equatable, Sendable {
    let session: GooseDataMode
    let storesId: UUID
    let generation: UInt64

    @MainActor
    static func bind(target: GooseEntryTarget, model: GooseAppModel) -> GooseCaptureWriteContext? {
        guard !model.isFixtureLaunch,
              !model.isSwitchingSample,
              let bundle = model.presentBundle,
              let storesId = bundle.storesId,
              storesId == model.store.id else { return nil }
        let matchesSession: Bool = switch model.mode {
        case .live:
            target.source == .live && bundle.mode == .live
        case .demo:
            target.source == .demo || (target.source == .live && bundle.mode == .live)
        }
        guard matchesSession else { return nil }
        return GooseCaptureWriteContext(session: model.mode, storesId: storesId, generation: model.sources.modeGeneration)
    }

    @MainActor
    func currentBundle(in model: GooseAppModel) -> GooseSnapshotBundle? {
        guard !model.isFixtureLaunch,
              !model.isSwitchingSample,
              model.mode == session,
              model.sources.modeGeneration == generation,
              model.store.id == storesId,
              let bundle = model.presentBundle,
              bundle.storesId == storesId else { return nil }
        return bundle
    }
}

/// Monotonic per-sheet write gate: binds once to the active `(session, storesId, generation)` on open and transitions
/// irreversibly to `.rejected` if the context is missing, fixture-backed, switching, or invalidated by a later switch.
@MainActor
final class GooseCaptureWriteGate {
    private enum Standing {
        case unbound
        case bound(GooseCaptureWriteContext)
        case rejected
    }

    private var standing: Standing = .unbound
    private var pinnedSession: GooseDataMode?

    func context(for target: GooseEntryTarget, in model: GooseAppModel) -> GooseCaptureWriteContext? {
        switch standing {
        case .unbound:
            if let context = GooseCaptureWriteContext.bind(target: target, model: model) {
                pinnedSession = context.session
                standing = .bound(context)
                return context
            }
            standing = .rejected
            return nil
        case .bound(let context):
            guard context.currentBundle(in: model) != nil else {
                standing = .rejected
                return nil
            }
            return context
        case .rejected:
            return nil
        }
    }

    func originalSession(for target: GooseEntryTarget, in model: GooseAppModel) -> GooseDataMode {
        _ = context(for: target, in: model)
        return pinnedSession ?? target.source
    }

    func currentBundle(for target: GooseEntryTarget, in model: GooseAppModel) -> GooseSnapshotBundle? {
        context(for: target, in: model)?.currentBundle(in: model)
    }
}

/// What the core is asked with about a due slot: the schedules, the doses the page holds and the skipped slots. A dose typed
/// by hand is given no slot; the core counts it for the slot it is (`DoseDueSlots.standing`).
struct GooseSlotContext {
    /// How far back a dose logged by hand looks for its slot. The page holds every dose of at least this long, so a slot that
    /// was taken is never seen as open.
    private static let matchDays = 45

    let bundle: GooseSnapshotBundle

    init(_ bundle: GooseSnapshotBundle) { self.bundle = bundle }

    /// Nothing when `bundle` is of another source than the entry.
    init?(_ bundle: GooseSnapshotBundle?, of source: GooseDataMode) {
        guard let bundle, bundle.mode == source else { return nil }
        self.bundle = bundle
    }

    /// Store-bound slot context for an open capture sheet: requires the original session, `storesId`, and generation to remain current.
    @MainActor
    init?(for target: GooseEntryTarget, in model: GooseAppModel, gate: GooseCaptureWriteGate) {
        guard let bundle = gate.currentBundle(for: target, in: model) else { return nil }
        self.bundle = bundle
    }

    var doses: [DoseDueSlots.DoseEvidence] { JournalPage.allDoses(bundle).map { DoseDueSlots.DoseEvidence($0) } }

    /// The core's answer to whether `slotKey` has its dose.
    func standing(of slotKey: String, takenAtSec: Int64) -> SlotStanding {
        DoseDueSlots.standing(of: slotKey, takenAtSec: takenAtSec, zone: bundle.inputs.today.zone.pkZone,
                              schedules: bundle.inputs.today.schedules.compactMap { try? $0.schedule() }, doses: doses,
                              skippedSlotKeys: bundle.inputs.dismissedSlotKeys)
    }

    /// The core's answer to which due doses `typed` would fill if they were saved now, each with the place of the dose that fills it.
    func filled(by typed: [DoseDueSlots.DoseEvidence], takenAtSec: Int64, nowSec: Int64) -> [(slot: DoseDueSlots.Slot, typed: Int?)] {
        guard takenAtSec > nowSec - Int64(Self.matchDays) * 86_400 else { return [] }
        return DoseDueSlots.filled(by: typed, takenAtSec: takenAtSec, nowSec: nowSec, zone: bundle.inputs.today.zone.pkZone,
                                   schedules: bundle.inputs.today.schedules.compactMap { try? $0.schedule() }, doses: doses,
                                   skippedSlotKeys: bundle.inputs.dismissedSlotKeys)
    }
}

/// A line above the save button about what the button's own words leave out.
struct QuickLogNote: Equatable {
    let text: String
    /// The save holds one compound more than once.
    var isRepeat = false
}

/// Everything the Log dose sheet holds until it is saved. One value, so a switch to Food and back keeps it, and so the
/// button, the preview and the save all read the same entry at the time they are asked.
struct QuickLogDraft: Equatable, Codable {
    /// A dose of the stack. One that was taken out keeps its place until the sheet closes, so it can be put back there.
    struct Row: Equatable, Codable, Identifiable {
        var dose: GooseQuickDoseDraft
        var isRemoved = false

        var id: String { dose.requestId }
    }

    var dose = GooseQuickDoseDraft()
    private(set) var rows: [Row] = []
    /// The doses that will be saved with the one being set.
    var staged: [GooseQuickDoseDraft] { rows.filter { !$0.isRemoved }.map(\.dose) }
    var stackName = ""
    /// The name of the saved recipe the stack came from: saving under that name logs it and never makes another recipe.
    private(set) var loadedRecipeName: String?
    /// The recipe the sheet was opened with, once loaded, so coming back from Food does not load it again.
    var openedRecipeId: String?
    var time: QuickLogTime
    /// When the missed dose it opened with was due, to say so beside a time that nobody set yet.
    private(set) var wasDue: Int64?

    init(target: GooseEntryTarget, now _: Date, lot: InventoryLotStatus? = nil, missed: GooseMissedSlot? = nil) {
        time = target.pastDay == nil ? .now : .unset
        if let lot {
            dose.pickCompound(lot.compoundId)
            dose.pickVial(lot.id)
        }
        if let missed {
            dose.pickCompound(missed.slot.compoundId)
            dose.entry = DoseAmountEntry(DoseQuantity(missed.slot.doseAmount, missed.slot.doseUnit))
            if let route = missed.route { dose.route = route }
            if let formulation = missed.formulation { dose.formulation = formulation }
            dose.slot = missed.ref
            wasDue = missed.slot.scheduledEpochSec
        }
    }

    /// Nothing in it that closing the app would lose.
    var isEmpty: Bool {
        staged.isEmpty && dose.isBlank && dose.note.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    }

    /// Whether the user changed anything since it was `opened`. A vial that Goose offered is not theirs.
    func isChanged(since opened: QuickLogDraft) -> Bool {
        func typed(_ draft: QuickLogDraft) -> QuickLogDraft {
            var draft = draft
            draft.dose.dropOfferedVial()
            draft.dose.ownName = nil
            draft.openedRecipeId = nil
            return draft
        }
        return !isEmpty && typed(self) != typed(opened)
    }

    /// Gives the owner's own compounds their names, so none is shown, stored or refused by its id. The first time, a dose
    /// with no amount yet also takes its compound's unit: the catalogue could not give it.
    mutating func nameOwnCompounds(_ resolver: GooseCompoundResolver) {
        let spec = resolver.spec(dose.compoundId)
        if let spec, dose.ownName == nil, dose.amountText.isEmpty, dose.asksUnit != true, PkCompoundCatalog.findByIdOrAlias(dose.compoundId) == nil {
            dose.entry = DoseAmountEntry(unit: spec.defaultDose.unit)
        }
        // A recipe can name a compound the resolver has no spec for: the name it came with stays.
        dose.ownName = spec?.name ?? dose.ownName
        for i in rows.indices { rows[i].dose.ownName = resolver.spec(rows[i].dose.compoundId)?.name ?? rows[i].dose.ownName }
    }

    /// Picks and names the only usable vial of every dose the owner has not chosen one for, by the core's one rule.
    mutating func offerVials(lots: [InventoryLot], presets: [PkPreset], atSec: Int64) {
        dose.offerVial(lots: lots, presets: presets, atSec: atSec)
        for i in rows.indices { rows[i].dose.offerVial(lots: lots, presets: presets, atSec: atSec) }
    }

    /// The user's yes to "Was it taken from this vial?", for the doses of the stack that name `lotId`.
    mutating func confirmTaken(from lotId: String) {
        if dose.selectedLotId == lotId { dose.takenFromVial = true }
        for i in rows.indices where rows[i].dose.selectedLotId == lotId { rows[i].dose.takenFromVial = true }
    }

    // MARK: The staged stack

    mutating func stageDose() {
        guard dose.isFilled else { return }
        rows.append(Row(dose: dose))
        dose = GooseQuickDoseDraft()
    }

    /// Adds a recipe's doses to whatever is staged. The recipe names the stack only when the stack is nothing else.
    mutating func stage(_ doses: [GooseQuickDoseDraft], recipe name: String) {
        guard !doses.isEmpty else { return }
        if staged.isEmpty {
            stackName = name
            loadedRecipeName = name
        }
        rows += doses.map { Row(dose: $0) }
    }

    mutating func removeStaged(_ requestId: String) {
        guard let place = rows.firstIndex(where: { $0.id == requestId }) else { return }
        rows[place].isRemoved = true
        clearNameIfEmpty()
    }

    /// Takes the dose being set out of the stack. It keeps a row like any other, and the next one starts from nothing.
    mutating func removeDose() {
        rows.append(Row(dose: dose, isRemoved: true))
        dose = GooseQuickDoseDraft()
    }

    /// Puts a dose of the stack on the form again, because it still waits for its vial and only the form has that pane. What was on the
    /// form goes in the stack.
    mutating func setAgain(_ requestId: String) {
        guard dose.isBlank || dose.isFilled, let waiting = rows.first(where: { $0.id == requestId && !$0.isRemoved }) else { return }
        stageDose()
        rows.removeAll { $0.id == requestId }
        dose = waiting.dose
    }

    mutating func putBack(_ requestId: String) {
        guard let place = rows.firstIndex(where: { $0.id == requestId }) else { return }
        rows[place].isRemoved = false
    }

    private mutating func clearNameIfEmpty() {
        guard staged.isEmpty else { return }
        stackName = ""
        loadedRecipeName = nil
    }

    /// The name this save should store a new recipe under: one the user typed, never the name of the recipe it came from.
    var newRecipeName: String? {
        let name = stackName.trimmingCharacters(in: .whitespacesAndNewlines)
        return staged.isEmpty || name.isEmpty || name == loadedRecipeName ? nil : name
    }

    /// The doses one tap on Save stores. One that was begun is among them, so it is never dropped without a word.
    var saving: [GooseQuickDoseDraft] { staged.isEmpty || !dose.isBlank ? staged + [dose] : staged }

    // MARK: The due slots

    /// What the save does that its lines do not say: a compound that is in it more than once, with the amounts and their
    /// sum, then each due dose the core counts one of these as, and each one of the same compound that stays due.
    func notes(context: GooseSlotContext?, takenSec: Int64, nowSec: Int64, zone: TimeZone) -> [QuickLogNote] {
        let doses = saving.filter(\.isFilled)
        var ids: [String] = []
        for dose in doses where !ids.contains(dose.compoundId) { ids.append(dose.compoundId) }
        let repeats = ids.compactMap { id -> QuickLogNote? in
            let same = doses.filter { $0.compoundId == id }
            return same.count > 1 ? QuickLogNote(text: Self.repeatWords(same), isRepeat: true) : nil
        }
        guard let context else { return repeats }
        let slots = context.filled(by: doses.map { $0.evidence(takenAt: takenSec) }, takenAtSec: takenSec, nowSec: nowSec)
        return repeats + slots.map { slot, filledBy in
            let due = slot.step.doseQuantity, key = DoseDueSlots.canonicalCompoundId(slot.schedule.compoundId)
            let name = doses.first { DoseDueSlots.canonicalCompoundId($0.compoundId).caseInsensitiveCompare(key) == .orderedSame }?.compoundName
            return QuickLogNote(text: GooseFormatter.fillsDue(
                GooseFormatter.amount(due.amount, unit: due.unit), compound: name ?? GooseAppModel.compoundName(slot.schedule.compoundId), due: slot.atSec,
                taken: filledBy != nil, zone: .timeZone(zone), today: PkLocalDate(epochSec: takenSec, zone: .timeZone(zone))))
        }
    }

    /// Amounts that do not add up, such as mg and mL, have no sum.
    private static func repeatWords(_ doses: [GooseQuickDoseDraft]) -> String {
        let known = doses.compactMap { $0.doseUnknown ? nil : $0.entry.quantity }
        var total: DoseQuantity?
        if known.count == doses.count { total = try? known.dropFirst().reduce(known[0], { try $0.plus($1) }) }
        return GooseFormatter.compoundRepeated(doses[0].compoundName, amounts: doses.map(\.readout),
                                               total: total.map { GooseFormatter.amount($0.amount, unit: $0.unit) })
    }

    // MARK: The save

    /// One dose as a save at `now` would store it, or the core's reason it would not. `lots` and `presets` are the store's own,
    /// closed vials included: the core says which can give the dose (`VialRule`). `compounds` has the wearer's own, so the core
    /// can check their unit. With `context`, a dose that names a due slot is refused when the slot has its dose by now.
    func commit(for item: GooseQuickDoseDraft, target: GooseEntryTarget, lots: [InventoryLot], presets: [PkPreset]? = nil,
                listed: [InventoryLotStatus] = [], compounds: GooseCompoundResolver = GooseCompoundResolver(), context: GooseSlotContext? = nil,
                now: Date) -> Result<PendingDoseCommit, QuickLogRefusal> {
        func refuse(_ blocked: PendingDoseBlockedError) -> Result<PendingDoseCommit, QuickLogRefusal> {
            var refusal = QuickLogRefusal(blocked, vials: lots, listed: listed)
            refusal.requestId = item.requestId
            return .failure(time == .now && refusal.vial?.reason == .expiredLot ? refusal.withoutQuestion : refusal)
        }
        guard !item.compoundId.isEmpty else { return refuse(PendingDoseBlockedError([.noCompound])) }
        guard item.compoundIsGone != true else { return .failure(QuickLogRefusal(GooseFormatter.compoundGone())) }
        // In the order of the line above the button, so that it names the first thing that is missing.
        guard item.doseUnknown || item.amount != nil else { return refuse(PendingDoseBlockedError([.noAmount])) }
        if item.asksUnit == true, !item.doseUnknown { return .failure(QuickLogRefusal("Choose a unit")) }
        if item.asksRoute == true { return .failure(QuickLogRefusal("Choose a route")) }
        let zone = PkZone.timeZone(target.zone), nowSec = Int64(now.timeIntervalSince1970.rounded(.down))
        let when: PendingDoseWhen
        switch time {
        case .now where target.pastDay == nil: when = .now
        case .at(let moment): when = .at(epochSec: moment)
        case .now, .unset: when = .now
        }
        if item.asksWhichVial(lots: lots, presets: presets ?? [], atSec: atSec(target: target, now: now), zone: zone) {
            return .failure(QuickLogRefusal("Choose a vial"))
        }
        if time == .unset || time == .now && target.pastDay != nil || time == .now && item.wasTakenFromExpired(lots: lots, atSec: nowSec, zone: zone) {
            return refuse(PendingDoseBlockedError([.noTime]))
        }
        let made = PendingDoseCommit.make(item.toPendingDraft(when: when, zone: target.zone), lots: lots,
                                          nowMs: Int64((now.timeIntervalSince1970 * 1_000).rounded(.down)),
                                          zone: zone, customCompounds: compounds.customCompounds, presets: presets)
        switch made {
        case .failure(let blocked): return refuse(blocked)
        case .success(let commit):
            if let slot = commit.draft.slot, let context,
               case .filled(let filled) = context.standing(of: slot.slotKey, takenAtSec: commit.resolvedEpochSec) {
                return .failure(Self.slotTaken(commit, by: context.doses.first { $0.id == filled }, zone: target.zone))
            }
            return .success(commit)
        }
    }

    /// The core's `slotAlreadyLogged`, with the dose that has the slot.
    private static func slotTaken(_ commit: PendingDoseCommit, by dose: DoseDueSlots.DoseEvidence?, zone: TimeZone) -> QuickLogRefusal {
        let reason = GooseFormatter.refusal(.slotAlreadyLogged)
        guard let dose else { return QuickLogRefusal(reason) }
        let amount = dose.quantity.map { GooseFormat.dose($0.amount, $0.unit) } ?? GooseFormatter.amountNotRecorded.lowercased()
        return QuickLogRefusal("\(reason): \(amount) at \(GooseFormat.dayClock(dose.takenAtSec, zone))")
    }

    /// When the dose is taken, for the vials that could still give it then: the time that was set, else now.
    func atSec(target _: GooseEntryTarget, now: Date) -> Int64 {
        if case .at(let moment) = time { return moment }
        return Int64(now.timeIntervalSince1970)
    }

    /// Everything a tap at `now` saves: the staged doses and the one being set, at one time, or why nothing can be.
    /// `history`, `compounds` and `schedules` say which amounts are far above the usual: they are asked about, never refused.
    func save(target: GooseEntryTarget, lots: [InventoryLot], presets: [PkPreset]? = nil, listed: [InventoryLotStatus] = [],
              history: [GooseDoseRecord],
              compounds: GooseCompoundResolver = GooseCompoundResolver(), schedules: [GooseScheduleRecord] = [],
              context: GooseSlotContext? = nil, now: Date) -> Result<QuickLogSave, QuickLogRefusal> {
        let recipeName = newRecipeName
        var commits: [PendingDoseCommit] = []
        for item in saving {
            switch commit(for: item, target: target, lots: lots, presets: presets, listed: listed, compounds: compounds,
                          context: context, now: now) {
            case .success(let commit): commits.append(commit)
            case .failure(let refusal):
                // The one being set stands on the sheet, so nobody has to be told which it is.
                return .failure(item.requestId == dose.requestId ? refusal : refusal.naming(item.compoundName))
            }
        }
        // The recipe is saved with the doses, so what the core would refuse of it is said here.
        if let recipeName {
            do {
                _ = try StackRecipeRecord(id: "sr-preview", name: recipeName, of: commits.map { try $0.event(tapMs: $0.nowMs) },
                                          savedAtSec: 0)
            } catch {
                return .failure(QuickLogRefusal(GooseJournalController.reason(error)))
            }
        }
        if let short = PendingDoseCommit.shortfalls(commits, lots: lots, presets: presets).first {
            let refusal = DoseRefusal(.lotTooSmall, compoundId: short.compoundId, lotId: short.lotId, lotLabel: short.lotLabel)
            let vial = GooseVialBench.name(short.lotId, short.lotLabel, among: lots)
            return .failure(QuickLogRefusal("\(short.compoundName): \(GooseFormatter.tooLittleForAll(vial))",
                                            short: refusal, requestId: commits[short.index].draft.requestId))
        }
        var past: GoosePastInstant?
        if case .at(let moment) = time { past = GoosePastInstant(moment, zone: target.zone) }
        return .success(QuickLogSave(commits: commits, past: past, isStack: !staged.isEmpty, recipeName: recipeName,
                                     large: GooseLargeAmount.among(commits, history: history, compounds: compounds, schedules: schedules)))
    }

    /// What the button does. A stack the core would not store says why, before the tap.
    func offer(target: GooseEntryTarget, lots: [InventoryLot], presets: [PkPreset]? = nil, listed: [InventoryLotStatus] = [],
               compounds: GooseCompoundResolver = GooseCompoundResolver(), context: GooseSlotContext? = nil,
               now: Date) -> QuickLogOffer {
        switch save(target: target, lots: lots, presets: presets, listed: listed, history: [], compounds: compounds, context: context, now: now) {
        case .success(let save): return save.isStack ? .stack(save.commits) : .dose(save.commits[0])
        case .failure(let refusal):
            // For the dose being set the Vial pane says it, with every way forward. A row of the stack does not open.
            let isOwn = refusal.requestId == dose.requestId && refusal.vial?.reason != nil && !isShared(refusal)
            return refusal.asksIfTaken && !isOwn ? .asksIfTaken(refusal) : .blocked(refusal.message)
        }
    }

    /// The vial holds enough for this dose, and not for all the doses of the stack that name it.
    private func isShared(_ refusal: QuickLogRefusal) -> Bool {
        saving.filter { $0.selectedLotId != nil && $0.selectedLotId == refusal.vial?.lotId }.count > 1
    }
}

extension GoosePastInstant {
    /// A moment the user set, as the clock of `zone` showed it.
    init(_ epochSec: Int64, zone: TimeZone) {
        let day = PkLocalDate(epochSec: epochSec, zone: .timeZone(zone)), offset = PkZone.timeZone(zone).offsetSec(atEpoch: epochSec)
        let minute = Int((epochSec + Int64(offset) - day.epochDay * 86_400) / 60)
        self.init(day: day, hour: minute / 60, minute: minute % 60, epochSec: epochSec, offsetSec: offset, zoneId: zone.identifier)
    }
}

/// An unsaved dose entry kept on the phone while the app is away, so one the system closes comes back with the entry
/// still in it (DOSES-045). Written when the app leaves the foreground with the sheet open, gone once the sheet closes.
/// The entry keeps its request ids, so a save that had already landed is replayed by the store and never stored twice.
struct QuickLogHeldDraft: Codable {
    /// An entry older than this comes back for the day it was typed on, with no time: "now" is another day by then.
    static let maxAge: TimeInterval = 24 * 3_600

    let source: String
    let pastDayIso: String?
    let zoneId: String
    let savedAt: Date
    let draft: QuickLogDraft

    /// The sample's lies in the sample's folder and goes with it, so no entry is ever offered to the wrong person.
    static var fileURL: URL? {
        try? GooseInSample.folder().appendingPathComponent("goose-held-dose.json")
    }

    /// False when there is something to keep and the phone did not write it: nothing brings it back then, and the sheet says so.
    @discardableResult
    static func keep(_ draft: QuickLogDraft, target: GooseEntryTarget, now: Date, at url: URL? = QuickLogHeldDraft.fileURL) -> Bool {
        guard !draft.isEmpty else {
            discard(at: url)
            return true
        }
        let held = QuickLogHeldDraft(source: target.source.rawValue, pastDayIso: target.pastDay?.description,
                                     zoneId: target.zone.identifier, savedAt: now, draft: draft)
        guard let url, let data = try? JSONEncoder().encode(held) else { return false }
        do {
            try data.write(to: url, options: [.atomic, .completeFileProtection])
            return true
        } catch {
            return false
        }
    }

    static func discard(at url: URL? = QuickLogHeldDraft.fileURL) {
        if let url { try? FileManager.default.removeItem(at: url) }
    }

    /// The capture sheet to open again for `source`, once: the file goes as it is read. One that cannot be read, as behind a locked
    /// phone, stays, and the shell asks again once the phone is unlocked.
    static func takeRequest(source: GooseDataMode, now: Date, at url: URL? = QuickLogHeldDraft.fileURL) -> GooseCaptureRequest? {
        guard let url, let data = try? Data(contentsOf: url),
              let held = try? JSONDecoder().decode(QuickLogHeldDraft.self, from: data), held.source == source.rawValue
        else { return nil }
        discard(at: url)
        guard let zone = TimeZone(identifier: held.zoneId) else { return nil }
        var draft = held.draft, day = held.pastDayIso.flatMap(PkLocalDate.init(iso:))
        if day == nil, now.timeIntervalSince(held.savedAt) >= maxAge {
            var typedAt = Int64(held.savedAt.timeIntervalSince1970)
            if case .at(let moment) = draft.time { typedAt = moment } else { draft.time = .unset }
            day = DoseDueSlots.logicalDay(nowSec: typedAt, zone: .timeZone(zone))
        }
        return GooseCaptureRequest(target: GooseEntryTarget(source: source, pastDay: day, zone: zone), mode: .dose, held: draft)
    }
}
