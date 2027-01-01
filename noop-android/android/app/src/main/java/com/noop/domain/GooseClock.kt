package com.noop.domain

import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlinx.coroutines.asContextElement

/** A single observation. Reads retain this across dispatcher hops and changes of phone zone. */
data class ReadContext(val instant: Instant, val zone: ZoneId, val isSample: Boolean = false) {
    val epochSec: Long get() = instant.epochSecond
    val epochMs: Long get() = instant.toEpochMilli()
    val logicalDay: LocalDate get() = LogicalDay.of(instant, zone)
    val civilDate: LocalDate get() = instant.atZone(zone).toLocalDate()

    internal fun element() = GooseSessionClocks.element(GooseSessionClocks.fixed(instant, zone, isSample))
}

/** A session samples once at read entry and again at commit. Explicit zones belong to the caller. */
interface GooseSessionClock {
    val zone: ZoneId get() = ZoneId.systemDefault()
    fun capture(zone: ZoneId = this.zone): ReadContext
    fun now(): Instant = capture().instant
    fun nowMs(): Long = now().toEpochMilli()
    fun nowSec(): Long = now().epochSecond
    fun clockIn(zone: ZoneId): Clock
}

object GooseSessionClocks {
    private class Session(private val clock: Clock, private val sample: Boolean) : GooseSessionClock {
        override val zone: ZoneId get() = clock.zone
        override fun capture(zone: ZoneId) = ReadContext(clock.instant(), zone, sample)
        override fun clockIn(zone: ZoneId): Clock = clock.withZone(zone)
    }

    private val scoped = ThreadLocal<GooseSessionClock>()

    fun live(zone: ZoneId = ZoneId.systemDefault()): GooseSessionClock = Session(Clock.system(zone), false)

    fun fixed(instant: Instant, zone: ZoneId = ZoneId.of("UTC"), isSample: Boolean = false): GooseSessionClock =
        Session(Clock.fixed(instant, zone), isSample)

    fun current(): GooseSessionClock = scoped.get() ?: com.noop.core.CoreShadowHost.sampleClock ?: live()

    /** Synchronous scopes nest. Suspend callers carry [element] through dispatcher changes. */
    fun <T> withScoped(clock: GooseSessionClock, block: () -> T): T {
        val previous = scoped.get()
        scoped.set(clock)
        return try {
            block()
        } finally {
            if (previous == null) scoped.remove() else scoped.set(previous)
        }
    }

    internal fun element(clock: GooseSessionClock = current()) = scoped.asContextElement(clock)
}

/** Local wall time, never a subtraction of four elapsed hours across a DST change. */
object LogicalDay {
    const val DEFAULT_ROLLOVER_HOUR = 4
    val rollover: LocalTime = LocalTime.of(DEFAULT_ROLLOVER_HOUR, 0)

    fun of(instant: Instant, zone: ZoneId, rolloverHour: Int = DEFAULT_ROLLOVER_HOUR): LocalDate {
        val local = instant.atZone(zone)
        return if (local.hour < rolloverHour) local.toLocalDate().minusDays(1) else local.toLocalDate()
    }

    fun start(day: LocalDate, zone: ZoneId): Long = day.atTime(rollover).atZone(zone).toEpochSecond()

    fun window(day: LocalDate, zone: ZoneId): LongRange = start(day, zone) until start(day.plusDays(1), zone)

    fun civilDate(day: LocalDate, time: LocalTime): LocalDate = if (time < rollover) day.plusDays(1) else day

    /** Earlier occurrence in an overlap. In a gap the first valid instant is the transition. */
    fun moment(day: LocalDate, time: LocalTime, zone: ZoneId): Long {
        val local = civilDate(day, time).atTime(time)
        val transition = zone.rules.getTransition(local)
        return if (transition != null && transition.isGap) transition.instant.epochSecond else local.atZone(zone).toEpochSecond()
    }
}

fun logicalDay(
    now: Instant = GooseSessionClocks.current().now(),
    zone: ZoneId = GooseSessionClocks.current().zone,
): LocalDate = LogicalDay.of(now, zone)

fun logicalDay(
    now: ZonedDateTime,
    rolloverHour: Int = LogicalDay.DEFAULT_ROLLOVER_HOUR,
): LocalDate = LogicalDay.of(now.toInstant(), now.zone, rolloverHour)

/** Doses either side of midnight belong to the night ending after their logical day. */
fun nightAfterDose(takenAtEpochSec: Long, zone: ZoneId): LocalDate =
    LogicalDay.of(Instant.ofEpochSecond(takenAtEpochSec), zone).plusDays(1)

fun logicalDayNow(
    zone: ZoneId = GooseSessionClocks.current().zone,
    rolloverHour: Int = LogicalDay.DEFAULT_ROLLOVER_HOUR,
): LocalDate = LogicalDay.of(GooseSessionClocks.current().now(), zone, rolloverHour)

fun logicalDayKeyNow(
    zone: ZoneId = GooseSessionClocks.current().zone,
    rolloverHour: Int = LogicalDay.DEFAULT_ROLLOVER_HOUR,
): String = logicalDayNow(zone, rolloverHour).toString()

/**
 * DST-safe half-open calendar day bounds `[startEpochSec, endEpochSecExclusive)` in [zone] for [date].
 * Handles 23h/25h DST transitions and half-hour shifts without assuming 86,400-second days.
 */
fun localDayBoundsEpoch(
    date: LocalDate,
    zone: ZoneId = GooseSessionClocks.current().zone,
): Pair<Long, Long> {
    val start = date.atStartOfDay(zone).toEpochSecond()
    val end = date.plusDays(1).atStartOfDay(zone).toEpochSecond()
    return start to end
}

/**
 * Half-open calendar day interval `[startEpochSec, endEpochSecExclusive)` in [zoneId].
 */
data class CivilDayInterval(
    val isoDate: String,
    val date: LocalDate,
    val zoneId: ZoneId,
    val startEpochSec: Long,
    val endEpochSecExclusive: Long,
) {
    val durationSeconds: Long get() = endEpochSecExclusive - startEpochSec
    val inclusiveRange: LongRange get() = startEpochSec..(endEpochSecExclusive - 1L)
    operator fun contains(epochSec: Long): Boolean = epochSec in startEpochSec until endEpochSecExclusive
}

/** Calendar `[00:00, next 00:00)` interval for [date] in [zoneId] (DST-aware). */
fun civilInterval(
    date: LocalDate,
    zoneId: ZoneId = GooseSessionClocks.current().zone,
): CivilDayInterval {
    val (start, end) = localDayBoundsEpoch(date, zoneId)
    return CivilDayInterval(
        isoDate = date.toString(),
        date = date,
        zoneId = zoneId,
        startEpochSec = start,
        endEpochSecExclusive = end,
    )
}

/** Calendar `[00:00, next 00:00)` interval for ISO `yyyy-MM-dd` [isoDate] in [zoneId]. */
fun civilInterval(
    isoDate: String,
    zoneId: ZoneId = GooseSessionClocks.current().zone,
): CivilDayInterval = civilInterval(LocalDate.parse(isoDate), zoneId)
