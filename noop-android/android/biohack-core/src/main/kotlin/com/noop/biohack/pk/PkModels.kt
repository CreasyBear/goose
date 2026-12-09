package com.noop.biohack.pk

import com.noop.biohack.DoseEvent
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale

/**
 * Dimensional family for compound doses. Arithmetic across incompatible families
 * (for example summing Vitamin D3 `IU` with Caffeine `mg`) is structurally rejected.
 */
enum class UnitFamily {
    MASS,
    VOLUME,
    ACTIVITY,
}

/**
 * Strongly typed dose unit anchored to a single [UnitFamily] and canonical conversion factor:
 * - [UnitFamily.MASS] -> milligrams (`mg`)
 * - [UnitFamily.VOLUME] -> milliliters (`mL`)
 * - [UnitFamily.ACTIVITY] -> international units (`IU`)
 */
enum class DoseUnit(
    val symbol: String,
    val family: UnitFamily,
    val toCanonicalFactor: Double,
) {
    MCG("µg", UnitFamily.MASS, 0.001),
    MG("mg", UnitFamily.MASS, 1.0),
    G("g", UnitFamily.MASS, 1_000.0),
    ML("mL", UnitFamily.VOLUME, 1.0),
    IU("IU", UnitFamily.ACTIVITY, 1.0),
    ;

    companion object {
        fun fromCodeOrDefault(raw: String?, default: DoseUnit = MG): DoseUnit {
            if (raw.isNullOrBlank()) return default
            val normalized = raw.trim().lowercase(Locale.US)
            return when (normalized) {
                "mcg", "ug", "µg" -> MCG
                "mg" -> MG
                "g", "gm" -> G
                "ml" -> ML
                "iu" -> IU
                else -> entries.firstOrNull { it.name.equals(raw.trim(), ignoreCase = true) } ?: default
            }
        }
    }
}

/**
 * Immutable typed dose amount enforcing strict [UnitFamily] isolation.
 */
data class DoseQuantity(
    val amount: Double,
    val unit: DoseUnit,
) {
    init {
        require(amount.isFinite() && amount >= 0.0) { "Dose amount must be finite and >= 0" }
    }

    val family: UnitFamily get() = unit.family

    /** Converts this quantity into the canonical unit of its [UnitFamily] (`mg`, `mL`, or `IU`). */
    fun toCanonical(): Double = amount * unit.toCanonicalFactor

    /** Converts this quantity into another [targetUnit] within the same [UnitFamily]. */
    fun convertTo(targetUnit: DoseUnit): DoseQuantity {
        require(this.family == targetUnit.family) {
            "Illegal cross-family unit conversion: ${this.unit.symbol} (${this.family}) -> ${targetUnit.symbol} (${targetUnit.family})"
        }
        return DoseQuantity(toCanonical() / targetUnit.toCanonicalFactor, targetUnit)
    }

    operator fun plus(other: DoseQuantity): DoseQuantity {
        require(this.family == other.family) {
            "Illegal cross-family dose sum: ${this.unit.symbol} (${this.family}) + ${other.unit.symbol} (${other.family})"
        }
        return DoseQuantity(
            amount = (this.toCanonical() + other.toCanonical()) / this.unit.toCanonicalFactor,
            unit = this.unit,
        )
    }

    fun formatCompact(): String {
        val canonical = toCanonical()
        return when (unit.family) {
            UnitFamily.MASS -> when {
                unit == DoseUnit.MCG || (canonical > 0.0 && canonical < 1.0) ->
                    "${formatTrimmed(canonical / DoseUnit.MCG.toCanonicalFactor)} µg"
                unit == DoseUnit.G || canonical >= 1_000.0 ->
                    "${formatTrimmed(canonical / DoseUnit.G.toCanonicalFactor)} g"
                else -> "${formatTrimmed(canonical)} mg"
            }
            UnitFamily.VOLUME -> "${formatTrimmed(canonical)} mL"
            UnitFamily.ACTIVITY -> "${formatTrimmed(canonical)} IU"
        }
    }

    companion object {
        fun formatMassCanonical(canonicalMg: Double, preferredUnit: DoseUnit = DoseUnit.MG): String {
            val safe = canonicalMg.coerceAtLeast(0.0)
            return when {
                preferredUnit == DoseUnit.MCG || (safe > 0.0 && safe < 1.0) ->
                    "${formatTrimmed(safe * 1_000.0)} µg"
                preferredUnit == DoseUnit.G || safe >= 1_000.0 ->
                    "${formatTrimmed(safe / 1_000.0)} g"
                else -> "${formatTrimmed(safe)} mg"
            }
        }

        private fun formatTrimmed(value: Double): String {
            val rounded = when {
                value >= 100.0 -> String.format(Locale.US, "%.0f", value)
                value >= 10.0 -> String.format(Locale.US, "%.1f", value)
                else -> String.format(Locale.US, "%.2f", value)
            }
            return if (rounded.contains('.')) {
                rounded.trimEnd('0').trimEnd('.')
            } else {
                rounded
            }
        }
    }
}

enum class Route(val label: String) {
    ORAL("Oral"),
    SUBCUTANEOUS("Subcutaneous"),
    BUCCAL("Buccal"),
    SUBLINGUAL("Sublingual"),
    IV_BOLUS("IV Bolus"),
    INSUFFLATED("Insufflated"),
    INHALED("Inhaled"),
    INTRAMUSCULAR("Intramuscular"),
    RECTAL("Rectal"),
    TRANSDERMAL("Transdermal"),
    ;

    companion object {
        fun fromCodeOrDefault(raw: String?, default: Route = ORAL): Route {
            if (raw.isNullOrBlank()) return default
            val normalized = raw.trim().lowercase(Locale.US)
            return when (normalized) {
                "oral" -> ORAL
                "subcutaneous", "sc" -> SUBCUTANEOUS
                "buccal" -> BUCCAL
                "sublingual" -> SUBLINGUAL
                "iv_bolus", "iv", "intravenous" -> IV_BOLUS
                "insufflated" -> INSUFFLATED
                "inhaled", "inhalation", "smoked", "vaporized", "vapourized" -> INHALED
                "intramuscular", "im", "i.m." -> INTRAMUSCULAR
                "rectal" -> RECTAL
                "transdermal" -> TRANSDERMAL
                else -> entries.firstOrNull { it.name.equals(raw.trim(), ignoreCase = true) } ?: default
            }
        }
    }
}

enum class Formulation(val label: String) {
    IMMEDIATE_RELEASE("Immediate Release"),
    EXTENDED_BIMODAL("Extended / Bimodal"),
}

enum class FedState(val label: String) {
    AUTO("Auto (Food Log)"),
    FASTED("Fasted"),
    FED("Fed"),
}

/**
 * Documented food-effect absorption delay specification.
 * Conserves total AUC (`D * F / ke`) while shifting effective `Tmax` and onset lag.
 */
data class FedEffectSpec(
    val tmaxMultiplier: Double,
    val lagHours: Double = 0.0,
    val note: String = "",
) {
    init {
        require(tmaxMultiplier.isFinite() && tmaxMultiplier > 0.0) { "tmaxMultiplier must be > 0" }
        require(lagHours.isFinite() && lagHours >= 0.0) { "lagHours must be >= 0" }
    }
}

enum class PkProvenanceTier(val label: String) {
    FDA_DAILYMED("FDA DailyMed PI"),
    PEER_REVIEWED_CLINICAL("Peer-Reviewed Clinical"),
    PUBCHEM_REFERENCE("PubChem Reference"),
    TEXTBOOK_PHARMACOLOGY("Textbook Pharmacology"),
    DOSEWIKI_CC0("dose.wiki (CC0)"),
    USER_CUSTOM("User Custom"),
    USER_OVERRIDE("Personal Override"),
}

data class PkProvenance(
    val sourceTier: PkProvenanceTier,
    val citation: String,
    val halfLifeRangeHours: ClosedFloatingPointRange<Double>? = null,
    val tmaxRangeHours: ClosedFloatingPointRange<Double>? = null,
    val isProxyKinetic: Boolean = false,
) {
    init {
        require(citation.isNotBlank()) { "citation must not be blank" }
    }
}

enum class PkCompoundCategory(val label: String) {
    NUTRITION_TIMING("Nutrition & Timing"),
    GLP1_INCRETIN("GLP-1 / Incretin"),
    SUPPLEMENT_NOOTROPIC("Supplement & Nootropic"),
    REFERENCE_CATALOG("Reference Catalog"),
    CUSTOM("Custom"),
}

/**
 * Clean-room kinetic model family.
 * Compounds lacking valid plasma exponential decay MUST use [SaturableEthanol],
 * [TissueSaturation], [HomeostaticIntake], or [TissueStore] with `halfLifeHours == null`.
 */
sealed interface KineticModel {
    val halfLifeHoursOrNull: Double?

    data class Bateman1Comp(
        val halfLifeHours: Double,
        val timeToPeakHours: Double,
        val bioavailability: Double = 1.0,
        val fedEffect: FedEffectSpec? = null,
        val typicalIntervalHours: Double? = null,
    ) : KineticModel {
        init {
            require(halfLifeHours.isFinite() && halfLifeHours > 0.0) { "halfLifeHours must be > 0" }
            require(timeToPeakHours.isFinite() && timeToPeakHours >= 0.0) { "timeToPeakHours must be >= 0" }
            require(bioavailability.isFinite() && bioavailability > 0.0 && bioavailability <= 1.0) {
                "bioavailability must be in (0, 1]"
            }
            if (typicalIntervalHours != null) {
                require(typicalIntervalHours.isFinite() && typicalIntervalHours > 0.0) {
                    "typicalIntervalHours must be > 0"
                }
            }
        }

        override val halfLifeHoursOrNull: Double get() = halfLifeHours
    }

    data class BimodalRelease(
        val halfLifeHours: Double,
        val irTimeToPeakHours: Double,
        val bioavailability: Double,
        val immediateFraction: Double,
        val erLagHours: Double,
        val erDurationHours: Double,
    ) : KineticModel {
        init {
            require(halfLifeHours.isFinite() && halfLifeHours > 0.0) { "halfLifeHours must be > 0" }
            require(irTimeToPeakHours.isFinite() && irTimeToPeakHours >= 0.0) { "irTimeToPeakHours must be >= 0" }
            require(bioavailability.isFinite() && bioavailability > 0.0 && bioavailability <= 1.0) {
                "bioavailability must be in (0, 1]"
            }
            require(immediateFraction.isFinite() && immediateFraction in 0.0..1.0) {
                "immediateFraction must be in [0, 1]"
            }
            require(erLagHours.isFinite() && erLagHours >= 0.0) { "erLagHours must be >= 0" }
            require(erDurationHours.isFinite() && erDurationHours > 0.0) { "erDurationHours must be > 0" }
        }

        val extendedFraction: Double get() = 1.0 - immediateFraction
        override val halfLifeHoursOrNull: Double get() = halfLifeHours
    }

    data class SaturableEthanol(
        val zeroOrderBetaGdLPerHour: Double = 0.015,
        val holfordVmaxGramsPerHourAt70Kg: Double = 8.5,
        val michaelisKmGdL: Double = 0.009,
        val clearThresholdGdL: Double = 0.005,
    ) : KineticModel {
        init {
            require(zeroOrderBetaGdLPerHour.isFinite() && zeroOrderBetaGdLPerHour > 0.0) {
                "zeroOrderBetaGdLPerHour must be finite and > 0"
            }
            require(holfordVmaxGramsPerHourAt70Kg.isFinite() && holfordVmaxGramsPerHourAt70Kg > 0.0) {
                "holfordVmaxGramsPerHourAt70Kg must be finite and > 0"
            }
            require(michaelisKmGdL.isFinite() && michaelisKmGdL > 0.0) {
                "michaelisKmGdL must be finite and > 0"
            }
            require(clearThresholdGdL.isFinite() && clearThresholdGdL > 0.0) {
                "clearThresholdGdL must be finite and > 0"
            }
        }

        override val halfLifeHoursOrNull: Double? get() = null
    }

    data class TissueSaturation(
        val maintenanceDaysToSaturation: Int,
        val loadingDoseGramsPerDay: Double,
        val loadingDaysToSaturation: Int,
        val washoutDays: Int,
    ) : KineticModel {
        init {
            require(maintenanceDaysToSaturation > 0) { "maintenanceDaysToSaturation must be > 0" }
            require(loadingDoseGramsPerDay.isFinite() && loadingDoseGramsPerDay > 0.0) {
                "loadingDoseGramsPerDay must be finite and > 0"
            }
            require(loadingDaysToSaturation > 0) { "loadingDaysToSaturation must be > 0" }
            require(washoutDays > 0) { "washoutDays must be > 0" }
        }

        override val halfLifeHoursOrNull: Double? get() = null
    }

    data class HomeostaticIntake(
        val absorptionWindowHours: ClosedFloatingPointRange<Double>? = null,
        val linkedTelemetry: String? = null,
        val refusalReason: String = "Homeostatically clamped by renal regulation; no acute plasma exponential decay curve.",
    ) : KineticModel {
        override val halfLifeHoursOrNull: Double? get() = null
    }

    data class TissueStore(
        val linkedBiomarkerKey: String,
        val steadyStateWeeks: IntRange,
        val washoutDays: Int,
        val refusalReason: String = "Tissue-stored micronutrient; tracked by adherence and serum/RBC biomarker panels rather than acute plasma decay.",
    ) : KineticModel {
        init {
            require(linkedBiomarkerKey.isNotBlank()) { "linkedBiomarkerKey must not be blank" }
            require(washoutDays > 0) { "washoutDays must be > 0" }
        }

        override val halfLifeHoursOrNull: Double? get() = null
    }

    /**
     * Subjective / pharmacodynamic duration phase envelope (onset -> comeup -> peak -> offset)
     * from CC0 1.0 reference catalogs (`dose.wiki`).
     *
     * Never fabricates a plasma elimination half-life (`halfLifeHoursOrNull == null`). All phase
     * durations are expressed in minutes (`>= 0`, monotonic `min <= max`, `total > 0`, `total >= onset`).
     */
    data class PhaseEnvelope(
        val onsetMinMin: Double,
        val onsetMaxMin: Double,
        val comeupMinMin: Double,
        val comeupMaxMin: Double,
        val peakMinMin: Double,
        val peakMaxMin: Double,
        val offsetMinMin: Double,
        val offsetMaxMin: Double,
        val totalMinMin: Double,
        val totalMaxMin: Double,
        val afterEffectsMinMin: Double = 0.0,
        val afterEffectsMaxMin: Double = 0.0,
    ) : KineticModel {
        init {
            require(onsetMinMin.isFinite() && onsetMinMin >= 0.0) { "onsetMinMin must be finite and >= 0" }
            require(onsetMaxMin.isFinite() && onsetMaxMin >= onsetMinMin) { "onsetMaxMin must be finite and >= onsetMinMin" }
            require(comeupMinMin.isFinite() && comeupMinMin >= 0.0) { "comeupMinMin must be finite and >= 0" }
            require(comeupMaxMin.isFinite() && comeupMaxMin >= comeupMinMin) { "comeupMaxMin must be finite and >= comeupMinMin" }
            require(peakMinMin.isFinite() && peakMinMin >= 0.0) { "peakMinMin must be finite and >= 0" }
            require(peakMaxMin.isFinite() && peakMaxMin >= peakMinMin) { "peakMaxMin must be finite and >= peakMinMin" }
            require(offsetMinMin.isFinite() && offsetMinMin >= 0.0) { "offsetMinMin must be finite and >= 0" }
            require(offsetMaxMin.isFinite() && offsetMaxMin >= offsetMinMin) { "offsetMaxMin must be finite and >= offsetMinMin" }
            require(totalMinMin.isFinite() && totalMinMin > 0.0) { "totalMinMin must be finite and > 0" }
            require(totalMaxMin.isFinite() && totalMaxMin >= totalMinMin) { "totalMaxMin must be finite and >= totalMinMin" }
            require(totalMinMin >= onsetMinMin) { "totalMinMin must be >= onsetMinMin" }
            require(totalMaxMin >= onsetMaxMin) { "totalMaxMin must be >= onsetMaxMin" }
            require(afterEffectsMinMin.isFinite() && afterEffectsMinMin >= 0.0) { "afterEffectsMinMin must be finite and >= 0" }
            require(afterEffectsMaxMin.isFinite() && afterEffectsMaxMin >= afterEffectsMinMin) { "afterEffectsMaxMin must be finite and >= afterEffectsMinMin" }
        }

        override val halfLifeHoursOrNull: Double? get() = null
    }
}

data class TitrationStep(
    val stepIndex: Int,
    val doseQuantity: DoseQuantity,
    val intervalHours: Double,
    val durationDays: Int,
    val label: String = "",
) {
    init {
        require(stepIndex >= 0) { "stepIndex must be >= 0" }
        require(intervalHours.isFinite() && intervalHours > 0.0) { "intervalHours must be finite and > 0" }
        require(durationDays > 0) { "durationDays must be > 0" }
    }
}

/**
 * Recurring dosing / titration regimen used for reminder cadences and optional
 * dashed future forecast tails (`"Projected if adherent"`). Never silently alters
 * confirmed dose history.
 */
data class DoseSchedule(
    val id: String,
    val compoundId: String,
    val startEpochSec: Long,
    val active: Boolean = true,
    val steps: List<TitrationStep>,
    val route: Route = Route.ORAL,
    val formulation: Formulation = Formulation.IMMEDIATE_RELEASE,
    val note: String = "",
) {
    init {
        require(id.isNotBlank()) { "schedule id must not be blank" }
        require(compoundId.isNotBlank()) { "compoundId must not be blank" }
        require(steps.isNotEmpty()) { "schedule must define at least one step" }
    }
}

data class PkCompoundSpec(
    val id: String,
    val name: String,
    val category: PkCompoundCategory,
    val defaultRoute: Route,
    val defaultFormulation: Formulation,
    val unitFamily: UnitFamily,
    val defaultDose: DoseQuantity,
    val model: KineticModel,
    val provenance: PkProvenance,
    val qualitativeNotes: String,
    val aliases: Set<String> = emptySet(),
    val titrationCadence: List<TitrationStep> = emptyList(),
    val bedtimeCautionCanonicalMg: Double? = null,
    val bedtimeHighRiskCanonicalMg: Double? = null,
    val clearanceThresholdCanonical: Double? = null,
) {
    init {
        require(id.isNotBlank()) { "compound id must not be blank" }
        require(name.isNotBlank()) { "compound name must not be blank" }
        require(defaultDose.family == unitFamily) {
            "defaultDose family (${defaultDose.family}) must match compound unitFamily ($unitFamily)"
        }
    }

    val halfLifeHours: Double? get() = model.halfLifeHoursOrNull

    val isUserOverride: Boolean get() = provenance.sourceTier == PkProvenanceTier.USER_OVERRIDE

    /**
     * Returns a copy of this specification with an explicit personal half-life override,
     * tagged [PkProvenanceTier.USER_OVERRIDE]. Refuses non-kinetic compounds.
     */
    fun withUserOverrideHalfLife(
        overrideHalfLifeHours: Double,
        overrideNote: String = "Personal half-life override supplied by wearer.",
    ): PkCompoundSpec {
        require(overrideHalfLifeHours.isFinite() && overrideHalfLifeHours > 0.0) {
            "overrideHalfLifeHours must be finite and > 0"
        }
        val updatedModel = when (val m = model) {
            is KineticModel.Bateman1Comp -> m.copy(halfLifeHours = overrideHalfLifeHours)
            is KineticModel.BimodalRelease -> m.copy(halfLifeHours = overrideHalfLifeHours)
            else -> throw IllegalArgumentException(
                "Personal half-life override is only valid for first-order kinetic models, not ${m::class.simpleName}",
            )
        }
        return copy(
            model = updatedModel,
            provenance = provenance.copy(
                sourceTier = PkProvenanceTier.USER_OVERRIDE,
                citation = "Personal override (${String.format(Locale.US, "%.2f", overrideHalfLifeHours)} h) · Base: ${provenance.citation}",
            ),
            qualitativeNotes = "$overrideNote $qualitativeNotes".trim(),
        )
    }
}

data class PkDoseInput(
    val id: String,
    val compoundId: String,
    val quantity: DoseQuantity,
    val takenAtEpochSec: Long,
    val route: Route = Route.ORAL,
    val formulation: Formulation = Formulation.IMMEDIATE_RELEASE,
    val fedState: FedState = FedState.AUTO,
    val doseUnknown: Boolean = false,
    val overrideHalfLifeHours: Double? = null,
    val scheduleId: String? = null,
    val utcOffsetSeconds: Int? = null,
) {
    init {
        require(utcOffsetSeconds == null || utcOffsetSeconds in -64_800..64_800) {
            "utcOffsetSeconds must be in -64800..64800"
        }
        if (overrideHalfLifeHours != null) {
            require(overrideHalfLifeHours.isFinite() && overrideHalfLifeHours > 0.0) {
                "overrideHalfLifeHours must be finite and > 0"
            }
        }
    }

    /** Returns the dose's recorded capture offset [ZoneId], falling back to [fallback] when unset. */
    fun captureZoneOr(fallback: ZoneId): ZoneId =
        utcOffsetSeconds?.let(ZoneOffset::ofTotalSeconds) ?: fallback
}

data class PkBodyContext(
    val weightKg: Double = 75.0,
    val sex: String = "unspecified",
) {
    init {
        require(weightKg.isFinite() && weightKg > 0.0) { "weightKg must be finite and > 0" }
    }
}

data class PkSamplePoint(
    val epochSec: Long,
    val centralCanonical: Double,
    val totalCanonical: Double,
    val isProjected: Boolean = false,
    val centralLowCanonical: Double? = null,
    val centralHighCanonical: Double? = null,
) {
    val depotCanonical: Double get() = (totalCanonical - centralCanonical).coerceAtLeast(0.0)
}

data class EthanolSamplePoint(
    val epochSec: Long,
    val zeroOrderGdL: Double,
    val michaelisMentenGdL: Double,
    val mmLowGdL: Double? = null,
    val mmHighGdL: Double? = null,
)

data class SteadyStateSummary(
    val intervalHours: Double,
    val accumulationRatio: Double,
    val steadyStateTmaxHours: Double,
    val steadyStateTroughCanonical: Double,
    val steadyStatePeakCanonical: Double,
    val hoursTo90Pct: Double,
    val hoursTo95Pct: Double,
    val hoursTo97Pct: Double,
    val exactWashoutHoursTo3Pct: Double,
    val currentFractionOfSteadyStatePeak: Double? = null,
)

sealed interface PkCurveResult {
    val compoundId: String

    data class SystemicMassCurve(
        override val compoundId: String,
        val displayUnit: DoseUnit,
        val points: List<PkSamplePoint>,
        val peakCanonical: Double,
        val clearBelowThresholdEpochSec: Long?,
        val steadyStateEstimate: SteadyStateSummary?,
        val hasUnknownDose: Boolean = false,
        val provenanceTier: PkProvenanceTier = PkProvenanceTier.PEER_REVIEWED_CLINICAL,
        val clearBelowLowEpochSec: Long? = null,
        val clearBelowHighEpochSec: Long? = null,
        val halfLifeRangeHoursUsed: ClosedFloatingPointRange<Double>? = null,
        val isRibbonCollapsed: Boolean = false,
    ) : PkCurveResult

    data class EthanolBacCurve(
        override val compoundId: String,
        val points: List<EthanolSamplePoint>,
        val peakZeroOrderBacGdL: Double,
        val peakMichaelisMentenBacGdL: Double,
        val zeroOrderClearedByEpochSec: Long?,
        val michaelisMentenClearedByEpochSec: Long?,
        /** Conservative `max(Widmark zero-order, Michaelis-Menten)` clearance projection. */
        val clearedByEpochSec: Long?,
        val disclaimer: String,
        val hasUnknownDose: Boolean = false,
        val clearedByFastEpochSec: Long? = null,
        val clearedBySlowEpochSec: Long? = null,
    ) : PkCurveResult {
        val peakBacGdL: Double get() = maxOf(peakZeroOrderBacGdL, peakMichaelisMentenBacGdL)
    }

    data class SaturationTimeline(
        override val compoundId: String,
        val dailySaturationFraction: List<Pair<String, Double>>,
        val currentSaturationPct: Double,
        val estimatedWashoutDays: Int,
        val hasUnknownDose: Boolean = false,
    ) : PkCurveResult

    data class NonKinetic(
        override val compoundId: String,
        val reason: String,
        val linkedBiomarkerKey: String? = null,
        val linkedTelemetry: String? = null,
        val absorptionWindowHours: ClosedFloatingPointRange<Double>? = null,
        val halfLifeHours: Double? = null,
    ) : PkCurveResult

    /**
     * Relative `0.0..1.0` subjective duration phase envelope curve with non-crossing
     * `[fast_duration, slow_duration]` range ribbon (`centralLowCanonical <= centralCanonical <= centralHighCanonical`).
     * Explicitly labeled as a duration phase window — never plasma blood concentration.
     */
    data class PhaseEnvelopeCurve(
        override val compoundId: String,
        val points: List<PkSamplePoint>,
        val peakIntensity: Double,
        val onsetNominalEpochSec: Long?,
        val peakStartNominalEpochSec: Long?,
        val peakEndNominalEpochSec: Long?,
        val offsetEndFastEpochSec: Long?,
        val offsetEndNominalEpochSec: Long?,
        val offsetEndSlowEpochSec: Long?,
        val disclaimer: String = PHASE_ENVELOPE_DISCLAIMER,
        val hasUnknownDose: Boolean = false,
    ) : PkCurveResult

    companion object {
        const val PHASE_ENVELOPE_DISCLAIMER: String =
            "Duration phase window (dose.wiki CC0) — not blood concentration"
    }
}

enum class MultiCompoundYAxisMode {
    EXACT_SINGLE_COMPOUND,
    NORMALIZED_PCT_OF_PEAK,
}

data class PkNormalizedSeries(
    val compoundId: String,
    val compoundName: String,
    val displayUnit: DoseUnit?,
    val peakValue: Double,
    /** Pairs of `(epochSec, yValue)` in exact units when single, or `0.0..100.0` % of peak when multi. */
    val points: List<Pair<Long, Double>>,
)

data class PkMultiCompoundChartData(
    val yAxisMode: MultiCompoundYAxisMode,
    val series: List<PkNormalizedSeries>,
)

data class PkForecastTail(
    val compoundId: String,
    val displayUnit: DoseUnit,
    val startEpochSec: Long,
    val endEpochSec: Long,
    val points: List<PkSamplePoint>,
    val plannedDoseEpochsSec: List<Long>,
    val label: String = "Projected if adherent",
)

data class PkBiometricDayPoint(
    val dayIso: String,
    val pkMeanCanonical: Double,
    val pkPeakCanonical: Double,
    val pkTroughCanonical: Double,
    val restingHrBpm: Double?,
    val hrvMs: Double?,
    val titrationStepLabel: String? = null,
)

data class PkBiometricOverlaySummary(
    val compoundId: String,
    val days: List<PkBiometricDayPoint>,
    val preStartBaselineRhrBpm: Double?,
    val recent14dMeanRhrBpm: Double?,
    val deltaRhrBpm: Double?,
    val preStartBaselineHrvMs: Double?,
    val recent14dMeanHrvMs: Double?,
    val deltaHrvMs: Double?,
)

data class PkTrialAdvice(
    val compoundId: String,
    val recommendedWashoutDays: Int,
    val exactWashoutHours: Double?,
    val steadyStateRampDays: Int?,
    val isTissueStored: Boolean,
    val isNonKinetic: Boolean,
    val rationale: String,
)

/**
 * Origin of a logged dose event for activity-grade provenance display and sync reconciliation.
 */
enum class DoseSourceKind(val label: String) {
    MANUAL("Logged"),
    SCHEDULE("Scheduled"),
    FOOD_LOG_MEASURED("Imported"),
    FOOD_LOG_ESTIMATED("Estimated"),
    ;

    companion object {
        fun fromCodeOrDefault(raw: String?, default: DoseSourceKind = MANUAL): DoseSourceKind {
            if (raw.isNullOrBlank()) return default
            val trimmed = raw.trim()
            return entries.firstOrNull { it.name.equals(trimmed, ignoreCase = true) } ?: default
        }
    }
}

/**
 * Curated subjective mood/state tags attachable to a timestamped [DoseSessionNote].
 */
enum class DoseNoteMood(val label: String) {
    CALM("Calm"),
    FOCUSED("Focused"),
    ENERGIZED("Energized"),
    SMOOTH("Smooth"),
    JITTERY("Jittery"),
    TIRED("Tired"),
    GI_UPSET("GI Upset"),
    WIRED("Wired"),
    ;

    companion object {
        fun fromCodeOrNull(raw: String?): DoseNoteMood? {
            if (raw.isNullOrBlank()) return null
            val trimmed = raw.trim()
            return entries.firstOrNull { it.name.equals(trimmed, ignoreCase = true) }
        }
    }
}

/**
 * Timestamped subjective check-in anchored to a specific logged [DoseEvent].
 */
data class DoseSessionNote(
    val id: String,
    val doseId: String,
    val recordedAtEpochSec: Long,
    val mood: DoseNoteMood? = null,
    val intensity: Int? = null,
    val tags: List<String> = emptyList(),
    val text: String = "",
) {
    init {
        require(id.isNotBlank()) { "note id must not be blank" }
        require(doseId.isNotBlank()) { "doseId must not be blank" }
        if (intensity != null) {
            require(intensity in 1..5) { "intensity must be in 1..5" }
        }
    }
}

/**
 * Factual day/night wearable outcome snapshot attached to historical dose comparison rows.
 * Contains strictly observed metrics and confounder tags — zero statistical verdicts.
 */
data class PkDayBodyOutcome(
    val dayIso: String,
    val sleepPerfPct: Double? = null,
    val asleepMinutes: Double? = null,
    val deepMinutes: Double? = null,
    val remMinutes: Double? = null,
    val restingHrBpm: Double? = null,
    val hrvMs: Double? = null,
    val recoveryPct: Double? = null,
    val dayStrain: Double? = null,
    val rhrNadirOffsetHours: Double? = null,
    val confounders: Set<String> = emptySet(),
) {
    init {
        require(dayIso.isNotBlank()) { "dayIso must not be blank" }
    }
}

/**
 * Deterministic historical side-by-side comparison entry returned by [PkSimilarDayMatcher].
 *
 * @property doseDiffPct Signed fractional dose difference `(candidate - target) / target`
 *   (e.g., `+0.10` = +10%, `-0.20` = -20%).
 */
data class PkSimilarDayMatch(
    val referenceDose: DoseEvent,
    val matchTierLabel: String,
    val timeDiffMinutes: Int,
    val doseDiffPct: Double,
    val outcome: PkDayBodyOutcome,
)
