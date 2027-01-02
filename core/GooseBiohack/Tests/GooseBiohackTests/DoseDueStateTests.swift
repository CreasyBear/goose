import Testing
@testable import GooseBiohack

// What the due list says about a dose whose time has not come (DOSES-104) and one the wearer skipped (DOSES-107).

private let day = PkLocalDate(iso: "2026-03-08")!
private let nine = day.atStartOfDay(.utc) + 9 * 3_600

private func daily(_ id: String, _ compound: String, hour: Int64, program: String? = nil) throws -> DoseSchedule {
    try DoseSchedule(id: id, compoundId: compound, startEpochSec: day.plusDays(-3).atStartOfDay(.utc) + hour * 3_600,
                     steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(100, .mg), intervalHours: 24, durationDays: 90)],
                     programId: program)
}

@Test func aDoseSetForTonightIsComingUpAndNotDue() async throws {
    let store = try SqliteBiohackStore(path: nil, zone: .utc, clock: { nine })
    // One program, so both doses share a group: the case where "Take all" reached tonight's dose.
    try await store.saveProgram(try ProgramRecord(id: "p", title: "Focus", kind: .stack, startDayIso: "2026-03-05"))
    try await store.upsertSchedule(try daily("am", "caffeine", hour: 9, program: "p"))
    try await store.upsertSchedule(try daily("pm", "l_theanine", hour: 21, program: "p"))
    let state = try await DoseDueSlots.resolve(store: store, nowSec: nine, zone: .utc)
    #expect(state.dueGroups.map { $0.doses.count } == [2])

    let morning = state.split(nowSec: nine)
    #expect(morning.now.flatMap(\.doses).map(\.scheduleId) == ["am"])
    #expect(morning.comingUp.flatMap(\.doses).map(\.scheduleId) == ["pm"])
    #expect(morning.comingUp.first?.dueAtSec == nine + 12 * 3_600)
    #expect(morning.comingUp.first?.title == "Focus")

    let tonight = state.split(nowSec: nine + 12 * 3_600)
    #expect(tonight.now.flatMap(\.doses).map(\.scheduleId) == ["am", "pm"])
    #expect(tonight.comingUp.isEmpty)

    let evening = try #require(state.due.first { $0.scheduleId == "pm" })
    #expect(evening.phase(nowSec: evening.dueAtSec - 1) == .comingUp)
    #expect(evening.phase(nowSec: evening.dueAtSec) == .due)
    #expect(evening.phase(nowSec: evening.dueAtSec + DoseDueSlots.overdueAfterSec) == .overdue)
}

/// A screen that stays open reads the counts again at `wakeAtSec`, so each of its times has to be the next change there is.
@Test func theCountsChangeOnlyWhenTheAnswerSaidTheyWould() async throws {
    let store = try SqliteBiohackStore(path: nil, zone: .utc, clock: { nine })
    try await store.upsertSchedule(try daily("am", "caffeine", hour: 9))
    try await store.upsertSchedule(try daily("pm", "l_theanine", hour: 21))
    func counts(_ at: Int64) async throws -> [Int] {
        let state = try await DoseDueSlots.resolve(store: store, nowSec: at, zone: .utc), counts = state.counts(nowSec: at)
        return [counts.due, counts.overdue, counts.comingUp]
    }
    var at = nine - 3_600, seen: [[Int]] = [], times: [Int64] = []
    for _ in 0..<5 {
        seen.append(try await counts(at))
        times.append(at)
        let wake = try #require(try await DoseDueSlots.resolve(store: store, nowSec: at, zone: .utc).wakeAtSec)
        #expect(try await counts(wake - 1) == seen.last)
        at = wake
    }
    // 08:00, 09:00, 09:30, 21:00 and 21:30. Then the day is over at 04:00, and both doses of it are missed.
    #expect(seen == [[0, 0, 2], [1, 0, 1], [1, 1, 1], [2, 1, 0], [2, 2, 0]])
    #expect(times == [nine - 3_600, nine, nine + 1_800, nine + 12 * 3_600, nine + 12 * 3_600 + 1_800])
    #expect(at == day.plusDays(1).atStartOfDay(.utc) + 4 * 3_600)
    #expect(try await counts(at) == [0, 0, 2])
}

/// Between two weekly doses nothing is offered, and the answer still says which comes next and when the list changes: a widget and a
/// reminder have nothing else to wake them.
@Test func aWeeklyDoseBetweenTwoOfItsTimesStillHasANextOne() async throws {
    let store = try SqliteBiohackStore(path: nil, zone: .utc, clock: { nine })
    try await store.upsertSchedule(try DoseSchedule(
        id: "week", compoundId: "semaglutide_sc", startEpochSec: day.plusDays(-3).atStartOfDay(.utc) + 9 * 3_600,
        steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(0.25, .mg), intervalHours: 168, durationDays: 90)]))
    let between = try await DoseDueSlots.resolve(store: store, nowSec: nine, zone: .utc), next = nine + 4 * 86_400
    #expect(between.due.isEmpty && between.next?.atSec == next && between.next?.scheduleId == "week")
    let opens = try #require(between.wakeAtSec)
    #expect(opens == next - 12 * 3_600)
    #expect(try await DoseDueSlots.resolve(store: store, nowSec: opens, zone: .utc).due.map(\.dueAtSec) == [next])
}

/// Each app's own word for a skip.
@Test(arguments: [BiohackStoreConstants.suppressionReasonSlotSkipped, "SKIPPED"])
func aSkippedDoseIsNotOfferedAnywhere(reason: String) async throws {
    let store = try SqliteBiohackStore(path: nil, zone: .utc, clock: { nine })
    try await store.upsertSchedule(try daily("am", "caffeine", hour: 9))
    let slot = DoseDueSlots.slotKey(scheduleId: "am", dayIso: "2026-03-08")
    try await store.suppressExternalRef(slot, reason: reason)

    let skipped = try await DoseDueSlots.resolve(store: store, nowSec: nine, zone: .utc)
    #expect(skipped.due.isEmpty && skipped.dueGroups.isEmpty && skipped.takeable == nil)
    #expect(skipped.next?.atSec == nine + 86_400)
    #expect(try await IntakeCommit.takeOne(scheduleId: "am", dayIso: "2026-03-08", store: store, nowMs: nine * 1_000, zone: .utc)
            == .notTakeable)
    #expect(try await store.listAllDoses().isEmpty)

    // The skip is that day's only, and undoing it brings the slot back.
    let tomorrow = try await DoseDueSlots.resolve(store: store, nowSec: nine + 86_400, zone: .utc)
    #expect(tomorrow.takeable?.slotKey == "sched:am:2026-03-09")
    #expect(try await store.unsuppressExternalRef(slot))
    let reopened = try await DoseDueSlots.resolve(store: store, nowSec: nine, zone: .utc)
    #expect(reopened.takeable?.slotKey == slot)
}

/// Two programs due at the same minute are two cards. A program or a recipe with several doses is one (PROGRAMS-037, PROGRAMS-050).
@Test func oneTakeCoversAProgramOrARecipeAndNothingElse() async throws {
    let store = try SqliteBiohackStore(path: nil, zone: .utc, clock: { nine })
    try await store.saveProgram(try ProgramRecord(id: "p", title: "Focus", kind: .stack, startDayIso: "2026-03-05"))
    try await store.saveStackRecipe(try StackRecipeRecord(
        id: "r", name: "Wind down", items: [try StackRecipeItem(compoundId: "l_theanine", doseAmount: 100, doseUnit: .mg, route: .oral)]))
    for (id, compound, program, recipe) in [("a", "caffeine", nil, nil), ("b", "l_theanine", nil, nil), ("c", "alpha_gpc", "p", nil),
                                            ("d", "caffeine", "p", nil), ("e", "l_theanine", nil, "r"), ("f", "melatonin_ir", nil, "r")] as [(String, String, String?, String?)] {
        var schedule = try daily(id, compound, hour: 9, program: program)
        schedule.stackRecipeId = recipe
        try await store.upsertSchedule(schedule)
    }
    let state = try await DoseDueSlots.resolve(store: store, nowSec: nine, zone: .utc)
    let names = try await [store.compoundName("caffeine"), store.compoundName("l_theanine")]
    #expect(state.dueGroups.map(\.title) == names + ["Focus", "Wind down"])
    #expect(state.dueGroups.map { $0.doses.map(\.scheduleId) } == [["a"], ["b"], ["c", "d"], ["e", "f"]])

    // The card of one takes that one.
    let first = try #require(state.dueGroups.first)
    guard case .committed(let one) = try await IntakeCommit.takeAsPrinted(slotKeys: first.doses.map(\.slotKey), store: store, nowMs: nine * 1_000, zone: .utc)
    else { Issue.record("not taken"); return }
    #expect(one.itemReceipts.map(\.scheduleId) == ["a"] && one.groupTitle == names[0])
    // A page can still take several at once, and undo them as one.
    guard case .committed(let two) = try await IntakeCommit.takeAsPrinted(slotKeys: ["sched:b:2026-03-08", "sched:e:2026-03-08"], store: store,
                                                                     nowMs: nine * 1_000, zone: .utc) else { Issue.record("not taken"); return }
    #expect(two.itemReceipts.map(\.scheduleId) == ["b", "e"] && two.groupTitle == "2 doses")
}

/// The curve on the Lock Screen was drawn with Goose's half-life of a compound for which the user had set one. A dose that is taken keeps the
/// compound's own, so that a half-life that is changed back leaves no trace in it.
@Test func theListOfCompoundsHasTheHalfLivesThatTheUserSet() async throws {
    let store = try SqliteBiohackStore(path: nil, zone: .utc, clock: { nine })
    try await store.upsertSchedule(try daily("am", "caffeine", hour: 8))
    try await store.upsertCompoundOverride(try PkCompoundOverride(compoundId: "caffeine", overrideHalfLifeHours: 9))
    #expect(try await DoseDueSlots.specs(store).first { $0.id == "caffeine" }?.halfLifeHours == 9)
    #expect(try await DoseDueSlots.specs(store).count == PkCompoundCatalog.all.count)
    let due = try #require(try await DoseDueSlots.resolve(store: store, nowSec: nine, zone: .utc).due.first)
    #expect(due.spec?.halfLifeHours == PkCompoundCatalog.caffeine.halfLifeHours)
}
