package com.noop.ui.goose

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.noop.core.CoreDb
import com.noop.core.CoreRead
import com.noop.mgcore.BunkModeMotionProxy
import com.noop.mgcore.MotionNight
import com.noop.mgcore.SleepEpoch
import com.noop.mgcore.WristGravity
import com.noop.ui.AppViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.time.LocalDate
import java.time.ZoneId

internal fun computeAxisVarianceFractions(
    xVariance: Double,
    yVariance: Double,
    zVariance: Double,
): Triple<Float, Float, Float> {
    val peak = maxOf(xVariance, yVariance, zVariance)
    if (peak <= 0.0 || !peak.isFinite()) return Triple(0f, 0f, 0f)
    return Triple(
        (xVariance / peak).toFloat().coerceIn(0f, 1f),
        (yVariance / peak).toFloat().coerceIn(0f, 1f),
        (zVariance / peak).toFloat().coerceIn(0f, 1f),
    )
}

internal fun dominantVarianceAxisLabel(
    xVariance: Double,
    yVariance: Double,
    zVariance: Double,
): String {
    val peak = maxOf(xVariance, yVariance, zVariance)
    if (!peak.isFinite() || peak <= 0.0) return "FLAT"
    val axis = when (peak) {
        xVariance -> "X"
        yVariance -> "Y"
        else -> "Z"
    }
    return "DOMINANT $axis"
}

@Composable
internal fun GooseBunkModePanel(vm: AppViewModel, day: LocalDate) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val selected by vm.activeStrapIdFlow.collectAsStateWithLifecycle()
    val device = selected ?: vm.activeStrapId
    var summary by remember(day, device) { mutableStateOf<MotionNight?>(null) }
    LaunchedEffect(day, device) {
        summary = withContext(Dispatchers.IO) {
            if (!com.noop.core.CoreReaderState.coreAvailable) return@withContext null
            CoreRead.open(context)
            val zone = ZoneId.systemDefault()
            val morning = day.atStartOfDay(zone).toEpochSecond()
            val tomorrow = day.plusDays(1).atStartOfDay(zone).toEpochSecond()
            val nights = CoreDb.query(
                "SELECT stagesJSON FROM sleepSession WHERE deviceId IN (:id,:computed) AND endTs>=:a AND endTs<:b",
                mapOf("id" to device, "computed" to vm.repo.computedDeviceId(device), "a" to morning, "b" to tomorrow),
            )
            val epochs = nights.flatMap { row ->
                val json = row.string("stagesJSON")
                if (!json.trimStart().startsWith("[")) emptyList() else {
                    val stages = JSONArray(json)
                    (0 until stages.length()).mapNotNull { i ->
                        val stage = stages.optJSONObject(i) ?: return@mapNotNull null
                        val start = stage.optLong("start")
                        val end = stage.optLong("end")
                        if (start <= 0 || end <= start || stage.optString("stage").lowercase() in setOf("awake", "wake")) null
                        else SleepEpoch(start, end)
                    }
                }
            }
            if (epochs.isEmpty()) return@withContext null
            val gravity = vm.repo.gravitySamplesForDevice(device, epochs.minOf { it.start }, epochs.maxOf { it.endExclusive }, Int.MAX_VALUE)
            BunkModeMotionProxy.summarize(gravity.map { WristGravity(it.ts, it.x, it.y, it.z) }, epochs)?.also {
                vm.ble.claspEcg.index.night(device, day.toString(), it)
            }
        }
    }

    GooseInstrumentPanel(
        title = "BUNK MOTION",
        trailing = BunkModeMotionProxy.LABEL,
    ) {
        val n = summary
        if (n == null) {
            GooseStatusStrip(
                title = "No aligned sleep motion",
                detail = "Overnight wrist gravity aligns with scored sleep epochs",
            )
        } else {
            val classColor = when {
                n.classification.contains("Anchor", ignoreCase = true) -> tokens.signalRecoveryHigh
                n.classification.contains("Underway", ignoreCase = true) -> tokens.signalWarning
                else -> tokens.signalRecoveryMid
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(classColor),
                    )
                    Text(
                        text = n.classification,
                        style = GooseType.EditorialTitle.copy(fontSize = 16.sp, color = tokens.contentPrimary),
                    )
                }
                Text(
                    text = "${n.samples} SAMPLES",
                    style = GooseType.MonoCaption.copy(fontSize = 10.sp, color = tokens.contentTertiary),
                )
            }

            Spacer(Modifier.height(12.dp))
            GooseHairlineDivider()

            // 2-column RMS g | STILL % instrument readout
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(IntrinsicSize.Min),
            ) {
                BunkStatCell(
                    label = "RMS g",
                    value = "${n.rmsG.ecgNumber(3)} g",
                    valueColor = classColor,
                    modifier = Modifier.weight(1f),
                )
                Box(
                    modifier = Modifier
                        .width(0.5.dp)
                        .fillMaxHeight()
                        .background(tokens.borderHairline),
                )
                BunkStatCell(
                    label = "STILL %",
                    value = "${(n.stillFraction * 100).ecgNumber(0)}%",
                    valueColor = tokens.contentPrimary,
                    modifier = Modifier.weight(1f),
                )
            }
            GooseHairlineDivider()

            // 5–15s Swell Band KV row
            GooseInstrumentKvRow(
                key = "5–15s SWELL BAND",
                value = n.swellBandRmsG?.let { "${it.ecgNumber(3)} g RMS" } ?: "—",
                delta = if (n.swellBandRmsG != null) "CONTIGUOUS 30s" else "NO WINDOW",
                deltaColor = tokens.contentTertiary,
                showRule = true,
            )

            Spacer(Modifier.height(10.dp))

            // 3-axis X / Y / Z Variance mini-bar comparison
            val (fx, fy, fz) = computeAxisVarianceFractions(n.xVariance, n.yVariance, n.zVariance)
            val axes = listOf(
                Triple("X", n.xVariance, fx),
                Triple("Y", n.yVariance, fy),
                Triple("Z", n.zVariance, fz),
            )
            val variancePeak = maxOf(n.xVariance, n.yVariance, n.zVariance)
            val hasVariance = variancePeak.isFinite() && variancePeak > 0.0
            val varianceLabel = dominantVarianceAxisLabel(n.xVariance, n.yVariance, n.zVariance)
            val dominantAxis = if (hasVariance) axes.maxByOrNull { it.second }?.first else null
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "X / Y / Z VARIANCE (g²)",
                    style = GooseType.MonoLabel.copy(fontSize = 9.sp, color = tokens.contentTertiary),
                )
                Text(
                    text = varianceLabel,
                    style = GooseType.MonoCaption.copy(
                        fontSize = 9.sp,
                        color = if (hasVariance) tokens.signalStrain else tokens.contentTertiary,
                    ),
                )
            }
            Spacer(Modifier.height(8.dp))
            Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                axes.forEach { (axis, variance, frac) ->
                    val isDominant = hasVariance && axis == dominantAxis && variance > 0.0
                    AxisVarianceBarRow(
                        axis = axis,
                        fraction = frac,
                        valueText = variance.ecgNumber(4),
                        barColor = if (isDominant) tokens.signalStrain else tokens.contentSecondary,
                    )
                }
            }
        }
    }
}

@Composable
private fun BunkStatCell(
    label: String,
    value: String,
    valueColor: Color,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    Column(
        modifier = modifier.padding(vertical = 12.dp, horizontal = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = label,
            style = GooseType.MonoLabel.copy(fontSize = 9.sp, color = tokens.contentTertiary),
            maxLines = 1,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = value,
            style = GooseType.MonoMetric.copy(fontSize = 18.sp, color = valueColor),
            maxLines = 1,
        )
    }
}

@Composable
private fun AxisVarianceBarRow(
    axis: String,
    fraction: Float,
    valueText: String,
    barColor: Color,
) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = axis,
            style = GooseType.MonoLabel.copy(fontSize = 10.sp, color = tokens.contentSecondary),
            modifier = Modifier.width(14.dp),
        )
        Canvas(
            modifier = Modifier
                .weight(1f)
                .height(6.dp),
        ) {
            val radius = CornerRadius(2.dp.toPx(), 2.dp.toPx())
            drawRoundRect(
                color = tokens.trackSubtle,
                topLeft = Offset.Zero,
                size = Size(size.width, size.height),
                cornerRadius = radius,
            )
            if (fraction > 0f) {
                val fillW = (size.width * fraction.coerceIn(0f, 1f)).coerceAtLeast(3.dp.toPx())
                drawRoundRect(
                    color = barColor,
                    topLeft = Offset.Zero,
                    size = Size(fillW, size.height),
                    cornerRadius = radius,
                )
            }
        }
        Text(
            text = valueText,
            style = GooseType.MonoCaption.copy(fontSize = 10.sp, color = tokens.contentPrimary),
            textAlign = TextAlign.End,
            modifier = Modifier.width(54.dp),
            maxLines = 1,
        )
    }
}
