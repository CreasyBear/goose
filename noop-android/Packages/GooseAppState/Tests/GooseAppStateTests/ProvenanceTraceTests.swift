import Foundation
import XCTest
import GooseAppState

final class ProvenanceTraceTests: XCTestCase {
    private let source = TypeBProvenance(originKind: "strap", sourceId: "synthetic",
                                         metrologyEpochId: "epoch-1", firmwareVersion: "1.2.3",
                                         algorithmVersion: "malik-v1", sensorLockFraction: 0.98,
                                         quarantinedBeatCount: 2, acceptedBeatCount: 98)

    func testSmallSampleUsesUnbiasedVarianceAndTwoSidedStudentT() throws {
        let stats = try XCTUnwrap(build([58, 60, 62], minimum: 3).typeA)
        XCTAssertEqual(stats.sampleCount, 3)
        XCTAssertEqual(stats.mean, 60)
        XCTAssertEqual(stats.sampleStdDev, 2)
        XCTAssertEqual(stats.degreesOfFreedom, 2)
        XCTAssertEqual(try XCTUnwrap(stats.standardError), 1.1547005384, accuracy: 1e-9)
        XCTAssertEqual(try XCTUnwrap(stats.ci95HalfWidth), 4.9682754235, accuracy: 1e-9)
    }

    func testCriticalValuesAtBothEndsOfSmallSampleRange() throws {
        for (count, expected) in [(2, 12.7062047364), (31, 2.0422724563), (32, 1.96)] {
            let samples = (0..<count).map(Double.init)
            let stats = try XCTUnwrap(build(samples, minimum: 2).typeA)
            let ratio = try XCTUnwrap(stats.ci95HalfWidth) / XCTUnwrap(stats.standardError)
            XCTAssertEqual(ratio, expected, accuracy: 1e-8, "n=\(count)")
        }
    }

    func testBelowEvidenceMinimumSuppressesUncertaintyEvenWithMeasurableSpread() throws {
        let empty = build([], minimum: 3)
        XCTAssertEqual(empty.reliability, .insufficientEvidence(minRequired: 3, observed: 0))
        XCTAssertNil(empty.typeA)

        let one = build([42], minimum: 1)
        XCTAssertEqual(one.reliability, .insufficientEvidence(minRequired: 2, observed: 1))
        let singleton = try XCTUnwrap(one.typeA)
        XCTAssertEqual(singleton.mean, 42)
        XCTAssertEqual(singleton.degreesOfFreedom, 0)
        XCTAssertNil(singleton.sampleStdDev)
        XCTAssertNil(singleton.standardError)
        XCTAssertNil(singleton.ci95HalfWidth)

        let two = build([40, .nan, 44, .infinity], minimum: 3)
        XCTAssertEqual(two.reliability, .insufficientEvidence(minRequired: 3, observed: 2))
        let descriptive = try XCTUnwrap(two.typeA)
        XCTAssertEqual(descriptive.sampleCount, 2)
        XCTAssertEqual(descriptive.mean, 42)
        XCTAssertEqual(try XCTUnwrap(descriptive.sampleStdDev), 8.0.squareRoot(), accuracy: 1e-9)
        XCTAssertNil(descriptive.standardError)
        XCTAssertNil(descriptive.ci95HalfWidth)
    }

    func testAtMinimumRetainsReliabilityAndRoundTripsSourceContext() throws {
        let day = "2026-02-01"
        let ref = NightRef(ownerId: "synthetic-owner", startTs: 100, endTs: 300, originKind: "strap",
                           logicalDay: day, groupStartTs: 80, groupEndTs: 350)
        let trace = ProvenanceTraceBuilder.build(metricKey: "hrvMs", logicalDay: day, nightRef: ref,
                                                 reliability: .lowLock, samples: [58, 62], minRequired: 2,
                                                 typeB: source, changepointDays: ["2026-01-28"],
                                                 notes: ["Clock reconciliation applied"])
        XCTAssertEqual(trace.reliability, .lowLock)
        XCTAssertEqual(trace.nightRef, ref)
        XCTAssertEqual(trace.typeB, source)
        XCTAssertEqual(try XCTUnwrap(trace.typeA?.standardError), 2, accuracy: 1e-9)
        for value in [trace, build([42], minimum: 5)] {
            let bytes = try JSONEncoder().encode(value)
            XCTAssertEqual(try JSONDecoder().decode(ProvenanceTrace.self, from: bytes), value)
        }
    }

    private func build(_ samples: [Double], minimum: Int) -> ProvenanceTrace {
        ProvenanceTraceBuilder.build(metricKey: "hrvMs", logicalDay: "2026-02-01", reliability: .calibrated,
                                     samples: samples, minRequired: minimum, typeB: source)
    }
}
