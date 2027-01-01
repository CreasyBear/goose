import Foundation
import WhoopProtocol

/// Which strap counts the steps of which part of a day, for a wearer who has more than one.
package enum PhysiologicalSteps {
    package struct OwnerSegment: Equatable, Sendable {
        package let owner: String; package let onset: Int; package let endExclusive: Int
        package init(owner: String, onset: Int, endExclusive: Int) {
            self.owner = owner; self.onset = onset; self.endExclusive = endExclusive
        }
    }
    package struct OwnerCoverage: Equatable, Sendable {
        package let owner: String; package let onset: Int; package let endExclusive: Int; package let priority: Int
        package init(owner: String, onset: Int, endExclusive: Int, priority: Int) {
            self.owner = owner; self.onset = onset; self.endExclusive = endExclusive; self.priority = priority
        }
    }

    /// `window` without a hole and without an overlap: each part belongs to the strap with the lowest number that counted in it, and a
    /// part in which none did to the one before.
    package static func ownerSegments(in window: Range<Int>, coverage: [OwnerCoverage], fallbackOwner: String) -> [OwnerSegment] {
        guard !window.isEmpty else { return [] }
        let clipped = coverage.compactMap { item -> OwnerCoverage? in
            let start = max(window.lowerBound, item.onset), end = min(window.upperBound, item.endExclusive)
            return end > start ? OwnerCoverage(owner: item.owner, onset: start,
                endExclusive: end, priority: item.priority) : nil
        }
        let seams = Set([window.lowerBound, window.upperBound] + clipped.flatMap { [$0.onset, $0.endExclusive] }).sorted()
        var result: [OwnerSegment] = [], lastOwner = fallbackOwner
        for index in 0..<(seams.count - 1) {
            let start = seams[index], end = seams[index + 1]
            let owner = clipped.filter { start >= $0.onset && start < $0.endExclusive }
                .sorted { $0.priority == $1.priority ? $0.owner < $1.owner : $0.priority < $1.priority }
                .first?.owner ?? lastOwner
            if let last = result.last, last.owner == owner, last.endExclusive == start {
                result[result.count - 1] = OwnerSegment(owner: owner, onset: last.onset, endExclusive: end)
            } else {
                result.append(OwnerSegment(owner: owner, onset: start, endExclusive: end))
            }
            lastOwner = owner
        }
        return result
    }
}
