package com.noop.ui.today

import com.noop.ui.designsystem.GooseChartColorRole
import com.noop.ui.designsystem.GooseChartSeries
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.goose.ChartEntryMark
import com.noop.ui.goose.ChartHit
import com.noop.ui.goose.ChartMarkStyle
import com.noop.ui.goose.ChartMarker
import com.noop.ui.goose.ChartOverlaySeries
import com.noop.ui.goose.ChartPoint
import com.noop.ui.goose.DatasetKey
import com.noop.ui.goose.PointQuality
import com.noop.ui.goose.PositionedXTick
import com.noop.ui.goose.YAxisDomain
import kotlin.math.abs
import kotlin.math.round

internal const val DAY_GRID_POINTS = 289
private const val DOSE_CLUSTER_SEC = 300L

internal fun groupDoseClusters(model: OnBoardModel?): List<List<OnBoardDoseMark>> {
    val marks = model?.marks.orEmpty()
    if (marks.isEmpty()) return emptyList()
    val out = mutableListOf<MutableList<OnBoardDoseMark>>()
    for (m in marks) {
        val prev = out.lastOrNull()
        if (prev != null && abs(m.epochSec - prev.first().epochSec) <= DOSE_CLUSTER_SEC) {
            prev.add(m)
        } else {
            out.add(mutableListOf(m))
        }
    }
    return out.map { cluster -> cluster.sortedWith(compareBy({ it.epochSec }, { it.label }, { it.doseId })) }
}

internal fun buildDayClockMarkers(
    prepared: PreparedUnifiedDayProfile,
    nowEpochSec: Long?,
    compact: Boolean,
    dates: GooseDateFormats,
): List<ChartMarker> = buildList {
    val win = prepared.dayChart.dayWindow
    val dur = win.durationS.coerceAtLeast(1L).toDouble()
    if (nowEpochSec != null && nowEpochSec in win.startS..win.endS) {
        add(ChartMarker(fraction = ((nowEpochSec - win.startS) / dur).coerceIn(0.0, 1.0), instantS = nowEpochSec, label = "Now"))
    }
    if (!compact) {
        prepared.meals.forEach { meal ->
            val at = dates.time(meal.startEpochSec, prepared.dayChart.zone)
            add(ChartMarker(fraction = meal.xFraction.toDouble(), instantS = meal.startEpochSec, label = "${meal.mealLabel} $at", isWarning = meal.isPreBedLate))
        }
    }
}

internal fun buildDayClockSeries(
    prepared: PreparedUnifiedDayProfile,
    datasetKey: DatasetKey,
    activeLens: UnifiedDayLens,
    compact: Boolean,
    dates: GooseDateFormats,
    markers: List<ChartMarker>,
    doseClusters: List<List<OnBoardDoseMark>>,
    title: String,
    kicker: String,
    restValue: String,
    restTag: String,
): GooseChartSeries {
    val dc = prepared.dayChart
    val win = dc.dayWindow
    val dur = win.durationS.coerceAtLeast(1L)
    val hrDom = dc.hrSeries.domain?.let(::unifiedHrAxis) ?: YAxisDomain(40.0, 160.0)
    val hrTicks = generateSequence(40.0) { it + 40.0 }.takeWhile { it <= hrDom.high }.filter { it >= hrDom.low }.toList()

    val secPts = ArrayList<ChartPoint>(if (compact) 0 else DAY_GRID_POINTS)
    val pts = List(DAY_GRID_POINTS) { i ->
        val frac = i.toDouble() / (DAY_GRID_POINTS - 1).toDouble()
        val offS = frac * dur.toDouble()
        val ts = win.startS + round(offS).toLong()
        val hrVal = (dc.hrSeries.hitAtOffset(offS) as? ChartHit.TimeSample)?.state?.numericValue
        val secVal = if (compact) null else when (activeLens) {
            UnifiedDayLens.STRESS -> dc.stressIntervals?.let { si ->
                (si.hitAtOffset((ts - si.window.startS).toDouble()) as? ChartHit.IntervalCell)?.state?.numericValue
            }
            UnifiedDayLens.BURN -> prepared.burnSeries?.epochPoints
                ?.minByOrNull { abs(it.first - ts) }
                ?.takeIf { abs(it.first - ts) <= 900L }
                ?.second
        }
        val key = dates.time(ts, dc.zone)
        if (!compact && secVal != null) {
            secPts.add(ChartPoint(xKey = key, xFraction = frac, value = secVal, epochS = ts))
        }
        ChartPoint(
            xKey = key,
            xFraction = frac,
            value = hrVal,
            epochS = ts,
            secondaryValue = secVal,
            quality = if (hrVal != null) PointQuality.SCORED else PointQuality.GAP,
        )
    }

    val xTicks = listOf(0.0, 0.25, 0.50, 0.75, 1.0).map { f ->
        val ts = win.startS + round(f * dur.toDouble()).toLong()
        PositionedXTick(fraction = f, label = dates.time(ts, dc.zone), instantS = ts)
    }

    val overlays = prepared.onBoard?.series.orEmpty().map { ob ->
        val lo = hrDom.low + (hrDom.high - hrDom.low) * 0.06
        val span = (hrDom.high - hrDom.low) * 0.36
        val ovPts = ob.shares.mapIndexed { idx, share ->
            val ep = prepared.onBoard!!.sampleEpochs[idx]
            val xf = prepared.onBoard.fractionOf(ep).toDouble()
            val scaled = share?.let { lo + it.coerceIn(0.0, 1.0) * span }
            ChartPoint(
                xKey = dates.time(ep, dc.zone),
                xFraction = xf,
                value = scaled,
                epochS = ep,
                quality = if (scaled != null) PointQuality.SCORED else PointQuality.GAP,
            )
        }
        ChartOverlaySeries(id = ob.compoundId, label = ob.label, colorRole = GooseChartColorRole.LAB, points = ovPts, dashed = true)
    }

    val entries = doseClusters.mapIndexedNotNull { idx, cluster ->
        val model = prepared.onBoard ?: return@mapIndexedNotNull null
        val first = cluster.first()
        ChartEntryMark(
            fraction = model.fractionOf(first.epochSec).toDouble(),
            tapKey = idx.toString(),
            description = cluster.joinToString(", ") { "${it.label} ${it.amountText} at ${it.timeText}" },
            entryIds = cluster.map { it.compoundId },
        )
    }

    val secLabel = if (compact || secPts.isEmpty()) null else activeLens.label
    val secUnit = if (activeLens == UnifiedDayLens.BURN) "kcal/m" else ""

    return GooseChartSeries(
        datasetKey = datasetKey,
        title = title,
        kicker = kicker,
        unit = "bpm",
        colorRole = GooseChartColorRole.PRIMARY,
        markStyle = ChartMarkStyle.LINE,
        points = pts,
        xTicks = xTicks,
        windows = dc.windows,
        explicitYDomain = hrDom,
        explicitYTicks = hrTicks,
        secondaryPoints = if (secLabel != null) secPts else emptyList(),
        secondaryLabel = secLabel,
        secondaryUnit = secUnit,
        overlaySeries = overlays,
        markers = markers.map { it.copy(label = "") },
        entryMarks = entries,
        restSummaryValue = restValue,
        restSummaryTag = restTag,
    )
}
