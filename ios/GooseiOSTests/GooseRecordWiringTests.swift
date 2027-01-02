import Foundation
import GooseBiohack
import GooseCore
import StrandAnalytics
import StrandCore
import enum StrandCore.CoreUndo
import Testing
import WhoopStore
@testable import GooseiOS

/// The iPhone's side of what the user records: the core's refusal reaches the caller, and a running workout outlives the app.
@MainActor @Suite(.serialized)
struct GooseRecordWiringTests {
    private func coordinator(_ store: WhoopStore) -> GooseStoreCoordinator {
        GooseStoreCoordinator(whoopHandle: GooseWhoopStoreHandle { store }, openBiohack: {
            try SqliteBiohackStore(path: nil, zone: .utc, clock: { 0 }, observesSuspensionNotifications: false)
        })
    }

    @Test func aNapEndsNowAndOneOverAnotherSleepIsNotSaved() async throws {
        let now = Int(Date().timeIntervalSince1970)
        var nap = ActivityCaptureEntry(target: .present(.live))
        nap.chooseNap()
        #expect(nap.hours(at: Int64(now)) == nil, "a length was made up")
        nap.minutes = 20
        let hours = try #require(nap.hours(at: Int64(now)))
        #expect(hours.end == now && hours.start == now - 1_200, "a nap logged now ended in the future")
        let coordinator = coordinator(try await WhoopStore.inMemory())
        try await coordinator.logNap(startTs: now - 7_200, endTs: now - 3_600)
        // Twice is the same nap. Another one over it is refused, and says which sleep is in the way.
        try await coordinator.logNap(startTs: now - 7_200, endTs: now - 3_600)
        await #expect(throws: SleepWriteRefusal.self) {
            try await coordinator.logNap(startTs: now - 5_400, endTs: now - 1_800)
        }
        await #expect(throws: SleepWriteRefusal.window(.endsInFuture)) {
            try await coordinator.logNap(startTs: now - 600, endTs: now + 600)
        }
    }

    @Test func aRunningWorkoutIsThereAgainAndIsSavedOnce() async throws {
        let store = coordinator(try await WhoopStore.inMemory())
        let start = Date().addingTimeInterval(-2_400), end = start.addingTimeInterval(2_340)
        let first = GooseRunningWorkout { store }
        await first.start(sport: "Rowing", now: start)
        await first.pause(now: start.addingTimeInterval(600))
        await first.resume(now: start.addingTimeInterval(900))

        // The app was stopped: nothing in memory is left.
        let second = GooseRunningWorkout { store }
        await second.restore()
        #expect(second.record?.sport == "Rowing" && second.seconds(at: end) == 2_040, "the pause counted, or the start moved")
        let key = try await second.finish(sport: "Rowing", at: end, keepShort: false, in: store)
        #expect(key?.startTs == Int(start.timeIntervalSince1970) && second.record == nil)
        #expect(try await second.finish(sport: "Rowing", at: end, keepShort: false, in: store) == nil, "a second Finish saved again")
        #expect(try await store.runningWorkout() == nil)
    }

    /// A recording left running for more than a day is not lost: it is kept, the user is asked, and their end saves it.
    @Test func aRecordingTooLongToEndNowIsKeptAndSavedAtTheEndTheUserGives() async throws {
        let store = coordinator(try await WhoopStore.inMemory())
        let start = Date().addingTimeInterval(-30 * 3_600)
        let running = GooseRunningWorkout { store }
        await running.start(sport: "Rowing", now: start)
        await #expect(throws: WorkoutWriteRefusal.window(.tooLong(maxSeconds: 86_400))) {
            _ = try await running.finish(sport: "Rowing", at: Date(), keepShort: false, in: store)
        }
        #expect(running.record != nil && running.endRefused != nil, "the refused recording was let go of, or nothing asks")
        let key = try await running.finish(sport: "Rowing", at: start.addingTimeInterval(3_600), keepShort: false, in: store)
        #expect(key?.startTs == Int(start.timeIntervalSince1970) && running.record == nil && running.endRefused == nil)
    }

    /// Nobody can type a recording again. Its delete acts at once, stands in "Can be undone", and is undone with all that was recorded. None
    /// of it needs the dose journal, which does not open here.
    @Test func aDeletedRecordingIsInTheListAndComesBackWhole() async throws {
        let whoop = try await WhoopStore.inMemory()
        let revisions = GooseStoreRevisions()
        let store = GooseStoreCoordinator(whoopHandle: GooseWhoopStoreHandle { whoop }, openBiohack: { throw GooseStoreError.unavailable },
                                          admission: GooseWriterAdmission(), revisions: revisions)
        let start = Date().addingTimeInterval(-2_400), running = GooseRunningWorkout { store }
        await running.start(sport: "Rowing", now: start)
        let key = try #require(try await running.finish(sport: "Rowing", at: start.addingTimeInterval(2_340), keepShort: false, in: store))
        let recorded = try #require(try await whoop.workoutRecording(for: key))
        let first = try await store.deleteWorkout(key, actionId: "remove-recording")
        let deleted = try #require(first)
        let committed = revisions.revision
        let replay = try await store.deleteWorkout(key, actionId: "remove-recording")
        #expect(replay == deleted && revisions.revision == committed)
        #expect(deleted.kind == "workout.deleted" && deleted.name.hasPrefix("Rowing, "))
        #expect(try await whoop.workoutRecording(for: key) == nil)
        #expect(try await store.undoable() == [deleted])
        await #expect(throws: WorkoutWriteRefusal.workoutGone) { _ = try await store.deleteWorkout(key) }

        try await store.undo(operationId: deleted.id)
        let undone = revisions.revision
        let consumed = try await store.deleteWorkout(key, actionId: "remove-recording")
        #expect(consumed == nil && revisions.revision == undone)
        #expect(try await whoop.workoutRecording(for: key) == recorded)
        // With no strap entries to return, the combined list must report the unavailable journal.
        let remaining = try await CoreUndo.list(store: whoop)
        #expect(remaining.isEmpty)
        await #expect(throws: BiohackStoreError.self) { _ = try await store.undoable() }
        await #expect(throws: GooseStoreError.undoIsOver) { try await store.undo(operationId: deleted.id) }
    }

    @Test func workoutReplayKeepsTheReceiptButOffersOnlyAnOpenUndo() async throws {
        let folder = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: folder) }
        let path = folder.appendingPathComponent("workout.sqlite").path
        let now: Int64 = 1_797_944_400_000
        let key = WorkoutKey(deviceId: "A", startTs: 1000, sport: "Running")
        let original = WorkoutRow(startTs: 1000, endTs: 1900, sport: "Running", source: "manual", durationS: 900,
                                  energyKcal: nil, avgHr: nil, maxHr: nil, strain: nil, distanceM: nil, zonesJSON: nil,
                                  notes: "synthetic", steps: nil)
        do {
            let seed = try await WhoopStore(path: path, clockNowMs: { now })
            defer { try? seed.close() }
            _ = try await seed.upsertWorkouts([original], deviceId: key.deviceId)
        }
        @MainActor func withSession<T: Sendable>(_ time: Int64, _ body: @MainActor (CoreSession) async throws -> T) async throws -> T {
            let session = try await CoreSession(strapStorePath: path, strapClockNowMs: { time })
            do {
                let result = try await body(session)
                try await session.close()
                return result
            } catch {
                try? await session.close()
                throw error
            }
        }
        let first = try await withSession(now) { session in
            let command = await session.prepareWorkoutDelete(actionId: "delete", workoutKey: key, expectedRevision: 0)
            let receipt = try await GooseCore.CoreUndo.apply(command)
            let token = try #require(receipt.undoToken)
            #expect(receipt.outcome == .applied && receipt.operationId == token.operationId)
            let cached = try await GooseCore.CoreUndo.apply(command)
            #expect(cached.outcome == .duplicateReplay && cached.undoToken == token)
            let conflict = await session.prepareWorkoutDelete(actionId: "delete", workoutKey: key, expectedRevision: 1)
            await #expect(throws: CoreUndoError.conflictingActionId(actionId: "delete")) {
                _ = try await GooseCore.CoreUndo.apply(conflict)
            }
            return receipt
        }
        try await withSession(now + 1000) { session in
            let command = await session.prepareWorkoutDelete(actionId: "delete", workoutKey: key, expectedRevision: 0)
            let replay = try await GooseCore.CoreUndo.apply(command)
            let token = try #require(replay.undoToken)
            #expect(token.operationId == first.operationId && replay.committedRevision == first.committedRevision)
            // A separately resolved token consumes the row while the cached token still has its own seal.
            let resolved = try await session.resolvePersistedUndoToken(operationId: token.operationId)
            _ = try await GooseCore.CoreUndo.undo(resolved)
            let consumed = try await GooseCore.CoreUndo.apply(command)
            #expect(consumed.undoToken == nil && consumed.operationId == first.operationId)
            #expect(consumed.outcome == .duplicateReplay && consumed.committedRevision == first.committedRevision)
        }
        try await withSession(now + 2000) { session in
            let command = await session.prepareWorkoutDelete(actionId: "delete", workoutKey: key, expectedRevision: 0)
            let replay = try await GooseCore.CoreUndo.apply(command)
            #expect(replay.outcome == .duplicateReplay && replay.undoToken == nil)
            #expect(replay.operationId == first.operationId && replay.actionId == first.actionId)
            #expect(replay.committedRevision == first.committedRevision && replay.committedAtMs == first.committedAtMs)
            let listed = try await session.undoableOperations()
            #expect(listed.isEmpty)
        }
        let check = try await WhoopStore(path: path, clockNowMs: { now + 2000 })
        defer { try? check.close() }
        let rows = try await check.workouts(deviceId: key.deviceId, from: 0, to: 2000, limit: 2)
        #expect(rows == [original])
    }

    /// Whichever end is set, the other follows the length, also over midnight.
    @Test func theStartTheEndAndTheLengthStayInStep() throws {
        var entry = ActivityCaptureEntry(target: .present(.live))
        let midnight: Int64 = 20_000 * 86_400
        entry.choose("Cycling", from: nil)
        entry.minutes = 40
        entry.when = .endsAt(midnight + 600)
        let evening = try #require(entry.hours(at: 0))
        #expect(evening.start == midnight - 1_800 && evening.end == midnight + 600)
        entry.when = .startsAt(midnight - 1_800)
        entry.minutes = 45
        let longer = try #require(entry.hours(at: 0))
        #expect(longer.start == midnight - 1_800 && longer.end == midnight + 900)
    }
}
