package com.noop.biohack.format

import java.time.LocalDate
import java.time.ZoneId

// What the pages about strain and sessions say: the figure out of 21, the zones with their beats and minutes, and a session in a list.
// The Swift twin is `GooseFormatterActivity.swift`, and the same table holds the two together. Each function here has to be imported
// by name.
//
// None of these decides anything. Which zone a beat is in, and whether a session has enough heart rate, comes from the core.

private val notANumber = GooseReadout(listOf(GooseReadoutPart(GooseFormatter.noValue)))

/** Strain as the figure of a page: `14.4 of 21`. */
fun GooseFormatter.strainOf21(strain: Double): GooseReadout =
    if (strain.isFinite()) GooseReadout(strain(strain).parts.map { GooseReadoutPart(it.number, "of 21") }) else notANumber

/** Under a plot of strain: `7 days scored, average 12.4. 5 imported from WHOOP`. As `nights`, for something counted by day. */
fun GooseFormatter.daysScored(scored: Int, average: GooseReadout, imported: Int): String = when {
    scored == 0 && imported > 0 -> "${counted(imported, "day")} imported from WHOOP"
    else -> "${counted(scored, "day")} scored, average ${average.text}" +
        if (imported > 0) ". ${grouped(imported.toString())} imported from WHOOP" else ""
}

/** `Zone 5`. Zone 0 is the time under zone 1. */
fun GooseFormatter.zone(number: Int): String = "Zone $number"

/**
 * The beats of a zone: `152 to 170 bpm`. Without a [last] it is the highest one, `171 bpm and over`. Without a [first] it is the time
 * under zone 1, `Below 95 bpm`, and [last] is the first beat that is not in it.
 */
fun GooseFormatter.zoneBeats(first: Int?, last: Int?): String = when {
    first != null && last != null -> range(first.toDouble(), last.toDouble(), "bpm").text
    first != null -> "${heartRate(first.toDouble()).text} and over"
    last != null -> "Below ${heartRate(last.toDouble()).text}"
    else -> GooseMissing.NotLoaded.text
}

/**
 * The time in each zone with the whole they add up to: `9 of 40 min`, `under 1 of 40 min`, `1h 5m of 1h 20m`. The minutes are those of
 * `minutesOfWhole`.
 */
fun GooseFormatter.zoneTimes(seconds: List<Int>): List<GooseReadout> {
    val parts = seconds.map { maxOf(0, it) }
    val whole = duration(((parts.sum() + 30) / 60).toDouble())
    return minutesOfWhole(parts).map { part ->
        val last = part.parts.lastOrNull() ?: return@map part
        // Both in minutes: the unit is said once, after the whole.
        val isOneUnit = part.parts.size == 1 && last.unit == "min" && whole.parts.lastOrNull()?.unit == "min"
        val unit = if (isOneUnit) "of ${whole.text}" else "${last.unit.orEmpty()} of ${whole.text}"
        GooseReadout(part.parts.dropLast(1) + GooseReadoutPart(last.number, unit, isOneUnit || last.spaced))
    }
}

/** A session under its own day: `17:00 to 17:40, 320 kcal, peak 162 bpm`. What is not known is left out. */
fun GooseFormatter.sessionThatDay(start: Long, end: Long, energy: GooseReadout?, peak: Double?, zone: ZoneId): String =
    listOfNotNull(timeRange(start, end, zone), energy?.text, peak?.let { "peak ${heartRate(it).text}" }).joinToString(", ")

/** A session in a list of many days: `Sat 19 Dec, 17:00, 40 min, 320 kcal`. [minutes] are without its pauses. */
fun GooseFormatter.session(start: Long, minutes: Double, energy: GooseReadout?, zone: ZoneId, today: LocalDate): String =
    listOfNotNull(dateTime(start, zone, today), duration(minutes).text, energy?.text).joinToString(", ")

/** Under a sum of sessions: `In one session`, `In 2 sessions`. */
fun GooseFormatter.inSessions(count: Int): String = if (count == 1) "In one session" else "In ${counted(count, "session")}"

/** What the zones rest on: `Highest heart rate in Profile, 190 bpm`. */
fun GooseFormatter.highestHeartRate(bpm: Double): String = "Highest heart rate in Profile, ${heartRate(bpm).text}"

/** Under a strain that rests on the resting heart rate of other nights: `Resting heart rate 58 bpm, from 3 nights around this day`. */
fun GooseFormatter.restingHeartRate(bpm: Double, fromNights: Int): String =
    "Resting heart rate ${heartRate(bpm).text}, from ${counted(fromNights, "night")} around this day"

/** The first and the last of the day's doses: `07:30 to 21:30`, and `07:30` for one. */
fun GooseFormatter.fromTo(first: Long, last: Long, zone: ZoneId): String =
    if (first == last) time(first, zone) else timeRange(first, last, zone)

/** `6 taken` */
fun GooseFormatter.dosesTaken(count: Int): String = "${grouped(count.toString())} taken"

/** `8,412`. The row says that they are steps. */
fun GooseFormatter.steps(count: Double): GooseReadout =
    if (count.isFinite()) GooseReadout(listOf(GooseReadoutPart(grouped(fixed(maxOf(0.0, count), 0))))) else notANumber

/** `5.24 km`, `3.26 mi` */
fun GooseFormatter.distance(metres: Double, miles: Boolean): GooseReadout {
    if (!metres.isFinite()) return notANumber
    val number = metres / if (miles) 1_609.344 else 1_000.0
    return GooseReadout(listOf(GooseReadoutPart(grouped(fixed(maxOf(0.0, number), 2)), if (miles) "mi" else "km")))
}

/** Beside the strain of a session: `17:00 to 17:40, 40 min`. [minutes] are without its pauses. */
fun GooseFormatter.sessionHours(start: Long, end: Long, minutes: Double, zone: ZoneId): String =
    "${timeRange(start, end, zone)}, ${duration(minutes).text}"

/** Under the heart rate of a session: `Peak 162 bpm, average 137 bpm`. Null when neither is known. */
fun GooseFormatter.peakAndAverage(peak: Double?, average: Double?): String? =
    listOfNotNull(peak?.let { "peak ${heartRate(it).text}" }, average?.let { "average ${heartRate(it).text}" })
        .takeIf { it.isNotEmpty() }?.let { capitalised(it.joinToString(", ")) }

/** How hard a session felt: `7 of 10`. */
fun GooseFormatter.outOf10(rating: Double): String = "${fixed(rating, 0)} of 10"

/** `Delete Cycling, Sat 19 Dec, 17:00` */
fun GooseFormatter.deleteSession(name: String, start: Long, zone: ZoneId, today: LocalDate): String =
    "Delete $name, ${dateTime(start, zone, today)}"

/** Under a count of what is listed: `Since Sun 13 Dec`. */
fun GooseFormatter.since(day: LocalDate, today: LocalDate): String = "Since ${shortDate(day, today)}"

/** Under the length of what runs now: `Since 17:00`. */
fun GooseFormatter.since(moment: Long, zone: ZoneId): String = "Since ${time(moment, zone)}"

/** Under a list of sessions: `All 4 were imported from WHOOP`, `3 of 4 were imported from WHOOP`. Null when none was. */
fun GooseFormatter.sessionsImported(imported: Int, count: Int): String? {
    if (imported <= 0) return null
    if (count == 1) return "It was imported from WHOOP"
    val which = if (imported == count) "All ${grouped(count.toString())}" else "${grouped(imported.toString())} of ${grouped(count.toString())}"
    return "$which ${if (imported == 1) "was" else "were"} imported from WHOOP"
}

/** Beside the way to Strain: `13.2 today`. */
fun GooseFormatter.strainToday(strain: Double): String = "${strain(strain).text} today"

/** The zone a heart rate is in now: `Zone 4, 152 to 170 bpm`. */
fun GooseFormatter.zoneNow(number: Int, first: Int?, last: Int?): String =
    "${zone(number)}, ${zoneBeats(first, last).replaceFirstChar { it.lowercaseChar() }}"

/** Under an energy that no heart rate went into: `From your weight and 31 min`. */
fun GooseFormatter.fromYourWeight(minutes: Double): String = "From your weight and ${duration(minutes).text}"

/** `5:12 per km`, `8:22 per mile` */
fun GooseFormatter.pace(secondsPerKm: Double, miles: Boolean): String {
    if (!secondsPerKm.isFinite() || secondsPerKm <= 0) return noValue
    val seconds = fixed(secondsPerKm * if (miles) 1.609344 else 1.0, 0).toInt()
    return "${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')} per ${if (miles) "mile" else "km"}"
}

/** One stretch of a route: `Kilometre 3`, `Mile 3`. The last one is shorter: `Last 0.40 km`. */
fun GooseFormatter.split(number: Int, metres: Double, isWhole: Boolean, miles: Boolean): String =
    if (isWhole) "${if (miles) "Mile" else "Kilometre"} $number" else "Last ${distance(metres, miles).text}"

/** In the question when a session ended: `It started Sat 19 Dec, 17:00.` */
fun GooseFormatter.itStarted(moment: Long, zone: ZoneId, today: LocalDate): String = "It started ${dateTime(moment, zone, today)}."

/** Under the recent activities of the Log sheet: `Filled from your session on Sat 19 Dec, 17:00`. */
fun GooseFormatter.filledFromSession(start: Long, zone: ZoneId, today: LocalDate): String = "Filled from your session on ${dateTime(start, zone, today)}"

/** How hard a sport is, against sitting still: `Hard, 8 times resting`. The bounds are the usual ones, 3 and 6 times. */
fun GooseFormatter.timesResting(times: Double): String {
    if (!times.isFinite() || times <= 0) return noValue
    val word = if (times < 3) "Light" else if (times < 6) "Moderate" else "Hard"
    val whole = kotlin.math.floor(times + 0.5).toInt()
    return if (whole <= 1) "$word, little more than resting" else "$word, $whole times resting"
}

/** When a session was: `20:21 to 21:01` for one of today, `Sat 19 Dec, 17:00 to 17:40` for another day. */
fun GooseFormatter.sessionTimes(start: Long, end: Long, zone: ZoneId, today: LocalDate): String =
    if (java.time.Instant.ofEpochSecond(start).atZone(zone).toLocalDate() == today) timeRange(start, end, zone)
    else "${dateTime(start, zone, today)} to ${time(end, zone)}"

/**
 * Everything the Log button saves of a session: `40 min Cycling, 320 kcal est., 20:21 to 21:01, effort and note not recorded`. [effort] is
 * the text of `outOf10`.
 */
fun GooseFormatter.savedSession(
    name: String, minutes: Double, energy: GooseReadout?, start: Long, end: Long, effort: String?, hasNote: Boolean, zone: ZoneId, today: LocalDate,
): String {
    val said = if (effort == null && !hasNote) "effort and note not recorded"
        else "effort ${effort ?: "not recorded"}, ${if (hasNote) "with a note" else "note not recorded"}"
    return listOfNotNull("${duration(minutes).text} $name", energy?.text, sessionTimes(start, end, zone, today), said).joinToString(", ")
}

/** The same of a nap: `20 min nap, 14:00 to 14:20`. */
fun GooseFormatter.savedNap(minutes: Double, start: Long, end: Long, zone: ZoneId, today: LocalDate): String =
    "${duration(minutes).text} nap, ${sessionTimes(start, end, zone, today)}"

/** The button of the pane "Time": `Use 20:21 to 21:01`. */
fun GooseFormatter.useTimesButton(start: Long, end: Long, zone: ZoneId, today: LocalDate): String = "Use ${sessionTimes(start, end, zone, today)}"
