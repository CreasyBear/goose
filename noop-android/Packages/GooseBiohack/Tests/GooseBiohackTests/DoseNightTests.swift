import Testing
@testable import GooseBiohack

// A dose is answered by the first sleep that ends after it, and a sleep is filed under the day it ends (TRENDS-025, LAB-014).

private let monday = PkLocalDate(iso: "2026-03-09")!

private func at(_ day: PkLocalDate, _ hour: Int64) -> Int64 { day.atStartOfDay(.utc) + hour * 3_600 }

@Test func anEveningDoseAndOneAfterMidnightAreAnsweredByTheSameNight() {
    let tuesday = monday.plusDays(1)
    for taken in [at(monday, 8), at(monday, 21), at(tuesday, 1), at(tuesday, 3)] {
        #expect(DoseDueSlots.nightDay(afterDoseAt: taken, zone: .utc) == tuesday)
    }
    #expect(DoseDueSlots.nightDay(afterDoseAt: at(tuesday, 4), zone: .utc) == tuesday.plusDays(1))
}

@Test func aTrialPairsMondaysDoseWithTheSleepThatEndedOnTuesday() throws {
    let start = at(monday.plusDays(-1), 12)
    var trial = try Nof1ProtocolEngine.createFrozenTrial(
        trialId: "T-1", hypothesisId: "H-1", hypothesisStatement: "Magnesium raises HRV", competingHypothesis: "Null",
        compound: "magnesium_glycinate", doseMg: 200, timingRule: "21:00", primaryMetric: .hrvMs, expectedDirection: .increase,
        baselineDaysRequired: 3, activeDaysRequired: 3, washoutDays: 3, frozenAtEpochSec: start)
    trial = try Nof1ProtocolEngine.beginBaselineGate(trial, nowSec: start)
    let dose = try DoseEvent("d", "magnesium_glycinate", "Magnesium", 200, at(monday, 21), 12)
    // Monday's own row is the sleep that ended before the dose. Its journal answers are still Monday's.
    let nights = [
        WearableDayObservationInput(dayIso: monday.description, hrvMs: 40, confounders: [.alcohol]),
        WearableDayObservationInput(dayIso: monday.plusDays(1).description, hrvMs: 70),
    ]
    let synced = try TrialAutoObserver.sync(trial: trial, metrics: nights, doses: [dose], zone: .utc,
                                            upToDayIso: monday.plusDays(1).description).trial
    let observed = try #require(synced.baselineObservations.first { $0.date == monday.description })
    #expect(observed.metricValue == 70 && observed.doseTaken == true && observed.confounders == [.alcohol])
    // Sunday had no dose and is answered by the sleep that ended on Monday. Tuesday's night has not come yet.
    #expect(synced.baselineObservations.map(\.date) == [monday.plusDays(-1).description, monday.description])
    #expect(synced.baselineObservations.first?.metricValue == 40 && synced.baselineObservations.first?.doseTaken == false)
}
