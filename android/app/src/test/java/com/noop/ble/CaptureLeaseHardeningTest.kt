package com.noop.ble

import android.app.Application
import android.content.SharedPreferences
import com.noop.core.CoreRuntime
import com.noop.core.StrapNativeSession
import kotlin.concurrent.thread
import android.os.Looper
import com.noop.data.mg.ClaspEcgArchive
import com.noop.data.mg.MgWaveIndexStore
import com.noop.mgcore.CapturePhase
import com.noop.mgcore.CaptureTransferLease
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Before
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class CaptureLeaseHardeningTest {
    private val app = RuntimeEnvironment.getApplication()
    private val scope = MainScope()
    private val lease = CaptureTransferLease()
    private val index = MgWaveIndexStore(app)
    private val backing = EcgCaptureStopLatch.InMemoryBacking()
    private var latch = EcgCaptureStopLatch(backing)
    @Volatile private var selected = "A"
    private var link = 1
    private var secure = true
    private var starts = 0
    private var stops = 0
    private val main = shadowOf(Looper.getMainLooper())

    private val mainDispatcher = kotlinx.coroutines.Dispatchers.Main.immediate

    private fun controller(open: () -> Unit = {}) = ClaspEcgController(
        app, scope, { selected }, { link }, { latch }, lease, { false }, { secure },
        { starts++ }, { stops++ }, ClaspEcgArchive(app, index, openCore = open), bleDispatcher = mainDispatcher,
    )

    @Before fun selectFixture() { StrapNativeSession.followActive(selected) {} }

    @After fun cancelScope() {
        scope.cancel()
        main.idle()
        CoreRuntime.resetScopeForTest()
    }

    private fun await(predicate: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
        while (!predicate() && System.nanoTime() < end) { main.idle(); Thread.sleep(5) }
        assertTrue(predicate())
    }

    private fun imuController(prefs: PuffinExperiment) = ImuSessionController(
        app, scope, index, prefs, lease, { selected }, { link }, { true }, { true }, { true },
        { 80 }, {}, { _, _ -> }, { _, action -> action() }, bleDispatcher = mainDispatcher,
    ) { _, _, _, _ -> true }

    @Test fun verifiedAliasKeepsBothImuMarkerFormatsAndTheOriginalLeaseTicket() {
        val prefs = PuffinExperiment.from(app)
        for (suffix in listOf("", "#dc9b4b70-9461-49ab-b042-08d5c90e63fe")) {
            selected = "my-whoop"
            lease.selectDevice(selected)
            assertTrue(prefs.persistImuOwner(selected + suffix))
            val imu = imuController(prefs)
            val ticket = imu.ownerToken
            assertNotNull(ticket)
            val migration = java.util.concurrent.FutureTask {
                kotlinx.coroutines.runBlocking { imu.migrateVerifiedIdentity("my-whoop", "canonical") }
            }
            Thread(migration).start()
            await { migration.isDone }
            assertTrue(migration.get())
            lease.migrateOwner(selected, "canonical")
            selected = "canonical"
            imu.onDeviceSelected(selected)
            assertEquals("canonical" + suffix, prefs.imuStopOwner)
            assertEquals(selected, imu.pendingOwner)
            assertEquals(ticket, imu.ownerToken)
            selected = "other"
            imu.onDeviceSelected(selected)
            assertNull(imu.pendingOwner)
        }
    }

    @Test fun publishedSelectionDuringFinalEligibilityRejectsStagedStart() {
        StrapNativeSession.followActive("A") { selected = "A" }
        val claimCommitted = CountDownLatch(1)
        val checking = CountDownLatch(1)
        val published = CountDownLatch(1)
        val submissions = mutableListOf<String>()
        val commits = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
        val prefs = observedPrefs(commits)
        val disk = EcgCaptureStopLatch.SharedPrefsBacking { prefs }
        latch = EcgCaptureStopLatch(object : EcgCaptureStopLatch.Backing by disk {
            override fun writeLifecycle(deviceId: String, state: EcgCaptureLifecycleState, unsentEntry: String?): Boolean {
                val result = disk.writeLifecycle(deviceId, state, unsentEntry)
                if (result && state == EcgCaptureLifecycleState.RUNNING && unsentEntry == null) claimCommitted.countDown()
                return result
            }
        })
        val publisher = thread {
            if (checking.await(8, TimeUnit.SECONDS)) {
                StrapNativeSession.followActive("B") { selected = "B" }
                published.countDown()
            }
        }
        val controller = ClaspEcgController(app, scope, { selected }, { link }, { latch }, lease, { false }, {
            if (claimCommitted.count == 0L) {
                checking.countDown()
                assertTrue("Eligibility must allow concurrent selection publication", published.await(5, TimeUnit.SECONDS))
            }
            secure
        }, ClaspStartSender({ secure }) { submissions += selected; true }, {}, ClaspEcgArchive(app, index, openCore = {}), bleDispatcher = mainDispatcher)
        try {
            controller.start()
            await { published.count == 0L && (submissions.isNotEmpty() || lease.owner == null) }
            val states = listOf("A", "B").map { disk.readLifecycle(it) }
            assertTrue(commits.isNotEmpty())
            assertEquals(0, commits.count { it })
            assertEquals("submitted=$submissions, durable=$states", emptyList<String>(), submissions)
            assertEquals(listOf(EcgCaptureLifecycleState.IDLE, EcgCaptureLifecycleState.IDLE), states)
        } finally {
            checking.countDown()
            publisher.join(5000)
        }
    }

    @Test fun finalHandoffRequiresCurrentBondAfterPreflight() {
        var bondReads = 0
        val sender = ClaspStartSender(bondedNow = { bondReads++; false }) { starts++; true }
        val controller = ClaspEcgController(app, scope, { selected }, { link }, { latch }, lease, { false }, { true },
            sender, {}, ClaspEcgArchive(app, index, openCore = {}), bleDispatcher = mainDispatcher)
        controller.start()
        await { bondReads > 0 && lease.owner == null }
        assertEquals(0, starts)
        assertEquals(EcgCaptureLifecycleState.IDLE, backing.readLifecycle(selected))
    }

    @Test fun uncertainPartialSubmissionKeepsOriginalStopEvidence() {
        val sender = ClaspStartSender({ secure }) { handoff ->
            assertEquals("A", handoff.ownerDeviceId)
            starts++
            throw IllegalStateException("Synthetic partial submission")
        }
        val controller = ClaspEcgController(app, scope, { selected }, { link }, { latch }, lease, { false }, { secure },
            sender, { stops++ }, ClaspEcgArchive(app, index, openCore = {}), bleDispatcher = mainDispatcher)
        controller.start()
        await { stops == 1 }
        assertEquals(1, starts)
        assertTrue(lease.holdsEcg("A"))
        assertEquals(EcgCaptureLifecycleState.STOP_PENDING, backing.readLifecycle("A"))
    }

    @Test fun ownerBoundHandoffRejectsPublicationAfterAcceptance() {
        StrapNativeSession.followActive("A") { selected = "A" }
        val epochA = StrapNativeSession.activeSelection
        var received: ClaspStartDispatch? = null
        val sender = ClaspStartSender({ secure }) { handoff ->
            received = handoff
            assertSame(epochA, handoff.selectionEpoch)
            assertEquals("A", handoff.ownerDeviceId)
            assertEquals(link, handoff.linkGeneration)
            assertTrue(lease.holdsEcg("A", handoff.leaseTicket))
            val published = CountDownLatch(1)
            val publisher = thread {
                StrapNativeSession.followActive("B") { selected = "B" }
                if (latch.stateFor("A") == EcgCaptureLifecycleState.RUNNING) published.countDown()
            }
            assertTrue("Transport holds neither selection nor latch monitor", published.await(5, TimeUnit.SECONDS))
            publisher.join()
            assertFalse(latch.migrateVerifiedIdentity("A", "canonical"))
            handoff.matches(selected, link).also { if (it) starts++ }
        }
        val controller = ClaspEcgController(app, scope, { selected }, { link }, { latch }, lease, { false }, { secure },
            sender, {}, ClaspEcgArchive(app, index, openCore = {}), bleDispatcher = mainDispatcher)
        controller.start()
        await { received != null && lease.owner == null }
        assertEquals(0, starts)
        assertEquals(EcgCaptureLifecycleState.IDLE, backing.readLifecycle("A"))
        assertEquals(EcgCaptureLifecycleState.IDLE, backing.readLifecycle("B"))
        StrapNativeSession.followActive("A") { selected = "A" }
        assertFalse("Returning to A has a new epoch", received!!.matches(selected, link))
    }

    private fun observedPrefs(commits: MutableList<Boolean>): SharedPreferences {
        val prefs = app.getSharedPreferences("fixture-start-thread", Application.MODE_PRIVATE)
        return object : SharedPreferences by prefs {
            override fun edit(): SharedPreferences.Editor {
                val delegate = prefs.edit()
                return object : SharedPreferences.Editor by delegate {
                    override fun putString(key: String?, value: String?) = apply { delegate.putString(key, value) }
                    override fun putBoolean(key: String?, value: Boolean) = apply { delegate.putBoolean(key, value) }
                    override fun commit(): Boolean {
                        commits += Looper.myLooper() === Looper.getMainLooper()
                        return delegate.commit()
                    }
                }
            }
        }
    }

    @Test fun round4ExplicitStartCommitsOnlyOffTheMainLooper() {
        val commits = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
        val observed = observedPrefs(commits)
        latch = EcgCaptureStopLatch(EcgCaptureStopLatch.SharedPrefsBacking { observed })
        controller().start()
        await { starts == 1 }
        assertTrue(latch.mayBeRunning("A"))
        assertTrue("Observed a durable start", commits.isNotEmpty())
        assertEquals("Main-looper preferences commits", 0, commits.count { it })
    }

    @Test fun round4WithdrawnEligibilityDuringDispatchCommitRollsBackWithoutSending() {
        val claimWritten = CountDownLatch(1)
        val rollbackAttempted = CountDownLatch(1)
        val allowRollback = java.util.concurrent.atomic.AtomicBoolean(false)
        latch = EcgCaptureStopLatch(object : EcgCaptureStopLatch.Backing by backing {
            override fun writeLifecycle(deviceId: String, state: EcgCaptureLifecycleState, unsentEntry: String?): Boolean {
                if (state == EcgCaptureLifecycleState.IDLE && !allowRollback.get()) {
                    rollbackAttempted.countDown()
                    return false
                }
                val committed = backing.writeLifecycle(deviceId, state, unsentEntry)
                if (committed && state == EcgCaptureLifecycleState.RUNNING && unsentEntry == null) {
                    secure = false
                    claimWritten.countDown()
                }
                return committed
            }
        })
        controller().start()
        await { claimWritten.count == 0L && (starts > 0 || rollbackAttempted.count == 0L) }
        assertEquals("Bond withdrawn before submission", 0, starts)
        assertEquals(EcgCaptureLifecycleState.IDLE, EcgCaptureStopLatch(backing).stateFor("A"))
        allowRollback.set(true)
        await {
            main.idleFor(Duration.ofMillis(250))
            lease.owner == null
        }
        assertEquals(EcgCaptureLifecycleState.IDLE, backing.readLifecycle("A"))
    }

    @Test fun round4FailedCanonicalCopyKeepsSupersedingStopOnReopen() {
        val store = object : EcgCaptureStopLatch.Backing by backing {
            override fun writeLifecycle(deviceId: String, state: EcgCaptureLifecycleState, unsentEntry: String?) =
                deviceId != "canonical" && backing.writeLifecycle(deviceId, state, unsentEntry)
        }
        latch = EcgCaptureStopLatch(store)
        assertTrue(latch.prepareStart("A", "entry") { true })
        backing.failWrites = true
        latch.onStopRequested("A", link)
        backing.failWrites = false
        assertFalse(latch.migrateVerifiedIdentity("A", "canonical"))
        val reopened = EcgCaptureStopLatch(backing)
        assertEquals(EcgCaptureLifecycleState.STOP_PENDING, reopened.stateFor("A"))
        assertEquals(EcgCaptureLifecycleState.IDLE, reopened.stateFor("canonical"))
        assertTrue(reopened.migrateVerifiedIdentity("A", "canonical"))
        assertEquals(EcgCaptureLifecycleState.STOP_PENDING, reopened.stateFor("canonical"))
        assertEquals(EcgCaptureLifecycleState.IDLE, reopened.stateFor("A"))
    }

    @Test fun round3PendingOwnerOnlyDefersHistoryOnItsSelectedStrap() {
        val prefs = PuffinExperiment.from(app)
        assertTrue(prefs.persistImuOwner("A"))
        val imu = imuController(prefs)
        assertEquals("A", imu.pendingOwner)
        selected = "B"
        imu.onDeviceSelected(selected)
        assertNull(imu.pendingOwner)
        assertEquals("A", prefs.imuStopOwner)
        selected = "A"
        imu.onDeviceSelected(selected)
        assertEquals("A", imu.pendingOwner)
    }

    @Test fun round3LegacySameLinkRestartRequiresItsCurrentTicket() {
        val imu = imuController(PuffinExperiment.from(app))
        assertTrue(imu.startLegacy("workout"))
        assertTrue(imu.startLegacy("workout"))
        lease.selectDevice("B")
        lease.selectDevice("A")
        assertTrue(lease.beginEcg("A"))
        assertFalse(imu.startLegacy("workout"))
        assertTrue(lease.holdsEcg("A"))
    }

    @Test fun round3CancelledRollbackCannotMigrateAnUnsentStart() {
        val prefs = app.getSharedPreferences("fixture-cancelled-ecg", Application.MODE_PRIVATE)
        val disk = EcgCaptureStopLatch.SharedPrefsBacking { prefs }
        val attempts = java.util.concurrent.atomic.AtomicInteger()
        val store = object : EcgCaptureStopLatch.Backing by disk {
            override fun writeLifecycle(deviceId: String, state: EcgCaptureLifecycleState, unsentEntry: String?): Boolean {
                if (state == EcgCaptureLifecycleState.RUNNING) link++
                if (state == EcgCaptureLifecycleState.IDLE) {
                    attempts.incrementAndGet()
                    return false
                }
                return disk.writeLifecycle(deviceId, state, unsentEntry)
            }
        }
        latch = EcgCaptureStopLatch(store)
        controller().start()
        await { attempts.get() > 0 }
        scope.cancel()
        await { scope.coroutineContext[kotlinx.coroutines.Job]!!.isCompleted }
        assertNull(lease.owner)
        assertTrue("Cancellation makes a final cleanup attempt", attempts.get() >= 2)
        assertEquals(0, starts)
        val stillUnwritable = EcgCaptureStopLatch(store)
        assertEquals(EcgCaptureLifecycleState.IDLE, stillUnwritable.stateFor("A"))
        assertFalse(stillUnwritable.migrateVerifiedIdentity("A", "canonical"))
        val reopened = EcgCaptureStopLatch(EcgCaptureStopLatch.SharedPrefsBacking { prefs })
        assertTrue(reopened.migrateVerifiedIdentity("A", "canonical"))
        assertNull(disk.unsentEntry("A"))
        assertEquals(EcgCaptureLifecycleState.IDLE, reopened.stateFor("canonical"))
    }

    @Test fun round3ClaimedStartAndEarlierRunningEncodingRemainCaptureEvidence() {
        val prefs = app.getSharedPreferences("fixture-claimed-ecg", Application.MODE_PRIVATE)
        fun open() = EcgCaptureStopLatch(EcgCaptureStopLatch.SharedPrefsBacking { prefs })
        val arming = open()
        assertTrue(arming.prepareStart("A", "entry") { true })
        assertTrue(arming.persistDispatchClaim("A", "entry"))
        assertNull(arming.claimStartForDispatch("A", "foreign") { it() })
        assertNotNull(arming.claimStartForDispatch("A", "entry") { it() })
        arming.finishDispatch("A", "entry", submitted = true)
        assertTrue(arming.discardUnsentStart("A", "entry"))
        assertTrue(open().mayBeRunning("A"))
        prefs.edit().putBoolean(EcgCaptureStopLatch.SharedPrefsBacking.legacyRunningKey("old"), true).commit()
        assertTrue(open().mayBeRunning("old"))
    }

    @Test fun round3UnsentCleanupPreservesSupersedingStopAfterFailedPersistence() {
        assertTrue(latch.prepareStart("A", "entry") { true })
        backing.failWrites = true
        latch.onStopRequested("A", link)
        backing.failWrites = false
        assertNull(latch.claimStartForDispatch("A", "entry") { it() })
        assertTrue(latch.discardUnsentStart("A", "entry"))
        assertEquals(EcgCaptureLifecycleState.STOP_PENDING, EcgCaptureStopLatch(backing).stateFor("A"))
    }

    @Test fun round3ForeignSelectionRetiresReconBeforeNewOwnerCanAcquire() {
        val retirements = mutableListOf<Long>()
        var queued: () -> Boolean = { false }
        lateinit var recon: MgPassiveRecon
        recon = MgPassiveRecon(scope, index, {}, { selected to link }, lease, { ticket ->
            assertTrue(lease.holdsRecon(ticket))
            assertFalse(lease.beginEcg("B"))
            assertFalse(queued())
            retirements += ticket
        }, mainDispatcher) { ticket, op, body, _ ->
            queued = { recon.allows(ticket, op, body) }
            true
        }
        recon.start()
        assertTrue(queued())
        selected = "B"
        lease.selectDevice("B")
        assertEquals(1, retirements.size)
        assertTrue(lease.beginEcg("B"))
        recon.onDisconnected("A", link)
        main.idle()
        assertEquals(1, retirements.size)
        assertTrue(lease.holdsEcg("B"))
    }

    @Test fun selectionCanPublishDuringEitherDurableWriteBeforeMainAccepts() {
        for (duringClaim in listOf(false, true)) {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val published = CountDownLatch(1)
            StrapNativeSession.followActive("A") { selected = "A" }
            lease.selectDevice(selected)
            latch = EcgCaptureStopLatch(object : EcgCaptureStopLatch.Backing by backing {
                override fun writeLifecycle(deviceId: String, state: EcgCaptureLifecycleState, unsentEntry: String?): Boolean {
                    if (state == EcgCaptureLifecycleState.RUNNING && (unsentEntry == null) == duringClaim) {
                        entered.countDown()
                        check(release.await(8, TimeUnit.SECONDS))
                    }
                    return backing.writeLifecycle(deviceId, state, unsentEntry)
                }
            })
            controller().start()
            await { entered.count == 0L }
            val publisher = thread {
                StrapNativeSession.followActive("B") { selected = "B" }
                published.countDown()
            }
            try {
                assertTrue("Preferences IO must leave selection free", published.await(5, TimeUnit.SECONDS))
                assertEquals("B", selected)
                assertEquals(0, starts)
            } finally {
                release.countDown()
                publisher.join(5000)
            }
            await { lease.owner == null }
            assertEquals(0, starts)
            assertEquals(EcgCaptureLifecycleState.IDLE, backing.readLifecycle("A"))
            assertEquals(EcgCaptureLifecycleState.IDLE, backing.readLifecycle("B"))
        }
    }

    @Test fun recoveredImuStopReacquiresAfterReselectionForManualAndSecureReplay() {
        for (automatic in listOf(false, true)) {
            val prefs = PuffinExperiment.from(app)
            prefs.persistImuOwner("A")
            val shared = CaptureTransferLease()
            val sent = mutableListOf<Int>()
            lateinit var imu: ImuSessionController
            imu = ImuSessionController(app,scope,index,prefs,shared,{selected},{link},{true},
                {true},{true},{80},{},{_,_->},{_, action -> action()}, bleDispatcher = mainDispatcher) { token, attempt, op, _ ->
                imu.mayDispatch(token,attempt,true).also { if (it) sent += op }
            }
            val old = imu.ownerToken
            selected = "B"
            shared.selectDevice(selected)
            if (automatic) imu.onDeviceSelected(selected)
            assertFalse(imu.blocks)
            assertTrue(shared.beginEcg("B"))
            selected = "A"
            shared.selectDevice(selected)
            link++
            if (automatic) imu.secureLinkReady() else imu.stop()
            assertEquals(listOf(82,106), sent)
            assertNotEquals(old, imu.ownerToken)
            assertTrue(shared.holdsImu("A", imu.ownerToken))
            assertEquals("A", prefs.imuStopOwner)
            val now = android.os.SystemClock.elapsedRealtime()
            sent.forEach { op ->
                imu.accepted(imu.ownerToken!!, link, op, op)
                imu.reply(SyntheticStrap.sealWhoop5Response(1,op,op,1,byteArrayOf()), now)
            }
            main.idleFor(Duration.ofSeconds(3))
            await { prefs.imuStopOwner == null }
            assertNull(shared.owner)
            assertFalse(imu.blocks)
        }
    }

    @Test fun failedRollbackRetainsLeaseAndRetriesTheExactUnsentEntry() {
        val rejected = CountDownLatch(1)
        val allowClear = java.util.concurrent.atomic.AtomicBoolean(false)
        latch = EcgCaptureStopLatch(object : EcgCaptureStopLatch.Backing by backing {
            override fun writeLifecycle(deviceId: String, state: EcgCaptureLifecycleState, unsentEntry: String?): Boolean {
                if (state == EcgCaptureLifecycleState.RUNNING) link++
                if (state == EcgCaptureLifecycleState.IDLE && !allowClear.get()) {
                    rejected.countDown()
                    return false
                }
                return backing.writeLifecycle(deviceId, state, unsentEntry)
            }
        })
        val c = controller()
        c.start()
        await { rejected.count == 0L }
        assertTrue(lease.holdsEcg("A"))
        assertEquals(EcgCaptureLifecycleState.RUNNING, backing.readLifecycle("A"))
        allowClear.set(true)
        await {
            main.idleFor(Duration.ofMillis(250))
            backing.readLifecycle("A") == EcgCaptureLifecycleState.IDLE && lease.owner == null
        }
        assertTrue(latch.migrateVerifiedIdentity("A", "canonical"))
        assertEquals(CapturePhase.Idle, c.state.value.phase)
        assertEquals(0, starts + stops)
    }

    @Test fun verifiedAliasCannotReplayAutomaticOffOnSamePhysicalLink() {
        val c = controller()
        latch.onStopRequested("A", 0)
        assertTrue(c.retryPendingStopOnReconnect("A", link))
        await { stops == 1 }
        assertTrue(latch.migrateVerifiedIdentity("A", "canonical"))
        lease.migrateOwner("A", "canonical")
        selected = "canonical"
        assertFalse(c.retryPendingStopOnReconnect(selected, link))
        assertEquals(1, stops)
    }

    @Test fun timedOutReconWriteCannotUseTheNextIdenticalRequest() {
        val delayed = mutableListOf<() -> Boolean>()
        lateinit var recon: MgPassiveRecon
        val retired = mutableListOf<Long>()
        var skipRange = true
        val retire: (Long) -> Unit = { ticket ->
            assertTrue("Retire while this series still owns the lease", lease.holdsRecon(ticket))
            assertFalse("Queued command is already fenced", delayed.last()())
            retired += ticket
        }
        recon = MgPassiveRecon(scope, index, {}, { selected to link }, lease, retire, mainDispatcher) { ticket, op, body, _ ->
            if (skipRange && op == 34) return@MgPassiveRecon false
            delayed += { recon.allows(ticket, op, body) }
            true
        }
        recon.start()
        main.idleFor(Duration.ofSeconds(4))
        recon.start()
        assertTrue(delayed.last()())
        assertFalse(delayed.first()())
        assertEquals(1, retired.size)
        recon.onDisconnected(selected, link)
        main.idle()
        skipRange = false
        recon.start()
        assertTrue(delayed.last()())
        scope.cancel()
        main.idle()
        assertEquals(3, retired.distinct().size)
        assertNull(lease.owner)
    }

    @Test fun deniedRestorationCannotStopAnotherProducerAndReturningToStrapRestoresItsLease() {
        val c = controller()
        latch.onStopRequested("A", 0)
        val imu = lease.beginImu("A")!!
        c.reflectLatch()
        c.stop()
        assertEquals(CapturePhase.Idle, c.state.value.phase)
        assertTrue(lease.holdsImu("A", imu))
        selected = "B"
        c.reflectLatch()
        assertTrue(lease.beginEcg("B"))
        selected = "A"
        c.reflectLatch()
        c.reflectLatch()
        assertTrue(lease.holdsEcg("A"))
        assertEquals(CapturePhase.StopPending, c.state.value.phase)
        assertEquals(0, starts + stops)
    }

    @Test fun selectionChangedDuringJournalPreparationNeverPersistsRunning() {
        val runningWrites = java.util.concurrent.atomic.AtomicInteger()
        latch = EcgCaptureStopLatch(object : EcgCaptureStopLatch.Backing by backing {
            override fun writeLifecycle(deviceId: String, state: EcgCaptureLifecycleState, unsentEntry: String?): Boolean {
                if (state == EcgCaptureLifecycleState.RUNNING) runningWrites.incrementAndGet()
                return backing.writeLifecycle(deviceId, state, unsentEntry)
            }
        })
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val c = controller { entered.countDown(); check(release.await(8, TimeUnit.SECONDS)) }
        c.start()
        assertTrue(entered.await(8, TimeUnit.SECONDS))
        StrapNativeSession.followActive("B") { selected = "B" }
        assertEquals(EcgCaptureLifecycleState.IDLE, backing.readLifecycle("A"))
        latch.onStopRequested("B", link)
        release.countDown()
        await { lease.holdsEcg("B") }
        assertEquals(EcgCaptureLifecycleState.IDLE, latch.stateFor("A"))
        assertEquals(EcgCaptureLifecycleState.STOP_PENDING, latch.stateFor("B"))
        assertEquals(0, runningWrites.get())
        assertEquals(0, starts)
    }

    @Test fun selectionChangedDuringRunningCommitRollsBackOnlyUnsentEntry() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        latch = EcgCaptureStopLatch(object : EcgCaptureStopLatch.Backing by backing {
            override fun writeLifecycle(deviceId: String, state: EcgCaptureLifecycleState, unsentEntry: String?): Boolean {
                if (state == EcgCaptureLifecycleState.RUNNING) {
                    entered.countDown()
                    check(release.await(8, TimeUnit.SECONDS))
                }
                return backing.writeLifecycle(deviceId, state, unsentEntry)
            }
        })
        backing.writeLifecycle("B", EcgCaptureLifecycleState.STOP_PENDING)
        val c = controller()
        c.start()
        await { entered.count == 0L }
        selected = "B"
        release.countDown()
        await { lease.holdsEcg("B") }
        assertEquals(EcgCaptureLifecycleState.IDLE, latch.stateFor("A"))
        assertEquals(EcgCaptureLifecycleState.STOP_PENDING, latch.stateFor("B"))
        assertEquals(0, starts + stops)

        assertTrue(latch.prepareStart("A", "old") { true })
        latch.onStopRequested("A", link)
        latch.discardUnsentStart("A", "old")
        assertEquals(EcgCaptureLifecycleState.STOP_PENDING, latch.stateFor("A"))
    }

    @Test fun reconnectAttemptsOnlyMatchingPendingSecureLinkOncePerGeneration() {
        val c = controller()
        assertFalse(c.retryPendingStopOnReconnect("A", link))
        latch.onStartRequested("A")
        assertFalse(c.retryPendingStopOnReconnect("A", link))
        latch.onStopRequested("A", 0)
        assertFalse(c.retryPendingStopOnReconnect("B", link))
        assertFalse(c.retryPendingStopOnReconnect("A", link - 1))
        secure = false
        assertFalse(c.retryPendingStopOnReconnect("A", link))
        secure = true
        assertTrue(c.retryPendingStopOnReconnect("A", link))
        await { stops == 1 }
        assertFalse(c.retryPendingStopOnReconnect("A", link))
        link++
        assertTrue(c.retryPendingStopOnReconnect("A", link))
        await { stops == 2 }
        assertEquals(0, starts)
        assertEquals(EcgCaptureLifecycleState.STOP_PENDING, latch.stateFor("A"))
    }

    @Test fun volatileStopFloorAloneCannotAuthorizeAutomaticOff() {
        val c = controller()
        backing.failWrites = true
        latch.onStopRequested("A", 0)
        assertEquals(EcgCaptureLifecycleState.STOP_PENDING, latch.stateFor("A"))
        assertFalse(c.retryPendingStopOnReconnect("A", link))
        assertEquals(0, starts + stops)
    }

    @Test fun interruptedAliasCopySurvivesRestartAndMigratesWithoutStaleAckEvidence() {
        latch = EcgCaptureStopLatch(object : EcgCaptureStopLatch.Backing by backing {
            override fun writeLifecycle(deviceId: String, state: EcgCaptureLifecycleState, unsentEntry: String?) =
                !(deviceId == "A" && state == EcgCaptureLifecycleState.IDLE) && backing.writeLifecycle(deviceId, state, unsentEntry)
        })
        latch.onStopRequested("A", link)
        assertFalse(latch.migrateVerifiedIdentity("A", "canonical"))
        latch = EcgCaptureStopLatch(backing)
        assertEquals(EcgCaptureLifecycleState.STOP_PENDING, latch.stateFor("A"))
        assertEquals(EcgCaptureLifecycleState.STOP_PENDING, latch.stateFor("canonical"))
        assertTrue(latch.migrateVerifiedIdentity("A", "canonical"))
        assertEquals(EcgCaptureLifecycleState.IDLE, latch.stateFor("A"))
        assertNull(latch.currentStopAttemptId("canonical"))
    }

    @Test fun completedReconReleasesOnlyAfterLastRequest() {
        val commands = mutableListOf<Int>()
        val recon = MgPassiveRecon(scope, index, {}, { selected to link }, lease, mainDispatcher) { op, _, _ ->
            assertFalse(lease.beginHistory(3))
            assertFalse(lease.beginEcg(selected))
            commands += op
            false
        }
        recon.start()
        await { recon.changes.value == 1 }
        assertEquals(listOf(34, 115, 121, 117), commands)
        assertTrue(lease.beginHistory(4))
    }

    @Test fun reconSeriesOwnsTransferUntilTimeoutDisconnectOrCancellation() {
        val calls = mutableListOf<Int>()
        val recon = MgPassiveRecon(scope, index, {}, { selected to link }, lease, mainDispatcher) { op, _, seq ->
            calls += op
            seq(1)
            true
        }
        assertTrue(lease.beginEcg("A"))
        recon.start()
        assertTrue(calls.isEmpty())
        lease.endEcg("A")
        recon.start()
        recon.start()
        assertEquals(listOf(34), calls)
        assertFalse(lease.beginHistory(2))
        assertNull(lease.beginImu("A"))
        recon.onDisconnected("A", 0)
        assertFalse(lease.beginEcg("A"))
        main.idleFor(Duration.ofSeconds(4))
        assertNull(lease.owner)
        assertEquals("Strap response timed out", recon.status.value)
        recon.start()
        recon.onDisconnected("A", link)
        main.idle()
        assertNull(lease.owner)
        recon.start()
        scope.cancel()
        main.idle()
        assertNull(lease.owner)
        assertEquals(listOf(34, 34, 34), calls)
    }
}
