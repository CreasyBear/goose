package com.noop.ui.today

import com.noop.biohack.BiologicalDayWindow
import com.noop.biohack.pk.PkCaffeineOnBoard
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.ui.today.CAFFEINE_LOOKBACK_SEC
import com.noop.ui.today.TODAY_SLEEP_LATENCY_MIN_TAGGED_NIGHTS
import com.noop.ui.today.TodayHeroOdometerDisplay
import com.noop.ui.today.TodayTimeStreamProjection
import com.noop.ui.today.buildTodayMilestones
import com.noop.ui.today.buildTodaySleepArc
import com.noop.data.CoreNight

import com.noop.domain.TimedDatum

import com.noop.biohack.PrimaryMetric
import com.noop.biohack.TrialRecord
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.PkDoseInput
import com.noop.biohack.pk.PkEngine
import com.noop.biohack.pk.PkCurveResult
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.designsystem.GooseTokens
import com.noop.ui.designsystem.field.FIELD_SAMPLE_COUNT
import com.noop.ui.designsystem.field.FieldFocusState
import com.noop.ui.designsystem.field.PkFieldBuilder
import com.noop.ui.designsystem.field.PkFieldChannel
import com.noop.ui.designsystem.field.PkFieldMilestone
import com.noop.ui.designsystem.field.PkFieldSeries
import com.noop.ui.designsystem.field.PkFieldSleepArc
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt

internal object TodayTimeStreamEngine {

    fun resolveBedtimeCaffeineLine(
        bedtimeEpochSec: Long,
        mgEst: Double,
        zone: ZoneId,
        dates: GooseDateFormats = GooseDateFormats(locale = Locale.US),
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
     * Caffeine on board at [evalEpochSec], from the doses of the 72 hours before it. Never negative.
     *
     * The engine's own answer (`PkCaffeineOnBoard`). [caffeine] is the wearer's resolved spec and has no default: the
     * catalog's half-life would silently ignore the one they entered (Gate 1 N-1).
     *
     * It stays Kotlin, and `biohack.caffeineOnBoard` gets no caller here: this runs on the minute tick (Today's
     * projection) and on every step of the 36 h cutoff drag, and every `biohack.*` op opens the dose store behind
     * the journal's write lock. It answers the same 72 h window as the op and as Swift's `GoosePkSampling.caffeineMg`
     * (`PkCaffeineOnBoard.LOOKBACK_SEC`), so the number is the same one either way.
     */
    fun evaluateCaffeineAtEpochMg(
        doses: List<PkDoseInput>,
        mealEpochsSec: List<Long>,
        evalEpochSec: Long,
        caffeine: PkCompoundSpec,
    ): Double = PkCaffeineOnBoard.atEpochMg(doses, mealEpochsSec, evalEpochSec, caffeine)

    /**
     * The heart rate the dial can draw: the civil day's own trace, then whatever the 36 h window has after it. The day
     * trace stops at midnight and the dial runs to 04:00, so without the tail a 02:15 reading has nowhere to come from.
     */
    fun dialHeartRate(daySamples: List<TimedDatum>, circadian: Circadian36hWindow?): List<TimedDatum> {
        val lastSec = daySamples.maxOfOrNull { it.ts } ?: Long.MIN_VALUE
        return daySamples + circadian?.hrSamples.orEmpty().filter { it.ts > lastSec }.map { TimedDatum(it.ts, it.bpm) }
    }

    fun buildSleepArc(
        mainNight: CoreNight?,
        window: BiologicalDayWindow,
        tokens: GooseTokens,
    ): PkFieldSleepArc? = buildTodaySleepArc(mainNight, window, tokens)

    fun buildMeasuredHrNormalized(
        hrSamples: List<TimedDatum>,
        window: BiologicalDayWindow,
    ): List<Pair<Float, Float>> {
        val valid = hrSamples.filter { it.ts in window && it.value != null && it.value.isFinite() }
        if (valid.size < 2) return emptyList()
        val values = valid.mapNotNull { it.value }
        val minBpm = (values.minOrNull() ?: 40.0).coerceAtMost(45.0)
        val maxBpm = (values.maxOrNull() ?: 160.0).coerceAtLeast(minBpm + 30.0)
        val span = (maxBpm - minBpm).coerceAtLeast(1.0)
        // Downsample smoothly to <= 128 points for crisp path rendering.
        val step = (valid.size / 128).coerceAtLeast(1)
        return valid.filterIndexed { index, _ -> index % step == 0 || index == valid.lastIndex }.map { pt ->
            val xf = window.fractionOf(pt.ts)
            val yn = ((pt.value!! - minBpm) / span).toFloat().coerceIn(0f, 1f)
            xf to yn
        }
    }

    fun buildMilestones(
        window: BiologicalDayWindow,
        nowEpochSec: Long,
        bedtimeEpochSec: Long,
        mainNight: CoreNight?,
        nadirEpochSec: Long?,
        nadirBpm: Double?,
        tokens: GooseTokens,
    ): List<PkFieldMilestone> = buildTodayMilestones(
        window = window,
        nowEpochSec = nowEpochSec,
        bedtimeEpochSec = bedtimeEpochSec,
        mainNight = mainNight,
        nadirEpochSec = nadirEpochSec,
        nadirBpm = nadirBpm,
        tokens = tokens,
    )

    fun computeProjection(
        window: BiologicalDayWindow,
        zone: ZoneId,
        caffeine: PkCompoundSpec,
        nowEpochSec: Long,
        plannedBedtimeEpochSec: Long?,
        activeDoses: List<PkDoseInput>,
        historyDoses: List<PkDoseInput>,
        mealEpochsSec: List<Long>,
        measuredHr: List<Pair<Float, Float>>,
        mainNight: CoreNight?,
        nadirEpochSec: Long?,
        nadirBpm: Double?,
        tokens: GooseTokens,
    ): TodayTimeStreamProjection {
        val bedtimeEpochSec = window.resolveBedtime(plannedBedtimeEpochSec, zone)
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
            windowStartEpochSec = window.startEpochSec,
            windowEndEpochSec = window.endEpochSec,
            doses = activeDoses,
            mealEpochsSec = mealEpochsSec,
            historyDoses = combinedHistory,
            tokens = tokens,
            milestones = buildMilestones(
                window = window,
                nowEpochSec = nowEpochSec,
                bedtimeEpochSec = bedtimeEpochSec,
                mainNight = mainNight,
                nadirEpochSec = nadirEpochSec,
                nadirBpm = nadirBpm,
                tokens = tokens,
            ),
            measuredHr = measuredHr,
            sleepArc = buildSleepArc(mainNight, window, tokens),
        )
        val bedMg = evaluateCaffeineAtEpochMg(combinedHistory, mealEpochsSec, bedtimeEpochSec, caffeine)
        return TodayTimeStreamProjection(
            series = series,
            baselineBedtimeCaffeineMg = bedMg,
            projectedBedtimeCaffeineMg = bedMg,
            bedtimeEpochSec = bedtimeEpochSec,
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
        dates: GooseDateFormats = GooseDateFormats(locale = Locale.US),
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
        series ?: return TodayHeroOdometerDisplay(
            numeralText = restingNumeralText,
            tierText = restingTierText,
            detailText = restingDetailText,
            isFocused = false,
            snappedMilestoneId = null,
        )
        val milestone = focus.snappedMilestone
        val evalEpoch = milestone?.epochSec ?: (series.windowStartEpochSec +
            (focus.xFraction.coerceIn(0f, 1f).toDouble() * (series.windowEndEpochSec - series.windowStartEpochSec)).toLong())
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
