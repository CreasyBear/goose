import Foundation
import GRDB
@testable import GooseBiohack
import Testing

// One dose whose row is there and cannot be read. The other doses are read, it is counted, and nothing changes or deletes it.

private let at: Int64 = 1_760_000_000
private let meal = "food:meal-1:caffeine"

/// A dose of a meal that can be read, and beside it one of another meal whose payload is cut off.
private func withOneUnreadable(_ body: (SqliteBiohackStore, ScratchDir) async throws -> Void) async throws {
    try await withScratch { dir in
        let store = try SqliteBiohackStore(path: dir.path("j.sqlite"), zone: storeZone, clock: fixedClock)
        try await store.logDose(try makeDose("good", at: at))
        try await store.logDose(try makeDose("cut", mg: 64, at: at + 60, source: .foodLogEstimated, ref: meal))
        try await store.writer.write { db in
            try db.execute(sql: "UPDATE dose_logs SET payload = '{\"id\":\"cut\",\"doseMg\"' WHERE id = 'cut'")
        }
        try await body(store, dir)
    }
}

/// Why the core refused it, or nil when it did not.
private func refusal(_ write: () async throws -> Void) async -> DoseRefusal.Reason? {
    do { try await write(); return nil } catch { return DoseRefusal(error)?.reason }
}

private func row(_ store: SqliteBiohackStore) async throws -> [String: String]? {
    try await store.writer.read { db in try UndoLog.record(db, .doses, "cut")?.cells }
}

@Test func aDoseThatCannotBeReadIsListedAndCounted() async throws {
    try await withOneUnreadable { store, _ in
        for doses in [try await store.listAllDoses(), try await store.recentDoses(limit: 5).reversed(),
                      try await store.dosesForWindow(startEpochSec: at, endEpochSec: at + 60)] {
            #expect(doses.map(\.id) == ["good", "cut"])
        }
        let cut = try #require(try await store.getDoseById("cut"))
        #expect(cut.unreadable == UnreadableDose(amount: 64, unit: "MG"))
        #expect(cut.compoundId == "caffeine" && cut.takenAtEpochSec == at + 60 && cut.externalRefId == meal)
        #expect(cut.amountText == "cannot be read")

        let inputs = try await store.listAllDoses().map { try $0.toPkDoseInput() }
        let (usable, leftOut) = PkCompoundCatalog.caffeine.usable(inputs)
        #expect(usable.map(\.id) == ["good"])
        #expect(leftOut?.unreadable == 1 && leftOut?.withoutAmount == 0)
        #expect(leftOut?.text == "1 dose left out, it cannot be read")
    }
}

@Test func nothingWritesOverADoseThatCannotBeReadOrBesideIt() async throws {
    try await withOneUnreadable { store, _ in
        let before = try await row(store)
        // Its meal is worked out again, at a time that no typed dose is near, and gone.
        let coffee = try FoodLogEntryInput(entryId: "meal-1", loggedAtEpochSec: at + 7_200, name: "Filter coffee", grams: 240)
        #expect(try await store.settle(try MealDosePlan(meals: [coffee], zone: storeZone)) == 0)
        #expect(try await store.settle(try MealDosePlan(meals: [], gone: ["meal-1"], zone: storeZone)) == 0)
        // The same when a newer Goose wrote it, with a source that this one does not know.
        try await store.writer.write { db in try db.execute(sql: "UPDATE dose_logs SET source_kind = 'FROM_A_NEWER_GOOSE' WHERE id = 'cut'") }
        #expect(try await store.settle(try MealDosePlan(meals: [coffee], zone: storeZone)) == 0)
        try await store.writer.write { db in try db.execute(sql: "UPDATE dose_logs SET source_kind = 'FOOD_LOG_ESTIMATED' WHERE id = 'cut'") }
        // The user edits it, deletes it, and saves another dose under its id.
        #expect(await refusal { try await store.updateDose(try makeDose("cut", mg: 10, at: at)) } == .unreadable)
        #expect(await refusal { _ = try await store.deleteDose("cut") } == .unreadable)
        await #expect(throws: (any Error).self) { try await store.logDose(try makeDose("cut", mg: 10, at: at)) }
        #expect(try await row(store) == before)
        #expect(try await store.listAllDoses().count == 2)
    }
}

@Test func aBackupCarriesADoseThatCannotBeReadAsItIs() async throws {
    try await withOneUnreadable { store, dir in
        let vault = try await store.exportBackupJson(nowMs: 1)
        let before = try await row(store)

        let other = try SqliteBiohackStore(path: dir.path("other.sqlite"), zone: storeZone, clock: fixedClock)
        _ = try await other.importBackupJson(vault)
        #expect(try await row(other) == before)
        #expect(try await other.listAllDoses().map(\.id) == ["good", "cut"])

        // A vault that can read it does not write over it.
        let empty = try SqliteBiohackStore(path: dir.path("empty.sqlite"), zone: storeZone, clock: fixedClock)
        try await empty.logDose(try makeDose("cut", mg: 10, at: at))
        let added = try await store.importBackupJson(try await empty.exportBackupJson(nowMs: 1))
        #expect(added.dosesKeptUnread == 1 && added.said.contains("1 dose of it left out."))
        #expect(try await row(store) == before)
        #expect(try await store.listAllDoses().map(\.id) == ["good", "cut"])
    }
}

/// A backup asks each dose which meal it is of. One that cannot be read names none, and the backup is still made.
@Test func aDoseThatCannotBeReadDoesNotStopTheCheckOfABackup() async throws {
    try await withOneUnreadable { store, dir in
        try await store.logDose(try makeDose("meal", mg: 80, at: at, source: .foodLogEstimated, ref: "food:meal-2:caffeine"))
        let image = dir.path("image.sqlite")
        #expect(try await store.snapshotTo(image))
        #expect(try FoodCutDigest.foodIds(journalAt: image) == ["meal-2"])
    }
}

@Test func anOpenLeavesADoseThatCannotBeReadAlone() async throws {
    try await withOneUnreadable { store, dir in
        // JSON, but no dose.
        try await store.writer.write { db in try db.execute(sql: "UPDATE dose_logs SET payload = '{\"id\":\"cut\"}' WHERE id = 'cut'") }
        let before = try await row(store)
        try await store.closeAllConnections()
        let again = try SqliteBiohackStore(path: dir.path("j.sqlite"), zone: storeZone, clock: fixedClock)
        #expect(try await row(again) == before)
    }
}
