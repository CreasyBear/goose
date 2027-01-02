import Testing
@testable import GooseAppState
import GooseBiohack

// A dose keeps the wall time and the day it was logged on after the phone changes zone (DOSES-094).

@Test func aDoseTakenAbroadStaysOnItsOwnDay() throws {
    let perth = PkZone.fixed(offsetSec: 8 * 3_600)
    let day = try #require(PkLocalDate(iso: "2026-03-08"))
    // 01:00 in Perth on 9 March: the end of 8 March there, and still 8 March's afternoon in London.
    let takenAt = DoseDueSlots.instant(ofLocalSecond: 3_600, onDay: day, zone: perth)
    var dose = GooseDoseRecord(id: "d", compoundId: "caffeine", amount: 0.125, unit: .mg, takenAtEpochSec: takenAt,
                               utcOffsetSeconds: 8 * 3_600)
    let honolulu = PkZone.fixed(offsetSec: -10 * 3_600)
    #expect(dose.logicalDay(or: .utc) == day && dose.logicalDay(or: honolulu) == day)
    #expect(dose.captureZone(or: honolulu).localSeconds(atEpoch: takenAt) == day.plusDays(1).epochDay * 86_400 + 3_600)
    #expect(dose.amountText == "0.125 mg")

    // Without a stored offset the phone's zone is all there is.
    dose.utcOffsetSeconds = nil
    #expect(dose.logicalDay(or: perth) == day)
    #expect(dose.captureZone(or: honolulu) == honolulu)
    dose.doseUnknown = true
    #expect(dose.amountText == "amount not recorded")
}

/// Every answer is made from a record that was turned into something else. Each of those forms dropped the clock, so a dose of a trip was put
/// on the day and beside the night of the phone.
@Test func noFormOfADoseLosesItsClock() throws {
    let perth = PkZone.fixed(offsetSec: 8 * 3_600), sydney = PkZone.fixed(offsetSec: 11 * 3_600)
    let day = try #require(PkLocalDate(iso: "2026-03-08"))
    // 02:00 in Perth, still the 8th there, is 05:00 on the 9th in Sydney.
    var dose = GooseDoseRecord(id: "d", compoundId: "caffeine", amount: 100, unit: .mg,
                               takenAtEpochSec: DoseDueSlots.instant(ofLocalSecond: 7_200, onDay: day, zone: perth), utcOffsetSeconds: 8 * 3_600)
    #expect(try dose.pkInput().captureZoneOr(sydney) == perth)
    #expect(try ScheduleDose(dose).utcOffsetSec == 28_800 && ScheduleDose(dose.pkInput()).utcOffsetSec == 28_800)
    let intakes = BehaviourDoseDerivation.intakes(doses: [dose])
    #expect(!BehaviourDoseDerivation.derive(intakes, dayIso: "2026-03-08", zone: sydney).isEmpty)
    #expect(BehaviourDoseDerivation.derive(intakes, dayIso: "2026-03-09", zone: sydney).isEmpty)

    let days = (0..<8).map { TrendsInputs.Day(dayIso: day.plusDays($0 - 4).description, hrvMs: 50, restingHrBpm: 55) }
    let split = DoseNightSplit.build(compoundId: "caffeine", doses: [dose], startDayIso: days[0].dayIso, days: 8, zone: sydney)
    #expect(split?.exposed == [5], "the night of the 9th")
    let trends = try TrendsSnapshot.build(TrendsInputs(zone: GooseZoneRecord(offsetSec: 11 * 3_600), endDayIso: "2026-03-11", days: days, doses: [dose]))
    // From 19 February. Its mark is on the 8th, as in the calendar.
    #expect(trends.overlays.first { $0.days == 21 }?.doseDays == [17])

    // One that no place has is none. It does not stop the answer about every other dose.
    dose.utcOffsetSeconds = 999_999
    #expect(try dose.pkInput().utcOffsetSeconds == nil)
}
