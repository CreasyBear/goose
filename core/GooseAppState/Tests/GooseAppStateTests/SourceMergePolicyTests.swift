import Foundation
import XCTest
@testable import GooseAppState
import GooseBiohack

/// The Swift half of the merge contract; `GooseSourceMergeTest.kt` asserts the same rules and the same fixture digest.
final class SourceMergePolicyTests: XCTestCase {
    private let day = "2026-03-10"

    private func sample(_ metric: GooseMetricKind, _ value: Double, _ source: GooseMetricSourceKind, day: String? = nil,
                        method: HrvMethod? = nil, at: Int64 = 1_773_100_800, device: String? = nil,
                        unit: GooseMetricUnit? = nil) -> MetricSample {
        MetricSample(dayIso: day ?? self.day, metric: metric, value: value,
                     provenance: MetricProvenance(source: source, deviceId: device, unit: unit ?? metric.unit,
                                                  method: method ?? (metric == .hrv ? .rmssd : nil), measuredAtEpochSec: at))
    }

    /// The single value a merge of one slot keeps.
    private func winner(_ samples: [MetricSample]) throws -> MergedMetric {
        let merged = SourceMergePolicy.merge(samples).merged
        XCTAssertEqual(merged.count, 1)
        return try XCTUnwrap(merged.first)
    }

    // MARK: Precedence

    func testSourcePrecedencePerMetric() throws {
        let order: [GooseMetricSourceKind] = [.primaryStrap, .whoopArchive, .appleHealth, .csvImport]
        for metric in GooseMetricKind.allCases {
            var present = order
            while !present.isEmpty {
                let samples = present.enumerated().map { sample(metric, Double(10 + $0.offset), $0.element) }
                let kept = try winner(samples.reversed())
                XCTAssertEqual(kept.provenance.source, present[0], "\(metric)")
                XCTAssertEqual(kept.value, 10, "\(metric)")
                XCTAssertEqual(kept.candidateCount, present.count)
                present.removeFirst()
            }
        }
        XCTAssertEqual(GooseMetricSourceKind.allCases.map(\.precedenceTier), [0, 1, 2, 2, 3])
        XCTAssertEqual(GooseMetricSourceKind.allCases.map(\.displayKind),
                       [.primaryStrap, .importedHistory, .healthConnect, .healthConnect, .importedHistory])
    }

    func testPrecedenceIsPerDayAndPerMetric() {
        let result = SourceMergePolicy.merge([
            sample(.restingHr, 52, .primaryStrap), sample(.restingHr, 55, .appleHealth),
            sample(.spo2, 96, .appleHealth),
            sample(.restingHr, 57, .appleHealth, day: "2026-03-11"), sample(.sleep, 431, .csvImport, day: "2026-03-11"),
        ])
        XCTAssertEqual(result.headline(dayIso: day, metric: .restingHr)?.provenance.source, .primaryStrap)
        XCTAssertEqual(result.headline(dayIso: day, metric: .spo2)?.provenance.source, .appleHealth)
        XCTAssertEqual(result.headline(dayIso: "2026-03-11", metric: .restingHr)?.value, 57)
        XCTAssertEqual(result.headline(dayIso: "2026-03-11", metric: .sleep)?.provenance.source, .csvImport)
        XCTAssertNil(result.headline(dayIso: "2026-03-11", metric: .spo2))
        XCTAssertNil(result.headline(dayIso: "2026-03-12", metric: .restingHr))
        XCTAssertEqual(result.merged.map(\.dayIso), [day, day, "2026-03-11", "2026-03-11"])
        XCTAssertEqual(result.merged.map(\.metric), [.restingHr, .spo2, .sleep, .restingHr])
    }

    func testTheSameTierTakesTheLaterMeasurementThenAFixedOrder() throws {
        let earlier = sample(.spo2, 95, .appleHealth, at: 100), later = sample(.spo2, 97, .healthConnect, at: 200)
        XCTAssertEqual(try winner([earlier, later]).value, 97)
        XCTAssertEqual(try winner([later, earlier]).value, 97)
        let apple = sample(.spo2, 95, .appleHealth, at: 100), connect = sample(.spo2, 97, .healthConnect, at: 100)
        XCTAssertEqual(try winner([connect, apple]).provenance.source, .appleHealth)
        let a = sample(.spo2, 95, .appleHealth, at: 100, device: "watch-a"), b = sample(.spo2, 97, .appleHealth, at: 100, device: "watch-b")
        let none = sample(.spo2, 93, .appleHealth, at: 100)
        XCTAssertEqual(try winner([b, a]).provenance.deviceId, "watch-a")
        XCTAssertNil(try winner([b, none, a]).provenance.deviceId)
        let low = sample(.spo2, 94, .appleHealth, at: 100, device: "watch-a")
        XCTAssertEqual(try winner([a, low, b, a]).value, 94)
        XCTAssertEqual(try winner([low, a, b]).value, 94)
    }

    // MARK: RMSSD and SDNN stay apart

    /// Negative control: Apple Health SDNN beside strap RMSSD neither replaces it nor reaches the RMSSD baseline.
    func testAppleSdnnNeverOverwritesStrapRmssd() throws {
        let strap = sample(.hrv, 62, .primaryStrap, at: 1_000, device: "strap-1")
        let apple = sample(.hrv, 41, .appleHealth, method: .sdnn, at: 9_000, device: "watch-1")
        for samples in [[strap, apple], [apple, strap], [apple, strap, apple, apple]] {
            let result = SourceMergePolicy.merge(samples)
            XCTAssertEqual(result.merged.count, 2)
            let headline = try XCTUnwrap(result.headline(dayIso: day, metric: .hrv))
            XCTAssertEqual(headline.value, 62)
            XCTAssertEqual(headline.provenance, strap.provenance)
            XCTAssertEqual(headline.provenance.method, .rmssd)
            XCTAssertEqual(result.baselinePool(.hrv), [headline], "the RMSSD pool holds the strap value alone")
            XCTAssertEqual(result.isolated.count, 1)
            let isolated = try XCTUnwrap(result.isolated.first)
            XCTAssertEqual(isolated.value, 41)
            XCTAssertEqual(isolated.provenance, apple.provenance, "the SDNN value keeps its own provenance")
            XCTAssertFalse(isolated.isHeadline)
            XCTAssertFalse(isolated.isBaselineEligible)
            XCTAssertTrue(result.rejected.isEmpty)
        }
        XCTAssertFalse(SourceMergePolicy.compete(strap, apple))
        XCTAssertTrue(SourceMergePolicy.compete(strap, sample(.hrv, 60, .whoopArchive)))
    }

    func testSdnnNeverDisplacesAnyRmssdWhateverTheSource() {
        let csv = sample(.hrv, 58, .csvImport)
        let apple = sample(.hrv, 44, .appleHealth, method: .sdnn, at: 2_000_000_000)
        let result = SourceMergePolicy.merge([apple, csv])
        XCTAssertEqual(result.headline(dayIso: day, metric: .hrv)?.value, 58)
        XCTAssertEqual(result.baselinePool(.hrv).map(\.value), [58])
    }

    func testAnSdnnOnlyDayHasNoHrvAndKeepsTheSdnnUnderItsOwnName() throws {
        let result = SourceMergePolicy.merge([sample(.hrv, 44, .appleHealth, method: .sdnn), sample(.hrv, 47, .csvImport, method: .sdnn)])
        XCTAssertNil(result.headline(dayIso: day, metric: .hrv))
        XCTAssertTrue(result.baselinePool(.hrv).isEmpty)
        XCTAssertEqual(result.isolated.count, 1)
        let sdnn = try XCTUnwrap(result.isolated.first)
        XCTAssertEqual(sdnn.value, 44)
        XCTAssertEqual(sdnn.provenance.method, .sdnn)
        XCTAssertEqual(sdnn.candidateCount, 2)
    }

    /// Negative control: pooling every HRV value, as a method-blind merge would, changes the baseline mean.
    func testAMethodBlindPoolWouldShiftTheBaseline() {
        var samples: [MetricSample] = []
        for index in 0..<14 {
            let iso = PkLocalDate(iso: day)!.plusDays(Int64(index)).description
            samples.append(sample(.hrv, 60 + Double(index % 3), .primaryStrap, day: iso))
            samples.append(sample(.hrv, 38 + Double(index % 5), .appleHealth, day: iso, method: .sdnn))
        }
        let result = SourceMergePolicy.merge(samples)
        let pool = result.baselinePool(.hrv).map(\.value)
        XCTAssertEqual(pool.count, 14)
        XCTAssertTrue(result.baselinePool(.hrv).allSatisfy { $0.provenance.method == .rmssd && $0.provenance.source == .primaryStrap })
        let blind = result.merged.filter { $0.metric == .hrv }.map(\.value)
        XCTAssertEqual(blind.count, 28)
        XCTAssertGreaterThan(pool.reduce(0, +) / 14 - blind.reduce(0, +) / 28, 9)
    }

    // MARK: No double counting, no order dependence

    func testSeveralSourcesOnOneDayCountOnce() {
        var samples: [MetricSample] = []
        for index in 0..<30 {
            let iso = PkLocalDate(iso: day)!.plusDays(Int64(index)).description
            for (offset, source) in GooseMetricSourceKind.allCases.enumerated() {
                samples.append(sample(.sleep, 420 + Double(offset), source, day: iso))
                samples.append(sample(.strain, 9 + Double(offset), source, day: iso))
            }
        }
        let result = SourceMergePolicy.merge(samples)
        let sleep = result.merged.filter { $0.metric == .sleep }
        XCTAssertEqual(sleep.count, 30)
        XCTAssertEqual(sleep.map(\.value).reduce(0, +), 30 * 420, "five feeds, one night of sleep per day")
        XCTAssertTrue(result.merged.allSatisfy { $0.candidateCount == 5 && $0.provenance.source == .primaryStrap })
        XCTAssertEqual(result.merged.count, 60)
    }

    func testShuffledAndReversedInputsMergeToTheSameBytes() {
        let samples = MergeFixture.mixed(days: 60)
        let expected = SourceMergePolicy.merge(samples)
        let bytes = MergeFixture.canonical(expected)
        XCTAssertFalse(expected.rejected.isEmpty)
        XCTAssertFalse(expected.isolated.isEmpty)
        XCTAssertTrue(expected.merged.contains { $0.candidateCount > 1 })
        XCTAssertEqual(MergeFixture.canonical(SourceMergePolicy.merge(samples.reversed())), bytes)
        var rng = MergeLcg(seed: 7)
        for round in 0..<40 {
            var shuffled = samples
            for index in stride(from: shuffled.count - 1, to: 0, by: -1) { shuffled.swapAt(index, rng.next(index + 1)) }
            let result = SourceMergePolicy.merge(shuffled)
            XCTAssertEqual(result.merged, expected.merged, "round \(round)")
            XCTAssertEqual(MergeFixture.canonical(result), bytes, "round \(round)")
        }
    }

    /// Negative control: on the same fixture a last-write-wins merge does depend on order, so the test above can fail.
    func testALastWriteWinsMergeIsOrderDependentOnTheSameFixture() {
        func lastWrite(_ samples: [MetricSample]) -> [String: Double] {
            var out: [String: Double] = [:]
            for s in samples where s.value.isFinite { out["\(s.dayIso)|\(s.metric.rawValue)"] = s.value }
            return out
        }
        let samples = MergeFixture.mixed(days: 60)
        XCTAssertNotEqual(lastWrite(samples), lastWrite(samples.reversed()))
    }

    func testFixtureDigestMatchesAndroid() {
        let result = SourceMergePolicy.merge(MergeFixture.mixed(days: 60))
        var digest = MergeFnv1a64()
        digest.add(MergeFixture.canonical(result))
        XCTAssertEqual(result.merged.count, MergeFixture.mergedCount)
        XCTAssertEqual(result.rejected.count, MergeFixture.rejectedCount)
        XCTAssertEqual(digest.hex, MergeFixture.digest)
    }

    // MARK: Refusals

    func testInvalidSamplesAreRefusedWithTheirProvenance() {
        let good = sample(.restingHr, 52, .csvImport)
        let bad: [(MetricSample, SourceMergeRejection)] = [
            (sample(.restingHr, 40, .primaryStrap, day: "2026-02-30"), .invalidDay),
            (sample(.restingHr, 40, .primaryStrap, day: "2026-3-10"), .invalidDay),
            (sample(.restingHr, 40, .primaryStrap, day: "10/03/2026"), .invalidDay),
            (sample(.restingHr, .nan, .primaryStrap), .nonFinite),
            (sample(.restingHr, .infinity, .primaryStrap), .nonFinite),
            (sample(.skinTempDev, 97.9, .primaryStrap, unit: .percent), .unitMismatch),
            (MetricSample(dayIso: day, metric: .hrv, value: 40,
                          provenance: MetricProvenance(source: .primaryStrap, unit: .milliseconds, measuredAtEpochSec: 0)), .methodMissing),
            (sample(.restingHr, 40, .primaryStrap, method: .sdnn), .methodNotApplicable),
        ]
        let result = SourceMergePolicy.merge(bad.map(\.0) + [good])
        XCTAssertEqual(result.merged.count, 1)
        XCTAssertEqual(result.merged.first?.provenance.source, .csvImport, "a refused strap sample never outranks a valid import")
        XCTAssertEqual(result.rejected.count, bad.count)
        for (sample, reason) in bad {
            XCTAssertTrue(result.rejected.contains { MergeFixture.sameBits($0.sample, sample) && $0.reason == reason }, "\(reason)")
        }
        let reversed = SourceMergePolicy.merge(([good] + bad.map(\.0)).reversed())
        XCTAssertEqual(MergeFixture.canonical(reversed), MergeFixture.canonical(result))
        XCTAssertEqual(SourceMergePolicy.merge([]).merged, [])
    }

    func testCalendarDays() {
        XCTAssertEqual(SourceMergePolicy.dayNumber("2024-02-29"), 20_240_229)
        XCTAssertNil(SourceMergePolicy.dayNumber("2026-02-29"))
        XCTAssertNil(SourceMergePolicy.dayNumber("1900-02-29"))
        XCTAssertEqual(SourceMergePolicy.dayNumber("2000-02-29"), 20_000_229)
        XCTAssertNil(SourceMergePolicy.dayNumber("2026-04-31"))
        XCTAssertNil(SourceMergePolicy.dayNumber("2026-13-01"))
        XCTAssertNil(SourceMergePolicy.dayNumber("2026-00-10"))
        XCTAssertNil(SourceMergePolicy.dayNumber("2026-03-1０"))
        XCTAssertNil(SourceMergePolicy.dayNumber(""))
    }

    func testResultRoundTripsThroughJson() throws {
        let result = SourceMergePolicy.merge(MergeFixture.mixed(days: 8).filter { $0.value.isFinite })
        let decoded = try JSONDecoder().decode(SourceMergeResult.self, from: JSONEncoder().encode(result))
        XCTAssertEqual(decoded, result)
    }
}

/// A 64-bit LCG (Knuth's MMIX constants) the Kotlin test reproduces with wrapping `Long` arithmetic.
struct MergeLcg {
    private var state: UInt64
    init(seed: UInt64) { state = seed }

    mutating func next(_ bound: Int) -> Int {
        state = state &* 6_364_136_223_846_793_005 &+ 1_442_695_040_888_963_407
        return Int(state >> 33) % bound
    }
}

/// FNV-1a over UTF-8.
struct MergeFnv1a64 {
    private var hash: UInt64 = 0xcbf2_9ce4_8422_2325
    mutating func add(_ text: String) { for byte in text.utf8 { hash = (hash ^ UInt64(byte)) &* 0x0000_0100_0000_01b3 } }
    var hex: String { String(hash, radix: 16) }
}

/// The multi-source fixtures `GooseSourceMergeTest.kt` builds draw for draw.
enum MergeFixture {
    static let mergedCount = 529
    static let rejectedCount = 12
    static let digest = "e4b372381175251"

    private static let start = PkLocalDate(iso: "2026-01-01")!
    private static let startEpochSec: Int64 = 1_767_225_600
    private static let devices: [String?] = [nil, "strap-a", "strap-b", "watch-é"]

    /// Gaps, duplicates, both HRV methods from the health stores and imports, and a few samples the merge must refuse.
    static func mixed(days: Int) -> [MetricSample] {
        var rng = MergeLcg(seed: 20_261_215)
        var out: [MetricSample] = []
        for index in 0..<days {
            let iso = start.plusDays(Int64(index)).description
            for (metricIndex, metric) in GooseMetricKind.allCases.enumerated() {
                for source in GooseMetricSourceKind.allCases {
                    if rng.next(4) == 0 { continue }
                    var method: HrvMethod?
                    if metric == .hrv {
                        method = source == .appleHealth || (source == .csvImport && rng.next(2) == 0) ? .sdnn : .rmssd
                    }
                    let value = Double(10 * (metricIndex + 1)) + Double(rng.next(1000)) / 8
                    let at = startEpochSec + Int64(index) * 86_400 + Int64(rng.next(86_400))
                    let provenance = MetricProvenance(source: source, deviceId: devices[rng.next(4)], unit: metric.unit, method: method,
                                                      measuredAtEpochSec: at)
                    out.append(MetricSample(dayIso: iso, metric: metric, value: value, provenance: provenance))
                    if rng.next(10) == 0 {
                        var again = provenance
                        again.measuredAtEpochSec = at + 60
                        out.append(MetricSample(dayIso: iso, metric: metric, value: value + 1, provenance: again))
                    }
                }
            }
            if index % 17 == 3 {
                let strap = MetricProvenance(source: .primaryStrap, unit: .milliseconds, measuredAtEpochSec: startEpochSec)
                out.append(MetricSample(dayIso: iso, metric: .hrv, value: 55, provenance: strap))
                out.append(MetricSample(dayIso: iso, metric: .spo2, value: .nan, provenance:
                    MetricProvenance(source: .primaryStrap, unit: .percent, measuredAtEpochSec: startEpochSec)))
                out.append(MetricSample(dayIso: iso, metric: .restingHr, value: 48, provenance: strap))
            }
        }
        return out
    }

    /// Every source reporting every metric every day: `days * 40` samples in `days * 9` slots.
    static func dense(days: Int) -> [MetricSample] {
        var out: [MetricSample] = []
        out.reserveCapacity(days * 40)
        for index in 0..<days {
            let iso = start.plusDays(Int64(index)).description
            for (metricIndex, metric) in GooseMetricKind.allCases.enumerated() {
                for (sourceIndex, source) in GooseMetricSourceKind.allCases.enumerated() {
                    let method: HrvMethod? = metric != .hrv ? nil : source.precedenceTier == 2 ? .sdnn : .rmssd
                    out.append(MetricSample(dayIso: iso, metric: metric, value: Double(10 * metricIndex + sourceIndex) + 0.5,
                                            provenance: MetricProvenance(source: source, deviceId: "device-\(sourceIndex)",
                                                                         unit: metric.unit, method: method,
                                                                         measuredAtEpochSec: startEpochSec + Int64(index) * 86_400)))
                }
            }
        }
        return out
    }

    /// Field-for-field equality with the value compared by bits, so a NaN sample equals itself.
    static func sameBits(_ a: MetricSample, _ b: MetricSample) -> Bool {
        a.dayIso == b.dayIso && a.metric == b.metric && a.provenance == b.provenance && a.value.bitPattern == b.value.bitPattern
    }

    private static func line(_ dayIso: String, _ metric: GooseMetricKind, _ value: Double, _ p: MetricProvenance) -> String {
        "\(dayIso)|\(metric.rawValue)|\(String(value.bitPattern, radix: 16))|\(p.source.rawValue)|\(p.deviceId ?? "-")|"
            + "\(p.unit.rawValue)|\(p.method?.rawValue ?? "-")|\(p.measuredAtEpochSec)"
    }

    /// One line per merged value, then one per refusal: the bytes two platforms must agree on.
    static func canonical(_ result: SourceMergeResult) -> String {
        var text = ""
        for m in result.merged {
            text += "M|" + line(m.dayIso, m.metric, m.value, m.provenance) + "|\(m.isHeadline ? 1 : 0)|\(m.candidateCount)\n"
        }
        for r in result.rejected {
            text += "R|" + r.reason.rawValue + "|" + line(r.sample.dayIso, r.sample.metric, r.sample.value, r.sample.provenance) + "\n"
        }
        return text
    }
}
