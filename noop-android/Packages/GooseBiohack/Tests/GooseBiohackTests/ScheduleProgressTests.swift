import Testing
@testable import GooseBiohack

// One rule for the step, trial phase and cycle day a schedule is in (PROGRAMS-008, PROGRAMS-009, PROGRAMS-011, SUPPLY-044).

private let day0 = PkLocalDate(iso: "2026-03-02")!

/// 08:00 on day `n`, or `hour` past midnight.
private func at(_ n: Int64, _ hour: Int64 = 8) -> Int64 { day0.plusDays(n).atStartOfDay(.utc) + hour * 3_600 }

private func titration(_ amounts: [Double] = [2.5, 5, 7.5], every hours: Double = 168, days: Int = 28,
                       waits: Bool = true, compound: String = "tirzepatide_sc", id: String = "glp") throws -> DoseSchedule {
    try DoseSchedule(id: id, compoundId: compound, startEpochSec: at(0),
                     steps: amounts.enumerated().map {
                         TitrationStep(stepIndex: $0.offset, doseQuantity: DoseQuantity($0.element, .mg), intervalHours: hours,
                                       durationDays: days, targetLocalMin: 8 * 60)
                     },
                     route: .subcutaneous, stepAdvanceMode: waits ? .actualDoseAligned : .calendar)
}

private func dose(_ n: Int64, _ amount: Double, slot: Int64? = nil, linked: Bool = true, step: Int? = nil) throws -> DoseEvent {
    try DoseEvent("d\(n)-\(amount)", "tirzepatide_sc", "Tirzepatide", amount, at(n), 120, route: .subcutaneous,
                  scheduleId: linked ? "glp" : nil,
                  externalRefId: slot.map { "sched:glp:\(day0.plusDays(7 * $0))" }, scheduleStepIndex: step)
}

private func amount(_ schedule: DoseSchedule, _ doses: [DoseEvent], on n: Int64) -> Double? {
    ScheduleProgress(schedule: schedule, doses: doses.map(ScheduleDose.init), zone: .utc).step(on: day0.plusDays(n))?.doseQuantity.amount
}

@Test func aMissedDoseHoldsTheStepInTheDueListTheCalendarTheCurveAndTheVial() async throws {
    // Four weekly doses of 2.5 mg, then 5 mg. The third week is missed, so on day 28 only three are logged.
    let schedule = try titration()
    let store = try SqliteBiohackStore(path: nil, zone: .utc, clock: { at(28) })
    try await store.upsertSchedule(schedule)
    for (n, slot) in [(Int64(0), Int64(0)), (7, 1), (21, 3)] { try await store.logDose(try dose(n, 2.5, slot: slot)) }
    let lot = try InventoryLot(id: "v", compoundId: "tirzepatide_sc", label: "v", mode: .vialReconstitution, initialAmount: 30,
                               remainingAmount: 30, unitLabel: "mg", vialMg: 30, diluentMl: 6, isActiveDraw: true, updatedAtEpochSec: 1)

    func answers(at now: Int64) async throws -> (due: Double?, calendar: Double?, curve: Double?, units: Double?, doses: Int?) {
        let logged = try await store.listAllDoses()
        let today = DoseDueSlots.logicalDay(nowSec: now, zone: .utc)
        let planned = try PkHorizonEngine.plan(
            schedule: schedule, doses: logged.map(ScheduleDose.init), afterEpochSec: at(0) - 1, untilEpochSec: at(60), asOfEpochSec: now,
            zone: .utc).planned.first { $0.epochSec >= now }
        let horizon = try #require(try PkHorizonEngine.evaluateHorizon(
            compound: PkCompoundCatalog.tirzepatideSC, confirmedDoses: try logged.map { try $0.toPkDoseInput() }, schedule: schedule,
            startEpochSec: now, endEpochSec: now + 21 * 86_400, asOfEpochSec: now, stepSec: 86_400, zone: .utc))
        let supply = try LotSupplyEvaluator.evaluate(lot: lot, presets: [], schedules: [schedule],
                                                     doses: logged.map(ScheduleDose.init), nowEpochSec: now, zone: .utc)
        #expect(horizon.days.first { $0.dayIso == today.description }?.stepIndex == horizon.plannedDoses.first?.stepIndex)
        return (try await DoseDueSlots.resolve(store: store, nowSec: now, zone: .utc).due.first?.quantity.amount,
                planned?.quantity.amount, horizon.plannedDoses.first?.quantity.amount, supply.u100UnitsPerDose, supply.remainingDoses)
    }

    let held = try await answers(at: at(28, 7))
    #expect(held.due == 2.5 && held.calendar == 2.5 && held.curve == 2.5)
    // 2.5 mg at 5 mg/mL is 0.5 mL. One more of it, then the steps to come: 4 of 5 mg and 1 of 7.5 mg empty the 30 mg.
    #expect(held.units == 50 && held.doses == 6)

    // The fourth dose is logged on day 28: the next one, a week later, is 5 mg everywhere.
    try await store.logDose(try dose(28, 2.5, slot: 4))
    let moved = try await answers(at: at(35, 7))
    #expect(moved.due == 5 && moved.calendar == 5 && moved.curve == 5)
    #expect(moved.units == 100 && moved.doses == 5)
}

@Test func aStepThatWaitsSaysHowManyDosesItStillNeeds() throws {
    let logged = try [dose(0, 2.5), dose(7, 2.5), dose(21, 2.5)].map(ScheduleDose.init)
    let progress = ScheduleProgress(schedule: try titration(), doses: logged, zone: .utc)
    let state = try #require(progress.state(on: day0.plusDays(40)))
    #expect(state.stepNumber == 1 && state.stepCount == 3 && state.amount == 2.5 && state.stepLabel == "2.5 mg")
    #expect(state.dosesLogged == 3 && state.dosesNeeded == 4 && state.lastDayIso == nil)
    // By date the same step ends on day 27, whatever was logged.
    let byDate = ScheduleProgress(schedule: try titration(waits: false), zone: .utc)
    #expect(byDate.state(on: day0.plusDays(27))?.lastDayIso == day0.plusDays(27).description)
    #expect(byDate.state(on: day0.plusDays(27))?.dosesNeeded == nil)
    #expect(byDate.step(on: day0.plusDays(28))?.doseQuantity.amount == 5)
    #expect(byDate.step(on: day0.plusDays(-1)) == nil)
}

@Test func onlyDosesOfAStepMoveItOn() throws {
    let schedule = try titration()
    // Eight doses of 2.5 mg before the program was made a titration: they finish the first step and never start on the third.
    let earlier = try (Int64(0)..<8).map { try dose($0 * 7, 2.5) }
    #expect(amount(schedule, earlier, on: 60) == 5)
    // Two doses on one day are one day of the step.
    let doubled = try [dose(0, 2.5), dose(0, 2.5, linked: false), dose(7, 2.5), dose(7, 2.5, linked: false), dose(14, 2.5)]
    #expect(amount(schedule, doubled, on: 60) == 2.5)
    // A dose logged by hand counts when it is the step's own amount.
    let weeks: [Int64] = [0, 7, 14, 21]
    let byHand = try weeks.map { try dose($0, 2.5, linked: false) }
    #expect(amount(schedule, byHand, on: 21) == 2.5 && amount(schedule, byHand, on: 22) == 5)
    let other = try weeks.map { try dose($0, 1, linked: false) }
    #expect(amount(schedule, other, on: 60) == 2.5)
    // A dose corrected after it was taken still belongs to the step it was offered at.
    let corrected = try weeks.map { try dose($0, 2.4, step: 0) }
    #expect(amount(schedule, corrected, on: 60) == 5)
    // With the early doses out of reach, a dose of a later step shows that it was reached.
    let late = try dose(70, 7.5)
    #expect(amount(schedule, [late], on: 71) == 7.5)
}

@Test func movingTheStartKeepsTheDosesAlreadyTaken() throws {
    // PROGRAMS-021: four doses finish the first step, then a new time of day moves the program's start to day 30.
    var schedule = try titration()
    let weeks: [Int64] = [0, 7, 14, 21]
    let taken = try weeks.map { try dose($0, 2.5) }
    schedule.startEpochSec = at(30)
    #expect(amount(schedule, taken, on: 30) == 5)
    #expect(amount(schedule, taken, on: 29) == nil)
    // Doses logged by hand before the new start are not known to be this program's.
    let byHand = try weeks.map { try dose($0, 2.5, linked: false) }
    #expect(amount(schedule, byHand, on: 30) == 2.5)
}

@Test func aNewStepCoversItsWholeFirstDay() throws {
    // PROGRAMS-008: 28 days at 2.5 mg, then 5 mg. At 07:00 on day 29 the 08:00 dose is already 5 mg.
    for waits in [false, true] {
        let schedule = try titration(every: 24, waits: waits)
        let taken = try (Int64(0)..<28).map { try dose($0, 2.5) }
        let evidence = taken.map {
            DoseDueSlots.DoseEvidence(compoundId: $0.compoundId, takenAtSec: $0.takenAtEpochSec, slotKey: nil,
                                      quantity: DoseQuantity($0.doseAmount, $0.doseUnit), scheduleId: $0.scheduleId)
        }
        func due(_ now: Int64) -> Double? {
            DoseDueSlots.slots(day: DoseDueSlots.logicalDay(nowSec: now, zone: .utc), zone: .utc, schedules: [schedule],
                               doses: evidence, referenceEpochSec: now).first?.step.doseQuantity.amount
        }
        #expect(due(at(27, 7)) == 2.5 && due(at(27, 9)) == 2.5)
        #expect(due(at(28, 7)) == 5 && due(at(28, 9)) == 5)
    }
}

@Test func aTrialIsDueOnItsActiveDaysOnly() throws {
    // PROGRAMS-011: three days with no dose, four with, three without.
    func phase(_ index: Int, _ days: Int, _ kind: ScheduleStepKind) -> TitrationStep {
        TitrationStep(stepIndex: index, doseQuantity: DoseQuantity(200, .mg), intervalHours: 24, durationDays: days, stepKind: kind)
    }
    let trial = try DoseSchedule(id: "t", compoundId: "l_theanine", startEpochSec: at(0),
                                 steps: [phase(0, 3, .washout), phase(1, 4, .active), phase(2, 3, .washout)])
    for hour in [Int64(5), 12] {
        let due = (Int64(0)..<10).filter { n in
            !DoseDueSlots.slots(day: day0.plusDays(n), zone: .utc, schedules: [trial], doses: [], referenceEpochSec: at(n, hour)).isEmpty
        }
        #expect(due == [3, 4, 5, 6], "at \(hour):00")
    }
    let progress = ScheduleProgress(schedule: trial, zone: .utc)
    #expect(progress.kind(on: day0) == .washout && progress.kind(on: day0.plusDays(3)) == .onDay)
    // The baseline names the dose that follows it, so its vial already has a count.
    #expect(progress.dosingStep(on: day0)?.stepIndex == 1)
}

@Test func aCycleSaysWhichDayItIsOn() throws {
    let cycle = try DoseSchedule(id: "c", compoundId: "l_theanine", startEpochSec: at(0),
                                 steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(200, .mg), intervalHours: 24, durationDays: 90)],
                                 cycleOnDays: 5, cycleOffDays: 2)
    let progress = ScheduleProgress(schedule: cycle, zone: .utc)
    let third = try #require(progress.state(on: day0.plusDays(2)))
    #expect(third.kind == .onDay && third.cycleDay == 3 && third.cycleLength == 5)
    let off = try #require(progress.state(on: day0.plusDays(13)))
    #expect(off.kind == .cycleOff && off.cycleDay == 2 && off.cycleLength == 2)
}

@Test func aShortReadStillBringsEveryDoseATitrationCounts() async throws {
    // A daily titration in its third month. A page reads one day of doses with a short lookback.
    let store = try SqliteBiohackStore(path: nil, zone: .utc, clock: { at(100) })
    let schedule = try titration(every: 24)
    try await store.upsertSchedule(schedule)
    for n in Int64(0)..<100 { try await store.logDose(try dose(n, n < 28 ? 2.5 : n < 56 ? 5 : 7.5)) }
    let read = try await store.dosesForWindowWithLookback(startEpochSec: at(99), endEpochSec: at(100), maxHalfLifeHours: 1)
    #expect(read.count == 100 && read.map(\.takenAtEpochSec) == read.map(\.takenAtEpochSec).sorted())
    #expect(amount(schedule, read, on: 100) == 7.5)
    // One that goes by date needs none of them.
    try await store.upsertSchedule(try titration(every: 24, waits: false))
    #expect(try await store.dosesForWindowWithLookback(startEpochSec: at(99), endEpochSec: at(100), maxHalfLifeHours: 1).count < 100)
}

@Test func theCalendarHoldsAMissedStepAndPlansTheRest() throws {
    // Three daily doses to a step. Day 1 is missed, so the second step starts on day 4 and not on day 3.
    let schedule = try titration([1, 2], every: 24, days: 3)
    let logged = try [dose(0, 1), dose(2, 1), dose(3, 1)]
    let summary = try AdherenceCalendarEvaluator.evaluate(
        schedules: [schedule], doses: logged, fromDayIso: day0.description, toDayIso: day0.plusDays(8).description,
        todayIso: day0.plusDays(3).description, nowEpochSec: at(3, 9), zone: .utc)
    let past: [AdherenceDayState] = [.complete, .missed(due: 1), .complete, .complete]
    let ahead = [AdherenceDayState](repeating: .futurePlanned, count: 5)
    #expect(summary.days.map(\.state) == past + ahead)
    #expect(summary.days.firstIndex { $0.titrationStepUpLabel != nil } == 4)
}

@Test func aProgramFormWithoutAStepRuleWaitsForItsDoses() throws {
    func fromForm(_ amounts: [Double], over stored: DoseSchedule? = nil) throws -> StepAdvanceMode {
        let json = try BiohackJsonCodec.encodeSchedule(try titration(amounts, waits: false))
        #expect(try BiohackJsonCodec.decodeSchedule(json).stepAdvanceMode == .calendar)
        let form = try BiohackJsonCodec.decodeScheduleFromForm(json)
        #expect(form.unsaid.contains(.stepAdvanceMode))
        return BiohackStoreValidation.withUnsaid(form.schedule, stored: stored, unsaid: form.unsaid, zone: .utc).stepAdvanceMode
    }
    #expect(try fromForm([2.5, 5]) == .actualDoseAligned && fromForm([2.5]) == .calendar)
    // One that is stored keeps how it moves on.
    #expect(try fromForm([2.5, 5], over: try titration([2.5, 5], waits: false)) == .calendar)
    #expect(try fromForm([2.5, 5], over: try titration([2.5, 5], waits: true)) == .actualDoseAligned)
}
