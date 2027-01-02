import Foundation
import StrandAnalytics
import StrandCore
import WhoopStore
import XCTest

final class SleepNightOverridesTests: XCTestCase {
    func testMergeEnvelopeUsesEffectiveStartAndStableIdentity() throws {
        let first = CachedSleepSession(startTs: 100, endTs: 400, efficiency: nil, restingHr: nil, avgHrv: nil,
                                       stagesJSON: nil, startTsAdjusted: 200, deviceId: "fixture")
        func tail(endingAt end: Int) -> CachedSleepSession {
            CachedSleepSession(startTs: 64000, endTs: end, efficiency: nil, restingHr: nil, avgHrv: nil,
                               stagesJSON: nil, deviceId: "fixture")
        }
        let limit = first.effectiveStartTs + 18 * 3600
        let last = tail(endingAt: limit)
        let ids: Set<String> = ["fixture:100", "fixture:64000"]
        XCTAssertEqual(SleepNightOverrides.applySplitMerge(groups: [last, first], override: ids), [first, last])
        XCTAssertNil(SleepNightOverrides.applySplitMerge(groups: [first, tail(endingAt: limit + 1)], override: ids))
        XCTAssertNil(SleepNightOverrides.applySplitMerge(groups: [first], override: ids))
    }

    func testScopeValidationAndHash() throws {
        XCTAssertEqual(SleepOverrideDevice("abc")?.token,
                       "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad")
        for id in ["", "  ", "fixture\0suffix", "fixture\u{7f}", String(repeating: "a", count: 257)] {
            XCTAssertNil(SleepOverrideDevice(id))
            let row = CachedSleepSession(startTs: 1, endTs: 2, efficiency: nil, restingHr: nil, avgHrv: nil,
                                         stagesJSON: nil, deviceId: id)
            XCTAssertNil(SleepNightOverrides.sessionId(row))
            XCTAssertNil(try? SleepNightOverrides(deviceId: id, nightDate: "2025-01-02"))
        }
    }

    func testClippedStagesAndOverlappingResyncFallback() throws {
        let a = CachedSleepSession(startTs: 60, endTs: 240, efficiency: nil, restingHr: nil, avgHrv: nil,
                                   stagesJSON: #"[{"stage":"deep","start":60,"end":450}]"#,
                                   startTsAdjusted: 120, deviceId: "fixture")
        func tail(_ onset: Int) -> CachedSleepSession {
            CachedSleepSession(startTs: 360, endTs: 480, efficiency: nil, restingHr: nil, avgHrv: nil,
                               stagesJSON: #"[{"stage":"rem","start":200,"end":600}]"#,
                               startTsAdjusted: onset, deviceId: "fixture")
        }
        let ids: Set<String> = ["fixture:60", "fixture:360"]
        let group = try XCTUnwrap(SleepNight.main([a, tail(360)], offsetSec: 0, habitualMidsleepSec: nil,
                                                  splitMergeSessionIds: ids))
        XCTAssertEqual(group.minutes, .init(awake: 2, deep: 2, rem: 2))
        XCTAssertEqual(group.intervals, [.init(stage: "deep", start: 0, end: 120),
                                         .init(stage: "awake", start: 120, end: 240),
                                         .init(stage: "rem", start: 240, end: 360)])
        for incompatible in [#"{"deep":5}"#,
                             #"[{"stage":"deep","start":120,"end":210},{"stage":"rem","start":150,"end":240}]"#] {
            let edited = CachedSleepSession(startTs: 60, endTs: 240, efficiency: nil, restingHr: nil, avgHrv: nil,
                                            stagesJSON: incompatible, startTsAdjusted: 120, deviceId: "fixture")
            XCTAssertNil(SleepNightOverrides.applySplitMerge(groups: [edited, tail(360)], override: ids))
        }
        XCTAssertEqual(group.group, [a, tail(360)])
        XCTAssertNil(SleepNightOverrides.applySplitMerge(groups: [a, tail(239)], override: ids))
        XCTAssertEqual(SleepNight.mainGroup([a, tail(239)], offsetSec: 0, splitMergeSessionIds: ids),
                       SleepNight.mainGroup([a, tail(239)], offsetSec: 0))
        XCTAssertEqual(SleepNightOverrides.applySplitMerge(groups: [a, tail(240)], override: ids), [a, tail(240)])
    }

    func testWakeLockBoundaryAndCorruptRecords() async throws {
        let store = try await WhoopStore.inMemory()
        let owner = try XCTUnwrap(SleepOverrideDevice("fixture"))
        let key = owner.prefix(.wakeConfirm) + "2025-01-02"
        store.setCoreHostState(#"{"version":1,"deviceToken":"\#(owner.token)","nightDate":"2025-01-02","startTs":100,"confirmedEndEpochMs":1000000,"confirmedAtEpochMs":1100000}"#, forKey: key)
        let record = try SleepNightOverrides.readWakeConfirm(store: store, deviceId: "fixture", nightDate: "2025-01-02")
        func confirmed(_ id: String, _ end: Int) -> Bool {
            SleepNightOverrides.isWakeConfirmed(record: record, currentSessionId: id, currentEndEpochMs: end)
        }
        XCTAssertTrue(confirmed("fixture:100", 1_300_000))
        XCTAssertFalse(confirmed("fixture:100", 1_300_001))
        XCTAssertFalse(confirmed("fixture:101", 1_000_000))
        for locked in [false, true] {
            let verdict = SleepWindowSettledness.verdict(sessionEndTs: 1000, lastHrSampleTs: 5000,
                                                         nowTs: 6000, habitualWakeSec: nil, offsetSec: 0,
                                                         wakeConfirmed: locked)
            XCTAssertEqual(verdict, locked ? .settled : .wakeLooksEarly)
        }
        for raw in ["42", "{", "{}"] {
            store.setCoreHostState(raw, forKey: key)
            store.setCoreHostState(raw, forKey: owner.prefix(.splitMerge) + "2025-01-02")
            XCTAssertNil(try SleepNightOverrides.readWakeConfirm(store: store, deviceId: "fixture", nightDate: "2025-01-02"))
            XCTAssertNil(try SleepNightOverrides.readSplitMerge(store: store, deviceId: "fixture", nightDate: "2025-01-02"))
        }
    }
}
