import Foundation
import GRDB
import WhoopProtocol

extension WhoopStore {
    /// The WHOOP 5 channels that carry an explicit unit label on every beat, as a SQL list: labelled v18
    /// history (5) and labelled standard 0x2A37 (7). Type-40 live (6) is a labelling channel that standard
    /// BLE already covers beat for beat, so it does not count as the start of labelled history.
    static let labelledWhoop5Channels = "(5, 7)"

    /// #2371: marks the strap's 500 ms fill beats in one device's ts window. `insert` runs it after a batch
    /// that carries a 500 ms WHOOP 5 beat, once that batch's heart rate is on disk.
    ///
    /// A WHOOP 5/MG emits an exact 500 ms interval (120 bpm) as a filler at rest, on both scored
    /// transports: v18 history (5) and standard BLE (7). On one 5.0's backup (443,896 beats, 28 Sep 2026),
    /// split by the strap's own heart rate in the same second, 500 ms occurred 33-37 times as often as its
    /// neighbours (495-499, 501-505 ms) at 80-94 bpm, 3 times at 95-99, and no more often than them from
    /// 100 bpm up (1.7x on four beats at 100-104, none at 105-109, 1.0x at 110-124). Below 100 bpm a
    /// 500 ms beat would be at least 17% shorter than the mean interval of its second.
    ///
    /// The row is MARKED `tsSuspect = 1`, the flag every scoring read already filters (#1073), never
    /// deleted: it stays on disk, so the fill stays inspectable. A beat whose second has no heart rate is
    /// left alone, since nothing then says it is a fill. One literal, not a composition; upstream's Kotlin
    /// twin is `WHOOP5_RR_FILL_FLAG_SQL`.
    static let whoop5RrFillFlagSQL = "UPDATE rrInterval SET tsSuspect = 1 WHERE deviceId = :deviceId AND ts >= :fromTs AND ts <= :toTs AND rrMs = 500 AND srcChannel IN (5, 7) AND tsSuspect IS NULL AND EXISTS (SELECT 1 FROM hrSample h WHERE h.deviceId = rrInterval.deviceId AND h.ts = rrInterval.ts AND h.bpm < 100)"

    /// Marks every stored fill beat once, in `v74-rr-whoop5-fill` (upstream v47): the condition of
    /// `whoop5RrFillFlagSQL` over the whole table.
    static let whoop5RrFillMigrationSQL = "UPDATE rrInterval SET tsSuspect = 1 WHERE rrMs = 500 AND srcChannel IN (5, 7) AND tsSuspect IS NULL AND EXISTS (SELECT 1 FROM hrSample h WHERE h.deviceId = rrInterval.deviceId AND h.ts = rrInterval.ts AND h.bpm < 100)"

    /// The R-R values a WHOOP 5/MG clamps to at the ends of its range: 333 ms (180 bpm) and 2,400 ms (25 bpm).
    static let whoop5RrSentinelValues: Set<Int> = [333, 2400]

    /// FIX-1: marks the strap's saturation sentinels in one device's ts window, the same way and under the same
    /// conditions as `whoop5RrFillFlagSQL`. On one MG's real history, exact 333 ms (0.77% of beats) and
    /// 2,400 ms (0.17%) were the table's min and max and piled up far above their neighbours (334-340 and
    /// 2,390-2,399 held a few hundred beats between them), with a same-second strap heart rate median of
    /// 70-71 bpm and 99% under 100 bpm. A 333 ms beat at 70 bpm is a clamp, not a heartbeat. Marked, never
    /// deleted. Kotlin twin: `WHOOP5_RR_SENTINEL_FLAG_SQL`.
    static let whoop5RrSentinelFlagSQL = "UPDATE rrInterval SET tsSuspect = 1 WHERE deviceId = :deviceId AND ts >= :fromTs AND ts <= :toTs AND rrMs IN (333, 2400) AND srcChannel IN (5, 7) AND tsSuspect IS NULL AND EXISTS (SELECT 1 FROM hrSample h WHERE h.deviceId = rrInterval.deviceId AND h.ts = rrInterval.ts AND h.bpm < 100)"

    /// Marks every stored sentinel once, in `v94-rr-whoop5-sentinel`: `whoop5RrSentinelFlagSQL` over the whole
    /// table. Idempotent: a marked row no longer matches `tsSuspect IS NULL`.
    static let whoop5RrSentinelMigrationSQL = "UPDATE rrInterval SET tsSuspect = 1 WHERE rrMs IN (333, 2400) AND srcChannel IN (5, 7) AND tsSuspect IS NULL AND EXISTS (SELECT 1 FROM hrSample h WHERE h.deviceId = rrInterval.deviceId AND h.ts = rrInterval.ts AND h.bpm < 100)"

    /// FIX-1 for hours `compactColdHours` already moved into `coldHourBlock` (v93): the rule of
    /// `whoop5RrSentinelMigrationSQL`, applied to each block's beats with the block's own same-second heart rate
    /// (a complete hour moves with its heart rate). A changed block is re-encoded with the compaction's own
    /// round-trip and SHA-256 check, so a hot hour and a compacted hour give one answer. Idempotent: a marked
    /// beat no longer matches. Blocks of an unknown codec version are left alone (no reader can open them).
    static func markColdWhoop5RrSentinels(_ db: Database) throws {
        // Keys first, then one payload at a time: never every block in memory at once.
        let hours = try Row.fetchAll(db, sql: """
            SELECT deviceId, hourTs FROM coldHourBlock WHERE rrCount > 0 AND codecVersion = ?
            """, arguments: [ColdBlockCodec.currentVersion]).map { ($0["deviceId"] as String, $0["hourTs"] as Int64) }
        var changed = false
        for (deviceId, hourTs) in hours {
            guard let row = try Row.fetchOne(db, sql: """
                SELECT payload, sha256 FROM coldHourBlock WHERE deviceId = ? AND hourTs = ?
                """, arguments: [deviceId, hourTs]) else { continue }
            // A block that fails decode, SHA-256 or the round-trip is left exactly as it is: one bad hour keeps
            // today's behaviour (its sentinel unmarked) and can never stop the store from opening.
            guard let block = try? ColdBlockCodec.decode(row["payload"] as Data, expectedSha256: row["sha256"] as String)
            else { continue }
            let marked = markWhoop5RrSentinels(block)
            guard marked != block,
                  let encoded = try? ColdBlockCodec.encode(marked),
                  (try? ColdBlockCodec.decode(encoded.payload, expectedSha256: encoded.sha256)) == marked
            else { continue }
            try db.execute(sql: """
                UPDATE coldHourBlock SET payload = ?, sha256 = ? WHERE deviceId = ? AND hourTs = ?
                """, arguments: [encoded.payload, encoded.sha256, deviceId, hourTs])
            changed = true
        }
        if changed { invalidateColdSummaryCache() }
    }

    /// The sentinel rule on one decoded hour: an unmarked 333 / 2,400 ms beat on channel 5 or 7 whose second has a
    /// heart rate under 100 bpm becomes `tsSuspect = 1`. Every other field is kept.
    static func markWhoop5RrSentinels(_ block: ColdHourBlock) -> ColdHourBlock {
        let resting = Set(block.hr.filter { $0.bpm < 100 }.map(\.ts))
        func isSentinel(_ r: ColdRrRow) -> Bool {
            r.tsSuspect == nil && whoop5RrSentinelValues.contains(Int(r.rrMs))
                && (r.srcChannel == 5 || r.srcChannel == 7) && resting.contains(r.ts)
        }
        guard block.rr.contains(where: isSentinel) else { return block }
        return ColdHourBlock(
            hourTs: block.hourTs, hr: block.hr, gravity: block.gravity, skinTemp: block.skinTemp,
            sleepState: block.sleepState, steps: block.steps,
            rr: block.rr.map { r in
                isSentinel(r)
                    ? ColdRrRow(ts: r.ts, rrMs: r.rrMs, seq: r.seq, synced: r.synced, ord: r.ord,
                                srcChannel: r.srcChannel, tsSuspect: 1, transport: r.transport,
                                tsSource: r.tsSource, recvMs: r.recvMs)
                    : r
            }
        ).canonicalized()
    }

    /// The earliest beat this device has banked on a labelled channel, or nil when it has none.
    ///
    /// A DIAGNOSTIC fact, not a scoring gate: `rrIntervals` scores unlabelled beats too, per beat, wherever
    /// no labelled observation covers them (see `RRTransportReconciler`). Carries the same suspect-timestamp
    /// exclusion as the scoring read (#1073).
    public func firstLabelledWhoop5RRTimestamp(deviceId: String) async throws -> Int? {
        try syncRead { db in
            let hotMin = try Int.fetchOne(db, sql: """
                SELECT MIN(ts) FROM rrInterval
                WHERE deviceId = ? AND srcChannel IN \(Self.labelledWhoop5Channels)
                AND (tsSuspect IS NULL OR tsSuspect <> 1)
                """, arguments: [deviceId])
            let coldMin = try Self.earliestColdRrTs(
                db, deviceId: deviceId, labelledWhoop5Only: true, upperBound: hotMin
            )
            switch (hotMin, coldMin) {
            case let (h?, c?): return min(h, c)
            case let (h?, nil): return h
            case let (nil, c?): return c
            case (nil, nil): return nil
            }
        }
    }

    /// The earliest beat this device has banked AT ALL, labelled or not, or nil when it has none. Same
    /// shape and same suspect exclusion as the labelled read above.
    public func firstRecordedRRTimestamp(deviceId: String) async throws -> Int? {
        try syncRead { db in
            let hotMin = try Int.fetchOne(db, sql: """
                SELECT MIN(ts) FROM rrInterval
                WHERE deviceId = ? AND (tsSuspect IS NULL OR tsSuspect <> 1)
                """, arguments: [deviceId])
            let coldMin = try Self.earliestColdRrTs(
                db, deviceId: deviceId, labelledWhoop5Only: false, upperBound: hotMin
            )
            switch (hotMin, coldMin) {
            case let (h?, c?): return min(h, c)
            case let (h?, nil): return h
            case let (nil, c?): return c
            case (nil, nil): return nil
            }
        }
    }

    /// Shared by RR reads and consumers whose cached/union reads must obey the same owner policy.
    public func isWhoop5RRSource(deviceId: String, unlabelledAliasOfWhoop5: Bool = false) async throws -> Bool {
        try syncRead { try Self.isWhoop5RRSource(db: $0, deviceId: deviceId,
                                              unlabelledAliasOfWhoop5: unlabelledAliasOfWhoop5) }
    }

    static func isWhoop5RRSource(db: Database, deviceId: String,
                               unlabelledAliasOfWhoop5: Bool = false) throws -> Bool {
        try rrReadPolicy(db: db, deviceId: deviceId, unlabelledAliasOfWhoop5: unlabelledAliasOfWhoop5).whoop5
    }

    /// Resolves both WHOOP 5 strict RR transport precedence and whether the device could carry
    /// multi-channel Oura IBI rows in one `pairedDevice` lookup. Known WHOOP straps and non-Oura
    /// brands skip the `ouraHour` CTE completely.
    static func rrReadPolicy(db: Database, deviceId: String,
                             unlabelledAliasOfWhoop5: Bool = false) throws -> (whoop5: Bool, isOuraCandidate: Bool) {
        let row = try Row.fetchOne(db, sql: "SELECT model, brand FROM pairedDevice WHERE id = ?",
                                   arguments: [deviceId])
        let model: String? = row?["model"]
        let brand: String? = row?["brand"]
        // Only unknown identity needs wire evidence. Avoid scanning tagged rows for a known family.
        let knownFamily = DeviceFamily.confirmedRegistryFamily(model: model, brand: brand)
        let nonWhoop = brand.map { !$0.isEmpty && $0.lowercased() != "whoop" } ?? false
        var tagged = false
        if knownFamily == nil && !nonWhoop {
            tagged = try Bool.fetchOne(db, sql: """
                SELECT EXISTS(SELECT 1 FROM rrInterval WHERE deviceId = ? AND srcChannel IN (5, 6, 7))
                """, arguments: [deviceId]) ?? false
            if !tagged {
                tagged = try Self.hasColdWhoop5TaggedRr(db, deviceId: deviceId)
            }
            // Re-pairing can leave legacy rows under the canonical alias while callers still hold
            // that old ID. Resolve its active strap here so sleep edits and ordinary reads agree.
            // Physical owners and confirmed WHOOP 4 history never inherit another strap's policy.
            if !tagged && !unlabelledAliasOfWhoop5 && deviceId == "my-whoop",
               let active = try String.fetchOne(db, sql: DeviceRegistryStore.activeDeviceIdSQL),
               active != deviceId {
                tagged = try isWhoop5RRSource(db: db, deviceId: active)
            }
        }
        let whoop5 = Whoop5RR.usesCanonicalSource(model: model, brand: brand,
                                                  hasTaggedIntervals: tagged || unlabelledAliasOfWhoop5)
        let knownNonOuraBrand = brand.map { !$0.isEmpty && $0.lowercased() != "oura" } ?? false
        let isOuraCandidate = !whoop5 && knownFamily == nil && !knownNonOuraBrand
        return (whoop5: whoop5, isOuraCandidate: isOuraCandidate)
    }
}
