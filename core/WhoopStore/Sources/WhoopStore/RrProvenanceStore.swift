import GRDB
import WhoopProtocol

public struct RrSourceRead: Sendable {
    public enum Status: Equatable, Sendable {
        case complete
        case overflow
        case failed(String)
    }

    public struct Scan: Sendable {
        public fileprivate(set) var pageQueries = 0
        public fileprivate(set) var largestPage = 0
        public fileprivate(set) var hourlyRollups = 0
        public fileprivate(set) var queryPlans: [String: [String]] = [:]
    }

    public let deviceId: String
    public let intervals: [RRInterval]
    public let status: Status
    public var truncated: Bool { status != .complete }
    public fileprivate(set) var scan: Scan? = nil
}

extension WhoopStore {
    /// Pages over the stored beat key in one SQLite snapshot. Each complete transport segment
    /// is reconciled before it can contribute to an overflow receipt.
    public nonisolated func rrWithProvenance(deviceId: String, from: Int, to: Int, pageSize: Int = 4096,
                                             maxRows: Int? = nil, unlabelledAliasOfWhoop5: Bool = false,
                                             explainQueries: Bool = false) async -> RrSourceRead {
        guard from < to, from > Int.min + 3600, to < Int.max - 3600, pageSize > 0,
              maxRows.map({ $0 > 0 }) ?? true else {
            return .init(deviceId: deviceId, intervals: [], status: .failed("Invalid R-R read bounds"))
        }
        do {
            return try await asyncRead { db in
                let policy = try Self.rrReadPolicy(db: db, deviceId: deviceId,
                                                   unlabelledAliasOfWhoop5: unlabelledAliasOfWhoop5)
                let lower = RRTransportReconciler.segmentStart(from), upper = RRTransportReconciler.segmentEnd(to - 1)
                var output = RrSegmentCollector(window: from..<to, whoop5: policy.whoop5, limit: maxRows)
                var scan = RrSourceRead.Scan()
                let coldHours = try Int.fetchCursor(db, sql: """
                    SELECT hourTs FROM coldHourBlock
                    WHERE deviceId = ? AND hourTs BETWEEN ? AND ? ORDER BY hourTs
                    """, arguments: [deviceId, Self.floorHour(Int64(lower)), Self.floorHour(Int64(upper))])
                var next = lower
                while !output.overflow, let hour = try coldHours.next() {
                    if next < hour {
                        try Self.pageHotRr(db, deviceId: deviceId, lower: next, upper: hour - 1, pageSize: pageSize,
                                           isOura: policy.isOuraCandidate, output: &output, scan: &scan, explain: explainQueries)
                    }
                    if output.overflow { break }
                    let start = max(lower, hour), end = min(upper, hour + 3599)
                    let cold = try Self.fetchColdBlocks(db, deviceId: deviceId, from: start, to: end)
                    let hotCount = try Int.fetchOne(db, sql: """
                        SELECT COUNT(*) FROM rrInterval WHERE deviceId = ? AND ts BETWEEN ? AND ?
                        """, arguments: [deviceId, start, end]) ?? 0
                    // One hour at a time. The sum includes every candidate before hot/cold identity collapse.
                    let candidates = try Self.hydrateRrCandidateRows(db, deviceId: deviceId, fetchFrom: start, fetchTo: end,
                                                                      candidateLimit: hotCount + cold.reduce(0) { $0 + $1.rr.count },
                                                                      isOuraCandidate: policy.isOuraCandidate, coldBlocks: cold)
                    for beat in candidates {
                        output.append(beat)
                        if output.overflow { break }
                    }
                    next = end + 1
                }
                if !output.overflow, next <= upper {
                    try Self.pageHotRr(db, deviceId: deviceId, lower: next, upper: upper, pageSize: pageSize,
                                       isOura: policy.isOuraCandidate, output: &output, scan: &scan, explain: explainQueries)
                }
                output.finishSegment()
                return .init(deviceId: deviceId, intervals: output.intervals, status: output.overflow ? .overflow : .complete,
                             scan: explainQueries ? scan : nil)
            }
        } catch {
            return .init(deviceId: deviceId, intervals: [], status: .failed(error.localizedDescription))
        }
    }

    private nonisolated static func pageHotRr(_ db: Database, deviceId: String, lower: Int, upper: Int, pageSize: Int,
                                              isOura: Bool, output: inout RrSegmentCollector, scan: inout RrSourceRead.Scan,
                                              explain: Bool) throws {
        var preferGreen: [Int: Bool] = [:]
        if isOura {
            let groups = try Row.fetchCursor(db, sql: """
                SELECT ts / 3600 AS hour, SUM(srcChannel = 1) > SUM(srcChannel <> 1) AS green
                FROM rrInterval WHERE deviceId = ? AND ts BETWEEN ? AND ?
                AND srcChannel IN \(Self.scorableOuraChannels) AND (tsSuspect IS NULL OR tsSuspect <> 1)
                GROUP BY hour
                """, arguments: [deviceId, lower, upper])
            while let row = try groups.next() { preferGreen[row["hour"]] = row["green"] }
            scan.hourlyRollups += 1
        }

        var cursor: RRInterval?
        while !output.overflow {
            var page: [RrCandidate] = []
            if let cursor {
                // First exhaust the cursor second by the remaining parts of the index key.
                page = try rrPage(db, seek: .sameSecond, arguments: [deviceId, cursor.ts, cursor.rrMs, cursor.seq],
                                  limit: pageSize, scan: &scan, explain: explain)
            }
            if page.count < pageSize {
                let seek: RrSeek = cursor == nil ? .initial : .followingSeconds
                page += try rrPage(db, seek: seek, arguments: [deviceId, cursor?.ts ?? lower, upper],
                                   limit: pageSize - page.count, scan: &scan, explain: explain)
            }
            for candidate in page where candidate.isEligible {
                let beat = candidate.beat
                if let channel = beat.srcChannel, channel == .greenQuality || channel == .ibiAmplitude || channel == .ibiBare,
                   let green = preferGreen[beat.ts / 3600], (channel == .greenQuality) != green { continue }
                output.append(beat)
                if output.overflow { return }
            }
            guard page.count == pageSize else { break }
            cursor = page.last?.beat
        }
    }

    private enum RrSeek: String {
        case initial, sameSecond, followingSeconds
        var predicate: String {
            switch self {
            case .initial: "ts >= ? AND ts <= ?"
            case .sameSecond: "ts = ? AND (rrMs, seq) > (?, ?)"
            case .followingSeconds: "ts > ? AND ts <= ?"
            }
        }
    }

    private struct RrCandidate {
        let beat: RRInterval
        let isEligible: Bool
    }

    private nonisolated static func rrPage(_ db: Database, seek: RrSeek, arguments: StatementArguments,
                                           limit: Int, scan: inout RrSourceRead.Scan, explain: Bool) throws -> [RrCandidate] {
        // Read the indexed slice before filtering. Even a run of discarded rows moves the cursor and consumes
        // a bounded page, with no scan ahead for the next eligible beat.
        let sql = """
            SELECT ts, rrMs, seq, ord, srcChannel, transport, tsSuspect
            FROM rrInterval INDEXED BY sqlite_autoindex_rrInterval_1
            WHERE deviceId = ? AND \(seek.predicate)
            ORDER BY ts, rrMs, seq LIMIT ?
            """
        let args = arguments + [limit]
        if explain, scan.queryPlans[seek.rawValue] == nil {
            scan.queryPlans[seek.rawValue] = try Row.fetchAll(db, sql: "EXPLAIN QUERY PLAN " + sql, arguments: args)
                .map { $0["detail"] }
        }
        let rows = try Row.fetchAll(db, sql: sql, arguments: args).map { row in
            let rawChannel: Int? = row["srcChannel"]
            let beat = RRInterval(ts: row["ts"], rrMs: row["rrMs"],
                                  srcChannel: rawChannel.flatMap(RRSourceChannel.init(rawValue:)),
                                  transport: (row["transport"] as Int?).flatMap(RRTransport.init(rawValue:)),
                                  ord: row["ord"], seq: row["seq"])
            return RrCandidate(beat: beat, isEligible: (row["tsSuspect"] as Int?) != 1
                               && rawChannel != RRSourceChannel.spo2Ibi.rawValue)
        }
        scan.pageQueries += 1
        scan.largestPage = max(scan.largestPage, rows.count)
        return rows
    }
}

private struct RrSegmentCollector {
    let window: Range<Int>
    let whoop5: Bool
    let limit: Int?
    private(set) var intervals: [RRInterval] = []
    private(set) var overflow = false
    private var candidates: [RRInterval] = []
    // The ring redrain policy compares repeated runs up to two seconds apart, including across a segment edge.
    private var previousRingBeats: [RRInterval] = []

    init(window: Range<Int>, whoop5: Bool, limit: Int?) {
        self.window = window
        self.whoop5 = whoop5
        self.limit = limit
    }

    mutating func append(_ beat: RRInterval) {
        if let first = candidates.first, RRTransportReconciler.segment(first.ts) != RRTransportReconciler.segment(beat.ts) {
            finishSegment()
        }
        if !overflow { candidates.append(beat) }
    }

    mutating func finishSegment() {
        guard !overflow, !candidates.isEmpty else { return }
        defer { candidates.removeAll(keepingCapacity: true) }
        candidates.sort {
            ($0.ts, $0.ord ?? Int.min, $0.rrMs, $0.seq) < ($1.ts, $1.ord ?? Int.min, $1.rrMs, $1.seq)
        }
        var chosen = RRTransportReconciler.reconcile(candidates, whoop5: whoop5)
            .filter { window.contains($0.ts) }
        if chosen.contains(where: { $0.srcChannel?.isOura == true }), let last = chosen.last {
            let kept = OuraRedrainCollapse.withoutRedrainedRuns(previousRingBeats + chosen)
            chosen = Array(kept.dropFirst(previousRingBeats.count))
            previousRingBeats = Array(kept.reversed().prefix { $0.ts >= last.ts - 2 }
                .filter { $0.srcChannel?.isOura == true }.reversed())
        }
        if let limit, chosen.count > limit - intervals.count {
            intervals.append(contentsOf: chosen.prefix(limit - intervals.count))
            overflow = true
        } else {
            intervals.append(contentsOf: chosen)
        }
    }
}
