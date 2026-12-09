package com.noop.ui.today

import com.noop.biohack.PrimaryMetric
import com.noop.biohack.TrialRecord
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.pk.PkDoseInput
import com.noop.biohack.pk.PkEngine
import com.noop.biohack.pk.PkCurveResult
import com.noop.core.CoreRead
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.designsystem.GooseTokens
import com.noop.ui.designsystem.field.FIELD_SAMPLE_COUNT
import com.noop.ui.designsystem.field.FieldFocusState
import com.noop.ui.designsystem.field.PkFieldBuilder
import com.noop.ui.designsystem.field.PkFieldChannel
import com.noop.ui.designsystem.field.PkFieldMilestone
import com.noop.ui.designsystem.field.PkFieldSeries
import com.noop.ui.designsystem.field.PkFieldSleepArc
import com.noop.ui.goose.TimedDatum
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.roundToLong

internal const val TODAY_GHOST_MIN_WINDOW_FRACTION: Float = 8f / 24f
internal const val TODAY_GHOST_MAX_WINDOW_FRACTION: Float = 20f / 24f

internal object TodayTimeStreamEngine {

    fun dayStreamWindowStartEpochSec(date: LocalDate, zone: ZoneId): Long =
        date.atTime(TODAY_STREAM_START_HOUR, 0).atZone(zone).toEpochSecond()

    fun ghostDoseEpochBounds(windowStartEpochSec: Long): ClosedRange<Long> =
        (windowStartEpochSec + TODAY_GHOST_MIN_HOUR_OFFSET_SEC)..
            (windowStartEpochSec + TODAY_GHOST_MAX_HOUR_OFFSET_SEC)

    fun clampGhostDoseEpochSec(epochSec: Long, windowStartEpochSec: Long): Long {
        val bounds = ghostDoseEpochBounds(windowStartEpochSec)
        return epochSec.coerceIn(bounds.start, bounds.endInclusive)
    }

    fun defaultGhostDoseEpochSec(windowStartEpochSec: Long): Long =
        windowStartEpochSec + TODAY_DEFAULT_GHOST_OFFSET_SEC

    fun epochToWindowFraction(epochSec: Long, windowStartEpochSec: Long): Float =
        ((epochSec - windowStartEpochSec).toDouble() / TODAY_STREAM_WINDOW_SECONDS.toDouble())
            .toFloat()
            .coerceIn(0f, 1f)

    /** Where [epochSec] sits in the window, or `-1` (no rule drawn) when it falls outside it. */
    fun windowFractionOrHidden(epochSec: Long, windowStartEpochSec: Long): Float =
        if (epochSec in windowStartEpochSec..(windowStartEpochSec + TODAY_STREAM_WINDOW_SECONDS)) {
            epochToWindowFraction(epochSec, windowStartEpochSec)
        } else {
            -1f
        }

    fun resolveGhostTrackFraction(ghostEpochSec: Long, windowStartEpochSec: Long): Float =
        epochToWindowFraction(
            epochSec = clampGhostDoseEpochSec(ghostEpochSec, windowStartEpochSec),
            windowStartEpochSec = windowStartEpochSec,
        ).coerceIn(TODAY_GHOST_MIN_WINDOW_FRACTION, TODAY_GHOST_MAX_WINDOW_FRACTION)

    /** Where [ghostEpochSec] sits on the What-If track, `0` at its 8 AM end and `1` at its 8 PM end. */
    fun ghostToTrackFraction(ghostEpochSec: Long, windowStartEpochSec: Long): Float =
        (resolveGhostTrackFraction(ghostEpochSec, windowStartEpochSec) - TODAY_GHOST_MIN_WINDOW_FRACTION) /
            (TODAY_GHOST_MAX_WINDOW_FRACTION - TODAY_GHOST_MIN_WINDOW_FRACTION)

    /** The ghost dose time a What-If track position (`0..1`) stands for. */
    fun trackFractionToGhostEpochSec(trackFraction: Float, windowStartEpochSec: Long): Long =
        fractionToGhostDoseEpochSec(
            xFraction = TODAY_GHOST_MIN_WINDOW_FRACTION +
                trackFraction.coerceIn(0f, 1f) * (TODAY_GHOST_MAX_WINDOW_FRACTION - TODAY_GHOST_MIN_WINDOW_FRACTION),
            windowStartEpochSec = windowStartEpochSec,
        )

    fun fractionToWindowEpochSec(xFraction: Float, windowStartEpochSec: Long): Long =
        windowStartEpochSec +
            (xFraction.coerceIn(0f, 1f).toDouble() * TODAY_STREAM_WINDOW_SECONDS.toDouble()).roundToLong()

    fun fractionToGhostDoseEpochSec(xFraction: Float, windowStartEpochSec: Long): Long =
        clampGhostDoseEpochSec(
            epochSec = fractionToWindowEpochSec(xFraction, windowStartEpochSec),
            windowStartEpochSec = windowStartEpochSec,
        )

    /** A planned bedtime from 16:00 to 04:00 the next morning (a 12:30 AM bed-by included), else 23:00. */
    fun resolveBedtimeEpochSec(windowStartEpochSec: Long, plannedBedtimeEpochSec: Long?): Long {
        val minBed = windowStartEpochSec + 16L * 3_600L // 16:00 same day
        val maxBed = windowStartEpochSec + TODAY_STREAM_WINDOW_SECONDS + 4L * 3_600L // 04:00 next morning
        return plannedBedtimeEpochSec?.takeIf { it in minBed..maxBed }
            ?: (windowStartEpochSec + TODAY_DEFAULT_BEDTIME_OFFSET_SEC)
    }

    fun resolveWhatIfControlLine(
        enabled: Boolean,
        ghostEpochSec: Long,
        zone: ZoneId,
        dates: GooseDateFormats = GooseDateFormats(is24Hour = false, locale = Locale.US),
    ): String {
        val base = "What if · Espresso ${TODAY_WHAT_IF_CAFFEINE_MG.roundToInt()} mg · L-Theanine ${TODAY_WHAT_IF_THEANINE_MG.roundToInt()} mg"
        if (!enabled) return "$base · off"
        val clockStr = dates.time(ghostEpochSec, zone)
        return "$base · $clockStr"
    }

    fun resolveBedtimeCaffeineLine(
        bedtimeEpochSec: Long,
        mgEst: Double,
        zone: ZoneId,
        dates: GooseDateFormats = GooseDateFormats(is24Hour = false, locale = Locale.US),
    ): String {
        val bedClockStr = dates.time(bedtimeEpochSec, zone)
        val roundedMg = mgEst.roundToInt()
        return "Caffeine at $bedClockStr $roundedMg mg est."
    }

    fun resolveSleepLatencyHonestyText(taggedNights: Int): String =
        if (taggedNights < TODAY_SLEEP_LATENCY_MIN_TAGGED_NIGHTS) {
            "Sleep latency · not modelled for you yet (needs $TODAY_SLEEP_LATENCY_MIN_TAGGED_NIGHTS tagged nights)"
        } else {
            "Sleep latency · $taggedNights tagged nights modelled"
        }

    fun countTaggedSleepLatencyNights(trials: List<TrialRecord>): Int {
        if (trials.isEmpty()) return 0
        return trials.filter { trial ->
            trial.protocol.primaryMetric == PrimaryMetric.DEEP_SLEEP_MIN ||
                trial.protocol.hypothesisStatement.contains("latency", ignoreCase = true) ||
                trial.protocol.hypothesisStatement.contains("sleep", ignoreCase = true)
        }.maxOfOrNull { trial ->
            val taggedBaseline = trial.baselineObservations.count { it.doseTaken != null }
            val taggedActive = trial.activeObservations.count { it.doseTaken != null }
            taggedBaseline + taggedActive
        } ?: 0
    }

    /**
     * Builds transient [PkDoseInput] entries for the What-If ghost simulator.
     * These are purely synthetic and must never be written to any store or repository.
     */
    fun buildGhostDoseInputs(
        config: WhatIfGhostConfig,
        windowStartEpochSec: Long,
    ): List<PkDoseInput> {
        if (!config.enabled) return emptyList()
        val clampedTime = clampGhostDoseEpochSec(config.ghostEpochSec, windowStartEpochSec)
        val out = ArrayList<PkDoseInput>(2)
        if (config.caffeineMg.isFinite() && config.caffeineMg > 0.0) {
            out.add(
                PkDoseInput(
                    id = "what_if_ghost_caffeine",
                    compoundId = PkCompoundCatalog.CAFFEINE.id,
                    quantity = DoseQuantity(config.caffeineMg, DoseUnit.MG),
                    takenAtEpochSec = clampedTime,
                ),
            )
        }
        if (config.lTheanineMg.isFinite() && config.lTheanineMg > 0.0) {
            out.add(
                PkDoseInput(
                    id = "what_if_ghost_theanine",
                    compoundId = PkCompoundCatalog.L_THEANINE.id,
                    quantity = DoseQuantity(config.lTheanineMg, DoseUnit.MG),
                    takenAtEpochSec = clampedTime,
                ),
            )
        }
        return out
    }

    fun evaluateCaffeineAtEpochMg(
        doses: List<PkDoseInput>,
        ghostDoses: List<PkDoseInput>,
        mealEpochsSec: List<Long>,
        evalEpochSec: Long,
    ): Double {
        val caffeineId = PkCompoundCatalog.CAFFEINE.id
        val minEpoch = evalEpochSec - CAFFEINE_LOOKBACK_SEC
        val activeCaffeine = (doses + ghostDoses).filter { dose ->
            !dose.doseUnknown &&
                PkCompoundCatalog.findByIdOrAlias(dose.compoundId)?.id == caffeineId &&
                dose.quantity.family == PkCompoundCatalog.CAFFEINE.unitFamily &&
                dose.takenAtEpochSec in minEpoch..evalEpochSec
        }
        if (activeCaffeine.isEmpty()) return 0.0
        val curve = PkEngine.evaluateCurve(
            compound = PkCompoundCatalog.CAFFEINE,
            doses = activeCaffeine,
            startEpochSec = evalEpochSec,
            endEpochSec = evalEpochSec + 60L,
            stepSec = 60L,
            mealEpochsSec = mealEpochsSec,
        ) as? PkCurveResult.SystemicMassCurve ?: return 0.0
        val mg = curve.points.firstOrNull()?.centralCanonical ?: 0.0
        return if (mg.isFinite()) mg.coerceAtLeast(0.0) else 0.0
    }

    fun buildSleepArc(
        mainNight: CoreRead.Night?,
        windowStartEpochSec: Long,
        tokens: GooseTokens,
    ): PkFieldSleepArc? = buildTodaySleepArc(mainNight, windowStartEpochSec, tokens)

    fun buildMeasuredHrNormalized(
        hrSamples: List<TimedDatum>,
        windowStartEpochSec: Long,
    ): List<Pair<Float, Float>> {
        val windowEnd = windowStartEpochSec + TODAY_STREAM_WINDOW_SECONDS
        val valid = hrSamples.filter { it.ts in windowStartEpochSec..windowEnd && it.value != null && it.value.isFinite() }
        if (valid.size < 2) return emptyList()
        val values = valid.mapNotNull { it.value }
        val minBpm = (values.minOrNull() ?: 40.0).coerceAtMost(45.0)
        val maxBpm = (values.maxOrNull() ?: 160.0).coerceAtLeast(minBpm + 30.0)
        val span = (maxBpm - minBpm).coerceAtLeast(1.0)
        // Downsample smoothly to <= 128 points for crisp path rendering.
        val step = (valid.size / 128).coerceAtLeast(1)
        return valid.filterIndexed { index, _ -> index % step == 0 || index == valid.lastIndex }.map { pt ->
            val xf = epochToWindowFraction(pt.ts, windowStartEpochSec)
            val yn = ((pt.value!! - minBpm) / span).toFloat().coerceIn(0f, 1f)
            xf to yn
        }
    }

    fun buildMilestones(
        windowStartEpochSec: Long,
        nowEpochSec: Long,
        bedtimeEpochSec: Long,
        mainNight: CoreRead.Night?,
        nadirEpochSec: Long?,
        nadirBpm: Double?,
        tokens: GooseTokens,
    ): List<PkFieldMilestone> = buildTodayMilestones(
        windowStartEpochSec = windowStartEpochSec,
        nowEpochSec = nowEpochSec,
        bedtimeEpochSec = bedtimeEpochSec,
        mainNight = mainNight,
        nadirEpochSec = nadirEpochSec,
        nadirBpm = nadirBpm,
        tokens = tokens,
    )

    fun computeProjection(
        windowStartEpochSec: Long,
        nowEpochSec: Long,
        plannedBedtimeEpochSec: Long?,
        activeDoses: List<PkDoseInput>,
        historyDoses: List<PkDoseInput>,
        mealEpochsSec: List<Long>,
        ghostConfig: WhatIfGhostConfig,
        measuredHr: List<Pair<Float, Float>>,
        mainNight: CoreRead.Night?,
        nadirEpochSec: Long?,
        nadirBpm: Double?,
        tokens: GooseTokens,
    ): TodayTimeStreamProjection {
        val bedtimeEpochSec = resolveBedtimeEpochSec(windowStartEpochSec, plannedBedtimeEpochSec)
        val clampedGhost = if (ghostConfig.ghostEpochSec > 0L) {
            clampGhostDoseEpochSec(ghostConfig.ghostEpochSec, windowStartEpochSec)
        } else {
            defaultGhostDoseEpochSec(windowStartEpochSec)
        }
        val ghostDoses = buildGhostDoseInputs(
            config = ghostConfig.copy(ghostEpochSec = clampedGhost),
            windowStartEpochSec = windowStartEpochSec,
        )
        val combinedHistory = buildList(activeDoses.size + historyDoses.size) {
            val seenIds = HashSet<String>(activeDoses.size + historyDoses.size)
            for (dose in activeDoses) {
                if (seenIds.add(dose.id)) add(dose)
            }
            for (dose in historyDoses) {
                if (seenIds.add(dose.id)) add(dose)
            }
        }
        val series = PkFieldBuilder.buildDayWindowSeries(
            windowStartEpochSec = windowStartEpochSec,
            doses = activeDoses,
            ghostDoses = ghostDoses,
            mealEpochsSec = mealEpochsSec,
            historyDoses = combinedHistory,
            tokens = tokens,
            milestones = buildMilestones(
                windowStartEpochSec = windowStartEpochSec,
                nowEpochSec = nowEpochSec,
                bedtimeEpochSec = bedtimeEpochSec,
                mainNight = mainNight,
                nadirEpochSec = nadirEpochSec,
                nadirBpm = nadirBpm,
                tokens = tokens,
            ),
            measuredHr = measuredHr,
            sleepArc = buildSleepArc(mainNight, windowStartEpochSec, tokens),
        )
        val baselineBedMg = evaluateCaffeineAtEpochMg(combinedHistory, emptyList(), mealEpochsSec, bedtimeEpochSec)
        val projectedBedMg = evaluateCaffeineAtEpochMg(combinedHistory, ghostDoses, mealEpochsSec, bedtimeEpochSec)
        return TodayTimeStreamProjection(
            series = series,
            baselineBedtimeCaffeineMg = baselineBedMg,
            projectedBedtimeCaffeineMg = projectedBedMg,
            bedtimeEpochSec = bedtimeEpochSec,
            clampedGhostEpochSec = clampedGhost,
        )
    }

    fun sampleTotalChannelAt(
        series: PkFieldSeries?,
        xFraction: Float,
    ): Pair<PkFieldChannel?, Double?> {
        if (series == null || !xFraction.isFinite() || series.channels.isEmpty()) return null to null
        val clamped = xFraction.coerceIn(0f, 1f)
        val pos = clamped * (FIELD_SAMPLE_COUNT - 1)
        val idx0 = floor(pos).toInt().coerceIn(0, FIELD_SAMPLE_COUNT - 1)
        val idx1 = (idx0 + 1).coerceIn(0, FIELD_SAMPLE_COUNT - 1)
        val frac = (pos - idx0).toDouble()

        var bestChannel: PkFieldChannel? = null
        var bestTotal = 0.0
        var bestScore = 0.0
        for (channel in series.channels) {
            val s0 = (channel.samples.getOrNull(idx0) ?: 0f) + (channel.ghostSamples.getOrNull(idx0) ?: 0f)
            val s1 = (channel.samples.getOrNull(idx1) ?: s0) + (channel.ghostSamples.getOrNull(idx1) ?: 0f)
            val norm = (s0 + (s1 - s0) * frac.toFloat()).coerceAtLeast(0f)

            val r0 = (channel.rawCanonicalSamples.getOrNull(idx0) ?: 0.0) +
                (channel.rawGhostCanonicalSamples.getOrNull(idx0) ?: 0.0)
            val r1 = (channel.rawCanonicalSamples.getOrNull(idx1) ?: r0) +
                (channel.rawGhostCanonicalSamples.getOrNull(idx1) ?: 0.0)
            val totalCanon = (r0 + (r1 - r0) * frac).coerceAtLeast(0.0)

            val weightedScore = norm.toDouble() * channel.weight.toDouble()
            if (totalCanon > 0.5 && (bestChannel == null || weightedScore > bestScore)) {
                bestChannel = channel
                bestTotal = totalCanon
                bestScore = weightedScore
            }
        }
        return if (bestChannel != null) bestChannel to bestTotal else null to null
    }

    fun resolveHeroOdometerDisplay(
        focus: FieldFocusState,
        series: PkFieldSeries?,
        hrSamples: List<TimedDatum>,
        restingNumeralText: String,
        restingTierText: String?,
        restingDetailText: String?,
        zone: ZoneId,
        dates: GooseDateFormats = GooseDateFormats(is24Hour = false, locale = Locale.US),
    ): TodayHeroOdometerDisplay {
        if (!focus.active) {
            return TodayHeroOdometerDisplay(
                numeralText = restingNumeralText,
                tierText = restingTierText,
                detailText = restingDetailText,
                isFocused = false,
                snappedMilestoneId = null,
            )
        }
        val windowStart = series?.windowStartEpochSec ?: return TodayHeroOdometerDisplay(
            numeralText = restingNumeralText,
            tierText = restingTierText,
            detailText = restingDetailText,
            isFocused = false,
            snappedMilestoneId = null,
        )
        val milestone = focus.snappedMilestone
        val evalEpoch = milestone?.epochSec ?: fractionToWindowEpochSec(focus.xFraction, windowStart)
        val timeText = dates.time(evalEpoch, zone)

        val (channel, totalCanonical) = sampleTotalChannelAt(series, focus.xFraction)
        if (channel != null && totalCanonical != null) {
            val amountStr = if (totalCanonical >= 10.0) {
                totalCanonical.roundToInt().toString()
            } else {
                String.format(java.util.Locale.US, "%.1f", totalCanonical)
            }
            val unitWord = channel.displayUnitLabel
            val compoundShort = channel.label.take(16).lowercase()
            val detail = listOfNotNull(milestone?.label, timeText).joinToString(" · ")
            return TodayHeroOdometerDisplay(
                numeralText = amountStr,
                tierText = "$unitWord $compoundShort est.",
                detailText = detail,
                isFocused = true,
                snappedMilestoneId = milestone?.id,
            )
        }

        val nearestHr = hrSamples
            .filter { it.value != null && it.value.isFinite() }
            .minByOrNull { abs(it.ts - evalEpoch) }
            ?.takeIf { abs(it.ts - evalEpoch) <= 2_400L }
        if (nearestHr?.value != null) {
            return TodayHeroOdometerDisplay(
                numeralText = "${nearestHr.value.roundToInt()}",
                tierText = "bpm HR",
                detailText = listOfNotNull(milestone?.label, timeText).joinToString(" · "),
                isFocused = true,
                snappedMilestoneId = milestone?.id,
            )
        }

        return TodayHeroOdometerDisplay(
            numeralText = timeText,
            tierText = milestone?.label ?: "Stream",
            detailText = restingDetailText,
            isFocused = true,
            snappedMilestoneId = milestone?.id,
        )
    }
}
