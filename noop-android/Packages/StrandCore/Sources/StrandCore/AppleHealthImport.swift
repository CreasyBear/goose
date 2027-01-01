import Foundation
import WhoopStore
import StrandImport

/// Maps a parsed + aggregated Apple Health export into the on-device store under its own
/// source id ("apple-health").
package enum AppleHealthImport: Sendable {
    package static func stepsInt(_ v: Double) -> Int { Int(v.rounded()) }

    package static let importerVersion = 1

    @discardableResult
    package static func importExport(url: URL, into store: WhoopStore, deviceId: String,
                                    trace: (@Sendable ([String]) -> Void)? = nil) async throws -> ImportSummary {
        let result = try ImportCoordinator().importAppleHealth(from: url, retainRawSamples: false)
        let daily = AppleHealthAggregator.aggregate(result)

        // A figure that this file does not have for a day stays as it was, as in the iPhone's import: a record that could not be
        // read must not erase one that could.
        let first = daily.first?.day ?? "", last = daily.last?.day ?? ""
        let storedApple = Dictionary(try await store.appleDaily(deviceId: deviceId, from: first, to: last).map { ($0.day, $0) },
                                     uniquingKeysWith: { one, _ in one })
        let storedDays = Dictionary(try await store.dailyMetrics(deviceId: deviceId, from: first, to: last).map { ($0.day, $0) },
                                    uniquingKeysWith: { one, _ in one })
        let appleRows = daily.map { d -> AppleDaily in
            let before = storedApple[d.day]
            return AppleDaily(day: d.day,
                              steps: d.steps.map(stepsInt) ?? before?.steps,
                              activeKcal: d.activeKcal ?? before?.activeKcal, basalKcal: d.basalKcal ?? before?.basalKcal,
                              vo2max: d.vo2max ?? before?.vo2max,
                              avgHr: d.avgHr.map { Int($0.rounded()) } ?? before?.avgHr,
                              maxHr: d.maxHr.map { Int($0.rounded()) } ?? before?.maxHr,
                              walkingHr: d.walkingHr.map { Int($0.rounded()) } ?? before?.walkingHr,
                              weightKg: d.weightKg ?? before?.weightKg)
        }
        let appleWritten = try await store.upsertAppleDaily(appleRows, deviceId: deviceId)

        let dm = daily.map { d -> DailyMetric in
            let day = DailyMetric(day: d.day,
                                  totalSleepMin: d.asleepMin, efficiency: nil,
                                  deepMin: d.deepMin, remMin: d.remMin, lightMin: d.coreMin,
                                  disturbances: nil,
                                  restingHr: d.restingHr.map { Int($0.rounded()) },
                                  avgHrv: nil, recovery: nil, strain: nil, exerciseCount: nil,
                                  spo2Pct: d.spo2Pct, skinTempDevC: nil, respRateBpm: d.respRate,
                                  steps: d.steps.map(stepsInt),
                                  avgSdnn: d.hrvSDNN)
            return storedDays[d.day].map { StoreReader.coalesceDay(day, $0) } ?? day
        }
        let dmWritten = try await store.upsertDailyMetrics(dm, deviceId: deviceId)

        let points = AppleHealthAggregator.metricPoints(daily)
            .map { MetricPoint(day: $0.day, key: $0.key, value: $0.value) }
        try await store.upsertMetricSeries(points, deviceId: deviceId)

        // What this file does not say about a workout stays as it was, as for a day above.
        let starts = result.workouts.map { Int($0.start.timeIntervalSince1970) }
        let storedWorkouts = Dictionary(
            try await store.workouts(deviceId: deviceId, from: starts.min() ?? 0, to: starts.max() ?? 0, limit: Int.max)
                .map { (WorkoutKey(deviceId: deviceId, startTs: $0.startTs, sport: $0.sport), $0) }, uniquingKeysWith: { first, _ in first })
        let workouts = result.workouts.map { w -> WorkoutRow in
            let start = Int(w.start.timeIntervalSince1970)
            let before = storedWorkouts[WorkoutKey(deviceId: deviceId, startTs: start, sport: w.activityType)]
            return WorkoutRow(startTs: start,
                              endTs: Int(w.end.timeIntervalSince1970),
                              sport: w.activityType, source: WorkoutSource.appleHealthSource,
                              durationS: w.durationS ?? before?.durationS, energyKcal: w.energyKcal ?? before?.energyKcal,
                              avgHr: w.avgHr.map { Int($0.rounded()) } ?? before?.avgHr,
                              maxHr: w.maxHr.map { Int($0.rounded()) } ?? before?.maxHr, strain: before?.strain,
                              distanceM: w.distanceM ?? before?.distanceM, zonesJSON: before?.zonesJSON, notes: before?.notes,
                              steps: before?.steps)
        }
        let workoutsWritten = try await store.upsertWorkouts(workouts, deviceId: deviceId)

        if let trace {
            let daysMapped = Set(daily.map { $0.day }).count
            let lines: [String] = [
                ImportTrace.parserVersionLine(sourceKind: .appleHealth, importerVersion: importerVersion),
                ImportTrace.stageLine(category: "appleDaily", rowsIn: appleRows.count, rowsOut: appleWritten),
                ImportTrace.stageLine(category: "dailyMetric", rowsIn: dm.count, rowsOut: dmWritten),
                ImportTrace.stageLine(category: "workouts", rowsIn: workouts.count, rowsOut: workoutsWritten),
                ImportTrace.rejectLine(droppedRows: result.summary.leftOutRecords, skippedSpans: result.summary.skippedSpans),
                ImportTrace.dayDeltaLine(category: "appleDaily", daysMapped: daysMapped, daysPersisted: appleWritten),
            ]
            trace(lines)
        }

        return result.summary
    }
}
