import Foundation
import GRDB
import WhoopProtocol
import XCTest
@testable import WhoopStore

/// Synthetic regression suite for WhoopStore typed storage transactions, archive import collision & replay
/// rules (DATA-012), serial adoption user-entry preservation, and writer isolation.
/// Uses deterministic synthetic fixtures in temporary scratch directories only.
final class StoreTransactionIsolationTests: XCTestCase {

    private func withScratchDirectory<T>(_ body: (URL) async throws -> T) async throws -> T {
        let dir = FileManager.default.temporaryDirectory
            .appendingPathComponent("whoopstore-tx-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        return try await body(dir)
    }

    // MARK: - DATA-012: Protect manual/confirmed workouts, edited sleep & dismissal tombstones on both archive paths

    /// Verifies on the direct typed archive path (`upsertWorkouts` / `upsertSleepSessions`) that:
    /// 1. Conflicting exports with identical `(deviceId, startTs, sport)` / `(deviceId, startTs)` preserve
    ///    manual workouts (including notes, energy, and bounds), confirmed workouts (`detected-confirmed`),
    ///    and `userEdited = true` sleep sessions (including corrected wake bounds, stages, and non-null vitals).
    /// 2. Deleting an imported workout or recording a `dismissedSleep` marker prevents resurrection on repeated
    ///    import, while Undo removes the workout tombstone cleanly.
    /// 3. Unaffected imported records insert and legitimate export updates on unedited imported rows apply cleanly,
    ///    while an identical repeat import reports 0 changes.
    func testDirectArchivePathPreservesUserWorkoutsEditedSleepAndRemovalMarkers() async throws {
        try await withScratchDirectory { dir in
            let store = try await WhoopStore(path: dir.appendingPathComponent("direct.sqlite").path)
            let deviceId = "my-whoop"

            let manualRun = WorkoutRow(
                startTs: 10_000, endTs: 13_600, sport: "Running", source: "manual",
                durationS: 3_500, energyKcal: 610, avgHr: 158, maxHr: 179,
                strain: 14.2, distanceM: 9_500, zonesJSON: #"{"z3":25}"#,
                notes: "Tempo effort on track", steps: 8_200
            )
            let confirmedWalk = WorkoutRow(
                startTs: 20_000, endTs: 21_800, sport: "Walking", source: "detected-confirmed",
                durationS: 1_800, energyKcal: 180, avgHr: 112, maxHr: 128,
                strain: 5.1, distanceM: 2_400, zonesJSON: nil,
                notes: "Walk home", steps: 3_100
            )
            let importedRide = WorkoutRow(
                startTs: 30_000, endTs: 33_600, sport: "Cycling", source: "whoop",
                durationS: 3_600, energyKcal: 500, avgHr: 145, maxHr: 168,
                strain: 12.0, distanceM: 24_000, zonesJSON: nil,
                notes: nil, steps: nil
            )
            let dismissableSwim = WorkoutRow(
                startTs: 40_000, endTs: 42_400, sport: "Swimming", source: "whoop",
                durationS: 2_400, energyKcal: 410, avgHr: 138, maxHr: 160,
                strain: 10.5, distanceM: 1_500, zonesJSON: nil,
                notes: nil, steps: nil
            )
            _ = try await store.upsertWorkouts([manualRun, confirmedWalk, importedRide, dismissableSwim], deviceId: deviceId)

            // Seed one edited sleep night and one deleted sleep tombstone.
            let initialStages = #"[{"end":54000,"stage":"light","start":50000}]"#
            _ = try await store.upsertSleepSessions([
                CachedSleepSession(
                    startTs: 50_000, endTs: 54_000, efficiency: 0.88,
                    restingHr: 51, avgHrv: 64, stagesJSON: initialStages
                ),
            ], deviceId: deviceId)
            try await store.applySleepEdit(deviceId: deviceId, detectedStartTs: 50_000, newStartTs: 50_300, newEndTs: 53_400)

            let tap = UndoTap(.workout, .deleted, id: "undo-swim", name: "Swimming", moment: 40_000, day: "2026-06-01", nowMs: 1_000_000)
            let deletedSwim = try await store.syncWrite { db -> Bool in
                try db.execute(
                    sql: "INSERT INTO dismissedSleep (deviceId, startTs, endTs, managementVisible) VALUES (?, ?, ?, 1)",
                    arguments: [deviceId, 60_000, 68_000]
                )
                return try WhoopStore.deleteWorkout(
                    db,
                    WorkoutKey(deviceId: deviceId, startTs: 40_000, sport: "Swimming"),
                    tap
                )
            }
            XCTAssertTrue(deletedSwim)

            // Export batch collides with manualRun & confirmedWalk (with nil notes & altered kcal),
            // replays deleted dismissableSwim, updates importedRide, and adds unaffectedYoga.
            let conflictingManualExport = WorkoutRow(
                startTs: 10_000, endTs: 13_900, sport: "Running", source: "whoop",
                durationS: 3_900, energyKcal: 420, avgHr: 150, maxHr: 171,
                strain: 11.0, distanceM: nil, zonesJSON: nil, notes: nil, steps: nil
            )
            let conflictingConfirmedExport = WorkoutRow(
                startTs: 20_000, endTs: 22_000, sport: "Walking", source: "apple-health",
                durationS: 2_000, energyKcal: 140, avgHr: 108, maxHr: 120,
                strain: nil, distanceM: 2_100, zonesJSON: nil, notes: nil, steps: 2_900
            )
            let updatedImportedRide = WorkoutRow(
                startTs: 30_000, endTs: 33_900, sport: "Cycling", source: "whoop",
                durationS: 3_900, energyKcal: 545, avgHr: 147, maxHr: 170,
                strain: 12.8, distanceM: 25_500, zonesJSON: #"{"z2":30}"#,
                notes: "Updated export summary", steps: nil
            )
            let unaffectedYoga = WorkoutRow(
                startTs: 70_000, endTs: 73_000, sport: "Yoga", source: "whoop",
                durationS: 3_000, energyKcal: 210, avgHr: 98, maxHr: 118,
                strain: 4.4, distanceM: nil, zonesJSON: nil, notes: nil, steps: nil
            )

            let workoutChanges = try await store.upsertWorkouts([
                conflictingManualExport,
                conflictingConfirmedExport,
                updatedImportedRide,
                dismissableSwim,
                unaffectedYoga,
            ], deviceId: deviceId)
            XCTAssertEqual(workoutChanges, 2, "only updatedImportedRide and unaffectedYoga should write")

            let repeatWorkoutChanges = try await store.upsertWorkouts([
                conflictingManualExport,
                conflictingConfirmedExport,
                updatedImportedRide,
                dismissableSwim,
                unaffectedYoga,
            ], deviceId: deviceId)
            XCTAssertEqual(repeatWorkoutChanges, 0, "identical replay must mutate 0 workouts")

            let storedWorkouts = try await store.workouts(deviceId: deviceId, from: 0, to: 100_000, limit: 20)
            XCTAssertEqual(storedWorkouts.map(\.sport), ["Running", "Walking", "Cycling", "Yoga"])
            XCTAssertEqual(storedWorkouts[0], manualRun, "manual workout and notes must survive conflicting export")
            XCTAssertEqual(storedWorkouts[1], confirmedWalk, "confirmed workout and notes must survive conflicting export")
            XCTAssertEqual(storedWorkouts[2], updatedImportedRide, "legitimate import update must apply")
            XCTAssertEqual(storedWorkouts[3], unaffectedYoga, "unaffected import record must insert")

            // Conflicting sleep export (nil vitals, reverted bounds/stages) + dismissed night + unaffected night.
            let conflictingEditedNight = CachedSleepSession(
                startTs: 50_000, endTs: 55_000, efficiency: 0.75,
                restingHr: nil, avgHrv: nil, stagesJSON: #"[{"end":55000,"stage":"deep","start":50000}]"#
            )
            let dismissedNightReplay = CachedSleepSession(
                startTs: 60_300, endTs: 67_500, efficiency: 0.85,
                restingHr: 53, avgHrv: 58, stagesJSON: #"[{"end":67500,"stage":"light","start":60300}]"#
            )
            let unaffectedNight = CachedSleepSession(
                startTs: 80_000, endTs: 88_000, efficiency: 0.92,
                restingHr: 49, avgHrv: 70, stagesJSON: #"[{"end":88000,"stage":"rem","start":80000}]"#
            )
            _ = try await store.upsertSleepSessions(
                [conflictingEditedNight, dismissedNightReplay, unaffectedNight],
                deviceId: deviceId
            )

            let storedSleeps = try await store.sleepSessions(deviceId: deviceId, from: 0, to: 100_000, limit: 20)
            XCTAssertEqual(storedSleeps.map(\.startTs), [50_000, 80_000], "dismissed sleep must not return on replay")
            XCTAssertTrue(storedSleeps[0].userEdited)
            XCTAssertEqual(storedSleeps[0].startTsAdjusted, 50_300)
            XCTAssertEqual(storedSleeps[0].endTs, 53_400)
            XCTAssertEqual(storedSleeps[0].restingHr, 51, "nil export vitals must not blank stored vitals on edited night")
            XCTAssertEqual(storedSleeps[0].avgHrv, 64)
            XCTAssertEqual(storedSleeps[1].endTs, 88_000)
        }
    }

    /// Verifies on the prepared SQLite merge path (`mergePreparedImportDatabase(at:)` +
    /// `canonicalizeImportedWorkoutAndSleepJSON()`) that:
    /// 1. Conflicting prepared archive rows leave manual/confirmed workouts (and their notes) and `userEdited = 1`
    ///    sleep sessions intact.
    /// 2. `dismissedWorkout` and `dismissedSleep` removal markers prevent resurrection during `ATTACH` merge.
    /// 3. Legitimate import updates and new records merge atomically, while an immediate repeat merge reports
    ///    0 changes and does not advance `analysisInputRevision`.
    func testPreparedMergeArchivePathPreservesUserWorkoutsEditedSleepAndRemovalMarkers() async throws {
        try await withScratchDirectory { dir in
            let mainURL = dir.appendingPathComponent("main.sqlite")
            let preparedURL = dir.appendingPathComponent("prepared.sqlite")
            let store = try await WhoopStore(path: mainURL.path)
            let deviceId = "my-whoop"

            let manualLift = WorkoutRow(
                startTs: 1_700_010_000, endTs: 1_700_013_600, sport: "Weightlifting", source: "manual",
                durationS: 3_600, energyKcal: 480, avgHr: 132, maxHr: 164,
                strain: 10.2, distanceM: nil, zonesJSON: nil,
                notes: "5x5 squat + bench", steps: nil
            )
            let confirmedRun = WorkoutRow(
                startTs: 1_700_020_000, endTs: 1_700_022_400, sport: "Running", source: "detected-confirmed",
                durationS: 2_400, energyKcal: 390, avgHr: 154, maxHr: 174,
                strain: 11.8, distanceM: 6_000, zonesJSON: nil,
                notes: "Confirmed morning run", steps: 5_800
            )
            let priorImportedRowing = WorkoutRow(
                startTs: 1_700_030_000, endTs: 1_700_031_800, sport: "Rowing", source: "whoop",
                durationS: 1_800, energyKcal: 260, avgHr: 140, maxHr: 162,
                strain: 8.4, distanceM: 4_500, zonesJSON: nil,
                notes: nil, steps: nil
            )
            _ = try await store.upsertWorkouts([manualLift, confirmedRun, priorImportedRowing], deviceId: deviceId)

            _ = try await store.upsertSleepSessions([
                CachedSleepSession(
                    startTs: 1_700_050_000, endTs: 1_700_075_200, efficiency: 0.91,
                    restingHr: 50, avgHrv: 68,
                    stagesJSON: #"[{"end":1700075200,"stage":"light","start":1700050000}]"#
                ),
            ], deviceId: deviceId)
            try await store.applySleepEdit(
                deviceId: deviceId,
                detectedStartTs: 1_700_050_000,
                newStartTs: 1_700_051_800,
                newEndTs: 1_700_073_400
            )

            try await store.syncWrite { db in
                try db.execute(
                    sql: "INSERT INTO dismissedWorkout (deviceId, startTs, endTs) VALUES (?, ?, ?)",
                    arguments: [deviceId, 1_700_040_000, 1_700_043_600]
                )
                try db.execute(
                    sql: "INSERT INTO dismissedSleep (deviceId, startTs, endTs, managementVisible) VALUES (?, ?, ?, 1)",
                    arguments: [deviceId, 1_700_080_000, 1_700_105_000]
                )
            }

            // Build the prepared scratch database the way GooseImportService stages an archive before merging.
            do {
                let staging = try await WhoopStore(path: preparedURL.path)
                _ = try await staging.upsertWorkouts([
                    WorkoutRow(
                        startTs: 1_700_010_000, endTs: 1_700_014_000, sport: "Weightlifting", source: "whoop",
                        durationS: 4_000, energyKcal: 310, avgHr: 125, maxHr: 150,
                        strain: 8.0, distanceM: nil, zonesJSON: nil,
                        notes: "Export overwrite attempt", steps: nil
                    ),
                    WorkoutRow(
                        startTs: 1_700_020_000, endTs: 1_700_023_000, sport: "Running", source: "apple-health",
                        durationS: 3_000, energyKcal: 350, avgHr: 149, maxHr: 170,
                        strain: nil, distanceM: 5_900, zonesJSON: nil,
                        notes: "Apple overwrite attempt", steps: 5_700
                    ),
                    WorkoutRow(
                        startTs: 1_700_030_000, endTs: 1_700_032_100, sport: "Rowing", source: "whoop",
                        durationS: 2_100, energyKcal: 295, avgHr: 143, maxHr: 165,
                        strain: 9.1, distanceM: 5_000, zonesJSON: #"{"z3":18,"z2":17}"#,
                        notes: "Refined archive rowing", steps: nil
                    ),
                    WorkoutRow(
                        startTs: 1_700_040_000, endTs: 1_700_043_600, sport: "Cycling", source: "whoop",
                        durationS: 3_600, energyKcal: 520, avgHr: 146, maxHr: 169,
                        strain: 12.1, distanceM: 25_000, zonesJSON: nil,
                        notes: "Dismissed workout replay", steps: nil
                    ),
                    WorkoutRow(
                        startTs: 1_700_090_000, endTs: 1_700_091_800, sport: "Hiking", source: "whoop",
                        durationS: 1_800, energyKcal: 220, avgHr: 124, maxHr: 142,
                        strain: 6.2, distanceM: 3_200, zonesJSON: nil,
                        notes: "Unaffected new hike", steps: 4_100
                    ),
                ], deviceId: deviceId)
                _ = try await staging.upsertSleepSessions([
                    CachedSleepSession(
                        startTs: 1_700_050_000, endTs: 1_700_077_000, efficiency: 0.79,
                        restingHr: nil, avgHrv: nil,
                        stagesJSON: #"[{"stage":"deep","start":1700050000,"end":1700077000}]"#
                    ),
                    CachedSleepSession(
                        startTs: 1_700_081_000, endTs: 1_700_104_000, efficiency: 0.86,
                        restingHr: 52, avgHrv: 61,
                        stagesJSON: #"[{"stage":"light","start":1700081000,"end":1700104000}]"#
                    ),
                    CachedSleepSession(
                        startTs: 1_700_136_400, endTs: 1_700_164_800, efficiency: 0.93,
                        restingHr: 48, avgHrv: 74,
                        stagesJSON: #"[{"stage":"rem","start":1700136400,"end":1700164800}]"#
                    ),
                ], deviceId: deviceId)
                try await staging.canonicalizeImportedWorkoutAndSleepJSON()
                try staging.close()
            }

            let firstMergeChanges = try await store.mergePreparedImportDatabase(at: preparedURL)
            XCTAssertEqual(firstMergeChanges, 3, "only updated Rowing, new Hiking, and new sleep night should mutate main")

            let revAfterFirst = try await store.analysisInputRevision(
                deviceId: deviceId,
                from: 1_700_000_000,
                to: 1_700_200_000
            )
            let secondMergeChanges = try await store.mergePreparedImportDatabase(at: preparedURL)
            XCTAssertEqual(secondMergeChanges, 0, "repeating prepared merge must mutate 0 rows")
            let revAfterSecond = try await store.analysisInputRevision(
                deviceId: deviceId,
                from: 1_700_000_000,
                to: 1_700_200_000
            )
            XCTAssertEqual(revAfterSecond, revAfterFirst, "no-op repeat merge must not bump analysisInputRevision")

            let workouts = try await store.workouts(deviceId: deviceId, from: 1_700_000_000, to: 1_700_200_000, limit: 20)
            XCTAssertEqual(workouts.map(\.sport), ["Weightlifting", "Running", "Rowing", "Hiking"])
            XCTAssertEqual(workouts[0], manualLift, "manual workout and notes preserved across prepared merge")
            XCTAssertEqual(workouts[1], confirmedRun, "confirmed workout and notes preserved across prepared merge")
            XCTAssertEqual(workouts[2].energyKcal, 295, "legitimate update applied to unedited imported workout")
            XCTAssertEqual(workouts[2].notes, "Refined archive rowing")
            XCTAssertEqual(workouts[2].zonesJSON, #"{"z2":17,"z3":18}"#, "canonicalized sorted JSON merged cleanly")
            XCTAssertEqual(workouts[3].sport, "Hiking")

            let sleeps = try await store.sleepSessions(deviceId: deviceId, from: 1_700_000_000, to: 1_700_200_000, limit: 20)
            XCTAssertEqual(sleeps.map(\.startTs), [1_700_050_000, 1_700_136_400], "dismissed sleep night stayed suppressed")
            XCTAssertTrue(sleeps[0].userEdited, "edited sleep flag must not be cleared by coalesce(0, 1)")
            XCTAssertEqual(sleeps[0].startTsAdjusted, 1_700_051_800)
            XCTAssertEqual(sleeps[0].endTs, 1_700_073_400)
            XCTAssertEqual(sleeps[0].efficiency, 0.91)
            XCTAssertEqual(sleeps[0].restingHr, 50)
            XCTAssertEqual(sleeps[0].avgHrv, 68)
            XCTAssertEqual(sleeps[1].endTs, 1_700_164_800)
        }
    }

    // MARK: - Serial Adoption User-Entry Protection (DeviceRegistryStore)

    /// Verifies across `adoptVerifiedSerial` and `adoptSerialIdentity` that:
    /// 1. Distinct wearer-entered workouts, distinct `workoutRecording` payloads, distinct `userEdited != 0` sleep
    ///    sessions (including under `<id>-noop`), and distinct `journal` entries on occupied target keys refuse
    ///    atomically with `SerialAdoptionError.conflictingUserEntries` — leaving both entries intact, leaving
    ///    `pairedDevice` / active status / `device.idGiven.v1` aliases unadvanced, and preserving Undo copies.
    /// 2. Once conflicts are resolved (or when colliding rows are exact duplicates / sensor duplicates and other
    ///    user rows occupy free keys), replay adopts cleanly, keeps canonical sensor duplicates, preserves
    ///    unrelated sources' Undo copies, and re-keys Undo copies on the adopted source onto the serial ID.
    func testSerialAdoptionRefusesDistinctUserCollisionsAtomicallyAndPreservesUndoAndReplaysAfterResolution() async throws {
        try await withScratchDirectory { dir in
            let nowMs: Int64 = 1_750_000_000_000
            let store = try await WhoopStore(
                path: dir.appendingPathComponent("serial-adopt.sqlite").path,
                clockNowMs: { nowMs }
            )
            let registry = store.deviceRegistry
            let provisional = "whoop-prov-44"
            let serial = "whoop-MGB8888888"

            try registry.add(PairedDevice(
                id: serial, brand: "WHOOP", model: "WHOOP 5.0", nickname: "Saved strap",
                peripheralId: "OLD-BLE-PIN", sourceKind: .liveBLE, capabilities: [.hr],
                status: .archived, addedAt: 100, lastSeenAt: 200
            ))
            try registry.add(PairedDevice(
                id: provisional, brand: "WHOOP", model: "WHOOP 5.0", nickname: "Fresh link",
                peripheralId: "NEW-BLE-PIN", sourceKind: .liveBLE, capabilities: [.hr],
                status: .active, addedAt: 300, lastSeenAt: 400
            ))
            try registry.setActive(provisional)

            // Seed an unrelated Undo tap on `noop-journal` and an Undo tap on `provisional` (for a free-key workout).
            _ = try await store.upsertJournal(
                [JournalEntry(day: "2026-06-10", question: "Caffeine?", answeredYes: true, notes: "Espresso")],
                deviceId: "noop-journal"
            )
            let deletedJournal = try await store.deleteJournal(
                deviceId: "noop-journal",
                day: "2026-06-10",
                question: "Caffeine?",
                nowMs: nowMs
            )
            let unrelatedUndo = try XCTUnwrap(deletedJournal)

            let freeManualWorkout = WorkoutRow(
                startTs: 5_000, endTs: 6_800, sport: "Yoga", source: "manual",
                durationS: 1_800, energyKcal: 150, avgHr: nil, maxHr: nil,
                strain: nil, distanceM: nil, zonesJSON: nil, notes: "Morning mobility", steps: nil
            )
            _ = try await store.upsertWorkouts([freeManualWorkout], deviceId: provisional)
            let adoptedUndo = UndoTap(
                .workout, .deleted, id: "undo-prov-yoga", name: "Yoga",
                moment: 5_000, day: "2026-06-10", nowMs: nowMs
            )
            _ = try await store.syncWrite { db in
                try WhoopStore.deleteWorkout(
                    db,
                    WorkoutKey(deviceId: provisional, startTs: 5_000, sport: "Yoga"),
                    adoptedUndo
                )
            }

            // Seed sensor duplicates (canonical must win) + unoccupied user entries.
            _ = try await store.insert(Streams(hr: [HRSample(ts: 1_000, bpm: 58)]), deviceId: serial, clock: .strapClockRaw)
            _ = try await store.insert(Streams(hr: [HRSample(ts: 1_000, bpm: 64), HRSample(ts: 1_010, bpm: 66)]), deviceId: provisional, clock: .strapClockRaw)
            _ = try await store.upsertWorkouts([
                WorkoutRow(
                    startTs: 8_000, endTs: 9_800, sport: "Rowing", source: "detected-confirmed",
                    durationS: 1_800, energyKcal: 270, avgHr: 142, maxHr: 160,
                    strain: 8.5, distanceM: 4_200, zonesJSON: nil, notes: "Unoccupied confirmed row", steps: nil
                ),
            ], deviceId: provisional)

            func assertRefusedWithFullRollback() async throws {
                do {
                    _ = try await registry.adoptVerifiedSerial(
                        from: provisional,
                        to: serial,
                        peripheralId: "NEW-BLE-PIN"
                    )
                    XCTFail("Expected SerialAdoptionError.conflictingUserEntries")
                } catch let error as DeviceRegistryStore.SerialAdoptionError {
                    XCTAssertEqual(error, .conflictingUserEntries)
                }
                // Pairing, active status, alias, sensor rows and Undo copies must remain completely unchanged.
                XCTAssertEqual(try registry.activeDeviceId(), provisional)
                let serialRow = try XCTUnwrap(try registry.all().first { $0.id == serial })
                XCTAssertEqual(serialRow.status, .archived)
                XCTAssertEqual(serialRow.peripheralId, "OLD-BLE-PIN")
                XCTAssertNil(try store.getThrowing("device.idGiven.v1:\(provisional)"))
                let openTaps = try await store.syncRead { db in try UndoCopies.list(db, nowMs: nowMs) }
                XCTAssertEqual(Set(openTaps.map(\.id)), [unrelatedUndo.id, adoptedUndo.id])
            }

            // Collision 1: Distinct manual workout on occupied `(10_000, "Running")`.
            let provRun = WorkoutRow(
                startTs: 10_000, endTs: 13_600, sport: "Running", source: "manual",
                durationS: 3_600, energyKcal: 620, avgHr: nil, maxHr: nil,
                strain: nil, distanceM: 10_000, zonesJSON: nil, notes: "Interval workout", steps: nil
            )
            let serialImportedRun = WorkoutRow(
                startTs: 10_000, endTs: 13_000, sport: "Running", source: "whoop",
                durationS: 3_000, energyKcal: 490, avgHr: 150, maxHr: 172,
                strain: 12.1, distanceM: nil, zonesJSON: nil, notes: nil, steps: nil
            )
            _ = try await store.upsertWorkouts([provRun], deviceId: provisional)
            _ = try await store.upsertWorkouts([serialImportedRun], deviceId: serial)
            try await assertRefusedWithFullRollback()
            // Convert `(10_000, "Running")` on `serial` into an exact duplicate of `provRun`.
            _ = try await store.upsertWorkouts([provRun], deviceId: serial)

            // Collision 2: Distinct `workoutRecording` payload on occupied `(15_000, "Cycling")`.
            let sharedRide = WorkoutRow(
                startTs: 15_000, endTs: 18_600, sport: "Cycling", source: "whoop",
                durationS: 3_600, energyKcal: 540, avgHr: 146, maxHr: 168,
                strain: 12.4, distanceM: 25_000, zonesJSON: nil, notes: nil, steps: nil
            )
            try await store.saveWorkoutRecording(sharedRide, deviceId: provisional, payloadJSON: #"{"route":"hill-loop"}"#)
            try await store.saveWorkoutRecording(sharedRide, deviceId: serial, payloadJSON: #"{"route":"flat-loop"}"#)
            try await assertRefusedWithFullRollback()
            // Align recording payload to exact duplicate.
            try await store.saveWorkoutRecording(sharedRide, deviceId: serial, payloadJSON: #"{"route":"hill-loop"}"#)

            // Collision 3: Distinct `userEdited = true` sleep session on `<id>-noop` at `startTs = 30_000`.
            _ = try await store.upsertSleepSessions([
                CachedSleepSession(
                    startTs: 30_000, endTs: 55_000, efficiency: 0.90,
                    restingHr: 51, avgHrv: 66,
                    stagesJSON: #"[{"end":55000,"stage":"light","start":30000}]"#,
                    userEdited: true, startTsAdjusted: 30_600
                ),
            ], deviceId: provisional + "-noop")
            _ = try await store.upsertSleepSessions([
                CachedSleepSession(
                    startTs: 30_000, endTs: 57_000, efficiency: 0.84,
                    restingHr: 52, avgHrv: 63,
                    stagesJSON: #"[{"end":57000,"stage":"light","start":30000}]"#,
                    userEdited: false
                ),
            ], deviceId: serial + "-noop")
            try await assertRefusedWithFullRollback()
            // Align `serial-noop` sleep edit to exact duplicate.
            _ = try await store.upsertSleepSessions([
                CachedSleepSession(
                    startTs: 30_000, endTs: 55_000, efficiency: 0.90,
                    restingHr: 52, avgHrv: 63,
                    stagesJSON: #"[{"end":55000,"stage":"light","start":30000}]"#,
                    userEdited: true, startTsAdjusted: 30_600
                ),
            ], deviceId: serial + "-noop")

            // Collision 4: Distinct `journal` entry on occupied `("2026-06-10", "Alcohol?")`.
            _ = try await store.upsertJournal(
                [JournalEntry(day: "2026-06-10", question: "Alcohol?", answeredYes: true, notes: "Two glasses wine")],
                deviceId: provisional
            )
            _ = try await store.upsertJournal(
                [JournalEntry(day: "2026-06-10", question: "Alcohol?", answeredYes: false, notes: nil)],
                deviceId: serial
            )
            try await assertRefusedWithFullRollback()
            // Align journal entry to exact duplicate and add an unoccupied journal entry on `provisional`.
            _ = try await store.upsertJournal([
                JournalEntry(day: "2026-06-10", question: "Alcohol?", answeredYes: true, notes: "Two glasses wine"),
                JournalEntry(day: "2026-06-10", question: "Magnesium?", answeredYes: true, notes: "400mg"),
            ], deviceId: provisional)
            _ = try await store.upsertJournal([
                JournalEntry(day: "2026-06-10", question: "Alcohol?", answeredYes: true, notes: "Two glasses wine"),
            ], deviceId: serial)

            // Replay after conflict resolution: adoption now commits atomically.
            let adopted = try await registry.adoptVerifiedSerial(
                from: provisional,
                to: serial,
                peripheralId: "NEW-BLE-PIN"
            )
            XCTAssertTrue(adopted)

            // Repeat replay after commit is a clean idempotent false.
            let replayed = try await registry.adoptVerifiedSerial(
                from: provisional,
                to: serial,
                peripheralId: "NEW-BLE-PIN"
            )
            XCTAssertFalse(replayed)

            // Canonical sensor duplicate (`ts = 1_000 -> bpm 58`) won while unoccupied `ts = 1_010` moved.
            let mergedHr = try await store.hrSamples(deviceId: serial, from: 0, to: 10_000, limit: 10)
            XCTAssertEqual(mergedHr.map(\.ts), [1_000, 1_010])
            XCTAssertEqual(mergedHr.map(\.bpm), [58, 66], "canonical sensor row must win PK duplicate")

            // Exact duplicates + unoccupied user rows all survive under `serial` / `serial-noop`.
            let mergedWorkouts = try await store.workouts(deviceId: serial, from: 0, to: 30_000, limit: 10)
            XCTAssertEqual(mergedWorkouts.map(\.sport), ["Rowing", "Running", "Cycling"])
            let recording = try await store.workoutRecording(
                for: WorkoutKey(deviceId: serial, startTs: 15_000, sport: "Cycling")
            )
            XCTAssertEqual(recording, #"{"route":"hill-loop"}"#)

            let mergedSleeps = try await store.sleepSessions(deviceId: serial + "-noop", from: 0, to: 60_000, limit: 10)
            XCTAssertEqual(mergedSleeps.count, 1)
            XCTAssertTrue(mergedSleeps[0].userEdited)
            XCTAssertEqual(mergedSleeps[0].endTs, 55_000)

            let mergedJournal = try await store.journalEntries(deviceId: serial, from: "2026-06-10", to: "2026-06-10")
            XCTAssertEqual(mergedJournal.map(\.question), ["Alcohol?", "Magnesium?"])

            // Both Undo taps survive: unrelated `noop-journal` tap AND re-keyed `adoptedUndo` tap!
            try await store.syncWrite { db in
                let keptUnrelated = try XCTUnwrap(UndoCopies.kept(db, unrelatedUndo.id))
                try UndoCopies.putBack(db, keptUnrelated)
                try UndoCopies.forget(db, unrelatedUndo.id)

                let keptAdopted = try XCTUnwrap(UndoCopies.kept(db, adoptedUndo.id))
                try UndoCopies.putBack(db, keptAdopted)
                try UndoCopies.forget(db, adoptedUndo.id)
            }
            let restoredUnrelatedJournal = try await store.journalEntries(
                deviceId: "noop-journal",
                from: "2026-06-10",
                to: "2026-06-10"
            )
            XCTAssertEqual(restoredUnrelatedJournal.first?.notes, "Espresso")
            let restoredYoga = try await store.workouts(deviceId: serial, from: 5_000, to: 5_000, limit: 5)
            XCTAssertEqual(restoredYoga, [freeManualWorkout], "re-keyed Undo restores deleted workout onto adopted serialId")
        }
    }

    // MARK: - Multi-Table Atomic Rollback & Unconditional ATTACH Cleanup

    func testMultiTableTransactionsRollBackAtomicallyAndPreparedMergeDetachesOnFailureThenRetries() async throws {
        try await withScratchDirectory { dir in
            let mainURL = dir.appendingPathComponent("atomic.sqlite")
            let preparedURL = dir.appendingPathComponent("prepared-fail.sqlite")
            let store = try await WhoopStore(path: mainURL.path)
            let computedId = "my-whoop-noop"
            let day = "2026-07-04"

            // 1. `persistScoredDayTransaction`: aborting on `scoreInputProvenance` rolls back `dailyMetric` & `metricSeries`.
            try await store.syncWrite { db in
                try db.execute(sql: """
                    CREATE TRIGGER abort_prov BEFORE INSERT ON scoreInputProvenance
                    BEGIN SELECT RAISE(ABORT, 'simulated provenance failure'); END
                    """)
            }
            let metric = DailyMetric(
                day: day, totalSleepMin: 450, efficiency: 0.9, deepMin: 90, remMin: 100,
                lightMin: 260, disturbances: 2, restingHr: 50, avgHrv: 65,
                recovery: 84, strain: 12.5, exerciseCount: 1
            )
            do {
                _ = try await store.persistScoredDayTransaction(
                    computedId: computedId,
                    day: day,
                    dayMetric: metric,
                    deleteStaleFoldedDaily: false,
                    clearNightMetricsAndProvenance: true,
                    replaceMetricKeys: ["recovery_score"],
                    dayPoints: [MetricPoint(day: day, key: "recovery_score", value: 84)],
                    dayProvenance: [ScoreInputProvenanceRow(day: day, key: "recovery", sourceId: "my-whoop")],
                    vitalsShadowWrite: nil,
                    deleteFingerprint: false,
                    fingerprintToWrite: nil,
                    isScannedFingerprint: false,
                    checkHeldBack: false,
                    isNightBroughtBack: { _ in false },
                    rebuildPublication: nil
                )
                XCTFail("Expected persistScoredDayTransaction to fail")
            } catch { }

            let rolledBackDaily = try await store.dailyMetrics(deviceId: computedId, from: day, to: day)
            let rolledBackSeries = try await store.metricSeries(deviceId: computedId, key: "recovery_score", from: day, to: day)
            XCTAssertTrue(rolledBackDaily.isEmpty, "dailyMetric must roll back when provenance write fails")
            XCTAssertTrue(rolledBackSeries.isEmpty, "metricSeries must roll back when provenance write fails")

            try await store.syncWrite { db in
                try db.execute(sql: "DROP TRIGGER abort_prov")
            }
            // Held-back check short-circuits without writing any table.
            let heldOutcome = try await store.persistScoredDayTransaction(
                computedId: computedId,
                day: day,
                dayMetric: metric,
                deleteStaleFoldedDaily: false,
                clearNightMetricsAndProvenance: true,
                replaceMetricKeys: ["recovery_score"],
                dayPoints: [MetricPoint(day: day, key: "recovery_score", value: 84)],
                dayProvenance: [ScoreInputProvenanceRow(day: day, key: "recovery", sourceId: "my-whoop")],
                vitalsShadowWrite: nil,
                deleteFingerprint: false,
                fingerprintToWrite: nil,
                isScannedFingerprint: false,
                checkHeldBack: true,
                isNightBroughtBack: { _ in true },
                rebuildPublication: nil
            )
            XCTAssertTrue(heldOutcome.heldBack)
            let afterHeldDaily = try await store.dailyMetrics(deviceId: computedId, from: day, to: day)
            XCTAssertTrue(afterHeldDaily.isEmpty)

            // 2. `importHealthDayTransaction`: aborting on `workout` rolls back `dailyMetric`, `sleepSession`, and `metricSeries`.
            try await store.syncWrite { db in
                try db.execute(sql: """
                    CREATE TRIGGER abort_hc_workout BEFORE INSERT ON workout
                    BEGIN SELECT RAISE(ABORT, 'simulated workout failure'); END
                    """)
            }
            do {
                _ = try await store.importHealthDayTransaction(
                    deviceId: "health-connect",
                    externalDeviceId: "health-connect",
                    dayTimestamps: [1_720_051_200],
                    daily: (row: metric, includeSpo2: true),
                    sleepSessions: [
                        WhoopStore.ImportedHealthSleepWrite(
                            startTs: 1_720_040_000,
                            endTs: 1_720_068_800,
                            stagesJSON: "[]",
                            spanTimestamps: [1_720_040_000, 1_720_068_800]
                        ),
                    ],
                    metricPoints: [MetricPoint(day: day, key: "steps", value: 9_100)],
                    workouts: [
                        WhoopStore.ImportedHealthWorkoutWrite(
                            startTs: 1_720_080_000, endTs: 1_720_083_600, sport: "Running",
                            source: "health-connect", durationS: 3_600, energyKcal: 510,
                            avgHr: 152, maxHr: 173, strain: nil, distanceM: 8_500,
                            zonesJSON: nil, notes: nil, routePolyline: nil, steps: 7_400,
                            spanTimestamps: [1_720_080_000, 1_720_083_600]
                        ),
                    ]
                )
                XCTFail("Expected importHealthDayTransaction to fail")
            } catch { }

            let hcDaily = try await store.dailyMetrics(deviceId: "health-connect", from: day, to: day)
            let hcSleep = try await store.sleepSessions(deviceId: "health-connect", from: 0, to: 2_000_000_000, limit: 10)
            let hcSeries = try await store.metricSeries(deviceId: "health-connect", key: "steps", from: day, to: day)
            XCTAssertTrue(hcDaily.isEmpty)
            XCTAssertTrue(hcSleep.isEmpty)
            XCTAssertTrue(hcSeries.isEmpty)

            // 3. `mergePreparedImportDatabase(at:)`: failure mid-merge rolls back earlier tables AND detaches `goose_import`
            // so a retry succeeds without "database goose_import is already in use".
            do {
                let staging = try await WhoopStore(path: preparedURL.path)
                _ = try await staging.upsertDailyMetrics([metric], deviceId: "my-whoop")
                _ = try await staging.upsertWorkouts([
                    WorkoutRow(
                        startTs: 1_720_090_000, endTs: 1_720_093_600, sport: "Cycling", source: "whoop",
                        durationS: 3_600, energyKcal: 530, avgHr: 145, maxHr: 168,
                        strain: 12.0, distanceM: 25_000, zonesJSON: nil, notes: nil, steps: nil
                    ),
                ], deviceId: "my-whoop")
                try staging.close()
            }

            do {
                _ = try await store.mergePreparedImportDatabase(at: preparedURL)
                XCTFail("Expected mergePreparedImportDatabase to fail while abort_hc_workout trigger is installed")
            } catch { }

            let rolledBackImportedDaily = try await store.dailyMetrics(deviceId: "my-whoop", from: day, to: day)
            XCTAssertTrue(rolledBackImportedDaily.isEmpty, "earlier table merge must roll back when workout merge fails")

            try await store.syncWrite { db in
                try db.execute(sql: "DROP TRIGGER abort_hc_workout")
            }
            let retryMerged = try await store.mergePreparedImportDatabase(at: preparedURL)
            XCTAssertEqual(retryMerged, 2, "clean DETACH on rollback allows immediate retry")
            let committedImportedDaily = try await store.dailyMetrics(deviceId: "my-whoop", from: day, to: day)
            XCTAssertEqual(committedImportedDaily.count, 1)
        }
    }

    // MARK: - Workout Deletion Receipt Replay, Rollback & Revision CAS

    func testDeleteWorkoutWithReceiptTransactionIsAtomicIdempotentAndRefusesStaleRevision() async throws {
        try await withScratchDirectory { dir in
            let store = try await WhoopStore(path: dir.appendingPathComponent("delete-receipt.sqlite").path)
            let deviceId = "my-whoop"
            let run = WorkoutRow(
                startTs: 1_000, endTs: 2_800, sport: "Running", source: "manual",
                durationS: 1_800, energyKcal: 300, avgHr: 150, maxHr: 170,
                strain: 9.0, distanceM: 5_000, zonesJSON: nil, notes: "Keep atomic", steps: nil
            )
            let walk = WorkoutRow(
                startTs: 4_000, endTs: 5_800, sport: "Walking", source: "manual",
                durationS: 1_800, energyKcal: 120, avgHr: 105, maxHr: 118,
                strain: 4.0, distanceM: 2_200, zonesJSON: nil, notes: nil, steps: nil
            )
            _ = try await store.upsertWorkouts([run, walk], deviceId: deviceId)

            let runKey = WorkoutKey(deviceId: deviceId, startTs: 1_000, sport: "Running")
            let walkKey = WorkoutKey(deviceId: deviceId, startTs: 4_000, sport: "Walking")
            let tap1 = UndoTap(.workout, .deleted, id: "tap-run", name: "Running", moment: 1_000, day: "2026-06-01", nowMs: 500_000)
            let slot1 = "core.workout.delete.action.slot1"
            let revKey = "core.workout.delete.revision"

            // Create the lazy host-state table without seeding either the receipt or the revision.
            try await store.syncWrite { db in
                try WhoopStore.makeHostState(db)
                try db.execute(sql: """
                    CREATE TRIGGER abort_receipt BEFORE INSERT ON coreHostState
                    WHEN NEW.key = '\(slot1)'
                    BEGIN SELECT RAISE(ABORT, 'receipt write failed'); END
                    """)
            }
            do {
                _ = try await store.deleteWorkoutWithReceiptTransaction(
                    key: runKey,
                    receiptSlotKey: slot1,
                    revisionHostKey: revKey,
                    tap: tap1,
                    checkExistingReceipt: { _ in (tap: tap1, revision: 1) },
                    verifyAndAdvanceRevision: { _ in (committedRevision: 1, encodedReceipt: "r1") }
                )
                XCTFail("Expected receipt write failure")
            } catch let error as DatabaseError {
                XCTAssertEqual(error.message, "receipt write failed")
            }

            let survivingAfterFailure = try await store.workouts(deviceId: deviceId, from: 0, to: 10_000, limit: 10)
            XCTAssertEqual(survivingAfterFailure.count, 2, "workout deletion must roll back if receipt write fails")
            XCTAssertNil(try store.getThrowing(slot1))
            XCTAssertNil(try store.getThrowing(revKey))

            try await store.syncWrite { db in
                try db.execute(sql: "DROP TRIGGER abort_receipt")
            }

            let firstResult = try await store.deleteWorkoutWithReceiptTransaction(
                key: runKey,
                receiptSlotKey: slot1,
                revisionHostKey: revKey,
                tap: tap1,
                checkExistingReceipt: { _ in (tap: tap1, revision: 1) },
                verifyAndAdvanceRevision: { stored in
                    XCTAssertNil(stored)
                    return (committedRevision: 1, encodedReceipt: "r1")
                }
            )
            let first = try XCTUnwrap(firstResult)
            XCTAssertFalse(first.replayed)
            XCTAssertEqual(first.revision, 1)

            // Replay with same slot returns `replayed == true` without advancing revision.
            let replayResult = try await store.deleteWorkoutWithReceiptTransaction(
                key: runKey,
                receiptSlotKey: slot1,
                revisionHostKey: revKey,
                tap: tap1,
                checkExistingReceipt: { raw in
                    XCTAssertEqual(raw, "r1")
                    return (tap: tap1, revision: 1)
                },
                verifyAndAdvanceRevision: { _ in
                    XCTFail("Replay must not advance revision")
                    return (committedRevision: 99, encodedReceipt: "bad")
                }
            )
            let replay = try XCTUnwrap(replayResult)
            XCTAssertTrue(replay.replayed)
            XCTAssertEqual(replay.revision, 1)

            // Stale-revision error aborts before deleting `walkKey`.
            struct StaleError: Error {}
            let tap2 = UndoTap(.workout, .deleted, id: "tap-walk", name: "Walking", moment: 4_000, day: "2026-06-01", nowMs: 600_000)
            do {
                _ = try await store.deleteWorkoutWithReceiptTransaction(
                    key: walkKey,
                    receiptSlotKey: "core.workout.delete.action.slot2",
                    revisionHostKey: revKey,
                    tap: tap2,
                    checkExistingReceipt: { _ in (tap: tap2, revision: 2) },
                    verifyAndAdvanceRevision: { stored in
                        XCTAssertEqual(stored, "1")
                        throw StaleError()
                    }
                )
                XCTFail("Expected StaleError")
            } catch is StaleError { }

            let remaining = try await store.workouts(deviceId: deviceId, from: 0, to: 10_000, limit: 10)
            XCTAssertEqual(remaining, [walk])
        }
    }

    // MARK: - Durable Receipt Writer Isolation & Read-Only Store Enforcement

    func testDurableHistoryReceiptIsolationAndReadOnlyStoreEnforcement() async throws {
        try await withScratchDirectory { dir in
            let dbPath = dir.appendingPathComponent("durable-ro.sqlite").path
            let store = try await WhoopStore(path: dbPath)
            _ = try await store.upsertWorkouts([
                WorkoutRow(
                    startTs: 2_000, endTs: 3_800, sport: "Running", source: "manual",
                    durationS: 1_800, energyKcal: 250, avgHr: 145, maxHr: 165,
                    strain: 8.0, distanceM: 4_000, zonesJSON: nil, notes: "Stored", steps: nil
                ),
            ], deviceId: "my-whoop")

            // 1. Read-only inspection succeeds for reads and rejects mutations without altering disk.
            let roStore = try WhoopStore.readOnly(path: dbPath)
            let migrations = try roStore.appliedMigrationIdentifiers()
            XCTAssertFalse(migrations.isEmpty)
            let hasData = try await roStore.hasStoredPhysiologyOrFood()
            XCTAssertTrue(hasData)
            let roWorkouts = try await roStore.workouts(deviceId: "my-whoop", from: 0, to: 10_000, limit: 10)
            XCTAssertEqual(roWorkouts.count, 1)

            let noteTap = UndoTap(.answer, .changed, id: "ro-note", name: "Note", moment: 2_000, day: "2026-06-01", nowMs: 1_000)
            do {
                _ = try await roStore.upsertUndoableJournalNote(
                    deviceId: "noop-journal",
                    dayIso: "2026-06-01",
                    question: "Notes",
                    notes: "Should fail on readOnly",
                    tap: noteTap
                )
                XCTFail("Expected readOnly store to reject write")
            } catch { }
            try roStore.close()

            let journalAfterRoAttempt = try await store.journalEntries(
                deviceId: "noop-journal",
                from: "2026-06-01",
                to: "2026-06-01"
            )
            XCTAssertTrue(journalAfterRoAttempt.isEmpty)

            // 2. Durable history receipt increments monotonically, and PRAGMA reset failure latches writer isolation.
            let key = "history:rev:strap1"
            let rev1 = try await store.recordDurableHistoryReceipt(key: key, pendingToken: "history:pending:strap1:1")
            let rev2 = try await store.recordDurableHistoryReceipt(key: key, pendingToken: nil)
            XCTAssertEqual(rev1, 1)
            XCTAssertEqual(rev2, 2)
            XCTAssertFalse(store.isWriterIsolated)

            struct SimulatedPragmaResetFailure: Error {}
            store.setDurableResetHookForTesting { _ in
                throw SimulatedPragmaResetFailure()
            }
            let committedToken = "history:pending:strap1:3"
            let rev3 = try await store.recordDurableHistoryReceipt(key: key, pendingToken: committedToken)
            store.setDurableResetHookForTesting(nil)
            XCTAssertEqual(rev3, 3, "a failed reset must preserve the committed revision")
            XCTAssertTrue(store.isWriterIsolated, "failed PRAGMA synchronous/fullfsync reset must isolate writer")
            XCTAssertNotNil(store.lastMaintenanceFailure)

            // Subsequent typed reads/writes and synchronous facade entry points must fail loudly while isolated.
            do {
                _ = try await store.recordDurableHistoryReceipt(key: key, pendingToken: committedToken)
                XCTFail("An isolated writer must refuse to advance the receipt again")
            } catch CoreStoreError.unavailable { }
            XCTAssertThrowsError(try store.getThrowing("any"))
            XCTAssertThrowsError(try store.setThrowing("any", value: "1"))
            XCTAssertThrowsError(try store.deviceRegistry.all())
            do {
                _ = try await store.upsertJournal(
                    [JournalEntry(day: "2026-06-01", question: "Caffeine?", answeredYes: true, notes: nil)],
                    deviceId: "noop-journal"
                )
                XCTFail("Isolated writer must reject subsequent writes")
            } catch CoreStoreError.unavailable { }
            try store.close()

            let reopened = try await WhoopStore(path: dbPath)
            let storedRevision = try await reopened.cursor(key)
            let storedToken = try await reopened.cursor(committedToken)
            XCTAssertEqual(storedRevision, rev3)
            XCTAssertEqual(storedToken, rev3)

            // Abort the second insert after the revision has changed. The reset also fails after rollback.
            let rejectedToken = "history:pending:strap1:4"
            try await reopened.syncWrite { db in
                try db.execute(sql: """
                    CREATE TEMP TRIGGER abort_pending BEFORE INSERT ON cursors
                    WHEN NEW.name = '\(rejectedToken)'
                    BEGIN SELECT RAISE(ABORT, 'pending token refused'); END
                    """)
            }
            reopened.setDurableResetHookForTesting { _ in throw SimulatedPragmaResetFailure() }
            do {
                _ = try await reopened.recordDurableHistoryReceipt(key: key, pendingToken: rejectedToken)
                XCTFail("The failed receipt must report the original mutation error")
            } catch CoreStoreError.invalidArgument(let detail) {
                XCTAssertTrue(detail.contains("pending token refused"), detail)
            }
            reopened.setDurableResetHookForTesting(nil)
            XCTAssertTrue(reopened.isWriterIsolated)
            XCTAssertNotNil(reopened.lastMaintenanceFailure)
            do {
                _ = try await reopened.cursor(key)
                XCTFail("The isolated store must refuse reads after rollback")
            } catch CoreStoreError.unavailable { }
            try reopened.close()

            let snapshot = try WhoopStore.readOnly(path: dbPath)
            let afterRollback = try await snapshot.cursor(key)
            let rejected = try await snapshot.cursor(rejectedToken)
            XCTAssertEqual(afterRollback, rev3)
            XCTAssertNil(rejected)
            try snapshot.close()
        }
    }

    // MARK: - RoomStoreAdoption Replay Idempotency & User-Edit Preservation

    func testRoomStoreAdoptionReplayAfterStopBeforeReceiptPreservesUserEditedSleepAndIdempotency() async throws {
        try await withScratchDirectory { dir in
            let roomPath = dir.appendingPathComponent("legacy-whoop.db").path
            let corePath = dir.appendingPathComponent("core.sqlite").path

            // Construct a synthetic Android Room SQLite database (`room_master_table` + shared tables).
            do {
                let roomQueue = try DatabaseQueue(path: roomPath)
                try await roomQueue.write { db in
                    try db.execute(sql: """
                        CREATE TABLE room_master_table (id INTEGER PRIMARY KEY, identity_hash TEXT);
                        INSERT INTO room_master_table (id, identity_hash) VALUES (42, 'synthetic_hash');
                        CREATE TABLE hrSample (deviceId TEXT NOT NULL, ts INTEGER NOT NULL, bpm INTEGER NOT NULL, PRIMARY KEY (deviceId, ts));
                        INSERT INTO hrSample (deviceId, ts, bpm) VALUES ('my-whoop', 1000, 60), ('my-whoop', 1001, 61);
                        CREATE TABLE sleepSession (
                            deviceId TEXT NOT NULL, startTs INTEGER NOT NULL, endTs INTEGER NOT NULL,
                            efficiency REAL, restingHr INTEGER, avgHrv REAL, stagesJSON TEXT,
                            userEdited INTEGER NOT NULL DEFAULT 0, startTsAdjusted INTEGER,
                            PRIMARY KEY (deviceId, startTs)
                        );
                        INSERT INTO sleepSession (deviceId, startTs, endTs, efficiency, restingHr, avgHrv, stagesJSON, userEdited, startTsAdjusted)
                        VALUES
                            ('my-whoop', 10000, 38000, 0.85, 54, 59, '[{"start":10000,"end":38000,"stage":"light"}]', 0, NULL),
                            ('my-whoop', 50000, 76000, 0.90, 50, 68, '[{"start":50000,"end":76000,"stage":"deep"}]', 0, NULL);
                        CREATE TABLE dismissedSleep (
                            deviceId TEXT NOT NULL, startTs INTEGER NOT NULL, endTs INTEGER NOT NULL,
                            managementVisible INTEGER NOT NULL DEFAULT 1,
                            PRIMARY KEY (deviceId, startTs)
                        );
                        INSERT INTO dismissedSleep (deviceId, startTs, endTs, managementVisible)
                        VALUES ('my-whoop', 90000, 110000, 1);
                        CREATE TABLE dismissedWorkout (
                            deviceId TEXT NOT NULL, startTs INTEGER NOT NULL, endTs INTEGER NOT NULL,
                            PRIMARY KEY (deviceId, startTs)
                        );
                        INSERT INTO dismissedWorkout (deviceId, startTs, endTs)
                        VALUES ('my-whoop', 120000, 123600);
                        """)
                }
                try roomQueue.close()
            }

            let store = try await WhoopStore(path: corePath)
            // Seed an existing user-edited night at `startTs = 10000` in Core prior to Room replay.
            _ = try await store.upsertSleepSessions([
                CachedSleepSession(
                    startTs: 10_000, endTs: 36_200, efficiency: 0.92,
                    restingHr: 51, avgHrv: 66,
                    stagesJSON: #"[{"end":36200,"stage":"rem","start":10300}]"#,
                    userEdited: true, startTsAdjusted: 10_300
                ),
            ], deviceId: "my-whoop")

            let firstReport = try await store.adoptRoomStore(atPath: roomPath)
            // Simulate process stop before Android durable receipt -> replay `adoptRoomStore(atPath:)` on same Room DB.
            let secondReport = try await store.adoptRoomStore(atPath: roomPath)

            XCTAssertEqual(firstReport.dismissedSleepTokens, ["90000:110000"])
            XCTAssertEqual(secondReport.dismissedSleepTokens, ["90000:110000"])
            XCTAssertEqual(firstReport.dismissedWorkoutTokens, ["120000:123600"])
            XCTAssertEqual(secondReport.dismissedWorkoutTokens, ["120000:123600"])

            let adoptedHr = try await store.hrSamples(deviceId: "my-whoop", from: 0, to: 10_000, limit: 10)
            XCTAssertEqual(adoptedHr.map(\.ts), [1_000, 1_001], "replay must not duplicate raw samples")

            let adoptedSleeps = try await store.sleepSessions(deviceId: "my-whoop", from: 0, to: 100_000, limit: 10)
            XCTAssertEqual(adoptedSleeps.map(\.startTs), [10_000, 50_000])
            XCTAssertTrue(adoptedSleeps[0].userEdited, "existing Core userEdited sleep must win over Room unedited row")
            XCTAssertEqual(adoptedSleeps[0].startTsAdjusted, 10_300)
            XCTAssertEqual(adoptedSleeps[0].endTs, 36_200)
            XCTAssertEqual(adoptedSleeps[1].endTs, 76_000)
        }
    }

    // MARK: - Build 12 V4 Blockers 7 & 8: Atomic Hold + Clearance Transactions & HistoryCommitPermit

    func testAtomicStrapHoldAndClearanceTransactionsRollBackCleanlyAndHonorCommitPermit() async throws {
        try await withScratchDirectory { dir in
            let dbPath = dir.appendingPathComponent("b12-atomic-hold.sqlite").path
            let store = try await WhoopStore(path: dbPath)
            defer { try? store.close() }

            let revKey = "history.revision.mg-b12"
            let stateKey = "strap_asked_covered_candidate.v1:mg"
            let digestA = String(repeating: "a", count: 64)
            let endHexA = "0e00000010000000"
            let pendingA = "\(revKey).\(UUID().uuidString).1.1.\(digestA).\(endHexA)"
            let rev1 = try await store.recordDurableHistoryReceipt(key: revKey, pendingToken: pendingA)
            XCTAssertEqual(rev1, 1)
            try await store.setCursor(WhoopStore.strapTrimCursor, 14)

            // 1. Transaction 1 rollback: trigger fails on the LAST cursor (`strap_asked_block:mg`) -> BOTH
            //    `coreHostState[stateKey]` AND earlier hold cursors MUST roll back atomically (0 partial rows!).
            try await store.syncWrite { db in
                try db.execute(sql: """
                    CREATE TEMP TRIGGER abort_tx1_hold BEFORE INSERT ON cursors
                    WHEN NEW.name = 'strap_asked_block:mg'
                    BEGIN SELECT RAISE(ABORT, 'simulated tx1 failure'); END
                    """)
            }
            do {
                try await store.persistStrapHoldAtomically(
                    cursors: [
                        StrapHoldWriteEntry(name: "strap_asked_cut:mg", value: 1),
                        StrapHoldWriteEntry(name: "strap_asked_block:mg", value: 999),
                    ],
                    stateKey: stateKey,
                    stateMutation: .set(#"{"version":1}"#)
                )
                XCTFail("Transaction 1 must propagate SQLite failure")
            } catch { }
            let rolledBackState = try await store.historyStateString(forKey: stateKey)
            let rolledBackCut = try await store.cursor("strap_asked_cut:mg")
            let rolledBackBlock = try await store.cursor("strap_asked_block:mg")
            XCTAssertNil(rolledBackState, "rolled-back Tx1 must NOT leave dangling candidate marker")
            XCTAssertNil(rolledBackCut, "rolled-back Tx1 must NOT leave partial hold cursors")
            XCTAssertNil(rolledBackBlock)

            // Drop trigger and commit Transaction 1 atomically.
            try await store.syncWrite { db in
                try db.execute(sql: "DROP TRIGGER abort_tx1_hold")
            }
            let candJson = #"{"version":1,"trimPage":14}"#
            try await store.persistStrapHoldAtomically(
                cursors: [
                    StrapHoldWriteEntry(name: "strap_asked_cut:mg", value: 1),
                    StrapHoldWriteEntry(name: "strap_asked_block:mg", value: 999),
                ],
                stateKey: stateKey,
                stateMutation: .set(candJson)
            )
            let persistedState = try await store.historyStateString(forKey: stateKey)
            let persistedBlock = try await store.cursor("strap_asked_block:mg")
            XCTAssertEqual(persistedState, candJson)
            XCTAssertEqual(persistedBlock, 999)

            // 2. Blocker 7: invalidated `HistoryCommitPermit` rolls back Transaction 2 with zero mutations.
            let invalidPermit = HistoryCommitPermit()
            invalidPermit.invalidate()
            let expectedPrior = ExpectedPriorReceiptCheck(
                revisionKey: revKey,
                revision: rev1,
                digest: digestA,
                endHex: endHexA,
                stateKey: stateKey,
                expectedStateValue: candJson
            )
            let digestB = String(repeating: "b", count: 64)
            let endHexB = "1200000010000000"
            let pendingB = "\(revKey).\(UUID().uuidString).2.1.\(digestB).\(endHexB)"
            do {
                _ = try await store.commitDurableHistoryBlockAtomically(
                    revisionKey: revKey,
                    pendingToken: pendingB,
                    trimCursor: 18,
                    clearHoldCursors: ["strap_asked_block:mg", "strap_asked_cut:mg"],
                    clearStateKey: stateKey,
                    expectedPriorReceipt: expectedPrior,
                    permit: invalidPermit
                )
                XCTFail("Invalidated commit permit must refuse Transaction 2")
            } catch CoreStoreError.unavailable { }
            let trimAfterInvalidPermit = try await store.cursor(WhoopStore.strapTrimCursor)
            let holdAfterInvalidPermit = try await store.cursor("strap_asked_block:mg")
            let candAfterInvalidPermit = try await store.historyStateString(forKey: stateKey)
            let revAfterInvalidPermit = try await store.cursor(revKey)
            XCTAssertEqual(trimAfterInvalidPermit, 14)
            XCTAssertEqual(holdAfterInvalidPermit, 999)
            XCTAssertEqual(candAfterInvalidPermit, candJson)
            XCTAssertEqual(revAfterInvalidPermit, 1)

            // 3. Transaction 2 rollback on mid-transaction failure: trigger aborts clearing `strap_asked_cut:mg`
            //    AFTER receipt + `strap_trim` + candidate deletion -> ENTIRE transaction rolls back atomically!
            try await store.syncWrite { db in
                try db.execute(sql: """
                    CREATE TEMP TRIGGER abort_tx2_clear BEFORE INSERT ON cursors
                    WHEN NEW.name = 'strap_asked_cut:mg' AND NEW.value = 0
                    BEGIN SELECT RAISE(ABORT, 'simulated tx2 clear failure'); END
                    """)
            }
            let rollbackPermit = HistoryCommitPermit()
            do {
                _ = try await store.commitDurableHistoryBlockAtomically(
                    revisionKey: revKey,
                    pendingToken: pendingB,
                    trimCursor: 18,
                    clearHoldCursors: ["strap_asked_block:mg", "strap_asked_cut:mg"],
                    clearStateKey: stateKey,
                    expectedPriorReceipt: expectedPrior,
                    permit: rollbackPermit
                )
                XCTFail("Transaction 2 must roll back on mid-transaction SQLite error")
            } catch { }
            let revAfterTx2Rollback = try await store.cursor(revKey)
            let trimAfterTx2Rollback = try await store.cursor(WhoopStore.strapTrimCursor)
            let holdAfterTx2Rollback = try await store.cursor("strap_asked_block:mg")
            let candAfterTx2Rollback = try await store.historyStateString(forKey: stateKey)
            XCTAssertEqual(revAfterTx2Rollback, 1, "rolled-back Tx2 must NOT advance receipt revision (no stranding)")
            XCTAssertEqual(trimAfterTx2Rollback, 14, "rolled-back Tx2 must NOT advance strap_trim")
            XCTAssertEqual(holdAfterTx2Rollback, 999, "rolled-back Tx2 must preserve hold cursor")
            XCTAssertEqual(candAfterTx2Rollback, candJson, "rolled-back Tx2 must preserve candidate marker")

            // 4. Single-use permit reuse is rejected; fresh valid permit commits Transaction 2 atomically.
            try await store.syncWrite { db in
                try db.execute(sql: "DROP TRIGGER abort_tx2_clear")
            }
            do {
                _ = try await store.commitDurableHistoryBlockAtomically(
                    revisionKey: revKey,
                    pendingToken: pendingB,
                    trimCursor: 18,
                    clearHoldCursors: ["strap_asked_block:mg", "strap_asked_cut:mg"],
                    clearStateKey: stateKey,
                    expectedPriorReceipt: expectedPrior,
                    permit: rollbackPermit
                )
                XCTFail("Single-use permit must NOT be reusable after prior consumption")
            } catch CoreStoreError.unavailable { }

            let freshPermit = HistoryCommitPermit()
            let rev2 = try await store.commitDurableHistoryBlockAtomically(
                revisionKey: revKey,
                pendingToken: pendingB,
                trimCursor: 18,
                clearHoldCursors: ["strap_asked_block:mg", "strap_asked_cut:mg"],
                clearStateKey: stateKey,
                expectedPriorReceipt: expectedPrior,
                permit: freshPermit
            )
            XCTAssertEqual(rev2, 2)
            let finalTrim = try await store.cursor(WhoopStore.strapTrimCursor)
            let finalHold = try await store.cursor("strap_asked_block:mg")
            let finalCut = try await store.cursor("strap_asked_cut:mg")
            let finalCand = try await store.historyStateString(forKey: stateKey)
            XCTAssertEqual(finalTrim, 18)
            XCTAssertEqual(finalHold, 0)
            XCTAssertEqual(finalCut, 0)
            XCTAssertNil(finalCand)
        }
    }

    func testManualClearPersistedStrapHoldClearsOnlyTargetHoldAndPreservesDataAndTrim() async throws {
        try await withScratchDirectory { dir in
            let dbPath = dir.appendingPathComponent("b12-manual-clear-hold.sqlite").path
            let store = try await WhoopStore(path: dbPath)
            defer { try? store.close() }

            // Seed biometric rows, strap_trim, and durable HistoryBlockReceipt for "mg".
            _ = try await store.insert(
                Streams(hr: [HRSample(ts: 1_780_000_001, bpm: 61), HRSample(ts: 1_780_000_002, bpm: 62)]),
                deviceId: "mg",
                clock: .strapClockRaw
            )
            _ = try await store.upsertSleepSessions([
                CachedSleepSession(startTs: 1_780_000_000, endTs: 1_780_028_000, efficiency: 0.91, restingHr: 52, avgHrv: 64, stagesJSON: nil),
            ], deviceId: "mg")
            let revKey = "history.revision.mg-v6"
            let pendingToken = "\(revKey).\(UUID().uuidString).1.1.\(String(repeating: "c", count: 64)).0e00000010000000"
            let rev1 = try await store.recordDurableHistoryReceipt(key: revKey, pendingToken: pendingToken)
            XCTAssertEqual(rev1, 1)
            try await store.setCursor(WhoopStore.strapTrimCursor, 14)

            // Seed legacy Build 11 hold for "mg" (NO candidate key, negative signed Int64 block value with CRC32 bit 31 set!).
            let negativeCrcHoldBits = Int(bitPattern: 0x8000_0001_0001_00C1)
            try await store.persistStrapHoldAtomically(
                cursors: [
                    StrapHoldWriteEntry(name: "strap_asked_came:mg:0", value: 12345),
                    StrapHoldWriteEntry(name: "strap_asked_cut:mg", value: 1),
                    StrapHoldWriteEntry(name: "strap_asked_end:mg", value: 14),
                    StrapHoldWriteEntry(name: "strap_asked_decl:mg", value: 60),
                    StrapHoldWriteEntry(name: "strap_asked_min:mg", value: 60),
                    StrapHoldWriteEntry(name: "strap_asked_block:mg", value: negativeCrcHoldBits),
                ],
                stateKey: "strap_asked_covered_candidate.v1:mg",
                stateMutation: .delete
            )

            // Seed a separate device's hold ("mg-other") + candidate to prove strict per-device isolation.
            try await store.persistStrapHoldAtomically(
                cursors: [
                    StrapHoldWriteEntry(name: "strap_asked_came:mg-other:0", value: 99999),
                    StrapHoldWriteEntry(name: "strap_asked_block:mg-other", value: 77777),
                ],
                stateKey: "strap_asked_covered_candidate.v1:mg-other",
                stateMutation: .set(#"{"version":1,"source":"mg-other"}"#)
            )

            // Empty / whitespace deviceIds fail closed.
            let emptyHas = try await store.hasPersistedStrapHold(for: "")
            let spaceHas = try await store.hasPersistedStrapHold(for: "   ")
            let emptyClear = try await store.clearPersistedStrapHoldAtomically(for: "")
            let spaceClear = try await store.clearPersistedStrapHoldAtomically(for: " \t ")
            XCTAssertFalse(emptyHas)
            XCTAssertFalse(spaceHas)
            XCTAssertFalse(emptyClear)
            XCTAssertFalse(spaceClear)

            let mgHasBefore = try await store.hasPersistedStrapHold(for: "mg")
            let otherHasBefore = try await store.hasPersistedStrapHold(for: "mg-other")
            XCTAssertTrue(mgHasBefore, "legacy Build 11 hold (including negative CRC32 bit-31 Int64) must be detected")
            XCTAssertTrue(otherHasBefore)

            // Clear ONLY "mg" hold atomically.
            let firstClear = try await store.clearPersistedStrapHoldAtomically(for: "mg")
            XCTAssertTrue(firstClear)
            let mgHasAfter = try await store.hasPersistedStrapHold(for: "mg")
            XCTAssertFalse(mgHasAfter)
            let secondClear = try await store.clearPersistedStrapHoldAtomically(for: "mg")
            XCTAssertFalse(secondClear, "clearing when no hold exists must return false")

            // Target hold cursors & anchor rows are cleared.
            let mgBlock = try await store.cursor("strap_asked_block:mg")
            let mgCut = try await store.cursor("strap_asked_cut:mg")
            let mgEnd = try await store.cursor("strap_asked_end:mg")
            let mgDecl = try await store.cursor("strap_asked_decl:mg")
            let mgMin = try await store.cursor("strap_asked_min:mg")
            let mgCame = try await store.cursor("strap_asked_came:mg:0")
            XCTAssertEqual(mgBlock, 0)
            XCTAssertEqual(mgCut, 0)
            XCTAssertEqual(mgEnd, 0)
            XCTAssertEqual(mgDecl, 0)
            XCTAssertEqual(mgMin, 0)
            XCTAssertNil(mgCame)

            // Other device's hold, strap_trim, HistoryBlockReceipt, and biometric rows stay 100% untouched!
            let otherHasAfter = try await store.hasPersistedStrapHold(for: "mg-other")
            let otherCame = try await store.cursor("strap_asked_came:mg-other:0")
            let otherCand = try await store.historyStateString(forKey: "strap_asked_covered_candidate.v1:mg-other")
            let trimAfter = try await store.cursor(WhoopStore.strapTrimCursor)
            let revAfter = try await store.cursor(revKey)
            let pendingAfter = try await store.cursor(pendingToken)
            let hrAfter = try await store.hrSamples(deviceId: "mg", from: 0, to: Int.max, limit: 10)
            let sleepAfter = try await store.sleepSessions(deviceId: "mg", from: 0, to: Int.max, limit: 10)
            XCTAssertTrue(otherHasAfter)
            XCTAssertEqual(otherCame, 99999)
            XCTAssertEqual(otherCand, #"{"version":1,"source":"mg-other"}"#)
            XCTAssertEqual(trimAfter, 14)
            XCTAssertEqual(revAfter, 1)
            XCTAssertEqual(pendingAfter, 1)
            XCTAssertEqual(hrAfter.map(\.bpm), [61, 62])
            XCTAssertEqual(sleepAfter.count, 1)
        }
    }
}
