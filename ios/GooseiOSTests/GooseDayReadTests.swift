import Foundation
import GooseAppState
import GooseBiohack
import GooseCore
import StrandAnalytics
import StrandCore
import Testing
import WhoopProtocol
import WhoopStore
@testable import GooseiOS

/// A chosen day shows its own data, loading or an error, and never another day's (SHARED-033, RECOVERY-045), and what
/// Recovery says about that day. Synthetic data in scratch stores.
@Suite(.serialized)
@MainActor
struct GooseDayReadTests {
    private static let sick = "Did you feel sick or ill?"

    private func model(_ arguments: [String] = [GooseAppModel.demoLaunchArgument],
                       store: GooseStoreCoordinator = .inert) throws -> GooseAppModel {
        GooseAppModel(arguments: arguments, defaults: try #require(UserDefaults(suiteName: "goose.tests.read.\(UUID().uuidString)")),
                      store: store)
    }

    private func bundle(_ change: (inout GooseScreenInputs) -> Void = { _ in }) async throws -> GooseSnapshotBundle {
        try await SamplePerson.bundle(change)
    }

    private func drivers(fever: Bool = false) throws -> CoreRead.ChargeDriversOutput {
        let json = """
        {"confidence":"high","baselineNights":42,"feverFlagged":\(fever),"drivers":[{"label":"Heart rate variability",
        "deltaPoints":6,"valueText":"61 ms","baselineText":"55 ms","verdict":"above baseline, lifting charge"}]}
        """
        return try JSONDecoder().decode(CoreRead.ChargeDriversOutput.self, from: Data(json.utf8))
    }

    // MARK: The chosen day (SHARED-033, RECOVERY-045, TODAY-003)

    @Test func aSlowPastDayIsLoadingAndAWriteThenReachesNoDay() async throws {
        let model = try model()
        model.refresh()
        await model.settle()
        let today = model.today
        model.stepDay(-3)
        // Not settled: the past day is still being read.
        guard case .loading = model.selectedRead else { Issue.record("a day still loading showed something"); return }
        #expect(model.selectedRead.bundle == nil && model.selectedRead.error == nil)
        #expect(model.setSick(true) == nil && model.setRestMode(true) == nil)
        await model.settle()
        let chosen = try #require(model.selectedRead.bundle)
        #expect(chosen.trends.endDayIso == model.selectedDay.description && model.selectedDay < today)
        func sickDays() -> Set<String> {
            Set((model.bundle?.inputs.journalEntries ?? []).filter { $0.question == Self.sick && $0.answeredYes }.map(\.day))
        }
        let before = sickDays()
        #expect(!before.contains(today.description))
        // Once it has data, the same switch writes to the day on the page and leaves today alone.
        #expect(await model.setSick(true)?.value == .saved)
        await model.settle()
        #expect(sickDays().subtracting(before) == [model.selectedDay.description])
    }

    @Test func aPastDayThatFailsGivesItsErrorAndRetryReadsIt() async throws {
        let stores = try await DoseEntryTests.Stores(now: Date())
        defer { stores.remove() }
        let model = try model(["Goose"], store: stores.coordinator)
        model.refresh()
        await model.settle()
        #expect(model.selectedRead.bundle != nil)
        let good = model.snapshots.readContext
        let broken = GooseStoreCoordinator(whoopHandle: GooseWhoopStoreHandle { throw GooseStoreError.unavailable },
                                           openBiohack: { throw GooseStoreError.unavailable })
        model.snapshots.readContext = {
            let c = good()
            return .init(inSample: c.inSample, store: broken, liveStore: broken, monoTint: c.monoTint,
                         isSwitchingSample: c.isSwitchingSample, defaults: c.defaults)
        }
        model.stepDay(-1)
        await model.settle()
        #expect(model.selectedRead.bundle == nil && model.selectedRead.error?.isEmpty == false)
        #expect(model.setRestMode(true) == nil && model.setSick(true) == nil)
        model.snapshots.readContext = good
        model.refresh() // what the Retry button on the error does
        await model.settle()
        #expect(model.selectedRead.error == nil)
        #expect(model.selectedRead.bundle?.trends.endDayIso == model.selectedDay.description)
    }

    // MARK: Rest Mode and baselines (RECOVERY-028, -029, -030, -036)

    @Test func restModeOnAPastDayChangesThatDayAlone() async throws {
        let now = Date(), stores = try await DoseEntryTests.Stores(now: now)
        defer { stores.remove() }
        func key(_ back: Double) -> String { StoreReader.localDayKey(now.addingTimeInterval(-back * 86_400)) }
        func set(_ on: Bool, _ day: String, _ past: Bool) async throws {
            try await stores.coordinator.setRestMode(enabled: on, dayIso: day, pastDay: past)
        }
        try await set(true, key(5), true)
        #expect(try GooseStoreCoordinator.isRestDay(stores.strap, dayIso: key(5)))
        #expect(try !GooseStoreCoordinator.isRestDay(stores.strap, dayIso: key(4)))
        #expect(try !GooseStoreCoordinator.isRestModeOn(stores.strap, now: now))
        let reader = try GooseLiveInputs.reader(stores.strap)
        let policy = try await JournalRead.baselinePolicy(reader: reader, from: key(10), to: key(0))
        #expect(policy.exclusions.isExcluded(day: key(5)) && !policy.exclusions.isExcluded(day: key(4)))
        try await set(false, key(5), true)
        #expect(try !GooseStoreCoordinator.isRestDay(stores.strap, dayIso: key(5)))
        // On for days, then off: the days it covered stay covered, and one of them cannot be cut out alone.
        try await set(true, key(3), false)
        try await set(false, key(0), false)
        #expect(try GooseStoreCoordinator.isRestDay(stores.strap, dayIso: key(2)))
        #expect(try !GooseStoreCoordinator.isRestModeOn(stores.strap, now: Date().addingTimeInterval(1)))
        await #expect(throws: GooseRestModeError.insideLongerPeriod) { try await set(false, key(2), true) }
        #expect(try GooseStoreCoordinator.isRestDay(stores.strap, dayIso: key(2)))
    }

    @Test func daysLeftOutOfBaselinesAreLeftOutOfEveryComparison() async throws {
        let end = try #require(PkLocalDate(iso: try await bundle().trends.endDayIso)), out = end.plusDays(-1).description
        let plain = try await bundle { inputs in
            for i in inputs.trends.days.indices { inputs.trends.days[i].hrvMs = inputs.trends.days[i].dayIso == out ? 500 : 60 }
        }
        var sick = plain
        sick.baselineExcludedDays = [out]
        // Today against the seven days before it. With the day of 500 in the average it would read far under.
        #expect(TodayMetrics.against(66, in: sick, decimals: 0) { $0.hrvMs } == GooseFormatter.difference(6, decimals: 0, against: "7 days").text)
        #expect(TodayMetrics.against(66, in: plain, decimals: 0) { $0.hrvMs } != TodayMetrics.against(66, in: sick, decimals: 0) { $0.hrvMs })
        func usualTop(_ bundle: GooseSnapshotBundle) -> Double? {
            guard case let .range(_, high, _)? = HealthMonitorScreen.sampleRanges(bundle)["hrv"] else { return nil }
            return high
        }
        #expect((usualTop(plain) ?? 0) > 100 && (usualTop(sick) ?? 1000) < 100)

        // 17 non-active days (7 causal trailing-median warm-up days + 10 evaluated 'No' residuals) followed by 11 'Yes' days.
        let days = (0..<28).map {
            TrendsInputs.Day(
                dayIso: end.plusDays(Int64($0 - 28)).description,
                recoveryPct: ($0 < 17 ? 80 : 40) + Double($0 % 2)
            )
        }
        let entries = days.indices.map {
            JournalEntry(day: end.plusDays(Int64($0 - 29)).description, question: "Late meal?", answeredYes: $0 >= 17, notes: nil)
        }
        var odd = days
        odd[27].recoveryPct = 1 // a sick day's score
        func impact(_ days: [TrendsInputs.Day], _ excluding: Set<String>? = []) async throws -> BehaviourImpactProjection {
            try await GooseCore.behaviourImpact(
                BehaviourImpactRequest(
                    generation: 1,
                    sessionId: "day-read-test",
                    sourceRevision: 1,
                    nowSec: 0,
                    dayISO: end.description,
                    zoneID: "UTC",
                    questionId: "Late meal?",
                    outcome: "Recovery",
                    lagDays: 0,
                    cohortIds: []
                ),
                entries: entries,
                days: days,
                excluding: excluding
            )
        }
        let oddImpact = try await impact(odd)
        let cleanImpact = try await impact(Array(days.dropLast()))
        #expect(oddImpact.effect != nil && oddImpact.effect != cleanImpact.effect)
        let excludedSick = try await impact(odd, [days[27].dayIso])
        #expect(excludedSick.effect == cleanImpact.effect && excludedSick.excluded == 1)

        // Negative control: 9/10 evaluated Yes nights strictly withholds effect delta and confidence interval.
        let nineOfTen = try await impact(Array(days.dropLast(2)))
        #expect(nineOfTen.exposed == 9 && nineOfTen.comparison == 10 && nineOfTen.effect == nil && !nineOfTen.trialEligible)

        // Days that could not be read are not "none": nothing is compared, and the read fails closed.
        var unread = plain
        unread.baselineExcludedDays = nil
        #expect(TodayMetrics.against(60, in: unread, decimals: 0) { $0.hrvMs } == GooseFormatter.comparisonNotLoaded(against: "vs 7 days"))
        #expect(TodayMetrics.usual(unread) { $0.hrvMs } == nil)
        await #expect(throws: DaysNotLoaded.self) { _ = try await impact(odd, nil) }
    }

    @Test func illnessCheckInChangePreservesAttachedNoteAndNumericReading() async throws {
        let stores = try await DoseEntryTests.Stores(now: Date())
        defer { stores.remove() }
        let dayIso = "2026-12-20"
        _ = try await stores.strap.upsertJournal(
            [JournalEntry(day: dayIso, question: Self.sick, answeredYes: false, notes: "Scratchy throat since noon")],
            deviceId: JournalRead.nativeSource
        )
        let setTrue = try await GooseCore.applyCheckIn(
            CheckInChange(
                sessionId: "sick-note",
                generation: 1,
                dayISO: dayIso,
                zoneID: "UTC",
                operationId: "op-sick-on",
                expectedRevision: 0,
                draftId: "yes",
                canonicalIds: [Self.sick]
            ),
            strap: stores.strap,
            changes: [.bool(question: Self.sick, answeredYes: true)]
        )
        #expect(setTrue.committed == [Self.sick] && setTrue.unapplied.isEmpty)
        let afterOn = try #require(
            try await stores.strap.journalEntries(deviceId: JournalRead.nativeSource, from: dayIso, to: dayIso).first
        )
        #expect(afterOn.answeredYes && afterOn.notes == "Scratchy throat since noon")

        // Clearing boolean answer refuses destructive delete when a note is attached, keeping the note intact.
        let clearAttempt = try await GooseCore.applyCheckIn(
            CheckInChange(
                sessionId: "sick-note",
                generation: 2,
                dayISO: dayIso,
                zoneID: "UTC",
                operationId: "op-sick-clear",
                expectedRevision: 0,
                draftId: "clear",
                canonicalIds: [Self.sick]
            ),
            strap: stores.strap,
            changes: [.bool(question: Self.sick, answeredYes: nil)]
        )
        #expect(clearAttempt.unapplied == [Self.sick])
        let afterClear = try #require(
            try await stores.strap.journalEntries(deviceId: JournalRead.nativeSource, from: dayIso, to: dayIso).first
        )
        #expect(afterClear.notes == "Scratchy throat since noon")
    }

    // MARK: The night (RECOVERY-044, -023, -024, -025, TODAY-058)

    @Test func aNightFromHalfPastTenIsWholeAndTheNextEveningIsNotPartOfIt() async throws {
        let stores = try await DoseEntryTests.Stores(now: Date())
        defer { stores.remove() }
        let id = GooseStrapLink.canonicalDeviceId
        let midnight = (Int(Date().timeIntervalSince1970) / 86_400 - 5) * 86_400 // the start of the day under test, in UTC
        let nights = [(midnight - 5_400, midnight + 23_400), (midnight + 81_000, midnight + 86_400 + 21_600)]
        for (onset, wake) in nights {
            let stages = AnalyticsEngine.encodeStages([.init(start: onset, end: wake, stage: "light")])
            try await stores.strap.upsertSleepSessions([.init(startTs: onset, endTs: wake, efficiency: 1, restingHr: 50, avgHrv: 60,
                                                              stagesJSON: stages)], deviceId: id + "-noop")
        }
        _ = try await stores.strap.insert(Streams(hr: stride(from: midnight - 9_000, to: midnight + 100_000, by: 300).map { .init(ts: $0, bpm: 55) }),
                                          deviceId: id, clock: .strapClockRaw)
        let day = PkLocalDate(epochSec: Int64(midnight), zone: .timeZone(.gmt))
        func read(_ now: Int64, historical: Bool) async throws -> (telemetry: GooseSpacetimeTelemetry, night: GooseSpan?) {
            let reads = GooseLiveInputs.Reads(now: Date(timeIntervalSince1970: Double(now)), timeZone: .gmt, doses: [], schedules: [],
                                             food: [], metrics: [], dayCount: 1)
            let result = try await GooseStoreCoordinator.readTelemetry(try GooseLiveInputs.reader(stores.strap), reads: reads, historical: historical)
            return (result.telemetry, result.night)
        }
        let past = try await read(GooseStoreCoordinator.lastSecond(of: day, .gmt), historical: true)
        #expect(past.night?.startEpochSec == Int64(nights[0].0) && past.night?.endEpochSec == Int64(nights[0].1))
        #expect(past.telemetry.nightHrSamples.first?.epochSec == Int64(nights[0].0))
        #expect(past.telemetry.nightHrSamples.last?.epochSec == Int64(nights[0].1))
        #expect(past.telemetry.nightStages.map(\.startEpochSec) == [Int64(nights[0].0)])
        #expect(past.telemetry.nightStages.map(\.endEpochSec) == [Int64(nights[0].1)])
        // At 05:00 the next morning, still asleep, yesterday's night is not offered as last night.
        #expect(try await read(Int64(midnight + 86_400 + 18_000), historical: false).night == nil)
    }

    @Test func overnightLevelsAreReadAtTheirOwnMomentAndSurviveANightWithNoSleep() async throws {
        let base = try await bundle()
        let night = try #require(base.today.sleepArc)
        let at = night.startEpochSec + 3_600
        func dosed(sleep: Bool) async throws -> GooseSnapshotBundle {
            let dose = GooseDoseRecord(id: "night", compoundId: "caffeine", amount: 100, unit: .mg, takenAtEpochSec: at)
            return try await bundle {
                $0.today.doses = [dose]
                $0.substances.doses = [dose]
                if !sleep { $0.today.mainNight = nil }
            }
        }
        let overlay = try #require(try await dosed(sleep: true).nightOverlay)
        #expect(overlay.epochsSec.first == night.startEpochSec && overlay.epochsSec.dropFirst().first == night.startEpochSec + 900)
        #expect(TrendsExposureStrip.readout(overlay, at: at - 1_800) == nil, "nothing was on board before the dose")
        #expect(TrendsExposureStrip.readout(overlay, at: at + 3_600)?.hasPrefix("Caffeine") == true)
        let without = try await dosed(sleep: false)
        #expect(without.today.sleepArc == nil)
        #expect(try #require(without.nightOverlay).epochsSec.count > 8)
    }

    // MARK: What Recovery says (RECOVERY-002, -004, -005, -006, -012, -013, -014, -016, -019, -020, -021, -022, -041, -042, -046)

    @Test func theBandBelongsToTheNumberPrinted() {
        for (score, text, role) in [(33.4, "33", GooseColorRole.signalRecoveryLow), (33.5, "34", .signalRecoveryMid), (34, "34", .signalRecoveryMid),
                                    (66.4, "66", .signalRecoveryMid), (66.5, "67", .signalRecoveryHigh), (67, "67", .signalRecoveryHigh)] {
            #expect(GooseRecoveryBand.text(score) == text && GooseRecoveryBand.role(score) == role, "\(score)")
        }
    }

    @Test func aMissingScoreSaysWhyAndKeepsTheLastOneUnderItsOwnDate() async throws {
        func why(_ night: GooseNightStatus?, _ nights: Int) async throws -> GooseMissing {
            var bundle = try await bundle { $0.today.metrics.recoveryPct = nil }
            bundle.night = night
            bundle.calibration = GooseCalibrationStatus(validNights: nights)
            return RecoveryWords.missingScore(bundle)
        }
        // A night that can still change is settling, whatever the engine has written.
        #expect(try await why(.init(settled: false, reason: "scored"), 40) == .settling)
        #expect(try await why(.init(reason: "off_wrist"), 40) == .notWorn)
        #expect(try await why(.init(reason: "no_sleep"), 40) == .noSleep)
        #expect(try await why(.init(reason: "hrv_baseline_calibrating"), 2) == .tooFewNights(have: 2, need: 4))
        #expect(try await why(.init(reason: "no_sleep"), 0) == .noNights)
        #expect(try await why(.init(reason: "hrv_too_few_beats"), 40) == .tooFewCleanBeats)
        // A watch's nights are not counted, so for somebody with only a watch it comes before "No nights yet".
        #expect(try await why(.init(reason: "watch_only"), 0) == .watchOnly)
        #expect(try await why(.init(reason: "rhr_too_few_readings"), 40) == .notEnoughHeartRate)
        #expect(try await why(.init(readFailed: true), 40) == .notLoaded)

        let open = try await bundle { $0.today.metrics.recoveryPct = nil }
        let last = try #require(RecoveryWords.lastScore(open))
        let stored = open.inputs.trends.days.first { $0.dayIso == last.day.description }
        #expect(last.day.description < open.today.dayIso && stored?.recoveryPct.map { abs($0 - last.score) < 0.01 } == true)
    }

    @Test func aScoreNamesItsSourceAndAnIllnessNoticeLeavesItAlone() async throws {
        let inputs = try await bundle { $0.today.metrics = GooseDayMetrics(recoveryPct: 64) }.inputs
        var live = try GooseSnapshotBuilder.build(mode: .live, timeZone: .gmt, inputs: inputs)
        let day = live.today.dayIso, date = try #require(PkLocalDate(iso: live.today.dayIso))
        func source(_ score: CoreRead.DayScore) -> String? {
            live.scores = [day: CoreRead.DayScores(day: day, charge: score)]
            return RecoveryWords.source(live, on: date)
        }
        #expect(source(.init(value: 64, source: .strap)) == "From your strap")
        #expect(source(.init(value: 64, source: .strap, alsoFrom: .imported)) == "From your strap")
        #expect(source(.init(value: 64, source: .imported)) == "Imported from WHOOP")
        #expect(source(.init(value: 64, source: .otherDevice, device: "Oura")) == "From Oura")
        #expect(RecoveryWords.score(live) == .value(GooseFormatter.percent(64)))
        // The card asks until the user has said so, and no longer.
        let well = try await bundle { $0.journalEntries = [] }
        #expect(!RecoveryWords.isMarkedUnwell(well, on: date) && !RecoveryWords.isSick(well, on: date))
        let unwell = try await bundle { $0.journalEntries = [JournalEntry(day: day, question: Self.sick, answeredYes: true, notes: nil)] }
        #expect(RecoveryWords.isMarkedUnwell(unwell, on: date) && RecoveryWords.isSick(unwell, on: date))

        // A day that waits for its first pass says so beside the score it shows, and in place of one it lacks.
        live.scores = [day: CoreRead.DayScores(day: day, charge: .init(value: 64, source: .imported), isBeingWorkedOut: true)]
        #expect(live.scoreSourceWords(.recovery, on: day) == "Imported from WHOOP · being worked out")
        #expect(live.scoreSourceWords(.strain, on: day) == nil && live.waitingWords(day) == "Being worked out")
    }

    @Test func theFiveContributorsAreAlwaysThereWithTheDaysOwnNumbers() async throws {
        func words(_ metrics: GooseDayMetrics, _ part: RecoveryPart, _ unit: GooseTemperatureUnit = .celsius) async throws -> RecoveryPartWords {
            var bundle = try await bundle { $0.today.metrics = metrics }
            bundle.night = GooseNightStatus()
            return RecoveryPartWords(part, bundle: bundle, scoring: RecoveryScoring(drivers: try drivers()), temperature: unit)
        }
        let metrics = GooseDayMetrics(recoveryPct: 64, hrvMs: 58, skinTempDevC: 0.5)
        #expect(RecoveryPart.allCases.map(\.historyKey) == ["hrv", "rhr", "sleep_performance", "resp_rate", "skin_temp"])
        let hrv = try await words(metrics, .hrv)
        #expect(hrv.shown == .value(GooseFormatter.hrv(ms: 58)) && hrv.points == 6)
        let breathing = try await words(metrics, .breathing)
        #expect(breathing.shown == .missing(.notMeasured) && breathing.points == nil && breathing.track.marker == nil)
        // 0.5 × 1.8, no 32 added.
        #expect(try await words(metrics, .skin, .fahrenheit).shown == .value(GooseFormatter.temperatureDifference(celsius: 0.5, unit: .fahrenheit)))
        #expect(GooseFormatter.temperatureDifference(celsius: 0.5, unit: .fahrenheit).text == "+0.9 °F")
        // No score, so no points towards one.
        #expect(try await words(GooseDayMetrics(hrvMs: 58), .hrv).points == nil)
    }

    @Test func everyRangeEndsOnTheChosenDayWithItsOwnScores() async throws {
        let bundle = try await bundle()
        for count in RecoveryDetailScreen.ranges {
            let nights = RecoveryWords.nights(bundle, count: count, scoring: nil)
            #expect(nights.count == count && nights.last?.day.description == bundle.trends.endDayIso)
            #expect(nights.last?.shown == RecoveryWords.score(bundle), "the last column is the figure")
        }
        // A rest or sick day is in no average, and days that could not be read are not "none".
        let unread = try await self.bundle { $0.trends.daysLeftOutUnread = true }
        #expect(RecoveryWords.summary(unread, count: 7) == ["Not loaded"])
    }
}
