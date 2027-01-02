import XCTest
import WhoopStore

/// The hours of deleted sleeps. When a deletion leaves a marker is tried on a real store in `CoreRecordOpsTests`.
final class DismissedSleepSpansTests: XCTestCase {

    // MARK: - Window parsing drops malformed tokens (existing behaviour, must stay green)

    func testWindowsDropsMalformedAndNonPositiveWidthTokens() {
        let tokens = ["1000:2000", "garbage", "5:5", "9:3", "3:4:5", "abc:def", "7:9"]
        let windows = DismissedSleepSpans.windows(from: tokens)
        XCTAssertEqual(windows.count, 2, "only the two well-formed positive-width windows survive")
        XCTAssertTrue(windows.contains { $0.start == 1000 && $0.end == 2000 })
        XCTAssertTrue(windows.contains { $0.start == 7 && $0.end == 9 })
    }

    // MARK: - Engine overlap-suppression predicate

    func testOverlappingSessionIsSuppressed() {
        let windows = [(start: 1000, end: 2000)]
        // A re-detected onset that drifted a little still overlaps the dismissed span.
        XCTAssertTrue(DismissedSleepSpans.isSuppressed(sessionStart: 1100, sessionEnd: 2100, windows: windows))
        XCTAssertTrue(DismissedSleepSpans.isSuppressed(sessionStart: 900, sessionEnd: 1500, windows: windows))
    }

    func testDisjointSessionIsNotSuppressed() {
        let windows = [(start: 1000, end: 2000)]
        XCTAssertFalse(DismissedSleepSpans.isSuppressed(sessionStart: 2000, sessionEnd: 3000, windows: windows),
                       "half-open: a session starting exactly at the window end does not overlap")
        XCTAssertFalse(DismissedSleepSpans.isSuppressed(sessionStart: 0, sessionEnd: 1000, windows: windows),
                       "half-open: a session ending exactly at the window start does not overlap")
        XCTAssertFalse(DismissedSleepSpans.isSuppressed(sessionStart: 5000, sessionEnd: 6000, windows: windows))
    }

    func testEmptyWindowsSuppressNothing() {
        XCTAssertFalse(DismissedSleepSpans.isSuppressed(sessionStart: 1000, sessionEnd: 2000, windows: []))
    }
}
