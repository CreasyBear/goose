// The row "On the strap": what a page says about the wrist alarm. The Kotlin twin is `com.noop.biohack.format.GooseStrapAlarm`; the
// `strapAlarm` rows of `Tools/parity_cases/format/goose_formatter.json` hold the two together. `states.md`, "The wrist alarm", has
// the table of states.
//
// Nothing here decides anything about the alarm. The core does (`StrapAlarm`), and the states and doubts have its names.

/// What the core says about the alarm of the strap in hand. Moments are seconds since 1970.
public struct GooseStrapAlarm: Hashable, Sendable {
    public enum State: Hashable, Sendable {
        case off
        /// A command is on its way, or the answer to it is awaited.
        case working
        case set(sec: Int64)
        case notConfirmed(Doubt)
        /// On, and out of reach. `holds` is the alarm that the strap last said it holds.
        case strapAway(holds: Int64?)
        case needsPermission
        case clockQuestion(strapSec: Int64, phoneSec: Int64)
        case maybeStillOnStrap(sec: Int64)
        /// Switched off, and the strap cannot say whose alarm it holds, so Goose clears nothing before the yes.
        case clearQuestion(sec: Int64)
        /// The user said no to that question.
        case leftOnStrap(sec: Int64)
        /// The wake time was set for another strap than the one in hand.
        case forAnotherStrap
        /// Nobody has said which strap the wake time is for, so it is sent to none.
        case forNoStrapYet
        /// The core gave no answer, or one that this version does not know.
        case notKnown
    }

    public enum Doubt: Hashable, Sendable {
        case strapHolds(sec: Int64)
        /// `nil` when the strap cannot say for when, or whose it is.
        case anotherAlarm(sec: Int64?)
        case strapHoldsNothing
        case refused
        case acceptedWithoutTime
        case answerNotReadable
        case noAnswer
        case clockNotRead
        case clockNotSet
    }

    public let state: State
    /// The next moment the strap should buzz by the settings. `nil` while the switch is off.
    public let alarmSec: Int64?
    /// Goose's own alarm that can still buzz on this strap.
    public let mayRingSec: Int64?
    /// When Goose's last alarm went out.
    public let sentAtSec: Int64?
    public let isReachable: Bool
    /// What the strap did not take or did not answer is sent again without a tap.
    public let isTriedAgain: Bool
    /// One of the user's alarms waits, because nobody has said which strap it is for. `state` can speak of another one.
    public let isOneWithoutStrap: Bool

    public init(state: State, alarmSec: Int64?, mayRingSec: Int64?, sentAtSec: Int64?, isReachable: Bool, isTriedAgain: Bool,
                isOneWithoutStrap: Bool = false) {
        self.state = state
        self.alarmSec = alarmSec
        self.mayRingSec = mayRingSec
        self.sentAtSec = sentAtSec
        self.isReachable = isReachable
        self.isTriedAgain = isTriedAgain
        self.isOneWithoutStrap = isOneWithoutStrap
    }
}

public struct GooseStrapAlarmText: Hashable, Sendable {
    public let value: String
    /// Under the title of the row.
    public let line: String?
    /// A middle dot stands before the value: the strap may stay silent, or buzz at another time, or buzz although it is off.
    public let needsLook: Bool
    /// The row is a link that opens the question.
    public let asks: Bool

    init(_ value: String, _ line: String?, needsLook: Bool = false, asks: Bool = false) {
        self.value = value
        self.line = line
        self.needsLook = needsLook
        self.asks = asks
    }
}

extension GooseFormatter {
    /// `Wed 23 Dec, 07:00` over `It buzzes without the phone`, or what is wrong. Someone sleeps because of it, so it never says
    /// more than the strap did, and never "On". `today` is the day that began at 04:00.
    public static func strapAlarm(_ said: GooseStrapAlarm, now: Int64, zone: PkZone, today: PkLocalDate) -> GooseStrapAlarmText {
        let text = ofThisStrap(said, now: now, zone: zone, today: today)
        guard said.isOneWithoutStrap, said.state != .forNoStrapYet else { return text }
        return GooseStrapAlarmText(text.value, (text.line.map { "\($0). " } ?? "") + "Another alarm \(waitsForItsStrap)", needsLook: true, asks: true)
    }

    private static let waitsForItsStrap = "waits, because Goose does not know which strap it is for"

    private static func ofThisStrap(_ said: GooseStrapAlarm, now: Int64, zone: PkZone, today: PkLocalDate) -> GooseStrapAlarmText {
        func at(_ sec: Int64) -> String { dateTime(sec, zone: zone, today: today) }
        /// An alarm is set to the minute.
        func isSame(_ one: Int64, _ other: Int64?) -> Bool { other.map { abs($0 - one) < 60 } ?? false }
        /// The core leaves an alarm alone for two minutes after its time. A word about one from before that is old.
        func isOver(_ sec: Int64) -> Bool { now >= sec + 120 }

        let notKnown = GooseStrapAlarmText("Not known", "Goose cannot say which alarm is on the strap", needsLook: true)
        let isSoon = said.isReachable && said.isTriedAgain
        let sentAgain = isSoon ? "It is sent again soon" : "It is sent again when the strap connects"
        let mayRing = said.mayRingSec.flatMap { isOver($0) ? nil : $0 }
        let older = mayRing.flatMap { isSame($0, said.alarmSec) ? nil : $0 }

        /// The alarm that was asked for is not there. An older one of Goose's that can still buzz is named.
        func missing(_ line: String, asks: Bool = false) -> GooseStrapAlarmText {
            GooseStrapAlarmText(older.map { "Still \(at($0))" } ?? "Not on the strap", line, needsLook: true, asks: asks)
        }
        func notConfirmed(_ then: String) -> GooseStrapAlarmText {
            GooseStrapAlarmText("Not confirmed", (said.sentAtSec.map { "Sent \(at($0)). " } ?? "") + then, needsLook: true)
        }
        /// `sec` is on the strap, as far as anybody knows.
        func isThere(_ sec: Int64?, _ line: String) -> GooseStrapAlarmText {
            guard let sec, !isOver(sec) else { return notKnown }
            return GooseStrapAlarmText(at(sec), line)
        }
        /// Switched off.
        func canBuzz(_ sec: Int64, _ line: String, asks: Bool = false) -> GooseStrapAlarmText {
            isOver(sec) ? notKnown : GooseStrapAlarmText("Can still buzz", line, needsLook: true, asks: asks)
        }

        switch said.state {
        case .off: return GooseStrapAlarmText("Off", nil)
        case .working: return GooseStrapAlarmText(said.alarmSec == nil ? "Being cleared" : "Being set", nil)
        case .set(let sec): return isThere(sec, "It buzzes without the phone")
        case .strapAway(let holds):
            if let holds, isSame(holds, said.alarmSec) { return isThere(holds, "The strap had it when it was last asked") }
            if older != nil { return missing("The change is sent when the strap connects") }
            if mayRing != nil { return notConfirmed("The strap is asked again when it connects") }
            return missing("It is sent when the strap connects")
        case .needsPermission, .notConfirmed(.anotherAlarm(nil)): return missing("Goose has to ask you first", asks: true)
        case .clockQuestion(let strapSec, let phoneSec):
            let off = duration(minutes: Double(abs(phoneSec - strapSec)) / 60).text
            return missing("The strap's clock is \(off) off. Say on the Strap page if Goose may set it")
        case .notConfirmed(.strapHolds(let sec)):
            if isOver(sec) { return notKnown }
            return GooseStrapAlarmText("Still \(at(sec))", isSoon ? "The change is sent again soon" : "The change is sent when the strap connects",
                                       needsLook: true)
        case .notConfirmed(.anotherAlarm(let sec?)):
            return GooseStrapAlarmText("Not on the strap", "It holds one for \(at(sec)) that is not from Goose. Goose leaves it there",
                                       needsLook: true)
        case .notConfirmed(.strapHoldsNothing):
            return GooseStrapAlarmText("Not on the strap", said.isTriedAgain ? "The strap did not keep it. \(sentAgain)"
                                           : "The strap no longer has it. Set the wake time again to send it", needsLook: true)
        case .notConfirmed(.refused): return missing("The strap did not take it. \(sentAgain)")
        case .notConfirmed(.acceptedWithoutTime): return isThere(said.alarmSec, "The strap took it. It cannot say which alarm it holds")
        case .notConfirmed(.answerNotReadable), .notConfirmed(.noAnswer): return notConfirmed("The strap has not confirmed it")
        case .notConfirmed(.clockNotRead):
            return missing("The strap did not say its time. It is asked again \(isSoon ? "soon" : "when the strap connects")")
        case .notConfirmed(.clockNotSet): return missing("The strap's clock is wrong and could not be set")
        case .maybeStillOnStrap(let sec):
            return canBuzz(sec, "The strap may still have \(at(sec)). It is cleared \(isSoon ? "again soon" : "when the strap connects")")
        case .clearQuestion(let sec): return canBuzz(sec, "Goose has to ask you before it clears \(at(sec))", asks: true)
        case .leftOnStrap(let sec): return canBuzz(sec, "The strap may still have \(at(sec))")
        case .forAnotherStrap:
            return GooseStrapAlarmText("Set for another strap", "Set the wake time again to have it on this one", needsLook: true)
        case .forNoStrapYet: return missing("The alarm \(waitsForItsStrap)", asks: true)
        case .notKnown: return notKnown
        }
    }
}
