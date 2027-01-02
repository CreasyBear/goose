package com.noop.ui.biohack

import com.noop.ui.designsystem.GooseCompoundColors
import com.noop.ui.designsystem.compositeReading
import com.noop.ui.designsystem.ground
import com.noop.ui.designsystem.rememberGooseDateFormats

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.style.TextOverflow
import com.noop.ui.designsystem.Action
import com.noop.ui.designsystem.Event
import com.noop.ui.designsystem.GooseCompactSwitch
import com.noop.ui.designsystem.GooseFittedDotMatrixNumeral
import com.noop.ui.designsystem.GoosePill
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseSurface
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.PillSpec
import com.noop.ui.designsystem.Tier
import com.noop.ui.designsystem.Wash
import com.noop.ui.journal.JournalPage
import java.time.LocalDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal const val DOSES_HERO_TAG = "doses_hero"
internal const val DOSES_BED_HERO_TAG = "doses_bed_hero"
internal const val DOSES_CLEARANCE_ROW_TAG = "doses_clearance_row"

/** The chart card's range switch; each segment carries its range's id, the iPhone's identifier (`doses.span.*`). */
internal const val DOSES_SPAN_TAG = "doses.span"

/** The chart card's scrub reading, in its header while a scrub is live. */
internal const val DOSES_READING_TAG = "doses.reading"

/**
 * The chart card: `Today | 7 d` (on a past day `24 h | 7 d`) at the trailing end of its header, and the selected
 * range's composite ([DosesLoadPlot]). The header's words are the range's caption, or while a reading is shown the
 * reading: the time (the phone's clock, as the plot's callout prints it) and each line's level in its own unit. Under the plot, the compound [chips] (a tap
 * isolates one compound in both ranges, a second tap brings every compound back) and the `Meals ·` line ([meals]).
 * A one-compound lane names its compound in its ink, lifted to read on the card. The card itself has no tint: a tint is one
 * compound's colour over all of them.
 * With no curve in the chosen range the header says so and the switch stays.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DosesActiveLoad(
    src: JournalPage.JournalSource,
    day: LocalDate,
    past: Boolean,
    range: JournalPage.LoadRange,
    onRange: (JournalPage.LoadRange) -> Unit,
    chips: List<Pair<String, String>>,
    selectedCompoundIds: Set<String>,
    onToggleCompound: (String) -> Unit,
    meals: List<String>,
    focusedCompoundId: String? = null,
) {
    val tokens = GooseTheme.tokens
    // 24-hour instrument clock (`HH:mm`), matching Today, the plot's callout, and iPhone.
    val dates = rememberGooseDateFormats()
    var scrubEpochMs by remember(day, range) { mutableStateOf<Long?>(null) }
    val resolvedFocus = focusedCompoundId ?: selectedCompoundIds.singleOrNull()
    val focused = remember(src, selectedCompoundIds, resolvedFocus) {
        if (resolvedFocus != null) src else JournalPage.focus(src, selectedCompoundIds)
    }
    val grounds = remember(tokens) { listOf(tokens.ground(Tier.Instrument)) }
    val plot = remember(focused, range, tokens, resolvedFocus, GooseCompoundColors.places) {
        when (range) {
            JournalPage.LoadRange.Today -> JournalPage.todayLoad(focused, tokens, grounds, resolvedFocus)
            JournalPage.LoadRange.Week -> JournalPage.weekLoad(focused, tokens, resolvedFocus)
        }
    }
    GooseSurface(
        tier = Tier.Instrument,
        wash = Wash.None,
        cornerMark = true,
        modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8)
            .testTag(DOSES_HERO_TAG),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(GooseSpacing.S16),
            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // The reading is whole and grows the header while a scrub is live: the plot's callout reads one line a
                // lane and is cut at the plot's width, so the header is the one place every level above zero is read.
                // The plot's own reading, its time by the phone's clock: the header and the plot's callout are one string
                // (the `7 d` header names the day, as its callout and the iPhone's do), with the iPhone's clauses.
                val reading = scrubEpochMs?.let { ms ->
                    plot?.let { p -> compositeReading(p.spec, ms, clock = { at -> dates.time(at / 1_000L, src.zone) }) }
                }
                if (reading != null) {
                    Text(
                        reading,
                        Modifier.weight(1f).testTag(DOSES_READING_TAG),
                        style = GooseType.AxisTabular.copy(color = tokens.contentPrimary),
                    )
                } else {
                    Text(
                        plot?.caption ?: if (range == JournalPage.LoadRange.Today) "No modelled curve on this day" else "No modelled curve in these 7 days",
                        Modifier.weight(1f),
                        style = GooseType.Caption.copy(color = tokens.contentTertiary),
                    )
                }
                GooseCompactSwitch(
                    options = JournalPage.LoadRange.entries.map { Action(it.id, it.title(past)) },
                    selectedId = range.id,
                    modifier = Modifier.testTag(DOSES_SPAN_TAG),
                    onSelect = { id -> JournalPage.LoadRange.of(id)?.let(onRange) },
                )
            }
            plot?.let { p ->
                DosesLoadPlot(p, cursor = scrubEpochMs, send = { ev ->
                    if (ev.command is Event.Command.Scrub) scrubEpochMs = ev.command.epochMs
                })
            }
            if (chips.isNotEmpty()) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                    verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
                ) {
                    chips.forEach { (id, label) ->
                        val isSelected = if (resolvedFocus != null) {
                            JournalPage.canonical(id) == JournalPage.canonical(resolvedFocus)
                        } else {
                            selectedCompoundIds.isEmpty() || id in selectedCompoundIds
                        }
                        GoosePill(
                            model = PillSpec(
                                kind = PillSpec.Kind.Chip,
                                actions = listOf(Action(id, label, selected = isSelected)),
                                dotColor = GooseCompoundColors.forCompound(id),
                            ),
                            send = { onToggleCompound(id) },
                        )
                    }
                }
            }
            if (meals.isNotEmpty()) {
                Text("Meals · ${meals.joinToString(" · ")}", style = GooseType.Caption.copy(color = tokens.contentTertiary))
            }
        }
    }
}

/**
 * `Caffeine at bed · 23:00`, then the amount in the dot-matrix numeral with `mg est.`: the number Today's dial prints on
 * its on-board line ([JournalPage.bedHero]). It leads Doses `Now`'s first row, and is drawn only when there is an amount
 * at bed, so never a zero.
 */
@Composable
internal fun DosesBedHero(hero: JournalPage.BedHero, modifier: Modifier = Modifier) {
    val tokens = GooseTheme.tokens
    // TalkBack reads the hero as one sentence, its own (`Caffeine at bed, 23:00: 48 mg, estimated`).
    // The tag is set inside the one semantics block the hero keeps: a `testTag` after `clearAndSetSemantics` is cleared
    // with everything else under it, so the hero was unreachable by its tag (gate 2's triage).
    Column(modifier.clearAndSetSemantics { contentDescription = hero.spoken; testTag = DOSES_BED_HERO_TAG }) {
        // The caption wraps at a word and the clock is never cut: the clock is a measurement. Beside `•••` and the
        // switch at 360 dp it takes one or two lines up to font scale 1.3 (`Caffeine at` / `bed · 23:00`) and three at
        // 2.0 (`Caffeine` / `at bed ·` / `23:00`). It is an axis reading (Inter 500, tabular figures), as the iPhone's
        // `DosesBedHeroView` prints it.
        Text(hero.caption, style = GooseType.AxisTabular.copy(color = tokens.contentSecondary), maxLines = 3, overflow = TextOverflow.Ellipsis)
        GooseFittedDotMatrixNumeral(
            value = hero.amount,
            unit = "${hero.unit} est.",
            sizeSp = 46,
            spoken = "${hero.amount} ${hero.unit}, estimated",
        )
    }
}

@Composable
internal fun SubstancesUndoFooter(
    receipt: UndoableCommitReceipt,
    onUndone: () -> Unit,
    onExpired: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var undoing by remember(receipt.receiptId) { mutableStateOf(false) }
    Box(modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8)) {
        IntakeUndoHost(
            receipt = receipt,
            undoInFlight = undoing,
            onUndo = {
                if (undoing) return@IntakeUndoHost
                undoing = true
                scope.launch {
                    val outcome = try {
                        if (receipt.needsFinish) receipt.finish() else receipt.undo(enforceWindow = false)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Exception) {
                        null
                    }
                    if (outcome is IntakeUndoResult.Undone || outcome is IntakeUndoResult.Recovered) {
                        onUndone()
                    } else if (outcome !is IntakeUndoResult.Failed) {
                        onExpired()
                    }
                    undoing = false
                }
            },
            onExpired = onExpired,
        )
    }
}
