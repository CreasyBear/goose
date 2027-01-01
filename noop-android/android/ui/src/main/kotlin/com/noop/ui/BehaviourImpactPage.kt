package com.noop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.noop.readmodel.BehaviourImpactIntent
import com.noop.readmodel.BehaviourImpactRequest
import com.noop.readmodel.BehaviourImpactState
import com.noop.readmodel.PageAction
import com.noop.ui.designsystem.GooseDotMatrixText
import com.noop.ui.designsystem.GooseMeter
import com.noop.ui.designsystem.GooseRadius
import com.noop.ui.designsystem.GooseShapes
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.MeterSpec
import com.noop.ui.designsystem.Signal
import com.noop.ui.designsystem.components.GooseText
import com.noop.ui.designsystem.components.isLargerThanTwoSteps
import java.util.Locale

private const val REQUIRED_NIGHTS_PER_ARM = BehaviourImpactRequest.NIGHTS_PER_ARM

/**
 * Design B Behaviour Impact detail renderer (`DC-P3FBW-184`, Screen Row 51).
 *
 * Strictly distinguishes unavailable/stale reads from building cohorts (`< 10` per arm) and ranked
 * comparisons (`>= 10` per arm). Never fabricates effect sizes or intervals below 10 nights per arm,
 * and launches prefilled Trial setup via [PageAction.start] without silently activating a trial.
 */
@Composable
public fun BehaviourImpactPage(
    state: BehaviourImpactState,
    send: (BehaviourImpactIntent) -> Unit,
) {
    BehaviourImpactContent(
        state, send,
        Modifier.fillMaxWidth().background(GooseTheme.tokens.page)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = GooseSpacing.PageMargin)
            .padding(top = GooseSpacing.S12, bottom = GooseSpacing.S40),
        standalone = true,
    )
}

/** A lazy page supplies the scrolling viewport, page margins and bottom clearance. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
public fun BehaviourImpactContent(
    state: BehaviourImpactState,
    send: (BehaviourImpactIntent) -> Unit,
    modifier: Modifier = Modifier,
    standalone: Boolean = false,
) {
    val tokens = GooseTheme.tokens
    val sourceValue = state.source
    val effectValue = state.effect
    val lowerBound = state.lower
    val upperBound = state.upper
    val adjustedPValue = state.adjustedP
    val disclosureValue = state.disclosure
    var selectedOutcome by rememberSaveable(state.questionId) {
        mutableStateOf(resolveInitialOutcomeTab(sourceValue))
    }
    var showTimelineView by rememberSaveable(state.questionId) { mutableStateOf(false) }

    fun emit(
        action: PageAction,
        entityId: String? = null,
        selectedEpochSec: Long? = null,
        draftId: String? = null,
        operationId: String? = null,
    ) {
        send(
            BehaviourImpactIntent(
                action = action,
                generation = state.generation,
                dayISO = state.dayISO,
                entityId = entityId,
                selectedEpochSec = selectedEpochSec,
                draftId = draftId,
                operationId = operationId,
            ),
        )
    }

    val isLoading = "loading" in state.missingReasons || sourceValue == "loading"
    val unavailableReason = state.missingReasons.firstOrNull { reason ->
        reason == "unavailable" ||
            reason == "exclusions_unread" ||
            reason == "stale" ||
            reason == "failed" ||
            reason.startsWith("error:")
    }
    val minArm = minOf(state.exposed, state.comparison)
    val isRanked = unavailableReason == null &&
        !isLoading &&
        state.exposed >= REQUIRED_NIGHTS_PER_ARM &&
        state.comparison >= REQUIRED_NIGHTS_PER_ARM &&
        effectValue != null

    val behaviourPhrase = formatBehaviourNounPhrase(state.questionId)
    val outcomeUnitWord = outcomeUnitForTab(selectedOutcome)

    Column(
        modifier = modifier.fillMaxWidth().testTag("journal.impact.page"),
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S24),
    ) {
        // 1. Header (`< Effect of a late meal`)
        if (standalone) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = GooseSpacing.TouchTarget),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
            ) {
                Box(
                    modifier = Modifier
                        .heightIn(min = GooseSpacing.TouchTarget)
                        .clip(GooseShapes.Control)
                        .clickable(role = Role.Button) { emit(PageAction.back) }
                        .semantics { contentDescription = "Back" }
                        .padding(end = GooseSpacing.S8, top = GooseSpacing.S8, bottom = GooseSpacing.S8),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    GooseText(
                        text = "\u2039",
                        role = GooseType.PageTitle,
                        color = tokens.textPrimary,
                    )
                }
                GooseText(
                    text = behaviourImpactTitle(state.questionId),
                    role = GooseType.PageTitle,
                    color = tokens.textPrimary,
                    lines = 1,
                )
            }
        }

        // 2. Biometric Outcome Tabs (`HRV`, `Resting heart rate`, `Recovery`, `Sleep`)
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
        ) {
            BehaviourImpactRequest.outcomes.forEach { (tabTitle, wireOutcome) ->
                val chosen = selectedOutcome == tabTitle
                Box(
                    modifier = Modifier
                        .heightIn(min = GooseSpacing.TouchTarget)
                        .clip(GooseShapes.Control)
                        .background(if (chosen) tokens.surfaceActionPrimary else tokens.raised)
                        .border(
                            GooseSpacing.SurfaceHairlineWidth,
                            if (chosen) tokens.surfaceActionPrimary else tokens.line,
                            GooseShapes.Control,
                        )
                        .selectable(selected = chosen, role = Role.RadioButton) {
                            selectedOutcome = tabTitle
                            emit(PageAction.selectWindow, entityId = wireOutcome)
                        }
                        .padding(horizontal = GooseSpacing.S12, vertical = GooseSpacing.S8),
                    contentAlignment = Alignment.Center,
                ) {
                    GooseText(
                        text = tabTitle,
                        role = GooseType.Choice,
                        color = if (chosen) tokens.contentOnActionPrimary else tokens.textPrimary,
                    )
                }
            }
        }

        // 3. Chart / Comparison Well (`138.dp` building/unavailable well vs ranked readout & CI)
        when {
            isLoading -> {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(138.dp)
                        .clip(RoundedCornerShape(GooseRadius.cardCorner))
                        .background(tokens.raised)
                        .border(GooseSpacing.SurfaceHairlineWidth, tokens.line, RoundedCornerShape(GooseRadius.cardCorner)),
                    contentAlignment = Alignment.Center,
                ) {
                    GooseText(
                        text = "Loading cohort nights\u2026",
                        role = GooseType.Detail,
                        color = tokens.textSecondary,
                    )
                }
            }

            unavailableReason != null -> {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 138.dp)
                        .clip(RoundedCornerShape(GooseRadius.cardCorner))
                        .background(tokens.raised)
                        .border(GooseSpacing.SurfaceHairlineWidth, tokens.line, RoundedCornerShape(GooseRadius.cardCorner))
                        .padding(GooseSpacing.S16),
                    verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
                ) {
                    val message = when (unavailableReason) {
                        "exclusions_unread" -> "Rest and sick nights could not be loaded, so this comparison is withheld."
                        "stale" -> "This selection belongs to an earlier store revision."
                        else -> "Comparison data is currently unavailable."
                    }
                    GooseText("Comparison unavailable", GooseType.RowTitle, color = tokens.textPrimary)
                    GooseText(message, GooseType.Detail, color = tokens.textSecondary)
                    Box(
                        modifier = Modifier
                            .heightIn(min = GooseSpacing.TouchTarget)
                            .clip(GooseShapes.Control)
                            .background(tokens.surfaceActionPrimary)
                            .clickable(role = Role.Button) { emit(PageAction.retry) }
                            .padding(horizontal = GooseSpacing.S16, vertical = GooseSpacing.S8),
                        contentAlignment = Alignment.Center,
                    ) {
                        GooseText("Retry", GooseType.Button, color = tokens.contentOnActionPrimary)
                    }
                }
            }

            !isRanked -> {
                val buildingCopy = if (state.exposed == 0 && state.comparison == 0) {
                    "No nights with an answer yet"
                } else {
                    "Too few nights, $minArm of $REQUIRED_NIGHTS_PER_ARM"
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(138.dp)
                        .clip(RoundedCornerShape(GooseRadius.cardCorner))
                        .background(tokens.raised)
                        .border(GooseSpacing.SurfaceHairlineWidth, tokens.line, RoundedCornerShape(GooseRadius.cardCorner))
                        .testTag("journal.impact.buildingWell"),
                    contentAlignment = Alignment.Center,
                ) {
                    GooseText(
                        text = buildingCopy,
                        role = GooseType.Detail,
                        color = tokens.textSecondary,
                        digits = true,
                    )
                }
            }

            else -> {
                val delta = effectValue ?: 0.0
                val lower = lowerBound
                val upper = upperBound
                val significant = disclosureValue == "verified"
                val formattedDelta = formatSignedOutcomeDelta(delta, outcomeUnitWord)
                val rangeText = if (lower != null && upper != null) {
                    String.format(Locale.US, "Likely range %+.1f to %+.1f %s", lower, upper, outcomeUnitWord).trim()
                } else {
                    "95% interval unavailable"
                }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(GooseRadius.cardCorner))
                        .background(tokens.raised)
                        .border(GooseSpacing.SurfaceHairlineWidth, tokens.line, RoundedCornerShape(GooseRadius.cardCorner))
                        .padding(GooseSpacing.S16)
                        .testTag("journal.impact.rankedWell"),
                    verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
                ) {
                    val verdictTitle = if (significant) "Observed difference" else "No clear difference"
                    val verdictColor = if (significant) tokens.good else tokens.textSecondary
                    val toggleDatesLabel = if (showTimelineView) "Comparison" else "Observed dates"
                    val onToggleDates: () -> Unit = {
                        showTimelineView = !showTimelineView
                        emit(
                            PageAction.compare,
                            draftId = if (showTimelineView) "timeline" else "distribution",
                        )
                    }
                    if (isLargerThanTwoSteps) {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
                        ) {
                            GooseText(
                                text = verdictTitle,
                                role = GooseType.RowTitle,
                                color = verdictColor,
                            )
                            Box(
                                modifier = Modifier
                                    .heightIn(min = GooseSpacing.TouchTarget)
                                    .clip(GooseShapes.Control)
                                    .clickable(role = Role.Button, onClick = onToggleDates)
                                    .padding(end = GooseSpacing.S12, top = GooseSpacing.S8, bottom = GooseSpacing.S8),
                                contentAlignment = Alignment.CenterStart,
                            ) {
                                GooseText(
                                    text = toggleDatesLabel,
                                    role = GooseType.Choice,
                                    color = tokens.contentDoor,
                                )
                            }
                        }
                    } else {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            GooseText(
                                text = verdictTitle,
                                role = GooseType.RowTitle,
                                color = verdictColor,
                            )
                            Box(
                                modifier = Modifier
                                    .heightIn(min = GooseSpacing.TouchTarget)
                                    .clip(GooseShapes.Control)
                                    .clickable(role = Role.Button, onClick = onToggleDates)
                                    .padding(horizontal = GooseSpacing.S12, vertical = GooseSpacing.S8),
                                contentAlignment = Alignment.Center,
                            ) {
                                GooseText(
                                    text = toggleDatesLabel,
                                    role = GooseType.Choice,
                                    color = tokens.contentDoor,
                                )
                            }
                        }
                    }

                    Row(
                        verticalAlignment = Alignment.Bottom,
                        horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                    ) {
                        GooseDotMatrixText(
                            text = String.format(Locale.US, "%+.1f", delta),
                            style = GooseType.Headline,
                            color = tokens.textPrimary,
                            semanticText = formattedDelta,
                        )
                        if (outcomeUnitWord.isNotEmpty()) {
                            GooseText(
                                text = outcomeUnitWord,
                                role = GooseType.FigureUnit,
                                color = tokens.textSecondary,
                                modifier = Modifier.padding(bottom = GooseSpacing.S4),
                            )
                        }
                    }

                    GooseText(
                        text = rangeText,
                        role = GooseType.Body,
                        color = tokens.textSecondary,
                        digits = true,
                    )

                    val spanNorm = if (lower != null && upper != null) {
                        val maxAbs = maxOf(kotlin.math.abs(lower), kotlin.math.abs(upper), 1.0) * 1.25
                        val loFrac = ((lower + maxAbs) / (2.0 * maxAbs)).coerceIn(0.0, 1.0)
                        val hiFrac = ((upper + maxAbs) / (2.0 * maxAbs)).coerceIn(0.0, 1.0)
                        loFrac..hiFrac
                    } else {
                        null
                    }
                    GooseMeter(
                        model = MeterSpec(
                            mode = MeterSpec.Mode.Track,
                            samples = listOf(0.5),
                            domain = 0.0..1.0,
                            signal = if (significant) Signal.Recovery else Signal.Neutral,
                            spoken = "$formattedDelta. $rangeText",
                            height = GooseSpacing.TrackThick,
                            span = spanNorm,
                        ),
                    )

                    if (adjustedPValue != null) {
                        val pLabel = String.format(Locale.US, "Multiple-check adjusted p = %.3g", adjustedPValue)
                        GooseText(pLabel, GooseType.Detail, color = tokens.textTertiary, digits = true)
                    }

                    if (showTimelineView) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = GooseSpacing.TouchTarget)
                                .clip(GooseShapes.Control)
                                .background(tokens.sheet)
                                .clickable(role = Role.Button) {
                                    emit(PageAction.selectDay, entityId = state.dayISO)
                                }
                                .padding(horizontal = GooseSpacing.S12, vertical = GooseSpacing.S8),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            GooseText(
                                text = "Open ${state.dayISO} on journal \u203A",
                                role = GooseType.Choice,
                                color = tokens.contentDoor,
                                digits = true,
                            )
                        }
                    }
                }
            }
        }

        // 4. Nights so far (`With ...` & `Without` progress bars)
        if (!isLoading && unavailableReason == null) Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
        ) {
            GooseText(
                text = "Nights so far",
                role = GooseType.SectionTitle,
                color = tokens.textPrimary,
            )
            CohortArmProgressRow(
                title = "With $behaviourPhrase",
                count = state.exposed,
                required = REQUIRED_NIGHTS_PER_ARM,
            )
            ImpactFaintDivider()
            CohortArmProgressRow(
                title = "Without",
                count = state.comparison,
                required = REQUIRED_NIGHTS_PER_ARM,
            )
        }

        ImpactSectionRule()

        // 5. When there are enough (`journal-impact-detail.png` 4 methodological rows)
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
        ) {
            GooseText(
                text = "When there are enough",
                role = GooseType.SectionTitle,
                color = tokens.textPrimary,
            )
            ImpactFactRow(
                title = "What you see",
                detail = "The difference in ${outcomeUnitWord.ifEmpty { "score" }}, its likely range and the nights behind it",
            )
            ImpactFaintDivider()
            if (!isLoading && unavailableReason == null) {
                ImpactFactRow(
                    title = "Which day counts",
                    detail = when (state.lagDays) {
                        0 -> "The day of the answer"
                        1 -> "The day after the answer"
                        else -> "${state.lagDays} days after the answer"
                    },
                )
                ImpactFaintDivider()
            }
            val leftOutNights = when {
                unavailableReason != null || state.excluded <= 0 ->
                    "Nights without a reading and days marked for rest or illness are left out."
                state.excluded == 1 ->
                    "1 night was left out for rest or illness. Nights without a reading are also excluded."
                else ->
                    "${state.excluded} nights were left out for rest or illness. Nights without a reading are also excluded."
            }
            ImpactFactRow(
                title = "Left out",
                detail = "$leftOutNights Imported answers without a known behaviour date stay in Journal and do not count in this comparison.",
            )
            ImpactFaintDivider()
            ImpactFactRow(
                title = "No clear difference",
                detail = "Said in those words when it could be chance",
            )
        }

        ImpactSectionRule()

        // 6. Find out sooner (`Start a trial of this` — navigates to prefilled Trial setup without activating!)
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
        ) {
            GooseText(
                text = "Find out sooner",
                role = GooseType.SectionTitle,
                color = tokens.textPrimary,
            )
            GooseText(
                text = "A trial plans the nights with and without, so that both sides fill up.",
                role = GooseType.Body,
                color = tokens.textSecondary,
            )
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = GooseSpacing.TouchTarget)
                    .clip(GooseShapes.Control)
                    .background(tokens.raised)
                    .border(GooseSpacing.SurfaceHairlineWidth, tokens.line, GooseShapes.Control)
                    .clickable(role = Role.Button) {
                        emit(
                            action = if (state.trialEligible) PageAction.start else PageAction.selectItem,
                            entityId = state.questionId,
                            draftId = "prefill_trial:$selectedOutcome",
                        )
                    }
                    .padding(horizontal = GooseSpacing.S16, vertical = GooseSpacing.S12)
                    .testTag("journal.impact.startTrial"),
                contentAlignment = Alignment.Center,
            ) {
                GooseText(
                    text = "Start a trial of this",
                    role = GooseType.Button,
                    color = tokens.textPrimary,
                )
            }
        }

        ImpactSectionRule()

        // 7. Related (`Behaviours`, `Change the behaviour`)
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
        ) {
            GooseText(
                text = "Related",
                role = GooseType.SectionTitle,
                color = tokens.textPrimary,
            )
            Spacer(Modifier.height(GooseSpacing.S4))
            ImpactRelatedRow(
                title = "Behaviours",
                trailingText = state.dayISO,
                onClick = { emit(PageAction.back) },
            )
            ImpactFaintDivider()
            ImpactRelatedRow(
                title = "Change the behaviour",
                trailingText = behaviourPhrase.replaceFirstChar { it.titlecase(Locale.US) },
                onClick = { emit(PageAction.selectItem, entityId = "change_behaviour") },
            )
        }
    }
}

@Composable
private fun CohortArmProgressRow(
    title: String,
    count: Int,
    required: Int,
) {
    val tokens = GooseTheme.tokens
    val needed = (required - count).coerceAtLeast(0)
    val subtitle = if (needed == 0) "Enough" else "$needed more are needed"
    val fraction = (count.toDouble() / required.toDouble()).coerceIn(0.0, 1.0)

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
    ) {
        if (isLargerThanTwoSteps) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
            ) {
                GooseText(title, GooseType.RowTitle, color = tokens.textPrimary)
                GooseText(
                    text = "$count of $required nights",
                    role = GooseType.Value,
                    color = tokens.textPrimary,
                    digits = true,
                )
                GooseText(subtitle, GooseType.Detail, color = tokens.textSecondary, digits = true)
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
                ) {
                    GooseText(title, GooseType.RowTitle, color = tokens.textPrimary)
                    GooseText(subtitle, GooseType.Detail, color = tokens.textSecondary, digits = true)
                }
                GooseText(
                    text = "$count of $required nights",
                    role = GooseType.Value,
                    color = tokens.textPrimary,
                    digits = true,
                )
            }
        }
        GooseMeter(
            model = MeterSpec(
                mode = MeterSpec.Mode.Track,
                samples = listOf(fraction),
                domain = 0.0..1.0,
                signal = if (needed == 0) Signal.Recovery else Signal.Neutral,
                spoken = "$title: $count of $required nights. $subtitle",
                height = GooseSpacing.TrackThin,
            ),
        )
    }
}

@Composable
private fun ImpactFactRow(
    title: String,
    detail: String,
) {
    val tokens = GooseTheme.tokens
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
    ) {
        GooseText(title, GooseType.RowTitle, color = tokens.textPrimary)
        GooseText(detail, GooseType.Detail, color = tokens.textSecondary)
    }
}

@Composable
private fun ImpactRelatedRow(
    title: String,
    trailingText: String,
    onClick: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    if (isLargerThanTwoSteps) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = GooseSpacing.TouchTarget)
                .clip(GooseShapes.Subtle)
                .clickable(role = Role.Button, onClick = onClick)
                .padding(vertical = GooseSpacing.S8),
            horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
            ) {
                GooseText(title, GooseType.RowTitle, color = tokens.textPrimary)
                GooseText(trailingText, GooseType.Body, color = tokens.textSecondary, digits = true)
            }
            GooseText("\u203A", GooseType.RowTitle, color = tokens.textTertiary)
        }
    } else {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = GooseSpacing.TouchTarget)
                .clip(GooseShapes.Subtle)
                .clickable(role = Role.Button, onClick = onClick)
                .padding(vertical = GooseSpacing.S8),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            GooseText(title, GooseType.RowTitle, color = tokens.textPrimary)
            Row(
                horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                GooseText(trailingText, GooseType.Body, color = tokens.textSecondary, digits = true)
                GooseText("\u203A", GooseType.RowTitle, color = tokens.textTertiary)
            }
        }
    }
}

@Composable
private fun ImpactSectionRule() {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(GooseSpacing.SurfaceHairlineWidth)
            .background(GooseTheme.tokens.line),
    )
}

@Composable
private fun ImpactFaintDivider() {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(GooseSpacing.SurfaceHairlineWidth)
            .background(GooseTheme.tokens.faintLine),
    )
}

private fun resolveInitialOutcomeTab(sourceHint: String?): String {
    val lower = sourceHint.orEmpty().lowercase(Locale.US)
    return when {
        lower.contains("rhr") || lower.contains("resting") -> "Resting heart rate"
        lower.contains("recovery") || lower.contains("charge") -> "Recovery"
        lower.contains("sleep") -> "Sleep"
        else -> "HRV"
    }
}

private fun outcomeUnitForTab(tabTitle: String): String = when (tabTitle) {
    "HRV" -> "ms"
    "Resting heart rate" -> "bpm"
    "Recovery" -> "%"
    "Sleep" -> "min"
    else -> ""
}

private fun formatSignedOutcomeDelta(delta: Double, unit: String): String =
    if (unit == "%") String.format(Locale.US, "%+.1f%%", delta)
    else if (unit.isNotEmpty()) String.format(Locale.US, "%+.1f %s", delta, unit)
    else String.format(Locale.US, "%+.1f", delta)

public fun behaviourImpactTitle(questionId: String): String {
    val subject = formatBehaviourNounPhrase(questionId)
    return if (subject == "breakfast") "Effect of eating breakfast" else "Effect of $subject"
}

private fun formatBehaviourNounPhrase(questionId: String): String {
    val clean = questionId.trim().trimEnd('?')
    if (clean.isEmpty()) return "this behaviour"
    val lower = clean.lowercase(Locale.US)
    return when {
        lower == "did you eat breakfast" -> "breakfast"
        lower == "did you eat close to bedtime" || lower == "late meal" || lower.startsWith("late meal") -> "a late meal"
        lower == "did you have caffeine late in the day" || lower == "caffeine_pm" || lower == "late caffeine" -> "late caffeine"
        lower == "did you drink any alcohol" || lower == "alcohol" -> "alcohol"
        lower == "did you take magnesium" || lower == "magnesium" -> "magnesium"
        lower == "did you use a sauna" || lower == "sauna" -> "a sauna"
        lower == "did you view a screen in bed" -> "a screen in bed"
        lower == "did you read before bed" -> "reading before bed"
        lower == "did you feel stressed" -> "stress"
        lower.startsWith("did you ") -> clean.substring(8).lowercase(Locale.US)
        else -> clean.replace('_', ' ').lowercase(Locale.US)
    }
}
