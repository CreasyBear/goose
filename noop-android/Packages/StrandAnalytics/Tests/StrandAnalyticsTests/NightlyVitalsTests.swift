import XCTest
import WhoopProtocol
@testable import StrandAnalytics

final class NightlyVitalsTests: XCTestCase {

    private func cleanBin(
        start: Int,
        amp: Int,
        hrBpm: Int = 60,
        quarantine: Set<Int> = [],
        includeAux: Bool = true
    ) -> (rr: [RRInterval], hr: [HRSample], aux: [V18AuxSample], ss: [SleepStateSample]) {
        var rr: [RRInterval] = []
        var hr: [HRSample] = []
        var aux: [V18AuxSample] = []
        var ss: [SleepStateSample] = []
        for s in 0..<300 {
            let ts = start + s
            let ms = (s % 2 == 0) ? (1000 - amp) : (1000 + amp)
            rr.append(RRInterval(ts: ts, rrMs: ms, srcChannel: .whoop5Historical, transport: .whoopHistorical))
            hr.append(HRSample(ts: ts, bpm: hrBpm))
            if includeAux {
                aux.append(V18AuxSample(
                    ts: ts,
                    hrQualityFlags: quarantine.contains(s) ? 0x0D : 0x8D,
                    opticalAmpA: 36, opticalAmpB: 28
                ))
                ss.append(SleepStateSample(ts: ts, state: 2, rawByte: 0x20 | (ts & 3)))
            }
        }
        return (rr, hr, aux, ss)
    }

    // E07: 90 s gap and 30 s reconnect gap split runs cleanly — zero cross-gap splice
    func testE07ReconnectGapSplitsRunsWithoutSplice() {
        let t0 = 1_700_000_000
        let e07Rule = NightlyVitals.Rule(id: "lt-v1-e07", version: 1, minCleanBeats: 4, minLegalPairs: 2, minNormalSumMs: 0.0, minValidWindows: 1, requireHalfFullBins: false)
        let e07RR = [
            RRInterval(ts: t0, rrMs: 800, srcChannel: .whoop5Historical),
            RRInterval(ts: t0 + 1, rrMs: 810, srcChannel: .whoop5Historical),
            RRInterval(ts: t0 + 91, rrMs: 1000, srcChannel: .whoop5Historical),
            RRInterval(ts: t0 + 92, rrMs: 1010, srcChannel: .whoop5Historical),
        ]
        let s1 = SleepSession(start: t0, end: t0 + 300, efficiency: 0.9, stages: [], restingHR: nil, avgHRV: nil)
        let out90 = NightlyVitals.evaluate(sessions: [s1], rr: e07RR, hr: [], mask: .empty, rule: e07Rule)
        XCTAssertEqual(out90.hrvReason, .ok)
        XCTAssertEqual(out90.hrvMs!, 10.0, accuracy: 1e-6)

        var rr: [RRInterval] = []
        for b in 0..<3 {
            let base = t0 + b * 300
            for s in 0..<150 {
                rr.append(RRInterval(ts: base + s, rrMs: (s % 2 == 0) ? 800 : 806, srcChannel: .whoop5Historical))
            }
            for s in 180..<300 {
                rr.append(RRInterval(ts: base + s, rrMs: (s % 2 == 0) ? 1000 : 1006, srcChannel: .whoop5Historical))
            }
        }
        let session = SleepSession(start: t0, end: t0 + 900, efficiency: 0.9, stages: [], restingHR: nil, avgHRV: nil)
        let out = NightlyVitals.evaluate(sessions: [session], rr: rr, hr: [], mask: .empty, rule: .ltV1)
        XCTAssertEqual(out.hrvReason, .ok)
        XCTAssertEqual(out.hrvMs!, 6.0, accuracy: 1e-6)
    }

    // E08: Hardware quality mask causes, missing-aux ungated, raw-500 fill boundary
    func testE08HardwareMaskSwapsMissingAuxAndRaw500FillBoundary() {
        XCTAssertTrue(NightlyVitals.HardwareQuality.isRawFillBeat(rrMs: 500, srcChannel: 5, sameSecondHrBpm: 99))
        XCTAssertTrue(NightlyVitals.HardwareQuality.isRawFillBeat(rrMs: 500, srcChannel: 7, sameSecondHrBpm: 60))
        XCTAssertFalse(NightlyVitals.HardwareQuality.isRawFillBeat(rrMs: 500, srcChannel: 5, sameSecondHrBpm: 100))
        XCTAssertFalse(NightlyVitals.HardwareQuality.isRawFillBeat(rrMs: 499, srcChannel: 5, sameSecondHrBpm: 60))
        XCTAssertFalse(NightlyVitals.HardwareQuality.isRawFillBeat(rrMs: 501, srcChannel: 5, sameSecondHrBpm: 60))
        XCTAssertFalse(NightlyVitals.HardwareQuality.isRawFillBeat(rrMs: 512, srcChannel: 5, sameSecondHrBpm: 60))
        XCTAssertFalse(NightlyVitals.HardwareQuality.isRawFillBeat(rrMs: 500, srcChannel: 5, sameSecondHrBpm: nil))

        let t0 = 1_700_010_000
        var rr: [RRInterval] = []; var hr: [HRSample] = []; var aux: [V18AuxSample] = []; var ss: [SleepStateSample] = []
        for b in 0..<3 {
            let bin = cleanBin(start: t0 + b * 300, amp: 2)
            rr.append(contentsOf: bin.rr); hr.append(contentsOf: bin.hr)
            aux.append(contentsOf: bin.aux); ss.append(contentsOf: bin.ss)
        }
        // Inject opticalMarker128 (20s), opticalInconsistent (5s), notOnWrist (20s)
        for idx in 0..<20 { aux[idx] = V18AuxSample(ts: t0 + idx, hrQualityFlags: 0x8D, opticalAmpA: 128, opticalAmpB: 128) }
        for idx in 20..<25 { aux[idx] = V18AuxSample(ts: t0 + idx, hrQualityFlags: 0x8D, opticalAmpA: 128, opticalAmpB: 28) }
        for idx in 25..<45 { aux[idx] = V18AuxSample(ts: t0 + idx, hrQualityFlags: 0x8D, opticalBaselineA: 0, opticalBaselineB: 0) }

        let mask = NightlyVitals.HardwareQuality.mask(aux: aux, sleepState: ss, wristOff: [], start: t0, end: t0 + 900)
        XCTAssertEqual(mask.opticalMarker128Seconds, 20)
        XCTAssertEqual(mask.opticalInconsistentSeconds, 5)
        XCTAssertEqual(mask.notOnWristSeconds, 20)
        XCTAssertEqual(mask.evidenceSeconds, 900)

        let session = SleepSession(start: t0, end: t0 + 900, efficiency: 0.9, stages: [], restingHR: nil, avgHRV: nil)
        let defOut = NightlyVitals.evaluate(sessions: [session], rr: rr, hr: hr, mask: mask, rule: .ltV1)
        let strictOut = NightlyVitals.evaluate(sessions: [session], rr: rr, hr: hr, mask: mask, rule: .ltV1Strict)

        XCTAssertEqual(defOut.hrvReason, .ok)
        XCTAssertEqual(defOut.audit.nHardwareGated, 0)
        XCTAssertEqual(strictOut.audit.nHardwareGated, 45)
        XCTAssertEqual(strictOut.audit.opticalMarker128Seconds, 20)
        XCTAssertEqual(strictOut.audit.notOnWristSeconds, 20)
    }

    // E09: Exact 10% cap (120/1200 pass), anti-laundering (121/1200 fail), 3 clean + 1 bad pass, equal mean 14/3
    func testE09TenPercentCapAntiLaunderingAndEqualArithmeticMean() {
        let t0 = 1_700_020_000
        let q30 = Set(stride(from: 0, to: 300, by: 10))
        let q31 = q30.union([1])
        let session = SleepSession(start: t0, end: t0 + 1200, efficiency: 0.9, stages: [], restingHR: nil, avgHRV: nil)

        func run(_ qs: [Set<Int>]) -> NightlyVitals.Outcome {
            var rr: [RRInterval] = []; var hr: [HRSample] = []; var aux: [V18AuxSample] = []; var ss: [SleepStateSample] = []
            for b in 0..<4 {
                let bin = cleanBin(start: t0 + b * 300, amp: 2, quarantine: qs[b])
                rr.append(contentsOf: bin.rr); hr.append(contentsOf: bin.hr)
                aux.append(contentsOf: bin.aux); ss.append(contentsOf: bin.ss)
            }
            let mask = NightlyVitals.HardwareQuality.mask(aux: aux, sleepState: ss, wristOff: [], start: t0, end: t0 + 1200)
            return NightlyVitals.evaluate(sessions: [session], rr: rr, hr: hr, mask: mask, rule: .ltV1)
        }

        let exact10 = run([q30, q30, q30, q30])
        XCTAssertEqual(exact10.hrvReason, .ok)
        XCTAssertEqual(exact10.hrvMs!, 4.0, accuracy: 1e-6)
        XCTAssertEqual(exact10.audit.affectedOriginals, 120)

        let over10 = run([q31, q30, q30, q30])
        XCTAssertNil(over10.hrvMs)
        XCTAssertEqual(over10.hrvReason, .hardwareGated) // 121/1200 hardware-gated refuses whole night

        let oneBadThreeClean = run([q31, [], [], []])
        XCTAssertEqual(oneBadThreeClean.hrvReason, .ok)
        XCTAssertEqual(oneBadThreeClean.audit.windowsValid, 3)
        XCTAssertEqual(oneBadThreeClean.hrvMs!, 4.0, accuracy: 1e-6)

        // Equal arithmetic mean of W(1), W(2), W(4) = (2 + 4 + 8)/3 = 14/3 (not RMS!)
        var rrM: [RRInterval] = []; var hrM: [HRSample] = []
        for (b, amp) in [(0, 1), (1, 2), (2, 4)] {
            let bin = cleanBin(start: t0 + b * 300, amp: amp, includeAux: false)
            rrM.append(contentsOf: bin.rr); hrM.append(contentsOf: bin.hr)
        }
        let s3 = SleepSession(start: t0, end: t0 + 900, efficiency: 0.9, stages: [], restingHR: nil, avgHRV: nil)
        let meanOut = NightlyVitals.evaluate(sessions: [s3], rr: rrM, hr: hrM, mask: .empty, rule: .ltV1)
        XCTAssertEqual(meanOut.hrvReason, .ok)
        XCTAssertEqual(meanOut.hrvMs!, 14.0 / 3.0, accuracy: 1e-6)
    }

    // E10: Unit scale 1.0 vs 125/128 (rrHrRatio reveals 2.4% scale mismatch)
    func testE10UnitScaleNeutralityAndRrHrRatio() {
        let t0 = 1_700_030_000
        var rr: [RRInterval] = []; var hr: [HRSample] = []
        for b in 0..<3 {
            let bin = cleanBin(start: t0 + b * 300, amp: 2, hrBpm: 60, includeAux: false)
            rr.append(contentsOf: bin.rr); hr.append(contentsOf: bin.hr)
        }
        let s = SleepSession(start: t0, end: t0 + 900, efficiency: 0.9, stages: [], restingHR: nil, avgHRV: nil)
        let out1 = NightlyVitals.evaluate(sessions: [s], rr: rr, hr: hr, rule: .ltV1)
        let ticksRule = NightlyVitals.Rule(id: "lt-v1-ticks", version: 1, rrScale: 1000.0 / 1024.0)
        let outTicks = NightlyVitals.evaluate(sessions: [s], rr: rr, hr: hr, rule: ticksRule)

        XCTAssertEqual(out1.hrvMs!, 4.0, accuracy: 1e-6)
        XCTAssertEqual(outTicks.hrvMs!, 4.0 * 125.0 / 128.0, accuracy: 1e-6)
        XCTAssertEqual(out1.audit.rrHrRatio!, 1.0, accuracy: 1e-6)
        XCTAssertEqual(outTicks.audit.rrHrRatio!, 1.024, accuracy: 1e-6)
    }

    // E12: RHR 5m/30m exact 240-sample boundary, 6 consecutive bins, duplicate rejection, sparse 24 bpm refusal
    func testE12NamedRhrStrictBoundariesAndRefusal() {
        let t0 = 1_700_040_000
        func makeHr(_ lastBinCount: Int) -> [HRSample] {
            var hr: [HRSample] = []
            for s in 0..<300 { hr.append(HRSample(ts: t0 + s, bpm: 70)) }
            for b in 1...5 {
                let base = t0 + b * 300
                for s in 0..<300 { hr.append(HRSample(ts: base + s, bpm: (s % 2 == 0) ? 55 : 56)) }
            }
            for s in 0..<lastBinCount { hr.append(HRSample(ts: t0 + 1800 + s, bpm: 57)) }
            return hr
        }
        let s7 = SleepSession(start: t0, end: t0 + 2100, efficiency: 0.9, stages: [], restingHR: nil, avgHRV: nil)
        let s6 = SleepSession(start: t0 + 300, end: t0 + 2100, efficiency: 0.9, stages: [], restingHR: nil, avgHRV: nil)

        let full = NightlyVitals.evaluate(sessions: [s7], rr: [], hr: makeHr(300))
        XCTAssertEqual(full.rhrLow5!, 55.5, accuracy: 1e-9)
        XCTAssertEqual(full.rhrLow30!, 55.75, accuracy: 1e-9)
        XCTAssertEqual(full.rhrReason, .ok)

        let exact240 = NightlyVitals.evaluate(sessions: [s6], rr: [], hr: makeHr(240))
        XCTAssertEqual(exact240.rhrLow5!, 55.5, accuracy: 1e-9)
        XCTAssertEqual(exact240.rhrLow30!, 96930.0 / 1740.0, accuracy: 1e-9)
        XCTAssertEqual(exact240.rhrReason, .ok)

        let fail239 = NightlyVitals.evaluate(sessions: [s6], rr: [], hr: makeHr(239))
        XCTAssertEqual(fail239.rhrLow5!, 55.5, accuracy: 1e-9)
        XCTAssertNil(fail239.rhrLow30)
        XCTAssertEqual(fail239.rhrReason, .underCoverage)

        // Duplicate same-second sample 240 times cannot meet 240 distinct seconds
        let dupHr = Array(repeating: HRSample(ts: t0 + 10, bpm: 52), count: 240)
        let dupOut = NightlyVitals.evaluate(sessions: [s7], rr: [], hr: dupHr)
        XCTAssertNil(dupOut.rhrLow5)
        XCTAssertNil(dupOut.rhrLow30)

        // Sparse lone 24 bpm never falls back to 24
        let sparseOut = NightlyVitals.evaluate(sessions: [s7], rr: [], hr: [HRSample(ts: t0 + 10, bpm: 24)])
        XCTAssertNil(sparseOut.rhrLow5)
        XCTAssertNil(sparseOut.rhrLow30)

        // 240 nominal seconds minus one conflicting second is 239, even if one value is implausible.
        let conflict = (0..<240).map { HRSample(ts: t0 + $0, bpm: 55) } + [HRSample(ts: t0, bpm: 24)]
        let conflictingOut = NightlyVitals.evaluate(sessions: [s7], rr: [], hr: conflict)
        XCTAssertNil(conflictingOut.rhrLow5)
        XCTAssertEqual(conflictingOut.rhrReason, .underCoverage)
    }

    // E13 & E14: Half-open bin boundaries, ord sorting/ambiguity, over-count refusal with zero nap fallback
    func testE13AndE14BinBoundariesOrdAndOverCountNoNapFallback() {
        let t0 = 1_700_050_000
        // Shuffled same-second ord 0,1,2 -> chronological [900, 1000, 920]
        let shuffled = [
            RRInterval(ts: t0, rrMs: 920, ord: 2),
            RRInterval(ts: t0, rrMs: 900, ord: 0),
            RRInterval(ts: t0, rrMs: 1000, ord: 1),
        ]
        let (sorted, amb) = NightlyVitals.canonicalSortRR(shuffled)
        XCTAssertFalse(amb)
        XCTAssertEqual(sorted.map(\.rrMs), [900, 1000, 920])
        XCTAssertEqual(HRVAnalyzer.rmssdRaw(sorted.map { Double($0.rrMs) })!, 8200.0.squareRoot(), accuracy: 1e-9)

        // E14: over-counted bin 0 in 40-min main night + clean 30-min afternoon nap -> refused overCount, zero nap substitution
        let nightStart = 1_768_442_400 // 2026-01-15T02:00:00Z
        var rr: [RRInterval] = []
        for s in 0..<300 {
            rr.append(RRInterval(ts: nightStart + s, rrMs: 1000, srcChannel: .whoop5Historical, ord: 0))
            rr.append(RRInterval(ts: nightStart + s, rrMs: 1000, srcChannel: .whoop5Historical, ord: 1))
        }
        for b in 1..<8 { rr.append(contentsOf: cleanBin(start: nightStart + b * 300, amp: 2, includeAux: false).rr) }
        let napStart = nightStart + 12 * 3600
        for b in 0..<6 { rr.append(contentsOf: cleanBin(start: napStart + b * 300, amp: 1, includeAux: false).rr) }

        let main = SleepSession(start: nightStart, end: nightStart + 2400, efficiency: 0.9, stages: [], restingHR: nil, avgHRV: nil)
        let nap = SleepSession(start: napStart, end: napStart + 1800, efficiency: 0.9, stages: [], restingHR: nil, avgHRV: nil)
        let out = NightlyVitals.evaluate(sessions: [main, nap], rr: rr, hr: [])
        XCTAssertNil(out.hrvMs)
        XCTAssertEqual(out.hrvReason, .overCount)
    }

    // Legacy malik-v1 rule delegates directly to SleepStager
    func testMalikV1DelegatesToShippedSleepStager() {
        let t0 = 1_700_070_000
        var rr: [RRInterval] = []; var hr: [HRSample] = []
        for b in 0..<3 {
            let bin = cleanBin(start: t0 + b * 300, amp: 20, hrBpm: 56, includeAux: false)
            rr.append(contentsOf: bin.rr); hr.append(contentsOf: bin.hr)
        }
        let s = SleepSession(start: t0, end: t0 + 900, efficiency: 0.9, stages: [], restingHR: nil, avgHRV: nil)
        let out = NightlyVitals.evaluate(sessions: [s], rr: rr, hr: hr, rule: .malikV1)
        XCTAssertEqual(out.hrvMs, SleepStager.sessionAvgHRV(start: s.start, end: s.end, rr: rr))
        XCTAssertEqual(out.rhrLow5, SleepStager.sessionRestingHR(start: s.start, end: s.end, hr: hr).map(Double.init))
    }
}
