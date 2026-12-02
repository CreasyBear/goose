package com.noop.perf

import androidx.compose.ui.graphics.ImageBitmap
import com.noop.StartupDeviceIdentityCoordinator
import com.noop.StartupDeviceIdentitySnapshot
import com.noop.StartupIdentityStorage
import com.noop.ble.LiveHrSource
import com.noop.ble.SourceCoordinator
import com.noop.ble.SourceIdentity
import com.noop.data.DeviceRegistry
import com.noop.data.DeviceRegistryDao
import com.noop.data.DeviceStatus
import com.noop.data.PairedDeviceRow
import com.noop.data.SleepSession
import com.noop.data.SourceKind
import com.noop.data.WhoopDao
import com.noop.data.WhoopRepository
import com.noop.ui.BackgroundFillMode
import com.noop.ui.BackgroundImageStore
import com.noop.ui.ProfileAvatarStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * W6.2 P07 — Coroutine Main vs IO dispatcher boundary contract test for F03 (`WhoopRepository.addManualNap`).
 *
 * Evidence scope: plain-JVM coroutine dispatcher contract (native JNI library is absent on JVM).
 * Proves that calling [WhoopRepository.addManualNap] from [Dispatchers.Main] offloads the blocking
 * restage & DAO persistence work strictly onto `ioDispatcher` and never runs restaging on Main.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MainThreadBoundaryTest {

    private val mainExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "w62-fake-main") }
    private val ioExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "w62-fake-io") }
    private val mainDispatcher = mainExecutor.asCoroutineDispatcher()
    private val ioDispatcher = ioExecutor.asCoroutineDispatcher()

    /**
     * Deterministic synchronization barrier on a single-threaded FIFO executor: returns only after
     * every task already submitted to [executor] has executed up to completion or its next
     * suspension point (e.g. parking in `transitionMutex.withLock`), avoiding arbitrary sleeps.
     */
    private fun awaitExecutorDrained(executor: ExecutorService) {
        executor.submit {}.get(5, TimeUnit.SECONDS)
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        mainExecutor.shutdownNow()
        ioExecutor.shutdownNow()
    }

    @Test
    fun addManualNapOffloadsRestageAndDaoOffMainThread() {
        val inserted = AtomicReference<SleepSession?>(null)
        val restageThread = AtomicReference<String>("")
        val insertThread = AtomicReference<String>("")

        val dao = Proxy.newProxyInstance(
            WhoopDao::class.java.classLoader,
            arrayOf(WhoopDao::class.java),
        ) { _, method, args ->
            when (method.name) {
                "sleepSessions" -> emptyList<SleepSession>()
                "insertSleepSession" -> {
                    insertThread.set(Thread.currentThread().name)
                    inserted.set(args[0] as SleepSession)
                    Unit
                }
                "sleepSession" -> inserted.get()
                else -> throw UnsupportedOperationException("Unexpected DAO call: ${method.name}")
            }
        } as WhoopDao

        val repo = WhoopRepository(dao).apply {
            this.ioDispatcher = this@MainThreadBoundaryTest.ioDispatcher
            this.clockSeconds = { 1_750_100_000L }
            this.napRestager = { _, start, end ->
                restageThread.set(Thread.currentThread().name)
                """[{"stage":"asleep","start":$start,"end":$end}]"""
            }
        }

        val callerThread = AtomicReference<String>("")
        runBlocking(Dispatchers.Main) {
            callerThread.set(Thread.currentThread().name)
            repo.addManualNap("my-whoop", 1_750_000_000L, 1_750_002_700L)
        }

        assertTrue(
            "Caller must start on fake Main thread, got=${callerThread.get()}",
            callerThread.get().startsWith("w62-fake-main"),
        )
        assertTrue(
            "Restage must run on IO worker thread, not Main (got=${restageThread.get()})",
            restageThread.get().startsWith("w62-fake-io"),
        )
        assertTrue(
            "DAO insert must run on IO worker thread, not Main (got=${insertThread.get()})",
            insertThread.get().startsWith("w62-fake-io"),
        )
        assertFalse(restageThread.get() == callerThread.get())
        assertTrue(inserted.get()?.userEdited == true)
    }

    private class InMemoryIdentityStorage(
        var saved: StartupDeviceIdentitySnapshot? = null,
    ) : StartupIdentityStorage {
        override fun read(): StartupDeviceIdentitySnapshot? = saved
        override fun write(snapshot: StartupDeviceIdentitySnapshot) {
            saved = snapshot
        }
    }

    @Test
    fun startupDeviceIdentityGenerationGuardRejectsStaleWarmAndBindsWhoopDerivedId() {
        val storage = InMemoryIdentityStorage()
        val coord = StartupDeviceIdentityCoordinator(storage, defaultDeviceId = "my-whoop")

        // Capture generation before async warm read begins
        val warmGen = coord.captureGeneration()

        // Intervening setActiveDevice("whoop-B") completes before warm returns
        coord.recordAuthoritativeActive("whoop-B", isWhoop = true, peripheralId = "AA:BB:CC:DD:EE:FF")
        assertEquals("whoop-B", coord.currentActiveDeviceId)
        assertEquals("whoop-B", coord.whoopStartupDeviceId())
        assertEquals("whoop-B", storage.saved?.activeDeviceId)
        assertEquals("whoop-B", storage.saved?.sourceActiveId)

        // Stale warm completion from gen0 with "whoop-A" MUST be rejected!
        assertFalse(
            "Stale warm completion must not overwrite newer setActiveDevice",
            coord.commitWarmResolution(warmGen, "whoop-A", resolvedIsWhoop = true, resolvedPeripheralId = null),
        )
        assertEquals("whoop-B", coord.currentActiveDeviceId)
        assertEquals("whoop-B", storage.saved?.activeDeviceId)

        // Switch to non-WHOOP device ("oura-1") -> whoopStartupDeviceId must fall back to "my-whoop",
        // strictly bound to sourceActiveId = "oura-1", never keeping "whoop-B"!
        coord.recordAuthoritativeActive("oura-1", isWhoop = false, peripheralId = "11:22:33:44:55:66")
        assertEquals("oura-1", coord.currentActiveDeviceId)
        assertEquals("my-whoop", coord.whoopStartupDeviceId())
        assertEquals("oura-1", storage.saved?.sourceActiveId)
        assertEquals("my-whoop", storage.saved?.whoopDerivedId)

        // Simulate process restart over the persisted storage -> restores "oura-1" and bound derived id cleanly!
        val restarted = StartupDeviceIdentityCoordinator(storage, defaultDeviceId = "my-whoop")
        assertEquals("oura-1", restarted.currentActiveDeviceId)
        assertEquals("my-whoop", restarted.whoopStartupDeviceId())

        // Corrupt/mismatched sourceActiveId in persisted snapshot must NOT reuse stale whoopDerivedId!
        storage.saved = StartupDeviceIdentitySnapshot(
            activeDeviceId = "whoop-C",
            whoopDerivedId = "whoop-STALE",
            sourceActiveId = "whoop-OLD",
            generation = 99L,
        )
        val restartedMismatch = StartupDeviceIdentityCoordinator(storage, defaultDeviceId = "my-whoop")
        assertEquals("whoop-C", restartedMismatch.currentActiveDeviceId)
        assertEquals("whoop-C", restartedMismatch.whoopStartupDeviceId())
    }

    private fun ouraRow(id: String, active: Boolean, peripheralId: String? = null) = PairedDeviceRow(
        id = id,
        brand = "Oura",
        model = "Oura Ring 4",
        nickname = null,
        sourceKind = SourceKind.oura.name,
        capabilities = "hr",
        status = if (active) DeviceStatus.active.name else DeviceStatus.paired.name,
        addedAt = 100L,
        lastSeenAt = 100L,
        peripheralId = peripheralId,
    )

    private class FakeLiveHrSource(
        val id: String,
        val connectedAddresses: MutableList<String> = mutableListOf(),
        val stoppedIds: MutableList<String> = mutableListOf(),
    ) : LiveHrSource {
        override fun scan() {
            synchronized(connectedAddresses) { connectedAddresses.add("$id:scan") }
        }
        override fun connect(address: String) {
            synchronized(connectedAddresses) { connectedAddresses.add("$id:$address") }
        }
        override fun stop() {
            synchronized(stoppedIds) { stoppedIds.add(id) }
        }
    }

    @Test
    fun warmPathReconciliationCannotOverwriteNewerSetActiveDeviceAndOuraAdoptionPersistsSnapshot() = runBlocking {
        // --- Part 1: Warm A pausing right after DB read cannot overwrite newer setActiveDevice(B) ---
        val devices1 = linkedMapOf(
            "whoop-A" to whoopRow("whoop-A", active = true, peripheralId = "AA:AA:AA:AA:AA:01"),
            "whoop-B" to whoopRow("whoop-B", active = false, peripheralId = "BB:BB:BB:BB:BB:02"),
        )
        val registry1 = fakeRegistry(devices1)
        val storage1 = InMemoryIdentityStorage()
        val identity1 = StartupDeviceIdentityCoordinator(storage1, defaultDeviceId = "my-whoop")
        val coord1 = SourceCoordinator(
            context = null,
            registry = registry1,
            repository = null,
            liveSink = { _, _ -> },
            startWhoop = {},
            stopWhoop = {},
            scope = CoroutineScope(Dispatchers.Unconfined),
            captureIdentityGeneration = { identity1.captureGeneration() },
            isIdentityGenerationCurrent = { gen -> identity1.isGenerationCurrent(gen) },
        )

        val warmGen1 = identity1.captureGeneration()
        val warmReadId1 = registry1.activeDeviceId()!!
        assertEquals("whoop-A", warmReadId1)

        // Concurrent setActiveDevice("whoop-B") completes while warm A is paused after DB read.
        assertTrue(
            identity1.applyAuthoritativeActiveAndReconcile(
                newActiveId = "whoop-B",
                beforeReconcile = { registry1.setActive("whoop-B") },
                resolveMetadata = {
                    val r = registry1.all().firstOrNull { it.id == "whoop-B" }
                    r?.let { SourceIdentity.isWhoop(it) } to r?.peripheralId
                },
                reconcile = { id -> coord1.reconcileActiveDevice(id) },
            ),
        )
        assertEquals("whoop-B", identity1.currentActiveDeviceId)
        assertEquals("whoop-B", coord1.activeDeviceId.value)

        // Warm A resumes -> MUST be rejected before touching snapshot OR coordinator!
        val warmCommitted1 = identity1.commitWarmAndReconcile(
            capturedGeneration = warmGen1,
            resolvedActiveId = warmReadId1,
            resolvedIsWhoop = true,
            resolvedPeripheralId = "AA:AA:AA:AA:AA:01",
            reconcileIfCurrent = { id, isCurrent -> coord1.reconcileActiveDeviceIfCurrent(id, isCurrent) },
        )
        assertFalse("Stale warm A must not commit or reconcile over setActiveDevice(B)", warmCommitted1)
        assertEquals("whoop-B", identity1.currentActiveDeviceId)
        assertEquals("whoop-B", storage1.saved?.activeDeviceId)
        assertEquals("whoop-B", coord1.activeDeviceId.value)

        // --- Part 2: Warm A pauses right AFTER snapshot commit & BEFORE coordinator reconcile (:394-:396) ---
        val devices2 = linkedMapOf(
            "whoop-A" to whoopRow("whoop-A", active = true, peripheralId = "AA:AA:AA:AA:AA:01"),
            "whoop-B" to whoopRow("whoop-B", active = false, peripheralId = "BB:BB:BB:BB:BB:02"),
        )
        val registry2 = fakeRegistry(devices2)
        val storage2 = InMemoryIdentityStorage()
        val identity2 = StartupDeviceIdentityCoordinator(storage2, defaultDeviceId = "my-whoop")
        val coord2 = SourceCoordinator(
            context = null,
            registry = registry2,
            repository = null,
            liveSink = { _, _ -> },
            startWhoop = {},
            stopWhoop = {},
            scope = CoroutineScope(Dispatchers.Unconfined),
        )

        val warmGen2 = identity2.captureGeneration()
        val warmAfterSnapshot = CompletableDeferred<Unit>()
        val releaseWarmReconcile = CompletableDeferred<Unit>()
        val setBFinished = AtomicBoolean(false)

        val warmJob = launch(ioDispatcher) {
            identity2.commitWarmAndReconcile(
                capturedGeneration = warmGen2,
                resolvedActiveId = "whoop-A",
                resolvedIsWhoop = true,
                resolvedPeripheralId = "AA:AA:AA:AA:AA:01",
                onBeforeReconcile = {
                    warmAfterSnapshot.complete(Unit)
                    releaseWarmReconcile.await()
                },
                reconcileIfCurrent = { id, isCurrent -> coord2.reconcileActiveDeviceIfCurrent(id, isCurrent) },
            )
        }
        warmAfterSnapshot.await()

        // Launch concurrent setActiveDevice(B) while Warm A is paused between snapshot commit and reconcile:
        // shared transitionMutex MUST serialize B strictly after Warm A instead of letting Warm A reconcile A over B.
        val setBJob = launch(mainDispatcher) {
            assertTrue(
                identity2.applyAuthoritativeActiveAndReconcile(
                    newActiveId = "whoop-B",
                    beforeReconcile = { registry2.setActive("whoop-B") },
                    resolveMetadata = { true to "BB:BB:BB:BB:BB:02" },
                    reconcile = { id -> coord2.reconcileActiveDevice(id) },
                ),
            )
            setBFinished.set(true)
        }
        awaitExecutorDrained(mainExecutor)
        assertFalse("setActiveDevice(B) must wait for warm A's serialized reconcile boundary", setBFinished.get())

        releaseWarmReconcile.complete(Unit)
        warmJob.join()
        setBJob.join()

        assertTrue(setBFinished.get())
        assertEquals("whoop-B", identity2.currentActiveDeviceId)
        assertEquals("whoop-B", storage2.saved?.activeDeviceId)
        assertEquals("whoop-B", coord2.activeDeviceId.value)

        // --- Part 3: Synchronous authoritative adoption inside :394-:396 gap aborts warm A reconcile ---
        val storage3 = InMemoryIdentityStorage()
        val identity3 = StartupDeviceIdentityCoordinator(storage3, defaultDeviceId = "my-whoop")
        val warmReconcileCalls = AtomicInteger(0)
        val warmGen3 = identity3.captureGeneration()
        identity3.commitWarmAndReconcile(
            capturedGeneration = warmGen3,
            resolvedActiveId = "whoop-A",
            resolvedIsWhoop = true,
            resolvedPeripheralId = null,
            onBeforeReconcile = {
                identity3.recordAuthoritativeActive("whoop-B", isWhoop = true, peripheralId = "BB:BB")
            },
            reconcileIfCurrent = { _, isCurrent ->
                if (!isCurrent()) false else {
                    warmReconcileCalls.incrementAndGet()
                    true
                }
            },
        )
        assertEquals("Warm A must not invoke coordinator reconcile after generation moved", 0, warmReconcileCalls.get())
        assertEquals("whoop-B", identity3.currentActiveDeviceId)
        assertEquals("whoop-B", storage3.saved?.activeDeviceId)

        // --- Part 4: Oura serial adoption updates persisted startup snapshot and survives cold restart ---
        val transientId = "oura-transient-address"
        val stableId = "oura-S12345678"
        val ouraDevices = linkedMapOf(
            transientId to PairedDeviceRow(
                id = transientId,
                brand = "Oura",
                model = "Oura Ring 4",
                nickname = null,
                sourceKind = SourceKind.oura.name,
                capabilities = "hr",
                status = DeviceStatus.active.name,
                addedAt = 100L,
                lastSeenAt = 100L,
                peripheralId = "11:22:33:44:55:66",
            ),
        )
        val ouraRegistry = fakeRegistry(ouraDevices)
        val ouraStorage = InMemoryIdentityStorage(
            saved = StartupDeviceIdentitySnapshot(
                activeDeviceId = transientId,
                whoopDerivedId = "my-whoop",
                sourceActiveId = transientId,
                generation = 1L,
                activeIsWhoop = false,
                activePeripheralId = "11:22:33:44:55:66",
            ),
        )
        val ouraIdentity = StartupDeviceIdentityCoordinator(ouraStorage, defaultDeviceId = "my-whoop")
        val ouraConnected = mutableListOf<String>()
        val ouraStopped = mutableListOf<String>()
        val ouraCoord = SourceCoordinator(
            context = null,
            registry = ouraRegistry,
            repository = null,
            liveSink = { _, _ -> },
            startWhoop = {},
            stopWhoop = {},
            scope = CoroutineScope(Dispatchers.Unconfined),
            migrateOuraInstallKey = { _, _ -> },
            onSerialIdentityAdopted = { performAdoption, reconcileIfCurrent ->
                ouraIdentity.applyAdoptedTransitionAndReconcile(
                    adoptOrResolve = {
                        performAdoption()?.let { adopted ->
                            StartupDeviceIdentityCoordinator.AdoptedIdentity(
                                activeDeviceId = adopted.activeDeviceId,
                                isWhoop = adopted.isWhoop,
                                peripheralId = adopted.peripheralId,
                            )
                        }
                    },
                    reconcileIfCurrent = reconcileIfCurrent,
                )
            },
            sourceFactory = { id, _ -> FakeLiveHrSource(id, ouraConnected, ouraStopped) },
        )

        SourceCoordinator::class.java
            .getDeclaredMethod("adoptOuraSerial", String::class.java, String::class.java)
            .apply { isAccessible = true }
            .invoke(ouraCoord, transientId, "S12345678")

        assertEquals(stableId, ouraRegistry.activeDeviceId())
        assertEquals(stableId, ouraIdentity.currentActiveDeviceId)
        assertEquals(stableId, ouraCoord.activeDeviceId.value)
        assertEquals(stableId, ouraStorage.saved?.activeDeviceId)
        assertEquals(false, ouraStorage.saved?.activeIsWhoop)
        assertEquals("my-whoop", ouraStorage.saved?.whoopDerivedId)
        assertEquals(stableId, ouraStorage.saved?.sourceActiveId)
        assertEquals("11:22:33:44:55:66", ouraStorage.saved?.activePeripheralId)
        assertTrue("Real Oura ring source must connect under adopted stable id", ouraConnected.contains("$stableId:11:22:33:44:55:66"))

        // Simulate process restart over persisted storage: must boot with adopted stable serial id!
        val restartedAfterOura = StartupDeviceIdentityCoordinator(ouraStorage, defaultDeviceId = "my-whoop")
        assertEquals(stableId, restartedAfterOura.currentActiveDeviceId)
        assertEquals("my-whoop", restartedAfterOura.whoopStartupDeviceId())
        assertEquals(false, restartedAfterOura.snapshot()?.activeIsWhoop)
    }

    @Test
    fun ouraAndWhoopSerialAdoptionSerializeWithCompetingSelectionNoSplitBrain() = runBlocking {
        // --- Barrier 1 (Codex Stage 4C exact interleaving): Oura adoption A -> S pauses RIGHT AFTER
        // registry.setActive(S) inside registry.all(), while competing setActiveDevice(B) fires. ---
        val transientOura = "oura-transient-address"
        val stableOura = "oura-S12345678"
        val competingB = "whoop-B"
        val promotedStableOura = AtomicBoolean(false)
        val pausedOuraOnce = AtomicBoolean(false)
        val ouraPausedAtAll = CountDownLatch(1)
        val releaseOuraAll = CountDownLatch(1)
        val setBEnteredBeforeRelease = AtomicBoolean(false)
        val ouraConnected1 = mutableListOf<String>()
        val ouraStopped1 = mutableListOf<String>()
        val whoopStarts1 = AtomicInteger(0)

        val devices1 = linkedMapOf(
            transientOura to ouraRow(transientOura, active = true, peripheralId = "11:22:33:44:55:66"),
            competingB to whoopRow(competingB, active = false, peripheralId = "BB:BB:BB:BB:BB:02"),
        )
        val registry1 = fakeRegistry(
            devices = devices1,
            onPromote = { id -> if (id == stableOura) promotedStableOura.set(true) },
            onPairedDevices = {
                if (promotedStableOura.get() && pausedOuraOnce.compareAndSet(false, true)) {
                    ouraPausedAtAll.countDown()
                    assertTrue(releaseOuraAll.await(5, TimeUnit.SECONDS))
                }
            },
        )
        val storage1 = InMemoryIdentityStorage(
            saved = StartupDeviceIdentitySnapshot(
                activeDeviceId = transientOura,
                whoopDerivedId = "my-whoop",
                sourceActiveId = transientOura,
                generation = 1L,
                activeIsWhoop = false,
                activePeripheralId = "11:22:33:44:55:66",
            ),
        )
        val identity1 = StartupDeviceIdentityCoordinator(storage1, defaultDeviceId = "my-whoop")
        val coord1 = SourceCoordinator(
            context = null,
            registry = registry1,
            repository = null,
            liveSink = { _, _ -> },
            startWhoop = { whoopStarts1.incrementAndGet() },
            stopWhoop = {},
            scope = CoroutineScope(ioDispatcher),
            migrateOuraInstallKey = { _, _ -> },
            onSerialIdentityAdopted = { performAdoption, reconcileIfCurrent ->
                identity1.applyAdoptedTransitionAndReconcile(
                    adoptOrResolve = {
                        performAdoption()?.let { adopted ->
                            StartupDeviceIdentityCoordinator.AdoptedIdentity(
                                activeDeviceId = adopted.activeDeviceId,
                                isWhoop = adopted.isWhoop,
                                peripheralId = adopted.peripheralId,
                            )
                        }
                    },
                    reconcileIfCurrent = reconcileIfCurrent,
                )
            },
            sourceFactory = { id, _ -> FakeLiveHrSource(id, ouraConnected1, ouraStopped1) },
        )
        assertTrue(coord1.reconcileActiveDevice(transientOura))
        assertEquals(transientOura, coord1.activeDeviceId.value)

        val adoptJob1 = launch(ioDispatcher) {
            assertTrue(coord1.adoptOuraSerialSuspending(transientOura, stableOura))
        }
        assertTrue("Oura adoption must reach registry.all() after registry.setActive(S)", ouraPausedAtAll.await(5, TimeUnit.SECONDS))

        val setBJob1 = launch(mainDispatcher) {
            assertTrue(
                identity1.applyAuthoritativeActiveAndReconcile(
                    newActiveId = competingB,
                    beforeReconcile = {
                        if (releaseOuraAll.count > 0L) setBEnteredBeforeRelease.set(true)
                        registry1.setActive(competingB)
                    },
                    resolveMetadata = {
                        val r = registry1.all().firstOrNull { it.id == competingB }
                        r?.let { SourceIdentity.isWhoop(it) } to r?.peripheralId
                    },
                    reconcile = { id -> coord1.reconcileActiveDevice(id) },
                ),
            )
        }
        awaitExecutorDrained(mainExecutor)
        assertFalse(
            "Competing setActiveDevice(B) must serialize behind Oura adoption inside transitionMutex",
            setBEnteredBeforeRelease.get(),
        )

        releaseOuraAll.countDown()
        adoptJob1.join()
        setBJob1.join()

        assertFalse(setBEnteredBeforeRelease.get())
        assertEquals(competingB, registry1.activeDeviceId())
        assertEquals(competingB, identity1.currentActiveDeviceId)
        assertEquals(competingB, storage1.saved?.activeDeviceId)
        assertEquals(true, storage1.saved?.activeIsWhoop)
        assertEquals("BB:BB:BB:BB:BB:02", storage1.saved?.activePeripheralId)
        assertEquals(competingB, coord1.activeDeviceId.value)
        assertTrue("Adopted Oura ring source must be stopped once B takes over", ouraStopped1.contains(stableOura))
        assertTrue("WHOOP must restart when switching back from Oura to B", whoopStarts1.get() >= 1)

        // --- Barrier 2 (Reverse Oura race): Competing setActiveDevice(B) holds transitionMutex first,
        // while Oura adoption A -> S arrives concurrently. Delayed adoption MUST re-check active and abort. ---
        val devices2 = linkedMapOf(
            transientOura to ouraRow(transientOura, active = true, peripheralId = "11:22:33:44:55:66"),
            competingB to whoopRow(competingB, active = false, peripheralId = "BB:BB:BB:BB:BB:02"),
        )
        val registry2 = fakeRegistry(devices2)
        val storage2 = InMemoryIdentityStorage(
            saved = StartupDeviceIdentitySnapshot(
                activeDeviceId = transientOura,
                whoopDerivedId = "my-whoop",
                sourceActiveId = transientOura,
                generation = 1L,
                activeIsWhoop = false,
                activePeripheralId = "11:22:33:44:55:66",
            ),
        )
        val identity2 = StartupDeviceIdentityCoordinator(storage2, defaultDeviceId = "my-whoop")
        val coord2 = SourceCoordinator(
            context = null,
            registry = registry2,
            repository = null,
            liveSink = { _, _ -> },
            startWhoop = {},
            stopWhoop = {},
            scope = CoroutineScope(ioDispatcher),
            migrateOuraInstallKey = { _, _ -> },
            onSerialIdentityAdopted = { performAdoption, reconcileIfCurrent ->
                identity2.applyAdoptedTransitionAndReconcile(
                    adoptOrResolve = {
                        performAdoption()?.let { adopted ->
                            StartupDeviceIdentityCoordinator.AdoptedIdentity(
                                activeDeviceId = adopted.activeDeviceId,
                                isWhoop = adopted.isWhoop,
                                peripheralId = adopted.peripheralId,
                            )
                        }
                    },
                    reconcileIfCurrent = reconcileIfCurrent,
                )
            },
            sourceFactory = { id, _ -> FakeLiveHrSource(id) },
        )
        assertTrue(coord2.reconcileActiveDevice(transientOura))

        val setBAtBarrier2 = CompletableDeferred<Unit>()
        val releaseSetB2 = CompletableDeferred<Unit>()
        val adoptResult2 = AtomicBoolean(true)

        val setBJob2 = launch(mainDispatcher) {
            assertTrue(
                identity2.applyAuthoritativeActiveAndReconcile(
                    newActiveId = competingB,
                    beforeReconcile = {
                        registry2.setActive(competingB)
                        setBAtBarrier2.complete(Unit)
                        releaseSetB2.await()
                    },
                    resolveMetadata = { true to "BB:BB:BB:BB:BB:02" },
                    reconcile = { id -> coord2.reconcileActiveDevice(id) },
                ),
            )
        }
        setBAtBarrier2.await()

        val adoptJob2 = launch(ioDispatcher) {
            adoptResult2.set(coord2.adoptOuraSerialSuspending(transientOura, stableOura))
        }
        awaitExecutorDrained(ioExecutor)
        releaseSetB2.complete(Unit)
        setBJob2.join()
        adoptJob2.join()

        assertFalse("Delayed Oura adoption must abort when registry already moved to B", adoptResult2.get())
        assertTrue("Transient Oura row must not be re-keyed after B won", devices2.containsKey(transientOura))
        assertFalse("Aborted stable Oura row must not be created", devices2.containsKey(stableOura))
        assertEquals(competingB, registry2.activeDeviceId())
        assertEquals(competingB, identity2.currentActiveDeviceId)
        assertEquals(competingB, storage2.saved?.activeDeviceId)
        assertEquals(competingB, coord2.activeDeviceId.value)

        // --- Barrier 3 (WHOOP serial adoption vs competing selection B, both interleavings + restart) ---
        val transientWhoop = "whoop-AA11BB22CC33"
        val stableWhoop = "whoop-5AG12345678"
        val promotedStableWhoop = AtomicBoolean(false)
        val pausedWhoopOnce = AtomicBoolean(false)
        val whoopPausedAtAll = CountDownLatch(1)
        val releaseWhoopAll = CountDownLatch(1)
        val setBEnteredWhoopEarly = AtomicBoolean(false)
        val followActiveEvents = mutableListOf<String>()

        val devices3 = linkedMapOf(
            transientWhoop to whoopRow(transientWhoop, active = true, peripheralId = "AA:11:BB:22:CC:33"),
            competingB to whoopRow(competingB, active = false, peripheralId = "BB:BB:BB:BB:BB:02"),
        )
        val registry3 = fakeRegistry(
            devices = devices3,
            onPromote = { id -> if (id == stableWhoop) promotedStableWhoop.set(true) },
            onPairedDevices = {
                if (promotedStableWhoop.get() && pausedWhoopOnce.compareAndSet(false, true)) {
                    whoopPausedAtAll.countDown()
                    assertTrue(releaseWhoopAll.await(5, TimeUnit.SECONDS))
                }
            },
        )
        val storage3 = InMemoryIdentityStorage(
            saved = StartupDeviceIdentitySnapshot(
                activeDeviceId = transientWhoop,
                whoopDerivedId = transientWhoop,
                sourceActiveId = transientWhoop,
                generation = 1L,
                activeIsWhoop = true,
                activePeripheralId = "AA:11:BB:22:CC:33",
            ),
        )
        val identity3 = StartupDeviceIdentityCoordinator(storage3, defaultDeviceId = "my-whoop")
        val coord3 = SourceCoordinator(
            context = null,
            registry = registry3,
            repository = null,
            liveSink = { _, _ -> },
            startWhoop = {},
            stopWhoop = {},
            scope = CoroutineScope(ioDispatcher),
        )
        assertTrue(coord3.reconcileActiveDevice(transientWhoop))

        // 3a: WHOOP adoption pauses after registry.setActive(stableWhoop) inside registry.all() while B competes
        val whoopAdoptJob = launch(ioDispatcher) {
            assertTrue(
                identity3.adoptWhoopSerialAndReconcile(
                    newId = stableWhoop,
                    registry = registry3,
                    expectedFromId = transientWhoop,
                    originPeripheralAddress = "AA:11:BB:22:CC:33",
                    reconcileIfCurrent = { id, isCurrent -> coord3.reconcileActiveDeviceIfCurrent(id, isCurrent) },
                    onFollowActive = { id -> synchronized(followActiveEvents) { followActiveEvents.add(id) } },
                ),
            )
        }
        assertTrue("WHOOP adoption must pause at registry.all() after setActive", whoopPausedAtAll.await(5, TimeUnit.SECONDS))

        val setBJob3 = launch(mainDispatcher) {
            assertTrue(
                identity3.applyAuthoritativeActiveAndReconcile(
                    newActiveId = competingB,
                    beforeReconcile = {
                        if (releaseWhoopAll.count > 0L) setBEnteredWhoopEarly.set(true)
                        registry3.setActive(competingB)
                    },
                    resolveMetadata = {
                        val r = registry3.all().firstOrNull { it.id == competingB }
                        r?.let { SourceIdentity.isWhoop(it) } to r?.peripheralId
                    },
                    reconcile = { id ->
                        coord3.reconcileActiveDevice(id).also { ok ->
                            if (ok) synchronized(followActiveEvents) { followActiveEvents.add(id) }
                        }
                    },
                ),
            )
        }
        awaitExecutorDrained(mainExecutor)
        assertFalse(
            "Competing setActiveDevice(B) must wait behind WHOOP adoption's transitionMutex",
            setBEnteredWhoopEarly.get(),
        )

        releaseWhoopAll.countDown()
        whoopAdoptJob.join()
        setBJob3.join()

        assertFalse(setBEnteredWhoopEarly.get())
        assertEquals(competingB, registry3.activeDeviceId())
        assertEquals(competingB, identity3.currentActiveDeviceId)
        assertEquals(competingB, storage3.saved?.activeDeviceId)
        assertEquals(competingB, coord3.activeDeviceId.value)
        assertEquals(listOf(stableWhoop, competingB), followActiveEvents)

        // 3b: Delayed WHOOP adoption whose expectedFromId no longer matches active B must abort cleanly
        val staleWhoopAdopted = identity3.adoptWhoopSerialAndReconcile(
            newId = "whoop-5AG99999999",
            registry = registry3,
            expectedFromId = transientWhoop,
            reconcileIfCurrent = { id, isCurrent -> coord3.reconcileActiveDeviceIfCurrent(id, isCurrent) },
            onFollowActive = { id -> synchronized(followActiveEvents) { followActiveEvents.add(id) } },
        )
        assertFalse("Delayed WHOOP adoption must abort when competing B is active", staleWhoopAdopted)
        assertEquals(competingB, registry3.activeDeviceId())
        assertEquals(competingB, identity3.currentActiveDeviceId)
        assertEquals(competingB, storage3.saved?.activeDeviceId)
        assertEquals(competingB, coord3.activeDeviceId.value)

        // 3c: Uncontested WHOOP adoption converges all stores and survives simulated cold restart
        val devices4 = linkedMapOf(
            transientWhoop to whoopRow(transientWhoop, active = true, peripheralId = "AA:11:BB:22:CC:33"),
        )
        val registry4 = fakeRegistry(devices4)
        val storage4 = InMemoryIdentityStorage()
        val identity4 = StartupDeviceIdentityCoordinator(storage4, defaultDeviceId = "my-whoop")
        val coord4 = SourceCoordinator(
            context = null,
            registry = registry4,
            repository = null,
            liveSink = { _, _ -> },
            startWhoop = {},
            stopWhoop = {},
            scope = CoroutineScope(ioDispatcher),
        )
        val followed4 = AtomicReference<String?>(null)
        assertTrue(
            identity4.adoptWhoopSerialAndReconcile(
                newId = stableWhoop,
                registry = registry4,
                expectedFromId = transientWhoop,
                originPeripheralAddress = "AA:11:BB:22:CC:33",
                reconcileIfCurrent = { id, isCurrent -> coord4.reconcileActiveDeviceIfCurrent(id, isCurrent) },
                onFollowActive = { followed4.set(it) },
            ),
        )
        assertEquals(stableWhoop, registry4.activeDeviceId())
        assertEquals(stableWhoop, identity4.currentActiveDeviceId)
        assertEquals(stableWhoop, coord4.activeDeviceId.value)
        assertEquals(stableWhoop, followed4.get())
        assertEquals(stableWhoop, storage4.saved?.activeDeviceId)
        assertEquals(true, storage4.saved?.activeIsWhoop)
        assertEquals("AA:11:BB:22:CC:33", storage4.saved?.activePeripheralId)

        val restartedAfterWhoop = StartupDeviceIdentityCoordinator(storage4, defaultDeviceId = "my-whoop")
        assertEquals(stableWhoop, restartedAfterWhoop.currentActiveDeviceId)
        assertEquals(stableWhoop, restartedAfterWhoop.whoopStartupDeviceId())
        assertEquals("AA:11:BB:22:CC:33", restartedAfterWhoop.snapshot()?.activePeripheralId)
    }

    @Test
    fun whoopAdoptionRequiresBothOriginFields() = runBlocking {
        val id = "whoop-AA:11:BB:22:CC:33"
        val address = "AA:11:BB:22:CC:33"
        val registry = fakeRegistry(mutableMapOf(id to whoopRow(id, active = true, peripheralId = address)))
        val identity = StartupDeviceIdentityCoordinator(InMemoryIdentityStorage())
        for ((from, peripheral) in listOf(null to address, " " to address, id to null, id to " ")) {
            assertFalse(identity.adoptWhoopSerialAndReconcile(
                newId = "whoop-5AG12345678",
                registry = registry,
                expectedFromId = from,
                originPeripheralAddress = peripheral,
                reconcileIfCurrent = { _, _ -> error("unverified origin must not reconcile") },
            ))
            assertEquals(id, registry.activeDeviceId())
        }
    }

    private fun fakeImageBitmap(): ImageBitmap =
        Proxy.newProxyInstance(
            ImageBitmap::class.java.classLoader,
            arrayOf(ImageBitmap::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getWidth", "getHeight" -> 16
                "toString" -> "FakeImageBitmap"
                "hashCode" -> 1
                "equals" -> false
                else -> null
            }
        } as ImageBitmap

    @Test
    fun profileAvatarStoreRejectsStaleAsyncDecodeAfterClearOrReplace() = runBlocking {
        ProfileAvatarStore.resetForTest()
        val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
        try {
            val decodeStarted = CompletableDeferred<Unit>()
            val releaseDecode = CompletableDeferred<Unit>()
            val staleBmp = fakeImageBitmap()

            val job = ProfileAvatarStore.loadAsyncInternal(
                scope = scope,
                ioDispatcher = ioDispatcher,
                mainDispatcher = mainDispatcher,
                hasPersistedAvatar = true,
            ) {
                decodeStarted.complete(Unit)
                releaseDecode.await()
                staleBmp
            }
            decodeStarted.await()

            // Simulate user clearing/replacing avatar while startup decode is still in flight
            ProfileAvatarStore.nextGenerationAndCancelPendingLoad()
            releaseDecode.complete(Unit)
            job?.join()

            assertNull("Stale avatar decode MUST NOT publish after generation advanced", ProfileAvatarStore.bitmap)
        } finally {
            scope.cancel()
            ProfileAvatarStore.resetForTest()
        }
    }

    @Test
    fun backgroundImageStoreRejectsStaleDecodeAndSerializesGcAgainstConcurrentPick() = runBlocking {
        BackgroundImageStore.resetForTest()
        val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
        val tempDir = Files.createTempDirectory("w62_bg_gc_").toFile()
        try {
            // 1. Stale async decode must NOT overwrite recents/bitmap after clear/replace
            val decodeStarted = CompletableDeferred<Unit>()
            val releaseDecode = CompletableDeferred<Unit>()
            val committedCount = AtomicReference(0)
            val job = BackgroundImageStore.loadAsyncInternal(
                scope = scope,
                ioDispatcher = ioDispatcher,
                mainDispatcher = mainDispatcher,
                hasStoredBackground = true,
                decodePayload = {
                    decodeStarted.complete(Unit)
                    releaseDecode.await()
                    BackgroundImageStore.DecodedBackgroundPayload(
                        recents = listOf(BackgroundImageStore.Recent("bg-old.jpg", BackgroundFillMode.FILL)),
                        bitmap = fakeImageBitmap(),
                        thumbnails = listOf(fakeImageBitmap()),
                    )
                },
                onCommitted = { committedCount.set(committedCount.get() + 1) },
            )
            decodeStarted.await()
            BackgroundImageStore.nextGenerationAndCancelPendingLoad()
            releaseDecode.complete(Unit)
            job?.join()

            assertTrue("Stale background decode must not overwrite recents", BackgroundImageStore.recents.isEmpty())
            assertNull("Stale background decode must not overwrite bitmap", BackgroundImageStore.bitmap)
            assertEquals(0, committedCount.get())

            // 2. Serialized GC rechecks live persisted recents right before deleting -> concurrent pick survives!
            val keepOld = File(tempDir, "bg-old.jpg").apply { writeText("old") }
            val newlyPicked = File(tempDir, "bg-new-pick.jpg").apply { writeText("new") }
            val orphan = File(tempDir, "bg-orphan.jpg").apply { writeText("orphan") }
            val unrelated = File(tempDir, "other.txt").apply { writeText("keep") }

            val liveGen = BackgroundImageStore.currentGeneration()
            val deleted = BackgroundImageStore.gcOrphanFilesLocked(
                filesDir = tempDir,
                snapshotKeptIds = setOf("bg-old.jpg"), // older snapshot did NOT know about bg-new-pick.jpg!
                persistedRecentsRaw = { "bg-new-pick.jpg,fill;bg-old.jpg,fit" }, // live persisted snapshot DOES!
                expectedGeneration = liveGen,
            )
            assertEquals(listOf("bg-orphan.jpg"), deleted)
            assertTrue("Old kept background must survive", keepOld.exists())
            assertTrue("Concurrently picked background must NEVER be deleted by GC", newlyPicked.exists())
            assertFalse("True orphan must be deleted", orphan.exists())
            assertTrue("Non-background file must never be touched", unrelated.exists())

            // 3. Stale-generation GC aborts immediately without deleting anything
            val orphan2 = File(tempDir, "bg-orphan-2.jpg").apply { writeText("orphan2") }
            val staleDeleted = BackgroundImageStore.gcOrphanFilesLocked(
                filesDir = tempDir,
                snapshotKeptIds = emptySet(),
                persistedRecentsRaw = { "" },
                expectedGeneration = liveGen - 1L,
            )
            assertTrue(staleDeleted.isEmpty())
            assertTrue("Stale-generation GC must not delete files", orphan2.exists())
        } finally {
            scope.cancel()
            tempDir.deleteRecursively()
            BackgroundImageStore.resetForTest()
        }
    }

    @Test
    fun profileAvatarClearRightBeforeCommitSurvivesOnAsyncLoadAndDirectSet() = runBlocking {
        ProfileAvatarStore.resetForTest()
        val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
        try {
            // 1. Async startup load pauses right before final commit lock; clear() runs on Main -> clear survives!
            val reachedBeforeCommit = CompletableDeferred<Unit>()
            val releaseCommit = CompletableDeferred<Unit>()
            val hasAvatarPref = AtomicBoolean(true)
            val staleBmp = fakeImageBitmap()

            val job = ProfileAvatarStore.loadAsyncInternal(
                scope = scope,
                ioDispatcher = ioDispatcher,
                mainDispatcher = mainDispatcher,
                hasPersistedAvatar = true,
                onBeforeCommit = {
                    reachedBeforeCommit.complete(Unit)
                    runBlocking { releaseCommit.await() }
                },
            ) {
                staleBmp
            }

            reachedBeforeCommit.await()
            ProfileAvatarStore.clearAvatarInternal(
                clearPrefs = { hasAvatarPref.set(false) },
            )
            releaseCommit.complete(Unit)
            job?.join()

            assertNull("Cleared avatar must survive async decode paused right before commit", ProfileAvatarStore.bitmap)
            assertFalse("Cleared avatar pref must remain false", hasAvatarPref.get())

            // 2. setAvatarFromUri commit pauses right before avatarLock; clear() runs -> stale pick aborted!
            val setGen = ProfileAvatarStore.nextGenerationAndCancelPendingLoad()
            val setAtBarrier = CountDownLatch(1)
            val releaseSet = CountDownLatch(1)
            val wroteFile = AtomicBoolean(false)
            val wrotePrefs = AtomicBoolean(false)
            val aborted = AtomicBoolean(false)
            val setResult = AtomicBoolean(true)

            val setThread = Thread({
                setResult.set(
                    ProfileAvatarStore.commitAvatarBitmap(
                        expectedGeneration = setGen,
                        writeFile = { wroteFile.set(true); true },
                        writePrefs = { wrotePrefs.set(true); hasAvatarPref.set(true) },
                        toImageBitmap = { staleBmp },
                        onAborted = { aborted.set(true) },
                        onBeforeLock = {
                            setAtBarrier.countDown()
                            assertTrue(releaseSet.await(5, TimeUnit.SECONDS))
                        },
                    ),
                )
            }, "w62-n3-avatar-set")
            setThread.start()
            assertTrue(setAtBarrier.await(5, TimeUnit.SECONDS))

            ProfileAvatarStore.clearAvatarInternal(
                clearPrefs = { hasAvatarPref.set(false) },
            )
            releaseSet.countDown()
            setThread.join(5_000)
            assertFalse(setThread.isAlive)

            assertFalse("Stale setAvatarFromUri commit must fail after clear()", setResult.get())
            assertTrue("Aborted bitmap must be recycled/cleaned up", aborted.get())
            assertFalse("Stale pick must not write file after clear()", wroteFile.get())
            assertFalse("Stale pick must not write prefs after clear()", wrotePrefs.get())
            assertNull("Cleared avatar must remain null", ProfileAvatarStore.bitmap)
            assertFalse(hasAvatarPref.get())
        } finally {
            scope.cancel()
            ProfileAvatarStore.resetForTest()
        }
    }

    @Test
    fun backgroundImageClearRightBeforeCommitSurvives() = runBlocking {
        BackgroundImageStore.resetForTest()
        val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
        try {
            val reachedBeforeCommit = CompletableDeferred<Unit>()
            val releaseCommit = CompletableDeferred<Unit>()
            val persistedPresent = AtomicBoolean(true)
            val committedCount = AtomicInteger(0)

            val job = BackgroundImageStore.loadAsyncInternal(
                scope = scope,
                ioDispatcher = ioDispatcher,
                mainDispatcher = mainDispatcher,
                hasStoredBackground = true,
                decodePayload = {
                    BackgroundImageStore.DecodedBackgroundPayload(
                        recents = listOf(BackgroundImageStore.Recent("bg-stale.jpg", BackgroundFillMode.FILL)),
                        bitmap = fakeImageBitmap(),
                        thumbnails = listOf(fakeImageBitmap()),
                    )
                },
                onCommitted = {
                    committedCount.incrementAndGet()
                    persistedPresent.set(true)
                },
                onBeforeCommit = {
                    reachedBeforeCommit.complete(Unit)
                    runBlocking { releaseCommit.await() }
                },
            )

            reachedBeforeCommit.await()
            BackgroundImageStore.clearImageInternal(
                persistState = { persistedPresent.set(false) },
            )
            releaseCommit.complete(Unit)
            job?.join()

            assertTrue("Cleared recents must survive async decode paused right before commit", BackgroundImageStore.recents.isEmpty())
            assertNull("Cleared bitmap must survive async decode paused right before commit", BackgroundImageStore.bitmap)
            assertTrue("Cleared thumbnails must survive", BackgroundImageStore.thumbnails.isEmpty())
            assertEquals("Stale async commit callback must not run after clear()", 0, committedCount.get())
            assertFalse("Cleared prefs state must survive", persistedPresent.get())
        } finally {
            scope.cancel()
            BackgroundImageStore.resetForTest()
        }
    }
}

internal fun fakeRegistry(
    devices: MutableMap<String, PairedDeviceRow>,
    onPromote: (String) -> Unit = {},
    onPairedDevices: () -> Unit = {},
): DeviceRegistry {
    val dao = Proxy.newProxyInstance(
        DeviceRegistryDao::class.java.classLoader,
        arrayOf(DeviceRegistryDao::class.java),
    ) { _, method, args ->
        when (method.name) {
            "pairedDevices" -> {
                onPairedDevices()
                synchronized(devices) { devices.values.sortedBy { it.addedAt } }
            }
            "activeDeviceId" -> synchronized(devices) {
                devices.values.firstOrNull { it.status == DeviceStatus.active.name }?.id
            }
            "pairedDevice" -> synchronized(devices) { devices[args[0] as String] }
            "upsertPairedDevice" -> synchronized(devices) {
                val row = args[0] as PairedDeviceRow
                devices[row.id] = row
                Unit
            }
            "demoteActive" -> synchronized(devices) {
                for ((id, row) in devices.toList()) {
                    if (row.status == DeviceStatus.active.name) {
                        devices[id] = row.copy(status = DeviceStatus.paired.name)
                    }
                }
                Unit
            }
            "promote" -> {
                val id = args[0] as String
                val now = args[1] as Long
                synchronized(devices) {
                    devices[id]?.let { devices[id] = it.copy(status = DeviceStatus.active.name, lastSeenAt = now) }
                }
                onPromote(id)
                Unit
            }
            "deletePairedDeviceRow" -> synchronized(devices) {
                devices.remove(args[0] as String)
                Unit
            }
            else -> Unit
        }
    } as DeviceRegistryDao
    return DeviceRegistry(
        dao,
        object : DeviceRegistry.Transactor {
            override suspend fun <R> run(block: suspend () -> R): R = block()
        },
    )
}

internal fun whoopRow(id: String, active: Boolean, peripheralId: String? = null) = PairedDeviceRow(
    id = id,
    brand = "WHOOP",
    model = "WHOOP",
    nickname = null,
    sourceKind = SourceKind.liveBLE.name,
    capabilities = "hr",
    status = if (active) DeviceStatus.active.name else DeviceStatus.paired.name,
    addedAt = 100L,
    lastSeenAt = 100L,
    peripheralId = peripheralId,
)
