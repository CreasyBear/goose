import XCTest
@testable import NoopCore

/// When the strap has handed over its history, and scoring may start (strap-47).
final class OffloadWatchTests: XCTestCase {
    /// A settable instant for a `@Sendable` clock closure.
    private final class Clock: @unchecked Sendable { var now: TimeInterval = 1_000 }
    private let clock = Clock()
    private lazy var watch = OffloadWatch(clock: { [clock] in clock.now })

    func testNothingRunsBeforeTheFirstSync() {
        XCTAssertFalse(watch.isRunning)
        watch.ended()
        XCTAssertFalse(watch.isRunning, "an end without a sync starts none")
    }

    /// Tens of thousands of pages take hours. The old limit of 90 seconds let a pass into the middle of them.
    func testASyncOfThreeHoursIsOneSyncFromBeginningToEnd() {
        watch.began()
        for _ in 0..<540 {
            clock.now += 20
            XCTAssertTrue(watch.isRunning)
            watch.heard()
        }
        watch.ended()
        clock.now += OffloadWatch.betweenSyncs
        XCTAssertFalse(watch.isRunning)
    }

    func testTheSyncsOfAChainAreOneHandover() {
        for _ in 0..<3 {
            watch.began()
            clock.now += 60
            watch.ended()
            clock.now += OffloadWatch.betweenSyncs - 1
            XCTAssertTrue(watch.isRunning, "the next one may still begin")
        }
        clock.now += 1
        XCTAssertFalse(watch.isRunning)
        watch.ended()
        XCTAssertFalse(watch.isRunning, "a second end does not begin the wait again")
    }

    func testASyncThatNobodyEndsIsOverWhenItFallsSilent() {
        watch.began()
        watch.heard()
        clock.now += OffloadWatch.silence - 1
        XCTAssertTrue(watch.isRunning)
        clock.now += 1
        XCTAssertFalse(watch.isRunning)
    }

    func testAFrameAfterTheEndBeginsNothing() {
        watch.began()
        watch.ended()
        clock.now += OffloadWatch.betweenSyncs
        watch.heard()
        XCTAssertFalse(watch.isRunning)
    }
}
