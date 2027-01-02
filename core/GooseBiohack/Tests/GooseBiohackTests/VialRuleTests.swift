import Testing
@testable import GooseBiohack

// "Can this vial give this dose" has one answer, wherever it is asked (SUPPLY-055, SHARED-036).

private let noon: Int64 = 1_772_971_200  // 2026-03-08 12:00 UTC
private let compound = "tirzepatide_sc"

private let aDay: Int64 = 86_400

private func vial(_ id: String = "vial", of compoundId: String = compound, remaining: Double = 10, expires: Int64? = nil,
                  open: Bool = true, mixed: Int64? = nil, closed: Int64? = nil, deleted: Int64? = nil) throws -> InventoryLot {
    try InventoryLot(id: id, compoundId: compoundId, label: "Vial 1", mode: .vialReconstitution, initialAmount: 10, remainingAmount: remaining,
                     unitLabel: "mg", vialMg: 10, diluentMl: 2, reconstitutedAtEpochSec: mixed, expiresAtEpochSec: expires, isActiveDraw: open,
                     updatedAtEpochSec: 1, closedAtEpochSec: closed, deletedAtEpochSec: deleted)
}

private func dose(_ mg: Double = 2.5, route: Route = .subcutaneous, at takenAt: Int64 = noon, lot: String? = "vial") throws -> DoseEvent {
    try DoseEvent("d", compound, "Tirzepatide", mg, takenAt, 120, doseAmount: mg, doseUnit: .mg, route: route, utcOffsetSeconds: 0, lotId: lot)
}

private func emptyStore() throws -> SqliteBiohackStore { try SqliteBiohackStore(path: nil, zone: .utc, clock: { noon }) }

private typealias Write = @Sendable (SqliteBiohackStore, DoseEvent) async throws -> Void

/// Every way a new dose reaches the store, from a page that asks "Was it taken from this vial?" and has no yes yet. A stack logged by its
/// recipe has no page that asks (`aDoubtAboutTheVialStopsNoDoseWhereNobodyIsAsked`).
private let writes: [(name: String, write: Write)] = [
    ("log", { store, dose in _ = try await store.logDoseReturningChanged(dose, takenFromVial: false) }),
    ("save", { store, dose in
        _ = try await store.commitDoseWithReceipt(dose, stackCaptureId: "s", commitUtcMs: noon * 1_000, requestId: "s", takenFromVial: [])
    }),
    ("stack", { store, dose in
        _ = try await store.commitDoseStackWithReceipt([dose], stackCaptureId: "s", commitUtcMs: noon * 1_000, requestId: "s", takenFromVial: [])
    }),
    ("due", { store, dose in
        let item = try ScheduledDoseConfirmation(scheduleId: "inj", slotKey: "sched:inj:2026-03-08", doseEvent: dose, takenFromVial: false)
        _ = try await store.confirmScheduledStackWithReceipts([item], commitUtcMs: noon * 1_000)
    }),
]

@Test func theListTheCheckAndEverySaveGiveTheSameAnswer() async throws {
    let cases: [(refused: DoseRefusal.Reason?, lot: InventoryLot?, route: Route)] = [
        (nil, try vial(), .subcutaneous),
        // Its last day is today, and the hour it was mixed at is behind. A vial mixed later today counts as mixed today.
        (nil, try vial(remaining: 2.5, expires: noon - 3_600, mixed: noon + 3_600), .intramuscular),
        // Closed since: it gave the dose, whatever is left in it.
        (nil, try vial(remaining: 1, open: false, closed: noon + 1), .subcutaneous),
        (.unknownLot, nil, .subcutaneous),
        // Deleted: its id still finds it, for the doses that came from it.
        (.unknownLot, try vial(deleted: noon - aDay), .subcutaneous),
        (.lotCompoundMismatch, try vial(of: "bpc_157"), .subcutaneous),
        (.expiredLot, try vial(expires: noon - aDay), .subcutaneous),
        (.lotNotMixedYet, try vial(mixed: noon + aDay), .subcutaneous),
        (.lotClosed, try vial(open: false, closed: noon), .subcutaneous),
        (.lotNotForRoute, try vial(), .oral),
        (.lotClosed, try vial(open: false), .subcutaneous),
        (.lotTooSmall, try vial(remaining: 2), .subcutaneous),
    ]
    for (reason, lot, route) in cases {
        let lots = lot.map { [$0] } ?? []
        let usable = DoseDueSlots.usableLots(compoundId: compound, quantity: DoseQuantity(2.5, .mg), route: route, lots: lots, presets: [],
                                             atSec: noon)
        #expect(usable.isEmpty == (reason != nil), "the list, \(String(describing: reason))")

        let draft = PendingDoseDraft(
            requestId: "r", compoundId: compound, compoundName: "Tirzepatide", amount: .known(value: 2.5, unit: .mg), route: route,
            formulation: .immediateRelease, lot: .confirmed(lotId: "vial", presetId: nil, source: .userPicked))
        switch PendingDoseCommit.make(draft, lots: lots, nowMs: noon * 1_000, zone: .utc) {
        case .success: #expect(reason == nil, "the check let through \(String(describing: reason))")
        case .failure(let blocked):
            let refusal = try #require(blocked.refusals.first)
            #expect(blocked.refusals.map(\.reason) == [try #require(reason)])
            #expect(refusal.compoundId == compound && refusal.lotId == "vial" && refusal.lotLabel == lot?.label)
            // It still says which dose was not saved.
            #expect(refusal.amount == 2.5 && refusal.unit == .mg && refusal.draw?.lotId != "other")
        }

        // Over the store the check gets the same vial, a deleted one as well. The list to choose from does not have that one.
        let shelf = try emptyStore()
        if let lot { try await shelf.saveInventoryLot(lot) }
        let judged = try await shelf.lots(for: [draft])
        #expect(judged.map(\.id) == lots.map(\.id) && judged.first?.label == lot?.label, "\(String(describing: reason))")
        #expect(try await shelf.listInventoryLots().count == (lot?.deletedAtEpochSec == nil ? lots.count : 0))

        for (name, write) in writes {
            let store = try emptyStore()
            if let lot { try await store.saveInventoryLot(lot) }
            var refusal: DoseRefusal?
            do { try await write(store, try dose(route: route)) } catch { refusal = try #require(DoseRefusal(error), "\(name): \(error)") }
            #expect(refusal?.reason == reason, "\(name), \(String(describing: reason))")
            #expect(refusal == nil || (refusal?.lotId == "vial" && refusal?.lotLabel == lot?.label && refusal?.compoundId == compound))
            // A refusal stores no dose and draws nothing.
            #expect(try await store.listAllDoses().count == (reason == nil ? 1 : 0), "\(name)")
            let left = lot.map { max(0, $0.remainingAmount - (reason == nil ? 2.5 : 0)) }
            let after = try await store.getInventoryLot("vial")
            #expect(after?.remainingAmount == left && after?.isActiveDraw == lot?.isActiveDraw, "\(name)")
        }
    }
}

/// The count is Goose's estimate and the dose is what happened. So a dose from a vial that is counted too small, or past its last day, is
/// never lost: "Was it taken from this vial?" and a yes save it as it was typed. The vial then holds nothing, the answer says by how much
/// the count was off, and Undo puts the count back, also when that was 0.
@Test func aYesSavesTheDoseThatTheVialWasCountedTooSmallFor() async throws {
    typealias Save = @Sendable (SqliteBiohackStore, Bool) async throws -> StackConfirmReceipt
    let saves: [(name: String, save: Save)] = [
        ("save", { store, yes in
            try await store.commitDoseWithReceipt(try dose(), stackCaptureId: "s", commitUtcMs: noon * 1_000, requestId: "s",
                                                  takenFromVial: yes ? ["d"] : [])
        }),
        ("stack", { store, yes in
            try await store.commitDoseStackWithReceipt([try dose()], stackCaptureId: "s", commitUtcMs: noon * 1_000, requestId: "s",
                                                       takenFromVial: yes ? ["d"] : [])
        }),
        ("due", { store, yes in
            let item = try ScheduledDoseConfirmation(scheduleId: "inj", slotKey: "sched:inj:2026-03-08", doseEvent: dose(), takenFromVial: yes)
            return try await store.confirmScheduledStackWithReceipts([item], commitUtcMs: noon * 1_000)
        }),
    ]
    // Counted too small, counted empty, and past its last day with too little as well.
    for lot in [try vial(remaining: 2), try vial(remaining: 0), try vial(remaining: 2, expires: noon - aDay), try vial(expires: noon - aDay)] {
        let short = lot.remainingAmount < 2.5 ? 2.5 - lot.remainingAmount : nil
        for (name, save) in saves {
            let store = try emptyStore()
            try await store.saveInventoryLot(lot)
            var refusal: DoseRefusal?
            do { _ = try await save(store, false) } catch { refusal = try #require(DoseRefusal(error)) }
            #expect(refusal?.asksIfTaken == true, "\(name)")
            #expect(try await store.listAllDoses().isEmpty)

            let receipt = try await save(store, true)
            #expect(receipt.stockLotEffects.map(\.lotCountedShort) == [short], "\(name)")
            let saved = try #require(try await store.getDoseById("d"))
            #expect(saved.lotId == "vial" && saved.doseAmount == 2.5)
            // The dose's row reads this from the dose and its vial.
            #expect(VialRule.hadExpired(lot, for: saved) == (lot.expiresAtEpochSec != nil))
            #expect(try await store.getInventoryLot("vial")?.remainingAmount == max(0, lot.remainingAmount - 2.5))

            #expect(try await store.undo(operationId: receipt.operationId, nowMs: noon * 1_000 + 60_000) == .done)
            #expect(try await store.getInventoryLot("vial")?.remainingAmount == lot.remainingAmount, "\(name)")
        }
        // Logged the plain way, changed since and deleted later: the count goes the same way back.
        let store = try emptyStore()
        try await store.saveInventoryLot(lot)
        _ = try await store.logDoseReturningChanged(try dose(), takenFromVial: true)
        let shortNow = try await store.updateDose(try dose(3), presentKeys: nil)
        #expect(shortNow == (lot.remainingAmount < 3 ? 3 - lot.remainingAmount : nil))
        #expect(try await store.getInventoryLot("vial")?.remainingAmount == max(0, lot.remainingAmount - 3))
        #expect(try await store.deleteDose("d"))
        #expect(try await store.getInventoryLot("vial")?.remainingAmount == lot.remainingAmount)
    }
}

/// Not every caller can ask: a time moved on the timeline, a stack logged by its recipe, a tap whose page has shown the doubt already. Such a
/// dose is stored with its vial as well, and the answer says what is off. What is no doubt still refuses it.
@Test func aDoubtAboutTheVialStopsNoDoseWhereNobodyIsAsked() async throws {
    typealias Write = @Sendable (SqliteBiohackStore) async throws -> Void
    let silent: [(name: String, write: Write)] = [
        ("log", { try await $0.logDose(try dose()) }),
        ("save", { _ = try await $0.commitDoseWithReceipt(try dose(), stackCaptureId: "s", commitUtcMs: noon * 1_000, requestId: "s") }),
        ("stack", { _ = try await $0.commitDoseStackWithReceipt([try dose()], stackCaptureId: "s", commitUtcMs: noon * 1_000, requestId: "s") }),
        ("recipe", { _ = try await $0.logDoseStack(try StackRecipe(name: "Morning", signature: "m"), [try dose()]) }),
        ("due", {
            let item = try ScheduledDoseConfirmation(scheduleId: "inj", slotKey: "sched:inj:2026-03-08", doseEvent: try dose())
            _ = try await $0.confirmScheduledStackWithReceipts([item], commitUtcMs: noon * 1_000)
        }),
        ("edit", { store in
            try await store.logDose(try dose(lot: nil))
            try await store.updateDose(try dose())
        }),
    ]
    for (name, write) in silent {
        let store = try emptyStore()
        try await store.saveInventoryLot(try vial(remaining: 2, expires: noon - aDay))
        try await write(store)
        #expect(try await store.getDoseById("d")?.lotId == "vial", "\(name)")
        #expect(try await store.getInventoryLot("vial")?.remainingAmount == 0, "\(name)")

        let closed = try emptyStore()
        try await closed.saveInventoryLot(try vial(open: false, closed: noon))
        await #expect(throws: DoseStackCommitError.self, "\(name)") { try await write(closed) }
    }

    // The tap itself: the draft keeps the hash it was shown with, and its line above the button says "expired".
    let old = try vial(remaining: 2, expires: noon - aDay)
    let draft = PendingDoseDraft(requestId: "r", compoundId: compound, compoundName: "Tirzepatide", amount: .known(value: 2.5, unit: .mg),
                                 route: .subcutaneous, formulation: .immediateRelease,
                                 lot: .confirmed(lotId: "vial", presetId: nil, source: .userPicked))
    guard case .failure(let asked) = PendingDoseCommit.make(draft, lots: [old], nowMs: noon * 1_000, zone: .utc) else { Issue.record("not asked"); return }
    #expect(asked.asksIfTaken)
    let tapped = try PendingDoseCommit.make(draft, lots: [old], nowMs: noon * 1_000, zone: .utc, isTapped: true).get()
    #expect(tapped.draftHash == PendingDoseCommit.computeDraftHash(draft: draft, resolvedEpochSec: noon, zone: .utc))
    #expect(tapped.savedDose.vialExpired)
}

/// A yes answers the question and nothing else. What the form has to change is said first, so a yes never leads to a second refusal.
@Test func aYesDoesNotTurnAnotherReasonAway() async throws {
    let old = try vial(remaining: 1, expires: noon - aDay)
    func answer(_ lot: InventoryLot, _ quantity: DoseQuantity, _ route: Route = .subcutaneous, yes: Bool) -> VialRule.Answer {
        VialRule.answer(lot, compoundId: compound, quantity: quantity, route: route, atSec: noon, presets: [], takenFromVial: yes, zone: .utc)
    }
    for yes in [false, true] {
        #expect(answer(old, DoseQuantity(2.5, .mg), .oral, yes: yes) == .refuses(.lotNotForRoute))
        #expect(answer(old, DoseQuantity(100, .iu), yes: yes) == .refuses(.unitMismatch))
        #expect(answer(try vial(open: false, closed: noon), DoseQuantity(2.5, .mg), yes: yes) == .refuses(.lotClosed))
    }
    #expect(DoseRefusal.Reason.allCases.filter(\.asksIfTaken) == [.expiredLot, .lotTooSmall])
}

@Test func anEditKeepsTheVialTheDoseCameFromAndIsAskedAboutAnother() async throws {
    let store = try emptyStore()
    try await store.saveInventoryLot(try vial(expires: noon, mixed: noon - aDay))
    try await store.logDose(try dose())
    // Since then the vial has been closed and the next one opened.
    try await store.saveInventoryLot(try vial(remaining: 7.5, expires: noon, open: false, mixed: noon - aDay))
    try await store.updateDose(try dose(3))
    #expect(try await store.getDoseById("d")?.lotId == "vial")
    #expect(try await store.getInventoryLot("vial")?.remainingAmount == 7)

    func refusal(_ edit: DoseEvent) async throws -> DoseRefusal.Reason? {
        do { try await store.updateDose(edit, presentKeys: nil, takenFromVial: []); return nil } catch { return try #require(DoseRefusal(error)).reason }
    }
    // What the edit itself makes wrong is refused: a day after the vial's last, one before it was mixed, and a route that draws
    // from no vial.
    #expect(try await refusal(try dose(3, at: noon + aDay)) == .expiredLot)
    #expect(try await refusal(try dose(3, at: noon - 2 * aDay)) == .lotNotMixedYet)
    #expect(try await refusal(try dose(3, route: .oral)) == .lotNotForRoute)
    // Another vial is drawn from now, so it has to be open.
    try await store.saveInventoryLot(try vial("other", open: false))
    #expect(try await refusal(try dose(3, lot: "other")) == .lotClosed)
    // A deleted one is refused by its name, as in the list and in the check.
    try await store.saveInventoryLot(try vial("deleted", deleted: noon - aDay))
    let deleted = try #require(try await store.getInventoryLot("deleted"))
    do {
        try await store.updateDose(try dose(3, lot: "deleted"))
        Issue.record("the edit put a deleted vial on the dose")
    } catch {
        let refused = try #require(DoseRefusal(error))
        #expect(refused.reason == .unknownLot && refused.lotId == "deleted" && refused.lotLabel == deleted.label)
    }
    #expect(try await store.getInventoryLot("deleted")?.remainingAmount == deleted.remainingAmount)
    let kept = try #require(try await store.getDoseById("d"))
    #expect(kept.doseAmount == 3 && kept.lotId == "vial" && kept.route == .subcutaneous && kept.takenAtEpochSec == noon)

    // The dose outlives its vial.
    #expect(try await store.deleteInventoryLot("vial"))
    #expect(try await refusal(try dose(2)) == nil)
    #expect(try await store.getDoseById("d")?.doseAmount == 2)
}

// MARK: What a vial says about itself, and nobody else about it (K067, SUPPLY-055)

@Test func noStrengthIsTakenFromAnotherVial() throws {
    let other = try PkPreset(id: "other", compoundId: compound, label: "Vial 2", mode: .vialReconstitution, vialMg: 10, diluentMl: 2,
                             defaultCountOrDose: 1, unit: .mg)
    let pen = try PkPreset(id: "pen", compoundId: compound, label: "Pen", mode: .clickPen, unitStrengthMg: 0.1, defaultCountOrDose: 5, unit: .mg)
    func lot(_ unit: String, preset: String?) throws -> InventoryLot {
        try InventoryLot(id: "vial", compoundId: compound, presetId: preset, label: "Vial 1", mode: .vialReconstitution, initialAmount: 5,
                         unitLabel: unit)
    }
    let presets = [other, pen], drops = DoseQuantity(0.1, .ml), mass = DoseQuantity(1, .mg)
    #expect(BiohackStoreValidation.lotDraw(drops, try lot("mg", preset: nil), presets) == nil)
    #expect(BiohackStoreValidation.lotDraw(mass, try lot("mL", preset: nil), presets) == nil)
    #expect(BiohackStoreValidation.lotDraw(mass, try lot("clicks", preset: nil), presets) == nil)
    // Made with that preset, it is as strong as that says.
    #expect(BiohackStoreValidation.lotDraw(drops, try lot("mg", preset: "other"), presets) == 0.5)
    #expect(BiohackStoreValidation.lotDraw(mass, try lot("clicks", preset: "pen"), presets) == 10)

    // A count asks the preset that the dose names, and gives nothing when it cannot tell.
    let typed = try DoseEvent("d", compound, "Tirzepatide", 1, noon, 120, doseAmount: 1, doseUnit: .mg, route: .subcutaneous)
    var named = typed
    named.presetId = "other"
    let count = try PkInventoryItem(compoundId: compound, unitLabel: "mL", remainingAmount: 4)
    #expect(BiohackStoreValidation.computeInventoryDecrement(typed, count, presets) == nil)
    #expect(BiohackStoreValidation.computeInventoryDecrement(named, count, presets) == SupplyAmount(amount: 0.2, unit: "mL"))
    // A volume from a vial that knows its strength was saved with the mass it held.
    let held = try DoseEvent("e", compound, "Tirzepatide", 0.5, noon, 120, doseAmount: 0.1, doseUnit: .ml, route: .subcutaneous, lotId: "vial")
    let milligrams = try PkInventoryItem(compoundId: compound, unitLabel: "mg", remainingAmount: 20)
    #expect(BiohackStoreValidation.computeInventoryDecrement(held, milligrams, presets) == SupplyAmount(amount: 0.5, unit: "mg"))
}

@Test func mixingAVialClosesNoOther() async throws {
    let store = try emptyStore()
    try await store.saveInventoryLot(try vial("old"))
    func mix(_ label: String, closing: Bool? = nil) throws -> ReconstituteVialInput {
        var input = try ReconstituteVialInput(compoundId: compound, label: label, vialMg: 10, diluentMl: 2, targetDoseAmount: 2.5, targetDoseUnit: .mg,
                                              shelfLifeDays: 28, route: .subcutaneous, reconstitutedAtEpochSec: noon - aDay)
        if let closing { input.deactivatePreviousLots = closing }
        return input
    }
    let made = try await store.reconstituteAndActivateVial(try mix("New"))
    #expect(try await store.listInventoryLots(compoundId: compound, activeOnly: true).count == 2)
    #expect(made.math.drawMl == PendingSyringeDraw(DoseQuantity(2.5, .mg), from: made.lot)?.milliliters && made.math.u100SyringeUnits == 50)
    // Only the user closes them.
    _ = try await store.reconstituteAndActivateVial(try mix("Newest", closing: true))
    #expect(try await store.listInventoryLots(compoundId: compound, activeOnly: true).map(\.label) == ["Newest"])
}

@Test func theDayAVialRunsOutCountsEveryProgramOfItsCompound() throws {
    func daily(_ id: String, hour: Int64) throws -> DoseSchedule {
        try DoseSchedule(id: id, compoundId: compound, startEpochSec: noon + (hour - 12) * 3_600,
                         steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(1, .mg), intervalHours: 24, durationDays: 90)],
                         route: .subcutaneous)
    }
    func runsOut(_ schedules: [DoseSchedule]) throws -> String? {
        try LotSupplyEvaluator.evaluate(lot: try vial(), presets: [], schedules: schedules, nowEpochSec: noon, zone: .utc).depletionDayIso
    }
    // 10 mg, from today on. One dose a day lasts ten days and two last five, whichever comes first in the list.
    let evening = try daily("evening", hour: 20), night = try daily("night", hour: 22)
    #expect(try runsOut([evening]) == "2026-03-17")
    #expect(try runsOut([evening, night]) == "2026-03-12")
    #expect(try runsOut([night, evening]) == "2026-03-12")
}

/// Two programs of one compound can ask for two doses. The units on the syringe were those of whichever came first in the list, with no
/// name beside them.
@Test func unitsOfAVialNameTheProgramTheyAreFor() throws {
    func daily(_ id: String, _ mg: Double, hour: Int64) throws -> DoseSchedule {
        try DoseSchedule(id: id, compoundId: compound, startEpochSec: noon + (hour - 12) * 3_600,
                         steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(mg, .mg), intervalHours: 24, durationDays: 90)],
                         route: .subcutaneous, programId: "program \(id)")
    }
    let lot = try vial(), evening = try daily("a", 2, hour: 20), afternoon = try daily("b", 1, hour: 15)
    for schedules in [[evening, afternoon], [afternoon, evening]] {
        let supply = try LotSupplyEvaluator.supply(lot: lot, presets: [], schedules: schedules, history: SupplyHistory(doses: []), nowEpochSec: noon,
                                                   zone: .utc)
        // Both, and on top the one that comes next. 10 mg in 2 mL: 1 mg is 20 units.
        #expect(supply.programs.map(\.programId) == ["program b", "program a"] && !supply.isOneDose)
        #expect(supply.programs.compactMap { $0.draw?.units.rounded() } == [20, 40])
        #expect(supply.dose == DoseQuantity(1, .mg) && supply.draw?.units.rounded() == 20)
        // Where the answer has no place for a name, it has no units.
        let status = try LotSupplyEvaluator.evaluate(lot: lot, presets: [], schedules: schedules, nowEpochSec: noon, zone: .utc)
        #expect(status.u100UnitsPerDose == nil && status.remainingDoses == supply.dosesLeft?.count)
    }
    // The same dose twice a day is one dose.
    let twice = try LotSupplyEvaluator.evaluate(lot: lot, presets: [], schedules: [evening, try daily("c", 2, hour: 8)], nowEpochSec: noon, zone: .utc)
    #expect(twice.u100UnitsPerDose?.rounded() == 40)
}

@Test func theVialInUseIsTheOnlyOneThatIsOpen() throws {
    func named(_ id: String, _ lot: InventoryLot) throws -> InventoryLot {
        try InventoryLot(id: id, compoundId: lot.compoundId, label: id, mode: lot.mode, initialAmount: 10, remainingAmount: lot.remainingAmount,
                         unitLabel: "mg", vialMg: 10, diluentMl: 2, reconstitutedAtEpochSec: lot.reconstitutedAtEpochSec,
                         expiresAtEpochSec: lot.expiresAtEpochSec, isActiveDraw: lot.isActiveDraw, updatedAtEpochSec: 1,
                         closedAtEpochSec: lot.closedAtEpochSec, deletedAtEpochSec: lot.deletedAtEpochSec)
    }
    let first = try named("first", try vial(mixed: noon - 2 * aDay)), second = try named("second", try vial(mixed: noon - aDay))
    let gone = [try named("closed", try vial(open: false, closed: noon)), try named("empty", try vial(remaining: 0)),
                try named("deleted", try vial(deleted: noon)), try named("tomorrow", try vial(mixed: noon + aDay))]
    // One open: that is the vial.
    let one = VialRule.inUse(gone + [first], of: compound, atSec: noon, zone: .utc)
    #expect(one.vial?.id == "first" && one.open.map(\.id) == ["first"])
    // Two open: none of them is, and the first to be used is on top.
    let two = VialRule.inUse([second] + gone + [first], of: compound, atSec: noon, zone: .utc)
    #expect(two.vial == nil && two.open.map(\.id) == ["first", "second"])
    // None open.
    let none = VialRule.inUse(gone, of: compound, atSec: noon, zone: .utc)
    #expect(none.vial == nil && none.open.isEmpty)
    // Another compound's vial is not this one's, and counts where no compound is asked about.
    #expect(VialRule.inUse([first], of: "caffeine", atSec: noon, zone: .utc).open.isEmpty)
    #expect(VialRule.inUse([first], atSec: noon, zone: .utc).vial?.id == "first")
}
