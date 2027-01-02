// `FalseDiscoveryRate.kt`: Benjamini–Hochberg / Benjamini–Yekutieli over one family of p-values. Ranks use Kotlin's
// stable `sortedBy` on `Double.compareTo` (R6 §1.6 H4: `-0.0 < 0.0`, NaN last, ties by input position).

package enum FalseDiscoveryRate {
    package struct Correction: Sendable, Hashable {
        package var adjusted: [Double]
        package var rejected: [Bool]

        package init(adjusted: [Double], rejected: [Bool]) {
            self.adjusted = adjusted
            self.rejected = rejected
        }
    }

    package static func benjaminiYekutieli(_ pValues: [Double], q: Double) -> Correction {
        if pValues.isEmpty { return Correction(adjusted: [], rejected: []) }
        var harmonic = 0.0
        for i in 1...pValues.count { harmonic += 1.0 / Double(i) }
        let ranked = pValues.map { (0.0...1.0).contains($0) ? $0 : Double.nan }
        return Correction(adjusted: adjusted(ranked).map { kotlinMin(1.0, harmonic * $0) }, rejected: rejected(ranked, q: q / harmonic))
    }

    /// Step-up procedure: per input p-value (same order), whether it is rejected at false-discovery rate `q`. Ties share the
    /// verdict of the tied group; non-finite p-values are never rejected but count towards m.
    package static func rejected(_ pValues: [Double], q: Double) -> [Bool] {
        let m = pValues.count
        if m == 0 { return [] }
        let order = rankOrder(pValues)
        var cutoff = -1
        for (pos, i) in order.enumerated() where pValues[i].isFinite && pValues[i] <= Double(pos + 1) / Double(m) * q {
            cutoff = pos
        }
        var out = [Bool](repeating: false, count: m)
        if cutoff < 0 { return out }
        let cutP = pValues[order[cutoff]]
        for i in pValues.indices where pValues[i].isFinite && pValues[i] <= cutP { out[i] = true }
        return out
    }

    /// BH-adjusted p-values (q-values), same order as the input, monotone and capped at 1.
    package static func adjusted(_ pValues: [Double]) -> [Double] {
        let m = pValues.count
        if m == 0 { return [] }
        let order = rankOrder(pValues)
        var out = [Double](repeating: 1.0, count: m)
        var running = 1.0
        for pos in stride(from: m - 1, through: 0, by: -1) {
            let i = order[pos]
            if !pValues[i].isFinite { continue }
            running = kotlinMin(running, pValues[i] * Double(m) / Double(pos + 1))
            out[i] = kotlinMin(1.0, running)
        }
        return out
    }

    /// `indices.sortedBy { pValues[it] }`.
    static func rankOrder(_ pValues: [Double]) -> [Int] {
        Array(pValues.indices).kotlinSortedBy { kotlinDoubleLess(pValues[$0], pValues[$1]) }
    }
}
