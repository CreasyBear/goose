package com.noop.ble.ledger

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Deterministic unit tests for [RrUnitVerifier] and tumbling-300s [RrUnitWindowCollector]
 * distinguishing `1.000` (`MS_1000`), `0.976` (`INCONCLUSIVE`), and `1.024` (`TICKS_1024`),
 * missing-beat rejection, boundary invalidation, and report-only guarantees (#96, T05-T08).
 */
class RrUnitVerifierTest {
    @Test fun sixSecondsCannotSettleTheFiveMinuteLedgerWindow() {
        val link = LinkSessionAccumulator("test-link", 1000L, "test-device", "whoop5")
        val packets = generatePacedStream(startMs = 1000L, durationSec = 300, unitScale = 1.0)
        for (p in packets.take(7)) link.recordLiveRrPacket(p.rxAtMs, p.hrBpm, p.rrRawValues)
        assertNull(link.snapshot().rrUnitVerdict)
        for (p in packets.drop(7)) link.recordLiveRrPacket(p.rxAtMs, p.hrBpm, p.rrRawValues)
        assertEquals(300_000L, link.snapshot().rrWindowMs)
        assertNotNull(link.snapshot().rrUnitVerdict)
    }


    /**
     * Generate a gap-free paced synthetic 0x2A37 stream where physiological beats tile the elapsed
     * window 1:1 (scaled by [unitScale] with rounding carry).
     */
    private fun generatePacedStream(
        startMs: Long = 1_800_000_000_000L,
        durationSec: Int = 30,
        bpm: Int = 60,
        unitScale: Double,
    ): List<RrPacketSample> {
        val beatMs = 60_000.0 / bpm
        val packets = ArrayList<RrPacketSample>(durationSec + 1)
        var carry = 0.0
        fun nextWord(): Int {
            val exact = beatMs * unitScale + carry
            val w = exact.roundToInt()
            carry = exact - w
            return w
        }
        // Packet 0 anchors t_0
        packets.add(RrPacketSample(rxAtMs = startMs, hrBpm = bpm, rrRawValues = listOf(nextWord())))
        var nextBeatAtMs = startMs + beatMs
        for (sec in 1..durationSec) {
            val rxMs = startMs + sec * 1_000L
            val rrInPacket = ArrayList<Int>()
            while (nextBeatAtMs <= rxMs + 0.001) {
                rrInPacket.add(nextWord())
                nextBeatAtMs += beatMs
            }
            packets.add(RrPacketSample(rxAtMs = rxMs, hrBpm = bpm, rrRawValues = rrInPacket))
        }
        return packets
    }

    @Test
    fun distinguishesMs1000FromTicks1024AcrossRestingAndActiveHeartRates() {
        for (bpm in listOf(50, 53, 60, 75, 120)) {
            val msPackets = generatePacedStream(durationSec = 120, bpm = bpm, unitScale = 1.000)
            val msResult = RrUnitVerifier.verifyWindow(msPackets)
            assertEquals("bpm=$bpm should be MS_1000 (${msResult.detail})", RrUnitVerdict.MS_1000, msResult.verdict)
            assertEquals(RrUnitReason.VERIFIED_MS_1000, msResult.reason)
            assertTrue(msResult.fullyReported)
            assertNotNull(msResult.ratio)
            assertTrue("ms ratio=${msResult.ratio}", msResult.ratio!! in 0.99..1.01)

            val tickPackets = generatePacedStream(durationSec = 120, bpm = bpm, unitScale = 1.024)
            val tickResult = RrUnitVerifier.verifyWindow(tickPackets)
            assertEquals("bpm=$bpm should be TICKS_1024 (${tickResult.detail})", RrUnitVerdict.TICKS_1024, tickResult.verdict)
            assertEquals(RrUnitReason.VERIFIED_TICKS_1024, tickResult.reason)
            assertTrue(tickResult.fullyReported)
            assertNotNull(tickResult.ratio)
            assertTrue("tick ratio=${tickResult.ratio}", tickResult.ratio!! in 1.014..1.038)
        }
    }

    @Test
    fun tumbling300sWindowsSeparate1000And0976And1024WithinTolerance() {
        val targets = listOf(
            Triple(1.000, RrUnitVerdict.MS_1000, RrUnitReason.VERIFIED_MS_1000),
            Triple(0.976, RrUnitVerdict.INCONCLUSIVE, RrUnitReason.RATIO_OUT_OF_BAND),
            Triple(1.024, RrUnitVerdict.TICKS_1024, RrUnitReason.VERIFIED_TICKS_1024),
        )
        val measured = ArrayList<Double>()
        for ((target, expectedVerdict, expectedReason) in targets) {
            val collector = RrUnitWindowCollector()
            val packets = generatePacedStream(startMs = 10_000L, durationSec = 300, bpm = 60, unitScale = target)
            val emitted = ArrayList<RrUnitCheckResult>()
            for (p in packets) {
                collector.addPacket(p.rxAtMs, p.hrBpm, p.rrRawValues)?.let { emitted.add(it) }
            }
            assertEquals("expected exactly one window close for $target", 1, emitted.size)
            val r = emitted.single()
            assertTrue("target=$target should be fullyReported: $r", r.fullyReported)
            assertEquals(expectedVerdict, r.verdict)
            assertEquals(expectedReason, r.reason)
            assertTrue("elapsedMs=${r.elapsedMs}", r.elapsedMs in 300_000L..301_000L)
            assertEquals(300, r.beatCount)
            assertEquals("target=$target ratio=${r.ratio}", target, r.ratio!!, 0.005)
            measured.add(r.ratio!!)
        }
        // Pairwise separation > 0.015 across all three targets.
        for (i in measured.indices) {
            for (j in i + 1 until measured.size) {
                assertTrue("pairwise separation too small: ${measured[i]} vs ${measured[j]}", abs(measured[i] - measured[j]) > 0.015)
            }
        }
    }

    @Test
    fun shortWindowOf299sEmitsNothingAndSecondTumblingWindowIsIndependent() {
        val collector = RrUnitWindowCollector()
        val first299 = generatePacedStream(startMs = 1_000L, durationSec = 299, bpm = 60, unitScale = 1.000)
        for (p in first299) {
            assertNull("299 s must not close a 300 s window", collector.addPacket(p.rxAtMs, p.hrBpm, p.rrRawValues))
        }
        // One more second closes window 1 (1.000).
        val firstResult = collector.addPacket(1_000L + 300_000L, 60, listOf(1000))
        assertNotNull(firstResult)
        assertTrue(firstResult!!.fullyReported)
        assertEquals(RrUnitVerdict.MS_1000, firstResult.verdict)
        assertEquals(1.000, firstResult.ratio!!, 0.005)

        // Feed 300 s of 1.024 directly after window 1: tumbling restart makes window 2 independent!
        var secondResult: RrUnitCheckResult? = null
        for (sec in 1..300) {
            val r = collector.addPacket(1_000L + (300 + sec) * 1_000L, 60, listOf(1024))
            if (r != null) {
                assertNull("only one result expected in second 300 s", secondResult)
                secondResult = r
            }
        }
        assertNotNull(secondResult)
        assertTrue(secondResult!!.fullyReported)
        assertEquals(RrUnitVerdict.TICKS_1024, secondResult!!.verdict)
        assertEquals(1.024, secondResult!!.ratio!!, 0.005)
    }

    @Test
    fun missingBeatsAndDroppedPacketsNeverStoreRatioWhileLegitimateControlsPass() {
        // 1) Single omitted beat at t=150s in a 300s 60 bpm MS_1000 stream
        val singleOmit = generatePacedStream(startMs = 1_000L, durationSec = 300, bpm = 60, unitScale = 1.000).toMutableList()
        singleOmit[150] = singleOmit[150].copy(rrRawValues = emptyList())
        run {
            val acc = LinkSessionAccumulator("omit-1", 1_000L, "AA:BB:CC:DD:EE:FF", "whoop5")
            var persisted = false
            for (p in singleOmit) if (acc.recordLiveRrPacket(p.rxAtMs, p.hrBpm, p.rrRawValues)) persisted = true
            assertFalse("single omitted beat must not persist a ratio", persisted)
            assertNull(acc.snapshot().rrUnitRatio)
            assertNull(acc.snapshot().rrWindowMs)
            assertNull(acc.snapshot().rrBeatCount)
        }

        // 2) Dropped 1 Hz packet at t=150s (creates a 2 s gap, under 3.5 s threshold)
        val droppedPacket = generatePacedStream(startMs = 1_000L, durationSec = 300, bpm = 60, unitScale = 1.000).toMutableList()
        droppedPacket.removeAt(150)
        run {
            val acc = LinkSessionAccumulator("drop-1hz", 1_000L, "AA:BB:CC:DD:EE:FF", "whoop5")
            var persisted = false
            for (p in droppedPacket) if (acc.recordLiveRrPacket(p.rxAtMs, p.hrBpm, p.rrRawValues)) persisted = true
            assertFalse("dropped 1 Hz packet must not persist a ratio", persisted)
            assertNull(acc.snapshot().rrUnitRatio)
        }

        // 3) Seven missing tick words in a 1.024 stream (naive sum=300_032/300_000=1.0001!)
        val sevenMissingTicks = generatePacedStream(startMs = 1_000L, durationSec = 300, bpm = 60, unitScale = 1.024).toMutableList()
        for (idx in listOf(30, 60, 90, 120, 150, 180, 210)) {
            sevenMissingTicks[idx] = sevenMissingTicks[idx].copy(rrRawValues = emptyList())
        }
        run {
            val acc = LinkSessionAccumulator("drop-7-ticks", 1_000L, "AA:BB:CC:DD:EE:FF", "whoop5")
            var persisted = false
            for (p in sevenMissingTicks) if (acc.recordLiveRrPacket(p.rxAtMs, p.hrBpm, p.rrRawValues)) persisted = true
            assertFalse("7 missing tick words must never masquerade as MS_1000", persisted)
            assertNull(acc.snapshot().rrUnitRatio)
            assertNull(acc.snapshot().rrUnitVerdict)
        }

        // 4) Every 8th packet emptied (~12% beat loss)
        val everyEighth = generatePacedStream(startMs = 1_000L, durationSec = 300, bpm = 60, unitScale = 1.000).mapIndexed { i, p ->
            if (i > 0 && i % 8 == 0) p.copy(rrRawValues = emptyList()) else p
        }
        run {
            val r = RrUnitVerifier.verifyWindow(everyEighth, minWindowMs = RrUnitVerifier.REPORT_WINDOW_MS)
            assertFalse(r.fullyReported)
        }

        // 5) Positive control: 30 bpm legitimate alternating empty packets (2000 ms beats at 1 Hz)
        val slow30 = generatePacedStream(startMs = 1_000L, durationSec = 300, bpm = 30, unitScale = 1.000)
        run {
            val acc = LinkSessionAccumulator("slow-30", 1_000L, "AA:BB:CC:DD:EE:FF", "whoop5")
            var persisted = false
            for (p in slow30) if (acc.recordLiveRrPacket(p.rxAtMs, p.hrBpm, p.rrRawValues)) persisted = true
            assertTrue("complete 30 bpm stream with legitimate empty packets must persist", persisted)
            assertEquals(1.000, acc.snapshot().rrUnitRatio!!, 0.005)
            assertEquals(300_000L, acc.snapshot().rrWindowMs)
        }

        // 6) Positive control: batched 2-second multi-interval notifications (2 beats of 1000 ms every 2 s)
        run {
            val acc = LinkSessionAccumulator("batched-2s", 1_000L, "AA:BB:CC:DD:EE:FF", "whoop5")
            var persisted = false
            acc.recordLiveRrPacket(1_000L, 60, listOf(1000))
            for (step in 1..150) {
                if (acc.recordLiveRrPacket(1_000L + step * 2_000L, 60, listOf(1000, 1000))) persisted = true
            }
            assertTrue("complete batched 2 s stream must persist", persisted)
            assertEquals(1.000, acc.snapshot().rrUnitRatio!!, 0.005)
            assertEquals(300, acc.snapshot().rrBeatCount)
        }
    }

    @Test
    fun gapAndExplicitInvalidationResetWindowAndRequireFull300sAfterRecovery() {
        // 3501 ms gap at t=150s resets window -> nothing at t=300s, clean result after 300s post-gap.
        val collector = RrUnitWindowCollector()
        for (sec in 0..150) {
            assertNull(collector.addPacket(sec * 1_000L, 60, listOf(1000)))
        }
        val postGapStart = 150_000L + 3_501L
        for (sec in 0..299) {
            assertNull("must not emit before 300s post-gap (sec=$sec)", collector.addPacket(postGapStart + sec * 1_000L, 60, listOf(1024)))
        }
        assertEquals(1, collector.gapCount())
        val recovered = collector.addPacket(postGapStart + 300_000L, 60, listOf(1024))
        assertNotNull(recovered)
        assertTrue(recovered!!.fullyReported)
        assertEquals(RrUnitVerdict.TICKS_1024, recovered.verdict)

        // Explicit invalidate (malformed 0x2A37 / contact loss 0x14 / live WRIST_OFF) at t=160s:
        // 160 s + invalidate + 140 s emits nothing; only a fresh 300 s window after recovery emits.
        val inv = RrUnitWindowCollector()
        for (sec in 0..160) assertNull(inv.addPacket(sec * 1_000L, 60, listOf(1000)))
        inv.invalidate("contact_not_detected")
        assertEquals("contact_not_detected", inv.lastInvalidationReason())
        for (sec in 161..460) {
            assertNull("160+140 composition must never emit (sec=$sec)", inv.addPacket(sec * 1_000L, 60, listOf(1000)))
        }
        val fresh = inv.addPacket(461_000L, 60, listOf(1000))
        assertNotNull(fresh)
        assertTrue(fresh!!.fullyReported)
        assertEquals(300_000L, fresh.elapsedMs)
    }

    @Test
    fun omittedWordInAMultiBeatPacketInvalidatesAWindowWithSteadyHr() {
        val complete = generatePacedStream(startMs = 0L, durationSec = 300, bpm = 90, unitScale = 1.0)
        assertTrue(RrUnitVerifier.verifyWindow(complete).fullyReported)
        val partial = complete.toMutableList()
        val i = (100..105).first { partial[it].rrRawValues.size == 2 }
        partial[i] = partial[i].copy(rrRawValues = partial[i].rrRawValues.take(1))
        val result = RrUnitVerifier.verifyWindow(partial)
        assertFalse(result.fullyReported)
        assertEquals(RrUnitReason.WINDOW_HAS_GAPS, result.reason)
    }

    @Test
    fun returnsInconclusiveInMidpointDeadZoneAndOutOfBand() {
        val deadZone = RrUnitVerifier.verifyAggregate(
            rawRrValues = List(30) { 1012 },
            elapsedMs = 30_000L,
            hrSamplesBpm = List(30) { 60 },
        )
        assertEquals(RrUnitVerdict.INCONCLUSIVE, deadZone.verdict)
        assertEquals(RrUnitReason.RATIO_AMBIGUOUS_MIDPOINT, deadZone.reason)

        val overEmitted = RrUnitVerifier.verifyAggregate(
            rawRrValues = List(90) { 1000 },
            elapsedMs = 30_000L,
            hrSamplesBpm = List(30) { 60 },
        )
        assertEquals(RrUnitVerdict.INCONCLUSIVE, overEmitted.verdict)
        assertEquals(RrUnitReason.RATIO_OUT_OF_BAND, overEmitted.reason)
        assertFalse("over-emitted ratio 3.0 disagrees with HR-implied 1.0", overEmitted.fullyReported)
    }

    @Test
    fun returnsInconclusiveWhenPacketGapOrShortWindowOrHrContradictionOccurs() {
        val gapped = generatePacedStream(durationSec = 30, bpm = 60, unitScale = 1.000).toMutableList()
        gapped.removeAt(10)
        gapped.removeAt(10)
        gapped.removeAt(10)
        gapped.removeAt(10) // creates a 5000ms gap
        val gapResult = RrUnitVerifier.verifyWindow(gapped)
        assertEquals(RrUnitVerdict.INCONCLUSIVE, gapResult.verdict)
        assertEquals(RrUnitReason.WINDOW_HAS_GAPS, gapResult.reason)
        assertFalse(gapResult.fullyReported)

        val shortPackets = generatePacedStream(durationSec = 10, bpm = 60, unitScale = 1.000)
        val shortResult = RrUnitVerifier.verifyWindow(shortPackets)
        assertEquals(RrUnitVerdict.INCONCLUSIVE, shortResult.verdict)
        assertEquals(RrUnitReason.INSUFFICIENT_DURATION, shortResult.reason)
        assertFalse(shortResult.fullyReported)

        val mismatch = RrUnitVerifier.verifyAggregate(
            rawRrValues = List(30) { 1000 },
            elapsedMs = 30_000L,
            hrSamplesBpm = List(30) { 90 },
        )
        assertEquals(RrUnitVerdict.INCONCLUSIVE, mismatch.verdict)
        assertEquals(RrUnitReason.HR_CONSISTENCY_MISMATCH, mismatch.reason)
        assertFalse(mismatch.fullyReported)
    }

    @Test
    fun convertRawToMsHandlesBothUnitsAccuratelyAndHasZeroProductionCallers() {
        assertEquals(1024, RrUnitVerifier.convertRawToMs(1024, RrUnitVerdict.MS_1000))
        assertEquals(1000, RrUnitVerifier.convertRawToMs(1024, RrUnitVerdict.TICKS_1024))

        // Source-scan report-only invariant (#96, T08): convertRawToMs has zero callers in main/,
        // and Whoop5RR.kt has zero imports or references to com.noop.ble.ledger / RrUnitVerifier.
        val mainRoot = listOf(
            File("src/main/java"),
            File("app/src/main/java"),
            File("noop-android/android/app/src/main/java"),
        ).firstOrNull { it.isDirectory }
        assertNotNull("could not locate src/main/java from ${File(".").absolutePath}", mainRoot)
        val ktFiles = mainRoot!!.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        assertTrue(ktFiles.isNotEmpty())
        val callers = ktFiles.filter { it.name != "RrUnitVerifier.kt" && it.readText().contains("convertRawToMs") }
        assertEquals("convertRawToMs must remain unused in production", emptyList<File>(), callers)

        val whoop5Rr = ktFiles.single { it.name == "Whoop5RR.kt" }.readText()
        assertFalse("Whoop5RR.kt must not import com.noop.ble.ledger", whoop5Rr.contains("com.noop.ble.ledger"))
        assertFalse("Whoop5RR.kt must not reference RrUnitVerifier", whoop5Rr.contains("RrUnitVerifier"))
    }
}
