import Foundation
import GooseBiohack
import SwiftUI
import Testing
@testable import GooseiOS

/// The gates that stop the shell's clocks where nobody can see them.
struct GooseClockGateTests {
    // MARK: Active door

    @Test func onlyTheLitDoorIsActive() {
        for selected in RootTabView.Tab.allCases {
            let active = RootTabView.Tab.allCases.filter { GooseDoorActivity.isActive($0, selected: selected) }
            #expect(active == [selected])
        }
    }

    @Test func aBackgroundDoorIsInactiveWhileTheSelectedDoorIsActive() {
        let selected = RootTabView.Tab.journal
        #expect(!GooseDoorActivity.isActive(.today, selected: selected))
        #expect(GooseDoorActivity.isActive(.journal, selected: selected))
    }

    @Test func outsideTheDoorsEveryClockMayRun() {
        // Setup, the arrival and the shell's own sheets set no door: the default keeps them ticking.
        #expect(EnvironmentValues().gooseDoorIsActive)
        var values = EnvironmentValues()
        values.gooseDoorIsActive = false
        #expect(!values.gooseDoorIsActive)
    }

    // MARK: Twin rest

    private func offsets(_ cadence: GooseTwinFrameSchedule.Cadence, count: Int, epoch: Date) -> [Double] {
        let entries = GooseTwinFrameSchedule(epoch: epoch, cadence: cadence).entries(from: epoch, mode: .normal)
        return entries.prefix(count).map { $0.timeIntervalSince(epoch) }
    }

    @Test func underLowPowerModeTheTwinWakesOnlyOnTheLifeTick() {
        let epoch = Date(timeIntervalSinceReferenceDate: 800_000_000)
        let rest = offsets(.rest, count: 5, epoch: epoch)
        let lead = GooseTwinFrameSchedule.boundaryLead
        let expected = [0, 1.6 + lead, 3.2 + lead, 4.8 + lead, 6.4 + lead]
        #expect(rest.count == 5)
        for (got, want) in zip(rest, expected) { #expect(abs(got - want) < 1e-6, "\(got) vs \(want)") }
        // Slower than every running loop, idle perch included: past its 14 s latch it never wakes for a micro frame.
        let restMinute = GooseTwinFrameSchedule(epoch: epoch, cadence: .rest).entries(from: epoch, mode: .normal)
            .prefix { $0.timeIntervalSince(epoch) < 60 }.count
        let perchMinute = GooseTwinFrameSchedule(epoch: epoch, cadence: .loop(.idlePerch)).entries(from: epoch, mode: .normal)
            .prefix { $0.timeIntervalSince(epoch) < 60 }.count
        #expect(restMinute == 38)
        #expect(restMinute < perchMinute)
    }

    @Test func aPausedTwinDrawsOnceAndStops() {
        let epoch = Date(timeIntervalSinceReferenceDate: 800_000_000)
        #expect(offsets(.paused, count: 5, epoch: epoch) == [0])
    }

    @Test func theDialIsOffScreenOnlyWhenItLeavesItsScrollViewport() {
        let dial = CGSize(width: 168, height: 168)
        // Outside any scroll view it always counts as on screen.
        #expect(GooseTwinFrameSchedule.isOnScreen(viewport: nil, size: dial))
        // The viewport in the dial's own coordinates: fully over it, overlapping its last row, then past it.
        #expect(GooseTwinFrameSchedule.isOnScreen(viewport: CGRect(x: 0, y: -200, width: 390, height: 800), size: dial))
        #expect(GooseTwinFrameSchedule.isOnScreen(viewport: CGRect(x: 0, y: 167, width: 390, height: 800), size: dial))
        #expect(!GooseTwinFrameSchedule.isOnScreen(viewport: CGRect(x: 0, y: 400, width: 390, height: 800), size: dial))
        #expect(!GooseTwinFrameSchedule.isOnScreen(viewport: CGRect(x: 0, y: -900, width: 390, height: 800), size: dial))
    }

    @Test func lowPowerModeIsOffUnlessTheShellSaysSo() {
        #expect(!EnvironmentValues().gooseLowPowerMode)
        var values = EnvironmentValues()
        values.gooseLowPowerMode = true
        #expect(values.gooseLowPowerMode)
    }

    // MARK: Pond

    @Test func thePondTicksAtOneHertzUnderLowPowerModeAndAtTheEngineRateOtherwise() {
        #expect(GoosePondTickRate.periodMs(running: true, lowPower: true) == 1_000)
        #expect(GoosePondTickRate.periodMs(running: true, lowPower: false) == GoosePondWorldEngine.worldTickPeriodMs)
        #expect(GoosePondWorldEngine.worldTickPeriodMs == 200)
    }

    @Test func thePondNeverTicksWhenItMustNotRun() {
        // Scene not active, or Reduce Motion: no tick, whatever the power mode.
        #expect(GoosePondTickRate.periodMs(running: false, lowPower: false) == nil)
        #expect(GoosePondTickRate.periodMs(running: false, lowPower: true) == nil)
    }

    // MARK: Undo countdown

    private func countdown(from start: Date, end: Date, running: Bool = true, limit: Int = 100) -> [Double] {
        Array(GooseCountdownSchedule(end: end, running: running).entries(from: start, mode: .normal).prefix(limit))
            .map { $0.timeIntervalSince(end) }
    }

    @Test func theCountdownStopsAtItsDeadline() {
        let end = Date(timeIntervalSinceReferenceDate: 800_000_000)
        let lead = GooseCountdownSchedule.boundaryLead
        let offsets = countdown(from: end.addingTimeInterval(-2.5), end: end)
        let expected = [-2.5, -2 + lead, -1 + lead, lead]
        #expect(offsets.count == expected.count)
        for (got, want) in zip(offsets, expected) { #expect(abs(got - want) < 1e-6, "\(got) vs \(want)") }
        // The last redraw lands after the deadline, so it reads nothing left and draws the row without its undo.
        #expect((offsets.last ?? 0) > 0)
    }

    @Test func aFifteenMinuteWindowRedrawsOncePerSecondAndThenNever() {
        let end = Date(timeIntervalSinceReferenceDate: 800_000_000)
        let offsets = countdown(from: end.addingTimeInterval(-899.5), end: end, limit: 2_000)
        // The start, one just past each of the 899 whole seconds still to go, and one just past the deadline.
        #expect(offsets.count == 901)
        #expect(offsets.allSatisfy { $0 <= GooseCountdownSchedule.boundaryLead + 1e-6 })
        for (earlier, later) in zip(offsets, offsets.dropFirst()) { #expect(later > earlier) }
    }

    @Test func eachRedrawShowsTheNextSecond() {
        let end = Date(timeIntervalSinceReferenceDate: 800_000_000)
        let schedule = GooseCountdownSchedule(end: end, running: true)
        // What the row reads at each redraw, on the redraw's own date: the same clock that timed it.
        let texts = schedule.entries(from: end.addingTimeInterval(-3.4), mode: .normal).prefix(100).map {
            DueStackRow.countdown(schedule.remainingMs(at: $0))
        }
        #expect(texts == ["0:04", "0:03", "0:02", "0:01", "0:00"])
    }

    @Test func theLastRedrawReadsTheDeadlinePassedHoweverItFires() throws {
        let end = Date(timeIntervalSinceReferenceDate: 800_000_000)
        let schedule = GooseCountdownSchedule(end: end, running: true)
        let last = Array(schedule.entries(from: end.addingTimeInterval(-2.5), mode: .normal).prefix(100)).last
        #expect(schedule.remainingMs(at: try #require(last)) == 0)
        #expect(schedule.remainingMs(at: end) == 0)
        #expect(schedule.remainingMs(at: end.addingTimeInterval(-0.001)) == 1)
        #expect(schedule.remainingMs(at: end.addingTimeInterval(-14.2)) == 14_200)
    }

    @Test func anExpiredCountdownDrawsOnceAndNeverTicks() {
        let end = Date(timeIntervalSinceReferenceDate: 800_000_000)
        #expect(countdown(from: end.addingTimeInterval(5), end: end) == [5])
        #expect(countdown(from: end.addingTimeInterval(GooseCountdownSchedule.boundaryLead), end: end).count == 1)
    }

    @Test func behindAnotherDoorTheCountdownDrawsOnceAndWaits() {
        let end = Date(timeIntervalSinceReferenceDate: 800_000_000)
        #expect(countdown(from: end.addingTimeInterval(-60), end: end, running: false) == [-60])
    }

    @Test func theDeadlineMovesFromTheUptimeClockToTheWallClock() {
        let now = Date(timeIntervalSinceReferenceDate: 800_000_000)
        let schedule = GooseCountdownSchedule(deadlineUptimeMs: 12_345_000, nowUptimeMs: 12_340_500, now: now, running: true)
        #expect(abs(schedule.end.timeIntervalSince(now) - 4.5) < 1e-6)
    }
}
