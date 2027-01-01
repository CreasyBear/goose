import Foundation
import StrandAnalytics
import StrandImport
import WhoopStore

/// The one body-measurement resolver, assembled from every store that holds a reading (moved from `Repository`,
/// Android plan B3 step 4). Weight goes through `WeightSeries`, the canonical weight resolver; every other
/// measurement is a `LabMarkerRow` in the `bodyMeasurement` category under the active strap or the phone's health store;
/// and the body fat and lean mass of that store are daily metric points, read under their own source.
package enum BodyMetricsReader {
    /// The phone's health store: Apple Health, or Health Connect on Android. A phone has one or the other.
    static let healthStores = [MetricResolver.appleHealthSource, MetricResolver.healthConnectSource]
    /// Its body readings that are stored as daily metric points rather than markers.
    package static let appleHealthBodyKeys = ["body_fat", "lean_mass"]

    package static func read(reader: StoreReader, activeDeviceId: String, days: Int, now: Date = Date()) async -> BodyMetrics {
        (try? await collect(reader: reader, activeDeviceId: activeDeviceId, days: days, now: now) { _ in }) ?? BodyMetrics(readings: [:])
    }

    /// `read`, throwing when a source of a measurement could not be read: a stored figure must not rest on the older one of another.
    package static func readChecked(reader: StoreReader, activeDeviceId: String, days: Int, now: Date = Date()) async throws -> BodyMetrics {
        try await collect(reader: reader, activeDeviceId: activeDeviceId, days: days, now: now) { throw $0 }
    }

    private static func collect(reader: StoreReader, activeDeviceId: String, days: Int, now: Date,
                                failed: (any Error) throws -> Void) async throws -> BodyMetrics {
        var readings: [String: [BodyReading]] = [:]
        let from = StoreReader.localDayKey(now.addingTimeInterval(-Double(days) * 86_400))
        let to = StoreReader.localDayKey(now.addingTimeInterval(86_400))

        for point in await WeightSeries.series(reader: reader, from: from, to: to) {
            let instant = WeightSeries.date(forDay: point.day)
                .map { Int($0.timeIntervalSince1970) } ?? 0
            readings[WhoopStore.bodyWeightMetricKey, default: []].append(
                BodyReading(day: point.day, takenAt: instant, value: point.value,
                            source: point.source == .manual ? "manual" : MetricResolver.appleHealthSource))
        }

        let store = reader.store
        // BOTH device scopes. Lab markers are stored per device, and body readings legitimately
        // arrive under two: what the wearer types lands under the active strap's id, while the
        // waist HealthKit imports lands under `apple-health`. Reading only one silently hid a whole
        // source — and it hid the Apple one, which is exactly the sync the Body page promises.
        var rows: [LabMarkerRow] = []
        for scope in Set([activeDeviceId] + healthStores) {
            do { rows += try await store.labMarkers(deviceId: scope, category: LabMarkerCategory.bodyMeasurement.rawValue) }
            catch { try failed(error) }
        }
        for row in rows {
            // A qualitative entry has no number and cannot answer a body question.
            guard let value = row.value else { continue }
            // Weight is resolved above from its own canonical path. A `weight` marker row would
            // otherwise arrive as a second, unreconciled opinion on a day.
            guard row.markerKey != WhoopStore.bodyWeightMetricKey else { continue }
            readings[row.markerKey, default: []].append(
                BodyReading(day: row.day, takenAt: row.takenAt, value: value,
                            source: row.source, id: row.id))
        }
        for source in healthStores { for key in appleHealthBodyKeys {
            var points: [MetricPoint] = []
            do { points = try await store.metricSeries(deviceId: source, key: key, from: from, to: to) }
            catch { try failed(error) }
            for point in points {
                let instant = WeightSeries.date(forDay: point.day).map { Int($0.timeIntervalSince1970) } ?? 0
                readings[key, default: []].append(
                    BodyReading(day: point.day, takenAt: instant, value: point.value,
                                source: source))
            }
        } }

        return BodyMetrics(readings: readings)
    }
}
