import XCTest
import WhoopProtocol
import WhoopStore
@testable import StrandAnalytics

final class WorkoutRecordingTimelineTests: XCTestCase {
    func testCurrentZoneStreakUsesOneClockAndResetsOnDropoutOrZoneChange() {
        var timeline = WorkoutRecordingTimeline(zoneUpperBPM: [120, 140, 160, 180, 200])
        timeline.recordHeartRate(125, at: 0)
        timeline.recordHeartRate(126, at: 5)
        XCTAssertEqual(timeline.currentZoneSeconds(at: 8), 8)
        XCTAssertEqual(timeline.currentZoneSeconds(at: 11), 0)
        timeline.recordHeartRate(125, at: 20)
        XCTAssertEqual(timeline.currentZoneSeconds(at: 22), 2)
        timeline.recordHeartRate(145, at: 23)
        XCTAssertEqual(timeline.currentZoneSeconds(at: 24), 1)
        XCTAssertEqual(timeline.currentZoneSeconds(at: 22), 0)
    }
    func testPauseHistorySurvivesRestoreWithoutResumingAManualPause() throws {
        var timeline = WorkoutRecordingTimeline()
        timeline.beginPause(atUnixSeconds: 100)
        timeline.beginPause(atUnixSeconds: 101)
        XCTAssertEqual(timeline.pauses?.count, 1)
        var restored = try JSONDecoder().decode(WorkoutRecordingTimeline.self, from: JSONEncoder().encode(timeline))
        XCTAssertNil(restored.pauses?.last?.endUnixSeconds)
        restored.endPause(atUnixSeconds: 130)
        restored.beginPause(atUnixSeconds: 150)
        restored.endPause(atUnixSeconds: 170)
        XCTAssertEqual(restored.pauses?.map { ($0.endUnixSeconds ?? 0) - $0.startUnixSeconds }, [30, 20])
        XCTAssertTrue(restored.isValid)
    }
    func testRollingPaceRequiresFiveSecondsAndExpires() {
        var timeline = WorkoutRecordingTimeline(splitLengthM: 1000)
        for second in 0...40 { timeline.recordDistance(Double(second * 4), at: Double(second), segment: 0) }
        XCTAssertEqual(timeline.currentSpeedMps(at: 40, lastFixAge: 0) ?? 0, 4, accuracy: 0.0001)
        XCTAssertNil(timeline.currentSpeedMps(at: 46, lastFixAge: 6))
        var short = WorkoutRecordingTimeline(splitLengthM: 1000)
        short.recordDistance(0, at: 0, segment: 0)
        short.recordDistance(8, at: 2, segment: 0)
        XCTAssertNil(short.currentSpeedMps(at: 2, lastFixAge: 0))
    }

    func testSplitCrossingIsInterpolatedAndTailIsPartial() {
        var timeline = WorkoutRecordingTimeline(splitLengthM: 1000)
        timeline.recordDistance(0, at: 0, segment: 0)
        timeline.recordDistance(900, at: 90, segment: 0)
        timeline.recordDistance(1100, at: 110, segment: 0)
        XCTAssertEqual(timeline.splits.first?.duration, 100)
        let tail = timeline.sections(at: 120).last
        XCTAssertEqual(tail?.distanceM, 100)
        XCTAssertEqual(tail?.duration, 20)
        XCTAssertEqual(tail?.partial, true)
    }

    func testManualPauseExcludesMissingLegAndResetsCurrentSpeed() {
        var timeline = WorkoutRecordingTimeline(splitLengthM: 1000)
        timeline.recordDistance(0, at: 0, segment: 0)
        timeline.recordDistance(900, at: 90, segment: 0)
        timeline.pause()
        XCTAssertNil(timeline.currentSpeedMps(at: 90, lastFixAge: 0))
        timeline.recordDistance(900, at: 91, segment: 1)
        timeline.recordDistance(1100, at: 111, segment: 1)
        XCTAssertEqual(timeline.splits.count, 1)
        XCTAssertEqual(timeline.splits[0].endSeconds, 101)
        XCTAssertFalse(timeline.splits[0].interrupted)
    }

    func testMeasurementGapNeverGetsInterpolatedIntoASplit() {
        var timeline = WorkoutRecordingTimeline(splitLengthM: 1000)
        timeline.recordDistance(0, at: 0, segment: 0)
        timeline.recordDistance(900, at: 90, segment: 0)
        timeline.recordDistance(900, at: 120, segment: 1)
        timeline.recordDistance(1100, at: 140, segment: 1)
        XCTAssertTrue(timeline.splits[0].interrupted)
        XCTAssertNil(timeline.splits[0].speedMps)
        XCTAssertEqual(timeline.splits[0].endSeconds, 130)
    }

    func testTimeOnlyManualLapsAreIndependentOfDistance() {
        var timeline = WorkoutRecordingTimeline()
        XCTAssertTrue(timeline.markLap(at: 60))
        XCTAssertFalse(timeline.markLap(at: 60))
        XCTAssertTrue(timeline.markLap(at: 120))
        XCTAssertEqual(timeline.laps.map(\.duration), [60, 60])
        XCTAssertTrue(timeline.laps.allSatisfy { $0.distanceM == nil })
        XCTAssertEqual(timeline.manualSections(at: 130).last?.duration, 10)
        XCTAssertTrue(timeline.sections(at: 130).isEmpty)
    }

    func testZonesKeepOriginalBoundsAndDoNotCreditDropoutsOrBelowZoneOne() throws {
        var timeline = WorkoutRecordingTimeline(zoneUpperBPM: [120, 140, 160, 180, 200],
                                                zoneLowerBPM: [100, 120, 140, 160, 180])
        timeline.recordHeartRate(90, at: 0)
        timeline.recordHeartRate(120, at: 5)
        timeline.recordHeartRate(170, at: 30)
        let restored = try JSONDecoder().decode(WorkoutRecordingTimeline.self, from: JSONEncoder().encode(timeline))
        XCTAssertEqual(restored.zoneSeconds(at: 60), [0, 10, 0, 10, 0])
        XCTAssertEqual(restored.zoneUpperBPM, [120, 140, 160, 180, 200])
    }

    func testMileSplitsAndManualLapsDoNotResetEachOther() {
        var timeline = WorkoutRecordingTimeline(splitLengthM: 1609.344)
        timeline.recordDistance(0, at: 0, segment: 0)
        timeline.recordDistance(800, at: 80, segment: 0)
        timeline.markLap(at: 80)
        timeline.recordDistance(1700, at: 170, segment: 0)
        XCTAssertEqual(timeline.splits.count, 1)
        XCTAssertEqual(timeline.splits[0].distanceM, 1609.344)
        XCTAssertEqual(timeline.manualSections(at: 170).last?.distanceM, 900)
    }

    func testInvalidAndOutOfOrderEvidenceIsIgnored() {
        var timeline = WorkoutRecordingTimeline(splitLengthM: .nan, zoneUpperBPM: [1, 2])
        timeline.recordDistance(0, at: 10, segment: 0)
        timeline.recordDistance(100, at: 5, segment: 0)
        timeline.recordDistance(.infinity, at: 20, segment: 0)
        timeline.recordHeartRate(301, at: 0)
        XCTAssertNil(timeline.splitLengthM)
        XCTAssertEqual(timeline.distanceM, 0)
        XCTAssertTrue(timeline.readings.isEmpty)
        XCTAssertTrue(timeline.zoneSeconds(at: 20).isEmpty)
    }
    func testElevationIsAttributedToTheSplitAndLapItWasClimbedIn() {
        var timeline = WorkoutRecordingTimeline(splitLengthM: 1000)
        XCTAssertNil(timeline.ascentM)
        timeline.recordDistance(0, at: 0, segment: 0)
        timeline.recordElevation(gainM: 3, lossM: 0)
        timeline.recordElevation(gainM: 3, lossM: 0)
        timeline.recordDistance(1000, at: 300, segment: 0)
        timeline.recordElevation(gainM: 0, lossM: 3)
        timeline.markLap(at: 400)
        timeline.recordElevation(gainM: 3, lossM: 0)
        timeline.recordDistance(1500, at: 450, segment: 0)
        XCTAssertEqual(timeline.ascentM, 9)
        XCTAssertEqual(timeline.descentM, 3)
        XCTAssertEqual(timeline.splits.map(\.ascentM), [6])
        XCTAssertEqual(timeline.splits.map(\.descentM), [0])
        let sections = timeline.sections(at: 450)
        XCTAssertEqual(sections.last?.ascentM, 3)
        XCTAssertEqual(sections.last?.descentM, 3)
        XCTAssertEqual(timeline.laps.map(\.ascentM), [6])
        XCTAssertEqual(timeline.laps.map(\.descentM), [3])
        XCTAssertEqual(timeline.manualSections(at: 450).last?.ascentM, 3)
        XCTAssertTrue(timeline.isValid)
    }
    func testFlatBarometerReadsZeroAndNoBarometerReadsNil() {
        var flat = WorkoutRecordingTimeline(splitLengthM: 1000)
        flat.recordElevation(gainM: 0, lossM: 0)
        flat.recordDistance(0, at: 0, segment: 0)
        flat.recordDistance(1000, at: 300, segment: 0)
        XCTAssertEqual(flat.ascentM, 0)
        XCTAssertEqual(flat.splits.first?.ascentM, 0)
        var none = WorkoutRecordingTimeline(splitLengthM: 1000)
        none.recordDistance(0, at: 0, segment: 0)
        none.recordDistance(1000, at: 300, segment: 0)
        XCTAssertNil(none.ascentM)
        XCTAssertNil(none.splits.first?.ascentM)
        none.recordElevation(gainM: .nan, lossM: 0)
        none.recordElevation(gainM: -3, lossM: 0)
        XCTAssertNil(none.ascentM)
    }
    func testElevationSurvivesRestoreAndOldPayloadsStillDecode() throws {
        var timeline = WorkoutRecordingTimeline(splitLengthM: 1000)
        timeline.recordDistance(0, at: 0, segment: 0)
        timeline.recordElevation(gainM: 3, lossM: 0)
        var restored = try JSONDecoder().decode(WorkoutRecordingTimeline.self, from: JSONEncoder().encode(timeline))
        restored.recordElevation(gainM: 3, lossM: 0)
        restored.recordDistance(1000, at: 300, segment: 0)
        XCTAssertEqual(restored.splits.first?.ascentM, 6)
        var plain = WorkoutRecordingTimeline(splitLengthM: 1000)
        plain.recordDistance(0, at: 0, segment: 0)
        plain.recordDistance(1000, at: 300, segment: 0)
        var json = try XCTUnwrap(JSONSerialization.jsonObject(with: JSONEncoder().encode(plain)) as? [String: Any])
        for key in ["ascentM", "descentM", "splitElevationStart", "lapElevationStart"] { json.removeValue(forKey: key) }
        let old = try JSONDecoder().decode(WorkoutRecordingTimeline.self,
                                           from: JSONSerialization.data(withJSONObject: json))
        XCTAssertNil(old.ascentM)
        XCTAssertEqual(old.splits.count, 1)
    }

    func testABeatWithoutKnownZonesIsInNone() {
        var unknown = WorkoutRecordingTimeline()
        unknown.recordHeartRate(150, at: 0)
        unknown.recordHeartRate(150, at: 5)
        XCTAssertEqual(unknown.readings.map(\.zone), [nil, nil])
        XCTAssertTrue(unknown.zoneSeconds(at: 6).isEmpty)
        XCTAssertEqual(unknown.currentZoneSeconds(at: 6), 0)
        var known = WorkoutRecordingTimeline(zoneUpperBPM: [120, 140, 160, 180, 200])
        known.recordHeartRate(210, at: 0)
        XCTAssertEqual(known.readings.map(\.zone), [5], "above the highest limit is still the highest zone")
    }

    func testTheClockRestsOnTheWallAndAPauseGoesIntoNoTotal() throws {
        let start = 1_785_000_000.0
        var workout = WorkoutRecordingTimeline(zoneUpperBPM: [120, 140, 160, 180, 200])
        workout.startUnixSeconds = start
        workout.sport = "Running"
        workout.take(pauses: [.init(startUnixSeconds: start + 600, endUnixSeconds: start + 900)],
                     readings: stride(from: 0.0, to: 2400, by: 5).map { .init(at: start + $0, bpm: (600..<900).contains($0) ? 190 : 130) })
        let once = workout
        workout.take(pauses: once.pauses ?? [], readings: [.init(at: start + 700, bpm: 190), .init(at: start + 2395, bpm: 190)])
        XCTAssertEqual(workout, once, "the same handed over again changes nothing")
        XCTAssertEqual(workout.activeSeconds(atUnixSeconds: start + 700), 600)
        XCTAssertEqual(workout.activeSeconds(atUnixSeconds: start + 2400), 2100)

        let row = try XCTUnwrap(workout.workout(endingAt: start + 2400, body: .init(
            profile: UserProfile(weightKg: 80, heightCm: 180, age: 40, sex: "male"), maxHR: 190, restingHR: 55)))
        XCTAssertEqual(row.startTs, Int(start))
        XCTAssertEqual(row.endTs, Int(start) + 2400)
        XCTAssertEqual(row.durationS, 2100)
        XCTAssertEqual(row.maxHr, 130, "the 190 of the pause is in no figure")
        XCTAssertEqual(row.avgHr, 130)
        var without = WorkoutRecordingTimeline(zoneUpperBPM: [120, 140, 160, 180, 200])
        without.startUnixSeconds = start
        without.sport = "Running"
        without.take(pauses: [], readings: stride(from: 0.0, to: 2100, by: 5).map { .init(at: start + $0, bpm: 130) })
        let plain = try XCTUnwrap(without.workout(endingAt: start + 2100, body: .init(
            profile: UserProfile(weightKg: 80, heightCm: 180, age: 40, sex: "male"), maxHR: 190, restingHR: 55)))
        XCTAssertNotNil(plain.strain)
        XCTAssertEqual(row.strain, plain.strain)
        XCTAssertEqual(row.energyKcal, plain.energyKcal)
        XCTAssertEqual(row.zonesJSON, plain.zonesJSON)
        let nobody = workout.workout(endingAt: start + 2400, body: .init(profile: nil, maxHR: nil, restingHR: nil))
        XCTAssertNil(nobody?.strain)
        XCTAssertNil(nobody?.energyKcal)
    }

    /// The live figure is the one Finish stores when it rests on heart rate. Without heart rate it is an estimate, says so,
    /// and Finish stores neither energy nor strain.
    func testEnergyWithoutHeartRateIsAnEstimateAndIsNotStored() throws {
        let start = 1_785_000_000.0
        let person = UserProfile(weightKg: 80, heightCm: 180, age: 40, sex: "male")
        let body = WorkoutRecordingTimeline.Body(profile: person, maxHR: 190, restingHR: 55, peakMET: 11)
        var worn = WorkoutRecordingTimeline()
        worn.startUnixSeconds = start
        worn.sport = "Cycling"
        var bare = worn
        worn.take(pauses: [], readings: stride(from: 0.0, through: 1800, by: 5).map { .init(at: start + $0, bpm: 140) })
        let live = try XCTUnwrap(worn.energy(atUnixSeconds: start + 1800, body: body))
        XCTAssertEqual(live.provenance, .heartRate)
        XCTAssertFalse(live.withoutHeartRate)
        let saved = try XCTUnwrap(worn.workout(endingAt: start + 1800, body: body))
        XCTAssertEqual(saved.energyKcal, live.kcal)

        let table = try XCTUnwrap(bare.energy(atUnixSeconds: start + 1800, body: body))
        XCTAssertEqual(table.provenance, .metTable)
        XCTAssertTrue(table.withoutHeartRate)
        let unworn = try XCTUnwrap(bare.workout(endingAt: start + 1800, body: body))
        XCTAssertEqual([unworn.energyKcal, unworn.strain, unworn.avgHr.map(Double.init)], [nil, nil, nil])
        XCTAssertNil(bare.energy(atUnixSeconds: start + 1800, body: .init(profile: nil, maxHR: nil, restingHR: nil)),
                     "no weight stands in for the wearer's")
        bare.sport = "Running"
        bare.recordDistance(5_000, atUnixSeconds: start + 1700)
        XCTAssertEqual(bare.energy(atUnixSeconds: start + 1800, body: body)?.provenance, .pace)
        XCTAssertNil(bare.workout(endingAt: start + 1800, body: body)?.energyKcal)
    }

    /// Two stray readings, or half of a ride, are no average, no peak, no zones and no energy.
    func testAWorkoutNeedsHeartRateInSeventyPercentOfItsMinutes() throws {
        let start = 1_785_000_000.0
        let body = WorkoutRecordingTimeline.Body(profile: UserProfile(weightKg: 80, heightCm: 180, age: 40, sex: "male"), maxHR: 190,
                                                 restingHR: 55, peakMET: 11)
        func ride(readingsFor minutes: Double) throws -> WorkoutRow {
            var ride = WorkoutRecordingTimeline(zoneUpperBPM: [100, 120, 140, 160, 190], zoneLowerBPM: [90, 100, 120, 140, 160])
            ride.startUnixSeconds = start
            ride.sport = "Cycling"
            ride.take(pauses: [], readings: stride(from: 0.0, to: minutes * 60, by: 5).map { .init(at: start + $0, bpm: 140) })
            return try XCTUnwrap(ride.workout(endingAt: start + 1800, body: body))
        }
        let half = try ride(readingsFor: 15), enough = try ride(readingsFor: 21)
        XCTAssertEqual([half.avgHr, half.maxHr], [nil, nil])
        XCTAssertNil(half.zonesJSON)
        XCTAssertNil(half.energyKcal)
        XCTAssertNotNil(half.strain, "strain has a rule of its own")
        XCTAssertEqual([enough.avgHr, enough.maxHr], [140, 140])
        XCTAssertNotNil(enough.zonesJSON)
        XCTAssertNotNil(enough.energyKcal)
    }

    func testStoredReadingsLeaveThePauseOut() {
        var workout = WorkoutRecordingTimeline()
        workout.startUnixSeconds = 1000
        workout.take(pauses: [.init(startUnixSeconds: 1100, endUnixSeconds: 1200)], readings: [])
        let left = workout.leavingOutPauses([1000, 1099, 1100, 1150, 1200, 1210].map { HRSample(ts: $0, bpm: 100) })
        XCTAssertEqual(left.map(\.ts), [1000, 1099, 1100, 1110])
    }
}
