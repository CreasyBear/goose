package com.noop.biohack

import com.noop.biohack.pk.ClinicalCatalog
import kotlin.math.ceil

/**
 * Pure off-Main helper evaluating true circulating central-compartment caffeine `A_central(now)`
 * via [PkCoreAdapter.assessCaffeineAtBedtimeBateman] (`pk.caffeineAtBedtime` in Swift `CorePk`).
 *
 * Known-strength mL vial doses participate through `DoseEvent.heldMg`, while unknown or unmeasured
 * non-mass doses are left out by the core without dropping valid sibling caffeine doses (`doses-124`).
 */
internal fun evaluateActiveCaffeineNowMg(
    store: BiohackStore,
    nowEpochSec: Long,
): Double = try {
    val overrideHalfLife = store.getCompoundOverride(ClinicalCatalog.CAFFEINE.id)?.overrideHalfLifeHours
    val halfLife = overrideHalfLife ?: Pharmacokinetics.CAFFEINE_HALF_LIFE_HOURS
    val lookbackSec = ceil(6.0 * halfLife * 3_600.0).toLong().coerceAtLeast(24L * 3_600L)
    val startSec = (nowEpochSec - lookbackSec).coerceAtLeast(0L)
    val doses = store.dosesForWindow(startSec, nowEpochSec)
    val caffeineDoses = doses.filter { ev ->
        !ev.doseUnknown &&
            ev.takenAtEpochSec <= nowEpochSec &&
            (ev.compoundId.equals(ClinicalCatalog.CAFFEINE.id, ignoreCase = true) ||
                ClinicalCatalog.findByIdOrAlias(ev.compoundId)?.id == ClinicalCatalog.CAFFEINE.id)
    }
    if (caffeineDoses.isEmpty()) {
        0.0
    } else {
        val assessed = PkCoreAdapter.assessCaffeineAtBedtimeBateman(
            doses = caffeineDoses,
            bedtimeEpochSec = nowEpochSec,
            overrideHalfLifeHours = overrideHalfLife,
        )
        assessed?.base?.residualMgAtBedtime?.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
    }
} catch (cancelled: java.util.concurrent.CancellationException) {
    throw cancelled
} catch (_: Exception) {
    0.0
}
