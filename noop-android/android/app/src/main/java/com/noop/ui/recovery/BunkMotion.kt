package com.noop.ui.recovery

import com.noop.core.CoreReaderState
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.core.CoreDb
import com.noop.core.CoreRead
import com.noop.mgcore.BunkModeMotionProxy
import com.noop.mgcore.MotionNight
import com.noop.mgcore.SleepEpoch
import com.noop.mgcore.WristGravity
import com.noop.ui.AppViewModel
import com.noop.ui.designsystem.GooseKeyValueRow
import com.noop.ui.designsystem.GooseProportionShare
import com.noop.ui.designsystem.GooseProportionTrack
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseStatCell
import com.noop.ui.designsystem.GooseStatStrip
import com.noop.ui.designsystem.GooseStatusStrip
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.device.ecgNumber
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
    if (!peak.isFinite() || peak <= 0.0) return "Flat"
    val axis = when (peak) {
        xVariance -> "X"
        yVariance -> "Y"
        else -> "Z"
    }
    return "$axis moves most"
}

@Composable
internal fun BunkMotion(vm: AppViewModel, day: LocalDate) {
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

    GooseSection(title = "Bunk motion", trailingDoor = summary?.let { "${it.samples} samples" }) {
        val n = summary
        if (n == null) {
            GooseStatusStrip(title = "No aligned sleep motion", detail = "Overnight wrist movement lines up with scored sleep")
        } else {
            val classColor = when {
                n.classification.contains("Anchor", ignoreCase = true) -> tokens.signalRecoveryHigh
                n.classification.contains("Underway", ignoreCase = true) -> tokens.signalWarning
                else -> tokens.signalRecoveryMid
            }
            GooseRecordRow(title = n.classification, subtitle = BunkModeMotionProxy.LABEL, leadingDotColor = classColor, showChevron = false)
            GooseStatStrip(
                listOf(
                    GooseStatCell("Movement", "${n.rmsG.ecgNumber(3)} g"),
                    GooseStatCell("Still", "${(n.stillFraction * 100).ecgNumber(0)}%"),
                    GooseStatCell("5–15 s swell", n.swellBandRmsG?.let { "${it.ecgNumber(3)} g" } ?: "—"),
                ),
            )
            val fractions = computeAxisVarianceFractions(n.xVariance, n.yVariance, n.zVariance).toList()
            val variances = listOf(n.xVariance, n.yVariance, n.zVariance)
            val dominant = variances.indices.maxByOrNull { variances[it] }?.takeIf { variances[it] > 0.0 && variances[it].isFinite() }
            GooseKeyValueRow(key = "Movement by axis", value = dominantVarianceAxisLabel(n.xVariance, n.yVariance, n.zVariance), showRule = false)
            listOf("X", "Y", "Z").forEachIndexed { i, axis ->
                GooseRecordRow(
                    title = axis, trailingText = variances[i].ecgNumber(4), showChevron = false,
                    belowContent = {
                        GooseProportionTrack(shares = listOf(GooseProportionShare(fractions[i], if (i == dominant) tokens.signalStrain else tokens.contentSecondary)))
                    },
                )
            }
        }
    }
}
