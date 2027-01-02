import Foundation
import GRDB
import StrandAnalytics
@testable import StrandCore
import WhoopProtocol
import WhoopStore
import XCTest

/// Which readings are a workout's, and how much of it they cover: the same answer for the page, the scorer and the rebuild.
final class WorkoutTraceTests: XCTestCase {
    private let strap = "whoop-SYNTH03"
    private let start = 1_790_000_000

    private func open() async throws -> (WhoopStore, StoreReader) {
        let store = try await WhoopStore.inMemory()
        return (store, StoreReader(store: store, activeDeviceId: strap, registeredWhoopIds: [strap]))
    }

    /// Thirty minutes of running with fifteen minutes of pause after the first ten.
    private func recorded(_ store: WhoopStore, at start: Int, beatsUntil minute: Int) async throws -> WorkoutRow {
        var run = WorkoutRecordingTimeline()
        run.startUnixSeconds = Double(start); run.sport = "Running"; run.deviceId = strap
        for second in stride(from: 0, to: min(minute, 10) * 60, by: 20) { run.recordHeartRate(150, atUnixSeconds: Double(start + second)) }
        run.beginPause(atUnixSeconds: Double(start + 600)); run.endPause(atUnixSeconds: Double(start + 1_500))
        for second in stride(from: 1_500, to: 1_500 + max(0, minute - 10) * 60, by: 20) {
            run.recordHeartRate(150, atUnixSeconds: Double(start + second))
        }
        run.endUnixSeconds = Double(start + 2_700)
        let row = WorkoutRow(startTs: start, endTs: start + 2_700, sport: "Running", source: "manual", durationS: 1_800, energyKcal: 321.123_456_789_01,
                             avgHr: 150, maxHr: 171, strain: 44, distanceM: nil, zonesJSON: #"{"z3":100}"#, notes: nil, steps: nil)
        let payload = String(decoding: try JSONEncoder().encode(run), as: UTF8.self)
        try await store.saveWorkoutRecording(row, deviceId: strap, payloadJSON: payload, energySource: .heartRate)
        return row
    }

    func testAPauseIsNoPartOfTheWorkoutAndWhatThePhoneKeptCounts() async throws {
        let (store, reader) = try await open()
        let row = try await recorded(store, at: start, beatsUntil: 21)
        // The strap has the pause, and nothing else.
        try await store.insert(Streams(hr: (610..<1_490).map { HRSample(ts: start + $0, bpm: 90) }), deviceId: strap, clock: .strapClockRaw)
        let trace = try await WorkoutTrace.read(of: row, reader: reader)
        XCTAssertTrue(trace.isWhole)
        XCTAssertEqual(trace.minutes.possible, 30)
        XCTAssertEqual(trace.minutes.covered, 21)
        XCTAssertFalse(trace.samples.contains { $0.bpm == 90 })
        let read = try await CoreRead.workoutHeartRate(of: row, reader: reader)
        XCTAssertEqual(read.percent, 70)
        XCTAssertNil(read.missing)
    }

    /// The rebuild takes back what too few readings gave, and only where all the readings there ever were are here.
    func testFiguresOfTooFewReadingsAreTakenBack() async throws {
        let (store, reader) = try await open()
        _ = try await recorded(store, at: start, beatsUntil: 15)
        _ = try await recorded(store, at: start + 86_400, beatsUntil: 30)
        let older = WorkoutRow(startTs: start + 172_800, endTs: start + 174_600, sport: "Rowing", source: "manual", durationS: 1_800,
                               energyKcal: 250, avgHr: 140, maxHr: 160, strain: 30, distanceM: nil, zonesJSON: nil, notes: nil, steps: nil)
        _ = try await store.upsertWorkouts([older], deviceId: strap)
        for _ in 0..<2 {
            try await WorkoutHeartRateFills.withdrawTooLittle(reader: reader)
            let rows = try await store.workouts(deviceId: strap, from: start, to: start + 200_000, limit: 10).sorted { $0.startTs < $1.startTs }
            XCTAssertEqual(rows.map(\.avgHr), [nil, 150, 140])
            XCTAssertEqual(rows.map(\.maxHr), [nil, 171, 160])
            XCTAssertEqual(rows.map { $0.zonesJSON != nil }, [false, true, false])
            XCTAssertEqual(rows.map { $0.energyKcal != nil }, [false, true, true])
            XCTAssertEqual(rows.map(\.strain), [44, 44, 30], "strain has a rule of its own")
        }
        let marks = try await store.workoutEnergySources(deviceId: strap, from: start, to: start)
        XCTAssertTrue(marks.isEmpty)
    }
}
