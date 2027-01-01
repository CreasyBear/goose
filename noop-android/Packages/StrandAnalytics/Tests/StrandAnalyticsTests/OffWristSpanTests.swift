import XCTest
import WhoopProtocol
import WhoopStore
import StrandAnalytics

/// Time off the wrist by the word about skin contact. `WristWearRecoveryTests` has the strap's own events.
final class OffWristSpanTests: XCTestCase {
    private func said(_ contact: StandardHRContact, at ts: Int) -> WhoopEvent {
        WhoopEvent(ts: ts, kind: StandardHRMapping.contactEventKind, payload: ["contact": .string(contact.rawValue)])
    }
    private func wrist(_ kind: String, at ts: Int) -> WhoopEvent { WhoopEvent(ts: ts, kind: kind, payload: [:]) }
    private func spans(_ events: [WhoopEvent], hr: ClosedRange<Int>? = nil, end: Int = 40_000) -> [String] {
        AnalyticsEngine.offWristIntervals(events: events, windowEnd: end, hr: hr.map { $0.map { HRSample(ts: $0, bpm: 60) } } ?? [])
            .map { "\($0.start):\($0.end)" }
    }

    func testNoSkinIsOffTheWristUntilTheNextWord() {
        XCTAssertEqual(spans([said(.supportedNotDetected, at: 100), said(.supportedDetected, at: 3_700)]), ["100:3700"])
        XCTAssertEqual(spans([said(.supportedNotDetected, at: 100), said(.unsupported, at: 200)]), ["100:200"])
        XCTAssertEqual(spans([said(.supportedNotDetected, at: 100), wrist("WRIST_ON(9)", at: 900)]), ["100:900"])
        XCTAssertEqual(spans([said(.supportedNotDetected, at: 100)]), ["100:40000"])
        XCTAssertEqual(spans([said(.supportedDetected, at: 100), said(.unsupported, at: 200)]), [])
    }

    /// The phone is left at home with the last word "no skin", the strap goes on, and the night comes with its history. The
    /// next word is said in the morning. Those hours must not count as off the wrist.
    func testANightWithoutThePhoneIsNotOffTheWrist() {
        let events = [said(.supportedNotDetected, at: 100), said(.supportedDetected, at: 36_000)]
        XCTAssertEqual(spans(events, hr: 5_000...35_000), ["100:5000"])
        XCTAssertEqual(spans(events, hr: 5_000...5_200), ["100:36000"], "a few minutes prove nothing")
    }

    func testAWordThatIsSaidAgainOpensTheStretchAgain() {
        let events = [said(.supportedNotDetected, at: 100), said(.supportedNotDetected, at: 9_000), said(.supportedDetected, at: 9_900)]
        XCTAssertEqual(spans(events, hr: 1_000...8_000), ["100:1000", "9000:9900"])
    }

    func testTheStrapsOwnPairHoldsAndBothWordsMakeOneStretch() {
        let events = [wrist("WRIST_OFF(10)", at: 100), said(.supportedNotDetected, at: 90), said(.supportedDetected, at: 2_000),
                      wrist("WRIST_ON(9)", at: 1_990)]
        XCTAssertEqual(spans(events), ["90:1990"])
        XCTAssertEqual(spans(events, hr: 500...1_500), ["90:1990"], "the strap wrote down both ends itself")
    }
}
