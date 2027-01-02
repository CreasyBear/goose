package com.noop.ui.daytimeline

import com.noop.biohack.DoseEvent
import com.noop.biohack.Pk24hSnapshot
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.PkCurveResult
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.biohack.GoosePkLuminanceMath
import com.noop.ui.biohack.formatCanonicalForUnit
import com.noop.ui.glossary.GooseGlossary.formatCompoundName as formatConsumerCompoundName
import java.time.ZoneId
import java.util.Locale

/** Number of samples drawn per compound across the displayed window (15 min on a 24 h day). */
internal const val ON_BOARD_SAMPLE_COUNT = 97

/** One compound on the shared on-board axis: values are a share (0..1) of its own peak inside the window. */
internal data class OnBoardSeries(
    val compoundId: String,
    val label: String,
    /** Sample instants shared by every series in the model. */
    val shares: List<Double?>,
    val lowShares: List<Double?>,
    val highShares: List<Double?>,
    val peakEpochSec: Long,
    val peakAmountText: String,
    val clearedByEpochSec: Long?,
    val sleepOnsetShare: Double?,
    val sleepOnsetAmountText: String?,
    val cautionAtSleepOnset: Boolean,
    val curve: PkCurveResult,
)

/** One logged dose occurrence: its own mark, keyed by the persisted dose ID. */
internal data class OnBoardDoseMark(
    val doseId: String,
    val compoundId: String,
    val label: String,
    val amountText: String,
    val epochSec: Long,
    val timeText: String,
)

internal data class OnBoardReadoutItem(
    val compoundId: String,
    val label: String,
    /** Real amount with its unit, e.g. "43 mg", "0.021 g/dL". */
    val amountText: String,
    /** True when the amount is modelled rather than measured; every curve is modelled today. */
    val estimated: Boolean,
)

internal data class OnBoardModel(
    val windowStartEpochSec: Long,
    val windowEndEpochSec: Long,
    val sampleEpochs: List<Long>,
    val series: List<OnBoardSeries>,
    val marks: List<OnBoardDoseMark>,
    val sleepOnsetEpochSec: Long?,
) {
    val isEmpty: Boolean get() = series.isEmpty() && marks.isEmpty()

    fun fractionOf(epochSec: Long): Float {
        val span = (windowEndEpochSec - windowStartEpochSec).coerceAtLeast(1L).toDouble()
        return ((epochSec - windowStartEpochSec) / span).toFloat().coerceIn(0f, 1f)
    }
}

/**
 * Pure projection for the day clock's on-board layer: every modelled compound on one shared time axis,
 * each scaled to its own peak in the displayed window, plus one mark per persisted dose.
 */
internal object GooseDayOnBoardMath {
    data class Callouts<T>(val shown: List<T>, val more: String?)

    /** The third summary row opens all remaining compounds. Curves and dose marks stay intact. */
    fun <T> callouts(rows: List<T>, expanded: Boolean): Callouts<T> =
        if (expanded || rows.size <= 3) Callouts(rows, null)
        else Callouts(rows.take(2), "+${rows.size - 2} more")


    fun build(
        snapshot: Pk24hSnapshot?,
        windowStartEpochSec: Long,
        windowEndEpochSec: Long,
        sleepOnsetEpochSec: Long?,
        zone: ZoneId,
        dates: GooseDateFormats = GooseDateFormats(),
    ): OnBoardModel? {
        if (snapshot == null || windowEndEpochSec <= windowStartEpochSec) return null
        val step = (windowEndEpochSec - windowStartEpochSec) / (ON_BOARD_SAMPLE_COUNT - 1).toDouble()
        val epochs = List(ON_BOARD_SAMPLE_COUNT) { i -> windowStartEpochSec + (i * step).toLong() }
        val onset = sleepOnsetEpochSec?.takeIf { it in windowStartEpochSec..windowEndEpochSec }

        val lanes = GoosePkLuminanceMath.laneInputsFrom24h(snapshot)
        val series = lanes.mapNotNull { lane ->
            val samples = epochs.map { GoosePkLuminanceMath.samplePkCurveAt(lane.curve, it) }
            var peakIdx = -1
            var peak = 0.0
            samples.forEachIndexed { i, s ->
                val v = s?.nominal ?: return@forEachIndexed
                if (v.isFinite() && v > peak) { peak = v; peakIdx = i }
            }
            if (peakIdx < 0 || peak <= 0.0) return@mapNotNull null
            fun share(v: Double?): Double? = v?.takeIf { it.isFinite() }?.let { (it / peak).coerceIn(0.0, 1.5) }
            val onsetSample = onset?.let { GoosePkLuminanceMath.samplePkCurveAt(lane.curve, it) }
            OnBoardSeries(
                compoundId = lane.compoundId,
                label = lane.label,
                shares = samples.map { share(it?.nominal) },
                lowShares = samples.map { share(it?.low) },
                highShares = samples.map { share(it?.high) },
                peakEpochSec = epochs[peakIdx],
                peakAmountText = formatAmount(lane.curve, peak),
                clearedByEpochSec = clearedBy(lane.curve)?.takeIf { it in windowStartEpochSec..windowEndEpochSec },
                sleepOnsetShare = onsetSample?.let { share(it.nominal) },
                cautionAtSleepOnset = onsetSample != null && lane.bedtimeCaution != null && onsetSample.high >= lane.bedtimeCaution,
                sleepOnsetAmountText = onsetSample?.let { formatAmount(lane.curve, it.nominal) },
                curve = lane.curve,
            )
        }
        val ordered = series.sortedByDescending { it.clearedByEpochSec ?: Long.MAX_VALUE }

        val marks = snapshot.todayDoses
            .filter { it.takenAtEpochSec in windowStartEpochSec..windowEndEpochSec }
            .sortedWith(compareBy<DoseEvent>({ it.takenAtEpochSec }, { it.id }))
            .map { dose ->
                OnBoardDoseMark(
                    doseId = dose.id,
                    compoundId = dose.compoundId,
                    label = formatConsumerCompoundName(dose.compoundId, dose.compoundName),
                    amountText = if (dose.unreadable != null) com.noop.biohack.DOSE_CANNOT_BE_READ else if (dose.doseUnknown) "amount not recorded" else GooseFormatter.amount(dose.doseAmount, dose.doseUnit).text,
                    epochSec = dose.takenAtEpochSec,
                    timeText = dates.time(dose.takenAtEpochSec, zone),
                )
            }
        return OnBoardModel(windowStartEpochSec, windowEndEpochSec, epochs, ordered, marks, onset)
    }

    /** Every compound's real amount at [epochSec]; compounds not yet dosed or already gone are left out. */
    fun readoutAt(model: OnBoardModel, epochSec: Long): List<OnBoardReadoutItem> =
        model.series.mapNotNull { s ->
            val v = GoosePkLuminanceMath.samplePkCurveAt(s.curve, epochSec)?.nominal ?: return@mapNotNull null
            if (!v.isFinite() || v <= 0.0) return@mapNotNull null
            OnBoardReadoutItem(s.compoundId, s.label, formatAmount(s.curve, v), estimated = true)
        }.sortedBy { it.label }

    /**
     * Doses whose marks sit within [toleranceSec] of [epochSec], in time order with ties by name then ID.
     */
    fun marksNear(model: OnBoardModel, epochSec: Long, toleranceSec: Long): List<OnBoardDoseMark> =
        model.marks.filter { kotlin.math.abs(it.epochSec - epochSec) <= toleranceSec }
            .sortedWith(compareBy({ it.epochSec }, { it.label }, { it.doseId }))

    fun clearedBy(curve: PkCurveResult): Long? = when (curve) {
        is PkCurveResult.SystemicMassCurve -> curve.clearBelowThresholdEpochSec
        is PkCurveResult.EthanolBacCurve -> curve.clearedByEpochSec
        is PkCurveResult.PhaseEnvelopeCurve -> curve.offsetEndNominalEpochSec
        else -> null
    }

    fun formatAmount(curve: PkCurveResult, value: Double): String = when (curve) {
        is PkCurveResult.SystemicMassCurve -> formatCanonicalForUnit(value, curve.displayUnit)
        is PkCurveResult.EthanolBacCurve -> "${com.noop.ui.journal.JournalFormat.level(value)} g/dL"
        is PkCurveResult.PhaseEnvelopeCurve -> String.format(Locale.US, "%.0f%% intensity", (value * 100).coerceAtLeast(0.0))
        else -> String.format(Locale.US, "%.2f", value)
    }
}
