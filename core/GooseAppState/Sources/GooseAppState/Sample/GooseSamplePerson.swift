import Foundation
import GooseBiohack
import StrandAnalytics
import struct StrandCore.ZoneHistory
import WhoopProtocol
import WhoopStore

/// Which synthetic sample dataset to populate inside the isolated sample stores.
public enum SampleVariant: String, Codable, CaseIterable, Sendable {
    case base
    case area5
}

/// Measured Healthspan inputs persisted only inside the sample store's `coreHostState` for `.area5` reads.
/// Never writes a pre-computed `healthspan_age` metric row and never alters the production 180-day coverage gate.
public struct SampleHealthspanSource: Codable, Equatable, Sendable {
    public let day: String
    public let age: Double
    public let sex: String
    public let sleepHours: Double
    public let sleepConsistencyPct: Double
    public let dailySteps: Double
    public let zone13MinPerWeek: Double
    public let zone45MinPerWeek: Double
    public let strengthMinPerWeek: Double
    public let vo2max: Double
    public let restingHR: Double
    public let leanMassPct: Double?

    public init(
        day: String,
        age: Double,
        sex: String,
        sleepHours: Double,
        sleepConsistencyPct: Double,
        dailySteps: Double,
        zone13MinPerWeek: Double,
        zone45MinPerWeek: Double,
        strengthMinPerWeek: Double,
        vo2max: Double,
        restingHR: Double,
        leanMassPct: Double?
    ) {
        self.day = day
        self.age = age
        self.sex = sex
        self.sleepHours = sleepHours
        self.sleepConsistencyPct = sleepConsistencyPct
        self.dailySteps = dailySteps
        self.zone13MinPerWeek = zone13MinPerWeek
        self.zone45MinPerWeek = zone45MinPerWeek
        self.strengthMinPerWeek = strengthMinPerWeek
        self.vo2max = vo2max
        self.restingHR = restingHR
        self.leanMassPct = leanMassPct
    }

    package var windowInputs: HealthspanEngine.Inputs {
        let parsedSex = HealthspanEngine.Sex(rawValue: sex) ?? .female
        return HealthspanEngine.Inputs(
            age: age,
            sex: parsedSex,
            sleepHours: sleepHours,
            sleepConsistencyPct: sleepConsistencyPct,
            dailySteps: dailySteps,
            zone13MinPerWeek: zone13MinPerWeek,
            zone45MinPerWeek: zone45MinPerWeek,
            strengthMinPerWeek: strengthMinPerWeek,
            vo2max: vo2max,
            restingHR: restingHR,
            leanMassPct: leanMassPct
        )
    }

    var last30DaysInputs: HealthspanEngine.Inputs { windowInputs }

    public func evaluate() -> (result: HealthspanEngine.Result, paceOfAging: Double)? {
        let window = windowInputs
        let recent = last30DaysInputs
        guard let result = HealthspanEngine.compute(window),
              let pace = HealthspanEngine.paceOfAging(window: window, last30Days: recent)
        else { return nil }
        return (result, pace)
    }
}

/// Which day the sample person lives in.
public enum GooseSampleClock: Sendable {
    /// The day in the file: Tue 22 December 2026, 21:00, in Perth. For a gate, which compares it with the file's `expected`.
    case file
    /// The whole file moved by days, so that its day is today in `zone`. What is later than `now` is left out.
    case phone(now: Int64, zone: PkZone)
}

/// What a phone keeps as a setting and not in a store. Each phone writes it to its sample settings.
public struct GooseSampleSettings: Codable, Sendable, Equatable {
    /// Minutes after midnight.
    public let bedtimeMinute: Int
    public let wakeMinute: Int
    public let sleepNeedMinutes: Int
    public let highestHeartRate: Int?
    /// `metric`, the only units the file is written in.
    public let units: String

    public init(bedtimeMinute: Int, wakeMinute: Int, sleepNeedMinutes: Int, highestHeartRate: Int?, units: String) {
        self.bedtimeMinute = bedtimeMinute
        self.wakeMinute = wakeMinute
        self.sleepNeedMinutes = sleepNeedMinutes
        self.highestHeartRate = highestHeartRate
        self.units = units
    }
}

/// The file does not hold together, or a store did not take what it says.
public struct GooseSampleError: Error, Hashable, Sendable, CustomStringConvertible {
    public let description: String
    init(_ description: String) { self.description = description }
}

/// The one sample person, `spec/sample-person.json`, written into empty stores.
///
/// Everything goes through the functions the app itself writes with. A dose of a program is taken from the due list, so its
/// vial goes down as it does for a user. Nothing is written that the file does not have: what is worked out from it, such as
/// a usual range, is left to the app.
public enum GooseSamplePerson {
    public static let sampleVariantHostKey = "goose.sample.variant"
    public static let sampleHealthspanHostKey = "goose.sample.area5.healthspan"

    /// Reads the active `SampleVariant` recorded inside an isolated sample `WhoopStore`, or `nil` for non-sample stores.
    public static func sampleVariant(in strap: WhoopStore) -> SampleVariant? {
        guard let raw = strap.coreHostStateString(forKey: sampleVariantHostKey) else { return nil }
        return SampleVariant(rawValue: raw)
    }

    /// Reads the persisted `SampleVariant` recorded inside an isolated sample `WhoopStore`, defaulting to `.base` when unset.
    public static func readPersistedVariant(from strap: WhoopStore) -> SampleVariant {
        sampleVariant(in: strap) ?? .base
    }

    /// Reads the validated Area 5 measured Healthspan input aggregates from an isolated sample `WhoopStore`, or `nil` when absent.
    public static func sampleHealthspanSource(from strap: WhoopStore) -> SampleHealthspanSource? {
        guard sampleVariant(in: strap) == .area5,
              let raw = strap.coreHostStateString(forKey: sampleHealthspanHostKey),
              let data = raw.data(using: .utf8)
        else { return nil }
        return try? JSONDecoder().decode(SampleHealthspanSource.self, from: data)
    }

    /// Fills `journal` and `strap`, both new and empty: one that holds anything is somebody's own, and is refused before a row is
    /// written. The journal is opened by the caller, in the zone of `clock`. When it is done nothing can be undone, so the
    /// sample does not open with a hundred things to undo.
    public static func seed(json: String, journal: SqliteBiohackStore, strap: WhoopStore,
                            clock: GooseSampleClock, variant: SampleVariant = .base) async throws -> GooseSampleSettings {
        let file = try JSONDecoder().decode(SampleFile.self, from: Data(json.utf8))
        let time = try SampleTime(file, clock)
        let fileTime = try SampleTime(file, .file)
        // Preflight validate all base and optional Area 5 inputs before touching either store.
        let timeline = try SeedTimeline(file, fileTime: fileTime, time: time)
        let area5 = try Area5Seed.validate(from: file, fileTime: fileTime, variant: variant)
        let settings = GooseSampleSettings(
            bedtimeMinute: try SampleTime.minute(file.person.bedtime), wakeMinute: try SampleTime.minute(file.person.wakeTime),
            sleepNeedMinutes: file.person.sleepNeedMin, highestHeartRate: file.person.maxHr, units: "metric")

        try await assertEmptyIsolatedPair(journal: journal, strap: strap)

        let activeArea5 = variant == .area5 ? area5 : nil
        var ledger = SeedRollbackLedger()
        ledger.initialDevice = try strap.deviceRegistry.all().first { $0.id == strapId }
        do {
            try await writeStrap(file, time, timeline: timeline, area5: activeArea5, variant: variant, ledger: &ledger, to: strap)
            ledger.startedJournal = true
            try await writeJournal(file, time, area5: activeArea5, ledger: &ledger, to: journal)
            try await journal.forgetUndo()
            return settings
        } catch {
            await rollbackSeedOwnedData(ledger, time: time, strap: strap, journal: journal)
            throw error
        }
    }

    private struct SeedRollbackLedger {
        var initialDevice: PairedDevice?
        var updatedDevice = false
        var startedJournal = false
        var dailyRange: (from: String, to: String)?
        var metricKeys: Set<String> = []
        var sleepStarts: [Int] = []
        var wroteStrapRecordings = false
        var ecgIds: [String] = []
        var hostStateKeys: [String] = []
        var foodIds: [String] = []
        var ownJournalAnswers: [(day: String, question: String)] = []
        var suppressedSlotKeys: [String] = []
        var doseIds: [String] = []
        var lotIds: [String] = []
        var presetIds: [String] = []
        var scheduleIds: [String] = []
        var programIds: [String] = []
        var customCompoundIds: [String] = []
    }

    /// Proves both `journal` and `strap` are a newly created empty isolated store pair across all tables before any row is written.
    private static func assertEmptyIsolatedPair(journal: SqliteBiohackStore, strap: WhoopStore) async throws {
        guard try await journal.journalRevision() == 0,
              try await journal.listAllDoses().isEmpty,
              try await journal.listAllDoseNotes().isEmpty,
              try await journal.listStack().isEmpty,
              try await journal.listStackRecipes(activeOnly: false).isEmpty,
              try await journal.listSchedules().isEmpty,
              try await journal.listPrograms(activeOnly: false).isEmpty,
              try await journal.listPresets(compoundId: nil).isEmpty,
              try await journal.listInventory().isEmpty,
              try await journal.listInventoryLots(compoundId: nil, activeOnly: false).isEmpty,
              try await journal.listCustomCompounds().isEmpty,
              try await journal.listCompoundOverrides().isEmpty,
              try await journal.listTrials().isEmpty,
              try await journal.listEvidence().isEmpty,
              try await journal.listMetabolicLogs().isEmpty,
              try await journal.listSailingSessions().isEmpty,
              try await journal.listBiomarkerPanels().isEmpty,
              try await journal.listCustomBehaviours(activeOnly: false).isEmpty,
              try await journal.listFoodSuppressions().isEmpty,
              try await journal.recoveries().isEmpty,
              try await journal.undoable().isEmpty,
              try await journal.readTwinStateJson(key: BiohackStoreConstants.twinStateSingletonKey) == nil,
              try await journal.compoundPlaces().isEmpty
        else {
            throw GooseSampleError("a store that is not empty")
        }

        let registry = strap.deviceRegistry
        let paired = try registry.all()
        let onlyDefaultDevice = paired.allSatisfy {
            $0.id == strapId && $0.brand == "WHOOP" && $0.model == "WHOOP" && $0.sourceKind == .liveBLE
                && $0.status == .active && $0.nickname == nil && $0.peripheralId == nil
        }
        let stats = try await strap.storageStats()
        let dao = try await strap.daoStorageCounts()
        let daoEmpty = dao.hr == 0 && dao.rr == 0 && dao.skinTemp == 0 && dao.steps == 0
            && dao.sleepState == 0 && dao.gravity == 0 && dao.coldHourBlock == 0
        guard onlyDefaultDevice,
              try !registry.hasRecordingState(),
              try await ZoneHistory.hasOnlyBootstrapHostState(in: strap),
              stats.decodedRows == 0,
              stats.rawBatches == 0,
              daoEmpty,
              try await strap.sensorWriteSeq() == 0,
              try await strap.metricCatalog().isEmpty,
              try await strap.dailyMetrics(deviceId: strapId, from: "0000-01-01", to: "9999-12-31").isEmpty,
              try await strap.sleepSessions(deviceId: strapId, from: 0, to: Int.max / 2, limit: 1).isEmpty,
              try await strap.workouts(deviceId: strapId, from: 0, to: Int.max / 2, limit: 1).isEmpty,
              try await strap.journalEntries(deviceId: ownAnswers, from: "0000-01-01", to: "9999-12-31").isEmpty,
              try await strap.journalEntries(deviceId: strapId, from: "0000-01-01", to: "9999-12-31").isEmpty,
              try await strap.journalQuestionCounts(deviceIds: [ownAnswers, strapId, "apple-health", "oura", "hevy"]).isEmpty,
              try await strap.foodLogEntries(from: "0000-01-01", to: "9999-12-31").isEmpty,
              try await strap.customFoods().isEmpty,
              try await strap.foodRecipes().isEmpty,
              try await strap.foodFavourites().isEmpty,
              try await strap.ecgReadings().isEmpty,
              try await strap.bodyWeights(deviceId: strapId).isEmpty,
              try await strap.markerKeysPresent(deviceId: strapId).isEmpty,
              try await strap.hevyWorkoutCount() == 0,
              try await strap.liftExercises(deviceId: strapId).isEmpty,
              try await strap.liftPrograms(deviceId: strapId, includeArchived: true).isEmpty,
              try await strap.liftSessions(deviceId: strapId, fromTs: 0, toTs: Int.max / 2).isEmpty,
              try await strap.pendingHealthExports().isEmpty,
              try await strap.goalPreferenceState() == nil
        else {
            throw GooseSampleError("a store that is not empty")
        }
    }

    /// Rolls back only the rows and keys written by the failed `seed` call without wiping unowned tables or partitions.
    private static func rollbackSeedOwnedData(
        _ ledger: SeedRollbackLedger,
        time: SampleTime,
        strap: WhoopStore,
        journal: SqliteBiohackStore
    ) async {
        let nowMs = time.now * 1_000
        if ledger.startedJournal, let operations = try? await journal.undoable(nowMs: nowMs) {
            for op in operations {
                _ = try? await journal.undo(operationId: op.id, nowMs: max(nowMs, op.madeAtMs))
            }
        }
        for doseId in ledger.doseIds.reversed() {
            _ = try? await journal.deleteDose(doseId)
        }
        for slotKey in ledger.suppressedSlotKeys.reversed() {
            _ = try? await journal.unsuppressExternalRef(slotKey, reason: nil)
        }
        for lotId in ledger.lotIds.reversed() {
            _ = try? await journal.deleteInventoryLot(lotId)
        }
        for presetId in ledger.presetIds.reversed() {
            _ = try? await journal.deletePreset(presetId)
        }
        for scheduleId in ledger.scheduleIds.reversed() {
            _ = try? await journal.deleteSchedule(scheduleId)
        }
        for programId in ledger.programIds.reversed() {
            _ = try? await journal.deleteProgram(programId)
        }
        for compoundId in ledger.customCompoundIds.reversed() {
            _ = try? await journal.deleteCustomCompound(compoundId)
        }
        if ledger.startedJournal { try? await journal.forgetUndo() }

        for answer in ledger.ownJournalAnswers.reversed() {
            _ = try? await strap.deleteJournal(deviceId: ownAnswers, day: answer.day, question: answer.question)
        }
        if !ledger.foodIds.isEmpty {
            _ = try? await strap.deleteFoodLogEntries(ids: ledger.foodIds)
        }
        for key in ledger.hostStateKeys {
            strap.setCoreHostState(nil, forKey: key)
        }
        for ecgId in ledger.ecgIds.reversed() {
            _ = try? await strap.deleteEcgReading(id: ecgId)
            _ = try? await strap.finishEcgDelete(id: ecgId)
        }
        for startTs in ledger.sleepStarts.reversed() {
            _ = try? await strap.deleteSleepSession(deviceId: strapId, startTs: startTs)
        }
        for key in ledger.metricKeys {
            _ = try? await strap.deleteMetricSeries(deviceId: strapId, key: key)
        }
        if let range = ledger.dailyRange {
            _ = try? await strap.deleteDailyMetrics(deviceId: strapId, from: range.from, to: range.to)
        }
        if ledger.wroteStrapRecordings {
            _ = try? await strap.deviceRegistry.clearRecordings(strapId)
        }
        if ledger.updatedDevice {
            let registry = strap.deviceRegistry
            try? registry.restoreSampleDevice(strapId, original: ledger.initialDevice)
        }
    }

    // MARK: - The strap's store

    /// The one WHOOP entry every install has. Imported history is stored under it, and so are its strap's own readings.
    private static let strapId = "my-whoop"
    /// Where the wearer's own answers go (`JournalRead.nativeSource`).
    private static let ownAnswers = "noop-journal"
    /// Strain is stored from 0 to 100, as the WHOOP import stores it (`WhoopExportImporter.dayStrainToEffortScale`).
    private static let effortPerStrain = 100.0 / 21.0

    private static func writeStrap(_ file: SampleFile, _ time: SampleTime, timeline: SeedTimeline, area5: Area5Seed?,
                                   variant: SampleVariant, ledger: inout SeedRollbackLedger, to strap: WhoopStore) async throws {
        let nights = file.earlierDays + file.nights
        guard let first = nights.map(\.date).min() else { throw GooseSampleError("no nights") }
        try await strap.upsertDevice(id: strapId, mac: nil, name: file.strap.model)
        ledger.updatedDevice = true
        try strap.deviceRegistry.add(PairedDevice(
            id: strapId, brand: "WHOOP", model: file.strap.model, sourceKind: .historyBLE, capabilities: Set(Metric.allCases),
            status: .active, addedAt: Int(try time.day(first).atStartOfDay(time.zone)), lastSeenAt: Int(min(time.now, try time.moment(file.lastSync)))))

        let woke = timeline.wake
        var days: [DailyMetric] = [], series: [MetricPoint] = []
        for night in nights {
            let day = try time.day(night.date), isToday = day == time.today
            if isToday, woke > time.now { continue }
            // The day's strain is what the file had at its own hour. Before then it is still to come.
            let strain = isToday && !time.reachesTheFilesHour ? nil : night.strain * effortPerStrain
            let inBed = night.asleepMin + night.awakeMin
            days.append(DailyMetric(
                day: day.description, totalSleepMin: night.asleepMin, efficiency: night.asleepMin / inBed, deepMin: night.deepMin,
                remMin: night.remMin, lightMin: night.lightMin, disturbances: nil, restingHr: night.restingHr, avgHrv: night.hrvMs,
                recovery: night.recovery, strain: strain, exerciseCount: nil, spo2Pct: night.bloodOxygen,
                skinTempDevC: night.skinTempDiffC, respRateBpm: night.breathsPerMin))
            // The keys of a WHOOP import (`WhoopImporter`), as far as the file has them.
            let values: [(String, Double?)] = [
                ("recovery", night.recovery), ("strain", strain), ("rhr", Double(night.restingHr)), ("hrv", night.hrvMs),
                ("spo2", night.bloodOxygen), ("resp_rate", night.breathsPerMin), ("sleep_total_min", night.asleepMin),
                ("in_bed_min", inBed), ("sleep_deep_min", night.deepMin), ("sleep_rem_min", night.remMin),
                ("sleep_light_min", night.lightMin), ("awake_min", night.awakeMin), ("sleep_efficiency", night.asleepMin / inBed * 100),
                ("sleep_performance", night.sleepPerformance), ("sleep_need_min", Double(file.person.sleepNeedMin)),
            ]
            series += values.compactMap { key, value in value.map { MetricPoint(day: day.description, key: key, value: $0) } }
        }
        if let firstDay = days.map(\.day).min(), let lastDay = days.map(\.day).max() {
            ledger.dailyRange = (firstDay, lastDay)
        }
        ledger.metricKeys.formUnion(series.map(\.key))
        _ = try await strap.upsertDailyMetrics(days, deviceId: strapId)
        _ = try await strap.upsertMetricSeries(series, deviceId: strapId)

        if woke <= time.now, let night = file.nights.last {
            let inBed = night.asleepMin + night.awakeMin
            ledger.sleepStarts.append(Int(timeline.sleepStart))
            _ = try await strap.upsertSleepSessions([CachedSleepSession(
                startTs: Int(timeline.sleepStart), endTs: Int(woke), efficiency: night.asleepMin / inBed,
                restingHr: night.restingHr, avgHrv: night.hrvMs, stagesJSON: timeline.stagesJSON)], deviceId: strapId)
        }

        // Every reading is one the strap measured. Where it was off there is none, and nothing fills the gap.
        let stressWindow: (start: Int64, end: Int64)? = try area5.map { seed in
            let stressDay = try time.day(seed.daytimeStress.fromDay)
            let stressDayEnd = DoseDueSlots.instant(ofLocalSecond: 28 * 3_600, onDay: stressDay, zone: time.zone)
            return (woke, stressDayEnd)
        }
        var readings: [HRSample] = []
        for (start, stretch) in timeline.heartRate {
            for (index, bpm) in stretch.bpm.enumerated() {
                let at = start + Int64(index * stretch.everySec)
                if let window = stressWindow, at > window.start && at < window.end { continue }
                if at <= time.now { readings.append(HRSample(ts: Int(at), bpm: bpm)) }
            }
        }
        var rrSamples: [RRInterval] = []
        if let seed = area5 {
            let stressDay = try time.day(seed.daytimeStress.fromDay)
            for run in seed.daytimeStress.runs {
                let runStart = try time.instant(stressDay, minute: run.startMinute)
                let runEnd = runStart + Int64(run.hours) * 3_600
                for at in stride(from: runStart, to: runEnd, by: seed.daytimeStress.stepSec) where at <= time.now {
                    readings.append(HRSample(ts: Int(at), bpm: run.bpm))
                }
            }
            readings.sort { $0.ts < $1.ts }

            let rrStartSec = try time.moment(seed.rrHour.start)
            let rrStartMs = rrStartSec * 1_000
            let nowMs = time.now * 1_000
            var offsetMs: Int64 = 0
            rrSamples.reserveCapacity(seed.rrHour.pairs * seed.rrHour.rrMs.count)
            for _ in 0..<seed.rrHour.pairs {
                for ms in seed.rrHour.rrMs {
                    let beatStartMs = rrStartMs + offsetMs
                    let beatEndMs = beatStartMs + Int64(ms)
                    if beatEndMs <= nowMs {
                        rrSamples.append(RRInterval(ts: Int(beatStartMs / 1_000), rrMs: ms))
                    }
                    offsetMs += Int64(ms)
                }
            }
        }
        let battery = try (file.strap.charge?.readings ?? []).compactMap { reading -> BatterySample? in
            let at = try time.moment(reading.at)
            return at <= time.now ? BatterySample(ts: Int(at), soc: reading.percent, mv: nil) : nil
        }
        ledger.wroteStrapRecordings = true
        _ = try await strap.insert(Streams(hr: readings, rr: rrSamples, battery: battery), deviceId: strapId, clock: .imported)

        if let seed = area5 {
            let strip = seed.ecgStrip
            let ecgStart = try time.moment(strip.start)
            let completePackets = (0..<strip.packets).filter { ecgStart + Int64($0 + 1) <= time.now }.count
            if completePackets > 0 {
                var packetTemplate = Array(repeating: Int16(0), count: strip.sampleRate)
                for nonzero in strip.nonzeroInt16 {
                    packetTemplate[nonzero.offset] = nonzero.sample
                }
                let packets = (0..<completePackets).map { sequence in
                    EcgReadingPacketRow(sequence: sequence, strapSeconds: nil, strapSubseconds: nil,
                                        isPlaceholder: false, samples: packetTemplate)
                }
                let row = EcgReadingRow(
                    id: strip.id,
                    deviceId: strapId,
                    wrist: "unknown",
                    startTs: Int(ecgStart),
                    endTs: Int(ecgStart) + completePackets,
                    strapTerminalTs: nil,
                    resultCode: 0,
                    category: "unclassified",
                    averageHr: nil,
                    variabilityRaw: nil,
                    quality: nil,
                    unreadableMask: 0,
                    interruptions: 0,
                    sampleCount: completePackets * strip.sampleRate,
                    missingSegments: 0,
                    status: "completed"
                )
                ledger.ecgIds.append(strip.id)
                try await strap.saveEcgReading(row, packets: packets)
            }

            let source = SampleHealthspanSource(
                day: time.today.description,
                age: seed.healthspanInputs.age,
                sex: seed.healthspanInputs.sex.rawValue,
                sleepHours: seed.healthspanInputs.sleepHours,
                sleepConsistencyPct: seed.healthspanInputs.sleepConsistencyPct,
                dailySteps: seed.healthspanInputs.dailySteps,
                zone13MinPerWeek: seed.healthspanInputs.zone13MinPerWeek,
                zone45MinPerWeek: seed.healthspanInputs.zone45MinPerWeek,
                strengthMinPerWeek: seed.healthspanInputs.strengthMinPerWeek,
                vo2max: seed.healthspanInputs.vo2max,
                restingHR: seed.healthspanInputs.restingHR,
                leanMassPct: seed.healthspanInputs.leanMassPct
            )
            let encoded = try String(decoding: JSONEncoder().encode(source), as: UTF8.self)
            try strap.setThrowing(sampleHealthspanHostKey, value: encoded)
            ledger.hostStateKeys.append(sampleHealthspanHostKey)
        }
        try strap.setThrowing(sampleVariantHostKey, value: variant.rawValue)
        ledger.hostStateKeys.append(sampleVariantHostKey)

        let sessions = try file.activities.compactMap { session -> WorkoutRow? in
            let start = try time.moment(session.from), end = try time.moment(session.to)
            guard end <= time.now else { return nil }
            return WorkoutRow(startTs: Int(start), endTs: Int(end), sport: session.kind, source: "whoop", durationS: Double(end - start),
                              energyKcal: session.kcal, avgHr: nil, maxHr: session.peakHr, strain: session.strain * effortPerStrain,
                              distanceM: nil, zonesJSON: nil, notes: nil, steps: nil)
        }
        _ = try await strap.upsertWorkouts(sessions, deviceId: strapId)

        let meals = try file.food.meals.enumerated().compactMap { index, meal -> FoodLogEntry? in
            let at = try time.moment(meal.at)
            guard at <= time.now else { return nil }
            return FoodLogEntry(
                id: "sample-meal-\(index + 1)", loggedAt: Int(at), day: DoseDueSlots.logicalDay(nowSec: at, zone: time.zone).description,
                foodId: nil, name: meal.name, grams: nil, per100g: nil,
                totals: ["energy_kcal": meal.kcal, "protein_g": meal.protein, "carbs_g": meal.carbs, "fat_g": meal.fat],
                origin: .quick, createdAt: Int(at), updatedAt: Int(at))
        }
        if !meals.isEmpty {
            if try await !strap.saveFoodLogEntries(meals) { throw GooseSampleError("the meals were refused") }
            ledger.foodIds.append(contentsOf: meals.map(\.id))
        }

        // The answers have no time of their own. They are the ones given by the file's hour.
        if time.reachesTheFilesHour {
            let entries = file.behaviours.answered.sorted { $0.key < $1.key }.map {
                JournalEntry(day: time.today.description, question: $0.key, answeredYes: $0.value == "Yes", notes: nil)
            }
            ledger.ownJournalAnswers.append(contentsOf: entries.map { ($0.day, $0.question) })
            _ = try await strap.upsertJournal(entries, deviceId: ownAnswers)
        }
    }

    /// Validate elapsed minutes on the file's clock. Move every boundary by the same amount
    /// as wake-up so a change of clocks overnight cannot stretch or cut a stage.
    private struct SeedTimeline {
        let sleepStart: Int64
        let wake: Int64
        let stagesJSON: String
        let heartRate: [(start: Int64, stretch: SampleFile.HeartRate.Stretch)]

        init(_ file: SampleFile, fileTime: SampleTime, time: SampleTime) throws {
            let night = file.lastNight
            let fileStart = try fileTime.moment(night.inBedFrom)
            let fileWake = try fileTime.moment(night.to)
            wake = try time.moment(night.to)
            let shift = wake - fileWake
            sleepStart = fileStart + shift

            var at = fileStart
            let spans = try night.stages.map { stage -> String in
                guard stage.minutes > 0, Int64(stage.minutes) <= (fileWake - at) / 60 else {
                    throw GooseSampleError("the stages do not add up to the night")
                }
                let from = at + shift
                at += Int64(stage.minutes) * 60
                return "{\"start\":\(from),\"end\":\(at + shift),\"stage\":\"\(stage.name == "awake" ? "wake" : stage.name)\"}"
            }
            guard !spans.isEmpty, at == fileWake else { throw GooseSampleError("the stages do not add up to the night") }
            stagesJSON = "[\(spans.joined(separator: ","))]"
            heartRate = try file.heartRate.placed(fileTime: fileTime, time: time, night: fileStart...fileWake, shift: shift)
        }
    }

    // MARK: - The journal

    /// What happened, in the order it happened.
    private enum Happening {
        case mixed(SampleFile.Vial)
        case skipped([SampleFile.Slot])
        case taken([SampleFile.Dose])
    }

    private static func writeJournal(_ file: SampleFile, _ time: SampleTime, area5: Area5Seed?,
                                     ledger: inout SeedRollbackLedger, to journal: SqliteBiohackStore) async throws {
        // The person goes to bed at the same time every day of the file, so "at bed" is that time and none that is assumed.
        let bed = try SampleTime.minute(file.person.bedtime)
        for compound in file.compounds where compound.addedByUser == true {
            let custom = try own(compound, file)
            ledger.customCompoundIds.append(custom.id)
            try await journal.upsertCustomCompound(custom)
        }
        let customs = try await journal.listCustomCompounds()
        var programs: [(source: SampleFile.Program, record: ProgramRecord, schedules: [DoseSchedule])] = []
        for source in file.programs {
            let (record, schedules) = try program(source, file, time, customs)
            ledger.programIds.append(record.id)
            ledger.scheduleIds.append(contentsOf: schedules.map(\.id))
            _ = try await journal.saveProgramBundle(record, stackRecipe: nil, schedules: schedules, trial: nil)
            programs.append((source, record, schedules))
        }
        func schedule(_ programId: String, _ compoundId: String) throws -> DoseSchedule {
            guard let found = programs.first(where: { $0.source.id == programId })?.schedules.first(where: { $0.compoundId == compoundId })
            else { throw GooseSampleError("no program \(programId) with \(compoundId)") }
            return found
        }

        var vials: [String: InventoryLot] = [:]
        for vial in file.vials where vial.mixed == nil {
            let added = try await addDry(vial, to: journal)
            if let presetId = added.presetId { ledger.presetIds.append(presetId) }
            ledger.lotIds.append(added.id)
            vials[vial.name] = added
        }

        var happenings: [(at: Int64, order: Int, what: Happening)] = []
        for vial in file.vials { if let mixed = vial.mixed { happenings.append((try time.mixing(mixed), 0, .mixed(vial))) } }
        for slot in file.slots where slot.state == "skipped" {
            let at = try time.moment(slot.due)
            if let last = happenings.last, last.at == at, case .skipped(let slots) = last.what {
                happenings[happenings.count - 1].what = .skipped(slots + [slot])
            } else {
                happenings.append((at, 1, .skipped([slot])))
            }
        }
        for dose in file.doses {
            let at = try time.moment(dose.at)
            // The doses of one program at one time were taken with one tap.
            if let last = happenings.last, last.at == at, case .taken(let doses) = last.what, let program = dose.program,
               doses[0].program == program {
                happenings[happenings.count - 1].what = .taken(doses + [dose])
            } else {
                happenings.append((at, 2, .taken([dose])))
            }
        }
        let inOrder = happenings.enumerated().sorted {
            ($0.element.at, $0.element.order, $0.offset) < ($1.element.at, $1.element.order, $1.offset)
        }.map { $0.element }

        var loose = 0
        for (at, _, what) in inOrder where at <= time.now {
            switch what {
            case .mixed(let vial):
                let mixedLot = try await mix(vial, at: at, file, time, in: journal)
                if let presetId = mixedLot.presetId { ledger.presetIds.append(presetId) }
                ledger.lotIds.append(mixedLot.id)
                vials[vial.name] = mixedLot
            case .skipped(let slots):
                let due = try await DoseDueSlots.resolve(store: journal, nowSec: at, zone: time.zone).due
                for slot in slots {
                    let id = try schedule(slot.program, slot.compound).id
                    guard let open = due.first(where: { $0.scheduleId == id }) else { throw GooseSampleError("nothing to skip at \(slot.due)") }
                    ledger.suppressedSlotKeys.append(open.slotKey)
                    try await journal.suppressExternalRef(open.slotKey, reason: BiohackStoreConstants.suppressionReasonSlotSkipped,
                                                          suppressedAtEpochSec: at)
                }
            case .taken(let doses) where doses[0].program != nil:
                let takenIds = try await take(doses, at: at, vials: vials, time, in: journal) { try schedule($0.program ?? "", $0.compound) }
                ledger.doseIds.append(contentsOf: takenIds)
            case .taken(let doses):
                for dose in doses {
                    loose += 1
                    let loggedIds = try await log(dose, number: loose, at: at, vials: vials, file, time, customs, in: journal)
                    ledger.doseIds.append(contentsOf: loggedIds)
                }
            }
        }

        // A paused program is switched off, as the app does it. Its logged doses stay.
        for (source, record, schedules) in programs {
            guard let paused = source.pausedOn, try time.day(paused) <= time.today else { continue }
            var stopped = record
            stopped.active = false
            stopped.updatedAtEpochSec = try time.day(paused).atStartOfDay(time.zone)
            _ = try await journal.saveProgramBundle(stopped, stackRecipe: nil, schedules: schedules.map {
                var off = $0
                off.active = false
                return off
            }, trial: nil)
        }

        for date in Set((file.earlierDays + file.nights).map(\.date)).sorted() {
            let day = try time.day(date)
            try await journal.saveMetabolicLog(MetabolicDayLog(date: day.description, bedtimeEpochSec: try time.instant(day, minute: bed)))
        }

        if let seed = area5 {
            var rawPanels: [BiomarkerPanel] = []
            for draw in seed.bloodDraws where try time.moment(draw.at) <= time.now {
                let shiftedDate = try time.day(draw.localDate).description
                let spec = BiomarkerVault.specFor(draw.canonicalMarkerKey)
                let reading = BiomarkerReading(
                    markerKey: draw.canonicalMarkerKey,
                    displayName: spec?.displayName ?? draw.marker,
                    value: draw.value,
                    unit: draw.unit,
                    date: shiftedDate,
                    labName: "Sample panel"
                )
                rawPanels.append(BiomarkerPanel(
                    panelId: "sample_panel_\(shiftedDate)",
                    date: shiftedDate,
                    labName: "Sample panel",
                    readings: [reading]
                ))
            }
            let mergedPanels = BiomarkerVault.mergePanelsUnitSafe(primaryPanels: rawPanels, secondaryPanels: [])
            for panel in mergedPanels {
                try await journal.saveBiomarkerPanel(panel)
            }
        }
    }

    /// The user's own compound, with no usual dose and no curve, because the file gives neither.
    private static func own(_ compound: SampleFile.Compound, _ file: SampleFile) throws -> PkCompoundSpec {
        guard let dose = file.doses.first(where: { $0.compound == compound.id }) else {
            throw GooseSampleError("\(compound.name) has no dose to take its unit and route from")
        }
        let unit = try doseUnit(dose.unit)
        return PkCompoundSpec(
            id: compound.id, name: compound.name, category: .custom, defaultRoute: try doseRoute(dose.route),
            defaultFormulation: .immediateRelease, unitFamily: unit.family, defaultDose: DoseQuantity(0, unit),
            model: .homeostaticIntake(.init(refusalReason: "There is no curve for this compound.")),
            provenance: PkProvenance(sourceTier: .userCustom, citation: "Added by the user"), qualitativeNotes: "")
    }

    private static func spec(_ compoundId: String, _ customs: [PkCompoundSpec]) throws -> PkCompoundSpec {
        guard let spec = PkCompoundCatalog.spec(compoundId, customCompounds: customs) else {
            throw GooseSampleError("no compound \(compoundId)")
        }
        return spec
    }

    /// A vial with no water in it yet.
    private static func addDry(_ vial: SampleFile.Vial, to journal: SqliteBiohackStore) async throws -> InventoryLot {
        let preset = try PkPreset(id: "preset:sample:\(vial.name)", compoundId: vial.compound, label: "Vial \(vial.name)",
                                  mode: .vialReconstitution, vialMg: vial.massMg, defaultCountOrDose: vial.doseMg, unit: .mg)
        let lot = try InventoryLot(id: "lot:sample:\(vial.name)", compoundId: vial.compound, presetId: preset.id, label: preset.label,
                                   mode: .vialReconstitution, initialAmount: vial.massMg, unitLabel: "mg", vialMg: vial.massMg)
        try await journal.upsertPreset(preset)
        try await journal.saveInventoryLot(lot)
        return lot
    }

    /// Mixes a vial beside the ones that are open: a new one does not close the last.
    private static func mix(_ vial: SampleFile.Vial, at: Int64, _ file: SampleFile, _ time: SampleTime,
                            in journal: SqliteBiohackStore) async throws -> InventoryLot {
        guard let water = vial.waterMl, let mixed = vial.mixed, let useBy = vial.useBy else {
            throw GooseSampleError("Vial \(vial.name) is mixed and has no water or no last day")
        }
        let days = try time.day(useBy).epochDay - time.day(mixed).epochDay
        let route = try file.doses.first { $0.compound == vial.compound }.map { try doseRoute($0.route) } ?? .subcutaneous
        return try await journal.reconstituteAndActivateVial(ReconstituteVialInput(
            compoundId: vial.compound, label: "Vial \(vial.name)", vialMg: vial.massMg, diluentMl: water, targetDoseAmount: vial.doseMg,
            targetDoseUnit: .mg, lowThresholdDoses: 0, shelfLifeDays: Int(days), route: route, reconstitutedAtEpochSec: at, deactivatePreviousLots: false)).lot
    }

    /// Takes due doses in one write, each from the vial the file names, or from none.
    private static func take(_ doses: [SampleFile.Dose], at: Int64, vials: [String: InventoryLot], _ time: SampleTime,
                             in journal: SqliteBiohackStore, schedule: (SampleFile.Dose) throws -> DoseSchedule) async throws -> [String] {
        let due = try await DoseDueSlots.resolve(store: journal, nowSec: at, zone: time.zone).due
        var keys: [String] = [], shown: [String: ShownDose] = [:], sites: [String: IntakeSiteDecision] = [:], lots: [String: IntakeLotDecision] = [:]
        for dose in doses {
            let id = try schedule(dose).id, quantity = DoseQuantity(dose.amount, try doseUnit(dose.unit)), route = try doseRoute(dose.route)
            guard let open = due.first(where: { $0.scheduleId == id }), open.quantity == quantity, open.route == route else {
                throw GooseSampleError("\(dose.compound) was not due as the file has it at \(dose.at)")
            }
            keys.append(open.slotKey)
            shown[open.slotKey] = ShownDose(open)
            if let site = try injectionSite(dose.site) { sites[id] = .confirmed(site, source: .userPicked) }
            lots[id] = try lot(dose, vials)
        }
        guard case .committed(let receipt) = try await IntakeCommit.takeDue(
            slotKeys: keys, shown: shown, siteDecisions: sites, lotDecisions: lots, store: journal, nowMs: at * 1_000, zone: time.zone),
            receipt.itemReceipts.count == doses.count else { throw GooseSampleError("the doses of \(doses[0].at) were not taken") }
        return receipt.itemReceipts.map(\.doseId)
    }

    /// Logs one dose by hand, as the Log sheet does.
    private static func log(_ dose: SampleFile.Dose, number: Int, at: Int64, vials: [String: InventoryLot], _ file: SampleFile,
                            _ time: SampleTime, _ customs: [PkCompoundSpec], in journal: SqliteBiohackStore) async throws -> [String] {
        let compound = try spec(dose.compound, customs)
        var site = IntakeSiteDecision.notRecorded
        if let named = try injectionSite(dose.site) { site = .confirmed(named, source: .userPicked) }
        let draft = PendingDoseDraft(
            requestId: "sample-\(number)", compoundId: compound.id, compoundName: compound.name,
            amount: .known(value: dose.amount, unit: try doseUnit(dose.unit)), route: try doseRoute(dose.route),
            formulation: compound.defaultFormulation, site: site, lot: try lot(dose, vials), zoneId: file.person.timeZone)
        let commit = try PendingDoseCommit.make(draft, lots: try await journal.lots(for: [draft]),
                                                nowMs: at * 1_000, zone: time.zone, customCompounds: customs).get()
        let receipt = try await journal.commitDoseWithReceipt(
            try commit.event(tapMs: at * 1_000), stackCaptureId: "commit:\(draft.requestId)", commitUtcMs: at * 1_000,
            requestId: draft.requestId, payloadHash: commit.draftHash)
        return receipt.insertedDoseIds
    }

    private static func lot(_ dose: SampleFile.Dose, _ vials: [String: InventoryLot]) throws -> IntakeLotDecision {
        guard let name = dose.vial else { return .notRecorded }
        guard let vial = vials[name] else { throw GooseSampleError("Vial \(name) was not mixed by \(dose.at)") }
        return .confirmed(lotId: vial.id, presetId: vial.presetId, source: .userPicked)
    }

    private static func program(_ source: SampleFile.Program, _ file: SampleFile, _ time: SampleTime,
                                _ customs: [PkCompoundSpec]) throws -> (ProgramRecord, [DoseSchedule]) {
        let kind: ProgramKind = switch source.kind {
        case "titration": .titration
        case "trial": .nof1Trial
        case "daily stack", "daily": .stack
        default: .cycle
        }
        let pattern = try SamplePattern(source.when)
        let startDay = try time.day(source.started)
        let start = try time.instant(startDay, minute: pattern.minute)
        // One compound for each item. A program with steps has one compound, and its name is the program's.
        let doses: [(name: String, steps: [(dose: DoseQuantity, count: Int)])]
        if let steps = source.steps {
            doses = [(source.name, try steps.map { (DoseQuantity($0.amount, try doseUnit($0.unit)), $0.doses) })]
        } else {
            doses = try (source.items ?? []).map { item in
                let words = item.components(separatedBy: " ")
                guard words.count > 2, let amount = Double(words[words.count - 2]) else { throw GooseSampleError("no dose in \(item)") }
                return (words.dropLast(2).joined(separator: " "), [(DoseQuantity(amount, try doseUnit(words[words.count - 1])), 28)])
            }
        }
        let schedules = try doses.map { name, steps -> DoseSchedule in
            guard let id = file.compounds.first(where: { $0.name == name })?.id else { throw GooseSampleError("no compound named \(name)") }
            let compound = try spec(id, customs)
            let route = try file.doses.first { $0.program == source.id && $0.compound == id }.map { try doseRoute($0.route) }
            return try DoseSchedule(
                id: doses.count == 1 ? source.id : "\(source.id)_\(id)", compoundId: compound.id, startEpochSec: start,
                steps: steps.enumerated().map { index, step in
                    TitrationStep(stepIndex: index, doseQuantity: step.dose, intervalHours: pattern.intervalHours,
                                  durationDays: step.count * Int(pattern.intervalHours / 24), targetLocalMin: pattern.minute)
                },
                route: route ?? compound.defaultRoute, formulation: compound.defaultFormulation, programId: source.id,
                cycleOnDays: pattern.daysOn, cycleOffDays: pattern.daysOff,
                cycleAnchorDayIso: pattern.daysOn == nil ? nil : startDay.description,
                stepAdvanceMode: steps.count > 1 ? .actualDoseAligned : .calendar)
        }
        let record = try ProgramRecord(
            id: source.id, title: source.name, kind: kind, startDayIso: startDay.description, cycleOnDays: pattern.daysOn,
            cycleOffDays: pattern.daysOff, timezoneId: file.person.timeZone, stepAdvanceMode: schedules[0].stepAdvanceMode,
            createdAtEpochSec: start, updatedAtEpochSec: start)
        return (record, schedules)
    }

    // MARK: - The file's words

    private static func doseUnit(_ text: String) throws -> DoseUnit {
        guard let unit = DoseUnit.allCases.first(where: { $0.symbol == text }) else { throw GooseSampleError("no unit \(text)") }
        return unit
    }

    private static func doseRoute(_ text: String) throws -> Route {
        guard let route = Route.allCases.first(where: { $0.label == text }) else { throw GooseSampleError("no route \(text)") }
        return route
    }

    private static func injectionSite(_ text: String?) throws -> InjectionSite? {
        guard let text else { return nil }
        guard let site = InjectionSite.allCases.first(where: { GooseFormatter.site($0.rawValue) == text }) else {
            throw GooseSampleError("no site \(text)")
        }
        return site
    }
}

/// The file's local times as moments, on its own clock or on the phone's.
private struct SampleTime {
    let zone: PkZone
    let now: Int64
    /// The day `now` is in, 04:00 to 04:00.
    let today: PkLocalDate
    /// Whether it is 21:00 yet. The file gives some things for the whole day so far, with no time.
    let reachesTheFilesHour: Bool
    private let shift: Int64

    init(_ file: SampleFile, _ clock: GooseSampleClock) throws {
        let day = try Self.date(file.day)
        switch clock {
        case .file:
            guard let named = TimeZone(identifier: file.person.timeZone) else { throw GooseSampleError("no zone \(file.person.timeZone)") }
            zone = .timeZone(named)
            now = try Self.moment(file.asOf, shift: 0, zone: .timeZone(named))
            shift = 0
        case .phone(let phoneNow, let phoneZone):
            zone = phoneZone
            now = phoneNow
            shift = DoseDueSlots.logicalDay(nowSec: phoneNow, zone: phoneZone).epochDay - day.epochDay
        }
        today = day.plusDays(shift)
        reachesTheFilesHour = try Self.moment(file.asOf, shift: shift, zone: zone) <= now
    }

    /// `2026-12-18`
    func day(_ text: String) throws -> PkLocalDate { try Self.date(text).plusDays(shift) }

    /// `2026-12-18T07:30`
    func moment(_ text: String) throws -> Int64 { try Self.moment(text, shift: shift, zone: zone) }

    /// The file says which day a vial was mixed and not when. Noon is in that day, and before its first dose.
    func mixing(_ day: String) throws -> Int64 { try moment(day + "T12:00") }

    func instant(_ day: PkLocalDate, minute: Int) throws -> Int64 {
        DoseDueSlots.instant(ofLocalSecond: Int64(minute) * 60, onDay: day, zone: zone)
    }

    /// `07:30` as minutes after midnight.
    static func minute(_ text: String) throws -> Int {
        let parts = text.split(separator: ":").compactMap { Int($0) }
        guard parts.count == 2, (0..<24).contains(parts[0]), (0..<60).contains(parts[1]) else { throw GooseSampleError("no time \(text)") }
        return parts[0] * 60 + parts[1]
    }

    private static func date(_ text: String) throws -> PkLocalDate {
        guard let date = PkLocalDate(iso: text) else { throw GooseSampleError("no date \(text)") }
        return date
    }

    private static func moment(_ text: String, shift: Int64, zone: PkZone) throws -> Int64 {
        let parts = text.components(separatedBy: "T")
        guard parts.count == 2 else { throw GooseSampleError("no moment \(text)") }
        let day = try date(parts[0]).plusDays(shift)
        return zone.epochSec(ofLocalSeconds: day.epochDay * 86_400 + Int64(try minute(parts[1])) * 60)
    }
}

/// `Mon to Sat, 07:30`, `Saturdays, 21:00` or `Every day, 22:30`, as a schedule stores it. A schedule has no weekdays: days on
/// and off count from the day it started, so `Mon to Sat` is six on and one off from a Monday.
private struct SamplePattern {
    let minute: Int
    let intervalHours: Double
    let daysOn: Int?
    let daysOff: Int?

    init(_ text: String) throws {
        let parts = text.components(separatedBy: ", ")
        guard parts.count == 2 else { throw GooseSampleError("no pattern \(text)") }
        minute = try SampleTime.minute(parts[1])
        let week = ["Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun"]
        let ends = parts[0].components(separatedBy: " to ").compactMap { week.firstIndex(of: $0) }
        if ends.count == 2 {
            let on = (ends[1] - ends[0] + 7) % 7 + 1
            (intervalHours, daysOn, daysOff) = (24, on, 7 - on)
        } else if parts[0] == "Every day" {
            (intervalHours, daysOn, daysOff) = (24, nil, nil)
        } else if week.contains(where: { parts[0].hasPrefix($0) && parts[0].hasSuffix("days") }) {
            (intervalHours, daysOn, daysOff) = (168, nil, nil)
        } else {
            throw GooseSampleError("no pattern \(text)")
        }
    }
}

/// The parts of `sample-person.json` that are facts. The rest is worked out from them and is not read here.
private struct SampleFile: Decodable {
    struct Person: Decodable {
        let timeZone: String
        let bedtime: String
        let wakeTime: String
        let sleepNeedMin: Int
        let maxHr: Int?
    }

    struct Strap: Decodable {
        struct Charge: Decodable {
            /// `["2026-12-20T20:00", 100]`
            struct Reading: Decodable {
                let at: String
                let percent: Double

                init(from decoder: Decoder) throws {
                    var pair = try decoder.unkeyedContainer()
                    at = try pair.decode(String.self)
                    percent = try pair.decode(Double.self)
                }
            }

            let readings: [Reading]
        }

        let model: String
        let charge: Charge?
    }

    struct Compound: Decodable {
        let id: String
        let name: String
        let addedByUser: Bool?
    }

    struct Night: Decodable {
        let date: String
        let recovery: Double
        let hrvMs: Double
        let restingHr: Int
        let asleepMin: Double
        let sleepPerformance: Double
        let breathsPerMin: Double
        let skinTempDiffC: Double
        let strain: Double
        let bloodOxygen: Double
        let deepMin: Double
        let remMin: Double
        let lightMin: Double
        let awakeMin: Double
    }

    struct LastNight: Decodable {
        /// `["deep", 47]`
        struct Stage: Decodable {
            let name: String
            let minutes: Int

            init(from decoder: Decoder) throws {
                var pair = try decoder.unkeyedContainer()
                name = try pair.decode(String.self)
                minutes = try pair.decode(Int.self)
            }
        }

        let inBedFrom: String
        let to: String
        let stages: [Stage]
    }

    struct HeartRate: Decodable {
        struct Stretch: Decodable {
            let from: String
            let everySec: Int
            let bpm: [Int]
        }

        let readings: [Stretch]

        /// In the sample file a break longer than 15 minutes means the strap was off. Move the
        /// whole continuous trace crossing sleep with wake-up, including its lead-in and tail.
        /// Separate traces (such as the ride) keep their own local start.
        func placed(fileTime: SampleTime, time: SampleTime, night: ClosedRange<Int64>, shift: Int64) throws
            -> [(start: Int64, stretch: Stretch)] {
            let gap: Int64 = 15 * 60
            let source = try readings.filter { !$0.bpm.isEmpty }.map { stretch in
                let start = try fileTime.moment(stretch.from)
                let (duration, overflow) = Int64(stretch.bpm.count - 1).multipliedReportingOverflow(by: Int64(stretch.everySec))
                guard stretch.everySec > 0, !overflow, duration <= (PkLocalDate.maxEpochDay + 1) * 86_400 - start else {
                    throw GooseSampleError("invalid heart rate interval")
                }
                return (start: start, end: start + duration, stretch: stretch)
            }
            var placed: [(start: Int64, stretch: Stretch)] = []
            var first = 0
            var previousEnd: Int64?
            for (i, last) in source.enumerated() {
                if i + 1 < source.count {
                    let distance = source[i + 1].start - last.end
                    guard distance > 0 else { throw GooseSampleError("overlapping heart rate stretches") }
                    if distance <= gap { continue }
                }
                let head = source[first]
                let offset = night.overlaps(head.start...last.end) ? shift : try time.moment(head.stretch.from) - head.start
                if let previousEnd, head.start + offset - previousEnd <= gap {
                    throw GooseSampleError("missing break between heart rate traces")
                }
                for part in source[first...i] { placed.append((part.start + offset, part.stretch)) }
                previousEnd = last.end + offset
                first = i + 1
            }
            return placed
        }
    }

    struct Behaviours: Decodable { let answered: [String: String] }

    struct Activity: Decodable {
        let kind: String
        let from: String
        let to: String
        let kcal: Double
        let strain: Double
        let peakHr: Int
    }

    struct Food: Decodable {
        struct Meal: Decodable {
            let at: String
            let name: String
            let kcal: Double
            let protein: Double
            let carbs: Double
            let fat: Double
        }

        let meals: [Meal]
    }

    struct Vial: Decodable {
        let name: String
        let compound: String
        let massMg: Double
        let waterMl: Double?
        let mixed: String?
        let useBy: String?
        let doseMg: Double
    }

    struct Program: Decodable {
        struct Step: Decodable {
            let amount: Double
            let unit: String
            let doses: Int
        }

        let id: String
        let name: String
        let kind: String
        let items: [String]?
        let when: String
        let started: String
        let pausedOn: String?
        let steps: [Step]?
    }

    struct Dose: Decodable {
        let at: String
        let compound: String
        let amount: Double
        let unit: String
        let route: String
        let site: String?
        let vial: String?
        let program: String?
    }

    struct Slot: Decodable {
        let due: String
        let program: String
        let compound: String
        let state: String
    }

    struct RawDaytimeStress: Decodable {
        struct Run: Decodable {
            let clock: String
            let hours: Int
            let bpm: Int

            init(from decoder: Decoder) throws {
                var tuple = try decoder.unkeyedContainer()
                clock = try tuple.decode(String.self)
                hours = try tuple.decode(Int.self)
                bpm = try tuple.decode(Int.self)
                if !tuple.isAtEnd {
                    throw DecodingError.dataCorruptedError(in: tuple, debugDescription: "extra daytimeStress run field")
                }
            }
        }

        let fromDay: String
        let runs: [Run]
        let stepSec: Int
        let mode: String
    }

    struct RawRrHour: Decodable {
        let start: String
        let pairs: Int
        let rrMs: [Int]
    }

    struct RawEcgStrip: Decodable {
        struct NonzeroSample: Decodable {
            let offset: Int
            let value: Int

            init(from decoder: Decoder) throws {
                var tuple = try decoder.unkeyedContainer()
                offset = try tuple.decode(Int.self)
                value = try tuple.decode(Int.self)
                if !tuple.isAtEnd {
                    throw DecodingError.dataCorruptedError(in: tuple, debugDescription: "extra ecgStrip nonzeroInt16 field")
                }
            }
        }

        let id: String
        let start: String
        let sampleRate: Int
        let packets: Int
        let nonzeroInt16: [NonzeroSample]
    }

    struct RawBloodDraw: Decodable {
        let at: String
        let marker: String
        let value: Double
        let unit: String

        init(from decoder: Decoder) throws {
            var tuple = try decoder.unkeyedContainer()
            at = try tuple.decode(String.self)
            marker = try tuple.decode(String.self)
            value = try tuple.decode(Double.self)
            unit = try tuple.decode(String.self)
            if !tuple.isAtEnd {
                throw DecodingError.dataCorruptedError(in: tuple, debugDescription: "extra bloodDraws field")
            }
        }
    }

    struct RawHealthspanInputs: Decodable {
        let age: Double
        let sex: String
        let sleepHours: Double
        let sleepConsistencyPct: Double
        let dailySteps: Double
        let zone13MinPerWeek: Double
        let zone45MinPerWeek: Double
        let strengthMinPerWeek: Double
        let vo2max: Double
        let restingHR: Double
        let leanMassPct: Double?
    }

    let person: Person
    let asOf: String
    let day: String
    let lastSync: String
    let strap: Strap
    let compounds: [Compound]
    let earlierDays: [Night]
    let nights: [Night]
    let lastNight: LastNight
    let heartRate: HeartRate
    let behaviours: Behaviours
    let activities: [Activity]
    let food: Food
    let vials: [Vial]
    let programs: [Program]
    let doses: [Dose]
    let slots: [Slot]
    let daytimeStress: RawDaytimeStress?
    let rrHour: RawRrHour?
    let ecgStrip: RawEcgStrip?
    let bloodDraws: [RawBloodDraw]?
    let healthspanInputs: RawHealthspanInputs?
}

/// Validated optional Area 5 inputs from `sample-person.json` (`DC-P3TVS-011`).
/// Enforces all-or-none presence, positive counts, sorted non-overlapping bounds, finite non-negative measures,
/// no timestamps after `asOf`, and zero external file paths before any store write runs.
private struct Area5Seed {
    struct DaytimeStressSeed {
        struct Run {
            let startMinute: Int
            let hours: Int
            let bpm: Int
        }

        let fromDay: String
        let runs: [Run]
        let stepSec: Int
    }

    struct RrHourSeed {
        let start: String
        let pairs: Int
        let rrMs: [Int]
    }

    struct EcgStripSeed {
        struct NonzeroSample {
            let offset: Int
            let sample: Int16
        }

        let id: String
        let start: String
        let sampleRate: Int
        let packets: Int
        let nonzeroInt16: [NonzeroSample]
    }

    struct BloodDrawSeed {
        let at: String
        let localDate: String
        let marker: String
        let canonicalMarkerKey: String
        let value: Double
        let unit: String
    }

    struct HealthspanInputsSeed {
        let age: Double
        let sex: HealthspanEngine.Sex
        let sleepHours: Double
        let sleepConsistencyPct: Double
        let dailySteps: Double
        let zone13MinPerWeek: Double
        let zone45MinPerWeek: Double
        let strengthMinPerWeek: Double
        let vo2max: Double
        let restingHR: Double
        let leanMassPct: Double?
    }

    let daytimeStress: DaytimeStressSeed
    let rrHour: RrHourSeed
    let ecgStrip: EcgStripSeed
    let bloodDraws: [BloodDrawSeed]
    let healthspanInputs: HealthspanInputsSeed

    private static func hasExternalPath(_ text: String, allowRatioSlash: Bool = false) -> Bool {
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        let lowered = trimmed.lowercased()
        if trimmed.contains("\\") || trimmed.contains("..") || lowered.contains("://") || lowered.hasPrefix("file:")
            || trimmed.hasPrefix("/") || trimmed.hasPrefix("~/")
            || lowered.hasSuffix(".pdf") || lowered.hasSuffix(".csv") || lowered.hasSuffix(".json") || lowered.hasSuffix(".sqlite") {
            return true
        }
        if !allowRatioSlash && (trimmed.contains("/") || trimmed.contains(":")) {
            return true
        }
        return false
    }

    static func validate(from file: SampleFile, fileTime: SampleTime, variant: SampleVariant) throws -> Area5Seed? {
        let presentCount = [
            file.daytimeStress != nil,
            file.rrHour != nil,
            file.ecgStrip != nil,
            file.bloodDraws != nil,
            file.healthspanInputs != nil,
        ].filter { $0 }.count

        if presentCount == 0 {
            if variant == .area5 {
                throw GooseSampleError("area5 variant requires all five Area 5 input fields")
            }
            return nil
        }
        guard presentCount == 5,
              let rawStress = file.daytimeStress,
              let rawRr = file.rrHour,
              let rawEcg = file.ecgStrip,
              let rawDraws = file.bloodDraws,
              let rawHealthspan = file.healthspanInputs
        else {
            throw GooseSampleError("area5 fields must be all present or all absent")
        }

        // 1. Daytime stress runs
        guard rawStress.mode == "dayRelative",
              rawStress.stepSec > 0,
              3_600 % rawStress.stepSec == 0,
              !rawStress.runs.isEmpty
        else {
            throw GooseSampleError("invalid daytimeStress specification")
        }
        let stressDay = try fileTime.day(rawStress.fromDay)
        var previousRunEndMin = 0
        var validatedRuns: [DaytimeStressSeed.Run] = []
        for run in rawStress.runs {
            let startMin = try SampleTime.minute(run.clock)
            guard run.hours > 0, (25...250).contains(run.bpm) else {
                throw GooseSampleError("invalid daytimeStress run \(run.clock)")
            }
            let endMin = startMin + run.hours * 60
            guard startMin >= previousRunEndMin, endMin <= 1_440 else {
                throw GooseSampleError("unsorted or overlapping daytimeStress run \(run.clock)")
            }
            let runEndEpoch = try fileTime.instant(stressDay, minute: startMin) + Int64(run.hours) * 3_600
            guard runEndEpoch <= fileTime.now else {
                throw GooseSampleError("daytimeStress run \(run.clock) ends after asOf")
            }
            previousRunEndMin = endMin
            validatedRuns.append(.init(startMinute: startMin, hours: run.hours, bpm: run.bpm))
        }

        // 2. R-R hour
        guard rawRr.pairs > 0,
              !rawRr.rrMs.isEmpty,
              rawRr.rrMs.allSatisfy({ (200...3_000).contains($0) })
        else {
            throw GooseSampleError("invalid rrHour specification")
        }
        let rrStartSec = try fileTime.moment(rawRr.start)
        let pairDurationMs = rawRr.rrMs.reduce(Int64(0)) { $0 + Int64($1) }
        guard rrStartSec * 1_000 + Int64(rawRr.pairs) * pairDurationMs <= fileTime.now * 1_000 else {
            throw GooseSampleError("rrHour extends after asOf")
        }

        // 3. ECG strip
        let stripId = rawEcg.id.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !stripId.isEmpty,
              !hasExternalPath(stripId),
              rawEcg.sampleRate == EcgReadingRow.sampleRateHz,
              rawEcg.packets > 0,
              !rawEcg.nonzeroInt16.isEmpty
        else {
            throw GooseSampleError("invalid ecgStrip specification")
        }
        let ecgStartSec = try fileTime.moment(rawEcg.start)
        guard ecgStartSec + Int64(rawEcg.packets) <= fileTime.now else {
            throw GooseSampleError("ecgStrip extends after asOf")
        }
        var previousOffset = -1
        var validatedNonzero: [EcgStripSeed.NonzeroSample] = []
        for entry in rawEcg.nonzeroInt16 {
            guard (0..<rawEcg.sampleRate).contains(entry.offset),
                  entry.offset > previousOffset,
                  let sample = Int16(exactly: entry.value)
            else {
                throw GooseSampleError("invalid ecgStrip nonzeroInt16 entry at \(entry.offset)")
            }
            previousOffset = entry.offset
            validatedNonzero.append(.init(offset: entry.offset, sample: sample))
        }

        // 4. Blood draws
        guard !rawDraws.isEmpty else {
            throw GooseSampleError("bloodDraws must not be empty")
        }
        var previousDrawSec: Int64 = .min
        var seenDrawDates: Set<String> = []
        var validatedDraws: [BloodDrawSeed] = []
        for draw in rawDraws {
            guard !hasExternalPath(draw.marker),
                  !hasExternalPath(draw.unit, allowRatioSlash: true),
                  draw.value.isFinite,
                  draw.value >= 0
            else {
                throw GooseSampleError("invalid bloodDraws value or external path for \(draw.marker)")
            }
            let drawSec = try fileTime.moment(draw.at)
            guard drawSec > previousDrawSec else {
                throw GooseSampleError("bloodDraws must be strictly sorted ascending")
            }
            guard drawSec <= fileTime.now else {
                throw GooseSampleError("blood draw \(draw.at) is after asOf")
            }
            let parts = draw.at.components(separatedBy: "T")
            guard parts.count == 2 else {
                throw GooseSampleError("invalid blood draw moment \(draw.at)")
            }
            let localDate = try fileTime.day(parts[0]).description
            guard seenDrawDates.insert(localDate).inserted else {
                throw GooseSampleError("duplicate blood draw panel date \(localDate)")
            }
            let canonicalMarker = BiomarkerVault.canonicalMarkerKey(draw.marker)
            let canonicalUnit = BiomarkerVault.canonicalUnitToken(draw.unit)
            guard !canonicalMarker.isEmpty, !canonicalUnit.isEmpty else {
                throw GooseSampleError("blank canonical marker or unit in bloodDraws")
            }
            previousDrawSec = drawSec
            validatedDraws.append(.init(
                at: draw.at,
                localDate: parts[0],
                marker: draw.marker,
                canonicalMarkerKey: canonicalMarker,
                value: draw.value,
                unit: draw.unit
            ))
        }

        // 5. Healthspan inputs
        guard rawHealthspan.age.isFinite, rawHealthspan.age > 0,
              let parsedSex = HealthspanEngine.Sex(rawValue: rawHealthspan.sex)
        else {
            throw GooseSampleError("invalid healthspanInputs age or sex")
        }
        let measures = [
            rawHealthspan.sleepHours,
            rawHealthspan.sleepConsistencyPct,
            rawHealthspan.dailySteps,
            rawHealthspan.zone13MinPerWeek,
            rawHealthspan.zone45MinPerWeek,
            rawHealthspan.strengthMinPerWeek,
            rawHealthspan.vo2max,
            rawHealthspan.restingHR,
        ]
        guard measures.allSatisfy({ $0.isFinite && $0 >= 0 }),
              rawHealthspan.sleepConsistencyPct <= 100,
              rawHealthspan.leanMassPct.map({ $0.isFinite && $0 >= 0 && $0 <= 100 }) ?? true
        else {
            throw GooseSampleError("non-finite or out-of-range healthspanInputs component")
        }

        return Area5Seed(
            daytimeStress: .init(fromDay: rawStress.fromDay, runs: validatedRuns, stepSec: rawStress.stepSec),
            rrHour: .init(start: rawRr.start, pairs: rawRr.pairs, rrMs: rawRr.rrMs),
            ecgStrip: .init(id: stripId, start: rawEcg.start, sampleRate: rawEcg.sampleRate,
                            packets: rawEcg.packets, nonzeroInt16: validatedNonzero),
            bloodDraws: validatedDraws,
            healthspanInputs: .init(
                age: rawHealthspan.age,
                sex: parsedSex,
                sleepHours: rawHealthspan.sleepHours,
                sleepConsistencyPct: rawHealthspan.sleepConsistencyPct,
                dailySteps: rawHealthspan.dailySteps,
                zone13MinPerWeek: rawHealthspan.zone13MinPerWeek,
                zone45MinPerWeek: rawHealthspan.zone45MinPerWeek,
                strengthMinPerWeek: rawHealthspan.strengthMinPerWeek,
                vo2max: rawHealthspan.vo2max,
                restingHR: rawHealthspan.restingHR,
                leanMassPct: rawHealthspan.leanMassPct
            )
        )
    }
}
