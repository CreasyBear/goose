import Foundation
import GooseAppState
import GooseBiohack
import GRDB
@testable import NoopCore
import WhoopProtocol
import WhoopStore
import XCTest

final class CoreWave2bBridgeTests: XCTestCase {
    private func jsonDict(_ text: String) throws -> [String: Any] {
        try XCTUnwrap(JSONSerialization.jsonObject(with: Data(text.utf8)) as? [String: Any])
    }

    private func jsonString(_ object: Any) throws -> String {
        let data = try JSONSerialization.data(withJSONObject: object)
        return String(decoding: data, as: UTF8.self)
    }

    func testNewWave2bOpsAreMarkedPureRead() {
        let expected: Set<String> = [
            "goose.spacetimeMicro",
            "goose.phaseLock",
            "biohack.snapshot24h",
            "biohack.overlay",
            "biohack.doseDetail",
            "biohack.doorBundle",
        ]
        XCTAssertTrue(expected.isSubset(of: CoreCall.pureReadOps))
    }

    func testGooseSpacetimeMicroBuildsRawTraceContactPrintAndPhaseSchedule() async throws {
        let winStart: Int64 = 1_770_000_000
        // Beats with an explicit 6s gap between t=20s and t=26s.
        let primaryBeats: [[String: Any]] = (0..<20).map { i in
            let offset = Double(i) * 1.0
            return ["epochSec": Double(winStart) + offset, "rrMs": 980.0 + Double(i % 3) * 12.0]
        } + (26..<46).map { i in
            let offset = Double(i) * 1.0
            return ["epochSec": Double(winStart) + offset, "rrMs": 990.0]
        }
        let compareBeats: [[String: Any]] = (0..<40).map { i in
            ["epochSec": Double(winStart) + Double(i), "rrMs": 850.0]
        }
        let args = try jsonString([
            "windowStartSec": winStart,
            "windowDurationSec": 120.0,
            "title": "Primary Night",
            "subtitle": "Deep",
            "rawRr": primaryBeats,
            "epochs": [["offsetSec": 0.0, "durationSec": 60.0, "stage": "deep"]],
            "compare": [
                "title": "Compare Night",
                "subtitle": "Carbon",
                "windowStartSec": winStart,
                "windowDurationSec": 120.0,
                "rawRr": compareBeats,
            ],
            "offsetSec": 10.0,
            "scheduleDurationSec": 5.0,
        ])
        let out = try jsonDict(await CoreCall.run("goose.spacetimeMicro", args))
        let primary = try XCTUnwrap(out["primary"] as? [String: Any])
        let gaps = try XCTUnwrap(primary["gaps"] as? [[String: Any]])
        XCTAssertEqual(gaps.count, 1)
        let contact = try XCTUnwrap(out["contactPrint"] as? [String: Any])
        XCTAssertEqual(contact["stage"] as? String, "deep")
        XCTAssertEqual(contact["isNoSignalGap"] as? Bool, false)
        let schedule = try XCTUnwrap(out["phaseSchedule"] as? [[String: Any]])
        XCTAssertGreaterThan(schedule.count, 4)

        let demoOut = try jsonDict(await CoreCall.run("goose.spacetimeMicro", try jsonString(["demo": true, "windowStartSec": winStart])))
        let demoPrimary = try XCTUnwrap(demoOut["primary"] as? [String: Any])
        XCTAssertEqual(demoPrimary["isDemo"] as? Bool, true)
        XCTAssertNotNil(demoOut["compare"])
    }

    func testGoosePhaseLockAlignsNightsByTrigger() async throws {
        func makeNight(dayIso: String, onsetSec: Int64, nadirOffsetHours: Double) -> [String: Any] {
            var epochs: [Int64] = []
            var bpms: [Double] = []
            let nadirEpoch = onsetSec + Int64(nadirOffsetHours * 3_600.0)
            for idx in -12...32 {
                let ts = onsetSec + Int64(idx) * 900
                let dist = Double(abs(ts - nadirEpoch)) / 3_600.0
                epochs.append(ts)
                bpms.append(50.0 + dist * 3.0)
            }
            return [
                "dayIso": dayIso,
                "triggerEpochs": ["SLEEP_ONSET": onsetSec],
                "hrEpochs": epochs,
                "hrBpms": bpms,
            ]
        }
        let args = try jsonString([
            "trigger": "SLEEP_ONSET",
            "nights": [
                makeNight(dayIso: "2026-10-01", onsetSec: 1_790_809_200, nadirOffsetHours: 3.0),
                makeNight(dayIso: "2026-10-02", onsetSec: 1_790_895_600, nadirOffsetHours: 3.0),
                makeNight(dayIso: "2026-10-03", onsetSec: 1_790_982_000, nadirOffsetHours: 4.0),
            ],
        ])
        let out = try jsonDict(await CoreCall.run("goose.phaseLock", args))
        XCTAssertEqual(out["trigger"] as? String, "SLEEP_ONSET")
        XCTAssertEqual(out["validNightCount"] as? Int, 3)
        XCTAssertEqual(out["totalNightCount"] as? Int, 3)
        let latestCurve = try XCTUnwrap(out["latestCurve"] as? [Any])
        XCTAssertEqual(latestCurve.count, PhaseLockResult.binCount)
        XCTAssertEqual(out["medianNadirRelMin"] as? Int, 180)
        XCTAssertEqual(out["latestNadirRelMin"] as? Int, 240)
        XCTAssertEqual(out["nadirDeltaMin"] as? Int, 60)
    }

    func testBiohackSqliteOpsSnapshotOverlayAndDoseDetail() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("core-biohack-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }

        let dbPath = dir.appendingPathComponent("goose_biohack.sqlite").path
        let anchorSec: Int64 = 1_790_863_200 // 2026-10-02T14:00:00Z
        let store = try SqliteBiohackStore(
            path: dbPath,
            zone: .utc,
            clock: { anchorSec },
            observesSuspensionNotifications: false
        )

        let schedule = try DoseSchedule(
            id: "sched-caf",
            compoundId: "caffeine",
            startEpochSec: anchorSec - 14 * 86_400,
            steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(150, .mg), intervalHours: 24, durationDays: 30)]
        )
        try await store.upsertSchedule(schedule)
        try await store.upsertCompoundOverride(try PkCompoundOverride(compoundId: "caffeine", overrideHalfLifeHours: 6.0))
        try await store.saveMetabolicLog(MetabolicDayLog(date: "2026-10-02", lastMealEpochSec: anchorSec - 2 * 3_600))

        for dayOffset in 0..<10 {
            let takenAt = anchorSec - Int64(dayOffset) * 86_400 - 4 * 3_600
            let doseId = "dose-caf-\(dayOffset)"
            try await store.logDose(try DoseEvent(
                doseId, "caffeine", "Caffeine", 200, takenAt, 5.0,
                doseAmount: 200, doseUnit: .mg, overrideHalfLifeHours: 6.0
            ))
            if dayOffset == 0 {
                try await store.insertDoseNote(try DoseSessionNote(
                    id: "note-1", doseId: doseId, recordedAtEpochSec: takenAt + 300, text: "espresso shot"
                ))
            }
        }

        // 1. biohack.snapshot24h
        let snapOut = try jsonDict(await CoreCall.run("biohack.snapshot24h", try jsonString([
            "dbPath": dbPath, "zone": ["offsetSec": 0],
            "nowEpochSec": anchorSec,
        ])))
        let onBoard = try XCTUnwrap(snapOut["onBoard"] as? [[String: Any]])
        XCTAssertTrue(onBoard.contains { ($0["compoundId"] as? String) == "caffeine" })
        XCTAssertGreaterThan(try XCTUnwrap(snapOut["onBoardMassTotalMg"] as? Double), 0.0)
        XCTAssertFalse((snapOut["rivers"] as? [[String: Any]] ?? []).isEmpty)

        // 2. biohack.overlay
        let overlayOut = try jsonDict(await CoreCall.run("biohack.overlay", try jsonString([
            "dbPath": dbPath, "zone": ["offsetSec": 0],
            "endDayIso": "2026-10-02",
            "days": [
                ["dayIso": "2026-09-20", "restingHrBpm": 52.0, "hrvMs": 68.0],
                ["dayIso": "2026-09-21", "restingHrBpm": 53.0, "hrvMs": 66.0],
                ["dayIso": "2026-10-01", "restingHrBpm": 56.0, "hrvMs": 58.0],
                ["dayIso": "2026-10-02", "restingHrBpm": 57.0, "hrvMs": 56.0],
            ],
        ])))
        let overlays = try XCTUnwrap(overlayOut["overlays"] as? [[String: Any]])
        XCTAssertEqual(Set(overlays.compactMap { $0["days"] as? Int }), [30, 90])
        XCTAssertTrue(overlays.allSatisfy { ($0["compoundId"] as? String) == "caffeine" && $0["pkMeanCanonical"] != nil })

        // 3. biohack.doseDetail
        let rhrSeries: [Double?] = (0..<12).map { i in i < 6 ? 52.0 : 57.0 }
        let detailOut = try jsonDict(await CoreCall.run("biohack.doseDetail", try jsonString([
            "dbPath": dbPath, "zone": ["offsetSec": 0],
            "compoundId": "caffeine",
            "nowEpochSec": anchorSec,
            "outcomes": [
                ["key": "resting_hr", "polarity": "LOWER_IS_FAVORABLE", "values": rhrSeries],
            ],
        ])))
        XCTAssertEqual(detailOut["compoundId"] as? String, "caffeine")
        XCTAssertEqual(detailOut["overrideHalfLifeHours"] as? Double, 6.0)
        XCTAssertGreaterThan(try XCTUnwrap(detailOut["activeNowCanonical"] as? Double), 0.0)
        let history = try XCTUnwrap(detailOut["history"] as? [[String: Any]])
        XCTAssertEqual(history.count, 10)
        let notes = try XCTUnwrap(history.first?["sessionNotes"] as? [[String: Any]])
        XCTAssertEqual(notes.first?["text"] as? String, "espresso shot")
        XCTAssertNotNil(detailOut["analysis"])
    }

    func testBiohackV6PureReadOpsAndAllNineNewRpcs() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("core-biohack-v6-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }

        let dbPath = dir.appendingPathComponent("goose_biohack.sqlite").path
        let whoopPath = dir.appendingPathComponent("whoop.sqlite").path
        // Anchor: 2027-01-15T10:00:00Z
        let nowSec: Int64 = 1_800_007_200
        let biohack = try SqliteBiohackStore(
            path: dbPath,
            zone: .utc,
            clock: { nowSec },
            observesSuspensionNotifications: false
        )
        let whoop = try await WhoopStore(path: whoopPath)

        // Pure-read vs mutation routing checks.
        for readOp in [
            "biohack.snapshot24h", "biohack.overlay", "biohack.doseDetail",
            "biohack.dueGroups", "biohack.programHorizon", "biohack.programResponseRollup",
            "biohack.adherenceCalendar", "biohack.vialLots", "biohack.stackRecipes",
        ] {
            XCTAssertTrue(CoreCall.pureReadOps.contains(readOp), "Expected \(readOp) in pureReadOps")
        }
        for writeOp in ["biohack.reconstituteVial", "biohack.takeDue", "biohack.undoStackBatch"] {
            XCTAssertFalse(CoreCall.pureReadOps.contains(writeOp), "Write op \(writeOp) must not be in pureReadOps")
        }

        // Seed WHOOP DailyMetrics + BodyWeightRow + LabMarkerRow across baseline (Jan 1-7) & on-program (Jan 8-15).
        let deviceId = "whoop-v6-test"
        let registry = whoop.deviceRegistry
        try registry.add(PairedDevice(
            id: deviceId,
            brand: "WHOOP",
            model: "WHOOP 4.0",
            peripheralId: "00:00:00:00:00:02",
            sourceKind: .historyBLE,
            capabilities: [.hr, .hrv, .spo2, .sleep, .strainLoad],
            status: .active,
            addedAt: Int(nowSec - 20 * 86_400),
            lastSeenAt: Int(nowSec)
        ))
        let startDate = try XCTUnwrap(PkLocalDate(iso: "2027-01-01"))
        var metrics: [DailyMetric] = []
        var weights: [BodyWeightRow] = []
        for idx in 0..<15 {
            let day = startDate.plusDays(Int64(idx))
            let isProg = idx >= 7
            let dayEpoch = day.atStartOfDay(.utc)
            metrics.append(DailyMetric(
                day: day.description,
                totalSleepMin: isProg ? 460 : 420,
                efficiency: isProg ? 0.92 : 0.85,
                deepMin: isProg ? 90 : 75,
                remMin: isProg ? 110 : 95,
                lightMin: 240,
                disturbances: 2,
                restingHr: isProg ? 49 : 55,
                avgHrv: isProg ? 74 : 58,
                recovery: isProg ? 82 : 64,
                strain: 11.2,
                exerciseCount: 1,
                spo2Pct: 97.5,
                skinTempDevC: 0.0,
                respRateBpm: 14.0,
                steps: 9_000,
                activeKcalEst: 520
            ))
            weights.append(BodyWeightRow(
                id: "bw-\(idx)",
                deviceId: deviceId,
                day: day.description,
                takenAt: Int(dayEpoch + 28_800),
                weightKg: isProg ? 78.2 : 80.0,
                source: "scale",
                note: nil
            ))
        }
        _ = try await whoop.upsertDailyMetrics(metrics, deviceId: deviceId)
        _ = try await whoop.upsertBodyWeights(weights)
        _ = try await whoop.upsertLabMarkers([
            LabMarkerRow(
                id: "lab-hba1c-1", deviceId: WhoopStore.labBookSourceId, markerKey: "hba1c",
                category: "metabolic", day: "2027-01-02", takenAt: Int(startDate.plusDays(1).atStartOfDay(.utc) + 32_400),
                value: 5.7, valueText: nil, unit: "%", source: WhoopStore.labBookSourceId, note: nil, referenceText: nil
            ),
            LabMarkerRow(
                id: "lab-hba1c-2", deviceId: WhoopStore.labBookSourceId, markerKey: "hba1c",
                category: "metabolic", day: "2027-01-14", takenAt: Int(startDate.plusDays(13).atStartOfDay(.utc) + 32_400),
                value: 5.3, valueText: nil, unit: "%", source: WhoopStore.labBookSourceId, note: nil, referenceText: nil
            ),
        ])

        // Seed custom compound + override + program + schedules + stack recipe + pre-existing site doses.
        let customSpec = PkCompoundSpec(
            id: "bpc157_custom", name: "BPC-157 Custom", category: .custom, defaultRoute: .subcutaneous,
            defaultFormulation: .immediateRelease, unitFamily: .mass, defaultDose: DoseQuantity(250, .mcg),
            model: .bateman1Comp(.init(halfLifeHours: 4.5, timeToPeakHours: 0.6, bioavailability: 0.9)),
            provenance: PkProvenance(sourceTier: .userCustom, citation: "User custom"),
            qualitativeNotes: "Custom peptide"
        )
        try await biohack.upsertCustomCompound(customSpec)
        try await biohack.upsertCompoundOverride(try PkCompoundOverride(compoundId: "bpc157_custom", overrideHalfLifeHours: 7.0))

        try await biohack.logDose(try DoseEvent(
            "d-hist-1", "tirzepatide_sc", "Tirzepatide", 2.5, nowSec - 7 * 86_400, 144.0,
            doseAmount: 2.5, doseUnit: .mg, route: .subcutaneous, injectionSite: .abdomenUL, programId: "prog-glp"
        ))
        // Yesterday at 20:00, on a day off. The same amount logged by hand this morning would be today's dose.
        try await biohack.logDose(try DoseEvent(
            "d-hist-2", "bpc157_custom", "BPC-157 Custom", 0.25, nowSec - 14 * 3_600, 7.0,
            doseAmount: 250, doseUnit: .mcg, route: .subcutaneous, injectionSite: .abdomenUR, programId: "prog-glp"
        ))

        let program = try ProgramRecord(
            id: "prog-glp", title: "Metabolic & Repair", kind: .stack,
            startDayIso: "2027-01-08", cycleOnDays: 5, cycleOffDays: 2, rotateInjectionSites: true
        )
        // A program's first day is the day of its first dose. Started at 04:00 it has one at 09:30 that day, and 15 January is the
        // first day of its second cycle of five days on and two off.
        let programStart = try XCTUnwrap(PkLocalDate(iso: "2027-01-08")).atStartOfDay(.utc) + 4 * 3_600
        let schedA = try DoseSchedule(
            id: "sched-bpc", compoundId: "bpc157_custom", startEpochSec: programStart, active: true,
            steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(250, .mcg), intervalHours: 24, durationDays: 30, targetLocalMin: 9 * 60 + 30)],
            route: .subcutaneous, programId: program.id, cycleOnDays: 5, cycleOffDays: 2, rotateInjectionSites: true
        )
        let schedB = try DoseSchedule(
            id: "sched-thea", compoundId: "l_theanine", startEpochSec: programStart, active: true,
            steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(200, .mg), intervalHours: 24, durationDays: 30, targetLocalMin: 9 * 60 + 30)],
            route: .oral, programId: program.id, cycleOnDays: 5, cycleOffDays: 2
        )
        let recipe = try StackRecipeRecord(
            id: "rec-am", name: "Morning Peptide + Theanine",
            timingLabel: "Morning", defaultHourMin: 9 * 60 + 30,
            items: [
                try StackRecipeItem(compoundId: "bpc157_custom", doseAmount: 250, doseUnit: .mcg, route: .subcutaneous),
                try StackRecipeItem(compoundId: "l_theanine", doseAmount: 200, doseUnit: .mg, route: .oral),
            ],
            active: true, pinned: true
        )
        _ = try await biohack.saveProgramBundle(program, stackRecipe: recipe, schedules: [schedA, schedB], trial: nil)

        // 1. biohack.reconstituteVial -> biohack.vialLots
        let recOut = try jsonDict(await CoreCall.run("biohack.reconstituteVial", try jsonString([
            "dbPath": dbPath, "zone": ["offsetSec": 0],
            "compoundId": "bpc157_custom",
            "label": "BPC 10mg Vial",
            "vialMg": 10.0,
            "diluentMl": 2.0,
            "targetDoseAmount": 250.0,
            "targetDoseUnit": "MCG",
            "shelfLifeDays": 28,
            "route": "SUBCUTANEOUS",
            "reconstitutedAtEpochSec": nowSec - 2 * 86_400,
        ])))
        let lotId = try XCTUnwrap(recOut["lotId"] as? String)
        XCTAssertEqual(try XCTUnwrap(recOut["wholeDosesPerVial"] as? Int), 40)
        // Mixed two days ago, so its last day is 26 days away, and the answer says both.
        XCTAssertEqual(recOut["mixedAtEpochSec"] as? Int64, nowSec - 2 * 86_400)
        XCTAssertEqual(recOut["lastDayIso"] as? String, DoseDueSlots.logicalDay(nowSec: nowSec, zone: .utc).plusDays(26).description)
        XCTAssertEqual(try XCTUnwrap(recOut["u100SyringeUnits"] as? Double), 5.0, accuracy: 1e-6)

        let lotsOut = try jsonDict(await CoreCall.run("biohack.vialLots", try jsonString([
            "dbPath": dbPath, "zone": ["offsetSec": 0], "compoundId": "bpc157_custom", "activeOnly": true, "nowEpochSec": nowSec,
        ])))
        let lots = try XCTUnwrap(lotsOut["lots"] as? [[String: Any]])
        XCTAssertEqual(lots.first?["id"] as? String, lotId)
        XCTAssertEqual(lotsOut["openLotIds"] as? [String], [lotId])
        XCTAssertEqual(lotsOut["lotInUseId"] as? String, lotId)

        // 2. biohack.stackRecipes
        let recipesOut = try jsonDict(await CoreCall.run("biohack.stackRecipes", try jsonString([
            "dbPath": dbPath, "activeOnly": true, "nowEpochSec": nowSec,
        ])))
        let recipes = try XCTUnwrap(recipesOut["recipes"] as? [[String: Any]])
        XCTAssertEqual(recipes.map { $0["id"] as? String }, ["rec-am"])

        // 3. Updated snapshot24h / overlay / doseDetail carry custom compound override + active lot + recommended site.
        let snapOut = try jsonDict(await CoreCall.run("biohack.snapshot24h", try jsonString([
            "dbPath": dbPath, "zone": ["offsetSec": 0], "nowEpochSec": nowSec,
        ])))
        XCTAssertTrue((snapOut["onBoard"] as? [[String: Any]] ?? []).contains { ($0["compoundId"] as? String) == "bpc157_custom" })
        XCTAssertEqual((snapOut["programs"] as? [[String: Any]])?.count, 1)

        let detailOut = try jsonDict(await CoreCall.run("biohack.doseDetail", try jsonString([
            "dbPath": dbPath, "zone": ["offsetSec": 0], "whoopDbPath": whoopPath, "compoundId": "bpc157_custom", "nowEpochSec": nowSec,
        ])))
        XCTAssertEqual(detailOut["overrideHalfLifeHours"] as? Double, 7.0)
        XCTAssertNotNil(detailOut["activeLot"])
        // Upper left went to the other compound a week ago, upper right to this one. Lower right has rested from both.
        XCTAssertEqual(detailOut["recommendedSite"] as? String, "ABDOMEN_LR")

        // 4. biohack.dueGroups -> takeDue -> undoStackBatch (<15m & >=15m negative control)
        let dueOut = try jsonDict(await CoreCall.run("biohack.dueGroups", try jsonString([
            "dbPath": dbPath, "zone": ["offsetSec": 0], "nowEpochSec": nowSec,
        ])))
        let groups = try XCTUnwrap(dueOut["dueGroups"] as? [[String: Any]])
        XCTAssertEqual(groups.count, 1)
        let cards = CoreV3TestSupport.shown(dueOut), slots = cards.compactMap { $0["slotKey"] as? String }

        // Without what the cards had, nothing is stored.
        let blind = try jsonDict(await CoreCall.run("biohack.takeDue", try jsonString([
            "dbPath": dbPath, "zone": ["offsetSec": 0], "slotKeys": slots, "nowMs": nowSec * 1_000,
        ])))
        XCTAssertNotNil(blind["error"], "\(blind)")
        let confirmOut = try jsonDict(await CoreCall.run("biohack.takeDue", try jsonString([
            "dbPath": dbPath, "zone": ["offsetSec": 0], "slotKeys": slots, "shown": cards, "nowMs": nowSec * 1_000,
        ])))
        XCTAssertEqual(confirmOut["status"] as? String, "COMMITTED")
        let receipt = try XCTUnwrap(confirmOut["receipt"] as? [String: Any])
        let stackCaptureId = try XCTUnwrap(receipt["stackCaptureId"] as? String)
        let committedAtMs = try XCTUnwrap(receipt["committedAtMs"] as? Int64)

        // Negative control: undo past 15m returns expired and deletes 0 rows.
        let expiredUndo = try jsonDict(await CoreCall.run("biohack.undoStackBatch", try jsonString([
            "dbPath": dbPath, "stackCaptureId": stackCaptureId,
            "committedAtMs": committedAtMs, "nowMs": committedAtMs + IntakeCommit.undoWindowMs + 1,
        ])))
        XCTAssertEqual(expiredUndo["status"] as? String, "EXPIRED")
        XCTAssertEqual(expiredUndo["removedCount"] as? Int, 0)

        // Valid undo within 15m deletes both committed doses.
        let okUndo = try jsonDict(await CoreCall.run("biohack.undoStackBatch", try jsonString([
            "dbPath": dbPath, "stackCaptureId": stackCaptureId,
            "committedAtMs": committedAtMs, "nowMs": committedAtMs + 30_000,
        ])))
        XCTAssertEqual(okUndo["status"] as? String, "UNDONE")
        XCTAssertEqual(okUndo["removedCount"] as? Int, 2)

        // 5. biohack.programHorizon & biohack.adherenceCalendar
        let horizonOut = try jsonDict(await CoreCall.run("biohack.programHorizon", try jsonString([
            "dbPath": dbPath, "zone": ["offsetSec": 0], "programId": "prog-glp",
            "fromDayIso": "2027-01-08", "toDayIso": "2027-01-22", "nowEpochSec": nowSec,
        ])))
        let horizonSchedules = try XCTUnwrap(horizonOut["schedules"] as? [[String: Any]])
        XCTAssertEqual(horizonSchedules.count, 2)
        XCTAssertFalse((horizonSchedules.first?["days"] as? [[String: Any]] ?? []).isEmpty)

        let calOut = try jsonDict(await CoreCall.run("biohack.adherenceCalendar", try jsonString([
            "dbPath": dbPath, "zone": ["offsetSec": 0], "programId": "prog-glp",
            "fromDayIso": "2027-01-08", "toDayIso": "2027-01-15", "nowEpochSec": nowSec,
        ])))
        XCTAssertEqual((calOut["days"] as? [[String: Any]])?.count, 8)
        XCTAssertGreaterThan(try XCTUnwrap(calOut["cycleOffDays"] as? Int), 0)

        // 6. biohack.programResponseRollup (real WHOOP DailyMetrics + BodyWeight + LabMarkers, AND negative control empty WHOOP DB)
        let rollupOut = try jsonDict(await CoreCall.run("biohack.programResponseRollup", try jsonString([
            "dbPath": dbPath, "zone": ["offsetSec": 0], "whoopDbPath": whoopPath,
            "programId": "prog-glp", "todayIso": "2027-01-15", "nowEpochSec": nowSec, "baselineDays": 14,
        ])))
        let bwDelta = try XCTUnwrap(rollupOut["bodyWeightKgDelta"] as? [String: Any])
        XCTAssertEqual(bwDelta["isAbstained"] as? Bool, false)
        XCTAssertEqual(try XCTUnwrap(bwDelta["deltaMean"] as? Double), -1.8, accuracy: 1e-6)
        let rhrDelta = try XCTUnwrap(rollupOut["overallRhrDelta"] as? [String: Any])
        XCTAssertEqual(try XCTUnwrap(rhrDelta["deltaMean"] as? Double), -6.0, accuracy: 1e-6)
        XCTAssertFalse((rollupOut["biomarkerDeltas"] as? [[String: Any]] ?? []).isEmpty)

        // Negative control: pointing whoopDbPath at an empty DB abstains cleanly (no fabricated baseline).
        let emptyWhoopPath = dir.appendingPathComponent("empty_whoop.sqlite").path
        _ = try await WhoopStore(path: emptyWhoopPath)
        let abstainedOut = try jsonDict(await CoreCall.run("biohack.programResponseRollup", try jsonString([
            "dbPath": dbPath, "zone": ["offsetSec": 0], "whoopDbPath": emptyWhoopPath,
            "programId": "prog-glp", "todayIso": "2027-01-15", "nowEpochSec": nowSec, "baselineDays": 14,
        ])))
        let abstainedBw = try XCTUnwrap(abstainedOut["bodyWeightKgDelta"] as? [String: Any])
        XCTAssertEqual(abstainedBw["isAbstained"] as? Bool, true)
        XCTAssertNil(abstainedBw["deltaMean"])
    }

    /// K041: a call that decides a day and sends no zone is refused by name. It used to get UTC, where a dose set for 08:00 in
    /// Perth falls at midnight. A call that decides no day needs none.
    func testOpsThatDecideADayRefuseToGuessTheZone() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("core-biohack-zone-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        let dbPath = dir.appendingPathComponent("goose_biohack.sqlite").path, now: Int64 = 1_800_000_000
        let zone: [String: Any] = ["offsetSec": 28_800]
        _ = try jsonDict(await CoreCall.run("biohack.ensureSchema", try jsonString(["dbPath": dbPath, "zone": zone, "nowEpochSec": now])))
        let days = ["fromDayIso": "2027-01-08", "toDayIso": "2027-01-15"]
        let calls: [(String, [String: Any])] = [
            ("biohack.ensureSchema", [:]), ("biohack.dueGroups", [:]), ("biohack.snapshot24h", [:]), ("biohack.vialLots", [:]),
            ("biohack.vialBench", [:]), ("biohack.bloodworkVault", [:]), ("biohack.adherenceCalendar", days),
            ("biohack.programHorizon", days), ("biohack.daySlots", days), ("biohack.doorBundle", ["todayIso": "2027-01-15"]),
            ("biohack.programResponseRollup", ["programId": "p"]), ("biohack.doseDetail", ["compoundId": "caffeine"]),
            ("biohack.doseDetailPaged", ["compoundId": "caffeine"]), ("biohack.siteRotation", ["compoundId": "semaglutide_sc", "route": "SUBCUTANEOUS"]),
            ("biohack.usableLots", ["compoundId": "semaglutide_sc", "amount": 1.0, "unit": "MG", "route": "SUBCUTANEOUS"]),
            ("biohack.recipeDoses", ["recipeId": "r"]), ("biohack.doseVial", ["doseId": "d"]),
            ("biohack.takeDue", ["slotKeys": ["sched:s:2027-01-15"], "nowMs": now * 1_000]),
            ("biohack.snooze", ["slotKey": "sched:s:2027-01-15", "tappedAtEpochSec": now]), ("biohack.takeOverSnoozes", ["snoozes": [String: Int64]()]),
            ("biohack.doseWrite", ["op": "deleteDose", "id": "d"]), ("biohack.scheduleWrite", ["op": "deleteSchedule", "id": "s"]),
            ("biohack.programWrite", ["op": "deleteProgram", "id": "p"]), ("biohack.supplyWrite", ["op": "deleteInventoryLot", "id": "v"]),
        ]
        for (op, extra) in calls {
            let args = (["dbPath": dbPath, "nowEpochSec": now] as [String: Any]).merging(extra) { $1 }
            let answer = try jsonDict(await CoreCall.run(op, try jsonString(args)))
            XCTAssertEqual(answer["error"] as? String, "invalid input: zone", op)
            let known = try jsonDict(await CoreCall.run(op, try jsonString(args.merging(["zone": zone]) { $1 })))
            XCTAssertNotEqual(known["error"] as? String, "invalid input: zone", op)
        }
        for op in ["biohack.stackRecipes", "biohack.journalRevision", "biohack.listAllDoses"] {
            let answer = try jsonDict(await CoreCall.run(op, try jsonString(["dbPath": dbPath, "nowEpochSec": now])))
            XCTAssertNil(answer["error"], op)
        }
        _ = await CoreCall.run(CoreInternalLifecycleHook.releaseStore, try jsonString(["dbPath": dbPath]))
    }

    /// The caller owns the clock: an op whose answer depends on the time refuses to run without one, and no line of the
    /// file reads the host's.
    func testTimeDependentBiohackOpsRefuseToGuessTheClock() async throws {
        let calls: [(String, [String: Any])] = [
            ("biohack.doseDetail", ["compoundId": "caffeine"]),
            ("biohack.dueGroups", [:]),
            ("biohack.snapshot24h", [:]),
            ("biohack.programResponseRollup", ["programId": "p"]),
            ("biohack.adherenceCalendar", ["fromDayIso": "2027-01-08", "toDayIso": "2027-01-15"]),
            ("biohack.vialLots", [:]),
            ("biohack.stackRecipes", [:]),
            ("biohack.takeDue", ["slotKeys": ["sched:s:2027-01-08"]]),
            ("biohack.undoStackBatch", ["stackCaptureId": "s"]),
        ]
        for (op, args) in calls {
            let answer = await CoreCall.run(op, try jsonString(args))
            let error = try XCTUnwrap(jsonDict(answer)["error"] as? String, op)
            XCTAssertTrue(error.hasPrefix("invalid arguments"), "\(op): \(error)")
        }
        // Negative control: with the clock given, the same call answers, and answers the same. (The op's encoder does
        // not sort its keys, so the comparison is of the decoded content, not of the two strings.)
        let args = try jsonString(["dbPath": ":memory:", "zone": ["offsetSec": 0], "nowEpochSec": 1_800_000_000, "compoundId": "caffeine"])
        let first = try jsonDict(await CoreCall.run("biohack.doseDetail", args))
        XCTAssertNil(first["error"])
        XCTAssertEqual(first["curveStartEpochSec"] as? Int64, 1_799_956_800)
        let second = try jsonDict(await CoreCall.run("biohack.doseDetail", args))
        XCTAssertEqual(first as NSDictionary, second as NSDictionary)
        let source = try String(contentsOf: URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent()
            .deletingLastPathComponent().appendingPathComponent("Sources/NoopCore/CoreBiohack.swift"), encoding: .utf8)
        for clock in ["Date()", "Date.now", "CFAbsoluteTimeGetCurrent", "ContinuousClock"] {
            XCTAssertFalse(source.contains(clock), clock)
        }
    }
}
