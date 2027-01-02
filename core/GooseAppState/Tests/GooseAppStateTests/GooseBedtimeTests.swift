import Foundation
import Testing
@testable import GooseAppState
import GooseBiohack

// One bedtime for every "at bed", the same on both phones: the one the user set, else the usual one, else 23:00.

private let perth = PkZone.fixed(offsetSec: 8 * 3_600)
private let day = PkLocalDate(iso: "2026-12-22")!
private let window = DoseDueSlots.logicalDayWindow(day, zone: perth)

private func at(_ hour: Int64, _ minute: Int64 = 0, ago: Int64 = 0) -> Int64 {
    day.atStartOfDay(perth) + (hour - ago * 24) * 3_600 + minute * 60
}

private func bed(logged: Int64? = nil, planned: Int64? = nil, nights: [Int64] = []) -> GooseBedtime {
    GooseBedtime.resolve(windowStart: window.start, windowEnd: window.end, zone: perth, logged: logged, planned: planned, nightStarts: nights)
}

@Test func theBedtimeIsTheOneThatWasSetThenTheUsualOneThenAnAssumedOne() {
    let nights = (1...8).map { at(22, 20 + $0 % 2 * 20, ago: $0) }  // 22:40 and 22:20, four of each
    #expect(bed(logged: at(22), planned: at(22, 43), nights: nights) == GooseBedtime(epochSec: at(22), source: .planned, words: "Planned bedtime"))
    #expect(bed(planned: at(22, 43), nights: nights).epochSec == at(22, 43))
    let usual = bed(nights: nights)
    #expect(usual.source == .usual && usual.epochSec == at(22, 30) && usual.words == "Usual bedtime, from 8 nights")
    let assumed = bed()
    #expect(assumed.source == .assumed && assumed.epochSec == at(23) && assumed.words == "23:00 assumed" && assumed.known == nil)
}

@Test func aBedtimeOfAnotherDayIsPutAsideAndFewNightsAreNotUsual() {
    #expect(bed(planned: at(22, ago: 1)).source == .assumed)
    #expect(bed(nights: (1...6).map { at(22, ago: $0) }).source == .assumed)
    // Around midnight the middle is on the clock and not in the numbers, and it is still the evening of this day.
    #expect(bed(nights: (1...8).map { at($0 % 2 == 0 ? 23 : 25, ago: $0) }).epochSec == at(24))
    // Somebody who goes to bed in the morning has no bedtime from 16:00 to 04:00.
    #expect(bed(nights: (1...8).map { at(9, ago: $0) }).source == .assumed)
}

@Test func thePlannersBedByIsTheNextWakeLessWhatTonightNeeds() {
    #expect(GooseBedtime.bedBy(wakeMinute: 7 * 60, needMinutes: 497, nowSec: at(21), zone: perth) == at(22, 43))
    #expect(GooseBedtime.bedBy(wakeMinute: 7 * 60, needMinutes: 480, nowSec: at(25), zone: perth) == at(23))
}

/// The sample person's bedtime is in their file, so nothing about it is assumed and both phones have the same level at bed.
@Test func theSamplePersonGoesToBedWhenTheirFileSays() async throws {
    let person = try await SamplePerson()
    let logged = try await person.journal.metabolicLog("2026-12-22")?.bedtimeEpochSec
    let asked = try #require(person.at("person", "bedtime") as? String)
    #expect(bed(logged: logged) == GooseBedtime(epochSec: SamplePerson.at("2026-12-22T\(asked)"), source: .planned, words: "Planned bedtime"))
}
