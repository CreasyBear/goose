package com.noop.stability

import com.noop.stability.ProcessExitLog.Exit
import org.junit.Assert.assertEquals
import org.junit.Test

class ProcessExitLogTest {
    @Test
    fun `only exits newer than last seen, oldest first, reason time importance and memory only`() {
        val lines = ProcessExitLog.lines(
            listOf(Exit(3_000, 3, 125, 51_200, 98_304), Exit(1_000, 4), Exit(2_000, 10, 400)),
            lastSeenMs = 1_000,
        )
        assertEquals(
            listOf(
                "Previous process exit: user-requested at 1970-01-01T00:00:02Z (importance 400, pss 0 kB, rss 0 kB)",
                "Previous process exit: low-memory at 1970-01-01T00:00:03Z (importance 125, pss 51200 kB, rss 98304 kB)",
            ),
            lines,
        )
    }

    @Test
    fun `unknown reason code is named unknown`() {
        assertEquals("unknown", ProcessExitLog.reasonName(99))
    }
}
