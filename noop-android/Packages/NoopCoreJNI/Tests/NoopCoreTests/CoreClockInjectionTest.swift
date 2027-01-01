import Foundation
import StrandCore
import Testing
@testable import NoopCore

/// Session-isolated `GooseClock` injection tests (`DC-DUR-555..558`, `DC-OWN-2923`).
///
/// Concurrent sessions hold independent wall instants, timezones, revisions and modes without process-wide locks
/// or global clock overrides. Monotonic deadlines and post-commit instants remain independent of read snapshots.
@Suite struct CoreClockInjectionTest {
    private static func decodeDay(_ json: String) throws -> String? {
        let object = try JSONSerialization.jsonObject(with: Data(json.utf8)) as? [String: Any]
        return object?["day"] as? String
    }

    @Test func concurrentFixedAndLiveSessionsIsolateRolloverAndZones() async throws {
        let perth = try #require(TimeZone(identifier: "Australia/Perth"))     // UTC+8
        let sydney = try #require(TimeZone(identifier: "Australia/Sydney"))   // UTC+11 on 2026-10-05 (AEDT)

        // 2026-10-04T19:59:30Z -> Perth 2026-10-05 03:59:30 (still 2026-10-04), Sydney 2026-10-05 06:59:30 (2026-10-05).
        let beforePerthRollover = Date(timeIntervalSince1970: 1_791_143_970)
        // 2026-10-04T20:00:00Z -> Perth 2026-10-05 04:00:00 (rolls to 2026-10-05).
        let atPerthRollover = Date(timeIntervalSince1970: 1_791_144_000)

        let perthBeforeClock = GooseClock.fixed(
            instant: beforePerthRollover,
            zone: perth,
            source: .fixed,
            sessionRevision: 101,
            mode: .sample
        )
        let perthAtClock = GooseClock.fixed(
            instant: atPerthRollover,
            zone: perth,
            source: .fixed,
            sessionRevision: 102,
            mode: .sample
        )
        let sydneyBeforeClock = GooseClock.fixed(
            instant: beforePerthRollover,
            zone: sydney,
            source: .fixed,
            sessionRevision: 201,
            mode: .live
        )
        let liveClock = GooseClock.live(sessionRevision: 301) { _ in perth }

        try await withThrowingTaskGroup(of: (Int, String, UInt64, GooseClock.Mode).self) { group in
            for idx in 0..<24 {
                group.addTask {
                    switch idx % 4 {
                    case 0:
                        return try await ShadowSession.withClock(perthBeforeClock) {
                            let snap = ShadowSession.captureClock()
                            let day = try Self.decodeDay(await CoreCall.run("momentum.day", "{}")) ?? ""
                            return (0, day, snap.sessionRevision, snap.mode)
                        }
                    case 1:
                        return try await ShadowSession.withClock(perthAtClock) {
                            let snap = ShadowSession.captureClock()
                            let day = try Self.decodeDay(await CoreCall.run("momentum.day", "{}")) ?? ""
                            return (1, day, snap.sessionRevision, snap.mode)
                        }
                    case 2:
                        return try await ShadowSession.withClock(sydneyBeforeClock) {
                            let snap = ShadowSession.captureClock()
                            let day = try Self.decodeDay(await CoreCall.run("momentum.day", "{}")) ?? ""
                            return (2, day, snap.sessionRevision, snap.mode)
                        }
                    default:
                        return try await ShadowSession.withClock(liveClock) {
                            let snap = ShadowSession.captureClock()
                            let day = try Self.decodeDay(await CoreCall.run("momentum.day", "{}")) ?? ""
                            return (3, day, snap.sessionRevision, snap.mode)
                        }
                    }
                }
            }

            for try await (arm, day, revision, mode) in group {
                switch arm {
                case 0:
                    #expect(day == "2026-10-04")
                    #expect(revision == 101)
                    #expect(mode == .sample)
                case 1:
                    #expect(day == "2026-10-05")
                    #expect(revision == 102)
                    #expect(mode == .sample)
                case 2:
                    #expect(day == "2026-10-05")
                    #expect(revision == 201)
                    #expect(mode == .live)
                default:
                    #expect(!day.isEmpty)
                    #expect(revision == 301)
                    #expect(mode == .live)
                }
            }
        }
    }

    @Test func dstFallBackFoldAndRolloverStaySingleValued() throws {
        let newYork = try #require(TimeZone(identifier: "America/New_York"))
        // 2026-11-01 fall-back in America/New_York: 02:00 EDT (06:00Z) repeats 01:00..01:59 EST.
        let first0130EDT = Date(timeIntervalSince1970: 1_793_511_000)  // 2026-11-01T05:30:00Z -> 01:30 EDT (-04:00)
        let second0130EST = Date(timeIntervalSince1970: 1_793_514_600) // 2026-11-01T06:30:00Z -> 01:30 EST (-05:00)
        let before0400EST = Date(timeIntervalSince1970: 1_793_523_599) // 2026-11-01T08:59:59Z -> 03:59:59 EST
        let at0400EST = Date(timeIntervalSince1970: 1_793_523_600)     // 2026-11-01T09:00:00Z -> 04:00:00 EST

        let s1 = GooseClock.fixed(instant: first0130EDT, zone: newYork).snapshot()
        let s2 = GooseClock.fixed(instant: second0130EST, zone: newYork).snapshot()
        let s3 = GooseClock.fixed(instant: before0400EST, zone: newYork).snapshot()
        let s4 = GooseClock.fixed(instant: at0400EST, zone: newYork).snapshot()

        #expect(s1.offsetSeconds == -14_400)
        #expect(s2.offsetSeconds == -18_000)
        #expect(s1.logicalDayKey == "2026-10-31")
        #expect(s2.logicalDayKey == "2026-10-31")
        #expect(s3.logicalDayKey == "2026-10-31")
        #expect(s3.civilDayKey == "2026-11-01")
        #expect(s4.logicalDayKey == "2026-11-01")
        #expect(s4.civilDayKey == "2026-11-01")
    }

    @Test func throwingScopeRestoresOuterSessionClockWithoutLeakage() async {
        struct Boom: Error {}
        let outerBefore = ShadowSession.captureClock()
        let pinnedSample = GooseClock.sample(nowMs: 1_580_000_000_000, sessionRevision: 999) { _ in .gmt }

        await #expect(throws: Boom.self) {
            try await ShadowSession.withClock(pinnedSample) {
                let inner = ShadowSession.captureClock()
                #expect(inner.epochMillis == 1_580_000_000_000)
                #expect(inner.mode == .sample)
                #expect(inner.sessionRevision == 999)
                throw Boom()
            }
        }

        let outerAfter = ShadowSession.captureClock()
        #expect(outerAfter.epochSeconds >= outerBefore.epochSeconds)
        #expect(outerAfter.mode == outerBefore.mode)
        #expect(outerAfter.sessionRevision != 999)
    }

    @Test func readSnapshotStaysPinnedWhileCommitAndMonotonicAdvance() {
        final class AdvancingCounter: @unchecked Sendable {
            private let lock = NSLock()
            private var currentSec: Int64 = 1_791_143_999 // 03:59:59 Perth
            func nextDate() -> Date {
                lock.lock()
                defer { lock.unlock() }
                let value = currentSec
                currentSec += 2
                return Date(timeIntervalSince1970: TimeInterval(value))
            }
        }

        let perth = TimeZone(secondsFromGMT: 8 * 3_600)!
        let counter = AdvancingCounter()
        let advancingClock = GooseClock(
            now: { counter.nextDate() },
            zone: { _ in perth },
            source: .live,
            sessionRevision: 7,
            mode: .live
        )
        let coreClock = CoreClock(clock: advancingClock)

        let readSnap = coreClock.snapshot()
        // Even after host time advances across 04:00, the captured read snapshot stays on its single instant.
        let postCommit = coreClock.commitInstant()
        #expect(readSnap.epochSeconds == 1_791_143_999)
        #expect(readSnap.logicalDayKey == "2026-10-04")
        #expect(Int64(floor(postCommit.timeIntervalSince1970)) == 1_791_144_001)
        #expect(GooseClock.fixed(instant: postCommit, zone: perth).snapshot().logicalDayKey == "2026-10-05")

        let frozenSample = CoreClock(clock: GooseClock.sample(nowMs: 1_600_000_000_000) { _ in .gmt })
        let mono1 = frozenSample.monotonicInstant()
        let nanos1 = frozenSample.nowNanos()
        let mono2 = frozenSample.monotonicInstant()
        let nanos2 = frozenSample.nowNanos()
        #expect(mono2 >= mono1)
        #expect(nanos2 >= nanos1)
    }
}
