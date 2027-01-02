import Testing
@testable import GooseBiohack

// An amount the wearer typed is converted and written out without rounding (DOSES-008, DOSES-013, DOSES-100, DOSES-106).

@Test(arguments: [
    (0.125, DoseUnit.mg, "0.125 mg"), (0.001, .mg, "0.001 mg"), (250, .mcg, "250 µg"), (112.5, .mcg, "112.5 µg"),
    (1.125, .mg, "1.125 mg"), (2_000, .iu, "2000 IU"), (0.00001, .g, "0.00001 g"), (0.00000015, .g, "0.00000015 g"),
    (1e16, .iu, "10000000000000000 IU"), (100, .mg, "100 mg"), (0, .mg, "0 mg"),
    // What arithmetic left is no digit of the dose. A third of a milligram has all of its own.
    (0.44999999999999996, .mg, "0.45 mg"), (449.99999999999994, .mcg, "450 µg"), (1.0 / 3, .mg, "0.3333333333333333 mg"),
])
func anAmountIsWrittenOutInFull(amount: Double, unit: DoseUnit, text: String) {
    #expect(DoseQuantity(amount, unit).exactText == text)
}

/// A step without a name is called by its amount, with every digit, on every page.
@Test func aStepIsCalledByTheAmountThatWasTyped() {
    func step(_ label: String) -> TitrationStep {
        TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(112.5, .mcg), intervalHours: 24, durationDays: 7, label: label)
    }
    #expect(step(" ").shownLabel == "112.5 µg" && step("Start ").shownLabel == "Start")
}

@Test func convertingAnAmountKeepsItExact() throws {
    #expect(try DoseQuantity(250, .mcg).convertTo(.mg) == DoseQuantity(0.25, .mg))
    #expect(try DoseQuantity(0.07, .g).convertTo(.mg) == DoseQuantity(70, .mg))
    #expect(try DoseQuantity(1e-05, .g).convertTo(.mcg) == DoseQuantity(10, .mcg))
    // Every 0.001 mg up to 5 mg goes to µg as the whole number it is, and comes back as it was typed.
    for micrograms in 1...5_000 {
        let typed = DoseQuantity(Double(micrograms) / 1_000, .mg)
        let converted = try typed.convertTo(.mcg)
        #expect(converted.amount == Double(micrograms))
        #expect(try converted.convertTo(.mg) == typed)
    }
    #expect(throws: PkInvalidArgument.self) { try DoseQuantity(5, .mg).convertTo(.iu) }
}

@Test func anUnknownAmountIsNeverZero() throws {
    let unknown = try DoseEvent("u", "caffeine", "Caffeine", 0, 0, 5, doseUnknown: true)
    #expect(unknown.amountText == "amount not recorded")
    let cup = try DoseEvent("c", "coffee", "Coffee", 0, 0, 0, doseUnknown: true, journalQuantity: try JournalQuantity(amount: "1.5", unit: "cup"))
    #expect(cup.amountText == "1.5 cup")
    #expect(try DoseEvent("k", "caffeine", "Caffeine", 0.125, 0, 5).amountText == "0.125 mg")
}

@Test func takingADueDoseDoesNotStoreARoundedAmount() async throws {
    let now: Int64 = 1_772_971_200
    let store = try SqliteBiohackStore(path: nil, zone: .utc, clock: { now })
    try await store.upsertSchedule(try DoseSchedule(
        id: "s", compoundId: "melatonin_ir", startEpochSec: now - 86_400,
        steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(1.125, .mg), intervalHours: 24, durationDays: 90)]))
    let slot = DoseDueSlots.slotKey(scheduleId: "s", dayIso: "2026-03-08")
    _ = try await IntakeCommit.takeAsPrinted(slotKeys: [slot], store: store, nowMs: now * 1_000, zone: .utc)
    let stored = try #require(try await store.findDoseByExternalRef(slot))
    #expect(stored.doseAmount == 1.125 && stored.note == "1.125 mg")
}
