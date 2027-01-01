import GooseBiohack
import Testing
@testable import GooseAppState

/// One program is always taken and the other never. Each shows its own share, also when they are of one compound (PROGRAMS-049).
@Test func aProgramShowsItsOwnShare() throws {
    let first = try #require(PkLocalDate(iso: "2026-03-02")), today = first.plusDays(6)
    func at(_ day: PkLocalDate, _ hour: Int64) -> Int64 { day.atStartOfDay(.utc) + hour * 3_600 }
    let schedules = try [("am", Int64(8)), ("pm", 20)].map { id, hour in
        try GooseScheduleRecord(id: id, compoundId: "caffeine", startEpochSec: at(first, hour),
                                steps: [.init(stepIndex: 0, amount: 100, unit: .mg, intervalHours: 24, durationDays: 90)], programId: id).schedule()
    }
    // Logged by hand, so nothing but the time says which program a dose is of.
    let doses = try (Int64(0)..<6).map { try DoseEvent("d\($0)", "caffeine", "Caffeine", 100, at(first.plusDays($0), 8) + 300, 5) }
    func share(_ id: String, skipped: Set<String> = []) throws -> Double? {
        ProgramSummary.build(program: try ProgramRecord(id: id, title: id, kind: .stack, startDayIso: first.description), schedules: schedules,
                             doses: doses, specs: PkCompoundCatalog.all, todayIso: today.description, nowEpochSec: at(today, 7), zone: .utc,
                             skippedSlotKeys: skipped).adherencePct
    }
    #expect(try share("am") == 100 && share("pm") == 0)
    // A skipped dose was due, and was not taken.
    #expect(try share("pm", skipped: ["sched:pm:2026-03-02"]) == 0)
}

@Test func aRecordThatIsNoScheduleIsNamed() {
    let good = GooseScheduleRecord(id: "good", compoundId: "caffeine", startEpochSec: 0,
                                   steps: [.init(stepIndex: 0, amount: 100, unit: .mg, intervalHours: 24, durationDays: 7)])
    var bad = good
    (bad.id, bad.steps) = ("bad", [])
    #expect(GooseScheduleSlots.unreadable([good, bad]) == ["bad"])
}
