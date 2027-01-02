package com.noop.biohack.format

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.abs

// What the Strap page says about the battery, the sync and the strap's clock. The Swift twin is `GooseFormatterStrap.swift`, and the same
// table holds the two together. The strap's state is `GooseStrapState`, and its alarm `GooseStrapAlarm`. Each one here has to be imported
// by name.

/** Under [GooseFormatter.batteryLasts], what that rests on: the user's own use since the last charge, or what a strap of this kind usually does. */
fun GooseFormatter.batteryRate(isMeasured: Boolean): String = if (isMeasured) "At the rate since charging" else "At the usual rate of this strap"

/** The unit of the plot of the charge. */
val GooseFormatter.batteryUnit: String get() = "%, est. after now"

/** Under the plot: `Charged Sun 20 Dec, 20:00, from 22%`. [from] is the charge before, when the strap told it. */
fun GooseFormatter.batteryCharged(moment: Long, from: Double?, zone: ZoneId, today: LocalDate): String =
    "Charged ${dateTime(moment, zone, today)}" + (from?.let { ", from ${percent(it).text}" } ?: "")

/** From when on something is still to come: `Since 20:56`, `Since Sun 20 Dec, 23:10` */
fun GooseFormatter.since(moment: Long, zone: ZoneId, today: LocalDate): String =
    "Since ${if (dateOf(moment, zone) == today) time(moment, zone) else dateTime(moment, zone, today)}"

/** What both clocks said at one moment: `Strap 07:12, phone 09:40`. With their dates when one of the two is not today. */
fun GooseFormatter.bothClocks(strap: Long, phone: Long, zone: ZoneId, today: LocalDate): String {
    val areToday = listOf(strap, phone).all { dateOf(it, zone) == today }
    fun at(moment: Long) = if (areToday) time(moment, zone) else dateTime(moment, zone, today)
    return "Strap ${at(strap)}, phone ${at(phone)}"
}

/** When Goose set the strap's clock, and by how much: `Set Thu 3 Dec, 07:12, by 40 s`, `Set Thu 3 Dec, 07:12, by 2h 10m` */
fun GooseFormatter.clockSet(moment: Long, bySec: Long, zone: ZoneId, today: LocalDate): String {
    val size = abs(bySec)
    return "Set ${dateTime(moment, zone, today)}, by ${if (size < 60) "$size s" else duration(size / 60.0).text}"
}

private fun dateOf(moment: Long, zone: ZoneId): LocalDate = Instant.ofEpochSecond(moment).atZone(zone).toLocalDate()
