import XCTest
import WhoopProtocol
import StrandAnalytics

final class LiveReadingTests: XCTestCase {
    func testAnOldReadingAndOneOffTheWristAreGone() {
        let reading = LiveReading(bpm: 72, at: 1000, worn: true)
        XCTAssertEqual(reading.value(now: 1000), 72)
        XCTAssertEqual(reading.value(now: 1003), 72)
        XCTAssertNil(reading.value(now: 1020))
        XCTAssertNil(LiveReading(bpm: 72, at: 1000, worn: false).value(now: 1000))
        XCTAssertNil(LiveReading(bpm: 0, at: 1000, worn: true).value(now: 1000))
        XCTAssertNil(LiveReading(bpm: 72, at: 1000, worn: true, contact: .supportedNotDetected).value(now: 1000))
        XCTAssertEqual(LiveReading(bpm: 72, at: 1000, worn: true, contact: .unsupported).value(now: 1000), 72)
    }

    func testTheChartHasAHoleWhereNothingCame() {
        let steady = stride(from: 1000.0, to: 1010, by: 1).map { LiveReading(bpm: 70, at: $0, worn: true) }
        let later = stride(from: 1040.0, to: 1045, by: 1).map { LiveReading(bpm: 55, at: $0, worn: true) }
        let shown = LiveReading.stretches((later + steady).shuffled(), in: 900...1100)
        XCTAssertEqual(shown, [steady, later], "a steady rate is a line too, and nothing joins the two")
        let off = steady.prefix(3) + [LiveReading(bpm: 70, at: 1002.5, worn: false)] + steady.dropFirst(3)
        XCTAssertEqual(LiveReading.stretches(Array(off), in: 900...1100).map(\.count), [3, 7])
        XCTAssertEqual(LiveReading.stretches(steady, in: 1005...1100).flatMap { $0 }.map(\.at).min(), 1005)
    }

    func testHRVSaysHowManyBeatsAreMissingAndUsesNoneFromBeforeAStop() {
        func beats(_ from: Int, _ count: Int) -> [RRInterval] {
            (0..<count).map { RRInterval(ts: from + $0, rrMs: $0.isMultiple(of: 2) ? 1000 : 1040) }
        }
        guard case let .tooFew(missing) = LiveHRV.resolve(beats(1000, 5), now: 1005) else { return XCTFail("five beats are too few") }
        XCTAssertGreaterThan(missing, 0)
        guard case .tooFew = LiveHRV.resolve(beats(1000, missing + 4), now: Double(1000 + missing + 4)) else {
            return XCTFail("one beat short is still short")
        }
        guard case let .value(ms, _, seconds) = LiveHRV.resolve(beats(1000, 40), now: 1040) else { return XCTFail("forty are enough") }
        XCTAssertEqual(ms, 40, accuracy: 0.001)
        XCTAssertEqual(seconds, 40)
        guard case .tooFew = LiveHRV.resolve(beats(1000, 40) + beats(1055, 3), now: 1058) else {
            return XCTFail("beats from before the stream stopped do not count")
        }
        guard case .tooFew = LiveHRV.resolve(beats(1000, 40), now: 1050) else { return XCTFail("the stream has stopped") }
    }
}
