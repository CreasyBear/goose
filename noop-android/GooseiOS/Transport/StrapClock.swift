import Foundation
import StrandCore
import WhoopProtocol
import WhoopStore

/// The strap's clock is more than an hour from the phone's, and it could be the right one. The user is shown both times and
/// decides (`BLEManager.answerClockQuestion`). Until then nothing is set.
public struct StrapClockQuestion: Equatable, Sendable {
    /// Both read at the same moment, in Unix seconds.
    public let strapUnix: Int, phoneUnix: Int

    var differenceSec: Int { phoneUnix - strapUnix }

    /// So far off, the core gives the records that are still on the strap their day by its old clock. Were it set before they are
    /// all here, the next connection would read a right clock, and they would stay on the wrong day.
    static func waitsForHistory(_ differenceSec: Int) -> Bool { abs(differenceSec) > histStaleClockThresholdSec }
}

/// When the app last set the clock of a strap, and by how much: above zero the strap was behind.
public struct StrapClockChange: Codable, Equatable, Sendable {
    public let atUnix: Int, differenceSec: Int

    private static func key(_ strap: String) -> String { "strap.clockSet.\(strap.lowercased())" }

    static func last(of strap: String, in defaults: UserDefaults = .standard) -> StrapClockChange? {
        defaults.data(forKey: key(strap)).flatMap { try? JSONDecoder().decode(StrapClockChange.self, from: $0) }
    }

    func keep(for strap: String, in defaults: UserDefaults = .standard) {
        if let data = try? JSONEncoder().encode(self) { defaults.set(data, forKey: Self.key(strap)) }
    }
}

/// What is on the page about a strap's clock while it is not as it should be.
public enum StrapClockNote: Equatable, Sendable {
    /// The user agreed. It is set as soon as the strap has handed over all its history.
    case waitsForHistory
    /// The strap was told, and still has its own time or did not answer.
    case notTaken
    /// The strap did not say what its clock reads.
    case notRead
}

/// What outlasts a connection: how far the strap's clock was off when it last said its time, and that the user agreed to set it.
struct StrapClockMemory: Codable, Equatable {
    var differenceSec: Int?
    var agreed = false

    private static func key(_ strap: String) -> String { "strap.clockMemory.\(strap.lowercased())" }

    static func of(_ strap: String?, in defaults: UserDefaults = .standard) -> StrapClockMemory {
        strap.flatMap { defaults.data(forKey: key($0)) }
            .flatMap { try? JSONDecoder().decode(StrapClockMemory.self, from: $0) } ?? StrapClockMemory()
    }

    func keep(for strap: String?, in defaults: UserDefaults = .standard) {
        if let strap, let data = try? JSONEncoder().encode(self) { defaults.set(data, forKey: Self.key(strap)) }
    }
}

/// The strap's clock on one connection: when it is asked for, what the strap said, and whether it is set. The core decides
/// (`ClockPolicy`, `BackfillContinuation.asksForClock`). Every command of this app that sets the clock leaves from `set`.
@MainActor
final class StrapClock {
    /// Seconds between two requests on one connection.
    static let secondsBetweenAsks = 4.0
    /// The strap answers in well under a second. After this long it is not going to.
    static let secondsToCheck = 10.0
    /// How often it is asked in that time.
    static let checks = 3

    /// What the strap said first on this connection. The history is read by it, also after the clock was set: the records were
    /// written before that.
    private(set) var reading: ClockRef?
    /// What it said last, for what comes from the strap now.
    private(set) var latest: ClockRef?
    /// The strap has said it, or was asked often enough. A sync waits for this. A strap that was more than a day off when it last
    /// said its time is waited for longer: its records would be stored on a wrong day, and until then it keeps them itself.
    var isSettled: Bool { reading != nil || (gaveUp && !wasFarOff) }
    private var wasFarOff: Bool { StrapClockMemory.of(strap()).differenceSec.map { abs($0) > histStaleClockThresholdSec } ?? false }

    /// `ask` and `set` send through these. `strap` names the one that is linked.
    var askStrap: () -> Void = {}
    var setStrap: () -> Void = {}
    var strap: () -> String? = { nil }
    /// When this strap was first paired, nil when nobody knows.
    var firstPaired: () async -> Int? = { nil }
    /// False while sample data shows: the real strap is left alone then.
    var maySet: () -> Bool = { true }
    /// Live readings that came before the clock is set are dated by the old one.
    var willSet: () async -> Void = {}
    /// The pair changed. `reading` and `latest` hold it.
    var changed: () -> Void = {}
    /// What came of a question, once nothing more is done about it here.
    enum Outcome: Equatable {
        /// The strap said this. It is right, or so far off that the user is to decide. `wasSet`: it was set just now, and read back.
        case time(ClockRef, wasSet: Bool)
        /// The strap has a wrong time, and it is not set: it would not take the new one, it may not be set now, or that waits for
        /// the history (`StrapClockNote`).
        case notSet
    }
    /// Whoever needs a right clock listens to this alone. Once for each question that was answered. An answer that comes while
    /// the clock is being set can be the old time, and says nothing.
    var told: (Outcome) -> Void = { _ in }
    /// The questions from before are not answered any more: a new one goes out, or the clock is set.
    var asksAnew: () -> Void = {}

    /// `deciding`: the strap answered, and the rule waits for the day of the pairing.
    private enum Phase { case idle, asked, deciding, checking(StrapClockChange) }
    private var phase = Phase.idle
    /// From the decision to set it until the strap has said its new time, or has not.
    private(set) var isSetting = false
    /// The strap answered, and `told` follows.
    var isActing: Bool { if case .deciding = phase { true } else { isSetting } }
    private var timesAsked = 0
    private(set) var gaveUp = false
    /// The strap was told once on this connection and kept its time.
    private var refuses = false
    private var declined = false
    /// The user agreed, and the strap still holds records that were written by its old clock, which is off by this much.
    private var waiting: Int?
    /// What the strap said after it was told a new time, when that was still its old one.
    private var kept: ClockRef?
    private var link = 0
    private var task: Task<Void, Never>?

    private let state: LiveState
    private let log: (String) -> Void

    init(state: LiveState, log: @escaping (String) -> Void) {
        self.state = state
        self.log = log
    }

    deinit { task?.cancel() }

    /// Nothing one connection learned is good for the next.
    func reset() {
        link += 1
        task?.cancel()
        task = nil
        reading = nil
        latest = nil
        phase = .idle
        isSetting = false
        timesAsked = 0
        gaveUp = false
        waiting = nil
        kept = nil
        refuses = false
        declined = false
        state.clockQuestion = nil
        state.clockNote = nil
    }

    /// The link is ready. The strap is asked until it answers, or as often as the core allows.
    func begin() {
        guard task == nil else { return }
        state.clockSet = strap().flatMap { StrapClockChange.last(of: $0) }
        let link = link
        task = Task { [weak self] in
            while let self, self.link == link, self.reading == nil,
                  BackfillContinuation.asksForClock(isRead: false, timesAsked: self.timesAsked) {
                self.ask()
                try? await Task.sleep(for: .seconds(Self.secondsBetweenAsks))
                if Task.isCancelled { return }
            }
            guard let self, self.link == link, self.reading == nil else { return }
            self.gaveUp = true
            self.state.clockNote = .notRead
            self.log("Clock: the strap did not say what its clock reads; "
                + (self.isSettled ? "its records keep the times they have"
                                  : "it was more than a day off, so its history waits until it says it"))
        }
    }

    /// Asks once more, for a check in the middle of a connection. The answer goes through the same rule, and `told` hears it.
    /// When an answer is being acted on already, that one is told.
    func ask() {
        if isSetting { return }
        if case .deciding = phase { return }
        phase = .asked
        timesAsked += 1
        asksAnew()
        askStrap()
    }

    /// Something waits for the strap's time, and the first requests were not answered.
    func askIfUnread() { if gaveUp, reading == nil { ask() } }

    /// The strap's answer to a request. A WHOOP 4.0 is asked in two forms and may answer both, so an answer from before the
    /// clock was set can still come after it, and the same clock reads a second more or less each time: only one that is at least
    /// half as far off says that the strap took it.
    func heard(_ ref: ClockRef) {
        if case .checking(let change) = phase {
            guard abs(ref.wall - ref.device) * 2 <= abs(change.differenceSec) else {
                kept = ref
                return
            }
            phase = .idle
            isSetting = false
            latest = ref
            remember(ref)
            state.clockSet = change
            state.clockNote = nil
            if let strap = strap() { change.keep(for: strap) }
            log("Clock: set, by \(change.differenceSec) s")
            changed()
            return told(.time(ref, wasSet: true))
        }
        latest = ref
        remember(ref)
        if state.clockNote == .notRead { state.clockNote = nil }
        if reading == nil {
            reading = ref
            log("Clock: the strap reads \(ref.device), the phone \(ref.wall)")
        }
        changed()
        guard case .asked = phase else { return }
        phase = .deciding
        let link = link
        Task { [weak self] in
            guard let self else { return }
            let paired = await self.firstPaired()
            // The other form of the question can have been answered meanwhile.
            guard self.link == link, case .deciding = self.phase, let ref = self.latest else { return }
            self.phase = .idle
            self.follow(ClockPolicy.answer(deviceClock: ref.device, wallNow: ref.wall, firstPaired: paired), ref)
        }
    }

    /// An agreement stands until the clock is right, over any number of connections.
    private func remember(_ ref: ClockRef) {
        let difference = ref.wall - ref.device
        var memory = StrapClockMemory.of(strap())
        memory.differenceSec = difference
        if abs(difference) <= ClockPolicy.isAskedAboveSec { memory.agreed = false }
        memory.keep(for: strap())
    }

    private func follow(_ answer: ClockAnswer, _ ref: ClockRef) {
        switch answer {
        case .notRead, .leave:
            state.clockQuestion = nil
            state.clockNote = nil
            told(.time(ref, wasSet: false))
        case .set(let difference): set(difference)
        case .askFirst(let difference):
            if StrapClockMemory.of(strap()).agreed { return setAsAgreed(difference) }
            told(.time(ref, wasSet: false))
            guard !declined else { return }
            state.clockQuestion = StrapClockQuestion(strapUnix: ref.device, phoneUnix: ref.wall)
            log("Clock: the strap is \(difference) s off, and is not set before the user agrees")
        }
    }

    /// The user's answer. A no stands for this connection.
    func answerQuestion(set agrees: Bool) {
        guard let question = state.clockQuestion else { return }
        state.clockQuestion = nil
        guard agrees else {
            declined = true
            return log("Clock: left as it is, by the user")
        }
        agree(toSetBy: question.differenceSec)
    }

    /// The user's yes, here or on the page of the wrist alarm. It also takes back a no of this connection.
    func agree(toSetBy differenceSec: Int) {
        state.clockQuestion = nil
        declined = false
        var memory = StrapClockMemory.of(strap())
        memory.agreed = true
        memory.keep(for: strap())
        setAsAgreed(differenceSec)
    }

    private func setAsAgreed(_ difference: Int) {
        guard StrapClockQuestion.waitsForHistory(difference) else { return set(difference) }
        waiting = difference
        if !refuses { state.clockNote = .waitsForHistory }
        log("Clock: the user agreed; it is set once the strap has handed over its history")
        told(.notSet)
    }

    /// The strap has handed over everything, and was told so.
    func historyIsComplete() {
        guard let difference = waiting else { return }
        waiting = nil
        state.clockNote = nil
        set(difference)
    }

    /// The one place that sets it. Two things can want it at once. It is set for both.
    private func set(_ difference: Int) {
        guard !isSetting else { return }
        guard !refuses, maySet() else { return told(.notSet) }
        isSetting = true
        Task { await setNow(difference) }
    }

    /// Whether it worked is read back from the strap, and only then written down.
    private func setNow(_ difference: Int) async {
        let link = link
        await willSet()
        guard self.link == link else { return }
        guard maySet() else {
            isSetting = false
            return told(.notSet)
        }
        let before = latest
        latest = nil
        kept = nil
        phase = .checking(StrapClockChange(atUnix: Int(state.sessionClock.snapshot().epochSeconds), differenceSec: difference))
        log("Clock: setting it, it is \(difference) s off")
        asksAnew()
        setStrap()
        changed()
        for _ in 0..<Self.checks {
            askStrap()
            try? await Task.sleep(for: .seconds(Self.secondsToCheck / Double(Self.checks)))
            guard self.link == link, case .checking = phase else { return }
        }
        phase = .idle
        isSetting = false
        refuses = true
        // Live readings are dated by the time that the strap still has.
        latest = kept ?? before
        state.clockNote = .notTaken
        log("Clock: the strap \(kept == nil ? "did not say that it took it" : "kept its own time"), and is not told again on this connection")
        changed()
        told(.notSet)
    }
}
