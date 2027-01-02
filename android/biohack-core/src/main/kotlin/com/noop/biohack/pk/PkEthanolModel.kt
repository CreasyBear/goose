package com.noop.biohack.pk

/**
 * Shared ethanol pharmacokinetic model parameters, clearance threshold, and epistemic disclaimer
 * consumed across `:biohack-core` and `:app`.
 *
 * Ethanol level and clearance timeline evaluation is owned exclusively by the Swift core (`CorePk`, ADR-002).
 */
object PkEthanolModel {

    const val US_STANDARD_DRINK_GRAMS: Double = 14.0
    const val DEFAULT_ZERO_ORDER_BETA_GDL_PER_H: Double = 0.015
    const val DEFAULT_HOLFORD_VMAX_G_PER_H_AT_70KG: Double = 8.5
    const val DEFAULT_MICHAELIS_KM_GDL: Double = 0.009
    const val DEFAULT_CLEAR_THRESHOLD_GDL: Double = 0.005

    /** Population fast/slow ADH clearance multipliers (~0.010–0.020 g/dL/h around nominal 0.015). */
    const val FAST_VMAX_MULTIPLIER: Double = 1.33
    const val SLOW_VMAX_MULTIPLIER: Double = 0.67

    const val EPISTEMIC_DISCLAIMER: String =
        "Population estimate — not a sobriety or driving test."
}
