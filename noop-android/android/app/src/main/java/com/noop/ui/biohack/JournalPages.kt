package com.noop.ui.biohack

import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import com.noop.biohack.format.GooseMissing
import com.noop.core.CoreBiohack
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import com.noop.ui.designsystem.GooseCompoundColors
import com.noop.ui.designsystem.SpineShapes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.noop.prefs.UnitPrefs
import com.noop.ui.designsystem.Action
import com.noop.ui.designsystem.AdherenceGrid
import com.noop.ui.designsystem.AdherenceGridSpec
import com.noop.ui.designsystem.CalibrationLabelKind
import com.noop.ui.designsystem.CalibrationProgressSpec
import com.noop.ui.designsystem.Core14Type
import com.noop.ui.designsystem.CoreChevron
import com.noop.ui.designsystem.CoreText
import com.noop.ui.designsystem.DueStackRow
import com.noop.ui.designsystem.DueStackRowSpec
import com.noop.ui.designsystem.Event
import com.noop.ui.designsystem.GooseCompactSwitch
import com.noop.ui.designsystem.GooseDotMatrixText
import com.noop.ui.designsystem.GooseMeter
import com.noop.ui.designsystem.GooseNumeral
import com.noop.ui.designsystem.GooseOrb
import com.noop.ui.designsystem.OrbSpec
import com.noop.ui.designsystem.GoosePill
import com.noop.ui.designsystem.GooseRow
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseState
import com.noop.ui.designsystem.GooseSurface
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.MeterSpec
import com.noop.ui.designsystem.PillSpec
import com.noop.ui.designsystem.ProgramCard
import com.noop.ui.designsystem.ProgramCardSpec
import com.noop.ui.designsystem.RowSpec
import com.noop.ui.designsystem.SeriesTint
import com.noop.ui.designsystem.Signal
import com.noop.ui.designsystem.StateSpec
import com.noop.ui.designsystem.Tier
import com.noop.ui.designsystem.Wash
import com.noop.ui.designsystem.emit
import com.noop.ui.designsystem.instruments.AdherenceHeatmapSpec
import com.noop.ui.designsystem.instruments.GooseAdherenceHeatmap
import com.noop.ui.designsystem.instruments.GoosePhosphorRiver
import com.noop.ui.designsystem.instruments.GooseProgramHorizon
import com.noop.ui.designsystem.instruments.PhosphorRiverMode
import com.noop.ui.designsystem.instruments.ProgramHorizonSpec
import com.noop.ui.journal.JournalPage
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.ui.journal.JournalFormat
import java.time.LocalDate

/*
 * Door 2 (`Journal`) pages, the Android mirror of iOS DosesScreen's `Now | Programs`, the Vial Bench, and the adherence
 * calendar. Every number arrives already projected by `JournalPage` from Core fields; this
 * file only lays those projections on Core-14 primitives.
 */

internal const val DOOR2_MODE_NOW = "NOW"
internal const val DOOR2_MODE_PROGRAMS = "PROGRAMS"
internal const val DOOR2_MODE_TAG = "door2_mode"

/** `Now | Programs`, compact: the options Doses' first row carries. */
internal val DOOR2_MODE_OPTIONS = listOf(Action(DOOR2_MODE_NOW, "Now"), Action(DOOR2_MODE_PROGRAMS, "Programs"))
internal const val DOOR2_DECK_TAG = "door2_exposure_deck"
internal const val DOOR2_ADHERENCE_TAG = "door2_adherence"
internal const val DOOR2_VIAL_BENCH_TAG = "door2_vial_bench"

private val pageInset = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4)

/**
 * A section heading with its tabular count. With [end] (a header row's controls, such as the compact `Now | Programs`
 * switch) the count follows the title and [end] sits hard against the trailing page edge. Alone, the title is a section
 * heading (16 sp semibold); beside the controls it is a card title set semibold (15 sp), which keeps `Programs` and its
 * count whole beside `•••` and the switch at 360 dp and font scale 1.3. The count is an axis reading in secondary ink.
 */
@Composable
private fun JournalHeading(title: String, trailing: String? = null, end: (@Composable () -> Unit)? = null) {
    val colors = GooseTheme.colors
    if (end == null) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CoreText(title, role = GooseType.SectionHeading, color = colors.contentPrimary)
            trailing?.let { CoreText(it, role = GooseType.AxisTabular, color = colors.contentSecondary) }
        }
        return
    }
    // The controls are measured first and stand hard against the trailing edge; the title and its count take the
    // rest, with the title (the one weighted child of its own row) giving way only when that rest is too narrow.
    Row(
        Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge),
        horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S4), verticalAlignment = Alignment.CenterVertically) {
            CoreText(
                title, role = GooseType.CardTitle, modifier = Modifier.weight(1f, fill = false),
                color = colors.contentPrimary, weight = FontWeight.SemiBold, maxLines = 1,
            )
            trailing?.let { CoreText(it, role = GooseType.AxisTabular, color = colors.contentSecondary) }
        }
        end()
    }
}

// ------------------------------------------------------------------ Now

/** The due stack: warm amber-washed slab with one-tap rows, suggested site and U-100 draw, plus undo window. */
@Composable
internal fun JournalDueStack(rows: List<DueStackRowSpec>, modifier: Modifier = Modifier, send: (Event) -> Unit) {
    if (rows.isEmpty()) return
    val colors = GooseTheme.colors
    val firstClock = rows.firstOrNull()?.due
    GooseSurface(tier = Tier.Slab, wash = Wash.Active(Signal.Caffeine), cornerMark = false, modifier = modifier.then(pageInset)) {
        Column(Modifier.fillMaxWidth().padding(GooseSpacing.S12), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(GooseSpacing.S8).background(colors.sigCaffeine, SpineShapes.Pill))
                    CoreText("Due now", role = GooseType.SectionHeading, color = colors.contentPrimary, weight = FontWeight.SemiBold)
                }
                if (firstClock != null) {
                    CoreText("DUE STACK · $firstClock", role = GooseType.DiagnosticsMono, color = colors.sigCaffeine)
                }
            }
            rows.forEach { row ->
                // A row that waits for its vial carries its own button.
                if (!row.taken && row.undo == null && row.choose == null) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        DueStackRow(row, modifier = Modifier.weight(1f), send = send)
                        Box(
                            modifier = Modifier
                                .heightIn(min = GooseSpacing.TouchTarget)
                                .clickable(role = Role.Button, onClickLabel = "Take ${row.title}") {
                                    send(Event(row.id, Event.Command.Activate))
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(
                                modifier = Modifier
                                    .background(colors.contentPrimary, SpineShapes.Pill)
                                    .padding(horizontal = GooseSpacing.S16, vertical = GooseSpacing.S8),
                                contentAlignment = Alignment.Center,
                            ) {
                                CoreText(
                                    "Take",
                                    role = GooseType.Label,
                                    color = colors.surfaceVoid,
                                    weight = FontWeight.SemiBold,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                } else {
                    DueStackRow(row, send = send)
                }
            }
        }
    }
}

/**
 * One compound of the exposure deck, as the iPhone's on-board row: the first line (its dot, the name, the route chip,
 * the amount on board and a chevron), then a 32-LED meter (only above zero) and what happens next (half-life, the last
 * dose, the next dose: where the iPhone's full row prints its last dose). A compound that has cleared to a printed zero
 * is one compact line instead; [lastUnder] (the deck's one decision) puts its last dose under that line.
 */
@Composable
internal fun JournalExposureEntry(
    line: JournalPage.ExposureLine,
    modifier: Modifier = Modifier,
    lastUnder: Boolean = false,
    focusedCompoundId: String? = null,
    onFocusCompound: ((String) -> Unit)? = null,
    onOpen: (String) -> Unit,
) {
    if (line.isCompact) {
        JournalCompactExposureEntry(line, modifier, lastUnder, focusedCompoundId, onFocusCompound, onOpen)
        return
    }
    val colors = GooseTheme.colors
    val action = Action("door2.compound.${line.id}", line.name)
    val isFocused = focusedCompoundId != null && JournalPage.canonical(focusedCompoundId) == line.id
    val activate = {
        if (!isFocused) onFocusCompound?.invoke(line.id)
        onOpen(line.id)
    }
    Column(
        modifier.fillMaxWidth().padding(vertical = GooseSpacing.S8).clearAndSetSemantics {
            contentDescription = if (isFocused) "${line.spoken}, focused" else line.spoken
            role = Role.Button
            selected = isFocused
            onClick(label = action.label) { action.emit({ activate() }); true }
        },
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
    ) {
        ExposureTitleLine(
            line, last = null, tag = null,
            modifier = Modifier.heightIn(min = GooseSpacing.TouchTarget)
                .clickable(enabled = action.enabled, role = Role.Button, onClickLabel = action.label) { action.emit({ activate() }) },
        )
        ExposureLeftOutLine(line)
        val peak = if (line.meterShare != null) 1.0 else line.meterPeak
        val level = line.meterShare ?: line.meterValue
        if (peak != null && peak > 0 && level != null && level > 0) {
            GooseMeter(
                MeterSpec(
                    MeterSpec.Mode.Led, listOf(level), 0.0..peak, Signal.Neutral, "${line.name} on board", pips = JournalPage.METER_PIPS,
                    colorOverride = GooseCompoundColors.forCompound(line.id),
                ),
                Modifier.padding(horizontal = GooseSpacing.PageEdge),
            )
        }
        val meta = listOfNotNull(line.halfLifeText, line.lastDoseText, line.next)
        if (meta.isNotEmpty()) {
            CoreText(
                meta.joinToString(" · "), role = GooseType.AxisTabular, modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge),
                color = colors.contentSecondary,
            )
        }
    }
}

/**
 * A compound that has cleared to a printed zero: the first line with its last dose before the amount, or, where the
 * deck has said the line cannot hold it ([lastUnder]), the first line and the last dose under the name. No meter and no
 * meta line. A tap opens it, as the full row does.
 */
@Composable
private fun JournalCompactExposureEntry(
    line: JournalPage.ExposureLine,
    modifier: Modifier,
    lastUnder: Boolean,
    focusedCompoundId: String? = null,
    onFocusCompound: ((String) -> Unit)? = null,
    onOpen: (String) -> Unit,
) {
    val isFocused = focusedCompoundId != null && JournalPage.canonical(focusedCompoundId) == line.id
    val open = {
        if (!isFocused) onFocusCompound?.invoke(line.id)
        onOpen(line.id)
    }
    val last = line.lastDoseText
    Column(
        modifier.fillMaxWidth().heightIn(min = GooseSpacing.TouchTarget)
            .clickable(role = Role.Button, onClickLabel = line.name, onClick = open)
            .semantics(mergeDescendants = true) {
                contentDescription = if (isFocused) "${line.spoken}, focused" else line.spoken
                role = Role.Button
                selected = isFocused
                onClick(label = line.name) { open(); true }
            }
            .testTag("$DOOR2_COMPACT_ENTRY_TAG.${line.id}"),
        verticalArrangement = Arrangement.Center,
    ) {
        ExposureTitleLine(line, last = if (lastUnder) null else last, tag = "$DOOR2_COMPACT_ENTRY_TAG.${line.id}")
        ExposureLeftOutLine(line)
        if (lastUnder && last != null) {
            // Under the name: the page edge, the dot and its gap.
            CoreText(
                last, role = GooseType.AxisTabular,
                modifier = Modifier.padding(start = GooseSpacing.PageEdge + GooseSpacing.S8 + GooseSpacing.S8, bottom = GooseSpacing.S4),
                color = GooseTheme.colors.contentSecondary, maxLines = 1,
            )
        }
    }
}

/** The doses that are not in the row's level, in the core's words, under the level. */
@Composable
private fun ExposureLeftOutLine(line: JournalPage.ExposureLine) {
    line.leftOutText?.let {
        CoreText(
            it, role = GooseType.AxisTabular, modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge),
            color = GooseTheme.colors.contentSecondary,
        )
    }
}

/**
 * The first line of an on-board row, the iPhone's `titleLine`, one line on every row: the compound's dot in its own
 * hue, the name (label role), the route chip, [last] (the compact line's last dose), the amount on board as a compact
 * row value with its unit (or `No curve`) and a chevron. The chip, [last], the amount and the chevron are measured
 * first and never cut; the name takes the width they leave and ends with an ellipsis where it does not fit (the
 * iPhone's `lineLimit(1).layoutPriority(1)` beside `.fixedSize()` parts). The full name stays in the row's spoken line
 * and on the dose page. The amount and the chevron stand on the trailing edge of every row, so the deck's amounts make
 * one column. [tag] tags the name and the amount (`<tag>.name`, `<tag>.amount`).
 */
@Composable
private fun ExposureTitleLine(line: JournalPage.ExposureLine, last: String?, tag: String?, modifier: Modifier = Modifier) {
    val colors = GooseTheme.colors
    val ink = GooseCompoundColors.forCompound(line.id)
    Row(
        modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
        horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(GooseSpacing.S8).background(ink, SpineShapes.Pill))
        // The name and its chip share what the fixed parts leave; the chip is measured first, so the name gives way.
        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8), verticalAlignment = Alignment.CenterVertically) {
            CoreText(
                line.name, role = GooseType.Label,
                modifier = Modifier.weight(1f, fill = false).then(if (tag != null) Modifier.testTag("$tag.name") else Modifier),
                color = colors.contentPrimary, maxLines = 1,
            )
            CoreText(
                line.badge.text, role = GooseType.AxisTabular,
                modifier = Modifier.background(colors.coreRecess, SpineShapes.Pill).padding(horizontal = GooseSpacing.S8),
                color = colors.contentSecondary, maxLines = 1,
            )
        }
        if (last != null) CoreText(last, role = GooseType.AxisTabular, color = colors.contentSecondary, maxLines = 1)
        // The row speaks its own sentence (the amount and unit included), so the numeral's node is not read again.
        Box(Modifier.clearAndSetSemantics {}) {
            val amount = line.level?.parts?.first()
            if (amount != null) {
                GooseNumeral(
                    amount.number, amount.unit, Core14Type.RowValue(compact = true), spoken = "",
                    modifier = if (tag != null) Modifier.testTag("$tag.amount") else Modifier,
                )
            } else {
                CoreText(line.noAmountText, role = GooseType.AxisTabular, color = colors.contentSecondary, maxLines = 1)
            }
        }
        CoreChevron()
    }
}

/**
 * The iPhone's `ViewThatFits` for the compact line, decided once for the whole deck so every compact line has one
 * shape: true when any compact line with a last dose cannot hold its whole name, chip, last dose, amount and chevron on
 * one line [inner] wide (the row's width inside its page-edge padding). The texts are measured in their own roles; the
 * two drawn sizes are counted on the 4 dp grid, rounded up (the numeral's 6 dp value-to-unit gap as 8, [CoreChevron]'s
 * 18 dp box as 20), so the check moves the last dose under the name at most 4 dp before an exact fit would.
 */
@Composable
private fun compactLastGoesUnder(lines: List<JournalPage.ExposureLine>, inner: Dp): Boolean {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    return remember(lines, inner, density) {
        with(density) {
            fun width(text: String, style: TextStyle): Int = measurer.measure(text, style, softWrap = false, maxLines = 1).size.width
            val gap = GooseSpacing.S8.roundToPx()
            lines.any { line ->
                val last = line.lastDoseText
                if (!line.isCompact || last == null) return@any false
                val amount = line.level?.parts?.first()?.let { part ->
                    width(part.number, GooseType.VitalNumber) + (part.unit?.let { gap + width(it, GooseType.UnitMedium) } ?: 0)
                } ?: width(line.noAmountText, GooseType.AxisTabular)
                val oneLine = GooseSpacing.S8.roundToPx() + gap + width(line.name, GooseType.Label) + gap +
                    width(line.badge.text, GooseType.AxisTabular) + GooseSpacing.S16.roundToPx() + gap +
                    width(last, GooseType.AxisTabular) + gap + amount + gap + (GooseSpacing.S16 + GooseSpacing.S4).roundToPx()
                oneLine > inner.roundToPx()
            }
        }
    }
}

/** Each compact on-board line's tag is this, a dot, then the compound id. */
internal const val DOOR2_COMPACT_ENTRY_TAG = "door2_compact_entry"

internal const val ON_BOARD_HEADING = "On board"

/** The exposure deck: optional 3-up featured highlight cards + every compound on board (never clipped). */
@Composable
internal fun JournalExposureDeck(
    lines: List<JournalPage.ExposureLine>,
    tag: String = DOOR2_DECK_TAG,
    onBoardCount: Int = lines.count { it.onBoard },
    focusedCompoundId: String? = null,
    onFocusCompound: ((String) -> Unit)? = null,
    showFeaturedCards: Boolean = false,
    ringedFooterSummary: String? = null,
    omittedFooterCount: Int = 0,
    omittedFooterNames: List<String> = emptyList(),
    onSeeBodyResponse: (() -> Unit)? = null,
    /** `On board`, or `On board at 23:00` when the levels are a past day's. */
    heading: String = ON_BOARD_HEADING,
    /** The line under the rows that names what is too low for one. */
    almostGone: String? = null,
    onOpen: (String) -> Unit,
) {
    if (lines.isEmpty() && almostGone == null) return
    val colors = GooseTheme.colors
    Column(Modifier.fillMaxWidth().testTag(tag), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
        // The count is the core's (`onBoard`), the one Today prints.
        if (onSeeBodyResponse != null) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8), verticalAlignment = Alignment.CenterVertically) {
                    CoreText(heading, role = GooseType.SectionHeading, color = colors.contentPrimary)
                    CoreText("$onBoardCount", role = GooseType.AxisTabular, color = colors.contentSecondary)
                }
                CoreText(
                    "See body response ›",
                    role = GooseType.AxisTabular,
                    color = colors.sigOxygen,
                    modifier = Modifier.clickable(role = Role.Button, onClick = onSeeBodyResponse),
                )
            }
        } else {
            JournalHeading(heading, "$onBoardCount")
        }
        if (showFeaturedCards) {
            val featured = remember(lines) { lines.take(3) }
            if (featured.isNotEmpty()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge),
                    horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                ) {
                    featured.forEach { item ->
                        val ink = GooseCompoundColors.forCompound(item.id)
                        val statusTag = item.badge.routeShort
                        val amount = item.level?.parts?.first()
                        GooseSurface(
                            tier = Tier.Slab,
                            wash = Wash.None,
                            cornerMark = false,
                            modifier = Modifier
                                .weight(1f)
                                .clickable(role = Role.Button) { onOpen(item.id) },
                        ) {
                            Column(
                                Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.S8, vertical = GooseSpacing.S12),
                                verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
                            ) {
                                CoreText(item.name, role = GooseType.Caption, color = ink, maxLines = 1)
                                Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                                    GooseDotMatrixText(
                                        text = amount?.number ?: GooseFormatter.noValue,
                                        style = GooseType.CardTitle,
                                        color = colors.contentPrimary,
                                        unitForSemantics = amount?.unit,
                                        semanticText = item.spoken,
                                    )
                                    amount?.unit?.let { unit ->
                                        CoreText(unit, role = GooseType.Caption, color = colors.coreInkTertiary, maxLines = 1)
                                    }
                                }
                                val peak = if (item.meterShare != null) 1.0 else item.meterPeak
                                val lvl = item.meterShare ?: item.meterValue
                                if (peak != null && peak > 0 && lvl != null && lvl > 0) {
                                    GooseMeter(
                                        MeterSpec(
                                            MeterSpec.Mode.Led,
                                            listOf(lvl),
                                            0.0..peak,
                                            Signal.Neutral,
                                            "${item.name} level",
                                            pips = 12,
                                            colorOverride = ink,
                                        ),
                                    )
                                }
                                CoreText(statusTag, role = GooseType.DiagnosticsMono, color = colors.coreInkTertiary, maxLines = 1)
                            }
                        }
                    }
                }
            }
        }
        if (!ringedFooterSummary.isNullOrBlank()) {
            GooseSurface(tier = Tier.Slab, wash = Wash.Active(Signal.Sema), cornerMark = false, modifier = pageInset) {
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.S12, vertical = GooseSpacing.S8),
                    verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
                ) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(
                            Modifier.weight(1f),
                            horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(Modifier.size(GooseSpacing.S8).background(colors.sigSema, SpineShapes.Pill))
                            CoreText(ringedFooterSummary, role = GooseType.TabularSmall, color = colors.contentPrimary, maxLines = 1)
                        }
                        if (omittedFooterCount > 0 && omittedFooterNames.isEmpty()) {
                            CoreText("Omitted ($omittedFooterCount)", role = GooseType.DiagnosticsMono, color = colors.contentSecondary, maxLines = 1)
                        }
                    }
                    if (omittedFooterNames.isNotEmpty()) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CoreText(
                                "Omitted (${omittedFooterNames.size}): ${omittedFooterNames.joinToString(" · ")}",
                                role = GooseType.Caption,
                                color = colors.contentSecondary,
                                modifier = Modifier.weight(1f),
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
        }
        GooseSurface(tier = Tier.Slab, wash = Wash.None, cornerMark = false, modifier = pageInset) {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val lastUnder = compactLastGoesUnder(lines, maxWidth - GooseSpacing.PageEdge - GooseSpacing.PageEdge)
                Column(Modifier.fillMaxWidth()) {
                    lines.forEach { line ->
                        JournalExposureEntry(
                            line = line,
                            lastUnder = lastUnder,
                            focusedCompoundId = focusedCompoundId,
                            onFocusCompound = onFocusCompound,
                            onOpen = onOpen,
                        )
                    }
                }
            }
        }
        almostGone?.let {
            CoreText(
                it, role = GooseType.Caption, color = colors.contentSecondary,
                modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge),
            )
        }
    }
}

/**
 * Door 2's `Now`: the due stack, the composite hero, every compound on the exposure deck and the one-tap route to the
 * body's response in Trends. [onDue] receives the due row's event (take or undo).
 */
internal fun LazyListScope.door2NowItems(
    lines: List<JournalPage.ExposureLine>,
    dueRows: List<DueStackRowSpec>,
    onDue: (Event) -> Unit,
    onOpenCompound: (String) -> Unit,
    onSeeBodyResponse: () -> Unit,
    deckTag: String = DOOR2_DECK_TAG,
    withDeck: Boolean = true,
    onBoardCount: Int = lines.count { it.onBoard },
    focusedCompoundId: String? = null,
    onFocusCompound: ((String) -> Unit)? = null,
    showFeaturedCards: Boolean = false,
    ringedFooterSummary: String? = null,
    omittedFooterCount: Int = 0,
    omittedFooterNames: List<String> = emptyList(),
    onBoardHeading: String = ON_BOARD_HEADING,
    almostGone: String? = null,
) {
    if (dueRows.isNotEmpty()) {
        item(key = "door2_due", contentType = "door2_due") { JournalDueStack(dueRows, send = onDue) }
    }
    if (lines.isNotEmpty() || almostGone != null) {
        if (withDeck) {
            item(key = "door2_deck", contentType = "door2_deck") {
                JournalExposureDeck(
                    lines = lines,
                    tag = deckTag,
                    onBoardCount = onBoardCount,
                    focusedCompoundId = focusedCompoundId,
                    onFocusCompound = onFocusCompound,
                    showFeaturedCards = showFeaturedCards,
                    ringedFooterSummary = ringedFooterSummary,
                    omittedFooterCount = omittedFooterCount,
                    omittedFooterNames = omittedFooterNames,
                    onSeeBodyResponse = if (showFeaturedCards) onSeeBodyResponse else null,
                    heading = onBoardHeading,
                    almostGone = almostGone,
                    onOpen = onOpenCompound,
                )
            }
        }
        item(key = "door2_body_response", contentType = "door2_door") {
            Box(pageInset) {
                GooseRow(
                    RowSpec(RowSpec.Mode.Compact, title = "See body response", subtitle = "Heart rate, HRV and sleep against these doses in Trends",
                        accessory = RowSpec.Accessory.Chevron, action = Action("door2.body_response", "See body response")),
                    leading = {}, trailing = {},
                ) { onSeeBodyResponse() }
            }
        }
    }
}

/**
 * Doses `Now`, the one builder both the live page (`SubstancesScreen`) and the golden-fixture door call, so the two
 * cannot drift. In order: the headline row (`doses_headline`: the bed number, if any, then [headerControls]), the
 * status line ([status], when a write has just landed), Due now, and then either the chart card ([chart], tagged by
 * its caller), the on-board deck and `See body response`, or [emptyState] on a day with nothing to draw.
 */
internal fun LazyListScope.dosesNowItems(
    hero: JournalPage.BedHero?,
    status: String?,
    dueRows: List<DueStackRowSpec>,
    lines: List<JournalPage.ExposureLine>,
    emptyDay: Boolean,
    headerControls: @Composable () -> Unit,
    onDue: (Event) -> Unit,
    chart: @Composable () -> Unit,
    emptyState: @Composable () -> Unit,
    onOpenCompound: (String) -> Unit,
    onSeeBodyResponse: () -> Unit,
    almostGone: String? = null,
    onBoardCount: Int = lines.count { it.onBoard },
    focusedCompoundId: String? = null,
    onFocusCompound: ((String) -> Unit)? = null,
    phosphorSlot: (@Composable () -> Unit)? = null,
    onOpenOverlay: (() -> Unit)? = null,
    onOpenWeek: (() -> Unit)? = null,
    onOpenBiomarkers: (() -> Unit)? = null,
    onOpenRecipes: (() -> Unit)? = null,
    showFeaturedCards: Boolean = false,
    ringedFooterSummary: String? = null,
    omittedFooterCount: Int = 0,
    omittedFooterNames: List<String> = emptyList(),
    onBoardHeading: String = ON_BOARD_HEADING,
) {
    // The first row: the number Today prints at bed (none without an amount at bed), then the controls at the trailing
    // edge, top-aligned so they stand in the same place every day.
    item(key = DOSES_HEADLINE_TAG, contentType = DOSES_HEADLINE_TAG) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = GooseSpacing.TouchTarget).testTag(DOSES_HEADLINE_TAG)
                .padding(horizontal = GooseSpacing.PageEdge),
            horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
            verticalAlignment = Alignment.Top,
        ) {
            if (hero != null) DosesBedHero(hero, Modifier.weight(1f)) else Box(Modifier.weight(1f))
            headerControls()
        }
    }
    status?.let { dosesStatusItem(it) }
    if (emptyDay) {
        if (dueRows.isNotEmpty()) {
            item(key = "door2_due", contentType = "door2_due") { JournalDueStack(dueRows, send = onDue) }
        }
        item(key = "pk_empty_day", contentType = "empty") { emptyState() }
        return
    }
    if (dueRows.isNotEmpty()) {
        item(key = "door2_due", contentType = "door2_due") { JournalDueStack(dueRows, send = onDue) }
    }
    item(key = "pk_major_hero", contentType = "pk_major_hero") {
        if (phosphorSlot != null) Box(Modifier.testTag(DOSES_HERO_TAG)) { phosphorSlot() } else chart()
    }
    val hasQuickNav = onOpenOverlay != null || onOpenWeek != null || onOpenBiomarkers != null || onOpenRecipes != null
    if (hasQuickNav) {
        item(key = "door2_quick_nav", contentType = "door2_quick_nav") {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
                horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
            ) {
                onOpenOverlay?.let { open ->
                    GoosePill(PillSpec(PillSpec.Kind.Glass, listOf(Action("qnav_30_90", "30d-90d")), singleLine = true), Modifier.weight(1f)) { open() }
                }
                onOpenWeek?.let { open ->
                    GoosePill(PillSpec(PillSpec.Kind.Glass, listOf(Action("qnav_week", "Week")), singleLine = true), Modifier.weight(1f)) { open() }
                }
                onOpenBiomarkers?.let { open ->
                    GoosePill(PillSpec(PillSpec.Kind.Glass, listOf(Action("qnav_biomarkers", "Biomarkers")), singleLine = true), Modifier.weight(1f)) { open() }
                }
                onOpenRecipes?.let { open ->
                    GoosePill(PillSpec(PillSpec.Kind.Glass, listOf(Action("qnav_recipes", "Recipes")), singleLine = true), Modifier.weight(1f)) { open() }
                }
            }
        }
    }
    door2NowItems(
        lines = lines,
        dueRows = emptyList(),
        onDue = {},
        onOpenCompound = onOpenCompound,
        onSeeBodyResponse = onSeeBodyResponse,
        deckTag = DOSES_CLEARANCE_ROW_TAG,
        withDeck = true,
        onBoardCount = onBoardCount,
        almostGone = almostGone,
        focusedCompoundId = focusedCompoundId,
        onFocusCompound = onFocusCompound,
        showFeaturedCards = showFeaturedCards,
        ringedFooterSummary = ringedFooterSummary,
        omittedFooterCount = omittedFooterCount,
        omittedFooterNames = omittedFooterNames,
        onBoardHeading = onBoardHeading,
    )
}

/** The line a just-landed write leaves at the top of the page (`Logged Caffeine · 95 mg`). */
internal fun LazyListScope.dosesStatusItem(message: String) {
    item(key = "pk_confirm_msg", contentType = "status") {
        Box(Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4)) {
            GooseState(StateSpec(StateSpec.Kind.StatusBanner, message, status = StateSpec.Status.Syncing), send = {})
        }
    }
}

/**
 * The controls at the trailing end of Doses' first row and of the `Programs` heading: the Settings orb (only where the
 * page has no title bar to carry it) and the compact `Now | Programs` switch, tagged `door2_mode`.
 */
@Composable
internal fun DosesHeaderControls(mode: String, showSettings: Boolean, onSettings: () -> Unit, onMode: (String) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S4), verticalAlignment = Alignment.CenterVertically) {
        if (showSettings) {
            GooseOrb(OrbSpec(OrbSpec.Kind.Action, "•••", Action("more_settings", "Settings")), send = { onSettings() })
        }
        GooseCompactSwitch(DOOR2_MODE_OPTIONS, mode, Modifier.testTag(DOOR2_MODE_TAG), onSelect = onMode)
    }
}

// ------------------------------------------------------------------ Core-21 Phosphor River

/**
 * The compounds the core left out of the plot: the catalogue's full names in the core's order, because the line names only the first
 * two of many. One the core did not name comes last. One the user added is not in the catalogue and keeps its short name.
 */
private fun notInPlotLine(ids: List<String>, choice: CoreBiohack.LevelChoice?): String {
    val order = choice?.notDrawn.orEmpty().map { JournalPage.canonical(it) }
    val ordered = ids.sortedBy { id -> order.indexOf(id).let { if (it < 0) order.size else it } }
    return GooseFormatter.notInPlot(ordered.map { ClinicalCatalog.findByIdOrAlias(it)?.name ?: JournalPage.shortName(it) })
}

/**
 * Dual-mode **GoosePhosphorRiver** card (`Curves` dual-pass v0.2.2 overlay vs `River` stacked compound lanes)
 * showing full pre-truncation channel membership and lazily fetching omitted compounds via
 * `CoreBiohack.channelCurveForBiologicalDay` on tap.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun JournalPhosphorRiverBlock(
    src: JournalPage.JournalSource,
    mode: PhosphorRiverMode,
    onModeChange: (PhosphorRiverMode) -> Unit,
    extraChannels: Map<String, List<Float>>,
    loadingCompoundIds: Set<String>,
    focusedCompoundId: String?,
    onLoadOmitted: (String) -> Unit,
    modifier: Modifier = Modifier,
    pinnedCompoundIds: List<String> = emptyList(),
) {
    val tokens = GooseTheme.tokens
    // What the plot draws is the core's choice; until it has answered there is nothing to say about the rest.
    val asked by produceState<Pair<Boolean, CoreBiohack.LevelChoice?>>(false to null, src, extraChannels, pinnedCompoundIds) {
        value = true to JournalPage.levelChoice(src, extraChannels, pinnedCompoundIds)
    }
    val (answered, choice) = asked
    val spec = remember(src, mode, tokens, extraChannels, focusedCompoundId, choice, GooseCompoundColors.places) {
        JournalPage.phosphorRiverSpec(src, mode, tokens, extraChannels, focusedCompoundId, choice)
    }
    val leftOff = remember(src, extraChannels, focusedCompoundId, choice, answered) {
        if (answered) JournalPage.riverSelection(src, extraChannels, focusedCompoundId, choice).leftOff else emptyList()
    }
    Column(modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            GooseCompactSwitch(
                options = listOf(Action("OVERLAY", "Curves"), Action("STACKED", "River")),
                selectedId = if (mode == PhosphorRiverMode.Overlay) "OVERLAY" else "STACKED",
                onSelect = { id -> onModeChange(if (id == "STACKED") PhosphorRiverMode.StackedLanes else PhosphorRiverMode.Overlay) },
            )
        }
        if (spec != null) {
            GoosePhosphorRiver(spec)
        } else if (answered) {
            val failed = choice == null && src.dayCore != null
            GooseState(StateSpec(StateSpec.Kind.Empty, if (failed) GooseMissing.NotLoaded.text else "No modelled curve on this day"), send = {})
        }
        if (leftOff.isNotEmpty()) {
            leftOff.groupBy { it.reason }.forEach { (reason, group) ->
                CoreText(
                    if (reason == JournalPage.NOT_IN_PLOT) {
                        notInPlotLine(group.map { it.compoundId }, choice)
                    } else {
                        "Omitted, $reason (${group.size}): ${group.joinToString(" · ") { JournalPage.shortName(it.compoundId) }}"
                    },
                    role = GooseType.Caption,
                    color = tokens.contentSecondary,
                )
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
            ) {
                leftOff.filter { it.reason != JournalPage.NO_LEVEL }.map { it.compoundId }.forEach { cid ->
                    val loading = cid in loadingCompoundIds
                    val shortLabel = JournalPage.shortName(cid)
                    val label = if (loading) "Loading $shortLabel…" else "+ $shortLabel"
                    val chipDot = GooseCompoundColors.forCompound(cid, tokens)
                    GooseSurface(tier = Tier.Slab, wash = Wash.None, cornerMark = false) {
                        Row(
                            modifier = Modifier
                                .clickable(enabled = !loading, role = Role.Button) { if (!loading) onLoadOmitted(cid) }
                                .padding(horizontal = GooseSpacing.S12, vertical = GooseSpacing.S4),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
                        ) {
                            Box(Modifier.size(GooseSpacing.S8).background(chipDot, SpineShapes.Pill))
                            CoreText(label, role = GooseType.AxisTabular, color = if (loading) tokens.contentTertiary else tokens.contentPrimary, maxLines = 1)
                        }
                    }
                }
            }
        }
    }
}

// ------------------------------------------------------------------ Programs

/**
 * The `Programs` heading. With [end] (Doses' `Now | Programs` switch) it is drawn whatever the count, so the switch
 * never leaves its place; [count] null prints no count.
 */
internal fun LazyListScope.door2ProgramsHeading(count: Int?, end: (@Composable () -> Unit)? = null) {
    item(key = "door2_programs_heading", contentType = "door2_heading") { JournalHeading("Programs", count?.let { "$it" }, end) }
}

/**
 * Door 2's `Programs`: every program card, then the doors to the studio, the vial bench and the 90-day calendar.
 * [headingEnd] is drawn at the trailing end of the `Programs` heading, which is then drawn even with no program.
 */
internal fun LazyListScope.door2ProgramItems(
    cards: List<ProgramCardSpec>,
    headingEnd: (@Composable () -> Unit)? = null,
    onOpenProgram: (String) -> Unit,
    onOpenStudio: () -> Unit,
    onOpenVialBench: () -> Unit,
    onOpenCalendar: () -> Unit,
    horizonSpec: ProgramHorizonSpec? = null,
    adherenceSpec: AdherenceHeatmapSpec? = null,
    vialSummary: Pair<String, String>? = null,
    vialDrawBadge: String? = null,
    expiredAlertSummary: String? = null,
    onOpenExpiredLot: (() -> Unit)? = null,
    recipeSummary: String? = null,
    onOpenRecipes: (() -> Unit)? = null,
    programHeroReadout: String? = null,
    ratioPillLabel: String? = null,
    cadenceLabel: String? = null,
    stepNote: String? = null,
) {
    if (headingEnd != null) door2ProgramsHeading(cards.size.takeIf { it > 0 }, headingEnd)
    if (cards.isEmpty()) {
        item(key = "door2_programs_empty", contentType = "empty") {
            Box(pageInset) {
                GooseState(StateSpec(StateSpec.Kind.Empty, "No programs yet. A daily stack, a titration, a cycle or a trial starts in Program Studio.",
                    Action("door2.studio", "Open Program Studio"))) { onOpenStudio() }
            }
        }
    } else {
        if (headingEnd == null) door2ProgramsHeading(cards.size)
        val primaryCard = cards.first()
        item(key = "door2_program_hero_${primaryCard.id}", contentType = "door2_program_hero") {
            val colors = GooseTheme.colors
            GooseSurface(tier = Tier.Instrument, wash = Wash.Hero(Signal.Sema), cornerMark = false, modifier = pageInset) {
                Column(
                    Modifier.fillMaxWidth().padding(GooseSpacing.S16),
                    verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
                ) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.Top,
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                            CoreText(
                                "PROGRAM · ${primaryCard.kind.spoken.uppercase()}",
                                role = GooseType.DiagnosticsMono,
                                color = colors.sigSema,
                            )
                            CoreText(
                                primaryCard.title,
                                role = GooseType.SectionHeading,
                                color = colors.contentPrimary,
                                weight = FontWeight.SemiBold,
                            )
                        }
                        Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                            GooseDotMatrixText(
                                text = programHeroReadout ?: primaryCard.adherencePercent?.let { "$it%" } ?: "—",
                                style = GooseType.CaptureReadout,
                                color = colors.contentPrimary,
                                semanticText = "${primaryCard.title} adherence",
                            )
                            CoreText(
                                primaryCard.phase.ifBlank { primaryCard.kind.spoken },
                                role = GooseType.DiagnosticsMono,
                                color = colors.sigSema,
                            )
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                        GoosePill(
                            PillSpec(
                                PillSpec.Kind.Chip,
                                listOf(Action("prog_mode", "Dose-aligned", selected = true, enabled = false)),
                                dot = Signal.Sema,
                                singleLine = true,
                            ),
                        ) {}
                        if (!cadenceLabel.isNullOrBlank()) {
                            GoosePill(
                                PillSpec(
                                    PillSpec.Kind.Chip,
                                    listOf(Action("prog_cadence", cadenceLabel, enabled = false)),
                                    singleLine = true,
                                ),
                            ) {}
                        }
                        if (!ratioPillLabel.isNullOrBlank()) {
                            GoosePill(
                                PillSpec(
                                    PillSpec.Kind.Chip,
                                    listOf(Action("prog_ratio", ratioPillLabel, enabled = false)),
                                    singleLine = true,
                                ),
                            ) {}
                        }
                    }
                    if (horizonSpec != null) {
                        GooseProgramHorizon(horizonSpec)
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CoreText(
                            "Solid = actual · Dashed = expected",
                            role = GooseType.Caption,
                            color = colors.contentSecondary,
                            modifier = Modifier.weight(1f),
                        )
                        GoosePill(
                            PillSpec(PillSpec.Kind.Glass, listOf(Action("inspect_prog", "Inspect ›")), singleLine = true),
                        ) { onOpenProgram(primaryCard.id) }
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CoreText(stepNote ?: "Advances on confirmed doses", role = GooseType.Caption, color = colors.coreInkTertiary)
                        GoosePill(
                            PillSpec(PillSpec.Kind.Glass, listOf(Action("open_studio_btn", "Program Studio")), singleLine = true),
                        ) { onOpenStudio() }
                    }
                }
            }
        }
        // An id is a program's or a schedule's own, and one of each can have the same. The place keeps their keys apart.
        cards.drop(1).forEachIndexed { place, card ->
            item(key = "door2_program_${place}_${card.id}", contentType = "door2_program") {
                Box(pageInset) { ProgramCard(card) { onOpenProgram(card.id) } }
            }
        }
    }
    item(key = "door2_vial_alerts", contentType = "door2_vial_alerts") {
        val colors = GooseTheme.colors
        GooseSurface(tier = Tier.Slab, wash = Wash.None, cornerMark = false, modifier = pageInset) {
            Column(Modifier.fillMaxWidth()) {
                GooseRow(
                    RowSpec(
                        RowSpec.Mode.Standard,
                        title = vialSummary?.first ?: "Vial Bench",
                        subtitle = vialSummary?.second ?: "Concentration, U-100 draw, doses left and use-by",
                        accessory = RowSpec.Accessory.Value(vialDrawBadge?.let { "$it ›" } ?: "Open ›"),
                        action = Action("door2.vials", "Vial Bench"),
                        accent = SeriesTint(Signal.Caffeine),
                    ),
                    leading = {}, trailing = {},
                ) { onOpenVialBench() }
                if (!expiredAlertSummary.isNullOrBlank()) {
                    GooseRow(
                        RowSpec(
                            RowSpec.Mode.Standard,
                            title = "Expired lot alert",
                            subtitle = expiredAlertSummary,
                            accessory = RowSpec.Accessory.Value("Review ›"),
                            action = Action("door2.expired_lot", "Expired lot alert"),
                            accent = SeriesTint(Signal.Danger),
                        ),
                        leading = {}, trailing = {},
                    ) { (onOpenExpiredLot ?: onOpenVialBench)() }
                }
            }
        }
    }
    if (adherenceSpec != null) {
        item(key = "door2_program_heatmap", contentType = "door2_program_heatmap") {
            val colors = GooseTheme.colors
            GooseSurface(tier = Tier.Slab, wash = Wash.None, cornerMark = false, modifier = pageInset) {
                Column(
                    Modifier.fillMaxWidth().padding(GooseSpacing.S12),
                    verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                ) {
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                        CoreText("90D CADENCE · 9-STATE ADHERENCE", role = GooseType.DiagnosticsMono, color = colors.coreInkTertiary, maxLines = 1)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            CoreText("Adherence · 90 days", role = GooseType.CardTitle, color = colors.contentPrimary, weight = FontWeight.SemiBold, maxLines = 1)
                            CoreText("${adherenceSpec.cells.size} days", role = GooseType.DiagnosticsMono, color = colors.coreInkTertiary, maxLines = 1)
                        }
                    }
                    GooseAdherenceHeatmap(adherenceSpec) { onOpenCalendar() }
                }
            }
        }
    }
    item(key = "door2_program_recipes", contentType = "door2_recipes") {
        GooseSurface(tier = Tier.Slab, wash = Wash.None, cornerMark = false, modifier = pageInset) {
            GooseRow(
                RowSpec(
                    RowSpec.Mode.Standard,
                    title = "Stack recipes",
                    subtitle = recipeSummary ?: "No saved recipes",
                    accessory = if (recipeSummary != null) RowSpec.Accessory.Value("Saved") else RowSpec.Accessory.Chevron,
                    action = Action("door2.recipes", "Stack recipes"),
                ),
                leading = {}, trailing = {},
            ) { onOpenRecipes?.invoke() }
        }
    }
    if (horizonSpec == null && adherenceSpec == null) {
        item(key = "door2_program_doors", contentType = "door2_doors") {
            GooseSurface(tier = Tier.Slab, wash = Wash.None, cornerMark = false, modifier = pageInset) {
                Column(Modifier.fillMaxWidth()) {
                    listOf(
                        Triple("door2.studio", "Program Studio", "Daily stack, titration, on/off cycle or N-of-1 trial") to onOpenStudio,
                        Triple("door2.vials", "Vial Bench", "Concentration, U-100 draw, doses left and use-by") to onOpenVialBench,
                        Triple("door2.calendar", "Adherence calendar", "90 days of taken, partial, missed and planned") to onOpenCalendar,
                    ).forEach { (row, open) ->
                        GooseRow(
                            RowSpec(RowSpec.Mode.Compact, title = row.second, subtitle = row.third, accessory = RowSpec.Accessory.Chevron, action = Action(row.first, row.second)),
                            leading = {}, trailing = {},
                        ) { open() }
                    }
                }
            }
        }
    }
}

/** A program's `vs 14d Baseline` rollup, one line each, `Calibrating x/14` where the Core abstained. */
@Composable
internal fun JournalRollupList(lines: List<JournalPage.RollupLine>, modifier: Modifier = Modifier) {
    val system = UnitPrefs.system(LocalContext.current)
    GooseSurface(tier = Tier.Slab, wash = Wash.None, cornerMark = false, modifier = modifier.then(pageInset)) {
        Column(Modifier.fillMaxWidth().padding(vertical = GooseSpacing.S8)) {
            CoreText(
                "vs 14d Baseline", role = GooseType.Caption, modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge),
                color = GooseTheme.colors.coreMeta,
            )
            lines.forEach { line ->
                GooseRow(RowSpec(RowSpec.Mode.Compact, title = line.title, accessory = RowSpec.Accessory.Value(line.shown(system))), leading = {}, trailing = {}) {}
            }
        }
    }
}

// ------------------------------------------------------------------ Vial Bench

/** Every scored lot: mass and volume printed apart, the draw in tabular U-100 units, flags named in words. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun JournalVialBench(vials: List<JournalPage.VialLine>, modifier: Modifier = Modifier, onReconstitute: () -> Unit) {
    val colors = GooseTheme.colors
    Column(modifier.fillMaxWidth().testTag(DOOR2_VIAL_BENCH_TAG), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
        JournalHeading("Vial Bench", "${vials.size}")
        if (vials.isEmpty()) {
            Box(pageInset) {
                GooseState(StateSpec(StateSpec.Kind.Empty, "Vials", Action("door2.reconstitute", "Reconstitute a vial"), emptyHint = "No vials")) { onReconstitute() }
            }
            return
        }
        vials.forEach { vial ->
            GooseSurface(tier = Tier.Slab, wash = Wash.None, cornerMark = false, modifier = pageInset) {
                Column(
                    Modifier.fillMaxWidth().padding(GooseSpacing.S12).clearAndSetSemantics { contentDescription = vial.spoken },
                    verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
                ) {
                    CoreText(vial.title, role = GooseType.CardTitle, color = colors.contentPrimary, weight = FontWeight.SemiBold, maxLines = 2)
                    CoreText(listOfNotNull(vial.concentration, vial.draw).joinToString(" · "), role = GooseType.TabularSmall, color = colors.contentPrimary)
                    CoreText(listOfNotNull(vial.remaining, vial.dosesLeft).joinToString(" · "), role = GooseType.TabularSmall, color = colors.contentSecondary)
                    val dates = listOfNotNull(vial.runsOut, vial.useBy)
                    if (dates.isNotEmpty()) CoreText(dates.joinToString(" · "), role = GooseType.AxisTabular, color = colors.coreMeta)
                    if (vial.flags.isNotEmpty()) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                            vial.flags.forEach { flag ->
                                GoosePill(PillSpec(PillSpec.Kind.Chip, listOf(Action("door2.flag.${vial.id}.$flag", flag, enabled = false)), dot = Signal.Warning)) {}
                            }
                        }
                    }
                }
            }
        }
        Box(pageInset) {
            GoosePill(PillSpec(PillSpec.Kind.Glass, listOf(Action("door2.reconstitute", "Reconstitute a vial")))) { onReconstitute() }
        }
    }
}

// ------------------------------------------------------------------ Adherence calendar

/**
 * The 90-day adherence grid with its summary and the selected day's drawer (`View dose`, `Log missed`, `Jump to day`).
 * [grid] null means nothing was ever due: a calm line, not an empty matrix. Renders via Core-21 [GooseAdherenceHeatmap]
 * (`7×13`, 9 states) when calendar days are available.
 */
@Composable
internal fun JournalAdherenceCalendar(
    src: JournalPage.JournalSource,
    grid: AdherenceGridSpec?,
    selected: LocalDate?,
    onSelectDay: (LocalDate) -> Unit,
    onLogMissed: (LocalDate) -> Unit,
    onJumpToDay: (LocalDate) -> Unit,
    modifier: Modifier = Modifier,
    restoredDays: Set<String> = emptySet(),
    gapDays: Set<String> = emptySet(),
    wash: Wash = Wash.Active(Signal.Sema),
    selectedDayTitle: String? = null,
    selectedStatusLabel: String? = null,
    priorSlotLabel: String? = null,
    onOpenLoggedDoses: (() -> Unit)? = null,
    provenanceFields: List<Pair<String, String>>? = null,
    confirmedOverrideLabel: String? = null,
) {
    val colors = GooseTheme.colors
    val summary = src.adherence
    val heatmapBundle = remember(summary, restoredDays, gapDays, selected) {
        JournalPage.adherenceHeatmapSpec(
            summary = summary,
            restoredDays = restoredDays,
            gapDays = gapDays,
            selectedDay = selected,
            fillWidth = true,
        )
    }
    Column(modifier.fillMaxWidth().testTag(DOOR2_ADHERENCE_TAG), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
        if (summary == null) {
            Box(pageInset) {
                GooseState(
                    StateSpec(
                        kind = StateSpec.Kind.StatusBanner,
                        message = "Adherence",
                        status = StateSpec.Status.Calibration,
                        calibration = CalibrationProgressSpec(0, 14, isMet = false, labelKind = CalibrationLabelKind.ProgramBaselineDays),
                    ),
                ) {}
            }
            return
        }
        GooseSurface(tier = Tier.Slab, wash = wash, cornerMark = false, modifier = pageInset) {
            Column(Modifier.fillMaxWidth().padding(GooseSpacing.S12), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                val pct = { v: Double? -> v?.let { "${JournalFormat.number(it, 0)}%" } ?: "—" }
                val rangeHeader = remember(summary.fromDayIso, summary.toDayIso) {
                    val from = runCatching { JournalFormat.monthDay(LocalDate.parse(summary.fromDayIso)).uppercase() }.getOrNull()
                    val to = runCatching { JournalFormat.monthDay(LocalDate.parse(summary.toDayIso)).uppercase() }.getOrNull()
                    if (from != null && to != null) "$from – $to · 7 × 13 GRID" else "90D · 7 × 13 GRID"
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                        CoreText(rangeHeader, role = GooseType.DiagnosticsMono, color = colors.coreInkTertiary)
                        CoreText(
                            confirmedOverrideLabel ?: "${JournalPage.takenCount(summary)} / ${summary.totalDueItems} confirmed · ${gapDays.size} strap gaps",
                            role = GooseType.TabularSmall, color = colors.contentPrimary,
                        )
                    }
                    selected?.let {
                        CoreText(JournalFormat.monthDay(it).uppercase(), role = GooseType.DiagnosticsMono, color = colors.sigSema)
                    }
                }
                CoreText(
                    "7d ${pct(summary.adherence7dPct)} · 28d ${pct(summary.adherence28dPct)}",
                    role = GooseType.AxisTabular, color = colors.contentSecondary,
                )
                when {
                    heatmapBundle != null -> {
                        val (heatmapSpec, dates) = heatmapBundle
                        GooseAdherenceHeatmap(heatmapSpec) { idx ->
                            dates.getOrNull(idx)?.let(onSelectDay)
                        }
                    }
                    grid != null -> AdherenceGrid(grid, onDayClick = onSelectDay)
                    else -> CoreText("Nothing scheduled", role = GooseType.TabularSmall, color = colors.coreMeta)
                }
            }
        }
        selected?.let { day ->
            val drawer = JournalPage.dayDrawer(src, day)
            GooseSurface(tier = Tier.Elevated, wash = wash, cornerMark = false, modifier = pageInset) {
                Column(Modifier.fillMaxWidth().padding(GooseSpacing.S12), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                    Box(
                        Modifier.fillMaxWidth(),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(Modifier.size(width = GooseSpacing.S32, height = 4.dp).background(colors.contentPrimary.copy(alpha = 0.28f), SpineShapes.Pill))
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                            CoreText("SELECTED · ${JournalFormat.monthDay(day).uppercase()}", role = GooseType.DiagnosticsMono, color = colors.sigSema)
                            CoreText(
                                selectedDayTitle ?: drawer.title,
                                role = GooseType.CardTitle,
                                color = colors.contentPrimary,
                                weight = FontWeight.SemiBold,
                            )
                        }
                        if (!selectedStatusLabel.isNullOrBlank()) {
                            GoosePill(
                                PillSpec(
                                    PillSpec.Kind.Chip,
                                    listOf(Action("cal_status_chip", selectedStatusLabel, selected = true, enabled = false)),
                                    dot = Signal.Sema,
                                    singleLine = true,
                                ),
                            ) {}
                        }
                    }
                    GooseSurface(tier = Tier.GraphCanvas, wash = Wash.None, cornerMark = false, modifier = Modifier.fillMaxWidth()) {
                        val displayLines = provenanceFields ?: drawer.lines
                        Column(Modifier.fillMaxWidth().padding(GooseSpacing.S12), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                            displayLines.chunked(2).forEach { pair ->
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
                                    pair.forEach { (k, v) ->
                                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                                            CoreText(k.uppercase(), role = GooseType.DiagnosticsMono, color = colors.coreInkTertiary, maxLines = 1)
                                            CoreText(v, role = GooseType.TabularSmall, color = colors.contentPrimary, weight = FontWeight.SemiBold, maxLines = 1)
                                        }
                                    }
                                    if (pair.size == 1) Box(Modifier.weight(1f))
                                }
                            }
                            // A line of its own, so that it wraps and is never cut.
                            drawer.byHand?.let { CoreText(it, role = GooseType.Caption, color = colors.contentPrimary) }
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                        if (!drawer.isFuture) {
                            GoosePill(
                                PillSpec(PillSpec.Kind.Primary, listOf(Action("door2.log_missed", "Log ${JournalFormat.monthDay(day)}")), singleLine = true),
                                Modifier.weight(1f),
                            ) { onLogMissed(day) }
                        }
                        GoosePill(
                            PillSpec(PillSpec.Kind.Glass, listOf(Action("door2.jump", "Jump to day")), singleLine = true),
                            Modifier.weight(1f),
                        ) { (onOpenLoggedDoses ?: { onJumpToDay(day) })() }
                    }
                }
            }
        }
        if (!priorSlotLabel.isNullOrBlank()) {
            GooseSurface(tier = Tier.Slab, wash = Wash.None, cornerMark = false, modifier = pageInset) {
                GooseRow(
                    RowSpec(RowSpec.Mode.Compact, title = priorSlotLabel, accessory = RowSpec.Accessory.Value("COMPLETE")),
                    leading = {}, trailing = {},
                ) {}
            }
        }
    }
}
