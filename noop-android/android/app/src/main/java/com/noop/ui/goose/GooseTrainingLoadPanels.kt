package com.noop.ui.goose

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.noop.core.CoreRead
import com.noop.core.CoreReaderState
import com.noop.core.runCatchingCancellable
import com.noop.data.DailyMetric
import com.noop.data.WorkoutRow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlin.math.roundToInt

internal suspend fun loadSportBounceBackSnapshotOffMain(
    workouts: List<WorkoutRow>,
    recentDays: List<DailyMetric>,
    anchorDate: LocalDate,
    zone: ZoneId,
): Pair<SportBounceBackSummary, Map<String, DailyRecoverySample>> = withContext(Dispatchers.IO) {
    val extraDays = if (CoreReaderState.coreAvailable) {
        runCatchingCancellable {
            val fromIso = anchorDate.minusDays(180).toString()
            val toIso = anchorDate.plusDays(1).toString()
            val charges = CoreRead.series(CoreRead.Metric.Charge, fromIso, toIso).associate { it.day to it.value }
            val hrvs = CoreRead.series(CoreRead.Metric.Hrv, fromIso, toIso).associate { it.day to it.value }
            val rhrs = CoreRead.series(CoreRead.Metric.RestingHr, fromIso, toIso).associate { it.day to it.value }
            val keys = (charges.keys + hrvs.keys + rhrs.keys).sorted()
            keys.map { dayKey ->
                CoreRead.Day(
                    day = dayKey,
                    charge = charges[dayKey],
                    effort = null,
                    rest = null,
                    sleepMinutes = null,
                    deepMinutes = null,
                    remMinutes = null,
                    lightMinutes = null,
                    efficiency = null,
                    restingHr = rhrs[dayKey]?.roundToInt(),
                    hrv = hrvs[dayKey],
                    respRate = null,
                    spo2 = null,
                    skinTempDev = null,
                    steps = null,
                )
            }
        }.getOrNull().orEmpty()
    } else {
        emptyList()
    }
    GooseSportBounceBackCalculator.fromWorkoutsAndMetrics(
        workouts = workouts,
        dailyMetrics = recentDays,
        zone = zone,
        extraCoreDays = extraDays,
    )
}

private val CORRIDOR_TICK_DASH: PathEffect = PathEffect.dashPathEffect(floatArrayOf(4f, 4f))
private val BASELINE_RULE_DASH: PathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 6f))

private fun prescriptionAccent(tone: PrescriptionTone, tokens: GooseTokens): Color = when (tone) {
    PrescriptionTone.OPTIMAL_LOCKED -> tokens.signalRecoveryHigh
    PrescriptionTone.PRIMED -> tokens.signalRecoveryHigh
    PrescriptionTone.STEADY -> tokens.signalStrain
    PrescriptionTone.CAUTION -> tokens.signalWarning
    PrescriptionTone.RESTORATIVE -> tokens.signalRecoveryLow
    PrescriptionTone.CALIBRATING -> tokens.contentTertiary
}

private fun corridorToneColor(tone: CorridorBandTone, tokens: GooseTokens): Color = when (tone) {
    CorridorBandTone.BELOW -> tokens.signalSleep
    CorridorBandTone.USUAL -> tokens.signalRecoveryHigh
    CorridorBandTone.HIGHER -> tokens.signalStrain
    CorridorBandTone.MUCH_HIGHER -> tokens.signalWarning
    CorridorBandTone.CALIBRATING -> tokens.contentTertiary
}

/**
 * Hairline-framed Daily Load Prescription slab inside `DAY STRAIN` hero panel,
 * uniting Overnight Recovery + Cardio Lane + Muscular Lane + Muscle Freshness.
 */
@Composable
internal fun GooseDailyLoadPrescriptionSlab(
    prescription: DailyLoadPrescription,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val accent = prescriptionAccent(prescription.tone, tokens)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(GooseShapes.Card)
            .background(tokens.surfaceSlab)
            .border(0.5.dp, tokens.borderGridRule, GooseShapes.Card)
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.weight(1f),
            ) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(accent),
                )
                Text(
                    text = prescription.kicker,
                    style = GooseType.MonoLabel.copy(color = accent),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(8.dp))
            Text(
                text = prescription.rightBadge,
                style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
                maxLines = 1,
            )
        }
        Spacer(Modifier.height(6.dp))
        Text(
            text = prescription.headline,
            style = GooseType.CardTitle.copy(color = tokens.contentPrimary),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(3.dp))
        Text(
            text = prescription.adjustment,
            style = GooseType.Body.copy(color = tokens.contentSecondary),
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Dual-Lane Training Load Balance panel (`Cardiovascular TRIMP` vs `Muscular Working Sets`),
 * personal 8-week corridor gauges, headroom/settle readouts, 8-week cadence strip, and adaptation footer.
 */
@Composable
internal fun GooseDualLaneLoadPanel(
    model: DualLaneLoadUiModel,
    onDecideAmbiguousPair: ((ids: List<String>, merge: Boolean) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val trailingColor = corridorToneColor(model.trailingTone, tokens)

    GooseInstrumentPanel(
        title = "TRAINING LOAD · 7D VS 8W USUAL",
        trailing = model.trailingVerdict,
        trailingColor = trailingColor,
        modifier = modifier,
    ) {
        DualLaneCorridorSection(
            lane = model.cardioLane,
            markerColor = tokens.signalStrain,
        )

        Spacer(Modifier.height(12.dp))
        GooseHairlineDivider()
        Spacer(Modifier.height(12.dp))

        val musc = model.muscularLane
        val rpeFallback = model.sessionRpeFallback
        val unloggedHint = model.unloggedStrengthHint
        when {
            musc != null -> {
                val muscAccent = when {
                    musc.track.tone == CorridorBandTone.MUCH_HIGHER -> tokens.signalWarning
                    musc.isRisingAdaptation -> tokens.signalLabActive
                    else -> tokens.contentPrimary
                }
                DualLaneCorridorSection(
                    lane = musc,
                    markerColor = muscAccent,
                )
            }
            rpeFallback != null -> {
                SessionRpeFallbackStrip(fallback = rpeFallback)
            }
            unloggedHint != null -> {
                Text(
                    text = unloggedHint,
                    style = GooseType.Caption.copy(color = tokens.contentSecondary),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        if (model.cardioLane.weekBands.isNotEmpty() || model.muscularLane?.weekBands?.isNotEmpty() == true) {
            Spacer(Modifier.height(12.dp))
            EightWeekRhythmStrip(
                cardioWeeks = model.cardioLane.weekBands,
                muscularWeeks = model.muscularLane?.weekBands.orEmpty(),
            )
        }

        if (model.adaptationCells.isNotEmpty()) {
            Spacer(Modifier.height(12.dp))
            DualLaneAdaptationFooter(cells = model.adaptationCells)
        }

        val pair = model.ambiguousPair
        if (pair != null && onDecideAmbiguousPair != null) {
            Spacer(Modifier.height(10.dp))
            AmbiguousWorkoutPairStrip(
                pair = pair,
                onDecide = onDecideAmbiguousPair,
            )
        }
    }
}

@Composable
private fun DualLaneCorridorSection(
    lane: LaneCorridorUiModel,
    markerColor: Color,
) {
    val tokens = GooseTheme.tokens
    val badgeColor = corridorToneColor(lane.track.tone, tokens)
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = lane.title,
                style = GooseType.MonoLabel.copy(color = tokens.contentSecondary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = lane.primaryMetric,
                    style = GooseType.MonoValue.copy(color = tokens.contentPrimary),
                    maxLines = 1,
                )
                if (lane.percentDeltaText != null) {
                    Text(
                        text = lane.percentDeltaText,
                        style = GooseType.MonoCaption.copy(color = badgeColor),
                        maxLines = 1,
                    )
                }
                Text(
                    text = lane.statusBadge,
                    style = GooseType.MonoLabel.copy(color = badgeColor),
                    maxLines = 1,
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        DualLaneCorridorTrack(
            track = lane.track,
            markerColor = markerColor,
        )
        Spacer(Modifier.height(5.dp))
        Text(
            text = lane.guidanceLine,
            style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Calibrated personal-corridor gauge (`remember(track, markerColor, tokens) { Modifier.drawWithCache ... }`):
 * zero dynamic cursor state captured inside `drawWithCache`.
 */
@Composable
internal fun DualLaneCorridorTrack(
    track: CorridorTrackGeometry,
    markerColor: Color,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val drawMod = remember(track, markerColor, tokens) {
        Modifier
            .fillMaxWidth()
            .height(16.dp)
            .drawWithCache {
                val w = size.width.coerceAtLeast(16f)
                val h = size.height
                val barH = 4.dp.toPx()
                val barY = (h - barH) * 0.5f
                val corner = CornerRadius(2.dp.toPx(), 2.dp.toPx())
                val tickStroke = 1.dp.toPx()

                val usualX1 = (track.usualStartFrac.coerceIn(0f, 1f) * w)
                val usualX2 = (track.usualEndFrac.coerceIn(track.usualStartFrac, 1f) * w)
                val wellAboveX = (track.wellAboveFrac.coerceIn(track.usualEndFrac, 1f) * w)
                val markerX = track.markerFrac?.let { (it.coerceIn(0.03f, 0.97f) * w) }

                val haloRadius = 5.5.dp.toPx()
                val dotRadius = 3.5.dp.toPx()
                val usualTickColor = tokens.contentSecondary.copy(alpha = 0.55f)
                val overTickColor = tokens.signalWarning.copy(alpha = 0.65f)
                val activeFillColor = markerColor.copy(alpha = 0.35f)

                onDrawBehind {
                    drawRoundRect(
                        color = tokens.trackSubtle,
                        topLeft = Offset(0f, barY),
                        size = Size(w, barH),
                        cornerRadius = corner,
                    )
                    if (usualX2 > usualX1) {
                        drawRect(
                            color = tokens.chartBandOptimal,
                            topLeft = Offset(usualX1, 1.dp.toPx()),
                            size = Size(usualX2 - usualX1, (h - 2.dp.toPx()).coerceAtLeast(barH)),
                        )
                        drawLine(
                            color = usualTickColor,
                            start = Offset(usualX1, 1.dp.toPx()),
                            end = Offset(usualX1, h - 1.dp.toPx()),
                            strokeWidth = tickStroke,
                            pathEffect = CORRIDOR_TICK_DASH,
                        )
                        drawLine(
                            color = usualTickColor,
                            start = Offset(usualX2, 1.dp.toPx()),
                            end = Offset(usualX2, h - 1.dp.toPx()),
                            strokeWidth = tickStroke,
                            pathEffect = CORRIDOR_TICK_DASH,
                        )
                    }
                    drawLine(
                        color = overTickColor,
                        start = Offset(wellAboveX, 1.dp.toPx()),
                        end = Offset(wellAboveX, h - 1.dp.toPx()),
                        strokeWidth = tickStroke,
                        pathEffect = CORRIDOR_TICK_DASH,
                    )
                    if (markerX != null) {
                        drawRoundRect(
                            color = activeFillColor,
                            topLeft = Offset(0f, barY),
                            size = Size(markerX.coerceAtLeast(2.dp.toPx()), barH),
                            cornerRadius = corner,
                        )
                        val center = Offset(markerX, h * 0.5f)
                        drawCircle(color = tokens.chartHaloKnockout, radius = haloRadius, center = center)
                        drawCircle(color = markerColor, radius = dotRadius, center = center)
                    }
                }
            }
    }
    Spacer(modifier = modifier.then(drawMod))
}

@Composable
private fun SessionRpeFallbackStrip(fallback: SessionRpeFallbackUiModel) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = fallback.title,
            style = GooseType.MonoLabel.copy(color = tokens.contentPrimary),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = fallback.subtitle,
            style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
            maxLines = 1,
        )
    }
}

@Composable
private fun EightWeekRhythmStrip(
    cardioWeeks: List<CorridorBandTone>,
    muscularWeeks: List<CorridorBandTone>,
) {
    val tokens = GooseTheme.tokens
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = "8-WEEK CADENCE (OLDEST → THIS WEEK)",
            style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
            maxLines = 1,
        )
        Spacer(Modifier.height(6.dp))
        if (cardioWeeks.isNotEmpty()) {
            EightWeekBandRow(label = "CARDIO", bands = cardioWeeks)
        }
        if (muscularWeeks.isNotEmpty()) {
            Spacer(Modifier.height(4.dp))
            EightWeekBandRow(label = "MUSCLE", bands = muscularWeeks)
        }
    }
}

@Composable
private fun EightWeekBandRow(
    label: String,
    bands: List<CorridorBandTone>,
) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = label,
            style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
            modifier = Modifier.width(52.dp),
            maxLines = 1,
        )
        bands.forEach { tone ->
            val cellColor = when (tone) {
                CorridorBandTone.BELOW -> tokens.signalSleep.copy(alpha = 0.55f)
                CorridorBandTone.USUAL -> tokens.signalRecoveryHigh.copy(alpha = 0.70f)
                CorridorBandTone.HIGHER -> tokens.signalStrain.copy(alpha = 0.85f)
                CorridorBandTone.MUCH_HIGHER -> tokens.signalWarning
                CorridorBandTone.CALIBRATING -> tokens.trackMicroTickUnlit
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(6.dp)
                    .clip(GooseShapes.Hairline)
                    .background(cellColor),
            )
        }
    }
}

@Composable
private fun DualLaneAdaptationFooter(cells: List<AdaptationFooterCell>) {
    val tokens = GooseTheme.tokens
    Column(modifier = Modifier.fillMaxWidth()) {
        GooseHairlineDivider()
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(IntrinsicSize.Min)
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            cells.forEachIndexed { idx, cell ->
                val valueColor = when (cell.tone) {
                    CorridorBandTone.USUAL -> tokens.contentPrimary
                    CorridorBandTone.MUCH_HIGHER -> tokens.signalWarning
                    CorridorBandTone.HIGHER -> tokens.signalStrain
                    CorridorBandTone.BELOW -> tokens.contentSecondary
                    CorridorBandTone.CALIBRATING -> tokens.contentTertiary
                }
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .padding(horizontal = 6.dp),
                ) {
                    Text(
                        text = cell.label,
                        style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = cell.value,
                        style = GooseType.MonoValue.copy(color = valueColor),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(1.dp))
                    Text(
                        text = cell.subtitle,
                        style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (idx < cells.lastIndex) {
                    Box(
                        modifier = Modifier
                            .width(0.5.dp)
                            .fillMaxHeight()
                            .background(tokens.borderGridRule),
                    )
                }
            }
        }
        GooseHairlineDivider()
    }
}

@Composable
private fun AmbiguousWorkoutPairStrip(
    pair: AmbiguousPairUiModel,
    onDecide: (ids: List<String>, merge: Boolean) -> Unit,
) {
    val tokens = GooseTheme.tokens
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(GooseShapes.Card)
            .background(tokens.surfaceSlab)
            .border(0.5.dp, tokens.borderGridRule, GooseShapes.Card)
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Text(
            text = "Duplicate workout candidate · ${pair.summary}",
            style = GooseType.TabularSmall.copy(color = tokens.contentPrimary),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            AmbiguousActionChip(
                label = "MERGE PAIR",
                accent = tokens.signalStrain,
                onClick = { onDecide(pair.ids, true) },
                modifier = Modifier.weight(1f),
            )
            AmbiguousActionChip(
                label = "KEEP SEPARATE",
                accent = tokens.contentSecondary,
                onClick = { onDecide(pair.ids, false) },
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun AmbiguousActionChip(
    label: String,
    accent: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    Box(
        modifier = modifier
            .defaultMinSize(minHeight = 48.dp)
            .clip(GooseShapes.Control)
            .background(tokens.surfaceElevated)
            .border(0.5.dp, tokens.borderGridRule, GooseShapes.Control)
            .goosePressable(pressedScale = 0.96f, role = Role.Button, onClick = onClick)
            .padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = GooseType.MonoLabel.copy(color = accent, fontWeight = FontWeight.SemiBold),
            maxLines = 1,
        )
    }
}

/**
 * Per-Sport Bounce-Back panel inside `GooseWorkoutDetailScreen`, showing next-day Charge/HRV/RHR cost,
 * single-session actual-vs-usual comparison when D+1 is scored, and the forward D+1..D+5 recovery trajectory.
 */
@Composable
internal fun GooseSportBounceBackPanel(
    profile: SportBounceBackProfile,
    sessionComparison: SessionBounceBackComparison? = null,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val badgeColor = when (profile.tier) {
        BounceBackTier.SOLID -> tokens.signalRecoveryHigh
        BounceBackTier.BUILDING, BounceBackTier.EARLY -> tokens.signalStrain
        BounceBackTier.INSUFFICIENT -> tokens.contentTertiary
    }

    GooseInstrumentPanel(
        title = "SPORT BOUNCE-BACK · ${profile.sport.uppercase(Locale.ROOT)}",
        trailing = profile.tierBadge.uppercase(Locale.ROOT),
        trailingColor = badgeColor,
        modifier = modifier,
    ) {
        if (profile.tier == BounceBackTier.INSUFFICIENT) {
            val statusTitle = if (profile.neededForEstimate == 0) {
                "Rest-day baseline needed (${profile.n} sessions logged)"
            } else {
                "Calibrating ${profile.sport} cost (${profile.n}/${GooseSportBounceBackCalculator.MIN_ESTIMATE_SESSIONS})"
            }
            GooseStatusStrip(
                title = statusTitle,
                detail = profile.autonomicSummaryLine,
                dotColor = tokens.contentTertiary,
                detailMaxLines = 2,
            )
            return@GooseInstrumentPanel
        }

        if (sessionComparison != null) {
            SessionBounceBackCallout(comparison = sessionComparison)
            Spacer(Modifier.height(10.dp))
        }

        SportBounceBackMetricsRow(profile = profile)

        val baseline = profile.baselineChargeMean
        if (baseline != null && profile.trajectory.size >= 2) {
            Spacer(Modifier.height(12.dp))
            BounceBackTrajectoryCanvas(
                trajectory = profile.trajectory,
                baselineMean = baseline,
            )
        }

        Spacer(Modifier.height(8.dp))
        Text(
            text = "${profile.baselineKind?.provenanceLabel ?: "vs rest baseline"} · ${profile.autonomicSummaryLine}",
            style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun SessionBounceBackCallout(comparison: SessionBounceBackComparison) {
    val tokens = GooseTheme.tokens
    val dotColor = when (comparison.verdict) {
        SessionBounceBackVerdict.FASTER_THAN_USUAL -> tokens.signalRecoveryHigh
        SessionBounceBackVerdict.TYPICAL -> tokens.contentSecondary
        SessionBounceBackVerdict.HEAVIER_THAN_USUAL -> tokens.signalWarning
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(GooseShapes.Card)
            .background(tokens.surfaceSlab)
            .border(0.5.dp, tokens.borderGridRule, GooseShapes.Card)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(dotColor),
        )
        Text(
            text = comparison.headline,
            style = GooseType.TabularSmall.copy(color = tokens.contentPrimary),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun SportBounceBackMetricsRow(profile: SportBounceBackProfile) {
    val tokens = GooseTheme.tokens
    val costPts = profile.chargeCostPts ?: 0.0
    val costColor = when {
        costPts >= 6.0 -> tokens.signalWarning
        costPts <= -1.0 -> tokens.signalRecoveryHigh
        else -> tokens.contentPrimary
    }
    val vitalsValue = buildList {
        profile.hrvDeltaMs?.let { d ->
            val r = d.roundToInt()
            add(if (r >= 0) "+$r ms" else "−${kotlin.math.abs(r)} ms")
        }
        profile.rhrDeltaBpm?.let { d ->
            val sign = if (d >= 0.0) "+" else "−"
            add("$sign${String.format(Locale.US, "%.1f", kotlin.math.abs(d))} bpm")
        }
    }.joinToString(" · ").ifEmpty { "—" }

    val bounceValue = profile.daysToBaseline?.let { d ->
        if (d == 1) "1 day" else "$d days"
    } ?: ">5 days"

    Column(modifier = Modifier.fillMaxWidth()) {
        GooseHairlineDivider()
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(IntrinsicSize.Min)
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BounceBackMetricCell(
                label = "D+1 CHARGE",
                value = profile.chargeCostBadge.removeSuffix(" Charge"),
                sub = profile.nextMorningChargeMean?.let { "${it.roundToInt()}% avg" } ?: "—",
                valueColor = costColor,
                modifier = Modifier.weight(1f),
            )
            Box(modifier = Modifier.width(0.5.dp).fillMaxHeight().background(tokens.borderGridRule))
            BounceBackMetricCell(
                label = "D+1 HRV · RHR",
                value = vitalsValue,
                sub = "Autonomic shift",
                valueColor = tokens.contentPrimary,
                modifier = Modifier.weight(1f),
            )
            Box(modifier = Modifier.width(0.5.dp).fillMaxHeight().background(tokens.borderGridRule))
            BounceBackMetricCell(
                label = "BOUNCE-BACK",
                value = bounceValue,
                sub = "Within 3 pts rest",
                valueColor = tokens.signalStrain,
                modifier = Modifier.weight(1f),
            )
        }
        GooseHairlineDivider()
    }
}

@Composable
private fun BounceBackMetricCell(
    label: String,
    value: String,
    sub: String,
    valueColor: Color,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    Column(modifier = modifier.padding(horizontal = 6.dp)) {
        Text(label, style = GooseType.MonoLabel.copy(color = tokens.contentTertiary), maxLines = 1, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.height(2.dp))
        Text(value, style = GooseType.MonoValue.copy(color = valueColor), maxLines = 1, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.height(1.dp))
        Text(sub, style = GooseType.MonoCaption.copy(color = tokens.contentTertiary), maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun BounceBackTrajectoryCanvas(
    trajectory: List<BounceBackPoint>,
    baselineMean: Double,
) {
    val tokens = GooseTheme.tokens
    val drawMod = remember(trajectory, baselineMean, tokens) {
        Modifier
            .fillMaxWidth()
            .height(68.dp)
            .drawWithCache {
                val w = size.width.coerceAtLeast(24f)
                val h = size.height.coerceAtLeast(24f)
                val padX = 12.dp.toPx()
                val padY = 8.dp.toPx()
                val innerW = (w - padX * 2f).coerceAtLeast(12f)
                val innerH = (h - padY * 2f).coerceAtLeast(12f)

                val allVals = trajectory.map { it.meanCharge } + baselineMean
                val minV = ((allVals.minOrNull() ?: 40.0) - 6.0).coerceAtLeast(0.0)
                val maxV = ((allVals.maxOrNull() ?: 90.0) + 6.0).coerceAtMost(100.0).coerceAtLeast(minV + 8.0)
                val span = (maxV - minV).coerceAtLeast(4.0)

                fun yFor(v: Double): Float = padY + innerH * (1f - ((v - minV) / span).toFloat().coerceIn(0f, 1f))
                val denom = (trajectory.size - 1).coerceAtLeast(1).toFloat()
                val pts = trajectory.mapIndexed { idx, pt ->
                    Offset(padX + (idx.toFloat() / denom) * innerW, yFor(pt.meanCharge))
                }
                val path = Path().apply {
                    pts.forEachIndexed { idx, p -> if (idx == 0) moveTo(p.x, p.y) else lineTo(p.x, p.y) }
                }
                val baseY = yFor(baselineMean)
                val tolY = yFor((baselineMean - 3.0).coerceAtLeast(minV))
                val lineStroke = Stroke(width = 1.75.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                val dotR = 3.dp.toPx()
                val haloR = 4.5.dp.toPx()

                onDrawBehind {
                    if (tolY > baseY) {
                        drawRect(
                            color = tokens.chartBandOptimal,
                            topLeft = Offset(0f, baseY),
                            size = Size(w, tolY - baseY),
                        )
                    }
                    drawLine(
                        color = tokens.contentSecondary.copy(alpha = 0.55f),
                        start = Offset(0f, baseY),
                        end = Offset(w, baseY),
                        strokeWidth = 0.75.dp.toPx(),
                        pathEffect = BASELINE_RULE_DASH,
                    )
                    if (pts.size >= 2) {
                        drawPath(path = path, color = tokens.signalStrain, style = lineStroke)
                    }
                    pts.forEachIndexed { i, p ->
                        val recovered = trajectory[i].meanCharge >= (baselineMean - 3.0)
                        drawCircle(tokens.chartHaloKnockout, radius = haloR, center = p)
                        drawCircle(
                            color = if (recovered) tokens.signalRecoveryHigh else tokens.signalStrain,
                            radius = dotR,
                            center = p,
                        )
                    }
                }
            }
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        Spacer(modifier = drawMod)
        Spacer(Modifier.height(4.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 6.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            trajectory.forEach { pt ->
                Text(
                    text = "D+${pt.dayOffset}",
                    style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
                )
            }
        }
    }
}

/**
 * Multi-sport Recovery Cost ranking panel inside `GooseStrainDetailScreen`.
 */
@Composable
internal fun GooseStrainSportCostSummaryPanel(
    summary: SportBounceBackSummary,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val trailingText = summary.baselineKind?.provenanceLabel?.uppercase(Locale.US) ?: "CALIBRATING"

    GooseInstrumentPanel(
        title = "PERSONAL SPORT RECOVERY COST",
        trailing = trailingText,
        trailingColor = tokens.contentSecondary,
        modifier = modifier,
    ) {
        if (summary.profiles.isEmpty()) {
            GooseStatusStrip(
                title = "No sport recovery baseline yet",
                detail = "Log workouts alongside overnight sleep to price personal recovery cost per sport.",
                dotColor = tokens.contentTertiary,
                detailMaxLines = 2,
            )
            return@GooseInstrumentPanel
        }

        val topProfiles = summary.profiles.take(5)
        topProfiles.forEachIndexed { idx, prof ->
            SportCostRankRow(profile = prof)
            if (idx < topProfiles.lastIndex) {
                GooseHairlineDivider()
            }
        }
    }
}

@Composable
private fun SportCostRankRow(profile: SportBounceBackProfile) {
    val tokens = GooseTheme.tokens
    val costColor = when {
        profile.tier == BounceBackTier.INSUFFICIENT -> tokens.contentTertiary
        (profile.chargeCostPts ?: 0.0) >= 6.0 -> tokens.signalWarning
        (profile.chargeCostPts ?: 0.0) <= -1.0 -> tokens.signalRecoveryHigh
        else -> tokens.contentPrimary
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 10.dp)
            .semantics(mergeDescendants = true) {
                contentDescription = "${profile.sport}, ${profile.autonomicSummaryLine}"
            },
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.weight(1f),
            ) {
                Text(
                    text = profile.sport,
                    style = GooseType.CardTitle.copy(color = tokens.contentPrimary),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = profile.tierBadge,
                    style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
                    maxLines = 1,
                )
            }
            Spacer(Modifier.width(8.dp))
            Text(
                text = profile.chargeCostBadge,
                style = GooseType.MonoValue.copy(color = costColor),
                maxLines = 1,
            )
        }
        Spacer(Modifier.height(3.dp))
        Text(
            text = profile.autonomicSummaryLine,
            style = GooseType.Caption.copy(color = tokens.contentSecondary),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
