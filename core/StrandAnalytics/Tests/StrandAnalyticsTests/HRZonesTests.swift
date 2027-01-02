import XCTest
@testable import StrandAnalytics
import WhoopProtocol

/// One rule for a heart-rate zone (K096): a share of the room between the resting and the maximum heart rate.
final class HRZonesTests: XCTestCase {

    /// Zone 1 from 105, then 124, 143, 162 and 181, up to 200.
    private let wide = HRZones.scheme(.reserve, profile: ValidatedHRProfile(restingHR: 10, maxHR: 200))

    /// The contract's own example: resting 60, maximum 190, zone 3 starts at 151 (STRAIN-011).
    func testTheRangesInBeats() throws {
        let set = HRZones.scheme(.reserve, profile: ValidatedHRProfile(restingHR: 60, maxHR: 190))
        XCTAssertEqual(set.zones.map(\.firstBpm), [125, 138, 151, 164, 177])
        XCTAssertEqual(set.zones.map(\.lastBpm), [137, 150, 163, 176, 190])
        XCTAssertEqual(set.zoneNumber(forBPM: 124), 0)
        XCTAssertEqual(set.zoneNumber(forBPM: 150), 2)
        XCTAssertEqual(set.zoneNumber(forBPM: 151), 3)
        XCTAssertEqual(set.zoneNumber(forBPM: 205), 5, "above the maximum is still zone 5")
        for i in 0..<4 { XCTAssertEqual(set.zones[i].upper, set.zones[i + 1].lower) }
    }

    func testWithoutBothEndsThereAreNoZones() {
        XCTAssertNil(ValidatedHRProfile(validatingRestingHR: nil, maxHR: 190))
        XCTAssertNil(ValidatedHRProfile(validatingRestingHR: 60, maxHR: nil))
        XCTAssertNil(ValidatedHRProfile(validatingRestingHR: 60, maxHR: 60))
        XCTAssertNil(ValidatedHRProfile(validatingRestingHR: 0, maxHR: 190))
        XCTAssertNil(HRZones.validatedCustomPolicy(edges: [120, 140, 135, 160, 180], maxHR: 190))
    }

    func testPercentMaxReserveAndCustomPoliciesDifferAtZoneEdges() throws {
        let profile = ValidatedHRProfile(restingHR: 60, maxHR: 200)
        let reserve = HRZones.scheme(.reserve, profile: profile)
        let pctMax = HRZones.scheme(.percentMax, profile: profile)
        let customPolicy = try XCTUnwrap(HRZones.validatedCustomPolicy(edges: [115, 135, 155, 172, 186], maxHR: 200))
        let custom = HRZones.scheme(customPolicy, profile: profile)
        // Zone 1 lower edge: reserve = 130, percentMax = 100, custom = 115.
        XCTAssertEqual(reserve.zones.map(\.firstBpm), [130, 144, 158, 172, 186])
        XCTAssertEqual(pctMax.zones.map(\.firstBpm), [100, 120, 140, 160, 180])
        XCTAssertEqual(custom.zones.map(\.firstBpm), [115, 135, 155, 172, 186])
        XCTAssertEqual(reserve.zoneNumber(forBPM: 129), 0)
        XCTAssertEqual(reserve.zoneNumber(forBPM: 130), 1)
        XCTAssertEqual(pctMax.zoneNumber(forBPM: 99), 0)
        XCTAssertEqual(pctMax.zoneNumber(forBPM: 100), 1)
        XCTAssertEqual(custom.zoneNumber(forBPM: 114), 0)
        XCTAssertEqual(custom.zoneNumber(forBPM: 115), 1)
    }

    /// One heart rate has one zone whoever asks: the set a page draws, a running workout, the strain score, a detected
    /// workout, an activity suggestion and, but for its lower edge, Healthspan.
    func testOneHeartRateHasOneZoneEverywhere() throws {
        for (resting, maximum) in [(60, 190), (47, 183), (55, 200), (71, 166)] {
            let rest = Double(resting), top = Double(maximum), reserve = top - rest
            let set = HRZones.scheme(.reserve, profile: ValidatedHRProfile(restingHR: rest, maxHR: top))
            for bpm in 40...210 {
                let rate = Double(bpm), zone = set.zoneNumber(forBPM: rate)
                XCTAssertEqual(StrainScorer.zoneBucket(rate, restingHR: rest, hrReserve: reserve), zone, "score at \(bpm)")
                XCTAssertEqual(StrainScorer.zoneWeight(rate, restingHR: rest, hrReserve: reserve), zone, "weight at \(bpm)")
                XCTAssertEqual(set.zones.first { ($0.firstBpm...max($0.firstBpm, $0.lastBpm)).contains(bpm) }?.number
                                   ?? (bpm > maximum ? 5 : 0), zone, "the range shown at \(bpm)")
                var running = WorkoutRecordingTimeline(zones: set)
                running.recordHeartRate(bpm, at: 0)
                XCTAssertEqual(running.readings.first?.zone, zone, "a running workout at \(bpm)")
                let minute = ActivityCandidates.Minute(ts: 0, bpm: rate, steps: nil, walkSeconds: nil, runSeconds: nil,
                                                       classSeconds: nil, asleep: false)
                XCTAssertEqual(ActivityCandidates.edwardsLoad([minute], restingHR: resting, hrMax: maximum),
                               Double(zone), "suggestion at \(bpm)")
                let span = [HRSample(ts: 0, bpm: bpm), HRSample(ts: 60, bpm: bpm)]
                let healthspan = try XCTUnwrap(HealthspanEngine.zoneMinutes(hr: span, restingHR: rest, maxHR: top))
                XCTAssertEqual(healthspan.zone45 > 0, zone >= 4, "Healthspan at \(bpm)")
                if zone >= 1 && zone <= 3 { XCTAssertGreaterThan(healthspan.zone13, 0, "Healthspan at \(bpm)") }
            }
        }
    }

    func testTimeInZoneAccountsForAllTime() {
        let zs = wide
        // 1 Hz samples: 3 in z1 (110), 2 in z3 (150), 1 below (90).
        let hr = [
            HRSample(ts: 0, bpm: 110),
            HRSample(ts: 1, bpm: 110),
            HRSample(ts: 2, bpm: 110),
            HRSample(ts: 3, bpm: 150),
            HRSample(ts: 4, bpm: 150),
            HRSample(ts: 5, bpm: 90),
        ]
        let tiz = HRZones.timeInZone(hr, zoneSet: zs)
        // Each of the first 5 samples holds 1 s; tail (90 bpm) gets median gap (1 s).
        XCTAssertEqual(tiz.seconds(inZone: 1), 3.0, accuracy: 1e-9)
        XCTAssertEqual(tiz.seconds(inZone: 3), 2.0, accuracy: 1e-9)
        XCTAssertEqual(tiz.belowZone1, 1.0, accuracy: 1e-9)
        XCTAssertEqual(tiz.seconds(inZone: 2), 0.0, accuracy: 1e-9)
        XCTAssertEqual(tiz.total, 6.0, accuracy: 1e-9)
    }

    func testTimeInZoneEmpty() {
        let zs = wide
        let tiz = HRZones.timeInZone([], zoneSet: zs)
        XCTAssertEqual(tiz.total, 0.0)
    }

    func testTimeInZoneSortsDefensively() {
        let zs = wide
        // Out-of-order, evenly-spaced (1 s) input must sort then partition correctly:
        // ts 0,1,2 at 110 bpm (zone 1) → 3 s in zone 1 (each holds 1 s incl. the tail).
        let hr = [
            HRSample(ts: 2, bpm: 110),
            HRSample(ts: 0, bpm: 110),
            HRSample(ts: 1, bpm: 110),
        ]
        let tiz = HRZones.timeInZone(hr, zoneSet: zs)
        XCTAssertEqual(tiz.seconds(inZone: 1), 3.0, accuracy: 1e-9)
        XCTAssertEqual(tiz.total, 3.0, accuracy: 1e-9)  // all time accounted for
    }

    func testTimeInZoneCapsHugePositiveGap() {
        let zs = wide
        // Three 1 Hz zone-1 samples (median gap 1 s), then one sample an HOUR later. The 3600 s
        // gap before the last sample must be capped at the median (1 s) — as the comment promises —
        // not credited in full, so one wear gap / sparse stretch can't blow up a bucket.
        let hr = [
            HRSample(ts: 0, bpm: 110),
            HRSample(ts: 1, bpm: 110),
            HRSample(ts: 2, bpm: 110),
            HRSample(ts: 3602, bpm: 110),
        ]
        let tiz = HRZones.timeInZone(hr, zoneSet: zs)
        XCTAssertLessThan(tiz.total, 10.0,
                          "a huge inter-sample gap must be capped at the median, not credited in full")
        XCTAssertEqual(tiz.seconds(inZone: 1), tiz.total, accuracy: 1e-9)  // all of it is zone 1
    }
}
