package com.noop.core

import com.noop.ble.offload.HistoryCoreEndProof
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class HistoryReceiptBridgeTest {
    @Test fun aDelayedEndCannotPoisonOrCertifyASuccessorWithIdenticalBytes() {
        val offered = CountDownLatch(1)
        val retire = CountDownLatch(1)
        val first = HistoryCoreEndProof.nextHandle()
        val next = HistoryCoreEndProof.nextHandle()
        val end = byteArrayOf(1, 2, 3)
        val receipts = java.util.concurrent.ConcurrentHashMap<Long, ByteArray>()
        val old = FutureTask {
            HistoryCoreEndProof.confirm(first, { receipts[it] = end.copyOf(); true }) { attempt, receipt ->
                assertEquals(first, attempt)
                assertArrayEquals(end, receipts[receipt])
                offered.countDown()
                check(retire.await(5, TimeUnit.SECONDS))
                false
            }
        }
        Thread(old).start()
        try {
            assertTrue(offered.await(5, TimeUnit.SECONDS))
            assertTrue(HistoryCoreEndProof.confirm(next, { receipts[it] = end.copyOf(); true }) { attempt, receipt ->
                attempt == next && receipts[receipt]!!.contentEquals(end)
            })
            assertEquals(2, receipts.size)
        } finally { retire.countDown() }
        assertFalse(old.get(5, TimeUnit.SECONDS))
        assertFalse(HistoryCoreEndProof.confirm(next, { false }) { _, _ -> error("refused END cannot wait") })
    }
}
