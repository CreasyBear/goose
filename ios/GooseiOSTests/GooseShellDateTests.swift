import Foundation
import SQLite3
import GooseAppState
import GooseBiohack
import GooseCore
import Testing
import WhoopStore
@testable import GooseiOS

/// The selected day on Today and Trends (Android's date stepper and its `followToday` resume rule).
@Suite(.serialized) // some tests hold store locks, which would stall a parallel neighbour
struct GooseShellDateTests {
    private func day(_ iso: String) throws -> PkLocalDate { try #require(PkLocalDate(iso: iso)) }

    @Test func followTodayFollowsTodayKeepsAPastDayAndNeverSitsAfterToday() throws {
        let old = try day("2026-12-08"), new = try day("2026-12-09")
        #expect(GooseAppModel.followToday(selected: old, oldToday: old, newToday: new) == new)
        let past = try day("2026-12-03")
        #expect(GooseAppModel.followToday(selected: past, oldToday: old, newToday: new) == past)
        // Today moving back (live -> demo) pulls a later selection down to it.
        #expect(GooseAppModel.followToday(selected: try day("2026-12-05"), oldToday: old, newToday: try day("2026-11-20"))
            == (try day("2026-11-20")))
    }

    @Test func aDayEndsAtFourTheNextMorningThroughDst() throws {
        let zone = try #require(TimeZone(identifier: "America/New_York"))
        let end = { (iso: String) in GooseStoreCoordinator.lastSecond(of: try self.day(iso), zone) }
        // The clocks change at 02:00, so the long and the short day are the ones that began the morning before.
        #expect(try end("2026-10-31") - end("2026-10-30") == 25 * 3_600) // fall back
        #expect(try end("2026-03-07") - end("2026-03-06") == 23 * 3_600) // spring forward
        let next = Calendar(identifier: .gregorian)
            .dateComponents(in: zone, from: Date(timeIntervalSince1970: TimeInterval(try end("2026-11-01") + 1)))
        #expect(next.day == 2 && next.hour == 4 && next.minute == 0)
    }

    @MainActor
    private func demoModel(pinned: Bool = true) throws -> GooseAppModel {
        let now: () -> Date = pinned
            ? { (try? Self.local("2026-11-20", 14, 0, 0, .autoupdatingCurrent)) ?? Date() }
            : Date.init
        return GooseAppModel(arguments: [GooseAppModel.demoLaunchArgument],
                             defaults: try #require(UserDefaults(suiteName: "goose.tests.date.\(UUID().uuidString)")),
                             store: .inert, now: now)
    }

    @MainActor
    @Test func yesterdayShowsItsOwnNumbersAndTodayComesBack() async throws {
        let model = try demoModel(pinned: false)
        let todayIso = GooseStoreCoordinator.today(.live).description
        let yesterdayIso = model.today.plusDays(-1).description
        #expect(model.today == GooseStoreCoordinator.today(.live) && model.selectedDay == model.today)
        // Both days are read after the scoring that a new sample asks for, so no score changes in between.
        try await SamplePerson.scored(model)
        model.refresh()
        await model.settle()
        let todayBundle = try #require(model.selectedBundle)

        model.stepDay(1) // the future is clamped
        #expect(model.selectedDay == model.today)

        model.stepDay(-1)
        #expect(model.selectedBundle == nil) // never today's numbers under yesterday's date
        await model.settle()
        let yesterday = try #require(model.selectedBundle)
        #expect(yesterday.trends.endDayIso == yesterdayIso)
        let journal = try #require(todayBundle.inputs.trends.days.first { $0.dayIso == yesterdayIso })
        #expect(yesterday.today.metrics.hrvMs == journal.hrvMs && yesterday.today.metrics.recoveryPct == journal.recoveryPct)
        #expect(yesterday.today.metrics.recoveryPct != todayBundle.today.metrics.recoveryPct)
        let end = GooseStoreCoordinator.lastSecond(of: model.selectedDay, .current)
        #expect(yesterday.inputs.today.doses.allSatisfy { $0.takenAtEpochSec <= end })
        #expect(yesterday.inputs.foodDay.entries.allSatisfy { $0.loggedAtEpochSec <= end && $0.loggedAtEpochSec > end - 86_400 })
        #expect(model.bundle?.trends.endDayIso == todayIso) // actions and widgets stay on today

        model.resetToday()
        #expect(model.selectedDay == model.today && model.selectedBundle?.trends.endDayIso == todayIso)
    }

    /// R6-06-01: Doses and Food read the day Today selected, as Android's tabs take `selectedDate`. A past day is its own
    /// read (nothing after its last second, nil while it loads) and marks the page as history; today is the present bundle.
    @MainActor
    @Test func dosesAndFoodReadTheSelectedDay() async throws {
        let model = try demoModel()
        model.refresh()
        await model.settle()
        let present = try #require(model.presentBundle)
        #expect(model.pageBundle?.trends.endDayIso == "2026-11-20" && !model.showsPastDay)

        model.stepDay(-1)
        #expect(model.showsPastDay && model.pageBundle == nil) // never today's doses or meals under yesterday's date
        await model.settle()
        let past = try #require(model.pageBundle)
        let end = GooseStoreCoordinator.lastSecond(of: model.selectedDay, .current)
        #expect(past.trends.endDayIso == "2026-11-19" && past.substances.nowEpochSec == end && past.today.nowEpochSec == end)
        #expect(past.inputs.substances.doses.allSatisfy { $0.takenAtEpochSec <= end })
        #expect(past.inputs.foodDay.entries.allSatisfy { $0.loggedAtEpochSec <= end && $0.loggedAtEpochSec > end - 86_400 })
        #expect(model.presentBundle?.trends.endDayIso == present.trends.endDayIso) // actions keep the present

        model.resetToday()
        #expect(!model.showsPastDay && model.pageBundle?.trends.endDayIso == "2026-11-20")
    }

    /// A dose page opened from a past day is that day's journal as of its last second: no later dose or night, for the
    /// day bundle's own compound and for one read on demand; today's page comes back unchanged with today.
    @MainActor
    @Test func aPastDaysDosePageNeverCountsALaterDay() async throws {
        let model = try demoModel()
        model.refresh()
        await model.settle()
        let present = try #require(model.pageBundle)
        let own = present.doseDetail.snapshot.compoundId
        let presentPage = try #require(model.doseDetail(own))
        let other = try #require(present.inputs.today.doses.map(\.compoundId).first { $0 != own }
            .map { PkCompoundCatalog.findByIdOrAlias($0)?.id ?? $0 })
        await model.loadDoseDetail(other)
        let presentOther = try #require(model.doseDetail(other))

        model.stepDay(-2)
        #expect(model.doseDetail(own) == nil) // nothing from today while the day loads
        await model.settle()
        let page = try #require(model.pageBundle)
        let start = try #require(PkLocalDate(iso: page.inputs.doseDetail.startDayIso))
        let days = Int(model.selectedDay.epochDay - start.epochDay + 1)
        #expect(page.inputs.doseDetail.doseTaken.count == days)
        #expect(page.inputs.doseDetail.outcomes.allSatisfy { $0.values.count == days })
        let pastOwn = try #require(model.doseDetail(own))
        #expect(pastOwn.snapshot.days <= days && pastOwn.snapshot.startDayIso < presentPage.snapshot.startDayIso)
        let end = GooseStoreCoordinator.lastSecond(of: model.selectedDay, .current)
        #expect(page.inputs.today.doses.allSatisfy { $0.takenAtEpochSec <= end })
        #expect(model.doseDetail(other) == nil)
        await model.loadDoseDetail(other)
        let pastOther = try #require(model.doseDetail(other))
        #expect(pastOther.snapshot.days <= days && pastOther.snapshot.startDayIso < presentOther.snapshot.startDayIso)

        model.resetToday()
        #expect(model.doseDetail(own)?.snapshot.days == presentPage.snapshot.days)
        #expect(model.doseDetail(other)?.snapshot.days == presentOther.snapshot.days)
    }

    /// Doses' and Food's own day (Android f01-f04): it starts on Today's selected day, a page step moves it alone (Today's
    /// selection and bundle never change), the page reads that day (nil while it loads, its own dose pages), the explicit
    /// return to today is the page's alone, and leaving the door discards it.
    @MainActor
    @Test func aPageStepIsThePagesAloneAndLeavingDiscardsIt() async throws {
        let model = try demoModel()
        model.refresh()
        await model.settle()
        model.stepDay(-1)
        await model.settle()
        let shared = try #require(model.selectedBundle)
        #expect(model.pageDay == model.selectedDay && model.pageBundle?.trends.endDayIso == "2026-11-19")

        model.stepPage(-2)
        #expect(model.pageDay.description == "2026-11-17" && model.selectedDay.description == "2026-11-19")
        #expect(model.pageBundle == nil && model.showsPastDay) // never the shared day's numbers under the page's date
        await model.settle()
        let page = try #require(model.pageBundle)
        let end = GooseStoreCoordinator.lastSecond(of: model.pageDay, .current)
        #expect(page.trends.endDayIso == "2026-11-17" && page.substances.nowEpochSec == end)
        #expect(page.inputs.substances.doses.allSatisfy { $0.takenAtEpochSec <= end })
        #expect(model.selectedBundle?.trends.endDayIso == shared.trends.endDayIso) // Today and Trends untouched
        let own = page.doseDetail.snapshot.compoundId
        #expect(model.doseDetail(own) != nil)

        model.stepPage(5) // clamped at today
        #expect(model.pageDay == model.today && model.selectedDay.description == "2026-11-19" && !model.showsPastDay)
        model.stepPage(-1)
        model.resetPage() // "Go to today to log" / the page's date label
        #expect(model.pageDay == model.today && model.pageBundle?.trends.endDayIso == "2026-11-20")
        #expect(model.selectedDay.description == "2026-11-19")

        model.stepPage(-3)
        model.leavePage() // the door was left
        #expect(model.pageOverride == nil && model.pageDay.description == "2026-11-19")
        #expect(model.pageBundle?.trends.endDayIso == "2026-11-19")
    }

    /// M:323 date retention: Journal's stepped day and sticky segment survive segment switches, pushes, sheets,
    /// resumes, reselects, and switches to other dock doors. Only an explicit `leavePage()` discards `pageOverride`.
    @MainActor
    @Test func theJournalDaySurvivesASegmentSwitchAPushAndASheetAndOnlyLeavingDiscardsIt() async throws {
        let model = try demoModel()
        model.refresh()
        await model.settle()
        let nav = GooseNavigator()
        var doorLeaves = 0
        nav.onJournalLeft = { doorLeaves += 1 }
        model.stepDay(-1) // Today on the 19th
        await model.settle()

        nav.select(.journal)
        #expect(model.pageDay.description == "2026-11-19") // entry inherits Today's day
        model.stepPage(-2)
        await model.settle()
        #expect(model.pageOverride?.description == "2026-11-17" && model.pageBundle?.trends.endDayIso == "2026-11-17")

        nav.selectJournal(.food) // Doses -> Food
        #expect(model.pageOverride?.description == "2026-11-17" && model.pageBundle?.food.dayIso == "2026-11-17")
        #expect(model.selectedDay.description == "2026-11-19") // Today and Trends never see Journal's step
        nav.selectJournal(.doses) // and back
        #expect(model.pageOverride?.description == "2026-11-17")

        nav.open(.instrument(.timeline36h)) // a pushed page
        #expect(model.pageDay.description == "2026-11-17")
        nav.path.removeLast()
        let pageBundle = try #require(model.pageBundle)
        nav.modal = .capture(GooseCaptureRequest(target: try #require(GooseEntryTarget.past(pageBundle)), mode: .dose))
        #expect(model.pageDay.description == "2026-11-17") // the shell's capture sheet
        nav.modal = .calendar(.page) // and its calendar, opened and swiped away without a pick
        #expect(model.pageDay.description == "2026-11-17" && !nav.chrome.showsCaptureBar)
        nav.modal = nil
        #expect(nav.chrome.showsCaptureBar)
        model.scenePhaseChanged(.active) // a resume
        nav.select(.journal) // a reselect
        #expect(model.pageOverride?.description == "2026-11-17")

        nav.select(.trends) // M:323: switching doors retains both the selected biological date and Journal's sticky segment
        #expect(doorLeaves == 1)
        #expect(model.pageOverride?.description == "2026-11-17" && model.pageDay.description == "2026-11-17")
        #expect(model.selectedDay.description == "2026-11-19")
        #expect(nav.journalSegment == .doses)

        // A day chosen on Today is the day Journal opens on, whatever its own arrows showed (DOSES-050).
        nav.select(.today)
        model.stepDay(-2)
        #expect(model.pageOverride == nil && model.pageDay.description == "2026-11-17")
        model.stepDay(2)
        model.stepPage(-2)
        #expect(model.pageDay.description == "2026-11-17" && model.selectedDay.description == "2026-11-19")

        // Explicit `leavePage()` (e.g. session reset) still clears the override back to Today's selected day.
        nav.select(.journal)
        model.leavePage()
        #expect(model.pageOverride == nil && model.pageDay.description == "2026-11-19")
    }

    /// The capture bar names the day it logs on and opens a sheet for exactly that day, from the page under it: Today's
    /// shared day on Today, Journal's own day on Journal (dose first on Doses, meal first on Food), nothing on Trends or
    /// More.
    @MainActor
    @Test func theCaptureBarLogsOnTheDayShownUnderIt() async throws {
        let model = try demoModel()
        model.refresh()
        await model.settle()
        let today = try #require(GooseCaptureContext.resolve(tab: .today, segment: .doses, model: model))
        #expect(today.badge == "Today" && today.shortBadge == "Today" && today.spokenDay == nil)
        #expect(today.request == GooseCaptureRequest(target: .present(.live), mode: .dose))
        #expect(GooseCaptureContext.resolve(tab: .trends, segment: .doses, model: model) == nil)
        #expect(GooseCaptureContext.resolve(tab: .more, segment: .food, model: model) == nil)

        // Journal on Food starts on the meal side, on the same present day.
        let food = try #require(GooseCaptureContext.resolve(tab: .journal, segment: .food, model: model))
        #expect(food.badge == "Today" && food.request?.mode == .meal && food.request?.target.pastDay == nil)

        // A past day on Today: the date bar's words, that day's target, and no request while its read is in flight.
        model.stepDay(-1)
        let loading = try #require(GooseCaptureContext.resolve(tab: .today, segment: .doses, model: model))
        #expect(loading.badge == "Thu 19 Nov" && loading.request == nil)
        await model.settle()
        let past = try #require(GooseCaptureContext.resolve(tab: .today, segment: .doses, model: model))
        // The spoken day is the full date, year included.
        let nineteenth = GooseFormat.fullDay(try day("2026-11-19"))
        #expect(past.badge == "Thu 19 Nov" && past.shortBadge == "19 Nov" && past.spokenDay == nineteenth)
        #expect(past.spokenDay?.contains("2026") == true)
        #expect(past.request?.target.pastDay?.description == "2026-11-19" && past.request?.target.source == .live)

        // Journal's own step moves Journal's bar alone: Today's bar still logs on the 19th.
        model.stepPage(-2)
        await model.settle()
        let journal = try #require(GooseCaptureContext.resolve(tab: .journal, segment: .doses, model: model))
        #expect(journal.badge == "Tue 17 Nov" && journal.request?.target.pastDay?.description == "2026-11-17")
        #expect(GooseCaptureContext.resolve(tab: .today, segment: .doses, model: model)?.request?.target.pastDay?.description
            == "2026-11-19")
        // Negative control: the two bars disagree here, so a bar that read the wrong scope would be caught above.
        #expect(journal.request != past.request)
        #expect(GooseSpacing.coreOrbIOS >= 44) // Apple's hit floor
    }

    /// Mega-closeout round 2, #14: a whole live → sample → live round trip on the model. More's strap controls go the
    /// instant sample data is asked for (the mode may still say live while a write drains), stay gone through sample,
    /// and come back only once the model has settled on live again. Written against the request and the mode together,
    /// so it holds whether the model flips its mode at once or after a drain.
    @MainActor
    @Test func strapControlsLeaveAtTheSampleRequestAndReturnOnlyInSettledLive() async throws {
        let model = GooseAppModel(arguments: ["Goose"],
                                  defaults: try #require(UserDefaults(suiteName: "goose.tests.strap.\(UUID().uuidString)")))
        let whenLive: Set<GooseStrapControl> = [.connect, .historyAckGate, .persistentWritesGate] // no link in a test host
        #expect(model.mode == .live && model.strapControls == whenLive)

        model.prefs.demoMode = true // asked for sample data
        #expect(model.strapControls.isEmpty, "controls outlived the request; mode \(model.mode)")
        await model.settle()
        #expect(model.mode == .demo && model.strapControls.isEmpty)

        model.prefs.demoMode = false // asked for live data again
        // Until the mode is live again there are no controls; this loop sees every step of the way back.
        var steps = 0
        while model.mode != .live, steps < 200 {
            #expect(model.strapControls.isEmpty, "controls came back before live settled")
            await model.settle()
            try await Task.sleep(nanoseconds: 20_000_000)
            steps += 1
        }
        #expect(model.mode == .live && !model.prefs.demoMode && model.strapControls == whenLive)
        await model.settle()
        // Negative control: the request alone empties the set while the mode still says live, which a rule reading the
        // mode alone cannot do.
        #expect(GooseInSample.isSample(shows: .live, isRequested: true, isSwitching: false))
        #expect(!GooseInSample.isSample(shows: .live, isRequested: false, isSwitching: false))
    }

    /// The date bar's calendar pick is one bounded step: it lands on the picked day, never after today, on its own scope.
    /// These are the calendar sheet's own calls (`GooseDateStepper.Scope`), the same ones the date bar steps with.
    @MainActor
    @Test func aCalendarPickLandsOnThatDayAndNeverAfterToday() async throws {
        let model = try demoModel()
        model.refresh()
        await model.settle()
        let shared = GooseDateStepper.Scope.shared, page = GooseDateStepper.Scope.page
        shared.select(try day("2026-11-03"), model) // a multi-week jump back
        #expect(model.selectedDay.description == "2026-11-03" && shared.day(model) == model.selectedDay)
        shared.select(try day("2026-11-12"), model) // and forward
        #expect(model.selectedDay.description == "2026-11-12")
        shared.select(try day("2026-12-25"), model) // a day after today is clamped to today
        #expect(model.selectedDay == model.today && model.selectedDay.description == "2026-11-20")
        #expect(shared.limit(model) == model.today && page.limit(model) == model.journalToday)
        page.select(try day("2026-11-01"), model) // Journal's scope: its own day, Today untouched
        #expect(model.pageDay.description == "2026-11-01" && model.selectedDay == model.today && page.day(model) == model.pageDay)
        page.select(try day("2027-01-01"), model)
        #expect(model.pageDay == model.journalToday)
        // The sheet's Today action is the scope's reset. Journal's own day goes back alone; a day chosen on Today is the day
        // Journal opens on, whatever its own arrows showed (DOSES-050).
        page.step(-2, model)
        page.reset(model)
        #expect(model.pageDay == model.journalToday && model.selectedDay == model.today)
        shared.step(-4, model)
        page.step(-2, model)
        #expect(model.pageDay.description == "2026-11-14" && model.selectedDay.description == "2026-11-16")
        shared.reset(model)
        #expect(model.selectedDay == model.today && model.pageDay == model.journalToday)
    }

    /// The link read from a real strap's state, and a new link never inherits what the last one had finished.
    @MainActor
    @Test func theStrapStatusFollowsTheLink() {
        let live = LiveState()
        func link() -> GooseStrapStatus.Link { GooseStrapStatus.read(live).link }
        #expect(link() == .searching)
        live.connected = true
        #expect(link() == .connecting)
        live.historyReady = true
        live.backfilling = true
        #expect(link() == .connected && GooseStrapStatus.read(live).syncing)
        live.radio = .off
        #expect(link() == .bluetoothOff)
        live.radio = .refused
        #expect(link() == .bluetoothRefused)
    }

    @Test func aMissingValueIsADash() {
        #expect(GooseFormat.missing == "—")
    }

    /// Doses and Food share the 04:00 logical day with Today: at 00:01 and 02:30 the present journal stays on the
    /// logical day (one step back reaches the logical day before); at 04:00 Today and a present journal roll together,
    /// while a browsed past day stays; an explicit Today selection is inherited; a source switch never shows the other
    /// source's rows under the journal's date.
    @MainActor
    @Test func journalsAreCivilWhileTodayIsLogical() async throws {
        let zone = TimeZone.autoupdatingCurrent
        var clock = try Self.local("2026-11-17", 23, 59, 0, zone)
        let model = GooseAppModel(arguments: ["Goose"],
                                  defaults: try #require(UserDefaults(suiteName: "goose.tests.journal.\(UUID().uuidString)")),
                                  now: { clock })
        model.refresh()
        await model.settle()
        #expect(model.today.description == "2026-11-17" && model.journalToday.description == "2026-11-17")
        #expect(model.pageDay.description == "2026-11-17" && model.pageBundle?.trends.endDayIso == "2026-11-17")

        // 00:01: midnight does NOT advance the logical day; Today and Journal stay on the 17th.
        clock = try Self.local("2026-11-18", 0, 1, 0, zone)
        model.scenePhaseChanged(.active)
        await model.settle()
        #expect(model.today.description == "2026-11-17" && model.selectedDay.description == "2026-11-17")
        #expect(model.journalToday.description == "2026-11-17" && model.pageDay.description == "2026-11-17" && !model.showsPastDay)
        #expect(model.pageBundle?.trends.endDayIso == "2026-11-17" && model.pageBundle?.mode == .live)

        // One step back is the 16th, read as history; next returns to the logical 17th; next again is clamped.
        model.stepPage(-1)
        #expect(model.pageDay.description == "2026-11-16" && model.showsPastDay)
        await model.settle()
        let past = try #require(model.pageBundle)
        #expect(past.trends.endDayIso == "2026-11-16" && past.substances.nowEpochSec == GooseStoreCoordinator.lastSecond(of: model.pageDay, zone))
        #expect(model.selectedDay.description == "2026-11-17") // Today untouched
        model.stepPage(1)
        model.stepPage(1)
        #expect(model.pageDay.description == "2026-11-17" && !model.showsPastDay)

        // 02:30: nothing moves.
        clock = try Self.local("2026-11-18", 2, 30, 0, zone)
        model.scenePhaseChanged(.active)
        #expect(model.today.description == "2026-11-17" && model.pageDay.description == "2026-11-17")

        // 03:59 -> 04:00: Today and present Journal roll together to the 18th; an explicitly browsed past day stays put.
        clock = try Self.local("2026-11-18", 3, 59, 59, zone)
        model.scenePhaseChanged(.active)
        #expect(model.today.description == "2026-11-17" && model.pageDay.description == "2026-11-17")
        clock = try Self.local("2026-11-18", 4, 0, 0, zone)
        model.scenePhaseChanged(.active)
        #expect(model.today.description == "2026-11-18" && model.selectedDay.description == "2026-11-18")
        #expect(model.pageDay.description == "2026-11-18" && !model.showsPastDay)
        model.stepPage(-2) // the 16th, browsed
        clock = try Self.local("2026-11-19", 4, 0, 0, zone)
        model.scenePhaseChanged(.active)
        #expect(model.journalToday.description == "2026-11-19" && model.pageDay.description == "2026-11-16")
        await model.settle()
        #expect(model.pageBundle?.trends.endDayIso == "2026-11-16")
        model.resetPage() // the explicit return to the present: logical today
        #expect(model.pageDay.description == "2026-11-19" && model.today.description == "2026-11-19")

        // An explicit Today selection is inherited exactly on the next entry.
        model.stepDay(-3)
        model.leavePage()
        #expect(model.pageDay.description == "2026-11-16")

        // Source switch on that day: nothing from live under it while demo loads, then demo's own; and back.
        model.prefs.demoMode = true
        #expect(model.pageDay.description == "2026-11-16" && model.pageBundle == nil)
        await model.settle()
        #expect(model.mode == .demo && model.pageBundle?.storesId == model.store.id && model.pageBundle?.trends.endDayIso == "2026-11-16")
        model.prefs.demoMode = false
        #expect(model.pageBundle == nil)
        await model.settle()
        #expect(model.mode == .live && model.pageBundle?.storesId == model.store.id && model.pageBundle?.trends.endDayIso == "2026-11-16")
    }

    /// Fast taps: every selection cancels the read before it, and the day that lands is the last one chosen.
    @MainActor
    @Test func aSlowerReadNeverOverwritesANewerSelection() async throws {
        let model = try demoModel()
        model.refresh()
        await model.settle()
        for _ in 0..<4 { model.stepDay(-1) }
        model.stepDay(1)
        #expect(model.selectedDay.description == "2026-11-17")
        await model.settle()
        #expect(model.selectedBundle?.trends.endDayIso == "2026-11-17" && model.dayBundle?.trends.endDayIso == "2026-11-17")
    }

    /// A day before the first one in the stores has nothing: honest nils, never borrowed numbers.
    @MainActor
    @Test func aDayWithNoDataBuildsEmpty() async throws {
        let bundle = try await SamplePerson.stores().bundle(day: try day("2026-08-01"))
        let m = bundle.today.metrics
        #expect(m.recoveryPct == nil && m.hrvMs == nil && m.restingHrBpm == nil && m.sleepMinutes == nil && m.dayStrain == nil)
        #expect(bundle.inputs.trends.days.allSatisfy { $0.hrvMs == nil && $0.recoveryPct == nil && $0.sleepMinutes == nil })
        #expect(bundle.inputs.today.doses.isEmpty && bundle.inputs.foodDay.entries.isEmpty && bundle.isPastDay)
        #expect(bundle.trends.endDayIso == "2026-08-01")
    }

    // MARK: Logical day (LogicalDay.kt: the date of now − 4 h)

    private static func local(_ iso: String, _ h: Int, _ m: Int = 0, _ sec: Int = 0, _ zone: TimeZone) throws -> Date {
        let d = try #require(PkLocalDate(iso: iso))
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = zone
        let parts = d.description.split(separator: "-").compactMap { Int($0) }
        return try #require(calendar.date(from: DateComponents(year: parts[0], month: parts[1], day: parts[2], hour: h, minute: m,
                                                               second: sec)))
    }

    @Test func liveTodayRollsAtFourInTheMorningLikeAndroid() throws {
        let perth = try #require(TimeZone(identifier: "Australia/Perth"))
        func today(_ iso: String, _ h: Int, _ m: Int = 0, _ s: Int = 0) throws -> String {
            GooseStoreCoordinator.today(.live, now: try Self.local(iso, h, m, s, perth), in: perth).description
        }
        #expect(try today("2026-11-17", 23, 59) == "2026-11-17")
        #expect(try today("2026-11-18", 1) == "2026-11-17") // the reviewer's case
        #expect(try today("2026-11-18", 3, 59, 59) == "2026-11-17")
        #expect(try today("2026-11-18", 4) == "2026-11-18")
        // The present bundle, its aggregation and its writes stay on the calendar day.
        #expect(GooseStoreCoordinator.calendarDay(.live, now: try Self.local("2026-11-18", 1, 0, 0, perth), in: perth).description
            == "2026-11-18")

        // New York springs forward from 02:00 to 03:00. The logical day still rolls at wall-clock 04:00 EDT.
        let ny = try #require(TimeZone(identifier: "America/New_York"))
        #expect(GooseStoreCoordinator.today(.live, now: try Self.local("2026-03-08", 3, 59, 59, ny), in: ny).description == "2026-03-07")
        #expect(GooseStoreCoordinator.today(.live, now: try Self.local("2026-03-08", 4, 30, 0, ny), in: ny).description == "2026-03-08")
        #expect(GooseStoreCoordinator.today(.live, now: try Self.local("2026-03-08", 5, 0, 0, ny), in: ny).description == "2026-03-08")
        #expect(GooseStoreCoordinator.today(.live, now: try Self.local("2026-03-09", 4, 0, 0, ny), in: ny).description == "2026-03-09")
    }

    /// Launch and resume either side of 04:00 on the phone's own zone, with a pinned clock: on today the selection
    /// follows only once 04:00 passes; a browsed past day stays.
    @MainActor
    @Test func selectionAndResumeFollowTheLogicalDay() throws {
        let zone = TimeZone.autoupdatingCurrent
        var clock = try Self.local("2026-11-18", 1, 0, 0, zone)
        let model = GooseAppModel(arguments: ["Goose"],
                                  defaults: try #require(UserDefaults(suiteName: "goose.tests.logical.\(UUID().uuidString)")),
                                  now: { clock })
        #expect(model.mode == .live && model.today.description == "2026-11-17" && model.selectedDay == model.today)
        model.stepDay(1) // no later day yet at 01:00
        #expect(model.selectedDay.description == "2026-11-17")

        clock = try Self.local("2026-11-18", 3, 59, 59, zone)
        model.scenePhaseChanged(.active)
        #expect(model.today.description == "2026-11-17" && model.selectedDay.description == "2026-11-17")
        clock = try Self.local("2026-11-18", 4, 0, 0, zone)
        model.scenePhaseChanged(.active)
        #expect(model.today.description == "2026-11-18" && model.selectedDay.description == "2026-11-18")

        model.stepDay(-2) // browse back to Nov 16, then the next morning's resume keeps it
        clock = try Self.local("2026-11-19", 4, 0, 0, zone)
        model.scenePhaseChanged(.active)
        #expect(model.today.description == "2026-11-19" && model.selectedDay.description == "2026-11-16")
    }

    // MARK: Live <-> demo on the same past day

    /// Switching source on the same historical day never shows the old source's numbers: nil at once, the new source's
    /// day after it settles, in both directions; and a late completion from the old source is dropped.
    @MainActor
    @Test func aSourceSwitchNeverShowsTheOldSourcesDay() async throws {
        let zone = TimeZone.autoupdatingCurrent
        let clock = try Self.local("2026-11-15", 12, 0, 0, zone)
        let model = GooseAppModel(arguments: ["Goose"],
                                  defaults: try #require(UserDefaults(suiteName: "goose.tests.switch.\(UUID().uuidString)")),
                                  now: { clock })
        model.refresh()
        for _ in 0..<5 { model.stepDay(-1) }
        await model.settle()
        let live = try #require(model.selectedBundle)
        #expect(live.mode == .live && live.trends.endDayIso == "2026-11-10")

        model.prefs.demoMode = true // live -> demo; Nov 10 is past in both, so it stays selected
        #expect(model.selectedDay.description == "2026-11-10")
        #expect(model.selectedBundle == nil)
        await model.settle()
        let demo = try #require(model.selectedBundle)
        // Both are drawn in the same way. What tells them apart is the stores they were read from.
        #expect(demo.mode == .live && demo.storesId == model.store.id && demo.storesId != live.storesId && demo.trends.endDayIso == "2026-11-10")

        model.publishDay(live) // the live read landing late
        #expect(model.selectedBundle?.storesId == demo.storesId && model.dayBundle?.storesId == demo.storesId)

        model.prefs.demoMode = false // demo -> live
        #expect(model.selectedDay.description == "2026-11-10")
        #expect(model.selectedBundle == nil)
        model.publishDay(demo) // the demo read landing late
        #expect(model.selectedBundle == nil)
        await model.settle()
        #expect(model.selectedBundle?.storesId == live.storesId && model.selectedBundle?.trends.endDayIso == "2026-11-10")
    }
    // MARK: Present-day writes across the civil midnight

    /// 23:59:59 → resume at 01:00 (before the 04:00 logical rollover): a meal logged at once, before any refresh settles,
    /// lands in the strap store's SQLite on the civil day of its own timestamp, nothing on the evening's date, while
    /// Today/Trends keep the logical day until 04:00. Logging while browsing an older day changes nothing.
    @MainActor
    @Test func aMealAfterMidnightIsStoredOnItsOwnCivilDay() async throws {
        let zone = TimeZone.autoupdatingCurrent
        var clock = try Self.local("2026-11-17", 23, 59, 59, zone)
        let model = GooseAppModel(arguments: ["Goose"],
                                  defaults: try #require(UserDefaults(suiteName: "goose.tests.civil.\(UUID().uuidString)")),
                                  now: { clock })
        model.refresh()
        await model.settle()
        #expect(model.today.description == "2026-11-17" && model.bundle?.food.dayIso == "2026-11-17")

        clock = try Self.local("2026-11-18", 1, 0, 0, zone)
        model.scenePhaseChanged(.active)
        let tag = UUID().uuidString
        let at = Int64(clock.timeIntervalSince1970)
        func meal(_ name: String, _ at: Int64) -> GooseFoodEntry {
            GooseFoodEntry(id: "", loggedAtEpochSec: at, name: "\(name) \(tag)", kcal: 300, proteinG: 10, carbsG: 30, fatG: 10)
        }
        #expect(await model.logFood(meal("resumed", at), caffeine: nil, source: .live)?.value == .saved) // before the resume refresh settles
        model.stepDay(-1) // browsing Nov 16
        #expect(await model.logFood(meal("browsing", at + 60), caffeine: nil, source: .live)?.value == .saved)

        let store = try await GooseWhoopStoreHandle.shared.store()
        var rows: [FoodLogEntry] = []
        for _ in 0..<100 {
            rows = try await store.foodLogEntries(from: "2026-11-15", to: "2026-11-19").filter { $0.name.hasSuffix(tag) }
            if rows.count == 2 { break }
            try await Task.sleep(for: .milliseconds(50))
        }
        #expect(rows.count == 2)
        #expect(rows.allSatisfy { $0.day == "2026-11-17" })
        #expect(Set(rows.map(\.loggedAt)) == [Int(at), Int(at) + 60])
        #expect(try await store.foodLogEntries(from: "2026-11-18", to: "2026-11-18").filter { $0.name.hasSuffix(tag) }.isEmpty)

        await model.settle()
        #expect(model.bundle?.food.dayIso == "2026-11-17") // the present bundle shares the 04:00 logical day
        #expect(model.today.description == "2026-11-17" && model.selectedDay.description == "2026-11-16")
        model.resetToday()
        await model.settle()
        #expect(model.selectedBundle?.trends.endDayIso == "2026-11-17") // Today/Trends stay on the logical day

        clock = try Self.local("2026-11-18", 4, 0, 0, zone)
        model.scenePhaseChanged(.active)
        #expect(model.today.description == "2026-11-18" && model.selectedDay.description == "2026-11-18")
        _ = try await store.deleteFoodLogEntries(ids: rows.map(\.id))
    }
    /// The present bundle follows the civil midnight on resume even though the 04:00 logical day has not rolled.
    @MainActor
    @Test func resumeAfterMidnightRefreshesThePresentDayAlone() async throws {
        let zone = TimeZone.autoupdatingCurrent
        var clock = try Self.local("2026-11-17", 23, 59, 59, zone)
        let model = GooseAppModel(arguments: ["Goose"],
                                  defaults: try #require(UserDefaults(suiteName: "goose.tests.civil2.\(UUID().uuidString)")),
                                  now: { clock })
        model.refresh()
        await model.settle()
        clock = try Self.local("2026-11-18", 1, 0, 0, zone)
        model.scenePhaseChanged(.active)
        await model.settle()
        #expect(model.bundle?.food.dayIso == "2026-11-17")
        #expect(model.today.description == "2026-11-17" && model.selectedBundle?.trends.endDayIso == "2026-11-17")
        // Doses and Food share the 04:00 logical today before 04:00.
        #expect(!model.showsPastDay && model.pageBundle?.trends.endDayIso == "2026-11-17"
            && model.pageBundle?.food.dayIso == "2026-11-17")
    }
    // MARK: Source identity for writes

    /// A Food write carries the source of the data it was entered against and runs only while that source is the current,
    /// loaded one, then always against it. Synthetic: the test host's own strap SQLite and the sample's.
    @MainActor
    @Test func foodWritesNeverCrossStores() async throws {
        let model = GooseAppModel(arguments: ["Goose"],
                                  defaults: try #require(UserDefaults(suiteName: "goose.tests.source.\(UUID().uuidString)")))
        let tag = UUID().uuidString
        func meal(_ name: String) -> GooseFoodEntry {
            GooseFoodEntry(id: "", loggedAtEpochSec: Int64(Date().timeIntervalSince1970), name: "\(name) \(tag)", kcal: 200,
                           proteinG: 5, carbsG: 20, fatG: 5)
        }
        model.prefs.demoMode = true
        await model.settle()
        #expect(model.mode == .demo && model.presentBundle != nil)

        // Demo -> live while the live store is still loading: the stale demo page offers nothing and every write is refused.
        model.prefs.demoMode = false
        #expect(model.presentBundle == nil)
        #expect(model.logFood(meal("demo-stale"), caffeine: GooseAppModel.caffeineDose(for: meal("demo-stale"), mg: 80), source: .demo) == nil)
        #expect(model.logFood(meal("live-before-load"), caffeine: nil, source: .live) == nil)
        await model.settle()
        #expect(await model.logFood(meal("live-ok"), caffeine: nil, source: .live)?.value == .saved) // same source works

        // Accepted, then the source flips before the write runs: it still lands in the store it was entered against.
        let racing = model.logFood(meal("live-then-switch"), caffeine: nil, source: .live)
        #expect(racing != nil)
        model.prefs.demoMode = true // live -> demo
        #expect(model.logFood(meal("live-stale"), caffeine: nil, source: .live) == nil)
        await model.settle()
        #expect(await racing?.value == .saved) // committed to live although demo is current now
        #expect(model.liveReceipts(at: Date()).allSatisfy { $0.source == .demo })
        #expect(await model.logFood(meal("demo-ok"), caffeine: nil, source: .demo)?.value == .saved)
        await model.settle()
        #expect(Set((model.presentBundle?.inputs.foodDay.entries ?? []).map(\.name).filter { $0.hasSuffix(tag) }) == ["demo-ok \(tag)"])

        let departing = model.logFood(meal("demo-then-switch"), caffeine: nil, source: .demo)
        #expect(departing != nil)
        // Rapid switches: nothing is accepted from either side until a source settles.
        model.prefs.demoMode = false
        model.prefs.demoMode = true
        model.prefs.demoMode = false
        #expect(model.logFood(meal("rapid-demo"), caffeine: nil, source: .demo) == nil)
        #expect(model.logFood(meal("rapid-live"), caffeine: nil, source: .live) == nil)
        await model.settle()

        #expect(await departing?.value == .saved)
        #expect(model.liveReceipts(at: Date()).allSatisfy { $0.source == .live })
        let store = try await GooseWhoopStoreHandle.shared.store()
        // A food write lands on the 04:00 biological day (`GooseStoreCoordinator.logFood`), which is the previous
        // calendar date before 04:00 local; reading back by the calendar date lost both rows at that hour.
        let today = GooseStoreCoordinator.today(.live).description
        func liveNames() async throws -> Set<String> {
            Set(try await store.foodLogEntries(from: "2000-01-01", to: "2100-01-01").map(\.name).filter { $0.hasSuffix(tag) })
        }
        let expected: Set<String> = ["live-ok \(tag)", "live-then-switch \(tag)"]
        var live: Set<String> = []
        for _ in 0..<100 where live != expected {
            try await Task.sleep(for: .milliseconds(50))
            live = try await liveNames()
        }
        try await Task.sleep(for: .milliseconds(500)) // anything late would have landed by now
        live = try await liveNames()
        #expect(live == expected)
        let rows = try await store.foodLogEntries(from: today, to: today).filter { $0.name.hasSuffix(tag) }
        #expect(rows.count == 2)

        model.prefs.demoMode = true
        await model.settle()
        let demo = Set((model.presentBundle?.inputs.foodDay.entries ?? []).map(\.name).filter { $0.hasSuffix(tag) })
        #expect(demo.isEmpty)
        _ = try await store.deleteFoodLogEntries(ids: rows.map(\.id))
    }
    /// Doses: Log, Take and Undo keep the source they were made against. Live is an isolated per-test SQLite biohack store,
    /// demo the sample's own. Refused writes return false and leave receipts in place; accepted ones land in their
    /// own store only, and in-flight completions never surface in the other mode.
    @MainActor
    @Test func doseWritesAndUndoNeverCrossStores() async throws {
        // Pin inside sample-person.json's evening due window (bpc_157 at 21:30) so `dueCheckIns.first` is always deterministic.
        let fixedNow = SamplePerson.at(21, 35)
        let fixedEpochSec = Int64(fixedNow.timeIntervalSince1970)
        try await withScratchLiveStores("doses", clock: fixedNow, refreshLive: false) { scratch in
            let model = scratch.model
            let base = 1_000 + Double(Int.random(in: 0..<1_000_000)) / 1_000_000 // amounts unique to this run
            let amounts = (0..<9).map { base + Double($0) }
            func dose(_ k: Int) -> GooseDoseRecord {
                GooseDoseRecord(id: UUID().uuidString, compoundId: "caffeine", amount: amounts[k], unit: .mg, takenAtEpochSec: fixedEpochSec)
            }
            @MainActor func liveAmounts() async throws -> Set<Double> {
                Set(try await scratch.listAllDoses().map(\.doseAmount).filter(amounts.contains))
            }
            @MainActor func receipt(_ source: GooseDataMode, after count: Int) async throws -> GooseUndoReceipt {
                for _ in 0..<100 where model.receipts.count <= count { try await Task.sleep(for: .milliseconds(50)) }
                return try #require(model.receipts.last { $0.source == source })
            }
            @MainActor func until(_ ok: () async throws -> Bool) async throws {
                for _ in 0..<100 { if try await ok() { return }; try await Task.sleep(for: .milliseconds(50)) }
            }

            model.prefs.demoMode = true
            await model.settle()
            let page = try #require(model.presentBundle), slot = try #require(page.substances.dueCheckIns.first), shown = page.today.shownDoses

            // Demo -> live while live loads: the page has nothing to act on and every write is refused.
            model.prefs.demoMode = false
            #expect(model.presentBundle == nil)
            #expect(model.logDose(dose(0), source: .demo) == nil)
            #expect(model.logDose(dose(1), source: .live) == nil)
            #expect(model.takeAll([slot], shown: shown, source: .demo, onReceipt: { _ in }) == nil)
            await model.settle()

            // Same-source live: log lands, Undo removes it from the live store.
            let log2 = await model.logDose(dose(2), source: .live)?.value
            #expect(log2 == .saved)
            let r2 = try await receipt(.live, after: 0)
            try await until { try await liveAmounts().contains(amounts[2]) }
            let afterLog2 = try await liveAmounts()
            #expect(afterLog2 == [amounts[2]])
            let undo2 = await model.undo(r2)?.value
            #expect(undo2 == .saved)
            try await until { try await !liveAmounts().contains(amounts[2]) }
            let afterUndo2 = try await liveAmounts()
            #expect(afterUndo2.isEmpty)

            // A live receipt survives a switch to demo untouched: Undo there is refused and the receipt stays.
            let held = model.receipts.count
            let log3 = await model.logDose(dose(3), source: .live)?.value
            #expect(log3 == .saved)
            let r3 = try await receipt(.live, after: held)
            try await until { try await liveAmounts().contains(amounts[3]) }
            model.prefs.demoMode = true // live -> demo
            #expect(model.undo(r3) == nil && model.receipts.contains(r3))
            #expect(model.logDose(dose(4), source: .live) == nil)
            await model.settle()
            #expect(model.liveReceipts(at: fixedNow).allSatisfy { $0.source == .demo })
            #expect(model.undo(r3) == nil, "a receipt of the user's own dose was undone in the sample")
            let before = model.receipts.count
            let takeDemo = await model.takeAll([slot], shown: shown, source: .demo, onReceipt: { _ in })?.value
            #expect(takeDemo == .saved)
            let sampleTake = try await receipt(.demo, after: before)
            let log5 = await model.logDose(dose(5), source: .demo)?.value
            #expect(log5 == .saved)
            await model.settle()
            let sameSession = try #require(model.presentBundle).inputs.substances.doses
            #expect(Set(sameSession.map(\.amount).filter(amounts.contains)) == [amounts[5]])
            #expect(sameSession.contains { $0.externalRefId == slot.slotKey })
            let undoSample = await model.undo(sampleTake)?.value
            #expect(undoSample == .saved)
            await model.settle()
            #expect(model.presentBundle?.inputs.substances.doses.contains { $0.externalRefId == slot.slotKey } == false)

            // Rapid switches end live: nothing from either side is accepted until it settles.
            model.prefs.demoMode = false
            model.prefs.demoMode = true
            model.prefs.demoMode = false
            #expect(model.logDose(dose(6), source: .demo) == nil)
            #expect(model.logDose(dose(7), source: .live) == nil)
            #expect(model.takeAll([slot], shown: shown, source: .demo, onReceipt: { _ in }) == nil)
            #expect(model.undo(r3) == nil)
            await model.settle()

            // Back on live, its receipt is offered again and its Undo reaches the live store.
            #expect(model.liveReceipts(at: fixedNow).contains(r3))
            let undo3 = await model.undo(r3, within: GooseAppModel.undoWindow)?.value
            #expect(undo3 == .saved)
            try await until { try await liveAmounts().isEmpty }
            try await Task.sleep(for: .milliseconds(500)) // anything late would have landed by now
            let finalAmounts = try await liveAmounts()
            #expect(finalAmounts.isEmpty)
            let finalDoses = try await scratch.listAllDoses()
            #expect(finalDoses.allSatisfy { $0.externalRefId != slot.slotKey })

            model.prefs.demoMode = true
            await model.settle()
            let demo = try #require(model.presentBundle).inputs.substances.doses
            #expect(demo.allSatisfy { !amounts.contains($0.amount) })
            #expect(demo.allSatisfy { $0.externalRefId != slot.slotKey })
        }
    }
    // MARK: Persistence contract (admission, commit, refresh)

    /// A writer lock another connection holds (`BEGIN IMMEDIATE`), as a contending process would.
    private final class WriterLock {
        private var db: OpaquePointer?
        init(_ path: String) throws {
            guard sqlite3_open(path, &db) == SQLITE_OK, sqlite3_exec(db, "BEGIN IMMEDIATE", nil, nil, nil) == SQLITE_OK else {
                if db != nil { sqlite3_close(db); db = nil }
                throw GooseStoreError.unavailable
            }
        }
        func release() { sqlite3_exec(db, "COMMIT", nil, nil, nil); sqlite3_close(db); db = nil }
        deinit { if db != nil { release() } }
    }

    /// Real isolated per-test live stores (`WhoopStore` and `SqliteBiohackStore`) wired into `GooseStoreCoordinator` and
    /// `GooseAppModel`, preventing cross-test mutation of the shared Simulator container behind `JournalContainerMarker`.
    @MainActor
    private final class ScratchLiveStores {
        let root: URL
        let corePath: String
        let journalPath: String
        let clock: Date
        let whoopHandle: GooseWhoopStoreHandle
        let coordinator: GooseStoreCoordinator
        let model: GooseAppModel
        private let openBiohack: @Sendable () throws -> SqliteBiohackStore
        private let defaults: UserDefaults
        private let pages: UserDefaults
        private let defaultsSuite: String
        private let pagesSuite: String

        init(name: String, clock: Date = SamplePerson.at(21, 35), zone: TimeZone = .current) throws {
            let root = FileManager.default.temporaryDirectory
                .appendingPathComponent("goose-shell-date-\(name)-\(UUID().uuidString)", isDirectory: true)
            try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
            let corePath = root.appendingPathComponent("whoop.sqlite").path
            let journalPath = root.appendingPathComponent(GooseStoreCoordinator.biohackFileName).path
            let clockSec = Int64(clock.timeIntervalSince1970)
            let whoopHandle = GooseWhoopStoreHandle { try await WhoopStore(path: corePath) }
            let ledgerURL = root.appendingPathComponent("goose-offload-ledger.json")
            let ledger = GooseOffloadLedger { ledgerURL }
            let openBiohack: @Sendable () throws -> SqliteBiohackStore = {
                try SqliteBiohackStore(
                    path: journalPath,
                    zone: .timeZone(zone),
                    clock: { clockSec },
                    observesSuspensionNotifications: false
                )
            }
            let coordinator = GooseStoreCoordinator(
                whoopHandle: whoopHandle,
                openBiohack: openBiohack,
                offloadLedger: ledger,
                admission: GooseWriterAdmission(),
                revisions: GooseStoreRevisions(),
                clock: { clock }
            )
            let defaultsSuite = "goose.tests.\(name).\(UUID().uuidString)"
            let pagesSuite = "\(defaultsSuite).pages"
            let defaults = try #require(UserDefaults(suiteName: defaultsSuite))
            let pages = try #require(UserDefaults(suiteName: pagesSuite))
            let model = GooseAppModel(
                arguments: ["Goose"],
                defaults: defaults,
                store: coordinator,
                liveActivity: GooseLiveActivityController(driver: UnavailableLiveActivityDriver()),
                now: { clock },
                readHealth: { .notRequested },
                requestHealth: { .notRequested },
                analysis: GooseAnalysisRunner(store: coordinator, ledger: ledger),
                archivePaths: GooseArchiveRestore.Paths(
                    core: URL(fileURLWithPath: corePath),
                    journal: URL(fileURLWithPath: journalPath)
                ),
                backupStagingRoot: root.appendingPathComponent("staging", isDirectory: true),
                ownPages: pages,
                ownFiles: .folder(root.appendingPathComponent("files", isDirectory: true)),
                sampleRoot: root.appendingPathComponent("sample", isDirectory: true)
            )
            self.root = root
            self.corePath = corePath
            self.journalPath = journalPath
            self.clock = clock
            self.whoopHandle = whoopHandle
            self.coordinator = coordinator
            self.model = model
            self.openBiohack = openBiohack
            self.defaults = defaults
            self.pages = pages
            self.defaultsSuite = defaultsSuite
            self.pagesSuite = pagesSuite
        }

        func listAllDoses() async throws -> [DoseEvent] {
            let store = try openBiohack()
            let rows = try await store.listAllDoses()
            try? await store.close()
            return rows
        }

        func liveDoses(_ amount: Double) async throws -> Int {
            try await listAllDoses().filter { $0.doseAmount == amount }.count
        }

        func liveMeals(_ name: String) async throws -> Int {
            try await whoopHandle.store().foodLogEntries(from: "2000-01-01", to: "2100-01-01").filter { $0.name == name }.count
        }

        func close() async {
            await model.settle()
            try? await coordinator.closeForGood()
            defaults.removePersistentDomain(forName: defaultsSuite)
            pages.removePersistentDomain(forName: pagesSuite)
            try? FileManager.default.removeItem(at: root)
        }
    }

    /// The caffeine of a meal as the capture sheet hands it over: under an id its form made.
    private static func formCaffeine(for entry: GooseFoodEntry, mg: Double) -> GooseDoseRecord? {
        var dose = GooseAppModel.caffeineDose(for: entry, mg: mg)
        dose?.id = "dose-\(UUID().uuidString.lowercased())"
        return dose
    }

    @MainActor
    private func withScratchLiveStores(
        _ name: String,
        clock: Date = SamplePerson.at(21, 35),
        refreshLive: Bool = true,
        _ body: @MainActor (ScratchLiveStores) async throws -> Void
    ) async throws {
        let scratch = try ScratchLiveStores(name: name, clock: clock)
        do {
            if refreshLive {
                scratch.model.refresh()
                await scratch.model.settle()
                #expect(scratch.model.presentBundle?.mode == .live)
            }
            try await body(scratch)
            await scratch.close()
        } catch {
            await scratch.close()
            throw error
        }
    }

    /// Repro 1: Undo while the dose store is locked fails visibly; the row, the receipt and the error all survive a switch
    /// away and back, the error shows only in live, and the retry removes exactly that row and consumes the receipt.
    @MainActor
    @Test func undoThatFailsKeepsItsReceiptAndCanBeRetried() async throws {
        let mg = 273 + Double(Int.random(in: 1..<100_000)) / 1_000_000
        try await withScratchLiveStores("undo") { scratch in
            let model = scratch.model
            let clock = scratch.clock
            let dose = GooseDoseRecord(id: UUID().uuidString, compoundId: "caffeine", amount: mg, unit: .mg,
                                       takenAtEpochSec: Int64(clock.timeIntervalSince1970))
            let logged = await model.logDose(dose, source: .live)?.value
            #expect(logged == .saved)
            let receipt = try #require(model.receipts.last { $0.source == .live })
            let dosesAfterLog = try await scratch.liveDoses(mg)
            #expect(dosesAfterLog == 1)

            let lock = try WriterLock(scratch.journalPath)
            let undo = try #require(model.undo(receipt))
            #expect(model.writing && model.undo(receipt) == nil) // no double submit while it runs
            let undoFailure = await undo.value
            lock.release()
            guard case .failed = undoFailure else { Issue.record("undo under a held lock did not fail"); return }
            #expect(model.receipts.contains(receipt) && model.visibleWriteError != nil)
            let dosesAfterFailedUndo = try await scratch.liveDoses(mg)
            #expect(dosesAfterFailedUndo == 1)

            model.prefs.demoMode = true
            await model.settle()
            #expect(model.visibleWriteError == nil && !model.liveReceipts(at: clock).contains(receipt))
            model.prefs.demoMode = false
            await model.settle()
            #expect(model.visibleWriteError != nil && model.liveReceipts(at: clock).contains(receipt))

            let retryUndo = await model.undo(receipt, within: GooseAppModel.undoWindow)?.value
            #expect(retryUndo == .saved)
            #expect(!model.receipts.contains(receipt) && model.visibleWriteError == nil)
            let dosesAfterRetry = try await scratch.liveDoses(mg)
            #expect(dosesAfterRetry == 0)
        }
    }

    /// Repro 2: a meal while the strap store is locked fails visibly with nothing written (no meal, no caffeine); the
    /// retry stores exactly one of each.
    @MainActor
    @Test func aMealThatFailsWritesNothingAndRetriesOnce() async throws {
        let name = "Chicken rice bowl \(UUID().uuidString.prefix(8))"
        let mg = 50 + Double(Int.random(in: 1..<100_000)) / 1_000_000
        try await withScratchLiveStores("meal") { scratch in
            let model = scratch.model
            let entry = GooseFoodEntry(id: "", loggedAtEpochSec: Int64(scratch.clock.timeIntervalSince1970), name: name, kcal: 620,
                                       proteinG: 42, carbsG: 70, fatG: 16)
            let lock = try WriterLock(scratch.corePath)
            let first = try #require(model.logFood(entry, caffeine: Self.formCaffeine(for: entry, mg: mg), source: .live))
            let firstOutcome = await first.value
            lock.release()
            guard case .failed = firstOutcome else { Issue.record("a meal under a held lock did not fail"); return }
            #expect(model.visibleWriteError != nil)
            let mealsBeforeRetry = try await scratch.liveMeals(name)
            let dosesBeforeRetry = try await scratch.liveDoses(mg)
            #expect(mealsBeforeRetry == 0)
            #expect(dosesBeforeRetry == 0)
            let retryOutcome = await model.logFood(entry, caffeine: Self.formCaffeine(for: entry, mg: mg), source: .live)?.value
            #expect(retryOutcome == .saved)
            let mealsAfterRetry = try await scratch.liveMeals(name)
            let dosesAfterRetry = try await scratch.liveDoses(mg)
            #expect(mealsAfterRetry == 1)
            #expect(dosesAfterRetry == 1)
            #expect(model.visibleWriteError == nil)
        }
    }

    /// Repro 3: a meal the store refuses (50,000 kcal) is a failure, and its caffeine is never logged.
    @MainActor
    @Test func aRejectedMealLogsNoCaffeine() async throws {
        let name = "Huge \(UUID().uuidString.prefix(8))"
        let mg = 137 + Double(Int.random(in: 1..<100_000)) / 1_000_000
        try await withScratchLiveStores("rejected") { scratch in
            let model = scratch.model
            let entry = GooseFoodEntry(id: "", loggedAtEpochSec: Int64(scratch.clock.timeIntervalSince1970), name: name, kcal: 50_000,
                                       proteinG: 0, carbsG: 0, fatG: 0)
            let outcome = await model.logFood(entry, caffeine: Self.formCaffeine(for: entry, mg: mg), source: .live)?.value
            guard case .failed(let message) = outcome else {
                Issue.record("a refused meal was not a failure"); return
            }
            #expect(message.contains("out of range"))
            let mealsCount = try await scratch.liveMeals(name)
            let dosesCount = try await scratch.liveDoses(mg)
            #expect(mealsCount == 0)
            #expect(dosesCount == 0)
        }
    }

    /// Partial: the meal is stored but its caffeine is not. The outcome says so; retrying the caffeine alone stores it
    /// without a second meal.
    @MainActor
    @Test func aMealWhoseCaffeineFailsIsAnExplicitPartialAndRetriesOnlyTheCaffeine() async throws {
        let name = "Partial \(UUID().uuidString.prefix(8))"
        let mg = 90 + Double(Int.random(in: 1..<100_000)) / 1_000_000
        try await withScratchLiveStores("partial") { scratch in
            let model = scratch.model
            let entry = GooseFoodEntry(id: "", loggedAtEpochSec: Int64(scratch.clock.timeIntervalSince1970), name: name, kcal: 400,
                                       proteinG: 10, carbsG: 50, fatG: 10)
            let lock = try WriterLock(scratch.journalPath)
            let first = try #require(model.logFood(entry, caffeine: Self.formCaffeine(for: entry, mg: mg), source: .live))
            let firstOutcome = await first.value
            lock.release()
            guard case .partial(let message) = firstOutcome else { Issue.record("not a partial"); return }
            #expect(message.contains("was saved, but its caffeine was not: The store was busy with another save."))
            let mealsBeforeRetry = try await scratch.liveMeals(name)
            let dosesBeforeRetry = try await scratch.liveDoses(mg)
            #expect(mealsBeforeRetry == 1)
            #expect(dosesBeforeRetry == 0)
            let caffeine = try #require(Self.formCaffeine(for: entry, mg: mg))
            let retryOutcome = await model.logDose(caffeine, source: .live, label: "Caffeine with \(name)")?.value
            #expect(retryOutcome == .saved)
            let mealsAfterRetry = try await scratch.liveMeals(name)
            let dosesAfterRetry = try await scratch.liveDoses(mg)
            #expect(mealsAfterRetry == 1)
            #expect(dosesAfterRetry == 1)
        }
    }
    @Test func caffeineAndDrinksGoOnlyWithTheMealTheyWereTypedFor() {
        var meal = FoodCaptureDraft()
        meal.fill(name: "Flat white", kcal: "120")
        (meal.caffeine, meal.drinks) = ("79,5", 2)
        #expect(meal.storedWithMeal == "79.5 mg caffeine · 2 alcoholic drinks")
        meal.fill(name: "Oat porridge", kcal: "350")
        #expect(meal.name == "Oat porridge" && meal.caffeine.isEmpty && meal.drinks == 0 && meal.storedWithMeal == nil)
        meal.caffeine = "8.0.0"
        #expect(meal.caffeineUnreadable, "a caffeine amount nobody can read was saved as none")
        meal.caffeine = "0"
        #expect(!meal.caffeineUnreadable && meal.storedWithMeal == nil)
    }

    /// The capture sheet's commit transitions: a full failure hands the draft back; a partial keeps a caffeine-only retry
    /// of the frozen submission through any number of further failures; only a save ends it.
    @Test func captureRetriesOnlyTheFrozenCaffeineAfterAPartialSave() throws {
        let entry = GooseFoodEntry(id: "", loggedAtEpochSec: 1_797_000_000, name: "Bowl", kcal: 460, proteinG: 0, carbsG: 0, fatG: 0)
        let s = FoodCommitSubmission(context: "live-0", entry: entry, caffeine: GooseAppModel.caffeineDose(for: entry, mg: 79))
        #expect(s.caffeine?.amount == 79 && s.caffeine?.takenAtEpochSec == entry.loggedAtEpochSec)

        #expect(FoodCommitPhase.submitting(s).after(.failed("x")) == (state: .editing, done: false))
        #expect(FoodCommitPhase.submitting(s).after(.saved).done)
        let saved = FoodCommitPhase.submitting(s).after(.partial("x"))
        #expect(saved.state == .mealSaved(s) && !saved.done)
        for again in [FoodCommitOutcome.failed("busy"), .partial("busy")] {
            let next = FoodCommitPhase.retryingCaffeine(s).after(again)
            #expect(next.state == .mealSaved(s) && !next.done) // never back to editing once the meal is stored
        }
        #expect(FoodCommitPhase.retryingCaffeine(s).after(.saved).done)
        #expect(FoodCommitPhase.submitting(s).isPending && FoodCommitPhase.retryingCaffeine(s).isPending)
        #expect(!FoodCommitPhase.mealSaved(s).isPending && !FoodCommitPhase<String>.editing.isPending)
    }
}
