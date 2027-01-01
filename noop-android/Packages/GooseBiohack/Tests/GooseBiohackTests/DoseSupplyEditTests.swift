import Testing
@testable import GooseBiohack

// An edited dose moves its vial by the difference (DOSES-087), and what is left of its compound with it. It gives the corrected
// amount back when it is deleted (DOSES-089).

private let compound = "bpc_157"
private let logged: Int64 = 1_760_000_000

/// A 10 mg vial made up with 2 mL: 5 mg/mL.
private func vial(_ id: String, remaining: Double = 10, updatedAt: Int64 = logged) throws -> InventoryLot {
    try InventoryLot(id: id, compoundId: compound, label: id, mode: .vialReconstitution, initialAmount: 10, remainingAmount: remaining,
                     unitLabel: "mg", vialMg: 10, diluentMl: 2, isActiveDraw: true, updatedAtEpochSec: updatedAt)
}

private func injection(_ id: String, _ amount: Double, _ unit: DoseUnit = .mg, lot: String? = "vial-a") throws -> DoseEvent {
    let quantity = DoseQuantity(amount, unit)
    return try DoseEvent(id, compound, "BPC-157", quantity.family == .mass ? quantity.toCanonical() : 0, logged, 4,
                         doseAmount: amount, doseUnit: unit, route: .subcutaneous, utcOffsetSeconds: 0, lotId: lot)
}

private func newStore() throws -> SqliteBiohackStore { try SqliteBiohackStore(path: nil, zone: .utc, clock: fixedClock) }

private func left(_ store: any BiohackStore, _ lot: String = "vial-a") async throws -> Double? {
    try await store.getInventoryLot(lot)?.remainingAmount
}

/// What is left of the compound, in every open vial together.
private func counter(_ store: any BiohackStore) async throws -> Double? {
    try await store.getInventory(compound)?.remainingAmount
}

@Test func changingAnAmountMovesTheVialByTheDifference() async throws {
    let store = try newStore()
    try await store.saveInventoryLot(try vial("vial-a"))
    try await store.saveInventoryLot(try vial("vial-b"))
    try await store.logDose(try injection("d", 2))
    #expect(try await left(store) == 8)
    #expect(try await counter(store) == 18)

    try await store.updateDose(try injection("d", 5))
    #expect(try await left(store) == 5)
    #expect(try await counter(store) == 15)

    // The same dose written in another unit is the same dose.
    try await store.updateDose(try injection("d", 5_000, .mcg))
    #expect(try await left(store) == 5)

    try await store.updateDose(try injection("d", 1.5))
    #expect(try await left(store) == 8.5)
    #expect(try await counter(store) == 18.5)

    // Deleting gives back what the edited dose took, and undoing the delete takes it again.
    #expect(try await store.deleteDoseForUndo("d", operationId: "op"))
    #expect(try await left(store) == 10)
    #expect(try await counter(store) == 20)
    #expect(try await store.restoreDeletedDose("d", operationId: "op"))
    #expect(try await left(store) == 8.5)
    #expect(try await counter(store) == 18.5)
}

@Test func anEditThatLeavesTheAmountAloneLeavesTheVialAlone() async throws {
    let store = try newStore()
    try await store.saveInventoryLot(try vial("vial-a"))
    try await store.logDose(try injection("d", 2))
    let before = try await store.getInventoryLot("vial-a")
    var moved = try injection("d", 2)
    moved.takenAtEpochSec = logged - 3_600
    moved.note = "left side"
    try await store.updateDose(moved)
    #expect(try await store.getInventoryLot("vial-a") == before)
}

@Test func markingTheAmountUnknownPutsTheVialBack() async throws {
    let store = try newStore()
    try await store.saveInventoryLot(try vial("vial-a"))
    try await store.logDose(try injection("d", 2))
    var unknown = try injection("d", 0)
    unknown.doseUnknown = true
    try await store.updateDose(unknown)
    #expect(try await left(store) == 10)
    #expect(try await store.deleteDose("d"))
    #expect(try await left(store) == 10)
}

@Test func changingTheVialReturnsOneAndDrawsTheOther() async throws {
    let store = try newStore()
    try await store.saveInventoryLot(try vial("vial-a"))
    try await store.saveInventoryLot(try vial("vial-b"))
    try await store.logDose(try injection("d", 2))
    try await store.updateDose(try injection("d", 3, lot: "vial-b"))
    #expect(try await left(store, "vial-a") == 10)
    #expect(try await left(store, "vial-b") == 7)
    #expect(try await store.deleteDose("d"))
    #expect(try await left(store, "vial-b") == 10)

    // A dose logged with no vial draws from one only once it is chosen.
    try await store.logDose(try injection("later", 1, lot: nil))
    #expect(try await left(store, "vial-a") == 10)
    try await store.updateDose(try injection("later", 1))
    #expect(try await left(store, "vial-a") == 9)
}

@Test func anEditNeverDrivesTheVialBelowZero() async throws {
    let store = try newStore()
    try await store.saveInventoryLot(try vial("vial-a", remaining: 3))
    try await store.logDose(try injection("d", 2))
    try await store.updateDose(try injection("d", 20))
    #expect(try await left(store) == 0)
    try await store.updateDose(try injection("d", 1))
    #expect(try await left(store) == 2)
}

/// A dose larger than what is there takes what is there, and gives back that and no more. A page that asks
/// about the vial is asked first. An edit does not ask, and so does a dose from no vial, because what was typed in is what was taken.
@Test func aDoseLargerThanWhatIsLeftGivesBackOnlyWhatItTook() async throws {
    let store = try newStore()
    try await store.saveInventoryLot(try vial("vial-a", remaining: 3))
    let refused = await #expect(throws: DoseStackCommitError.self) { _ = try await store.logDoseReturningChanged(try injection("new", 4), takenFromVial: false) }
    #expect(refused?.refusal?.reason == .lotTooSmall && refused?.refusal?.lotId == "vial-a")
    #expect(try await left(store) == 3)
    #expect(try await store.getDoseById("new") == nil)

    try await store.logDose(try injection("d", 2))
    try await store.updateDose(try injection("d", 20))
    #expect(try await left(store) == 0)
    #expect(try await store.deleteDoseForUndo("d", operationId: "op"))
    #expect(try await left(store) == 3)
    #expect(try await store.restoreDeletedDose("d", operationId: "op"))
    #expect(try await left(store) == 0)

    try await store.upsertInventory(try PkInventoryItem(compoundId: "caffeine", unitLabel: "mg", remainingAmount: 60))
    try await store.logDose(try makeDose("coffee", mg: 100))
    #expect(try await store.getInventory("caffeine")?.remainingAmount == 0)
    #expect(try await store.deleteDose("coffee"))
    #expect(try await store.getInventory("caffeine")?.remainingAmount == 60)
}

@Test func aCountTypedSinceTheDoseIsNotTouchedByAnEdit() async throws {
    let store = try newStore()
    try await store.upsertInventory(try PkInventoryItem(compoundId: "caffeine", unitLabel: "mg", remainingAmount: 500))
    try await store.logDose(try makeDose("d", mg: 100))
    try await store.upsertInventory(try PkInventoryItem(compoundId: "caffeine", unitLabel: "mg", remainingAmount: 450))
    try await store.updateDose(try makeDose("d", mg: 200))
    #expect(try await store.getInventory("caffeine")?.remainingAmount == 450)
}

@Test func correctingTheCompoundReturnsItsSupply() async throws {
    let store = try newStore()
    try await store.saveInventoryLot(try vial("vial-a"))
    try await store.saveInventoryLot(try vial("vial-b"))
    try await store.upsertInventory(try PkInventoryItem(compoundId: "caffeine", unitLabel: "mg", remainingAmount: 500))
    try await store.logDose(try injection("d", 2))
    try await store.updateDose(try DoseEvent("d", "caffeine", "Caffeine", 100, logged, 5, utcOffsetSeconds: 0))
    #expect(try await left(store) == 10)
    #expect(try await counter(store) == 20)
    #expect(try await store.getInventory("caffeine")?.remainingAmount == 400)
    #expect(try await store.deleteDose("d"))
    #expect(try await store.getInventory("caffeine")?.remainingAmount == 500)
    #expect(try await counter(store) == 20)
}

@Test func aVolumeTakesTheMassItHoldsFromTheVialAndCountsAsIt() async throws {
    // SUPPLY-043: 5 mg in 2 mL is 2.5 mg/mL, so 0.1 mL is 0.25 mg. Not one "unit" of 1 mg, and not a dose of 0 mg.
    let store = try newStore()
    try await store.saveInventoryLot(try InventoryLot(
        id: "vial-a", compoundId: compound, label: "a", mode: .vialReconstitution, initialAmount: 5, remainingAmount: 5, unitLabel: "mg",
        vialMg: 5, diluentMl: 2, isActiveDraw: true, updatedAtEpochSec: logged))
    try await store.logDose(try injection("d", 0.1, .ml))
    #expect(try await left(store) == 4.75)
    let saved = try #require(try await store.getDoseById("d"))
    #expect(saved.heldMg == 0.25 && saved.doseAmount == 0.1 && saved.doseUnit == .ml)
    // Sending the same dose again is a replay, not a different dose.
    try await store.logDose(try injection("d", 0.1, .ml))

    try await store.updateDose(try injection("d", 0.2, .ml))
    #expect(try await left(store) == 4.5)
    #expect(try await store.getDoseById("d")?.heldMg == 0.5)
    // Written as a mass it is one, and the vial follows.
    try await store.updateDose(try injection("d", 100, .mcg))
    #expect(try await left(store) == 4.9)
    #expect(try await store.getDoseById("d")?.heldMg == nil)
}

@Test func aVialOfUnknownStrengthNeverLosesAMadeUpMilligram() async throws {
    let unknown = try InventoryLot(
        id: "vial-a", compoundId: compound, label: "a", mode: .vialReconstitution, initialAmount: 5, remainingAmount: 5, unitLabel: "mg",
        isActiveDraw: true, updatedAtEpochSec: logged)
    let volume = try injection("d", 0.1, .ml)
    let store = try newStore()
    try await store.saveInventoryLot(unknown)
    // Another vial of the compound knows its strength. That says nothing about this one.
    try await store.upsertPreset(try PkPreset(id: "p", compoundId: compound, label: "b", mode: .vialReconstitution, vialMg: 10, diluentMl: 2,
                                              defaultCountOrDose: 1, unit: .mg))
    // Nobody can say what 0.1 mL of it holds, so that dose is not drawn from it (SUPPLY-055).
    let refused = await #expect(throws: DoseStackCommitError.self) { try await store.logDose(volume) }
    #expect(refused?.refusal?.reason == .unitMismatch && refused?.refusal?.lotId == "vial-a")
    #expect(try await left(store) == 5)
    #expect(try await store.getDoseById("d") == nil)
    try await store.logDose(try injection("e", 1))
    #expect(try await left(store) == 4)
    // One stored before the store asked still takes nothing, and has no mass.
    #expect(BiohackStoreValidation.computeLotDecrement(volume, unknown) == nil)
    #expect(BiohackStoreValidation.withHeldMass(volume, from: unknown).heldMg == nil)
    let known = try vial("v")
    #expect(BiohackStoreValidation.lotDraw(DoseQuantity(250, .mcg), known) == 0.25)
    #expect(BiohackStoreValidation.lotDraw(DoseQuantity(5, .iu), known) == nil)
}

@Test func aDoseInMillilitresGivesTheLevelOfTheMassItHeld() throws {
    let spec = PkCompoundCatalog.tirzepatideSC
    func level(_ dose: DoseEvent) throws -> Double? {
        guard case .systemicMass(let curve) = try PkEngine.evaluateCurve(
            compound: spec, doses: [try dose.toPkDoseInput()], startEpochSec: logged, endEpochSec: logged + 86_400, stepSec: 3_600)
        else { return nil }
        return curve.peakCanonical
    }
    func dose(_ mg: Double, _ amount: Double, _ unit: DoseUnit, lot: String?) throws -> DoseEvent {
        try DoseEvent("d", spec.id, spec.name, mg, logged, 120, doseAmount: amount, doseUnit: unit, route: .subcutaneous, lotId: lot)
    }
    let inMl = try level(try dose(2.5, 0.5, .ml, lot: "vial-a"))
    let inMg = try level(try dose(2.5, 2.5, .mg, lot: nil))
    #expect(inMl != nil && inMl == inMg)
    // A volume from no vial has no known mass, and is refused rather than read as one.
    #expect(throws: PkInvalidArgument.self) { try level(try dose(0, 0.5, .ml, lot: nil)) }
}

@Test func theCommitStoresExactlyTheMassTheStoreWouldWorkOut() async throws {
    let lot = try vial("vial-a")
    let commit = try PendingDoseCommit.make(
        PendingDoseDraft(requestId: "r", compoundId: compound, compoundName: "BPC-157", amount: .known(value: 0.1, unit: .ml),
                         route: .subcutaneous, formulation: .immediateRelease,
                         lot: .confirmed(lotId: "vial-a", presetId: nil, source: .userPicked)),
        lots: [lot], nowMs: logged * 1_000, zone: .utc).get()
    let event = try commit.event(tapMs: logged * 1_000)
    #expect(event.doseMg == 0.5 && event == BiohackStoreValidation.withHeldMass(event, from: lot))
}
