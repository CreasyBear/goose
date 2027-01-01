import Foundation
import XCTest
@testable import StrandCore

/// The day of a moment, and what is made from it.
final class GooseDayTests: XCTestCase {
    private func day(_ iso: String) -> GooseDay { GooseDay(iso: iso)! }

    private func hours(_ iso: String, _ places: ZoneHistory) -> [Double] {
        day(iso).ranges(in: places).map { Double($0.count) / 3_600 }
    }

    /// Lands in Perth in the afternoon, or in the night at 01:30, half an hour after the day turned in Sydney.
    private let afternoon = places(perth, since: "2026-12-01 12:00", (sydney, at("2027-01-11 14:05", perth)), (perth, at("2027-01-14 17:20", perth)))
    private let night = places(perth, since: "2026-12-01 12:00", (sydney, at("2027-01-11 14:05", perth)), (perth, at("2027-01-15 01:30", perth)))
    private let dateLine = places("America/Los_Angeles", since: "2027-01-05 12:00",
                                  ("Pacific/Auckland", at("2027-01-10 22:00", "America/Los_Angeles")),
                                  ("America/Los_Angeles", at("2027-01-20 19:00", "Pacific/Auckland")))
    private let home = places(sydney, since: "2026-09-01 12:00")

    func testEveryMomentIsOnOneDayAndOnNoOther() {
        for (places, first, last) in [(afternoon, "2027-01-09", "2027-01-17"), (night, "2027-01-09", "2027-01-17"),
                                      (dateLine, "2027-01-08", "2027-01-23"), (home, "2026-10-01", "2026-10-07"),
                                      (home, "2027-04-01", "2027-04-07")] {
            let from = day(first), count = from.date.days(to: day(last).date)
            let days = (0...count).map { GooseDay(from.date.addingDays($0)!)! }, ranges = days.map { $0.ranges(in: places) }
            // The days beside the first and the last one are not in the list, so the walk stays one day inside.
            for moment in stride(from: ranges[1][0].lowerBound, to: ranges[count][0].lowerBound, by: 600) {
                let on = days.indices.filter { i in ranges[i].contains { $0.contains(moment) } }.map { days[$0].iso }
                XCTAssertEqual(on, [GooseDay(of: moment, in: places).iso], "\(moment)")
            }
        }
    }

    func testHowLongADayIs() {
        XCTAssertEqual(["2027-01-10", "2027-01-11", "2027-01-14", "2027-01-15"].map { hours($0, afternoon) }, [[24], [21], [27], [24]])
        XCTAssertEqual(["2027-01-14", "2027-01-15"].map { hours($0, night) }, [[24, 2.5], [0.5, 24]], "The clock went back over 04:00")
        XCTAssertEqual(["2026-10-03", "2026-10-04", "2027-04-03", "2027-04-04"].map { hours($0, home) }, [[23], [24], [25], [24]])
        XCTAssertEqual(["2027-01-10", "2027-01-11"].map { hours($0, dateLine) }, [[18], [9]])
        let skipped = places("Pacific/Pago_Pago", since: "2027-01-05 12:00", ("Pacific/Kiritimati", at("2027-01-10 03:30", "Pacific/Pago_Pago")))
        XCTAssertEqual(["2027-01-09", "2027-01-10", "2027-01-11"].map { hours($0, skipped) }, [[23.5], [], [23.5]])
    }

    func testATimeOnADay() {
        XCTAssertEqual(day("2026-12-23").moment(clock: 4 * 3_600, in: afternoon), .once(at("2026-12-23 04:00", perth)))
        XCTAssertEqual(day("2026-12-23").moment(clock: 3_600, in: afternoon), .once(at("2026-12-24 01:00", perth)), "The morning after")
        let first = at("2027-04-04 01:30", sydney) + 3_600
        XCTAssertEqual(day("2027-04-03").moment(clock: 9_000, in: home), .twice(first, first + 3_600), "02:30, before and after the change")
        XCTAssertEqual(day("2026-10-03").moment(clock: 9_000, in: home), .never(jumpedAt: at("2026-10-04 03:00", sydney)))
        XCTAssertEqual(day("2027-01-14").moment(clock: 18 * 3_600, in: afternoon),
                       .twice(at("2027-01-14 18:00", sydney), at("2027-01-14 18:00", perth)))
        XCTAssertEqual(day("2027-01-11").moment(clock: 15 * 3_600, in: afternoon), .never(jumpedAt: at("2027-01-11 14:05", perth)))
        for clock in stride(from: 0, to: 86_400, by: 1_200) {
            guard case .once(let moment) = day("2026-12-23").moment(clock: clock, in: afternoon) else { return XCTFail("\(clock)") }
            XCTAssertEqual(GooseDay(of: moment, in: afternoon), day("2026-12-23"), "A time of a day is on that day")
        }
    }

    func testTheWordsForNow() {
        for (clock, today, turns) in [("2026-12-24 01:30", "2026-12-23", "2026-12-24 04:00"), ("2026-12-24 03:59", "2026-12-23", "2026-12-24 04:00"),
                                      ("2026-12-24 04:00", "2026-12-24", "2026-12-25 04:00")] {
            let now = Today(at: at(clock, perth), in: afternoon), date = CivilDate(iso: today)!
            XCTAssertEqual(now.day.iso, today, clock)
            XCTAssertEqual(now.turnsAt, at(turns, perth), clock)
            XCTAssertEqual([now.nightBefore, now.lastNight, now.tonight].map(\.wakeDate), [date.addingDays(-1)!, date, date.addingDays(1)!], clock)
            XCTAssertEqual(now.zoneId, perth)
        }
        XCTAssertEqual(Today(at: at("2027-01-15 01:45", perth), in: night).turnsAt, at("2027-01-15 04:00", perth), "The 14th, for the second time")
    }

    /// The rules it takes the place of give the same answer wherever they are right.
    func testTheSameAnswerAsTheTypesBeforeIt() throws {
        for (i, minutes) in stride(from: -720, through: 840, by: 15).enumerated() {
            for hour in 0..<48 {
                let moment = at("2026-12-23 00:00", "UTC") + i * 86_400 + hour * 3_600 + 59 * (i % 61)
                let instant = try XCTUnwrap(CaptureInstant(utcSeconds: moment, tzOffsetMinutes: minutes))
                let new = GooseDay(of: moment, offset: minutes * 60)
                XCTAssertEqual(new.date, instant.logicalDay().civilDate)
                XCTAssertEqual(new.night, instant.wakeNight())
            }
        }
    }

    func testADayIsWrittenAsItsDateAndNothingElseIsRead() throws {
        XCTAssertEqual(String(decoding: try JSONEncoder().encode([day("2026-12-23")]), as: UTF8.self), #"["2026-12-23"]"#)
        XCTAssertEqual(try JSONDecoder().decode([GooseDay].self, from: Data(#"["2026-12-23"]"#.utf8)), [day("2026-12-23")])
        for bad in ["2026-02-30", "0000-06-01", "9999-12-31", ""] {
            XCTAssertNil(GooseDay(iso: bad), bad)
            XCTAssertThrowsError(try JSONDecoder().decode([GooseDay].self, from: Data("[\"\(bad)\"]".utf8)), bad)
        }
        XCTAssertEqual(GooseDay(of: Int.max, offset: Int.max).iso, "9998-12-31", "No record says this, and none can stop the app")
    }
}
