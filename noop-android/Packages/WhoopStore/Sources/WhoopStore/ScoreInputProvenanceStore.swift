import Foundation
import GRDB

/// Provenance for one persisted NOOP-computed score. `sourceId` normally names the input provider;
/// `vo2max_est` uses the estimator id because the method is the provenance users need for that series.
/// Natural key: (computed device namespace, day, metric key).
package struct ScoreInputProvenanceRow: Equatable, Codable, Sendable {
    package let day: String
    package let key: String
    package let sourceId: String

    package init(day: String, key: String, sourceId: String) {
        self.day = day
        self.key = key
        self.sourceId = sourceId
    }
}

/// Estimator identity persisted beside a `vo2max_est` point in `ScoreInputProvenanceRow.sourceId`.
/// Existing points have no such row and therefore remain explicitly unknown; their method must never be
/// inferred from the current profile because a waist measurement may have changed since they were scored.
package enum Vo2MaxEstimator: String, Codable, Sendable {
    case nes
    case uth

    package static func forWaistCm(_ waistCm: Double) -> Self { waistCm > 0 ? .nes : .uth }
}

/// Captured alongside the raw input window. The Charge watermark belongs to this
/// exact recipe and input revision, so readers cannot advance it independently.
package struct ScorePublication: Codable, Sendable, Equatable {
    package let sourceId: String
    package let day: String
    package let fromTs: Int
    package let toTs: Int
    package let inputRevision: Int
    package let deviceRevision: Int
    package let recipe: Int
    package let chargeWatermark: Int

    package init(sourceId: String, day: String, fromTs: Int, toTs: Int, revision: AnalysisInputRevision,
                 recipe: Int, chargeWatermark: Int) {
        self.sourceId = sourceId
        self.day = day
        self.fromTs = fromTs
        self.toTs = toTs
        self.inputRevision = revision.inputRevision
        self.deviceRevision = revision.deviceRevision
        self.recipe = recipe
        self.chargeWatermark = chargeWatermark
    }

    fileprivate static func key(_ deviceId: String, _ day: String) -> String {
        "scores.publication.v1:\(deviceId):\(day)"
    }

    fileprivate static func read(_ db: Database, deviceId: String, day: String) throws -> Self? {
        guard let json = try WhoopStore.get(db: db, key: key(deviceId, day)) else { return nil }
        return try JSONDecoder().decode(Self.self, from: Data(json.utf8))
    }

    fileprivate func publish(_ db: Database, deviceId: String) throws {
        guard !sourceId.isEmpty, !day.isEmpty, fromTs >= 0, toTs >= fromTs, recipe > 0, chargeWatermark >= 0 else {
            throw CoreStoreError.invalidArgument("Invalid score publication")
        }
        let owner = try String.fetchOne(db, sql: "SELECT deviceId FROM dayOwnership WHERE day = ?", arguments: [day])
            ?? String.fetchOne(db, sql: DeviceRegistryStore.activeDeviceIdSQL)
        let input = try Int.fetchOne(db, sql: """
            SELECT MAX(revision) FROM analysisInputRevision WHERE deviceId = ? AND utcDay BETWEEN ? AND ?
            """, arguments: [sourceId, WhoopStore.utcDay(fromTs), WhoopStore.utcDay(toTs)]) ?? 0
        let device = try Int.fetchOne(db, sql: "SELECT revision FROM analysisDeviceRevision WHERE deviceId = ?",
                                     arguments: [sourceId]) ?? 0
        guard owner == sourceId, input == inputRevision, device == deviceRevision else {
            throw CoreStoreError.incompatible("Score source or inputs changed")
        }
        if let previous = try Self.read(db, deviceId: deviceId, day: day),
           previous.recipe > recipe || (previous.recipe == recipe && previous.chargeWatermark > chargeWatermark) {
            throw CoreStoreError.incompatible("Newer score already published")
        }
        let json = String(decoding: try JSONEncoder().encode(self), as: UTF8.self)
        try WhoopStore.set(db: db, key: Self.key(deviceId, day), value: json)
    }
}

extension WhoopStore {
    package func scorePublication(deviceId: String, day: String) throws -> ScorePublication? {
        try syncRead { db in
            guard try Int.fetchOne(db, sql: "SELECT 1 FROM dailyMetric WHERE deviceId = ? AND day = ?",
                                   arguments: [deviceId, day]) != nil else { return nil }
            return try ScorePublication.read(db, deviceId: deviceId, day: day)
        }
    }

    /// Persist computed daily/series scores and their input provenance in one SQLite transaction.
    /// Replacing daily-score provenance in the scoring window prevents stale attribution when a metric
    /// disappears or changes provider; independently-owned weekly VO₂max method tags survive. Any write
    /// failure rolls back both scores and metadata. Of the days in `keeping` nothing is taken away: the
    /// pass did not score them again. The days that `unless` names, asked in the same transaction, are left
    /// as they are, and returned.
    @discardableResult
    package func persistComputedScores(
        dailyMetrics: [DailyMetric],
        metricPoints: [MetricPoint],
        provenance: [ScoreInputProvenanceRow],
        deviceId: String,
        from: String,
        to: String,
        replaceMetricKeys: [String] = [],
        keeping: Set<String> = [],
        publication: ScorePublication? = nil,
        unless: @Sendable (Database) throws -> Set<String> = { _ in [] }
    ) async throws -> Set<String> {
        // #1196: an empty scoring pass must not destructively rewrite the window — with no daily rows to
        // write, the provenance wide-delete below would blank the window's attribution while a degenerate
        // pass (a transient read over an incomplete raw store during a reconnect/offload storm) produced
        // nothing. A real pass always carries the days it scored, so this guard never fires in steady state.
        // Twin of the Android WhoopDao.replaceComputedScoreWindow empty guard.
        if let publication {
            guard from == publication.day, to == from, dailyMetrics.count == 1, dailyMetrics.first?.day == from,
                  metricPoints.allSatisfy({ $0.day == from }), provenance.allSatisfy({ $0.day == from }),
                  !keeping.contains(from) else {
                throw CoreStoreError.invalidArgument("Expected one scored day")
            }
        }
        guard !dailyMetrics.isEmpty else { return [] }
        return try syncWrite { db in
            let left = try unless(db)
            let dailyMetrics = dailyMetrics.filter { !left.contains($0.day) }
            let metricPoints = metricPoints.filter { !left.contains($0.day) }
            let provenance = provenance.filter { !left.contains($0.day) }
            if let publication {
                guard !left.contains(publication.day) else { return left }
                try publication.publish(db, deviceId: deviceId)
            } else if try db.tableExists("coreHostState") {
                // A legacy replacement carries no proof for the previous publication.
                for metric in dailyMetrics {
                    _ = try Self.delete(db: db, key: ScorePublication.key(deviceId, metric.day))
                }
            }
            // As one argument: a long history has more days than a statement takes arguments.
            let kept = String(decoding: try JSONEncoder().encode(keeping.union(left).sorted()), as: UTF8.self)
            _ = try Self.upsertDailyMetrics(dailyMetrics, deviceId: deviceId, in: db)
            for key in replaceMetricKeys {
                try db.execute(sql: "DELETE FROM metricSeries WHERE deviceId = ? AND key = ? AND day >= ? AND day <= ? AND day NOT IN (SELECT value FROM json_each(?))",
                               arguments: [deviceId, key, from, to, kept])
            }
            _ = try Self.upsertMetricSeries(metricPoints, deviceId: deviceId, in: db)

            // Weekly VO₂max provenance is owned by `persistMetricSeriesWithProvenance` below, not this
            // daily scoring window. Preserve it or every normal 21-day re-score erases the prior two
            // Saturdays' method tags while leaving their metricSeries values in place.
            try db.execute(sql: """
                DELETE FROM scoreInputProvenance
                WHERE deviceId = ? AND day >= ? AND day <= ? AND key != 'vo2max_est'
                    AND day NOT IN (SELECT value FROM json_each(?))
                """, arguments: [deviceId, from, to, kept])
            for row in provenance {
                try db.execute(sql: """
                    INSERT INTO scoreInputProvenance (deviceId, day, key, sourceId)
                    VALUES (?, ?, ?, ?)
                    ON CONFLICT(deviceId, day,key) DO UPDATE SET sourceId = excluded.sourceId
                    """, arguments: [deviceId, row.day, row.key, row.sourceId])
            }
            return left
        }
    }

    /// Persist a metric-series batch and its specialized provenance in one SQLite transaction. Used by
    /// weekly VO₂max so a method label can never describe an older/newer value after a partial write.
    package func persistMetricSeriesWithProvenance(
        points: [MetricPoint],
        provenance: [ScoreInputProvenanceRow],
        deviceId: String
    ) async throws {
        try syncWrite { db in
            _ = try Self.upsertMetricSeries(points, deviceId: deviceId, in: db)
            for row in provenance {
                try db.execute(sql: """
                    INSERT INTO scoreInputProvenance (deviceId, day, key, sourceId)
                    VALUES (?, ?, ?, ?)
                    ON CONFLICT(deviceId, day,key) DO UPDATE SET sourceId = excluded.sourceId
                    """, arguments: [deviceId, row.day, row.key, row.sourceId])
            }
        }
    }

    /// Input source for one computed score. Missing means the score predates provenance storage or its
    /// attribution could not be persisted; callers must omit the badge instead of guessing.
    package func scoreInputSource(deviceId: String, day: String, key: String) async throws -> String? {
        try syncRead { db in
            try String.fetchOne(db, sql: """
                SELECT sourceId FROM scoreInputProvenance
                WHERE deviceId = ? AND day = ? AND key = ?
                """, arguments: [deviceId, day, key])
        }
    }
}
