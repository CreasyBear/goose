import Foundation
import StrandAnalytics
import WhoopStore
import WhoopProtocol

/// Read-only session physiology. Chart and zones resolve the recording source by the same rule.
public enum WorkoutPhysiology {
    public static func deviceIds(source: String, activeStrapId: String, importedIds: [String]) -> [String] {
        if source.hasPrefix("native-training:"),
           let trackerId = source.split(separator: ":", maxSplits: 1).last.map(String.init), !trackerId.isEmpty {
            return StoreReader.resolveSourceIDs(for: .imported, activeDeviceId: trackerId, registeredWhoopIds: [])
                .first.map { [$0.value] } ?? [trackerId]
        }
        let resolvedImports = importedIds.isEmpty
            ? StoreReader.resolveSourceIDs(for: .imported, activeDeviceId: activeStrapId, registeredWhoopIds: []).map(\.value)
            : importedIds
        if WorkoutSource.classify(source) == .oura { return resolvedImports + [WorkoutSource.ouraSource] }
        guard WorkoutSource.classify(source) == .detected else { return resolvedImports }
        return StoreReader.resolveSourceIDs(for: .imported, activeDeviceId: source, registeredWhoopIds: [])
            .first.map { [$0.value] } ?? []
    }

    public static func bucketSeconds(from: Int, to: Int) -> Int {
        max(15, min(300, (to - from) / 120))
    }

    public static func buckets(reader: StoreReader, from: Int, to: Int, source: String = "") async -> [HRBucket] {
        guard to > from else { return [] }
        let ids = deviceIds(source: source, activeStrapId: reader.activeDeviceId,
                            importedIds: reader.sourceIDs(for: .imported).map(\.value))
        return await reader.hrBuckets(deviceIds: ids, from: from, to: to,
                                      bucketSeconds: bucketSeconds(from: from, to: to))
    }

    /// The session's raw heart rate from the same devices the chart and zones read, for an export that
    /// carries the curve. `limit` defaults to a day of one-second samples so a long session is not cut.
    public static func samples(reader: StoreReader, from: Int, to: Int, source: String = "",
                               limit: Int = 86_400) async -> [HRSample] {
        guard to > from else { return [] }
        let ids = deviceIds(source: source, activeStrapId: reader.activeDeviceId,
                            importedIds: reader.sourceIDs(for: .imported).map(\.value))
        return await reader.hrSamples(deviceIds: ids, from: from, to: to, limit: limit)
    }

    public static func zoneMinutes(reader: StoreReader, from: Int, to: Int, zoneSet: HRZoneSet,
                                    source: String = "") async -> [Double]? {
        guard to > from else { return nil }
        let samples = await samples(reader: reader, from: from, to: to, source: source, limit: 8000)
        guard !samples.isEmpty else { return nil }
        let minutes = HRZones.timeInZone(samples, zoneSet: zoneSet).seconds.map { $0 / 60 }
        return minutes.contains(where: { $0 > 0 }) ? minutes : nil
    }
}

extension CoreRead {
    /// The average and the peak of a workout, and how much of it the heart rate covers.
    public struct WorkoutHeartRate: Codable, Equatable, Sendable {
        public var averageBpm: Int?, peakBpm: Int?
        /// The share of its minutes that have a reading on this phone. The figures of an import stand whatever it is.
        public var percent: Int
        public var percentNeeded: Int
        public enum AverageSource: String, Codable, Sendable { case stored, measured }
        public var averageSource: AverageSource? = nil
        /// An observed wall-clock second. A chart bucket or a pause-compressed offset cannot supply it.
        public var peakAt: Int? = nil
        public var missing: MissingFigure?
    }

    /// `row` as a list hands it over. Throws when the heart rate could not be read.
    public static func workoutHeartRate(of row: WorkoutRow, reader: StoreReader) async throws -> WorkoutHeartRate {
        let trace = try await WorkoutTrace.read(of: row, reader: reader)
        let active = trace.samples.filter { $0.ts >= trace.start && $0.ts < trace.end && $0.bpm > 0 }
        let minutes = WorkoutHeartRateFill.coverage(active, start: trace.start, end: trace.end)
        let percent = MeasuredEnough.percent(covered: minutes.covered, possible: minutes.possible)
        // No strain request here. Without a resting rate resolve only admits and summarizes the active samples.
        let measured = WorkoutHeartRateFill.resolve(band: active, watchMinutes: [], start: trace.start, end: trace.end,
                                                   maxHR: 0, restingHR: nil)
        let stored = row.avgHr.flatMap { $0 > 0 ? $0 : nil }
        let average = stored ?? measured?.averageHR
        let peak = row.maxHr.flatMap { $0 > 0 ? $0 : nil } ?? measured?.maxHR
        // A Health minute may have been expanded into two readings. Neither is an exact peak timestamp.
        let timed = trace.end == row.endTs && WorkoutSource.classify(row.source) != .apple
        let peakAt = timed && measured?.maxHR == peak ? active.first { $0.bpm == peak }?.ts : nil
        return WorkoutHeartRate(averageBpm: average, peakBpm: peak, percent: percent,
                                percentNeeded: MeasuredEnough.sessionPercent,
                                averageSource: stored != nil ? .stored : measured.map { _ in .measured },
                                peakAt: peakAt, missing: average == nil ? MeasuredEnough.whyNoAverage(percent: percent) : nil)
    }

    /// What is known of the wearer at `moment`, for a workout that runs then or began then: the body they entered, and the
    /// weight in force that day, and the rates and the aerobic ceiling it is scored with. A detail nobody gave is missing,
    /// and so is the figure that needs it. Throws when it could not be read.
    public static func workoutBody(at moment: Date = Date(), reader: StoreReader) async throws -> WorkoutRecordingTimeline.Body {
        try await workoutBody(at: moment, reader: reader, weights: nil)
    }

    /// `weights` are the wearer's weigh-ins when the caller has them for many workouts.
    static func workoutBody(at moment: Date, reader: StoreReader,
                            weights: [CausalWeightObservation]?) async throws -> WorkoutRecordingTimeline.Body {
        let known = try CoreAnalysis.bodyDetailsChecked(from: reader.store)
        let maxHR = try maximumHeartRate(reader: reader).bpm
        var profile: UserProfile?
        if let entered = known.weightKg, let height = known.heightCm, let age = known.ageYears {
            var weighed = weights
            if weighed == nil { weighed = await EnergyCorrections.weights(reader: reader) }
            let weight = CausalWeightResolver.weight(at: Int(moment.timeIntervalSince1970), observations: weighed ?? []) ?? entered
            profile = UserProfile(weightKg: weight, heightCm: height, age: Double(age), sex: known.sex ?? "nonbinary", maxHR: maxHR)
        }
        let resting = try await restingHeartRateReading(for: GooseDay(of: moment).iso, reader: reader)
        return try await EnergyCorrections.withCeiling(
            WorkoutRecordingTimeline.Body(profile: profile, maxHR: maxHR, restingHR: resting?.bpm),
            atUnixSeconds: moment.timeIntervalSince1970, store: reader.store, deviceId: reader.activeDeviceId)
    }

    /// The energy of the running workout by `now`, nil when none runs or nothing can price it. For a phone that does not
    /// hold the recording itself; one that does asks `WorkoutRecordingTimeline.energy` with `workoutBody`.
    public static func runningWorkoutEnergy(reader: StoreReader, now: Date = Date()) async throws -> WorkoutEnergyEstimate.Resolved? {
        guard let running = try await CoreWrite.runningWorkout(store: reader.store) else { return nil }
        return running.energy(atUnixSeconds: now.timeIntervalSince1970, body: try await workoutBody(at: now, reader: reader))
    }

    /// The energy of a stored workout as every page shows it, with what it rests on. A figure that came with the workout is
    /// `recorded`: an import's, or the one the wearer typed. One of Goose's is by heart rate or by pace, as the store says.
    /// A workout without one gets an estimate here, which is not stored. `withoutHeartRate` is what a page has to say beside
    /// it.
    ///
    /// A figure that an older build stored is never shown under a name it may not have. Until the rebuild has come to that
    /// workout, this gives what the rebuild will make of it (`EnergyCorrections.storedEnergy`), so a page shows the same
    /// before and after. Nil when nothing can price the workout. Throws when it could not be read.
    public static func workoutEnergy(of row: WorkoutRow, reader: StoreReader) async throws -> WorkoutEnergyEstimate.Resolved? {
        if let stored = row.energyKcal, stored > 0 {
            guard let held = try await reader.store.workoutHoldingEnergy(like: row) else {
                return WorkoutEnergyEstimate.Resolved(kcal: stored, provenance: .recorded)
            }
            switch try await EnergyCorrections.storedEnergy(of: held.row, key: held.key, mark: held.mark, reader: reader) {
            case .stays(let basis): return WorkoutEnergyEstimate.Resolved(kcal: stored, provenance: basis)
            case .again(let found?): return found
            case .again(.none), .waits: break
            }
        }
        let body = try await workoutBody(at: Date(timeIntervalSince1970: TimeInterval(row.startTs)), reader: reader)
        return body.profile.flatMap {
            WorkoutEnergyEstimate.resolve(recordedKcal: nil, sport: row.sport,
                                          durationSeconds: row.durationS ?? Double(row.endTs - row.startTs), averageHR: row.avgHr,
                                          profile: $0, hrMax: body.maxHR, restingHR: body.restingHR, peakMET: body.peakMET,
                                          distanceM: row.distanceM)
        }
    }
}
