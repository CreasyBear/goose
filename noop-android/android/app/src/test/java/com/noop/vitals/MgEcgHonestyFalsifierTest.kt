package com.noop.vitals

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * MG Wave 1 (P0.5A) ECG honesty & DSP safety falsifier suite (`MG-F08`, `MG-F09`).
 *
 * Proves:
 * - `MG-F08`: Uncalibrated ECG analysis and EDF/WFDB exports emit `ADU` (raw counts, never
 *   fabricating `mV` / `1000 counts/mV`), and R16 carries explicit `UNVERIFIED_NOMINAL` sample-rate
 *   provenance until T-MG-03 settles 500 vs 250 Hz.
 * - `MG-F09`: Rhythm regularity output carries explicit `EXPERIMENTAL_HEURISTIC_UNVALIDATED`
 *   provenance + `NON_DIAGNOSTIC_DISCLAIMER` (`isClinicalFinding == false`), default summary text
 *   never presents diagnostic rhythm classifications as clinical findings, `60 Hz` notch on `100 Hz`
 *   R17 is strictly guarded against Nyquist aliasing (`nyquist = 50 Hz < 60 Hz`), and parabolic apex
 *   refinement improves R-peak timing resolution on 100 Hz waveforms.
 */
class MgEcgHonestyFalsifierTest {

    private fun synthR16OrR17(
        revision: MgEcgPipeline.EcgRevision,
        fs: Double,
        rTimesSec: List<Double>,
        durationSec: Double,
        samplesPerPacket: Int,
    ): List<MgEcgPipeline.EcgPacket> {
        val n = (durationSec * fs).roundToInt()
        val sig = DoubleArray(n)
        for (rt in rTimesSec) {
            val lo = ((rt - 0.10) * fs).roundToInt().coerceAtLeast(0)
            val hi = ((rt + 0.15) * fs).roundToInt().coerceAtMost(n - 1)
            for (i in lo..hi) {
                val dt = i / fs - rt
                sig[i] += 1350.0 * exp(-0.5 * (dt / 0.012) * (dt / 0.012))
            }
        }
        val ints = IntArray(n) { sig[it].roundToInt() }
        val packets = ArrayList<MgEcgPipeline.EcgPacket>()
        var seq = 1L
        var off = 0
        while (off < n) {
            val end = minOf(off + samplesPerPacket, n)
            packets.add(
                MgEcgPipeline.EcgPacket.create(
                    revision = revision,
                    sequenceNumber = seq++,
                    timestampMs = 1_760_000_000_000L + (off * 1000.0 / fs).toLong(),
                    samples = ints.slice(off until end),
                    sampleRateHz = fs,
                ),
            )
            off = end
        }
        return packets
    }

    @Test
    fun mgF08_uncalibratedEcgExportsEmitAduAndExplicitR16RateProvenance() {
        // Default Config must NOT assume 1000 counts/mV.
        val defaultCfg = MgEcgPipeline.Config()
        assertNull("Default config must remain uncalibrated (null countsPerMillivolt)", defaultCfg.countsPerMillivolt)

        // R16 carries explicit UNVERIFIED_NOMINAL rate provenance; R17 carries EMPIRICALLY_MEASURED.
        assertEquals(MgEcgPipeline.RateProvenance.UNVERIFIED_NOMINAL, MgEcgPipeline.EcgRevision.R16.defaultRateProvenance)
        assertEquals(MgEcgPipeline.RateProvenance.EMPIRICALLY_MEASURED, MgEcgPipeline.EcgRevision.R17.defaultRateProvenance)

        val rTimes = (1..10).map { it * 0.80 }
        val r16Packets = synthR16OrR17(MgEcgPipeline.EcgRevision.R16, 250.0, rTimes, 10.0, 500)
        val analysis = MgEcgPipeline.analyzePackets(r16Packets)

        assertEquals(MgEcgPipeline.RateProvenance.UNVERIFIED_NOMINAL, analysis.sampleRateProvenance)
        assertEquals(MgEcgPipeline.RateProvenance.UNVERIFIED_NOMINAL, analysis.stitched.sampleRateProvenance)
        assertEquals("ADU", analysis.amplitudeUnits)
        assertFalse(analysis.isAmplitudeCalibrated)

        // Uncalibrated EDF export MUST emit ADU (never mV) and annotate unverified rate provenance.
        val edfBytes = EcgExporter.exportEdfFromRawCounts(
            rawCounts = analysis.stitched.rawSamples,
            sampleRateHz = analysis.stitched.sampleRateHz,
            startEpochMs = analysis.stitched.startTimestampMs,
            countsPerMv = null,
            rateProvenance = analysis.sampleRateProvenance,
        )
        val parsedEdf = EcgExporter.parseEdf(edfBytes)
        assertEquals("ADU", parsedEdf.physicalDimension)
        assertTrue(parsedEdf.prefiltering.contains("uncalibrated_ADU"))
        assertTrue(parsedEdf.prefiltering.contains("UNVERIFIED_NOMINAL"))

        // Default WFDB export MUST emit ADU (never fabricated mV / 1000 counts/mV).
        val wfdb = EcgExporter.exportWfdb(
            recordName = "mg_uncal_r16",
            physicalSamples = analysis.stitched.rawSamples,
            sampleRateHz = analysis.stitched.sampleRateHz,
            startEpochMs = analysis.stitched.startTimestampMs,
            rateProvenance = analysis.sampleRateProvenance,
        )
        assertEquals("ADU", wfdb.units)
        assertTrue(wfdb.headerText.contains("/ADU"))
        assertFalse(wfdb.headerText.contains("/mV"))
        assertTrue(wfdb.headerText.contains("# amplitude_calibration=uncalibrated_ADU"))
        assertTrue(wfdb.headerText.contains("# rate_provenance=UNVERIFIED_NOMINAL"))
        assertTrue(wfdb.headerText.contains("# ${MgEcgPipeline.NON_DIAGNOSTIC_DISCLAIMER}"))
        assertTrue(EcgExporter.verifyWfdbChecksum(wfdb))
    }

    @Test
    fun mgF09_rhythmProvenanceQuarantinedAnd60HzNotchGuardedAgainstNyquistAliasingOn100HzR17() {
        val fs = 100.0 // R17 live filtered stream -> Nyquist = 50 Hz < 60 Hz mains!
        val rTimes = (1..10).map { it * 0.85 + 0.003 } // sub-sample offset (+0.3 sample at 100 Hz)
        val r17Packets = synthR16OrR17(MgEcgPipeline.EcgRevision.R17, fs, rTimes, 10.0, 100)

        // Request 60 Hz notch on 100 Hz signal: MUST be a no-op with explicit aliasing warning!
        val cfgNotch60 = MgEcgPipeline.Config(notchMode = MgEcgPipeline.MainsNotchMode.HZ_60)
        val cfgNoNotch = MgEcgPipeline.Config(notchMode = MgEcgPipeline.MainsNotchMode.NONE)
        val resNotch60 = MgEcgPipeline.analyzePackets(r17Packets, cfgNotch60)
        val resNoNotch = MgEcgPipeline.analyzePackets(r17Packets, cfgNoNotch)

        assertFalse("60 Hz notch on 100 Hz signal (Nyquist 50 Hz) must NOT be applied", resNotch60.filtered.notchApplied)
        assertNotNull("Must emit explicit 60 Hz aliasing warning for sampleRateHz <= 120 Hz", resNotch60.filtered.aliasingWarning)
        assertTrue(resNotch60.filtered.aliasingWarning!!.contains("40.0 Hz"))
        assertTrue(resNotch60.filtered.aliasingWarning!!.contains("skipped"))
        // Verify strict no-op: filtered samples identical to MainsNotchMode.NONE!
        assertEquals(resNoNotch.filtered.filtered.size, resNotch60.filtered.filtered.size)
        for (i in resNoNotch.filtered.filtered.indices) {
            assertEquals(resNoNotch.filtered.filtered[i], resNotch60.filtered.filtered[i], 1e-12)
        }

        // Verify quarantined rhythm provenance + non-diagnostic default summary text.
        assertEquals(MgEcgPipeline.RhythmProvenance.EXPERIMENTAL_HEURISTIC_UNVALIDATED, resNotch60.rhythmProvenance)
        assertEquals(MgEcgPipeline.RhythmProvenance.EXPERIMENTAL_HEURISTIC_UNVALIDATED, resNotch60.quarantinedRhythm.provenance)
        assertFalse(resNotch60.quarantinedRhythm.isClinicalFinding)
        assertEquals(MgEcgPipeline.NON_DIAGNOSTIC_DISCLAIMER, resNotch60.quarantinedRhythm.disclaimer)
        assertEquals(MgEcgPipeline.NON_DIAGNOSTIC_DISCLAIMER, resNotch60.disclaimer)
        assertTrue(resNotch60.defaultSummaryText.contains(MgEcgPipeline.NON_DIAGNOSTIC_DISCLAIMER))
        assertFalse(
            "Default summary surface must NOT present diagnostic rhythm category labels",
            resNotch60.defaultSummaryText.contains("REGULAR_SINUS_LIKE") ||
                resNotch60.defaultSummaryText.contains("IRREGULAR_REVIEW_SUGGESTED"),
        )

        // Verify parabolic apex refinement recovers sub-sample peak position accurately.
        val trueApex = 50.35
        val parabola = DoubleArray(101) { idx ->
            val dx = idx - trueApex
            1000.0 - 120.0 * dx * dx
        }
        val refined = MgEcgPipeline.refinePeakParabolic(parabola, 50)
        assertEquals(trueApex, refined, 1e-6)

        // Verify 250 Hz signal emits NO aliasing warning and applies 60 Hz notch normally.
        val sig250 = DoubleArray(1000) { i -> sin(2.0 * PI * 60.0 * i / 250.0) }
        val filtered250 = MgEcgPipeline.filterSignal(sig250, 250.0, cfgNotch60)
        assertNull(filtered250.aliasingWarning)
        assertTrue(filtered250.notchApplied)
    }

    @Test
    fun p2_9_uncalibrated18BitR16WfdbUsesFormat24LosslesslyAndNeverClamps() {
        val r16Samples = doubleArrayOf(
            -131_000.0,
            -50_000.0,
            -32_769.0,
            -32_768.0,
            0.0,
            32_767.0,
            32_768.0,
            50_000.0,
            131_000.0,
        )
        val expectedInts = intArrayOf(
            -131_000,
            -50_000,
            -32_769,
            -32_768,
            0,
            32_767,
            32_768,
            50_000,
            131_000,
        )

        val wfdb24 = EcgExporter.exportWfdb(
            recordName = "mg_r16_18bit",
            physicalSamples = r16Samples,
            sampleRateHz = 250.0,
            startEpochMs = 1_760_000_000_000L,
            rateProvenance = MgEcgPipeline.RateProvenance.UNVERIFIED_NOMINAL,
        )

        assertEquals("Out-of-16-bit-range R16 must auto-select WFDB Format 24", 24, wfdb24.format)
        assertEquals("ADU", wfdb24.units)
        assertEquals(r16Samples.size * 3, wfdb24.datBytes.size)
        assertEquals(-131_000, wfdb24.initialValue)
        assertTrue(wfdb24.headerText.contains("mg_r16_18bit.dat 24 1/ADU 24 0 -131000 ${wfdb24.checksum} 0 ECG"))
        assertTrue("Format-24 checksum must verify cleanly", EcgExporter.verifyWfdbChecksum(wfdb24))

        // Exact round-trip via decodeWfdbSamples AND direct independent 24-bit signed LE decode.
        val decoded = EcgExporter.decodeWfdbSamples(wfdb24)
        assertEquals(expectedInts.size, decoded.size)
        for (i in expectedInts.indices) {
            assertEquals("Exact lossless 18-bit sample at index $i", expectedInts[i], decoded[i])
            val off = i * 3
            val raw24 = (wfdb24.datBytes[off].toInt() and 0xFF) or
                ((wfdb24.datBytes[off + 1].toInt() and 0xFF) shl 8) or
                ((wfdb24.datBytes[off + 2].toInt() and 0xFF) shl 16)
            val manualSigned = (raw24 shl 8) shr 8
            assertEquals("Independent 24-bit LE decode at index $i", expectedInts[i], manualSigned)
        }

        // Tampering any byte must fail checksum verification.
        val tampered = wfdb24.datBytes.copyOf().apply { this[2] = (this[2].toInt() xor 0x01).toByte() }
        assertFalse(EcgExporter.verifyWfdbChecksum(wfdb24.copy(datBytes = tampered)))

        // Explicitly requesting Format-16 on out-of-range 18-bit samples MUST reject rather than clamp.
        var rejectedFormat16 = false
        try {
            EcgExporter.exportWfdb(
                recordName = "mg_r16_bad16",
                physicalSamples = r16Samples,
                sampleRateHz = 250.0,
                startEpochMs = 1_760_000_000_000L,
                format = 16,
            )
        } catch (_: IllegalArgumentException) {
            rejectedFormat16 = true
        }
        assertTrue("Explicit Format-16 on 18-bit out-of-range samples must throw IllegalArgumentException", rejectedFormat16)

        // In-range 16-bit R17 samples keep Format-16 and round-trip identically.
        val r17Samples = doubleArrayOf(-15_000.0, -512.0, 0.0, 1_234.0, 15_000.0)
        val wfdb16 = EcgExporter.exportWfdb(
            recordName = "mg_r17_16bit",
            physicalSamples = r17Samples,
            sampleRateHz = 100.0,
            startEpochMs = 1_760_000_000_000L,
            rateProvenance = MgEcgPipeline.RateProvenance.EMPIRICALLY_MEASURED,
        )
        assertEquals("In-range R17 must remain Format-16", 16, wfdb16.format)
        assertEquals(r17Samples.size * 2, wfdb16.datBytes.size)
        assertTrue(EcgExporter.verifyWfdbChecksum(wfdb16))
        val decoded16 = EcgExporter.decodeWfdbSamples(wfdb16)
        assertEquals(listOf(-15_000, -512, 0, 1_234, 15_000), decoded16.toList())
    }
}
