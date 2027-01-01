import Foundation
import GooseAppState
import GooseBiohack
import StrandAnalytics
import StrandCore
import WhoopProtocol
import WhoopStore

/// Real-root 4-patient launch seeder (`-GOOSE_PATIENT_SEED A|B|C|WHOOP_ONLY`) for Gate A & Loop 3 Simulator captures.
/// Seeds real `goose_biohack.sqlite` AND companion `whoop_store.sqlite` (30 distinct nights of sleep sessions with
/// real stage JSON, daily metrics, workouts, and overnight HR streams) for `A`, `B`, and `WHOOP_ONLY` (0 doses),
/// while leaving Patient `C` genuinely empty Day-1. Never touches real user data.
///
/// `SAMPLE` is the one sample person, from `sample-person.json` (`GooseSamplePerson`): Tue 22 December 2026, 21:00, in Perth.
/// `EMPTY` is a new user at that same moment. The other patients go when the last screen no longer needs them.
enum GooseThreePatientBoot {
    static let launchArgument = "-GOOSE_PATIENT_SEED"
    static let sampleVariantArgument = "-GOOSE_SAMPLE_VARIANT"

    enum Patient: String, CaseIterable, Sendable {
        case a = "A" // Dense
        case b = "B" // Alternate Denver (America/Denver)
        case c = "C" // Empty Day-1 Auckland (Pacific/Auckland)
        case whoopOnly = "WHOOP_ONLY" // 30 nights of WHOOP data, 0 doses/lots
        case sample = "SAMPLE" // The one sample person
        case empty = "EMPTY" // A new user on the sample person's day

        var timeZoneId: String {
            switch self {
            case .a, .whoopOnly: "UTC"
            case .b: "America/Denver"
            case .c: "Pacific/Auckland"
            case .sample, .empty: "Australia/Perth"
            }
        }

        var nowEpochSec: Int64 {
            switch self {
            case .a: 1_797_733_800 // Patient A fixed synthetic clock
            case .b: 1_805_166_600 // Mon Mar 15, 2027 21:10 MDT (America/Denver)
            case .c: 1_809_372_000 // Tue May 4, 2027 07:20 NZST (Pacific/Auckland)
            case .whoopOnly: 1_802_000_000 // Fixed synthetic clock for WHOOP-only user
            case .sample, .empty: 1_797_944_400 // Tue Dec 22, 2026 21:00 AWST (Australia/Perth), `asOf` in the file
            }
        }

        var deviceId: String {
            "synthetic_seed_\(rawValue.lowercased())"
        }

        var deviceLabel: String {
            switch self {
            case .a: "Synthetic Seed A"
            case .b: "Synthetic Seed B"
            case .c: "Synthetic Seed C"
            case .whoopOnly: "WHOOP 5.0 (Seed)"
            case .sample, .empty: "WHOOP" // not written: the file names the strap
            }
        }
    }

    static func requestedPatient(from arguments: [String] = ProcessInfo.processInfo.arguments) -> Patient? {
        guard let idx = arguments.firstIndex(of: launchArgument), idx + 1 < arguments.count else { return nil }
        return Patient(rawValue: arguments[idx + 1].uppercased())
    }

    static func requestedSampleVariant(from arguments: [String] = ProcessInfo.processInfo.arguments) -> SampleVariant? {
        guard let idx = arguments.firstIndex(of: sampleVariantArgument), idx + 1 < arguments.count else { return nil }
        return SampleVariant(rawValue: arguments[idx + 1].trimmingCharacters(in: .whitespacesAndNewlines).lowercased())
    }

    private static func resolveSampleVariant(
        explicit: SampleVariant?,
        for patient: Patient,
        arguments: [String]
    ) throws -> SampleVariant {
        let argumentVariant: SampleVariant?
        if let idx = arguments.firstIndex(of: sampleVariantArgument) {
            guard idx + 1 < arguments.count else {
                throw CocoaError(.coderValueNotFound)
            }
            let raw = arguments[idx + 1].trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
            guard let parsed = SampleVariant(rawValue: raw) else {
                throw CocoaError(.coderReadCorrupt)
            }
            argumentVariant = parsed
        } else {
            argumentVariant = nil
        }

        if let chosen = explicit ?? argumentVariant {
            guard patient == .sample else {
                throw CocoaError(.featureUnsupported)
            }
            return chosen
        }
        return .base
    }

    static func directory(for patient: Patient) -> URL {
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? FileManager.default.temporaryDirectory
        return base.appendingPathComponent("goose-patient-seed-\(patient.rawValue.lowercased())", isDirectory: true)
    }

    /// The settings of this launch, empty at its start. A patient is nobody, so nothing that is saved for one is the phone's: not a
    /// setting and not the widget's copy of the journal.
    static func settings(for patient: Patient) -> UserDefaults {
        let name = settingsName(for: patient)
        UserDefaults.standard.removePersistentDomain(forName: name)
        guard let settings = UserDefaults(suiteName: name) else { preconditionFailure("no settings for \(name)") }
        return settings
    }

    static func settingsName(for patient: Patient) -> String { "goose.patient-seed.\(patient.rawValue.lowercased())" }

    /// The file's day is a day in Perth, and the pages show a day in the phone's zone. So for this launch the phone is in Perth, as
    /// `CoreShadowHost.kt` does it. The other patients are shown in the zone of the phone, as they always were.
    static func moveThePhone(to patient: Patient) {
        guard patient == .sample || patient == .empty, let zone = TimeZone(identifier: patient.timeZoneId) else { return }
        setenv("TZ", zone.identifier, 1)
        NSTimeZone.resetSystemTimeZone()
        NSTimeZone.default = zone
    }

    /// Seeds a fresh scratch directory for `patient` using real `SqliteBiohackStore` + `WhoopStore` APIs.
    /// Recreates the directory cleanly so repeated launches never leak state across patients.
    /// `settings` gets what the sample person has as settings.
    static func seed(patient: Patient, in directory: URL, settings: UserDefaults? = nil, reset: Bool = true,
                     variant: SampleVariant? = nil,
                     arguments: [String] = ProcessInfo.processInfo.arguments) async throws {
        let resolvedVariant = try resolveSampleVariant(explicit: variant, for: patient, arguments: arguments)
        if reset && FileManager.default.fileExists(atPath: directory.path) {
            try? FileManager.default.removeItem(at: directory)
        }
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)

        let tz = TimeZone(identifier: patient.timeZoneId) ?? .gmt
        let zone = PkZone.timeZone(tz)
        let nowSec = patient.nowEpochSec
        let biohackPath = directory.appendingPathComponent("goose_biohack.sqlite").path
        let biohack = try SqliteBiohackStore(path: biohackPath, zone: zone, clock: { nowSec })

        let whoopPath = directory.appendingPathComponent("whoop_store.sqlite").path
        let whoop = try await WhoopStore(path: whoopPath, clockNowMs: { nowSec * 1_000 })

        do {
            switch patient {
            case .c, .empty:
                // Intentionally empty Day-1 user: zero doses, zero lots, zero sleep, zero metrics, zero workouts, zero devices.
                break

            case .sample:
                // The file's own day, at its own hour. The sample a user opens is filled by the same function.
                let person = try await GooseSampleSession.fill(
                    journal: biohack,
                    strap: whoop,
                    clock: .file,
                    variant: resolvedVariant
                )
                for (key, value) in person.pageSettings { settings?.set(value, forKey: key) }

            case .a, .b, .whoopOnly:
                try await seedWhoop30Nights(patient: patient, whoop: whoop, timeZone: tz, nowSec: nowSec)
                if patient == .a {
                    try await seedPatientADoses(biohack: biohack, zone: zone, timezoneId: tz.identifier, nowSec: nowSec)
                } else if patient == .b {
                    try await seedPatientBDoses(biohack: biohack, zone: zone, nowSec: nowSec)
                }
                // `.whoopOnly` intentionally records 0 doses, 0 lots, and 0 schedules.
            }
            try? await biohack.close()
        } catch {
            try? await biohack.close()
            try? whoop.close()
            try? FileManager.default.removeItem(at: directory)
            throw error
        }
    }

    private static func seedPatientADoses(biohack: SqliteBiohackStore, zone: PkZone, timezoneId: String, nowSec: Int64) async throws {
        try await biohack.logDose(try DoseEvent(
            "seed-a-caf-1", "caffeine", "Caffeine", 100, nowSec - 7 * 3_600, 5.5,
            doseAmount: 100, doseUnit: .mg, route: .oral, formulation: .immediateRelease,
            sourceKind: .manual, utcOffsetSeconds: zone.offsetSec(atEpoch: nowSec - 7 * 3_600)
        ))
        // The journal and Quick Log both resolve names through the compound library.
        // This synthetic injection isn't a built-in compound.
        let bpc = try await biohack.addCompound(NewCompound(
            requestId: "seed-a-bpc", name: "BPC-157", unit: .mcg, route: .subcutaneous,
            halfLifeHours: 4.0, usualAmount: 250
        )).compound
        try await biohack.logDose(try DoseEvent(
            "seed-a-bpc-1", bpc.id, bpc.name, 0.25, nowSec - 2 * 3_600, 4.0,
            doseAmount: 250, doseUnit: .mcg, route: .subcutaneous, formulation: .immediateRelease,
            sourceKind: .manual, utcOffsetSeconds: zone.offsetSec(atEpoch: nowSec - 2 * 3_600),
            injectionSite: .leftQuad, injectionSiteSource: InjectionSiteProvenance.userPicked.rawValue
        ))
        let startDay = PkLocalDate(epochSec: nowSec - 14 * 86_400, zone: zone)
        let program = try ProgramRecord(
            id: "seed-a-prog-1",
            title: "Morning BPC Stack",
            kind: .stack,
            startDayIso: startDay.description,
            timezoneId: timezoneId,
            active: true,
            notes: "Seeded Patient A program",
            createdAtEpochSec: nowSec - 14 * 86_400,
            updatedAtEpochSec: nowSec
        )
        try await biohack.saveProgram(program)
        // ProgramOverview groups schedules by program id. A title alone has no row.
        try await biohack.upsertSchedule(try DoseSchedule(
            id: "seed-a-bpc-morning", compoundId: bpc.id, startEpochSec: startDay.atStartOfDay(zone) + 8 * 3_600,
            steps: [TitrationStep(stepIndex: 0, doseQuantity: bpc.defaultDose, intervalHours: 24,
                                  durationDays: 14, targetLocalMin: 8 * 60)],
            route: .subcutaneous, programId: program.id
        ))
    }

    private static func seedPatientBDoses(biohack: SqliteBiohackStore, zone: PkZone, nowSec: Int64) async throws {
        let liraLot = try InventoryLot(
            id: "lot_b_lira_0308", compoundId: "liraglutide_sc", presetId: nil,
            label: "Liraglutide 6 mg/mL", mode: .vialReconstitution,
            initialAmount: 18.0, remainingAmount: 10.8, unitLabel: "mg",
            vialMg: 18.0, diluentMl: 3.0, reconstitutedAtEpochSec: nowSec - 7 * 86_400,
            expiresAtEpochSec: nowSec + 21 * 86_400, isActiveDraw: true
        )
        try await biohack.saveInventoryLot(liraLot)
        try await biohack.logDose(try DoseEvent(
            "seed-b-lira-1", "liraglutide_sc", "Liraglutide", 2.4, nowSec - 14 * 3_600, 13.0,
            doseAmount: 2.4, doseUnit: .mg, route: .subcutaneous, formulation: .immediateRelease,
            sourceKind: .manual, utcOffsetSeconds: zone.offsetSec(atEpoch: nowSec - 14 * 3_600),
            injectionSite: .abdomenUL, injectionSiteSource: InjectionSiteProvenance.userPicked.rawValue,
            lotId: liraLot.id
        ))
        try await biohack.logDose(try DoseEvent(
            "seed-b-mag-1", "magnesium_l_threonate", "Magnesium L-Threonate", 2_000, nowSec - 1_800, 8.0,
            doseAmount: 2, doseUnit: .g, route: .oral, formulation: .immediateRelease,
            sourceKind: .manual, utcOffsetSeconds: zone.offsetSec(atEpoch: nowSec - 1_800)
        ))
    }

    /// Seeds 30 distinct nights of sleep (with real stage JSON), daily metrics, workouts, and HR streams into `WhoopStore`.
    private static func seedWhoop30Nights(patient: Patient, whoop: WhoopStore, timeZone: TimeZone, nowSec: Int64) async throws {
        let deviceId = patient.deviceId
        try await whoop.upsertDevice(id: deviceId, mac: nil, name: patient.deviceLabel)
        let registry = whoop.deviceRegistry
        let device = PairedDevice(
            id: deviceId,
            brand: "WHOOP",
            model: "WHOOP 5.0",
            nickname: patient.deviceLabel,
            peripheralId: nil,
            sourceKind: .fileImport,
            capabilities: Set(Metric.allCases),
            status: .active,
            addedAt: Int(nowSec - 35 * 86_400),
            lastSeenAt: Int(nowSec - 1_800)
        )
        try? registry.add(device)
        try? registry.setActive(deviceId)

        var cal = Calendar(identifier: .gregorian)
        cal.timeZone = timeZone
        let dayFmt = DateFormatter()
        dayFmt.calendar = cal
        dayFmt.timeZone = timeZone
        dayFmt.dateFormat = "yyyy-MM-dd"

        let seedBias: Double = switch patient {
        case .a: 0.0
        case .b: -4.0
        case .whoopOnly: 5.0
        case .c, .sample, .empty: 0.0
        }

        var sessions: [CachedSleepSession] = []
        var metrics: [DailyMetric] = []
        var workouts: [WorkoutRow] = []
        var hrSamples: [HRSample] = []

        for offset in stride(from: 29, through: 0, by: -1) {
            let dayDate = Date(timeIntervalSince1970: TimeInterval(nowSec - Int64(offset) * 86_400))
            let dayIso = dayFmt.string(from: dayDate)
            let dayStart = cal.startOfDay(for: dayDate)
            let idx = 29 - offset
            let wave = Double((idx * 7) % 11) - 5.0 // deterministic, genuinely varied per night
            let sleepStart = Int(dayStart.timeIntervalSince1970) - Int(45 * 60) + (idx % 5) * 600 // ~23:15 ± 40m
            let asleepMin = max(315.0, min(510.0, 425.0 + wave * 11.0 + seedBias * 2.0))
            let awakeMin = max(12.0, 26.0 + Double(idx % 4) * 5.0)
            let totalInBedSec = Int(((asleepMin + awakeMin) * 60.0).rounded())
            let sleepEnd = sleepStart + totalInBedSec

            let deepMin = max(48.0, (asleepMin * (0.20 + Double(idx % 3) * 0.02)).rounded())
            let remMin = max(58.0, (asleepMin * (0.23 + Double((idx + 1) % 3) * 0.02)).rounded())
            let lightMin = max(120.0, asleepMin - deepMin - remMin)
            let efficiency = min(0.98, max(0.78, asleepMin / (asleepMin + awakeMin)))

            let rhr = max(42, min(72, Int((54.0 - seedBias * 0.3 + Double((idx * 3) % 7) - 3.0).rounded())))
            let hrv = max(32.0, min(115.0, 66.0 + seedBias * 1.4 + wave * 2.6))
            let sdnn = hrv * 1.18
            let recovery = max(22.0, min(97.0, 68.0 + seedBias * 1.1 + wave * 4.2))
            let whoopDayStrain = max(4.2, min(18.6, 10.4 + Double((idx * 5) % 9) * 0.8))
            // `DailyMetric.strain` stores NOOP 0–100 Effort; `GooseLiveInputs.whoopStrain` converts back to 0–21.
            let effortStrain = whoopDayStrain * (100.0 / 21.0)
            let spo2 = min(99.5, max(94.5, 97.4 + Double(idx % 3) * 0.3 - 0.3))
            let resp = 14.0 + Double(idx % 5) * 0.3
            let tempDev = Double((idx % 7) - 3) * 0.08
            let workoutCount = idx.isMultiple(of: 2) ? 1 : 0

            let stages = buildStagesJSON(patient: patient, startTs: sleepStart, endTs: sleepEnd,
                                         deepMin: deepMin, remMin: remMin, lightMin: lightMin, awakeMin: awakeMin)
            sessions.append(CachedSleepSession(
                startTs: sleepStart, endTs: sleepEnd, efficiency: efficiency,
                restingHr: rhr, avgHrv: hrv, stagesJSON: stages
            ))
            metrics.append(DailyMetric(
                day: dayIso, totalSleepMin: asleepMin, efficiency: efficiency,
                deepMin: deepMin, remMin: remMin, lightMin: lightMin,
                disturbances: 2 + (idx % 4), restingHr: rhr, avgHrv: hrv,
                recovery: recovery, strain: effortStrain, exerciseCount: workoutCount,
                spo2Pct: spo2, skinTempDevC: tempDev, respRateBpm: resp,
                steps: 6_200 + (idx % 6) * 1_150, activeKcalEst: 410.0 + whoopDayStrain * 28.0,
                avgSdnn: sdnn
            ))

            if workoutCount > 0 {
                let wStart = Int(dayStart.timeIntervalSince1970) + (idx % 3 == 0 ? 7 : 17) * 3_600
                let dur = 2_400 + (idx % 4) * 600
                let sport = switch idx % 3 {
                case 0: "Running"
                case 1: "Cycling"
                default: "Strength Training"
                }
                workouts.append(WorkoutRow(
                    startTs: wStart, endTs: wStart + dur, sport: sport, source: deviceId,
                    durationS: Double(dur), energyKcal: Double(320 + (idx % 4) * 110),
                    avgHr: 132 + (idx % 5) * 6, maxHr: 162 + (idx % 4) * 5,
                    strain: min(16.5, 7.5 + Double(idx % 6) * 1.2) * (100.0 / 21.0),
                    distanceM: sport == "Strength Training" ? nil : Double(5_500 + (idx % 4) * 2_200),
                    zonesJSON: nil, notes: nil, steps: sport == "Cycling" ? nil : 4_200 + (idx % 5) * 900
                ))
            }

            // Record measured 10-minute overnight HR samples for the latest 3 nights.
            if offset <= 2 {
                let nadirFrac = 0.62
                var t = sleepStart
                while t <= sleepEnd {
                    let frac = Double(t - sleepStart) / Double(max(1, sleepEnd - sleepStart))
                    let dip = exp(-pow((frac - nadirFrac) / 0.22, 2.0)) * 9.0
                    let jitter = Double(((t / 600) % 5) - 2)
                    let bpm = max(38, min(110, Int((Double(rhr) + 7.0 - dip + jitter).rounded())))
                    hrSamples.append(HRSample(ts: t, bpm: bpm))
                    t += 600
                }
            }
        }

        _ = try await whoop.upsertSleepSessions(sessions, deviceId: deviceId)
        _ = try await whoop.upsertDailyMetrics(metrics, deviceId: deviceId)
        if !workouts.isEmpty {
            _ = try await whoop.upsertWorkouts(workouts, deviceId: deviceId)
        }
        if !hrSamples.isEmpty {
            _ = try await whoop.insert(Streams(hr: hrSamples), deviceId: deviceId, clock: .imported)
        }

        // Seed measured R-R beats across the main sleep window (covering the nadir hour `04:45–05:45`) + 2 meals for Patient A.
        if patient == .a {
            let rrEnd = sessions.last?.endTs ?? Int(nowSec - 1_800)
            let sessionStart = sessions.last?.startTs ?? (rrEnd - 6 * 3_600)
            let rrStart = min(sessionStart + 2 * 3_600, max(sessionStart, rrEnd - 3_600))
            var rrBeats: [RRInterval] = []
            var t = Double(rrStart)
            var idx = 0
            while t < Double(rrEnd) {
                let rr = 960 + Int((75.0 * sin(Double(idx) * 0.21) + 25.0 * cos(Double(idx) * 0.07)).rounded())
                rrBeats.append(RRInterval(ts: Int(t.rounded()), rrMs: max(720, min(1_250, rr))))
                t += Double(rr) / 1_000.0
                idx += 1
            }
            if !rrBeats.isEmpty {
                _ = try await whoop.insert(Streams(rr: rrBeats), deviceId: deviceId, clock: .imported)
            }
            // A opens at 02:30, before the journal's 04:00 boundary.
            let dayIso = DoseDueSlots.logicalDay(nowSec: nowSec, zone: .timeZone(timeZone)).description
            let nowInt = Int(nowSec)
            let meals = [
                FoodLogEntry(
                    id: "seed-a-meal-1", loggedAt: nowInt - 6 * 3_600, day: dayIso,
                    foodId: nil, name: "Seeded Greek Yogurt Bowl", grams: 320, per100g: nil,
                    totals: ["energy_kcal": 480, "protein_g": 34, "carbs_g": 52, "fat_g": 14, "fiber_g": 7],
                    origin: .quick, createdAt: nowInt, updatedAt: nowInt
                ),
                FoodLogEntry(
                    id: "seed-a-meal-2", loggedAt: nowInt - 2 * 3_600, day: dayIso,
                    foodId: nil, name: "Seeded Salmon Rice Bowl", grams: 420, per100g: nil,
                    totals: ["energy_kcal": 690, "protein_g": 46, "carbs_g": 68, "fat_g": 24, "fiber_g": 6],
                    origin: .quick, createdAt: nowInt, updatedAt: nowInt
                ),
            ]
            _ = try await whoop.saveFoodLogEntries(meals)
        }
    }

    private static func buildStagesJSON(patient: Patient, startTs: Int, endTs: Int,
                                        deepMin: Double, remMin: Double,
                                        lightMin: Double, awakeMin: Double) -> String {
        let total = max(1, endTs - startTs)
        let sumMin = max(1.0, deepMin + remMin + lightMin + awakeMin)
        let plan: [(String, Double)]
        switch patient {
        case .b:
            plan = [
                ("light", lightMin * 0.16),
                ("deep", deepMin * 0.30),
                ("rem", remMin * 0.22),
                ("wake", awakeMin * 0.35),
                ("light", lightMin * 0.24),
                ("deep", deepMin * 0.45),
                ("wake", awakeMin * 0.30),
                ("light", lightMin * 0.28),
                ("rem", remMin * 0.48),
                ("deep", deepMin * 0.25),
                ("wake", awakeMin * 0.35),
                ("light", lightMin * 0.32),
                ("rem", remMin * 0.30),
            ]
        case .whoopOnly:
            plan = [
                ("light", lightMin * 0.14),
                ("deep", deepMin * 0.65),
                ("light", lightMin * 0.26),
                ("rem", remMin * 0.30),
                ("wake", awakeMin * 0.40),
                ("light", lightMin * 0.22),
                ("deep", deepMin * 0.35),
                ("rem", remMin * 0.35),
                ("light", lightMin * 0.38),
                ("wake", awakeMin * 0.60),
                ("rem", remMin * 0.35),
            ]
        case .a, .c, .sample, .empty:
            plan = [
                ("light", lightMin * 0.20),
                ("deep", deepMin * 0.55),
                ("light", lightMin * 0.20),
                ("rem", remMin * 0.25),
                ("wake", awakeMin * 0.45),
                ("deep", deepMin * 0.45),
                ("light", lightMin * 0.25),
                ("rem", remMin * 0.35),
                ("wake", awakeMin * 0.55),
                ("light", lightMin * 0.35),
                ("rem", remMin * 0.40),
            ]
        }
        var cursor = startTs
        var parts: [String] = []
        for (idx, item) in plan.enumerated() {
            let next = idx == plan.count - 1
                ? endTs
                : min(endTs, cursor + max(60, Int((Double(total) * (item.1 / sumMin)).rounded())))
            guard next > cursor else { continue }
            parts.append("{\"start\":\(cursor),\"end\":\(next),\"stage\":\"\(item.0)\"}")
            cursor = next
        }
        return "[\(parts.joined(separator: ","))]"
    }
}
