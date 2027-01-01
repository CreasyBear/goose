import XCTest
import StrandCore
import StrandAnalytics
import WhoopStore
import WhoopProtocol

final class WorkoutPhysiologyTests: XCTestCase {
    func testRecordingDeviceWinsForBothCurveAndConfiguredZones() async throws {
        let store = try await WhoopStore.inMemory()
        let start = 1_793_001_600
        for (id, bpm) in [("active", 190), ("gym", 130), ("my-whoop", 170)] {
            try await store.insert(Streams(hr: (0..<20).map { HRSample(ts: start + $0 * 60, bpm: bpm) }), deviceId: id)
        }
        let reader = StoreReader(store: store, activeDeviceId: "active", registeredWhoopIds: ["gym"])
        let buckets = await WorkoutPhysiology.buckets(reader: reader, from: start, to: start + 1_200, source: "native-training:gym")
        XCTAssertFalse(buckets.isEmpty)
        XCTAssertTrue(buckets.allSatisfy { $0.bpm == 130 })
        let zones = HRZones.scheme(.reserve, profile: ValidatedHRProfile(restingHR: 40, maxHR: 190))   // zone 2 from 130, zone 5 from 175
        let minutes = await WorkoutPhysiology.zoneMinutes(reader: reader, from: start, to: start + 1_200,
            zoneSet: zones, source: "native-training:gym")
        XCTAssertEqual(minutes, [0, 20, 0, 0, 0], "the active strap's zone-five trace must not leak into the gym strap's session")
        let detected = await WorkoutPhysiology.buckets(reader: reader, from: start, to: start + 1_200, source: "gym-noop")
        XCTAssertEqual(detected, buckets)
    }

    /// 40 per cent of a 30 minute session is 12 minutes, not 40; what the shares leave out is said.
    func testImportedSharesBecomeMinutesOfTheSession() throws {
        let zones = try XCTUnwrap(WorkoutZones.importedMinutes(#"{"z1":20,"z2":40,"z3":10}"#, durationSeconds: 1_800))
        XCTAssertEqual(zones.minutes, [6, 12, 3, 0, 0])
        XCTAssertEqual(zones.restMinutes, 9, accuracy: 1e-9)
        XCTAssertEqual(zones.unknownZones, [4, 5], "the import said nothing of them, and that is not none")
        XCTAssertNil(WorkoutZones.importedMinutes(#"{"z1":20}"#, durationSeconds: 0))
        XCTAssertNil(WorkoutZones.importedMinutes(nil, durationSeconds: 1_800))
    }

    func testUnknownOrReversedWindowsRemainUnmeasured() async throws {
        let store = try await WhoopStore.inMemory()
        let reader = StoreReader(store: store, activeDeviceId: "active", registeredWhoopIds: [])
        let zones = HRZones.scheme(.reserve, profile: ValidatedHRProfile(restingHR: 60, maxHR: 190))
        let missing = await WorkoutPhysiology.zoneMinutes(reader: reader, from: 1, to: 100, zoneSet: zones)
        XCTAssertNil(missing)
        let reversed = await WorkoutPhysiology.buckets(reader: reader, from: 100, to: 1)
        XCTAssertTrue(reversed.isEmpty)
        XCTAssertEqual(WorkoutPhysiology.deviceIds(source: "manual", activeStrapId: "active", importedIds: ["active", "my-whoop"]), ["active", "my-whoop"])
        XCTAssertEqual(WorkoutPhysiology.deviceIds(source: WorkoutSource.ouraSource, activeStrapId: "active", importedIds: ["active", "my-whoop"]), ["active", "my-whoop", WorkoutSource.ouraSource])
    }
}
