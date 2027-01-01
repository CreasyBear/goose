package com.noop.ui.strain

import com.noop.data.WorkoutRow
import com.noop.ingest.WritebackFailure
import com.noop.ingest.WritebackResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SessionWritesTest {
    @get:Rule val folder = TemporaryFolder()
    private val before = WorkoutRow("manual", 100L, 200L, "Walking", "manual")
    private val after = before.copy(startTs = 300L, endTs = 480L, distanceM = 225.0)
    private val calls = mutableListOf<String>()
    private val denied = WritebackResult(0, listOf(WritebackFailure.PERMISSION_DENIED))
    private var deletion = WritebackResult(2, emptyList())
    private var insertion = WritebackResult(2, emptyList())

    private fun reopen(current: suspend (WorkoutRow) -> WorkoutRow? = { if (it == after) after else null }) = SessionWritebacks(
        current = current,
        directory = folder.root,
        delete = { start ->
            calls += "delete $start"
            deletion
        },
        write = { row, skipSession ->
            calls += "write ${row.startTs} ${row.sport} ${row.distanceM} skip=$skipSession"
            insertion
        },
    )

    @Test fun permissionLostAfterDeletionRetriesOnlyReplacementAndThenOnlyDistance() = runBlocking {
        insertion = denied
        val first = reopen()
        first.record("strap:edit", before, after)
        assertFalse(first.flush())
        // A second delivery of the same receipt must not reset its checkpoint.
        val again = reopen()
        again.record("strap:edit", before, after)
        insertion = WritebackResult(1, listOf(WritebackFailure.PERMISSION_DENIED))
        assertFalse(again.flush())
        insertion = WritebackResult(1, emptyList())
        assertTrue(reopen().flush())
        assertTrue(reopen().flush())
        assertEquals(
            listOf("delete 100", "write 300 Walking 225.0 skip=false",
                "write 300 Walking 225.0 skip=false", "write 300 Walking 225.0 skip=true"),
            calls,
        )
    }

    @Test fun unavailableAndRefusedDeleteRemainPendingUntilGrant() = runBlocking {
        deletion = WritebackResult.UNAVAILABLE
        val queue = reopen()
        queue.record("strap:delete", before, null)
        assertFalse(queue.flush())
        deletion = denied
        assertFalse(reopen().flush())
        deletion = WritebackResult(2, emptyList())
        assertTrue(reopen().flush())
        assertTrue(reopen().flush())
        assertEquals(listOf("delete 100", "delete 100", "delete 100"), calls)
    }

    @Test fun cancellationPreservesDeleteCheckpointAndPropagates() = runBlocking {
        val queue = SessionWritebacks(folder.root, { deletion }, { _, _ -> throw CancellationException() }, { if (it == after) after else null })
        queue.record("strap:cancel", before, after)
        try {
            queue.flush()
            fail("Cancellation was swallowed")
        } catch (_: CancellationException) {
            // A fresh process has only the replacement left to send.
        }
        assertTrue(reopen().flush())
        assertEquals(listOf("write 300 Walking 225.0 skip=false"), calls)
    }

    @Test fun restoredWorkoutCancelsPendingDeleteBeforeRemoteRetry() = runBlocking {
        val queue = reopen()
        queue.record("strap:delete", before, null)
        deletion = denied
        assertFalse(queue.flush())
        assertTrue(reopen { before }.flush())
        assertTrue(reopen().flush())
        assertEquals(listOf("delete 100"), calls)
    }

    @Test fun changedReplacementIsNeverResentFromTheJournal() = runBlocking {
        val queue = reopen()
        queue.record("strap:new", null, after)
        insertion = denied
        assertFalse(queue.flush())
        assertTrue(reopen { after.copy(endTs = 500L) }.flush())
        assertTrue(reopen().flush())
        assertEquals(listOf("write 300 Walking 225.0 skip=false"), calls)
    }
}
