import Foundation
import WhoopStore

public enum WorkoutZones: Sendable {
    public static func percents(_ zonesJSON: String?) -> [Double]? {
        guard let zonesJSON,
              let data = zonesJSON.data(using: .utf8),
              let obj = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any]
        else { return nil }
        let p = (1...5).map { min(max(share(of: $0, in: obj) ?? 0, 0), 100) }
        return p.contains(where: { $0 > 0 }) ? p : nil
    }

    private static func share(of zone: Int, in shares: [String: Any]) -> Double? {
        ((shares["z\(zone)"] ?? shares["zone\(zone)"]) as? NSNumber)?.doubleValue
    }

    /// The zone minutes of a session that came with shares only, as another app counted them. There is no heart rate
    /// behind them to place in Goose's own zones, so they are shown as imported and never added to Goose's minutes.
    public struct Imported: Equatable, Sendable, Encodable {
        /// Zone 1 to zone 5.
        public let minutes: [Double]
        /// What the shares leave of the session: time below zone 1, or not counted by the other app.
        public let restMinutes: Double
        /// The zones, 1 to 5, of which the import said nothing. Their 0 in `minutes` is no measurement.
        public let unknownZones: [Int]
        public let source = "imported"
    }

    /// The stored shares as minutes of the session. nil without shares or without a length.
    public static func importedMinutes(_ zonesJSON: String?, durationSeconds: Double) -> Imported? {
        guard durationSeconds.isFinite, durationSeconds > 0, let shares = percents(zonesJSON) else { return nil }
        let length = durationSeconds / 60
        let minutes = shares.map { length * $0 / 100 }
        let given = zonesJSON.flatMap { try? JSONSerialization.jsonObject(with: Data($0.utf8)) as? [String: Any] } ?? [:]
        return Imported(minutes: minutes, restMinutes: max(0, length - minutes.reduce(0, +)),
                        unknownZones: (1...5).filter { share(of: $0, in: given) == nil })
    }

    public struct Summary: Sendable {
        public let minutes: [Double]
        public let sessionsWithZones: Int
        public var totalMinutes: Double { minutes.reduce(0, +) }
    }

    public static func summary(from rows: [WorkoutRow]) -> Summary? {
        var mins = [Double](repeating: 0, count: 5)
        var n = 0
        for r in rows {
            guard let zones = importedMinutes(r.zonesJSON, durationSeconds: r.durationS ?? Double(r.endTs - r.startTs))
            else { continue }
            for i in 0..<5 { mins[i] += zones.minutes[i] }
            n += 1
        }
        guard n > 0, mins.reduce(0, +) > 0 else { return nil }
        return Summary(minutes: mins, sessionsWithZones: n)
    }
}
