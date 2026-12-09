package com.noop.ui.device

import java.util.Locale
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import com.noop.ecg.CoreEcgAnalysisParser
import com.noop.mg.ecg.EcgPoincareAnalysis
import kotlin.math.roundToInt

internal enum class EcgViewerLens(val label: String) {
    POINCARE("R-R Geometry"),
    MEDIAN_BEAT("Median Beat"),
}

@Immutable
internal data class FiducialMarkerUi(
    val label: String,
    val xFraction: Float,
    val offsetMsText: String,
)

@Immutable
internal data class EcgDualLensUiModel(
    val poincare: EcgPoincareAnalysis.PoincareResult,
    val sd1Text: String,
    val sd2Text: String,
    val ratioText: String,
    val sdnnText: String,
    val rmssdText: String,
    val stabilityHeadline: String,
    val stabilityDetail: String,
    val templateSamplesMv: List<Float>,
    val rPeakFraction: Float?,
    val fiducialMarkers: List<FiducialMarkerUi>,
    val beatsSummaryText: String,
    val prText: String,
    val qrsText: String,
    val qtcText: String,
    val aliasPowerText: String,
    val fromSwiftCore: Boolean,
)

internal fun buildEcgDualLensUiModel(
    parsed: CoreEcgAnalysisParser.ParsedCoreEcgAnalysis,
    poincare: EcgPoincareAnalysis.PoincareResult,
    mainsFraction: Double?,
    sampleRateHz: Int = 100,
): EcgDualLensUiModel {
    val hasCleanPairs = poincare.rrIntervalsMs.size >= 2
    val sd1Str = if (hasCleanPairs) String.format(Locale.US, "%.1f ms", poincare.sd1Ms) else "—"
    val sd2Str = if (hasCleanPairs) String.format(Locale.US, "%.1f ms", poincare.sd2Ms) else "—"
    val ratioStr = if (hasCleanPairs && poincare.sd2Ms > 1e-6) {
        String.format(Locale.US, "%.2f", poincare.sd1Sd2Ratio)
    } else "—"
    val sdnnVal = parsed.sdnnMs ?: poincare.sdnnMs.takeIf { hasCleanPairs }
    val rmssdVal = parsed.rmssdMs ?: poincare.rmssdMs.takeIf { hasCleanPairs }

    val tpl = parsed.templateMv.toList()
    val denom = (tpl.size - 1).coerceAtLeast(1).toFloat()
    val safeHz = sampleRateHz.coerceAtLeast(1).toDouble()
    val rFrac = if (tpl.size >= 2) (parsed.templateRIndex.coerceIn(0, tpl.lastIndex) / denom) else null

    fun markerFor(tag: String, offsetMs: Double?): FiducialMarkerUi? {
        if (offsetMs == null || !offsetMs.isFinite() || tpl.size < 2) return null
        val samplePos = parsed.templateRIndex.toDouble() + (offsetMs / 1000.0) * safeHz
        if (samplePos < 0.0 || samplePos > tpl.lastIndex.toDouble()) return null
        val frac = (samplePos.toFloat() / denom).coerceIn(0f, 1f)
        val sign = if (offsetMs >= 0.0) "+" else "−"
        return FiducialMarkerUi(
            label = tag,
            xFraction = frac,
            offsetMsText = "$sign${kotlin.math.abs(offsetMs.roundToInt())} ms",
        )
    }

    val markers = listOfNotNull(
        markerFor("P", parsed.fiducialsMs.pOnsetMs),
        markerFor("Q", parsed.fiducialsMs.qOnsetMs),
        markerFor("J", parsed.fiducialsMs.jPointMs),
        markerFor("T", parsed.fiducialsMs.tEndMs),
    )

    val beatsSummary = when {
        parsed.beatsAveraged > 0 && parsed.beatsDetected > 0 ->
            "${parsed.beatsAveraged} of ${parsed.beatsDetected} beats"
        parsed.beatsAveraged > 0 -> "${parsed.beatsAveraged} beats"
        else -> "0 beats"
    }

    return EcgDualLensUiModel(
        poincare = poincare,
        sd1Text = sd1Str,
        sd2Text = sd2Str,
        ratioText = ratioStr,
        sdnnText = sdnnVal?.let { "${it.roundToInt()} ms" } ?: "—",
        rmssdText = rmssdVal?.let { "${it.roundToInt()} ms" } ?: "—",
        stabilityHeadline = poincare.summary.headline,
        stabilityDetail = poincare.summary.detail,
        templateSamplesMv = tpl,
        rPeakFraction = rFrac,
        fiducialMarkers = markers,
        beatsSummaryText = beatsSummary,
        prText = parsed.prMs?.let { "${it.roundToInt()} ms" } ?: "—",
        qrsText = parsed.qrsMs?.let { "${it.roundToInt()} ms" } ?: "—",
        qtcText = parsed.qtcFridericiaMs?.let { "${it.roundToInt()} ms" } ?: "—",
        aliasPowerText = mainsFraction?.let { String.format(Locale.US, "%.1f%%", it * 100.0) } ?: "—",
        fromSwiftCore = parsed.fromSwiftCore,
    )
}

/**
 * Dual-lens cardiac geometry instrument panel (`Poincaré SD1/SD2` · `Annotated Median PQRST Beat`).
 * Isolated in its own leaf file so `GooseEcgViewerScreen` stays well below the 200-local ART budget.
 */
