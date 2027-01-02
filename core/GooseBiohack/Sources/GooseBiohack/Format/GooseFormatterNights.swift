// What a page says about a scored night: the last score, how far a new user is from a first one, how sure a score is, and what was
// slept. The line under a plot of nights is `nights`, in `GooseFormatterDoses.swift`. The Kotlin twin is `GooseFormatterNights.kt`,
// and the same table holds the two together.
//
// None of these decides anything: which night is the last with a score, and how many a score needs, comes from the core.

/// How sure the core is of a score. There is none while no score can be given.
public enum GooseConfidence: String, Hashable, Sendable, CaseIterable {
    /// There are nights to compare with, and more will change it.
    case building
    case solid
}

extension GooseFormatter {
    /// Over the last score, beside a missing one: `Last score, Tue 22 Dec`.
    public static func lastScore(_ day: PkLocalDate, today: PkLocalDate) -> String { "Last score, \(shortDate(day, today: today))" }

    /// The nights a new user has of those a first score needs: `2 of 4`.
    public static func nightsSoFar(_ have: Int, need: Int) -> GooseReadout {
        GooseReadout(parts: [GooseReadoutPart(number: grouped(String(have)), unit: "of \(grouped(String(need)))")])
    }

    /// Under it: `2 more to the first score`.
    public static func moreToFirstScore(_ nights: Int) -> String { "\(grouped(String(nights))) more to the first score" }

    /// `Solid confidence, 28 baseline nights`
    public static func confidence(_ confidence: GooseConfidence, baselineNights: Int) -> String {
        "\(confidence == .solid ? "Solid" : "Building") confidence, \(counted(baselineNights, "baseline night"))"
    }

    /// `7h 40m of 8h needed`
    public static func slept(minutes: Double, needed: Double) -> GooseReadout {
        GooseReadout(parts: duration(minutes: minutes).parts + [GooseReadoutPart(number: ofNeeded(minutes: needed))])
    }

    /// Under the way to the Health monitor: `5 of 5 vitals in range`. `judged` counts those that have a reading and a range.
    public static func vitalsInRange(_ count: Int, of judged: Int) -> String {
        "\(grouped(String(count))) of \(grouped(String(judged))) \(judged == 1 ? "vital" : "vitals") in range"
    }

    /// Over the levels of a night whose hours nobody knows: `No sleep times, so this shows 22:00 to 07:00.`
    public static func noSleepTimes(start: Int64, end: Int64, zone: PkZone) -> String {
        "No sleep times, so this shows \(timeRange(start: start, end: end, zone: zone))."
    }

    // MARK: - The page of a night

    /// A line across a plot of time asleep: `Need 8h`.
    public static func need(minutes: Double) -> String { "Need \(duration(minutes: minutes).text)" }

    /// Two lengths of time as one range, with the unit once where both are under an hour: `1h 8m to 1h 31m`, `30 to 55 min`.
    public static func lengthRange(low: Double, high: Double) -> GooseReadout {
        let from = duration(minutes: low), until = duration(minutes: high)
        guard let first = from.parts.first, let last = until.parts.first else { return from }
        if from.parts.count == 1, until.parts.count == 1, first.unit == "min", last.unit == "min" {
            return GooseReadout(parts: [GooseReadoutPart(number: "\(first.number) to \(last.number)", unit: "min")])
        }
        return GooseReadout(parts: [GooseReadoutPart(number: "\(from.text) to \(until.text)")])
    }

    /// A length of time against an average that is not shown: `+6 min vs 7 days`, `−1h 5m vs 7 days`. `against` is what follows "vs".
    public static func lengthDifference(minutes: Double, against: String) -> GooseReadout {
        let size = lengthChange(from: 0, to: minutes)
        return GooseReadout(parts: size.parts + [GooseReadoutPart(number: "vs \(against)")])
    }

    public static func stageShare(minutes: Double, ofNight: Double?) -> String? {
        guard let ofNight, ofNight > 0, minutes.isFinite, ofNight.isFinite else { return nil }
        return "\(percent(minutes / ofNight * 100).text) of night"
    }

    /// Under a stage: `17% of night. Usual 1h 8m to 1h 31m. +6 min vs 7 days`. `ofNight` is the time in bed, and `usual` is the text of
    /// `usual`, or why there is none.
    public static func stage(minutes: Double, ofNight: Double, usual: String) -> String {
        stageShare(minutes: minutes, ofNight: ofNight).map { "\($0). \(usual)" } ?? usual
    }

    /// Under the lowest heart rate: `4h 17m after falling asleep`.
    public static func afterFallingAsleep(_ moment: Int64, fellAsleep: Int64) -> String {
        "\(duration(minutes: Double(max(0, moment - fellAsleep)) / 60).text) after falling asleep"
    }

    /// Under the way to the planner: `Tonight, 23:00 to 07:00`.
    public static func tonight(bed: Int64, wake: Int64, zone: PkZone) -> String { "Tonight, \(timeRange(start: bed, end: wake, zone: zone))" }

    /// Beside a figure of the night before: `This night 7h 40m, +28 min`. `change` is from that night to this one.
    public static func thisNight(_ value: GooseReadout, change: GooseReadout) -> String { "This night \(value.text), \(change.text)" }

    /// The same when this night has no such figure: `This night has none. Too few clean beats`.
    public static func thisNightHasNone(_ why: GooseMissing) -> String { "This night has none. \(why.text)" }

    /// Over the question whether the strap found a nap: `Possible nap, 13:10 to 13:40`.
    public static func possibleNap(start: Int64, end: Int64, zone: PkZone) -> String {
        "Possible nap, \(timeRange(start: start, end: end, zone: zone))"
    }

    /// The button that takes a nap away: `Delete nap, 13:10 to 13:40`.
    public static func deleteNapButton(start: Int64, end: Int64, zone: PkZone) -> String {
        "Delete nap, \(timeRange(start: start, end: end, zone: zone))"
    }

    // MARK: - The page of the nights

    /// Behind the last day of a page of many nights: `To Tue 22 Dec`.
    public static func endsOn(_ day: PkLocalDate, today: PkLocalDate) -> String { "To \(shortDate(day, today: today))" }

    /// Under a night of a list: `96% of what you needed`.
    public static func ofWhatYouNeeded(percent number: Double) -> String { "\(percent(number).text) of what you needed" }

    /// Under the way to all of them: `Since Thu 24 Sep`.
    public static func since(_ day: PkLocalDate, today: PkLocalDate) -> String { "Since \(shortDate(day, today: today))" }

    /// Beside the way to the planner: `Bed 23:00`.
    public static func bed(at moment: Int64, zone: PkZone) -> String { "Bed \(time(moment, zone: zone))" }

    /// The nights a figure rests on, and the days they lie in: `12 nights, 9 to 22 Dec`.
    public static func nightsAmong(_ nights: Int, first: PkLocalDate, last: PkLocalDate, today: PkLocalDate) -> String {
        "\(counted(nights, "night")), \(dayRange(first: first, last: last, today: today))"
    }

    /// Beside what was worked out with a need that is not the user's own yet: `8h is the default need. Your own shows after 7 nights`.
    public static func defaultNeed(minutes: Double, ownAfter nights: Int) -> String {
        "\(duration(minutes: minutes).text) is the default need. Your own shows after \(counted(nights, "night"))"
    }

    // MARK: - The planner

    /// Over tonight's wake time, how long the bed is planned for: `8h in bed`.
    public static func inBed(minutes: Double) -> String { "\(duration(minutes: minutes).text) in bed" }

    /// Under a bedtime that is behind: `Bedtime has passed. 5h 40m of sleep is still possible`.
    public static func bedtimePassed(sleepLeft minutes: Double) -> String {
        "Bedtime has passed. \(duration(minutes: minutes).text) of sleep is still possible"
    }

    /// Under the target of the planner: `All of what you need`, `85% of what you need`.
    public static func shareOfNeed(percent number: Double) -> String {
        number >= 100 ? "All of what you need" : "\(percent(number).text) of what you need"
    }

    /// Beside a wake alarm that is off: `Nothing rings at 07:00`.
    public static func nothingRings(atMinute minute: Int) -> String { "Nothing rings at \(time(minutesAfterMidnight: minute))" }

    /// Before the moment a level falls under its limit: `Below 50 mg`.
    public static func below(_ limit: GooseReadout) -> String { "Below \(limit.text)" }

    /// The button that takes the time on a wheel, for a time of every day: `Use 06:30`.
    public static func useMinuteButton(_ minute: Int) -> String { "Use \(time(minutesAfterMidnight: minute))" }

    // MARK: - The edit of a night

    /// What Save keeps of new times: `Night of Tue 22 Dec, 23:10 to 07:00, 7h 50m in bed`.
    public static func savedNight(_ day: PkLocalDate, start: Int64, end: Int64, zone: PkZone, today: PkLocalDate) -> String {
        "Night of \(shortDate(day, today: today)), \(timeRange(start: start, end: end, zone: zone)), \(inBed(minutes: Double(end - start) / 60))"
    }

    /// What Save keeps of new stages: `1 stretch gets another stage`, `3 stretches get another stage`.
    public static func stretchesChanged(_ count: Int) -> String { count == 1 ? "1 stretch gets another stage" : "\(count) stretches get another stage" }

    /// The button that takes a night away: `Delete the night of Tue 22 Dec`.
    public static func deleteNightButton(_ day: PkLocalDate, today: PkLocalDate) -> String { "Delete the night of \(shortDate(day, today: today))" }
}
