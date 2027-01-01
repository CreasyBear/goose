import Foundation
import GRDB
import WhoopProtocol

private struct RRBatchSecond: Hashable {
    let ts: Int
    let transport: Int
    var clock: WriteClock? = nil
    var delivery: RRTransport? = nil
}

public struct WaveformPrunes: Codable, Sendable {
    public let ppg, ecg, v18Aux: Int?

    public init(ppg: Int? = nil, ecg: Int? = nil, v18Aux: Int? = nil) {
        self.ppg = ppg
        self.ecg = ecg
        self.v18Aux = v18Aux
    }
}

/// The Android DAO returns real SQLite rowids, so these inserts stay in the hot tables until compaction.
public struct IngestHotRows: Sendable, Equatable {
    public struct RR: Sendable, Equatable {
        let seq: Int
        let ord, tsSuspect: Int?
        let synced: Int

        public init(seq: Int, ord: Int?, tsSuspect: Int?, synced: Int) {
            self.seq = seq
            self.ord = ord
            self.tsSuspect = tsSuspect
            self.synced = synced
        }
    }

    let hr, spo2, skinTemp, gravity: [Int]
    let rr: [RR]

    public init(hr: [Int], rr: [RR], spo2: [Int], skinTemp: [Int], gravity: [Int]) {
        self.hr = hr
        self.rr = rr
        self.spo2 = spo2
        self.skinTemp = skinTemp
        self.gravity = gravity
    }
}

private struct AtomicStreamOptions {
    let hrClocks, rrClocks: [WriteClock]
    let liveSession: LiveSessionRow?
    let prunes: WaveformPrunes?
    let hotRows: IngestHotRows?
}

private struct ColdStreamWrites {
    enum HotTable: String {
        case hrSample, gravitySample, skinTempSample, stepSample, sleepStateSample
    }

    struct RrKey: Hashable {
        let ts, rrMs, seq: Int
    }

    final class Hour {
        let stored: ColdHourBlock
        var hr: [ColdHrRow] = []
        var rr: [ColdRrRow] = []
        var gravity: [ColdGravityRow] = []
        var skin: [ColdSkinTempRow] = []
        var steps: [ColdStepRow] = []
        var sleep: [ColdSleepStateRow] = []
        private var hotTimes: [HotTable: Set<Int>] = [:]
        private var hotBeats: Set<RrKey>?

        init(_ stored: ColdHourBlock) { self.stored = stored }

        // Legacy writers can leave a late overlay in an already compacted hour. Keep those keys
        // on their current tier when replaying them, rather than creating a second physical copy.
        func hasHotSample(_ db: Database, deviceId: String, table: HotTable, ts: Int) throws -> Bool {
            if let keys = hotTimes[table] { return keys.contains(ts) }
            let keys = try Int.fetchSet(db, sql: """
                SELECT ts FROM \(table.rawValue) WHERE deviceId = ? AND ts >= ? AND ts < ?
                """, arguments: [deviceId, stored.hourTs, stored.hourTs + 3_600])
            hotTimes[table] = keys
            return keys.contains(ts)
        }

        func hasHotBeat(_ db: Database, deviceId: String, key: RrKey) throws -> Bool {
            if let hotBeats { return hotBeats.contains(key) }
            let cursor = try Row.fetchCursor(db, sql: """
                SELECT ts, rrMs, seq FROM rrInterval WHERE deviceId = ? AND ts >= ? AND ts < ?
                """, arguments: [deviceId, stored.hourTs, stored.hourTs + 3_600])
            var keys = Set<RrKey>()
            while let row = try cursor.next() { keys.insert(RrKey(ts: row[0], rrMs: row[1], seq: row[2])) }
            hotBeats = keys
            return keys.contains(key)
        }

        var hasWrites: Bool { !(hr.isEmpty && rr.isEmpty && gravity.isEmpty && skin.isEmpty && steps.isEmpty && sleep.isEmpty) }
    }

    private(set) var hours: [Int: Hour] = [:]
    private var hotHours: Set<Int> = []

    mutating func hour(_ db: Database, deviceId: String, ts: Int) throws -> Hour? {
        let key = ts - ts % 3_600
        if let hour = hours[key] { return hour }
        guard !hotHours.contains(key) else { return nil }
        guard let stored = try WhoopStore.fetchColdBlocks(db, deviceId: deviceId, from: key, to: key).first else {
            hotHours.insert(key)
            return nil
        }
        let hour = Hour(stored)
        hours[key] = hour
        return hour
    }
}

extension WhoopStore {
    /// Deterministic JSON for an event payload (sorted keys so the same payload always
    /// serializes byte-identically, important for the natural-key dedupe and parity).
    static func encodePayload(_ payload: [String: ParsedValue]) throws -> String {
        let enc = JSONEncoder()
        enc.outputFormatting = [.sortedKeys]
        let data = try enc.encode(payload)
        return String(decoding: data, as: UTF8.self)
    }

    /// Pack a decoded v26 PPG waveform's samples as little-endian i16 (2 bytes/sample) — a single
    /// compact BLOB per (deviceId, ts) row instead of 24 scalar rows (issue #156 follow-up, v27). Any
    /// sample count is handled (a truncated frame can decode fewer than 24); each value is truncated to
    /// Int16's range, matching the wire format it came from (`readI16` in the decoder never produces
    /// anything wider).
    static func packPpgSamples(_ samples: [Int]) -> Data {
        var buf = Data(capacity: samples.count * 2)
        for s in samples {
            let v = Int16(truncatingIfNeeded: s)
            buf.append(UInt8(truncatingIfNeeded: v))
            buf.append(UInt8(truncatingIfNeeded: v >> 8))
        }
        return buf
    }

    /// Inverse of `packPpgSamples`. A trailing odd byte (a corrupt/truncated blob) is dropped rather
    /// than thrown — a read path never crashes on a malformed row.
    static func unpackPpgSamples(_ data: Data) -> [Int] {
        let bytes = [UInt8](data)
        var out = [Int](); out.reserveCapacity(bytes.count / 2)
        var i = 0
        while i + 1 < bytes.count {
            let u = UInt16(bytes[i]) | (UInt16(bytes[i + 1]) << 8)
            out.append(Int(Int16(bitPattern: u)))
            i += 2
        }
        return out
    }

    /// Rolling retention for the v48 ECG table (twin of Kotlin `ECG_WAVEFORM_RETENTION_ROWS`), #2847.
    ///
    /// 36,000 = 60 x 600: SIXTY READINGS AT THE STRAP'S OWN TEN-MINUTE SESSION LIMIT, which is the unit
    /// this data actually arrives in. @meta1971's month on one MG is the measurement behind the figure:
    /// 140 readings in 31 days, about 4.5 a day, a median of roughly 3 minutes (182 records), and 7 of
    /// the 140 reaching the 10-minute cap. So the same 36,000 rows holds about 198 readings and 44 days
    /// of that shape, and still 60 readings and 13 days if every single one ran to the strap's limit.
    /// At ~1,600 B a row (a 1,572 B blob plus row and primary-key-index overhead) the ceiling is
    /// **~58 MB per device**, in the same bracket as `ppgWaveformRetentionRows`' ~70 MB.
    ///
    /// **A ROW CAP THAT BEHAVES LIKE A READING CAP**, which is the non-obvious part and the reason this
    /// issue's request for "a cap counted in readings" needs no reading-grouping machinery. The sweep
    /// deletes the OLDEST rows, so the only reading it can ever cut in half is the oldest one still in
    /// the window; every newer reading stays whole. A fragment at the far end of the window is the
    /// tolerable case, and a fragment of the NEWEST reading, which is what a cap applied the other way
    /// round would produce, is the useless one.
    ///
    /// The cap is read through `ts`, and a strap-second can hold two records at the start of a reading
    /// (see the primary key's note in `Database.swift`), so the sweep keeps AT LEAST this many rows
    /// rather than exactly this many. Erring upwards is the right direction for a ceiling stated in MB.
    ///
    /// Not an age-based drop, for the reason `ppgWaveformRetentionRows` gives below and more sharply:
    /// readings are DISCRETE EVENTS. A user who takes one a week would be left with an empty table by
    /// any wall-clock cutoff, and a waveform has no aggregate that survives its samples.
    ///
    /// RELAXING a cap is always cheaper than imposing one on a user who already has a year of history,
    /// so this starts conservative and is a one-constant change with no migration.
    public static let ecgWaveformRetentionRows = 36_000

    /// Records to bank before sweeping `ecgWaveformSample` again. ONE MAXIMUM-LENGTH READING, which is
    /// deliberately far tighter in proportion than the two 10,000-row budgets below (600 against 36,000
    /// is 1.7%, ~1 MB of overshoot against a ~58 MB bound).
    ///
    /// Only inserted rows count, including across restarts.
    public static let ecgWaveformPruneEveryRows = 600

    /// Rolling retention for the v27 PPG waveform table (twin of Kotlin `PPG_WAVEFORM_RETENTION_ROWS`),
    /// added for #1911. This table was previously the only UNBOUNDED blob table, and it carries by far the
    /// largest PER-ROW cost of any decoded stream: ~120 B against ~30 B for a scalar row.
    ///
    /// It is NOT the store's fastest-growing table, and this note must not be read as saying so. v26 runs
    /// only in optical windows, roughly 28,800 rows/day by #1911's own figures, where `rrInterval` banks
    /// ~100,000/day and remains the higher-volume table by bytes. Capping this one bounds the worst row,
    /// not the bulk of #1911's ~93 MB/day.
    ///
    /// **A NEWEST-N-ROWS CAP, DELIBERATELY NOT A TIME-WINDOW DROP.** #1911 proposes "dropped after the hot
    /// window", justifying it as "diagnostic-only". That justification is wrong, and the migration note on
    /// `ppgWaveformSample` in `Database.swift` is the authority: these rows are kept precisely so a better
    /// estimator, HRV-from-PPG, or a waveform viewer can later run over the ORIGINAL samples rather than
    /// the derived bpm. Deleting by wall-clock age would empty the table for exactly the user a future
    /// estimator needs most — a sporadic wearer, whose v26 seconds are spread thin over months — and a
    /// waveform, unlike an HR series, has no aggregate that survives it. Newest-N instead bounds the bytes
    /// while ALWAYS leaving a full working set to analyse, which is the same trade `v18AuxRetentionRows`
    /// below makes for the same reason.
    ///
    /// 604,800 = 7 × 86,400, matching the aux cap's "a week of strap-seconds" semantic and #1911's own
    /// 7-day hot window. The ceiling is larger than the aux table's because the row is: ~120 B/row (a 48 B
    /// packed-i16 blob for 24 samples, plus row and primary-key-index overhead) puts it at **~70 MB per
    /// device**, against ~50 MB for aux. That is the bound worth quoting; the wall-clock
    /// span is longer than the arithmetic suggests, because v26 only runs in optical windows. At #1911's
    /// ~28,800 rows/day the cap holds about **three weeks** of typical wear, and proportionally more for a
    /// sporadic wearer, which is exactly the population an age-based cutoff would have emptied. Retuning is
    /// a one-constant change with no migration once a device `row_bytes` measurement lands, and RELAXING a
    /// cap is always cheaper than imposing one on a user with a year of history.
    public static let ppgWaveformRetentionRows = 604_800

    /// Rows to bank before sweeping `ppgWaveformSample` again, same amortisation as
    /// `v18AuxPruneEveryRows` below and the same magnitude for the same reason: the sweep walks up to
    /// `ppgWaveformRetentionRows` index entries, so running it per insert batch is the cost. The table may
    /// sit this many rows (plus the crossing batch) above the cap in exchange, roughly a MB against its
    /// ~70 MB bound.
    ///
    /// Only inserted rows count, including across restarts.
    public static let ppgWaveformPruneEveryRows = 10_000

    /// v31 rolling retention for the v18 aux-slot table (twin of Kotlin `V18_AUX_RETENTION_ROWS`).
    ///
    /// Raw instrumentation must be capped rather than unbounded. Nothing reads these rows yet, so a cap is far
    /// cheaper to RELAX later than to impose once users have a year of history. Unbounded, this table is
    /// the one genuinely new source of row growth in v31 (the four named channels only WIDEN rows that
    /// were already being written: ~14 bytes on a `gravitySample`/`skinTempSample`/`sleepStateSample` row
    /// that exists either way, adding no rows at all).
    ///
    /// 172,800 = 2 × 86,400, i.e. 48 hours of 1 Hz strap-seconds (~14 MB hard ceiling vs ~50 MB for 7d).
    /// Per device, newest-first via O(log N) `MAX(ts)` window pruning — preserving 100% of scored metrics
    /// and biometric tables while bounding raw instrumentation storage.
    public static let v18AuxRetentionRows = 172_800

    /// Rows to bank before running the retention sweep again. The sweep walks up to
    /// `v18AuxRetentionRows` index entries, so running it per insert batch was the cost; the table may sit
    /// this many rows (plus the crossing batch) above the cap in exchange, well under a MB against its
    /// ~50 MB ceiling.
    public static let v18AuxPruneEveryRows = 10_000

    /// Insert or update a device row (natural key = id).
    public func upsertDevice(id: String, mac: String?, name: String?) async throws {
        let now = Int(Date().timeIntervalSince1970)
        try syncWrite { db in
            try db.execute(sql: """
                INSERT INTO device (id, mac, name, firstSeen, lastSeen)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT(id) DO UPDATE SET
                    mac = excluded.mac,
                    name = excluded.name,
                    lastSeen = excluded.lastSeen
                """, arguments: [id, mac, name, now, now])
        }
    }

    /// Idempotent upsert of decoded streams by natural key. Returns the number of rows
    /// ACTUALLY inserted per stream (0 for rows that already existed).
    ///
    /// NOTE: the `synced` column (added by migration v5 for a since-removed server-upload feature)
    /// is intentionally NOT written here, it is unused and defaults to 0. The column is left in the
    /// schema to avoid a DROP COLUMN migration over existing data; nothing reads it.
    @discardableResult
    public func insert(_ streams: Streams, deviceId: String, clock: WriteClock) async throws
        -> (hr: Int, rr: Int, events: Int, battery: Int,
            spo2: Int, skinTemp: Int, resp: Int, gravity: Int) {
        try await insert(streams, deviceId: deviceId, clock: clock,
                         v18AuxRetentionRows: WhoopStore.v18AuxRetentionRows,
                         v18AuxPruneEveryRows: WhoopStore.v18AuxPruneEveryRows,
                         ppgWaveformRetentionRows: WhoopStore.ppgWaveformRetentionRows,
                         ppgWaveformPruneEveryRows: WhoopStore.ppgWaveformPruneEveryRows)
    }

    /// `insert(_:deviceId:clock:)` with the v31 aux-table cap made explicit. Internal and a SEPARATE overload
    /// rather than a defaulted parameter on the public entry point: `StoreWriting` / `BackfillStoreWriting`
    /// require `insert(_:deviceId:clock:)` exactly, and a Swift witness must match the requirement's parameter
    /// list — a default argument does not satisfy it. Exists so a test can prove the rolling delete with a
    /// small cap instead of writing 600k rows; every production caller goes through the wrapper above.
    ///
    /// The two v18-aux caps are required because eleven existing call sites already pass them; the two
    /// ppg-waveform caps added for #1911 are DEFAULTED so those same call sites keep compiling untouched.
    /// A default is fine on this overload (unlike the public entry point, per the note above) because
    /// nothing witnesses it against a protocol requirement.
    @discardableResult
    func insert(_ streams: Streams, deviceId: String, clock: WriteClock, v18AuxRetentionRows: Int,
                v18AuxPruneEveryRows: Int,
                ppgWaveformRetentionRows: Int = WhoopStore.ppgWaveformRetentionRows,
                ppgWaveformPruneEveryRows: Int = WhoopStore.ppgWaveformPruneEveryRows,
                ecgWaveformRetentionRows: Int = WhoopStore.ecgWaveformRetentionRows,
                ecgWaveformPruneEveryRows: Int = WhoopStore.ecgWaveformPruneEveryRows) async throws
        -> (hr: Int, rr: Int, events: Int, battery: Int,
            spo2: Int, skinTemp: Int, resp: Int, gravity: Int) {
        try clock.validateReceiveTimes(hr: streams.hr, rr: streams.rr)
        return try writeStreams(streams, deviceId: deviceId, clock: clock, atomic: nil,
                                v18AuxRetentionRows: v18AuxRetentionRows, v18AuxPruneEveryRows: v18AuxPruneEveryRows,
                                ppgWaveformRetentionRows: ppgWaveformRetentionRows, ppgWaveformPruneEveryRows: ppgWaveformPruneEveryRows,
                                ecgWaveformRetentionRows: ecgWaveformRetentionRows, ecgWaveformPruneEveryRows: ecgWaveformPruneEveryRows).counts
    }

    /// Host ingest: one transaction, per-observation clocks, and explicit retention sweeps.
    public func ingestBatch(_ streams: Streams, deviceId: String, hrClocks: [WriteClock], rrClocks: [WriteClock],
                            liveSession: LiveSessionRow?, prunes: WaveformPrunes?,
                            hotRows: IngestHotRows?) throws -> (changed: Bool, rowids: [String: [Int64]]?) {
        precondition(streams.hr.count == hrClocks.count && streams.rr.count == rrClocks.count)
        let result = try writeStreams(streams, deviceId: deviceId, clock: .strapClockRaw,
                                      atomic: AtomicStreamOptions(hrClocks: hrClocks, rrClocks: rrClocks,
                                                                  liveSession: liveSession, prunes: prunes, hotRows: hotRows))
        return (result.changed, result.rowids)
    }

    /// Beats that are in the store already and share a second with those of a batch, by second and in the order of the heart.
    private struct OtherBeats {
        /// They stand before the batch's own.
        var before: [Int: [Int]] = [:]
        /// They stand behind them: a later block was stored first.
        var behind: [Int: [Int]] = [:]
        /// The batch brings a record that was missing between others, so what is stored gets a new place in its second.
        var isMended = false
    }

    /// The beats that history has stored of other records than those of `streams`, and nil when `streams` is no history. The
    /// strap cuts its history into blocks anywhere, and a block can come again with a record that was lost the first time. So a
    /// block's beats are numbered behind those of the block before it, and never behind their own. A record's movement says
    /// whether it is stored. Only history writes movement, one row for each record, in the same write as its beats. Some layouts of a
    /// WHOOP 4.0 have none. There the heart rate says it, which a live reading of the same second can have written too; then the
    /// phone heard the beats as well. Ask before this batch is written.
    private static func beatsOfOtherRecords(than streams: Streams, deviceId: String, in db: Database) throws -> OtherBeats? {
        let moving = Set(streams.gravity.lazy.map(\.ts)), beating = Set(streams.hr.lazy.map(\.ts)).subtracting(moving)
        let records = moving.union(beating)
        guard streams.rr.first?.transport == .whoopHistorical, let first = records.min(), let last = records.max(),
              let from = streams.rr.lazy.map(\.ts).min(), let to = streams.rr.lazy.map(\.ts).max() else { return nil }
        func there(_ wanted: Set<Int>, in table: String) throws -> Set<Int> {
            guard !wanted.isEmpty else { return [] }
            return wanted.intersection(try Int.fetchAll(db, sql: "SELECT ts FROM \(table) WHERE deviceId = ? AND ts >= ? AND ts <= ?",
                                                        arguments: [deviceId, first, last]))
        }
        let stored = try there(moving, in: "gravitySample").union(there(beating, in: "hrSample"))
        let rows = try Row.fetchAll(db, sql: """
            SELECT ts, rrMs FROM rrInterval WHERE deviceId = ? AND ts >= ? AND ts <= ? AND \(isHistoryBeat)
            ORDER BY ts, ord, rrMs, seq
            """, arguments: [deviceId, from, to])
        var others = Dictionary(grouping: rows) { $0["ts"] as Int }.mapValues { $0.map { $0["rrMs"] as Int } }
        for beat in streams.rr {
            if let record = beat.recordTs, records.contains(record), !stored.contains(record) { continue }
            if let place = others[beat.ts]?.firstIndex(of: beat.rrMs) { others[beat.ts]?.remove(at: place) }
        }
        // A beat ends in the second of its record or before. So from the first record on, others are of records behind these.
        let before = others.filter { $0.key < first }
        guard stored.count < records.count else { return OtherBeats(before: before) }
        let behind = others.filter { $0.key >= first && !$0.value.isEmpty }
        return OtherBeats(before: before, behind: behind, isMended: !stored.isEmpty || !behind.isEmpty)
    }

    private static let isHistoryBeat = """
        (transport = \(RRTransport.whoopHistorical.rawValue) OR srcChannel IN \
        (\(RRSourceChannel.whoop5Historical.rawValue), \(RRSourceChannel.whoop4Historical.rawValue)))
        """

    /// For live beats: those of earlier readings in the seconds up to the first reading of `streams`, by second. A
    /// strap that keeps no history says a beat once, and readings come here a few at a time. Which reading came earlier is told
    /// by when the phone got it, so a batch that is asked for again, or was cut at another place, gives the same numbers.
    private static func beatsBefore(firstReadingOf streams: Streams, deviceId: String, in db: Database) throws -> [Int: [Int]] {
        guard let first = streams.rr.first, first.transport == .standardHeartRate,
              let received = streams.rr.lazy.compactMap(\.recvMs).min(),
              let from = streams.rr.lazy.map(\.ts).min() else { return [:] }
        let rows = try Row.fetchAll(db, sql: """
            SELECT ts, rrMs FROM rrInterval WHERE deviceId = ? AND ts >= ? AND ts <= ? AND recv_ms < ?
            """, arguments: [deviceId, from, received / 1_000, received])
        return Dictionary(grouping: rows) { $0["ts"] as Int }.mapValues { $0.map { $0["rrMs"] as Int } }
    }

    /// The places in `events` of those that are here under another second. The strap sends an event when it happens and again
    /// with its history. In between its clock can be set, and then the second copy is dated by another difference, or by none.
    /// The kind, the strap's own second and what the event says tell that they are one, however far apart the two times are. A strap
    /// whose clock was put right shows some seconds twice, and then two events can have one second.
    private static func storedElsewhere(_ events: [WhoopEvent], deviceId: String, in db: Database) throws -> Set<Int> {
        guard let first = events.lazy.map(\.ts).min() else { return [] }
        struct Said: Hashable { let kind: String, sec: Int }
        func stored(_ row: Row) -> WhoopEvent {
            let json: String = row["payloadJSON"]
            return WhoopEvent(ts: row["ts"], kind: row["kind"],
                              payload: (try? eventDecoder.decode([String: ParsedValue].self, from: Data(json.utf8))) ?? [:])
        }
        /// An older build can have written fewer of the fields. A whole number comes back from the store as an `int`.
        func saysTheSame(_ a: WhoopEvent, _ b: WhoopEvent) -> Bool {
            a.payload.allSatisfy { key, its in
                guard key != "strap_ts", key != "ts_source", let other = b.payload[key] else { return true }
                return its == other || (its.doubleValue != nil && its.doubleValue == other.doubleValue)
            }
        }
        let apart = histStaleClockThresholdSec + 3_600
        // Only an event whose time was put right has the strap's own beside it. A strap with a right clock has none. A strap that
        // was slow has it later than its own second, by as much as it was slow, so nothing bounds the time from above. From below
        // the strap's memory does: it holds two weeks.
        let wanted = Set(events.map { $0.strapTs ?? $0.ts })
        var arguments: StatementArguments = [deviceId, first - 15 * 86_400]
        arguments += StatementArguments(wanted)
        let rows = try Row.fetchAll(db, sql: """
            SELECT ts, kind, payloadJSON FROM event
            WHERE deviceId = ? AND ts >= ? AND instr(payloadJSON, '"strap_ts":') > 0
              AND CAST(substr(payloadJSON, instr(payloadJSON, '"strap_ts":') + 11) AS INTEGER) IN (\(databaseQuestionMarks(count: wanted.count)))
            """, arguments: arguments)
        var corrected: [Said: [WhoopEvent]] = [:]
        for event in rows.map(stored) {
            if let sec = event.strapTs { corrected[Said(kind: event.kind, sec: sec), default: []].append(event) }
        }
        var elsewhere = Set<Int>()
        for (place, event) in events.enumerated() {
            let sec = event.strapTs ?? event.ts
            // A clock that falls back to 1970 shows the same seconds each time it does. There only a time close by is the same one.
            var isHere = corrected[Said(kind: event.kind, sec: sec)]?.contains {
                (sec >= MIN_PLAUSIBLE_UNIX || abs($0.ts - event.ts) <= apart) && saysTheSame($0, event)
            } ?? false
            if !isHere, let own = event.strapTs {
                isHere = try Row.fetchOne(db, sql: "SELECT ts, kind, payloadJSON FROM event WHERE deviceId = ? AND ts = ? AND kind = ?",
                                          arguments: [deviceId, own, event.kind]).map { saysTheSame(stored($0), event) } ?? false
                corrected[Said(kind: event.kind, sec: own), default: []].append(event)
            }
            if isHere { elsewhere.insert(place) }
        }
        return elsewhere
    }

    private static let heartSQL = """
        INSERT INTO hrSample (deviceId, ts, bpm, ts_source, recv_ms, synced) VALUES (?, ?, ?, ?, ?, ?)
        ON CONFLICT(deviceId, ts) DO NOTHING
        """

    private static let alternateHeartSQL = """
        INSERT INTO hrSampleAlt (deviceId, ts, ts_source, bpm, recv_ms)
        SELECT ?, ?, ?, ?, ?
        WHERE EXISTS (
            SELECT 1 FROM hrSample
            WHERE deviceId = ? AND ts = ?
              AND ts_source NOT IN (?, 'unknown-legacy')
        )
        ON CONFLICT(deviceId, ts, ts_source) DO NOTHING
        """

    private static let rrInsertSQL = """
        INSERT INTO rrInterval (deviceId, ts, rrMs, seq, ord, srcChannel, transport, ts_source, recv_ms,
                                tsSuspect, synced)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        ON CONFLICT(deviceId, ts, rrMs, seq)
        """ + " "

    private static let promoteFiveSQL = """
        UPDATE rrInterval SET srcChannel = :source, ord = :ord
        WHERE deviceId = :device AND ts = :ts AND rrMs = :rr AND seq = :seq
        AND ((:source = 5 AND (srcChannel IS NULL OR srcChannel IN (6, 7)))
          OR (:source = 7 AND (srcChannel IS NULL OR srcChannel = 6)))
        """

    private static let promoteFourSQL = """
        UPDATE rrInterval SET srcChannel = :source, ord = :ord
        WHERE deviceId = :device AND ts = :ts AND rrMs = :rr AND seq = :seq
        AND :source = 8 AND (srcChannel IS NULL OR srcChannel IN (9, 10))
        """

    private func writeStreams(
        _ streams: Streams, deviceId: String, clock: WriteClock, atomic: AtomicStreamOptions?,
        v18AuxRetentionRows: Int = WhoopStore.v18AuxRetentionRows,
        v18AuxPruneEveryRows: Int = WhoopStore.v18AuxPruneEveryRows,
        ppgWaveformRetentionRows: Int = WhoopStore.ppgWaveformRetentionRows,
        ppgWaveformPruneEveryRows: Int = WhoopStore.ppgWaveformPruneEveryRows,
        ecgWaveformRetentionRows: Int = WhoopStore.ecgWaveformRetentionRows,
        ecgWaveformPruneEveryRows: Int = WhoopStore.ecgWaveformPruneEveryRows
    ) throws -> (counts: (hr: Int, rr: Int, events: Int, battery: Int, spo2: Int, skinTemp: Int, resp: Int, gravity: Int),
                 changed: Bool, rowids: [String: [Int64]]?) {
        try Task.checkCancellation()
        let explicit = atomic?.prunes
        let hasPrunes = explicit?.ppg != nil || explicit?.ecg != nil || explicit?.v18Aux != nil
        if hasPrunes { try requireRetentionCheckpoint() }
        let hotRows = atomic?.hotRows
        var cold = atomic != nil && hotRows == nil ? ColdStreamWrites() : nil
        var coldChanged = false
        var insertedStepTimestamps: [Int] = []
        // Banked rows, accumulated across batches so the sweep does not run on every one.
        var v18Written = 0
        var ppgWaveformWritten = 0
        var ecgWaveformWritten = 0
        // Rows that nobody else has are on the disk when this returns. For the others the everyday save is enough: the strap still
        // has them until the cursor is written, which takes them along.
        let (result, changed, rowids) = try syncWrite(durably: streams.isOnlyCopy || hasPrunes) { db
            -> ((Int, Int, Int, Int, Int, Int, Int, Int), Bool, [String: [Int64]]?) in
            // What was read before the strap got another id is stored under that one, and what was read before the user deleted
            // the strap is not stored. For a caller that asks for rowids, -1 is a row that was not inserted.
            guard let deviceId = try DeviceRegistryStore.idNow(db, of: deviceId, newest: streams.newestTs) else {
                let asked = ["hrSamples": streams.hr.count, "rrIntervals": streams.rr.count, "spo2Samples": streams.spo2.count,
                             "skinTempSamples": streams.skinTemp.count, "gravitySamples": streams.gravity.count]
                return ((0, 0, 0, 0, 0, 0, 0, 0), false,
                        hotRows == nil ? nil : asked.filter { $0.value > 0 }.mapValues { [Int64](repeating: -1, count: $0) })
            }
            var rowids: [String: [Int64]]? = hotRows == nil ? nil : [:]
            let before = db.totalChangesCount
            var hr = 0, rr = 0, ev = 0, bat = 0
            var spo2 = 0, skin = 0, resp = 0, grav = 0
            var changedAnalysisTimestamps = Set<Int>()
            // The first record of a block can have a beat that ended in the last second of the block before. Numbered
            // within its own batch, it took the number of a beat of the same length there, and was lost (strap-74).
            // The first beat of a live reading can have ended in the second of the reading before (strap-85).
            var others = OtherBeats()
            if atomic == nil, !streams.rr.isEmpty {
                others = try Self.beatsOfOtherRecords(than: streams, deviceId: deviceId, in: db)
                    ?? OtherBeats(before: Self.beatsBefore(firstReadingOf: streams, deviceId: deviceId, in: db))
            }
            // Reuse one prepared statement per table instead of recompiling the same SQL on every
            // row. This is the hottest write path (every Collector.flush + every Backfiller chunk
            // over potentially millions of historical rows). cachedStatement persists the compiled
            // statement on the connection across insert() calls too. Each loop is guarded so empty
            // streams (the common live case) compile nothing.
            if !streams.hr.isEmpty {
                let stmt = try db.cachedStatement(sql: Self.heartSQL)
                let altStmt = try db.cachedStatement(sql: Self.alternateHeartSQL)
                for (index, s) in streams.hr.enumerated() {
                    let tsSource = (atomic?.hrClocks[index] ?? clock).wireTag(clockAdjusted: s.clockAdjusted)
                    if let hour = try cold?.hour(db, deviceId: deviceId, ts: s.ts),
                       try !hour.hasHotSample(db, deviceId: deviceId, table: .hrSample, ts: s.ts) {
                        hour.hr.append(ColdHrRow(ts: Int64(s.ts), bpm: Int64(s.bpm), tsSource: tsSource, recvMs: s.recvMs))
                        continue
                    }
                    try stmt.execute(arguments: [deviceId, s.ts, s.bpm, tsSource, s.recvMs, hotRows?.hr[index] ?? 0])
                    let changed = db.changesCount
                    rowids?["hrSamples", default: []].append(changed > 0 ? db.lastInsertedRowID : -1)
                    hr += changed
                    if changed > 0 {
                        changedAnalysisTimestamps.insert(s.ts)
                    } else {
                        try altStmt.execute(arguments: [
                            deviceId, s.ts, tsSource, s.bpm, s.recvMs,
                            deviceId, s.ts, tsSource,
                        ])
                        if atomic != nil, db.changesCount > 0 { changedAnalysisTimestamps.insert(s.ts) }
                    }
                }
            }
            if !streams.rr.isEmpty {
                let onConflict = hotRows == nil ? """
                    DO UPDATE SET transport = excluded.transport
                    WHERE excluded.transport IS NOT NULL
                      AND (rrInterval.transport IS NULL OR excluded.transport > rrInterval.transport)
                    """ : "DO NOTHING"
                let stmt = try db.cachedStatement(sql: Self.rrInsertSQL + onConflict)
                // v24 (#163): number EQUAL (ts, rrMs) beats 0, 1, … within this batch so both survive;
                // distinct beats keep seq 0 and their own (ts, rrMs, 0) key, so a distinct beat is never
                // dropped even across batches (rrMs stays in the key). Re-syncing identical rows reproduces
                // the same (ts, rrMs, seq) → still idempotent. Nested dict = (ts, rrMs) occurrence counter.
                //
                // v30 (#823): `ord` is the beat's position among ALL beats sharing this ts in this batch —
                // its emission order. `seq` cannot express it (it keys on (ts, rrMs), so distinct beats in
                // a second are all 0). Not in the key, never changes which rows survive; it exists so reads
                // return beats in heart order rather than sorted by value, which biases RMSSD down. Same
                // batch-local caveat as seq: a second split across two live flushes restarts ord at 0 and
                // DO NOTHING keeps the first row. The historical path delivers a second atomically.
                // Twin of Kotlin assignRrSeq.
                //
                // `srcChannel` carries Oura optical channels or WHOOP 5 transport provenance. WHOOP 4
                // and legacy rows stay NULL. Like `ord` it is OUTSIDE the key: two observations of a beat can
                // yield the same (ts, rrMs), and keying on the label would store both — which is precisely
                // the double-count this fixes. A collision never inserts another beat. A newly observed
                // canonical WHOOP 5 transport can promote the existing source and order below; the read
                // filter separates sources across the full requested interval.
                let promote = try db.cachedStatement(sql: Self.promoteFiveSQL)
                let promoteWhoop4History = try db.cachedStatement(sql: Self.promoteFourSQL)
                let setPlace = try db.cachedStatement(sql: """
                    UPDATE rrInterval SET ord = :ord
                    WHERE deviceId = :device AND ts = :ts AND rrMs = :rr AND seq = :seq AND ord IS NOT :ord AND \(Self.isHistoryBeat)
                    """)
                var seqByTsRr: [RRBatchSecond: [Int: Int]] = [:]
                var ordByTs: [RRBatchSecond: Int] = [:]
                for (index, r) in streams.rr.enumerated() {
                    let rowClock = atomic?.rrClocks[index]
                    let tsSource = (rowClock ?? clock).wireTag(clockAdjusted: r.clockAdjusted)
                    // Number equal beats per observation stream; transports compete for the same stored key.
                    let channel = r.srcChannel
                    let hostRow = hotRows?.rr[index]
                    let seq: Int
                    let ord: Int?
                    if let hostRow {
                        seq = hostRow.seq
                        ord = hostRow.ord
                    } else {
                        let key = RRBatchSecond(ts: r.ts,
                            transport: (rowClock != nil || channel?.isWhoop5Transport == true) ? channel?.rawValue ?? 0 : 0,
                            clock: rowClock, delivery: rowClock == nil ? nil : r.transport)
                        let before = others.before[r.ts] ?? []
                        seq = seqByTsRr[key]?[r.rrMs] ?? before.filter { $0 == r.rrMs }.count
                        seqByTsRr[key, default: [:]][r.rrMs] = seq + 1
                        let position = ordByTs[key] ?? before.count
                        ord = position
                        ordByTs[key] = position + 1
                    }
                    if let hour = try cold?.hour(db, deviceId: deviceId, ts: r.ts),
                       try !hour.hasHotBeat(db, deviceId: deviceId, key: ColdStreamWrites.RrKey(ts: r.ts, rrMs: r.rrMs, seq: seq)) {
                        hour.rr.append(ColdRrRow(ts: Int64(r.ts), rrMs: Int64(r.rrMs), seq: Int64(seq), ord: ord.map(Int64.init),
                                                srcChannel: channel.map { Int64($0.rawValue) },
                                                transport: r.transport.map { Int64($0.rawValue) },
                                                tsSource: tsSource, recvMs: r.recvMs))
                        continue
                    }
                    try stmt.execute(arguments: [deviceId, r.ts, r.rrMs, seq, ord,
                                                 channel?.rawValue, r.transport?.rawValue, tsSource, r.recvMs,
                                                 hostRow?.tsSuspect, hostRow?.synced ?? 0])
                    // Counts an insert AND a transport upgrade of an existing row: both change what the
                    // read-side reconciler selects, so both must move the day's analysis revision.
                    let changed = db.changesCount
                    rowids?["rrIntervals", default: []].append(changed > 0 ? db.lastInsertedRowID : -1)
                    rr += changed
                    if changed > 0 { changedAnalysisTimestamps.insert(r.ts) }
                    // The DAO caller applies its existing source and suspect policy.
                    guard hotRows == nil else { continue }
                    if let source = r.srcChannel,
                       source == .whoop5Historical || source == .whoop5Standard {
                        // Canonical precedence is history > standard > native/legacy. The winning
                        // observation supplies its order; values/keys and Oura labels remain intact.
                        // The WHERE guard makes this a no-op on a row that already carries the label.
                        try promote.execute(arguments: ["source": source.rawValue, "ord": ord,
                            "device": deviceId, "ts": r.ts, "rr": r.rrMs, "seq": seq])
                        if db.changesCount > 0 { changedAnalysisTimestamps.insert(r.ts) }
                    }
                    // A WHOOP 4 history beat already stored unlabelled, or under a live label (9 realtime, 10
                    // standard), gains the history label. The label moves the beat up the reconciler's
                    // precedence, so a promotion also moves the day's revision.
                    if (changed == 0 || atomic != nil), r.srcChannel == .whoop4Historical {
                        try promoteWhoop4History.execute(arguments: [
                            "source": RRSourceChannel.whoop4Historical.rawValue, "ord": ord,
                            "device": deviceId, "ts": r.ts, "rr": r.rrMs, "seq": seq])
                        if db.changesCount > 0 { changedAnalysisTimestamps.insert(r.ts) }
                    }
                    if others.isMended {
                        try setPlace.execute(arguments: ["ord": ord, "device": deviceId, "ts": r.ts, "rr": r.rrMs, "seq": seq])
                        if db.changesCount > 0 { changedAnalysisTimestamps.insert(r.ts) }
                    }
                }
                // One more beat of a length that history has in this second already. The batch may have taken the number of the one
                // that is there, so what is missing at the end is a copy of it.
                let addEqual = try db.cachedStatement(sql: """
                    INSERT INTO rrInterval (deviceId, ts, rrMs, seq, ord, srcChannel, transport, ts_source, recv_ms, tsSuspect, synced)
                    SELECT deviceId, ts, rrMs, :seq, :ord, srcChannel, transport, ts_source, recv_ms, tsSuspect, 0 FROM rrInterval
                    WHERE deviceId = :device AND ts = :ts AND rrMs = :rr AND \(Self.isHistoryBeat) ORDER BY seq LIMIT 1
                    ON CONFLICT(deviceId, ts, rrMs, seq) DO NOTHING
                    """)
                for (ts, beats) in others.behind {
                    let own = streams.rr.filter { $0.ts == ts }.map(\.rrMs)
                    for (place, rrMs) in beats.enumerated() {
                        let seq = (own + beats[..<place]).filter { $0 == rrMs }.count
                        let its: StatementArguments = ["ord": own.count + place, "device": deviceId, "ts": ts, "rr": rrMs, "seq": seq]
                        try addEqual.execute(arguments: its)
                        let isNew = db.changesCount > 0
                        rr += isNew ? 1 : 0
                        if !isNew { try setPlace.execute(arguments: its) }
                        if isNew || db.changesCount > 0 { changedAnalysisTimestamps.insert(ts) }
                    }
                }
                // #2371: mark the strap's 500 ms fill beats in this batch's window. The batch's heart rate
                // was written above, so the same-second rate the rule reads is already on disk. Only a batch
                // that carries a 500 ms WHOOP 5 beat pays for the statement. Android runs the same statement
                // from `WhoopRepository.insertWithinTransaction`.
                let fillTs = (hotRows == nil ? streams.rr : []).filter {
                    $0.rrMs == 500 && ($0.srcChannel == .whoop5Historical || $0.srcChannel == .whoop5Standard)
                }.map(\.ts)
                if let fromTs = fillTs.min(), let toTs = fillTs.max() {
                    try Self.flagRr(db, sql: Self.whoop5RrFillFlagSQL, deviceId: deviceId,
                                    fromTs: fromTs, toTs: toTs, changed: &changedAnalysisTimestamps)
                }
                // FIX-1: the 333 / 2,400 ms saturation sentinels, under the same rule and the same gate.
                let sentinelTs = (hotRows == nil ? streams.rr : []).filter {
                    WhoopStore.whoop5RrSentinelValues.contains($0.rrMs)
                        && ($0.srcChannel == .whoop5Historical || $0.srcChannel == .whoop5Standard)
                }.map(\.ts)
                if let fromTs = sentinelTs.min(), let toTs = sentinelTs.max() {
                    try Self.flagRr(db, sql: Self.whoop5RrSentinelFlagSQL, deviceId: deviceId,
                                    fromTs: fromTs, toTs: toTs, changed: &changedAnalysisTimestamps)
                }
            }
            // The seconds of battery levels whose event is here already.
            var levelsElsewhere = Set<Int>()
            if !streams.events.isEmpty {
                let stmt = try db.cachedStatement(sql: """
                    INSERT INTO event (deviceId, ts, kind, payloadJSON) VALUES (?, ?, ?, ?)
                    ON CONFLICT(deviceId, ts, kind) DO NOTHING
                    """)
                let elsewhere = try Self.storedElsewhere(streams.events, deviceId: deviceId, in: db)
                levelsElsewhere = Set(elsewhere.map { streams.events[$0] }.filter { $0.kind == BatterySample.eventKind }.map(\.ts))
                for (place, e) in streams.events.enumerated() where !elsewhere.contains(place) {
                    if e.kind == BatterySample.eventKind { levelsElsewhere.remove(e.ts) }
                    var payload = e.payload
                    // The table has no column for it. Without the word it is the strap's own time.
                    if e.strapTs != nil { payload["ts_source"] = .string(clock.wireTag(clockAdjusted: true)) }
                    let json = try WhoopStore.encodePayload(payload)
                    try stmt.execute(arguments: [deviceId, e.ts, e.kind, json])
                    let changed = db.changesCount
                    ev += changed
                    if changed > 0 { changedAnalysisTimestamps.insert(e.ts) }
                }
            }
            if !streams.battery.isEmpty {
                let stmt = try db.cachedStatement(sql: """
                    INSERT INTO battery (deviceId, ts, soc, mv, charging, source, normalizedPct)
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT(deviceId, ts, source) DO NOTHING
                    """)
                for b in streams.battery {
                    let source = b.source ?? BatterySample.sourceUnknown
                    // It stands with its event, at that one's time.
                    if source == BatterySample.sourceEvent, levelsElsewhere.contains(b.ts) { continue }
                    let soc = b.soc.flatMap { $0.isFinite ? $0 : nil }
                    try stmt.execute(arguments: [deviceId, b.ts, soc, b.mv, b.charging, source,
                                                 BatterySample.normalizedPct(soc)])
                    bat += db.changesCount
                }
            }
            if !streams.spo2.isEmpty {
                let stmt = try db.cachedStatement(sql: """
                    INSERT INTO spo2Sample (deviceId, ts, red, ir, synced) VALUES (?, ?, ?, ?, ?)
                    ON CONFLICT(deviceId, ts) DO NOTHING
                    """)
                for (index, s) in streams.spo2.enumerated() {
                    try stmt.execute(arguments: [deviceId, s.ts, s.red, s.ir, hotRows?.spo2[index] ?? 0])
                    let changed = db.changesCount
                    rowids?["spo2Samples", default: []].append(changed > 0 ? db.lastInsertedRowID : -1)
                    spo2 += changed
                    if changed > 0 { changedAnalysisTimestamps.insert(s.ts) }
                }
            }
            // `aux1Raw`/`aux2Raw` (v31) are the two auxiliary thermal channels riding the same v18 record
            // as the primary reading. nil (a WHOOP 4.0, or a byte that failed the decoder's thermal gate)
            // stores SQL NULL, so an absent channel stays absent.
            if !streams.skinTemp.isEmpty {
                let stmt = try db.cachedStatement(sql: """
                    INSERT INTO skinTempSample (deviceId, ts, raw, aux1Raw, aux2Raw, synced) VALUES (?, ?, ?, ?, ?, ?)
                    ON CONFLICT(deviceId, ts) DO NOTHING
                    """)
                for (index, s) in streams.skinTemp.enumerated() {
                    if let hour = try cold?.hour(db, deviceId: deviceId, ts: s.ts),
                       try !hour.hasHotSample(db, deviceId: deviceId, table: .skinTempSample, ts: s.ts) {
                        hour.skin.append(ColdSkinTempRow(ts: Int64(s.ts), raw: Int64(s.raw),
                                                         aux1Raw: s.aux1Raw.map(Int64.init), aux2Raw: s.aux2Raw.map(Int64.init)))
                        continue
                    }
                    try stmt.execute(arguments: [deviceId, s.ts, s.raw, s.aux1Raw, s.aux2Raw, hotRows?.skinTemp[index] ?? 0])
                    let changed = db.changesCount
                    rowids?["skinTempSamples", default: []].append(changed > 0 ? db.lastInsertedRowID : -1)
                    skin += changed
                    if changed > 0 { changedAnalysisTimestamps.insert(s.ts) }
                }
            }
            if !streams.resp.isEmpty {
                let stmt = try db.cachedStatement(sql: """
                    INSERT INTO respSample (deviceId, ts, raw) VALUES (?, ?, ?)
                    ON CONFLICT(deviceId, ts) DO NOTHING
                    """)
                for s in streams.resp {
                    try stmt.execute(arguments: [deviceId, s.ts, s.raw])
                    let changed = db.changesCount
                    resp += changed
                    if changed > 0 { changedAnalysisTimestamps.insert(s.ts) }
                }
            }
            // `dynAccel` (v31) is the strap's OWN gravity-removed motion magnitude for the same second —
            // stored BESIDE the vector, never in place of it, and read by nothing. nil (a WHOOP 4.0, or an
            // f32 outside the decoder's [0, 8] g gate) stores SQL NULL.
            if !streams.gravity.isEmpty {
                let stmt = try db.cachedStatement(sql: """
                    INSERT INTO gravitySample (deviceId, ts, x, y, z, dynAccel, synced) VALUES (?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT(deviceId, ts) DO NOTHING
                    """)
                for (index, s) in streams.gravity.enumerated() {
                    if let hour = try cold?.hour(db, deviceId: deviceId, ts: s.ts),
                       try !hour.hasHotSample(db, deviceId: deviceId, table: .gravitySample, ts: s.ts) {
                        hour.gravity.append(ColdGravityRow(ts: Int64(s.ts), x: s.x, y: s.y, z: s.z, dynAccel: s.dynAccel))
                        continue
                    }
                    try stmt.execute(arguments: [deviceId, s.ts, s.x, s.y, s.z, s.dynAccel, hotRows?.gravity[index] ?? 0])
                    let changed = db.changesCount
                    rowids?["gravitySamples", default: []].append(changed > 0 ? db.lastInsertedRowID : -1)
                    grav += changed
                    if changed > 0 { changedAnalysisTimestamps.insert(s.ts) }
                }
            }
            // WHOOP5 step counter (#78). Persist-only, the count is not surfaced in the return tuple
            // (no consumer reads it; keeping the 8-field tuple avoids touching any caller/test).
            // `activityClass` (#316, v19 column) is the @63 activity-class enum (0=still/1=walk/2=run) the
            // decoder already carries on each StepSample; it was dropped here before v19. Bound as `s.activityClass`
            //, nil (the byte was 0xFF/invalid/absent) stores SQL NULL, so an absent class stays absent.
            if !streams.steps.isEmpty {
                let stmt = try db.cachedStatement(sql: """
                    INSERT INTO stepSample (deviceId, ts, counter, activityClass) VALUES (?, ?, ?, ?)
                    ON CONFLICT(deviceId, ts) DO NOTHING
                    """)
                for s in streams.steps {
                    if let hour = try cold?.hour(db, deviceId: deviceId, ts: s.ts),
                       try !hour.hasHotSample(db, deviceId: deviceId, table: .stepSample, ts: s.ts) {
                        hour.steps.append(ColdStepRow(ts: Int64(s.ts), counter: Int64(s.counter),
                                                      activityClass: s.activityClass.map(Int64.init)))
                        continue
                    }
                    try stmt.execute(arguments: [deviceId, s.ts, s.counter, s.activityClass])
                    if db.changesCount > 0 {
                        insertedStepTimestamps.append(s.ts)
                        changedAnalysisTimestamps.insert(s.ts)
                    }
                }
            }
            // Band sleep_state (#175). Persist-only, same as steps — the strap's OWN @81 high-nibble state
            // (0 wake/1 still/2 asleep/3 up), decoded and streamed but dropped at storage until now. Keyed by
            // (deviceId, ts); ON CONFLICT DO NOTHING keeps the first-seen state for a second so a re-sync is
            // idempotent. The raw 0-3 code is stored verbatim — a strap that never reports it inserts nothing.
            // `rawByte` (v31) is the WHOLE @81 byte; `state` remains exactly its high nibble, so every
            // existing #175 consumer is bit-identical. nil stores SQL NULL.
            if !streams.sleepState.isEmpty {
                let stmt = try db.cachedStatement(sql: """
                    INSERT INTO sleepStateSample (deviceId, ts, state, rawByte) VALUES (?, ?, ?, ?)
                    ON CONFLICT(deviceId, ts) DO NOTHING
                    """)
                for s in streams.sleepState {
                    if let hour = try cold?.hour(db, deviceId: deviceId, ts: s.ts),
                       try !hour.hasHotSample(db, deviceId: deviceId, table: .sleepStateSample, ts: s.ts) {
                        hour.sleep.append(ColdSleepStateRow(ts: Int64(s.ts), state: Int64(s.state), rawByte: s.rawByte.map(Int64.init)))
                        continue
                    }
                    try stmt.execute(arguments: [deviceId, s.ts, s.state, s.rawByte])
                    if db.changesCount > 0 { changedAnalysisTimestamps.insert(s.ts) }
                }
            }
            // PPG-derived HR from the v26 optical buffer (#156). Persist-only, same as steps, the count
            // is not added to the 8-field return tuple (the Backfiller call site reads that tuple by name;
            // extending it would ripple), so it is inserted without being counted. ON CONFLICT DO NOTHING
            // keeps the FIRST estimate for a second; the measured hrSample is never touched here.
            if !streams.ppgHr.isEmpty {
                let stmt = try db.cachedStatement(sql: """
                    INSERT INTO ppgHrSample (deviceId, ts, bpm, conf) VALUES (?, ?, ?, ?)
                    ON CONFLICT(deviceId, ts) DO NOTHING
                    """)
                for s in streams.ppgHr {
                    try stmt.execute(arguments: [deviceId, s.ts, s.bpm, s.conf])
                    if db.changesCount > 0 { changedAnalysisTimestamps.insert(s.ts) }
                }
            }
            // RAW v26 optical PPG waveform (#156 follow-up) — the samples `ppgHr` above is derived FROM.
            // Persist-only, same as steps/sleepState/ppgHr: not added to the 8-field return tuple. ON
            // CONFLICT DO NOTHING keeps the FIRST-seen waveform for a second, matching every other
            // per-second stream's dedupe rule. Packed into one compact BLOB per row (see
            // `packPpgSamples`) rather than 24 scalar rows, so this insert is O(records), not O(samples).
            if !streams.ppgWaveform.isEmpty {
                let stmt = try db.cachedStatement(sql: """
                    INSERT INTO ppgWaveformSample (deviceId, ts, samples, burstIndex, baseCode)
                    VALUES (?, ?, ?, ?, ?)
                    ON CONFLICT(deviceId, ts) DO NOTHING
                    """)
                for s in streams.ppgWaveform {
                    try stmt.execute(arguments: [deviceId, s.ts, WhoopStore.packPpgSamples(s.samples),
                                                 s.burstIndex, s.baseCode])
                    ppgWaveformWritten += db.changesCount
                }
            }
            // Flash-banked MG ECG records (#2847), one row per strap-second of a reading, holding the
            // record's inner bytes verbatim. Persist-only like the three streams above: not added to the
            // 8-field return tuple, whose shape eleven call sites depend on.
            //
            // The length is ASSERTED rather than trusted. `parseR16` refuses a record of any other
            // length, so a row that is not `r16InnerLength` bytes could only come from a caller that
            // built the sample by hand, and a short blob would read back as a record the decoder rejects
            // for the rest of that row's life. Skipping it keeps the table's one structural invariant
            // true for every row in it.
            if !streams.ecgWaveform.isEmpty {
                let stmt = try db.cachedStatement(sql: """
                    INSERT INTO ecgWaveformSample (deviceId, ts, sequence, record)
                    VALUES (?, ?, ?, ?)
                    ON CONFLICT(deviceId, ts, sequence) DO NOTHING
                    """)
                for s in streams.ecgWaveform {
                    guard s.record.count == Whoop5Ecg.r16InnerLength else { continue }
                    try stmt.execute(arguments: [deviceId, s.ts, s.sequence, Data(s.record)])
                    ecgWaveformWritten += db.changesCount
                }
            }
            // Every remaining v18 slot (v31), one compact blob per strap-second. Persist-only, same as
            // steps/sleepState/ppgHr/ppgWaveform: not added to the 8-field return tuple. A sample whose
            // slots are all absent packs to empty and is SKIPPED rather than banking a meaningless row —
            // which is also what keeps a WHOOP 4.0 offload from writing here at all.
            if !streams.v18Aux.isEmpty {
                let stmt = try db.cachedStatement(sql: """
                    INSERT INTO v18AuxSample (deviceId, ts, fields) VALUES (?, ?, ?)
                    ON CONFLICT(deviceId, ts) DO NOTHING
                    """)
                for s in streams.v18Aux {
                    let blob = V18AuxCodec.pack(s)
                    if blob.isEmpty { continue }
                    try stmt.execute(arguments: [deviceId, s.ts, blob])
                    let changed = db.changesCount
                    v18Written += changed
                    if changed > 0 { changedAnalysisTimestamps.insert(s.ts) }
                }
            }
            if let cold {
                for hour in cold.hours.values where hour.hasWrites {
                    let stored = hour.stored
                    let merged = try Self.mergeIngestHour(db, deviceId: deviceId, hour: hour,
                                                          changed: &changedAnalysisTimestamps)
                    guard merged != stored else { continue }
                    let encoded = try ColdBlockCodec.encode(merged)
                    guard try ColdBlockCodec.decode(encoded.payload, expectedSha256: encoded.sha256) == merged else {
                        throw ColdBlockCodecError.roundTripMismatch
                    }
                    try db.execute(sql: """
                        UPDATE coldHourBlock SET sampleCount = ?, rrCount = ?, payload = ?, sha256 = ?
                        WHERE deviceId = ? AND hourTs = ?
                        """, arguments: [merged.sampleCount, merged.rrCount, encoded.payload, encoded.sha256,
                                         deviceId, stored.hourTs])
                    if merged.steps.count != stored.steps.count {
                        let oldTimestamps = Set(stored.steps.map(\.ts))
                        for step in merged.steps where !oldTimestamps.contains(step.ts) {
                            insertedStepTimestamps.append(Int(step.ts))
                        }
                    }
                    hr += merged.hr.count - stored.hr.count
                    coldChanged = true
                    changedAnalysisTimestamps.insert(Int(stored.hourTs))
                }
            }
            if hr > 0, deviceId == "my-whoop" || deviceId.hasPrefix("whoop-"),
               let first = streams.hr.lazy.map(\.ts).min(), let last = streams.hr.lazy.map(\.ts).max() {
                try Self.enqueueHealthExport(db, kind: "heartRate", fromTs: first, toTs: last)
            }
            if let session = atomic?.liveSession {
                try Self.writeIngestLiveSession(db, deviceId: deviceId, row: session)
            }
            for (stream, count, threshold, retention, requested) in [
                (RetainedStream.ppg, ppgWaveformWritten, ppgWaveformPruneEveryRows, ppgWaveformRetentionRows, explicit?.ppg),
                (.ecg, ecgWaveformWritten, ecgWaveformPruneEveryRows, ecgWaveformRetentionRows, explicit?.ecg),
                (.v18Aux, v18Written, v18AuxPruneEveryRows, v18AuxRetentionRows, explicit?.v18Aux)
            ] {
                if let requested {
                    try stream.sweep(db, deviceId: deviceId, keep: requested, nowMs: clockNowMs(),
                                     changed: &changedAnalysisTimestamps)
                } else if count > 0, retention > 0 {
                    try stream.accrue(db, deviceId: deviceId, count: count, threshold: threshold, retention: retention)
                }
            }
            // Stamp only REAL scoring-input changes. A duplicate/empty offload leaves both the global
            // gate and the per-UTC-day revisions unchanged, so it cannot trigger a redundant rescore.
            try WhoopStore.markAnalysisInputsChanged(db, deviceId: deviceId,
                                                     timestamps: changedAnalysisTimestamps)
            return ((hr, rr, ev, bat, spo2, skin, resp, grav), db.totalChangesCount != before, rowids)
        }
        if !insertedStepTimestamps.isEmpty {
            stepDataRevision.record(deviceId: deviceId, insertedTimestamps: insertedStepTimestamps)
        }
        if coldChanged { Self.invalidateColdSummaryCache() }
        if !streams.v18Aux.isEmpty || !streams.ppgWaveform.isEmpty || !streams.ecgWaveform.isEmpty {
            try resumeStreamPruning()
        }
        return (result, changed, rowids)
    }

    private static func flagRr(_ db: Database, sql: String, deviceId: String, fromTs: Int, toTs: Int,
                               changed: inout Set<Int>) throws {
        let cursor = try Int.fetchCursor(db, sql: sql + " RETURNING ts",
                                         arguments: ["deviceId": deviceId, "fromTs": fromTs, "toTs": toTs])
        while let ts = try cursor.next() { changed.insert(ts) }
    }

    private static func mergeIngestHour(_ db: Database, deviceId: String, hour: ColdStreamWrites.Hour,
                                        changed: inout Set<Int>) throws -> ColdHourBlock {
        let incoming = ColdHourBlock(hourTs: hour.stored.hourTs, hr: hour.hr, gravity: hour.gravity,
                                     skinTemp: hour.skin, sleepState: hour.sleep, steps: hour.steps, rr: hour.rr)
        let merged = try mergeColdBlocks(existing: hour.stored, incoming: incoming) { _, row in
            try db.execute(sql: """
                INSERT INTO hrSampleAlt (deviceId, ts, ts_source, bpm, recv_ms)
                VALUES (?, ?, ?, ?, ?) ON CONFLICT(deviceId, ts, ts_source) DO NOTHING
                """, arguments: [deviceId, row.ts, row.tsSource, row.bpm, row.recvMs])
            if db.changesCount > 0 { changed.insert(Int(row.ts)) }
        }
        let candidates = Set(hour.rr.lazy.filter { row in
            (row.srcChannel == 5 || row.srcChannel == 7) &&
                (row.rrMs == 500 || Self.whoop5RrSentinelValues.contains(Int(row.rrMs)))
        }.map(\.ts))
        guard !candidates.isEmpty else { return merged }
        let resting = Set(merged.hr.lazy.filter { $0.bpm < 100 && candidates.contains($0.ts) }.map(\.ts))
        guard !resting.isEmpty else { return merged }
        return ColdHourBlock(hourTs: merged.hourTs, hr: merged.hr, gravity: merged.gravity, skinTemp: merged.skinTemp,
                             sleepState: merged.sleepState, steps: merged.steps, rr: merged.rr.map { row in
            guard row.tsSuspect == nil, resting.contains(row.ts), row.srcChannel == 5 || row.srcChannel == 7,
                  row.rrMs == 500 || Self.whoop5RrSentinelValues.contains(Int(row.rrMs)) else { return row }
            return ColdRrRow(ts: row.ts, rrMs: row.rrMs, seq: row.seq, synced: row.synced, ord: row.ord,
                             srcChannel: row.srcChannel, tsSuspect: 1, transport: row.transport,
                             tsSource: row.tsSource, recvMs: row.recvMs)
        })
    }

    private static func writeIngestLiveSession(_ db: Database, deviceId: String, row: LiveSessionRow) throws {
        try db.execute(sql: """
            INSERT INTO liveSession
                (deviceId, startTs, endTs, chargeAtStart, floorBpm, ceilingBpm,
                 inBandSec, belowSec, aboveSec, pushCount, easeCount, hrSource)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(deviceId, startTs) DO UPDATE SET
                endTs = excluded.endTs, chargeAtStart = excluded.chargeAtStart,
                floorBpm = excluded.floorBpm, ceilingBpm = excluded.ceilingBpm,
                inBandSec = excluded.inBandSec, belowSec = excluded.belowSec, aboveSec = excluded.aboveSec,
                pushCount = excluded.pushCount, easeCount = excluded.easeCount, hrSource = excluded.hrSource
            WHERE (excluded.endTs IS NOT NULL OR liveSession.endTs IS NULL)
              AND (liveSession.endTs, liveSession.chargeAtStart, liveSession.floorBpm, liveSession.ceilingBpm,
                   liveSession.inBandSec, liveSession.belowSec, liveSession.aboveSec, liveSession.pushCount,
                   liveSession.easeCount, liveSession.hrSource)
              IS NOT (excluded.endTs, excluded.chargeAtStart, excluded.floorBpm, excluded.ceilingBpm,
                      excluded.inBandSec, excluded.belowSec, excluded.aboveSec, excluded.pushCount,
                      excluded.easeCount, excluded.hrSource)
            """, arguments: [deviceId, row.startTs, row.endTs, row.chargeAtStart, row.floorBpm, row.ceilingBpm,
                             row.inBandSec, row.belowSec, row.aboveSec, row.pushCount, row.easeCount, row.hrSource])
    }

    private enum RetainedStream: String, Sendable {
        case ppg, ecg, v18Aux

        func accrue(_ db: Database, deviceId: String, count: Int, threshold: Int, retention: Int) throws {
            try db.execute(sql: """
                        INSERT INTO streamPruneDebt(deviceId, stream, changedRows, threshold, retention)
                        VALUES (?, ?, ?, ?, ?)
                        ON CONFLICT(deviceId, stream) DO UPDATE SET
                            changedRows = changedRows + excluded.changedRows,
                            threshold = excluded.threshold, retention = excluded.retention
                        """, arguments: [deviceId, rawValue, count, max(1, threshold), retention])
        }

        // Debt disappears only in the same commit as its delete. ECG sequence breaks timestamp ties.
        func sweep(_ db: Database, deviceId: String, keep: Int, nowMs: Int64, changed: inout Set<Int>) throws {
            guard keep > 0 else { throw CoreStoreError.invalidArgument("Nonpositive stream retention") }
            switch self {
            case .v18Aux:
                let cursor = try Int.fetchCursor(db, sql: """
                    DELETE FROM v18AuxSample WHERE deviceId = ? AND ts < (
                        SELECT MIN(MAX(ts), ?) - ? FROM v18AuxSample WHERE deviceId = ?)
                    RETURNING ts
                    """, arguments: [deviceId, nowMs / 1000 + 3600, keep - 1, deviceId])
                while let ts = try cursor.next() { changed.insert(ts) }
            case .ppg, .ecg:
                let table = self == .ppg ? "ppgWaveformSample" : "ecgWaveformSample"
                let order = self == .ppg ? "ts DESC" : "ts DESC, sequence DESC"
                try db.execute(sql: """
                    DELETE FROM \(table) WHERE rowid IN (
                        SELECT rowid FROM \(table) WHERE deviceId = ? ORDER BY \(order) LIMIT -1 OFFSET ?)
                    """, arguments: [deviceId, keep])
            }
            try db.execute(sql: "DELETE FROM streamPruneDebt WHERE deviceId = ? AND stream = ?",
                           arguments: [deviceId, rawValue])
        }
    }

    private func hasDueStreamDebt() throws -> Bool {
        try syncRead { db in
            try Bool.fetchOne(db, sql: "SELECT EXISTS(SELECT 1 FROM streamPruneDebt WHERE changedRows >= threshold)") == true
        }
    }

    func resumeStreamPruning() throws {
        do {
            guard try hasDueStreamDebt() else { return }
            _ = try checkpointAndResume()
        } catch CoreStoreError.busy, CoreStoreError.insufficientSpace {
            // Ingest already committed. Keep the debt queued for a later sweep.
            return
        }
    }

    package func requireRetentionCheckpoint() throws {
        try Task.checkCancellation()
        if case .deferredBusy = try checkpointAndResume(drain: false) {
            throw CoreStoreError.busy("Reader holds the stream checkpoint")
        }
        try checkPruneSpace()
    }

    private func checkPruneSpace() throws {
        let path = dbWriter.path
        guard !path.isEmpty, path != ":memory:", !path.hasPrefix("file::memory:") else { return }
        let pageSize = try syncRead { try Int64.fetchOne($0, sql: "PRAGMA page_size") ?? 4096 }
        // A fresh WAL needs at least one frame, its header and the database page.
        guard let free = Self.defaultVolumeCapacity(for: path).availableBytes, free >= pageSize + 56 else {
            throw CoreStoreError.insufficientSpace("No room for a retention WAL frame")
        }
    }

    func drainStreamDebtAfterCheckpoint() throws -> Bool {
        guard try hasDueStreamDebt() else { return false }
        try checkPruneSpace()
        let now = clockNowMs()
        try durableWrite { db in
            let due = try Row.fetchAll(db, sql: """
                SELECT deviceId, stream, retention FROM streamPruneDebt WHERE changedRows >= threshold
                """)
            var changed: [String: Set<Int>] = [:]
            for row in due {
                try Task.checkCancellation()
                let device: String = row["deviceId"]
                guard let stream = RetainedStream(rawValue: row["stream"]) else {
                    throw CoreStoreError.corrupt("Unknown stream in retention debt")
                }
                try stream.sweep(db, deviceId: device, keep: row["retention"], nowMs: now,
                                 changed: &changed[device, default: []])
            }
            for (device, timestamps) in changed {
                try Self.markAnalysisInputsChanged(db, deviceId: device, timestamps: timestamps)
            }
        }
        return true
    }

    // MARK: - Test helpers

    public nonisolated func storageStats_rowCountsForTest() async throws
        -> (hr: Int, rr: Int, events: Int, battery: Int,
            spo2: Int, skinTemp: Int, resp: Int, gravity: Int) {
        // Bind each count to its own `let` before assembling the tuple. Returning the whole tuple of
        // inline `try Int.fetchOne(...) ?? 0` expressions made Swift's type-checker time out on some
        // toolchains/machines (reported by a contributor building locally); splitting it is
        // behaviour-identical and trivial to type-check.
        try await asyncRead { db in
            let hr = try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM hrSample") ?? 0
            let rr = try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM rrInterval") ?? 0
            let events = try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM event") ?? 0
            let battery = try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM battery") ?? 0
            let spo2 = try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM spo2Sample") ?? 0
            let skinTemp = try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM skinTempSample") ?? 0
            let resp = try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM respSample") ?? 0
            let gravity = try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM gravitySample") ?? 0
            return (hr, rr, events, battery, spo2, skinTemp, resp, gravity)
        }
    }

    public nonisolated func stepCountForTest() async throws -> Int {
        try await asyncRead { db in try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM stepSample") ?? 0 }
    }

    /// The strap's OWN banked band sleep_state samples (#175) in `[from, to]` for one device, ascending by
    /// ts. Each `(ts, state)` is the raw @81 high-nibble code (0 wake/1 still/2 asleep/3 up) carried
    /// verbatim off the offload stream. Empty when the strap never reported it (a WHOOP 4.0, or a not-yet-
    /// offloaded window). Feeds the Deep Timeline band-state track and the per-session grid the H7 guard reads.
    public nonisolated func sleepStateSamples(deviceId: String, from: Int, to: Int, limit: Int = 200_000) async throws
        -> [SleepStateSample] {
        try await asyncRead { db in
            let coldBlocks = try Self.fetchColdBlocks(db, deviceId: deviceId, from: from, to: to)
            if !coldBlocks.isEmpty {
                return try Self.hydrateSleepStateSamples(
                    db, deviceId: deviceId, from: from, to: to, limit: limit, coldBlocks: coldBlocks
                )
            }
            return try Row.fetchAll(db, sql: """
                SELECT ts, state, rawByte FROM sleepStateSample
                WHERE deviceId = ? AND ts >= ? AND ts <= ?
                ORDER BY ts LIMIT ?
                """, arguments: [deviceId, from, to, limit])
                // rawByte (v31) is the whole @81 byte; nil on any pre-v31 row. `state` is unchanged, so
                // the H7 guard and the Deep Timeline track see exactly what they saw before.
                .map { SleepStateSample(ts: $0["ts"], state: $0["state"], rawByte: $0["rawByte"]) }
        }
    }

    public nonisolated func sleepStateCountForTest() async throws -> Int {
        try await asyncRead { db in try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM sleepStateSample") ?? 0 }
    }

    /// The remaining 5/MG v18 per-second fields (v31) in `[from, to]` for one device, ascending by ts.
    /// Each row is one strap-second's slots, decoded from the compact blob by `V18AuxCodec`. Empty for a
    /// WHOOP 4.0 and for any window offloaded before v31. INSTRUMENTATION: no analytic calls this — it
    /// exists so the banked bytes are reachable for a census, and so the write path has a round-trip test.
    public nonisolated func v18AuxSamples(deviceId: String, from: Int, to: Int, limit: Int = 200_000) async throws
        -> [V18AuxSample] {
        try await asyncRead { db in
            try Row.fetchAll(db, sql: """
                SELECT ts, fields FROM v18AuxSample
                WHERE deviceId = ? AND ts >= ? AND ts <= ?
                ORDER BY ts LIMIT ?
                """, arguments: [deviceId, from, to, limit])
                .map { V18AuxCodec.unpack($0["fields"] ?? Data(), ts: $0["ts"]) }
        }
    }

    public nonisolated func v18AuxCountForTest() async throws -> Int {
        try await asyncRead { db in try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM v18AuxSample") ?? 0 }
    }

    public nonisolated func ppgHrCountForTest() async throws -> Int {
        try await asyncRead { db in try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM ppgHrSample") ?? 0 }
    }

    /// The RAW v26 optical PPG waveform (#156 follow-up), one record per second, in `[from, to]` for one
    /// device, ascending by ts. `samples` are the raw i16 ADC counts the strap sent, unpacked from the
    /// compact on-disk BLOB (`packPpgSamples`/`unpackPpgSamples`). Empty when the strap never emitted
    /// v26 (the WHOOP 4.0 / v18-only common case) or the window has no v26-heavy stretch.
    public nonisolated func ppgWaveformSamples(deviceId: String, from: Int, to: Int, limit: Int = 200_000) async throws
        -> [PpgWaveformSample] {
        try await asyncRead { db in
            try Row.fetchAll(db, sql: """
                SELECT ts, samples, burstIndex, baseCode FROM ppgWaveformSample
                WHERE deviceId = ? AND ts >= ? AND ts <= ?
                ORDER BY ts LIMIT ?
                """, arguments: [deviceId, from, to, limit])
                // #2019: baseCode is SELECTed explicitly. This projection names its columns, so a new one
                // is invisible to it until it is listed — the write would have banked the base and every
                // read would have handed back nil, which is the same answer a legacy row gives and would
                // have looked like the column doing nothing.
                .map { PpgWaveformSample(ts: $0["ts"],
                                         samples: WhoopStore.unpackPpgSamples($0["samples"]),
                                         burstIndex: $0["burstIndex"],
                                         baseCode: $0["baseCode"]) }
        }
    }

    public nonisolated func ppgWaveformCountForTest() async throws -> Int {
        try await asyncRead { db in try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM ppgWaveformSample") ?? 0 }
    }

    public nonisolated func deviceRowForTest(id: String) async throws -> (mac: String?, name: String?)? {
        try await asyncRead { db in
            guard let row = try Row.fetchOne(db,
                sql: "SELECT mac, name FROM device WHERE id = ?", arguments: [id]) else {
                return nil
            }
            return (row["mac"], row["name"])
        }
    }


    /// The stored `ord` values for one second, in read order. Test-only (#823).
    public nonisolated func rrOrdValuesForTest(deviceId: String, ts: Int) async throws -> [Int?] {
        try await asyncRead { db in
            try Row.fetchAll(db, sql: """
                SELECT ord FROM rrInterval WHERE deviceId = ? AND ts = ?
                ORDER BY ts ASC, ord ASC, rrMs ASC, seq ASC
                """, arguments: [deviceId, ts]).map { $0["ord"] }
        }
    }

    /// Every STORED R-R row for a device as `(rrMs, srcChannel)`, bypassing the scoring read's channel
    /// filter. Test-only (#1071): the fix is "filter at read, keep both channels on disk", and the only
    /// way to assert the second half is to look at the table itself rather than through `rrIntervals`.
    public nonisolated func rrRowsWithChannelForTest(deviceId: String) async throws -> [(rrMs: Int, srcChannel: Int?)] {
        try await asyncRead { db in
            try Row.fetchAll(db, sql: """
                SELECT rrMs, srcChannel FROM rrInterval WHERE deviceId = ?
                ORDER BY ts ASC, ord ASC, rrMs ASC, seq ASC
                """, arguments: [deviceId]).map { (rrMs: $0["rrMs"], srcChannel: $0["srcChannel"]) }
        }
    }

    /// Run the `v35-rr-future-quarantine` backfill predicate with an EXPLICIT `now` (the migration itself
    /// uses `strftime('%s','now')`; a test needs a fixed instant). Marks every stored R-R beat whose ts is
    /// after `nowSeconds`. Test-only (#1073).
    public func markFutureRrSuspectForTest(nowSeconds: Int) async throws {
        try syncWrite { db in
            try db.execute(sql: "UPDATE rrInterval SET tsSuspect = 1 WHERE ts > ?", arguments: [nowSeconds])
        }
    }

    /// Every STORED R-R row for a device as `(ts, tsSuspect)`, bypassing the scoring read's filter — so a
    /// test can assert which rows were quarantined AND that none were deleted. Test-only (#1073).
    public nonisolated func rrSuspectRowsForTest(deviceId: String) async throws -> [(ts: Int, tsSuspect: Int?)] {
        try await asyncRead { db in
            try Row.fetchAll(db, sql: """
                SELECT ts, tsSuspect FROM rrInterval WHERE deviceId = ? ORDER BY ts ASC
                """, arguments: [deviceId]).map { (ts: $0["ts"], tsSuspect: $0["tsSuspect"]) }
        }
    }
}

package struct StoreHrSample: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let ts: Int
    package let bpm: Int
    package let synced: Int
    package let recvMs: Int64?
}

package struct InsertHrRequest: Decodable, Sendable, Equatable {
    package let rows: [StoreHrSample]
    package let clock: WriteClock
    package let recvMs: [Int64?]?
    package let clockAdjusted: [Bool]?
}

package struct StoreRrInterval: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let ts: Int
    package let rrMs: Int
    package let seq: Int
    package let synced: Int
    package let ord: Int?
    package let srcChannel: Int?
    package let tsSuspect: Int?
}

package struct InsertRrRequest: Decodable, Sendable, Equatable {
    package let rows: [StoreRrInterval]
    package let clock: WriteClock
    package let recvMs: [Int64?]?
    package let clockAdjusted: [Bool]?
}

package struct StoreEventRow: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let ts: Int
    package let kind: String
    package let payloadJSON: String
    package let synced: Int
}

package struct InsertEventsRequest: Decodable, Sendable, Equatable {
    package let rows: [StoreEventRow]
}

package struct StoreBatterySample: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let ts: Int
    package let soc: Double?
    package let mv: Int?
    package let synced: Int
    package let charging: Bool?
    package let source: String
    package let normalizedPct: Double?
}

package struct InsertBatteryRequest: Decodable, Sendable, Equatable {
    package let rows: [StoreBatterySample]
}

package struct StoreSpo2Sample: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let ts: Int
    package let red: Int
    package let ir: Int
    package let synced: Int
}

package struct InsertSpo2Request: Decodable, Sendable, Equatable {
    package let rows: [StoreSpo2Sample]
}

package struct StoreSkinTempSample: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let ts: Int
    package let raw: Int
    package let synced: Int
    package let aux1Raw: Int?
    package let aux2Raw: Int?
}

package struct InsertSkinTempRequest: Decodable, Sendable, Equatable {
    package let rows: [StoreSkinTempSample]
}

package struct StoreStepSample: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let ts: Int
    package let counter: Int
    package let activityClass: Int?
    package let synced: Int
}

package struct InsertStepsRequest: Decodable, Sendable, Equatable {
    package let rows: [StoreStepSample]
}

package struct StoreSleepStateSampleEntity: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let ts: Int
    package let state: Int
    package let rawByte: Int?
}

package struct InsertSleepStateRequest: Decodable, Sendable, Equatable {
    package let rows: [StoreSleepStateSampleEntity]
}

package struct StoreRespSample: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let ts: Int
    package let raw: Int
    package let synced: Int
}

package struct InsertRespRequest: Decodable, Sendable, Equatable {
    package let rows: [StoreRespSample]
}

package struct StoreGravitySample: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let ts: Int
    package let x: Double
    package let y: Double
    package let z: Double
    package let synced: Int
    package let dynAccel: Double?
}

package struct InsertGravityRequest: Decodable, Sendable, Equatable {
    package let rows: [StoreGravitySample]
}

package struct StorePpgHrSample: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let ts: Int
    package let bpm: Int
    package let conf: Double
    package let synced: Int
}

package struct InsertPpgHrRequest: Decodable, Sendable, Equatable {
    package let rows: [StorePpgHrSample]
}

package struct StorePpgWaveformSampleEntity: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let ts: Int
    package let samples: Data
    package let burstIndex: Int?
    package let baseCode: Int?
}

package struct InsertPpgWaveformRequest: Decodable, Sendable, Equatable {
    package let rows: [StorePpgWaveformSampleEntity]
}

package struct StoreEcgWaveformSampleEntity: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let ts: Int
    package let sequence: Int
    package let record: Data
}

package struct InsertEcgWaveformRequest: Decodable, Sendable, Equatable {
    package let rows: [StoreEcgWaveformSampleEntity]
}

package struct StoreV18AuxSampleEntity: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let ts: Int
    package let fields: Data
}

package struct InsertV18AuxRequest: Decodable, Sendable, Equatable {
    package let rows: [StoreV18AuxSampleEntity]
}

package enum AdmittedStoreBatch: Sendable, Equatable {
    case hr(InsertHrRequest)
    case rr(InsertRrRequest)
    case events(InsertEventsRequest)
    case battery(InsertBatteryRequest)
    case spo2(InsertSpo2Request)
    case skinTemp(InsertSkinTempRequest)
    case steps(InsertStepsRequest)
    case sleepState(InsertSleepStateRequest)
    case resp(InsertRespRequest)
    case gravity(InsertGravityRequest)
    case ppgHr(InsertPpgHrRequest)
    case ppgWaveform(InsertPpgWaveformRequest)
    case ecgWaveform(InsertEcgWaveformRequest)
    case v18Aux(InsertV18AuxRequest)
}

package struct CommitReceipt: Sendable, Equatable {
    package let rowids: [Int64]
    package let changed: Bool
}

extension WhoopStore {
    // Android needs one rowid for every observation, including a -1 for each replay.
    // Resolve custody inside the same transaction as the inserts. Never truncate the
    // receipt or publish a partial chunk if a later row fails.
    package func commit(_ batch: AdmittedStoreBatch) async throws -> CommitReceipt {
        try Task.checkCancellation()
        var steps: [String: [Int]] = [:]
        var debt: [String: [RetainedStream: Int]] = [:]
        let receipt: CommitReceipt = try durableWrite { db in
            var didChange = false
            var changed: [String: Set<Int>] = [:]
            var heart: [String: ClosedRange<Int>] = [:]
            var result: [Int64] = []

            func write<RowType>(_ rows: [RowType], _ device: KeyPath<RowType, String>,
                                _ time: KeyPath<RowType, Int>, sql: String, scores: Bool = true,
                                stream: RetainedStream? = nil,
                                bind: (RowType, String, Int) throws -> StatementArguments) throws {
                let statement = try db.cachedStatement(sql: sql)
                result.reserveCapacity(rows.count)
                var owners: [String: String] = [:]
                for (index, row) in rows.enumerated() {
                    if index.isMultiple(of: 256) { try Task.checkCancellation() }
                    let id = row[keyPath: device], ts = row[keyPath: time]
                    guard !id.isEmpty, !id.utf8.contains(0), id == id.trimmingCharacters(in: .whitespacesAndNewlines),
                          (1...253_402_300_799).contains(ts) else {
                        throw CoreStoreError.invalidArgument("Invalid device or observation time")
                    }
                    // Paired and redirected ids are stable in this transaction. Only a
                    // deletion marker needs its cutoff checked for every observation.
                    if owners[id] == nil {
                        owners[id] = try DeviceRegistryStore.idNow(db, of: id, newest: Int.min)
                    }
                    guard let owner = try owners[id] ?? DeviceRegistryStore.idNow(db, of: id, newest: ts) else {
                        result.append(-1)
                        continue
                    }
                    try statement.execute(arguments: bind(row, owner, index))
                    let inserted = db.changesCount > 0
                    result.append(inserted ? db.lastInsertedRowID : -1)
                    if case let .hr(input) = batch {
                        if inserted {
                            let range = heart[owner] ?? ts...ts
                            heart[owner] = min(range.lowerBound, ts)...max(range.upperBound, ts)
                        } else {
                            let tag = input.clock.wireTag(clockAdjusted: input.clockAdjusted?[index] ?? false)
                            let sample = input.rows[index]
                            let alternate = try db.cachedStatement(sql: Self.alternateHeartSQL)
                            try alternate.execute(arguments: [owner, ts, tag, sample.bpm, input.recvMs?[index] ?? sample.recvMs,
                                                              owner, ts, tag])
                        }
                    }
                    guard db.changesCount > 0 else { continue }
                    didChange = true
                    if scores { changed[owner, default: []].insert(ts) }
                    if let stream { debt[owner, default: [:]][stream, default: 0] += 1 }
                    if case .steps = batch { steps[owner, default: []].append(ts) }
                }
            }

            func checkClock(_ count: Int, _ received: [Int64?]?, _ adjusted: [Bool]?) throws {
                guard (received?.count ?? count) == count, (adjusted?.count ?? count) == count else {
                    throw CoreStoreError.invalidArgument("Clock arrays do not match observation count")
                }
            }

            func validate(_ clock: WriteClock, _ received: Int64?) throws {
                guard received.map({ $0 > 0 }) ?? (clock != .phoneReceipt) else {
                    throw CoreStoreError.invalidArgument("Invalid receive time")
                }
            }

            switch batch {
            case .hr(let input):
                try checkClock(input.rows.count, input.recvMs, input.clockAdjusted)
                try write(input.rows, \.deviceId, \.ts, sql: Self.heartSQL) { row, id, index in
                    let received = input.recvMs?[index] ?? row.recvMs
                    try validate(input.clock, received)
                    guard row.bpm >= 0 else { throw CoreStoreError.invalidArgument("Negative bpm") }
                    let tag = input.clock.wireTag(clockAdjusted: input.clockAdjusted?[index] ?? false)
                    return [id, row.ts, row.bpm, tag, received, row.synced]
                }
            case .rr(let input):
                try checkClock(input.rows.count, input.recvMs, input.clockAdjusted)
                try write(input.rows, \.deviceId, \.ts, sql: Self.rrInsertSQL + "DO NOTHING") { row, id, index in
                    let received = input.recvMs?[index] ?? nil
                    try validate(input.clock, received)
                    guard row.rrMs > 0, row.seq >= 0,
                          row.srcChannel.map({ RRSourceChannel(rawValue: $0) != nil }) ?? true else {
                        throw CoreStoreError.invalidArgument("Invalid R-R observation")
                    }
                    let tag = input.clock.wireTag(clockAdjusted: input.clockAdjusted?[index] ?? false)
                    return [id, row.ts, row.rrMs, row.seq, row.ord, row.srcChannel, nil, tag, received, row.tsSuspect, row.synced]
                }
            case .events(let input):
                try write(input.rows, \.deviceId, \.ts, sql: """
                    INSERT INTO event (deviceId, ts, kind, payloadJSON, synced)
                    VALUES (?, ?, ?, ?, ?) ON CONFLICT DO NOTHING
                    """) { row, id, _ in
                    guard !row.kind.isEmpty else { throw CoreStoreError.invalidArgument("Invalid events") }
                    return [id, row.ts, row.kind, row.payloadJSON, row.synced]
                }
            case .battery(let input):
                try write(input.rows, \.deviceId, \.ts, sql: """
                    INSERT INTO battery (deviceId, ts, soc, mv, synced, charging, source, normalizedPct)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING
                    """, scores: false) { row, id, _ in
                    return [id, row.ts, row.soc, row.mv, row.synced, row.charging, row.source, BatterySample.normalizedPct(row.soc)]
                }
            case .spo2(let input):
                try write(input.rows, \.deviceId, \.ts, sql: """
                    INSERT INTO spo2Sample (deviceId, ts, red, ir, synced)
                    VALUES (?, ?, ?, ?, ?) ON CONFLICT DO NOTHING
                    """) { row, id, _ in
                    guard row.red >= 0, row.ir >= 0 else { throw CoreStoreError.invalidArgument("Invalid spo2") }
                    return [id, row.ts, row.red, row.ir, row.synced]
                }
            case .skinTemp(let input):
                try write(input.rows, \.deviceId, \.ts, sql: """
                    INSERT INTO skinTempSample (deviceId, ts, raw, synced, aux1Raw, aux2Raw)
                    VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING
                    """) { row, id, _ in
                    return [id, row.ts, row.raw, row.synced, row.aux1Raw, row.aux2Raw]
                }
            case .steps(let input):
                // Step and PPG-HR synced flags exist only in the legacy Room wire rows.
                try write(input.rows, \.deviceId, \.ts, sql: """
                    INSERT INTO stepSample (deviceId, ts, counter, activityClass)
                    VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING
                    """) { row, id, _ in
                    guard row.counter >= 0 else { throw CoreStoreError.invalidArgument("Invalid steps") }
                    return [id, row.ts, row.counter, row.activityClass]
                }
            case .sleepState(let input):
                try write(input.rows, \.deviceId, \.ts, sql: """
                    INSERT INTO sleepStateSample (deviceId, ts, state, rawByte)
                    VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING
                    """) { row, id, _ in
                    guard (0...3).contains(row.state) else { throw CoreStoreError.invalidArgument("Invalid sleepState") }
                    return [id, row.ts, row.state, row.rawByte]
                }
            case .resp(let input):
                try write(input.rows, \.deviceId, \.ts, sql: """
                    INSERT INTO respSample (deviceId, ts, raw, synced)
                    VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING
                    """) { row, id, _ in
                    return [id, row.ts, row.raw, row.synced]
                }
            case .gravity(let input):
                try write(input.rows, \.deviceId, \.ts, sql: """
                    INSERT INTO gravitySample (deviceId, ts, x, y, z, synced, dynAccel)
                    VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING
                    """) { row, id, _ in
                    return [id, row.ts, row.x, row.y, row.z, row.synced, row.dynAccel]
                }
            case .ppgHr(let input):
                try write(input.rows, \.deviceId, \.ts, sql: """
                    INSERT INTO ppgHrSample (deviceId, ts, bpm, conf)
                    VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING
                    """) { row, id, _ in
                    return [id, row.ts, row.bpm, row.conf]
                }
            case .ppgWaveform(let input):
                try write(input.rows, \.deviceId, \.ts, sql: """
                    INSERT INTO ppgWaveformSample (deviceId, ts, samples, burstIndex, baseCode)
                    VALUES (?, ?, ?, ?, ?) ON CONFLICT DO NOTHING
                    """, scores: false, stream: .ppg) { row, id, _ in
                    guard row.samples.count.isMultiple(of: 2) else { throw CoreStoreError.invalidArgument("Invalid ppgWaveform") }
                    return [id, row.ts, row.samples, row.burstIndex, row.baseCode]
                }
            case .ecgWaveform(let input):
                try write(input.rows, \.deviceId, \.ts, sql: """
                    INSERT INTO ecgWaveformSample (deviceId, ts, sequence, record)
                    VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING
                    """, scores: false, stream: .ecg) { row, id, _ in
                    guard row.record.count == Whoop5Ecg.r16InnerLength else { throw CoreStoreError.invalidArgument("Invalid ecgWaveform") }
                    return [id, row.ts, row.sequence, row.record]
                }
            case .v18Aux(let input):
                try write(input.rows, \.deviceId, \.ts, sql: """
                    INSERT INTO v18AuxSample (deviceId, ts, fields)
                    VALUES (?, ?, ?) ON CONFLICT DO NOTHING
                    """, stream: .v18Aux) { row, id, _ in
                    guard !row.fields.isEmpty else { throw CoreStoreError.invalidArgument("Invalid v18Aux") }
                    return [id, row.ts, row.fields]
                }
            }
            for (id, times) in changed {
                try Self.markAnalysisInputsChanged(db, deviceId: id, timestamps: times)
            }
            for (id, range) in heart where id == "my-whoop" || id.hasPrefix("whoop-") {
                try Self.enqueueHealthExport(db, kind: "heartRate", fromTs: range.lowerBound, toTs: range.upperBound)
            }
            for (id, streams) in debt {
                for (stream, count) in streams {
                    let policy: (Int, Int)
                    switch stream {
                    case .ppg: policy = (Self.ppgWaveformPruneEveryRows, Self.ppgWaveformRetentionRows)
                    case .ecg: policy = (Self.ecgWaveformPruneEveryRows, Self.ecgWaveformRetentionRows)
                    case .v18Aux: policy = (Self.v18AuxPruneEveryRows, Self.v18AuxRetentionRows)
                    }
                    try stream.accrue(db, deviceId: id, count: count, threshold: policy.0, retention: policy.1)
                }
            }
            try Task.checkCancellation()
            return CommitReceipt(rowids: result, changed: didChange)
        }
        for (id, stamps) in steps {
            stepDataRevision.record(deviceId: id, insertedTimestamps: stamps)
        }
        switch batch {
        case .ppgWaveform, .ecgWaveform, .v18Aux: try resumeStreamPruning()
        default: break
        }
        return receipt
    }
}

extension WhoopStore {
    package enum RrCorrection: Sendable, Equatable {
        case promote(ts: Int, ms: Int, seq: Int, ord: Int, source: RRSourceChannel)
        case fill(from: Int, to: Int)
        case sentinel(from: Int, to: Int)
    }

    package func correctRr(deviceId: String, correction: RrCorrection) throws -> Bool {
        try syncWrite { db in
            var changed: Set<Int> = []
            switch correction {
            case let .promote(ts, ms, seq, ord, source):
                guard ts > 0, ms > 0, seq >= 0, ord >= 0,
                      [.whoop4Historical, .whoop5Historical, .whoop5Standard].contains(source) else {
                    throw CoreStoreError.invalidArgument("Invalid beat promotion")
                }
                try db.execute(sql: source == .whoop4Historical ? Self.promoteFourSQL : Self.promoteFiveSQL,
                               arguments: ["device": deviceId, "ts": ts, "rr": ms, "seq": seq,
                                           "ord": ord, "source": source.rawValue])
                if db.changesCount > 0 { changed.insert(ts) }
            case let .fill(from, to), let .sentinel(from, to):
                guard from <= to else { throw CoreStoreError.invalidArgument("Reversed beat window") }
                let sql: String
                if case .fill = correction { sql = Self.whoop5RrFillFlagSQL }
                else { sql = Self.whoop5RrSentinelFlagSQL }
                try Self.flagRr(db, sql: sql, deviceId: deviceId, fromTs: from, toTs: to, changed: &changed)
            }
            try Self.markAnalysisInputsChanged(db, deviceId: deviceId, timestamps: changed)
            return !changed.isEmpty
        }
    }

    package enum TimedTable: String, Sendable, Equatable {
        case hrSample, hrSampleAlt, ppgHrSample, rrInterval, skinTempSample, stepSample
        case respSample, gravitySample, spo2Sample, sleepStateSample, ppgWaveformSample
        case ecgWaveformSample, v18AuxSample, event, battery, sleepSession
    }

    package func pruneOutside(_ table: TimedTable, from: Int, to: Int) throws -> Int {
        guard from <= to, from >= 0, to <= 253_402_300_799 else {
            throw CoreStoreError.invalidArgument("Invalid retention window")
        }
        try requireRetentionCheckpoint()
        var cold = 0
        let removed = try durableWrite { db in
            var changed: [String: Set<Int>] = [:]
            func remove(_ sql: String, _ column: String, _ args: StatementArguments) throws -> Int {
                let cursor = try Row.fetchCursor(db, sql: sql + " RETURNING deviceId, \(column)", arguments: args)
                var count = 0
                while let row = try cursor.next() {
                    if count.isMultiple(of: 256) { try Task.checkCancellation() }
                    count += 1
                    let ts: Int = row[1]
                    // Corrupt extreme timestamps still need removal without overflowing UTC flooring.
                    let bucket = Self.utcDay(max(ts, Int.min + 86_399))
                    changed[row[0], default: []].insert(bucket * 86_400)
                }
                return count
            }
            let hot: Int
            if table == .sleepSession {
                hot = try remove("DELETE FROM sleepSession WHERE startTs > ? OR (startTs < ? AND deviceId LIKE '%-noop')",
                                 "startTs", [to, from])
            } else {
                hot = try remove("DELETE FROM \(table.rawValue) WHERE ts < ? OR ts > ?", "ts", [from, to])
            }
            if table == .hrSample {
                cold = try remove("DELETE FROM coldHourBlock WHERE hourTs < ? OR hourTs > ?", "hourTs",
                                  [Self.floorHour(Int64(from)), Self.floorHour(Int64(to))])
            }
            if table != .battery && table != .ppgWaveformSample && table != .ecgWaveformSample {
                for (id, stamps) in changed { try Self.markAnalysisInputsChanged(db, deviceId: id, timestamps: stamps) }
            }
            return hot + cold
        }
        if cold > 0 { Self.invalidateColdSummaryCache() }
        return removed
    }

    package func pruneMetricDays(minDay: String, today: String) throws -> Int {
        guard minDay <= today else { throw CoreStoreError.invalidArgument("Reversed metric days") }
        try requireRetentionCheckpoint()
        return try durableWrite { db in
            let ids = try String.fetchAll(db, sql: """
                DELETE FROM dailyMetric WHERE day > ? OR (day < ? AND deviceId LIKE '%-noop') RETURNING deviceId
                """, arguments: [today, minDay])
            for id in Set(ids) { try Self.markAnalysisDeviceChanged(db, deviceId: id) }
            return ids.count
        }
    }
}
