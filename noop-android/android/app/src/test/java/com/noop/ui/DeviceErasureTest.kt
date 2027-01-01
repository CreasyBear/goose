package com.noop.ui

import android.app.Application
import com.noop.ProcessWriterAdmission
import com.noop.ble.SourceCoordinatorAdoptionTest.FakeRegistryDao
import com.noop.data.DeviceRegistry
import com.noop.data.DeviceStatus
import com.noop.data.PairedDeviceRow
import com.noop.data.WhoopRepository
import com.noop.mgcore.ImuPayload
import com.noop.mgcore.ImuRecord
import com.noop.testcentre.ImuSessionFileStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], manifest = Config.NONE)
class DeviceErasureTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private fun reopen() = ImuSessionFileStore(app)
    private val strap = PairedDeviceRow(
        id = "selected", brand = "Example", model = "Synthetic", nickname = null,
        peripheralId = "peripheral-a", sourceKind = "liveBLE", capabilities = "hr",
        status = DeviceStatus.paired.name, addedAt = 1L, lastSeenAt = 2L,
    )
    private val dao = FakeRegistryDao().apply { devices[strap.id] = strap }
    private var attempts = 0
    private var refusal: Exception? = null
    private val registry = DeviceRegistry(dao, object : DeviceRegistry.Transactor {
        override suspend fun <R> run(block: suspend () -> R): R {
            attempts++
            refusal?.let { throw it }
            return block()
        }
    })

    private fun payload(name: String) = ImuPayload.encode(
        0L, listOf(ImuRecord(10L, 10_010L, ShortArray(600) { name[it % name.length].code.toShort() })),
    )

    private fun recording(name: String, owner: String = strap.id): File {
        reopen().register(name, owner, 10_000L, 20_000L)
        return File(app.filesDir, "raw-imu-sessions/$name/imu-fixture.imus").apply { writeBytes(payload(name)) }
    }

    @Test fun registryRefusalPreservesRoutingAndFilesForBothActions() = runBlocking {
        val saved = recording("closed")
        refusal = IOException("registry refused")
        for (remove in listOf(false, true)) {
            val error = runCatching {
                eraseRecordings(reopen(), registry.idsOf(strap.id)) {
                    assertArrayEquals(payload("closed"), saved.readBytes())
                    if (remove) registry.forget(strap.id) else registry.deleteDeviceData(strap.id)
                }
            }.exceptionOrNull()
            assertTrue(error is IOException)
            val pending = checkNotNull(reopen().cleanup())
            assertFalse(pending.confirmed)
            assertArrayEquals(payload("closed"), saved.readBytes())
            assertTrue(reopen().needsHighThroughput(strap.id))
            assertEquals(strap.id, registry.all().single().id)
            reopen().resolveErasure(pending)
            assertArrayEquals(payload("closed"), saved.readBytes())
            assertNull(reopen().cleanup())
        }
        assertEquals(2, attempts)
    }

    @Test fun cancellationOrLostReplyCannotAuthoriseFileRemoval() = runBlocking {
        val saved = recording("before")
        val thrown = runCatching {
            eraseRecordings(reopen(), setOf(strap.id)) {
                registry.forget(strap.id)
                throw CancellationException("reply lost")
            }
        }.exceptionOrNull()
        assertTrue(thrown is CancellationException)
        assertTrue(registry.all().isEmpty())
        val uncertain = checkNotNull(reopen().cleanup())
        assertFalse(uncertain.confirmed)
        assertThrows(IllegalStateException::class.java) { reopen().resolveErasure(uncertain.copy(confirmed = true)) }
        reopen().resolveErasure(uncertain)
        assertArrayEquals(payload("before"), saved.readBytes())
        assertEquals(1, attempts)
    }

    @Test fun failedSecondDirectoryResumesAfterPairingIsGoneWithoutScanningNewSessions() = runBlocking {
        val first = recording("a", "earlier")
        val second = recording("b")
        val other = recording("other", "unrelated")
        val obstacle = File(second.parentFile, "unexpected").apply { check(mkdir()) }
        val result = eraseRecordings(reopen(), setOf(strap.id, "earlier")) { registry.forget(strap.id) }
        assertEquals(DeviceErasure.MotionPending, result)
        assertFalse(first.exists())
        assertTrue(obstacle.isDirectory)
        assertTrue(registry.all().isEmpty())
        val cleanup = checkNotNull(reopen().cleanup())
        assertTrue(cleanup.confirmed)
        val newer = recording("later")
        assertThrows(IllegalStateException::class.java) { recording("a") }
        assertTrue(obstacle.delete())
        reopen().resolveErasure(cleanup)
        assertFalse(checkNotNull(second.parentFile).exists())
        assertArrayEquals(payload("other"), other.readBytes())
        assertArrayEquals(payload("later"), newer.readBytes())
        assertNull(reopen().cleanup())
        assertEquals(1, attempts)
        val reused = recording("a")
        assertTrue(runCatching { reopen().resolveErasure(cleanup) }.isFailure)
        assertArrayEquals(payload("a"), reused.readBytes())
    }

    @Test fun reopenBetweenRegistryReceiptAndFirstUnlinkResumesOnlyTheFrozenWindows() = runBlocking {
        val saved = recording("original")
        val files = reopen()
        val plan = checkNotNull(files.prepareErasure(setOf(strap.id)))
        registry.deleteDeviceData(strap.id)
        files.confirmErasure(plan)
        val later = recording("after")
        assertTrue(saved.exists())
        val reopened = reopen()
        reopened.resolveErasure(checkNotNull(reopened.cleanup()))
        assertFalse(saved.exists())
        assertArrayEquals(payload("after"), later.readBytes())
        assertEquals(strap.id, registry.all().single().id)
        assertEquals(1, attempts)
    }

    @Test fun archiveKeepsMotionAndOnlyExplicitErasureClearsTheSelectedHistory() = runBlocking {
        val selected = recording("selected")
        val other = recording("another", "other")
        registry.archive(strap.id)
        assertEquals(DeviceStatus.archived.name, registry.all().single().status)
        assertNull(reopen().cleanup())
        assertArrayEquals(payload("selected"), selected.readBytes())
        assertEquals(0, attempts)
        val result = eraseRecordings(reopen(), registry.idsOf(strap.id)) { registry.forget(strap.id) }
        assertEquals(DeviceErasure.Complete, result)
        assertFalse(selected.exists())
        assertArrayEquals(payload("another"), other.readBytes())
        assertEquals(1, attempts)
    }

    @Test fun activeWindowRefusesBeforeCallingTheRegistry() = runBlocking {
        val closed = recording("closed")
        reopen().start("open", "earlier", 1_000L)
        assertTrue(runCatching {
            eraseRecordings(reopen(), setOf(strap.id, "earlier")) { registry.deleteDeviceData(strap.id) }
        }.isFailure)
        assertEquals(0, attempts)
        assertArrayEquals(payload("closed"), closed.readBytes())
        assertNull(reopen().cleanup())
    }

    @Test fun staleOrMissingPairingDoesNotAuthoriseErasure() {
        assertTrue(matchesErasureOffer(strap.id, strap, strap, false))
        assertFalse(matchesErasureOffer(strap.id, strap, null, false))
        assertFalse(matchesErasureOffer(strap.id, strap, strap.copy(addedAt = 3), false))
        assertFalse(matchesErasureOffer(strap.id, strap, strap.copy(peripheralId = "b"), false))
        assertFalse(matchesErasureOffer(strap.id, strap, strap, true))
        val archived = strap.copy(status = DeviceStatus.archived.name)
        assertTrue(matchesErasureOffer(strap.id, archived, archived, true))
        assertFalse(matchesErasureOffer(strap.id, null, null, false))
        assertTrue(matchesErasureOffer(WhoopRepository.APPLE_HEALTH_SOURCE, null, null, false))
        assertFalse(matchesErasureOffer(WhoopRepository.APPLE_HEALTH_SOURCE, null, null, true))
    }

    @Test fun staleWriterCannotBeginAnErasure() = runBlocking {
        val saved = recording("old")
        val writer = ProcessWriterAdmission()
        val stale = writer.currentGeneration()
        writer.advanceGeneration()
        val rejected = writer.admit(ProcessWriterAdmission.Kind.LIVE_MUTATION, stale) {
            eraseRecordings(reopen(), setOf(strap.id)) { registry.deleteDeviceData(strap.id) }
        }
        assertTrue(rejected is ProcessWriterAdmission.AdmissionResult.RejectedStaleGeneration)
        assertEquals(0, attempts)
        assertArrayEquals(payload("old"), saved.readBytes())
        assertNull(reopen().cleanup())
    }
}
