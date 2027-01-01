import XCTest
@testable import WhoopProtocol

/// What the answers of a strap's clock say about the time of its records. The strap ran empty, was set, or runs slow.
final class StrapTimesTests: XCTestCase {
    private let now = 1_800_000_000
    private let day = 86_400

    private func times(_ said: (Int, Int)...) -> StrapTimes {
        StrapTimes(said.map { StrapTimes.Reading(device: $0.0, wall: $0.1) })
    }

    func testAClockThatIsRightLeavesEverythingAsItIs() {
        let right = times((now - day, now - day), (now, now))
        for sec in [now - 40 * day, now - 5] {
            let time = right.time(of: sec, readAt: now)
            XCTAssertEqual(time?.record, sec)
            XCTAssertEqual(time?.event, sec)
        }
        XCTAssertNil(right.time(of: 5_000, readAt: now), "no answer explains 1970")
        XCTAssertNil(StrapTimes().time(of: now, readAt: now))
    }

    /// It ran empty, began in 1970, was read 50,000 seconds later and set right after.
    func testALostClockDatesWhatItWroteAndNothingElse() throws {
        let said = times((now - 3 * day, now - 3 * day), (50_000, now), (now + 3, now + 3))
        let lost = try XCTUnwrap(said.time(of: 1_000, readAt: now))
        XCTAssertEqual(lost.event, now - 49_000)
        XCTAssertLessThanOrEqual(abs(lost.record - lost.event), 150)
        XCTAssertEqual(said.time(of: now - 4 * day, readAt: now)?.record, now - 4 * day)
        XCTAssertEqual(said.time(of: now + 100, readAt: now + 200)?.record, now + 100)

        // The block is still on the strap ten days later.
        XCTAssertNil(said.time(of: 1_000, readAt: now + 10 * day), "it can have run empty again since it last said its time")
        let later = said.hearing([StrapTimes.Reading(device: now + 10 * day, wall: now + 10 * day)])
        XCTAssertEqual(later.time(of: 1_000, readAt: now + 10 * day)?.record, lost.record, "the same record gets the same time")
    }

    func testAClockThatWasThreeDaysSlowMovesOnlyWhatItWrote() {
        let said = times((now - 3 * day, now), (now + 3, now + 3))
        XCTAssertEqual(said.time(of: now - 3 * day - 600, readAt: now + 60)?.record, now - 600)
        XCTAssertEqual(said.time(of: now + 100, readAt: now + 200)?.record, now + 100)
    }

    func testASecondThatTheStrapShowedTwiceHasNoTime() {
        let twice = times((50_000, now), (20_000, now + day))
        XCTAssertNil(twice.time(of: 1_000, readAt: now + day))
        XCTAssertEqual(twice.time(of: 60_000, readAt: now + day)?.event, now + 10_000, "only the first one ran for that long")
    }

    func testWhatAPhoneWithAWrongClockHeardIsLeftOutUntilItIsNotToCome() {
        let said = times((now, now), (now + 5, now + 30 * day))
        XCTAssertEqual(said.known(at: now + 10).latest, StrapTimes.Reading(device: now, wall: now))
        XCTAssertEqual(said.known(at: now + 31 * day).readings.count, 2)
    }

    // MARK: - Records that were kept without a day

    private func events(_ said: StrapTimes, _ kept: [StrapTimes.Kept]) -> [Int?] {
        zip(kept, said.clocks(ofKept: kept)).map { one, clock in clock?.time(of: one.sec, readAt: one.readAt)?.event }
    }

    func testARunOfKeptRecordsIsDatedOnceTheStrapHasSaidItsTime() {
        let kept = [1, 100, 40_000].map { StrapTimes.Kept(sec: $0, readAt: now - 5_000) }
        XCTAssertEqual(events(times((45_000, now - 5_000)), kept), [1, 100, 40_000].map { now - 50_000 + $0 })
        XCTAssertEqual(events(times((50_000, now), (now + 3, now + 3)), kept), [1, 100, 40_000].map { now - 50_000 + $0 })
        XCTAssertEqual(events(times((40_000, now - 10_000)), kept), [nil, nil, nil], "nobody knows what happened after that answer")
    }

    /// The strap ran empty two times between two answers, so the second goes back.
    func testTwoRunsThatFitTheSameClockAreNotDated() {
        let kept = [1, 40_000, 1, 500].map { StrapTimes.Kept(sec: $0, readAt: now) }
        XCTAssertEqual(events(times((50_000, now)), kept), [nil, nil, nil, nil])
    }

    /// A clock from last month fits the first records of a run that is of another one, and not the last.
    func testARunIsJudgedAsAWhole() {
        let said = times((10_000, now - 30 * day), (now - 30 * day + 3, now - 30 * day + 3), (now, now))
        let kept = [1, 5_000, 200_000].map { StrapTimes.Kept(sec: $0, readAt: now) }
        XCTAssertEqual(events(said, kept), [nil, nil, nil])
        XCTAssertEqual(events(said, Array(kept.prefix(2))), [now - 30 * day - 9_999, now - 30 * day - 5_000])
    }

    /// An event of this moment can come between old records.
    func testAnEventDoesNotEndARun() {
        let kept = [(1, false), (100, false), (48_000, true), (150, true), (200, false)]
            .map { StrapTimes.Kept(sec: $0.0, readAt: now, isEvent: $0.1) }
        let start = now - 50_000
        XCTAssertEqual(events(times((50_000, now)), kept), [start + 1, start + 100, nil, start + 150, start + 200])
    }

    func testAClockAheadOfThePhoneCountsOnceSomebodyHasSetIt() {
        let kept = [StrapTimes.Kept(sec: now + 400 * day - 600, readAt: now)], ahead = times((now + 400 * day, now))
        XCTAssertEqual(events(ahead, kept), [nil], "the phone can be the one that is wrong")
        XCTAssertEqual(events(ahead.hearing([StrapTimes.Reading(device: now + 3, wall: now + 3)]), kept), [now - 600])
    }
}
