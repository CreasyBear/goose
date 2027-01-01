import Foundation
import GooseAppState
import XCTest

final class ObservatoryQueryTests: XCTestCase {
    func testExclusionsPrecedeAssignmentAndWelchComparisonIsOrderIndependent() throws {
        let rows = [row(1, 10, exposed: true), row(2, 14, exposed: true), row(3, 18, exposed: true),
                    row(4, 1), row(5, 3), row(6, 5), row(7, 7),
                    row(8, 999, exposed: true, tags: ["Alcohol"], epoch: "excluded"),
                    row(9, nil, tags: [" travel "], epoch: "excluded", reliable: false),
                    row(10, -999, epoch: "excluded", reliable: false)]
        let request = ObservatoryQueryRequest(metric: .hrvMs, exposure: " MAGNESIUM ", windowDays: 10,
                                              excludeConfounders: ["alcohol", "Travel"], minSampleSizePerArm: 3)
        let result = ObservatoryQuery.evaluate(request, rows: rows)
        XCTAssertEqual(result, ObservatoryQuery.evaluate(request, rows: rows.reversed()))
        XCTAssertEqual(result.status, .ok)
        XCTAssertEqual(result.excludedConfoundedDays, ["2026-01-08", "2026-01-09"])
        XCTAssertEqual(result.excludedUnreliableDays, ["2026-01-09", "2026-01-10"])
        XCTAssertEqual(result.metrologyEpochsObserved, ["a"])
        XCTAssertEqual(result.exposedArm.days, ["2026-01-01", "2026-01-02", "2026-01-03"])
        XCTAssertEqual(result.controlArm.days, ["2026-01-04", "2026-01-05", "2026-01-06", "2026-01-07"])
        XCTAssertEqual(try XCTUnwrap(result.exposedArm.mean), 14, accuracy: 1e-12)
        XCTAssertEqual(result.exposedArm.median, 14)
        XCTAssertEqual(try XCTUnwrap(result.exposedArm.sampleStdDev), 4, accuracy: 1e-12)
        XCTAssertEqual(try XCTUnwrap(result.exposedArm.standardError), 4 / sqrt(3), accuracy: 1e-12)
        XCTAssertEqual(try XCTUnwrap(result.exposedArm.ci95Low), 14 - 4.3027 * 4 / sqrt(3), accuracy: 1e-10)
        XCTAssertEqual(try XCTUnwrap(result.controlArm.mean), 4, accuracy: 1e-12)
        XCTAssertEqual(result.controlArm.median, 4)
        XCTAssertEqual(try XCTUnwrap(result.controlArm.sampleStdDev), sqrt(20 / 3), accuracy: 1e-12)
        XCTAssertEqual(try XCTUnwrap(result.deltaMean), 10, accuracy: 1e-12)
        XCTAssertEqual(try XCTUnwrap(result.deltaStandardError), sqrt(7), accuracy: 1e-12)
        XCTAssertEqual(try XCTUnwrap(result.deltaCi95Low), 10 - 3.1825 * sqrt(7), accuracy: 1e-10)
        XCTAssertEqual(try XCTUnwrap(result.deltaCi95High), 10 + 3.1825 * sqrt(7), accuracy: 1e-10)
    }

    func testEitherSmallArmSuppressesEveryDeltaField() {
        for exposedIsSmall in [true, false] {
            let rows = [row(1, 1, exposed: exposedIsSmall)] + (2...6).map { row($0, 100, exposed: !exposedIsSmall) }
            let result = ObservatoryQuery.evaluate(request(), rows: rows)
            XCTAssertEqual(result.exposedArm.n, exposedIsSmall ? 1 : 5)
            XCTAssertEqual(result.controlArm.n, exposedIsSmall ? 5 : 1)
            if case .insufficientEvidence(let reason) = result.status {
                XCTAssertTrue(reason.contains("requires 5"))
            } else { XCTFail("A single observation cannot support an effect") }
            XCTAssertNil((exposedIsSmall ? result.exposedArm : result.controlArm).sampleStdDev)
            XCTAssertNil(result.deltaMean)
            XCTAssertNil(result.deltaStandardError)
            XCTAssertNil(result.deltaCi95Low)
            XCTAssertNil(result.deltaCi95High)
        }
    }

    func testSplitEpochsWarnByNameAndStrictQueryRefuses() {
        let rows = [row(1, 4, exposed: true, epoch: "new"), row(2, 4, exposed: true, epoch: "new"),
                    row(3, 1, epoch: "legacy"), row(4, 1, epoch: "legacy")]
        let mixed = ObservatoryQuery.evaluate(request(minimum: 2), rows: rows)
        XCTAssertEqual(mixed.status, .ok)
        XCTAssertEqual(mixed.metrologyEpochsObserved, ["legacy", "new"])
        XCTAssertEqual(mixed.warnings, ["metrologyEpochSplit: legacy, new"])
        XCTAssertEqual(mixed.deltaMean, 3)
        XCTAssertEqual(mixed.deltaStandardError, 0)
        XCTAssertEqual(mixed.deltaCi95Low, 3)
        XCTAssertEqual(mixed.deltaCi95High, 3)

        let strict = ObservatoryQuery.evaluate(request(minimum: 2, strict: true), rows: rows)
        XCTAssertEqual(strict.status, .insufficientEvidence(reason: "metrologyEpochSplit"))
        XCTAssertEqual(strict.warnings, mixed.warnings)
        XCTAssertNil(strict.deltaMean)
    }

    func testCalendarWindowIncludesLeapDayAndKeepsExcludedLatestDayAsAnchor() {
        func day(_ value: String, reliable: Bool = true) -> ObservatoryDayRow {
            ObservatoryDayRow(day: value, metricValues: [.hrvMs: 50], exposures: [], isReliable: reliable)
        }
        let rows = [day("2024-02-28"), day("2024-02-29"), day("2024-03-01"), day("2024-03-02", reliable: false),
                    day("2025-02-29")]
        let result = ObservatoryQuery.evaluate(request(window: 3), rows: rows)
        XCTAssertEqual(result.controlArm.days, ["2024-02-29", "2024-03-01"])
        XCTAssertEqual(result.excludedUnreliableDays, ["2024-03-02"])
        XCTAssertEqual(result.warnings, ["invalidDay: ignored 1 row(s)"])
        XCTAssertEqual(result.exposedArm.days, [])
        XCTAssertNil(result.exposedArm.mean)
    }

    func testMissingAndNonFiniteMetricsNeverBecomeControlsAndDuplicateDaysNeverBoostN() {
        let rows = [row(1, 1, exposed: true), row(1, 3, exposed: true),
                    row(2, 55, exposed: true), row(3, 2), row(4, 3), row(5, nil), row(6, .nan), row(7, .infinity)]
        let result = ObservatoryQuery.evaluate(request(minimum: 2), rows: rows)
        XCTAssertEqual(result.status, .insufficientEvidence(reason: "duplicateDay"))
        XCTAssertEqual(result.exposedArm.days, ["2026-01-02"])
        XCTAssertEqual(result.controlArm.days, ["2026-01-03", "2026-01-04"])
        XCTAssertEqual(result.warnings, ["nonFiniteMetric: 2026-01-06, 2026-01-07", "duplicateDay: 2026-01-01"])
        XCTAssertNil(result.deltaMean)
    }

    func testDecodedRequestCannotBypassClampsAndResultUsesAnalystWireStatus() throws {
        let decoder = JSONDecoder()
        let encoder = JSONEncoder()
        let wire = #"{"metric":"hrvMs","exposure":" Magnesium ","windowDays":-90,"minSampleSizePerArm":-1}"#
        let clamped = try decoder.decode(ObservatoryQueryRequest.self, from: Data(wire.utf8))
        let result = ObservatoryQuery.evaluate(clamped, rows: [row(1, 20, exposed: true), row(2, 10)])
        XCTAssertEqual(clamped.exposure, "magnesium")
        XCTAssertEqual(result.controlArm.days, ["2026-01-02"])
        XCTAssertEqual(result.status, .insufficientEvidence(reason: "minimumSampleSizePerArm: requires 2, found 0 exposed and 1 control"))
        let encoded = try encoder.encode(result)
        let json = try XCTUnwrap(JSONSerialization.jsonObject(with: encoded) as? [String: Any])
        XCTAssertEqual(json["status"] as? String, "insufficientEvidence")
        XCTAssertNil(json["deltaMean"])
        XCTAssertEqual(try decoder.decode(ObservatoryQueryResult.self, from: encoded), result)

        let rows = [row(1, 10, exposed: true), row(2, 10, exposed: true), row(3, 5), row(4, 5)]
        let success = ObservatoryQuery.evaluate(request(minimum: 2), rows: rows)
        let successJSON = try XCTUnwrap(JSONSerialization.jsonObject(with: encoder.encode(success)) as? [String: Any])
        XCTAssertEqual(successJSON["status"] as? String, "ok")
        XCTAssertEqual(successJSON["deltaMean"] as? Double, 5)
        let dayJSON = try XCTUnwrap(JSONSerialization.jsonObject(with: encoder.encode(rows[0])) as? [String: Any])
        XCTAssertEqual(dayJSON["metricValues"] as? [String: Double], ["hrvMs": 10])
    }

    func testComparisonOutsideNumericRangeDoesNotEncodeOrReportAnInfiniteEffect() throws {
        let max = Double.greatestFiniteMagnitude
        let rows = [row(1, max, exposed: true), row(2, max, exposed: true), row(3, -max), row(4, -max)]
        let result = ObservatoryQuery.evaluate(request(minimum: 2), rows: rows)
        XCTAssertEqual(result.status, .insufficientEvidence(reason: "comparisonOutsideNumericRange"))
        XCTAssertNil(result.deltaMean)
        _ = try JSONEncoder().encode(result)
    }

    private func request(window: Int = .max, minimum: Int = 5, strict: Bool = false) -> ObservatoryQueryRequest {
        ObservatoryQueryRequest(metric: .hrvMs, exposure: "magnesium", windowDays: window,
                                minSampleSizePerArm: minimum, requireSingleMetrologyEpoch: strict)
    }

    private func row(_ day: Int, _ value: Double?, exposed: Bool = false, tags: Set<String> = [],
                     epoch: String = "a", reliable: Bool = true) -> ObservatoryDayRow {
        ObservatoryDayRow(day: String(format: "2026-01-%02d", day), metricValues: value.map { [.hrvMs: $0] } ?? [:],
                          exposures: exposed ? ["magnesium"] : [], confounders: tags,
                          metrologyEpochId: epoch, isReliable: reliable)
    }
}
