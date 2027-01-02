import Foundation

/// A planned training session summary for carbohydrate-day targeting.
package struct DietPlannedSession: Equatable, Sendable {
    package enum Intent: String, Sendable { case easy, moderate, hard, rest, mobility }
    package enum Status: String, Sendable { case proposed, accepted, completed, declined, skipped, paused }

    package var day: String
    package var sport: String
    package var intent: Intent
    package var status: Status

    package init(day: String, sport: String, intent: Intent, status: Status) {
        self.day = day
        self.sport = sport
        self.intent = intent
        self.status = status
    }
}

/// The training planner's days as the diet plan reads them: a session counts when it is still
/// on (not declined, skipped or paused) and is strength work or a hard session.
package enum DietTrainingPlan: Sendable {
    package static let strengthWords = ["strength", "weight", "lift", "gym", "squat", "deadlift", "bench", "hypertrophy",
                                       "push", "pull", "legs", "upper", "lower", "full body", "kraft", "hantel", "muskel",
                                       "fuerza", "musculation", "forza", "siłow", "força", "силов", "力量", "重量"]

    package static func days(from proposals: [DietPlannedSession]) -> Set<String> {
        Set(proposals.filter(counts).map(\.day))
    }

    package static func counts(_ p: DietPlannedSession) -> Bool {
        switch p.status {
        case .declined, .skipped, .paused: return false
        default: break
        }
        if p.intent == .hard { return true }
        guard p.intent != .rest, p.intent != .mobility else { return false }
        let sport = p.sport.lowercased()
        return strengthWords.contains { sport.contains($0) }
    }
}
