import Foundation
import Testing
@testable import GooseBiohack

// How a program stands, as one read: the Programs page, a program's own page and the program form ask this and nothing else.

private let day0 = PkLocalDate(iso: "2026-03-02")!

/// `hour` o'clock on day `n`, UTC.
private func at(_ n: Int64, _ hour: Int64 = 8) -> Int64 { day0.plusDays(n).atStartOfDay(.utc) + hour * 3_600 }

private func weekly(_ id: String, program: String? = "prog", amounts: [Double] = [2.5, 5], days: Int = 14,
                    every: Double = 168, minute: Int = 8 * 60, start: Int64 = 0, end: Int64? = nil,
                    active: Bool = true, compound: String = "tirzepatide_sc",
                    kinds: [ScheduleStepKind]? = nil) throws -> DoseSchedule {
    try DoseSchedule(
        id: id, compoundId: compound, startEpochSec: at(start), active: active,
        steps: amounts.enumerated().map {
            TitrationStep(stepIndex: $0.offset, doseQuantity: DoseQuantity($0.element, .mg), intervalHours: every,
                          durationDays: days, targetLocalMin: minute, stepKind: kinds?[$0.offset] ?? .active)
        },
        route: .subcutaneous, programId: program, endEpochSec: end.map { at($0) })
}

private func logged(_ n: Int64, _ amount: Double, step: Int) throws -> DoseEvent {
    try DoseEvent("d\(n)", "tirzepatide_sc", "Tirzepatide", amount, at(n), 120, route: .subcutaneous, scheduleId: "a",
                  externalRefId: DoseDueSlots.slotKey(scheduleId: "a", dayIso: day0.plusDays(n).description),
                  scheduleStepIndex: step)
}

private func store(_ now: Int64) throws -> SqliteBiohackStore { try SqliteBiohackStore(path: nil, zone: .utc, clock: { now }) }

@Test func oneReadSaysHowAProgramStandsWhatStepItIsOnAndWhatWasTaken() async throws {
    // Two weekly steps of 14 days, from 2 March. Both doses of the first step are in the journal.
    let store = try store(at(20, 12))
    try await store.saveProgram(try ProgramRecord(id: "prog", title: "Tirzepatide", kind: .titration, startDayIso: day0.description))
    try await store.upsertSchedule(try weekly("a"))
    try await store.logDose(try logged(0, 2.5, step: 0))
    try await store.logDose(try logged(7, 2.5, step: 0))

    let all = try await store.programOverview(nowEpochSec: at(10, 12), zone: .utc)
    let one = try #require(all.first)
    #expect(all.count == 1 && one.id == "prog" && one.title == "Tirzepatide" && one.isProgram)
    #expect(one.stands == .running && one.startedDayIso == day0.description && one.lastDayIso == nil)
    #expect(one.doses.map(\.amount) == [2.5] && one.doses.map(\.scheduleId) == ["a"] && one.doses.first?.route == .subcutaneous)
    #expect(one.howOften.intervalHours == 168 && one.howOften.cycleOnDays == nil && one.howOften.cycleDay == nil)
    #expect(one.timesMinutes == [8 * 60])
    // The doses fall on days 0, 7, 14, 21 …: the next two from midday on day 10.
    #expect(one.nextAtEpochSec == at(14) && one.thenAtEpochSec == at(21) && one.firstDoseAtEpochSec == at(0))
    // A step of 14 days with a dose every 168 hours asks for two of them, and the first step is the one in force.
    #expect(one.steps.map(\.number) == [1, 2] && one.steps.map(\.doses) == [2, 2] && one.steps.map(\.isNow) == [true, false])
    #expect(one.steps.map(\.logged) == [2, 0] && one.steps.map(\.amount) == [2.5, 5])
    #expect(one.stepState == .onTime && one.stepStateDayIso == nil && one.missedDays == 0)
    #expect(one.takenSoFar.taken == 2 && one.takenSoFar.due == 2 && one.takenSoFar.toDay == day0.plusDays(10).description)
    #expect(one.formLimit == nil && one.trialParts.isEmpty)

    // Midday on day 20: the second step is in force, and its dose of day 14 was never taken.
    let later = try #require(try await store.programOverview(nowEpochSec: at(20, 12), zone: .utc).first)
    #expect(later.doses.map(\.amount) == [5] && later.steps.map(\.isNow) == [false, true])
    #expect(later.stepState == .missed && later.stepStateDayIso == day0.plusDays(14).description)
    #expect(later.missedDays == 1 && later.takenSoFar.taken == 2 && later.takenSoFar.due == 3)
    #expect(later.nextAtEpochSec == at(21) && later.thenAtEpochSec == at(28))

    // Once it is taken nothing holds the step: it is the last one, and the read says so instead of blaming a day.
    try await store.logDose(try logged(14, 5, step: 1))
    let done = try #require(try await store.programOverview(nowEpochSec: at(20, 12), zone: .utc).first)
    #expect(done.stepState == .last && done.stepStateDayIso == nil && done.steps.map(\.logged) == [2, 1])
    #expect(done.missedDays == 0 && done.taken28.taken == 3 && done.taken28.due == 3)
}

@Test func everyScheduleIsInTheAnswerWhateverItBelongsToAndInTheOrderThePagesListThem() async throws {
    let now = at(20, 12)
    let store = try store(now)
    try await store.saveProgram(try ProgramRecord(id: "prog", title: "Tirzepatide", kind: .titration, startDayIso: day0.description))
    try await store.upsertSchedule(try weekly("a"))
    // A schedule of its own, with no program: it is in the answer too, under its compound's name.
    try await store.upsertSchedule(try weekly("lone", program: nil, amounts: [100], days: 7, every: 24, compound: "caffeine"))
    // One that has not started, one that is paused, and one that is over.
    try await store.upsertSchedule(try weekly("later", program: nil, amounts: [5], days: 7, every: 24, start: 30,
                                              compound: "creatine_monohydrate"))
    try await store.upsertSchedule(try weekly("held", program: nil, amounts: [1], days: 7, every: 24, active: false,
                                              compound: "melatonin"))
    try await store.upsertSchedule(try weekly("over", program: nil, amounts: [1], days: 7, every: 24, end: 10,
                                              compound: "magnesium_glycinate"))

    let all = try await store.programOverview(nowEpochSec: now, zone: .utc)
    #expect(all.count == 5)
    #expect(all.map(\.stands) == [.running, .running, .startsLater, .paused, .ended])
    let lone = try #require(all.first { $0.id == "lone" })
    let caffeineName = try await store.compoundName("caffeine")
    #expect(!lone.isProgram && lone.title == caffeineName)
    let later = try #require(all.first { $0.id == "later" })
    #expect(later.startedDayIso == day0.plusDays(30).description && later.takenSoFar.due == 0 && later.missedDays == 0)
    #expect(try #require(all.first { $0.id == "held" }).nextAtEpochSec == nil)
    #expect(try #require(all.first { $0.id == "over" }).lastDayIso == day0.plusDays(9).description)
}

@Test func aTrialSaysItsPartsAndTheFormIsToldWhatItMayNotChange() async throws {
    let now = at(20, 12)
    let store = try store(now)
    try await store.saveProgram(try ProgramRecord(id: "prog", title: "On and off", kind: .nof1Trial, startDayIso: day0.description))
    // Seven days on, seven off, seven on: the days off are a washout, so the form cannot type this as one interval.
    try await store.upsertSchedule(try weekly("a", amounts: [5, 5, 5], days: 7, every: 24, kinds: [.active, .washout, .active]))
    let one = try #require(try await store.programOverview(nowEpochSec: now, zone: .utc).first)
    #expect(one.formLimit == .trialParts)
    #expect(one.trialParts.map(\.name) == ["5 mg", "Washout", "5 mg"])
    #expect(one.trialParts.map(\.fromDayIso) == [day0.description, day0.plusDays(7).description, day0.plusDays(14).description])
    #expect(one.trialParts.first?.toDayIso == day0.plusDays(6).description && one.trialParts.map(\.days) == [7, 7, 7])

    // Two doses of one program at different times of day: the form may not type one time for both.
    try await store.upsertSchedule(try weekly("b", amounts: [5], days: 7, every: 24, minute: 21 * 60,
                                              compound: "magnesium_glycinate"))
    let two = try #require(try await store.programOverview(nowEpochSec: now, zone: .utc).first)
    #expect(two.timesMinutes == [8 * 60, 21 * 60] && two.formLimit == .stepTimes)
    #expect(two.doses.count == 2 && two.howOften.intervalHours == 24)
}

@Test func theAnswerIsWrittenWithTheNamesTheOtherPhoneReads() async throws {
    // The Kotlin side decodes this strictly (`CoreBiohack.ProgramOverviewDto`): a name that is not there is a failed read.
    let now = at(20, 12)
    let store = try store(now)
    try await store.saveProgram(try ProgramRecord(id: "prog", title: "Tirzepatide", kind: .titration, startDayIso: day0.description))
    try await store.upsertSchedule(try weekly("a"))
    let answer = try await store.programOverview(nowEpochSec: now, zone: .utc)
    let written = try JSONSerialization.jsonObject(with: try JSONEncoder().encode(answer)) as? [[String: Any]]
    let one = try #require(written?.first)

    let known: Set<String> = [
        "id", "title", "isProgram", "stands", "firstDoseAtEpochSec", "startedDayIso", "lastDayIso", "doses", "howOften",
        "timesMinutes", "nextAtEpochSec", "thenAtEpochSec", "taken28", "takenSoFar", "missedDays", "steps", "stepState",
        "stepStateDayIso", "formLimit", "trialParts",
    ]
    #expect(Set(one.keys).isSubset(of: known))
    #expect(known.subtracting(one.keys) == ["lastDayIso", "formLimit"])
    #expect(one["stands"] as? String == "running" && one["stepState"] as? String == "missed")
    #expect(one["stepStateDayIso"] as? String == day0.plusDays(14).description)
    let dose = try #require((one["doses"] as? [[String: Any]])?.first)
    #expect(Set(dose.keys) == ["scheduleId", "compoundId", "compoundName", "amount", "unit", "route"])
    #expect(dose["unit"] as? String == "MG" && dose["route"] as? String == "SUBCUTANEOUS")
    let step = try #require((one["steps"] as? [[String: Any]])?.first)
    #expect(Set(step.keys) == ["number", "amount", "unit", "doses", "logged", "isNow"])
    // Three doses were due, which is too few for a share, and the window says so rather than leaving the page to guess.
    let taken = try #require(one["taken28"] as? [String: Any])
    #expect(Set(taken.keys) == ["taken", "due", "fromDay", "toDay", "tooFew"])
    #expect(Set(try #require(one["howOften"] as? [String: Any]).keys) == ["intervalHours"])

    // Once the active step's dose is logged, `stepState` becomes `last` and `stepStateDayIso` is omitted on the wire.
    try await store.logDose(try logged(14, 5, step: 1))
    let settledAnswer = try await store.programOverview(nowEpochSec: now, zone: .utc)
    let settledWritten = try JSONSerialization.jsonObject(with: try JSONEncoder().encode(settledAnswer)) as? [[String: Any]]
    let settledOne = try #require(settledWritten?.first)
    #expect(Set(settledOne.keys).isSubset(of: known))
    #expect(known.subtracting(settledOne.keys) == ["lastDayIso", "stepStateDayIso", "formLimit"])
    #expect(settledOne["stepState"] as? String == "last")
}

@Test func aProgramThatIsEndedKeepsWhatItDidAndOffersNothingMore() async throws {
    let now = at(20, 12)
    let store = try store(now)
    try await store.saveProgram(try ProgramRecord(id: "prog", title: "Tirzepatide", kind: .titration, startDayIso: day0.description))
    try await store.upsertSchedule(try weekly("a"))
    try await store.logDose(try logged(0, 2.5, step: 0))
    #expect(try await store.endProgram("prog", nowEpochSec: now, zone: .utc))

    let one = try #require(try await store.programOverview(nowEpochSec: now, zone: .utc).first)
    #expect(one.stands == .ended && one.nextAtEpochSec == nil && one.thenAtEpochSec == nil)
    #expect(one.lastDayIso == day0.plusDays(20).description)
    // What it did is kept: the dose that was taken is still its own, and its row is still there with the day it ended on.
    #expect(one.doses.count == 1 && one.steps.map(\.logged) == [1, 0] && one.takenSoFar.taken == 1)
    #expect(try await store.getProgram("prog")?.endDayIso == day0.plusDays(20).description)

    // One Undo takes the whole end back: the program's row and every schedule of it.
    let undo = try #require(try await store.undoable(nowMs: now * 1_000 + 1).first)
    #expect(try await store.undo(operationId: undo.id, nowMs: now * 1_000 + 2) == .done)
    let back = try #require(try await store.programOverview(nowEpochSec: now, zone: .utc).first)
    #expect(back.stands == .running && back.nextAtEpochSec == at(21) && back.lastDayIso == nil)
    #expect(try await store.getProgram("prog")?.endDayIso == nil)
}

@Test func aProgramEndedAtMiddayDoesNotOfferTheDoseOfThatEvening() async throws {
    // A dose every day at 21:00. It is ended at midday, so the last day it has a dose on is the day before.
    let now = at(20, 12)
    let store = try store(now)
    try await store.saveProgram(try ProgramRecord(id: "prog", title: "Melatonin", kind: .stack, startDayIso: day0.description))
    try await store.upsertSchedule(try weekly("a", amounts: [5], days: 30, every: 24, minute: 21 * 60))
    #expect(try await store.endProgram("prog", nowEpochSec: now, zone: .utc))
    let one = try #require(try await store.programOverview(nowEpochSec: now, zone: .utc).first)
    #expect(one.stands == .ended && one.nextAtEpochSec == nil)
    #expect(one.lastDayIso == day0.plusDays(19).description)
}
