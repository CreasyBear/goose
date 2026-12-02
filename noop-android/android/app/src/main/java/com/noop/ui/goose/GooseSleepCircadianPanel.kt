package com.noop.ui.goose

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.analytics.CircadianEngine
import com.noop.analytics.SleepRegularity
import com.noop.core.CoreRead
import com.noop.core.CoreReaderState
import com.noop.core.CoreSleepDebt
import com.noop.core.runCatchingCancellable
import com.noop.ui.AppViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

@Composable
internal fun GooseSleepCircadianHost(
    selectedDate: LocalDate,
    viewModel: AppViewModel,
    regularity: SleepRegularity?,
    sleepDebt: CoreSleepDebt.Ledger?,
    onOpenSleepPlanner: () -> Unit,
    onOpenSriMetric: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val coreRevision by CoreReaderState.dataRevision.collectAsStateWithLifecycle()
    var model by remember(selectedDate) {
        mutableStateOf<GooseSleepCircadianMath.SleepCircadianCorridorModel?>(null)
    }

    LaunchedEffect(selectedDate, coreRevision, regularity, sleepDebt) {
        model = loadSleepCircadianCorridor(
            context = context,
            viewModel = viewModel,
            selectedDate = selectedDate,
            regularity = regularity,
            sleepDebt = sleepDebt,
        )
    }

    val resolved = model ?: remember(selectedDate, regularity, sleepDebt) {
        GooseSleepCircadianMath.evaluate(
            selectedDate = selectedDate,
            nights = emptyList(),
            regularity = regularity,
            sleepDebt = sleepDebt,
        )
    }

    GooseSleepCircadianPanel(
        model = resolved,
        onOpenSleepPlanner = onOpenSleepPlanner,
        onOpenSriMetric = onOpenSriMetric,
        modifier = modifier,
    )
}

private suspend fun loadSleepCircadianCorridor(
    context: android.content.Context,
    viewModel: AppViewModel,
    selectedDate: LocalDate,
    regularity: SleepRegularity?,
    sleepDebt: CoreSleepDebt.Ledger?,
): GooseSleepCircadianMath.SleepCircadianCorridorModel = withContext(Dispatchers.IO) {
    CoreRead.open(context)
    val zone = ZoneId.systemDefault()
    val nightsFromSec = selectedDate.minusDays(14).atStartOfDay(zone).toEpochSecond()
    val nightsToSec = selectedDate.plusDays(1).atStartOfDay(zone).toEpochSecond()
    val coreNights = runCatchingCancellable {
        CoreRead.nights(nightsFromSec, nightsToSec)
    }.getOrNull().orEmpty()

    val hrBuckets = runCatchingCancellable {
        viewModel.repo.hrBucketsUnion(
            activeDeviceId = viewModel.activeStrapId,
            from = nightsFromSec,
            to = nightsToSec,
            bucketSeconds = 3600L,
        )
    }.getOrNull().orEmpty()

    val sumsByHour = DoubleArray(24)
    val countsByHour = IntArray(24)
    val observedDays = HashSet<LocalDate>()
    for (b in hrBuckets) {
        if (!b.avgBpm.isFinite() || b.avgBpm <= 25.0) continue
        val zdt = Instant.ofEpochSecond(b.bucket).atZone(zone)
        observedDays.add(zdt.toLocalDate())
        val h = zdt.hour.coerceIn(0, 23)
        sumsByHour[h] += b.avgBpm
        countsByHour[h] += 1
    }
    val activityBins = buildList {
        for (h in 0 until 24) {
            if (countsByHour[h] > 0) {
                add(CircadianEngine.ActivityBin(h + 0.5, sumsByHour[h] / countsByHour[h]))
            }
        }
    }

    GooseSleepCircadianMath.fromCoreNights(
        selectedDate = selectedDate,
        nights = coreNights,
        zone = zone,
        regularity = regularity,
        sleepDebt = sleepDebt,
        hrBins = activityBins,
        hrDaysObserved = observedDays.size,
    )
}

@Composable
internal fun GooseSleepCircadianPanel(
    model: GooseSleepCircadianMath.SleepCircadianCorridorModel,
    onOpenSleepPlanner: () -> Unit,
    onOpenSriMetric: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val isToday = remember(model.selectedDate) {
        model.selectedDate == com.noop.ui.logicalDayNow()
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(tokens.surfaceInstrument),
    ) {
        GooseGridRule()
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
            CircadianHeaderRow(
                sriPillText = model.sriPillText,
                streakBadgeText = model.streakBadgeText,
                onOpenSriMetric = onOpenSriMetric,
            )

            Spacer(Modifier.height(6.dp))
            Text(
                text = model.headlineText,
                style = GooseType.TabularSmall.copy(color = tokens.contentPrimary),
            )
            if (model.phaseAlignmentText != null) {
                Spacer(Modifier.height(3.dp))
                Text(
                    text = model.phaseAlignmentText,
                    style = GooseType.Caption.copy(
                        color = if (model.phaseAligned) tokens.contentSecondary else tokens.signalWarning,
                    ),
                )
            }

            Spacer(Modifier.height(12.dp))
            SevenNightCorridorRibbon(model = model)

            Spacer(Modifier.height(12.dp))
            GooseHairlineDivider()
            Spacer(Modifier.height(10.dp))

            TonightTargetBedtimeFooter(
                isToday = isToday,
                windowText = model.targetBedtimeWindowText,
                reasonText = model.targetBedtimeReasonText,
                onOpenSleepPlanner = onOpenSleepPlanner,
            )
        }
        GooseGridRule()
    }
}

@Composable
private fun CircadianHeaderRow(
    sriPillText: String,
    streakBadgeText: String?,
    onOpenSriMetric: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "CIRCADIAN CONSISTENCY",
            style = GooseType.MonoLabel.copy(color = tokens.contentSecondary),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (streakBadgeText != null) {
                Box(
                    modifier = Modifier
                        .clip(GooseShapes.Subtle)
                        .background(tokens.surfaceSlab)
                        .border(1.dp, tokens.signalRecoveryHigh.copy(alpha = 0.6f), GooseShapes.Subtle)
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = streakBadgeText,
                        style = GooseType.MonoLabel.copy(
                            color = tokens.signalRecoveryHigh,
                            fontWeight = FontWeight.SemiBold,
                        ),
                    )
                }
            }
            Box(
                modifier = Modifier
                    .clip(GooseShapes.Subtle)
                    .background(tokens.surfaceSlab)
                    .border(1.dp, tokens.borderGridRule, GooseShapes.Subtle)
                    .clickable(role = Role.Button, onClick = onOpenSriMetric)
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            ) {
                Text(
                    text = sriPillText,
                    style = GooseType.MonoLabel.copy(color = tokens.contentPrimary),
                )
            }
        }
    }
}

@Composable
private fun SevenNightCorridorRibbon(
    model: GooseSleepCircadianMath.SleepCircadianCorridorModel,
) {
    val tokens = GooseTheme.tokens
    val ribbonModifier = remember(model, tokens) {
        Modifier
            .fillMaxWidth()
            .height(142.dp)
            .drawWithCache {
                val leftGutter = 34.dp.toPx()
                val rightPad = 8.dp.toPx()
                val topPad = 6.dp.toPx()
                val bottomPad = 6.dp.toPx()
                val plotW = (size.width - leftGutter - rightPad).coerceAtLeast(1f)
                val plotH = (size.height - topPad - bottomPad).coerceAtLeast(1f)
                val rowCount = model.nights.size.coerceAtLeast(1)
                val rowStep = plotH / rowCount.toFloat()
                val barHeight = (rowStep * 0.48f).coerceIn(4.dp.toPx(), 10.dp.toPx())

                val bandStartX = leftGutter + plotW * model.targetBandStartFraction
                val bandEndX = leftGutter + plotW * model.targetBandEndFraction
                val targetMidX = leftGutter + plotW * model.targetMidpointFraction
                val dashEffect = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 3.dp.toPx()), 0f)
                val diamondRadius = 4.2.dp.toPx()

                onDrawBehind {
                    // Shaded habitual ±30 min target midpoint corridor
                    drawRoundRect(
                        color = tokens.chartBandOptimal,
                        topLeft = Offset(bandStartX, topPad),
                        size = Size((bandEndX - bandStartX).coerceAtLeast(4.dp.toPx()), plotH),
                        cornerRadius = CornerRadius(3.dp.toPx(), 3.dp.toPx()),
                    )
                    drawLine(
                        color = tokens.signalRecoveryHigh.copy(alpha = 0.45f),
                        start = Offset(targetMidX, topPad),
                        end = Offset(targetMidX, topPad + plotH),
                        strokeWidth = 1.dp.toPx(),
                        pathEffect = dashEffect,
                    )

                    model.nights.forEachIndexed { idx, night ->
                        val centerY = topPad + rowStep * (idx + 0.5f)
                        drawLine(
                            color = tokens.trackSubtle,
                            start = Offset(leftGutter, centerY),
                            end = Offset(leftGutter + plotW, centerY),
                            strokeWidth = 1.dp.toPx(),
                        )
                        if (night.hasSleep) {
                            val x0 = leftGutter + plotW * night.startFraction
                            val x1 = (leftGutter + plotW * night.endFraction).coerceAtLeast(x0 + 6.dp.toPx())
                            val midX = leftGutter + plotW * night.midFraction
                            drawRoundRect(
                                color = tokens.signalSleep.copy(alpha = 0.58f),
                                topLeft = Offset(x0, centerY - barHeight * 0.5f),
                                size = Size(x1 - x0, barHeight),
                                cornerRadius = CornerRadius(barHeight * 0.5f, barHeight * 0.5f),
                            )

                            val diamondColor = when {
                                night.withinTargetBand -> tokens.signalRecoveryHigh
                                night.shiftedWarning -> tokens.signalWarning
                                else -> tokens.contentPrimary
                            }
                            val diamond = Path().apply {
                                moveTo(midX, centerY - diamondRadius)
                                lineTo(midX + diamondRadius, centerY)
                                lineTo(midX, centerY + diamondRadius)
                                lineTo(midX - diamondRadius, centerY)
                                close()
                            }
                            drawPath(path = diamond, color = diamondColor)
                        }
                    }
                }
            }
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        Box(modifier = Modifier.fillMaxWidth()) {
            Box(
                modifier = ribbonModifier.semantics {
                    contentDescription = "7-night sleep timing corridor around ${model.targetMidpointText} midpoint"
                },
            )
            Column(
                modifier = Modifier
                    .width(32.dp)
                    .height(142.dp)
                    .padding(vertical = 6.dp),
                verticalArrangement = Arrangement.SpaceAround,
            ) {
                model.nights.forEach { night ->
                    Text(
                        text = night.dayLabel,
                        style = GooseType.MonoCaption.copy(
                            color = if (night.hasSleep) tokens.contentSecondary else tokens.contentTertiary,
                        ),
                        maxLines = 1,
                    )
                }
            }
        }

        Spacer(Modifier.height(4.dp))
        CorridorAxisTicksRow(
            targetMidpointText = model.targetMidpointText,
            targetMidpointFraction = model.targetMidpointFraction,
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 34.dp, end = 8.dp),
        )
    }
}

@Composable
private fun CorridorAxisTicksRow(
    targetMidpointText: String,
    targetMidpointFraction: Float,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val frac00 = 240f / GooseSleepCircadianMath.CORRIDOR_SPAN_MINUTES.toFloat() // 00:00 = +4h / 14h
    val frac06 = 600f / GooseSleepCircadianMath.CORRIDOR_SPAN_MINUTES.toFloat() // 06:00 = +10h / 14h
    Layout(
        modifier = modifier,
        content = {
            Text("20:00", style = GooseType.MonoCaption.copy(color = tokens.contentTertiary), maxLines = 1)
            Text("00:00", style = GooseType.MonoCaption.copy(color = tokens.contentTertiary), maxLines = 1)
            Text(
                text = "MID $targetMidpointText",
                style = GooseType.MonoCaption.copy(color = tokens.signalRecoveryHigh),
                maxLines = 1,
            )
            Text("06:00", style = GooseType.MonoCaption.copy(color = tokens.contentTertiary), maxLines = 1)
            Text("10:00", style = GooseType.MonoCaption.copy(color = tokens.contentTertiary), maxLines = 1)
        },
    ) { measurables, constraints ->
        val loose = constraints.copy(minWidth = 0)
        val placeables = measurables.map { it.measure(loose) }
        val totalW = constraints.maxWidth.coerceAtLeast(1)
        val height = placeables.maxOfOrNull { it.height } ?: 0
        val minGapPx = 6.dp.roundToPx()

        val p20 = placeables[0]
        val p00 = placeables[1]
        val pMid = placeables[2]
        val p06 = placeables[3]
        val p10 = placeables[4]

        val x20 = 0
        val x10 = (totalW - p10.width).coerceAtLeast(0)
        val minMidX = (x20 + p20.width + minGapPx).coerceAtMost(totalW - pMid.width)
        val maxMidX = (x10 - minGapPx - pMid.width).coerceAtLeast(minMidX)
        val xMid = ((totalW * targetMidpointFraction).toInt() - pMid.width / 2).coerceIn(minMidX, maxMidX)

        val x00 = ((totalW * frac00).toInt() - p00.width / 2)
            .coerceIn(x20 + p20.width + minGapPx, totalW - p00.width)
        val show00 = x00 + p00.width + minGapPx <= xMid || x00 >= xMid + pMid.width + minGapPx

        val x06 = ((totalW * frac06).toInt() - p06.width / 2)
            .coerceIn(0, (x10 - minGapPx - p06.width).coerceAtLeast(0))
        val show06 = (x06 >= xMid + pMid.width + minGapPx || x06 + p06.width + minGapPx <= xMid) &&
            x06 + p06.width + minGapPx <= x10

        layout(totalW, height) {
            p20.placeRelative(x20, 0)
            if (show00) p00.placeRelative(x00, 0)
            pMid.placeRelative(xMid, 0)
            if (show06) p06.placeRelative(x06, 0)
            p10.placeRelative(x10, 0)
        }
    }
}

@Composable
private fun TonightTargetBedtimeFooter(
    isToday: Boolean,
    windowText: String,
    reasonText: String,
    onOpenSleepPlanner: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val titlePrefix = if (isToday) "Tonight's Target Bedtime" else "Target Bedtime Window"
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 44.dp)
            .clip(GooseShapes.Subtle)
            .clickable(role = Role.Button, onClick = onOpenSleepPlanner)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "$titlePrefix: $windowText",
                style = GooseType.TabularSmall.copy(color = tokens.contentPrimary),
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = reasonText,
                style = GooseType.Caption.copy(color = tokens.contentSecondary),
            )
        }
        Spacer(Modifier.width(12.dp))
        Text(
            text = "PLANNER ›",
            style = GooseType.MonoLabel.copy(
                color = tokens.signalSleep,
                fontWeight = FontWeight.SemiBold,
            ),
        )
    }
}
