import Foundation
import XCTest
import StrandAnalytics
import StrandCore
import WhoopStore
@testable import NoopCore

/// A Health Connect session gets its Effort from the minute heart rate the import filed beside it, as an Apple Health
/// workout does from the Watch's minutes (`WorkoutHeartRateFills.fillHealthConnect`).
final class HealthConnectWorkoutFillTests: XCTestCase {
    override func setUp() {
        super.setUp()
        ShadowSession.stop()
        HostTimeZone.reset()
    }

    override func tearDown() {
        ShadowSession.stop()
        HostTimeZone.reset()
        super.tearDown()
    }

    private func localTimestamp(day: String, hour: Int, minute: Int) throws -> Int {
        let midnight = try XCTUnwrap(HostTimeZone.startOfDayEpoch(forDayKey: day))
        return midnight + hour * 3_600 + minute * 60
    }

    private func dailyRow(day: String, restingHr: Int) -> DailyMetric {
        DailyMetric(day: day, totalSleepMin: nil, efficiency: nil, deepMin: nil, remMin: nil,
                    lightMin: nil, disturbances: nil, restingHr: restingHr, avgHrv: nil,
                    recovery: nil, strain: nil, exerciseCount: 1, steps: nil)
    }

    private func morningRun(start: Int) -> WorkoutRow {
        WorkoutRow(startTs: start, endTs: start + 40 * 60, sport: "Running", source: "health-connect",
                   durationS: 2400, energyKcal: nil, avgHr: 140, maxHr: 159, strain: nil, distanceM: nil,
                   zonesJSON: nil, notes: "Morning Run", steps: nil)
    }

    private func minuteSamples(start: Int) -> [(ts: Int, bpm: Double)] {
        (0..<40).map { (ts: start + $0 * 60, bpm: 130 + Double($0)) }
    }

    func testAHealthConnectRunGetsItsEffortFromItsMinutes() async throws {
        let store = try await WhoopStore.inMemory()
        let reader = StoreReader(store: store, activeDeviceId: "my-whoop", registeredWhoopIds: [])

        // Before 04:00 local (00:26 on 2026-12-24): civil day is 2026-12-24, while the strap's GooseDay is 2026-12-23.
        let start = try localTimestamp(day: "2026-12-24", hour: 0, minute: 26)
        XCTAssertEqual(StoreReader.localDayKey(Date(timeIntervalSince1970: TimeInterval(start))), "2026-12-24")
        XCTAssertEqual(GooseDay(of: start).iso, "2026-12-23")

        let run = morningRun(start: start)
        _ = try await store.upsertWorkouts([run], deviceId: WorkoutSource.healthConnectSource)
        try await WorkoutHeartRateFills.fileHealthConnectMinutes(store: store, startTs: start, sport: "Running",
                                                                samples: minuteSamples(start: start))

        // Strap rows on the civil day (2026-12-24) or an earlier day (2026-12-22) must not score a 2026-12-23 GooseDay run.
        _ = try await store.upsertDailyMetrics([dailyRow(day: "2026-12-24", restingHr: 61),
                                                dailyRow(day: "2026-12-22", restingHr: 63)],
                                               deviceId: "my-whoop")
        let unmatched = try await WorkoutHeartRateFills.fillHealthConnect(reader: reader, from: start - 60, to: start + 60, maxHR: 190)
        XCTAssertEqual(unmatched.filled, 1)
        let unmatchedRows = try await store.workouts(deviceId: WorkoutSource.healthConnectSource, from: start - 60, to: start + 60,
                                                     limit: 10, offset: 0)
        let unmatchedShown = await WorkoutHeartRateFills.overlay(unmatchedRows, store: store)
        XCTAssertNil(unmatchedShown.first?.strain)
        XCTAssertEqual(unmatchedShown.first?.avgHr, 140, "the import's own average stays")

        // The strap's resting heart rate on GooseDay (2026-12-23) scores the 00:26 session.
        let day = GooseDay(of: start).iso
        _ = try await store.upsertDailyMetrics([dailyRow(day: day, restingHr: 55)], deviceId: "my-whoop")
        let outcome = try await WorkoutHeartRateFills.fillHealthConnect(reader: reader, from: start - 60, to: start + 60, maxHR: 190)
        XCTAssertEqual(outcome.filled, 1)
        let rows = try await store.workouts(deviceId: WorkoutSource.healthConnectSource, from: start - 60, to: start + 60,
                                            limit: 10, offset: 0)
        let shown = await WorkoutHeartRateFills.overlay(rows, store: store)
        XCTAssertNotNil(shown.first?.strain)
        XCTAssertEqual(shown.first?.avgHr, 140, "the import's own average stays")
        let fills = try await store.workoutHeartRateFills(deviceId: WorkoutSource.healthConnectSource, from: start, to: start)
        let fillKey = WorkoutKey(deviceId: WorkoutSource.healthConnectSource, startTs: start, sport: "Running")
        XCTAssertEqual(fills[fillKey]?.restingHrUsed, 55)

        // Daytime on a distinct date (09:30 on 2026-12-10): civil day and GooseDay are both 2026-12-10.
        let daytimeStart = try localTimestamp(day: "2026-12-10", hour: 9, minute: 30)
        XCTAssertEqual(StoreReader.localDayKey(Date(timeIntervalSince1970: TimeInterval(daytimeStart))), "2026-12-10")
        XCTAssertEqual(GooseDay(of: daytimeStart).iso, "2026-12-10")
        _ = try await store.upsertWorkouts([morningRun(start: daytimeStart)], deviceId: WorkoutSource.healthConnectSource)
        _ = try await store.upsertDailyMetrics([dailyRow(day: "2026-12-10", restingHr: 57)], deviceId: "my-whoop")
        try await WorkoutHeartRateFills.fileHealthConnectMinutes(store: store, startTs: daytimeStart, sport: "Running",
                                                                samples: minuteSamples(start: daytimeStart))
        let daytimeOutcome = try await WorkoutHeartRateFills.fillHealthConnect(reader: reader,
                                                                               from: daytimeStart - 60,
                                                                               to: daytimeStart + 60,
                                                                               maxHR: 190)
        XCTAssertEqual(daytimeOutcome.filled, 1)
        let daytimeRows = try await store.workouts(deviceId: WorkoutSource.healthConnectSource,
                                                   from: daytimeStart - 60, to: daytimeStart + 60,
                                                   limit: 10, offset: 0)
        let daytimeShown = await WorkoutHeartRateFills.overlay(daytimeRows, store: store)
        XCTAssertNotNil(daytimeShown.first?.strain)
        XCTAssertEqual(daytimeShown.first?.avgHr, 140, "the import's own average stays")
        let daytimeFills = try await store.workoutHeartRateFills(deviceId: WorkoutSource.healthConnectSource,
                                                                 from: daytimeStart, to: daytimeStart)
        let daytimeKey = WorkoutKey(deviceId: WorkoutSource.healthConnectSource, startTs: daytimeStart, sport: "Running")
        XCTAssertEqual(daytimeFills[daytimeKey]?.restingHrUsed, 57)
    }

    func testMixedOffsetHealthConnectRowsStayWithheldAcrossInitialAndReopenedRefillWhileStrapGooseDayScores() async throws {
        // Epoch 1798043160 is 2026-12-24 00:26:00 at +08:00 (recorded civil day 2026-12-24) and
        // 2026-12-23 16:26:00 at UTC (host civil day 2026-12-23, host GooseDay 2026-12-23).
        let travelEpoch = 1_798_043_160
        HostTimeZone.configure(tzId: "Australia/Perth", tzOffsetSec: 8 * 3_600, transitions: nil)
        XCTAssertEqual(StoreReader.localDayKey(Date(timeIntervalSince1970: TimeInterval(travelEpoch))), "2026-12-24")
        HostTimeZone.configure(tzId: "UTC", tzOffsetSec: 0, transitions: nil)
        XCTAssertEqual(StoreReader.localDayKey(Date(timeIntervalSince1970: TimeInterval(travelEpoch))), "2026-12-23")
        XCTAssertEqual(GooseDay(of: travelEpoch).iso, "2026-12-23")

        let fillKey = WorkoutKey(deviceId: WorkoutSource.healthConnectSource, startTs: travelEpoch, sport: "Running")
        let pairsJSON = (0..<40).map { "[\(travelEpoch + $0 * 60),\(130 + $0)]" }.joined(separator: ",")
        let workoutArgs = #"{"maxHR":190,"workouts":[{"startTs":\#(travelEpoch),"sport":"Running","samples":[\#(pairsJSON)]}]}"#

        // Case A: Both recorded target day (2026-12-24 = 54) and adjacent host-civil decoy (2026-12-23 = 64) exist
        // under `health-connect`, with separate active strap `whoop-strap` carrying no resting HR. Under UTC host,
        // neither initial fill nor reopened `fillApple` refill may pick neighbouring-day 64.
        do {
            let dir = FileManager.default.temporaryDirectory.appendingPathComponent("hc-mixed-a-\(UUID().uuidString)")
            try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
            defer { ShadowSession.stop(); try? FileManager.default.removeItem(at: dir) }
            let sqlitePath = dir.appendingPathComponent("core.sqlite").path
            ShadowSession.stop()
            XCTAssertEqual(ShadowSession.start(path: sqlitePath, deviceId: "whoop-strap"), 0)
            let store = try XCTUnwrap(ShadowSession.storeAndPath?.0)
            let reader = try XCTUnwrap(ShadowSession.reader)
            XCTAssertEqual(reader.activeDeviceId, "whoop-strap")

            _ = try await store.upsertWorkouts([morningRun(start: travelEpoch)], deviceId: WorkoutSource.healthConnectSource)
            for (day, bpm) in [("2026-12-24", 54), ("2026-12-23", 64)] {
                let reply = await CoreCall.run(
                    "write.importHealthDay",
                    #"{"deviceId":"health-connect","day":"\#(day)","dailyMetric":{"day":"\#(day)","restingHr":\#(bpm)}}"#
                )
                XCTAssertTrue(reply.contains("\"dailyInserted\":true"), reply)
            }

            let initialReply = await CoreCall.run("healthConnect.workoutHeartRate", workoutArgs)
            XCTAssertEqual(initialReply, #"{"filled":1}"#)
            let initialRows = try await store.workouts(deviceId: WorkoutSource.healthConnectSource,
                                                       from: travelEpoch - 60, to: travelEpoch + 60, limit: 10, offset: 0)
            let initialShown = await WorkoutHeartRateFills.overlay(initialRows, store: store)
            XCTAssertNil(initialShown.first?.strain)
            XCTAssertEqual(initialShown.first?.avgHr, 140, "the import's own average stays")
            let initialFills = try await store.workoutHeartRateFills(deviceId: WorkoutSource.healthConnectSource,
                                                                     from: travelEpoch, to: travelEpoch)
            XCTAssertNil(initialFills[fillKey]?.restingHrUsed)

            // Reopen the session on the same SQLite path and run shared refill `WorkoutHeartRateFills.fillApple`.
            ShadowSession.stop()
            XCTAssertEqual(ShadowSession.start(path: sqlitePath, deviceId: "whoop-strap"), 0)
            let reopenedStore = try XCTUnwrap(ShadowSession.storeAndPath?.0)
            let reopenedReader = try XCTUnwrap(ShadowSession.reader)
            let refillOutcome = try await WorkoutHeartRateFills.fillApple(reader: reopenedReader,
                                                                          from: travelEpoch - 60,
                                                                          to: travelEpoch + 60,
                                                                          maxHR: 190,
                                                                          sex: "male")
            XCTAssertEqual(refillOutcome.filled, 1)
            let refillRows = try await reopenedStore.workouts(deviceId: WorkoutSource.healthConnectSource,
                                                              from: travelEpoch - 60, to: travelEpoch + 60,
                                                              limit: 10, offset: 0)
            let refillShown = await WorkoutHeartRateFills.overlay(refillRows, store: reopenedStore)
            XCTAssertNil(refillShown.first?.strain)
            XCTAssertEqual(refillShown.first?.avgHr, 140, "the import's own average stays")
            let refillFills = try await reopenedStore.workoutHeartRateFills(deviceId: WorkoutSource.healthConnectSource,
                                                                            from: travelEpoch, to: travelEpoch)
            XCTAssertNil(refillFills[fillKey]?.restingHrUsed)
        }

        // Case B: Only the 2026-12-23 decoy (64) exists under `health-connect` (no exact recorded-day match).
        // Both initial fill and reopened `fillApple` refill must withhold resting HR and Effort.
        do {
            let dir = FileManager.default.temporaryDirectory.appendingPathComponent("hc-mixed-b-\(UUID().uuidString)")
            try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
            defer { ShadowSession.stop(); try? FileManager.default.removeItem(at: dir) }
            let sqlitePath = dir.appendingPathComponent("core.sqlite").path
            ShadowSession.stop()
            XCTAssertEqual(ShadowSession.start(path: sqlitePath, deviceId: "whoop-strap"), 0)
            let store = try XCTUnwrap(ShadowSession.storeAndPath?.0)

            _ = try await store.upsertWorkouts([morningRun(start: travelEpoch)], deviceId: WorkoutSource.healthConnectSource)
            let importDecoy = await CoreCall.run(
                "write.importHealthDay",
                #"{"deviceId":"health-connect","day":"2026-12-23","dailyMetric":{"day":"2026-12-23","restingHr":64}}"#
            )
            XCTAssertTrue(importDecoy.contains("\"dailyInserted\":true"), importDecoy)

            let initialReply = await CoreCall.run("healthConnect.workoutHeartRate", workoutArgs)
            XCTAssertEqual(initialReply, #"{"filled":1}"#)
            let initialRows = try await store.workouts(deviceId: WorkoutSource.healthConnectSource,
                                                       from: travelEpoch - 60, to: travelEpoch + 60, limit: 10, offset: 0)
            let initialShown = await WorkoutHeartRateFills.overlay(initialRows, store: store)
            XCTAssertNil(initialShown.first?.strain)
            XCTAssertEqual(initialShown.first?.avgHr, 140, "the import's own average stays")
            let initialFills = try await store.workoutHeartRateFills(deviceId: WorkoutSource.healthConnectSource,
                                                                     from: travelEpoch, to: travelEpoch)
            XCTAssertNil(initialFills[fillKey]?.restingHrUsed)

            ShadowSession.stop()
            XCTAssertEqual(ShadowSession.start(path: sqlitePath, deviceId: "whoop-strap"), 0)
            let reopenedStore = try XCTUnwrap(ShadowSession.storeAndPath?.0)
            let reopenedReader = try XCTUnwrap(ShadowSession.reader)
            let refillOutcome = try await WorkoutHeartRateFills.fillApple(reader: reopenedReader,
                                                                          from: travelEpoch - 60,
                                                                          to: travelEpoch + 60,
                                                                          maxHR: 190,
                                                                          sex: "male")
            XCTAssertEqual(refillOutcome.filled, 1)
            let refillRows = try await reopenedStore.workouts(deviceId: WorkoutSource.healthConnectSource,
                                                              from: travelEpoch - 60, to: travelEpoch + 60,
                                                              limit: 10, offset: 0)
            let refillShown = await WorkoutHeartRateFills.overlay(refillRows, store: reopenedStore)
            XCTAssertNil(refillShown.first?.strain)
            XCTAssertEqual(refillShown.first?.avgHr, 140, "the import's own average stays")
            let refillFills = try await reopenedStore.workoutHeartRateFills(deviceId: WorkoutSource.healthConnectSource,
                                                                            from: travelEpoch, to: travelEpoch)
            XCTAssertNil(refillFills[fillKey]?.restingHrUsed)

            // Even in the recorded +08:00 zone (civil day 2026-12-24), adjacent 2026-12-23 must never stand in.
            ShadowSession.stop()
            HostTimeZone.reset()
            HostTimeZone.configure(tzId: "Australia/Perth", tzOffsetSec: 8 * 3_600, transitions: nil)
            XCTAssertEqual(ShadowSession.start(path: sqlitePath, deviceId: "whoop-strap"), 0)
            let perthStore = try XCTUnwrap(ShadowSession.storeAndPath?.0)
            let perthReader = try XCTUnwrap(ShadowSession.reader)
            let perthOutcome = try await WorkoutHeartRateFills.fillApple(reader: perthReader,
                                                                         from: travelEpoch - 60,
                                                                         to: travelEpoch + 60,
                                                                         maxHR: 190,
                                                                         sex: "male")
            XCTAssertEqual(perthOutcome.filled, 1)
            let perthRows = try await perthStore.workouts(deviceId: WorkoutSource.healthConnectSource,
                                                          from: travelEpoch - 60, to: travelEpoch + 60,
                                                          limit: 10, offset: 0)
            let perthShown = await WorkoutHeartRateFills.overlay(perthRows, store: perthStore)
            XCTAssertNil(perthShown.first?.strain)
            XCTAssertEqual(perthShown.first?.avgHr, 140, "the import's own average stays")
            let perthFills = try await perthStore.workoutHeartRateFills(deviceId: WorkoutSource.healthConnectSource,
                                                                        from: travelEpoch, to: travelEpoch)
            XCTAssertNil(perthFills[fillKey]?.restingHrUsed)

            ShadowSession.stop()
            HostTimeZone.reset()
            HostTimeZone.configure(tzId: "UTC", tzOffsetSec: 0, transitions: nil)
        }

        // Case C: Strap GooseDay rows on 2026-12-23 score cleanly alongside `health-connect` decoys, preserving
        // three-tier strap precedence (`whoop-strap-noop` > `whoop-strap` > `my-whoop`) across initial and reopened fills.
        do {
            let dir = FileManager.default.temporaryDirectory.appendingPathComponent("hc-mixed-c-\(UUID().uuidString)")
            try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
            defer { ShadowSession.stop(); try? FileManager.default.removeItem(at: dir) }
            let sqlitePath = dir.appendingPathComponent("core.sqlite").path
            ShadowSession.stop()
            XCTAssertEqual(ShadowSession.start(path: sqlitePath, deviceId: "whoop-strap"), 0)
            let store = try XCTUnwrap(ShadowSession.storeAndPath?.0)
            let reader = try XCTUnwrap(ShadowSession.reader)

            _ = try await store.upsertWorkouts([morningRun(start: travelEpoch)], deviceId: WorkoutSource.healthConnectSource)
            for (day, bpm) in [("2026-12-24", 54), ("2026-12-23", 64)] {
                _ = await CoreCall.run(
                    "write.importHealthDay",
                    #"{"deviceId":"health-connect","day":"\#(day)","dailyMetric":{"day":"\#(day)","restingHr":\#(bpm)}}"#
                )
            }

            _ = try await store.upsertDailyMetrics([dailyRow(day: "2026-12-23", restingHr: 60)], deviceId: "my-whoop")
            let canonicalReply = await CoreCall.run("healthConnect.workoutHeartRate", workoutArgs)
            XCTAssertEqual(canonicalReply, #"{"filled":1}"#)
            let canonicalRows = try await store.workouts(deviceId: WorkoutSource.healthConnectSource,
                                                         from: travelEpoch - 60, to: travelEpoch + 60, limit: 10, offset: 0)
            let canonicalShown = await WorkoutHeartRateFills.overlay(canonicalRows, store: store)
            let canonicalStrain = try XCTUnwrap(canonicalShown.first?.strain)
            XCTAssertEqual(canonicalShown.first?.avgHr, 140, "the import's own average stays")
            let canonicalFills = try await store.workoutHeartRateFills(deviceId: WorkoutSource.healthConnectSource,
                                                                       from: travelEpoch, to: travelEpoch)
            XCTAssertEqual(canonicalFills[fillKey]?.restingHrUsed, 60)

            _ = try await store.upsertDailyMetrics([dailyRow(day: "2026-12-23", restingHr: 53)], deviceId: "whoop-strap")
            let activeOutcome = try await WorkoutHeartRateFills.fillHealthConnect(reader: reader,
                                                                                  from: travelEpoch - 60,
                                                                                  to: travelEpoch + 60,
                                                                                  maxHR: 190)
            XCTAssertEqual(activeOutcome.filled, 1)
            let activeFills = try await store.workoutHeartRateFills(deviceId: WorkoutSource.healthConnectSource,
                                                                    from: travelEpoch, to: travelEpoch)
            XCTAssertEqual(activeFills[fillKey]?.restingHrUsed, 53)

            _ = try await store.upsertDailyMetrics([dailyRow(day: "2026-12-23", restingHr: 48)], deviceId: "whoop-strap-noop")
            ShadowSession.stop()
            XCTAssertEqual(ShadowSession.start(path: sqlitePath, deviceId: "whoop-strap"), 0)
            let reopenedStore = try XCTUnwrap(ShadowSession.storeAndPath?.0)
            let reopenedReader = try XCTUnwrap(ShadowSession.reader)
            let refillOutcome = try await WorkoutHeartRateFills.fillApple(reader: reopenedReader,
                                                                          from: travelEpoch - 60,
                                                                          to: travelEpoch + 60,
                                                                          maxHR: 190,
                                                                          sex: "male")
            XCTAssertEqual(refillOutcome.filled, 1)
            let refillRows = try await reopenedStore.workouts(deviceId: WorkoutSource.healthConnectSource,
                                                              from: travelEpoch - 60, to: travelEpoch + 60,
                                                              limit: 10, offset: 0)
            let refillShown = await WorkoutHeartRateFills.overlay(refillRows, store: reopenedStore)
            let computedStrain = try XCTUnwrap(refillShown.first?.strain)
            XCTAssertEqual(refillShown.first?.avgHr, 140, "the import's own average stays")
            XCTAssertNotEqual(computedStrain, canonicalStrain)
            let refillFills = try await reopenedStore.workoutHeartRateFills(deviceId: WorkoutSource.healthConnectSource,
                                                                            from: travelEpoch, to: travelEpoch)
            XCTAssertEqual(refillFills[fillKey]?.restingHrUsed, 48)
        }
    }

    func testGateTimezoneMatrixCoversBeforeFourDaytimeAndWithheldHealthConnectAcrossAllSixZones() async throws {
        let zones: [(id: String, offsetSec: Int)] = [
            ("UTC", 0),
            ("Etc/GMT-7", 7 * 3_600),
            ("Etc/GMT-8", 8 * 3_600),
            ("Etc/GMT-11", 11 * 3_600),
            ("Etc/GMT-12", 12 * 3_600),
            ("Australia/Perth", 8 * 3_600),
        ]
        // Fixed cross-offset workout recorded at 2026-11-24 00:26:00 +08:00 (2026-11-23 16:26:00 UTC).
        let crossOffsetHcStart = 1_795_451_160
        for zone in zones {
            HostTimeZone.reset()
            HostTimeZone.configure(tzId: zone.id, tzOffsetSec: zone.offsetSec, transitions: nil)
            let store = try await WhoopStore.inMemory()
            let reader = StoreReader(store: store, activeDeviceId: "whoop-strap", registeredWhoopIds: ["whoop-strap"])

            let strapEarlyStart = try localTimestamp(day: "2026-12-24", hour: 0, minute: 26)
            let strapDaytimeStart = try localTimestamp(day: "2026-12-10", hour: 9, minute: 30)

            _ = try await store.upsertWorkouts([morningRun(start: strapEarlyStart),
                                                morningRun(start: strapDaytimeStart),
                                                morningRun(start: crossOffsetHcStart)],
                                               deviceId: WorkoutSource.healthConnectSource)
            for start in [strapEarlyStart, strapDaytimeStart, crossOffsetHcStart] {
                try await WorkoutHeartRateFills.fileHealthConnectMinutes(store: store, startTs: start, sport: "Running",
                                                                        samples: minuteSamples(start: start))
            }

            _ = try await store.upsertDailyMetrics([dailyRow(day: "2026-12-23", restingHr: 55),
                                                    dailyRow(day: "2026-12-10", restingHr: 58)],
                                                   deviceId: "whoop-strap")
            _ = try await store.upsertDailyMetrics([dailyRow(day: "2026-11-23", restingHr: 64),
                                                    dailyRow(day: "2026-11-24", restingHr: 54),
                                                    dailyRow(day: "2026-11-25", restingHr: 66)],
                                                   deviceId: WorkoutSource.healthConnectSource)

            let outcome = try await WorkoutHeartRateFills.fillHealthConnect(reader: reader,
                                                                            from: crossOffsetHcStart - 60,
                                                                            to: strapEarlyStart + 60,
                                                                            maxHR: 190)
            XCTAssertEqual(outcome.filled, 3, "zone=\(zone.id)")

            for (start, expectedRhr) in [(strapEarlyStart, 55.0), (strapDaytimeStart, 58.0)] {
                let rows = try await store.workouts(deviceId: WorkoutSource.healthConnectSource,
                                                    from: start - 60, to: start + 60, limit: 10, offset: 0)
                let shown = await WorkoutHeartRateFills.overlay(rows, store: store)
                XCTAssertNotNil(shown.first?.strain, "zone=\(zone.id) start=\(start)")
                XCTAssertEqual(shown.first?.avgHr, 140, "the import's own average stays")
                let fills = try await store.workoutHeartRateFills(deviceId: WorkoutSource.healthConnectSource,
                                                                  from: start, to: start)
                let key = WorkoutKey(deviceId: WorkoutSource.healthConnectSource, startTs: start, sport: "Running")
                XCTAssertEqual(fills[key]?.restingHrUsed, expectedRhr, "zone=\(zone.id) start=\(start)")
            }

            let hcRows = try await store.workouts(deviceId: WorkoutSource.healthConnectSource,
                                                  from: crossOffsetHcStart - 60, to: crossOffsetHcStart + 60,
                                                  limit: 10, offset: 0)
            let hcShown = await WorkoutHeartRateFills.overlay(hcRows, store: store)
            XCTAssertNil(hcShown.first?.strain, "zone=\(zone.id)")
            XCTAssertEqual(hcShown.first?.avgHr, 140, "the import's own average stays")
            let hcFills = try await store.workoutHeartRateFills(deviceId: WorkoutSource.healthConnectSource,
                                                                from: crossOffsetHcStart, to: crossOffsetHcStart)
            let hcKey = WorkoutKey(deviceId: WorkoutSource.healthConnectSource, startTs: crossOffsetHcStart, sport: "Running")
            XCTAssertNil(hcFills[hcKey]?.restingHrUsed, "zone=\(zone.id)")
        }
    }
}
