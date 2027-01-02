import Foundation
import GRDB

extension WhoopStore {
    private struct NativeTrackerIdBox: Decodable {
        let trackerId: String?
    }

    /// Scalar read of `trainingWorkoutNative` summary rows for workout listing and session fusion
    /// without coupling `WhoopStore` or `StrandCore` to `StrandTraining` (`DC-DUR-071`, `DC-DUR-072`).
    /// Preserves `nil` `trackerJSON` as legacy `"native-training"` while surfacing damaged JSON as `.corrupt`.
    public nonisolated func nativeWorkoutSummaryRows(
        from: Int,
        to: Int
    ) async throws -> Result<[WorkoutRow], CoreStoreError> {
        try await asyncReadResult { db in
            let rows = try Row.fetchAll(db, sql: """
                SELECT startedAtTs, endedAtTs, note, trackerJSON
                FROM trainingWorkoutNative
                WHERE startedAtTs >= ? AND startedAtTs <= ?
                ORDER BY startedAtTs DESC
                """, arguments: [from, to])
            let decoder = JSONDecoder()
            return try rows.map { row in
                let startTs: Int = row["startedAtTs"]
                let endTs: Int = row["endedAtTs"]
                let note: String? = row["note"]
                let trackerRaw: String? = row["trackerJSON"]
                let trackerId: String?
                if let trackerRaw {
                    guard let trackerData = trackerRaw.data(using: .utf8) else {
                        throw CoreStoreError.corrupt("Non-UTF8 trainingWorkoutNative.trackerJSON at startedAtTs=\(startTs)")
                    }
                    do {
                        trackerId = try decoder.decode(NativeTrackerIdBox.self, from: trackerData).trackerId
                    } catch {
                        throw CoreStoreError.corrupt(
                            "Malformed trainingWorkoutNative.trackerJSON at startedAtTs=\(startTs): \(error)"
                        )
                    }
                } else {
                    trackerId = nil
                }
                let suffix = trackerId.map { ":\($0)" } ?? ""
                return WorkoutRow(
                    startTs: startTs,
                    endTs: endTs,
                    sport: "Strength Training",
                    source: "native-training\(suffix)",
                    durationS: Double(max(0, endTs - startTs)),
                    energyKcal: nil,
                    avgHr: nil,
                    maxHr: nil,
                    strain: nil,
                    distanceM: nil,
                    zonesJSON: nil,
                    notes: note,
                    steps: nil
                )
            }
        }
    }
}
