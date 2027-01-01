package com.noop.ui.goose

import com.noop.data.GooseScreenSnapshotCache


import com.noop.core.CoreRead.TIME_SENSITIVE_DAY_TTL_MS
import java.util.concurrent.Executors
import org.junit.Assert.*
import org.junit.Test

class GooseScreenSnapshotCacheTest {
    private val key = GooseScreenSnapshotCache.Key("today", "", 42, true, "UTC", "source", 4, 5, 6, 7, "")
    private val cache = GooseScreenSnapshotCache()
    private data class Snapshot(val points: List<Int> = emptyList())

    @Test fun olderReadCannotPublishOrEvictCurrentDay() {
        val updated = key.copy(foodRevision = key.foodRevision + 1)
        val current = Snapshot(listOf(1))
        cache.put(updated, current, 10)
        cache.put(key, Snapshot(listOf(1)), 10)
        assertSame(current, cache.peek<Snapshot>(updated)?.value)
        assertNull(cache.peek<Snapshot>(key))
    }

    @Test fun exactFreshHitReturnsStoredInstance() {
        val snap = Snapshot()
        cache.put(key, snap, 1)
        val hit = cache.peek<Snapshot>(key)!!
        assertSame(snap, hit.value)
        assertTrue(hit.fresh)
    }

    @Test fun everyKeyFieldParticipatesInIdentity() {
        cache.put(key, Snapshot(), 1)
        listOf(
            key.copy(route = "sleep"), key.copy(args = "other"), key.copy(epochDay = 43),
            key.copy(isToday = false), key.copy(zoneId = "Australia/Perth"), key.copy(readerScope = "new-source"),
            key.copy(coreRevision = 5), key.copy(biohackGeneration = 6), key.copy(foodRevision = 7),
            key.copy(localEpoch = 8), key.copy(variant = "on"),
        ).forEach { assertNull(cache.peek<Snapshot>(it)) }
    }

    @Test fun identityInputsCompareByReferenceNotEquality() {
        val original = listOf(1)
        val equalsByValue = listOf(1)
        cache.put(key, Snapshot(), 1, listOf(original))
        assertNotNull(cache.peek<Snapshot>(key, listOf(original)))
        assertNull(cache.peek<Snapshot>(key, listOf(equalsByValue)))
        assertNull(cache.peek<Snapshot>(key))
    }

    @Test fun todayEntryOlderThanTtlIsAgedNotFresh() {
        var now = 1L
        val timed = GooseScreenSnapshotCache(clockMs = { now })
        val snap = Snapshot()
        timed.put(key, snap, 1)
        now += TIME_SENSITIVE_DAY_TTL_MS - 1
        assertTrue(timed.peek<Snapshot>(key)!!.fresh)
        now++
        val hit = timed.peek<Snapshot>(key)!!
        assertSame(snap, hit.value)
        assertFalse(hit.fresh)
    }

    @Test fun pastDateEntryNeverAges() {
        var now = 0L
        val timed = GooseScreenSnapshotCache(clockMs = { now })
        val past = key.copy(isToday = false)
        timed.put(past, Snapshot(), 1)
        now = Long.MAX_VALUE
        assertTrue(timed.peek<Snapshot>(past)!!.fresh)
    }

    @Test fun olderRevisionGenerationOrEpochIsNeverReturned() {
        cache.put(key, Snapshot(), 1)
        assertNull(cache.peek<Snapshot>(key.copy(coreRevision = key.coreRevision + 1)))
        assertNull(cache.peek<Snapshot>(key.copy(biohackGeneration = key.biohackGeneration + 1)))
        assertNull(cache.peek<Snapshot>(key.copy(localEpoch = key.localEpoch + 1)))
    }

    @Test fun putReplacesOlderEntriesOfTheSameLogicalScreen() {
        cache.put(key, Snapshot(), 1)
        val replacement = key.copy(coreRevision = 5)
        cache.put(replacement, Snapshot(), 1)
        assertNull(cache.peek<Snapshot>(key))
        assertNotNull(cache.peek<Snapshot>(replacement))
    }

    @Test fun evictsByCountThenBytes() {
        val bounded = GooseScreenSnapshotCache(maxEntries = 2, maxApproxBytes = 8)
        val second = key.copy(args = "second")
        val third = key.copy(args = "third")
        bounded.put(key, Snapshot(), 4)
        bounded.put(second, Snapshot(), 4)
        bounded.peek<Snapshot>(key)
        bounded.put(third, Snapshot(), 4)
        assertNull(bounded.peek<Snapshot>(second))
        assertNotNull(bounded.peek<Snapshot>(key))
        bounded.put(second, Snapshot(), 8)
        assertNotNull(bounded.peek<Snapshot>(second))
        assertNull(bounded.peek<Snapshot>(key))
        assertNull(bounded.peek<Snapshot>(third))
    }

    @Test fun oversizedValueIsNotRetained() {
        cache.put(key, Snapshot(), 1)
        val updated = key.copy(coreRevision = key.coreRevision + 1)
        cache.put(updated, Snapshot(), (1L shl 20) + 1L)
        assertNull(cache.peek<Snapshot>(key))
        assertNull(cache.peek<Snapshot>(updated))
    }

    @Test fun noteLocalMutationInvalidatesFreshHits() {
        val initial = key.copy(localEpoch = cache.localEpoch)
        cache.put(initial, Snapshot(), 1)
        assertNotNull(cache.peek<Snapshot>(initial))
        assertEquals(1L, cache.noteLocalMutation())
        assertNull(cache.peek<Snapshot>(initial.copy(localEpoch = cache.localEpoch)))
    }

    @Test fun concurrentPutAndPeekKeepBoundsAndNeverThrow() {
        val bounded = GooseScreenSnapshotCache(maxEntries = 9, maxApproxBytes = 8)
        val pool = Executors.newFixedThreadPool(8)
        try {
            val operations = (0 until 8).map { worker ->
                pool.submit {
                    repeat(1_250) { op ->
                        val local = key.copy(args = "${worker * 1250 + op}")
                        val snapshot = Snapshot(listOf(op))
                        bounded.put(local, snapshot, 1)
                        bounded.peek<Snapshot>(local)?.let { assertSame(snapshot, it.value) }
                    }
                }
            }
            operations.forEach { it.get() }
            assertEquals(8, (0 until 10_000).count { bounded.peek<Snapshot>(key.copy(args = "$it")) != null })
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun worstCaseLongHistoryFootprintStaysWithinBudget() {
        val bytes = 4_096L + 64L * 3_650
        repeat(40) { i -> cache.put(key.copy(args = "$i"), Snapshot(List(3_650) { it }), bytes) }
        val retained = (0 until 40).count { cache.peek<Snapshot>(key.copy(args = "$it")) != null }
        assertEquals(24, retained)
        assertTrue(retained * bytes <= (6L shl 20))
    }
}
