import Foundation
import GRDB
@testable import GooseBiohack
import Testing

// A program's doses fall at a local time, on a local day, and every slot is named by its day (K041, PROGRAMS-006, PROGRAMS-036).

private func named(_ id: String) -> PkZone { .timeZone(TimeZone(identifier: id)!) }
private let perth = named("Australia/Perth"), london = named("Europe/London"), newYork = named("America/New_York")

private func at(_ day: String, _ hour: Int64, _ zone: PkZone = perth) -> Int64 {
    zone.epochSec(ofLocalSeconds: PkLocalDate(iso: day)!.epochDay * 86_400 + hour * 3_600)
}

private func injection(from start: Int64, every hours: Double = 168) throws -> DoseSchedule {
    try DoseSchedule(id: "inj", compoundId: "tirzepatide_sc", startEpochSec: start,
                     steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(2.5, .mg), intervalHours: hours, durationDays: 365)],
                     route: .subcutaneous)
}

private func dose(_ id: String, _ taken: Int64, slot: String? = nil, offset: Int = 28_800) throws -> DoseEvent {
    try DoseEvent(id, "tirzepatide_sc", "Tirzepatide", 2.5, taken, 120, route: .subcutaneous, scheduleId: "inj",
                  sourceKind: slot == nil ? .manual : .schedule, externalRefId: slot, utcOffsetSeconds: offset)
}

private func openStore(_ zone: PkZone?, at now: Int64, path: String? = nil) throws -> SqliteBiohackStore {
    try SqliteBiohackStore(path: path, zone: zone, clock: { now }, observesSuspensionNotifications: false)
}

private func due(_ store: SqliteBiohackStore, _ now: Int64, _ zone: PkZone = perth) async throws -> [DueDose] {
    try await DoseDueSlots.resolve(store: store, nowSec: now, zone: zone).due
}

// What an older build left in the journal.

private func number(_ store: SqliteBiohackStore, dose id: String, _ number: Int) throws {
    let key = "sched:inj:slot_\(number)"
    try store.writer.write { db in
        try db.execute(sql: "UPDATE dose_logs SET external_ref_id = ?, payload = json_set(payload, '$.externalRefId', ?) WHERE id = ?",
                       arguments: [key, key, id])
    }
}

/// It kept the name of the slot.
private func correctTime(_ store: SqliteBiohackStore, dose id: String, to moment: Int64) throws {
    try store.writer.write { db in
        try db.execute(sql: "UPDATE dose_logs SET takenAt = ?, payload = json_set(payload, '$.takenAtEpochSec', ?) WHERE id = ?",
                       arguments: [moment, moment, id])
    }
}

private func skipUnderNumber(_ store: SqliteBiohackStore, _ number: Int, at moment: Int64) throws {
    try store.writer.write { db in
        try db.execute(sql: "INSERT INTO pk_food_suppressions (external_ref_id, reason, suppressed_at) VALUES (?, 'SKIPPED', ?)",
                       arguments: ["sched:inj:slot_\(number)", moment])
    }
}

private func withoutFirstDay(_ store: SqliteBiohackStore, keepingMinutes: Bool = false) throws {
    try store.writer.write { db in
        try db.execute(sql: "UPDATE pk_dose_schedules SET payload = json_remove(payload, '$.startDayIso')")
        if !keepingMinutes { try db.execute(sql: "UPDATE pk_schedule_steps SET target_local_min = NULL") }
    }
}

// MARK: When a dose falls

@Test func aDoseIsAtItsOwnTimeWhereverThePhoneIs() async throws {
    // 08:00 in Perth is midnight in London, and on the day before in New York.
    for (hours, day) in [(24.0, "2026-03-10"), (168, "2026-03-09")] {
        let store = try openStore(perth, at: at("2026-03-02", 8))
        try await store.upsertSchedule(try injection(from: at("2026-03-02", 8), every: hours))
        for zone in [perth, london, newYork] {
            let slot = try #require(try await due(store, at(day, 9, zone), zone).first)
            #expect(slot.slotKey == "sched:inj:\(day)" && slot.dueAtSec == at(day, 8, zone), "every \(hours) h: \(slot.slotKey) \(slot.dueAtSec)")
        }
        // The plan and its curve say the same.
        let stored = try #require(try await store.listSchedules().first)
        let planned = try PkHorizonEngine.generatePlannedDoses(schedule: stored, afterEpochSec: at(day, 7, london), untilEpochSec: at(day, 9, london), zone: london)
        #expect(planned.map(\.epochSec) == [at(day, 8, london)])
    }
}

@Test func aWeeklyDoseKeepsItsTimeWhenTheClocksChange() async throws {
    // New York goes to summer time on 8 March 2026.
    let store = try openStore(newYork, at: at("2026-02-18", 8, newYork))
    try await store.upsertSchedule(try injection(from: at("2026-02-18", 8, newYork)))
    let slot = try #require(try await due(store, at("2026-03-11", 9, newYork), newYork).first)
    #expect(slot.slotKey == "sched:inj:2026-03-11" && slot.dueAtSec == at("2026-03-11", 8, newYork))
}

@Test func aLateDoseMovesNoneOfTheOnesAfterIt() async throws {
    let store = try openStore(perth, at: at("2026-03-02", 8)), late = at("2026-03-11", 7)
    try await store.upsertSchedule(try injection(from: at("2026-03-02", 8)))
    guard case .committed = try await IntakeCommit.takeAsPrinted(slotKeys: ["sched:inj:2026-03-09"], store: store, nowMs: late * 1_000, zone: perth)
    else { Issue.record("not taken"); return }
    let next = try await DoseDueSlots.resolve(store: store, nowSec: late, zone: perth).next
    #expect(next?.atSec == at("2026-03-16", 8))

    let schedule = try #require(try await store.listSchedules().first), taken = try await store.listAllDoses()
    let planned = try PkHorizonEngine.generatePlannedDoses(schedule: schedule, confirmedDoses: taken.map { try $0.toPkDoseInput() },
                                                           afterEpochSec: late, untilEpochSec: at("2026-03-31", 0), zone: perth)
    let days = ["2026-03-16", "2026-03-23", "2026-03-30"]
    #expect(planned.map(\.epochSec) == days.map { at($0, 8) })
    let times = DoseDueSlots.times(of: schedule, doses: taken.map(ScheduleDose.init), from: PkLocalDate(iso: "2026-03-02")!,
                                   to: PkLocalDate(iso: "2026-03-31")!, zone: perth)
    #expect(times.map(\.key) == (["2026-03-02", "2026-03-09"] + days).map { "sched:inj:\($0)" })
}

// MARK: Slots an older build stored under a number

@Test func aDoseFromBeforeANewStartHidesNoneOfALaterDay() async throws {
    // Three doses under 0, 1 and 2, then the program starts again. The third dose of the new run was number 2 as well.
    let store = try openStore(perth, at: at("2026-02-02", 8))
    try await store.upsertSchedule(try injection(from: at("2026-02-02", 8)))
    for (index, day) in ["2026-02-02", "2026-02-09", "2026-02-16"].enumerated() {
        try await store.logDose(try dose("d\(index)", at(day, 9), slot: "sched:inj:\(day)"))
        try number(store, dose: "d\(index)", index)
    }
    try skipUnderNumber(store, 3, at: at("2026-02-23", 9))
    try await store.upsertSchedule(try injection(from: at("2026-03-02", 8)))
    for day in ["2026-03-16", "2026-03-23"] {
        #expect(try await due(store, at(day, 9)).map(\.slotKey) == ["sched:inj:\(day)"])
    }
}

/// A schedule has one dose a day on the list, also one with a dose every 12 hours. When that dose was taken, another start on
/// the same day makes no second one due. The other dose of a program with two a day is a schedule of its own, and stays due.
@Test(arguments: [24.0, 12])
func aStartMovedOnTheDayOfItsDoseMakesNoSecondOneDue(hours: Double) async throws {
    let day = "2026-03-02", store = try openStore(perth, at: at(day, 9))
    var evening = try injection(from: at(day, 21), every: 24)
    evening.id = "evening"
    try await store.upsertSchedule(try injection(from: at(day, 9), every: hours))
    try await store.upsertSchedule(evening)
    guard case .committed = try await IntakeCommit.takeAsPrinted(slotKeys: ["sched:inj:\(day)"], store: store, nowMs: at(day, 9) * 1_000, zone: perth)
    else { Issue.record("not taken"); return }
    for start in [Int64(14), 20] {
        try await store.upsertSchedule(try injection(from: at(day, start), every: hours))
        #expect(try await due(store, at(day, 22)).map(\.slotKey) == ["sched:evening:\(day)"], "\(start):00")
        let next = try await due(store, at("2026-03-03", 22))
        #expect(next.map(\.slotKey) == ["sched:inj:2026-03-03", "sched:evening:2026-03-03"] && next.first?.dueAtSec == at("2026-03-03", start), "\(start):00")
    }
}

@Test func aDoseAndASkipUnderAnOldNumberKeepTheirSlot() async throws {
    let store = try openStore(perth, at: at("2026-03-02", 8)), second = "sched:inj:2026-03-09"
    try await store.upsertSchedule(try injection(from: at("2026-03-02", 8)))
    try await store.logDose(try dose("d1", at("2026-03-10", 9), slot: second))
    try number(store, dose: "d1", 1)
    try skipUnderNumber(store, 2, at: at("2026-03-16", 10))

    #expect(try await due(store, at("2026-03-10", 10)).isEmpty)
    #expect(try await store.standing(ofSlot: second, takenAtSec: at("2026-03-10", 10), zone: perth) == .filled(doseId: "d1"))
    // A widget that was drawn before the update still sends the number.
    #expect(try await IntakeCommit.takeAsPrinted(slotKeys: ["sched:inj:slot_1"], store: store, nowMs: at("2026-03-10", 10) * 1_000, zone: perth) == .alreadyLogged)
    #expect(try await due(store, at("2026-03-16", 11)).isEmpty)
    #expect(try await store.unsuppressExternalRef("sched:inj:2026-03-16"))
    #expect(try await due(store, at("2026-03-16", 11)).map(\.slotKey) == ["sched:inj:2026-03-16"])

    // Another time does not take the dose out of its slot.
    var edited = try #require(try await store.getDoseById("d1"))
    edited.takenAtEpochSec = at("2026-03-13", 9)
    try await store.updateDose(edited)
    #expect(try await store.getDoseById("d1")?.externalRefId == second)
    #expect(try await due(store, at("2026-03-10", 10)).isEmpty)
}

/// The older builds kept a dose under its number when its time was corrected. It was not due again then, and is not now.
@Test(arguments: ["2026-03-05", "2026-03-04"])
func aDoseUnderANumberKeepsItsSlotAlsoWhenItsTimeWasCorrected(to day: String) async throws {
    let store = try openStore(perth, at: at("2026-03-02", 8)), slot = "sched:inj:2026-03-09", now = at("2026-03-09", 10), corrected = at(day, 9)
    try await store.upsertSchedule(try injection(from: at("2026-03-02", 8)))
    try await store.logDose(try dose("d1", at("2026-03-09", 9), slot: slot))
    try number(store, dose: "d1", 1)
    try correctTime(store, dose: "d1", to: corrected)
    #expect(try await due(store, now).isEmpty)
    #expect(try await store.standing(ofSlot: slot, takenAtSec: now, zone: perth) == .filled(doseId: "d1"))
    #expect(try await IntakeCommit.takeAsPrinted(slotKeys: [slot], store: store, nowMs: now * 1_000, zone: perth) == .alreadyLogged)
    #expect(try await due(store, at("2026-03-16", 9)).map(\.slotKey) == ["sched:inj:2026-03-16"])
}

@Test func aNumberSaysWhichOfTwoDosesALateOneWas() async throws {
    // Every second day. The dose of the 4th was taken an hour before the one of the 6th, which is still to be taken.
    let store = try openStore(perth, at: at("2026-03-02", 8))
    try await store.upsertSchedule(try injection(from: at("2026-03-02", 8), every: 48))
    try await store.logDose(try dose("d1", at("2026-03-06", 7), slot: "sched:inj:2026-03-04"))
    try number(store, dose: "d1", 1)
    #expect(try await due(store, at("2026-03-06", 9)).map(\.slotKey) == ["sched:inj:2026-03-06"])
}

@Test func anOldWidgetNamesTheDayTheDoseWasTaken() async throws {
    let store = try openStore(perth, at: at("2026-03-02", 8))
    try await store.upsertSchedule(try injection(from: at("2026-03-02", 8)))
    // The dose of the 9th, taken on the 10th.
    try await store.logDose(try dose("d1", at("2026-03-10", 9), slot: "sched:inj:2026-03-10"))
    #expect(try await due(store, at("2026-03-10", 10)).isEmpty)
    #expect(try await due(store, at("2026-03-16", 9)).map(\.slotKey) == ["sched:inj:2026-03-16"])
}

@Test func nothingIsStoredUnderANumberAnyMore() async throws {
    let store = try openStore(perth, at: at("2026-03-02", 8))
    try await store.upsertSchedule(try injection(from: at("2026-03-02", 8)))
    try await store.logDose(try dose("d1", at("2026-03-09", 9), slot: "sched:inj:slot_1"))
    try await store.suppressExternalRef("sched:inj:slot_2", reason: "SKIPPED", suppressedAtEpochSec: at("2026-03-16", 9))
    guard case .committed = try await IntakeCommit.takeAsPrinted(slotKeys: ["sched:inj:slot_3"], store: store, nowMs: at("2026-03-23", 9) * 1_000, zone: perth)
    else { Issue.record("not taken"); return }
    #expect(try await store.listAllDoses().map(\.externalRefId) == ["sched:inj:2026-03-09", "sched:inj:2026-03-23"])
    #expect(try await store.listFoodSuppressions().map(\.externalRefId) == ["sched:inj:2026-03-16"])
}

// MARK: The first day

@Test(arguments: ["program", "dose"])
func aScheduleFromBeforeGetsItsFirstDayOnceWhereItWasMade(by source: String) async throws {
    try await withScratch { dir in
        let path = dir.path("goose_biohack.sqlite"), start = at("2026-03-02", 8), later = at("2026-03-20", 12)
        let store = try openStore(perth, at: start, path: path)
        let weekly = try injection(from: start)
        if source == "program" {
            _ = try await store.saveProgramBundle(ProgramDraft(programId: "p", zoneId: "Australia/Perth", schedules: [weekly]))
        } else {
            try await store.upsertSchedule(weekly)
        }
        if source == "dose" {
            for (n, day) in ["2026-03-02", "2026-03-09", "2026-03-16"].enumerated() { try await store.logDose(try dose("home\(n)", at(day, 8))) }
            try await store.logDose(try dose("away", at("2026-03-16", 8, london), offset: 0))
            // The nearest one cannot be read. It says nothing, and least of all that the phone's zone is the one.
            try await store.writer.write { db in
                try db.execute(sql: "INSERT INTO dose_logs (id, takenAt, payload, schedule_id) VALUES ('broken', ?, '{', 'inj')", arguments: [start])
            }
        }
        try withoutFirstDay(store)
        try store.closeAllConnections()

        // Nothing is settled before a zone is known. The phone is in London by now.
        let opened = try openStore(nil, at: later, path: path)
        #expect(try await opened.listSchedules().first?.startDayIso == nil)
        opened.updateOpContext(zone: london, clock: { later })
        #expect(try await opened.firstDaysNotKnown().isEmpty)
        let settled = try #require(try await opened.listSchedules().first)
        #expect(settled.startDayIso == "2026-03-02" && settled.steps.map(\.targetLocalMin) == [480] && settled.startEpochSec == start, "\(settled)")
        try opened.closeAllConnections()

        let abroad = try openStore(newYork, at: later, path: path)
        #expect(try await abroad.listSchedules() == [settled])
        #expect(try await due(abroad, at("2026-03-23", 9, newYork), newYork).first?.dueAtSec == at("2026-03-23", 8, newYork))
    }
}

/// Made at home in Perth, with its first dose on a trip to London. One dose of a trip does not move the program there, whichever it is.
@Test func aTripAtTheStartDoesNotSayWhereAProgramWasMade() async throws {
    try await withScratch { dir in
        let path = dir.path("goose_biohack.sqlite"), start = at("2026-03-02", 8), later = at("2026-03-30", 12)
        let store = try openStore(perth, at: start, path: path)
        try await store.upsertSchedule(try injection(from: start))
        try await store.logDose(try dose("trip", start + 600, offset: 0))
        for week in Int64(1)...3 { try await store.logDose(try dose("home\(week)", start + week * 7 * 86_400)) }
        try withoutFirstDay(store)
        try store.closeAllConnections()
        let opened = try openStore(perth, at: later, path: path)
        let settled = try #require(try await opened.listSchedules().first)
        #expect(settled.startDayIso == "2026-03-02" && settled.steps.map(\.targetLocalMin) == [480], "\(settled)")
        try opened.closeAllConnections()
    }
}

/// Seven days from a Monday in Perth to the end of Sunday, by an older build. Nobody knows that it was Perth, and on another clock both the
/// start and the end can be on another date. Each has its seven doses there, none after the end, and the last evening keeps its own.
@Test func anOldProgramAbroadHasNoDoseAfterItsEndAndKeepsItsLast() async throws {
    let end = at("2026-03-09", 0) - 1
    func read(from start: Int64, minute: Int?, on phone: PkZone) async throws -> (times: [SlotTime], isKnown: Bool) {
        let store = try openStore(perth, at: start)
        var old = try injection(from: start, every: 24)
        old.endEpochSec = end
        old.steps[0].targetLocalMin = minute
        try await store.upsertSchedule(old)
        try withoutFirstDay(store, keepingMinutes: minute != nil)
        store.updateOpContext(zone: phone, clock: { end })
        let schedule = try #require(try await store.listSchedules().first)
        return (DoseDueSlots.times(of: schedule, from: PkLocalDate(iso: "2026-02-20")!, to: PkLocalDate(iso: "2026-04-01")!, zone: phone),
                schedule.isFirstDayKnown)
    }
    let seven = at("2026-03-02", 7)
    for phone in [perth, london, newYork, PkZone.fixed(offsetSec: 13 * 3_600), .fixed(offsetSec: 9 * 3_600)] {
        // Its dose is at the start: the same seven moments on every clock. In UTC+13 there was an eighth, at noon on the day after.
        let own = try await read(from: seven, minute: nil, on: phone)
        #expect(!own.isKnown && own.times.map(\.atSec) == (0..<7).map { seven + $0 * 86_400 }, "\(phone)")
    }
    // Its dose has a time of its own, 23:30, which it has on every clock. In London it begins on the Sunday before, and still has the last
    // evening. In UTC+13 it began on Tuesday when it was made in the evening, and must not go on past Sunday.
    for (start, phone) in [(at("2026-03-02", 2), london), (at("2026-03-02", 2), perth), (at("2026-03-02", 20), .fixed(offsetSec: 13 * 3_600))] {
        #expect(try await read(from: start, minute: 1_410, on: phone).times.last?.day.description == "2026-03-08", "\(phone)")
    }
}

/// A program of one day, made an hour west of here, had a second dose here on the day after.
@Test func aProgramOfOneDayHasOneDoseOnAnotherClock() throws {
    var day = try injection(from: at("2026-03-02", 8), every: 24)
    day.endEpochSec = at("2026-03-03", 4)
    let here = PkZone.fixed(offsetSec: 9 * 3_600)
    var read = BiohackStoreValidation.settledAsBefore(day, zone: here)
    read.isFirstDayKnown = false
    let times = DoseDueSlots.times(of: read, from: PkLocalDate(iso: "2026-02-20")!, to: PkLocalDate(iso: "2026-04-01")!, zone: here)
    #expect(times.map(\.atSec) == [day.startEpochSec])
}

/// Neither a program nor a dose says where it was made. The phone's zone was then written down as if it were a fact. It is read by the
/// phone's clock now, as the older build did, and the answer says that the first day is not known.
@Test func aFirstDayThatNobodyKnowsIsNotWrittenDown() async throws {
    try await withScratch { dir in
        let path = dir.path("goose_biohack.sqlite"), start = at("2026-03-02", 8), later = at("2026-03-20", 12)
        let store = try openStore(perth, at: start, path: path)
        try await store.upsertSchedule(try injection(from: start))
        try withoutFirstDay(store)
        try store.closeAllConnections()
        func written(_ store: SqliteBiohackStore) async throws -> Bool {
            try await store.writer.read { db in try String.fetchOne(db, sql: "SELECT payload FROM pk_dose_schedules") }?.contains("startDayIso") ?? false
        }

        let abroad = try openStore(london, at: later, path: path)
        #expect(try await abroad.firstDaysNotKnown() == ["inj"])
        #expect(abroad.programsWithoutFirstDay == 0, "that count is of days that are known and could not be written")
        #expect(try await abroad.listSchedules().first?.startDayIso == "2026-03-01")  // midnight in London
        // Nor does a pause write it by the way.
        #expect(try await abroad.setProgramActive("inj", false))
        #expect(try await abroad.setProgramActive("inj", true))
        #expect(try await !written(abroad))
        // Nor does an edit of the amount, whose form gives back the day that this phone worked out.
        var edited = try #require(try await abroad.listSchedules().first)
        edited.steps[0].doseQuantity = DoseQuantity(5, .mg)
        try await abroad.upsertSchedule(edited)
        #expect(try await !written(abroad))
        try abroad.closeAllConnections()
        // At home it is what it was, because nothing was written abroad.
        let home = try openStore(perth, at: later, path: path)
        let back = try #require(try await home.listSchedules().first)
        #expect(back.startDayIso == "2026-03-02" && back.steps.map(\.doseQuantity.amount) == [5] && back.steps.map(\.targetLocalMin) == [480])
        #expect(try await home.firstDaysNotKnown() == ["inj"])
        // Three doses can all be from one trip. Four say whose clock it was.
        for (n, day) in ["2026-03-03", "2026-03-09", "2026-03-10"].enumerated() { try await home.logDose(try dose("d\(n)", at(day, 8))) }
        try home.closeAllConnections()
        let three = try openStore(london, at: later, path: path)
        #expect(try await !written(three))
        #expect(try await three.firstDaysNotKnown() == ["inj"])
        // Nor does a pause write what three doses say.
        #expect(try await three.setProgramActive("inj", false))
        #expect(try await three.setProgramActive("inj", true))
        #expect(try await !written(three))
        try await three.logDose(try dose("d3", at("2026-03-16", 8)))
        try three.closeAllConnections()
        let known = try openStore(london, at: later, path: path)
        #expect(try await written(known))
        #expect(try await known.firstDaysNotKnown().isEmpty)
        #expect(try await known.listSchedules().first?.startDayIso == "2026-03-02")
        try known.closeAllConnections()
    }
}

/// One dose of a trip, a dose that cannot be read, and a phone whose zone has the same offset in winter only.
@Test func theDosesSayWhereAProgramWasMadeOnlyWhenTheyAgreeAtItsStart() async throws {
    let denver = named("America/Denver"), phoenix = named("America/Phoenix"), home = 28_800
    /// A dose a day after `start`, each logged that far from UTC. Nil is one that cannot be read.
    func isKnown(from start: Int64, _ offsets: [Int?], phone: PkZone) async throws -> Bool {
        let store = try openStore(phone, at: start)
        try await store.upsertSchedule(try injection(from: start, every: 24))
        for (n, offset) in offsets.enumerated() {
            try await store.logDose(try dose("d\(n)", start + Int64(n + 1) * 86_400, offset: offset ?? 0))
            guard offset == nil else { continue }
            try await store.writer.write { db in try db.execute(sql: "UPDATE dose_logs SET payload = '{' WHERE id = ?", arguments: ["d\(n)"]) }
        }
        try withoutFirstDay(store)
        return try await store.firstDaysNotKnown().isEmpty
    }
    let march = at("2026-03-02", 8), four = [Int?](repeating: home, count: 4)
    #expect(try await isKnown(from: march, four, phone: london))
    #expect(try await isKnown(from: march, four + [nil, nil, nil], phone: london))
    #expect(try await !isKnown(from: march, four + [nil, nil, nil, nil], phone: london), "half of them cannot be read")
    #expect(try await !isKnown(from: march, [0] + four, phone: london), "the dose nearest the start was logged somewhere else")
    // Made in Phoenix on 31 October. Denver has the same clock from the next day on, and was an hour ahead on that one.
    let october = at("2026-10-31", 21, phoenix), winter = [Int?](repeating: -25_200, count: 4)
    #expect(try await isKnown(from: october, winter, phone: phoenix))
    #expect(try await !isKnown(from: october, winter, phone: denver))
}

/// A trial of 14 evenings is made in Perth. In London the last one falls after the moment that was stored as its end, and was gone from the
/// due list and the calendar.
@Test func aProgramEndsWithADayAndNotAtAMoment() async throws {
    let start = at("2026-03-02", 21)
    var trial = try injection(from: start, every: 24)
    trial.endEpochSec = start + 14 * 86_400 - 1
    trial.startDayIso = "2026-03-02"
    trial.steps[0].targetLocalMin = 21 * 60
    for phone in [perth, london, newYork] {
        #expect(PkHorizonEngine.lastDay(of: trial, zone: phone) == PkLocalDate(iso: "2026-03-15"))
        let times = DoseDueSlots.times(of: trial, from: PkLocalDate(iso: "2026-02-25")!, to: PkLocalDate(iso: "2026-04-01")!, zone: phone)
        #expect(times.count == 14 && times.last?.day == PkLocalDate(iso: "2026-03-15"))

        let last = at("2026-03-15", 21, phone), store = try openStore(phone, at: start)
        try await store.upsertSchedule(trial)
        #expect(try await due(store, last + 3_600, phone).map(\.slotKey) == ["sched:inj:2026-03-15"])
        #expect(try await due(store, last + 86_400, phone).isEmpty)
        let planned = try PkHorizonEngine.generatePlannedDoses(schedule: trial, afterEpochSec: last - 86_400, untilEpochSec: last + 5 * 86_400, zone: phone)
        #expect(planned.map(\.epochSec) == [last])
        let calendar = try AdherenceCalendarEvaluator.evaluate(
            schedules: [trial], doses: [], fromDayIso: "2026-03-01", toDayIso: "2026-03-20", todayIso: "2026-03-20", nowEpochSec: at("2026-03-20", 12, phone),
            zone: phone)
        #expect(calendar.totalDueItems == 14)
    }
}

@Test func aFormThatGivesOnlyAnInstantKeepsTheFirstDay() async throws {
    let store = try openStore(perth, at: at("2026-03-02", 8))
    try await store.upsertSchedule(try injection(from: at("2026-03-02", 8)))
    // The phone is in London, and its form knows nothing of the day.
    store.updateOpContext(zone: london, clock: { at("2026-03-20", 12, london) })
    func save(_ start: Int64, minute: Int? = nil, day: String? = nil) async throws -> DoseSchedule {
        var form = try injection(from: start)
        form.steps[0].targetLocalMin = minute
        form.startDayIso = day
        try await store.upsertSchedule(form)
        return try #require(try await store.listSchedules().first)
    }
    let same = try await save(at("2026-03-02", 8))
    #expect(same.startDayIso == "2026-03-02" && same.steps[0].targetLocalMin == 480)
    // The instant was on 1 March in London, so that is the day the form keeps for its new time.
    let later = try await save(at("2026-03-01", 9, london))
    #expect(later.startDayIso == "2026-03-02" && later.steps[0].targetLocalMin == 540)
    let again = try await save(at("2026-04-06", 8, london))
    #expect(again.startDayIso == "2026-04-06" && again.steps[0].targetLocalMin == 480)

    // A form that gives the day and the minute works out no instant. The same form again changes nothing.
    let given = try await save(at("2026-03-20", 12, london), minute: 600, day: "2026-05-04")
    #expect(given.startDayIso == "2026-05-04" && given.startEpochSec == at("2026-05-04", 10, london))
    #expect(try await save(at("2026-03-20", 12, london), minute: 600, day: "2026-05-04") == given)
}
