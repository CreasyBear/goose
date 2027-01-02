import Foundation
@testable import NoopCore
import StrandAnalytics
import StrandCore
import WhoopProtocol
import WhoopStore
import XCTest

/// What the user corrected, after the scorer has run again over the same readings.
@MainActor
final class CoreRecordScoringTests: XCTestCase {
    private let strap = "whoop-SYNTH02"
    private var owner: String { strap + "-noop" }
    private let profile = CoreAnalysis.Profile(age: 40, sex: "male", weightKg: 80, heightCm: 180,
                                               hrMaxOverride: 0, stepTicksPerStep: 1.2)

    override func setUp() {
        super.setUp()
        MainActor.assumeIsolated { CoreAnalysis.Background.resetForTesting(background: false) }
    }

    override func tearDown() {
        MainActor.assumeIsolated { CoreAnalysis.Background.resetForTesting(background: true) }
        super.tearDown()
    }

    private func score(_ store: WhoopStore) async {
        var settings = CoreAnalysis.loadLastSettings(from: store)
        settings.sleepStagerMethod = .v2
        _ = await CoreAnalysis.run(store: store, deviceId: strap, profile: profile, settings: settings, days: 5)
    }

    private func nights(_ store: WhoopStore, _ start: Int) async throws -> [CachedSleepSession] {
        try await store.sleepSessions(deviceId: owner, from: start - 7200, to: start + 86_400, limit: 20)
    }

    private func change(_ action: [String: Any], _ row: CachedSleepSession, _ store: WhoopStore) async throws -> [String: Any] {
        let ref = NightRef(ownerId: owner, startTs: row.effectiveStartTs, endTs: row.endTs, originKind: "computedFromStrap",
                           logicalDay: HostTimeZone.dayKey(forEpoch: row.endTs), groupStartTs: row.effectiveStartTs,
                           groupEndTs: row.endTs)
        let wire = action.merging(["nightRef": try JSONSerialization.jsonObject(with: Data(CoreRead.json(ref).utf8))]) { $1 }
        let answer = await CoreWrite.run("write.sleepMutation", json: String(decoding: try JSONSerialization.data(withJSONObject: wire),
                                                                              as: UTF8.self), store: store)
        return try XCTUnwrap(JSONSerialization.jsonObject(with: Data(answer.utf8)) as? [String: Any], answer)
    }

    /// The wearer sets a nap in the evening, then the strap finds the night that began during it. The night is there in
    /// the morning, whole, the nap is as it was set, and the minutes they share count once.
    func testANapSetByHandDoesNotRemoveTheNightThatBeganDuringIt() async throws {
        let store = try await WhoopStore.inMemory()
        let twoDaysAgo = HostTimeZone.dayKey(forEpoch: Int(Date().timeIntervalSince1970) - 2 * 86_400)
        let midnight = try XCTUnwrap(HostTimeZone.startOfDayEpoch(forDayKey: twoDaysAgo))
        let onset = midnight - 70 * 60, wake = midnight + 410 * 60
        let stages = AnalyticsEngine.encodeStages([.init(start: onset, end: onset + 5400, stage: "deep"),
                                                   .init(start: onset + 5400, end: wake, stage: "light")])
        _ = try await store.upsertSleepSessions([CachedSleepSession(startTs: onset, endTs: wake, efficiency: 1, restingHr: 55,
                                                                    avgHrv: 35, stagesJSON: stages)], deviceId: strap)
        try await store.insert(Streams(hr: stride(from: onset, to: wake, by: 30).map { HRSample(ts: $0, bpm: 55) }),
                               deviceId: strap, clock: .strapClockRaw)
        // The last one, 22:30 to 23:00, is as the iPhone stored it before: under the import's id, with no stages at all.
        for (minutes, staged) in [(30, true), (60, true), (30, false)] {
            let owner = staged ? self.owner : "my-whoop"
            let nap = CachedSleepSession(startTs: midnight - 90 * 60, endTs: midnight - (90 - minutes) * 60,
                                         efficiency: staged ? 1 : nil, restingHr: nil, avgHrv: nil,
                                         stagesJSON: staged ? AnalyticsEngine.encodeStages(
                                             [.init(start: midnight - 90 * 60, end: midnight - (90 - minutes) * 60, stage: "asleep")]) : nil,
                                         userEdited: true)
            _ = try await store.deleteSleepSession(deviceId: self.owner, startTs: nap.startTs)
            _ = try await store.upsertSleepSessions([nap], deviceId: owner)
            await score(store)
            await score(store)
            let stored = try await nights(store, midnight)
            let reader = StoreReader(store: store, activeDeviceId: strap, registeredWhoopIds: [strap])
            let naps = await CoreRead.naps(from: midnight - 86_400, to: midnight + 86_400, reader: reader)
            XCTAssertEqual(naps.map(\.startTs), [nap.startTs])
            XCTAssertEqual(naps.map(\.endTs), [nap.endTs])
            XCTAssertEqual(naps.map(\.asleepMinutes), [staged ? Double(minutes) : 0])
            XCTAssertEqual(naps.map(\.measured), [staged])
            let night = try XCTUnwrap(stored.first { !$0.userEdited }, "the night has to be stored beside a nap of \(minutes) min")
            XCTAssertGreaterThan(night.endTs - night.effectiveStartTs, 6 * 3600)
            let nights = await CoreRead.nights(from: midnight - 86_400, to: midnight + 86_400, reader: reader)
            XCTAssertEqual(nights.count, 1)
            let shown = try XCTUnwrap(nights.first)
            XCTAssertGreaterThan(shown.endTs - shown.startTs, 6 * 3600)
            XCTAssertGreaterThan(shown.startTs, nap.startTs, "the nap is no part of the night")
            let shared = Double(max(0, nap.endTs - max(nap.startTs, shown.startTs))) / 60
            XCTAssertGreaterThan(shared, 0, "this case needs a nap that reaches into the night")
            XCTAssertEqual(try XCTUnwrap(naps.first).countedMinutes, staged ? Double(minutes) - shared : 0, accuracy: 0.01)
        }
    }

    func testANightThatWasEditedAndDeletedDoesNotComeBack() async throws {
        let store = try await WhoopStore.inMemory()
        let twoDaysAgo = HostTimeZone.dayKey(forEpoch: Int(Date().timeIntervalSince1970) - 2 * 86_400)
        let midnight = try XCTUnwrap(HostTimeZone.startOfDayEpoch(forDayKey: twoDaysAgo))
        // The strap's own record of the night stays in the store, so every scoring finds the night in it.
        let end = midnight + 475 * 60
        let stages = AnalyticsEngine.encodeStages([.init(start: midnight, end: midnight + 5400, stage: "deep"),
                                                   .init(start: midnight + 5400, end: end, stage: "light")])
        _ = try await store.upsertSleepSessions([CachedSleepSession(startTs: midnight, endTs: end, efficiency: 1, restingHr: 55,
                                                                    avgHrv: 35, stagesJSON: stages)], deviceId: strap)
        try await store.insert(Streams(hr: stride(from: midnight, to: end, by: 30).map { HRSample(ts: $0, bpm: 55) }),
                               deviceId: strap, clock: .strapClockRaw)
        await score(store)
        let first = try await nights(store, midnight)
        let night = try XCTUnwrap(first.first, "the scorer has to find the night, or this shows nothing")

        let edit = try await change(["action": "editByRef", "newStartTs": night.startTs, "newEndTs": night.endTs - 1800], night, store)
        XCTAssertEqual(edit["changed"] as? Bool, true, "\(edit)")
        await score(store)
        let kept = try await nights(store, midnight)
        XCTAssertEqual(kept.map(\.endTs), [night.endTs - 1800], "scoring again keeps what the user set, once")

        let deletion = try await change(["action": "deleteByRef"], XCTUnwrap(kept.first), store)
        XCTAssertEqual(deletion["count"] as? Int, 1, "\(deletion)")
        await score(store)
        let after = try await nights(store, midnight)
        XCTAssertEqual(after, [])
    }
}
