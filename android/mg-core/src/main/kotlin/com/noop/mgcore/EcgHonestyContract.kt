package com.noop.mgcore

enum class Provenance { HW, CAL, CAND, EXP }

object EcgHonestyContract {
    const val CHANNEL = "CLASP ECG · 1 CH"
    const val AMPLITUDE = "VAR (RAW)"
    const val R17_RATE = "Labrador R17 filtered · 100 samples/s"
    const val RECORDED_ON_STRAP = "Recorded on strap"
    const val ONE_LEAD_LABEL = "One-lead ECG"
    const val UNCALIBRATED_SIGNAL_NOTE = "Uncalibrated strap signal · 100 Hz"

    /** Diagnostic/export provenance string only — never render raw hardware codes on wearer UI screens. */
    fun result(code: Int) = "ON-STRAP RESULT · HW · CODE $code"

    /**
     * Single wearer-facing description of a saved ECG recording reused across archive rows, detail header,
     * spoken accessibility labels, and delete confirmation — zero raw hardware codes or clinical claims.
     */
    fun wearerRecordingDescription(
        whenTaken: String,
        seconds: Int,
        averageHr: Int?,
    ): String {
        val hrText = averageHr?.let { "$it bpm" } ?: "Heart rate unavailable"
        return listOfNotNull(
            whenTaken.trim().takeIf { it.isNotEmpty() },
            "$seconds s",
            hrText,
            RECORDED_ON_STRAP,
        ).joinToString(" · ")
    }
}

class EcgBuffer(val hz: Int, val rateSource: String, samples: List<Int?>) {
    init { require(hz > 0 && rateSource.isNotBlank()) }
    val samples: List<Int?> = java.util.Collections.unmodifiableList(ArrayList(samples))
}
