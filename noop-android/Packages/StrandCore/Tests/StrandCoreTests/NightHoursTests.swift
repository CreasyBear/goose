import Foundation
import GRDB
import StrandAnalytics
@testable import StrandCore
import WhoopProtocol
import WhoopStore
import XCTest

/// A night's hours are read one way: by the page, by the day's totals after an edit, and by what is learned from the nights before.
final class NightHoursTests: XCTestCase {
    private let strap = "whoop-SYNTH03"
    private var own: String { strap + "-noop" }

    private func block(_ start: Int, _ end: Int, _ stages: [StageSegment]?, efficiency: Double? = nil, edited: Bool = false) -> CachedSleepSession {
        CachedSleepSession(startTs: start, endTs: end, efficiency: efficiency, restingHr: nil, avgHrv: nil,
                           stagesJSON: stages.flatMap { AnalyticsEngine.encodeStages($0) }, userEdited: edited, deviceId: own)
    }

    /// Two blocks fifty minutes apart. The strap was read for the first five of them. Those are awake, and the rest is not known,
    /// on the night's page and in the day's totals when one block was edited.
    func testOnlyTheReadPartOfAGapIsAwake() async throws {
        let store = try await WhoopStore.inMemory()
        let reader = StoreReader(store: store, activeDeviceId: strap, registeredWhoopIds: [])
        let day = "2026-10-05"
        let start = try XCTUnwrap(HostTimeZone.startOfDayEpoch(forDayKey: day)), end = start + 3 * 3_600
        let next = end + 50 * 60, wake = next + 3 * 3_600
        let blocks = [block(start, end, [.init(start: start, end: end, stage: "light")], edited: true),
                      block(next, wake, [.init(start: next, end: wake, stage: "deep")])]
        _ = try await store.upsertSleepSessions(blocks, deviceId: own)
        try await store.insert(Streams(hr: stride(from: end, to: end + 300, by: 10).map { HRSample(ts: $0, bpm: 60) }),
                               deviceId: strap, clock: .strapClockRaw)

        let found = try await CoreRead.night(of: day, reader: reader)
        let night = try XCTUnwrap(found)
        XCTAssertEqual(try XCTUnwrap(night.minutes).wake, 5, accuracy: 1e-9)
        XCTAssertEqual(night.stages.filter { $0.stage == "unscored" }.map { $0.end - $0.start }, [45 * 60])

        let stored = DailyMetric(day: day, totalSleepMin: 180, efficiency: 1, deepMin: 180, remMin: nil, lightMin: nil, disturbances: nil,
                                 restingHr: nil, avgHrv: nil, recovery: nil, strain: nil, exerciseCount: nil)
        _ = try await store.upsertDailyMetrics([stored], deviceId: own)
        let rows = try await CoreRead.dailyRowsChecked(from: day, to: day, reader: reader)
        let row = try XCTUnwrap(rows.first)
        XCTAssertEqual(try XCTUnwrap(row.totalSleepMin), 360, accuracy: 1e-9)
        XCTAssertEqual(try XCTUnwrap(row.efficiency), 360.0 / 365, accuracy: 1e-9)
    }

    /// What is learned from the nights before is the sleep that was staged in them, of all the parts of a night. A sleep nobody
    /// knows anything of is no night of 90 %, and the nap of that day does not stand in for it.
    func testTheNightsBeforeAreTheSleepThatWasStaged() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("night-hours-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        let dbPath = dir.appendingPathComponent("store.sqlite").path
        let store = try await WhoopStore(path: dbPath)
        let first = 1_790_000_000 - 1_790_000_000 % 86_400
        func at(_ day: Int, _ hour: Double) -> Int { first + day * 86_400 + Int(hour * 3_600) }
        _ = try await store.upsertSleepSessions([
            // Eight hours in bed, three of them not read.
            block(at(1, 0), at(1, 8), [.init(start: at(1, 0), end: at(1, 5), stage: "light"),
                                       .init(start: at(1, 5), end: at(1, 8), stage: "unscored")], efficiency: 1),
            // One night in two parts, half an hour apart.
            block(at(2, 0), at(2, 4), [.init(start: at(2, 0), end: at(2, 4), stage: "light")], efficiency: 1),
            block(at(2, 4.5), at(2, 7.5), [.init(start: at(2, 4.5), end: at(2, 7.5), stage: "rem")], efficiency: 1),
            // Hours that nobody read, and a nap of the same day.
            block(at(3, 0), at(3, 8), nil),
            block(at(3, 13), at(3, 14), [.init(start: at(3, 13), end: at(3, 14), stage: "light")], efficiency: 1),
            // An import with its efficiency alone.
            block(at(4, 0), at(4, 8), nil, efficiency: 0.75),
        ], deviceId: own)
        let nights = try await DailyAnalysis.computeHabitualSleep(
            store: store, deviceIds: [own], windowStart: at(0, 0), windowEnd: at(5, 12), finishedBefore: at(5, 12), offsetSec: 0).nights
        XCTAssertEqual(nights.map(\.tstHours), [5, 7, 6])
        XCTAssertEqual(nights.map(\.day), [1, 2, 4].map { AnalyticsEngine.dayString(at($0, 1), offsetSec: 0) })
        try store.close()
        do {
            let fixture: any DatabaseWriter = try DatabaseQueue(path: dbPath)
            defer { try? fixture.close() }
            try await fixture.write { db in try db.execute(sql: "DROP TABLE sleepSession") }
        }
        let damagedStore = try WhoopStore.readOnly(path: dbPath)
        defer { try? damagedStore.close() }
        do {
            _ = try await DailyAnalysis.computeHabitualSleep(store: damagedStore, deviceIds: [own], windowStart: at(0, 0), windowEnd: at(5, 12),
                                                             finishedBefore: at(5, 12), offsetSec: 0)
            XCTFail("a failed read is not a person without nights")
        } catch {}
    }
}
