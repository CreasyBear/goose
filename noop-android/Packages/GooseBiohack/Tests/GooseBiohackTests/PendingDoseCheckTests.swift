import GRDB
import Testing
@testable import GooseBiohack

// What `PendingDoseCommit.make` refuses, and what it stores (DOSES-006, DOSES-009, DOSES-010, DOSES-018, DOSES-030).

private let noon: Int64 = 1_772_971_200  // 2026-03-08 12:00 UTC

private func draft(_ compound: String, _ amount: Double, _ unit: DoseUnit, route: Route = .oral, lot: String? = nil,
                   id: String = "r1") -> PendingDoseDraft {
    PendingDoseDraft(requestId: id, compoundId: compound, compoundName: compound, amount: .known(value: amount, unit: unit),
                     route: route, formulation: .immediateRelease,
                     lot: lot.map { IntakeLotDecision.confirmed(lotId: $0, presetId: nil, source: .userPicked) } ?? .notRecorded)
}

private func made(_ draft: PendingDoseDraft, lots: [InventoryLot] = [], now: Int64 = noon,
                  customs: [PkCompoundSpec] = []) throws -> PendingDoseCommit {
    try PendingDoseCommit.make(draft, lots: lots, nowMs: now * 1_000, zone: .utc, customCompounds: customs).get()
}

private func blockers(_ draft: PendingDoseDraft, lots: [InventoryLot] = []) -> [PendingDoseBlocker] {
    switch PendingDoseCommit.make(draft, lots: lots, nowMs: noon * 1_000, zone: .utc) {
    case .success: []
    case .failure(let error): error.blockers
    }
}

private func vial(remaining: Double) throws -> InventoryLot {
    try InventoryLot(id: "vial", compoundId: "bpc_157", label: "vial", mode: .vialReconstitution, initialAmount: 10,
                     remainingAmount: remaining, unitLabel: "mg", vialMg: 10, diluentMl: 2)
}

@Test func aDoseIsStoredInTheUnitItWasTypedIn() throws {
    let event = try made(draft("semaglutide_sc", 250, .mcg, route: .subcutaneous)).event(tapMs: noon * 1_000)
    #expect(event.doseAmount == 250 && event.doseUnit == .mcg)
    #expect(event.doseMg == 0.25)
}

/// A repeat copies the food, the form and the half-life of a dose that is not on the page. What the sentence says is what the dose keeps.
@Test func theSentenceNamesEverythingThatIsSavedAndIsNotTheDefault() throws {
    var plain = draft("semaglutide_sc", 0.25, .mg, route: .subcutaneous)
    #expect(try made(plain).alsoSaved.isEmpty && PendingDoseCommit.savedLines([try made(plain)]).count == 1)

    plain = PendingDoseDraft(requestId: plain.requestId, compoundId: plain.compoundId, compoundName: plain.compoundName,
                             amount: plain.amount, route: plain.route, formulation: .extendedBimodal, fedState: .fed,
                             lot: plain.lot, note: "left side", overrideHalfLifeHours: 150)
    let commit = try made(plain), event = try commit.event(tapMs: noon * 1_000)
    #expect(event.fedState == .fed && event.overrideHalfLifeHours == 150 && event.formulation == .extendedBimodal && event.note == "left side")
    let said = "extended release, with food, half-life 150 h for this dose, with a note"
    #expect(commit.sentence().contains(said) && commit.sentence().hasSuffix("now") && commit.spoken().contains(said))
    #expect(PendingDoseCommit.savedLines([commit]).last == "\(commit.compoundName): \(said)")

    plain = draft("bpc_157", 0.5, .mg, route: .subcutaneous, lot: "vial")
    #expect(try made(plain, lots: [try vial(remaining: 1)]).sentence().contains("from vial"))
}

@Test func aNowDoseAfterMidnightBelongsToTheDayBefore() throws {
    let halfPastOne = noon + 13 * 3_600 + 30 * 60  // 2026-03-09 01:30
    let event = try made(draft("caffeine", 100, .mg), now: halfPastOne).event(tapMs: halfPastOne * 1_000)
    #expect(event.takenAtEpochSec == halfPastOne)
    #expect(DoseDueSlots.logicalDay(nowSec: event.takenAtEpochSec, zone: .utc).description == "2026-03-08")
}

@Test func anIuCompoundRefusesAMassAndAMassCompoundRefusesIu() throws {
    #expect(blockers(draft("vitamin_d3", 2_000, .mg)) == [.unitMismatch])
    #expect(blockers(draft("caffeine", 100, .iu)) == [.unitMismatch])
    #expect(blockers(draft("vitamin_d3", 2_000, .iu)).isEmpty)
    // A volume of a compound in mg needs a vial that says how strong it is. A compound nobody has described is taken at its word.
    #expect(blockers(draft("semaglutide_sc", 0.1, .ml, route: .subcutaneous)) == [.unitMismatch])
    #expect(blockers(draft("mystery_drops", 5, .iu)).isEmpty)
    let event = try made(draft("vitamin_d3", 2_000, .iu)).event(tapMs: noon * 1_000)
    #expect(event.doseUnit == .iu && event.doseAmount == 2_000 && event.doseMg == 0)
}

@Test func aDoseBiggerThanTheVialIsRefusedInAnyUnit() throws {
    let lots = [try vial(remaining: 0.5)]
    func dose(_ amount: Double, _ unit: DoseUnit) -> [PendingDoseBlocker] {
        blockers(draft("bpc_157", amount, unit, route: .subcutaneous, lot: "vial"), lots: lots)
    }
    #expect(dose(0.5, .mg).isEmpty)
    #expect(dose(500, .mcg).isEmpty)
    #expect(dose(0.6, .mg) == [.lotTooSmall])
    // 0.1 mL at 5 mg/mL is the last 0.5 mg; 0.2 mL is twice what is there.
    #expect(dose(0.1, .ml).isEmpty)
    #expect(dose(0.2, .ml) == [.lotTooSmall])
}

@Test func aStackIsCheckedAgainstWhatItsOwnDosesLeave() throws {
    let lots = [try vial(remaining: 1)]
    let stack = try [0.6, 0.6, 0.4].enumerated().map {
        try made(draft("bpc_157", $0.element, .mg, route: .subcutaneous, lot: "vial", id: "r\($0.offset)"), lots: lots)
    }
    // Each fits the vial alone. Together the second does not, and the third fits what the first left.
    #expect(PendingDoseCommit.stackShortfalls(stack, lots: lots) == [1])
    #expect(PendingDoseCommit.stackShortfalls([stack[0], stack[2]], lots: lots).isEmpty)
}

@Test func anAmountFarAboveTheUsualIsAskedAbout() throws {
    // The catalogue's dose is the usual one until three have been logged. The unit it is typed in makes no difference.
    let library = try #require(PkCompoundCatalog.findByIdOrAlias("semaglutide_sc")).defaultDose
    func semaglutide(_ times: Double) throws -> PendingDoseCommit {
        try made(draft("semaglutide_sc", library.amount * times * 1_000, .mcg, route: .subcutaneous))
    }
    let asked = try #require(try semaglutide(PendingDoseCommit.largeDoseMultiple).largeAmount())
    #expect(asked.usual == library && asked.typed.unit == .mcg)
    #expect(try semaglutide(PendingDoseCommit.largeDoseMultiple - 0.1).largeAmount() == nil)
    #expect(try semaglutide(PendingDoseCommit.largeDoseMultiple).largeAmount(recent: [DoseQuantity(5, .mg), DoseQuantity(5, .mg)]) != nil)

    // Then it is the middle one of the last five. One slip among them hides nothing, and what came before them is over.
    let melatonin = try made(draft("melatonin_ir", 10, .mg))
    func taken(_ amounts: Double...) -> [DoseQuantity] { amounts.map { DoseQuantity($0, .mg) } }
    #expect(melatonin.largeAmount(recent: taken(10, 10, 10)) == nil)
    #expect(melatonin.largeAmount(recent: taken(1, 1, 300, 1, 1))?.usual == DoseQuantity(1, .mg))
    #expect(melatonin.largeAmount(recent: taken(10, 10, 10, 10, 1, 1, 1, 1, 1)) != nil)

    // Nothing says what is usual for an unknown compound until it has been logged, and a stored 0 says nothing.
    let mystery = try made(draft("mystery_drops", 500, .mg))
    #expect(mystery.largeAmount() == nil && mystery.largeAmount(recent: taken(0, 0, 0)) == nil)
    #expect(mystery.largeAmount(recent: taken(5, 5, 5))?.multiple == 100)
}

// MARK: An amount is in a unit that can measure its compound (K001)

private let drops = PkCompoundSpec(
    id: "drops", name: "Drops", category: .custom, defaultRoute: .oral, defaultFormulation: .immediateRelease, unitFamily: .activity,
    defaultDose: DoseQuantity(0, .iu), model: .homeostaticIntake(.init(refusalReason: "none")),
    provenance: PkProvenance(sourceTier: .userCustom, citation: "test"), qualitativeNotes: "")

private func event(_ id: String, _ compound: String, _ amount: Double, _ unit: DoseUnit, unknown: Bool = false, note: String = "",
                   lot: String? = nil) throws -> DoseEvent {
    let quantity = DoseQuantity(amount, unit)
    return try DoseEvent(id, compound, compound, quantity.family == .mass ? quantity.toCanonical() : 0, noon, 0, doseAmount: amount, doseUnit: unit,
                         route: lot == nil ? .oral : .subcutaneous, doseUnknown: unknown, note: note, utcOffsetSeconds: 0, lotId: lot)
}

@Test func theUnitsOfAFormDependOnTheCompoundAndItsVial() throws {
    let semaglutide = PkCompoundCatalog.semaglutideSC
    #expect(semaglutide.units() == [.mcg, .mg, .g] && PkCompoundCatalog.vitaminD3.units() == [.iu] && drops.units() == [.iu])
    func vial(water: Double?) throws -> InventoryLot {
        try InventoryLot(id: "v", compoundId: "Semaglutide_SC", label: "v", mode: .vialReconstitution, initialAmount: 10, unitLabel: "mg",
                         vialMg: 10, diluentMl: water)
    }
    #expect(semaglutide.units(from: try vial(water: 2)) == [.mcg, .mg, .g, .ml])
    // A vial of another compound, and one that does not say how strong it is, give no mL.
    #expect(PkCompoundCatalog.tirzepatideSC.units(from: try vial(water: 2)) == [.mcg, .mg, .g])
    #expect(semaglutide.units(from: try vial(water: nil)) == [.mcg, .mg, .g])
}

@Test func everyWriteRefusesAUnitThatCannotMeasureTheCompound() async throws {
    let store = try SqliteBiohackStore(path: nil, zone: .utc, clock: { noon })
    try await store.upsertCustomCompound(drops)
    let wrong = [try event("d3", "vitamin_d3", 2_000, .mg), try event("iu", "caffeine", 100, .iu), try event("ml", "semaglutide_sc", 0.1, .ml),
                 try event("own", "drops", 5, .mg)]
    for dose in wrong {
        let writes: [@Sendable () async throws -> Void] = [
            { try await store.logDose(dose) },
            { _ = try await store.commitDoseWithReceipt(dose, stackCaptureId: "one", commitUtcMs: noon * 1_000, requestId: "one") },
            { _ = try await store.commitDoseStackWithReceipt([dose], stackCaptureId: "all", commitUtcMs: noon * 1_000, requestId: "all") },
            { _ = try await store.logDoseStack(try StackRecipe(name: "Morning", signature: "m"), [dose]) },
            {
                let item = try ScheduledDoseConfirmation(scheduleId: "s", slotKey: "sched:s:2026-03-08", doseEvent: dose)
                _ = try await store.confirmScheduledStackWithReceipts([item], commitUtcMs: noon * 1_000)
            },
        ]
        for write in writes {
            let refusal = await #expect(throws: DoseStackCommitError.self) { try await write() }
            #expect(refusal?.refusal?.reason == .unitMismatch && refusal?.refusal?.unit == dose.doseUnit, "\(dose.id)")
        }
    }
    #expect(try await store.listAllDoses().isEmpty)
}

@Test func anAmountAddedLaterIsReadInTheCompoundsOwnUnit() async throws {
    let store = try SqliteBiohackStore(path: nil, zone: .utc, clock: { noon })
    try await store.upsertCustomCompound(drops)
    for compound in ["vitamin_d3", "drops"] {
        // A phone that does not know the unit of a dose with no amount sends mg.
        try await store.logDose(try event(compound, compound, 0, .mg, unknown: true))
        try await store.logDose(try event(compound, compound, 0, .mg, unknown: true))  // the same tap again
        var saved = try #require(try await store.getDoseById(compound))
        #expect(saved.doseUnit == .iu && saved.doseUnknown)
        saved.doseAmount = 2_000
        saved.doseUnknown = false
        try await store.updateDose(saved)
        #expect(try await store.getDoseById(compound).map { DoseQuantity($0.doseAmount, $0.doseUnit) } == DoseQuantity(2_000, .iu))
    }
    let blank = PendingDoseDraft(requestId: "u", compoundId: "drops", compoundName: "Drops", amount: .unrecorded, route: .oral, formulation: .immediateRelease)
    #expect(try made(blank, customs: [drops]).event(tapMs: noon * 1_000).doseUnit == .iu)
}

@Test func aDoseStoredInAWrongUnitKeepsItUntilTheEditIsAboutWhatWasTaken() async throws {
    let store = try SqliteBiohackStore(path: nil, zone: .utc, clock: { noon })
    let old = try event("old", "vitamin_d3", 2_000, .mg)
    let payload = try BiohackJsonCodec.encodeDose(old)
    try await store.writer.write { db in
        try db.execute(sql: "INSERT INTO dose_logs (id, takenAt, payload) VALUES ('old', ?, ?)", arguments: [old.takenAtEpochSec, payload])
    }
    try await store.updateDose(try event("old", "vitamin_d3", 2_000, .mg, note: "with lunch"))
    #expect(try await store.getDoseById("old")?.note == "with lunch")
    await #expect(throws: DoseStackCommitError.self) { try await store.updateDose(try event("old", "vitamin_d3", 1_000, .mg)) }
    try await store.updateDose(try event("old", "vitamin_d3", 2_000, .iu))
    #expect(try await store.getDoseById("old")?.doseUnit == .iu)
}

@Test func anAmountAndItsUnitComeTogether() throws {
    #expect(throws: PkInvalidArgument.self) { try DoseEvent("d", "bpc_157", "BPC-157", 0.25, noon, 4, doseAmount: 250) }
    #expect(throws: PkInvalidArgument.self) { try DoseEvent("d", "bpc_157", "BPC-157", 0.25, noon, 4, doseUnit: .mcg) }
    let plain = try DoseEvent("d", "bpc_157", "BPC-157", 0.25, noon, 4)
    #expect(plain.doseAmount == 0.25 && plain.doseUnit == .mg)
}
