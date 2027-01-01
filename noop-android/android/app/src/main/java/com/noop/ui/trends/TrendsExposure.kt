package com.noop.ui.trends

import androidx.compose.ui.unit.dp
import com.noop.biohack.PkActiveWindowSnapshot
import com.noop.biohack.PkPreSleepContextSnapshot
import com.noop.ui.biohack.GoosePkLuminanceMath
import com.noop.ui.designsystem.CompositeLaneSpec
import com.noop.ui.designsystem.PlotSpec
import com.noop.ui.designsystem.Signal

/**
 * The exposure lane every secondary Door 3 composite shares (the sleep night, Recovery's last night, Stress's day):
 * each compound's modelled level as a share of its own peak inside the window, one series per compound. The page
 * colours them (`TrendsCompounds.tinted`). The lane only samples the curves the engine already computed; it derives no dose.
 */
internal object TrendsExposure {
    const val LANE_ID = "exposure"
    const val BINS = 96

    /** One compound's curve sampled across `[startSec, endSec]` as `0…100` of its own window peak; null if flat. */
    fun series(
        compoundId: String,
        startSec: Long,
        endSec: Long,
        bins: Int = BINS,
        level: (Long) -> Double?,
    ): CompositeLaneSpec.Series? {
        if (endSec <= startSec || bins < 2) return null
        val times = List(bins) { i -> startSec + (endSec - startSec) * i / (bins - 1) }
        val raw = times.map { t -> level(t)?.takeIf { it.isFinite() && it >= 0.0 } }
        val peak = raw.filterNotNull().maxOrNull()?.takeIf { it > 1e-12 } ?: return null
        val key = TrendsCompounds.key(compoundId)
        return CompositeLaneSpec.Series(
            id = key,
            signal = Signal.Neutral,
            samples = times.zip(raw).map { (t, v) -> PlotSpec.Sample(t * 1000L, v?.let { it / peak * 100.0 }, key, "%") },
        )
    }

    fun lane(series: List<CompositeLaneSpec.Series>, label: String = "Exposure"): CompositeLaneSpec? =
        series.takeIf { it.isNotEmpty() }?.let {
            CompositeLaneSpec(
                id = LANE_ID, kind = CompositeLaneSpec.Kind.PkEnvelope, label = label, series = it, unit = "%",
                values = 0.0..105.0, height = 48.dp,
            )
        }

    /** The overnight strip for one night: every kinetic compound on board between sleep onset and wake. */
    fun overnight(snapshot: PkPreSleepContextSnapshot): CompositeLaneSpec? {
        val inputs = GoosePkLuminanceMath.laneInputsFromPreSleep(snapshot)
        return lane(
            inputs.mapNotNull { input ->
                series(input.compoundId, snapshot.nightStartEpochSec, snapshot.nightEndEpochSec) { t ->
                    GoosePkLuminanceMath.samplePkCurveAt(input.curve, t)?.nominal
                }
            },
            label = "On board",
        )
    }

    /** The daytime strip for one window: every kinetic, non-weekly compound active between [startSec] and [endSec]. */
    fun daytime(snapshot: PkActiveWindowSnapshot, startSec: Long, endSec: Long): CompositeLaneSpec? {
        val items = snapshot.activeCompounds.filter { it.isKinetic && !it.isLongActingWeekly }
        return lane(
            items.mapNotNull { item ->
                series(item.compoundId, startSec, endSec) { t -> GoosePkLuminanceMath.samplePkCurveAt(item.curve, t)?.nominal }
            },
        )
    }

    /** The compounds drawn in [lane], for the legend under the plot. */
    fun compounds(lane: CompositeLaneSpec?): List<String> = lane?.series?.map { it.id }.orEmpty()
}
