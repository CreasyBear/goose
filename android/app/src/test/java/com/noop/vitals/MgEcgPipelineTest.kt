package com.noop.vitals

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

class MgEcgPipelineTest {

    /**
     * Synthesizes a clean multi-beat P-QRS-T ECG waveform (in integer ADC counts at 1000 counts/mV)
     * given exact beat R-peak times in seconds.
     */
    private fun synthesizeEcgWaveform(
        rPeakTimesSec: List<Double>,
        durationSec: Double,
        sampleRateHz: Double = 250.0,
        scaleCountsPerMv: Double = 1000.0,
    ): IntArray {
        val n = (durationSec * sampleRateHz).roundToInt()
        val signal = DoubleArray(n)

        // Gaussian P, Q, R, S, T wave components (offsetSec from R-peak, amplitude mV, sigmaSec).
        data class Wave(val offsetSec: Double, val ampMv: Double, val sigmaSec: Double)
        val waves = listOf(
            Wave(-0.160, 0.12, 0.025), // P
            Wave(-0.028, -0.15, 0.008), // Q
            Wave(0.000, 1.35, 0.010), // R
            Wave(0.028, -0.25, 0.009), // S
            Wave(0.240, 0.28, 0.045), // T
        )

        for (rTime in rPeakTimesSec) {
            val startIdx = ((rTime - 0.30) * sampleRateHz).roundToInt().coerceAtLeast(0)
            val endIdx = ((rTime + 0.45) * sampleRateHz).roundToInt().coerceAtMost(n - 1)
            for (i in startIdx..endIdx) {
                val t = i / sampleRateHz
                var v = 0.0
                for (w in waves) {
                    val dt = t - (rTime + w.offsetSec)
                    v += w.ampMv * exp(-0.5 * (dt / w.sigmaSec) * (dt / w.sigmaSec))
                }
                signal[i] += v
            }
        }
        return IntArray(n) { i -> (signal[i] * scaleCountsPerMv).roundToInt() }
    }

    private fun packIntoPackets(
        samples: IntArray,
        revision: MgEcgPipeline.EcgRevision = MgEcgPipeline.EcgRevision.R16,
        sampleRateHz: Double = 250.0,
        samplesPerPacket: Int = 500,
        startEpochMs: Long = 1_760_000_000_000L,
    ): List<MgEcgPipeline.EcgPacket> {
        val packets = ArrayList<MgEcgPipeline.EcgPacket>()
        var seq = 1L
        var offset = 0
        while (offset < samples.size) {
            val end = minOf(offset + samplesPerPacket, samples.size)
            val slice = samples.slice(offset until end)
            val ts = startEpochMs + (offset * 1000.0 / sampleRateHz).toLong()
            packets.add(
                MgEcgPipeline.EcgPacket.create(
                    revision = revision,
                    sequenceNumber = seq,
                    timestampMs = ts,
                    samples = slice,
                    sampleRateHz = sampleRateHz,
                )
            )
            offset = end
            seq++
        }
        return packets
    }

    @Test
    fun clean250HzSyntheticEcgRecoversExactHrRPeaksRmssdAndPassSqi() {
        val fs = 250.0
        val startMs = 1_760_000_000_000L
        // 16 seconds of clean 72 bpm ECG with gentle known alternating +-10 ms RSA -> exact RMSSD = 20 ms
        val rTimes = ArrayList<Double>()
        var t = 0.800
        var beatIdx = 0
        while (t < 15.2) {
            rTimes.add(t)
            val rr = if (beatIdx % 2 == 0) 0.823333 else 0.843333 // mean = 0.833333 s -> 72.0 bpm
            t += rr
            beatIdx++
        }

        val samples = synthesizeEcgWaveform(rTimes, durationSec = 16.0, sampleRateHz = fs)
        val packets = packIntoPackets(samples, MgEcgPipeline.EcgRevision.R16, fs, 500, startMs)

        val result = MgEcgPipeline.analyzePackets(packets)

        assertEquals(MgEcgPipeline.NON_DIAGNOSTIC_DISCLAIMER, result.disclaimer)
        assertEquals(MgEcgPipeline.NON_DIAGNOSTIC_DISCLAIMER, result.sqi.disclaimer)
        assertEquals(MgEcgPipeline.EcgSqiVerdict.PASS, result.sqi.verdict)
        assertEquals(MgEcgPipeline.RhythmRegularitySummary.REGULAR_SINUS_LIKE, result.rhythmSummary)
        assertTrue("Expected high QRS SNR (>15 dB), got ${result.sqi.qrsSnrDb}", result.sqi.qrsSnrDb > 15.0)
        assertEquals(0.0, result.sqi.clippingFraction, 1e-6)
        assertEquals(0.0, result.sqi.droppedPacketRatio, 1e-6)

        // Verify exact R-peak count and timestamps within <= 8 ms
        assertEquals(rTimes.size, result.qrs.rPeakSampleIndices.size)
        for (i in rTimes.indices) {
            val expectedMs = startMs + rTimes[i] * 1000.0
            val detectedMs = result.qrs.rPeakTimestampsMs[i]
            assertTrue(
                "Beat $i timestamp error too large: expected=$expectedMs detected=$detectedMs",
                abs(detectedMs - expectedMs) <= 8.0
            )
        }

        assertNotNull(result.qrs.meanHrBpm)
        assertEquals(72.0, result.qrs.meanHrBpm!!, 0.5)
        assertNotNull(result.qrs.rmssdMs)
        assertEquals(20.0, result.qrs.rmssdMs!!, 3.0)
    }

    @Test
    fun irregularSyntheticRhythmFlagsReviewSuggestedWithDisclaimer() {
        val fs = 250.0
        // Markedly irregular R-R intervals (AFib-like variability)
        val rrListSec = listOf(0.55, 0.98, 0.62, 1.12, 0.58, 0.94, 0.66, 1.08, 0.54, 1.02, 0.60, 0.96, 0.58, 1.05, 0.63)
        val rTimes = ArrayList<Double>()
        var t = 0.70
        for (rr in rrListSec) {
            rTimes.add(t)
            t += rr
        }
        rTimes.add(t)

        val samples = synthesizeEcgWaveform(rTimes, durationSec = t + 1.0, sampleRateHz = fs)
        val packets = packIntoPackets(samples, MgEcgPipeline.EcgRevision.R16, fs, 500)
        val result = MgEcgPipeline.analyzePackets(packets)

        assertEquals(MgEcgPipeline.EcgSqiVerdict.PASS, result.sqi.verdict)
        assertEquals(MgEcgPipeline.RhythmRegularitySummary.IRREGULAR_REVIEW_SUGGESTED, result.rhythmSummary)
        assertEquals("Not a medical diagnosis", result.disclaimer)
    }

    @Test
    fun noisyEcgIsRejectedBySqiAndMarkedUninterpretable() {
        val fs = 250.0
        val rng = Random(42)
        val rTimes = (1..14).map { it * 0.85 }
        val clean = synthesizeEcgWaveform(rTimes, durationSec = 14.0, sampleRateHz = fs)
        // Corrupt with strong broadband noise (sigma ~ 1200 counts, comparable to R-peak)
        val noisy = IntArray(clean.size) { i ->
            val noise = (rng.nextDouble() - 0.5) * 4500.0
            (clean[i] + noise).roundToInt()
        }
        val packets = packIntoPackets(noisy, MgEcgPipeline.EcgRevision.R16, fs, 500)
        val result = MgEcgPipeline.analyzePackets(packets)

        assertEquals(MgEcgPipeline.EcgSqiVerdict.REJECT_NOISY, result.sqi.verdict)
        assertEquals(MgEcgPipeline.RhythmRegularitySummary.UNINTERPRETABLE_NOISY, result.rhythmSummary)
        assertTrue("Expected low SNR or high HF noise ratio", result.sqi.qrsSnrDb < 5.0 || result.sqi.highFreqNoiseRatio > 0.45)
        assertEquals("Not a medical diagnosis", result.sqi.disclaimer)
    }

    @Test
    fun clippedEcgIsDetectedAndRejectedBySqi() {
        val fs = 250.0
        val rTimes = (1..12).map { it * 0.80 }
        val clean = synthesizeEcgWaveform(rTimes, durationSec = 12.0, sampleRateHz = fs, scaleCountsPerMv = 1000.0)
        // Saturate 15% of waveform at 16-bit rail (+32767)
        val clipped = clean.copyOf()
        val clipStart = clipped.size / 3
        val clipEnd = clipStart + (clipped.size * 0.15).roundToInt()
        for (i in clipStart until clipEnd) clipped[i] = 32_767

        val packets = packIntoPackets(clipped, MgEcgPipeline.EcgRevision.R17, fs, 250)
        val result = MgEcgPipeline.analyzePackets(packets)

        assertTrue("Expected clippingFraction > 0.10, got ${result.sqi.clippingFraction}", result.sqi.clippingFraction > 0.10)
        assertEquals(MgEcgPipeline.EcgSqiVerdict.REJECT_NOISY, result.sqi.verdict)
        assertTrue(result.sqi.reasons.contains("severe_clipping"))
    }

    @Test
    fun biquadNotchFilterAttenuates50HzAnd60HzMainsInterference() {
        val fs = 250.0
        val rTimes = (1..12).map { it * 0.80 } // 75 bpm
        val clean = synthesizeEcgWaveform(rTimes, durationSec = 12.0, sampleRateHz = fs)

        for (notchMode in listOf(MgEcgPipeline.MainsNotchMode.HZ_50, MgEcgPipeline.MainsNotchMode.HZ_60)) {
            val fMains = notchMode.frequencyHz!!
            val withMains = DoubleArray(clean.size) { i ->
                clean[i].toDouble() + 800.0 * sin(2.0 * PI * fMains * i / fs)
            }
            val notchOnly = MgEcgPipeline.BiquadFilter.notch(fMains, fs, q = 30.0).filtfilt(withMains)

            // Verify mains sinusoid amplitude drops by > 95% after notch
            var diffBeforeSq = 0.0
            var diffAfterSq = 0.0
            val margin = 250
            for (i in margin until clean.size - margin) {
                val eBefore = withMains[i] - clean[i]
                val eAfter = notchOnly[i] - clean[i]
                diffBeforeSq += eBefore * eBefore
                diffAfterSq += eAfter * eAfter
            }
            val attenuationRatio = kotlin.math.sqrt(diffAfterSq / diffBeforeSq)
            assertTrue(
                "Expected >95% attenuation at $fMains Hz, got residual ratio $attenuationRatio",
                attenuationRatio < 0.05
            )

            // Verify full pipeline with notch mode recovers 75 bpm cleanly
            val packets = packIntoPackets(IntArray(withMains.size) { withMains[it].roundToInt() }, MgEcgPipeline.EcgRevision.R16, fs, 500)
            val res = MgEcgPipeline.analyzePackets(packets, MgEcgPipeline.Config(notchMode = notchMode))
            assertTrue(res.filtered.notchApplied)
            assertEquals(75.0, res.qrs.meanHrBpm!!, 1.0)
        }
    }

    @Test
    fun packetStitchingDetectsSequenceGapsCorruptedChecksumsAndDuplicates() {
        val fs = 250.0
        val rTimes = (1..14).map { it * 0.80 }
        val samples = synthesizeEcgWaveform(rTimes, durationSec = 14.0, sampleRateHz = fs)
        val allPackets = packIntoPackets(samples, MgEcgPipeline.EcgRevision.R16, fs, 500)
        // 7 packets total (seq 1..7). Drop seq 3, corrupt seq 5 checksum, duplicate seq 2.
        val corruptedSeq5 = allPackets[4].copy(checksum = allPackets[4].checksum xor 0xDEADBEEFL)
        val received = listOf(
            allPackets[0],
            allPackets[1],
            allPackets[1], // duplicate
            // seq 3 missing!
            allPackets[3],
            corruptedSeq5, // bad checksum
            allPackets[5],
            allPackets[6],
        )

        val stitched = MgEcgPipeline.stitchPackets(received)

        assertEquals(7, stitched.receivedPacketCount)
        assertEquals(5, stitched.validPacketCount)
        assertEquals(1, stitched.corruptedPacketCount)
        assertEquals(1, stitched.missingPacketCount)
        assertEquals(1, stitched.duplicatePacketCount)
        assertEquals(1000, stitched.droppedSampleCount)
        assertEquals(3500, stitched.totalExpectedSamples)
        assertEquals(2.0 / 7.0, stitched.droppedPacketRatio, 1e-6)
        assertEquals(2, stitched.gapRanges.size)
        assertEquals(1000..1499, stitched.gapRanges[0])
        assertEquals(2000..2499, stitched.gapRanges[1])

        // No R-peak should ever be detected inside gap sample ranges
        val analysis = MgEcgPipeline.analyzePackets(received)
        for (p in analysis.qrs.rPeakSampleIndices) {
            assertTrue("Detected peak inside invalid gap at sample $p", stitched.validMask[p])
        }
        // High packet loss (2/7 = 28.6% > 15%) triggers REJECT_NOISY
        assertEquals(MgEcgPipeline.EcgSqiVerdict.REJECT_NOISY, analysis.sqi.verdict)
        assertTrue(analysis.sqi.reasons.contains("high_packet_loss"))
    }

    @Test
    fun edfExportProducesValidHeaderByteSizeAndRoundTripsSamples() {
        val fs = 250.0
        val startMs = 1_760_000_000_000L // 2025-10-09T08:53:20Z
        val rTimes = listOf(0.5, 1.3, 2.1, 2.9, 3.7)
        val intSamples = synthesizeEcgWaveform(rTimes, durationSec = 4.5, sampleRateHz = fs)
        val physMv = DoubleArray(intSamples.size) { intSamples[it] / 1000.0 }

        val edfBytes = EcgExporter.exportEdf(
            physicalSamples = physMv,
            sampleRateHz = fs,
            startEpochMs = startMs,
            metadata = EcgExporter.EdfMetadata(
                patientId = "ANON-01",
                signalLabel = "ECG Lead I",
                physicalDimension = "mV",
                physicalMin = -5.0,
                physicalMax = 5.0,
                prefiltering = "BP:0.5-40Hz Notch:60Hz",
                recordDurationSec = 1,
            ),
        )

        // 4.5s at 250 Hz = 1125 samples -> 5 data records of 250 samples each -> 512 + 5*250*2 = 3012 bytes
        assertEquals(512 + 5 * 250 * 2, edfBytes.size)

        val parsed = EcgExporter.parseEdf(edfBytes)
        assertEquals("0", parsed.version)
        assertEquals("ANON-01", parsed.patientId)
        assertEquals(512, parsed.headerBytes)
        assertEquals(1, parsed.numSignals)
        assertEquals(5, parsed.numRecords)
        assertEquals(1.0, parsed.recordDurationSec, 1e-6)
        assertEquals(250, parsed.samplesPerRecord)
        assertEquals("ECG Lead I", parsed.signalLabel)
        assertEquals("mV", parsed.physicalDimension)
        assertEquals(-5.0, parsed.physicalMin, 1e-6)
        assertEquals(5.0, parsed.physicalMax, 1e-6)
        assertEquals(-32768, parsed.digitalMin)
        assertEquals(32767, parsed.digitalMax)

        // Verify sample round-trip accuracy within 16-bit quantization step (~0.00015 mV)
        for (i in physMv.indices) {
            assertEquals(physMv[i], parsed.physicalSamples[i], 0.001)
        }
        // Trailing padded samples in final record should be near 0.0 mV
        for (i in physMv.size until parsed.physicalSamples.size) {
            assertEquals(0.0, parsed.physicalSamples[i], 0.001)
        }
    }

    @Test
    fun edfMarksASampleThatWasNeverMeasured() {
        val counts = doubleArrayOf(-32767.0, 0.0, Double.NaN, 1200.0)
        val parsed = EcgExporter.parseEdf(
            EcgExporter.exportEdfFromRawCounts(rawCounts = counts, sampleRateHz = 4.0, startEpochMs = 1_760_000_000_000L),
        )
        assertEquals((-32768).toShort(), parsed.digitalSamples[2])
        assertEquals("only the missing one takes the mark", 1, parsed.digitalSamples.count { it == (-32768).toShort() })
        assertEquals(0.0, parsed.physicalSamples[1], 1.0)
        assertTrue(parsed.prefiltering.startsWith("missing=-32768 "))
        val whole = EcgExporter.parseEdf(
            EcgExporter.exportEdfFromRawCounts(rawCounts = doubleArrayOf(1.0, 2.0, 3.0, 4.0), sampleRateHz = 4.0, startEpochMs = 0L),
        )
        assertFalse(whole.prefiltering.contains("missing"))
    }

    @Test
    fun wfdbExportWritesValidFormat16HeaderAndDatWithStandard16BitChecksum() {
        val fs = 250.0
        val startMs = 1_760_000_000_000L
        val rTimes = listOf(0.4, 1.2, 2.0, 2.8)
        val intSamples = synthesizeEcgWaveform(rTimes, durationSec = 3.0, sampleRateHz = fs)
        val physMv = DoubleArray(intSamples.size) { intSamples[it] / 1000.0 }

        val export = EcgExporter.exportWfdb(
            recordName = "mg_ecg_001",
            physicalSamples = physMv,
            sampleRateHz = fs,
            startEpochMs = startMs,
            adcGain = 200.0,
            units = "mV",
        )

        assertEquals(physMv.size * 2, export.datBytes.size)
        assertTrue(EcgExporter.verifyWfdbChecksum(export))
        assertTrue(export.headerText.contains("# Not a medical diagnosis"))

        // Independently recompute 16-bit signed LE checksum from raw .dat bytes
        val buf = ByteBuffer.wrap(export.datBytes).order(ByteOrder.LITTLE_ENDIAN)
        var manualSum: Short = 0
        for (i in physMv.indices) {
            manualSum = (manualSum + buf.short).toShort()
        }
        assertEquals(manualSum.toInt(), export.checksum)

        // Verify .hea format lines
        val lines = export.headerText.lines().filter { it.isNotBlank() && !it.startsWith("#") }
        assertEquals(2, lines.size)
        assertTrue(lines[0].startsWith("mg_ecg_001 1 250 ${physMv.size}"))
        assertTrue(lines[1].startsWith("mg_ecg_001.dat 16 200/mV 16 0 ${export.initialValue} ${export.checksum} 0 ECG"))

        // Mutating one byte in .dat must break checksum verification
        val tampered = export.datBytes.copyOf()
        tampered[10] = (tampered[10].toInt() xor 0xFF).toByte()
        assertFalse(EcgExporter.verifyWfdbChecksum(export.copy(datBytes = tampered)))
    }
}
