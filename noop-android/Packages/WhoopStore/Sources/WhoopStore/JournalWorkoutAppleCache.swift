import Foundation
import GRDB

// MARK: - v8 cache: journal entries, workouts, and Apple-Health daily aggregates
// Mirrors the MetricsCache pattern: Codable structs, idempotent ON CONFLICT upserts keyed by
// natural key, and range-read accessors. All write/read GRDB work runs via the actor's
// syncWrite/syncRead helpers (off the main thread).

/// One journal answer. Natural key (deviceId, day, question).
public struct JournalEntry: Equatable, Codable, Sendable {
    public let day: String          // YYYY-MM-DD
    public let question: String
    public let answeredYes: Bool
    public let notes: String?
    /// Optional numeric reading for a numeric journal item (e.g. caffeine mg, alcohol units).
    /// nil for a plain yes/no answer and for every imported WHOOP row (#322). A numeric log writes
    /// answeredYes=true AND numericValue=v, so the BehaviorInsights with/without split is unchanged.
    public let numericValue: Double?
    public init(day: String, question: String, answeredYes: Bool, notes: String?,
                numericValue: Double? = nil) {
        self.day = day; self.question = question
        self.answeredYes = answeredYes; self.notes = notes
        self.numericValue = numericValue
    }

    /// This answer, given for a day that has `old` for the question already. What the user wrote or counted before is never replaced
    /// without a word: the words of both stay, and so does the number. `isWhole` is false when the number that is there stands against
    /// this answer, another number or a "no", and stays. The caller then says so.
    ///
    /// The same answer given twice is one answer. Only the number's own control, which shows the one it changes, `replacesNumber`.
    func joined(to old: JournalEntry, replacesNumber: Bool) -> (entry: JournalEntry, isWhole: Bool) {
        let counted = replacesNumber ? nil : old.numericValue
        let isWhole = counted == nil || (answeredYes == old.answeredYes && (numericValue ?? counted) == counted)
        return (JournalEntry(day: day, question: question, answeredYes: isWhole ? answeredYes : old.answeredYes,
                             notes: Self.words(old.notes, and: notes), numericValue: counted ?? numericValue), isWhole)
    }

    /// Both, each on its own line. Words that are there already are not written again.
    static func words(_ old: String?, and new: String?) -> String? {
        let added = new?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        guard let old, !old.allSatisfy(\.isWhitespace) else { return added.isEmpty ? old : new }
        return added.isEmpty || "\n\(old)\n".contains("\n\(added)\n") ? old : "\(old)\n\(added)"
    }
}

/// One workout. Natural key (deviceId, startTs, sport). All metric columns nullable.
/// `zonesJSON` is verbatim JSON of HR-zone percentages, stored as a string so the cache stays
/// schema-agnostic about the zone shape.
public struct WorkoutRow: Equatable, Codable, Sendable {
    public let startTs: Int          // unix seconds
    public let endTs: Int            // unix seconds
    public let sport: String
    public let source: String
    public let durationS: Double?
    public let energyKcal: Double?
    public let avgHr: Int?
    public let maxHr: Int?
    public let strain: Double?
    public let distanceM: Double?
    public let zonesJSON: String?
    public let notes: String?
    public let steps: Int?               // #1058: per-session steps (activity-file foot sports); nil otherwise
    /// NO DEFAULTS HERE, deliberately (#1444). Swift rebuilds a row field by field, so a defaulted
    /// parameter lets an existing call site keep compiling while it silently starts writing nothing.
    /// That is exactly how `steps` was dropped at six sites — two of which persisted the loss — with
    /// nothing in the read path able to tell "never had steps" from "had steps, then lost them".
    /// Requiring every field makes each call site state its intent and turns the next added column into
    /// a compile error instead of silent data loss. Keep it that way: add a field WITHOUT a default and
    /// fix the call sites the compiler points at. (Kotlin needs no equivalent rule because `copy()`
    /// carries unmentioned fields — but note that only protects a rebuild whose receiver IS the stored
    /// row, which is why the Android edit sheet lost `steps` anyway.)
    public init(startTs: Int, endTs: Int, sport: String, source: String, durationS: Double?,
                energyKcal: Double?, avgHr: Int?, maxHr: Int?, strain: Double?, distanceM: Double?,
                zonesJSON: String?, notes: String?, steps: Int?) {
        self.startTs = startTs; self.endTs = endTs; self.sport = sport; self.source = source
        self.durationS = durationS; self.energyKcal = energyKcal; self.avgHr = avgHr
        self.maxHr = maxHr; self.strain = strain; self.distanceM = distanceM
        self.zonesJSON = zonesJSON; self.notes = notes; self.steps = steps
    }
}

/// One Apple-Health daily-aggregate row. Natural key (deviceId, day). All metric columns nullable.
public struct AppleDaily: Equatable, Codable, Sendable {
    public let day: String           // YYYY-MM-DD
    public let steps: Int?
    public let activeKcal: Double?
    public let basalKcal: Double?
    public let vo2max: Double?
    public let avgHr: Int?
    public let maxHr: Int?
    public let walkingHr: Int?
    public let weightKg: Double?
    public init(day: String, steps: Int?, activeKcal: Double?, basalKcal: Double?, vo2max: Double?,
                avgHr: Int?, maxHr: Int?, walkingHr: Int?, weightKg: Double?) {
        self.day = day; self.steps = steps; self.activeKcal = activeKcal; self.basalKcal = basalKcal
        self.vo2max = vo2max; self.avgHr = avgHr; self.maxHr = maxHr
        self.walkingHr = walkingHr; self.weightKg = weightKg
    }
}

extension WhoopStore {

    // MARK: - Upserts (idempotent by natural key; latest value wins on conflict)

    /// Stores the answers that the user gave, joined to what each day has for the question already (`JournalEntry.joined`). It is the
    /// only way an answer is written, on both phones. Returns the answers that stand as they were, because the day has a number that
    /// the new one does not agree with: the caller says which. All of it is one write, and a second time changes nothing.
    @discardableResult
    public func upsertJournal(_ rows: [JournalEntry], deviceId: String, replacesNumber: Bool = false) async throws -> [JournalEntry] {
        try syncWrite { db in
            try Self.writeJournal(db, rows.map { ($0, nil) }, deviceId: deviceId, replacesNumber: replacesNumber)
        }
    }

    private static func writeJournal(_ db: Database, _ rows: [(entry: JournalEntry, impactDay: String?)], deviceId: String,
                                     replacesNumber: Bool = false) throws -> [JournalEntry] {
        try rows.compactMap { given, impactDay in
            let there = try Row.fetchOne(db, sql: """
                SELECT answeredYes, notes, numericValue FROM journal WHERE deviceId = ? AND day = ? AND question = ?
                """, arguments: [deviceId, given.day, given.question])
                .map { JournalEntry(day: given.day, question: given.question, answeredYes: ($0["answeredYes"] as Int) != 0,
                                    notes: $0["notes"], numericValue: $0["numericValue"]) }
            let (row, isWhole) = there.map { given.joined(to: $0, replacesNumber: replacesNumber) } ?? (given, true)
            // An update and no REPLACE: a capture finds its own answer again by the row's number (`CoreCapture.insertJournal`).
            // Joined answers with different behaviour dates cannot support a dated comparison.
            try db.execute(sql: """
                INSERT INTO journal (deviceId, day, question, answeredYes, notes, numericValue, impactDay)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(deviceId, day, question) DO UPDATE SET
                    answeredYes = excluded.answeredYes, notes = excluded.notes, numericValue = excluded.numericValue,
                    impactDay = CASE WHEN journal.impactDay = excluded.impactDay THEN excluded.impactDay END
                """, arguments: [deviceId, row.day, row.question, row.answeredYes ? 1 : 0, row.notes, row.numericValue, impactDay])
            return isWhole ? nil : row
        }
    }

    public func insertDefaultIfAbsent(deviceId: String, day: String, question: String, answeredYes: Bool,
                                      importedSources: [String] = [], aliases: [String: String] = [:]) async throws -> Bool {
        try syncWrite { db in
            let sources = importedSources + [deviceId]
            let placeholders = sources.map { _ in "?" }.joined(separator: ",")
            let existing = try String.fetchAll(db, sql: """
                SELECT question FROM journal WHERE day = ? AND deviceId IN (\(placeholders))
                """, arguments: StatementArguments([day] + sources))
            func identity(_ wording: String) -> String {
                let key = JournalEntry.normalizedQuestion(wording)
                return aliases[key].map(JournalEntry.normalizedQuestion) ?? key
            }
            let target = identity(question)
            guard !existing.contains(where: { identity($0) == target }) else { return false }
            try db.execute(sql: """
                INSERT INTO journal (deviceId, day, question, answeredYes)
                VALUES (?, ?, ?, ?) ON CONFLICT(deviceId, day, question) DO NOTHING
                """, arguments: [deviceId, day, question, answeredYes])
            return db.changesCount == 1
        }
    }

    /// Delete one journal answer by natural key (the native logging card's "clear"). Source-scoped
    /// by deviceId, so clearing a native ("noop-journal") answer never removes an identical imported
    /// row. The tap that can be undone, nil when there was no such answer.
    @discardableResult
    public func deleteJournal(deviceId: String, day: String, question: String, nowMs: Int64 = UndoTap.nowMs) async throws -> UndoTap? {
        let tap = UndoTap(.answer, .deleted, name: question, day: day, nowMs: nowMs)
        return try syncWrite { db in
            let one: StatementArguments = [deviceId, day, question]
            return try UndoCopies.change(db, tap, [UndoRows("journal", where: "deviceId = ? AND day = ? AND question = ?", one)]) {
                try db.execute(sql: "DELETE FROM journal WHERE deviceId = ? AND day = ? AND question = ?", arguments: one)
                return db.changesCount > 0 ? tap : nil
            }
        }
    }

    /// Atomically replace a device's journal within a day range (#136): clear [from, to] then upsert
    /// `rows`, all in ONE transaction, so the wake-day keying fix leaves no pre-fix onset-keyed duplicates
    /// AND a crash mid-import can't leave the range deleted-but-not-repopulated. Bounded to [from, to] —
    /// journal outside the imported range is never touched. deviceId-scoped (native log untouched). Two rows of one import for the
    /// same day and question are joined, as any two answers are.
    public func replaceJournalRange(_ rows: [JournalEntry], deviceId: String,
                                    from: String, to: String) async throws {
        try await replaceImportedJournalRange(rows.map { ($0, nil) }, deviceId: deviceId, from: from, to: to)
    }

    /// The WHOOP mapper knows how each original key was obtained. Persist its comparison date in the same transaction.
    package func replaceImportedJournalRange(_ rows: [(entry: JournalEntry, impactDay: String?)], deviceId: String,
                                             from: String, to: String) async throws {
        try syncWrite { db in
            try db.execute(sql: """
                DELETE FROM journal WHERE deviceId = ? AND day >= ? AND day <= ?
                """, arguments: [deviceId, from, to])
            _ = try Self.writeJournal(db, rows, deviceId: deviceId)
        }
    }

    /// Upsert workouts. Natural key (deviceId, startTs, sport). Returns rows changed. For whoever brings a workout. What
    /// is worked out about a stored one goes through `keepWorkedOut`.
    ///
    /// DATA-012: Non-wearer-logged incoming rows (`!isWearerLoggedWorkoutSource`) honour `dismissedWorkout` removal
    /// markers on replay and never overwrite an existing wearer-logged workout (`manual`, `detected-confirmed`,
    /// `native-training*`) or its notes/children on `(deviceId, startTs, sport)` collisions.
    @discardableResult
    public func upsertWorkouts(_ rows: [WorkoutRow], deviceId: String) async throws -> Int {
        try syncWrite { db in
            var n = 0
            for r in rows {
                if !Self.isWearerLoggedWorkoutSource(r.source) {
                    if try Self.isWorkoutSuppressedByDismissal(db, deviceId: deviceId, startTs: r.startTs, endTs: r.endTs) {
                        continue
                    }
                    let key = WorkoutKey(deviceId: deviceId, startTs: r.startTs, sport: r.sport)
                    if let existing = try Self.workout(db, for: key) {
                        if Self.isWearerLoggedWorkoutSource(existing.source) || existing == r {
                            continue
                        }
                    }
                }
                try Self.writeWorkout(r, deviceId: deviceId, in: db)
                n += db.changesCount
            }
            return n
        }
    }

    /// Heart rate, strain and energy that a scoring pass worked out for a stored workout.
    public struct WorkedOutWorkout: Equatable, Sendable {
        /// The workout as the pass read it.
        public let read: WorkoutRow
        public let energyKcal: Double?
        /// What the energy rests on, when this is a new one.
        public let energySource: WorkoutEnergySource?
        public let avgHr, maxHr: Int?
        public let strain: Double?
        /// The heart rate covers too little of it for the zones that are stored.
        public let withoutZones: Bool

        public init(read: WorkoutRow, energyKcal: Double?, energySource: WorkoutEnergySource?, avgHr: Int?, maxHr: Int?,
                    strain: Double?, withoutZones: Bool = false) {
            self.read = read; self.energyKcal = energyKcal; self.energySource = energySource
            self.avgHr = avgHr; self.maxHr = maxHr; self.strain = strain; self.withoutZones = withoutZones
        }
    }

    /// Writes these figures, and nothing else of the row, on each workout that is still as the pass read it, and returns
    /// those that were written. A workout that the user changed, moved or deleted since stays as they left it: the figures
    /// are of the old one, and the next pass reads it anew. A figure and what it rests on go in together.
    public func keepWorkedOut(_ workouts: [WorkedOutWorkout], deviceId: String) async throws -> [WorkedOutWorkout] {
        try syncWrite { db in
            try workouts.filter { workout in
                let key = WorkoutKey(deviceId: deviceId, startTs: workout.read.startTs, sport: workout.read.sport)
                guard try Self.workout(db, for: key) == workout.read else { return false }
                // The wearer can have confirmed the same figure as theirs since.
                if workout.energyKcal != workout.read.energyKcal, try Self.energyMark(db, for: key) == .entered { return false }
                try db.execute(sql: """
                    UPDATE workout SET energyKcal = ?, avgHr = ?, maxHr = ?, strain = ?,
                        zonesJSON = CASE WHEN ? THEN NULL ELSE zonesJSON END
                    WHERE deviceId = ? AND startTs = ? AND sport = ?
                    """, arguments: [workout.energyKcal, workout.avgHr, workout.maxHr, workout.strain, workout.withoutZones,
                                     deviceId, key.startTs, key.sport])
                if workout.energySource != nil || workout.energyKcal == nil {
                    try Self.markWorkoutEnergy(db, workout.energySource, for: key, at: Int(Date().timeIntervalSince1970))
                }
                return true
            }
        }
    }

    /// Shared by normal upserts and the atomic recorded-workout transaction.
    static func writeWorkout(_ r: WorkoutRow, deviceId: String, in db: Database) throws {
        try settleRatings(db, startTs: r.startTs)
        // A replacement at the same natural key ends the old confirmation's ownership,
        // including a new row with the same source label. Keep the answer as history.
        try db.execute(sql: """
            UPDATE activitySuggestionAnswer SET workoutDeviceId = NULL
            WHERE workoutDeviceId = ? AND workoutStartTs = ? AND workoutSport = ?
            """, arguments: [deviceId, r.startTs, r.sport])
        try db.execute(sql: """
                    INSERT INTO workout
                        (deviceId, startTs, endTs, sport, source, durationS, energyKcal,
                         avgHr, maxHr, strain, distanceM, zonesJSON, notes, steps)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT(deviceId, startTs, sport) DO UPDATE SET
                        endTs = excluded.endTs,
                        source = excluded.source,
                        durationS = excluded.durationS,
                        energyKcal = excluded.energyKcal,
                        avgHr = excluded.avgHr,
                        maxHr = excluded.maxHr,
                        strain = excluded.strain,
                        distanceM = excluded.distanceM,
                        zonesJSON = excluded.zonesJSON,
                        notes = excluded.notes,
                        steps = excluded.steps
                    """, arguments: [deviceId, r.startTs, r.endTs, r.sport, r.source, r.durationS,
                                     r.energyKcal, r.avgHr, r.maxHr, r.strain, r.distanceM,
                                     r.zonesJSON, r.notes, r.steps])
    }

    /// Upsert Apple-Health daily aggregates. Natural key (deviceId, day). Returns rows changed.
    @discardableResult
    public func upsertAppleDaily(_ rows: [AppleDaily], deviceId: String) async throws -> Int {
        try syncWrite { db in
            var n = 0
            for r in rows {
                try db.execute(sql: """
                    INSERT INTO appleDaily
                        (deviceId, day, steps, activeKcal, basalKcal, vo2max,
                         avgHr, maxHr, walkingHr, weightKg)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT(deviceId, day) DO UPDATE SET
                        steps = excluded.steps,
                        activeKcal = excluded.activeKcal,
                        basalKcal = excluded.basalKcal,
                        vo2max = excluded.vo2max,
                        avgHr = excluded.avgHr,
                        maxHr = excluded.maxHr,
                        walkingHr = excluded.walkingHr,
                        weightKg = excluded.weightKg
                    """, arguments: [deviceId, r.day, r.steps, r.activeKcal, r.basalKcal, r.vo2max,
                                     r.avgHr, r.maxHr, r.walkingHr, r.weightKg])
                n += db.changesCount
            }
            return n
        }
    }

    // MARK: - Reads

    /// Journal entries for days in [from, to] (lexicographic YYYY-MM-DD compare),
    /// oldest day first, then by question.
    public nonisolated func journalEntries(deviceId: String, from: String, to: String) async throws -> [JournalEntry] {
        try await asyncRead { db in try Self.journalEntries(in: db, deviceId: deviceId, from: from, to: to) }
    }

    package nonisolated func importedImpactEntries(deviceId: String, from: String, to: String) async throws -> [JournalEntry] {
        try await asyncRead { db in
            try Self.journalEntries(in: db, deviceId: deviceId, from: from, to: to, forImpact: true)
        }
    }

    package static func journalEntries(in db: Database, deviceId: String, from: String, to: String,
                                       forImpact: Bool = false) throws -> [JournalEntry] {
        // Bound both dates so a wake after the selected day cannot enter an earlier comparison.
        let sql = forImpact ? """
            SELECT impactDay AS day, question, answeredYes, notes, numericValue FROM journal
            WHERE deviceId = ?1 AND journal.day BETWEEN ?2 AND ?3 AND impactDay BETWEEN ?2 AND ?3
            ORDER BY journal.day ASC, question ASC
            """ : """
            SELECT day, question, answeredYes, notes, numericValue FROM journal
            WHERE deviceId = ? AND day >= ? AND day <= ?
            ORDER BY day ASC, question ASC
            """
        return try Row.fetchAll(db, sql: sql, arguments: [deviceId, from, to])
            .map {
                JournalEntry(day: $0["day"], question: $0["question"],
                             answeredYes: ($0["answeredYes"] as Int) != 0,
                             notes: $0["notes"],
                             numericValue: $0["numericValue"])
            }
    }

    /// How many answers each distinct question holds, across the given sources.
    ///
    /// For the duplicate review, which needs the weight behind each wording ("412 answers" vs "87") to
    /// propose the survivor. Counted in SQL rather than by reading every row into memory: a multi-year
    /// import is tens of thousands of rows and the caller only wants a tally per question.
    public nonisolated func journalQuestionCounts(deviceIds: [String]) async throws -> [String: Int] {
        guard !deviceIds.isEmpty else { return [:] }
        let placeholders = Array(repeating: "?", count: deviceIds.count).joined(separator: ",")
        return try await asyncRead { db in
            var out: [String: Int] = [:]
            let rows = try Row.fetchAll(db, sql: """
                SELECT question, COUNT(*) AS n FROM journal
                WHERE deviceId IN (\(placeholders))
                GROUP BY question
                """, arguments: StatementArguments(deviceIds))
            // Summed across sources on the Swift side: the same question can be banked under the
            // active strap id AND the canonical one.
            for row in rows { out[row["question"], default: 0] += row["n"] as Int }
            return out
        }
    }

    /// Workouts overlapping [from, to] (by startTs), oldest first.
    public nonisolated func workouts(deviceId: String, from: Int, to: Int,
                                     limit: Int, offset: Int = 0) async throws -> [WorkoutRow] {
        try await asyncRead { db in
            try Row.fetchAll(db, sql: """
                SELECT startTs, endTs, sport, source, durationS, energyKcal, avgHr, maxHr,
                       strain, distanceM, zonesJSON, notes, steps FROM workout
                WHERE deviceId = ? AND startTs >= ? AND startTs <= ?
                ORDER BY startTs ASC LIMIT ? OFFSET ?
                """, arguments: [deviceId, from, to, max(1, limit), max(0, offset)])
                .map {
                    WorkoutRow(startTs: $0["startTs"], endTs: $0["endTs"], sport: $0["sport"],
                               source: $0["source"], durationS: $0["durationS"],
                               energyKcal: $0["energyKcal"], avgHr: $0["avgHr"], maxHr: $0["maxHr"],
                               strain: $0["strain"], distanceM: $0["distanceM"],
                               zonesJSON: $0["zonesJSON"], notes: $0["notes"], steps: $0["steps"])
                }
        }
    }

    /// #1058: sum per-session `steps` over one source's workouts whose startTs is in [from, to). Used to
    /// recompute an activity-file day's step total from ALL its sessions, so a second file on the same day
    /// adds rather than clobbers — and re-importing a file is idempotent (its row's steps are replaced,
    /// not re-added, by `upsertWorkouts`). Returns 0 when no session in the range carried steps.
    public nonisolated func sumWorkoutSteps(deviceId: String, from: Int, to: Int) async throws -> Int {
        try await asyncRead { db in
            try Int.fetchOne(db, sql: """
                SELECT COALESCE(SUM(steps), 0) FROM workout
                WHERE deviceId = ? AND steps IS NOT NULL AND startTs >= ? AND startTs < ?
                """, arguments: [deviceId, from, to]) ?? 0
        }
    }

    /// Apple-Health daily aggregates for days in [from, to] (lexicographic compare), oldest first.
    public nonisolated func appleDaily(deviceId: String, from: String, to: String) async throws -> [AppleDaily] {
        try await asyncRead { db in
            try Row.fetchAll(db, sql: """
                SELECT day, steps, activeKcal, basalKcal, vo2max, avgHr, maxHr, walkingHr, weightKg
                FROM appleDaily
                WHERE deviceId = ? AND day >= ? AND day <= ?
                ORDER BY day ASC
                """, arguments: [deviceId, from, to])
                .map {
                    AppleDaily(day: $0["day"], steps: $0["steps"], activeKcal: $0["activeKcal"],
                               basalKcal: $0["basalKcal"], vo2max: $0["vo2max"], avgHr: $0["avgHr"],
                               maxHr: $0["maxHr"], walkingHr: $0["walkingHr"], weightKg: $0["weightKg"])
                }
        }
    }
}

extension JournalEntry {
    public static func normalizedQuestion(_ value: String) -> String {
        value.components(separatedBy: .whitespacesAndNewlines)
            .filter { !$0.isEmpty }.joined(separator: " ").lowercased()
    }
}
