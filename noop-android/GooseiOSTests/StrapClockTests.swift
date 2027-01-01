import Foundation
import Testing
import WhoopStore
@testable import GooseiOS

/// The iPhone sets a strap's clock only after the strap has said what it reads, and only as the core's rule allows.
@MainActor
struct StrapClockTests {
    private final class Strap { var asked = 0, set = 0; let id = UUID().uuidString }

    private func clock(_ strap: Strap, _ state: LiveState, firstPaired: Int? = nil) -> StrapClock {
        let clock = StrapClock(state: state) { _ in }
        clock.askStrap = { strap.asked += 1 }
        clock.setStrap = { strap.set += 1 }
        clock.strap = { [id = strap.id] in id }
        clock.firstPaired = { firstPaired }
        return clock
    }

    private func turns(until done: () -> Bool) async { for _ in 0..<200 where !done() { await Task.yield() } }

    @Test func nothingIsSetBeforeTheStrapHasSaidItsTime() async {
        let strap = Strap(), state = LiveState(), now = 1_800_000_000
        let clock = clock(strap, state)
        clock.ask()
        #expect(strap.asked == 1 && strap.set == 0 && !clock.isSettled)
        // 40 seconds off: set, and what the strap said first still dates its records.
        clock.heard(ClockRef(device: now - 40, wall: now))
        await turns { strap.set == 1 }
        #expect(strap.set == 1 && clock.reading?.device == now - 40)
        clock.heard(ClockRef(device: now - 40, wall: now))
        #expect(state.clockSet == nil, "an answer from before the set was taken for its confirmation")
        clock.heard(ClockRef(device: now + 1, wall: now + 1))
        #expect(state.clockSet?.differenceSec == 40 && clock.reading?.device == now - 40)
        clock.reset()
    }

    @Test func twoHoursOffIsTheUsersToDecideAndALostClockIsNot() async {
        let strap = Strap(), state = LiveState(), now = 1_800_000_000
        let asks = clock(strap, state, firstPaired: now - 86_400 * 100)
        asks.ask()
        asks.heard(ClockRef(device: now - 7_200, wall: now))
        await turns { state.clockQuestion != nil }
        #expect(state.clockQuestion == StrapClockQuestion(strapUnix: now - 7_200, phoneUnix: now) && strap.set == 0)
        asks.answerQuestion(set: false)
        #expect(state.clockQuestion == nil && strap.set == 0)
        asks.reset()
        asks.ask()
        asks.heard(ClockRef(device: 4_000_000, wall: now))
        await turns { strap.set == 1 }
        #expect(strap.set == 1 && state.clockQuestion == nil, "a clock that reads 1970 was asked about")
        asks.reset()
    }

    /// A strap 40 seconds off whose clock is not set has no time for the wrist alarm. It hears that once, and not the wrong time.
    @Test func aClockThatIsNotSetIsNoTimeForTheAlarm() async {
        let strap = Strap(), state = LiveState(), now = 1_800_000_000
        var told: [StrapClock.Outcome] = []
        let clock = clock(strap, state)
        clock.told = { told.append($0) }
        clock.maySet = { false }
        clock.ask()
        clock.heard(ClockRef(device: now - 40, wall: now))
        await turns { !told.isEmpty }
        for _ in 0..<50 { await Task.yield() }
        #expect(told == [.notSet] && strap.set == 0)
        clock.ask()
        clock.heard(ClockRef(device: now + 1, wall: now))
        await turns { told.count == 2 }
        #expect(told.last == .time(ClockRef(device: now + 1, wall: now), wasSet: false))
        clock.reset()
    }

    /// The answer to a question from before the last one is not read. One without a number, or with one nobody here gave, is.
    @Test func anAnswerToAnEarlierQuestionIsTold() {
        var questions = GooseStrapQuestions()
        questions.begin(.getClock)
        questions.sent(.getClock, number: 7); questions.sent(.getClock, number: 8)
        #expect(!questions.isPast(.getClock, number: 7) && !questions.isPast(.getClock, number: 8))
        questions.begin(.getClock)
        questions.sent(.getClock, number: 9)
        #expect(questions.isPast(.getClock, number: 7) && questions.isPast(.getClock, number: 8))
        #expect(![0, 9, 200, nil].contains { questions.isPast(.getClock, number: $0) })
        #expect(!questions.isPast(.getAlarmTime, number: 7))
        // 256 commands later the same number is given again.
        questions.begin(.getClock)
        questions.sent(.getClock, number: 7)
        #expect(!questions.isPast(.getClock, number: 7))
    }

    /// The wrist alarm needs the clock, and the user says yes on its page after a no on the strap's page. It is set once.
    @Test func aYesOnTheAlarmsPageTakesBackANo() async {
        let strap = Strap(), state = LiveState(), now = 1_800_000_000
        let clock = clock(strap, state, firstPaired: now - 86_400 * 100)
        clock.ask()
        clock.heard(ClockRef(device: now - 7_200, wall: now))
        await turns { state.clockQuestion != nil }
        clock.answerQuestion(set: false)
        clock.agree(toSetBy: 7_200)
        clock.agree(toSetBy: 7_200)
        await turns { strap.set > 0 }
        for _ in 0..<50 { await Task.yield() }
        #expect(strap.set == 1 && state.clockQuestion == nil)
        clock.reset()
    }
}

@MainActor
struct StrapClockAgreementTests {
    /// What the user agreed to outlasts a lost link. The clock is set when the history is here, and not before.
    @Test func anAgreementOutlastsTheLink() async {
        let state = LiveState(), id = UUID().uuidString, now = 1_800_000_000, days = 3 * 86_400
        var set = 0
        let clock = StrapClock(state: state) { _ in }
        clock.strap = { id }
        clock.setStrap = { set += 1 }
        clock.ask()
        clock.heard(ClockRef(device: now - days, wall: now))
        for _ in 0..<200 where state.clockQuestion == nil { await Task.yield() }
        clock.answerQuestion(set: true)
        #expect(state.clockNote == .waitsForHistory && set == 0)
        clock.reset()
        clock.ask()
        clock.heard(ClockRef(device: now - days, wall: now))
        for _ in 0..<200 where state.clockNote == nil { await Task.yield() }
        #expect(state.clockNote == .waitsForHistory && state.clockQuestion == nil && set == 0)
        clock.historyIsComplete()
        for _ in 0..<200 where set == 0 { await Task.yield() }
        clock.heard(ClockRef(device: now, wall: now))
        #expect(set == 1 && state.clockNote == nil && !StrapClockMemory.of(id).agreed)
        clock.reset()
    }
}

@MainActor
struct StrapStateTests {
    private func entry(_ id: String, peripheral: String?, _ status: DeviceStatus = .active) -> PairedDevice {
        PairedDevice(id: id, brand: "WHOOP", model: "WHOOP", nickname: nil, peripheralId: peripheral, sourceKind: .historyBLE,
                     capabilities: [], status: status, addedAt: 1, lastSeenAt: 1)
    }

    /// The entry every new store starts with is active and was never paired.
    @Test func onlyAnEntryThatTookOnAStrapIsPaired() {
        #expect(!GooseStrapLink.isPaired(entry("my-whoop", peripheral: nil)))
        #expect(GooseStrapLink.isPaired(entry("my-whoop", peripheral: "A")))
        #expect(!GooseStrapLink.isPaired(entry("whoop-b", peripheral: "B", .archived)))
    }

    /// A charge read on an earlier link does not stand beside "Connected", and one replayed from history is not the charge now.
    @Test func aChargeIsOfThisLinkOrNotShown() {
        let live = LiveState()
        live.connected = true
        live.historyReady = true
        live.setBattery(84)
        #expect(GooseStrapStatus.read(live).batteryPct == 84)
        live.setBattery(20, at: Int(Date().timeIntervalSince1970) - 7_200)
        #expect(GooseStrapStatus.read(live).batteryPct == 84 && live.batterySamples.count == 2)
        live.clearBiometrics()
        #expect(GooseStrapStatus.read(live).batteryPct == nil)
    }
}
