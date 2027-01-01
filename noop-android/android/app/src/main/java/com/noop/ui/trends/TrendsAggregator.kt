package com.noop.ui.trends

import com.noop.biohack.pk.GooseSeriesStats
import com.noop.domain.DayWindow
import com.noop.domain.TrendsRange

import com.noop.data.CoreReadPoint
import com.noop.domain.GooseChartRange
import com.noop.ui.journal.weekCount
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.TextStyle
import java.time.temporal.ChronoUnit
import java.util.Locale

/**
 * One calendar-aligned telemetry bucket emitted by [GooseTrendsAggregator] (`SM-19`).
 * Missing calendar periods are preserved explicitly with `value == null` (`isGap == true`)
 * rather than collapsing across wear gaps.
 */
data class TrendBucket(
    val startDay: String,
    val endDay: String,
    val label: String,
    val value: Double?,
    val minValue: Double?,
    val maxValue: Double?,
    val sampleCount: Int,
    val expectedDays: Int = sampleCount.coerceAtLeast(1),
    val minDay: String? = null,
    val maxDay: String? = null,
    val missingRuns: List<DayWindow> = emptyList(),
) {
    val isGap: Boolean
        get() = value == null || sampleCount <= 0

    val isPartialCoverage: Boolean
        get() = !isGap && sampleCount < expectedDays

    val hasInternalGap: Boolean
        get() = missingRuns.isNotEmpty()
}

/**
 * Calendar-aligned multi-scale trend bucketing (`SM-19` & `C10`):
 * - `7D`/`1W`: 7 daily calendar buckets (`anchorDate - 6d .. anchorDate`).
 * - `14D`: 14 daily calendar buckets.
 * - `30D`/`1M`: 30 daily calendar buckets (`anchorDate - 29d .. anchorDate`).
 * - `90D`: 90 daily calendar buckets.
 * - `6M`: 26 weekly whisker buckets (`26 × 7 = 182` days ending `anchorDate`).
 * - `1Y`: 52 weekly whisker buckets covering `anchorDate.minusYears(1) + 1d .. anchorDate`.
 * - `ALL`: adaptive daily / weekly / monthly / quarterly / yearly calendar buckets capped at
 *   `<= 48` points across 900+ days, preserving every missing calendar period, expected day counts,
 *   and extremum dates.
 */
object GooseTrendsAggregator {

    const val WEEK_DAYS: Int = 7
    const val MONTH_DAYS: Int = 30
    const val QUARTER_DAYS: Int = 90
    const val SIX_MONTH_WEEK_BUCKETS: Int = 26
    const val YEAR_WEEK_BUCKETS: Int = 52
    const val MAX_ALL_BUCKETS: Int = 48

    /** "Nov 3": a bucket's label is a fixed English key, not a date shown in the phone's order. */
    private fun shortMonthDay(d: LocalDate): String = "${d.month.getDisplayName(TextStyle.SHORT, Locale.US)} ${d.dayOfMonth}"

    /** "Nov 26": month and two-digit year. */
    private fun monthYear(ym: java.time.YearMonth): String =
        "${ym.month.getDisplayName(TextStyle.SHORT, Locale.US)} ${String.format(Locale.US, "%02d", ym.year % 100)}"

    fun aggregate(
        points: List<CoreReadPoint>,
        range: TrendsRange,
        anchorDate: LocalDate,
    ): List<TrendBucket> {
        val byDate = parseFiniteByDate(points, anchorDate)
        if (byDate.isEmpty()) return emptyList()

        return when (range) {
            TrendsRange.Week -> aggregateDaily(
                byDate = byDate,
                start = anchorDate.minusDays((WEEK_DAYS - 1).toLong()),
                end = anchorDate,
                weekdayLabels = true,
            )
            TrendsRange.Month -> aggregateDaily(
                byDate = byDate,
                start = anchorDate.minusDays((MONTH_DAYS - 1).toLong()),
                end = anchorDate,
                weekdayLabels = false,
            )
            TrendsRange.SixMonths -> aggregateWeeklyBuckets(byDate, anchorDate, SIX_MONTH_WEEK_BUCKETS)
            TrendsRange.All -> aggregateAllHistory(byDate, anchorDate)
        }
    }

    fun aggregate(
        points: List<CoreReadPoint>,
        range: GooseChartRange,
        anchorDate: LocalDate,
    ): List<TrendBucket> {
        val byDate = parseFiniteByDate(points, anchorDate)
        if (byDate.isEmpty()) return emptyList()

        return when (range) {
            GooseChartRange.D7 -> aggregateDaily(
                byDate = byDate,
                start = anchorDate.minusDays((WEEK_DAYS - 1).toLong()),
                end = anchorDate,
                weekdayLabels = true,
            )
            GooseChartRange.D14, GooseChartRange.D21 -> aggregateDaily(
                byDate = byDate,
                start = anchorDate.minusDays(range.days - 1),
                end = anchorDate,
                weekdayLabels = false,
            )
            GooseChartRange.D30 -> aggregateDaily(
                byDate = byDate,
                start = anchorDate.minusDays((MONTH_DAYS - 1).toLong()),
                end = anchorDate,
                weekdayLabels = false,
            )
            GooseChartRange.D90 -> aggregateDaily(
                byDate = byDate,
                start = anchorDate.minusDays((QUARTER_DAYS - 1).toLong()),
                end = anchorDate,
                weekdayLabels = false,
            )
            GooseChartRange.Y1 -> aggregateWeeklyBuckets(byDate, anchorDate, YEAR_WEEK_BUCKETS)
            GooseChartRange.ALL -> aggregateAllHistory(byDate, anchorDate)
        }
    }

    private fun parseFiniteByDate(
        points: List<CoreReadPoint>,
        anchorDate: LocalDate,
    ): LinkedHashMap<LocalDate, Double> {
        val byDate = LinkedHashMap<LocalDate, Double>()
        for (pt in points) {
            if (!pt.value.isFinite()) continue
            val d = runCatching { LocalDate.parse(pt.day) }.getOrNull() ?: continue
            if (!d.isAfter(anchorDate)) {
                byDate[d] = pt.value
            }
        }
        return byDate
    }

    private fun aggregateDaily(
        byDate: Map<LocalDate, Double>,
        start: LocalDate,
        end: LocalDate,
        weekdayLabels: Boolean,
    ): List<TrendBucket> {
        val total = ChronoUnit.DAYS.between(start, end).toInt() + 1
        if (total <= 0) return emptyList()
        val out = ArrayList<TrendBucket>(total)
        var d = start
        while (!d.isAfter(end)) {
            val iso = d.toString()
            val v = byDate[d]
            val label = if (weekdayLabels) {
                d.dayOfWeek.name.first().toString()
            } else {
                shortMonthDay(d)
            }
            out.add(
                TrendBucket(
                    startDay = iso,
                    endDay = iso,
                    label = label,
                    value = v,
                    minValue = v,
                    maxValue = v,
                    sampleCount = if (v != null) 1 else 0,
                    expectedDays = 1,
                    minDay = if (v != null) iso else null,
                    maxDay = if (v != null) iso else null,
                    missingRuns = if (v == null) listOf(DayWindow(d, d.plusDays(1))) else emptyList(),
                ),
            )
            d = d.plusDays(1)
        }
        return out
    }

    private fun aggregateWeeklyBuckets(
        byDate: Map<LocalDate, Double>,
        anchorDate: LocalDate,
        weekCount: Int,
    ): List<TrendBucket> {
        val out = ArrayList<TrendBucket>(weekCount)
        for (k in 0 until weekCount) {
            val weeksBack = (weekCount - 1 - k).toLong()
            val bucketEnd = anchorDate.minusDays(weeksBack * 7L)
            val bucketStart = bucketEnd.minusDays(6L)
            out.add(
                summarizeWindow(
                    byDate = byDate,
                    start = bucketStart,
                    end = bucketEnd,
                    label = shortMonthDay(bucketStart),
                ),
            )
        }
        return out
    }

    private fun aggregateAllHistory(
        byDate: Map<LocalDate, Double>,
        anchorDate: LocalDate,
    ): List<TrendBucket> {
        val earliest = byDate.keys.minOrNull() ?: return emptyList()
        val totalDays = ChronoUnit.DAYS.between(earliest, anchorDate) + 1L
        if (totalDays <= MONTH_DAYS.toLong()) {
            return aggregateDaily(byDate, earliest, anchorDate, weekdayLabels = totalDays <= WEEK_DAYS.toLong())
        }

        val weekCount = ((totalDays + 6L) / 7L).toInt()
        if (weekCount <= MAX_ALL_BUCKETS) {
            val out = ArrayList<TrendBucket>(weekCount)
            var cursor = earliest
            while (!cursor.isAfter(anchorDate)) {
                val end = minDate(cursor.plusDays(6), anchorDate)
                out.add(summarizeWindow(byDate, cursor, end, shortMonthDay(cursor)))
                cursor = cursor.plusDays(7)
            }
            return out
        }

        val startYm = YearMonth.from(earliest)
        val endYm = YearMonth.from(anchorDate)
        val monthCount = ChronoUnit.MONTHS.between(startYm, endYm).toInt() + 1
        if (monthCount <= MAX_ALL_BUCKETS) {
            val out = ArrayList<TrendBucket>(monthCount)
            var ym = startYm
            while (!ym.isAfter(endYm)) {
                val bucketStart = maxDate(ym.atDay(1), earliest)
                val bucketEnd = minDate(ym.atEndOfMonth(), anchorDate)
                out.add(summarizeWindow(byDate, bucketStart, bucketEnd, monthYear(ym)))
                ym = ym.plusMonths(1)
            }
            return out
        }

        val startQuarterIdx = earliest.year * 4 + (earliest.monthValue - 1) / 3
        val endQuarterIdx = anchorDate.year * 4 + (anchorDate.monthValue - 1) / 3
        val quarterCount = endQuarterIdx - startQuarterIdx + 1
        if (quarterCount <= MAX_ALL_BUCKETS) {
            val out = ArrayList<TrendBucket>(quarterCount)
            for (qIdx in startQuarterIdx..endQuarterIdx) {
                val year = qIdx / 4
                val q = (qIdx % 4) + 1
                val qStartMonth = (q - 1) * 3 + 1
                val qStart = maxDate(LocalDate.of(year, qStartMonth, 1), earliest)
                val qEnd = minDate(YearMonth.of(year, qStartMonth + 2).atEndOfMonth(), anchorDate)
                val label = "Q$q '${(year % 100).toString().padStart(2, '0')}"
                out.add(summarizeWindow(byDate, qStart, qEnd, label))
            }
            return out
        }

        val startYear = earliest.year
        val endYear = anchorDate.year
        val yearCount = endYear - startYear + 1
        if (yearCount <= MAX_ALL_BUCKETS) {
            val out = ArrayList<TrendBucket>(yearCount)
            for (y in startYear..endYear) {
                val yStart = maxDate(LocalDate.of(y, 1, 1), earliest)
                val yEnd = minDate(LocalDate.of(y, 12, 31), anchorDate)
                out.add(summarizeWindow(byDate, yStart, yEnd, y.toString()))
            }
            return out
        }

        // Extreme multi-decade span: fixed calendar chunks capped at MAX_ALL_BUCKETS.
        val chunkDays = ((totalDays + MAX_ALL_BUCKETS - 1) / MAX_ALL_BUCKETS).coerceAtLeast(1L)
        val out = ArrayList<TrendBucket>(MAX_ALL_BUCKETS)
        var cursor = earliest
        while (!cursor.isAfter(anchorDate)) {
            val end = minDate(cursor.plusDays(chunkDays - 1L), anchorDate)
            out.add(summarizeWindow(byDate, cursor, end, cursor.year.toString()))
            cursor = end.plusDays(1)
        }
        return out
    }

    private fun summarizeWindow(
        byDate: Map<LocalDate, Double>,
        start: LocalDate,
        end: LocalDate,
        label: String,
    ): TrendBucket {
        val observed = ArrayList<Double>()
        var minV = Double.POSITIVE_INFINITY
        var maxV = Double.NEGATIVE_INFINITY
        var minDay: LocalDate? = null
        var maxDay: LocalDate? = null
        var count = 0
        var expected = 0
        val missingRuns = ArrayList<DayWindow>()
        var runStart: LocalDate? = null
        var d = start
        while (!d.isAfter(end)) {
            expected++
            val v = byDate[d]
            if (v != null) {
                if (runStart != null) {
                    missingRuns.add(DayWindow(runStart, d))
                    runStart = null
                }
                observed.add(v)
                if (v < minV) {
                    minV = v
                    minDay = d
                }
                if (v > maxV) {
                    maxV = v
                    maxDay = d
                }
                count++
            } else {
                if (runStart == null) runStart = d
            }
            d = d.plusDays(1)
        }
        if (runStart != null) {
            missingRuns.add(DayWindow(runStart, end.plusDays(1)))
        }
        return if (count > 0) {
            TrendBucket(
                startDay = start.toString(),
                endDay = end.toString(),
                label = label,
                value = GooseSeriesStats.mean(observed),
                minValue = minV,
                maxValue = maxV,
                sampleCount = count,
                expectedDays = expected,
                minDay = minDay?.toString(),
                maxDay = maxDay?.toString(),
                missingRuns = missingRuns,
            )
        } else {
            TrendBucket(
                startDay = start.toString(),
                endDay = end.toString(),
                label = label,
                value = null,
                minValue = null,
                maxValue = null,
                sampleCount = 0,
                expectedDays = expected,
                minDay = null,
                maxDay = null,
                missingRuns = missingRuns,
            )
        }
    }

    private fun minDate(a: LocalDate, b: LocalDate): LocalDate = if (a.isBefore(b)) a else b
    private fun maxDate(a: LocalDate, b: LocalDate): LocalDate = if (a.isAfter(b)) a else b
}
