package com.noop.corebridge

/** Native values only. No clock, journal, screen or BLE lifetime belongs to this adapter. */
object MarkersAndECGAdapter {
    data class Observation(
        val key: String, val name: String, val day: String, val unit: String,
        val value: Double?, val text: String?, val previousDay: String?, val delta: Double?,
    )

    fun history(
        observations: List<Observation>,
        compatible: (String, String) -> Boolean,
    ): Map<String, List<Observation>> = observations
        .map { row ->
            // A frozen report can include both a numeric bound and qualified text. Normalize
            // before indexing prior dates so neither endpoint of a delta can be a bound.
            val prefix = row.text?.trimStart()?.firstOrNull()
            if (prefix != null && prefix in "<>≤≥") row.copy(value = null, previousDay = null, delta = null) else row
        }
        .filter { it.key.isNotBlank() && it.day.isNotBlank() && (it.value?.isFinite() == true || !it.text.isNullOrBlank()) }
        .groupBy { it.key }.toSortedMap().mapValues { (_, rows) ->
            val days = rows.groupBy { it.day }
            rows.sortedByDescending { it.day }.map { row ->
                val previous = row.previousDay
                val measured = row.value?.takeIf { it.isFinite() }
                val change = row.delta?.takeIf { delta ->
                    measured != null && delta.isFinite() && previous != null && previous < row.day &&
                        days[previous].orEmpty().any { it.value?.isFinite() == true && compatible(it.unit, row.unit) }
                }
                row.copy(value = measured, delta = change)
            }
        }

    enum class Recording { SAMPLE, OFFLINE, NEEDS_MG, BUSY, NEEDS_CONSENT, READY }

    fun recording(sample: Boolean, connected: Boolean, bondedMG: Boolean, busy: Boolean, consent: Boolean): Recording = when {
        sample -> Recording.SAMPLE
        !connected -> Recording.OFFLINE
        !bondedMG -> Recording.NEEDS_MG
        busy -> Recording.BUSY
        !consent -> Recording.NEEDS_CONSENT
        else -> Recording.READY
    }
}
