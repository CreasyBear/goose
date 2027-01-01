package com.noop.ui.today

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import com.noop.analytics.spacetime.MicroSleepStage
import com.noop.biohack.levelUnitLabel
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkDoseInput
import com.noop.data.CoreDay
import com.noop.data.DailyMetric
import com.noop.domain.GooseLogic
import com.noop.ui.biohack.formatConsumerCompoundName
import com.noop.ui.designsystem.*
import com.noop.ui.designsystem.GooseCompoundColors
import com.noop.ui.designsystem.GooseTokens
import com.noop.ui.designsystem.SPACETIME_VITAL_MISSING
import com.noop.ui.designsystem.SpacetimeEventKind
import com.noop.ui.designsystem.SpacetimePkTrajectory
import com.noop.ui.designsystem.SpacetimeSeamEvent
import com.noop.ui.designsystem.SpacetimeSeamModel
import com.noop.ui.designsystem.SpacetimeSleepSegment
import com.noop.ui.designsystem.Timeline36hEvidence
import com.noop.ui.designsystem.field.PkFieldBuilder
import com.noop.ui.designsystem.formatSpacetimeClockHm
import com.noop.ui.designsystem.components.GooseChartAxis
import com.noop.ui.designsystem.components.fraction
import com.noop.ui.designsystem.components.ticks
import com.noop.ui.glossary.GooseGlossary
import com.noop.ui.glossary.GooseSourceLabel
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * The one place a measured stage becomes a drawn stage. A night with no stage breakdown, or a stage the strap did
 * not name, stays [MicroSleepStage.Unknown]: it is never drawn as Light.
 */
internal fun circadianStageToDrawn(stage: CircadianSleepStage): MicroSleepStage = when (stage) {
    CircadianSleepStage.DEEP -> MicroSleepStage.Deep
    CircadianSleepStage.REM -> MicroSleepStage.Rem
    CircadianSleepStage.LIGHT -> MicroSleepStage.Light
    CircadianSleepStage.AWAKE -> MicroSleepStage.Awake
    CircadianSleepStage.UNKNOWN -> MicroSleepStage.Unknown
}

/** Compound curves are sampled every 15 minutes across the 129,600 s window: 145 samples, both ends included. */
internal const val TIMELINE_PK_STEP_SEC: Long = 900L

internal fun timelinePkSampleEpochs(window: Circadian36hWindow): LongArray {
    val count = (window.spanSeconds / TIMELINE_PK_STEP_SEC).toInt() + 1
    return LongArray(count) { window.startEpochSec + it * TIMELINE_PK_STEP_SEC }
}

/** Heart rate is drawn with at most this many points; the stride that gets there also widens the gap rule. */
internal const val TIMELINE_HR_MAX_POINTS: Int = 480

internal fun timelineHrStride(sampleCount: Int): Int = maxOf(1, ceil(sampleCount / TIMELINE_HR_MAX_POINTS.toDouble()).toInt())

/**
 * The spacing, as a fraction of the window, past which two heart-rate samples are a gap in the record: two and a
 * half drawn steps, and never less than ten minutes.
 */
internal fun timelineHrGapFraction(window: Circadian36hWindow, stride: Int): Float {
    val drawnStepSec = window.hrGrainSec.coerceAtLeast(1L) * stride.coerceAtLeast(1)
    val gapSec = maxOf((drawnStepSec * 2.5).toLong(), 600L)
    return (gapSec.toDouble() / window.spanSeconds.coerceAtLeast(1L).toDouble()).toFloat()
}

/**
 * Each dosed compound's level across the window, from the catalogue's own kinetics for that compound: the same
 * evaluation the day field uses, sampled on the 36 h axis. Doses from before the window still count, and nothing is
 * extrapolated: past the last sample the engine has, there is no curve.
 */
internal fun buildTimeline36hPkTrajectories(
    window: Circadian36hWindow,
    doses: List<PkDoseInput>,
    mealEpochsSec: List<Long>,
    tokens: GooseTokens,
    maxCompounds: Int = 3,
): List<SpacetimePkTrajectory> {
    val epochs = timelinePkSampleEpochs(window)
    val byCompound = PkFieldBuilder.groupDosesByCanonicalId(doses.distinctBy { it.id })
    val caffeineId = ClinicalCatalog.CAFFEINE.id
    val drawn = byCompound.mapNotNull { (compoundId, compoundDoses) ->
        val spec = ClinicalCatalog.findByIdOrAlias(compoundId) ?: return@mapNotNull null
        if (!PkFieldBuilder.isKineticModelSupported(spec.model)) return@mapNotNull null
        val raw = PkFieldBuilder.evaluateOnEpochs(spec, compoundDoses, epochs, mealEpochsSec)
        val peak = raw.maxOrNull() ?: 0.0
        if (!peak.isFinite() || peak <= 0.0) return@mapNotNull null
        Triple(spec, raw, peak)
    }.sortedWith(compareByDescending<Triple<PkCompoundSpec, DoubleArray, Double>> { it.first.id == caffeineId }.thenByDescending { PkFieldBuilder.channelWeight(it.first) })
    return drawn.take(maxCompounds).mapIndexed { index, (spec, raw, peak) ->
        SpacetimePkTrajectory(
            id = spec.id,
            shortName = formatConsumerCompoundName(spec.id, spec.name),
            peakLabel = null,
            color = GooseCompoundColors.forCompound(spec.id, tokens),
            normalizedSamples = FloatArray(raw.size) { i -> (raw[i] / peak).toFloat().coerceIn(0f, 1f) },
            rawAmounts = raw,
            unit = spec.levelUnitLabel(),
            isPrimary = index == 0,
        )
    }
}

/** Tonight's planned bedtime inside the forecast half of the window, at least half an hour from either end of it. */
internal fun resolveTimelineBedtimeEpochSec(window: Circadian36hWindow, plannedBedtimeEpochSec: Long?, zone: ZoneId): Long {
    val anchor = window.anchorEpochSec
    var bed = plannedBedtimeEpochSec
        ?: Instant.ofEpochSecond(anchor).atZone(zone).toLocalDate().atTime(23, 0).atZone(zone).toEpochSecond()
    while (bed <= anchor) bed += 86_400L
    while (bed - 86_400L > anchor) bed -= 86_400L
    return bed.coerceIn(anchor + 1_800L, window.endEpochSec - 1_800L)
}

internal fun timelineClockTicks(startSec: Long, endSec: Long, zone: ZoneId): List<Pair<Float, String>> {
    val clock = GooseChartAxis.Clock(startSec, endSec, zone)
    return clock.ticks().mapNotNull { tick ->
        clock.fraction(tick.at)?.toFloat()?.let { it to tick.label }
    }
}

/**
 * The 36h Timeline's model, straight from the day's [Circadian36hWindow]: 129,600 s, measured sleep with unknown
 * stages kept unknown, measured heart rate, the lowest heart rate of actual sleep (never of the whole day), and each
 * compound's own curve.
 */
internal fun buildTimeline36hModel(
    window: Circadian36hWindow,
    doses: List<PkDoseInput>,
    mealEpochsSec: List<Long>,
    plannedBedtimeEpochSec: Long?,
    zone: ZoneId,
    tokens: GooseTokens,
): SpacetimeSeamModel {
    val span = window.spanSeconds.coerceAtLeast(1L)
    fun fraction(epochSec: Long): Float =
        ((epochSec - window.startEpochSec).toDouble() / span.toDouble()).toFloat().coerceIn(0f, 1f)

    val stride = timelineHrStride(window.hrSamples.size)
    val hr = window.hrSamples
        .filterIndexed { index, _ -> index % stride == 0 || index == window.hrSamples.lastIndex }
        .map { fraction(it.ts) to it.bpm.toFloat() }

    val wakeEpochSec = window.nights.maxOfOrNull { it.endTs }?.takeIf { it <= window.measuredCutoffEpochSec && it >= window.startEpochSec }
    val sleepLowEpochSec = window.sleepMinHrEpochSec
    val sleepLowBpm = window.sleepMinHrBpm

    return SpacetimeSeamModel(
        windowStartEpochSec = window.startEpochSec,
        windowDurationSec = window.spanSeconds,
        zone = zone,
        axisTicks = timelineClockTicks(window.startEpochSec, window.endEpochSec, zone),
        nowFraction = fraction(window.measuredCutoffEpochSec),
        nowClockLabel = formatSpacetimeClockHm(window.measuredCutoffEpochSec, zone),
        defaultBedtimeFraction = fraction(resolveTimelineBedtimeEpochSec(window, plannedBedtimeEpochSec, zone)),
        sleepSegments = window.sleepSegments.map {
            SpacetimeSleepSegment(fraction(it.startEpochSec), fraction(it.endEpochSec), circadianStageToDrawn(it.stage))
        },
        wakeClockLabel = wakeEpochSec?.let { formatSpacetimeClockHm(it, zone) },
        wakeFraction = wakeEpochSec?.let(::fraction),
        hrSamples = hr,
        heartBuckets = TimelineHeartBuckets(
            window.hrSamples.map { it.ts to it.bpm }, window.hrGrainSec,
            window.measuredCutoffEpochSec, window.isHistorical,
        ),
        nadirFraction = if (sleepLowBpm != null && sleepLowEpochSec != null) fraction(sleepLowEpochSec) else null,
        nadirBpm = sleepLowBpm?.takeIf { sleepLowEpochSec != null }?.roundToInt(),
        nadirClockLabel = sleepLowEpochSec?.takeIf { sleepLowBpm != null }?.let { formatSpacetimeClockHm(it, zone) },
        pkTrajectories = buildTimeline36hPkTrajectories(window, doses, mealEpochsSec, tokens),
        events = window.events.map { event ->
            SpacetimeSeamEvent(
                id = event.id,
                timeLabel = formatSpacetimeClockHm(event.epochSec, zone),
                title = event.label,
                detail = "",
                xFraction = fraction(event.epochSec),
                color = when (event.kind) {
                    CircadianEvent.Kind.MEAL -> tokens.signalFoodWarm
                    CircadianEvent.Kind.DOSE -> GooseCompoundColors.forCompound(event.label, tokens)
                    CircadianEvent.Kind.WORKOUT -> tokens.signalStrain
                },
                kind = when (event.kind) {
                    CircadianEvent.Kind.MEAL -> SpacetimeEventKind.Meal
                    CircadianEvent.Kind.DOSE -> SpacetimeEventKind.Dose
                    CircadianEvent.Kind.WORKOUT -> SpacetimeEventKind.Workout
                },
            )
        },
    )
}

/** The measured inputs behind the timeline: the day's value, where it came from, and how many of seven days have it. */
internal fun buildTimeline36hEvidence(
    day: CoreDay?,
    recentDays: List<DailyMetric>,
    selectedDate: LocalDate,
): List<Timeline36hEvidence> {
    val week = (0L..6L).map { selectedDate.minusDays(it).toString() }.toSet()
    val rows = recentDays.filter { it.day in week }
    fun coverage(has: (DailyMetric) -> Boolean) = "${rows.count(has)}/7"
    val source = GooseSourceLabel.footerLabel(GooseSourceLabel.fromDaySource(day?.heroSource?.firstOrNull())) ?: "Strap"
    return listOf(
        Timeline36hEvidence(
            GooseGlossary.SLEEP, source,
            day?.sleepMinutes?.let { GooseLogic.formatDurationMinutes(it) } ?: SPACETIME_VITAL_MISSING,
            coverage { it.totalSleepMin != null },
        ),
        Timeline36hEvidence("Resting HR", source, GooseLogic.formatBpm(day?.restingHr), coverage { it.restingHr != null }),
        Timeline36hEvidence(GooseGlossary.HRV_SHORT, source, GooseLogic.formatHrvMs(day?.hrv), coverage { it.avgHrv != null }),
    )
}
