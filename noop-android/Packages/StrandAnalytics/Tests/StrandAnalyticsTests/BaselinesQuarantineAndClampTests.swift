import XCTest
import WhoopStore
@testable import StrandAnalytics

final class BaselinesQuarantineAndClampTests: XCTestCase {
    func testFiveSevereUnflaggedHRVDipsLeaveSubsequentDepressionVisible() {
        let cfg = ChargeBaselines.hrvCfg
        let dip = 3.4
        let alpha = Baselines.lambda(halfLife: cfg.halfLifeS)
        var state = Baselines.foldHistory(Array(repeating: 4.0, count: 30), cfg: cfg)
        for _ in 1...5 {
            let previousSpread = state.spread
            let boundary = state.baseline - 3 * previousSpread
            let bounded = Baselines.update(state, value: boundary, cfg: cfg, rejectHardOutliers: false)
            let residualCap = 3 * Baselines.sigma(state)
            state = Baselines.update(state, value: dip, cfg: cfg, rejectHardOutliers: false)
            XCTAssertEqual(state.baseline, bounded.baseline)
            let carriedSpread = (1 - alpha) * previousSpread
            XCTAssertEqual(state.spread, carriedSpread + alpha * residualCap, accuracy: 1e-12)
            XCTAssertLessThan(state.spread, carriedSpread + alpha * abs(dip - state.baseline))
        }
        XCTAssertLessThan(RecoveryScorer.zScore(3.76, mean: state.baseline, spread: state.spread), -1.10)
    }

    func testYoungCenterUsesWiderBandAndThreeNightHalfLife() {
        let cfg = ChargeBaselines.hrvCfg
        let initial = 4.5, level = 4.0
        var state = Baselines.update(nil, value: initial, cfg: cfg)
        // A 0.5 step exceeds the mature 0.24 band but fits the young 0.60 band.
        for accepted in 1...7 {
            state = Baselines.update(state, value: level, cfg: cfg)
            let expected = level + (initial - level) * pow(0.5, Double(accepted) / 3)
            XCTAssertEqual(state.baseline, expected, accuracy: 1e-12)
            XCTAssertEqual(state.nValid, accepted + 1)
        }
    }

    func testSevereYoungStepCapsTheResidualAtThreeInflatedSigmas() throws {
        let cfg = ChargeBaselines.hrvCfg
        let seed = Baselines.update(nil, value: 4.5, cfg: cfg)
        let next = Baselines.update(seed, value: 3.4, cfg: cfg)
        let cap = 3 * 2.5 * Baselines.sigma(seed)
        XCTAssertGreaterThan(abs(3.4 - next.baseline), cap)
        let alpha = Baselines.lambda(halfLife: try XCTUnwrap(cfg.earlyHalfLifeS))
        XCTAssertEqual(next.spread, (1 - alpha) * seed.spread + alpha * cap, accuracy: 1e-12)
    }

    func testFourWeekFitnessShiftFollowsMatureCenterHalfLife() {
        let cfg = ChargeBaselines.hrvCfg
        var state = Baselines.foldHistory(Array(repeating: 4.0, count: 30), cfg: cfg)
        let step = 1.5 * Baselines.sigma(state)
        for _ in 1...28 {
            state = Baselines.update(state, value: 4.0 + step, cfg: cfg)
        }
        XCTAssertEqual(state.baseline, 4.0 + 0.75 * step, accuracy: 1e-12)
        XCTAssertEqual(state.nValid, 58)
    }

    private func day(_ n: Int) -> String { String(format: "2026-03-%02d", n) }

    func testReasonsMergeAcrossOverlappingAndOpenWindows() {
        let rest = BaselineExclusionWindow(startDay: day(2), endDay: day(4), reason: .restMode)
        let illness = BaselineExclusionWindow(startDay: day(4), endDay: nil, reason: .illnessSignal)
        for windows in [[rest, illness, rest], [illness, rest]] {
            let set = BaselineExclusionSet(loggedFeverDays: [day(4)], windows: windows)
            XCTAssertFalse(set.isExcluded(day: day(1)))
            XCTAssertEqual(set.reasons(forDay: day(2)), [.restMode])
            XCTAssertEqual(set.reasons(forDay: day(4)), [.fever, .illnessSignal, .restMode])
            XCTAssertEqual(set.reasons(forDay: day(5)), [.illnessSignal])
        }
    }

    func testInvalidBoundsFeverKeysAndQueriesAreDiscarded() {
        let invalid = BaselineExclusionSet(loggedFeverDays: ["2026-02-30"], windows: [
            .init(startDay: "", endDay: nil, reason: .restMode),
            .init(startDay: "2026-02-30", endDay: nil, reason: .illnessSignal),
            .init(startDay: day(1), endDay: "2026-3-02", reason: .fever),
            .init(startDay: day(3), endDay: day(1), reason: .restMode)
        ])
        for key in [day(1), day(2), day(19), "2026-02-30"] {
            XCTAssertFalse(invalid.isExcluded(day: key))
            XCTAssertEqual(invalid.reasons(forDay: key), [])
        }
        let active = BaselineExclusionSet(windows: [
            .init(startDay: "2026-02-01", endDay: nil, reason: .restMode)
        ])
        for key in ["2026-02-30", "2026-3-02", "invalid"] {
            XCTAssertFalse(active.isExcluded(day: key))
            XCTAssertEqual(active.reasons(forDay: key), [])
        }
    }

    private func row(_ n: Int, hrv: Double = 52, rhr: Int = 60, resp: Double = 15, skin: Double = 34) -> DailyMetric {
        DailyMetric(day: day(n), totalSleepMin: nil, efficiency: nil, deepMin: nil,
                    remMin: nil, lightMin: nil, disturbances: nil, restingHr: rhr,
                    avgHrv: hrv, recovery: nil, strain: nil, exerciseCount: nil,
                    respRateBpm: resp, skinTempC: skin)
    }

    func testDatedRestAndIllnessHoldAllBaselinesAndAgeThroughMissingRows() throws {
        let rows = (1...14).map { row($0) } + [
            row(15, hrv: 45, rhr: 64, resp: 17, skin: 34.4),
            row(16, hrv: 58, rhr: 56, resp: 13, skin: 33.6),
            row(18)
        ]
        for reason in [BaselineExclusionReason.restMode, .illnessSignal] {
            let set = BaselineExclusionSet(windows: [
                .init(startDay: day(15), endDay: day(17), reason: reason)
            ])
            func resolve(_ scored: Int, _ policy: BaselineExclusionSet) -> ChargeBaselines.Resolved {
                ChargeBaselines.resolve(imported: [], own: rows, scoredDay: day(scored),
                                        hrvEpoch: 0, recoveryEpoch: 0, exclusions: policy)
            }
            for scored in 2...15 {
                XCTAssertEqual(resolve(scored, set), resolve(scored, .empty))
            }
            let before = resolve(15, set)
            for scored in 16...18 {
                let held = resolve(scored, set)
                XCTAssertTrue(held.feverDays.isEmpty)
                for (a, b) in [(before.hrv, held.hrv), (before.restingHR, held.restingHR),
                               (before.resp, held.resp), (try XCTUnwrap(before.skinTemp), try XCTUnwrap(held.skinTemp))] {
                    XCTAssertEqual(b.baseline.bitPattern, a.baseline.bitPattern)
                    XCTAssertEqual(b.spread.bitPattern, a.spread.bitPattern)
                    XCTAssertEqual(b.nValid, 14)
                    XCTAssertEqual(b.nightsSinceUpdate, scored - 15)
                }
            }
            let resumed = resolve(19, set)
            XCTAssertEqual(resumed.hrv.nValid, 15)
            XCTAssertEqual(resumed.hrv.nightsSinceUpdate, 0)
        }
    }

    func testLoggedFeverAndDatedFeverProduceIdenticalResolutions() {
        let rows = (1...15).map { row($0) }
        let logged = ChargeBaselines.resolve(imported: [], own: rows, scoredDay: day(16),
                                              hrvEpoch: 0, recoveryEpoch: 0,
                                              userLoggedFeverDays: [day(15)])
        for policy in [BaselineExclusionSet(loggedFeverDays: [day(15)]),
                       BaselineExclusionSet(windows: [
                           .init(startDay: day(15), endDay: day(15), reason: .fever)
                       ])] {
            let dated = ChargeBaselines.resolve(imported: [], own: rows, scoredDay: day(16),
                                                hrvEpoch: 0, recoveryEpoch: 0, exclusions: policy)
            XCTAssertEqual(dated, logged)
            XCTAssertEqual(dated.feverDays, [day(15)])
        }
    }

    func testOwnFeverDiagnosisAndHandoffCountOnTheSameQuarantinedHistory() {
        let rows = (1...15).map { row($0, skin: $0 == 12 ? 35.2 : 34) }
        let set = BaselineExclusionSet(loggedFeverDays: [day(13)], windows: [
            .init(startDay: day(14), endDay: day(14), reason: .restMode),
            .init(startDay: day(15), endDay: nil, reason: .illnessSignal)
        ])
        let ownInputs = rows.map {
            ChargeBaselines.NightInput(day: $0.day, hrvMs: $0.avgHrv, rhr: $0.restingHr.map(Double.init),
                                       resp: $0.respRateBpm, skinTempC: $0.skinTempC)
        }
        let feverDays = ChargeBaselines.ownFeverDays(ownNights: ownInputs, anchorDay: day(15), exclusions: set)
        XCTAssertEqual(feverDays, [day(12), day(13)])
        let result = ChargeBaselines.resolve(imported: [], own: rows, scoredDay: day(16),
                                             hrvEpoch: 0, recoveryEpoch: 0, exclusions: set)
        XCTAssertEqual(result.feverDays, feverDays)
        for history in [result.hrvHistory, result.restingHRHistory, result.respHistory] {
            XCTAssertEqual(history.ownValidNights, 11)
        }
    }

    func testAllImportedNightsQuarantinedPreservesHoldsWithoutReportingSeed() throws {
        let set = BaselineExclusionSet(windows: [
            .init(startDay: day(14), endDay: day(14), reason: .restMode)
        ])
        let result = ChargeBaselines.resolve(imported: [row(14), row(15)], own: (1...13).map { row($0) },
                                             scoredDay: day(16), hrvEpoch: 0, recoveryEpoch: 0,
                                             userLoggedFeverDays: [day(15)], exclusions: set)
        for history in [result.hrvHistory, result.restingHRHistory, result.respHistory] {
            XCTAssertFalse(history.seededByImport)
            XCTAssertEqual(history.importedNights, 0)
            XCTAssertEqual(history.ownValidNights, 13)
        }
        XCTAssertEqual(result.feverDays, [day(15)])
        for state in [result.hrv, result.restingHR, result.resp, try XCTUnwrap(result.skinTemp)] {
            XCTAssertEqual(state.nValid, 13)
            XCTAssertEqual(state.nightsSinceUpdate, 2)
        }
    }

    func testEpochBoundaryQuarantineAndImportHandoffForAllMetrics() throws {
        let epoch = 1_772_496_000.0 // 2026-03-03 00:00 UTC
        let own = [row(1)] + (5...19).map { row($0) }
        let imported = [row(3), row(4)]
        let set = BaselineExclusionSet(windows: [
            .init(startDay: day(18), endDay: day(18), reason: .restMode),
            .init(startDay: day(3), endDay: day(3), reason: .illnessSignal)
        ])
        func resolve(_ scored: Int) -> ChargeBaselines.Resolved {
            ChargeBaselines.resolve(imported: imported, own: own, scoredDay: day(scored),
                                    hrvEpoch: epoch, recoveryEpoch: epoch, exclusions: set)
        }
        let boundary = resolve(4)
        let seeded = resolve(19)
        let handedOff = resolve(20)
        for history in [seeded.hrvHistory, seeded.restingHRHistory, seeded.respHistory] {
            XCTAssertEqual(history.ownValidNights, 13)
            XCTAssertEqual(history.importedNights, 1)
            XCTAssertTrue(history.seededByImport)
        }
        for history in [handedOff.hrvHistory, handedOff.restingHRHistory, handedOff.respHistory] {
            XCTAssertEqual(history.ownValidNights, 14)
            XCTAssertEqual(history.importedNights, 0)
            XCTAssertFalse(history.seededByImport)
        }
        for (result, count, age) in [(boundary, 0, 1), (seeded, 14, 1), (handedOff, 14, 0)] {
            for state in [result.hrv, result.restingHR, result.resp, try XCTUnwrap(result.skinTemp)] {
                XCTAssertEqual(state.nValid, count)
                XCTAssertEqual(state.nightsSinceUpdate, age)
            }
        }
    }
}
