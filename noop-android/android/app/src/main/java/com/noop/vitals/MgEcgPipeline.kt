package com.noop.vitals

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.zip.CRC32
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure-Kotlin WHOOP MG ("Labrador") ECG signal processing, Signal Quality Index (SQI),
 * and clinical-grade offline export pipeline (Issue #73).
 *
 * Clean-room implementation with zero external dependencies:
 * - R16/R17 packet stitching with sequence-number gap detection, dropped-sample accounting,
 *   and CRC-32 checksum verification.
 * - Pure-Kotlin 2nd-order Butterworth 0.5–40 Hz bandpass + configurable 50/60 Hz biquad notch.
 * - Pan-Tompkins / Hamilton adaptive QRS R-peak detector emitting beat timestamps (ms),
 *   instantaneous HR, R-R intervals, and gap-aware RMSSD.
 * - Explicit Signal Quality Index (`PASS`, `MARGINAL`, `REJECT_NOISY`) and non-diagnostic
 *   rhythm regularity summary (`REGULAR_SINUS_LIKE`, `IRREGULAR_REVIEW_SUGGESTED`,
 *   `UNINTERPRETABLE_NOISY`) always paired with [NON_DIAGNOSTIC_DISCLAIMER].
 * - Clinical-grade offline exporters: European Data Format (EDF) binary writer/parser and
 *   PhysioNet WFDB `.hea` + Format-16 `.dat` exporter with standard 16-bit signed checksum.
 */
object MgEcgPipeline {

    const val FORMULA_VERSION: String = "goose-mg-ecg-v1"

    /** Explicit non-diagnostic disclaimer attached to all SQI and rhythm summaries. */
    const val NON_DIAGNOSTIC_DISCLAIMER: String = "Not a medical diagnosis"

    /** Provenance for the sample rate attached to an ECG recording (`MG-F08`). */
    enum class RateProvenance {
        /**
         * Nominal assumption not yet settled by hardware timing verification
         * (e.g., R16 250 Hz vs 500 samples/strap-s pending hardware test T-MG-03).
         */
        UNVERIFIED_NOMINAL,

        /** Empirically measured on hardware (e.g., R17 live filtered 100 Hz stream). */
        EMPIRICALLY_MEASURED,
    }

    /** Provenance for rhythm regularity outputs (`MG-F09`). */
    enum class RhythmProvenance {
        /** Unvalidated heuristic regularity summary; never a clinical or diagnostic finding. */
        EXPERIMENTAL_HEURISTIC_UNVALIDATED,
    }

    /** Quarantined non-diagnostic rhythm regularity summary (`MG-F09`). */
    data class QuarantinedRhythmSummary(
        val summary: RhythmRegularitySummary,
        val provenance: RhythmProvenance = RhythmProvenance.EXPERIMENTAL_HEURISTIC_UNVALIDATED,
        val disclaimer: String = NON_DIAGNOSTIC_DISCLAIMER,
        val isClinicalFinding: Boolean = false,
    )

    enum class EcgRevision(
        val code: Int,
        val defaultSampleRateHz: Double,
        val adcResolutionBits: Int,
        val defaultSamplesPerPacket: Int,
        val adcRailMagnitude: Int,
        val defaultRateProvenance: RateProvenance,
    ) {
        /**
         * Flash-banked raw Labrador ECG record (signed 18-bit slots, capacity 500).
         * Sample rate is explicitly marked [RateProvenance.UNVERIFIED_NOMINAL] until hardware
         * test T-MG-03 settles 500 vs 250 Hz (`MG-F08`).
         */
        R16(
            code = 16,
            defaultSampleRateHz = 250.0,
            adcResolutionBits = 18,
            defaultSamplesPerPacket = 500,
            adcRailMagnitude = 131_000,
            defaultRateProvenance = RateProvenance.UNVERIFIED_NOMINAL,
        ),

        /** Live filtered Labrador ECG record (signed 16-bit slots, empirically observed 100 Hz). */
        R17(
            code = 17,
            defaultSampleRateHz = 100.0,
            adcResolutionBits = 16,
            defaultSamplesPerPacket = 100,
            adcRailMagnitude = 32_760,
            defaultRateProvenance = RateProvenance.EMPIRICALLY_MEASURED,
        ),
    }

    enum class MainsNotchMode(val frequencyHz: Double?) {
        NONE(null),
        HZ_50(50.0),
        HZ_60(60.0),
    }

    enum class EcgSqiVerdict {
        PASS,
        MARGINAL,
        REJECT_NOISY,
    }

    enum class RhythmRegularitySummary {
        REGULAR_SINUS_LIKE,
        IRREGULAR_REVIEW_SUGGESTED,
        UNINTERPRETABLE_NOISY,
    }

    /**
     * One R16 or R17 ECG packet with sequence number, timestamp, ADC samples, and CRC-32 checksum.
     */
    data class EcgPacket(
        val revision: EcgRevision,
        val sequenceNumber: Long,
        val timestampMs: Long,
        val samples: List<Int>,
        val sampleRateHz: Double = revision.defaultSampleRateHz,
        val checksum: Long = computeChecksum(revision, sequenceNumber, timestampMs, samples),
        val sampleRateProvenance: RateProvenance = revision.defaultRateProvenance,
    ) {
        fun verifyChecksum(): Boolean =
            checksum == computeChecksum(revision, sequenceNumber, timestampMs, samples)

        companion object {
            fun computeChecksum(
                revision: EcgRevision,
                sequenceNumber: Long,
                timestampMs: Long,
                samples: List<Int>,
            ): Long {
                val crc = CRC32()
                val headerBuf = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
                headerBuf.putInt(revision.code)
                headerBuf.putLong(sequenceNumber)
                headerBuf.putLong(timestampMs)
                headerBuf.putInt(samples.size)
                crc.update(headerBuf.array())

                val sampleBuf = ByteBuffer.allocate(samples.size * 4).order(ByteOrder.LITTLE_ENDIAN)
                for (s in samples) sampleBuf.putInt(s)
                crc.update(sampleBuf.array())
                return crc.value
            }

            fun create(
                revision: EcgRevision,
                sequenceNumber: Long,
                timestampMs: Long,
                samples: List<Int>,
                sampleRateHz: Double = revision.defaultSampleRateHz,
                sampleRateProvenance: RateProvenance = revision.defaultRateProvenance,
            ): EcgPacket = EcgPacket(
                revision = revision,
                sequenceNumber = sequenceNumber,
                timestampMs = timestampMs,
                samples = samples,
                sampleRateHz = sampleRateHz,
                checksum = computeChecksum(revision, sequenceNumber, timestampMs, samples),
                sampleRateProvenance = sampleRateProvenance,
            )
        }
    }

    /**
     * Result of stitching ordered R16/R17 [EcgPacket] frames into a contiguous timeline.
     */
    data class StitchedEcgRecording(
        val revision: EcgRevision,
        val sampleRateHz: Double,
        val startTimestampMs: Long,
        val rawSamples: DoubleArray,
        val rawIntSamples: IntArray,
        val validMask: BooleanArray,
        val gapRanges: List<IntRange>,
        val receivedPacketCount: Int,
        val validPacketCount: Int,
        val corruptedPacketCount: Int,
        val missingPacketCount: Int,
        val duplicatePacketCount: Int,
        val droppedSampleCount: Int,
        val totalExpectedSamples: Int,
        val droppedPacketRatio: Double,
        val sampleRateProvenance: RateProvenance = revision.defaultRateProvenance,
    ) {
        val sampleCount: Int get() = rawSamples.size
        val durationSec: Double get() = if (sampleRateHz > 0.0) rawSamples.size / sampleRateHz else 0.0
    }

    /**
     * Output of the pure-Kotlin DSP bandpass + notch filter chain.
     */
    data class FilteredEcgSignal(
        val filtered: DoubleArray,
        val highPassOnly: DoubleArray,
        val lowPassOnly: DoubleArray,
        val sampleRateHz: Double,
        val notchMode: MainsNotchMode,
        val notchApplied: Boolean,
        /** Non-null when `sampleRateHz <= 120.0`, warning that 60 Hz mains aliases below Nyquist (`MG-F09`). */
        val aliasingWarning: String? = null,
    )

    /**
     * Output of the Pan-Tompkins / Hamilton QRS R-peak detector.
     */
    data class QrsDetectionResult(
        val rPeakSampleIndices: List<Int>,
        val rPeakTimestampsMs: List<Double>,
        val rrIntervalsMs: List<Double>,
        val instantaneousHrBpm: List<Double>,
        val meanHrBpm: Double?,
        val medianHrBpm: Double?,
        val rmssdMs: Double?,
        val sdnnMs: Double?,
    )

    /**
     * Signal Quality Index (SQI) diagnostic metrics and verdict.
     */
    data class EcgSqiResult(
        val verdict: EcgSqiVerdict,
        val baselineWanderRatio: Double,
        val highFreqNoiseRatio: Double,
        val qrsSnrDb: Double,
        val clippingFraction: Double,
        val droppedPacketRatio: Double,
        val reasons: List<String>,
        val disclaimer: String = NON_DIAGNOSTIC_DISCLAIMER,
    )

    /**
     * Full end-to-end MG ECG analysis result.
     */
    data class EcgAnalysisResult(
        val formulaVersion: String,
        val stitched: StitchedEcgRecording,
        val filtered: FilteredEcgSignal,
        val qrs: QrsDetectionResult,
        val sqi: EcgSqiResult,
        val rhythmSummary: RhythmRegularitySummary,
        val disclaimer: String = NON_DIAGNOSTIC_DISCLAIMER,
        val rhythmProvenance: RhythmProvenance = RhythmProvenance.EXPERIMENTAL_HEURISTIC_UNVALIDATED,
        val sampleRateProvenance: RateProvenance = stitched.sampleRateProvenance,
        val amplitudeUnits: String = "ADU",
        val isAmplitudeCalibrated: Boolean = false,
        val quarantinedRhythm: QuarantinedRhythmSummary = QuarantinedRhythmSummary(
            summary = rhythmSummary,
            provenance = rhythmProvenance,
            disclaimer = disclaimer,
            isClinicalFinding = false,
        ),
        /**
         * Default non-diagnostic summary line for UI surfaces: never presents heuristic rhythm
         * categories as clinical findings and always carries [NON_DIAGNOSTIC_DISCLAIMER].
         */
        val defaultSummaryText: String = buildDefaultSummaryText(
            sqi = sqi,
            qrs = qrs,
            sampleRateProvenance = stitched.sampleRateProvenance,
            amplitudeUnits = amplitudeUnits,
            disclaimer = disclaimer,
        ),
    )

    data class Config(
        val lowCutoffHz: Double = 0.5,
        val highCutoffHz: Double = 40.0,
        val notchMode: MainsNotchMode = MainsNotchMode.NONE,
        val notchQ: Double = 30.0,
        val zeroPhaseFiltering: Boolean = true,
        /**
         * Optional calibrated conversion factor from raw ADC counts to physical mV.
         * Defaults to `null` (uncalibrated `ADU` / raw counts) — never fabricates `1000 counts/mV`
         * until hardware calibration is established (`MG-F08`).
         */
        val countsPerMillivolt: Double? = null,
        /** Optional explicit clipping rail in raw integer counts; defaults to revision ADC rail if null. */
        val clippingRailCounts: Int? = null,
        val minPhysiologicalRrMs: Double = 250.0,
        val maxPhysiologicalRrMs: Double = 2500.0,
        val maxClippingReject: Double = 0.05,
        val maxClippingMarginal: Double = 0.01,
        val maxDroppedPacketReject: Double = 0.15,
        val maxDroppedPacketMarginal: Double = 0.02,
        val minSnrRejectDb: Double = 5.0,
        val minSnrMarginalDb: Double = 10.0,
        val maxHfNoiseReject: Double = 0.45,
        val maxHfNoiseMarginal: Double = 0.25,
        val maxBaselineWanderReject: Double = 1.5,
        val maxBaselineWanderMarginal: Double = 0.60,
    )

    // ─────────────────────────────────────────────────────────────────────────
    // 1. R16 / R17 Packet Stitching
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Stitches R16 or R17 [EcgPacket] frames in sequence order, verifying CRC-32 checksums,
     * deduplicating duplicate sequence numbers, and accounting for missing/corrupted packets
     * and dropped samples.
     */
    fun stitchPackets(
        packets: List<EcgPacket>,
        expectedSamplesPerPacket: Int? = null,
    ): StitchedEcgRecording {
        if (packets.isEmpty()) {
            return StitchedEcgRecording(
                revision = EcgRevision.R16,
                sampleRateHz = EcgRevision.R16.defaultSampleRateHz,
                startTimestampMs = 0L,
                rawSamples = DoubleArray(0),
                rawIntSamples = IntArray(0),
                validMask = BooleanArray(0),
                gapRanges = emptyList(),
                receivedPacketCount = 0,
                validPacketCount = 0,
                corruptedPacketCount = 0,
                missingPacketCount = 0,
                duplicatePacketCount = 0,
                droppedSampleCount = 0,
                totalExpectedSamples = 0,
                droppedPacketRatio = 1.0,
            )
        }

        val revision = packets.first().revision
        val sampleRateHz = packets.first().sampleRateHz
        val rateProvenance = packets.first().sampleRateProvenance
        var corruptedCount = 0
        var duplicateCount = 0

        val validBySeq = LinkedHashMap<Long, EcgPacket>()
        var minSeq = Long.MAX_VALUE
        var maxSeq = Long.MIN_VALUE

        for (pkt in packets) {
            if (pkt.sequenceNumber < minSeq) minSeq = pkt.sequenceNumber
            if (pkt.sequenceNumber > maxSeq) maxSeq = pkt.sequenceNumber

            if (!pkt.verifyChecksum()) {
                corruptedCount++
                continue
            }
            if (validBySeq.containsKey(pkt.sequenceNumber)) {
                duplicateCount++
                continue
            }
            validBySeq[pkt.sequenceNumber] = pkt
        }

        val nominalPacketSamples = expectedSamplesPerPacket
            ?: validBySeq.values.firstOrNull { it.samples.isNotEmpty() }?.samples?.size
            ?: packets.firstOrNull { it.samples.isNotEmpty() }?.samples?.size
            ?: revision.defaultSamplesPerPacket

        if (validBySeq.isEmpty()) {
            val totalExpectedPackets = (maxSeq - minSeq + 1L).coerceAtLeast(packets.size.toLong()).toInt()
            val totalExpectedSamples = totalExpectedPackets * nominalPacketSamples
            return StitchedEcgRecording(
                revision = revision,
                sampleRateHz = sampleRateHz,
                startTimestampMs = packets.minOf { it.timestampMs },
                rawSamples = DoubleArray(0),
                rawIntSamples = IntArray(0),
                validMask = BooleanArray(0),
                gapRanges = emptyList(),
                receivedPacketCount = packets.size,
                validPacketCount = 0,
                corruptedPacketCount = corruptedCount,
                missingPacketCount = (totalExpectedPackets - corruptedCount).coerceAtLeast(0),
                duplicatePacketCount = duplicateCount,
                droppedSampleCount = totalExpectedSamples,
                totalExpectedSamples = totalExpectedSamples,
                droppedPacketRatio = 1.0,
            )
        }

        val sortedSeqs = validBySeq.keys.sorted()
        val firstValidSeq = sortedSeqs.first()
        val lastValidSeq = sortedSeqs.last()
        val firstPkt = validBySeq.getValue(firstValidSeq)

        // Account for any leading or trailing corrupted packets outside [firstValidSeq, lastValidSeq].
        val spanStartSeq = min(minSeq, firstValidSeq)
        val spanEndSeq = max(maxSeq, lastValidSeq)
        val totalExpectedPackets = (spanEndSeq - spanStartSeq + 1L).toInt().coerceAtLeast(1)

        // Compute start timestamp anchored to spanStartSeq.
        val packetDurationMs = (nominalPacketSamples * 1000.0 / sampleRateHz).toLong()
        val startTimestampMs = firstPkt.timestampMs - (firstValidSeq - spanStartSeq) * packetDurationMs

        val outDouble = ArrayList<Double>(totalExpectedPackets * nominalPacketSamples)
        val outInt = ArrayList<Int>(totalExpectedPackets * nominalPacketSamples)
        val outValid = ArrayList<Boolean>(totalExpectedPackets * nominalPacketSamples)
        val gapRanges = ArrayList<IntRange>()

        var missingCount = 0
        var droppedSamples = 0

        // Track which sequence numbers appeared as corrupted so we don't double-count missing vs corrupted.
        val corruptedSeqs = packets.filter { !it.verifyChecksum() }.map { it.sequenceNumber }.toSet()

        var seq = spanStartSeq
        while (seq <= spanEndSeq) {
            val pkt = validBySeq[seq]
            if (pkt != null) {
                for (s in pkt.samples) {
                    outDouble.add(s.toDouble())
                    outInt.add(s)
                    outValid.add(true)
                }
            } else {
                if (seq !in corruptedSeqs) {
                    missingCount++
                }
                val gapStart = outDouble.size
                repeat(nominalPacketSamples) {
                    outDouble.add(0.0)
                    outInt.add(0)
                    outValid.add(false)
                }
                val gapEnd = outDouble.size - 1
                if (gapEnd >= gapStart) {
                    // Merge adjacent gap ranges cleanly.
                    val lastGap = gapRanges.lastOrNull()
                    if (lastGap != null && lastGap.last + 1 == gapStart) {
                        gapRanges[gapRanges.lastIndex] = lastGap.first..gapEnd
                    } else {
                        gapRanges.add(gapStart..gapEnd)
                    }
                }
                droppedSamples += nominalPacketSamples
            }
            seq++
        }

        val totalExpectedSamples = outDouble.size
        val droppedPackets = (totalExpectedPackets - validBySeq.size).coerceAtLeast(0)
        val droppedRatio = (droppedPackets.toDouble() / totalExpectedPackets.toDouble()).coerceIn(0.0, 1.0)

        return StitchedEcgRecording(
            revision = revision,
            sampleRateHz = sampleRateHz,
            startTimestampMs = startTimestampMs,
            rawSamples = outDouble.toDoubleArray(),
            rawIntSamples = outInt.toIntArray(),
            validMask = outValid.toBooleanArray(),
            gapRanges = gapRanges,
            receivedPacketCount = packets.size,
            validPacketCount = validBySeq.size,
            corruptedPacketCount = corruptedCount,
            missingPacketCount = missingCount,
            duplicatePacketCount = duplicateCount,
            droppedSampleCount = droppedSamples,
            totalExpectedSamples = totalExpectedSamples,
            droppedPacketRatio = droppedRatio,
            sampleRateProvenance = rateProvenance,
        )
    }

    // ─────────────────────────────────────────────────────────────────────────
    // 2. Pure-Kotlin DSP Filter Chain (2nd-order Butterworth + Biquad Notch)
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Direct-Form II Transposed 2nd-order IIR biquad filter with zero-phase `filtfilt` support.
     */
    class BiquadFilter(
        val b0: Double,
        val b1: Double,
        val b2: Double,
        val a1: Double,
        val a2: Double,
    ) {
        /** Causal forward filtering pass. */
        fun filter(input: DoubleArray): DoubleArray {
            if (input.isEmpty()) return DoubleArray(0)
            val output = DoubleArray(input.size)
            var z1 = 0.0
            var z2 = 0.0
            for (i in input.indices) {
                val x = input[i]
                val y = b0 * x + z1
                z1 = b1 * x - a1 * y + z2
                z2 = b2 * x - a2 * y
                output[i] = y
            }
            return output
        }

        /**
         * Zero-phase forward-backward IIR filtering with odd-symmetric reflection padding
         * to eliminate phase lag and edge transients.
         */
        fun filtfilt(input: DoubleArray): DoubleArray {
            val n = input.size
            if (n < 4) return filter(input)
            val padLen = min(max(12, n / 4), min(n - 1, 300))
            val padded = DoubleArray(n + 2 * padLen)
            val x0 = input[0]
            val xEnd = input[n - 1]

            for (i in 0 until padLen) {
                padded[i] = 2.0 * x0 - input[padLen - i]
            }
            System.arraycopy(input, 0, padded, padLen, n)
            for (i in 0 until padLen) {
                padded[padLen + n + i] = 2.0 * xEnd - input[n - 2 - i]
            }

            // Forward pass initialized at steady-state DC edge value.
            val fwd = filterWithInitialState(padded, padded[0])
            // Reverse
            val revIn = DoubleArray(padded.size) { idx -> fwd[padded.size - 1 - idx] }
            val revOut = filterWithInitialState(revIn, revIn[0])
            // Reverse back and strip padding
            return DoubleArray(n) { i -> revOut[padded.size - 1 - (padLen + i)] }
        }

        private fun filterWithInitialState(input: DoubleArray, initialVal: Double): DoubleArray {
            val output = DoubleArray(input.size)
            // Compute DC steady-state internal states for DF-II transposed:
            // y_ss = H(1) * x0; z2_ss = (b2 - a2 * H(1)) * x0; z1_ss = (b1 - a1 * H(1)) * x0 + z2_ss
            val denom = 1.0 + a1 + a2
            val dcGain = if (abs(denom) > 1e-12) (b0 + b1 + b2) / denom else 0.0
            var z2 = (b2 - a2 * dcGain) * initialVal
            var z1 = (b1 - a1 * dcGain) * initialVal + z2
            for (i in input.indices) {
                val x = input[i]
                val y = b0 * x + z1
                z1 = b1 * x - a1 * y + z2
                z2 = b2 * x - a2 * y
                output[i] = y
            }
            return output
        }

        companion object {
            private val BUTTERWORTH_Q = 1.0 / sqrt(2.0)

            fun butterworthLowPass2nd(cutoffHz: Double, sampleRateHz: Double): BiquadFilter {
                val nyquist = sampleRateHz / 2.0
                val fc = cutoffHz.coerceIn(1e-3, nyquist * 0.96)
                val w0 = 2.0 * PI * fc / sampleRateHz
                val cosW0 = cos(w0)
                val sinW0 = sin(w0)
                val alpha = sinW0 / (2.0 * BUTTERWORTH_Q)
                val a0 = 1.0 + alpha
                return BiquadFilter(
                    b0 = ((1.0 - cosW0) / 2.0) / a0,
                    b1 = (1.0 - cosW0) / a0,
                    b2 = ((1.0 - cosW0) / 2.0) / a0,
                    a1 = (-2.0 * cosW0) / a0,
                    a2 = (1.0 - alpha) / a0,
                )
            }

            fun butterworthHighPass2nd(cutoffHz: Double, sampleRateHz: Double): BiquadFilter {
                val nyquist = sampleRateHz / 2.0
                val fc = cutoffHz.coerceIn(1e-3, nyquist * 0.96)
                val w0 = 2.0 * PI * fc / sampleRateHz
                val cosW0 = cos(w0)
                val sinW0 = sin(w0)
                val alpha = sinW0 / (2.0 * BUTTERWORTH_Q)
                val a0 = 1.0 + alpha
                return BiquadFilter(
                    b0 = ((1.0 + cosW0) / 2.0) / a0,
                    b1 = (-(1.0 + cosW0)) / a0,
                    b2 = ((1.0 + cosW0) / 2.0) / a0,
                    a1 = (-2.0 * cosW0) / a0,
                    a2 = (1.0 - alpha) / a0,
                )
            }

            fun notch(centerHz: Double, sampleRateHz: Double, q: Double = 30.0): BiquadFilter {
                val nyquist = sampleRateHz / 2.0
                val f0 = centerHz.coerceIn(1e-3, nyquist * 0.96)
                val w0 = 2.0 * PI * f0 / sampleRateHz
                val cosW0 = cos(w0)
                val sinW0 = sin(w0)
                val alpha = sinW0 / (2.0 * q.coerceAtLeast(1.0))
                val a0 = 1.0 + alpha
                return BiquadFilter(
                    b0 = 1.0 / a0,
                    b1 = (-2.0 * cosW0) / a0,
                    b2 = 1.0 / a0,
                    a1 = (-2.0 * cosW0) / a0,
                    a2 = (1.0 - alpha) / a0,
                )
            }
        }
    }

    /**
     * Applies 2nd-order Butterworth bandpass (default 0.5–40 Hz) and optional 50/60 Hz biquad notch.
     *
     * Guards against Nyquist aliasing (`MG-F09`): when `sampleRateHz <= 120.0` (e.g., 100 Hz R17
     * where Nyquist = 50 Hz), `60 Hz` mains aliases to `|sampleRateHz - 60|` Hz (40 Hz at 100 Hz),
     * so any `60 Hz` notch request is a strict no-op (`notchApplied = false`) and [FilteredEcgSignal.aliasingWarning]
     * is populated.
     */
    fun filterSignal(
        rawSamples: DoubleArray,
        sampleRateHz: Double,
        config: Config = Config(),
    ): FilteredEcgSignal {
        val nyquist = sampleRateHz / 2.0
        val aliasingWarning = if (sampleRateHz <= 120.0) {
            val aliasedHz = abs(sampleRateHz - 60.0)
            if (config.notchMode == MainsNotchMode.HZ_60) {
                "60 Hz mains exceeds Nyquist (${"%.1f".format(Locale.US, nyquist)} Hz at ${"%.1f".format(Locale.US, sampleRateHz)} Hz) and aliases to ${"%.1f".format(Locale.US, aliasedHz)} Hz; 60 Hz notch skipped"
            } else {
                "60 Hz mains aliases to ${"%.1f".format(Locale.US, aliasedHz)} Hz at ${"%.1f".format(Locale.US, sampleRateHz)} Hz sample rate (Nyquist ${"%.1f".format(Locale.US, nyquist)} Hz <= 60 Hz)"
            }
        } else {
            null
        }
        if (rawSamples.isEmpty()) {
            return FilteredEcgSignal(
                filtered = DoubleArray(0),
                highPassOnly = DoubleArray(0),
                lowPassOnly = DoubleArray(0),
                sampleRateHz = sampleRateHz,
                notchMode = config.notchMode,
                notchApplied = false,
                aliasingWarning = aliasingWarning,
            )
        }

        val apply: BiquadFilter.(DoubleArray) -> DoubleArray = { data ->
            if (config.zeroPhaseFiltering) filtfilt(data) else filter(data)
        }

        val hp = BiquadFilter.butterworthHighPass2nd(config.lowCutoffHz, sampleRateHz)
        val lpCutoff = min(config.highCutoffHz, sampleRateHz * 0.45)
        val lp = BiquadFilter.butterworthLowPass2nd(lpCutoff, sampleRateHz)

        val hpOut = hp.apply(rawSamples)
        val lpOut = lp.apply(rawSamples)
        var bpOut = lp.apply(hpOut)

        val notchFreq = config.notchMode.frequencyHz
        val canApplyNotch = notchFreq != null && nyquist > notchFreq && notchFreq < sampleRateHz * 0.48
        if (canApplyNotch) {
            val notch = BiquadFilter.notch(notchFreq!!, sampleRateHz, config.notchQ)
            bpOut = notch.apply(bpOut)
        }

        return FilteredEcgSignal(
            filtered = bpOut,
            highPassOnly = hpOut,
            lowPassOnly = lpOut,
            sampleRateHz = sampleRateHz,
            notchMode = config.notchMode,
            notchApplied = canApplyNotch,
            aliasingWarning = aliasingWarning,
        )
    }

    /**
     * Parabolic (3-point quadratic) sub-sample apex refinement around [index] in [samples].
     *
     * Improves R-peak timing precision on lower-rate streams (such as 100 Hz R17) from ±5 ms
     * quantization to sub-sample resolution while clamping offset to `[-0.5, +0.5]` samples.
     */
    fun refinePeakParabolic(samples: DoubleArray, index: Int): Double {
        if (index <= 0 || index >= samples.size - 1) return index.toDouble()
        val yPrev = samples[index - 1]
        val yMid = samples[index]
        val yNext = samples[index + 1]
        val denom = yPrev - 2.0 * yMid + yNext
        if (abs(denom) <= 1e-12) return index.toDouble()
        val delta = (0.5 * (yPrev - yNext) / denom).coerceIn(-0.5, 0.5)
        return index.toDouble() + delta
    }

    // ─────────────────────────────────────────────────────────────────────────
    // 3. Pan-Tompkins / Hamilton QRS R-Peak Detector
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Detects QRS R-peaks using Pan-Tompkins / Hamilton bandpass -> 5-point derivative ->
     * squaring -> moving-window integration -> adaptive dual-threshold + search-back + T-wave check,
     * followed by exact peak refinement on the 0.5–40 Hz filtered waveform.
     */
    fun detectQrs(
        filteredSamples: DoubleArray,
        sampleRateHz: Double,
        startTimestampMs: Long = 0L,
        validMask: BooleanArray? = null,
        config: Config = Config(),
    ): QrsDetectionResult {
        val n = filteredSamples.size
        if (n < max(10, (sampleRateHz * 0.5).roundToInt())) {
            return emptyQrsResult()
        }

        // QRS-emphasis bandpass (5–15 Hz) for envelope extraction.
        val qrsHp = BiquadFilter.butterworthHighPass2nd(5.0, sampleRateHz)
        val qrsLp = BiquadFilter.butterworthLowPass2nd(min(15.0, sampleRateHz * 0.40), sampleRateHz)
        val qrsBand = qrsLp.filtfilt(qrsHp.filtfilt(filteredSamples))

        // 5-point Pan-Tompkins derivative: y[n] = (-x[n-2] - 2x[n-1] + 2x[n+1] + x[n+2]) / 8
        val deriv = DoubleArray(n)
        for (i in 2 until n - 2) {
            deriv[i] = (-qrsBand[i - 2] - 2.0 * qrsBand[i - 1] + 2.0 * qrsBand[i + 1] + qrsBand[i + 2]) / 8.0
        }

        // Squaring
        val squared = DoubleArray(n) { i -> deriv[i] * deriv[i] }

        // Centered moving-window integration (~150 ms)
        val win = max(1, (0.150 * sampleRateHz).roundToInt())
        val halfWin = win / 2
        val mwi = DoubleArray(n)
        val prefix = DoubleArray(n + 1)
        for (i in 0 until n) prefix[i + 1] = prefix[i] + squared[i]
        for (i in 0 until n) {
            val lo = max(0, i - halfWin)
            val hi = min(n - 1, i + halfWin)
            mwi[i] = (prefix[hi + 1] - prefix[lo]) / (hi - lo + 1).toDouble()
        }

        // Mask out gap regions (plus small guard margin around gaps) so dropouts never trigger false peaks.
        val gapMargin = max(2, (0.080 * sampleRateHz).roundToInt())
        val usable = BooleanArray(n) { true }
        if (validMask != null && validMask.size == n) {
            for (i in 0 until n) {
                if (!validMask[i]) {
                    val lo = max(0, i - gapMargin)
                    val hi = min(n - 1, i + gapMargin)
                    for (k in lo..hi) usable[k] = false
                }
            }
            for (i in 0 until n) {
                if (!usable[i]) mwi[i] = 0.0
            }
        }

        // Collect all local maxima in MWI, skipping boundary samples inside the MWI/filter edge zone.
        val edgeGuard = min(n / 10, max(2, (0.150 * sampleRateHz).roundToInt()))
        val candidates = ArrayList<Int>()
        for (i in max(1, edgeGuard) until min(n - 1, n - edgeGuard)) {
            if (usable[i] && mwi[i] > 0.0 && mwi[i] >= mwi[i - 1] && mwi[i] > mwi[i + 1]) {
                candidates.add(i)
            }
        }
        if (candidates.isEmpty()) return emptyQrsResult()

        // Initialize adaptive thresholds from initial 2 seconds (guarded against boundary transients).
        val initStart = max(0, edgeGuard)
        val initEnd = min(n - edgeGuard, max(initStart + 1, (2.0 * sampleRateHz).roundToInt()))
        var initMax = 0.0
        val initVals = ArrayList<Double>((initEnd - initStart).coerceAtLeast(0))
        for (i in initStart until initEnd) {
            if (usable[i]) {
                if (mwi[i] > initMax) initMax = mwi[i]
                initVals.add(mwi[i])
            }
        }
        if (initMax <= 1e-12) {
            // Fallback across entire interior signal in case recording started with a packet gap.
            for (i in initStart until max(initStart, n - edgeGuard)) {
                if (usable[i] && mwi[i] > initMax) initMax = mwi[i]
            }
        }
        if (initMax <= 1e-12) return emptyQrsResult()

        var spki = 0.50 * initMax
        var npki = if (initVals.isNotEmpty()) 0.15 * exactMedian(initVals.toDoubleArray()) else 0.05 * initMax
        var thresholdI1 = npki + 0.25 * (spki - npki)
        var thresholdI2 = 0.5 * thresholdI1

        val refractorySamples = max(1, (0.200 * sampleRateHz).roundToInt())
        val tWaveWindowSamples = max(1, (0.360 * sampleRateHz).roundToInt())
        val searchRadiusSamples = max(1, (0.080 * sampleRateHz).roundToInt())

        val acceptedMwiPeaks = ArrayList<Int>()
        val recentRrSamples = ArrayList<Int>()
        val skippedCandidates = ArrayList<Int>()

        fun maxSlopeNear(idx: Int): Double {
            val lo = max(0, idx - searchRadiusSamples)
            val hi = min(n - 1, idx + searchRadiusSamples)
            var mx = 0.0
            for (k in lo..hi) {
                val a = abs(deriv[k])
                if (a > mx) mx = a
            }
            return mx
        }

        fun hasGapBetween(a: Int, b: Int): Boolean {
            if (validMask == null || validMask.size != n) return false
            val lo = max(0, a)
            val hi = min(n - 1, b)
            for (k in lo..hi) if (!validMask[k]) return true
            return false
        }

        var lastPeakSlope = 0.0
        for (cand in candidates) {
            val peakVal = mwi[cand]
            val lastPeak = acceptedMwiPeaks.lastOrNull()

            // Search-back if interval exceeded 1.66 * average RR without a gap.
            if (lastPeak != null && recentRrSamples.size >= 2) {
                val avgRr = recentRrSamples.takeLast(8).average()
                if (cand - lastPeak > (1.66 * avgRr).roundToInt() && !hasGapBetween(lastPeak, cand)) {
                    val missed = skippedCandidates
                        .filter { it > lastPeak + refractorySamples && it < cand - refractorySamples && mwi[it] >= thresholdI2 }
                        .maxByOrNull { mwi[it] }
                    if (missed != null) {
                        acceptedMwiPeaks.add(missed)
                        recentRrSamples.add(missed - lastPeak)
                        spki = 0.25 * mwi[missed] + 0.75 * spki
                        thresholdI1 = npki + 0.25 * (spki - npki)
                        thresholdI2 = 0.5 * thresholdI1
                        lastPeakSlope = maxSlopeNear(missed)
                    }
                }
            }

            val currentLast = acceptedMwiPeaks.lastOrNull()
            if (currentLast != null && cand - currentLast < refractorySamples) {
                // Inside refractory period: keep stronger peak if significantly higher.
                if (peakVal > mwi[currentLast]) {
                    acceptedMwiPeaks[acceptedMwiPeaks.lastIndex] = cand
                    lastPeakSlope = maxSlopeNear(cand)
                }
                continue
            }

            if (peakVal >= thresholdI1) {
                // T-wave discrimination if within 360 ms of prior QRS.
                val candSlope = maxSlopeNear(cand)
                val isTWave = currentLast != null &&
                    (cand - currentLast) < tWaveWindowSamples &&
                    lastPeakSlope > 0.0 &&
                    candSlope < 0.5 * lastPeakSlope

                if (isTWave) {
                    npki = 0.125 * peakVal + 0.875 * npki
                } else {
                    if (currentLast != null && !hasGapBetween(currentLast, cand)) {
                        val rr = cand - currentLast
                        val rrMs = rr * 1000.0 / sampleRateHz
                        if (rrMs in config.minPhysiologicalRrMs..config.maxPhysiologicalRrMs) {
                            recentRrSamples.add(rr)
                        }
                    }
                    acceptedMwiPeaks.add(cand)
                    spki = 0.125 * peakVal + 0.875 * spki
                    lastPeakSlope = candSlope
                }
                thresholdI1 = npki + 0.25 * (spki - npki)
                thresholdI2 = 0.5 * thresholdI1
            } else {
                skippedCandidates.add(cand)
                npki = 0.125 * peakVal + 0.875 * npki
                thresholdI1 = npki + 0.25 * (spki - npki)
                thresholdI2 = 0.5 * thresholdI1
            }
        }

        if (acceptedMwiPeaks.isEmpty()) return emptyQrsResult()

        // Determine dominant QRS polarity so inverted leads still refine consistently.
        var posSum = 0.0
        var negSum = 0.0
        for (p in acceptedMwiPeaks) {
            val lo = max(0, p - searchRadiusSamples)
            val hi = min(n - 1, p + searchRadiusSamples)
            var localMax = 0.0
            var localMin = 0.0
            for (k in lo..hi) {
                if (filteredSamples[k] > localMax) localMax = filteredSamples[k]
                if (filteredSamples[k] < localMin) localMin = filteredSamples[k]
            }
            posSum += localMax
            negSum += abs(localMin)
        }
        val preferPositive = posSum >= negSum

        // Refine each MWI peak to exact local extremum in 0.5–40 Hz filtered waveform.
        val refined = ArrayList<Int>(acceptedMwiPeaks.size)
        for (p in acceptedMwiPeaks) {
            val lo = max(0, p - searchRadiusSamples)
            val hi = min(n - 1, p + searchRadiusSamples)
            var bestIdx = p
            var bestScore = Double.NEGATIVE_INFINITY
            for (k in lo..hi) {
                if (!usable[k]) continue
                val score = if (preferPositive) filteredSamples[k] else -filteredSamples[k]
                if (score > bestScore) {
                    bestScore = score
                    bestIdx = k
                }
            }
            val prev = refined.lastOrNull()
            if (prev == null || bestIdx - prev >= refractorySamples) {
                refined.add(bestIdx)
            } else {
                val prevScore = if (preferPositive) filteredSamples[prev] else -filteredSamples[prev]
                if (bestScore > prevScore) {
                    refined[refined.lastIndex] = bestIdx
                }
            }
        }

        val timestampsMs = refined.map { idx ->
            startTimestampMs + refinePeakParabolic(filteredSamples, idx) * 1000.0 / sampleRateHz
        }

        // Compute gap-aware R-R intervals and instantaneous HR.
        val rrSegments = ArrayList<MutableList<Double>>()
        var currentSeg = ArrayList<Double>()
        val allRr = ArrayList<Double>()

        for (i in 1 until refined.size) {
            val a = refined[i - 1]
            val b = refined[i]
            val crossedGap = hasGapBetween(a, b)
            val rrMs = (b - a) * 1000.0 / sampleRateHz
            if (!crossedGap && rrMs in config.minPhysiologicalRrMs..config.maxPhysiologicalRrMs) {
                allRr.add(rrMs)
                currentSeg.add(rrMs)
            } else if (currentSeg.isNotEmpty()) {
                rrSegments.add(currentSeg)
                currentSeg = ArrayList()
            }
        }
        if (currentSeg.isNotEmpty()) rrSegments.add(currentSeg)

        val instHr = allRr.map { 60_000.0 / it }
        val meanHr = if (instHr.isNotEmpty()) instHr.average() else null
        val medianHr = if (instHr.isNotEmpty()) exactMedian(instHr.toDoubleArray()) else null

        // Gap-aware RMSSD (Task Force 1996)
        var sumSqDiff = 0.0
        var diffCount = 0
        for (seg in rrSegments) {
            for (i in 1 until seg.size) {
                val d = seg[i] - seg[i - 1]
                sumSqDiff += d * d
                diffCount++
            }
        }
        val rmssd = if (diffCount > 0) sqrt(sumSqDiff / diffCount.toDouble()) else null

        val sdnn = if (allRr.size >= 2) {
            val meanRr = allRr.average()
            val variance = allRr.sumOf { (it - meanRr) * (it - meanRr) } / (allRr.size - 1).toDouble()
            sqrt(variance)
        } else {
            null
        }

        return QrsDetectionResult(
            rPeakSampleIndices = refined,
            rPeakTimestampsMs = timestampsMs,
            rrIntervalsMs = allRr,
            instantaneousHrBpm = instHr,
            meanHrBpm = meanHr,
            medianHrBpm = medianHr,
            rmssdMs = rmssd,
            sdnnMs = sdnn,
        )
    }

    // ─────────────────────────────────────────────────────────────────────────
    // 4. Signal Quality Index (SQI) & Non-Diagnostic Rhythm Summary
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Evaluates baseline wander, high-frequency/out-of-QRS noise & QRS SNR, ADC/plateau clipping,
     * and dropped-packet ratio to produce an explicit [EcgSqiResult].
     */
    fun evaluateSqi(
        stitched: StitchedEcgRecording,
        filtered: FilteredEcgSignal,
        qrs: QrsDetectionResult,
        config: Config = Config(),
    ): EcgSqiResult {
        val n = stitched.sampleCount
        val fs = stitched.sampleRateHz
        val validMask = stitched.validMask
        val validCount = validMask.count { it }

        if (n == 0 || validCount < max(10, (fs * 0.5).roundToInt())) {
            return EcgSqiResult(
                verdict = EcgSqiVerdict.REJECT_NOISY,
                baselineWanderRatio = Double.POSITIVE_INFINITY,
                highFreqNoiseRatio = 1.0,
                qrsSnrDb = -40.0,
                clippingFraction = 0.0,
                droppedPacketRatio = stitched.droppedPacketRatio,
                reasons = listOf("insufficient_valid_samples"),
            )
        }

        // Compute valid-sample DC mean of raw signal.
        var rawMean = 0.0
        for (i in 0 until n) if (validMask[i]) rawMean += stitched.rawSamples[i]
        rawMean /= validCount.toDouble()

        // Filtered RMS on valid samples.
        var filtSq = 0.0
        var driftSq = 0.0
        var hfRawSq = 0.0
        for (i in 0 until n) {
            if (!validMask[i]) continue
            val f = filtered.filtered[i]
            filtSq += f * f
            val rawZeroMean = stitched.rawSamples[i] - rawMean
            val drift = rawZeroMean - filtered.highPassOnly[i]
            driftSq += drift * drift
            val hfRaw = stitched.rawSamples[i] - filtered.lowPassOnly[i]
            hfRawSq += hfRaw * hfRaw
        }

        val filteredRms = sqrt(filtSq / validCount.toDouble())
        val driftRms = sqrt(driftSq / validCount.toDouble())
        val hfRawRms = sqrt(hfRawSq / validCount.toDouble())

        if (filteredRms < 1e-6) {
            return EcgSqiResult(
                verdict = EcgSqiVerdict.REJECT_NOISY,
                baselineWanderRatio = 0.0,
                highFreqNoiseRatio = 1.0,
                qrsSnrDb = -40.0,
                clippingFraction = computeClippingFraction(stitched, config),
                droppedPacketRatio = stitched.droppedPacketRatio,
                reasons = listOf("flatline_signal"),
            )
        }

        val baselineWanderRatio = driftRms / filteredRms

        // Clipping fraction: ADC rail saturation OR flat-top plateau runs at waveform extremes.
        val clippingFraction = computeClippingFraction(stitched, config)

        // QRS signal RMS inside +-60 ms of detected R-peaks vs noise RMS from:
        // (1) in-band high-frequency (> 18 Hz) outside +-80 ms QRS windows (excludes P and T waves),
        // (2) raw > 40 Hz out-of-band energy.
        val qrsHalf = max(1, (0.060 * fs).roundToInt())
        val qrsExclHalf = max(1, (0.080 * fs).roundToInt())
        val inQrs = BooleanArray(n)
        val nearQrs = BooleanArray(n)
        for (p in qrs.rPeakSampleIndices) {
            for (k in max(0, p - qrsHalf)..min(n - 1, p + qrsHalf)) inQrs[k] = true
            for (k in max(0, p - qrsExclHalf)..min(n - 1, p + qrsExclHalf)) nearQrs[k] = true
        }

        val inBandHfFilter = BiquadFilter.butterworthHighPass2nd(min(18.0, fs * 0.35), fs)
        val inBandHf = inBandHfFilter.filtfilt(filtered.filtered)

        var qrsSq = 0.0
        var qrsCnt = 0
        var outQrsHfSq = 0.0
        var outQrsCnt = 0
        for (i in 0 until n) {
            if (!validMask[i]) continue
            if (inQrs[i]) {
                val v = filtered.filtered[i]
                qrsSq += v * v
                qrsCnt++
            }
            if (!nearQrs[i]) {
                val h = inBandHf[i]
                outQrsHfSq += h * h
                outQrsCnt++
            }
        }

        val qrsRms = if (qrsCnt > 0) sqrt(qrsSq / qrsCnt.toDouble()) else filteredRms
        val outQrsInBandHfRms = if (outQrsCnt > 0) sqrt(outQrsHfSq / outQrsCnt.toDouble()) else 0.0

        // Combine out-of-QRS in-band (>18 Hz) noise and raw (>40 Hz) noise (avoid double counting if notch removed mains).
        val combinedNoiseRms = sqrt(outQrsInBandHfRms * outQrsInBandHfRms + hfRawRms * hfRawRms)
        val highFreqNoiseRatio = (combinedNoiseRms / max(qrsRms, 1e-9)).coerceAtLeast(0.0)
        val qrsSnrDb = if (combinedNoiseRms <= 1e-9) {
            40.0
        } else {
            (20.0 * log10(max(qrsRms, 1e-9) / combinedNoiseRms)).coerceIn(-40.0, 40.0)
        }

        val reasons = ArrayList<String>()
        var reject = false
        var marginal = false

        val minExpectedBeats = max(2, (stitched.durationSec * 0.35).toInt())
        if (qrs.rPeakSampleIndices.size < minExpectedBeats) {
            reject = true
            reasons.add("insufficient_qrs_beats")
        }
        if (clippingFraction > config.maxClippingReject) {
            reject = true
            reasons.add("severe_clipping")
        } else if (clippingFraction > config.maxClippingMarginal) {
            marginal = true
            reasons.add("moderate_clipping")
        }

        if (stitched.droppedPacketRatio > config.maxDroppedPacketReject) {
            reject = true
            reasons.add("high_packet_loss")
        } else if (stitched.droppedPacketRatio > config.maxDroppedPacketMarginal) {
            marginal = true
            reasons.add("moderate_packet_loss")
        }

        if (qrsSnrDb < config.minSnrRejectDb) {
            reject = true
            reasons.add("low_qrs_snr")
        } else if (qrsSnrDb < config.minSnrMarginalDb) {
            marginal = true
            reasons.add("marginal_qrs_snr")
        }

        if (highFreqNoiseRatio > config.maxHfNoiseReject) {
            reject = true
            reasons.add("excessive_high_freq_noise")
        } else if (highFreqNoiseRatio > config.maxHfNoiseMarginal) {
            marginal = true
            reasons.add("moderate_high_freq_noise")
        }

        if (baselineWanderRatio > config.maxBaselineWanderReject) {
            reject = true
            reasons.add("excessive_baseline_wander")
        } else if (baselineWanderRatio > config.maxBaselineWanderMarginal) {
            marginal = true
            reasons.add("moderate_baseline_wander")
        }

        val verdict = when {
            reject -> EcgSqiVerdict.REJECT_NOISY
            marginal -> EcgSqiVerdict.MARGINAL
            else -> EcgSqiVerdict.PASS
        }

        return EcgSqiResult(
            verdict = verdict,
            baselineWanderRatio = baselineWanderRatio,
            highFreqNoiseRatio = highFreqNoiseRatio,
            qrsSnrDb = qrsSnrDb,
            clippingFraction = clippingFraction,
            droppedPacketRatio = stitched.droppedPacketRatio,
            reasons = reasons,
            disclaimer = NON_DIAGNOSTIC_DISCLAIMER,
        )
    }

    /**
     * Classifies rhythm regularity strictly as a non-diagnostic summary.
     */
    fun classifyRhythmRegularity(
        sqi: EcgSqiResult,
        qrs: QrsDetectionResult,
    ): RhythmRegularitySummary {
        if (sqi.verdict == EcgSqiVerdict.REJECT_NOISY || qrs.rrIntervalsMs.size < 3) {
            return RhythmRegularitySummary.UNINTERPRETABLE_NOISY
        }
        val rr = qrs.rrIntervalsMs
        val meanRr = rr.average()
        if (meanRr <= 0.0) return RhythmRegularitySummary.UNINTERPRETABLE_NOISY

        val sdnn = qrs.sdnnMs ?: 0.0
        val rmssd = qrs.rmssdMs ?: 0.0
        val cv = sdnn / meanRr
        val normRmssd = rmssd / meanRr

        var bigJumps = 0
        for (i in 1 until rr.size) {
            val relJump = abs(rr[i] - rr[i - 1]) / max(rr[i - 1], 1.0)
            if (relJump > 0.20) bigJumps++
        }
        val jumpFraction = if (rr.size > 1) bigJumps.toDouble() / (rr.size - 1).toDouble() else 0.0

        return if (cv > 0.15 || normRmssd > 0.18 || jumpFraction > 0.25) {
            RhythmRegularitySummary.IRREGULAR_REVIEW_SUGGESTED
        } else {
            RhythmRegularitySummary.REGULAR_SINUS_LIKE
        }
    }

    /**
     * Full pipeline entry point from raw R16/R17 [EcgPacket] frames.
     */
    fun analyzePackets(
        packets: List<EcgPacket>,
        config: Config = Config(),
        expectedSamplesPerPacket: Int? = null,
    ): EcgAnalysisResult {
        val stitched = stitchPackets(packets, expectedSamplesPerPacket)
        val filtered = filterSignal(stitched.rawSamples, stitched.sampleRateHz, config)
        val qrs = detectQrs(
            filteredSamples = filtered.filtered,
            sampleRateHz = stitched.sampleRateHz,
            startTimestampMs = stitched.startTimestampMs,
            validMask = stitched.validMask,
            config = config,
        )
        val sqi = evaluateSqi(stitched, filtered, qrs, config)
        val rhythm = classifyRhythmRegularity(sqi, qrs)
        val calibrated = config.countsPerMillivolt != null && config.countsPerMillivolt > 0.0
        val units = if (calibrated) "mV" else "ADU"
        return EcgAnalysisResult(
            formulaVersion = FORMULA_VERSION,
            stitched = stitched,
            filtered = filtered,
            qrs = qrs,
            sqi = sqi,
            rhythmSummary = rhythm,
            disclaimer = NON_DIAGNOSTIC_DISCLAIMER,
            rhythmProvenance = RhythmProvenance.EXPERIMENTAL_HEURISTIC_UNVALIDATED,
            sampleRateProvenance = stitched.sampleRateProvenance,
            amplitudeUnits = units,
            isAmplitudeCalibrated = calibrated,
            quarantinedRhythm = QuarantinedRhythmSummary(
                summary = rhythm,
                provenance = RhythmProvenance.EXPERIMENTAL_HEURISTIC_UNVALIDATED,
                disclaimer = NON_DIAGNOSTIC_DISCLAIMER,
                isClinicalFinding = false,
            ),
            defaultSummaryText = buildDefaultSummaryText(
                sqi = sqi,
                qrs = qrs,
                sampleRateProvenance = stitched.sampleRateProvenance,
                amplitudeUnits = units,
                disclaimer = NON_DIAGNOSTIC_DISCLAIMER,
            ),
        )
    }

    private fun buildDefaultSummaryText(
        sqi: EcgSqiResult,
        qrs: QrsDetectionResult,
        sampleRateProvenance: RateProvenance,
        amplitudeUnits: String,
        disclaimer: String,
    ): String {
        val hrText = qrs.meanHrBpm?.let { "${"%.1f".format(Locale.US, it)} bpm" } ?: "unavailable"
        val rateNote = if (sampleRateProvenance == RateProvenance.UNVERIFIED_NOMINAL) {
            "rate=unverified_nominal"
        } else {
            "rate=empirically_measured"
        }
        return "SQI=${sqi.verdict.name}, meanHR=$hrText, units=$amplitudeUnits, $rateNote — $disclaimer"
    }

    private fun computeClippingFraction(stitched: StitchedEcgRecording, config: Config): Double {
        val samples = stitched.rawIntSamples
        val valid = stitched.validMask
        val validCount = valid.count { it }
        if (validCount == 0) return 0.0

        val rail = config.clippingRailCounts ?: stitched.revision.adcRailMagnitude
        var maxAbs = 0
        for (i in samples.indices) {
            if (valid[i]) {
                val a = abs(samples[i])
                if (a > maxAbs) maxAbs = a
            }
        }
        val extremeThreshold = (maxAbs * 0.98).toInt()

        val clipped = BooleanArray(samples.size)
        var i = 0
        while (i < samples.size) {
            if (!valid[i]) {
                i++
                continue
            }
            if (abs(samples[i]) >= rail) {
                clipped[i] = true
                i++
                continue
            }
            // Detect flat-top saturation runs (>= 4 consecutive identical samples at signal extreme).
            var j = i + 1
            while (j < samples.size && valid[j] && samples[j] == samples[i]) j++
            val runLen = j - i
            if (runLen >= 4 && maxAbs > 0 && abs(samples[i]) >= extremeThreshold) {
                for (k in i until j) clipped[k] = true
            }
            i = j
        }

        val clippedCount = clipped.count { it }
        return clippedCount.toDouble() / validCount.toDouble()
    }

    private fun emptyQrsResult(): QrsDetectionResult = QrsDetectionResult(
        rPeakSampleIndices = emptyList(),
        rPeakTimestampsMs = emptyList(),
        rrIntervalsMs = emptyList(),
        instantaneousHrBpm = emptyList(),
        meanHrBpm = null,
        medianHrBpm = null,
        rmssdMs = null,
        sdnnMs = null,
    )

    internal fun exactMedian(values: DoubleArray): Double {
        if (values.isEmpty()) return Double.NaN
        val sorted = values.copyOf()
        sorted.sort()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2.0
    }
}

/**
 * Clinical-grade offline ECG exporters:
 * 1. **EDF (European Data Format)** — Kemp et al. (1992) binary spec: 256-byte main header +
 *    256-byte single-signal header + 16-bit signed LE integer data records.
 * 2. **WFDB** — PhysioNet Format-16 `.dat` (16-bit signed LE) + `.hea` ASCII header with
 *    standard 16-bit signed sample checksum.
 */
object EcgExporter {

    private val EDF_DATE_FMT = DateTimeFormatter.ofPattern("dd.MM.yy", Locale.US).withZone(ZoneOffset.UTC)
    private val EDF_TIME_FMT = DateTimeFormatter.ofPattern("HH.mm.ss", Locale.US).withZone(ZoneOffset.UTC)
    private val EDF_REC_DATE_FMT = DateTimeFormatter.ofPattern("dd-MMM-yyyy", Locale.US).withZone(ZoneOffset.UTC)
    private val WFDB_TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.US).withZone(ZoneOffset.UTC)
    private val WFDB_DATE_FMT = DateTimeFormatter.ofPattern("dd/MM/yyyy", Locale.US).withZone(ZoneOffset.UTC)

    data class EdfMetadata(
        val patientId: String = "X X X X",
        val recordingId: String? = null,
        val signalLabel: String = "ECG Lead I",
        val transducerType: String = "WHOOP MG Clasp Electrode",
        /** Default is uncalibrated `ADU` (raw counts); never silently fabricate `mV` (`MG-F08`). */
        val physicalDimension: String = "ADU",
        val physicalMin: Double = -32768.0,
        val physicalMax: Double = 32767.0,
        val digitalMin: Int = -32768,
        val digitalMax: Int = 32767,
        val prefiltering: String = "BP:0.5-40Hz",
        val recordDurationSec: Int = 1,
    )

    data class ParsedEdf(
        val version: String,
        val patientId: String,
        val recordingId: String,
        val startDate: String,
        val startTime: String,
        val headerBytes: Int,
        val numRecords: Int,
        val recordDurationSec: Double,
        val numSignals: Int,
        val signalLabel: String,
        val transducerType: String,
        val physicalDimension: String,
        val physicalMin: Double,
        val physicalMax: Double,
        val digitalMin: Int,
        val digitalMax: Int,
        val prefiltering: String,
        val samplesPerRecord: Int,
        val digitalSamples: ShortArray,
        val physicalSamples: DoubleArray,
    )

    data class WfdbExport(
        val recordName: String,
        val headerText: String,
        val datBytes: ByteArray,
        val checksum: Int,
        val initialValue: Int,
        val sampleCount: Int,
        val sampleRateHz: Double,
        val adcGain: Double,
        val units: String,
        val format: Int = 16,
    )

    /**
     * Exports a single-lead ECG series (in physical units, e.g. mV) to a valid EDF binary byte array.
     */
    fun exportEdf(
        physicalSamples: DoubleArray,
        sampleRateHz: Double,
        startEpochMs: Long,
        metadata: EdfMetadata = EdfMetadata(),
    ): ByteArray {
        require(sampleRateHz > 0.0 && sampleRateHz.isFinite()) { "sampleRateHz must be positive" }
        require(metadata.recordDurationSec >= 1) { "recordDurationSec must be >= 1" }
        require(metadata.physicalMax > metadata.physicalMin) { "physicalMax must exceed physicalMin" }
        require(metadata.digitalMax > metadata.digitalMin) { "digitalMax must exceed digitalMin" }

        // EDF has no word for "not measured". A sample that is not a number takes the lowest digital value, no measured
        // sample then uses that value, and the header says so.
        val missing = physicalSamples.any { !it.isFinite() }
        val lowestMeasured = if (missing) metadata.digitalMin + 1 else metadata.digitalMin

        val samplesPerRecord = max(1, (sampleRateHz * metadata.recordDurationSec).roundToInt())
        val numRecords = if (physicalSamples.isEmpty()) 0 else ceil(physicalSamples.size.toDouble() / samplesPerRecord).toInt()
        val headerBytes = 256 + 256 // 1 signal
        val dataBytes = numRecords * samplesPerRecord * 2
        val totalBytes = headerBytes + dataBytes

        val instant = Instant.ofEpochMilli(startEpochMs)
        val startDate = EDF_DATE_FMT.format(instant)
        val startTime = EDF_TIME_FMT.format(instant)
        val recId = metadata.recordingId ?: "Startdate ${EDF_REC_DATE_FMT.format(instant).uppercase(Locale.US)} X GooseMG X"

        val header = StringBuilder(headerBytes)
        // Main 256-byte EDF header
        header.append(padAscii("0", 8))                                           // 8: version
        header.append(padAscii(metadata.patientId, 80))                           // 80: local patient id
        header.append(padAscii(recId, 80))                                        // 80: local recording id
        header.append(padAscii(startDate, 8))                                     // 8: startdate dd.mm.yy
        header.append(padAscii(startTime, 8))                                     // 8: starttime hh.mm.ss
        header.append(padAscii(headerBytes.toString(), 8))                        // 8: bytes in header
        header.append(padAscii("", 44))                                           // 44: reserved
        header.append(padAscii(numRecords.toString(), 8))                         // 8: number of data records
        header.append(padAscii(metadata.recordDurationSec.toString(), 8))         // 8: duration of data record
        header.append(padAscii("1", 4))                                           // 4: number of signals (ns=1)

        // Single-signal 256-byte EDF header
        header.append(padAscii(metadata.signalLabel, 16))                         // 16: label
        header.append(padAscii(metadata.transducerType, 80))                      // 80: transducer type
        header.append(padAscii(metadata.physicalDimension, 8))                    // 8: physical dimension
        header.append(padAscii(formatEdfNumber(metadata.physicalMin), 8))         // 8: physical minimum
        header.append(padAscii(formatEdfNumber(metadata.physicalMax), 8))         // 8: physical maximum
        header.append(padAscii(metadata.digitalMin.toString(), 8))                // 8: digital minimum
        header.append(padAscii(metadata.digitalMax.toString(), 8))                // 8: digital maximum
        val filtering = if (missing) "missing=${metadata.digitalMin} ${metadata.prefiltering}" else metadata.prefiltering
        header.append(padAscii(filtering, 80))                                    // 80: prefiltering
        header.append(padAscii(samplesPerRecord.toString(), 8))                   // 8: nr of samples per record
        header.append(padAscii("", 32))                                           // 32: reserved

        check(header.length == headerBytes) { "EDF header length mismatch: ${header.length} != $headerBytes" }

        val out = ByteArray(totalBytes)
        val headerAscii = header.toString().toByteArray(Charsets.US_ASCII)
        System.arraycopy(headerAscii, 0, out, 0, headerBytes)

        val buf = ByteBuffer.wrap(out, headerBytes, dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        val physSpan = metadata.physicalMax - metadata.physicalMin
        val digSpan = (metadata.digitalMax - metadata.digitalMin).toDouble()
        val totalSlots = numRecords * samplesPerRecord

        for (i in 0 until totalSlots) {
            val phys = if (i < physicalSamples.size) physicalSamples[i] else 0.0
            val dig = if (!phys.isFinite()) metadata.digitalMin else {
                val scaled = ((phys - metadata.physicalMin) / physSpan) * digSpan + metadata.digitalMin
                scaled.roundToInt().coerceIn(lowestMeasured, metadata.digitalMax)
            }
            buf.putShort(dig.toShort())
        }

        return out
    }

    /**
     * Parses a single-signal EDF binary byte array back into header fields and samples
     * for round-trip verification.
     */
    fun parseEdf(bytes: ByteArray): ParsedEdf {
        require(bytes.size >= 512) { "EDF payload too short (${bytes.size} bytes)" }
        fun ascii(offset: Int, len: Int): String =
            String(bytes, offset, len, Charsets.US_ASCII).trim()

        val version = ascii(0, 8)
        val patientId = ascii(8, 80)
        val recordingId = ascii(88, 80)
        val startDate = ascii(168, 8)
        val startTime = ascii(176, 8)
        val headerBytes = ascii(184, 8).toInt()
        val numRecords = ascii(236, 8).toInt()
        val recordDurationSec = ascii(244, 8).toDouble()
        val numSignals = ascii(252, 4).toInt()

        require(numSignals == 1) { "Expected single-signal EDF (ns=1), got $numSignals" }
        require(headerBytes == 512) { "Expected 512-byte header for ns=1, got $headerBytes" }

        val signalLabel = ascii(256, 16)
        val transducerType = ascii(272, 80)
        val physicalDimension = ascii(352, 8)
        val physicalMin = ascii(360, 8).toDouble()
        val physicalMax = ascii(368, 8).toDouble()
        val digitalMin = ascii(376, 8).toInt()
        val digitalMax = ascii(384, 8).toInt()
        val prefiltering = ascii(392, 80)
        val samplesPerRecord = ascii(472, 8).toInt()

        val expectedDataBytes = numRecords * samplesPerRecord * 2
        require(bytes.size == headerBytes + expectedDataBytes) {
            "EDF byte size mismatch: got ${bytes.size}, expected ${headerBytes + expectedDataBytes}"
        }

        val totalSamples = numRecords * samplesPerRecord
        val digital = ShortArray(totalSamples)
        val physical = DoubleArray(totalSamples)
        val buf = ByteBuffer.wrap(bytes, headerBytes, expectedDataBytes).order(ByteOrder.LITTLE_ENDIAN)

        val physSpan = physicalMax - physicalMin
        val digSpan = (digitalMax - digitalMin).toDouble()
        for (i in 0 until totalSamples) {
            val d = buf.short
            digital[i] = d
            physical[i] = ((d.toDouble() - digitalMin) / digSpan) * physSpan + physicalMin
        }

        return ParsedEdf(
            version = version,
            patientId = patientId,
            recordingId = recordingId,
            startDate = startDate,
            startTime = startTime,
            headerBytes = headerBytes,
            numRecords = numRecords,
            recordDurationSec = recordDurationSec,
            numSignals = numSignals,
            signalLabel = signalLabel,
            transducerType = transducerType,
            physicalDimension = physicalDimension,
            physicalMin = physicalMin,
            physicalMax = physicalMax,
            digitalMin = digitalMin,
            digitalMax = digitalMax,
            prefiltering = prefiltering,
            samplesPerRecord = samplesPerRecord,
            digitalSamples = digital,
            physicalSamples = physical,
        )
    }

    /**
     * Exports raw ADC counts to EDF, emitting `"ADU"` whenever [countsPerMv] is `null` (never
     * fabricating `mV` calibration) and converting to `"mV"` only when an explicit positive
     * [countsPerMv] calibration factor is supplied (`MG-F08`).
     */
    fun exportEdfFromRawCounts(
        rawCounts: DoubleArray,
        sampleRateHz: Double,
        startEpochMs: Long,
        countsPerMv: Double? = null,
        rateProvenance: MgEcgPipeline.RateProvenance = MgEcgPipeline.RateProvenance.UNVERIFIED_NOMINAL,
        metadata: EdfMetadata = EdfMetadata(),
    ): ByteArray {
        val calibrated = countsPerMv != null && countsPerMv > 0.0 && countsPerMv.isFinite()
        val samples = if (calibrated) {
            DoubleArray(rawCounts.size) { rawCounts[it] / countsPerMv!! }
        } else {
            rawCounts
        }
        val effectiveMeta = if (calibrated) {
            metadata.copy(
                physicalDimension = "mV",
                physicalMin = if (metadata.physicalDimension == "ADU") -5.0 else metadata.physicalMin,
                physicalMax = if (metadata.physicalDimension == "ADU") 5.0 else metadata.physicalMax,
                prefiltering = "${metadata.prefiltering} rate=${rateProvenance.name}".take(80),
            )
        } else {
            val maxAbs = rawCounts.fold(1.0) { acc, v -> if (v.isFinite()) max(acc, abs(v)) else acc }
            val bound = max(32767.0, ceil(maxAbs))
            metadata.copy(
                physicalDimension = "ADU",
                physicalMin = -bound,
                physicalMax = bound,
                prefiltering = "${metadata.prefiltering} uncalibrated_ADU rate=${rateProvenance.name}".take(80),
            )
        }
        return exportEdf(samples, sampleRateHz, startEpochMs, effectiveMeta)
    }

    /**
     * Exports a single-lead ECG series to a PhysioNet WFDB `.hea` ASCII header + `.dat` pair
     * (Format-16 16-bit signed LE when all quantized samples fit in signed 16-bit, or Format-24
     * 24-bit signed LE when any sample exceeds signed 16-bit range such as 18-bit `R16` counts up
     * to `±131071`) with standard WFDB 16-bit signed sample checksum.
     *
     * Never silently clamps out-of-range 18-bit `R16` samples to `±32767`: default auto-selection
     * upgrades to Format-24 losslessly, and explicitly requesting `format = 16` for out-of-range
     * samples throws [IllegalArgumentException].
     *
     * Defaults to uncalibrated `"ADU"` (`adcGain = 1.0`) so uncalibrated signals never fabricate
     * `"mV"` calibration (`MG-F08`). Pass explicit [countsPerMv] or calibrated `units = "mV"` only
     * when calibration is verified.
     */
    fun exportWfdb(
        recordName: String,
        physicalSamples: DoubleArray,
        sampleRateHz: Double,
        startEpochMs: Long,
        adcGain: Double = 1.0,
        units: String = "ADU",
        signalDescription: String = "ECG",
        countsPerMv: Double? = null,
        rateProvenance: MgEcgPipeline.RateProvenance? = null,
        format: Int? = null,
    ): WfdbExport {
        val cleanName = recordName.trim().filter { it.isLetterOrDigit() || it == '_' || it == '-' }
        require(cleanName.isNotEmpty()) { "recordName must contain alphanumeric characters" }
        require(sampleRateHz > 0.0 && sampleRateHz.isFinite()) { "sampleRateHz must be positive" }
        require(adcGain > 0.0 && adcGain.isFinite()) { "adcGain must be positive" }

        val effectiveUnits = if (countsPerMv == null && units == "ADU") "ADU" else units
        val effectiveGain = if (countsPerMv != null && countsPerMv > 0.0 && effectiveUnits == "mV") {
            countsPerMv
        } else {
            adcGain
        }

        val n = physicalSamples.size
        val quantized = IntArray(n)
        var exceeds16Bit = false
        for (i in 0 until n) {
            val scaled = physicalSamples[i] * effectiveGain
            require(scaled.isFinite()) { "Non-finite sample at index $i" }
            val q = scaled.roundToInt()
            require(q in WFDB_24_MIN..WFDB_24_MAX) {
                "Quantized sample $q at index $i exceeds signed 24-bit WFDB range [$WFDB_24_MIN, $WFDB_24_MAX]"
            }
            if (q < Short.MIN_VALUE || q > Short.MAX_VALUE) {
                exceeds16Bit = true
            }
            quantized[i] = q
        }

        val chosenFormat = format ?: if (exceeds16Bit) 24 else 16
        require(chosenFormat == 16 || chosenFormat == 24) {
            "Unsupported WFDB format $chosenFormat (supported: 16, 24)"
        }
        require(!(chosenFormat == 16 && exceeds16Bit)) {
            "WFDB Format-16 cannot losslessly encode samples outside [-32768, 32767] without clamping; " +
                "use Format-24 (or default format=null)"
        }

        val bytesPerSample = if (chosenFormat == 24) 3 else 2
        val dat = ByteArray(n * bytesPerSample)

        // Standard WFDB 16-bit signed checksum (mod 2^16, interpreted as signed 16-bit Short).
        var checksumAcc = 0
        var initialValue = 0

        if (chosenFormat == 16) {
            val buf = ByteBuffer.wrap(dat).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until n) {
                val v = quantized[i]
                if (i == 0) initialValue = v
                checksumAcc = (checksumAcc + v) and 0xFFFF
                buf.putShort(v.toShort())
            }
        } else {
            var off = 0
            for (i in 0 until n) {
                val v = quantized[i]
                if (i == 0) initialValue = v
                checksumAcc = (checksumAcc + v) and 0xFFFF
                dat[off++] = (v and 0xFF).toByte()
                dat[off++] = ((v shr 8) and 0xFF).toByte()
                dat[off++] = ((v shr 16) and 0xFF).toByte()
            }
        }
        val wfdbChecksum = checksumAcc.toShort().toInt()

        val instant = Instant.ofEpochMilli(startEpochMs)
        val timeStr = WFDB_TIME_FMT.format(instant)
        val dateStr = WFDB_DATE_FMT.format(instant)
        val freqStr = if (abs(sampleRateHz - sampleRateHz.roundToInt()) < 1e-6) {
            sampleRateHz.roundToInt().toString()
        } else {
            String.format(Locale.US, "%.3f", sampleRateHz)
        }
        val gainStr = if (abs(effectiveGain - effectiveGain.roundToInt()) < 1e-6) {
            effectiveGain.roundToInt().toString()
        } else {
            String.format(Locale.US, "%.3f", effectiveGain)
        }

        val hea = buildString {
            append("$cleanName 1 $freqStr $n $timeStr $dateStr\n")
            append("$cleanName.dat $chosenFormat $gainStr/$effectiveUnits $chosenFormat 0 $initialValue $wfdbChecksum 0 $signalDescription\n")
            if (rateProvenance != null) {
                append("# rate_provenance=${rateProvenance.name}\n")
            }
            if (effectiveUnits == "ADU" || effectiveUnits == "raw_counts") {
                append("# amplitude_calibration=uncalibrated_$effectiveUnits\n")
            }
            append("# ${MgEcgPipeline.NON_DIAGNOSTIC_DISCLAIMER}\n")
        }

        return WfdbExport(
            recordName = cleanName,
            headerText = hea,
            datBytes = dat,
            checksum = wfdbChecksum,
            initialValue = initialValue,
            sampleCount = n,
            sampleRateHz = sampleRateHz,
            adcGain = effectiveGain,
            units = effectiveUnits,
            format = chosenFormat,
        )
    }

    /**
     * Decodes all raw signed integer samples directly from a Format-16 or Format-24 WFDB `.dat`
     * byte array for lossless round-trip verification.
     */
    fun decodeWfdbSamples(export: WfdbExport): IntArray {
        val bytesPerSample = when (export.format) {
            16 -> 2
            24 -> 3
            else -> throw IllegalArgumentException("Unsupported WFDB format: ${export.format}")
        }
        require(export.datBytes.size == export.sampleCount * bytesPerSample) {
            "WFDB .dat byte size mismatch: got ${export.datBytes.size}, expected ${export.sampleCount * bytesPerSample}"
        }
        val out = IntArray(export.sampleCount)
        if (export.format == 16) {
            val buf = ByteBuffer.wrap(export.datBytes).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until export.sampleCount) {
                out[i] = buf.short.toInt()
            }
        } else {
            var off = 0
            for (i in 0 until export.sampleCount) {
                val b0 = export.datBytes[off++].toInt() and 0xFF
                val b1 = export.datBytes[off++].toInt() and 0xFF
                val b2 = export.datBytes[off++].toInt() and 0xFF
                val raw24 = b0 or (b1 shl 8) or (b2 shl 16)
                out[i] = (raw24 shl 8) shr 8
            }
        }
        return out
    }

    /**
     * Recomputes the WFDB Format-16 or Format-24 checksum directly from raw `.dat` bytes and
     * verifies exact agreement with the `.hea` header line.
     */
    fun verifyWfdbChecksum(export: WfdbExport): Boolean {
        val bytesPerSample = when (export.format) {
            16 -> 2
            24 -> 3
            else -> return false
        }
        if (export.datBytes.size != export.sampleCount * bytesPerSample) return false
        val samples = decodeWfdbSamples(export)
        var acc = 0
        var firstVal = 0
        for (i in samples.indices) {
            val s = samples[i]
            if (i == 0) firstVal = s
            acc = (acc + s) and 0xFFFF
        }
        val recomputed = acc.toShort().toInt()
        if (recomputed != export.checksum) return false
        if (export.sampleCount > 0 && firstVal != export.initialValue) return false

        val lines = export.headerText.lines().filter { it.isNotBlank() && !it.startsWith("#") }
        if (lines.size < 2) return false
        val signalFields = lines[1].trim().split(Regex("\\s+"))
        if (signalFields.size < 8) return false
        val heaFormat = signalFields[1].toIntOrNull() ?: return false
        val heaInit = signalFields[5].toIntOrNull() ?: return false
        val heaChecksum = signalFields[6].toIntOrNull() ?: return false
        return heaFormat == export.format && heaInit == export.initialValue && heaChecksum == recomputed
    }

    private const val WFDB_24_MIN = -(1 shl 23)
    private const val WFDB_24_MAX = (1 shl 23) - 1

    private fun padAscii(value: String, width: Int): String {
        val clean = value.map { ch -> if (ch.code in 32..126) ch else ' ' }.joinToString("")
        return if (clean.length >= width) clean.substring(0, width)
        else clean + " ".repeat(width - clean.length)
    }

    private fun formatEdfNumber(v: Double): String {
        val rounded = v.roundToInt()
        return if (abs(v - rounded) < 1e-6) rounded.toString()
        else String.format(Locale.US, "%.3f", v).trimEnd('0').trimEnd('.')
    }
}
