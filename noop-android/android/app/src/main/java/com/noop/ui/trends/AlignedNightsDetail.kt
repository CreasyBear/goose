package com.noop.ui.trends

import com.noop.biohack.pk.GooseSeriesStats
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.noop.core.CoreGooseSpacetime
import com.noop.core.CoreGooseV4
import com.noop.core.Float32Base64
import com.noop.core.runCatchingCancellable
import com.noop.data.CompositeFenceTokenDto
import com.noop.data.PhaseLockTriggerCode
import com.noop.ui.designsystem.Action
import com.noop.ui.designsystem.Core14Type
import com.noop.ui.designsystem.CoreText
import com.noop.ui.designsystem.Event
import com.noop.ui.designsystem.GooseNumeral
import com.noop.ui.designsystem.GooseOrb
import com.noop.ui.designsystem.GoosePill
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseSurface
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.OrbSpec
import com.noop.ui.designsystem.PhaseLockNight
import com.noop.ui.designsystem.PhaseLockResult
import com.noop.ui.designsystem.PhaseLockTrigger
import com.noop.ui.designsystem.PillSpec
import com.noop.ui.designsystem.Signal
import com.noop.ui.designsystem.Tier
import com.noop.ui.designsystem.Wash
import com.noop.ui.designsystem.instruments.AlignedNadirSpec
import com.noop.ui.designsystem.instruments.AlignedNightTraceSpec
import com.noop.ui.designsystem.instruments.AlignedNightsSpec
import com.noop.ui.designsystem.instruments.GooseAlignedNightsPlot
import com.noop.ui.glossary.GooseGlossary
import org.json.JSONArray
import java.time.Instant
import java.time.ZoneId
import kotlin.math.roundToInt

const val ALIGNED_DETAIL_TAG = "aligned_nights_detail"
const val ALIGNED_DETAIL_CLOSE_TAG = "aligned_nights_close"
const val ALIGNED_DETAIL_READOUT_TAG = "aligned_nights_readout"
const val ALIGNED_DETAIL_FACTS_TAG = "aligned_nights_facts"

/** One scored sleep-stage span inside a night (`"deep"`, `"rem"`, `"light"`, `"asleep"`, `"wake"`, `"unknown"`). */
data class AlignedStageSpan(val stage: String, val startSec: Long, val endSec: Long)

/** One scored night as the store returned it: when it ran, its stage spans, and its summary metrics. */
data class AlignedNightSpan(
    val startSec: Long,
    val endSec: Long,
    val restingHrBpm: Double? = null,
    val hrvMs: Double? = null,
    val sleepMinutes: Double? = null,
    val stages: List<AlignedStageSpan> = emptyList(),
    /** The core's lowest heart rate of this night while asleep. */
    val lowest: com.noop.core.CoreRead.LowestHeartRate? = null,
)

/** One logged meal: the kind the wearer gave it (`dinner`, `lunch`, …, or blank) and when it was eaten. */
data class AlignedMeal(val kind: String, val startSec: Long)

object AlignedNightsRules {
    /** A meal counts for a night when it was eaten in the ten hours before sleep onset. */
    const val DINNER_LOOKBACK_SEC: Long = 10L * 3_600L

    /** With no meal logged as dinner, the last evening meal from this local hour on stands as the evening meal. */
    const val EVENING_START_HOUR: Int = 16

    /** Caffeine counts for a night when it was taken in the eighteen hours before sleep onset. */
    const val CAFFEINE_LOOKBACK_SEC: Long = 18L * 3_600L

    /** Heart rate is drawn from 3 h before sleep onset to an hour past wake (at least 8 h past onset). */
    const val LEAD_SEC: Long = 3L * 3_600L

    /** Fewer heart-rate points than this around a night and it is left out. */
    const val MIN_SAMPLES: Int = 4

    private val DINNER_KINDS = setOf("dinner", "supper")
    private val NON_DINNER_KINDS = setOf("snack", "snacks", "drink", "drinks", "lunch", "breakfast", "brunch", "morning")
    const val HR_BUCKET_WIDTH_SEC = 900L

    /**
     * The evening meal a night aligns on, from logged meals only: the latest meal logged as dinner/supper before sleep
     * onset, else the latest non-excluded evening meal eaten from 16:00 local on (or after midnight on the same civil
     * night). Explicit `lunch`, `breakfast`, `brunch`, `snack` and `drink` entries are never classified as Dinner.
     */
    fun dinnerEpochSec(sleepOnsetSec: Long, meals: List<AlignedMeal>, zone: ZoneId): Long? {
        val window = meals.filter { it.startSec > 0L && it.startSec < sleepOnsetSec && sleepOnsetSec - it.startSec <= DINNER_LOOKBACK_SEC }
        window.filter { it.kind.trim().lowercase() in DINNER_KINDS }.maxOfOrNull { it.startSec }?.let { return it }
        return window
            .filter { it.kind.trim().lowercase() !in NON_DINNER_KINDS }
            .filter { Instant.ofEpochSecond(it.startSec).atZone(zone).hour >= EVENING_START_HOUR || isSameCivilNight(it.startSec, sleepOnsetSec, zone) }
            .maxOfOrNull { it.startSec }
    }

    /** A meal after midnight on the night itself (a late dinner before a 02:00 bedtime) is still that evening's. */
    private fun isSameCivilNight(mealSec: Long, onsetSec: Long, zone: ZoneId): Boolean {
        val meal = Instant.ofEpochSecond(mealSec).atZone(zone)
        val onset = Instant.ofEpochSecond(onsetSec).atZone(zone)
        return meal.toLocalDate() == onset.toLocalDate() && onset.hour < 6 && meal.hour < 6
    }

    /** The latest caffeine dose in the eighteen hours before sleep onset, or null when none was logged. */
    fun lastCaffeineEpochSec(sleepOnsetSec: Long, caffeineDoseSecs: List<Long>): Long? =
        caffeineDoseSecs.filter { it in (sleepOnsetSec - CAFFEINE_LOOKBACK_SEC)..sleepOnsetSec }.maxOrNull()
}

/**
 * Builds the nights Aligned Nights draws, from measured rows only. Each night gets the events it actually has:
 * `Clock` (the wake day's midnight) and `Sleep Onset` always; `HR Nadir` from the core's lowest heart rate asleep only;
 * `Last Caffeine` and `Dinner` only when a dose or a meal was logged. A night with too little heart rate, or none
 * inside the night, is left out. A night the core gives no lowest heart rate only lacks the nadir. Sorted oldest first.
 */
fun buildAlignedNights(
    nights: List<AlignedNightSpan>,
    hrSamples: List<Pair<Long, Double>>,
    caffeineDoseSecs: List<Long>,
    meals: List<AlignedMeal>,
    zone: ZoneId,
): List<PhaseLockNight> {
    val sortedHr = hrSamples.filter { it.second.isFinite() && it.second in 25.0..220.0 }.sortedBy { it.first }
    // Sorted once, so each night reads only its own evening: n log n over the window, not nights times meals.
    val sortedMeals = meals.filter { it.startSec > 0L }.sortedBy { it.startSec }
    val sortedCaffeine = caffeineDoseSecs.sorted()
    return nights.sortedBy { it.startSec }.mapNotNull { night ->
        val from = night.startSec - AlignedNightsRules.LEAD_SEC
        val to = maxOf(night.endSec + 3_600L, night.startSec + 8L * 3_600L)
        val lo = sortedHr.binarySearchBy(from) { it.first }.let { if (it < 0) -it - 1 else it }
        val samples = ArrayList<Pair<Long, Double>>()
        var i = lo
        while (i < sortedHr.size && sortedHr[i].first <= to) {
            samples.add(sortedHr[i])
            i++
        }
        if (samples.size < AlignedNightsRules.MIN_SAMPLES) return@mapNotNull null
        if (samples.none { it.first in night.startSec..night.endSec }) return@mapNotNull null
        val wakeDay = Instant.ofEpochSecond(night.endSec).atZone(zone).toLocalDate()
        val events = buildMap {
            put(PhaseLockTrigger.Chrono, wakeDay.atStartOfDay(zone).toEpochSecond())
            put(PhaseLockTrigger.SleepOnset, night.startSec)
            night.lowest?.let { put(PhaseLockTrigger.HrNadir, it.at) }
            val evening = sortedMeals.between(night.startSec - AlignedNightsRules.DINNER_LOOKBACK_SEC, night.startSec) { it.startSec }
            val doses = sortedCaffeine.between(night.startSec - AlignedNightsRules.CAFFEINE_LOOKBACK_SEC, night.startSec) { it }
            AlignedNightsRules.lastCaffeineEpochSec(night.startSec, doses)?.let { put(PhaseLockTrigger.LastCaffeine, it) }
            AlignedNightsRules.dinnerEpochSec(night.startSec, evening, zone)?.let { put(PhaseLockTrigger.Dinner, it) }
        }
        PhaseLockNight(
            dayIso = wakeDay.toString(),
            triggerEpochs = events,
            restingHrBpm = night.restingHrBpm,
            hrvMs = night.hrvMs,
            sleepMinutes = night.sleepMinutes,
            nadirEpochSec = night.lowest?.at,
            hrSamples = samples,
            nadirBpm = night.lowest?.bpm,
        )
    }
}

/** The entries of a list sorted by [key] whose key lies in `[from, to]`, found by binary search. */
private inline fun <T> List<T>.between(from: Long, to: Long, crossinline key: (T) -> Long): List<T> {
    val start = binarySearchBy(from) { key(it) }.let { if (it < 0) -it - 1 else it }.let { hit ->
        var i = hit
        while (i > 0 && key(this[i - 1]) >= from) i--
        i
    }
    var end = start
    while (end < size && key(this[end]) <= to) end++
    return subList(start, end)
}

/** True when [night] projects onto at least 4 aligned HR bins around [anchor] (matching `GoosePhaseLockEngine`). */
private fun hasAlignedCoverage(night: PhaseLockNight, anchor: Long): Boolean {
    val bins = PhaseLockResult.BIN_COUNT
    val minSec = PhaseLockResult.MIN_REL_HOURS * 3_600.0
    val maxSec = PhaseLockResult.MAX_REL_HOURS * 3_600.0
    val stepSec = (maxSec - minSec) / (bins - 1).toDouble()
    val filled = BooleanArray(bins)
    var distinct = 0
    for ((epochSec, bpm) in night.hrSamples) {
        if (!bpm.isFinite() || bpm !in 25.0..220.0) continue
        val rel = (epochSec - anchor).toDouble()
        if (rel < minSec - stepSec * 0.5 || rel > maxSec + stepSec * 0.5) continue
        val idx = ((rel - minSec) / stepSec).roundToInt().coerceIn(0, bins - 1)
        if (!filled[idx]) {
            filled[idx] = true
            distinct += 1
            if (distinct >= 4) return true
        }
    }
    return false
}

/** The core's lowest heart rate of [night] and when it came; null when the core gave none. */
private fun validatedAsleepNadir(night: PhaseLockNight): Pair<Long, Double>? {
    val nadirSec = night.nadirEpochSec ?: return null
    return night.nadirBpm?.let { nadirSec to it }
}

/**
 * The nights lined up on [trigger]; an empty result (never a made-up curve) when there are none.
 * Re-derives nadir timing, median, delta and latest BPM strictly from each night's validated asleep nadir so an
 * awake pre-sleep low (e.g. 40 bpm 1h before onset) never overrides the asleep nadir (e.g. 48 bpm) or fabricates a
 * reading on an awake-only night.
 */
fun alignNights(nights: List<PhaseLockNight>, trigger: PhaseLockTrigger): PhaseLockResult {
    if (nights.isEmpty()) {
        return PhaseLockResult(
            trigger = trigger,
            historicalCurves = emptyList(),
            latestCurve = FloatArray(PhaseLockResult.BIN_COUNT) { Float.NaN },
            latestNadirRelMin = null,
            medianNadirRelMin = null,
            nadirDeltaMin = null,
            latestNadirBpm = null,
            validNightCount = 0,
            totalNightCount = 0,
            isSummaryAnchor = false,
        )
    }
    val raw = projectPhaseLockNights(nights, trigger)
    val historicalNadirs = ArrayList<Int>()
    var latestNadirRelMin: Int? = null
    var latestNadirBpm: Double? = null
    nights.forEachIndexed { i, night ->
        val anchor = night.triggerEpochs[trigger] ?: return@forEachIndexed
        if (!hasAlignedCoverage(night, anchor)) return@forEachIndexed
        val nadir = validatedAsleepNadir(night) ?: return@forEachIndexed
        val relMin = ((nadir.first - anchor).toDouble() / 60.0).roundToInt()
        if (i == nights.lastIndex) {
            latestNadirRelMin = relMin
            latestNadirBpm = nadir.second
        } else {
            historicalNadirs.add(relMin)
        }
    }
    historicalNadirs.sort()
    val medianNadir = GooseSeriesStats.lowerMedianOfInts(historicalNadirs)
    val deltaMin = if (latestNadirRelMin != null && medianNadir != null) latestNadirRelMin!! - medianNadir else null
    return raw.copy(
        latestNadirRelMin = latestNadirRelMin,
        medianNadirRelMin = medianNadir,
        nadirDeltaMin = deltaMin,
        latestNadirBpm = latestNadirBpm,
    )
}

private fun projectPhaseLockNights(nights: List<PhaseLockNight>, trigger: PhaseLockTrigger): PhaseLockResult {
    val startMin = PhaseLockResult.MIN_REL_HOURS * 60.0
    val stepMin = (PhaseLockResult.MAX_REL_HOURS - PhaseLockResult.MIN_REL_HOURS) * 60.0 / (PhaseLockResult.BIN_COUNT - 1)
    fun curveFor(night: PhaseLockNight, anchor: Long): FloatArray? {
        val sums = DoubleArray(PhaseLockResult.BIN_COUNT)
        val counts = IntArray(PhaseLockResult.BIN_COUNT)
        for ((epochSec, bpm) in night.hrSamples) {
            if (!bpm.isFinite() || bpm <= 0.0) continue
            val relMin = (epochSec - anchor) / 60.0
            val bin = kotlin.math.round((relMin - startMin) / stepMin).toInt()
            if (bin in 0 until PhaseLockResult.BIN_COUNT) {
                sums[bin] += bpm
                counts[bin] += 1
            }
        }
        val validBins = counts.count { it > 0 }
        if (validBins < 4) return null
        return FloatArray(PhaseLockResult.BIN_COUNT) { b ->
            if (counts[b] > 0) (sums[b] / counts[b]).toFloat() else Float.NaN
        }
    }
    val historical = ArrayList<FloatArray>()
    var latest = FloatArray(PhaseLockResult.BIN_COUNT) { Float.NaN }
    var validCount = 0
    nights.forEachIndexed { i, night ->
        val anchor = night.triggerEpochs[trigger] ?: return@forEachIndexed
        val curve = curveFor(night, anchor) ?: return@forEachIndexed
        validCount += 1
        if (i == nights.lastIndex) latest = curve else historical.add(curve)
    }
    return PhaseLockResult(
        trigger = trigger,
        historicalCurves = historical,
        latestCurve = latest,
        latestNadirRelMin = null,
        medianNadirRelMin = null,
        nadirDeltaMin = null,
        latestNadirBpm = null,
        validNightCount = validCount,
        totalNightCount = nights.size,
        isSummaryAnchor = false,
    )
}

/** The detail's focal readout and its facts, worked out once from the aligned result. */
data class AlignedNightsReadout(
    /** When the latest night's lowest heart rate fell, relative to the event: "3h 42m after". Null without one. */
    val focal: String?,
    val focalCaption: String,
    val facts: List<Pair<String, String>>,
)

fun alignedNightsReadout(nights: List<PhaseLockNight>, trigger: PhaseLockTrigger, result: PhaseLockResult): AlignedNightsReadout {
    val withEvent = nights.count { it.triggerEpochs[trigger] != null }
    val lowestRel = result.latestNadirRelMin
    val usualRel = result.medianNadirRelMin
    val shift = result.nadirDeltaMin
    val lowestBpm = result.latestNadirBpm?.takeIf { it.isFinite() }?.roundToInt()
    val lowestLabel = GooseGlossary.HR_NADIR
    val latest = nights.lastOrNull()
    val caption = when {
        nights.isEmpty() -> "No overnight heart rate yet"
        withEvent == 0 -> "No ${trigger.label} logged in these ${nights.size} nights"
        latest?.triggerEpochs?.get(trigger) == null -> "The latest night has no ${trigger.label}"
        lowestRel == null -> "No asleep $lowestLabel on the latest night"
        trigger == PhaseLockTrigger.HrNadir -> "$lowestLabel is the event · latest night"
        else -> "$lowestLabel vs ${trigger.label} · latest night"
    }
    val facts = buildList {
        add("Nights aligned" to "${result.validNightCount} of ${nights.size}")
        if (withEvent < nights.size) {
            add("Without ${trigger.label}" to "${nights.size - withEvent} left out")
        }
        if (lowestBpm != null) add(lowestLabel to "$lowestBpm bpm")
        if (usualRel != null && trigger != PhaseLockTrigger.HrNadir) add("Usual timing" to alignedRelativeTimeText(usualRel))
        if (shift != null && trigger != PhaseLockTrigger.HrNadir) add("Latest night" to alignedShiftText(shift))
    }
    val focal = when {
        lowestRel == null -> null
        trigger == PhaseLockTrigger.HrNadir -> lowestBpm?.let { "$it bpm" }
        else -> alignedRelativeTimeText(lowestRel)
    }
    return AlignedNightsReadout(focal = focal, focalCaption = caption, facts = facts)
}

private fun PhaseLockTrigger.toTriggerCode(): PhaseLockTriggerCode = when (this) {
    PhaseLockTrigger.Chrono -> PhaseLockTriggerCode.CHRONO
    PhaseLockTrigger.SleepOnset -> PhaseLockTriggerCode.SLEEP_ONSET
    PhaseLockTrigger.Dinner -> PhaseLockTriggerCode.DINNER
    PhaseLockTrigger.LastCaffeine -> PhaseLockTriggerCode.LAST_CAF
    PhaseLockTrigger.HrNadir -> PhaseLockTriggerCode.HR_NADIR
}

private fun PhaseLockTrigger.toTriggerWire(): CoreGooseSpacetime.PhaseLockTriggerWire = when (this) {
    PhaseLockTrigger.Chrono -> CoreGooseSpacetime.PhaseLockTriggerWire.CHRONO
    PhaseLockTrigger.SleepOnset -> CoreGooseSpacetime.PhaseLockTriggerWire.SLEEP_ONSET
    PhaseLockTrigger.Dinner -> CoreGooseSpacetime.PhaseLockTriggerWire.DINNER
    PhaseLockTrigger.LastCaffeine -> CoreGooseSpacetime.PhaseLockTriggerWire.LAST_CAFFEINE
    PhaseLockTrigger.HrNadir -> CoreGooseSpacetime.PhaseLockTriggerWire.HR_NADIR
}

private fun encodePhaseLockNightsJson(nights: List<PhaseLockNight>): JSONArray {
    val args = nights.map { n ->
        val validSamples = n.hrSamples.filter { it.second.isFinite() }
        CoreGooseSpacetime.PhaseLockNightArg(
            dayIso = n.dayIso,
            triggerEpochs = n.triggerEpochs.mapKeys { (k, _) -> k.toTriggerWire() },
            restingHrBpm = n.restingHrBpm,
            hrvMs = n.hrvMs,
            sleepMinutes = n.sleepMinutes,
            nadirEpochSec = n.nadirEpochSec,
            hrEpochs = validSamples.map { it.first },
            hrBpms = validSamples.map { it.second },
        )
    }
    return CoreGooseSpacetime.encode(CoreGooseSpacetime.PhaseLockArgs(nights = args)).optJSONArray("nights")
        ?: JSONArray()
}

private fun curveToTrace(id: String, curve: FloatArray): AlignedNightTraceSpec {
    val span = (PhaseLockResult.MAX_REL_HOURS - PhaseLockResult.MIN_REL_HOURS).toFloat()
    val denom = (curve.size - 1).coerceAtLeast(1).toFloat()
    val pts = curve.mapIndexed { idx, v ->
        val hr = PhaseLockResult.MIN_REL_HOURS.toFloat() + (idx / denom) * span
        hr to v.takeIf { it.isFinite() }
    }
    return AlignedNightTraceSpec(id = id, points = pts)
}

/**
 * Layer B · Aligned Nights: Core-21 [GooseAlignedNightsPlot] (windowed luminous periwinkle spaghetti fan + crisp
 * `#ECEFF3` latest night + glowing `#FFDA69` HR nadir ring & pill), lazily paging historical night curves via
 * [CoreGooseV4.phaseLockNightCurvesAllPages] with exact 2-tuple or 4-tuple fence tokens.
 */
@Composable
fun AlignedNightsDetail(
    nights: List<PhaseLockNight>,
    trigger: PhaseLockTrigger,
    onSelectTrigger: (PhaseLockTrigger) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    windowLabel: String? = null,
    /** The aligned picture for [trigger]; the Trends loader supplies it already worked out off the main thread. */
    view: AlignedNightsView = remember(nights, trigger) { alignedNightsView(nights, trigger) },
    storeGeneration: Long = 0L,
    coreStoreRevision: Long = 0L,
    journalRevision: Long = 0L,
    foodRevision: Long = 0L,
) {
    val tokens = GooseTheme.tokens
    val result = view.result
    val availability = view.availability
    val readout = view.readout
    var pagedHistory by remember(trigger, nights, storeGeneration, coreStoreRevision, journalRevision, foodRevision) {
        mutableStateOf<List<AlignedNightTraceSpec>?>(null)
    }
    LaunchedEffect(trigger, nights, storeGeneration, coreStoreRevision, journalRevision, foodRevision) {
        if (nights.isEmpty()) {
            pagedHistory = emptyList()
            return@LaunchedEffect
        }
        val code = trigger.toTriggerCode()
        val encoded = encodePhaseLockNightsJson(nights)
        val loaded = runCatchingCancellable {
            CoreGooseV4.phaseLockNightCurvesAllPages(
                trigger = code,
                nightsJson = encoded,
                fenceProvider = {
                    CompositeFenceTokenDto(
                        storeGeneration = storeGeneration,
                        coreStoreRevision = coreStoreRevision,
                        journalRevision = journalRevision,
                        foodRevision = foodRevision,
                    )
                },
            ).mapNotNull { pageNight ->
                val decoded = runCatchingCancellable { Float32Base64.decode(pageNight.curveBpm) }.getOrNull()
                    ?: return@mapNotNull null
                curveToTrace("paged_${pageNight.dayIso}", decoded)
            }
        }.getOrNull()
        if (!loaded.isNullOrEmpty()) pagedHistory = loaded
    }

    val plotSpec = remember(trigger, result, pagedHistory) {
        val historical = (pagedHistory ?: result.historicalCurves.mapIndexed { idx, c -> curveToTrace("hist_$idx", c) })

        val latest = if (result.latestCurve.any { it.isFinite() }) curveToTrace("latest", result.latestCurve) else null
        val nadir = result.latestNadirRelMin?.let { relMin ->
            result.latestNadirBpm?.takeIf { it.isFinite() }?.let { bpm ->
                val shortOffset = alignedRelativeTimeText(relMin).removeSuffix(" after").removeSuffix(" before")
                AlignedNadirSpec(
                    hourOffset = relMin / 60f,
                    bpm = bpm.toFloat(),
                    label = "${bpm.roundToInt()} bpm · $shortOffset",
                )
            }
        }
        AlignedNightsSpec(
            id = "aligned_${trigger.name}_${result.validNightCount}",
            spoken = "${readout.focalCaption}: ${readout.focal ?: "No aligned nights"}",
            historicalNights = historical,
            latestNight = latest,
            nadir = nadir,
            minHour = PhaseLockResult.MIN_REL_HOURS.toFloat(),
            maxHour = PhaseLockResult.MAX_REL_HOURS.toFloat(),
            minBpm = 40f,
            maxBpm = 85f,
            yTicks = listOf(40, 55, 70, 85),
        )
    }
    val orderedTriggers = remember {
        listOf(
            PhaseLockTrigger.Chrono,
            PhaseLockTrigger.SleepOnset,
            PhaseLockTrigger.Dinner,
            PhaseLockTrigger.LastCaffeine,
            PhaseLockTrigger.HrNadir,
        )
    }
    val triggerLabelFor: (PhaseLockTrigger) -> String = { t ->
        when (t) {
            PhaseLockTrigger.Chrono -> GooseGlossary.CLOCK
            PhaseLockTrigger.SleepOnset -> GooseGlossary.SLEEP_ONSET
            PhaseLockTrigger.Dinner -> GooseGlossary.DINNER
            PhaseLockTrigger.LastCaffeine -> "Last caffeine"
            PhaseLockTrigger.HrNadir -> GooseGlossary.HR_NADIR
        }
    }
    val triggerActions = remember(availability, trigger) {
        orderedTriggers.map { t ->
            val count = availability[t] ?: 0
            Action(
                id = t.name,
                label = triggerLabelFor(t),
                enabled = count > 0 || t == trigger,
                selected = t == trigger,
            )
        }
    }
    val resolvedWindowSubtitle = remember(windowLabel, result.totalNightCount) {
        val base = windowLabel?.takeIf { it.isNotBlank() } ?: "Last ${result.totalNightCount.coerceAtLeast(21)} nights"
        val hrNadirLabel = GooseGlossary.HR_NADIR
        "$base · " + hrNadirLabel
    }
    val focalRaw = readout.focal
    val focalValue = focalRaw?.removeSuffix(" after")?.removeSuffix(" before")
    val focalSuffix = when {
        focalRaw == null -> null
        focalRaw.endsWith(" after") -> "after"
        focalRaw.endsWith(" before") -> "before"
        else -> null
    }
    val nadirBpmInt = result.latestNadirBpm?.takeIf { it.isFinite() }?.roundToInt()
    val shiftSummary = result.nadirDeltaMin?.let(::alignedShiftText)
    val shiftShort = shiftSummary?.replace(" than usual", "")
    val summaryRows = remember(readout.facts) {
        readout.facts
    }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(tokens.surfaceVoid)
            .padding(horizontal = GooseSpacing.PageEdge)
            .testTag(ALIGNED_DETAIL_TAG),
    ) {
        // Modal header: Aligned Nights / Last 21 nights · HR Nadir + circular × close orb (NO duplicate Done pill)
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = GooseSpacing.S12, bottom = GooseSpacing.S8),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                CoreText("Aligned Nights", role = GooseType.CardTitle, color = tokens.contentPrimary, weight = FontWeight.Bold)
                CoreText(resolvedWindowSubtitle, role = GooseType.AxisTabular, color = tokens.contentSecondary)
            }
            GooseOrb(
                model = OrbSpec(OrbSpec.Kind.Navigation, "×", Action("aligned_close", "Close")),
                modifier = Modifier.testTag(ALIGNED_DETAIL_CLOSE_TAG),
            ) { onClose() }
        }
        Column(
            modifier = Modifier
                .weight(1f, fill = false)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
        ) {
            // Hero dot-matrix readout ABOVE the chart card
            Column(
                modifier = Modifier.fillMaxWidth().testTag(ALIGNED_DETAIL_READOUT_TAG),
                verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
            ) {
                if (focalValue != null) {
                    Row(
                        verticalAlignment = Alignment.Bottom,
                        horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                    ) {
                        GooseNumeral(
                            value = focalValue,
                            unit = null,
                            type = Core14Type.Focal(38),
                            spoken = "${readout.focalCaption}: $focalRaw",
                        )
                        focalSuffix?.let { suffix ->
                            CoreText(
                                suffix,
                                role = GooseType.LabelMedium,
                                color = tokens.contentSecondary,
                                modifier = Modifier.padding(bottom = GooseSpacing.S4),
                            )
                        }
                    }
                } else {
                    CoreText("No aligned nights yet", role = GooseType.LabelMedium, color = tokens.contentSecondary)
                }
                CoreText(readout.focalCaption, role = GooseType.AxisTabular, color = tokens.contentSecondary)
            }

            // Lavender/indigo Slava washed chart card
            GooseSurface(
                tier = Tier.Slab,
                wash = Wash.Hero(Signal.Melatonin),
                cornerMark = false,
                rimAccent = Signal.Melatonin,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    Modifier.fillMaxWidth().padding(GooseSpacing.S12),
                    verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                ) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CoreText(triggerLabelFor(trigger), role = GooseType.TabularSmall, color = tokens.contentPrimary, weight = FontWeight.SemiBold)
                        Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S4), verticalAlignment = Alignment.CenterVertically) {
                            CoreText("${result.validNightCount}/${nights.size} nights", role = GooseType.AxisTabular, color = tokens.contentSecondary)
                            if (shiftShort != null && trigger != PhaseLockTrigger.HrNadir) {
                                CoreText("· $shiftShort", role = GooseType.AxisTabular, color = tokens.sigMint, weight = FontWeight.SemiBold)
                            }
                        }
                    }
                    GooseAlignedNightsPlot(
                        spec = plotSpec,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8), verticalAlignment = Alignment.CenterVertically) {
                            com.noop.ui.designsystem.GooseDot(tokens.sigYellow, size = GooseSpacing.S8)
                            CoreText(
                                GooseGlossary.HR_NADIR + " " + (nadirBpmInt?.let { "$it bpm" } ?: "—"),
                                role = GooseType.AxisTabular,
                                color = tokens.contentSecondary,
                            )
                        }
                        CoreText(
                            "${focalRaw ?: "—"} · Raw 40–85 bpm",
                            role = GooseType.AxisTabular,
                            color = tokens.coreInkTertiary,
                        )
                    }
                }
            }

            // Standalone 5-option anchor bar BELOW the chart card (zero clipping of "HR Nadir" on 412dp)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                triggerActions.forEach { act ->
                    val isSelected = act.selected == true
                    val bg = if (isSelected) tokens.coreGlass else tokens.surfaceSlab
                    val fg = if (isSelected) tokens.contentPrimary else if (act.enabled) tokens.contentSecondary else tokens.coreInkTertiary
                    com.noop.ui.designsystem.GooseBadgeTag(
                        text = act.label,
                        textColor = fg,
                        fillColor = bg,
                        rimColor = if (isSelected) tokens.sigMelatonin.copy(alpha = 0.55f) else tokens.borderHairline,
                        modifier = Modifier.clickable(enabled = act.enabled) {
                            PhaseLockTrigger.entries.firstOrNull { it.name == act.id }?.let(onSelectTrigger)
                        },
                    )
                }
            }

            // 5-row summary card including clinical honesty row
            GooseSurface(
                tier = Tier.Slab,
                wash = Wash.None,
                cornerMark = false,
                modifier = Modifier.fillMaxWidth().testTag(ALIGNED_DETAIL_FACTS_TAG),
            ) {
                Column(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.S12, vertical = GooseSpacing.S4)) {
                    summaryRows.forEachIndexed { idx, (key, value) ->
                        val valueColor = when {
                            key == GooseGlossary.HR_NADIR -> tokens.sigYellow
                            key == "Latest night" && value.contains("earlier", ignoreCase = true) -> tokens.sigMint
                            else -> tokens.contentPrimary
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(vertical = GooseSpacing.S8),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CoreText(
                                key,
                                role = GooseType.TabularSmall,
                                color = tokens.contentPrimary,
                            )
                            CoreText(
                                value,
                                role = GooseType.TabularSmall,
                                color = valueColor,
                                weight = if (key == GooseGlossary.HR_NADIR || key == "Latest night") FontWeight.SemiBold else FontWeight.Medium,
                            )
                        }
                        if (idx < summaryRows.lastIndex) {
                            Box(Modifier.fillMaxWidth().height(GooseSpacing.SurfaceHairlineWidth).background(tokens.borderGraticuleFaint))
                        }
                    }
                }
            }

            // Bottom mono footnote
            CoreText(
                text = "15 min / bin · Anchor t′ = 0h ${triggerLabelFor(trigger)}",
                role = GooseType.Coordinate,
                color = tokens.coreInkTertiary,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(top = GooseSpacing.S4, bottom = GooseSpacing.S16),
            )
            Spacer(Modifier.height(GooseSpacing.S8))
        }
    }
}
