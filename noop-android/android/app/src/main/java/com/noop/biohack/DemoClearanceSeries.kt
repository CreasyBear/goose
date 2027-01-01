package com.noop.biohack

import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.PkDoseInput
import com.noop.biohack.pk.PkEpochSeries
import com.noop.biohack.pk.Route

/**
 * The demo overnight clearance strip: one synthetic 100 mg caffeine dose six hours before the window, solved by the
 * engine over 61 one-minute samples.
 *
 * The design system used to draw `23.5 * 0.5^(m / 330)` here — a decay tick nothing modelled, which is exactly what
 * the Zero-Fiction law bans whether the data is real or demo (Gate 1 P0-1).
 */
internal const val DEMO_CAFFEINE_DOSE_MG: Double = 100.0
internal const val DEMO_CAFFEINE_DOSE_LEAD_SEC: Long = 6L * 3_600L

internal fun demoCaffeineClearanceMg(windowStartEpochSec: Long): DoubleArray {
    val dose = PkDoseInput(
        id = "demo_caffeine",
        compoundId = ClinicalCatalog.CAFFEINE.id,
        quantity = DoseQuantity(DEMO_CAFFEINE_DOSE_MG, DoseUnit.MG),
        takenAtEpochSec = windowStartEpochSec - DEMO_CAFFEINE_DOSE_LEAD_SEC,
        route = Route.ORAL,
    )
    val epochs = LongArray(61) { windowStartEpochSec + it * 60L }
    return PkEpochSeries.levels(ClinicalCatalog.CAFFEINE, listOf(dose), epochs, emptyList())
}
