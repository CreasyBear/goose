import Foundation
import StrandCore
import WhoopProtocol
import XCTest

final class StrapAlarmTests: XCTestCase {
    private let perth = TimeZone(identifier: "Australia/Perth")!
    private let chicago = TimeZone(identifier: "America/Chicago")!
    /// Wednesday 17 June 2026, 00:00 in Perth.
    private let midnight = 1_781_625_600
    private var evening: Int { midnight + 22 * 3_600 }
    private var sevenTomorrow: Int { midnight + 31 * 3_600 }

    // MARK: - A strap that keeps what it is told

    private struct Strap {
        var kind = DeviceFamily.whoop4
        var isReachable = true
        /// Strap less phone.
        var clockOffsetSec = 0
        var alarmSec: Int?
        var keepsAlarms = true
        var clears = true
        var saysWhatItHolds = true
        var answersClock = true
        var answersAlarm = true
        /// A 5/MG says whether it accepted a command; a WHOOP 4.0 does not.
        var accepts: Bool?
        var steps: [StrapAlarm.Step] = []
    }

    /// Carries the conversation through, as a phone does, and gives what the page would show.
    private func talk(_ alarm: inout StrapAlarm, _ strap: inout Strap, at nowSec: Int, firstPairedSec: Int? = nil,
                      clockSetSec: Int? = nil) -> StrapAlarm.State {
        let moment = StrapAlarm.Moment(nowSec: nowSec, zone: perth, strapKind: strap.kind, isReachable: strap.isReachable,
                                       firstPairedSec: firstPairedSec, clockSetSec: clockSetSec)
        strap.steps = []
        for _ in 0..<20 {
            let next = alarm.next(moment)
            if next.step == .wait { return next.state }
            strap.steps.append(next.step)
            alarm.wrote(next.step, atSec: nowSec)
            switch next.step {
            case .wait: break
            case .readClock:
                if strap.answersClock { alarm.heardClock(strapSec: nowSec + strap.clockOffsetSec, atSec: nowSec) }
                else { alarm.heardNothing() }
            case .setClock: strap.clockOffsetSec = 0
            case .readAlarm:
                let held = strap.alarmSec.map { StrapAlarm.Held.alarm(sec: $0) } ?? .nothing
                if strap.answersAlarm { alarm.heardAlarm(strap.saysWhatItHolds ? held : .unreadable, atSec: nowSec) }
                else { alarm.heardNothing() }
            case .setAlarm(let sec):
                if strap.keepsAlarms { strap.alarmSec = sec }
                if let accepts = strap.accepts { alarm.heardSetResult(isAccepted: accepts) }
            case .clearAlarm:
                if strap.clears { strap.alarmSec = nil }
                if strap.accepts == true { alarm.heardClearAccepted(atSec: nowSec) }
            }
        }
        XCTFail("the conversation did not end: \(strap.steps)")
        return .working
    }

    /// An alarm for 07:00 that the user has just turned on. `isAllowed`: they said yes for this strap, which cannot say what it
    /// holds.
    private func turnedOn(isAllowed: Bool = false) -> StrapAlarm {
        var alarm = StrapAlarm(wish: .init(isOn: false, wakeMinute: 7 * 60), slot: .init(strapId: "strap"))
        alarm.change(to: .init(isOn: true, wakeMinute: 7 * 60, strapId: "strap"))
        if isAllowed { alarm.allow() }
        return alarm
    }

    // MARK: - Which morning

    func testTheNextWakeTimeOnTheWallClock() {
        let seven = StrapAlarm.Wish(isOn: true, wakeMinute: 7 * 60)
        XCTAssertEqual(StrapAlarm.nextAlarm(after: midnight + 1_800, wish: seven, zone: perth), midnight + 7 * 3_600)
        XCTAssertEqual(StrapAlarm.nextAlarm(after: midnight + 7 * 3_600, wish: seven, zone: perth), sevenTomorrow)
        XCTAssertEqual(StrapAlarm.nextAlarm(after: evening, wish: seven, zone: perth), sevenTomorrow)
        // Only Saturdays, at a time of their own: 20 June, 09:00.
        let saturday = StrapAlarm.Wish(isOn: true, wakeMinute: 7 * 60, days: [7], minuteByDay: [7: 9 * 60])
        XCTAssertEqual(StrapAlarm.nextAlarm(after: evening, wish: saturday, zone: perth), midnight + (3 * 24 + 9) * 3_600)
    }

    func testTheWakeTimeHoldsAcrossAChangeOfClocks() {
        func next(_ afterSec: Int, _ minute: Int) -> Int {
            StrapAlarm.nextAlarm(after: afterSec, wish: .init(isOn: true, wakeMinute: minute), zone: chicago)
        }
        // The two nights Android's `StrapAlarmReconcileTest` holds: 08:00 is 23 hours on in March, 25 in November.
        XCTAssertEqual(next(1_772_892_000, 8 * 60), 1_772_974_800)
        XCTAssertEqual(next(1_793_451_600, 8 * 60), 1_793_541_600)
        // 02:30 on 8 March does not exist: 03:30.
        XCTAssertEqual(next(1_772_892_000, 2 * 60 + 30), 1_772_958_600)
        // 01:30 on 1 November comes twice: the first one, and then the next day's, not the second.
        XCTAssertEqual(next(1_793_451_600, 90), 1_793_514_600)
        XCTAssertEqual(next(1_793_514_600, 90), 1_793_604_600)
    }

    // MARK: - On and off

    func testATapSetsTheAlarmAndOnlyTheStrapsAnswerConfirmsIt() {
        var strap = Strap(), alarm = turnedOn()
        XCTAssertEqual(talk(&alarm, &strap, at: evening), .set(sec: sevenTomorrow))
        XCTAssertEqual(strap.steps, [.readClock, .readAlarm, .setAlarm(sec: sevenTomorrow), .readAlarm])

        alarm.change(to: .init(isOn: false, wakeMinute: 7 * 60))
        XCTAssertEqual(talk(&alarm, &strap, at: evening + 60), .off)
        XCTAssertEqual(strap.steps, [.readAlarm, .clearAlarm, .readAlarm])

        strap.keepsAlarms = false
        alarm.change(to: .init(isOn: true, wakeMinute: 7 * 60, strapId: "strap"))
        XCTAssertEqual(talk(&alarm, &strap, at: evening + 120), .notConfirmed(.strapHoldsNothing))
        XCTAssertEqual(strap.steps, [.readClock, .readAlarm, .setAlarm(sec: sevenTomorrow), .readAlarm, .readAlarm])
    }

    func testAStrapThatWasAwayIsToldWhenItComesBackAndNotTwice() {
        var strap = Strap(isReachable: false), alarm = turnedOn()
        XCTAssertEqual(talk(&alarm, &strap, at: evening), .strapAway(holds: nil))
        XCTAssertEqual(strap.steps, [])

        strap.isReachable = true
        alarm.begin(.reconnect)
        XCTAssertEqual(talk(&alarm, &strap, at: evening + 600), .set(sec: sevenTomorrow))
        XCTAssertEqual(alarm.slot.sent?.reason, .reconnect)
        alarm.begin(.reconnect)
        XCTAssertEqual(talk(&alarm, &strap, at: evening + 900), .set(sec: sevenTomorrow))
        XCTAssertEqual(strap.steps, [.readClock, .readAlarm], "it holds the alarm, so nothing is written")

        strap.isReachable = false
        alarm.linkLost()
        XCTAssertEqual(talk(&alarm, &strap, at: evening + 1_000), .strapAway(holds: sevenTomorrow))
        alarm.change(to: .init(isOn: false, wakeMinute: 7 * 60))
        XCTAssertEqual(talk(&alarm, &strap, at: evening + 1_200), .maybeStillOnStrap(sec: sevenTomorrow))
        strap.isReachable = true
        alarm.begin(.reconnect)
        XCTAssertEqual(talk(&alarm, &strap, at: evening + 1_500), .off)
        XCTAssertNil(strap.alarmSec)
        alarm.begin(.reconnect)
        XCTAssertEqual(talk(&alarm, &strap, at: evening + 1_800), .off)
        XCTAssertEqual(strap.steps, [], "the switch is off, so a strap that comes back is left alone")
    }

    // MARK: - The strap's clock

    func testTheClockComesBeforeTheAlarm() {
        let threeHours = 3 * 3_600
        func sets(_ differenceSec: Int) -> [StrapAlarm.Step] {
            [.readClock, .setClock(differenceSec: differenceSec), .readClock, .readAlarm, .setAlarm(sec: sevenTomorrow), .readAlarm]
        }
        for (offsetSec, pairedSec, expected) in [
            (-1, nil, [.readClock, .readAlarm, .setAlarm(sec: sevenTomorrow), .readAlarm]),
            (-40, nil, sets(40)),
            (-40 * 60, nil, sets(40 * 60)),
            (-(evening - 90_000), nil, sets(evening - 90_000)),        // 2 January 1970
            (-threeHours, evening - 3_600, sets(threeHours)),          // before it was first paired
        ] as [(Int, Int?, [StrapAlarm.Step])] {
            var strap = Strap(clockOffsetSec: offsetSec), alarm = turnedOn()
            XCTAssertEqual(talk(&alarm, &strap, at: evening, firstPairedSec: pairedSec), .set(sec: sevenTomorrow))
            XCTAssertEqual(strap.steps, expected, "\(offsetSec) s")
        }

        var strap = Strap(clockOffsetSec: -threeHours), alarm = turnedOn()
        let question = StrapAlarm.State.clockQuestion(strapSec: evening - threeHours, phoneSec: evening)
        XCTAssertEqual(talk(&alarm, &strap, at: evening, firstPairedSec: 1), question)
        XCTAssertEqual(strap.steps, [.readClock], "nothing is set and no alarm is sent until the user answers")
        alarm.allowClockChange()
        XCTAssertEqual(talk(&alarm, &strap, at: evening + 30, firstPairedSec: 1), .set(sec: sevenTomorrow))
        XCTAssertEqual(alarm.slot.clockSet?.differenceSec, threeHours)

        strap.answersClock = false
        alarm.change(to: .init(isOn: true, wakeMinute: 8 * 60, strapId: "strap"))
        XCTAssertEqual(talk(&alarm, &strap, at: evening + 60), .notConfirmed(.clockNotRead))
        XCTAssertEqual(strap.alarmSec, sevenTomorrow, "no alarm goes to a strap whose clock is not known")
    }

    // MARK: - Another app's alarm

    func testAnotherAppsAlarmIsNeitherReplacedNorCleared() {
        let theirs = evening + 5 * 3_600
        var strap = Strap(alarmSec: theirs), alarm = turnedOn()
        XCTAssertEqual(talk(&alarm, &strap, at: evening), .notConfirmed(.anotherAlarm(sec: theirs)))
        XCTAssertEqual(strap.steps, [.readClock, .readAlarm])
        alarm.change(to: .init(isOn: false, wakeMinute: 7 * 60))
        XCTAssertEqual(talk(&alarm, &strap, at: evening + 60), .off)
        XCTAssertEqual(strap.alarmSec, theirs)

        // Goose's was there first, and the other app put its own in its place.
        strap.alarmSec = nil
        alarm.change(to: .init(isOn: true, wakeMinute: 7 * 60, strapId: "strap"))
        XCTAssertEqual(talk(&alarm, &strap, at: evening + 120), .set(sec: sevenTomorrow))
        strap.alarmSec = theirs
        alarm.begin(.reconnect)
        XCTAssertEqual(talk(&alarm, &strap, at: evening + 600), .notConfirmed(.anotherAlarm(sec: theirs)))
        var off = alarm
        off.change(to: .init(isOn: false, wakeMinute: 7 * 60))
        XCTAssertEqual(talk(&off, &strap, at: evening + 660), .off)
        XCTAssertEqual(strap.alarmSec, theirs)
        // It has rung. The place is free.
        alarm.begin(.reconnect)
        XCTAssertEqual(talk(&alarm, &strap, at: theirs + StrapAlarm.graceSec), .set(sec: sevenTomorrow))
    }

    /// The strap says a time and not whose alarm it is. What Goose sent before counts only until the strap has said that it is gone.
    func testAnAlarmForTheSameTimeIsNotGoosesOnceItsOwnIsGone() {
        var strap = Strap(alarmSec: sevenTomorrow), alarm = turnedOn()
        XCTAssertEqual(talk(&alarm, &strap, at: evening), .notConfirmed(.anotherAlarm(sec: sevenTomorrow)), "Goose sent none yet")
        strap.alarmSec = nil
        alarm.begin(.tap)
        XCTAssertEqual(talk(&alarm, &strap, at: evening + 60), .set(sec: sevenTomorrow))
        alarm.change(to: .init(isOn: false, wakeMinute: 7 * 60))
        XCTAssertEqual(talk(&alarm, &strap, at: evening + 120), .off)
        XCTAssertNil(strap.alarmSec)

        strap.alarmSec = sevenTomorrow
        alarm.change(to: .init(isOn: true, wakeMinute: 8 * 60, strapId: "strap"))
        XCTAssertEqual(talk(&alarm, &strap, at: evening + 180), .notConfirmed(.anotherAlarm(sec: sevenTomorrow)))
        alarm.change(to: .init(isOn: false, wakeMinute: 8 * 60))
        XCTAssertEqual(talk(&alarm, &strap, at: evening + 240), .off)
        XCTAssertEqual(strap.alarmSec, sevenTomorrow)
    }

    /// Goose's alarm was there, and the strap says live that somebody set one, or cleared it.
    func testTheStrapsLiveWordThatSomebodyElseChangedItsAlarmCounts() {
        let gone = StrapAlarm.State.notConfirmed(.strapHoldsNothing)
        for isSet in [true, false] {
            var strap = Strap(), alarm = turnedOn()
            XCTAssertEqual(talk(&alarm, &strap, at: evening), .set(sec: sevenTomorrow))
            strap.alarmSec = isSet ? sevenTomorrow : nil
            alarm.heardOfAChange(isSet: isSet, atSec: evening + 600)
            XCTAssertEqual(talk(&alarm, &strap, at: evening + 600), isSet ? .notConfirmed(.anotherAlarm(sec: sevenTomorrow)) : gone)
            alarm.change(to: .init(isOn: false, wakeMinute: 7 * 60))
            XCTAssertEqual(talk(&alarm, &strap, at: evening + 660), .off)
            XCTAssertFalse(strap.steps.contains(.clearAlarm))

            // A 5.0 or MG cannot say what it holds now. It took Goose's alarm, and that is no longer the last word.
            var five = Strap(kind: .whoop5, saysWhatItHolds: false, accepts: true), other = turnedOn(isAllowed: true)
            XCTAssertEqual(talk(&other, &five, at: evening), .notConfirmed(.acceptedWithoutTime))
            other.heardOfAChange(isSet: isSet, atSec: evening + 600)
            XCTAssertEqual(talk(&other, &five, at: evening + 600), gone)
            other.begin(.reconnect)
            XCTAssertEqual(talk(&other, &five, at: evening + 900), gone)
            XCTAssertFalse(five.steps.contains(.setAlarm(sec: sevenTomorrow)), "only a tap or a new morning puts it there again")
            other.begin(.tap)
            XCTAssertEqual(talk(&other, &five, at: evening + 960), .notConfirmed(.acceptedWithoutTime))
            XCTAssertTrue(five.steps.contains(.setAlarm(sec: sevenTomorrow)))
        }
    }

    /// Goose has asked the strap what it holds, and before the answer comes the strap says that somebody set an alarm.
    func testAChangeInTheMiddleOfAConversationCountsToo() {
        for isOn in [true, false] {
            var strap = Strap(), alarm = turnedOn()
            XCTAssertEqual(talk(&alarm, &strap, at: evening), .set(sec: sevenTomorrow))
            let later = evening + 600
            alarm.change(to: .init(isOn: isOn, wakeMinute: (isOn ? 8 : 7) * 60, strapId: "strap"))
            let moment = StrapAlarm.Moment(nowSec: later, zone: perth, strapKind: .whoop4, isReachable: true, firstPairedSec: nil)
            if isOn {
                alarm.wrote(alarm.next(moment).step, atSec: later)
                alarm.heardClock(strapSec: later, atSec: later)
            }
            XCTAssertEqual(alarm.next(moment).step, .readAlarm)
            alarm.wrote(.readAlarm, atSec: later)
            alarm.heardOfAChange(isSet: true, atSec: later)     // for seven, as Goose's was
            XCTAssertEqual(talk(&alarm, &strap, at: later), isOn ? .notConfirmed(.anotherAlarm(sec: sevenTomorrow)) : .off)
            XCTAssertEqual(strap.alarmSec, sevenTomorrow)
            XCTAssertFalse(strap.steps.contains(.clearAlarm))
        }
    }

    /// The strap said no to Goose's alarm. What it holds is not Goose's, also with a yes for the strap.
    func testAnAlarmThatWasRefusedIsNoReasonToClear() {
        let theirs = evening + 5 * 3_600
        var strap = Strap(kind: .whoop5, alarmSec: theirs, keepsAlarms: false, saysWhatItHolds: false, accepts: false)
        var alarm = turnedOn(isAllowed: true)
        XCTAssertEqual(talk(&alarm, &strap, at: evening), .notConfirmed(.refused))
        XCTAssertNil(alarm.mayRing(at: evening))
        alarm.change(to: .init(isOn: false, wakeMinute: 7 * 60))
        XCTAssertEqual(talk(&alarm, &strap, at: evening + 30), .off)
        XCTAssertEqual(strap.steps, [])
        XCTAssertEqual(strap.alarmSec, theirs)
    }

    /// The strap was empty when it was asked, and another app fills the place with an alarm for a time that Goose had once.
    func testAnEmptyPlaceEndsWhatGooseSentBeforeAlsoInWhatAnOlderBuildKept() throws {
        let kept = #"{"strapId":"strap","sent":{"alarmSec":\#(sevenTomorrow),"atSec":\#(evening),"reason":"tap"},"answer":{"nothing":{}}}"#
        let slot = try JSONDecoder().decode(StrapAlarm.Slot.self, from: Data(kept.utf8))
        var strap = Strap(alarmSec: sevenTomorrow), alarm = StrapAlarm(wish: .init(isOn: true, wakeMinute: 8 * 60, strapId: "strap"), slot: slot)
        alarm.begin(.reconnect)
        XCTAssertEqual(talk(&alarm, &strap, at: evening + 600), .notConfirmed(.anotherAlarm(sec: sevenTomorrow)))
        XCTAssertEqual(strap.alarmSec, sevenTomorrow)

        // Goose's seven went, and its eight did not get there. A seven that comes now is none of Goose's.
        strap = Strap()
        alarm = turnedOn()
        XCTAssertEqual(talk(&alarm, &strap, at: evening), .set(sec: sevenTomorrow))
        strap.alarmSec = nil
        strap.keepsAlarms = false
        alarm.change(to: .init(isOn: true, wakeMinute: 8 * 60, strapId: "strap"))
        XCTAssertEqual(talk(&alarm, &strap, at: evening + 60), .notConfirmed(.strapHoldsNothing))
        strap.alarmSec = sevenTomorrow
        alarm.change(to: .init(isOn: false, wakeMinute: 8 * 60))
        XCTAssertEqual(talk(&alarm, &strap, at: evening + 120), .off)
        XCTAssertEqual(strap.alarmSec, sevenTomorrow)
    }

    /// The question is on the page. Opening another page, or the strap going out of reach, does not take it away.
    func testTheQuestionOfA40StandsUntilItIsAnswered() {
        for isOn in [true, false] {
            var strap = Strap(saysWhatItHolds: false)
            var alarm = StrapAlarm(wish: .init(isOn: true, wakeMinute: 7 * 60, strapId: "strap"),
                                   slot: .init(strapId: "strap", sentBefore: sevenTomorrow, atSec: evening - 60))
            alarm.change(to: .init(isOn: isOn, wakeMinute: 7 * 60, strapId: "strap"))
            let question: StrapAlarm.State = isOn ? .needsPermission : .clearQuestion(sec: sevenTomorrow)
            XCTAssertEqual(talk(&alarm, &strap, at: evening), question)
            XCTAssertEqual(look(&alarm, &strap, at: evening + 60), question)
            XCTAssertEqual(strap.steps, [], "nothing is asked again")
            strap.isReachable = false
            alarm.linkLost()
            XCTAssertEqual(talk(&alarm, &strap, at: evening + 120), question)
            // The strap comes back and can be read. Then there is nothing to ask.
            strap = Strap(alarmSec: sevenTomorrow)
            alarm.begin(.reconnect)
            XCTAssertEqual(talk(&alarm, &strap, at: evening + 180), isOn ? .set(sec: sevenTomorrow) : .off)
        }
    }

    /// The user set it for the strap in the other hand.
    func testAnAlarmGoesOnlyToTheStrapItWasSetFor() {
        var strap = Strap(), alarm = turnedOn()
        XCTAssertEqual(talk(&alarm, &strap, at: evening), .set(sec: sevenTomorrow))
        alarm.change(to: .init(isOn: true, wakeMinute: 7 * 60, strapId: "other"))
        XCTAssertEqual(talk(&alarm, &strap, at: evening + 60), .forAnotherStrap)
        XCTAssertNil(strap.alarmSec, "Goose's own does not stay behind")
        alarm.begin(.reconnect)
        XCTAssertEqual(talk(&alarm, &strap, at: evening + 120), .forAnotherStrap)
        XCTAssertEqual(look(&alarm, &strap, at: evening + 180), .forAnotherStrap)
        XCTAssertEqual(strap.steps, [])
        alarm.change(to: .init(isOn: true, wakeMinute: 7 * 60, strapId: "strap"))
        XCTAssertEqual(talk(&alarm, &strap, at: evening + 240), .set(sec: sevenTomorrow))
    }

    /// Version 0.2 wrote down no strap with an alarm. The first strap that links after the update is no answer to which one it is for, not
    /// even the one that holds an alarm of Goose's.
    func testAnAlarmWithoutAStrapIsSentToNoneUntilTheUserSaysWhichOneItIsFor() {
        for (kind, sentBefore) in [(DeviceFamily.whoop4, false), (.whoop4, true), (.whoop5, false), (.whoop5, true)] {
            var strap = Strap(kind: kind, alarmSec: sentBefore ? sevenTomorrow : nil, saysWhatItHolds: kind == .whoop4,
                              accepts: kind == .whoop5 ? true : nil)
            let held = strap.alarmSec
            var alarm = StrapAlarm(wish: .init(isOn: true, wakeMinute: 7 * 60),
                                   slot: sentBefore ? .init(strapId: "strap", sentBefore: sevenTomorrow, atSec: evening - 60) : .init(strapId: "strap"))
            for reason in [StrapAlarm.Reason.reconnect, .again, .nextMorning] {
                alarm.begin(reason)
                XCTAssertEqual(talk(&alarm, &strap, at: evening), .forNoStrapYet)
                XCTAssertEqual(strap.steps, [], "nothing is asked, set or cleared")
            }
            XCTAssertEqual(look(&alarm, &strap, at: evening + 60, clockSetSec: evening + 30), .forNoStrapYet)
            XCTAssertEqual(strap.steps, [])
            // An hour after the wake time, when the next morning would be due.
            XCTAssertEqual(look(&alarm, &strap, at: sevenTomorrow + 3_600), .forNoStrapYet)
            XCTAssertEqual(strap.steps, [])
            XCTAssertEqual(strap.alarmSec, held)
            XCTAssertEqual(alarm.mayRing(at: evening + 60), held, "the page still names the one that can ring")

            // The user says that it is for this strap.
            alarm.change(to: .init(isOn: true, wakeMinute: 7 * 60, strapId: "strap"))
            let said = talk(&alarm, &strap, at: evening + 120)
            if kind == .whoop4 {
                XCTAssertEqual(said, .set(sec: sevenTomorrow))
            } else {
                XCTAssertEqual(said, .needsPermission, "a 5.0 or MG is asked about first, as before")
                XCTAssertEqual(strap.steps, [])
            }
        }
    }

    func testEachAlarmGoesToItsOwnStrap() {
        func alarm(_ hour: Int, _ strapId: String?) -> StrapAlarm.Alarm { .init(wake: .init(minute: hour * 60), strapId: strapId) }
        func wish(_ alarms: [StrapAlarm.Alarm], on here: String) -> StrapAlarm.Wish { .init(alarms: alarms, on: here) }

        // One strap has two, and its place goes to the earliest.
        XCTAssertEqual(wish([alarm(8, "a"), alarm(6, "a"), alarm(5, "b"), alarm(4, nil)], on: "a"),
                       .init(wakes: [.init(minute: 8 * 60), .init(minute: 6 * 60)], strapId: "a"))
        // This strap has none. One that waits is said before one that is for another strap.
        XCTAssertEqual(wish([alarm(5, "b"), alarm(4, nil)], on: "a"), .init(wakes: [.init(minute: 4 * 60)]))
        XCTAssertEqual(wish([alarm(5, "b"), alarm(6, "c")], on: "a"), .init(wakes: [.init(minute: 5 * 60)], strapId: "b"))
        XCTAssertFalse(wish([], on: "a").isOn)
    }

    func testAnAlarmThatSomebodyTookAwayComesBackOnlyWhenItIsAskedFor() {
        var strap = Strap(), alarm = turnedOn()
        XCTAssertEqual(talk(&alarm, &strap, at: evening), .set(sec: sevenTomorrow))
        strap.alarmSec = nil
        alarm.begin(.reconnect)
        XCTAssertEqual(talk(&alarm, &strap, at: evening + 600), .notConfirmed(.strapHoldsNothing))
        XCTAssertEqual(strap.steps, [.readClock, .readAlarm])
        alarm.begin(.tap)
        XCTAssertEqual(talk(&alarm, &strap, at: evening + 660), .set(sec: sevenTomorrow))

        // The strap ran empty. Nobody took anything away: the alarm went with the time.
        strap.alarmSec = nil
        strap.clockOffsetSec = -(evening - 90_000)
        alarm.begin(.reconnect)
        XCTAssertEqual(talk(&alarm, &strap, at: evening + 1_200), .set(sec: sevenTomorrow))
    }

    /// The iPhone sets the clock by a rule of its own, and says so when it cannot.
    func testAClockThatThePhoneCannotSetEndsTheQuestionForThisLink() {
        let moment = StrapAlarm.Moment(nowSec: evening, zone: perth, strapKind: .whoop4, isReachable: true, firstPairedSec: nil)
        var strap = Strap(), alarm = turnedOn()
        alarm.heardClockNotSet()
        XCTAssertEqual(alarm.next(moment).step, .readClock, "nobody waits for it yet")
        alarm.wrote(.readClock, atSec: evening)
        alarm.heardClockNotSet()
        let stuck = alarm.next(moment)
        XCTAssertEqual(stuck.step, .wait)
        XCTAssertEqual(stuck.state, .notConfirmed(.clockNotSet))
        XCTAssertFalse(stuck.isTriedAgain)
        alarm.begin(.reconnect)
        XCTAssertEqual(talk(&alarm, &strap, at: evening + 7_260), .set(sec: sevenTomorrow))
    }

    /// Another app took it away, and the strap said so before its clock was set. The clock is no reason to put it there again.
    func testAnAlarmThatWasTakenAwayStaysAwayWhenTheClockIsSetAfterwards() {
        var strap = Strap(), alarm = turnedOn()
        XCTAssertEqual(talk(&alarm, &strap, at: evening), .set(sec: sevenTomorrow))
        strap.alarmSec = nil
        alarm.begin(.reconnect)
        XCTAssertEqual(talk(&alarm, &strap, at: evening + 600), .notConfirmed(.strapHoldsNothing))
        XCTAssertEqual(look(&alarm, &strap, at: evening + 900, clockSetSec: evening + 800), .notConfirmed(.strapHoldsNothing))
        alarm.begin(.reconnect)
        XCTAssertEqual(talk(&alarm, &strap, at: evening + 1_200, clockSetSec: evening + 800), .notConfirmed(.strapHoldsNothing))
        XCTAssertNil(strap.alarmSec)
        alarm.begin(.tap)
        XCTAssertEqual(talk(&alarm, &strap, at: evening + 1_260, clockSetSec: evening + 800), .set(sec: sevenTomorrow))
    }

    /// The strap missed the change from seven to eight, so what it holds is still Goose's, and Goose may take it away.
    func testAnEarlierAlarmOfGoosesIsKnownAgain() {
        var strap = Strap(), alarm = turnedOn()
        XCTAssertEqual(talk(&alarm, &strap, at: evening), .set(sec: sevenTomorrow))
        strap.keepsAlarms = false
        alarm.change(to: .init(isOn: true, wakeMinute: 8 * 60, strapId: "strap"))
        XCTAssertEqual(talk(&alarm, &strap, at: evening + 60), .notConfirmed(.strapHolds(sec: sevenTomorrow)))
        alarm.change(to: .init(isOn: false, wakeMinute: 8 * 60))
        XCTAssertEqual(talk(&alarm, &strap, at: evening + 120), .off)
        XCTAssertNil(strap.alarmSec)
    }

    func testWhatAnOlderBuildKeptOfAStrapIsStillRead() throws {
        let kept = #"{"strapId":"strap","sent":{"alarmSec":\#(sevenTomorrow),"atSec":\#(evening),"reason":"tap"}}"#
        let slot = try JSONDecoder().decode(StrapAlarm.Slot.self, from: Data(kept.utf8))
        var strap = Strap(alarmSec: sevenTomorrow), alarm = StrapAlarm(wish: .init(isOn: false, wakeMinute: 7 * 60), slot: slot)
        alarm.begin(.reconnect)
        XCTAssertEqual(talk(&alarm, &strap, at: evening + 600), .off)
        XCTAssertNil(strap.alarmSec, "it was Goose's, and the switch is off")
    }

    // MARK: - A WHOOP 5/MG

    func testA5MGNeedsTheUsersYesAndThenItIsSetAndCleared() {
        var strap = Strap(kind: .whoop5, accepts: true), alarm = turnedOn()
        XCTAssertEqual(talk(&alarm, &strap, at: evening), .needsPermission)
        XCTAssertEqual(strap.steps, [])

        strap.saysWhatItHolds = false
        alarm.allow()
        XCTAssertEqual(talk(&alarm, &strap, at: evening), .notConfirmed(.acceptedWithoutTime))
        alarm.begin(.reconnect)
        XCTAssertEqual(talk(&alarm, &strap, at: evening + 600), .notConfirmed(.acceptedWithoutTime))
        XCTAssertFalse(strap.steps.contains(.setAlarm(sec: sevenTomorrow)), "it took this one, and once is enough")

        alarm.change(to: .init(isOn: false, wakeMinute: 7 * 60))
        XCTAssertEqual(talk(&alarm, &strap, at: evening + 900), .off)
        XCTAssertEqual(strap.steps, [.clearAlarm])
    }

    /// An older build sent an alarm and asked nobody. Another app can have put its own in that place since.
    func testAClearNeedsTheYesTooWhereTheStrapCannotSayWhatItHolds() throws {
        let theirs = evening + 5 * 3_600
        func older() -> StrapAlarm {
            var alarm = StrapAlarm(wish: .init(isOn: false, wakeMinute: 7 * 60),
                                   slot: .init(strapId: "strap", sentBefore: sevenTomorrow, atSec: evening - 60))
            alarm.begin(.reconnect)
            return alarm
        }
        let question = StrapAlarm.State.clearQuestion(sec: sevenTomorrow)
        var strap = Strap(kind: .whoop5, isReachable: false, alarmSec: theirs, accepts: true), alarm = older()
        XCTAssertEqual(talk(&alarm, &strap, at: evening), question)
        strap.isReachable = true
        alarm.begin(.reconnect)
        XCTAssertEqual(talk(&alarm, &strap, at: evening + 60), question)
        XCTAssertEqual(look(&alarm, &strap, at: evening + 120), question, "it stays until it is answered")
        XCTAssertEqual(strap.steps, [])

        // No: nothing is sent, also not at the next launch, and the page goes on saying that the strap may hold one.
        var left = alarm
        left.leave(atSec: evening + 180)
        XCTAssertEqual(talk(&left, &strap, at: evening + 180), .leftOnStrap(sec: sevenTomorrow))
        left = StrapAlarm(wish: left.wish, slot: try JSONDecoder().decode(StrapAlarm.Slot.self, from: JSONEncoder().encode(left.slot)))
        left.begin(.reconnect)
        XCTAssertEqual(talk(&left, &strap, at: evening + 600), .leftOnStrap(sec: sevenTomorrow))
        XCTAssertEqual(left.mayRing(at: evening + 600), sevenTomorrow)
        XCTAssertEqual(strap.steps, [])
        XCTAssertEqual(strap.alarmSec, theirs)
        XCTAssertEqual(talk(&left, &strap, at: sevenTomorrow + StrapAlarm.graceSec), .off)
        // A no is no yes to an alarm of Goose's.
        var on = left
        on.change(to: .init(isOn: true, wakeMinute: 7 * 60, strapId: "strap"))
        XCTAssertEqual(talk(&on, &strap, at: evening + 660), .needsPermission)
        // The page still offers the question, and a yes is a yes.
        var later = strap
        left.allow()
        XCTAssertEqual(talk(&left, &later, at: evening + 660), .off)
        XCTAssertEqual(later.steps, [.clearAlarm])

        alarm.allow()
        XCTAssertEqual(talk(&alarm, &strap, at: evening + 180), .off)
        XCTAssertEqual(strap.steps, [.clearAlarm])
        XCTAssertNil(strap.alarmSec)
        alarm.leave(atSec: evening + 240)
        XCTAssertEqual(talk(&alarm, &strap, at: evening + 240), .off, "nobody asked")
    }

    /// The same for a 4.0 while it does not say what it holds.
    func testA40ThatDoesNotSayWhatItHoldsIsClearedNoMoreBlindly() {
        let theirs = evening + 5 * 3_600
        func switchedOff() -> StrapAlarm {
            StrapAlarm(wish: .init(isOn: true, wakeMinute: 7 * 60, strapId: "strap"), slot: .init(strapId: "strap", sentBefore: sevenTomorrow, atSec: evening - 60))
        }
        var strap = Strap(alarmSec: theirs, answersAlarm: false), alarm = switchedOff()
        alarm.change(to: .init(isOn: false, wakeMinute: 7 * 60))
        XCTAssertEqual(talk(&alarm, &strap, at: evening), .maybeStillOnStrap(sec: sevenTomorrow))
        XCTAssertEqual(strap.steps, [.readAlarm, .readAlarm])
        strap.answersAlarm = true
        XCTAssertEqual(look(&alarm, &strap, at: evening + 60), .off)
        XCTAssertEqual(strap.steps, [.readAlarm], "another app's, so it stays")

        strap.saysWhatItHolds = false
        alarm = switchedOff()
        alarm.change(to: .init(isOn: false, wakeMinute: 7 * 60))
        XCTAssertEqual(talk(&alarm, &strap, at: evening), .clearQuestion(sec: sevenTomorrow))
        XCTAssertEqual(strap.steps, [.readAlarm])
        XCTAssertEqual(strap.alarmSec, theirs)
        alarm.allow()
        _ = talk(&alarm, &strap, at: evening + 60)
        XCTAssertNil(strap.alarmSec)
    }

    func testTheYesIsForOneStrapAndIsKept() throws {
        var strap = Strap(kind: .whoop5, saysWhatItHolds: false, accepts: true), alarm = turnedOn(isAllowed: true)
        XCTAssertEqual(talk(&alarm, &strap, at: evening), .notConfirmed(.acceptedWithoutTime))
        // The next launch, and another time.
        let slot = try JSONDecoder().decode(StrapAlarm.Slot.self, from: JSONEncoder().encode(alarm.slot))
        alarm = StrapAlarm(wish: alarm.wish, slot: slot)
        alarm.change(to: .init(isOn: true, wakeMinute: 8 * 60, strapId: "strap"))
        XCTAssertEqual(talk(&alarm, &strap, at: evening + 60), .notConfirmed(.acceptedWithoutTime))
        XCTAssertEqual(strap.alarmSec, sevenTomorrow + 3_600)
        var other = StrapAlarm(wish: .init(isOn: true, wakeMinute: 8 * 60, strapId: "other"), slot: .init(strapId: "other"))
        other.begin(.reconnect)
        XCTAssertEqual(talk(&other, &strap, at: evening + 120), .needsPermission)
    }

    /// A 4.0 can say what it holds. While it does not, nothing is sent blindly: silence is asked about again, and an answer that
    /// nobody can read is the user's to decide about.
    func testA40ThatDoesNotSayWhatItHoldsIsSentNothingBlindly() {
        var strap = Strap(alarmSec: evening + 3_600, answersAlarm: false), alarm = turnedOn()
        XCTAssertEqual(talk(&alarm, &strap, at: evening), .notConfirmed(.noAnswer))
        XCTAssertEqual(strap.steps, [.readClock, .readAlarm, .readAlarm])
        strap.answersAlarm = true
        XCTAssertEqual(look(&alarm, &strap, at: evening + 60), .notConfirmed(.anotherAlarm(sec: evening + 3_600)))

        strap = Strap(saysWhatItHolds: false)
        alarm = turnedOn()
        XCTAssertEqual(talk(&alarm, &strap, at: evening), .needsPermission)
        XCTAssertEqual(talk(&alarm, &strap, at: evening + 1), .needsPermission, "the question stays until it is answered")
        XCTAssertNil(strap.alarmSec)
        alarm.allow()
        _ = talk(&alarm, &strap, at: evening + 60)
        XCTAssertEqual(strap.alarmSec, sevenTomorrow)
    }

    /// The command left the phone, and the link broke. Nobody would know in the morning.
    func testAnAlarmThatA5MGNeverAnsweredGoesOutAgain() {
        var strap = Strap(kind: .whoop5, keepsAlarms: false, saysWhatItHolds: false), alarm = turnedOn(isAllowed: true)
        XCTAssertEqual(talk(&alarm, &strap, at: evening), .notConfirmed(.answerNotReadable))
        strap.keepsAlarms = true
        alarm.begin(.reconnect)
        _ = talk(&alarm, &strap, at: evening + 600)
        XCTAssertEqual(strap.alarmSec, sevenTomorrow)
        alarm.heardOfAChange(isSet: true, atSec: evening + 605)
        alarm.begin(.reconnect)
        XCTAssertEqual(talk(&alarm, &strap, at: evening + 900), .notConfirmed(.acceptedWithoutTime))
        XCTAssertFalse(strap.steps.contains(.setAlarm(sec: sevenTomorrow)))
    }

    // MARK: - What did not get through, and what nobody tapped for

    /// As `talk`, for a phone that looks whether something is due.
    private func look(_ alarm: inout StrapAlarm, _ strap: inout Strap, at nowSec: Int, clockSetSec: Int? = nil) -> StrapAlarm.State {
        alarm.look(.init(nowSec: nowSec, zone: perth, strapKind: strap.kind, isReachable: strap.isReachable,
                         firstPairedSec: nil, clockSetSec: clockSetSec))
        return talk(&alarm, &strap, at: nowSec, clockSetSec: clockSetSec)
    }

    func testWhatIsOwedIsTriedAgainOnTheSameLinkAndLessOften() {
        var strap = Strap(kind: .whoop5, saysWhatItHolds: false, accepts: false), alarm = turnedOn(isAllowed: true)
        XCTAssertEqual(talk(&alarm, &strap, at: evening), .notConfirmed(.refused))
        XCTAssertEqual(look(&alarm, &strap, at: evening + 59), .notConfirmed(.refused))
        XCTAssertEqual(strap.steps, [])
        XCTAssertEqual(look(&alarm, &strap, at: evening + 60), .notConfirmed(.refused))
        XCTAssertTrue(strap.steps.contains(.setAlarm(sec: sevenTomorrow)))
        XCTAssertEqual(look(&alarm, &strap, at: evening + 179), .notConfirmed(.refused))
        XCTAssertEqual(strap.steps, [], "twice as long the second time")
        strap.accepts = true
        XCTAssertEqual(look(&alarm, &strap, at: evening + 180), .notConfirmed(.acceptedWithoutTime))

        // A clear as well, without a new link.
        var four = Strap(clears: false), other = turnedOn()
        XCTAssertEqual(talk(&other, &four, at: evening), .set(sec: sevenTomorrow))
        other.change(to: .init(isOn: false, wakeMinute: 7 * 60))
        XCTAssertEqual(talk(&other, &four, at: evening + 60), .maybeStillOnStrap(sec: sevenTomorrow))
        four.clears = true
        XCTAssertEqual(look(&other, &four, at: evening + 120), .off)
        XCTAssertNil(four.alarmSec)
    }

    func testAnotherMorningAndAnotherZoneNeedNoTap() {
        var strap = Strap(), alarm = turnedOn()
        XCTAssertEqual(talk(&alarm, &strap, at: evening), .set(sec: sevenTomorrow))
        XCTAssertEqual(look(&alarm, &strap, at: evening + 3_600), .set(sec: sevenTomorrow))
        XCTAssertEqual(strap.steps, [])
        XCTAssertEqual(look(&alarm, &strap, at: sevenTomorrow + StrapAlarm.graceSec), .set(sec: sevenTomorrow + 86_400))
        let next = alarm.next(.init(nowSec: sevenTomorrow + 200, zone: perth, strapKind: .whoop4, isReachable: true,
                                    firstPairedSec: nil))
        XCTAssertEqual(next.lookAgainSec, sevenTomorrow + 86_400 + StrapAlarm.graceSec)
        alarm.look(.init(nowSec: sevenTomorrow + 200, zone: chicago, strapKind: .whoop4, isReachable: true,
                         firstPairedSec: nil))
        XCTAssertEqual(alarm.next(.init(nowSec: sevenTomorrow + 200, zone: chicago, strapKind: .whoop4, isReachable: true,
                                        firstPairedSec: nil)).step, .readClock)
    }

    func testAnAlarmFromBeforeTheClockWasSetGoesOutAgain() {
        var strap = Strap(), alarm = turnedOn()
        XCTAssertEqual(talk(&alarm, &strap, at: evening), .set(sec: sevenTomorrow))
        XCTAssertEqual(look(&alarm, &strap, at: evening + 600, clockSetSec: evening + 500), .set(sec: sevenTomorrow))
        XCTAssertTrue(strap.steps.contains(.setAlarm(sec: sevenTomorrow)))
        XCTAssertEqual(look(&alarm, &strap, at: evening + 700, clockSetSec: evening + 500), .set(sec: sevenTomorrow))
        XCTAssertEqual(strap.steps, [])
    }

    func testTheUserAnswersTheQuestionAboutTheClockOnAnotherPage() {
        var strap = Strap(clockOffsetSec: -3 * 3_600), alarm = turnedOn()
        let question = StrapAlarm.State.clockQuestion(strapSec: evening - 3 * 3_600, phoneSec: evening)
        XCTAssertEqual(talk(&alarm, &strap, at: evening), question)
        XCTAssertEqual(look(&alarm, &strap, at: evening + 40), question)
        XCTAssertEqual(strap.steps, [])
        strap.clockOffsetSec = 0
        XCTAssertEqual(look(&alarm, &strap, at: evening + 60, clockSetSec: evening + 50), .set(sec: sevenTomorrow))
    }

    func testACommandThatNeverLeftThePhoneCountsForNothing() {
        var alarm = turnedOn()
        func moment(_ nowSec: Int) -> StrapAlarm.Moment {
            .init(nowSec: nowSec, zone: perth, strapKind: .whoop4, isReachable: true, firstPairedSec: nil)
        }
        for _ in 0..<3 {
            let step = alarm.next(moment(evening)).step
            alarm.wrote(step, atSec: evening)
            switch step {
            case .readClock: alarm.heardClock(strapSec: evening, atSec: evening)
            case .readAlarm: alarm.heardAlarm(.nothing, atSec: evening)
            default: XCTAssertEqual(step, .setAlarm(sec: sevenTomorrow))
            }
        }
        XCTAssertNotNil(alarm.slot.sent)
        alarm.didNotGoOut(atSec: evening)
        XCTAssertNil(alarm.slot.sent)
        XCTAssertEqual(alarm.next(moment(evening)).lookAgainSec, evening + 60)
        alarm.look(moment(evening + 60))
        XCTAssertEqual(alarm.next(moment(evening + 60)).step, .readClock)
    }

    func testTheEarliestOfTwoAlarmsGetsThePlace() {
        let wish = StrapAlarm.Wish(wakes: [.init(minute: 8 * 60), .init(minute: 6 * 60, days: [7])])
        XCTAssertEqual(StrapAlarm.nextAlarm(after: evening, wish: wish, zone: perth), midnight + 32 * 3_600)
        // Friday evening: Saturday at six comes first.
        XCTAssertEqual(StrapAlarm.nextAlarm(after: evening + 2 * 86_400, wish: wish, zone: perth), midnight + (3 * 24 + 6) * 3_600)
        XCTAssertFalse(StrapAlarm.Wish(wakes: []).isOn)
        // A choice without a valid day is every day.
        XCTAssertEqual(StrapAlarm.nextAlarm(after: evening, wish: .init(wakes: [.init(minute: 420, days: [9])]), zone: perth), sevenTomorrow)
    }

    func testWhatTheStrapAnsweredIsRead() {
        func bytes(_ sec: Int) -> [UInt8] { (0..<4).map { UInt8(truncatingIfNeeded: sec >> (8 * $0)) } }
        var strap = Strap(kind: .whoop5, saysWhatItHolds: false, accepts: true), alarm = turnedOn(isAllowed: true)
        _ = talk(&alarm, &strap, at: evening)
        let time = bytes(sevenTomorrow)
        for (body, kind, held) in [
            ([1, 1] + time + [0, 0, 4, 0, 0x20], .whoop4, .alarm(sec: sevenTomorrow)),
            ([1, 0] + time + [0, 0, 4, 0, 0x20], .whoop4, .nothing),
            ([1, 0, 0, 0, 0, 0, 0, 0, 4, 0, 0x20], .whoop4, .nothing),
            ([1] + time + [0, 0, 0, 0], .whoop4, .alarm(sec: sevenTomorrow)),
            (time, .whoop4, .alarm(sec: sevenTomorrow)),
            ([1, 1, 9, 9, 9, 0, 0, 0, 4, 0, 0x20], .whoop4, .unreadable),
            ([], .whoop4, .unreadable),
            ([4, 0, 7] + time, .whoop5, .alarm(sec: sevenTomorrow)),
            ([4, 0, 7] + bytes(sevenTomorrow + 60), .whoop5, .unreadable),
        ] as [([UInt8], DeviceFamily, StrapAlarm.Held)] {
            XCTAssertEqual(alarm.held(in: body, kind: kind, isAccepted: true), held, "\(body)")
        }
        XCTAssertEqual(alarm.held(in: time, kind: .whoop5, isAccepted: false), .unreadable)
    }

    // MARK: - The next morning

    func testTheNextMorningNeverReplacesAnAlarmThatIsAboutToBuzz() {
        var strap = Strap(), alarm = turnedOn()
        XCTAssertEqual(talk(&alarm, &strap, at: evening), .set(sec: sevenTomorrow))

        // Half a minute past seven on the phone, not yet seven on a strap that runs behind.
        alarm.begin(.reconnect)
        XCTAssertEqual(talk(&alarm, &strap, at: sevenTomorrow + 30), .set(sec: sevenTomorrow))
        XCTAssertEqual(strap.steps, [.readClock, .readAlarm])

        alarm.begin(.nextMorning)
        XCTAssertEqual(talk(&alarm, &strap, at: sevenTomorrow + StrapAlarm.graceSec), .set(sec: sevenTomorrow + 86_400))
        XCTAssertEqual(alarm.slot.sent?.reason, .nextMorning)
    }
}
