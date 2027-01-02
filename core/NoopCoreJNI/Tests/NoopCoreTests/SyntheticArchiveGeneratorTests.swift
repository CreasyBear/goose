import Foundation
import GooseBiohack
import GRDB
@testable import NoopCore
import StrandCore
import WhoopProtocol
import WhoopStore
import XCTest

/// Deterministic real GRDB v96 `.noopbak` synthetic archive generator & round-trip verifier.
/// Uses 100% hardcoded synthetic non-personal physiology, food, dose, schedule, and twin fixtures.
@MainActor
final class SyntheticArchiveGeneratorTests: XCTestCase {
    private static let exportOutEnvKey = "GOOSE_SYNTHETIC_ARCHIVE_OUT"

    func testRealV96SyntheticArchiveExportsValidatesAndRestoresCleanly() async throws {
        let fm = FileManager.default
        let root = fm.temporaryDirectory.appendingPathComponent("synth-v96-\(UUID().uuidString)", isDirectory: true)
        try fm.createDirectory(at: root, withIntermediateDirectories: true)
        defer { try? fm.removeItem(at: root) }

        let whoopPath = root.appendingPathComponent("whoop.sqlite").path
        let biohackPath = root.appendingPathComponent("goose_biohack.sqlite").path
        let exportScratch = root.appendingPathComponent("export-scratch", isDirectory: true)
        let extrasDir = root.appendingPathComponent("export-extras", isDirectory: true)
        let archiveURL = root.appendingPathComponent("synthetic-test-archive.noopbak")
        try fm.createDirectory(at: exportScratch, withIntermediateDirectories: true)

        // Anchor 7-day synthetic window ending 2026-12-17 12:00:00 UTC.
        var utcCal = Calendar(identifier: .gregorian)
        utcCal.timeZone = TimeZone(secondsFromGMT: 0)!
        let endNoon = try XCTUnwrap(utcCal.date(from: DateComponents(year: 2026, month: 12, day: 17, hour: 12, minute: 0, second: 0)))
        let endNoonTs = Int(endNoon.timeIntervalSince1970)
        let firstDayStartTs = endNoonTs - 6 * 86_400

        // 1. Open fresh WhoopStore (applies all 96 real GRDB migrations) and populate synthetic data.
        let whoop = try await WhoopStore(path: whoopPath)
        let deviceId = "my-whoop"
        let computedId = "my-whoop-noop"
        let registry = whoop.deviceRegistry
        try registry.add(PairedDevice(
            id: deviceId,
            brand: "WHOOP",
            model: "WHOOP 4.0 Synthetic",
            peripheralId: "00:00:00:00:00:01",
            sourceKind: .historyBLE,
            capabilities: [.hr, .hrv, .spo2, .skinTemp, .steps, .sleep, .strainLoad],
            status: .active,
            addedAt: firstDayStartTs,
            lastSeenAt: endNoonTs
        ))

        let syntheticDays: [(day: String, rec: Double, hrv: Double, rhr: Int, sleepMin: Double, eff: Double, strain: Double)] = [
            ("2026-12-11", 72, 60, 53, 440, 0.85, 10.4),
            ("2026-12-12", 76, 64, 52, 462, 0.88, 12.8),
            ("2026-12-13", 80, 69, 50, 480, 0.90, 9.2),
            ("2026-12-14", 74, 61, 54, 432, 0.84, 14.2),
            ("2026-12-15", 84, 74, 49, 498, 0.92, 8.5),
            ("2026-12-16", 70, 58, 55, 435, 0.84, 13.1),
            ("2026-12-17", 79, 67, 51, 470, 0.89, 11.0),
        ]

        var metrics: [DailyMetric] = []
        var sleeps: [CachedSleepSession] = []
        for (idx, item) in syntheticDays.enumerated() {
            let dayNoonTs = firstDayStartTs + idx * 86_400
            let sleepEndTs = dayNoonTs - 5 * 3_600
            let sleepStartTs = sleepEndTs - Int(item.sleepMin * 60)
            let deepMin = (item.sleepMin * 0.19).rounded()
            let remMin = (item.sleepMin * 0.23).rounded()
            let lightMin = item.sleepMin - deepMin - remMin
            let awakeMin = 18.0
            let stages = Self.syntheticStagesJSON(
                startTs: sleepStartTs,
                deepSec: Int(deepMin * 60),
                remSec: Int(remMin * 60),
                lightSec: Int(lightMin * 60),
                awakeSec: Int(awakeMin * 60)
            )

            metrics.append(DailyMetric(
                day: item.day,
                totalSleepMin: item.sleepMin,
                efficiency: item.eff,
                deepMin: deepMin,
                remMin: remMin,
                lightMin: lightMin,
                disturbances: 2,
                restingHr: item.rhr,
                avgHrv: item.hrv,
                recovery: item.rec,
                strain: item.strain,
                exerciseCount: idx % 2 == 0 ? 1 : 0,
                spo2Pct: 97.6,
                skinTempDevC: 0.1,
                respRateBpm: 14.2,
                steps: 8_400 + idx * 350,
                activeKcalEst: 480 + Double(idx) * 45
            ))
            sleeps.append(CachedSleepSession(
                startTs: sleepStartTs,
                endTs: sleepEndTs,
                efficiency: item.eff,
                restingHr: item.rhr,
                avgHrv: item.hrv,
                stagesJSON: stages
            ))
        }
        _ = try await whoop.upsertDailyMetrics(metrics, deviceId: computedId)
        _ = try await whoop.upsertSleepSessions(sleeps, deviceId: computedId)

        let workouts: [WorkoutRow] = [
            WorkoutRow(
                startTs: endNoonTs - 5 * 86_400 + 3_600,
                endTs: endNoonTs - 5 * 86_400 + 6_300,
                sport: "Running",
                source: "whoop",
                durationS: 2_700,
                energyKcal: 460,
                avgHr: 148,
                maxHr: 172,
                strain: 11.4,
                distanceM: 7_500,
                zonesJSON: #"{"z1":10,"z2":30,"z3":42,"z4":18}"#,
                notes: "Synthetic tempo run",
                steps: 7_200
            ),
            WorkoutRow(
                startTs: endNoonTs - 3 * 86_400 + 7_200,
                endTs: endNoonTs - 3 * 86_400 + 10_800,
                sport: "Cycling",
                source: "whoop",
                durationS: 3_600,
                energyKcal: 540,
                avgHr: 138,
                maxHr: 164,
                strain: 12.1,
                distanceM: 28_000,
                zonesJSON: #"{"z1":15,"z2":45,"z3":30,"z4":10}"#,
                notes: "Synthetic endurance ride",
                steps: nil
            ),
            WorkoutRow(
                startTs: endNoonTs - 86_400 + 14_400,
                endTs: endNoonTs - 86_400 + 17_400,
                sport: "Strength",
                source: "whoop",
                durationS: 3_000,
                energyKcal: 310,
                avgHr: 122,
                maxHr: 152,
                strain: 8.6,
                distanceM: nil,
                zonesJSON: #"{"z1":30,"z2":45,"z3":20,"z4":5}"#,
                notes: "Synthetic strength block",
                steps: nil
            ),
        ]
        _ = try await whoop.upsertWorkouts(workouts, deviceId: computedId)

        // Dense 36h HR, RR, and SpO2 rows ending at endNoonTs.
        let window36hStart = endNoonTs - 36 * 3_600
        var hrRows: [HRSample] = []
        var rrRows: [RRInterval] = []
        var spo2Rows: [SpO2Sample] = []
        var seqCounter = 0
        for ts in stride(from: window36hStart, through: endNoonTs, by: 60) {
            let phase = Double((ts - window36hStart) / 60)
            let bpm = 58 + Int((10.0 * sin(phase / 18.0)).rounded())
            hrRows.append(HRSample(ts: ts, bpm: bpm))
            let rrMs = max(620, min(1_150, 60_000 / max(45, bpm)))
            rrRows.append(RRInterval(ts: ts, rrMs: rrMs, ord: 0, seq: seqCounter))
            seqCounter += 1
            if (ts - window36hStart) % 300 == 0 {
                spo2Rows.append(SpO2Sample(ts: ts, red: 64_200, ir: 71_800))
            }
        }
        try await whoop.insert(Streams(hr: hrRows, rr: rrRows, spo2: spo2Rows), deviceId: deviceId, clock: .imported)

        // Valid GoalPreferenceState.
        let goalImage = GoalPreferenceImage()
        goalImage.set(Data(#"[{"id":"synth-g1","kind":"consistency","title":"Synthetic weekly rhythm"}]"#.utf8),
                      forKey: "ai.goals")
        goalImage.set(Data(#"[{"id":"synth-p1","metric":"workouts","period":"week","target":3,"parentGoalId":"synth-g1"}]"#.utf8),
                      forKey: "goals.period")
        goalImage.set(8_500, forKey: "momentum.stepGoal")
        let goalData = try goalImage.serialized()
        let goalCommitted = try await whoop.commitGoalPreferenceState(expected: nil, replacement: goalData)
        XCTAssertTrue(goalCommitted)

        // Synthetic FoodLogEntries in WhoopStore.
        let foodEntries: [FoodLogEntry] = [
            FoodLogEntry(
                id: "synth-food-1",
                loggedAt: endNoonTs - 3 * 3_600,
                day: "2026-12-17",
                meal: "breakfast",
                foodId: "en:oatmeal",
                name: "Oatmeal with berries",
                grams: 220,
                per100g: ["energy_kcal": 150, "protein_g": 5.2, "carbs_g": 26.0, "fat_g": 2.8],
                totals: ["energy_kcal": 330, "protein_g": 11.4, "carbs_g": 57.2, "fat_g": 6.2],
                origin: .search,
                createdAt: endNoonTs - 3 * 3_600,
                updatedAt: endNoonTs - 3 * 3_600
            ),
            FoodLogEntry(
                id: "synth-food-2",
                loggedAt: endNoonTs - 86_400 + 2 * 3_600,
                day: "2026-12-16",
                meal: "lunch",
                foodId: "en:salmon-rice",
                name: "Grilled salmon with rice",
                grams: 340,
                per100g: ["energy_kcal": 185, "protein_g": 14.0, "carbs_g": 18.0, "fat_g": 6.5],
                totals: ["energy_kcal": 629, "protein_g": 47.6, "carbs_g": 61.2, "fat_g": 22.1],
                origin: .search,
                createdAt: endNoonTs - 86_400 + 2 * 3_600,
                updatedAt: endNoonTs - 86_400 + 2 * 3_600
            ),
            FoodLogEntry(
                id: "synth-food-3",
                loggedAt: endNoonTs - 2 * 86_400 + 5 * 3_600,
                day: "2026-12-15",
                meal: "snack",
                foodId: "en:yogurt",
                name: "Greek yogurt",
                grams: 180,
                per100g: ["energy_kcal": 95, "protein_g": 10.0, "carbs_g": 4.2, "fat_g": 4.0],
                totals: ["energy_kcal": 171, "protein_g": 18.0, "carbs_g": 7.6, "fat_g": 7.2],
                origin: .search,
                createdAt: endNoonTs - 2 * 86_400 + 5 * 3_600,
                updatedAt: endNoonTs - 2 * 86_400 + 5 * 3_600
            ),
        ]
        let foodsSaved = try await whoop.saveFoodLogEntries(foodEntries)
        XCTAssertTrue(foodsSaved)

        let weights = (0..<4).map { idx in
            BodyWeightRow(
                id: "synth-bw-\(idx)",
                deviceId: computedId,
                day: "2026-12-\(14 + idx)",
                takenAt: endNoonTs - (3 - idx) * 86_400 - 14_400,
                weightKg: 74.2 - Double(idx) * 0.1,
                source: "scale",
                note: nil
            )
        }
        _ = try await whoop.upsertBodyWeights(weights)
        _ = try await whoop.upsertLabMarkers([
            LabMarkerRow(
                id: "synth-lab-vitd", deviceId: WhoopStore.labBookSourceId, markerKey: "vitamin_d",
                category: "vitamins", day: "2026-12-12", takenAt: firstDayStartTs + 86_400,
                value: 44.0, valueText: nil, unit: "ng/mL", source: WhoopStore.labBookSourceId, note: nil, referenceText: nil
            ),
        ])
        try await whoop.checkpointWAL()

        // 2. Open fresh SqliteBiohackStore and populate synthetic doses, check-ins, schedules, and twinState.
        let biohack = try SqliteBiohackStore(
            path: biohackPath,
            zone: .utc,
            clock: { Int64(endNoonTs) },
            observesSuspensionNotifications: false
        )
        try await biohack.upsertStackCompound(StackCompound(
            id: "caffeine", name: "Caffeine", defaultDoseMg: 100, halfLifeHours: 5.0, timingLabel: "Morning"
        ))
        try await biohack.upsertStackCompound(StackCompound(
            id: "magnesium_glycinate", name: "Magnesium Glycinate", defaultDoseMg: 400, halfLifeHours: 12.0, timingLabel: "Evening"
        ))
        try await biohack.upsertStackCompound(StackCompound(
            id: "creatine", name: "Creatine Monohydrate", defaultDoseMg: 5_000, halfLifeHours: 3.0, timingLabel: "Daily"
        ))

        let schedule = try DoseSchedule(
            id: "sched-magnesium",
            compoundId: "magnesium_glycinate",
            startEpochSec: Int64(firstDayStartTs),
            active: true,
            steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(400, .mg), intervalHours: 24, durationDays: 30)],
            route: .oral
        )
        try await biohack.upsertSchedule(schedule)

        let v6Rec = try await biohack.reconstituteAndActivateVial(try ReconstituteVialInput(
            compoundId: "tirzepatide_sc", label: "Synthetic Tirz 10mg", vialMg: 10.0, diluentMl: 2.0,
            targetDoseAmount: 250, targetDoseUnit: .mcg, lowThresholdDoses: 4, shelfLifeDays: 28,
            route: .subcutaneous, reconstitutedAtEpochSec: Int64(firstDayStartTs)
        ))
        let v6Program = try ProgramRecord(
            id: "synth-prog-1", title: "Synthetic Evening & Repair", kind: .stack,
            startDayIso: "2026-12-11", cycleOnDays: 5, cycleOffDays: 2, rotateInjectionSites: true
        )
        let v6Recipe = try StackRecipeRecord(
            id: "synth-recipe-1", name: "Synthetic Stack AM",
            timingLabel: "Morning", defaultHourMin: 8 * 60 + 30,
            items: [
                try StackRecipeItem(compoundId: "caffeine", doseAmount: 100, doseUnit: .mg, route: .oral),
                try StackRecipeItem(compoundId: "tirzepatide_sc", doseAmount: 250, doseUnit: .mcg, route: .subcutaneous),
            ],
            active: true, pinned: true
        )
        let v6Behaviour = try CustomBehaviourRecord(
            id: "synth-beh-1", title: "Morning Sunlight", prompt: "15m outdoor light?", linkedConfounder: nil
        )
        try await biohack.saveCustomBehaviour(v6Behaviour)
        _ = try await biohack.saveProgramBundle(v6Program, stackRecipe: v6Recipe, schedules: [schedule], trial: nil)

        for dayOffset in 0..<4 {
            let base = Int64(endNoonTs - dayOffset * 86_400)
            try await biohack.logDose(try DoseEvent(
                "dose-caf-\(dayOffset)", "caffeine", "Caffeine", 100, base - 3 * 3_600, 5.0,
                sourceKind: dayOffset == 0 ? .foodLogMeasured : .manual,
                externalRefId: dayOffset == 0 ? "food:synth-food-1:0" : nil
            ))
            try await biohack.logDose(try DoseEvent(
                "dose-mag-\(dayOffset)", "magnesium_glycinate", "Magnesium Glycinate", 400, base - 12 * 3_600, 12.0,
                scheduleId: schedule.id,
                sourceKind: .schedule,
                externalRefId: "sched:\(schedule.id):day-\(dayOffset)",
                programId: v6Program.id
            ))
            try await biohack.logDose(try DoseEvent(
                "dose-cre-\(dayOffset)", "creatine", "Creatine Monohydrate", 5_000, base - 2 * 3_600, 3.0
            ))
            if dayOffset == 0 || dayOffset == 2 {
                try await biohack.logDose(try DoseEvent(
                    "dose-tirz-\(dayOffset)", "tirzepatide_sc", "Tirzepatide", 0.25, base - 4 * 3_600, 120.0,
                    doseAmount: 250, doseUnit: .mcg, route: .subcutaneous,
                    injectionSite: dayOffset == 0 ? .abdomenUL : .abdomenUR,
                    programId: v6Program.id, lotId: v6Rec.lot.id
                ))
            }
        }

        try await biohack.saveMetabolicLog(MetabolicDayLog(
            date: "2026-12-16",
            lastMealEpochSec: Int64(endNoonTs - 86_400 + 7 * 3_600),
            bedtimeEpochSec: Int64(endNoonTs - 86_400 + 10 * 3_600),
            alcoholUnits: 0,
            electrolytesMg: 600,
            rhrNadirOffsetHours: 3.5,
            confounders: [],
            notes: "Synthetic check-in day 6"
        ))
        try await biohack.saveMetabolicLog(MetabolicDayLog(
            date: "2026-12-17",
            lastMealEpochSec: Int64(endNoonTs - 3 * 3_600),
            bedtimeEpochSec: nil,
            alcoholUnits: 0,
            electrolytesMg: 450,
            rhrNadirOffsetHours: 3.2,
            confounders: [],
            notes: "Synthetic check-in day 7"
        ))

        try await biohack.writeTwinState(try GooseTwinPersistedState(
            lastEvaluatedDayIso: "2026-12-17",
            lifetimeXp: 240,
            level: 4,
            activeStage: 2,
            updatedEpochSec: Int64(endNoonTs)
        ))

        // 3. Stage sidecars + export via exact production CoreBackup.export + NoopBakArchive pipeline.
        let prefs: [String: any Sendable] = [
            "noop.journalReminder": true,
            "noop.backgroundConnection": true,
        ]
        let stagedDigest = try await NoopBakArchive.stageExportSidecars(
            journal: biohack,
            coreDatabasePath: whoopPath,
            prefs: prefs,
            linkLedgerPath: nil,
            into: extrasDir.path
        )
        let journalDigest = try XCTUnwrap(stagedDigest)

        var extraFiles: [String: URL] = [:]
        for fileName in try fm.contentsOfDirectory(atPath: extrasDir.path) where !fileName.hasPrefix(".") {
            extraFiles[fileName] = extrasDir.appendingPathComponent(fileName)
        }
        var settingsPayload: [String: Any] = [
            "body.age": 32,
            "body.sex": "male",
            "body.heightCm": 178.0,
            "body.weightKg": 74.0,
            GooseBackupPrefsCodec.journalDigestKey: journalDigest,
        ]
        if let goalBundle = GoalBackupBundle.encode(from: goalImage) {
            settingsPayload[GoalBackupBundle.settingsKey] = goalBundle
        }
        let settingsData = try JSONSerialization.data(withJSONObject: settingsPayload, options: [.sortedKeys])

        let exportResult = await CoreBackup.export(
            store: whoop,
            dbPath: whoopPath,
            to: archiveURL.path,
            scratch: exportScratch.path,
            appVersion: "0.2.2",
            appBuild: "4",
            hostSettings: settingsData,
            extraFiles: extraFiles,
            platform: "android"
        )
        XCTAssertEqual(exportResult, .done)

        // 4. Verify NoopBakArchive.validate (including requireCompletePair) + CoreBackup.restore into fresh target.
        let validateDir = root.appendingPathComponent("validate", isDirectory: true)
        let validated = try NoopBakArchive.validate(
            archiveAt: archiveURL.path,
            into: validateDir.path,
            allowOversize: false,
            expectedDigest: journalDigest,
            requireCompletePair: true
        )
        XCTAssertTrue(validated)

        let targetDir = root.appendingPathComponent("fresh-restore", isDirectory: true)
        try fm.createDirectory(at: targetDir, withIntermediateDirectories: true)
        let targetCorePath = targetDir.appendingPathComponent("whoop.sqlite").path
        let restoreScratch = targetDir.appendingPathComponent("restore-scratch", isDirectory: true)
        try fm.createDirectory(at: restoreScratch, withIntermediateDirectories: true)

        let restoreResult = CoreBackup.restore(
            from: archiveURL.path,
            toDatabaseAt: targetCorePath,
            scratch: restoreScratch.path,
            wantedExtraEntries: [NoopBakArchive.journalEntry, NoopBakArchive.prefsEntry]
        )
        XCTAssertEqual(restoreResult, .imported)

        let restoredWhoop = try await WhoopStore(path: targetCorePath)
        let restoredMetrics = try await restoredWhoop.dailyMetrics(deviceId: computedId, from: "2026-12-11", to: "2026-12-17")
        XCTAssertEqual(restoredMetrics.count, 7)
        XCTAssertEqual(restoredMetrics.last?.recovery, 79)
        XCTAssertEqual(restoredMetrics.last?.avgHrv, 67)
        XCTAssertEqual(restoredMetrics.last?.restingHr, 51)

        let restoredSleeps = try await restoredWhoop.sleepSessions(
            deviceId: computedId,
            from: firstDayStartTs - 86_400,
            to: endNoonTs + 86_400,
            limit: 50
        )
        XCTAssertEqual(restoredSleeps.count, 7)
        XCTAssertTrue(restoredSleeps.allSatisfy { ($0.efficiency ?? 0) > 0 && ($0.efficiency ?? 0) <= 1.0 })

        let restoredWorkouts = try await restoredWhoop.workouts(
            deviceId: computedId,
            from: firstDayStartTs - 86_400,
            to: endNoonTs + 86_400,
            limit: 20
        )
        XCTAssertEqual(restoredWorkouts.count, 3)
        XCTAssertEqual(Set(restoredWorkouts.map(\.sport)), ["Running", "Cycling", "Strength"])

        let restoredFoods = try await restoredWhoop.foodLogEntries(from: "2026-12-15", to: "2026-12-17")
        XCTAssertEqual(restoredFoods.count, 3)

        let restoredHr = try await restoredWhoop.hrSamples(deviceId: deviceId, from: window36hStart, to: endNoonTs, limit: 10_000)
        XCTAssertEqual(restoredHr.count, hrRows.count)
        let restoredRr = try await restoredWhoop.rrIntervals(deviceId: deviceId, from: window36hStart, to: endNoonTs, limit: 10_000)
        XCTAssertEqual(restoredRr.count, rrRows.count)
        let restoredSpo2 = try await restoredWhoop.spo2Samples(deviceId: deviceId, from: window36hStart, to: endNoonTs, limit: 10_000)
        XCTAssertEqual(restoredSpo2.count, spo2Rows.count)

        let restoredGoalData = try await restoredWhoop.goalPreferenceState()
        let restoredGoalImage = try GoalPreferenceImage(serialized: restoredGoalData)
        XCTAssertEqual(restoredGoalImage.integer(forKey: "momentum.stepGoal"), 8_500)
        let restoredGoalsJSON = try XCTUnwrap(restoredGoalImage.data(forKey: "ai.goals"))
        let restoredGoals = try XCTUnwrap(JSONSerialization.jsonObject(with: restoredGoalsJSON) as? [[String: Any]])
        XCTAssertEqual(restoredGoals.compactMap { $0["title"] as? String }, ["Synthetic weekly rhythm"])

        let restoredJournalPath = CoreBackup.restoredExtrasDirectoryURL(scratch: restoreScratch.path)
            .appendingPathComponent(NoopBakArchive.journalEntry).path
        XCTAssertTrue(fm.fileExists(atPath: restoredJournalPath))
        let restoredBiohack = try SqliteBiohackStore(
            path: restoredJournalPath,
            zone: .utc,
            clock: { Int64(endNoonTs) },
            observesSuspensionNotifications: false
        )
        let restoredDoses = try await restoredBiohack.listAllDoses()
        let restoredSchedules = try await restoredBiohack.activeSchedules()
        let restoredMetabolic = try await restoredBiohack.listMetabolicLogs()
        let restoredPrograms = try await restoredBiohack.listPrograms(activeOnly: false)
        let restoredRecipes = try await restoredBiohack.listStackRecipes(activeOnly: false)
        let restoredLots = try await restoredBiohack.listInventoryLots(compoundId: nil, activeOnly: false)
        let restoredBehaviours = try await restoredBiohack.listCustomBehaviours()
        XCTAssertEqual(restoredDoses.count, 14)
        let restoredBpcLatest = try XCTUnwrap(restoredDoses.first { $0.id == "dose-tirz-0" })
        XCTAssertEqual(restoredBpcLatest.injectionSite, .abdomenUL)
        XCTAssertEqual(restoredBpcLatest.lotId, v6Rec.lot.id)
        XCTAssertEqual(restoredBpcLatest.programId, v6Program.id)
        XCTAssertEqual(restoredSchedules.count, 1)
        XCTAssertEqual(restoredMetabolic.count, 2)
        XCTAssertEqual(restoredPrograms, [v6Program])
        XCTAssertEqual(restoredRecipes, [v6Recipe])
        XCTAssertEqual(restoredLots.map(\.id), [v6Rec.lot.id])
        XCTAssertEqual(restoredBehaviours, [v6Behaviour])

        let restoredWeights = try await restoredWhoop.bodyWeights(deviceId: computedId, from: "2026-12-11", to: "2026-12-17")
        XCTAssertEqual(restoredWeights.count, 4)
        let restoredLabs = try await restoredWhoop.labMarkers(deviceId: WhoopStore.labBookSourceId, markerKey: "vitamin_d")
        XCTAssertEqual(restoredLabs.count, 1)
        XCTAssertEqual(restoredLabs.first?.value, 44.0)
        let restoredTwin = try await restoredBiohack.readTwinState()
        let twin = try XCTUnwrap(restoredTwin)
        XCTAssertEqual(twin.level, 4)
        XCTAssertEqual(twin.lifetimeXp, 240)
        let restoredPrefsJson = try String(
            contentsOf: CoreBackup.restoredExtrasDirectoryURL(scratch: restoreScratch.path)
                .appendingPathComponent(NoopBakArchive.prefsEntry),
            encoding: .utf8
        )
        XCTAssertEqual(GooseBackupPrefsCodec.decode(restoredPrefsJson)["noop.journalReminder"], true)

        // Negative control: corrupting an archive byte must fail validation rather than restoring silently.
        let corruptURL = root.appendingPathComponent("corrupt.noopbak")
        var corruptData = try Data(contentsOf: archiveURL)
        corruptData[corruptData.count / 2] ^= 0xFF
        try corruptData.write(to: corruptURL)
        XCTAssertThrowsError(try NoopBakArchive.validate(
            archiveAt: corruptURL.path,
            into: root.appendingPathComponent("corrupt-check").path,
            allowOversize: false,
            expectedDigest: journalDigest,
            requireCompletePair: true
        ))

        // 5. Optional export to explicit checkpoint destination when requested via env var.
        if let exportOut = ProcessInfo.processInfo.environment[Self.exportOutEnvKey], !exportOut.isEmpty {
            let dest = URL(fileURLWithPath: exportOut)
            try fm.createDirectory(at: dest.deletingLastPathComponent(), withIntermediateDirectories: true)
            let tmp = dest.deletingLastPathComponent().appendingPathComponent(".\(dest.lastPathComponent).tmp")
            try? fm.removeItem(at: tmp)
            try fm.copyItem(at: archiveURL, to: tmp)
            if fm.fileExists(atPath: dest.path) {
                _ = try fm.replaceItemAt(dest, withItemAt: tmp)
            } else {
                try fm.moveItem(at: tmp, to: dest)
            }
        }
    }

    func testSyntheticV5ArchiveUpgradesToV6WithZeroDataLoss() async throws {
        let fm = FileManager.default
        let root = fm.temporaryDirectory.appendingPathComponent("synth-v5-upgrade-\(UUID().uuidString)", isDirectory: true)
        try fm.createDirectory(at: root, withIntermediateDirectories: true)
        defer { try? fm.removeItem(at: root) }

        let whoopPath = root.appendingPathComponent("whoop.sqlite").path
        let v5BiohackPath = root.appendingPathComponent("v5_biohack.sqlite").path
        let whoop = try await WhoopStore(path: whoopPath)
        let registry = whoop.deviceRegistry
        try registry.add(PairedDevice(
            id: "dev-v5",
            brand: "WHOOP",
            model: "WHOOP 4.0",
            peripheralId: "00:00:00:00:00:05",
            sourceKind: .historyBLE,
            capabilities: [.hr, .hrv, .sleep],
            status: .active,
            addedAt: 1_760_000_000,
            lastSeenAt: 1_760_000_000
        ))
        try await whoop.checkpointWAL()

        // Construct an authentic BiohackSchema v5 SQLite database with legacy rows and PRAGMA user_version = 5.
        let v5Dose = try DoseEvent(
            "v5-dose-1", "caffeine", "Caffeine", 150, 1_760_000_000, 5.0,
            doseAmount: 150, doseUnit: .mg, route: .oral, note: "morning espresso"
        )
        let v5Payload = try BiohackJsonCodec.encodeDose(v5Dose)
        let v5Schedule = try DoseSchedule(
            id: "v5-sched-1", compoundId: "caffeine", startEpochSec: 1_760_000_000, active: true,
            steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(150, .mg), intervalHours: 24, durationDays: 30, label: "AM")],
            route: .oral
        )
        let v5SchedPayload = try BiohackJsonCodec.encodeSchedule(v5Schedule)
        let v5Queue = try DatabaseQueue(path: v5BiohackPath)
        try await v5Queue.write { db in
            try db.execute(sql: "CREATE TABLE stack_items (id TEXT PRIMARY KEY, payload TEXT NOT NULL)")
            try db.execute(sql: "CREATE TABLE dose_logs (id TEXT PRIMARY KEY, takenAt INTEGER NOT NULL, payload TEXT NOT NULL, dose_amount REAL, dose_unit TEXT NOT NULL DEFAULT 'MG', route TEXT NOT NULL DEFAULT 'ORAL', formulation TEXT NOT NULL DEFAULT 'IMMEDIATE_RELEASE', fed_state TEXT NOT NULL DEFAULT 'AUTO', schedule_id TEXT, dose_unknown INTEGER NOT NULL DEFAULT 0, note TEXT NOT NULL DEFAULT '', override_half_life_hours REAL, source_kind TEXT NOT NULL DEFAULT 'MANUAL', external_ref_id TEXT, user_modified INTEGER NOT NULL DEFAULT 0)")
            try db.execute(sql: "CREATE TABLE trials (id TEXT PRIMARY KEY, updatedAt INTEGER NOT NULL, payload TEXT NOT NULL)")
            try db.execute(sql: "CREATE TABLE evidence_ledger (id TEXT PRIMARY KEY, auditedAt INTEGER NOT NULL, payload TEXT NOT NULL)")
            try db.execute(sql: "CREATE TABLE metabolic_logs (id TEXT PRIMARY KEY, payload TEXT NOT NULL)")
            try db.execute(sql: "CREATE TABLE sailing_sessions (id TEXT PRIMARY KEY, startedAt INTEGER NOT NULL, payload TEXT NOT NULL)")
            try db.execute(sql: "CREATE TABLE biomarker_panels (id TEXT PRIMARY KEY, panelDate TEXT NOT NULL, payload TEXT NOT NULL)")
            try db.execute(sql: "CREATE TABLE pk_custom_compounds (id TEXT PRIMARY KEY, name TEXT NOT NULL, category TEXT NOT NULL, unit_family TEXT NOT NULL, payload TEXT NOT NULL)")
            try db.execute(sql: "CREATE TABLE pk_compound_overrides (compound_id TEXT PRIMARY KEY, override_half_life_hours REAL NOT NULL, note TEXT NOT NULL DEFAULT '', updated_at INTEGER NOT NULL DEFAULT 0)")
            try db.execute(sql: "CREATE TABLE pk_dose_schedules (id TEXT PRIMARY KEY, compound_id TEXT NOT NULL, start_epoch_sec INTEGER NOT NULL, active INTEGER NOT NULL, route TEXT NOT NULL, formulation TEXT NOT NULL, note TEXT NOT NULL DEFAULT '', payload TEXT NOT NULL)")
            try db.execute(sql: "CREATE TABLE pk_schedule_steps (schedule_id TEXT NOT NULL, step_index INTEGER NOT NULL, dose_amount REAL NOT NULL, dose_unit TEXT NOT NULL, interval_hours REAL NOT NULL, duration_days INTEGER NOT NULL, label TEXT NOT NULL DEFAULT '', PRIMARY KEY (schedule_id, step_index))")
            try db.execute(sql: "CREATE TABLE pk_dose_notes (id TEXT PRIMARY KEY, dose_id TEXT NOT NULL, recorded_at INTEGER NOT NULL, mood TEXT, intensity INTEGER, tags_json TEXT NOT NULL DEFAULT '[]', text TEXT NOT NULL DEFAULT '')")
            try db.execute(sql: "CREATE TABLE pk_food_suppressions (external_ref_id TEXT PRIMARY KEY, reason TEXT NOT NULL, suppressed_at INTEGER NOT NULL)")
            try db.execute(sql: "CREATE TABLE pk_presets (id TEXT PRIMARY KEY, compound_id TEXT NOT NULL, label TEXT NOT NULL, mode TEXT NOT NULL, unit_strength_mg REAL, vial_mg REAL, diluent_ml REAL, default_count_or_dose REAL NOT NULL, unit TEXT NOT NULL DEFAULT 'MG', created_at INTEGER NOT NULL DEFAULT 0)")
            try db.execute(sql: "CREATE TABLE pk_inventory (compound_id TEXT PRIMARY KEY, unit_label TEXT NOT NULL, remaining_amount REAL NOT NULL, low_threshold REAL NOT NULL DEFAULT 0.0, updated_at INTEGER NOT NULL DEFAULT 0)")
            try db.execute(sql: "CREATE TABLE pk_intake_recovery (id TEXT PRIMARY KEY, payload TEXT NOT NULL)")
            try db.execute(sql: "CREATE TABLE pk_dose_captures (id TEXT PRIMARY KEY, compound_id TEXT NOT NULL, payload TEXT NOT NULL)")
            try db.execute(sql: "INSERT INTO dose_logs (id, takenAt, payload, dose_amount, dose_unit) VALUES ('v5-dose-1', 1760000000, ?, 150.0, 'MG')", arguments: [v5Payload])
            try db.execute(sql: "INSERT INTO pk_dose_schedules (id, compound_id, start_epoch_sec, active, route, formulation, note, payload) VALUES ('v5-sched-1', 'caffeine', 1760000000, 1, 'ORAL', 'IMMEDIATE_RELEASE', '', ?)", arguments: [v5SchedPayload])
            try db.execute(sql: "INSERT INTO pk_schedule_steps (schedule_id, step_index, dose_amount, dose_unit, interval_hours, duration_days, label) VALUES ('v5-sched-1', 0, 150.0, 'MG', 24.0, 30, 'AM')")
            try db.execute(sql: "INSERT INTO pk_inventory (compound_id, unit_label, remaining_amount, low_threshold, updated_at) VALUES ('caffeine', 'MG', 2000.0, 200.0, 1760000000)")
            try db.execute(sql: "PRAGMA user_version = 5")
        }
        try v5Queue.close()

        // Open v5 DB through SqliteBiohackStore -> upgrades live to v6, preserving every v5 row & exposing v6 tables.
        let upgraded = try SqliteBiohackStore(path: v5BiohackPath, zone: .utc, clock: { 1_760_100_000 }, observesSuspensionNotifications: false)
        let extrasDir = root.appendingPathComponent("extras", isDirectory: true)
        let exportScratch = root.appendingPathComponent("scratch-ex", isDirectory: true)
        let restoreScratch = root.appendingPathComponent("scratch-re", isDirectory: true)
        let archiveURL = root.appendingPathComponent("v5-upgraded.noopbak")
        try fm.createDirectory(at: extrasDir, withIntermediateDirectories: true)
        try fm.createDirectory(at: exportScratch, withIntermediateDirectories: true)
        try fm.createDirectory(at: restoreScratch, withIntermediateDirectories: true)

        let stagedDigest = try await NoopBakArchive.stageExportSidecars(
            journal: upgraded, coreDatabasePath: whoopPath, prefs: ["noop.test": true], linkLedgerPath: nil, into: extrasDir.path
        )
        let digest = try XCTUnwrap(stagedDigest)
        var extraFiles: [String: URL] = [:]
        for f in try fm.contentsOfDirectory(atPath: extrasDir.path) where !f.hasPrefix(".") {
            extraFiles[f] = extrasDir.appendingPathComponent(f)
        }
        let settingsData = try JSONSerialization.data(
            withJSONObject: [GooseBackupPrefsCodec.journalDigestKey: digest], options: [.sortedKeys]
        )
        let exp = await CoreBackup.export(
            store: whoop, dbPath: whoopPath, to: archiveURL.path, scratch: exportScratch.path,
            appVersion: "0.2.2", appBuild: "4", hostSettings: settingsData, extraFiles: extraFiles, platform: "android"
        )
        XCTAssertEqual(exp, .done)
        XCTAssertTrue(try NoopBakArchive.validate(
            archiveAt: archiveURL.path, into: root.appendingPathComponent("val").path,
            allowOversize: false, expectedDigest: digest, requireCompletePair: true
        ))

        let targetWhoopPath = root.appendingPathComponent("restored-whoop.sqlite").path
        XCTAssertEqual(CoreBackup.restore(
            from: archiveURL.path, toDatabaseAt: targetWhoopPath, scratch: restoreScratch.path,
            wantedExtraEntries: [NoopBakArchive.journalEntry, NoopBakArchive.prefsEntry]
        ), .imported)
        let restoredJournalPath = CoreBackup.restoredExtrasDirectoryURL(scratch: restoreScratch.path)
            .appendingPathComponent(NoopBakArchive.journalEntry).path
        let restoredBiohack = try SqliteBiohackStore(path: restoredJournalPath, zone: .utc, clock: { 1_760_100_000 }, observesSuspensionNotifications: false)
        let dose = try await restoredBiohack.getDoseById("v5-dose-1")
        XCTAssertEqual(dose?.doseAmount, 150.0)
        XCTAssertEqual(dose?.note, "morning espresso")
        let scheds = try await restoredBiohack.activeSchedules()
        XCTAssertEqual(scheds.map(\.id), ["v5-sched-1"])
        let inv = try await restoredBiohack.listInventory()
        XCTAssertEqual(inv.first?.remainingAmount, 2_000.0)
        // Prove new v6 writes succeed on upgraded archive.
        let v6Prog = try ProgramRecord(id: "post-upgrade-prog", title: "Upgraded Stack", kind: .stack, startDayIso: "2025-10-09")
        try await restoredBiohack.saveProgram(v6Prog)
        let fetchedV6Prog = try await restoredBiohack.getProgram(v6Prog.id)
        XCTAssertEqual(fetchedV6Prog, v6Prog)
    }

    private static func syntheticStagesJSON(
        startTs: Int, deepSec: Int, remSec: Int, lightSec: Int, awakeSec: Int
    ) -> String {
        let halfLight = lightSec / 2
        let segments: [[String: Any]] = [
            ["start": startTs, "end": startTs + awakeSec, "stage": "wake"],
            ["start": startTs + awakeSec, "end": startTs + awakeSec + halfLight, "stage": "light"],
            ["start": startTs + awakeSec + halfLight, "end": startTs + awakeSec + halfLight + deepSec, "stage": "deep"],
            ["start": startTs + awakeSec + halfLight + deepSec, "end": startTs + awakeSec + halfLight + deepSec + remSec, "stage": "rem"],
            ["start": startTs + awakeSec + halfLight + deepSec + remSec, "end": startTs + awakeSec + lightSec + deepSec + remSec, "stage": "light"],
        ]
        let data = (try? JSONSerialization.data(withJSONObject: segments)) ?? Data("[]".utf8)
        return String(decoding: data, as: UTF8.self)
    }
}
