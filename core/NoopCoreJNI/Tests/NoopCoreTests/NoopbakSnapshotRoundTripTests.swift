import Foundation
import GooseAppState
import GooseBiohack
@testable import NoopCore
import WhoopStore
import XCTest

/// `.noopbak` is lossless at the level that matters: not "the rows came back", but **the screens come back**.
///
/// The proof is one byte comparison. A store is filled with the material of golden fixtures `01` and `02` — twelve
/// compounds over five routes, a reconstituted vial with its lot, injection-site history, a program and its stack,
/// bloodwork draws, sparse body weight, ninety days of wearable days with holes in them — and the Swift Core builds
/// the root snapshot from it (`beforeJson`). The archive is exported, every local database is wiped, the archive is
/// restored, and the same builder runs again (`afterJson`). The two strings must be identical: every dose, vial
/// volume, site, program, titration, draw and number the screens read survived the trip.
@MainActor
final class NoopbakSnapshotRoundTripTests: XCTestCase {
    /// The snapshot's fixed instant: 2026-12-17T12:00:00Z. Nothing in this test reads a host clock.
    private static let nowEpochSec: Int64 = 1_797_249_600
    private static let todayIso = "2026-12-17"

    func testNoopbakRoundTripRebuildsTheSameGoldenSnapshotByteForByte() async throws {
        let fm = FileManager.default
        let root = fm.temporaryDirectory.appendingPathComponent("noopbak-golden-\(UUID().uuidString)", isDirectory: true)
        try fm.createDirectory(at: root, withIntermediateDirectories: true)
        defer { try? fm.removeItem(at: root) }

        let whoopPath = root.appendingPathComponent("whoop.sqlite").path
        let biohackPath = root.appendingPathComponent("goose_biohack.sqlite").path
        let exportScratch = root.appendingPathComponent("export-scratch", isDirectory: true)
        let extrasDir = root.appendingPathComponent("export-extras", isDirectory: true)
        let archiveURL = root.appendingPathComponent("golden-round-trip.noopbak")
        try fm.createDirectory(at: exportScratch, withIntermediateDirectories: true)

        // ── 1. Fill both stores with the fixtures' material ────────────────────────────────────────────────
        let whoop = try await WhoopStore(path: whoopPath)
        let biohack = try SqliteBiohackStore(path: biohackPath, zone: .utc, clock: { Self.nowEpochSec },
                                             observesSuspensionNotifications: false)
        try await Self.seed(whoop: whoop, biohack: biohack)
        try await whoop.checkpointWAL()

        // ── 2. The screens, as they stand ─────────────────────────────────────────────────────────────────
        let beforeJson = try await Self.goldenSnapshotJson(whoop: whoop, biohack: biohack)
        XCTAssertTrue(beforeJson.contains("\"fixtureId\" : \"noopbak_round_trip\""))

        // ── 3. Export ─────────────────────────────────────────────────────────────────────────────────────
        let stagedDigest = try await NoopBakArchive.stageExportSidecars(
            journal: biohack, coreDatabasePath: whoopPath, prefs: ["noop.journalReminder": true],
            linkLedgerPath: nil, into: extrasDir.path)
        let journalDigest = try XCTUnwrap(stagedDigest)
        var extraFiles: [String: URL] = [:]
        for name in try fm.contentsOfDirectory(atPath: extrasDir.path) where !name.hasPrefix(".") {
            extraFiles[name] = extrasDir.appendingPathComponent(name)
        }
        let settings = try JSONSerialization.data(
            withJSONObject: [GooseBackupPrefsCodec.journalDigestKey: journalDigest], options: [.sortedKeys])
        let exported = await CoreBackup.export(
            store: whoop, dbPath: whoopPath, to: archiveURL.path, scratch: exportScratch.path,
            appVersion: "0.2.2", appBuild: "4", hostSettings: settings, extraFiles: extraFiles, platform: "apple")
        XCTAssertEqual(exported, .done)

        // ── 4. Wipe: every local database is gone, as a reinstall leaves them ─────────────────────────────
        try await biohack.close()
        try whoop.close()
        for name in try fm.contentsOfDirectory(atPath: root.path) where name.hasPrefix("whoop.sqlite")
            || name.hasPrefix("goose_biohack.sqlite") {
            try fm.removeItem(at: root.appendingPathComponent(name))
        }
        XCTAssertFalse(fm.fileExists(atPath: whoopPath))
        XCTAssertFalse(fm.fileExists(atPath: biohackPath))

        // ── 5. Restore ────────────────────────────────────────────────────────────────────────────────────
        let restoreScratch = root.appendingPathComponent("restore-scratch", isDirectory: true)
        try fm.createDirectory(at: restoreScratch, withIntermediateDirectories: true)
        let restored = CoreBackup.restore(
            from: archiveURL.path, toDatabaseAt: whoopPath, scratch: restoreScratch.path,
            wantedExtraEntries: [NoopBakArchive.journalEntry, NoopBakArchive.prefsEntry])
        XCTAssertEqual(restored, .imported)
        let restoredJournalPath = CoreBackup.restoredExtrasDirectoryURL(scratch: restoreScratch.path)
            .appendingPathComponent(NoopBakArchive.journalEntry).path
        XCTAssertTrue(fm.fileExists(atPath: restoredJournalPath))

        let restoredWhoop = try await WhoopStore(path: whoopPath)
        let restoredBiohack = try SqliteBiohackStore(path: restoredJournalPath, zone: .utc, clock: { Self.nowEpochSec },
                                                     observesSuspensionNotifications: false)

        // ── 6. The screens again, from the restored stores ───────────────────────────────────────────────
        let afterJson = try await Self.goldenSnapshotJson(whoop: restoredWhoop, biohack: restoredBiohack)
        XCTAssertEqual(beforeJson, afterJson, "the restored stores render a different screen state")
        XCTAssertEqual(Data(beforeJson.utf8), Data(afterJson.utf8))

        // The snapshot is the contract, so spell out what it carried: a round trip that lost the vial or the sites
        // would have failed above, and these say which of them the comparison was actually covering.
        let before = try GooseGoldenSnapshot.decode(beforeJson)
        // Eleven have a model. The two melatonins are far under 1% of their dose, so they are not on board and keep their lane.
        XCTAssertEqual(before.substances.onBoard.count, 9)
        XCTAssertEqual(before.pkOverlay.lanes.count, 11)
        XCTAssertEqual(before.substances.inventoryLots.count, 1)
        // The U-100 draw is the one the active schedule asks for: 5 mg of a 5 mg/mL reconstitution is 1 mL, 100 units.
        // (The preset's own 250 µg target draws 5 units; the lot answers for the dose that is actually scheduled.)
        XCTAssertEqual(before.substances.inventoryLots.first?.u100UnitsPerDose, 100.0)
        XCTAssertEqual(before.substances.inventoryLots.first?.concentrationMgPerMl, 5.0)
        XCTAssertFalse(before.substances.siteRecommendations.isEmpty)
        XCTAssertEqual(before.programRollups.count, 1)
        XCTAssertNotNil(before.programRollups.first?.bodyWeightDeltaKg)
        XCTAssertFalse(before.programRollups.first?.biomarkerDeltas.isEmpty ?? true)

        // Negative control: the comparison can fail. One dose logged after the restore changes the snapshot, so the
        // equality above is a real check and not a comparison of two empty strings.
        try await restoredBiohack.logDose(try DoseEvent(
            "after-restore", "caffeine", "Caffeine", 100, Self.nowEpochSec - 1_800, 5.0, doseAmount: 100, doseUnit: .mg))
        let mutatedJson = try await Self.goldenSnapshotJson(whoop: restoredWhoop, biohack: restoredBiohack)
        XCTAssertNotEqual(beforeJson, mutatedJson)
    }

    // MARK: - The material

    /// The wearer's own compounds, one per non-oral route the catalog does not cover.
    private static let customCompounds: [PkCompoundSpec] = [
        custom("bpc157_sc", "BPC-157", .subcutaneous, DoseQuantity(250, .mcg), halfLife: 6, tmax: 0.75, f: 0.88),
        custom("testosterone_cyp_im", "Testosterone cypionate", .intramuscular, DoseQuantity(100, .mg),
               halfLife: 192, tmax: 48, f: 0.95),
        custom("oxytocin_nasal", "Oxytocin", .insufflated, DoseQuantity(24, .iu), halfLife: 0.6, tmax: 0.33, f: 0.3),
        custom("estradiol_td", "Estradiol patch", .transdermal, DoseQuantity(100, .mcg), halfLife: 36, tmax: 12, f: 0.9),
    ]

    private static func custom(_ id: String, _ name: String, _ route: Route, _ dose: DoseQuantity,
                               halfLife: Double, tmax: Double, f: Double) -> PkCompoundSpec {
        PkCompoundSpec(
            id: id, name: name, category: .custom, defaultRoute: route, defaultFormulation: .immediateRelease,
            unitFamily: dose.unit.family, defaultDose: dose,
            model: .bateman1Comp(.init(halfLifeHours: halfLife, timeToPeakHours: tmax, bioavailability: f)),
            provenance: PkProvenance(sourceTier: .userCustom, citation: "Wearer's own profile"),
            qualitativeNotes: "Custom compound")
    }

    /// Twelve compounds over seven routes, with the sites, lot, program, stack, bloodwork and sparse weight the
    /// fixtures carry.
    private static func seed(whoop: WhoopStore, biohack: SqliteBiohackStore) async throws {
        let now = nowEpochSec
        for spec in customCompounds { try await biohack.upsertCustomCompound(spec) }
        try await biohack.upsertCompoundOverride(
            try PkCompoundOverride(compoundId: "caffeine", overrideHalfLifeHours: 7.5, note: "Slow metaboliser"))

        let vial = try await biohack.reconstituteAndActivateVial(try ReconstituteVialInput(
            compoundId: "tirzepatide_sc", label: "Tirzepatide 10 mg vial", vialMg: 10, diluentMl: 2,
            targetDoseAmount: 250, targetDoseUnit: .mcg, lowThresholdDoses: 4, shelfLifeDays: 28,
            route: .subcutaneous, reconstitutedAtEpochSec: now - 2 * 86_400))

        let schedule = try DoseSchedule(
            id: "sched-tirz", compoundId: "tirzepatide_sc", startEpochSec: now - 21 * 86_400, active: true,
            steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(5, .mg), intervalHours: 168,
                                  durationDays: 56, label: "5 mg", route: .subcutaneous, targetLocalMin: 8 * 60)],
            route: .subcutaneous, programId: "prog-glp", rotateInjectionSites: true)
        let program = try ProgramRecord(id: "prog-glp", title: "GLP-1 titration", kind: .stack,
                                        startDayIso: "2026-11-26", cycleOnDays: 5, cycleOffDays: 2,
                                        rotateInjectionSites: true)
        let recipe = try StackRecipeRecord(
            id: "recipe-am", name: "Morning stack", timingLabel: "Morning", defaultHourMin: 8 * 60,
            items: [try StackRecipeItem(compoundId: "caffeine", doseAmount: 150, doseUnit: .mg, route: .oral),
                    try StackRecipeItem(compoundId: "tirzepatide_sc", doseAmount: 5, doseUnit: .mg,
                                        route: .subcutaneous)],
            active: true, pinned: true)
        _ = try await biohack.saveProgramBundle(program, stackRecipe: recipe, schedules: [schedule], trial: nil)
        try await biohack.saveCustomBehaviour(
            try CustomBehaviourRecord(id: "beh-light", title: "Morning sunlight", prompt: "15m outdoor light?",
                                      linkedConfounder: nil))

        let plan: [(String, Double, DoseUnit, Route, Double, InjectionSite?)] = [
            ("tirzepatide_sc", 5, .mg, .subcutaneous, 30, .abdomenUL),
            ("semaglutide_sc", 0.5, .mg, .subcutaneous, 54, .abdomenUR),
            ("bpc157_sc", 250, .mcg, .subcutaneous, 6, .leftQuad),
            ("testosterone_cyp_im", 100, .mg, .intramuscular, 72, .leftGlute),
            ("oxytocin_nasal", 24, .iu, .insufflated, 2, nil),
            ("estradiol_td", 100, .mcg, .transdermal, 20, nil),
            ("caffeine", 150, .mg, .oral, 7, nil),
            ("l_theanine", 200, .mg, .oral, 7, nil),
            ("magnesium_glycinate", 400, .mg, .oral, 15, nil),
            ("melatonin_er", 2, .mg, .oral, 16, nil),
            ("nicotine_buccal", 4, .mg, .buccal, 3, nil),
            ("melatonin_ir", 1, .mg, .sublingual, 8 * 24, nil),
        ]
        for (id, amount, unit, route, hoursAgo, site) in plan {
            let mg = unit.family == .mass ? try DoseQuantity(amount, unit).toCanonical() : 0
            try await biohack.logDose(try DoseEvent(
                "dose-\(id)", id, id, mg, now - Int64(hoursAgo * 3_600), 0, doseAmount: amount, doseUnit: unit,
                route: route, injectionSite: site,
                programId: route == .subcutaneous ? "prog-glp" : nil,
                lotId: id == "tirzepatide_sc" ? vial.lot.id : nil))
        }
        // Injection-site history: three earlier subcutaneous doses, each at its own site. They are older than the vial.
        for (k, site) in [InjectionSite.abdomenLL, .abdomenLR, .leftQuad].enumerated() {
            try await biohack.logDose(try DoseEvent(
                "dose-tirz-prior-\(k)", "tirzepatide_sc", "Tirzepatide", 5, now - Int64(7 * (k + 1)) * 86_400, 0,
                doseAmount: 5, doseUnit: .mg, route: .subcutaneous, injectionSite: site, programId: "prog-glp"))
        }
        try await biohack.saveBiomarkerPanel(BiomarkerPanel(
            panelId: "panel-dec", date: "2026-12-10", labName: "Synthetic Labs",
            readings: [BiomarkerReading(markerKey: "hba1c", displayName: "HbA1c", value: 5.4, unit: "%",
                                        date: "2026-12-10")]))
        try await biohack.saveBiomarkerPanel(BiomarkerPanel(
            panelId: "panel-sep", date: "2026-09-10", labName: "Synthetic Labs",
            readings: [BiomarkerReading(markerKey: "hba1c", displayName: "HbA1c", value: 5.7, unit: "%",
                                        date: "2026-09-10")]))
        try await biohack.saveMetabolicLog(MetabolicDayLog(
            date: todayIso, lastMealEpochSec: now - 4 * 3_600, bedtimeEpochSec: now + 10 * 3_600,
            alcoholUnits: 0, electrolytesMg: 500, rhrNadirOffsetHours: 3.4, confounders: [], notes: "Round trip"))

        // Ninety wearable days with a fortnight-long hole in them and no oxygen on any night.
        let end = PkLocalDate(iso: todayIso)!
        var metrics: [DailyMetric] = []
        var weights: [BodyWeightRow] = []
        for k in 0..<90 {
            let day = end.plusDays(Int64(k - 89))
            if (30...43).contains(k) || k % 7 == 3 { continue }   // the 14-day gap, plus a scattered quarter
            metrics.append(DailyMetric(
                day: day.description, totalSleepMin: 380 + Double(k % 70), efficiency: 0.86,
                deepMin: 60 + Double(k % 20), remMin: 80 + Double(k % 25), lightMin: 200, disturbances: 2,
                restingHr: 53 + k % 6, avgHrv: 44 + Double(k % 13), recovery: 50 + Double(k % 35),
                strain: 7 + Double(k % 9), exerciseCount: k % 2, spo2Pct: nil, skinTempDevC: nil,
                respRateBpm: 14.5, steps: 8_000 + k * 10, activeKcalEst: 450 + Double(k)))
            if k % 7 == 2 {
                weights.append(BodyWeightRow(id: "bw-\(k)", deviceId: WhoopStore.noopWeightSourceId,
                                             day: day.description, takenAt: Int(day.atStartOfDay(.utc)) + 25_200,
                                             weightKg: 92.4 - Double(k) * 0.03, source: "scale", note: nil))
            }
        }
        _ = try await whoop.upsertDailyMetrics(metrics, deviceId: "my-whoop-noop")
        _ = try await whoop.upsertBodyWeights(weights)
        _ = try await whoop.upsertLabMarkers([LabMarkerRow(
            id: "lab-hba1c", deviceId: WhoopStore.labBookSourceId, markerKey: "hba1c", category: "metabolic",
            day: "2026-12-12", takenAt: Int(nowEpochSec) - 5 * 86_400, value: 5.3, valueText: nil, unit: "%",
            source: WhoopStore.labBookSourceId, note: nil, referenceText: nil)])
    }

    // MARK: - The screens

    /// The root snapshot both apps render, built from whatever the two stores currently hold.
    private static func goldenSnapshotJson(whoop: WhoopStore, biohack: SqliteBiohackStore) async throws -> String {
        let now = nowEpochSec
        let zone = GooseZoneRecord.utc
        let end = PkLocalDate(iso: todayIso)!
        let dayStart = end.atStartOfDay(.utc)

        let customs = try await biohack.listCustomCompounds()
        let overrideRecords = try await biohack.listCompoundOverrides().map {
            GooseCompoundOverrideRecord(compoundId: $0.compoundId, overrideHalfLifeHours: $0.overrideHalfLifeHours,
                                        note: $0.note)
        }
        let compounds = GooseCompoundResolver(customCompounds: customs, compoundOverrides: overrideRecords)
        let lookbackStart = GoosePkSampling.recommendedWindowLookbackStart(specs: compounds.allSpecs,
                                                                           windowStart: dayStart - 10 * 86_400)
        let events = try await biohack.dosesForWindowWithLookback(
            startEpochSec: dayStart - 10 * 86_400, endEpochSec: now,
            maxHalfLifeHours: Double(dayStart - 10 * 86_400 - lookbackStart) / 3_600.0 / 6.0)
        let doses = events.map { e in
            GooseDoseRecord(id: e.id, compoundId: e.compoundId, amount: e.doseAmount, unit: e.doseUnit,
                            takenAtEpochSec: e.takenAtEpochSec, route: e.route, formulation: e.formulation,
                            fedState: e.fedState, doseUnknown: e.doseUnknown,
                            overrideHalfLifeHours: e.overrideHalfLifeHours, scheduleId: e.scheduleId,
                            externalRefId: e.externalRefId, injectionSite: e.injectionSite, programId: e.programId,
                            lotId: e.lotId, presetId: e.presetId, stackCaptureId: e.stackCaptureId,
                            scheduleStepIndex: e.scheduleStepIndex, trialId: e.trialId)
        }
        let schedules = try await biohack.activeSchedules()
        let scheduleRecords = schedules.map { s in
            GooseScheduleRecord(
                id: s.id, compoundId: s.compoundId, startEpochSec: s.startEpochSec, active: s.active,
                steps: s.steps.map {
                    .init(stepIndex: $0.stepIndex, amount: $0.doseQuantity.amount, unit: $0.doseQuantity.unit,
                          intervalHours: $0.intervalHours, durationDays: $0.durationDays,
                          label: $0.label.isEmpty ? nil : $0.label, route: $0.route, formulation: $0.formulation,
                          targetLocalMin: $0.targetLocalMin, stepKind: $0.stepKind)
                },
                route: s.route, formulation: s.formulation, note: s.note.isEmpty ? nil : s.note,
                programId: s.programId, stackRecipeId: s.stackRecipeId, trialId: s.trialId,
                endEpochSec: s.endEpochSec, cycleOnDays: s.cycleOnDays, cycleOffDays: s.cycleOffDays,
                cycleAnchorDayIso: s.cycleAnchorDayIso, stepAdvanceMode: s.stepAdvanceMode,
                rotateInjectionSites: s.rotateInjectionSites)
        }
        let meals = try await biohack.listMetabolicLogs().compactMap(\.lastMealEpochSec).sorted()
        let plannedBedtime = try await biohack.listMetabolicLogs().first { $0.date == todayIso }?.bedtimeEpochSec
        let presets = try await biohack.listPresets(compoundId: nil)
        let lots = try await biohack.listInventoryLots(compoundId: nil, activeOnly: false)
        let lotStatuses = try lots.map { lot in
            try InventoryLotStatus.evaluated(lot: lot, presets: presets, schedules: schedules, nowEpochSec: now,
                                             zone: .utc)
        }
        let programs = try await biohack.listPrograms(activeOnly: false)
        let programSummaries = programs.map {
            ProgramSummary(id: $0.id, title: $0.title, kind: $0.kind, startDayIso: $0.startDayIso,
                           endDayIso: $0.endDayIso, active: $0.active, cycleOnDays: $0.cycleOnDays,
                           cycleOffDays: $0.cycleOffDays)
        }
        let recipes = try await biohack.listStackRecipes(activeOnly: false).map {
            GooseStackRecipeSummary(id: $0.id, name: $0.name, signature: $0.signature, timingLabel: $0.timingLabel,
                                    defaultHourMin: $0.defaultHourMin, itemCount: $0.items.count)
        }

        let rows = try await whoop.dailyMetrics(deviceId: "my-whoop-noop", from: end.plusDays(-89).description,
                                                to: todayIso)
        var byDay: [String: DailyMetric] = [:]
        for row in rows { byDay[row.day] = row }
        let trendDays = (0..<90).map { k -> TrendsInputs.Day in
            let iso = end.plusDays(Int64(k - 89)).description
            guard let row = byDay[iso] else { return TrendsInputs.Day(dayIso: iso) }
            return TrendsInputs.Day(dayIso: iso, hrvMs: row.avgHrv, restingHrBpm: row.restingHr.map(Double.init),
                                    sleepMinutes: row.totalSleepMin, recoveryPct: row.recovery,
                                    dayStrain: row.strain, spo2Pct: row.spo2Pct)
        }
        let todayRow = byDay[todayIso]
        let metrics = GooseDayMetrics(
            recoveryPct: todayRow?.recovery, dayStrain: todayRow?.strain, sleepMinutes: todayRow?.totalSleepMin,
            hrvMs: todayRow?.avgHrv, restingHrBpm: todayRow?.restingHr.map(Double.init), source: .primaryStrap,
            spo2Pct: todayRow?.spo2Pct, respRateBpm: todayRow?.respRateBpm, skinTempDevC: todayRow?.skinTempDevC)

        let todayInputs = TodayInputs(
            zone: zone, nowEpochSec: now, plannedBedtimeEpochSec: plannedBedtime,
            doses: doses, mealEpochsSec: meals, schedules: scheduleRecords, metrics: metrics,
            activeStackCount: Set(doses.map(\.compoundId)).count, customCompounds: customs,
            compoundOverrides: overrideRecords)
        let substancesInputs = SubstancesInputs(
            zone: zone, riverStartEpochSec: dayStart - 10 * 86_400, riverEndEpochSec: dayStart + 86_400,
            nowEpochSec: now, bedtimeEpochSec: plannedBedtime, doses: doses, mealEpochsSec: meals,
            schedules: scheduleRecords, forecastDays: 7, customCompounds: customs,
            compoundOverrides: overrideRecords, stackRecipes: recipes, programs: programSummaries,
            inventoryLots: lotStatuses)
        let trendsInputs = TrendsInputs(zone: zone, endDayIso: todayIso, days: trendDays, doses: doses,
                                        mealEpochsSec: meals, customCompounds: customs,
                                        compoundOverrides: overrideRecords)

        let allDoses = try await biohack.listAllDoses()
        let recoveries = try await biohack.recoveries()
        let adherence = try AdherenceCalendarEvaluator.evaluate(
            schedules: schedules, doses: allDoses, recoveries: recoveries,
            fromDayIso: end.plusDays(-27).description, toDayIso: todayIso, todayIso: todayIso, zone: .utc)

        let panels = try await biohack.listBiomarkerPanels()
        // A lab row with no numeric value is a text result; it carries no delta, so it is left out rather than zeroed.
        let labMarkers = try await whoop.labMarkers(deviceId: WhoopStore.labBookSourceId, markerKey: "hba1c")
            .compactMap { row -> LabMarkerBridgeInput? in
                guard let value = row.value else { return nil }
                return LabMarkerBridgeInput(id: row.id, markerKey: row.markerKey, dayIso: row.day, value: value,
                                            unit: row.unit, source: row.source)
            }
        let wearable = rows.map {
            WearableDayObservationInput(dayIso: $0.day, recoveryPct: $0.recovery,
                                        restingHrBpm: $0.restingHr.map(Double.init), hrvMs: $0.avgHrv,
                                        deepSleepMin: $0.deepMin, remSleepMin: $0.remMin,
                                        totalSleepMin: $0.totalSleepMin)
        }
        let weights = try await whoop.bodyWeights(deviceId: WhoopStore.noopWeightSourceId,
                                                  from: end.plusDays(-89).description, to: todayIso)
            .map { BodyWeightDaySample(dayIso: $0.day, weightKg: $0.weightKg) }
        var rollups: [ProgramRollupSnapshot] = []
        for program in programs {
            let summary = try ProgramResponseRollup.evaluate(
                program: program, schedules: schedules, doses: allDoses,
                compoundSpecs: compounds.allSpecs, metrics: wearable, bodyWeights: weights,
                biomarkerPanels: BiomarkerBridge.mergeUnitSafe(panels: panels, labMarkers: labMarkers),
                todayIso: todayIso, zone: .utc)
            let deltas = try BiomarkerBridge.computeIntervalDeltas(
                panels: panels, labMarkers: labMarkers, doses: allDoses, specs: compounds.allSpecs,
                schedules: schedules, zone: .utc)
            rollups.append(ProgramRollupSnapshot(summary, biomarkerDeltas: deltas))
        }

        let snapshot = try GooseGoldenSnapshot.build(.init(
            fixtureId: "noopbak_round_trip", nowEpochSec: now, zones: try .fixed("UTC"), today: todayInputs,
            substances: substancesInputs, trends: trendsInputs,
            calibration: GooseCalibrationStatus(validNights: rows.count), adherence: adherence,
            adherenceFromDayIso: end.plusDays(-27).description, adherenceToDayIso: todayIso,
            programRollups: rollups))
        return try snapshot.json()
    }
}
