package com.noop.mgcore

import java.util.Locale

object EcgExportFormatter {
    fun csv(buffer: EcgBuffer) = buildString {
        appendLine("# ${EcgHonestyContract.CHANNEL}")
        appendLine("# rate_hz=${buffer.hz}; source=${buffer.rateSource}")
        appendLine("time_s,counts ${EcgHonestyContract.AMPLITUDE}")
        buffer.samples.forEachIndexed { i, v ->
            appendLine(String.format(Locale.ROOT, "%.3f,%s", i.toDouble()/buffer.hz, v?.toString().orEmpty()))
        }
    }

    fun wfdbHeader(record: String, buffer: EcgBuffer) = buildString {
        appendLine("$record 1 ${buffer.hz} ${buffer.samples.size}")
        val initial = buffer.samples.firstOrNull() ?: Int.MIN_VALUE
        val checksum = buffer.samples.fold(0) { sum, sample -> sum + (sample ?: Int.MIN_VALUE) }.toShort()
        appendLine("$record.dat 32 0/adu 32 0 $initial $checksum 0 ECG")
        appendLine("# ${EcgHonestyContract.AMPLITUDE} · ${buffer.rateSource}")
    }

    // Metadata accompanies a text sample export. Zero gain denotes uncalibrated digital counts.
    fun header(record: String, buffer: EcgBuffer) = buildString {
        appendLine("$record 1 ${buffer.hz} ${buffer.samples.size}")
        appendLine("# ${EcgHonestyContract.CHANNEL} · ${EcgHonestyContract.AMPLITUDE}")
        appendLine("# Sample rate source: ${buffer.rateSource}")
        appendLine("# CSV columns: time_s, raw ADC counts; blank = missing; physical gain unknown")
    }
}
