import Foundation
import StrandCore
import WhoopProtocol

/// `strapAlarm`, for Android: the phone says what happened and what it knows, and is given one step to carry out. The rule is
/// `StrapAlarm`, as on the iPhone.
///
/// It needs no store and keeps nothing here. `alarm` in the answer is all that has to be known of this strap. The phone writes it
/// to its disk before it carries out the step, does not look into it, and hands it over again the next time. A step counts as
/// carried out from the moment it is given. A command that did not leave the phone is told with `notSent`.
enum CoreStrapAlarm {
    private enum Said: String, Decodable {
        /// The user switched an alarm on or off, or changed its time or its days, or asks to try again.
        case tap
        /// The user says yes for this strap (states `needsPermission` and `clearQuestion`).
        case allow
        /// The user says no to `clearQuestion`: what is on the strap stays there.
        case leave
        /// The user took the strap out of the list. Nothing is sent to it.
        case forgotten
        /// The user asks which alarm the strap holds.
        case ask
        /// The strap is linked, paired, and through with the connect handshake.
        case linked
        /// Nothing happened. Said by a page that opens, when a setting, the zone or the strap's clock changed, when the link ended, and
        /// at `lookAgainSec`.
        case look
        /// The command that sets or clears was handed to the strap.
        case sent
        case notSent
        case clock
        case held
        case setResult
        case clearResult
        /// The strap says by itself, live and not out of its history, that its alarm was set, or cleared.
        case strapSet, strapCleared
        /// The answer that was waited for did not come in time.
        case silent
    }

    private struct Before: Decodable {
        let alarmSec: Int
        let atSec: Int
    }

    /// An alarm that is on: its wake time, and beside it the strap that the user set it for.
    private struct Alarm: Decodable {
        let alarm: StrapAlarm.Alarm
        private enum Key: CodingKey { case strapId }

        init(from decoder: Decoder) throws {
            alarm = StrapAlarm.Alarm(wake: try StrapAlarm.Wake(from: decoder),
                                     strapId: try decoder.container(keyedBy: Key.self).decodeIfPresent(String.self, forKey: .strapId))
        }
    }

    private struct Told: Decodable {
        let say: Said
        let strapId: String
        let alarm: StrapAlarm?
        /// With no `alarm`: the last alarm that a version without this rule sent to the strap.
        let before: Before?
        let now: Int
        let zone: String
        let kind: String?
        let isReachable: Bool
        let clockSetSec: Int?
        /// All alarms that are on, for whichever strap. `strapId` is left out while the user has not said which one it is for.
        let wakes: [Alarm]
        /// With `clock`.
        let strapClock: Int?
        /// With `held`: the body of the answer, as hex.
        let body: String?
        /// With `held`, `setResult` and `clearResult`, from a strap whose result codes are known.
        let isAccepted: Bool?
    }

    private struct Answered: Encodable {
        let alarm: StrapAlarm
        let step: String
        var stepSec: Int?
        let state: String
        var stateSec: Int?
        var doubt: String?
        /// With `clockQuestion`.
        var strapClock: Int?
        var phoneClock: Int?
        /// The next moment the strap should ring; left out while no alarm is on for it.
        var alarmSec: Int?
        /// Goose's own alarm that can still ring.
        var mayRingSec: Int?
        /// When Goose's last alarm went out.
        var sentAtSec: Int?
        var lookAgainSec: Int?
        /// What the strap did not take or did not answer is sent again without a tap.
        let isTriedAgain: Bool
        /// One of the alarms that are on waits for its strap. `state` speaks of this strap's own when it has one.
        let isOneWithoutStrap: Bool
    }

    static func run(_ json: String) -> String {
        guard let told = try? JSONDecoder().decode(Told.self, from: Data(json.utf8)), !told.strapId.isEmpty else {
            return #"{"error":"invalidRequest"}"#
        }
        let zone = TimeZone(identifier: told.zone) ?? HostTimeZone.resolvedTimeZone()
        let kind = told.kind.flatMap(DeviceFamily.init(rawValue:))
        let alarms = told.wakes.map(\.alarm)
        let wish = StrapAlarm.Wish(alarms: alarms, on: told.strapId)
        var alarm = told.alarm ?? StrapAlarm(wish: wish, slot: told.before.map {
            StrapAlarm.Slot(strapId: told.strapId, sentBefore: $0.alarmSec, atSec: $0.atSec)
        } ?? StrapAlarm.Slot(strapId: told.strapId))
        guard alarm.slot.strapId == told.strapId else { return #"{"error":"otherStrap"}"# }
        let moment = StrapAlarm.Moment(nowSec: told.now, zone: zone, strapKind: kind,
                                       isReachable: told.isReachable && told.say != .forgotten,
                                       firstPairedSec: nil, clockSetSec: told.clockSetSec)
        alarm.wishIs(wish)
        switch told.say {
        case .tap: alarm.change(to: wish)
        case .allow: alarm.allow()
        case .leave: alarm.leave(atSec: told.now)
        case .forgotten: alarm.forget()
        case .ask: alarm.begin(.again)
        case .linked: alarm.begin(.reconnect)
        case .look, .sent: break
        case .notSent: alarm.didNotGoOut(atSec: told.now)
        case .clock: if let strapClock = told.strapClock { alarm.heardClock(strapSec: strapClock, atSec: told.now) }
        case .held:
            let body = bytes(told.body ?? "")
            alarm.heardAlarm(alarm.held(in: body, kind: kind ?? .whoop4, isAccepted: told.isAccepted == true), atSec: told.now)
        case .setResult: alarm.heardSetResult(isAccepted: told.isAccepted == true)
        case .clearResult: if told.isAccepted == true { alarm.heardClearAccepted(atSec: told.now) }
        case .strapSet, .strapCleared: alarm.heardOfAChange(isSet: told.say == .strapSet, atSec: told.now)
        case .silent: alarm.heardNothing()
        }
        alarm.look(moment)
        let next = alarm.next(moment)
        alarm.wrote(next.step, atSec: told.now)
        return CoreRead.json(answer(alarm, next, isOneWithoutStrap: alarms.contains(where: \.waits), at: told.now))
    }

    private static func words(_ step: StrapAlarm.Step) -> (String, Int?) {
        switch step {
        case .wait: return ("wait", nil)
        case .readClock: return ("readClock", nil)
        case .setClock: return ("setClock", nil)
        case .readAlarm: return ("readAlarm", nil)
        case .setAlarm(let sec): return ("setAlarm", sec)
        case .clearAlarm: return ("clearAlarm", nil)
        }
    }

    private static func words(_ state: StrapAlarm.State) -> (String, Int?) {
        switch state {
        case .off: return ("off", nil)
        case .working: return ("working", nil)
        case .set(let sec): return ("set", sec)
        case .notConfirmed: return ("notConfirmed", nil)
        case .strapAway(let holds): return ("strapAway", holds)
        case .needsPermission: return ("needsPermission", nil)
        case .clockQuestion: return ("clockQuestion", nil)
        case .maybeStillOnStrap(let sec): return ("maybeStillOnStrap", sec)
        case .clearQuestion(let sec): return ("clearQuestion", sec)
        case .leftOnStrap(let sec): return ("leftOnStrap", sec)
        case .forAnotherStrap: return ("forAnotherStrap", nil)
        case .forNoStrapYet: return ("forNoStrapYet", nil)
        }
    }

    private static func answer(_ alarm: StrapAlarm, _ next: StrapAlarm.Next, isOneWithoutStrap: Bool, at nowSec: Int) -> Answered {
        let (step, stepSec) = words(next.step), (state, stateSec) = words(next.state)
        var answered = Answered(alarm: alarm, step: step, stepSec: stepSec, state: state, stateSec: stateSec, alarmSec: next.alarmSec,
                                mayRingSec: alarm.mayRing(at: nowSec), sentAtSec: alarm.slot.sent?.atSec, lookAgainSec: next.lookAgainSec,
                                isTriedAgain: next.isTriedAgain, isOneWithoutStrap: isOneWithoutStrap)
        if case .clockQuestion(let strapSec, let phoneSec) = next.state {
            answered.strapClock = strapSec
            answered.phoneClock = phoneSec
        }
        if case .notConfirmed(let doubt) = next.state {
            switch doubt {
            case .strapHolds(let sec): (answered.doubt, answered.stateSec) = ("strapHolds", sec)
            case .strapHoldsNothing: answered.doubt = "strapHoldsNothing"
            case .refused: answered.doubt = "refused"
            case .acceptedWithoutTime: answered.doubt = "acceptedWithoutTime"
            case .answerNotReadable: answered.doubt = "answerNotReadable"
            case .noAnswer: answered.doubt = "noAnswer"
            case .clockNotRead: answered.doubt = "clockNotRead"
            case .clockNotSet: answered.doubt = "clockNotSet"
            case .anotherAlarm(let sec): (answered.doubt, answered.stateSec) = ("anotherAlarm", sec)
            }
        }
        return answered
    }

    private static func bytes(_ hex: String) -> [UInt8] {
        let digits = Array(hex.utf8)
        return stride(from: 0, to: digits.count - 1, by: 2).compactMap { UInt8(String(decoding: digits[$0...$0 + 1], as: UTF8.self), radix: 16) }
    }
}
