package com.noop.biohack

import com.noop.biohack.pk.KineticModel
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.UnitFamily

/**
 * The unit a modelled level is in, as the core labels its own (`GoosePkSampling.displayUnitLabel`). The engine solves in mg,
 * mL or IU whatever unit the compound is dosed in, so this is that unit and never the usual dose's: 0.25 mg on board of a
 * compound dosed in µg is not 0.25 µg.
 */
fun PkCompoundSpec.levelUnitLabel(): String = when (model) {
    is KineticModel.SaturableEthanol -> "g/dL"
    is KineticModel.PhaseEnvelope -> "%"
    else -> when (unitFamily) {
        UnitFamily.MASS -> "mg"
        UnitFamily.VOLUME -> "mL"
        UnitFamily.ACTIVITY -> "IU"
    }
}
