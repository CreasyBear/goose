import Foundation
@testable import GooseAppState
import GooseBiohack
import Testing

/// The nine files under `v4/` are written by hand, and `NOOP_UPDATE_GOLDEN_SNAPSHOTS=1` changes none of them. A field that a type gets has to be
/// added to each, with the value that the file's own vials, programs and doses give it.
@Suite struct V4SnapshotContractTests {
    nonisolated static var v4Directory: URL {
        GoldenSnapshotFixtureTests.directory.appendingPathComponent("v4")
    }

    private static let allV4Fixtures = [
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

    @Test(arguments: allV4Fixtures)
    func everyV4FixtureDecodesStrictlyAndRoundTrips(name: String) throws {
        let url = Self.v4Directory.appendingPathComponent("\(name).json")
        let json = try String(contentsOf: url, encoding: .utf8)
        let snapshot = try GooseGoldenSnapshotV4.decodeStrict(json)
        #expect(snapshot.schemaVersion == 4)
        #expect(snapshot.fixtureId == name)
        #expect(snapshot.today.membership.sampledChannelIds.count <= 12)
        #expect(snapshot.today.membership.ringedIds.count <= 2)
        #expect(
            snapshot.today.membership.eligibleDrawableIds.count
                == snapshot.today.membership.sampledChannelIds.count + snapshot.today.membership.omittedChannelIds.count
        )
    }

    @Test func fixture08ProvesPreTruncation15OnBoardOverflow() throws {
        let json = try String(contentsOf: Self.v4Directory.appendingPathComponent("08_channel_overflow_18c.json"), encoding: .utf8)
        let snap = try GooseGoldenSnapshotV4.decodeStrict(json)
        let m = snap.today.membership
        #expect(m.eligibleDrawableIds.count == 15)
        #expect(m.onBoardIds.count == 15)
        #expect(m.sampledChannelIds.count == 12)
        #expect(m.omittedChannelIds == ["semaglutide_sc", "l_theanine", "ashwagandha"])
        #expect(m.ringedIds == ["bpc_157", "semaglutide_oral"])
        #expect(m.intakeOnlyIds == ["creatine_monohydrate", "magnesium_glycinate", "vitamin_d3"])
        #expect(m.eligibleDrawableIds.count + m.intakeOnlyIds.count == 18)
        #expect(m.headlineSummary == "15 on board · 2 ringed · 3 omitted")
    }

    @Test func fixture07CoversDenseMixedModelsAndHonestSuppression() throws {
        let json = try String(contentsOf: Self.v4Directory.appendingPathComponent("07_dense_mixed_models.json"), encoding: .utf8)
        let snap = try GooseGoldenSnapshotV4.decodeStrict(json)
        #expect(snap.biologicalDay == "2026-12-20")
        #expect(snap.timeZoneId == "Australia/Perth")
        #expect(snap.bodyWeightKg == 78.5)
        #expect(snap.bodySex == "male")

        let melEr = try #require(snap.doseDetails.first { $0.compoundId == "melatonin_er" })
        #expect(melEr.kde == nil)
        #expect(melEr.byAdjustedP == nil)
        let tab = try #require(melEr.tabs.first)
        #expect(!tab.isCalibrated)
        #expect(tab.progressLabel == "BUILDING 8/14")
        #expect(tab.meanDiff == nil)
        #expect(tab.adjustedCiLow == nil)
        #expect(tab.adjustedCiHigh == nil)
        #expect(tab.rawP == nil)
        #expect(tab.holmP == nil)

        let caf = try #require(snap.doseDetails.first { $0.compoundId == "caffeine" })
        #expect(caf.tabs.first?.isCalibrated == true)
        #expect(caf.tabs.first?.progressLabel == "CALIBRATED 68/14")

        let bench = try #require(snap.vialBench)
        let activeLot = try #require(bench.lots.first { $0.id == "lot_bpc_active_2rem" })
        #expect(activeLot.isActiveDraw && activeLot.isLow && !activeLot.isExpired)
        #expect(activeLot.u100UnitsPerDose == 5.0)
        let expiredLot = try #require(bench.lots.first { $0.id == "lot_bpc_expired_dec15" })
        #expect(!expiredLot.isActiveDraw && expiredLot.isExpired)

        let bpcRing = try #require(bench.siteRings.first { $0.compoundId == "bpc_157" })
        #expect(bpcRing.recommendedSite == .leftQuad)
        #expect(bpcRing.isCooldownSatisfied == true)

        let overdue = try #require(snap.today.dueGroups.first { $0.id == "recipe:recipe_overdue_am" })
        #expect(overdue.items.count == 5)

        let hrv90 = try #require(snap.trends.series.first { $0.metric == .hrv && $0.days == 90 })
        #expect(hrv90.measuredMask.count == 90)
        #expect(hrv90.scoredDays == 88)
        #expect(hrv90.measuredMask[26] == false) // 2026-10-18
        #expect(hrv90.measuredMask[58] == false) // 2026-11-19

        // Smooth non-plateau 90d trajectories across all 5 series
        for metric in GooseTrendMetric.allCases {
            let s90 = try #require(snap.trends.series.first { $0.metric == metric && $0.days == 90 })
            let finite = s90.values.values.filter(\.isFinite)
            #expect(Set(finite).count > 10, "\(metric.rawValue) should not be a flat plateau")
            #expect(s90.measuredMask[26] == false) // 2026-10-18
            #expect(s90.measuredMask[58] == false) // 2026-11-19
        }
        let rec90 = try #require(snap.trends.series.first { $0.metric == .recovery && $0.days == 90 })
        #expect(rec90.scoredDays == 87)
        #expect(rec90.measuredMask[89] == false) // open Dec 20 night
        let slp90 = try #require(snap.trends.series.first { $0.metric == .sleep && $0.days == 90 })
        #expect(slp90.scoredDays == 87)
        #expect(slp90.measuredMask[89] == false) // open Dec 20 night

        // SpO2 5th biometric lane (non-null, ~98%, matching Oct 18 & Nov 19 gaps)
        let spo2Lanes = try #require(snap.trends.spo2Lanes)
        let spo2_90 = try #require(spo2Lanes.first { $0.days == 90 })
        #expect(spo2_90.scoredDays == 87)
        #expect(spo2_90.measuredMask[26] == false)
        #expect(spo2_90.measuredMask[58] == false)
        #expect(spo2_90.measuredMask[89] == false)
        let spo2Finite = spo2_90.values.values.filter(\.isFinite)
        let spo2Mean = spo2Finite.reduce(0, +) / Float(spo2Finite.count)
        #expect(spo2Mean > 97.0 && spo2Mean < 99.0)
        #expect(snap.trends.spo2Summary != nil)

        // Open-night honesty guard: sleepMinutes == nil suppresses bedtime caffeine readout
        #expect(snap.today.isOpenNight)
        #expect(snap.today.metrics.sleepMinutes == nil)
        #expect(snap.today.caffeine.atBedtimeMg == 65.489)
        #expect(snap.today.bedtimeCaffeineModelledMg == 65.489)
        #expect(snap.today.bedtimeCaffeineMgHonest == nil)
        #expect(snap.today.bedtimeCaffeineReadout == "— mg")
        #expect(snap.today.bedtimeCaffeineCutoffLabel == "Unscored @ cutoff")

        // PK Overlay (90d coverage, 4 canonical lanes, honest Dec 14 missed SC dip)
        #expect(snap.pkOverlay.epochsSec.count == 90)
        #expect(snap.pkOverlay.lanes.count == 4)
        let overlayIds = Set(snap.pkOverlay.lanes.map(\.compoundId))
        #expect(overlayIds == ["semaglutide_sc", "bpc_157", "caffeine", "melatonin_er"])
        for lane in snap.pkOverlay.lanes {
            #expect(lane.percentOfPeak.count == snap.pkOverlay.epochsSec.count)
            #expect(lane.percentOfPeak.allSatisfy { $0 >= 0.0 && $0 <= 100.0 })
            #expect(lane.peakCanonical > 0)
        }
        let semaLane = try #require(snap.pkOverlay.lanes.first { $0.compoundId == "semaglutide_sc" })
        #expect(semaLane.percentOfPeak[89] < semaLane.percentOfPeak[83]) // Dec 20 < Dec 14 missed
        #expect(semaLane.percentOfPeak[83] < semaLane.percentOfPeak[79]) // Dec 14 < Dec 10

        // Trends overlays populated for 21d and 90d
        #expect(snap.trends.overlays.count == 6)
        #expect(Set(snap.trends.overlays.map(\.compoundId)) == ["semaglutide_sc", "bpc_157", "caffeine"])

        // Canonical 4-draw bloodwork panel (Sep 10 - Dec 17) + deltas + pinned HLA-B27
        let drawDates = Set(snap.trends.biomarkerDraws.filter { $0.markerKey == "apob" }.map(\.date))
        #expect(drawDates == ["2026-09-10", "2026-10-15", "2026-11-19", "2026-12-17"])
        let apobLatest = try #require(snap.trends.biomarkerDraws.first { $0.markerKey == "apob" && $0.date == "2026-12-17" })
        #expect(apobLatest.value == 68.0 && apobLatest.band == .optimal)
        let hscrpLatest = try #require(snap.trends.biomarkerDraws.first { $0.markerKey == "hs_crp" && $0.date == "2026-12-17" })
        #expect(hscrpLatest.value == 2.8 && hscrpLatest.band == .outOfRange)
        let hba1cLatest = try #require(snap.trends.biomarkerDraws.first { $0.markerKey == "hba1c" && $0.date == "2026-12-17" })
        #expect(hba1cLatest.value == 5.1 && hba1cLatest.band == .optimal)
        let cortLatest = try #require(snap.trends.biomarkerDraws.first { $0.markerKey == "cortisol" && $0.date == "2026-12-17" })
        #expect(cortLatest.value == 13.0 && cortLatest.band == .standard)
        let ketones = try #require(snap.trends.biomarkerDraws.first { $0.markerKey == "urine_ketones" })
        #expect(ketones.band == .qualitative && ketones.value == nil && ketones.valueText == "NEGATIVE")

        let qual = try #require(snap.trends.biomarkerDraws.first { $0.markerKey == "hla_b27" })
        #expect(qual.band == .qualitative)
        #expect(qual.value == nil)
        #expect(qual.valueText == "Negative")

        #expect(snap.trends.biomarkerDeltas.count == 4)
        let apobDelta = try #require(snap.trends.biomarkerDeltas.first { $0.markerKey == "apob" })
        #expect(apobDelta.absoluteDelta == -28.0)
        let hba1cDelta = try #require(snap.trends.biomarkerDeltas.first { $0.markerKey == "hba1c" })
        #expect(hba1cDelta.absoluteDelta == -0.6)

        // Aligned nights populated (non-abstained, 21 scored caffeine nights)
        #expect(snap.alignedNights.count == 4)
        let cafAligned = try #require(snap.alignedNights.first { $0.compoundId == "caffeine" })
        #expect(cafAligned.eventCount == 21)
        #expect(!cafAligned.isAbstained)
        #expect(cafAligned.nights.map(\.offset) == [-2, -1, 0, 1, 2])

        // substances.inventoryLots mirrors vialBench.lots
        #expect(snap.substances.inventoryLots.count == 2)
        let invActive = try #require(snap.substances.inventoryLots.first { $0.id == "lot_bpc_active_2rem" })
        #expect(invActive.isLow && !invActive.isExpired && !invActive.isEmpty)
        let invExpired = try #require(snap.substances.inventoryLots.first { $0.id == "lot_bpc_expired_dec15" })
        #expect(invExpired.isExpired)
    }

    @Test func fixture08SharesUpgradedParityArraysAndOpenNightGuard() throws {
        let json = try String(contentsOf: Self.v4Directory.appendingPathComponent("08_channel_overflow_18c.json"), encoding: .utf8)
        let snap = try GooseGoldenSnapshotV4.decodeStrict(json)
        #expect(snap.today.isOpenNight)
        #expect(snap.today.bedtimeCaffeineReadout == "— mg")
        #expect(snap.today.caffeine.atBedtimeMg == 65.489)
        #expect(snap.today.bedtimeCaffeineModelledMg == 65.489)
        #expect(snap.pkOverlay.lanes.count == 4)
        #expect(snap.trends.overlays.count == 6)
        #expect(snap.trends.spo2Lanes?.count == 2)
        #expect(snap.trends.biomarkerDeltas.count == 4)
        #expect(snap.alignedNights.count == 4)
        #expect(snap.substances.inventoryLots.count == 2)
    }

    @Test func openNightHonestyGuardAllowsClosedNightCaffeine() {
        let ch = GooseStreamChannel(
            compoundId: "caffeine", slot: 0, weight: 1.0, peakInHistoryCanonical: 100,
            displayUnitLabel: "mg", samples: [0.5, 0.25], rawCanonicalSamples: [50, 25])
        let closedMetrics = GooseDayMetrics(sleepMinutes: 400, source: .primaryStrap)
        let membership = ChannelMembershipV4(
            eligibleDrawableIds: ["caffeine"], onBoardIds: ["caffeine"], sampledChannelIds: ["caffeine"],
            omittedChannelIds: [], ringedIds: ["caffeine"], intakeOnlyIds: [])
        let closed = TodaySnapshotV4(
            dayIso: "2026-12-19", streamWindowStartEpochSec: 0, streamWindowEndEpochSec: 86_400,
            sampleCount: 2, nowEpochSec: 3_600, bedtimeEpochSec: 68_400, metrics: closedMetrics,
            membership: membership, channels: [ch], milestones: [], doseMarks: [], sleepArc: nil,
            caffeine: TodaySnapshot.Caffeine(activeNowMg: 50, atBedtimeMg: 25),
            momentum: TodaySnapshot.Momentum(dayIso: "2026-12-19", metToday: true, streakDays: 1, metLast7: 1),
            dueCheckIns: [],
            twin: TodaySnapshot.Twin(level: 1, lifetimeXp: 0, wornDays: 0, unlockedGearMask: 0, unlockedProps: [], landmarks: []),
            dueGroups: [], activeLotAlerts: [], empiricalResponseCues: [])
        #expect(!closed.isOpenNight)
        #expect(closed.bedtimeCaffeineMgHonest == 25.0)
        #expect(closed.bedtimeCaffeineReadout == "25 mg")
        #expect(closed.bedtimeCaffeineCutoffLabel == "25 mg @ cutoff")
    }

    @Test func strictDecoderRejectsUnknownAndMissingKeys() throws {
        let json = try String(contentsOf: Self.v4Directory.appendingPathComponent("00_zero_compounds.json"), encoding: .utf8)
        let tamperedUnknown = json.replacingOccurrences(of: "\"schemaVersion\": 4,", with: "\"schemaVersion\": 4,\n  \"rogueKey\": 123,")
        #expect(throws: SnapshotTokenError.self) {
            _ = try GooseGoldenSnapshotV4.decodeStrict(tamperedUnknown)
        }
        let tamperedVersion = json.replacingOccurrences(of: "\"schemaVersion\": 4", with: "\"schemaVersion\": 3")
        #expect(throws: Error.self) {
            _ = try GooseGoldenSnapshotV4.decodeStrict(tamperedVersion)
        }
    }

    @Test func fenceTokensFailClosedOnAnyTupleMismatch() throws {
        let coreA = CoreFenceToken(storeGeneration: 1, coreStoreRevision: 10)
        let coreB = CoreFenceToken(storeGeneration: 1, coreStoreRevision: 11)
        try coreA.verify(matches: coreA)
        #expect(throws: SnapshotTokenError.self) { try coreA.verify(matches: coreB) }

        let journalA = JournalFenceToken(storeGeneration: 1, journalRevision: 5)
        let journalB = JournalFenceToken(storeGeneration: 2, journalRevision: 5)
        try journalA.verify(matches: journalA)
        #expect(throws: SnapshotTokenError.self) { try journalA.verify(matches: journalB) }

        let compA = CompositeFenceToken(storeGeneration: 1, coreStoreRevision: 10, journalRevision: 5, foodRevision: 2)
        let compB = CompositeFenceToken(storeGeneration: 1, coreStoreRevision: 10, journalRevision: 5, foodRevision: 3)
        try compA.verify(matches: compA)
        #expect(throws: SnapshotTokenError.self) { try compA.verify(matches: compB) }
    }

    @Test func causalInterferometerHonestGatingSuppressesUnpoweredArms() {
        let with8: [Float] = [55, 56, 54, 57, 55, 56, 58, 54]
        let without80 = (0..<80).map { Float(58 + ($0 % 5)) }
        let res = CausalInterferometerMath.computeHonestInterferometerEffects([
            InterferometerTabSeries(metricKey: "hrv", withSamples: with8, withoutSamples: without80, polarity: .higherIsFavorable)
        ])
        let hrv = res["hrv"]!
        #expect(!hrv.isCalibrated)
        #expect(hrv.status == "BUILDING")
        #expect(hrv.progressLabel == "BUILDING 8/14")
        #expect(hrv.meanDiff == nil)
        #expect(hrv.adjustedCiLow == nil)
        #expect(hrv.adjustedCiHigh == nil)
        #expect(hrv.rawTwoSidedP == nil)
        #expect(hrv.holmAdjustedP == nil)
        #expect(CausalInterferometerMath.evaluateSilvermanKdeIfCalibrated(
            withSamples: with8, withoutSamples: without80, grid: [50, 55, 60]) == nil)

        // Zero-variance calibrated arm suppresses rawTwoSidedP to nil
        let constW = [Float](repeating: 60, count: 16)
        let constWo = [Float](repeating: 60, count: 16)
        let zv = CausalInterferometerMath.computeHonestInterferometerEffects([
            InterferometerTabSeries(metricKey: "hrv", withSamples: constW, withoutSamples: constWo, polarity: .higherIsFavorable)
        ])["hrv"]!
        #expect(zv.isCalibrated)
        #expect(zv.rawTwoSidedP == nil)
        #expect(zv.adjustedCiLow == nil)
    }
}
