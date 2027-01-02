import XCTest
@testable import StrandAnalytics
import WhoopProtocol

final class SleepStagerMethodTests: XCTestCase {
    func testAStoredChoiceThatIsGoneIsV3() throws {
        XCTAssertEqual(SleepStager.Method.allCases.map(\.rawValue), ["v2", "v3"])
        for method in SleepStager.Method.allCases { XCTAssertEqual(SleepStager.Method.stored(method.rawValue), method) }
        for raw in [nil, "", "unknown-method", "v1"] as [String?] { XCTAssertEqual(SleepStager.Method.stored(raw), .v3) }
        XCTAssertEqual(try JSONDecoder().decode([SleepStager.Method].self, from: Data(#"["v1","v2","v3"]"#.utf8)), [.v3, .v2, .v3],
                       "stored settings that name it still decode")
        XCTAssertEqual(String(decoding: try JSONEncoder().encode([SleepStager.Method.v2, .v3]), as: UTF8.self), #"["v2","v3"]"#)
    }

    private struct Fixture {
        let start: Int
        let mainStart: Int
        let end: Int
        let hr: [HRSample]
        let gravity: [GravitySample]
    }

    private func leadingRestFixture() -> Fixture {
        let start = 1_749_513_600
        var gravity: [GravitySample] = []
        var minute = 0
        func append(_ duration: Int, moving: Bool) {
            for offset in 0..<duration {
                let x: Double = moving && offset.isMultiple(of: 2) ? 1 : 0
                let y: Double = moving && !offset.isMultiple(of: 2) ? 1 : 0
                gravity.append(GravitySample(ts: start + (minute + offset) * 60,
                                             x: x, y: y, z: moving ? 0 : 1))
            }
            minute += duration
        }
        // Separate short rest bouts are followed by an independently long night. Both engines see
        // identical calm HR, including during movement; only V3's onset policy should omit the lead.
        for (quiet, active) in [(35, 20), (40, 25), (30, 20)] {
            append(quiet, moving: false)
            append(active, moving: true)
        }
        let mainStart = start + minute * 60
        append(120, moving: false)
        append(15, moving: true)
        append(225, moving: false)
        let end = start + minute * 60
        let hr = stride(from: start - 24 * 3_600, to: end, by: 60).map {
            HRSample(ts: $0, bpm: $0 < start ? 70 : 50)
        }
        return Fixture(start: start, mainStart: mainStart, end: end, hr: hr, gravity: gravity)
    }

    private func detect(_ input: Fixture, method: SleepStager.Method) -> [SleepSession] {
        SleepStager.detectSleep(hr: input.hr, gravity: input.gravity, method: method)
    }

    func testACallWithoutAMethodKeepsTheOriginalDetector() throws {
        let input = leadingRestFixture()
        let plain = SleepStager.detectSleep(hr: input.hr, gravity: input.gravity)
        XCTAssertEqual(plain, detect(input, method: .v2))
        XCTAssertEqual(try XCTUnwrap(plain.first).start, input.start, "V2 retains the original leading-rest bridge behavior")
    }

    func testSwitchingBetweenV2AndV3CannotReuseTheOtherMethodsDetectedWindow() throws {
        let input = leadingRestFixture()
        let previous = detect(input, method: .v2)
        let current = detect(input, method: .v3)
        XCTAssertEqual(try XCTUnwrap(previous.first).start, input.start)
        let currentNight = try XCTUnwrap(current.first)
        XCTAssertGreaterThanOrEqual(currentNight.start, input.mainStart - 10 * 60)
        XCTAssertLessThanOrEqual(currentNight.start, input.mainStart + 15 * 60)
        XCTAssertGreaterThanOrEqual(currentNight.end, input.end - 10 * 60,
                                    "The interior bathroom trip stays inside the night")

        XCTAssertEqual(detect(input, method: .v2), previous)
        XCTAssertEqual(detect(input, method: .v3), current)
        XCTAssertNotEqual(previous, current)
    }

    func testTracedV3AndCachedV3ReturnTheSameNight() {
        let input = leadingRestFixture()
        let cached = detect(input, method: .v3)
        var trace: [String] = []
        let traced = SleepStager.detectSleep(hr: input.hr, gravity: input.gravity,
                                             traceSink: { trace.append($0) }, method: .v3)
        XCTAssertFalse(trace.isEmpty)
        XCTAssertEqual(traced, cached)
        XCTAssertEqual(detect(input, method: .v3), cached)
    }

    func testV3KeepsV2PhaseFormulasOverItsChosenWindow() throws {
        let input = leadingRestFixture()
        let night = try XCTUnwrap(detect(input, method: .v3).first)
        let phases = SleepStagerV2.stageSession(start: night.start, end: night.end,
                                                grav: input.gravity, hr: input.hr, rr: [], resp: [])
        XCTAssertEqual(night.stages, phases,
                       "V3 versions detection; it must not silently introduce different phase formulas")
    }

    func testAnalyzeDayThreadsTheMethod() {
        let input = leadingRestFixture()
        let profile = UserProfile(weightKg: 75, heightCm: 178, age: 30, sex: "male")
        let plain = AnalyticsEngine.analyzeDay(day: "2025-06-10", hr: input.hr,
                                               gravity: input.gravity, profile: profile)
        let v2 = AnalyticsEngine.analyzeDay(day: "2025-06-10", hr: input.hr,
                                            gravity: input.gravity, profile: profile, method: .v2)
        let v3 = AnalyticsEngine.analyzeDay(day: "2025-06-10", hr: input.hr,
                                            gravity: input.gravity, profile: profile, method: .v3)
        XCTAssertEqual(plain.sleepSessions, detect(input, method: .v2))
        XCTAssertEqual(v2.sleepSessions, plain.sleepSessions)
        XCTAssertEqual(v3.sleepSessions, detect(input, method: .v3))
        XCTAssertNotEqual(v3.sleepSessions, v2.sleepSessions)
    }
}
