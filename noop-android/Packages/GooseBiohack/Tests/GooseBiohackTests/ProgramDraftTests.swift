import Testing
@testable import GooseBiohack

// A program is saved whole and once, and an edit changes only what the form showed (PROGRAMS-017 to PROGRAMS-019, PROGRAMS-022,
// PROGRAMS-037).

private let day = PkLocalDate(iso: "2026-03-08")!
private let nine = day.atStartOfDay(.utc) + 9 * 3_600
private let perth = "Australia/Perth"

private func openStore() throws -> SqliteBiohackStore { try SqliteBiohackStore(path: nil, zone: .utc, clock: { nine }) }

private func daily(_ id: String, _ compound: String, _ amount: Double = 100, _ unit: DoseUnit = .mg) throws -> DoseSchedule {
    try DoseSchedule(id: id, compoundId: compound, startEpochSec: day.plusDays(-3).atStartOfDay(.utc) + 9 * 3_600,
                     steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(amount, unit), intervalHours: 24, durationDays: 28)])
}

private func morning(_ schedules: [DoseSchedule], id: String = "p", title: String? = nil, active: Bool? = nil,
                     removed: [String] = []) -> ProgramDraft {
    ProgramDraft(programId: id, title: title, active: active, zoneId: perth, schedules: schedules, removedScheduleIds: removed)
}

private func undoable(_ store: SqliteBiohackStore) async throws -> [UndoableOperation] { try await store.undoable(nowMs: nine * 1_000) }

/// The ids of the programs and of their doses.
private func stored(_ store: SqliteBiohackStore) async throws -> [String] {
    let programs = try await store.listPrograms().map(\.id), schedules = try await store.listSchedules().map(\.id)
    return programs + schedules
}

private func dueNow(_ store: SqliteBiohackStore) async throws -> [String] {
    try await DoseDueSlots.resolve(store: store, nowSec: nine, zone: .utc).due.map(\.scheduleId).sorted()
}

@Test func aProgramOfThreeSavedTwiceIsOneProgramWithOneUndo() async throws {
    let store = try openStore()
    let draft = morning([try daily("a", "caffeine"), try daily("b", "l_theanine", 200), try daily("c", "creatine_monohydrate", 5, .g)])
    let first = try await store.saveProgramBundle(draft)
    #expect(try await store.saveProgramBundle(draft) == first)
    #expect(try await store.listSchedules() == first.schedules)
    #expect(try await store.listPrograms() == [first.program])
    #expect(first.untouched.isEmpty && first.schedules.allSatisfy { $0.programId == "p" && $0.active })
    #expect(first.program.title == "Caffeine, L-Theanine, Creatine Monohydrate · Daily stack")
    #expect(first.program.startDayIso == "2026-03-05" && first.program.endDayIso == nil && first.program.timezoneId == perth)
    let card = try #require(try await DoseDueSlots.resolve(store: store, nowSec: nine, zone: .utc).dueGroups.first)
    #expect(card.programId == "p" && card.doses.count == 3)

    // One tap on Undo takes back what one tap on Save made.
    let undo = try await undoable(store)
    #expect(undo.map(\.kind) == ["program.added"])
    #expect(try await store.undo(operationId: undo[0].id, nowMs: nine * 1_000) == .done)
    #expect(try await stored(store).isEmpty)
}

@Test func aProgramThatCannotBeSavedWholeIsNotSavedAtAll() async throws {
    let store = try openStore()
    let fine = try daily("a", "caffeine")
    let wrong = [
        morning([fine, try daily("b", "vitamin_d3", 2_000, .mg)]),  // measured in IU
        morning([fine, fine]), morning([]), morning([fine], removed: ["a"]), morning([fine], id: " "),
        ProgramDraft(programId: "p", zoneId: "", schedules: [fine]),
    ]
    for draft in wrong { await #expect(throws: PkInvalidArgument.self) { try await store.saveProgramBundle(draft) } }
    #expect(try await stored(store).isEmpty)

    // A dose of another program is not taken from it, and not taken out of it.
    _ = try await store.saveProgramBundle(morning([fine]))
    await #expect(throws: PkInvalidArgument.self) { try await store.saveProgramBundle(morning([fine], id: "other")) }
    let theanine = try daily("b", "l_theanine")
    await #expect(throws: PkInvalidArgument.self) { try await store.saveProgramBundle(morning([theanine], id: "other", removed: ["a"])) }
    #expect(try await stored(store) == ["p", "a"])
}

@Test func whatIsTakenOutGoesWithItsMarksAndWhatIsNotNamedStays() async throws {
    let store = try openStore()
    // One of the three is from before programs, and joins.
    try await store.upsertSchedule(try daily("a", "caffeine"))
    _ = try await store.saveProgramBundle(morning([try daily("a", "caffeine"), try daily("b", "l_theanine"), try daily("c", "alpha_gpc")]))
    let skipped = DoseDueSlots.slotKey(scheduleId: "b", dayIso: "2026-03-08")
    try await store.suppressExternalRef(skipped, reason: BiohackStoreConstants.suppressionReasonSlotSkipped)

    let edited = try await store.saveProgramBundle(morning([try daily("a", "caffeine", 80)], removed: ["b"]))
    #expect(edited.untouched == ["c"])
    #expect(try await store.listSchedules().map(\.id) == ["a", "c"])
    #expect(try await store.isExternalRefSuppressed(skipped) == false)
    #expect(edited.program.title == "Caffeine, Alpha-GPC · Daily stack")
    // The tap sent again finds the dose gone, and that is what it wanted.
    #expect(try await store.saveProgramBundle(morning([try daily("a", "caffeine", 80)], removed: ["b"])) == edited)

    let last = try #require(try await undoable(store).first)
    #expect(try await store.undo(operationId: last.id, nowMs: nine * 1_000) == .done)
    #expect(try await store.listSchedules().map(\.id) == ["a", "b", "c"])
    #expect(try await store.isExternalRefSuppressed(skipped))
}

@Test func aProgramIsPausedAndResumedWhole() async throws {
    let store = try openStore()
    let doses = [try daily("a", "caffeine"), try daily("b", "l_theanine")]
    _ = try await store.saveProgramBundle(morning(doses, title: "Focus"))
    #expect(try await store.setProgramActive("p", false))
    #expect(try await store.getProgram("p")?.active == false)
    #expect(try await dueNow(store).isEmpty)
    // A form that shows one dose, and not whether the program runs, does not start it again.
    let edited = try await store.saveProgramBundle(morning([try daily("a", "caffeine", 80)]))
    #expect(!edited.program.active && edited.program.title == "Focus")
    #expect(try await dueNow(store).isEmpty)
    // One that does show it resumes all of it.
    _ = try await store.saveProgramBundle(morning([doses[0]], active: true))
    #expect(try await dueNow(store) == ["a", "b"])

    try await store.upsertSchedule(try daily("alone", "alpha_gpc"))
    #expect(try await store.setProgramActive("alone", false))
    #expect(try await store.setProgramActive("nobody", false) == false)
    #expect(try await dueNow(store) == ["a", "b"])
}

/// The schedule as Android writes it: it has no place for these.
private func fromAndroid(_ schedule: DoseSchedule) throws -> (schedule: DoseSchedule, unsaid: Set<ScheduleField>) {
    var bare = schedule
    (bare.rotateInjectionSites, bare.sitePolicy, bare.allowedSites, bare.note, bare.endEpochSec) = (false, nil, nil, "", nil)
    for index in bare.steps.indices {
        (bare.steps[index].targetLocalMin, bare.steps[index].route, bare.steps[index].formulation) = (nil, nil, nil)
    }
    return try BiohackJsonCodec.decodeScheduleFromForm(try BiohackJsonCodec.encodeSchedule(bare))
}

@Test func whatAFormDoesNotKnowStaysAsItIs() async throws {
    let store = try openStore()
    let start = day.plusDays(-3).atStartOfDay(.utc) + 9 * 3_600
    let steps = [2.5, 5].enumerated().map {
        TitrationStep(stepIndex: $0.offset, doseQuantity: DoseQuantity($0.element, .mg), intervalHours: 168, durationDays: 28, label: "Step",
                      route: .intramuscular, targetLocalMin: 21 * 60)
    }
    let stored = try DoseSchedule(id: "inj", compoundId: "tirzepatide_sc", startEpochSec: start, steps: steps, route: .subcutaneous,
                                  note: "before bed", programId: "p", endEpochSec: start + 90 * 86_400, stepAdvanceMode: .calendar,
                                  rotateInjectionSites: true, sitePolicy: .abdomen4Quad, allowedSites: [.leftQuad, .rightQuad])
    func save(_ change: (inout DoseSchedule) -> Void) async throws -> DoseSchedule {
        try await store.upsertSchedule(stored)
        var edited = stored
        change(&edited)
        let form = try fromAndroid(edited)
        _ = try await store.saveProgramBundle(ProgramDraft(programId: "p", zoneId: perth, schedules: [form.schedule], unsaid: [form.schedule.id: form.unsaid]))
        return try #require(try await store.listSchedules().first)
    }

    let unchanged = try await save { _ in }
    // The store adds the day of the first dose.
    var kept = stored
    kept.startDayIso = "2026-03-05"
    #expect(unchanged == kept)
    var amount = kept
    amount.steps[1].doseQuantity = DoseQuantity(7.5, .mg)
    let more = try await save { $0.steps[1].doseQuantity = DoseQuantity(7.5, .mg) }
    #expect(more == amount)

    // Another time of day is meant for the steps too. Another first day at the same time is not.
    let later = try await save { $0.startEpochSec += 3_600 }, nextDay = try await save { $0.startEpochSec += 86_400 }
    #expect(later.steps.map(\.targetLocalMin) == [600, 600] && nextDay.steps.map(\.targetLocalMin) == [1_260, 1_260])
    // A step that is added is like the first.
    let longer = try await save { $0.steps.append(TitrationStep(stepIndex: 2, doseQuantity: DoseQuantity(10, .mg), intervalHours: 168, durationDays: 28)) }
    #expect(longer.steps[2].route == .intramuscular && longer.steps[2].targetLocalMin == 1_260)

    // The sites and routes were for the compound, the note and the time were not.
    let other = try await save { $0.compoundId = "semaglutide_sc" }
    #expect(!other.rotateInjectionSites && other.sitePolicy == nil && other.allowedSites == nil && other.steps.allSatisfy { $0.route == nil })
    #expect(other.note == "before bed" && other.steps.allSatisfy { $0.targetLocalMin == 1_260 })
    // Another shape has no end of the old one, and says itself how it moves on.
    let single = try await save { $0.steps.removeLast() }
    #expect(single.endEpochSec == nil && single.stepAdvanceMode == .calendar && single.rotateInjectionSites)

    // The same rule holds for a schedule that is written by itself.
    try await store.upsertSchedule(stored)
    let form = try fromAndroid(stored)
    try await store.upsertSchedule(form.schedule, unsaid: form.unsaid)
    #expect(try await store.listSchedules() == [kept])
}

@Test func aCycleTheUserTookAwayIsGone() async throws {
    let store = try openStore()
    var cycle = try daily("a", "caffeine")
    (cycle.cycleOnDays, cycle.cycleOffDays, cycle.cycleAnchorDayIso) = (5, 2, "2026-03-05")
    let saved = try await store.saveProgramBundle(morning([cycle]))
    #expect(saved.program.kind == .cycle && saved.program.cycleOnDays == 5 && saved.program.title == "Caffeine · On/off cycle")
    let form = try fromAndroid(try daily("a", "caffeine"))
    let after = try await store.saveProgramBundle(ProgramDraft(programId: "p", zoneId: perth, schedules: [form.schedule], unsaid: ["a": form.unsaid]))
    #expect(after.schedules[0].cycleOnDays == nil && after.program.kind == .stack && after.program.title == "Caffeine · Daily stack")
}

/// The days on and off of the first dose that has them became those of the whole program.
@Test func aProgramWithDosesOnTwoCyclesPrintsNoOneForAll() async throws {
    let store = try openStore()
    func on(_ id: String, _ compound: String, _ days: (Int, Int)?) throws -> DoseSchedule {
        var dose = try daily(id, compound)
        if let days { (dose.cycleOnDays, dose.cycleOffDays, dose.cycleAnchorDayIso) = (days.0, days.1, "2026-03-05") }
        return dose
    }
    for others in [nil, (4, 3)] as [(Int, Int)?] {
        let saved = try await store.saveProgramBundle(morning([try on("a", "caffeine", (5, 2)), try on("b", "l_theanine", others)])).program
        #expect(saved.cyclesDiffer && saved.cycleOnDays == nil && saved.cycleOffDays == nil)
        #expect(try await store.getProgram("p") == saved)
    }
    // One that was saved so before says it as well, without being saved again.
    try await store.writer.write { db in
        try db.execute(sql: "UPDATE pk_programs SET payload = json_remove(json_set(payload, '$.cycleOnDays', 5, '$.cycleOffDays', 2), '$.cyclesDiffer')")
    }
    let read = try #require(try await store.listPrograms().first)
    #expect(read.cyclesDiffer && read.cycleOnDays == nil)
    // The same days for both are one cycle.
    let same = try await store.saveProgramBundle(morning([try on("a", "caffeine", (5, 2)), try on("b", "l_theanine", (5, 2))])).program
    #expect(!same.cyclesDiffer && same.cycleOnDays == 5 && same.cycleOffDays == 2)
}

@Test func anEditFromAnotherZoneMovesNeitherTheFirstDayNorTheZone() async throws {
    let store = try openStore()
    _ = try await store.saveProgramBundle(morning([try daily("a", "caffeine")]))
    var abroad = morning([try daily("a", "caffeine", 80)])
    abroad.zoneId = "America/New_York"
    let edited = try await store.saveProgramBundle(abroad).program
    #expect(edited.timezoneId == perth && edited.startDayIso == "2026-03-05")
    abroad.schedules[0].startEpochSec += 86_400
    let moved = try await store.saveProgramBundle(abroad).program
    #expect(moved.timezoneId == "America/New_York" && moved.startDayIso == "2026-03-06")
}
