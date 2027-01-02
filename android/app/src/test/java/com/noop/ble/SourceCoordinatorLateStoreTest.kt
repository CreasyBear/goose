package com.noop.ble

import com.noop.core.*
import com.noop.core.Result
import com.noop.data.DeviceRegistry
import com.noop.data.DeviceRegistryDao
import com.noop.data.DeviceStatus
import com.noop.data.PairedDeviceRow
import com.noop.data.SourceKind
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The coordinator's own reads of the device registry while the core's store has not opened. Its scope has no handler,
 * so anything a launched body throws ends the process: these tests give the scope a handler that records what escapes
 * and assert that nothing does. Plain JVM: the real [SourceCoordinator] and the real [DeviceRegistry] over an in-memory
 * registry whose every read throws, as `StorePort` does, until the store "opens".
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SourceCoordinatorLateStoreTest {

    /** The in-memory registry, behind a store that is not open until [open] is set. */
    private class StoreBehind(
        val rows: SourceCoordinatorAdoptionTest.FakeRegistryDao = SourceCoordinatorAdoptionTest.FakeRegistryDao(),
    ) : DeviceRegistryDao by rows {
        @Volatile var open = false
        var reads = 0

        /** What a read throws while the store is shut: the store's "no store", unless a test sets a real error. */
        var shutError: () -> Throwable = { StoreUnavailable("the shared core is not available") }

        var writes = 0

        private suspend fun <T> access(body: suspend () -> T): Result<T, CoreStoreError> {
            reads++
            if (!open) {
                val failure = shutError()
                if (failure is StoreUnavailable) return Result.Err(CoreStoreError.Unavailable)
                throw failure
            }
            return Result.Ok(body())
        }

        suspend fun activeDeviceId(@Suppress("UNUSED_PARAMETER") request: ActiveDeviceIdRequest) =
            access { ActiveDeviceIdReply(rows.activeDeviceId()?.let(::DeviceId)) }

        suspend fun pairedDevices(@Suppress("UNUSED_PARAMETER") request: PairedDevicesRequest) =
            access {
                PairedDevicesReply(rows.pairedDevices().map {
                    com.noop.core.PairedDeviceRow(DeviceId(it.id), it.brand, it.model, it.nickname,
                        it.peripheralId?.let(::PeripheralId), it.sourceKind, it.capabilities, it.status, it.addedAt, it.lastSeenAt)
                })
            }

        suspend fun setPeripheralId(request: SetPeripheralIdRequest) = access {
            writes++
            rows.setPeripheralId(request.id.value, request.peripheralId?.value)
            SetPeripheralIdReply(CommitReceipt(true))
        }

        suspend fun touchLastSeen(request: TouchLastSeenRequest) = access {
            writes++
            rows.touchLastSeen(request.id.value, request.now.value)
            TouchLastSeenReply(CommitReceipt(true))
        }

        override suspend fun activeDeviceId() = activeDeviceId(ActiveDeviceIdRequest()).requireStore().value?.value
        override suspend fun pairedDevices() = pairedDevices(PairedDevicesRequest()).requireStore().value.map {
            PairedDeviceRow(it.id.value, it.brand, it.model, it.nickname, it.peripheralId?.value,
                it.sourceKind, it.capabilities, it.status, it.addedAt, it.lastSeenAt)
        }
        override suspend fun setPeripheralId(id: String, peripheralId: String?) {
            setPeripheralId(SetPeripheralIdRequest(DeviceId(id), peripheralId?.let(::PeripheralId))).requireStore()
        }
        override suspend fun touchLastSeen(id: String, now: Long) {
            touchLastSeen(TouchLastSeenRequest(DeviceId(id), EpochSeconds(now))).requireStore()
        }
    }

    @Test fun registryRefusesEveryOperationUntilOpen() = runTest {
        val store = Harness(this).store
        val id = DeviceId("whoop-A")
        val pin = SetPeripheralIdRequest(id, PeripheralId("AA:BB:CC:DD:EE:01"))
        val stamp = TouchLastSeenRequest(id, EpochSeconds(200))
        val unavailable = Result.Err(CoreStoreError.Unavailable)
        assertEquals(unavailable, store.activeDeviceId(ActiveDeviceIdRequest()))
        assertEquals(unavailable, store.pairedDevices(PairedDevicesRequest()))
        assertEquals(unavailable, store.setPeripheralId(pin))
        assertEquals(unavailable, store.touchLastSeen(stamp))
        assertEquals(0, store.writes)
        store.open = true
        assertEquals(Result.Ok(ActiveDeviceIdReply(id)), store.activeDeviceId(ActiveDeviceIdRequest()))
        assertEquals(Result.Ok(SetPeripheralIdReply(CommitReceipt(true))), store.setPeripheralId(pin))
        assertEquals(Result.Ok(TouchLastSeenReply(CommitReceipt(true))), store.touchLastSeen(stamp))
        val row = store.pairedDevices(PairedDevicesRequest()).requireStore().value.single()
        assertEquals(pin.peripheralId, row.peripheralId)
        assertEquals(200L, row.lastSeenAt)
    }

    private class Harness(scope: TestScope) {
        val store = StoreBehind().apply {
            rows.devices["whoop-A"] = PairedDeviceRow(
                id = "whoop-A", brand = "WHOOP", model = "WHOOP", nickname = null,
                sourceKind = SourceKind.liveBLE.name, capabilities = "hr",
                status = DeviceStatus.active.name, addedAt = 100, lastSeenAt = 100,
                peripheralId = null,
            )
        }

        /** What escaped a launched body: on a phone, the process ending. */
        val uncaught = mutableListOf<Throwable>()
        val logged = mutableListOf<String>()
        val strapLogged = mutableListOf<String>()
        val coordinator = SourceCoordinator(
            context = null,
            registry = DeviceRegistry(
                store,
                object : DeviceRegistry.Transactor {
                    override suspend fun <R> run(block: suspend () -> R): R = block()
                },
            ),
            repository = null,
            liveSink = { _, _, _ -> },
            startWhoop = {},
            stopWhoop = {},
            scope = CoroutineScope(
                SupervisorJob() + StandardTestDispatcher(scope.testScheduler) +
                    CoroutineExceptionHandler { _, thrown -> uncaught += thrown },
            ),
            log = { logged += it },
            straplog = { strapLogged += it },
        )
    }

    @Test
    fun aLaunchReadWithNoStoreDoesNotEscapeItsScope() = runTest {
        val h = Harness(this)
        h.coordinator.start()
        advanceUntilIdle()
        // Before the change the read threw out of `scope.launch` and the handler (on a phone: the process) got it.
        assertEquals("nothing escaped the launch", emptyList<Throwable>(), h.uncaught)
        assertEquals("the launch read was made once", 1, h.store.reads)
        assertTrue(h.logged.single().startsWith("SourceCoordinator: launch read failed (StoreUnavailable)"))
        assertEquals("nothing was published", null, h.coordinator.activeDeviceId.value)
        assertEquals("\"no store\" is expected while the store opens: not in the strap log", emptyList<String>(), h.strapLogged)

        // The store answers: the reconcile the start-up identity runs then publishes the active row.
        h.store.open = true
        assertTrue(h.coordinator.reconcileActiveDeviceIfCurrent("whoop-A") { true })
        assertEquals("whoop-A", h.coordinator.activeDeviceId.value)
    }

    @Test
    fun aConnectWithNoStoreDoesNotEscapeItsScope() = runTest {
        val h = Harness(this)
        h.coordinator.connectedPeripheralChanged("AA:BB:CC:DD:EE:01")
        advanceUntilIdle()
        // Before the change the connect handler's registry read threw out of `scope.launch`.
        assertEquals("nothing escaped the connect handler", emptyList<Throwable>(), h.uncaught)
        assertTrue(h.logged.single().startsWith("SourceCoordinator: connect bookkeeping failed (StoreUnavailable)"))
        assertEquals("nothing was adopted", null, h.store.rows.devices.getValue("whoop-A").peripheralId)

        // The store answers: the next connect adopts the strap's address, as it always did.
        h.store.open = true
        h.coordinator.connectedPeripheralChanged("AA:BB:CC:DD:EE:01")
        advanceUntilIdle()
        assertEquals(emptyList<Throwable>(), h.uncaught)
        assertEquals("AA:BB:CC:DD:EE:01", h.store.rows.devices.getValue("whoop-A").peripheralId)
    }

    @Test
    fun aStrapThatConnectedWithNoStoreIsAdoptedByTheReconcileAfterTheOpenWithNoNewConnect() = runTest {
        val h = Harness(this)
        h.coordinator.connectedPeripheralChanged("AA:BB:CC:DD:EE:01")
        advanceUntilIdle()
        assertEquals(null, h.store.rows.devices.getValue("whoop-A").peripheralId)

        // The store opens; the start-up identity's warm read reconciles, under its generation guard. The link stays up.
        h.store.open = true
        assertTrue(h.coordinator.reconcileActiveDeviceIfCurrent("whoop-A") { true })
        advanceUntilIdle()
        // Before this the pin waited for the next connect edge, which a link that stays up never gives.
        assertEquals("AA:BB:CC:DD:EE:01", h.store.rows.devices.getValue("whoop-A").peripheralId)
        assertEquals(emptyList<Throwable>(), h.uncaught)

        // Adopted once: a later reconcile writes nothing more.
        val writes = h.store.writes
        assertTrue(h.coordinator.reconcileActiveDeviceIfCurrent("whoop-A") { true })
        advanceUntilIdle()
        assertEquals(writes, h.store.writes)
    }

    @Test
    fun aNewerAuthoritativeChangeSkipsTheMissedAdoptionAndItsOwnReconcileAdoptsTheStrap() = runTest {
        val h = Harness(this)
        h.coordinator.connectedPeripheralChanged("AA:BB:CC:DD:EE:01")
        advanceUntilIdle()
        h.store.open = true
        var current = true
        // The warm reconcile succeeds, but a newer authoritative change lands before the adoption runs.
        assertTrue(h.coordinator.reconcileActiveDeviceIfCurrent("whoop-A") { current })
        current = false
        advanceUntilIdle()
        assertEquals("the stale guard adopts nothing", null, h.store.rows.devices.getValue("whoop-A").peripheralId)
        // The authoritative change's own reconcile adopts it.
        assertTrue(h.coordinator.reconcileActiveDevice("whoop-A"))
        advanceUntilIdle()
        assertEquals("AA:BB:CC:DD:EE:01", h.store.rows.devices.getValue("whoop-A").peripheralId)
    }

    @Test
    fun anOrdinaryReconcileWithNoMissedConnectWritesNothing() = runTest {
        val h = Harness(this)
        h.store.open = true
        h.coordinator.connectedPeripheralChanged("AA:BB:CC:DD:EE:01")
        advanceUntilIdle()
        val writes = h.store.writes
        assertEquals("the connect adopted and stamped", 2, writes)
        assertTrue(h.coordinator.reconcileActiveDeviceIfCurrent("whoop-A") { true })
        advanceUntilIdle()
        // Fails if every successful reconcile re-ran the connect bookkeeping: the normal start would gain a write.
        assertEquals(writes, h.store.writes)
    }

    @Test
    fun aRealErrorInTheLaunchReadOrTheConnectIsContainedButSaidInTheStrapLog() = runTest {
        val h = Harness(this)
        h.store.shutError = { StoreFailure(CoreStoreError.Storage, "sql: no such column: status") }
        h.coordinator.start()
        h.coordinator.connectedPeripheralChanged("AA:BB:CC:DD:EE:01")
        advanceUntilIdle()
        // Contained: a lasting error must not end the process at every launch.
        assertEquals(emptyList<Throwable>(), h.uncaught)
        // Fails if a real error is logged like "no store" (logcat info only): it must reach the log the person shares.
        assertEquals(2, h.strapLogged.size)
        assertTrue(h.strapLogged[0].contains("launch read failed (StoreFailure)"))
        assertTrue(h.strapLogged[0].contains("sql: no such column: status"))
        assertTrue(h.strapLogged[1].contains("connect bookkeeping failed (StoreFailure)"))
    }

    @Test
    fun aLaunchReadThatSucceedsReconcilesAsBefore() = runTest {
        val h = Harness(this)
        h.store.open = true
        h.coordinator.start()
        advanceUntilIdle()
        assertEquals(emptyList<Throwable>(), h.uncaught)
        assertEquals(emptyList<String>(), h.logged)
        assertEquals("whoop-A", h.coordinator.activeDeviceId.value)
    }
}
