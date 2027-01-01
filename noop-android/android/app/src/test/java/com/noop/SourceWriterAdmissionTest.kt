package com.noop

import com.noop.ProcessWriterAdmission.AdmissionResult
import com.noop.ProcessWriterAdmission.Kind
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SourceWriterAdmissionTest {
    private class Storage : StartupIdentityStorage {
        var saved: StartupDeviceIdentitySnapshot? = null
        var fail = false
        override fun read() = saved
        override fun write(snapshot: StartupDeviceIdentitySnapshot) {
            check(!fail)
            saved = snapshot
        }
    }

    @Test fun switchWaitsForBoundTakeAndRejectsAQueuedOldOffer() = runTest {
        val events = mutableListOf<String>()
        val writer = ProcessWriterAdmission(persistGeneration = { events += "saved $it" })
        val identity = StartupDeviceIdentityCoordinator(Storage(), writer = writer) { events += it.activeDeviceId }
        assertTrue(identity.commitWarmAndReconcile(0, "A", true, null) { _, _ -> true })
        val offered = writer.currentGeneration()
        val finishTake = CompletableDeferred<Unit>()
        val take = async(start = CoroutineStart.UNDISPATCHED) {
            writer.admit(Kind.LIVE_MUTATION, offered) {
                val bound = identity.currentActiveDeviceId
                finishTake.await()
                assertEquals(bound, identity.currentActiveDeviceId)
                assertTrue(writer.isGenerationCurrent(offered))
                events += "committed $bound"
            }
        }
        val reconciling = CompletableDeferred<Unit>()
        val finishSwitch = CompletableDeferred<Unit>()
        val switch = async(start = CoroutineStart.UNDISPATCHED) {
            identity.applyAuthoritativeActiveAndReconcile("B") {
                events += "select $it"
                reconciling.complete(Unit)
                finishSwitch.await()
                true
            }
        }
        assertFalse(switch.isCompleted)
        assertEquals(listOf("A"), events)
        finishTake.complete(Unit)
        assertTrue(take.await() is AdmissionResult.Executed)
        reconciling.await()
        assertEquals(listOf("A", "committed A", "saved 2", "select B"), events)
        val stale = async(start = CoroutineStart.UNDISPATCHED) {
            writer.admit(Kind.LIVE_MUTATION, offered) { error("Stale Take reached the store") }
        }
        assertFalse(stale.isCompleted)
        finishSwitch.complete(Unit)
        assertTrue(switch.await())
        assertTrue(stale.await() is AdmissionResult.RejectedStaleGeneration)
        assertEquals("B", events.last())
        assertEquals("B", identity.currentActiveDeviceId)
    }

    @Test fun aFailedFenceCannotPublishOrReadmitAnOldOffer() = runTest {
        val writer = ProcessWriterAdmission(persistGeneration = { error("read-back failed") })
        val storage = Storage()
        val identity = StartupDeviceIdentityCoordinator(storage, writer = writer)
        assertTrue(identity.commitWarmAndReconcile(0, "A", true, null) { _, _ -> true })
        var selected = false
        val offered = writer.currentGeneration()
        assertTrue(runCatching {
            identity.applyAuthoritativeActiveAndReconcile("B") { selected = true; true }
        }.isFailure)
        assertFalse(selected)
        assertEquals("A", identity.currentActiveDeviceId)
        assertEquals("A", storage.saved?.activeDeviceId)
        assertTrue(writer.isQuarantined)
        assertFalse(writer.isGenerationCurrent(offered))
        assertTrue(writer.admit(Kind.LIVE_MUTATION, offered) { error("old offer") } is AdmissionResult.RejectedStaleGeneration)
    }

    @Test fun aFailedIdentityWriteDoesNotLeakToSnapshotFlowOrActiveWriters() = runTest {
        val writer = ProcessWriterAdmission()
        val storage = Storage()
        val published = mutableListOf<String>()
        val identity = StartupDeviceIdentityCoordinator(storage, writer = writer) { published += it.activeDeviceId }
        assertTrue(identity.commitWarmAndReconcile(0, "A", true, null) { _, _ -> true })
        val before = identity.snapshot()
        storage.fail = true
        var exposed = false
        assertTrue(runCatching {
            identity.applyAuthoritativeActiveAndReconcile("B") { exposed = true; true }
        }.isFailure)
        assertFalse(exposed)
        assertTrue(writer.isQuarantined)
        assertEquals(before, identity.snapshot())
        assertEquals("A", identity.activeDeviceIdFlow.value)
        assertEquals(listOf("A"), published)
        assertFalse(writer.isGenerationCurrent(1))
    }

    @Test fun startupBarrierPrecedesWarmAndSerialAdoptionInvalidatesTheWarmOffer() = runTest {
        val barrier = CompletableDeferred<Unit>()
        val writer = ProcessWriterAdmission(startupBarrier = { barrier.await() })
        val identity = StartupDeviceIdentityCoordinator(Storage(), writer = writer)
        val warm = async(start = CoroutineStart.UNDISPATCHED) {
            identity.commitWarmAndReconcile(0, "A", true, null) { _, _ -> true }
        }
        assertFalse(identity.readyFlow.value)
        barrier.complete(Unit)
        assertTrue(warm.await())
        val offer = writer.currentGeneration()
        assertTrue(identity.applyAdoptedTransitionAndReconcile(
            adoptOrResolve = { StartupDeviceIdentityCoordinator.AdoptedIdentity("B") },
            reconcileIfCurrent = { _, current -> current() },
        ))
        assertFalse(writer.isGenerationCurrent(offer))
        assertFalse(identity.commitWarmAndReconcile(0, "A", true, null) { _, _ -> true })
        assertEquals("B", identity.currentActiveDeviceId)
    }
}
