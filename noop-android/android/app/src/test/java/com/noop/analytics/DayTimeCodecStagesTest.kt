package com.noop.analytics

import org.junit.Assert.*
import org.junit.Test

class DayTimeCodecStagesTest {
    @Test
    fun encodeStagesEmitsSortedKeysDeterministically() {
        val segs = listOf(
            StageSegment(start = 100, end = 200, stage = "deep"),
            StageSegment(start = 200, end = 300, stage = "rem"),
        )
        val json = DayTimeCodec.encodeStages(segs)!!
        // Keys alphabetical (end, stage, start) — parity with Swift JSONEncoder.outputFormatting=.sortedKeys.
        assertEquals(
            """[{"end":200,"stage":"deep","start":100},{"end":300,"stage":"rem","start":200}]""",
            json,
        )
    }

    @Test
    fun encodeStagesIsStableAcrossCalls() {
        val segs = listOf(StageSegment(start = 1, end = 2, stage = "light"))
        val a = DayTimeCodec.encodeStages(segs)
        val b = DayTimeCodec.encodeStages(segs.map { it.copy() })
        assertEquals("identical segments must encode byte-identically every call", a, b)
    }
    @Test fun decodeDistinguishesTimelinesFromTotals() {
        val segments = listOf(StageSegment(60, 90, "light"), StageSegment(90, 120, "wake"))
        assertEquals(segments, DayTimeCodec.decodeStages(DayTimeCodec.encodeStages(segments)))
        assertEquals(emptyList<StageSegment>(), DayTimeCodec.decodeStages("{\"light\":5}"))
        assertEquals(emptyList<StageSegment>(), DayTimeCodec.decodeStages("[invalid"))
    }
}
