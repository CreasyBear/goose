import Foundation
import XCTest
import StrandAnalytics

final class S3HrvSaturationDriftTests: XCTestCase {
    typealias Beat = NightlyRrGapAudit.Beat
    typealias Charge = ChargeSaturationEvidence
    typealias Workout = WorkoutDecoupling

    func testGapRunsAndMissingBeats() {
        let beats = [0, 1, 4, 8, 9, 15].map { Beat(timestampSec: Double($0), rrMs: 1000) }
        let clean = NightlyRrGapAudit.evaluate(Array(beats.prefix(3))).overall
        XCTAssertEqual(clean.gapRunCount, 0)
        XCTAssertEqual(clean.missingFraction, 0)
        let single = NightlyRrGapAudit.evaluate(Array(beats.prefix(4))).overall
        XCTAssertEqual(single.gapRunCount, 1)
        let summary = NightlyRrGapAudit.evaluate(beats.reversed()).overall
        XCTAssertEqual(summary.gapRunCount, 2)
        XCTAssertEqual(summary.gapDurationSecTotal, 8)
        XCTAssertEqual(summary.gapDurationSecMax, 5)
        XCTAssertEqual(summary.gapDurationP50Sec, 4)
        XCTAssertEqual(summary.gapDurationP95Sec ?? 0, 4.9, accuracy: 1e-10)
        XCTAssertEqual(summary.estimatedMissingBeats, 8)
        XCTAssertEqual(summary.expectedBeatCount, 14)
        XCTAssertEqual(summary.missingFraction ?? 0, 8.0 / 14, accuracy: 1e-10)
    }

    func testGapQualityAndThreshold() {
        let invalid = [Beat(timestampSec: .nan, rrMs: 900), Beat(timestampSec: 1, rrMs: 0),
                       Beat(timestampSec: 2, rrMs: .infinity), Beat(timestampSec: 3, rrMs: 9000)]
        XCTAssertEqual(NightlyRrGapAudit.evaluate(invalid).overall.observedBeatCount, 0)
        XCTAssertNil(NightlyRrGapAudit.evaluate([]).overall.missingFraction)
        let slow = [Beat(timestampSec: 0, rrMs: 1000), Beat(timestampSec: 3.5, rrMs: 1500)]
        XCTAssertEqual(NightlyRrGapAudit.evaluate(slow).overall.gapRunCount, 0)
    }

    func testGapConcentration() {
        func audit(uniform: Bool) -> NightlyRrGapAudit.Result {
            let beats = (0..<1000).compactMap { s -> Beat? in
                if (100..<200).contains(s) || (uniform && (600..<700).contains(s)) { return nil }
                return Beat(timestampSec: Double(s), rrMs: 1000, stratum: s < 500 ? "A" : "B")
            }
            return NightlyRrGapAudit.evaluate(beats)
        }
        XCTAssertTrue(audit(uniform: false).mnarRiskFlag)
        XCTAssertEqual(audit(uniform: false).strata["A"]?.estimatedMissingBeats, 100)
        XCTAssertEqual(audit(uniform: false).strata["A"]?.mnarRiskFlag, true)
        XCTAssertEqual(audit(uniform: false).strata["B"]?.mnarRiskFlag, false)
        XCTAssertFalse(audit(uniform: true).mnarRiskFlag)
        let transition = [Beat(timestampSec: 0, rrMs: 1000, stratum: "A"),
                          Beat(timestampSec: 20, rrMs: 1000, stratum: "B")]
        let result = NightlyRrGapAudit.evaluate(transition)
        XCTAssertEqual(result.overall.gapRunCount, 1)
        XCTAssertEqual(result.strata["B"]?.gapRunCount, 0)
        XCTAssertFalse(result.mnarRiskFlag)
    }

    func testMatchedRatioAndReadiness() {
        let nights = (0..<14).map {
            Charge.MatchedNight(rmssdMs: $0.isMultiple(of: 2) ? 40 : 45, meanRrMs: 1000)
        }
        let low = Charge.MatchedNight(rmssdMs: 20, meanRrMs: 1200)
        let evidence = Charge.evaluate(current: low, history: nights)
        XCTAssertEqual(evidence.saturationVerdict, .likelyParasympatheticSaturation)
        XCTAssertEqual(evidence.lnRmssdToRrRatio ?? 0, log(20.0) / 1.2, accuracy: 1e-10)
        XCTAssertTrue((evidence.ratioZScore ?? 0) < -1)
        XCTAssertEqual(evidence.swc7DaySummary, HRVReadiness.evaluate(avgHrv: nights.map { $0.rmssdMs } + [20]))
        XCTAssertEqual(Charge.evaluate(current: .init(rmssdMs: 20, meanRrMs: 800), history: nights).saturationVerdict, .clear)
        XCTAssertEqual(Charge.evaluate(current: .init(rmssdMs: 40.5, meanRrMs: 1001), history: nights).saturationVerdict, .watch)
        XCTAssertEqual(Charge.evaluate(current: low, history: Array(repeating: low, count: 20)).saturationVerdict,
                       .unavailable(.flatRatioBaseline))
        XCTAssertEqual(Charge.evaluate(current: low, history: Array(nights.dropLast())).saturationVerdict,
                       .unavailable(.insufficientBaseline))
        XCTAssertEqual(Charge.evaluate(current: .init(rmssdMs: .nan, meanRrMs: 800), history: nights).saturationVerdict,
                       .unavailable(.invalidMatchedNight))
    }

    private func exercise(seconds: Int = 1200, trim: Int = 0, power: Bool = false,
                          hr: (Int) -> Double = { _ in 120 }, work: (Int) -> Double? = { _ in 3 }) -> Workout.Result {
        let heart = (0..<seconds).map { Workout.Sample(timestampSec: $0, value: hr($0)) }
        let load = (0..<seconds).compactMap { s in work(s).map { Workout.Sample(timestampSec: s, value: $0) } }
        return Workout.evaluate(heartRate: heart, workload: power ? .powerWatts(load) : .paceMetersPerSec(load),
                                window: 0..<seconds, warmupSec: trim)
    }

    func testEfficiencyAndTrim() throws {
        guard case .available(let run) = exercise(seconds: 1320, trim: 120, hr: { $0 < 120 ? 205 : 120 }) else {
            return XCTFail("steady run rejected")
        }
        XCTAssertEqual(run.window, 120..<1320)
        XCTAssertEqual(run.efFirstHalf, 3.0 / 120, accuracy: 1e-12)
        XCTAssertEqual(run.decouplingPct, 0, accuracy: 1e-10)
        XCTAssertEqual(run.band, .wellCoupled)
        XCTAssertEqual(run.firstHalfCoveragePct, 100)
        guard case .available(let ride) = exercise(power: true, hr: { $0 < 600 ? 135 : 150 }, work: { _ in 200 }) else {
            return XCTFail("steady ride rejected")
        }
        XCTAssertEqual(ride.efSecondHalf, 200.0 / 150, accuracy: 1e-12)
        XCTAssertEqual(ride.decouplingPct, 10, accuracy: 1e-10)
        XCTAssertEqual(ride.band, .moderateDrift)
    }

    func testAlignedSecondsAndCoverageBoundary() {
        let hr = (0..<1200).map { Workout.Sample(timestampSec: $0, value: $0 < 600 ? 120 : 140) }
        let load = (0..<1200).filter { !$0.isMultiple(of: 5) }.map { Workout.Sample(timestampSec: $0, value: 180) }
        let result = Workout.evaluate(heartRate: hr.reversed(), workload: .powerWatts(load + load), window: 0..<1200)
        guard case .available(let ride) = result else { return XCTFail("80% coverage rejected") }
        XCTAssertEqual(ride.secondHalfCoveragePct, 80)
        XCTAssertEqual(ride.band, .significantDecoupling)
        let evens = hr.filter { $0.timestampSec.isMultiple(of: 2) }
        let odds = hr.filter { !$0.timestampSec.isMultiple(of: 2) }
        XCTAssertEqual(Workout.evaluate(heartRate: evens, workload: .powerWatts(odds), window: 0..<1200),
                       .unavailable(.insufficientCoverage))
    }

    func testWorkoutGates() {
        XCTAssertEqual(exercise(seconds: 1199), .unavailable(.insufficientDuration))
        XCTAssertEqual(exercise(work: { $0 < 600 ? 3 : 4 }), .unavailable(.variableWorkload))
        XCTAssertEqual(exercise(work: { $0.isMultiple(of: 2) ? 2 : 4 }), .unavailable(.variableWorkload))
        XCTAssertEqual(exercise(work: { (400..<521).contains($0) ? nil : 3 }), .unavailable(.dropout))
        XCTAssertEqual(exercise(work: { $0 < 600 && $0.isMultiple(of: 4) ? nil : 3 }), .unavailable(.insufficientCoverage))
        XCTAssertEqual(Workout.evaluate(heartRate: [], workload: nil, window: 0..<1200), .unavailable(.missingWorkload))
        XCTAssertEqual(exercise(hr: { _ in .nan }), .unavailable(.insufficientCoverage))
        XCTAssertEqual(exercise(work: { $0.isMultiple(of: 2) ? -1 : 0 }), .unavailable(.insufficientCoverage))
    }

    func testOrdinalAndUnresolvedEdgesAreOrderIndependent() {
        func audit(_ first: Int?, _ second: Int?) -> NightlyRrGapAudit.Result {
            let beats = [Beat(timestampSec: 0, rrMs: 1000, stratum: "A"),
                         Beat(timestampSec: 3.5, rrMs: 1000, stratum: "A", ordinal: first),
                         Beat(timestampSec: 3.5, rrMs: 2000, stratum: "B", ordinal: second),
                         Beat(timestampSec: 10, rrMs: 1000, stratum: "B")]
            let original = Array(beats.prefix(3))
            let trio = NightlyRrGapAudit.evaluate(original)
            XCTAssertEqual(trio, NightlyRrGapAudit.evaluate(original.reversed()))
            XCTAssertEqual(trio.overall.observedBeatCount, 3)
            let result = NightlyRrGapAudit.evaluate(beats)
            XCTAssertEqual(result, NightlyRrGapAudit.evaluate(beats.reversed()))
            XCTAssertEqual(result.overall.observedBeatCount, 4)
            return result
        }
        let ordered = audit(1, 2)
        XCTAssertEqual(ordered.ambiguousEdgeCount, 0)
        XCTAssertEqual(ordered.strata["A"]?.gapRunCount, 1)
        XCTAssertEqual(ordered.strata["B"]?.gapRunCount, 1)
        for unresolved in [audit(nil, nil), audit(1, nil), audit(1, 1)] {
            XCTAssertEqual(unresolved.ambiguousEdgeCount, 3)
            XCTAssertEqual(unresolved.overall.estimatedMissingBeats, 0)
            XCTAssertEqual(unresolved.overall.gapRunCount, 0)
            XCTAssertEqual(unresolved.overall.exposureSec, 0)
        }
    }

    func testMnarInclusiveTenPercentagePointExcess() {
        for (size, missingA, missingB, expectedFlag) in [(500, 150, 100, true), (500, 149, 100, false),
                                                          (10000, 2999, 2000, false)] {
            let beats = (0..<(size * 2)).compactMap { s -> Beat? in
                let isA = s < size
                guard !(100..<(100 + (isA ? missingA : missingB))).contains(s % size) else { return nil }
                return Beat(timestampSec: Double(s), rrMs: 1000, stratum: isA ? "A" : "B")
            }
            let result = NightlyRrGapAudit.evaluate(beats)
            XCTAssertEqual(result.strata["A"]?.expectedBeatCount, size)
            XCTAssertEqual(result.strata["A"]?.estimatedMissingBeats, missingA)
            XCTAssertEqual(result.strata["B"]?.expectedBeatCount, size)
            XCTAssertEqual(result.strata["B"]?.estimatedMissingBeats, missingB)
            XCTAssertEqual(result.strata["A"]?.mnarRiskFlag, expectedFlag)
            XCTAssertEqual(result.mnarRiskFlag, expectedFlag)
        }
    }

    func testDriftBoundaryValuesAndBands() {
        func evidence(_ hr1: Double, _ hr2: Double) -> Workout.Evidence? {
            let result = exercise(power: true, hr: { $0 < 600 ? hr1 : hr2 }, work: { $0 < 600 ? 150 : 135 })
            guard case .available(let value) = result else { return nil }
            return value
        }
        let five = evidence(152, 144)
        XCTAssertEqual(five?.decouplingPct, 5)
        XCTAssertEqual(five?.band, .moderateDrift)
        XCTAssertEqual(evidence(152, 143.999)?.band, .wellCoupled)
        let ten = evidence(102, 102)
        XCTAssertEqual(ten?.decouplingPct, 10)
        XCTAssertEqual(ten?.band, .moderateDrift)
        XCTAssertEqual(evidence(102, 102.001)?.band, .significantDecoupling)
    }

    func testWorkloadSteadinessBoundaries() {
        func shift(_ start: Double, _ speed: Double) -> Workout.Result {
            exercise(hr: { _ in 150 }, work: { $0 < 600 ? start : speed })
        }
        func variation(_ low: Double, _ high: Double) -> Workout.Result {
            exercise(power: true, hr: { _ in 150 }, work: { $0 % 600 < 300 ? low : high })
        }
        guard case .available = shift(2.5, 2.875) else { return XCTFail("15% mean shift rejected") }
        XCTAssertEqual(shift(3, 3.451), .unavailable(.variableWorkload))
        guard case .available = variation(51, 69) else { return XCTFail("15% population CV rejected") }
        XCTAssertEqual(variation(50.9, 69.1), .unavailable(.variableWorkload))
    }

    func testScaleInvariantWorkloadVariance() {
        func ride(_ a: Double, _ b: Double) -> Workout.Result {
            exercise(power: true, work: { $0.isMultiple(of: 2) ? a : b })
        }
        XCTAssertEqual(ride(1e-170, 3e-170), .unavailable(.variableWorkload))
        guard case .available(let huge) = ride(1e170, 1.1e170) else { return XCTFail("steady high load rejected") }
        XCTAssertEqual(huge.efFirstHalf / 1e170, 1.05 / 120, accuracy: 1e-14)
        XCTAssertEqual(huge.decouplingPct, 0)
        XCTAssertEqual(ride(.leastNonzeroMagnitude, .leastNonzeroMagnitude), .unavailable(.unrepresentableEfficiency))
    }

    func testExactWorkloadAndDriftCutoffs() {
        func ride(_ end: Double) -> Workout.Result {
            exercise(power: true, hr: { _ in 100 }, work: { $0 < 600 ? 100 : end })
        }
        for (end, expected) in [(95.0000000005, Workout.Band.wellCoupled),
                                (89.9999999995, .significantDecoupling)] {
            guard case .available(let e) = ride(end) else { return XCTFail("steady power rejected") }
            XCTAssertEqual(e.band, expected)
            XCTAssertTrue(expected == .wellCoupled ? e.decouplingPct < 5 : e.decouplingPct > 10)
        }
        guard case .available = ride(115) else { return XCTFail("exact 15% rejected") }
        XCTAssertEqual(ride(115.00000000005), .unavailable(.variableWorkload))
        XCTAssertEqual(exercise(hr: { _ in 150 }, work: { $0 < 600 ? 3 : 3.45 }), .unavailable(.variableWorkload))
        XCTAssertEqual(exercise(power: true, hr: { _ in 150 }, work: {
            $0 % 600 < 300 ? 84.99999999995 : 115.00000000005
        }), .unavailable(.variableWorkload))
    }

    func testLargeCountMissingFractionDifference() {
        for (missingA, totalA, missingB, totalB, flag) in [(663156701, 663159221, 449999, 500001, false),
                                                          (649997500, 650000000, 467998, 520000, true)] {
            var t = 0.0
            var beats: [Beat] = []
            for (label, rr, missing, total) in [("A", 300.0, missingA, totalA), ("B", 1000.0, missingB, totalB)] {
                let edges = total - missing - 1
                beats.append(Beat(timestampSec: t, rrMs: rr, stratum: label))
                for i in 0..<edges {
                    let k = missing / edges + (i < missing % edges ? 1 : 0)
                    t += (Double(k) + 1.5) * rr / 1000
                    beats.append(Beat(timestampSec: t, rrMs: rr, stratum: label))
                }
                t += 1
            }
            let result = NightlyRrGapAudit.evaluate(beats)
            XCTAssertEqual(result.strata["A"]?.expectedBeatCount, totalA)
            XCTAssertEqual(result.strata["B"]?.expectedBeatCount, totalB)
            XCTAssertEqual(result.mnarRiskFlag, flag)
        }
    }

    func testSubnormalShiftAndDriftBeforeEfRounding() {
        let q = Double.leastNonzeroMagnitude
        let shift = exercise(hr: { _ in 30 }, work: { ($0 < 375 ? 18 : $0 < 600 ? 19 : 21) * q })
        if case .available(let e) = shift {
            XCTAssertEqual(e.decouplingPct, -100.0 / 7, accuracy: 1e-12)
        } else { XCTFail("one-seventh shift rejected") }
        let drift = exercise(hr: { _ in 30 }, work: { ($0 < 600 ? 100 : 90) * q })
        guard case .available(let e) = drift else { return XCTFail("subnormal workout rejected") }
        XCTAssertEqual(e.efFirstHalf, 3 * q)
        XCTAssertEqual(e.efSecondHalf, 3 * q)
        XCTAssertEqual(e.band, .moderateDrift)
        XCTAssertEqual(e.decouplingPct, 10)
    }

    func testDriftDistinguishesOneSubnormalSampleAtTheCutoff() {
        // The normal samples have EF2/EF1 exactly 95/100. One equal positive subnormal
        // in each half raises the ratio by less than a Double ulp at the 5% boundary.
        let result = exercise(hr: { _ in 100 }, work: {
            if $0 % 600 == 0 { return Double.leastNonzeroMagnitude }
            return $0 < 600 ? 100 : 95
        })
        guard case .available(let e) = result else { return XCTFail("steady workout rejected") }
        XCTAssertEqual(e.band, .wellCoupled)
        XCTAssertEqual(e.decouplingPct, Double(5).nextDown)
    }

    func testOutputEfficiencyRoundsSubnormalTiesToEven() {
        let q = Double.leastNonzeroMagnitude
        func ride(_ multiple: Double) -> Workout.Result {
            exercise(hr: { _ in 30 }, work: { _ in multiple * q })
        }
        XCTAssertEqual(ride(15), .unavailable(.unrepresentableEfficiency))
        for multiple in [45.0, 75.0] {
            guard case .available(let e) = ride(multiple) else { return XCTFail("positive EF rejected") }
            XCTAssertEqual(e.efFirstHalf, 2 * q)
        }
    }
}
