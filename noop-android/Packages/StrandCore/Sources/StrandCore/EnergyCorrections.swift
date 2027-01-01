import Foundation
import StrandAnalytics
import WhoopProtocol
import WhoopStore

/// Energy reads and corrections the daily pass runs, so that the Apple and Android passes price workouts alike.
enum EnergyCorrections {
    /// The first moment from which the energy of the days is owed. A pass lowers it to the first day it read again, and a refresh that
    /// reached that far takes it away (`daysOwed`). `energy:rederivedFrom` was the one before, which nobody read or took away.
    static let rederivedFromCursor = "energy:owedFrom"

    /// How many days a refresh goes back from today to reach `moment`.
    static func daysOwed(since moment: Int, now: Date = Date()) -> Int {
        max(1, GooseDay(of: moment).date.days(to: GooseDay(of: now).date) + 1)
    }

    /// The aerobic ceiling (METs) each day's energy model used, for this model generation, keyed by local day
    /// (`WorkoutEnergyDisplay.peakMET(on:in:)` reads it), including the carry window before `fromDay`.
    static func peakMETByDay(store: WhoopStore, deviceId: String, fromDay: String,
                                    toDay: String) async -> [String: Double] {
        (try? await peakMETByDayChecked(store: store, deviceId: deviceId, fromDay: fromDay, toDay: toDay)) ?? [:]
    }

    /// `peakMETByDay`, throwing when the days could not be read. A figure is taken out of the store where there is no
    /// ceiling, so a failed read must not look like one.
    static func peakMETByDayChecked(store: WhoopStore, deviceId: String, fromDay: String,
                                    toDay: String) async throws -> [String: Double] {
        let rows = try await store.whoopDailyEnergy(
            deviceId: deviceId, from: WeeklyDigestEngine.addDays(fromDay, -EnergyModelRefresh.peakMETCarryDays),
            to: toDay)
        var byDay: [String: Double] = [:]
        for row in rows where row.modelVersion == WhoopDailyEnergyEstimate.modelVersion {
            if let peak = row.peakMET, peak.isFinite, peak > 0 { byDay[row.day] = peak }
        }
        return byDay
    }

    /// `body` with the aerobic ceiling of the day of `now` in it, when it has none. Without a ceiling heart rate gives no
    /// energy, and no phone knows this one.
    static func withCeiling(_ body: WorkoutRecordingTimeline.Body, atUnixSeconds now: Double, store: WhoopStore,
                            deviceId: String) async throws -> WorkoutRecordingTimeline.Body {
        guard body.peakMET == nil else { return body }
        let day = GooseDay(of: Int(now)).iso
        var whole = body
        whole.peakMET = EnergyModelRefresh.peakMET(
            on: day, in: try await peakMETByDayChecked(store: store, deviceId: deviceId, fromDay: day, toDay: day))
        return whole
    }

    /// Records that a re-score read the nights again from the one that ends on the date of `midnight`. What it read of that night lies on
    /// the day before (`GooseDay`), and the energy is owed from there.
    static func noteInputsRederived(store: WhoopStore, midnight: Int) async {
        try? await store.lowerCursor(rederivedFromCursor, to: midnight)
    }

    /// What is to become of the energy that a stored workout holds.
    enum StoredEnergy {
        /// It stays: it came with the workout, or the wearer typed it, or its basis is written down.
        case stays(WorkoutEnergyEstimate.Provenance)
        /// An older build worked it out. This is what the workout comes to by the rule of now; nil when neither its heart
        /// rate nor its pace gives a figure, and then it has none to store.
        case again(WorkoutEnergyEstimate.Resolved?)
        /// An older build worked it out, and the wearer's weight, height or age is missing, so nothing can yet.
        case waits
    }

    /// THE answer to whose figure a stored energy is, for the rebuild and for every read (`CoreRead.workoutEnergy`).
    ///
    /// Goose's own are those marked `computed`; a detected bout, whose source says that Goose made it; and a manual workout
    /// without a mark whose heart rate a strap measured (it has a peak, which nobody can type) and whose figure is what the
    /// formula of the released builds gives for that heart rate, to more decimals than anybody types
    /// (`LegacyWorkoutEnergy`). Everything else is not known to be Goose's, and stays.
    static func storedEnergy(of row: WorkoutRow, key: WorkoutKey, mark: WorkoutEnergySource?, reader: StoreReader,
                             weights: [CausalWeightObservation]? = nil) async throws -> StoredEnergy {
        let kind = WorkoutSource.classify(row.source)
        switch mark {
        case .heartRate: return .stays(.heartRate)
        case .pace: return .stays(.pace)
        case .entered: return .stays(.recorded)
        case .computed: break
        case nil:
            guard kind == .detected || (row.source == "manual" && row.avgHr != nil && row.maxHr != nil)
            else { return .stays(.recorded) }
        }
        let body = try await CoreRead.workoutBody(at: Date(timeIntervalSince1970: TimeInterval(row.startTs)), reader: reader,
                                                  weights: weights)
        guard let profile = body.profile else { return mark == nil && kind == .manual ? .stays(.recorded) : .waits }
        let trace = try await WorkoutTrace.read(of: row, key: key, reader: reader)
        if mark == nil, kind == .manual {
            let stored = row.energyKcal ?? 0
            let ofTrace = LegacyWorkoutEnergy.looksComputed(stored: stored, samples: trace.samples, sport: row.sport, profile: profile,
                                                            hrMax: body.maxHR, restingHR: body.restingHR)
            // The builds that saved it had the live readings. Where those are not here, or came with a route and the strap's
            // later ones differ, the average they left says the same.
            let ofAverage = (trace.samples.count < 2 || (row.distanceM ?? 0) > 0)
                && LegacyWorkoutEnergy.looksComputed(stored: stored, averageHR: row.avgHr, durationSeconds: row.durationS,
                                                     profile: profile, hrMax: body.maxHR, restingHR: body.restingHR)
            guard ofTrace || ofAverage else { return .stays(.recorded) }
        }
        return .again(energy(of: row, trace: trace, profile: profile, body: body))
    }

    /// The energy of a workout by its own heart rate: its readings where they cover it, else the average that was stored with it,
    /// which prices a session as its readings would. An average of readings that are all here, and are too few, prices nothing. nil
    /// when only the sport's table is left.
    static func energy(of row: WorkoutRow, trace: WorkoutTrace, profile: UserProfile,
                       body: WorkoutRecordingTimeline.Body) -> WorkoutEnergyEstimate.Resolved? {
        let seconds = row.durationS ?? Double(row.endTs - row.startTs)
        let found: WorkoutEnergyEstimate.Resolved?
        if trace.isEnough {
            found = WorkoutEnergyEstimate.bout(trace.samples, sport: row.sport, profile: profile, hrMax: body.maxHR,
                                               restingHR: body.restingHR, peakMET: body.peakMET, distanceM: row.distanceM)
        } else {
            let average = trace.isWhole && !GivenFigures(of: row, mark: nil, recorded: true).averageHR ? nil : row.avgHr
            guard average != nil || (row.distanceM ?? 0) > 0 else { return nil }
            found = WorkoutEnergyEstimate.resolve(recordedKcal: nil, sport: row.sport, durationSeconds: seconds,
                                                  averageHR: average, profile: profile, hrMax: body.maxHR,
                                                  restingHR: body.restingHR, peakMET: body.peakMET, distanceM: row.distanceM)
        }
        return found.flatMap { ($0.kcalToStore ?? 0) > 0 ? $0 : nil }
    }

    /// The wearer's weigh-ins, for the weight that was in force on the day of a workout.
    static func weights(reader: StoreReader) async -> [CausalWeightObservation] {
        await WeightSeries.series(reader: reader, from: StoreReader.localDayKey(Date().addingTimeInterval(-4_000 * 86_400)),
                                  to: StoreReader.localDayKey(Date().addingTimeInterval(86_400))).compactMap { point in
            WeightSeries.date(forDay: point.day).map {
                CausalWeightObservation(timestamp: Int($0.timeIntervalSince1970), weightKg: point.value,
                                        source: point.source == .manual ? .manual : .health)
            }
        }
    }

    /// Works out again, once, the energy that older builds stored with a workout, for the rebuild to `target`. A figure by
    /// heart rate or pace takes the old one's place with its basis; where there is none to store, the old one goes and a page
    /// shows the estimate. Newest first, one workout at a time, each in one transaction, and how far it is, is written down
    /// as it goes. True when it is through, false when `deadline` came first: the next call goes on from there.
    ///
    /// A second run changes nothing: what it wrote has a basis, and what it left stays for the same reason.
    static func workOutStoredEnergyAgain(reader: StoreReader, target: Int, until deadline: TimeInterval) async throws -> Bool {
        let store = reader.store
        let from = AnalysisRecipe.rebuiltWorkouts(target: target,
                                                  storedPosition: try await store.cursor(AnalysisRecipe.rebuildWorkoutsCursor))
        let old = try await store.workoutsWithOldEnergy(from: from)
        guard !old.isEmpty else { return true }
        let weights = await Self.weights(reader: reader)
        for (index, workout) in old.enumerated() {
            try Task.checkCancellation()
            // Again when the wearer changed the workout while its figure was worked out: that figure is of the old one.
            while let (row, mark) = try await store.workoutAndEnergyMark(for: workout.key), row.energyKcal != nil,
                  case .again(let found) = try await storedEnergy(of: row, key: workout.key, mark: mark, reader: reader,
                                                                  weights: weights) {
                let new = found.flatMap { figure in figure.provenance.mark.map { (kcal: figure.kcal, source: $0) } }
                if try await store.replaceWorkoutEnergy(for: workout.key, read: row, marked: mark, with: new) { break }
                try Task.checkCancellation()
            }
            // Workouts with the same start are one piece, or a stop between them would come back to the first for good.
            let next = index + 1 < old.count ? old[index + 1].key.startTs : nil
            guard next != workout.key.startTs else { continue }
            try await store.setCursor(AnalysisRecipe.rebuildWorkoutsCursor,
                                      AnalysisRecipe.rebuiltWorkoutsPosition(target: target, before: workout.key.startTs))
            if next != nil, ProcessInfo.processInfo.systemUptime >= deadline { return false }
        }
        return true
    }
}
