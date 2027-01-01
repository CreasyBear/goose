// The one formatter: every date, time, amount, level and missing value a user reads. The Kotlin twin is
// `com.noop.biohack.format.GooseFormatter`, with the same names and parameters. `Tools/parity_cases/format/goose_formatter.json`
// is the rule both are tested against: change the table first, then both files.
//
// Nothing here reads the clock, the time zone, the phone's language or a setting. The caller passes them.
// A moment is whole seconds since 1970. A day is a calendar date.

/// One number and its unit. `spaced` is false where the unit touches the number (`82%`, `7h`).
public struct GooseReadoutPart: Hashable, Sendable {
    public let number: String
    public let unit: String?
    public let spaced: Bool

    public init(number: String, unit: String? = nil, spaced: Bool = true) {
        self.number = number
        self.unit = unit
        self.spaced = spaced
    }

    public var text: String {
        guard let unit else { return number }
        return number + (spaced ? " " : "") + unit
    }
}

/// A value ready to show. `GooseText` draws `parts`, so a screen never types a unit. There is always at least one part:
/// words (`Amount not recorded`) and the dash are one part with no unit.
public struct GooseReadout: Hashable, Sendable {
    public let parts: [GooseReadoutPart]
    public let text: String
    /// What a screen reader says.
    public let spoken: String

    public init(parts: [GooseReadoutPart]) {
        self.parts = parts
        text = parts.map(\.text).joined(separator: " ")
        // `in` is also a word, so only the part it is the unit of can tell. That unit can be `in assumed`.
        spoken = Self.spokenForm(parts.map { part in
            guard let unit = part.unit, unit == "in" || unit.hasPrefix("in ") else { return part.text }
            return "\(part.number) inches\(unit.dropFirst(2))"
        }.joined(separator: " "))
    }

    private static func spokenForm(_ text: String) -> String {
        if text == GooseFormatter.noValue { return "No value" }
        let words = text.split(separator: " ", omittingEmptySubsequences: false).map { word -> String in
            switch word {
            case "est.": "estimated"
            case "µg": "micrograms"
            case "bpm": "beats per minute"
            case "br/min": "breaths per minute"
            case "vs": "against"
            case "kg": "kilograms"
            case "lb": "pounds"
            case "cm": "centimetres"
            case "ft": "feet"
            case _ where word.hasPrefix(GooseFormatter.minus): "minus \(word.dropFirst())"
            default: String(word)
            }
        }
        return words.joined(separator: " ")
    }
}

/// Why a value is missing. Every place that shows the dash takes one of these. `notKnown` alone has no dash beside it.
public enum GooseMissing: Hashable, Sendable {
    case notWorn
    case noSleep
    case settling
    case tooFewNights(have: Int, need: Int)
    /// The same, for something counted by day, such as food.
    case tooFewDays(have: Int, need: Int)
    case noNights
    case notEnoughHeartRate
    /// There is heart rate, and too few beats that can be told apart. Only for HRV, and for what rests on it.
    case tooFewCleanBeats
    /// Only a watch measured the night. Its HRV is another kind (SDNN), and there is no Recovery from it.
    case watchOnly
    case notLogged
    /// A site or a note left blank on something that was logged.
    case notRecorded
    /// The source does not measure it.
    case notMeasured
    case tooFewDoseNights(have: Int, need: Int)
    /// A program that has not started. `dateTime` is the text from `GooseFormatter.dateTime`.
    case starts(dateTime: String)
    /// A program that has started, before its first dose.
    case nothingDue
    case notLoaded
    case noStrap
    case noCurve
    /// Only the strap can tell, and it is not connected. It is a word in a row of words, so its text stands alone, with no dash.
    case notKnown
    /// The strap has the day's readings and no scoring pass has been over them yet. A missing score is not "none".
    case beingWorkedOut

    public var text: String {
        switch self {
        case .notWorn: "Not worn"
        case .noSleep: "No sleep found"
        case .settling: "Settling"
        case .tooFewNights(let have, let need): "Too few nights, \(have) of \(need)"
        case .tooFewDays(let have, let need): "Too few days, \(have) of \(need)"
        case .noNights: "No nights yet"
        case .notEnoughHeartRate: "Not enough heart rate"
        case .tooFewCleanBeats: "Too few clean beats"
        case .watchOnly: "Watch only"
        case .notLogged: "Not logged"
        case .notRecorded: "Not recorded"
        case .notMeasured: "Not measured"
        case .tooFewDoseNights(let have, let need): "Too few dose nights, \(have) of \(need)"
        case .starts(let dateTime): "Starts \(dateTime)"
        case .nothingDue: "Nothing due yet"
        case .notLoaded: "Not loaded"
        case .noStrap: "No strap paired"
        case .noCurve: "No curve for this one"
        case .notKnown: "Not known"
        case .beingWorkedOut: "Being worked out"
        }
    }
}

/// A figure that needs more data than there was, with what there was. A count that nobody has is `nil`. Which figure is missing, and
/// from where on there is enough, the core decides.
public enum GooseNeeds: Hashable, Sendable {
    /// Minutes of clean beats.
    case hrvOfANight(minutes: Int?)
    /// Minutes of heart rate.
    case restingHeartRate(minutes: Int?)
    /// `has` is for HRV.
    case recovery(has: Bool, hasRestingHeartRate: Bool)
    /// The average, the peak and the zones. The part of the minutes that have heart rate, rounded down.
    case average(percent: Int?, of: Span)
    /// The average heart rate of a day: the hours that count.
    case day(hours: Int?, isToday: Bool)

    /// `GooseSpan` is another type, in `GooseAppState`.
    public enum Span: String, Hashable, Sendable, CaseIterable {
        case session, nap
    }
}

public struct GooseSyringe: Hashable, Sendable {
    public let name: String
    /// What it holds.
    public let milliliters: Double

    public init(name: String, milliliters: Double) {
        self.name = name
        self.milliliters = milliliters
    }

    public static let u100 = GooseSyringe(name: "U-100", milliliters: 1)
}

/// What the syringe draws, and from which vial at which strength. Only `GooseFormatter.draw` makes one, so a number of
/// units never appears without its vial and strength.
public struct GooseDraw: Hashable, Sendable {
    /// `Vial A`, or `No vial`.
    public let vial: String
    /// `5 mg/mL`
    public let strength: GooseReadout?
    /// `5 units`, or `No draw`.
    public let value: GooseReadout
    /// Under the value: `0.05 mL on U-100`, `1.2 mL, U-100 holds 1 mL`, or `No vial goes down`.
    public let line: String
    /// In a sentence: `5 units, 0.05 mL on U-100, from Vial A at 5 mg/mL`, `Vial C with no draw`, or `no vial, no draw`.
    public let sentence: String
    public let hasDraw: Bool
    /// `More than one syringe` or `Too small to draw`, with a middle mark.
    public let problem: String?
    /// The exact strength, to say which of two vials is stronger.
    fileprivate let perMilliliter: Double?

    /// Over the value: `Vial A, 5 mg/mL`.
    public var label: String { strength.map { "\(vial), \($0.text)" } ?? vial }

    /// `5 units from Vial C at 5 mg/mL`, or `No draw`: in a stack's list, and for a draw to compare with.
    public var short: String {
        guard hasDraw, let strength else { return value.text }
        return "\(value.text) from \(vial) at \(strength.text)"
    }

    /// Under the vial's name in a list of vials, when the dose is named above the list:
    /// `5 units, 0.05 mL on U-100, at 5 mg/mL`.
    public var detail: String {
        guard hasDraw, let strength else { return value.text }
        return "\(value.text), \(line), at \(strength.text)"
    }

    /// Under a vial's name where nothing else names the dose, as on the Vials page:
    /// `0.25 mg is 5 units, 0.05 mL on U-100, at 5 mg/mL`. Not for `No vial`. Pass `withStrength: false` only where the
    /// strength stands right above it, as in the strength question.
    public func detail(dose: GooseReadout?, withStrength: Bool = true) -> String {
        guard let strength else { return "Not mixed. No draw until water is added" }
        guard let dose, GooseFormatter.isRecorded(dose) else { return "\(strength.text), no dose set" }
        let at = withStrength ? ", at \(strength.text)" : ""
        return hasDraw ? "\(dose.text) is \(value.text), \(line)\(at)" : "No draw for \(dose.text)\(at)"
    }

    fileprivate init(vial: String, strength: GooseReadout?, value: GooseReadout, line: String, sentence: String, hasDraw: Bool,
                     problem: String?, perMilliliter: Double?) {
        self.vial = vial
        self.strength = strength
        self.value = value
        self.line = line
        self.sentence = sentence
        self.hasDraw = hasDraw
        self.problem = problem
        self.perMilliliter = perMilliliter
    }
}

/// One dose as the sentence above a save button names it.
public struct GooseSavedDose: Hashable, Sendable {
    public let amount: GooseReadout
    public let compound: String
    public let route: Route?
    /// The stored code. `nil` until the user picks one: a suggestion is not a record.
    public let site: String?
    /// `nil` when no vial was chosen.
    public let draw: GooseDraw?
    /// A dose already taken, on a day after the vial's last day.
    public let vialExpired: Bool

    public init(amount: GooseReadout, compound: String, route: Route?, site: String? = nil, draw: GooseDraw? = nil,
                vialExpired: Bool = false) {
        self.amount = amount
        self.compound = compound
        self.route = route
        self.site = site
        self.draw = draw
        self.vialExpired = vialExpired
    }
}

/// A vial as the sentence above "Save vial" names it.
public struct GooseSavedVial: Hashable, Sendable {
    public let name: String
    /// What the full vial holds, in `unit`.
    public let amount: Double
    public let unit: DoseUnit
    public let compound: String
    /// `nil` when it is not mixed.
    public let waterMilliliters: Double?
    /// The current step of the running program, else the dose in the vial's form.
    public let dose: GooseReadout?
    /// The draw for `dose` from this vial.
    public let draw: GooseDraw
    public let mixed: PkLocalDate?
    /// Its last day. It can be used through all of it.
    public let useBy: PkLocalDate?
    /// In `unit`.
    public let left: Double

    public init(name: String, amount: Double, unit: DoseUnit, compound: String, waterMilliliters: Double?, dose: GooseReadout?,
                draw: GooseDraw, mixed: PkLocalDate?, useBy: PkLocalDate?, left: Double) {
        self.name = name
        self.amount = amount
        self.unit = unit
        self.compound = compound
        self.waterMilliliters = waterMilliliters
        self.dose = dose
        self.draw = draw
        self.mixed = mixed
        self.useBy = useBy
        self.left = left
    }
}

/// How often a program's doses come.
public enum GooseHowOften: Hashable, Sendable {
    /// `nil` when none is stored.
    case interval(hours: Double?)
    /// 1 is Monday, 7 is Sunday. A weekly program is its one day.
    case weekdays(Set<Int>)
    /// `day` counts from 1 through the days on, then the days off. `nil` where no day is meant, as when it is saved.
    case cycle(on: Int, off: Int, day: Int? = nil)
}

/// Where a program in the list stands.
public enum GooseProgramTiming: Hashable, Sendable {
    /// `times` are minutes after midnight. `next` is the next dose.
    case running(GooseHowOften, times: [Int], next: Int64?)
    case starts(Int64)
    case paused(PkLocalDate)
}

/// One dose of a program and for how many doses it holds. `doses` is `nil` for a last step that stays.
struct GooseProgramStep: Hashable, Sendable {
    let amount: GooseReadout
    let doses: Int?

    init(amount: GooseReadout, doses: Int? = nil) {
        self.amount = amount
        self.doses = doses
    }
}

/// A program of one compound as the sentence above "Save" names it.
struct GooseSavedProgram: Hashable, Sendable {
    let compound: String
    let route: Route
    /// One when the dose is always the same.
    let steps: [GooseProgramStep]
    let often: GooseHowOften
    /// Minutes after midnight.
    let times: [Int]
    let starts: PkLocalDate
    let ends: PkLocalDate?

    init(compound: String, route: Route, steps: [GooseProgramStep], often: GooseHowOften, times: [Int],
                starts: PkLocalDate, ends: PkLocalDate?) {
        self.compound = compound
        self.route = route
        self.steps = steps
        self.often = often
        self.times = times
        self.starts = starts
        self.ends = ends
    }
}

/// One dose of a program of several compounds.
struct GooseProgramDose: Hashable, Sendable {
    let amount: GooseReadout
    let compound: String
    let route: Route

    init(amount: GooseReadout, compound: String, route: Route) {
        self.amount = amount
        self.compound = compound
        self.route = route
    }
}

/// What became of a day's doses, as the dose calendar and its key name it. The core decides which one a day gets.
public enum GooseDoseMark: String, Hashable, Sendable, CaseIterable {
    /// `takenLate`: 2 hours or more after its time, however late it was typed in.
    case taken, takenLate, partTaken, missed, skipped, planned

    public var text: String {
        switch self {
        case .taken: "Taken"
        case .takenLate: "Taken late"
        case .partTaken: "Part taken"
        case .missed: "Missed"
        case .skipped: "Skipped"
        case .planned: "Planned"
        }
    }
}

/// Where a value came from.
public enum GooseValueSource: String, Hashable, Sendable, CaseIterable {
    case strap, whoopImport, appleHealth, healthConnect, edited
}

/// The rows of Trends that nothing is compared for.
enum GooseUncomparedMetric: String, Hashable, Sendable, CaseIterable {
    case sleepDebt, sleepConsistency, daytimeStress
}

/// The units a weight and a height are typed and shown in.
public enum GooseBodyUnits: String, Hashable, Sendable, CaseIterable {
    case metric, imperial
}

public enum GooseTemperatureUnit: String, Hashable, Sendable, CaseIterable {
    case celsius, fahrenheit
}

public enum GooseFormatter {
    /// The mark for a missing value. It is shown with a `GooseMissing`, never alone.
    public static let noValue = "—"
    public static let amountNotRecorded = "Amount not recorded"
    /// A night stored as totals alone has no chart, bed time or wake time, and says why.
    public static let onlyNightTotals = "Only this night's totals were recorded."
    static let minus = "−"

    // MARK: - Dates

    /// `Tue 22 Dec`, with the year when the day is more than 183 days from `today`.
    public static func shortDate(_ day: PkLocalDate, today: PkLocalDate) -> String {
        let text = "\(weekday(day)) \(axisDate(day))"
        return abs(day.epochDay - today.epochDay) > 183 ? "\(text) \(day.components.year)" : text
    }

    /// `Tuesday 22 December 2026`
    public static func longDate(_ day: PkLocalDate) -> String {
        let date = day.components
        return "\(weekdayName(day)) \(date.day) \(monthNames[date.month - 1]) \(date.year)"
    }

    /// `Tue`
    public static func weekday(_ day: PkLocalDate) -> String { String(weekdayName(day).prefix(3)) }

    /// `22 Dec`. Under a plot only.
    public static func axisDate(_ day: PkLocalDate) -> String {
        let date = day.components
        return "\(date.day) \(monthNames[date.month - 1].prefix(3))"
    }

    /// A range of days, with no weekdays: `24 Oct to 22 Nov`, `13 to 15 Oct`, and `13 Oct` for one day. The year stands at the end
    /// when either day is more than 183 days from `today`: `13 to 15 Oct 2025`. When the days are of two years, each then has its own.
    public static func dayRange(first: PkLocalDate, last: PkLocalDate, today: PkLocalDate) -> String {
        guard first <= last else { return dayRange(first: last, last: first, today: today) }
        let from = first.components, to = last.components
        let hasYear = max(abs(first.epochDay - today.epochDay), abs(last.epochDay - today.epochDay)) > 183
        let end = axisDate(last) + (hasYear ? " \(to.year)" : "")
        if first == last { return end }
        if from.year == to.year, from.month == to.month { return "\(from.day) to \(end)" }
        return "\(axisDate(first))\(hasYear && from.year != to.year ? " \(from.year)" : "") to \(end)"
    }

    /// Several days, those in a row as a range: `13 to 15 Oct, 29 Nov and 6 Dec`.
    public static func days(_ days: [PkLocalDate], today: PkLocalDate) -> String {
        var ranges: [(first: PkLocalDate, last: PkLocalDate)] = []
        for day in Set(days).sorted() {
            if let open = ranges.last, day.epochDay == open.last.epochDay + 1 {
                ranges[ranges.count - 1].last = day
            } else {
                ranges.append((day, day))
            }
        }
        return listed(ranges.map { dayRange(first: $0.first, last: $0.last, today: today) })
    }

    /// `December 2026`
    public static func month(year: Int, month: Int) -> String {
        (1...12).contains(month) ? "\(monthNames[month - 1]) \(year)" : noValue
    }

    /// `Today`, `Yesterday`, else the weekday in full. The date line sits under it.
    public static func dayTitle(_ day: PkLocalDate, today: PkLocalDate) -> String {
        switch today.epochDay - day.epochDay {
        case 0: "Today"
        case 1: "Yesterday"
        default: weekdayName(day)
        }
    }

    // MARK: - Times

    /// `21:07`, always 24 hour.
    public static func time(_ moment: Int64, zone: PkZone) -> String {
        let clock = zone.hourMinute(atEpoch: moment)
        return time(minutesAfterMidnight: clock.hour * 60 + clock.minute)
    }

    /// `01:00:25`, for a beat, and under a live chart shorter than a few minutes.
    public static func timeWithSeconds(_ moment: Int64, zone: PkZone) -> String {
        let second = Int(PkLocalDate.floorMod(moment + Int64(zone.offsetSec(atEpoch: moment)), 60))
        return "\(time(moment, zone: zone)):\(twoDigits(second))"
    }

    /// `21:07`. Minutes outside one day wrap round.
    public static func time(minutesAfterMidnight: Int) -> String {
        let minute = Int(PkLocalDate.floorMod(Int64(minutesAfterMidnight), 1_440))
        return "\(twoDigits(minute / 60)):\(twoDigits(minute % 60))"
    }

    /// `22:18 to 06:45`
    public static func timeRange(start: Int64, end: Int64, zone: PkZone) -> String {
        "\(time(start, zone: zone)) to \(time(end, zone: zone))"
    }

    /// The times of a program, in the order of the day: `08:00, 14:00 and 20:00`. Minutes after midnight.
    public static func times(_ minutes: [Int]) -> String { listed(minutes.sorted().map { time(minutesAfterMidnight: $0) }) }

    /// The time an entry was logged at: `21:00`, or `21:00 Perth time` when it was logged at another offset than the
    /// phone's `zone` has at that moment. With no stored offset it is the phone's own time.
    public static func timeWithPlace(_ moment: Int64, loggedOffsetSec: Int?, zone: PkZone, place: String?) -> String {
        guard let loggedOffsetSec, loggedOffsetSec != zone.offsetSec(atEpoch: moment) else { return time(moment, zone: zone) }
        let logged = time(moment, zone: .fixed(offsetSec: loggedOffsetSec))
        guard let place, !place.isKotlinBlank else { return "\(logged) local time" }
        return "\(logged) \(place.kotlinTrimmed) time"
    }

    /// `Sat 19 Dec, 21:00`: a date and a time together. The date is the calendar date where the entry was logged.
    public static func dateTime(_ moment: Int64, zone: PkZone, today: PkLocalDate, loggedOffsetSec: Int? = nil,
                                place: String? = nil) -> String {
        let day = PkLocalDate(epochSec: moment, zone: loggedOffsetSec.map { PkZone.fixed(offsetSec: $0) } ?? zone)
        let clock = timeWithPlace(moment, loggedOffsetSec: loggedOffsetSec, zone: zone, place: place)
        return "\(shortDate(day, today: today)), \(clock)"
    }

    /// Under the time of an entry logged on another clock, on its own page: `18:00 on this phone`, or
    /// `Sun 20 Dec, 00:00 on this phone` when the date differs. `nil` when it was logged on this phone's clock.
    public static func onThisPhone(_ moment: Int64, loggedOffsetSec: Int?, zone: PkZone, today: PkLocalDate) -> String? {
        guard let loggedOffsetSec, loggedOffsetSec != zone.offsetSec(atEpoch: moment) else { return nil }
        let sameDate = PkLocalDate(epochSec: moment, zone: .fixed(offsetSec: loggedOffsetSec)) == PkLocalDate(epochSec: moment, zone: zone)
        return (sameDate ? time(moment, zone: zone) : dateTime(moment, zone: zone, today: today)) + " on this phone"
    }

    /// When data was last saved on the phone: `Synced 20:40`, `Synced Mon 21 Dec`, `Not synced yet`. A day runs from
    /// 04:00 to 04:00.
    public static func synced(_ moment: Int64?, now: Int64, zone: PkZone) -> String {
        guard let moment else { return "Not synced yet" }
        let day = DoseDueSlots.logicalDay(nowSec: moment, zone: zone)
        let today = DoseDueSlots.logicalDay(nowSec: now, zone: zone)
        return "Synced " + (day == today ? time(moment, zone: zone) : shortDate(day, today: today))
    }

    // MARK: - Lengths of time

    /// `7h 40m`, `8h`, `40 min`. The `m` only ever follows an `h`: alone it reads as metres.
    public static func duration(minutes: Double) -> GooseReadout {
        guard minutes.isFinite else { return dash }
        let total = abs(minutes).rounded(.toNearestOrAwayFromZero).kotlinToLong
        let sign = minutes < 0 && total > 0 ? minus : ""
        let hours = total / 60, rest = total % 60
        if hours == 0 { return readout(sign + String(rest), "min") }
        var parts = [GooseReadoutPart(number: sign + grouped(String(hours)), unit: "h", spaced: false)]
        if rest > 0 { parts.append(GooseReadoutPart(number: String(rest), unit: "m", spaced: false)) }
        return GooseReadout(parts: parts)
    }

    /// The parts of one whole, such as the zones of a session or the stages of a night, so that their minutes add up to
    /// it. Each part is rounded down, and the missing minutes go one by one to the parts that lost the most, the larger
    /// first. A part that comes to 0 but had some time reads `under 1 min`.
    public static func minutesOfWhole(seconds: [Int]) -> [GooseReadout] {
        let parts = seconds.map { max(0, $0) }
        var minutes = parts.map { $0 / 60 }
        let missing = (parts.reduce(0, +) + 30) / 60 - minutes.reduce(0, +)
        let order = parts.indices.sorted { a, b in
            let lostA = parts[a] % 60, lostB = parts[b] % 60
            if lostA != lostB { return lostA > lostB }
            return parts[a] == parts[b] ? a < b : parts[a] > parts[b]
        }
        for index in order.prefix(missing) { minutes[index] += 1 }
        return parts.indices.map { index in
            minutes[index] == 0 && parts[index] > 0 ? readout("under 1", "min") : duration(minutes: Double(minutes[index]))
        }
    }

    /// `5.5 h`, and in days from 48 hours: `7 days`.
    public static func halfLife(hours: Double) -> GooseReadout {
        guard hours.isFinite, hours > 0 else { return dash }
        if hours < 48 { return readout(grouped(javaFormatTrimmed(hours, 2)), "h") }
        return readout(grouped(javaFormatTrimmed(hours / 24, 1)), "days")
    }

    /// `21 days ago`, by the calendar.
    public static func ago(_ day: PkLocalDate, today: PkLocalDate) -> String {
        let days = day.epochDay - today.epochDay
        return days == 0 ? "today" : relative(days.magnitude, "day", ahead: days > 0)
    }

    /// `5 minutes ago`, `3 hours ago`, `2 days ago`, each to the nearest one.
    public static func ago(_ moment: Int64, now: Int64) -> String { relative(moment, now: now) }

    /// `in 45 minutes`, `in 4 hours`, `in 3 days`, each to the nearest one.
    public static func within(_ moment: Int64, now: Int64) -> String { relative(moment, now: now) }

    /// `9 more minutes`
    public static func remaining(minutes: Int) -> String {
        let left = max(0, minutes)
        return "\(grouped(String(left))) more \(left == 1 ? "minute" : "minutes")"
    }

    // MARK: - Amounts

    /// The digits a number field takes at most, those before and after the point together.
    public static let mostDigits = 12

    /// Under a number field that refused a change: `12 digits at most`.
    public static let tooManyDigits = "\(mostDigits) digits at most"

    /// Whether a number field takes this change: `typed` in the place of `before`. It refuses one that has too many digits, and more
    /// than there were, so a longer number from a file can still be made shorter.
    public static func takesDigits(_ typed: String, before: String) -> Bool { takes(typed, before: before, most: mostDigits) }

    private static func takes(_ typed: String, before: String, most: Int) -> Bool {
        digitsTyped(typed) <= max(most, digitsTyped(before))
    }

    /// The digits 0 to 9 in a text. What is no digit does not count.
    private static func digitsTyped(_ text: String) -> Int { text.utf8.filter { (0x30...0x39).contains($0) }.count }

    // MARK: - Barcodes

    /// The digits a barcode field takes at most. A barcode is a name made of digits, and not a number.
    public static let mostBarcodeDigits = 14

    /// Under a barcode field that refused a change: `14 digits at most`.
    public static let tooManyBarcodeDigits = "\(mostBarcodeDigits) digits at most"

    /// Whether a barcode field takes this change, typed or scanned: `typed` in the place of `before`. As `takesDigits`, with 14.
    public static func takesBarcode(_ typed: String, before: String) -> Bool { takes(typed, before: before, most: mostBarcodeDigits) }

    /// Whether these digits can be a whole barcode: 8, 12, 13 or 14 of them. A search waits for it, because the first 8 digits of 13
    /// can be another food.
    static func isWholeBarcode(_ digits: String) -> Bool { [8, 12, 13, 14].contains(digitsTyped(digits)) }

    // MARK: - What an amount reads

    /// A dose with the digits the user typed: `0.125 mg`. Never rounded or converted, unless it has more digits than a field takes. A typed comma is a decimal point,
    /// as in the amount fields.
    public static func amount(typed: String?, unit: DoseUnit?) -> GooseReadout {
        guard let unit, let text = typed?.kotlinTrimmed, !text.isEmpty else { return notRecorded }
        let pieces = text.replacingComma.split(separator: ".", omittingEmptySubsequences: false)
        guard pieces.count <= 2, pieces.contains(where: { !$0.isEmpty }),
              pieces.allSatisfy({ $0.utf8.allSatisfy { (0x30...0x39).contains($0) } }) else { return dash }
        let whole = String(pieces[0].drop { $0 == "0" })
        let fraction = pieces.count == 2 ? String(pieces[1]).kotlinTrimEnd("0") : ""
        return amount(digits: (whole.isEmpty ? "0" : whole) + (fraction.isEmpty ? "" : "." + fraction), unit)
    }

    /// A stored dose, in the unit it was typed in. Up to `mostDigits` it stands as typed, with what arithmetic left on it
    /// cleared: 0.1 and 0.2 are `0.3 mg`. More digits only a file can bring, such as a third of a milligram: `0.333333 mg rounded`.
    /// It never has more than 12: `under 0.000000000001 mg`, `over 999,999,999,999 mg`.
    /// For what is left in a vial use `amountLeft`, which also rounds down.
    public static func amount(_ number: Double?, unit: DoseUnit?) -> GooseReadout {
        guard let unit, let number else { return notRecorded }
        guard number.isFinite, number >= 0 else { return dash }
        return amount(digits: asTyped(number), unit)
    }

    private static func amount(digits: String, _ unit: DoseUnit) -> GooseReadout {
        if digitCount(digits) <= mostDigits { return readout(grouped(digits), unit.symbol) }
        if digits.hasPrefix("0." + String(repeating: "0", count: mostDigits)) { return readout("under \(smallestAmount)", unit.symbol) }
        // Six figures of 999,999,999,998.5 are 13 digits, so there the whole number stands.
        let shown = [6, mostDigits].map { inFigures(digits, $0, decimals: mostDigits) }
            .first { text in text.prefix { $0 != "." }.count <= mostDigits }
        guard let shown else { return readout("over \(largestAmount)", unit.symbol) }
        return readout(grouped(shown), "\(unit.symbol) rounded")
    }

    /// The smallest amount that is shown, and the smallest a field takes: `0.000000000001`. One under it reads `under` this, so an
    /// amount that is there never reads as zero.
    private static let smallestAmount = "0." + String(repeating: "0", count: mostDigits - 1) + "1"

    /// The largest: `999,999,999,999`. One with a digit more before the point reads `over` this.
    private static let largestAmount = grouped(String(repeating: "9", count: mostDigits))

    /// The digits before and after the point. A single zero before it is none: a field takes `.5` as well.
    private static func digitCount(_ digits: String) -> Int {
        digits.filter { $0 != "." }.count - (digits.hasPrefix("0.") ? 1 : 0)
    }

    /// The digits of a number with `count` figures at most, and `decimals` at most if there is a limit, a half going up. It is
    /// rounded once. Zeros before the first figure are none.
    private static func inFigures(_ digits: String, _ count: Int, decimals: Int? = nil) -> String {
        let pieces = digits.split(separator: ".").map { Array($0) }
        var figures = (pieces[0] + (pieces.count > 1 ? pieces[1] : [])).map { $0.wholeNumberValue ?? 0 }
        var point = pieces[0].count
        guard let first = figures.firstIndex(where: { $0 > 0 }) else { return digits }
        var index = min(first + count, decimals.map { point + $0 } ?? figures.count)
        guard figures.count > index else { return digits }
        let goesUp = figures[index] >= 5
        figures = figures[..<index] + Array(repeating: 0, count: max(0, point - index))
        while goesUp, index > 0 {
            index -= 1
            figures[index] = (figures[index] + 1) % 10
            if figures[index] > 0 { break }
        }
        if goesUp, figures[index] == 0 {
            figures.insert(1, at: 0)
            point += 1
        }
        let whole = figures[..<point].map { String($0) }.joined()
        let fraction = figures[point...].map { String($0) }.joined().kotlinTrimEnd("0")
        return fraction.isEmpty ? whole : "\(whole).\(fraction)"
    }

    /// A step of the ruler, on its two buttons: `+25 mg`, `−0.05 mg`, `+5 min`. Never rounded. The unit is text, because the
    /// ruler also moves minutes, energy and food.
    public static func step(_ number: Double, unit: String) -> GooseReadout {
        guard number.isFinite else { return dash }
        return readout((number < 0 ? minus : number > 0 ? "+" : "") + grouped(asTyped(number)), unit)
    }

    /// A dose with its compound, amount first: `120 mg Caffeine`, or `BPC-157, amount not recorded`. That it is rounded is said at
    /// the end: `0.333333 mg Caffeine, rounded`. Where a sentence goes on after it, it is `closed`.
    public static func dose(_ amount: GooseReadout, compound: String) -> String {
        guard isRecorded(amount) else { return "\(compound), amount not recorded" }
        guard amount.text.hasSuffix(" rounded") else { return "\(amount.text) \(compound)" }
        return "\(amount.text.dropLast(" rounded".count)) \(compound), rounded"
    }

    /// A comma that opened inside a name closes before the sentence goes on: `BPC-157, amount not recorded, is due again`.
    static func closed(_ name: String) -> String { name + (name.contains(", ") ? "," : "") }

    /// What to draw. `vial` is the vial's name as shown, `strength` what one mL holds, in mg or, for a vial in IU, in IU.
    /// Without a vial, a strength or an amount there is no draw. `units` and `milliliters` are one draw as the core gives it, and
    /// `drawn` shows both.
    public static func draw(units: Double?, milliliters: Double?, vial: String?, strength: Double?,
                            strengthUnit: DoseUnit = .mg, syringe: GooseSyringe = .u100) -> GooseDraw {
        let stated = vialStrength(strength, strengthUnit)
        guard let vial, let shownStrength = stated, let units, let milliliters, units.isFinite, milliliters.isFinite,
              units > 0, milliliters > 0 else {
            return GooseDraw(vial: vial ?? "No vial", strength: vial == nil ? nil : stated, value: readout("No draw", nil),
                             line: "No vial goes down", sentence: vial.map { "\($0) with no draw" } ?? "no vial, no draw",
                             hasDraw: false, problem: nil, perMilliliter: stated == nil ? nil : strength)
        }
        let shown = drawn(units)
        let value = readout(shown.units, (shown.units == "1" ? "unit" : "units") + (shown.isRounded ? " rounded" : ""))
        let tooMuch = shown.milliliters > syringe.milliliters
        let line = tooMuch
            ? "\(shown.volume) mL, \(syringe.name) holds \(javaFormatTrimmed(syringe.milliliters, 2)) mL"
            : "\(shown.volume) mL on \(syringe.name)"
        return GooseDraw(vial: vial, strength: shownStrength, value: value, line: line,
                         sentence: "\(value.text), \(line), from \(vial) at \(shownStrength.text)", hasDraw: true,
                         problem: tooMuch ? "More than one syringe" : shown.isTooSmall ? "Too small to draw" : nil,
                         perMilliliter: strength)
    }

    /// The vial changed: `Now 10 units from Vial E at 2.5 mg/mL, was 5 units from Vial C at 5 mg/mL. The dose is still
    /// 250 µg`, or `No draw now, was …`. `was` is the last draw the sheet showed. `nil` when there was none, and when the
    /// vial and the draw are the same.
    public static func drawChanged(was: GooseDraw, now: GooseDraw, dose: GooseReadout? = nil) -> String? {
        guard was.hasDraw, was.short != now.short else { return nil }
        let line = "\(now.hasDraw ? "Now \(now.short)" : "No draw now"), was \(was.short)"
        guard let dose, isRecorded(dose) else { return line }
        return "\(line). The dose is still \(dose.text)"
    }

    /// `From Vial A, 0.5 mg is 10 units, 0.1 mL on U-100, at 5 mg/mL`. `nil` without a dose or a draw.
    static func drawFrom(_ draw: GooseDraw, dose: GooseReadout?) -> String? {
        guard draw.hasDraw, let dose, isRecorded(dose) else { return nil }
        return "From \(draw.vial), \(draw.detail(dose: dose))"
    }

    /// `4 doses left, use by Sun 17 Jan`, `7 doses left, then empty`, or `Expired, use by Mon 14 Dec`. Pass `useBy`, the
    /// vial's last day, when it is what limits the count or is over, and nothing when the amount is the limit. `today` is
    /// the day that began at 04:00.
    public static func dosesLeft(_ doses: Int, useBy: PkLocalDate?, today: PkLocalDate) -> String {
        let count = "\(grouped(String(max(0, doses)))) \(doses == 1 ? "dose" : "doses") left"
        if let useBy { return "\(useBy < today ? "Expired" : count), use by \(shortDate(useBy, today: today))" }
        return doses > 0 ? "\(count), then empty" : count
    }

    /// The sentence above a save button, one line for each dose: amount, compound, route, site, draw from vial. What is
    /// missing is said. Doses that share a route and have an amount, no site and no draw are named together. The time is
    /// said once: at the end of a single line, else on a last line of its own. `takenAt` is `nil` for now.
    public static func savedSentence(_ doses: [GooseSavedDose], takenAt: Int64?, zone: PkZone, today: PkLocalDate,
                                     loggedOffsetSec: Int? = nil, place: String? = nil) -> [String] {
        let when = takenAt.map { doseDateTime($0, zone: zone, today: today, loggedOffsetSec: loggedOffsetSec, place: place) } ?? "now"
        var lines: [String] = []
        var named: Set<Route> = []
        for dose in doses {
            guard let route = dose.route, isPlain(dose) else {
                lines.append(saved(dose))
                continue
            }
            if named.insert(route).inserted {
                let alike = doses.filter { isPlain($0) && $0.route == route }
                lines.append(together(alike.map { GooseFormatter.dose($0.amount, compound: $0.compound) }, route: route))
            }
        }
        if lines.count == 1 { return ["\(lines[0]), \(when)"] }
        if lines.count > 1 { lines.append("\(doses.count == 2 ? "Both" : "All \(doses.count)") taken \(when)") }
        return lines
    }

    /// The three lines above "Save vial": what it was mixed from, one dose with its draw, then its last day and what is
    /// left. The full amount and what is left never share a line. What is missing is said. `today` is the day that began at
    /// 04:00: the vial has expired once that is later than its last day.
    public static func savedVial(_ vial: GooseSavedVial, today: PkLocalDate) -> [String] {
        let contents = dose(amount(vial.amount, unit: vial.unit), compound: vial.compound)
        let first: String
        if let water = vial.waterMilliliters {
            let date = vial.mixed.map { "\(shortDate($0, today: today)) " } ?? ""
            first = "\(vial.name), mixed \(date)from \(closed(contents)) and \(amount(water, unit: .ml).text) water"
                + (vial.mixed == nil ? ", date not recorded" : "")
        } else {
            first = "\(vial.name), \(contents), not mixed"
        }
        var last: [String] = []
        if let useBy = vial.useBy {
            last.append("Use by \(shortDate(useBy, today: today))" + (useBy < today ? ", expired" : ""))
        } else if vial.waterMilliliters != nil {
            last.append("No use-by date")
        }
        last.append(vial.left.isFinite ? "\(amountLeft(vial.left, unit: vial.unit).text) left"
                                       : last.isEmpty ? "Amount left not recorded" : "amount left not recorded")
        // The first line has said that it is not mixed.
        let draw = vial.draw.strength == nil ? "No draw until water is added" : vial.draw.detail(dose: vial.dose)
        return [first, draw, last.joined(separator: ", ")]
    }

    /// The recorded balance distinguishes same-name lots. Keep the digits that read back to that lot's balance.
    /// The availability and shortage readouts below keep their paired rounding rules.
    public static func vialBalance(_ number: Double, unit: DoseUnit) -> GooseReadout {
        guard number.isFinite, number >= 0 else { return dash }
        let digits = asTyped(number, within: 0)
        let tiny = digits.hasPrefix("0." + String(repeating: "0", count: mostDigits))
        return readout(tiny ? "under \(smallestAmount)" : grouped(digits), unit.symbol)
    }

    /// What is left in a vial, alone: `9.75 mg`. Rounded down, so that it never promises a dose that does not fit. Never
    /// use `amount` for it: that does not round down. Pass `typed`, the unit the user typed the dose in, where the two stand
    /// side by side: 0.25 mg is then `250 µg`. IU and mL are never turned into a mass.
    public static func amountLeft(_ number: Double, unit: DoseUnit, typed: DoseUnit? = nil) -> GooseReadout {
        guard number.isFinite else { return dash }
        let shown = typed?.family == unit.family ? typed ?? unit : unit
        return readout(grouped(cut(converted(number, unit, shown), up: false)), shown.symbol)
    }

    /// `50 µg more than is left`, in the unit the dose was typed in. With what `amountLeft` shows for the same vial it adds up
    /// to the dose. `nil` when the dose fits, or the two units cannot be compared.
    public static func moreThanLeft(dose: Double, unit: DoseUnit, left: Double, leftUnit: DoseUnit) -> String? {
        guard dose.isFinite, left.isFinite, unit.family == leftUnit.family else { return nil }
        let exact = converted(left, leftUnit, unit)
        guard dose - exact > 1e-9, let shown = Double(cut(exact, up: false)) else { return nil }
        return "\(grouped(cut(dose - shown, up: true))) \(unit.symbol) more than is left"
    }

    /// The least amount a field accepts, alone: `3.25 mg`. Rounded up, so that the number shown is one it takes.
    public static func leastAmount(_ number: Double, unit: DoseUnit) -> GooseReadout {
        number.isFinite ? readout(grouped(cut(number, up: true)), unit.symbol) : dash
    }

    /// A vial's strength, alone: `5 mg/mL`. The dash while there is none.
    public static func strength(_ number: Double?, unit: DoseUnit = .mg) -> GooseReadout { vialStrength(number, unit) ?? dash }

    // MARK: - Programs

    /// `Every 36 hours`, `Every 3 days and 12 hours`, `Every 4h 30m`, for any interval, to the minute.
    public static func interval(hours: Double?) -> String {
        guard let minutes = wholeMinutes(hours) else { return "Interval not recorded" }
        let days = minutes / 1_440, rest = minutes % 1_440
        if rest == 0 { return "Every " + (days % 7 == 0 ? each(days / 7, "week") : each(days, "day")) }
        if days >= 2 {
            return "Every \(counted(days, "day")) and " + (rest % 60 == 0 ? counted(rest / 60, "hour") : duration(minutes: Double(rest)).text)
        }
        return "Every " + (minutes % 60 == 0 ? each(minutes / 60, "hour") : duration(minutes: Double(minutes)).text)
    }

    /// The same inside a line, with a small letter: `every 36 hours`, `Saturdays`, `Mon to Sat`, `Mon, Wed and Fri`,
    /// `day 1 of 5 on`, `5 days on, 2 off`.
    public static func howOften(_ often: GooseHowOften) -> String {
        switch often {
        case .interval(let hours):
            let text = interval(hours: hours)
            return text.prefix(1).lowercased() + text.dropFirst()
        case .weekdays(let chosen):
            let days = chosen.filter { (1...7).contains($0) }.sorted()
            guard let first = days.first, let last = days.last else { return "days not recorded" }
            if days.count == 7 { return "every day" }
            if days.count == 1 { return "\(weekdayNames[first - 1])s" }
            let names = days.map { String(weekdayNames[$0 - 1].prefix(3)) }
            return days.count > 2 && last - first == days.count - 1 ? "\(names[0]) to \(names[names.count - 1])" : listed(names)
        case .cycle(let on, let off, let day):
            guard let day else { return "\(counted(Int64(on), "day")) on, \(off) off" }
            return day <= on ? "day \(day) of \(on) on" : "day \(day - on) of \(off) off"
        }
    }

    /// A program's line in the list. It always gives the dose first: `250 µg every 36 hours, next Thu 24 Dec, 09:30`,
    /// `250 µg every 2 days, 21:30`, `2 compounds, Mon to Sat, 07:30`, `2 mg, starts Wed 23 Dec, 22:30`. `what` is the text
    /// of the dose, or `compounds(…)`. An interval of whole days under 2 weeks and chosen weekdays have a fixed time; any
    /// other gives the next dose.
    public static func programRow(_ what: String, _ timing: GooseProgramTiming, zone: PkZone, today: PkLocalDate) -> String {
        switch timing {
        case .starts(let moment): return "\(what), starts \(dateTime(moment, zone: zone, today: today))"
        case .paused(let day): return "\(what), paused \(shortDate(day, today: today))"
        case .running(let often, let times, let next):
            let words = whenTaken(often, times: times, next: next, zone: zone, today: today)
            return what + (words.hasPrefix("every ") ? " " : ", ") + words
        }
    }

    /// The same without the dose, in a titration's row, where the step has named it: `Saturdays, 21:00`, `Every 36 hours, next
    /// Thu 24 Dec, 09:30`.
    public static func programWhen(_ often: GooseHowOften, times: [Int], next: Int64?, zone: PkZone, today: PkLocalDate) -> String {
        capitalised(whenTaken(often, times: times, next: next, zone: zone, today: today))
    }

    /// `every 2 days, 21:30`, or `every 36 hours, next at 21:30` for one with no fixed time.
    private static func whenTaken(_ often: GooseHowOften, times: [Int], next: Int64?, zone: PkZone, today: PkLocalDate) -> String {
        let words = howOften(often)
        let fixed: Bool
        switch often {
        case .interval(let hours): fixed = wholeMinutes(hours).map { $0 % 1_440 == 0 && $0 < 14 * 1_440 } ?? false
        case .weekdays: fixed = true
        case .cycle: fixed = false
        }
        if fixed, !times.isEmpty { return "\(words), \(GooseFormatter.times(times))" }
        guard let next else { return words }
        return "\(words), \(nextDose(next, zone: zone, today: today))"
    }

    static func capitalised(_ text: String) -> String { text.prefix(1).uppercased() + text.dropFirst() }

    /// `next at 21:30`, or `next Sat 26 Dec, 21:00` on another day.
    static func nextDose(_ moment: Int64, zone: PkZone, today: PkLocalDate) -> String {
        PkLocalDate(epochSec: moment, zone: zone) == today
            ? "next at \(time(moment, zone: zone))"
            : "next \(dateTime(moment, zone: zone, today: today))"
    }

    /// `2 compounds`, for a program of several.
    public static func compounds(_ count: Int) -> String { counted(Int64(count), "compound") }

    /// `3 rest or sick days left out`, beside a comparison that left them out; `nil` when none were. The core counts them.
    public static func restOrSickLeftOut(_ count: Int) -> String? {
        count > 0 ? "\(counted(Int64(count), "rest or sick day")) left out" : nil
    }

    /// `3 of them rest or sick days`, after a count of gap nights that holds them; `nil` when it holds none.
    public static func restOrSickAmong(_ count: Int) -> String? {
        count > 0 ? "\(count) of them \(count == 1 ? "a rest or sick day" : "rest or sick days")" : nil
    }

    /// Where a comparison with `against` would stand, when the days it leaves out could not be read.
    public static func comparisonNotLoaded(against: String) -> String { "\(against): \(GooseMissing.notLoaded.text.lowercased())" }

    /// What to enter before there is a Healthspan age; `missing` is the core's `birthDate`, `sex` or both. Nil for none.
    public static func enterDetails(_ missing: [String]) -> String? {
        missing.isEmpty ? nil : "Add your \(listed(missing.map { $0 == "birthDate" ? "date of birth" : $0 }))"
    }

    /// Why `control` has no night to compare with. `nights` is the core's count up to this one.
    public static func noNightBefore(nights: Int, control: String) -> String {
        nights >= 2 ? "No sleep found the night before." : "\(counted(Int64(nights), "night")) recorded. \(control) needs 2."
    }

    /// A year alone, with no comma: `1996`.
    public static func year(_ year: Int) -> String { (year < 0 ? minus : "") + String(year.magnitude) }

    /// `30 years`, `1 year`
    public static func years(_ count: Int) -> GooseReadout { readout(whole(Int64(count)), count.magnitude == 1 ? "year" : "years") }

    /// Beside the charge: `12 days est.`, `1 day est.`, and under a day `18 h est.` Rounded down, so it never promises more.
    public static func batteryLasts(hours: Double) -> GooseReadout {
        guard hours.isFinite, hours >= 0 else { return dash }
        let whole = Int64(min(hours, 1e9).rounded(.down)), days = whole / 24
        return days > 0 ? readout(grouped(String(days)), days == 1 ? "day est." : "days est.") : readout(String(whole), "h est.")
    }

    /// The age Healthspan works out from a week: `34.2 years`
    public static func healthspanAge(_ years: Double) -> GooseReadout { measured(years, 1, "years") }

    /// The place in a time zone's name: `Perth`, `Buenos Aires`. `nil` for a zone that has none, such as `UTC` or one that is
    /// only an offset. Its row is then left out.
    public static func place(zone id: String) -> String? {
        let parts = id.split(separator: "/")
        guard parts.count > 1, parts[0] != "Etc" else { return nil }
        return String(parts[parts.count - 1].map { $0 == "_" ? " " : $0 })
    }

    /// Under the version: `Build 41`.
    public static func build(_ number: String) -> String { "Build \(number)" }

    /// The paragraphs of a licence. Its file breaks lines at about 80 characters, which is wider than a phone. A line that only
    /// goes on there is joined to the one before it, so the page wraps it. Every other line break stays, and no word changes.
    /// Every line end that Unicode knows counts, and a Windows one is one.
    public static func licenceParagraphs(_ text: String) -> [String] {
        // A line at least this long was broken because it was full.
        let full = 60
        var out: [String] = []
        var last: String?
        for line in text.split(omittingEmptySubsequences: false, whereSeparator: \.isNewline) {
            let words = String(line).kotlinTrimmed
            if words.isEmpty {
                last = nil
                continue
            }
            if let before = last {
                let goesOn = before.unicodeScalars.count >= full && !words.hasPrefix("- ")
                out[out.count - 1] += (goesOn ? " " : "\n") + words
            } else {
                out.append(words)
            }
            last = words
        }
        return out
    }

    /// In the key of a plot, for the lines of a scale whose numbers do not stand in the plot: `Lines at 50% and 70%`. One entry for
    /// all of them, in the order given. Empty with none.
    public static func linesAt(_ values: [GooseReadout]) -> String {
        values.isEmpty ? "" : "\(values.count == 1 ? "Line" : "Lines") at \(listed(values.map { $0.text }))"
    }

    /// Under a plot of levels, the compounds it does not draw: `Not in this plot: Semaglutide (SC Weekly) and L-Theanine`. The
    /// names stand in the order given. From four on it is the first two and a number, `Not in this plot: Semaglutide (SC
    /// Weekly), L-Theanine and 8 more`, so that the line stays short. Empty with no names.
    public static func notInPlot(_ names: [String]) -> String {
        guard !names.isEmpty else { return "" }
        let shown = names.count > 3 ? names.prefix(2) + ["\(grouped(String(names.count - 2))) more"] : names
        return "Not in this plot: \(listed(shown))"
    }

    /// Under the first eight rows of a list: `Show 6 more`.
    public static func showMore(_ count: Int) -> String { "Show \(grouped(String(count))) more" }

    /// A night in a plot of the nights around a dose. 0 is the first night after it: `Night of the dose`, `1 night before`,
    /// `2 nights after`.
    public static func nightFromDose(_ night: Int) -> String {
        if night == 0 { return "Night of the dose" }
        let nights = night.magnitude == 1 ? "night" : "nights"
        return "\(grouped(String(night.magnitude))) \(nights) \(night < 0 ? "before" : "after")"
    }

    /// The sentence above "Save" for a program of one compound: what, how much, which way, how often, at what time, then its
    /// start and its end. Steps have a line of their own: `0.25 mg for 8 doses, then 0.5 mg for 8 doses, then 1 mg`.
    static func savedProgram(_ program: GooseSavedProgram, today: PkLocalDate) -> [String] {
        let steps = program.steps
        let what = steps.count == 1 ? dose(steps[0].amount, compound: program.compound) : program.compound
        let when = schedule(program.often, program.times, starts: program.starts, ends: program.ends, today: today)
        let line = "\(what), \(inSentence(program.route)), \(when)"
        guard steps.count > 1 else { return [line] }
        return [line, steps.map { step in
            step.amount.text + (step.doses.map { " for \(counted(Int64($0), "dose"))" } ?? "")
        }.joined(separator: ", then ")]
    }

    /// The same for a program of several compounds: its name, then the doses, then when. Doses that share a route are named
    /// together, and `Mon to Sat, 07:30, from Mon 23 Nov, no end` is the last line.
    static func savedProgram(name: String, doses: [GooseProgramDose], often: GooseHowOften, times: [Int], starts: PkLocalDate,
                                    ends: PkLocalDate?, today: PkLocalDate) -> [String] {
        var lines = [name]
        var named: Set<Route> = []
        for one in doses {
            if !isRecorded(one.amount) {
                lines.append(together([dose(one.amount, compound: one.compound)], route: one.route))
            } else if named.insert(one.route).inserted {
                let alike = doses.filter { isRecorded($0.amount) && $0.route == one.route }
                lines.append(together(alike.map { dose($0.amount, compound: $0.compound) }, route: one.route))
            }
        }
        lines.append(capitalised(schedule(often, times, starts: starts, ends: ends, today: today)))
        return lines
    }

    /// `every 2 days, 21:30, from Wed 23 Dec, no end`
    private static func schedule(_ often: GooseHowOften, _ minutes: [Int], starts: PkLocalDate, ends: PkLocalDate?,
                                 today: PkLocalDate) -> String {
        var parts = [howOften(often)]
        var start = "from \(shortDate(starts, today: today))"
        if !minutes.isEmpty {
            // Without whole days there is no fixed time, only that of the first dose.
            if case .interval(let hours) = often, !isWholeDays(hours) {
                start += ", \(times(minutes))"
            } else {
                parts.append(times(minutes))
            }
        }
        parts.append(start + (ends.map { " to \(shortDate($0, today: today))" } ?? ", no end"))
        return parts.joined(separator: ", ")
    }

    /// A snoozed dose has one form: `Due since 21:00, snoozed until 21:45`. This one is for the line under the title of a due
    /// card, when it is true of every dose on it.
    static func cardSnoozed(dueSince: Int64, until: Int64, zone: PkZone) -> String {
        "Due since \(time(dueSince, zone: zone)), snoozed until \(time(until, zone: zone))"
    }

    /// The same words, in the row of one snoozed dose when others on the card are not.
    public static func doseSnoozed(due: Int64, until: Int64, zone: PkZone) -> String {
        cardSnoozed(dueSince: due, until: until, zone: zone)
    }

    // MARK: - A vial's strength

    /// Under the two fields that make the strength: `10 mg in 2 mL is 5 mg/mL`. `nil` until both are above 0.
    public static func mixedStrength(_ number: Double?, unit: DoseUnit, waterMilliliters: Double?) -> String? {
        guard let number, let waterMilliliters, number > 0, waterMilliliters > 0,
              let strength = vialStrength(number / waterMilliliters, unit) else { return nil }
        return "\(amount(number, unit: unit).text) in \(amount(waterMilliliters, unit: .ml).text) is \(strength.text)"
    }

    /// A saved vial whose strength changed: `Vial A is now 4 mg/mL, was 5. From it, 0.25 mg is 6.3 units rounded, was 5`.
    /// `nil` when it did not, or there was none before. Both draws are for `dose`. Without a dose only the strength is said, as
    /// in the notice after Save. After "was" only what is the same is left out, so another unit and a rounded number are
    /// named: `was 5 mg/mL`, `was 8.3 rounded`.
    public static func strengthChanged(was: GooseDraw, now: GooseDraw, dose: GooseReadout? = nil) -> String? {
        guard let before = was.strength else { return nil }
        guard let after = now.strength else { return drawChanged(was: was, now: now, dose: dose) }
        guard after != before else { return nil }
        let old = before.parts[0].unit == after.parts[0].unit ? before.parts[0].number : before.text
        let line = "\(now.vial) is now \(after.text), was \(old)"
        guard let dose, isRecorded(dose), was.value != now.value else { return line }
        guard now.hasDraw else { return "\(line). No draw for \(dose.text), was \(was.value.text)" }
        let sentence = "\(line). From it, \(dose.text) is \(now.value.text)"
        guard was.hasDraw else { return sentence }
        let rounded = was.value.text.hasSuffix(" rounded") ? " rounded" : ""
        return "\(sentence), was \(was.value.parts[0].number)\(rounded)"
    }

    /// A new vial beside the last one of its compound: `From Vial E, 250 µg is 10 units, 0.1 mL on U-100, at 2.5 mg/mL. Vial C
    /// is stronger, at 5 mg/mL`. It never gives the units of the other vial: under a new vial they would be read as its own.
    /// `nil` when the strength is the same. Without a dose only the second sentence is said.
    public static func strengthDiffers(last: GooseDraw, now: GooseDraw, dose: GooseReadout? = nil) -> String? {
        guard let before = last.strength, let after = now.strength, after != before else { return nil }
        var other = "\(last.vial) is at \(before.text)"
        if before.parts[0].unit == after.parts[0].unit, let old = last.perMilliliter, let new = now.perMilliliter {
            other = "\(last.vial) is \(old > new ? "stronger" : "weaker"), at \(before.text)"
        }
        return drawFrom(now, dose: dose).map { "\($0). \(other)" } ?? other
    }

    /// The question before a strength far from the last one is saved: `0.5 mg/mL is 10 times weaker than before`, or
    /// `than Vial B`. The form decides when to ask.
    public static func strengthQuestion(now: Double, was: Double, unit: DoseUnit, vial: String?) -> String? {
        guard let shown = vialStrength(now, unit), was.isFinite, was > 0, now != was else { return nil }
        let times = now < was ? was / now : now / was
        return "\(shown.text) is \(grouped(javaFormatTrimmed(times, 1))) times \(now < was ? "weaker" : "stronger") than \(vial ?? "before")"
    }

    /// The question when the amount typed is what is left: `Did the full vial hold 4 mg?`
    public static func fullVialQuestion(amount: GooseReadout) -> String { "Did the full vial hold \(amount.text)?" }

    /// The error for a full amount that cannot be true: `3.25 mg was already drawn from this vial`. Rounded up, so that the
    /// number shown is one the field accepts.
    public static func alreadyDrawn(_ number: Double, unit: DoseUnit) -> String {
        "\(leastAmount(number, unit: unit).text) was already drawn from this vial"
    }

    /// The estimated amount in the body: `0.35 mg est.`. It starts in `unit`, the unit of the compound's doses, and steps
    /// down when the number is under 0.01: 0.0042 mg is `4.2 µg est.`. So take the number and the unit from the same
    /// readout. Pass `estimated: false` only inside a plot whose unit label says `est.`
    public static func level(_ number: Double, unit: DoseUnit, estimated: Bool = true) -> GooseReadout {
        guard number.isFinite else { return dash }
        let shown = levelUnit(number, unit: unit)
        return readout(levelNumber(converted(number, unit, shown)), shown.symbol + (estimated ? " est." : ""))
    }

    /// `0.36 to 0.4 mg est.`: one unit, the one the higher end takes. When both ends read the same it is `83 mg est.` Pass
    /// `estimated: false` only inside a plot whose unit label says `est.`
    public static func levelRange(low: Double, high: Double, unit: DoseUnit, estimated: Bool = true) -> GooseReadout {
        guard low.isFinite, high.isFinite else { return dash }
        let shown = levelUnit(high, unit: unit)
        let lowest = levelNumber(converted(low, unit, shown)), highest = levelNumber(converted(high, unit, shown))
        return readout(lowest == highest ? highest : "\(lowest) to \(highest)", shown.symbol + (estimated ? " est." : ""))
    }

    /// The unit a level is shown in: `unit`, or the next one down for as long as the number is under 0.01. A plot takes
    /// the one of its highest value for its whole scale. IU and mL have no smaller unit.
    public static func levelUnit(_ number: Double, unit: DoseUnit) -> DoseUnit {
        guard number > 0, number < 0.01 else { return unit }
        switch unit {
        case .g: return levelUnit(converted(number, .g, .mg), unit: .mg)
        case .mg: return .mcg
        case .mcg, .ml, .iu: return unit
        }
    }

    /// `0.016 g/dL est.`. A concentration, so it has no smaller unit.
    public static func bloodAlcohol(_ number: Double, estimated: Bool = true) -> GooseReadout {
        guard number.isFinite else { return dash }
        return readout(alcoholNumber(number), "g/dL" + (estimated ? " est." : ""))
    }

    /// `0.016 to 0.031 g/dL est.`
    static func bloodAlcoholRange(low: Double, high: Double, estimated: Bool = true) -> GooseReadout {
        guard low.isFinite, high.isFinite else { return dash }
        let lowest = alcoholNumber(low), highest = alcoholNumber(high)
        return readout(lowest == highest ? highest : "\(lowest) to \(highest)", "g/dL" + (estimated ? " est." : ""))
    }

    private static func alcoholNumber(_ number: Double) -> String {
        number <= 0 ? "0" : number < 0.001 ? "under 0.001" : javaFormatTrimmed(number, 3)
    }

    // MARK: - Numbers nobody gave

    /// A number the app assumed because nobody gave it: `70 kg assumed`. Never for a dose, a strength or a draw.
    public static func assumed(_ value: GooseReadout) -> GooseReadout {
        guard let last = value.parts.last, last.number != noValue else { return value }
        let unit = last.unit.map { "\($0) assumed" } ?? "assumed"
        let spaced = last.unit == nil || last.spaced
        return GooseReadout(parts: Array(value.parts.dropLast()) + [GooseReadoutPart(number: last.number, unit: unit, spaced: spaced)])
    }

    /// Where the bedtime behind a figure is from: `Planned bedtime`, or `Usual bedtime, from 12 nights`. One nobody gave is `assumed`.
    public static func bedtimeFrom(usualOfNights nights: Int?) -> String {
        nights.map { "Usual bedtime, from \(counted(Int64($0), "night"))" } ?? "Planned bedtime"
    }

    /// Under a figure at a bedtime nobody set: `Assumes bed at 23:00`. `setBedtimeButton` follows it where the user can set one.
    public static func assumesBedtime(_ moment: Int64, zone: PkZone) -> String { "Assumes bed at \(time(moment, zone: zone))" }

    /// The quiet button after it.
    public static let setBedtimeButton = "Set your bedtime"

    /// Under a result that used the body the app assumes: `Assumes 70 kg`, or `Assumes 70 kg, 170 cm and 30 years`. Pass only what
    /// the user has not given. `nil` when nothing is assumed. On the result's own page `assumesButton` follows it.
    public static func assumes(kilograms: Int?, centimetres: Int?, years: Int?) -> String? {
        let used = [kilograms.map { "\($0) kg" }, centimetres.map { "\($0) cm" }, years.map { "\($0) years" }].compactMap { $0 }
        return used.isEmpty ? nil : "Assumes \(listed(used))"
    }

    /// The quiet button after it: `Set your weight`, or `Set them in Profile` for more than one.
    public static func assumesButton(kilograms: Int?, centimetres: Int?, years: Int?) -> String? {
        var unset: [String] = []
        if kilograms != nil { unset.append("your weight") }
        if centimetres != nil { unset.append("your height") }
        if years != nil { unset.append("your birth date") }
        guard let first = unset.first else { return nil }
        return "Set \(unset.count == 1 ? first : "them in Profile")"
    }

    /// A food with no weight: `1 portion, weight not recorded`. Nothing is assumed.
    package static func portions(_ count: Double) -> String {
        guard count.isFinite, count > 0 else { return "Weight not recorded" }
        let shown = figures(count, decimals: 2)
        return "\(shown) \(shown == "1" ? "portion" : "portions"), weight not recorded"
    }

    // MARK: - Other numbers

    /// `82%`
    public static func percent(_ number: Double) -> GooseReadout { measured(number, 0, "%", spaced: false) }

    /// `53 bpm`
    public static func heartRate(bpm: Double) -> GooseReadout { measured(bpm, 0, "bpm") }

    /// `91 ms`
    public static func hrv(ms: Double) -> GooseReadout { measured(ms, 0, "ms") }

    /// `14.5 br/min`
    public static func breathing(perMinute: Double) -> GooseReadout { measured(perMinute, 1, "br/min") }

    /// `13.2`, on the scale of 0 to 21. `0.0` means worn and still, never not worn.
    public static func strain(_ number: Double) -> GooseReadout { measured(number, 1, nil) }

    /// `−0.2 °C`. A difference, so Fahrenheit has no 32 added.
    public static func temperatureDifference(celsius: Double, unit: GooseTemperatureUnit) -> GooseReadout {
        switch unit {
        case .celsius: measured(celsius, 1, "°C", plus: true)
        case .fahrenheit: measured(celsius * 1.8, 1, "°F", plus: true)
        }
    }

    /// `2,140 kcal`. Pass `estimated: true` for energy burned that Goose worked out, and for a sum it is part of:
    /// `982 kcal est.`
    public static func energy(kcal: Double, estimated: Bool = false) -> GooseReadout {
        measured(kcal, 0, estimated ? "kcal est." : "kcal")
    }

    /// Eaten less burned: `Net +188 kcal est.`
    static func netEnergy(kcal: Double, estimated: Bool) -> String {
        "Net \(measured(kcal, 0, estimated ? "kcal est." : "kcal", plus: true).text)"
    }

    /// `1,170 kcal eaten`
    public static func eaten(kcal: Double) -> String { "\(energy(kcal: kcal).text) eaten" }

    /// `+12 vs 7 days`. `against` is what follows "vs".
    public static func difference(_ number: Double, decimals: Int, against: String) -> GooseReadout {
        measured(number, decimals, "vs \(against)", plus: true)
    }

    /// The difference of two numbers that both stand beside it: `+6 ms`. Each is rounded first, as it is shown, so the user can
    /// check it by eye. For a difference with an average that is not shown, use `difference`.
    public static func change(from: Double, to: Double, unit: String?, decimals: Int = 0) -> GooseReadout {
        guard from.isFinite, to.isFinite else { return dash }
        return measured(shownNumber(to, decimals) - shownNumber(from, decimals), decimals, unit, plus: true)
    }

    /// The same for two lengths of time in minutes: 1h 17m, then 1h 19m, is `+2 min`.
    public static func lengthChange(from: Double, to: Double) -> GooseReadout {
        guard from.isFinite, to.isFinite else { return dash }
        let minutes = shownNumber(to, 0) - shownNumber(from, 0)
        let size = duration(minutes: minutes)
        guard minutes > 0, let first = size.parts.first else { return size }
        return GooseReadout(parts: [GooseReadoutPart(number: "+\(first.number)", unit: first.unit, spaced: first.spaced)] + size.parts.dropFirst())
    }

    /// The lowest or highest number of a trend's strip. Percent and hours keep their sign, `98%` and `6h`. Any other unit is
    /// left out, because the value above the strip has it: `95`.
    public static func scaleEnd(_ number: Double, unit: String, decimals: Int = 0) -> GooseReadout {
        measured(number, decimals, unit == "%" || unit == "h" ? unit : nil, spaced: false)
    }

    /// `69 to 103 ms`. Give the decimals the single value has: breathing and strain have one. Pass `plus: true` for a range
    /// of differences, so that both ends keep their sign.
    public static func range(low: Double, high: Double, unit: String?, decimals: Int = 0, plus: Bool = false) -> GooseReadout {
        guard low.isFinite, high.isFinite else { return dash }
        return readout("\(signed(low, decimals, plus: plus)) to \(signed(high, decimals, plus: plus))", unit, spaced: unit != "%")
    }

    /// Under a reading: `Usual 66 to 86 ms. +12 vs 7 days`. `range` and `difference` come from the functions of those names.
    public static func usual(_ range: GooseReadout, difference: GooseReadout?) -> String {
        "Usual \(range.text)" + (difference.map { ". \($0.text)" } ?? "")
    }

    /// How many of the measurements lie in their range: `5 of 5 in range`.
    public static func inRange(_ count: Int, of: Int) -> String { "\(count) of \(of) in range" }

    /// The same for a reading that is itself a difference: `Usual −0.2 to +0.2 °C. Difference from baseline`.
    public static func usualDifference(_ range: GooseReadout) -> String { "\(usual(range, difference: nil)). Difference from baseline" }

    /// `−1.1 to +1.1 °C`. Differences, so Fahrenheit has no 32 added.
    public static func temperatureRange(low: Double, high: Double, unit: GooseTemperatureUnit) -> GooseReadout {
        switch unit {
        case .celsius: range(low: low, high: high, unit: "°C", decimals: 1, plus: true)
        case .fahrenheit: range(low: low * 1.8, high: high * 1.8, unit: "°F", decimals: 1, plus: true)
        }
    }

    /// `+16 points`, `−1 point`
    public static func points(_ number: Double) -> GooseReadout {
        guard number.isFinite else { return dash }
        let text = signed(number, 0, plus: true)
        return readout(text, text == "+1" || text == minus + "1" ? "point" : "points")
    }

    // MARK: - The body, and single facts

    /// A weight, a height or a highest heart rate: `60.25 kg`, `181 lb`, `175.5 cm`, `5 ft 10 in`, `6 ft`. In the unit it was typed in
    /// it has the digits that were typed, and in the other it is rounded: see `GooseBodyValue.digits`. Feet and inches are two parts.
    public static func body(_ body: GooseBodyValue, units: GooseBodyUnits) -> GooseReadout {
        let digits = body.digits(units)
        guard !digits[0].isEmpty else { return dash }
        let parts = zip(digits, body.number.fields(units)).map { GooseReadoutPart(number: grouped($0), unit: $1) }
        let shown = parts.filter { $0.number != "0" }
        return GooseReadout(parts: shown.isEmpty ? [parts[0]] : shown)
    }

    /// A weight that nobody typed here, such as one from Health Connect or a point on a plot.
    public static func bodyMass(kilograms: Double, units: GooseBodyUnits) -> GooseReadout {
        body(GooseBodyValue(.weight, value: kilograms), units: units)
    }

    /// A height that nobody typed here.
    public static func height(centimetres: Double, units: GooseBodyUnits) -> GooseReadout {
        body(GooseBodyValue(.height, value: centimetres), units: units)
    }

    /// Under a field with a number that cannot be: `Enter a weight from 30 to 250 kg`, `Enter a height from 4 ft to 7 ft 6 in`. The
    /// ends are rounded inward, so each of them is accepted.
    package static func enter(_ number: GooseBodyNumber, units: GooseBodyUnits) -> String {
        let low = number.limits.lowerBound, high = number.limits.upperBound
        switch number {
        case .weight:
            if units == .metric { return "Enter a weight from \(range(low: low, high: high, unit: "kg").text)" }
            let least = (low * GooseBodyNumber.poundsPerKilogram).rounded(.up)
            let most = (high * GooseBodyNumber.poundsPerKilogram).rounded(.down)
            return "Enter a weight from \(range(low: least, high: most, unit: "lb").text)"
        case .height:
            if units == .metric { return "Enter a height from \(range(low: low, high: high, unit: "cm").text)" }
            let inch = GooseBodyNumber.centimetresPerInch
            let least = (low / inch).rounded(.up) * inch
            let most = (high / inch).rounded(.down) * inch
            return "Enter a height from \(height(centimetres: least, units: units).text) to \(height(centimetres: most, units: units).text)"
        case .heartRate:
            return "Enter a heart rate from \(range(low: low, high: high, unit: "bpm").text)"
        }
    }

    // MARK: - Words

    /// The site from its stored code: `Left thigh`. `nil` for `ORAL` and `SUBLINGUAL`, which are routes: show the route
    /// and no site.
    public static func site(_ code: String?) -> String? {
        switch InjectionSite.fromCode(code) {
        case .leftDelt: "Left upper arm"
        case .rightDelt: "Right upper arm"
        case .leftQuad: "Left thigh"
        case .rightQuad: "Right thigh"
        case .leftGlute: "Left buttock"
        case .rightGlute: "Right buttock"
        case .ventrogluteL: "Left hip"
        case .ventrogluteR: "Right hip"
        case .abdomenUL: "Abdomen, upper left"
        case .abdomenUR: "Abdomen, upper right"
        case .abdomenLL: "Abdomen, lower left"
        case .abdomenLR: "Abdomen, lower right"
        case .oral, .sublingual: nil
        case nil: siteNotRecorded
        }
    }

    /// `Subcutaneous`, `Oral`, `IV bolus`
    public static func route(_ route: Route) -> String { route == .ivBolus ? "IV bolus" : route.label }

    /// `Subcutaneous`, `Oral`, `IV bolus`, or `Not recorded` when absent.
    public static func route(_ route: Route?) -> String { route.map { Self.route($0) } ?? GooseMissing.notRecorded.text }

    public static func source(_ source: GooseValueSource) -> String {
        switch source {
        case .strap: "From your strap"
        case .whoopImport: "Imported from WHOOP"
        case .appleHealth: "From Apple Health"
        case .healthConnect: "From Health Connect"
        case .edited: "Edited by you"
        }
    }

    // MARK: - Parts of the above

    private static let monthNames = ["January", "February", "March", "April", "May", "June", "July", "August", "September",
                                     "October", "November", "December"]
    static let siteNotRecorded = "Not recorded"
    private static let weekdayNames = ["Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday"]

    private static let dash = readout(noValue, nil)
    private static let notRecorded = readout(amountNotRecorded, nil)

    /// `nil` when there is none, or it does not come to a minute.
    static func wholeMinutes(_ hours: Double?) -> Int64? {
        guard let hours, hours.isFinite, hours > 0 else { return nil }
        let minutes = (hours * 60 + 0.5).rounded(.down).kotlinToLong
        return minutes > 0 ? minutes : nil
    }

    private static func isWholeDays(_ hours: Double?) -> Bool { wholeMinutes(hours).map { $0 % 1_440 == 0 } ?? false }

    /// `2 days`, `1 day`, `2 entries`. For `entry`, and a word that takes an `s`.
    public static func counted(_ count: Int64, _ word: String) -> String {
        "\(whole(count)) \(count.magnitude == 1 ? word : word == "entry" ? "entries" : word + "s")"
    }

    public static func counted(_ count: Int, _ word: String) -> String { counted(Int64(count), word) }

    /// A whole number with its comma, and a true minus.
    private static func whole(_ count: Int64) -> String { (count < 0 ? minus : "") + grouped(String(count.magnitude)) }

    /// After "every": `day`, `2 days`.
    private static func each(_ count: Int64, _ word: String) -> String { count == 1 ? word : counted(count, word) }

    /// `a, b and c`. The names of doses go through `together`.
    static func listed(_ words: [String]) -> String {
        guard words.count > 1, let last = words.last else { return words.first ?? "" }
        return "\(words.dropLast().joined(separator: ", ")) and \(last)"
    }

    /// A check-in that says another number than the day has, or no: `Alcohol (drinks) has a number already, so it stays at 2`
    public static func numberStays(_ question: String, at number: Double) -> String {
        "\(question) has a number already, so it stays at \(grouped(asTyped(number)))"
    }

    /// The check-in of a day: `3 of 7 answered`.
    public static func answered(_ count: Int, of: Int) -> String { "\(count) of \(of) answered" }

    static func isRecorded(_ amount: GooseReadout) -> Bool { amount.parts.first?.unit != nil }

    static func isInjected(_ route: Route) -> Bool {
        InjectionSiteRotationAdvisor.requiresRotation(route: route) || route == .ivBolus
    }

    static func inSentence(_ route: Route) -> String { route == .ivBolus ? "IV bolus" : route.label.lowercasedUS }

    /// `left thigh` or `site not recorded`, after another word. `nil` for a route that records no site.
    static func siteInLine(_ code: String?, route: Route) -> String? {
        guard InjectionSiteRotationAdvisor.requiresRotation(route: route) else { return nil }
        let name = site(code) ?? siteNotRecorded
        if name == siteNotRecorded { return "site not recorded" }
        return name.prefix(1).lowercased() + name.dropFirst()
    }

    /// A dose that can be named together with others of its route.
    private static func isPlain(_ dose: GooseSavedDose) -> Bool {
        guard let route = dose.route else { return false }
        return !isInjected(route) && dose.draw == nil && !dose.vialExpired && isRecorded(dose.amount)
    }

    /// `120 mg Caffeine, oral`, `… and 120 mg Caffeine, both oral`, `…, … and 120 mg Caffeine, all oral`.
    private static func together(_ names: [String], route: Route) -> String {
        guard names.count > 1 else { return "\(listed(names)), \(inSentence(route))" }
        var names = names
        names[names.count - 2] = closed(names[names.count - 2])
        return "\(listed(names)), \(names.count == 2 ? "both" : "all") \(inSentence(route))"
    }

    private static func saved(_ saved: GooseSavedDose) -> String {
        var parts = [dose(saved.amount, compound: saved.compound), saved.route.map(inSentence) ?? "route not recorded"]
        if let route = saved.route {
            if let site = siteInLine(saved.site, route: route) { parts.append(site) }
        } else if let name = site(saved.site), name != siteNotRecorded {
            parts.append(name.prefix(1).lowercased() + name.dropFirst())
        }
        if let draw = saved.draw {
            parts.append(draw.sentence)
        } else if let route = saved.route, isInjected(route) {
            parts.append("no vial, no draw")
        }
        if saved.vialExpired { parts.append("expired") }
        return parts.joined(separator: ", ")
    }

    private static func vialStrength(_ strength: Double?, _ unit: DoseUnit) -> GooseReadout? {
        guard let strength, strength.isFinite, strength > 0 else { return nil }
        return readout(figures(strength, decimals: 2), "\(unit.symbol)/mL")
    }

    /// Up to three decimals, and three figures under 1, rounded down or up. What subtracting leaves behind is cleared first:
    /// nine decimals, the slack the core allows a vial.
    private static func cut(_ value: Double, up: Bool) -> String {
        let exact = javaFormatFixed(abs(max(0, value)), 9)
        let places = min(9, decimalPlaces(Double(exact) ?? value, decimals: 3))
        var kept = String(exact.dropLast(9 - places))
        if up, exact.suffix(9 - places).contains(where: { $0 != "0" }) {
            kept = javaFormatFixed((Double(kept) ?? value) + (Double("1e-\(places)") ?? 0), places)
        }
        return kept.kotlinTrimEnd("0").kotlinTrimEnd(".")
    }

    /// The digits of a stored number without its sign, with what arithmetic left on it cleared: when its 12 figures, read back as a
    /// number, lie within 8 units in the last place of it, they are what was meant. Else every digit is real, and all are given.
    /// Only `drawn` gives another number of units.
    static func asTyped(_ number: Double, within units: Double = 8) -> String {
        let size = abs(number)
        // A number has 17 figures at most. One under 0.001 has more zeros before them.
        let all = javaFormatTrimmed(size, size >= 0.001 ? 20 : 345)
        let meant = inFigures(all, 12)
        guard let back = Double(meant), abs(back - size) <= units * size.ulp else { return all }
        return meant
    }

    /// A number above 0 with up to `decimals` from 1, and three figures under 1, so it is never 0.
    static func figures(_ value: Double, decimals: Int) -> String {
        grouped(javaFormatTrimmed(value, decimalPlaces(value, decimals: decimals)))
    }

    /// `decimals` from 1, and as many as three figures need under 1.
    private static func decimalPlaces(_ value: Double, decimals: Int) -> Int {
        guard value > 0 else { return decimals }
        var places = value < 1 ? 3 : decimals
        var firstFigure = 0.1
        while value < firstFigure {
            places += 1
            firstFigure /= 10
        }
        return places
    }

    /// What a syringe draws. The units, the volume and the dose are one number, so it is cleared, rounded and judged here, once, on
    /// the units: one decimal, and `under 0.1` before rounding, so 0.06 never reads as 0.1. The volume is written from the units
    /// that are shown, so the two are always the same draw, and one `rounded` covers both.
    ///
    /// The units were worked out from the dose. What is 8 units in the last place there can be 17 here, because the last place of
    /// a number is up to twice as large, for its size, as that of another, and each step adds some. So they are cleared within 24:
    /// a dose that reads exact never has a draw that is called rounded for what arithmetic left.
    private static func drawn(_ units: Double)
        -> (units: String, volume: String, milliliters: Double, isRounded: Bool, isTooSmall: Bool) {
        let exact = asTyped(units, within: 24)
        let number = Double(exact) ?? units
        let isTooSmall = number < 0.1
        let shown = isTooSmall ? "0.1" : javaFormatTrimmed(number, 1)
        let volume = javaFormatTrimmed((Double(shown) ?? number) / PkReconstitutionMath.u100UnitsPerMl, 3)
        let under = isTooSmall ? "under " : ""
        return (under + grouped(shown), under + grouped(volume), Double(volume) ?? 0, !isTooSmall && shown != exact, isTooSmall)
    }

    private static func readout(_ number: String, _ unit: String?, spaced: Bool = true) -> GooseReadout {
        GooseReadout(parts: [GooseReadoutPart(number: number, unit: unit, spaced: spaced)])
    }

    /// 1970-01-01 was a Thursday.
    private static func weekdayName(_ day: PkLocalDate) -> String {
        weekdayNames[Int(PkLocalDate.floorMod(day.epochDay + 3, 7))]
    }

    private static func twoDigits(_ value: Int) -> String { value < 10 ? "0\(value)" : String(value) }

    private static func relative(_ moment: Int64, now: Int64) -> String {
        let seconds = (moment &- now).magnitude
        let ahead = moment > now
        let minutes = (seconds + 30) / 60
        if minutes == 0 { return "now" }
        if minutes < 60 { return relative(minutes, "minute", ahead: ahead) }
        let hours = (seconds + 1_800) / 3_600
        if hours < 24 { return relative(hours, "hour", ahead: ahead) }
        return relative((seconds + 43_200) / 86_400, "day", ahead: ahead)
    }

    private static func relative(_ count: UInt64, _ word: String, ahead: Bool) -> String {
        let length = "\(grouped(String(count))) \(word)\(count == 1 ? "" : "s")"
        return ahead ? "in \(length)" : "\(length) ago"
    }

    private static func measured(_ number: Double, _ decimals: Int, _ unit: String?, spaced: Bool = true,
                                 plus: Bool = false) -> GooseReadout {
        number.isFinite ? readout(signed(number, decimals, plus: plus), unit, spaced: spaced) : dash
    }

    /// `number` as it reads once it is rounded.
    private static func shownNumber(_ number: Double, _ decimals: Int) -> Double {
        let size = Double(javaFormatFixed(abs(number), max(0, decimals))) ?? abs(number)
        return number < 0 ? -size : size
    }

    /// Rounded half away from zero on the number's shortest decimal digits. A result of zero has no sign.
    private static func signed(_ number: Double, _ decimals: Int, plus: Bool = false) -> String {
        let digits = javaFormatFixed(abs(number), max(0, decimals))
        guard digits.contains(where: { $0 != "0" && $0 != "." }) else { return digits }
        return (number < 0 ? minus : plus ? "+" : "") + grouped(digits)
    }

    /// A comma between thousands, before the decimal point only.
    static func grouped(_ digits: String) -> String {
        let pieces = digits.split(separator: ".", maxSplits: 1)
        let whole = Array(pieces[0])
        guard whole.count > 3 else { return digits }
        var out = ""
        for (index, digit) in whole.enumerated() {
            if index > 0, (whole.count - index) % 3 == 0 { out.append(",") }
            out.append(digit)
        }
        return pieces.count == 2 ? "\(out).\(pieces[1])" : out
    }

    private static func converted(_ number: Double, _ from: DoseUnit, _ to: DoseUnit) -> Double {
        from == to ? number : number * (from.toCanonicalFactor / to.toCanonicalFactor)
    }

    /// Whole from 10, one decimal from 1, two figures from 0.01 with no zeros at the end, and `under 0.01` below that.
    /// `0` only when there is nothing.
    private static func levelNumber(_ value: Double) -> String {
        if value <= 0 { return "0" }
        if value < 0.01 { return "under 0.01" }
        if value >= 10 { return grouped(javaFormatFixed(value, 0)) }
        if value >= 1 { return javaFormatFixed(value, 1) }
        return javaFormatFixed(value, value >= 0.1 ? 2 : 3).kotlinTrimEnd("0").kotlinTrimEnd(".")
    }
}

private extension String {
    var replacingComma: String { String(map { $0 == "," ? "." : $0 }) }
}
