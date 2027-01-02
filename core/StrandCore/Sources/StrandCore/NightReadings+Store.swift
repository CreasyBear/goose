import StrandAnalytics
import WhoopStore

extension NightReadings {
    /// The counts that a pass stored beside the days it scored (`NightReadingKeys`), by day. A day without an entry was not
    /// counted.
    static func stored(store: WhoopStore, deviceId: String, from: String, to: String) async throws -> [String: NightReadings] {
        var byDay: [String: NightReadings] = [:]
        for point in try await store.metricSeries(deviceId: deviceId, key: NightReadingKeys.hrvWindows, from: from, to: to) {
            byDay[point.day, default: .notCounted].hrvWindows = Int(point.value)
        }
        for point in try await store.metricSeries(deviceId: deviceId, key: NightReadingKeys.heartRateWindows, from: from, to: to) {
            byDay[point.day, default: .notCounted].heartRateWindows = Int(point.value)
        }
        return byDay
    }

    /// The nights that are no measure for others (`isUsual`), for the scorer and for whoever explains its score. `deviceIds` are the
    /// wearer's, the strap in use first: the first that counted a night says how it was.
    static func unusualDays(store: WhoopStore, deviceIds: [String], from: String, to: String) async throws -> Set<String> {
        var byDay: [String: NightReadings] = [:]
        for id in deviceIds {
            byDay.merge(try await stored(store: store, deviceId: id, from: from, to: to)) { first, _ in first }
        }
        return Set(byDay.filter { !$0.value.isUsual }.keys)
    }
}
