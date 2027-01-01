@testable import GooseBiohack
import Testing

// The PK engine is pure value code: inputs and results are `Sendable`, so evaluation runs off any actor and its results
// cross isolation boundaries unchanged.

@Test func engineEvaluatesInDetachedTasksAndMatchesTheCallerResult() async throws {
    let base: Int64 = 1_760_000_000
    let doses = [try dose("c1", "caffeine", 150, .mg, base, fedState: .fasted), try dose("c2", "caffeine", 120, .mg, base + 6 * 3600)]
    let ethanol = [try dose("e1", "ethanol", 28, .g, base)]
    let local = try PkEngine.evaluateCurve(compound: PkCompoundCatalog.caffeine, doses: doses, startEpochSec: base, endEpochSec: base + 86_400)

    let results = try await withThrowingTaskGroup(of: PkCurveResult.self) { group in
        for _ in 0..<8 {
            group.addTask {
                try await Task.detached {
                    try PkEngine.evaluateCurve(compound: PkCompoundCatalog.caffeine, doses: doses, startEpochSec: base, endEpochSec: base + 86_400)
                }.value
            }
        }
        group.addTask {
            try PkEngine.evaluateCurve(compound: PkCompoundCatalog.ethanol, doses: ethanol, startEpochSec: base, endEpochSec: base + 86_400)
        }
        var out: [PkCurveResult] = []
        for try await r in group { out.append(r) }
        return out
    }
    #expect(results.count == 9)
    #expect(results.filter { $0 == local }.count == 8)
    #expect(results.contains { $0.ethanol != nil })

    let advice = try await Task.detached { try PkEngine.adviseTrialProtocol("semaglutide_sc") }.value
    #expect(advice.recommendedWashoutDays == 37)
    let zone = PkZone.transitions(initialOffsetSec: 0, [.init(epochSec: 100, offsetSec: 3_600)])
    let start = await Task.detached { PkLocalDate(year: 1970, month: 1, day: 2)!.atStartOfDay(zone) }.value
    #expect(start == 86_400 - 3_600)
}
