import Foundation
import StrandAnalytics
import WhoopStore

/// One detailed set log selected for one real workout.
public struct ResolvedStrengthSession: Identifiable, Sendable {
    public struct Exercise: Sendable {
        public let source: HevyExercise
    }

    public let id: String
    public let workout: HevyWorkout
    public let exercises: [Exercise]
    public let canonicalRow: WorkoutRow?

    public var startTs: Int { workout.startTs }
    public var endTs: Int { workout.endTs }
    public var durationS: Double { canonicalRow?.durationS ?? workout.durationS ?? 0 }
    public var workingSetCount: Int { exercises.reduce(0) { $0 + $1.source.workingSets.count } }
}

public struct ResolvedStrengthHistory: Sendable {
    public let sessions: [ResolvedStrengthSession]
    public let workouts: [HevyWorkout]
    public let templates: [String: HevyExerciseTemplate]
    public let historyAvailableFrom: Int?

    public static let allHistoryDays = TrainingHistoryWindow.allDays

    public init(sessions: [ResolvedStrengthSession], workouts: [HevyWorkout],
                templates: [String: HevyExerciseTemplate], historyAvailableFrom: Int? = nil) {
        self.sessions = sessions
        self.workouts = workouts
        self.templates = templates
        self.historyAvailableFrom = historyAvailableFrom
    }
}

/// The strength read model shared with the Android core: one session per canonical strength envelope,
/// its sets from the most detailed imported/logged strength provider.
public enum StrengthHistoryReader: Sendable {
    public static func read(store: WhoopStore, days: Int, now: Int = Int(Date().timeIntervalSince1970),
                            fusion: @escaping @Sendable () async -> TrainingSessionFusionResult) async -> ResolvedStrengthHistory {
        let from = now - days * 86_400
        async let importedRead = Self.pagedStrengthWorkouts(store: store, from: from, to: now + 86_400)
        async let templateRead = store.strengthExerciseTemplates()
        async let fusionRead = fusion()

        let candidates = await importedRead
        let templates = (try? await templateRead) ?? [:]
        let fusion = await fusionRead
        var used = Set<String>()
        var resolved: [ResolvedStrengthSession] = []

        for envelope in fusion.sessions.filter({ $0.kind == .strength }) {
            let matches = candidates.filter { Self.overlaps($0, envelope.row) > 0.8 }
            guard let chosen = matches.max(by: { Self.detailPriority($0) < Self.detailPriority($1) }) else { continue }
            guard !used.contains(chosen.id) else { continue }
            used.formUnion(matches.map(\.id))
            resolved.append(Self.resolve(chosen, canonicalId: envelope.id, row: envelope.row))
        }
        for workout in candidates where used.insert(workout.id).inserted {
            resolved.append(Self.resolve(workout, canonicalId: "detail|\(workout.id)", row: nil))
        }
        resolved.sort { $0.startTs > $1.startTs }
        return .init(sessions: resolved, workouts: resolved.map(\.workout), templates: templates,
                     historyAvailableFrom: from)
    }

    private static func pagedStrengthWorkouts(store: WhoopStore, from: Int, to: Int) async -> [HevyWorkout] {
        let pageSize = 500
        var offset = 0
        var values: [HevyWorkout] = []
        while true {
            let page = (try? await store.strengthWorkouts(from: from, to: to,
                                                          limit: pageSize, offset: offset)) ?? []
            guard !page.isEmpty else { break }
            values.append(contentsOf: page)
            offset += pageSize
        }
        return values
    }

    private static func resolve(_ workout: HevyWorkout, canonicalId: String,
                                row: WorkoutRow?) -> ResolvedStrengthSession {
        let exercises = workout.exercises.map { ResolvedStrengthSession.Exercise(source: $0) }
        return .init(id: canonicalId, workout: workout, exercises: exercises, canonicalRow: row)
    }

    private static func overlaps(_ workout: HevyWorkout, _ row: WorkoutRow) -> Double {
        let overlap = max(0, min(workout.endTs, row.endTs) - max(workout.startTs, row.startTs))
        let shorter = max(1, min(workout.endTs - workout.startTs, row.endTs - row.startTs))
        return Double(overlap) / Double(shorter)
    }

    private static func detailPriority(_ workout: HevyWorkout) -> Int {
        let source: Int
        switch workout.source {
        case .noopNative: source = 600
        case .hevyAPI: source = 500
        case .hevyCSV, .strong, .fitNotes, .liftosaur, .imported: source = 400
        case .manual: source = 300
        }
        return source + min(99, workout.exercises.flatMap(\.workingSets).count)
    }
}
