import XCTest
@testable import WhoopProtocol

/// A live event gets its time from the same function as a live heart rate. The strap also sends old events, and nothing in the
/// frame says which one is old, so an old one must not be taken for a wrong clock.
final class LiveEventTimeTests: XCTestCase {
    private let now = 1_790_000_000
    private let wristOff: UInt8 = 10

    private func le32(_ value: Int) -> [UInt8] { (0..<4).map { UInt8((value >> (8 * $0)) & 0xff) } }

    private func event(_ number: UInt8, saying unix: Int) -> ParsedFrame {
        parseFrame(frameFromPayload([0] + le32(unix), type: 48, seq: 1, cmd: number))
    }

    /// 51.3 % and 3,800 mV.
    private func batteryLevel(saying unix: Int) -> ParsedFrame {
        let level: [UInt8] = [0x01, 0x02, 0, 0, 0xd8, 0x0e]
        return parseFrame(frameFromPayload([0] + le32(unix) + [0, 0, 0, 0, 0] + level + [UInt8](repeating: 0, count: 11),
                                           type: 48, seq: 1, cmd: 3))
    }

    private func heartRate(saying unix: Int) -> ParsedFrame {
        parseFrame(frameFromPayload(Array(le32(unix).dropFirst()) + [0, 0, 68, 0], type: 40, seq: 1, cmd: UInt8(unix & 0xff)))
    }

    private func read(_ frames: [(ParsedFrame, at: Int)], _ clock: LiveClock = LiveClock()) -> Streams {
        var clock = clock
        return extractStreams(frames.map { $0.0 }, receivedAt: frames.map { $0.at }, clock: &clock, family: .whoop4)
    }

    func testAnEventAndItsBatteryLevelArePutRightWithTheHeartRateOfTheSameMoment() {
        for off in [3 * 86_400, -3 * 86_400, 5 * 3_600, -5 * 3_600, now - 31_000_000] {
            let streams = read([(heartRate(saying: now - off), at: now), (event(wristOff, saying: now - off), at: now),
                                (batteryLevel(saying: now - off + 1), at: now + 1)])
            XCTAssertEqual(streams.hr.map(\.ts), [now], "\(off)")
            XCTAssertEqual(streams.events.map(\.ts), [now, now + 1], "\(off)")
            XCTAssertEqual(streams.battery.map(\.ts), [now + 1], "\(off)")
            XCTAssertEqual(streams.events.map(\.strapTs), [now - off, now - off + 1], "it says that it was put right")
        }
    }

    func testTheHeartRateCanComeAfterTheEvent() {
        let streams = read([(event(wristOff, saying: now - 86_400), at: now), (heartRate(saying: now - 86_400 + 1), at: now + 1)])
        XCTAssertEqual(streams.events.map(\.ts), [now])
    }

    func testTheStrapsAnswerIsEnough() {
        XCTAssertEqual(read([(event(wristOff, saying: now - 7_200), at: now)], LiveClock(offset: 7_200)).events.map(\.ts), [now])
        // It happened two hours ago by a clock that is a day behind.
        let late = read([(event(wristOff, saying: now - 86_400 - 7_200), at: now)], LiveClock(offset: 86_400))
        XCTAssertEqual(late.events.map(\.ts), [now - 7_200])
    }

    func testARightClockLeavesAnEventAsItIsHoweverOld() {
        for age in [0, 30, 3_000, 9 * 3_600, 12 * 86_400] {
            let streams = read([(event(wristOff, saying: now - age), at: now), (heartRate(saying: now), at: now)])
            XCTAssertEqual(streams.events.map(\.ts), [now - age])
            XCTAssertEqual(streams.events.first?.payload, [:], "nothing was put right")
            XCTAssertEqual(streams.hr.map(\.ts), [now], "an old event says nothing about the clock")
        }
    }

    /// A strap that ran empty can answer with a clock from 1971 while its records say real dates.
    func testACorrectionThatLeadsIntoTheFutureIsNotTaken() {
        let clock = LiveClock(offset: now - 31_000_000)
        XCTAssertEqual(read([(event(wristOff, saying: now - 5), at: now)], clock).events.map(\.ts), [now - 5])
        XCTAssertEqual(read([(event(wristOff, saying: now - 9 * 3_600), at: now)], clock).events.map(\.ts), [now - 9 * 3_600])
    }

    /// Nothing is known of the clock, and the time cannot be. The event can be of this moment, or one from days ago that comes
    /// with the history. It is not stored as if it happened now; the heart rate is, because that one is always new.
    func testAnEventThatNothingCanDateIsLeftOut() {
        for says in [now + 86_400, 31_000_000] {
            let streams = read([(event(wristOff, saying: says), at: now), (batteryLevel(saying: says), at: now)])
            XCTAssertTrue(streams.events.isEmpty)
            XCTAssertTrue(streams.battery.isEmpty)
            XCTAssertEqual(streams.leftOutFrames.map(\.reason), [.impossibleDate, .impossibleDate])
            XCTAssertEqual(read([(heartRate(saying: says), at: now)]).hr.map(\.ts), [now])
        }
        // The strap's answer dates it, or a heart rate that came with it.
        XCTAssertEqual(read([(event(wristOff, saying: 31_000_000), at: now)], LiveClock(offset: now - 31_000_500)).events.map(\.ts), [now - 500])
        XCTAssertEqual(read([(event(wristOff, saying: 31_000_000), at: now), (heartRate(saying: 31_000_500), at: now)]).events.map(\.ts), [now - 500])
    }

    /// The same frame as a block of history reads it: the strap's answer puts it right, as on the live way.
    func testAnEventOfHistorySaysTooThatItWasPutRight() {
        func ofHistory(_ off: Int) -> [WhoopEvent] {
            extractHistoricalStreams([event(wristOff, saying: now - off - 600)], deviceClockRef: now - off, wallClockRef: now,
                                     wallNow: now).events
        }
        for off in [7_200, -7_200, 3 * 86_400, 3 * 86_400 + 77, now - 31_000_000] {
            XCTAssertEqual(ofHistory(off).map(\.ts), [now - 600], "\(off)")
            XCTAssertEqual(ofHistory(off).first?.strapTs, now - off - 600, "\(off)")
        }
        XCTAssertEqual(ofHistory(0).map(\.ts), [now - 600])
        XCTAssertNil(ofHistory(0).first?.strapTs)
        // A strap that ran empty answers with 1971 and still brings events with real dates.
        let real = extractHistoricalStreams([event(wristOff, saying: now - 600)], deviceClockRef: 31_000_000, wallClockRef: now, wallNow: now)
        XCTAssertEqual(real.events.map(\.ts), [now - 600])
    }
}
