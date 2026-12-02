package com.noop.ecg

import com.noop.core.CoreEcg
import com.noop.mg.ecg.EcgPoincareAnalysis
import com.noop.mgcore.EcgAnalysis
import com.noop.mgcore.EcgBuffer
import com.noop.mgcore.EcgHonestyContract
import com.noop.mgcore.EcgSignalAnalysis
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Typed parser for SwiftCore's `CoreEcg.Detail.analysis` (`StrandAnalytics.EcgAnalysis.Result`)
 * with deterministic pure-JVM `:mg-core` fallback when `CoreRuntime` is unavailable or `analysis`
 * is `null`.
 *
 * Raw EDF+ and WFDB exports remain strictly uncalibrated (`ADU`, `countsPerMv = null`) per `MG-F08`.
 */
object CoreEcgAnalysisParser {

    const val NOMINAL_COUNTS_PER_MV: Double = 1000.0

    data class FiducialsMs(
        val pOnsetMs: Double? = null,
        val qOnsetMs: Double? = null,
        val jPointMs: Double? = null,
        val tEndMs: Double? = null,
    ) {
        val hasAny: Boolean
            get() = pOnsetMs != null || qOnsetMs != null || jPointMs != null || tEndMs != null
    }

    data class ParsedCoreEcgAnalysis(
        val meanHrBpm: Double,
        val minHrBpm: Double,
        val maxHrBpm: Double,
        val sdnnMs: Double?,
        val rmssdMs: Double?,
        val pnn50: Double?,
        val irregularBeats: Int,
        val beatsDetected: Int,
        val beatsAveraged: Int,
        val templateMv: FloatArray,
        val templateRIndex: Int,
        val fiducialsMs: FiducialsMs,
        val prMs: Double?,
        val qrsMs: Double?,
        val qtMs: Double?,
        val qtcFridericiaMs: Double?,
        val fromSwiftCore: Boolean,
    ) {
        val templateDoubleMv: List<Double>
            get() = List(templateMv.size) { templateMv[it].toDouble() }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is ParsedCoreEcgAnalysis) return false
            return meanHrBpm == other.meanHrBpm &&
                minHrBpm == other.minHrBpm &&
                maxHrBpm == other.maxHrBpm &&
                sdnnMs == other.sdnnMs &&
                rmssdMs == other.rmssdMs &&
                pnn50 == other.pnn50 &&
                irregularBeats == other.irregularBeats &&
                beatsDetected == other.beatsDetected &&
                beatsAveraged == other.beatsAveraged &&
                templateMv.contentEquals(other.templateMv) &&
                templateRIndex == other.templateRIndex &&
                fiducialsMs == other.fiducialsMs &&
                prMs == other.prMs &&
                qrsMs == other.qrsMs &&
                qtMs == other.qtMs &&
                qtcFridericiaMs == other.qtcFridericiaMs &&
                fromSwiftCore == other.fromSwiftCore
        }

        override fun hashCode(): Int {
            var result = meanHrBpm.hashCode()
            result = 31 * result + minHrBpm.hashCode()
            result = 31 * result + maxHrBpm.hashCode()
            result = 31 * result + (sdnnMs?.hashCode() ?: 0)
            result = 31 * result + (rmssdMs?.hashCode() ?: 0)
            result = 31 * result + (pnn50?.hashCode() ?: 0)
            result = 31 * result + irregularBeats
            result = 31 * result + beatsDetected
            result = 31 * result + beatsAveraged
            result = 31 * result + templateMv.contentHashCode()
            result = 31 * result + templateRIndex
            result = 31 * result + fiducialsMs.hashCode()
            result = 31 * result + (prMs?.hashCode() ?: 0)
            result = 31 * result + (qrsMs?.hashCode() ?: 0)
            result = 31 * result + (qtMs?.hashCode() ?: 0)
            result = 31 * result + (qtcFridericiaMs?.hashCode() ?: 0)
            result = 31 * result + fromSwiftCore.hashCode()
            return result
        }
    }

    /**
     * Parses [CoreEcg.Detail] using SwiftCore's delineated [CoreEcg.Analysis] when present,
     * falling back seamlessly to `:mg-core` [EcgSignalAnalysis] + [EcgPoincareAnalysis].
     */
    fun parse(
        detail: CoreEcg.Detail,
        sampleRateHz: Int = 100,
        fallbackSignal: EcgAnalysis? = null,
        fallbackPoincare: EcgPoincareAnalysis.PoincareResult? = null,
    ): ParsedCoreEcgAnalysis {
        val core = detail.analysis
        if (core != null) {
            return fromCoreAnalysis(core)
        }
        return buildFallback(
            samples = detail.samples,
            averageHrHint = detail.reading.averageHr,
            sampleRateHz = sampleRateHz,
            precomputedSignal = fallbackSignal,
            precomputedPoincare = fallbackPoincare,
        )
    }

    /**
     * Parses a raw serialized `analysis` [JSONObject] (supporting both top-level fiducial keys
     * emitted by `CoreEcg.swift` and nested `fiducials` objects), falling back to `:mg-core`
     * when [analysisJson] is `null`.
     */
    fun parseJson(
        analysisJson: JSONObject?,
        samples: List<Int?> = emptyList(),
        sampleRateHz: Int = 100,
    ): ParsedCoreEcgAnalysis {
        if (analysisJson == null) {
            return buildFallback(samples = samples, averageHrHint = null, sampleRateHz = sampleRateHz)
        }
        fun JSONObject.optFiniteDouble(key: String): Double? =
            if (has(key) && !isNull(key)) optDouble(key).takeIf { it.isFinite() } else null

        val tplArr = analysisJson.optJSONArray("template") ?: JSONArray()
        val rawTemplate = List(tplArr.length()) { idx -> tplArr.optDouble(idx, 0.0) }
        val tplMv = normalizeTemplateToMv(rawTemplate)
        val defaultRIdx = (0.35 * sampleRateHz).roundToInt().coerceIn(0, (tplMv.size - 1).coerceAtLeast(0))
        val rIdx = analysisJson.optInt("templateRIndex", defaultRIdx)
            .coerceIn(0, (tplMv.size - 1).coerceAtLeast(0))

        val nestedFid = analysisJson.optJSONObject("fiducials")
        fun fidVal(primaryKey: String, altKey: String? = null): Double? =
            analysisJson.optFiniteDouble(primaryKey)
                ?: (altKey?.let { analysisJson.optFiniteDouble(it) })
                ?: nestedFid?.optFiniteDouble(primaryKey)
                ?: (altKey?.let { nestedFid?.optFiniteDouble(it) })

        val fiducials = FiducialsMs(
            pOnsetMs = fidVal("pOnsetMs"),
            qOnsetMs = fidVal("qrsOnsetMs", "qOnsetMs"),
            jPointMs = fidVal("jPointMs"),
            tEndMs = fidVal("tEndMs"),
        )

        val meanHr = analysisJson.optFiniteDouble("meanHeartRate") ?: 0.0
        val minHr = analysisJson.optFiniteDouble("minHeartRate") ?: meanHr
        val maxHr = analysisJson.optFiniteDouble("maxHeartRate") ?: meanHr

        return ParsedCoreEcgAnalysis(
            meanHrBpm = meanHr,
            minHrBpm = minHr,
            maxHrBpm = maxHr,
            sdnnMs = analysisJson.optFiniteDouble("sdnnMs"),
            rmssdMs = analysisJson.optFiniteDouble("rmssdMs"),
            pnn50 = analysisJson.optFiniteDouble("pnn50"),
            irregularBeats = analysisJson.optInt("irregularBeats", 0).coerceAtLeast(0),
            beatsDetected = analysisJson.optInt("beatsDetected", 0).coerceAtLeast(0),
            beatsAveraged = analysisJson.optInt("beatsAveraged", 0).coerceAtLeast(0),
            templateMv = tplMv,
            templateRIndex = rIdx,
            fiducialsMs = fiducials,
            prMs = analysisJson.optFiniteDouble("prMs"),
            qrsMs = analysisJson.optFiniteDouble("qrsMs"),
            qtMs = analysisJson.optFiniteDouble("qtMs"),
            qtcFridericiaMs = analysisJson.optFiniteDouble("qtcFridericiaMs"),
            fromSwiftCore = true,
        )
    }

    private fun fromCoreAnalysis(core: CoreEcg.Analysis): ParsedCoreEcgAnalysis {
        val tplMv = normalizeTemplateToMv(core.template)
        val rIdx = core.templateRIndex.coerceIn(0, (tplMv.size - 1).coerceAtLeast(0))
        val fidMap = core.fiducialsMs.toMap()
        val fiducials = FiducialsMs(
            pOnsetMs = fidMap["P"]?.takeIf { it.isFinite() },
            qOnsetMs = fidMap["Q"]?.takeIf { it.isFinite() },
            jPointMs = fidMap["J"]?.takeIf { it.isFinite() },
            tEndMs = fidMap["T"]?.takeIf { it.isFinite() },
        )
        return ParsedCoreEcgAnalysis(
            meanHrBpm = core.meanHeartRate.takeIf { it.isFinite() } ?: 0.0,
            minHrBpm = core.minHeartRate.takeIf { it.isFinite() } ?: 0.0,
            maxHrBpm = core.maxHeartRate.takeIf { it.isFinite() } ?: 0.0,
            sdnnMs = core.sdnnMs?.takeIf { it.isFinite() },
            rmssdMs = core.rmssdMs?.takeIf { it.isFinite() },
            pnn50 = core.pnn50?.takeIf { it.isFinite() },
            irregularBeats = core.irregularBeats.coerceAtLeast(0),
            beatsDetected = core.beatsDetected.coerceAtLeast(0),
            beatsAveraged = core.beatsAveraged.coerceAtLeast(0),
            templateMv = tplMv,
            templateRIndex = rIdx,
            fiducialsMs = fiducials,
            prMs = core.prMs?.takeIf { it.isFinite() },
            qrsMs = core.qrsMs?.takeIf { it.isFinite() },
            qtMs = core.qtMs?.takeIf { it.isFinite() },
            qtcFridericiaMs = core.qtcFridericiaMs?.takeIf { it.isFinite() },
            fromSwiftCore = true,
        )
    }

    private fun buildFallback(
        samples: List<Int?>,
        averageHrHint: Int?,
        sampleRateHz: Int,
        precomputedSignal: EcgAnalysis? = null,
        precomputedPoincare: EcgPoincareAnalysis.PoincareResult? = null,
    ): ParsedCoreEcgAnalysis {
        val safeHz = sampleRateHz.coerceAtLeast(1)
        val sig = precomputedSignal ?: if (samples.isNotEmpty()) {
            EcgSignalAnalysis.analyze(EcgBuffer(safeHz, EcgHonestyContract.R17_RATE, samples))
        } else {
            EcgAnalysis(emptyList(), emptyList(), emptyList(), 0, 0.0, null)
        }
        val poincare = precomputedPoincare ?: EcgPoincareAnalysis.analyzeFromSamplesAndPeaksMs(
            samples = samples,
            sampleRateHz = safeHz,
            peaksMs = sig.peaks,
        )

        val tplMv = normalizeTemplateToMv(sig.template)
        val defaultBefore = (0.24 * safeHz).roundToInt()
        val rIdx = if (tplMv.isEmpty()) 0 else defaultBefore.coerceIn(0, tplMv.lastIndex)

        val meanHr = when {
            poincare.meanNnMs > 0.0 -> 60_000.0 / poincare.meanNnMs
            averageHrHint != null && averageHrHint > 0 -> averageHrHint.toDouble()
            else -> 0.0
        }
        val hasNnPairs = poincare.rrIntervalsMs.size >= 2

        return ParsedCoreEcgAnalysis(
            meanHrBpm = meanHr,
            minHrBpm = if (poincare.minHrBpm > 0.0) poincare.minHrBpm else meanHr,
            maxHrBpm = if (poincare.maxHrBpm > 0.0) poincare.maxHrBpm else meanHr,
            sdnnMs = if (hasNnPairs) poincare.sdnnMs else null,
            rmssdMs = if (hasNnPairs) poincare.rmssdMs else null,
            pnn50 = if (hasNnPairs) poincare.pnn50Pct else null,
            irregularBeats = poincare.ectopicOrPausePairCount,
            beatsDetected = sig.peaks.size,
            beatsAveraged = sig.templateBeats,
            templateMv = tplMv,
            templateRIndex = rIdx,
            fiducialsMs = FiducialsMs(),
            prMs = null,
            qrsMs = null,
            qtMs = null,
            qtcFridericiaMs = null,
            fromSwiftCore = false,
        )
    }

    private fun normalizeTemplateToMv(raw: List<Double>): FloatArray {
        val finite = raw.filter { it.isFinite() }
        if (finite.isEmpty()) return FloatArray(0)
        val maxAbs = finite.maxOf { abs(it) }
        val divisor = if (maxAbs > 25.0) NOMINAL_COUNTS_PER_MV else 1.0
        return FloatArray(finite.size) { i -> (finite[i] / divisor).toFloat() }
    }
}
