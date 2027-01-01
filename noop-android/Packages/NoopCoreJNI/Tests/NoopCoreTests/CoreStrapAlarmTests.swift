import Foundation
@testable import NoopCore
import XCTest

/// The alarm's rule has its tests in `StrapAlarmTests`. Here: what Android sends and gets back.
final class CoreStrapAlarmTests: XCTestCase {
    /// Wednesday 17 June 2026, 22:00 in Perth, and seven the next morning.
    private let evening = 1_781_704_800
    private var seven: Int { evening + 9 * 3_600 }

    /// An alarm at 07:00, and at 09:00 on Saturdays, for the strap `strapId`. Nil: nobody has said which.
    private func wake(for strapId: String?, minute: Int = 420) -> [String: Any] {
        var wake: [String: Any] = ["minute": minute, "days": [Any](), "minuteByDay": ["7": 540]]
        wake["strapId"] = strapId
        return wake
    }

    /// One call as Android makes it, with the note that the last one gave back.
    private func say(_ what: String, _ more: [String: Any] = [:], note: inout Any?) throws -> [String: Any] {
        var told: [String: Any] = [
            "say": what, "strapId": "aa:bb", "now": evening, "zone": "Australia/Perth", "kind": "whoop4", "isReachable": true,
            "wakes": [wake(for: "aa:bb")],
        ]
        told.merge(more) { $1 }
        if let note { told["alarm"] = note }
        let answer = CoreStrapAlarm.run(String(decoding: try JSONSerialization.data(withJSONObject: told), as: UTF8.self))
        let read = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(answer.utf8)) as? [String: Any])
        if let next = read["alarm"] { note = next }
        return read
    }

    func testAnAlarmIsSetAndClearedStepByStep() throws {
        var note: Any?
        func step(_ what: String, _ more: [String: Any] = [:]) throws -> String? { try say(what, more, note: &note)["step"] as? String }
        XCTAssertEqual(try step("tap"), "readClock")
        XCTAssertEqual(try step("clock", ["strapClock": evening]), "readAlarm")
        let set = try say("held", ["body": "0100000000000000040020"], note: &note)
        XCTAssertEqual(set["step"] as? String, "setAlarm")
        XCTAssertEqual(set["stepSec"] as? Int, seven)
        XCTAssertEqual(try step("sent"), "readAlarm")
        let time = (0..<4).map { String(format: "%02x", (seven >> (8 * $0)) & 0xFF) }.joined()
        let there = try say("held", ["body": "0101\(time)0000040020"], note: &note)
        XCTAssertEqual(there["state"] as? String, "set")
        XCTAssertEqual(there["mayRingSec"] as? Int, seven)
        XCTAssertEqual(there["lookAgainSec"] as? Int, seven + 120)

        let off: [String: Any] = ["wakes": [Any]()]
        XCTAssertEqual(try step("tap", off), "readAlarm")
        XCTAssertEqual(try step("held", off.merging(["body": "0101\(time)0000040020"]) { $1 }), "clearAlarm")
        XCTAssertEqual(try step("sent", off), "readAlarm")
        let gone = try say("held", off.merging(["body": "0100000000000000040020"]) { $1 }, note: &note)
        XCTAssertEqual(gone["state"] as? String, "off")
        XCTAssertNil(gone["mayRingSec"])
    }

    func testAnAlarmThatIsForAnotherStrapSendsNothing() throws {
        var note: Any?
        let other = try say("linked", ["wakes": [wake(for: "cc:dd")]], note: &note)
        XCTAssertEqual(other["step"] as? String, "wait")
        XCTAssertEqual(other["state"] as? String, "forAnotherStrap")
        XCTAssertEqual(other["isOneWithoutStrap"] as? Bool, false)
        XCTAssertNil(other["alarmSec"])
        XCTAssertEqual(try say("tap", note: &note)["step"] as? String, "readClock")
    }

    /// Version 0.2 set it, and wrote down no strap. Whatever the strap does, it waits for the user's word.
    func testAnAlarmWithoutAStrapSendsNothingUntilTheUserSaysWhichOneItIsFor() throws {
        for kind in ["whoop4", "whoop5"] {
            var note: Any?
            let waits: [String: Any] = ["kind": kind, "wakes": [wake(for: nil)], "before": ["alarmSec": seven, "atSec": evening - 60]]
            for word in ["linked", "look", "ask", "silent"] {
                let answer = try say(word, waits, note: &note)
                XCTAssertEqual(answer["step"] as? String, "wait")
                XCTAssertEqual(answer["state"] as? String, "forNoStrapYet")
                XCTAssertEqual(answer["isOneWithoutStrap"] as? Bool, true)
                XCTAssertEqual(answer["mayRingSec"] as? Int, seven, "what 0.2 sent can ring this once")
                XCTAssertNil(answer["alarmSec"])
            }
            let said = try say("tap", ["kind": kind], note: &note)
            XCTAssertEqual(said["isOneWithoutStrap"] as? Bool, false)
            XCTAssertEqual(said["state"] as? String, kind == "whoop4" ? "working" : "needsPermission")
            XCTAssertEqual(said["step"] as? String, kind == "whoop4" ? "readClock" : "wait")
        }
    }

    /// The other one is earlier, and it does not take the place of the one that is for this strap.
    func testAnAlarmThatWaitsDoesNotHoldUpTheOneThatHasItsStrap() throws {
        var note: Any?
        let two: [String: Any] = ["wakes": [wake(for: nil, minute: 360), wake(for: "aa:bb")]]
        XCTAssertEqual(try say("tap", two, note: &note)["step"] as? String, "readClock")
        XCTAssertEqual(try say("clock", two.merging(["strapClock": evening]) { $1 }, note: &note)["step"] as? String, "readAlarm")
        let set = try say("held", two.merging(["body": "0100000000000000040020"]) { $1 }, note: &note)
        XCTAssertEqual(set["stepSec"] as? Int, seven)
        XCTAssertEqual(set["isOneWithoutStrap"] as? Bool, true)
    }

    func testAStrapThatIsAwayGetsNothingAndTheNoteOfAnotherStrapIsRefused() throws {
        var note: Any?
        let away = try say("tap", ["isReachable": false], note: &note)
        XCTAssertEqual(away["step"] as? String, "wait")
        XCTAssertEqual(away["state"] as? String, "strapAway")
        XCTAssertEqual(try say("look", ["strapId": "cc:dd"], note: &note)["error"] as? String, "otherStrap")
    }

    func testWhatAndroidKeptBeforeIsTakenOver() throws {
        var note: Any?
        let before: [String: Any] = ["alarmSec": seven, "atSec": evening - 60]
        let read = try say("look", ["before": before, "isReachable": false, "wakes": [Any]()], note: &note)
        XCTAssertEqual(read["state"] as? String, "maybeStillOnStrap")
        XCTAssertEqual(read["stateSec"] as? Int, seven)
    }

    /// What 0.2.x sent to a 5.0 or MG, which had asked nobody, and the alarm is switched off now.
    func testA5MGIsClearedOnlyAfterTheYes() throws {
        let off: [String: Any] = ["kind": "whoop5", "wakes": [Any](), "before": ["alarmSec": seven, "atSec": evening - 60]]
        var note: Any?
        let asked = try say("tap", off, note: &note)
        XCTAssertEqual(asked["step"] as? String, "wait")
        XCTAssertEqual(asked["state"] as? String, "clearQuestion")
        XCTAssertEqual(asked["stateSec"] as? Int, seven)
        var other = note
        let left = try say("leave", off, note: &other)
        XCTAssertEqual(left["step"] as? String, "wait")
        XCTAssertEqual(left["state"] as? String, "leftOnStrap")
        XCTAssertEqual(left["mayRingSec"] as? Int, seven)
        XCTAssertEqual(try say("linked", off, note: &other)["state"] as? String, "leftOnStrap")
        XCTAssertEqual(try say("allow", off, note: &note)["step"] as? String, "clearAlarm")
        XCTAssertEqual(try say("clearResult", off.merging(["isAccepted": true]) { $1 }, note: &note)["state"] as? String, "off")
    }

    func testA5MGGetsNothingBeforeTheYesAndTheYesIsKept() throws {
        var note: Any?
        let mg: [String: Any] = ["kind": "whoop5"]
        XCTAssertEqual(try say("tap", mg, note: &note)["state"] as? String, "needsPermission")
        XCTAssertEqual(try say("allow", mg, note: &note)["step"] as? String, "readClock")
        XCTAssertEqual(try say("clock", mg.merging(["strapClock": evening]) { $1 }, note: &note)["step"] as? String, "setAlarm")
        XCTAssertEqual(try say("setResult", mg.merging(["isAccepted": true]) { $1 }, note: &note)["step"] as? String, "readAlarm")
        XCTAssertEqual(try say("linked", mg, note: &note)["step"] as? String, "readClock")
    }

    /// The strap was taken out of the list and paired again. The yes was for the time before.
    func testTheYesGoesWithTheStrapAndGoosesOwnAlarmStaysKnown() throws {
        var note: Any?
        let mg: [String: Any] = ["kind": "whoop5"], off = mg.merging(["wakes": [Any]()]) { $1 }
        for (word, more) in [("tap", [:]), ("allow", [:]), ("clock", ["strapClock": evening]), ("setResult", ["isAccepted": true])] as [(String, [String: Any])] {
            _ = try say(word, mg.merging(more) { $1 }, note: &note)
        }
        XCTAssertEqual(try say("forgotten", off, note: &note)["step"] as? String, "wait")
        let back = try say("linked", off, note: &note)
        XCTAssertEqual(back["step"] as? String, "wait")
        XCTAssertEqual(back["state"] as? String, "clearQuestion")
        XCTAssertEqual(back["stateSec"] as? Int, seven)
        XCTAssertEqual(try say("tap", mg, note: &note)["state"] as? String, "needsPermission")
    }
}
