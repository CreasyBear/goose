package com.noop.biohack.pk

import com.noop.biohack.format.GooseDraw
import com.noop.biohack.format.GooseFormatter
import java.util.Locale
import kotlin.math.floor

/**
 * Pure deterministic arithmetic unit conversions for vial reconstitution, capsules/tablets,
 * and click pens. Strictly mathematical conversions — zero medical or dosing advice.
 */
enum class PkPresetMode(val label: String) {
    VIAL_RECONSTITUTION("Vial + U-100"),
    CAPSULE_TABLET("Capsule / Tablet"),
    CLICK_PEN("Click Pen"),
    ;

    companion object {
        fun fromCodeOrDefault(raw: String?, default: PkPresetMode = VIAL_RECONSTITUTION): PkPresetMode {
            if (raw.isNullOrBlank()) return default
            val trimmed = raw.trim()
            return entries.firstOrNull { it.name.equals(trimmed, ignoreCase = true) } ?: default
        }
    }
}

/**
 * Result of vial reconstitution arithmetic (`vialTotalMg` / `diluentMl` -> `concentrationMgPerMl`,
 * `drawMl`, `u100SyringeUnits`, and `dosesPerVial`).
 */
data class VialReconstitutionResult(
    val vialTotalMg: Double,
    val diluentMl: Double,
    val targetDoseMg: Double,
    val concentrationMgPerMl: Double,
    val drawMl: Double,
    val u100SyringeUnits: Double,
    val dosesPerVial: Double,
    val wholeDosesPerVial: Int,
    val mgPerTenU100Units: Double,
) {
    /** The one owner of what a draw reads (`GooseFormatter.draw`): every digit, and `rounded` where one is dropped. */
    private val drawn: GooseDraw
        get() = GooseFormatter.draw(units = u100SyringeUnits, milliliters = drawMl, vial = "vial", strength = concentrationMgPerMl)

    fun formatConcentration(): String = GooseFormatter.vialMeasure(concentrationMgPerMl, "mg/mL").text

    fun formatDrawMl(): String = GooseFormatter.amount(drawMl, DoseUnit.ML).text

    fun formatU100Units(): String = drawn.value.text

    fun formatDosesPerVial(): String =
        "${PkReconstitutionMath.formatNumber(dosesPerVial, maxDecimals = 1)} doses / vial"
}

/**
 * Result of multiplying a discrete unit strength (`unitStrengthMg`) by a unit count (`count`)
 * into canonical mass representations (`mg`, `µg`, `g`).
 */
data class UnitPresetConversionResult(
    val unitStrengthMg: Double,
    val count: Double,
    val totalMg: Double,
    val totalMcg: Double,
    val totalG: Double,
) {
    fun toCanonicalQuantity(preferredUnit: DoseUnit = DoseUnit.MG): DoseQuantity {
        require(preferredUnit.family == UnitFamily.MASS) {
            "Unit preset conversion produces mass units only (got ${preferredUnit.family})"
        }
        return when (preferredUnit) {
            DoseUnit.MCG -> DoseQuantity(totalMcg, DoseUnit.MCG)
            DoseUnit.MG -> DoseQuantity(totalMg, DoseUnit.MG)
            DoseUnit.G -> DoseQuantity(totalG, DoseUnit.G)
            else -> DoseQuantity(totalMg, DoseUnit.MG)
        }
    }

    /** The total of a preset is a stored amount: every digit of it (`GooseFormatter.amount`). */
    fun formatCompact(preferredUnit: DoseUnit = DoseUnit.MG): String =
        toCanonicalQuantity(preferredUnit).let { GooseFormatter.amount(it.amount, it.unit).text }
}

/**
 * Pure JVM unit-conversion calculator for vial reconstitution and discrete capsule/tablet/pen
 * presets. All inputs are strictly validated to be finite and strictly positive (`> 0`).
 */
object PkReconstitutionMath {

    /** Mandatory subtle caption on all arithmetic conversion readouts. */
    const val ARITHMETIC_DISCLAIMER: String =
        "Arithmetic conversion only — verify with your label/prescriber"

    const val U100_UNITS_PER_ML: Double = 100.0

    /**
     * Computes exact vial concentration (`mg/mL`), syringe draw volume (`mL`), `U-100` syringe
     * units (`drawMl * 100.0`), and `dosesPerVial` from [vialTotalMg], [diluentMl], and [targetDoseMg].
     *
     * @throws IllegalArgumentException if any input is non-finite (`NaN`/`Infinity`) or `<= 0`.
     */
    fun computeVialReconstitution(
        vialTotalMg: Double,
        diluentMl: Double,
        targetDoseMg: Double,
    ): VialReconstitutionResult {
        requirePositiveFinite(vialTotalMg, "vialTotalMg")
        requirePositiveFinite(diluentMl, "diluentMl")
        requirePositiveFinite(targetDoseMg, "targetDoseMg")

        val concentrationMgPerMl = vialTotalMg / diluentMl
        requirePositiveFinite(concentrationMgPerMl, "concentrationMgPerMl")

        val drawMl = targetDoseMg / concentrationMgPerMl
        requirePositiveFinite(drawMl, "drawMl")

        val u100Units = drawMl * U100_UNITS_PER_ML
        requirePositiveFinite(u100Units, "u100SyringeUnits")

        val dosesPerVial = vialTotalMg / targetDoseMg
        requirePositiveFinite(dosesPerVial, "dosesPerVial")

        val wholeDoses = floor(dosesPerVial + 1e-9).toInt().coerceAtLeast(0)
        val mgPerTenUnits = concentrationMgPerMl * (10.0 / U100_UNITS_PER_ML)

        return VialReconstitutionResult(
            vialTotalMg = vialTotalMg,
            diluentMl = diluentMl,
            targetDoseMg = targetDoseMg,
            concentrationMgPerMl = concentrationMgPerMl,
            drawMl = drawMl,
            u100SyringeUnits = u100Units,
            dosesPerVial = dosesPerVial,
            wholeDosesPerVial = wholeDoses,
            mgPerTenU100Units = mgPerTenUnits,
        )
    }

    /** Non-throwing variant for live UI preview typing; returns `null` when any input is invalid. */
    fun computeVialReconstitutionOrNull(
        vialTotalMg: Double?,
        diluentMl: Double?,
        targetDoseMg: Double?,
    ): VialReconstitutionResult? {
        if (vialTotalMg == null || diluentMl == null || targetDoseMg == null) return null
        return try {
            computeVialReconstitution(vialTotalMg, diluentMl, targetDoseMg)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    /**
     * Converts `unitStrengthMg * count` into canonical `mg`, `µg`, and `g` mass quantities for
     * capsules, tablets, or fixed-increment click pens (`unitStrengthMg` = mass per click/unit).
     *
     * @throws IllegalArgumentException if any input is non-finite or `<= 0`.
     */
    fun computeUnitPresetTotal(
        unitStrengthMg: Double,
        count: Double,
    ): UnitPresetConversionResult {
        requirePositiveFinite(unitStrengthMg, "unitStrengthMg")
        requirePositiveFinite(count, "count")

        val totalMg = unitStrengthMg * count
        requirePositiveFinite(totalMg, "totalMg")

        val totalMcg = totalMg * 1_000.0
        val totalG = totalMg / 1_000.0
        requirePositiveFinite(totalMcg, "totalMcg")
        requirePositiveFinite(totalG, "totalG")

        return UnitPresetConversionResult(
            unitStrengthMg = unitStrengthMg,
            count = count,
            totalMg = totalMg,
            totalMcg = totalMcg,
            totalG = totalG,
        )
    }

    /** Non-throwing variant for live UI preview typing; returns `null` when any input is invalid. */
    fun computeUnitPresetTotalOrNull(
        unitStrengthMg: Double?,
        count: Double?,
    ): UnitPresetConversionResult? {
        if (unitStrengthMg == null || count == null) return null
        return try {
            computeUnitPresetTotal(unitStrengthMg, count)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    /**
     * Converts a mass input expressed in [inputUnit] (`µg`, `mg`, or `g`) to canonical milligrams.
     */
    fun toCanonicalMg(amount: Double, inputUnit: DoseUnit): Double {
        requirePositiveFinite(amount, "amount")
        require(inputUnit.family == UnitFamily.MASS) {
            "Expected MASS unit for milligram conversion, got ${inputUnit.symbol} (${inputUnit.family})"
        }
        val mg = amount * inputUnit.toCanonicalFactor
        requirePositiveFinite(mg, "canonicalMg")
        return mg
    }

    internal fun formatNumber(value: Double, maxDecimals: Int = 2): String {
        if (!value.isFinite()) return "—"
        val pattern = "%.${maxDecimals.coerceIn(0, 4)}f"
        val formatted = String.format(Locale.US, pattern, value)
        return if (formatted.contains('.')) {
            formatted.trimEnd('0').trimEnd('.')
        } else {
            formatted
        }
    }

    private fun requirePositiveFinite(value: Double, field: String) {
        require(value.isFinite() && value > 0.0) {
            "$field must be finite and > 0 (got $value)"
        }
    }
}
