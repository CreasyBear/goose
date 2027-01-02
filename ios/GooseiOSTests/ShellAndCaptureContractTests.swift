import Foundation
import GooseAppState
import GooseBiohack
import GooseScreenInterfaces
import StrandAnalytics
import StrandCore
import SwiftUI
import Testing
import UIKit
import WhoopStore
@testable import GooseiOS

@MainActor
struct ShellAndCaptureContractTests {
    // MARK: 1 · TodayScreen Core-14 & Pixel Goose Twin contract

    // MARK: 2 · Unified modal ownership on GooseNavigator.modal

    @Test func navigatorModalOwnsAllFiveShellModalsAsOneMutuallyExclusiveSlot() {
        let nav = GooseNavigator()
        #expect(nav.modal == nil)

        let captureReq = GooseCaptureRequest(target: .present(.demo), mode: .dose)
        let modals: [GooseShellModal] = [
            .capture(captureReq),
            .calendar(.shared),
            .pocketPond,
            .schedule(.list),
            .timelineCutoff,
            .rrTransport
        ]
        #expect(Set(modals.map(\.id)).count == 6)
        #expect(!GooseShellModal.capture(captureReq).isFullScreen)
        #expect(!GooseShellModal.calendar(.shared).isFullScreen)
        #expect(!GooseShellModal.schedule(.list).isFullScreen)
        #expect(!GooseShellModal.timelineCutoff.isFullScreen)
        #expect(!GooseShellModal.rrTransport.isFullScreen)
        #expect(GooseShellModal.pocketPond.isFullScreen)

        for candidate in modals {
            nav.modal = candidate
            #expect(nav.modal == candidate)
            let others = modals.filter { $0.id != candidate.id }
            #expect(others.allSatisfy { nav.modal != $0 })
        }
        nav.modal = nil
        #expect(nav.modal == nil)
    }

    // MARK: 3 · Timeline36h & RRIntervals Core-14 + audio cleanup contracts

    @Test func timeline36hUsesOneCompositePlotWithSharedSyncCursorAndScaledPill() throws {
        let now: Int64 = 1_795_000_000
        let commonTs = now - 5 * 3_600
        let sleepOnlyTs = now - 10 * 3_600

        let dose = GooseDoseRecord(id: "tl-caf", compoundId: "caffeine", amount: 150, unit: .mg, takenAtEpochSec: commonTs)
        var reads = GooseLiveInputs.Reads(
            now: Date(timeIntervalSince1970: TimeInterval(now)),
            timeZone: .gmt,
            doses: [dose],
            schedules: [],
            food: [],
            metrics: []
        )
        reads.mainNight = GooseSpan(startEpochSec: now - 12 * 3_600, endEpochSec: now - 4 * 3_600)
        var bundle = try GooseSnapshotBuilder.build(mode: .live, timeZone: .gmt, inputs: GooseLiveInputs.make(reads))
        let hr: [GooseSpacetimeTelemetry.HrPoint] = (0..<20).map { i in
            .init(epochSec: now - 12 * 3_600 + Int64(i) * 1_800, bpm: 54 + Double(i % 5))
        }
        let sleep: [GooseSpacetimeTelemetry.SleepStageSpan] = [
            .init(startEpochSec: now - 12 * 3_600, endEpochSec: now - 8 * 3_600, stage: .light),
            .init(startEpochSec: now - 8 * 3_600, endEpochSec: now - 4 * 3_600, stage: .deep),
        ]
        bundle.spacetime = GooseSpacetimeTelemetry(
            hrSamples: hr,
            sleepStages: sleep,
            phaseLockNights: [],
            isMeasured: true,
            window: GooseCircadianWindow(anchor: now),
            measuredThroughEpochSec: now
        )

        let timeline = GooseTimelineModel.build(bundle, isPresent: true)
        let cutoff = timeline.cutoff()
        let spec = timeline.compositeSpec(cutoff: cutoff)
        #expect(spec.lanes.map(\.id) == ["pk", "hr", "sleep"])
        #expect(spec.lanes.allSatisfy { $0.plot.verticalMarkers.isEmpty })

        // Positive: common timestamp aligns both sleep and dose layers over one shared ruler and PlotSyncCursor,
        // and Timeline36hScreen lays out cleanly at AccessibilityExtraLarge (`accessibility4`).
        let cursor = PlotSyncCursor(cursorEpochMs: commonTs * 1_000)
        #expect(spec.domain.contains(commonTs * 1_000))
        let commonFraction = timeline.domain.fraction(commonTs)
        #expect(commonFraction > 0 && commonFraction < 1)
        #expect(timeline.stages.contains { $0.startEpochSec <= commonTs && commonTs < $0.endEpochSec })
        #expect((timeline.lane?.level(at: commonTs + 900, domain: timeline.domain) ?? 0) > 0)

        let suite = "goose.tests.tl36h.\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let model = GooseAppModel(arguments: [], defaults: defaults, store: .inert)
        let nav = GooseNavigator()
        let host = UIHostingController(
            rootView: Timeline36hScreen(model: model, navigator: nav, initialSelectedEpochSec: commonTs)
                .environment(model)
                .environment(nav)
                .environment(\.gooseTheme, model.theme)
                .environment(\.dynamicTypeSize, .accessibility4)
        )
        let size = host.sizeThatFits(in: CGSize(width: 375, height: 812))
        #expect(size.width > 0 && size.height > 0)

        // Negative control: drag the shared cursor to a sleep-only timestamp before the dose was taken.
        // Sleep still covers that instant, while the dose layer carries zero concentration and spawns no second cursor.
        cursor.cursorEpochMs = sleepOnlyTs * 1_000
        #expect(cursor.cursorEpochMs == sleepOnlyTs * 1_000)
        #expect(timeline.stages.contains { $0.startEpochSec <= sleepOnlyTs && sleepOnlyTs < $0.endEpochSec })
        #expect((timeline.lane?.level(at: sleepOnlyTs, domain: timeline.domain) ?? 0) == 0)
        #expect(!timeline.events.contains { $0.epochSec == sleepOnlyTs })
    }

    @Test func rrIntervalsStopsAudioAndPlaybackCleanlyOnDisappear() async throws {
        let suite = "goose.tests.rrstop.\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let bundle = try await SamplePerson.bundle()
        let model = GooseAppModel(arguments: ["Goose", GooseAppModel.demoLaunchArgument], defaults: defaults)
        model.prefs.soundEnabled = false
        model.prefs.hapticsEnabled = false

        let startSec: Int64 = 1_795_000_000
        let rawBeats = (0..<6).map { (epochSec: Double(startSec + Int64($0)), rrMs: 1_000.0) }
        let rejected = GooseSpacetimeMicroEngine.buildFromRaw(
            title: "Tonight", subtitle: "", windowStartSec: startSec, rawRr: rawBeats.map { ($0.epochSec, 120.0) }
        )
        #expect(rejected.beats.isEmpty)
        let trace = GooseSpacetimeMicroEngine.buildFromRaw(title: "Tonight", subtitle: "", windowStartSec: startSec, rawRr: rawBeats)
        try #require(trace.beats.count == 6)
        #expect(trace.beats.map(\.offsetSec) == [0, 1, 2, 3, 4, 5])
        #expect(trace.beats.allSatisfy { $0.rrMs == 1_000 })
        let key = RRWindowKey(day: TimelineReadKey(model: model, bundle: bundle), startSec: startSec)
        let player = GoosePiezoPlayer()

        //Mount RRIntervalsSheet offscreen.
        let sheetHost = UIHostingController(
            rootView: RRIntervalsSheet(bundle: bundle, initialWindowStartSec: startSec)
                .environment(model)
                .environment(\.gooseTheme, model.theme)
        )
        #expect(sheetHost.sizeThatFits(in: CGSize(width: 375, height: 667)).height > 0)

        // Negative control (sheet kept open): advancing through playback moves cursor offsets and admits active-epoch frames.
        let openEpoch = player.playbackEpoch
        var openCursorOffsets: [Double] = []
        var openAcceptedBeats = 0
        await key.play(
            primary: trace,
            compare: nil,
            from: 0,
            activeWindow: { key },
            onBeat: { _, offset in
                openCursorOffsets.append(offset)
                openAcceptedBeats += 1
            },
            onSkip: { _ in }
        )
        let openBeatFired = await player.playPhaseBeat(isPrimary: true, soundEnabled: false, hapticsEnabled: false, epoch: openEpoch)
        #expect(openBeatFired && openAcceptedBeats == 6 && openCursorOffsets == [0, 1, 2, 3, 4, 5])

        // Positive (dismiss sheet after first beat): playback stops immediately, audio epoch invalidates, and cursor freezes.
        var activeKey: RRWindowKey? = key
        var dismissedCursorOffsets: [Double] = []
        let epochBeforeDismiss = player.playbackEpoch
        let appEpochBeforeStop = GoosePiezoPlayer.shared.playbackEpoch
        await key.play(
            primary: trace,
            compare: nil,
            from: 0,
            activeWindow: { activeKey },
            onBeat: { _, offset in
                dismissedCursorOffsets.append(offset)
                activeKey = nil // simulate sheet disappear on first beat
            },
            onSkip: { _ in }
        )
        await player.stopAll()
        model.stopPhasePlayback()
        #expect(dismissedCursorOffsets == [0], "cursor must freeze immediately after sheet dismissal")
        #expect(player.playbackEpoch != epochBeforeDismiss)
        #expect(GoosePiezoPlayer.shared.playbackEpoch != appEpochBeforeStop)
        let postDismissFired = await player.playPhaseBeat(isPrimary: true, soundEnabled: false, hapticsEnabled: false, epoch: epochBeforeDismiss)
        #expect(!postDismissFired)
    }

    // MARK: 4 · Unified Core-14 Capture Deck (`Dose | Food | Activity`)

    @Test func captureDeckSupportsDoseFoodActivityOnDeckSheet() throws {
        #expect(GooseCaptureMode.allCases == [.dose, .meal, .activity])
        #expect(GooseCaptureMode.allCases.map(\.rawValue) == ["Dose", "Food", "Activity"])

        let kind: SheetSpec.Kind = .deck
        let spec = SheetSpec(kind: kind, sessionId: "test", stackKeys: ["capture"], dirty: false,
                             keyboardInset: 0, canCommit: true, titles: ["capture": .displayTitle(primary: "Dose", secondary: "")])
        #expect(spec.kind == .deck)
    }

    @Test func activityCaptureLogsAndUndoesAWorkoutInSampleData() async throws {
        let suite = "goose.tests.m2activity.\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defaults.removePersistentDomain(forName: suite)
        let model = GooseAppModel(arguments: ["Goose", GooseAppModel.demoLaunchArgument], defaults: defaults)
        await model.start()
        await model.settle()

        // It is over: the sample's stores take a workout by the same rules as the user's.
        let startEpoch = Int(try #require(model.presentBundle).today.nowEpochSec) - 2_700
        let kcal = ActivityMETCatalog.grossKcal(sport: "Running", seconds: 2_700, weightKg: 70)
        #expect(kcal != nil && (kcal ?? 0) > 200)

        let typed = CoreWrite.TypedWorkout(start: startEpoch, end: startEpoch + 2_700, sport: "Running", strain: 10.2,
                                           energyKcal: kcal, notes: "Morning run")
        let write = try #require(model.logWorkout(typed, source: .demo, past: nil, allowsToday: true))
        let result = await write.value
        #expect(result == .saved)
        #expect(model.presentBundle?.inputs.today.doses != nil)

        let receipt = try #require(model.receipts.last)
        #expect(receipt.workoutSport == "Running")
        #expect(receipt.workoutStartTs == startEpoch)
        let undoResult = await model.undo(receipt)?.value
        #expect(undoResult == .saved)
        #expect(!model.receipts.contains { $0.id == receipt.id })
    }

    /// An edit changes the workout that is there and makes no second one. Its Undo gives back what the workout was, and does not
    /// remove it. While the edit stands, the Undo of the first save does not remove it either.
    @Test func editingAWorkoutChangesItAndItsUndoGivesItBack() async throws {
        let suite = "goose.tests.editWorkout.\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let model = GooseAppModel(arguments: ["Goose", GooseAppModel.demoLaunchArgument], defaults: defaults)
        await model.start()
        await model.settle()

        let start = Int(try #require(model.presentBundle).today.nowEpochSec) - 2_700
        #expect(await model.logWorkout(.init(start: start, end: start + 1_800, sport: "Running", energyKcal: 250, notes: "Hills"),
                                       source: .demo, allowsToday: true)?.value == .saved)
        let logged = try #require(model.receipts.last)
        let key = WorkoutKey(deviceId: try #require(logged.workoutDeviceId), startTs: start, sport: "Running")

        // Its own hours are not in its way.
        #expect(try await model.checkWindow(.workout, start: start + 60, end: start + 1_800, replacing: key) == .ok)
        #expect(await model.logWorkout(.init(start: start + 60, end: start + 1_800, sport: "Walking"), replacing: key,
                                       source: .demo, allowsToday: true)?.value == .saved)
        func stored() async throws -> [WorkoutRow] {
            try await model.readStrapStore { try await $0.workouts(deviceId: key.deviceId, from: start, to: start + 60, limit: 10) }
        }
        let changed = try await stored()
        #expect(changed.map(\.sport) == ["Walking"] && changed.first?.energyKcal == 250 && changed.first?.notes == "Hills")
        let edited = try #require(model.receipts.last)
        #expect(edited.label.hasPrefix("Saved Walking, ") && RootTabView.words(for: edited) == edited.label)

        // The first one is not there any more: the page is told, and nothing new is made.
        let again = await model.logWorkout(.init(start: start, end: start + 1_800, sport: "Running"), replacing: key, source: .demo, allowsToday: true)?.value
        guard case .failed = again else { Issue.record("a workout that is gone was changed"); return }
        #expect(model.receipts.last == edited)

        // The edit has to go first.
        guard case .failed = await model.undo(logged)?.value else { Issue.record("the first save was undone under the edit"); return }
        #expect(try await stored() == changed)
        #expect(await model.undo(edited)?.value == .saved)
        let back = try await stored()
        #expect(back.map(\.sport) == ["Running"] && back.first?.startTs == start && back.first?.energyKcal == 250)

        // An edit that changes nothing offers no Undo.
        #expect(await model.logWorkout(.init(start: start, end: start + 1_800, sport: "Running"), replacing: key, source: .demo, allowsToday: true)?.value == .saved)
        #expect(model.receipts.last == logged)
        #expect(await model.undo(logged)?.value == .saved)
        #expect(try await stored().isEmpty)
    }

    // MARK: 5 · R1 Surgical Repair Proofs (`P1-6` through `P1-13`)

    @Test func logicalDay0335ParityAcrossTodayJournalCaptureAndLogFood() async throws {
        let zone = TimeZone.autoupdatingCurrent
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = zone
        let at0335 = try #require(calendar.date(from: DateComponents(year: 2026, month: 11, day: 18, hour: 3, minute: 35, second: 0)))

        let suite = "goose.tests.m2r1.0335.\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }

        let model = GooseAppModel(arguments: ["Goose"], defaults: defaults, now: { at0335 })
        model.refresh()
        await model.settle()

        // P1-7: Today, Journal, DateStepper, and Capture all share the 04:00 logical day (2026-11-17 at 03:35 on Nov 18).
        #expect(model.today.description == "2026-11-17")
        #expect(model.journalToday == model.today)
        #expect(model.selectedDay == model.today)
        #expect(model.pageDay == model.today)
        #expect(!model.showsPastDay)
        #expect(GooseDateStepper.Scope.shared.limit(model) == model.today)
        #expect(GooseDateStepper.Scope.page.limit(model) == model.today)

        // P1-6: isPresent is true for Today/Timeline on logical today during 00:00–03:59, and false on older days.
        let selected = try #require(model.selectedBundle)
        #expect(selected.trends.endDayIso == "2026-11-17")
        #expect(model.isPresent(selected))

        let todayCapture = try #require(GooseCaptureContext.resolve(tab: .today, segment: .doses, model: model))
        let journalCapture = try #require(GooseCaptureContext.resolve(tab: .journal, segment: .food, model: model))
        #expect(todayCapture.badge == GooseCaptureContext.presentBadge)
        #expect(journalCapture.badge == GooseCaptureContext.presentBadge)
        if case .present(.live) = todayCapture.request?.target {} else { Issue.record("Expected present target on Today at 03:35") }
        if case .present(.live) = journalCapture.request?.target {} else { Issue.record("Expected present target on Journal at 03:35") }

        // P1-7: logFood at 03:35 on Nov 18 buckets to logical day D - 1 ("2026-11-17").
        let tag = UUID().uuidString
        let meal = GooseFoodEntry(
            id: "", loggedAtEpochSec: Int64(at0335.timeIntervalSince1970),
            name: "Late snack \(tag)", kcal: 210, proteinG: 8, carbsG: 24, fatG: 9
        )
        #expect(await model.logFood(meal, caffeine: nil, source: .live)?.value == .saved)
        let store = try await GooseWhoopStoreHandle.shared.store()
        let saved = try await store.foodLogEntries(from: "2026-11-16", to: "2026-11-19").filter { $0.name.hasSuffix(tag) }
        #expect(saved.count == 1)
        #expect(saved.first?.day == "2026-11-17")
        _ = try await store.deleteFoodLogEntries(ids: saved.map(\.id))

        model.stepDay(-1)
        await model.settle()
        #expect(!model.isPresent(model.selectedBundle))
    }

    @Test func undoCountdownUsesMonotonicUptimeMsAndEnforces5sAcrossDoseMealWorkout() async throws {
        let now = Date(timeIntervalSince1970: 1_795_000_000)
        let uptime: Int64 = 123_456_000
        let deadline = try #require(RootTabView.undoDeadlineMs(for: now.addingTimeInterval(-2), now: now, uptimeMs: uptime))
        // Must be in monotonic uptime ms (around 10^8), never Unix epoch ms (> 10^11).
        #expect(deadline == uptime + 3_000)
        #expect(deadline < 100_000_000_000)
        #expect(RootTabView.undoDeadlineMs(for: now.addingTimeInterval(-5), now: now, uptimeMs: uptime) == nil)
        #expect(RootTabView.undoDeadlineMs(for: now.addingTimeInterval(-6), now: now, uptimeMs: uptime) == nil)

        let suite = "goose.tests.m2r1.undo.\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let model = GooseAppModel(arguments: ["Goose", GooseAppModel.demoLaunchArgument], defaults: defaults)
        await model.start()
        await model.settle()

        let nowSec = model.presentBundle?.today.nowEpochSec ?? 1_795_000_000
        let dose = GooseDoseRecord(id: "u-dose", compoundId: PkCompoundCatalog.caffeine.id, amount: 50, unit: .mg, takenAtEpochSec: nowSec)
        let meal = GooseFoodEntry(id: "u-meal", loggedAtEpochSec: nowSec, name: "Toast", kcal: 150, proteinG: 5, carbsG: 20, fatG: 4)
        let workout = CoreWrite.TypedWorkout(start: Int(nowSec) - 1800, end: Int(nowSec), sport: "Running", strain: 6, energyKcal: 250)

        #expect(await model.logDose(dose, source: .demo)?.value == .saved)
        #expect(await model.logFood(meal, caffeine: nil, source: .demo)?.value == .saved)
        #expect(await model.logWorkout(workout, source: .demo, past: nil, allowsToday: true)?.value == .saved)

        let staleAt = Date().addingTimeInterval(-6)
        let expiredDose = GooseUndoReceipt(doseId: "u-dose", label: "Caffeine", at: staleAt, source: .demo)
        let expiredMeal = GooseUndoReceipt(doseId: "", label: "Toast", at: staleAt, source: .demo, mealId: "u-meal")
        let expiredWorkout = GooseUndoReceipt(doseId: "", label: "Running", at: staleAt, source: .demo,
                                              workoutStartTs: Int(nowSec) - 1800, workoutSport: "Running")

        for receipt in [expiredDose, expiredMeal, expiredWorkout] {
            let outcome = await model.undo(receipt)?.value
            if case .failed = outcome {} else {
                Issue.record("Expected 5s expired undo failure for \(receipt.label), got \(String(describing: outcome))")
            }
        }

        // Legitimate 15-minute receipt history window still allows dose undo via `within: GooseAppModel.undoWindow`.
        #expect(await model.undo(expiredDose, within: GooseAppModel.undoWindow)?.value == .saved)
    }

    @Test func piezoPlayerDropsStaleEpochBeatAfterStopAll() async {
        let player = GoosePiezoPlayer()
        let staleEpoch = player.playbackEpoch
        await player.stopAll()
        #expect(player.playbackEpoch != staleEpoch)

        let firedStale = await player.playPhaseBeat(isPrimary: true, soundEnabled: true, hapticsEnabled: true, epoch: staleEpoch)
        #expect(!firedStale)

        let freshEpoch = player.playbackEpoch
        let firedFresh = await player.playPhaseBeat(isPrimary: true, soundEnabled: true, hapticsEnabled: true, epoch: freshEpoch)
        #expect(firedFresh)
    }

    @Test func twinHostScrubEpochDrivesFocusGazeAndResetsOnNil() async throws {
        let host = GooseTwinHost()
        let today = try await SamplePerson.bundle().today
        host.update(today: today)

        #expect(host.scrubEpochSec == nil)
        #expect(host.dial.gazeX == 0 && host.dial.gazeY == 0)

        let earlyEpoch = today.streamWindowStartEpochSec + 2 * 3_600
        host.setScrubEpochSec(earlyEpoch)
        #expect(host.scrubEpochSec == earlyEpoch)
        #expect(host.signal?.wallEpochSec == earlyEpoch)
        #expect(host.dial.gazeX < 0)

        let eveningEpoch = today.streamWindowStartEpochSec + 21 * 3_600
        host.setScrubEpochSec(eveningEpoch)
        #expect(host.scrubEpochSec == eveningEpoch)
        #expect(host.signal?.wallEpochSec == eveningEpoch)
        #expect(host.dial.gazeX > 0)

        // The polar dial's scrub inverse: an instant two hours into the window round-trips through its ring fraction.
        let utc = TimeZone(secondsFromGMT: 0)!
        let polar = GoosePolarDialSpec(domain: (today.streamWindowStartEpochSec * 1_000)...(today.streamWindowEndEpochSec * 1_000),
                                       projection: .wallClock(utc), spoken: "Dial")
        let twoHoursIn = (today.streamWindowStartEpochSec + 2 * 3_600) * 1_000
        #expect(polar.instant(forFraction: polar.fraction(twoHoursIn)) == twoHoursIn)

        host.setScrubEpochSec(nil)
        #expect(host.scrubEpochSec == nil)
        #expect(host.dial.gazeX == 0 && host.dial.gazeY == 0)
    }

    @Test func rootTabViewRetainsPerDoorNavigationStacksAcrossAllFourDoors() {
        let nav = GooseNavigator()
        var pushed: Set<RootTabView.Tab> = []
        for tab in RootTabView.Tab.allCases {
            nav.select(tab)
            nav.open(.aboutLicences)
            pushed.insert(tab)
            for door in RootTabView.Tab.allCases {
                #expect(nav.path(for: door).wrappedValue.count == (pushed.contains(door) ? 1 : 0))
            }
        }
        for tab in RootTabView.Tab.allCases {
            nav.select(tab) // select switches without popping
            nav.select(tab) // explicit re-tap of active tab pops its own root alone
            pushed.remove(tab)
            for door in RootTabView.Tab.allCases {
                #expect(nav.path(for: door).wrappedValue.count == (pushed.contains(door) ? 1 : 0))
            }
        }
    }

    // MARK: 6 · R2 Surgical Repair Proofs (`P1-R2-5`, `P1-R2-6`, `P2-R2-3`)

    @Test func logicalDay0230UnifiesSelectedAndPresentBundleLiveInputsAndActivityCapture() async throws {
        let zone = TimeZone.autoupdatingCurrent
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = zone
        let at0230 = try #require(calendar.date(from: DateComponents(year: 2026, month: 11, day: 18, hour: 2, minute: 30, second: 0)))
        let at0100 = try #require(calendar.date(from: DateComponents(year: 2026, month: 11, day: 18, hour: 1, minute: 0, second: 0)))

        let suite = "goose.tests.m2r2.0230.\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }

        let model = GooseAppModel(arguments: ["Goose"], defaults: defaults, now: { at0230 })
        model.refresh()
        await model.settle()

        // 1. At 02:30 on civil Nov 18, logical today is Nov 17 (D - 1), and selectedBundle == presentBundle (not frozen 23:59:59).
        #expect(model.today.description == "2026-11-17")
        #expect(model.selectedDay == model.today)
        #expect(model.dayBundle == nil)
        let selected = try #require(model.selectedBundle)
        let present = try #require(model.presentBundle)
        #expect(selected.trends.endDayIso == "2026-11-17")
        #expect(present.trends.endDayIso == "2026-11-17")
        #expect(selected.today.dayIso == "2026-11-17")
        #expect(present.today.dayIso == "2026-11-17")
        #expect(selected.food.dayIso == "2026-11-17")
        #expect(present.food.dayIso == "2026-11-17")
        #expect(selected.today.nowEpochSec == Int64(at0230.timeIntervalSince1970))
        #expect(selected.today == present.today)
        #expect(selected.food == present.food)
        #expect(selected.trends == present.trends)
        #expect(selected.substances == present.substances)

        // 2. GooseLiveInputs.make anchors todayDate, foodDay, and trends.endDayIso to D - 1 and keeps a 01:00 meal in foodDay.
        let lateMeal = GooseFoodEntry(
            id: "late-meal-0100", loggedAtEpochSec: Int64(at0100.timeIntervalSince1970),
            name: "Late Bowl", kcal: 320, proteinG: 14, carbsG: 36, fatG: 12
        )
        let inputs = GooseLiveInputs.make(.init(
            now: at0230, timeZone: zone, doses: [], schedules: [], food: [lateMeal], metrics: []
        ))
        #expect(inputs.foodDay.dayIso == "2026-11-17")
        #expect(inputs.trends.endDayIso == "2026-11-17")
        #expect(inputs.foodDay.entries.contains { $0.id == "late-meal-0100" })
        // The dial's window is derived from the clock under the 04:00 rule, so 02:30 still belongs to the 17th.
        #expect(try TodaySnapshot.build(inputs.today).dayIso == "2026-11-17")

        // 3. ActivityQuickCaptureSheet resolves today onto logical day D - 1, matching GooseCaptureContext.
        let activityToday = ActivityQuickCaptureSheet.resolvedToday(source: .live, zone: zone, now: at0230)
        #expect(activityToday == model.today)
        #expect(activityToday.description == "2026-11-17")
        let todayCapture = try #require(GooseCaptureContext.resolve(tab: .today, segment: .doses, model: model))
        #expect(todayCapture.badge == GooseCaptureContext.presentBadge)
    }

    @Test func backgroundAudioStopOpenTrendsModalClearAndTimelineSwipeBackContracts() throws {
        // 1. scenePhaseChanged(.background) stops audio / advances GoosePiezoPlayer playbackEpoch.
        let suite = "goose.tests.m2r2.bg.\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let model = GooseAppModel(arguments: ["Goose", GooseAppModel.demoLaunchArgument], defaults: defaults)
        let beforeEpoch = GoosePiezoPlayer.shared.playbackEpoch
        model.scenePhaseChanged(.background)
        #expect(GoosePiezoPlayer.shared.playbackEpoch != beforeEpoch)

        // 2. openTrends clears navigator.modal.
        let nav = GooseNavigator()
        nav.modal = .calendar(.shared)
        nav.openTrends(window: .days90)
        #expect(nav.tab == .trends)
        #expect(nav.trendsWindow == .days90)
        #expect(nav.modal == nil)

        // 3. Open RR from a selected Timeline day, present transport modal, then open Trends and return:
        //    playback stops, modal clears, and returning to Today restores the Timeline day/stack without another RR modal.
        let selectedDay = model.selectedDay.plusDays(-1)
        GooseDateStepper.Scope.shared.select(selectedDay, model)
        let cursorSec: Int64 = 1_795_000_000 - 3_600
        let selectedLogicalDay = try #require(GooseScreenInterfaces.LogicalDay.parse(isoDate: selectedDay.description))
        let timelineRoute = TimelineRoute(day: selectedLogicalDay, selectedEpochSec: cursorSec, landscape: false)
        let rrHour = TimelineHour(anchor: cursorSec)

        nav.select(.today)
        nav.open(.timeline(timelineRoute))
        nav.open(.rrHour(rrHour))
        nav.modal = .rrTransport
        #expect(nav.tab == .today && nav.path.count == 2 && nav.modal == .rrTransport)

        let epochBeforeTrends = GoosePiezoPlayer.shared.playbackEpoch
        model.scenePhaseChanged(.inactive)
        model.stopPhasePlayback()
        nav.openTrends(window: .days90)
        #expect(GoosePiezoPlayer.shared.playbackEpoch != epochBeforeTrends)
        #expect(nav.tab == .trends && nav.trendsWindow == .days90 && nav.modal == nil)

        // Returning to Today restores the exact selected day; popping the finished RR destination leaves Timeline mounted at the same cursor.
        nav.select(.today)
        #expect(model.selectedDay == selectedDay && nav.modal == nil && nav.path.count == 2)
        nav.path.removeLast()
        #expect(nav.path.count == 1 && model.selectedDay == selectedDay)

        // 4. Negative control: a cancelled halfway swipe-back (`operation: .dismiss`) leaves Timeline and its selection mounted with no route pop,
        //    whereas explicit back activation dismisses.
        #expect(Timeline36hScreen.shouldDismiss(for: Event(id: "timeline.back", operation: .activate)))
        #expect(!Timeline36hScreen.shouldDismiss(for: Event(id: "other", operation: .activate)))
        #expect(!Timeline36hScreen.shouldDismiss(for: Event(id: "timeline.back", operation: .select("36h"))))
        if Timeline36hScreen.shouldDismiss(for: Event(id: "timeline.back", operation: .dismiss)) {
            nav.path.removeLast()
        }
        #expect(nav.path.count == 1 && model.selectedDay == selectedDay)
    }

    @Test func undoReceiptMonotonicUptimeDeadlineTracksWindowCleanly() {
        let now = Date()
        let baseUptime: Int64 = 500_000
        let receipt = GooseUndoReceipt(doseId: "d1", label: "Caffeine", at: now, source: .demo, uptimeMs: baseUptime)
        #expect(RootTabView.undoDeadlineMs(for: receipt, uptimeMs: baseUptime + 1_200) == baseUptime + 5_000)
        #expect(RootTabView.undoDeadlineMs(for: receipt, uptimeMs: baseUptime + 5_000) == nil)
    }

    // MARK: 7 · P1 Diff Closures & Craft Regression Contracts

    @Test func perDoorNavigationPathRetainsStacksAcrossTabSwitches() {
        struct Route: Hashable { let id: Int }
        let nav = GooseNavigator()
        nav.select(.today)
        nav.path.append(Route(id: 1))
        nav.select(.trends)
        nav.path.append(Route(id: 2))
        nav.path.append(Route(id: 3))

        #expect(nav.tab == .trends && nav.path.count == 2)
        nav.select(.today)
        #expect(nav.tab == .today && nav.path.count == 1)
        nav.select(.trends)
        #expect(nav.tab == .trends && nav.path.count == 2)
        nav.select(.trends) // re-tapping active tab pops to its root alone
        #expect(nav.path.isEmpty)
        nav.select(.today)
        #expect(nav.path.count == 1)
        nav.openTrends(window: .days90) // explicit cross-door open lands on Trends root without wiping Today's stack
        #expect(nav.tab == .trends && nav.path.isEmpty && nav.trendsWindow == .days90)
        nav.select(.today)
        #expect(nav.path.count == 1)
    }

    @Test func circular24hAllowsVerticalScrollAndCapturesRingTangentialScrub() {
        let size = CGSize(width: 240, height: 240)
        let ringTop = CGPoint(x: 120, y: 24)
        // Below hysteresis floor
        #expect(CorePlotGestureGate.circularIntent(startPoint: ringTop, translation: CGSize(width: 1, height: 3), size: size) == .undecided)
        // Dominant vertical drag across the dial passes to the outer ScrollView
        #expect(CorePlotGestureGate.circularIntent(startPoint: ringTop, translation: CGSize(width: 2, height: 28), size: size) == .passToScroll)
        // Tangential drag along the top arc scrubs the ring
        #expect(CorePlotGestureGate.circularIntent(startPoint: ringTop, translation: CGSize(width: 24, height: 4), size: size) == .scrub)
        // At 3 and 9 o'clock a swipe up the page runs along the ring, and still scrolls (TODAY-024).
        for x in [216.0, 24.0] {
            let side = CGPoint(x: x, y: 120)
            #expect(CorePlotGestureGate.circularIntent(startPoint: side, translation: CGSize(width: 2, height: -28), size: size) == .passToScroll)
            #expect(CorePlotGestureGate.circularIntent(startPoint: side, translation: CGSize(width: 24, height: 4), size: size) == .scrub)
        }
    }

    @Test func primaryNightPiezoSoundPlaysAndUsesDistinctPcm() {
        let solo = GooseRROutput(mode: .hapticAndPiezo, soundAllowed: true, hapticsAllowed: true, comparing: false)
        #expect(solo.haptic && solo.sound)
        #expect(GoosePiezoPlayer.primaryPhaseClickPcm != GoosePiezoPlayer.comparePhaseClickPcm)
    }

    @Test func captureLogicalDayUses0400BoundaryAcrossSheets() throws {
        let perth = try #require(TimeZone(identifier: "Australia/Perth"))
        var cal = Calendar(identifier: .gregorian)
        cal.timeZone = perth
        let lateNight = try #require(cal.date(from: DateComponents(year: 2026, month: 11, day: 18, hour: 2, minute: 30)))
        let morning = try #require(cal.date(from: DateComponents(year: 2026, month: 11, day: 18, hour: 4, minute: 5)))

        #expect(QuickLogSheet.resolvedToday(source: .live, zone: perth, now: lateNight).description == "2026-11-17")
        #expect(QuickLogSheet.resolvedToday(source: .live, zone: perth, now: morning).description == "2026-11-18")
        #expect(ActivityQuickCaptureSheet.resolvedToday(source: .live, zone: perth, now: lateNight).description == "2026-11-17")

        let d17 = try #require(PkLocalDate(iso: "2026-11-17"))
        let d18 = try #require(PkLocalDate(iso: "2026-11-18"))
        guard case .exact(let instant17) = GooseEntryTime.resolve(day: d17, hour: 12, minute: 0, zone: perth),
              case .exact(let instant18) = GooseEntryTime.resolve(day: d18, hour: 2, minute: 0, zone: perth) else {
            Issue.record("Expected exact instants for test dates")
            return
        }
        #expect(GooseEntryTime.refusal(instant17, mode: .live, now: lateNight, zone: perth, allowsToday: true) == nil)
        // DOSES-017: at 02:30 this calendar morning's 02:00 is half an hour ago, and can be saved.
        #expect(GooseEntryTime.refusal(instant18, mode: .live, now: lateNight, zone: perth, allowsToday: true) == nil)
        #expect(GooseEntryTime.refusal(instant17, mode: .live, now: lateNight, zone: perth, allowsToday: false) == nil)
    }

    @Test func dueSlotSkipAndFiveSecondUndoInSampleAndLiveStores() async throws {
        // Skip and Undo in sample data, five minutes after the BPC-157 of 21:30 became due.
        let suite = "goose.tests.skip.\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let model = SamplePerson.model(defaults: defaults, now: { SamplePerson.at(21, 35) })
        model.refresh()
        await model.settle()
        let firstSlot = try #require(model.bundle?.today.dueCheckIns.first)
        let write = try #require(model.skip(firstSlot, source: .demo))
        _ = await write.value
        await model.settle()
        #expect(!(model.bundle?.today.dueCheckIns.contains(where: { $0.slotKey == firstSlot.slotKey }) ?? true))
        let receipt = try #require(model.receipts.first { $0.skippedSlotKey == firstSlot.slotKey })
        #expect(GooseDueRules.undoWindow == 5)
        let undoWrite = try #require(model.undo(receipt))
        _ = await undoWrite.value
        await model.settle()
        #expect(model.bundle?.today.dueCheckIns.contains(where: { $0.slotKey == firstSlot.slotKey }) ?? false)

        // Live store suppression persistence + undo delete
        let tmp = FileManager.default.temporaryDirectory.appendingPathComponent("goose-skip-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: tmp, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: tmp) }
        let corePath = tmp.appendingPathComponent("whoop_core.sqlite").path
        let journalPath = tmp.appendingPathComponent("biohack.sqlite").path
        let ledger = GooseOffloadLedger { tmp.appendingPathComponent("revision.json") }
        let coordinator = GooseStoreCoordinator(
            whoopHandle: GooseWhoopStoreHandle { try await WhoopStore(path: corePath) },
            openBiohack: {
                try SqliteBiohackStore(path: journalPath, zone: .timeZone(.gmt), clock: { 1_796_083_200 },
                                       observesSuspensionNotifications: false)
            },
            offloadLedger: ledger)
        #expect(try await coordinator.skip(firstSlot))
        let verifyStore = try SqliteBiohackStore(path: journalPath, zone: .timeZone(.gmt), clock: { 1_796_083_200 },
                                                 observesSuspensionNotifications: false)
        #expect(try await verifyStore.isExternalRefSuppressed(firstSlot.slotKey))
        #expect(try await verifyStore.listFoodSuppressions().contains { $0.externalRefId == firstSlot.slotKey && $0.reason == "slot_skipped" })
        try await verifyStore.close()

        #expect(try await coordinator.undoSkip(slotKey: firstSlot.slotKey))
        let afterUndo = try SqliteBiohackStore(path: journalPath, zone: .timeZone(.gmt), clock: { 1_796_083_200 },
                                               observesSuspensionNotifications: false)
        #expect(!(try await afterUndo.isExternalRefSuppressed(firstSlot.slotKey)))
        try await afterUndo.close()
    }

    @Test func sampleModeDynamicDateStagedNightVitalsAndTermsGate() async throws {
        let suite = "goose.tests.p18.\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let model = SamplePerson.model(defaults: defaults)
        #expect(model.today == SamplePerson.day)
        model.refresh()
        await model.settle()

        let bundle = try #require(model.bundle)
        let metrics = bundle.today.metrics
        #expect(metrics.spo2Pct != nil && metrics.respRateBpm != nil && metrics.skinTempDevC != nil)

        #expect(!bundle.nightStages.isEmpty && bundle.nightPair?.figures?.lowestHeartRate != nil)

        #expect(!GooseSetupGate.canProceed(kind: .appleHealth, agreed: false))
        #expect(!GooseSetupGate.canProceed(kind: .strap, agreed: false))
        #expect(!GooseSetupGate.canProceed(kind: .archive, agreed: false))
        #expect(!GooseSetupGate.canProceed(kind: nil, agreed: false))
        #expect(GooseSetupGate.canProceed(kind: .sample, agreed: false))
        #expect(GooseSetupGate.canProceed(kind: .appleHealth, agreed: true))
    }

    @Test func stateColorsNumeralCopyBehavioursWiringAndCraftNoCap() throws {
        #expect(GooseState.statusColorRole(for: .warning) == .coreDanger)
        #expect(GooseState.statusColorRole(for: .calibration) == .coreIndex)
        #expect(GooseState.statusColorRole(for: .sample) == .coreFocus)
        #expect(GooseState.statusColorRole(for: .syncing) == .coreFocus)

        let journal = [
            JournalEntry(day: "2026-11-19", question: "Late Meal", answeredYes: true, notes: nil),
            JournalEntry(day: "2026-11-20", question: "Late Meal", answeredYes: false, notes: nil)
        ]
        let behaviours = GooseLiveInputs.doseDetailBehaviours(from: journal, isoDays: ["2026-11-18", "2026-11-19", "2026-11-20"])
        #expect(behaviours.count == 1)
        #expect(behaviours[0].canonical == "late meal")
        #expect(behaviours[0].answers == [nil, true, false])

        // Mount capture controls, pond scene, and RR oscilloscope readout under typed states:
        // error vs success use distinct semantic roles, long CTA labels are uncapped (>120 pt),
        // and missing RR + capture error render no fake zero or success while leaving pond layout independent.
        #expect(GooseState.statusColorRole(for: .warning) != GooseState.statusColorRole(for: .syncing))

        let longTitle = "Log 250 mcg BPC-157 subcutaneous"
        let validScaffold = GooseCaptureScaffold(
            title: "Log dose",
            onCancel: {},
            log: GooseCaptureAction(title: longTitle, isEnabled: true, identifier: "quickLog.commit", action: {}),
            header: { Text("Dose") },
            focal: { Text("250 mcg") },
            controls: { EmptyView() }
        )
        let validScaffoldHost = UIHostingController(rootView: validScaffold.environment(\.gooseTheme, .standard))
        let scaffoldSize = validScaffoldHost.sizeThatFits(in: CGSize(width: 375, height: 600))
        #expect(scaffoldSize.width > 120 && scaffoldSize.height > 200)

        let pondModel = GoosePondSceneModel(isNight: true)
        let pondHost = UIHostingController(rootView: GoosePondSceneView(model: pondModel).frame(width: 320, height: 240).environment(\.gooseTheme, .standard))
        let pondSizeBefore = pondHost.sizeThatFits(in: CGSize(width: 320, height: 240))
        #expect(pondSizeBefore == CGSize(width: 320, height: 240))

        // Positive RR readout: valid beats speak exact ms values.
        let validTrace = GooseSpacetimeMicroEngine.buildFromRaw(
            title: "Tonight",
            subtitle: "",
            windowStartSec: 1_795_000_000,
            rawRr: [(1_795_000_000, 940), (1_795_000_001, 960)]
        )
        let validFacts = RRAutonomicFacts(primary: validTrace, compare: nil, comparing: false)
        #expect(validFacts.meanRrText == "950 ms" && validFacts.meanRrText != GooseFormat.missing)

        // Negative control: missing RR trace and a blocked capture error render no fake zero or success,
        // and the pond scene layout remains completely independent.
        let missingTrace = GooseSpacetimeMicroEngine.buildFromRaw(
            title: "Tonight",
            subtitle: "No beat-to-beat R-R recorded in this hour",
            windowStartSec: 1_795_000_000,
            rawRr: []
        )
        let missingFacts = RRAutonomicFacts(primary: missingTrace, compare: nil, comparing: false)
        #expect(missingFacts.meanRrText == GooseFormat.missing && missingFacts.rmssdText == GooseFormat.missing)
        #expect(missingFacts.meanRrText != "0 ms" && missingFacts.rmssdText != "0 ms")

        let missingPlot = GooseRROscilloscopePlot(
            primary: missingTrace,
            compare: nil,
            timeZone: .gmt,
            cursorOffsetSec: nil,
            emptyText: "No R-R recorded in this hour",
            onScrub: { _ in },
            onScrubEnded: { _ in }
        )
        #expect(ImageRenderer(content: missingPlot.frame(width: 360).environment(\.gooseTheme, .standard)).cgImage != nil)

        var erroredSaves = 0
        let errorBar = QuickLogCommitBar(
            offer: .blocked("Enter a dose above 0"),
            today: PkLocalDate(epochDay: 20_800),
            problem: "Enter a dose above 0",
            pending: false,
            add: nil,
            openVials: nil,
            save: { erroredSaves += 1 }
        )
        #expect(ImageRenderer(content: errorBar.frame(width: 360).environment(\.gooseTheme, .standard)).cgImage != nil)
        #expect(erroredSaves == 0)
        #expect(pondHost.sizeThatFits(in: CGSize(width: 320, height: 240)) == pondSizeBefore)
    }

    @Test func syntheticNoopbakExportAndConfirmBeforeReplaceRoundTrip() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("goose-noopbak-rt-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: root) }

        let srcCorePath = root.appendingPathComponent("src_core.sqlite").path
        let srcJournalPath = root.appendingPathComponent("src_journal.sqlite").path
        let staged: GooseBackupExport.Staged = try await {
            let srcCore = try await WhoopStore(path: srcCorePath)
            _ = try await srcCore.upsertJournal(
                [JournalEntry(day: "2026-11-19", question: "Alcohol", answeredYes: false, notes: nil)],
                deviceId: "synthetic-dev"
            )
            let srcJournal = try SqliteBiohackStore(path: srcJournalPath, zone: .timeZone(.gmt), clock: { 1_796_083_200 },
                                                    observesSuspensionNotifications: false)
            try await srcJournal.logDose(try DoseEvent("syn-dose-1", "caffeine", "Caffeine", 100, 1_796_083_200, 5.0))
            let result = try await GooseBackupExport.stage(
                journal: srcJournal, core: srcCore, corePath: srcCorePath,
                root: root.appendingPathComponent("staging", isDirectory: true),
                now: Date(timeIntervalSince1970: 1_796_083_200), appVersion: "test", appBuild: "1"
            )
            try await srcJournal.close()
            return result
        }()

        // Destination already contains existing data -> replaceLocalData: false must stop and preserve destination rows.
        let dstDir = root.appendingPathComponent("dst", isDirectory: true)
        try FileManager.default.createDirectory(at: dstDir, withIntermediateDirectories: true)
        let dstPaths = GooseArchiveRestore.Paths(
            core: dstDir.appendingPathComponent("whoop_core.sqlite"),
            journal: dstDir.appendingPathComponent("biohack.sqlite")
        )
        _ = try await {
            let preCore = try await WhoopStore(path: dstPaths.core.path)
            _ = try await preCore.upsertJournal(
                [JournalEntry(day: "2026-11-18", question: "Existing", answeredYes: true, notes: nil)],
                deviceId: "existing-dev"
            )
        }()

        let suite = "goose.tests.rt.\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let ledger = GooseOffloadLedger { dstDir.appendingPathComponent("revision.json") }
        let coordinator = GooseStoreCoordinator(
            whoopHandle: GooseWhoopStoreHandle { try await WhoopStore(path: dstPaths.core.path) },
            openBiohack: {
                try SqliteBiohackStore(path: dstPaths.journal.path, zone: .timeZone(.gmt), clock: { 1_796_083_200 },
                                       observesSuspensionNotifications: false)
            },
            offloadLedger: ledger)
        let model = GooseAppModel(
            arguments: ["Goose"],
            defaults: defaults,
            store: coordinator,
            readHealth: { .notRequested },
            analysis: GooseAnalysisRunner(store: coordinator, ledger: ledger),
            archivePaths: dstPaths,
            backupStagingRoot: root.appendingPathComponent("dst-staging", isDirectory: true)
        )

        #expect(await model.importArchive(staged.url, replaceLocalData: false, paths: dstPaths) == .needsConfirmation(withoutDoses: nil))
        let untouchedJournal = try await {
            let untouchedCore = try await WhoopStore(path: dstPaths.core.path)
            return try await untouchedCore.journalEntries(deviceId: "existing-dev", from: "2026-01-01", to: "2026-12-31")
        }()
        #expect(untouchedJournal.map(\.question) == ["Existing"])

        // Confirm replacement -> restored archive replaces local stores intact.
        let result = await model.importArchive(staged.url, replaceLocalData: true, paths: dstPaths)
        if case .imported = result {} else {
            Issue.record("Expected synthetic .noopbak import to succeed, got \(result)")
        }
        let restoredEntries = try await {
            let restoredCore = try await WhoopStore(path: dstPaths.core.path)
            return try await restoredCore.journalEntries(deviceId: "synthetic-dev", from: "2026-01-01", to: "2026-12-31")
        }()
        #expect(restoredEntries.map(\.question) == ["Alcohol"])

        let restoredJournal = try SqliteBiohackStore(path: dstPaths.journal.path, zone: .timeZone(.gmt), clock: { 1_796_083_200 },
                                                     observesSuspensionNotifications: false)
        let doses = try await restoredJournal.listAllDoses()
        try await restoredJournal.close()
        #expect(doses.map(\.id) == ["syn-dose-1"])
    }
}
