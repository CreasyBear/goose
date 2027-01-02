import XCTest
@testable import StrandCore
import WhoopProtocol
import WhoopStore

/// Two hours in the night with a still strap that names 55 bpm every second, through the whole daily pass. Only the word
/// about skin contact tells the night in bed from the one on the table.
final class TableNightTests: XCTestCase {
    private let owner = "strap"
    private let start = HostTimeZone.startOfDayEpoch(for: Date()) - 86_400 - 3_600

    private func afterThePass(_ contact: StandardHRContact, events: [WhoopEvent] = []) async throws -> WhoopStore {
        let store = try await WhoopStore.inMemory()
        let readings = (0..<7_200).map {
            StandardHRReading(recvMs: Int64(start + $0) * 1000, bpm: 55, rr: [], contact: contact)
        }
        _ = try await store.insert(StandardHRMapping.rows(of: readings, channel: .whoop5Standard, before: nil).streams,
                                   deviceId: owner, clock: .phoneReceipt)
        let gravity = (0..<7_200).map { GravitySample(ts: start + $0, x: 0, y: 0, z: 1) }
        _ = try await store.insert(Streams(gravity: gravity, events: events), deviceId: owner, clock: .strapClockRaw)
        let profile = CoreAnalysis.Profile(age: 30, sex: "male", weightKg: 75, heightCm: 178, hrMaxOverride: 0)
        _ = await CoreAnalysis.run(store: store, deviceId: owner, profile: profile, days: 3)
        return store
    }

    private func nights(_ store: WhoopStore) async throws -> Int {
        try await store.sleepSessions(deviceId: owner + "-noop", from: start - 3_600, to: start + 7_200, limit: 4).count
    }

    func testTheNightInBedIsANight() async throws {
        let store = try await afterThePass(.supportedDetected)
        let found = try await nights(store)
        XCTAssertEqual(found, 1, "without this the test below would prove nothing")
    }

    func testTheStrapOnTheTableHasNoHeartRateNoSleepAndNoEffort() async throws {
        // The strap has also said that it was taken off, and never that it is on again.
        let store = try await afterThePass(.supportedNotDetected,
                                           events: [WhoopEvent(ts: start - 60, kind: "WRIST_OFF(10)", payload: [:])])
        let hr = try await store.hrSamples(deviceId: owner, from: 0, to: Int.max, limit: 10)
        XCTAssertEqual(hr, [])
        let found = try await nights(store)
        XCTAssertEqual(found, 0)
        let days = try await store.dailyMetrics(deviceId: owner + "-noop", from: "0000-01-01", to: "9999-12-31")
        XCTAssertEqual(days.compactMap(\.strain), [])
        XCTAssertEqual(days.compactMap(\.totalSleepMin), [])
    }

    /// A reader without heart rates at hand looks them up in pieces. The run that ends the stretch lies on a border here.
    func testAStretchEndsWhereTheHeartRatesComeBack() async throws {
        let store = try await WhoopStore.inMemory()
        let said = StandardHRMapping.rows(of: [StandardHRReading(recvMs: 100_000, bpm: 55, rr: [], contact: .supportedNotDetected)],
                                          channel: nil, before: nil).streams
        _ = try await store.insert(said, deviceId: owner, clock: .phoneReceipt)
        let back = 100 + 6 * 3_600 - 100
        _ = try await store.insert(Streams(hr: (0...900).map { HRSample(ts: back + $0, bpm: 60) }), deviceId: owner,
                                   clock: .strapClockRaw)
        let off = try await OffWristTime.intervals(store: store, deviceId: owner, from: 0, to: 60_000)
        XCTAssertEqual(off.map { [$0.start, $0.end] }, [[100, back]])
    }
}
