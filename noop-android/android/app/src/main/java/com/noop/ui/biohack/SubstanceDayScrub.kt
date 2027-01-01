package com.noop.ui.biohack

import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.UnitFamily
import com.noop.ui.biohack.*

internal fun resolvePreferredDisplayUnit(defaultUnit: DoseUnit, peakCanonical: Double): DoseUnit {
    if (defaultUnit.family != UnitFamily.MASS) return defaultUnit
    return when {
        defaultUnit == DoseUnit.MCG || (peakCanonical > 0.0 && peakCanonical < 1.0) -> DoseUnit.MCG
        defaultUnit == DoseUnit.G && peakCanonical >= 1_000.0 -> DoseUnit.G
        else -> DoseUnit.MG
    }
}
