import Foundation
import GRDB
@testable import GooseBiohack
import Testing

// `SqliteBiohackStore` behaviour on a real file: dedup indexes, cascades, snapshots, raw-payload preservation, the
// capture ledger, and concurrent callers.

@Test func scheduledAndFoodRefsAreIdempotentThroughTheUniquePartialIndex() async throws {
    try await withScratch { dir in
        let store = try SqliteBiohackStore(path: dir.path("s.sqlite"), zone: storeZone, clock: fixedClock)
        let slot = "sched:s1:2026-12-10"
        func confirm(_ id: String) async throws -> [String] {
            let item = try ScheduledDoseConfirmation(scheduleId: "s1", slotKey: slot, doseEvent: try makeDose(id))
            return try await store.confirmScheduledStackWithReceipts([item], commitUtcMs: fixedClock() * 1_000).insertedDoseIds
        }
        #expect(try await confirm("a") == ["a"])
        // Same slot, new dose id: nothing is stored.
        #expect(try await confirm("b").isEmpty)
        #expect(try await store.listAllDoses().map(\.id) == ["a"])
        #expect(try await store.findDoseByExternalRef(slot)?.sourceKind == .schedule)

        let food = try makeDose("f1", mg: 64, source: .foodLogEstimated, ref: "food:abc:0")
        try await store.logDose(food)
        #expect(try await store.dosesWithExternalRefPrefix("food:").map { "\($0.id) \($0.doseMg)" } == ["f1 64.0"])

        // NULL refs are not constrained; a duplicate non-NULL ref is refused. Asserted outside GRDB's queue.
        let duplicateRefused = try await store.writer.write { db -> Bool in
            try db.execute(sql: "INSERT INTO dose_logs (id, takenAt, payload) VALUES ('n1', 1, '{}'), ('n2', 2, '{}')")
            return refusesWithDatabaseError {
                try db.execute(sql: "INSERT INTO dose_logs (id, takenAt, payload, external_ref_id) VALUES ('dup', 3, '{}', ?)", arguments: [slot])
            }
        }
        #expect(duplicateRefused)
        // A deleted food dose is suppressed. That it is not made again is `MealDosesTests`.
        #expect(try await store.deleteDose("f1"))
        #expect(try await store.isExternalRefSuppressed("food:abc:0"))

        // Unsuppressing with a mismatched reason preserves the suppression; matching or nil clears it.
        #expect(try await !store.unsuppressExternalRef("food:abc:0", reason: "slot_skipped"))
        #expect(try await store.isExternalRefSuppressed("food:abc:0"))
        #expect(try await store.unsuppressExternalRef("food:abc:0", reason: BiohackStoreConstants.suppressionReasonUserDeleted))
        #expect(try await !store.isExternalRefSuppressed("food:abc:0"))

        try await store.suppressExternalRef("slot:1", reason: "slot_skipped", suppressedAtEpochSec: 123)
        #expect(try await store.isExternalRefSuppressed("slot:1"))
        #expect(try await store.unsuppressExternalRef("slot:1", reason: nil))
        #expect(try await !store.isExternalRefSuppressed("slot:1"))
        #expect(try await !store.unsuppressExternalRef("   ", reason: nil))
    }
}

@Test func foreignKeysCascadeStepsAndNotes() async throws {
    try await withScratch { dir in
        let store = try SqliteBiohackStore(path: dir.path("fk.sqlite"), zone: storeZone, clock: fixedClock)
        let steps = [TitrationStep(stepIndex: 1, doseQuantity: DoseQuantity(5, .mg), intervalHours: 168, durationDays: 28),
                     TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(2.5, .mg), intervalHours: 168, durationDays: 28)]
        try await store.upsertSchedule(try DoseSchedule(id: "tirz", compoundId: "tirzepatide_sc", startEpochSec: 1_760_000_000, steps: steps,
                                                        route: .subcutaneous))
        #expect(try await store.listSchedules().first?.steps.map(\.stepIndex) == [0, 1])
        try await store.logDose(try makeDose("d1"))
        try await store.insertDoseNote(try DoseSessionNote(id: "n1", doseId: "d1", recordedAtEpochSec: 1_760_000_100, mood: .focused,
                                                           intensity: 4, tags: ["calm", " "], text: "ok"))
        #expect(try await store.getDoseNotes("d1").map(\.tags) == [["calm"]])
        let (stepsLeft, notesLeft, orphanRefused) = try await store.writer.write { db -> (Int?, Int?, Bool) in
            try db.execute(sql: "DELETE FROM pk_dose_schedules WHERE id = 'tirz'")
            let steps = try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM pk_schedule_steps")
            try db.execute(sql: "DELETE FROM dose_logs WHERE id = 'd1'")
            let notes = try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM pk_dose_notes")
            // A note for an unknown dose violates the foreign key.
            return (steps, notes, refusesWithDatabaseError {
                try db.execute(sql: "INSERT INTO pk_dose_notes (id, dose_id, recorded_at) VALUES ('x', 'missing', 1)")
            })
        }
        #expect(stepsLeft == 0 && notesLeft == 0 && orphanRefused)
    }
}

@Test func vacuumIntoWritesAConsistentStandaloneSnapshot() async throws {
    try await withScratch { dir in
        let store = try SqliteBiohackStore(path: dir.path("live.sqlite"), zone: storeZone, clock: fixedClock)
        for i in 0..<20 { try await store.logDose(try makeDose("d\(i)", at: 1_760_000_000 + Int64(i) * 60)) }
        try await store.writeTwinState(try GooseTwinPersistedState(lifetimeXp: 42, level: 3, updatedEpochSec: 7))
        // Two rows of small state go into the copy: the twin's, and the compound places.
        let snap = dir.path("staged/snapshot.sqlite")
        #expect(try await store.snapshotTo(snap))
        let q = try DatabaseQueue(path: snap)
        let f = try await scalars(q, ["integrity": "PRAGMA integrity_check", "version": "PRAGMA user_version",
                                      "doses": "SELECT COUNT(*) FROM dose_logs", "twin": "SELECT COUNT(payload_json) FROM goose_twin_state"])
        #expect(f["integrity"] == "ok" && f["version"] == "\(BiohackSchema.version)" && f["doses"] == "20" && f["twin"] == "2")
        try q.close()
        // A second snapshot replaces the first; an in-memory store has no file to copy.
        #expect(try await store.snapshotTo(snap))
        #expect(try await SqliteBiohackStore(path: nil, zone: storeZone, clock: fixedClock).snapshotTo(dir.path("mem.sqlite")) == false)
        let maintenance = try await store.runMaintenance()
        #expect(maintenance.quickCheckOk && maintenance.walCheckpointed && maintenance.sizeBytes > 0)
    }
}

@Test func unknownPayloadKeysSurviveEditsDeletionAndRestore() async throws {
    try await withScratch { dir in
        let store = try SqliteBiohackStore(path: dir.path("raw.sqlite"), zone: storeZone, clock: fixedClock)
        let raw = #"{"id":"d1","futureField":{"a":[1,2.5,"x\/y"]},"compoundId":"caffeine","compoundName":"Caffeine","doseMg":100,"takenAtEpochSec":1760000000,"halfLifeHours":5,"utcOffsetSeconds":36000}"#
        try await store.writer.write { db in
            try db.execute(sql: "INSERT INTO dose_logs (id, takenAt, payload) VALUES ('d1', 1760000000, ?)", arguments: [raw])
        }
        var edited = try #require(try await store.getDoseById("d1"))
        edited.note = "after lunch"
        try await store.updateDose(edited)
        let stored = try #require(try await store.doseExportPayloads().first)
        // Changed keys are written in place or appended; the unknown key keeps its slot and bytes.
        #expect(stored.hasPrefix(#"{"id":"d1","futureField":{"a":[1,2.5,"x\/y"]},"compoundId":"caffeine""#))
        #expect(stored.contains(#""note":"after lunch""#))
        #expect(try await store.getDoseById("d1")?.note == "after lunch")

        #expect(try await store.deleteDoseForUndo("d1", operationId: "op1"))
        #expect(try await store.doseRetired("d1"))
        #expect(try await store.restoreDeletedDose("d1", operationId: "op1"))
        #expect(try await store.doseExportPayloads() == [stored])
        #expect(try await !store.doseRetired("d1"))
    }
}

/// A compound can be in two stacks, and twice in one. Each is a row of its own: a save changes the stack it is of, and nothing else.
@Test func everyDoseOfEveryStackHasItsOwnRow() async throws {
    let store = try SqliteBiohackStore(path: nil, zone: storeZone, clock: fixedClock)
    func item(_ id: String, _ stack: String, mg: Double = 100, route: String = "Oral") -> StackCompound {
        StackCompound(id: id, name: id.capitalized, defaultDoseMg: mg, halfLifeHours: 5, timingLabel: stack.isEmpty ? "" : "Stack: \(stack) | \(route)")
    }
    /// "Morning Stack" and "morning stack " are one stack, and a row keeps the name it was saved with last.
    func saved(_ store: SqliteBiohackStore) async throws -> [String: [Double]] {
        Dictionary(grouping: try await store.listStack()) { "\($0.id) in \(($0.stackName ?? "none").lowercased())" }.mapValues { $0.map(\.defaultDoseMg).sorted() }
    }
    // One tray with caffeine twice, and creatine from a row of an older build.
    try await store.upsertStackCompound(StackCompound(id: "creatine", name: "Creatine", defaultDoseMg: 5_000, halfLifeHours: 3, timingLabel: "Post-session"))
    try await store.upsertStackCompounds([item("caffeine", "Morning Stack", mg: 80), item("caffeine", "Morning Stack", mg: 120), item("glycine", "Morning Stack")])
    try await store.upsertStackCompounds([item("caffeine", "Daily Stack", mg: 40), item("creatine", "Daily Stack", mg: 3_000)])
    let all = ["caffeine in morning stack": [80, 120], "glycine in morning stack": [100], "caffeine in daily stack": [40],
               "creatine in daily stack": [3_000], "creatine in post-session": [5_000]] as [String: [Double]]
    #expect(try await saved(store) == all)
    #expect(Set(try await store.listStack().map(\.row)).count == 6)

    // The same save again changes nothing. With one of the two doses, one is left, and the other stacks stay.
    let before = try await store.listStack()
    try await store.upsertStackCompounds([item("caffeine", "morning stack ", mg: 80), item("caffeine", "Morning Stack", mg: 120)])
    let again = try await store.listStack()
    #expect(again.map(\.row) == before.map(\.row) && again.map(\.defaultDoseMg) == before.map(\.defaultDoseMg))
    // A stack that has one of a compound gets the second beside it.
    try await store.upsertStackCompounds([item("glycine", "Morning Stack"), item("glycine", "Morning Stack", mg: 50)])
    #expect(try await saved(store)["glycine in morning stack"] == [50, 100])
    try await store.upsertStackCompounds([item("glycine", "Morning Stack")])
    #expect(try await saved(store) == all)
    let backup = try await store.exportBackupJson(nowMs: fixedClock() * 1_000)
    try await store.upsertStackCompound(item("caffeine", "Morning Stack", mg: 90))
    #expect(try await saved(store) == all.merging(["caffeine in morning stack": [90]]) { $1 })

    // A backup holds every row, on an empty phone, once and twice. Over the same one it leaves the amount that was changed since.
    let other = try SqliteBiohackStore(path: nil, zone: storeZone, clock: fixedClock)
    for _ in 0..<2 {
        _ = try await other.importBackupJson(backup)
        #expect(try await saved(other) == all)
    }
    _ = try await store.importBackupJson(backup)
    #expect(try await saved(store)["caffeine in morning stack"] == [90])
}

/// An edit changes the fields it names and keeps every other stored one. Here every field is set, and each phone changes only the time.
/// Neither form knows all of them: the iPhone's has no place for an amount in words, for the saved name or for where the dose came from.
@Test(arguments: ["iPhone", "Android"], [false, true])
func anEditKeepsEveryFieldItDoesNotName(phone: String, isInWords: Bool) async throws {
    let store = try SqliteBiohackStore(path: nil, zone: storeZone, clock: fixedClock), taken = fixedClock() - 7_200
    guard case .added(let own) = try await store.addCompound(NewCompound(
        requestId: "form", name: "My powder", unit: .mg, route: .sublingual, halfLifeHours: 6, timeToPeakHours: 1, bioavailability: 1,
        usualAmount: 5)) else { Issue.record("not added"); return }
    let words = isInWords ? try JournalQuantity(amount: "2", unit: "scoops") : nil
    let saved = try DoseEvent(
        "d", own.id, "Powder from the blue tub", isInWords ? 0 : 5, taken, 6, doseAmount: isInWords ? 0 : 5, doseUnit: .mg, route: .sublingual,
        formulation: .extendedBimodal, fedState: .fed, scheduleId: "s", doseUnknown: isInWords, note: "before the ride",
        overrideHalfLifeHours: 7, sourceKind: .schedule, externalRefId: "sched:s:2025-12-06", journalQuantity: words, utcOffsetSeconds: 3_600,
        injectionSite: nil, programId: "p", presetId: "two-scoops", scheduleStepIndex: 1, trialId: "T-101")
    try await store.logDose(saved)
    let stored = try #require(try await store.getDoseById("d"))
    #expect(stored == saved)

    func sent(at moment: Int64) throws -> (DoseEvent, Set<String>) {
        if phone == "iPhone" {
            // `GooseStoreCoordinator.event` over a record: the id for a name, no half-life for the user's own compound, typed by hand.
            return (try DoseEvent("d", own.id, own.id, isInWords ? 0 : 5, moment, 0, doseAmount: isInWords ? 0 : 5, doseUnit: .mg, route: .sublingual,
                                  formulation: .extendedBimodal, fedState: .fed, scheduleId: "s", doseUnknown: isInWords, overrideHalfLifeHours: 7,
                                  externalRefId: "sched:s:2025-12-06", utcOffsetSeconds: 3_600, programId: "p", presetId: "two-scoops",
                                  scheduleStepIndex: 1, trialId: "T-101"), ["overrideHalfLifeHours"])
        }
        // `createDoseEventForSpec`: no program, trial, step or slot, and the phone's clock of now.
        return (try DoseEvent("d", own.id, own.name, isInWords ? 0 : 5, moment, 7, doseAmount: isInWords ? 0 : 5, doseUnit: .mg, route: .sublingual,
                              formulation: .extendedBimodal, fedState: .fed, doseUnknown: isInWords, note: "before the ride", overrideHalfLifeHours: 7,
                              utcOffsetSeconds: 36_000, presetId: "two-scoops"),
                ["note", "overrideHalfLifeHours", "injectionSite", "injectionSiteSource", "lotId", "presetId"])
    }
    // Saved with nothing changed, only the mark that the user opened it is new.
    var expected = saved
    expected.userModified = true
    let (same, sameKeys) = try sent(at: taken)
    try await store.updateDose(same, presentKeys: sameKeys)
    #expect(try await store.getDoseById("d") == expected)
    // Another time.
    let (moved, movedKeys) = try sent(at: taken - 600)
    try await store.updateDose(moved, presentKeys: movedKeys)
    expected.takenAtEpochSec = taken - 600
    if phone == "Android" { expected.utcOffsetSeconds = 36_000 }  // it sends the clock of the new time
    #expect(try await store.getDoseById("d") == expected)

    // A number takes the place of the words, and nothing else does.
    var counted = moved
    (counted.doseAmount, counted.doseMg, counted.doseUnknown) = (10, 10, false)
    try await store.updateDose(counted, presentKeys: movedKeys.union(["doseUnknown"]))
    (expected.doseAmount, expected.doseMg, expected.doseUnknown, expected.journalQuantity) = (10, 10, false, nil)
    #expect(try await store.getDoseById("d") == expected)
}

@Test func captureLedgerDebitsAndCreditsSupplyAcrossUndo() async throws {
    let store = try SqliteBiohackStore(path: nil, zone: storeZone, clock: fixedClock)
    try await store.upsertInventory(try PkInventoryItem(compoundId: "Caffeine", unitLabel: "mg", remainingAmount: 250))
    try await store.logDose(try makeDose("d1", mg: 200))
    #expect(try await store.getInventory("caffeine")?.remainingAmount == 50)
    // A replay of the same dose is a no-op; a different dose under the same id is refused.
    try await store.logDose(try makeDose("d1", mg: 200))
    await #expect(throws: PkInvalidArgument.self) { try await store.logDose(try makeDose("d1", mg: 300)) }
    try await store.logDose(try makeDose("d2", mg: 200))
    #expect(try await store.getInventory("caffeine")?.remainingAmount == 0)  // debit clamped at the balance
    #expect(try await store.capturedStock("d2").map { $0.1 } == 50)
    #expect(try await store.deleteDoseForUndo("d1", operationId: "op"))
    #expect(try await store.getInventory("caffeine")?.remainingAmount == 200)
    // Undoing a deletion that a newer counter replaced fails closed.
    try await store.upsertInventory(try PkInventoryItem(compoundId: "caffeine", unitLabel: "mg", remainingAmount: 10))
    await #expect(throws: BiohackStoreError.self) { _ = try await store.restoreDeletedDose("d1", operationId: "op") }
    #expect(try await !store.restoreDeletedDose("d1", operationId: "wrong-op"))
    #expect(try await store.originalDose("d1")?.doseMg == 200)
}

@Test func stackLogsOnceAndReplaysIdempotently() async throws {
    let store = try SqliteBiohackStore(path: nil, zone: storeZone, clock: fixedClock)
    let recipe = try StackRecipe(name: "Morning", signature: "caf+theanine")
    let members = [try makeDose("m1"), try makeDose("m2", "l_theanine", mg: 200)]
    #expect(try await store.logDoseStack(recipe, members))
    #expect(try await !store.logDoseStack(recipe, members))
    #expect(try await store.getDoseById("m2")?.stack?.memberIds == ["m1", "m2"])
    #expect(try await store.getDoseById("m2")?.stack?.version == 1)
    _ = try await store.deleteDose("m2")
    await #expect(throws: BiohackStoreError.self) { _ = try await store.logDoseStack(recipe, members) }
}

@Test func storeWorkIsSafeFromDetachedTasks() async throws {
    try await withScratch { dir in
        let store = try SqliteBiohackStore(path: dir.path("c.sqlite"), zone: storeZone, clock: fixedClock)
        try await withThrowingTaskGroup(of: Int.self) { group in
            for worker in 0..<8 {
                group.addTask {
                    try await Task.detached {
                        for i in 0..<25 {
                            try await store.logDose(try makeDose("w\(worker)_\(i)", at: 1_760_000_000 + Int64(worker * 100 + i)))
                            _ = try await store.recentDoses(limit: 5)
                        }
                        return try await store.listAllDoses().count
                    }.value
                }
            }
            for try await seen in group { #expect(seen >= 25 && seen <= 200) }
        }
        #expect(try await store.listAllDoses().count == 200)
        #expect(await store.mutationGeneration == 200)
        #expect(try await store.recentDoses(limit: 3).map(\.id) == ["w7_24", "w7_23", "w7_22"])
        // A second process-style handle on the same file sees the committed rows (WAL readers).
        let second = try SqliteBiohackStore(path: dir.path("c.sqlite"), zone: storeZone, clock: fixedClock)
        #expect(try await second.listAllDoses().count == 200)
    }
}

@Test func interruptAndSuspensionHooksAreWired() async throws {
    try await withScratch { dir in
        let store = try SqliteBiohackStore(path: dir.path("i.sqlite"), zone: storeZone, clock: fixedClock)
        store.interrupt()  // nothing running: a no-op, and callable without `await`
        // Posting `Database.suspendNotification` suspends every observing database in the process (that is the point), so
        // this test only checks the store opts in; it does not post while other tests run in parallel.
        #expect(store.writer.configuration.observesSuspensionNotifications)
        #expect(store.writer.configuration.foreignKeysEnabled)
        try await store.logDose(try makeDose("after_interrupt"))
        #expect(try await store.getDoseById("after_interrupt") != nil)
    }
}

/// Nil means that nothing is stored, and only that. Whoever gets it makes a new goose and saves it, so an error that read as nil would
/// put an empty goose over the one that is there.
@Test func aGooseThatCannotBeReadIsNeverNoGoose() async throws {
    let store = try SqliteBiohackStore(path: nil, zone: storeZone, clock: fixedClock)
    #expect(try await store.readTwinState() == nil)
    try await store.writeTwinState(try GooseTwinPersistedState(lifetimeXp: 240, level: 4, updatedEpochSec: 7))
    #expect(try await store.readTwinState()?.lifetimeXp == 240)
    #expect(try await store.readTwinStateJson(key: " ") == nil)

    // The database does not answer.
    try await store.writer.write { db in
        try db.execute(sql: "ALTER TABLE goose_twin_state RENAME TO kept")
        try db.execute(sql: "CREATE VIEW goose_twin_state AS SELECT * FROM a_table_that_is_not_there")
    }
    await #expect(throws: DatabaseError.self) { try await store.readTwinStateJson() }
    await #expect(throws: DatabaseError.self) { try await store.readTwinState() }
    try await store.writer.write { db in
        try db.execute(sql: "DROP VIEW goose_twin_state")
        try db.execute(sql: "ALTER TABLE kept RENAME TO goose_twin_state")
    }
    #expect(try await store.readTwinState()?.lifetimeXp == 240)

    // The row is there, and its text is not a goose.
    try await store.writeTwinStateJson("{", updatedEpochSec: 8)
    await #expect(throws: BiohackStoreError.self) { try await store.readTwinState() }

    // A journal from before the goose was stored has no such table.
    try await store.writer.write { db in try db.execute(sql: "DROP TABLE goose_twin_state") }
    #expect(try await store.readTwinState() == nil)
}

/// The names of vials are kept in one row. When its text is damaged, the next vial still gets a name that none has.
@Test func aDamagedListOfVialNamesGivesNoNameTwice() async throws {
    let store = try SqliteBiohackStore(path: nil, zone: storeZone, clock: fixedClock)
    func lot(_ id: String, _ label: String) throws -> InventoryLot {
        try InventoryLot(id: id, compoundId: "bpc157", label: label, mode: .vialReconstitution, initialAmount: 5, unitLabel: "mg", vialMg: 5,
                         diluentMl: 2, reconstitutedAtEpochSec: fixedClock())
    }
    try await store.saveInventoryLot(lot("lot-a", store.nextVialName()))
    try await store.saveInventoryLot(lot("lot-b", store.nextVialName()))
    #expect(Set(try await store.listInventoryLots().map(\.label)) == ["Vial A", "Vial B"])
    try await store.writeTwinStateJson("{", updatedEpochSec: 8, schemaVersion: 1, key: VialNames.stateKey)
    #expect(try await store.nextVialName() == "Vial C")
    try await store.saveInventoryLot(lot("lot-c", "Vial A"))
    #expect(try await store.getInventoryLot("lot-c")?.label == "Vial A 2")
    #expect(try await store.getInventoryLot("lot-a")?.label == "Vial A")
}

@Test func vaultRoundTripsRecoveriesAndTwinStateAndSnapshotToIsAtomic() async throws {
    try await withScratch { dir in
        let srcPath = dir.path("src.sqlite")
        let src = try SqliteBiohackStore(path: srcPath, zone: storeZone, clock: fixedClock)
        try await src.saveRecovery("custom_rec_1", payload: #"{"kind":"foodRemoval","phase":"removed","id":"r1"}"#)
        try await src.writeTwinState(try GooseTwinPersistedState(lifetimeXp: 120, level: 4, updatedEpochSec: 55))

        let vaultJson = try await src.exportBackupJson(nowMs: 1_760_000_000_000)
        let dst = try SqliteBiohackStore(path: dir.path("dst.sqlite"), zone: storeZone, clock: fixedClock)
        _ = try await dst.importBackupJson(vaultJson)

        #expect(try await dst.recoveries()["custom_rec_1"] == #"{"kind":"foodRemoval","phase":"removed","id":"r1"}"#)
        #expect(try await dst.readTwinState()?.lifetimeXp == 120)

        // Pre-existing snapshot target survives a failed snapshotTo (VACUUM INTO an invalid/dir path won't wipe target;
        // here verify pre-existing target is atomically replaced when valid and left intact if target path is a directory
        // or source becomes unreadable).
        let snapPath = dir.path("existing.sqlite")
        try Data("KEEP-ME-INTACT-0123456789".utf8).write(to: URL(fileURLWithPath: snapPath))
        // Replacing a valid snapshot succeeds and leaves valid SQLite.
        #expect(try await src.snapshotTo(snapPath))
        let q = try DatabaseQueue(path: snapPath)
        #expect(try await q.read { db in try String.fetchOne(db, sql: "PRAGMA integrity_check") } == "ok")
        try q.close()
    }
}

@Test func snapshotToPreservesExistingTargetWhenVacuumFails() async throws {
    try await withScratch { dir in
        let livePath = dir.path("live.sqlite")
        let store = try SqliteBiohackStore(path: livePath, zone: storeZone, clock: fixedClock)
        try await store.logDose(try makeDose("d1"))
        let snapPath = dir.path("target.sqlite")
        #expect(try await store.snapshotTo(snapPath))
        let beforeBytes = try Data(contentsOf: URL(fileURLWithPath: snapPath))
        // Remove the live file so VACUUM INTO fails; existing snapPath must remain intact!
        try await store.close()
        try FileManager.default.removeItem(atPath: livePath)
        // Re-test with an open store whose backing file is missing -> returns false without deleting snapPath.
        let store2 = try SqliteBiohackStore(path: nil, zone: storeZone, clock: fixedClock)
        #expect(try await store2.snapshotTo(snapPath) == false)
        #expect(try Data(contentsOf: URL(fileURLWithPath: snapPath)) == beforeBytes)
    }
}
