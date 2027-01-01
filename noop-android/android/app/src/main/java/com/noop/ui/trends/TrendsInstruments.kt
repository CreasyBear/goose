package com.noop.ui.trends

import com.noop.biohack.format.GooseFormatter
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.unit.Constraints
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.ui.designsystem.Action
import com.noop.ui.designsystem.CalibrationLabelKind
import com.noop.ui.designsystem.CalibrationProgressSpec
import com.noop.ui.designsystem.CoreText
import com.noop.ui.designsystem.GooseCompactSwitch
import com.noop.ui.designsystem.Event
import com.noop.ui.designsystem.GooseCompoundColors
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.designsystem.GoosePill
import com.noop.ui.designsystem.GoosePlot
import com.noop.ui.designsystem.GooseRow
import com.noop.ui.designsystem.GooseScale
import com.noop.ui.designsystem.GooseShapes
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseState
import com.noop.ui.designsystem.GooseSurface
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.PillSpec
import com.noop.ui.designsystem.PlotSpec
import com.noop.ui.designsystem.goosePlotProjection
import com.noop.ui.designsystem.ProgramCard
import com.noop.ui.designsystem.RowSpec
import com.noop.ui.designsystem.Signal
import com.noop.ui.designsystem.StateSpec
import com.noop.ui.designsystem.Tier
import com.noop.ui.designsystem.Wash
import com.noop.ui.designsystem.GooseRadius
import com.noop.ui.designsystem.instruments.AlignedNadirSpec
import com.noop.ui.designsystem.instruments.AlignedNightTraceSpec
import com.noop.ui.designsystem.instruments.AlignedNightsSpec
import com.noop.ui.designsystem.instruments.GooseAlignedNightsPlot
import com.noop.ui.designsystem.instruments.GooseBloodworkBullet
import com.noop.ui.TrendChoice
import com.noop.ui.TrendPlot
import com.noop.ui.TrendGuide
import com.noop.ui.TrendFact
import com.noop.ui.TrendsRead
import com.noop.ui.TrendsPage
import com.noop.ui.TrendsPageIntent
import com.noop.ui.AlignedNightsPage
import com.noop.ui.AlignedNightsPageIntent
import com.noop.ui.NightComparisonRead
import com.noop.ui.designsystem.typographicMinus
import com.noop.ui.glossary.GooseGlossary
import java.time.LocalDate
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin

/*
 * Door 3 · Trends on Android: the 1:1 mirror of iOS `ExposurePhysiologyCard`, `AlignedNightsCard`, `MatchedNightsCard`,
 * `ProgramRollupsCard` and `BloodworkExposureCard`. Every number comes from the pure readings beside this file; these
 * composables only lay them out on design-system primitives.
 */

internal const val DOOR3_INSTRUMENT_TAG = "door3_exposure_physiology"
internal const val DOOR3_ALIGNED_TAG = "door3_aligned_nights"
internal const val DOOR3_MATCHED_TAG = "door3_matched_nights"
internal const val DOOR3_ROLLUPS_TAG = "door3_program_rollups"
internal const val DOOR3_BLOODWORK_TAG = "door3_bloodwork"
internal const val DOOR3_SHIFT_ACTION = "door3_open_shift"
internal const val DOOR3_HEART_RATE_TIMING_ACTION = "door3_open_heart_rate_timing"

/** The window switch (`21d | 90d`) in the Trends card's title row. Its options keep the ids `door3_window_<days>`. */
internal const val TRENDS_WINDOW_SWITCH_TAG = "trends.window"

/**
 * An instrument's label above its slab, in the iPhone's `GooseSlabHeader` roles: small primary words ([titleRole],
 * Coordinate by default), then a quiet note in the same face, secondary, with tabular figures (the iPhone's
 * `.coordinate` + `.monospacedDigit()`, which is AxisTabular). Aligned Nights passes LabelMedium, its iPhone title role.
 */
@Composable
private fun TrendsHeading(title: String, note: String?, titleRole: TextStyle = GooseType.Coordinate) {
    val tokens = GooseTheme.tokens
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
        CoreText(title, role = titleRole, color = tokens.contentPrimary)
        note?.let { CoreText(it, role = GooseType.AxisTabular, color = tokens.contentSecondary) }
    }
}

/**
 * Every compound as named chips: the dot is the compound's colour, as its curve, the name is always printed, nothing is truncated.
 * Tapping a chip shows or hides that compound; [drawn] marks which have a curve in the window. [singleRow] lays them in
 * one row that scrolls sideways, each chip a full touch target (iOS `singleRow`, for a card whose data must read louder
 * than its legend); off, they wrap onto as many rows as they need.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TrendsCompoundLegend(
    compounds: List<String>,
    modifier: Modifier = Modifier,
    singleRow: Boolean = false,
    selected: (String) -> Boolean = { true },
    note: (String) -> String? = { null },
    onToggle: ((String) -> Unit)? = null,
) {
    if (singleRow) {
        Row(
            modifier = modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            compounds.forEach { id ->
                TrendsCompoundToggle(id, selected, note, onToggle, Modifier.heightIn(min = GooseSpacing.TouchTarget))
            }
        }
    } else {
        FlowRow(
            modifier = modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
        ) {
            compounds.forEach { id -> TrendsCompoundToggle(id, selected, note, onToggle, Modifier) }
        }
    }
}

/** One compound chip of [TrendsCompoundLegend]. */
@Composable
private fun TrendsCompoundToggle(
    id: String,
    selected: (String) -> Boolean,
    note: (String) -> String?,
    onToggle: ((String) -> Unit)?,
    modifier: Modifier,
) {
    val label = listOfNotNull(TrendsCompounds.name(id), note(id)).joinToString(" · ")
    val on = selected(id)
    GoosePill(
        model = PillSpec(
            kind = PillSpec.Kind.Chip,
            actions = listOf(Action("door3_compound_$id", label, enabled = onToggle != null, selected = on)),
            selectedId = if (on) "door3_compound_$id" else null,
            dotColor = GooseCompoundColors.forCompound(id),
            singleLine = true,
        ),
        modifier = modifier.testTag("door3_compound_$id"),
    ) { onToggle?.invoke(id) }
}

/**
 * The Trends hero: one synchronized composite over the window (exposure ribbon, then HRV, RHR, Sleep, Recovery,
 * Strain and SpO₂ where scored), one needle, one day ruler, a scrub readout above it and the compound legend below.
 * The window switch sits at the end of the card's title row, as the iPhone's card holds it; `7d deltas` sits at the end
 * of the compound legend's row. Neither control takes a row of its own.
 */
@Composable
internal fun ExposurePhysiologyInstrument(
    model: ExposurePhysiologyModel,
    dates: GooseDateFormats,
    onSelectWindow: (Int) -> Unit,
    modifier: Modifier = Modifier,
    shiftNote: String? = null,
    onOpenShift: (() -> Unit)? = null,
    onOpenDeltas: (() -> Unit)? = null,
    onOpenLongDeltas: (() -> Unit)? = null,
    focusedCompoundId: String? = null,
    onFocusCompound: ((String?) -> Unit)? = null,
    dec14Restored: Boolean = false,
    onToggleDec14Restored: (() -> Unit)? = null,
    showDoopDec14Chrome: Boolean = false,
    isSample: Boolean = false,
    onLevels: (() -> Unit)? = null,
) {
    val tokens = GooseTheme.tokens
    var localSelection by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(null) }
    val selected = (focusedCompoundId ?: localSelection)?.let(TrendsCompounds::key) ?: model.compounds.firstOrNull()
    val level = selected?.let { id -> model.exposure.firstOrNull { it.compoundId == id } }
    val plots = buildList {
        if (selected != null) {
            val values = level?.percent.orEmpty()
            add(TrendPlot(TrendsCompounds.name(selected), "% of peak", values, values,
                values.map { it?.let { v -> v.roundToInt().toString() + "% of peak" } ?: "—" },
                GooseCompoundColors.forCompound(selected, tokens), if (values.isEmpty()) "No estimate" else "Estimated daily level"))
        }
        for (lane in model.activeLanes) {
            val color = when (lane.signal) {
                Signal.Recovery -> tokens.signalRecoveryHigh
                Signal.Sleep -> tokens.sigSleep
                Signal.Strain -> tokens.signalStrain
                else -> tokens.contentPrimary
            }
            val open = if (lane.signal == Signal.Strain) model.openStrain else model.openNights
            val labels = lane.values.indices.map { index ->
                val value = lane.text(index)?.let { if (lane.signal == Signal.Strain) it + lane.unit else it } ?: "—"
                if (model.day(index) in open) "$value · In progress" else value
            }
            val finished = lane.values.indices.count { lane.values[it] != null && model.day(it) !in open }
            val note = "$finished of ${model.days} days complete"
            add(TrendPlot(lane.title, lane.unit, lane.values, lane.rolling7, labels, color, note))
        }
    }
    val read = TrendsRead(model.days, (0 until model.days).map { dates.dayMonth(model.day(it)) }, plots,
        model.compounds.map { TrendChoice(it, TrendsCompounds.name(it)) }, selected, shiftNote ?: "Changes and coverage",
        canOpenChanges = onOpenShift != null, canOpenWeek = onOpenDeltas != null,
        canOpenLevels = onLevels != null, canOpenMonth = onOpenLongDeltas != null, collapseNote = model.collapseNote)
    GooseSurface(
        tier = Tier.Instrument, wash = Wash.Hero(Signal.Recovery), cornerMark = false,
        modifier = modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge).testTag(DOOR3_INSTRUMENT_TAG),
    ) {
        TrendsPage(read) { intent ->
            when (intent) {
                is TrendsPageIntent.Window -> onSelectWindow(intent.days)
                is TrendsPageIntent.Compound -> {
                    if (onFocusCompound == null) localSelection = intent.id else onFocusCompound(intent.id)
                }
                TrendsPageIntent.Changes -> onOpenShift?.invoke()
                TrendsPageIntent.Week -> onOpenDeltas?.invoke()
                TrendsPageIntent.Month -> onOpenLongDeltas?.invoke()
                TrendsPageIntent.Levels -> onLevels?.invoke()
            }
        }
    }
}

@Composable
internal fun AlignedComparison(history: TrendsHistory, selected: String?, days: Int,
                               onSelect: (String) -> Unit, onWindow: (Int) -> Unit) {
    var rhr by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    val id = selected ?: history.compounds.firstOrNull()
    val reading = id?.let { AlignedNightsReading(history, it) }
    val metric = reading?.rows?.firstOrNull { it.key == if (rhr) "rhr" else "hrv" }
    val rows = buildList {
        add(TrendFact("Dose nights", reading?.countText ?: "No doses", reading?.statusText.orEmpty()))
        if (reading != null && metric != null) {
            reading.snapshot.nights.forEach { n ->
                val count = if (rhr) n.restingHrNights else n.hrvNights
                val v = if (rhr) n.restingHrBpm else n.hrvMs
                add(TrendFact(if (n.offset == 0) "Night of the dose" else "Night ${n.offset}",
                    v?.let { TrendsWords.value(metric.key, it) } ?: "—", "$count nights"))
            }
            add(TrendFact("Against before", metric.deltaText))
        }
    }
    val plots = if (metric == null) emptyList() else listOf(TrendPlot(metric.title, if (rhr) "bpm" else "ms",
        metric.values, metric.values, metric.values.map { it?.let { v -> TrendsWords.value(metric.key, v) } ?: "—" },
        GooseTheme.tokens.contentPrimary, "Two nights before to two nights after",
        guides = listOf(TrendGuide(TrendsNights.offsets.indexOf(0), "Night 0"))))
    AlignedNightsPage(NightComparisonRead(days, rows, history.compounds.map { TrendChoice(it, TrendsCompounds.name(it)) }, id, plots)) {
        when (it) {
            is AlignedNightsPageIntent.Window -> onWindow(it.days)
            is AlignedNightsPageIntent.Compound -> onSelect(it.id)
            AlignedNightsPageIntent.Measurement -> rhr = !rhr
        }
    }
}

/** Inline mini-spaghetti preview card below the Trends hero (`Aligned Nights ›`, `2h 20m after · 47 bpm`). */
@Composable
internal fun AlignedNightsPreview(
    nightCount: Int = 0,
    nadirBpm: Int? = null,
    nadirOffsetText: String = "",
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val lowestBpm = nadirBpm ?: 0
    val lowestOffset = nadirOffsetText
    val spec = remember(nightCount, lowestBpm) {
        AlignedNightsSpec(
            id = "aligned_preview_$nightCount",
            spoken = if (nadirBpm != null) "Aligned Nights preview, " + GooseGlossary.HR_NADIR + " $lowestBpm bpm, $lowestOffset" else "Aligned Nights preview, no scored nights yet",
            historicalNights = emptyList(),
            latestNight = null,
            nadir = nadirBpm?.let { AlignedNadirSpec(hourOffset = 0f, bpm = it.toFloat(), label = "") },
            height = 104.dp,
            minBpm = 40f,
            maxBpm = 85f,
            yTicks = listOf(40, 85),
        )
    }
    GooseSurface(
        tier = Tier.Slab,
        wash = Wash.Active(Signal.Melatonin),
        cornerMark = false,
        modifier = modifier.fillMaxWidth().clickable(onClick = onClick).testTag(DOOR3_ALIGNED_TAG),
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
                CoreText("Aligned Nights ›", role = GooseType.TabularSmall, color = tokens.contentPrimary, weight = FontWeight.SemiBold)
                CoreText("$nightCount nights · bpm", role = GooseType.AxisTabular, color = tokens.contentSecondary)
            }
            GooseAlignedNightsPlot(spec = spec, modifier = Modifier.fillMaxWidth())
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8), verticalAlignment = Alignment.CenterVertically) {
                    com.noop.ui.designsystem.GooseDot(tokens.sigYellow, size = GooseSpacing.S8)
                    CoreText(GooseGlossary.HR_NADIR + " · $lowestBpm bpm", role = GooseType.AxisTabular, color = tokens.contentSecondary)
                }
                CoreText(nadirOffsetText, role = GooseType.AxisTabular, color = tokens.contentSecondary)
            }
        }
    }
}

/** One row in the compact 9-row Trends drill-down index matching Doop `trends-dec14`. */
@Immutable
internal data class TrendsIndexEntry(
    val id: String,
    val title: String,
    val trailing: String,
    val dotColor: Color,
    val trailingColor: Color? = null,
    val onClick: (() -> Unit)? = null,
)

@Composable
internal fun TrendsIndexList(
    items: List<TrendsIndexEntry>,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    GooseSurface(
        tier = Tier.Slab,
        wash = Wash.None,
        cornerMark = false,
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.S12, vertical = GooseSpacing.S4)) {
            items.forEachIndexed { idx, item ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .then(if (item.onClick != null) Modifier.clickable(onClick = item.onClick) else Modifier)
                        .padding(vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.weight(1f),
                    ) {
                        com.noop.ui.designsystem.GooseDot(item.dotColor, size = GooseSpacing.S8)
                        CoreText(item.title, role = GooseType.TabularSmall, color = tokens.contentPrimary, maxLines = 1)
                    }
                    CoreText(
                        item.trailing,
                        role = GooseType.AxisTabular,
                        color = item.trailingColor ?: tokens.contentSecondary,
                        maxLines = 1,
                    )
                }
                if (idx < items.lastIndex) {
                    Box(Modifier.fillMaxWidth().height(GooseSpacing.SurfaceHairlineWidth).background(tokens.borderGraticuleFaint))
                }
            }
        }
    }
}

/** Leave room for the end labels at the current font scale. Use the same inset and domain as the curves. */
@Composable
internal fun AlignedNightPlot(spec: PlotSpec) {
    val offsets = TrendsNights.offsets
    Layout(content = {
        GoosePlot(model = spec, twin = {}, modifier = Modifier.fillMaxWidth().testTag("aligned.plot")) {}
        offsets.forEach { offset ->
            CoreText(AlignedNightsReading.offsetLabel(offset), role = GooseType.AxisTabular,
                modifier = Modifier.testTag("aligned.tick.$offset"), color = GooseTheme.tokens.contentSecondary)
        }
    }, modifier = Modifier.fillMaxWidth()) { children, constraints ->
        val width = constraints.maxWidth
        val ticks = children.drop(1).map { it.measure(Constraints(maxWidth = width / offsets.size)) }
        val margin = (ticks.maxOf { it.width } + 1) / 2
        val plot = children.first().measure(Constraints.fixedWidth(width - 2 * margin))
        val axis = goosePlotProjection(spec.domain, plot.width.toFloat())
        val top = plot.height + GooseSpacing.S8.roundToPx()
        layout(width, top + ticks.maxOf { it.height }) {
            plot.place(margin, 0)
            ticks.forEachIndexed { i, tick ->
                val x = axis.x(AlignedNightsReading.ms(offsets[i]))
                tick.place(margin + (x - tick.width / 2f).roundToInt(), top)
            }
        }
    }
}

/** Aligned Nights on any compound in the wearer's history: picker, `n = …`, honest abstention, then the table. */
@Composable
internal fun AlignedNightsInstrument(
    history: TrendsHistory,
    selected: String?,
    onSelect: (String) -> Unit,
    dates: GooseDateFormats,
    modifier: Modifier = Modifier,
    onOpenHeartRateTiming: (() -> Unit)? = null,
) {
    val tokens = GooseTheme.tokens
    val compoundId = selected ?: history.compounds.firstOrNull()
    Column(modifier.fillMaxWidth().testTag(DOOR3_ALIGNED_TAG), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
        TrendsHeading("Aligned Nights", null, titleRole = GooseType.LabelMedium)
        GooseSurface(tier = Tier.Slab, wash = Wash.Active(Signal.Sleep), cornerMark = false, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth().padding(GooseSpacing.S16), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                if (compoundId == null) {
                    GooseState(StateSpec(StateSpec.Kind.Empty, "Aligned Nights", emptyHint = "Log a compound")) {}
                    return@Column
                }
                TrendsCompoundLegend(
                    compounds = history.compounds,
                    selected = { it == compoundId },
                    onToggle = onSelect,
                )
                val reading = remember(history, compoundId) { AlignedNightsReading(history, compoundId) }
                CoreText(reading.countText, role = GooseType.TabularSmall, color = tokens.contentSecondary)
                when (val s = reading.status) {
                    AlignedNightsReading.Status.NotLoaded -> Unit
                    AlignedNightsReading.Status.Ready -> CoreText(reading.statusText, role = GooseType.AxisTabular, color = tokens.contentSecondary)
                    is AlignedNightsReading.Status.Insufficient -> GooseState(StateSpec(StateSpec.Kind.StatusBanner, "Calibration", status = StateSpec.Status.Calibration, calibration = CalibrationProgressSpec(s.events, s.required, isMet = false, labelKind = CalibrationLabelKind.AlignedEvents), emptyHint = "${s.events}/${s.required} dose nights")) {}
                    is AlignedNightsReading.Status.Calibrating -> GooseState(StateSpec(StateSpec.Kind.StatusBanner, "Calibration", status = StateSpec.Status.Calibration, calibration = CalibrationProgressSpec(s.nights, s.required, isMet = false, labelKind = CalibrationLabelKind.BaselineNights))) {}
                }
                reading.nightZeroText(dates)?.let { CoreText(it, role = GooseType.AxisTabular, color = tokens.contentTertiary) }
                reading.plotSpec()?.let { spec -> AlignedNightPlot(spec) }
                val rows = reading.rows
                if (rows.isNotEmpty()) {
                    rows.forEach { row ->
                        GooseRow(
                            model = RowSpec(
                                mode = RowSpec.Mode.Compact,
                                title = row.title,
                                subtitle = row.values.joinToString("  ") { AlignedNightsReading.cell(row.key, it) },
                                accessory = RowSpec.Accessory.Value(row.deltaText),
                            ),
                            leading = {},
                            trailing = {},
                        ) {}
                    }
                    CoreText(reading.scoredText, role = GooseType.AxisTabular, color = tokens.contentTertiary)
                }
                if (onOpenHeartRateTiming != null) {
                    GooseRow(
                        model = RowSpec(
                            mode = RowSpec.Mode.Compact,
                            title = "Heart-rate timing by night",
                            subtitle = "Sleep onset, last meal and last caffeine",
                            accessory = RowSpec.Accessory.Chevron,
                            action = Action(DOOR3_HEART_RATE_TIMING_ACTION, "Heart-rate timing by night"),
                        ),
                        leading = {},
                        trailing = {},
                    ) { onOpenHeartRateTiming() }
                }
            }
        }
    }
}

/** Matched Nights: exposed against matched unexposed nights, both cohort sizes always printed. */
@Composable
internal fun MatchedNightsInstrument(reading: MatchedNightsReading, modifier: Modifier = Modifier) {
    val tokens = GooseTheme.tokens
    Column(modifier.fillMaxWidth().testTag(DOOR3_MATCHED_TAG), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
        TrendsHeading("Matched Nights", reading.compoundId?.let(TrendsCompounds::name))
        GooseSurface(tier = Tier.Slab, wash = Wash.None, cornerMark = false, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth().padding(GooseSpacing.S16), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                CoreText(reading.cohortText, role = GooseType.TabularSmall, color = tokens.contentPrimary)
                when (val s = reading.status) {
                    MatchedNightsReading.Status.Ready, MatchedNightsReading.Status.NotLoaded -> Unit
                    MatchedNightsReading.Status.NoSeries -> GooseState(StateSpec(StateSpec.Kind.Empty, "Matched Nights", emptyHint = "No dose series")) {}
                    is MatchedNightsReading.Status.Insufficient -> GooseState(StateSpec(StateSpec.Kind.StatusBanner, "Calibration", status = StateSpec.Status.Calibration, calibration = CalibrationProgressSpec(minOf(s.exposed, s.matched), s.required, isMet = false, labelKind = CalibrationLabelKind.AlignedEvents), emptyHint = "${s.exposed}/${s.required} · ${s.matched}/${s.required}")) {}
                    is MatchedNightsReading.Status.Calibrating -> GooseState(StateSpec(StateSpec.Kind.StatusBanner, "Calibration", status = StateSpec.Status.Calibration, calibration = CalibrationProgressSpec(s.nights, s.required, isMet = false, labelKind = CalibrationLabelKind.BaselineNights))) {}
                }
                reading.rows.forEach { row ->
                    fun side(label: String, mean: Double?, n: Int) =
                        "$label ${mean?.let { TrendsWords.value(row.key, it) } ?: TrendsWords.MISSING} (n $n)"
                    GooseRow(
                        model = RowSpec(
                            mode = RowSpec.Mode.Compact,
                            title = row.title,
                            subtitle = side("exposed", row.exposedMean, row.exposedCount) + " · " +
                                side("matched", row.matchedMean, row.matchedCount),
                            accessory = RowSpec.Accessory.Value(row.deltaText),
                        ),
                        leading = {},
                        trailing = {},
                    ) {}
                }
                CoreText("Observational · matched by window and washout", role = GooseType.AxisTabular, color = tokens.contentTertiary)
            }
        }
    }
}

/** Program Rollups: Slice 1's program card, then each metric against the 14-day pre-program baseline. */
@Composable
internal fun ProgramRollupsInstrument(
    readings: List<ProgramRollupReading>,
    dates: GooseDateFormats,
    modifier: Modifier = Modifier,
    onOpenProgram: (String) -> Unit = {},
) {
    val tokens = GooseTheme.tokens
    Column(modifier.fillMaxWidth().testTag(DOOR3_ROLLUPS_TAG), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
        TrendsHeading("Program Rollups", null)
        if (readings.isEmpty()) {
            GooseState(StateSpec(StateSpec.Kind.Empty, "Programs", emptyHint = "No active program")) {}
        }
        readings.forEach { reading ->
            ProgramCard(reading.cardSpec) { onOpenProgram(reading.rollup.programId) }
            GooseSurface(tier = Tier.Slab, wash = Wash.None, cornerMark = false, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth().padding(GooseSpacing.S16), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                    CoreText(reading.baselineText(dates), role = GooseType.AxisTabular, color = tokens.contentSecondary)
                    CoreText(reading.adherenceText, role = GooseType.AxisTabular, color = tokens.contentSecondary)
                    reading.rows.forEach { row ->
                        GooseRow(
                            model = RowSpec(
                                mode = RowSpec.Mode.Compact,
                                title = row.title,
                                subtitle = "${row.baseline} → ${row.program} · n ${row.counts}" +
                                    (if (row.abstained) " · Calibrating" else "") + (row.deltaNote?.let { " · $it" } ?: ""),
                                accessory = RowSpec.Accessory.Value(row.delta),
                            ),
                            leading = {},
                            trailing = {},
                        ) {}
                    }
                    reading.peakVsTroughSummary?.let { pvt ->
                        CoreText(pvt, role = GooseType.AxisTabular, color = tokens.contentSecondary)
                    }
                    reading.v4?.stepRollups.orEmpty().forEach { step ->
                        val adh = step.adherencePct?.let { "${it.roundToInt()}%" } ?: TrendsWords.MISSING
                        CoreText(
                            "${step.stepLabel} · ${step.daysInPhase}d · ${step.dosesTaken}/${step.dosesPlanned} ($adh)",
                            role = GooseType.AxisTabular,
                            color = tokens.contentTertiary,
                        )
                    }
                }
            }
        }
    }
}

/** Bloodwork × Exposure: draw dates, the change, the reference gauge, and what was taken between the draws. */
@Composable
internal fun BloodworkExposureInstrument(
    readings: List<BloodworkReading>,
    dates: GooseDateFormats,
    modifier: Modifier = Modifier,
    onOpenVault: (() -> Unit)? = null,
) {
    val tokens = GooseTheme.tokens
    Column(modifier.fillMaxWidth().testTag(DOOR3_BLOODWORK_TAG), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
        TrendsHeading("Bloodwork", null)
        GooseSurface(tier = Tier.Slab, wash = Wash.None, cornerMark = false, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth().padding(GooseSpacing.S16), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
                if (readings.isEmpty()) {
                    GooseState(StateSpec(StateSpec.Kind.Empty, "Bloodwork", status = StateSpec.Status.Calibration, calibration = CalibrationProgressSpec(0, 2, isMet = false, labelKind = CalibrationLabelKind.LabDraws), emptyHint = "Needs two draws")) {}
                }
                readings.forEach { reading ->
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                        GooseBloodworkBullet(spec = reading.bulletSpec)
                        CoreText(
                            buildList {
                                add(reading.datesText(dates))
                                if (reading.hasInterval) add(reading.deltaText)
                                else if (!reading.isQualitative) add("Baseline draw")
                                if (!reading.isQualitative) add(reading.valuesText)
                                reading.referenceText?.let(::add)
                            }.joinToString(" · "),
                            role = GooseType.AxisTabular,
                            color = tokens.contentSecondary,
                        )
                        val badges = reading.exposureBadges(dates)
                        if (badges.isEmpty()) {
                            CoreText("No compound overlap", role = GooseType.AxisTabular, color = tokens.contentTertiary)
                        } else {
                            badges.forEach { CoreText(it, role = GooseType.AxisTabular, color = tokens.contentPrimary) }
                        }
                    }
                }
                if (onOpenVault != null) {
                    GoosePill(PillSpec(PillSpec.Kind.Glass, listOf(Action("door3_open_vault", "Open Bloodwork")))) { onOpenVault() }
                }
            }
        }
    }
}
