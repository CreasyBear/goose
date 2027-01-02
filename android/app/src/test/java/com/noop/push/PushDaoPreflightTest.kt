package com.noop.push

import com.noop.core.AppendLimit
import com.noop.core.AppendPayload
import com.noop.core.CoreStoreError
import com.noop.core.DeviceId
import com.noop.core.MutablePayload
import com.noop.core.PushPageReply
import com.noop.core.PushPageRequest
import com.noop.core.PushWindowReply
import com.noop.core.PushWindowRequest
import com.noop.core.Result
import com.noop.core.RowId
import com.noop.core.SnapshotLimit
import com.noop.core.StoreFailure
import com.noop.core.StorePort
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class PushDaoPreflightTest {
    private val window = PushWindow("2026-01-01", "2026-01-02", 1767225600, 1767398400)

    private class Replies : StorePort by StorePort {
        lateinit var page: Result<PushPageReply, CoreStoreError>
        lateinit var snapshot: Result<PushWindowReply, CoreStoreError>

        override suspend fun pushPage(request: PushPageRequest): Result<PushPageReply, CoreStoreError> {
            assertEquals(
                PushPageRequest(com.noop.core.PushAppendTable.HR_SAMPLE, DeviceId("strap"), RowId(7), AppendLimit(2)),
                request,
            )
            return page
        }

        override suspend fun pushWindow(request: PushWindowRequest): Result<PushWindowReply, CoreStoreError> {
            assertEquals(
                PushWindowRequest(
                    com.noop.core.PushMutableTable.JOURNAL, DeviceId("strap"),
                    com.noop.core.PushWindow(fromDay = "2026-01-01", toDay = "2026-01-02"), SnapshotLimit(2),
                ),
                request,
            )
            return snapshot
        }
    }

    private val replies = Replies()
    private val dao = PushDao(replies)

    private fun page(vararg ids: Long) = Result.Ok(PushPageReply(ids.map { id ->
        AppendPayload(RowId(id), """{"ts":$id}""", """{"bpm":70}""")
    }))

    private fun journal(count: Int) = Result.Ok(PushWindowReply(List(count) { index ->
        MutablePayload("""{"day":"2026-01-01","question":"Q$index"}""", """{"answer":true}""")
    }))

    private fun append() = runBlocking { dao.appendRows(PushAppendTable.HR_SAMPLE, "strap", 7, 2) }
    private fun mutable() = runBlocking { dao.mutableRows(PushMutableTable.JOURNAL, "strap", window, 2) }

    @Test fun exactLimitsAreAcceptedAndOversizedRepliesAreRejected() {
        replies.page = page(8, 9)
        replies.snapshot = journal(2)
        assertEquals(listOf(8L, 9L), append().map { it.rowId })
        assertEquals(listOf("Q0", "Q1"), mutable().map { it.key["question"] })

        replies.page = page(8, 9, 10)
        replies.snapshot = journal(3)
        assertThrows(PushProtocolException::class.java) { append() }
        assertThrows(PushProtocolException::class.java) { mutable() }
    }

    @Test fun appendMustAdvancePastTheRequestedCursorAndEveryPreviousRow() {
        for (ids in listOf(longArrayOf(7), longArrayOf(6), longArrayOf(9, 9), longArrayOf(9, 8))) {
            replies.page = page(*ids)
            assertThrows(PushProtocolException::class.java) { append() }
        }
    }

    @Test fun snapshotByteBudgetRefusalReachesBothCallersAsAStoreFailure() {
        // Swift refuses the 48 MiB preflight before returning any rows.
        val refusal = Result.Err(CoreStoreError.fromWireCode("refused"))
        replies.page = refusal
        replies.snapshot = refusal
        assertEquals(CoreStoreError.Refused, assertThrows(StoreFailure::class.java) { append() }.reason)
        assertEquals(CoreStoreError.Refused, assertThrows(StoreFailure::class.java) { mutable() }.reason)
    }

    @Test fun deviceDiscoveryPreservesCapabilitiesAndSurfacesFailure() = kotlinx.coroutines.runBlocking {
        val capabilities = com.noop.core.PushCapabilities(append = true, mutable = true)
        val hr = com.noop.core.PushDeviceSummary(com.noop.core.DeviceId("hr"), capabilities.copy(mutable = false))
        val journal = com.noop.core.PushDeviceSummary(com.noop.core.DeviceId("journal"), capabilities.copy(append = false))
        val discovered = PushDeviceDiscovery.discover { request ->
            org.junit.Assert.assertEquals(capabilities, request.capabilities)
            com.noop.core.Result.Ok(com.noop.core.PushDevicesReply(listOf(journal, hr, hr, hr.copy(deviceId = com.noop.core.DeviceId(" ")))))
        }
        org.junit.Assert.assertEquals(com.noop.core.Result.Ok(listOf(hr, journal)), discovered)
        val stale = com.noop.core.Result.Err(com.noop.core.CoreStoreError.Stale)
        org.junit.Assert.assertEquals(stale, PushDeviceDiscovery.discover { stale })
    }
}
