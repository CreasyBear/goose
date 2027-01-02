import Foundation
import GooseAppState
import func GooseAppState.trends
import func GooseAppState.levelsAgainstMeasurements
import func GooseAppState.nightsAfterDoses
import func GooseAppState.nightComparisons
import GooseBiohack
import enum GooseCore.TrialDayPairing
import SwiftUI
import Testing
import WhoopStore
@testable import GooseiOS

/// Trends: the unified Exposure × Physiology composite, Aligned Nights on any compound, Matched
/// Nights, Program Rollups, Bloodwork and the secondary physiology screens, each checked against the golden fixtures
/// for honest gaps, honest abstention and zero fabricated deltas.
@MainActor
struct TrendsContractTests {
    private static var repoRoot: URL {
        var root = URL(fileURLWithPath: #filePath)
        for _ in 0..<3 { root.deleteLastPathComponent() }
        return root
    }

    private func fixture(_ id: String) throws -> GooseGoldenSnapshot {
        try GooseGoldenFixtureBoot.load(Self.repoRoot.appendingPathComponent("spec/golden-snapshots/\(id).json").path)
    }

    private func exposure(_ golden: GooseGoldenSnapshot, days: Int) -> (ExposurePhysiologyModel, TrendsHistory) {
        let history = TrendsHistory(golden: golden)
        return (ExposurePhysiologyModel(trends: golden.trends, days: days, compounds: history.compounds, roles: history.roles,
                                        calibrated: history.calibration.isCalibrated), history)
    }

    // MARK: - 02 sparse 90 d, gaps, no SpO₂

    @Test func sparseFixtureCollapsesSpo2AndBreaksEveryGap() throws {
        let golden = try fixture("02_sparse_90d_gaps_missing_spo2")
        for days in TrendsSnapshot.windows {
            let (model, _) = exposure(golden, days: days)
            let spo2 = try #require(model.physiology.first { $0.lane == .spo2 })
            #expect(spo2.scoredDays == 0 && !spo2.hasData)
            #expect(CompositePlotSpec.Lane(id: "spo2", plot: model.plot(spo2)).hasData == false)
            #expect(model.collapsedLanes.map(\.lane).contains(.spo2))
            #expect(model.collapsedLanes.allSatisfy { $0.scoredDays == 0 })
            #expect(model.collapseNote?.contains(GooseGlossary.spo2) == true)
            let spec = model.spec(hidden: [])
            #expect(!spec.lanes.contains { $0.id == GooseTrendLane.spo2.rawValue })
            #expect(spec.lanes.allSatisfy { $0.hasData })
            // Core availability agrees with what the plot drew.
            let availability = golden.metricAvailability.filter { $0.days == days }
            for lane in model.physiology where lane.lane != nil {
                #expect(availability.first { $0.key == lane.key }?.scoredDays == lane.scoredDays)
            }
        }

        let (model, _) = exposure(golden, days: 90)
        let hrv = try #require(model.physiology.first { $0.lane == .hrv })
        let samples = try #require(model.plot(hrv).lanes.first).samples
        #expect(samples.count == 90)
        #expect(samples.contains { $0.value == nil })
        #expect(!samples.contains { $0.value == 0 })
        let runs = GooseCartesianPlotLayout.gapSplitRanges(samples)
        #expect(runs.count > 1)
        for run in runs { #expect(samples[run].allSatisfy { $0.value?.isFinite == true }) }
        for (left, right) in zip(runs, runs.dropFirst()) { #expect(left.upperBound < right.lowerBound) }
        #expect(!GooseCartesianPlotLayout.missingSpans(samples).isEmpty)

        // Scrubbing a missing day reads `No data`, never zero.
        let missing = try #require(hrv.values.firstIndex { !$0.isFinite })
        let readout = try #require(model.readout(at: missing))
        #expect(readout.values.contains("\(hrv.title) No data"))
        #expect(!readout.values.contains("\(hrv.title) 0"))

        // Health Monitor: SpO₂ is unavailable, never 0 % and never green.
        let bundle = GooseSnapshotBundle(golden: golden)
        let row = try #require(HealthMonitorScreen.monitorRows(bundle).first { $0.id == "spo2" })
        #expect(HealthMonitorScreen.status(row) == .unavailable)
        #expect(HealthMonitorScreen.valueText(row) == "Unavailable (—)")
        #expect(!HealthMonitorScreen.isOutOfRange(row))
        let zero = HealthMonitorScreen.VitalMonitorRow(id: "spo2", title: "SpO₂", current: 0,
                                                       unit: "%", role: .signalOxygen, digits: 0, metricKey: "spo2")
        #expect(HealthMonitorScreen.status(zero) == .unavailable && HealthMonitorScreen.valueText(zero) == "Unavailable (—)")
    }

    @Test func scrubbingAGapKeepsLoggedExposure() throws {
        var golden = try fixture("05_late_night_0215_log")
        let overlay = try #require(golden.trends.overlays.first { $0.days == 21 && !($0.doseDays ?? []).isEmpty })
        let day = try #require(overlay.doseDays?.last)
        // Knock out every physiology value on a dosed day: the physiology must read `No data`, the dose must stay.
        golden.trends.series = golden.trends.series.map { series in
            guard series.days == 21 else { return series }
            var copy = series
            var values = series.values.values
            values[day] = .nan
            copy.values = Float32Samples(values)
            return copy
        }
        let (model, _) = exposure(golden, days: 21)
        let readout = try #require(model.readout(at: day))
        #expect(readout.day.hasSuffix("No data"))
        #expect(readout.values.contains("\(TrendsCompoundColors.name(overlay.compoundId)) "))
        #expect(readout.values.contains("dose"))
    }

    // MARK: - 04 uncalibrated, night 2

    @Test func uncalibratedFixtureAbstainsEverywhere() throws {
        let golden = try fixture("04_uncalibrated_night2_baseline")
        let (model, history) = exposure(golden, days: 21)
        #expect(!history.calibration.isCalibrated && !model.showsBands)
        for lane in model.activeLanes { #expect(model.plot(lane).envelopeBands.isEmpty) }

        #expect(!history.compounds.isEmpty)
        for id in history.compounds {
            let reading = AlignedNightsCompoundReading(history: history, compoundId: id)
            if case .ready = reading.status { Issue.record("\(id) must not be ready on night 2") }
            #expect(reading.plotSpec(role: .init(role: .signalSleep)) == nil)
            #expect(reading.rows.allSatisfy { $0.delta == nil })
            #expect(reading.countText.hasPrefix("n = \(reading.snapshot.eventCount)"))
            #expect(reading.statusText.contains("Insufficient events") || reading.statusText.contains("calibrating"))
        }

        let matched = MatchedNightsReading(model: model, compoundId: history.compounds.first, doses: [], zone: .utc, calibration: history.calibration)
        #expect(matched.status != .ready)
        #expect(matched.rows.allSatisfy { $0.delta == nil })
        #expect(matched.cohortText.hasPrefix("N exposed = "))

        let rollup = try #require(golden.programRollups.first)
        let reading = ProgramRollupReading(rollup: rollup)
        #expect(rollup.bodyWeightDeltaKg == nil && reading.weightDeltaKg == nil && reading.weightDeltaText == "—")
        #expect(reading.cardSpec.baseline == .calibrating)
        for row in reading.rows where row.abstained { #expect(row.delta == "—") }
        #expect(reading.rows.contains { $0.key == "weight" })
        #expect(reading.baselineText.hasPrefix("14 days before"))
    }

    // MARK: - 01 twelve compounds

    @Test func twelveCompoundsAreAllDrawnEachInItsOwnPlace() throws {
        let golden = try fixture("01_twelve_simultaneous_multi_route")
        let history = TrendsHistory(golden: golden)
        #expect(history.compounds.count == 12)
        // Eleven with a curve, each in a place of its own. Magnesium has none, so it has no place.
        #expect(Set(history.compounds.compactMap { history.roles[$0]?.compoundSlot }).count == 11)
        // Same set, any order: the same tint per compound.
        let slots = GooseSnapshotBundle.compoundSlots(golden: golden)
        #expect(TrendsCompoundColors.assign(history.compounds.reversed(), slots: slots) == history.roles)
        // ...and the very slot Today and Door 2 paint the compound with, wherever the bundle placed it.
        let bundle = GooseSnapshotBundle(golden: golden)
        for id in history.compounds where bundle.compoundSlots[GooseCompoundPalette.key(id)] != nil {
            #expect(history.roles[id] == JournalPage.role(id, slots: bundle.compoundSlots), "\(id)")
        }
        for days in TrendsSnapshot.windows {
            let (model, _) = exposure(golden, days: days)
            #expect(Set(model.compounds) == Set(history.compounds))
            #expect(model.compounds.count == 12)
            for series in model.exposure { #expect(series.role == history.roles[series.compoundId]) }
            let spec = model.spec(hidden: [])
            let ribbon = try #require(spec.lanes.first { $0.id == "exposure" })
            // L2 replacement: continuous mean curve + trough-to-peak envelope band, focus-aware via focusedSeriesId.
            #expect(ribbon.plot.mode == .line)
            #expect(ribbon.style == .pkEnvelope)
            #expect(ribbon.plot.lanes.map(\.tint) == model.exposure.map(\.role))
            // The top-four cap is gone: every compound with a kinetic curve is drawn (magnesium has none).
            #expect(model.exposure.count == 11)
            // Hiding one compound removes exactly its curve.
            let hidden = try #require(model.exposure.first?.compoundId)
            #expect(model.exposurePlot(hidden: [hidden])?.lanes.count == model.exposure.count - 1)
        }
        // Every compound, all twelve, gets an alignment with its own count; none is silently dropped.
        #expect(history.compounds.allSatisfy { history.aligned($0).compoundId == TrendsCompoundColors.key($0) })

        let rollup = try #require(golden.programRollups.first)
        let reading = ProgramRollupReading(rollup: rollup)
        #expect(reading.weightDeltaKg == rollup.bodyWeightDeltaKg)
        #expect(reading.weightDeltaText.hasPrefix("\u{2212}1.4 kg"))
        #expect(reading.rows.map(\.key) == ["hrv", "rhr", "recovery", "deep", "rem", "weight"])
    }

    // MARK: - 05 late-night 02:15 log, and any compound id

    @Test func aLateNightLogAlignsToTheSleepThatFollowsItForAnyCompound() throws {
        let golden = try fixture("05_late_night_0215_log")
        let history = TrendsHistory(golden: golden)
        let late = try #require(history.latestNightZero("melatonin_ir"))
        #expect(GooseFormat.clock24(late.epochSec, history.timeZone) == "02:15")
        #expect(late.night.description == "2026-03-08")
        #expect(late.night == PkLocalDate(iso: golden.biologicalDay)?.plusDays(1))
        let reading = AlignedNightsCompoundReading(history: history, compoundId: "melatonin_ir")
        #expect(reading.nightZeroText?.contains("Night 0 = \(GooseFormat.isoDay("2026-03-08"))") == true)
        #expect(reading.countText.hasPrefix("n = 1 dose night"))

        // An id no catalogue knows: three 02:15 logs align each to the sleep that ended later that morning.
        let perth = try #require(TimeZone(identifier: "Australia/Perth"))
        let zone = PkZone.timeZone(perth)
        let custom = "my_custom_peptide_x7"
        let calendarDays = ["2026-03-04", "2026-03-06", "2026-03-08"]
        let doses = try calendarDays.enumerated().map { index, iso in
            let civil = try #require(PkLocalDate(iso: iso))
            let at = zone.epochSec(ofLocalSeconds: civil.epochDay * 86_400 + 2 * 3_600 + 15 * 60)
            return GooseDoseRecord(id: "d\(index)", compoundId: custom, amount: 1, unit: .mg, takenAtEpochSec: at)
        }
        let start = try #require(PkLocalDate(iso: "2026-02-25"))
        let days = (0..<14).map { offset -> TrendsInputs.Day in
            let day = start.plusDays(Int64(offset))
            return TrendsInputs.Day(dayIso: day.description, hrvMs: Double(40 + offset), restingHrBpm: 55, sleepMinutes: 420,
                                    recoveryPct: 60)
        }
        let aligned = AlignedNightsSnapshot.build(compoundId: custom, doses: doses, days: days, zone: zone)
        let customHistory = TrendsHistory(compounds: [custom], alignedNights: [aligned],
                                         doses: [custom: doses], timeZone: perth,
                                         calibration: CalibrationSnapshot(validNights: 90), programRollups: [],
                                         biomarkerDeltas: [], compoundSlots: [:])
        #expect(customHistory.compounds == [custom])
        let customReading = AlignedNightsCompoundReading(history: customHistory, compoundId: custom)
        #expect(customReading.status == .ready)
        #expect(customReading.snapshot.eventCount == 3)
        // Night 0 is the 4th, 6th and 8th (the days those sleeps ended on), so its mean HRV is the mean of those days' values.
        let zeroHrv = try #require(customReading.rows.first { $0.key == "hrv" }?.values[2])
        let expected = calendarDays.compactMap { iso in days.first { $0.dayIso == iso }?.hrvMs }
        #expect(expected.count == 3 && abs(zeroHrv - expected.reduce(0, +) / 3) < 1e-9)
        #expect(customReading.plotSpec(role: .init(role: .signalAmber)) != nil)

        // Matched Nights, dose detail and the Lab's buttons pair a dose with the same night (TRENDS-029, LAB-014).
        let bundle = GooseSnapshotBundle(golden: golden)
        let isoDays = days.map(\.dayIso)
        let detail = GooseLiveInputs.doseDetailInputs(
            compoundId: custom, doses: doses, isoDays: isoDays,
            resolved: Dictionary(uniqueKeysWithValues: isoDays.map { ($0, GooseDayMetrics(hrvMs: 50)) }), zone: zone)
        #expect(zip(isoDays, detail.doseTaken).filter { $0.1 == true }.map(\.0) == calendarDays)
        #expect(TrialDayPairing.doseDay(ofNight: "2026-03-04") == "2026-03-03")
        let exposure = ExposurePhysiologyModel(trends: bundle.trends, days: 21, compounds: history.compounds, roles: history.roles, calibrated: true)
        let evening = GooseDoseRecord(id: "e", compoundId: "melatonin_ir", amount: 1, unit: .mg,
                                      takenAtEpochSec: exposure.startDay.plusDays(4).atStartOfDay(.utc) + 21 * 3_600)
        let matched = MatchedNightsReading(model: exposure, compoundId: "melatonin_ir", doses: [evening], zone: .utc, calibration: history.calibration)
        // The night after it is exposed; that night and the one after leave the other side.
        #expect(matched.exposedNights == 1 && matched.matchedNights == exposure.count - 2)
        // A rest or sick night is in neither cohort and is counted; with those days unread no night is split.
        let sick = exposure.startDay.plusDays(9).description
        let fewer = MatchedNightsReading(model: exposure, compoundId: "melatonin_ir", doses: [evening], zone: .utc,
                                         calibration: history.calibration, leavingOut: [sick])
        #expect(fewer.matchedNights == exposure.count - 3 && fewer.leftOutNights == 1)
        #expect(fewer.cohortText.hasSuffix(" · 1 rest or sick day left out"))
        let unread = MatchedNightsReading(model: exposure, compoundId: "melatonin_ir", doses: [evening], zone: .utc,
                                          calibration: history.calibration, leavingOut: nil)
        #expect(unread.status == .notLoaded && unread.cohortText == "Not loaded" && unread.rows.isEmpty)
        #expect(customReading.latest?.night.description == "2026-03-08")
        // Any other id still answers, abstaining with its own count.
        #expect(customHistory.aligned("never_logged_anything").isAbstained)
    }

    // MARK: - Bloodwork pairs a delta with the exposure between draws

    @Test func bloodworkPairsTheDeltaWithInterDrawExposure() throws {
        let golden = try fixture("02_sparse_90d_gaps_missing_spo2")
        let history = TrendsHistory(golden: golden)
        let summary = try #require(history.biomarkerDeltas.first)
        #expect(history.biomarkerDeltas.count == 1)
        let reading = BloodworkReading(summary: summary, history: history)
        #expect(reading.datesText == "\(GooseFormat.isoDay("2025-12-01")) → \(GooseFormat.isoDay("2026-03-01"))")
        #expect(reading.deltaText.hasPrefix("\u{2212}0.30 %"))
        #expect(reading.exposureBadges.contains { $0.hasPrefix("Evening magnesium") })
        #expect(reading.scale != nil)
    }

    // MARK: - Words

    static let trendsAndDetailFiles = [
        "ios/GooseiOS/Screens/Trends/TrendsScreen.swift", "ios/GooseiOS/Screens/Trends/TrendsSupport.swift",
        "ios/GooseiOS/Screens/Trends/ExposurePhysiologyModel.swift", "ios/GooseiOS/Screens/Trends/ExposurePhysiologyCard.swift",
        "ios/GooseiOS/Screens/Trends/AlignedNightsCard.swift", "ios/GooseiOS/Screens/Trends/AlignedNightsCompound.swift",
        "ios/GooseiOS/Screens/Trends/AlignedNightsMath.swift", "ios/GooseiOS/Screens/Trends/MatchedNightsCard.swift",
        "ios/GooseiOS/Screens/Trends/ProgramRollupsCard.swift", "ios/GooseiOS/Screens/Trends/BloodworkExposureCard.swift",
        "ios/GooseiOS/Screens/Trends/TrendsCompoundColors.swift", "ios/GooseiOS/Screens/Trends/TrendsExposureStrip.swift",
        "ios/GooseiOS/Screens/Trends/TrendsHistory.swift", "core/GoosePresentation/Sources/GooseScreens/MetricPage.swift",
        "ios/GooseiOS/Screens/Instruments/RegimeShiftDetailScreen.swift",
        "core/GoosePresentation/Sources/GooseScreens/TrendsPage.swift",
        "core/GoosePresentation/Sources/GooseScreens/RegimePage.swift",
        "core/GoosePresentation/Sources/GooseScreens/AlignedNightsPage.swift",
        "core/GoosePresentation/Sources/GooseScreens/DeltasPage.swift",
        "core/GoosePresentation/Sources/GooseScreens/DoseWeekPage.swift",
        "core/GoosePresentation/Sources/GooseScreens/LevelsPage.swift",
        "ios/GooseiOS/Screens/Doses/DosesScreen.swift", "ios/GooseiOS/Screens/Instruments/AlignedNightsDetailScreen.swift",
        "ios/GooseiOS/Screens/Instruments/NightBreakdownScreen.swift", "ios/GooseiOS/Screens/Recovery/RecoveryDetailScreen.swift",
        "ios/GooseiOS/Screens/Recovery/StressAndBreatheScreen.swift", "core/GoosePresentation/Sources/GooseScreens/MonitorPage.swift",
        "ios/GooseiOS/Screens/Sleep/SleepHistoryAndPlannerScreen.swift", "ios/GooseiOS/Screens/Strain/StrainAndWorkoutsScreen.swift",
    ]

    static func literals(_ source: String) -> [String] {
        let regex = try? NSRegularExpression(pattern: #""(?:[^"\\\n]|\\.)*""#)
        return regex?.matches(in: source, range: NSRange(source.startIndex..., in: source))
            .compactMap { Range($0.range, in: source).map { String(source[$0]) } } ?? []
    }

    @Test func noPeltAndNoWhatIfInAnyTrendsString() throws {
        for file in Self.trendsAndDetailFiles {
            let source = try String(contentsOf: RepoFiles.url(file), encoding: .utf8)
            for literal in Self.literals(source) {
                #expect(!literal.contains("PELT"), "\(file): \(literal)")
                #expect(!literal.localizedCaseInsensitiveContains("What-If"), "\(file): \(literal)")
                #expect(!literal.localizedCaseInsensitiveContains("What if"), "\(file): \(literal)")
            }
        }
        // Negative control: the same scan catches both.
        #expect(Self.literals(#"Text("PELT · 2 shifts") + Text("What-If")"#).count == 2)
    }

    @Test func secondaryScreensDrawOnTheCompositeEngine() throws {
        let golden = try fixture("05_late_night_0215_log")
        let bundle = GooseSnapshotBundle(golden: golden)
        let roles = TrendsCompoundColors.assign(TrendsHistory.compoundIds(golden: golden), slots: bundle.compoundSlots)
        let overlay = DosesOverlayScreen.spec(bundle: bundle, window: .hours24, roles: roles, hidden: [])
        if let ribbon = overlay.lanes.first(where: { $0.id == "exposure" }) {
            for lane in ribbon.plot.lanes { #expect(lane.tint == TrendsCompoundColors.role(lane.samples.first?.source ?? "", in: roles)) }
        }
        // WorkoutRow.strain is stored as 0–100 Effort and converted via GooseLiveInputs.whoopStrain(fromEffort:) to 0–21.
        func workout(_ effort: Double) -> WorkoutRow {
            WorkoutRow(startTs: 0, endTs: 60, sport: "Run", source: "x", durationS: 60, energyKcal: nil, avgHr: nil, maxHr: nil,
                       strain: effort, distanceM: nil, zonesJSON: nil, notes: nil, steps: nil)
        }
        #expect(abs((StrainAndWorkoutsScreen.validStrain(workout(34)) ?? -1) - 7.14) < 0.001)
        #expect(abs((StrainAndWorkoutsScreen.validStrain(workout(100)) ?? -1) - 21.0) < 0.001)
        #expect(abs((StrainAndWorkoutsScreen.validStrain(workout(11.4)) ?? -1) - 2.394) < 0.001)
    }
}

extension TrendsContractTests {
    @Test func sleepStepUsesDurationAndOriginalDayAfterGaps() throws {
        struct Sample: Decodable {
            struct Night: Decodable { let date: String; let asleepMin: Float }
            let earlierDays: [Night]
            let nights: [Night]
        }
        let data = try Data(contentsOf: Self.repoRoot.appendingPathComponent("spec/sample-person.json"))
        let sample = try JSONDecoder().decode(Sample.self, from: data)
        let byDay = Dictionary(uniqueKeysWithValues: (sample.earlierDays + sample.nights).map { ($0.date, $0.asleepMin) })
        let start = try #require(PkLocalDate(iso: "2026-09-24"))
        let minutes = (0..<90).map { byDay[start.plusDays(Int64($0)).description] ?? .nan }
        let series = GooseRegimeSeries(lane: .sleep, method: nil, days: 90, startDayIso: start.description, values: minutes)
        let plot = series.plot(shifts: GooseRegimeReading.findings([series]).map(\.shift))
        #expect(plot.labels.last == "7h 40m")
        #expect(plot.values[19] == nil && plot.labels[19] == GooseFormat.missing)
        #expect(plot.guides.count == 1)
        let step = try #require(plot.guides.first)
        #expect(step.index == 41 && step.label == "4 Nov")
        #expect(plot.values[step.index - 1] == 393 && plot.values[step.index] == 438)
    }

    @Test func doseMorningsRespectTheSelectedWindowAndExposureKeepsItsOwnAxis() async throws {
        let end = try #require(PkLocalDate(iso: "2026-03-08"))
        let id = "melatonin_ir"
        let days = (0..<90).map { index in
            TrendsInputs.Day(dayIso: end.plusDays(Int64(index - 89)).description, hrvMs: 35, restingHrBpm: 56)
        }
        // 02:15 still belongs to the previous logical day. Offset 20 must be included, offset 21 must not.
        let doses = [0, 20, 21, 89].map { offset in
            GooseDoseRecord(id: "early-\(offset)", compoundId: id, amount: 1, unit: .mg,
                            takenAtEpochSec: end.plusDays(-Int64(offset)).atStartOfDay(.utc) + 8_100)
        }
        let input = TrendsInputs(zone: .utc, endDayIso: end.description, days: days, doses: doses)
        let snapshot = try TrendsSnapshot.build(input)
        let short = try await trends(.init(input: input, snapshot: snapshot, window: .short, compoundId: id))
        let long = try await trends(.init(input: input, snapshot: snapshot, window: .long, compoundId: id))
        #expect(short.alignment?.eventCount == 2)
        #expect(short.alignment?.isAbstained == true)
        #expect(short.alignment?.hrvDeltaMs == nil)
        #expect(long.alignment?.eventCount == 4)
        let sparse = try #require(short.alignment)
        #expect(AlignedNightsDetailScreen.alignmentPlot(sparse, showRhr: false) == nil)
        let alignment = try #require(long.alignment)
        for showRhr in [false, true] {
            let plot = try #require(AlignedNightsDetailScreen.alignmentPlot(alignment, showRhr: showRhr))
            #expect(plot.guides.count == 1)
            let guide = try #require(plot.guides.first)
            #expect(guide.label == "Night 0" && guide.index == 2)
            #expect(alignment.nights[guide.index].offset == 0)
            #expect(plot.values[guide.index] == (showRhr ? 56.0 : 35.0))
        }
        #expect(short.compoundId == long.compoundId)
        #expect(short.lanes.allSatisfy { $0.values.values.count == 21 })
        #expect(long.lanes.allSatisfy { $0.values.values.count == 90 })
        for span in [ExposureSpan.month, .quarter] {
            let exposure = try await levelsAgainstMeasurements(.init(input: input, window: span, compoundId: id))
            #expect(exposure.summary?.days.count == span.rawValue)
            #expect(exposure.compoundId == long.compoundId)
        }
        let week = try await nightsAfterDoses(.init(input: input, window: .week, compoundId: id))
        #expect(week.entries.count == 7)
        #expect(week.entries[5].doses.map(\.id) == ["early-0"])
        #expect(week.entries[5].outcome?.restingHrBpm == 56)
        #expect(week.entries[6].pending && week.entries[6].outcome == nil)
    }

    @Test func excludedOpenAndUnreadMorningsCannotBecomeMeasurements() async throws {
        let end = try #require(PkLocalDate(iso: "2026-03-08"))
        var open = TrendsInputs.Day(dayIso: end.description, hrvMs: 50)
        open.nightIsOpen = true
        let rest = TrendsInputs.Day(dayIso: end.plusDays(-1).description, hrvMs: 40)
        var input = TrendsInputs(zone: .utc, endDayIso: end.description, days: [rest, open])
        input.daysLeftOut = [rest.dayIso]
        let week = try await nightsAfterDoses(.init(input: input, window: .week, compoundId: nil))
        #expect(week.entries[4].excluded)
        #expect(week.entries[5].pending)
        #expect(week.entries.allSatisfy { $0.outcome == nil })
        input.daysLeftOutUnread = true
        let snapshot = try TrendsSnapshot.build(input)
        let query = TrendsQuery(input: input, snapshot: snapshot, window: .long, compoundId: "melatonin_ir")
        let read = try await nightComparisons(.init(selection: query))
        #expect(!read.selection.comparisonsAvailable)
        #expect(read.series.isEmpty && read.changes.isEmpty)
        #expect(read.selection.alignment?.leftOut == nil)
        input.endDayIso = rest.dayIso
        do {
            _ = try await trends(.init(input: input, snapshot: snapshot, window: .short, compoundId: nil))
            Issue.record("A stale anchor was published as the selected day")
        } catch let error as GooseSnapshotError {
            #expect(error == .invalid("Trends anchor"))
        }
    }
}
