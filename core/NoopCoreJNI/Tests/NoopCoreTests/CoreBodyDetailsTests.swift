import Foundation
@testable import NoopCore
import StrandAnalytics
import StrandCore
import WhoopProtocol
import WhoopStore
import XCTest

/// The wearer's body in the store (K069), on a real store and through the real pass.
@MainActor
final class CoreBodyDetailsTests: XCTestCase {
    private let owner = "whoop-SYNTH02"
    private var computed: String { owner + "-noop" }
    /// What an iPhone without body details hands the pass, and what it stored before recipe 36.
    private let madeUp = CoreAnalysis.Profile(age: 30, sex: "", weightKg: 70, heightCm: 175, hrMaxOverride: 0)

    override func setUp() {
        super.setUp()
        MainActor.assumeIsolated { CoreAnalysis.Background.resetForTesting(background: false) }
    }

    override func tearDown() {
        MainActor.assumeIsolated { CoreAnalysis.Background.resetForTesting(background: true) }
        super.tearDown()
    }

    private func midnight(_ ago: Int) -> Int {
        let date = Calendar.current.date(byAdding: .day, value: -ago, to: Calendar.current.startOfDay(for: Date()))!
        return Int(date.timeIntervalSince1970)
    }

    /// An hour at 150 and an hour at 80 in the afternoon, and no night before it.
    private func wornAfternoon(_ store: WhoopStore, ago: Int) async throws -> String {
        let noon = midnight(ago) + 14 * 3_600
        let hr = stride(from: noon, to: noon + 7_200, by: 5).map { HRSample(ts: $0, bpm: $0 < noon + 3_600 ? 150 : 80) }
        try await store.insert(Streams(hr: hr), deviceId: owner, clock: .strapClockRaw)
        return HostTimeZone.dayKey(forEpoch: noon)
    }

    /// A night the strap staged itself, and an hour at 150 that afternoon.
    private func wornDay(_ store: WhoopStore, ago: Int) async throws -> String {
        let start = midnight(ago), wake = start + 475 * 60, noon = start + 14 * 3_600
        let stages = AnalyticsEngine.encodeStages([.init(start: start, end: start + 5_400, stage: "deep"),
                                                   .init(start: start + 5_400, end: wake, stage: "light")])
        _ = try await store.upsertSleepSessions([
            CachedSleepSession(startTs: start, endTs: wake, efficiency: 1, restingHr: 55, avgHrv: 35, stagesJSON: stages,
                               deviceId: owner)], deviceId: owner)
        let night = stride(from: start, to: wake, by: 30).map { HRSample(ts: $0, bpm: 55) }
        let hour = stride(from: noon, to: noon + 3_600, by: 5).map { HRSample(ts: $0, bpm: 150) }
        try await store.insert(Streams(hr: night + hour), deviceId: owner, clock: .strapClockRaw)
        return HostTimeZone.dayKey(forEpoch: noon)
    }

    private func row(_ store: WhoopStore, _ day: String) async throws -> DailyMetric {
        let rows = try await store.dailyMetrics(deviceId: computed, from: day, to: day)
        return try XCTUnwrap(rows.first)
    }

    /// The whole road of one iPhone: the made-up person scores no strain and is not kept; energy is still given; the
    /// day gets its strain once the wearer has said who they are, though it was already stored.
    func testAMadeUpBodyScoresNothingUntilTheWearerEntersTheirs() async throws {
        let store = try await WhoopStore.inMemory()
        let day = try await wornDay(store, ago: 2)
        _ = await CoreAnalysis.run(store: store, deviceId: owner, profile: madeUp, days: 5)
        XCTAssertEqual(CoreAnalysis.bodyDetails(from: store), BodyDetails())
        let without = try await row(store, day)
        XCTAssertEqual(without.restingHr, 55)
        XCTAssertNil(without.strain)
        XCTAssertGreaterThan(without.activeKcalEst ?? 0, 0)

        let mine = BodyDetails(weightKg: 82, heightCm: 181, ageYears: 41, sex: "male")
        try CoreAnalysis.saveBodyDetailsChecked(mine, to: store)
        // A pass begun with the record as it was before: the wearer's newer one stands, and is what it scores with.
        _ = await CoreAnalysis.run(store: store, deviceId: owner, profile: madeUp, days: 1)
        XCTAssertEqual(CoreAnalysis.bodyDetails(from: store), mine)
        let with = try await row(store, day)
        XCTAssertGreaterThan(with.strain ?? 0, 0, "a day older than the pass's window is owed its strain")
    }

    /// A day worn after a night that was not. With nights around it the strain stands on them and the answer names
    /// them; with no night at all there is no strain, and the answer says that this is why.
    func testAMissedNightTakesTheNightsAroundItAndNoNightTakesNothing() async throws {
        let mine = CoreAnalysis.Profile(age: 41, sex: "male", weightKg: 82, heightCm: 181, hrMaxOverride: 0)
        let store = try await WhoopStore.inMemory()
        let reader = StoreReader(store: store, activeDeviceId: owner, registeredWhoopIds: [])
        let before = try await wornDay(store, ago: 4), missed = try await wornAfternoon(store, ago: 2)
        _ = await CoreAnalysis.run(store: store, deviceId: owner, profile: mine, days: 6)
        let scored = try await row(store, missed)
        XCTAssertNil(scored.restingHr, "the night was not worn, and no rate is written down for it")
        XCTAssertGreaterThan(scored.strain ?? 0, 0)
        let day = await CoreRead.day(missed, reader: reader)
        XCTAssertEqual(day?.effortRestingHeartRate, RestingHeartRate(bpm: 55, source: .nightsAround, nights: 1,
                                                                     firstNight: before, lastNight: before))
        let rate = try await CoreRead.restingHeartRate(for: missed, reader: reader)
        XCTAssertEqual(rate, 55)
        // The day's zones stand between the same two rates as its strain (192 − 0.007 × 41² is 180).
        let zones = try await CoreRead.heartRateZones(for: missed, reader: reader)
        XCTAssertEqual(zones, HRZones.scheme(.reserve, profile: .init(restingHR: 55, maxHR: 180)))
        // A workout that runs past midnight keeps the zones of the day it began on.
        let evening = try XCTUnwrap(HostTimeZone.dayBoundsEpoch(forDayKey: missed)).end - 1_800
        let running = try await CoreRead.heartRateZones(forWorkoutFrom: evening, reader: reader)
        XCTAssertEqual(running, zones)

        let empty = try await WhoopStore.inMemory()
        let only = try await wornAfternoon(empty, ago: 2)
        _ = await CoreAnalysis.run(store: empty, deviceId: owner, profile: mine, days: 6)
        let unscored = try await row(empty, only)
        XCTAssertNil(unscored.strain)
        let answer = await CoreRead.day(only, reader: StoreReader(store: empty, activeDeviceId: owner, registeredWhoopIds: []))
        XCTAssertEqual(answer?.effortRefusal, .noRestingHeartRate)
    }

    /// Somebody can be 30 years, 70 kg and 175 cm. Once they say so it is theirs.
    func testTheSamePersonEnteredByHandIsReal() async throws {
        let store = try await WhoopStore.inMemory()
        let mine = BodyDetails(weightKg: 70, heightCm: 175, ageYears: 30)
        try CoreAnalysis.saveBodyDetailsChecked(mine, to: store)
        XCTAssertEqual(CoreAnalysis.bodyDetails(from: store), mine)
    }

    func testAndroidReadsAndWritesTheSameRecord() async throws {
        let store = try await WhoopStore.inMemory()
        let reader = StoreReader(store: store, activeDeviceId: owner, registeredWhoopIds: [])
        let snapshot = GooseClock.fixed(instant: Date(timeIntervalSince1970: 1_791_158_400), zone: .gmt).snapshot()
        func call(_ op: String, _ args: [String: Any]) async throws -> [String: Any] {
            let answer = await CoreScoreOps.run(op, args: args, reader: reader, store: store, snapshot: snapshot)
            let text = try XCTUnwrap(answer)
            return try XCTUnwrap(JSONSerialization.jsonObject(with: Data(text.utf8)) as? [String: Any], text)
        }
        let empty = try await call("read.body", [:])
        XCTAssertEqual(empty["missing"] as? [String], ["weight", "height", "birthDate", "sex"])
        XCTAssertNil(empty["weightKg"])
        let written = try await call("write.body", ["weightKg": 82.5, "ageYears": 41, "sex": "", "heightCm": NSNull()])
        XCTAssertEqual(written["missing"] as? [String], ["height", "sex"])
        XCTAssertEqual(CoreAnalysis.bodyDetails(from: store), BodyDetails(weightKg: 82.5, ageYears: 41))
        let refused = try await call("write.body", ["weightKg": "heavy"])
        XCTAssertEqual(refused["error"] as? String, "invalid")
        XCTAssertEqual(CoreAnalysis.bodyDetails(from: store).weightKg, 82.5, "a refused write changes nothing")
    }
}
