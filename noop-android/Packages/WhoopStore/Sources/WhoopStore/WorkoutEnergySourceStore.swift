import Foundation
import GRDB

/// Where a workout's stored `energyKcal` came from. A row without one is an import's own figure, or a manual one from
/// before this was written down.
public enum WorkoutEnergySource: String, Sendable, Equatable {
    /// Goose worked it out from the workout's own heart rate.
    case heartRate
    /// Goose worked it out from the workout's own distance and time.
    case pace
    /// An older build worked it out and did not write down from what: heart rate, or the table of what a sport usually
    /// costs. The rebuild works each of these out again (`EnergyCorrections.workOutStoredEnergyAgain`), and nothing
    /// writes it any more.
    case computed
    /// The wearer typed it. No build works it out again.
    case entered
}

/// A workout's natural key, as `workout` and `workoutEnergySource` share it.
public struct WorkoutKey: Hashable, Sendable {
    public let deviceId: String
    public let startTs: Int
    public let sport: String

    public init(deviceId: String, startTs: Int, sport: String) {
        self.deviceId = deviceId
        self.startTs = startTs
        self.sport = sport
    }
}

extension WhoopStore {

    /// The workouts whose energy an older build may have worked out, newest first, from `startTs` back: those marked
    /// `computed`, and without a mark the manual ones and the detected bouts. Which of the manual ones it really was is not
    /// the store's to say.
    public nonisolated func workoutsWithOldEnergy(from startTs: Int) async throws -> [(key: WorkoutKey, mark: WorkoutEnergySource?)] {
        try await asyncRead { db in
            try Row.fetchAll(db, sql: """
                SELECT w.deviceId, w.startTs, w.sport, e.kind FROM workout w
                LEFT JOIN workoutEnergySource e
                  ON e.deviceId = w.deviceId AND e.startTs = w.startTs AND e.sport = w.sport
                WHERE w.energyKcal > 0 AND w.startTs <= ?
                  AND (e.kind = ? OR (e.kind IS NULL AND (w.source = 'manual' OR w.source LIKE '%-noop')))
                ORDER BY w.startTs DESC, w.deviceId, w.sport
                """, arguments: [startTs, WorkoutEnergySource.computed.rawValue]).map { row in
                let kind: String? = row["kind"]
                return (key: WorkoutKey(deviceId: row["deviceId"], startTs: row["startTs"], sport: row["sport"]),
                        mark: kind.flatMap { WorkoutEnergySource(rawValue: $0) })
            }
        }
    }

    /// The stored workout that a row of a list was read from, with its key and its mark. A list lays a heart rate over its
    /// rows and does not say whose they are. nil when none holds this energy.
    public nonisolated func workoutHoldingEnergy(like row: WorkoutRow) async throws
        -> (key: WorkoutKey, row: WorkoutRow, mark: WorkoutEnergySource?)? {
        try await asyncRead { db in
            guard let owner = try String.fetchOne(db, sql: """
                SELECT deviceId FROM workout WHERE startTs = ? AND sport = ? AND source = ? AND energyKcal = ? LIMIT 1
                """, arguments: [row.startTs, row.sport, row.source, row.energyKcal]) else { return nil }
            let key = WorkoutKey(deviceId: owner, startTs: row.startTs, sport: row.sport)
            guard let held = try Self.workout(db, for: key) else { return nil }
            let kind = try String.fetchOne(db, sql: """
                SELECT kind FROM workoutEnergySource WHERE deviceId = ? AND startTs = ? AND sport = ?
                """, arguments: [owner, row.startTs, row.sport])
            return (key: key, row: held, mark: kind.flatMap { WorkoutEnergySource(rawValue: $0) })
        }
    }

    static func energyMark(_ db: Database, for key: WorkoutKey) throws -> WorkoutEnergySource? {
        try String.fetchOne(db, sql: "SELECT kind FROM workoutEnergySource WHERE deviceId = ? AND startTs = ? AND sport = ?",
                            arguments: [key.deviceId, key.startTs, key.sport]).flatMap { WorkoutEnergySource(rawValue: $0) }
    }

    /// A stored workout and whose its energy is, read together. Nil when it is gone.
    public nonisolated func workoutAndEnergyMark(for key: WorkoutKey) async throws -> (row: WorkoutRow, mark: WorkoutEnergySource?)? {
        try await asyncRead { db in
            try Self.workout(db, for: key).map { (row: $0, mark: try Self.energyMark(db, for: key)) }
        }
    }

    /// Puts a new figure and what it rests on in the place of the one that `read` holds, or takes the figure out when there is
    /// none. Both in one transaction, and only while the workout is as it was read, under the same mark: the new figure is of
    /// that length and that sport, and what the wearer changed in the meantime stays. False when nothing changed.
    public func replaceWorkoutEnergy(for key: WorkoutKey, read: WorkoutRow, marked known: WorkoutEnergySource?,
                                     with new: (kcal: Double, source: WorkoutEnergySource)?) async throws -> Bool {
        try syncWrite { db in
            guard try Self.energyMark(db, for: key) == known, try Self.workout(db, for: key) == read else { return false }
            try db.execute(sql: "UPDATE workout SET energyKcal = ? WHERE deviceId = ? AND startTs = ? AND sport = ?",
                           arguments: [new?.kcal, key.deviceId, key.startTs, key.sport])
            try Self.markWorkoutEnergy(db, new?.source, for: key, at: Int(Date().timeIntervalSince1970))
            return true
        }
    }

    /// Writes down where a workout's energy came from, in place of any earlier entry. nil takes the entry away.
    package static func markWorkoutEnergy(_ db: Database, _ kind: WorkoutEnergySource?, for key: WorkoutKey, at now: Int) throws {
        guard let kind else {
            try db.execute(sql: """
                DELETE FROM workoutEnergySource WHERE deviceId = ? AND startTs = ? AND sport = ?
                """, arguments: [key.deviceId, key.startTs, key.sport])
            return
        }
        try db.execute(sql: """
            INSERT INTO workoutEnergySource (deviceId, startTs, sport, kind, updatedAtTs)
            VALUES (?, ?, ?, ?, ?)
            ON CONFLICT(deviceId, startTs, sport) DO UPDATE SET
                kind = excluded.kind, updatedAtTs = excluded.updatedAtTs
            """, arguments: [key.deviceId, key.startTs, key.sport, kind.rawValue, now])
    }

    /// Records where a workout's energy came from. Replaces any earlier entry for the same row.
    public func setWorkoutEnergySource(_ kind: WorkoutEnergySource, for key: WorkoutKey,
                                       at now: Int = Int(Date().timeIntervalSince1970)) async throws {
        try syncWrite { db in try Self.markWorkoutEnergy(db, kind, for: key, at: now) }
    }

    /// Forgets where a workout's energy came from, for a row that was deleted or re-keyed.
    public func clearWorkoutEnergySource(for key: WorkoutKey) async throws {
        try syncWrite { db in try Self.markWorkoutEnergy(db, nil, for: key, at: 0) }
    }

    /// The recorded sources of one device's workouts starting in `[from, to]`.
    public nonisolated func workoutEnergySources(deviceId: String, from: Int,
                                                 to: Int) async throws -> [WorkoutKey: WorkoutEnergySource] {
        try await asyncRead { db in
            let rows = try Row.fetchAll(db, sql: """
                SELECT startTs, sport, kind FROM workoutEnergySource
                WHERE deviceId = ? AND startTs >= ? AND startTs <= ?
                """, arguments: [deviceId, from, to])
            var out: [WorkoutKey: WorkoutEnergySource] = [:]
            for row in rows {
                guard let kind = WorkoutEnergySource(rawValue: row["kind"]) else { continue }
                out[WorkoutKey(deviceId: deviceId, startTs: row["startTs"], sport: row["sport"])] = kind
            }
            return out
        }
    }
}
