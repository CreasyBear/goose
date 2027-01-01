import Foundation
import GooseBiohack
import Testing
@testable import GooseAppState

@Test(arguments: [
    ("America/New_York", "2026-03-08", "2026-03-08T05:00:00Z", "2026-03-09T04:00:00Z", "2026-03-08T04:00:00-04:00", "2026-03-08"),
    ("America/New_York", "2026-11-01", "2026-11-01T04:00:00Z", "2026-11-02T05:00:00Z", "2026-11-01T03:30:00-05:00", "2026-10-31"),
    ("Australia/Lord_Howe", "2026-10-04", "2026-10-03T13:30:00Z", "2026-10-04T13:00:00Z", "2026-10-04T04:00:00+11:00", "2026-10-04"),
    ("Australia/Lord_Howe", "2026-04-05", "2026-04-04T13:00:00Z", "2026-04-05T13:30:00Z", "2026-04-05T03:45:00+10:30", "2026-04-04"),
])
func civilAndLogicalDayAcrossTransitions(zoneName: String, day: String, start: String, end: String,
                                         time: String, logical: String) throws {
    let zone = try #require(TimeZone(identifier: zoneName))
    let parser = ISO8601DateFormatter()
    let window = DayWindow(for: day, in: zone)
    let interval = window.interval
    #expect(!window.containsExclusive(interval.start.addingTimeInterval(-1)))
    #expect(window.containsExclusive(interval.start))
    #expect(window.containsExclusive(interval.end.addingTimeInterval(-1)))
    #expect(!window.containsExclusive(interval.end))
    let instant = try #require(parser.date(from: time))
    #expect(interval.start == parser.date(from: start))
    #expect(interval.end == parser.date(from: end))
    #expect(interval.end.addingTimeInterval(-86_400) != interval.start)
    #expect(DayWindow.logicalDay(at: instant, in: zone) == logical)
    let elapsedRollover = instant.addingTimeInterval(-4 * 3_600)
        .formatted(Date.ISO8601FormatStyle(timeZone: zone).year().month().day())
    #expect(elapsedRollover != logical)
}

@Test func todayRequiresTheExactScheduleSlot() throws {
    let day = PkLocalDate(epochDay: 20_500)
    let now = day.atStartOfDay(.utc) + 12 * 3_600
    let schedule = GooseScheduleRecord(id: "coffee", compoundId: "caffeine", startEpochSec: now - 86_400,
                                       steps: [.init(stepIndex: 0, amount: 50, unit: .mg, intervalHours: 24, durationDays: 365)])
    var dose = GooseDoseRecord(id: "usual", compoundId: "caffeine", amount: 100, unit: .mg, takenAtEpochSec: now)
    let due = GooseScheduleSlots.pending(day: day, zone: .utc, schedules: [schedule], doses: [dose])
    let slot = try #require(due.first)
    #expect(slot.doseAmount == 50)
    #expect(slot.sameCompoundTakenTodayMg == 100)
    dose.scheduleId = schedule.id
    #expect(GooseScheduleSlots.pending(day: day, zone: .utc, schedules: [schedule], doses: [dose]) == due)
    dose.externalRefId = slot.slotKey
    #expect(GooseScheduleSlots.pending(day: day, zone: .utc, schedules: [schedule], doses: [dose]).isEmpty)
}


@Test(arguments: [(4 * 3_600, false), (8 * 3_600 - 1, false), (8 * 3_600, true)])
func todayUsesTheActualWeeklyWindow(offset: Int, due: Bool) throws {
    let day = try #require(PkLocalDate(iso: "2026-12-08"))
    let midnight = day.atStartOfDay(.utc)
    let tick = midnight + 20 * 3_600
    let now = midnight + Int64(offset)
    let schedule = GooseScheduleRecord(id: "coffee", compoundId: "caffeine", startEpochSec: tick - 7 * 86_400,
                                       steps: [.init(stepIndex: 0, amount: 50, unit: .mg, intervalHours: 168, durationDays: 365)])
    let inputs = TodayInputs(zone: GooseZoneRecord(offsetSec: 0), nowEpochSec: now, doses: [], schedules: [schedule])
    let today = try TodaySnapshot.build(inputs)
    #expect(today.dueCheckIns.map(\.slotKey) == (due ? ["sched:coffee:2026-12-08"] : []))
    #expect(today.dueCheckIns.first?.scheduledEpochSec == (due ? tick : nil))

    let substances = try SubstancesSnapshot.build(SubstancesInputs(
        zone: inputs.zone, riverStartEpochSec: midnight - 7 * 86_400, riverEndEpochSec: midnight + 86_400,
        nowEpochSec: now, doses: [], schedules: [schedule]))
    #expect(substances.dueCheckIns == today.dueCheckIns)

    // Browsing this date with a clock on a different logical day still evaluates the dated slot at noon.
    for actualNow in [now - 86_400, now + 86_400] {
        let dated = try TodaySnapshot.build(inputs, slotReferenceEpochSec: actualNow)
        #expect(dated.dueCheckIns.map(\.slotKey) == ["sched:coffee:2026-12-08"])
    }
}
