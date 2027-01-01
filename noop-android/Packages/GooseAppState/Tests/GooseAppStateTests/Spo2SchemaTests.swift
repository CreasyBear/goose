import Foundation
import XCTest
@testable import GooseAppState
import GooseBiohack
import enum StrandCore.CoreRead

/// The additive SpO₂ / vitals / provenance schema: new fields round-trip, and a payload or caller from before them
/// reads and writes exactly as it did.
final class Spo2SchemaTests: XCTestCase {
    private func json<T: Encodable>(_ value: T) throws -> String {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys, .withoutEscapingSlashes]
        return String(decoding: try encoder.encode(value), as: UTF8.self)
    }

    private func decode<T: Decodable>(_ type: T.Type, _ text: String) throws -> T {
        try JSONDecoder().decode(type, from: Data(text.utf8))
    }

    // MARK: GooseDayMetrics

    func testADayFromBeforeTheSchemaReadsAndWritesUnchanged() throws {
        let legacy = #"{"dayStrain":9.4,"hrvMs":58,"recoveryPct":64,"restingHrBpm":52,"sleepMinutes":431,"source":"PRIMARY_STRAP"}"#
        let metrics = try decode(GooseDayMetrics.self, legacy)
        XCTAssertEqual(metrics, GooseDayMetrics(recoveryPct: 64, dayStrain: 9.4, sleepMinutes: 431, hrvMs: 58, restingHrBpm: 52))
        XCTAssertNil(metrics.spo2Pct)
        XCTAssertNil(metrics.respRateBpm)
        XCTAssertNil(metrics.skinTempDevC)
        XCTAssertNil(metrics.provenance)
        // Golden-contract rule 2 (Gate 1 P0-6): the new fields are written as explicit `null`, not dropped, so a strict
        // reader can tell "this wearer has no SpO₂" from "the producer renamed the field". A payload from before the
        // schema still decodes to exactly the same value, which is the compatibility that matters.
        let rewritten = #"{"dayStrain":9.4,"hrvMs":58,"provenance":null,"recoveryPct":64,"respRateBpm":null,"restingHrBpm":52,"skinTempDevC":null,"sleepMinutes":431,"sleepNeedMinutes":null,"source":"PRIMARY_STRAP","spo2Pct":null}"#
        XCTAssertEqual(try json(metrics), rewritten, "every absent field is an explicit null, never a missing key")
        XCTAssertEqual(try decode(GooseDayMetrics.self, rewritten), metrics, "and it reads back as the same day")
        XCTAssertEqual(metrics.hrvMethod, .rmssd, "a day with no HRV provenance is strap RMSSD")
        XCTAssertEqual(metrics.hrvRmssdMs, 58)
        XCTAssertNil(GooseDayMetrics().hrvMethod)
    }

    func testVitalsAndProvenanceRoundTrip() throws {
        var metrics = GooseDayMetrics(hrvMs: 41, restingHrBpm: 55, source: .healthConnect, spo2Pct: 96.5, respRateBpm: 14.2,
                                      skinTempDevC: -0.3)
        let hrv = MetricProvenance(source: .appleHealth, deviceId: "watch-1", unit: .milliseconds, method: .sdnn,
                                   measuredAtEpochSec: 1_773_100_800)
        let spo2 = MetricProvenance(source: .primaryStrap, unit: .percent, measuredAtEpochSec: 1_773_104_400)
        metrics.setProvenance(hrv, of: .hrv)
        metrics.setProvenance(spo2, of: .spo2)
        let decoded = try decode(GooseDayMetrics.self, try json(metrics))
        XCTAssertEqual(decoded, metrics)
        XCTAssertEqual(decoded.provenance(of: .hrv), hrv)
        XCTAssertEqual(decoded.provenance(of: .spo2), spo2)
        XCTAssertNil(decoded.provenance(of: .restingHr))
        XCTAssertEqual(decoded.hrvMethod, .sdnn)
        XCTAssertNil(decoded.hrvRmssdMs, "an SDNN day offers no RMSSD")
        XCTAssertEqual(decoded.hrvMs, 41, "the SDNN value itself is kept")
        metrics.setProvenance(nil, of: .hrv)
        metrics.setProvenance(nil, of: .spo2)
        XCTAssertNil(metrics.provenance)
    }

    func testWireNames() {
        XCTAssertEqual(HrvMethod.allCases.map(\.rawValue), ["RMSSD", "SDNN"])
        XCTAssertEqual(GooseMetricSourceKind.allCases.map(\.rawValue),
                       ["PRIMARY_STRAP", "WHOOP_ARCHIVE", "APPLE_HEALTH", "HEALTH_CONNECT", "CSV_IMPORT"])
        XCTAssertEqual(GooseMetricKind.allCases.map(\.rawValue),
                       ["RECOVERY", "STRAIN", "SLEEP", "HRV", "RESTING_HR", "SPO2", "RESP_RATE", "SKIN_TEMP_DEV"])
        XCTAssertEqual(GooseMetricKind.allCases.map(\.unit),
                       [.percent, .score, .minutes, .milliseconds, .beatsPerMinute, .percent, .breathsPerMinute, .degreesCelsius])
    }

    func testAnSdnnArchiveDayGivesTheLedgerNoRmssd() {
        let strap = GooseArchiveDay(dayIso: "2026-03-10", wristValid: true, hrvMs: 62)
        XCTAssertEqual(strap.ledgerRecord.hrvRmssdMs, 62)
        XCTAssertEqual(GooseArchiveDay(dayIso: "2026-03-10", wristValid: true, hrvMs: 62, hrvMethod: .rmssd).ledgerRecord.hrvRmssdMs, 62)
        let apple = GooseArchiveDay(dayIso: "2026-03-10", wristValid: true, hrvMs: 41, restingHrBpm: 55, hrvMethod: .sdnn)
        XCTAssertNil(apple.ledgerRecord.hrvRmssdMs)
        XCTAssertEqual(apple.ledgerRecord.restingHrBpm, 55)
    }

    // MARK: Trends

    private func day(_ offset: Int64, spo2: Double? = nil, hrv: Double? = nil) -> TrendsInputs.Day {
        TrendsInputs.Day(dayIso: PkLocalDate(iso: "2026-03-10")!.plusDays(offset).description, hrvMs: hrv, spo2Pct: spo2)
    }

    func testTrendsWithoutSpo2KeepTheirBytesAndStillOfferFiveLanes() throws {
        let demo = GooseDemoScenario()
        let trends = try TrendsSnapshot.build(demo.trends)
        XCTAssertEqual(GooseTrendMetric.allCases, [.hrv, .restingHr, .sleep, .recovery, .strain], "the metric set callers switch over")
        XCTAssertEqual(trends.series.count, 10)
        XCTAssertNil(trends.spo2Lanes)
        XCTAssertNil(trends.spo2Summary)
        let text = try json(trends)
        XCTAssertTrue(text.contains(#""spo2Lanes":null"#), "an unmeasured lane is an explicit null, not a missing key")
        XCTAssertTrue(text.contains(#""spo2Summary":null"#))
        XCTAssertEqual(try decode(TrendsSnapshot.self, text), trends)
        // ...and a payload from before the lane existed still decodes to the same snapshot.
        var legacy = text.replacingOccurrences(of: #""spo2Lanes":null,"#, with: "")
        legacy = legacy.replacingOccurrences(of: #""spo2Summary":null,"#, with: "")
        XCTAssertFalse(legacy.contains("spo2"))
        XCTAssertEqual(try decode(TrendsSnapshot.self, legacy), trends)

        for days in TrendsSnapshot.windows {
            let lanes = trends.lanes(days: days)
            XCTAssertEqual(lanes.map(\.lane), [.recovery, .sleep, .hrv, .restingHr, .spo2])
            XCTAssertTrue(lanes.allSatisfy { $0.days == days && $0.values.count == days && $0.rolling7.count == days })
            XCTAssertEqual(Set(lanes.map(\.startDayIso)).count, 1, "one day axis for every lane")
            let hrv = try XCTUnwrap(trends.series.first { $0.metric == .hrv && $0.days == days })
            XCTAssertEqual(lanes[2].values, hrv.values)
            XCTAssertEqual(lanes[2].rolling7, hrv.rolling7)
            XCTAssertTrue(lanes[4].values.values.allSatisfy(\.isNaN), "an SpO₂ lane with no data is empty, not absent")
        }
        XCTAssertEqual(trends.laneSummaries.map(\.lane), GooseTrendLane.allCases)
        XCTAssertEqual(trends.laneSummaries[4], TrendsSnapshot.LaneSummary(lane: .spo2, last7Mean: nil, prior7Mean: nil, delta: nil,
                                                                             last7Count: 0))
        let recovery = try XCTUnwrap(trends.summaries.first { $0.metric == .recovery })
        XCTAssertEqual(trends.laneSummaries[0].last7Mean, recovery.last7Mean)
    }

    func testTheSpo2LaneFoldsLikeEveryOtherMetric() throws {
        var days = (0..<14).map { day(Int64($0) - 13, spo2: $0 < 7 ? 95 : 97, hrv: 60) }
        days[13].spo2Pct = nil
        let trends = try TrendsSnapshot.build(TrendsInputs(zone: .utc, endDayIso: "2026-03-10", days: days))
        XCTAssertEqual(trends.series.count, 10, "SpO₂ adds no GooseTrendMetric series")
        let lane = try XCTUnwrap(trends.lanes(days: 21).last)
        XCTAssertEqual(lane.lane, .spo2)
        XCTAssertEqual(lane.startDayIso, "2026-02-18")
        XCTAssertEqual(lane.values.values.prefix(7).filter(\.isNaN).count, 7)
        XCTAssertEqual(Array(lane.values.values[7..<20]), [Float](repeating: 95, count: 7) + [Float](repeating: 97, count: 6))
        XCTAssertTrue(lane.values.values[20].isNaN, "a missing day is NaN")
        XCTAssertEqual(lane.rolling7.values[20], 97)
        XCTAssertEqual(lane.rolling7.values[14], (95 * 6 + 97) / 7)
        XCTAssertEqual(trends.spo2Summary, TrendsSnapshot.LaneSummary(lane: .spo2, last7Mean: 97, prior7Mean: 95, delta: 2, last7Count: 6,
                                                                              prior7Count: 7))
        XCTAssertEqual(trends.laneSummaries[4], trends.spo2Summary)
        XCTAssertEqual(trends.lanes(days: 90)[4].values.count, 90)
        XCTAssertEqual(trends.lanes(days: 90)[4].startDayIso, trends.lanes(days: 90)[0].startDayIso)
        let text = try json(trends)
        XCTAssertTrue(text.contains("\"spo2Lanes\""))
        XCTAssertEqual(try decode(TrendsSnapshot.self, text), trends)
        XCTAssertEqual(try decode(TrendsInputs.self, try json(TrendsInputs(zone: .utc, endDayIso: "2026-03-10", days: days))).days, days)
    }

    /// Midday, with a night still arriving: the chart has the values so far, and no average, count or comparison does
    /// (TRENDS-009, SHARED-043).
    func testAnUnfinishedDayIsDrawnAndInNoAverage() throws {
        var days = (0..<14).map { offset -> TrendsInputs.Day in
            var day = day(Int64(offset) - 13, spo2: 96, hrv: offset < 13 ? 60 : 20)
            day.dayStrain = offset < 13 ? 12 : 3
            day.recoveryPct = 70
            day.recoverySource = .strap
            return day
        }
        for i in days.indices { days[i].mark(CoreRead.OpenDays(strainDay: "2026-03-10", nightDay: "2026-03-10")) }
        XCTAssertNil(days[13].recoveryPct, "a night that is still arriving has no Recovery")
        XCTAssertEqual(days[12].recoverySource, .strap)
        XCTAssertEqual(days.map { $0.isOpen(.strain) }, (0..<14).map { $0 == 13 })
        let input = TrendsInputs(zone: .utc, endDayIso: "2026-03-10", days: days)
        let trends = try TrendsSnapshot.build(input)
        for (metric, soFar, mean) in [(.strain, 3, 12), (.hrv, 20, 60)] as [(GooseTrendMetric, Float, Double)] {
            let series = try XCTUnwrap(trends.series.first { $0.metric == metric && $0.days == 21 })
            XCTAssertEqual(series.values.values.last, soFar)
            XCTAssertEqual(series.rolling7.values.last, Float(mean))
            let summary = try XCTUnwrap(trends.summaries.first { $0.metric == metric })
            XCTAssertEqual(summary.last7Mean, mean)
            XCTAssertEqual(summary.last7Count, 6)
        }
        XCTAssertEqual(trends.spo2Summary?.last7Count, 6)
        XCTAssertEqual(try decode(TrendsInputs.self, try json(input)).days, days)
        // A day written before it could be open is one that is over.
        let old = try decode(TrendsInputs.Day.self, #"{"dayIso": "2026-03-10", "dayStrain": 3}"#)
        XCTAssertFalse(old.strainIsOpen || old.nightIsOpen)
    }

    /// Negative control: a reading that cannot be an oxygen saturation never reaches the lane.
    func testImpossibleSpo2ReadingsAreMissingDays() throws {
        let bad: [Double] = [0, -4, 100.5, 140, .nan, .infinity]
        let days = bad.enumerated().map { day(-Int64($0.offset), spo2: $0.element) }
        let rejected = try TrendsSnapshot.build(TrendsInputs(zone: .utc, endDayIso: "2026-03-10", days: days))
        XCTAssertNil(rejected.spo2Lanes)
        XCTAssertTrue(rejected.lanes(days: 21)[4].values.values.allSatisfy(\.isNaN))
        let edge = try TrendsSnapshot.build(TrendsInputs(zone: .utc, endDayIso: "2026-03-10", days: days + [day(-6, spo2: 100)]))
        XCTAssertEqual(edge.lanes(days: 21)[4].values.values.filter { !$0.isNaN }, [100])
        XCTAssertEqual(edge.spo2Summary?.last7Count, 1)
    }

    func testLaneMapping() {
        XCTAssertEqual(GooseTrendLane.allCases.map(\.rawValue), ["RECOVERY", "SLEEP", "HRV", "RESTING_HR", "SPO2"])
        XCTAssertEqual(GooseTrendLane.allCases.map(\.metric), [.recovery, .sleep, .hrv, .restingHr, nil])
        XCTAssertEqual(GooseTrendLane.allCases.filter(\.isMonochrome), [.hrv, .restingHr, .spo2])
    }
}
