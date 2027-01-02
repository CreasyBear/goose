import Foundation
import GRDB
@testable import NoopCore
import StrandAnalytics
import StrandCore
import WhoopProtocol
import WhoopStore
import XCTest

/// What the user corrects or records, on a real store.
final class CoreRecordOpsTests: XCTestCase {
    private let day = "2025-02-04"
    private let strap = "active", owner = "active-noop"
    private var midnight: Int { HostTimeZone.startOfDayEpoch(forDayKey: day)! }

    private func clock(_ hour: Int, _ minute: Int = 0) -> Int { midnight + hour * 3600 + minute * 60 }

    private func sleep(_ start: Int, _ end: Int, stage: String = "light", owner: String, edited: Bool = false) -> CachedSleepSession {
        CachedSleepSession(startTs: start, endTs: end, efficiency: nil, restingHr: nil, avgHrv: nil,
                           stagesJSON: #"[{"end":\#(end),"stage":"\#(stage)","start":\#(start)}]"#,
                           userEdited: edited, deviceId: owner)
    }

    private static func mutateOfflineSQLite(at path: String, _ mutate: (Database) throws -> Void) throws {
        let queue = try DatabaseQueue(path: path)
        defer { try? queue.close() }
        try queue.write(mutate)
        try queue.close()
    }

    private func open() async throws -> (WhoopStore, StoreReader) {
        let store = try await WhoopStore.inMemory()
        return (store, StoreReader(store: store, activeDeviceId: strap, registeredWhoopIds: []))
    }

    private func call(_ op: String, _ args: [String: Any], _ reader: StoreReader) async throws -> [String: Any] {
        let answer = await CoreRecordOps.run(op, args: args, reader: reader, store: reader.store)
        return try XCTUnwrap(JSONSerialization.jsonObject(with: Data(XCTUnwrap(answer).utf8)) as? [String: Any])
    }

    private func json(_ ref: NightRef) throws -> Any {
        try JSONSerialization.jsonObject(with: Data(CoreRead.json(ref).utf8))
    }

    /// The edit Android's page sends today.
    private func editTimes(_ ref: NightRef, _ start: Int, _ end: Int, _ store: WhoopStore) async throws -> [String: Any] {
        let request: [String: Any] = ["action": "editByRef", "nightRef": try json(ref), "newStartTs": start, "newEndTs": end]
        let wire = String(decoding: try JSONSerialization.data(withJSONObject: request), as: UTF8.self)
        let answer = await CoreWrite.run("write.sleepMutation", json: wire, store: store)
        return try XCTUnwrap(JSONSerialization.jsonObject(with: Data(answer.utf8)) as? [String: Any])
    }

    private func nightRef(_ reader: StoreReader) async throws -> NightRef {
        let nights = await CoreRead.nights(from: clock(-12), to: clock(24), reader: reader)
        return try XCTUnwrap(nights.first?.nightRef)
    }

    func testANightIsNotSavedOverANapNorInTheFuture() async throws {
        let (store, reader) = try await open()
        let night = sleep(clock(-1), clock(7), owner: owner), nap = sleep(clock(14), clock(14, 30), owner: owner)
        _ = try await store.upsertSleepSessions([night, nap], deviceId: owner)
        let ref = try await nightRef(reader)

        let overNap = try await editTimes(ref, clock(-1), clock(14, 10), store)
        XCTAssertEqual(overNap["error"] as? String, "overlapsSleep")
        let inTheWay = try XCTUnwrap(overNap["overlaps"] as? [String: Any])
        XCTAssertEqual(inTheWay["kind"] as? String, "nap")
        XCTAssertEqual(inTheWay["start"] as? Int, nap.startTs)
        let now = Int(Date().timeIntervalSince1970)
        let future = try await editTimes(ref, now - 3600, now + 120, store)
        XCTAssertEqual(future["error"] as? String, "endsInFuture", "refused, not cut to now")
        let backwards = try await editTimes(ref, clock(7), clock(-1), store)
        XCTAssertEqual(backwards["error"] as? String, "endNotAfterStart")
        let untouched = try await store.sleepSessions(deviceId: owner, from: clock(-12), to: clock(24), limit: 10)
        XCTAssertEqual(untouched, [night, nap])

        let asked = try await call("sleep.checkWindow", ["kind": "night", "start": clock(-1), "end": clock(14, 10),
                                                         "nightRef": json(ref)], reader)
        XCTAssertEqual(asked["answer"] as? String, "overlapsSleep", "a page hears before Save what the write would say")
        let good = try await editTimes(ref, clock(-2), clock(7), store)
        XCTAssertEqual(good["changed"] as? Bool, true)
        let saved = try await store.sleepSessions(deviceId: owner, from: clock(-12), to: clock(12), limit: 10)
        XCTAssertEqual(saved.map(\.effectiveStartTs), [clock(-2)])
        XCTAssertEqual(saved.map(\.userEdited), [true])
    }

    func testTheSameNightFromAnotherSourceIsNotInTheWay() async throws {
        let (store, reader) = try await open()
        let imported = MetricResolver.whoopSource
        _ = try await store.upsertSleepSessions([sleep(clock(-1, 5), clock(6, 50), stage: "asleep", owner: imported)], deviceId: imported)
        _ = try await store.upsertSleepSessions([sleep(clock(-1), clock(7), owner: owner)], deviceId: owner)
        let ref = try await nightRef(reader)
        XCTAssertEqual(ref.ownerId, owner)
        let edit = try await editTimes(ref, clock(-2), clock(7), store)
        XCTAssertEqual(edit["changed"] as? Bool, true)
        let nap = try await call("sleep.checkWindow", ["kind": "nap", "start": clock(6), "end": clock(8)], reader)
        XCTAssertEqual(nap["answer"] as? String, "overlapsSleep")
    }

    func testAWorkoutOverAnotherOneIsAQuestionAndNotOverItself() async throws {
        let (store, reader) = try await open()
        _ = try await store.upsertWorkouts([WorkoutRow(startTs: clock(8), endTs: clock(9), sport: "Running", source: "manual",
            durationS: 3600, energyKcal: nil, avgHr: nil, maxHr: nil, strain: nil, distanceM: nil, zonesJSON: nil,
            notes: nil, steps: nil)], deviceId: strap)
        let window: [String: Any] = ["kind": "workout", "start": clock(8, 30), "end": clock(9, 30)]
        let asked = try await call("sleep.checkWindow", window, reader)
        XCTAssertEqual(asked["answer"] as? String, "askOverlap")
        let other = try XCTUnwrap((asked["overlaps"] as? [String: Any])?["id"] as? String)
        let moved = try await call("sleep.checkWindow", window.merging(["workoutId": other]) { $1 }, reader)
        XCTAssertEqual(moved["answer"] as? String, "ok")
    }

    /// A save never takes the place of another workout. One of another sport with the same start is kept beside it, each with its
    /// own rating. One of the same sport is refused, whatever else is equal, and nothing of the first is touched.
    func testAWorkoutNeverTakesThePlaceOfAnother() async throws {
        let (store, reader) = try await open()
        func save(_ sport: String, at hour: Int = 17, rating: Double?, _ more: [String: Any] = [:]) async throws -> [String: Any] {
            var typed: [String: Any] = ["start": clock(hour), "end": clock(hour, 45), "sport": sport, "keepOverlap": true]
            typed["rating"] = rating
            return try await call("workout.save", typed.merging(more) { $1 }, reader)
        }
        func rating(_ sport: String, at hour: Int = 17) async throws -> Double? {
            try await store.manualRating(startTs: clock(hour), sport: sport)?.rpe
        }
        _ = try await save("Boxing", rating: 7)
        _ = try await save("Yoga", rating: 5)
        let twice = try await save("Boxing", rating: 3)
        XCTAssertEqual(twice["error"] as? String, "sameStart")
        XCTAssertEqual(twice["startTs"] as? Int, clock(17))
        _ = try await save("Boxing", at: 18, rating: 4)
        let starts = [clock(17), clock(18)]
        for hour in starts {
            let boxingMatch = try await store.workouts(deviceId: strap, from: hour, to: hour, limit: 10)
                .first { $0.sport == "Boxing" }
            let existing = try XCTUnwrap(boxingMatch)
            try await store.saveWorkoutRecording(
                existing,
                deviceId: strap,
                payloadJSON: "recorded at \(hour)",
                energySource: nil
            )
        }
        let onto = try await save("Boxing", rating: nil, ["replacing": ["startTs": clock(18), "sport": "Boxing"]])
        XCTAssertEqual(onto["error"] as? String, "sameStart", "an edit onto another one as well")
        let rows = try await store.workouts(deviceId: strap, from: clock(16), to: clock(19), limit: 10)
        XCTAssertEqual(rows.map { [$0.startTs, $0.endTs] }, [[clock(17), clock(17, 45)], [clock(17), clock(17, 45)], [clock(18), clock(18, 45)]],
                       "every one at the times that were given")
        let each = [try await rating("Boxing"), try await rating("Yoga"), try await rating("Boxing", at: 18)]
        XCTAssertEqual(each, [7, 5, 4])
        let recorded = try await store.workoutRecording(for: WorkoutKey(deviceId: strap, startTs: clock(17), sport: "Boxing"))
        XCTAssertEqual(recorded, "recorded at \(clock(17))")
        let listed = await CoreRead.workouts(days: 4000, dismissed: [], reader: reader)
        XCTAssertEqual(listed.filter { $0.source == "manual" }.count, 3, "two that overlap are two on the list")

        // Another strap is no way around it, because a rating goes by start and sport.
        let other = StoreReader(store: store, activeDeviceId: "another", registeredWhoopIds: [strap])
        let elsewhere = try await call("workout.save", ["start": clock(17), "end": clock(17, 45), "sport": "Boxing", "keepOverlap": true], other)
        XCTAssertEqual(elsewhere["error"] as? String, "sameStart")

        let refused = try await save("Yoga", rating: nil, ["replacing": ["startTs": clock(17), "sport": "Yoga"], "unrated": true, "keepOverlap": false])
        XCTAssertEqual(refused["error"] as? String, "askOverlap", "\(refused)")
        let kept = try await rating("Yoga")
        XCTAssertEqual(kept, 5, "a refused save takes no rating away")
        _ = try await save("Yoga", rating: nil, ["replacing": ["startTs": clock(17), "sport": "Yoga"], "unrated": true])
        let gone = [try await rating("Yoga"), try await rating("Boxing")]
        XCTAssertEqual(gone, [nil, 7])
    }

    /// Older builds left the sport of before an edit on a rating, or none, and the first ones named a session. It stays with
    /// the workout that was alone at that start, also when another one is stored there later, and it moves with it.
    func testAnOldRatingStaysWithItsWorkout() async throws {
        let (store, reader) = try await open()
        func save(_ sport: String, _ more: [String: Any] = [:]) async throws {
            let saved = try await call("workout.save", (["start": clock(17), "end": clock(17, 45), "sport": sport, "keepOverlap": true]
                as [String: Any]).merging(more) { $1 }, reader)
            XCTAssertNil(saved["error"], "\(saved)")
        }
        try await save("Yoga")
        try await store.upsertTrainingSessionRating(.init(id: "session-rpe-\(clock(17))", sessionId: "session|legacy", workoutStartTs: clock(17),
            ratedAtTs: nil, rpe: 6, sport: "Run", source: TrainingSessionRating.manualSource))
        let alone = try await store.manualRating(startTs: clock(17), sport: "Yoga")?.rpe
        XCTAssertEqual(alone, 6)
        try await save("Cycling", ["rating": 3])
        let both = [try await store.manualRating(startTs: clock(17), sport: "Yoga")?.rpe,
                    try await store.manualRating(startTs: clock(17), sport: "Cycling")?.rpe]
        XCTAssertEqual(both, [6, 3])
        try await save("Yoga", ["start": clock(19), "end": clock(20), "replacing": ["startTs": clock(17), "sport": "Yoga"]])
        let moved = [try await store.manualRating(startTs: clock(19), sport: "Yoga")?.rpe,
                     try await store.manualRating(startTs: clock(17), sport: "Cycling")?.rpe]
        XCTAssertEqual(moved, [6, 3])
    }

    /// The door for whole rows, which a strap's and an import's sleeps come through.
    private func rowDoor(_ rows: [[String: Any]], insertOnly: Bool, _ store: WhoopStore) async throws -> [String: Any] {
        let wire = try JSONSerialization.data(withJSONObject: ["rows": rows, "insertOnly": insertOnly])
        let answer = await CoreSleepActions.mutate("sleep.writeSessions", json: String(decoding: wire, as: UTF8.self), store: store)
        return try XCTUnwrap(JSONSerialization.jsonObject(with: Data(answer.utf8)) as? [String: Any])
    }

    private func rows(_ store: WhoopStore, _ owner: String) async throws -> [CachedSleepSession] {
        try await store.sleepSessions(deviceId: owner, from: clock(-24), to: clock(48), limit: 50)
    }

    private func markers(_ store: WhoopStore) async throws -> [[Int]] {
        try await store.withSleepUndoRead { [owner, strap] ctx in
            try ctx.storedSleepDismissals(whoopScopeIds: [owner, strap, "ring"])
                .sorted { ($0.start, $0.end) < ($1.start, $1.end) }
                .map { [$0.start, $0.end] }
        }
    }

    private func deleteByRef(_ ref: NightRef, _ store: WhoopStore) async throws -> [[String: Any]] {
        let wire = try JSONSerialization.data(withJSONObject: ["action": "deleteByRef", "nightRef": try json(ref)])
        let answer = await CoreWrite.run("write.sleepMutation", json: String(decoding: wire, as: UTF8.self), store: store)
        let reply = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(answer.utf8)) as? [String: Any])
        return try XCTUnwrap(reply["deleted"] as? [[String: Any]], answer)
    }

    func testNoDoorSavesANapOverANight() async throws {
        let (store, reader) = try await open()
        let night = sleep(clock(-1), clock(7), owner: owner)
        _ = try await store.upsertSleepSessions([night], deviceId: owner)
        let over = try await call("sleep.addNap", ["start": clock(6), "end": clock(8)], reader)
        XCTAssertEqual(over["error"] as? String, "overlapsSleep")
        let future = Int(Date().timeIntervalSince1970) + 1200
        let ahead = try await call("sleep.addNap", ["start": future - 1200, "end": future], reader)
        XCTAssertEqual(ahead["error"] as? String, "endsInFuture", "it could lie on a night that is not recorded yet")
        func row(mine: Bool) -> [String: Any] {
            ["deviceId": owner, "startTs": clock(14), "endTs": clock(15), "userEdited": mine]
        }
        for insertOnly in [true, false] {
            let refused = try await rowDoor([row(mine: true)], insertOnly: insertOnly, store)
            XCTAssertEqual(refused["error"] as? String, "notSaved", "a sleep the user set is not written past its check")
        }
        let only = try await rows(store, owner)
        XCTAssertEqual(only, [night])
        let found = try await rowDoor([row(mine: false)], insertOnly: true, store)
        XCTAssertEqual(found["changes"] as? Int, 1, "what a strap or an import found is not a window the user gave")
    }

    func testAFoundSleepNeverChangesOneTheUserSet() async throws {
        for insertOnly in [true, false] {
            let (store, reader) = try await open()
            _ = try await store.upsertSleepSessions([sleep(clock(-1), clock(7), owner: owner)], deviceId: owner)
            let edit = try await call("sleep.editNight", ["nightRef": json(try await nightRef(reader)), "start": clock(0),
                                                          "end": clock(6)], reader)
            XCTAssertEqual(edit["ok"] as? Bool, true)
            let nap = try await call("sleep.addNap", ["start": clock(14), "end": clock(14, 30)], reader)
            XCTAssertEqual(nap["ok"] as? Bool, true)
            let mine = try await rows(store, owner)
            XCTAssertEqual(mine.map(\.userEdited), [true, true])

            func found(_ start: Int, _ end: Int) -> [String: Any] {
                ["deviceId": owner, "startTs": start, "endTs": end, "userEdited": false, "efficiency": 0.9, "restingHr": 50,
                 "stagesJSON": #"[{"end":\#(end),"stage":"deep","start":\#(start)}]"#]
            }
            let again = try await rowDoor([found(clock(-1), clock(7)), found(clock(14), clock(15)), found(clock(18), clock(19))],
                                          insertOnly: insertOnly, store)
            XCTAssertEqual(again["changes"] as? Int, 1, "only the sleep that is new, \(again)")
            let kept = try await rows(store, owner)
            XCTAssertEqual(kept.filter(\.userEdited), mine)
            XCTAssertEqual(kept.map(\.startTs), [clock(-1), clock(14), clock(18)])
            _ = try await rowDoor([found(clock(18), clock(20))], insertOnly: insertOnly, store)
            let renewed = try await rows(store, owner)
            XCTAssertEqual(renewed.last?.endTs, insertOnly ? clock(19) : clock(20), "a found one is still renewed when asked")
        }
    }

    func testUndoIsRefusedOverANapSetSinceTheDelete() async throws {
        let (store, reader) = try await open()
        _ = try await store.upsertSleepSessions([sleep(clock(-1), clock(7), owner: owner)], deviceId: owner)
        let deleted = try await deleteByRef(try await nightRef(reader), store)
        let added = try await call("sleep.addNap", ["start": clock(5), "end": clock(6)], reader)
        XCTAssertEqual(added["ok"] as? Bool, true, "\(added)")
        let undo = String(decoding: try JSONSerialization.data(withJSONObject: XCTUnwrap(deleted.first)), as: UTF8.self)
        let answer = await CoreSleepActions.mutate("sleep.undoDelete", json: undo, store: store)
        XCTAssertTrue(answer.contains("overlapsSleep"), answer)
        let left = try await rows(store, owner)
        XCTAssertEqual(left.map(\.startTs), [clock(5)])
    }

    func testUndoBringsAnEditedNightBackWholeAndTheMarkerGoes() async throws {
        let (store, reader) = try await open()
        let night = sleep(clock(-1), clock(7), owner: owner)
        _ = try await store.upsertSleepSessions([night], deviceId: owner)
        let found = try await nightRef(reader)
        _ = try await editTimes(found, clock(1), clock(8), store)
        let edited = try await rows(store, owner)
        let deleted = try await deleteByRef(try await nightRef(reader), store)
        let left = try await rows(store, owner)
        XCTAssertEqual(left, [])
        let marked = try await markers(store)
        XCTAssertEqual(marked, [[clock(-1), clock(8)]], "the hours the app found and the hours the user set")

        let undo = String(decoding: try JSONSerialization.data(withJSONObject: XCTUnwrap(deleted.first)), as: UTF8.self)
        _ = await CoreSleepActions.mutate("sleep.undoDelete", json: undo, store: store)
        let back = try await rows(store, owner)
        XCTAssertEqual(back, edited)
        let lifted = try await markers(store)
        XCTAssertEqual(lifted, [])
        _ = try await editTimes(try await nightRef(reader), clock(-1), clock(7), store)
        let first = try await rows(store, owner)
        XCTAssertEqual(first, [night], "the original from before the edit came back with it")
    }

    func testADeletionHidesNoSleepTheUserSetInItsHours() async throws {
        let (store, reader) = try await open()
        _ = try await store.upsertSleepSessions([sleep(clock(-1), clock(7), owner: owner)], deviceId: owner)
        _ = try await editTimes(try await nightRef(reader), clock(1), clock(8), store)
        let early = try await call("sleep.addNap", ["start": clock(-1, 10), "end": clock(-1, 50)], reader)
        XCTAssertEqual(early["ok"] as? Bool, true, "\(early)")
        _ = try await deleteByRef(try await nightRef(reader), store)
        let naps = await CoreRead.naps(from: clock(-12), to: clock(24), reader: reader)
        XCTAssertEqual(naps.map(\.startTs), [clock(-1, 10)])

        let late = try await call("sleep.addNap", ["start": clock(3), "end": clock(4)], reader)
        XCTAssertEqual(late["ok"] as? Bool, true, "\(late)")
        let both = await CoreRead.naps(from: clock(-12), to: clock(24), reader: reader)
        XCTAssertEqual(both.map(\.startTs), [clock(-1, 10), clock(3)], "a nap set in the hours of a deleted night is shown")
    }

    /// The strap's nap, deleted; one by hand over it, deleted too. The first deletion counts again, also after an undo.
    func testANapTheUserDeletedStaysDeletedWhenTheirOwnGoes() async throws {
        let (store, reader) = try await open()
        let found = sleep(clock(14), clock(15), owner: owner)
        _ = try await store.upsertSleepSessions([sleep(clock(-1), clock(7), owner: owner), found], deviceId: owner)
        func naps() async -> [CoreRead.Nap] { await CoreRead.naps(from: clock(-12), to: clock(24), reader: reader) }
        let first = await naps()
        _ = try await deleteByRef(try XCTUnwrap(first.first?.nightRef), store)
        let added = try await call("sleep.addNap", ["start": clock(13, 50), "end": clock(15, 10)], reader)
        XCTAssertEqual(added["ok"] as? Bool, true, "\(added)")
        let mine = await naps()
        XCTAssertEqual(mine.map(\.startTs), [clock(13, 50)])

        let deleted = try await deleteByRef(try XCTUnwrap(mine.first?.nightRef), store)
        _ = try await store.upsertSleepSessions([found], deviceId: owner)
        let none = await naps()
        XCTAssertEqual(none.map(\.startTs), [], "the scorer found it again, and it stays deleted")
        let kept = try await markers(store)
        XCTAssertEqual(kept, [[clock(14), clock(15)]])

        let undo = String(decoding: try JSONSerialization.data(withJSONObject: XCTUnwrap(deleted.first)), as: UTF8.self)
        _ = await CoreSleepActions.mutate("sleep.undoDelete", json: undo, store: store)
        let back = await naps()
        XCTAssertTrue(back.contains { $0.startTs == clock(13, 50) })
        let still = try await markers(store)
        XCTAssertEqual(still, kept)
    }

    /// A deleted nap, a night made to cover its hours, that night deleted and brought back: the nap's deletion is still there.
    func testUndoTakesBackItsOwnDeletionOnly() async throws {
        let (store, reader) = try await open()
        let nap = sleep(clock(9), clock(9, 30), owner: owner)
        _ = try await store.upsertSleepSessions([sleep(clock(-1), clock(7), owner: owner), nap], deviceId: owner)
        let first = await CoreRead.naps(from: clock(-12), to: clock(24), reader: reader)
        _ = try await deleteByRef(try XCTUnwrap(first.first?.nightRef), store)
        let longer = try await editTimes(try await nightRef(reader), clock(-1), clock(10), store)
        XCTAssertEqual(longer["changed"] as? Bool, true, "\(longer)")
        let deleted = try await deleteByRef(try await nightRef(reader), store)
        let undo = String(decoding: try JSONSerialization.data(withJSONObject: XCTUnwrap(deleted.first)), as: UTF8.self)
        _ = await CoreSleepActions.mutate("sleep.undoDelete", json: undo, store: store)
        let kept = try await markers(store)
        XCTAssertEqual(kept, [[clock(9), clock(9, 30)]])
        let back = try await rows(store, owner)
        XCTAssertEqual(back.map(\.endTs), [clock(10)])
        _ = try await editTimes(try await nightRef(reader), clock(-1), clock(7), store)
        _ = try await store.upsertSleepSessions([nap], deviceId: owner)
        let naps = await CoreRead.naps(from: clock(-12), to: clock(24), reader: reader)
        XCTAssertEqual(naps.map(\.startTs), [], "the scorer found it again, and it stays deleted")
    }

    /// The same when both deletions start in the same second, and when the undo comes twice.
    func testTwoDeletionsWithOneStartAreTwo() async throws {
        let (store, reader) = try await open()
        _ = try await store.upsertSleepSessions([sleep(clock(1), clock(4), owner: owner)], deviceId: owner)
        _ = try await deleteByRef(try await nightRef(reader), store)
        _ = try await store.upsertSleepSessions([sleep(clock(5), clock(9), owner: owner)], deviceId: owner)
        let longer = try await editTimes(try await nightRef(reader), clock(1), clock(9), store)
        XCTAssertEqual(longer["changed"] as? Bool, true, "\(longer)")
        let deleted = try await deleteByRef(try await nightRef(reader), store)
        let both = try await markers(store)
        XCTAssertEqual(both.map { $0[1] }.sorted(), [clock(4), clock(9)], "none was joined to the other")
        let undo = String(decoding: try JSONSerialization.data(withJSONObject: XCTUnwrap(deleted.first)), as: UTF8.self)
        for _ in 0..<2 {
            _ = await CoreSleepActions.mutate("sleep.undoDelete", json: undo, store: store)
            let kept = try await markers(store)
            XCTAssertEqual(kept, [[clock(1), clock(4)]])
        }
        let back = try await rows(store, owner)
        XCTAssertEqual(back.map(\.endTs), [clock(9)])
    }

    /// A sleep of a source that no page of the strap reads uncovers nothing that was deleted there.
    func testAnotherSourcesSleepUncoversNoDeletion() async throws {
        let (store, reader) = try await open()
        let night = sleep(clock(-1), clock(7), owner: owner)
        _ = try await store.upsertSleepSessions([night], deviceId: owner)
        _ = try await deleteByRef(try await nightRef(reader), store)
        _ = try await store.upsertSleepSessions([sleep(clock(-1), clock(7), owner: "ring", edited: true)], deviceId: "ring")
        _ = try await store.upsertSleepSessions([night], deviceId: owner)
        let nights = await CoreRead.nights(from: clock(-12), to: clock(24), reader: reader)
        XCTAssertEqual(nights.count, 0)
    }

    private func stages(_ list: [(Int, Int, String)]) -> [[String: Any]] {
        list.map { ["start": $0.0, "end": $0.1, "stage": $0.2] }
    }

    func testAStageEditIsKeptAndItsUndoGivesTheFirstNightBack() async throws {
        let (store, reader) = try await open()
        let night = sleep(clock(-1), clock(7), owner: owner)
        _ = try await store.upsertSleepSessions([night], deviceId: owner)
        let ref = try json(try await nightRef(reader))
        let gap = try await call("sleep.editStages", ["nightRef": ref, "stages": stages(
            [(clock(-1), clock(2), "light"), (clock(2, 30), clock(7), "deep")])], reader)
        XCTAssertEqual(gap["error"] as? String, "stagesDoNotFill")
        let unknown = try await call("sleep.editStages", ["nightRef": ref, "stages": stages(
            [(clock(-1), clock(2), "light"), (clock(2), clock(7), "dozing")])], reader)
        XCTAssertEqual(unknown["error"] as? String, "stagesDoNotFill")
        let untouched = try await rows(store, owner)
        XCTAssertEqual(untouched, [night])

        let saved = try await call("sleep.editStages", ["nightRef": ref, "stages": stages(
            [(clock(-1), clock(2), "light"), (clock(2), clock(3), "awake"), (clock(3), clock(7), "light")])], reader)
        XCTAssertEqual(saved["ok"] as? Bool, true)
        func awake() async throws -> Double? {
            let nights = await CoreRead.nights(from: clock(-12), to: clock(24), reader: reader)
            return nights.first?.minutes?.wake
        }
        var minutes = try await awake()
        XCTAssertEqual(minutes, 60)
        _ = try await editTimes(try await nightRef(reader), clock(-1), clock(7), store)
        minutes = try await awake()
        XCTAssertEqual(minutes, 60, "saving the same times again keeps the stages the user set")
        _ = try await editTimes(try await nightRef(reader), clock(-1), clock(2, 30), store)
        minutes = try await awake()
        XCTAssertEqual(minutes, 30, "new times cut the stages the user set")

        let undone = try await call("sleep.undoEdit", ["nightRef": json(try await nightRef(reader))], reader)
        XCTAssertEqual(undone["ok"] as? Bool, true)
        let first = try await rows(store, owner)
        XCTAssertEqual(first, [night])
        let again = try await call("sleep.undoEdit", ["nightRef": json(try await nightRef(reader))], reader)
        XCTAssertEqual(again["error"] as? String, "nothingToUndo")
    }

    func testAnUndoneEditDoesNotCoverANapSetSince() async throws {
        let (store, reader) = try await open()
        _ = try await store.upsertSleepSessions([sleep(clock(-1), clock(7), owner: owner)], deviceId: owner)
        let edit = try await call("sleep.editNight", ["nightRef": json(try await nightRef(reader)), "start": clock(-1),
                                                      "end": clock(5)], reader)
        XCTAssertEqual(edit["ok"] as? Bool, true)
        // A nap as an older build stored it, without stages. The page lists it beside the night.
        _ = try await store.upsertSleepSessions([CachedSleepSession(
            startTs: clock(6), endTs: clock(6, 30), efficiency: nil, restingHr: nil, avgHrv: nil, stagesJSON: nil,
            userEdited: true, deviceId: owner)], deviceId: owner)
        let undo = try await call("sleep.undoEdit", ["nightRef": json(try await nightRef(reader))], reader)
        XCTAssertEqual(undo["error"] as? String, "overlapsSleep")
        XCTAssertEqual((undo["overlaps"] as? [String: Any])?["start"] as? Int, clock(6))
        let over = try await call("sleep.editNight", ["nightRef": json(try await nightRef(reader)), "start": clock(-1),
                                                      "end": clock(6, 10)], reader)
        XCTAssertEqual(over["error"] as? String, "overlapsSleep")
        let later = try await call("sleep.editNight", ["nightRef": json(try await nightRef(reader)), "start": clock(0),
                                                       "end": clock(5)], reader)
        XCTAssertEqual(later["ok"] as? Bool, true)
        let both = try await rows(store, owner)
        XCTAssertEqual(both.map(\.effectiveStartTs), [clock(0), clock(6)])
        XCTAssertEqual(both.map(\.endTs), [clock(5), clock(6, 30)], "a new bedtime does not bring back the hours the user cut off")

        try await join(both, store)
        let earlier = try await call("sleep.editNight", ["nightRef": json(try await nightRef(reader)), "start": clock(-1),
                                                         "end": clock(6, 30)], reader)
        XCTAssertEqual(earlier["ok"] as? Bool, true, "\(earlier)")
        let one = try await rows(store, owner)
        XCTAssertEqual(one.map(\.endTs), [clock(5), clock(6, 30)], "nor when the two are joined")
        let still = try await call("sleep.undoEdit", ["nightRef": json(try await nightRef(reader))], reader)
        XCTAssertEqual(still["error"] as? String, "overlapsSleep")
        let same = try await rows(store, owner)
        XCTAssertEqual(same, one)
    }

    /// Android's "Merge split sleep".
    private func join(_ parts: [CachedSleepSession], _ store: WhoopStore) async throws {
        let wire = try JSONSerialization.data(withJSONObject: [
            "deviceId": owner, "nightDate": day, "sessionIds": parts.map { "\(owner):\($0.startTs)" }])
        let answer = await CoreSleepActions.run("sleep.mergeSplit", json: String(decoding: wire, as: UTF8.self), store: store)
        let reply = try JSONSerialization.jsonObject(with: Data(answer.utf8)) as? [String: Any]
        XCTAssertEqual(reply?["ok"] as? Bool, true, answer)
    }

    func testANightJoinedWithANapTakesANewBedtimeAndGivesItBack() async throws {
        for bedtime in [clock(-2), clock(0)] {
            let (store, reader) = try await open()
            func shown() async throws -> CoreRead.Night {
                let nights = await CoreRead.nights(from: clock(-12), to: clock(24), reader: reader)
                XCTAssertEqual(nights.count, 1)
                return try XCTUnwrap(nights.first)
            }
            _ = try await store.upsertSleepSessions([sleep(clock(-1), clock(7), owner: owner)], deviceId: owner)
            let nap = try await call("sleep.addNap", ["start": clock(14), "end": clock(14, 30)], reader)
            XCTAssertEqual(nap["ok"] as? Bool, true)
            let apart = try await rows(store, owner)
            try await join(apart, store)
            let joined = try await shown()
            XCTAssertEqual(joined.endTs, clock(14, 30), "the page shows the two as one, and sends that end")

            let saved = try await editTimes(XCTUnwrap(joined.nightRef), bedtime, joined.endTs, store)
            XCTAssertEqual(saved["changed"] as? Bool, true, "\(saved)")
            let after = try await rows(store, owner)
            XCTAssertEqual(after.map(\.effectiveStartTs), [bedtime, clock(14)])
            XCTAssertEqual(after.map(\.endTs), [clock(7), clock(14, 30)], "no minute is in both")
            XCTAssertEqual(after.last, apart.last, "the nap is as the user set it")
            let later = try await shown()
            XCTAssertEqual([later.startTs, later.endTs], [bedtime, joined.endTs])
            let naps = await CoreRead.naps(from: clock(-12), to: clock(24), reader: reader)
            XCTAssertEqual(naps, [], "the nap is counted in the night and not beside it")

            let undone = try await call("sleep.undoEdit", ["nightRef": json(XCTUnwrap(later.nightRef))], reader)
            XCTAssertEqual(undone["ok"] as? Bool, true, "\(undone)")
            let back = try await rows(store, owner)
            XCTAssertEqual(back, apart)
            let first = try await shown()
            XCTAssertEqual(first, joined)
        }
    }

    func testANapIsSavedOnceAndSleepIsNeverMadeUp() async throws {
        let (store, reader) = try await open()
        // The night ends half a minute after the minute that a page shows.
        let night = sleep(clock(-1), clock(7) + 30, owner: owner)
        _ = try await store.upsertSleepSessions([night], deviceId: owner)
        let still = (clock(14)..<clock(14, 30)).map { GravitySample(ts: $0, x: 0, y: 0, z: 1) }
        try await store.insert(Streams(gravity: still), deviceId: strap, clock: .strapClockRaw)
        for _ in 0..<2 {
            let measured = try await call("sleep.addNap", ["start": clock(14), "end": clock(14, 30)], reader)
            XCTAssertEqual(measured["ok"] as? Bool, true, "a second tap finds the nap there")
        }
        let without = try await call("sleep.addNap", ["start": clock(7), "end": clock(7, 40)], reader)
        XCTAssertEqual(without["ok"] as? Bool, true, "\(without)")
        let over = try await call("sleep.addNap", ["start": clock(6), "end": clock(7, 20)], reader)
        XCTAssertEqual(over["error"] as? String, "overlapsSleep")

        let saved = try await rows(store, owner)
        XCTAssertEqual(saved.map(\.startTs), [clock(-1), clock(7) + 30, clock(14)])
        XCTAssertEqual(saved.map(\.endTs), [night.endTs, clock(7, 40), clock(14, 30)])
        XCTAssertEqual(saved.map { SleepNight.asleepMinutes($0.stagesJSON, effectiveStartTs: $0.startTs) }, [480.5, 0, 30])
        let naps = await CoreRead.naps(from: clock(-12), to: clock(24), reader: reader)
        XCTAssertEqual(naps.map(\.startTs), [clock(7) + 30, clock(14)], "a nap without readings is listed too")
        XCTAssertEqual(naps.map(\.measured), [false, true])
        XCTAssertEqual(naps.map(\.countedMinutes), [0, 30])
        let nights = await CoreRead.nights(from: clock(-12), to: clock(24), reader: reader)
        XCTAssertEqual(nights.map(\.endTs), [night.endTs], "a nap half a minute after waking is no part of the night")

        let ref = try XCTUnwrap(naps.last?.nightRef)
        let longer = try await call("sleep.editNight", ["nightRef": json(ref), "start": clock(14), "end": clock(15)], reader)
        XCTAssertEqual(longer["ok"] as? Bool, true)
        let still2 = await CoreRead.naps(from: clock(-12), to: clock(24), reader: reader)
        XCTAssertEqual(still2.map(\.asleepMinutes), [0, 30], "the half hour without readings is not sleep")
    }

    func testAKilledWorkoutIsReadBackWithItsStartAndSavedOnce() async throws {
        let folder = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: folder) }
        let path = folder.appendingPathComponent("workout.sqlite").path
        let start = Double(clock(17)), end = Double(clock(17, 40))
        let pause: [String: Any] = ["startUnixSeconds": Double(clock(17, 10)), "endUnixSeconds": Double(clock(17, 15))]
        func readings(_ from: Int, _ to: Int) -> [[String: Any]] {
            stride(from: from, to: to, by: 5).map { ["at": Double($0), "bpm": 140] }
        }
        func part(_ more: [String: Any]) -> [String: Any] { more.merging(["start": start, "sport": "Running"]) { $1 } }
        do {
            let before = try await WhoopStore(path: path)
            let reader = StoreReader(store: before, activeDeviceId: strap, registeredWhoopIds: [])
            _ = try await call("workout.saveRunning", part(["readings": readings(clock(17), clock(17, 10))]), reader)
            _ = try await call("workout.saveRunning", part(["pauses": [pause], "readings": readings(clock(17, 10), clock(17, 20))]), reader)
        }
        let store = try await WhoopStore(path: path)
        let reader = StoreReader(store: store, activeDeviceId: strap, registeredWhoopIds: [])
        let back = try await call("workout.readRunning", [:], reader)
        XCTAssertEqual(back["start"] as? Double, start)
        XCTAssertEqual(back["sport"] as? String, "Running")
        XCTAssertEqual((back["readings"] as? [Any])?.count, 180, "fifteen minutes at one in five seconds, none from the pause")
        let other = try await call("workout.saveRunning", ["start": start + 60, "sport": "Cycling"], reader)
        XCTAssertEqual(other["error"] as? String, "anotherRunning", "a new one must not take the place of the one that runs")

        let saved = try await call("workout.finish", ["end": end], reader)
        XCTAssertEqual(saved["startTs"] as? Int, clock(17))
        let second = await CoreRecordOps.run("workout.finish", args: ["end": end + 60], reader: reader, store: store)
        XCTAssertEqual(second, "null")
        let late = try await call("workout.saveRunning", part(["readings": readings(clock(17, 20), clock(17, 21))]), reader)
        XCTAssertEqual(late["error"] as? String, "alreadyEnded", "a save that comes late does not bring it back")
        let nothing = await CoreRecordOps.run("workout.readRunning", args: [:], reader: reader, store: store)
        XCTAssertEqual(nothing, "null")
        let rows = try await store.workouts(deviceId: strap, from: clock(0), to: clock(24), limit: 10)
        XCTAssertEqual(rows.map { [$0.startTs, $0.endTs, Int($0.durationS ?? 0)] }, [[clock(17), clock(17, 40), 35 * 60]])
    }

    func testAWorkoutOfSecondsIsAskedAboutAndAFailedSaveKeepsIt() async throws {
        let folder = FileManager.default.temporaryDirectory.appendingPathComponent("workout-fail-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        let path = folder.appendingPathComponent("workout.sqlite").path
        var store = try await WhoopStore(path: path, pruneUndoOnOpen: false)
        defer {
            try? store.close()
            try? FileManager.default.removeItem(at: folder)
        }
        var reader = StoreReader(store: store, activeDeviceId: strap, registeredWhoopIds: [])
        let start = Double(clock(17))
        _ = try await call("workout.saveRunning", ["start": start, "sport": "Running"], reader)
        let short = try await call("workout.finish", ["end": start + 20], reader)
        XCTAssertEqual(short["error"] as? String, "askShort")
        XCTAssertEqual(short["seconds"] as? Int, 20)
        try store.close()
        try Self.mutateOfflineSQLite(at: path) { db in
            try db.execute(sql: "CREATE TRIGGER fail_recording BEFORE INSERT ON workoutRecording BEGIN SELECT RAISE(ABORT, 'disk full'); END")
        }
        store = try await WhoopStore(path: path, pruneUndoOnOpen: false)
        reader = StoreReader(store: store, activeDeviceId: strap, registeredWhoopIds: [])
        let failed = try await call("workout.finish", ["end": start + 900], reader)
        XCTAssertEqual(failed["error"] as? String, "notSaved")
        let rows = try await store.workouts(deviceId: strap, from: clock(0), to: clock(24), limit: 10)
        XCTAssertEqual(rows, [])
        let running = try await call("workout.readRunning", [:], reader)
        XCTAssertEqual(running["start"] as? Double, start)
        let gone = try await call("workout.discardRunning", [:], reader)
        XCTAssertEqual(gone["discarded"] as? Bool, true)
    }

    func testARunWithoutTheStrapKeepsItsWholeDistance() async throws {
        let (store, reader) = try await open()
        let start = Double(clock(17)), pauses = [["startUnixSeconds": start + 1500]]
        let run: [String: Any] = ["start": start, "sport": "Running"]
        _ = try await call("workout.saveRunning", run.merging(["distanceM": 4200]) { $1 }, reader)
        // The last figure of the route comes with Finish, in a pause.
        for distance in [5000, 5012] {
            _ = try await call("workout.saveRunning", run.merging(["distanceM": distance, "pauses": pauses]) { $1 }, reader)
        }
        _ = try await call("workout.finish", ["end": start + 1800], reader)
        let rows = try await store.workouts(deviceId: strap, from: clock(0), to: clock(24), limit: 10)
        XCTAssertEqual(rows.map(\.distanceM), [5012])
        XCTAssertEqual(rows.map(\.durationS), [1500])
        XCTAssertEqual(rows.map(\.avgHr), [nil])
    }

    /// Half an hour with a pause of five minutes. A later end adds its minutes and not the pause, and an end inside the pause cuts it.
    func testNewTimesKeepThePausesOut() async throws {
        let (store, reader) = try await open()
        let start = clock(17), pause = ["startUnixSeconds": Double(start + 600), "endUnixSeconds": Double(start + 900)]
        _ = try await call("workout.saveRunning", ["start": start, "sport": "Running", "pauses": [pause]], reader)
        _ = try await call("workout.finish", ["end": start + 1800], reader)
        var key = WorkoutKey(deviceId: strap, startTs: start, sport: "Running")
        func length(_ from: Int, _ to: Int) async throws -> Double? {
            key = try await CoreWrite.saveWorkout(.init(start: from, end: to, sport: "Running"), deviceId: strap, replacing: key,
                                                  store: store, now: clock(20))
            return try await store.workouts(deviceId: strap, from: from, to: from, limit: 1).first?.durationS
        }
        let longer = try await length(start, start + 2400), moved = try await length(start + 300, start + 2400)
        let cut = try await length(start + 300, start + 720)
        XCTAssertEqual([longer, moved, cut], [2100, 1800, 300])
    }

    /// A workout without the strap: the live page and the page of the finished workout get the same estimate, which says that
    /// no heart rate went into it. The store holds no energy, no strain and no source for one. A typed figure stays as typed.
    func testAWorkoutWithoutHeartRateStoresNoEnergyAndShowsAnEstimate() async throws {
        let (store, reader) = try await open()
        let start = Double(clock(17))
        let snapshot = GooseClock.fixed(instant: Date(timeIntervalSince1970: start + 1800), zone: .gmt).snapshot()
        _ = try await call("workout.saveRunning", ["start": start, "sport": "Cycling"], reader)
        let unknown = await CoreScoreOps.run("read.runningWorkoutEnergy", args: [:], reader: reader, store: store, snapshot: snapshot)
        XCTAssertEqual(unknown, "null", "nobody entered a weight, and none stands in for it")
        try CoreAnalysis.saveBodyDetailsChecked(BodyDetails(weightKg: 80, heightCm: 180, ageYears: 40), to: store)
        let live = try await CoreRead.runningWorkoutEnergy(reader: reader, now: Date(timeIntervalSince1970: start + 1800))
        XCTAssertEqual(live?.withoutHeartRate, true)
        _ = try await call("workout.finish", ["end": start + 1800, "weightKg": 80, "heightCm": 180, "age": 40], reader)
        let rows = try await store.workouts(deviceId: strap, from: clock(0), to: clock(24), limit: 10)
        XCTAssertEqual(rows.map(\.energyKcal), [nil])
        XCTAssertEqual(rows.map(\.strain), [nil])
        let sources = try await store.workoutEnergySources(deviceId: strap, from: clock(0), to: clock(24))
        XCTAssertTrue(sources.isEmpty)
        let row = try XCTUnwrap(rows.first)
        let wire = try JSONSerialization.jsonObject(with: Data(CoreRead.json(row).utf8))
        let text = await CoreScoreOps.run("read.workoutEnergy", args: ["workout": wire], reader: reader, store: store, snapshot: snapshot)
        let shown = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(try XCTUnwrap(text).utf8)) as? [String: Any])
        XCTAssertEqual(shown["basis"] as? String, "metTable")
        XCTAssertEqual(shown["withoutHeartRate"] as? Bool, true)
        XCTAssertEqual(shown["kcal"] as? Double ?? 0, live?.kcal ?? -1, accuracy: 0.01)

        let typed = try await CoreWrite.saveWorkout(.init(start: clock(9), end: clock(10), sport: "Rowing", energyKcal: 321),
                                                    deviceId: strap, store: store, now: clock(18))
        let whose = try await store.workoutEnergySources(deviceId: strap, from: typed.startTs, to: typed.startTs)
        XCTAssertEqual(whose[typed], .entered, "no build works it out again")
        let kept = try await store.workouts(deviceId: strap, from: typed.startTs, to: typed.startTs, limit: 1)
        let said = try await CoreRead.workoutEnergy(of: try XCTUnwrap(kept.first), reader: reader)
        XCTAssertEqual(said, WorkoutEnergyEstimate.Resolved(kcal: 321, provenance: .recorded))
    }

    func testARecordingEndsByNowAndWithinADay() async throws {
        let (store, reader) = try await open()
        let now = Int(Date().timeIntervalSince1970), start = now - 30 * 3600
        _ = try await call("workout.saveRunning", ["start": start, "sport": "Running", "readings": [["at": start + 60, "bpm": 120],
                                                                                                    ["at": start + 120, "bpm": 130]]], reader)
        let future = try await call("workout.finish", ["end": now + 120], reader)
        XCTAssertEqual(future["error"] as? String, "endsInFuture")
        for end in [["end": now], [:]] {
            let forgotten = try await call("workout.finish", end, reader)
            XCTAssertEqual(forgotten["error"] as? String, "tooLong")
            XCTAssertEqual(forgotten["maxSeconds"] as? Int, 24 * 3600)
        }
        let none = try await store.workouts(deviceId: strap, from: start - 1, to: now, limit: 10)
        XCTAssertEqual(none, [])
        let running = try await call("workout.readRunning", [:], reader)
        XCTAssertEqual((running["readings"] as? [Any])?.count, 2, "nothing of it is gone")

        let saved = try await call("workout.finish", ["end": start + 3600], reader)
        XCTAssertEqual(saved["startTs"] as? Int, start)
        let rows = try await store.workouts(deviceId: strap, from: start - 1, to: now, limit: 10)
        XCTAssertEqual(rows.map(\.endTs), [start + 3600])
        // Two minutes with a reading in an hour are no average of it (`MeasuredEnough`). It was 125 before that rule.
        XCTAssertEqual(rows.map(\.avgHr), [nil])
    }

    func testAWorkoutAndItsRatingAreSavedTogetherOrNotAtAll() async throws {
        let (store, reader) = try await open()
        func saved() async throws -> [WorkoutRow] { try await store.workouts(deviceId: strap, from: clock(0), to: clock(24), limit: 10) }
        let run: [String: Any] = ["start": clock(8), "end": clock(9), "sport": "Running"]
        for (field, value) in [("rating", 11.0), ("strain", 22.0)] {
            let refused = try await call("workout.save", run.merging([field: value]) { $1 }, reader)
            XCTAssertEqual(refused["error"] as? String, "outOfRange")
            XCTAssertEqual(refused["field"] as? String, field)
        }
        var rows = try await saved()
        XCTAssertEqual(rows, [])
        let ok = try await call("workout.save", run.merging(["rating": 8, "strain": 10.5]) { $1 }, reader)
        XCTAssertEqual(ok["startTs"] as? Int, clock(8))
        rows = try await saved()
        XCTAssertEqual(try XCTUnwrap(rows.first?.strain), 50, accuracy: 1e-9, "half of 21 is half of the stored scale")

        let beside: [String: Any] = ["start": clock(8, 30), "end": clock(9, 30), "sport": "Cycling"]
        let asked = try await call("workout.save", beside, reader)
        XCTAssertEqual(asked["error"] as? String, "askOverlap")
        let both = try await call("workout.save", beside.merging(["keepOverlap": true]) { $1 }, reader)
        XCTAssertNil(both["error"])

        let moved = try await call("workout.save", ["start": clock(7), "end": clock(8), "sport": "Walking",
                                                    "replacing": ["startTs": clock(8), "sport": "Running"]], reader)
        XCTAssertNil(moved["error"], "\(moved)")
        rows = try await saved()
        XCTAssertEqual(rows.map(\.sport), ["Walking", "Cycling"], "changed, not added")
        XCTAssertEqual(try XCTUnwrap(rows.first?.strain), 50, accuracy: 1e-9, "what the user did not change stays")
        let rating = try await call("workout.readRating", ["startTs": clock(7)], reader)
        XCTAssertEqual(rating["rpe"] as? Double, 8, "the rating goes with its workout")
        _ = try await call("workout.rate", ["startTs": clock(7), "sport": "Walking", "rating": 3], reader)
        let changed = try await call("workout.readRating", ["startTs": clock(7)], reader)
        XCTAssertEqual(changed["rpe"] as? Double, 3)
        let gone = try await call("workout.rate", ["startTs": clock(12), "sport": "Walking", "rating": 3], reader)
        XCTAssertEqual(gone["error"] as? String, "workoutGone")
    }

    /// `sleep.bedtime` reads the nights itself: from seven of the last fourteen on it has a usual one, and one that was set comes first.
    func testTheBedtimeIsTheOneThatWasSetElseTheUsualOne() async throws {
        let (store, reader) = try await open()
        let args: [String: Any] = ["dayIso": day, "zone": ["offsetSec": HostTimeZone.offsetSec(forEpoch: midnight)]]
        func night(_ ago: Int) -> CachedSleepSession { sleep(clock(-2, 30) - ago * 86_400, clock(6) - ago * 86_400, owner: owner) }
        _ = try await store.upsertSleepSessions((0..<6).map(night), deviceId: owner)
        let six = try await call("sleep.bedtime", args, reader)
        XCTAssertEqual(six["source"] as? String, "assumed")
        XCTAssertEqual(six["words"] as? String, "23:00 assumed")
        _ = try await store.upsertSleepSessions((6..<20).map(night), deviceId: owner)
        let usual = try await call("sleep.bedtime", args, reader)
        XCTAssertEqual(usual["source"] as? String, "usual")
        XCTAssertEqual(usual["words"] as? String, "Usual bedtime, from 14 nights")
        XCTAssertEqual(usual["epochSec"] as? Int, clock(22, 30))
        let planned = try await call("sleep.bedtime", args.merging(["plannedEpochSec": clock(22)]) { $1 }, reader)
        XCTAssertEqual(planned["epochSec"] as? Int, clock(22))
        let logged = try await call("sleep.bedtime", args.merging(["plannedEpochSec": clock(22), "loggedEpochSec": clock(21)]) { $1 }, reader)
        XCTAssertEqual(logged["epochSec"] as? Int, clock(21))
        XCTAssertTrue(CoreCall.pureReadOps.contains("sleep.bedtime"))
    }

    func testTonightsNeedFollowsTheNightsAndTheNapsOfTheStore() async throws {
        let (store, reader) = try await open()
        let now = Date(timeIntervalSince1970: Double(clock(20)))
        func night(_ ago: Int) -> CachedSleepSession { sleep(clock(-1) - ago * 86_400, clock(6) - ago * 86_400, owner: owner) }
        _ = try await store.upsertSleepSessions((0..<5).map(night), deviceId: owner)
        let few = try await CoreTonightNeed.read(reader: reader, now: now)
        XCTAssertTrue(few.baseIsDefault)
        XCTAssertNil(few.debtPartMinutes)
        XCTAssertEqual(few.napMinutes, 0)
        _ = try await store.upsertSleepSessions([sleep(clock(14), clock(14, 20), stage: "asleep", owner: owner, edited: true)],
                                                deviceId: owner)
        let rested = try await CoreTonightNeed.read(reader: reader, now: now)
        XCTAssertEqual(rested.napMinutes, 20)
        XCTAssertEqual(rested.totalMinutes, few.totalMinutes - 20)
        // Twelve nights were enough for a need of the wearer's own while it took seven. It takes fourteen now (`MeanStretch`).
        _ = try await store.upsertSleepSessions((5..<12).map(night), deviceId: owner)
        let twelve = try await CoreTonightNeed.read(reader: reader, now: now)
        XCTAssertTrue(twelve.baseIsDefault)
        _ = try await store.upsertSleepSessions((12..<14).map(night), deviceId: owner)
        let known = try await CoreTonightNeed.read(reader: reader, now: now)
        XCTAssertFalse(known.baseIsDefault)
    }
}
