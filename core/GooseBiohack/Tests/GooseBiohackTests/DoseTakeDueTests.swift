import Foundation
import Testing
@testable import GooseBiohack

// Taking a due dose in the app: the schedule's own dose, its vial, and one Undo (DOSES-069, DOSES-071, DOSES-101, DOSES-110).

private let day = PkLocalDate(iso: "2026-03-08")!
private let nine = day.atStartOfDay(.utc) + 9 * 3_600
private let nineMs = nine * 1_000

private func schedule(_ id: String, _ compound: String, _ amount: Double, _ unit: DoseUnit, route: Route,
                      form: Formulation = .immediateRelease, hour: Int64 = 9) throws -> DoseSchedule {
    try DoseSchedule(id: id, compoundId: compound, startEpochSec: day.plusDays(-3).atStartOfDay(.utc) + hour * 3_600,
                     steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(amount, unit), intervalHours: 24, durationDays: 90)],
                     route: route, formulation: form)
}

private func vial(_ id: String, remaining: Double = 10, expires: Int64? = nil, updatedAt: Int64 = 1) throws -> InventoryLot {
    try InventoryLot(id: id, compoundId: "tirzepatide_sc", label: id, mode: .vialReconstitution, initialAmount: 10,
                     remainingAmount: remaining, unitLabel: "mg", vialMg: 10, diluentMl: 2, expiresAtEpochSec: expires,
                     isActiveDraw: true, updatedAtEpochSec: updatedAt)
}

private func emptyStore() throws -> SqliteBiohackStore { try SqliteBiohackStore(path: nil, zone: .utc, clock: { nine }) }

private func left(_ store: SqliteBiohackStore, _ lot: String) async throws -> Double? {
    try await store.getInventoryLot(lot)?.remainingAmount
}

/// What the card showed: each due dose's own vial, where it has one.
private func shown(_ doses: [DueDose]) -> [String: IntakeLotDecision] {
    Dictionary(uniqueKeysWithValues: doses.compactMap { dose in dose.drawLot.map { (dose.scheduleId, $0.decision) } })
}

private func take(_ slotKeys: [String], _ store: SqliteBiohackStore,
                  lots: [String: IntakeLotDecision] = [:]) async throws -> IntakeGroupUndoReceipt? {
    guard case .committed(let receipt) = try await IntakeCommit.takeAsPrinted(
        slotKeys: slotKeys, lotDecisions: lots, store: store, nowMs: nineMs, zone: .utc) else { return nil }
    return receipt
}

@Test func takingADueInjectionDrawsTheVialItsSlotShows() async throws {
    let store = try emptyStore()
    try await store.saveInventoryLot(try vial("fresh"))
    try await store.upsertSchedule(try schedule("inj", "tirzepatide_sc", 250, .mcg, route: .subcutaneous))
    let due = try #require(try await DoseDueSlots.resolve(store: store, nowSec: nine, zone: .utc).due.first)
    let lot = try #require(due.drawLot)
    #expect(lot.lotId == "fresh" && lot.drawAmount == 0.25 && lot.unitLabel == "mg" && lot.label == "fresh")
    #expect(abs((lot.u100Units ?? 0) - 5) < 1e-9)  // 0.25 mg at 5 mg/mL is 0.05 mL

    let receipt = try #require(try await take([due.slotKey], store, lots: shown([due])))
    #expect(try await left(store, "fresh") == 9.75)
    let stored = try #require(try await store.findDoseByExternalRef(due.slotKey))
    #expect(stored.lotId == "fresh" && stored.doseAmount == 250 && stored.doseUnit == .mcg && stored.takenAtEpochSec == nine)
    #expect(stored.injectionSite == nil)  // a suggested site is never stored for the wearer

    // A second tap stores nothing and draws nothing.
    #expect(try await IntakeCommit.takeAsPrinted(slotKeys: [due.slotKey], store: store, nowMs: nineMs, zone: .utc) == .alreadyLogged)
    #expect(try await left(store, "fresh") == 9.75)

    #expect(try await store.takeBack(doses: receipt.itemReceipts.map(\.doseId), nowMs: nineMs + 1_000) == .done)
    #expect(try await left(store, "fresh") == 10)
    #expect(try await DoseDueSlots.resolve(store: store, nowSec: nine, zone: .utc).due.map(\.slotKey) == [due.slotKey])
}

/// A schedule in no program has no program id to give, so a form's slot reference carries "". Its dose is saved all the same (K006).
@Test func aDueDoseOfAScheduleWithNoProgramIsSaved() async throws {
    let store = try emptyStore()
    try await store.upsertSchedule(try schedule("coffee", "caffeine", 100, .mg, route: .oral))
    try await store.upsertSchedule(try schedule("sleep", "melatonin_ir", 1, .mg, route: .oral))
    let due = try await DoseDueSlots.resolve(store: store, nowSec: nine, zone: .utc).due
    #expect(due.count == 2 && due.allSatisfy { $0.programId == nil })
    let doses = try due.map { slot in
        try PendingDoseCommit.make(PendingDoseDraft(
            requestId: slot.scheduleId, compoundId: slot.compoundId, compoundName: slot.compoundName,
            amount: .known(value: slot.quantity.amount, unit: slot.quantity.unit), route: slot.route, formulation: .immediateRelease,
            slot: PendingDoseSlotRef(scheduleId: slot.scheduleId, slotKey: slot.slotKey, programId: "", scheduleStepIndex: 0)),
            lots: [], nowMs: nineMs, zone: .utc).get().event(tapMs: nineMs)
    }

    // One by itself, and one in a stack.
    let alone = try await store.commitDoseWithReceipt(try #require(doses.first), stackCaptureId: "stackcap:a", commitUtcMs: nineMs, requestId: "a")
    let stack = try await store.commitDoseStackWithReceipt(Array(doses.dropFirst()), stackCaptureId: "stackcap:b", commitUtcMs: nineMs, requestId: "b")
    #expect(alone.status == "COMMITTED" && stack.status == "COMMITTED")
    let stored = try await store.listAllDoses()
    #expect(Set(stored.map(\.scheduleId)) == ["coffee", "sleep"] && stored.allSatisfy { $0.programId == nil })
    #expect(try await DoseDueSlots.resolve(store: store, nowSec: nine, zone: .utc).due.isEmpty)
}

@Test func aBlankIdIsNoId() throws {
    let blank = try DoseEvent("d", "caffeine", "Caffeine", 100, nine, 5, scheduleId: "", externalRefId: " ", injectionSiteSource: "",
                              programId: "", lotId: "", presetId: "", stackCaptureId: "", trialId: "")
    let without = try DoseEvent("d", "caffeine", "Caffeine", 100, nine, 5)
    #expect(blank == without)
    #expect(try BiohackJsonCodec.decodeDose(BiohackJsonCodec.encodeDose(blank)) == blank)

    // A dose that is stored with a blank one is read as before, by either reader.
    let named = try BiohackJsonCodec.encodeDose(try DoseEvent("d", "caffeine", "Caffeine", 100, nine, 5, programId: "p"))
    let old = named.replacingOccurrences(of: "\"programId\":\"p\"", with: "\"programId\":\"\"")
    #expect(old != named)
    #expect(try BiohackJsonCodec.decodeDose(old) == blank)
    #expect(try BiohackJsonCodec.decodeDose(try OrgJson.parseObject(old)) == blank)
}

@Test func anExpiredVialIsNotUsed() async throws {
    let store = try emptyStore()
    try await store.saveInventoryLot(try vial("old", expires: nine - 86_400))
    try await store.upsertSchedule(try schedule("inj", "tirzepatide_sc", 2.5, .mg, route: .subcutaneous))
    let due = try #require(try await DoseDueSlots.resolve(store: store, nowSec: nine, zone: .utc).due.first)
    #expect(due.drawLot == nil)
    #expect(try await take([due.slotKey], store) != nil)
    #expect(try await left(store, "old") == 10)
    #expect(try await store.findDoseByExternalRef(due.slotKey)?.lotId == nil)
}

@Test func oneUsableVialIsOfferedAndMoreThanOneIsAChoice() throws {
    func usable(_ lots: [InventoryLot], _ amount: Double = 2.5, _ route: Route = .subcutaneous) -> [String] {
        DoseDueSlots.usableLots(compoundId: "Tirzepatide_SC", quantity: DoseQuantity(amount, .mg), route: route, lots: lots, presets: [],
                                atSec: nine).map(\.lotId)
    }
    func offered(_ lots: [InventoryLot], _ amount: Double = 2.5, _ route: Route = .subcutaneous) -> String? {
        DoseDueSlots.drawLot(compoundId: "Tirzepatide_SC", quantity: DoseQuantity(amount, .mg), route: route, lots: lots, presets: [],
                             atSec: nine)?.lotId
    }
    let a = try vial("a"), b = try vial("b"), drops = try vial("drops", remaining: 1), old = try vial("old", expires: nine - 86_400)
    let closed = try vial("closed").with(isActiveDraw: false)
    #expect(offered([]) == nil && offered([a]) == "a")
    // Two that can give it: the wearer picks, and nothing is chosen for them.
    #expect(offered([a, b]) == nil && usable([a, b]) == ["a", "b"])
    // One too empty, one expired and one not open are not usable, so the other is the only one.
    #expect(offered([drops, a, old, closed]) == "a" && usable([drops, old, closed]).isEmpty)
    // The last drops are a vial again for a dose they can give.
    #expect(offered([drops], 1) == "drops" && offered([a], 2.5, .oral) == nil)
}

@Test func takingADoseDrawsOnlyFromAVialTheCardShowed() async throws {
    let store = try emptyStore()
    try await store.saveInventoryLot(try vial("a"))
    try await store.upsertSchedule(try schedule("inj", "tirzepatide_sc", 2.5, .mg, route: .subcutaneous))
    let card = try #require(try await DoseDueSlots.resolve(store: store, nowSec: nine, zone: .utc).due.first)
    #expect(card.drawLot?.lotId == "a")

    // The card is still on screen when most of the vial goes elsewhere. Nothing is stored, and no other vial stands in.
    try await store.saveInventoryLot(try vial("a", remaining: 1, updatedAt: 2))
    try await store.saveInventoryLot(try vial("b", updatedAt: 3))
    let refusal = await #expect(throws: DoseStackCommitError.self) {
        _ = try await IntakeCommit.takeAsPrinted(slotKeys: [card.slotKey], lotDecisions: shown([card]), store: store, nowMs: nineMs, zone: .utc)
    }
    #expect(refusal?.blocker == .lotTooSmall && refusal?.compoundName == card.compoundName)
    #expect(try await store.listAllDoses().isEmpty)
    #expect(try await left(store, "a") == 1)

    // "Was it taken from this vial?" With a yes it is taken, the count was off by 1.5 mg, and Undo puts back the 1 mg.
    #expect(refusal?.refusal?.asksIfTaken == true)
    guard case .committed(let taken) = try await IntakeCommit.takeAsPrinted(
        slotKeys: [card.slotKey], lotDecisions: shown([card]), takenFromVial: [card.slotKey], store: store, nowMs: nineMs, zone: .utc) else {
        Issue.record("the dose was not taken"); return
    }
    #expect(taken.itemReceipts.map(\.lotCountedShort) == [1.5])
    #expect(try await left(store, "a") == 0)
    #expect(try await store.takeBack(doses: taken.itemReceipts.map(\.doseId), nowMs: nineMs + 1) == .done)
    #expect(try await left(store, "a") == 1)

    // A card that showed no vial takes the dose from none, though one is open now.
    #expect(try await take([card.slotKey], store) != nil)
    #expect(try await left(store, "a") == 1)
    #expect(try await left(store, "b") == 10)
}

@Test func aStackIsTakenAndUndoneAsOne() async throws {
    let store = try emptyStore()
    try await store.saveInventoryLot(try vial("fresh"))
    try await store.upsertSchedule(try schedule("inj", "tirzepatide_sc", 2.5, .mg, route: .subcutaneous))
    try await store.upsertSchedule(try schedule("under", "l_theanine", 200, .mg, route: .sublingual, form: .extendedBimodal))
    try await store.upsertSchedule(try schedule("tonight", "melatonin_ir", 3, .mg, route: .oral, hour: 22))
    let due = try await DoseDueSlots.resolve(store: store, nowSec: nine, zone: .utc)
    let now = due.split(nowSec: nine).now.flatMap(\.doses)
    #expect(now.map(\.scheduleId) == ["inj", "under"])

    let receipt = try #require(try await take(now.map(\.slotKey), store, lots: shown(now)))
    #expect(receipt.itemReceipts.count == 2)
    #expect(try await left(store, "fresh") == 7.5)
    // The schedule's own route and form, not the compound's usual ones.
    let under = try #require(try await store.listAllDoses().first { $0.scheduleId == "under" })
    #expect(under.route == .sublingual && under.formulation == .extendedBimodal)
    #expect(try await store.listAllDoses().count == 2)

    #expect(try await store.takeBack(doses: receipt.itemReceipts.map(\.doseId), nowMs: nineMs + 60_000) == .done)
    #expect(try await store.listAllDoses().isEmpty)
    #expect(try await left(store, "fresh") == 10)
    #expect(try await DoseDueSlots.resolve(store: store, nowSec: nine, zone: .utc).due.count == 3)
}

@Test func choosingNoVialDrawsNone() async throws {
    let store = try emptyStore()
    try await store.saveInventoryLot(try vial("fresh"))
    try await store.upsertSchedule(try schedule("inj", "tirzepatide_sc", 2.5, .mg, route: .subcutaneous))
    let slot = DoseDueSlots.slotKey(scheduleId: "inj", dayIso: "2026-03-08")
    #expect(try await take([slot], store, lots: ["inj": .notRecorded]) != nil)
    #expect(try await left(store, "fresh") == 10)
    #expect(try await take(["sched:inj:1999-01-01"], store) == nil)
}

// One slot holds one dose, whichever way it is saved and whatever filled it, and Take stores what the card showed (K006).

private func event(_ id: String, _ mg: Double = 100, slot: String? = nil, of schedule: String = "coffee", at takenAt: Int64 = nine) throws -> DoseEvent {
    try DoseEvent(id, "caffeine", "Caffeine", mg, takenAt, 5, doseAmount: mg, doseUnit: .mg, route: .oral,
                  scheduleId: slot == nil ? nil : schedule, sourceKind: slot == nil ? .manual : .schedule, externalRefId: slot, utcOffsetSeconds: 0)
}

@Test func aDoseLoggedByHandMeanwhileClosesTheSlotToEveryWrite() async throws {
    let store = try emptyStore()
    try await store.upsertSchedule(try schedule("coffee", "caffeine", 100, .mg, route: .oral))
    let slot = "sched:coffee:2026-03-08"
    #expect(try await store.standing(ofSlot: slot, takenAtSec: nine, zone: .utc) == .open)
    // The due dose waits in a tray while the same dose is logged by hand.
    try await store.logDose(try event("by-hand", at: nine - 60))
    #expect(try await store.standing(ofSlot: slot, takenAtSec: nine, zone: .utc) == .filled(doseId: "by-hand"))

    let single = try await store.commitDoseWithReceipt(try event("tray", slot: slot), stackCaptureId: "a", commitUtcMs: nineMs, requestId: "a")
    #expect(single.status == "ALREADY_LOGGED" && single.insertedDoseIds == ["by-hand"])
    let item = try ScheduledDoseConfirmation(scheduleId: "coffee", slotKey: slot, doseEvent: try event("widget", slot: slot))
    let confirmed = try await store.confirmScheduledStackWithReceipts([item], commitUtcMs: nineMs)
    #expect(confirmed.status == "ALREADY_LOGGED" && confirmed.insertedDoseIds.isEmpty)
    let stack = await #expect(throws: DoseStackCommitError.self) {
        _ = try await store.commitDoseStackWithReceipt([try event("other", 5), try event("tray", slot: slot)], stackCaptureId: "b",
                                                       commitUtcMs: nineMs, requestId: "b")
    }
    #expect(stack?.refusal?.reason == .slotAlreadyLogged && stack?.index == 1)
    await #expect(throws: DoseStackCommitError.self) { try await store.logDose(try event("log", slot: slot)) }
    #expect(try await IntakeCommit.takeAsPrinted(slotKeys: [slot], store: store, nowMs: nineMs, zone: .utc) == .alreadyLogged)
    #expect(try await store.listAllDoses().map(\.id) == ["by-hand"])

    // Another dose cannot be given the slot by an edit either. The one that fills it can.
    try await store.logDose(try event("second", 50))
    await #expect(throws: DoseStackCommitError.self) { try await store.updateDose(try event("second", 50, slot: slot)) }
    try await store.updateDose(try event("by-hand", slot: slot, at: nine - 60))
    #expect(try await store.findDoseByExternalRef(slot)?.id == "by-hand")
}

@Test func twoDosesSavedTogetherAreBothStoredWhenOneIsForTheSlot() async throws {
    let store = try emptyStore()
    try await store.upsertSchedule(try schedule("coffee", "caffeine", 100, .mg, route: .oral))
    let slot = "sched:coffee:2026-03-08"
    let together = [try event("extra"), try event("due", slot: slot)]
    let first = try await store.commitDoseStackWithReceipt(together, stackCaptureId: "both", commitUtcMs: nineMs, requestId: "form")
    // The same tap again gets the first receipt.
    let second = try await store.commitDoseStackWithReceipt(together, stackCaptureId: "again", commitUtcMs: nineMs + 5, requestId: "form")
    #expect(second.status == "REPLAYED" && second.stackCaptureId == first.stackCaptureId && second.insertedDoseIds == first.insertedDoseIds)
    #expect(try await store.listAllDoses().map(\.id).sorted() == ["due", "extra"])
    #expect(try await store.standing(ofSlot: slot, takenAtSec: nine, zone: .utc) == .filled(doseId: "due"))
    // The same slot twice in one save stores neither.
    let tomorrow = "sched:coffee:2026-03-09"
    await #expect(throws: DoseStackCommitError.self) {
        _ = try await store.commitDoseStackWithReceipt([try event("x", slot: tomorrow), try event("y", slot: tomorrow)], stackCaptureId: "twice",
                                                       commitUtcMs: nineMs, requestId: "twice")
    }
    #expect(try await store.listAllDoses().count == 2)
}

@Test func takingADoseRefusesAnAmountTheCardDidNotShow() async throws {
    let store = try emptyStore()
    try await store.upsertSchedule(try schedule("coffee", "caffeine", 100, .mg, route: .oral))
    try await store.upsertSchedule(try schedule("tea", "l_theanine", 200, .mg, route: .oral))
    let cards = try await DoseDueSlots.resolve(store: store, nowSec: nine, zone: .utc).due
    let shown = Dictionary(uniqueKeysWithValues: cards.map { ($0.slotKey, ShownDose($0)) })
    // The schedule changes while the card is on screen.
    try await store.upsertSchedule(try schedule("coffee", "caffeine", 200, .mg, route: .oral))
    let refusal = await #expect(throws: DoseStackCommitError.self) {
        _ = try await IntakeCommit.takeDue(slotKeys: cards.map(\.slotKey), shown: shown, store: store, nowMs: nineMs, zone: .utc)
    }
    #expect(refusal?.refusal?.reason == .draftHashMismatch && refusal?.refusal?.compoundId == "caffeine")
    #expect(try await store.listAllDoses().isEmpty)
    try await store.upsertSchedule(try schedule("coffee", "caffeine", 100, .mg, route: .oral))
    guard case .committed(let receipt) = try await IntakeCommit.takeDue(slotKeys: cards.map(\.slotKey), shown: shown, store: store, nowMs: nineMs,
                                                                         zone: .utc) else { Issue.record("not taken"); return }
    #expect(receipt.itemReceipts.count == 2)
}

@Test func aDoseOfACompoundNobodyKnowsStopsTheWholeTake() async throws {
    let store = try emptyStore()
    try await store.upsertSchedule(try schedule("coffee", "caffeine", 100, .mg, route: .oral))
    try await store.upsertSchedule(try schedule("mystery", "mystery_tincture", 1, .mg, route: .oral))
    let refusal = await #expect(throws: DoseStackCommitError.self) {
        _ = try await IntakeCommit.takeAsPrinted(slotKeys: ["sched:coffee:2026-03-08", "sched:mystery:2026-03-08"], store: store, nowMs: nineMs, zone: .utc)
    }
    #expect(refusal?.refusal?.reason == .noCompound && refusal?.refusal?.compoundId == "mystery_tincture")
    #expect(try await store.listAllDoses().isEmpty)
}

@Test func aReceiptThatCannotBeReadIsNotNoReceipt() async throws {
    let store = try emptyStore()
    _ = try await store.commitDoseWithReceipt(try event("a"), stackCaptureId: "a", commitUtcMs: nineMs, requestId: "tap")
    try await store.saveRecovery("confirmReq:tap", payload: "{")
    await #expect(throws: BiohackStoreError.self) {
        _ = try await store.commitDoseWithReceipt(try event("b"), stackCaptureId: "b", commitUtcMs: nineMs, requestId: "tap")
    }
    #expect(try await store.listAllDoses().map(\.id) == ["a"])
}

@Test func aSaveWithNoRequestIdIsRefused() async throws {
    let store = try emptyStore()
    for id in ["", "  "] {
        await #expect(throws: PkInvalidArgument.self) {
            _ = try await store.commitDoseWithReceipt(try event("a"), stackCaptureId: "a", commitUtcMs: nineMs, requestId: id)
        }
        await #expect(throws: PkInvalidArgument.self) {
            _ = try await store.commitDoseStackWithReceipt([try event("a")], stackCaptureId: "a", commitUtcMs: nineMs, requestId: id)
        }
        await #expect(throws: PkInvalidArgument.self) { try await store.logDose(try event(id)) }
    }
    #expect(try await store.listAllDoses().isEmpty)
}

/// The schedule and the day are the same after each of these changes, and in all but one the number too. The card is still the old one.
@Test func aTakeStoresNoOtherDoseThanTheOneOnItsCard() async throws {
    func plan(_ compound: String = "caffeine", _ amount: Double = 100, _ unit: DoseUnit = .mg, route: Route = .oral, form: Formulation = .immediateRelease,
              at minute: Int = 480) throws -> DoseSchedule {
        try DoseSchedule(id: "s", compoundId: compound, startEpochSec: nine - 3 * 86_400,
                         steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(amount, unit), intervalHours: 24, durationDays: 90, targetLocalMin: minute)],
                         route: route, formulation: form)
    }
    let changes: [(String, DoseSchedule)] = [
        ("compound", try plan("l_theanine")), ("unit", try plan("caffeine", 0.1, .g)), ("route", try plan(route: .sublingual)),
        ("release form", try plan(form: .extendedBimodal)), ("time", try plan(at: 1_200)),
    ]
    for (name, changed) in changes {
        let store = try emptyStore()
        try await store.upsertSchedule(try plan())
        let card = try #require(try await DoseDueSlots.resolve(store: store, nowSec: nine, zone: .utc).due.first)
        try await store.upsertSchedule(changed)
        let now = try #require(try await DoseDueSlots.resolve(store: store, nowSec: nine, zone: .utc).due.first)
        #expect(now.slotKey == card.slotKey, "\(name)")
        let refusal = await #expect(throws: DoseStackCommitError.self, "\(name)") {
            _ = try await IntakeCommit.takeDue(slotKeys: [card.slotKey], shown: [card.slotKey: ShownDose(card)], store: store, nowMs: nineMs, zone: .utc)
        }
        #expect(refusal?.refusal?.reason == .draftHashMismatch, "\(name)")
        #expect(try await store.listAllDoses().isEmpty, "\(name)")
        guard case .committed = try await IntakeCommit.takeDue(slotKeys: [now.slotKey], shown: [now.slotKey: ShownDose(now)], store: store, nowMs: nineMs,
                                                               zone: .utc) else { Issue.record("\(name): the new card stores nothing"); return }
    }
}

/// Its vial is chosen in the app, so no single tap outside it takes an injection.
@Test func anInjectionIsNotTakenOutsideTheApp() async throws {
    let store = try emptyStore()
    try await store.upsertSchedule(try schedule("inj", "tirzepatide_sc", 2.5, .mg, route: .subcutaneous))
    let state = try await DoseDueSlots.resolve(store: store, nowSec: nine, zone: .utc)
    #expect(state.due.map(\.isTakeable) == [true] && state.takeable == nil)
}
