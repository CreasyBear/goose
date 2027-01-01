import Foundation
import StrandCore
import WhoopStore
import XCTest
@testable import NoopCore

/// What a host asks the clock, over the bridge and on a real store.
final class CoreClockOpsTests: XCTestCase {
    /// 1 December 2026, 12:00 in Perth. 11 January 2027, 17:05 in Sydney, which was 14:05 in Perth.
    private let start = 1_796_097_600, out = 1_799_647_500

    override func tearDown() {
        HostTimeZone.reset()
        super.tearDown()
    }

    private func ask(_ op: String, _ args: [String: Any] = [:], _ store: WhoopStore?) async throws -> [String: Any] {
        let json = String(decoding: try JSONSerialization.data(withJSONObject: args), as: UTF8.self)
        let answer = await CoreClockOps.run(op, json: json, store: store, snapshot: GooseClock.live().snapshot())
        return try XCTUnwrap(JSONSerialization.jsonObject(with: Data(answer.utf8)) as? [String: Any], answer)
    }

    private func travelled() async throws -> WhoopStore {
        let store = try await WhoopStore.inMemory()
        for (zone, seen, stays) in [("Australia/Perth", start, 1), ("Australia/Sydney", out, 2)] {
            HostTimeZone.configure(tzId: zone)
            let noted = try await ask("clock.note", ["now": seen], store)
            XCTAssertEqual(noted["ok"] as? Bool, true)
            XCTAssertEqual(noted["zoneId"] as? String, zone)
            XCTAssertEqual(noted["stays"] as? Int, stays)
        }
        return store
    }

    func testThePagesQuestionsAreAnsweredFromTheListInTheStore() async throws {
        let store = try await travelled()
        // 02:00 in Perth on 12 January is 05:00 in Sydney. The record that says where it was is on the 11th.
        let night = out + 11 * 3_600 + 55 * 60
        let days = try await ask("clock.days", ["moments": [start, night, night], "offsets": [NSNull(), NSNull(), 28_800]], store)
        XCTAssertEqual(days["days"] as? [String], ["2026-12-01", "2027-01-12", "2027-01-11"])
        let plain = try await ask("clock.days", ["moments": [start]], store)
        XCTAssertEqual(plain["days"] as? [String], ["2026-12-01"])

        let ranges = try await ask("clock.ranges", ["from": "2027-01-10", "to": "2027-01-12"], store)
        let read = try XCTUnwrap(ranges["days"] as? [[String: Any]])
        XCTAssertEqual(read.map { $0["day"] as? String }, ["2027-01-10", "2027-01-11", "2027-01-12"])
        let stretches = read.compactMap { $0["ranges"] as? [[Int]] }.flatMap { $0 }
        XCTAssertEqual(stretches.map { $0[1] - $0[0] }, [24, 21, 24].map { $0 * 3_600 })
        XCTAssertEqual(stretches[0][1], stretches[1][0], "One day begins where the other ends")

        let picked = try await ask("clock.moment", ["day": "2027-01-11", "clock": 3_600], store)
        XCTAssertEqual(picked["answer"] as? String, "once")
        XCTAssertEqual(picked["at"] as? Int, out + 7 * 3_600 + 55 * 60, "01:00 of the morning after, in Sydney")
        let never = try await ask("clock.moment", ["day": "2027-01-11", "clock": 15 * 3_600], store)
        XCTAssertEqual(never["answer"] as? String, "never")
        XCTAssertEqual(never["at"] as? Int, out)

        let today = try await ask("clock.today", ["now": out], store)
        XCTAssertEqual([today["day"], today["lastNight"], today["nightBefore"], today["tonight"]].map { $0 as? String },
                       ["2027-01-11", "2027-01-11", "2027-01-10", "2027-01-12"])
        XCTAssertEqual(today["turnsAt"] as? Int, stretches[1][1])
        XCTAssertEqual(today["zoneId"] as? String, "Australia/Sydney")
        XCTAssertEqual(today["offsetSec"] as? Int, 39_600)
    }

    func testBeforeTheFirstNoteTheZoneOfThePhoneCounts() async throws {
        HostTimeZone.configure(tzId: "Australia/Perth")
        let store = try await WhoopStore.inMemory()
        let days = try await ask("clock.days", ["moments": [start]], store)
        XCTAssertEqual(days["days"] as? [String], ["2026-12-01"])
        let list = try await ZoneHistory.read(store)
        XCTAssertNil(list, "A question writes nothing")
    }

    func testWhatCannotBeAnsweredSaysWhy() async throws {
        let store = try await WhoopStore.inMemory()
        for (op, args, error, field) in [
            ("clock.days", ["moments": [1, 2], "offsets": [0]], "invalidRequest", "offsets"),
            ("clock.days", [:], "invalidRequest", nil),
            ("clock.ranges", ["from": "2027-01-12", "to": "2027-01-11"], "invalidRequest", "from"),
            ("clock.ranges", ["from": "1900-01-01", "to": "2027-01-11"], "invalidRequest", "from"),
            ("clock.moment", ["day": "2027-02-30", "clock": 0], "invalidRequest", "day"),
            ("clock.moment", ["day": "2027-02-20", "clock": 86_400], "invalidRequest", "clock"),
            ("clock.elsewhere", [:], "unknownOp", nil),
        ] as [(String, [String: Any], String, String?)] {
            let answer = try await ask(op, args, store)
            XCTAssertEqual(answer["error"] as? String, error, "\(op) \(args)")
            XCTAssertEqual(answer["field"] as? String, field, "\(op) \(args)")
        }
        let none = try await ask("clock.today", [:], nil)
        XCTAssertEqual(none["error"] as? String, "noStore")
        let lost = try await ask("clock.note", ["now": 0], store)
        XCTAssertEqual(lost["error"] as? String, "notSaved", "A phone that shows 1970 has lost its clock")
    }
}
