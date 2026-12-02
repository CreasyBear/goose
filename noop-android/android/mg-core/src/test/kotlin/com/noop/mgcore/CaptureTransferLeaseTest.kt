package com.noop.mgcore

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class CaptureTransferLeaseTest {
    private val lease = CaptureTransferLease()

    @Test fun selectionReleasesForeignCapturesAndOldTokenCannotReleaseRestoredCapture() {
        val old = lease.beginImu("A")!!
        lease.selectDevice("B")
        assertNull(lease.beginImu("A"))
        assertFalse(lease.beginEcg("A"))
        assertNull(lease.beginRecon("A"))
        assertTrue(lease.beginEcg("B"))
        lease.selectDevice("A")
        val restored = lease.beginImu("A")!!
        lease.endImu("A", old)
        assertTrue(lease.holdsImu("A", restored))
    }

    @Test fun verifiedAliasRetainsCaptureAndOriginalToken() {
        val alias = "my-whoop"
        val serial = "whoop-fixture"
        val token = lease.beginImu(alias)!!
        lease.migrateOwner(alias, serial)
        lease.selectDevice(serial)
        assertTrue(lease.holdsImu(serial, token))
        assertFalse(lease.holdsImu(alias, token))
        lease.endImu(serial, token)
        assertTrue(lease.beginEcg(serial))
        lease.migrateOwner(serial, alias)
        lease.endEcg(serial)
        assertTrue(lease.holdsEcg(alias))
    }

    @Test fun abandonedStartCanReleaseItsMigratedTicketButNeverALaterOwner() {
        val unsent = lease.beginEcgTicket("alias")!!
        lease.migrateOwner("alias", "canonical")
        lease.endEcg(unsent)
        assertTrue(lease.beginEcg("canonical"))
        lease.endEcg(unsent)
        assertTrue(lease.holdsEcg("canonical"))
    }

    @Test fun everyTransferDeniesAllFourRivals() {
        val acquisitions = listOf<() -> Boolean>(
            { lease.beginHistory(1) }, { lease.beginEcg("A") },
            { lease.beginImu("A") != null }, { lease.beginRecon("A") != null },
        )
        for (acquire in acquisitions) {
            assertTrue(acquire())
            acquisitions.forEach { assertFalse(it()) }
            lease.endHistory()
            lease.endEcg("A")
            lease.selectDevice("B")
            lease.selectDevice("A")
        }
    }

    @Test fun concurrentCaptureAndReadRequestsHaveOneWinner() {
        val barrier = CyclicBarrier(4)
        val pool = Executors.newFixedThreadPool(4)
        try {
            val attempts = listOf<() -> Boolean>(
                { lease.beginHistory(1) }, { lease.beginEcg("A") },
                { lease.beginImu("A") != null }, { lease.beginRecon("A") != null },
            ).map { acquire ->
                pool.submit(Callable { barrier.await(5, TimeUnit.SECONDS); acquire() })
            }
            assertEquals(1, attempts.count { it.get(5, TimeUnit.SECONDS) })
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun selectingPendingProducerRestoresOnlyWhenItsStrapIsFree() {
        val old = lease.selectForImu("A", "A", null)!!
        assertNull(lease.selectForImu("B", "A", old))
        assertTrue(lease.beginEcg("B"))
        val restored = lease.selectForImu("A", "A", old)!!
        assertNotEquals(old, restored)
        assertEquals(restored, lease.selectForImu("A", "A", restored))
        lease.endImu("A", restored)
        assertTrue(lease.beginHistory(7))
        assertNull(lease.selectForImu("A", "A", old))
        assertTrue(lease.permitsKick(7))
    }

    @Test fun staleReconReleaseCannotFreeAnotherSeriesOrPermitHistoryKick() {
        val old = lease.beginRecon("A")!!
        lease.selectDevice("B")
        val current = lease.beginRecon("B")!!
        lease.endRecon(old)
        lease.endHistory()
        assertFalse(lease.permitsKick(1))
        assertTrue(lease.holdsRecon(current))
        lease.endRecon(current)
        assertTrue(lease.beginHistory(1))
    }
}
