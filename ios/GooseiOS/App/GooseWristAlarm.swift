import Foundation
import GooseBiohack
import Observation
import StrandCore
import WhoopProtocol
import WhoopStore

/// The link an alarm is written over (`BleGattTransport`).
@MainActor
protocol GooseWristAlarmLink: AnyObject {
    /// The strap's identity on this phone while an alarm command would reach it, and nil otherwise.
    var alarmStrapId: String? { get }
    var alarmStrapKind: DeviceFamily { get }
    /// An answer about the clock came, and `heard(.clock)` follows. Setting the clock takes a few seconds.
    var isActingOnClock: Bool { get }
    /// Why the strap's clock is not as it should be.
    var clockNote: StrapClockNote? { get }
    /// False when it did not leave the phone.
    func writeAlarm(_ step: StrapAlarm.Step) -> Bool
    /// The user agreed that the strap's clock is set to the phone's.
    func agreeToSetClock()
    /// When this strap was first paired, nil when nobody knows.
    func firstPaired() async -> Int?
}

/// The owner's one wake time and one switch, the strap they were set for, and what the strap says about them.
///
/// `StrapAlarm` decides, and there is no rule in here: this keeps the settings, tells the core what happened, has the link do
/// what the core says, and passes the answers back. The Sleep planner reads `state` and calls the taps.
@MainActor
@Observable
final class GooseWristAlarm {
    static let shared = GooseWristAlarm()

    /// The question before an alarm of Goose's is cleared on a strap that cannot say what it holds, when nobody was asked before
    /// (`State.clearQuestion`). Yes is `allow()`, no is `leave()`. A tap beside it is no answer.
    enum ClearPermission {
        static let title = "Clear the alarm on this strap?"
        static let message = "The strap holds one alarm and cannot say whose it is. Goose clears what is there, also one from the "
            + "WHOOP app. From then on Goose sets and clears it here without asking."
        static let clear = "Clear alarm"
        static let leave = "Leave it"
    }

    /// The question before the first alarm on a strap that cannot say what it holds (`State.needsPermission`). It stands on the
    /// page until it is answered.
    enum Permission {
        static let title = "Set an alarm on this strap?"
        static let message = "The strap holds one alarm and cannot say whose it is. Goose's takes the place of any other, such as "
            + "one from the WHOOP app. Turning it off here clears what is there. Goose asks once for this strap."
        static let allow = "Set alarm"
        static let cancel = "Keep off"
    }

    /// What the strap answered, read from an intact frame.
    enum Answer {
        /// Only from `StrapClock`, once it is done with the answer.
        case clock(StrapClock.Outcome)
        case held(StrapAlarm.Held)
        /// Whether the strap accepted the alarm, or the clear. Only a WHOOP 5/MG says so in a way that is understood.
        case setResult(Bool)
        case clearResult(Bool)
    }

    private enum Key {
        static let isOn = "goose.wristAlarm.on"
        static let strapId = "goose.wristAlarm.strap"
        /// The Sleep planner's saved wake time, from before there was an alarm.
        static let wakeMinute = "goose.sleepPlanner.wakeMinutes"
        static let slots = "goose.wristAlarm.straps"
        static let lastStrapId = "goose.wristAlarm.lastStrap"
    }

    private static let answerTimeout: Duration = .seconds(4)

    // MARK: - What the page shows

    private(set) var state: StrapAlarm.State = .off
    /// The same with all that the formatter has words for (`GooseFormatter.strapAlarm`).
    var said: GooseStrapAlarm {
        GooseStrapAlarm(state: state.said, alarmSec: alarmSec.map(Int64.init), mayRingSec: alarm.mayRing(at: nowSec).map(Int64.init),
                        sentAtSec: lastSent.map { Int64($0.atSec) }, isReachable: link?.alarmStrapId == strapInHand && link != nil,
                        isTriedAgain: isTriedAgain, isOneWithoutStrap: waitsForItsStrap)
    }
    /// The next instant the strap should buzz; nil while the switch is off.
    private(set) var alarmSec: Int?
    /// The strap that `state` is about. Empty while there was none yet.
    var strapInHand: String { alarm.slot.strapId }
    var isOn: Bool { setting.isOn }
    /// Minutes after midnight on the phone's wall clock.
    var wakeMinute: Int { setting.wakeMinute }
    /// The alarm is on, and it was set for another strap than the one in hand. `state` speaks of the one in hand.
    var isForAnotherStrap: Bool { state == .forAnotherStrap }
    /// The alarm is on, and the owner has not said for which strap. It is sent to none until `turn(on:for:)` or `setWake` names one.
    var waitsForItsStrap: Bool { state == .forNoStrapYet }
    /// The last alarm sent to this strap: when, and whether a tap, a strap that came back or the next morning sent it.
    var lastSent: StrapAlarm.Slot.Sent? { alarm.slot.sent }
    /// The last time this strap's clock was set, for whatever reason, and by how much. Kept once the strap has said the new time.
    var lastClockSet: StrapClockChange? { StrapClockChange.last(of: alarm.slot.strapId, in: defaults) }
    /// The owner's yes for this strap, which cannot say what it holds. The transport asks for it again before it writes one.
    var isAllowed: Bool { alarm.slot.isAllowed == true }
    /// What did not get through is tried again by itself.
    private(set) var isTriedAgain = false

    /// What the owner chose. `strapId` is the strap in hand when the switch was turned on: the linked one, or else the one that
    /// was chosen last, or else the last one that was linked. Another time leaves it (but see `setWake`). It is empty when there was no strap at
    /// all, and for an alarm of a build that did not keep it. Nobody fills it in for the owner: the core sends such an alarm to no strap.
    private struct Setting: Equatable {
        var isOn: Bool, wakeMinute: Int, strapId: String

        /// With the strap it is for. The core says what that means for another one.
        var wish: StrapAlarm.Wish {
            StrapAlarm.Wish(isOn: isOn, wakeMinute: wakeMinute, strapId: strapId.isEmpty ? nil : strapId)
        }
    }

    private var setting: Setting
    private var alarm: StrapAlarm
    /// When the alarm is looked at again without a tap or a word of the strap: a morning passed, or something is tried again.
    @ObservationIgnored private var lookAgainSec: Int?

    @ObservationIgnored private weak var link: (any GooseWristAlarmLink)?
    @ObservationIgnored private var firstPairedSec: Int?
    @ObservationIgnored private var savedSlot: StrapAlarm.Slot
    @ObservationIgnored private var answerWait: Task<Void, Never>?
    @ObservationIgnored private var lookWait: Task<Void, Never>?
    @ObservationIgnored private var linkRevision: UInt64 = 0
    @ObservationIgnored private var waitsForClock = false
    /// Something changed in the middle of a conversation with the strap. It is looked at when that is over.
    @ObservationIgnored private var looksAgain = false

    @ObservationIgnored private let defaults: UserDefaults
    @ObservationIgnored private let capture: () -> GooseClock.Snapshot
    /// False while sample data shows or a backup is put back: the real strap is left alone then.
    @ObservationIgnored private let mayWrite: @MainActor () -> Bool
    @ObservationIgnored private let rememberedKind: @MainActor () -> DeviceFamily?

    init(defaults: UserDefaults = .standard,
         now: (() -> Date)? = nil, zone: (() -> TimeZone)? = nil,
         clock: GooseClock = .live(),
         mayWrite: @escaping @MainActor () -> Bool = { GooseInSample.files == .users && GooseWriterAdmission.shared.acceptsLiveWork },
         rememberedKind: @escaping @MainActor () -> DeviceFamily? = {
             GooseStrapLink.hasPairedStrap ? WhoopModel.persisted.deviceFamily : nil
         }) {
        self.defaults = defaults
        capture = {
            guard now != nil || zone != nil else { return clock.snapshot() }
            let instant = now?() ?? clock.commitInstant()
            return GooseClock.fixed(instant: instant, zone: zone?() ?? GooseClock.defaultHostZone(at: instant)).snapshot()
        }
        self.mayWrite = mayWrite
        self.rememberedKind = rememberedKind
        let slot = Self.slot(of: defaults.string(forKey: Key.lastStrapId) ?? "", in: defaults)
        let setting = Self.setting(in: defaults)
        savedSlot = slot
        self.setting = setting
        alarm = StrapAlarm(wish: setting.wish, slot: slot)
        advance()
        NotificationCenter.default.addObserver(forName: .NSSystemTimeZoneDidChange, object: nil, queue: .main) { [weak self] _ in
            MainActor.assumeIsolated { self?.lookAgain() }
        }
    }

    /// `state` in a sentence, and nil while there is nothing to say. It goes when the formatter's `strapAlarm`, which has the words
    /// of the system owner for both phones, is in this tree.
    var words: String? {
        let time = capture()
        func at(_ sec: Int) -> String { GooseFormat.dayClock(Int64(sec), time.zone, today: time.calendarDate) }
        let words: String
        switch state {
        case .off: return nil
        case .working: words = "Waiting for the strap's answer."
        case .set(let sec): words = "The strap has the alarm for \(at(sec))."
        case .strapAway(let holds):
            words = holds.map { "The strap is not connected. It last said that it has an alarm for \(at($0))." }
                ?? "Not on the strap yet. The strap is not connected."
        case .needsPermission:
            words = "This strap has room for one alarm, and cannot say whether another app has put one there. No alarm is sent until you allow it."
        case .clockQuestion:
            words = "The strap's clock is more than an hour off. No alarm is sent until you say whether Goose may set it."
        case .maybeStillOnStrap(let sec):
            words = "Switched off here. The strap has not said that its alarm for \(at(sec)) is gone, so it can still buzz."
        case .clearQuestion(let sec), .leftOnStrap(let sec): words = "Goose has to ask you before it clears \(at(sec)). It can still buzz."
        case .forAnotherStrap: words = "Set for another strap. Set the wake time again to have it on this one."
        case .forNoStrapYet:
            words = "The alarm waits, because Goose does not know which strap it is for. Set the wake time again to have it on this one."
        case .notConfirmed(let doubt):
            switch doubt {
            case .strapHolds(let sec): words = "The strap still has the alarm for \(at(sec)), and not the new one."
            case .anotherAlarm(let sec):
                words = "Another app's alarm is on the strap, for \(at(sec)). Goose leaves it there and sends none. Only that app can take it away."
            case .strapHoldsNothing:
                words = isTriedAgain ? "The alarm is not on the strap yet." : "The strap no longer has the alarm. Set the wake time again to send it."
            case .refused: words = "The strap did not take the alarm."
            case .acceptedWithoutTime: words = "The strap took the alarm, and cannot say what it holds now."
            case .answerNotReadable: words = "Goose cannot read what the strap says about its alarm."
            case .noAnswer: words = "The strap did not answer, so nobody knows yet whether the alarm is on it."
            case .clockNotRead, .clockNotSet:
                switch link?.clockNote {
                case .waitsForHistory: words = "The strap's clock is set once its history is on this phone. Until then no alarm is sent."
                case .notTaken: words = "The strap did not take the right time, so no alarm is sent."
                case .notRead, nil:
                    words = doubt == .clockNotRead ? "The strap did not say what its clock reads, so no alarm is sent."
                        : "The strap did not take the right time, so no alarm is sent."
                }
            }
        }
        return isTriedAgain ? words + " Goose tries again by itself." : words
    }

    // MARK: - The owner's taps

    // Another strap can link between the moment the page was drawn and the tap. So a tap that is about a strap names the one the
    // page showed (`strapInHand`), and counts for no other.

    /// Turned on, it is for the strap that the page showed, also when it was on for another one.
    func turn(on: Bool, for shown: String) { change(isOn: on, wakeMinute: wakeMinute, strapId: on ? shown : setting.strapId) }

    /// Called once a time is chosen, not while a dial still turns: with the switch on, each call writes to the strap. The same time
    /// once more sends it again. The strap it is for stays the same, except when the page says that it is for another one, or for none
    /// yet: then this is how the user has it on the one in hand.
    func setWake(minute: Int, for shown: String) {
        let isBroughtHere = (isForAnotherStrap || waitsForItsStrap) && shown == strapInHand
        change(isOn: isOn, wakeMinute: minute, strapId: isBroughtHere ? shown : setting.strapId)
    }

    /// The yes for a strap that cannot say what it holds. It is asked for once, for setting and for clearing.
    func allow(for shown: String) {
        guard mayWrite(), shown == strapInHand else { return }
        alarm.allow()
        advance()
    }

    /// "Leave it" on the question whether Goose's alarm is cleared there. Nothing is sent.
    func leave(for shown: String) {
        guard mayWrite(), shown == strapInHand else { return }
        alarm.leave(atSec: nowSec)
        advance()
    }

    /// "Keep off" on the question before the first alarm. Nothing was written, so the switch goes back off.
    func decline() { change(isOn: false, wakeMinute: wakeMinute, strapId: setting.strapId) }

    /// The owner agreed that the strap's clock, more than an hour off, is set to the phone's.
    func setStrapClock(for shown: String) {
        guard mayWrite(), shown == strapInHand else { return }
        link?.agreeToSetClock()
        alarm.allowClockChange()
        advance()
    }

    private func change(isOn: Bool, wakeMinute: Int, strapId: String) {
        let next = Setting(isOn: isOn, wakeMinute: StrapAlarm.Wish(isOn: isOn, wakeMinute: wakeMinute).wakeMinute, strapId: strapId)
        // The same once more is a wish to send it again. Off once more is none.
        guard mayWrite(), next != setting || isOn else { return }
        keep(next)
        alarm.change(to: next.wish)
        advance()
    }

    // MARK: - The strap

    /// The strap came back and is ready for commands. With the switch off and nothing left to clear, nothing is sent.
    /// It goes by what is stored: this link can be another strap, or the first one since the phone was unlocked.
    func linkSettled(_ link: any GooseWristAlarmLink) {
        guard mayWrite(), let strapId = link.alarmStrapId else { return }
        linkRevision &+= 1
        let revision = linkRevision
        answerWait?.cancel()
        waitsForClock = false
        self.link = link
        firstPairedSec = nil
        setting = Self.setting(in: defaults)
        take(strapId)
        defaults.set(strapId, forKey: Key.lastStrapId)
        // The page speaks of this strap from now on, and not only once its pairing was looked up.
        advance()
        Task {
            let pairedSec = await link.firstPaired()
            guard revision == linkRevision, self.link === link, link.alarmStrapId == strapId, mayWrite() else { return }
            firstPairedSec = pairedSec
            alarm.begin(.reconnect)
            advance()
        }
    }

    /// This strap is the one in hand now, with what it was last sent and last said.
    private func take(_ strapId: String) {
        savedSlot = Self.slot(of: strapId, in: defaults)
        alarm = StrapAlarm(wish: setting.wish, slot: savedSlot)
    }

    /// The owner chose another strap. It is the one in hand from then on, also before it links.
    func strapChosen(_ strapId: String) {
        guard strapId != alarm.slot.strapId else { return }
        linkLost()
        take(strapId)
        advance()
    }

    /// The owner took this strap out of the list of devices. The yes for it goes, so it is asked about again when it is paired again. What
    /// Goose put on it stays known, and an alarm that was set for it is for no other strap.
    func strapForgotten(_ strapId: String) {
        guard strapId.caseInsensitiveCompare(alarm.slot.strapId) == .orderedSame else {
            var slots = Self.slots(in: defaults)
            guard let key = slots.keys.first(where: { $0.caseInsensitiveCompare(strapId) == .orderedSame }), let slot = slots[key] else { return }
            var other = StrapAlarm(wish: setting.wish, slot: slot)
            other.forget()
            slots[key] = other.slot
            return Self.keep(slots, in: defaults)
        }
        linkLost()
        alarm.forget()
        saveSlot()
        // None is in hand from now on.
        defaults.removeObject(forKey: Key.lastStrapId)
        take("")
        advance()
    }

    /// Something the alarm rests on changed while the strap stayed linked: the phone went to another time zone, the strap's clock
    /// was set, sample data went, or `lookAgainSec` came. The core decides whether the strap is owed anything.
    func lookAgain() {
        if link != nil {
            if state == .working { looksAgain = true } else { alarm.look(moment) }
        }
        advance()
    }

    func linkLost() {
        linkRevision &+= 1
        answerWait?.cancel()
        link = nil
        waitsForClock = false
        looksAgain = false
        alarm.linkLost()
        advance()
    }

    /// Bluetooth says that the strap did not get the last alarm, or the last clear. It does so before the strap can answer.
    func writeFailed() {
        guard mayWrite(), link?.alarmStrapId == strapInHand else { return }
        alarm.didNotGoOut(atSec: nowSec)
        advance()
    }

    /// The strap says by itself that its alarm was set or cleared. The core knows whether that was Goose. When it was not, the alarm
    /// there is somebody else's from now on, also one for the same minute.
    func strapChangedAlarm(isSet: Bool) {
        guard mayWrite(), link?.alarmStrapId == strapInHand else { return }
        alarm.heardOfAChange(isSet: isSet, atSec: nowSec)
        advance()
    }

    /// The strap's answer to "which alarm do you hold": what follows the result code.
    @discardableResult
    func heardAlarm(body: [UInt8], kind: DeviceFamily, isAccepted: Bool) -> StrapAlarm.Held {
        let held = alarm.held(in: body, kind: kind, isAccepted: isAccepted)
        heard(.held(held))
        return held
    }

    func heard(_ answer: Answer) {
        guard mayWrite(), link?.alarmStrapId == strapInHand else { return }
        switch answer {
        case .clock(.notSet):
            guard waitsForClock else { return }
            waitsForClock = false
            alarm.heardClockNotSet()
        case .clock(.time(let ref, let wasSet)):
            // Nobody waits for it: it was set for another reason, and the alarm on the strap rests on it.
            if wasSet, !waitsForClock { return lookAgain() }
            waitsForClock = false
            alarm.heardClock(strapSec: ref.device, atSec: ref.wall)
        case .held(let held): alarm.heardAlarm(held, atSec: nowSec)
        case .setResult(let isAccepted): alarm.heardSetResult(isAccepted: isAccepted)
        case .clearResult(let isAccepted): if isAccepted { alarm.heardClearAccepted(atSec: nowSec) }
        }
        advance()
    }

    // MARK: - Carrying it out

    private var nowSec: Int { Int(capture().epochSeconds) }

    private var moment: StrapAlarm.Moment {
        let time = capture()
        return StrapAlarm.Moment(nowSec: Int(time.epochSeconds), zone: time.zone, strapKind: link?.alarmStrapKind ?? rememberedKind(),
                          isReachable: mayWrite() && link?.alarmStrapId == alarm.slot.strapId,
                          firstPairedSec: firstPairedSec, clockSetSec: lastClockSet?.atUnix)
    }

    private func advance() {
        while true {
            let next = alarm.next(moment)
            if state != next.state { state = next.state }
            if alarmSec != next.alarmSec { alarmSec = next.alarmSec }
            if isTriedAgain != next.isTriedAgain { isTriedAgain = next.isTriedAgain }
            lookAgainSec = next.lookAgainSec
            guard next.step != .wait, let link else {
                if next.state != .working {
                    answerWait?.cancel()
                    if looksAgain {
                        looksAgain = false
                        alarm.look(moment)
                        continue
                    }
                }
                break
            }
            guard mayWrite(), link.alarmStrapId == strapInHand else { break }
            let isOut = link.writeAlarm(next.step)
            alarm.wrote(next.step, atSec: nowSec)
            if !isOut, next.step != .readClock, next.step != .readAlarm {
                alarm.didNotGoOut(atSec: nowSec)
                continue
            }
            if next.step == .readClock || next.step == .readAlarm {
                waitsForClock = next.step == .readClock
                waitForAnswer()
                break
            }
        }
        saveSlot()
        waitToLookAgain()
    }

    private func waitForAnswer() {
        answerWait?.cancel()
        answerWait = Task { [weak self] in
            repeat { try? await Task.sleep(for: Self.answerTimeout) }
            while !Task.isCancelled && self?.waitsForClock == true && self?.link?.isActingOnClock == true
            guard let self, !Task.isCancelled, self.mayWrite(), self.link?.alarmStrapId == self.strapInHand else { return }
            self.waitsForClock = false
            self.alarm.heardNothing()
            self.advance()
        }
    }

    /// The strap holds one alarm for one instant, so it needs the next morning once that has passed. This goes by the time
    /// and not by the strap's event 57: that comes while the strap still buzzes, and a sync can swallow it.
    private func waitToLookAgain() {
        lookWait?.cancel()
        guard link != nil, let lookAgainSec else { return }
        let waitSec = max(1, lookAgainSec - nowSec)
        lookWait = Task { [weak self] in
            try? await Task.sleep(for: .seconds(waitSec))
            guard let self, !Task.isCancelled else { return }
            self.lookAgain()
        }
    }

    // MARK: - What is kept

    /// The wake time the user chose in the sleep planner, or by turning the alarm on. Nil while nobody did: 07:00 is then only what
    /// the planner starts with, and no plan.
    nonisolated static func chosenWakeMinute(in defaults: UserDefaults = .standard) -> Int? {
        defaults.object(forKey: Key.wakeMinute) as? Int
    }

    private static func setting(in defaults: UserDefaults) -> Setting {
        Setting(isOn: defaults.bool(forKey: Key.isOn), wakeMinute: defaults.object(forKey: Key.wakeMinute) as? Int ?? 7 * 60,
                strapId: defaults.string(forKey: Key.strapId) ?? "")
    }

    private func keep(_ next: Setting) {
        setting = next
        defaults.set(next.strapId, forKey: Key.strapId)
        defaults.set(next.wakeMinute, forKey: Key.wakeMinute)
        defaults.set(next.isOn, forKey: Key.isOn)
    }

    private static func slots(in defaults: UserDefaults) -> [String: StrapAlarm.Slot] {
        defaults.data(forKey: Key.slots)
            .flatMap { try? JSONDecoder().decode([String: StrapAlarm.Slot].self, from: $0) } ?? [:]
    }

    private static func slot(of strapId: String, in defaults: UserDefaults) -> StrapAlarm.Slot {
        slots(in: defaults)[strapId] ?? StrapAlarm.Slot(strapId: strapId)
    }

    private func saveSlot() {
        guard alarm.slot != savedSlot, !alarm.slot.strapId.isEmpty else { return }
        var slots = Self.slots(in: defaults)
        slots[alarm.slot.strapId] = alarm.slot
        Self.keep(slots, in: defaults)
        savedSlot = alarm.slot
    }

    private static func keep(_ slots: [String: StrapAlarm.Slot], in defaults: UserDefaults) {
        guard let data = try? JSONEncoder().encode(slots) else { return }
        defaults.set(data, forKey: Key.slots)
    }
}

// MARK: - The core's states by the names of the formatter

private extension StrapAlarm.State {
    var said: GooseStrapAlarm.State {
        switch self {
        case .off: .off
        case .working: .working
        case .set(let sec): .set(sec: Int64(sec))
        case .notConfirmed(let doubt): .notConfirmed(doubt.said)
        case .strapAway(let holds): .strapAway(holds: holds.map(Int64.init))
        case .needsPermission: .needsPermission
        case .clockQuestion(let strapSec, let phoneSec): .clockQuestion(strapSec: Int64(strapSec), phoneSec: Int64(phoneSec))
        case .maybeStillOnStrap(let sec): .maybeStillOnStrap(sec: Int64(sec))
        case .clearQuestion(let sec): .clearQuestion(sec: Int64(sec))
        case .leftOnStrap(let sec): .leftOnStrap(sec: Int64(sec))
        case .forAnotherStrap: .forAnotherStrap
        case .forNoStrapYet: .forNoStrapYet
        }
    }
}

private extension StrapAlarm.Doubt {
    var said: GooseStrapAlarm.Doubt {
        switch self {
        case .strapHolds(let sec): .strapHolds(sec: Int64(sec))
        case .anotherAlarm(let sec): .anotherAlarm(sec: Int64(sec))
        case .strapHoldsNothing: .strapHoldsNothing
        case .refused: .refused
        case .acceptedWithoutTime: .acceptedWithoutTime
        case .answerNotReadable: .answerNotReadable
        case .noAnswer: .noAnswer
        case .clockNotRead: .clockNotRead
        case .clockNotSet: .clockNotSet
        }
    }
}
