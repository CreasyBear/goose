package com.noop.analytics

import com.noop.data.GravitySample
import com.noop.data.HrSample
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Explicit-edit raw admission and deterministic stage encoding. */
class SleepStageHealTest {

    private val dev = "test"

    /** 2025-06-10 00:00:00 UTC — fixed midnight (ref % 86400 == 0), as in SleepStagerSparseGravityTest. */
    private val refMidnight = 1_749_513_600L
    private fun startAtHour(hourUTC: Int): Long = refMidnight + hourUTC * 3_600L

    /** Dense still gravity (constant orientation) at 1 Hz over [start, start+durationS). */
    private fun stillGravity(start: Long, durationS: Int): List<GravitySample> =
        (0 until durationS).map { GravitySample(deviceId = dev, ts = start + it, x = 0.0, y = 0.0, z = 1.0) }

    private fun hrStream(start: Long, durationS: Int, bpm: Int): List<HrSample> =
        (0 until durationS).map { HrSample(deviceId = dev, ts = start + it, bpm = bpm) }

    /** Encode a single-stage span to the on-device `[{...}]` stagesJSON (the encoder under test). */
    private fun encoded(start: Long, end: Long, stage: String): String =
        AnalyticsEngine.encodeStages(listOf(StageSegment(start = start, end = end, stage = stage)))!!

    // ── 1. Heal once: edited-before-sync night re-derives to REAL stages when dense raw arrives ──────

    @Test
    fun explicitEditWithDenseRawStagesTheLockedWindow() {
        val start = startAtHour(1)
        val dur = 6 * 60 * 60
        val end = start + dur - 1
        val grav = stillGravity(start, dur)
        val hr = hrStream(start, dur, 50)

        // When raw is absent, an extension is unknown rather than wake.
        val storedDetected = encoded(start, start + 3 * 60 * 60, "light") // a 3h detected block
        val reclipped = SleepWindowReclip.reclipPreservingUnscored(storedDetected, start, start + 3 * 60 * 60, start, end)
        assertTrue(reclipped?.contains("unscored") == true)

        val real = SleepStageHealer.restageFromSamples(start, end, grav, hr, emptyList(), emptyList())
        assertNotNull("dense raw over the locked window must re-derive real stages", real)
        assertNotEquals("dense raw must stage the extended window", reclipped, real)
        // The real re-derive is a genuine multi-segment hypnogram over the 6h window, not the 2-segment
        // reclip approximation: a dense sleep night yields several stage transitions.
        assertTrue("re-derived JSON must be a segment array", real!!.trimStart().startsWith("["))
        val realSegments = SleepStageTotals.minutes(real)
        assertNotNull("real stages must decode to stage minutes", realSegments)
        assertTrue("a 6h dense night must record real asleep time, not all-wake",
            realSegments!!.asleep > 0.0)
    }

    // ── 2. No-raw night stays as-edited (imported night: gravity never dense) ────────────────────────

    @Test
    fun noRawNightStaysAsEdited() {
        val start = startAtHour(2)
        val end = start + 6 * 60 * 60 - 1
        // A genuine imported night: a handful of stray gravity samples, far below max(20, windowS/120).
        val sparseGrav = (0 until 5).map { GravitySample(dev, start + it * 600L, 0.0, 0.0, 1.0) }
        assertFalse("5 samples over a 6 h window must NOT clear the density gate",
            SleepStageHealer.isDense(sparseGrav, start, end))

        val derived = SleepStageHealer.restageFromSamples(start, end, sparseGrav, emptyList(), emptyList(), emptyList())
        assertNull("a non-dense night must return null so the stored stages are kept", derived)
    }

    @Test
    fun duplicatedGravityAndPaddedEdgeDoNotMeetRestageAdmission() {
        val start = startAtHour(3)
        val end = start + 120L
        val firstNineteen = stillGravity(start, 19)
        val duplicatedAndPadded = firstNineteen + firstNineteen + stillGravity(end, 1)
        assertFalse(SleepStageHealer.isDense(duplicatedAndPadded, start, end))
        val clustered = stillGravity(start, 20)
        assertTrue(SleepStageHealer.isDense(clustered, start, end))
        assertNull(SleepStageHealer.restageFromSamples(start, end, clustered, emptyList(), emptyList(), emptyList()))
    }

    // ── 3. Second pass is a no-op (idempotent) — re-derive over identical bounds+raw equals stored ───

    @Test
    fun secondPassIsIdempotent() {
        val start = startAtHour(4)
        val dur = 6 * 60 * 60
        val end = start + dur - 1
        val grav = stillGravity(start, dur)
        val hr = hrStream(start, dur, 50)

        val first = SleepStageHealer.restageFromSamples(start, end, grav, hr, emptyList(), emptyList())
        val second = SleepStageHealer.restageFromSamples(start, end, grav, hr, emptyList(), emptyList())
        assertNotNull(first)
        assertEquals("re-deriving over identical bounds+raw must be byte-identical (equality-skip)", first, second)
    }


    // ── 4. Encoder determinism (the linchpin: equality-skip relies on stable key order) ──────────────

    @Test
    fun encodeStagesEmitsSortedKeysDeterministically() {
        val segs = listOf(
            StageSegment(start = 100, end = 200, stage = "deep"),
            StageSegment(start = 200, end = 300, stage = "rem"),
        )
        val json = AnalyticsEngine.encodeStages(segs)!!
        // Keys alphabetical (end, stage, start) — parity with Swift JSONEncoder.outputFormatting=.sortedKeys.
        assertEquals(
            """[{"end":200,"stage":"deep","start":100},{"end":300,"stage":"rem","start":200}]""",
            json,
        )
    }

    @Test
    fun encodeStagesIsStableAcrossCalls() {
        val segs = listOf(StageSegment(start = 1, end = 2, stage = "light"))
        val a = AnalyticsEngine.encodeStages(segs)
        val b = AnalyticsEngine.encodeStages(segs.map { it.copy() })
        assertEquals("identical segments must encode byte-identically every call", a, b)
    }
}
