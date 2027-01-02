import Foundation
import GooseAppState
import GooseBiohack
import SwiftUI
import Testing
import UIKit
import WhoopStore
@testable import GooseiOS

/// The seams between Core and the iOS screens: plain-word regime shifts, one exact palette colour per compound across Core-14 plots, meters and
/// markers (12 compounds stay 12 colours), the live Program Rollup / Bloodwork × Exposure wiring, and dose-derived
/// behaviours read from one Swift Core engine on live, sample and golden bundles alike.
@MainActor
@Suite struct CoreSeamContractTests {
    private static var repoRoot: URL {
        var root = URL(fileURLWithPath: #filePath)
        for _ in 0..<3 { root.deleteLastPathComponent() }
        return root
    }

    private func fixture(_ id: String) throws -> GooseGoldenSnapshot {
        try GooseGoldenFixtureBoot.load(Self.repoRoot.appendingPathComponent("spec/golden-snapshots/\(id).json").path)
    }

    // MARK: - Seam 2: no PELT jargon

    @Test func regimeShiftsSpeakPlainPractitionerWords() throws {
        #expect(!RegimeShiftDetailScreen.method.localizedCaseInsensitiveContains("PELT"))
        #expect(RegimeShiftDetailScreen.method.contains("trend change"))

        // Positive: supply an older and recent 14-day window with a clear upward change (52 ms -> 68 ms).
        let upwardValues = Array(repeating: Float(52), count: 14) + Array(repeating: Float(68), count: 14)
        let upwardSeries = GooseRegimeSeries(
            lane: .hrv,
            method: .rmssd,
            days: 28,
            startDayIso: "2026-11-25",
            values: upwardValues
        )
        let upwardFindings = GooseRegimeReading.findings([upwardSeries])
        let finding = try #require(upwardFindings.first)
        #expect(upwardFindings.count == 1)
        #expect(finding.isUp)
        #expect(finding.headline == "HRV · RMSSD shifted up")
        #expect(finding.preText == "52 ms")
        #expect(finding.postText == "68 ms")
        #expect(finding.changeText == "+16 ms")
        #expect(!finding.headline.localizedCaseInsensitiveContains("PELT"))
        #expect(!finding.summary.localizedCaseInsensitiveContains("PELT"))

        let upwardHost = UIHostingController(
            rootView: VStack(alignment: .leading) {
                RegimeShiftContent(series: [upwardSeries], findings: upwardFindings)
                Text(RegimeShiftDetailScreen.method)
            }
            .environment(\.gooseTheme, .standard)
        )
        upwardHost.loadViewIfNeeded()
        upwardHost.view.frame = CGRect(x: 0, y: 0, width: 390, height: 844)
        upwardHost.view.layoutIfNeeded()
        let upwardImage = UIGraphicsImageRenderer(bounds: upwardHost.view.bounds).image { _ in
            _ = upwardHost.view.drawHierarchy(in: upwardHost.view.bounds, afterScreenUpdates: true)
        }
        #expect(upwardImage.size == CGSize(width: 390, height: 844))

        // Negative control: equal older and recent windows produce zero findings and no invented direction.
        let equalValues = Array(repeating: Float(60), count: 28)
        let equalSeries = GooseRegimeSeries(
            lane: .hrv,
            method: .rmssd,
            days: 28,
            startDayIso: "2026-11-25",
            values: equalValues
        )
        let equalFindings = GooseRegimeReading.findings([equalSeries])
        #expect(equalFindings.isEmpty)

        let equalHost = UIHostingController(
            rootView: RegimeShiftContent(series: [equalSeries], findings: equalFindings)
                .environment(\.gooseTheme, .standard)
        )
        equalHost.loadViewIfNeeded()
        equalHost.view.frame = CGRect(x: 0, y: 0, width: 390, height: 420)
        equalHost.view.layoutIfNeeded()
        let equalImage = UIGraphicsImageRenderer(bounds: equalHost.view.bounds).image { _ in
            _ = equalHost.view.drawHierarchy(in: equalHost.view.bounds, afterScreenUpdates: true)
        }
        #expect(equalImage.size == CGSize(width: 390, height: 420))
    }

    // MARK: - Seam 3: one place per compound, one colour on every door

    @Test func aTintPaintsItsExactPaletteSlotInEveryTheme() {
        for theme in [GooseSwiftUITheme.standard, GooseSwiftUITheme(pureOled: true, highContrast: false),
                      GooseSwiftUITheme(pureOled: false, highContrast: true)] {
            let palette = theme.roles.compoundPalette
            for slot in 0..<palette.count {
                #expect(theme.compoundRGBA(slot: slot) == palette[slot])
                #expect(theme.compoundRGBA(slot: slot + palette.count) == palette[slot])
            }
            #expect(theme.compoundRGBA(slot: nil) == nil)
            // No slot: the role, exactly as before.
            #expect(theme.color(.signalSleep, compoundSlot: nil) == theme.color(.signalSleep))
            #expect(theme.color(GooseSeriesTint(role: .signalSleep, compoundSlot: 3)) == Color(goose: palette[3]))
        }
        let lane = PlotSpec.Lane(samples: [], tint: GooseSeriesTint(role: .stageDeep, compoundSlot: 7))
        #expect(lane.signal == .stageDeep && lane.compoundSlot == 7 && lane.tint.compoundSlot == 7)
        let marker = PlotSpec.VerticalMarker(epochMs: 0, tint: GooseSeriesTint(role: .stageDeep, compoundSlot: 7))
        #expect(marker.compoundSlot == 7 && marker.signal == .stageDeep)
        let meter = MeterSpec(mode: .led, samples: [1], signal: .stageDeep, compoundSlot: 7, spoken: "x")
        #expect(meter.compoundSlot == 7)
    }

    @Test func journalAndTrendsPaintEachCompoundInThePlaceTodayPaintsIt() throws {
        let golden = try fixture("01_twelve_simultaneous_multi_route")
        let bundle = GooseSnapshotBundle(golden: golden)
        let ids = TrendsHistory.compoundIds(golden: golden)
        #expect(ids.count == 12)

        // Canonical fixture place map: 11 kinetic compounds hold 11 distinct slots (0..<11) across Today's channels,
        // Substances' rivers, PK overlay lanes, and `bundle.compoundSlots`, independent of the 4 repeated display hues
        // and the 4-curve `GooseLevelChoice.most` cap. Non-kinetic `magnesium_glycinate` takes no place.
        let channelSlots = Dictionary(uniqueKeysWithValues: golden.today.channels.map {
            (TrendsCompoundColors.key($0.compoundId), $0.slot)
        })
        #expect(channelSlots.count == 11 && Set(channelSlots.values) == Set(0..<11))
        #expect(bundle.compoundSlots == channelSlots)
        #expect(bundle.compoundSlots["magnesium_glycinate"] == nil)
        #expect(GooseCompoundTints.tint("magnesium_glycinate", slots: bundle.compoundSlots) == GooseCompoundTints.unplaced)
        #expect(RecoveryBoard.mark("magnesium_glycinate", bundle) == .noCurve)
        for river in golden.substances.rivers {
            let id = TrendsCompoundColors.key(river.compoundId)
            #expect(river.slot == channelSlots[id], "\(id)")
        }
        for overlayLane in golden.pkOverlay.lanes {
            let id = TrendsCompoundColors.key(overlayLane.compoundId)
            #expect(overlayLane.slot == channelSlots[id], "\(id)")
        }

        // Door 2: the lane of a compound and its curve have one mark, the compound's place. No two on one plot share a colour.
        let page = JournalDoses(bundle, chosen: nil)
        for lane in page.lanes(atBed: nil) {
            #expect(lane.mark == RecoveryBoard.mark(lane.id, bundle), "\(lane.id)")
            if let level = lane.level { #expect(level.curve.mark == lane.mark, "\(lane.id)") }
            if bundle.compounds.spec(lane.id).map(GoosePkSampling.isDrawn) == true {
                #expect(lane.mark == channelSlots[lane.id].map(GooseMark.place), "\(lane.id)")
            }
            #expect(JournalPage.role(lane.id, slots: bundle.compoundSlots).compoundSlot == channelSlots[lane.id], "\(lane.id)")
        }
        let drawn = page.plot(page.levels).curves
        #expect(drawn.count == page.drawnCount && drawn.count <= GooseLevelChoice.most)
        #expect(page.inPlot.count == page.levels.all.filter(\.isOnPlot).count, "every curve is drawn or named")

        // Door 3: the Trends ribbon draws every compound with a curve (11; magnesium has no kinetic model), each
        // in the exact slot Door 2 and Today use, keeping all 11 distinct `compoundSlot` identities.
        let history = TrendsHistory(golden: golden)
        #expect(Set(history.compounds.compactMap { history.roles[$0]?.compoundSlot }) == Set(0..<11))
        #expect(TrendsCompoundColors.role("magnesium_glycinate", in: history.roles) == GooseCompoundTints.unplaced)
        #expect(TrendsCompoundColors.assign(history.compounds.reversed(), slots: bundle.compoundSlots) == history.roles)
        let model = ExposurePhysiologyModel(trends: golden.trends, days: 21, compounds: history.compounds,
                                            roles: history.roles, calibrated: history.calibration.isCalibrated)
        #expect(model.exposure.count == 11)
        let ribbon = try #require(model.exposurePlot(hidden: []))
        #expect(ribbon.lanes.count == 11)
        #expect(Set(ribbon.lanes.compactMap(\.compoundSlot)).count == 11)
        #expect(Set(ribbon.lanes.compactMap(\.compoundSlot)) == Set(0..<11))
        let ribbonIds = ribbon.lanes.map { TrendsCompoundColors.key($0.seriesId ?? $0.samples.first?.source ?? "") }
        #expect(Set(ribbonIds) == Set(channelSlots.keys))
        for (index, series) in model.exposure.enumerated() {
            let id = TrendsCompoundColors.key(series.compoundId)
            let expectedSlot = try #require(channelSlots[id], "\(id)")
            let expectedTint = GooseCompoundTints.tint(slot: expectedSlot)
            #expect(series.role == expectedTint, "\(id)")
            #expect(series.role == JournalPage.role(id, slots: bundle.compoundSlots), "\(id)")
            #expect(ribbon.lanes[index].seriesId == id && ribbon.lanes[index].compoundSlot == expectedSlot, "\(id)")
        }
        // The Doses overlay (Door 3's "Exposure Overlay") keeps all 11 active 24h lanes in the same shared projection.
        let overlay = DosesOverlayScreen.spec(bundle: bundle, window: .hours24, roles: history.roles, hidden: [])
        let exposure = try #require(overlay.lanes.first(where: { $0.id == "exposure" }))
        #expect(exposure.plot.lanes.count == 11)
        #expect(Set(exposure.plot.lanes.compactMap(\.compoundSlot)) == Set(0..<11))
        for lane in exposure.plot.lanes {
            let id = TrendsCompoundColors.key(lane.samples.first?.source ?? "")
            #expect(lane.compoundSlot == channelSlots[id], "\(id)")
            #expect(lane.compoundSlot == JournalPage.role(id, slots: bundle.compoundSlots).compoundSlot, "\(id)")
        }
    }

    @Test func aCompoundTakesItsPlaceAndOneWithoutAPlaceTakesNoColour() {
        let tints = GooseCompoundTints.assign(["a_custom", "caffeine"], slots: ["caffeine": 4])
        #expect(tints["caffeine"]?.compoundSlot == 4)
        #expect(tints["a_custom"] == GooseCompoundTints.unplaced && GooseCompoundTints.unplaced.compoundSlot == nil)
    }

    // MARK: - Seam 4: live program rollups, lab deltas, stages

    private static let gmt = TimeZone(identifier: "UTC")!

    private static func day(_ iso: String, _ offset: Int) -> String {
        PkLocalDate(iso: iso)!.plusDays(Int64(offset)).description
    }

    @Test func liveReadsRollProgramsUpWithWeightStagesAndLabDeltas() throws {
        let today = "2026-03-20"
        let program = try ProgramRecord(id: "prog-live", title: "Evening magnesium", kind: .stack,
                                        startDayIso: "2026-03-06")
        var resolved: [String: GooseDayMetrics] = [:]
        var stages: [String: GooseLiveInputs.NightStages] = [:]
        var weights: [BodyWeightDaySample] = []
        for offset in -30...0 {
            let iso = Self.day(today, offset)
            let onProgram = iso >= program.startDayIso
            resolved[iso] = GooseDayMetrics(recoveryPct: onProgram ? 70 : 60, sleepMinutes: 420,
                                            hrvMs: onProgram ? 55 : 50, restingHrBpm: onProgram ? 52 : 55)
            stages[iso] = .init(deepMin: onProgram ? 90 : 80, remMin: 100)
            weights.append(BodyWeightDaySample(dayIso: iso, weightKg: onProgram ? 78 : 80))
        }
        let lab = BiomarkerIntervalSummary(markerKey: "ferritin", displayName: "Ferritin", unit: "ng/mL",
                                           latestDate: today, latestValue: 90, latestBand: "OPTIMAL",
                                           activeProgramIds: ["prog-live"])
        var reads = GooseLiveInputs.Reads(now: Date(timeIntervalSince1970: 1_773_964_800), timeZone: Self.gmt,
                                          doses: [], schedules: [], food: [], metrics: [], resolved: resolved)
        reads.responses = GooseLiveInputs.ResponseReads(programs: [program], bodyWeights: weights, stages: stages)
        reads.biomarkerDeltas = [lab]

        let rollups = GooseLiveInputs.programRollups(reads, resolved: resolved, endDay: PkLocalDate(iso: today)!)
        let rollup = try #require(rollups.first)
        #expect(rollups.count == 1 && rollup.programId == "prog-live")
        #expect(rollup.bodyWeightDeltaKg.map { abs($0 + 2) < 1e-9 } == true, "\(String(describing: rollup.bodyWeightDeltaKg))")
        #expect(!rollup.hrvDelta.isAbstained && !rollup.rhrDelta.isAbstained && !rollup.deepDelta.isAbstained)
        #expect(rollup.biomarkerDeltas == [lab])
        // The same rollup the Door 3 card reads, never a stub.
        let reading = ProgramRollupReading(rollup: rollup)
        #expect(reading.weightDeltaText.hasPrefix("\u{2212}2"))

        // No programs: no rollups, nothing invented.
        reads.responses.programs = []
        #expect(GooseLiveInputs.programRollups(reads, resolved: resolved, endDay: PkLocalDate(iso: today)!).isEmpty)

        // The lab deltas ride into the live Trends snapshot, where Bloodwork × Exposure reads them.
        #expect(GooseLiveInputs.make(reads).trends.biomarkerDeltas == [lab])
    }

    @Test func liveLabRowsBecomeIntervalDeltas() throws {
        let rows = [
            LabMarkerRow(id: "f1", deviceId: WhoopStore.labBookSourceId, markerKey: "ferritin", category: "blood_panel",
                         day: "2026-01-10", takenAt: 1_768_003_200, value: 60, valueText: nil, unit: "ng/mL",
                         source: "lab-book", note: nil, referenceText: nil),
            LabMarkerRow(id: "f2", deviceId: WhoopStore.labBookSourceId, markerKey: "ferritin", category: "blood_panel",
                         day: "2026-03-10", takenAt: 1_773_100_800, value: 90, valueText: nil, unit: "ng/mL",
                         source: "lab-book", note: nil, referenceText: nil),
            LabMarkerRow(id: "x", deviceId: WhoopStore.labBookSourceId, markerKey: "ferritin", category: "blood_panel",
                         day: "2026-03-11", takenAt: 1_773_187_200, value: nil, valueText: nil, unit: "ng/mL",
                         source: "lab-book", note: nil, referenceText: nil),
        ]
        let inputs = rows.compactMap(GooseLiveInputs.labMarker)
        #expect(inputs.count == 2)
        let deltas = try GooseLiveInputs.biomarkerDeltas(GooseLiveInputs.ResponseReads(labMarkers: inputs),
                                                         specs: PkCompoundCatalog.all, timeZone: Self.gmt)
        let ferritin = try #require(deltas.first { $0.markerKey == "ferritin" })
        #expect(ferritin.previousValue == 60 && ferritin.latestValue == 90)
        #expect(try GooseLiveInputs.biomarkerDeltas(.init(), specs: [], timeZone: Self.gmt).isEmpty)
    }

    @Test func nightStagesTakeTheFirstSourceThatStagedTheNight() {
        func metric(_ day: String, deep: Double?, rem: Double?) -> DailyMetric {
            DailyMetric(day: day, totalSleepMin: 420, efficiency: nil, deepMin: deep, remMin: rem, lightMin: nil,
                        disturbances: nil, restingHr: nil, avgHrv: nil, recovery: nil, strain: nil, exerciseCount: nil)
        }
        let stages = GooseLiveInputs.nightStages([
            (id: "strap", rows: [metric("2026-03-01", deep: 90, rem: 100), metric("2026-03-02", deep: nil, rem: nil)]),
            (id: "apple-health", rows: [metric("2026-03-01", deep: 10, rem: 10), metric("2026-03-02", deep: 70, rem: nil)]),
        ])
        #expect(stages["2026-03-01"] == .init(deepMin: 90, remMin: 100))
        #expect(stages["2026-03-02"] == .init(deepMin: 70, remMin: nil))
        #expect(stages["2026-03-03"] == nil)
        // No persisted daily stress exists, so the observation carries none rather than borrowing Strain.
        let observations = GooseLiveInputs.observations(["2026-03-01": GooseDayMetrics(dayStrain: 14)], stages: stages)
        #expect(observations.first?.stressMean == nil && observations.first?.deepSleepMin == 90)
    }

    // MARK: - Seam 4: one behaviour engine for live and golden

    @Test func doseDerivedBehavioursReadTheBundlesOneSourceOfTruth() throws {
        let golden = try fixture("05_late_night_0215_log")
        let bundle = GooseSnapshotBundle(golden: golden)
        #expect(bundle.behaviourIntakes == BehaviourDoseDerivation.intakes(marks: golden.today.doseMarks))
        let zone = bundle.inputs.today.zone.pkZone
        let days = Set(golden.today.doseMarks.map {
            DoseDueSlots.logicalDay(nowSec: $0.takenAtEpochSec, zone: zone).description
        })
        for dayIso in days {
            let derived = BehaviourDoseDerivation.derive(bundle.behaviourIntakes, dayIso: dayIso, zone: zone)
            for item in derived {
                // A dose mark has a time and no amount: the row prints the time, never an invented amount.
                #expect(!item.detail(timeZone: bundle.timeZone).contains("mg"))
            }
        }
        // The program rollups ride on the bundle the same way, so Door 2 and Door 3 read one list.
        #expect(bundle.programRollups == golden.programRollups)
    }
}
