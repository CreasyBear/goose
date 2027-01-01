import Foundation
import GooseAppState
import GooseBiohack
import GooseCore

/// Boots a screen from one of the seven frozen golden snapshots (`spec/golden-snapshots/*.json`) instead of the phone's
/// stores, so Today, Journal and Trends can be rendered and screenshotted with no strap, no database and no network.
///
/// It is a read-only side door with three locks, the same three the Android `GoldenFixtureLoader` has:
///   1. **Debug and UI-test launches only.** A release build has `DEBUG` undefined, so [isEnabled] is false and the
///      launch argument does nothing.
///   2. **Nothing is opened and nothing is written.** Loading a fixture reads one JSON file and decodes it; it opens
///      no store, starts no Bluetooth scan and makes no request.
///   3. **No clock.** The snapshot carries its own `capturedAtUtcIso`, `timeZoneId` and `biologicalDay`.
///
/// Launch it with `-GOOSE_GOLDEN_FIXTURE 05_late_night_0215_log` (an id) or with the path of a `.json` file.
enum GooseGoldenFixtureBoot {
    /// The launch argument a debug or UI-test run passes.
    static let launchArgument = "-GOOSE_GOLDEN_FIXTURE"

    /// The seven ids under `spec/golden-snapshots/`, in fixture order.
    static let fixtureIds = [
        "00_zero_compounds",
        "01_twelve_simultaneous_multi_route",
        "02_sparse_90d_gaps_missing_spo2",
        "03_dst_transition_week",
        "04_uncalibrated_night2_baseline",
        "05_late_night_0215_log",
        // An alcohol day modelled on a named body (92 kg, male). It is the one fixture that records the body its
        // ethanol rows were computed on, in `bodyWeightKg` and `bodySex`; `GooseSnapshotBundle.init(golden:)` below
        // hands that body back to the inputs it builds.
        "06_alcohol_with_body",
    ]

    /// The nine v4 ids under `spec/golden-snapshots/v4/`, in fixture order (including `07` and `08`).
    static let fixtureIdsV4 = [
        "00_zero_compounds",
        "01_twelve_simultaneous_multi_route",
        "02_sparse_90d_gaps_missing_spo2",
        "03_dst_transition_week",
        "04_uncalibrated_night2_baseline",
        "05_late_night_0215_log",
        "06_alcohol_with_body",
        "07_dense_mixed_models",
        "08_channel_overflow_18c",
    ]

    /// v4 fixtures carrying explicit named body metrics (`bodyWeightKg`, `bodySex`).
    static let bodyMetricFixtureIdsV4: Set<String> = [
        "06_alcohol_with_body",
        "07_dense_mixed_models",
        "08_channel_overflow_18c",
    ]

    /// Dual-lane loaded fixture result preserving frozen legacy v3 alongside strict v4.
    enum LoadedFixture: Equatable, Sendable {
        case v3(GooseGoldenSnapshot)
        case v4(GooseGoldenSnapshotV4)
    }

    /// True when the bundle was hydrated from a strict `schemaVersion = 4` golden fixture (`v4/07`, `v4/08`, etc.).
    static func isV4FixtureBundle(_ bundle: GooseSnapshotBundle) -> Bool {
        bundle.trendsV4 != nil || bundle.doseDetailsV4 != nil || bundle.channelMembershipV4 != nil
    }

    /// A release build never boots from a fixture, however it was launched.
    static var isEnabled: Bool {
        #if DEBUG
        return true
        #else
        return false
        #endif
    }

    enum Failure: Error, CustomStringConvertible, Equatable {
        case unknownFixture(String)
        case unreadable(String)

        var description: String {
            switch self {
            case .unknownFixture(let id): "\(id) is not one of the golden fixtures: \(fixtureIds.joined(separator: ", "))"
            case .unreadable(let path): "no golden snapshot at \(path)"
            }
        }
    }

    /// The fixture named by `arguments`, or nil when none was asked for (or this is not a debug build).
    static func requestedFixture(_ arguments: [String] = CommandLine.arguments) -> String? {
        guard isEnabled, let index = arguments.firstIndex(of: launchArgument), index + 1 < arguments.count else {
            return nil
        }
        let value = arguments[index + 1].trimmingCharacters(in: .whitespacesAndNewlines)
        return value.isEmpty ? nil : value
    }

    /// True when the argument names a file rather than one of the packaged ids.
    static func isPath(_ idOrPath: String) -> Bool { idOrPath.hasSuffix(".json") && idOrPath.contains("/") }

    /// Where a fixture id lives: inside the app bundle on device, and in `spec/golden-snapshots/` in a checkout.
    static func url(for idOrPath: String, bundle: Bundle = .main, repoRoot: URL? = nil) throws -> URL {
        if isPath(idOrPath) { return URL(fileURLWithPath: idOrPath) }
        let id = idOrPath.hasSuffix(".json") ? String(idOrPath.dropLast(5)) : idOrPath
        guard fixtureIds.contains(id) else { throw Failure.unknownFixture(id) }
        if let packaged = bundle.url(forResource: id, withExtension: "json", subdirectory: "golden-snapshots") {
            return packaged
        }
        if let repoRoot {
            return repoRoot.appendingPathComponent("spec/golden-snapshots/\(id).json")
        }
        throw Failure.unreadable("golden-snapshots/\(id).json")
    }

    /// The decoded snapshot. Read-only: it never touches a store, the radio or the network.
    static func load(_ idOrPath: String, bundle: Bundle = .main, repoRoot: URL? = nil) throws -> GooseGoldenSnapshot {
        guard isEnabled else { throw Failure.unknownFixture(idOrPath) }
        let url = try url(for: idOrPath, bundle: bundle, repoRoot: repoRoot)
        guard let json = try? String(contentsOf: url, encoding: .utf8) else {
            throw Failure.unreadable(url.path)
        }
        return try GooseGoldenSnapshot.decode(json)
    }

    /// Reads the root `schemaVersion` integer without running full decoding.
    static func detectSchemaVersion(_ json: String) -> Int? {
        guard let data = json.data(using: .utf8),
              let root = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            return nil
        }
        return root["schemaVersion"] as? Int
    }

    /// Where a v4 fixture id lives: inside `golden-snapshots/v4` in the bundle, or `spec/golden-snapshots/v4/` in a checkout.
    static func urlV4(for idOrPath: String, bundle: Bundle = .main, repoRoot: URL? = nil) throws -> URL {
        if isPath(idOrPath) { return URL(fileURLWithPath: idOrPath) }
        let id = idOrPath.hasSuffix(".json") ? String(idOrPath.dropLast(5)) : idOrPath
        guard fixtureIdsV4.contains(id) else { throw Failure.unknownFixture(id) }
        if let packaged = bundle.url(forResource: id, withExtension: "json", subdirectory: "golden-snapshots/v4") {
            return packaged
        }
        if let repoRoot {
            return repoRoot.appendingPathComponent("spec/golden-snapshots/v4/\(id).json")
        }
        throw Failure.unreadable("golden-snapshots/v4/\(id).json")
    }

    /// Strictly decodes a `schemaVersion = 4` golden snapshot using `GooseGoldenSnapshotV4.decodeStrict`.
    static func loadV4(_ idOrPath: String, bundle: Bundle = .main, repoRoot: URL? = nil) throws -> GooseGoldenSnapshotV4 {
        guard isEnabled else { throw Failure.unknownFixture(idOrPath) }
        let url = try urlV4(for: idOrPath, bundle: bundle, repoRoot: repoRoot)
        guard let json = try? String(contentsOf: url, encoding: .utf8) else {
            throw Failure.unreadable(url.path)
        }
        return try GooseGoldenSnapshotV4.decodeStrict(json)
    }

    /// Boots a `schemaVersion = 4` fixture when requested explicitly; returns `nil` when none was requested.
    static func bootSnapshotV4(_ arguments: [String] = CommandLine.arguments, bundle: Bundle = .main,
                               repoRoot: URL? = nil) throws -> GooseGoldenSnapshotV4? {
        guard let requested = requestedFixture(arguments) else { return nil }
        return try loadV4(requested, bundle: bundle, repoRoot: repoRoot)
    }

    /// Dual-lane launcher: routes `v4/` paths, `07`/`08` ids, or JSON with `schemaVersion == 4` to strict v4 decoding,
    /// while keeping frozen legacy `schemaVersion = 3` (`00..06`) decoding 100% intact.
    static func bootAnySnapshot(_ arguments: [String] = CommandLine.arguments, bundle: Bundle = .main,
                                repoRoot: URL? = nil) throws -> LoadedFixture? {
        guard let requested = requestedFixture(arguments) else { return nil }
        if isPath(requested) {
            let fileUrl = URL(fileURLWithPath: requested)
            guard let json = try? String(contentsOf: fileUrl, encoding: .utf8) else {
                throw Failure.unreadable(fileUrl.path)
            }
            if detectSchemaVersion(json) == GooseGoldenSnapshotV4.currentSchemaVersion {
                return .v4(try GooseGoldenSnapshotV4.decodeStrict(json))
            }
            return .v3(try GooseGoldenSnapshot.decode(json))
        }
        let id = requested.hasSuffix(".json") ? String(requested.dropLast(5)) : requested
        if id.hasPrefix("v4/") {
            let cleanId = String(id.dropFirst(3))
            return .v4(try loadV4(cleanId, bundle: bundle, repoRoot: repoRoot))
        }
        if !fixtureIds.contains(id) && fixtureIdsV4.contains(id) {
            return .v4(try loadV4(id, bundle: bundle, repoRoot: repoRoot))
        }
        return .v3(try load(requested, bundle: bundle, repoRoot: repoRoot))
    }

    /// The fixture a launch asked for, already decoded; nil when none was asked for. A fixture that cannot be read is
    /// a launch-time programming error, so it throws rather than silently falling back to live data.
    static func bootSnapshot(_ arguments: [String] = CommandLine.arguments, bundle: Bundle = .main,
                             repoRoot: URL? = nil) throws -> GooseGoldenSnapshot? {
        guard let requested = requestedFixture(arguments) else { return nil }
        return try load(requested, bundle: bundle, repoRoot: repoRoot)
    }
}

// MARK: - Rendering a fixture

extension GooseSnapshotBundle {
    /// The bundle every screen renders, built from one golden snapshot.
    ///
    /// Nothing is recomputed here. `today`, `substances`, `trends`, `pkOverlay` and the dose page come straight out of
    /// the file the Swift Core wrote, so what appears on screen is exactly what the fixture pins and a screenshot is
    /// evidence about the contract rather than about this adapter. The inputs the live path carries are empty on
    /// purpose: a fixture is finished output, and a screen that needed a raw record to draw itself would be doing
    /// Core's work — which is why the dial reads `today.doseMarks` and the overlay reads `pkOverlay`, rather than
    /// re-deriving either from a dose list.
    init(golden: GooseGoldenSnapshot) {
        let zone = TimeZone(identifier: golden.timeZoneId) ?? TimeZone(secondsFromGMT: 0)!
        let zoneRecord = GooseZoneRecord(
            offsetSec: zone.secondsFromGMT(for: Date(timeIntervalSince1970: Double(golden.today.nowEpochSec))))
        // The body the file was modelled on, where it named one. `resolved` reads a nil weight and a nil sex as the
        // standard 75 kg "unspecified" body, so a fixture that named none is exactly what it was before this line.
        // Nothing below recomputes a number the file already carries; this is here so that anything built from these
        // inputs models the wearer the pinned ethanol rows belong to, rather than a second, standard body. The live
        // path (`GooseLiveInputs`) and Sample Mode resolve their own body and are untouched by this initialiser.
        let bodyContext = PkBodyContext.resolved(weightKg: golden.bodyWeightKg, sex: golden.bodySex)
        let places = Self.compoundPlaces(today: golden.today, substances: golden.substances, overlay: golden.pkOverlay,
                                         trends: golden.trends)
        let todayInputs = TodayInputs(zone: zoneRecord, nowEpochSec: golden.today.nowEpochSec,
                                      dayIso: golden.today.dayIso,
                                      plannedBedtimeEpochSec: golden.today.bedtimeEpochSec, doses: [],
                                      bodyContext: bodyContext, compoundPlaces: places)
        let substancesInputs = SubstancesInputs(zone: zoneRecord, riverStartEpochSec: golden.substances.riverStartEpochSec,
                                                riverEndEpochSec: golden.substances.riverEndEpochSec,
                                                nowEpochSec: golden.substances.nowEpochSec, doses: [],
                                                bodyContext: bodyContext, compoundPlaces: places)
        let detailSnapshot = golden.doseDetails.first
        let inputs = GooseScreenInputs(
            today: todayInputs, substances: substancesInputs,
            doseDetail: DoseDetailInputs(compoundId: detailSnapshot?.compoundId ?? "",
                                         startDayIso: detailSnapshot?.startDayIso ?? golden.biologicalDay,
                                         doseTaken: [], outcomes: []),
            foodDay: FoodDayInputs(dayIso: golden.biologicalDay,
                                   dayStartEpochSec: golden.today.streamWindowStartEpochSec, entries: [],
                                   compoundPlaces: places),
            trends: TrendsInputs(zone: zoneRecord, endDayIso: golden.trends.endDayIso, days: [],
                                 compoundPlaces: places),
            weekFood: [])
        let food = try! FoodDaySnapshot.build(inputs.foodDay)
        self.init(mode: .demo, timeZone: zone, inputs: inputs, today: golden.today,
                  calibration: GooseCalibrationStatus(validNights: golden.calibration.currentNights),
                  substances: golden.substances,
                  doseDetail: GooseDoseDetail(golden: detailSnapshot, startDayIso: golden.biologicalDay),
                  food: food, trends: golden.trends,
                  foodDay: foodDayProjection(
                      from: food,
                      nowEpochSec: golden.today.nowEpochSec,
                      dayISO: golden.biologicalDay,
                      zoneID: zone.identifier
                  ),
                  pkOverlay: golden.pkOverlay)
        compoundSlots = GooseCompoundPalette.slots(places, palette: GooseCompoundTints.displayPalette)
        programRollups = golden.programRollups
        behaviourIntakes = BehaviourDoseDerivation.intakes(marks: golden.today.doseMarks)
        adherenceSummary = golden.adherenceSummary
        baselineComparisons = golden.baselineComparisons
        alignedNights = golden.alignedNights
        metricAvailability = golden.metricAvailability
    }

    /// The fixture's palette slots, over every compound it logs or draws: a fixture has no store to ask for places.
    static func compoundSlots(golden: GooseGoldenSnapshot) -> [String: Int] {
        compoundSlots(today: golden.today, substances: golden.substances, overlay: golden.pkOverlay, trends: golden.trends)
    }

    private static func compoundSlots(today: TodaySnapshot, substances: SubstancesSnapshot, overlay: PkOverlaySnapshot,
                                      trends: TrendsSnapshot) -> [String: Int] {
        GooseCompoundPalette.slots(
            compoundPlaces(today: today, substances: substances, overlay: overlay, trends: trends),
            palette: GooseCompoundTints.displayPalette
        )
    }

    private static func compoundPlaces(today: TodaySnapshot, substances: SubstancesSnapshot, overlay: PkOverlaySnapshot,
                                       trends: TrendsSnapshot) -> [String: Int] {
        var seeded: [String: Int] = [:]
        var used = Set<Int>()
        func seed(_ compoundId: String, slot: Int) {
            let key = GooseCompoundPalette.key(compoundId)
            guard !key.isEmpty, slot >= 0, seeded[key] == nil, used.insert(slot).inserted else { return }
            seeded[key] = slot
        }
        for channel in today.channels { seed(channel.compoundId, slot: channel.slot) }
        for river in substances.rivers { seed(river.compoundId, slot: river.slot) }
        for lane in overlay.lanes { seed(lane.compoundId, slot: lane.slot) }

        let curveIds = today.channels.map(\.compoundId)
            + substances.rivers.map(\.compoundId)
            + overlay.lanes.map(\.compoundId)
            + trends.overlays.map(\.compoundId)
        let allIds = today.doseMarks.map(\.compoundId) + curveIds
        var places = GooseCompoundPlaces.assign(
            seeded,
            firstDoses: allIds.map { (compoundId: $0, takenAtEpochSec: 0) },
            customCompounds: []
        )
        used = Set(places.values)
        var next = 0
        let remainingCurveKeys = Set(curveIds.map(GooseCompoundPalette.key).filter { !$0.isEmpty && places[$0] == nil })
        for key in remainingCurveKeys.sorted(by: { $0.utf16.lexicographicallyPrecedes($1.utf16) }) {
            while used.contains(next) { next += 1 }
            places[key] = next
            used.insert(next)
        }
        return places
    }

    /// Builds a renderable `GooseSnapshotBundle` directly from a strict `schemaVersion = 4` golden snapshot
    /// without recomputing any Core value or losing explicit nulls / body metrics (`bodyWeightKg`, `bodySex`).
    init(goldenV4: GooseGoldenSnapshotV4) {
        let zone = TimeZone(identifier: goldenV4.timeZoneId) ?? TimeZone(secondsFromGMT: 0)!
        let zoneRecord = GooseZoneRecord(
            offsetSec: zone.secondsFromGMT(for: Date(timeIntervalSince1970: Double(goldenV4.today.nowEpochSec))))
        let bodyContext = PkBodyContext.resolved(weightKg: goldenV4.bodyWeightKg, sex: goldenV4.bodySex)

        let todayV3 = TodaySnapshot(
            dayIso: goldenV4.today.dayIso,
            streamWindowStartEpochSec: goldenV4.today.streamWindowStartEpochSec,
            streamWindowEndEpochSec: goldenV4.today.streamWindowEndEpochSec,
            sampleCount: goldenV4.today.sampleCount,
            nowEpochSec: goldenV4.today.nowEpochSec,
            bedtimeEpochSec: goldenV4.today.bedtimeEpochSec,
            metrics: goldenV4.today.metrics,
            channels: goldenV4.today.channels,
            milestones: goldenV4.today.milestones,
            doseMarks: goldenV4.today.doseMarks,
            sleepArc: goldenV4.today.sleepArc,
            caffeine: goldenV4.today.caffeine,
            momentum: goldenV4.today.momentum,
            dueCheckIns: goldenV4.today.dueCheckIns,
            twin: goldenV4.today.twin,
            dueGroups: goldenV4.today.dueGroups,
            activeLotAlerts: goldenV4.today.activeLotAlerts,
            empiricalResponseCues: goldenV4.today.empiricalResponseCues
        )

        var siteMap: [String: InjectionSite] = [:]
        for ring in goldenV4.substances.siteRings {
            if let site = ring.recommendedSite {
                siteMap[ring.compoundId] = site
            }
        }
        // Bridge both `substances.inventoryLots` and `vialBench.lots` (deduped by id) so Vial Bench
        // never displays "No active vials yet." on v4/07 or v4/08.
        var mergedLots = goldenV4.substances.inventoryLots
        var seenLotIds = Set(mergedLots.map(\.id))
        if let benchLots = goldenV4.vialBench?.lots {
            for card in benchLots where seenLotIds.insert(card.id).inserted {
                mergedLots.append(InventoryLotStatus(
                    id: card.id,
                    compoundId: card.compoundId,
                    label: card.label,
                    mode: card.mode,
                    remainingAmount: card.remainingAmount,
                    initialAmount: card.initialAmount,
                    unitLabel: card.unitLabel,
                    concentrationMgPerMl: card.concentrationMgPerMl,
                    remainingDoses: card.remainingDoses,
                    u100UnitsPerDose: card.u100UnitsPerDose,
                    expiresAtEpochSec: card.expiresAtEpochSec,
                    isExpired: card.isExpired,
                    isLow: card.isLow,
                    isEmpty: card.remainingAmount <= 0,
                    depletionDayIso: nil
                ))
            }
        }
        let substancesV3 = SubstancesSnapshot(
            riverStartEpochSec: goldenV4.substances.riverStartEpochSec,
            riverEndEpochSec: goldenV4.substances.riverEndEpochSec,
            sampleCount: goldenV4.substances.sampleCount,
            nowEpochSec: goldenV4.substances.nowEpochSec,
            rivers: goldenV4.substances.rivers,
            onBoard: goldenV4.substances.onBoard,
            onBoardMassTotalMg: goldenV4.substances.onBoardMassTotalMg,
            forecasts: goldenV4.substances.forecasts,
            overlaps: goldenV4.substances.overlaps,
            dueCheckIns: goldenV4.substances.dueCheckIns,
            stackRecipes: goldenV4.substances.stackRecipes,
            programs: goldenV4.substances.programs,
            inventoryLots: mergedLots,
            siteRecommendations: siteMap
        )

        let trendsSeries: [TrendsSnapshot.Series] = goldenV4.trends.series.compactMap { s in
            struct SeriesWire: Encodable {
                let metric: GooseTrendMetric
                let days: Int
                let startDayIso: String
                let values: Float32Samples
                let rolling7: Float32Samples
            }
            let wire = SeriesWire(metric: s.metric, days: s.days, startDayIso: s.startDayIso, values: s.values, rolling7: s.rolling7)
            guard let data = try? GooseGoldenSnapshot.encoder().encode(wire) else { return nil }
            return try? GooseGoldenSnapshot.decoder().decode(TrendsSnapshot.Series.self, from: data)
        }
        let trendsSpo2: [TrendsSnapshot.Lane]? = goldenV4.trends.spo2Lanes.map { lanes in
            lanes.compactMap { l in
                struct LaneWire: Encodable {
                    let lane: GooseTrendLane
                    let days: Int
                    let startDayIso: String
                    let values: Float32Samples
                    let rolling7: Float32Samples
                }
                let wire = LaneWire(lane: l.lane, days: l.days, startDayIso: l.startDayIso, values: l.values, rolling7: l.rolling7)
                guard let data = try? GooseGoldenSnapshot.encoder().encode(wire) else { return nil }
                return try? GooseGoldenSnapshot.decoder().decode(TrendsSnapshot.Lane.self, from: data)
            }
        }
        let trendsV3 = TrendsSnapshot(
            endDayIso: goldenV4.trends.endDayIso,
            series: trendsSeries,
            summaries: goldenV4.trends.summaries,
            overlays: goldenV4.trends.overlays,
            spo2Lanes: trendsSpo2,
            spo2Summary: goldenV4.trends.spo2Summary,
            biomarkerDeltas: goldenV4.trends.biomarkerDeltas,
            similarDayMatches: goldenV4.trends.similarDayMatches
        )

        let firstDetail = goldenV4.doseDetails.first
        let calibratedTabs: [DoseDetailSnapshot.Tab] = (firstDetail?.tabs ?? []).compactMap { tab in
            guard tab.isCalibrated,
                  let meanWith = tab.meanWith,
                  let meanWithout = tab.meanWithout,
                  let meanDiff = tab.meanDiff,
                  let lag1Rho = tab.lag1Rho,
                  let ar1Vif = tab.ar1Vif,
                  let ciLow = tab.adjustedCiLow,
                  let ciHigh = tab.adjustedCiHigh else {
                return nil
            }
            struct TabWire: Encodable {
                let metricKey: String
                let polarity: MetricPolarity
                let nWith: Int
                let nWithout: Int
                let meanWith: Float
                let meanWithout: Float
                let meanDiff: Float
                let lag1Rho: Float
                let ar1Vif: Float
                let adjustedCiLow: Float
                let adjustedCiHigh: Float
                let rawP: Double?
                let holmP: Double?
                let powered: Bool
                let tone: EffectSignalTone
            }
            let wire = TabWire(
                metricKey: tab.metricKey, polarity: tab.polarity, nWith: tab.nWith, nWithout: tab.nWithout,
                meanWith: meanWith, meanWithout: meanWithout, meanDiff: meanDiff, lag1Rho: lag1Rho,
                ar1Vif: ar1Vif, adjustedCiLow: ciLow, adjustedCiHigh: ciHigh, rawP: tab.rawP,
                holmP: tab.holmP, powered: tab.isCalibrated, tone: tab.tone
            )
            guard let data = try? GooseGoldenSnapshot.encoder().encode(wire) else { return nil }
            return try? GooseGoldenSnapshot.decoder().decode(DoseDetailSnapshot.Tab.self, from: data)
        }
        let detailV3 = firstDetail.map { d in
            DoseDetailSnapshot(
                compoundId: d.compoundId, startDayIso: d.startDayIso, days: d.days,
                tabs: calibratedTabs, kde: d.kde, impact: d.impact, byAdjustedP: d.byAdjustedP ?? [],
                dailyExposure: d.dailyExposure, similarDays: d.similarDays, biomarkerDeltas: d.biomarkerDeltas,
                activeLot: d.activeLot, siteHistory: d.siteHistory
            )
        }

        let rollupsV3: [ProgramRollupSnapshot] = goldenV4.programRollups.compactMap { r in
            struct RollupWire: Encodable {
                let programId: String
                let title: String
                let startDayIso: String
                let endDayIso: String?
                let preProgramBaselineDays: Int
                let onProgramMetricDays: Int
                let progressBanner: String?
                let dosesTaken: Int
                let dosesPlanned: Int
                let adherencePct: Double?
                let rhrDelta: MetricDeltaSnapshot
                let hrvDelta: MetricDeltaSnapshot
                let recoveryDelta: MetricDeltaSnapshot
                let deepDelta: MetricDeltaSnapshot
                let remDelta: MetricDeltaSnapshot
                let bodyWeightDelta: MetricDeltaSnapshot
                let bodyWeightDeltaKg: Double?
                let biomarkerDeltas: [BiomarkerIntervalSummary]
                let trialStatusBadge: String?
            }
            let wire = RollupWire(
                programId: r.programId, title: r.title, startDayIso: r.startDayIso, endDayIso: r.endDayIso,
                preProgramBaselineDays: r.preProgramBaselineDays, onProgramMetricDays: r.onProgramMetricDays,
                progressBanner: r.progressBanner, dosesTaken: r.dosesTaken, dosesPlanned: r.dosesPlanned,
                adherencePct: r.adherencePct, rhrDelta: r.rhrDelta, hrvDelta: r.hrvDelta,
                recoveryDelta: r.recoveryDelta, deepDelta: r.deepDelta, remDelta: r.remDelta,
                bodyWeightDelta: r.bodyWeightDelta, bodyWeightDeltaKg: r.bodyWeightDeltaKg,
                biomarkerDeltas: r.biomarkerDeltas, trialStatusBadge: r.trialStatusBadge
            )
            guard let data = try? GooseGoldenSnapshot.encoder().encode(wire) else { return nil }
            return try? GooseGoldenSnapshot.decoder().decode(ProgramRollupSnapshot.self, from: data)
        }

        // Hydrate dose records from `today.doseMarks` and `doseDetails.dailyExposure` so
        // DoseDetailScreen never renders "No dose events recorded in today's window." on v4 fixtures.
        var hydratedDoses: [GooseDoseRecord] = []
        var seenDoseKeys = Set<String>()
        for (idx, mark) in goldenV4.today.doseMarks.enumerated() {
            let key = "\(mark.compoundId)|\(mark.takenAtEpochSec)"
            guard seenDoseKeys.insert(key).inserted else { continue }
            hydratedDoses.append(GooseDoseRecord(
                id: "v4.mark.\(idx).\(mark.compoundId)",
                compoundId: mark.compoundId,
                amount: 0,
                unit: .mg,
                takenAtEpochSec: mark.takenAtEpochSec,
                doseUnknown: true
            ))
        }
        for detail in goldenV4.doseDetails {
            for point in detail.dailyExposure where point.peakCanonical > 0 || point.auc24CanonicalHours > 0 {
                guard let localDay = PkLocalDate(iso: point.dayIso) else { continue }
                let epochSec = localDay.epochDay * 86_400 + 8 * 3_600 - Int64(zoneRecord.offsetSec)
                let key = "\(detail.compoundId)|\(epochSec)"
                guard seenDoseKeys.insert(key).inserted else { continue }
                hydratedDoses.append(GooseDoseRecord(
                    id: "v4.detail.\(detail.compoundId).\(point.dayIso)",
                    compoundId: detail.compoundId,
                    amount: point.peakCanonical,
                    unit: .mg,
                    takenAtEpochSec: epochSec
                ))
            }
        }
        hydratedDoses.sort { ($0.takenAtEpochSec, $0.id) < ($1.takenAtEpochSec, $1.id) }

        let places = Self.compoundPlaces(today: todayV3, substances: substancesV3, overlay: goldenV4.pkOverlay,
                                         trends: trendsV3)
        let todayInputs = TodayInputs(zone: zoneRecord, nowEpochSec: todayV3.nowEpochSec, dayIso: todayV3.dayIso,
                                      plannedBedtimeEpochSec: todayV3.bedtimeEpochSec, doses: hydratedDoses,
                                      bodyContext: bodyContext, compoundPlaces: places)
        let substancesInputs = SubstancesInputs(zone: zoneRecord, riverStartEpochSec: substancesV3.riverStartEpochSec,
                                                riverEndEpochSec: substancesV3.riverEndEpochSec,
                                                nowEpochSec: substancesV3.nowEpochSec, doses: hydratedDoses,
                                                bodyContext: bodyContext, compoundPlaces: places)
        let inputs = GooseScreenInputs(
            today: todayInputs, substances: substancesInputs,
            doseDetail: DoseDetailInputs(compoundId: detailV3?.compoundId ?? "",
                                         startDayIso: detailV3?.startDayIso ?? goldenV4.biologicalDay,
                                         doseTaken: [], outcomes: []),
            foodDay: FoodDayInputs(dayIso: goldenV4.biologicalDay,
                                   dayStartEpochSec: todayV3.streamWindowStartEpochSec, entries: [],
                                   compoundPlaces: places),
            trends: TrendsInputs(zone: zoneRecord, endDayIso: trendsV3.endDayIso, days: [],
                                 compoundPlaces: places),
            weekFood: []
        )
        let food = try! FoodDaySnapshot.build(inputs.foodDay)
        // Use `.live` on v4 fixture bundles so screens avoid forcing "• Sample" chrome
        // while `GooseAppModel.isFixtureLaunch` keeps the store strictly read-only.
        self.init(mode: .live, timeZone: zone, inputs: inputs, today: todayV3,
                  calibration: GooseCalibrationStatus(validNights: goldenV4.calibration.currentNights),
                  substances: substancesV3,
                  doseDetail: GooseDoseDetail(golden: detailV3, startDayIso: goldenV4.biologicalDay),
                  food: food, trends: trendsV3,
                  foodDay: foodDayProjection(
                      from: food,
                      nowEpochSec: todayV3.nowEpochSec,
                      dayISO: goldenV4.biologicalDay,
                      zoneID: zone.identifier
                  ),
                  pkOverlay: goldenV4.pkOverlay)
        compoundSlots = GooseCompoundPalette.slots(places, palette: GooseCompoundTints.displayPalette)
        programRollups = rollupsV3
        behaviourIntakes = BehaviourDoseDerivation.intakes(marks: todayV3.doseMarks)
        adherenceSummary = goldenV4.adherenceSummary
        baselineComparisons = goldenV4.baselineComparisons
        alignedNights = goldenV4.alignedNights
        metricAvailability = goldenV4.metricAvailability
        channelMembershipV4 = goldenV4.today.membership
        trendsV4 = goldenV4.trends
        programRollupsV4 = goldenV4.programRollups
        doseDetailsV4 = goldenV4.doseDetails
    }
}
