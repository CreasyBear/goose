import Foundation
import StrandAnalytics
import WhoopProtocol

/// The wrist alarm, decided in one place for both phones: which time the strap is given, when it is sent or cleared,
/// what counts as set, and when the user is asked first (STRAP-025 to 029, and the clock order of STRAP-053).
///
/// The strap holds one alarm, for one instant, and buzzes by itself. It knows no "every day", so the phone gives it the
/// next morning each time.
///
/// Another app can put its alarm into the same place. Goose clears and replaces only an alarm of its own, and does not put
/// its own back over another one. An alarm is Goose's while Goose sent it, and the strap has not said since that it refused it, that
/// the place is empty or holds another time, or that somebody else changed it. A WHOOP 4.0 is asked what it holds before anything is sent. It says
/// the time of an alarm and not whose it is, so another app's alarm for the same minute is told apart only by the strap's live word
/// that it was set.
///
/// A WHOOP 5/MG cannot say what it holds: its answer is only good for the very time that was sent (`Held.unreadable` otherwise). So
/// nothing is changed on such a strap before the user's yes for it: no alarm goes there (`needsPermission`), and none is cleared
/// (`clearQuestion`). One yes is for both, and is asked for once (`allow`).
///
/// An alarm goes to the strap it was set for, and to no other. The wish names that one (`Wish.strapId`), and on any other strap it counts
/// as switched off. A wish that names none waits: no strap is told anything about it until the user has said which one it is for.
///
/// Nothing here reads a clock, a zone, a setting or a radio. The phone calls `next` with what it knows (`Moment`),
/// carries out the `Step` it gets, says so with `wrote`, and passes on what the strap answered. A step is only ever
/// given inside a conversation, and only what `Reason` names starts one.
public struct StrapAlarm: Codable, Equatable, Sendable {
    /// Two alarms this close are the same one: an alarm is set to the minute.
    static let sameAlarmWithinSec = 59
    /// How long after its time an alarm is left alone. A strap whose clock runs behind may be about to buzz, or be
    /// buzzing, and nobody has recorded what a new alarm does to that.
    public static let graceSec = 120
    /// What did not get through is tried again on the same link after this, and then after twice as long each time.
    static let againAfterSec = 60
    static let againAtMostEverySec = 1_800
    /// The strap says by itself that its alarm changed, and Goose sent one no longer ago than this: it means that one.
    static let changeIsOursWithinSec = 120

    public private(set) var wish: Wish
    public private(set) var slot: Slot
    private var talk: Talk?
    /// When to try again what this strap is still owed, and how often that was done on this link.
    private var againAtSec: Int?
    private var timesAgain = 0

    public init(wish: Wish, slot: Slot) {
        self.wish = wish
        self.slot = slot
    }

    // MARK: - What goes in

    /// One wake time and its days.
    public struct Wake: Codable, Equatable, Sendable {
        /// Minutes after midnight on the phone's wall clock.
        public let minute: Int
        /// The days it goes off, 1 for Sunday to 7 for Saturday. Empty means every day, and so does a choice without a valid day.
        public let days: Set<Int>
        /// The days with a wake time of their own.
        public let minuteByDay: [Int: Int]

        public init(minute: Int, days: Set<Int> = [], minuteByDay: [Int: Int] = [:]) {
            self.minute = min(max(minute, 0), 1_439)
            self.days = days.filter { (1...7).contains($0) }
            self.minuteByDay = minuteByDay.filter { (1...7).contains($0.key) && (0...1_439).contains($0.value) }
        }
    }

    /// What the user asked of this strap: a switch and a wake time. A phone with more than one alarm for the strap names the
    /// others in `also`, and the strap's one place goes to the earliest.
    public struct Wish: Codable, Equatable, Sendable {
        public let isOn: Bool
        public let wake: Wake
        public let also: [Wake]
        /// The strap that the user set it for. Nil: the user has not said which, so it is for none yet.
        public let strapId: String?
        public var wakeMinute: Int { wake.minute }

        public init(isOn: Bool, wakeMinute: Int, days: Set<Int> = [], minuteByDay: [Int: Int] = [:], strapId: String? = nil) {
            self.isOn = isOn
            self.strapId = strapId
            wake = Wake(minute: wakeMinute, days: days, minuteByDay: minuteByDay)
            also = []
        }

        /// All that are on. With none the alarm is off. Each is made anew, because one that came as JSON can name a day that is none.
        public init(wakes: [Wake], strapId: String? = nil) {
            self.strapId = strapId
            let valid = wakes.map { Wake(minute: $0.minute, days: $0.days, minuteByDay: $0.minuteByDay) }
            isOn = !valid.isEmpty
            wake = valid.first ?? Wake(minute: 0)
            also = Array(valid.dropFirst())
        }

        /// What the alarms that are on ask of the strap `here`: its own. Without one of those it is asked nothing, and the wish says whether
        /// an alarm waits for its strap or all of them are for others. One that waits comes first, because the user can do something about it.
        public init(alarms: [Alarm], on here: String) {
            let strapId: String?
            if alarms.contains(where: { $0.strapId == here }) { strapId = here }
            else if alarms.contains(where: \.waits) { strapId = nil }
            else { strapId = alarms.first?.strapId }
            self.init(wakes: alarms.filter { $0.strapId == strapId }.map(\.wake), strapId: strapId)
        }
    }

    /// One alarm that is on, with the strap that the user set it for.
    public struct Alarm: Equatable, Sendable {
        public let wake: Wake
        public let strapId: String?
        /// Nobody has said which strap it is for, so it is sent to none.
        public var waits: Bool { strapId == nil }

        public init(wake: Wake, strapId: String?) {
            self.wake = wake
            self.strapId = strapId
        }
    }

    /// What the phone knows at the moment it asks.
    public struct Moment: Sendable {
        public let nowSec: Int
        public let zone: TimeZone
        /// The kind of the strap on the link, or of the last one; nil when no strap was ever linked.
        public let strapKind: DeviceFamily?
        /// True only while a command would reach the strap: linked, paired, and done with the connect handshake.
        public let isReachable: Bool
        /// When this strap was first paired, nil when that is not known.
        public let firstPairedSec: Int?
        /// When this strap's clock was last set. Nobody knows what that does to an alarm on the strap, and a strap that had lost
        /// its power lost the alarm too. So one of Goose's from before it goes out again.
        public let clockSetSec: Int?

        /// `isAllowedOn5MG` says nothing any more, and goes when the iPhone has let go of it: the yes is for one strap (`allow`).
        public init(nowSec: Int, zone: TimeZone, strapKind: DeviceFamily?, isReachable: Bool, isAllowedOn5MG: Bool = false,
                    firstPairedSec: Int?, clockSetSec: Int? = nil) {
            self.nowSec = nowSec
            self.zone = zone
            self.strapKind = strapKind
            self.isReachable = isReachable
            self.firstPairedSec = firstPairedSec
            self.clockSetSec = clockSetSec
        }
    }

    /// Why a conversation with the strap was started. Nothing else may write an alarm.
    public enum Reason: String, Codable, Sendable {
        /// The user turned the switch, changed the time, or asked to try again.
        case tap
        /// The strap came back to the phone.
        case reconnect
        /// The strap needs another alarm than it was sent: the time of that one has passed, or the phone is in another zone.
        case nextMorning
        /// What the strap was owed did not get through before, or it is asked once more what it holds.
        case again
    }

    /// The strap's answer to "which alarm do you hold" (command 67).
    public enum Held: Codable, Equatable, Sendable {
        case alarm(sec: Int)
        case nothing
        case unreadable
    }

    // MARK: - What comes out

    /// What to do now, what to show, and which alarm it is about.
    public struct Next: Equatable, Sendable {
        public let step: Step
        public let state: State
        /// The next instant the strap should buzz; nil while the switch is off.
        public let alarmSec: Int?
        /// When something is due without a tap or a word of the strap: the phone calls `look` then. Nil while nothing is.
        public var lookAgainSec: Int?
        /// What the strap is owed and did not take is tried again by itself.
        public var isTriedAgain = false
    }

    public enum Step: Equatable, Sendable {
        /// Nothing to send now.
        case wait
        case readClock
        /// Set the strap's clock to the phone's. `differenceSec` is phone less strap.
        case setClock(differenceSec: Int)
        case readAlarm
        case setAlarm(sec: Int)
        case clearAlarm
    }

    public enum State: Equatable, Sendable {
        case off
        /// A command is on its way, or the strap's answer is awaited.
        case working
        /// The strap itself says that it holds this alarm.
        case set(sec: Int)
        case notConfirmed(Doubt)
        /// On, and the strap cannot be reached. `holds` is the alarm to come that the strap last said it holds.
        case strapAway(holds: Int?)
        /// The strap holds one alarm and cannot say whose it is. One from Goose takes its place, so none is sent until the user
        /// says yes to that (`allow`).
        case needsPermission
        /// The strap's clock could be right and is more than an hour off. No alarm is sent until the user answers.
        case clockQuestion(strapSec: Int, phoneSec: Int)
        /// Switched off here, but the strap has not said that this alarm is gone. It can still buzz.
        case maybeStillOnStrap(sec: Int)
        /// Switched off here, and Goose's alarm of `sec` went to a strap that cannot say what it holds, without a yes: an older build
        /// asked nobody. Another app can have put its own there since. Nothing is cleared until the user says yes (`allow`) or no
        /// (`leave`).
        case clearQuestion(sec: Int)
        /// The user said no to that. The strap may still hold an alarm, and Goose sends it nothing. `sec` is what Goose's was for. A
        /// yes is still taken.
        case leftOnStrap(sec: Int)
        /// On, and set for another strap than this one. Nothing of Goose's is left here.
        case forAnotherStrap
        /// On, and nobody has said for which strap. It waits for that (`change(to:)` with a strap), and no strap is told anything. One that an
        /// older build sent can still ring (`mayRing`).
        case forNoStrapYet
    }

    /// Why an alarm that is on is not shown as set.
    public enum Doubt: Codable, Equatable, Sendable {
        /// The strap still holds an alarm of Goose's from before.
        case strapHolds(sec: Int)
        /// The strap holds an alarm that Goose did not send. It is left alone, and Goose's is not sent.
        case anotherAlarm(sec: Int)
        case strapHoldsNothing
        case refused
        /// The strap took the alarm, and its answer does not say for which time.
        case acceptedWithoutTime
        case answerNotReadable
        case noAnswer
        case clockNotRead
        case clockNotSet
    }

    // MARK: - What is kept for each strap

    /// What one strap was last sent and last said. The phone keeps one for each strap, across launches.
    public struct Slot: Codable, Equatable, Sendable {
        public struct Sent: Codable, Equatable, Sendable {
            public let alarmSec: Int
            public let atSec: Int
            public let reason: Reason
            /// The strap's own word that it took it. Nil while it has not said so, and for a slot that an older build kept.
            public fileprivate(set) var isAccepted: Bool?
        }

        /// The last time the strap's clock was set for an alarm, and by how much (phone less strap).
        public struct ClockSet: Codable, Equatable, Sendable {
            public let atSec: Int
            public let differenceSec: Int
        }

        public let strapId: String
        public fileprivate(set) var sent: Sent?
        /// The strap's last answer. Sending or clearing an alarm drops it: it was about the alarm before.
        public fileprivate(set) var answer: Held?
        public fileprivate(set) var answeredAtSec: Int?
        public fileprivate(set) var clockSet: ClockSet?
        fileprivate var doubt: Doubt?
        /// Alarms of Goose's from before `sent` that the strap can still hold: the one after them may not have arrived. Nil also
        /// for a slot that an older build kept.
        fileprivate var earlier: [Int]?
        /// The last alarm of Goose's that the strap itself said it holds. Nil once Goose cleared it, or the user or a new morning
        /// asked for one again. When the strap holds nothing then, somebody took it away.
        fileprivate var wasHeldSec: Int?
        /// The user's yes for this strap, where it cannot say whose alarm it holds. It stands until the strap is forgotten (`forget`).
        public fileprivate(set) var isAllowed: Bool?
        /// The user left Goose's alarm on the strap (`leave`). Until the next tap nothing is sent about it.
        fileprivate var isLeft: Bool?
        /// The strap does not hold what Goose sent any more. A later alarm there is somebody else's, also one for the same time.
        fileprivate var isGone: Bool?

        public init(strapId: String) { self.strapId = strapId }

        /// What an app without this rule kept: the last alarm it sent, and when. The strap's word was not kept.
        public init(strapId: String, sentBefore alarmSec: Int, atSec: Int) {
            self.strapId = strapId
            sent = Sent(alarmSec: alarmSec, atSec: atSec, reason: .tap)
        }

        /// The strap's own time for this alarm, when its last answer agrees; nil when it does not.
        fileprivate func confirmed(_ alarmSec: Int) -> Int? {
            guard case .alarm(let heldSec)? = answer, isOurs(heldSec) else { return nil }
            let verdict = AlarmReadback.verdict(
                sentEpoch: alarmSec, reportedEpoch: heldSec, sentDeviceId: strapId, reportedDeviceId: strapId,
                toleranceS: StrapAlarm.sameAlarmWithinSec,
                sentAt: sent.map { Double($0.atSec) }, reportedAt: answeredAtSec.map { Double($0) })
            return verdict == .matches ? heldSec : nil
        }

        /// What Goose sent and the strap can hold, the last one first.
        fileprivate var ours: [Int] {
            if isGone == true { return [] }
            return [sent].compactMap { $0?.isAccepted == false ? nil : $0?.alarmSec } + (earlier ?? []).reversed()
        }

        fileprivate func isOurs(_ heldSec: Int) -> Bool {
            ours.contains { abs($0 - heldSec) <= StrapAlarm.sameAlarmWithinSec }
        }

        /// The alarm of Goose's that this strap may still buzz for: what it said it holds, or else what it was last sent.
        fileprivate func mayBuzz(at nowSec: Int) -> Int? {
            func isToCome(_ alarmSec: Int) -> Bool { nowSec < alarmSec + StrapAlarm.graceSec }
            switch answer {
            case .alarm(let heldSec)?: return isOurs(heldSec) && isToCome(heldSec) ? heldSec : nil
            case .nothing?: return nil
            case .unreadable?, nil: return ours.first(where: isToCome)
            }
        }

        /// The alarm to come that the strap said it holds, and that Goose did not send.
        fileprivate func anotherAlarm(at nowSec: Int) -> Int? {
            guard case .alarm(let heldSec)? = answer, !isOurs(heldSec), nowSec < heldSec + StrapAlarm.graceSec else { return nil }
            return heldSec
        }

        /// The strap was sent `alarmSec`. The one before may be what it holds until it says otherwise.
        fileprivate mutating func keepEarlier(than alarmSec: Int, at nowSec: Int) {
            let left = ours.reversed().filter { $0 != alarmSec && nowSec < $0 + StrapAlarm.graceSec }
            earlier = left.isEmpty ? nil : left
        }

        /// The strap has one place for an alarm. So once it says what is in it, no other one of Goose's can be.
        fileprivate mutating func heard(_ held: Held, at nowSec: Int) {
            answer = held
            answeredAtSec = nowSec
            switch held {
            case .alarm(let heldSec):
                earlier = earlier?.filter { abs($0 - heldSec) <= StrapAlarm.sameAlarmWithinSec }
                if let sentSec = sent?.alarmSec, abs(sentSec - heldSec) <= StrapAlarm.sameAlarmWithinSec { wasHeldSec = sentSec }
            case .nothing: earlier = nil
            case .unreadable: break
            }
        }

        /// The strap's last word counts, before anything new is said or sent. In the middle of a conversation it can still be the
        /// answer to an earlier question, so it is not for there.
        fileprivate mutating func settle() {
            switch answer {
            case .nothing?: isGone = true
            case .alarm(let heldSec)?: if !isOurs(heldSec) { isGone = true }
            case .unreadable?, nil: break
            }
        }

        /// Somebody else set an alarm on the strap, or cleared Goose's before its time.
        fileprivate mutating func changedBySomebodyElse(isSet: Bool, at nowSec: Int) {
            guard let sentSec = sent?.alarmSec, nowSec < sentSec else { return }
            if isSet { (answer, answeredAtSec, earlier) = (nil, nil, nil) } else { heard(.nothing, at: nowSec) }
            wasHeldSec = sentSec
            isGone = true
        }

        /// The alarm to come of Goose's that the strap itself said it holds.
        fileprivate func saidToHold(at nowSec: Int) -> Int? {
            guard case .alarm? = answer else { return nil }
            return mayBuzz(at: nowSec)
        }

        /// Nobody could read what the strap holds, and the user has not said yes for it.
        fileprivate var waitsForTheYes: Bool { isAllowed != true && answer == .unreadable }

        fileprivate var doubtAboutAnswer: Doubt {
            switch answer {
            case .alarm(let heldSec)?: return isOurs(heldSec) ? .strapHolds(sec: heldSec) : .anotherAlarm(sec: heldSec)
            case .nothing?: return .strapHoldsNothing
            case .unreadable?: return .answerNotReadable
            case nil: return .noAnswer
            }
        }
    }

    // MARK: - One conversation

    private struct Talk: Codable, Equatable, Sendable {
        let reason: Reason
        /// What was known of the strap before the last command that changes its alarm, for when that never left the phone.
        var slotBefore: Slot?
        /// Since when it waits for the user's answer about the strap's clock.
        var userAskedAtSec: Int?
        var clock = Question<ClockReading>()
        var hasSetClock = false
        /// The phone said that the clock is wrong and cannot be set on this link (`heardClockNotSet`). Nil in a talk of an older build.
        var isClockStuck: Bool?
        /// The clock had fallen back to 1970: the strap was without power, and its alarm is gone with the time.
        var hasLostPower = false
        var mayChangeClock = false
        var alarm = Question<Held>()
        /// The alarm that went out in this conversation, and whether a strap that says so accepted it.
        var sentAlarmSec: Int?
        var isAccepted: Bool?
        var hasCleared = false
    }

    private struct ClockReading: Codable, Equatable, Sendable {
        let strapSec: Int
        let phoneSec: Int
    }

    /// A question to the strap. It is asked at most twice.
    private struct Question<Answer: Codable & Equatable & Sendable>: Codable, Equatable, Sendable {
        private(set) var answer: Answer?
        private(set) var timesAsked = 0
        private(set) var isAwaited = false
        var canAskAgain: Bool { timesAsked < 2 }

        mutating func ask() {
            timesAsked += 1
            isAwaited = true
            answer = nil
        }

        mutating func heard(_ answer: Answer) {
            self.answer = answer
            isAwaited = false
        }

        mutating func heardNothing() { isAwaited = false }
    }

    /// The user turned the switch, changed the time, or said which strap the alarm is for.
    public mutating func change(to wish: Wish) {
        self.wish = wish
        begin(.tap)
    }

    /// The user's yes for this strap, which cannot say whether it holds another app's alarm: Goose's takes the place of what is there,
    /// and switching it off clears what is there.
    public mutating func allow() {
        slot.isAllowed = true
        begin(.tap)
    }

    /// The user's no to `clearQuestion`. Nothing is sent until the user turns the switch again, or says yes after all.
    public mutating func leave(atSec nowSec: Int) {
        guard !isOnHere, slot.isAllowed != true, slot.mayBuzz(at: nowSec) != nil else { return }
        slot.isLeft = true
        talk = nil
        againAtSec = nil
    }

    /// The settings say something else than before, and no tap of this moment was about that.
    public mutating func wishIs(_ wish: Wish) {
        guard wish != self.wish else { return }
        self.wish = wish
        againAtSec = nil
    }

    public mutating func begin(_ reason: Reason) {
        talk = Talk(reason: reason)
        slot.settle()
        slot.doubt = nil
        if reason == .tap || reason == .nextMorning { slot.wasHeldSec = nil }
        if reason == .tap { slot.isLeft = nil }
        againAtSec = nil
        if reason == .tap || reason == .reconnect { timesAgain = 0 }
    }

    /// Starts a conversation when this strap is owed something that nobody asked for just now: another alarm than it was sent, or
    /// what did not get through before. Otherwise nothing.
    public mutating func look(_ moment: Moment) {
        guard moment.isReachable, !waitsForItsStrap else { return }
        if let talk {
            // The user was asked about the strap's clock, and it was set since.
            if let askedAtSec = talk.userAskedAtSec, let setSec = moment.clockSetSec, setSec >= askedAtSec { begin(.again) }
            return
        }
        if let againAtSec {
            if moment.nowSec >= againAtSec { begin(.again) }
        } else if slot.waitsForTheYes {
            return      // the question stands until it is answered, or the strap comes back
        } else if isOnHere {
            let isSent = slot.sent?.alarmSec == wantedAlarm(moment)
            if isSent, slot.isGone != true, isFromBeforeTheClock(moment) { begin(.again) }
            if !isSent, slot.anotherAlarm(at: moment.nowSec) == nil { begin(.nextMorning) }
        } else if slot.mayBuzz(at: moment.nowSec) != nil {
            begin(.again)
        }
    }

    /// The user agreed that the strap's clock is set to the phone's.
    public mutating func allowClockChange() { talk?.mayChangeClock = true }

    public mutating func linkLost() {
        talk = nil
        againAtSec = nil
        timesAgain = 0
    }

    /// The user took this strap out of the list, so the yes for it goes. What Goose put on it stays known: when the strap comes back it
    /// is still Goose's own.
    public mutating func forget() {
        linkLost()
        slot.isAllowed = nil
    }

    /// The phone sent this step to the strap.
    public mutating func wrote(_ step: Step, atSec nowSec: Int) {
        guard let reason = talk?.reason else { return }
        switch step {
        case .wait: break
        case .readClock: talk?.clock.ask()
        case .setClock(let differenceSec):
            talk?.hasSetClock = true
            talk?.hasLostPower = nowSec - differenceSec < ConnectionTrace.rtcEpochCeilingUnix
            talk?.clock = Question()
            slot.clockSet = Slot.ClockSet(atSec: nowSec, differenceSec: differenceSec)
        case .readAlarm: talk?.alarm.ask()
        case .setAlarm(let alarmSec):
            talk?.slotBefore = slot
            talk?.sentAlarmSec = alarmSec
            talk?.isAccepted = nil
            talk?.alarm = Question()
            slot.settle()
            slot.keepEarlier(than: alarmSec, at: nowSec)
            slot.sent = Slot.Sent(alarmSec: alarmSec, atSec: nowSec, reason: reason)
            slot.isGone = nil
            slot.answer = nil
            slot.answeredAtSec = nil
        case .clearAlarm:
            talk?.slotBefore = slot
            talk?.hasCleared = true
            talk?.alarm = Question()
            slot.answer = nil
            slot.answeredAtSec = nil
            slot.wasHeldSec = nil
        }
    }

    /// The command that changes the alarm never left the phone. It is tried again on this link.
    public mutating func didNotGoOut(atSec nowSec: Int) {
        guard let before = talk?.slotBefore else { return }
        slot = before
        talk = nil
        tryAgain(after: nowSec)
    }

    private mutating func tryAgain(after nowSec: Int) {
        againAtSec = nowSec + min(Self.againAfterSec << min(timesAgain, 5), Self.againAtMostEverySec)
        timesAgain += 1
    }

    // MARK: - What the strap said

    // An answer nobody waits for is dropped: it belongs to an earlier question.

    public mutating func heardClock(strapSec: Int, atSec nowSec: Int) {
        guard talk?.clock.isAwaited == true else { return }
        talk?.clock.heard(ClockReading(strapSec: strapSec, phoneSec: nowSec))
    }

    /// The phone asked for the strap's clock and got a time that is wrong and that it cannot set on this link. So no alarm goes out, and
    /// it does not try again by itself.
    public mutating func heardClockNotSet() {
        guard talk?.clock.isAwaited == true else { return }
        talk?.clock.heardNothing()
        talk?.isClockStuck = true
    }

    public mutating func heardAlarm(_ held: Held, atSec nowSec: Int) {
        guard talk?.alarm.isAwaited == true else { return }
        talk?.alarm.heard(held)
        slot.heard(held, at: nowSec)
    }

    /// The strap accepted or refused the alarm it was sent. Only for a strap whose result codes are known (5/MG).
    public mutating func heardSetResult(isAccepted: Bool) {
        guard talk?.sentAlarmSec != nil else { return }
        talk?.isAccepted = isAccepted
        slot.sent?.isAccepted = isAccepted
        if isAccepted { slot.earlier = nil }
    }

    /// The strap says by itself, live, that its alarm was set or cleared. Right after Goose's own command that is the answer to it.
    /// Otherwise somebody else did it, and the strap is asked what it holds now.
    public mutating func heardOfAChange(isSet: Bool, atSec nowSec: Int) {
        let isAboutOurs = slot.sent.map { nowSec - $0.atSec <= Self.changeIsOursWithinSec } ?? false
        if isSet, isAboutOurs {
            slot.sent?.isAccepted = true
        } else if !isSet, talk?.hasCleared == true {
            heardClearAccepted(atSec: nowSec)
        } else if !isAboutOurs {
            slot.changedBySomebodyElse(isSet: isSet, at: nowSec)
            // What the strap was asked before was about the alarm before.
            if talk == nil { begin(.again) } else { talk?.alarm = Question() }
        } else if talk == nil {
            begin(.again)
        }
    }

    /// The strap accepted the clear: it says that it holds no alarm. Only for a strap whose result codes are known.
    public mutating func heardClearAccepted(atSec nowSec: Int) {
        guard talk?.hasCleared == true else { return }
        slot.heard(.nothing, at: nowSec)
    }

    /// The awaited answer did not come in time.
    public mutating func heardNothing() {
        talk?.clock.heardNothing()
        talk?.alarm.heardNothing()
    }

    // MARK: - The decision

    /// What to do now, and what to show. The conversation ends here once nothing is left to do in it.
    public mutating func next(_ moment: Moment) -> Next {
        var next = waitsForItsStrap ? Next(step: .wait, state: .forNoStrapYet, alarmSec: nil)
            : isOnHere ? nextWhileOn(moment) : nextWhileOff(moment)
        guard next.step == .wait else { return next }
        switch next.state {
        case .working: break
        case .clockQuestion: if talk?.userAskedAtSec == nil { talk?.userAskedAtSec = moment.nowSec }
        default:
            if talk != nil {
                slot.settle()
                if case .notConfirmed(let doubt) = next.state { slot.doubt = doubt }
                if isStillOwed(next.state, moment) { tryAgain(after: moment.nowSec) }
            }
            talk = nil
        }
        let nextMorningSec = next.alarmSec.map { $0 + Self.graceSec }
        next.lookAgainSec = moment.isReachable ? [againAtSec, nextMorningSec].compactMap { $0 }.min() : nil
        next.isTriedAgain = againAtSec != nil
        return next
    }

    /// Whether trying again by itself can help. Not where the user or another app has the word.
    private func isStillOwed(_ state: State, _ moment: Moment) -> Bool {
        switch state {
        case .maybeStillOnStrap: return moment.isReachable
        case .notConfirmed(let doubt):
            switch doubt {
            case .strapHolds, .refused, .answerNotReadable, .noAnswer, .clockNotRead: return true
            case .strapHoldsNothing: return slot.wasHeldSec != slot.sent?.alarmSec
            case .acceptedWithoutTime, .clockNotSet, .anotherAlarm: return false
            }
        case .off, .working, .set, .strapAway, .needsPermission, .clockQuestion, .clearQuestion, .leftOnStrap, .forAnotherStrap,
             .forNoStrapYet: return false
        }
    }

    /// The alarm the strap should hold went out before its clock was last set.
    private func isFromBeforeTheClock(_ moment: Moment) -> Bool {
        guard let sent = slot.sent, let clockSetSec = moment.clockSetSec else { return false }
        return clockSetSec > sent.atSec
    }

    /// The alarm of Goose's that can still ring on this strap, for a page. Also one that the user left there.
    public func mayRing(at nowSec: Int) -> Int? { slot.mayBuzz(at: nowSec) }

    /// Whether the alarm is on for the strap that `slot` is of.
    private var isOnHere: Bool { wish.isOn && wish.strapId == slot.strapId }

    /// Whether the alarm is on and names no strap.
    private var waitsForItsStrap: Bool { wish.isOn && wish.strapId == nil }

    private func nextWhileOn(_ moment: Moment) -> Next {
        let alarmSec = wantedAlarm(moment)
        func reply(_ step: Step, _ state: State) -> Next { Next(step: step, state: state, alarmSec: alarmSec) }

        if moment.strapKind == .whoop5, slot.isAllowed != true { return reply(.wait, .needsPermission) }
        if talk == nil, slot.waitsForTheYes { return reply(.wait, .needsPermission) }
        guard moment.isReachable else { return reply(.wait, .strapAway(holds: slot.saidToHold(at: moment.nowSec))) }
        guard let talk else {
            if slot.doubt == nil, let heldSec = slot.confirmed(alarmSec) { return reply(.wait, .set(sec: heldSec)) }
            return reply(.wait, .notConfirmed(slot.doubt ?? slot.doubtAboutAnswer))
        }

        // The alarm is only as right as the strap's clock, so the clock comes first.
        if let clock = nextForClock(talk, moment) { return reply(clock.step, clock.state) }

        let isSent = talk.sentAlarmSec == alarmSec
        if isSent, talk.isAccepted == false { return reply(.wait, .notConfirmed(.refused)) }
        if talk.alarm.isAwaited { return reply(.wait, .working) }

        let answer = talk.alarm.answer
        let isOld = isFromBeforeTheClock(moment)
        if !isOld, answer != nil, let heldSec = slot.confirmed(alarmSec) { return reply(.wait, .set(sec: heldSec)) }
        if !isSent, answer != nil, let otherSec = slot.anotherAlarm(at: moment.nowSec) {
            return reply(.wait, .notConfirmed(.anotherAlarm(sec: otherSec)))
        }
        if isSent {
            // The first answer can still be to a question from before the alarm went out, so it is asked once more.
            if talk.alarm.canAskAgain { return reply(.readAlarm, .working) }
            let isTakenWithoutTime = talk.isAccepted == true && (answer == nil || answer == .unreadable)
            return reply(.wait, .notConfirmed(isTakenWithoutTime ? .acceptedWithoutTime : slot.doubtAboutAnswer))
        }
        // The user asked for it now, so it goes out also when this alarm was sent before.
        let isAskedFor = talk.reason == .tap && alarmSec > moment.nowSec
        if answer == nil {
            // The strap is asked first: it can hold this alarm already, or one of another app. A 5/MG cannot say the second.
            if isAskedFor, moment.strapKind == .whoop5 { return reply(.setAlarm(sec: alarmSec), .working) }
            if talk.alarm.canAskAgain { return reply(.readAlarm, .working) }
        }
        // The strap does not say what it holds. An alarm that it took is not sent a second time by itself. One that it never answered
        // may not have come, and one that it refused is owed: both go again.
        let isSilent = answer == nil || answer == .unreadable
        if isSilent, slot.sent?.alarmSec == alarmSec, slot.sent?.isAccepted == true, slot.isGone != true, !isAskedFor, !isOld {
            return reply(.wait, .notConfirmed(.acceptedWithoutTime))
        }
        // A strap that did not say what it holds can hold another app's. Silence can end, so it is asked again. An answer that nobody
        // can read stays one, and there the user has the word.
        if slot.isAllowed != true {
            if answer == nil { return reply(.wait, .notConfirmed(.noAnswer)) }
            if answer == .unreadable { return reply(.wait, .needsPermission) }
        }
        // It had this alarm and has none now. Somebody took it away, and only the user or a new morning puts one there again. When the
        // strap says so for the first time after its clock was set, the clock can have taken it. Then it goes out again.
        if answer == .nothing || (isSilent && slot.isGone == true), slot.wasHeldSec == alarmSec, !talk.hasLostPower,
           !isOld || slot.isGone == true {
            return reply(.wait, .notConfirmed(.strapHoldsNothing))
        }
        return reply(.setAlarm(sec: alarmSec), .working)
    }

    /// Switched off, or on for another strap: what Goose put on this one goes.
    private func nextWhileOff(_ moment: Moment) -> Next {
        func reply(_ step: Step, _ state: State) -> Next { Next(step: step, state: state, alarmSec: nil) }

        guard let alarmSec = slot.mayBuzz(at: moment.nowSec) else { return reply(.wait, wish.isOn ? .forAnotherStrap : .off) }
        if slot.isLeft == true { return reply(.wait, .leftOnStrap(sec: alarmSec)) }
        // As while the switch is on: the question can be answered before the strap is here.
        if moment.strapKind == .whoop5, slot.isAllowed != true { return reply(.wait, .clearQuestion(sec: alarmSec)) }
        let unsettled: State = slot.waitsForTheYes ? .clearQuestion(sec: alarmSec) : .maybeStillOnStrap(sec: alarmSec)
        guard moment.isReachable, let talk else { return reply(.wait, unsettled) }
        if talk.alarm.isAwaited { return reply(.wait, .working) }
        if !talk.hasCleared {
            // Another app can have put its own there since. A 5/MG cannot say so.
            let answer = talk.alarm.answer
            if moment.strapKind != .whoop5, answer == nil, talk.alarm.canAskAgain { return reply(.readAlarm, .working) }
            // A 4.0 that did not say what it holds is cleared no more blindly than it is set: silence is asked about again, and an answer
            // that nobody can read is the user's to decide about.
            if slot.isAllowed != true, answer == nil || answer == .unreadable { return reply(.wait, unsettled) }
            return reply(.clearAlarm, .working)
        }
        if talk.alarm.canAskAgain { return reply(.readAlarm, .working) }
        return reply(.wait, unsettled)
    }

    /// The clock's part of the conversation; nil once the strap's clock is right.
    private func nextForClock(_ talk: Talk, _ moment: Moment) -> (step: Step, state: State)? {
        if talk.clock.isAwaited { return (.wait, .working) }
        if talk.isClockStuck == true { return (.wait, .notConfirmed(.clockNotSet)) }
        guard let reading = talk.clock.answer else {
            if talk.clock.canAskAgain { return (.readClock, .working) }
            return (.wait, .notConfirmed(.clockNotRead))
        }
        let answer = ClockPolicy.answer(deviceClock: reading.strapSec, wallNow: reading.phoneSec, firstPaired: moment.firstPairedSec)
        if answer == .leave { return nil }
        let differenceSec = reading.phoneSec - reading.strapSec
        if talk.hasSetClock {
            // An alarm is set to the minute, so a clock that took the new time to within one is good enough for it.
            if abs(differenceSec) <= Self.sameAlarmWithinSec { return nil }
            // The first answer can still be to a question from before the clock was set, so it is asked once more.
            if talk.clock.canAskAgain { return (.readClock, .working) }
            return (.wait, .notConfirmed(.clockNotSet))
        }
        if case .askFirst = answer, !talk.mayChangeClock {
            return (.wait, .clockQuestion(strapSec: reading.strapSec, phoneSec: reading.phoneSec))
        }
        return (.setClock(differenceSec: differenceSec), .working)
    }

    // MARK: - The strap's answer to "which alarm do you hold"

    /// What the strap says it holds, from the body of its answer to command 67 (what follows the result code).
    ///
    /// A WHOOP 4.0 answers in 11 bytes on firmware 41.17.6.0: form, whether an alarm is stored, and its time from the third
    /// byte. Other forms put the time second or first, as the command that sets it does. No 5/MG has ever been seen to answer, so
    /// no time is read out of one. All that can be told is whether an answer it calls good carries the exact time of an alarm
    /// that Goose sent.
    public func held(in body: [UInt8], kind: DeviceFamily, isAccepted: Bool) -> Held {
        func sec(at i: Int) -> Int? {
            guard body.count >= i + 4 else { return nil }
            return Int(body[i]) | Int(body[i + 1]) << 8 | Int(body[i + 2]) << 16 | Int(body[i + 3]) << 24
        }
        if kind == .whoop5 {
            guard isAccepted else { return .unreadable }
            let said = Set(body.indices.compactMap { sec(at: $0) })
            return slot.ours.first { said.contains($0) }.map { .alarm(sec: $0) } ?? .unreadable
        }
        let isForm1 = body.first == 1
        if body.count == 11, isForm1, body[1] == 0 { return .nothing }
        let places = !isForm1 ? [0] : body.count == 11 ? [2] : [1, 0]
        let times = places.compactMap { sec(at: $0) }
        // An alarm is near: anything outside 2017 to 2100 is no time.
        if let alarmSec = times.first(where: { (1_500_000_000...4_102_444_800).contains($0) }) { return .alarm(sec: alarmSec) }
        return times.first == 0 ? .nothing : .unreadable
    }

    // MARK: - The next morning

    /// The alarm the strap should hold now. For `graceSec` after its time an alarm that is still on the strap stays the
    /// wanted one, so the next morning cannot replace it before it has buzzed.
    private func wantedAlarm(_ moment: Moment) -> Int {
        if let sentSec = slot.sent?.alarmSec, sentSec <= moment.nowSec,
           let mayBuzzSec = slot.mayBuzz(at: moment.nowSec), abs(mayBuzzSec - sentSec) <= Self.sameAlarmWithinSec,
           Self.nextAlarm(after: sentSec - 1, wish: wish, zone: moment.zone) == sentSec {
            return sentSec
        }
        return Self.nextAlarm(after: moment.nowSec, wish: wish, zone: moment.zone)
    }

    /// The first time after `afterSec` that a wall clock in `zone` shows a wake time, on a day that alarm goes off.
    public static func nextAlarm(after afterSec: Int, wish: Wish, zone: TimeZone) -> Int {
        wish.also.reduce(nextAlarm(after: afterSec, wake: wish.wake, zone: zone)) {
            min($0, nextAlarm(after: afterSec, wake: $1, zone: zone))
        }
    }

    private static func nextAlarm(after afterSec: Int, wake: Wake, zone: TimeZone) -> Int {
        let after = Date(timeIntervalSince1970: TimeInterval(afterSec))
        var date = LocalDayWindows(timeZone: zone, referenceInstant: after).localDate(of: after)
        while true {
            let day = weekday(of: date)
            if wake.days.isEmpty || wake.days.contains(day) {
                let alarmSec = instant(of: date, minute: wake.minuteByDay[day] ?? wake.minute, zone: zone)
                if alarmSec > afterSec { return alarmSec }
            }
            date = date.adding(days: 1)
        }
    }

    /// 1 for Sunday to 7 for Saturday. 1970-01-01, day 0, was a Thursday.
    private static func weekday(of date: LocalCalendarDate) -> Int {
        let day = (date.daysSinceEpoch + 4) % 7
        return (day < 0 ? day + 7 : day) + 1
    }

    /// When a wall clock in `zone` shows this minute of this date. Clocks that go back show some minutes twice: the
    /// first time counts. Clocks that go forward skip some: the alarm is then that much later, 03:30 for a skipped 02:30.
    /// The same answers as `PkZone.epochSec(ofLocalSeconds:)`, which sits in a package above this one.
    private static func instant(of date: LocalCalendarDate, minute: Int, zone: TimeZone) -> Int {
        let wallSec = date.daysSinceEpoch * 86_400 + minute * 60
        func offset(at sec: Int) -> Int { zone.secondsFromGMT(for: Date(timeIntervalSince1970: TimeInterval(sec))) }
        let before = wallSec - offset(at: wallSec - 86_400), after = wallSec - offset(at: wallSec + 86_400)
        for candidate in [before, after] where candidate + offset(at: candidate) == wallSec { return candidate }
        return before
    }
}
