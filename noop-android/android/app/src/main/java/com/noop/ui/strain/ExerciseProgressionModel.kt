package com.noop.ui.strain

import androidx.compose.runtime.key
import androidx.compose.foundation.layout.size
import com.noop.ui.trends.usualRangeText
import com.noop.ui.designsystem.*
import com.noop.core.CoreTrainingReports
import java.time.LocalDate
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

internal data class ExerciseProgressionChartModel(
    val selectedExerciseId: String?,
    val selectedTitle: String,
    val isVolume: Boolean,
    val metricHeading: String,
    val unitSuffix: String,
    val points: List<ProgressionPoint>,
    val minValue: Double,
    val maxValue: Double,
    val trendFirstValue: Double?,
    val trendLastValue: Double?,
    val trendUnclear: Boolean,
    val trendSlopeHeader: String,
    val recordsVault: List<RecordFigure>,
    val balanceItems: List<StructuralBalanceItem>,
) {
    internal data class ProgressionPoint(
        val xFraction: Float,
        val value: Double,
        val day: String,
        val startTs: Long,
    )

    internal data class RecordFigure(
        val label: String,
        val valueText: String,
        val subText: String,
    )

    internal data class StructuralBalanceItem(
        val label: String,
        val ratioText: String,
        val setsSummary: String,
        val usualRangeText: String?,
    )

    companion object {
        fun resolveNearestPointIndex(
            points: List<ProgressionPoint>,
            touchXPx: Float,
            widthPx: Float,
            rightGutterPx: Float,
        ): Int? {
            if (points.isEmpty()) return null
            val plotW = (widthPx - rightGutterPx.coerceAtLeast(0f)).coerceAtLeast(24f)
            val frac = (touchXPx / plotW).coerceIn(0f, 1f)
            return points.indices.minByOrNull { idx -> abs(points[idx].xFraction - frac) }
        }

        private fun formatBalanceAxis(axis: String): String = when (axis) {
            "pushPull" -> "Push : Pull"
            "quadsPosterior" -> "Quads : Hamstrings"
            "upperLower" -> "Upper : Lower"
            else -> axis
        }

        private fun formatShortDayIso(dayIso: String): String = runCatching {
            com.noop.ui.designsystem.GooseDateFormats(is24Hour = false, locale = Locale.US).dayMonth(LocalDate.parse(dayIso))
        }.getOrDefault(dayIso)

        fun fromReport(strength: CoreTrainingReports.Strength): ExerciseProgressionChartModel {
            val ex = strength.exercise
            val selectedChoice = ex.choices.firstOrNull { it.id == ex.selectedId } ?: ex.choices.firstOrNull()
            val selectedTitle = selectedChoice?.title ?: "Strength Progression"
            val heading = if (ex.isVolume) "SESSION VOLUME · KG" else "ESTIMATED 1RM · KG"

            val validPoints = ex.points.mapNotNull { pt ->
                val v = pt.value?.takeIf { it.isFinite() && it > 0.0 } ?: return@mapNotNull null
                Triple(pt.day, pt.startTs, v)
            }.sortedBy { it.second }

            val mappedPoints = if (validPoints.isEmpty()) {
                emptyList()
            } else if (validPoints.size == 1) {
                val single = validPoints.single()
                listOf(ProgressionPoint(0.5f, single.third, single.first, single.second))
            } else {
                val firstTs = validPoints.first().second
                val spanTs = (validPoints.last().second - firstTs).coerceAtLeast(1L).toDouble()
                validPoints.mapIndexed { idx, (day, ts, v) ->
                    val frac = if (validPoints.last().second > firstTs) {
                        ((ts - firstTs).toDouble() / spanTs).toFloat().coerceIn(0f, 1f)
                    } else {
                        idx.toFloat() / validPoints.lastIndex.toFloat()
                    }
                    ProgressionPoint(frac, v, day, ts)
                }
            }

            val allVals = buildList {
                addAll(mappedPoints.map { it.value })
                ex.trend?.firstValue?.takeIf(Double::isFinite)?.let { add(it) }
                ex.trend?.lastValue?.takeIf(Double::isFinite)?.let { add(it) }
            }
            val rawMin = allVals.minOrNull() ?: 0.0
            val rawMax = allVals.maxOrNull() ?: 100.0
            val pad = ((rawMax - rawMin) * 0.12).coerceAtLeast(2.0)
            val minVal = (rawMin - pad).coerceAtLeast(0.0)
            val maxVal = (rawMax + pad).coerceAtLeast(minVal + 4.0)

            val trend = ex.trend
            val slopeHeader = when {
                trend == null || mappedPoints.size < 2 -> "Need ≥ 2 sessions for trend"
                trend.unclear -> "No clear slope yet (IQR spans 0)"
                else -> {
                    val sign = if (trend.slopePerWeek >= 0.0) "+" else "−"
                    val slopeStr = String.format(Locale.US, "%.1f", abs(trend.slopePerWeek))
                    "$sign$slopeStr kg/wk (${trend.pointCount} sessions)"
                }
            }

            val e1rmCell = ex.bestEstimatedOneRepMax?.let { rec ->
                RecordFigure(
                    label = "BEST EST. 1RM",
                    valueText = "${StrengthSessionHighlightResolver.formatKgValue(rec.value)} kg",
                    subText = formatShortDayIso(rec.day),
                )
            } ?: RecordFigure("BEST EST. 1RM", "—", "Weight × reps ≤ 12")

            val heavyCell = ex.heaviestSet?.let { rec ->
                val repsPart = rec.reps?.let { " × $it" }.orEmpty()
                RecordFigure(
                    label = "HEAVIEST SET",
                    valueText = "${StrengthSessionHighlightResolver.formatKgValue(rec.value)} kg$repsPart",
                    subText = formatShortDayIso(rec.day),
                )
            } ?: RecordFigure("HEAVIEST SET", "—", "Measured working load")

            val volCell = ex.bestSessionVolume?.let { rec ->
                RecordFigure(
                    label = "BEST SESSION VOL",
                    valueText = "${rec.value.roundToInt()} kg",
                    subText = formatShortDayIso(rec.day),
                )
            } ?: RecordFigure("BEST SESSION VOL", "—", "Single-session tonnage")

            val bandOrder = listOf(
                "oneToThree" to "1–3",
                "fourToSix" to "4–6",
                "sevenToTwelve" to "7–12",
                "thirteenPlus" to "13+",
            )
            val repBandParts = bandOrder.mapNotNull { (key, shortLbl) ->
                val rec = ex.repRecords[key] ?: return@mapNotNull null
                "$shortLbl: ${StrengthSessionHighlightResolver.formatKgValue(rec.value)}kg"
            }
            val repBandCell = if (repBandParts.isNotEmpty()) {
                RecordFigure(
                    label = "REP-BAND BESTS",
                    valueText = repBandParts.take(2).joinToString(" · "),
                    subText = if (repBandParts.size > 2) repBandParts.drop(2).joinToString(" · ") else "Measured rep bands",
                )
            } else {
                RecordFigure("REP-BAND BESTS", "—", "1–3 · 4–6 · 7–12 · 13+")
            }

            val balanceItems = strength.balance
                .filter { it.axis == "pushPull" || it.axis == "quadsPosterior" || (it.setsA + it.setsB) > 0 }
                .map { b ->
                    val ratioStr = when {
                        b.ratio != null && b.ratio.isFinite() -> String.format(Locale.US, "%.2f : 1", b.ratio)
                        b.setsA > 0 && b.setsB == 0 -> "${b.setsA} : 0"
                        b.setsA == 0 && b.setsB > 0 -> "0 : ${b.setsB}"
                        else -> "0 : 0"
                    }
                    val usualText = b.usualRatio?.let { r ->
                        "usual ${String.format(Locale.US, "%.1f", r.lower)}–${String.format(Locale.US, "%.1f", r.upper)}"
                    }
                    StructuralBalanceItem(
                        label = formatBalanceAxis(b.axis),
                        ratioText = ratioStr,
                        setsSummary = "${b.setsA} vs ${b.setsB} sets",
                        usualRangeText = usualText,
                    )
                }

            return ExerciseProgressionChartModel(
                selectedExerciseId = ex.selectedId ?: selectedChoice?.id,
                selectedTitle = selectedTitle,
                isVolume = ex.isVolume,
                metricHeading = heading,
                unitSuffix = "kg",
                points = mappedPoints,
                minValue = minVal,
                maxValue = maxVal,
                trendFirstValue = trend?.firstValue?.takeIf { !trend.unclear && it.isFinite() },
                trendLastValue = trend?.lastValue?.takeIf { !trend.unclear && it.isFinite() },
                trendUnclear = trend?.unclear ?: true,
                trendSlopeHeader = slopeHeader,
                recordsVault = listOf(e1rmCell, heavyCell, volCell, repBandCell),
                balanceItems = balanceItems,
            )
        }
    }
}
