import Foundation
import GooseBiohack
import GooseBiohackParity
import Testing

// R6-01b-5: the 1,000-trace Kotlin pack (`testdata/parity_cases/biohack/traces_1000.json`) recomputed by Swift. The same
// checker runs inside `NoopCoreCheck biohack` (`scripts/check swift-core`).

@Test func thousandKotlinTracesMatchSwift() throws {
    let text = try String(contentsOf: noopAndroidRoot.appendingPathComponent("testdata/parity_cases/biohack/traces_1000.json"),
                          encoding: .utf8)
    let report = try BiohackTraceParity.check(fixtureText: text)
    print(report.summary)
    for line in report.boundaryWatch { print("boundaryWatch \(line)") }
    #expect(report.traces == 1000)
    #expect(report.discreteMismatches.isEmpty, "\(report.discreteMismatches.prefix(20))")
    #expect(report.continuousFailures.isEmpty, "\(report.continuousFailures.prefix(20))")
    #expect(report.maxAbs < 5e-7)
    #expect(report.passed)
}
