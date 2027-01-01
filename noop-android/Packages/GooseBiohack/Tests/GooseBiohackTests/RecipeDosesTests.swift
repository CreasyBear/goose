import Foundation
import Testing
@testable import GooseBiohack

// A recipe is looked up when it is loaded, and is saved with its stack or not at all (LIBRARY-029, LIBRARY-030, LIBRARY-035,
// LIBRARY-036, SHARED-036).

private let nine = PkLocalDate(iso: "2026-03-08")!.atStartOfDay(.utc) + 9 * 3_600

private func openStore() throws -> SqliteBiohackStore { try SqliteBiohackStore(path: nil, zone: .utc, clock: { nine }) }

private func compound(_ name: String, in store: SqliteBiohackStore) async throws -> String {
    try await store.addCompound(NewCompound(requestId: "form of \(name)", name: name, unit: .mg, route: .subcutaneous)).compound.id
}

private func vial(_ id: String, _ compound: String, expires: Int64 = nine + 20 * 86_400) throws -> InventoryLot {
    try InventoryLot(id: id, compoundId: compound, label: id, mode: .vialReconstitution, initialAmount: 10, unitLabel: "mg", vialMg: 10,
                     diluentMl: 2, reconstitutedAtEpochSec: nine - 30 * 86_400, expiresAtEpochSec: expires, isActiveDraw: true)
}

private func item(_ compound: String, _ amount: Double, _ unit: DoseUnit, _ route: Route) throws -> StackRecipeItem {
    try StackRecipeItem(compoundId: compound, doseAmount: amount, doseUnit: unit, route: route)
}

@Test func everyItemOfARecipeComesBackAsItIsNow() async throws {
    let store = try openStore()
    let good = try await compound("Good", in: store), old = try await compound("Old", in: store), two = try await compound("Two", in: store)
    let gone = try await compound("Gone", in: store)
    for lot in [try vial("g", good), try vial("o", old, expires: nine - 5 * 86_400), try vial("t1", two), try vial("t2", two), try vial("x", gone)] {
        try await store.saveInventoryLot(lot)
    }
    #expect(try await store.deleteCustomCompound(gone))
    // One of the same name now is another compound, and is not put in the place of the deleted one.
    _ = try await store.addCompound(NewCompound(requestId: "again", name: "Gone", unit: .mg, route: .subcutaneous))
    let recipe = try StackRecipeRecord(id: "r", name: "Evening", items: [
        try item(good, 1, .mg, .subcutaneous), try item(old, 1, .mg, .subcutaneous), try item(gone, 1, .mg, .subcutaneous),
        try item("vitamin_d3", 5, .mg, .oral), try item("nobody_knows", 5, .mg, .oral), try item(two, 0.2, .ml, .subcutaneous),
        try item("semaglutide_sc", 0.1, .ml, .subcutaneous), try item("caffeine", 100, .mg, .oral),
    ])
    let doses = try await RecipeDoses.look(recipe, store: store, atSec: nine, zone: .utc)
    #expect(doses.map(\.index) == Array(0..<8))
    #expect(doses.map(\.problem) == [nil, .onlyVialExpired, .compoundGone, .unitDoesNotFit, .compoundGone, nil, .unitDoesNotFit, nil])
    #expect(doses.map(\.compoundName) == ["Good", "Old", "Gone", "Vitamin D3 (Cholecalciferol)", nil, "Two", "Semaglutide (SC Weekly)", "Caffeine"])
    #expect(doses.map(\.quantity) == recipe.items.map { DoseQuantity($0.doseAmount, $0.doseUnit) })
    // One that can give it is picked. Of two, the user picks.
    #expect(doses.map { $0.drawLot?.lotId } == ["g", nil, nil, nil, nil, nil, nil, nil])
    #expect(doses[5].usableLots.map(\.lotId) == ["t1", "t2"] && doses[2].usableLots.isEmpty)
}

@Test func aStackAndItsRecipeAreSavedTogetherOrNotAtAll() async throws {
    let store = try openStore()
    let good = try await compound("Good", in: store)
    try await store.saveInventoryLot(try vial("g", good))
    func dose(_ id: String, _ compound: String, _ mg: Double, lot: String? = nil) throws -> DoseEvent {
        try DoseEvent(id, compound, compound, mg, nine, 4, doseAmount: mg, doseUnit: .mg, route: lot == nil ? .oral : .subcutaneous,
                      utcOffsetSeconds: 0, lotId: lot)
    }
    func save(_ doses: [DoseEvent], request: String) async throws -> StackConfirmReceipt {
        let recipe = try StackRecipeRecord(id: "sr-\(request)", name: " Evening ", of: doses, savedAtSec: nine)
        return try await store.commitDoseStackWithReceipt(doses, stackCaptureId: "stack:\(request)", commitUtcMs: nine * 1_000, requestId: request,
                                                          recipe: recipe)
    }
    // A dose from a vial that no page can ask about is stored, whatever Goose counts in that vial (REFUSE-1), so the save that this
    // asks about is one the store still refuses: a dose that names a vial nobody has.
    let noVial = [try dose("a", "caffeine", 100), try dose("b", good, 1, lot: "gone")]
    await #expect(throws: DoseStackCommitError.self) { try await save(noVial, request: "1") }
    #expect(try await store.listStackRecipes(activeOnly: false).isEmpty)
    #expect(try await store.listAllDoses().isEmpty)

    // The vial holds 10 mg, and this takes 11. It is stored, and the vial goes to 0.
    #expect(try await save([try dose("x", good, 11, lot: "g")], request: "0").status == "COMMITTED")
    #expect(try await store.getInventoryLot("g")?.remainingAmount == 0)
    #expect(try await store.deleteStackForUndoMs(stackCaptureId: "stack:0", operationId: "u0", nowUtcMs: nine * 1_000 + 1).status == .undone)
    for recipe in try await store.listStackRecipes(activeOnly: false) { _ = try await store.deleteStackRecipe(recipe.id) }
    #expect(try await store.listAllDoses().isEmpty)

    let doses = [try dose("a", "caffeine", 100), try dose("b", good, 0.25, lot: "g")]
    #expect(try await save(doses, request: "2").status == "COMMITTED")
    #expect(try await save(doses, request: "2").status == "REPLAYED")
    let saved = try await store.listStackRecipes(activeOnly: false)
    #expect(saved.map(\.name) == ["Evening"])
    #expect(saved.first?.items == [try item("caffeine", 100, .mg, .oral), try item(good, 0.25, .mg, .subcutaneous)])

    // Taking the doses back leaves the recipe, which has an Undo of its own.
    #expect(try await store.deleteStackForUndoMs(stackCaptureId: "stack:2", operationId: "u", nowUtcMs: nine * 1_000 + 1).status == .undone)
    #expect(try await store.listStackRecipes(activeOnly: false) == saved)
    let kinds = try await store.undoable(nowMs: nine * 1_000 + 2).map(\.kind)
    #expect(kinds.contains("recipe.added"))
}

@Test func aRecipeIsRefusedWithoutANameAnAmountOrARoute() throws {
    let known = try DoseEvent("a", "caffeine", "Caffeine", 100, nine, 5)
    let unknown = try DoseEvent("b", "l_theanine", "L-Theanine", 0, nine, 1, doseUnknown: true)
    #expect(throws: PkInvalidArgument.self) { try StackRecipeRecord(id: "r", name: " ", of: [known], savedAtSec: nine) }
    #expect(throws: PkInvalidArgument.self) { try StackRecipeRecord(id: "r", name: " \t\n ", items: [try item("caffeine", 100, .mg, .oral)]) }
    #expect(try StackRecipeRecord(id: "r", name: "  Morning  ", items: [try item("caffeine", 100, .mg, .oral)]).name == "Morning")
    #expect(throws: PkInvalidArgument.self) { try StackRecipeRecord(id: "r", name: "Morning", of: [known, unknown], savedAtSec: nine) }
    #expect(throws: PkInvalidArgument.self) { try StackRecipeRecord(id: "r", name: "Morning", of: [], savedAtSec: nine) }

    let json = try BiohackJsonCodec.encodeStackRecipe(try StackRecipeRecord(id: "r", name: "Morning", of: [known], savedAtSec: nine))
    #expect(try BiohackJsonCodec.decodeStackRecipe(json).items.first?.route == .oral)
    #expect(throws: (any Error).self) { try BiohackJsonCodec.decodeStackRecipe(json.replacingOccurrences(of: #""route":"ORAL","#, with: "")) }
}

/// A recipe written by a form: what it does not send stays as it is stored, and one Undo takes the write back (LIBRARY-033, 034).
@Test func aRecipeFormWritesItsNameAndItemsAndKeepsTheRest() async throws {
    let store = try openStore()
    let first = try item("caffeine", 100, .mg, .oral)
    try await store.saveStackRecipe(try StackRecipeRecord(id: "r", name: "Evening", timingLabel: "after work", defaultHourMin: 19 * 60,
                                                          items: [first], pinned: true, createdAtEpochSec: nine - 86_400,
                                                          updatedAtEpochSec: nine - 86_400))
    let second = try item("l_theanine", 200, .mg, .oral)
    await #expect(throws: PkInvalidArgument.self) {
        _ = try await store.saveRecipe(id: "r", name: "   ", items: [first], nowEpochSec: nine)
    }
    #expect(try await store.saveRecipe(id: "r", name: " Night ", items: [first, second], nowEpochSec: nine))
    let saved = try #require(try await store.listStackRecipes(activeOnly: false).first)
    #expect(saved.name == "Night" && saved.items == [first, second])
    #expect(saved.timingLabel == "after work" && saved.defaultHourMin == 19 * 60 && saved.pinned)
    #expect(saved.createdAtEpochSec == nine - 86_400 && saved.updatedAtEpochSec == nine)
    #expect(saved.signature == "caffeine:100.0MG+l_theanine:200.0MG")
    let undoBeforeNoOp = try await store.undoable(nowMs: nine * 1_000 + 1)
    // The same form again — even at a later timestamp or with surrounding spaces — changes nothing, writes nothing, and adds no Undo row.
    #expect(try await store.saveRecipe(id: "r", name: "Night", items: [first, second], nowEpochSec: nine + 300) == false)
    #expect(try await store.saveRecipe(id: "r", name: "  Night  ", items: [first, second], nowEpochSec: nine + 600) == false)
    #expect(try await store.listStackRecipes(activeOnly: false).first?.updatedAtEpochSec == nine)
    #expect(try await store.undoable(nowMs: nine * 1_000 + 1) == undoBeforeNoOp)

    let undo = try #require(try await store.undoable(nowMs: nine * 1_000 + 1).first)
    #expect(undo.kind == "recipe.changed")
    #expect(try await store.undo(operationId: undo.id, nowMs: nine * 1_000 + 2) == .done)
    #expect(try await store.listStackRecipes(activeOnly: false).first?.name == "Evening")

    // One that is not there yet is added by the same call.
    #expect(try await store.saveRecipe(id: "r2", name: "Morning", items: [first], nowEpochSec: nine))
    #expect(try await store.listStackRecipes(activeOnly: false).count == 2)
    #expect(try await store.deleteStackRecipe("r2"))
    #expect(try await store.deleteStackRecipe("r2") == false)
}
