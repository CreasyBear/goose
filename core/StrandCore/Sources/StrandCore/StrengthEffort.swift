import Foundation
import StrandAnalytics
import WhoopStore

/// The load rated strength sessions add to Effort beyond their heart rate (#2438, Lab switch
/// `AnalysisSettings.effortStrengthBonus`, off by default).
///
/// A session counts when its fused activity is strength (`TrainingActivityKind.strength`; yoga and pilates are
/// mobility) and the wearer rated it. The rating is the one Training Load reads: the latest answer per canonical
/// session (`SessionRatings`). Without a rating a session adds nothing; there is no assumed value.
public enum StrengthEffort {

    /// One rated strength session.
    public struct Session: Equatable, Sendable {
        public let sessionId: String
        public let startTs: Int
        public let rpe: Double
        public let minutes: Double

        public init(sessionId: String, startTs: Int, rpe: Double, minutes: Double) {
            self.sessionId = sessionId; self.startTs = startTs; self.rpe = rpe; self.minutes = minutes
        }

        /// The load it adds before the curve.
        public var load: Double { StrainScorer.strengthLoad(rpe: rpe, minutes: minutes) }
    }

    /// The rated strength sessions among `fused`, oldest first.
    public static func sessions(fused: [UnifiedTrainingSession], ratings: [TrainingSessionRating]) -> [Session] {
        let rated = SessionRatings(sessions: fused, ratings: ratings)
        return fused.compactMap { session -> Session? in
            guard let rating = rated.rating(of: session), session.kind == .strength,
                  StrainScorer.StrengthModality.classify(sport: session.row.sport) == .strengthLifting,
                  rating.rpe.isFinite, (1...10).contains(rating.rpe) else { return nil }
            let seconds = session.row.durationS ?? Double(session.row.endTs - session.row.startTs)
            guard seconds > 0 else { return nil }
            return Session(sessionId: session.id, startTs: session.row.startTs, rpe: rating.rpe, minutes: seconds / 60)
        }
        .sorted { ($0.startTs, $0.sessionId) < ($1.startTs, $1.sessionId) }
    }

    /// The strength load of the sessions that start on a day, given as the stretches of that day (`GooseDay.ranges`).
    public static func load(_ sessions: [Session], startingIn day: [Range<Int>]) -> Double {
        sessions.reduce(0) { sum, session in day.contains { $0.contains(session.startTs) } ? sum + session.load : sum }
    }

    /// The rated strength sessions starting in `[from, to)`, read through the platform's session fusion.
    @MainActor
    static func read(services: AnalysisDataServices, store: WhoopStore, from: Int, to: Int) async -> [Session] {
        let ratings = (try? await store.trainingSessionRatings(from: from, to: to)) ?? []
        guard !ratings.isEmpty else { return [] }
        let fused = await services.trainingSessions(from: from - 86_400, to: to + 86_400)
        return sessions(fused: fused.sessions, ratings: ratings).filter { (from..<to).contains($0.startTs) }
    }
}
