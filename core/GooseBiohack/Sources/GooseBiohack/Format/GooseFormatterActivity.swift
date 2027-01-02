import Foundation

// What the pages about strain and sessions say: the figure out of 21, the zones with their beats and minutes, and a session in a list.
// The Kotlin twin is `GooseFormatterActivity.kt`, and the same table holds the two together.
//
// None of these decides anything. Which zone a beat is in, and whether a session has enough heart rate, comes from the core.

extension GooseFormatter {
    private static let notANumber = GooseReadout(parts: [GooseReadoutPart(number: noValue)])

    /// Strain as the figure of a page: `14.4 of 21`.
    public static func strainOf21(_ strain: Double) -> GooseReadout {
        guard strain.isFinite else { return notANumber }
        return GooseReadout(parts: self.strain(strain).parts.map { GooseReadoutPart(number: $0.number, unit: "of 21") })
    }

    /// Under a plot of strain: `7 days scored, average 12.4. 5 imported from WHOOP`. As `nights`, for something counted by day.
    public static func daysScored(_ scored: Int, average: GooseReadout, imported: Int) -> String {
        if scored == 0, imported > 0 { return "\(counted(imported, "day")) imported from WHOOP" }
        return "\(counted(scored, "day")) scored, average \(average.text)" + (imported > 0 ? ". \(grouped(String(imported))) imported from WHOOP" : "")
    }

    /// `Zone 5`. Zone 0 is the time under zone 1.
    public static func zone(_ number: Int) -> String { "Zone \(number)" }

    /// The beats of a zone: `152 to 170 bpm`. Without a `last` it is the highest one, `171 bpm and over`. Without a `first` it is the time
    /// under zone 1, `Below 95 bpm`, and `last` is the first beat that is not in it.
    public static func zoneBeats(first: Int?, last: Int?) -> String {
        switch (first, last) {
        case (let first?, let last?): range(low: Double(first), high: Double(last), unit: "bpm").text
        case (let first?, nil): "\(heartRate(bpm: Double(first)).text) and over"
        case (nil, let last?): "Below \(heartRate(bpm: Double(last)).text)"
        case (nil, nil): GooseMissing.notLoaded.text
        }
    }

    /// The time in each zone with the whole they add up to: `9 of 40 min`, `under 1 of 40 min`, `1h 5m of 1h 20m`. The minutes are those
    /// of `minutesOfWhole`.
    public static func zoneTimes(seconds: [Int]) -> [GooseReadout] {
        let parts = seconds.map { max(0, $0) }
        let whole = duration(minutes: Double((parts.reduce(0, +) + 30) / 60))
        return minutesOfWhole(seconds: parts).map { part in
            guard let last = part.parts.last else { return part }
            // Both in minutes: the unit is said once, after the whole.
            let isOneUnit = part.parts.count == 1 && last.unit == "min" && whole.parts.last?.unit == "min"
            let unit = isOneUnit ? "of \(whole.text)" : "\(last.unit ?? "") of \(whole.text)"
            return GooseReadout(parts: part.parts.dropLast() + [GooseReadoutPart(number: last.number, unit: unit, spaced: isOneUnit || last.spaced)])
        }
    }

    /// A session under its own day: `17:00 to 17:40, 320 kcal, peak 162 bpm`. What is not known is left out.
    public static func sessionThatDay(start: Int64, end: Int64, energy: GooseReadout?, peak: Double?, zone: PkZone) -> String {
        [timeRange(start: start, end: end, zone: zone), energy?.text, peak.map { "peak \(heartRate(bpm: $0).text)" }]
            .compactMap { $0 }.joined(separator: ", ")
    }

    /// A session in a list of many days: `Sat 19 Dec, 17:00, 40 min, 320 kcal`. `minutes` are without its pauses.
    public static func session(start: Int64, minutes: Double, energy: GooseReadout?, zone: PkZone, today: PkLocalDate) -> String {
        [dateTime(start, zone: zone, today: today), duration(minutes: minutes).text, energy?.text].compactMap { $0 }.joined(separator: ", ")
    }

    /// Under a sum of sessions: `In one session`, `In 2 sessions`.
    public static func inSessions(_ count: Int) -> String { count == 1 ? "In one session" : "In \(counted(count, "session"))" }

    /// What the zones rest on: `Highest heart rate in Profile, 190 bpm`.
    public static func highestHeartRate(bpm: Double) -> String { "Highest heart rate in Profile, \(heartRate(bpm: bpm).text)" }

    /// Under a strain that rests on the resting heart rate of other nights: `Resting heart rate 58 bpm, from 3 nights around this day`.
    public static func restingHeartRate(bpm: Double, fromNights nights: Int) -> String {
        "Resting heart rate \(heartRate(bpm: bpm).text), from \(counted(nights, "night")) around this day"
    }

    /// The first and the last of the day's doses: `07:30 to 21:30`, and `07:30` for one.
    public static func fromTo(first: Int64, last: Int64, zone: PkZone) -> String {
        first == last ? time(first, zone: zone) : timeRange(start: first, end: last, zone: zone)
    }

    /// `6 taken`
    public static func dosesTaken(_ count: Int) -> String { "\(grouped(String(count))) taken" }

    /// `8,412`. The row says that they are steps.
    public static func steps(_ count: Double) -> GooseReadout {
        guard count.isFinite else { return notANumber }
        return GooseReadout(parts: [GooseReadoutPart(number: grouped(javaFormatFixed(max(0, count), 0)))])
    }

    /// `5.24 km`, `3.26 mi`
    public static func distance(metres: Double, miles: Bool) -> GooseReadout {
        guard metres.isFinite else { return notANumber }
        let number = metres / (miles ? 1_609.344 : 1_000)
        return GooseReadout(parts: [GooseReadoutPart(number: grouped(javaFormatFixed(max(0, number), 2)), unit: miles ? "mi" : "km")])
    }

    /// Beside the strain of a session: `17:00 to 17:40, 40 min`. `minutes` are without its pauses.
    public static func sessionHours(start: Int64, end: Int64, minutes: Double, zone: PkZone) -> String {
        "\(timeRange(start: start, end: end, zone: zone)), \(duration(minutes: minutes).text)"
    }

    /// Under the heart rate of a session: `Peak 162 bpm, average 137 bpm`. `nil` when neither is known.
    public static func peakAndAverage(peak: Double?, average: Double?) -> String? {
        let words = [peak.map { "peak \(heartRate(bpm: $0).text)" }, average.map { "average \(heartRate(bpm: $0).text)" }].compactMap { $0 }
        return words.isEmpty ? nil : capitalised(words.joined(separator: ", "))
    }

    /// How hard a session felt: `7 of 10`.
    public static func outOf10(_ rating: Double) -> String { "\(javaFormatFixed(rating, 0)) of 10" }

    /// `Delete Cycling, Sat 19 Dec, 17:00`
    public static func deleteSession(_ name: String, start: Int64, zone: PkZone, today: PkLocalDate) -> String {
        "Delete \(name), \(dateTime(start, zone: zone, today: today))"
    }

    /// Under the length of what runs now: `Since 17:00`.
    public static func since(_ moment: Int64, zone: PkZone) -> String { "Since \(time(moment, zone: zone))" }

    /// Under a list of sessions: `All 4 were imported from WHOOP`, `3 of 4 were imported from WHOOP`. `nil` when none was.
    public static func sessionsImported(_ imported: Int, of count: Int) -> String? {
        guard imported > 0 else { return nil }
        if count == 1 { return "It was imported from WHOOP" }
        let which = imported == count ? "All \(grouped(String(count)))" : "\(grouped(String(imported))) of \(grouped(String(count)))"
        return "\(which) \(imported == 1 ? "was" : "were") imported from WHOOP"
    }

    /// Beside the way to Strain: `13.2 today`.
    public static func strainToday(_ strain: Double) -> String { "\(self.strain(strain).text) today" }

    /// The zone a heart rate is in now: `Zone 4, 152 to 170 bpm`.
    public static func zoneNow(_ number: Int, first: Int?, last: Int?) -> String {
        let beats = zoneBeats(first: first, last: last)
        return "\(zone(number)), \(beats.prefix(1).lowercased())\(beats.dropFirst())"
    }

    /// Under an energy that no heart rate went into: `From your weight and 31 min`.
    public static func fromYourWeight(minutes: Double) -> String { "From your weight and \(duration(minutes: minutes).text)" }

    /// `5:12 per km`, `8:22 per mile`
    public static func pace(secondsPerKm: Double, miles: Bool) -> String {
        guard secondsPerKm.isFinite, secondsPerKm > 0 else { return noValue }
        let seconds = Int((secondsPerKm * (miles ? 1.609344 : 1)).rounded(.toNearestOrAwayFromZero)), rest = seconds % 60
        return "\(seconds / 60):\(rest < 10 ? "0" : "")\(rest) per \(miles ? "mile" : "km")"
    }

    /// One stretch of a route: `Kilometre 3`, `Mile 3`. The last one is shorter: `Last 0.40 km`.
    public static func split(_ number: Int, metres: Double, isWhole: Bool, miles: Bool) -> String {
        isWhole ? "\(miles ? "Mile" : "Kilometre") \(number)" : "Last \(distance(metres: metres, miles: miles).text)"
    }

    /// In the question when a session ended: `It started Sat 19 Dec, 17:00.`
    public static func itStarted(_ moment: Int64, zone: PkZone, today: PkLocalDate) -> String {
        "It started \(dateTime(moment, zone: zone, today: today))."
    }

    /// Under the recent activities of the Log sheet: `Filled from your session on Sat 19 Dec, 17:00`.
    public static func filledFromSession(_ start: Int64, zone: PkZone, today: PkLocalDate) -> String {
        "Filled from your session on \(dateTime(start, zone: zone, today: today))"
    }

    /// How hard a sport is, against sitting still: `Hard, 8 times resting`. The bounds are the usual ones, 3 and 6 times.
    public static func timesResting(_ times: Double) -> String {
        guard times.isFinite, times > 0 else { return noValue }
        let word = times < 3 ? "Light" : times < 6 ? "Moderate" : "Hard", whole = Int(times.rounded(.toNearestOrAwayFromZero))
        return whole <= 1 ? "\(word), little more than resting" : "\(word), \(whole) times resting"
    }

    /// When a session was: `20:21 to 21:01` for one of today, `Sat 19 Dec, 17:00 to 17:40` for another day.
    public static func sessionTimes(start: Int64, end: Int64, zone: PkZone, today: PkLocalDate) -> String {
        if PkLocalDate(epochSec: start, zone: zone) == today { return timeRange(start: start, end: end, zone: zone) }
        return "\(dateTime(start, zone: zone, today: today)) to \(time(end, zone: zone))"
    }

    /// Everything the Log button saves of a session: `40 min Cycling, 320 kcal est., 20:21 to 21:01, effort and note not recorded`.
    /// `effort` is the text of `outOf10`.
    public static func savedSession(_ name: String, minutes: Double, energy: GooseReadout?, start: Int64, end: Int64, effort: String?, hasNote: Bool,
                                    zone: PkZone, today: PkLocalDate) -> String {
        let said = effort == nil && !hasNote ? "effort and note not recorded"
            : "effort \(effort ?? "not recorded"), \(hasNote ? "with a note" : "note not recorded")"
        return ["\(duration(minutes: minutes).text) \(name)", energy?.text, sessionTimes(start: start, end: end, zone: zone, today: today), said]
            .compactMap { $0 }.joined(separator: ", ")
    }

    /// The same of a nap: `20 min nap, 14:00 to 14:20`.
    public static func savedNap(minutes: Double, start: Int64, end: Int64, zone: PkZone, today: PkLocalDate) -> String {
        "\(duration(minutes: minutes).text) nap, \(sessionTimes(start: start, end: end, zone: zone, today: today))"
    }

    /// The button of the pane "Time": `Use 20:21 to 21:01`.
    public static func useTimesButton(start: Int64, end: Int64, zone: PkZone, today: PkLocalDate) -> String {
        "Use \(sessionTimes(start: start, end: end, zone: zone, today: today))"
    }
}
