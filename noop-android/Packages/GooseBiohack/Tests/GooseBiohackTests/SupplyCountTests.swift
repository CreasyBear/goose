import Foundation
import GRDB
import Testing
@testable import GooseBiohack

// What is left is counted once (K028): by the vials, and by hand for what has no vial. Each test runs on the real store, and
// breaks when a second number for the same thing comes back.

private let compound = "bpc_157"
private let now = fixedClock()
private let day: Int64 = 86_400

private func newStore() throws -> SqliteBiohackStore { try SqliteBiohackStore(path: nil, zone: storeZone, clock: fixedClock) }

/// 10 mg in 2 mL.
@discardableResult
private func mix(_ store: SqliteBiohackStore, _ label: String, at sec: Int64 = now - day, closing: Bool = false) async throws -> InventoryLot {
    try await store.reconstituteAndActivateVial(try ReconstituteVialInput(
        compoundId: compound, label: label, vialMg: 10, diluentMl: 2, targetDoseAmount: 0.25, targetDoseUnit: .mg, shelfLifeDays: 28,
        route: .subcutaneous, reconstitutedAtEpochSec: sec, deactivatePreviousLots: closing)).lot
}

private func injection(_ id: String, _ mg: Double, vial: String?) throws -> DoseEvent {
    try DoseEvent(id, compound, "BPC-157", mg, now, 4, doseAmount: mg, doseUnit: .mg, route: .subcutaneous, utcOffsetSeconds: 36_000, lotId: vial)
}

private func capsules(_ id: String, mg: Double, preset: String? = "cap") throws -> DoseEvent {
    try DoseEvent(id, compound, "BPC-157", mg, now, 4, doseAmount: mg, doseUnit: .mg, route: .oral, utcOffsetSeconds: 36_000, presetId: preset)
}

private func preset(_ id: String, _ mode: PkPresetMode, holds mg: Double, count: Double = 1) throws -> PkPreset {
    try PkPreset(id: id, compoundId: compound, label: id, mode: mode, unitStrengthMg: mg, defaultCountOrDose: count, unit: .mg)
}

private func left(_ store: SqliteBiohackStore, _ id: String = compound) async throws -> SupplyAmount? {
    let one = try await store.getInventory(id)
    // The list and the one say the same.
    let listed = try await store.listInventory().filter { $0.compoundId == id }
    #expect(listed == [one].compactMap { $0 })
    return one.map { SupplyAmount(amount: $0.remainingAmount, unit: $0.unitLabel) }
}

private func mg(_ amount: Double) -> SupplyAmount { SupplyAmount(amount: amount, unit: "mg") }
private func pieces(_ amount: Double) -> SupplyAmount { SupplyAmount(amount: amount, unit: "capsules") }

/// Mixed at 04:30, with the clocks going back before its last day. 28 times 24 hours end at 03:30, which is still the day before.
@Test func aVialExpiresAtTheSameTimeOfTheDayItWasMixed() async throws {
    let london = PkZone.timeZone(TimeZone(identifier: "Europe/London")!), mixed = PkLocalDate(iso: "2026-10-10")!.atStartOfDay(london) + 4 * 3_600 + 1_800
    let store = try SqliteBiohackStore(path: nil, zone: london, clock: { mixed })
    let vial = try await mix(store, "Vial A", at: mixed), expires = try #require(vial.expiresAtEpochSec)
    #expect(vial.lastDayIso == "2026-11-07" && DoseDueSlots.logicalDay(nowSec: expires, zone: london).description == "2026-11-07")
    #expect(expires - mixed == 28 * day + 3_600)
}

@Test func whatIsLeftIsWhatTheOpenVialsHold() async throws {
    let store = try newStore()
    let first = try await mix(store, "First")
    // SUPPLY-023: a dose from no vial takes from no vial, and no other number goes down for it.
    try await store.logDose(try injection("loose", 0.25, vial: nil))
    #expect(try await left(store) == mg(10))
    #expect(try await store.capturedStock("loose").map { $0.1 } == nil)
    try await store.logDose(try injection("d", 0.25, vial: first.id))
    #expect(try await left(store) == mg(9.75))
    let second = try await mix(store, "Second", at: now)
    #expect(try await left(store) == mg(19.75))
    #expect(try await store.deleteDose("d"))
    #expect(try await store.deleteDose("loose"))
    #expect(try await left(store) == mg(20))
    // A vial that is closed or deleted is not in it.
    try await store.saveInventoryLot(first.closed(atEpochSec: now))
    #expect(try await left(store) == mg(10))
    #expect(try await store.deleteInventoryLot(second.id))
    #expect(try await left(store) == mg(0))
    #expect(try await store.deleteInventoryLot(first.id))
    #expect(try await left(store) == nil)
}

@Test func aCountFromAnOlderBuildIsNotReadBesideTheVials() async throws {
    let store = try newStore()
    // Version 6 wrote a count in mg when it mixed a vial, and a dose from no vial took from it.
    try await store.upsertInventory(try PkInventoryItem(compoundId: compound, unitLabel: "mg", remainingAmount: 10, updatedAtEpochSec: now - day))
    try await store.logDose(try injection("old", 0.2, vial: nil))
    #expect(try await left(store) == mg(9.8))
    let vial = try await mix(store, "Vial")
    #expect(try await left(store) == mg(10))
    // That dose can still be changed and deleted, and the vials do not move for it.
    try await store.updateDose(try injection("old", 0.5, vial: nil))
    #expect(try await store.deleteDose("old"))
    #expect(try await left(store) == mg(10))
    // It is no one's own count, so it does not come back when the vial goes.
    #expect(try await store.deleteInventoryLot(vial.id))
    #expect(try await left(store) == nil)
}

@Test func aCountThatWasTypedOutlastsTheVials() async throws {
    let store = try newStore()
    try await store.upsertInventory(try PkInventoryItem(compoundId: compound, unitLabel: "mg", remainingAmount: 30, updatedAtEpochSec: now - 2 * day))
    let vial = try await mix(store, "Vial")
    #expect(try await left(store) == mg(10))
    #expect(try await store.deleteInventoryLot(vial.id))
    #expect(try await left(store) == mg(30))
}

@Test func mixingAVialLeavesTheCapsulesAlone() async throws {
    let store = try newStore()
    try await store.upsertPreset(try preset("cap", .capsuleTablet, holds: 0.5, count: 2))
    try await store.upsertInventory(try PkInventoryItem(compoundId: compound, unitLabel: "capsules", remainingAmount: 60, lowThreshold: 10))
    // SUPPLY-034: two capsules are two, and come back as two.
    try await store.logDose(try capsules("two", mg: 1))
    #expect(try await left(store) == pieces(58))
    #expect(try await store.deleteDoseForUndo("two", operationId: "op"))
    #expect(try await left(store) == pieces(60))
    #expect(try await store.restoreDeletedDose("two", operationId: "op"))
    #expect(try await left(store) == pieces(58))

    // SUPPLY-046: a new vial leaves the count and its alert as they were, and earlier doses can still be edited and deleted.
    let vial = try await mix(store, "Vial")
    #expect(try await left(store) == pieces(58))
    #expect(try await store.getInventory(compound)?.lowThreshold == 10)
    try await store.updateDose(try capsules("two", mg: 1.5))
    #expect(try await left(store) == pieces(57))
    // A dose from the vial takes no capsule. Moved to the capsules, it gives the vial back what it took.
    try await store.logDose(try injection("shot", 0.5, vial: vial.id))
    #expect(try await left(store) == pieces(57))
    #expect(try await store.getInventoryLot(vial.id)?.remainingAmount == 9.5)
    try await store.updateDose(try capsules("shot", mg: 0.5), presentKeys: ["doseAmount", "doseUnit", "doseMg", "route", "lotId", "presetId"])
    #expect(try await left(store) == pieces(56))
    #expect(try await store.getInventoryLot(vial.id)?.remainingAmount == 10)
    #expect(try await store.deleteDose("shot"))
    #expect(try await store.deleteDose("two"))
    #expect(try await left(store) == pieces(60))
}

@Test func aSecondNumberForTheVialsIsRefused() async throws {
    let store = try newStore()
    try await mix(store, "Vial")
    for unit in ["mg", "mL", "doses", "shots"] {
        await #expect(throws: PkInvalidArgument.self, "\(unit)") {
            try await store.upsertInventory(try PkInventoryItem(compoundId: compound, unitLabel: unit, remainingAmount: 8))
        }
    }
    #expect(try await left(store) == mg(10))
    // There is no count to remove, and nothing says that one was.
    #expect(try await !store.deleteInventory(compound))
    try await store.upsertInventory(try PkInventoryItem(compoundId: compound, unitLabel: "capsules", remainingAmount: 8))
    #expect(try await left(store) == pieces(8))
    #expect(try await store.deleteInventory(compound))
    #expect(try await left(store) == mg(10))
}

@Test func aDoseTakesAsManyPiecesAsWereTaken() throws {
    let presets = [try preset("cap", .capsuleTablet, holds: 500, count: 2), try preset("tab", .capsuleTablet, holds: 0.4),
                   try preset("pen", .clickPen, holds: 0.1, count: 5)]
    func taken(_ mg: Double, of preset: String?, from unit: String, unknown: Bool = false) throws -> Double? {
        var dose = try capsules("d", mg: mg, preset: preset)
        dose.doseUnknown = unknown
        return BiohackStoreValidation.computeInventoryDecrement(dose, try PkInventoryItem(compoundId: compound, unitLabel: unit, remainingAmount: 60),
                                                                presets)?.amount
    }
    #expect(try taken(1_000, of: "cap", from: "capsules") == 2)
    #expect(try taken(250, of: "cap", from: "Tablets") == 0.5)
    // 1.2 / 0.4 is not 3 to a computer, and the last three tablets have to leave none.
    #expect(try taken(1.2, of: "tab", from: "tablets") == 3)
    // Where nobody said what one holds, nobody knows how many were taken. What a pen gives for a click is not what a pen holds.
    #expect(try taken(1_000, of: nil, from: "capsules") == nil)
    #expect(try taken(1_000, of: "cap", from: "capsules", unknown: true) == nil)
    #expect(try taken(0.5, of: "pen", from: "pens") == nil)
    // Two capsules are one dose, and so is an amount that nobody recorded.
    #expect(try taken(1_000, of: "cap", from: "doses") == 1)
    #expect(try taken(1_000, of: "cap", from: "doses", unknown: true) == 1)
    // A measure is never made up.
    #expect(try taken(0.5, of: "pen", from: "clicks") == 5)
    #expect(try taken(0.5, of: nil, from: "clicks") == nil)
    #expect(try taken(0.5, of: nil, from: "mL") == nil)
}

/// A dose that nobody can measure takes a number off no count: the count says that it may be off, until someone counts again.
@Test func aDrawThatNobodyKnowsIsSaidAndNotGuessed() async throws {
    let store = try newStore()
    try await store.upsertInventory(try PkInventoryItem(compoundId: compound, unitLabel: "capsules", remainingAmount: 60))
    #expect(try await store.supplyNotes() == SupplyNotes())
    // 1 mg, and nobody said what one capsule holds.
    try await store.logDose(try capsules("loose", mg: 1, preset: nil))
    #expect(try await left(store) == pieces(60))
    #expect(try await store.supplyNotes().compound(compound) == .mayBeOff)
    #expect(try await store.deleteDoseForUndo("loose", operationId: "op"))
    #expect(try await left(store) == pieces(60))
    #expect(try await store.supplyNotes() == SupplyNotes())
    #expect(try await store.restoreDeletedDose("loose", operationId: "op"))
    #expect(try await store.supplyNotes().compound(compound) == .mayBeOff)
    // With the preset the dose says how many it took.
    try await store.upsertPreset(try preset("cap", .capsuleTablet, holds: 0.5, count: 2))
    try await store.updateDose(try capsules("loose", mg: 1))
    #expect(try await left(store) == pieces(58))
    #expect(try await store.supplyNotes() == SupplyNotes())
    // Counted again.
    try await store.logDose(try capsules("again", mg: 1, preset: nil))
    try await store.upsertInventory(try PkInventoryItem(compoundId: compound, unitLabel: "capsules", remainingAmount: 55))
    #expect(try await store.supplyNotes() == SupplyNotes())

    // The same for a vial, and for what the open vials hold together.
    let shelf = try newStore(), vial = try await mix(shelf, "Vial")
    var unknown = try injection("d", 0, vial: vial.id)
    unknown.doseUnknown = true
    try await shelf.logDose(unknown)
    #expect(try await left(shelf) == mg(10))
    #expect(try await shelf.supplyNotes() == SupplyNotes(compounds: [compound: .mayBeOff], vials: [vial.id: .mayBeOff]))
    try await shelf.saveInventoryLot(try vial.with(remainingAmount: 9.5))
    #expect(try await shelf.supplyNotes() == SupplyNotes())
    // The backup says it as well.
    unknown.id = "e"
    try await shelf.logDose(unknown)
    let other = try newStore()
    _ = try await other.importBackupJson(try await shelf.exportBackupJson(nowMs: now * 1_000))
    #expect(try await other.supplyNotes().vials == [vial.id: .mayBeOff])
}

/// The builds from before the captures kept no record of what a dose took. Nothing goes back for one: it would be a guess, and a count that
/// was typed after the dose would be one too high.
@Test func aDoseFromBeforeTheCapturesGivesNothingBack() async throws {
    let store = try newStore(), vial = try await mix(store, "Vial")
    try await store.upsertInventory(try PkInventoryItem(compoundId: compound, unitLabel: "capsules", remainingAmount: 60))
    for id in ["deleted", "edited"] {
        let payload = try BiohackJsonCodec.encodeDose(try capsules(id, mg: 1, preset: nil))
        try await store.writer.write { db in
            try db.execute(sql: "INSERT INTO dose_logs (id, takenAt, payload) VALUES (?, ?, ?)", arguments: [id, now, payload])
        }
    }
    #expect(try await store.deleteDose("deleted"))
    #expect(try await left(store) == pieces(60))
    // Moved to a vial it draws from there, and still gives no capsule back.
    try await store.updateDose(try injection("edited", 1, vial: vial.id))
    #expect(try await left(store) == pieces(60))
    #expect(try await store.getInventoryLot(vial.id)?.remainingAmount == 9)
}

@Test func aCountInAUnitThatCannotMeasureTheCompoundIsRefused() async throws {
    let store = try newStore()
    func save(_ id: String, _ unit: String, _ amount: Double = 100) async throws {
        try await store.upsertInventory(try PkInventoryItem(compoundId: id, unitLabel: unit, remainingAmount: amount))
    }
    for (id, unit) in [("l_theanine", "mL"), ("l_theanine", "IU"), ("l_theanine", "units"), ("vitamin_d3", "mg"), ("l_theanine", "clicks")] {
        let refusal = await #expect(throws: PkInvalidArgument.self, "\(id) in \(unit)") { try await save(id, unit) }
        #expect(refusal?.message.contains(unit) == true)
        #expect(try await store.getInventory(id) == nil)
    }
    for (id, unit) in [("l_theanine", "g"), ("l_theanine", "doses"), ("vitamin_d3", "IU"), ("vitamin_d3", "drops"), ("kava", "mL")] {
        try await save(id, unit)
        #expect(try await store.supplyNotes().compound(id) == nil, "\(id) in \(unit)")
    }
    // A bottle whose preset says how strong it is can be counted in mL.
    try await store.upsertPreset(try PkPreset(id: "bottle", compoundId: "caffeine", label: "Bottle", mode: .vialReconstitution, vialMg: 1_000,
                                              diluentMl: 100, defaultCountOrDose: 50, unit: .mg))
    try await save("caffeine", "mL")
    #expect(try await store.supplyNotes().compound("caffeine") == nil)

    // One that is stored so already is left as it is, and says that no dose moves it. A new amount needs a unit that fits.
    try await store.writer.write { db in
        try db.execute(sql: "INSERT INTO pk_inventory (compound_id, unit_label, remaining_amount, low_threshold, updated_at) VALUES ('creatine', 'mL', 80, 0, 1)")
    }
    #expect(try await store.supplyNotes().compound("creatine") == .cannotFollow)
    try await store.logDose(try DoseEvent("c", "creatine", "Creatine", 5_000, now, 3, doseAmount: 5, doseUnit: .g, utcOffsetSeconds: 36_000))
    #expect(try await left(store, "creatine") == SupplyAmount(amount: 80, unit: "mL"))
    let refusal = await #expect(throws: PkInvalidArgument.self) { try await save("creatine", "mL", 70) }
    #expect(refusal?.isForTheUser == true && refusal?.message.contains("Count it in g") == true)
    try await store.upsertInventory(try PkInventoryItem(compoundId: "creatine", unitLabel: "mL", remainingAmount: 80, lowThreshold: 5))
    #expect(try await store.supplyNotes().compound("creatine") == .cannotFollow)
    try await save("creatine", "g", 70)
    #expect(try await store.supplyNotes().compound("creatine") == nil)
}

/// 2000 IU of vitamin D3 were frozen into a trial as 2000 mg.
@Test func aTrialKeepsItsDoseInTheUnitOfItsCompound() async throws {
    let store = try newStore()
    func plan(_ id: String, _ compound: String, _ dose: Double, _ unit: DoseUnit) throws -> TrialRecord {
        try Nof1ProtocolEngine.createFrozenTrial(
            trialId: id, hypothesisId: "H-1", hypothesisStatement: "", competingHypothesis: "", compound: compound, doseMg: dose, timingRule: "",
            primaryMetric: .hrvMs, expectedDirection: .increase, frozenAtEpochSec: now, doseUnit: unit)
    }
    let d3 = try #require(PkCompoundCatalog.findByIdOrAlias("vitamin_d3"))
    for name in [d3.id, d3.name] {
        await #expect(throws: PkInvalidArgument.self, "\(name)") { try await store.saveTrial(try plan("T-1", name, 2_000, .mg)) }
    }
    #expect(try await store.listTrials().isEmpty)
    let right = try plan("T-1", d3.name, 2_000, .iu)
    try await store.saveTrial(right)
    #expect(try await store.listTrials() == [right] && right.protocolSpec.dose?.exactText.hasSuffix("IU") == true)
    // A name that is no compound is a behaviour, and has no unit to check.
    try await store.saveTrial(try plan("T-2", "Cold shower", 1, .mg))
    // The plan is frozen: a phone that sends it back without its unit goes on with the trial and changes no dose of it.
    var later = try plan("T-1", d3.name, 2_000, .mg)
    later.state = .washout
    try await store.saveTrial(later)
    let stored = try await store.listTrials().first { $0.protocolSpec.trialId == "T-1" }
    #expect(stored?.protocolSpec == right.protocolSpec && stored?.state == .washout)
    // Nor has a trial of a compound that nobody gave a dose. It is stored and read without one.
    let none = try plan("T-3", d3.name, 0, .mg)
    try await store.saveTrial(none)
    #expect(none.protocolSpec.dose == nil)
    #expect(try await store.listTrials().contains(none))
}

/// A compound of the phone's own library, which the journal has not. An edit of its dose kept 40 mg of a compound that is measured in IU.
@Test func anEditChecksTheUnitOfACompoundThatOnlyThePhoneKnows() async throws {
    let store = try newStore(), own = try NewCompound(requestId: "own", name: "Own IU", unit: .iu, route: .oral, halfLifeHours: 6, usualAmount: 400).spec()
    func dose(_ amount: Double, _ unit: DoseUnit) throws -> DoseEvent {
        try DoseEvent("d", own.id, own.name, unit.family == .mass ? amount : 0, now, 6, doseAmount: amount, doseUnit: unit, utcOffsetSeconds: 36_000)
    }
    try await store.logDose(try dose(20, .mg))
    let refusal = await #expect(throws: DoseStackCommitError.self) { try await store.updateDose(try dose(40, .mg), presentKeys: nil, knownCompounds: [own]) }
    #expect(refusal?.refusal?.reason == .unitMismatch)
    #expect(try await store.getDoseById("d")?.doseAmount == 20)
    try await store.updateDose(try dose(400, .iu), presentKeys: nil, knownCompounds: [own])
    #expect(try await store.getDoseById("d")?.doseUnit == .iu)
    // Nothing of the library is stored by the way.
    #expect(try await store.listCustomCompounds().isEmpty)
    // Without it nobody can say, and the answer to the phone does.
    #expect(!BiohackStoreValidation.isKnown(own.id, customCompounds: []) && BiohackStoreValidation.isKnown(own.id, customCompounds: [own]))
}

@Test func aDoseCanBeTakenBackAfterItsVialWasClosed() async throws {
    let store = try newStore()
    let vial = try await mix(store, "Vial")
    let taken = try await store.commitDoseWithReceipt(try injection("d", 0.5, vial: vial.id), stackCaptureId: "cap", commitUtcMs: now * 1_000,
                                                        requestId: "cap")
    let changed = try await store.getInventoryLot(vial.id)
    try await store.saveInventoryLot(try #require(changed).closed(atEpochSec: now))
    // Nothing else holds the vial's number, so the vial takes the dose back where it is.
    #expect(try await store.undo(operationId: taken.operationId, nowMs: now * 1_000 + 60_000) == .done)
    let after = try #require(try await store.getInventoryLot(vial.id))
    #expect(after.remainingAmount == 10 && !after.isActiveDraw)
    #expect(try await left(store) == mg(0))
}
