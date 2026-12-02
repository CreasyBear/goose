package com.noop.mgcore

enum class Provenance { HW, CAL, CAND, EXP }

object EcgHonestyContract {
    const val CHANNEL = "CLASP ECG · 1 CH"
    const val AMPLITUDE = "VAR (RAW)"
    const val R17_RATE = "Labrador R17 filtered · 100 samples/s"
    fun result(code: Int) = "ON-STRAP RESULT · HW · CODE $code"
}

class EcgBuffer(val hz: Int, val rateSource: String, samples: List<Int?>) {
    init { require(hz > 0 && rateSource.isNotBlank()) }
    val samples: List<Int?> = java.util.Collections.unmodifiableList(ArrayList(samples))
}
