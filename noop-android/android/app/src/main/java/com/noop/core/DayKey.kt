package com.noop.core

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * Thread-safe canonical formatter and parser for `yyyy-MM-dd` day keys across `:app`.
 *
 * Backed by immutable [DateTimeFormatter.ISO_LOCAL_DATE] so call sites never allocate
 * mutable `SimpleDateFormat("yyyy-MM-dd", ...)` instances and make UTC vs local
 * [ZoneId] semantics explicit.
 */
object DayKey {
    val FORMATTER: DateTimeFormatter = DateTimeFormatter.ISO_LOCAL_DATE

    /** Format [date] as canonical `yyyy-MM-dd`. */
    fun format(date: LocalDate): String = date.format(FORMATTER)

    /** Format [epochMs] as `yyyy-MM-dd` in [zone] (defaults to [ZoneId.systemDefault]). */
    fun format(epochMs: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        Instant.ofEpochMilli(epochMs).atZone(zone).toLocalDate().format(FORMATTER)

    /** Format [epochMs] as `yyyy-MM-dd` in UTC. */
    fun formatUtc(epochMs: Long): String = format(epochMs, ZoneOffset.UTC)

    /** Format [epochSec] as `yyyy-MM-dd` in [zone] (defaults to [ZoneId.systemDefault]). */
    fun formatEpochSec(epochSec: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        Instant.ofEpochSecond(epochSec).atZone(zone).toLocalDate().format(FORMATTER)

    /** Format [epochSec] as `yyyy-MM-dd` in UTC. */
    fun formatUtcEpochSec(epochSec: Long): String = formatEpochSec(epochSec, ZoneOffset.UTC)

    /** Today's `yyyy-MM-dd` in [zone] (defaults to [ZoneId.systemDefault]). */
    fun today(zone: ZoneId = ZoneId.systemDefault()): String = LocalDate.now(zone).format(FORMATTER)

    /** Today's `yyyy-MM-dd` in UTC. */
    fun todayUtc(): String = today(ZoneOffset.UTC)

    /** Strictly parse a `yyyy-MM-dd` day key into [LocalDate], or `null` if invalid. */
    fun parseOrNull(dayKey: String): LocalDate? =
        try {
            LocalDate.parse(dayKey, FORMATTER)
        } catch (_: RuntimeException) {
            null
        }

    /**
     * Parse a `yyyy-MM-dd` day key into epoch milliseconds at start-of-day in [zone]
     * (defaults to [ZoneId.systemDefault]), or `null` if invalid.
     */
    fun parseEpochMsOrNull(dayKey: String, zone: ZoneId = ZoneId.systemDefault()): Long? =
        parseOrNull(dayKey)?.atStartOfDay(zone)?.toInstant()?.toEpochMilli()

    /** Parse a `yyyy-MM-dd` day key into epoch milliseconds at UTC midnight, or `null` if invalid. */
    fun parseUtcEpochMsOrNull(dayKey: String): Long? = parseEpochMsOrNull(dayKey, ZoneOffset.UTC)
}
