package com.noop.analytics

import java.util.Locale

/**
 * Honest sleep-staging accuracy statement rendered in `NoopLimitationsScreen` (W5.3, #67).
 * Pinned directly against `tools/calibration/sleep_baseline.json` by `SleepAccuracyStatementTest`:
 * the screen cannot claim any PSG figure that the baseline file does not record.
 */
object SleepAccuracyStatement {
    const val HEADER: String = "SLEEP STAGING · ESTIMATE"
    const val ENGINE: Int = 5300
    const val SHIPPED_METHOD: String = "v3"
    const val SYNTHETIC_NIGHTS: Int = 12
    // Filled from the measured Swift V3 replay of `tools/calibration/sleep_corpus.json` and pinned in
    // `tools/calibration/sleep_baseline.json` + `SleepAccuracyStatementTest`.
    const val SYNTHETIC_KAPPA4: Double = 0.8636427835585859
    const val SYNTHETIC_DEEP_RECALL: Double = 0.8287179487179487
    const val PSG_MEASURED: Boolean = false
    const val MG_PSG_MEASURED: Boolean = false

    data class Line(val label: String, val value: String)

    fun lines(): List<Line> = listOf(
        Line(
            label = "SYNTHETIC CORPUS",
            value = String.format(
                Locale.US,
                "κ %.2f · DEEP RECALL %.2f · GATED",
                SYNTHETIC_KAPPA4,
                SYNTHETIC_DEEP_RECALL,
            ),
        ),
        Line(
            label = "PSG REFERENCE",
            value = if (PSG_MEASURED) "MEASURED" else "NOT MEASURED",
        ),
        Line(
            label = "WHOOP MG VS PSG",
            value = if (MG_PSG_MEASURED) "MEASURED" else "NOT MEASURED",
        ),
    )

    const val DISCLOSURE_LINE: String = "Estimated on device; MG accuracy not measured against PSG"
}
