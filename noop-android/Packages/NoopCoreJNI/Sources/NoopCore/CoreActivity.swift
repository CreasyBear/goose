import Foundation
import StrandAnalytics
import StrandCore
import WhoopStore

/// Activity detection for Android (fork decision 2026-10-31): the same suggestions, the same resolver and the
/// same answer table the Apple app uses, so Today's prompt, the inbox and the notifications on both platforms
/// read one state. Android's daily pass does not keep the switch, so the list call refreshes the recent days
/// itself while detection is on.
enum CoreActivity {
    struct Item: Encodable {
        var id: String
        var track: String
        var start: Int
        var end: Int
        var avgBpm: Int?
        var load: Double
        var kinds: [String]
        /// open, logged, or the answer: sport, walk, everyday, housework.
        var state: String
        var asks: Bool
    }

    struct Output: Encodable {
        var toAsk: [Item]
        var inbox: [Item]
        /// The words the Apple app shows, from the same catalog, so both platforms say the same thing. The
        /// span lines are formats with two `%@` times and one `%lld` minute count (`%1$@`… in some languages).
        var labels: [String: String]
        /// The suggestions could not be read. The two lists are then not empty, but unknown.
        var error: String?
    }

    static let words: [String: String] = [
        "walkTitle": "Walk detected", "activityTitle": "Activity detected", "saveWalk": "Save as walk",
        "saveAs": "Save as %@", "otherKind": "Other kind…", "notTraining": "Not training", "housework": "Housework",
        "later": "Later", "more": "%lld more", "section": "Detected activities", "answer": "Answer", "undo": "Undo",
        "logged": "Already in your workouts", "savedWalk": "Saved as walk", "savedTraining": "Saved as training",
        "spanToday": "Today from %@ to %@. About %lld minutes.",
        "spanYesterday": "Yesterday from %@ to %@. About %lld minutes.",
        "spanDay": "%@ from %@ to %@. About %lld minutes.", "avg": "avg %lld bpm", "min": "min",
        "whenToday": "Today, %@ to %@", "whenYesterday": "Yesterday, %@ to %@", "whenDay": "%@, %@ to %@",
        "kind.walk": "Walk", "kind.run": "sport.running", "kind.cycle": "Cycling", "kind.strength": "Strength",
        "kind.other": "Other", "adjust": "Adjust",
    ]

    static func settings(_ args: [String: Any]) -> ActivitySuggestions.Settings {
        .init(level: (args["level"] as? String).flatMap(ActivityCandidates.Level.init(rawValue:)) ?? .balanced,
              walks: args["walks"] as? Bool ?? true)
    }

    static func list(reader: StoreReader, args: [String: Any], snapshot: GooseClock.Snapshot) async -> Output {
        let now = Int(clamping: snapshot.epochSeconds)
        let id = reader.activeDeviceId
        var all: [ActivitySuggestions.Suggestion] = [], failure: String?
        do {
            if let hrMax = (args["maxHR"] as? NSNumber)?.intValue {
                _ = try await ActivitySuggestions.refresh(store: reader.store, deviceId: id, computedId: DeviceOrigin.computedId(for: id),
                                                          hrMax: hrMax, now: now)
            }
            all = try await resolved(reader: reader, settings: settings(args),
                                     legacy: WorkoutSource.dismissedWindows(args["dismissed"] as? [String] ?? []), now: now)
        } catch { failure = "storeFailed" }
        let snoozed = Set(args["snoozed"] as? [String] ?? [])
        var labels = words.mapValues { $0.localizedCatalogValue }
        if labels["kind.run"] == "sport.running" { labels["kind.run"] = "Running" }
        return Output(toAsk: ActivitySuggestions.toAsk(all, now: now, snoozed: snoozed).map(item),
                      inbox: ActivitySuggestions.inbox(all, now: now).map(item), labels: labels, error: failure)
    }

    static func resolved(reader: StoreReader, settings: ActivitySuggestions.Settings, legacy: [Range<Int>],
                         now: Int) async throws -> [ActivitySuggestions.Suggestion] {
        let from = now - (ActivitySuggestions.listDays + 1) * 86_400
        let candidates = try await reader.store.activityCandidates(deviceId: reader.activeDeviceId, from: from, to: now + 1)
        // Without the answers a suggestion that was turned down would be asked again.
        let answers = try await reader.store.activitySuggestionAnswers(from: from, to: now + 1)
        // Without the workouts one that is logged would be asked about, and without the mark one that is still going on.
        let workouts = try await reader.rawWorkoutRowsChecked(from: from - 86_400, to: now + 86_400, dismissedDetectedSpans: [])
        let dataThrough = try await ActivitySuggestions.dataThrough(store: reader.store, deviceId: reader.activeDeviceId)
        return ActivitySuggestions.resolve(candidates: candidates, answers: answers, workouts: workouts,
                                           legacyDismissed: legacy, settings: settings, dataThrough: dataThrough)
    }

    /// "answer" is everyday or housework (an answer row only), or sport/walk with `sport`, `start` and `end`
    /// (the session as the wearer saved it), which writes the confirmed workout row first.
    static func answer(reader: StoreReader, args: [String: Any], snapshot: GooseClock.Snapshot) async throws -> Bool {
        let now = Int(clamping: snapshot.epochSeconds)
        guard let id = args["id"] as? String,
              let raw = args["answer"] as? String, let answer = ActivitySuggestionAnswer.Answer(rawValue: raw),
              let origin = (args["origin"] as? String).flatMap(ActivitySuggestionAnswer.Origin.init(rawValue:)),
              let s = try await resolved(reader: reader, settings: .init(level: .more, walks: true), legacy: [], now: now)
                .first(where: { $0.id == id }) else { return false }
        var workout: ActivitySuggestionAnswer.WorkoutKey?
        var confirmedRow: WorkoutRow?
        var sport: String?
        if answer == .sport || answer == .walk {
            let start = (args["start"] as? NSNumber)?.intValue ?? s.start
            let end = (args["end"] as? NSNumber)?.intValue ?? s.end
            let name = (args["sport"] as? String) ?? (answer == .walk ? "Walking" : "Workout")
            // Another workout in those hours is no obstacle: the suggestion was made for them.
            switch try await CoreSleepActions.checkWindow(.workout, start: start, end: end, strapId: reader.activeDeviceId,
                                                          store: reader.store, now: now) {
            case .ok, .askOverlap: break
            case let refused: throw WorkoutWriteRefusal.window(refused)
            }
            func confirmed(_ heart: (averageBpm: Int, peakBpm: Int)?) -> WorkoutRow {
                WorkoutRow(startTs: start, endTs: end, sport: name, source: WorkoutSource.confirmedSuggestionSource,
                           durationS: Double(end - start), energyKcal: nil, avgHr: heart?.averageBpm, maxHr: heart?.peakBpm,
                           strain: nil, distanceM: nil, zonesJSON: nil, notes: nil, steps: nil)
            }
            // Of the hours that the wearer gave, which need not be those of the suggestion.
            confirmedRow = confirmed(try await WorkoutHeartRateFills.heartRate(of: confirmed(nil), reader: reader))
            workout = .init(deviceId: reader.activeDeviceId, startTs: start, sport: name)
            sport = answer == .sport ? name : nil
        }
        let shownAt = (args["shownAt"] as? NSNumber)?.intValue
        let row = ActivitySuggestions.answer(s, answer, sport: sport, origin: origin, shownAt: shownAt, now: now,
                                             workout: workout)
        return try await reader.store.recordActivitySuggestionAnswer(row, confirmedWorkout: confirmedRow)
    }

    /// Undo: the answer goes, and so does the confirmed session it saved.
    static func undo(reader: StoreReader, args: [String: Any]) async -> Bool {
        guard let track = (args["track"] as? String).flatMap(ActivitySuggestionAnswer.Track.init(rawValue:)),
              let start = (args["start"] as? NSNumber)?.intValue else { return false }
        guard start < Int.max else { return false }
        let end = (args["end"] as? NSNumber)?.intValue ?? start + 1
        guard start < end else { return false }
        return (try? await reader.store.undoActivityConfirmation(track: track, start: start, end: end,
                           deviceId: reader.activeDeviceId, confirmedSource: WorkoutSource.confirmedSuggestionSource)) ?? false
    }

    static func item(_ s: ActivitySuggestions.Suggestion) -> Item {
        let state: String
        switch s.state {
        case .open: state = "open"
        case .logged: state = "logged"
        case .answered(let a): state = a.rawValue
        }
        return Item(id: s.id, track: s.track.rawValue, start: s.start, end: s.end, avgBpm: s.avgBpm, load: s.load,
                    kinds: s.kinds.map(\.rawValue), state: state, asks: s.asks)
    }
}
