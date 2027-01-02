package com.noop.biohack.format

import java.time.LocalDate
import java.time.ZoneId

// What a page says about a scored night: the last score, how far a new user is from a first one, how sure a score is, and what was
// slept. The line under a plot of nights is `nights`, in `GooseFormatterDoses.kt`. The Swift twin is `GooseFormatterNights.swift`, and
// the same table holds the two together. Each function here has to be imported by name.
//
// None of these decides anything: which night is the last with a score, and how many a score needs, comes from the core.

/** How sure the core is of a score. There is none while no score can be given. */
enum class GooseConfidence {
    /** There are nights to compare with, and more will change it. */
    Building,
    Solid,
}

/** Over the last score, beside a missing one: `Last score, Tue 22 Dec`. */
fun GooseFormatter.lastScore(day: LocalDate, today: LocalDate): String = "Last score, ${shortDate(day, today)}"

/** The nights a new user has of those a first score needs: `2 of 4`. */
fun GooseFormatter.nightsSoFar(have: Int, need: Int): GooseReadout =
    GooseReadout(listOf(GooseReadoutPart(grouped(have.toString()), "of ${grouped(need.toString())}")))

/** Under it: `2 more to the first score`. */
fun GooseFormatter.moreToFirstScore(nights: Int): String = "${grouped(nights.toString())} more to the first score"

/** `Solid confidence, 28 baseline nights` */
fun GooseFormatter.confidence(confidence: GooseConfidence, baselineNights: Int): String {
    val word = if (confidence == GooseConfidence.Solid) "Solid" else "Building"
    return "$word confidence, ${counted(baselineNights, "baseline night")}"
}

/** `7h 40m of 8h needed` */
fun GooseFormatter.slept(minutes: Double, needed: Double): GooseReadout =
    GooseReadout(duration(minutes).parts + GooseReadoutPart(ofNeeded(needed)))

/** Under the way to the Health monitor: `5 of 5 vitals in range`. [judged] counts those that have a reading and a range. */
fun GooseFormatter.vitalsInRange(count: Int, judged: Int): String =
    "${grouped(count.toString())} of ${grouped(judged.toString())} ${if (judged == 1) "vital" else "vitals"} in range"

/** Over the levels of a night whose hours nobody knows: `No sleep times, so this shows 22:00 to 07:00.` */
fun GooseFormatter.noSleepTimes(start: Long, end: Long, zone: ZoneId): String =
    "No sleep times, so this shows ${timeRange(start, end, zone)}."

// The page of a night

/** A line across a plot of time asleep: `Need 8h`. */
fun GooseFormatter.need(minutes: Double): String = "Need ${duration(minutes).text}"

/** Two lengths of time as one range, with the unit once where both are under an hour: `1h 8m to 1h 31m`, `30 to 55 min`. */
fun GooseFormatter.lengthRange(low: Double, high: Double): GooseReadout {
    val from = duration(low)
    val until = duration(high)
    val first = from.parts.firstOrNull() ?: return from
    val last = until.parts.firstOrNull() ?: return from
    if (from.parts.size == 1 && until.parts.size == 1 && first.unit == "min" && last.unit == "min") {
        return GooseReadout(listOf(GooseReadoutPart("${first.number} to ${last.number}", "min")))
    }
    return GooseReadout(listOf(GooseReadoutPart("${from.text} to ${until.text}")))
}

/** A length of time against an average that is not shown: `+6 min vs 7 days`, `−1h 5m vs 7 days`. [against] is what follows "vs". */
fun GooseFormatter.lengthDifference(minutes: Double, against: String): GooseReadout =
    GooseReadout(lengthChange(0.0, minutes).parts + GooseReadoutPart("vs $against"))

/**
 * Under a stage: `17% of night. Usual 1h 8m to 1h 31m. +6 min vs 7 days`. [ofNight] is the time in bed, and [usual] is the text of
 * `usual`, or why there is none.
 */
fun GooseFormatter.stage(minutes: Double, ofNight: Double, usual: String): String =
    if (!(ofNight > 0) || !minutes.isFinite() || !ofNight.isFinite()) usual else "${percent(minutes / ofNight * 100).text} of night. $usual"

/** Under the lowest heart rate: `4h 17m after falling asleep`. */
fun GooseFormatter.afterFallingAsleep(moment: Long, fellAsleep: Long): String =
    "${duration(maxOf(0L, moment - fellAsleep) / 60.0).text} after falling asleep"

/** Under the way to the planner: `Tonight, 23:00 to 07:00`. */
fun GooseFormatter.tonight(bed: Long, wake: Long, zone: ZoneId): String = "Tonight, ${timeRange(bed, wake, zone)}"

/** Beside a figure of the night before: `This night 7h 40m, +28 min`. [change] is from that night to this one. */
fun GooseFormatter.thisNight(value: GooseReadout, change: GooseReadout): String = "This night ${value.text}, ${change.text}"

/** The same when this night has no such figure: `This night has none. Too few clean beats`. */
fun GooseFormatter.thisNightHasNone(why: GooseMissing): String = "This night has none. ${why.text}"

/** Over the question whether the strap found a nap: `Possible nap, 13:10 to 13:40`. */
fun GooseFormatter.possibleNap(start: Long, end: Long, zone: ZoneId): String = "Possible nap, ${timeRange(start, end, zone)}"

/** The button that takes a nap away: `Delete nap, 13:10 to 13:40`. */
fun GooseFormatter.deleteNapButton(start: Long, end: Long, zone: ZoneId): String = "Delete nap, ${timeRange(start, end, zone)}"

// The page of the nights

/** Behind the last day of a page of many nights: `To Tue 22 Dec`. */
fun GooseFormatter.endsOn(day: LocalDate, today: LocalDate): String = "To ${shortDate(day, today)}"

/** Under a night of a list: `96% of what you needed`. */
fun GooseFormatter.ofWhatYouNeeded(percent: Double): String = "${this.percent(percent).text} of what you needed"

/** Beside the way to the planner: `Bed 23:00`. */
fun GooseFormatter.bed(at: Long, zone: ZoneId): String = "Bed ${time(at, zone)}"

/** The nights a figure rests on, and the days they lie in: `12 nights, 9 to 22 Dec`. */
fun GooseFormatter.nightsAmong(nights: Int, first: LocalDate, last: LocalDate, today: LocalDate): String =
    "${counted(nights, "night")}, ${dayRange(first, last, today)}"

/** Beside what was worked out with a need that is not the user's own yet: `8h is the default need. Your own shows after 7 nights`. */
fun GooseFormatter.defaultNeed(minutes: Double, ownAfter: Int): String =
    "${duration(minutes).text} is the default need. Your own shows after ${counted(ownAfter, "night")}"

// The planner

/** Over tonight's wake time, how long the bed is planned for: `8h in bed`. */
fun GooseFormatter.inBed(minutes: Double): String = "${duration(minutes).text} in bed"

/** Under a bedtime that is behind: `Bedtime has passed. 5h 40m of sleep is still possible`. */
fun GooseFormatter.bedtimePassed(sleepLeft: Double): String = "Bedtime has passed. ${duration(sleepLeft).text} of sleep is still possible"

/** Under the target of the planner: `All of what you need`, `85% of what you need`. */
fun GooseFormatter.shareOfNeed(percent: Double): String =
    if (percent >= 100) "All of what you need" else "${this.percent(percent).text} of what you need"

/** Beside a wake alarm that is off: `Nothing rings at 07:00`. */
fun GooseFormatter.nothingRings(atMinute: Int): String = "Nothing rings at ${time(atMinute)}"

/** Before the moment a level falls under its limit: `Below 50 mg`. */
fun GooseFormatter.below(limit: GooseReadout): String = "Below ${limit.text}"

/** The button that takes the time on a wheel, for a time of every day: `Use 06:30`. */
fun GooseFormatter.useMinuteButton(minute: Int): String = "Use ${time(minute)}"

// The edit of a night

/** What Save keeps of new times: `Night of Tue 22 Dec, 23:10 to 07:00, 7h 50m in bed`. */
fun GooseFormatter.savedNight(day: LocalDate, start: Long, end: Long, zone: ZoneId, today: LocalDate): String =
    "Night of ${shortDate(day, today)}, ${timeRange(start, end, zone)}, ${inBed((end - start) / 60.0)}"

/** What Save keeps of new stages: `1 stretch gets another stage`, `3 stretches get another stage`. */
fun GooseFormatter.stretchesChanged(count: Int): String = if (count == 1) "1 stretch gets another stage" else "$count stretches get another stage"

/** The button that takes a night away: `Delete the night of Tue 22 Dec`. */
fun GooseFormatter.deleteNightButton(day: LocalDate, today: LocalDate): String = "Delete the night of ${shortDate(day, today)}"
