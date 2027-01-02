import XCTest
@testable import StrandImport

final class HealthWritebackTests: XCTestCase {

    private let start = 1_700_000_000
    private var end: Int { start + 8 * 3600 }

    func testHeartRateIntervalAndPointShapesKeepTheSameValue() {
        let bucket = HealthWriteback.HeartRateBucket(startTs: start, bpm: 72.5)
        let interval = HealthWriteback.heartRateSamples(
            buckets: [bucket], encoding: .interval60Seconds, nowTs: start + 100)[0]
        let point = HealthWriteback.heartRateSamples(
            buckets: [bucket], encoding: .pointAtBucketMidpoint, nowTs: start + 100)[0]

        XCTAssertEqual(interval.startTs, start)
        XCTAssertEqual(interval.endTs, start + 60)
        XCTAssertEqual(point.startTs, start + 30)
        XCTAssertEqual(point.endTs, start + 30)
        XCTAssertEqual(interval.bpm, point.bpm)
        XCTAssertEqual(interval.bucketTs, point.bucketTs)
    }

    func testHeartRatePlannerClampsFutureEdgeAndRejectsInvalidValues() {
        let buckets = [
            HealthWriteback.HeartRateBucket(startTs: start, bpm: 70),
            .init(startTs: start + 60, bpm: .nan),
            .init(startTs: start + 120, bpm: 0),
            .init(startTs: start + 180, bpm: 75),
        ]
        let interval = HealthWriteback.heartRateSamples(
            buckets: buckets, encoding: .interval60Seconds, nowTs: start + 20)
        let point = HealthWriteback.heartRateSamples(
            buckets: buckets, encoding: .pointAtBucketMidpoint, nowTs: start + 20)
        XCTAssertEqual(interval, [.init(bucketTs: start, startTs: start, endTs: start + 20, bpm: 70)])
        XCTAssertEqual(point, [.init(bucketTs: start, startTs: start + 20, endTs: start + 20, bpm: 70)])
    }

    func testHeartRateExperimentChoosesTwoDenseNonOverlappingWindows() {
        let buckets = (0..<240).map {
            HealthWriteback.HeartRateBucket(startTs: start + $0 * 60, bpm: 60 + Double($0 % 20))
        }
        XCTAssertEqual(HealthWriteback.heartRateExperimentWindows(buckets: buckets), [
            .init(startTs: start, endTs: start + 120 * 60),
            .init(startTs: start + 120 * 60, endTs: start + 240 * 60),
        ])
    }

    func testHeartRateExperimentRefusesSparseInput() {
        let buckets = stride(from: 0, to: 240, by: 3).map {
            HealthWriteback.HeartRateBucket(startTs: start + $0 * 60, bpm: 70)
        }
        XCTAssertEqual(HealthWriteback.heartRateExperimentWindows(buckets: buckets), [])
    }

    func testHeartRateMigrationChunksBackwardAndStopsAtFloor() {
        let twoDays = 2 * 86_400
        let first = HealthWriteback.heartRateMigrationChunk(
            endTs: start + 30 * 86_400, floorTs: start, chunkDays: 14)
        XCTAssertEqual(first, .init(
            window: .init(startTs: start + 16 * 86_400, endTs: start + 30 * 86_400),
            completesMigration: false))

        let final = HealthWriteback.heartRateMigrationChunk(
            endTs: start + twoDays, floorTs: start, chunkDays: 14)
        XCTAssertEqual(final, .init(
            window: .init(startTs: start, endTs: start + twoDays),
            completesMigration: true))
        XCTAssertNil(HealthWriteback.heartRateMigrationChunk(endTs: start, floorTs: start))
    }

    // MARK: - HRV/SDNN repair (#hrv-sdnn-truncation)

    /// The repair is a SECOND writer of the nightly-vitals samples. If it spelled the external key
    /// differently from the regular write-back, that pass would no longer delete the repair's samples
    /// before re-saving its own and every overlapping day would double up in Apple Health. Pin the
    /// literal shape so a rename cannot silently break the dedup contract.
    func testVitalsExternalKeyShapeIsStable() {
        XCTAssertEqual(
            HealthWriteback.vitalsExternalKey(noopDeviceId: "AA:BB",
                                              identifier: "HKQuantityTypeIdentifierHeartRateVariabilitySDNN",
                                              day: "2026-08-13"),
            "noop:AA:BB:HKQuantityTypeIdentifierHeartRateVariabilitySDNN:2026-08-13")
    }

    /// Both migrations must share ONE boundary implementation, or their resume behavior drifts apart.
    func testNeutralChunkEntryPointMatchesTheHeartRateOne() {
        for days in [1, 14, 90] {
            XCTAssertEqual(
                HealthWriteback.backwardMigrationChunk(endTs: start + 400 * 86_400,
                                                       floorTs: start, chunkDays: days),
                HealthWriteback.heartRateMigrationChunk(endTs: start + 400 * 86_400,
                                                        floorTs: start, chunkDays: days))
        }
    }

    /// The property that makes the repair safe: walking backwards in 90-day chunks tiles the whole span
    /// contiguously — no gap (a gap would be history left deleted-but-not-rewritten) and no overlap —
    /// terminates, and reports `completesMigration` on the last chunk only.
    func testBackwardWalkTilesTheWholeSpanWithoutGapOrOverlap() {
        let floor = start
        let top = start + 400 * 86_400
        var cursor = top
        var windows: [HealthWriteback.TimeWindow] = []
        var completions = 0
        while let chunk = HealthWriteback.backwardMigrationChunk(endTs: cursor, floorTs: floor,
                                                                chunkDays: 90) {
            windows.append(chunk.window)
            if chunk.completesMigration { completions += 1; break }
            cursor = chunk.window.startTs
        }

        XCTAssertEqual(completions, 1)
        XCTAssertEqual(windows.first?.endTs, top)
        XCTAssertEqual(windows.last?.startTs, floor)
        // Newest-first and edge-to-edge: each window starts exactly where the previous one began.
        for (newer, older) in zip(windows, windows.dropFirst()) {
            XCTAssertEqual(older.endTs, newer.startTs)
            XCTAssertLessThan(older.startTs, older.endTs)
        }
    }

    /// A cancelled run persists `window.startTs` as the cursor and a later tap continues from there.
    /// The resumed walk must cover exactly the same span as an uninterrupted one — that is what makes
    /// "stop is safe" true rather than merely hoped for.
    func testInterruptedWalkResumesOverTheIdenticalSpan() {
        let floor = start
        let top = start + 400 * 86_400
        func walk(stoppingAfter stopAfter: Int) -> (windows: [HealthWriteback.TimeWindow], cursor: Int) {
            var cursor = top
            var windows: [HealthWriteback.TimeWindow] = []
            while let chunk = HealthWriteback.backwardMigrationChunk(endTs: cursor, floorTs: floor,
                                                                    chunkDays: 90) {
                windows.append(chunk.window)
                if chunk.completesMigration { break }
                cursor = chunk.window.startTs
                if windows.count == stopAfter { break }
            }
            return (windows, cursor)
        }

        let full = walk(stoppingAfter: .max).windows
        let interrupted = walk(stoppingAfter: 2)
        var resumed = interrupted.windows
        var cursor = interrupted.cursor
        while let chunk = HealthWriteback.backwardMigrationChunk(endTs: cursor, floorTs: floor,
                                                                chunkDays: 90) {
            resumed.append(chunk.window)
            if chunk.completesMigration { break }
            cursor = chunk.window.startTs
        }
        XCTAssertEqual(resumed, full)
    }

    private func intervals(_ json: String?) -> [HealthWriteback.StageInterval] {
        HealthWriteback.stageIntervals(stagesJSON: json, sessionStart: start, sessionEnd: end)
    }

    func testSegmentShapeParsesAndSorts() {
        let json = """
        [{"start": \(start + 3600), "end": \(start + 5400), "stage": "deep"},
         {"start": \(start), "end": \(start + 3600), "stage": "light"},
         {"start": \(start + 5400), "end": \(start + 7200), "stage": "rem"}]
        """
        let out = intervals(json)
        XCTAssertEqual(out, [
            .init(start: start, end: start + 3600, kind: .light),
            .init(start: start + 3600, end: start + 5400, kind: .deep),
            .init(start: start + 5400, end: start + 7200, kind: .rem),
        ])
    }

    func testWakeAndAwakeBothMapToAwake() {
        let json = """
        [{"start": \(start), "end": \(start + 60), "stage": "wake"},
         {"start": \(start + 60), "end": \(start + 120), "stage": "awake"}]
        """
        XCTAssertEqual(intervals(json).map(\.kind), [.awake, .awake])
    }

    func testSegmentsClampedToSessionBounds() {
        let json = """
        [{"start": \(start - 600), "end": \(start + 600), "stage": "light"},
         {"start": \(end - 600), "end": \(end + 600), "stage": "rem"}]
        """
        let out = intervals(json)
        XCTAssertEqual(out.first, .init(start: start, end: start + 600, kind: .light))
        XCTAssertEqual(out.last, .init(start: end - 600, end: end, kind: .rem))
    }

    func testZeroAndNegativeLengthSegmentsDropped() {
        let json = """
        [{"start": \(start), "end": \(start), "stage": "deep"},
         {"start": \(start + 100), "end": \(start + 50), "stage": "rem"},
         {"start": \(end + 100), "end": \(end + 200), "stage": "light"}]
        """
        XCTAssertEqual(intervals(json), [])
    }

    func testUnknownStageLabelDropped() {
        let json = """
        [{"start": \(start), "end": \(start + 60), "stage": "hyperdrive"},
         {"start": \(start + 60), "end": \(start + 120), "stage": "deep"}]
        """
        XCTAssertEqual(intervals(json).map(\.kind), [.deep])
    }

    func testAggregateMinuteShapesReturnEmpty() {
        // Dict shape (Android/demo seeds) and per-stage-minutes array carry no timing.
        XCTAssertEqual(intervals(#"{"deep": 90, "rem": 60, "light": 210}"#), [])
        XCTAssertEqual(intervals(#"[{"stage": "deep", "min": 90}, {"stage": "rem", "min": 60}]"#), [])
    }

    func testMixedSegmentAndAggregateBailsEntirely() {
        // One segment missing start/end means the shape is untrustworthy — no partial mix.
        let json = """
        [{"start": \(start), "end": \(start + 3600), "stage": "light"},
         {"stage": "deep", "min": 90}]
        """
        XCTAssertEqual(intervals(json), [])
    }

    func testNilGarbageAndInvertedSessionReturnEmpty() {
        XCTAssertEqual(intervals(nil), [])
        XCTAssertEqual(intervals("not json"), [])
        XCTAssertEqual(HealthWriteback.stageIntervals(stagesJSON: "[]",
                                                      sessionStart: end, sessionEnd: start), [])
    }

    func testDoubleTimestampsAccepted() {
        let json = """
        [{"start": \(start).0, "end": \(start + 60).5, "stage": "deep"}]
        """
        XCTAssertEqual(intervals(json), [.init(start: start, end: start + 60, kind: .deep)])
    }

    // MARK: - mergedSleepPlan (#364 night-stitch)
    //
    // One write-back entry per BRIDGED night: the caller (HealthKitBridge) groups fragments with
    // SleepStageTotals.bridgedNightGroups; this pure layer folds each group into one span + one
    // merged stage timeline with every inter-fragment seam as an explicit `wake`, keyed by the
    // earliest fragment's immutable startTs, carrying the COMPLETE per-fragment key set so a night
    // previously exported as two entries deletes both before the merged write.

    private func frag(_ start: Int, _ end: Int, stages: String? = nil,
                      eff: Int? = nil) -> HealthWriteback.SleepFragment {
        .init(startTs: start, effectiveStartTs: eff ?? start, endTs: end, stagesJSON: stages)
    }
    private func stagesJSON(_ segs: [(Int, Int, String)]) -> String {
        "[" + segs.map { "{\"start\":\($0.0),\"end\":\($0.1),\"stage\":\"\($0.2)\"}" }
            .joined(separator: ",") + "]"
    }

    func testMergedPlanFoldsTwoFragmentsWithWakeSeam() {
        let t = 1_767_312_000
        let a = frag(t, t + 7_200, stages: stagesJSON([(t, t + 7_200, "light")]))
        let b = frag(t + 7_200 + 960, t + 14_400,
                     stages: stagesJSON([(t + 7_200 + 960, t + 14_400, "deep")]))
        let plan = HealthWriteback.mergedSleepPlan(groups: [[a, b]])
        XCTAssertEqual(plan.count, 1)
        let e = plan[0]
        XCTAssertEqual(e.keyStartTs, t)
        XCTAssertEqual(e.spanStart, t)
        XCTAssertEqual(e.spanEnd, t + 14_400)
        XCTAssertEqual(e.allKeyStartTs, [t, t + 7_200 + 960])
        // The seam sits EXACTLY on [prev.end, next.effectiveStart] as .awake.
        XCTAssertEqual(e.intervals, [
            .init(start: t, end: t + 7_200, kind: .light),
            .init(start: t + 7_200, end: t + 7_200 + 960, kind: .awake),
            .init(start: t + 7_200 + 960, end: t + 14_400, kind: .deep),
        ])
    }

    func testATimeWithoutReadingsIsNotWrittenAsAwakeAndANapIsAsleep() {
        let t = 1_767_312_000
        let night = [frag(t, t + 7_200, stages: stagesJSON([(t, t + 7_200, "light")])),
                     HealthWriteback.SleepFragment(startTs: t + 9_000, effectiveStartTs: t + 9_000, endTs: t + 14_400,
                                                   stagesJSON: stagesJSON([(t + 9_000, t + 14_400, "deep")]), unreadBefore: [t + 7_200..<t + 9_000])]
        let nap = [frag(t + 40_000, t + 43_600, stages: stagesJSON([(t + 40_000, t + 43_000, "asleep"), (t + 43_000, t + 43_600, "wake")]))]
        let plan = HealthWriteback.mergedSleepPlan(groups: [night, nap])
        XCTAssertEqual(plan[0].intervals.map(\.kind), [.light, .deep])
        XCTAssertEqual(plan[0].spanEnd, t + 14_400)
        XCTAssertEqual(plan[1].intervals.map(\.kind), [.unspecified, .awake])
    }

    /// Only the part of the time between two blocks in which the strap read something was spent awake.
    func testTheReadPartsOfAGapAreAwake() {
        let gap = HealthWriteback.SleepFragment(startTs: 2_000, effectiveStartTs: 2_000, endTs: 3_000, stagesJSON: nil,
                                                unreadBefore: [1_600..<1_900, 900..<1_200])
        let plan = HealthWriteback.mergedSleepPlan(groups: [[frag(0, 1_000, stages: nil), gap]])
        XCTAssertEqual(plan[0].intervals.filter { $0.kind == .awake }.map { [$0.start, $0.end] }, [[1_200, 1_600], [1_900, 2_000]])
    }

    func testMergedPlanSingleFragmentMatchesLegacyShape() {
        let t = 1_767_312_000
        let a = frag(t, t + 7_200,
                     stages: stagesJSON([(t, t + 3_600, "light"), (t + 3_600, t + 7_200, "rem")]))
        let e = HealthWriteback.mergedSleepPlan(groups: [[a]])[0]
        XCTAssertEqual(e.keyStartTs, t)
        XCTAssertEqual(e.spanStart, t)
        XCTAssertEqual(e.spanEnd, t + 7_200)
        XCTAssertEqual(e.allKeyStartTs, [t])
        XCTAssertEqual(e.intervals, HealthWriteback.stageIntervals(
            stagesJSON: a.stagesJSON, sessionStart: t, sessionEnd: t + 7_200))
    }

    func testMergedPlanUnstagedFragmentsDegradeToUnspecifiedPlusSeam() {
        let t = 1_767_312_000
        let a = frag(t, t + 7_200)                       // no stagesJSON → honest unspecified block
        let b = frag(t + 7_200 + 960, t + 14_400)
        let e = HealthWriteback.mergedSleepPlan(groups: [[a, b]])[0]
        XCTAssertEqual(e.intervals, [
            .init(start: t, end: t + 7_200, kind: .unspecified),
            .init(start: t + 7_200, end: t + 7_200 + 960, kind: .awake),
            .init(start: t + 7_200 + 960, end: t + 14_400, kind: .unspecified),
        ])
    }

    func testMergedPlanMixedStagedAndUnstagedFragments() {
        let t = 1_767_312_000
        let a = frag(t, t + 7_200, stages: stagesJSON([(t, t + 7_200, "light")]))
        let b = frag(t + 7_200 + 960, t + 14_400)        // second fragment carries no timing
        let e = HealthWriteback.mergedSleepPlan(groups: [[a, b]])[0]
        XCTAssertEqual(e.intervals, [
            .init(start: t, end: t + 7_200, kind: .light),
            .init(start: t + 7_200, end: t + 7_200 + 960, kind: .awake),
            .init(start: t + 7_200 + 960, end: t + 14_400, kind: .unspecified),
        ])
    }

    func testMergedPlanEditedOnsetMovesSpanButNotKey() {
        let t = 1_767_312_000
        let a = frag(t, t + 7_200, eff: t + 600)         // user moved bedtime 10 min later
        let e = HealthWriteback.mergedSleepPlan(groups: [[a]])[0]
        XCTAssertEqual(e.keyStartTs, t)                  // immutable key
        XCTAssertEqual(e.spanStart, t + 600)             // edited onset drives the span
        XCTAssertEqual(e.intervals, [.init(start: t + 600, end: t + 7_200, kind: .unspecified)])
    }

    func testMergedPlanSkipsDegenerateFragmentsAndEmptyGroups() {
        let t = 1_767_312_000
        let bad = frag(t, t)                             // zero-length → contributes no interval
        let good = frag(t + 600, t + 7_200)
        let plan = HealthWriteback.mergedSleepPlan(groups: [[], [bad, good]])
        XCTAssertEqual(plan.count, 1)
        XCTAssertEqual(plan[0].spanStart, t + 600)
        // The degenerate fragment still contributes its key to the delete set (its old export, if
        // any, must clear), but produces no interval.
        XCTAssertEqual(plan[0].allKeyStartTs, [t, t + 600])
        XCTAssertEqual(plan[0].intervals, [.init(start: t + 600, end: t + 7_200, kind: .unspecified)])
    }

    // MARK: - Apple Health external UUID keys (#1503)

    /// The key must NOT embed a device id — the active strap id is not durable and embedding it
    /// stranded every prior record in Apple Health as unreachable duplicates after a re-pair.
    func testVitalKeyHasNoDeviceIdSegment() {
        let key = HealthWriteback.appleHealthVitalKey(metricId: "restingHeartRate", day: "2026-08-27")
        XCTAssertEqual(key, "noop:restingHeartRate:2026-08-27")
        // The key must be STABLE — no strap id, no hash, nothing that changes on a re-pair.
        XCTAssertFalse(key.contains("my-whoop"),
                       "the vital key must not embed a device id (#1503)")
    }

    func testSleepKeyHasNoDeviceIdSegment() {
        let startTs = 1_700_000_000
        let key = HealthWriteback.appleHealthSleepKey(startTs: startTs)
        XCTAssertEqual(key, "noop:sleep:1700000000")
        XCTAssertFalse(key.contains("my-whoop"),
                       "the sleep key must not embed a device id (#1503)")
    }

    func testWorkoutKeyHasNoDeviceIdSegment() {
        let startTs = 1_700_000_000
        let key = HealthWriteback.appleHealthWorkoutKey(startTs: startTs)
        XCTAssertEqual(key, "noop:workout:1700000000")
        XCTAssertFalse(key.contains("my-whoop"),
                       "the workout key must not embed a device id (#1503)")
    }

    /// #2210: the orphan reconciliation recognises one of our workouts in Health by this prefix, on a
    /// record whose timestamp it does not know and therefore cannot rebuild a key for. If the prefix and
    /// the builder ever drift, that match silently stops finding anything and orphaned workouts come
    /// back, with nothing failing to say so. Pinned against a real key rather than against itself.
    func testWorkoutKeyPrefixMatchesTheKeysItIsUsedToRecognise() {
        XCTAssertTrue(HealthWriteback.appleHealthWorkoutKey(startTs: 1_700_000_000)
                        .hasPrefix(HealthWriteback.appleHealthWorkoutKeyPrefix))
        XCTAssertTrue(HealthWriteback.appleHealthWorkoutKey(startTs: 0)
                        .hasPrefix(HealthWriteback.appleHealthWorkoutKeyPrefix))
        XCTAssertEqual(HealthWriteback.appleHealthWorkoutKeyPrefix, "noop:workout:")
    }

    /// The prefix must NOT match a sleep or vitals key, or the reconciliation would treat those as
    /// workouts of ours and consider deleting them.
    func testWorkoutKeyPrefixDoesNotMatchOtherKinds() {
        XCTAssertFalse(HealthWriteback.appleHealthSleepKey(startTs: 1_700_000_000)
                        .hasPrefix(HealthWriteback.appleHealthWorkoutKeyPrefix))
        XCTAssertFalse(HealthWriteback.appleHealthVitalKey(metricId: "heartRateVariabilitySDNN", day: "2026-01-01")
                        .hasPrefix(HealthWriteback.appleHealthWorkoutKeyPrefix))
    }

    /// The key is deterministic: the same inputs always produce the same key, so the
    /// delete-then-write reconciliation can find prior records across app restarts and strap
    /// lifecycle changes.
    func testKeysAreDeterministic() {
        XCTAssertEqual(
            HealthWriteback.appleHealthVitalKey(metricId: "heartRateVariabilitySDNN", day: "2026-01-01"),
            HealthWriteback.appleHealthVitalKey(metricId: "heartRateVariabilitySDNN", day: "2026-01-01"))
        XCTAssertEqual(
            HealthWriteback.appleHealthSleepKey(startTs: 123),
            HealthWriteback.appleHealthSleepKey(startTs: 123))
        XCTAssertEqual(
            HealthWriteback.appleHealthWorkoutKey(startTs: 456),
            HealthWriteback.appleHealthWorkoutKey(startTs: 456))
    }

    /// Different metrics on the same day produce different keys (no collision).
    func testVitalKeysDifferByMetric() {
        let day = "2026-08-27"
        let rhr = HealthWriteback.appleHealthVitalKey(metricId: "restingHeartRate", day: day)
        let hrv = HealthWriteback.appleHealthVitalKey(metricId: "heartRateVariabilitySDNN", day: day)
        let spo2 = HealthWriteback.appleHealthVitalKey(metricId: "oxygenSaturation", day: day)
        let resp = HealthWriteback.appleHealthVitalKey(metricId: "respiratoryRate", day: day)
        XCTAssertNotEqual(rhr, hrv)
        XCTAssertNotEqual(rhr, spo2)
        XCTAssertNotEqual(rhr, resp)
        XCTAssertNotEqual(hrv, spo2)
        XCTAssertNotEqual(hrv, resp)
        XCTAssertNotEqual(spo2, resp)
    }

    // MARK: - What goes into Apple Health, and what goes out

    private func there(_ list: [(String, String)]) -> [HealthWriteback.SampleThere] {
        list.map { .init(key: HealthWriteback.currentKey($0.0), part: $0.1) }
    }

    /// The key of an earlier build, with the id of a strap in it, is the same record. So its copy goes when the new one is there, and
    /// only then (#1503).
    func testAKeyWithTheIdOfAStrapIsTheSameRecord() {
        XCTAssertEqual(HealthWriteback.currentKey("noop:whoop-4A0123:workout:1700000000"), "noop:workout:1700000000")
        XCTAssertEqual(HealthWriteback.currentKey("noop:my-whoop:HKQuantityTypeIdentifierRestingHeartRate:2026-01-02"),
                       HealthWriteback.appleHealthVitalKey(metricId: "HKQuantityTypeIdentifierRestingHeartRate", day: "2026-01-02"))
        XCTAssertEqual(HealthWriteback.currentKey("noop:sleep:17"), "noop:sleep:17")
        for foreign in ["com.other:workout:17", "noop:17", "", nil] { XCTAssertNil(HealthWriteback.currentKey(foreign)) }
        XCTAssertEqual(HealthWriteback.steps(for: [.init(key: "noop:workout:1", parts: ["a"])], there: there([("noop:whoop-1:workout:1", "old")])),
                       [.init(key: "noop:workout:1", saves: true, takesOut: [0])])
    }

    /// What this store does not have is not named, whatever the reason that it does not.
    func testNothingGoesThatHasNoRecordInItsPlace() {
        let copies = there([("noop:workout:1", "a"), ("noop:workout:2", "b")])
        XCTAssertEqual(HealthWriteback.steps(for: [], there: copies), [])
        XCTAssertEqual(HealthWriteback.steps(for: [.init(key: "noop:workout:2", parts: ["b, longer"])], there: copies),
                       [.init(key: "noop:workout:2", saves: true, takesOut: [1])])
    }

    func testARecordThatIsThereIsNotTouchedAndOneThatIsThereTwiceLosesOne() {
        let night = HealthWriteback.RecordWanted(key: "noop:sleep:1", parts: ["bed", "light", "deep"])
        XCTAssertEqual(HealthWriteback.steps(for: [night], there: there([("noop:sleep:1", "deep"), ("noop:sleep:1", "bed"), ("noop:sleep:1", "light")])), [])
        // A pass saved the new one and ended before the old one went.
        let twice = there([("noop:sleep:1", "bed"), ("noop:sleep:1", "light"), ("noop:sleep:1", "bed"), ("noop:sleep:1", "light"), ("noop:sleep:1", "deep")])
        XCTAssertEqual(HealthWriteback.steps(for: [night], there: twice), [.init(key: "noop:sleep:1", saves: false, takesOut: [2, 3])])
        // Half of it is no record of it.
        XCTAssertEqual(HealthWriteback.steps(for: [night], there: there([("noop:sleep:1", "bed")])),
                       [.init(key: "noop:sleep:1", saves: true, takesOut: [0])])
    }

    /// Two parts of a night were two entries, and are one now. Another night with a first second of its own stays.
    func testANightTakesThePlaceOfItsPartsAndOfItselfUnderAnotherStart() {
        let night = HealthWriteback.MergedSleepEntry(keyStartTs: 1_000, spanStart: 1_000, spanEnd: 30_000, intervals: [], allKeyStartTs: [1_000, 20_000])
        let wanted = HealthWriteback.RecordWanted(key: "noop:sleep:1000", parts: ["one"], earlierKeys: ["noop:sleep:1000", "noop:sleep:20000"])
        XCTAssertEqual(HealthWriteback.steps(for: [wanted], there: there([("noop:sleep:20000", "two"), ("noop:sleep:1000", "one")])),
                       [.init(key: "noop:sleep:1000", saves: false, takesOut: [0])])
        let others: [(key: String?, start: Int, end: Int)] = [
            ("noop:sleep:1600", 1_600, 15_000), ("noop:sleep:1600", 15_000, 30_000),   // the same night, found ten minutes later
            ("noop:sleep:28000", 28_000, 34_000),                                      // a nap that reaches into it
            ("noop:sleep:1000", 1_000, 30_000), (nil, 1_000, 30_000)]
        XCTAssertEqual(HealthWriteback.movedNights(others, wanted: [night]), [0, 1])
    }
}

extension HealthWritebackTests {
    func testMissingVitalDayRetiresOwnedKeyButKeepsOpenAndUnrelatedDays() {
        let retired = HealthWriteback.retiredVitalKeys(existing: [
            "noop:rhr:2020-01-01", "noop:rhr:2020-01-02", "noop:rhr:2020-01-03",
            "noop:rhr:2019-12-31", "noop:other:2020-01-01", "foreign:rhr:2020-01-01"
        ], keeping: ["noop:rhr:2020-01-03"], metricId: "rhr",
           fromDay: "2020-01-01", toDay: "2020-01-03", holdingDays: ["2020-01-02"])
        XCTAssertEqual(retired, ["noop:rhr:2020-01-01"])
    }

    // MARK: - Vitals stamp inside the night

    private func entry(_ spanStart: Int, _ spanEnd: Int) -> HealthWriteback.MergedSleepEntry {
        .init(keyStartTs: spanStart, spanStart: spanStart, spanEnd: spanEnd, intervals: [], allKeyStartTs: [spanStart])
    }

    /// Day = whole days since `start`, so attribution is by wake and independent of the test host's zone.
    private func dayOf(_ ts: Int) -> String { "d\((ts - start) / 86_400)" }

    func testVitalsAreStampedAtTheNightsMidpointNotItsWake() {
        let night = entry(start, start + 8 * 3600)
        XCTAssertEqual(HealthWriteback.vitalsInstantByDay([night], dayOf: dayOf), ["d0": start + 4 * 3600])
    }

    /// A nap that wakes later the same day must not pull the night's values out of the night.
    func testTheLongestNightOwnsTheDayNotTheLatest() {
        let night = entry(start, start + 8 * 3600)
        let nap = entry(start + 14 * 3600, start + 15 * 3600)
        XCTAssertEqual(HealthWriteback.vitalsInstantByDay([night, nap], dayOf: dayOf), ["d0": start + 4 * 3600])
        XCTAssertEqual(HealthWriteback.vitalsInstantByDay([nap, night], dayOf: dayOf), ["d0": start + 4 * 3600])
    }

    func testEachDayIsStampedByTheNightThatWokeOnIt() {
        let first = entry(start, start + 8 * 3600)
        let second = entry(start + 86_400, start + 86_400 + 6 * 3600)
        XCTAssertEqual(HealthWriteback.vitalsInstantByDay([first, second], dayOf: dayOf),
                       ["d0": start + 4 * 3600, "d1": start + 86_400 + 3 * 3600])
    }

    func testANightWithNoSpanStampsNothing() {
        XCTAssertEqual(HealthWriteback.vitalsInstantByDay([entry(start, start)], dayOf: dayOf), [:])
    }

    // MARK: - Beat-to-beat (heartbeat series)

    private func assertOffsets(_ chunk: HealthWriteback.HeartbeatSeriesChunk, _ expected: [Double],
                               file: StaticString = #filePath, line: UInt = #line) {
        XCTAssertEqual(chunk.beats.count, expected.count, file: file, line: line)
        for (beat, offset) in zip(chunk.beats, expected) {
            XCTAssertEqual(beat.offset, offset, accuracy: 1e-9, file: file, line: line)
        }
    }

    func testBeatsLandOneIntervalAfterThePreviousNotOnTheirWholeSecondStamp() {
        // 800 ms beats stamped to whole seconds: 1000, 1000, 1001, 1002, 1003
        let plan = HealthWriteback.heartbeatSeriesPlan(tsSec: [1_000, 1_000, 1_001, 1_002, 1_003],
                                                       rrMs: [800, 800, 800, 800, 800])
        XCTAssertEqual(plan.count, 1)
        XCTAssertEqual(plan[0].start, 1_000)
        assertOffsets(plan[0], [0, 0.8, 1.6, 2.4, 3.2])
        XCTAssertEqual(plan[0].beats.map(\.precededByGap), [false, false, false, false, false])
    }

    func testAStampFarFromItsPredictedTimeIsAGap() {
        let plan = HealthWriteback.heartbeatSeriesPlan(tsSec: [1_000, 1_001, 1_060], rrMs: [1_000, 1_000, 1_000])
        assertOffsets(plan[0], [0, 1, 60])
        XCTAssertEqual(plan[0].beats.map(\.precededByGap), [false, false, true])
    }

    func testSeriesSplitAtFiveMinutes() {
        let ts = Array(0..<601).map { 1_000 + $0 }
        let plan = HealthWriteback.heartbeatSeriesPlan(tsSec: ts, rrMs: ts.map { _ in 1_000 })
        XCTAssertEqual(plan.map(\.start), [1_000, 1_300, 1_600])
        XCTAssertEqual(plan.map { $0.beats.count }, [300, 300, 1])
        XCTAssertFalse(plan[1].beats[0].precededByGap)
    }

    func testNonPositiveIntervalsAreSkippedAndMismatchedInputPlansNothing() {
        XCTAssertEqual(HealthWriteback.heartbeatSeriesPlan(tsSec: [1_000, 1_001], rrMs: [0, 1_000])[0].beats.count, 1)
        XCTAssertEqual(HealthWriteback.heartbeatSeriesPlan(tsSec: [1_000], rrMs: []), [])
    }

    func testTheHeartbeatKeySharesTheSleepIdentity() {
        XCTAssertEqual(HealthWriteback.appleHealthHeartbeatKey(startTs: 42), "noop:heartbeat:42")
    }

    func testHeartbeatSyncRewritesMovedNightsClearsUntrustedOnesAndForgetsAgedOut() {
        let plan = HealthWriteback.heartbeatSyncPlan(
            nights: [(key: "new", fingerprint: "a"), (key: "same", fingerprint: "b"),
                     (key: "moved", fingerprint: "c2"), (key: "untrusted", fingerprint: nil),
                     (key: "never", fingerprint: nil)],
            written: ["same": "b", "moved": "c1", "untrusted": "d", "agedOut": "e"])
        XCTAssertEqual(plan.rewrite.map(\.key), ["new", "moved"])
        XCTAssertEqual(plan.rewrite.map(\.fingerprint), ["a", "c2"])
        XCTAssertEqual(plan.clear, ["untrusted"])
        XCTAssertEqual(plan.kept, ["same": "b"])
    }
}
