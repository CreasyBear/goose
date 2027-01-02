package com.noop.biohack.format

import com.noop.biohack.JournalQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.PkReconstitutionMath
import com.noop.biohack.pk.Route
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor

/** Keep the recorded decimal spelling and the wearer's unit separate, without conversion or rounding. */
val JournalQuantity.readout: GooseReadout
    get() = GooseReadout(listOf(GooseReadoutPart(number = amount, unit = unit)))

/** One number and its unit. [spaced] is false where the unit touches the number (`82%`, `7h`). */
data class GooseReadoutPart(val number: String, val unit: String? = null, val spaced: Boolean = true) {
    val text: String get() = if (unit == null) number else number + (if (spaced) " " else "") + unit
}

/**
 * A value ready to show. `GooseText` draws [parts], so a screen never types a unit. There is always at least one part:
 * words (`Amount not recorded`) and the dash are one part with no unit. [spoken] is what a screen reader says.
 */
data class GooseReadout(val parts: List<GooseReadoutPart>) {
    val text: String = parts.joinToString(" ") { it.text }

    /** `in` is also a word, so only the part it is the unit of can tell. That unit can be `in assumed`. */
    val spoken: String = spokenForm(
        parts.joinToString(" ") {
            val unit = it.unit.orEmpty()
            if (unit == "in" || unit.startsWith("in ")) "${it.number} inches${unit.drop(2)}" else it.text
        },
    )

    private companion object {
        fun spokenForm(text: String): String {
            if (text == GooseFormatter.noValue) return "No value"
            return text.split(" ").joinToString(" ") { word ->
                when {
                    word == "est." -> "estimated"
                    word == "µg" -> "micrograms"
                    word == "bpm" -> "beats per minute"
                    word == "br/min" -> "breaths per minute"
                    word == "vs" -> "against"
                    word == "kg" -> "kilograms"
                    word == "lb" -> "pounds"
                    word == "cm" -> "centimetres"
                    word == "ft" -> "feet"
                    word.startsWith(GooseFormatter.MINUS) -> "minus " + word.drop(1)
                    else -> word
                }
            }
        }
    }
}

/** Why a value is missing. Every place that shows the dash takes one of these. [NotKnown] alone has no dash beside it. */
sealed interface GooseMissing {
    val text: String

    data object NotWorn : GooseMissing { override val text: String get() = "Not worn" }
    data object NoSleep : GooseMissing { override val text: String get() = "No sleep found" }
    data object Settling : GooseMissing { override val text: String get() = "Settling" }
    data class TooFewNights(val have: Int, val need: Int) : GooseMissing {
        override val text: String get() = "Too few nights, $have of $need"
    }

    /** The same, for something counted by day, such as food. */
    data class TooFewDays(val have: Int, val need: Int) : GooseMissing {
        override val text: String get() = "Too few days, $have of $need"
    }
    data object NoNights : GooseMissing { override val text: String get() = "No nights yet" }
    data object NotEnoughHeartRate : GooseMissing { override val text: String get() = "Not enough heart rate" }

    /** There is heart rate, and too few beats that can be told apart. Only for HRV, and for what rests on it. */
    data object TooFewCleanBeats : GooseMissing { override val text: String get() = "Too few clean beats" }

    /** Only a watch measured the night. Its HRV is another kind (SDNN), and there is no Recovery from it. */
    data object WatchOnly : GooseMissing { override val text: String get() = "Watch only" }
    data object NotLogged : GooseMissing { override val text: String get() = "Not logged" }

    /** A site or a note left blank on something that was logged. */
    data object NotRecorded : GooseMissing { override val text: String get() = "Not recorded" }

    /** The source does not measure it. */
    data object NotMeasured : GooseMissing { override val text: String get() = "Not measured" }
    data class TooFewDoseNights(val have: Int, val need: Int) : GooseMissing {
        override val text: String get() = "Too few dose nights, $have of $need"
    }

    /** A program that has not started. [dateTime] is the text from [GooseFormatter.dateTime]. */
    data class Starts(val dateTime: String) : GooseMissing { override val text: String get() = "Starts $dateTime" }

    /** A program that has started, before its first dose. */
    data object NothingDue : GooseMissing { override val text: String get() = "Nothing due yet" }
    data object NotLoaded : GooseMissing { override val text: String get() = "Not loaded" }

    /** The strap has the day's readings and no scoring pass has been over them yet. A missing score is not "none". */
    data object BeingWorkedOut : GooseMissing { override val text: String get() = "Being worked out" }

    /** The core is working stored scores out again after a change of its rules: how many days of how many it has done. */
    data class Rebuilding(val done: Int, val total: Int) : GooseMissing {
        override val text: String get() = "Being worked out again, $done of $total days"
    }
    data object NoStrap : GooseMissing { override val text: String get() = "No strap paired" }
    data object NoCurve : GooseMissing { override val text: String get() = "No curve for this one" }

    /** Only the strap can tell, and it is not connected. It is a word in a row of words, so its text stands alone, with no dash. */
    data object NotKnown : GooseMissing { override val text: String get() = "Not known" }
}

/**
 * A figure that needs more data than there was, with what there was. A count that nobody has is null. Which figure is missing, and
 * from where on there is enough, the core decides.
 */
sealed interface GooseNeeds {
    /** Minutes of clean beats. */
    data class HrvOfANight(val minutes: Int?) : GooseNeeds

    /** Minutes of heart rate. */
    data class RestingHeartRate(val minutes: Int?) : GooseNeeds

    /** [has] is for HRV. */
    data class Recovery(val has: Boolean, val hasRestingHeartRate: Boolean) : GooseNeeds

    /** The average, the peak and the zones. The part of the minutes that have heart rate, rounded down. */
    data class Average(val percent: Int?, val of: Span) : GooseNeeds

    /** The average heart rate of a day: the hours that count. */
    data class Day(val hours: Int?, val isToday: Boolean) : GooseNeeds

    enum class Span(internal val word: String) { Session("session"), Nap("nap") }
}

/** [milliliters] is what it holds. */
data class GooseSyringe(val name: String, val milliliters: Double) {
    companion object {
        val U100 = GooseSyringe("U-100", 1.0)
    }
}

/**
 * What the syringe draws, and from which vial at which strength. Only [GooseFormatter.draw] makes one, so a number of
 * units never appears without its vial and strength.
 */
data class GooseDraw internal constructor(
    /** `Vial A`, or `No vial`. */
    val vial: String,
    /** `5 mg/mL` */
    val strength: GooseReadout?,
    /** `5 units`, or `No draw`. */
    val value: GooseReadout,
    /** Under the value: `0.05 mL on U-100`, `1.2 mL, U-100 holds 1 mL`, or `No vial goes down`. */
    val line: String,
    /** In a sentence: `5 units, 0.05 mL on U-100, from Vial A at 5 mg/mL`, `Vial C with no draw`, or `no vial, no draw`. */
    val sentence: String,
    val hasDraw: Boolean,
    /** `More than one syringe` or `Too small to draw`, with a middle mark. */
    val problem: String?,
    /** The exact strength, to say which of two vials is stronger. */
    internal val perMilliliter: Double?,
) {
    /** Over the value: `Vial A, 5 mg/mL`. */
    val label: String get() = if (strength == null) vial else "$vial, ${strength.text}"

    /** `5 units from Vial C at 5 mg/mL`, or `No draw`: in a stack's list, and for a draw to compare with. */
    val short: String get() = if (hasDraw && strength != null) "${value.text} from $vial at ${strength.text}" else value.text

    /**
     * Under the vial's name in a list of vials, when the dose is named above the list:
     * `5 units, 0.05 mL on U-100, at 5 mg/mL`.
     */
    val detail: String get() = if (hasDraw && strength != null) "${value.text}, $line, at ${strength.text}" else value.text

    /**
     * Under a vial's name where nothing else names the dose, as on the Vials page:
     * `0.25 mg is 5 units, 0.05 mL on U-100, at 5 mg/mL`. Not for `No vial`. Pass [withStrength] = false only where the
     * strength stands right above it, as in the strength question.
     */
    fun detail(dose: GooseReadout?, withStrength: Boolean = true): String {
        if (strength == null) return "Not mixed. No draw until water is added"
        if (dose == null || !GooseFormatter.isRecorded(dose)) return "${strength.text}, no dose set"
        val at = if (withStrength) ", at ${strength.text}" else ""
        return if (hasDraw) "${dose.text} is ${value.text}, $line$at" else "No draw for ${dose.text}$at"
    }
}

/**
 * One dose as the sentence above a save button names it. [site] is the stored code, null until the user picks one: a
 * suggestion is not a record. [draw] is null when no vial was chosen. [vialExpired] is a dose already taken, on a day
 * after the vial's last day.
 */
data class GooseSavedDose(
    val amount: GooseReadout,
    val compound: String,
    val route: Route?,
    val site: String? = null,
    val draw: GooseDraw? = null,
    val vialExpired: Boolean = false,
)

/**
 * A vial as the sentence above "Save vial" names it. [amount] is what the full vial holds and [left] what is left, both
 * in [unit]. [waterMilliliters] is null when it is not mixed. [dose] is the current step of the running program, else
 * the dose in the vial's form, and [draw] is the draw for it from this vial. [useBy] is its last day: it can be used
 * through all of it.
 */
data class GooseSavedVial(
    val name: String,
    val amount: Double,
    val unit: DoseUnit,
    val compound: String,
    val waterMilliliters: Double?,
    val dose: GooseReadout?,
    val draw: GooseDraw,
    val mixed: LocalDate?,
    val useBy: LocalDate?,
    val left: Double,
)

/** How often a program's doses come. */
sealed interface GooseHowOften {
    /** Null when none is stored. */
    data class Interval(val hours: Double?) : GooseHowOften

    /** 1 is Monday, 7 is Sunday. A weekly program is its one day. */
    data class Weekdays(val days: Set<Int>) : GooseHowOften

    /**
     * [day] counts from 1 through the days on, then the days off. Null where no day is meant, as when it is saved.
     */
    data class Cycle(val on: Int, val off: Int, val day: Int? = null) : GooseHowOften
}

/** Where a program in the list stands. */
sealed interface GooseProgramTiming {
    /** [times] are minutes after midnight. [next] is the next dose. */
    data class Running(val often: GooseHowOften, val times: List<Int>, val next: Long?) : GooseProgramTiming
    data class Starts(val moment: Long) : GooseProgramTiming
    data class Paused(val day: LocalDate) : GooseProgramTiming
}

/** One dose of a program and for how many doses it holds. [doses] is null for a last step that stays. */
data class GooseProgramStep(val amount: GooseReadout, val doses: Int? = null)

/**
 * A program of one compound as the sentence above "Save" names it. [steps] has one when the dose is always the same.
 * [times] are minutes after midnight.
 */
data class GooseSavedProgram(
    val compound: String,
    val route: Route,
    val steps: List<GooseProgramStep>,
    val often: GooseHowOften,
    val times: List<Int>,
    val starts: LocalDate,
    val ends: LocalDate?,
)

/** One dose of a program of several compounds. */
data class GooseProgramDose(val amount: GooseReadout, val compound: String, val route: Route)

/** What became of a day's doses, as the dose calendar and its key name it. The core decides which one a day gets. */
enum class GooseDoseMark(val text: String) {
    Taken("Taken"),

    /** 2 hours or more after its time, however late it was typed in. */
    TakenLate("Taken late"),
    PartTaken("Part taken"),
    Missed("Missed"),
    Skipped("Skipped"),
    Planned("Planned"),
}

/** Where a value came from. */
enum class GooseValueSource { Strap, WhoopImport, AppleHealth, HealthConnect, Edited }

/** The rows of Trends that nothing is compared for. */
enum class GooseUncomparedMetric { SleepDebt, SleepConsistency, DaytimeStress }

/** The units a weight and a height are typed and shown in. */
enum class GooseBodyUnits { Metric, Imperial }

enum class GooseTemperatureUnit { Celsius, Fahrenheit }

/**
 * The one formatter: every date, time, amount, level and missing value a user reads. The Swift twin is
 * `GooseBiohack/Format/GooseFormatter.swift`, with the same names and parameters.
 * `Tools/parity_cases/format/goose_formatter.json` is the rule both are tested against: change the table first, then
 * both files.
 *
 * Nothing here reads the clock, the time zone, the phone's language or a setting. The caller passes them.
 * A moment is whole seconds since 1970. A day is a calendar date.
 */
object GooseFormatter {
    /** The mark for a missing value. It is shown with a [GooseMissing], never alone. */
    const val noValue = "—"
    const val amountNotRecorded = "Amount not recorded"
    const val firstTime = "The first time"
    const val secondTime = "The second time"
    /** A night stored as totals alone has no chart, bed time or wake time, and says why. */
    const val onlyNightTotals = "Only this night's totals were recorded."
    internal const val MINUS = "−"
    internal const val SITE_NOT_RECORDED = "Not recorded"

    // ---- Dates ----

    /** `Tue 22 Dec`, with the year when the day is more than 183 days from [today]. */
    fun shortDate(day: LocalDate, today: LocalDate): String {
        val text = "${weekday(day)} ${axisDate(day)}"
        return if (abs(day.toEpochDay() - today.toEpochDay()) > 183) "$text ${day.year}" else text
    }

    /** `Tuesday 22 December 2026` */
    fun longDate(day: LocalDate): String =
        "${weekdayName(day)} ${day.dayOfMonth} ${monthNames[day.monthValue - 1]} ${day.year}"

    /** `Tue` */
    fun weekday(day: LocalDate): String = weekdayName(day).take(3)

    /** `22 Dec`. Under a plot only. */
    fun axisDate(day: LocalDate): String = "${day.dayOfMonth} ${monthNames[day.monthValue - 1].take(3)}"

    /**
     * A range of days, with no weekdays: `24 Oct to 22 Nov`, `13 to 15 Oct`, and `13 Oct` for one day. The year stands at the end when
     * either day is more than 183 days from [today]: `13 to 15 Oct 2025`. When the days are of two years, each then has its own.
     */
    fun dayRange(first: LocalDate, last: LocalDate, today: LocalDate): String {
        if (first > last) return dayRange(last, first, today)
        val hasYear = maxOf(abs(first.toEpochDay() - today.toEpochDay()), abs(last.toEpochDay() - today.toEpochDay())) > 183
        val end = axisDate(last) + if (hasYear) " ${last.year}" else ""
        if (first == last) return end
        if (first.year == last.year && first.month == last.month) return "${first.dayOfMonth} to $end"
        return "${axisDate(first)}${if (hasYear && first.year != last.year) " ${first.year}" else ""} to $end"
    }

    /** Several days, those in a row as a range: `13 to 15 Oct, 29 Nov and 6 Dec`. */
    fun days(days: List<LocalDate>, today: LocalDate): String {
        val ranges = mutableListOf<Pair<LocalDate, LocalDate>>()
        for (day in days.distinct().sorted()) {
            val open = ranges.lastOrNull()
            if (open != null && day == open.second.plusDays(1)) ranges[ranges.lastIndex] = open.first to day else ranges += day to day
        }
        return listed(ranges.map { (first, last) -> dayRange(first, last, today) })
    }

    /** `December 2026` */
    fun month(year: Int, month: Int): String = if (month in 1..12) "${monthNames[month - 1]} $year" else noValue

    /** `Today`, `Yesterday`, else the weekday in full. The date line sits under it. */
    fun dayTitle(day: LocalDate, today: LocalDate): String = when (today.toEpochDay() - day.toEpochDay()) {
        0L -> "Today"
        1L -> "Yesterday"
        else -> weekdayName(day)
    }

    // ---- Times ----

    /** `21:07`, always 24 hour. */
    fun time(moment: Long, zone: ZoneId): String = timeAtOffset(moment, offsetSec(moment, zone))

    /** `01:00:25`, for a beat, and under a live chart shorter than a few minutes. */
    fun timeWithSeconds(moment: Long, zone: ZoneId): String {
        val second = Math.floorMod(moment + offsetSec(moment, zone), 60L).toInt()
        return "${time(moment, zone)}:${twoDigits(second)}"
    }

    /** `21:07`. Minutes outside one day wrap round. */
    fun time(minutesAfterMidnight: Int): String {
        val minute = Math.floorMod(minutesAfterMidnight, 1_440)
        return "${twoDigits(minute / 60)}:${twoDigits(minute % 60)}"
    }

    /** `22:18 to 06:45` */
    fun timeRange(start: Long, end: Long, zone: ZoneId): String = "${time(start, zone)} to ${time(end, zone)}"

    /** The times of a program, in the order of the day: `08:00, 14:00 and 20:00`. [minutes] are after midnight. */
    fun times(minutes: List<Int>): String = listed(minutes.sorted().map { time(minutesAfterMidnight = it) })

    /**
     * The time an entry was logged at: `21:00`, or `21:00 Perth time` when it was logged at another offset than the
     * phone's [zone] has at that moment. With no stored offset it is the phone's own time.
     */
    fun timeWithPlace(moment: Long, loggedOffsetSec: Int?, zone: ZoneId, place: String?): String {
        if (loggedOffsetSec == null || loggedOffsetSec == offsetSec(moment, zone)) return time(moment, zone)
        val logged = timeAtOffset(moment, loggedOffsetSec)
        return if (place.isNullOrBlank()) "$logged local time" else "$logged ${place.trim()} time"
    }

    /** `Sat 19 Dec, 21:00`: a date and a time together. The date is the calendar date where the entry was logged. */
    fun dateTime(
        moment: Long,
        zone: ZoneId,
        today: LocalDate,
        loggedOffsetSec: Int? = null,
        place: String? = null,
    ): String {
        val day = dateAtOffset(moment, loggedOffsetSec ?: offsetSec(moment, zone))
        return "${shortDate(day, today)}, ${timeWithPlace(moment, loggedOffsetSec, zone, place)}"
    }

    /** A dose keeps the picker choice even when the two instants have the same printed clock time. */
    fun doseTime(moment: Long, zone: ZoneId, loggedOffsetSec: Int? = null, place: String? = null): String =
        timeWithPlace(moment, loggedOffsetSec, zone, place) + doseOccurrence(moment, zone, loggedOffsetSec)

    fun doseDateTime(moment: Long, zone: ZoneId, today: LocalDate, loggedOffsetSec: Int? = null, place: String? = null): String =
        dateTime(moment, zone, today, loggedOffsetSec, place) + doseOccurrence(moment, zone, loggedOffsetSec)

    internal fun doseOccurrence(moment: Long, zone: ZoneId, loggedOffsetSec: Int?): String {
        // A different saved offset gives the original clock but cannot identify its zone's transitions.
        val here = Instant.ofEpochSecond(moment).atZone(zone)
        if (loggedOffsetSec != null && loggedOffsetSec != here.offset.totalSeconds) return ""
        val offsets = zone.rules.getValidOffsets(here.toLocalDateTime())
        if (offsets.size != 2) return ""
        // ZoneRules lists the offset of the earlier instant first, whatever the length of the overlap.
        val choice = if (here.offset == offsets.first()) firstTime else secondTime
        return " (${choice.lowercase(Locale.ROOT)})"
    }

    /**
     * Under the time of an entry logged on another clock, on its own page: `18:00 on this phone`, or
     * `Sun 20 Dec, 00:00 on this phone` when the date differs. Null when it was logged on this phone's clock.
     */
    fun onThisPhone(moment: Long, loggedOffsetSec: Int?, zone: ZoneId, today: LocalDate): String? {
        val offset = offsetSec(moment, zone)
        if (loggedOffsetSec == null || loggedOffsetSec == offset) return null
        val sameDate = dateAtOffset(moment, loggedOffsetSec) == dateAtOffset(moment, offset)
        return (if (sameDate) time(moment, zone) else dateTime(moment, zone, today)) + " on this phone"
    }

    /**
     * When data was last saved on the phone: `Synced 20:40`, `Synced Mon 21 Dec`, `Not synced yet`. A day runs from
     * 04:00 to 04:00.
     */
    fun synced(moment: Long?, now: Long, zone: ZoneId): String {
        if (moment == null) return "Not synced yet"
        val day = logicalDay(moment, zone)
        val today = logicalDay(now, zone)
        return "Synced " + if (day == today) time(moment, zone) else shortDate(day, today)
    }

    // ---- Lengths of time ----

    /** `7h 40m`, `8h`, `40 min`. The `m` only ever follows an `h`: alone it reads as metres. */
    fun duration(minutes: Double): GooseReadout {
        if (!minutes.isFinite()) return dash
        val size = abs(minutes)
        val whole = floor(size)
        val total = (if (size - whole >= 0.5) whole + 1.0 else whole).toLong()
        val sign = if (minutes < 0 && total > 0) MINUS else ""
        val hours = total / 60
        val rest = total % 60
        if (hours == 0L) return readout(sign + rest, "min")
        val hoursPart = GooseReadoutPart(sign + grouped(hours.toString()), "h", spaced = false)
        return GooseReadout(if (rest == 0L) listOf(hoursPart) else listOf(hoursPart, GooseReadoutPart(rest.toString(), "m", spaced = false)))
    }

    /**
     * The parts of one whole, such as the zones of a session or the stages of a night, so that their minutes add up to
     * it. Each part is rounded down, and the missing minutes go one by one to the parts that lost the most, the larger
     * first. A part that comes to 0 but had some time reads `under 1 min`.
     */
    fun minutesOfWhole(seconds: List<Int>): List<GooseReadout> {
        val parts = seconds.map { maxOf(0, it) }
        val minutes = parts.map { it / 60 }.toMutableList()
        val missing = (parts.sum() + 30) / 60 - minutes.sum()
        val order = parts.indices.sortedWith(
            compareByDescending<Int> { parts[it] % 60 }.thenByDescending { parts[it] }.thenBy { it },
        )
        for (index in order.take(missing)) minutes[index] += 1
        return parts.indices.map { index ->
            if (minutes[index] == 0 && parts[index] > 0) readout("under 1", "min") else duration(minutes[index].toDouble())
        }
    }

    /** `5.5 h`, and in days from 48 hours: `7 days`. */
    fun halfLife(hours: Double): GooseReadout = when {
        !hours.isFinite() || hours <= 0 -> dash
        hours < 48 -> readout(grouped(trimmed(fixed(hours, 2))), "h")
        else -> readout(grouped(trimmed(fixed(hours / 24, 1))), "days")
    }

    /** `21 days ago`, by the calendar. */
    fun ago(day: LocalDate, today: LocalDate): String {
        val days = day.toEpochDay() - today.toEpochDay()
        return if (days == 0L) "today" else relative(abs(days), "day", ahead = days > 0)
    }

    /** `5 minutes ago`, `3 hours ago`, `2 days ago`, each to the nearest one. */
    fun ago(moment: Long, now: Long): String = relative(moment, now)

    /** `in 45 minutes`, `in 4 hours`, `in 3 days`, each to the nearest one. */
    fun within(moment: Long, now: Long): String = relative(moment, now)

    /** `9 more minutes` */
    fun remaining(minutes: Int): String {
        val left = maxOf(0, minutes)
        return "${grouped(left.toString())} more ${if (left == 1) "minute" else "minutes"}"
    }

    // ---- Amounts ----

    /** The digits a number field takes at most, those before and after the point together. */
    const val mostDigits = 12

    /** Under a number field that refused a change: `12 digits at most`. */
    const val tooManyDigits = "$mostDigits digits at most"

    /**
     * Whether a number field takes this change: [typed] in the place of [before]. It refuses one that has too many digits, and more
     * than there were, so a longer number from a file can still be made shorter.
     */
    fun takesDigits(typed: String, before: String): Boolean = takes(typed, before, mostDigits)

    private fun takes(typed: String, before: String, most: Int): Boolean = digitsTyped(typed) <= maxOf(most, digitsTyped(before))

    /** The digits 0 to 9 in a text. What is no digit does not count. */
    private fun digitsTyped(text: String): Int = text.count { it in '0'..'9' }

    // ---- Barcodes ----

    /** The digits a barcode field takes at most. A barcode is a name made of digits, and not a number. */
    const val mostBarcodeDigits = 14

    /** Under a barcode field that refused a change: `14 digits at most`. */
    const val tooManyBarcodeDigits = "$mostBarcodeDigits digits at most"

    /** Whether a barcode field takes this change, typed or scanned: [typed] in the place of [before]. As [takesDigits], with 14. */
    fun takesBarcode(typed: String, before: String): Boolean = takes(typed, before, mostBarcodeDigits)

    /**
     * Whether these digits can be a whole barcode: 8, 12, 13 or 14 of them. A search waits for it, because the first 8 digits of 13
     * can be another food.
     */
    fun isWholeBarcode(digits: String): Boolean = digitsTyped(digits) in setOf(8, 12, 13, 14)

    // ---- What an amount reads ----

    /**
     * A dose with the digits the user typed: `0.125 mg`. Never rounded or converted, unless it has more digits than a field takes.
     * A typed comma is a decimal point, as in the amount fields.
     */
    fun amount(typed: String?, unit: DoseUnit?): GooseReadout {
        if (unit == null || typed.isNullOrBlank()) return notRecorded
        val pieces = typed.trim().replace(',', '.').split('.')
        if (pieces.size > 2 || pieces.all { it.isEmpty() } || pieces.any { piece -> piece.any { it !in '0'..'9' } }) return dash
        val whole = pieces[0].trimStart('0').ifEmpty { "0" }
        val fraction = pieces.getOrElse(1) { "" }.trimEnd('0')
        return amountOf(if (fraction.isEmpty()) whole else "$whole.$fraction", unit.symbol)
    }

    /**
     * A stored dose, in the unit it was typed in. Up to `mostDigits` it stands as typed, with what arithmetic left on it
     * cleared: 0.1 and 0.2 are `0.3 mg`. More digits only a file can bring, such as a third of a milligram: `0.333333 mg rounded`.
     * It never has more than 12: `under 0.000000000001 mg`, `over 999,999,999,999 mg`.
     * For what is left in a vial use `amountLeft`, which also rounds down.
     */
    fun amount(number: Double?, unit: DoseUnit?): GooseReadout = when {
        unit == null || number == null -> notRecorded
        !number.isFinite() || number < 0 -> dash
        else -> amountOf(asTyped(number), unit.symbol)
    }

    /** A draw or concentration with its own unit, including U-100 units and IU/mL. */
    fun vialMeasure(number: Double, unit: String): GooseReadout =
        if (number.isFinite() && number > 0 && unit.isNotBlank()) amountOf(asTyped(number), unit) else dash

    private fun amountOf(digits: String, unit: String): GooseReadout {
        if (digitCount(digits) <= mostDigits) return readout(grouped(digits), unit)
        if (digits.startsWith("0." + "0".repeat(mostDigits))) return readout("under $smallestAmount", unit)
        // Six figures of 999,999,999,998.5 are 13 digits, so there the whole number stands.
        val shown = listOf(6, mostDigits).map { inFigures(digits, it, decimals = mostDigits) }
            .firstOrNull { it.substringBefore('.').length <= mostDigits }
            ?: return readout("over $largestAmount", unit)
        return readout(grouped(shown), "$unit rounded")
    }

    /**
     * The smallest amount that is shown, and the smallest a field takes: `0.000000000001`. One under it reads `under` this, so an
     * amount that is there never reads as zero.
     */
    private val smallestAmount = "0." + "0".repeat(mostDigits - 1) + "1"

    /** The largest: `999,999,999,999`. One with a digit more before the point reads `over` this. */
    private val largestAmount = grouped("9".repeat(mostDigits))

    /** The digits before and after the point. A single zero before it is none: a field takes `.5` as well. */
    private fun digitCount(digits: String): Int = digits.count { it != '.' } - if (digits.startsWith("0.")) 1 else 0

    /**
     * The digits of a number with [count] figures at most, and [decimals] at most if there is a limit, a half going up. It is
     * rounded once. Zeros before the first figure are none.
     */
    private fun inFigures(digits: String, count: Int, decimals: Int? = null): String {
        val all = BigDecimal(digits)
        val figures = all.round(MathContext(count, RoundingMode.HALF_UP))
        if (decimals != null && figures.scale() > decimals) return trimmed(all.setScale(decimals, RoundingMode.HALF_UP).toPlainString())
        return trimmed(figures.toPlainString())
    }

    /**
     * A dose with its compound, amount first: `120 mg Caffeine`, or `BPC-157, amount not recorded`. That it is rounded is said at
     * the end: `0.333333 mg Caffeine, rounded`. Where a sentence goes on after it, it is [closed].
     */
    fun dose(amount: GooseReadout, compound: String): String = when {
        !isRecorded(amount) -> "$compound, amount not recorded"
        amount.text.endsWith(" rounded") -> "${amount.text.removeSuffix(" rounded")} $compound, rounded"
        else -> "${amount.text} $compound"
    }

    /** A comma that opened inside a name closes before the sentence goes on: `BPC-157, amount not recorded, is due again`. */
    internal fun closed(name: String): String = name + if (", " in name) "," else ""

    /**
     * What to draw. [vial] is the vial's name as shown, [strength] what one mL holds, in mg or, for a vial in IU, in IU.
     * Without a vial, a strength or an amount there is no draw. [units] and [milliliters] are one draw as the core gives it, and
     * [drawn] shows both.
     */
    fun draw(
        units: Double?,
        milliliters: Double?,
        vial: String?,
        strength: Double?,
        strengthUnit: DoseUnit = DoseUnit.MG,
        syringe: GooseSyringe = GooseSyringe.U100,
    ): GooseDraw = draw(units, milliliters, vial, strength, vialStrength(strength, strengthUnit), syringe)

    /** The same syringe estimate on a vial choice, with the strength used to distinguish lots in full. */
    fun vialDraw(
        units: Double?, milliliters: Double?, vial: String?, strength: Double?, strengthUnit: DoseUnit = DoseUnit.MG,
    ): GooseDraw {
        val shown = strength?.takeIf { it.isFinite() && it > 0 }?.let { vialMeasure(it, "${strengthUnit.symbol}/mL") }
        return draw(units, milliliters, vial, strength, shown, GooseSyringe.U100)
    }

    private fun draw(
        units: Double?, milliliters: Double?, vial: String?, strength: Double?, shownStrength: GooseReadout?, syringe: GooseSyringe,
    ): GooseDraw {
        if (vial == null || shownStrength == null || units == null || milliliters == null ||
            !units.isFinite() || !milliliters.isFinite() || units <= 0 || milliliters <= 0
        ) {
            return GooseDraw(
                vial = vial ?: "No vial",
                strength = if (vial == null) null else shownStrength,
                value = readout("No draw", null),
                line = "No vial goes down",
                sentence = if (vial == null) "no vial, no draw" else "$vial with no draw",
                hasDraw = false,
                problem = null,
                perMilliliter = if (shownStrength == null) null else strength,
            )
        }
        val shown = drawn(units)
        val value = readout(shown.units, (if (shown.units == "1") "unit" else "units") + if (shown.isRounded) " rounded" else "")
        val tooMuch = shown.milliliters > syringe.milliliters
        val line = if (tooMuch) {
            "${shown.volume} mL, ${syringe.name} holds ${trimmed(fixed(syringe.milliliters, 2))} mL"
        } else {
            "${shown.volume} mL on ${syringe.name}"
        }
        return GooseDraw(
            vial = vial,
            strength = shownStrength,
            value = value,
            line = line,
            sentence = "${value.text}, $line, from $vial at ${shownStrength.text}",
            hasDraw = true,
            problem = if (tooMuch) "More than one syringe" else if (shown.isTooSmall) "Too small to draw" else null,
            perMilliliter = strength,
        )
    }

    /**
     * The vial changed: `Now 10 units from Vial E at 2.5 mg/mL, was 5 units from Vial C at 5 mg/mL. The dose is still 250 µg`,
     * or `No draw now, was …`. [was] is the last draw the sheet showed. Null when there was none, and when the vial and the
     * draw are the same.
     */
    fun drawChanged(was: GooseDraw, now: GooseDraw, dose: GooseReadout? = null): String? {
        if (!was.hasDraw || was.short == now.short) return null
        val line = "${if (now.hasDraw) "Now ${now.short}" else "No draw now"}, was ${was.short}"
        return if (dose == null || !isRecorded(dose)) line else "$line. The dose is still ${dose.text}"
    }

    /** `From Vial A, 0.5 mg is 10 units, 0.1 mL on U-100, at 5 mg/mL`. Null without a dose or a draw. */
    internal fun drawFrom(draw: GooseDraw, dose: GooseReadout?): String? =
        if (!draw.hasDraw || dose == null || !isRecorded(dose)) null else "From ${draw.vial}, ${draw.detail(dose)}"

    /**
     * `4 doses left, use by Sun 17 Jan`, `7 doses left, then empty`, or `Expired, use by Mon 14 Dec`. Pass [useBy], the
     * vial's last day, when it is what limits the count or is over, and nothing when the amount is the limit. [today] is
     * the day that began at 04:00.
     */
    fun dosesLeft(doses: Int, useBy: LocalDate?, today: LocalDate): String {
        val count = "${grouped(maxOf(0, doses).toString())} ${if (doses == 1) "dose" else "doses"} left"
        return when {
            useBy != null -> "${if (useBy < today) "Expired" else count}, use by ${shortDate(useBy, today)}"
            doses > 0 -> "$count, then empty"
            else -> count
        }
    }

    /**
     * The sentence above a save button, one line for each dose: amount, compound, route, site, draw from vial. What is
     * missing is said. Doses that share a route and have an amount, no site and no draw are named together. The time is
     * said once: at the end of a single line, else on a last line of its own. [takenAt] is null for now.
     */
    fun savedSentence(
        doses: List<GooseSavedDose>,
        takenAt: Long?,
        zone: ZoneId,
        today: LocalDate,
        loggedOffsetSec: Int? = null,
        place: String? = null,
    ): List<String> {
        val time = if (takenAt == null) "now" else doseDateTime(takenAt, zone, today, loggedOffsetSec, place)
        val lines = mutableListOf<String>()
        val named = mutableSetOf<Route>()
        for (dose in doses) {
            val route = dose.route
            if (route == null || !isPlain(dose)) {
                lines += saved(dose)
            } else if (named.add(route)) {
                val alike = doses.filter { isPlain(it) && it.route == route }
                lines += together(alike.map { this.dose(it.amount, it.compound) }, route)
            }
        }
        if (lines.size == 1) return listOf("${lines[0]}, $time")
        if (lines.size > 1) lines += "${if (doses.size == 2) "Both" else "All ${doses.size}"} taken $time"
        return lines
    }

    /**
     * The three lines above "Save vial": what it was mixed from, one dose with its draw, then its last day and what is
     * left. The full amount and what is left never share a line. What is missing is said. [today] is the day that began at
     * 04:00: the vial has expired once that is later than its last day.
     */
    fun savedVial(vial: GooseSavedVial, today: LocalDate): List<String> {
        val contents = dose(amount(vial.amount, vial.unit), vial.compound)
        val water = vial.waterMilliliters
        val first = if (water == null) {
            "${vial.name}, $contents, not mixed"
        } else {
            val date = if (vial.mixed == null) "" else "${shortDate(vial.mixed, today)} "
            "${vial.name}, mixed ${date}from ${closed(contents)} and ${amount(water, DoseUnit.ML).text} water" +
                if (vial.mixed == null) ", date not recorded" else ""
        }
        val last = mutableListOf<String>()
        if (vial.useBy != null) {
            last += "Use by ${shortDate(vial.useBy, today)}" + if (vial.useBy < today) ", expired" else ""
        } else if (water != null) {
            last += "No use-by date"
        }
        last += when {
            vial.left.isFinite() -> "${amountLeft(vial.left, vial.unit).text} left"
            last.isEmpty() -> "Amount left not recorded"
            else -> "amount left not recorded"
        }
        // The first line has said that it is not mixed.
        val draw = if (vial.draw.strength == null) "No draw until water is added" else vial.draw.detail(vial.dose)
        return listOf(first, draw, last.joinToString(", "))
    }

    /** The recorded balance distinguishes same-name lots. Keep every digit needed to read it back, without rounding up.
     * The paired shortage and availability readouts below have their own conservative precision. */
    fun vialBalance(number: Double, unit: String): GooseReadout {
        if (!number.isFinite() || number < 0 || unit.isBlank()) return dash
        val digits = asTyped(number, within = 0)
        return readout(if (digits.startsWith("0." + "0".repeat(mostDigits))) "under $smallestAmount" else grouped(digits), unit)
    }

    /**
     * What is left in a vial, alone: `9.75 mg`. Rounded down, so that it never promises a dose that does not fit. Never use
     * `amount` for it: that does not round down. Pass [typed], the unit the user typed the dose in, where the two stand side by
     * side: 0.25 mg is then `250 µg`. IU and mL are never turned into a mass.
     */
    fun amountLeft(number: Double, unit: DoseUnit, typed: DoseUnit? = null): GooseReadout {
        if (!number.isFinite()) return dash
        val shown = if (typed != null && typed.family == unit.family) typed else unit
        return readout(grouped(cut(converted(number, unit, shown), up = false)), shown.symbol)
    }

    /**
     * `50 µg more than is left`, in the unit the dose was typed in. With what `amountLeft` shows for the same vial it adds up to
     * the dose. Null when the dose fits, or the two units cannot be compared.
     */
    fun moreThanLeft(dose: Double, unit: DoseUnit, left: Double, leftUnit: DoseUnit): String? {
        if (!dose.isFinite() || !left.isFinite() || unit.family != leftUnit.family) return null
        val exact = converted(left, leftUnit, unit)
        if (!(dose - exact > 1e-9)) return null
        val shown = cut(exact, up = false).toDouble()
        return "${grouped(cut(dose - shown, up = true))} ${unit.symbol} more than is left"
    }

    /** The least amount a field accepts, alone: `3.25 mg`. Rounded up, so that the number shown is one it takes. */
    fun leastAmount(number: Double, unit: DoseUnit): GooseReadout =
        if (number.isFinite()) readout(grouped(cut(number, up = true)), unit.symbol) else dash

    /** A vial's strength, alone: `5 mg/mL`. The dash while there is none. */
    fun strength(number: Double?, unit: DoseUnit = DoseUnit.MG): GooseReadout = vialStrength(number, unit) ?: dash

    // ---- Programs ----

    /** `Every 36 hours`, `Every 3 days and 12 hours`, `Every 4h 30m`, for any interval, to the minute. */
    fun interval(hours: Double?): String {
        val minutes = wholeMinutes(hours) ?: return "Interval not recorded"
        val days = minutes / 1_440
        val rest = minutes % 1_440
        if (rest == 0L) return "Every " + if (days % 7 == 0L) each(days / 7, "week") else each(days, "day")
        if (days >= 2) {
            return "Every ${counted(days, "day")} and " +
                if (rest % 60 == 0L) counted(rest / 60, "hour") else duration(rest.toDouble()).text
        }
        return "Every " + if (minutes % 60 == 0L) each(minutes / 60, "hour") else duration(minutes.toDouble()).text
    }

    /**
     * The same inside a line, with a small letter: `every 36 hours`, `Saturdays`, `Mon to Sat`, `Mon, Wed and Fri`,
     * `day 1 of 5 on`, `5 days on, 2 off`.
     */
    fun howOften(often: GooseHowOften): String = when (often) {
        is GooseHowOften.Interval -> interval(often.hours).let { it.take(1).lowercase(Locale.US) + it.drop(1) }
        is GooseHowOften.Weekdays -> {
            val days = often.days.filter { it in 1..7 }.sorted()
            val names = days.map { weekdayNames[it - 1].take(3) }
            when {
                days.isEmpty() -> "days not recorded"
                days.size == 7 -> "every day"
                days.size == 1 -> "${weekdayNames[days[0] - 1]}s"
                days.size > 2 && days.last() - days.first() == days.size - 1 -> "${names.first()} to ${names.last()}"
                else -> listed(names)
            }
        }
        is GooseHowOften.Cycle -> when {
            often.day == null -> "${counted(often.on.toLong(), "day")} on, ${often.off} off"
            often.day <= often.on -> "day ${often.day} of ${often.on} on"
            else -> "day ${often.day - often.on} of ${often.off} off"
        }
    }

    /**
     * A program's line in the list. It always gives the dose first: `250 µg every 36 hours, next Thu 24 Dec, 09:30`,
     * `250 µg every 2 days, 21:30`, `2 compounds, Mon to Sat, 07:30`, `2 mg, starts Wed 23 Dec, 22:30`. [what] is the text
     * of the dose, or `compounds(…)`. An interval of whole days under 2 weeks and chosen weekdays have a fixed time; any
     * other gives the next dose.
     */
    fun programRow(what: String, timing: GooseProgramTiming, zone: ZoneId, today: LocalDate): String = when (timing) {
        is GooseProgramTiming.Starts -> "$what, starts ${dateTime(timing.moment, zone, today)}"
        is GooseProgramTiming.Paused -> "$what, paused ${shortDate(timing.day, today)}"
        is GooseProgramTiming.Running -> {
            val words = whenTaken(timing.often, timing.times, timing.next, zone, today)
            what + (if (words.startsWith("every ")) " " else ", ") + words
        }
    }

    /**
     * The same without the dose, in a titration's row, where the step has named it: `Saturdays, 21:00`, `Every 36 hours, next
     * Thu 24 Dec, 09:30`.
     */
    fun programWhen(often: GooseHowOften, times: List<Int>, next: Long?, zone: ZoneId, today: LocalDate): String =
        capitalised(whenTaken(often, times, next, zone, today))

    /** `every 2 days, 21:30`, or `every 36 hours, next at 21:30` for one with no fixed time. */
    private fun whenTaken(often: GooseHowOften, times: List<Int>, next: Long?, zone: ZoneId, today: LocalDate): String {
        val words = howOften(often)
        val fixed = when (often) {
            is GooseHowOften.Interval -> wholeMinutes(often.hours)?.let { it % 1_440 == 0L && it < 14 * 1_440 } ?: false
            is GooseHowOften.Weekdays -> true
            is GooseHowOften.Cycle -> false
        }
        return when {
            fixed && times.isNotEmpty() -> "$words, ${this.times(times)}"
            next == null -> words
            else -> "$words, ${nextDose(next, zone, today)}"
        }
    }

    internal fun capitalised(text: String): String = text.take(1).uppercase(Locale.US) + text.drop(1)

    /** `next at 21:30`, or `next Sat 26 Dec, 21:00` on another day. */
    internal fun nextDose(moment: Long, zone: ZoneId, today: LocalDate): String =
        if (dateAtOffset(moment, offsetSec(moment, zone)) == today) {
            "next at ${time(moment, zone)}"
        } else {
            "next ${dateTime(moment, zone, today)}"
        }

    /** `2 compounds`, for a program of several. */
    fun compounds(count: Int): String = counted(count.toLong(), "compound")

    /** `3 rest or sick days left out`, beside a comparison that left them out; null when none were. The core counts them. */
    fun restOrSickLeftOut(count: Int): String? = if (count > 0) "${counted(count.toLong(), "rest or sick day")} left out" else null

    /** `3 of them rest or sick days`, after a count of gap nights that holds them; null when it holds none. */
    fun restOrSickAmong(count: Int): String? =
        if (count > 0) "$count of them ${if (count == 1) "a rest or sick day" else "rest or sick days"}" else null

    /** Where a comparison with [against] would stand, when the days it leaves out could not be read. */
    fun comparisonNotLoaded(against: String): String = "$against: ${GooseMissing.NotLoaded.text.lowercase(Locale.US)}"

    /** What to enter before there is a Healthspan age; [missing] is the core's `birthDate`, `sex` or both. Null for none. */
    fun enterDetails(missing: List<String>): String? =
        if (missing.isEmpty()) null else "Add your ${listed(missing.map { if (it == "birthDate") "date of birth" else it })}"

    /** Why [control] has no night to compare with. [nights] is the core's count up to this one, null when not read. */
    fun noNightBefore(nights: Int?, control: String): String =
        if (nights == 1) "${counted(1, "night")} recorded. $control needs 2." else "No night on the day before."

    /** Under the rows of "On board", for the compounds too low for a row. The core decides which. */
    fun almostGone(compounds: List<String>): String? =
        if (compounds.isEmpty()) null else "Under 1% of a dose left: ${listed(compounds)}"

    /** Beside a compound that was logged and has no level the core can give. */
    const val noLevel = "No level can be worked out"

    /** A year alone, with no comma: `1996`. */
    fun year(year: Int): String = (if (year < 0) MINUS else "") + year.toString().removePrefix("-")

    /** `30 years`, `1 year` */
    fun years(count: Int): GooseReadout = readout(whole(count.toLong()), if (count == 1 || count == -1) "year" else "years")

    /** Beside the charge: `12 days est.`, `1 day est.`, and under a day `18 h est.` Rounded down, so it never promises more. */
    fun batteryLasts(hours: Double): GooseReadout {
        if (!hours.isFinite() || hours < 0) return dash
        val whole = floor(minOf(hours, 1e9)).toLong()
        val days = whole / 24
        return if (days > 0) readout(grouped(days.toString()), if (days == 1L) "day est." else "days est.") else readout(whole.toString(), "h est.")
    }

    /** The age Healthspan works out from a week: `34.2 years` */
    fun healthspanAge(years: Double): GooseReadout = measured(years, 1, "years")

    /**
     * The place in a time zone's name: `Perth`, `Buenos Aires`. Null for a zone that has none, such as `UTC` or one that is only an
     * offset. Its row is then left out.
     */
    fun place(zone: String): String? {
        val parts = zone.split('/').filter { it.isNotEmpty() }
        return if (parts.size < 2 || parts[0] == "Etc") null else parts.last().replace('_', ' ')
    }

    /** Under the version: `Build 41`. */
    fun build(number: String): String = "Build $number"

    private val lineEnd = Regex("\\r\\n|[\\n\\r\\u000B\\u000C\\u0085\\u2028\\u2029]")

    /**
     * The paragraphs of a licence. Its file breaks lines at about 80 characters, which is wider than a phone. A line that only goes
     * on there is joined to the one before it, so the page wraps it. Every other line break stays, and no word changes. Every line end
     * that Unicode knows counts, and a Windows one is one.
     */
    fun licenceParagraphs(text: String): List<String> {
        // A line at least this long was broken because it was full.
        val full = 60
        val out = mutableListOf<String>()
        var last: String? = null
        for (line in text.split(lineEnd)) {
            val words = line.trim()
            if (words.isEmpty()) {
                last = null
                continue
            }
            val before = last
            if (before != null) {
                val goesOn = before.codePointCount(0, before.length) >= full && !words.startsWith("- ")
                out[out.lastIndex] += (if (goesOn) " " else "\n") + words
            } else {
                out += words
            }
            last = words
        }
        return out
    }

    /**
     * In the key of a plot, for the lines of a scale whose numbers do not stand in the plot: `Lines at 50% and 70%`. One entry for
     * all of them, in the order given. Empty with none.
     */
    fun linesAt(values: List<GooseReadout>): String =
        if (values.isEmpty()) "" else "${if (values.size == 1) "Line" else "Lines"} at ${listed(values.map { it.text })}"

    /**
     * Under a plot of levels, the compounds it does not draw: `Not in this plot: Semaglutide (SC Weekly) and L-Theanine`. The
     * names stand in the order given. From four on it is the first two and a number, `Not in this plot: Semaglutide (SC
     * Weekly), L-Theanine and 8 more`, so that the line stays short. Empty with no names.
     */
    fun notInPlot(names: List<String>): String {
        if (names.isEmpty()) return ""
        val shown = if (names.size > 3) names.take(2) + "${grouped((names.size - 2).toString())} more" else names
        return "Not in this plot: ${listed(shown)}"
    }

    /** Under the first eight rows of a list: `Show 6 more`. */
    fun showMore(count: Int): String = "Show ${grouped(count.toString())} more"

    /**
     * A night in a plot of the nights around a dose. 0 is the first night after it: `Night of the dose`, `1 night before`,
     * `2 nights after`.
     */
    fun nightFromDose(night: Int): String =
        if (night == 0) "Night of the dose" else "${counted(abs(night.toLong()), "night")} ${if (night < 0) "before" else "after"}"

    /**
     * The sentence above "Save" for a program of one compound: what, how much, which way, how often, at what time, then its
     * start and its end. Steps have a line of their own: `0.25 mg for 8 doses, then 0.5 mg for 8 doses, then 1 mg`.
     */
    fun savedProgram(program: GooseSavedProgram, today: LocalDate): List<String> {
        val steps = program.steps
        val what = if (steps.size == 1) dose(steps[0].amount, program.compound) else program.compound
        val timing = schedule(program.often, program.times, program.starts, program.ends, today)
        val line = "$what, ${inSentence(program.route)}, $timing"
        if (steps.size <= 1) return listOf(line)
        return listOf(
            line,
            steps.joinToString(", then ") { step ->
                step.amount.text + if (step.doses == null) "" else " for ${counted(step.doses.toLong(), "dose")}"
            },
        )
    }

    /**
     * The same for a program of several compounds: its name, then the doses, then when. Doses that share a route are named
     * together, and `Mon to Sat, 07:30, from Mon 23 Nov, no end` is the last line.
     */
    fun savedProgram(
        name: String,
        doses: List<GooseProgramDose>,
        often: GooseHowOften,
        times: List<Int>,
        starts: LocalDate,
        ends: LocalDate?,
        today: LocalDate,
    ): List<String> {
        val lines = mutableListOf(name)
        val named = mutableSetOf<Route>()
        for (one in doses) {
            if (!isRecorded(one.amount)) {
                lines += together(listOf(dose(one.amount, one.compound)), one.route)
            } else if (named.add(one.route)) {
                val alike = doses.filter { isRecorded(it.amount) && it.route == one.route }
                lines += together(alike.map { dose(it.amount, it.compound) }, one.route)
            }
        }
        lines += capitalised(schedule(often, times, starts, ends, today))
        return lines
    }

    /** `every 2 days, 21:30, from Wed 23 Dec, no end` */
    private fun schedule(often: GooseHowOften, minutes: List<Int>, starts: LocalDate, ends: LocalDate?, today: LocalDate): String {
        val parts = mutableListOf(howOften(often))
        var start = "from ${shortDate(starts, today)}"
        if (minutes.isNotEmpty()) {
            // Without whole days there is no fixed time, only that of the first dose.
            if (often is GooseHowOften.Interval && !isWholeDays(often.hours)) {
                start += ", ${times(minutes)}"
            } else {
                parts += times(minutes)
            }
        }
        parts += start + if (ends == null) ", no end" else " to ${shortDate(ends, today)}"
        return parts.joinToString(", ")
    }

    /**
     * A snoozed dose has one form: `Due since 21:00, snoozed until 21:45`. This one is for the line under the title of a due
     * card, when it is true of every dose on it.
     */
    fun cardSnoozed(dueSince: Long, until: Long, zone: ZoneId): String =
        "Due since ${time(dueSince, zone)}, snoozed until ${time(until, zone)}"

    /** The same words, in the row of one snoozed dose when others on the card are not. */
    fun doseSnoozed(due: Long, until: Long, zone: ZoneId): String = cardSnoozed(dueSince = due, until = until, zone = zone)

    // ---- A dose, as the sheets name it. The rest is in `GooseFormatterDoses.kt` ----

    /** `2.5 mg is 10 times your usual dose` */
    fun timesUsual(amount: GooseReadout, times: Double): String =
        "${amount.text} is ${if (times.isFinite()) grouped(trimmed(fixed(times, 1))) else noValue} times your usual dose"

    /**
     * A step of the ruler, on its two buttons: `+25 mg`, `−0.05 mg`, `+5 min`. Never rounded. The unit is text, because the
     * ruler also moves minutes, energy and food.
     */
    fun step(number: Double, unit: String): GooseReadout {
        if (!number.isFinite()) return dash
        val sign = if (number < 0) MINUS else if (number > 0) "+" else ""
        return readout(sign + grouped(asTyped(number)), unit)
    }

    /**
     * Above the buttons of a due card: `Saves both as taken now, 21:35, site not recorded`. [siteMissing] is true when one of
     * the doses takes a site and has none.
     */
    fun takeLine(doses: Int, now: Long, zone: ZoneId, siteMissing: Boolean): String {
        val what = when (doses) {
            1 -> "it"
            2 -> "both"
            else -> "all $doses"
        }
        return "Saves $what as taken now, ${time(now, zone)}${if (siteMissing) ", site not recorded" else ""}"
    }

    /**
     * The same after a stack was saved in part, for the one that was not: `Saves 250 µg BPC-157 as taken now, 22:37, site not
     * recorded`.
     */
    fun takeLine(amount: GooseReadout, compound: String, now: Long, zone: ZoneId, siteMissing: Boolean): String =
        "Saves ${closed(dose(amount, compound))} as taken now, ${time(now, zone)}${if (siteMissing) ", site not recorded" else ""}"

    // ---- A vial's strength ----

    /** Under the two fields that make the strength: `10 mg in 2 mL is 5 mg/mL`. Null until both are above 0. */
    fun mixedStrength(number: Double?, unit: DoseUnit, waterMilliliters: Double?): String? {
        if (number == null || waterMilliliters == null || !(number > 0) || !(waterMilliliters > 0)) return null
        val strength = vialStrength(number / waterMilliliters, unit) ?: return null
        return "${amount(number, unit).text} in ${amount(waterMilliliters, DoseUnit.ML).text} is ${strength.text}"
    }

    /**
     * A saved vial whose strength changed: `Vial A is now 4 mg/mL, was 5. From it, 0.25 mg is 6.3 units rounded, was 5`. Null
     * when it did not, or there was none before. Both draws are for [dose]. Without a dose only the strength is said, as in the
     * notice after Save. After "was" only what is the same is left out, so another unit and a rounded number are named:
     * `was 5 mg/mL`, `was 8.3 rounded`.
     */
    fun strengthChanged(was: GooseDraw, now: GooseDraw, dose: GooseReadout? = null): String? {
        val before = was.strength ?: return null
        val after = now.strength ?: return drawChanged(was, now, dose)
        if (after == before) return null
        val old = if (before.parts[0].unit == after.parts[0].unit) before.parts[0].number else before.text
        val line = "${now.vial} is now ${after.text}, was $old"
        if (dose == null || !isRecorded(dose) || was.value == now.value) return line
        if (!now.hasDraw) return "$line. No draw for ${dose.text}, was ${was.value.text}"
        val sentence = "$line. From it, ${dose.text} is ${now.value.text}"
        if (!was.hasDraw) return sentence
        val rounded = if (was.value.text.endsWith(" rounded")) " rounded" else ""
        return "$sentence, was ${was.value.parts[0].number}$rounded"
    }

    /**
     * A new vial beside the last one of its compound: `From Vial E, 250 µg is 10 units, 0.1 mL on U-100, at 2.5 mg/mL. Vial C is
     * stronger, at 5 mg/mL`. It never gives the units of the other vial: under a new vial they would be read as its own. Null
     * when the strength is the same. Without a dose only the second sentence is said.
     */
    fun strengthDiffers(last: GooseDraw, now: GooseDraw, dose: GooseReadout? = null): String? {
        val before = last.strength ?: return null
        val after = now.strength ?: return null
        if (after == before) return null
        val old = last.perMilliliter
        val new = now.perMilliliter
        val other = if (before.parts[0].unit == after.parts[0].unit && old != null && new != null) {
            "${last.vial} is ${if (old > new) "stronger" else "weaker"}, at ${before.text}"
        } else {
            "${last.vial} is at ${before.text}"
        }
        return drawFrom(now, dose)?.let { "$it. $other" } ?: other
    }

    /**
     * The question before a strength far from the last one is saved: `0.5 mg/mL is 10 times weaker than before`, or
     * `than Vial B`. The form decides when to ask.
     */
    fun strengthQuestion(now: Double, was: Double, unit: DoseUnit, vial: String?): String? {
        val shown = vialStrength(now, unit)
        if (shown == null || !was.isFinite() || was <= 0 || now == was) return null
        val times = if (now < was) was / now else now / was
        val direction = if (now < was) "weaker" else "stronger"
        return "${shown.text} is ${grouped(trimmed(fixed(times, 1)))} times $direction than ${vial ?: "before"}"
    }

    /** The question when the amount typed is what is left: `Did the full vial hold 4 mg?` */
    fun fullVialQuestion(amount: GooseReadout): String = "Did the full vial hold ${amount.text}?"

    /**
     * The error for a full amount that cannot be true: `3.25 mg was already drawn from this vial`. Rounded up, so that the
     * number shown is one the field accepts.
     */
    fun alreadyDrawn(number: Double, unit: DoseUnit): String = "${leastAmount(number, unit).text} was already drawn from this vial"

    /**
     * The estimated amount in the body: `0.35 mg est.`. It starts in [unit], the unit of the compound's doses, and steps
     * down when the number is under 0.01: 0.0042 mg is `4.2 µg est.`. So take the number and the unit from the same
     * readout. Pass [estimated] = false only inside a plot whose unit label says `est.`
     */
    fun level(number: Double, unit: DoseUnit, estimated: Boolean = true): GooseReadout {
        if (!number.isFinite()) return dash
        val shown = levelUnit(number, unit)
        return readout(levelNumber(converted(number, unit, shown)), shown.symbol + if (estimated) " est." else "")
    }

    /**
     * `0.36 to 0.4 mg est.`: one unit, the one the higher end takes. When both ends read the same it is `83 mg est.` Pass
     * [estimated] = false only inside a plot whose unit label says `est.`
     */
    fun levelRange(low: Double, high: Double, unit: DoseUnit, estimated: Boolean = true): GooseReadout {
        if (!low.isFinite() || !high.isFinite()) return dash
        val shown = levelUnit(high, unit)
        val lowest = levelNumber(converted(low, unit, shown))
        val highest = levelNumber(converted(high, unit, shown))
        return readout(if (lowest == highest) highest else "$lowest to $highest", shown.symbol + if (estimated) " est." else "")
    }

    /**
     * The unit a level is shown in: [unit], or the next one down for as long as the number is under 0.01. A plot takes
     * the one of its highest value for its whole scale. IU and mL have no smaller unit.
     */
    fun levelUnit(number: Double, unit: DoseUnit): DoseUnit = when {
        !(number > 0 && number < 0.01) -> unit
        unit == DoseUnit.G -> levelUnit(converted(number, DoseUnit.G, DoseUnit.MG), DoseUnit.MG)
        unit == DoseUnit.MG -> DoseUnit.MCG
        else -> unit
    }

    /** `0.016 g/dL est.`. A concentration, so it has no smaller unit. */
    fun bloodAlcohol(number: Double, estimated: Boolean = true): GooseReadout {
        if (!number.isFinite()) return dash
        return readout(alcoholNumber(number), "g/dL" + if (estimated) " est." else "")
    }

    /** `0.016 to 0.031 g/dL est.` */
    fun bloodAlcoholRange(low: Double, high: Double, estimated: Boolean = true): GooseReadout {
        if (!low.isFinite() || !high.isFinite()) return dash
        val lowest = alcoholNumber(low)
        val highest = alcoholNumber(high)
        return readout(if (lowest == highest) highest else "$lowest to $highest", "g/dL" + if (estimated) " est." else "")
    }

    private fun alcoholNumber(number: Double): String =
        if (number <= 0) "0" else if (number < 0.001) "under 0.001" else trimmed(fixed(number, 3))

    // ---- Numbers nobody gave ----

    /** A number the app assumed because nobody gave it: `70 kg assumed`. Never for a dose, a strength or a draw. */
    fun assumed(value: GooseReadout): GooseReadout {
        val last = value.parts.lastOrNull()
        if (last == null || last.number == noValue) return value
        val unit = if (last.unit == null) "assumed" else "${last.unit} assumed"
        return GooseReadout(value.parts.dropLast(1) + GooseReadoutPart(last.number, unit, last.unit == null || last.spaced))
    }

    /** Where the bedtime behind a figure is from: `Planned bedtime`, or `Usual bedtime, from 12 nights`. One nobody gave is `assumed`. */
    fun bedtimeFrom(usualOfNights: Int?): String =
        if (usualOfNights == null) "Planned bedtime" else "Usual bedtime, from ${counted(usualOfNights, "night")}"

    /** Under a figure at a bedtime nobody set: `Assumes bed at 23:00`. `setBedtimeButton` follows it where the user can set one. */
    fun assumesBedtime(moment: Long, zone: ZoneId): String = "Assumes bed at ${time(moment, zone)}"

    /** The quiet button after it. */
    const val setBedtimeButton = "Set your bedtime"

    /**
     * Under a result that used the body the app assumes: `Assumes 70 kg`, or `Assumes 70 kg, 170 cm and 30 years`. Pass only what
     * the user has not given. Null when nothing is assumed. On the result's own page `assumesButton` follows it.
     */
    fun assumes(kilograms: Int?, centimetres: Int?, years: Int?): String? {
        val used = listOfNotNull(kilograms?.let { "$it kg" }, centimetres?.let { "$it cm" }, years?.let { "$it years" })
        return if (used.isEmpty()) null else "Assumes ${listed(used)}"
    }

    /** The quiet button after it: `Set your weight`, or `Set them in Profile` for more than one. */
    fun assumesButton(kilograms: Int?, centimetres: Int?, years: Int?): String? {
        val unset = listOfNotNull(
            kilograms?.let { "your weight" },
            centimetres?.let { "your height" },
            years?.let { "your birth date" },
        )
        return if (unset.isEmpty()) null else "Set ${if (unset.size == 1) unset[0] else "them in Profile"}"
    }

    /** A food with no weight: `1 portion, weight not recorded`. Nothing is assumed. */
    fun portions(count: Double): String {
        if (!count.isFinite() || count <= 0) return "Weight not recorded"
        val shown = figures(count, decimals = 2)
        return "$shown ${if (shown == "1") "portion" else "portions"}, weight not recorded"
    }

    // ---- Other numbers ----

    /** `82%` */
    fun percent(number: Double): GooseReadout = measured(number, 0, "%", spaced = false)

    /** `53 bpm` */
    fun heartRate(bpm: Double): GooseReadout = measured(bpm, 0, "bpm")

    /** `91 ms` */
    fun hrv(ms: Double): GooseReadout = measured(ms, 0, "ms")

    /** `14.5 br/min` */
    fun breathing(perMinute: Double): GooseReadout = measured(perMinute, 1, "br/min")

    /** `13.2`, on the scale of 0 to 21. `0.0` means worn and still, never not worn. */
    fun strain(number: Double): GooseReadout = measured(number, 1, null)

    /** `−0.2 °C`. A difference, so Fahrenheit has no 32 added. */
    fun temperatureDifference(celsius: Double, unit: GooseTemperatureUnit): GooseReadout = when (unit) {
        GooseTemperatureUnit.Celsius -> measured(celsius, 1, "°C", plus = true)
        GooseTemperatureUnit.Fahrenheit -> measured(celsius * 1.8, 1, "°F", plus = true)
    }

    /**
     * `2,140 kcal`. Pass [estimated] = true for energy burned that Goose worked out, and for a sum it is part of:
     * `982 kcal est.`
     */
    fun energy(kcal: Double, estimated: Boolean = false): GooseReadout = measured(kcal, 0, if (estimated) "kcal est." else "kcal")

    /** Eaten less burned: `Net +188 kcal est.` */
    fun netEnergy(kcal: Double, estimated: Boolean): String =
        "Net ${measured(kcal, 0, if (estimated) "kcal est." else "kcal", plus = true).text}"

    /** `1,170 kcal eaten` */
    fun eaten(kcal: Double): String = "${energy(kcal).text} eaten"

    /** `+12 vs 7 days`. [against] is what follows "vs". */
    fun difference(number: Double, decimals: Int, against: String): GooseReadout =
        measured(number, decimals, "vs $against", plus = true)

    /**
     * The difference of two numbers that both stand beside it: `+6 ms`. Each is rounded first, as it is shown, so the user can
     * check it by eye. For a difference with an average that is not shown, use `difference`.
     */
    fun change(from: Double, to: Double, unit: String?, decimals: Int = 0): GooseReadout =
        if (from.isFinite() && to.isFinite()) {
            measured(shownNumber(to, decimals) - shownNumber(from, decimals), decimals, unit, plus = true)
        } else {
            dash
        }

    /** The same for two lengths of time in minutes: 1h 17m, then 1h 19m, is `+2 min`. */
    fun lengthChange(from: Double, to: Double): GooseReadout {
        if (!from.isFinite() || !to.isFinite()) return dash
        val minutes = shownNumber(to, 0) - shownNumber(from, 0)
        val size = duration(minutes)
        if (minutes <= 0) return size
        return GooseReadout(listOf(size.parts[0].copy(number = "+${size.parts[0].number}")) + size.parts.drop(1))
    }

    /**
     * The lowest or highest number of a trend's strip. Percent and hours keep their sign, `98%` and `6h`. Any other unit is left
     * out, because the value above the strip has it: `95`.
     */
    fun scaleEnd(number: Double, unit: String, decimals: Int = 0): GooseReadout =
        measured(number, decimals, unit.takeIf { it == "%" || it == "h" }, spaced = false)

    /**
     * `69 to 103 ms`. Give the [decimals] the single value has: breathing and strain have one. Pass [plus] = true for a
     * range of differences, so that both ends keep their sign.
     */
    fun range(low: Double, high: Double, unit: String?, decimals: Int = 0, plus: Boolean = false): GooseReadout =
        if (low.isFinite() && high.isFinite()) {
            readout("${signed(low, decimals, plus)} to ${signed(high, decimals, plus)}", unit, spaced = unit != "%")
        } else {
            dash
        }

    /** Under a reading: `Usual 66 to 86 ms. +12 vs 7 days`. [range] and [difference] come from the functions of those names. */
    fun usual(range: GooseReadout, difference: GooseReadout?): String =
        "Usual ${range.text}" + if (difference == null) "" else ". ${difference.text}"

    /** How many of the measurements lie in their range: `5 of 5 in range`. */
    fun inRange(count: Int, of: Int): String = "$count of $of in range"

    /** The same for a reading that is itself a difference: `Usual −0.2 to +0.2 °C. Difference from baseline`. */
    fun usualDifference(range: GooseReadout): String = "${usual(range, null)}. Difference from baseline"

    /** `−1.1 to +1.1 °C`. Differences, so Fahrenheit has no 32 added. */
    fun temperatureRange(low: Double, high: Double, unit: GooseTemperatureUnit): GooseReadout = when (unit) {
        GooseTemperatureUnit.Celsius -> range(low, high, "°C", decimals = 1, plus = true)
        GooseTemperatureUnit.Fahrenheit -> range(low * 1.8, high * 1.8, "°F", decimals = 1, plus = true)
    }

    /** `+16 points`, `−1 point` */
    fun points(number: Double): GooseReadout {
        if (!number.isFinite()) return dash
        val text = signed(number, 0, plus = true)
        return readout(text, if (text == "+1" || text == "${MINUS}1") "point" else "points")
    }

    // ---- The body, and single facts ----

    /**
     * A weight, a height or a highest heart rate: `60.25 kg`, `181 lb`, `175.5 cm`, `5 ft 10 in`, `6 ft`. In the unit it was typed in
     * it has the digits that were typed, and in the other it is rounded: see [GooseBodyValue.digits]. Feet and inches are two parts.
     */
    fun body(body: GooseBodyValue, units: GooseBodyUnits): GooseReadout {
        val digits = body.digits(units)
        if (digits[0].isEmpty()) return dash
        val parts = digits.zip(body.number.fields(units)) { digit, unit -> GooseReadoutPart(grouped(digit), unit) }
        val shown = parts.filter { it.number != "0" }
        return GooseReadout(shown.ifEmpty { listOf(parts[0]) })
    }

    /** A weight that nobody typed here, such as one from Health Connect or a point on a plot. */
    fun bodyMass(kilograms: Double, units: GooseBodyUnits): GooseReadout =
        this.body(GooseBodyValue(GooseBodyNumber.Weight, kilograms), units)

    /** A height that nobody typed here. */
    fun height(centimetres: Double, units: GooseBodyUnits): GooseReadout =
        this.body(GooseBodyValue(GooseBodyNumber.Height, centimetres), units)

    /**
     * Under a field with a number that cannot be: `Enter a weight from 30 to 250 kg`, `Enter a height from 4 ft to 7 ft 6 in`. The
     * ends are rounded inward, so each of them is accepted.
     */
    fun enter(number: GooseBodyNumber, units: GooseBodyUnits): String {
        val low = number.limits.start
        val high = number.limits.endInclusive
        return when (number) {
            GooseBodyNumber.Weight -> {
                if (units == GooseBodyUnits.Metric) return "Enter a weight from ${range(low, high, "kg").text}"
                val least = ceil(low * GooseBodyNumber.POUNDS_PER_KILOGRAM)
                val most = floor(high * GooseBodyNumber.POUNDS_PER_KILOGRAM)
                "Enter a weight from ${range(least, most, "lb").text}"
            }
            GooseBodyNumber.Height -> {
                if (units == GooseBodyUnits.Metric) return "Enter a height from ${range(low, high, "cm").text}"
                val inch = GooseBodyNumber.CENTIMETRES_PER_INCH
                val least = ceil(low / inch) * inch
                val most = floor(high / inch) * inch
                "Enter a height from ${height(least, units).text} to ${height(most, units).text}"
            }
            GooseBodyNumber.HeartRate -> "Enter a heart rate from ${range(low, high, "bpm").text}"
        }
    }

    // ---- Words ----

    /**
     * The site from its stored code: `Left thigh`. Null for `ORAL` and `SUBLINGUAL`, which are routes: show the route
     * and no site. The older spellings are the ones the Swift `InjectionSite.fromCode` reads.
     */
    fun site(code: String?): String? =
        when (code.orEmpty().trim().uppercase(Locale.US).replace(' ', '_').replace('-', '_')) {
            "LEFT_DELT", "DELT_L" -> "Left upper arm"
            "RIGHT_DELT", "DELT_R" -> "Right upper arm"
            "LEFT_QUAD", "QUAD_L" -> "Left thigh"
            "RIGHT_QUAD", "QUAD_R" -> "Right thigh"
            "LEFT_GLUTE", "GLUTE_L" -> "Left buttock"
            "RIGHT_GLUTE", "GLUTE_R" -> "Right buttock"
            "VENTROGLUTE_L", "LEFT_VENTROGLUTE" -> "Left hip"
            "VENTROGLUTE_R", "RIGHT_VENTROGLUTE" -> "Right hip"
            "ABDOMEN_UL" -> "Abdomen, upper left"
            "ABDOMEN_UR" -> "Abdomen, upper right"
            "ABDOMEN_LL" -> "Abdomen, lower left"
            "ABDOMEN_LR" -> "Abdomen, lower right"
            "ORAL", "SUBLINGUAL" -> null
            else -> SITE_NOT_RECORDED
        }

    /** `Subcutaneous`, `Oral`, `IV bolus`, or `Not recorded` when absent. */
    fun route(route: Route?): String = when (route) {
        null -> GooseMissing.NotRecorded.text
        Route.IV_BOLUS -> "IV bolus"
        else -> route.label
    }

    fun source(source: GooseValueSource): String = when (source) {
        GooseValueSource.Strap -> "From your strap"
        GooseValueSource.WhoopImport -> "Imported from WHOOP"
        GooseValueSource.AppleHealth -> "From Apple Health"
        GooseValueSource.HealthConnect -> "From Health Connect"
        GooseValueSource.Edited -> "Edited by you"
    }

    // ---- Parts of the above ----

    private val monthNames = listOf(
        "January", "February", "March", "April", "May", "June", "July", "August", "September", "October", "November",
        "December",
    )
    private val weekdayNames = listOf("Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday")

    private val dash = readout(noValue, null)
    private val notRecorded = readout(amountNotRecorded, null)

    /** Null when there is none, or it does not come to a minute. */
    internal fun wholeMinutes(hours: Double?): Long? {
        if (hours == null || !hours.isFinite() || hours <= 0) return null
        return floor(hours * 60 + 0.5).toLong().takeIf { it > 0 }
    }

    private fun isWholeDays(hours: Double?): Boolean = wholeMinutes(hours)?.let { it % 1_440 == 0L } ?: false

    /** `2 days`, `1 day`, `2 entries`. For `entry`, and a word that takes an `s`. */
    fun counted(count: Int, word: String): String = counted(count.toLong(), word)

    fun counted(count: Long, word: String): String =
        "${whole(count)} ${if (count == 1L || count == -1L) word else if (word == "entry") "entries" else word + "s"}"

    /** A whole number with its comma, and a true minus. */
    private fun whole(count: Long): String = (if (count < 0) MINUS else "") + grouped(count.toString().removePrefix("-"))

    /** After "every": `day`, `2 days`. */
    private fun each(count: Long, word: String): String = if (count == 1L) word else counted(count, word)

    /** `a, b and c` */
    fun listed(words: List<String>): String =
        if (words.size > 1) "${words.dropLast(1).joinToString(", ")} and ${words.last()}" else words.firstOrNull().orEmpty()

    /** A check-in that says another number than the day has, or no: `Alcohol (drinks) has a number already, so it stays at 2` */
    fun numberStays(question: String, number: Double): String =
        "$question has a number already, so it stays at ${grouped(asTyped(number))}"

    /** The check-in of a day: `3 of 7 answered`. */
    fun answered(count: Int, of: Int): String = "$count of $of answered"

    internal fun isRecorded(amount: GooseReadout): Boolean = amount.parts.firstOrNull()?.unit != null

    private fun takesSite(route: Route): Boolean = route == Route.SUBCUTANEOUS || route == Route.INTRAMUSCULAR

    internal fun isInjected(route: Route): Boolean = takesSite(route) || route == Route.IV_BOLUS

    internal fun inSentence(route: Route): String =
        if (route == Route.IV_BOLUS) "IV bolus" else route.label.lowercase(Locale.US)

    /** `left thigh` or `site not recorded`, after another word. Null for a route that records no site. */
    internal fun siteInLine(code: String?, route: Route): String? {
        if (!takesSite(route)) return null
        val name = site(code) ?: SITE_NOT_RECORDED
        return if (name == SITE_NOT_RECORDED) "site not recorded" else name.take(1).lowercase(Locale.US) + name.drop(1)
    }

    /** A dose that can be named together with others of its route. */
    private fun isPlain(dose: GooseSavedDose): Boolean {
        val route = dose.route ?: return false
        return !isInjected(route) && dose.draw == null && !dose.vialExpired && isRecorded(dose.amount)
    }

    /** `120 mg Caffeine, oral`, `… and 120 mg Caffeine, both oral`, `…, … and 120 mg Caffeine, all oral`. */
    private fun together(names: List<String>, route: Route): String {
        if (names.size == 1) return "${names[0]}, ${inSentence(route)}"
        val list = listed(names.mapIndexed { index, name -> if (index == names.size - 2) closed(name) else name })
        return "$list, ${if (names.size == 2) "both" else "all"} ${inSentence(route)}"
    }

    private fun saved(saved: GooseSavedDose): String {
        val route = saved.route
        val parts = mutableListOf(dose(saved.amount, saved.compound), if (route == null) "route not recorded" else inSentence(route))
        if (route != null) {
            siteInLine(saved.site, route)?.let { parts += it }
        } else {
            site(saved.site)?.takeIf { it != SITE_NOT_RECORDED }?.let { parts += it.take(1).lowercase(Locale.US) + it.drop(1) }
        }
        if (saved.draw != null) {
            parts += saved.draw.sentence
        } else if (route != null && isInjected(route)) {
            parts += "no vial, no draw"
        }
        if (saved.vialExpired) parts += "expired"
        return parts.joinToString(", ")
    }

    private fun vialStrength(strength: Double?, unit: DoseUnit): GooseReadout? {
        if (strength == null || !strength.isFinite() || strength <= 0) return null
        return readout(figures(strength, decimals = 2), "${unit.symbol}/mL")
    }

    /**
     * Up to three decimals, and three figures under 1, rounded down or up. What subtracting leaves behind is cleared first:
     * nine decimals, the slack the core allows a vial.
     */
    private fun cut(value: Double, up: Boolean): String {
        val exact = fixed(maxOf(0.0, value), 9)
        val places = minOf(9, decimalPlaces(exact.toDouble(), decimals = 3))
        val kept = exact.dropLast(9 - places)
        val lost = exact.takeLast(9 - places).any { it != '0' }
        return trimmed(if (up && lost) fixed(kept.toDouble() + "1e-$places".toDouble(), places) else kept)
    }

    /**
     * The digits of a stored number without its sign, with what arithmetic left on it cleared: when its 12 figures, read back as a
     * number, lie within 8 units in the last place of it, they are what was meant. Else every digit is real, and all are given.
     * Only [drawn] gives another number of units.
     */
    private fun asTyped(number: Double, within: Int = 8): String {
        val size = abs(number)
        val all = trimmed(shortest(size).toPlainString())
        val meant = inFigures(all, 12)
        return if (abs(meant.toDouble() - size) <= within * Math.ulp(size)) meant else all
    }

    /** A number above 0 with up to [decimals] from 1, and three figures under 1, so it is never 0. */
    internal fun figures(value: Double, decimals: Int): String =
        grouped(trimmed(fixed(value, decimalPlaces(value, decimals))))

    /** [decimals] from 1, and as many as three figures need under 1. */
    private fun decimalPlaces(value: Double, decimals: Int): Int {
        if (value <= 0) return decimals
        var places = if (value < 1) 3 else decimals
        var firstFigure = 0.1
        while (value < firstFigure) {
            places++
            firstFigure /= 10
        }
        return places
    }

    private class Drawn(
        val figure: String, val volume: String, val milliliters: Double, val isRounded: Boolean, val isTooSmall: Boolean,
    ) {
        val units: String get() = if (isTooSmall) "under $figure" else figure
    }

    /** The narrow centre of the U-100 ruler. The headline and spoken value use the full words from [draw]. */
    fun u100Mark(units: Double): String {
        if (!units.isFinite() || units <= 0) return noValue
        val shown = drawn(units)
        val qualifier = when {
            shown.isTooSmall -> "<"
            shown.isRounded -> "≈"
            else -> ""
        }
        return "$qualifier${shown.figure} U"
    }

    /**
     * What a syringe draws. The units, the volume and the dose are one number, so it is cleared, rounded and judged here, once, on
     * the units: one decimal, and `under 0.1` before rounding, so 0.06 never reads as 0.1. The volume is written from the units
     * that are shown, so the two are always the same draw, and one `rounded` covers both.
     *
     * The units were worked out from the dose. What is 8 units in the last place there can be 17 here, because the last place of
     * a number is up to twice as large, for its size, as that of another, and each step adds some. So they are cleared within 24:
     * a dose that reads exact never has a draw that is called rounded for what arithmetic left.
     */
    private fun drawn(units: Double): Drawn {
        val exact = asTyped(units, within = 24)
        val number = exact.toDouble()
        val isTooSmall = number < 0.1
        val shown = if (isTooSmall) "0.1" else trimmed(fixed(number, 1))
        val volume = trimmed(fixed(shown.toDouble() / PkReconstitutionMath.U100_UNITS_PER_ML, 3))
        val under = if (isTooSmall) "under " else ""
        return Drawn(
            figure = grouped(shown), volume = under + grouped(volume), milliliters = volume.toDouble(),
            isRounded = !isTooSmall && shown != exact, isTooSmall = isTooSmall,
        )
    }

    private fun readout(number: String, unit: String?, spaced: Boolean = true): GooseReadout =
        GooseReadout(listOf(GooseReadoutPart(number, unit, spaced)))

    private fun weekdayName(day: LocalDate): String = weekdayNames[day.dayOfWeek.value - 1]

    private fun twoDigits(value: Int): String = if (value < 10) "0$value" else value.toString()

    private fun offsetSec(moment: Long, zone: ZoneId): Int = zone.rules.getOffset(Instant.ofEpochSecond(moment)).totalSeconds

    private fun dateAtOffset(moment: Long, offsetSec: Int): LocalDate =
        LocalDate.ofEpochDay(Math.floorDiv(moment + offsetSec, 86_400L))

    private fun timeAtOffset(moment: Long, offsetSec: Int): String =
        time(minutesAfterMidnight = (Math.floorMod(moment + offsetSec, 86_400L) / 60).toInt())

    /** The day that began at 04:00, by the local clock. The app's `logicalDay` is the same rule. */
    private fun logicalDay(moment: Long, zone: ZoneId): LocalDate =
        Instant.ofEpochSecond(moment).atZone(zone).toLocalDateTime().minusHours(4).toLocalDate()

    private fun relative(moment: Long, now: Long): String {
        val seconds = abs(moment - now)
        val ahead = moment > now
        val minutes = (seconds + 30) / 60
        if (minutes == 0L) return "now"
        if (minutes < 60) return relative(minutes, "minute", ahead)
        val hours = (seconds + 1_800) / 3_600
        if (hours < 24) return relative(hours, "hour", ahead)
        return relative((seconds + 43_200) / 86_400, "day", ahead)
    }

    private fun relative(count: Long, word: String, ahead: Boolean): String {
        val length = "${grouped(count.toString())} $word${if (count == 1L) "" else "s"}"
        return if (ahead) "in $length" else "$length ago"
    }

    private fun measured(
        number: Double,
        decimals: Int,
        unit: String?,
        spaced: Boolean = true,
        plus: Boolean = false,
    ): GooseReadout = if (number.isFinite()) readout(signed(number, decimals, plus), unit, spaced) else dash

    /** [number] as it reads once it is rounded. */
    private fun shownNumber(number: Double, decimals: Int): Double {
        val size = fixed(number, maxOf(0, decimals)).toDouble()
        return if (number < 0) -size else size
    }

    /** Rounded half away from zero on the number's shortest decimal digits. A result of zero has no sign. */
    private fun signed(number: Double, decimals: Int, plus: Boolean = false): String {
        val digits = fixed(number, maxOf(0, decimals))
        if (digits.all { it == '0' || it == '.' }) return digits
        return (if (number < 0) MINUS else if (plus) "+" else "") + grouped(digits)
    }

    /** The size of [number], without its sign, to [decimals] places. */
    internal fun fixed(number: Double, decimals: Int): String =
        shortest(abs(number)).setScale(decimals, RoundingMode.HALF_UP).toPlainString()

    /**
     * The fewest digits that read back as [size], which is how Swift prints it. `Double.toString` is not used, because
     * some versions of Java print more digits than that.
     */
    private fun shortest(size: Double): BigDecimal {
        val exact = BigDecimal(size)
        for (digits in 1..16) {
            val candidate = exact.round(MathContext(digits, RoundingMode.HALF_EVEN))
            if (candidate.toString().toDouble() == size) return candidate
        }
        return exact.round(MathContext(17, RoundingMode.HALF_EVEN))
    }

    internal fun trimmed(digits: String): String = if ('.' in digits) digits.trimEnd('0').trimEnd('.') else digits

    /** A comma between thousands, before the decimal point only. */
    internal fun grouped(digits: String): String {
        val whole = digits.substringBefore('.')
        return whole.reversed().chunked(3).joinToString(",").reversed() + digits.drop(whole.length)
    }

    private fun converted(number: Double, from: DoseUnit, to: DoseUnit): Double =
        if (from == to) number else number * (from.toCanonicalFactor / to.toCanonicalFactor)

    /**
     * Whole from 10, one decimal from 1, two figures from 0.01 with no zeros at the end, and `under 0.01` below that.
     * `0` only when there is nothing.
     */
    private fun levelNumber(value: Double): String = when {
        value <= 0 -> "0"
        value < 0.01 -> "under 0.01"
        value >= 10 -> grouped(fixed(value, 0))
        value >= 1 -> fixed(value, 1)
        else -> trimmed(fixed(value, if (value >= 0.1) 2 else 3))
    }
}
