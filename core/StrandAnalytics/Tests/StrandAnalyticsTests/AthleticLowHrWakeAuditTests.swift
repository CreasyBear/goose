import XCTest
import StrandAnalytics
import WhoopProtocol

final class AthleticLowHrWakeAuditTests: XCTestCase {
    private let start = 1_735_776_000 // 00:00 UTC
    private let duration = 120 * 60

    func testAthletic42BpmRetainsSleepAndNightlyHRV() throws {
        let end = start + duration
        let hr = (start..<end).map { HRSample(ts: $0, bpm: 42) }
        let gravity = (start..<end).map { GravitySample(ts: $0, x: 0, y: 0, z: 1) }
        // Advance by actual beat time, not 1 Hz: 1428 ms at 1 Hz would create impossible beat coverage.
        // Respiratory sinus arrhythmia around 1428 ms, with ~6 seconds per breath.
        let beatsPerBreath = 4.2
        let amplitude = 32.0
        let expectedRMSSD = 2.0.squareRoot() * amplitude * sin(.pi / beatsPerBreath)
        var rr: [RRInterval] = []
        var elapsedMs = 0
        while elapsedMs < duration * 1000 {
            let phase = 2 * Double.pi * Double(rr.count) / beatsPerBreath
            let interval = Int((1428 + amplitude * sin(phase)).rounded())
            rr.append(RRInterval(ts: start + elapsedMs / 1000, rrMs: interval,
                                 srcChannel: .whoop5Historical, transport: .whoopHistorical))
            elapsedMs += interval
        }

        let cleaned = HRVAnalyzer.analyze(rr)
        XCTAssertEqual(cleaned.nClean, rr.count)
        XCTAssertEqual(try XCTUnwrap(cleaned.rmssd), expectedRMSSD, accuracy: 0.25)
        let flat = HRVAnalyzer.analyze(rawRR: Array(repeating: 1428, count: 210))
        XCTAssertEqual(flat.rmssd, 0)
        let outOfRange = HRVAnalyzer.analyze(rawRR: Array(repeating: 2100, count: 210))
        XCTAssertNil(outOfRange.rmssd)

        let sessions = SleepStager.detectSleep(hr: hr, rr: rr, gravity: gravity,
                                              sleepHRBaseline: 48)
        let session = try XCTUnwrap(sessions.first)
        XCTAssertGreaterThan(session.end - session.start, 110 * 60)
        XCTAssertGreaterThan(session.efficiency, 0.95)
        XCTAssertEqual(session.restingHR, 42)
        XCTAssertEqual(try XCTUnwrap(session.avgHRV), expectedRMSSD, accuracy: 0.25)

        let shadow = NightlyVitals.evaluate(sessions: sessions, rr: rr, hr: hr)
        XCTAssertEqual(shadow.hrvReason, .ok)
        XCTAssertEqual(try XCTUnwrap(shadow.hrvMs), expectedRMSSD, accuracy: 0.25)
        XCTAssertEqual(shadow.rhrLow5, 42)
        XCTAssertEqual(shadow.rhrLow30, 42)
    }

    func testTenBpmElevationNeedsMovementToScoreLongWake() throws {
        let end = start + duration
        let elevated = (start + 30 * 60)..<(start + 105 * 60)
        let hr = (start..<end).map { HRSample(ts: $0, bpm: elevated.contains($0) ? 58 : 48) }
        let still = (start..<end).map { GravitySample(ts: $0, x: 0, y: 0, z: 1) }
        let movement = (start + 50 * 60)..<(start + 75 * 60)
        var moving = still
        for ts in movement {
            let x = ts.isMultiple(of: 2) ? -0.6 : 0.6
            moving[ts - start] = GravitySample(ts: ts, x: x, y: 0, z: 0.8)
        }

        for method in SleepStager.Method.allCases {
            let sessions = SleepStager.detectSleep(hr: hr, gravity: still, sleepHRBaseline: 48, method: method)
            let session = try XCTUnwrap(sessions.first, method.rawValue)
            let asleep = session.stages.filter { ["light", "deep", "rem"].contains($0.stage) }
            XCTAssertGreaterThan(overlap(asleep, elevated), elevated.count - 5 * 60, method.rawValue)
        }

        // Same cardiac samples: positive motion evidence must still allow a sustained wake call.
        let movingStages = SleepStagerV2.stageSession(start: start, end: end, grav: moving, hr: hr, rr: [], resp: [])
        XCTAssertGreaterThan(overlap(movingStages.filter { $0.stage == "wake" }, movement), 20 * 60)
    }

    private func overlap(_ stages: [StageSegment], _ window: Range<Int>) -> Int {
        stages.reduce(0) { $0 + max(0, min($1.end, window.upperBound) - max($1.start, window.lowerBound)) }
    }
}
