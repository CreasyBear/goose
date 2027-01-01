import Foundation
import GRDB

extension WhoopStore {
    /// How far the strap's history is stored. Its commit is the last one before the strap is told that it may
    /// free the block (`Backfiller.finishChunk`), so it takes the block's rows to the disk with it.
    public static let strapTrimCursor = "strap_trim"
    /// What the names of the rows begin with that have what a strap's clock said (`StrapTimes`). The app sets the clock right after,
    /// and then the strap never says it again. So these go to the disk at once as well.
    public static let strapClockCursor = "strap_clock_answer"

    public func setCursor(_ name: String, _ value: Int) async throws {
        if name == Self.strapTrimCursor || name.hasPrefix(Self.strapClockCursor) {
            // REPLACE writes the row even when the value is the one that stands there. A strap without a flash
            // cursor sends the same value with every block, and an unchanged row would sync nothing.
            return try durableWrite { db in
                try db.execute(sql: "INSERT OR REPLACE INTO cursors (name, value) VALUES (?, ?)",
                               arguments: [name, value])
            }
        }
        try syncWrite { db in
            try db.execute(sql: """
                INSERT INTO cursors (name, value) VALUES (?, ?)
                ON CONFLICT(name) DO UPDATE SET value = excluded.value
                """, arguments: [name, value])
        }
    }
    public func cursor(_ name: String) async throws -> Int? {
        try syncRead { db in
            try Int.fetchOne(db, sql: "SELECT value FROM cursors WHERE name = ?", arguments: [name])
        }
    }
    /// Create the cursor at `value`, or lower it to `value`; never raise it. One statement, so two
    /// writers that each want the earliest value cannot interleave a read and a write.
    public func lowerCursor(_ name: String, to value: Int) async throws {
        try syncWrite { db in
            try db.execute(sql: """
                INSERT INTO cursors (name, value) VALUES (?, ?)
                ON CONFLICT(name) DO UPDATE SET value = MIN(value, excluded.value)
                """, arguments: [name, value])
        }
    }

    // MARK: - First pairing

    /// Keeps when strap `deviceId` was paired. Call it when a pairing succeeds; a later one changes nothing.
    public func notePaired(_ deviceId: String, at sec: Int) async throws {
        try await lowerCursor("paired:" + deviceId, to: sec)
    }

    /// When strap `deviceId` was first paired. For one that was paired before this was kept, it is when its entry in
    /// the device list was made. That is the pairing itself, or for `my-whoop` the day the store was made, which is
    /// earlier. So a clock is called lost too seldom, and the user is asked once too often. nil: no such strap.
    public func firstPaired(_ deviceId: String) async throws -> Int? {
        try syncRead { db in
            try Int.fetchOne(db, sql: "SELECT value FROM cursors WHERE name = ?", arguments: ["paired:" + deviceId])
                ?? Int.fetchOne(db, sql: "SELECT addedAt FROM pairedDevice WHERE id = ?", arguments: [deviceId])
        }
    }

    /// Remove the cursor only while it still holds `value`: a consumer clears what it read without
    /// dropping a value another writer moved it to in the meantime.
    public func removeCursor(_ name: String, ifEqualTo value: Int) async throws {
        try syncWrite { db in
            try db.execute(sql: "DELETE FROM cursors WHERE name = ? AND value = ?", arguments: [name, value])
        }
    }
    public func setHighwater(_ stream: String, _ ts: Int) async throws { try await setCursor("highwater:" + stream, ts) }
    public func highwater(_ stream: String) async throws -> Int? { try await cursor("highwater:" + stream) }

    // MARK: - Read highwater (server-pull cursor)
    // A DISTINCT "read:" prefix so the pull cursor never collides with the upload "highwater:"
    // cursor for the same stream. Tracks the max server ts pulled-and-upserted per stream so
    // pulls are incremental.
    public func setReadHighwater(_ stream: String, _ ts: Int) async throws { try await setCursor("read:" + stream, ts) }
    public func readHighwater(_ stream: String) async throws -> Int? { try await cursor("read:" + stream) }

    // MARK: - Sensor-write sequence (the analyze gate's change-detector)

    /// Cursor name for the monotone sensor-write sequence. A plain `cursors` row, so this needs no
    /// migration and rides the same table the offload highwaters already use.
    static let sensorWriteSeqCursor = "seq:sensorwrite"

    /// Bump the sensor-write sequence. MUST be called from inside the SAME transaction as the
    /// mutation it describes, so a rolled-back write can never leave the sequence advanced past data
    /// that does not exist.
    ///
    /// MONOTONE, never a row count. The analyze gate only needs to answer "did anything change since
    /// my last run", and a *counter* answers that wrongly: a heal `DELETE` of N rows followed by a
    /// re-sync of N rows returns the count to its old value, the gate reports "unchanged", and the
    /// re-score it guards silently stops running — which is exactly how the previous `hrFingerprint`
    /// gate went blind (#836 / C1). A sequence that only ever increases cannot come back.
    @discardableResult
    static func bumpSensorWriteSeq(_ db: Database) throws -> Int {
        try db.execute(sql: """
            INSERT INTO cursors (name, value) VALUES (?, 1)
            ON CONFLICT(name) DO UPDATE SET value = value + 1
            """, arguments: [sensorWriteSeqCursor])
        return try Int.fetchOne(db, sql: "SELECT value FROM cursors WHERE name = ?",
                                arguments: [sensorWriteSeqCursor]) ?? 0
    }

    /// The current sensor-write sequence; 0 before the first sensor mutation of this install.
    ///
    /// Replaces `syncedRowCount()` in the analyze gate. That one answered the same question by
    /// counting every row of every sensor table — 15.3 M rows / 1.7 GB on a real library, measured at
    /// 11 s per call, paid at the TOP of every `analyzeRecent` including the idle ticks that then
    /// short-circuit and do no work at all. This is one indexed row.
    ///
    /// Upgrade behaviour: an install whose stored watermark is an old `syncedRowCount` value reads a
    /// sequence that differs from it, so exactly one extra re-score runs and the watermark converges
    /// onto the new scheme. That is the safe direction — an extra pass, never a missed one.
    public nonisolated func sensorWriteSeq() async throws -> Int {
        try await asyncRead { db in
            try Int.fetchOne(db, sql: "SELECT value FROM cursors WHERE name = ?",
                             arguments: [WhoopStore.sensorWriteSeqCursor]) ?? 0
        }
    }
}
