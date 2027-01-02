package com.noop.biohack.format

import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.Route
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.math.abs

// The sentences of `dose-entry.md` and `states.md` that name a dose, a draw, a vial or a program: what a sheet, a card, a
// button or a notice says about one, and what a question says before something goes for good. The rest of `GooseFormatter`
// writes the values in them, and holds `timesUsual`, `takeLine` and `step`. The Swift twin is `GooseFormatterDoses.swift`,
// and the same table holds the two together. Each function here has to be imported by name.
//
// None of these decides anything: what is due, late, expired or five times too much comes from the core.

/** What a button does with a dose. */
enum class GooseDoseAction(internal val word: String) { Log("Log"), Take("Take"), Skip("Skip"), Undo("Undo") }

/** What is left in a vial that a tap drew from. */
data class GooseVialLeft(val vial: String, val left: Double, val unit: DoseUnit)

/** What comes after the doses taken today. */
sealed interface GooseNextDose {
    data class At(val moment: Long) : GooseNextDose

    /** Nothing more is planned today. */
    data object None : GooseNextDose
    data object NoSchedule : GooseNextDose
}

/** Where a step of a titration stands, and why it has not moved. */
sealed interface GooseStepState {
    /** [day] is when the next amount starts, if it is known. */
    data class OnTime(val next: GooseReadout, val left: Int, val day: LocalDate?) : GooseStepState
    data class Missed(val current: GooseReadout, val day: LocalDate, val left: Int, val next: GooseReadout) : GooseStepState
    data class Skipped(val current: GooseReadout, val left: Int, val next: GooseReadout) : GooseStepState
    /** [draw] is for the new dose, from the one vial that can be used. Null with none or several. */
    data class Moved(val to: GooseReadout, val doses: Int, val current: GooseReadout, val draw: GooseDraw?) : GooseStepState
    data class Last(val current: GooseReadout) : GooseStepState
}

/** Why the program form cannot edit a program. */
sealed interface GooseProgramLimit {
    data class Interval(val hours: Double?) : GooseProgramLimit
    data object StepTimes : GooseProgramLimit
    data object StepIntervals : GooseProgramLimit
    data object StepsInCycle : GooseProgramLimit
    data object TrialParts : GooseProgramLimit
}

// ---- Entering a dose ----

/** After a change of unit: `Same dose as 250 µg`. [drawKept] adds `The draw has not changed`. */
fun GooseFormatter.sameDose(dose: GooseReadout, drawKept: Boolean): String =
    "Same dose as ${dose.text}" + if (drawKept) ". The draw has not changed" else ""

/** The member of the same name. It keeps an import of this one compiling. */
@Suppress("EXTENSION_SHADOWED_BY_MEMBER")
fun GooseFormatter.timesUsual(amount: GooseReadout, times: Double): String = this.timesUsual(amount, times)

/** Above a list of vials: `For 0.25 mg Semaglutide (SC Weekly)`. */
fun GooseFormatter.forDose(amount: GooseReadout, compound: String): String = "For ${dose(amount, compound)}"

/** The label of the figure on a vial's form: `Draw for 0.25 mg from Vial A`. */
fun GooseFormatter.drawLabel(dose: GooseReadout?, vial: String): String =
    if (dose == null || !isRecorded(dose)) "Draw from $vial" else "Draw for ${dose.text} from $vial"

/** `Subcutaneous, left thigh`, `Subcutaneous, site not recorded`, `Oral`, `Route not recorded`, `Route not recorded, left thigh` */
fun GooseFormatter.routeAndSite(route: Route?, code: String?): String {
    if (route != null) return this.route(route) + siteInLine(code, route)?.let { ", $it" }.orEmpty()
    val siteName = site(code)?.takeIf { it != GooseFormatter.SITE_NOT_RECORDED }
    return if (siteName != null) "Route not recorded, ${siteName.take(1).lowercase(java.util.Locale.US) + siteName.drop(1)}" else "Route not recorded"
}

/** A dose of a stack by its place, from 1: `Dose 3`, and in the list `Dose 3, set below`. */
fun GooseFormatter.doseNumber(place: Int, setBelow: Boolean = false): String = "Dose $place${if (setBelow) ", set below" else ""}"

/** `Removed 200 mg L-Theanine` */
fun GooseFormatter.removedDose(amount: GooseReadout, compound: String): String = "Removed ${dose(amount, compound)}"

/** Under a site that was used in the last 7 days: `Used Fri 25 Dec, 1 day ago`. */
fun GooseFormatter.siteUsed(day: LocalDate, today: LocalDate): String = "Used ${shortDate(day, today)}, ${ago(day, today)}"

/** `Right thigh is next`, a suggestion and never a record. Null without a site. */
fun GooseFormatter.siteNext(code: String?): String? =
    site(code)?.takeIf { it != GooseFormatter.SITE_NOT_RECORDED }?.let { "$it is next" }

/** Under "Now" between 00:00 and 04:00: `Listed under Tue 22 Dec`. */
fun GooseFormatter.listedUnder(day: LocalDate, today: LocalDate): String = "Listed under ${shortDate(day, today)}"

/**
 * Under the ruler while a dose is edited: `Before this edit: 0.25 mg, drawn as 5 units. Vial A goes down by 0.05 mg more`.
 * [change] is how much more the same vial gives now, below 0 for less.
 */
fun GooseFormatter.beforeEdit(amount: GooseReadout, draw: GooseDraw, change: Double, unit: DoseUnit): String {
    val before = "Before this edit: ${amount.text}" + if (draw.hasDraw) ", drawn as ${draw.value.text}" else ""
    if (!draw.hasDraw || !change.isFinite() || abs(change) < 1e-9) return before
    val size = figures(abs(change), decimals = 3)
    return "$before. ${draw.vial} goes down by $size ${unit.symbol} ${if (change > 0) "more" else "less"}"
}

// ---- A vial ----

/** `30 days after mixing` */
fun GooseFormatter.afterMixing(days: Int): String = "${counted(days.toLong(), "day")} after mixing"

/** The label of Save while the full amount is too small: `Enter at least 3.25 mg`. */
fun GooseFormatter.enterAtLeast(number: Double, unit: DoseUnit): String = "Enter at least ${leastAmount(number, unit).text}"

/** `Its last day was Mon 14 Dec` */
fun GooseFormatter.lastDay(day: LocalDate, today: LocalDate): String = "Its last day was ${shortDate(day, today)}"

/** `Vial B has expired, use by Mon 14 Dec` */
fun GooseFormatter.vialExpired(vial: String, lastDay: LocalDate, today: LocalDate): String =
    "$vial has expired, use by ${shortDate(lastDay, today)}"

/** `Already taken from Vial B, which has expired. Its last day was Mon 14 Dec` */
fun GooseFormatter.takenFromExpired(vial: String, lastDay: LocalDate, today: LocalDate): String =
    "Already taken from $vial, which has expired. ${this.lastDay(lastDay, today)}"

/** The title of a refusal: `Vial B has expired`. */
fun GooseFormatter.hasExpired(vial: String): String = "$vial has expired"

/** The title of a refusal: `Vial C has too little left`. */
fun GooseFormatter.tooLittleLeft(vial: String): String = "$vial has too little left"

/** Over the amount from `amountLeft` with its `typed`: `Left in Vial C`. */
fun GooseFormatter.leftIn(vial: String): String = "Left in $vial"

/** Under "Choose a vial": `2 can be used`. */
fun GooseFormatter.canBeUsed(vials: Int): String = "$vials can be used"

/** Under "No vial" when the user chose none and one could give the dose: `Vial A can be used`. */
fun GooseFormatter.vialCanBeUsed(vial: String): String = "$vial can be used"

/** Beside a vial while several can be used: `5 mg/mL, chosen from 2`. With one it is the strength alone. */
fun GooseFormatter.chosenFrom(strength: GooseReadout, vials: Int): String =
    if (vials > 1) "${strength.text}, chosen from $vials" else strength.text

/** In the Vial pane, where two vials can be alike: `Mixed Tue 1 Dec, 3 doses left, then empty`. [useBy] as in `dosesLeft`. */
fun GooseFormatter.mixedRow(mixed: LocalDate?, doses: Int, useBy: LocalDate?, today: LocalDate): String {
    val date = if (mixed == null) "Mixing date not recorded" else "Mixed ${shortDate(mixed, today)}"
    return "$date, ${dosesLeft(doses, useBy, today)}"
}

/**
 * Under a vial's name in the list of vials: `BPC-157, mixed Tue 1 Dec`. For a vial with no water show the compound alone: its
 * draw line says that it is not mixed.
 */
fun GooseFormatter.vialListed(compound: String, mixed: LocalDate?, today: LocalDate): String =
    "$compound, " + if (mixed == null) "mixing date not recorded" else "mixed ${shortDate(mixed, today)}"

/** `Closed Sun 20 Dec`, for a dose already taken from it. */
fun GooseFormatter.closedOn(day: LocalDate, today: LocalDate): String = "Closed ${shortDate(day, today)}"

/** Under the name of a new vial: `New vial, BPC-157. Mark it E`. [compound] is null until it is chosen. */
fun GooseFormatter.newVial(vial: String, compound: String?): String {
    val mark = if (vial.startsWith("Vial ") && vial.length > 5) vial.drop(5) else vial
    return "New vial${if (compound == null) "" else ", $compound"}. Mark it $mark"
}

/** The error under Name. [vial] is the one that has it: `Vial B already has this name`. */
fun GooseFormatter.nameTaken(vial: String): String = "$vial already has this name"

/** Under "Left now" when the full amount changed: `Was 9.75 mg, 0.25 mg already drawn`. */
fun GooseFormatter.leftWas(left: Double, drawn: Double, unit: DoseUnit): String =
    "Was ${amountLeft(left, unit).text}, ${leastAmount(drawn, unit).text} already drawn"

/** `9.75 of 10 mg left` */
fun GooseFormatter.leftOfFull(left: Double, full: Double, unit: DoseUnit): String =
    "${amountLeft(left, unit).parts[0].number} of ${amount(number = full, unit = unit).text} left"

/** The same as a value in a row: `9.75`, and beside it `of 10 mg left`. */
fun GooseFormatter.leftValue(left: Double, full: Double, unit: DoseUnit): GooseReadout {
    val shown = vialBalance(left, unit.symbol)
    if (!isRecorded(shown)) return shown
    return GooseReadout(listOf(GooseReadoutPart(shown.parts[0].number, "of ${amount(number = full, unit = unit).text} left")))
}

/** Beside "Left now" for a new vial, which starts full: `Full, 5 mg`, and `Full` while nothing is typed. */
fun GooseFormatter.fullVial(amount: GooseReadout?): String = if (amount == null) "Full" else "Full, ${amount.text}"

/** Over the second of two strengths in the question about a new vial: `Vial E, typed now`. */
fun GooseFormatter.typedNow(vial: String): String = "$vial, typed now"

/** On the row of a vial whose count is too high: `1 dose with no amount is not counted`. Null when there is none. */
fun GooseFormatter.notCounted(doses: Int): String? =
    if (doses > 0) "${counted(doses.toLong(), "dose")} with no amount ${if (doses == 1) "is" else "are"} not counted" else null

// ---- Buttons ----

/** `Log 120 mg`, `Take 0.25 mg`, or `Log without amount`. For the one dose of a stack that was not saved too: `Take 250 µg`. */
fun GooseFormatter.button(action: GooseDoseAction, amount: GooseReadout): String =
    "${action.word} ${if (isRecorded(amount)) amount.text else "without amount"}"

/** `Take 3 doses`, `Skip 2 doses`, `Undo 2 doses` */
fun GooseFormatter.button(action: GooseDoseAction, doses: Int): String = "${action.word} ${counted(doses.toLong(), "dose")}"

/** `Log 120 mg Caffeine again` */
fun GooseFormatter.logAgainButton(amount: GooseReadout, compound: String): String = "Log ${closed(dose(amount, compound))} again"

/** `Delete 0.25 mg, Sat 19 Dec, 21:00`, with the time it was logged at, or `Delete dose, amount not recorded, …`. */
fun GooseFormatter.deleteDoseButton(
    amount: GooseReadout,
    moment: Long,
    zone: ZoneId,
    today: LocalDate,
    loggedOffsetSec: Int? = null,
    place: String? = null,
): String {
    val time = doseDateTime(moment, zone, today, loggedOffsetSec, place)
    return "Delete ${if (isRecorded(amount)) amount.text else "dose, amount not recorded"}, $time"
}

/** `Delete Vial B` */
fun GooseFormatter.deleteButton(name: String): String = "Delete $name"

/** `Delete the BPC-157 program` */
fun GooseFormatter.deleteProgramButton(compound: String): String = "Delete the $compound program"

/** `Save 0.5 mg/mL` */
fun GooseFormatter.saveStrengthButton(strength: GooseReadout): String = "Save ${strength.text}"

/** `Use Vial E` */
fun GooseFormatter.useVialButton(vial: String): String = "Use $vial"

/** `Keep Vial A` */
fun GooseFormatter.keepVialButton(vial: String): String = "Keep $vial"

/** `I already took this dose from Vial B` */
fun GooseFormatter.tookFromButton(vial: String): String = "I already took this dose from $vial"

/** `Use Wed 23 Dec, 01:00` */
fun GooseFormatter.useTimeButton(moment: Long, zone: ZoneId, today: LocalDate): String = useTimeButton(dateTime(moment, zone, today))

fun GooseFormatter.useTimeButton(formattedTime: String): String = "Use $formattedTime"

// ---- A dose that is due ----

/** `2 doses due` */
fun GooseFormatter.dosesDue(count: Int): String = "${counted(count.toLong(), "dose")} due"

/** Under the name of a dose on a due card: `0.25 mg, subcutaneous`. */
fun GooseFormatter.doseRow(amount: GooseReadout, route: Route): String = "${amount.text}, ${inSentence(route)}"

/**
 * In place of `takeLine` while a vial has to be chosen: `Choose a vial for BPC-157 to take both`. [compounds] are those that wait for
 * one, [doses] is how many are on the card.
 */
fun GooseFormatter.chooseVial(compounds: List<String>, doses: Int): String =
    "Choose a vial for ${listed(compounds)} to take ${if (doses == 1) "it" else if (doses == 2) "both" else "all $doses"}"

/** Over a due dose and one that was logged by hand near its time: `You logged a different amount of Semaglutide (SC Weekly).` */
fun GooseFormatter.loggedDifferent(compound: String): String = "You logged a different amount of $compound."

/** `Due since 21:30`, or `Overdue since 21:00`. */
fun GooseFormatter.dueSince(moment: Long, zone: ZoneId, overdue: Boolean): String =
    "${if (overdue) "Overdue" else "Due"} since ${time(moment, zone)}"

/** The last line of another card while a dose is due: `Also due: 250 µg BPC-157, since 21:30`. */
fun GooseFormatter.alsoDue(amount: GooseReadout, compound: String, since: Long, zone: ZoneId): String =
    "Also due: ${dose(amount, compound)}, since ${time(since, zone)}"

/** Under the due card, and also with nothing due: `1 program cannot be read. A dose of it may be due`. Null when each was read. */
fun GooseFormatter.programsNotRead(count: Int): String? =
    if (count > 0) "${counted(count, "program")} cannot be read. A dose of ${if (count == 1) "it" else "them"} may be due" else null

/** In the widget: `250 µg, due since 21:30`, `250 µg, overdue since 21:30`, or `250 µg, snoozed until 21:45`. */
fun GooseFormatter.widgetDose(amount: GooseReadout, due: Long, overdue: Boolean, snoozedUntil: Long?, zone: ZoneId): String {
    if (snoozedUntil != null) return "${amount.text}, snoozed until ${time(snoozedUntil, zone)}"
    return "${amount.text}, ${if (overdue) "overdue" else "due"} since ${time(due, zone)}"
}

/** In the widget while nothing is due: `250 µg, next at 21:30`, `0.25 mg, next Sat 26 Dec, 21:00`. */
fun GooseFormatter.widgetNext(amount: GooseReadout, next: Long, zone: ZoneId, today: LocalDate): String =
    "${amount.text}, ${nextDose(next, zone, today)}"

/** A dose still to come: `Wed 23 Dec, 01:00, in 4 hours`. */
fun GooseFormatter.comingUp(moment: Long, now: Long, zone: ZoneId, today: LocalDate): String =
    "${dateTime(moment, zone, today)}, ${within(moment, now)}"

/** Under "Choose a time", when a missed dose is logged later: `Was due 21:30`. */
fun GooseFormatter.wasDue(moment: Long, zone: ZoneId): String = "Was due ${time(moment, zone)}"

/** The Doses row on Today: `4 taken, next at 21:30`, `4 taken, none due`, `4 taken, no schedule`. */
fun GooseFormatter.dosesToday(taken: Int, next: GooseNextDose, zone: ZoneId): String {
    val after = when (next) {
        is GooseNextDose.At -> "next at ${time(next.moment, zone)}"
        GooseNextDose.None -> "none due"
        GooseNextDose.NoSchedule -> "no schedule"
    }
    return "$taken taken, $after"
}

/**
 * The same for a day that is over: `4 taken, 1 missed`. A late dose is among [taken]. What is 0 is left out, and null is a day with
 * none of them.
 */
fun GooseFormatter.dosesThatDay(taken: Int, skipped: Int, missed: Int): String? =
    listOf(taken to "taken", skipped to "skipped", missed to "missed").filter { it.first > 0 }
        .joinToString(", ") { "${it.first} ${it.second}" }.ifEmpty { null }

// ---- A dose that was saved ----

/** The title of a notice: `Took 2 doses at 21:35`. */
fun GooseFormatter.tookDoses(doses: Int, moment: Long, zone: ZoneId): String =
    "Took ${counted(doses.toLong(), "dose")} at ${doseTime(moment, zone)}"

/** The title of a notice: `Skipped 2 doses`. */
fun GooseFormatter.skippedDoses(doses: Int): String = "Skipped ${counted(doses.toLong(), "dose")}"

/** In "Can be undone": `Logged 120 mg Caffeine`. [name] is a text of `dose`. */
fun GooseFormatter.doseLogged(name: String): String = "Logged $name"

/** The title of the notice after an edit: `Saved Vial A`. */
fun GooseFormatter.savedNotice(name: String): String = "Saved $name"

/** `2 of 3 saved` */
fun GooseFormatter.savedInPart(saved: Int, of: Int): String = "$saved of $of saved"

/** In the card of a stack saved in part: `Saved 22:36, 0.25 mg from Vial A`. */
fun GooseFormatter.savedAt(moment: Long, amount: GooseReadout, vial: String?, zone: ZoneId): String =
    "Saved ${doseTime(moment, zone)}, ${amount.text}" + if (vial == null) "" else " from $vial"

/** A taken dose in a list: `21:02, subcutaneous, no vial`. A route that is not injected names no vial. */
fun GooseFormatter.takenRow(
    moment: Long,
    route: Route,
    vial: String?,
    zone: ZoneId,
    loggedOffsetSec: Int? = null,
    place: String? = null,
): String = listOfNotNull(
    doseTime(moment, zone, loggedOffsetSec, place),
    inSentence(route),
    vial ?: if (isInjected(route)) "no vial" else null,
).joinToString(", ")

/** Keep both clocks at the capture offset. Only the actual dose carries the picker choice. */
fun GooseFormatter.lateDose(taken: Long, due: Long, amount: GooseReadout, zone: ZoneId, loggedOffsetSec: Int? = null): String {
    val clock = loggedOffsetSec?.let(ZoneOffset::ofTotalSeconds) ?: zone
    val whenTaken = time(taken, clock) + doseOccurrence(taken, zone, loggedOffsetSec)
    return "$whenTaken, due ${time(due, clock)}, ${amount.text}"
}

/**
 * A day of the calendar read aloud: `Thu 17 Dec, 3 taken, 2 of them late`, `Tue 22 Dec, today, 2 taken, 1 planned`. [late]
 * are among [taken].
 */
fun GooseFormatter.dayCounts(
    day: LocalDate,
    today: LocalDate,
    taken: Int,
    late: Int,
    skipped: Int,
    missed: Int,
    planned: Int,
): String {
    val parts = mutableListOf(shortDate(day, today))
    if (day == today) parts += "today"
    if (taken == 1 && late == 1) {
        parts += "1 taken late"
    } else {
        if (taken > 0) parts += "$taken taken"
        if (late > 0) parts += "$late of them late"
    }
    if (skipped > 0) parts += "$skipped skipped"
    if (missed > 0) parts += "$missed missed"
    if (planned > 0) parts += "$planned planned"
    return parts.joinToString(", ")
}

/** A row over the doses of one month in the calendar: `December so far`, and `November 2026` for one that is over. */
fun GooseFormatter.monthSoFar(month: LocalDate, today: LocalDate): String {
    val name = this.month(month.year, month.monthValue)
    return if (month.year == today.year && month.monthValue == today.monthValue) "${name.substringBefore(' ')} so far" else name
}

/**
 * Under a taken dose in the calendar's day: `21:00, 0.25 mg, abdomen, upper left`, `07:30, 5 g`. A site that was not recorded is left out:
 * the dose's own page says that.
 */
fun GooseFormatter.takenSlot(
    moment: Long, amount: GooseReadout, site: String?, zone: ZoneId, loggedOffsetSec: Int? = null, place: String? = null,
): String {
    val where = this.site(site)?.takeIf { it != GooseFormatter.SITE_NOT_RECORDED }?.let { ", ${it.replaceFirstChar(Char::lowercaseChar)}" }.orEmpty()
    return "${doseTime(moment, zone, loggedOffsetSec, place)}, ${amount.text}$where"
}

/** Under "Log the missed dose": `250 µg BPC-157, for Sat 12 Dec`. */
fun GooseFormatter.missedDose(amount: GooseReadout, compound: String, day: LocalDate, today: LocalDate): String =
    "${dose(amount, compound)}, for ${shortDate(day, today)}"

// ---- A step, and a program ----

/** On a vial's form: `Step 1 of 3 of its program`. */
fun GooseFormatter.stepOfProgram(step: Int, of: Int): String = "Step $step of $of of its program"

/** `Step 1 of 3, 0.25 mg` */
fun GooseFormatter.stepLine(step: Int, of: Int, amount: GooseReadout): String = "Step $step of $of, ${amount.text}"

/** `6 of 8 doses` */
fun GooseFormatter.stepDoses(logged: Int, of: Int): String = "$logged of ${counted(of.toLong(), "dose")}"

/** The same at the right of a program's row. */
fun GooseFormatter.stepDosesValue(logged: Int, of: Int): GooseReadout = GooseReadout(listOf(GooseReadoutPart(stepDoses(logged, of))))

/** In the list of a program's steps: `Step 1, 0.25 mg`. */
fun GooseFormatter.stepName(step: Int, amount: GooseReadout): String = "Step $step, ${amount.text}"

/** Under a step that is still to come: `After step 1`. */
fun GooseFormatter.afterStep(step: Int): String = "After step $step"

/** Over the figure of a program: `One dose, next at 21:30`, and `One dose` when none is to come. */
fun GooseFormatter.oneDose(next: Long?, zone: ZoneId, today: LocalDate): String =
    if (next == null) "One dose" else "One dose, ${nextDose(next, zone, today)}"

/**
 * `Moves to 0.5 mg after 2 more doses, from Sat 9 Jan`, `Still 0.25 mg. Sat 2 Jan was missed, so 1 dose is left before
 * 0.5 mg`, `Moved up to 0.5 mg after 8 doses of 0.25 mg. From Vial A, 0.5 mg is 10 units, 0.1 mL on U-100, at 5 mg/mL`,
 * `Stays at 1 mg until you change or end it`.
 */
fun GooseFormatter.stepState(state: GooseStepState, today: LocalDate): String {
    fun held(current: GooseReadout, reason: String, left: Int, next: GooseReadout): String =
        "Still ${current.text}. $reason, so ${counted(left.toLong(), "dose")} ${if (left == 1) "is" else "are"} left before ${next.text}"
    return when (state) {
        is GooseStepState.OnTime -> {
            val from = if (state.day == null) "" else ", from ${shortDate(state.day, today)}"
            "Moves to ${state.next.text} after ${state.left} more ${if (state.left == 1) "dose" else "doses"}$from"
        }
        is GooseStepState.Missed -> held(state.current, "${shortDate(state.day, today)} was missed", state.left, state.next)
        is GooseStepState.Skipped -> held(state.current, "A skipped dose does not count", state.left, state.next)
        is GooseStepState.Moved -> {
            val moved = "Moved up to ${state.to.text} after ${counted(state.doses.toLong(), "dose")} of ${state.current.text}"
            val sentence = state.draw?.let { drawFrom(it, state.to) }
            if (sentence == null) moved else "$moved. $sentence"
        }
        is GooseStepState.Last -> "Stays at ${state.current.text} until you change or end it"
    }
}

/**
 * In the place of Edit: `Goose follows this program, but its form cannot edit it: it repeats every 36 hours. To change it,
 * add a new program and end this one`.
 */
fun GooseFormatter.programNotEditable(limit: GooseProgramLimit): String {
    val reason = when (limit) {
        is GooseProgramLimit.Interval ->
            if (wholeMinutes(limit.hours) == null) "its interval is not recorded"
            else "it repeats ${howOften(GooseHowOften.Interval(limit.hours))}"
        GooseProgramLimit.StepTimes -> "its steps have different times"
        GooseProgramLimit.StepIntervals -> "its steps are not equally far apart"
        GooseProgramLimit.StepsInCycle -> "it has steps inside its days on and off"
        GooseProgramLimit.TrialParts -> "its trial does not have three parts"
    }
    return "Goose follows this program, but its form cannot edit it: $reason. To change it, add a new program and end this one"
}

// ---- Notices after a delete ----

/** `Deleted 0.25 mg Semaglutide (SC Weekly), Sat 19 Dec, 21:00`, with the time it was logged at. */
fun GooseFormatter.deletedDose(
    amount: GooseReadout,
    compound: String,
    moment: Long,
    zone: ZoneId,
    today: LocalDate,
    loggedOffsetSec: Int? = null,
    place: String? = null,
): String = "Deleted ${dose(amount, compound)}, ${doseDateTime(moment, zone, today, loggedOffsetSec, place)}"

/** Anything else with a time: `Deleted Cycling, Sat 19 Dec, 17:00`. */
fun GooseFormatter.deletedEntry(name: String, moment: Long, zone: ZoneId, today: LocalDate): String =
    "Deleted $name, ${dateTime(moment, zone, today)}"

/** `Deleted Vial B` */
fun GooseFormatter.deleted(name: String): String = "Deleted $name"

/** `Deleted the BPC-157 program` */
fun GooseFormatter.deletedProgram(compound: String): String = "Deleted the $compound program"

/** `Vial A is back to 10 mg` */
fun GooseFormatter.vialBackTo(vial: String, left: Double, unit: DoseUnit): String =
    "$vial is back to ${amountLeft(left, unit).text}"

/** `Vial A has 9.5 mg left` */
fun GooseFormatter.vialHasLeft(vial: String, left: Double, unit: DoseUnit): String =
    "$vial has ${vialBalance(left, unit.symbol).text} left"

/** The same for every vial that one tap drew from: `Vial A has 9.5 mg left, Vial C has 0.5 mg`. Empty with none. */
fun GooseFormatter.vialsHaveLeft(vials: List<GooseVialLeft>): String = vials.mapIndexed { index, one ->
    if (index == 0) vialHasLeft(one.vial, one.left, one.unit) else "${one.vial} has ${vialBalance(one.left, one.unit.symbol).text}"
}.joinToString(", ")

/**
 * The detail of a notice with an Undo: what changed, then `Undo here, or in Can be undone for 15 minutes`. [changes] are sentences without
 * a full stop.
 */
fun GooseFormatter.withUndo(changes: List<String>): String =
    (changes.filter { it.isNotEmpty() } + "Undo here, or in Can be undone for 15 minutes").joinToString(". ")

/** `13 logged doses stay`. Null when there are none. */
fun GooseFormatter.dosesStay(count: Int): String? =
    if (count > 0) "${counted(count.toLong(), "logged dose")} ${if (count == 1) "stays" else "stay"}" else null

/** `5 logged doses still name it`. Null when there are none. */
fun GooseFormatter.dosesStillName(count: Int): String? =
    if (count > 0) "${counted(count.toLong(), "logged dose")} still ${if (count == 1) "names" else "name"} it" else null

/** After a compound was deleted: `Its program and Vial C went with it. 13 logged doses stay`. Null when it had nothing. */
fun GooseFormatter.wentWith(programs: Int, vials: List<String>, doses: Int): String? {
    val own = when {
        programs <= 0 -> emptyList<String>()
        programs == 1 -> listOf("Its program")
        else -> listOf("Its $programs programs")
    }
    val gone = own + vials
    val sentences = listOfNotNull(if (gone.isEmpty()) null else "${listed(gone)} went with it", dosesStay(doses))
    return if (sentences.isEmpty()) null else sentences.joinToString(". ")
}

/**
 * After a meal was deleted while the dose journal could not be opened: `Deleted Filter coffee, Tue 22 Dec, 07:45. The dose
 * journal is not open, so this cannot be undone. Any dose from this meal goes when the journal opens. One that you changed or
 * gave a note stays`. With the journal open it is [deletedEntry] and [wentWith], and there is an Undo.
 */
fun GooseFormatter.deletedMealJournalShut(name: String, moment: Long, zone: ZoneId, today: LocalDate): String = listOf(
    deletedEntry(name, moment, zone, today),
    "The dose journal is not open, so this cannot be undone",
    "Any dose from this meal goes when the journal opens",
    "One that you changed or gave a note stays",
).joinToString(". ")

/** What is in the way of an Undo when it is a dose that cannot be read, as the core names it. */
private const val UNREADABLE_DOSE = "a dose that cannot be read"

/**
 * After an Undo of a missed dose that was logged: `Undone. Sat 12 Dec is missed again`. These five are the title of the notice after
 * an Undo. A vial that changed stands under it, from `vialBackTo`. In Swift all five are `undone`, told apart by the name of the
 * parameter, which Kotlin cannot do.
 */
fun GooseFormatter.undoneMissed(day: LocalDate, today: LocalDate): String = "Undone. ${shortDate(day, today)} is missed again"

/**
 * After an Undo of due doses that were taken or skipped: `Undone. 250 µg BPC-157 is due again`, `Undone. 2 doses are due again`.
 * [doses] are texts of `dose`.
 */
fun GooseFormatter.undoneDue(doses: List<String>): String = undone(doses, "is due again", "are due again")

/**
 * After an Undo of anything else that was added: `Undone. 120 mg Caffeine is gone`, `Undone. 3 doses are gone`. When not all of them
 * are doses, [areDoses] is false: `Undone. 2 entries are gone`.
 */
fun GooseFormatter.undoneAdded(names: List<String>, areDoses: Boolean = true): String =
    undone(names, "is gone", "are gone", if (areDoses) "dose" else "entry")

/** After an Undo of a delete: `Undone. Vial B is back`. */
fun GooseFormatter.undoneDeleted(name: String): String = undone(listOf(name), "is back", "")

/** After an Undo of an edit: `Undone. Vial A is as it was`. */
fun GooseFormatter.undoneChanged(name: String): String = undone(listOf(name), "is as it was", "")

/** Several are only counted. With nothing to name, or one name that is blank, it is `Undone`. */
private fun undone(names: List<String>, one: String, more: String, word: String = "dose"): String {
    val name = names.firstOrNull() ?: return "Undone"
    if (names.size > 1) return "Undone. ${GooseFormatter.counted(names.size, word)} $more"
    if (name.isBlank()) return "Undone"
    return "Undone. ${GooseFormatter.closed(name)} $one"
}

/**
 * `Not undone. Vial A was changed again at 21:12. Undo that first`. Nobody can undo a dose that cannot be read first, so for that one
 * it is `Not undone. A dose that Goose cannot read is in the way, and it stays as it is`.
 */
fun GooseFormatter.notUndone(name: String, moment: Long, zone: ZoneId): String =
    if (name == UNREADABLE_DOSE) "Not undone. A dose that Goose cannot read is in the way, and it stays as it is"
    else "Not undone. $name was changed again at ${time(moment, zone)}. Undo that first"

// ---- A restore that was taken back ----

/** Over [restoreTakenBack]. */
val GooseFormatter.restoreTakenBackTitle: String get() = "Restore not finished"

/** Once, on the first page after a start that found a restore half done and put the data from before it back. */
val GooseFormatter.restoreTakenBack: String
    get() = "Goose could not finish the last restore, so your nights and your doses are the ones from before it. " +
        "Restore the backup again if you want it."

// ---- What the open journal did not do ----

/** A read that failed while the journal is open. The page says it where the rows would be, and the rest goes on. */
val GooseFormatter.journalNotRead: String get() = "Goose could not read this from your dose journal"

/**
 * A write that failed while the journal is open. What was being saved stands before it: `Not saved. Goose could not …`. The cause goes
 * to the log and to no page.
 */
val GooseFormatter.journalNotWritten: String get() = "Goose could not write this to your dose journal. Try again"

/** A save of several parts that stopped half way: `Saved: caffeine. Not saved: meal time and answers`. */
fun GooseFormatter.savedAndNot(saved: List<String>, notSaved: List<String>): String = listOfNotNull(
    if (saved.isEmpty()) null else "Saved: ${listed(saved)}",
    if (notSaved.isEmpty()) null else "Not saved: ${listed(notSaved)}",
).joinToString(". ")

/** A step on the card of a journal that does not open, when the core has no words of its own for what stopped it. */
val GooseFormatter.stepDidNotWork: String get() = "That did not work. Try again"

/** Beside every way out to a file. Nothing that Goose writes is encrypted. */
val GooseFormatter.anyoneCanRead: String get() = "Anyone who has the file can read it."

// ---- A backup without the doses ----

/**
 * Why the doses are not in a backup, one of the first three. It is kept with the backup, for the question before a restore of it. [title]
 * is that of the journal's hold: `The dose journal did not open: Journal damaged`. The last one is for a backup that says nothing of
 * it, from an older build or another app.
 */
fun GooseFormatter.journalDidNotOpen(title: String): String = "The dose journal did not open: $title"
val GooseFormatter.journalNotUpdatedYet: String get() = "Goose had not updated the dose journal yet"
val GooseFormatter.journalNotReadable: String get() = "Goose could not read the dose journal"
val GooseFormatter.noJournalInIt: String get() = "It has no dose journal in it"

/** `This backup is without your doses. Goose had not updated the dose journal yet.` The Backup page says it of the [last] one. */
fun GooseFormatter.withoutDoses(why: String, last: Boolean = false): String =
    "${if (last) "The last" else "This"} backup is without your doses. $why."

/** Why a backup without doses is not saved in the file that the user chose. What the page says of every export that failed stands behind it. */
fun GooseFormatter.fullerBackupStays(why: String): String =
    "This backup would be without your doses. $why. The file you chose is a backup that has doses, so choose a new one"

/** In the question before a restore of a backup without doses, after what the restore replaces. */
fun GooseFormatter.restoreWithoutDoses(why: String): String = withoutDoses(why) +
    " The doses on this phone stay, and those that Goose works out from your meals follow the meals in the backup."

// ---- What cannot be undone ----

/** `Delete the BPC-157 program?` */
fun GooseFormatter.deleteProgramQuestion(compound: String): String = "Delete the $compound program?"

/**
 * `Its doses to come go. 13 logged doses stay. This cannot be undone.` In these texts a sentence whose number is 0 is left
 * out.
 */
fun GooseFormatter.deleteProgramWarning(doses: Int): String = warning("Its doses to come go", dosesStay(doses))

/** `Delete the preset 200 mg Caffeine?` */
fun GooseFormatter.deletePresetQuestion(amount: GooseReadout, compound: String): String =
    "Delete the preset ${dose(amount, compound)}?"

/** May Goose tell the strap what it has saved: the question, in Setup and on the Strap page. */
fun GooseFormatter.tellStrapQuestion(): String = "${tellStrap()}?"

/** The same as the name of the choice, once it is made. */
fun GooseFormatter.tellStrap(): String = "Tell the strap what is saved"

/** What the choice costs, each in full. The question shows both. */
fun GooseFormatter.tellStrapCost(on: Boolean): String =
    if (on) "On: t${tellStrapNow(on = true).drop(1)}" else "Off: ${tellStrapNow(on = false)}"

/** Under the switch: what the present state costs. */
fun GooseFormatter.tellStrapNow(on: Boolean): String = if (on) {
    "The strap may free the memory of what Goose has saved. Those hours can then not be read from the strap again, " +
        "by Goose or by the WHOOP app."
} else {
    "Goose reads only the oldest part of the strap's history. Last night does not arrive."
}

/** Under "Last full sync" while the choice is not offered. */
fun GooseFormatter.tellStrapNotOffered(): String =
    "Goose reads only the oldest part of the strap's history. Last night does not arrive yet."

/** `Turn on` and `Leave off`, under the question. */
fun GooseFormatter.tellStrapButton(on: Boolean): String = if (on) "Turn on" else "Leave off"

/** On the strap page, from the first sign of a raw recording that no capture asked for until a sync without one. */
fun GooseFormatter.rawRecordingGoesOn(): String =
    "The strap records raw data that no capture asked for, and that fills its memory. Goose asks it to stop at each connect and after each sync."

/** `Forget WHOOP MG?` */
fun GooseFormatter.forgetStrapQuestion(name: String): String = "Forget $name?"

/** `Remove everything from WHOOP?` */
fun GooseFormatter.removeSourceQuestion(name: String): String = "Remove everything from $name?"

/** `28 nights and 4 sessions go. What your strap recorded stays. This cannot be undone.` */
fun GooseFormatter.removeSourceWarning(nights: Int, sessions: Int): String {
    val gone = counts(nights to "night", sessions to "session")
    return warning(
        if (gone.isEmpty()) null else "$gone ${if (nights + sessions == 1) "goes" else "go"}",
        "What your strap recorded stays",
    )
}

/** `Remove 28 nights`, or the sessions when there are no nights. */
fun GooseFormatter.removeSourceButton(nights: Int, sessions: Int): String =
    "Remove ${if (nights > 0) counted(nights.toLong(), "night") else counted(sessions.toLong(), "session")}"

/** `Restore the backup of Mon 21 Dec?` */
fun GooseFormatter.restoreQuestion(day: LocalDate, today: LocalDate): String = "Restore the backup of ${shortDate(day, today)}?"

/** `It replaces everything on this phone. 4 doses and 1 night are newer than the backup and will go. This cannot be undone.` */
fun GooseFormatter.restoreWarning(doses: Int, nights: Int): String {
    val newer = counts(doses to "dose", nights to "night")
    return warning(
        "It replaces everything on this phone",
        if (newer.isEmpty()) null else "$newer ${if (doses + nights == 1) "is" else "are"} newer than the backup and will go",
    )
}

private fun warning(vararg sentences: String?): String =
    (sentences.filterNotNull() + "This cannot be undone").joinToString(" ") { "$it." }

/** `28 nights and 4 sessions`, without the ones that are 0. */
private fun counts(vararg things: Pair<Int, String>): String =
    GooseFormatter.listed(things.filter { it.first > 0 }.map { GooseFormatter.counted(it.first.toLong(), it.second) })

// ---- On board ----

/**
 * Under the rows of "On board", for the compounds that are too low for a row: `Under 1% of a dose left: Ashwagandha
 * (Withanolides) and Caffeine`. Null when there are none. The core decides which.
 */
fun GooseFormatter.almostGone(compounds: List<String>): String? =
    if (compounds.isEmpty()) null else "Under 1% of a dose left: ${listed(compounds)}"

/** The title of the levels at another moment: `On board at 21:00`. */
fun GooseFormatter.onBoardAt(moment: Long, zone: ZoneId): String = "On board at ${time(moment, zone)}"

/** Under a level at another moment, where its row does not say which: `At 23:00`. */
fun GooseFormatter.at(moment: Long, zone: ZoneId): String = "At ${time(moment, zone)}"

/** `This dose adds 95 mg est.`, with the text of `level`. */
fun GooseFormatter.doseAdds(level: GooseReadout): String = "This dose adds ${level.text}"

/** Under the preview: `Range at bed 106 to 190 mg est.`, with the text of `levelRange`. */
fun GooseFormatter.rangeAtBed(range: GooseReadout): String = "Range at bed ${range.text}"

/** In the sheet that chooses a compound: `83 mg est. now`, and with a limit `83 mg est. now, limit 50 mg at bed`. */
fun GooseFormatter.levelNow(level: GooseReadout, limitAtBed: GooseReadout? = null): String =
    "${level.text} now" + if (limitAtBed == null) "" else ", limit ${limitAtBed.text} at bed"

/** The same on a past day: `65 mg est. at 23:00`. */
fun GooseFormatter.levelAt(level: GooseReadout, moment: Long, zone: ZoneId): String = "${level.text} at ${time(moment, zone)}"

/** Under a level at bed that has a limit: `Above 50 mg`, or `Under 50 mg`. */
fun GooseFormatter.againstLimit(limit: GooseReadout, isAbove: Boolean): String = "${if (isAbove) "Above" else "Under"} ${limit.text}"

// ---- A day in Journal, and one dose ----

/**
 * Over the figure: `Level at bed, 23:00`, `Caffeine level at bed, 23:00`, `Level now, 21:04`. It says what kind of number stands there,
 * so a level is never read as a dose.
 */
fun GooseFormatter.levelTitle(moment: Long, atBed: Boolean, zone: ZoneId, compound: String? = null): String =
    "${if (compound == null) "Level" else "$compound level"} ${if (atBed) "at bed" else "now"}, ${time(moment, zone)}"

/** The same for a moment that is nobody's bedtime: `Caffeine level at 23:00`, or `Level at 23:00`. */
fun GooseFormatter.levelTitleAt(moment: Long, zone: ZoneId, compound: String? = null): String =
    "${if (compound == null) "Level" else "$compound level"} at ${time(moment, zone)}"

/** Over the level beside the figure: `Now, 21:00`. */
fun GooseFormatter.nowAt(moment: Long, zone: ZoneId): String = "Now, ${time(moment, zone)}"

/** Under it: `Peak 108 mg est. at 18:45`, with the text of `level`. */
fun GooseFormatter.peakAt(level: GooseReadout, moment: Long, zone: ZoneId): String = "Peak ${levelAt(level, moment, zone)}"

/**
 * Under a compound that is on board: `Oral, half-life 5.5 h. Below 50 mg at 01:05`, `Subcutaneous, half-life 7 days. Last dose Sat 19
 * Dec`. Null when none of it is known.
 */
fun GooseFormatter.onBoardRow(
    route: Route?,
    halfLifeHours: Double?,
    below: GooseReadout? = null,
    belowAt: Long? = null,
    lastDose: LocalDate? = null,
    zone: ZoneId,
    today: LocalDate,
): String? {
    val what = listOfNotNull(route?.let { this.route(it) }, halfLifeHours?.let { "half-life ${halfLife(it).text}" }).joinToString(", ")
    return listOfNotNull(
        what.takeIf { it.isNotEmpty() }?.let { capitalised(it) },
        if (below != null && belowAt != null) "Below ${below.text} at ${time(belowAt, zone)}" else null,
        lastDose?.let { "Last dose ${shortDate(it, today)}" },
    ).joinToString(". ").ifEmpty { null }
}

/**
 * Under a taken dose whose amount stands beside it: `18:00, oral`, `07:30, oral. No curve for this one`, `21:02, subcutaneous, no vial`,
 * or `18:00, route not recorded` when absent. A dose that is not injected has no vial and says nothing of it.
 */
fun GooseFormatter.takenDetail(
    moment: Long,
    route: Route?,
    hasVial: Boolean,
    hasCurve: Boolean,
    zone: ZoneId,
    loggedOffsetSec: Int? = null,
    place: String? = null,
): String {
    val whenText = doseTime(moment, zone, loggedOffsetSec, place)
    val curveSuffix = if (hasCurve) "" else ". ${GooseMissing.NoCurve.text}"
    return if (route != null) {
        "$whenText, ${inSentence(route)}" + (if (isInjected(route) && !hasVial) ", no vial" else "") + curveSuffix
    } else {
        "$whenText, route not recorded$curveSuffix"
    }
}

/** Under a dose that was missed or skipped, with its status beside it: `21:30, 250 µg`. */
fun GooseFormatter.dueRow(moment: Long, amount: GooseReadout, zone: ZoneId): String = "${time(moment, zone)}, ${amount.text}"

/** Under "Log 120 mg Caffeine again": what else that records. `Oral, now`, `Subcutaneous, site not recorded, no vial, now`. */
fun GooseFormatter.logAgainLine(route: Route): String =
    "${routeAndSite(route, null)}${if (isInjected(route)) ", no vial" else ""}, now"

/** Several doses where one amount would stand: `2 doses`. */
fun GooseFormatter.doses(count: Int): GooseReadout =
    GooseReadout(listOf(GooseReadoutPart(grouped(count.toString()), if (count == 1) "dose" else "doses")))

/** Beside "In the plot": `4 of 6`. */
fun GooseFormatter.inPlot(drawn: Int, all: Int): String = "$drawn of $all"

/** The same after a choice: `Only Caffeine`. */
fun GooseFormatter.onlyInPlot(compound: String): String = "Only $compound"

/** Why a plot leaves a compound out: `Caffeine has its colour`. */
fun GooseFormatter.hasItsColour(compound: String): String = "$compound has its colour"

/** The row of the schedule: `Next at 21:30`, `Next Sat 26 Dec, 21:00`. */
fun GooseFormatter.nextRow(moment: Long, zone: ZoneId, today: LocalDate): String = capitalised(nextDose(moment, zone, today))

/** `3 running` */
fun GooseFormatter.running(programs: Int): String = "$programs running"

/** `2 in use` */
fun GooseFormatter.inUse(vials: Int): String = "$vials in use"

/** The calendar's row: `92% in 28 days`. Too few doses have no share, and then both counts are said: `2 of 3 in 28 days`. */
fun GooseFormatter.takenIn(days: Int, taken: Int, due: Int, percent: Double?): String =
    "${if (percent == null) "$taken of $due" else this.percent(percent).text} in ${counted(days, "day")}"

/** The same as a value in a program's row: `92`, and beside it `% in 28 days`. With no share both counts are the words. */
fun GooseFormatter.takenInValue(days: Int, taken: Int, due: Int, percent: Double?): GooseReadout {
    val number = percent?.let { this.percent(it).parts.firstOrNull()?.number }
        ?: return GooseReadout(listOf(GooseReadoutPart(takenIn(days, taken, due, null))))
    return GooseReadout(listOf(GooseReadoutPart(number, "% in ${counted(days.toLong(), "day")}", spaced = false)))
}

/** The calendar's row on the page of a program that missed some: `1 missed`. */
fun GooseFormatter.missed(count: Int): String = "${grouped(count.toString())} missed"

/** The row of the vial that a program draws on: `Vial C, 7 doses left, then empty`. */
fun GooseFormatter.vialLeft(vial: String, doses: Int, useBy: LocalDate?, today: LocalDate): String = "$vial, ${dosesLeft(doses, useBy, today)}"

/** Under the half-life: `6.5 to 7.5 days`. Both ends are in the unit of the higher one. */
fun GooseFormatter.halfLifeRange(low: Double, high: Double): String {
    val isDays = high >= 48
    fun end(hours: Double) = grouped(trimmed(fixed(if (isDays) hours / 24 else hours, if (isDays) 1 else 2)))
    return "${end(low)} to ${end(high)} ${if (isDays) "days" else "h"}"
}

/**
 * Over the count of nights that a comparison waits for: `The night after each dose is compared with other nights once there are 14 of
 * them.` With enough of those it waits for nights without a dose.
 */
fun GooseFormatter.nightsCompared(needed: Int, without: Boolean): String =
    "The night after each dose is compared with other nights once there are $needed ${if (without) "nights without one" else "of them"}."

/** Under an outcome that was compared: `20 nights with it, 60 without`. */
fun GooseFormatter.comparedNights(with: Int, without: Int): String = "${counted(with, "night")} with it, $without without"

/** How strongly a dose was felt, from 1 to 5: `3 of 5`. */
fun GooseFormatter.feltStrength(strength: Int): String = "$strength of 5"

/** `Step 1 of 3` */
fun GooseFormatter.stepOf(step: Int, of: Int): String = "Step $step of $of"

/**
 * When an edit is closed with changes: `Keep editing leaves your changes here. Discard puts back 0.25 mg. The saved dose and Vial A have
 * not changed.`
 */
fun GooseFormatter.discardEdit(amount: GooseReadout, vial: String?): String =
    "Keep editing leaves your changes here. Discard puts back ${if (isRecorded(amount)) amount.text else "the saved dose"}. The saved dose " +
        (if (vial == null) "has" else "and $vial have") + " not changed."

// ---- The Log sheet ----

/**
 * Under the preview of a dose: `Range at bed 106 to 190 mg est. This dose adds 95 mg est.` [range] is null for a compound whose
 * half-life has none, and then only what the dose adds is said.
 */
fun GooseFormatter.forecastAtBed(range: GooseReadout?, adds: GooseReadout): String =
    listOfNotNull(range?.let { rangeAtBed(it) }, doseAdds(adds)).joinToString(" ")

/**
 * The same for a compound that is taken by the week: `Peak 0.38 mg est. on Mon 28 Dec, range 0.36 to 0.4 mg est.`, or with no range
 * `Peak 0.38 mg est. on Mon 28 Dec. This dose adds 0.18 mg est.`
 */
fun GooseFormatter.forecastPeak(peak: GooseReadout, day: LocalDate, today: LocalDate, range: GooseReadout?, adds: GooseReadout): String {
    val whenHighest = "Peak ${peak.text} on ${shortDate(day, today)}"
    return if (range != null) "$whenHighest, range ${range.text}" else "$whenHighest. ${doseAdds(adds)}"
}

/** In the search field: `Search 21 compounds`. */
fun GooseFormatter.searchCompounds(count: Int): String = "Search ${counted(count, "compound")}"

/** How many there are, alone at the right of a row: `21`. */
fun GooseFormatter.count(number: Int): String = grouped(maxOf(0, number).toString())

/** Under a usual dose: `Subcutaneous, Vial C`, or `Oral`. */
fun GooseFormatter.routeAndVial(route: Route, vial: String?): String = this.route(route) + vial?.let { ", $it" }.orEmpty()

/** Under a site that was picked: `Last used Sat 5 Dec`. */
fun GooseFormatter.siteLastUsed(day: LocalDate, today: LocalDate): String = "Last used ${shortDate(day, today)}"

/** Under the site that is suggested: `Suggested, not used in 90 days`, `Suggested, last used Sat 5 Dec, 21 days ago`. */
fun GooseFormatter.siteSuggested(day: LocalDate?, today: LocalDate): String =
    "Suggested, " + if (day == null) "not used in 90 days" else "last used ${shortDate(day, today)}, ${ago(day, today)}"

/** Under a vial that cannot give the dose, with the text of `amountLeft` in the unit that was typed: `Has 250 µg, too little for this dose`. */
fun GooseFormatter.hasTooLittle(left: GooseReadout): String = "Has ${left.text}, too little for this dose"

/** Under a vial whose last day is over: `Expired, use by Mon 14 Dec, 0.75 mg left`. */
fun GooseFormatter.expiredWithLeft(lastDay: LocalDate, left: GooseReadout, today: LocalDate): String =
    "Expired, use by ${shortDate(lastDay, today)}, ${left.text} left"

/** Under what is left in a vial, on that card: `Use by Tue 5 Jan`. */
fun GooseFormatter.useBy(lastDay: LocalDate, today: LocalDate): String = "Use by ${shortDate(lastDay, today)}"

/** On the card that refuses it: `Its last day was Mon 14 Dec, so it is not drawn from.` */
fun GooseFormatter.notDrawnFrom(lastDay: LocalDate, today: LocalDate): String = "${this.lastDay(lastDay, today)}, so it is not drawn from."

/** Under "No vial": `Logs 300 µg, and no vial goes down`. */
fun GooseFormatter.logsWithNoVial(amount: GooseReadout): String =
    if (isRecorded(amount)) "Logs ${amount.text}, and no vial goes down" else "No draw is shown and no vial goes down"

/** Asked when Goose counts the vial as past its last day, or as holding too little: `Was it taken from Vial C?` */
fun GooseFormatter.takenQuestion(vial: String): String = "Was it taken from $vial?"

/** Beside "Taken" under a stack: `Now, all 3`, `Now, both`. With one dose it is [whenTaken] alone. */
fun GooseFormatter.takenTogether(whenTaken: String, doses: Int): String =
    if (doses > 1) "$whenTaken, ${if (doses == 2) "both" else "all $doses"}" else whenTaken

/**
 * The lines above a save button for a dose that is listed under another day than its date: the last line ends with
 * `, listed under Tue 22 Dec`.
 */
fun GooseFormatter.savedLines(lines: List<String>, listedUnder: LocalDate, today: LocalDate): List<String> =
    if (lines.isEmpty()) lines else lines.dropLast(1) + "${lines.last()}, listed under ${shortDate(listedUnder, today)}"

/**
 * When the sheet is closed half filled: `Keep editing leaves everything as you typed it. Discard drops this dose. Nothing has been
 * logged, and Vial A has not changed.` [vials] are the ones the doses name.
 */
fun GooseFormatter.closeWithoutLogging(doses: Int, vials: List<String>): String {
    val what = if (doses > 1) "these ${counted(doses, "dose")}" else "this dose"
    val vial = if (vials.isEmpty()) "" else ", and ${listed(vials)} ${if (vials.size == 1) "has" else "have"} not changed"
    return "Keep editing leaves everything as you typed it. Discard drops $what. Nothing has been logged$vial."
}

/** `Discard dose`, `Discard 3 doses` */
fun GooseFormatter.discardButton(doses: Int): String = if (doses > 1) "Discard ${counted(doses, "dose")}" else "Discard dose"

/**
 * Above the buttons after a save that failed: `Not saved. The phone could not write it. Nothing was logged and no vial changed.`
 * [why] is the core's own reason, when it refused the dose.
 */
fun GooseFormatter.doseNotSaved(why: String?): String =
    "Not saved. ${why?.removeSuffix(".") ?: "The phone could not write it"}. Nothing was logged and no vial changed."

/** Above the buttons of an open Log sheet, after the app was away and the phone could not write down what is typed. */
val GooseFormatter.typedDoseNotKept: String get() = "The phone could not keep this dose for later. Log it before you leave Goose"

/**
 * Why the core does not take a dose, on every page of both phones: `Vial B has expired`, `Vial A was mixed Fri 18 Dec, after this dose`.
 * It ends with no full stop: it stands on a button, under a row and in [doseNotSaved]. [reason] is the core's code (Swift
 * `DoseRefusal.Reason`), [vial] the vial's own name, and [mixed] the day it was mixed, when the core says it.
 */
fun GooseFormatter.refusal(reason: String, vial: String? = null, mixed: LocalDate? = null): String {
    val named = vial ?: "The vial"
    return when (reason) {
        "noCompound" -> "Choose a compound"
        "noAmount" -> "Enter an amount"
        "amountNotPositive" -> "Enter a number above 0"
        "noSite" -> "Choose a site"
        "noTime" -> "Choose a time"
        "futureTime" -> "That time has not happened yet"
        "skippedTime" -> "That time did not happen. The clocks went forward"
        "repeatedTime" -> "That time happened twice. Choose which one"
        "expiredLot" -> hasExpired(named)
        "lotTooSmall" -> tooLittleLeft(named)
        "unitMismatch" -> if (vial == null) "That unit does not fit this compound" else "$named cannot measure that unit"
        "draftHashMismatch" -> "Something changed. Read it again, then log it"
        "unknownLot" -> "$named was not found. Choose another, or No vial"
        "lotCompoundMismatch" -> "$named holds another compound"
        "invalidSiteForRoute" -> "Only an injection has a site"
        "lotNotForRoute" -> "$named is only for injected doses. Choose No vial, or an injected route"
        "lotClosed" -> "$named was closed before this dose"
        "lotNotMixedYet" ->
            if (mixed == null) "$named was not mixed yet when this dose was taken" else "$named was mixed ${shortDate(mixed, mixed)}, after this dose"
        "alreadySaved" -> "This dose is already saved"
        "slotAlreadyLogged" -> "The scheduled dose is already logged"
        "unreadable" -> "Goose cannot read this dose, so it stays as it is"
        // A code of a newer core. The compiler finds a missing one on the iPhone, and the shared table on this phone.
        else -> "Goose cannot say why"
    }
}

/** The vial holds enough for each dose of a save, and not for all that name it: `Vial C has too little left for all of these doses`. */
fun GooseFormatter.tooLittleForAll(vial: String): String = "${tooLittleLeft(vial)} for all of these doses"

/** Under a recipe's dose whose compound was deleted: `It is not in your library any more. Take it out of the stack`. */
fun GooseFormatter.compoundGone(): String = "It is not in your library any more. Take it out of the stack"

/** Beside an open route: `Subcutaneous is usual in Goose`. */
fun GooseFormatter.usualRoute(route: Route): String = "${this.route(route)} is usual in Goose"

/** The line above the button that also keeps the stack: `Also saves the recipe Evening stack`. */
fun GooseFormatter.savesRecipe(name: String): String = "Also saves the recipe $name"

/** Beside "Note and more": what is set there, in the core's words: `With food, with a note`, or `None`. */
fun GooseFormatter.noteAndMore(parts: List<String>): String = if (parts.isEmpty()) "None" else capitalised(parts.joinToString(", "))

/**
 * One save with a compound in it more than once: `Caffeine twice: 100 mg and 100 mg, 200 mg in all`. [total] is null when the amounts
 * cannot be added up.
 */
fun GooseFormatter.compoundRepeated(compound: String, amounts: List<GooseReadout>, total: GooseReadout?): String {
    val often = if (amounts.size == 2) "twice" else "${amounts.size} times"
    val each = listed(amounts.map { if (isRecorded(it)) it.text else "amount not recorded" })
    return "$compound $often: $each" + total?.let { ", ${it.text} in all" }.orEmpty()
}

/**
 * What the save does to a dose that was due: `Marks the 150 mg Caffeine due 09:00 as taken`, `The 150 mg Caffeine due 09:00 stays due`.
 * A dose due on another day than [today] has its date.
 */
fun GooseFormatter.fillsDue(
    amount: GooseReadout,
    compound: String,
    due: Long,
    taken: Boolean,
    zone: ZoneId,
    today: LocalDate,
): String {
    val isToday = Instant.ofEpochSecond(due).atZone(zone).toLocalDate() == today
    val words = "${dose(amount, compound)} due ${if (isToday) time(due, zone) else dateTime(due, zone, today)}"
    return if (taken) "Marks the $words as taken" else "The $words stays due"
}

/** Over a question about a stack: `3 amounts are far above your usual dose`. */
fun GooseFormatter.severalFarAbove(count: Int): String = "$count amounts are far above your usual dose"

// ---- Other lines ----

/** `Last used Sat 5 Dec, 21 days ago` */
fun GooseFormatter.lastUsed(day: LocalDate, today: LocalDate): String = "Last used ${shortDate(day, today)}, ${ago(day, today)}"

/** `Loading Mon 21 Dec` */
fun GooseFormatter.loading(day: LocalDate, today: LocalDate): String = "Loading ${shortDate(day, today)}"

/** `Mon 21 Dec did not load` */
fun GooseFormatter.dayDidNotLoad(day: LocalDate, today: LocalDate): String = "${shortDate(day, today)} did not load"

/**
 * Why a row of Trends has a value and no change from the week before: `No weekly change. Each day adds up the nights before
 * it, so two weeks would share nights`.
 */
fun GooseFormatter.noWeekChange(metric: GooseUncomparedMetric): String = "No weekly change. " + when (metric) {
    GooseUncomparedMetric.SleepDebt -> "Each day adds up the nights before it, so two weeks would share nights"
    GooseUncomparedMetric.SleepConsistency -> "Each day rests on 7 nights, so two weeks would share nights"
    GooseUncomparedMetric.DaytimeStress -> "Goose works it out when you look and keeps no day of it"
}

/** `7 nights scored, average 72%` */
fun GooseFormatter.nightsScored(nights: Int, average: Double): String =
    this.nights(scored = nights, average = percent(average), imported = 0)

/**
 * Under a plot whose nights are of two kinds: `7 nights scored, average 72%. 5 imported from WHOOP`. [average] is of the nights that
 * Goose scored.
 */
fun GooseFormatter.nights(scored: Int, average: GooseReadout, imported: Int): String = when {
    scored == 0 && imported > 0 -> "${counted(imported, "night")} imported from WHOOP"
    else -> "${counted(scored, "night")} scored, average ${average.text}" +
        if (imported > 0) ". ${grouped(imported.toString())} imported from WHOOP" else ""
}

/**
 * Under a figure that is missing, on its own page: what it needs, and what there was. `HRV needs 25 minutes of clean beats in a night.
 * This night has 15.` With no count it is the first sentence only.
 */
fun GooseFormatter.needs(what: GooseNeeds): String {
    val (needed, had) = when (what) {
        is GooseNeeds.HrvOfANight ->
            "HRV needs 25 minutes of clean beats in a night." to what.minutes?.let { "This night has $it." }
        is GooseNeeds.RestingHeartRate ->
            "This needs 25 minutes of heart rate in a night." to what.minutes?.let { "This night has $it." }
        is GooseNeeds.Recovery -> "Recovery needs HRV and resting heart rate." to when {
            what.has && what.hasRestingHeartRate -> null
            what.has -> "This night has no resting heart rate."
            what.hasRestingHeartRate -> "This night has no HRV."
            else -> "This night has neither."
        }
        is GooseNeeds.Average ->
            "These need heart rate in 70% of the minutes." to what.percent?.let { "This ${what.of.word} has $it%." }
        is GooseNeeds.Day -> "A day's average needs heart rate in 4 hours." to
            what.hours?.let { if (what.isToday) "Today has it in $it so far." else "This day has it in $it." }
    }
    return listOfNotNull(needed, had).joinToString(" ")
}

/** Beside a program's interval that Goose proposes: `Every week is usual in Goose`. Null when it has none. */
fun GooseFormatter.usualInGoose(hours: Double?): String? =
    if (wholeMinutes(hours) == null) null else "${interval(hours)} is usual in Goose"

/** `1 session`, `No sessions` */
fun GooseFormatter.sessions(count: Int): String = if (count > 0) counted(count.toLong(), "session") else "No sessions"

/** Beside Sleep performance: `of 8h needed`. */
fun GooseFormatter.ofNeeded(minutes: Double): String = "of ${duration(minutes).text} needed"

/** Under a time asleep: `91% efficient`. */
fun GooseFormatter.efficient(number: Double): String = "${percent(number).text} efficient"
