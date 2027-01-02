import Foundation
import GooseBiohackParity

/// `NoopCoreCheck biohack`: the R6-01b-5 1,000-trace Kotlin→Swift parity pack, through the same checker as
/// `GooseBiohackTests` (`BiohackTraceParity`). Run from the repository root by `scripts/check swift-core`; an optional second
/// argument names the pack file. Returns the process exit code.
func runBiohackParity(_ arguments: [String]) -> Int32 {
    let defaultPack = "noop-android/Tools/parity_cases/biohack/traces_1000.json"
    let fallback = URL(fileURLWithPath: #filePath).deletingLastPathComponent().appendingPathComponent("../../../../Tools/parity_cases/biohack/traces_1000.json").path
    let path = arguments.first ?? (FileManager.default.fileExists(atPath: defaultPack) ? defaultPack : fallback)
    do {
        let report = try BiohackTraceParity.check(fixtureText: try String(contentsOfFile: path, encoding: .utf8))
        print(report.summary)
        for line in report.boundaryWatch { print("boundaryWatch \(line)") }
        for line in (report.discreteMismatches + report.continuousFailures).prefix(40) { print("FAIL: \(line)") }
        return report.passed && report.maxAbs < 5e-7 ? 0 : 1
    } catch {
        print("FAIL: biohack parity pack \(path): \(error)")
        return 1
    }
}
