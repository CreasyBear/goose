import Foundation
import StrandCore
import XCTest

final class GooseTimeTests: XCTestCase {
    func testCapturedOffsetsAndLocalRollover() throws {
        // 2024-02-29 00:00 UTC. Positive and negative offsets cross UTC midnight in opposite directions.
        let midnightUTC = 1_709_164_800
        let leapDay = try XCTUnwrap(CivilDate(iso: "2024-02-29"))
        let priorDay = try XCTUnwrap(CivilDate(iso: "2024-02-28"))
        let nextDay = try XCTUnwrap(CivilDate(iso: "2024-03-01"))
        for (place, offsetMinutes) in [("Perth", 480), ("New York", -300), ("Chatham", 765)] {
            let localMidnight = midnightUTC - offsetMinutes * 60
            let before = try XCTUnwrap(CaptureInstant(utcSeconds: localMidnight + 3 * 3_600 + 59 * 60,
                                                     tzOffsetMinutes: offsetMinutes), place)
            let at = try XCTUnwrap(CaptureInstant(utcSeconds: localMidnight + 4 * 3_600,
                                                 tzOffsetSeconds: offsetMinutes * 60), place)
            XCTAssertEqual(before.civilDate, leapDay, place)
            XCTAssertEqual(at.civilDate, leapDay, place)
            XCTAssertEqual(before.logicalDay().civilDate, priorDay, place)
            XCTAssertEqual(at.logicalDay().civilDate, leapDay, place)
            XCTAssertEqual(before.wakeNight().wakeDate, leapDay, place)
            XCTAssertEqual(before.wakeNight().precedingEveningDate, priorDay, place)
            XCTAssertEqual(at.wakeNight().wakeDate, nextDay, place)
            XCTAssertEqual(at.wakeNight().precedingEveningDate, leapDay, place)
            XCTAssertLessThan(before, at, place)
        }
    }

    func testExplicitNightAndCustomRollover() throws {
        let atFour = try XCTUnwrap(CaptureInstant(utcSeconds: 1_709_179_200, tzOffsetMinutes: 0))
        let wakeEventNight = try XCTUnwrap(WakeNight(wakeDate: atFour.civilDate))
        let logicalDay = atFour.logicalDay(rolloverHour: 5)
        XCTAssertEqual(logicalDay.rolloverHour, 5)
        XCTAssertNotEqual(logicalDay, atFour.logicalDay())
        XCTAssertEqual(logicalDay.civilDate, wakeEventNight.precedingEveningDate)
        XCTAssertEqual(atFour.wakeNight(rolloverHour: 5), wakeEventNight)
        XCTAssertNotEqual(atFour.wakeNight(), wakeEventNight)
    }

    func testCivilDateValidationAndArithmetic() throws {
        let leapDay = try XCTUnwrap(CivilDate(iso: "2024-02-29"))
        for invalid in ["2026-02-29", "2026-02-30", "1900-02-29", "2026-13-01", "2026-2-09", "２０２４-02-29", "2024-02-29\n"] {
            XCTAssertNil(CivilDate(iso: invalid), invalid)
        }
        XCTAssertNotNil(CivilDate(iso: "2000-02-29"))
        let march = try XCTUnwrap(leapDay.addingDays(1))
        XCTAssertEqual(march.iso, "2024-03-01")
        XCTAssertEqual(leapDay.days(to: march), 1)
        XCTAssertEqual(march.days(to: leapDay), -1)
        XCTAssertLessThan(leapDay, march)
        XCTAssertEqual(leapDay.utcMidnightEpochSeconds, HostTimeZone.utcMidnightEpoch(forDayKey: leapDay.iso))
        XCTAssertNil(leapDay.addingDays(Int.max))
        let first = try XCTUnwrap(CivilDate(iso: "0000-01-01"))
        XCTAssertNil(first.addingDays(-1))
        XCTAssertNil(WakeNight(wakeDate: first))
    }

    func testCaptureValidationAndWestOfUTCAtUnixEpoch() throws {
        XCTAssertNil(CaptureInstant(utcSeconds: 0, tzOffsetMinutes: 999))
        XCTAssertNil(CaptureInstant(utcSeconds: 0, tzOffsetMinutes: -721))
        XCTAssertNil(CaptureInstant(utcSeconds: -1, tzOffsetMinutes: 0))
        XCTAssertNil(CaptureInstant(utcSeconds: 0, tzOffsetSeconds: 61))
        XCTAssertNil(CaptureInstant(utcSeconds: Int.max, tzOffsetMinutes: 840))
        let west = try XCTUnwrap(CaptureInstant(utcSeconds: 0, tzOffsetMinutes: -720))
        let east = try XCTUnwrap(CaptureInstant(utcSeconds: 0, tzOffsetMinutes: 840))
        XCTAssertEqual(west.civilDate.iso, "1969-12-31")
        XCTAssertEqual(west.wakeNight().wakeDate.iso, "1970-01-01")
        XCTAssertEqual(east.civilDate.iso, "1970-01-01")
    }

    func testCodingCannotBypassValidation() throws {
        let encoder = JSONEncoder()
        let decoder = JSONDecoder()
        let instant = try XCTUnwrap(CaptureInstant(utcSeconds: 1_709_164_800, tzOffsetMinutes: 765))
        XCTAssertEqual(try decoder.decode(CaptureInstant.self, from: encoder.encode(instant)), instant)
        XCTAssertEqual(try decoder.decode(CivilDate.self, from: encoder.encode(instant.civilDate)), instant.civilDate)
        XCTAssertEqual(try decoder.decode(LogicalDay.self, from: encoder.encode(instant.logicalDay())), instant.logicalDay())
        XCTAssertEqual(try decoder.decode(WakeNight.self, from: encoder.encode(instant.wakeNight())), instant.wakeNight())
        XCTAssertThrowsError(try decoder.decode(CaptureInstant.self, from: Data(#"{"utcSeconds":0,"tzOffsetMinutes":999}"#.utf8)))
        XCTAssertThrowsError(try decoder.decode(CivilDate.self, from: Data(#""2026-02-30""#.utf8)))
        XCTAssertThrowsError(try decoder.decode(LogicalDay.self, from: Data(#"{"civilDate":"2024-02-29","rolloverHour":24}"#.utf8)))
        XCTAssertThrowsError(try decoder.decode(WakeNight.self, from: Data(#"{"wakeDate":"0000-01-01"}"#.utf8)))
    }
}
