import Testing
@testable import GooseBiohack

// A vial is measured in its compound's unit (K035). IU has a strength of its own and never becomes a mass, on any way in or out.

private let noon: Int64 = 1_772_971_200  // 2026-03-08 12:00 UTC
private let hcg = PkCompoundSpec(
    id: "hcg", name: "HCG", category: .custom, defaultRoute: .subcutaneous, defaultFormulation: .immediateRelease, unitFamily: .activity,
    defaultDose: DoseQuantity(250, .iu), model: .bateman1Comp(.init(halfLifeHours: 36, timeToPeakHours: 6, bioavailability: 0.8)),
    provenance: PkProvenance(sourceTier: .userCustom, citation: "Personal note"), qualitativeNotes: "")

private func openStore() async throws -> SqliteBiohackStore {
    let store = try SqliteBiohackStore(path: nil, zone: .utc, clock: { noon })
    try await store.upsertCustomCompound(hcg)
    return store
}

private func input(_ compound: String, _ amount: DoseQuantity, dose: DoseQuantity) throws -> ReconstituteVialInput {
    try ReconstituteVialInput(compoundId: compound, label: "Vial", amount: amount, diluentMl: 2, targetDoseAmount: dose.amount,
                              targetDoseUnit: dose.unit, shelfLifeDays: 28, route: .subcutaneous, reconstitutedAtEpochSec: noon - 86_400)
}

private func draft(_ compound: String, _ amount: Double, _ unit: DoseUnit, lot: String) -> PendingDoseDraft {
    PendingDoseDraft(requestId: "r", compoundId: compound, compoundName: "", amount: .known(value: amount, unit: unit), route: .subcutaneous,
                     formulation: .immediateRelease, lot: .confirmed(lotId: lot, presetId: nil, source: .userPicked))
}

@Test func fiveThousandIUInTwoMillilitresIs2500IUPerMillilitre() async throws {
    let store = try await openStore()
    let mixed = try await store.reconstituteAndActivateVial(try input("hcg", DoseQuantity(5_000, .iu), dose: DoseQuantity(250, .iu)))
    // SUPPLY-005: 2500 IU/mL, and 250 IU is 10 units on the syringe.
    #expect(mixed.math.strength.perMl == 2_500 && mixed.math.strength.unit == .iu)
    #expect(mixed.math.drawMl == 0.1 && mixed.math.u100SyringeUnits == 10 && mixed.math.wholeDosesPerVial == 20)
    // No mg stands anywhere on the vial or on its preset.
    let vial = try #require(try await store.getInventoryLot(mixed.lot.id))
    #expect(vial.unitLabel == "IU" && vial.vialMg == nil && vial.concentrationMgPerMl == nil && vial.strength == mixed.math.strength)
    #expect(mixed.preset.vialMg == nil && mixed.preset.unitStrengthMg == nil && mixed.preset.concentrationMgPerMl == nil)
    #expect(mixed.preset.doseQuantity == DoseQuantity(250, .iu))
    #expect(try BiohackJsonCodec.decodeInventoryLot(try BiohackJsonCodec.encodeInventoryLot(vial)) == vial)

    let commit = try PendingDoseCommit.make(draft("hcg", 250, .iu, lot: vial.id), lots: [vial], nowMs: noon * 1_000, zone: .utc,
                                            customCompounds: [hcg]).get()
    let draw = try #require(commit.draw)
    #expect(draw.units == 10 && draw.milliliters == 0.1 && draw.concentrationMgPerMl == nil && draw.holds == DoseQuantity(250, .iu))
    // The words beside the button: units are marks on the syringe, and only the strength is in IU.
    let said = try #require(commit.savedDose.draw)
    #expect(said.value.text == "10 units" && said.strength?.text.contains("IU/mL") == true)

    // Counted in IU: what is left, and the doses left.
    try await store.logDose(try commit.event(tapMs: noon * 1_000))
    #expect(try await store.getInventoryLot(vial.id)?.remainingAmount == 4_750)
    let left = try #require(try await store.getInventory("hcg"))
    #expect(left.unitLabel == "IU" && left.remainingAmount == 4_750)
    let after = try #require(try await store.getInventoryLot(vial.id))
    #expect(try LotSupplyEvaluator.supply(lot: after, presets: [mixed.preset], schedules: [], history: SupplyHistory(doses: [], skippedSlotKeys: []),
                                          nowEpochSec: noon, zone: .utc).dosesLeft?.count == 19)
    let logged = try #require(try await store.listAllDoses().first)
    #expect(try await store.deleteDose(logged.id))
    #expect(try await store.getInventoryLot(vial.id)?.remainingAmount == 5_000)
}

@Test func iUAndMilligramsNeverMeasureEachOther() async throws {
    let store = try await openStore()
    let inIU = try await store.reconstituteAndActivateVial(try input("hcg", DoseQuantity(5_000, .iu), dose: DoseQuantity(250, .iu))).lot
    let inMg = try await store.reconstituteAndActivateVial(try input("bpc_157", DoseQuantity(5_000, .mcg), dose: DoseQuantity(250, .mcg))).lot
    #expect(inMg.vialMg == 5 && inMg.unitLabel == "mg" && inMg.concentrationMgPerMl == 2.5)

    // SUPPLY-006: refused with a reason, and no draw is worked out. Also when the phone has no presets to pass.
    let wrong: [(compound: String, unit: DoseUnit, vial: InventoryLot)] = [("hcg", .mg, inIU), ("hcg", .mcg, inIU), ("bpc_157", .iu, inMg)]
    for (compound, unit, vial) in wrong {
        #expect(PendingSyringeDraw(DoseQuantity(1, unit), from: vial) == nil, "\(compound) \(unit)")
        #expect(VialRule.answer(vial, compoundId: compound, quantity: DoseQuantity(1, unit), route: .subcutaneous, atSec: noon, presets: nil, zone: .utc)
            == .refuses(.unitMismatch), "\(compound) \(unit)")
        let checked = PendingDoseCommit.make(draft(compound, 1, unit, lot: vial.id), lots: [vial], nowMs: noon * 1_000, zone: .utc,
                                             customCompounds: [hcg])
        guard case .failure(let blocked) = checked else {
            Issue.record("\(compound) in \(unit) was not refused")
            continue
        }
        #expect(blocked.refusals.map(\.reason) == [.unitMismatch])
        let dose = try DoseEvent("wrong", compound, compound, unit.family == .mass ? DoseQuantity(1, unit).toCanonical() : 0, noon, 4,
                                 doseAmount: 1, doseUnit: unit, route: .subcutaneous, utcOffsetSeconds: 0, lotId: vial.id)
        await #expect(throws: DoseStackCommitError.self) { try await store.logDose(dose) }
        #expect(try await store.getInventoryLot(vial.id)?.remainingAmount == vial.initialAmount)
    }
}

@Test func aVialIsMixedInTheUnitOfItsCompound() async throws {
    let store = try await openStore()
    // The form offers these for the vial's amount, as for a dose.
    #expect(hcg.units() == [.iu] && PkCompoundCatalog.tirzepatideSC.units().contains(.mcg))
    await #expect(throws: PkInvalidArgument.self) {
        _ = try await store.reconstituteAndActivateVial(try input("hcg", DoseQuantity(5, .mg), dose: DoseQuantity(0.25, .mg)))
    }
    await #expect(throws: PkInvalidArgument.self) {
        _ = try await store.reconstituteAndActivateVial(try input("tirzepatide_sc", DoseQuantity(5_000, .iu), dose: DoseQuantity(250, .iu)))
    }
    #expect(try await store.listInventoryLots(compoundId: nil, activeOnly: false).isEmpty)
    #expect(try await store.listPresets(compoundId: nil).isEmpty)
    #expect(throws: PkInvalidArgument.self) { try input("hcg", DoseQuantity(5_000, .iu), dose: DoseQuantity(0.25, .mg)) }
    #expect(throws: PkInvalidArgument.self) { try input("hcg", DoseQuantity(2, .ml), dose: DoseQuantity(0.1, .ml)) }
    // A compound of the user's own says its unit, as HCG does here. One that is in neither list is taken at its word.
    let unknown = try await store.reconstituteAndActivateVial(try input("bpc_157", DoseQuantity(5_000, .iu), dose: DoseQuantity(250, .iu)))
    #expect(unknown.lot.unitLabel == "IU" && unknown.lot.remainingAmount == 5_000)
}
