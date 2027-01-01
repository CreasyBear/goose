import Foundation
import GRDB

/// One deliberate whole-session effort rating. Workout and rating timestamps stay separate so the
/// app can report whether the preferred delayed sRPE protocol was followed without invalidating a
/// useful immediate or late answer.
public struct TrainingSessionRating: Equatable, Codable, Sendable {
    public static let manualSource = "manual-session-rpe"
    /// How hard a session was. Nothing outside it is stored.
    public static let range = 1.0...10.0

    /// The id of the user's own rating of the workout of that sport that starts then. Older builds left the sport out of it,
    /// so nothing is found by its id (`ofWorkout`).
    public static func manualId(startTs: Int, sport: String) -> String { "session-rpe-\(startTs)-\(sport)" }

    /// THE rule for which rating is a workout's, as SQL with the start and the sport as its arguments. An activity of the
    /// wearer is its start and its sport (`WhoopStore.refuseTaken`), so the strap does not count. A rating with another sport
    /// than any workout at that start, or with none, is from an older build: it is of the only workout that starts then, and
    /// of none when there are more (`WhoopStore.settleRatings`).
    static let ofWorkout = """
        (workoutStartTs = ? AND (sport = ? OR (
            NOT EXISTS (SELECT 1 FROM workout w WHERE w.startTs = trainingSessionRating.workoutStartTs
                                                  AND w.sport = trainingSessionRating.sport)
            AND (SELECT COUNT(DISTINCT w.sport) FROM workout w WHERE w.startTs = trainingSessionRating.workoutStartTs) <= 1)))
        """

    public struct OutOfRange: Error, Equatable, Sendable { public let rpe: Double }

    public var id: String
    public var sessionId: String?
    public var workoutStartTs: Int
    public var ratedAtTs: Int?
    public var rpe: Double
    public var sport: String?
    public var source: String

    public init(id: String, sessionId: String?, workoutStartTs: Int, ratedAtTs: Int?,
                rpe: Double, sport: String?, source: String) {
        self.id = id
        self.sessionId = sessionId
        self.workoutStartTs = workoutStartTs
        self.ratedAtTs = ratedAtTs
        self.rpe = rpe
        self.sport = sport
        self.source = source
    }

    fileprivate static func decode(_ row: Row) -> TrainingSessionRating {
        TrainingSessionRating(id: row["id"], sessionId: row["sessionId"],
                              workoutStartTs: row["workoutStartTs"], ratedAtTs: row["ratedAtTs"],
                              rpe: row["rpe"], sport: row["sport"], source: row["source"])
    }
}

extension WhoopStore {
    /// Throws `TrainingSessionRating.OutOfRange` for a rating that cannot be one.
    public func upsertTrainingSessionRating(_ rating: TrainingSessionRating) async throws {
        try syncWrite { try Self.upsertTrainingSessionRating(rating, in: $0) }
    }

    /// A deliberate edit replaces this source's other ratings of the same canonical session atomically.
    /// An unrelated canonical session sharing the timestamp is never overwritten by its legacy id.
    public func replaceTrainingSessionRating(_ rating: TrainingSessionRating) async throws -> Bool {
        try syncWrite { db in
            try Self.replaceTrainingSessionRating(rating, in: db)
        }
    }

    /// The same inside the transaction that saves the workout.
    package static func replaceTrainingSessionRating(_ rating: TrainingSessionRating, in db: Database) throws -> Bool {
        if let previous = try Row.fetchOne(db, sql: "SELECT source, sessionId FROM trainingSessionRating WHERE id = ?", arguments: [rating.id]) {
            let source: String = previous["source"]
            let session: String? = previous["sessionId"]
            guard source == rating.source, session == nil || session == rating.sessionId else { return false }
        }
        try deleteTrainingSessionRatings(sessionId: rating.sessionId, startTs: rating.workoutStartTs,
                                         source: rating.source, in: db)
        try upsertTrainingSessionRating(rating, in: db)
        return true
    }

    /// Removes only the named source's rating and its canonical aliases; the workout is untouched.
    public func deleteTrainingSessionRatings(sessionId: String?, startTs: Int, source: String) async throws -> Bool {
        try syncWrite { db in
            try Self.deleteTrainingSessionRatings(sessionId: sessionId, startTs: startTs, source: source, in: db)
            return db.changesCount > 0
        }
    }

    package static func deleteTrainingSessionRatings(sessionId: String?, startTs: Int, source: String, in db: Database) throws {
        if let sessionId {
            try db.execute(sql: """
                DELETE FROM trainingSessionRating WHERE source = ? AND
                  (sessionId = ? OR (sessionId IS NULL AND workoutStartTs = ?))
                """, arguments: [source, sessionId, startTs])
        } else {
            try db.execute(sql: "DELETE FROM trainingSessionRating WHERE source = ? AND sessionId IS NULL AND workoutStartTs = ?",
                           arguments: [source, startTs])
        }
    }

    // MARK: - The wearer's own rating of a workout

    /// Rates a stored workout, in place of its rating before. Nil takes the rating away.
    package static func rate(_ db: Database, _ key: WorkoutKey, _ rpe: Double?, at now: Int) throws {
        try db.execute(sql: "DELETE FROM trainingSessionRating WHERE source = ? AND \(TrainingSessionRating.ofWorkout)",
                       arguments: [TrainingSessionRating.manualSource, key.startTs, key.sport])
        guard let rpe else { return }
        try upsertTrainingSessionRating(TrainingSessionRating(
            id: TrainingSessionRating.manualId(startTs: key.startTs, sport: key.sport), sessionId: nil,
            workoutStartTs: key.startTs, ratedAtTs: now, rpe: rpe, sport: key.sport,
            source: TrainingSessionRating.manualSource), in: db)
    }

    /// The latest one, when an older build left more. Without a sport it is that of any workout that starts then.
    public func manualRating(startTs: Int, sport: String?) async throws -> TrainingSessionRating? {
        try syncRead { db in
            var arguments: StatementArguments = [TrainingSessionRating.manualSource, startTs]
            if let sport { arguments += [sport] }
            return try Row.fetchOne(db, sql: """
                SELECT * FROM trainingSessionRating
                WHERE source = ? AND \(sport == nil ? "workoutStartTs = ?" : TrainingSessionRating.ofWorkout)
                ORDER BY COALESCE(ratedAtTs, workoutStartTs) DESC, id DESC LIMIT 1
                """, arguments: arguments).map(TrainingSessionRating.decode)
        }
    }

    /// The rating of a workout that has a new start or sport goes with it. Called when the old row is gone.
    static func moveRating(_ db: Database, from old: WorkoutKey, to new: WorkoutKey) throws {
        try db.execute(sql: """
            UPDATE OR REPLACE trainingSessionRating SET id = ?, workoutStartTs = ?, sport = ?
            WHERE source = ? AND workoutStartTs = ? AND sport = ?
            """, arguments: [TrainingSessionRating.manualId(startTs: new.startTs, sport: new.sport), new.startTs, new.sport,
                             TrainingSessionRating.manualSource, old.startTs, old.sport])
    }

    /// Before a second workout is stored at a start, the only one there gives its sport to a rating that has none or an old
    /// one. After that nobody could tell whose it is.
    static func settleRatings(_ db: Database, startTs: Int) throws {
        try db.execute(sql: """
            UPDATE trainingSessionRating SET sport = (SELECT w.sport FROM workout w WHERE w.startTs = ? LIMIT 1)
            WHERE workoutStartTs = ? AND NOT EXISTS (SELECT 1 FROM workout w WHERE w.startTs = trainingSessionRating.workoutStartTs
                                                                               AND w.sport = trainingSessionRating.sport)
              AND (SELECT COUNT(DISTINCT w.sport) FROM workout w WHERE w.startTs = trainingSessionRating.workoutStartTs) = 1
            """, arguments: [startTs, startTs])
    }

    private static func upsertTrainingSessionRating(_ rating: TrainingSessionRating, in db: Database) throws {
        guard TrainingSessionRating.range.contains(rating.rpe) else { throw TrainingSessionRating.OutOfRange(rpe: rating.rpe) }
        try db.execute(sql: """
            INSERT INTO trainingSessionRating
              (id, sessionId, workoutStartTs, ratedAtTs, rpe, sport, source)
            VALUES (?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(id) DO UPDATE SET sessionId=excluded.sessionId,
              workoutStartTs=excluded.workoutStartTs, ratedAtTs=excluded.ratedAtTs,
              rpe=excluded.rpe, sport=excluded.sport, source=excluded.source
            """, arguments: [rating.id, rating.sessionId, rating.workoutStartTs, rating.ratedAtTs,
                               rating.rpe, rating.sport, rating.source])
    }

    public func trainingSessionRatings(from: Int, to: Int) async throws -> [TrainingSessionRating] {
        try syncRead { db in
            try Row.fetchAll(db, sql: """
                SELECT * FROM trainingSessionRating
                WHERE workoutStartTs >= ? AND workoutStartTs <= ?
                ORDER BY workoutStartTs, COALESCE(ratedAtTs, workoutStartTs), id
                """, arguments: [from, to]).map(TrainingSessionRating.decode)
        }
    }

    @discardableResult
    public func deleteTrainingSessionRating(id: String) async throws -> Bool {
        try syncWrite { db in
            try db.execute(sql: "DELETE FROM trainingSessionRating WHERE id = ?", arguments: [id])
            return db.changesCount > 0
        }
    }
}
