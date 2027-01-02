import XCTest
@testable import StrandAnalytics

final class HRVArtefactsTests: XCTestCase {

    // E01: Pure Task Force arithmetic, zero-diff, pNN50 strict >50, singleton/zero-pair nulls
    func testE01ArithmeticAndZeroDiffBoundaries() {
        let nn = [800.0, 850.0, 925.0, 900.0]
        let contig = [false, true, true, true]
        let rmssd = HRVAnalyzer.rmssdGapAware(nn, contig)!
        let sdnn = HRVAnalyzer.sdnnRaw(nn)!
        let pnn50 = HRVAnalyzer.pnn50GapAware(nn, contig)!

        XCTAssertEqual(rmssd, (8750.0 / 3.0).squareRoot(), accuracy: 1e-9)
        XCTAssertEqual(sdnn, (9218.75 / 3.0).squareRoot(), accuracy: 1e-9)
        XCTAssertEqual(pnn50, 100.0 / 3.0, accuracy: 1e-9) // 50 ms diff is NOT > 50 ms

        XCTAssertNil(HRVAnalyzer.rmssdGapAware([800.0, 900.0], [false, false]))
        XCTAssertNil(HRVAnalyzer.pnn50GapAware([800.0, 900.0], [false, false]))
        XCTAssertNil(HRVAnalyzer.sdnnRaw([1000.0]))
        XCTAssertEqual(HRVAnalyzer.rmssdGapAware([1000.0, 1000.0], [false, true]), 0.0)
    }

    // E02: Linear quantile kernel, ramp medians, flat-series floor m/100, short run (<5)
    func testE02QuantileRampAndFlatSeriesFloor() {
        let qSample = [0.0, 2.0, 4.0, 6.0]
        let q25 = HRVArtefacts.linearQuantile(qSample, p: 0.25)
        let q75 = HRVArtefacts.linearQuantile(qSample, p: 0.75)
        XCTAssertEqual(q25, 1.5, accuracy: 1e-12)
        XCTAssertEqual(q75, 4.5, accuracy: 1e-12)
        XCTAssertEqual(5.2 * (q75 - q25) / 2.0, 7.8, accuracy: 1e-12)

        let ramp = (0...100).map { Double(800 + $0) }
        let feat = HRVArtefacts.computeFeatures(ramp)
        XCTAssertEqual(feat.m[0], 802.5, accuracy: 1e-12)
        XCTAssertEqual(feat.m[50], 850.0, accuracy: 1e-12)
        XCTAssertEqual(feat.m[100], 897.5, accuracy: 1e-12)
        XCTAssertEqual(feat.th1[50], 8.5, accuracy: 1e-12)

        let flat = Array(repeating: 1000.0, count: 121)
        let flatFeat = HRVArtefacts.computeFeatures(flat)
        XCTAssertEqual(flatFeat.th1[60], 10.0, accuracy: 1e-12)
        XCTAssertEqual(flatFeat.th2[60], 10.0, accuracy: 1e-12)
        let cleanedFlat = HRVArtefacts.clean(flat)
        XCTAssertEqual(cleanedFlat.counts.affectedOriginalCount, 0)
        XCTAssertEqual(cleanedFlat.series.nn.count, 121)

        // Short run (<5) skips L-T classification and applies final [300, 2000] range gate only
        let shortRes = HRVArtefacts.clean([1000.0, 1500.0, 1000.0, 1000.0])
        XCTAssertTrue(shortRes.classes.allSatisfy { $0 == .normal })
        XCTAssertEqual(shortRes.series.nn, [1000.0, 1500.0, 1000.0, 1000.0])
        XCTAssertEqual(shortRes.counts.affectedOriginalCount, 0)
    }

    // E03: Missed beat 2200 ms in 1100x121 -> split into [1100, 1100], elapsed sum preserved, A=1, RMSSD=0
    func testE03MissedBeatSplitAndConservation() {
        var rr = Array(repeating: 1100.0, count: 121)
        rr[55] = 2200.0
        let res = HRVArtefacts.clean(rr)

        XCTAssertEqual(res.classes[55], .missed)
        XCTAssertEqual(res.counts.nMissed, 1)
        XCTAssertEqual(res.counts.affectedOriginalCount, 1)
        XCTAssertEqual(res.series.nn.count, 122)
        XCTAssertEqual(res.series.nn.reduce(0, +), rr.reduce(0, +), accuracy: 1e-9)
        XCTAssertEqual(HRVAnalyzer.rmssdGapAware(res.series.nn, res.series.contiguous)!, 0.0, accuracy: 1e-12)
    }

    func testSplitAndMergeDoNotRequireMidpointNeighbours() {
        // Verify the repair policy without asking the adaptive detector to infer the class at a seam.
        let explicit = HRVArtefacts.correct([250, 2200, 1000], classes: [.normal, .missed, .normal])
        XCTAssertEqual(explicit.series.nn, [1100, 1100, 1000])
        XCTAssertEqual(explicit.series.contiguous, [false, true, true])
        XCTAssertEqual(explicit.counts.affectedOriginalCount, 2)
        let merge = HRVArtefacts.correct([250, 400, 600, 1000], classes: [.normal, .extra, .extraConsumed, .normal])
        XCTAssertEqual(merge.series.nn, [1000, 1000])
        XCTAssertEqual(merge.series.originalIndices, [2, 3])
        XCTAssertEqual(merge.series.contiguous, [false, true])
    }

    // E04: Extra beat [400, 600] -> merge to 1000, A=2, RMSSD=0; strict equality [400, 610] fails extra
    func testE04ExtraBeatMergeAndStrictEqualityBoundary() {
        var rr = Array(repeating: 1000.0, count: 121)
        rr[55] = 400.0
        rr[56] = 600.0
        let res = HRVArtefacts.clean(rr)

        XCTAssertEqual(res.classes[55], .extra)
        XCTAssertEqual(res.classes[56], .extraConsumed)
        XCTAssertEqual(res.counts.nExtra, 1)
        XCTAssertEqual(res.counts.affectedOriginalCount, 2)
        XCTAssertEqual(res.series.nn.count, 120)
        XCTAssertEqual(res.series.nn.reduce(0, +), rr.reduce(0, +), accuracy: 1e-9)
        XCTAssertEqual(HRVAnalyzer.rmssdGapAware(res.series.nn, res.series.contiguous)!, 0.0, accuracy: 1e-12)

        // Exact equality |400 + 610 - 1000| = 10 == th2 = 10 must NOT satisfy strict `< th2`
        var boundary = Array(repeating: 1000.0, count: 121)
        boundary[55] = 400.0
        boundary[56] = 610.0
        let bRes = HRVArtefacts.clean(boundary)
        XCTAssertNotEqual(bRes.classes[55], .extra)
        XCTAssertEqual(bRes.classes[55], .short)
    }

    // E05: Overlapping ectopic/short footprints drop [55,56,57] vs isolated verified misalignment repairs to [1000,1000]
    func testE05OverlappingDropVsIsolatedMidpointRepair() {
        var rr = Array(repeating: 1000.0, count: 121)
        rr[55] = 800.0
        rr[56] = 1200.0
        let det = HRVArtefacts.clean(rr)

        XCTAssertEqual(det.classes[55], .short)
        XCTAssertEqual(det.classes[56], .ectopic)
        XCTAssertEqual(det.counts.affectedOriginalCount, 3) // union [55, 56, 57]
        XCTAssertEqual(det.series.nn.count, 118)
        XCTAssertFalse(det.series.contiguous[55]) // gap across dropped union
        XCTAssertEqual(HRVAnalyzer.rmssdGapAware(det.series.nn, det.series.contiguous)!, 0.0, accuracy: 1e-12)

        // Isolated midpoint repair when only index 55 is flagged
        var isolatedClasses = Array(repeating: HRVArtefacts.BeatClass.normal, count: 121)
        isolatedClasses[55] = .ectopic
        let iso = HRVArtefacts.correct(rr, classes: isolatedClasses)
        XCTAssertEqual(iso.series.nn.count, 121)
        XCTAssertEqual(iso.series.nn[55], 1000.0, accuracy: 1e-12)
        XCTAssertEqual(iso.series.nn[56], 1000.0, accuracy: 1e-12)
        XCTAssertEqual(iso.series.nn.reduce(0, +), 121_000.0, accuracy: 1e-9)
        XCTAssertEqual(iso.counts.affectedOriginalCount, 2)
    }

    // E06: Long 1300 / short 700 unsupported midpoint drops footprint; gross outlier breaks run
    func testE06LongShortUnsupportedAndGrossOutlierBreak() {
        var longRR = Array(repeating: 1000.0, count: 121)
        longRR[55] = 1300.0
        let longRes = HRVArtefacts.clean(longRR)
        XCTAssertEqual(longRes.classes[55], .long)
        XCTAssertEqual(longRes.counts.nLongShort, 1)
        XCTAssertEqual(longRes.counts.affectedOriginalCount, 2)
        XCTAssertEqual(longRes.series.nn.count, 119)
        XCTAssertFalse(longRes.series.contiguous[55])

        var shortRR = Array(repeating: 1000.0, count: 121)
        shortRR[55] = 700.0
        let shortRes = HRVArtefacts.clean(shortRR)
        XCTAssertEqual(shortRes.classes[55], .short)
        XCTAssertEqual(shortRes.counts.affectedOriginalCount, 2)
        XCTAssertEqual(shortRes.series.nn.count, 119)
        XCTAssertFalse(shortRes.series.contiguous[55])

        // Gross outlier > 4000 ms breaks run before L-T and creates a non-contiguous seam
        var gross = Array(repeating: 1000.0, count: 121)
        gross[55] = 4500.0
        let grossRes = HRVArtefacts.clean(gross)
        XCTAssertEqual(grossRes.classes[55], .rangeRejected)
        XCTAssertEqual(grossRes.counts.nRangeRejected, 1)
        XCTAssertEqual(grossRes.series.nn.count, 120)
        XCTAssertFalse(grossRes.series.contiguous[55])
    }

    // Property test: injecting more artefacts never decreases affectedOriginalCount
    func testMonotonicityMoreArtefactsNeverLowersAffectedFraction() {
        let base = (0..<180).map { i in 1000.0 + ((i % 2 == 0) ? -2.0 : 2.0) }
        var prevA = HRVArtefacts.clean(base).counts.affectedOriginalCount
        XCTAssertEqual(prevA, 0)

        var perturbed = base
        for pos in [30, 60, 90, 120, 150] {
            perturbed[pos] = 2000.0 // missed beat
            let curA = HRVArtefacts.clean(perturbed).counts.affectedOriginalCount
            XCTAssertGreaterThanOrEqual(curA, prevA)
            prevA = curA
        }
        XCTAssertGreaterThanOrEqual(prevA, 5)
    }

    // Lag-1 successive-difference autocorrelation on alternating jitter approaches -1.0
    func testLag1DiffAutocorrelationOnPureAlternatingJitter() {
        let alternating = (0..<100).map { i in 1000.0 + ((i % 2 == 0) ? -10.0 : 10.0) }
        let contig = [false] + Array(repeating: true, count: 99)
        let r1 = HRVArtefacts.lag1DiffAutocorrelation(alternating, contig)!
        XCTAssertEqual(r1, -1.0, accuracy: 1e-9)
    }
}
