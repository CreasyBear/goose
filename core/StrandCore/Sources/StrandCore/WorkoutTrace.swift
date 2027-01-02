import Foundation
import StrandAnalytics
import WhoopProtocol
import WhoopStore

/// The heart rate of a stored workout, and how much of it that covers. THE way from a workout to its readings, for whoever works a
/// figure out of them, stores one or says why there is none.
struct WorkoutTrace: Sendable {
    /// In the time of the workout: a pause is not in it, and what came after one moved up.
    let samples: [HRSample]
    let start, end: Int
    /// The recording that the workout was finished from is here, so these are all the readings there ever were.
    let isWhole: Bool

    var minutes: (covered: Int, possible: Int) { WorkoutHeartRateFill.coverage(samples, start: start, end: end) }
    var isEnough: Bool { WorkoutHeartRateFill.hasUsableCoverage(samples, start: start, end: end) }
    var percent: Int {
        let counted = minutes
        return MeasuredEnough.percent(covered: counted.covered, possible: counted.possible)
    }

    /// The strap's readings, with those the phone kept while it recorded, a second at a time. For a session from a phone's health
    /// store the minutes that came with it, when they cover more. A workout that had pauses, and no recording to say when, has
    /// none: nobody can tell which readings are its own. Throws when they could not be read.
    static func read(of row: WorkoutRow, key: WorkoutKey?, reader: StoreReader) async throws -> WorkoutTrace {
        let own = WorkoutSource.classify(row.source).isWearerLogged && !row.source.hasPrefix("native-training:")
        let ids = own ? reader.sourceIDs(for: .raw).map(\.value)
            : WorkoutPhysiology.deviceIds(source: row.source, activeStrapId: reader.activeDeviceId,
                                          importedIds: reader.sourceIDs(for: .imported).map(\.value))
        var bySecond: [Int: HRSample] = [:]
        for id in ids {
            for sample in try await reader.store.hrSamples(deviceId: id, from: row.startTs, to: row.endTs, limit: Int.max)
            where bySecond[sample.ts] == nil { bySecond[sample.ts] = sample }
        }
        func inOrder(_ readings: [Int: HRSample]) -> [HRSample] { readings.values.sorted { $0.ts < $1.ts } }
        let strap = inOrder(bySecond)
        let span = Double(row.endTs - row.startTs)
        if let key, let payload = try await reader.store.workoutRecording(for: key),
           let recording = try? JSONDecoder().decode(WorkoutRecordingTimeline.self, from: Data(payload.utf8)),
           let began = recording.startUnixSeconds, Int(began) == row.startTs,
           let active = recording.activeSeconds(atUnixSeconds: Double(row.endTs)) {
            var both: [Int: HRSample] = [:]
            for sample in recording.leavingOutPauses(strap) where both[sample.ts] == nil { both[sample.ts] = sample }
            for reading in recording.readings where reading.seconds <= active {
                let ts = Int(began + reading.seconds)
                if both[ts] == nil { both[ts] = HRSample(ts: ts, bpm: reading.bpm) }
            }
            return WorkoutTrace(samples: inOrder(both), start: row.startTs, end: row.startTs + max(1, Int(active)), isWhole: true)
        }
        if span - (row.durationS ?? span) > 60 {
            return WorkoutTrace(samples: [], start: row.startTs, end: row.startTs + max(1, Int(row.durationS ?? span)), isWhole: false)
        }
        let ofStrap = WorkoutTrace(samples: strap, start: row.startTs, end: row.endTs, isWhole: false)
        guard !ofStrap.isEnough, let component = try await healthComponent(of: row, store: reader.store) else { return ofStrap }
        let minutes = try await reader.store.workoutHeartRateBuckets(componentKey: component).map { (start: $0.bucketStart, bpm: $0.bpm) }
        let ofPhone = WorkoutTrace(samples: WorkoutHeartRateFill.minuteTrace(minutes), start: row.startTs, end: row.endTs, isWhole: false)
        return ofPhone.minutes.covered > ofStrap.minutes.covered ? ofPhone : ofStrap
    }

    /// `read` for a row as a list hands it over, which does not say whose it is.
    static func read(of row: WorkoutRow, reader: StoreReader) async throws -> WorkoutTrace {
        let owner = try await reader.store.workoutOwnerDeviceId(startTs: row.startTs, sport: row.sport, source: row.source)
        return try await read(of: row, key: owner.map { WorkoutKey(deviceId: $0, startTs: row.startTs, sport: row.sport) }, reader: reader)
    }

    /// Where the minutes of a session from a phone's health store are filed.
    private static func healthComponent(of row: WorkoutRow, store: WhoopStore) async throws -> String? {
        if row.source.lowercased() == WorkoutSource.healthConnectSource {
            return WorkoutHeartRateFills.healthConnectBucketKey(startTs: row.startTs, sport: row.sport)
        }
        guard WorkoutSource.isAppleHealth(row.source) else { return nil }
        return try await store.workoutSourceMetadata(from: row.startTs, to: row.startTs)
            .first { WorkoutSource.isAppleHealth($0.source) && $0.sport == row.sport }?.componentKey
    }
}
