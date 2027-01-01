import XCTest
@testable import StrandAnalytics
import WhoopProtocol

final class NightlyHrvJitterGateTests: XCTestCase {

    // MARK: - BIO-2: Sub-20% R-R jitter gate + median nightly aggregation

    private func sinusWindow(
        startTs: Int,
        count: Int = 285,
        meanMs: Double = 1050.0,
        ampMs: Double = 44.0
    ) -> [RRInterval] {
        var cumMs = 0
        return (0..<count).map { i in
            let rr = Int((meanMs + ampMs * sin(2.0 * Double.pi * Double(i) / 4.2)).rounded())
            let row = RRInterval(ts: startTs + cumMs / 1000, rrMs: rr)
            cumMs += rr
            return row
        }
    }

    private func injectMultiplicativeJitter(
        _ base: [RRInterval],
        indices: [Int],
        factors: [Double]
    ) -> [RRInterval] {
        var jitterMap: [Int: Double] = [:]
        for (k, idx) in indices.enumerated() {
            jitterMap[idx] = factors[k % factors.count]
        }
        return base.enumerated().map { i, row in
            guard let factor = jitterMap[i] else { return row }
            let perturbed = Int((Double(row.rrMs) * (1.0 + factor)).rounded())
            return RRInterval(ts: row.ts, rrMs: perturbed)
        }
    }

    func testNightlyWindowGateRejectsOrCleansSub20PercentJitterAcrossRates() {
        let base = sinusWindow(startTs: 1_700_000_000)
        guard let rawTrue = HRVAnalyzer.rmssdRaw(base.map { Double($0.rrMs) }) else {
            return XCTFail("Expected non-nil baseline RMSSD")
        }
        XCTAssertTrue(rawTrue >= 38.0 && rawTrue <= 50.0, "baseline should resemble ~45 ms healthy night")

        // Clean physiological RSA window must pass untouched with zero rejected beats.
        let cleanRes = HRVAnalyzer.analyzeNightlyWindow(base.map { Double($0.rrMs) })
        XCTAssertFalse(cleanRes.rejectedForArtefacts)
        XCTAssertEqual(cleanRes.affectedBeats, 0)
        XCTAssertEqual(cleanRes.rmssd ?? -1, rawTrue, accuracy: 1e-9)

        let mags10To18 = [0.18, -0.16, 0.14, -0.12, 0.10, -0.17, 0.15, -0.11]
        let mags10To12 = [0.10, -0.11, 0.12, -0.10, 0.11, -0.12]

        // ±10-12% on 2% of the beats inflates RMSSD by 13%; every other combination by more than 15%.
        let rates: [(String, [Int])] = [
            ("2%", [20, 65, 110, 155, 200, 245]),
            ("5%", (0..<15).map { 10 + 18 * $0 }),
            ("10%", (0..<29).map { 5 + 9 * $0 }),
        ]

        for (label, indices) in rates {
            for (mags, mild) in [(mags10To18, false), (mags10To12, true)] {
                let rrRows = injectMultiplicativeJitter(base, indices: indices, factors: mags)
                let vals = rrRows.map { Double($0.rrMs) }
                let rawJittered = HRVAnalyzer.rmssdRaw(vals) ?? 0
                let floor = label == "2%" && mild ? 1.12 : 1.15
                XCTAssertGreaterThan(rawJittered, rawTrue * floor, "\(label) raw should inflate significantly")

                let gated = HRVAnalyzer.analyzeNightlyWindow(vals)
                if label == "5%" || label == "10%" {
                    XCTAssertTrue(gated.rejectedForArtefacts, "\(label) +/-10-18% jitter must reject window")
                    XCTAssertNil(gated.rmssd, "\(label) +/-10-18% jitter must yield nil RMSSD")
                } else if !gated.rejectedForArtefacts {
                    guard let cleaned = gated.rmssd else {
                        return XCTFail("Expected cleaned RMSSD when non-rejected")
                    }
                    XCTAssertLessThanOrEqual(
                        abs(cleaned - rawTrue) / rawTrue,
                        0.05,
                        "2% surviving window RMSSD (\(cleaned)) must stay near truth (\(rawTrue))"
                    )
                }
            }
        }
    }

    func testSessionAvgHRVUsesRcH16MalikMeanAndDiagnosticHelperFlagsCorruptedSinusoidWindows() {
        let t0 = 1_700_010_000
        func waveWindow(_ start: Int, _ amp: Double) -> [RRInterval] {
            sinusWindow(startTs: start, count: 240, meanMs: 1000.0, ampMs: amp)
        }

        let fiveWinRR = waveWindow(t0, 20.0)
            + waveWindow(t0 + 300, 25.0)
            + waveWindow(t0 + 600, 30.0)
            + waveWindow(t0 + 900, 35.0)
            + waveWindow(t0 + 1200, 95.0)
        let wins5 = SleepStager.sessionHrvWindows(start: t0, end: t0 + 1500, rr: fiveWinRR, stages: [])
            .compactMap { $0.rmssd }
        XCTAssertEqual(wins5.count, 5)
        let mean5 = wins5.reduce(0, +) / Double(wins5.count)
        XCTAssertEqual(SleepStager.sessionAvgHRV(start: t0, end: t0 + 1500, rr: fiveWinRR) ?? -1, mean5, accuracy: 1e-9)

        let fourWinRR = fiveWinRR.filter { $0.ts < t0 + 1200 }
        let wins4 = SleepStager.sessionHrvWindows(start: t0, end: t0 + 1200, rr: fourWinRR, stages: [])
            .compactMap { $0.rmssd }
        XCTAssertEqual(wins4.count, 4)
        let mean4 = wins4.reduce(0, +) / Double(wins4.count)
        XCTAssertEqual(
            SleepStager.sessionAvgHRV(start: t0, end: t0 + 1200, rr: fourWinRR) ?? -1,
            mean4,
            accuracy: 1e-9
        )

        // Diagnostic helper `analyzeNightlyWindow` still flags corrupted periodic-sinusoid windows
        // directly, while `sessionAvgHRV` stays on the rc-h16 Malik-mean value path.
        let mags = [0.18, -0.16, 0.14, -0.12, 0.10, -0.15]
        let badIdx = (0..<24).map { 4 + 9 * $0 }
        let badWindow = injectMultiplicativeJitter(waveWindow(t0 + 300, 44.0), indices: badIdx, factors: mags)
        let diag = HRVAnalyzer.analyzeNightlyWindow(badWindow.map { Double($0.rrMs) })
        XCTAssertTrue(diag.rejectedForArtefacts)
        XCTAssertNil(diag.rmssd)

        let mixedRR = waveWindow(t0, 44.0)
            + badWindow
            + injectMultiplicativeJitter(waveWindow(t0 + 600, 44.0), indices: badIdx, factors: mags)
            + injectMultiplicativeJitter(waveWindow(t0 + 900, 44.0), indices: badIdx, factors: mags)
            + waveWindow(t0 + 1200, 46.0)
        XCTAssertFalse(SleepStager.sessionHrvOverCounted(start: t0, end: t0 + 1500, rr: mixedRR))
        let mixedWindows = SleepStager.sessionHrvWindows(start: t0, end: t0 + 1500, rr: mixedRR, stages: [])
            .compactMap { $0.rmssd }
        XCTAssertEqual(mixedWindows.count, 5, "C1 value path must not discard populated windows")
        XCTAssertEqual(
            SleepStager.sessionAvgHRV(start: t0, end: t0 + 1500, rr: mixedRR) ?? -1,
            mixedWindows.reduce(0, +) / Double(mixedWindows.count),
            accuracy: 1e-9
        )
    }
}
