import Foundation
import StrandCore

public enum CaptureTemplate: Codable, Hashable, Sendable {
    case dose(CaptureDose)
    case meal(CaptureMealItem)

    public var key: String {
        switch self {
        case .dose(let dose): "dose:" + dose.compoundId.lowercased()
        case .meal(let food): "meal:" + (food.foodId ?? food.name).lowercased().split(whereSeparator: \.isWhitespace).joined(separator: " ")
        }
    }
}

public struct CaptureEvent: Codable, Hashable, Sendable {
    public let item: CaptureTemplate
    public let at: CaptureInstant

    public init(item: CaptureTemplate, at: CaptureInstant) {
        self.item = item
        self.at = at
    }
}

/// A named stack or meal plate. Every member of a stack is logged at the tap instant.
public struct CaptureStack: Codable, Hashable, Sendable {
    public let id: String
    public let name: String
    public let items: [CaptureTemplate]

    public init(id: String, name: String, items: [CaptureTemplate]) {
        self.id = id
        self.name = name
        self.items = items
    }

    public func expanded(at: CaptureInstant) -> [CaptureEvent] { items.map { CaptureEvent(item: $0, at: at) } }
}

public enum CaptureRanker {
    public struct Recent: Codable, Equatable, Sendable {
        public let item: CaptureTemplate
        public let score: Double
    }

    public struct RankedStack: Codable, Equatable, Sendable {
        public let stack: CaptureStack
        public let score: Double
    }

    package static func hourAffinity(currentHour: Double, loggedHour: Double, windowHours: Double = 2) -> Double {
        guard (0..<24).contains(currentHour), (0..<24).contains(loggedHour), windowHours > 0 else { return 0 }
        let difference = abs(currentHour - loggedHour)
        let distance = min(difference, 24 - difference)
        // A compact two-hour peak, with an anytime floor for items not yet seen at this hour.
        return 0.05 + 0.95 * max(0, 1 - distance / windowHours)
    }

    public static func rank(history: [CaptureEvent], targetDay: LogicalDay, hourOfDay: Double,
                            stacks: [CaptureStack] = [], limit: Int) -> (recents: [Recent], stacks: [RankedStack]) {
        guard (0..<24).contains(hourOfDay), limit > 0 else { return ([], []) }
        var groups: [String: (event: CaptureEvent, score: Double, weight: Double)] = [:]
        for event in history {
            let day = event.at.logicalDay(rolloverHour: targetDay.rolloverHour).civilDate
            let age = day.days(to: targetDay.civilDate)
            let hour = Double(wallSecond(event.at)) / 3_600
            let rollover = Double(targetDay.rolloverHour)
            let position = hour < rollover ? hour + 24 : hour
            let targetPosition = hourOfDay < rollover ? hourOfDay + 24 : hourOfDay
            guard age > 0 || (age == 0 && position <= targetPosition) else { continue }
            let key = event.item.key
            // Sum of weights = frequency × mean(recency decay × circadian affinity), with a 14-day half-life.
            let weight = exp2(-Double(age) / 14) * hourAffinity(currentHour: hourOfDay, loggedHour: hour)
            if var group = groups[key] {
                group.score += weight
                if weight > group.weight || (weight == group.weight && event.at > group.event.at) {
                    group.event = event
                    group.weight = weight
                }
                groups[key] = group
            } else {
                groups[key] = (event, weight, weight)
            }
        }
        let recents = groups.sorted {
            $0.value.score == $1.value.score ? $0.key < $1.key : $0.value.score > $1.value.score
        }.prefix(limit).map { Recent(item: $0.value.event.item, score: $0.value.score) }
        var rankedStacks: [RankedStack] = []
        for stack in stacks where !stack.items.isEmpty {
            // A stack belongs at an hour where all of its members fit, not where only its most frequent one fits.
            let score = stack.items.reduce(Double.infinity) { min($0, groups[$1.key]?.score ?? 0) }
            rankedStacks.append(RankedStack(stack: stack, score: score))
        }
        rankedStacks.sort { $0.score == $1.score ? $0.stack.id < $1.stack.id : $0.score > $1.score }
        return (recents, Array(rankedStacks.prefix(limit)))
    }

    /// Missing source events in wall-time order. Compare within the logical day (04:00–03:59 by default),
    /// across adjacent half-hour buckets as well as inside a bucket. Retain the first of duplicate source rows.
    package static func copyYesterday(history: [CaptureEvent], targetDay: LogicalDay) -> [CaptureEvent] {
        guard let yesterday = targetDay.civilDate.addingDays(-1) else { return [] }
        let slot = 30 * 60
        var seen: [String: [Int: (min: Int, max: Int)]] = [:]
        func remember(_ key: String, _ second: Int) {
            let bucket = second / slot
            if let old = seen[key]?[bucket] {
                seen[key, default: [:]][bucket] = (min(second, old.min), max(second, old.max))
            } else {
                seen[key, default: [:]][bucket] = (second, second)
            }
        }
        var source: [(event: CaptureEvent, second: Int, key: String)] = []
        for event in history {
            let day = event.at.logicalDay(rolloverHour: targetDay.rolloverHour).civilDate
            guard day == targetDay.civilDate || day == yesterday else { continue }
            let second = (wallSecond(event.at) - targetDay.rolloverHour * 3_600 + 86_400) % 86_400
            let key = event.item.key
            if day == yesterday { source.append((event, second, key)) }
            else { remember(key, second) }
        }
        return source.sorted { ($0.second, $0.key, $0.event.at) < ($1.second, $1.key, $1.event.at) }.compactMap { candidate in
            let bucket = candidate.second / slot
            if let times = seen[candidate.key],
               times[bucket] != nil || times[bucket - 1].map({ candidate.second - $0.max <= slot }) == true
               || times[bucket + 1].map({ $0.min - candidate.second <= slot }) == true { return nil }
            remember(candidate.key, candidate.second)
            return candidate.event
        }
    }

    private static func wallSecond(_ instant: CaptureInstant) -> Int {
        (instant.utcSeconds + instant.tzOffsetSeconds + 86_400) % 86_400
    }
}

package enum DefaultNoJournalResolver {
    package struct Habit: Codable, Hashable, Sendable {
        package let question: String
        package let defaultNo: Bool

        package init(question: String, defaultNo: Bool) {
            self.question = question
            self.defaultNo = defaultNo
        }
    }

    package enum Answer: String, Codable, Sendable { case yes, no, unanswered }

    package struct Resolution: Codable, Equatable, Sendable {
        package let habit: Habit
        package let answer: Answer
        package let isDefault: Bool
        package let recordRef: RecordRef?
    }

    /// Untapped configured habits are control-day No answers, not inserted database rows.
    package static func resolve(_ habit: Habit, explicitAnswer: Bool?, recordRef: RecordRef? = nil) -> Resolution {
        if let explicitAnswer {
            return Resolution(habit: habit, answer: explicitAnswer ? .yes : .no, isDefault: false, recordRef: recordRef)
        }
        return Resolution(habit: habit, answer: habit.defaultNo ? .no : .unanswered, isDefault: habit.defaultNo, recordRef: nil)
    }
}
