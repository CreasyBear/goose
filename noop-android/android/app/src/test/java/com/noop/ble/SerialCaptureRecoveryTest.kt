package com.noop.ble

import android.app.Application
import android.os.Looper
import com.noop.ProcessWriterAdmission
import com.noop.StartupDeviceIdentityCoordinator
import com.noop.StartupDeviceIdentitySnapshot
import com.noop.StartupIdentityStorage
import com.noop.data.DeviceRegistry
import com.noop.perf.whoopRow
import java.io.IOException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class SerialCaptureRecoveryTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val pin = "02:00:00:00:00:42"
    private val old = "whoop-$pin"
    private val new = "whoop-TEST422"
    private val other = "whoop-OTHER12"
    private val suffix = "#00000000-0000-4000-8000-000000000042"
    private val prefs get() = PuffinExperiment.from(app)
    private val dao = SourceCoordinatorAdoptionTest.FakeRegistryDao().apply {
        devices[old] = whoopRow(old, true, pin)
        devices[new] = whoopRow(new, false, pin)
        devices[other] = whoopRow(other, false, "02:00:00:00:00:77")
    }
    private var conflict = true
    private var loseReply = false
    private var losePublication = false
    private var earlier: Set<String>? = emptySet()
    private var writes = 0
    private var promotions = 0
    private var atWrite: () -> Unit = {}
    private val registry = DeviceRegistry(dao, object : DeviceRegistry.Transactor {
        override suspend fun <R> run(block: suspend () -> R) = block()
    }, core = object : DeviceRegistry.SharedCore {
        override suspend fun forget(id: String) = error("Unexpected deletion")
        override suspend fun clearRecordings(id: String) = error("Unexpected deletion")
        override suspend fun earlierIds(id: String): Set<String> {
            check(id == new)
            return earlier ?: throw IOException("Registry unavailable")
        }
        override suspend fun setActive(id: String, now: Long) {
            promotions++
            check(dao.activeDeviceId() == id)
        }
        override suspend fun adoptSerial(from: String, to: String, peripheralId: String): Boolean {
            check(from == old && to == new && peripheralId == pin)
            writes++
            atWrite()
            if (conflict) return false
            dao.devices.remove(old)
            dao.devices[new] = dao.devices.getValue(new).copy(status = "active")
            earlier = setOf(old)
            // CoreDeviceData also returns false if a successful write lost its reply.
            return !loseReply
        }
    })

    private var saved = StartupDeviceIdentitySnapshot(old, old, old, 1, true, pin)
    private val storage = object : StartupIdentityStorage {
        override fun read() = saved
        override fun write(snapshot: StartupDeviceIdentitySnapshot) {
            if (losePublication) throw IOException("Interrupted publication")
            saved = snapshot
        }
    }
    private lateinit var client: WhoopClientAssembly
    private lateinit var identity: StartupDeviceIdentityCoordinator
    private val latch get() = client.probes.ecgCaptureStopLatch
    private val lease get() = client.projection.transferLease

    private fun reopen() {
        closeClient()
        client = WhoopBleClient(app, SyntheticStrapHistory.inMemoryWhoopRepository(), deviceId = saved.activeDeviceId,
            bleLooper = Looper.getMainLooper()).assembly
        identity = StartupDeviceIdentityCoordinator(storage, writer = ProcessWriterAdmission(),
            onActiveCommitted = { client.publishSampleIds(it.activeDeviceId) })
    }

    @After fun closeClient() {
        if (::client.isInitialized) {
            client.handler.removeCallbacksAndMessages(null)
            client.ioScope.cancel()
        }
    }

    private suspend fun adopt(recover: Boolean = false, publish: Boolean = true) =
        identity.adoptWhoopSerialAndReconcile(new, registry, old, pin, client, recoveryOnly = recover,
            reconcileIfCurrent = { id, current -> publish && current() && id == new })

    private fun distinctEvidence() {
        check(prefs.persistImuOwner(old + suffix))
        reopen()
        latch.onStopRequested(old)
        check(latch.onStartRequested(new))
        latch.onStopRequested(other)
    }

    private fun assertOriginalOwners() {
        assertTrue(latch.hasPersistedStopPending(old))
        assertEquals(EcgCaptureLifecycleState.RUNNING, latch.stateFor(new))
        assertTrue(latch.hasPersistedStopPending(other))
        assertEquals(old + suffix, prefs.imuStopOwner)
        assertTrue(client.capture.imuSession.producerBelongsTo(old))
    }

    @Test fun refusalPreservesBothCapturesAndTicketThenANewVerifiedAttemptCanSucceed() = runBlocking {
        distinctEvidence()
        val ticket = checkNotNull(client.capture.imuSession.ownerToken)
        val before = dao.devices.toMap()
        var verifiedWrites = 0
        atWrite = {
            assertTrue(client.aliasInFlight(old) && client.aliasInFlight(new))
            assertOriginalOwners()
            assertTrue(lease.holdsImu(old, ticket))
            verifiedWrites++
        }
        assertFalse(adopt())
        assertEquals(1, verifiedWrites)
        assertEquals(before, dao.devices)
        assertOriginalOwners()
        assertTrue(lease.holdsImu(old, ticket))
        assertNull(client.capture.captureAlias)
        assertEquals(old, saved.activeDeviceId)
        assertEquals(0, promotions)
        conflict = false
        assertTrue(adopt())
        assertEquals(2, verifiedWrites)
        assertEquals(2, writes)
        assertEquals(1, promotions)
        assertEquals(new, saved.activeDeviceId)
        assertTrue(lease.holdsImu(new, ticket))
        assertEquals(new + suffix, prefs.imuStopOwner)
        assertTrue(latch.hasPersistedStopPending(new))
        assertEquals(EcgCaptureLifecycleState.IDLE, latch.stateFor(old))
        assertTrue(latch.hasPersistedStopPending(other))
        assertEquals(before[other], dao.devices[other])
        assertNull(client.capture.captureAlias)
    }

    @Test fun lostReplyUsesEarlierIdAndNeverRepeatsTheMergeOrPromotion() = runBlocking {
        distinctEvidence()
        conflict = false
        loseReply = true
        assertTrue(adopt())
        assertEquals(new + suffix, prefs.imuStopOwner)
        assertEquals(new, saved.activeDeviceId)
        assertFalse(adopt(recover = true))
        assertEquals(1, writes)
        assertEquals(0, promotions)
    }

    @Test fun unavailableOrChangedRegistryKeepsBothIdsFencedUntilOriginalPairingIsVerified() = runBlocking {
        distinctEvidence()
        earlier = null
        assertTrue(runCatching { adopt() }.exceptionOrNull() is IOException)
        reopen()
        assertTrue(client.aliasInFlight(old) && client.aliasInFlight(new))
        assertFalse(client.aliasInFlight(other))
        assertFalse(client.prepareCaptureSelection(old, new, pin))
        client.finishVerifiedAlias(new)
        assertTrue(client.aliasInFlight(new))
        earlier = emptySet()
        val row = dao.devices.getValue(old)
        val unrelated = dao.devices.getValue(other)
        dao.devices[old] = row.copy(status = "paired")
        dao.devices[other] = unrelated.copy(status = "active")
        assertFalse(adopt(recover = true))
        assertEquals(other, registry.activeDeviceId())
        assertTrue(client.aliasInFlight(new))
        dao.devices[other] = unrelated
        dao.devices[old] = row.copy(addedAt = row.addedAt + 1)
        assertFalse(adopt(recover = true))
        assertTrue(client.aliasInFlight(old))
        dao.devices[old] = row.copy(peripheralId = "02:00:00:00:00:88")
        assertFalse(adopt(recover = true))
        assertTrue(client.aliasInFlight(old))
        dao.devices[old] = row
        assertFalse(adopt(recover = true))
        assertOriginalOwners()
        assertNull(client.capture.captureAlias)
        assertFalse(adopt(recover = true))
        assertEquals(1, writes)
    }

    @Test fun interruptedPublicationFinishesOnlyAfterVerifiedReconciliation() = runBlocking {
        distinctEvidence()
        conflict = false
        losePublication = true
        assertTrue(runCatching { adopt() }.exceptionOrNull() is IOException)
        assertEquals(old, saved.activeDeviceId)
        assertEquals(new + suffix, prefs.imuStopOwner)
        losePublication = false
        reopen()
        earlier = emptySet()
        assertFalse(adopt(recover = true))
        assertTrue(client.aliasInFlight(new))
        assertEquals(new + suffix, prefs.imuStopOwner)
        earlier = setOf(old)
        assertFalse(adopt(recover = true, publish = false))
        assertTrue(client.aliasInFlight(new))
        reopen()
        assertTrue(adopt(recover = true))
        assertNull(client.capture.captureAlias)
        assertTrue(latch.hasPersistedStopPending(new))
        assertTrue(latch.hasPersistedStopPending(other))
        assertEquals(new, saved.activeDeviceId)
        assertFalse(adopt(recover = true))
        assertEquals(1, writes)
        assertEquals(1, promotions)
    }

    @Test fun interruptedOwnerCopyResumesForwardWithoutUndoingTheCommittedMove() = runBlocking {
        distinctEvidence()
        conflict = false
        client.capture.imuSession.persistOwner = { false }
        assertFalse(adopt())
        assertEquals(new, registry.activeDeviceId())
        assertTrue(latch.hasPersistedStopPending(new))
        assertEquals(old + suffix, prefs.imuStopOwner)
        assertTrue(client.aliasInFlight(old))
        assertFalse(adopt(recover = true))
        reopen()
        assertTrue(adopt(recover = true))
        assertEquals(new + suffix, prefs.imuStopOwner)
        assertTrue(latch.hasPersistedStopPending(new))
        assertNull(client.capture.captureAlias)
        assertEquals(1, writes)
        assertEquals(1, promotions)
    }

    @Test fun unrelatedSelectionKeepsItsOwnRollbackEvidence() = runBlocking {
        distinctEvidence()
        assertTrue(client.migrateVerifiedIdentity(old, new, pin))
        val evidence = client.capture.aliasPrefs.all.toMap()
        assertFalse(adopt(recover = true))
        assertEquals(evidence, client.capture.aliasPrefs.all)
        assertEquals(new + suffix, prefs.imuStopOwner)
        assertTrue(client.aliasInFlight(old))
        client.rollbackCaptureSelection(new)
        assertOriginalOwners()
        assertEquals(0, writes)
    }

    @Test fun previousReleaseMovedOwnersBeforeRefusalAndRestartRestoresBoth() = runBlocking {
        distinctEvidence()
        assertTrue(client.migrateVerifiedIdentity(old, new, pin))
        // The previous release persisted these snapshots without the selection discriminator.
        check(client.capture.aliasPrefs.edit().remove("selection").commit())
        assertEquals(new + suffix, prefs.imuStopOwner)
        assertEquals(EcgCaptureLifecycleState.IDLE, latch.stateFor(old))
        reopen()
        assertFalse(adopt(recover = true))
        assertOriginalOwners()
        assertNull(client.capture.captureAlias)
        reopen()
        assertOriginalOwners()
        assertFalse(adopt(recover = true))
        assertEquals(0, writes)
    }
}
