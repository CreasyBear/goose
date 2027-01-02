import GooseBiohack
import Testing
@testable import GooseAppState

// Aligned Nights, Matched Nights, similar days and the chart's dose marks share one night rule (TRENDS-023, 025, 029, 047).

private let day0 = PkLocalDate(iso: "2026-03-01")!

private func dose(_ day: Int64, _ hour: Int64) -> GooseDoseRecord {
    GooseDoseRecord(id: "d\(day)-\(hour)", compoundId: "caffeine", amount: 100, unit: .mg,
                    takenAtEpochSec: day0.plusDays(day).atStartOfDay(.utc) + hour * 3_600)
}

/// HRV of 50 on every night but the ones that end on `raised` days.
private func nights(_ count: Int64, raised: Set<Int64>) -> [TrendsInputs.Day] {
    (0..<count).map { TrendsInputs.Day(dayIso: day0.plusDays($0).description, hrvMs: raised.contains($0) ? 80 : 50) }
}

@Test func nightZeroIsTheFirstSleepAfterTheDose() throws {
    // 21:00 on days 5 and 15, and 01:00 on day 11, which is still day 10. The sleeps that end on 6, 11 and 16 answer them.
    let doses = [dose(5, 21), dose(11, 1), dose(15, 21)]
    let aligned = AlignedNightsSnapshot.build(compoundId: "caffeine", doses: doses, days: nights(20, raised: [6, 11, 16]), zone: .utc)
    #expect(aligned.eventCount == 3 && !aligned.isAbstained)
    #expect(aligned.nights.map(\.hrvMs) == [50, 50, 80, 50, 50])
    #expect(aligned.hrvDeltaMs == 30)
}

@Test func anEveningDoseAndOneBeforeTheSameSleepAreOneNight() {
    let aligned = AlignedNightsSnapshot.build(compoundId: "caffeine", doses: [dose(5, 21), dose(6, 1)], days: nights(20, raised: []), zone: .utc)
    #expect(aligned.eventCount == 1)
}

@Test func matchedNightsAreTheNightsAfterADose() throws {
    let split = try #require(DoseNightSplit.build(compoundId: "caffeine", doses: [dose(-1, 21), dose(3, 21), dose(5, 1)],
                                                  startDayIso: day0.description, days: 8, zone: .utc))
    // Taken the evening before the window, on day 3, and after midnight on day 4: nights 0, 4 and 5.
    #expect(split.exposed == [0, 4, 5])
    // Each night straight after one of those is left out of both sides.
    #expect(split.unexposed == [2, 3, 7])
    #expect(DoseNightSplit.build(compoundId: "caffeine", doses: [], startDayIso: "bad", days: 8, zone: .utc) == nil)
}

@Test func aNightOfARestOrSickDayIsOnNoSide() async throws {
    // Night 6 is of a sick day and night 9 of a rest day. Nights 3, 6, 11 and 16 answer a dose.
    let day = { (n: Int64) in day0.plusDays(n).description }
    let store = try await RestAndSickDays(sick: [day(6)], rest: day(9)...day(9))
    let doses = [dose(2, 21), dose(5, 21), dose(11, 1), dose(15, 21)]
    let days = (Int64(0)..<20).map { n in
        TrendsInputs.Day(dayIso: day(n), hrvMs: n == 6 ? 20 : n == 9 ? 200 : [3, 11, 16].contains(n) ? 80 : 50, restingHrBpm: 55)
    }
    var trends = TrendsInputs(zone: .utc, endDayIso: day(19), days: days, doses: doses)
    await trends.askDaysLeftOut(reader: store.reader)
    func aligned() -> AlignedNightsSnapshot {
        AlignedNightsSnapshot.build(compoundId: "caffeine", doses: doses, days: days, zone: .utc, leavingOut: trends.leavingOut)
    }
    func split() -> DoseNightSplit? {
        DoseNightSplit.build(compoundId: "caffeine", doses: doses, startDayIso: day0.description, days: 20, zone: .utc,
                             leavingOut: trends.leavingOut)
    }
    func similar() -> SimilarDays {
        SimilarDayMatchSummary.find(compoundId: "caffeine", doses: [dose(5, 15), dose(15, 15)], days: days, zone: .utc,
                                    leavingOut: trends.leavingOut)
    }
    #expect(aligned().eventCount == 3)
    #expect(aligned().nights.map(\.hrvMs) == [50, 50, 80, 50, 50])
    #expect(aligned().nights.map(\.scoredEvents) == [2, 3, 3, 3, 3])
    #expect(aligned().hrvDeltaMs == 30)
    #expect(aligned().leftOut == 2, "night 6, and night 9 two before the dose night 11")
    #expect(split()?.exposed == [3, 11, 16])
    // Night 7 comes after the sick night, which answered a dose, so it still counts as neither.
    #expect(split()?.unexposed == [0, 1, 2, 5, 8, 10, 13, 14, 15, 18, 19])
    #expect(split()?.leftOut == [6, 9])
    #expect(similar().matches.isEmpty && similar().leftOut == 1, "the only other dose was answered by the sick night")

    try store.damage()
    await trends.askDaysLeftOut(reader: store.reader)
    #expect(aligned().isAbstained && aligned().nights.isEmpty && aligned().hrvDeltaMs == nil && aligned().leftOut == nil)
    #expect(split()?.exposed == [] && split()?.unexposed == [] && split()?.leftOut == nil)
    #expect(similar().matches.isEmpty && similar().leftOut == nil)
}

/// The three dose nights are 6, 11 and 16. HRV is missing on the second night after one dose, and resting heart rate after two.
@Test func eachMeanOfAnAlignedNightSaysHowManyNightsItRestsOn() throws {
    let days = (Int64(0)..<20).map { n in
        TrendsInputs.Day(dayIso: day0.plusDays(n).description, hrvMs: n == 8 ? nil : n == 13 ? 60 : 50,
                         restingHrBpm: n == 8 || n == 13 ? nil : 55, sleepMinutes: 420)
    }
    let aligned = AlignedNightsSnapshot.build(compoundId: "caffeine", doses: [dose(5, 21), dose(10, 21), dose(15, 21)], days: days, zone: .utc)
    let second = try #require(aligned.nights.last)
    #expect(second.offset == 2 && second.scoredEvents == 3)
    #expect(second.hrvMs == 55 && second.hrvNights == 2)
    #expect(second.restingHrBpm == nil && second.restingHrNights == 1, "one night is no mean")
    #expect(second.sleepMinutes == 420 && second.sleepNights == 3 && second.recoveryNights == 0)
}

@Test func aDoseAfterMidnightIsMarkedOnTheDayItBelongsTo() throws {
    let input = TrendsInputs(zone: .utc, endDayIso: day0.plusDays(20).description, days: nights(21, raised: []), doses: [dose(11, 1)])
    let overlay = try #require(try TrendsSnapshot.build(input).overlays.first { $0.days == 21 })
    #expect(overlay.doseDays == [10])
}

@Test func aSimilarDayShowsTheNightThatFollowedIt() throws {
    let days = (Int64(0)..<20).map { n in
        TrendsInputs.Day(dayIso: day0.plusDays(n).description, hrvMs: n == 6 ? 80 : 50, restingHrBpm: 55)
    }
    let matches = SimilarDayMatchSummary.build(compoundId: "caffeine", doses: [dose(5, 15), dose(15, 15)], days: days, zone: .utc)
    let match = try #require(matches.first)
    #expect(match.dayIso == day0.plusDays(5).description)
    #expect((match.hrvDeltaMs ?? 0) > 25)  // the raised night, not the one that ended before the dose
    // Three days are no mean to set it against. The match stays.
    let few = SimilarDayMatchSummary.build(compoundId: "caffeine", doses: [dose(5, 15), dose(15, 15)], days: Array(days[5...7]), zone: .utc)
    #expect(few.count == 1 && few.first?.hrvDeltaMs == nil)
}
