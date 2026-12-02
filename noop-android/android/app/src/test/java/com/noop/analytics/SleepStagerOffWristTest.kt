package com.noop.analytics

import com.noop.data.GravitySample
import com.noop.data.RrInterval
import com.noop.data.SleepStateRow
import com.noop.data.V18AuxRow
import com.noop.data.HrSample
import com.noop.protocol.DeviceFamily
import com.noop.protocol.Framing
import com.noop.protocol.extractHistoricalStreams
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests SleepStager's off-wrist backstop (#500), FRACTIONAL rule (#504; design credited to j0b-dev).
 * A wrist-OFF stretch reads as perfectly still gravity with no contrary motion, so the gravity spine
 * classifies it as sleep — and because the off-wrist epochs carry zero/missing HR the daytime guard
 * treats them as "missing data" and lets them through. The backstop measures off-wrist COVERAGE — the
 * union of a run's long HR-coverage gaps (≥ offWristHRGapMin = 20 min) and any WRIST_OFF→WRIST_ON
 * intervals — and drops the run only when that reaches maxOffWristSleepFraction (0.5) of its duration,
 * so a real night that over-extends into a SHORT off-wrist tail survives. Faithful Kotlin mirror of the
 * off-wrist cases in SleepStagerTests.swift.
 */
class SleepStagerOffWristTest {

    @Test
    fun unmatchedOffIgnoresRejectedRecoveryHr() {
        val hr = (100L..400L).map { HrSample(dev, it, 55) }
        val evidence = SleepEvidence(hr.map { V18AuxRow(it.ts, opticalBaselineA = 0, opticalBaselineB = 0) })
        val off = com.noop.data.EventRow(dev, 90L, "WRIST_OFF(10)", "{}")
        assertEquals(listOf(90L to 500L), evidence.offWristIntervals(listOf(off), 500L, hr))
    }

    @Test
    fun historicalFrameRejectsBothRrWordsAndRetainsItsNeighbor() {
        val epoch = 1_760_000_000
        fun frame(t: Int, count: Int, words: List<Int>, flags: Int = 128, contact: Int = 128): ByteArray {
            // Frame offset 11 is the start of the payload following type, version and command.
            val payload = ByteBuffer.allocate(109).order(ByteOrder.LITTLE_ENDIAN)
            payload.putInt(15 - 11, epoch + t)
            payload.put(22 - 11, 55).put(23 - 11, count.toByte())
            words.forEachIndexed { i, word -> payload.putShort(24 - 11 + 2 * i, word.toShort()) }
            payload.put(36 - 11, flags.toByte()).putFloat(53 - 11, 1f)
            payload.put(106 - 11, contact.toByte()).put(107 - 11, contact.toByte())
            return Framing.puffinCommandFrame(cmd = 0, seq = 18, payload = payload.array(), type = 47)
        }
        val neighbor = frame(129, 1, listOf(840))
        for ((count, flags, contact) in listOf(Triple(5, 128, 128), Triple(2, 0, 128), Triple(2, 128, 0))) {
            val frames = listOf(neighbor, frame(130, count, listOf(900, 1000), flags, contact))
            val batch = extractHistoricalStreams(frames, epoch, epoch, DeviceFamily.WHOOP5)
            val evidence = SleepEvidence(batch.v18Aux)
            val beats = batch.rr.map { RrInterval(dev, it.ts, it.rrMs) }
            val hr = batch.hr.map { HrSample(dev, it.ts, it.bpm) }
            val motion = batch.gravity.map { GravitySample(dev, it.ts, it.x, it.y, it.z) }
            assertEquals(listOf(129L, 130L, 130L), beats.map { it.ts - epoch })
            assertEquals(listOf(840), evidence.admitRR(beats).map { it.rrMs })
            val session = DetectedSleep(epoch.toLong(), epoch + 300L, 1.0, emptyList(), null, null)
            val gated = NightlyVitals.evaluate(listOf(session), rr = beats, hr = hr, rule = NightlyVitals.Rule.LT_V1_STRICT, evidence = evidence)
            assertEquals(2, gated.audit.nHardwareGated)
            if (count == 5) assertEquals(listOf(129L, 130L), evidence.admitHR(hr).map { it.ts - epoch })
            assertTrue(evidence.mask(epoch + 120L, epoch + 150L, emptyList(), motion, emptyList(), emptyList()).none { it })
        }
    }

    @Test
    fun mgContactAdmissionAndWholeCellBoundaries() {
        val bad = (0L until 300L step 25L).toSet()
        val aux = (0L until 300L).map { t ->
            V18AuxRow(t, rrCount = if (t == 1L) 5 else null, hrQualityFlags = if (t in bad) 0 else null,
                opticalBaselineA = if (t == 2L || t == 3L) 0 else 128, opticalBaselineB = if (t == 3L) 0 else 80,
                opticalAmpA = 128, opticalAmpB = 128)
        }
        val evidence = SleepEvidence(aux)
        assertEquals(bad + 3L, evidence.rejectedHR)
        assertEquals(bad + listOf(1L, 3L), evidence.rejectedRR)
        val hr = evidence.admitHR(hrStream(0, 300, 55))
        val rr = evidence.admitRR((0L until 300L).map { RrInterval(dev, it, 1000) })
        assertEquals((0L until 300L).toSet() - bad - 3L, hr.map { it.ts }.toSet())
        assertEquals((0L until 300L).toSet() - bad - 3L - 1L, rr.map { it.ts }.toSet())
        val gravity = stillGravity(0, 300)
        assertTrue(evidence.mask(0, 300, hr, gravity, rr, emptyList()).none { it })
        assertEquals(listOf(1), evidence.mask(0, 300, hr, gravity, emptyList(), listOf(30L to 60L))
            .maskedIndices())
        val valid = SleepEvidence((0L..30L).map { V18AuxRow(it, hrQualityFlags = 128) })
        for (delta in -1..1) {
            val beats = (0..30).map { RrInterval(dev, it.toLong(), 1100 + if (it == 0 || it == 30) delta else 0) }
            assertEquals(listOf(delta > 0, delta > 0), valid.mask(0, 31, hr, gravity, beats, emptyList()).toList())
            assertEquals(listOf(false, false), SleepEvidence().mask(0, 31, hr, gravity, beats, emptyList()).toList())
        }
        val witnesses = listOf(HrSample(dev, 0, 60), HrSample(dev, 630, 60))
        assertEquals((1..20).toList(), evidence.mask(0, 660, witnesses, emptyList(), emptyList(), emptyList())
            .maskedIndices())
    }

    private fun BooleanArray.maskedIndices() = indices.filter { this[it] }

    @Test
    fun mg434CellNightAcrossRawCodesAndExpiredAux() {
        val start = startAtHour(1)
        val duration = 434 * 30
        val hr = hrStream(start, duration, 55)
        val gravity = stillGravity(start, duration)
        val aux = hr.map { V18AuxRow(it.ts, hrQualityFlags = 128, opticalBaselineA = 128, opticalBaselineB = 80) }
        var control: List<DetectedSleep>? = null
        for (pattern in listOf("clean", "mg-50.38.1.0", "zero", "other", "nil", "expired", "desk")) {
            val rows = hr.mapIndexed { i, h ->
                val state = if (i < 30) 1 else if (i >= duration - 30) 3 else 2
                val code = when (pattern) {
                    "mg-50.38.1.0" -> if (i in 300 until 330 || i % 17 == 0) 1 else 0
                    "zero" -> 0
                    "other" -> 12 or (i % 4)
                    "nil" -> null
                    else -> 1
                }
                SleepStateRow(h.ts, state, code?.let { (state shl 4) or it })
            }
            val samples = when (pattern) {
                "expired" -> emptyList()
                "desk" -> aux.map { it.copy(opticalBaselineA = 0, opticalBaselineB = 0) }
                else -> aux
            }
            val inputs = IntelligenceEngine.DayBandAndR18Quality(rows, samples, emptyList())
            val day = AnalyticsEngine.analyzeDay(day = AnalyticsEngine.dayString(start), hr = hr, gravity = gravity,
                bandSleepState = inputs.bandSleepState, profile = UserProfile(), evidence = inputs.evidence)
            if (pattern == "desk") assertTrue(day.sleepSessions.isEmpty())
            else {
                assertTrue((day.daily.totalSleepMin ?: 0.0) > 180.0)
                if (control == null) control = day.sleepSessions else assertEquals(control, day.sleepSessions)
            }
        }
    }

    private val dev = "test"

    /** 2025-06-10 00:00:00 UTC — an arbitrary fixed midnight (ref % 86400 == 0). */
    private val refMidnight = 1_749_513_600L

    private fun startAtHour(hourUTC: Int): Long = refMidnight + hourUTC * 3_600L

    private fun stillGravity(start: Long, durationS: Int): List<GravitySample> =
        (0 until durationS).map { GravitySample(deviceId = dev, ts = start + it, x = 0.0, y = 0.0, z = 1.0) }

    private fun activeGravity(start: Long, durationS: Int): List<GravitySample> =
        (0 until durationS).map { i ->
            val phase = (i % 2) * 0.5
            GravitySample(deviceId = dev, ts = start + i, x = phase, y = 0.0, z = 1.0)
        }

    private fun hrStream(start: Long, durationS: Int, bpm: Int): List<HrSample> =
        (0 until durationS).map { HrSample(deviceId = dev, ts = start + it, bpm = bpm) }

    @Test
    fun offWristDaytimeGapNotSleep() {
        // A long, still daytime stretch where HR has a >20-min contiguous gap (strap off the wrist)
        // must NOT be classified as sleep. The dip-confirming HR before the gap would even satisfy
        // the daytime guard, so ONLY the HR-gap backstop rejects it.
        val dayStart = startAtHour(10)          // 10:00 active context, HR 72 (lifts the baseline)
        val dayDur = 2 * 60 * 60
        val dayGrav = activeGravity(dayStart, dayDur)
        val dayHR = hrStream(dayStart, dayDur, 72)

        // 12:00 the strap goes still on a desk for 2 h (≥90-min daytime minimum, center in [11,20)).
        val offStart = dayStart + dayDur
        val offDur = 2 * 60 * 60
        val offGrav = stillGravity(offStart, offDur)
        // HR covers only the FIRST 20 min at a low 50 bpm (a real dip), then NOTHING — a >20-min gap.
        val offHR = hrStream(offStart, 20 * 60, 50)

        val sessions = SleepStager.detectSleep(hr = dayHR + offHR, gravity = dayGrav + offGrav)
        assertTrue(
            "a still daytime stretch with a >20-min HR-coverage gap is off-wrist, not sleep",
            sessions.isEmpty(),
        )
    }

    @Test
    fun wornNightWithDenseHRStillRegisters() {
        // The backstop must NOT suppress a genuine worn night: dense 1 Hz HR has no gap.
        val start = startAtHour(2)
        val dur = 90 * 60
        val grav = stillGravity(start, dur)
        val hr = hrStream(start, dur, 50)
        val sessions = SleepStager.detectSleep(hr = hr, gravity = grav)
        assertEquals("a worn night with dense, gap-free HR must still register", 1, sessions.size)
    }

    @Test
    fun realNightWithShortOffWristTailIsKept_hrGapPath() {
        // THE critical case j0b-dev's #504 designed (HR-gap path): a real overnight night whose detected
        // still period over-extends into a SHORT off-wrist morning tail — the user takes the strap off
        // shortly after waking, so the tail flatlines to no HR — is KEPT. The old binary guard dropped the
        // WHOLE night on that one trailing gap; the fractional rule keeps it (the tail is < 50% of the
        // period). Here: ~3.5 h worn (dense HR) + 30 min off-wrist tail (no HR) ⇒ ~12.5% off-wrist.
        val start = startAtHour(1)
        val wornDur = 210 * 60                  // 3.5 h worn, dense 1 Hz HR
        val tailDur = 30 * 60                   // 30 min off-wrist tail: still gravity, NO HR
        val grav = stillGravity(start, wornDur + tailDur)   // one continuous still run
        val hr = hrStream(start, wornDur, 50)               // HR stops at the wake
        val sessions = SleepStager.detectSleep(hr = hr, gravity = grav)
        assertEquals(
            "a real night with a short (<50%) off-wrist morning tail must be KEPT, not dropped",
            1, sessions.size,
        )
    }

    @Test
    fun realNightWithShortOffWristTailIsKept_intervalPath() {
        // FRACTIONAL rule (#504), explicit-interval variant: a real night whose detected period
        // over-extends into a short off-wrist tail covered by an explicit WRIST_OFF→WRIST_ON interval
        // (HR is dense the whole window, e.g. a 5/MG still streaming PPG-HR) is KEPT — < 50% coverage.
        val start = startAtHour(1)
        val dur = 240 * 60                      // 4 h, dense HR throughout
        val grav = stillGravity(start, dur)
        val hr = hrStream(start, dur, 50)
        // Strap removed for the last 30 min (12.5% of the run) → tiny overlap, keep the night.
        val sessions = SleepStager.detectSleep(
            hr = hr, gravity = grav,
            wristOff = listOf((start + dur - 30 * 60) to (start + dur)),
        )
        assertEquals("a real night with a short (<50%) explicit off-wrist tail must be KEPT", 1, sessions.size)
    }

    @Test
    fun wristOffIntervalCoveringMostOfRunDropsIt() {
        // The explicit-interval path (#500), FRACTIONAL rule (#504): a WRIST_OFF→WRIST_ON interval that
        // covers most of an otherwise-valid overnight window drops it — coverage ≥ maxOffWristSleepFraction.
        val start = startAtHour(2)
        val dur = 90 * 60
        val grav = stillGravity(start, dur)
        val hr = hrStream(start, dur, 50)
        assertEquals(1, SleepStager.detectSleep(hr = hr, gravity = grav).size)
        val dropped = SleepStager.detectSleep(
            hr = hr, gravity = grav,
            wristOff = listOf((start + 5 * 60) to (start + dur)),
        )
        assertTrue("a WRIST_OFF interval covering ≥50% of the run must drop it", dropped.isEmpty())
    }

    @Test
    fun briefWristOffBlipKeepsWornNight() {
        // FRACTIONAL rule (#504): a single BRIEF WRIST_OFF blip (well under 50% of the run) must NOT drop
        // a real, dense, worn night — the flaw the binary "any WRIST_OFF drops it" guard had. Here a
        // 5-min off-wrist interval over a 90-min night is ~5.5% coverage, so the night is kept.
        val start = startAtHour(2)
        val dur = 90 * 60
        val grav = stillGravity(start, dur)
        val hr = hrStream(start, dur, 50)
        val kept = SleepStager.detectSleep(
            hr = hr, gravity = grav,
            wristOff = listOf((start + 30 * 60) to (start + 35 * 60)),
        )
        assertEquals("a brief (<50%) WRIST_OFF blip must NOT drop a real worn night", 1, kept.size)
    }

    @Test
    fun offWristFractionAndGapSpans() {
        // The fractional helpers are precise about the threshold, edges, and the union.
        val p = SleepStager.Period(stage = "sleep", start = 0L, end = 3_600L)
        // Dense coverage → no gap span, zero fraction.
        val dense = (0..3_600).map { HrSample(deviceId = dev, ts = it.toLong(), bpm = 50) }
        assertTrue(SleepStager.offWristHRGapSpans(p, dense).isEmpty())
        assertEquals(0.0, SleepStager.offWristFraction(p, dense, emptyList()), 1e-9)
        // A single 21-min interior gap (≥ 20 min) → one span, fraction = 1260/3600.
        val gappy = (0..600).map { HrSample(deviceId = dev, ts = it.toLong(), bpm = 50) } +
            (1_860..3_600).map { HrSample(deviceId = dev, ts = it.toLong(), bpm = 50) } // gap 600→1860 = 1260 s
        val spans = SleepStager.offWristHRGapSpans(p, gappy)
        assertEquals(1, spans.size)
        assertEquals(600L, spans[0].first); assertEquals(1_860L, spans[0].second)
        assertEquals(1_260.0 / 3_600.0, SleepStager.offWristFraction(p, gappy, emptyList()), 1e-9)
        // Union must not double-count: a wrist-off interval overlapping the gap doesn't inflate coverage.
        assertEquals(
            1_260.0 / 3_600.0,
            SleepStager.offWristFraction(p, gappy, listOf(800L to 1_500L)), 1e-9,
        )
        // A disjoint wrist-off interval adds to coverage (union of 1260 s gap + 600 s event = 1860 s).
        assertEquals(
            1_860.0 / 3_600.0,
            SleepStager.offWristFraction(p, gappy, listOf(2_400L to 3_000L)), 1e-9,
        )
        // No HR stream at all → no gap spans, zero fraction (can't assert off-wrist without HR).
        assertTrue(SleepStager.offWristHRGapSpans(p, emptyList()).isEmpty())
        assertEquals(0.0, SleepStager.offWristFraction(p, emptyList(), emptyList()), 1e-9)
    }

    /**
     * #507 — the off-wrist HR-gap proxy must NOT drop a real night that simply has SPARSE heart rate
     * (a WHOOP 4.0's synced night is motion-reconstructed with thin, derived HR, so it's naturally full
     * of >20-min gaps). The density gate disables the proxy below one sample per [hrDenseSpacingS], so the
     * fraction is 0 and the night is kept — while explicit WRIST_OFF events remain authoritative. Twin of
     * Swift testSparseHRNightDisablesOffWristProxy_507.
     */
    @Test
    fun sparseHRNightDisablesOffWristProxy507() {
        val p = SleepStager.Period(stage = "sleep", start = 0L, end = 5_400L) // 90-min night
        // HR every 25 min → 4 samples, gaps of 1500 s (≥ 20 min): under the OLD logic almost entirely
        // "off-wrist". Density = 4 samples over a 4500 s span < 4500/600 = 7 ⇒ proxy disabled.
        val sparse = listOf(0L, 1_500L, 3_000L, 4_500L).map { HrSample(deviceId = dev, ts = it, bpm = 52) }
        assertTrue(
            "sparse HR (motion-reconstructed 4.0 night) must NOT register off-wrist gap spans",
            SleepStager.offWristHRGapSpans(p, sparse).isEmpty(),
        )
        assertEquals(
            "a sparse-HR real night must read 0% off-wrist, so it is never dropped (#507)",
            0.0, SleepStager.offWristFraction(p, sparse, emptyList()), 1e-9,
        )
        // An explicit WRIST_OFF interval still drops a genuinely off-wrist sparse night (events are
        // independent of the density gate): [0, 3000) over 5400 s = ~55% ≥ maxOffWristSleepFraction.
        assertTrue(
            "WRIST_OFF events remain authoritative regardless of HR density",
            SleepStager.offWristFraction(p, sparse, listOf(0L to 3_000L)) >= 0.5,
        )
    }

    /**
     * Off-wrist time inside a kept run is cut out of it. Worn and still 20:00-22:00, the strap on the desk
     * 22:00-23:00 (still gravity, no HR), worn again, then a real night: the evening session must stop where
     * the HR stopped, not run on into the off-wrist hour. Twin of Swift testOffWristHourIsNotInsideTheSession.
     */
    @Test
    fun offWristHourIsNotInsideTheSession() {
        fun at(h: Double) = refMidnight + (h * 3600).toLong()
        fun still(a: Double, b: Double) = stillGravity(at(a), (at(b) - at(a)).toInt())
        fun moving(a: Double, b: Double) = activeGravity(at(a), (at(b) - at(a)).toInt())
        fun hr(a: Double, b: Double, bpm: Int) = hrStream(at(a), (at(b) - at(a)).toInt(), bpm)
        val g = moving(12.0, 20.0) + still(20.0, 23.0) + moving(23.0, 24.5) + still(24.5, 31.0)
        val h = hr(12.0, 20.0, 72) + hr(20.0, 22.0, 60) + hr(23.0, 24.5, 70) + hr(24.5, 31.0, 52)
        val sessions = SleepStager.detectSleep(hr = h, gravity = g)
        for (s in sessions.filter { it.start < at(24.0) }) {
            assertTrue("an evening session must stop where the HR stopped, not run into the off-wrist hour",
                s.end <= at(22.0) + 120)
        }
        assertTrue("the real night after it is still found", sessions.any { it.start >= at(24.0) })
    }

    /** A brief WRIST_OFF blip in the middle of a worn night is not cut: the night stays one session. */
    @Test
    fun briefMidNightWristOffBlipDoesNotSplitTheNight() {
        val start = startAtHour(2)
        val dur = 90 * 60
        val sessions = SleepStager.detectSleep(
            hr = hrStream(start, dur, 50), gravity = stillGravity(start, dur),
            wristOff = listOf((start + 30 * 60) to (start + 35 * 60)),
        )
        assertEquals(1, sessions.size)
    }
}
