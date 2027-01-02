// What the rows of Settings and More say about themselves, where both phones have the row. The Kotlin twin is `GooseFormatterSettings.kt`, and
// the same table holds the two together.

extension GooseFormatter {
    /// Under Sounds.
    public static let quietOnSilent = "Quiet when the phone is on silent"

    /// Under Vibration.
    public static let whatVibrates = "Rulers, charts and heartbeats"

    /// Under Hide dose names: `On widgets, alerts and the lock screen`. `alerts` is false on a phone where Goose sends none.
    public static func hidesDoseNames(alerts: Bool) -> String { "On \(listed(["widgets"] + (alerts ? ["alerts"] : []) + ["the lock screen"]))" }

    /// Under App lock.
    public static let opensWithScreenLock = "Goose opens with your phone's screen lock"
    /// On a phone without one.
    public static let needsScreenLock = "Needs a screen lock"

    /// Under Data sources.
    public static let whereDaysComeFrom = "Where your days come from"

    /// Under Diagnostics.
    public static let strapAndItsLogs = "The strap and its logs"

    /// Under the switch for Apple Health or Health Connect, what goes there: `Recovery, sleep, workouts and logged meals`.
    public static func savedThere(_ names: [String]) -> String { capitalised(listed(names)) }

    /// And what is held back: `Not saved there: sleep and workouts. Apple Health does not allow it.` Without a name nothing goes:
    /// `Nothing is saved there. Apple Health does not allow it.`
    public static func notSavedThere(_ names: [String], store: String) -> String {
        "\(names.isEmpty ? "Nothing is saved there" : "Not saved there: \(listed(names))"). \(store) does not allow it."
    }

    // MARK: - The rows of More

    /// The strap on More: `Not connected, synced 20:40`. `synced` is the text of `synced`, and nil when there is no strap to sync or
    /// nobody has looked up when it did.
    public static func strapRow(_ state: String, synced: String?) -> String {
        guard let synced else { return state }
        return "\(state), \(synced.prefix(1).lowercased())\(synced.dropFirst())"
    }

    /// The planned time to wake, on the row Sleep planner: `Wake 07:00`
    public static func wake(minutesAfterMidnight: Int) -> String { "Wake \(time(minutesAfterMidnight: minutesAfterMidnight))" }

    /// `1 running`, `1 running, 1 starting later`, `None`
    public static func trials(running: Int, startingLater: Int) -> String {
        let parts = [(running, "running"), (startingLater, "starting later")].filter { $0.0 > 0 }.map { "\(count($0.0)) \($0.1)" }
        return parts.isEmpty ? "None" : parts.joined(separator: ", ")
    }

    /// `No crash logs`, `1 crash log`
    static func crashLogs(_ logs: Int) -> String { logs > 0 ? counted(logs, "crash log") : "No crash logs" }

    /// `Version 0.3.0`
    public static func version(_ name: String) -> String { "Version \(name)" }
}
