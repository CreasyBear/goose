import Testing
@testable import GooseBiohack

// A stack saves whole or not at all, and one Undo takes all of it back (DOSES-037, DOSES-098, DOSES-099, DOSES-030).

private let savedMs: Int64 = 1_772_971_200_000  // 2026-03-08 12:00 UTC
private let savedSec = savedMs / 1_000

private func dose(_ id: String, _ compound: String, _ mg: Double, lot: String? = nil) throws -> DoseEvent {
    try DoseEvent(id, compound, compound, mg, savedSec, 4, route: lot == nil ? .oral : .subcutaneous, utcOffsetSeconds: 0, lotId: lot)
}

private func vial(_ id: String, remaining: Double = 10, expires: Int64? = nil) throws -> InventoryLot {
    try InventoryLot(id: id, compoundId: "bpc_157", label: id, mode: .vialReconstitution, initialAmount: 10, remainingAmount: remaining,
                     unitLabel: "mg", vialMg: 10, diluentMl: 2, expiresAtEpochSec: expires, isActiveDraw: true)
}

private func openStore() throws -> SqliteBiohackStore { try SqliteBiohackStore(path: nil, zone: .utc, clock: { savedSec }) }

private func left(_ store: SqliteBiohackStore) async throws -> Double? {
    try await store.getInventoryLot("vial")?.remainingAmount
}

@Test func oneUndoTakesBackEveryDoseOfAStack() async throws {
    let store = try openStore()
    try await store.saveInventoryLot(try vial("vial"))
    let stack = [try dose("a", "bpc_157", 2, lot: "vial"), try dose("b", "caffeine", 100), try dose("c", "bpc_157", 1, lot: "vial")]
    let receipt = try await store.commitDoseStackWithReceipt(stack, stackCaptureId: "stack:1", commitUtcMs: savedMs, requestId: "r1")
    #expect(receipt.status == "COMMITTED" && receipt.insertedDoseIds == ["a", "b", "c"])
    #expect(try await store.listAllDoses().map(\.stackCaptureId) == ["stack:1", "stack:1", "stack:1"])
    #expect(try await left(store) == 7)
    #expect(try await store.openReceipts(nowMs: savedMs + 1).map(\.insertedDoseIds) == [["a", "b", "c"]])

    // The same save sent again is the same stack.
    let retry = try await store.commitDoseStackWithReceipt(stack, stackCaptureId: "stack:2", commitUtcMs: savedMs + 5, requestId: "r1")
    #expect(retry.status == "REPLAYED" && retry.stackCaptureId == "stack:1")
    #expect(try await store.listAllDoses().count == 3)

    let undone = try await store.deleteStackForUndoMs(stackCaptureId: "stack:1", operationId: "u", nowUtcMs: savedMs + 60_000)
    #expect(undone.status == .undone && undone.removedCount == 3)
    #expect(try await store.listAllDoses().isEmpty)
    #expect(try await left(store) == 10)
}

/// doses-130: an Undo takes back the one save it belongs to. What the user did to one of its doses since is another act, so nothing goes
/// until that one is undone. It is the same for one dose and for a stack, and by the doses, by the save and by the list.
@Test(arguments: ["changed", "note", "deleted"], [false, true])
func anUndoKeepsWhatCameAfterTheSave(_ later: String, isStack: Bool) async throws {
    let store = try openStore()
    try await store.saveInventoryLot(try vial("vial"))
    let doses = [try dose("a", "bpc_157", 2, lot: "vial")] + (isStack ? [try dose("b", "caffeine", 100)] : [])
    let saved = try await store.commitDoseStackWithReceipt(doses, stackCaptureId: "stack:1", commitUtcMs: savedMs, requestId: "r1")
    switch later {
    case "changed": try await store.updateDose(try dose("a", "bpc_157", 3, lot: "vial"))
    case "note": try await store.insertDoseNote(DoseSessionNote(id: "n", doseId: "a", recordedAtEpochSec: savedSec, text: "Sore"))
    default: #expect(try await store.deleteDose("a"))
    }
    let before = try await store.listAllDoses(), leftBefore = try await left(store), atMs = savedMs + 60_000
    let edit = try #require(try await store.undoable(nowMs: atMs).first { $0.id != saved.operationId })

    let byDose = try await store.takeBack(doses: doses.map(\.id), nowMs: atMs)
    let bySave = try await store.deleteStackForUndoMs(stackCaptureId: "stack:1", operationId: "u", nowUtcMs: atMs)
    if later == "deleted", !isStack {
        // Nothing of the save is left to take back, and the deletion has an Undo of its own.
        #expect(byDose == .notFound && bySave.status == .alreadyUndone)
    } else {
        guard case .changedSince(let kind, _, _) = byDose else { Issue.record("\(byDose)"); return }
        #expect(kind == edit.kind && bySave.status == .changedSince && bySave.inTheWay == byDose && bySave.removedCount == 0)
        #expect(try await store.undo(operationId: saved.operationId, nowMs: atMs) == byDose)
    }
    #expect(try await store.listAllDoses() == before)
    #expect(try await left(store) == leftBefore)

    // The later act goes first, and then the save can go.
    #expect(try await store.undo(operationId: edit.id, nowMs: atMs) == .done)
    #expect(try await store.takeBack(doses: doses.map(\.id), nowMs: atMs) == .done)
    #expect(try await store.listAllDoses().isEmpty)
    #expect(try await left(store) == 10)
}

@Test func aStackWithOneBadDoseStoresNothingAndNamesIt() async throws {
    let store = try openStore()
    try await store.saveInventoryLot(try vial("vial"))
    try await store.saveInventoryLot(try vial("old", expires: savedSec - 86_400))
    let expired = await #expect(throws: DoseStackCommitError.self) {
        try await store.commitDoseStackWithReceipt(
            [try dose("a", "bpc_157", 2, lot: "vial"), try dose("b", "bpc_157", 1, lot: "old")],
            stackCaptureId: "stack:1", commitUtcMs: savedMs, requestId: "r1", takenFromVial: [])
    }
    #expect(expired?.index == 1 && expired?.blocker == .expiredLot && expired?.compoundName == "bpc_157")
    #expect(try await store.listAllDoses().isEmpty)
    #expect(try await left(store) == 10)
    #expect(try await store.openReceipts(nowMs: savedMs + 1).isEmpty)

    // Fixed and sent again under the same request, it saves: the refusal left nothing behind.
    let fixed = try await store.commitDoseStackWithReceipt(
        [try dose("a", "bpc_157", 2, lot: "vial"), try dose("b", "bpc_157", 1, lot: "vial")],
        stackCaptureId: "stack:1", commitUtcMs: savedMs, requestId: "r1")
    #expect(fixed.status == "COMMITTED")
    #expect(try await left(store) == 7)
}

@Test func aStackCannotTakeMoreThanTheVialHolds() async throws {
    let store = try openStore()
    try await store.saveInventoryLot(try vial("vial", remaining: 3))
    // Either dose fits alone. Together they need 4 mg of the 3 mg left.
    let short = await #expect(throws: DoseStackCommitError.self) {
        try await store.commitDoseStackWithReceipt(
            [try dose("a", "bpc_157", 2, lot: "vial"), try dose("b", "bpc_157", 2, lot: "vial")],
            stackCaptureId: "stack:1", commitUtcMs: savedMs, requestId: "r1", takenFromVial: [])
    }
    #expect(short?.index == 1 && short?.blocker == .lotTooSmall)
    #expect(try await left(store) == 3)
    #expect(try await store.listAllDoses().isEmpty)
}

/// A tray with a due dose, a named group and one more. All of it is one save with one Undo, and the group keeps its name.
@Test func oneSaveHoldsEveryKindOfDoseATrayCanHold() async throws {
    let store = try openStore()
    try await store.saveInventoryLot(try vial("vial"))
    var due = try dose("due", "caffeine", 100), cups = try DoseEvent("cups", "l_theanine", "Tea", 0, savedSec, 1, route: .sublingual, doseUnknown: true,
                                                                       utcOffsetSeconds: 0)
    (due.sourceKind, due.scheduleId, due.externalRefId) = (.schedule, "am", "sched:am:2026-03-08")
    cups.journalQuantity = try JournalQuantity(amount: "2", unit: "cups")
    let recipe = try StackRecipe(name: "Recovery", signature: "bpc|creatine")
    let tray = [due, try dose("inj", "bpc_157", 1, lot: "vial"), try dose("powder", "creatine_monohydrate", 5_000), cups]
    let saved = try await store.commitDoseStackWithReceipt(tray, stackCaptureId: "stack:1", commitUtcMs: savedMs, requestId: "r1",
                                                           groups: ["inj": recipe, "powder": recipe])
    #expect(saved.status == "COMMITTED" && saved.insertedDoseIds == ["due", "inj", "powder", "cups"])
    let stored = Dictionary(uniqueKeysWithValues: try await store.listAllDoses().map { ($0.id, $0) })
    let group = try DoseStack(recipe: recipe, version: 1, memberIds: ["inj", "powder"])
    #expect(stored["inj"]?.stack == group && stored["powder"]?.stack == group)
    #expect(stored["due"]?.stack == nil && stored["cups"]?.stack == nil)
    // The user's own words are stored with the route they were given.
    #expect(stored["cups"]?.amountText == "2 cups" && stored["cups"]?.route == .sublingual)

    #expect(try await store.deleteStackForUndoMs(stackCaptureId: "stack:1", operationId: "u", nowUtcMs: savedMs + 1_000).removedCount == 4)
    #expect(try await store.listAllDoses().isEmpty)
    #expect(try await left(store) == 10)
    // A due dose is of its program, and in no group.
    await #expect(throws: (any Error).self) {
        try await store.commitDoseStackWithReceipt([due], stackCaptureId: "stack:2", commitUtcMs: savedMs, requestId: "r2", groups: ["due": recipe])
    }
    #expect(try await store.listAllDoses().isEmpty)
}

/// A check-in names its coffees by their time. Saved again it stores only what is new, and nothing the user changed or took away.
@Test func aDoseWithAnIdOfItsOwnIsStoredOnce() async throws {
    let store = try openStore(), own: Set = ["coffee-0800", "coffee-1100", "coffee-1500"]
    let first = [try dose("coffee-0800", "caffeine", 100), try dose("coffee-1100", "caffeine", 100)]
    func save(_ doses: [DoseEvent], _ request: String) async throws -> StackConfirmReceipt {
        try await store.commitDoseStackWithReceipt(doses, stackCaptureId: "stack:\(request)", commitUtcMs: savedMs, requestId: request, ownIds: own)
    }
    #expect(try await save(first, "r1").insertedDoseIds == ["coffee-0800", "coffee-1100"])
    try await store.updateDose(try dose("coffee-0800", "caffeine", 60))
    #expect(try await store.deleteDose("coffee-1100"))

    let again = try await save(first + [try dose("coffee-1500", "caffeine", 80)], "r2")
    #expect(again.status == "COMMITTED" && again.insertedDoseIds == ["coffee-1500"])
    #expect(try await store.listAllDoses().map(\.doseAmount).sorted() == [60, 80])
    let nothing = try await save(first, "r3")
    #expect(nothing.status == "ALREADY_LOGGED" && nothing.insertedDoseIds.isEmpty)
    #expect(try await store.listAllDoses().count == 2)
    // An id that a form made for its save is another matter: that dose is refused.
    await #expect(throws: DoseStackCommitError.self) {
        try await store.commitDoseStackWithReceipt([try dose("coffee-1500", "caffeine", 80)], stackCaptureId: "x", commitUtcMs: savedMs, requestId: "r4")
    }
}
