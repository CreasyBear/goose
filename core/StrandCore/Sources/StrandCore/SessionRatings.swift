import WhoopStore

/// Which session each rating is of, for whoever reads many of them. The rule is that of a write (`TrainingSessionRating.ofWorkout`):
/// the activity that starts in that second with that sport. A rating without a sport, or with one that no session has there, is
/// from an older build and is of the only session that starts then. It is of none when there are more, or when it came with an
/// import and names another session.
struct SessionRatings {
    private var bySession: [String: TrainingSessionRating] = [:]
    /// The ratings of no session among these.
    private(set) var others: [TrainingSessionRating] = []

    init(sessions: [UnifiedTrainingSession], ratings: [TrainingSessionRating]) {
        let ids = Set(sessions.map(\.id))
        var byStart: [Int: [(sport: String, session: String)]] = [:]
        for session in sessions {
            for row in session.components.map(\.row) + [session.row] {
                byStart[row.startTs, default: []].append((sport: row.sport, session: session.id))
            }
        }
        for rating in ratings {
            let there = byStart[rating.workoutStartTs] ?? []
            let only = Set(there.map(\.session))
            guard let id = rating.sessionId.flatMap({ ids.contains($0) ? $0 : nil })
                ?? there.first(where: { $0.sport == rating.sport })?.session
                ?? (only.count == 1 && (rating.sessionId == nil || rating.source == TrainingSessionRating.manualSource) ? only.first : nil)
            else { others.append(rating); continue }
            // Where a session was rated several times the latest answer wins, and the id breaks a tie.
            if let held = bySession[id], (held.ratedAtTs ?? held.workoutStartTs, held.id)
                >= (rating.ratedAtTs ?? rating.workoutStartTs, rating.id) { continue }
            bySession[id] = rating
        }
    }

    func rating(of session: UnifiedTrainingSession) -> TrainingSessionRating? { bySession[session.id] }
}
