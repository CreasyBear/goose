import Foundation
import GRDB

extension WhoopStore {
    /// Fold the full earlier recording history in one database snapshot, retaining one payload at a time.
    /// No arbitrary history limit may turn a missed older record into a claimed personal best.
    public func reduceWorkoutRecordingPayloads<T: Sendable>(sport: String, before startTs: Int,
        initial: T, combine: @escaping @Sendable (T, String) throws -> T) async throws -> T {
        try await asyncRead { db in
            let cursor = try String.fetchCursor(db, sql: """
                SELECT payloadJSON FROM workoutRecording WHERE sport = ? AND startTs < ?
                """, arguments: [sport, startTs])
            var result = initial
            while let payload = try cursor.next() { result = try combine(result, payload) }
            return result
        }
    }

    /// A completed recording is acknowledged only after its row, evidence and energy provenance commit.
    /// `energySource` is what its energy rests on, nil when it has none.
    public func saveWorkoutRecording(_ row: WorkoutRow, deviceId: String, payloadJSON: String,
                                     energySource: WorkoutEnergySource? = .heartRate) async throws {
        try syncWrite { db in
            try Self.saveWorkoutRecording(db, row, deviceId: deviceId, payloadJSON: payloadJSON, energySource: energySource)
        }
    }

    private static func saveWorkoutRecording(_ db: Database, _ row: WorkoutRow, deviceId: String, payloadJSON: String,
                                             energySource: WorkoutEnergySource?) throws {
        try writeWorkout(row, deviceId: deviceId, in: db)
        try db.execute(sql: """
            INSERT INTO workoutRecording (deviceId, startTs, sport, payloadJSON) VALUES (?, ?, ?, ?)
            ON CONFLICT(deviceId, startTs, sport) DO UPDATE SET payloadJSON = excluded.payloadJSON
            """, arguments: [deviceId, row.startTs, row.sport, payloadJSON])
        if let energySource, (row.energyKcal ?? 0) > 0 {
            try markWorkoutEnergy(db, energySource, for: WorkoutKey(deviceId: deviceId, startTs: row.startTs, sport: row.sport),
                                  at: row.endTs)
        }
    }

    // MARK: - The running workout
    //
    // One at a time, in `coreHostState`, so it is in the same file as everything else and in every backup of it. It is kept
    // as "<start> <payload>": the start says which workout it is without reading the payload.

    private static let runningKey = "workout.running.v1"
    /// The start of the workout that was finished or discarded last. A save that comes late must not bring it back.
    private static let endedKey = "workout.ended.v1"

    public enum RunningWorkoutError: Error, Equatable, Sendable {
        /// Another workout is still running. Saving this one would lose it.
        case anotherRunning(startTs: Int)
        case alreadyEnded
    }

    package static func runningWorkout(_ db: Database) throws -> (startTs: Int, payloadJSON: String)? {
        guard let text = try get(db: db, key: runningKey) else { return nil }
        let parts = text.split(separator: " ", maxSplits: 1)
        return (parts.first.flatMap { Int($0) } ?? 0, parts.count == 2 ? String(parts[1]) : "")
    }

    package static func saveRunningWorkout(_ db: Database, startTs: Int, payloadJSON: String) throws {
        if let running = try runningWorkout(db), running.startTs != startTs {
            throw RunningWorkoutError.anotherRunning(startTs: running.startTs)
        }
        guard try get(db: db, key: endedKey) != "\(startTs)" else { throw RunningWorkoutError.alreadyEnded }
        try set(db: db, key: runningKey, value: "\(startTs) \(payloadJSON)")
    }

    /// Saves the finished workout and lets go of the running one, both or neither. It throws `SameStart` and keeps running
    /// when its key is taken.
    package static func finishRunningWorkout(_ db: Database, _ row: WorkoutRow, deviceId: String, payloadJSON: String,
                                             routePolyline: String?, energySource: WorkoutEnergySource?) throws {
        try refuseTaken(db, row, deviceId: deviceId, replacing: nil)
        try saveWorkoutRecording(db, row, deviceId: deviceId, payloadJSON: payloadJSON, energySource: energySource)
        if let routePolyline {
            try db.execute(sql: "UPDATE workout SET routePolyline = ? WHERE deviceId = ? AND startTs = ? AND sport = ?",
                           arguments: [routePolyline, deviceId, row.startTs, row.sport])
        }
        try endRunningWorkout(db)
    }

    /// Lets go of the running workout without saving it. False when none is running.
    @discardableResult
    package static func endRunningWorkout(_ db: Database) throws -> Bool {
        guard let running = try runningWorkout(db) else { return false }
        try set(db: db, key: endedKey, value: "\(running.startTs)")
        return try delete(db: db, key: runningKey) > 0
    }

    // MARK: - A workout the user typed in or changed

    /// True when `source` belongs to a workout the wearer entered or confirmed (`manual`, `detected-confirmed`,
    /// or `native-training*`). Keep in sync with `WorkoutSource.classify(_:).isWearerLogged`.
    package static func isWearerLoggedWorkoutSource(_ source: String) -> Bool {
        let lower = source.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        return lower == "manual" || lower == "detected-confirmed" || lower.hasPrefix("native-training")
    }

    /// True when `dismissedWorkout` holds a removal marker for `deviceId` covering `[startTs, endTs)` (or exact `startTs`).
    package static func isWorkoutSuppressedByDismissal(
        _ db: Database,
        deviceId: String,
        startTs: Int,
        endTs: Int
    ) throws -> Bool {
        try Bool.fetchOne(
            db,
            sql: """
                SELECT EXISTS (
                    SELECT 1 FROM dismissedWorkout
                    WHERE deviceId = ?
                      AND ((startTs < ? AND ? < endTs) OR startTs = ?)
                )
                """,
            arguments: [deviceId, endTs, startTs, startTs]
        ) ?? false
    }

    package static func workout(_ db: Database, for key: WorkoutKey) throws -> WorkoutRow? {
        try Row.fetchOne(db, sql: "SELECT * FROM workout WHERE deviceId = ? AND startTs = ? AND sport = ?",
                         arguments: [key.deviceId, key.startTs, key.sport]).map {
            WorkoutRow(startTs: $0["startTs"], endTs: $0["endTs"], sport: $0["sport"], source: $0["source"],
                       durationS: $0["durationS"], energyKcal: $0["energyKcal"], avgHr: $0["avgHr"], maxHr: $0["maxHr"],
                       strain: $0["strain"], distanceM: $0["distanceM"], zonesJSON: $0["zonesJSON"], notes: $0["notes"],
                       steps: $0["steps"])
        }
    }

    /// A workout of this sport starts in that second already.
    public struct SameStart: Error, Equatable, Sendable { public let startTs: Int }

    /// THE guard on a workout's key, which is its strap, its start to the second and its sport. A save never takes the place of
    /// another workout: it is refused, and the user moves one of the two. What they logged on another strap counts too, because
    /// a rating goes by start and sport. A copy of the same activity from an import does not. `old` is the workout that is being
    /// changed, and is not in its own way.
    static func refuseTaken(_ db: Database, _ row: WorkoutRow, deviceId: String, replacing old: WorkoutKey?) throws {
        if let old, old == WorkoutKey(deviceId: deviceId, startTs: row.startTs, sport: row.sport) { return }
        let taken = try Row.fetchAll(db, sql: """
            SELECT deviceId FROM workout WHERE startTs = ? AND sport = ?
                AND (deviceId = ? OR LOWER(source) IN ('manual', 'detected-confirmed'))
            """, arguments: [row.startTs, row.sport, deviceId])
            .contains { WorkoutKey(deviceId: $0["deviceId"], startTs: row.startTs, sport: row.sport) != old }
        if taken { throw SameStart(startTs: row.startTs) }
    }

    /// Writes `row`, or throws `SameStart`. When it takes the place of `old` under another start, sport or strap, what was
    /// recorded of that one goes with it (recording, height, where its energy came from, rating), and the old row goes. All
    /// or nothing.
    package static func saveWorkout(_ db: Database, _ row: WorkoutRow, deviceId: String, replacing old: WorkoutKey?) throws {
        try refuseTaken(db, row, deviceId: deviceId, replacing: old)
        let key = WorkoutKey(deviceId: deviceId, startTs: row.startTs, sport: row.sport)
        if let old { try settleRatings(db, startTs: old.startTs) }
        let route: String? = try old.flatMap { key in
            try String.fetchOne(db, sql: "SELECT routePolyline FROM workout WHERE deviceId = ? AND startTs = ? AND sport = ?",
                                arguments: [key.deviceId, key.startTs, key.sport])
        }
        try writeWorkout(row, deviceId: deviceId, in: db)
        guard let old, old != key else { return }
        try db.execute(sql: "UPDATE workout SET routePolyline = ? WHERE deviceId = ? AND startTs = ? AND sport = ?",
                       arguments: [route, deviceId, row.startTs, row.sport])
        try copyWorkoutRecording(db, from: old, to: key)
        for table in ["workoutElevation", "workoutEnergySource"] {
            try db.execute(sql: """
                UPDATE OR REPLACE \(table) SET deviceId = ?, startTs = ?, sport = ? WHERE deviceId = ? AND startTs = ? AND sport = ?
                """, arguments: [deviceId, row.startTs, row.sport, old.deviceId, old.startTs, old.sport])
        }
        try db.execute(sql: "DELETE FROM workout WHERE deviceId = ? AND startTs = ? AND sport = ?",
                       arguments: [old.deviceId, old.startTs, old.sport])
        if old.startTs != row.startTs || old.sport != row.sport { try moveRating(db, from: old, to: key) }
    }

    // MARK: - Deleting a workout, and what a tap on one can change

    /// All that the store has of a workout: its row, what was recorded and worked out beside it, and what the user said of it.
    package static func undoRows(of key: WorkoutKey) -> [UndoRows] {
        ["workout", "workoutRecording", "workoutElevation", "workoutEnergySource", "workoutHeartRateFill"].map {
            UndoRows($0, where: "deviceId = ? AND startTs = ? AND sport = ?", [key.deviceId, key.startTs, key.sport])
        } + [UndoRows("trainingSessionRating", where: "workoutStartTs = ?", [key.startTs]),
             UndoRows("activitySuggestionAnswer", where: "workoutStartTs = ? AND workoutSport = ?", [key.startTs, key.sport]),
             UndoRows("dismissedWorkout", where: "deviceId = ? AND startTs = ?", [key.deviceId, key.startTs])]
    }

    /// Deletes one workout with all that is of it alone. False when it is not there. The rating is of an activity, which is its start
    /// and its sport, so it stays while another source has the same one. A bout that an old build detected leaves a mark, or its hours
    /// would be offered as a workout again.
    @discardableResult
    package static func deleteWorkout(_ db: Database, _ key: WorkoutKey, _ tap: UndoTap?) throws -> Bool {
        guard let row = try workout(db, for: key) else { return false }
        return try UndoCopies.change(db, tap, undoRows(of: key)) {
            if !Self.isWearerLoggedWorkoutSource(row.source) {
                try db.execute(sql: "INSERT OR IGNORE INTO dismissedWorkout (deviceId, startTs, endTs) VALUES (?, ?, ?)",
                               arguments: [key.deviceId, row.startTs, row.endTs])
            }
            if try Bool.fetchOne(db, sql: "SELECT EXISTS (SELECT 1 FROM workout WHERE startTs = ? AND sport = ? AND deviceId <> ?)",
                                 arguments: [key.startTs, key.sport, key.deviceId]) == false { try rate(db, key, nil, at: 0) }
            for table in ["workoutRecording", "workoutElevation", "workoutEnergySource", "workoutHeartRateFill", "workout"] {
                try db.execute(sql: "DELETE FROM \(table) WHERE deviceId = ? AND startTs = ? AND sport = ?",
                               arguments: [key.deviceId, key.startTs, key.sport])
            }
            return true
        }
    }

    /// Source-scoped evidence; a natural-key collision in an import is not this recording.
    public func workoutRecording(for key: WorkoutKey) async throws -> String? {
        try await asyncRead { db in try Self.workoutRecording(db, for: key) }
    }

    package static func workoutRecording(_ db: Database, for key: WorkoutKey) throws -> String? {
        try String.fetchOne(db, sql: "SELECT payloadJSON FROM workoutRecording WHERE deviceId = ? AND startTs = ? AND sport = ?",
                            arguments: [key.deviceId, key.startTs, key.sport])
    }

    /// Carry immutable original evidence when a correction changes the lookup key.
    public func copyWorkoutRecording(from old: WorkoutKey, to new: WorkoutKey) async throws {
        try syncWrite { db in try Self.copyWorkoutRecording(db, from: old, to: new) }
    }

    private static func copyWorkoutRecording(_ db: Database, from old: WorkoutKey, to new: WorkoutKey) throws {
        try db.execute(sql: """
            INSERT INTO workoutRecording (deviceId, startTs, sport, payloadJSON)
            SELECT ?, ?, ?, payloadJSON FROM workoutRecording
            WHERE deviceId = ? AND startTs = ? AND sport = ?
            ON CONFLICT(deviceId, startTs, sport) DO UPDATE SET payloadJSON = excluded.payloadJSON
            """, arguments: [new.deviceId, new.startTs, new.sport, old.deviceId, old.startTs, old.sport])
    }
}
