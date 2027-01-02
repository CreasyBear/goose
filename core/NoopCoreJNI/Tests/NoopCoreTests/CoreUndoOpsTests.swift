import Foundation
import GRDB
@testable import NoopCore
import StrandAnalytics
import StrandCore
import WhoopStore
import XCTest

/// What the user did to a workout, a night, a nap, a recording, an answer or an own food, and its Undo, by the calls Android makes. The
/// iPhone runs the same core.
final class CoreUndoOpsTests: XCTestCase {
    private final class TestClock: @unchecked Sendable {
        var offsetMs: Int64 = 0
        var nowMs: Int64 { UndoTap.nowMs + offsetMs }
    }

    private var clocks: [ObjectIdentifier: TestClock] = [:]
    private let strap = "active", owner = "active-noop"
    private var midnight: Int { HostTimeZone.startOfDayEpoch(forDayKey: "2025-02-04")! }
    private func clock(_ hour: Int, _ minute: Int = 0) -> Int { midnight + hour * 3_600 + minute * 60 }

    private static func readTableRows(_ tables: [String], at path: String) throws -> [String: [[DatabaseValue]]] {
        var config = Configuration()
        config.readonly = true
        let queue = try DatabaseQueue(path: path, configuration: config)
        defer { try? queue.close() }
        return try queue.read { db in
            try tables.reduce(into: [:]) { all, table in
                all[table] = try Row.fetchAll(db, sql: "SELECT * FROM \(table) ORDER BY 1, 2, 3").map { Array($0.databaseValues) }
            }
        }
    }

    private func open() async throws -> (WhoopStore, StoreReader) {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("undo-ops-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let testClock = TestClock()
        let store = try await WhoopStore(
            path: dir.appendingPathComponent("undo.sqlite").path,
            clockNowMs: { testClock.nowMs },
            pruneUndoOnOpen: false
        )
        addTeardownBlock {
            try? store.close()
            try? FileManager.default.removeItem(at: dir)
        }
        clocks[ObjectIdentifier(store)] = testClock
        return (store, StoreReader(store: store, activeDeviceId: strap, registeredWhoopIds: []))
    }

    private func sleep(_ start: Int, _ end: Int) -> CachedSleepSession {
        CachedSleepSession(startTs: start, endTs: end, efficiency: 0.93, restingHr: 51, avgHrv: 48,
                           stagesJSON: #"[{"end":\#(end),"stage":"light","start":\#(start)}]"#, deviceId: owner)
    }

    private func object(_ text: String?) throws -> [String: Any] {
        try XCTUnwrap(JSONSerialization.jsonObject(with: Data(XCTUnwrap(text).utf8)) as? [String: Any], text ?? "nothing")
    }

    /// Any write that is a tap. It answers with the id of its Undo.
    private func tap(_ op: String, _ args: [String: Any], _ reader: StoreReader) async throws -> String {
        let store = reader.store, wire = String(decoding: try JSONSerialization.data(withJSONObject: args), as: UTF8.self)
        let text: String?
        switch op {
        case "write.sleepMutation": text = await CoreWrite.run(op, json: wire, store: store)
        case "input.journalDelete": text = await CoreUserInputs.run(op, json: wire, store: store)
        case "food.deleteOwn": text = await CoreFood.run(op, args: args, store: store)
        case "ecg.delete": text = await CoreEcg.run(op, args: args, store: store)
        default: text = await CoreRecordOps.run(op, args: args, reader: reader, store: store)
        }
        return try XCTUnwrap(try object(text)["undoId"] as? String, text ?? "nothing")
    }

    private func call(_ op: String, _ store: WhoopStore, id: String? = nil, after seconds: Int = 0) async throws -> [String: Any] {
        let box = clocks[ObjectIdentifier(store)]
        let previousOffset = box?.offsetMs ?? 0
        box?.offsetMs = Int64(seconds) * 1_000
        defer { box?.offsetMs = previousOffset }
        var args: [String: Any] = ["zone": ["offsetSec": 0], "nowEpochMs": store.clockNowMs()]
        args["operationId"] = id
        return try object(await CoreUndoOps.run(op, json: String(decoding: try JSONSerialization.data(withJSONObject: args), as: UTF8.self),
                                                store: store))
    }

    private func kinds(_ store: WhoopStore, after seconds: Int = 0) async throws -> [String] {
        let operations = try await call("undo.list", store, after: seconds)["operations"]
        return try XCTUnwrap(operations as? [[String: Any]]).compactMap { $0["kind"] as? String }
    }

    private func undo(_ id: String, _ store: WhoopStore, after seconds: Int = 0) async throws -> String? {
        try await call("undo.run", store, id: id, after: seconds)["answer"] as? String
    }

    /// Every row of these tables, to compare the store before a tap with the store after its Undo.
    private func rows(_ tables: [String], _ store: WhoopStore) async throws -> [String: [[DatabaseValue]]] {
        try Self.readTableRows(tables, at: store.databasePath)
    }

    private let ofAWorkout = ["workout", "workoutRecording", "workoutElevation", "workoutEnergySource", "workoutHeartRateFill",
                              "trainingSessionRating", "dismissedWorkout"]

    // MARK: Workouts

    /// The recording, the climb, the source of the energy and the rating go with a workout, and come back with it.
    func testADeletedWorkoutComesBackWithAllThatIsOfIt() async throws {
        let (store, reader) = try await open(), key: [String: Any] = ["deviceId": strap, "startTs": clock(17), "sport": "Rowing"]
        _ = try await tap("workout.save", ["start": clock(17), "end": clock(18), "sport": "Rowing", "energyKcal": 321, "rating": 7, "notes": "windy"], reader)
        _ = try await tap("workout.save", ["start": clock(9), "end": clock(10), "sport": "Yoga"], reader)
        let rowingKey = WorkoutKey(deviceId: strap, startTs: clock(17), sport: "Rowing")
        let rowingMatch = try await store.workouts(deviceId: strap, from: clock(17), to: clock(17), limit: 5)
            .first { $0.sport == "Rowing" }
        let rowingRow = try XCTUnwrap(rowingMatch)
        try await store.saveWorkoutRecording(rowingRow, deviceId: strap, payloadJSON: "splits", energySource: nil)
        try await store.replaceWorkoutHeartRateFills([
            WorkoutHeartRateFillRow(
                key: rowingKey,
                avgHr: 140,
                maxHr: 171,
                strain: nil,
                hrSource: "strap",
                restingHrUsed: nil,
                coveredMinutes: 58,
                possibleMinutes: 60,
                updatedAtTs: 1
            ),
        ], keys: [rowingKey])
        try await store.upsertWorkoutElevations([.init(key: WorkoutKey(deviceId: strap, startTs: clock(17), sport: "Rowing"), ascentM: 42,
                                                       descentM: 40, source: "barometer", updatedAtTs: 1)])
        let before = try await rows(ofAWorkout, store)
        let id = try await tap("workout.delete", key, reader)
        let without = try await rows(ofAWorkout, store)
        XCTAssertEqual(without.mapValues(\.count), ["workout": 1, "workoutRecording": 0, "workoutElevation": 0, "workoutEnergySource": 0,
                                                    "workoutHeartRateFill": 0, "trainingSessionRating": 0, "dismissedWorkout": 0])
        let twice = try object(await CoreRecordOps.run("workout.delete", args: key, reader: reader, store: store))
        XCTAssertEqual(twice["error"] as? String, "workoutGone", "a second delete changes nothing and leaves no Undo")
        let listed = try await kinds(store)
        XCTAssertEqual(listed.first, "workout.deleted")

        let done = try await undo(id, store)
        XCTAssertEqual(done, "done")
        let after = try await rows(ofAWorkout, store)
        XCTAssertEqual(after, before)
        let again = try await undo(id, store)
        XCTAssertEqual(again, "notFound", "it is undone once")
    }

    /// One Undo is one tap. What was done to the same workout since has to go first, and each step gives the one before it.
    func testALaterTapOnTheSameWorkoutGoesFirst() async throws {
        let (store, reader) = try await open()
        let added = try await tap("workout.save", ["start": clock(17), "end": clock(18), "sport": "Rowing", "rating": 4], reader)
        let first = try await rows(ofAWorkout, store)
        let moved = try await tap("workout.save", ["start": clock(16), "end": clock(18), "sport": "Cycling", "keepOverlap": true,
                                                   "replacing": ["startTs": clock(17), "sport": "Rowing"]], reader)
        let second = try await rows(ofAWorkout, store)
        let rated = try await tap("workout.rate", ["startTs": clock(16), "sport": "Cycling", "rating": 9], reader)

        let blocked = try await call("undo.run", store, id: moved)
        XCTAssertEqual(blocked["answer"] as? String, "changedSince")
        XCTAssertEqual(blocked["kind"] as? String, "workout.changed")
        XCTAssertEqual((blocked["name"] as? String)?.hasPrefix("Cycling, "), true, "\(blocked)")
        let still = try await undo(added, store)
        XCTAssertEqual(still, "changedSince")

        for (id, expected) in [(rated, second), (moved, first)] {
            let done = try await undo(id, store)
            XCTAssertEqual(done, "done")
            let now = try await rows(ofAWorkout, store)
            XCTAssertEqual(now, expected)
        }
        let last = try await undo(added, store)
        XCTAssertEqual(last, "done")
        let left = try await store.workouts(deviceId: strap, from: clock(0), to: clock(24), limit: 5)
        XCTAssertEqual(left, [])
    }

    /// Goose fills in what it can work out, and that is in nobody's way. The same activity logged again is.
    func testWhatStandsInTheWayOfAWorkout() async throws {
        let (store, reader) = try await open(), key: [String: Any] = ["deviceId": strap, "startTs": clock(17), "sport": "Rowing"]
        _ = try await tap("workout.save", ["start": clock(17), "end": clock(18), "sport": "Rowing"], reader)
        let deleted = try await tap("workout.delete", key, reader)
        _ = try await tap("workout.save", ["start": clock(17), "end": clock(18, 30), "sport": "Rowing"], reader)
        let taken = try await call("undo.run", store, id: deleted)
        XCTAssertEqual(taken["answer"] as? String, "changedSince")
        XCTAssertEqual(taken["kind"] as? String, "workout.added")
        let ends = try await store.workouts(deviceId: strap, from: clock(0), to: clock(24), limit: 5).map(\.endTs)
        XCTAssertEqual(ends, [clock(18, 30)], "nothing was put over it")

        let (fresh, other) = try await open()
        let alone = try await tap("workout.save", ["start": clock(17), "end": clock(18), "sport": "Rowing"], other)
        let freshRowingMatch = try await fresh.workouts(deviceId: strap, from: clock(17), to: clock(17), limit: 5)
            .first
        let savedRowing = try XCTUnwrap(freshRowingMatch)
        let workedOut = try await fresh.keepWorkedOut([
            .init(read: savedRowing, energyKcal: 400, energySource: nil, avgHr: 140, maxHr: 170, strain: 30),
        ], deviceId: strap)
        XCTAssertEqual(workedOut.count, 1)
        let done = try await undo(alone, fresh)
        XCTAssertEqual(done, "done", "what Goose filled in since holds back no Undo")
    }

    // MARK: Nights and naps

    private func ref(_ row: CachedSleepSession) throws -> Any {
        let ref = NightRef(ownerId: owner, startTs: row.effectiveStartTs, endTs: row.endTs, originKind: "computedFromStrap",
                           logicalDay: HostTimeZone.dayKey(forEpoch: row.endTs), groupStartTs: row.effectiveStartTs, groupEndTs: row.endTs)
        return try JSONSerialization.jsonObject(with: Data(CoreRead.json(ref).utf8))
    }

    private let ofANight = ["sleepSession", "dismissedSleep"]

    /// The night with its times, its stages and the original of before an edit. The deletion goes with it, or the scorer would hide it.
    func testADeletedNightComesBackWithItsEditAndWithoutItsDeletion() async throws {
        let (store, reader) = try await open(), night = sleep(clock(-1), clock(7)), nap = sleep(clock(14), clock(15))
        _ = try await store.upsertSleepSessions([night, nap], deviceId: owner)
        let first = try await rows(ofANight, store)
        let edited = try await tap("sleep.editNight", ["nightRef": try ref(night), "start": clock(1), "end": clock(8)], reader)
        let stored = try await store.sleepSessions(deviceId: owner, from: clock(-2), to: clock(9), limit: 5)
        let second = try await rows(ofANight, store)
        let napGone = try await tap("write.sleepMutation", ["action": "deleteByRef", "nightRef": try ref(nap)], reader)
        let gone = try await tap("write.sleepMutation", ["action": "deleteByRef", "nightRef": try ref(XCTUnwrap(stored.first))], reader)
        let empty = try await rows(ofANight, store)
        XCTAssertEqual(empty["sleepSession"]?.count, 0)
        XCTAssertEqual(empty["dismissedSleep"]?.count, 2)
        let listed = try await kinds(store)
        XCTAssertEqual(Set(listed), ["night.changed", "night.deleted", "nap.deleted"])

        // Each takes back its own tap, in any order, because they are two sleeps.
        let night2 = try await undo(gone, store)
        XCTAssertEqual(night2, "done")
        let left = try await rows(ofANight, store)
        XCTAssertEqual(left["dismissedSleep"]?.count, 1, "the nap stays deleted")
        let nap2 = try await undo(napGone, store)
        XCTAssertEqual(nap2, "done")
        let back = try await rows(ofANight, store)
        XCTAssertEqual(back, second)
        let edit2 = try await undo(edited, store)
        XCTAssertEqual(edit2, "done")
        let found = try await rows(ofANight, store)
        XCTAssertEqual(found, first, "the night as the strap found it")
        let marks = store.coreHostStateAll().keys.filter { $0.hasPrefix("sleep.editBase") }.count
        XCTAssertEqual(marks, 0)
    }

    /// A nap set in the hours of a deleted night is in the way, by its name. It goes first, and then the night comes back.
    func testANapSetSinceTheDeleteGoesFirst() async throws {
        let (store, reader) = try await open(), night = sleep(clock(-1), clock(7))
        _ = try await store.upsertSleepSessions([night], deviceId: owner)
        let before = try await rows(ofANight, store)
        let gone = try await tap("write.sleepMutation", ["action": "deleteByRef", "nightRef": try ref(night)], reader)
        let nap = try await tap("sleep.addNap", ["start": clock(5), "end": clock(6)], reader)
        let blocked = try await call("undo.run", store, id: gone)
        XCTAssertEqual(blocked["answer"] as? String, "changedSince")
        XCTAssertEqual(blocked["kind"] as? String, "nap.added")
        XCTAssertEqual((blocked["name"] as? String)?.hasPrefix("Nap, "), true, "\(blocked)")
        for id in [nap, gone] {
            let done = try await undo(id, store)
            XCTAssertEqual(done, "done")
        }
        let after = try await rows(ofANight, store)
        XCTAssertEqual(after, before)
    }

    /// The strap found the deleted night again in the meantime, and the scorer stored it. That is in nobody's way.
    func testANightThatWasFoundAgainIsNotInTheWay() async throws {
        let (store, reader) = try await open(), night = sleep(clock(-1), clock(7))
        _ = try await store.upsertSleepSessions([night], deviceId: owner)
        let before = try await rows(ofANight, store)
        let gone = try await tap("write.sleepMutation", ["action": "deleteByRef", "nightRef": try ref(night)], reader)
        _ = try await store.upsertSleepSessions([CachedSleepSession(startTs: clock(-1), endTs: clock(6), efficiency: 1, restingHr: 60,
                                                                    avgHrv: nil, stagesJSON: nil)], deviceId: owner)
        let done = try await undo(gone, store)
        XCTAssertEqual(done, "done")
        let after = try await rows(ofANight, store)
        XCTAssertEqual(after, before)
    }

    // MARK: Recordings, answers and foods

    func testARecordingAnAnswerAndAFoodComeBack() async throws {
        let (store, reader) = try await open()
        try await store.saveEcgReading(EcgReadingRow(
            id: "r1", deviceId: "mg", wrist: "left", startTs: 1_000, endTs: 1_030, strapTerminalTs: nil, resultCode: 1, category: "sinusRhythm",
            averageHr: 62, variabilityRaw: 48, quality: 3, unreadableMask: 0, interruptions: 0, sampleCount: 3, missingSegments: 0,
            status: "completed"), packets: [.init(sequence: 0, strapSeconds: 1, strapSubseconds: 2, isPlaceholder: false, samples: [-5, 0, 5])])
        for source in ["noop-journal", "my-whoop"] {
            try await store.upsertJournal([JournalEntry(day: "2025-02-04", question: "Late meal?", answeredYes: true, notes: "pasta")], deviceId: source)
        }
        _ = try await store.saveCustomFood(CustomFood(id: "own:1", name: "Müsli", barcode: "4000000000017", per100g: ["energy_kcal": 430],
                                                      origin: .own, createdAt: 1, updatedAt: 2))
        let tables = ["ecgReading", "ecgReadingPacket", "journal", "foodCustom"]
        let before = try await rows(tables, store)
        let ids = [try await tap("ecg.delete", ["id": "r1"], reader),
                   try await tap("input.journalDelete", ["source": "noop-journal", "day": "2025-02-04", "question": "Late meal?"], reader),
                   try await tap("food.deleteOwn", ["id": "own:1"], reader)]
        let without = try await rows(tables, store)
        XCTAssertEqual(without.mapValues(\.count), ["ecgReading": 0, "ecgReadingPacket": 0, "journal": 1, "foodCustom": 0])
        let held = await CoreEcg.run("ecg.finishDelete", args: ["id": "r1"], store: store)
        XCTAssertEqual(held, #"{"files":"held"}"#)
        let listed = try await kinds(store)
        XCTAssertEqual(listed, ["food.deleted", "answer.deleted", "recording.deleted"])
        for id in ids {
            let done = try await undo(id, store)
            XCTAssertEqual(done, "done")
        }
        let after = try await rows(tables, store)
        XCTAssertEqual(after, before)
        let back = await CoreEcg.run("ecg.finishDelete", args: ["id": "r1"], store: store)
        XCTAssertEqual(back, #"{"files":"back"}"#)
    }

    /// An answer given since is not written over, although no tap was kept of it.
    func testAnAnswerGivenSinceStays() async throws {
        let (store, reader) = try await open()
        func answer(_ yes: Bool) async throws {
            try await store.upsertJournal([JournalEntry(day: "2025-02-04", question: "Late meal?", answeredYes: yes, notes: nil)], deviceId: "noop-journal")
        }
        try await answer(true)
        let id = try await tap("input.journalDelete", ["source": "noop-journal", "day": "2025-02-04", "question": "Late meal?"], reader)
        try await answer(false)
        let blocked = try await undo(id, store)
        XCTAssertEqual(blocked, "changedSince")
        let now = try await store.journalEntries(deviceId: "noop-journal", from: "2025-02-04", to: "2025-02-04")
        XCTAssertEqual(now.map(\.answeredYes), [false])
    }

    // MARK: Time

    func testAnUndoIsOverAfterAQuarterOfAnHour() async throws {
        let (store, reader) = try await open()
        _ = try await tap("workout.save", ["start": clock(17), "end": clock(18), "sport": "Rowing"], reader)
        let id = try await tap("workout.delete", ["deviceId": strap, "startTs": clock(17), "sport": "Rowing"], reader)
        let soon = try await kinds(store, after: 14 * 60), over = try await kinds(store, after: 15 * 60 + 1)
        XCTAssertEqual(soon, ["workout.deleted", "workout.added"])
        XCTAssertEqual(over, [])
        let late = try await undo(id, store, after: 15 * 60 + 1)
        XCTAssertEqual(late, "tooLate")
        let left = try await store.workouts(deviceId: strap, from: clock(0), to: clock(24), limit: 5)
        XCTAssertEqual(left, [])
        let inTime = try await undo(id, store, after: 14 * 60)
        XCTAssertEqual(inTime, "done")
    }

    /// Live stores evaluate listing and 15-minute expiry exclusively from `store.clockNowMs()`; forged client RPC
    /// `nowEpochMs` payloads cannot revive an expired Undo or prematurely hide/expire an active one.
    func testLiveStoreIgnoresForgedClientTimestampsForExpiryAndListing() async throws {
        let live = try await WhoopStore.inMemory()
        _ = try await live.saveCustomFood(CustomFood(
            id: "own:expired", name: "Expired Food", per100g: ["energy_kcal": 100], origin: .own, createdAt: 1, updatedAt: 1
        ))
        let expiredMadeAt = UndoTap.nowMs - UndoTap.windowMs - 5_000
        let rawExpiredTap = try await live.deleteCustomFood(id: "own:expired", nowMs: expiredMadeAt)
        let expiredTap = try XCTUnwrap(rawExpiredTap)

        let forgedPastListArgs: [String: Any] = ["zone": ["offsetSec": 0], "nowEpochMs": expiredMadeAt + 1_000]
        let forgedPastList = try object(await CoreUndoOps.run(
            "undo.list",
            json: String(decoding: try JSONSerialization.data(withJSONObject: forgedPastListArgs), as: UTF8.self),
            store: live
        ))
        XCTAssertEqual((forgedPastList["operations"] as? [[String: Any]])?.count, 0)

        let forgedPastRunArgs: [String: Any] = [
            "zone": ["offsetSec": 0],
            "nowEpochMs": expiredMadeAt + 1_000,
            "operationId": expiredTap.id,
        ]
        let forgedPastRun = try object(await CoreUndoOps.run(
            "undo.run",
            json: String(decoding: try JSONSerialization.data(withJSONObject: forgedPastRunArgs), as: UTF8.self),
            store: live
        ))
        XCTAssertEqual(forgedPastRun["answer"] as? String, "tooLate")
        let stillDeleted = try await live.customFood(id: "own:expired")
        XCTAssertNil(stillDeleted)

        _ = try await live.saveCustomFood(CustomFood(
            id: "own:active", name: "Active Food", per100g: ["energy_kcal": 250], origin: .own, createdAt: 2, updatedAt: 2
        ))
        let rawActiveTap = try await live.deleteCustomFood(id: "own:active")
        let activeTap = try XCTUnwrap(rawActiveTap)
        let forgedFutureMs = UndoTap.nowMs + UndoTap.windowMs + 60_000
        let forgedFutureListArgs: [String: Any] = ["zone": ["offsetSec": 0], "nowEpochMs": forgedFutureMs]
        let forgedFutureList = try object(await CoreUndoOps.run(
            "undo.list",
            json: String(decoding: try JSONSerialization.data(withJSONObject: forgedFutureListArgs), as: UTF8.self),
            store: live
        ))
        let listedIds = (forgedFutureList["operations"] as? [[String: Any]])?.compactMap { $0["id"] as? String }
        XCTAssertEqual(listedIds, [activeTap.id])

        let forgedFutureRunArgs: [String: Any] = [
            "zone": ["offsetSec": 0],
            "nowEpochMs": forgedFutureMs,
            "operationId": activeTap.id,
        ]
        let forgedFutureRun = try object(await CoreUndoOps.run(
            "undo.run",
            json: String(decoding: try JSONSerialization.data(withJSONObject: forgedFutureRunArgs), as: UTF8.self),
            store: live
        ))
        XCTAssertEqual(forgedFutureRun["answer"] as? String, "done")
        let restoredFood = try await live.customFood(id: "own:active")
        XCTAssertEqual(restoredFood?.name, "Active Food")
    }
}
