import GooseBiohack
import Testing
@testable import GooseiOS

@MainActor
struct VialPrecisionTests {
    private func lot(_ id: String, left: Double, unit: String = "mg") throws -> InventoryLot {
        try InventoryLot(id: id, compoundId: "semaglutide_sc", label: "Vial A", mode: .vialReconstitution,
                         initialAmount: 10, remainingAmount: left, unitLabel: unit, diluentMl: 2.5,
                         reconstitutedAtEpochSec: 1_766_100_000, expiresAtEpochSec: 1_768_000_000)
    }

    @Test func activeTwinsStayDistinctThroughQuickLogSelectionAndSupply() throws {
        let a = try lot("a", left: 4.8751), b = try lot("b", left: 4.8759)
        let lots = [a, b]
        #expect(GooseVialBench.name(a.id, a.label, among: [a]) == "Vial A")
        #expect(GooseVialBench.name(a.id, a.label, among: lots) == "Vial A (4.8751 mg left)")
        #expect(GooseVialBench.name(b.id, b.label, among: lots) == "Vial A (4.8759 mg left)")
        #expect(GooseFormatter.leftValue(a.remainingAmount, full: 10, unit: .mg).spoken == "4.8751 of 10 mg left")
        #expect(GooseFormatter.leftValue(b.remainingAmount, full: 10, unit: .mg).text == "4.8759 of 10 mg left")

        var dose = GooseQuickDoseDraft()
        dose.pickCompound(a.compoundId)
        dose.entry = DoseAmountEntry(text: "0.25", unit: .mg)
        dose.pickedRoute = .subcutaneous
        #expect(GooseQuickDoseDraft.vialWords(dose, vials: lots, listed: [], usable: 2) == "Choose a vial")
        dose.pickVial(b.id)
        #expect(GooseQuickDoseDraft.vialWords(dose, vials: [b, a], listed: [], usable: 2) == "Vial A (4.8759 mg left)")
        #expect(dose.selectedLotId == b.id)
        #expect(dose.amount == 0.25 && dose.unit == .mg)
        #expect(b.remainingAmount == 4.8759)
        dose.pickVial(nil)
        #expect(GooseQuickDoseDraft.vialWords(dose, vials: lots, listed: [], usable: 2) == "No vial")
    }

    @Test func smallBalancesKeepTheirUnitAndShortagesStayConservative() throws {
        let a = try lot("a", left: 0.004, unit: "IU"), b = try lot("b", left: 0.005, unit: "IU")
        #expect(GooseVialBench.name(a.id, a.label, among: [a, b]) == "Vial A (0.004 IU left)")
        #expect(GooseFormatter.vialBalance(1e-13, unit: .mg).text == "under 0.000000000001 mg")
        #expect(GooseFormatter.vialBalance(0, unit: .mg).text == "0 mg")
        #expect(GooseFormatter.amountLeft(0.2496, unit: .mg).text == "0.249 mg")
        #expect(GooseFormatter.moreThanLeft(dose: 0.3, unit: .mg, left: 0.2496, leftUnit: .mg) == "0.051 mg more than is left")
        #expect(GooseFormatter.moreThanLeft(dose: 1, unit: .mg, left: a.remainingAmount, leftUnit: .iu) == nil)
    }
}
