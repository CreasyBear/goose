// The sentences of `dose-entry.md` and `states.md` that name a dose, a draw, a vial or a program: what a sheet, a card, a
// button or a notice says about one, and what a question says before something goes for good. The rest of `GooseFormatter`
// writes the values in them. The Kotlin twin is `GooseFormatterDoses.kt`, and the same table holds the two together.
//
// None of these decides anything: what is due, late, expired or five times too much comes from the core.

/// What a button does with a dose.
public enum GooseDoseAction: String, Hashable, Sendable, CaseIterable {
    case log, take, skip, undo

    var word: String {
        switch self {
        case .log: "Log"
        case .take: "Take"
        case .skip: "Skip"
        case .undo: "Undo"
        }
    }
}

/// What is left in a vial that a tap drew from.
public struct GooseVialLeft: Hashable, Sendable {
    public let vial: String
    public let left: Double
    public let unit: DoseUnit

    public init(vial: String, left: Double, unit: DoseUnit) {
        self.vial = vial
        self.left = left
        self.unit = unit
    }
}

/// What comes after the doses taken today.
public enum GooseNextDose: Hashable, Sendable {
    case at(Int64)
    /// Nothing more is planned today.
    case none
    case noSchedule
}

/// Where a step of a titration stands, and why it has not moved.
public enum GooseStepState: Hashable, Sendable {
    /// `day` is when the next amount starts, if it is known.
    case onTime(next: GooseReadout, left: Int, day: PkLocalDate?)
    case missed(current: GooseReadout, day: PkLocalDate, left: Int, next: GooseReadout)
    case skipped(current: GooseReadout, left: Int, next: GooseReadout)
    /// `draw` is for the new dose, from the one vial that can be used. `nil` with none or several.
    case moved(to: GooseReadout, doses: Int, current: GooseReadout, draw: GooseDraw?)
    case last(current: GooseReadout)
}

/// Why the program form cannot edit a program.
package enum GooseProgramLimit: Hashable, Sendable {
    case interval(hours: Double?)
    case stepTimes, stepIntervals, stepsInCycle, trialParts
}

extension GooseFormatter {
    /// As in the picker, both offsets must map the same wall time back to real instants.
    /// A saved offset tells us the captured clock, never where its clocks changed.
    private static func doseOccurrence(_ moment: Int64, zone: PkZone, loggedOffsetSec: Int?) -> String {
        guard moment >= Int64.min + 86_400, moment <= Int64.max - 86_400 else { return "" }
        let offset = zone.offsetSec(atEpoch: moment)
        guard loggedOffsetSec == nil || loggedOffsetSec == offset else { return "" }
        let before = zone.offsetSec(atEpoch: moment - 86_400)
        let after = zone.offsetSec(atEpoch: moment + 86_400)
        guard before > after, offset == before || offset == after else { return "" }
        let other = offset == before ? after : before
        let (shift, invalid) = Int64(offset).subtractingReportingOverflow(Int64(other))
        guard !invalid else { return "" }
        let (alternate, overflow) = moment.addingReportingOverflow(shift)
        guard !overflow, zone.offsetSec(atEpoch: alternate) == other else { return "" }
        return moment < alternate ? " (the first time)" : " (the second time)"
    }

    public static func doseTime(_ moment: Int64, zone: PkZone, loggedOffsetSec: Int? = nil, place: String? = nil) -> String {
        timeWithPlace(moment, loggedOffsetSec: loggedOffsetSec, zone: zone, place: place)
            + doseOccurrence(moment, zone: zone, loggedOffsetSec: loggedOffsetSec)
    }

    /// Actions that normally omit the time need it when the same clock reading occurs twice.
    public static func repeatedDoseTime(_ moment: Int64, zone: PkZone, loggedOffsetSec: Int? = nil) -> String? {
        let occurrence = doseOccurrence(moment, zone: zone, loggedOffsetSec: loggedOffsetSec)
        return occurrence.isEmpty ? nil : time(moment, zone: zone) + occurrence
    }

    public static func doseDateTime(_ moment: Int64, zone: PkZone, today: PkLocalDate,
                                    loggedOffsetSec: Int? = nil, place: String? = nil) -> String {
        dateTime(moment, zone: zone, today: today, loggedOffsetSec: loggedOffsetSec, place: place)
            + doseOccurrence(moment, zone: zone, loggedOffsetSec: loggedOffsetSec)
    }

    // MARK: - Entering a dose

    /// After a change of unit: `Same dose as 250 µg`. `drawKept` adds `The draw has not changed`.
    public static func sameDose(_ dose: GooseReadout, drawKept: Bool) -> String {
        "Same dose as \(dose.text)" + (drawKept ? ". The draw has not changed" : "")
    }

    /// `2.5 mg is 10 times your usual dose`
    public static func timesUsual(_ amount: GooseReadout, times: Double) -> String {
        "\(amount.text) is \(times.isFinite ? grouped(javaFormatTrimmed(abs(times), 1)) : noValue) times your usual dose"
    }

    /// Above a list of vials: `For 0.25 mg Semaglutide (SC Weekly)`.
    public static func forDose(_ amount: GooseReadout, compound: String) -> String { "For \(dose(amount, compound: compound))" }

    /// The label of the figure on a vial's form: `Draw for 0.25 mg from Vial A`.
    public static func drawLabel(dose: GooseReadout?, vial: String) -> String {
        guard let dose, isRecorded(dose) else { return "Draw from \(vial)" }
        return "Draw for \(dose.text) from \(vial)"
    }

    /// `Subcutaneous, left thigh`, `Subcutaneous, site not recorded`, `Oral`
    public static func routeAndSite(_ route: Route, code: String?) -> String {
        self.route(route) + (siteInLine(code, route: route).map { ", \($0)" } ?? "")
    }

    /// `Subcutaneous, left thigh`, `Oral`, `Route not recorded`, `Route not recorded, left thigh`
    public static func routeAndSite(_ route: Route?, code: String?) -> String {
        if let route { return routeAndSite(route, code: code) }
        if let name = site(code), name != siteNotRecorded {
            return "Route not recorded, \(name.prefix(1).lowercased() + name.dropFirst())"
        }
        return "Route not recorded"
    }

    /// A dose of a stack by its place, from 1: `Dose 3`, and in the list `Dose 3, set below`.
    public static func doseNumber(_ place: Int, setBelow: Bool = false) -> String { "Dose \(place)\(setBelow ? ", set below" : "")" }

    /// `Removed 200 mg L-Theanine`
    public static func removedDose(_ amount: GooseReadout, compound: String) -> String { "Removed \(dose(amount, compound: compound))" }

    /// Under a site that was used in the last 7 days: `Used Fri 25 Dec, 1 day ago`.
    public static func siteUsed(_ day: PkLocalDate, today: PkLocalDate) -> String {
        "Used \(shortDate(day, today: today)), \(ago(day, today: today))"
    }

    /// `Right thigh is next`, a suggestion and never a record. `nil` without a site.
    public static func siteNext(_ code: String?) -> String? {
        guard let name = site(code), name != siteNotRecorded else { return nil }
        return "\(name) is next"
    }

    /// Under "Now" between 00:00 and 04:00: `Listed under Tue 22 Dec`.
    public static func listedUnder(_ day: PkLocalDate, today: PkLocalDate) -> String { "Listed under \(shortDate(day, today: today))" }

    /// Under the ruler while a dose is edited: `Before this edit: 0.25 mg, drawn as 5 units. Vial A goes down by 0.05 mg
    /// more`. `change` is how much more the same vial gives now, below 0 for less.
    public static func beforeEdit(_ amount: GooseReadout, draw: GooseDraw, change: Double, unit: DoseUnit) -> String {
        let before = "Before this edit: \(amount.text)" + (draw.hasDraw ? ", drawn as \(draw.value.text)" : "")
        guard draw.hasDraw, change.isFinite, abs(change) >= 1e-9 else { return before }
        let size = figures(abs(change), decimals: 3)
        return "\(before). \(draw.vial) goes down by \(size) \(unit.symbol) \(change > 0 ? "more" : "less")"
    }

    // MARK: - A vial

    /// `30 days after mixing`
    public static func afterMixing(days: Int) -> String { "\(counted(Int64(days), "day")) after mixing" }

    /// The label of Save while the full amount is too small: `Enter at least 3.25 mg`.
    public static func enterAtLeast(_ number: Double, unit: DoseUnit) -> String { "Enter at least \(leastAmount(number, unit: unit).text)" }

    /// `Its last day was Mon 14 Dec`
    public static func lastDay(_ day: PkLocalDate, today: PkLocalDate) -> String { "Its last day was \(shortDate(day, today: today))" }

    /// `Vial B has expired, use by Mon 14 Dec`
    public static func vialExpired(_ vial: String, lastDay: PkLocalDate, today: PkLocalDate) -> String {
        "\(vial) has expired, use by \(shortDate(lastDay, today: today))"
    }

    /// `Already taken from Vial B, which has expired. Its last day was Mon 14 Dec`
    public static func takenFromExpired(_ vial: String, lastDay: PkLocalDate, today: PkLocalDate) -> String {
        "Already taken from \(vial), which has expired. \(self.lastDay(lastDay, today: today))"
    }

    /// The title of a refusal: `Vial B has expired`.
    public static func hasExpired(_ vial: String) -> String { "\(vial) has expired" }

    /// The title of a refusal: `Vial C has too little left`.
    public static func tooLittleLeft(_ vial: String) -> String { "\(vial) has too little left" }

    /// Over the amount from `amountLeft(…, typed:)`: `Left in Vial C`.
    public static func leftIn(_ vial: String) -> String { "Left in \(vial)" }

    /// Under "Choose a vial": `2 can be used`.
    public static func canBeUsed(_ vials: Int) -> String { "\(vials) can be used" }

    /// Under "No vial" when the user chose none and one could give the dose: `Vial A can be used`.
    public static func vialCanBeUsed(_ vial: String) -> String { "\(vial) can be used" }

    /// Beside a vial while several can be used: `5 mg/mL, chosen from 2`. With one it is the strength alone.
    public static func chosenFrom(_ strength: GooseReadout, vials: Int) -> String {
        vials > 1 ? "\(strength.text), chosen from \(vials)" : strength.text
    }

    /// In the Vial pane, where two vials can be alike: `Mixed Tue 1 Dec, 3 doses left, then empty`. `useBy` as in `dosesLeft`.
    public static func mixedRow(mixed: PkLocalDate?, doses: Int, useBy: PkLocalDate?, today: PkLocalDate) -> String {
        let date = mixed.map { "Mixed \(shortDate($0, today: today))" } ?? "Mixing date not recorded"
        return "\(date), \(dosesLeft(doses, useBy: useBy, today: today))"
    }

    /// Under a vial's name in the list of vials: `BPC-157, mixed Tue 1 Dec`. For a vial with no water show the compound alone:
    /// its draw line says that it is not mixed.
    public static func vialListed(_ compound: String, mixed: PkLocalDate?, today: PkLocalDate) -> String {
        "\(compound), " + (mixed.map { "mixed \(shortDate($0, today: today))" } ?? "mixing date not recorded")
    }

    /// `Closed Sun 20 Dec`, for a dose already taken from it.
    public static func closedOn(_ day: PkLocalDate, today: PkLocalDate) -> String { "Closed \(shortDate(day, today: today))" }

    /// Under the name of a new vial: `New vial, BPC-157. Mark it E`. `compound` is `nil` until it is chosen.
    public static func newVial(_ vial: String, compound: String?) -> String {
        let mark = vial.hasPrefix("Vial ") && vial.count > 5 ? String(vial.dropFirst(5)) : vial
        return "New vial\(compound.map { ", \($0)" } ?? ""). Mark it \(mark)"
    }

    /// The error under Name. `vial` is the one that has it: `Vial B already has this name`.
    public static func nameTaken(_ vial: String) -> String { "\(vial) already has this name" }

    /// Under "Left now" when the full amount changed: `Was 9.75 mg, 0.25 mg already drawn`.
    public static func leftWas(_ left: Double, drawn: Double, unit: DoseUnit) -> String {
        "Was \(amountLeft(left, unit: unit).text), \(leastAmount(drawn, unit: unit).text) already drawn"
    }

    /// `9.75 of 10 mg left`
    static func leftOfFull(_ left: Double, full: Double, unit: DoseUnit) -> String {
        "\(amountLeft(left, unit: unit).parts[0].number) of \(amount(full, unit: unit).text) left"
    }

    /// The same as a value in a row: `9.75`, and beside it `of 10 mg left`.
    public static func leftValue(_ left: Double, full: Double, unit: DoseUnit) -> GooseReadout {
        let shown = vialBalance(left, unit: unit)
        guard isRecorded(shown) else { return shown }
        return GooseReadout(parts: [GooseReadoutPart(number: shown.parts[0].number, unit: "of \(amount(full, unit: unit).text) left")])
    }

    /// Beside "Left now" for a new vial, which starts full: `Full, 5 mg`, and `Full` while nothing is typed.
    public static func fullVial(_ amount: GooseReadout?) -> String { amount.map { "Full, \($0.text)" } ?? "Full" }

    /// Over the second of two strengths in the question about a new vial: `Vial E, typed now`.
    public static func typedNow(_ vial: String) -> String { "\(vial), typed now" }

    /// On the row of a vial whose count is too high: `1 dose with no amount is not counted`. `nil` when there is none.
    package static func notCounted(_ doses: Int) -> String? {
        doses > 0 ? "\(counted(Int64(doses), "dose")) with no amount \(doses == 1 ? "is" : "are") not counted" : nil
    }

    // MARK: - Buttons

    /// `Log 120 mg`, `Take 0.25 mg`, or `Log without amount`. For the one dose of a stack that was not saved too: `Take 250 µg`.
    public static func button(_ action: GooseDoseAction, amount: GooseReadout) -> String {
        "\(action.word) \(isRecorded(amount) ? amount.text : "without amount")"
    }

    /// `Take 3 doses`, `Skip 2 doses`, `Undo 2 doses`
    public static func button(_ action: GooseDoseAction, doses: Int) -> String { "\(action.word) \(counted(Int64(doses), "dose"))" }

    /// `Log 120 mg Caffeine again`
    public static func logAgainButton(_ amount: GooseReadout, compound: String) -> String {
        "Log \(closed(dose(amount, compound: compound))) again"
    }

    /// `Delete 0.25 mg, Sat 19 Dec, 21:00`, with the time it was logged at, or `Delete dose, amount not recorded, …`.
    public static func deleteDoseButton(_ amount: GooseReadout, moment: Int64, zone: PkZone, today: PkLocalDate,
                                        loggedOffsetSec: Int? = nil, place: String? = nil) -> String {
        let when = doseDateTime(moment, zone: zone, today: today, loggedOffsetSec: loggedOffsetSec, place: place)
        return "Delete \(isRecorded(amount) ? amount.text : "dose, amount not recorded"), \(when)"
    }

    /// `Delete Vial B`
    public static func deleteButton(_ name: String) -> String { "Delete \(name)" }

    /// `Delete the BPC-157 program`
    public static func deleteProgramButton(_ compound: String) -> String { "Delete the \(compound) program" }

    /// `Save 0.5 mg/mL`
    public static func saveStrengthButton(_ strength: GooseReadout) -> String { "Save \(strength.text)" }

    /// `Use Vial E`
    public static func useVialButton(_ vial: String) -> String { "Use \(vial)" }

    /// `Keep Vial A`
    public static func keepVialButton(_ vial: String) -> String { "Keep \(vial)" }

    /// `I already took this dose from Vial B`
    public static func tookFromButton(_ vial: String) -> String { "I already took this dose from \(vial)" }

    /// `Use Wed 23 Dec, 01:00`
    public static func useTimeButton(_ moment: Int64, zone: PkZone, today: PkLocalDate) -> String {
        "Use \(dateTime(moment, zone: zone, today: today))"
    }

    public static func useDoseTimeButton(_ moment: Int64, zone: PkZone, today: PkLocalDate, loggedOffsetSec: Int? = nil) -> String {
        "Use \(doseDateTime(moment, zone: zone, today: today, loggedOffsetSec: loggedOffsetSec))"
    }

    // MARK: - A dose that is due

    /// `2 doses due`
    public static func dosesDue(_ count: Int) -> String { "\(counted(Int64(count), "dose")) due" }

    /// Under the name of a dose on a due card: `0.25 mg, subcutaneous`.
    public static func doseRow(_ amount: GooseReadout, route: Route) -> String { "\(amount.text), \(inSentence(route))" }

    /// In place of `takeLine` while a vial has to be chosen: `Choose a vial for BPC-157 to take both`. `compounds` are those that
    /// wait for one, `doses` is how many are on the card.
    public static func chooseVial(for compounds: [String], doses: Int) -> String {
        "Choose a vial for \(listed(compounds)) to take \(doses == 1 ? "it" : doses == 2 ? "both" : "all \(doses)")"
    }

    /// Over a due dose and one that was logged by hand near its time: `You logged a different amount of Semaglutide (SC Weekly).`
    public static func loggedDifferent(_ compound: String) -> String { "You logged a different amount of \(compound)." }

    /// `Due since 21:30`, or `Overdue since 21:00`.
    public static func dueSince(_ moment: Int64, zone: PkZone, overdue: Bool) -> String {
        "\(overdue ? "Overdue" : "Due") since \(time(moment, zone: zone))"
    }

    /// The last line of another card while a dose is due: `Also due: 250 µg BPC-157, since 21:30`.
    public static func alsoDue(_ amount: GooseReadout, compound: String, since: Int64, zone: PkZone) -> String {
        "Also due: \(dose(amount, compound: compound)), since \(time(since, zone: zone))"
    }

    /// Under the due card, and also with nothing due: `1 program cannot be read. A dose of it may be due`. Nil when each was read.
    public static func programsNotRead(_ count: Int) -> String? {
        count > 0 ? "\(counted(count, "program")) cannot be read. A dose of \(count == 1 ? "it" : "them") may be due" : nil
    }

    /// In the widget: `250 µg, due since 21:30`, `250 µg, overdue since 21:30`, or `250 µg, snoozed until 21:45`.
    public static func widgetDose(_ amount: GooseReadout, due: Int64, overdue: Bool, snoozedUntil: Int64?, zone: PkZone) -> String {
        if let snoozedUntil { return "\(amount.text), snoozed until \(time(snoozedUntil, zone: zone))" }
        return "\(amount.text), \(overdue ? "overdue" : "due") since \(time(due, zone: zone))"
    }

    /// In the widget while nothing is due: `250 µg, next at 21:30`, `0.25 mg, next Sat 26 Dec, 21:00`.
    public static func widgetNext(_ amount: GooseReadout, next: Int64, zone: PkZone, today: PkLocalDate) -> String {
        "\(amount.text), \(nextDose(next, zone: zone, today: today))"
    }

    /// A dose still to come: `Wed 23 Dec, 01:00, in 4 hours`.
    public static func comingUp(_ moment: Int64, now: Int64, zone: PkZone, today: PkLocalDate) -> String {
        "\(dateTime(moment, zone: zone, today: today)), \(within(moment, now: now))"
    }

    /// Under "Choose a time", when a missed dose is logged later: `Was due 21:30`.
    public static func wasDue(_ moment: Int64, zone: PkZone) -> String { "Was due \(time(moment, zone: zone))" }

    /// Above the buttons of a due card: `Saves both as taken now, 21:35, site not recorded`. `siteMissing` is true when one
    /// of the doses takes a site and has none.
    public static func takeLine(doses: Int, now: Int64, zone: PkZone, siteMissing: Bool) -> String {
        let what = doses == 1 ? "it" : doses == 2 ? "both" : "all \(doses)"
        return "Saves \(what) as taken now, \(time(now, zone: zone))\(siteMissing ? ", site not recorded" : "")"
    }

    /// The same after a stack was saved in part, for the one that was not: `Saves 250 µg BPC-157 as taken now, 22:37, site not
    /// recorded`.
    public static func takeLine(_ amount: GooseReadout, compound: String, now: Int64, zone: PkZone, siteMissing: Bool) -> String {
        "Saves \(closed(dose(amount, compound: compound))) as taken now, \(time(now, zone: zone))\(siteMissing ? ", site not recorded" : "")"
    }

    /// The Doses row on Today: `4 taken, next at 21:30`, `4 taken, none due`, `4 taken, no schedule`.
    public static func dosesToday(taken: Int, next: GooseNextDose, zone: PkZone) -> String {
        let after: String
        switch next {
        case .at(let moment): after = "next at \(time(moment, zone: zone))"
        case .none: after = "none due"
        case .noSchedule: after = "no schedule"
        }
        return "\(taken) taken, \(after)"
    }

    /// The same for a day that is over: `4 taken, 1 missed`. A late dose is among `taken`. What is 0 is left out, and `nil` is a day
    /// with none of them.
    public static func dosesThatDay(taken: Int, skipped: Int, missed: Int) -> String? {
        let parts = [(taken, "taken"), (skipped, "skipped"), (missed, "missed")].filter { $0.0 > 0 }.map { "\($0.0) \($0.1)" }
        return parts.isEmpty ? nil : parts.joined(separator: ", ")
    }

    // MARK: - A dose that was saved

    /// The title of a notice: `Took 2 doses at 21:35`.
    public static func tookDoses(_ doses: Int, moment: Int64, zone: PkZone) -> String {
        "Took \(counted(Int64(doses), "dose")) at \(time(moment, zone: zone))"
    }

    /// The title of a notice: `Skipped 2 doses`.
    public static func skippedDoses(_ doses: Int) -> String { "Skipped \(counted(Int64(doses), "dose"))" }

    /// In "Can be undone": `Logged 120 mg Caffeine`. `name` is a text of `dose`.
    public static func doseLogged(_ name: String) -> String { "Logged \(name)" }

    /// The title of the notice after an edit: `Saved Vial A`.
    public static func savedNotice(_ name: String) -> String { "Saved \(name)" }

    /// `2 of 3 saved`
    public static func savedInPart(saved: Int, of: Int) -> String { "\(saved) of \(of) saved" }

    /// In the card of a stack saved in part: `Saved 22:36, 0.25 mg from Vial A`.
    public static func savedAt(_ moment: Int64, amount: GooseReadout, vial: String?, zone: PkZone) -> String {
        "Saved \(doseTime(moment, zone: zone)), \(amount.text)" + (vial.map { " from \($0)" } ?? "")
    }

    /// A taken dose in a list: `21:02, subcutaneous, no vial`. A route that is not injected names no vial.
    public static func takenRow(_ moment: Int64, route: Route, vial: String?, zone: PkZone, loggedOffsetSec: Int? = nil,
                                place: String? = nil) -> String {
        var parts = [doseTime(moment, zone: zone, loggedOffsetSec: loggedOffsetSec, place: place), inSentence(route)]
        if let vial { parts.append(vial) } else if isInjected(route) { parts.append("no vial") }
        return parts.joined(separator: ", ")
    }

    /// A late dose in the day's list. Both times stay on the captured clock. Only the taken instant identifies an occurrence.
    public static func lateDose(taken: Int64, due: Int64, amount: GooseReadout, zone: PkZone, loggedOffsetSec: Int? = nil) -> String {
        let captured = loggedOffsetSec.map(PkZone.fixed(offsetSec:)) ?? zone
        let when = time(taken, zone: captured) + doseOccurrence(taken, zone: zone, loggedOffsetSec: loggedOffsetSec)
        return "\(when), due \(time(due, zone: captured)), \(amount.text)"
    }

    /// A day of the calendar read aloud: `Thu 17 Dec, 3 taken, 2 of them late`, `Tue 22 Dec, today, 2 taken, 1 planned`.
    /// `late` are among `taken`.
    public static func dayCounts(_ day: PkLocalDate, today: PkLocalDate, taken: Int, late: Int, skipped: Int, missed: Int,
                                 planned: Int) -> String {
        var parts = [shortDate(day, today: today)]
        if day == today { parts.append("today") }
        if taken == 1, late == 1 {
            parts.append("1 taken late")
        } else {
            if taken > 0 { parts.append("\(taken) taken") }
            if late > 0 { parts.append("\(late) of them late") }
        }
        if skipped > 0 { parts.append("\(skipped) skipped") }
        if missed > 0 { parts.append("\(missed) missed") }
        if planned > 0 { parts.append("\(planned) planned") }
        return parts.joined(separator: ", ")
    }

    /// A row over the doses of one month in the calendar: `December so far`, and `November 2026` for one that is over.
    public static func monthSoFar(_ month: PkLocalDate, today: PkLocalDate) -> String {
        let shown = month.components, now = today.components
        let name = self.month(year: shown.year, month: shown.month)
        guard shown.year == now.year, shown.month == now.month else { return name }
        return "\(name.split(separator: " ").first.map(String.init) ?? name) so far"
    }

    /// Under a taken dose in the calendar's day: `21:00, 0.25 mg, abdomen, upper left`, `07:30, 5 g`. A site that was not recorded is left
    /// out: the dose's own page says that.
    public static func takenSlot(_ moment: Int64, amount: GooseReadout, site code: String?, zone: PkZone, loggedOffsetSec: Int? = nil,
                                 place: String? = nil) -> String {
        let site = self.site(code).flatMap { $0 == siteNotRecorded ? nil : ", \($0.prefix(1).lowercased() + $0.dropFirst())" } ?? ""
        return "\(doseTime(moment, zone: zone, loggedOffsetSec: loggedOffsetSec, place: place)), \(amount.text)\(site)"
    }

    /// Under "Log the missed dose": `250 µg BPC-157, for Sat 12 Dec`.
    public static func missedDose(_ amount: GooseReadout, compound: String, day: PkLocalDate, today: PkLocalDate) -> String {
        "\(dose(amount, compound: compound)), for \(shortDate(day, today: today))"
    }

    // MARK: - A step, and a program

    /// On a vial's form: `Step 1 of 3 of its program`.
    public static func stepOfProgram(step: Int, of: Int) -> String { "Step \(step) of \(of) of its program" }

    /// `Step 1 of 3, 0.25 mg`
    public static func stepLine(step: Int, of: Int, amount: GooseReadout) -> String { "Step \(step) of \(of), \(amount.text)" }

    /// `6 of 8 doses`
    public static func stepDoses(logged: Int, of: Int) -> String { "\(logged) of \(counted(Int64(of), "dose"))" }

    /// The same at the right of a program's row.
    public static func stepDosesValue(logged: Int, of: Int) -> GooseReadout {
        GooseReadout(parts: [GooseReadoutPart(number: stepDoses(logged: logged, of: of))])
    }

    /// In the list of a program's steps: `Step 1, 0.25 mg`.
    public static func stepName(_ step: Int, amount: GooseReadout) -> String { "Step \(step), \(amount.text)" }

    /// Under a step that is still to come: `After step 1`.
    public static func afterStep(_ step: Int) -> String { "After step \(step)" }

    /// Over the figure of a program: `One dose, next at 21:30`, and `One dose` when none is to come.
    public static func oneDose(next: Int64?, zone: PkZone, today: PkLocalDate) -> String {
        next.map { "One dose, \(nextDose($0, zone: zone, today: today))" } ?? "One dose"
    }

    /// `Moves to 0.5 mg after 2 more doses, from Sat 9 Jan`, `Still 0.25 mg. Sat 2 Jan was missed, so 1 dose is left before
    /// 0.5 mg`, `Moved up to 0.5 mg after 8 doses of 0.25 mg. From Vial A, 0.5 mg is 10 units, 0.1 mL on U-100, at 5 mg/mL`,
    /// `Stays at 1 mg until you change or end it`.
    public static func stepState(_ state: GooseStepState, today: PkLocalDate) -> String {
        func held(_ current: GooseReadout, _ reason: String, _ left: Int, _ next: GooseReadout) -> String {
            "Still \(current.text). \(reason), so \(counted(Int64(left), "dose")) \(left == 1 ? "is" : "are") left before \(next.text)"
        }
        switch state {
        case .onTime(let next, let left, let day):
            let from = day.map { ", from \(shortDate($0, today: today))" } ?? ""
            return "Moves to \(next.text) after \(left) more \(left == 1 ? "dose" : "doses")\(from)"
        case .missed(let current, let day, let left, let next):
            return held(current, "\(shortDate(day, today: today)) was missed", left, next)
        case .skipped(let current, let left, let next):
            return held(current, "A skipped dose does not count", left, next)
        case .moved(let to, let doses, let current, let draw):
            let moved = "Moved up to \(to.text) after \(counted(Int64(doses), "dose")) of \(current.text)"
            guard let draw, let sentence = drawFrom(draw, dose: to) else { return moved }
            return "\(moved). \(sentence)"
        case .last(let current):
            return "Stays at \(current.text) until you change or end it"
        }
    }

    /// In the place of Edit: `Goose follows this program, but its form cannot edit it: it repeats every 36 hours. To change it,
    /// add a new program and end this one`.
    package static func programNotEditable(_ limit: GooseProgramLimit) -> String {
        let reason: String
        switch limit {
        case .interval(let hours) where wholeMinutes(hours) == nil: reason = "its interval is not recorded"
        case .interval(let hours): reason = "it repeats \(howOften(.interval(hours: hours)))"
        case .stepTimes: reason = "its steps have different times"
        case .stepIntervals: reason = "its steps are not equally far apart"
        case .stepsInCycle: reason = "it has steps inside its days on and off"
        case .trialParts: reason = "its trial does not have three parts"
        }
        return "Goose follows this program, but its form cannot edit it: \(reason). To change it, add a new program and end this one"
    }

    // MARK: - Notices after a delete

    /// `Deleted 0.25 mg Semaglutide (SC Weekly), Sat 19 Dec, 21:00`, with the time it was logged at.
    public static func deletedDose(_ amount: GooseReadout, compound: String, moment: Int64, zone: PkZone, today: PkLocalDate,
                                   loggedOffsetSec: Int? = nil, place: String? = nil) -> String {
        let when = doseDateTime(moment, zone: zone, today: today, loggedOffsetSec: loggedOffsetSec, place: place)
        return "Deleted \(dose(amount, compound: compound)), \(when)"
    }

    /// Anything else with a time: `Deleted Cycling, Sat 19 Dec, 17:00`.
    static func deletedEntry(_ name: String, moment: Int64, zone: PkZone, today: PkLocalDate) -> String {
        "Deleted \(name), \(dateTime(moment, zone: zone, today: today))"
    }

    /// `Deleted Vial B`
    public static func deleted(_ name: String) -> String { "Deleted \(name)" }

    /// `Deleted the BPC-157 program`
    public static func deletedProgram(_ compound: String) -> String { "Deleted the \(compound) program" }

    /// `Vial A is back to 10 mg`
    public static func vialBackTo(_ vial: String, left: Double, unit: DoseUnit) -> String {
        "\(vial) is back to \(amountLeft(left, unit: unit).text)"
    }

    /// `Vial A has 9.5 mg left`
    public static func vialHasLeft(_ vial: String, left: Double, unit: DoseUnit) -> String {
        "\(vial) has \(vialBalance(left, unit: unit).text) left"
    }

    /// The same for every vial that one tap drew from: `Vial A has 9.5 mg left, Vial C has 0.5 mg`. Empty with none.
    public static func vialsHaveLeft(_ vials: [GooseVialLeft]) -> String {
        guard let first = vials.first else { return "" }
        let rest = vials.dropFirst().map { "\($0.vial) has \(vialBalance($0.left, unit: $0.unit).text)" }
        return ([vialHasLeft(first.vial, left: first.left, unit: first.unit)] + rest).joined(separator: ", ")
    }

    /// The detail of a notice with an Undo: what changed, then `Undo here, or in Can be undone for 15 minutes`. `changes` are sentences
    /// without a full stop.
    public static func withUndo(_ changes: [String]) -> String {
        (changes.filter { !$0.isEmpty } + ["Undo here, or in Can be undone for 15 minutes"]).joined(separator: ". ")
    }

    /// `13 logged doses stay`. `nil` when there are none.
    public static func dosesStay(_ count: Int) -> String? {
        count > 0 ? "\(counted(Int64(count), "logged dose")) \(count == 1 ? "stays" : "stay")" : nil
    }

    /// `5 logged doses still name it`. `nil` when there are none.
    public static func dosesStillName(_ count: Int) -> String? {
        count > 0 ? "\(counted(Int64(count), "logged dose")) still \(count == 1 ? "names" : "name") it" : nil
    }

    /// After a compound was deleted: `Its program and Vial C went with it. 13 logged doses stay`. `nil` when it had nothing.
    public static func wentWith(programs: Int, vials: [String], doses: Int) -> String? {
        var gone = vials
        if programs > 0 { gone.insert(programs == 1 ? "Its program" : "Its \(programs) programs", at: 0) }
        let sentences = [gone.isEmpty ? nil : "\(listed(gone)) went with it", dosesStay(doses)].compactMap { $0 }
        return sentences.isEmpty ? nil : sentences.joined(separator: ". ")
    }

    /// After a meal was deleted while the dose journal could not be opened: `Deleted Filter coffee, Tue 22 Dec, 07:45. The dose
    /// journal is not open, so this cannot be undone. Any dose from this meal goes when the journal opens. One that you changed or
    /// gave a note stays`. With the journal open it is `deletedEntry` and `wentWith`, and there is an Undo.
    public static func deletedMealJournalShut(_ name: String, moment: Int64, zone: PkZone, today: PkLocalDate) -> String {
        [deletedEntry(name, moment: moment, zone: zone, today: today), "The dose journal is not open, so this cannot be undone",
         "Any dose from this meal goes when the journal opens", "One that you changed or gave a note stays"].joined(separator: ". ")
    }

    /// What is in the way of an Undo when it is a dose that cannot be read (`UndoAnswer.changedSince`).
    public static let unreadableDose = "a dose that cannot be read"

    /// After an Undo of a missed dose that was logged: `Undone. Sat 12 Dec is missed again`. These five are the title of the notice
    /// after an Undo. A vial that changed stands under it, from `vialBackTo`.
    public static func undone(missed day: PkLocalDate, today: PkLocalDate) -> String {
        "Undone. \(shortDate(day, today: today)) is missed again"
    }

    /// After an Undo of due doses that were taken or skipped: `Undone. 250 µg BPC-157 is due again`, `Undone. 2 doses are due again`.
    /// `doses` are texts of `dose`.
    public static func undone(due doses: [String]) -> String { undone(doses, one: "is due again", more: "are due again") }

    /// After an Undo of anything else that was added: `Undone. 120 mg Caffeine is gone`, `Undone. 3 doses are gone`. When not all of
    /// them are doses, `areDoses` is false: `Undone. 2 entries are gone`.
    public static func undone(added names: [String], areDoses: Bool = true) -> String {
        undone(names, one: "is gone", more: "are gone", word: areDoses ? "dose" : "entry")
    }

    /// After an Undo of a delete: `Undone. Vial B is back`.
    public static func undone(deleted name: String) -> String { undone([name], one: "is back", more: "") }

    /// After an Undo of an edit: `Undone. Vial A is as it was`.
    public static func undone(changed name: String) -> String { undone([name], one: "is as it was", more: "") }

    /// Several are only counted. With nothing to name, or one name that is blank, it is `Undone`.
    private static func undone(_ names: [String], one: String, more: String, word: String = "dose") -> String {
        guard let name = names.first else { return "Undone" }
        if names.count > 1 { return "Undone. \(counted(names.count, word)) \(more)" }
        if name.kotlinTrimmed.isEmpty { return "Undone" }
        return "Undone. \(closed(name)) \(one)"
    }

    /// `Not undone. Vial A was changed again at 21:12. Undo that first`. Nobody can undo a dose that cannot be read first, so for that
    /// one it is `Not undone. A dose that Goose cannot read is in the way, and it stays as it is`.
    public static func notUndone(_ name: String, moment: Int64, zone: PkZone) -> String {
        if name == unreadableDose { return "Not undone. A dose that Goose cannot read is in the way, and it stays as it is" }
        return "Not undone. \(name) was changed again at \(time(moment, zone: zone)). Undo that first"
    }

    // MARK: - A restore that was taken back

    /// Over `restoreTakenBack`.
    public static let restoreTakenBackTitle = "Restore not finished"

    /// Once, on the first page after a start that found a restore half done and put the data from before it back.
    public static let restoreTakenBack = "Goose could not finish the last restore, so your nights and your doses are the ones from before "
        + "it. Restore the backup again if you want it."

    // MARK: - What the open journal did not do

    /// A read that failed while the journal is open. The page says it where the rows would be, and the rest goes on.
    public static let journalNotRead = "Goose could not read this from your dose journal"

    /// A write that failed while the journal is open. What was being saved stands before it: `Not saved. Goose could not …`. The
    /// cause goes to the log and to no page.
    public static let journalNotWritten = "Goose could not write this to your dose journal. Try again"

    /// A save of several parts that stopped half way: `Saved: caffeine. Not saved: meal time and answers`.
    static func savedAndNot(saved: [String], notSaved: [String]) -> String {
        [saved.isEmpty ? nil : "Saved: \(listed(saved))", notSaved.isEmpty ? nil : "Not saved: \(listed(notSaved))"]
            .compactMap { $0 }.joined(separator: ". ")
    }

    /// A step on the card of a journal that does not open, when the core has no words of its own for what stopped it.
    public static let stepDidNotWork = "That did not work. Try again"

    /// Beside every way out to a file. Nothing that Goose writes is encrypted.
    public static let anyoneCanRead = "Anyone who has the file can read it."

    // MARK: - A backup without the doses

    /// Why the doses are not in a backup, one of the first three. It is kept with the backup, for the question before a restore of it. The
    /// last one is for a backup that says nothing of it, from an older build or another app.
    /// `title` is that of the journal's hold: `The dose journal did not open: Journal damaged`
    static func journalDidNotOpen(_ title: String) -> String { "The dose journal did not open: \(title)" }
    public static let journalNotUpdatedYet = "Goose had not updated the dose journal yet"
    public static let journalNotReadable = "Goose could not read the dose journal"
    public static let noJournalInIt = "It has no dose journal in it"

    /// `This backup is without your doses. Goose had not updated the dose journal yet.` The Backup page says it of the `last` one.
    public static func withoutDoses(_ why: String, last: Bool = false) -> String {
        "\(last ? "The last" : "This") backup is without your doses. \(why)."
    }

    /// Why a backup without doses is not saved in the file that the user chose. What the page says of every export that failed stands behind
    /// it.
    static func fullerBackupStays(_ why: String) -> String {
        "This backup would be without your doses. \(why). The file you chose is a backup that has doses, so choose a new one"
    }

    /// In the question before a restore of a backup without doses, after what the restore replaces.
    public static func restoreWithoutDoses(_ why: String) -> String {
        withoutDoses(why) + " The doses on this phone stay, and those that Goose works out from your meals follow the meals in the backup."
    }

    // MARK: - What cannot be undone

    /// `Delete the BPC-157 program?`
    static func deleteProgramQuestion(_ compound: String) -> String { "Delete the \(compound) program?" }

    /// `Its doses to come go. 13 logged doses stay. This cannot be undone.` In these texts a sentence whose number is 0 is
    /// left out.
    static func deleteProgramWarning(doses: Int) -> String { warning(["Its doses to come go", dosesStay(doses)]) }

    /// `Delete the preset 200 mg Caffeine?`
    static func deletePresetQuestion(_ amount: GooseReadout, compound: String) -> String {
        "Delete the preset \(dose(amount, compound: compound))?"
    }

    /// May Goose tell the strap what it has saved: the question, in Setup and on the Strap page.
    public static func tellStrapQuestion() -> String { "\(tellStrap())?" }

    /// The same as the name of the choice, once it is made.
    public static func tellStrap() -> String { "Tell the strap what is saved" }

    /// What the choice costs, each in full. The question shows both.
    public static func tellStrapCost(on: Bool) -> String { on ? "On: t\(tellStrapNow(on: true).dropFirst())" : "Off: \(tellStrapNow(on: false))" }

    /// Under the switch: what the present state costs.
    public static func tellStrapNow(on: Bool) -> String {
        on ? "The strap may free the memory of what Goose has saved. Those hours can then not be read from the strap again, "
            + "by Goose or by the WHOOP app."
            : "Goose reads only the oldest part of the strap's history. Last night does not arrive."
    }

    /// Under "Last full sync" while the choice is not offered.
    public static func tellStrapNotOffered() -> String {
        "Goose reads only the oldest part of the strap's history. Last night does not arrive yet."
    }

    /// `Turn on` and `Leave off`, under the question.
    public static func tellStrapButton(on: Bool) -> String { on ? "Turn on" : "Leave off" }

    /// On the strap page, from the first sign of a raw recording that no capture asked for until a sync without one.
    public static func rawRecordingGoesOn() -> String {
        "The strap records raw data that no capture asked for, and that fills its memory. Goose asks it to stop at each connect and after each sync."
    }

    /// `Forget WHOOP MG?`
    public static func forgetStrapQuestion(_ name: String) -> String { "Forget \(name)?" }

    /// `Remove everything from WHOOP?`
    static func removeSourceQuestion(_ name: String) -> String { "Remove everything from \(name)?" }

    /// `28 nights and 4 sessions go. What your strap recorded stays. This cannot be undone.`
    static func removeSourceWarning(nights: Int, sessions: Int) -> String {
        let gone = counts([(nights, "night"), (sessions, "session")])
        return warning([gone.isEmpty ? nil : "\(gone) \(nights + sessions == 1 ? "goes" : "go")", "What your strap recorded stays"])
    }

    /// `Remove 28 nights`, or the sessions when there are no nights.
    static func removeSourceButton(nights: Int, sessions: Int) -> String {
        "Remove \(nights > 0 ? counted(Int64(nights), "night") : counted(Int64(sessions), "session"))"
    }

    /// `Restore the backup of Mon 21 Dec?`
    static func restoreQuestion(_ day: PkLocalDate, today: PkLocalDate) -> String {
        "Restore the backup of \(shortDate(day, today: today))?"
    }

    /// `It replaces everything on this phone. 4 doses and 1 night are newer than the backup and will go. This cannot be undone.`
    static func restoreWarning(doses: Int, nights: Int) -> String {
        let newer = counts([(doses, "dose"), (nights, "night")])
        return warning(["It replaces everything on this phone",
                        newer.isEmpty ? nil : "\(newer) \(doses + nights == 1 ? "is" : "are") newer than the backup and will go"])
    }

    private static func warning(_ sentences: [String?]) -> String {
        (sentences.compactMap { $0 } + ["This cannot be undone"]).map { "\($0)." }.joined(separator: " ")
    }

    /// `28 nights and 4 sessions`, without the ones that are 0.
    private static func counts(_ things: [(count: Int, word: String)]) -> String {
        listed(things.filter { $0.count > 0 }.map { counted(Int64($0.count), $0.word) })
    }

    // MARK: - On board

    /// Under the rows of "On board", for the compounds that are too low for a row: `Under 1% of a dose left: Ashwagandha
    /// (Withanolides) and Caffeine`. `nil` when there are none. The core decides which.
    public static func almostGone(_ compounds: [String]) -> String? {
        compounds.isEmpty ? nil : "Under 1% of a dose left: \(listed(compounds))"
    }

    /// The title of the levels at another moment: `On board at 21:00`.
    public static func onBoardAt(_ moment: Int64, zone: PkZone) -> String { "On board at \(time(moment, zone: zone))" }

    /// Under a level at another moment, where its row does not say which: `At 23:00`.
    public static func at(_ moment: Int64, zone: PkZone) -> String { "At \(time(moment, zone: zone))" }

    /// `This dose adds 95 mg est.`, with the text of `level`.
    public static func doseAdds(_ level: GooseReadout) -> String { "This dose adds \(level.text)" }

    /// Under the preview: `Range at bed 106 to 190 mg est.`, with the text of `levelRange`.
    static func rangeAtBed(_ range: GooseReadout) -> String { "Range at bed \(range.text)" }

    /// In the sheet that chooses a compound: `83 mg est. now`, and with a limit `83 mg est. now, limit 50 mg at bed`.
    public static func levelNow(_ level: GooseReadout, limitAtBed: GooseReadout? = nil) -> String {
        "\(level.text) now" + (limitAtBed.map { ", limit \($0.text) at bed" } ?? "")
    }

    /// The same on a past day: `65 mg est. at 23:00`.
    public static func levelAt(_ level: GooseReadout, moment: Int64, zone: PkZone) -> String {
        "\(level.text) at \(time(moment, zone: zone))"
    }

    /// Under a level at bed that has a limit: `Above 50 mg`, or `Under 50 mg`.
    public static func againstLimit(_ limit: GooseReadout, isAbove: Bool) -> String { "\(isAbove ? "Above" : "Under") \(limit.text)" }

    // MARK: - A day in Journal, and one dose

    /// Over the figure: `Level at bed, 23:00`, `Caffeine level at bed, 23:00`, `Level now, 21:04`. It says what kind of number stands
    /// there, so a level is never read as a dose.
    public static func levelTitle(_ moment: Int64, atBed: Bool, zone: PkZone, compound: String? = nil) -> String {
        "\(compound.map { "\($0) level" } ?? "Level") \(atBed ? "at bed" : "now"), \(time(moment, zone: zone))"
    }

    /// The same for a moment that is nobody's bedtime: `Caffeine level at 23:00`, or `Level at 23:00`.
    public static func levelTitleAt(_ moment: Int64, zone: PkZone, compound: String? = nil) -> String {
        "\(compound.map { "\($0) level" } ?? "Level") at \(time(moment, zone: zone))"
    }

    /// Over the level beside the figure: `Now, 21:00`.
    public static func nowAt(_ moment: Int64, zone: PkZone) -> String { "Now, \(time(moment, zone: zone))" }

    /// Under it: `Peak 108 mg est. at 18:45`, with the text of `level`.
    public static func peakAt(_ level: GooseReadout, moment: Int64, zone: PkZone) -> String { "Peak \(levelAt(level, moment: moment, zone: zone))" }

    /// Under a compound that is on board: `Oral, half-life 5.5 h. Below 50 mg at 01:05`, `Subcutaneous, half-life 7 days. Last dose Sat
    /// 19 Dec`. `nil` when none of it is known.
    public static func onBoardRow(route: Route?, halfLifeHours: Double?, below limit: GooseReadout? = nil, belowAt: Int64? = nil,
                                  lastDose: PkLocalDate? = nil, zone: PkZone, today: PkLocalDate) -> String? {
        let what = [route.map { self.route($0) }, halfLifeHours.map { "half-life \(halfLife(hours: $0).text)" }].compactMap { $0 }.joined(separator: ", ")
        var parts = what.isEmpty ? [] : [capitalised(what)]
        if let limit, let belowAt { parts.append("Below \(limit.text) at \(time(belowAt, zone: zone))") }
        if let lastDose { parts.append("Last dose \(shortDate(lastDose, today: today))") }
        return parts.isEmpty ? nil : parts.joined(separator: ". ")
    }

    /// Under a taken dose whose amount stands beside it: `18:00, oral`, `07:30, oral. No curve for this one`, `21:02, subcutaneous, no
    /// vial`. A dose that is not injected has no vial and says nothing of it.
    public static func takenDetail(_ moment: Int64, route: Route, hasVial: Bool, hasCurve: Bool, zone: PkZone, loggedOffsetSec: Int? = nil,
                                   place: String? = nil) -> String {
        let when = doseTime(moment, zone: zone, loggedOffsetSec: loggedOffsetSec, place: place)
        return "\(when), \(inSentence(route))" + (isInjected(route) && !hasVial ? ", no vial" : "")
            + (hasCurve ? "" : ". \(GooseMissing.noCurve.text)")
    }

    /// Under a taken dose whose route may not have been recorded: `18:00, route not recorded`.
    public static func takenDetail(_ moment: Int64, route: Route?, hasVial: Bool, hasCurve: Bool, zone: PkZone, loggedOffsetSec: Int? = nil,
                                   place: String? = nil) -> String {
        if let route {
            return takenDetail(moment, route: route, hasVial: hasVial, hasCurve: hasCurve, zone: zone, loggedOffsetSec: loggedOffsetSec, place: place)
        }
        let when = doseTime(moment, zone: zone, loggedOffsetSec: loggedOffsetSec, place: place)
        return "\(when), route not recorded" + (hasCurve ? "" : ". \(GooseMissing.noCurve.text)")
    }

    /// Under a dose that was missed or skipped, with its status beside it: `21:30, 250 µg`.
    public static func dueRow(_ moment: Int64, amount: GooseReadout, zone: PkZone) -> String { "\(time(moment, zone: zone)), \(amount.text)" }

    /// Under "Log 120 mg Caffeine again": what else that records. `Oral, now`, `Subcutaneous, site not recorded, no vial, now`.
    public static func logAgainLine(_ route: Route) -> String {
        "\(routeAndSite(route, code: nil))\(isInjected(route) ? ", no vial" : ""), now"
    }

    /// Several doses where one amount would stand: `2 doses`.
    public static func doses(_ count: Int) -> GooseReadout {
        GooseReadout(parts: [GooseReadoutPart(number: grouped(String(count)), unit: count == 1 ? "dose" : "doses")])
    }

    /// Beside "In the plot": `4 of 6`.
    public static func inPlot(_ drawn: Int, of all: Int) -> String { "\(drawn) of \(all)" }

    /// The same after a choice: `Only Caffeine`.
    public static func onlyInPlot(_ compound: String) -> String { "Only \(compound)" }

    /// Why a plot leaves a compound out: `Caffeine has its colour`.
    public static func hasItsColour(_ compound: String) -> String { "\(compound) has its colour" }

    /// The row of the schedule: `Next at 21:30`, `Next Sat 26 Dec, 21:00`.
    public static func nextRow(_ moment: Int64, zone: PkZone, today: PkLocalDate) -> String { capitalised(nextDose(moment, zone: zone, today: today)) }

    /// `3 running`
    public static func running(_ programs: Int) -> String { "\(programs) running" }

    /// `2 in use`
    public static func inUse(_ vials: Int) -> String { "\(vials) in use" }

    /// The calendar's row: `92% in 28 days`. Too few doses have no share, and then both counts are said: `2 of 3 in 28 days`.
    public static func takenIn(days: Int, taken: Int, due: Int, percent: Double?) -> String {
        "\(percent.map { self.percent($0).text } ?? "\(taken) of \(due)") in \(counted(Int64(days), "day"))"
    }

    /// The same as a value in a program's row: `92`, and beside it `% in 28 days`. With no share both counts are the words.
    public static func takenInValue(days: Int, taken: Int, due: Int, percent: Double?) -> GooseReadout {
        guard let percent, let number = self.percent(percent).parts.first?.number else {
            return GooseReadout(parts: [GooseReadoutPart(number: takenIn(days: days, taken: taken, due: due, percent: nil))])
        }
        return GooseReadout(parts: [GooseReadoutPart(number: number, unit: "% in \(counted(Int64(days), "day"))", spaced: false)])
    }

    /// The calendar's row on the page of a program that missed some: `1 missed`.
    public static func missed(_ count: Int) -> String { "\(grouped(String(count))) missed" }

    /// The row of the vial that a program draws on: `Vial C, 7 doses left, then empty`.
    public static func vialLeft(_ vial: String, doses: Int, useBy: PkLocalDate?, today: PkLocalDate) -> String {
        "\(vial), \(dosesLeft(doses, useBy: useBy, today: today))"
    }

    /// Under the half-life: `6.5 to 7.5 days`. Both ends are in the unit of the higher one.
    public static func halfLifeRange(low: Double, high: Double) -> String {
        let isDays = high >= 48
        func end(_ hours: Double) -> String { grouped(javaFormatTrimmed(isDays ? hours / 24 : hours, isDays ? 1 : 2)) }
        return "\(end(low)) to \(end(high)) \(isDays ? "days" : "h")"
    }

    /// Over the count of nights that a comparison waits for: `The night after each dose is compared with other nights once there are 14
    /// of them.` With enough of those it waits for nights without a dose.
    public static func nightsCompared(needed: Int, without: Bool) -> String {
        "The night after each dose is compared with other nights once there are \(needed) \(without ? "nights without one" : "of them")."
    }

    /// Under an outcome that was compared: `20 nights with it, 60 without`.
    public static func comparedNights(with: Int, without: Int) -> String { "\(counted(Int64(with), "night")) with it, \(without) without" }

    /// How strongly a dose was felt, from 1 to 5: `3 of 5`.
    public static func feltStrength(_ strength: Int) -> String { "\(strength) of 5" }

    /// `Step 1 of 3`
    public static func stepOf(_ step: Int, of: Int) -> String { "Step \(step) of \(of)" }

    /// When an edit is closed with changes: `Keep editing leaves your changes here. Discard puts back 0.25 mg. The saved dose and Vial A
    /// have not changed.`
    public static func discardEdit(_ amount: GooseReadout, vial: String?) -> String {
        "Keep editing leaves your changes here. Discard puts back \(isRecorded(amount) ? amount.text : "the saved dose"). The saved dose "
            + (vial.map { "and \($0) have" } ?? "has") + " not changed."
    }

    // MARK: - The Log sheet

    /// Under the preview of a dose: `Range at bed 106 to 190 mg est. This dose adds 95 mg est.` `range` is `nil` for a compound
    /// whose half-life has none, and then only what the dose adds is said.
    public static func forecastAtBed(range: GooseReadout?, adds: GooseReadout) -> String {
        [range.map { rangeAtBed($0) }, doseAdds(adds)].compactMap { $0 }.joined(separator: " ")
    }

    /// The same for a compound that is taken by the week: `Peak 0.38 mg est. on Mon 28 Dec, range 0.36 to 0.4 mg est.`, or with
    /// no range `Peak 0.38 mg est. on Mon 28 Dec. This dose adds 0.18 mg est.`
    public static func forecastPeak(_ peak: GooseReadout, day: PkLocalDate, today: PkLocalDate, range: GooseReadout?,
                                    adds: GooseReadout) -> String {
        let when = "Peak \(peak.text) on \(shortDate(day, today: today))"
        return range.map { "\(when), range \($0.text)" } ?? "\(when). \(doseAdds(adds))"
    }

    /// In the search field: `Search 21 compounds`.
    public static func searchCompounds(_ count: Int) -> String { "Search \(counted(count, "compound"))" }

    /// How many there are, alone at the right of a row: `21`.
    public static func count(_ number: Int) -> String { grouped(String(max(0, number))) }

    /// Under a usual dose: `Subcutaneous, Vial C`, or `Oral`.
    public static func routeAndVial(_ route: Route, vial: String?) -> String { self.route(route) + (vial.map { ", \($0)" } ?? "") }

    /// Under a site that was picked: `Last used Sat 5 Dec`.
    public static func siteLastUsed(_ day: PkLocalDate, today: PkLocalDate) -> String { "Last used \(shortDate(day, today: today))" }

    /// Under the site that is suggested: `Suggested, not used in 90 days`, `Suggested, last used Sat 5 Dec, 21 days ago`.
    public static func siteSuggested(_ day: PkLocalDate?, today: PkLocalDate) -> String {
        "Suggested, " + (day.map { "last used \(shortDate($0, today: today)), \(ago($0, today: today))" } ?? "not used in 90 days")
    }

    /// Under a vial that cannot give the dose, with the text of `amountLeft(…, typed:)`: `Has 250 µg, too little for this dose`.
    public static func hasTooLittle(_ left: GooseReadout) -> String { "Has \(left.text), too little for this dose" }

    /// Under a vial whose last day is over: `Expired, use by Mon 14 Dec, 0.75 mg left`.
    public static func expiredWithLeft(_ lastDay: PkLocalDate, left: GooseReadout, today: PkLocalDate) -> String {
        "Expired, use by \(shortDate(lastDay, today: today)), \(left.text) left"
    }

    /// Under what is left in a vial, on that card: `Use by Tue 5 Jan`.
    public static func useBy(_ lastDay: PkLocalDate, today: PkLocalDate) -> String { "Use by \(shortDate(lastDay, today: today))" }

    /// On the card that refuses it: `Its last day was Mon 14 Dec, so it is not drawn from.`
    public static func notDrawnFrom(_ lastDay: PkLocalDate, today: PkLocalDate) -> String {
        "\(self.lastDay(lastDay, today: today)), so it is not drawn from."
    }

    /// Under "No vial": `Logs 300 µg, and no vial goes down`.
    public static func logsWithNoVial(_ amount: GooseReadout) -> String {
        isRecorded(amount) ? "Logs \(amount.text), and no vial goes down" : "No draw is shown and no vial goes down"
    }

    /// Asked when Goose counts the vial as past its last day, or as holding too little: `Was it taken from Vial C?`
    public static func takenQuestion(_ vial: String) -> String { "Was it taken from \(vial)?" }

    /// Beside "Taken" under a stack: `Now, all 3`, `Now, both`. With one dose it is `when` alone.
    public static func takenTogether(_ when: String, doses: Int) -> String {
        doses > 1 ? "\(when), \(doses == 2 ? "both" : "all \(doses)")" : when
    }

    /// The lines above a save button for a dose that is listed under another day than its date: the last line ends with
    /// `, listed under Tue 22 Dec`.
    public static func savedLines(_ lines: [String], listedUnder day: PkLocalDate, today: PkLocalDate) -> [String] {
        guard let last = lines.last else { return [] }
        return lines.dropLast() + ["\(last), listed under \(shortDate(day, today: today))"]
    }

    /// When the sheet is closed half filled: `Keep editing leaves everything as you typed it. Discard drops this dose. Nothing has
    /// been logged, and Vial A has not changed.` `vials` are the ones the doses name.
    public static func closeWithoutLogging(doses: Int, vials: [String]) -> String {
        let what = doses > 1 ? "these \(counted(doses, "dose"))" : "this dose"
        let vial = vials.isEmpty ? "" : ", and \(listed(vials)) \(vials.count == 1 ? "has" : "have") not changed"
        return "Keep editing leaves everything as you typed it. Discard drops \(what). Nothing has been logged\(vial)."
    }

    /// `Discard dose`, `Discard 3 doses`
    public static func discardButton(doses: Int) -> String { doses > 1 ? "Discard \(counted(doses, "dose"))" : "Discard dose" }

    /// Above the buttons after a save that failed: `Not saved. The phone could not write it. Nothing was logged and no vial
    /// changed.` `why` is the core's own reason, when it refused the dose.
    public static func doseNotSaved(_ why: String?) -> String {
        let reason = why.map { $0.hasSuffix(".") ? String($0.dropLast()) : $0 } ?? "The phone could not write it"
        return "Not saved. \(reason). Nothing was logged and no vial changed."
    }

    /// Above the buttons of an open Log sheet, after the app was away and the phone could not write down what is typed.
    public static let typedDoseNotKept = "The phone could not keep this dose for later. Log it before you leave Goose"

    /// Why the core does not take a dose, on every page of both phones: `Vial B has expired`, `Vial A was mixed Fri 18 Dec, after this
    /// dose`. It ends with no full stop: it stands on a button, under a row and in `doseNotSaved`. `vial` is the vial's own name, and
    /// `mixed` the day it was mixed, when the core says it.
    public static func refusal(_ reason: DoseRefusal.Reason, vial: String? = nil, mixed: PkLocalDate? = nil) -> String {
        let named = vial ?? "The vial"
        return switch reason {
        case .noCompound: "Choose a compound"
        case .noAmount: "Enter an amount"
        case .amountNotPositive: "Enter a number above 0"
        case .noSite: "Choose a site"
        case .noTime: "Choose a time"
        case .futureTime: "That time has not happened yet"
        case .skippedTime: "That time did not happen. The clocks went forward"
        case .repeatedTime: "That time happened twice. Choose which one"
        case .expiredLot: hasExpired(named)
        case .lotTooSmall: tooLittleLeft(named)
        case .unitMismatch: vial == nil ? "That unit does not fit this compound" : "\(named) cannot measure that unit"
        case .draftHashMismatch: "Something changed. Read it again, then log it"
        case .unknownLot: "\(named) was not found. Choose another, or No vial"
        case .lotCompoundMismatch: "\(named) holds another compound"
        case .invalidSiteForRoute: "Only an injection has a site"
        case .lotNotForRoute: "\(named) is only for injected doses. Choose No vial, or an injected route"
        case .lotClosed: "\(named) was closed before this dose"
        case .lotNotMixedYet:
            mixed.map { "\(named) was mixed \(shortDate($0, today: $0)), after this dose" } ?? "\(named) was not mixed yet when this dose was taken"
        case .alreadySaved: "This dose is already saved"
        case .slotAlreadyLogged: "The scheduled dose is already logged"
        case .unreadable: "Goose cannot read this dose, so it stays as it is"
        }
    }

    /// The vial holds enough for each dose of a save, and not for all that name it: `Vial C has too little left for all of these doses`.
    public static func tooLittleForAll(_ vial: String) -> String { "\(tooLittleLeft(vial)) for all of these doses" }

    /// Under a recipe's dose whose compound was deleted: `It is not in your library any more. Take it out of the stack`.
    public static func compoundGone() -> String { "It is not in your library any more. Take it out of the stack" }

    /// Beside an open route: `Subcutaneous is usual in Goose`.
    public static func usualRoute(_ route: Route) -> String { "\(self.route(route)) is usual in Goose" }

    /// The line above the button that also keeps the stack: `Also saves the recipe Evening stack`.
    public static func savesRecipe(_ name: String) -> String { "Also saves the recipe \(name)" }

    /// Beside "Note and more": what is set there, in the core's words: `With food, with a note`, or `None`.
    public static func noteAndMore(_ parts: [String]) -> String { parts.isEmpty ? "None" : capitalised(parts.joined(separator: ", ")) }

    /// One save with a compound in it more than once: `Caffeine twice: 100 mg and 100 mg, 200 mg in all`. `total` is `nil` when the
    /// amounts cannot be added up.
    public static func compoundRepeated(_ compound: String, amounts: [GooseReadout], total: GooseReadout?) -> String {
        let often = amounts.count == 2 ? "twice" : "\(amounts.count) times"
        let each = listed(amounts.map { isRecorded($0) ? $0.text : "amount not recorded" })
        return "\(compound) \(often): \(each)\(total.map { ", \($0.text) in all" } ?? "")"
    }

    /// What the save does to a dose that was due: `Marks the 150 mg Caffeine due 09:00 as taken`, `The 150 mg Caffeine due 09:00
    /// stays due`. A dose due on another day than `today` has its date.
    public static func fillsDue(_ amount: GooseReadout, compound: String, due: Int64, taken: Bool, zone: PkZone,
                                today: PkLocalDate) -> String {
        let isToday = PkLocalDate(epochSec: due, zone: zone) == today
        let words = "\(dose(amount, compound: compound)) due \(isToday ? time(due, zone: zone) : dateTime(due, zone: zone, today: today))"
        return taken ? "Marks the \(words) as taken" : "The \(words) stays due"
    }

    /// Over a question about a stack: `3 amounts are far above your usual dose`.
    public static func severalFarAbove(_ count: Int) -> String { "\(count) amounts are far above your usual dose" }

    // MARK: - Other lines

    /// `Last used Sat 5 Dec, 21 days ago`
    public static func lastUsed(_ day: PkLocalDate, today: PkLocalDate) -> String {
        "Last used \(shortDate(day, today: today)), \(ago(day, today: today))"
    }

    /// `Loading Mon 21 Dec`
    public static func loading(_ day: PkLocalDate, today: PkLocalDate) -> String { "Loading \(shortDate(day, today: today))" }

    /// `Mon 21 Dec did not load`
    public static func dayDidNotLoad(_ day: PkLocalDate, today: PkLocalDate) -> String { "\(shortDate(day, today: today)) did not load" }

    /// Why a row of Trends has a value and no change from the week before: `No weekly change. Each day adds up the nights before
    /// it, so two weeks would share nights`.
    static func noWeekChange(_ metric: GooseUncomparedMetric) -> String {
        let why = switch metric {
        case .sleepDebt: "Each day adds up the nights before it, so two weeks would share nights"
        case .sleepConsistency: "Each day rests on 7 nights, so two weeks would share nights"
        case .daytimeStress: "Goose works it out when you look and keeps no day of it"
        }
        return "No weekly change. \(why)"
    }

    /// `7 nights scored, average 72%`
    public static func nightsScored(_ nights: Int, average: Double) -> String {
        GooseFormatter.nights(scored: nights, average: percent(average), imported: 0)
    }

    /// Under a plot whose nights are of two kinds: `7 nights scored, average 72%. 5 imported from WHOOP`. `average` is of the nights
    /// that Goose scored.
    public static func nights(scored: Int, average: GooseReadout, imported: Int) -> String {
        if scored == 0, imported > 0 { return "\(counted(imported, "night")) imported from WHOOP" }
        return "\(counted(scored, "night")) scored, average \(average.text)" + (imported > 0 ? ". \(grouped(String(imported))) imported from WHOOP" : "")
    }

    /// Under a figure that is missing, on its own page: what it needs, and what there was. `HRV needs 25 minutes of clean beats in a
    /// night. This night has 15.` With no count it is the first sentence only.
    public static func needs(_ what: GooseNeeds) -> String {
        let needed: String, had: String?
        switch what {
        case .hrvOfANight(let minutes):
            needed = "HRV needs 25 minutes of clean beats in a night."
            had = minutes.map { "This night has \($0)." }
        case .restingHeartRate(let minutes):
            needed = "This needs 25 minutes of heart rate in a night."
            had = minutes.map { "This night has \($0)." }
        case .recovery(let hasHRV, let hasRestingHeartRate):
            needed = "Recovery needs HRV and resting heart rate."
            switch (hasHRV, hasRestingHeartRate) {
            case (true, true): had = nil
            case (true, false): had = "This night has no resting heart rate."
            case (false, true): had = "This night has no HRV."
            case (false, false): had = "This night has neither."
            }
        case .average(let percent, let span):
            needed = "These need heart rate in 70% of the minutes."
            had = percent.map { "This \(span.rawValue) has \($0)%." }
        case .day(let hours, let isToday):
            needed = "A day's average needs heart rate in 4 hours."
            had = hours.map { isToday ? "Today has it in \($0) so far." : "This day has it in \($0)." }
        }
        return [needed, had].compactMap { $0 }.joined(separator: " ")
    }

    /// Beside a program's interval that Goose proposes: `Every week is usual in Goose`. `nil` when it has none.
    static func usualInGoose(hours: Double?) -> String? {
        wholeMinutes(hours) == nil ? nil : "\(interval(hours: hours)) is usual in Goose"
    }

    /// `1 session`, `No sessions`
    public static func sessions(_ count: Int) -> String { count > 0 ? counted(Int64(count), "session") : "No sessions" }

    /// Beside Sleep performance: `of 8h needed`.
    public static func ofNeeded(minutes: Double) -> String { "of \(duration(minutes: minutes).text) needed" }

    /// Under a time asleep: `91% efficient`.
    public static func efficient(percent number: Double) -> String { "\(percent(number).text) efficient" }
}
