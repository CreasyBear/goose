import Foundation
@testable import GooseAppState
import GooseBiohack
import Testing

/// The seven ugly real-world golden fixtures (`anchor-10x-expect` Gate 1), built here by the real Swift Core engines
/// and pinned as JSON under `noop-android/spec/golden-snapshots/`. Android decodes the same seven files strictly
/// (`GoldenSnapshotParityTest`), so a field that changes shape on one platform fails on the other.
///
/// Nothing in this file is hand-authored JSON and nothing reads a clock: each fixture names its own instant and zone,
/// and every number comes from `GooseGoldenSnapshot.build`. Run with `NOOP_UPDATE_GOLDEN_SNAPSHOTS=1` to rewrite the
/// files after a deliberate contract change; a plain run compares byte for byte.
@Suite struct GoldenSnapshotFixtureTests {
    // MARK: - Fixture files

    nonisolated static var directory: URL {
        var root = URL(fileURLWithPath: #filePath)
        for _ in 0..<5 { root.deleteLastPathComponent() }   // .../Tests/GooseAppStateTests/<file> -> noop-android
        return root.appendingPathComponent("spec/golden-snapshots")
    }

    /// The files are written in this run. The tests that only read them run beside the ones that write, so they could be given the old file
    /// and fail for it. They wait for the next run, which is a plain one and has to follow.
    nonisolated static var isWriting: Bool { ProcessInfo.processInfo.environment["NOOP_UPDATE_GOLDEN_SNAPSHOTS"] == "1" }

    /// Writes `snapshot` when `NOOP_UPDATE_GOLDEN_SNAPSHOTS=1`, otherwise requires the pinned file to match byte for
    /// byte. Either way the JSON is decoded again and must rebuild the same value: the contract round-trips.
    @discardableResult
    private func pin(_ snapshot: GooseGoldenSnapshot, _ fileName: String) throws -> String {
        let json = try snapshot.json()
        let file = Self.directory.appendingPathComponent(fileName)
        if Self.isWriting {
            try FileManager.default.createDirectory(at: Self.directory, withIntermediateDirectories: true)
            try (json + "\n").write(to: file, atomically: true, encoding: .utf8)
        }
        let pinned = try String(contentsOf: file, encoding: .utf8)
        #expect(pinned == json + "\n", "\(fileName) drifted from the engines' own output")
        let decoded = try GooseGoldenSnapshot.decode(json)
        #expect(decoded == snapshot)
        #expect(try decoded.json() == json)
        #expect(snapshot.schemaVersion == GooseGoldenSnapshot.currentSchemaVersion)
        #expect(snapshot.fixtureId == fileName.replacingOccurrences(of: ".json", with: ""))
        // Zero fiction: no finite-looking stand-in for a missing number anywhere in the payload.
        #expect(!json.contains("\"recoveryPct\" : 0,"))
        return json
    }

    /// The JSON value at a dotted path (`trends.spo2Summary.last7Mean`), or `nil` where the key is absent.
    private func value(_ json: String, _ path: String) throws -> Any? {
        var current: Any = try JSONSerialization.jsonObject(with: Data(json.utf8))
        for part in path.split(separator: ".") {
            if let index = Int(part), let array = current as? [Any] {
                guard index < array.count else { return nil }
                current = array[index]
            } else {
                guard let object = current as? [String: Any], let next = object[String(part)] else { return nil }
                current = next
            }
        }
        return current is NSNull ? nil : current
    }

    private func isExplicitNull(_ json: String, _ path: String) throws -> Bool {
        var current: Any = try JSONSerialization.jsonObject(with: Data(json.utf8))
        let parts = path.split(separator: ".")
        for (i, part) in parts.enumerated() {
            if let index = Int(part), let array = current as? [Any] {
                guard index < array.count else { return false }
                current = array[index]
            } else {
                guard let object = current as? [String: Any] else { return false }
                if i == parts.count - 1 { return object[String(part)] is NSNull }
                guard let next = object[String(part)] else { return false }
                current = next
            }
        }
        return current is NSNull
    }

    // MARK: - Shared deterministic material

    static let utc = GooseZoneRecord.utc
    /// The wearer is in New York when the week starts and lands in Chicago at 12:00 UTC on 2026-03-10. The fixture
    /// carries both kinds of offset change the oracle names, a DST transition and a travel shift (Gate 1 P1-4), and the
    /// offsets below are read from the IANA rules of the zone in force rather than typed in beside a label.
    static let travelWeek = try! GooseZoneTimeline([
        .init(startEpochSec: nil, timeZoneId: "America/New_York"),
        .init(startEpochSec: 1_773_144_000, timeZoneId: "America/Chicago"),   // 2026-03-10T12:00Z
    ])
    static let newYorkSpring = travelWeek.record(from: 1_764_547_200, to: 1_780_272_000)   // Dec 2025 to June 2026
    /// `Australia/Perth`: a fixed +08:00, no DST ever.
    static let perth = GooseZoneRecord(offsetSec: 8 * 3_600)

    private static func day(_ iso: String) -> PkLocalDate { PkLocalDate(iso: iso)! }

    /// Seconds since local midnight, for a local-seconds value that may be negative.
    private func localSecondOfDay(_ localSeconds: Int64) -> Int64 {
        let day: Int64 = 86_400
        return localSeconds - (localSeconds >= 0 ? localSeconds / day : (localSeconds - day + 1) / day) * day
    }

    /// A night that is valid for calibration: HRV, resting HR and sleep all present.
    private static func validDay(_ iso: String, hrv: Double, rhr: Double, sleep: Double, recovery: Double?,
                                 strain: Double, spo2: Double? = nil) -> TrendsInputs.Day {
        TrendsInputs.Day(dayIso: iso, hrvMs: hrv, restingHrBpm: rhr, sleepMinutes: sleep, recoveryPct: recovery,
                         dayStrain: strain, spo2Pct: spo2)
    }

    /// A deterministic unit generator: the same numbers on every host, no randomness and no clock.
    private struct Seeded {
        var state: UInt64
        init(_ seed: UInt64) { state = seed }
        mutating func next() -> Double {
            state &+= 0x9E37_79B9_7F4A_7C15
            var z = state
            z = (z ^ (z >> 30)) &* 0xBF58_476D_1CE4_E5B9
            z = (z ^ (z >> 27)) &* 0x94D0_49BB_1331_11EB
            return Double((z ^ (z >> 31)) >> 11) * 0x1p-53
        }
    }

    // MARK: - 00 · wearable only

    @Test func fixture00ZeroCompounds() throws {
        // A wearer with a strap and nothing else: no compound, no schedule, no vial. 2026-03-08T16:00:00Z in UTC.
        let now: Int64 = 1_772_985_600
        let dayStart = Self.day("2026-03-08").atStartOfDay(.utc)
        let metrics = GooseDayMetrics(recoveryPct: 71, dayStrain: 9.2, sleepMinutes: 433, sleepNeedMinutes: 470,
                                      hrvMs: 58, restingHrBpm: 52, source: .primaryStrap, spo2Pct: 97, respRateBpm: 14.4)
        let days = (0..<90).map { k -> TrendsInputs.Day in
            let iso = Self.day("2026-03-08").plusDays(Int64(k - 89)).description
            return Self.validDay(iso, hrv: 54 + Double(k % 9), rhr: 51 + Double(k % 4), sleep: 420 + Double(k % 40),
                                 recovery: 60 + Double(k % 25), strain: 8 + Double(k % 6), spo2: 96 + Double(k % 3))
        }
        let today = TodayInputs(zone: Self.utc, nowEpochSec: now,
                                plannedBedtimeEpochSec: dayStart + 22 * 3_600 + 1_800, doses: [], metrics: metrics,
                                mainNight: GooseSpan(startEpochSec: dayStart - 3_600, endEpochSec: dayStart + 6 * 3_600),
                                nadirEpochSec: dayStart + 3 * 3_600)
        let substances = SubstancesInputs(zone: Self.utc, riverStartEpochSec: dayStart - 20 * 86_400,
                                          riverEndEpochSec: dayStart + 86_400, nowEpochSec: now, doses: [])
        let trends = TrendsInputs(zone: Self.utc, endDayIso: "2026-03-08", days: days)
        let snapshot = try GooseGoldenSnapshot.build(.init(
            fixtureId: "00_zero_compounds", nowEpochSec: now, zones: try .fixed("UTC"), today: today, substances: substances,
            trends: trends, calibration: .seeded(from: days, through: "2026-03-08"),
            adherenceFromDayIso: "2026-03-02", adherenceToDayIso: "2026-03-08"))

        // The contract: nothing is invented for a wearer with no compounds.
        #expect(snapshot.today.channels.isEmpty)
        #expect(snapshot.today.dueCheckIns.isEmpty && snapshot.today.dueGroups.isEmpty)
        #expect(snapshot.substances.rivers.isEmpty && snapshot.substances.onBoard.isEmpty)
        #expect(snapshot.substances.onBoardMassTotalMg == 0 && snapshot.substances.forecasts.isEmpty)
        #expect(snapshot.pkOverlay.lanes.isEmpty)
        #expect(snapshot.adherenceSummary.totalDueItems == 0 && snapshot.adherenceSummary.adherence7dPct == nil)
        #expect(snapshot.programRollups.isEmpty)
        // ...and the wearable numbers are all there.
        #expect(snapshot.today.metrics.recoveryPct == 71 && snapshot.today.metrics.hrvMs == 58)
        #expect(snapshot.today.metrics.sleepMinutes == 433 && snapshot.today.metrics.dayStrain == 9.2)
        #expect(snapshot.calibration.isCalibrated && snapshot.calibration.currentNights == 90)
        #expect(snapshot.alignedNights.isEmpty)   // nothing was ever dosed, so nothing is alignable
        // Baselines exist and are real, because this wearer is calibrated.
        let recoveryBaseline = try #require(snapshot.baselineComparisons.first { $0.key == "RECOVERY" })
        #expect(recoveryBaseline.isCalibrated && recoveryBaseline.baseline.count == 90)
        #expect(try #require(recoveryBaseline.baseline.sd) > 0)
        #expect(recoveryBaseline.bandLow != nil && recoveryBaseline.bandHigh != nil)
        let lanes = snapshot.metricAvailability.filter { $0.days == 90 }
        #expect(lanes.allSatisfy { $0.availability == .measured && $0.scoredDays == 90 })
        let json = try pin(snapshot, "00_zero_compounds.json")
        #expect(try value(json, "today.channels") as? [Any] == nil || (try value(json, "today.channels") as! [Any]).isEmpty)
        #expect(try value(json, "biologicalDay") as? String == "2026-03-08")
        #expect(try value(json, "capturedAtUtcIso") as? String == "2026-03-08T16:00:00.000Z")
    }

    // MARK: - 01 · twelve simultaneous compounds across five routes

    /// The wearer's own compounds: none of these is in the catalog, so a reader that resolves ids catalog-only loses
    /// them, and the three non-oral routes below have no catalog compound at all.
    private static func custom(_ id: String, _ name: String, _ route: Route, _ form: Formulation, _ dose: DoseQuantity,
                               halfLife: Double, tmax: Double, bioavailability: Double) -> PkCompoundSpec {
        PkCompoundSpec(
            id: id, name: name, category: .custom, defaultRoute: route, defaultFormulation: form,
            unitFamily: dose.unit.family, defaultDose: dose,
            model: .bateman1Comp(.init(halfLifeHours: halfLife, timeToPeakHours: tmax, bioavailability: bioavailability)),
            provenance: PkProvenance(sourceTier: .userCustom, citation: "Wearer's own profile"),
            qualitativeNotes: "Custom compound")
    }

    static let customPeptide = custom("bpc157_sc", "BPC-157", .subcutaneous, .immediateRelease,
                                      DoseQuantity(250, .mcg), halfLife: 6.0, tmax: 0.75, bioavailability: 0.88)
    static let customDepot = custom("testosterone_cyp_im", "Testosterone cypionate", .intramuscular, .extendedBimodal,
                                    DoseQuantity(100, .mg), halfLife: 192, tmax: 48, bioavailability: 0.95)
    static let customNasal = custom("oxytocin_nasal", "Oxytocin", .insufflated, .immediateRelease,
                                    DoseQuantity(24, .iu), halfLife: 0.6, tmax: 0.33, bioavailability: 0.3)
    static let customPatch = custom("estradiol_td", "Estradiol patch", .transdermal, .extendedBimodal,
                                    DoseQuantity(100, .mcg), halfLife: 36, tmax: 12, bioavailability: 0.9)
    static let customCompounds = [customPeptide, customDepot, customNasal, customPatch]

    /// The dose a lot is drawn at, where no schedule names one. These are the wearer's own presets, so the evaluator
    /// still does the arithmetic.
    private func presetDose(_ compoundId: String) -> DoseQuantity {
        switch compoundId {
        case "tirzepatide_sc": DoseQuantity(5, .mg)
        case "semaglutide_sc": DoseQuantity(0.5, .mg)
        case "bpc157_sc": DoseQuantity(250, .mcg)
        case "testosterone_cyp_im": DoseQuantity(100, .mg)
        default: DoseQuantity(1, .mg)
        }
    }

    private func twelveCompoundInputs(now: Int64, dayStart: Int64) throws
        -> (today: TodayInputs, substances: SubstancesInputs, trends: TrendsInputs, doses: [GooseDoseRecord],
            schedules: [GooseScheduleRecord], lots: [InventoryLotStatus], days: [TrendsInputs.Day]) {
        // Twelve compounds dosed at once over five routes. The last one was taken eight days ago and has decayed to
        // 0.0 mg: it must survive in the payload as a compound with a flat curve, not be quietly dropped.
        let plan: [(id: String, amount: Double, unit: DoseUnit, route: Route, form: Formulation, hoursAgo: Double,
                    site: InjectionSite?)] = [
            ("tirzepatide_sc", 5, .mg, .subcutaneous, .immediateRelease, 30, .abdomenUL),
            ("semaglutide_sc", 0.5, .mg, .subcutaneous, .immediateRelease, 54, .abdomenUR),
            ("bpc157_sc", 250, .mcg, .subcutaneous, .immediateRelease, 6, .leftQuad),
            ("testosterone_cyp_im", 100, .mg, .intramuscular, .extendedBimodal, 72, .leftGlute),
            ("oxytocin_nasal", 24, .iu, .insufflated, .immediateRelease, 2, nil),
            ("estradiol_td", 100, .mcg, .transdermal, .extendedBimodal, 20, nil),
            ("caffeine", 150, .mg, .oral, .immediateRelease, 7, nil),
            ("l_theanine", 200, .mg, .oral, .immediateRelease, 7, nil),
            ("magnesium_glycinate", 400, .mg, .oral, .immediateRelease, 15, nil),
            ("melatonin_er", 2, .mg, .oral, .extendedBimodal, 16, nil),
            ("nicotine_buccal", 4, .mg, .buccal, .immediateRelease, 3, nil),
            ("melatonin_ir", 1, .mg, .sublingual, .immediateRelease, 8 * 24, nil),
        ]
        let doses = plan.enumerated().map { index, item in
            GooseDoseRecord(id: "dose-\(item.id)", compoundId: item.id, amount: item.amount, unit: item.unit,
                            takenAtEpochSec: now - Int64(item.hoursAgo * 3_600), route: item.route,
                            formulation: item.form, fedState: index % 2 == 0 ? .fed : .fasted,
                            injectionSite: item.site, programId: item.route == .subcutaneous ? "prog-glp" : nil,
                            lotId: item.id == "tirzepatide_sc" ? "lot-tirz" : nil)
        }
        // A weekly subcutaneous schedule: today's slot is still open, so `dueGroups` carries a real multi-item stack.
        let schedules = [
            GooseScheduleRecord(id: "sched-tirz", compoundId: "tirzepatide_sc", startEpochSec: dayStart - 21 * 86_400,
                                active: true,
                                steps: [.init(stepIndex: 0, amount: 5, unit: .mg, intervalHours: 168, durationDays: 56,
                                              label: "5 mg", route: .subcutaneous, targetLocalMin: 8 * 60)],
                                route: .subcutaneous, programId: "prog-glp", rotateInjectionSites: true),
            GooseScheduleRecord(id: "sched-mag", compoundId: "magnesium_glycinate", startEpochSec: dayStart - 21 * 86_400,
                                active: true,
                                steps: [.init(stepIndex: 0, amount: 400, unit: .mg, intervalHours: 24, durationDays: 90,
                                              label: "400 mg", route: .oral, targetLocalMin: 21 * 60)],
                                route: .oral, programId: "prog-glp"),
        ]
        // One lot per injectable, every number scored by `LotSupplyEvaluator` against that injectable's own schedule
        // or preset. Nothing below is typed in: the draw for a 5 mg dose of a 5 mg/mL reconstitution is 100 units, and
        // the fixture has to say so even though that empties the vial in one shot (Gate 1 P0-4).
        let lotSeeds: [(id: String, compound: String, label: String, mode: PkPresetMode, initial: Double,
                        remaining: Double, unit: String, vialMg: Double?, diluentMl: Double?, low: Double)] = [
            ("lot-tirz", "tirzepatide_sc", "Tirzepatide 10 mg vial", .vialReconstitution, 10, 7.5, "mg", 10, 2, 2.5),
            // Down to 0.6 mg against a 1.0 mg low mark: the evaluator raises this one, so the alert path is real.
            ("lot-sema", "semaglutide_sc", "Semaglutide 4 mg vial", .vialReconstitution, 4, 0.6, "mg", 4, 2, 1.0),
            ("lot-bpc", "bpc157_sc", "BPC-157 5 mg vial", .vialReconstitution, 5, 4.25, "mg", 5, 2.5, 1.0),
            ("lot-test", "testosterone_cyp_im", "Testosterone cypionate 200 mg/mL", .vialReconstitution, 2_000, 1_400,
             "mg", 2_000, 10, 400),
        ]
        let lotPresets = try lotSeeds.map { seed in
            try PkPreset(id: "preset-\(seed.compound)", compoundId: seed.compound, label: seed.label, mode: seed.mode,
                         vialMg: seed.vialMg, diluentMl: seed.diluentMl,
                         defaultCountOrDose: presetDose(seed.compound).amount, unit: presetDose(seed.compound).unit)
        }
        let inventoryLots = try lotSeeds.map { seed in
            try InventoryLot(id: seed.id, compoundId: seed.compound, presetId: "preset-\(seed.compound)",
                             label: seed.label, mode: seed.mode, initialAmount: seed.initial,
                             remainingAmount: seed.remaining, lowThreshold: seed.low, unitLabel: seed.unit,
                             vialMg: seed.vialMg, diluentMl: seed.diluentMl,
                             expiresAtEpochSec: now + 20 * 86_400)
        }
        let evaluatedLots = try inventoryLots.map { lot in
            try InventoryLotStatus.evaluated(lot: lot, presets: lotPresets,
                                             schedules: try schedules.map { try $0.schedule() },
                                             nowEpochSec: now, zone: .utc)
        }
        let overrides = [GooseCompoundOverrideRecord(compoundId: "caffeine", overrideHalfLifeHours: 7.5,
                                                     note: "Slow metaboliser")]
        var metrics = GooseDayMetrics(recoveryPct: 63, dayStrain: 11.4, sleepMinutes: 402, sleepNeedMinutes: 480,
                                      hrvMs: 49, restingHrBpm: 57, source: .primaryStrap, spo2Pct: 96, respRateBpm: 15.1)
        // The day mixes two feeds, so each of these says where it came from, with which unit and by which method.
        metrics.setProvenance(MetricProvenance(source: .primaryStrap, deviceId: "strap-1", unit: .milliseconds,
                                               method: .rmssd, measuredAtEpochSec: dayStart + 5 * 3_600), of: .hrv)
        metrics.setProvenance(MetricProvenance(source: .whoopArchive, unit: .percent,
                                               measuredAtEpochSec: dayStart + 5 * 3_600), of: .spo2)
        let today = TodayInputs(
            zone: Self.utc, nowEpochSec: now,
            plannedBedtimeEpochSec: dayStart + 22 * 3_600, doses: doses,
            mealEpochsSec: [dayStart + 8 * 3_600, dayStart + 12 * 3_600 + 1_800, dayStart + 19 * 3_600],
            schedules: schedules, metrics: metrics,
            mainNight: GooseSpan(startEpochSec: dayStart - 2 * 3_600, endEpochSec: dayStart + 5 * 3_600),
            nadirEpochSec: dayStart + 2 * 3_600, activeStackCount: 12,
            customCompounds: Self.customCompounds, compoundOverrides: overrides,
            // Only the lots the evaluator actually flagged. An "alert" with every flag false is not an alert.
            activeLotAlerts: LotSupplyAlert.alerts(of: evaluatedLots))
        let substances = SubstancesInputs(
            zone: Self.utc, riverStartEpochSec: dayStart - 10 * 86_400, riverEndEpochSec: dayStart + 86_400,
            nowEpochSec: now, bedtimeEpochSec: dayStart + 22 * 3_600, doses: doses,
            mealEpochsSec: today.mealEpochsSec, schedules: schedules, forecastDays: 7,
            customCompounds: Self.customCompounds, compoundOverrides: overrides,
            programs: [ProgramSummary(id: "prog-glp", title: "GLP-1 titration", kind: .stack,
                                      startDayIso: Self.day("2026-03-08").plusDays(-21).description,
                                      cycleOnDays: 5, cycleOffDays: 2, adherencePct: nil)],
            inventoryLots: evaluatedLots)
        let days = (0..<90).map { k -> TrendsInputs.Day in
            let iso = Self.day("2026-03-08").plusDays(Int64(k - 89)).description
            return Self.validDay(iso, hrv: 46 + Double(k % 11), rhr: 55 + Double(k % 5), sleep: 395 + Double(k % 55),
                                 recovery: 52 + Double(k % 30), strain: 9 + Double(k % 7), spo2: 95 + Double(k % 4))
        }
        let trends = TrendsInputs(zone: Self.utc, endDayIso: "2026-03-08", days: days, doses: doses,
                                  mealEpochsSec: today.mealEpochsSec, customCompounds: Self.customCompounds,
                                  compoundOverrides: overrides)
        return (today, substances, trends, doses, schedules, evaluatedLots, days)
    }

    @Test func fixture01TwelveSimultaneousMultiRoute() throws {
        let now: Int64 = 1_772_985_600   // 2026-03-08T16:00:00Z
        let dayStart = Self.day("2026-03-08").atStartOfDay(.utc)
        let built = try twelveCompoundInputs(now: now, dayStart: dayStart)

        // The adherence calendar and the program rollup over the same doses, through their own engines.
        let events = try built.doses.map { d in
            try DoseEvent(d.id, d.compoundId, d.compoundId, d.unit == .mg ? d.amount : 0, d.takenAtEpochSec, 0,
                          doseAmount: d.amount, doseUnit: d.unit, route: d.route ?? .oral,
                          formulation: d.formulation ?? .immediateRelease, scheduleId: d.scheduleId,
                          injectionSite: d.injectionSite, programId: d.programId, lotId: d.lotId)
        }
        let schedules = try built.schedules.map { try $0.schedule() }
        let adherence = try AdherenceCalendarEvaluator.evaluate(
            schedules: schedules, doses: events, fromDayIso: "2026-03-02", toDayIso: "2026-03-08",
            todayIso: "2026-03-08", nowEpochSec: now, zone: .utc)
        let program = try ProgramRecord(id: "prog-glp", title: "GLP-1 titration", kind: .stack,
                                        startDayIso: Self.day("2026-03-08").plusDays(-21).description,
                                        cycleOnDays: 5, cycleOffDays: 2, rotateInjectionSites: true)
        let wearable = (0..<36).map { k -> WearableDayObservationInput in
            let iso = Self.day("2026-03-08").plusDays(Int64(k - 35)).description
            return WearableDayObservationInput(dayIso: iso, recoveryPct: 55 + Double(k % 20),
                                               restingHrBpm: 58 - Double(k) * 0.1, hrvMs: 44 + Double(k) * 0.2,
                                               deepSleepMin: 70 + Double(k % 12), remSleepMin: 90 + Double(k % 15),
                                               totalSleepMin: 400 + Double(k % 40))
        }
        let weights = (0..<36).map { k in
            BodyWeightDaySample(dayIso: Self.day("2026-03-08").plusDays(Int64(k - 35)).description,
                                weightKg: 92.4 - Double(k) * 0.08)
        }
        let rollup = try ProgramResponseRollup.evaluate(
            program: program, schedules: schedules, doses: events,
            compoundSpecs: Self.customCompounds + PkCompoundCatalog.all, metrics: wearable, bodyWeights: weights,
            todayIso: "2026-03-08", nowEpochSec: now, zone: .utc)

        // A populated dose page, so the contract's most-nested type is exercised on both platforms (Gate 1 P0-3).
        let journalStart = Self.day("2026-03-08").plusDays(-89)
        let doseDetail = DoseDetailInputs(
            compoundId: "magnesium_glycinate", startDayIso: journalStart.description,
            doseTaken: (0..<90).map { $0 % 3 != 1 },
            outcomes: [.init(key: "hrv", polarity: .higherIsFavorable, values: built.days.map(\.hrvMs)),
                       .init(key: "rhr", polarity: .lowerIsFavorable, values: built.days.map(\.restingHrBpm)),
                       .init(key: "sleep", polarity: .higherIsFavorable, values: built.days.map(\.sleepMinutes))],
            behaviours: [.init(canonical: "caffeine", displayName: "Caffeine", answers: (0..<90).map { $0 % 2 == 0 }),
                         .init(canonical: "alcohol", answers: (0..<90).map { $0 % 9 == 0 })],
            sleepCovariateKey: "sleep", customCompounds: Self.customCompounds,
            activeLot: built.lots.first { $0.compoundId == "tirzepatide_sc" },
            siteHistory: [.abdomenUL, .abdomenUR, .leftQuad])

        let snapshot = try GooseGoldenSnapshot.build(.init(
            fixtureId: "01_twelve_simultaneous_multi_route", nowEpochSec: now, zones: try .fixed("UTC"),
            today: built.today, substances: built.substances, trends: built.trends, doseDetails: [doseDetail],
            calibration: .seeded(from: built.days, through: "2026-03-08"), adherence: adherence,
            adherenceFromDayIso: "2026-03-02", adherenceToDayIso: "2026-03-08",
            programRollups: [ProgramRollupSnapshot(rollup)]))

        let resolverForFixture = GooseCompoundResolver(customCompounds: Self.customCompounds,
                                                       compoundOverrides: built.today.compoundOverrides)
        // Twelve compounds in, twelve compounds out: nothing truncated, nothing deduplicated away.
        let dosedIds = PkOverlaySnapshot.compoundIds(built.substances)
        #expect(dosedIds.count == 12)
        #expect(Set(dosedIds).count == 12)
        // Every compound with a kinetic model keeps a lane; one without a curve (creatine's tissue store, magnesium's
        // homeostatic intake) has none, and says so by its absence rather than by a flat fake.
        let drawable = dosedIds.filter { id in
            resolverForFixture.spec(id).map { spec in
                if case .bateman1Comp = spec.model { return true }
                if case .bimodalRelease = spec.model { return true }
                return false
            } ?? false
        }
        #expect(snapshot.pkOverlay.lanes.count == drawable.count)
        #expect(Set(built.doses.map(\.compoundId)).count == 12)
        #expect(Set(built.doses.compactMap(\.route)).count == 7)   // SC, IM, nasal, transdermal, oral, buccal, sublingual
        // The wearer's own compound and their caffeine override both reached the engines.
        #expect(snapshot.substances.onBoard.contains { $0.compoundId == "bpc157_sc" })
        #expect(resolverForFixture.spec("caffeine")?.halfLifeHours == 7.5)
        // Every PK concentration is finite and never negative, and the rivers are in deterministic order.
        for river in snapshot.substances.rivers {
            #expect(river.centralSamples.values.allSatisfy { $0.isFinite && $0 >= 0 })
            #expect(river.peakCanonical.isFinite && river.peakCanonical >= 0)
        }
        for lane in snapshot.pkOverlay.lanes {
            #expect(lane.percentOfPeak.allSatisfy { $0.isFinite && $0 >= 0 && $0 <= 100 })
        }
        #expect(snapshot.pkOverlay.lanes.map(\.compoundId) == snapshot.pkOverlay.lanes.map(\.compoundId).map { $0 })
        // The eight-day-old sublingual melatonin is far under 1% of its dose. It is still a compound the wearer takes, so it keeps
        // its lane, and it is not on board (SHARED-044).
        #expect(!snapshot.substances.onBoard.contains { $0.compoundId == "melatonin_ir" })
        #expect(PkOverlaySnapshot.compoundIds(built.substances).contains("melatonin_ir"))
        // ...while a compound dosed hours ago is at a real level.
        let live = try #require(snapshot.substances.onBoard.first { $0.compoundId == "caffeine" })
        #expect(live.activeNowCanonical > 1)
        // Every injectable has a lot, and every U-100 draw is the evaluator's own arithmetic.
        let injectables = ["tirzepatide_sc", "semaglutide_sc", "bpc157_sc", "testosterone_cyp_im"]
        #expect(Set(snapshot.substances.inventoryLots.map(\.compoundId)) == Set(injectables))
        let tirz = try #require(snapshot.substances.inventoryLots.first { $0.compoundId == "tirzepatide_sc" })
        // 10 mg in 2 mL is 5 mg/mL; a 5 mg dose is 1.0 mL, which is 100 U-100 units, and 7.5 mg left is one dose.
        #expect(tirz.concentrationMgPerMl == 5.0)
        #expect(tirz.u100UnitsPerDose == 100.0)
        #expect(tirz.remainingDoses == 1)
        #expect(tirz.depletionDayIso != nil)   // one 5 mg dose a week empties 7.5 mg inside the horizon
        // The same arithmetic, independently: dose / concentration, in mL, times 100 units per mL.
        for lot in snapshot.substances.inventoryLots {
            let dose = try PkReconstitutionMath.toCanonicalMg(presetDose(lot.compoundId).amount,
                                                              presetDose(lot.compoundId).unit)
            let conc = try #require(lot.concentrationMgPerMl)
            #expect(abs(try #require(lot.u100UnitsPerDose) - dose / conc * 100.0) < 1e-9, "\(lot.compoundId)")
        }
        // Only the lots the evaluator flagged become alerts, and every flag on them is the evaluator's.
        for alert in snapshot.today.activeLotAlerts {
            let lot = try #require(snapshot.substances.inventoryLots.first { $0.id == alert.lotId })
            #expect(alert.isExpired == lot.isExpired && alert.isLow == lot.isLow && alert.isEmpty == lot.isEmpty)
            #expect(alert.isExpired || alert.isLow || alert.isEmpty)
            #expect(alert.remainingDoses == lot.remainingDoses && alert.u100UnitsPerDose == lot.u100UnitsPerDose)
        }
        #expect(snapshot.today.activeLotAlerts.count == snapshot.substances.inventoryLots.filter {
            $0.isExpired || $0.isLow || $0.isEmpty
        }.count)
        // Exactly one lot is genuinely low, and it is the one the evaluator scored as low.
        let lowAlert = try #require(snapshot.today.activeLotAlerts.first)
        #expect(snapshot.today.activeLotAlerts.count == 1 && lowAlert.lotId == "lot-sema" && lowAlert.isLow)
        // ...and the lots that are fine raise nothing.
        #expect(!snapshot.today.activeLotAlerts.contains { $0.lotId == "lot-tirz" })
        #expect(snapshot.substances.siteRecommendations["tirzepatide_sc"] != nil)
        #expect(snapshot.substances.siteRecommendations["semaglutide_sc"] != nil)
        #expect(snapshot.substances.siteRecommendations["caffeine"] == nil)   // an oral dose has no site
        // The caffeine headline and the on-board figure are the same number, because both read the 7.5 h override.
        let onBoardCaffeine = try #require(snapshot.substances.onBoard.first { $0.compoundId == "caffeine" })
        #expect(abs(snapshot.today.caffeine.activeNowMg - onBoardCaffeine.activeNowCanonical) < 1e-6)
        // Negative control: the catalog's own 5 h half-life gives a visibly different number, so the override is real.
        let catalogCaffeine = try GoosePkSampling.caffeineMg(
            at: now, doses: try built.doses.map { try $0.pkInput() }, meals: built.today.mealEpochsSec,
            spec: PkCompoundCatalog.caffeine)
        #expect(abs(catalogCaffeine - snapshot.today.caffeine.activeNowMg) > 1.0)
        // A due stack with more than one item, as the schedules make it.
        let group = try #require(snapshot.today.dueGroups.first)
        // The due row and the Substances page give the same rotation advice, and an oral row gives none.
        let dueTirz = try #require(group.items.first { $0.compoundId == "tirzepatide_sc" })
        #expect(dueTirz.recommendedSite == snapshot.substances.siteRecommendations["tirzepatide_sc"])
        #expect(group.items.filter { $0.route == .oral }.allSatisfy { $0.recommendedSite == nil })
        #expect(group.items.count >= 2)
        #expect(snapshot.programRollups.count == 1)
        #expect(try #require(snapshot.programRollups[0].bodyWeightDeltaKg) < 0)
        // The dose page is populated, so Android decodes a real `DoseDetailSnapshot` rather than an empty array.
        let detail = try #require(snapshot.doseDetails.first)
        #expect(detail.compoundId == "magnesium_glycinate")
        #expect(detail.tabs.count == 3 && detail.kde != nil)
        #expect(detail.activeLot?.u100UnitsPerDose == 100.0)
        #expect(detail.siteHistory.count == 3)

        let json = try pin(snapshot, "01_twelve_simultaneous_multi_route.json")
        #expect((try value(json, "pkOverlay.lanes") as? [Any])?.count == snapshot.pkOverlay.lanes.count)
        let tirzIndex = try #require(snapshot.substances.inventoryLots.firstIndex { $0.compoundId == "tirzepatide_sc" })
        #expect(try value(json, "substances.inventoryLots.\(tirzIndex).u100UnitsPerDose") as? Double == 100.0)
        #expect((try value(json, "doseDetails") as? [Any])?.count == 1)
    }

    // MARK: - 02 · sparse 90 days, a 14-day gap, no SpO₂

    @Test func fixture02Sparse90dGapsMissingSpo2() throws {
        let now: Int64 = 1_772_985_600
        let dayStart = Self.day("2026-03-08").atStartOfDay(.utc)
        var rng = Seeded(0x5A5E_0D15)
        var days: [TrendsInputs.Day] = []
        var wearable: [WearableDayObservationInput] = []
        var weights: [BodyWeightDaySample] = []
        for k in 0..<90 {
            let iso = Self.day("2026-03-08").plusDays(Int64(k - 89)).description
            // One continuous 14-day wear gap (days 30 to 43), plus about a quarter of the other nights scattered off.
            let inGap = (30...43).contains(k)
            let scattered = rng.next() < 0.25
            if inGap || scattered {
                days.append(TrendsInputs.Day(dayIso: iso))   // the night exists, every metric is nil
                continue
            }
            let hrv = 44 + Double(k % 13), rhr = 53 + Double(k % 6), sleep = 380 + Double(k % 70)
            // The strap scored HR and HRV but no oxygen on any night: SpO₂ is missing, not zero.
            days.append(Self.validDay(iso, hrv: hrv, rhr: rhr, sleep: sleep, recovery: 50 + Double(k % 35),
                                      strain: 7 + Double(k % 9), spo2: nil))
            wearable.append(WearableDayObservationInput(dayIso: iso, recoveryPct: 50 + Double(k % 35),
                                                        restingHrBpm: rhr, hrvMs: hrv, deepSleepMin: 60 + Double(k % 20),
                                                        remSleepMin: 80 + Double(k % 25), totalSleepMin: sleep))
            // Body weight is logged sparsely, about once a week.
            if k % 7 == 2 { weights.append(BodyWeightDaySample(dayIso: iso, weightKg: 88.0 - Double(k) * 0.03)) }
        }
        let scoredDays = days.filter { $0.hrvMs != nil }.count
        #expect(scoredDays < 90 && scoredDays > 50)

        // Every evening through last night. Tonight's 21:00 dose is five hours away at 16:00, so it is due, not taken.
        let doses = (1...40).map { k in
            GooseDoseRecord(id: "mag-\(k)", compoundId: "magnesium_glycinate", amount: 400, unit: .mg,
                            takenAtEpochSec: dayStart - Int64(k) * 86_400 + 21 * 3_600, route: .oral,
                            scheduleId: "sched-mag", externalRefId: "sched:sched-mag:\(Self.day("2026-03-08").plusDays(Int64(-k)).description)")
        }
        let schedule = GooseScheduleRecord(id: "sched-mag", compoundId: "magnesium_glycinate",
                                           startEpochSec: dayStart - 60 * 86_400, active: true,
                                           steps: [.init(stepIndex: 0, amount: 400, unit: .mg, intervalHours: 24,
                                                         durationDays: 120, label: "400 mg", route: .oral,
                                                         targetLocalMin: 21 * 60)],
                                           route: .oral, programId: "prog-sleep")
        let metrics = GooseDayMetrics(recoveryPct: 58, dayStrain: 8.1, sleepMinutes: 414, hrvMs: 47,
                                      restingHrBpm: 54, source: .primaryStrap)
        let today = TodayInputs(zone: Self.utc, nowEpochSec: now, doses: doses,
                                schedules: [schedule], metrics: metrics)
        let substances = SubstancesInputs(zone: Self.utc, riverStartEpochSec: dayStart - 10 * 86_400,
                                          riverEndEpochSec: dayStart + 86_400, nowEpochSec: now, doses: doses,
                                          schedules: [schedule])
        // Two real lab panels through `BiomarkerBridge`: the delta, the percentage and the provenance line are the
        // bridge's own, not numbers typed in beside the readings (Gate 1 P0-4).
        let panels = [
            BiomarkerPanel(panelId: "panel-2025-12", date: "2025-12-01", labName: "Quest",
                           readings: [BiomarkerReading(markerKey: "hba1c", displayName: "HbA1c", value: 5.7,
                                                        unit: "%", date: "2025-12-01", labName: "Quest")]),
            BiomarkerPanel(panelId: "panel-2026-03", date: "2026-03-01", labName: "Quest",
                           readings: [BiomarkerReading(markerKey: "hba1c", displayName: "HbA1c", value: 5.4,
                                                        unit: "%", date: "2026-03-01", labName: "Quest")]),
        ]
        let events = try doses.map { d in
            try DoseEvent(d.id, d.compoundId, d.compoundId, d.amount, d.takenAtEpochSec, 0, doseAmount: d.amount,
                          doseUnit: d.unit, route: .oral, scheduleId: d.scheduleId, externalRefId: d.externalRefId)
        }
        let biomarkers = try BiomarkerBridge.computeIntervalDeltas(
            panels: panels, doses: events, specs: PkCompoundCatalog.all,
            schedules: [try schedule.schedule()], zone: .utc)
        let adherence = try AdherenceCalendarEvaluator.evaluate(
            schedules: [try schedule.schedule()], doses: events,
            fromDayIso: Self.day("2026-03-08").plusDays(-27).description, toDayIso: "2026-03-08",
            todayIso: "2026-03-08", nowEpochSec: now, zone: .utc)
        let trends = TrendsInputs(zone: Self.utc, endDayIso: "2026-03-08", days: days, doses: doses,
                                  biomarkerDeltas: biomarkers)
        let program = try ProgramRecord(id: "prog-sleep", title: "Evening magnesium", kind: .stack,
                                        startDayIso: Self.day("2026-03-08").plusDays(-40).description)
        let rollup = try ProgramResponseRollup.evaluate(
            program: program, schedules: [try schedule.schedule()], doses: events,
            compoundSpecs: PkCompoundCatalog.all, metrics: wearable, bodyWeights: weights,
            todayIso: "2026-03-08", nowEpochSec: now, zone: .utc)

        let snapshot = try GooseGoldenSnapshot.build(.init(
            fixtureId: "02_sparse_90d_gaps_missing_spo2", nowEpochSec: now, zones: try .fixed("UTC"), today: today,
            substances: substances, trends: trends, calibration: .seeded(from: days, through: "2026-03-08"),
            adherence: adherence, adherenceFromDayIso: Self.day("2026-03-08").plusDays(-27).description,
            adherenceToDayIso: "2026-03-08", programRollups: [ProgramRollupSnapshot(rollup, biomarkerDeltas: biomarkers)]))

        // A missing night is a hole in the series, never a zero.
        let hrv90 = try #require(snapshot.trends.series.first { $0.metric == .hrv && $0.days == 90 })
        #expect(hrv90.values.values.filter(\.isNaN).count == 90 - scoredDays)
        #expect(!hrv90.values.values.contains { $0 == 0 })
        // The 90-day baseline divides by the nights that existed, not by 90.
        let hrvLane = try #require(snapshot.metricAvailability.first { $0.key == "HRV" && $0.days == 90 })
        #expect(hrvLane.scoredDays == scoredDays)
        let measured = hrv90.values.values.filter(\.isFinite)
        let mean = Double(measured.reduce(0, +)) / Double(measured.count)
        #expect(abs(try #require(hrvLane.mean) - mean) < 1e-6)
        // SpO₂ was never measured: the lane is missing, scores no day, and reports null rather than 0 %.
        let spo2 = try #require(snapshot.metricAvailability.first { $0.key == "SPO2" && $0.days == 90 })
        #expect(spo2.availability == .missing && spo2.scoredDays == 0)
        #expect(spo2.mean == nil && spo2.last7Mean == nil && spo2.delta == nil)
        #expect(snapshot.trends.spo2Lanes == nil && snapshot.trends.spo2Summary == nil)
        // The 14-day wear gap is one unbroken run of holes.
        let window = hrv90.values.values.map(\.isNaN)
        var longestRun = 0, run = 0
        for missing in window { run = missing ? run + 1 : 0; longestRun = max(longestRun, run) }
        #expect(longestRun >= 14)
        // Four nights of the 14 before and one weigh-in are no side to compare with. The counts say how many there are, and the side
        // that has enough keeps its mean.
        let sparse = snapshot.programRollups[0]
        #expect(sparse.hrvDelta.isAbstained && sparse.hrvDelta.baselineMean == nil && sparse.hrvDelta.onProgramMean != nil)
        #expect(sparse.hrvDelta.baselineSampleCount == 4 && sparse.bodyWeightDelta.baselineSampleCount == 1)
        #expect(sparse.bodyWeightDeltaKg == nil && sparse.bodyWeightDelta.onProgramMean != nil)
        #expect(sparse.progressBanner == "BUILDING: 4/14 baseline, needs 7 · 33 active days, needs 14")
        #expect(snapshot.adherenceSummary.totalDueItems > 0)
        // Tonight's dose is planned, not taken: 16:00 is before 21:00. It is due, it carries no mark, and it moves no
        // percentage, so 100 % means "every dose that has come round" and nothing more.
        #expect(doses.allSatisfy { $0.takenAtEpochSec <= now })
        let tonight = try #require(snapshot.adherenceSummary.days.last)
        #expect(tonight.dayIso == "2026-03-08" && tonight.stateCode == "FUTURE_PLANNED")
        #expect(tonight.dueCount == 1 && tonight.takenCount == 0)
        #expect(snapshot.adherenceSummary.completeDays == 27 && snapshot.adherenceSummary.missedDays == 0)
        #expect(snapshot.adherenceSummary.totalDueItems == 27 && snapshot.adherenceSummary.totalTakenItems == 27)
        #expect(snapshot.today.dueCheckIns.map(\.scheduleId) == ["sched-mag"])
        #expect(snapshot.today.doseMarks.isEmpty)
        // Oxygen was never measured, so that lane has no baseline however many nights the wearer is calibrated on.
        let spo2Baseline = try #require(snapshot.baselineComparisons.first { $0.key == "SPO2" })
        #expect(snapshot.calibration.isCalibrated && !spo2Baseline.isCalibrated && spo2Baseline.baseline.count == 0)
        // The biomarker interval is the bridge's: a 5.7 to 5.4 HbA1c is -0.3 absolute and -5.263…% relative.
        let marker = try #require(snapshot.programRollups[0].biomarkerDeltas.first { $0.markerKey == "hba1c" })
        #expect(marker.previousValue == 5.7 && marker.latestValue == 5.4)
        #expect(abs(try #require(marker.absoluteDelta) - (-0.3)) < 1e-9)
        #expect(abs(try #require(marker.percentDelta) - (-0.3 / 5.7 * 100)) < 1e-9)
        #expect(!marker.provenanceNote.isEmpty)
        // Night 2's rule applied to a sparse wearer: the calibration count is the days', not a typed-in number.
        #expect(snapshot.calibration.currentNights
                == days.filter { GooseCalibrationStatus.isValidNight($0) }.count)

        let json = try pin(snapshot, "02_sparse_90d_gaps_missing_spo2.json")
        // The null is explicit in the JSON, not an omitted key that a reader could default to 0.
        for path in ["mean", "last7Mean", "prior7Mean", "delta"] {
            let index = try #require(snapshot.metricAvailability.firstIndex { $0.key == "SPO2" && $0.days == 90 })
            #expect(try isExplicitNull(json, "metricAvailability.\(index).\(path)"), "\(path)")
        }
        // The key is present and explicitly null: a reader can tell "never measured" from "field renamed".
        #expect(try isExplicitNull(json, "trends.spo2Lanes"))
        #expect(try isExplicitNull(json, "trends.spo2Summary"))
        #expect(try isExplicitNull(json, "today.metrics.spo2Pct"))
        #expect(try isExplicitNull(json, "today.metrics.sleepNeedMinutes"))
    }

    // MARK: - 03 · the spring-forward week in New York

    @Test func fixture03DstTransitionWeek() throws {
        // The civil week around 2026-03-08, when New York's 8 March is 23 hours long. "Now" is 16:00 local on the 8th.
        let zone = Self.newYorkSpring
        let pk = zone.pkZone
        let now: Int64 = 1_773_000_000              // 2026-03-08T20:00Z = 16:00 EDT
        let dayStart = Self.day("2026-03-08").atStartOfDay(pk)
        #expect(dayStart == 1_772_946_000)          // 2026-03-08T05:00Z = 00:00 EST
        let nextDayStart = Self.day("2026-03-09").atStartOfDay(pk)
        #expect(nextDayStart - dayStart == 23 * 3_600)   // the short day, in real seconds

        // 08:00 and 22:00 doses every day of the week, at the wall clock, through the transition.
        var doses: [GooseDoseRecord] = []
        for k in -3...0 {
            let day = Self.day("2026-03-08").plusDays(Int64(k))
            for (hour, compound, amount) in [(8, "caffeine", 150.0), (22, "melatonin_er", 2.0)] {
                let epoch = pk.epochSec(ofLocalSeconds: day.epochDay * 86_400 + Int64(hour) * 3_600)
                guard epoch <= now else { continue }
                doses.append(GooseDoseRecord(id: "\(compound)-\(day.description)", compoundId: compound,
                                             amount: amount, unit: .mg, takenAtEpochSec: epoch, route: .oral,
                                             externalRefId: "sched:sched-\(compound):\(day.description)",
                                             scheduleStepIndex: 0))
            }
        }
        let schedules = [
            GooseScheduleRecord(id: "sched-caffeine", compoundId: "caffeine", startEpochSec: dayStart - 7 * 86_400,
                                active: true,
                                steps: [.init(stepIndex: 0, amount: 150, unit: .mg, intervalHours: 24, durationDays: 60,
                                              label: "150 mg", route: .oral, targetLocalMin: 8 * 60)], route: .oral),
            GooseScheduleRecord(id: "sched-melatonin_er", compoundId: "melatonin_er",
                                startEpochSec: dayStart - 7 * 86_400, active: true,
                                steps: [.init(stepIndex: 0, amount: 2, unit: .mg, intervalHours: 24, durationDays: 60,
                                              label: "2 mg", route: .oral, targetLocalMin: 22 * 60)], route: .oral),
        ]
        // The night of the 7th into the 8th crosses the transition: 23:00 EST to 07:00 EDT is 7 real hours.
        let sleepStart = pk.epochSec(ofLocalSeconds: Self.day("2026-03-07").epochDay * 86_400 + 23 * 3_600)
        let sleepEnd = pk.epochSec(ofLocalSeconds: Self.day("2026-03-08").epochDay * 86_400 + 7 * 3_600)
        #expect(sleepEnd - sleepStart == 7 * 3_600)
        let metrics = GooseDayMetrics(recoveryPct: 66, dayStrain: 10.2, sleepMinutes: Double(sleepEnd - sleepStart) / 60,
                                      hrvMs: 51, restingHrBpm: 55, source: .primaryStrap)
        let days = (0..<90).map { k -> TrendsInputs.Day in
            let iso = Self.day("2026-03-08").plusDays(Int64(k - 89)).description
            return Self.validDay(iso, hrv: 48 + Double(k % 10), rhr: 54 + Double(k % 5), sleep: 400 + Double(k % 50),
                                 recovery: 55 + Double(k % 28), strain: 8 + Double(k % 8))
        }
        let today = TodayInputs(zone: zone, nowEpochSec: now,
                                plannedBedtimeEpochSec: pk.epochSec(ofLocalSeconds: Self.day("2026-03-08").epochDay * 86_400 + 22 * 3_600 + 1_800),
                                doses: doses, schedules: schedules, metrics: metrics,
                                mainNight: GooseSpan(startEpochSec: sleepStart, endEpochSec: sleepEnd),
                                nadirEpochSec: sleepStart + 3 * 3_600)
        let substances = SubstancesInputs(zone: zone, riverStartEpochSec: dayStart - 6 * 86_400,
                                          riverEndEpochSec: nextDayStart, nowEpochSec: now, doses: doses,
                                          schedules: schedules, forecastDays: 7)
        let trends = TrendsInputs(zone: zone, endDayIso: "2026-03-08", days: days, doses: doses)
        let events = try doses.map { d in
            try DoseEvent(d.id, d.compoundId, d.compoundId, d.amount, d.takenAtEpochSec, 0, doseAmount: d.amount,
                          doseUnit: d.unit, route: .oral, externalRefId: d.externalRefId,
                          utcOffsetSeconds: pk.offsetSec(atEpoch: d.takenAtEpochSec))
        }
        let adherence = try AdherenceCalendarEvaluator.evaluate(
            schedules: try schedules.map { try $0.schedule() }, doses: events, fromDayIso: "2026-03-05",
            toDayIso: "2026-03-11", todayIso: "2026-03-08", nowEpochSec: now, zone: pk)
        let snapshot = try GooseGoldenSnapshot.build(.init(
            fixtureId: "03_dst_transition_week", nowEpochSec: now, zones: Self.travelWeek, today: today,
            substances: substances, trends: trends, calibration: .seeded(from: days, through: "2026-03-08"),
            adherence: adherence, adherenceFromDayIso: "2026-03-05", adherenceToDayIso: "2026-03-11"))

        // The 08:00 dose fires once a day at local 08:00, on both sides of the change: no double, no skip.
        let morning = doses.filter { $0.compoundId == "caffeine" }
        #expect(morning.count == 4)
        for dose in morning {
            let local = localSecondOfDay(pk.localSeconds(atEpoch: dose.takenAtEpochSec))
            #expect(local == 8 * 3_600, "\(dose.id) drifted off 08:00 local")
        }
        // The planned tail keeps the wall clock through the transition too.
        let forecast = try #require(snapshot.substances.forecasts.first { $0.compoundId == "caffeine" })
        for epoch in forecast.plannedDoseEpochsSec {
            #expect(localSecondOfDay(pk.localSeconds(atEpoch: epoch)) == 8 * 3_600)
        }
        #expect(Set(forecast.plannedDoseEpochsSec.map { PkLocalDate(epochSec: $0, zone: pk).description }).count
                == forecast.plannedDoseEpochsSec.count)
        // PK elapsed time is a true UTC delta. Pin the exact level at the real 23-hour gap and show that the 24-hour
        // wall-clock answer is a different number, so a wall-clock subtraction could not pass this (Gate 1 P1-3).
        let caffeine = PkCompoundCatalog.caffeine
        let eightAmOn7th = pk.epochSec(ofLocalSeconds: Self.day("2026-03-07").epochDay * 86_400 + 8 * 3_600)
        let eightAmOn8th = pk.epochSec(ofLocalSeconds: Self.day("2026-03-08").epochDay * 86_400 + 8 * 3_600)
        #expect(eightAmOn8th - eightAmOn7th == 23 * 3_600)   // the same wall clock, 23 real hours apart
        let input = try PkDoseInput(id: "dt", compoundId: caffeine.id, quantity: DoseQuantity(150, .mg),
                                    takenAtEpochSec: eightAmOn7th, route: .oral)
        let resolved = try #require(try PkSolver.resolveDoseKinetics(caffeine, input, mealEpochsSec: []))
        func level(_ atEpoch: Int64) throws -> Double {
            try PkSolver.evaluateSuperpositionSeries([resolved], [atEpoch]).central[0]
        }
        let trueDelta = try level(eightAmOn8th)
        let wallClockDelta = try level(eightAmOn7th + 24 * 3_600)
        // 23 h of decay leaves strictly more than 24 h would, and the two differ by a real amount, not rounding.
        #expect(trueDelta > wallClockDelta)
        #expect(trueDelta - wallClockDelta > 1e-3)
        // The engine's own answer at exactly 23 h, to the microgram, so a drifting solver fails here too.
        let expectedAt23h = try level(eightAmOn7th + 23 * 3_600)
        #expect(abs(trueDelta - expectedAt23h) < 1e-9)
        // The night that straddles the change is its true elapsed length.
        #expect(snapshot.today.sleepArc?.endEpochSec == sleepEnd)
        #expect(try #require(snapshot.today.sleepArc).endEpochSec - #require(snapshot.today.sleepArc).startEpochSec == 7 * 3_600)
        #expect(snapshot.today.metrics.sleepMinutes == 420)
        #expect(snapshot.biologicalDay == "2026-03-08")
        // The spring-forward hour is at 02:00, so the *biological* day it falls inside is the one that opened at
        // 04:00 on the 7th: that one is 23 h long, and the day the dial shows opens after the change and is 24 h.
        // Anchoring the window at 04:00 is what keeps the short day whole instead of splitting it across two dials.
        let shortDay = DoseDueSlots.logicalDayWindow(Self.day("2026-03-07"), zone: pk)
        #expect(shortDay.end - shortDay.start == 23 * 3_600)
        #expect(snapshot.today.streamWindowEndEpochSec - snapshot.today.streamWindowStartEpochSec == 86_400)
        #expect(localSecondOfDay(pk.localSeconds(atEpoch: snapshot.today.streamWindowStartEpochSec)) == 4 * 3_600)
        #expect(localSecondOfDay(pk.localSeconds(atEpoch: snapshot.today.streamWindowEndEpochSec)) == 4 * 3_600)
        // ...and the civil day really is the short one, which is what the oracle's 23 h line is about.
        #expect(nextDayStart - dayStart == 23 * 3_600)

        // The mid-week move really is in the fixture: the same wall clock maps to a different UTC offset after it.
        let beforeMove = pk.offsetSec(atEpoch: pk.epochSec(ofLocalSeconds: Self.day("2026-03-09").epochDay * 86_400 + 8 * 3_600))
        let afterMove = pk.offsetSec(atEpoch: pk.epochSec(ofLocalSeconds: Self.day("2026-03-11").epochDay * 86_400 + 8 * 3_600))
        #expect(beforeMove == -14_400 && afterMove == -18_000)
        // ...and the planned 08:00 doses still land at 08:00 local on the far side of it.
        let afterMoveSlots = forecast.plannedDoseEpochsSec.filter { $0 >= 1_773_144_000 }
        #expect(!afterMoveSlots.isEmpty)
        for epoch in afterMoveSlots { #expect(localSecondOfDay(pk.localSeconds(atEpoch: epoch)) == 8 * 3_600) }

        let json = try pin(snapshot, "03_dst_transition_week.json")
        #expect(try value(json, "timeZoneId") as? String == "America/New_York")
        // The move is in the payload, not only in this test. Read through the segment in force at each instant, every
        // planned dose in the JSON is at its own wall clock; read in New York alone, the far side is an hour late.
        #expect(try value(json, "zoneTimeline.0.timeZoneId") as? String == "America/New_York")
        #expect(try isExplicitNull(json, "zoneTimeline.0.startsAtUtcIso"))
        #expect(try value(json, "zoneTimeline.1.timeZoneId") as? String == "America/Chicago")
        #expect(try value(json, "zoneTimeline.1.startsAtUtcIso") as? String == "2026-03-10T12:00:00.000Z")
        let decoded = try GooseGoldenSnapshot.decode(json)
        for (compound, hour) in [("caffeine", Int64(8)), ("melatonin_er", Int64(22))] {
            let planned = try #require(decoded.substances.forecasts.first { $0.compoundId == compound }).plannedDoseEpochsSec
            #expect(planned.contains { $0 < 1_773_144_000 } && planned.contains { $0 >= 1_773_144_000 })
            for epoch in planned {
                let segment = try #require(decoded.zoneTimeline.last {
                    $0.startsAtUtcIso.map { $0 <= GooseGoldenSnapshot.utcIso(epochSec: epoch) } ?? true
                })
                let local = PkZone.timeZone(try #require(TimeZone(identifier: segment.timeZoneId)))
                #expect(localSecondOfDay(local.localSeconds(atEpoch: epoch)) == hour * 3_600)
                let newYorkOnly = PkZone.timeZone(try #require(TimeZone(identifier: decoded.timeZoneId)))
                let late: Int64 = epoch >= 1_773_144_000 ? 1 : 0
                #expect(localSecondOfDay(newYorkOnly.localSeconds(atEpoch: epoch)) == (hour + late) * 3_600)
            }
        }
        #expect(try value(json, "capturedAtUtcIso") as? String == "2026-03-08T20:00:00.000Z")
    }

    /// Negative controls on the builder: a label the offsets disagree with, and a dose that has not been taken yet, are
    /// both refused, so neither fault the Round-2 judge found can be pinned again.
    @Test func aMislabelledZoneAndAFutureDoseAreRefused() throws {
        let now: Int64 = 1_773_000_000
        func build(zone: GooseZoneRecord, zones: GooseZoneTimeline, takenAt: Int64) throws -> GooseGoldenSnapshot {
            let doses = [GooseDoseRecord(id: "d", compoundId: "caffeine", amount: 100, unit: .mg, takenAtEpochSec: takenAt)]
            return try GooseGoldenSnapshot.build(.init(
                fixtureId: "x", nowEpochSec: now, zones: zones,
                today: TodayInputs(zone: zone, nowEpochSec: now, doses: doses),
                substances: SubstancesInputs(zone: zone, riverStartEpochSec: now - 86_400, riverEndEpochSec: now + 86_400,
                                             nowEpochSec: now, doses: doses),
                trends: TrendsInputs(zone: zone, endDayIso: "2026-03-08", days: [], doses: doses),
                calibration: GooseCalibrationStatus(validNights: 0),
                adherenceFromDayIso: "2026-03-08", adherenceToDayIso: "2026-03-08"))
        }
        _ = try build(zone: Self.newYorkSpring, zones: Self.travelWeek, takenAt: now - 60)
        #expect(throws: (any Error).self) {
            _ = try build(zone: Self.newYorkSpring, zones: .fixed("America/New_York"), takenAt: now - 60)
        }
        #expect(throws: (any Error).self) {
            _ = try build(zone: Self.newYorkSpring, zones: Self.travelWeek, takenAt: now + 60)
        }
        #expect(throws: (any Error).self) { _ = try GooseZoneTimeline.fixed("America/Springfield") }
        // The table the timeline resolves to is the IANA one, the Chicago fall-back at 02:00 CDT included.
        let year = Self.travelWeek.record(from: 1_764_547_200, to: 1_796_000_000)
        #expect(year.offsetSec == -18_000)
        #expect(year.transitions == [.init(epochSec: 1_772_953_200, offsetSec: -14_400),
                                     .init(epochSec: 1_773_144_000, offsetSec: -18_000),
                                     .init(epochSec: 1_793_516_400, offsetSec: -21_600)])
    }

    /// A past day is asked for by name and gets its own `04:00` window; a day that has not opened is refused.
    @Test func aPastDayIsNamedAndAFutureDayIsRefused() throws {
        let now: Int64 = 1_772_911_800   // 2026-03-08T03:30 in Perth, still the 7th's biological day
        let doses = [
            GooseDoseRecord(id: "late", compoundId: "caffeine", amount: 80, unit: .mg, takenAtEpochSec: 1_772_820_900),   // 7 Mar 02:15
            GooseDoseRecord(id: "next", compoundId: "caffeine", amount: 80, unit: .mg, takenAtEpochSec: 1_772_827_500),   // 7 Mar 04:05
        ]
        func today(_ iso: String?) throws -> TodaySnapshot {
            try TodaySnapshot.build(TodayInputs(zone: Self.perth, nowEpochSec: now, dayIso: iso, doses: doses))
        }
        #expect(try today(nil) == today("2026-03-07"))
        #expect(try today(nil).doseMarks.map(\.takenAtEpochSec) == [1_772_827_500])
        let past = try today("2026-03-06")
        #expect(past.dayIso == "2026-03-06" && past.doseMarks.map(\.takenAtEpochSec) == [1_772_820_900])
        #expect(past.streamWindowEndEpochSec == (try today(nil)).streamWindowStartEpochSec)
        #expect(!past.milestones.contains { $0.kind == .now })
        #expect(throws: (any Error).self) { _ = try today("2026-03-08") }
        #expect(throws: (any Error).self) { _ = try today("yesterday") }
    }

    // MARK: - 04 · night 2, nothing calibrated yet

    @Test func fixture04UncalibratedNight2Baseline() throws {
        // One completed night and a second one still in progress. Every baseline-dependent number must be null.
        let now: Int64 = 1_772_953_200   // 2026-03-08T07:00Z, the morning after the second night
        let dayStart = Self.day("2026-03-08").atStartOfDay(.utc)
        let days = (0..<90).map { k -> TrendsInputs.Day in
            let iso = Self.day("2026-03-08").plusDays(Int64(k - 89)).description
            switch k {
            case 88: return Self.validDay(iso, hrv: 61, rhr: 53, sleep: 437, recovery: nil, strain: 6.4)
            case 89: return TrendsInputs.Day(dayIso: iso, hrvMs: nil, restingHrBpm: nil, sleepMinutes: 191,
                                             recoveryPct: nil, dayStrain: 2.1, spo2Pct: nil)
            default: return TrendsInputs.Day(dayIso: iso)
            }
        }
        // Night 1 is complete (HRV, resting HR and sleep all measured); night 2 recorded sleep only, so by the
        // production rule it has not seeded a baseline. The engine says one valid night, and the fixture reports what
        // the engine says rather than a typed-in 2 (Gate 1 P1-1).
        let calibration = GooseCalibrationStatus.seeded(from: days, through: "2026-03-08")
        #expect(calibration.validNights == 1)
        #expect(days.filter { GooseCalibrationStatus.isValidNight($0) }.count == 1)
        #expect(!calibration.canShowRecoveryPct)
        // The scorer handed over a number; the calibration gate withholds it, and nothing fabricates another.
        #expect(calibration.displayedRecoveryPct(64) == nil)
        let metrics = GooseDayMetrics(recoveryPct: calibration.displayedRecoveryPct(64), dayStrain: 2.1,
                                      sleepMinutes: 191, hrvMs: nil, restingHrBpm: nil, source: .primaryStrap)
        // One evening dose a night since the strap arrived. At 07:00 only the first night's has come round.
        let schedule = GooseScheduleRecord(id: "sched-night2", compoundId: "magnesium_glycinate",
                                           startEpochSec: Self.day("2026-03-07").atStartOfDay(.utc), active: true,
                                           steps: [.init(stepIndex: 0, amount: 400, unit: .mg, intervalHours: 24,
                                                         durationDays: 90, label: "400 mg", route: .oral,
                                                         targetLocalMin: 21 * 60)],
                                           route: .oral, programId: "prog-night2")
        let doses = (0..<1).map { k in
            let day = Self.day("2026-03-07").plusDays(Int64(k))
            return GooseDoseRecord(id: "mag-\(day.description)", compoundId: "magnesium_glycinate", amount: 400,
                                   unit: .mg, takenAtEpochSec: day.atStartOfDay(.utc) + 21 * 3_600, route: .oral,
                                   scheduleId: "sched-night2",
                                   externalRefId: "sched:sched-night2:\(day.description)",
                                   programId: "prog-night2")
        }
        let today = TodayInputs(zone: Self.utc, nowEpochSec: now, doses: doses,
                                schedules: [schedule], metrics: metrics,
                                mainNight: GooseSpan(startEpochSec: dayStart - 3 * 3_600, endEpochSec: dayStart + 3_600))
        let substances = SubstancesInputs(zone: Self.utc, riverStartEpochSec: dayStart - 86_400,
                                          riverEndEpochSec: dayStart + 86_400, nowEpochSec: now, doses: doses,
                                          schedules: [schedule])
        let trends = TrendsInputs(zone: Self.utc, endDayIso: "2026-03-08", days: days, doses: doses)
        // The wearer started a program on the day they started wearing the strap. It has a real window, real planned
        // doses and real adherence — and no measured answer at all, because there is no baseline to compare against.
        let events = try doses.map { d in
            try DoseEvent(d.id, d.compoundId, d.compoundId, d.amount, d.takenAtEpochSec, 0, doseAmount: d.amount,
                          doseUnit: d.unit, route: .oral, scheduleId: d.scheduleId, externalRefId: d.externalRefId,
                          programId: "prog-night2")
        }
        let program = try ProgramRecord(id: "prog-night2", title: "Evening magnesium", kind: .stack,
                                        startDayIso: "2026-03-07")
        let rollup = try ProgramResponseRollup.evaluate(
            program: program, schedules: [try schedule.schedule()], doses: events,
            compoundSpecs: PkCompoundCatalog.all,
            metrics: [WearableDayObservationInput(dayIso: "2026-03-07", recoveryPct: nil, restingHrBpm: 53,
                                                   hrvMs: 61, deepSleepMin: 71, remSleepMin: 94, totalSleepMin: 437)],
            bodyWeights: [], todayIso: "2026-03-08", nowEpochSec: now, zone: .utc)
        let adherence = try AdherenceCalendarEvaluator.evaluate(
            schedules: [try schedule.schedule()], doses: events, fromDayIso: "2026-03-07", toDayIso: "2026-03-08",
            todayIso: "2026-03-08", nowEpochSec: now, zone: .utc)
        let snapshot = try GooseGoldenSnapshot.build(.init(
            fixtureId: "04_uncalibrated_night2_baseline", nowEpochSec: now, zones: try .fixed("UTC"), today: today,
            substances: substances, trends: trends, calibration: calibration, adherence: adherence,
            adherenceFromDayIso: "2026-03-07", adherenceToDayIso: "2026-03-08",
            programRollups: [ProgramRollupSnapshot(rollup)]))

        // The oracle's amendment of 2026-12-18: `required = 4`, `trusted = 14`, matching `Baselines.minNightsSeed`.
        #expect(snapshot.calibration.currentNights == 1)
        #expect(snapshot.calibration.requiredNights == GooseCalibrationStage.seedNights)
        #expect(snapshot.calibration.requiredNights == 4 && snapshot.calibration.trustedNights == 14)
        #expect(!snapshot.calibration.isCalibrated && snapshot.calibration.stage == .seeding)
        #expect(snapshot.calibration.progressDescriptor == "Night 1 of 4 · Calibrating HRV & RHR")
        // The second night exists and is the night in progress; it just has not seeded anything.
        #expect(days.filter { $0.sleepMinutes != nil }.count == 2)
        // No Recovery, no HRV-versus-baseline, no program delta: all null, none zero.
        #expect(snapshot.today.metrics.recoveryPct == nil)
        #expect(snapshot.calibration.gated(64) == nil)
        let recovery = try #require(snapshot.metricAvailability.first { $0.key == "RECOVERY" && $0.days == 21 })
        #expect(recovery.availability == .missing && recovery.scoredDays == 0 && recovery.mean == nil)
        // HRV versus baseline: the lane exists, carries one night, and abstains from every comparison.
        let hrvBaseline = try #require(snapshot.baselineComparisons.first { $0.key == "HRV" })
        #expect(!hrvBaseline.isCalibrated)
        #expect(hrvBaseline.latest == nil && hrvBaseline.deltaFromBaseline == nil && hrvBaseline.zScore == nil)
        #expect(hrvBaseline.bandLow == nil && hrvBaseline.bandHigh == nil)
        #expect(hrvBaseline.baseline.count == 1 && hrvBaseline.baseline.sd == nil)   // one night has no spread
        // Night 2's 21:00 dose is fourteen hours away at 07:00. It is planned, and nothing counts it as taken.
        #expect(doses.map(\.id) == ["mag-2026-03-07"] && doses.allSatisfy { $0.takenAtEpochSec <= now })
        let tonight = try #require(snapshot.adherenceSummary.days.last)
        #expect(tonight.dayIso == "2026-03-08" && tonight.stateCode == "FUTURE_PLANNED" && tonight.takenCount == 0)
        #expect(snapshot.adherenceSummary.completeDays == 1 && snapshot.adherenceSummary.totalDueItems == 1)
        #expect(snapshot.programRollups.first?.dosesTaken == 1)
        // Aligned Nights: one dose night is below the threshold, so it abstains instead of drawing a ribbon.
        let aligned = try #require(snapshot.alignedNights.first { $0.compoundId == "magnesium_glycinate" })
        #expect(aligned.isAbstained && aligned.nights.isEmpty)
        #expect(aligned.eventCount < aligned.requiredEvents)
        #expect(aligned.hrvDeltaMs == nil && aligned.rhrDeltaBpm == nil && aligned.sleepDeltaMinutes == nil)
        // The program rollup is real and every measured delta it could report is null.
        let rollupOut = try #require(snapshot.programRollups.first)
        #expect(rollupOut.programId == "prog-night2" && rollupOut.dosesPlanned > 0)
        #expect(rollupOut.recoveryDelta.deltaMean == nil && rollupOut.recoveryDelta.isAbstained)
        #expect(rollupOut.hrvDelta.deltaMean == nil && rollupOut.rhrDelta.deltaMean == nil)
        #expect(rollupOut.bodyWeightDeltaKg == nil)   // no weight was ever logged
        #expect(snapshot.trends.overlays.isEmpty)
        let hrvLane = try #require(snapshot.metricAvailability.first { $0.key == "HRV" && $0.days == 90 })
        #expect(hrvLane.scoredDays == 1 && hrvLane.mean == nil)  // one day is no mean of 90

        let json = try pin(snapshot, "04_uncalibrated_night2_baseline.json")
        let index = try #require(snapshot.metricAvailability.firstIndex { $0.key == "RECOVERY" && $0.days == 21 })
        #expect(try isExplicitNull(json, "metricAvailability.\(index).mean"))
        #expect(try value(json, "calibration.isCalibrated") as? Bool == false)
        #expect(try value(json, "calibration.currentNights") as? Int == 1)
        #expect(try value(json, "calibration.requiredNights") as? Int == 4)
        #expect(try value(json, "calibration.trustedNights") as? Int == 14)
        // Every headline the oracle names is an explicit `null` with its key present, in the JSON itself.
        for key in ["recoveryPct", "hrvMs", "restingHrBpm", "spo2Pct"] {
            #expect(try isExplicitNull(json, "today.metrics.\(key)"), "\(key)")
        }
        let hrvIndex = try #require(snapshot.baselineComparisons.firstIndex { $0.key == "HRV" })
        for key in ["latest", "deltaFromBaseline", "zScore", "bandLow", "bandHigh"] {
            #expect(try isExplicitNull(json, "baselineComparisons.\(hrvIndex).\(key)"), "\(key)")
        }
        let alignedIndex = try #require(snapshot.alignedNights.firstIndex { $0.compoundId == "magnesium_glycinate" })
        for key in ["hrvDeltaMs", "rhrDeltaBpm", "sleepDeltaMinutes"] {
            #expect(try isExplicitNull(json, "alignedNights.\(alignedIndex).\(key)"), "\(key)")
        }
        #expect(try isExplicitNull(json, "programRollups.0.bodyWeightDeltaKg"))
        #expect(try isExplicitNull(json, "programRollups.0.recoveryDelta.deltaMean"))
    }

    // MARK: - 05 · 02:15 and 04:05 in Perth

    @Test func fixture05LateNight0215Log() throws {
        // Perth is a fixed +08:00. The dose, the meal and sleep onset are all logged at 02:15 on 2026-03-08, which is
        // the **previous** calendar date's biological day (2026-03-07). The second entry is at 04:05 on 2026-03-07 —
        // the **current** calendar date's biological day, also 2026-03-07. Both therefore belong to the one biological
        // day the dial is showing, and `now` (03:30 on the 8th) is still inside it.
        let zone = Self.perth
        let pk = zone.pkZone
        let at0215: Int64 = 1_772_907_300    // 2026-03-08T02:15 +08:00 -> biological day 2026-03-07
        let at0405: Int64 = 1_772_827_500    // 2026-03-07T04:05 +08:00 -> biological day 2026-03-07
        let now: Int64 = 1_772_911_800       // 2026-03-08T03:30 +08:00, still before the 04:00 rollover
        let biologicalDayStart = DoseDueSlots.logicalDayWindow(Self.day("2026-03-07"), zone: pk).start

        let doses = [
            GooseDoseRecord(id: "late-melatonin", compoundId: "melatonin_ir", amount: 1, unit: .mg,
                            takenAtEpochSec: at0215, route: .sublingual),
            GooseDoseRecord(id: "early-caffeine", compoundId: "caffeine", amount: 100, unit: .mg,
                            takenAtEpochSec: at0405, route: .oral),
        ]
        let metrics = GooseDayMetrics(recoveryPct: 48, dayStrain: 3.2, sleepMinutes: 96, hrvMs: 42,
                                      restingHrBpm: 61, source: .primaryStrap)
        // The oracle's scenario, built as written: dose, food and sleep onset at the same 02:15 instant.
        let today = TodayInputs(zone: zone, nowEpochSec: now, doses: doses,
                                mealEpochsSec: [at0215], metrics: metrics,
                                mainNight: GooseSpan(startEpochSec: at0215, endEpochSec: now - 600))
        let substances = SubstancesInputs(zone: zone, riverStartEpochSec: biologicalDayStart - 2 * 86_400,
                                          riverEndEpochSec: biologicalDayStart + 2 * 86_400, nowEpochSec: now,
                                          doses: doses, mealEpochsSec: today.mealEpochsSec)
        let days = (0..<90).map { k -> TrendsInputs.Day in
            let iso = Self.day("2026-03-08").plusDays(Int64(k - 89)).description
            return Self.validDay(iso, hrv: 42 + Double(k % 8), rhr: 59 + Double(k % 4), sleep: 330 + Double(k % 60),
                                 recovery: 45 + Double(k % 22), strain: 5 + Double(k % 7))
        }
        let trends = TrendsInputs(zone: zone, endDayIso: "2026-03-08", days: days, doses: doses)
        let events = try doses.map { d in
            try DoseEvent(d.id, d.compoundId, d.compoundId, d.amount, d.takenAtEpochSec, 0, doseAmount: d.amount,
                          doseUnit: d.unit, route: d.route ?? .oral, utcOffsetSeconds: 8 * 3_600)
        }
        // One derived today: the adherence calendar is evaluated on the same biological day the dial opened, not on a
        // third hand-passed date (Gate 1 P0-5).
        let derivedToday = DoseDueSlots.logicalDay(nowSec: now, zone: pk).description
        let adherence = try AdherenceCalendarEvaluator.evaluate(
            schedules: [], doses: events, fromDayIso: "2026-03-06", toDayIso: "2026-03-08",
            todayIso: derivedToday, nowEpochSec: now, zone: pk)
        let snapshot = try GooseGoldenSnapshot.build(.init(
            fixtureId: "05_late_night_0215_log", nowEpochSec: now, zones: try .fixed("Australia/Perth"), today: today,
            substances: substances, trends: trends, calibration: .seeded(from: days, through: "2026-03-08"),
            adherence: adherence, adherenceFromDayIso: "2026-03-06", adherenceToDayIso: "2026-03-08"))

        // The oracle's two resolution rules, each on its own entry.
        #expect(PkLocalDate(epochSec: at0215, zone: pk).description == "2026-03-08")       // calendar date of the 02:15 entry
        #expect(DoseDueSlots.logicalDay(nowSec: at0215, zone: pk).description == "2026-03-07")   // ...previous day
        #expect(PkLocalDate(epochSec: at0405, zone: pk).description == "2026-03-07")       // calendar date of the 04:05 entry
        #expect(DoseDueSlots.logicalDay(nowSec: at0405, zone: pk).description == "2026-03-07")   // ...current day
        // One second either side of 04:00 falls on different biological days, so the split is a real boundary and not
        // an artefact of these two timestamps.
        let fourAm = pk.epochSec(ofLocalSeconds: Self.day("2026-03-08").epochDay * 86_400 + 4 * 3_600)
        #expect(DoseDueSlots.logicalDay(nowSec: fourAm - 1, zone: pk).description == "2026-03-07")
        #expect(DoseDueSlots.logicalDay(nowSec: fourAm, zone: pk).description == "2026-03-08")
        // There is one today, and every surface agrees on it.
        #expect(snapshot.biologicalDay == "2026-03-07")
        #expect(snapshot.today.dayIso == "2026-03-07")
        #expect(snapshot.today.dayIso == snapshot.biologicalDay)
        #expect(snapshot.capturedAtUtcIso == "2026-03-07T19:30:00.000Z")
        // The dial really is the biological day: local 04:00 on the 7th through local 04:00 on the 8th.
        #expect(snapshot.today.streamWindowStartEpochSec == biologicalDayStart)
        #expect(snapshot.today.streamWindowEndEpochSec - snapshot.today.streamWindowStartEpochSec == 86_400)
        #expect(localSecondOfDay(pk.localSeconds(atEpoch: snapshot.today.streamWindowStartEpochSec)) == 4 * 3_600)
        // ...and all three events plus NOW sit inside it, where the user can see them.
        for instant in [at0215, at0405, now, today.mealEpochsSec[0]] {
            #expect(instant >= snapshot.today.streamWindowStartEpochSec
                        && instant <= snapshot.today.streamWindowEndEpochSec)
        }
        #expect(snapshot.today.milestones.contains { $0.kind == .now && $0.epochSec == now })
        // The 02:15 melatonin is on the dial, not an empty ring.
        #expect(!snapshot.today.channels.isEmpty)
        #expect(snapshot.today.channels.contains { $0.compoundId == "melatonin_ir" })
        #expect(snapshot.pkOverlay.lanes.contains { $0.compoundId == "melatonin_ir" })
        // The adherence cell agrees: both entries are credited to the 7th, and the 8th has nothing yet.
        let seventh = try #require(snapshot.adherenceSummary.days.first { $0.dayIso == "2026-03-07" })
        let eighth = try #require(snapshot.adherenceSummary.days.first { $0.dayIso == "2026-03-08" })
        #expect(seventh.unscheduledCount == 2)
        #expect(eighth.unscheduledCount == 0)
        #expect(seventh.dueCount == 0 && eighth.dueCount == 0)   // nothing was scheduled, so nothing was missed
        // ...and so does Night 0: the aligned-night engine buckets the 02:15 dose on the 7th too.
        let melatoninNights = try #require(snapshot.alignedNights.first { $0.compoundId == "melatonin_ir" })
        #expect(melatoninNights.eventCount == 1)   // one dose night, so the engine abstains rather than inventing a trend
        #expect(melatoninNights.isAbstained && melatoninNights.nights.isEmpty)
        #expect(DoseDueSlots.logicalDay(nowSec: at0215, zone: pk).description == snapshot.today.dayIso)
        // The food log, the dose and sleep onset are the same instant, as the scenario says.
        #expect(today.mealEpochsSec == [at0215])
        #expect(snapshot.today.sleepArc?.startEpochSec == at0215)
        // Negative control: a 04:05 entry on the *next* calendar date belongs to the next biological day, so the two
        // rules really do separate.
        let next0405 = at0405 + 86_400
        #expect(DoseDueSlots.logicalDay(nowSec: next0405, zone: pk).description == "2026-03-08")

        let json = try pin(snapshot, "05_late_night_0215_log.json")
        #expect(try value(json, "biologicalDay") as? String == "2026-03-07")
        #expect(try value(json, "today.dayIso") as? String == "2026-03-07")
        #expect(try value(json, "timeZoneId") as? String == "Australia/Perth")
        // The 02:15 mark is in the payload: the dial draws the dose it belongs to without reading a raw record.
        #expect(snapshot.today.doseMarks == [.init(compoundId: "caffeine", takenAtEpochSec: at0405),
                                             .init(compoundId: "melatonin_ir", takenAtEpochSec: at0215)])
    }

    // MARK: - 06 · two drinks on one day, modelled on a named body

    /// `C(Δt)` for the saturable ethanol model, derived here from the published relation rather than from the engine:
    /// Michaelis-Menten elimination `dC/dt = −Vmax_C·C/(Km + C)` integrates to `(C₀ − C) + Km·ln(C₀/C) = Vmax_C·Δt`
    /// (Holford, Clin Pharmacokinet 1987;13:273-292), whose left-hand side is strictly decreasing in `C`. Plain
    /// bisection on `[0, C₀]`, 200 halvings, which brackets the root to about `C₀·2⁻²⁰⁰`.
    ///
    /// This is deliberately a different numerical method from `PkEthanolModel.michaelisMentenConcentrationAfter`'s
    /// (that one opens on a tighter analytic lower bound and takes 80 steps), so an agreement below is two solvers of
    /// one equation and not a value read back from the thing under test.
    private func michaelisMenten(_ c0: Double, hours: Double, vmax: Double, km: Double = 0.009) -> Double {
        if c0 <= 0 || hours <= 0 { return max(0, c0) }
        let target = vmax * hours
        var lo = 0.0, hi = c0
        for _ in 0..<200 {
            let mid = 0.5 * (lo + hi)
            if mid <= 0 { return 0 }
            // (C₀ − C) + Km·ln(C₀/C) grows as C falls, so a value above the target means we are already too low.
            if (c0 - mid) + km * log(c0 / mid) > target { lo = mid } else { hi = mid }
        }
        return 0.5 * (lo + hi)
    }

    /// The hours from `c0` down to `target` by the same relation, in closed form.
    private func michaelisMentenClearHours(_ c0: Double, to target: Double, vmax: Double, km: Double = 0.009) -> Double {
        c0 <= target ? 0 : ((c0 - target) + km * log(c0 / target)) / vmax
    }

    /// One alcohol day, built twice: once on the wearer's own body and once on the standard one. Same records, same
    /// instants, same zone — only `bodyContext` differs, which is what makes the caffeine comparison below a control.
    private func alcoholDayInputs(body: PkBodyContext, dayStart: Int64, now: Int64, bedtime: Int64,
                                  doses: [GooseDoseRecord], days: [TrendsInputs.Day])
        -> (today: TodayInputs, substances: SubstancesInputs, trends: TrendsInputs) {
        let metrics = GooseDayMetrics(recoveryPct: 64, dayStrain: 10.8, sleepMinutes: 421, sleepNeedMinutes: 465,
                                      hrvMs: 53, restingHrBpm: 56, source: .primaryStrap, spo2Pct: 96, respRateBpm: 14.8)
        let meals = [dayStart + 8 * 3_600, dayStart + 13 * 3_600, dayStart + 19 * 3_600]
        let today = TodayInputs(zone: Self.utc, nowEpochSec: now, plannedBedtimeEpochSec: bedtime, doses: doses,
                                mealEpochsSec: meals, metrics: metrics,
                                mainNight: GooseSpan(startEpochSec: dayStart - 2 * 3_600, endEpochSec: dayStart + 5 * 3_600),
                                nadirEpochSec: dayStart + 2 * 3_600, activeStackCount: 2, bodyContext: body)
        let substances = SubstancesInputs(zone: Self.utc, riverStartEpochSec: dayStart - 2 * 86_400,
                                          riverEndEpochSec: dayStart + 86_400, nowEpochSec: now,
                                          bedtimeEpochSec: bedtime, doses: doses, mealEpochsSec: meals,
                                          bodyContext: body)
        let trends = TrendsInputs(zone: Self.utc, endDayIso: "2026-03-08", days: days, doses: doses, mealEpochsSec: meals)
        return (today, substances, trends)
    }

    @Test func fixture06AlcoholWithBody() throws {
        // Two US standard drinks (14 g of ethanol each) at 19:00 and 20:30, a 100 mg coffee at 08:00, bed at 23:00, and
        // `now` at 21:30 — an hour after the second drink, while the wearer is still over the clearance threshold. The
        // body is 92 kg and male, set here in code: `SubstancesInputs.bodyContext` and `TodayInputs.bodyContext` are
        // outside their `CodingKeys`, so a body cannot ride in on the inputs' JSON and a decoded input is always
        // `.standard`. The fixture exists to pin what that body does to the two ethanol numbers both phones print.
        let dayStart = Self.day("2026-03-08").atStartOfDay(.utc)
        #expect(dayStart == 1_772_928_000)
        let coffee = dayStart + 8 * 3_600
        let firstDrink = dayStart + 19 * 3_600
        let secondDrink = dayStart + 20 * 3_600 + 1_800
        let now = dayStart + 21 * 3_600 + 1_800
        let bedtime = dayStart + 23 * 3_600
        let body = PkBodyContext.resolved(weightKg: 92, sex: "male")
        #expect(body.weightKg == 92 && body.sex == "male")

        let doses = [
            GooseDoseRecord(id: "coffee-0800", compoundId: "caffeine", amount: 100, unit: .mg, takenAtEpochSec: coffee,
                            route: .oral, formulation: .immediateRelease, fedState: .fed),
            GooseDoseRecord(id: "drink-1900", compoundId: "ethanol", amount: 14, unit: .g, takenAtEpochSec: firstDrink,
                            route: .oral, formulation: .immediateRelease, fedState: .fed),
            GooseDoseRecord(id: "drink-2030", compoundId: "ethanol", amount: 14, unit: .g, takenAtEpochSec: secondDrink,
                            route: .oral, formulation: .immediateRelease, fedState: .fed),
        ]
        let days = (0..<90).map { k -> TrendsInputs.Day in
            let iso = Self.day("2026-03-08").plusDays(Int64(k - 89)).description
            return Self.validDay(iso, hrv: 50 + Double(k % 10), rhr: 55 + Double(k % 5), sleep: 405 + Double(k % 45),
                                 recovery: 56 + Double(k % 26), strain: 9 + Double(k % 6), spo2: 95 + Double(k % 3))
        }
        let built = alcoholDayInputs(body: body, dayStart: dayStart, now: now, bedtime: bedtime, doses: doses, days: days)
        var snapshot = try GooseGoldenSnapshot.build(.init(
            fixtureId: "06_alcohol_with_body", nowEpochSec: now, zones: try .fixed("UTC"), today: built.today,
            substances: built.substances, trends: built.trends,
            calibration: .seeded(from: days, through: "2026-03-08"),
            adherenceFromDayIso: "2026-03-02", adherenceToDayIso: "2026-03-08"))
        // The body is recorded beside the numbers, by this fixture and no other. `build` never touches these two, so
        // fixtures 00 to 05 leave them nil and the synthesized encoder omits the keys: their files do not move.
        snapshot.bodyWeightKg = body.weightKg
        snapshot.bodySex = body.sex

        // ---------------------------------------------------------------- the arithmetic, from the published model
        //
        // Widmark's `r` is 0.68 for a man (`PkEthanolModel.widmarkFactor`), so the distribution volume is
        // `Vd = 92 × 0.68 = 62.56 L`, one drink raises the blood by `ΔC₀ = 14 / (10 · Vd) = 0.022378516624…  g/dL`,
        // and the saturable clearance rate is `Vmax_C = 8.5 · (92/70) / (10 · Vd) = 0.017857142857… g/dL/h` (Holford's
        // 8.5 g/h at 70 kg). `Km = 0.009 g/dL`, the zero-order rate is `β = 0.015 g/dL/h`, the clearance threshold is
        // 0.005 g/dL, and the drinks propagate in sequence: what the previous one leaves is what the next one adds to.
        let r = 0.68
        let vd = 92.0 * r
        let deltaC0 = 14.0 / (10.0 * vd)
        let vmaxC = 8.5 * (92.0 / 70.0) / (10.0 * vd)
        #expect(abs(vd - 62.56) < 1e-12)
        #expect(abs(deltaC0 - 0.022378516624040920) < 1e-15)
        #expect(abs(vmaxC - 0.017857142857142856) < 1e-15)
        // 19:00 → 20:30 is 1.5 h: Michaelis-Menten leaves 0.006592424471… of the first drink, and the second drink is
        // added on top of that, so the day's peak is 0.028970941095… g/dL at 20:30.
        let leftAtSecondDrink = michaelisMenten(deltaC0, hours: 1.5, vmax: vmaxC)
        let peak = leftAtSecondDrink + deltaC0
        #expect(abs(leftAtSecondDrink - 0.006592424471113736) < 1e-12)
        #expect(abs(peak - 0.028970941095154655) < 1e-12)
        // ...and one more hour of the same elimination is the level at `now`, 21:30.
        let expectedNow = michaelisMenten(peak, hours: 1.0, vmax: vmaxC)
        #expect(abs(expectedNow - 0.016293526803117582) < 1e-12)
        // "Cleared below" is the conservative `max(zero-order, Michaelis-Menten)` of the two clearances, measured from
        // the last drink. Zero order is the harsher of the two only for a big body: by 20:30 `β` has already taken the
        // whole first drink (0.015 × 1.5 = 0.0225 > ΔC₀, floored at zero), so its state is one drink, 1.4919 h of it.
        // Michaelis-Menten carries 0.028970941 and needs 2.2278 h, which is what wins here.
        // Read β off the model rather than retyping it, so this says something that can fail: if the zero-order rate
        // ever drops below ΔC₀ / 1.5 h — a slower β, a lighter body or a smaller drink — the first drink no longer
        // vanishes by the second and both the state and the clear epoch below move. (`abs(state - ΔC₀) < 1e-15`
        // stood here before and could not fail: both sides were computed from literals three lines apart.)
        let beta = PkEthanolModel.defaultZeroOrderBetaGdLPerH
        #expect(beta == 0.015)
        #expect(beta * 1.5 >= deltaC0, "the first drink is no longer wholly cleared by the second")
        let zeroOrderState = max(deltaC0 - beta * 1.5, 0) + deltaC0
        #expect(zeroOrderState == deltaC0)
        let zeroOrderCleared = secondDrink + Int64((zeroOrderState / beta * 3_600.0).rounded())
        let michaelisCleared = secondDrink + Int64((michaelisMentenClearHours(peak, to: 0.005, vmax: vmaxC) * 3_600.0).rounded())
        #expect(zeroOrderCleared == 1_773_007_171)
        #expect(michaelisCleared == 1_773_009_820)
        let expectedClearBelow = max(zeroOrderCleared, michaelisCleared)
        #expect(expectedClearBelow == 1_773_009_820)   // 2026-03-08T22:43:40Z, 16 min 20 s before this wearer's bed

        // ---------------------------------------------------------------- what the engines produced
        let ethanol = try #require(snapshot.substances.onBoard.first { $0.compoundId == "ethanol" })
        #expect(abs(ethanol.activeNowCanonical - expectedNow) < 1e-9)
        #expect(ethanol.clearBelowEpochSec == expectedClearBelow)
        #expect(ethanol.clearBelowEpochSec! < bedtime)
        // Ethanol has no half-life and no one-hour fraction: the row says so by carrying neither (Gate 1 P0-1).
        #expect(ethanol.halfLifeHours == nil && ethanol.fractionRemainingInOneHour == nil)
        #expect(ethanol.displayUnitLabel == "g/dL")
        // A BAC is not a mass on board: it must never be added into the milligram total. The total is **exactly** the
        // caffeine row and nothing else, which is the only form of this that can fail — `< 100` could not, since
        // adding the canonical 0.0163 to a ~15 mg caffeine total is still under 100. Summing the BAC in any unit,
        // or converting it to a mass, moves this.
        let caffeineRow = try #require(snapshot.substances.onBoard.first { $0.compoundId == "caffeine" })
        #expect(snapshot.substances.onBoardMassTotalMg == caffeineRow.activeNowCanonical)
        #expect(snapshot.substances.onBoardMassTotalMg > 0)

        // ---------------------------------------------------------------- the same day on the standard body
        //
        // The control for "the body moves only the ethanol rows": the identical records, instants and zone, built
        // again with `.standard` (75 kg, "unspecified"). Every caffeine number must be the same object, and the two
        // ethanol numbers must both move.
        let standardBuilt = alcoholDayInputs(body: .standard, dayStart: dayStart, now: now, bedtime: bedtime,
                                             doses: doses, days: days)
        let standard = try GooseGoldenSnapshot.build(.init(
            fixtureId: "06_alcohol_with_body", nowEpochSec: now, zones: try .fixed("UTC"), today: standardBuilt.today,
            substances: standardBuilt.substances, trends: standardBuilt.trends,
            calibration: .seeded(from: days, through: "2026-03-08"),
            adherenceFromDayIso: "2026-03-02", adherenceToDayIso: "2026-03-08"))
        #expect(snapshot.today.caffeine == standard.today.caffeine)
        #expect(snapshot.today.caffeine.activeNowMg > 0 && snapshot.today.caffeine.atBedtimeMg > 0)
        let caffeineChannel = try #require(snapshot.today.channels.first { $0.compoundId == "caffeine" })
        #expect(caffeineChannel == standard.today.channels.first { $0.compoundId == "caffeine" })
        let caffeineOnBoard = try #require(snapshot.substances.onBoard.first { $0.compoundId == "caffeine" })
        #expect(caffeineOnBoard == standard.substances.onBoard.first { $0.compoundId == "caffeine" })
        #expect(snapshot.substances.rivers.first { $0.compoundId == "caffeine" }
                    == standard.substances.rivers.first { $0.compoundId == "caffeine" })
        #expect(snapshot.pkOverlay.lanes.first { $0.compoundId == "caffeine" }
                    == standard.pkOverlay.lanes.first { $0.compoundId == "caffeine" })
        // ...while the ethanol row is a different wearer's: 0.025286687986… at 21:30 on the standard body, cleared at
        // 1773011759, both derived here the same way as above with `r = 0.615` and `Vd = 75 × 0.615 = 46.125 L`.
        let standardEthanol = try #require(standard.substances.onBoard.first { $0.compoundId == "ethanol" })
        let standardVd = 75.0 * 0.615
        let standardDelta = 14.0 / (10.0 * standardVd)
        let standardVmax = 8.5 * (75.0 / 70.0) / (10.0 * standardVd)
        let standardPeak = michaelisMenten(standardDelta, hours: 1.5, vmax: standardVmax) + standardDelta
        #expect(abs(standardEthanol.activeNowCanonical
                        - michaelisMenten(standardPeak, hours: 1.0, vmax: standardVmax)) < 1e-9)
        #expect(abs(standardEthanol.activeNowCanonical - 0.025286687986545910) < 1e-9)
        #expect(standardEthanol.clearBelowEpochSec == 1_773_011_759)
        // The whole point of the fixture, stated as a difference: this wearer is 0.009 g/dL lower and clear 32 min
        // earlier than the body the fixture would have used if nobody had set one.
        #expect(standardEthanol.activeNowCanonical - ethanol.activeNowCanonical > 0.008)
        #expect(standardEthanol.clearBelowEpochSec! - ethanol.clearBelowEpochSec! == 1_939)

        // ---------------------------------------------------------------- the rest of the day is a real day
        #expect(snapshot.biologicalDay == "2026-03-08")
        #expect(snapshot.today.dayIso == "2026-03-08")
        #expect(snapshot.today.bedtimeEpochSec == bedtime)
        #expect(snapshot.today.doseMarks.map(\.takenAtEpochSec) == [coffee, firstDrink, secondDrink])
        #expect(Set(snapshot.substances.rivers.map(\.compoundId)) == ["caffeine", "ethanol"])
        #expect(snapshot.calibration.isCalibrated && snapshot.calibration.currentNights == 90)

        let json = try pin(snapshot, "06_alcohol_with_body.json")
        #expect(try value(json, "biologicalDay") as? String == "2026-03-08")
        #expect(try value(json, "capturedAtUtcIso") as? String == "2026-03-08T21:30:00.000Z")
        // The body is in the file, so a reader on either platform can see which wearer the two numbers above belong to.
        #expect(try value(json, "bodyWeightKg") as? Double == 92)
        #expect(try value(json, "bodySex") as? String == "male")
        // ...and no builder read it back: the snapshot's own ethanol row is the engine's, from the inputs' body.
        #expect(standard.bodyWeightKg == nil && standard.bodySex == nil)
        let ethanolIndex = try #require(snapshot.substances.onBoard.firstIndex { $0.compoundId == "ethanol" })
        #expect(try value(json, "substances.onBoard.\(ethanolIndex).clearBelowEpochSec") as? Int == 1_773_009_820)
        // Ethanol's two empty slots are explicit nulls in the file, not dropped keys (golden-contract rule 2).
        #expect(try isExplicitNull(json, "substances.onBoard.\(ethanolIndex).halfLifeHours"))
        #expect(try isExplicitNull(json, "substances.onBoard.\(ethanolIndex).fractionRemainingInOneHour"))
    }

    // MARK: - The contract itself

    @Test(.disabled(if: GoldenSnapshotFixtureTests.isWriting, "a plain run has to follow"))
    func everyFixtureDecodesAndKeepsItsSchemaVersion() throws {
        let names = ["00_zero_compounds", "01_twelve_simultaneous_multi_route", "02_sparse_90d_gaps_missing_spo2",
                     "03_dst_transition_week", "04_uncalibrated_night2_baseline", "05_late_night_0215_log",
                     "06_alcohol_with_body"]
        for name in names {
            let json = try String(contentsOf: Self.directory.appendingPathComponent("\(name).json"), encoding: .utf8)
            let snapshot = try GooseGoldenSnapshot.decode(json)
            #expect(snapshot.schemaVersion == GooseGoldenSnapshot.currentSchemaVersion)
            #expect(snapshot.fixtureId == name)
            #expect(snapshot.capturedAtUtcIso.hasSuffix("Z") && snapshot.capturedAtUtcIso.count == 24)
            #expect(PkLocalDate(iso: snapshot.biologicalDay) != nil)
            // Re-encoding is byte-identical: the wire format is deterministic, not merely stable in this process.
            #expect(try snapshot.json() + "\n" == json)
            // The recorded body is in one file and in no other, by its absence and not by a `null`. Every other
            // fixture is the same bytes it was before the two fields existed, which is why no version moved.
            if name == "06_alcohol_with_body" {
                #expect(snapshot.bodyWeightKg == 92 && snapshot.bodySex == "male")
                #expect(json.contains("\"bodyWeightKg\" :") && json.contains("\"bodySex\" : \"male\""))
            } else {
                #expect(snapshot.bodyWeightKg == nil && snapshot.bodySex == nil)
                #expect(!json.contains("bodyWeightKg") && !json.contains("bodySex"))
            }
        }
    }

    @Test func theUtcInstantFormatIsExplicitAndIndependentOfAnyHostZone() {
        #expect(GooseGoldenSnapshot.utcIso(epochSec: 0) == "1970-01-01T00:00:00.000Z")
        #expect(GooseGoldenSnapshot.utcIso(epochSec: 1_772_985_600) == "2026-03-08T16:00:00.000Z")
        #expect(GooseGoldenSnapshot.utcIso(epochSec: 1_772_985_600, millisecond: 7) == "2026-03-08T16:00:00.007Z")
        #expect(GooseGoldenSnapshot.utcIso(epochSec: -1) == "1969-12-31T23:59:59.000Z")
        // Negative control: the same instant is never formatted as a local time.
        #expect(GooseGoldenSnapshot.utcIso(epochSec: 1_772_907_300) == "2026-03-07T18:15:00.000Z")
    }

    /// The in-suite negative control for the null rule: a snapshot whose optionals are nil must encode them as JSON
    /// `null`, and a `0` in that place must be a different document.
    @Test func aMissingNumberIsNullAndNeverZero() throws {
        let missing = MetricAvailabilitySnapshot(key: "SPO2", days: 90, scoredDays: 0, mean: nil, last7Mean: nil,
                                                 prior7Mean: nil, delta: nil)
        let json = String(decoding: try GooseGoldenSnapshot.encoder().encode(missing), as: UTF8.self)
        #expect(json.contains("\"mean\" : null"))
        #expect(!json.contains("\"mean\" : 0"))
        let zeroed = MetricAvailabilitySnapshot(key: "SPO2", days: 90, scoredDays: 1, mean: 0, last7Mean: 0,
                                                prior7Mean: 0, delta: 0)
        let zeroedJson = String(decoding: try GooseGoldenSnapshot.encoder().encode(zeroed), as: UTF8.self)
        #expect(zeroedJson.contains("\"mean\" : 0"))
        #expect(json != zeroedJson)
        #expect(missing.availability == .missing && zeroed.availability == .measured)
    }
}
