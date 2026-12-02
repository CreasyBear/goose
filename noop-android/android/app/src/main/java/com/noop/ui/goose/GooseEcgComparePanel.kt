package com.noop.ui.goose

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.noop.core.CoreEcg
import com.noop.core.CoreReaderState
import com.noop.core.runCatchingCancellable
import com.noop.data.DailyMetric
import com.noop.data.JournalEntry
import com.noop.data.WhoopRepository
import com.noop.data.WorkoutRow
import com.noop.data.mg.ClaspEcgArchive
import com.noop.ecg.CoreEcgAnalysisParser
import com.noop.mg.ecg.EcgPoincareAnalysis
import com.noop.mg.ecg.EcgStripComparison
import com.noop.mgcore.EcgBuffer
import com.noop.mgcore.EcgHonestyContract
import com.noop.mgcore.EcgSignalAnalysis
import com.noop.prefs.NoopPrefs
import com.noop.ui.AppViewModel
import com.noop.ui.readMergedJournal
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

internal const val KEY_ECG_BASELINE_READING_ID: String = "noop.ecgBaselineReadingId"

internal fun readPinnedEcgBaselineId(context: Context): String? =
    NoopPrefs.of(context).getString(KEY_ECG_BASELINE_READING_ID, null)?.takeIf { it.isNotBlank() }

internal fun writePinnedEcgBaselineId(context: Context, readingId: String?) {
    val edit = NoopPrefs.of(context).edit()
    if (readingId.isNullOrBlank()) edit.remove(KEY_ECG_BASELINE_READING_ID)
    else edit.putString(KEY_ECG_BASELINE_READING_ID, readingId)
    edit.apply()
}

private val COMPARE_SHORT_TIME_FMT: DateTimeFormatter =
    DateTimeFormatter.ofPattern("MMM d · HH:mm", Locale.US)

/**
 * Passively derives physiological context chips for a saved ECG strip without touching SQLite schemas:
 * joins same-day `skinTempDevC`, any workout ending within the preceding 2 hours, active Rest Mode,
 * and same-day journal tags (`caffeine`, `alcohol`, `sick`).
 */
internal fun deriveEcgStripContextChips(
    reading: CoreEcg.Reading,
    daysByKey: Map<String, DailyMetric>,
    workouts: List<WorkoutRow> = emptyList(),
    journalByDay: Map<String, List<JournalEntry>> = emptyMap(),
    pinnedBaselineId: String? = null,
    zoneId: ZoneId = ZoneId.systemDefault(),
): List<String> {
    val chips = ArrayList<String>(4)
    if (pinnedBaselineId != null && reading.id == pinnedBaselineId) {
        chips.add("Baseline")
    }
    val zdt = Instant.ofEpochSecond(reading.startTs).atZone(zoneId)
    val dayKey = zdt.toLocalDate().toString()

    // Recent workout ending within 2 hours prior to capture
    val recentWorkout = workouts.firstOrNull { w ->
        val endSec = w.endTs
        endSec <= reading.startTs + 300L && (reading.startTs - endSec) in 0L..7_200L
    }
    if (recentWorkout != null) {
        val durMin = ((recentWorkout.endTs - recentWorkout.startTs).coerceAtLeast(0L) / 60L).toInt()
        val sportName = recentWorkout.sport.trim().ifBlank { "Session" }
        chips.add(if (durMin > 0) "Post-$sportName · ${durMin}m" else "Post-$sportName")
    }

    val dayRow = daysByKey[dayKey]
    val tempDev = dayRow?.skinTempDevC
    if (tempDev != null && tempDev.isFinite() && abs(tempDev) >= 0.5) {
        val sign = if (tempDev >= 0.0) "+" else "−"
        chips.add(String.format(Locale.US, "Temp %s%.1f °C", sign, abs(tempDev)))
    }

    val dayJournal = journalByDay[dayKey].orEmpty().filter { it.answeredYes }
    if (dayJournal.any { it.question.contains("caffeine", ignoreCase = true) }) {
        chips.add("Caffeine")
    }
    if (dayJournal.any { it.question.contains("alcohol", ignoreCase = true) }) {
        chips.add("Alcohol")
    }
    if (dayJournal.any { isUnwellJournalQuestion(it.question) }) {
        chips.add("Unwell")
    }

    return chips.take(4)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun GooseEcgContextChipsRow(
    chips: List<String>,
    isBaseline: Boolean,
    onToggleBaseline: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    FlowRow(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        chips.filter { it != "Baseline" }.forEach { chip ->
            val isWarn = chip.startsWith("Temp +") || chip == "Unwell"
            val tint = if (isWarn) tokens.signalWarning else tokens.contentSecondary
            val rim = if (isWarn) tokens.signalWarning.copy(alpha = 0.45f) else tokens.borderHairline
            Text(
                text = chip.uppercase(Locale.US),
                style = GooseType.MonoCaption.copy(color = tint),
                modifier = Modifier
                    .clip(GooseShapes.Subtle)
                    .background(tokens.surfaceSlab)
                    .border(0.5.dp, rim, GooseShapes.Subtle)
                    .padding(horizontal = 6.dp, vertical = 2.dp),
                maxLines = 1,
            )
        }

        val pinColor = if (isBaseline) tokens.signalRecoveryHigh else tokens.contentTertiary
        val pinBorder = if (isBaseline) tokens.signalRecoveryHigh.copy(alpha = 0.55f) else tokens.borderGridRule
        Box(
            modifier = Modifier
                .clip(GooseShapes.Subtle)
                .background(tokens.surfaceSlab)
                .border(0.5.dp, pinBorder, GooseShapes.Subtle)
                .goosePressable(pressedScale = 0.96f, role = Role.Button, onClick = onToggleBaseline)
                .padding(horizontal = 7.dp, vertical = 2.dp),
        ) {
            Text(
                text = if (isBaseline) "★ BASELINE PINNED" else "PIN BASELINE",
                style = GooseType.MonoCaption.copy(color = pinColor),
                maxLines = 1,
            )
        }
    }
}

@Immutable
internal data class LoadedCompareState(
    val baselineReading: CoreEcg.Reading,
    val candidateReading: CoreEcg.Reading,
    val comparison: EcgStripComparison.ComparisonResult,
)

internal class EcgStripSnapshotCache {
    private val map = HashMap<String, EcgStripComparison.StripSnapshot>()

    suspend fun getOrLoad(
        reading: CoreEcg.Reading,
        loader: suspend (CoreEcg.Reading) -> EcgStripComparison.StripSnapshot?,
    ): EcgStripComparison.StripSnapshot? {
        map[reading.id]?.let { return it }
        val loaded = loader(reading) ?: return null
        map[reading.id] = loaded
        return loaded
    }

    fun retainIds(validIds: Set<String>) {
        map.keys.retainAll(validIds)
    }

    val size: Int get() = map.size
}

internal suspend fun compareCachedStripsOffMain(
    cache: EcgStripSnapshotCache,
    baselineReading: CoreEcg.Reading,
    candidateReading: CoreEcg.Reading,
    validIds: Set<String>,
    loader: suspend (CoreEcg.Reading) -> EcgStripComparison.StripSnapshot?,
): LoadedCompareState? {
    cache.retainIds(validIds)
    val baseSnap = cache.getOrLoad(baselineReading, loader) ?: return null
    val candSnap = cache.getOrLoad(candidateReading, loader) ?: return null
    val comparison = withContext(Dispatchers.Default) {
        EcgStripComparison.compare(baseSnap, candSnap)
    }
    return LoadedCompareState(
        baselineReading = baselineReading,
        candidateReading = candidateReading,
        comparison = comparison,
    )
}

/**
 * Inline longitudinal 2-strip comparison panel (`GooseEcgScreen`).
 * Loads both selected strips off-main via `ClaspEcgArchive.withReading`, computes R-peak-aligned
 * PQRST template overlay + 5-metric delta strip + stacked 10s waveform previews.
 */
@Composable
internal fun GooseEcgComparePanel(
    readings: List<CoreEcg.Reading>,
    pinnedBaselineId: String?,
    archive: ClaspEcgArchive,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    if (readings.size < 2) {
        GooseInstrumentPanel(
            title = "COMPARE STRIPS",
            trailing = "NEEDS 2+ STRIPS",
            trailingColor = tokens.contentTertiary,
            modifier = modifier,
        ) {
            GooseStatusStrip(
                title = "Record or import a second strip to compare",
                detail = "Superimposes PQRST beat morphology & R-R cadence deltas against your baseline",
            )
        }
        return
    }

    val defaultCandidate = readings.first()
    val defaultBaseline = readings.firstOrNull { it.id == pinnedBaselineId && it.id != defaultCandidate.id }
        ?: readings.getOrNull(1)
        ?: readings.last()

    var baselineId by remember(pinnedBaselineId, readings.size) { mutableStateOf(defaultBaseline.id) }
    var candidateId by remember(readings.first().id) { mutableStateOf(defaultCandidate.id) }
    val snapshotCache = remember(archive) { EcgStripSnapshotCache() }
    var loadedState by remember { mutableStateOf<LoadedCompareState?>(null) }

    LaunchedEffect(baselineId, candidateId, readings) {
        val validIds = readings.mapTo(HashSet(readings.size)) { it.id }
        val baseRead = readings.firstOrNull { it.id == baselineId } ?: defaultBaseline
        val candRead = readings.firstOrNull { it.id == candidateId } ?: defaultCandidate
        val next = compareCachedStripsOffMain(
            cache = snapshotCache,
            baselineReading = baseRead,
            candidateReading = candRead,
            validIds = validIds,
            loader = { read -> loadStripSnapshot(archive, read) },
        )
        if (next != null) {
            loadedState = next
        }
    }

    GooseInstrumentPanel(
        title = "COMPARE STRIPS",
        trailing = loadedState?.comparison?.templateCorrelationR?.let {
            String.format(Locale.US, "MORPHOLOGY R = %.2f", it)
        } ?: "ALIGNING",
        trailingColor = tokens.signalLabActive,
        modifier = modifier,
    ) {
        // Selector strip: cycle Baseline vs Candidate among saved readings
        StripPairSelectorRow(
            roleLabel = "BASELINE",
            selectedId = baselineId,
            readings = readings,
            accentDot = tokens.contentTertiary,
            onSelect = { nextId ->
                baselineId = nextId
                if (candidateId == nextId) {
                    candidateId = readings.firstOrNull { it.id != nextId }?.id ?: candidateId
                }
            },
        )
        Spacer(Modifier.height(6.dp))
        StripPairSelectorRow(
            roleLabel = "CANDIDATE",
            selectedId = candidateId,
            readings = readings,
            accentDot = tokens.contentPrimary,
            onSelect = { nextId ->
                candidateId = nextId
                if (baselineId == nextId) {
                    baselineId = readings.firstOrNull { it.id != nextId }?.id ?: baselineId
                }
            },
        )

        Spacer(Modifier.height(12.dp))

        val state = loadedState
        if (state == null) {
            GooseStatusStrip(
                title = "Aligning waveform templates",
                detail = "Computing R-peak centered PQRST correlation & R-R deltas",
            )
        } else {
            val cmp = state.comparison
            // 5-cell top delta strip
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(GooseShapes.Control)
                    .background(tokens.surfaceSlab)
                    .border(0.5.dp, tokens.borderGridRule, GooseShapes.Control)
                    .padding(horizontal = 8.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                CompareDeltaCell("HR Δ", formatSignedDelta(cmp.hrDeltaBpm, "bpm"), Modifier.weight(1f))
                CompareDeltaCell("R-R Δ", formatSignedDelta(cmp.meanRrDeltaMs, "ms"), Modifier.weight(1f))
                CompareDeltaCell("RMSSD Δ", formatSignedDelta(cmp.rmssdDeltaMs, "ms"), Modifier.weight(1f))
                CompareDeltaCell("SDNN Δ", formatSignedDelta(cmp.sdnnDeltaMs, "ms"), Modifier.weight(1f))
                CompareDeltaCell(
                    "PQRST r",
                    cmp.templateCorrelationR?.let { String.format(Locale.US, "%.2f", it) } ?: "—",
                    Modifier.weight(1f),
                )
            }

            Spacer(Modifier.height(10.dp))

            // Superimposed Median PQRST Beat Overlay
            Text(
                text = "SUPERIMPOSED MEDIAN PQRST BEAT (−250 TO +450 MS)",
                style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                maxLines = 1,
            )
            Spacer(Modifier.height(6.dp))
            SuperimposedPqrstCanvas(comparison = cmp)

            Spacer(Modifier.height(12.dp))

            // Stacked 10s Synchronized Waveform Strips
            Text(
                text = "SYNCHRONIZED 10.0 S WAVEFORM CADENCE",
                style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                maxLines = 1,
            )
            Spacer(Modifier.height(6.dp))
            Stacked10sCompareCanvas(
                label = "BASELINE · ${cmp.baselineLabel}",
                samples = cmp.baselinePreview10s,
                isPrimary = false,
            )
            Spacer(Modifier.height(6.dp))
            Stacked10sCompareCanvas(
                label = "CANDIDATE · ${cmp.candidateLabel}",
                samples = cmp.candidatePreview10s,
                isPrimary = true,
            )

            Spacer(Modifier.height(10.dp))
            Text(
                text = cmp.summaryTakeaway,
                style = GooseType.Caption.copy(color = tokens.contentSecondary),
            )
        }
    }
}

private suspend fun loadStripSnapshot(
    archive: ClaspEcgArchive,
    reading: CoreEcg.Reading,
): EcgStripComparison.StripSnapshot? = archive.withReading(reading.id) { detail ->
    val buffer = EcgBuffer(100, EcgHonestyContract.R17_RATE, detail.samples)
    val sig = EcgSignalAnalysis.analyze(buffer)
    val poincare = EcgPoincareAnalysis.analyzeFromSamplesAndPeaksMs(detail.samples, 100, sig.peaks)
    val parsed = CoreEcgAnalysisParser.parse(detail, 100, sig, poincare)
    val shortTs = Instant.ofEpochSecond(reading.startTs)
        .atZone(ZoneId.systemDefault())
        .format(COMPARE_SHORT_TIME_FMT)
    EcgStripComparison.StripSnapshot(
        id = reading.id,
        label = shortTs,
        capturedAtEpochSec = reading.startTs,
        sampleRateHz = 100,
        samples = detail.samples,
        meanHrBpm = parsed.meanHrBpm.takeIf { it > 0.0 },
        meanRrMs = poincare.meanNnMs.takeIf { it > 0.0 },
        rmssdMs = parsed.rmssdMs,
        sdnnMs = parsed.sdnnMs,
        sd1Ms = poincare.sd1Ms.takeIf { poincare.rrIntervalsMs.size >= 2 },
        qrsMs = parsed.qrsMs,
        qtcMs = parsed.qtcFridericiaMs,
        templateCountsOrMv = parsed.templateDoubleMv,
        templateRIndex = parsed.templateRIndex,
    )
}

@Composable
private fun StripPairSelectorRow(
    roleLabel: String,
    selectedId: String,
    readings: List<CoreEcg.Reading>,
    accentDot: androidx.compose.ui.graphics.Color,
    onSelect: (String) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val idx = readings.indexOfFirst { it.id == selectedId }.coerceAtLeast(0)
    val current = readings[idx]
    val formattedTime = remember(current.startTs) {
        Instant.ofEpochSecond(current.startTs)
            .atZone(ZoneId.systemDefault())
            .format(COMPARE_SHORT_TIME_FMT)
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(40.dp)
            .clip(GooseShapes.Control)
            .background(tokens.surfaceSlab)
            .border(0.5.dp, tokens.borderGridRule, GooseShapes.Control)
            .goosePressable(pressedScale = 0.98f, role = Role.Button) {
                val nextIdx = (idx + 1) % readings.size
                onSelect(readings[nextIdx].id)
            }
            .padding(horizontal = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.weight(1f),
        ) {
            Box(
                modifier = Modifier
                    .width(10.dp)
                    .height(3.dp)
                    .clip(GooseShapes.Hairline)
                    .background(accentDot),
            )
            Text(
                text = roleLabel,
                style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                maxLines = 1,
            )
            Text(
                text = formattedTime,
                style = GooseType.TabularSmall.copy(color = tokens.contentPrimary, fontWeight = FontWeight.Medium),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            text = "${current.averageHr?.let { "$it bpm" } ?: "—"} · NEXT ›",
            style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
            maxLines = 1,
        )
    }
}

@Composable
private fun CompareDeltaCell(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    Column(modifier = modifier) {
        Text(
            text = label,
            style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
            maxLines = 1,
        )
        Spacer(Modifier.height(2.dp))
        Text(
            text = value,
            style = GooseType.MonoValue.copy(color = tokens.contentPrimary),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun SuperimposedPqrstCanvas(comparison: EcgStripComparison.ComparisonResult) {
    val tokens = GooseTheme.tokens
    val base = comparison.alignedBaselineTemplate
    val cand = comparison.alignedCandidateTemplate

    if (base.size < 2 || cand.size < 2) {
        Text(
            text = "Insufficient clean beats for superimposed PQRST overlay",
            style = GooseType.Caption.copy(color = tokens.contentSecondary),
        )
        return
    }

    val overlayModifier = remember(base, cand, tokens) {
        Modifier
            .fillMaxSize()
            .drawWithCache {
                val w = size.width
                val h = size.height
                val padY = 10.dp.toPx()
                val plotH = (h - padY * 2f).coerceAtLeast(1f)
                val allVals = base + cand
                val lo = (allVals.minOrNull() ?: -0.5).toFloat()
                val hi = (allVals.maxOrNull() ?: 1.0).toFloat()
                val span = (hi - lo).coerceAtLeast(0.05f)

                fun yFor(v: Double): Float = padY + plotH * (0.92f - 0.84f * ((v.toFloat() - lo) / span))

                fun buildPath(series: List<Double>): Path {
                    val p = Path()
                    val denom = (series.size - 1).coerceAtLeast(1)
                    series.forEachIndexed { idx, v ->
                        val x = idx * w / denom
                        val y = yFor(v)
                        if (idx == 0) p.moveTo(x, y) else p.lineTo(x, y)
                    }
                    return p
                }

                val basePath = buildPath(base)
                val candPath = buildPath(cand)
                val rX = (comparison.rPeakAlignedIndex.toFloat() / (base.size - 1).coerceAtLeast(1).toFloat()) * w
                val zeroY = if (0f in lo..hi) yFor(0.0) else padY + plotH * 0.5f

                val baseStroke = Stroke(
                    width = 1.35.dp.toPx(),
                    cap = StrokeCap.Round,
                    join = StrokeJoin.Round,
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 5f)),
                )
                val candStroke = Stroke(width = 1.65.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                val hairline = 0.6.dp.toPx()

                onDrawBehind {
                    drawLine(tokens.borderHairline, Offset(0f, zeroY), Offset(w, zeroY), hairline)
                    drawLine(tokens.borderGridRule, Offset(rX, 0f), Offset(rX, h), hairline)
                    drawPath(basePath, color = tokens.contentTertiary, style = baseStroke)
                    drawPath(candPath, color = tokens.contentPrimary, style = candStroke)
                }
            }
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(118.dp)
            .clip(GooseShapes.Card)
            .background(tokens.surfaceSlab)
            .border(0.5.dp, tokens.borderGridRule, GooseShapes.Card),
    ) {
        Spacer(modifier = overlayModifier)
        Row(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(horizontal = 8.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("— — BASELINE", style = GooseType.MonoCaption.copy(color = tokens.contentTertiary))
            Text("─── CANDIDATE", style = GooseType.MonoCaption.copy(color = tokens.contentPrimary))
        }
    }
}

@Composable
private fun Stacked10sCompareCanvas(
    label: String,
    samples: List<Int?>,
    isPrimary: Boolean,
) {
    val tokens = GooseTheme.tokens
    val traceColor = if (isPrimary) tokens.contentPrimary else tokens.contentSecondary

    val previewModifier = remember(samples, traceColor, tokens) {
        Modifier
            .fillMaxSize()
            .drawWithCache {
                val w = size.width
                val h = size.height
                val topPad = 16.dp.toPx()
                val botPad = 4.dp.toPx()
                val plotH = (h - topPad - botPad).coerceAtLeast(1f)
                val obs = samples.filterNotNull()
                val lo = (obs.minOrNull() ?: -500).toFloat()
                val hi = (obs.maxOrNull() ?: 1000).toFloat()
                val span = (hi - lo).coerceAtLeast(1f)
                val denom = (samples.size - 1).coerceAtLeast(1)

                val segments = ArrayList<Path>()
                var cur: Path? = null
                var count = 0
                for (idx in samples.indices) {
                    val v = samples[idx]
                    if (v == null) {
                        val open = cur
                        if (open != null && count >= 2) segments.add(open)
                        cur = null
                        count = 0
                    } else {
                        val x = idx * w / denom
                        val y = topPad + plotH * (0.92f - 0.84f * ((v.toFloat() - lo) / span))
                        val open = cur
                        if (open == null) {
                            cur = Path().apply { moveTo(x, y) }
                            count = 1
                        } else {
                            open.lineTo(x, y)
                            count++
                        }
                    }
                }
                val last = cur
                if (last != null && count >= 2) segments.add(last)

                val stroke = Stroke(width = 1.2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                val gridStroke = 0.5.dp.toPx()

                onDrawBehind {
                    for (sec in 1 until 10) {
                        val gx = w * sec / 10f
                        drawLine(tokens.borderHairline, Offset(gx, 0f), Offset(gx, h), gridStroke)
                    }
                    for (seg in segments) {
                        drawPath(seg, color = traceColor, style = stroke)
                    }
                }
            }
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(64.dp)
            .clip(GooseShapes.Control)
            .background(tokens.surfaceSlab)
            .border(0.5.dp, tokens.borderGridRule, GooseShapes.Control),
    ) {
        Spacer(modifier = previewModifier)
        Text(
            text = label,
            style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(horizontal = 8.dp, vertical = 2.dp),
            maxLines = 1,
        )
    }
}

private fun formatSignedDelta(delta: Double?, unit: String): String {
    if (delta == null || !delta.isFinite()) return "—"
    val r = delta.roundToInt()
    return when {
        r > 0 -> "+$r $unit"
        r < 0 -> "−${abs(r)} $unit"
        else -> "0 $unit"
    }
}

private const val ECG_CONTEXT_MAX_LOOKBACK_SEC: Long = 180L * 86_400L

internal fun computeEcgContextQueryBounds(
    readings: List<CoreEcg.Reading>,
    maxLookbackSeconds: Long = ECG_CONTEXT_MAX_LOOKBACK_SEC,
): Pair<Long, Long>? {
    if (readings.isEmpty()) return null
    val maxReadingTs = readings.maxOf { it.startTs }
    val maxTs = maxReadingTs + 3_600L
    val earliestAllowedTs = (maxReadingTs - maxLookbackSeconds.coerceAtLeast(86_400L)).coerceAtLeast(0L)
    val rawMinTs = (readings.minOf { it.startTs } - 10_800L).coerceAtLeast(0L)
    val minTs = maxOf(rawMinTs, earliestAllowedTs)
    return minTs to maxTs
}

internal fun resolveAllEcgStripContextChips(
    readings: List<CoreEcg.Reading>,
    days: List<DailyMetric>,
    workouts: List<WorkoutRow>,
    journalByDay: Map<String, List<JournalEntry>>,
    pinnedBaselineId: String?,
    zoneId: ZoneId = ZoneId.systemDefault(),
): Map<String, List<String>> {
    if (readings.isEmpty()) return emptyMap()
    val daysByKey = days.associateBy { it.day }
    val workoutsByEndDay = HashMap<LocalDate, MutableList<WorkoutRow>>()
    for (w in workouts) {
        val endDate = Instant.ofEpochSecond(w.endTs).atZone(zoneId).toLocalDate()
        workoutsByEndDay.getOrPut(endDate) { ArrayList(2) }.add(w)
    }
    return readings.associate { r ->
        val rDate = Instant.ofEpochSecond(r.startTs).atZone(zoneId).toLocalDate()
        val nearbyWorkouts = buildList {
            workoutsByEndDay[rDate.minusDays(1)]?.let { addAll(it) }
            workoutsByEndDay[rDate]?.let { addAll(it) }
            workoutsByEndDay[rDate.plusDays(1)]?.let { addAll(it) }
        }
        r.id to deriveEcgStripContextChips(
            reading = r,
            daysByKey = daysByKey,
            workouts = nearbyWorkouts,
            journalByDay = journalByDay,
            pinnedBaselineId = pinnedBaselineId,
            zoneId = zoneId,
        )
    }
}

@Composable
internal fun rememberEcgStripContextById(
    viewModel: AppViewModel,
    readings: List<CoreEcg.Reading>?,
    pinnedBaselineId: String?,
): Map<String, List<String>> {
    val days by viewModel.recentDays.collectAsStateWithLifecycle()
    val coreRevision by CoreReaderState.dataRevision.collectAsStateWithLifecycle()
    var workoutsAndJournal by remember {
        mutableStateOf<Pair<List<WorkoutRow>, Map<String, List<JournalEntry>>>>(emptyList<WorkoutRow>() to emptyMap())
    }

    LaunchedEffect(readings, coreRevision) {
        val list = readings.orEmpty()
        val bounds = computeEcgContextQueryBounds(list)
        if (bounds == null) {
            workoutsAndJournal = emptyList<WorkoutRow>() to emptyMap()
            return@LaunchedEffect
        }
        workoutsAndJournal = withContext(Dispatchers.IO) {
            val (minTs, maxTs) = bounds
            val zone = ZoneId.systemDefault()
            val fromDay = Instant.ofEpochSecond(minTs).atZone(zone).toLocalDate().toString()
            val toDay = Instant.ofEpochSecond(maxTs).atZone(zone).toLocalDate().toString()
            val strapIds = WhoopRepository.importedSourceIdsFor(viewModel.activeStrapId)
            val workouts = runCatchingCancellable {
                strapIds.flatMap { dev -> viewModel.repo.workouts(dev, minTs, maxTs) }
            }.getOrNull().orEmpty()
            val journal = runCatchingCancellable {
                readMergedJournal(viewModel.repo, viewModel.activeStrapId, fromDay, toDay)
                    .groupBy { it.day }
            }.getOrNull().orEmpty()
            workouts to journal
        }
    }

    return remember(readings, days, workoutsAndJournal, pinnedBaselineId) {
        resolveAllEcgStripContextChips(
            readings = readings.orEmpty(),
            days = days,
            workouts = workoutsAndJournal.first,
            journalByDay = workoutsAndJournal.second,
            pinnedBaselineId = pinnedBaselineId,
            zoneId = ZoneId.systemDefault(),
        )
    }
}
