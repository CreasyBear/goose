package com.noop.ui.biohack

import com.noop.biohack.BiohackStore
import com.noop.biohack.pk.DoseUnit

/** What a form may offer for one compound, as the core says it. */
internal data class OfferedUnits(val units: List<DoseUnit>, val own: DoseUnit)

/**
 * The units the core gives [compoundId], alone or drawn from one of [lotIds]. Null when the core has no answer, which is a
 * compound of the app's library that the core does not know. A form then keeps the one unit the compound is listed with and
 * offers no other.
 */
internal fun BiohackStore.offeredUnits(compoundId: String, lotIds: List<String> = emptyList()): OfferedUnits? = runCatching {
    val alone = doseUnits(compoundId)
    val units = alone.units + lotIds.flatMap { doseUnits(compoundId, it).units }
    OfferedUnits(units.distinct().map { DoseUnit.valueOf(it.name) }, DoseUnit.valueOf(alone.ownUnit.name))
}.getOrNull()
