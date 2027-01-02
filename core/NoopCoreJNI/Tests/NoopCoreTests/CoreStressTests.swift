import Foundation
import XCTest
import StrandAnalytics
import StrandCore
import WhoopProtocol
import WhoopStore
@testable import NoopCore

/// Today's daytime stress for Android (parity plan 1.3): the core reads the store's union and scores it exactly as
/// `DaytimeStress.analyze` scores the same samples, the way Apple's `StressDayCurve` does.
@MainActor
final class CoreStressTests: XCTestCase {
    func testStressFingerprintRPCUsesTheFrozenSessionThroughFourAM() async throws {
        let dir = try CoreV3TestSupport.makeScratchDir("stress_clock")
        let path = dir.appendingPathComponent("store.sqlite").path
        addTeardownBlock {
            if let session = ShadowSession.storeAndPath, session.path == path {
                let drained = await Task.detached { ShadowSession.awaitQueuedEvents() }.value
                XCTAssertTrue(drained, "The stress fixture must finish queued work before closing")
                if ShadowSession.storeAndPath?.path == path {
                    ShadowSession.stop()
                    #if !os(Android)
                    // Stopping the writer leaves the reader attached for later RPCs.
                    ShadowSession.detachReader()
                    #endif
                }
                try session.store.close()
            }
            try FileManager.default.removeItem(at: dir)
        }
        let rollover = 1_577_937_600 // 2020-01-02 04:00:00 UTC
        XCTAssertEqual(ShadowSession.start(path: path, deviceId: "my-whoop", sampleNowMs: Int64(rollover) * 1_000), 0)
        guard ShadowSession.storeAndPath?.path == path else { return XCTFail("Expected the synthetic stress store") }
        let reader = try XCTUnwrap(ShadowSession.reader)
        let previousStart = rollover - 86_400
        let samples = [previousStart - 1, previousStart, rollover - 1, rollover, rollover + 1].map {
            HRSample(ts: $0, bpm: 70)
        }
        try await reader.store.insert(Streams(hr: samples), deviceId: "my-whoop")

        // The same store must yield two different answers even if the wall clock never moves.
        let (before, at) = await HostTimeZone.withSessionZone(.gmt, history: nil) {
            let earlier = GooseClock.fixed(instant: Date(timeIntervalSince1970: TimeInterval(rollover - 1)), mode: .sample)
            let before = await ShadowSession.withClock(earlier) { await CoreCall.run("stress.fingerprint", "{}") }
            return (before, await CoreCall.run("stress.fingerprint", "{}"))
        }
        let yesterday = await reader.hrFingerprintUnion(from: previousStart, to: rollover - 1)
        let today = await reader.hrFingerprintUnion(from: rollover, to: rollover)
        XCTAssertNotEqual(yesterday, today)
        XCTAssertEqual(try CoreV3TestSupport.parse(before)["fingerprint"] as? String, yesterday)
        XCTAssertEqual(try CoreV3TestSupport.parse(at)["fingerprint"] as? String, today)
    }

    func testTheCoreScoresTodayAsTheAnalyticsDo() async throws {
        let store = try await WhoopStore.inMemory()
        let reader = StoreReader(store: store, activeDeviceId: "my-whoop", registeredWhoopIds: [])
        let calendar = Calendar.current
        let now = calendar.startOfDay(for: Date()).addingTimeInterval(15 * 3_600)
        let start = Int(calendar.startOfDay(for: now).timeIntervalSince1970) + 8 * 3_600
        // Seven waking hours at one sample a second, as the strap records, the heart rate climbing through the day.
        let hr = (0..<(7 * 3_600)).map { HRSample(ts: start + $0, bpm: 60 + $0 / 1_200) }
        // One beat a second with a little alternation, shortening as the rate climbs, so each hour has an RMSSD.
        let rr = (0..<(7 * 3_600)).map { i in
            RRInterval(ts: start + i, rrMs: 60_000 / (60 + i / 1_200) + (i % 2 == 0 ? 15 : -15))
        }
        try await store.insert(Streams(hr: hr, rr: rr), deviceId: "my-whoop")

        let empty = await CoreStress.fingerprint(reader: reader, now: now.addingTimeInterval(-12 * 3_600))
        let fingerprint = await CoreStress.fingerprint(reader: reader, now: now)
        XCTAssertNotEqual(empty, fingerprint)

        let output = await CoreStress.day(reader: reader, personalBaseline: false, now: now)
        let stored = await reader.rrIntervals(from: start, to: Int(now.timeIntervalSince1970), limit: 200_000)
        let expected = DaytimeStress.analyze(hr: hr, rr: stored, gravity: [],
                                             tzOffsetSeconds: TimeZone.current.secondsFromGMT(for: now),
                                             mode: .dayRelative, includeTimeline: true)
        XCTAssertFalse(output.usesPersonalBaseline)
        XCTAssertEqual(output.hours.filter { $0.level != nil }.map(\.startTs), expected.scored.map(\.startTs))
        XCTAssertEqual(output.hours.compactMap(\.level), expected.scored.compactMap(\.level))
        XCTAssertEqual(output.dayMean, expected.dayMean)
        XCTAssertEqual(output.highStressMinutes, expected.highStressMinutes)
        XCTAssertFalse(output.hours.compactMap(\.level).isEmpty)
        let minutes = try XCTUnwrap(output.minutes)
        XCTAssertEqual(minutes.low + minutes.medium + minutes.high, minutes.total)
        XCTAssertNil(output.missingReason)

        // The answer Kotlin parses (`CoreStressTest`), pinned by shape; NOOP_UPDATE_TRAINING_FIXTURES=1 rewrites it.
        var root = URL(fileURLWithPath: #filePath)
        for _ in 0..<5 { root.deleteLastPathComponent() }
        let file = root.appendingPathComponent("android/app/src/test/resources/stress/day.json")
        let encoder = JSONEncoder(); encoder.outputFormatting = [.prettyPrinted, .sortedKeys]
        let data = try encoder.encode(output)
        if ProcessInfo.processInfo.environment["NOOP_UPDATE_TRAINING_FIXTURES"] == "1" {
            try FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
            try data.write(to: file)
        }
        let pinned = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(contentsOf: file)) as? [String: Any])
        let fresh = try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? [String: Any])
        XCTAssertTrue(Set(pinned.keys).isSubset(of: fresh.keys), "what Kotlin reads today is still there")
    }

    func testADayWithoutReadingsHasNoFigureAndSaysWhy() async throws {
        let store = try await WhoopStore.inMemory()
        let reader = StoreReader(store: store, activeDeviceId: "my-whoop", registeredWhoopIds: [])
        let noon = Calendar.current.startOfDay(for: Date()).addingTimeInterval(12 * 3_600)
        let output = await CoreStress.day(reader: reader, personalBaseline: true, now: noon)
        XCTAssertNil(output.dayMean)
        XCTAssertNil(output.minutes, "nothing measured is not zero minutes")
        XCTAssertEqual(output.missingReason, "no_readings")
        XCTAssertFalse(output.hours.isEmpty)
        XCTAssertTrue(output.hours.allSatisfy { $0.level == nil && $0.maskReason != nil })
        XCTAssertFalse(output.usesPersonalBaseline)

        try await store.insert(Streams(hr: [HRSample(ts: Int(noon.timeIntervalSince1970) - 10, bpm: 60)]), deviceId: "my-whoop")
        let yesterday = HostTimeZone.dayKey(for: noon.addingTimeInterval(-86_400))
        let off = await CoreStress.day(reader: reader, personalBaseline: false, day: yesterday, now: noon)
        XCTAssertEqual(off.missingReason, "not_worn", "the strap has been read since, and it had nothing for that day")
    }
}
