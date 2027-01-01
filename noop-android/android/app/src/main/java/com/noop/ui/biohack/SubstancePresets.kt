package com.noop.ui.biohack

import com.noop.biohack.DoseEvent
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.FedState
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.Route
import com.noop.biohack.pk.UnitFamily


/** Helper to construct a v2-compatible [DoseEvent] preserving canonical `doseMg` for Mac Bridge parity. */
internal fun createDoseEventForSpec(
    id: String,
    spec: PkCompoundSpec,
    quantity: DoseQuantity,
    takenAtEpochSec: Long,
    route: Route = spec.defaultRoute,
    formulation: Formulation = spec.defaultFormulation,
    fedState: FedState = FedState.AUTO,
    scheduleId: String? = null,
    doseUnknown: Boolean = false,
    note: String = "",
    overrideHalfLifeHours: Double? = null,
    utcOffsetSeconds: Int? = com.noop.biohack.captureOffsetSeconds(takenAtEpochSec),
    lotId: String? = null,
    concentrationMgPerMl: Double? = null,
): DoseEvent {
    val safeQuantity = if (doseUnknown) DoseQuantity(0.0, spec.defaultDose.unit) else quantity
    val canonicalMg = requireNotNull(measuredDoseMg(spec, safeQuantity, doseUnknown, lotId, concentrationMgPerMl)) {
        "Choose a unit for ${spec.name} or a vial with a known strength."
    }
    return DoseEvent(
        id = id,
        lotId = lotId,
        compoundId = spec.id,
        compoundName = spec.name,
        doseMg = canonicalMg,
        takenAtEpochSec = takenAtEpochSec,
        halfLifeHours = overrideHalfLifeHours ?: spec.halfLifeHours ?: 0.0,
        doseAmount = safeQuantity.amount,
        doseUnit = safeQuantity.unit,
        route = route,
        formulation = formulation,
        fedState = fedState,
        scheduleId = scheduleId,
        doseUnknown = doseUnknown,
        note = note.trim(),
        overrideHalfLifeHours = overrideHalfLifeHours,
        utcOffsetSeconds = utcOffsetSeconds,
    )
}

/** Zero is the mass field of a non-mass or explicitly unknown dose. Null refuses an unmeasured draw. */
internal fun measuredDoseMg(
    spec: PkCompoundSpec, quantity: DoseQuantity, unknown: Boolean, lotId: String?, concentrationMgPerMl: Double?,
): Double? {
    if (unknown) return 0.0
    if (quantity.amount <= 0.0) return null
    val mg = when {
        quantity.family == spec.unitFamily -> if (quantity.family == UnitFamily.MASS) quantity.toCanonical() else return 0.0
        quantity.unit == DoseUnit.ML && spec.unitFamily == UnitFamily.MASS && !lotId.isNullOrBlank() ->
            quantity.amount * (concentrationMgPerMl ?: return null)
        else -> return null
    }
    return mg.takeIf { it.isFinite() && it > 0.0 }
}
