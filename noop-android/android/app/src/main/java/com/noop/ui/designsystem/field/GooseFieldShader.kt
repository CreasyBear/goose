package com.noop.ui.designsystem.field

import android.graphics.Bitmap
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.KineticModel
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkCurveResult
import com.noop.biohack.pk.PkDoseInput
import com.noop.biohack.pk.PkEngine
import com.noop.biohack.pk.PkSolver
import com.noop.biohack.pk.Route
import com.noop.ui.designsystem.GooseCompoundColors
import com.noop.ui.designsystem.GooseTokens
import com.noop.ui.designsystem.easeVisualOnsets
import com.noop.ui.glossary.GooseGlossary
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt

const val FIELD_SAMPLE_COUNT = 512
const val FIELD_MAX_CHANNELS = 4
const val FIELD_NORMALIZE_CLAMP = 1.5f
const val FIELD_WEEKLY_HALF_LIFE_HOURS = 48.0
const val FIELD_WEEKLY_WEIGHT = 0.45f

private const val DAY_SECONDS = 86_400L
private const val HISTORY_LOOKBACK_DAYS = 8L
private const val PIXEL_ENCODE_SCALE = 170f

@Immutable
data class PkFieldChannel(
    val compoundId: String,
    val label: String,
    val color: Color,
    val causticPhase: Float,
    val weight: Float,
    val peakInHistoryCanonical: Double,
    val displayUnitLabel: String,
    val samples: FloatArray,
    val ghostSamples: FloatArray,
    val rawCanonicalSamples: DoubleArray,
    val rawGhostCanonicalSamples: DoubleArray,
) {
    override fun equals(other: Any?): Boolean =
        this === other || (
            other is PkFieldChannel &&
                compoundId == other.compoundId &&
                label == other.label &&
                color == other.color &&
                causticPhase == other.causticPhase &&
                weight == other.weight &&
                peakInHistoryCanonical == other.peakInHistoryCanonical &&
                displayUnitLabel == other.displayUnitLabel &&
                samples.contentEquals(other.samples) &&
                ghostSamples.contentEquals(other.ghostSamples) &&
                rawCanonicalSamples.contentEquals(other.rawCanonicalSamples) &&
                rawGhostCanonicalSamples.contentEquals(other.rawGhostCanonicalSamples)
            )

    override fun hashCode(): Int {
        var result = compoundId.hashCode()
        result = 31 * result + label.hashCode()
        result = 31 * result + color.hashCode()
        result = 31 * result + causticPhase.hashCode()
        result = 31 * result + weight.hashCode()
        result = 31 * result + peakInHistoryCanonical.hashCode()
        result = 31 * result + displayUnitLabel.hashCode()
        result = 31 * result + samples.contentHashCode()
        result = 31 * result + ghostSamples.contentHashCode()
        result = 31 * result + rawCanonicalSamples.contentHashCode()
        result = 31 * result + rawGhostCanonicalSamples.contentHashCode()
        return result
    }
}

enum class PkMilestoneKind {
    WAKE,
    DOSE,
    MEAL,
    CAFFEINE_PEAK,
    NOW,
    BEDTIME,
    HR_NADIR,
    HRV_NADIR,
}

@Immutable
data class PkFieldMilestone(
    val id: String,
    val kind: PkMilestoneKind,
    val epochSec: Long,
    val xFraction: Float,
    val label: String,
    val detail: String? = null,
    val color: Color? = null,
    val isFuture: Boolean = false,
)

@Immutable
data class PkFieldDoseJewel(
    val id: String,
    val compoundId: String,
    val epochSec: Long,
    val xFraction: Float,
    val yNormalized: Float,
    val label: String,
    val color: Color,
    val isPlanned: Boolean = false,
    val isGhost: Boolean = false,
)

@Immutable
data class PkFieldSleepArc(
    val startFraction: Float,
    val endFraction: Float,
    val stages: List<Triple<Float, Float, Color>> = emptyList(),
)

@Immutable
data class PkFieldSeries(
    val windowStartEpochSec: Long,
    val windowEndEpochSec: Long,
    val sampleEpochsSec: LongArray,
    val channels: List<PkFieldChannel>,
    val milestones: List<PkFieldMilestone> = emptyList(),
    val jewels: List<PkFieldDoseJewel> = emptyList(),
    val measuredHr: List<Pair<Float, Float>> = emptyList(),
    val sleepArc: PkFieldSleepArc? = null,
    val ambientColor: Color = Color.Unspecified,
) {
    init {
        require(sampleEpochsSec.size == FIELD_SAMPLE_COUNT) {
            "timestamps must have size $FIELD_SAMPLE_COUNT"
        }
        for (i in 1 until sampleEpochsSec.size) {
            require(sampleEpochsSec[i] >= sampleEpochsSec[i - 1]) {
                "timestamps must be sorted non-decreasing"
            }
        }
    }

    /**
     * Packs up to [FIELD_MAX_CHANNELS] normalized active (`row 0`) and ghost-delta (`row 1`) values
     * into an `N x 2` ARGB_8888 integer buffer (`[0, 1.5]` -> `[0, 255]` via `* 170f`).
     */
    fun encodePixels(): IntArray {
        val pixels = IntArray(FIELD_SAMPLE_COUNT * 2)
        val c0 = channels.getOrNull(0)
        val c1 = channels.getOrNull(1)
        val c2 = channels.getOrNull(2)
        val c3 = channels.getOrNull(3)

        for (x in 0 until FIELD_SAMPLE_COUNT) {
            val r0 = encodeSampleByte(c0?.samples?.getOrNull(x) ?: 0f)
            val g0 = encodeSampleByte(c1?.samples?.getOrNull(x) ?: 0f)
            val b0 = encodeSampleByte(c2?.samples?.getOrNull(x) ?: 0f)
            val a0 = encodeSampleByte(c3?.samples?.getOrNull(x) ?: 0f)
            pixels[x] = (a0 shl 24) or (r0 shl 16) or (g0 shl 8) or b0

            val r1 = encodeSampleByte(c0?.ghostSamples?.getOrNull(x) ?: 0f)
            val g1 = encodeSampleByte(c1?.ghostSamples?.getOrNull(x) ?: 0f)
            val b1 = encodeSampleByte(c2?.ghostSamples?.getOrNull(x) ?: 0f)
            val a1 = encodeSampleByte(c3?.ghostSamples?.getOrNull(x) ?: 0f)
            pixels[FIELD_SAMPLE_COUNT + x] = (a1 shl 24) or (r1 shl 16) or (g1 shl 8) or b1
        }
        return pixels
    }

    /**
     * The rounding residual of [encodePixels] (`row 0` active, `row 1` ghost), stored as `(residual + 0.5) * 255`
     * so the shader recovers ~16-bit samples: `(coarse * 255 + fine - 0.5) / 170`. Without it an 8-bit curve
     * terraces in visible 2-3 px steps on a QHD+ panel.
     */
    fun encodeFinePixels(): IntArray {
        val pixels = IntArray(FIELD_SAMPLE_COUNT * 2)
        val rows = listOf<(PkFieldChannel) -> FloatArray>({ it.samples }, { it.ghostSamples })
        for ((row, pick) in rows.withIndex()) {
            for (x in 0 until FIELD_SAMPLE_COUNT) {
                var argb = 0
                for ((slot, shift) in intArrayOf(16, 8, 0, 24).withIndex()) {
                    val v = channels.getOrNull(slot)?.let(pick)?.getOrNull(x) ?: 0f
                    argb = argb or (encodeFineByte(v) shl shift)
                }
                pixels[row * FIELD_SAMPLE_COUNT + x] = argb
            }
        }
        return pixels
    }

    /**
     * Builds an unpremultiplied `N x 4` data bitmap (coarse active, coarse ghost, fine active, fine ghost) so
     * channel 3 (`alpha = 0` when < 4 compounds) never zeros out channels 0..2 when uploaded to AGSL via
     * `RuntimeShader.setInputBuffer`.
     */
    fun toBitmap(): Bitmap {
        val pixels = encodePixels() + encodeFinePixels()
        return Bitmap.createBitmap(FIELD_SAMPLE_COUNT, 4, Bitmap.Config.ARGB_8888).apply {
            setPremultiplied(false)
            setPixels(pixels, 0, FIELD_SAMPLE_COUNT, 0, 0, FIELD_SAMPLE_COUNT, 4)
        }
    }

    /**
     * Returns the dominant active channel (by weighted normalized contribution) and its interpolated
     * canonical amount at [xFraction].
     */
    fun sampleSummaryAt(xFraction: Float): Pair<PkFieldChannel?, Double?> {
        if (!xFraction.isFinite() || channels.isEmpty()) return null to null
        val clamped = xFraction.coerceIn(0f, 1f)
        val pos = clamped * (FIELD_SAMPLE_COUNT - 1)
        val idx0 = floor(pos).toInt().coerceIn(0, FIELD_SAMPLE_COUNT - 1)
        val idx1 = (idx0 + 1).coerceIn(0, FIELD_SAMPLE_COUNT - 1)
        val frac = (pos - idx0).toDouble()

        var bestChannel: PkFieldChannel? = null
        var bestCanonical = 0.0
        var bestScore = 0.0

        for (channel in channels) {
            val s0 = channel.samples.getOrNull(idx0) ?: 0f
            val s1 = channel.samples.getOrNull(idx1) ?: s0
            val norm = (s0 + (s1 - s0) * frac.toFloat()).coerceAtLeast(0f)

            val r0 = channel.rawCanonicalSamples.getOrNull(idx0) ?: 0.0
            val r1 = channel.rawCanonicalSamples.getOrNull(idx1) ?: r0
            val canon = (r0 + (r1 - r0) * frac).coerceAtLeast(0.0)

            val weightedScore = norm.toDouble() * channel.weight.toDouble()
            if (canon > 0.0 && (bestChannel == null || weightedScore > bestScore)) {
                bestChannel = channel
                bestCanonical = canon
                bestScore = weightedScore
            }
        }
        return if (bestChannel != null) bestChannel to bestCanonical else null to null
    }

    override fun equals(other: Any?): Boolean =
        this === other || (
            other is PkFieldSeries &&
                windowStartEpochSec == other.windowStartEpochSec &&
                windowEndEpochSec == other.windowEndEpochSec &&
                sampleEpochsSec.contentEquals(other.sampleEpochsSec) &&
                channels == other.channels &&
                milestones == other.milestones &&
                jewels == other.jewels &&
                measuredHr == other.measuredHr &&
                sleepArc == other.sleepArc &&
                ambientColor == other.ambientColor
            )

    override fun hashCode(): Int {
        var result = windowStartEpochSec.hashCode()
        result = 31 * result + windowEndEpochSec.hashCode()
        result = 31 * result + sampleEpochsSec.contentHashCode()
        result = 31 * result + channels.hashCode()
        result = 31 * result + milestones.hashCode()
        result = 31 * result + jewels.hashCode()
        result = 31 * result + measuredHr.hashCode()
        result = 31 * result + (sleepArc?.hashCode() ?: 0)
        result = 31 * result + ambientColor.hashCode()
        return result
    }

    private fun encodeSampleByte(value: Float): Int =
        if (!value.isFinite()) {
            0
        } else {
            (value.coerceIn(0f, FIELD_NORMALIZE_CLAMP) * PIXEL_ENCODE_SCALE)
                .roundToInt()
                .coerceIn(0, 255)
        }

    private fun encodeFineByte(value: Float): Int {
        if (!value.isFinite()) return 128
        val scaled = value.coerceIn(0f, FIELD_NORMALIZE_CLAMP) * PIXEL_ENCODE_SCALE
        val residual = scaled - encodeSampleByte(value)
        return ((residual + 0.5f) * 255f).roundToInt().coerceIn(0, 255)
    }
}

object PkFieldBuilder {

    fun buildDayWindowSeries(
        windowStartEpochSec: Long,
        doses: List<PkDoseInput>,
        ghostDoses: List<PkDoseInput> = emptyList(),
        mealEpochsSec: List<Long> = emptyList(),
        historyDoses: List<PkDoseInput> = doses,
        tokens: GooseTokens,
        milestones: List<PkFieldMilestone> = emptyList(),
        measuredHr: List<Pair<Float, Float>> = emptyList(),
        sleepArc: PkFieldSleepArc? = null,
    ): PkFieldSeries {
        val windowEndEpochSec = windowStartEpochSec + DAY_SECONDS
        val sampleEpochsSec = LongArray(FIELD_SAMPLE_COUNT) { idx ->
            windowStartEpochSec + (idx.toLong() * DAY_SECONDS) / (FIELD_SAMPLE_COUNT - 1)
        }
        val historyStartEpochSec = windowStartEpochSec - HISTORY_LOOKBACK_DAYS * DAY_SECONDS

        val activeById = groupDosesByCanonicalId(doses)
        val ghostById = groupDosesByCanonicalId(ghostDoses)
        val historyById = groupDosesByCanonicalId(historyDoses)
        val candidateIds = (activeById.keys + ghostById.keys).distinct()

        val candidates = ArrayList<Pair<Double, PkFieldChannel>>(candidateIds.size)
        for (compoundId in candidateIds) {
            val spec = PkCompoundCatalog.findByIdOrAlias(compoundId) ?: continue
            if (!isKineticModelSupported(spec.model)) continue

            val activeDoses = activeById[compoundId].orEmpty()
            val ghostCompoundDoses = ghostById[compoundId].orEmpty()
            val combinedDoses = activeDoses + ghostCompoundDoses
            val histCompoundDoses = historyById[compoundId].orEmpty()

            val rawActive = evaluateOnEpochs(spec, activeDoses, sampleEpochsSec, mealEpochsSec)
            val rawCombined = if (ghostCompoundDoses.isEmpty()) {
                rawActive
            } else {
                evaluateOnEpochs(spec, combinedDoses, sampleEpochsSec, mealEpochsSec)
            }
            val rawGhostDelta = DoubleArray(FIELD_SAMPLE_COUNT) { i ->
                (rawCombined[i] - rawActive[i]).coerceAtLeast(0.0)
            }

            val todayPeak = rawActive.maxOrNull() ?: 0.0
            val ghostTodayPeak = rawGhostDelta.maxOrNull() ?: 0.0
            if (todayPeak <= 0.0 && ghostTodayPeak <= 0.0) continue

            val historyPeak = evaluateHistoryPeak(
                spec = spec,
                doses = histCompoundDoses,
                startEpochSec = historyStartEpochSec,
                endEpochSec = windowEndEpochSec,
                mealEpochsSec = mealEpochsSec,
            )
            val peakInHistory = when {
                historyPeak > 0.0 -> historyPeak
                todayPeak > 0.0 -> todayPeak
                ghostTodayPeak > 0.0 -> ghostTodayPeak
                else -> 1.0
            }
            val peakShareToday = maxOf(todayPeak, ghostTodayPeak) / peakInHistory
            val denom = peakInHistory.coerceAtLeast(1e-12)
            // Drawn samples ease an instantaneous onset (ethanol) in; raw samples and every printed number do not.
            val stepSec = DAY_SECONDS / (FIELD_SAMPLE_COUNT - 1)
            val shownActive = easeVisualOnsets(rawActive, stepSec)
            val shownGhost = easeVisualOnsets(rawGhostDelta, stepSec)
            val normSamples = FloatArray(FIELD_SAMPLE_COUNT) { i ->
                (shownActive[i] / denom).toFloat().coerceIn(0f, FIELD_NORMALIZE_CLAMP)
            }
            val normGhost = FloatArray(FIELD_SAMPLE_COUNT) { i ->
                (shownGhost[i] / denom).toFloat().coerceIn(0f, FIELD_NORMALIZE_CLAMP)
            }
            val weight = if ((spec.halfLifeHours ?: 0.0) > FIELD_WEEKLY_HALF_LIFE_HOURS) {
                FIELD_WEEKLY_WEIGHT
            } else {
                1.0f
            }
            val channel = PkFieldChannel(
                compoundId = spec.id,
                label = GooseGlossary.formatCompoundName(spec.id, spec.name),
                color = GooseCompoundColors.forCompound(spec.id, tokens),
                causticPhase = stableCausticPhase(spec.id),
                weight = weight,
                peakInHistoryCanonical = peakInHistory,
                displayUnitLabel = displayUnitLabelFor(spec),
                samples = normSamples,
                ghostSamples = normGhost,
                rawCanonicalSamples = rawActive,
                rawGhostCanonicalSamples = rawGhostDelta,
            )
            candidates.add(peakShareToday to channel)
        }

        val channels = candidates
            .sortedWith(
                compareByDescending<Pair<Double, PkFieldChannel>> { it.first }
                    .thenByDescending { it.second.rawCanonicalSamples.maxOrNull() ?: 0.0 }
                    .thenBy { it.second.compoundId },
            )
            .take(FIELD_MAX_CHANNELS)
            .map { it.second }

        val channelById = channels.associateBy { it.compoundId }
        val builtMilestones = buildMilestones(
            windowStartEpochSec = windowStartEpochSec,
            windowEndEpochSec = windowEndEpochSec,
            sampleEpochsSec = sampleEpochsSec,
            doses = doses,
            mealEpochsSec = mealEpochsSec,
            channels = channels,
            callerMilestones = milestones,
            tokens = tokens,
        )
        val builtJewels = buildJewels(
            windowStartEpochSec = windowStartEpochSec,
            windowEndEpochSec = windowEndEpochSec,
            doses = doses,
            ghostDoses = ghostDoses,
            channelById = channelById,
            tokens = tokens,
        )

        val ambient = channels.firstOrNull()?.color ?: tokens.ambientLunar
        return PkFieldSeries(
            windowStartEpochSec = windowStartEpochSec,
            windowEndEpochSec = windowEndEpochSec,
            sampleEpochsSec = sampleEpochsSec,
            channels = channels,
            milestones = builtMilestones,
            jewels = builtJewels,
            measuredHr = measuredHr,
            sleepArc = sleepArc,
            ambientColor = ambient,
        )
    }

    private fun groupDosesByCanonicalId(doses: List<PkDoseInput>): Map<String, List<PkDoseInput>> {
        if (doses.isEmpty()) return emptyMap()
        val map = LinkedHashMap<String, MutableList<PkDoseInput>>()
        for (dose in doses) {
            if (dose.doseUnknown) continue
            val spec = PkCompoundCatalog.findByIdOrAlias(dose.compoundId) ?: continue
            if (dose.quantity.family != spec.unitFamily || dose.quantity.toCanonical() <= 0.0) continue
            map.getOrPut(spec.id) { ArrayList() }.add(dose)
        }
        return map
    }

    private fun isKineticModelSupported(model: KineticModel): Boolean = when (model) {
        is KineticModel.Bateman1Comp,
        is KineticModel.BimodalRelease,
        is KineticModel.SaturableEthanol,
        is KineticModel.PhaseEnvelope,
        -> true
        is KineticModel.TissueSaturation,
        is KineticModel.HomeostaticIntake,
        is KineticModel.TissueStore,
        -> false
    }

    private fun displayUnitLabelFor(spec: PkCompoundSpec): String = when (spec.model) {
        is KineticModel.SaturableEthanol -> "g/dL"
        is KineticModel.PhaseEnvelope -> "%"
        else -> spec.defaultDose.unit.symbol
    }

    private fun evaluateOnEpochs(
        spec: PkCompoundSpec,
        doses: List<PkDoseInput>,
        epochsSec: LongArray,
        mealEpochsSec: List<Long>,
    ): DoubleArray {
        val out = DoubleArray(epochsSec.size)
        if (doses.isEmpty() || epochsSec.isEmpty()) return out
        return when (val m = spec.model) {
            is KineticModel.Bateman1Comp -> evaluateBatemanOnEpochs(m, doses, epochsSec, mealEpochsSec)
            is KineticModel.BimodalRelease -> evaluateBimodalOnEpochs(m, doses, epochsSec)
            is KineticModel.SaturableEthanol,
            is KineticModel.PhaseEnvelope,
            -> interpolateEngineCurve(spec, doses, epochsSec, mealEpochsSec)
            else -> out
        }
    }

    private fun evaluateBatemanOnEpochs(
        model: KineticModel.Bateman1Comp,
        doses: List<PkDoseInput>,
        epochsSec: LongArray,
        mealEpochsSec: List<Long>,
    ): DoubleArray {
        val out = DoubleArray(epochsSec.size)
        for (dose in doses) {
            val canonical = dose.quantity.toCanonical()
            if (canonical <= 0.0) continue
            val effectiveHalfLife = dose.overrideHalfLifeHours ?: model.halfLifeHours
            val fedActive = model.fedEffect != null && PkSolver.isDoseFed(dose, mealEpochsSec)
            val effectiveTmax = when {
                dose.route == Route.IV_BOLUS -> 0.0
                fedActive -> model.timeToPeakHours * model.fedEffect!!.tmaxMultiplier
                else -> model.timeToPeakHours
            }
            val lagHours = if (dose.route == Route.IV_BOLUS || !fedActive) 0.0 else model.fedEffect!!.lagHours
            val solved = PkSolver.solveAbsorptionRateKa(effectiveTmax, effectiveHalfLife)
            for (i in epochsSec.indices) {
                val t = epochsSec[i]
                if (t < dose.takenAtEpochSec) continue
                val elapsedHours = (t - dose.takenAtEpochSec) / 3600.0
                out[i] += PkSolver.batemanCentral(
                    doseCanonical = canonical,
                    bioavailability = model.bioavailability,
                    kaPerHour = solved.kaPerHour,
                    kePerHour = solved.kePerHour,
                    elapsedHours = elapsedHours,
                    lagHours = lagHours,
                )
            }
        }
        return out
    }

    private fun evaluateBimodalOnEpochs(
        model: KineticModel.BimodalRelease,
        doses: List<PkDoseInput>,
        epochsSec: LongArray,
    ): DoubleArray {
        val out = DoubleArray(epochsSec.size)
        for (dose in doses) {
            val canonical = dose.quantity.toCanonical()
            if (canonical <= 0.0) continue
            val effectiveHalfLife = dose.overrideHalfLifeHours ?: model.halfLifeHours
            val effectiveModel = if (effectiveHalfLife == model.halfLifeHours) {
                model
            } else {
                model.copy(halfLifeHours = effectiveHalfLife)
            }
            for (i in epochsSec.indices) {
                val t = epochsSec[i]
                if (t < dose.takenAtEpochSec) continue
                val elapsedHours = (t - dose.takenAtEpochSec) / 3600.0
                out[i] += PkSolver.bimodalCentral(canonical, effectiveModel, elapsedHours)
            }
        }
        return out
    }

    private fun interpolateEngineCurve(
        spec: PkCompoundSpec,
        doses: List<PkDoseInput>,
        epochsSec: LongArray,
        mealEpochsSec: List<Long>,
    ): DoubleArray {
        val out = DoubleArray(epochsSec.size)
        val result = PkEngine.evaluateCurve(
            compound = spec,
            doses = doses,
            startEpochSec = epochsSec.first(),
            endEpochSec = epochsSec.last(),
            stepSec = 300L,
            mealEpochsSec = mealEpochsSec,
        )
        val rawPts: List<Pair<Long, Double>> = when (result) {
            is PkCurveResult.EthanolBacCurve -> result.points.map { it.epochSec to it.michaelisMentenGdL }
            is PkCurveResult.PhaseEnvelopeCurve -> result.points.map { it.epochSec to it.centralCanonical * 100.0 }
            is PkCurveResult.SystemicMassCurve -> result.points.map { it.epochSec to it.centralCanonical }
            else -> emptyList()
        }
        if (rawPts.isEmpty()) return out
        var ptr = 0
        for (i in epochsSec.indices) {
            val t = epochsSec[i]
            while (ptr + 1 < rawPts.size && rawPts[ptr + 1].first < t) ptr++
            val p0 = rawPts[ptr]
            val p1 = rawPts.getOrNull(ptr + 1)
            out[i] = if (p1 == null || p1.first <= p0.first) {
                p0.second
            } else {
                val frac = ((t - p0.first).toDouble() / (p1.first - p0.first)).coerceIn(0.0, 1.0)
                p0.second + (p1.second - p0.second) * frac
            }
        }
        return out
    }

    private fun evaluateHistoryPeak(
        spec: PkCompoundSpec,
        doses: List<PkDoseInput>,
        startEpochSec: Long,
        endEpochSec: Long,
        mealEpochsSec: List<Long>,
    ): Double {
        if (doses.isEmpty() || endEpochSec < startEpochSec) return 0.0
        val result = PkEngine.evaluateCurve(
            compound = spec,
            doses = doses,
            startEpochSec = startEpochSec,
            endEpochSec = endEpochSec,
            stepSec = 900L,
            mealEpochsSec = mealEpochsSec,
        )
        return when (result) {
            is PkCurveResult.SystemicMassCurve -> result.peakCanonical
            is PkCurveResult.EthanolBacCurve -> result.peakMichaelisMentenBacGdL
            is PkCurveResult.PhaseEnvelopeCurve -> result.peakIntensity * 100.0
            else -> 0.0
        }
    }

    private fun buildMilestones(
        windowStartEpochSec: Long,
        windowEndEpochSec: Long,
        sampleEpochsSec: LongArray,
        doses: List<PkDoseInput>,
        mealEpochsSec: List<Long>,
        channels: List<PkFieldChannel>,
        callerMilestones: List<PkFieldMilestone>,
        tokens: GooseTokens,
    ): List<PkFieldMilestone> {
        val out = callerMilestones.toMutableList()
        val existingIds = out.mapTo(HashSet()) { it.id }

        for (dose in doses) {
            if (dose.takenAtEpochSec !in windowStartEpochSec..windowEndEpochSec) continue
            val hasNearDose = out.any {
                it.id == dose.id || (it.kind == PkMilestoneKind.DOSE && abs(it.epochSec - dose.takenAtEpochSec) <= 60L)
            }
            if (!hasNearDose && existingIds.add("dose_${dose.id}")) {
                val spec = PkCompoundCatalog.findByIdOrAlias(dose.compoundId)
                val name = GooseGlossary.formatCompoundName(spec?.id ?: dose.compoundId, spec?.name ?: dose.compoundId)
                val xFrac = ((dose.takenAtEpochSec - windowStartEpochSec).toDouble() / DAY_SECONDS).toFloat().coerceIn(0f, 1f)
                out.add(
                    PkFieldMilestone(
                        id = "dose_${dose.id}",
                        kind = PkMilestoneKind.DOSE,
                        epochSec = dose.takenAtEpochSec,
                        xFraction = xFrac,
                        label = name,
                        detail = if (dose.doseUnknown) null else dose.quantity.formatCompact(),
                        color = GooseCompoundColors.forCompound(spec?.id ?: dose.compoundId, tokens),
                        isFuture = false,
                    ),
                )
            }
        }

        for (mealSec in mealEpochsSec) {
            if (mealSec !in windowStartEpochSec..windowEndEpochSec) continue
            val hasNearMeal = out.any { it.kind == PkMilestoneKind.MEAL && abs(it.epochSec - mealSec) <= 60L }
            if (!hasNearMeal && existingIds.add("meal_$mealSec")) {
                val xFrac = ((mealSec - windowStartEpochSec).toDouble() / DAY_SECONDS).toFloat().coerceIn(0f, 1f)
                out.add(
                    PkFieldMilestone(
                        id = "meal_$mealSec",
                        kind = PkMilestoneKind.MEAL,
                        epochSec = mealSec,
                        xFraction = xFrac,
                        label = "meal",
                        color = tokens.signalFoodWarm,
                    ),
                )
            }
        }

        val hasCaffeinePeak = out.any { it.kind == PkMilestoneKind.CAFFEINE_PEAK }
        val caffeineChannel = channels.firstOrNull { it.compoundId == PkCompoundCatalog.CAFFEINE.id }
        if (!hasCaffeinePeak && caffeineChannel != null) {
            val activePeakIdx = caffeineChannel.rawCanonicalSamples.indices
                .maxByOrNull { caffeineChannel.rawCanonicalSamples[it] }
                ?.takeIf { caffeineChannel.rawCanonicalSamples[it] > 0.0 }
            val peakIdx = activePeakIdx ?: caffeineChannel.rawGhostCanonicalSamples.indices
                .maxByOrNull { caffeineChannel.rawGhostCanonicalSamples[it] }
                ?.takeIf { caffeineChannel.rawGhostCanonicalSamples[it] > 0.0 }
            if (peakIdx != null) {
                val peakEpoch = sampleEpochsSec[peakIdx]
                val peakAmount = if (activePeakIdx != null) {
                    caffeineChannel.rawCanonicalSamples[peakIdx]
                } else {
                    caffeineChannel.rawGhostCanonicalSamples[peakIdx]
                }
                val xFrac = (peakIdx.toFloat() / (FIELD_SAMPLE_COUNT - 1)).coerceIn(0f, 1f)
                out.add(
                    PkFieldMilestone(
                        id = "caffeine_peak_$peakEpoch",
                        kind = PkMilestoneKind.CAFFEINE_PEAK,
                        epochSec = peakEpoch,
                        xFraction = xFrac,
                        label = "caffeine peak est.",
                        detail = "${formatCanonicalCompact(peakAmount, DoseUnit.MG)} est.",
                        color = caffeineChannel.color,
                        isFuture = activePeakIdx == null,
                    ),
                )
            }
        }

        out.sortBy { it.epochSec }
        return out
    }

    private fun buildJewels(
        windowStartEpochSec: Long,
        windowEndEpochSec: Long,
        doses: List<PkDoseInput>,
        ghostDoses: List<PkDoseInput>,
        channelById: Map<String, PkFieldChannel>,
        tokens: GooseTokens,
    ): List<PkFieldDoseJewel> {
        val jewels = ArrayList<PkFieldDoseJewel>(doses.size + ghostDoses.size)
        fun appendDose(dose: PkDoseInput, isGhost: Boolean) {
            if (dose.takenAtEpochSec !in windowStartEpochSec..windowEndEpochSec) return
            val spec = PkCompoundCatalog.findByIdOrAlias(dose.compoundId)
            val cid = spec?.id ?: dose.compoundId
            val xFrac = ((dose.takenAtEpochSec - windowStartEpochSec).toDouble() / DAY_SECONDS).toFloat().coerceIn(0f, 1f)
            val ch = channelById[cid]
            val idx = (xFrac * (FIELD_SAMPLE_COUNT - 1)).roundToInt().coerceIn(0, FIELD_SAMPLE_COUNT - 1)
            val yNorm = if (ch != null) {
                val base = ch.samples[idx]
                val extra = if (isGhost) ch.ghostSamples[idx] else 0f
                (((base + extra) * ch.weight) / FIELD_NORMALIZE_CLAMP).coerceIn(0f, 1f)
            } else {
                0f
            }
            val name = GooseGlossary.formatCompoundName(cid, spec?.name ?: dose.compoundId)
            val label = if (dose.doseUnknown) name else "$name ${dose.quantity.formatCompact()}"
            jewels.add(
                PkFieldDoseJewel(
                    id = if (isGhost) "ghost_${dose.id}" else dose.id,
                    compoundId = cid,
                    epochSec = dose.takenAtEpochSec,
                    xFraction = xFrac,
                    yNormalized = yNorm,
                    label = label,
                    color = ch?.color ?: GooseCompoundColors.forCompound(cid, tokens),
                    isPlanned = !isGhost && dose.scheduleId != null,
                    isGhost = isGhost,
                ),
            )
        }
        for (d in doses) appendDose(d, isGhost = false)
        for (g in ghostDoses) appendDose(g, isGhost = true)
        jewels.sortBy { it.epochSec }
        return jewels
    }

    private fun stableCausticPhase(compoundId: String): Float {
        var h = -0x7ee3623b // FNV-1a 32-bit
        for (ch in compoundId) {
            h = (h xor ch.code) * 0x01000193
        }
        val unit = ((h ushr 8) and 0xFFFFFF).toFloat() / 16777216f
        return unit * (2.0 * PI).toFloat()
    }

    private fun formatCanonicalCompact(amount: Double, unit: DoseUnit): String {
        val safe = amount.coerceAtLeast(0.0)
        val formatted = when {
            safe >= 100.0 -> String.format(Locale.US, "%.0f", safe)
            safe >= 10.0 -> String.format(Locale.US, "%.1f", safe)
            else -> String.format(Locale.US, "%.2f", safe)
        }.let { if (it.contains('.')) it.trimEnd('0').trimEnd('.') else it }
        return "$formatted ${unit.symbol}"
    }
}

/**
 * Android 13+ AGSL shader for the Neural-Cortex Spectral Field:
 * - Row 0 / Row 1 `256 x 2` unpremultiplied data sampling (channels 0..3 active + ghost delta)
 * - `fil(...)` caustic filament core + soft volumetric aura + bedtime `bedX` refraction
 * - Crisp NOW & bedtime horizon planes with atmospheric glow
 * - Dynamic foveation spotlight `focusReticle` + soft tonemap `1.0 - exp(-col * 1.4)` + `#030406` floor
 */
const val GOOSE_FIELD_AGSL = """
uniform shader uDataTex;
uniform float2 uRes;
uniform float uTexels;
uniform float uDensity;
uniform float uTime;
uniform float uNowX;
uniform float uBedX;
uniform float uFocusX;
uniform float uFocusY;
uniform float uFocusStrength;
uniform float uPureOled;
uniform float uHighContrast;
uniform float uHasGhost;
uniform float uBaseY;
uniform float uSpanY;
uniform float uNormScale;
uniform float4 uColor0;
uniform float4 uColor1;
uniform float4 uColor2;
uniform float4 uColor3;
uniform float4 uAmbientColor;
uniform float4 uNowColor;
uniform float4 uBedColor;
uniform float4 uPhases;

// One sample column of all four channels, decoded from the coarse row plus its fine residual row (~16 bit).
float4 texel(float i, float row) {
    float ii = clamp(i, 0.0, uTexels - 1.0) + 0.5;
    float4 coarse = float4(uDataTex.eval(float2(ii, row + 0.5)));
    float4 fine = float4(uDataTex.eval(float2(ii, row + 2.5)));
    return max(coarse * 255.0 + fine - 0.5, float4(0.0)) / 170.0;
}

// Uniform Catmull-Rom through four sample columns (mirrors catmullRom / catmullRomSlope in CurveGeometry.kt).
float4 crValue(float4 p0, float4 p1, float4 p2, float4 p3, float t) {
    float t2 = t * t;
    return 0.5 * (2.0 * p1 + (p2 - p0) * t + (2.0 * p0 - 5.0 * p1 + 4.0 * p2 - p3) * t2 + (3.0 * p1 - p0 - 3.0 * p2 + p3) * t2 * t);
}

float4 crSlope(float4 p0, float4 p1, float4 p2, float4 p3, float t) {
    return 0.5 * ((p2 - p0) + 2.0 * (2.0 * p0 - 5.0 * p1 + 4.0 * p2 - p3) * t + 3.0 * (3.0 * p1 - p0 - 3.0 * p2 + p3) * t * t);
}

// Pixel distance from this fragment to the curve, measured perpendicular to it (perpendicularCurveDistance), but
// never closer than the local tangent can reach within one sample cell, so a steep rise does not light its column.
float curveDistancePx(float yNorm, float yCurve, float slopePerPx, float weight, float safeScale, float spanY, float resY, float cellPx) {
    float slope = slopePerPx * weight / safeScale * spanY * resY;
    float dy = abs(yNorm - yCurve) * resY;
    return max(dy * inversesqrt(1.0 + slope * slope), dy - abs(slope) * cellPx);
}

float3 fil(
    float yNorm,
    float val,
    float valSlope,
    float ghost,
    float ghostSlope,
    float x,
    float futureDim,
    float bedRefract,
    float time,
    float phase,
    float3 color,
    float weight,
    float hc,
    float baseY,
    float spanY,
    float normScale,
    float resY,
    float density,
    float cellPx
) {
    if (weight <= 0.001 || (val <= 0.001 && ghost <= 0.002)) {
        return float3(0.0);
    }

    float safeScale = max(normScale, 0.0001);
    float haloScale = mix(1.0, 0.40, hc);
    float coreHalfPx = 2.9 * density;
    float hairHalfPx = 0.55 * density;
    float3 col = float3(0.0);

    if (val > 0.001) {
        float hActive = clamp((val * weight) / safeScale, 0.0, 1.0);
        float yCurve = baseY - hActive * spanY;
        float dPx = curveDistancePx(yNorm, yCurve, valSlope, weight, safeScale, spanY, resY, cellPx);
        float d = dPx / resY;
        if (d < 0.42) {
            float caustic = 0.90 + 0.10 * sin(x * 18.0 - time * 1.35 + phase + bedRefract * 4.0);
            float coreGain = mix(0.95, 1.20, hc);
            float dc = dPx / coreHalfPx * 3.0;
            float core = 0.0;
            if (dc < 3.0) {
                float t = 1.0 - dc * dc * 0.111111;
                core = t * t * coreGain;
            }
            float hair = (1.0 - smoothstep(hairHalfPx - 0.6, hairHalfPx + 0.6, dPx)) * 0.45 * coreGain;
            float innerHalo = (d < 0.30) ? ((0.24 * haloScale) / (1.0 + d * 20.0 + d * d * 200.0)) : 0.0;
            float outerHalo = (0.07 * haloScale) / (1.0 + d * 6.0 + d * d * 18.0);
            float bedTerm = (bedRefract > 0.001 && d < 0.30) ? (bedRefract * 0.25 / (1.0 + d * 14.0 + d * d * 98.0)) : 0.0;
            float activeMask = smoothstep(0.002, 0.015, val);
            col += color * (core + hair + innerHalo + outerHalo + bedTerm) * caustic * futureDim * activeMask;
        }
    }

    if (ghost > 0.002) {
        float hGhost = clamp(((val + ghost) * weight) / safeScale, 0.0, 1.0);
        float yGhost = baseY - hGhost * spanY;
        float dgPx = curveDistancePx(yNorm, yGhost, valSlope + ghostSlope, weight, safeScale, spanY, resY, cellPx);
        float dg = dgPx / resY;
        if (dg < 0.32) {
            float dash = 0.55 + 0.45 * sin(x * 92.0 - time * 2.8 + phase);
            float dgc = dgPx / coreHalfPx * 2.4;
            float gCore = 0.0;
            if (dgc < 3.0) {
                float tg = 1.0 - dgc * dgc * 0.111111;
                gCore = tg * tg * 0.50;
            }
            float gHalo = (0.12 * haloScale) / (1.0 + dg * 16.0 + dg * dg * 128.0);
            col += color * ((gCore + gHalo) * dash);
        }
    }

    return col;
}

float3 focusReticle(
    float3 col,
    float2 fragCoord,
    float2 focusPx,
    float focusStrength,
    float hc
) {
    if (focusStrength <= 0.001) {
        return col;
    }
    float distPx = length(fragCoord - focusPx);
    float inside = 1.0 - smoothstep(40.0, 150.0, distPx);
    float peripheralMin = mix(0.32, 0.75, hc);
    float attenuation = mix(1.0, mix(peripheralMin, 1.12, inside), focusStrength);
    float d2 = (distPx * distPx) / 6400.0;
    float bloom = (d2 < 8.0) ? (0.08 * focusStrength / (1.0 + d2 + 0.5 * d2 * d2)) : 0.0;
    return col * attenuation + float3(bloom);
}

half4 main(float2 fragCoord) {
    float2 res = max(uRes, float2(1.0));
    float2 uv = clamp(fragCoord / res, float2(0.0), float2(1.0));

    // Continuous Catmull-Rom between sample columns: no nearest-texel stair-steps at any panel density.
    float span = max(uTexels - 1.0, 1.0);
    float tx = uv.x * span;
    float i1 = floor(tx);
    float ft = tx - i1;
    float perPx = span / res.x;
    float4 a0 = texel(i1 - 1.0, 0.0);
    float4 a1 = texel(i1, 0.0);
    float4 a2 = texel(i1 + 1.0, 0.0);
    float4 a3 = texel(i1 + 2.0, 0.0);
    float4 sActive = max(crValue(a0, a1, a2, a3, ft), float4(0.0));
    float4 dActive = crSlope(a0, a1, a2, a3, ft) * perPx;
    float4 sGhost = float4(0.0);
    float4 dGhost = float4(0.0);
    if (uHasGhost > 0.5) {
        float4 g0 = texel(i1 - 1.0, 1.0);
        float4 g1 = texel(i1, 1.0);
        float4 g2 = texel(i1 + 1.0, 1.0);
        float4 g3 = texel(i1 + 2.0, 1.0);
        sGhost = max(crValue(g0, g1, g2, g3, ft), float4(0.0));
        dGhost = crSlope(g0, g1, g2, g3, ft) * perPx;
    }

    float3 voidFloor = mix(float3(3.0 / 255.0, 4.0 / 255.0, 6.0 / 255.0), float3(0.0), uPureOled);
    float3 col = float3(0.0);

    if (uPureOled < 0.5) {
        float2 aDelta = uv - float2(clamp(uNowX, 0.0, 1.0), 0.72);
        float aR2 = aDelta.x * aDelta.x * 3.5 + aDelta.y * aDelta.y * 5.0;
        float aGlow = 1.0 / (1.0 + aR2 + 0.5 * aR2 * aR2);
        col += uAmbientColor.rgb * (aGlow * 0.16 * (1.0 - uPureOled));
    }

    float futureDim = mix(1.0, 0.50, smoothstep(uNowX - 0.006, uNowX + 0.006, uv.x));
    float bedRefract = 0.0;
    if (uBedX >= 0.0 && uBedX <= 1.0) {
        float bx = (uv.x - uBedX) * 26.0;
        float bx2 = bx * bx;
        if (bx2 < 12.0) {
            bedRefract = 0.22 / (1.0 + bx2 + 0.5 * bx2 * bx2);
        }
    }

    if (uColor0.a > 0.001) {
        col += fil(uv.y, sActive.r, dActive.r, sGhost.r, dGhost.r, uv.x, futureDim, bedRefract, uTime, uPhases.x, uColor0.rgb, uColor0.a, uHighContrast, uBaseY, uSpanY, uNormScale, res.y, uDensity, 1.0 / perPx);
    }
    if (uColor1.a > 0.001) {
        col += fil(uv.y, sActive.g, dActive.g, sGhost.g, dGhost.g, uv.x, futureDim, bedRefract, uTime, uPhases.y, uColor1.rgb, uColor1.a, uHighContrast, uBaseY, uSpanY, uNormScale, res.y, uDensity, 1.0 / perPx);
    }
    if (uColor2.a > 0.001) {
        col += fil(uv.y, sActive.b, dActive.b, sGhost.b, dGhost.b, uv.x, futureDim, bedRefract, uTime, uPhases.z, uColor2.rgb, uColor2.a, uHighContrast, uBaseY, uSpanY, uNormScale, res.y, uDensity, 1.0 / perPx);
    }
    if (uColor3.a > 0.001) {
        col += fil(uv.y, sActive.a, dActive.a, sGhost.a, dGhost.a, uv.x, futureDim, bedRefract, uTime, uPhases.w, uColor3.rgb, uColor3.a, uHighContrast, uBaseY, uSpanY, uNormScale, res.y, uDensity, 1.0 / perPx);
    }

    if (uNowX >= 0.0 && uNowX <= 1.0) {
        float dxNow = abs(fragCoord.x - uNowX * res.x);
        if (dxNow < 64.0) {
            float nowHair = (dxNow < 3.0) ? (0.72 / (1.0 + dxNow * dxNow * 1.6)) : 0.0;
            float tNow = 1.0 - dxNow * 0.015625;
            float nowGlow = tNow * tNow * 0.14 * (1.0 - uPureOled);
            col += uNowColor.rgb * (nowHair + nowGlow);
        }
    }

    if (uBedX >= 0.0 && uBedX <= 1.0) {
        float dxBed = abs(fragCoord.x - uBedX * res.x);
        if (dxBed < 64.0) {
            float bedHair = (dxBed < 3.0) ? (0.68 / (1.0 + dxBed * dxBed * 1.6)) : 0.0;
            float tBed = 1.0 - dxBed * 0.015625;
            float bedGlow = tBed * tBed * 0.14 * (1.0 - uPureOled);
            col += uBedColor.rgb * (bedHair + bedGlow);
        }
    }

    col = focusReticle(col, fragCoord, float2(uFocusX, uFocusY), uFocusStrength, uHighContrast);

    float3 mapped = (col * 1.4) / (float3(1.0) + col * 1.15);
    float3 finalRgb = clamp(max(mapped, voidFloor), float3(0.0), float3(1.0));
    return half4(half3(finalRgb), half(1.0));
}
"""
