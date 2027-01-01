import Foundation
import Testing
@testable import GooseBiohack

// The one answer for a vial that is being typed, and the one save for the vial and the dose it draws (SUPPLY-004 to 019).

private let perth = PkZone.fixed(offsetSec: 8 * 3_600)
private let day = PkLocalDate(iso: "2026-12-22")!
private let nine = day.atStartOfDay(perth) + 9 * 3_600

private func store() throws -> SqliteBiohackStore { try SqliteBiohackStore(path: nil, zone: perth, clock: { nine }) }

private func draft(_ amount: Double?, _ unit: DoseUnit = .mg, water: Double? = 2, dose: Double? = 0.25,
                   doseUnit: DoseUnit = .mg, vialId: String? = nil, name: String? = nil, left: Double? = nil,
                   days: Int? = 28) -> VialDraft {
    VialDraft(vialId: vialId, compoundId: "semaglutide_sc", name: name, amount: amount, unit: unit, diluentMl: water,
              leftByHand: left, dose: dose, doseUnit: doseUnit, mixedDayIso: day.description, useWithinDays: days)
}

@Test func theCoreAnswersEveryFigureOfTheVialForm() async throws {
    let store = try store()
    // 10 mg in 2 mL is 5 mg/mL; 0.25 mg of it is 0.05 mL, 5 units on a U-100 syringe, and the vial gives 40 such doses.
    let answer = try await store.vialDraft(draft(10), nowEpochSec: nine, zone: perth)
    #expect(answer.strengthPerMl == 5 && answer.unit == .mg)
    #expect(answer.draw.map { abs($0.milliliters - 0.05) < 1e-9 && abs($0.units - 5) < 1e-9 } == true)
    #expect(answer.dosesLeft?.count == 40 && answer.dosesLeft?.limit == .amount)
    #expect(answer.left == 10 && answer.drawn == 0 && answer.leastAmount == nil)
    #expect(answer.name == "Vial A" && answer.nameTakenBy == nil)
    #expect(answer.mixedDayIso == day.description && answer.lastDayIso == day.plusDays(28).description)
    #expect(answer.doseFrom == .own && answer.programCount == 0 && answer.missing.isEmpty)

    // A vial in IU: 5000 IU in 2 mL, 250 IU is 0.1 mL and 10 units. IU is never turned into a mass.
    let iu = try await store.vialDraft(draft(5_000, .iu, dose: 250, doseUnit: .iu), nowEpochSec: nine, zone: perth)
    #expect(iu.strengthPerMl == 2_500 && iu.unit == .iu)
    #expect(iu.draw.map { abs($0.units - 10) < 1e-9 } == true)

    // Without water there is no strength, no draw, and no mixed/use-by date on a dry vial, while its own dose count still works.
    let dry = try await store.vialDraft(draft(10, water: nil), nowEpochSec: nine, zone: perth)
    #expect(dry.strengthPerMl == nil && dry.draw == nil && dry.missing == [.water])
    #expect(dry.mixedDayIso == nil && dry.lastDayIso == nil)
    #expect(dry.dosesLeft?.count == 40 && dry.dosesLeft?.limit == .amount)
    let empty = try await store.vialDraft(VialDraft(), nowEpochSec: nine, zone: perth)
    #expect(empty.missing == [.compound, .amount, .water, .dose] && empty.name == "Vial A" && empty.dosesLeft == nil)
}

@Test func aSavedVialIsCorrectedAndSaysWhatWasAlreadyDrawn() async throws {
    let store = try store()
    let first = try await store.saveVial(draft(10), nowEpochSec: nine, zone: perth)
    #expect(first.label == "Vial A" && first.remainingAmount == 10 && first.strength?.perMl == 5)
    // Its dose is saved with it, under the same tap: one Undo takes back both.
    let undo = try #require(try await store.undoable(nowMs: nine * 1_000 + 1).first)
    #expect(undo.kind == "vial.added")
    #expect(try await store.listPresets(compoundId: nil).map(\.defaultCountOrDose) == [0.25])
    #expect(try await store.undo(operationId: undo.id, nowMs: nine * 1_000 + 2) == .done)
    #expect(try await store.listInventoryLots(compoundId: nil, activeOnly: false).isEmpty)
    #expect(try await store.listPresets(compoundId: nil).isEmpty)

    let saved = try await store.saveVial(draft(10), nowEpochSec: nine, zone: perth)
    // A dose of 1.5 mg goes out of it, as a logged dose does.
    try await store.saveVial(draft(10, vialId: saved.id, left: 8.5), nowEpochSec: nine, zone: perth)
    let after = try await store.vialDraft(draft(10, vialId: saved.id), nowEpochSec: nine, zone: perth)
    #expect(after.drawn == 1.5 && after.left == 8.5 && after.leastAmount == nil)
    // The full amount is corrected to 12 mg: what was drawn stays drawn.
    let bigger = try await store.vialDraft(draft(12, vialId: saved.id), nowEpochSec: nine, zone: perth)
    #expect(bigger.left == 10.5 && bigger.leftBefore == 8.5 && bigger.strengthPerMl == 6)
    // Cross-unit draft (10,000 µg on a 10 mg vial with 1.5 mg drawn): amounts are in draft unit (µg), strengthPerMl stays canonical mg/mL (or IU/mL).
    let inMcg = try await store.vialDraft(draft(10_000, .mcg, dose: 250, doseUnit: .mcg, vialId: saved.id), nowEpochSec: nine, zone: perth)
    #expect(inMcg.drawn == 1_500 && inMcg.left == 8_500 && inMcg.leftBefore == nil && inMcg.strengthPerMl == 5)
    #expect(try await store.vialDraft(draft(1_000, .mcg, vialId: saved.id), nowEpochSec: nine, zone: perth).leastAmount == 1_500)
    #expect(try await store.vialDraft(draft(8_500, .mcg, vialId: saved.id), nowEpochSec: nine, zone: perth).ask == .amountIsWhatIsLeft)
    // One below what was already drawn cannot be true, and the save says so.
    let tooLittle = try await store.vialDraft(draft(1, vialId: saved.id), nowEpochSec: nine, zone: perth)
    #expect(tooLittle.leastAmount == 1.5)
    await #expect(throws: PkInvalidArgument.self) { try await store.saveVial(draft(1, vialId: saved.id), nowEpochSec: nine, zone: perth) }
    // The amount typed is exactly what is left: the form asks whether the full vial held it.
    #expect(try await store.vialDraft(draft(8.5, vialId: saved.id), nowEpochSec: nine, zone: perth).ask == .amountIsWhatIsLeft)
}

@Test func aVialWithNoWaterIsSavedAndMixedLater() async throws {
    let store = try store()
    let dry = try await store.saveVial(draft(10, water: nil, dose: nil), nowEpochSec: nine, zone: perth)
    #expect(dry.diluentMl == nil && dry.strength == nil && dry.remainingAmount == 10)
    #expect(dry.reconstitutedAtEpochSec == nil && dry.expiresAtEpochSec == nil && dry.lastDayIso == nil)
    #expect(VialRule.isNotMixed(dry) && VialRule.inUse([dry], atSec: nine, zone: perth).open.isEmpty)

    // Mixed later at 02:30 (still inside the 04:00 logical day `day`) without passing mixedDayIso: stamped on `day`, never shifted back.
    let lateInLogicalDay = DoseDueSlots.logicalDayWindow(day, zone: perth).end - 5_400
    let mixed = try await store.saveVial(VialDraft(vialId: dry.id, diluentMl: 2, dose: 0.25, doseUnit: .mg),
                                         nowEpochSec: lateInLogicalDay, zone: perth)
    #expect(mixed.id == dry.id && mixed.strength?.perMl == 5 && mixed.label == dry.label && !VialRule.isNotMixed(mixed))
    #expect(mixed.reconstitutedAtEpochSec.map { DoseDueSlots.logicalDay(nowSec: $0, zone: perth) } == day)
    #expect(mixed.lastDayIso == day.plusDays(28).description)

    // Re-reading and re-saving keeps the exact logical day instead of drifting one day earlier.
    let readBack = try await store.vialDraft(VialDraft(vialId: mixed.id), nowEpochSec: lateInLogicalDay + 600, zone: perth)
    #expect(readBack.mixedDayIso == day.description && readBack.lastDayIso == day.plusDays(28).description && readBack.useWithinDays == 28)
    let resaved = try await store.saveVial(VialDraft(vialId: mixed.id, name: "Mixed Vial"), nowEpochSec: lateInLogicalDay + 600, zone: perth)
    #expect(resaved.reconstitutedAtEpochSec.map { DoseDueSlots.logicalDay(nowSec: $0, zone: perth) } == day)
}

@Test func aStrengthFarFromTheLastVialIsAskedAbout() async throws {
    let store = try store()
    let first = try await store.saveVial(draft(10), nowEpochSec: nine, zone: perth)
    // 5x difference (1 mg/mL vs 5 mg/mL) triggers `.farStrength`; 4x difference (1.25 mg/mL vs 5 mg/mL) does not.
    let far = try await store.vialDraft(draft(10, water: 10), nowEpochSec: nine, zone: perth)
    #expect(far.ask == .farStrength && far.compareWith?.vialId == first.id && far.compareWith?.strengthPerMl == 5)
    #expect(far.compareWith?.unitsPerDose.map { abs($0 - 5) < 1e-9 } == true)
    let fourTimes = try await store.vialDraft(draft(10, water: 8), nowEpochSec: nine, zone: perth)
    #expect(fourTimes.ask == .none && fourTimes.compareWith?.vialId == first.id)
    #expect(try await store.vialDraft(draft(10, water: 2), nowEpochSec: nine, zone: perth).ask == .none)

    // A second vial with a different strength does not make editing `first` compare against `second`: `first` compares against itself.
    let second = try await store.saveVial(draft(10, water: 4), nowEpochSec: nine + 60, zone: perth)
    let renameFirst = try await store.vialDraft(VialDraft(vialId: first.id, name: "Fridge"), nowEpochSec: nine + 120, zone: perth)
    #expect(renameFirst.compareWith?.vialId == first.id && renameFirst.compareWith?.strengthPerMl == 5 && renameFirst.ask == .none)
    let farEditFirst = try await store.vialDraft(VialDraft(vialId: first.id, diluentMl: 10), nowEpochSec: nine + 120, zone: perth)
    #expect(farEditFirst.compareWith?.vialId == first.id && farEditFirst.ask == .farStrength)

    // A name another vial has is reported and refused on save for both new and edited vials (never auto-numbered).
    let taken = try await store.vialDraft(draft(10, name: first.label), nowEpochSec: nine, zone: perth)
    #expect(taken.nameTakenBy == first.label)
    await #expect(throws: PkInvalidArgument.self) { try await store.saveVial(draft(10, name: first.label), nowEpochSec: nine, zone: perth) }
    await #expect(throws: PkInvalidArgument.self) { try await store.saveVial(draft(10, name: " vial a "), nowEpochSec: nine, zone: perth) }
    await #expect(throws: PkInvalidArgument.self) {
        try await store.saveVial(VialDraft(vialId: second.id, name: first.label), nowEpochSec: nine + 120, zone: perth)
    }
    #expect(try await store.getInventoryLot(second.id)?.label == "Vial B")
}

@Test func theDoseOfAProgramIsTheOneTheVialDraws() async throws {
    let store = try store()
    try await store.upsertSchedule(try DoseSchedule(
        id: "s", compoundId: "semaglutide_sc", startEpochSec: nine - 7 * 86_400,
        steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(0.5, .mg), intervalHours: 168, durationDays: 90)]))
    let answer = try await store.vialDraft(draft(10, dose: nil), nowEpochSec: nine, zone: perth)
    #expect(answer.doseFrom == .program && answer.dose == DoseQuantity(0.5, .mg) && answer.programCount == 1)
    #expect(answer.program?.scheduleId == "s")
    #expect(answer.dosesLeft?.count == 5 && answer.dosesLeft?.limit == .useBy)
    let longShelf = try await store.vialDraft(draft(10, dose: nil, days: 150), nowEpochSec: nine, zone: perth)
    #expect(longShelf.dosesLeft?.count == 20 && longShelf.dosesLeft?.limit == .amount)
    // What is typed on the form comes first.
    let typed = try await store.vialDraft(draft(10, dose: 0.25), nowEpochSec: nine, zone: perth)
    #expect(typed.doseFrom == .own && typed.dosesLeft?.count == 40 && typed.dosesLeft?.limit == .amount)
}
