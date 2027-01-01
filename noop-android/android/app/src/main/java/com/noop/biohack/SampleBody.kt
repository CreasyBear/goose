package com.noop.biohack

import com.noop.biohack.pk.PkBodyContext

/**
 * The sample persona's body for the PK engine: a declared property of a fictional wearer, not a guess about anyone,
 * which is why it names a sex where the live resolver ([com.noop.core.CoreBodyContext]) refuses to.
 *
 * It reaches no number the sample Doses page draws: those come from `goose.substancesCore`, whose inputs carry no
 * body at all, so the core models the sample's drink on the standard 75 kg "unspecified" body either way. What reads
 * this are the Kotlin curves still behind Sample Mode's Library chart and Strain block, and the capture sheet's
 * preview there.
 *
 * It lives here, beside the PK types, rather than next to the fixture that declares the persona: `com.noop.data` and
 * `com.noop.biohack` both need it, and neither may import `com.noop.ui`.
 */
internal val SAMPLE_BODY: PkBodyContext = PkBodyContext(weightKg = 74.0, sex = "male")
