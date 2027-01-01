import Foundation
import Observation
import StrandAnalytics
import StrandCore
import WhoopStore

/// The workout that is running now. The core's record (`WorkoutRecordingTimeline`) has its start, its pauses, its readings
/// and its clock. This hands it the strap's heart rate and keeps it in the store, so it goes on when the sheet is closed,
/// and it is there again after the app was stopped. No second counter stands beside it.
@MainActor
@Observable
final class GooseRunningWorkout {
    /// The readings since the last save are what a stopped app can lose.
    nonisolated static let saveEvery: TimeInterval = 15

    private(set) var record: WorkoutRecordingTimeline?
    /// The stored record cannot be read. It blocks a new workout until it is discarded.
    private(set) var unreadable = false
    /// Why the last save did not work, for the page.
    private(set) var problem: String?
    /// Set when the core would not end the workout now, because it ran longer than a workout can be saved: the core's
    /// reason. The page then asks when it ended. It stays running, whole, until then or until it is discarded.
    private(set) var endRefused: String?
    /// The zones could not be read when this one began, so it counts none. Without a rate to draw them from it has none
    /// either, and nothing is said.
    private(set) var zonesUnread = false

    /// The live store, or nil while sample data shows.
    @ObservationIgnored private let openStore: () -> GooseStoreCoordinator?
    @ObservationIgnored private var restored = false
    @ObservationIgnored private var restoring: Task<Void, Never>?
    /// The save that runs. The next one waits for it, so an older record never lands on a newer one.
    @ObservationIgnored private var saving: Task<String?, Never>?
    @ObservationIgnored private var savedAt: TimeInterval = 0

    init(store: @escaping () -> GooseStoreCoordinator?) { openStore = store }

    func isPaused(at now: Date) -> Bool { record?.isPaused(atUnixSeconds: now.timeIntervalSince1970) ?? false }

    /// The workout's own clock at `now`: from its start, without its pauses. 0 when none runs.
    func seconds(at now: Date) -> Double { record?.activeSeconds(atUnixSeconds: now.timeIntervalSince1970) ?? 0 }

    /// Under a minute the core asks before it saves (`WorkoutWriteRefusal.askShort`).
    func isShort(at now: Date) -> Bool { seconds(at: now) < Double(WorkoutSource.minManualSpanSeconds) }

    /// Reads the workout that ran when the app stopped. Asked again after a failed read, and after another store took the
    /// place of this one (`again`).
    func restore(again: Bool = false) async {
        if again, record == nil { restored = false }
        guard !restored, let store = openStore() else { return }
        if let restoring { return await restoring.value }
        let task = Task {
            defer { restoring = nil }
            do {
                let stored = try await store.runningWorkout()
                // A workout started while this was read is the newer one; the core refuses to lose the other.
                if record == nil { record = stored }
                unreadable = false
                problem = nil
                restored = true
            } catch WorkoutWriteRefusal.unreadable {
                unreadable = true
                problem = Self.words(WorkoutWriteRefusal.unreadable)
                restored = true
            } catch {
                problem = "The running workout could not be read. \(Self.words(error))"
            }
        }
        restoring = task
        await task.value
    }

    /// Starts one at `now`. It is running only when the store has it.
    func start(sport: String, now: Date? = nil) async {
        await restore()
        guard restored, record == nil, !unreadable, let store = openStore() else { return }
        let now = now ?? store.sessionClock.commitInstant()
        // It records with or without zones: a failed read of them never stops a workout from starting.
        var zones: HRZoneSet?
        var unread = false
        do { zones = try await store.workoutZones(from: Int(now.timeIntervalSince1970)) } catch { unread = true }
        guard record == nil else { return }
        zonesUnread = unread
        var next = WorkoutRecordingTimeline(zones: zones)
        next.startUnixSeconds = now.timeIntervalSince1970
        next.sport = sport
        record = next
        endRefused = nil
        if await save() != nil { record = nil }
    }

    func pause(now: Date? = nil) async {
        guard let now = now ?? openStore()?.sessionClock.commitInstant() else { return }
        record?.beginPause(atUnixSeconds: now.timeIntervalSince1970)
        await save()
    }

    func resume(now: Date? = nil) async {
        guard let now = now ?? openStore()?.sessionClock.commitInstant() else { return }
        record?.endPause(atUnixSeconds: now.timeIntervalSince1970)
        await save()
    }

    /// Every heart rate the strap sends. A reading in a pause belongs to no workout: the record leaves it out.
    func heard(_ reading: LiveReading) {
        guard restored else {
            Task { await restore() }
            return
        }
        guard record != nil, let bpm = reading.value(now: reading.at) else { return }
        record?.recordHeartRate(bpm, atUnixSeconds: reading.at)
        guard abs(reading.at - savedAt) >= Self.saveEvery else { return }
        savedAt = reading.at
        Task { await save() }
    }

    /// Ends the workout at `end` and saves it, once. Nil when it was finished already. When it throws, it is still running.
    func finish(sport: String, at end: Date, keepShort: Bool, in store: GooseStoreCoordinator) async throws -> WorkoutKey? {
        record?.sport = sport
        // What came since the last save goes first. Without it the finished workout would miss its last readings.
        if let problem = await save() { throw Unsaved(reason: problem) }
        do {
            let key = try await store.finishRunningWorkout(at: end, keepShort: keepShort)
            record = nil
            endRefused = nil
            return key
        } catch let refusal as WorkoutWriteRefusal {
            switch refusal {
            case .window(.tooLong): endRefused = Self.words(refusal)
            // Once asked, a picked end that the core refuses too is answered in the same place.
            case .window where endRefused != nil: endRefused = Self.words(refusal)
            default: break
            }
            throw refusal
        }
    }

    /// Lets go of it without saving. Nil when that worked.
    func discard() async -> String? {
        guard let store = openStore() else { return GooseStoreError.notInSample.errorDescription }
        _ = await saving?.value
        do {
            try await store.discardRunningWorkout()
            record = nil
            unreadable = false
            problem = nil
            endRefused = nil
            restored = true
            return nil
        } catch {
            return Self.words(error)
        }
    }

    struct Unsaved: LocalizedError {
        let reason: String
        var errorDescription: String? { reason }
    }

    /// Nil when the record is in the store.
    @discardableResult
    private func save() async -> String? {
        let before = saving
        let task = Task { () -> String? in
            _ = await before?.value
            guard let record else { return nil }
            guard let store = openStore() else { return GooseStoreError.notInSample.errorDescription }
            do {
                try await store.saveRunningWorkout(record)
                savedAt = store.sessionClock.commitInstant().timeIntervalSince1970
                problem = nil
                return nil
            } catch {
                let words = Self.words(error)
                problem = "The running workout was not saved. \(words)"
                return words
            }
        }
        saving = task
        return await task.value
    }

    private static func words(_ error: Error) -> String { GooseJournalController.reason(error, otherwise: GooseRecordWords.notTaken) }
}
