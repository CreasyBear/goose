package com.noop.biohack

/**
 * JSON keys of the schema v6 payloads Swift `GooseBiohack.BiohackJsonCodec` writes and reads (`pk_programs`,
 * `pk_custom_behaviours`, `pk_dose_schedules`). They are wire names fixed by the shared `goose_biohack.sqlite` file,
 * never words a person sees, so they live here once (a wire-schema file the glossary boundary exempts, like
 * `PkCompoundCatalogJson.kt`).
 */
internal object BiohackWireKeys {
    const val CREATED_AT = "createdAtEpochSec"
    const val UPDATED_AT = "updatedAtEpochSec"
    const val END_EPOCH = "endEpochSec"
}
