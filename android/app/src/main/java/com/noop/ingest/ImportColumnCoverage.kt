package com.noop.ingest

import com.noop.data.DailyMetric

/**
 * Count, per metric column, how many of these parsed rows carried a usable value.
 *
 * Counted on the PARSED rows rather than inside the parse loop: the rows already hold the answer, so this
 * needs no change to the parsers and cannot drift from what they actually produced. A count of zero means
 * the export never carried that column — or carried it under a header the aliases do not match — which is
 * the commonest cause of a card that stays empty after an import the user watched succeed.
 *
 * Swift twin: `StrandImport.importColumnCoverage`.
 */
internal fun importColumnCoverage(rows: List<DailyMetric>): List<Pair<String, Int>> = listOf(
    "recovery" to rows.count { it.recovery != null },
    "rhr" to rows.count { it.restingHr != null },
    "hrv" to rows.count { it.avgHrv != null },
    "skin_temp" to rows.count { it.skinTempDevC != null },
    "spo2" to rows.count { it.spo2Pct != null },
    "strain" to rows.count { it.strain != null },
    "resp" to rows.count { it.respRateBpm != null },
)
