import Testing
@testable import GooseAppState
import GooseBiohack

// The due groups a screen holds, split at the clock (DOSES-104).

@Test func aSnapshotsDueGroupsSplitAtTheClock() throws {
    let day = try #require(PkLocalDate(iso: "2026-03-08"))
    let midnight = day.atStartOfDay(.utc)
    func schedule(_ id: String, _ compound: String, hour: Int64) -> GooseScheduleRecord {
        GooseScheduleRecord(id: id, compoundId: compound, startEpochSec: midnight - 3 * 86_400 + hour * 3_600,
                            steps: [.init(stepIndex: 0, amount: 100, unit: .mg, intervalHours: 24, durationDays: 90, label: "100 mg")])
    }
    let schedules = [schedule("am", "caffeine", hour: 9), schedule("pm", "l_theanine", hour: 21)]
    func page(hour: Int64) throws -> TodaySnapshot {
        try TodaySnapshot.build(TodayInputs(zone: .utc, nowEpochSec: midnight + hour * 3_600, doses: [], schedules: schedules))
    }
    func split(_ today: TodaySnapshot) -> (now: [GooseDueGroupSummary], comingUp: [GooseDueGroupSummary]) {
        GooseDueGroupSummary.split(today.dueGroups, checkIns: today.dueCheckIns, nowEpochSec: today.nowEpochSec)
    }

    let morning = try page(hour: 9)
    #expect(morning.dueGroups.map { $0.items.count } == [2])
    #expect(split(morning).now.flatMap(\.items).map(\.scheduleId) == ["am"])
    #expect(split(morning).comingUp.flatMap(\.items).map(\.scheduleId) == ["pm"])
    #expect(split(morning).comingUp.first?.dueAtEpochSec == midnight + 21 * 3_600)
    #expect(morning.dueCheckIns.map { $0.phase(nowEpochSec: morning.nowEpochSec) } == [.due, .comingUp])

    let night = try page(hour: 21)
    #expect(split(night).now.flatMap(\.items).map(\.scheduleId) == ["am", "pm"])
    #expect(split(night).comingUp.isEmpty)
}
