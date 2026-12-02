package com.noop.ui.goose

import androidx.compose.runtime.Immutable
import com.noop.analytics.CircadianEngine
import com.noop.analytics.SleepRegularity
import com.noop.core.CoreRead
import com.noop.core.CoreSleepDebt
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure-JVM Circadian Midpoint, 7-Night Timing Corridor & Optimal Bedtime calculator (`Workstream C2`).
 */
object GooseSleepCircadianMath {

    /** Corridor axis runs from 20:00 local time to 10:00 next morning (14 hours = 840 minutes). */
    const val CORRIDOR_START_CLOCK_MIN: Int = 20 * 60
    const val CORRIDOR_SPAN_MINUTES: Int = 14 * 60
    const val TARGET_BAND_HALF_WIDTH_MIN: Int = 30
    const val WARNING_SHIFT_THRESHOLD_MIN: Int = 45
    const val DEFAULT_SLEEP_NEED_MIN: Int = 480
    const val MAX_DEBT_REPAY_TONIGHT_MIN: Int = 45

    private val shortDayFormatter = DateTimeFormatter.ofPattern("EEE", Locale.US)

    data class NightWindowInput(
        val wakeDate: LocalDate,
        val startEpochSec: Long,
        val endEpochSec: Long,
    )

    @Immutable
    data class CorridorNightBar(
        val date: LocalDate,
        val dayLabel: String,
        val hasSleep: Boolean,
        val startFraction: Float,
        val midFraction: Float,
        val endFraction: Float,
        val bedtimeText: String,
        val midsleepText: String,
        val wakeText: String,
        val signedMidpointShiftMin: Int?,
        val withinTargetBand: Boolean,
        val shiftedWarning: Boolean,
    )

    @Immutable
    data class SleepCircadianCorridorModel(
        val selectedDate: LocalDate,
        val sriScore: Int?,
        val sriPillText: String,
        val streakNights: Int,
        val streakBadgeText: String?,
        val headlineText: String,
        val phaseAlignmentText: String?,
        val phaseAligned: Boolean,
        val targetMidpointText: String,
        val targetBandStartFraction: Float,
        val targetBandEndFraction: Float,
        val targetMidpointFraction: Float,
        val nights: List<CorridorNightBar>,
        val targetBedtimeWindowText: String,
        val targetBedtimeReasonText: String,
        val habitualWakeText: String,
        val tonightNeedMinutes: Int,
    )

    fun fromCoreNights(
        selectedDate: LocalDate,
        nights: List<CoreRead.Night>,
        zone: ZoneId = ZoneId.systemDefault(),
        regularity: SleepRegularity? = null,
        sleepDebt: CoreSleepDebt.Ledger? = null,
        hrBins: List<CircadianEngine.ActivityBin> = emptyList(),
        hrDaysObserved: Int = 0,
    ): SleepCircadianCorridorModel {
        val byWakeDate = LinkedHashMap<LocalDate, NightWindowInput>()
        for (n in nights) {
            if (n.endTs <= n.startTs) continue
            val wakeDate = Instant.ofEpochSecond(n.endTs).atZone(zone).toLocalDate()
            if (wakeDate.isAfter(selectedDate)) continue
            val prev = byWakeDate[wakeDate]
            if (prev == null || (n.endTs - n.startTs) > (prev.endEpochSec - prev.startEpochSec)) {
                byWakeDate[wakeDate] = NightWindowInput(
                    wakeDate = wakeDate,
                    startEpochSec = n.startTs,
                    endEpochSec = n.endTs,
                )
            }
        }
        return evaluate(
            selectedDate = selectedDate,
            nights = byWakeDate.values.sortedBy { it.wakeDate },
            zone = zone,
            regularity = regularity,
            sleepDebt = sleepDebt,
            hrBins = hrBins,
            hrDaysObserved = hrDaysObserved,
        )
    }

    fun evaluate(
        selectedDate: LocalDate,
        nights: List<NightWindowInput>,
        zone: ZoneId = ZoneId.systemDefault(),
        regularity: SleepRegularity? = null,
        sleepDebt: CoreSleepDebt.Ledger? = null,
        hrBins: List<CircadianEngine.ActivityBin> = emptyList(),
        hrDaysObserved: Int = 0,
        tonightNeedMinutesOverride: Int? = null,
    ): SleepCircadianCorridorModel {
        val eligible = nights
            .filter { !it.wakeDate.isAfter(selectedDate) && it.endEpochSec > it.startEpochSec }
            .sortedBy { it.wakeDate }
        val byDate = eligible.associateBy { it.wakeDate }

        val recent14 = eligible.filter { !it.wakeDate.isBefore(selectedDate.minusDays(13)) }
        val observedMidpoints = recent14.map { clockMinuteOfEpoch((it.startEpochSec + it.endEpochSec) / 2L, zone) }
        val observedWakes = recent14.map { clockMinuteOfEpoch(it.endEpochSec, zone) }

        val circularMidStats = circularMeanAndSdMinutes(observedMidpoints)
        val targetMidClockMin = regularity?.midsleepMeanMin
            ?.let(::wrapClockMin)
            ?: circularMidStats.first
            ?: regularity?.midsleepMin?.let(::wrapClockMin)
            ?: (3 * 60) // 03:00 fallback when zero nights exist

        val sdMin = regularity?.midsleepSdMin?.roundToInt()
            ?: circularMidStats.second?.roundToInt()

        val habitualWakeClockMin = circularMeanAndSdMinutes(observedWakes).first ?: (7 * 60)

        val targetMidFrac = clockMinuteToCorridorFraction(targetMidClockMin)
        val targetBandStartFrac = clockMinuteToCorridorFraction(
            wrapClockMin(targetMidClockMin - TARGET_BAND_HALF_WIDTH_MIN),
        )
        val targetBandEndFrac = clockMinuteToCorridorFraction(
            wrapClockMin(targetMidClockMin + TARGET_BAND_HALF_WIDTH_MIN),
        )
        val bandLo = min(targetBandStartFrac, targetBandEndFrac)
        val bandHi = max(targetBandStartFrac, targetBandEndFrac)

        // Build 7-night corridor bars (oldest -> selectedDate)
        val bars = (6 downTo 0).map { daysAgo ->
            val d = selectedDate.minusDays(daysAgo.toLong())
            val n = byDate[d]
            if (n == null) {
                CorridorNightBar(
                    date = d,
                    dayLabel = d.format(shortDayFormatter),
                    hasSleep = false,
                    startFraction = 0f,
                    midFraction = targetMidFrac,
                    endFraction = 0f,
                    bedtimeText = "—",
                    midsleepText = "—",
                    wakeText = "—",
                    signedMidpointShiftMin = null,
                    withinTargetBand = false,
                    shiftedWarning = false,
                )
            } else {
                val bedMin = clockMinuteOfEpoch(n.startEpochSec, zone)
                val midMin = clockMinuteOfEpoch((n.startEpochSec + n.endEpochSec) / 2L, zone)
                val wakeMin = clockMinuteOfEpoch(n.endEpochSec, zone)
                val sFrac = clockMinuteToCorridorFraction(bedMin)
                val mFrac = clockMinuteToCorridorFraction(midMin)
                val eFrac = clockMinuteToCorridorFraction(wakeMin).coerceAtLeast(min(1f, sFrac + 0.04f))
                val shiftMin = signedCircularDeltaMinutes(targetMidClockMin, midMin)
                val inBand = abs(shiftMin) <= TARGET_BAND_HALF_WIDTH_MIN
                val warn = abs(shiftMin) > WARNING_SHIFT_THRESHOLD_MIN
                CorridorNightBar(
                    date = d,
                    dayLabel = d.format(shortDayFormatter),
                    hasSleep = true,
                    startFraction = sFrac,
                    midFraction = mFrac,
                    endFraction = eFrac,
                    bedtimeText = formatClockMinute(bedMin),
                    midsleepText = formatClockMinute(midMin),
                    wakeText = formatClockMinute(wakeMin),
                    signedMidpointShiftMin = shiftMin,
                    withinTargetBand = inBand,
                    shiftedWarning = warn,
                )
            }
        }

        // Consecutive midpoint lock streak working backwards from latest observed night (if within 2 days)
        val observedRecent = recent14.asReversed()
        val streakNights = if (
            observedRecent.isNotEmpty() &&
            !observedRecent.first().wakeDate.isBefore(selectedDate.minusDays(2))
        ) {
            var streak = 0
            for (night in observedRecent) {
                val midMin = clockMinuteOfEpoch((night.startEpochSec + night.endEpochSec) / 2L, zone)
                val shift = abs(signedCircularDeltaMinutes(targetMidClockMin, midMin))
                if (shift <= TARGET_BAND_HALF_WIDTH_MIN) {
                    streak++
                } else {
                    break
                }
            }
            streak
        } else {
            0
        }

        val sriInt = regularity?.sri?.takeIf { it.isFinite() }?.roundToInt()
        val sriTier = when {
            sriInt == null -> "BUILDING"
            sriInt >= 80 -> "HIGH"
            sriInt >= 65 -> "STEADY"
            else -> "VARIABLE"
        }
        val sriPillText = if (sriInt != null) "SRI $sriInt · $sriTier" else "SRI · $sriTier"
        val streakBadgeText = if (streakNights >= 3) "${streakNights}-NIGHT LOCK" else null

        val latestBar = bars.lastOrNull { it.hasSleep }
        val headlineText = when {
            recent14.isEmpty() ->
                "Wear strap overnight to map your 7-night midpoint corridor"
            streakNights >= 3 && sdMin != null ->
                "${streakNights}-night midpoint lock · ±${sdMin}m SD around ${formatClockMinute(targetMidClockMin)}"
            streakNights >= 3 ->
                "${streakNights}-night midpoint lock around ${formatClockMinute(targetMidClockMin)}"
            latestBar?.signedMidpointShiftMin != null && abs(latestBar.signedMidpointShiftMin) >= 60 -> {
                val hrs = latestBar.signedMidpointShiftMin / 60.0
                val dir = if (hrs > 0) "later" else "earlier"
                String.format(
                    Locale.US,
                    "%+.1fh midpoint shift (%s than %s habitual)",
                    hrs,
                    dir,
                    formatClockMinute(targetMidClockMin),
                )
            }
            sdMin != null && recent14.size >= 2 ->
                "Habitual midpoint ${formatClockMinute(targetMidClockMin)} · ±${sdMin}m 7-night spread"
            else ->
                "Midpoint ${formatClockMinute(targetMidClockMin)} · Awaiting 2+ nights for spread"
        }

        // Body-clock cosinor alignment when >= 3 days of HR buckets exist
        val (phaseText, phaseAligned) = evaluateBodyClockAlignment(
            hrBins = hrBins,
            hrDaysObserved = hrDaysObserved,
            habitualWakeClockMin = habitualWakeClockMin,
            latestShiftMin = latestBar?.signedMidpointShiftMin,
        )

        // Tonight's Optimal Bedtime Target
        val (tonightNeedMin, debtRepayMin) = resolveTonightNeedMinutes(
            sleepDebt = sleepDebt,
            overrideMinutes = tonightNeedMinutesOverride,
        )
        val centerBedMin = wrapClockMin(habitualWakeClockMin - tonightNeedMin)
        val bedWinStart = wrapClockMin(centerBedMin - 15)
        val bedWinEnd = wrapClockMin(centerBedMin + 15)
        val targetBedtimeWindowText = "${formatClockMinute(bedWinStart)}–${formatClockMinute(bedWinEnd)}"
        val debtClause = if (debtRepayMin > 0) " (incl. +${debtRepayMin}m sleep debt)" else ""
        val targetBedtimeReasonText =
            "Covers ${formatDurationHoursMinutes(tonightNeedMin)} need$debtClause for ${formatClockMinute(habitualWakeClockMin)} habitual wake"

        return SleepCircadianCorridorModel(
            selectedDate = selectedDate,
            sriScore = sriInt,
            sriPillText = sriPillText,
            streakNights = streakNights,
            streakBadgeText = streakBadgeText,
            headlineText = headlineText,
            phaseAlignmentText = phaseText,
            phaseAligned = phaseAligned,
            targetMidpointText = formatClockMinute(targetMidClockMin),
            targetBandStartFraction = bandLo,
            targetBandEndFraction = bandHi,
            targetMidpointFraction = targetMidFrac,
            nights = bars,
            targetBedtimeWindowText = targetBedtimeWindowText,
            targetBedtimeReasonText = targetBedtimeReasonText,
            habitualWakeText = formatClockMinute(habitualWakeClockMin),
            tonightNeedMinutes = tonightNeedMin,
        )
    }

    internal fun clockMinuteToCorridorFraction(clockMinOfDay: Int): Float {
        val wrapped = wrapClockMin(clockMinOfDay)
        var offsetFrom20h = wrapped - CORRIDOR_START_CLOCK_MIN
        if (offsetFrom20h < -180) {
            offsetFrom20h += 1440
        }
        return (offsetFrom20h.toFloat() / CORRIDOR_SPAN_MINUTES.toFloat()).coerceIn(0f, 1f)
    }

    internal fun signedCircularDeltaMinutes(referenceMin: Int, actualMin: Int): Int {
        var d = (wrapClockMin(actualMin) - wrapClockMin(referenceMin)) % 1440
        if (d > 720) d -= 1440
        if (d <= -720) d += 1440
        return d
    }

    internal fun parseDurationTextMinutes(raw: String?): Int? {
        if (raw.isNullOrBlank()) return null
        val cleaned = raw.trim().lowercase(Locale.US)
        val hourMatch = Regex("""(\d+)\s*h""").find(cleaned)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val minMatch = Regex("""(\d+)\s*m""").find(cleaned)?.groupValues?.getOrNull(1)?.toIntOrNull()
        if (hourMatch == null && minMatch == null) return null
        return (hourMatch ?: 0) * 60 + (minMatch ?: 0)
    }

    private fun resolveTonightNeedMinutes(
        sleepDebt: CoreSleepDebt.Ledger?,
        overrideMinutes: Int?,
    ): Pair<Int, Int> {
        if (overrideMinutes != null && overrideMinutes > 0) {
            val extra = (overrideMinutes - DEFAULT_SLEEP_NEED_MIN).coerceAtLeast(0)
            return overrideMinutes.coerceIn(360, 660) to extra
        }
        if (sleepDebt == null) return DEFAULT_SLEEP_NEED_MIN to 0

        val baseNeed = parseDurationTextMinutes(sleepDebt.needText)?.takeIf { it in 300..660 }
            ?: DEFAULT_SLEEP_NEED_MIN
        if (!sleepDebt.isDebt || sleepDebt.onTarget) {
            return baseNeed to 0
        }
        val debtMagnitude = parseDurationTextMinutes(sleepDebt.balanceText)
            ?: parseDurationTextMinutes(sleepDebt.headline)
            ?: 0
        if (debtMagnitude < 20) return baseNeed to 0
        val repayTonight = (debtMagnitude / 3).coerceIn(15, MAX_DEBT_REPAY_TONIGHT_MIN)
        val totalNeed = (baseNeed + repayTonight).coerceIn(360, 660)
        return totalNeed to (totalNeed - baseNeed)
    }

    private fun evaluateBodyClockAlignment(
        hrBins: List<CircadianEngine.ActivityBin>,
        hrDaysObserved: Int,
        habitualWakeClockMin: Int,
        latestShiftMin: Int?,
    ): Pair<String?, Boolean> {
        val wakeHour = habitualWakeClockMin / 60.0
        if (hrDaysObserved >= 3 && hrBins.size >= 6) {
            val effectiveDays = maxOf(hrDaysObserved, CircadianEngine.minDaysForFit)
            val est = CircadianEngine.estimatePhase(
                bins = hrBins,
                daysObserved = effectiveDays,
                habitualWakeHour = wakeHour,
            )
            if (est != null && est.confidence != CircadianEngine.PhaseConfidence.UNREADABLE) {
                val offMin = est.offsetVsScheduleMinutes
                val absMin = abs(offMin).roundToInt()
                return when {
                    absMin <= 25 ->
                        "Aligned within ${absMin.coerceAtLeast(5)}m of HR nadir" to true
                    offMin > 25 -> {
                        val hrs = offMin / 60.0
                        String.format(Locale.US, "Delayed +%.1fh past circadian window · social jetlag", hrs) to false
                    }
                    else -> {
                        val hrs = abs(offMin) / 60.0
                        String.format(Locale.US, "Advanced -%.1fh ahead of circadian window", hrs) to false
                    }
                }
            }
        }
        if (latestShiftMin != null && abs(latestShiftMin) >= 60) {
            val hrs = latestShiftMin / 60.0
            return String.format(Locale.US, "%+.1fh schedule shift vs habitual midpoint", hrs) to false
        }
        return null to true
    }

    private fun clockMinuteOfEpoch(epochSec: Long, zone: ZoneId): Int {
        val zdt = Instant.ofEpochSecond(epochSec).atZone(zone)
        return zdt.hour * 60 + zdt.minute
    }

    private fun wrapClockMin(min: Int): Int = ((min % 1440) + 1440) % 1440

    internal fun formatClockMinute(min: Int): String {
        val w = wrapClockMin(min)
        return String.format(Locale.US, "%02d:%02d", w / 60, w % 60)
    }

    private fun formatDurationHoursMinutes(totalMin: Int): String {
        val safe = totalMin.coerceAtLeast(0)
        val h = safe / 60
        val m = safe % 60
        return if (m == 0) "${h}h" else "${h}h ${m}m"
    }

    private fun circularMeanAndSdMinutes(clockMins: List<Int>): Pair<Int?, Double?> {
        if (clockMins.isEmpty()) return null to null
        var sumC = 0.0
        var sumS = 0.0
        for (m in clockMins) {
            val theta = 2.0 * PI * (wrapClockMin(m).toDouble() / 1440.0)
            sumC += cos(theta)
            sumS += sin(theta)
        }
        val c = sumC / clockMins.size
        val s = sumS / clockMins.size
        val r = hypot(c, s)
        if (r < 1e-9) return null to null
        var angle = atan2(s, c)
        if (angle < 0.0) angle += 2.0 * PI
        val meanMin = ((angle / (2.0 * PI)) * 1440.0).roundToInt() % 1440
        val sdMin = if (clockMins.size >= 2) {
            val clampedR = min(max(r, 1e-12), 1.0)
            sqrt(max(0.0, -2.0 * ln(clampedR))) * 1440.0 / (2.0 * PI)
        } else {
            null
        }
        return meanMin to sdMin
    }
}
