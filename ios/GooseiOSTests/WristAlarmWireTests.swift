import StrandCore
import WhoopProtocol
import WhoopStore
import XCTest
@testable import GooseiOS

/// The wrist alarm's commands and the strap's answers, byte for byte, and what the phone writes when a strap comes back.
@MainActor
final class WristAlarmWireTests: XCTestCase {
    /// 19 June 2026, 23:48 UTC, from a capture of the official app arming a WHOOP 4.0.
    private let capturedSec = 1_781_912_880

    private func bytes(_ hex: String) -> [UInt8] {
        let digits = Array(hex.filter { !$0.isWhitespace })
        return stride(from: 0, to: digits.count, by: 2).map { UInt8(String(digits[$0...($0 + 1)]), radix: 16)! }
    }

    private func little(_ sec: Int) -> [UInt8] { (0..<4).map { UInt8((sec >> (8 * $0)) & 0xFF) } }

    /// A whole answer from the strap: `[type, seq, cmd, our seq, result]`, then the body.
    private func answer(_ command: WhoopCommand, _ family: DeviceFamily, result: UInt8 = 1, _ body: [UInt8]) -> [UInt8] {
        if family == .whoop5 {
            return puffinCommandFrame(cmd: command.rawValue, seq: 9, payload: [1, result] + body, type: 0x24)
        }
        let inner: [UInt8] = [36, 9, command.rawValue, 1, result] + body
        let length: [UInt8] = [UInt8(inner.count + 4), 0]
        var frame: [UInt8] = [0xAA]
        frame += length
        frame.append(crc8(length))
        frame += inner
        frame += little(Int(crc32(inner)))
        return frame
    }

    /// The answer as the alarm gets it: through the router, which checks the frame first.
    private func heard(_ frame: [UInt8], _ family: DeviceFamily) -> (command: WhoopCommand, frame: [UInt8])? {
        let router = FrameRouter(state: LiveState())
        router.family = family
        var passedOn: (command: WhoopCommand, frame: [UInt8])?
        router.onAlarmAnswer = { passedOn = (command: $0, frame: $1) }
        router.handle(frame: frame)
        return passedOn
    }

    /// What the core reads in the answer, as the transport hands it over. `sentSec`: Goose sent that alarm before.
    private func held(_ frame: [UInt8], _ family: DeviceFamily, sentSec: Int?) throws -> StrapAlarm.Held {
        let slot = sentSec.map { StrapAlarm.Slot(strapId: "strap", sentBefore: $0, atSec: 0) } ?? StrapAlarm.Slot(strapId: "strap")
        return StrapAlarm(wish: .init(isOn: true, wakeMinute: 0), slot: slot)
            .held(in: try XCTUnwrap(FrameRouter.commandResponsePayload(in: frame, family: family)), kind: family,
                  isAccepted: FrameRouter.isAccepted(in: frame) == true)
    }

    // MARK: - Bytes out

    func testTheThreeCommandsAgainstTheProtocolTable() {
        let four: [(WhoopCommand, [UInt8], String, String)] = [
            (.setAlarmTime, WhoopCommand.setAlarmPayload(epochSec: UInt32(capturedSec), family: .whoop4),
             "01 30d5356a 0000 0000", "SET_ALARM_TIME(66)"),
            (.getAlarmTime, WhoopCommand.readAlarmPayload, "01", "GET_ALARM_TIME(67)"),
            (.disableAlarm, WhoopCommand.clearAlarmPayload(family: .whoop4), "01", "DISABLE_ALARM(69)"),
        ]
        for (command, body, expected, name) in four {
            XCTAssertEqual(body, bytes(expected), name)
            let frame = parseFrame(command.frame(seq: 1, payload: body), family: .whoop4)
            XCTAssertTrue(frame.ok, name)
            XCTAssertEqual(frame.cmdName, name)
        }
        let five: [(WhoopCommand, [UInt8], String, String)] = [
            (.setAlarmTime, WhoopCommand.setAlarmPayload(epochSec: 1_700_000_000, family: .whoop5),
             "04 01 00f15365 0000 2f98000000000000 0000 07 1e", "SET_ALARM_TIME(66)"),
            (.getAlarmTime, WhoopCommand.readAlarmPayload, "01", "GET_ALARM_TIME(67)"),
            (.disableAlarm, WhoopCommand.clearAlarmPayload(family: .whoop5), "02 ff", "DISABLE_ALARM(69)"),
        ]
        for (command, body, expected, name) in five {
            XCTAssertEqual(body, bytes(expected), name)
            let frame = parseFrame(puffinCommandFrame(cmd: command.rawValue, seq: 1, payload: body), family: .whoop5)
            XCTAssertTrue(frame.ok, name)
            XCTAssertEqual(frame.cmdName, name)
        }
    }

    // MARK: - Answers in

    func testAWhoop4SaysWhichAlarmItHolds() throws {
        for (body, expected) in [
            ("01 01 d0728e6a 0000 040020", .alarm(sec: 1_787_720_400)),   // captured on firmware 41.17.6.0
            ("01 00 00000000 0000 040020", .nothing),                     // from a field report
            ("01 00 d0728e6a 0000 040020", .nothing),                     // a time left behind, and none stored
            ("03", .unreadable),
        ] as [(String, StrapAlarm.Held)] {
            let reply = try XCTUnwrap(heard(answer(.getAlarmTime, .whoop4, bytes(body)), .whoop4))
            XCTAssertEqual(reply.command, .getAlarmTime)
            XCTAssertEqual(try held(reply.frame, .whoop4, sentSec: nil), expected, body)
        }
    }

    func testA5MGConfirmsOnlyTheExactTimeThatWasSent() throws {
        func held(_ body: [UInt8], result: UInt8 = 1) throws -> StrapAlarm.Held {
            let reply = try XCTUnwrap(heard(answer(.getAlarmTime, .whoop5, result: result, body), .whoop5))
            return try self.held(reply.frame, .whoop5, sentSec: capturedSec)
        }
        XCTAssertEqual(try held([0x04, 0x01] + little(capturedSec) + [0, 0]), .alarm(sec: capturedSec))
        XCTAssertEqual(try held([0x04, 0x01] + little(capturedSec + 3_600) + [0, 0]), .unreadable)
        XCTAssertEqual(try held([0x04, 0x01] + little(capturedSec) + [0, 0], result: 3), .unreadable)
    }

    func testTheStrapsClockIsReadOnBothKinds() throws {
        for family in DeviceFamily.allCases {
            let right = answer(.getClock, family, little(capturedSec))
            XCTAssertEqual(ClockCorrelation.clockRef(from: right, family: family, wall: 0)?.device, capturedSec)
            let refused = answer(.getClock, family, result: 3, little(capturedSec))
            XCTAssertNil(ClockCorrelation.clockRef(from: refused, family: family, wall: 0))
        }
    }

    // MARK: - A strap that comes back

    private final class Link: GooseWristAlarmLink {
        var alarmStrapId: String? = "strap"
        var alarmStrapKind = DeviceFamily.whoop4
        let isActingOnClock = false
        let clockNote: StrapClockNote? = nil
        var steps: [StrapAlarm.Step] = []
        var isOut = true
        func writeAlarm(_ step: StrapAlarm.Step) -> Bool {
            steps.append(step)
            return isOut
        }
        func agreeToSetClock() {}
        func firstPaired() async -> Int? { nil }
    }

    func testOnlyTheCurrentQuestionCanCompleteOnce() {
        var questions = GooseStrapQuestions()
        questions.sent(.getAlarmTime, number: 4)
        questions.begin(.getAlarmTime)
        questions.sent(.getAlarmTime, number: 5)
        for number in [nil, 0, 4, 6] {
            XCTAssertFalse(questions.accept(.getAlarmTime, number: number))
        }
        XCTAssertTrue(questions.accept(.getAlarmTime, number: 5))
        XCTAssertFalse(questions.accept(.getAlarmTime, number: 5))
    }

    func testAReplyAfterPeripheralReplacementCannotAdvanceTheClock() async throws {
        let suite = "goose.tests.wristAlarm.swapped"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let start = 1_781_712_000
        let alarm = GooseWristAlarm(defaults: defaults, now: { Date(timeIntervalSince1970: TimeInterval(start)) },
                                    zone: { .gmt }, mayWrite: { true }, rememberedKind: { nil })
        alarm.strapChosen("strap")
        alarm.turn(on: true, for: "strap")
        let link = Link()
        alarm.linkSettled(link)
        for _ in 0..<20 { await Task.yield() }
        XCTAssertTrue(link.steps.contains(.readClock))
        let before = link.steps
        link.alarmStrapId = "replacement"
        alarm.heard(.clock(.notSet))
        link.alarmStrapId = "strap"
        alarm.heard(.clock(.time(ClockRef(device: start, wall: start), wasSet: false)))
        XCTAssertEqual(link.steps, before + [.readAlarm])
        alarm.linkLost()
    }

    /// The write is refused on the phone, or Bluetooth says that the strap did not get it. Neither counts as sent.
    func testACommandThatDidNotGetThroughIsTriedAgain() async throws {
        let suite = "goose.tests.wristAlarm.notOut"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defaults.removePersistentDomain(forName: suite)
        defer { defaults.removePersistentDomain(forName: suite) }
        let start = 1_781_712_000
        for failsLater in [false, true] {
            defaults.removePersistentDomain(forName: suite)
            let alarm = GooseWristAlarm(defaults: defaults, now: { Date(timeIntervalSince1970: TimeInterval(start)) },
                                        zone: { .gmt }, mayWrite: { true }, rememberedKind: { nil })
            alarm.strapChosen("strap")
            alarm.turn(on: true, for: alarm.strapInHand)
            let link = Link()
            link.isOut = failsLater
            alarm.linkSettled(link)
            for _ in 0..<20 { await Task.yield() }
            alarm.heard(.clock(.time(ClockRef(device: start, wall: start), wasSet: false)))
            alarm.heard(.held(.nothing))
            if failsLater { alarm.writeFailed() }
            XCTAssertTrue(link.steps.contains { if case .setAlarm = $0 { true } else { false } })
            XCTAssertNil(alarm.lastSent, "a command that did not get through counts as sent")
            XCTAssertTrue(alarm.isTriedAgain)
            alarm.linkLost()
        }
    }

    func testAStrapThatComesBackGetsOnlyAnAlarmThatIsStillOn() async throws {
        let suite = "goose.tests.wristAlarm"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defaults.removePersistentDomain(forName: suite)
        defer { defaults.removePersistentDomain(forName: suite) }
        func phone() -> GooseWristAlarm {
            GooseWristAlarm(defaults: defaults, now: { Date(timeIntervalSince1970: 1_781_712_000) }, zone: { .gmt },
                            mayWrite: { true }, rememberedKind: { nil })
        }
        func comesBack(_ alarm: GooseWristAlarm) async -> Link {
            let link = Link()
            alarm.linkSettled(link)
            for _ in 0..<20 { await Task.yield() }
            return link
        }

        let alarm = phone()
        let untouched = await comesBack(alarm)
        XCTAssertEqual(untouched.steps, [], "the switch was never turned on")
        alarm.linkLost()

        alarm.setWake(minute: 6 * 60 + 30, for: alarm.strapInHand)
        alarm.turn(on: true, for: alarm.strapInHand)
        XCTAssertEqual(alarm.state, .strapAway(holds: nil))

        // A new launch: the time and the switch are kept.
        let relaunched = phone()
        let wanted = try XCTUnwrap(relaunched.alarmSec)
        let link = await comesBack(relaunched)
        relaunched.heard(.clock(.time(ClockRef(device: 1_781_712_000, wall: 1_781_712_000), wasSet: false)))
        relaunched.heard(.held(.nothing))
        XCTAssertEqual(link.steps, [.readClock, .readAlarm, .setAlarm(sec: wanted), .readAlarm])
        XCTAssertEqual(relaunched.state, .working)
        relaunched.heard(.held(.alarm(sec: wanted)))
        XCTAssertEqual(relaunched.state, .set(sec: wanted))
        XCTAssertEqual(relaunched.lastSent?.reason, .reconnect)

        // Another strap comes. The alarm was not set for that one.
        relaunched.linkLost()
        let other = Link()
        other.alarmStrapId = "other"
        relaunched.linkSettled(other)
        for _ in 0..<20 { await Task.yield() }
        XCTAssertEqual(other.steps, [])
        XCTAssertTrue(relaunched.isOn && relaunched.isForAnotherStrap)
        XCTAssertEqual(relaunched.state, .forAnotherStrap)

        // The page says that it is for another strap, and that the wake time set again brings it here. The same time does.
        relaunched.setWake(minute: 6 * 60 + 30, for: relaunched.strapInHand)
        XCTAssertFalse(relaunched.isForAnotherStrap)
        XCTAssertEqual(other.steps, [.readClock])
        other.steps = []
        // The switch gives it to the strap that was chosen, linked or not.
        relaunched.strapChosen("third")
        relaunched.turn(on: true, for: relaunched.strapInHand)
        XCTAssertFalse(relaunched.isForAnotherStrap)
        relaunched.strapChosen("other")
        XCTAssertTrue(relaunched.isForAnotherStrap)
        XCTAssertEqual(other.steps, [])
        // The page still showed "third" when the user set the time. It does not move to the one that came meanwhile.
        relaunched.setWake(minute: 8 * 60, for: "third")
        XCTAssertTrue(relaunched.isForAnotherStrap)
    }

    /// Turned on before there was a strap, or by a build that kept none with it. Neither the last strap that was linked, nor the one that
    /// links, nor the one that is chosen is what the owner said.
    func testAnAlarmWithoutAStrapWaitsForTheOwnersWord() async throws {
        let suite = "goose.tests.wristAlarm.noStrap"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defaults.removePersistentDomain(forName: suite)
        defer { defaults.removePersistentDomain(forName: suite) }
        defaults.set(true, forKey: "goose.wristAlarm.on")
        defaults.set("strap", forKey: "goose.wristAlarm.lastStrap")
        let alarm = GooseWristAlarm(defaults: defaults, now: { Date(timeIntervalSince1970: 1_781_712_000) }, zone: { .gmt },
                                    mayWrite: { true }, rememberedKind: { nil })
        XCTAssertEqual(alarm.state, .forNoStrapYet)
        alarm.strapChosen("other")
        XCTAssertEqual(alarm.state, .forNoStrapYet)
        let link = Link()
        alarm.linkSettled(link)
        for _ in 0..<20 { await Task.yield() }
        alarm.lookAgain()
        XCTAssertEqual(link.steps, [])
        XCTAssertTrue(alarm.isOn && alarm.waitsForItsStrap)
        XCTAssertNil(defaults.string(forKey: "goose.wristAlarm.strap"), "nobody fills it in for the owner")

        alarm.setWake(minute: 7 * 60, for: "other")
        XCTAssertEqual(link.steps, [], "the page showed another strap than the one in hand")
        alarm.setWake(minute: 7 * 60, for: alarm.strapInHand)
        XCTAssertEqual(link.steps, [.readClock])
        XCTAssertFalse(alarm.waitsForItsStrap)
    }

    /// The yes is for a strap that is in the list of devices. Paired again, it is asked about again, and no other strap gets its alarm.
    func testAStrapThatWasForgottenIsAskedAboutAgain() async throws {
        let suite = "goose.tests.wristAlarm.forgotten"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defaults.removePersistentDomain(forName: suite)
        defer { defaults.removePersistentDomain(forName: suite) }
        func phone() -> GooseWristAlarm {
            GooseWristAlarm(defaults: defaults, now: { Date(timeIntervalSince1970: 1_781_712_000) }, zone: { .gmt },
                            mayWrite: { true }, rememberedKind: { .whoop5 })
        }
        // In hand when it is forgotten, and long after another one was.
        for isInHand in [true, false] {
            defaults.removePersistentDomain(forName: suite)
            let alarm = phone()
            alarm.strapChosen("strap")
            alarm.turn(on: true, for: "strap")
            XCTAssertEqual(alarm.state, .needsPermission)
            alarm.allow(for: "strap")
            XCTAssertTrue(alarm.isAllowed)
            if !isInHand { alarm.strapChosen("other") }
            alarm.strapForgotten("STRAP")
            XCTAssertEqual(alarm.strapInHand, isInHand ? "" : "other")
            XCTAssertTrue(alarm.isForAnotherStrap, "it stays the alarm of the strap that went")
            for one in [alarm, phone()] {
                one.strapChosen("strap")
                XCTAssertFalse(one.isAllowed)
                XCTAssertEqual(one.state, .needsPermission)
            }
        }
    }

    /// The strap would not take the right time. No alarm goes by the wrong one, and the page does not say that Goose tries again.
    func testAClockThatIsNotSetEndsTheTalk() async throws {
        let suite = "goose.tests.wristAlarm.clock"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defaults.removePersistentDomain(forName: suite)
        defer { defaults.removePersistentDomain(forName: suite) }
        let alarm = GooseWristAlarm(defaults: defaults, now: { Date(timeIntervalSince1970: 1_781_712_000) }, zone: { .gmt },
                                    mayWrite: { true }, rememberedKind: { nil })
        alarm.strapChosen("strap")
        alarm.turn(on: true, for: alarm.strapInHand)
        let link = Link()
        alarm.linkSettled(link)
        for _ in 0..<20 { await Task.yield() }
        alarm.heard(.clock(.notSet))
        XCTAssertEqual(link.steps, [.readClock])
        XCTAssertEqual(alarm.state, .notConfirmed(.clockNotSet))
        XCTAssertFalse(alarm.isTriedAgain)
    }

    /// Goose has an alarm on the strap, and another app puts its own there for the same minute. The strap says so at that moment.
    /// Turning Goose's off must not take the other one away.
    func testAnAlarmThatAnotherAppPutThereIsNotCleared() async throws {
        let suite = "goose.tests.wristAlarm.another"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defaults.removePersistentDomain(forName: suite)
        defer { defaults.removePersistentDomain(forName: suite) }
        let start = 1_781_712_000
        var now = start
        let alarm = GooseWristAlarm(defaults: defaults, now: { Date(timeIntervalSince1970: TimeInterval(now)) },
                                    zone: { .gmt }, mayWrite: { true }, rememberedKind: { nil })
        alarm.strapChosen("strap")
        alarm.turn(on: true, for: alarm.strapInHand)
        let link = Link()
        alarm.linkSettled(link)
        for _ in 0..<20 { await Task.yield() }
        alarm.heard(.clock(.time(ClockRef(device: start, wall: start), wasSet: false)))
        alarm.heard(.held(.nothing))
        let sec = try XCTUnwrap(alarm.alarmSec)
        alarm.heard(.held(.alarm(sec: sec)))
        XCTAssertEqual(alarm.state, .set(sec: sec))

        now += 3_600
        alarm.strapChangedAlarm(isSet: true)
        alarm.heard(.clock(.time(ClockRef(device: now, wall: now), wasSet: false)))
        alarm.heard(.held(.alarm(sec: sec)))
        alarm.turn(on: false, for: alarm.strapInHand)
        alarm.heard(.held(.alarm(sec: sec)))
        XCTAssertFalse(link.steps.contains(.clearAlarm))
    }
}
