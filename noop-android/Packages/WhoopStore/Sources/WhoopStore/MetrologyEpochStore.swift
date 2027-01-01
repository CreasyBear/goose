import Foundation
import GRDB

package enum MetrologyEpochKind: String, Codable, Hashable, Sendable {
    case firmware
    case hardware
    case engine
}

package struct MetrologyEpoch: Codable, Equatable, Sendable, FetchableRecord {
    package let id: Int
    package let deviceId: String
    package let kind: MetrologyEpochKind
    package let label: String
    package let previousLabel: String?
    package let effectiveTs: Int
    package let recordedAt: Int
}

extension WhoopStore {
    /// Records a nonblank label only when it differs from the latest effective epoch of this kind.
    @discardableResult
    package func recordMetrologyEpochIfChanged(
        deviceId: String, kind: MetrologyEpochKind, label: String, effectiveTs: Int, recordedAt: Int
    ) async throws -> Bool {
        let label = label.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !label.isEmpty else { return false }
        return try syncWrite { db in
            let previousLabel = try String.fetchOne(db, sql: """
                SELECT label FROM metrologyEpoch WHERE deviceId = ? AND kind = ?
                ORDER BY effectiveTs DESC, id DESC LIMIT 1
                """, arguments: [deviceId, kind.rawValue])
            guard label != previousLabel else { return false }
            try db.execute(sql: """
                INSERT INTO metrologyEpoch (deviceId, kind, label, previousLabel, effectiveTs, recordedAt)
                VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT(deviceId, kind, label, effectiveTs) DO NOTHING
                """, arguments: [deviceId, kind.rawValue, label, previousLabel, effectiveTs, recordedAt])
            return db.changesCount != 0
        }
    }

    /// Returns epochs in effective order, with inclusive timestamp bounds when supplied.
    package func metrologyEpochs(deviceId: String?, from: Int?, to: Int?) async throws -> [MetrologyEpoch] {
        try await asyncRead { db in
            var filters: [String] = []
            var arguments = StatementArguments()
            if let deviceId {
                filters.append("deviceId = ?")
                arguments += [deviceId]
            }
            if let from {
                filters.append("effectiveTs >= ?")
                arguments += [from]
            }
            if let to {
                filters.append("effectiveTs <= ?")
                arguments += [to]
            }
            let predicate = filters.isEmpty ? "" : "WHERE " + filters.joined(separator: " AND ")
            return try MetrologyEpoch.fetchAll(db, sql: """
                SELECT * FROM metrologyEpoch \(predicate) ORDER BY effectiveTs ASC, id ASC
                """, arguments: arguments)
        }
    }
}
