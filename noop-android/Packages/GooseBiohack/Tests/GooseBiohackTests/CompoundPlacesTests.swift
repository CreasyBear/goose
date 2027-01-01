import Foundation
@testable import GooseBiohack
import Testing

/// Breaks when a compound changes its colour: a place is given in the order of first logging, only to a compound with a
/// curve, and stays through a delete, a restore and a move to another phone.
@Test func aCompoundKeepsThePlaceItWasFirstLoggedInto() async throws {
    try await withScratch { dir in
        let path = dir.path("places.sqlite")
        let first = try SqliteBiohackStore(path: path, zone: storeZone, clock: fixedClock)
        #expect(try await first.compoundPlaces().isEmpty)
        try await first.logDose(try makeDose("s1", "semaglutide_sc", mg: 0.25))
        // Earlier on the clock, but logged second: nothing that has a place moves.
        try await first.logDose(try makeDose("c1", "caffeine", at: 1_759_000_000))
        // No curve, no place.
        try await first.logDose(try makeDose("m1", "magnesium_glycinate"))
        let both = ["semaglutide_sc": 0, "caffeine": 1]
        #expect(try await first.compoundPlaces() == both)

        #expect(try await first.deleteDose("s1"))
        #expect(try await first.compoundPlaces() == both)
        try await first.logDose(try makeDose("t1", "l_theanine"))
        let three = both.merging(["l_theanine": 2]) { a, _ in a }
        #expect(try await first.compoundPlaces() == three)

        // A copy of the file, as a full backup carries it.
        let copy = dir.path("copy.sqlite")
        #expect(try await first.snapshotTo(copy))
        #expect(try await SqliteBiohackStore(readOnlyPath: copy, zone: storeZone, clock: fixedClock).compoundPlaces() == three)

        // The vault, read into a phone that has logged for itself: the file's places hold, its own compound finds a free one.
        let vault = try await first.exportBackupJson(nowMs: 1)
        let second = try SqliteBiohackStore(path: dir.path("second.sqlite"), zone: storeZone, clock: fixedClock)
        try await second.logDose(try makeDose("mel", "melatonin_ir", mg: 1))
        _ = try await second.importBackupJson(vault)
        #expect(try await second.compoundPlaces() == three.merging(["melatonin_ir": 3]) { a, _ in a })
        try await second.clearAll()
        #expect(try await second.compoundPlaces().isEmpty)
    }
}

/// A store from before places were stored: a read-only open and the first open for writing give the same places, by first
/// dose and then by id.
@Test func anOlderStoreGetsItsPlacesByFirstDose() async throws {
    try await withScratch { dir in
        let path = dir.path("older.sqlite")
        let store = try SqliteBiohackStore(path: path, zone: storeZone, clock: fixedClock)
        try await store.logDose(try makeDose("t1", "l_theanine", at: 1_760_000_000))
        try await store.logDose(try makeDose("s1", "semaglutide_sc", mg: 0.25, at: 1_759_000_000))
        try await store.logDose(try makeDose("c1", "caffeine", at: 1_760_000_000))
        try await store.writer.write { db in try db.execute(sql: "DELETE FROM goose_twin_state WHERE state_key = 'compound_places'") }
        try await store.close()

        let expected = ["semaglutide_sc": 0, "caffeine": 1, "l_theanine": 2]
        let readOnly = try SqliteBiohackStore(readOnlyPath: path, zone: storeZone, clock: fixedClock)
        #expect(try await readOnly.compoundPlaces() == expected)
        #expect(try await readOnly.readTwinStateJson(key: "compound_places") == nil)
        try await readOnly.close()
        let opened = try SqliteBiohackStore(path: path, zone: storeZone, clock: fixedClock)
        #expect(try await opened.readTwinStateJson(key: "compound_places") == #"{"caffeine":1,"l_theanine":2,"semaglutide_sc":0}"#)
        #expect(try await opened.compoundPlaces() == expected)
    }
}
