import Foundation

/// 100% local, zero-network persistence for Goose Biohack Lab (Android `BiohackStore.kt` interface): stacks, dose logs and
/// their capture ledger, session notes, food-sync suppressions, recurring schedules, custom compounds, personal half-life
/// overrides, presets and supply, N-of-1 trials with the Evidence Ledger, metabolic logs, sailing sessions, biomarker
/// panels and the twin vault.
///
/// Every call is `async` and runs on the store's actor, off the main actor. Kotlin `require` failures throw
/// `PkInvalidArgument`, `check` failures throw `BiohackStoreError`, vault files that fail to parse or verify throw
/// `BiohackBackupError`.
public protocol BiohackStore: Actor {
    /// Bumped on every committed mutation (Android `BiohackMutationSignal.noteCommitted`), per store.
    var mutationGeneration: Int64 { get }
    /// Durable monotonic journal mutation counter persisted across process/actor restarts (and readable on read-only opens).
    func journalRevision() throws -> UInt64

    func listStack() throws -> [StackCompound]
    func upsertStackCompound(_ item: StackCompound) throws
    /// Saves the doses of a stack, all or none, with a row for each. A compound that comes twice is two doses, so they come in one call.
    func upsertStackCompounds(_ items: [StackCompound]) throws
    func logDose(_ event: DoseEvent) throws
    func logDoseStack(_ recipe: StackRecipe, _ events: [DoseEvent]) throws -> Bool
    func originalDose(_ id: String) throws -> DoseEvent?
    func updateDose(_ event: DoseEvent) throws
    /// The same with the keys the phone sent (`BiohackStoreValidation.resolveUpdatedDose`), and with the dose's id in `takenFromVial`
    /// when the user said yes to "Was it taken from this vial?" (`DoseRefusal.asksIfTaken`). Answers how much more it took now than
    /// Goose counted in its vial, in the vial's unit (`StockLotEffect.lotCountedShort`).
    @discardableResult
    func updateDose(_ event: DoseEvent, presentKeys: Set<String>?, takenFromVial: Set<String>?, knownCompounds: [PkCompoundSpec]) throws -> Double?
    /// Stores one dose, or a stack whole, under one receipt. `requestId` is made once, when the form opens: a tap that arrives a
    /// second time gets the first receipt. `takenFromVial` holds the ids of the doses the user said yes about.
    func commitDoseWithReceipt(_ event: DoseEvent, stackCaptureId: String, commitUtcMs: Int64, requestId: String, payloadHash: String?,
                               takenFromVial: Set<String>?) throws -> StackConfirmReceipt
    /// `recipe` is a new one the stack is saved as (`StackRecipeRecord.init(id:name:of:savedAtSec:)`): both are stored, or neither.
    /// `groups` gives the named group of a dose by the dose's id, and `ownIds` are the doses whose id says what they are, so that
    /// one that is there already is left as it is.
    func commitDoseStackWithReceipt(_ events: [DoseEvent], stackCaptureId: String, commitUtcMs: Int64, requestId: String,
                                    payloadHash: String?, takenFromVial: Set<String>?, recipe: StackRecipeRecord?,
                                    groups: [String: StackRecipe], ownIds: Set<String>) throws -> StackConfirmReceipt
    func deleteDose(_ id: String) throws -> Bool
    func deleteDoseForUndo(_ id: String, operationId: String, journalOnly: Bool) throws -> Bool
    /// Atomic all-or-nothing batch delete by exact ID set; throws if any requested ID is missing.
    func deleteDosesAtomicallyByIds(_ ids: [String], operationId: String, journalOnly: Bool) throws -> BatchDeleteReceipt
    func restoreDeletedDose(_ id: String, operationId: String) throws -> Bool
    /// Every tap that can still be undone, newest first, the same after a restart. Both phones read this one list.
    func undoable(nowMs: Int64) throws -> [UndoableOperation]
    /// Puts back all that one tap changed, or nothing (`UndoAnswer`), within `IntakeCommit.undoWindowMs`.
    func undo(operationId: String, nowMs: Int64) throws -> UndoAnswer
    /// The same for the save that stored these doses, whole or not at all: for a notice or a widget, which know the doses and not the
    /// operation. `notFound` when nothing of that save is there.
    func takeBack(doses ids: [String], nowMs: Int64) throws -> UndoAnswer
    /// Forgets every copy and every receipt, so that nothing can be undone: for the sample person, once it is filled.
    func forgetUndo() throws
    func doseRetired(_ id: String) throws -> Bool
    func capturedStock(_ id: String) throws -> (PkInventoryItem, Double)?
    func saveRecovery(_ id: String, payload: String) throws
    func deleteRecovery(_ id: String) throws
    func recoveries() throws -> [String: String]
    func getDoseById(_ id: String) throws -> DoseEvent?
    func findDoseByExternalRef(_ externalRefId: String) throws -> DoseEvent?
    func suppressExternalRef(_ externalRefId: String, reason: String, suppressedAtEpochSec: Int64?) throws
    @discardableResult
    func unsuppressExternalRef(_ externalRef: String, reason: String?) async throws -> Bool
    func isExternalRefSuppressed(_ externalRefId: String) throws -> Bool
    func listFoodSuppressions() throws -> [PkFoodSuppression]
    /// What stands against storing a dose for a slot now (`DoseDueSlots.standing`). Every write of such a dose asks the same.
    func standing(ofSlot slotKey: String, takenAtSec: Int64, zone: PkZone) throws -> SlotStanding
    /// Keeps when the snooze of each slot in `ends` is over. Only `DoseSnoozes` calls it, which knows the rule. A dose that was taken or
    /// skipped by now gets none. The answer is every snooze that is kept, by slot key.
    func putOff(_ ends: [String: Int64], nowSec: Int64) throws -> [String: Int64]
    /// Takes scheduled doses in one write. The receipt has only the doses that were stored: one whose slot has its dose by now is
    /// left out.
    func confirmScheduledStackWithReceipts(
        _ items: [ScheduledDoseConfirmation],
        commitUtcMs: Int64,
        stackCaptureId: String?,
        requestId: String?,
        payloadHash: String?,
        expectedGeneration: Int64?
    ) throws -> StackConfirmReceipt
    func insertDoseNote(_ note: DoseSessionNote) throws
    func getDoseNotes(_ doseId: String) throws -> [DoseSessionNote]
    func listAllDoseNotes() throws -> [DoseSessionNote]
    func deleteDoseNote(_ noteId: String) throws -> Bool
    func dosesForWindow(startEpochSec: Int64, endEpochSec: Int64) throws -> [DoseEvent]
    /// Doses over `[start - recommendedLookbackSec(maxHalfLifeHours), end]`, so long-acting depots never start at zero, and the
    /// older doses an active titration counts its steps by (`titrationDoses`), so a long one never reads as back at its start.
    func dosesForWindowWithLookback(startEpochSec: Int64, endEpochSec: Int64, maxHalfLifeHours: Double) throws -> [DoseEvent]
    func listAllDoses() throws -> [DoseEvent]
    /// Every injection up to now, whatever was in it, for `InjectionSiteRotationAdvisor`.
    func siteUses(nowEpochSec: Int64) throws -> [SiteUse]
    /// Live doses whose external ref starts with `prefix`, in `(takenAt, id)` order.
    func dosesWithExternalRefPrefix(_ prefix: String) throws -> [DoseEvent]
    /// Live rows in `(takenAt, id)` order, keeping literal units and absent historical fields.
    func doseExportPayloads() throws -> [String]
    /// Up to `limit` newest doses (`takenAt DESC, id DESC`).
    func recentDoses(limit: Int) throws -> [DoseEvent]
    func listSchedules() throws -> [DoseSchedule]
    /// The schedules from an older build whose first day nobody knows: they kept only a moment, and neither their program nor a dose says
    /// on whose clock. They are read on the phone's clock, and a page says that their first day is not known. Saving one from its form,
    /// or logging a dose to it, settles that.
    func firstDaysNotKnown() throws -> Set<String>
    func activeSchedules() throws -> [DoseSchedule]
    /// The schedules that can be read, and the ids of those that cannot. A list of what is due names these.
    func readableSchedules() throws -> (schedules: [DoseSchedule], unreadable: [String])
    func upsertSchedule(_ schedule: DoseSchedule) throws
    func deleteSchedule(_ id: String) throws -> Bool
    func listCustomCompounds() throws -> [PkCompoundSpec]
    /// The one way a user adds a compound. The same form saved twice is one compound, and a name that is there already is answered
    /// with the compound that has it. Refuses what `NewCompound.spec` refuses, a form that has added another compound already, and
    /// the form of one that was deleted since.
    func addCompound(_ new: NewCompound) throws -> CompoundAdded
    /// For an edit of a compound that is there. Refuses another kind of unit once a dose, a program or a vial names it.
    func upsertCustomCompound(_ spec: PkCompoundSpec) throws
    /// The name of a compound, for a person to read: its own, else the one its last dose was saved with, else
    /// `CompoundName.unknown`. Never its id.
    func compoundName(_ id: String) throws -> String
    /// Takes its programs and vials with it. The compound itself is marked (`deletedCompoundIds`) and still listed, because its
    /// logged doses need its name and its curve.
    func deleteCustomCompound(_ id: String) throws -> Bool
    /// The compounds in `listCustomCompounds` that the user deleted. No picker offers them.
    func deletedCompoundIds() throws -> Set<String>
    func listCompoundOverrides() throws -> [PkCompoundOverride]
    func getCompoundOverride(_ compoundId: String) throws -> PkCompoundOverride?
    func upsertCompoundOverride(_ override: PkCompoundOverride) throws
    func deleteCompoundOverride(_ compoundId: String) throws -> Bool
    func restoreCompoundOverride(_ id: String, applied: PkCompoundOverride?, previous: PkCompoundOverride?) throws
    func listPresets(compoundId: String?) throws -> [PkPreset]
    func upsertPreset(_ preset: PkPreset) throws
    func deletePreset(_ id: String) throws -> Bool
    /// What is left of every compound that has a vial or a count, one row for each.
    func listInventory() throws -> [PkInventoryItem]
    /// What is left of a compound, the same number on every page. For one with vials it is what its open vials hold, and no dose
    /// but one from a vial moves it. For one without, and for capsules or pens beside the vials, it is the count typed by hand.
    func getInventory(_ compoundId: String) throws -> PkInventoryItem?
    /// What a page says beside a supply whose number Goose cannot be sure of.
    func supplyNotes() throws -> SupplyNotes
    /// Saves what a person counted, exactly as entered. Refused in mg, mL or doses for a compound with vials: those say it. Refused as
    /// well for a new count in a unit that cannot measure the compound.
    func upsertInventory(_ item: PkInventoryItem) throws
    /// Removes what was counted by hand. False when there is no such count, also where the vials say what is left.
    func deleteInventory(_ compoundId: String) throws -> Bool
    func listTrials() throws -> [TrialRecord]
    func activeTrial() throws -> TrialRecord?
    func saveTrial(_ trial: TrialRecord) throws
    func listEvidence() throws -> [EvidenceEntry]
    func saveEvidence(_ entry: EvidenceEntry) throws
    func metabolicLog(_ date: String) throws -> MetabolicDayLog?
    func listMetabolicLogs() throws -> [MetabolicDayLog]
    func saveMetabolicLog(_ log: MetabolicDayLog) throws
    func listSailingSessions() throws -> [StoredSailingSession]
    func saveSailingSession(_ session: StoredSailingSession) throws
    func listBiomarkerPanels() throws -> [BiomarkerPanel]
    func saveBiomarkerPanel(_ panel: BiomarkerPanel) throws
    /// The deterministic vault document (`goose-biohack-vault-v5`, canonical payload SHA-256). `nowMs` comes from the host.
    func exportBackupJson(nowMs: Int64) throws -> String
    /// Verifies a v1–v5 vault (format, version, SHA-256, every record) before writing anything, then merges it in.
    func importBackupJson(_ json: String) throws -> BiohackRestoreSummary
    func runMaintenance() throws -> DbMaintenanceResult
    /// A transactionally consistent standalone SQLite copy at `path` (`VACUUM INTO`); `false` when the store has no file.
    func snapshotTo(_ path: String) throws -> Bool
    /// What is stored under `key`. Nil only when nothing is. A read that failed throws, and then nobody may write over the row: what
    /// it holds is still there.
    func readTwinStateJson(key: String) throws -> String?
    func writeTwinStateJson(_ payloadJson: String, updatedEpochSec: Int64, schemaVersion: Int, key: String) throws
    /// The place of each compound that has one, by compound id, from 0 (`GooseCompoundPlaces`). A place decides the colour
    /// and the mark. A compound that is not here has no curve, or was never logged.
    func compoundPlaces() throws -> [String: Int]

    // Schema v6 additions: Stack Recipes, Programs, Inventory Lots, Custom Behaviours & Batch Stack Undo
    func listStackRecipes(activeOnly: Bool) throws -> [StackRecipeRecord]
    func saveStackRecipe(_ recipe: StackRecipeRecord) throws
    func deleteStackRecipe(_ id: String) throws -> Bool
    func listPrograms(activeOnly: Bool) throws -> [ProgramRecord]
    func getProgram(_ id: String) throws -> ProgramRecord?
    func saveProgram(_ program: ProgramRecord) throws
    func deleteProgram(_ id: String) throws -> Bool
    func listInventoryLots(compoundId: String?, activeOnly: Bool) throws -> [InventoryLot]
    func getInventoryLot(_ id: String) throws -> InventoryLot?
    func saveInventoryLot(_ lot: InventoryLot) throws
    func deleteInventoryLot(_ id: String) throws -> Bool
    func reconstituteAndActivateVial(_ input: ReconstituteVialInput) throws -> ReconstitutedVialResult
    /// The name Goose gives the next vial, `Vial E` (`VialNames`). It is taken when a vial is saved with it.
    func nextVialName() throws -> String
    /// Millisecond-authoritative Undo over `[0, 900_000) ms` validating full owner set and generation fence.
    func deleteStackForUndoMs(stackCaptureId: String, operationId: String, nowUtcMs: Int64, expectedGeneration: Int64?) throws -> UndoOutcome
    /// Saves a program with all its doses, or nothing. The same draft again is the same program. The program's own row is worked out
    /// from its doses, and a dose of it that the draft does not name stays and is in `untouched`.
    func saveProgramBundle(_ draft: ProgramDraft) throws -> ProgramBundleSaveResult
    /// Pauses or resumes a program and every dose in it. False when there is no such program. A schedule from before programs,
    /// which belongs to none, is one by itself.
    func setProgramActive(_ id: String, _ active: Bool) throws -> Bool
    /// Ends a program now: no dose of it falls after `nowEpochSec`, and everything it has done stays. The program's row is kept,
    /// with the day it ended on. One operation, so one Undo takes the whole end back. False when there is no such program and no
    /// such schedule. A schedule from before programs, which belongs to none, is one by itself.
    func endProgram(_ id: String, nowEpochSec: Int64, zone: PkZone?) throws -> Bool
    func saveProgramBundle(_ program: ProgramRecord, stackRecipe: StackRecipeRecord?, schedules: [DoseSchedule], trial: TrialRecord?) throws -> ProgramBundleSaveResult
    func listCustomBehaviours(activeOnly: Bool) throws -> [CustomBehaviourRecord]
    func saveCustomBehaviour(_ item: CustomBehaviourRecord) throws
    /// Atomic whole-set replacement of `pk_custom_behaviours` (including removals).
    func replaceCustomBehaviours(_ items: [CustomBehaviourRecord]) throws -> Int
    func deleteCustomBehaviour(_ id: String) throws -> Bool
    /// Strictly read-only `EXISTS` probe against `pk_intake_recovery`. Zero writes.
    func hasPendingRecovery() throws -> Bool
    /// Migration-free verified checkpoint snapshot safe for `SCOPED_RESTORE_EXCLUSIVE`.
    func backupSnapshot(to path: String) throws -> BackupSnapshotResult

    func clearAll() throws
}

public enum BiohackStoreConstants {
    public static let suppressionReasonUserDeleted = "USER_DELETED"
    public static let suppressionReasonManualOverlap = "MANUAL_OVERLAP"
    /// A scheduled slot the wearer skipped: `suppressExternalRef(slotKey, reason:)`, read by `DoseDueSlots.skippedSlotKeys`.
    public static let suppressionReasonSlotSkipped = "slot_skipped"
    public static let twinStateSingletonKey = "twin_vault_v1"
    /// The mark of a dose that was imported without its meal: it stays until its meal is on this phone (`SqliteBiohackStore.settle`).
    public static let unresolvedFoodPrefix = "unresolvedFood:"
}

/// The one rule for a compound's place, which is its colour and its mark on every page and both phones: a compound with a
/// curve takes the lowest free place when it is first logged, and keeps it for good, even after its doses are deleted. The
/// store keeps the map as one row of `goose_twin_state`, so backup, restore and "delete everything" already cover it.
public enum GooseCompoundPlaces {
    static let stateKey = "compound_places"
    static let schemaVersion = 1

    /// Whether the compound has a curve to draw: the models `GoosePkSampling.isDrawn` draws. Without one it takes no place.
    public static func hasCurve(_ spec: PkCompoundSpec) -> Bool {
        switch spec.model {
        case .bateman1Comp, .bimodalRelease, .saturableEthanol, .phaseEnvelope: true
        case .tissueSaturation, .homeostaticIntake, .tissueStore: false
        }
    }

    /// `places` with one more for each compound that has a curve and none yet: the oldest first dose first, then by id.
    /// Nothing that already has a place moves.
    public static func assign(_ places: [String: Int], firstDoses: [(compoundId: String, takenAtEpochSec: Int64)],
                              customCompounds: [PkCompoundSpec]) -> [String: Int] {
        var firstDose: [String: Int64] = [:]
        for dose in firstDoses {
            guard let spec = PkCompoundCatalog.spec(dose.compoundId, customCompounds: customCompounds), hasCurve(spec), places[spec.id] == nil else { continue }
            firstDose[spec.id] = min(firstDose[spec.id] ?? .max, dose.takenAtEpochSec)
        }
        var out = places
        var used = Set(places.values)
        var next = 0
        for (id, _) in firstDose.sorted(by: { $0.value != $1.value ? $0.value < $1.value : String.kotlinLess($0.key, $1.key) }) {
            while used.contains(next) { next += 1 }
            out[id] = next
            used.insert(next)
        }
        return out
    }

    /// The same rule where there is no store to ask (a test, a preview, the sample): over `ids`, sorted by id.
    public static func withoutStore(_ ids: [String], customCompounds: [PkCompoundSpec] = []) -> [String: Int] {
        assign([:], firstDoses: ids.map { (compoundId: $0, takenAtEpochSec: 0) }, customCompounds: customCompounds)
    }

    /// The map after a backup is read into a store that already has one. The file wins, as it does for its doses. A compound
    /// only this phone knows keeps its place, unless the file gave that place away; then `assign` finds it another.
    static func merged(file: [String: Int], phone: [String: Int]) -> [String: Int] {
        var out = file
        var used = Set(file.values)
        for (id, place) in phone where out[id] == nil && used.insert(place).inserted { out[id] = place }
        return out
    }

    /// Text that is not a map of places reads as no places. Two compounds are never read as sharing one.
    static func decode(_ json: String?) -> [String: Int] {
        guard let json, let raw = try? JSONDecoder().decode([String: Int].self, from: Data(json.utf8)) else { return [:] }
        var used = Set<Int>()
        return raw.sorted { String.kotlinLess($0.key, $1.key) }.reduce(into: [:]) { out, entry in
            if entry.value >= 0, used.insert(entry.value).inserted { out[entry.key] = entry.value }
        }
    }

    static func encode(_ places: [String: Int]) throws -> String {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys]
        return String(decoding: try encoder.encode(places), as: UTF8.self)
    }
}

/// The names of vials. Two open vials can hold the same amount of the same compound at the same strength, so the name alone
/// tells them apart, and no two vials ever have the same one, whatever its capitals and spaces. A name is never free again,
/// also not after its vial is empty, closed, renamed or deleted. The store keeps this as one row of `goose_twin_state`, so
/// backup and restore already cover it.
struct VialNames: Codable, Equatable {
    static let stateKey = "vial_names"
    static let schemaVersion = 1

    /// Where to look for the next letter, in the one row for all compounds: 0 is A, 25 is Z, 26 is AA.
    private(set) var next = 0
    /// Every name a vial has or had, and the id of that vial.
    private(set) var names: [String: String] = [:]

    init() {}

    /// Text of a backup that is not such a record reads as an empty one. The names of its vials are then claimed again.
    init(json: String?) { self = json.flatMap(VialNames.init(readable:)) ?? VialNames() }

    /// Nil for text that is not such a record.
    init?(readable json: String) {
        guard let names = try? JSONDecoder().decode(VialNames.self, from: Data(json.utf8)) else { return nil }
        self = names
        next = max(next, 0)
    }

    /// The names that `vials` have now.
    init(of vials: [(id: String, label: String)]) {
        for vial in vials { names[vial.label] = vial.id }
    }

    func json() throws -> String {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys]
        return String(decoding: try encoder.encode(self), as: UTF8.self)
    }

    private static func key(_ name: String) -> String { String(name.lowercasedUS.filter { !$0.isWhitespace }) }

    private static func letters(_ place: Int) -> String {
        var out = "", rest = place
        repeat {
            out = String(UnicodeScalar(UInt8(65 + rest % 26))) + out
            rest = rest / 26 - 1
        } while rest >= 0
        return out
    }

    /// The vial that has or had this name.
    func owner(of name: String) -> String? {
        let key = Self.key(name)
        return names.first { Self.key($0.key) == key }?.value
    }

    private var nextFree: (place: Int, name: String) {
        var place = next
        while true {
            let name = "Vial \(Self.letters(place))"
            if owner(of: name) == nil { return (place, name) }
            place += 1
        }
    }

    /// The name Goose gives the next vial: `Vial E`.
    var nextName: String { nextFree.name }

    /// The name vial `id` gets when it is saved as `label`. A name of Goose's own making becomes the next letter, or the
    /// letter the vial already had. The user's own name stays, with a number after it if another vial has or had it.
    mutating func claim(_ label: String, for id: String, compoundNames: Set<String>) -> String {
        if self.owner(of: label) == id { return label }
        if Self.isMadeByGoose(label, compoundNames: compoundNames) {
            if let had = names.filter({ $0.value == id && $0.key.hasPrefix("Vial ") }).keys.min() { return had }
            let free = nextFree
            next = free.place + 1
            names[free.name] = id
            return free.name
        }
        var name = label, number = 2
        while let taken = self.owner(of: name), taken != id {
            name = "\(label) \(number)"
            number += 1
        }
        names[name] = id
        return name
    }

    /// `other`'s names as well, where they are not taken here, and the later letter of the two.
    func adding(_ other: VialNames) -> VialNames {
        var out = self
        for (name, id) in other.names.sorted(by: { String.kotlinLess($0.key, $1.key) }) where out.owner(of: name) == nil {
            out.names[name] = id
        }
        out.next = max(next, other.next)
        return out
    }

    /// Whether a form of Goose wrote this name by itself. The iPhone wrote `Semaglutide (SC Weekly) 5.0 mg vial`. Android
    /// wrote `Semaglutide 0.25 mg · 5 units`, and until 23 December 2026 `Semaglutide 0.25mg · 5 units`. Any other text is
    /// the user's own, also one that is only close.
    static func isMadeByGoose(_ label: String, compoundNames: Set<String>) -> Bool {
        func number(_ text: Substring) -> Bool {
            let parts = text.split(separator: ".", omittingEmptySubsequences: false)
            return parts.count <= 2 && parts.allSatisfy { !$0.isEmpty && $0.utf8.allSatisfy { (0x30...0x39).contains($0) } }
        }
        /// `<compound> <number>`
        func compoundAndNumber(_ text: Substring) -> Bool {
            guard let space = text.lastIndex(of: " ") else { return false }
            return number(text[text.index(after: space)...]) && compoundNames.contains(String(text[..<space]))
        }
        if label.hasSuffix(" mg vial") { return compoundAndNumber(label.dropLast(" mg vial".count)) }
        guard label.hasSuffix(" units"), let dot = label.range(of: " · ") else { return false }
        guard number(label[dot.upperBound...].dropLast(" units".count)) else { return false }
        let dose = label[..<dot.lowerBound]
        guard let unit = ["mg", "µg", "\u{3BC}g", "mcg", "g"].first(where: { dose.hasSuffix($0) }) else { return false }
        let amount = dose.dropLast(unit.count)
        return compoundAndNumber(amount.hasSuffix(" ") ? amount.dropLast() : amount)
    }

    /// Every way a form of Goose wrote the compound of a vial: its id, its name, and Android's short form of the name.
    static func compoundNames(_ compoundId: String, customCompounds: [PkCompoundSpec]) -> Set<String> {
        var out: Set<String> = [compoundId]
        guard let spec = BiohackStoreValidation.resolveCompoundSpec(compoundId, customCompounds) else { return out }
        out.formUnion([spec.id, spec.name, spec.name.components(separatedBy: " (")[0].kotlinTrimmed])
        switch spec.id {
        case "semaglutide_oral": out.insert("Semaglutide oral")
        case "melatonin_ir": out.insert("Melatonin IR")
        case "melatonin_er": out.insert("Melatonin ER")
        case "magnesium_glycinate": out.insert("Mg Glycinate")
        case "magnesium_l_threonate": out.insert("Mg Threonate")
        case "ethanol": out.insert("Alcohol")
        default: break
        }
        return out
    }
}

/// An imported dose of a meal keeps its mark until the food log has the meal.
func protectImportedSource(_ dose: DoseEvent, _ saveRecovery: (String, String) throws -> Void) rethrows {
    if dose.sourceKind.isFoodDerived, let ref = dose.externalRefId {
        try saveRecovery(BiohackStoreConstants.unresolvedFoodPrefix + ref, #"{"kind":"unresolvedFood"}"#)
    }
}

/// The order of doses, and of notes, in a backup.
func doseOrder(_ a: DoseEvent, _ b: DoseEvent) -> Bool {
    a.takenAtEpochSec != b.takenAtEpochSec ? a.takenAtEpochSec < b.takenAtEpochSec : String.kotlinLess(a.id, b.id)
}

func noteOrder(_ a: DoseSessionNote, _ b: DoseSessionNote) -> Bool {
    a.recordedAtEpochSec != b.recordedAtEpochSec ? a.recordedAtEpochSec < b.recordedAtEpochSec : String.kotlinLess(a.id, b.id)
}

extension BiohackStore {
    // Kotlin default arguments.
    public func deleteDoseForUndo(_ id: String, operationId: String) throws -> Bool {
        try deleteDoseForUndo(id, operationId: operationId, journalOnly: false)
    }
    public func suppressExternalRef(_ externalRefId: String, reason: String = BiohackStoreConstants.suppressionReasonUserDeleted) throws {
        try suppressExternalRef(externalRefId, reason: reason, suppressedAtEpochSec: nil)
    }
    @discardableResult
    public func unsuppressExternalRef(_ externalRef: String) async throws -> Bool {
        try await unsuppressExternalRef(externalRef, reason: nil)
    }
    public func listPresets() throws -> [PkPreset] { try listPresets(compoundId: nil) }
    public func readTwinStateJson() throws -> String? { try readTwinStateJson(key: BiohackStoreConstants.twinStateSingletonKey) }
    public func writeTwinStateJson(_ payloadJson: String, updatedEpochSec: Int64) throws {
        try writeTwinStateJson(payloadJson, updatedEpochSec: updatedEpochSec, schemaVersion: GooseTwinPersistedState.currentSchemaVersion,
                               key: BiohackStoreConstants.twinStateSingletonKey)
    }

    func defaultDosesForWindowWithLookback(startEpochSec: Int64, endEpochSec: Int64, maxHalfLifeHours: Double) throws -> [DoseEvent] {
        let lookback = try PkSteadyState.recommendedLookbackSec(maxHalfLifeHours: maxHalfLifeHours)
        let queryStart = startEpochSec < Int64.min + lookback ? Int64.min : startEpochSec - lookback
        let older = try titrationDoses(try activeSchedules()).filter { $0.takenAtEpochSec < queryStart && $0.takenAtEpochSec <= endEpochSec }
        return older + (try dosesForWindow(startEpochSec: queryStart, endEpochSec: endEpochSec))
    }

    /// The goose's state. Nil only when none is stored. One that is stored and cannot be read throws, so that nobody takes it for none
    /// and saves a new one over it.
    public func readTwinState(key: String = BiohackStoreConstants.twinStateSingletonKey) throws -> GooseTwinPersistedState? {
        guard let json = try readTwinStateJson(key: key) else { return nil }
        guard let state = GooseTwinStateJsonCodec.decodeOrNull(json) else {
            throw BiohackStoreError.illegalState("The stored state of the goose cannot be read.")
        }
        return state
    }

    public func writeTwinState(_ state: GooseTwinPersistedState, key: String = BiohackStoreConstants.twinStateSingletonKey) throws {
        try writeTwinStateJson(try GooseTwinStateJsonCodec.encode(state), updatedEpochSec: state.updatedEpochSec,
                               schemaVersion: state.schemaVersion, key: key)
    }

    public func listStackRecipes() throws -> [StackRecipeRecord] { try listStackRecipes(activeOnly: false) }
    public func listPrograms() throws -> [ProgramRecord] { try listPrograms(activeOnly: false) }
    public func listInventoryLots() throws -> [InventoryLot] { try listInventoryLots(compoundId: nil, activeOnly: false) }
    public func listCustomBehaviours() throws -> [CustomBehaviourRecord] { try listCustomBehaviours(activeOnly: false) }
}

/// Store-level N-of-1 activation (`BiohackTrialStoreOps`): strictly monotonic `T-N` / `H-N` ids across trials and evidence,
/// and a single active trial (a prior active trial becomes `INCONCLUSIVE`, "Superseded by T-N", first).
enum BiohackTrialStoreOps {
    /// `Nof1ProtocolEngine.nextMonotonicIdNumber`.
    static func nextMonotonicIdNumber(_ trials: [TrialRecord], _ evidence: [EvidenceEntry], floor: Int = 101) -> Int {
        var maxNum = floor - 1
        func scan(_ id: String) {
            let trimmed = id.kotlinTrimmed
            guard let dash = trimmed.lastIndex(of: "-"), let n = Int32(trimmed[trimmed.index(after: dash)...]) else { return }
            if Int(n) > maxNum { maxNum = Int(n) }
        }
        for t in trials {
            scan(t.protocolSpec.trialId)
            scan(t.protocolSpec.hypothesisId)
            if let e = t.evidence { scan(e.evidenceId); scan(e.trialId); scan(e.hypothesisId) }
        }
        for e in evidence { scan(e.evidenceId); scan(e.trialId); scan(e.hypothesisId) }
        return maxNum + 1
    }

    /// `Nof1ProtocolEngine.supersedeActiveTrial`.
    static func supersedeActiveTrial(_ trial: TrialRecord, nowSec: Int64, replacedByTrialId: String) throws -> TrialRecord {
        if trial.state.isTerminal { return trial }
        try pkRequire(!replacedByTrialId.isKotlinBlank, "replacedByTrialId must not be blank")
        var next = trial
        next.transitions.append(ProtocolTransition(from: trial.state, to: .inconclusive, timestampSec: nowSec,
                                                   note: "Superseded by \(replacedByTrialId) before verdict audit"))
        next.state = .inconclusive
        return next
    }

    static func nextTrialNumber(_ store: some BiohackStore) async throws -> Int {
        nextMonotonicIdNumber(try await store.listTrials(), try await store.listEvidence())
    }

    static func activateNewTrial(_ store: some BiohackStore, nowSec: Int64,
                                        buildTrial: @Sendable (_ trialId: String, _ hypothesisId: String) throws -> TrialRecord) async throws -> TrialRecord {
        let existing = try await store.listTrials()
        let next = nextMonotonicIdNumber(existing, try await store.listEvidence())
        let trialId = "T-\(next)", hypothesisId = "H-\(next)"
        let created = try buildTrial(trialId, hypothesisId)
        for prior in existing where prior.state.isActiveTrial && prior.protocolSpec.trialId != trialId {
            try await store.saveTrial(try supersedeActiveTrial(prior, nowSec: nowSec, replacedByTrialId: trialId))
        }
        try await store.saveTrial(created)
        return created
    }
}
