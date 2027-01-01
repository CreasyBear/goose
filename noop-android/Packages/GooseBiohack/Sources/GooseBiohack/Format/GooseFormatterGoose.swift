// What the goose says in the line under the dial: `copy-and-formats.md`, "What the goose says". The Kotlin twin is
// `GooseFormatterGoose.kt`, and the `gooseSays` rows of `Tools/parity_cases/format/goose_formatter.json` hold the two together.
//
// Nothing here decides how the goose is or which number goes with it. The twin does, and every number is one the page shows.

/// How the goose takes the day, with the number it names. `nil` is a number that nobody has.
public enum GooseSays: Hashable, Sendable {
    /// One tap.
    case honk
    case notWorn
    /// The heart rate while it is live, else the day's strain.
    case runningHard(bpm: Double?, strain: Double?)
    /// `caffeine` is the text of `level`.
    case fullOfCaffeine(caffeine: GooseReadout?)
    case asleep(minutes: Double?, restingBpm: Double?)
    case fed(kcal: Double?)
    case breathingSlowly(hrvMs: Double?)
    case other(recovery: Double?, hrvMs: Double?)
}

public extension GooseFormatter {
    /// `Honk`, `142 bpm. Holding pace`, `Recovery 82%, HRV 91 ms`.
    static func gooseSays(_ what: GooseSays) -> String {
        switch what {
        case .honk: return "Honk"
        case .notWorn: return "Not worn"
        case .runningHard(let bpm, let strain):
            if let bpm { return "\(heartRate(bpm: bpm).text). Holding pace" }
            return (strain.map { "Strain \(self.strain($0).text). " } ?? "") + "Running hot"
        case .fullOfCaffeine(let caffeine): return (caffeine.map { "Caffeine \($0.text) " } ?? "") + "Wide awake"
        case .asleep(let minutes, let restingBpm):
            if let minutes { return "\(duration(minutes: minutes).text) asleep. Low gear" }
            return (restingBpm.map { "\(heartRate(bpm: $0).text) at rest. " } ?? "") + "Low gear"
        case .fed(let kcal): return (kcal.map { "\(energy(kcal: $0).text). " } ?? "") + "Digesting"
        case .breathingSlowly(let hrvMs): return (hrvMs.map { "HRV \(hrv(ms: $0).text). " } ?? "") + "Floating"
        case .other(let recovery, let hrvMs):
            let known = [recovery.map { "Recovery \(percent($0).text)" }, hrvMs.map { "HRV \(hrv(ms: $0).text)" }].compactMap { $0 }
            return known.isEmpty ? "Honk. No score yet" : known.joined(separator: ", ")
        }
    }
}
