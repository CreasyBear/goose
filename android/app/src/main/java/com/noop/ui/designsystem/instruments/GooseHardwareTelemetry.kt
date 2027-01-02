package com.noop.ui.designsystem.instruments

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import kotlin.math.abs

/** Whether battery drain slope is derived from measured strap telemetry or rated spec. */
enum class BatterySparkMode { MEASURED, RATED }

@Immutable
data class BatterySparkSpec(
    val id: String,
    val spoken: String,
    val samplesPct: List<Float>,
    val readoutLabel: String,
    val slopeLabel: String,
    val mode: BatterySparkMode = BatterySparkMode.MEASURED,
    val height: Dp = 88.dp,
    val rangeLabel: String? = null,
    /** When each of [samplesPct] was read, in seconds. The curve then stands on time and breaks where nothing was read;
     *  without them the samples stand side by side. */
    val timesSec: List<Long> = emptyList(),
)

/** The strap sends its battery every few minutes while it is linked: an hour without one is time nobody read it. */
internal const val BATTERY_SPARK_GAP_SEC = 3_600L

/** The runs of samples that stand next to each other in time, as index ranges. */
internal fun batterySparkRuns(count: Int, timesSec: List<Long>): List<IntRange> {
    if (count == 0) return emptyList()
    if (timesSec.size != count) return listOf(0 until count)
    val runs = ArrayList<IntRange>()
    var start = 0
    for (i in 1 until count) if (timesSec[i] - timesSec[i - 1] > BATTERY_SPARK_GAP_SEC) { runs.add(start until i); start = i }
    runs.add(start until count)
    return runs
}

@Immutable
data class EcgTemplateSpec(
    val id: String,
    val spoken: String,
    val samplesMv: List<Float>,
    val fiducialsLabel: String,
    val height: Dp = 72.dp,
)

@Immutable
data class ImuAcfSpec(
    val id: String,
    val spoken: String,
    val lags: List<Float>,
    val cadenceLabel: String,
    val height: Dp = 72.dp,
)

/** Hardware Console 1 — **GooseBatterySpark** (drain slope + `MEASURED`/`RATED` badge). */
@Composable
fun GooseBatterySpark(
    spec: BatterySparkSpec,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val measurer = rememberTextMeasurer()
    val accent = if (spec.mode == BatterySparkMode.MEASURED) tokens.sigMint else tokens.sigYellow

    Core21GraphWell(
        modifier = modifier
            .fillMaxWidth()
            .height(spec.height)
            .clearAndSetSemantics { contentDescription = spec.spoken },
        recessed = true,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val padH = 10.dp.toPx()
            val padT = 22.dp.toPx()
            val padB = 22.dp.toPx()
            val pw = (size.width - padH * 2).coerceAtLeast(1f)
            val ph = (size.height - padT - padB).coerceAtLeast(1f)
            val baseY = size.height - padB

            if (spec.samplesPct.size >= 2) {
                val minV = spec.samplesPct.minOrNull() ?: 0f
                val maxV = (spec.samplesPct.maxOrNull() ?: 100f).let { if (it <= minV) minV + 1f else it }
                val timed = spec.timesSec.size == spec.samplesPct.size && spec.timesSec.last() > spec.timesSec.first()
                val firstSec = if (timed) spec.timesSec.first() else 0L
                val spanSec = if (timed) (spec.timesSec.last() - firstSec).toFloat() else 1f
                val pts = spec.samplesPct.mapIndexed { idx, v ->
                    Offset(
                        padH + (if (timed) (spec.timesSec[idx] - firstSec) / spanSec else idx / spec.samplesPct.lastIndex.toFloat()) * pw,
                        padT + ph - ((v - minV) / (maxV - minV)).coerceIn(0f, 1f) * ph,
                    )
                }
                drawLine(tokens.borderGraticuleFaint, Offset(padH, baseY), Offset(size.width - padH, baseY), 0.75.dp.toPx())
                for (run in batterySparkRuns(pts.size, if (timed) spec.timesSec else emptyList())) {
                    val part = pts.slice(run)
                    if (part.size == 1) {
                        drawCircle(accent, 1.6.dp.toPx(), part.first())
                        continue
                    }
                    val line = polylinePath(part)
                    val area = Path().apply {
                        addPath(line)
                        lineTo(part.last().x, baseY)
                        lineTo(part.first().x, baseY)
                        close()
                    }
                    drawPath(area, accent.copy(alpha = 0.14f))
                    drawPhosphorPath(line, accent, coreWidthPx = 1.6.dp.toPx(), haloWidthPx = 3.5.dp.toPx(), tightGlowWidthPx = 2.2.dp.toPx())
                }
            }

            val rl = measurer.measure(spec.readoutLabel, GooseType.AxisTabular.copy(color = accent, fontWeight = FontWeight.SemiBold), softWrap = false)
            drawText(rl, topLeft = Offset(padH, 5.dp.toPx()))
            val modeWord = if (spec.mode == BatterySparkMode.MEASURED) "Measured" else "Rated"
            val ml = measurer.measure(modeWord, GooseType.AxisTabular.copy(color = accent), softWrap = false)
            drawText(ml, topLeft = Offset((size.width - padH - ml.size.width).coerceAtLeast(padH), 5.dp.toPx()))
            spec.rangeLabel?.takeIf { it.isNotBlank() }?.let { r ->
                val rngL = measurer.measure(r, GooseType.AxisTabular.copy(color = tokens.coreInkTertiary), softWrap = false)
                drawText(rngL, topLeft = Offset(padH, size.height - rngL.size.height - 4.dp.toPx()))
            }
            val sl = measurer.measure(spec.slopeLabel, GooseType.AxisTabular.copy(color = tokens.contentSecondary), softWrap = false)
            drawText(sl, topLeft = Offset((size.width - padH - sl.size.width).coerceAtLeast(padH), size.height - sl.size.height - 4.dp.toPx()))
        }
    }
}

/** Hardware Console 2 — **GooseEcgTemplate** (glowing cyan median beat + PR / QRS / QTc fiducials). */
@Composable
fun GooseEcgTemplate(
    spec: EcgTemplateSpec,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val measurer = rememberTextMeasurer()

    Core21GraphWell(
        modifier = modifier
            .fillMaxWidth()
            .height(spec.height)
            .clearAndSetSemantics { contentDescription = spec.spoken },
        recessed = true,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val padH = 8.dp.toPx()
            val padT = 18.dp.toPx()
            val padB = 8.dp.toPx()
            val pw = (size.width - padH * 2).coerceAtLeast(1f)
            val ph = (size.height - padT - padB).coerceAtLeast(1f)
            val baselineY = padT + ph * 0.65f
            drawLine(tokens.borderGraticuleFaint, Offset(padH, baselineY), Offset(size.width - padH, baselineY), 1.dp.toPx())

            if (spec.samplesMv.size >= 2) {
                val minV = spec.samplesMv.minOrNull() ?: -1f
                val maxV = (spec.samplesMv.maxOrNull() ?: 1f).let { if (it <= minV) minV + 1f else it }
                val pts = spec.samplesMv.mapIndexed { idx, v ->
                    Offset(
                        padH + (idx / spec.samplesMv.lastIndex.toFloat()) * pw,
                        padT + ph - ((v - minV) / (maxV - minV)).coerceIn(0f, 1f) * ph,
                    )
                }
                drawPhosphorPath(polylinePath(pts), tokens.sigOxygen, coreWidthPx = 1.7.dp.toPx(), haloWidthPx = 4.dp.toPx(), tightGlowWidthPx = 2.4.dp.toPx())
            }

            val fl = measurer.measure(spec.fiducialsLabel, GooseType.AxisTabular.copy(color = tokens.sigOxygen, fontWeight = FontWeight.SemiBold), softWrap = false)
            drawText(fl, topLeft = Offset(padH, 4.dp.toPx()))
        }
    }
}

/** Hardware Console 3 — **GooseImuAcf** (cadence autocorrelation bipolar spectrum bars). */
@Composable
fun GooseImuAcf(
    spec: ImuAcfSpec,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val measurer = rememberTextMeasurer()

    Core21GraphWell(
        modifier = modifier
            .fillMaxWidth()
            .height(spec.height)
            .clearAndSetSemantics { contentDescription = spec.spoken },
        recessed = true,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val padH = 8.dp.toPx()
            val padT = 20.dp.toPx()
            val padB = 8.dp.toPx()
            val midY = padT + (size.height - padT - padB) * 0.56f
            val maxAmp = (size.height - padT - padB) * 0.44f
            drawLine(tokens.borderGraticuleFaint, Offset(padH, midY), Offset(size.width - padH, midY), 1.dp.toPx())

            if (spec.lags.isNotEmpty()) {
                val pw = (size.width - padH * 2).coerceAtLeast(1f)
                val step = pw / spec.lags.size.toFloat()
                val barW = (step * 0.56f).coerceAtLeast(2.dp.toPx())
                spec.lags.forEachIndexed { idx, v ->
                    val clamped = v.coerceIn(-1f, 1f)
                    val h = (abs(clamped) * maxAmp).coerceAtLeast(1.5.dp.toPx())
                    val x = padH + idx * step + (step - barW) / 2f
                    val y = if (clamped >= 0f) midY - h else midY
                    val col = if (clamped >= 0f) tokens.sigSleep else tokens.sigCaffeine
                    drawRoundRect(col.copy(alpha = 0.88f), Offset(x, y), Size(barW, h), CornerRadius(1.5.dp.toPx()))
                }
            }

            val cl = measurer.measure(spec.cadenceLabel, GooseType.AxisTabular.copy(color = tokens.sigSleep, fontWeight = FontWeight.SemiBold), softWrap = false)
            drawText(cl, topLeft = Offset(padH, 4.dp.toPx()))
        }
    }
}
