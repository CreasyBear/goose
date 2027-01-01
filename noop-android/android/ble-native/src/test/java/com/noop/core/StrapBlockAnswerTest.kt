package com.noop.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The core's answer about a block, as Swift writes it (`StrapSyncTests` holds the other end to the same shape). */
class StrapBlockAnswerTest {
    @Test
    fun aBlockThatMayBeToldBringsTheBytesAndWhatWasRead() {
        val answer = StrapBlockAnswer.parse(
            """{"verdict":{"tell":{"endData":"2a00000001020304"}},"found":{"frames":3,"records":2,"layouts":{"v18":2},"firstLayout":18,"readRows":{"hr":1,"gravity":1},
                "newRows":{"hr":1},"leftOut":{"counts":{"failedCheck":1}},"highRate":2,"oldestSec":100,"newestSec":160},"stalled":true,"log":["a line","Skin: a line"]}""",
        )
        assertTrue(answer.rowsAreStored)
        assertEquals(mapOf("hr" to 1), answer.newRows)
        assertEquals("2a00000001020304", answer.endData)
        assertNull(answer.heldBecause)
        assertTrue(answer.wasRead)
        assertEquals(3, answer.frames)
        assertEquals(mapOf("hr" to 1, "gravity" to 1), answer.readRows)
        assertEquals(mapOf("failedCheck" to 1), answer.leftOut)
        assertEquals(100L to 160L, answer.oldestSec to answer.newestSec)
        assertEquals(2, answer.records)
        assertEquals(mapOf("v18" to 2) to 18, answer.layouts to answer.firstLayout)
        assertEquals(2, answer.highRate)
        assertTrue(answer.isStalled)
        assertEquals(listOf("a line", "Skin: a line"), answer.log)
    }

    @Test
    fun aWholeSyncSaysWhatWasNewAndWhetherSomethingIsStillToCome() {
        val answer = StrapSyncAnswer.parse(
            """{"blocks":2,"frames":5,"newRows":{"hr":3},"nights":1,"stalled":false,"holdsBack":true,"noFlashCursor":true,"note":"for the page","log":["a line"]}""",
        )
        assertEquals(StrapSyncAnswer(holdsBack = true, newRows = mapOf("hr" to 3), nights = 1, noFlashCursor = true, note = "for the page", log = listOf("a line")), answer)
        assertTrue("without an answer nobody can say that it is whole", StrapSyncAnswer.parse(null).holdsBack)
    }

    @Test
    fun withoutBytesThereIsAlwaysAReason() {
        fun held(because: String) = StrapBlockAnswer.parse(
            """{"verdict":{"held":{"because":"$because"}},"found":{"frames":1,"readRows":{},"newRows":{},"leftOut":{"counts":{}}},"log":[]}""",
        )
        assertEquals("archiveFull", held("archiveFull").heldBecause)
        assertTrue("it was read before it was held", held("archiveFull").wasRead)
        assertFalse(held("tooLate").wasRead)
        for (later in listOf("archiveFull", "notArchived", "noArchive", "cursorNotStored", "earlierBlockHeld", "shortEnd")) {
            assertTrue("$later comes after the rows", held(later).rowsAreStored)
        }
        for (nobody in listOf("rowsNotStored", "tooLate", "frameRefused", "syncOver")) assertFalse(held(nobody).rowsAreStored)
        for (broken in listOf(null, "", "{}", """{"verdict":{},"found":{}}""", """{"verdict":{"tell":{"endData":"00"}}}""")) {
            val answer = StrapBlockAnswer.parse(broken)
            assertNull("nothing may be told by $broken", answer.endData)
            assertEquals(StrapBlockAnswer.NO_ANSWER, answer.heldBecause)
            assertFalse(answer.wasRead)
        }
    }
}
