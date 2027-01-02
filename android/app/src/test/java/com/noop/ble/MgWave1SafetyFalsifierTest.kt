package com.noop.ble

import com.noop.ble.control.StrapOperationalTruth
import com.noop.ble.gatt.GattOpKind
import com.noop.ble.gatt.GattQueue

import com.noop.ble.link.LinkInput

import com.noop.ble.gatt.GattOps

import android.os.Looper
import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import com.noop.StartupDeviceIdentityCoordinator
import com.noop.StartupDeviceIdentitySnapshot
import com.noop.StartupIdentityStorage
import com.noop.core.CoreRuntime
import com.noop.core.StrapLiveFrameOwner
import com.noop.core.StrapNativeSession
import com.noop.data.PairedDeviceRow
import org.json.JSONObject
import com.noop.ble.ledger.FirmwareCapabilityEvidence
import com.noop.ble.ledger.HistoryAssessment
import com.noop.ble.ledger.InMemoryFirmwareCapabilityStore
import com.noop.ble.ledger.InMemoryLinkLedger
import com.noop.ble.ledger.LinkIdentity
import com.noop.ble.ledger.LinkSessionAccumulator
import com.noop.ble.ledger.TriState
import com.noop.ble.offload.AckDisposition
import com.noop.ble.offload.EndToken
import com.noop.ble.offload.HistoryAttemptIdentity
import com.noop.ble.offload.HistoryAck23
import com.noop.ble.offload.InMemoryHistoryOffloadLedger
import com.noop.ble.offload.InMemoryRawChunkArchive
import com.noop.ble.offload.OffloadAttempt
import com.noop.ble.offload.MgHistoryHead.Coverage
import com.noop.ble.offload.OffloadMode
import com.noop.mgcore.CapturePhase
import com.noop.mgcore.CaptureTransferLease
import com.noop.mgcore.ImuPhase
import com.noop.mgcore.ImuReading
import com.noop.protocol.CommandNumber
import com.noop.protocol.CommandSendPolicy
import com.noop.protocol.Crc
import com.noop.protocol.DeviceConfigReadProbe
import com.noop.protocol.DeviceConfigWriteGate
import com.noop.protocol.DeviceFamily
import com.noop.protocol.FirmwareQualificationSource
import com.noop.protocol.Framing
import com.noop.protocol.HelloDecoder
import com.noop.protocol.MetadataType
import com.noop.protocol.Whoop5Config
import com.noop.protocol.Whoop5Ecg
import com.noop.protocol.qualifyWhoop5Firmware
import com.noop.testcentre.TestCentre
import com.noop.testcentre.TestDomain
import com.noop.prefs.NoopPrefs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowToast
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn

/**
 * MG Wave 1 (P0 + P0.5A) safety & live-sync falsifier suite (`MG-F00a..c`, `MG-F01..F03`, `MG-F05/F06`).
 *
 * 100% synthetic offline fixtures — zero real hardware, zero personal identifiers, zero network.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class MgWave1SafetyFalsifierTest {
    @get:org.junit.Rule val historyAckOffered = HistoryAckOffered()

    // Waits for work on real Dispatchers.IO threads end when their condition holds. This bound only stops a hang:
    // a short one failed whenever a loaded JVM held the IO pool longer than it, before any Stop was tapped.
    private val hangGuardNs = TimeUnit.SECONDS.toNanos(120)

    // Each client's IO scope outlives its test unless cancelled, and its late work then lands in whichever test runs next.
    private val clients = mutableListOf<WhoopBleClient>()

    private fun retireTestClient(client: WhoopBleClient) {
        runCatching { client.shutdown() }
        runBlocking {
            withTimeoutOrNull(5_000L) {
                client.assembly.ioScope.coroutineContext[Job]?.cancelAndJoin()
            }
        }
        (field(client.claspEcg.archive, "slot") as? com.noop.data.mg.ClaspEcgArchive.JournalSlot)?.let { slot ->
            slot.current.get()?.queue?.entry?.id?.let(slot::discard)
        }
    }

    @org.junit.After fun cancelClientIo() {
        try {
            clients.forEach(::retireTestClient)
        } finally {
            clients.clear()
        }
    }

    private fun putU32Le(dst: ByteArray, off: Int, v: Long) {
        for (k in 0..3) dst[off + k] = ((v shr (8 * k)) and 0xFFL).toByte()
    }

    private fun sealWhoop5Frame(inner: ByteArray): ByteArray {
        val decl = inner.size + 4
        val frame = ByteArray(8 + inner.size + 4)
        frame[0] = 0xAA.toByte()
        frame[1] = 0x01
        frame[2] = (decl and 0xFF).toByte()
        frame[3] = ((decl ushr 8) and 0xFF).toByte()
        frame[4] = 0x01
        frame[5] = 0x00
        val h16 = Crc.crc16Modbus(frame, 0, 6)
        frame[6] = (h16 and 0xFF).toByte()
        frame[7] = ((h16 ushr 8) and 0xFF).toByte()
        inner.copyInto(frame, 8)
        putU32Le(frame, frame.size - 4, Crc.crc32(frame, 8, frame.size - 4))
        return frame
    }

    private fun buildWhoop5HistoryEnd(innerLen: Int, unix: Long, trim: Long, type: Int = 56, sequence: Int = 2): ByteArray {
        val inner = ByteArray(innerLen)
        inner[0] = type.toByte()
        inner[1] = sequence.toByte()
        inner[2] = MetadataType.HISTORY_END.rawValue.toByte()
        putU32Le(inner, 3, unix) // frame[11..14]
        if (innerLen >= 17) {
            putU32Le(inner, 13, trim) // frame[21..24]
        } else {
            for (k in 0 until (innerLen - 13).coerceAtLeast(0)) {
                inner[13 + k] = ((trim shr (8 * k)) and 0xFFL).toByte()
            }
        }
        return sealWhoop5Frame(inner)
    }

    private fun buildWhoop5CommandResponse(
        cmd: Int,
        status: Int,
        body: ByteArray = ByteArray(0),
        echoedSeq: Int = 0x01,
    ): ByteArray {
        val inner = byteArrayOf(0x24, 0x01, cmd.toByte(), echoedSeq.toByte(), status.toByte()) + body
        return sealWhoop5Frame(inner)
    }

    private fun buildWhoop5ConfigReadResponse(opcode: Int, key: String, valueByte: Int, status: Int = 0x01, echoedSeq: Int = 1): ByteArray {
        val nameField = ByteArray(DeviceConfigReadProbe.NAME_FIELD_BYTES)
        val keyBytes = key.toByteArray(Charsets.UTF_8)
        keyBytes.copyInto(nameField, 0, 0, minOf(nameField.size, keyBytes.size))
        return buildWhoop5CommandResponse(opcode, status = status, body = nameField + byteArrayOf(valueByte.toByte()), echoedSeq = echoedSeq)
    }

    private class CapturingGattOps(val writes: MutableList<ByteArray>) : GattOps {
        var accept = true
        var onAcceptedWrite: (BluetoothGattCharacteristic) -> Unit = {}
        override fun writeCharacteristicCompat(ch: BluetoothGattCharacteristic, value: ByteArray, writeType: Int): Boolean {
            writes += value.copyOf()
            if (accept) onAcceptedWrite(ch)
            return accept
        }
        val descriptors = mutableListOf<UUID>()
        val reads = mutableListOf<UUID>()
        var descriptorBusy = false
        override fun writeDescriptorCompat(descriptor: BluetoothGattDescriptor, value: ByteArray): Boolean {
            descriptors += descriptor.characteristic.uuid
            return !descriptorBusy
        }
        var onRead: (BluetoothGattCharacteristic) -> Unit = {}
        override fun readCharacteristicCompat(ch: BluetoothGattCharacteristic): Boolean {
            reads += ch.uuid
            onRead(ch)
            return true
        }
        override fun setCharacteristicNotificationCompat(ch: BluetoothGattCharacteristic, enable: Boolean) = true
        override fun requestMtuCompat(mtu: Int) = true
        var onRssi: () -> Unit = {}
        override fun readRemoteRssiCompat(): Boolean { onRssi(); return true }
        override fun discoverServicesCompat() = true
        val priorities = mutableListOf<Int>()
        override fun requestConnectionPriorityCompat(priority: Int): Boolean { priorities += priority; return true }
        override fun setPreferredPhyCompat(txPhy: Int, rxPhy: Int, phyOptions: Int) {}
    }

    private fun newConnectedMgClient(
        writes: MutableList<ByteArray>,
        deviceId: String = "synthetic-mg-live",
        mac: String = "AA:BB:CC:DD:EE:10",
        linkGen: Int = 1,
        mgAttested: Boolean = true,
        memoryHistory: Boolean = false,
        historyRepo: com.noop.data.WhoopRepository? = null,
        writerAdmission: com.noop.ProcessWriterAdmission? = null,
    ): Pair<WhoopBleClient, BluetoothGatt> {
        val ctx = RuntimeEnvironment.getApplication()
        val repo = historyRepo ?: if (memoryHistory) SyntheticStrapHistory.inMemoryWhoopRepository()
            else com.noop.data.WhoopRepository.from(ctx)
        val client = WhoopBleClient(ctx, repo, deviceId = deviceId, bleLooper = Looper.getMainLooper(),
            writerAdmission = writerAdmission).also { clients += it }
        client.historyCore = HistoryCoreStandIn()
        client.assembly.commands.mgConfigSnapshotStore = MgConfigSnapshotStore(MgConfigSnapshotStore.InMemoryBacking())
        val gatt = Shadow.newInstanceOf(BluetoothGatt::class.java)
        val device = BluetoothAdapter.getDefaultAdapter().getRemoteDevice(mac)
        BluetoothGatt::class.java.getDeclaredField("mDevice").apply { isAccessible = true }
            .set(gatt, device)
        setField(client, "gatt", gatt)
        setField(client, "gattOps", CapturingGattOps(writes))
        setField(client, "cmdCharacteristic", BluetoothGattCharacteristic(SyntheticStrap.WHOOP5_CMD_CHAR, 0, 0))
        setField(client, "connectedFamily", DeviceFamily.WHOOP5)
        setField(client, "connectGeneration", linkGen)
        client.assembly.linkEvent(LinkInput.DirectConnect(false))
        client.assembly.linkEvent(LinkInput.GattConnected)
        setField(client, "lastDevice", device)
        if (mgAttested) {
            setField(client, "disModelNumber", "MG")
            setField(client, "disSerial", "5AM000123")
        }
        @Suppress("UNCHECKED_CAST")
        val state = field(client, "_state") as MutableStateFlow<LiveState>
        state.value = state.value.copy(connected = true, bonded = true, encryptedBond = true, worn = true)
        setField(client.claspEcg, "archive", com.noop.data.mg.ClaspEcgArchive(ctx, client.claspEcg.index, openCore = {}))
        return client to gatt
    }

    private fun receiptChunkFrames(trim: Long = 1010L): List<ByteArray> {
        val tok = SyntheticStrapHistory.buildNonDerivableToken(trim)
        return listOf(
            SyntheticStrapHistory.buildMetadataFrame(MetadataType.HISTORY_START, 1, 1_760_000_000L, ByteArray(8)),
            SyntheticStrapHistory.buildR18HistoricalRecord(1L, 1_760_000_010L, 62),
            SyntheticStrapHistory.buildR18HistoricalRecord(2L, 1_760_000_016L, 64),
            SyntheticStrapHistory.buildMetadataFrame(MetadataType.HISTORY_END, 2, 1_760_000_016L, tok),
        )
    }

    /** The core archives a damaged frame with its block, so it has to have it. */
    @Test fun aDamagedRecordGoesToTheCoreLikeAnyOther() = runBlocking {
        val core = HistoryCoreStandIn()
        val frames = receiptChunkFrames()
        val broken = frames[1].copyOf().apply { this[lastIndex] = (last().toInt() xor 1).toByte() }
        val sync = syncOf(core)
        for (frame in frames.dropLast(1) + listOf(broken, frames.last())) sync.give(frame)
        assertEquals(frames.dropLast(1) + listOf(broken, frames.last()), core.frames)
        assertEquals("frameBroken", sync.totals.heldBecause)
        assertEquals(3, sync.totals.framesInRawCopy)
    }

    /** The core's call can wait for the store, and the link's thread must not wait for it. */
    @Test fun round2K6H4_theCoreIsAskedOutsideTheLockOfTheSync() = runBlocking {
        lateinit var sync: HistorySync
        val violations = mutableListOf<String>()
        val visited = mutableSetOf<String>()
        fun observe(site: String) {
            visited += site
            val lock = HistorySync::class.java.getDeclaredField("lock").apply { isAccessible = true }.get(sync)
            if (Thread.holdsLock(requireNotNull(lock))) violations += site
        }
        val stand = HistoryCoreStandIn().apply { whileWaiting = { observe("answer") } }
        val core = object : HistoryCore by stand {
            override fun frame(sync: Long, block: Long, frame: ByteArray, basis: com.noop.core.StrapHistoryBasis) =
                stand.frame(sync, block, frame, basis).also { observe("frame") }
        }
        sync = syncOf(core, trace = { if (it.startsWith("offload progress")) observe("trace") })
        receiptChunkFrames().forEach { sync.give(it) }
        assertEquals(setOf("frame", "answer", "trace"), visited)
        assertTrue("held at $violations", violations.isEmpty())
    }

    /** A sync that is begun, and in which the strap is told unless [tell] says otherwise. */
    private fun syncOf(
        core: HistoryCore, deviceId: String = "A", ledger: com.noop.ble.offload.HistoryOffloadLedger = InMemoryHistoryOffloadLedger(),
        tell: () -> AckDisposition = { AckDisposition.SENT }, recordSeen: (Long, Boolean) -> Unit = { _, _ -> },
        rawCopy: com.noop.ble.offload.RawChunkArchiveSink = InMemoryRawChunkArchive(), trace: ((String) -> Unit)? = null,
    ) = HistorySync(
        deviceId = deviceId, core = { core }, ledger = { ledger }, rawCopy = rawCopy, tell = { tell() }, mayTell = { true }, generation = { 1 },
        storedByCore = { _, _ -> com.noop.data.InsertCounts() }, recordSeen = recordSeen, isTracing = { trace != null }, trace = { trace?.invoke(it) },
        wallClockMs = { 1_760_001_000_000L },
    ).also { assertTrue(it.beginFor(ledger)) }

    private fun HistorySync.beginFor(ledger: com.noop.ble.offload.HistoryOffloadLedger) = begin(DeviceFamily.WHOOP5, generation = 1, mayTell = true,
        attemptId = ledger.startAttempt(OffloadAttempt(deviceKey = "synthetic", sessionSeq = 1, trigger = "manual", family = "whoop5",
            mode = OffloadMode.ACK, startedAtMs = 0L)))

    private fun withIsolatedSelection(block: () -> Unit) {
        CoreRuntime.resetScopeForTest()
        try { block() } finally { CoreRuntime.resetScopeForTest() }
    }

    @Test fun round2K6H2_startSubmissionsSerializeWithRetirementAndRejectAPostedDisconnect() = withIsolatedSelection {
        val app = RuntimeEnvironment.getApplication()
        PuffinExperiment.from(app).ecgEnabled = true
        val writes = mutableListOf<ByteArray>()
        val (client, link) = newConnectedMgClient(writes)
        val owner = field(client, "deviceId") as String
        client.commitActiveSelection(owner, true)
        val lease = field(client, "transferLease") as CaptureTransferLease
        val dispatch = ClaspStartDispatch(owner, 1, StrapNativeSession.activeSelection, requireNotNull(lease.beginEcgTicket(owner)))
        val protected = mutableListOf<Boolean>()
        (field(client, "gattOps") as CapturingGattOps).onAcceptedWrite = {
            protected += Thread.holdsLock(field(client, "whoopTargetLock")) &&
                !Thread.holdsLock(field(client, "transferLease")) && !Thread.holdsLock(Class.forName("com.noop.core.CoreShadow").let { c -> c.getDeclaredField("scopeLock").apply { isAccessible = true }.get(c.getField("INSTANCE").get(null)) })
        }
        setField(client, "writeInFlight", true)
        assertEquals(true, client.assembly.sendClaspStart(dispatch))
        setField(client, "writeInFlight", false)
        call(client, "drainWriteQueue")
        assertEquals("First START platform submission", 1, writes.size)
        (field(client, "operations") as GattQueue).complete(link, 1,
            GattOpKind.LOCAL_WRITE, field(client, "cmdCharacteristic"))
        thread { client.disconnectSelectedLink() }.join(5_000)
        setField(client, "writeInFlight", false)
        call(client, "drainWriteQueue")
        assertEquals("No START after synchronous retirement", 1, writes.size)
        assertEquals("Serialize the platform submission under the outer retirement lock", listOf(true), protected)
    }

    @Test fun round2K6H3_reverseAliasUsesThePinnedPhysicalLink() = checkReverseAlias(retiring = false)

    @Test fun round3K6H3_retiringPinnedPeripheralMigratesStopBeforeSelection() = checkReverseAlias(retiring = true)

    @Test fun round4K6H3_changedPinAtPromotionKeepsStopWithOriginalStrap() =
        checkReverseAlias(retiring = false, promotion = AliasPromotion.REPIN)

    @Test fun round4K6H3_failedPromotionKeepsStopWithOriginalStrap() =
        checkReverseAlias(retiring = false, promotion = AliasPromotion.FAIL)

    @Test fun changedPinAtSourceReconcileKeepsStopAndLiveLinkWithOriginalStrap() =
        checkReverseAlias(retiring = false, promotion = AliasPromotion.REPIN_AT_RECONCILE)

    @Test fun round5K6H3_changedPinWhileMigratingRestoresOriginalStopAndReplay() =
        checkReverseAlias(retiring = false, promotion = AliasPromotion.REPIN_DURING_MIGRATION)

    @Test fun round5K6H3_rollbackPreservesDestinationEvidenceThatPredatesTheSwitch() =
        checkReverseAlias(retiring = false, promotion = AliasPromotion.REPIN_DURING_MIGRATION, destinationHasCapture = true)

    @Test fun round5K6H3_mergeWaitsForPinMutationAtBindAndEachFoldStep() = runBlocking {
        val app = android.app.Instrumentation.newApplication(com.noop.TestBleApplication::class.java,
            RuntimeEnvironment.getApplication()) as com.noop.NoopApplication
        val pins = field(app.whoopMerge, "pinMutationMutex") as kotlinx.coroutines.sync.Mutex
        val runnerScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined)
        val calls = mutableListOf<String>()
        val runner = com.noop.ui.WhoopMergeRunner(
            core = object : com.noop.ui.WhoopMergeRunner.Core {
                override fun offer() = com.noop.core.CoreDeviceData.MergeOffer(true, "keeper", "Keeper", "keeper")
                override fun bind(identityFrom: String?) = true.also { calls += "bind" }
                override fun step(identityFrom: String?, chunk: Int) =
                    com.noop.core.CoreDeviceData.MergeStep(0, true).also { calls += "step" }
            },
            retarget = { runnerScope.launch(start = CoroutineStart.UNDISPATCHED) { pins.lock() } },
            onFinished = { calls += "finished" },
            log = {},
            scope = runnerScope,
            pinMutationMutex = pins,
        )
        app.startupIdentity.withPinMutation {
            runner.start(object : com.noop.ui.WhoopMergeRunner.Backup {
                override fun write(name: String): String = name.also { calls += "backup" }
            })
            assertEquals(listOf("backup"), calls)
        }
        try {
            assertEquals(listOf("backup", "bind"), calls)
        } finally {
            pins.unlock()
        }
        assertEquals(listOf("backup", "bind", "step", "finished"), calls)
    }

    private enum class AliasPromotion { NORMAL, REPIN, REPIN_AT_RECONCILE, REPIN_DURING_MIGRATION, FAIL }

    private fun checkReverseAlias(
        retiring: Boolean, promotion: AliasPromotion = AliasPromotion.NORMAL, destinationHasCapture: Boolean = false,
    ) = withIsolatedSelection {
        val canonical = "whoop-5AM000123"
        val writes = mutableListOf<ByteArray>()
        val (client, gatt) = newConnectedMgClient(writes, canonical)
        val address = gatt.device.address
        val target = field(client, "whoopTarget")!!
        val ctor = target.javaClass.declaredConstructors.single { it.parameterCount == 3 }.apply { isAccessible = true }
        val link = ctor.parameterTypes[2].declaredConstructors.single().apply { isAccessible = true }
            .newInstance(gatt, WhoopBleClient.SerialOrigin(canonical, address))
        setField(client, "whoopTarget", ctor.newInstance(canonical, address, link))
        assertEquals(address, client.liveAliasAddress(canonical, "my-whoop"))
        assertNull(client.liveAliasAddress("other", "my-whoop"))
        assertFalse(com.noop.data.WhoopSerialIdentity.mayAdopt("my-whoop"))

        val app = android.app.Instrumentation.newApplication(com.noop.TestBleApplication::class.java,
            RuntimeEnvironment.getApplication()) as com.noop.NoopApplication
        val row = physicalRow(gatt)
        val pinned = "my-whoop"
        val rows = mutableMapOf(canonical to row.copy(id = canonical, status = "active"), pinned to row.copy(id = pinned))
        val stop = client.assembly.probes.ecgCaptureStopLatch
        val prefs = PuffinExperiment.from(app)
        val session = "00000000-0000-4000-8000-000000000001"
        val marker = "${if (destinationHasCapture) pinned else canonical}#$session"
        val lease = lease(client)
        var originalOwnerAtPromotion = false
        var readsAfterPromotion = 0
        val registry = com.noop.perf.fakeRegistry(rows, onPromote = { id ->
            if (id == pinned) {
                originalOwnerAtPromotion = stop.hasPersistedStopPending(canonical) && !stop.hasPersistedStopPending(id) &&
                    prefs.imuStopOwner == marker && lease.holdsEcg(canonical)
                when (promotion) {
                    AliasPromotion.REPIN -> rows[id] = rows.getValue(id).copy(peripheralId = "02:00:00:00:00:FE")
                    AliasPromotion.FAIL -> throw android.database.SQLException("Synthetic promotion failure")
                    AliasPromotion.NORMAL, AliasPromotion.REPIN_AT_RECONCILE, AliasPromotion.REPIN_DURING_MIGRATION -> Unit
                }
            }
        }, onPairedDevices = {
            if (promotion == AliasPromotion.REPIN_AT_RECONCILE && originalOwnerAtPromotion && ++readsAfterPromotion == 2) {
                rows[pinned] = rows.getValue(pinned).copy(peripheralId = "02:00:00:00:00:FE")
            }
        })
        setField(app, "deviceRegistry\$delegate", lazyOf(registry))
        setField(app, "bleDelegate", lazyOf(client))
        (field(app, "activeWriters") as com.noop.ActiveSourceWriters).attach(client)
        suspend fun select(id: String) = app.setActiveDeviceAuthoritative(id, promotePinned = { targetId, pin ->
            val matches = rows[targetId]?.peripheralId.equals(pin, ignoreCase = true)
            if (matches) registry.setActive(targetId)
            matches
        })
        assertTrue(runBlocking { select(canonical) })
        app.sourceCoordinator.connectedPeripheralChanged(address)
        ShadowLooper.runUiThreadTasks()

        assertTrue(stop.onStartRequested(canonical))
        stop.onStopRequested(canonical)
        if (destinationHasCapture) assertTrue(stop.onStartRequested(pinned))
        assertTrue(prefs.persistImuOwner(marker))
        val ticket = requireNotNull(lease.beginEcgTicket(canonical))
        if (retiring) {
            thread { client.disconnectSelectedLink() }.join()
            assertNotNull(field(client, "requestedDisconnect"))
        }
        val switch = java.util.concurrent.FutureTask { runBlocking { select(pinned) } }
        val ownerIo = field(client.imuSession, "ownerIoMutex") as kotlinx.coroutines.sync.Mutex
        if (promotion == AliasPromotion.REPIN_DURING_MIGRATION) runBlocking { ownerIo.lock() }
        thread { switch.run() }
        if (promotion == AliasPromotion.REPIN_DURING_MIGRATION) {
            try {
                drainUntil(client, "ECG Stop moved while IMU migration waits") {
                    field(client, "captureAlias") != null && stop.hasPersistedStopPending(pinned)
                }
                assertEquals(marker, prefs.imuStopOwner)
                assertTrue(lease.holdsEcg(canonical, ticket))
                synchronized(rows) { rows[pinned] = rows.getValue(pinned).copy(peripheralId = "02:00:00:00:00:FE") }
            } finally {
                ownerIo.unlock()
            }
        }
        drainUntil(client, "same-peripheral selection completed") { switch.isDone }
        if (promotion != AliasPromotion.NORMAL) {
            assertFalse(switch.get())
            assertTrue("Refused selection lost the original ECG Stop", stop.hasPersistedStopPending(canonical))
            assertEquals(if (destinationHasCapture) EcgCaptureLifecycleState.RUNNING else EcgCaptureLifecycleState.IDLE,
                stop.stateFor(pinned))
            assertEquals(marker, prefs.imuStopOwner)
            assertTrue(lease.holdsEcg(canonical, ticket))
            assertFalse(lease.holdsEcg(pinned))
            assertNull(field(client, "captureAlias"))
            assertTrue(app.getSharedPreferences("capture-alias", android.content.Context.MODE_PRIVATE).all.isEmpty())
            assertEquals(canonical, app.activeDeviceId)
            assertEquals(canonical, app.sourceCoordinator.activeDeviceId.value)
            assertEquals(canonical, field(client, "deviceId"))
            assertEquals(canonical, runBlocking { registry.activeDeviceId() })
            assertNull(field(client, "requestedDisconnect"))
            assertTrue("A refused promotion must keep the original producer owner", originalOwnerAtPromotion)
            setField(client, "didBond", true)
            setField(client, "connectHandshakeDone", true)
            (field(client, "confirmedNotifyChars") as MutableSet<UUID>).add(SyntheticStrap.WHOOP5_RESPONSE_CHAR)
            call(client, "replayPendingImuStopIfReady")
            drainUntil(client, "Original strap can retry its durable ECG Stop") {
                writes.map(::puffinCmdOf).containsAll(EcgCaptureStopLatch.REQUIRED_OFF_OPCODES)
            }
            return@withIsolatedSelection
        }
        assertTrue(switch.get())
        if (!retiring) assertSame(gatt, field(client, "gatt"))
        assertEquals(pinned, app.activeDeviceId)
        assertTrue(stop.hasPersistedStopPending(pinned))
        assertFalse(stop.hasPersistedStopPending(canonical))
        assertEquals("$pinned#$session", prefs.imuStopOwner)
        assertTrue(lease.holdsEcg(pinned, ticket))
        assertTrue("Stop evidence must stay with its owner until the pin is confirmed", originalOwnerAtPromotion)
        assertEquals(setOf(canonical, pinned), rows.keys)
    }

    @org.robolectric.annotation.Implements(BluetoothGatt::class)
    class ThrowingDisconnect : org.robolectric.shadows.ShadowBluetoothGatt() {
        @org.robolectric.annotation.Implementation override fun disconnect() { throw IllegalStateException("lost GATT") }
    }

    @Test @Config(shadows = [ThrowingDisconnect::class])
    fun round2K6M1_failedReplacementLeavesResetCounterAtZero() {
        val (client, _) = captureHistoryClient(mutableListOf())
        NoopPrefs.setHistoryAckEnabled(RuntimeEnvironment.getApplication(), true)
        setField(client, "historySelection", StrapNativeSession.activeSelection)
        setField(client, "historySampleOwner", field(client, "deviceId"))
        setField(client, "linkHasUnsettledHistoryAttempt", true)
        setField(client, "activeOffloadMode", com.noop.ble.offload.OffloadMode.ACK)
        setField(client, "offloadAckRevision", NoopPrefs.historyAckRevision())
        BleTestAccess.invokeMethod(client, "maybeAutoContinueBackfill", arrayOf(Boolean::class.java, Boolean::class.java), true, true)
        drainUntil(client, "throw retired the link") { field(client, "gatt") == null }
        assertEquals(0, field(client, "consecutiveAutoContinues"))
    }

    @Test fun round2K6M2_manualSyncDefersWhileReconOwnsFencedLink() {
        val (client, gatt) = captureHistoryClient(mutableListOf())
        setField(client, "linkHasUnsettledHistoryAttempt", true)
        val lease = field(client, "transferLease") as com.noop.mgcore.CaptureTransferLease
        val ticket = requireNotNull(lease.beginRecon(field(client, "deviceId") as String))
        client.syncNow()
        ShadowLooper.runUiThreadTasks()
        assertTrue(lease.holdsRecon(ticket))
        assertFalse(client.capturePriority.reserved.value)
        assertSame(gatt, field(client, "gatt"))
        assertTrue((field(client, "logBuffer") as Iterable<*>).any { "deferred" in it.toString() })
    }

    class RecoveryServiceApplication : com.noop.TestBleApplication() {
        // The launch fixture supplies the ready store and journal without starting native workers.
        override fun onCreate() = Unit
    }

    @Test
    @Config(application = RecoveryServiceApplication::class, shadows = [com.noop.widget.WidgetLaunchShadow::class])
    fun round2K6M4_locationPromotionAndDemotionRetainRenderedRecovery() = withIsolatedSelection {
        val app = RuntimeEnvironment.getApplication() as RecoveryServiceApplication
        com.noop.widget.WidgetLaunchShadow.snapshot = com.noop.widget.WidgetLaunchShadow.ready
        val variant = com.noop.BuildConfig.TIER + "Debug"
        val resources = java.io.File(
            "build/intermediates/processed_res/$variant/process${variant.replaceFirstChar { it.uppercase() }}Resources/out/resources-$variant.ap_",
        )
        check(resources.isFile) { "Missing processed resources for $variant" }
        android.content.res.AssetManager::class.java.getMethod("addAssetPath", String::class.java)
            .invoke(app.assets, resources.absolutePath)
        val shadow = org.robolectric.Shadows.shadowOf(app)
        shadow.grantPermissions(
            android.Manifest.permission.BLUETOOTH_CONNECT, android.Manifest.permission.BLUETOOTH_SCAN,
            android.Manifest.permission.ACCESS_FINE_LOCATION, android.Manifest.permission.POST_NOTIFICATIONS,
        )
        org.robolectric.Shadows.shadowOf(BluetoothAdapter.getDefaultAdapter()).setEnabled(true)
        val addr = "AA:BB:CC:DD:EE:10"
        NoopPrefs.setLastDevice(app, addr, WhoopModel.WHOOP5_MG)
        NoopPrefs.setBackgroundConnection(app, true)
        assertTrue(app.startupIdentity.commitWarmResolution(app.startupIdentity.captureGeneration(), "whoop-test", true, addr))
        assertTrue(com.noop.allowsExternalLiveAccess(app))
        assertTrue(StrapResume.eligible(app))
        val controller = org.robolectric.Robolectric.buildService(WhoopConnectionService::class.java)
        val service = controller.get()
        controller.create()
        // Keep the unsourced background analytics collector from overwriting the synthetic recovery.
        val gate = org.robolectric.util.ReflectionHelpers.getField<kotlinx.coroutines.sync.Mutex>(service, "notifyGate")
        check(gate.tryLock())
        try {
            WhoopConnectionService.start(app)
            val start = checkNotNull(shadow.nextStartedService)
            assertEquals(android.app.Service.START_STICKY, service.onStartCommand(start, 0, 1))
            ShadowLooper.runUiThreadTasks()
            val deviceType = android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            val locationType = android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            assertTrue(service.currentServiceState().isRunning)
            assertFalse(service.currentServiceState().hasLocationType)
            assertEquals(deviceType, service.foregroundServiceType)
            val state = app.ble.state.value
            val post = service.javaClass.getDeclaredMethod(
                "postNotification", java.lang.Boolean::class.java, java.lang.Integer::class.java,
                java.lang.Integer::class.java, StrapOperationalTruth.Status::class.java, Continuation::class.java,
            ).apply { isAccessible = true }
            runBlocking {
                suspendCoroutineUninterceptedOrReturn<Unit> { continuation ->
                    post.invoke(
                        service, state.charging, state.batteryPct?.let { kotlin.math.round(it).toInt() },
                        73, app.ble.strapOperationalTruth.value, continuation,
                    )
                }
            }
            val recovery = service.getString(com.noop.R.string.fgs_detail_recovery, 73)
            fun recoveryVisible(): Boolean {
                val notification = checkNotNull(org.robolectric.Shadows.shadowOf(service).lastForegroundNotification)
                return recovery in notification.extras.getCharSequence(android.app.Notification.EXTRA_TEXT).toString()
            }
            com.noop.location.GpsSession.start(1L, "Walking")
            ShadowLooper.runUiThreadTasks()
            assertTrue(service.currentServiceState().hasLocationType)
            assertEquals(deviceType or locationType, service.foregroundServiceType)
            assertTrue("Location promotion lost recovery", recoveryVisible())
            com.noop.location.GpsSession.stop()
            ShadowLooper.runUiThreadTasks()
            assertTrue(service.currentServiceState().isRunning)
            assertFalse(service.currentServiceState().hasLocationType)
            assertEquals(deviceType, service.foregroundServiceType)
            assertTrue("Location demotion lost recovery", recoveryVisible())
        } finally {
            com.noop.location.GpsSession.stop()
            controller.destroy()
            gate.unlock()
            if (app.isBleInitialized()) app.ble.shutdown()
        }
    }

    @Test fun round2K6M5_selectedRunningJournalProjectsControllerStopPending() = withIsolatedSelection {
        val owner = "whoop-5AM000123"
        val (client, _) = newConnectedMgClient(mutableListOf(), owner)
        client.commitActiveSelection(owner, true)
        ShadowLooper.runUiThreadTasks()
        val live = field(client, "_state") as MutableStateFlow<LiveState>
        live.value = live.value.copy(historyReady = true, subscriptionsReady = true)
        client.assembly.noteScore(owner, StrapOperationalTruth.Scoring.CURRENT)
        val truth = client.strapOperationalTruth
        drainUntil(client, "ready before recovered recording") { truth.value == StrapOperationalTruth.Status.READY }
        assertTrue(client.assembly.probes.ecgCaptureStopLatch.onStartRequested(owner))
        client.claspEcg.reflectLatch()
        assertTrue(client.claspEcg.blocksHistory)
        assertFalse(client.assembly.probes.ecgCaptureStopLatch.hasPersistedStopPending(owner))
        drainUntil(client, "selected controller must project unconfirmed Stop") { truth.value == StrapOperationalTruth.Status.ECG_STOP }
    }

    @Test fun round3K6M5_armingBlocksOperationalReadiness() = checkSelectedEcgBlocker(recovered = false)

    @Test fun round3K6M5_runningWithoutEcgLeaseBlocksOperationalReadiness() = checkSelectedEcgBlocker(recovered = true)

    private fun checkSelectedEcgBlocker(recovered: Boolean) = withIsolatedSelection {
        val owner = "whoop-5AM000123"
        val writes = mutableListOf<ByteArray>()
        val (client, _) = newConnectedMgClient(writes, owner)
        client.commitActiveSelection(owner, true)
        ShadowLooper.runUiThreadTasks()
        val live = field(client, "_state") as MutableStateFlow<LiveState>
        live.value = live.value.copy(historyReady = true, subscriptionsReady = true)
        client.assembly.noteScore(owner, StrapOperationalTruth.Scoring.CURRENT)
        val truth = client.strapOperationalTruth
        drainUntil(client, "selected and ready") { truth.value == StrapOperationalTruth.Status.READY }
        if (recovered) {
            assertNotNull(lease(client).beginRecon(owner))
            assertTrue(client.assembly.probes.ecgCaptureStopLatch.onStartRequested(owner))
            client.setActiveDeviceId(owner)
            ShadowLooper.runUiThreadTasks()
            assertFalse(lease(client).holdsEcg(owner))
            assertEquals(CapturePhase.Idle, client.claspEcg.state.value.phase)
        } else {
            PuffinExperiment.from(RuntimeEnvironment.getApplication()).ecgEnabled = true
            client.claspEcg.start()
            assertEquals(CapturePhase.Arming, client.claspEcg.state.value.phase)
        }
        assertTrue(client.claspEcg.blocksHistory)
        beginHistory(client, BackfillTrigger.MANUAL)
        assertFalse(client.state.value.backfilling)
        val status = runBlocking { kotlinx.coroutines.withTimeoutOrNull(3000) { truth.first { it != StrapOperationalTruth.Status.READY } } }
        assertNotNull("Selected ECG history blocker must replace READY", status)
        assertFalse(client.assembly.probes.ecgCaptureStopLatch.hasPersistedStopPending(owner))
        assertTrue(writes.none { puffinCmdOf(it) in EcgCaptureStopLatch.REQUIRED_OFF_OPCODES })
    }

    @Test fun round3K6M6_reselectionDuringBeginRetiresUnboundAttemptWithoutWireKick() = withIsolatedSelection {
        val writes = mutableListOf<ByteArray>()
        val (client, _) = captureHistoryClient(writes)
        val owner = field(client, "deviceId") as String
        client.commitActiveSelection(owner, true)
        val sync = field(client, "sync") as HistorySync
        val ledger = client.historyOffloadLedger
        val oldEpoch = StrapNativeSession.activeSelection
        client.historyOffloadLedger = object : com.noop.ble.offload.HistoryOffloadLedger by ledger {
            override fun startAttempt(attempt: OffloadAttempt): Long =
                ledger.startAttempt(attempt).also { client.commitActiveSelection(owner, true) }
        }
        beginHistory(client, BackfillTrigger.CONNECT)
        assertNotSame(oldEpoch, StrapNativeSession.activeSelection)
        assertNull(sync.activeIdentity)
        ShadowLooper.idleMainLooper(2100, TimeUnit.MILLISECONDS)
        drainWrites(client)
        assertTrue("Unbound attempt sent a history kick", writes.none { puffinCmdOf(it) == CommandNumber.SEND_HISTORICAL_DATA.rawValue })
        assertFalse(client.state.value.backfilling)
        assertNull(lease(client).owner)
        assertFalse(client.state.value.historyCaptureBlocked)
        val attempt = requireNotNull(ledger.latestAttempt())
        assertEquals(com.noop.ble.offload.OffloadEnd.ABORTED, attempt.end)
        assertEquals(0, attempt.frames)
    }

    @Test fun round4K6M7_reselectionBeforeRangeFallbackAbortsWithoutKick() = checkRetiredKick(queued = false)

    @Test fun round4K6M7_reselectionBeforeQueueDrainAbortsWithoutKick() = checkRetiredKick(queued = true)

    @Test fun round5K6M7_retiredBusyKickAbortsAtDeadline() = withIsolatedSelection {
        val writes = mutableListOf<ByteArray>()
        val (client, _) = captureHistoryClient(writes)
        var elapsed = 10_000L
        client.assembly.diagnostics.diagnosticElapsedClock = { elapsed }
        val owner = field(client, "deviceId") as String
        client.commitActiveSelection(owner, true)
        beginHistory(client, BackfillTrigger.CONNECT)
        drainWrites(client)
        (field(client, "gattOps") as CapturingGattOps).accept = false
        call(client, "sendHistoricalKick")
        val held = requireNotNull(field(client, "pendingRetry"))
        assertEquals(CommandNumber.SEND_HISTORICAL_DATA, field(held, "cmd"))
        assertEquals(1, writes.count { puffinCmdOf(it) == CommandNumber.SEND_HISTORICAL_DATA.rawValue })
        val submissions = writes.size
        client.commitActiveSelection(owner, true)
        elapsed = (field(held, "busySinceMs") as Long) + GattQueue.BUSY_WINDOW_MS
        call(client, "drainWriteQueue")
        assertEquals(submissions, writes.size)
        assertNull(field(client, "pendingRetry"))
        assertFalse("Retired BUSY kick left history running", client.state.value.backfilling)
        assertNull((field(client, "sync") as HistorySync).activeIdentity)
        assertNull(lease(client).owner)
        assertFalse(client.state.value.historyCaptureBlocked)
        assertFalse(client.state.value.writeStalled)
        assertEquals(com.noop.ble.offload.OffloadEnd.ABORTED, client.historyOffloadLedger.latestAttempt()?.end)
    }

    private fun checkRetiredKick(queued: Boolean) = withIsolatedSelection {
        val writes = mutableListOf<ByteArray>()
        val (client, _) = captureHistoryClient(writes)
        val owner = field(client, "deviceId") as String
        client.commitActiveSelection(owner, true)
        beginHistory(client, BackfillTrigger.CONNECT)
        val bf = field(client, "sync") as HistorySync
        val attempt = requireNotNull(bf.activeIdentity)
        assertTrue(bf.ownsSelection(attempt))
        if (queued) {
            // The range write still owns the GATT slot when the transfer is enqueued.
            call(client, "sendHistoricalKick")
            assertTrue((field(client, "writeQueue") as java.util.Queue<*>).any {
                field(it!!, "cmd") == CommandNumber.SEND_HISTORICAL_DATA
            })
        }
        client.commitActiveSelection(owner, true)
        assertFalse(bf.ownsSelection(attempt))
        ShadowLooper.idleMainLooper(2100, TimeUnit.MILLISECONDS)
        drainWrites(client)
        assertTrue("Retired selection sent a history kick", writes.none { puffinCmdOf(it) == CommandNumber.SEND_HISTORICAL_DATA.rawValue })
        assertNull(bf.activeIdentity)
        assertNull(lease(client).owner)
        assertFalse(client.state.value.backfilling)
        assertFalse(client.state.value.historyCaptureBlocked)
        assertEquals(com.noop.ble.offload.OffloadEnd.ABORTED, client.historyOffloadLedger.latestAttempt()?.end)
    }

    /** Legacy probes complete the same off-main durable journal handoff as the capture screen. */
    private fun startEcgProbe(client: WhoopBleClient) {
        val ctx = RuntimeEnvironment.getApplication()
        setField(client.claspEcg, "archive", com.noop.data.mg.ClaspEcgArchive(ctx, client.claspEcg.index, openCore = {}))
        client.ecgStartCapture()
        val deadline = System.nanoTime() + hangGuardNs
        while ((field(client.claspEcg, "preparing") == true || (field(client.claspEcg, "cleaningUnsent") as Set<*>).isNotEmpty()) &&
            System.nanoTime() < deadline) {
            ShadowLooper.runUiThreadTasks()
            Thread.yield()
        }
        assertFalse("ECG journal handoff still preparing", field(client.claspEcg, "preparing") == true)
    }

    private fun drainWrites(client: WhoopBleClient) {
        val queue = field(client, "writeQueue") as java.util.Queue<*>
        val drain = { c: WhoopBleClient -> c.assembly.drainWriteQueue() }
        val callback = field(client, "gattCallback") as android.bluetooth.BluetoothGattCallback
        fun finishWrite() {
            val ch = field(client, "expectedWrite") as? BluetoothGattCharacteristic
            val link = field(client, "gatt") as? BluetoothGatt
            if (link != null && ch != null && field(client, "writeInFlight") == true) {
                callback.onCharacteristicWrite(link, ch, BluetoothGatt.GATT_SUCCESS)
            } else {
                setField(client, "writeInFlight", false)
            }
        }
        var guard = 0
        while ((queue.isNotEmpty() || field(client, "pendingRetry") != null || field(client, "writeInFlight") == true) && guard++ < 1000) {
            finishWrite()
            ShadowLooper.idleMainLooper()
            drain(client)
        }
    }

    private fun verificationGet(client: WhoopBleClient, writes: List<ByteArray>, opcode: Int = 121): Int {
        drainWrites(client)
        ShadowLooper.idleMainLooper(200, TimeUnit.MILLISECONDS)
        drainWrites(client)
        assertEquals(opcode, puffinCmdOf(writes.last()))
        return puffinSeqOf(writes.last())
    }

    private fun deliverWhoop5Response(client: WhoopBleClient, gatt: BluetoothGatt, frame: ByteArray) {
        val cb = field(client, "gattCallback") as android.bluetooth.BluetoothGattCallback
        val respChar = BluetoothGattCharacteristic(
            SyntheticStrap.WHOOP5_RESPONSE_CHAR,
            BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            0,
        )
        cb.onCharacteristicChanged(gatt, respChar, frame)
    }

    private fun deliverWhoop5Data(client: WhoopBleClient, gatt: BluetoothGatt, frame: ByteArray) {
        val cb = field(client, "gattCallback") as android.bluetooth.BluetoothGattCallback
        val dataChar = BluetoothGattCharacteristic(
            SyntheticStrap.WHOOP5_DATA_CHAR,
            BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            0,
        )
        cb.onCharacteristicChanged(gatt, dataChar, frame)
    }

    private fun puffinCmdOf(frame: ByteArray): Int = frame[10].toInt() and 0xFF
    private fun puffinSeqOf(frame: ByteArray): Int = frame[9].toInt() and 0xFF

    private fun buildWhoop5R17Frame(seq: Long = 1L, sampleCount: Int = 10): ByteArray {
        val inner = ByteArray(26 + sampleCount * 2)
        inner[0] = Whoop5Ecg.RAW_RECORD_TYPE.toByte() // 43
        inner[1] = Whoop5Ecg.R17_REVISION.toByte()    // 17
        putU32Le(inner, 3, seq)
        putU32Le(inner, 7, 1_760_000_000L + seq)
        inner[13] = 3 // HIGH quality
        inner[14] = 0x0A // presence + state 1
        inner[24] = (sampleCount and 0xFF).toByte()
        inner[25] = ((sampleCount ushr 8) and 0xFF).toByte()
        return sealWhoop5Frame(inner)
    }

    private fun field(obj: Any, name: String): Any? =
        BleTestAccess.getField<Any?>(obj, name)

    private fun setField(obj: Any, name: String, value: Any?) {
        BleTestAccess.setField(obj, name, value)
    }

    @Test fun rcH21_recordedAliasAndTokenBoundaries() {
        val family = DeviceFamily.WHOOP5
        val frame = recordedEnd()
        val recordedToken = EndToken.parse(frame, family)!!
        assertEquals(112193L, recordedToken.trim)
        assertEquals(16L, recordedToken.secondWord)
        assertTrue(recordedToken.hasSecondWord)
        val badHeader = SyntheticStrap.corruptHeaderCrc(frame)
        val samples = mutableListOf<String>()
        val emitted = com.noop.protocol.Reassembler(family).feedTimed(badHeader, 1) {
            samples += HistoryEndDiagnostic().inspect(it, family)!!
        }
        assertTrue("no frame, and only the mark that something was lost here", emitted.all { it.bytes.isEmpty() })
        assertTrue(samples.single().contains("integrity=rejected"))
        val trailerSubtype = (0..255).asSequence().map { sealWhoop5Frame(byteArrayOf(49, it.toByte())) }
            .first { it[10].toInt() == 2 }
        assertNull(com.noop.protocol.HistoryMetadata.subtype(trailerSubtype, family))
        assertFalse(EndToken.isEndEnvelope(trailerSubtype, family))
        val trim = 0xfffffff1L
        for (type in listOf(49, 56)) for (size in listOf(28, 29, 32, 33, 36)) {
            val end = buildWhoop5HistoryEnd(size - 12, 1_760_000_000L, trim, type)
            assertTrue(EndToken.isEndEnvelope(end, family))
            val token = EndToken.parse(end, family)
            if (size == 28) {
                assertNull(token)
            } else {
                assertEquals(trim, token!!.trim)
                assertEquals(if (size < 33) 4 else 8, token.wireTokenBytes)
                assertEquals(size >= 33, token.hasSecondWord)
            }
            for (bad in listOf(SyntheticStrap.corruptPayloadCrc(end), end.copyOf(end.size - 1))) {
                assertNull(EndToken.parse(bad, family))
                assertTrue(HistoryEndDiagnostic().inspect(bad, family)!!.contains("integrity=rejected"))
            }
            val unknown = sealWhoop5Frame(end.copyOfRange(8, end.size - 4).also { it[2] = 99 })
            assertFalse(EndToken.isEndEnvelope(unknown, family))
            assertNull(EndToken.parse(unknown, family))
            assertTrue(HistoryEndDiagnostic().inspect(unknown, family)!!.contains("reason=unknown-subtype"))
        }
        val arbitrary = ByteArray(100).also {
            it[0] = 49
            it[2] = 99
            "AA:11:BB:22:CC:33".toByteArray().copyInto(it, 8)
            byteArrayOf(0xaa.toByte(), 0x11, 0xbb.toByte(), 0x22, 0xcc.toByte(), 0x33).copyInto(it, 35)
            "WBB5AP05".toByteArray().copyInto(it, 48)
        }
        assertEquals("Backfill: metadata rawType=49 subtype=99 declaredLen=112 actualLen=112 " +
            "limit=108 tokenBytes=87 integrity=ok reason=unknown-subtype",
            HistoryEndDiagnostic().inspect(sealWhoop5Frame(arbitrary), family))
    }

    @Test fun rcH21_onlyOptedInDurableFullTokensReachGatt() {
        val recorded = recordedEnd()
        val full56 = sealWhoop5Frame(recorded.copyOfRange(8, recorded.size - 4).also { it[0] = 56 })
        val now = System.currentTimeMillis() / 1000 - 60
        val short = listOf(49, 56).map { buildWhoop5HistoryEnd(17, now, 112193, it) }
        for (end in listOf(recorded, full56) + short) for (enabled in listOf(false, true)) {
            val writes = mutableListOf<ByteArray>()
            val (client, gatt) = captureHistoryClient(writes)
            if (enabled) NoopPrefs.setHistoryAckEnabled(RuntimeEnvironment.getApplication(), true)
            beginHistory(client, BackfillTrigger.CONNECT)
            ShadowLooper.idleMainLooper(2100, TimeUnit.MILLISECONDS)
            drainWrites(client)
            val expectedRecords = com.noop.core.HistoryAdmission.declaredWireFrameCount(end, whoop5 = true)?.toInt() ?: 1
            for (seq in 1..expectedRecords) {
                deliverWhoop5Data(
                    client,
                    gatt,
                    SyntheticStrapHistory.buildR18HistoricalRecord(seq.toLong(), now - (expectedRecords - seq), 65),
                )
            }
            deliverWhoop5Response(client, gatt, end)
            val job = field(client, "lastBackfillDrainJob") as kotlinx.coroutines.Job
            drainUntil(client, "history persisted") { job.isCompleted }
            val row = client.historyOffloadLedger.latestAttempt()!!.chunkRows.single()
            assertEquals(112193L, row.trim)
            assertNotNull(row.rawBatchId)
            val acks = writes.filter { puffinCmdOf(it) == 23 }
            if (enabled && end.size == 36) {
                val ack = acks.single()
                assertTrue(Framing.verifyFrame(ack, DeviceFamily.WHOOP5).ok)
                assertEquals(24, ack.size)
                assertArrayEquals(byteArrayOf(1) + recorded.copyOfRange(21, 29), ack.copyOfRange(11, 20))
                assertEquals("sent", row.ackDisposition)
            } else {
                assertTrue(acks.isEmpty())
            }
        }
    }

    @Test fun rcH21_fullRecordedEndWithOptInIsNotToldWhenTheCoreHoldsItsBlock() {
        val writes = mutableListOf<ByteArray>()
        val (client, gatt) = captureHistoryClient(writes)
        NoopPrefs.setHistoryAckEnabled(RuntimeEnvironment.getApplication(), true)
        client.historyCore = HistoryCoreStandIn().apply { holds += "cursorNotStored" }
        beginHistory(client, BackfillTrigger.CONNECT)
        ShadowLooper.idleMainLooper(2100, TimeUnit.MILLISECONDS)
        drainWrites(client)
        deliverWhoop5Response(client, gatt, recordedEnd())
        val drain = field(client, "lastBackfillDrainJob") as kotlinx.coroutines.Job
        drainUntil(client, "failed core proof recorded") { drain.isCompleted }
        assertEquals("cursorNotStored", client.historyOffloadLedger.latestAttempt()!!.chunkRows.single().withheldReason)
        assertReceiveOnlyWrites(writes)
    }

    @Test fun rcH21_aFrameThatOutlivesItsSyncChangesNothingInTheNextOne() = runBlocking {
        val now = System.currentTimeMillis() / 1000 - 60
        val frames = listOf(recordedEnd(),
            SyntheticStrapHistory.buildMetadataFrame(MetadataType.HISTORY_START, 1, now, ByteArray(8)),
            SyntheticStrapHistory.buildMetadataFrame(MetadataType.HISTORY_COMPLETE, 2, now, ByteArray(8)),
            SyntheticStrapHistory.buildR18HistoricalRecord(1, now, 65))
        for (frame in frames) {
            val ledger = InMemoryHistoryOffloadLedger()
            val core = HistoryCoreStandIn()
            val sync = syncOf(core, "original", ledger)
            val late = requireNotNull(sync.bind(frame))
            sync.linkEnded()
            sync.deviceId = "replacement"
            assertTrue(sync.beginFor(ledger))
            assertNull(sync.ingest(late))
            assertTrue(sync.isRunning)
            assertEquals(0, sync.totals.blocks)
            assertTrue(core.frames.isEmpty())
            assertTrue(ledger.latestAttempt()!!.chunkRows.isEmpty())
        }
    }

    @Test fun rcH21_aSyncThatBeginsWhileTheCoreStoresInheritsNothing() = runBlocking {
        val now = System.currentTimeMillis() / 1000 - 60
        val console = sealWhoop5Frame(byteArrayOf(50, 1, 0) + ByteArray(16))
        for (frame in listOf(SyntheticStrapHistory.buildR18HistoricalRecord(1, now, 65), console)) {
            lateinit var sync: HistorySync
            var acks = 0
            val ledger = InMemoryHistoryOffloadLedger()
            val core = HistoryCoreStandIn()
            sync = syncOf(core, ledger = ledger, tell = { acks++; AckDisposition.SENT })
            core.whileWaiting = {
                core.whileWaiting = {}
                sync.linkEnded()
                assertTrue(sync.beginFor(ledger))
            }
            sync.give(frame)
            sync.give(recordedEnd())
            assertEquals(0, acks)
            assertTrue("the next one runs", sync.isRunning)
            assertEquals(0, sync.totals.blocks)
            assertEquals(0, sync.totals.rows)
            assertEquals(0, sync.totals.records)
            assertFalse(sync.totals.isStalled)
            assertTrue(ledger.latestAttempt()!!.chunkRows.isEmpty())
        }
    }

    @Test fun rcH21_aSyncThatBeginsWhenTheRowsAreCountedInheritsNothing() = runBlocking {
        val receipts = mutableListOf<Int>()
        val ledger = InMemoryHistoryOffloadLedger()
        val sync = syncOf(HistoryCoreStandIn(), ledger = ledger)
        sync.give(SyntheticStrapHistory.buildR18HistoricalRecord(1, System.currentTimeMillis() / 1000 - 60, 65))
        sync.ingest(requireNotNull(sync.bind(recordedEnd()))) {
            receipts += 1
            sync.linkEnded()
            assertTrue(sync.beginFor(ledger))
        }
        assertEquals(listOf(1), receipts)
        assertEquals(0, sync.totals.records)
        assertEquals(0, sync.totals.rows)
        assertEquals(0, sync.totals.blocks)
        assertTrue(ledger.latestAttempt()!!.chunkRows.isEmpty())
    }

    @Test fun rcH21_metadataCannotReachOrdinaryExtendedBatteryDumpOrComparisonCache() {
        val (client, gatt) = captureHistoryClient(mutableListOf())
        val prefs = NoopPrefs.of(RuntimeEnvironment.getApplication())
        val sentinel = "ab:cd:ef:01:23:45"
        val binary = byteArrayOf(0x3a, 0x4b, 0x5c, 0x6d, 0x7e, 0x2f)
        for (type in listOf(49, 56)) {
            val raw = sealWhoop5Frame(ByteArray(52).also {
                it[0] = type.toByte(); it[2] = 98
                binary.copyInto(it, 10); sentinel.toByteArray().copyInto(it, 20)
            })
            assertEquals(64, raw.size)
            assertTrue(Framing.verifyFrame(raw, DeviceFamily.WHOOP5).ok)
            deliverWhoop5Response(client, gatt, raw)
        }
        val log = (field(client, "logBuffer") as Iterable<*>).joinToString("\n").lowercase()
        for (type in listOf(49, 56)) assertTrue(log.contains("metadata rawtype=$type subtype=98"))
        for (value in listOf("extended-battery probe", "3a4b5c6d7e2f", "3a 4b 5c 6d 7e 2f", sentinel,
                sentinel.toByteArray().joinToString("") { "%02x".format(it) })) assertFalse(log.contains(value))
        assertNull(client.extendedBatteryProbe.value)
        assertFalse(prefs.contains("noop.592.prevPayload"))
        val response = buildWhoop5CommandResponse(98, 1, binary, 1)
        deliverWhoop5Response(client, gatt, SyntheticStrap.corruptPayloadCrc(response))
        assertNull(client.extendedBatteryProbe.value)
        deliverWhoop5Response(client, gatt, response)
        assertNotNull(client.extendedBatteryProbe.value)
        assertTrue(prefs.contains("noop.592.prevPayload"))
    }

    @Test fun rcH21_featureFlagWalkIgnoresMetadataAndCorruptReplies() {
        val writes = mutableListOf<ByteArray>()
        val (client, gatt) = captureHistoryClient(writes)
        val centre = TestCentre.from(RuntimeEnvironment.getApplication())
        centre.activate(TestDomain.CONNECTION)
        val sentinel = byteArrayOf(0x3a, 0x4b, 0x5c, 0x6d, 0x7e, 0x2f)
        try {
            client.probeFeatureFlags()
            drainWrites(client)
            val waiting = client.featureFlagProbe.value
            assertNotNull(waiting)
            assertEquals(listOf(117), writes.map(::puffinCmdOf))
            for (op in listOf(117, 118)) {
                for (type in listOf(49, 56)) {
                    val frame = sealWhoop5Frame(ByteArray(52).also {
                        it[0] = type.toByte()
                        it[2] = op.toByte()
                        sentinel.copyInto(it, 20)
                    })
                    assertTrue(Framing.verifyFrame(frame, DeviceFamily.WHOOP5).ok)
                    deliverWhoop5Response(client, gatt, frame)
                    val lines = (field(client, "logBuffer") as Iterable<*>).joinToString("\n").lowercase()
                    assertTrue(lines.contains("metadata rawtype=$type subtype=$op"))
                    assertFalse(lines.contains("3a 4b 5c 6d 7e 2f"))
                    assertFalse(lines.contains("3a4b5c6d7e2f"))
                    assertEquals(waiting, client.featureFlagProbe.value)
                }
                val record = if (op == 117) byteArrayOf(1, 2, 0) else byteArrayOf(1, -1, 0)
                val reply = buildWhoop5CommandResponse(op, 1, record, puffinSeqOf(writes.last()))
                deliverWhoop5Response(client, gatt, SyntheticStrap.corruptPayloadCrc(reply))
                assertEquals(waiting, client.featureFlagProbe.value)
                deliverWhoop5Response(client, gatt, reply)
                drainWrites(client)
            }
            assertEquals(listOf(117, 118), writes.map(::puffinCmdOf))
            val report = requireNotNull(client.featureFlagProbe.value)
            assertTrue(report.contains("START_FF_KEY_EXCHANGE(117) → revision=1 count=2 result=SUCCESS(1)"))
            assertTrue(report.contains("Stop code: endMarker"))
            assertReceiveOnlyWrites(writes)
        } finally { centre.deactivate(TestDomain.CONNECTION) }
    }

    @Test fun rcH21_successorCompleteSurvivesThePreviousDrainsLateRelease() {
        val writes = mutableListOf<ByteArray>()
        val (client, gatt) = captureHistoryClient(writes)
        val posted = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        client.assembly.livePersistence.afterHistoryCompletePosted = { posted.complete(Unit); release.await() }
        fun complete(seq: Int) = deliverWhoop5Response(client, gatt, SyntheticStrapHistory.buildMetadataFrame(
            MetadataType.HISTORY_COMPLETE, seq, System.currentTimeMillis() / 1000, ByteArray(8)))
        fun drain() = field(client, "lastBackfillDrainJob") as kotlinx.coroutines.Job
        beginHistory(client, BackfillTrigger.CONNECT)
        ShadowLooper.idleMainLooper(2100, TimeUnit.MILLISECONDS)
        drainWrites(client)
        complete(1)
        val firstDrain = drain()
        try {
            drainUntil(client, "first completion retired") { posted.isCompleted && !client.state.value.backfilling }
            client.syncNow()
            ShadowLooper.runUiThreadTasks()
            ShadowLooper.idleMainLooper(2100, TimeUnit.MILLISECONDS)
            drainWrites(client)
            assertEquals(2, writes.count { puffinCmdOf(it) == 22 })
            complete(2)
            assertFalse(firstDrain.isCompleted)
            assertNotSame(firstDrain, drain())
        } finally { release.complete(Unit) }
        drainUntil(client, "successor completed on the same link") { drain().isCompleted && !client.state.value.backfilling }
        assertFalse(client.state.value.historyCaptureBlocked)
        assertNull(lease(client).owner)
        assertEquals(BackfillTrigger.MANUAL, field(client, "historyTrigger"))
        assertReceiveOnlyWrites(writes)
    }

    private fun recordedEnd(): ByteArray {
        val cases = org.json.JSONObject(javaClass.getResourceAsStream("/frame_integrity_oracle.json")!!
            .bufferedReader().use { it.readText() }).getJSONArray("cases")
        val recording = (0 until cases.length()).map { cases.getJSONObject(it) }
            .single { it.getString("name") == "w5_meta_history_end_valid" }
        return recording.getString("hex").chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    }

    private fun captureHistoryClient(writes: MutableList<ByteArray>, repo: com.noop.data.WhoopRepository? = null): Pair<WhoopBleClient, BluetoothGatt> {
        val ctx = RuntimeEnvironment.getApplication()
        NoopPrefs.of(ctx).edit().clear().commit()
        // Robolectric uses a bare Application. Give capture the same live admission owner
        // that NoopApplication supplies to the radio and to the history writer.
        val pair = newConnectedMgClient(writes, memoryHistory = true, historyRepo = repo,
            writerAdmission = com.noop.ProcessWriterAdmission())
        pair.first.historyOffloadLedger = InMemoryHistoryOffloadLedger()
        pair.first.rawOutbox = com.noop.data.raw.InMemoryRawOutbox()
        setField(pair.first, "connectHandshakeDone", true)
        return pair
    }

    private fun beginHistory(client: WhoopBleClient, trigger: BackfillTrigger) {
        BleTestAccess.invokeMethod(client, "beginBackfill", arrayOf(BackfillTrigger::class.java), trigger)
    }

    private fun assertReceiveOnlyWrites(writes: List<ByteArray>) {
        val ops = writes.map(::puffinCmdOf)
        assertFalse("Disallowed write in $ops", ops.any {
            it == 23 || CommandSendPolicy.isForbidden(it) || CommandSendPolicy.isPersistentSettingWrite(it)
        })
    }

    @Test fun rcH21_burstBanksOneChunkAndEndsLocallyBeforeIdleWithoutOpeningCapture() {
        val writes = mutableListOf<ByteArray>()
        val (client, gatt) = captureHistoryClient(writes)
        beginHistory(client, BackfillTrigger.CONNECT)
        ShadowLooper.idleMainLooper(2100, TimeUnit.MILLISECONDS)
        drainWrites(client)
        val now = System.currentTimeMillis() / 1000L - 120L
        repeat(33) { i ->
            deliverWhoop5Data(client, gatt, SyntheticStrapHistory.buildR18HistoricalRecord(i + 1L, now + i, 64))
        }
        repeat(5) { i ->
            if (i > 0) ShadowLooper.idleMainLooper(2, TimeUnit.SECONDS)
            deliverWhoop5Response(client, gatt, buildWhoop5HistoryEnd(24, now + 33, 456, 49, i))
            val job = field(client, "lastBackfillDrainJob") as kotlinx.coroutines.Job
            drainUntil(client, "END drained") { job.isCompleted }
        }
        val sync = field(client, "sync") as HistorySync
        assertEquals(33, sync.totals.records)
        assertEquals(33, sync.totals.framesInRawCopy)
        assertEquals(1, sync.totals.blocks)
        assertEquals(4, sync.endRepeats)
        // Keep the post-attempt range read queued until the user requests the new link.
        setField(client, "writeInFlight", true)
        assertTrue(client.state.value.backfilling)
        ShadowLooper.idleMainLooper(5, TimeUnit.SECONDS)
        assertFalse(client.state.value.backfilling)
        assertFalse("clean peek-repeat-limit must NOT latch SYNC FENCED", client.state.value.historyCaptureBlocked)
        assertNull(client.state.value.lastSyncAt)
        val lines = (field(client, "logBuffer") as Iterable<*>).map(Any?::toString)
        val diagnostic = lines.single { it.contains("Backfill: metadata rawType=49") }
        assertTrue(diagnostic.contains("subtype=2 declaredLen=36 actualLen=36 limit=32 tokenBytes=11 integrity=ok reason=padded-token"))
        assertTrue(lines.any { it.contains("reason=peek-repeat-limit") && it.contains("rawCopy=33 repeats=4") })
        assertEquals(1, writes.count { puffinCmdOf(it) == 22 })
        assertTrue((field(client, "writeQueue") as java.util.Queue<*>).isNotEmpty())
        val beforeManual = writes.size
        NoopPrefs.setHistoryAckEnabled(RuntimeEnvironment.getApplication(), true)
        // Verify fenced manual replacement when link genuinely has an unsettled attempt.
        setField(client, "linkHasUnsettledHistoryAttempt", true)
        client.syncNow()
        ShadowLooper.runUiThreadTasks()
        drainWrites(client)
        assertTrue(client.capturePriority.reserved.value)
        assertTrue(writes.drop(beforeManual).none { puffinCmdOf(it) in listOf(22, 23, 34) })
        val fresh = mutableListOf<ByteArray>()
        val successor = verifyPendingManualReplacement(client, gatt, fresh)
        assertEquals(1, fresh.count { puffinCmdOf(it) == 34 })
        val body = SyntheticStrap.dataRangeBody(43, 900, 40, 0, 1024, 1400, List(4) { now to it.toLong() })
        val seq = puffinSeqOf(fresh.single { puffinCmdOf(it) == 34 })
        deliverWhoop5Response(client, successor, buildWhoop5CommandResponse(34, 1, body, seq))
        drainWrites(client)
        assertEquals(1, fresh.count { puffinCmdOf(it) == 22 })
        assertEquals("manual", client.historyOffloadLedger.latestAttempt()!!.trigger)
        assertTrue(writes.drop(beforeManual).none { puffinCmdOf(it) in listOf(22, 23, 34) })
        assertReceiveOnlyWrites(writes + fresh)
    }

    @Test fun dueOrdinaryTriggersDedupeASampledFencedHeadWithoutReplacingTheLink() {
        val writes = mutableListOf<ByteArray>()
        val (client, link) = captureHistoryClient(writes)
        retainedChunk(client, link, writes)
        BleTestAccess.invokeMethod(client, "exitBackfilling", arrayOf(String::class.java), "peek-repeat-limit")
        assertFalse("clean peek-repeat-limit must NOT latch SYNC FENCED", client.state.value.historyCaptureBlocked)
        // Simulate a genuinely fenced link with an already-sampled MG head before testing fenced dedupe.
        setField(client, "linkHasUnsettledHistoryAttempt", true)
        client.assembly.projection._state.value = client.assembly.projection._state.value.copy(historyCaptureBlocked = true)
        val historyWrites = writes.count { puffinCmdOf(it) == 22 }
        for (trigger in listOf(BackfillTrigger.PERIODIC, BackfillTrigger.FOREGROUND, BackfillTrigger.STRAP)) {
            setField(client, "lastBackfillAtMs", -86_400_000L)
            sync(client, trigger)
            drainWrites(client)
            assertFalse(client.capturePriority.reserved.value)
            assertTrue((field(client, "lastBackfillAtMs") as Long) >= 0L)
            assertTrue(client.state.value.historyCaptureBlocked)
        }
        assertEquals(historyWrites, writes.count { puffinCmdOf(it) == 22 })
        assertReceiveOnlyWrites(writes)
    }

    private fun verifyPendingManualReplacement(client: WhoopBleClient, gatt: BluetoothGatt,
        fresh: MutableList<ByteArray>): BluetoothGatt {
        val successor = openPendingManualReplacement(client, gatt, fresh)
        client.assembly.linkEvent(LinkInput.EncryptedResult(false, protocolAcknowledged = true))
        client.assembly.linkEvent(LinkInput.HandshakeReady())
        org.robolectric.Shadows.shadowOf(successor.device).setBondState(android.bluetooth.BluetoothDevice.BOND_BONDED)
        client.assembly.onStrapEventBond("BLE_BONDED", replayedOffload = false)
        drainWrites(client)
        assertFalse(client.capturePriority.reserved.value)
        return successor
    }

    @Test fun automaticMgRecoveryWaitsForDisAfterHello() {
        fun openRecoveryWithoutDis(
            client: WhoopBleClient,
            old: BluetoothGatt,
            fresh: MutableList<ByteArray>,
        ): Pair<BluetoothGatt, android.bluetooth.BluetoothGattCallback> {
            val callback = field(client, "gattCallback") as android.bluetooth.BluetoothGattCallback
            callback.onConnectionStateChange(old, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_DISCONNECTED)
            val successor = field(client, "gatt") as BluetoothGatt
            assertNotSame(old, successor)
            assertEquals(old.device.address, successor.device.address)
            setField(client, "gattOps", CapturingGattOps(fresh))
            callback.onConnectionStateChange(successor, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
            finishReplacementDiscovery(client, successor, callback)
            setField(client, "cmdCharacteristic", BluetoothGattCharacteristic(SyntheticStrap.WHOOP5_CMD_CHAR, 0, 0))
            setField(client, "connectedFamily", DeviceFamily.WHOOP5)
            client.assembly.linkEvent(LinkInput.EncryptedResult(false, protocolAcknowledged = true))
            client.assembly.linkEvent(LinkInput.HandshakeReady())
            org.robolectric.Shadows.shadowOf(successor.device).setBondState(android.bluetooth.BluetoothDevice.BOND_BONDED)
            client.assembly.onStrapEventBond("BLE_BONDED", replayedOffload = false)
            drainWrites(client)
            return successor to callback
        }

        // 1. CONNECT tick landing after HELLO but before DIS preserves reservation; valid DIS triggers exactly 1 history request.
        run {
            val writes = mutableListOf<ByteArray>()
            val (client, old) = captureHistoryClient(writes)
            client.assembly.history.linkHasUnsettledHistoryAttempt = true
            client.assembly.history.historySampleOwner = client.assembly.deviceId
            client.assembly.history.historySelection = StrapNativeSession.activeSelection
            setField(client, "lastBackfillAtMs", android.os.SystemClock.elapsedRealtime() - 3_600_000L)
            assertTrue(client.assembly.replaceFencedLink(screen = null, retry = null, trigger = BackfillTrigger.CONNECT))
            assertTrue(client.capturePriority.reserved.value)
            assertTrue(client.capturePriority.backgroundRecovery.value)

            val fresh = mutableListOf<ByteArray>()
            val (successor, callback) = openRecoveryWithoutDis(client, old, fresh)
            assertEquals(com.noop.protocol.Whoop5Variant.UNKNOWN, client.whoop5Variant())
            assertTrue("Reservation must survive HELLO/bond before DIS", client.capturePriority.reserved.value)
            assertTrue("Zero history requests may precede MG attestation", fresh.none { puffinCmdOf(it) in listOf(22, 34) })

            // CONNECT tick fires before DIS lands.
            sync(client, BackfillTrigger.CONNECT)
            drainWrites(client)
            assertTrue("Reservation must survive CONNECT tick before DIS", client.capturePriority.reserved.value)
            assertTrue("Zero history requests may precede MG attestation on CONNECT tick", fresh.none { puffinCmdOf(it) in listOf(22, 34) })

            // DIS lands and attests MG -> consumes reservation and starts exactly 1 history request.
            val model = BluetoothGattCharacteristic(UUID.fromString("00002a24-0000-1000-8000-00805f9b34fb"), 0, 0)
            callback.onCharacteristicRead(successor, model, "MG".toByteArray(), BluetoothGatt.GATT_SUCCESS)
            drainWrites(client)
            assertFalse("Reservation must be consumed once DIS attests MG", client.capturePriority.reserved.value)
            assertEquals(1, fresh.count { puffinCmdOf(it) == 34 })
            answerRange(client, successor, fresh)
            assertEquals(1, fresh.count { puffinCmdOf(it) == 22 })
            assertReceiveOnlyWrites(writes + fresh)
        }

        // 2. Changed owner is still refused immediately even before DIS arrives.
        run {
            val writes = mutableListOf<ByteArray>()
            val (client, old) = captureHistoryClient(writes)
            client.assembly.history.linkHasUnsettledHistoryAttempt = true
            client.assembly.history.historySampleOwner = client.assembly.deviceId
            client.assembly.history.historySelection = StrapNativeSession.activeSelection
            setField(client, "lastBackfillAtMs", android.os.SystemClock.elapsedRealtime() - 3_600_000L)
            assertTrue(client.assembly.replaceFencedLink(screen = null, retry = null, trigger = BackfillTrigger.CONNECT))

            val fresh = mutableListOf<ByteArray>()
            val (successor, callback) = openRecoveryWithoutDis(client, old, fresh)
            assertTrue(client.capturePriority.reserved.value)

            client.assembly.deviceId = "changed-owner-id"
            sync(client, BackfillTrigger.CONNECT)
            drainWrites(client)
            assertFalse("Changed owner must refuse and clear recovery reservation", client.capturePriority.reserved.value)

            val model = BluetoothGattCharacteristic(UUID.fromString("00002a24-0000-1000-8000-00805f9b34fb"), 0, 0)
            callback.onCharacteristicRead(successor, model, "MG".toByteArray(), BluetoothGatt.GATT_SUCCESS)
            drainWrites(client)
            assertTrue("Refused owner must send zero history requests", fresh.none { puffinCmdOf(it) in listOf(22, 34) })
        }

        // 3. Expired replacement deadline is still refused when DIS never resolves in time.
        run {
            val writes = mutableListOf<ByteArray>()
            val (client, old) = captureHistoryClient(writes)
            client.assembly.history.linkHasUnsettledHistoryAttempt = true
            client.assembly.history.historySampleOwner = client.assembly.deviceId
            client.assembly.history.historySelection = StrapNativeSession.activeSelection
            setField(client, "lastBackfillAtMs", android.os.SystemClock.elapsedRealtime() - 3_600_000L)
            assertTrue(client.assembly.replaceFencedLink(screen = null, retry = null, trigger = BackfillTrigger.CONNECT))

            val fresh = mutableListOf<ByteArray>()
            val (successor, callback) = openRecoveryWithoutDis(client, old, fresh)
            sync(client, BackfillTrigger.CONNECT)
            drainWrites(client)
            assertTrue(client.capturePriority.reserved.value)

            (field(client, "captureReplacementTimeout") as Runnable).run()
            drainWrites(client)
            assertFalse("Expired deadline must clear recovery reservation", client.capturePriority.reserved.value)
            assertTrue("Expired deadline must send zero history requests", fresh.none { puffinCmdOf(it) in listOf(22, 34) })
            val model = BluetoothGattCharacteristic(UUID.fromString("00002a24-0000-1000-8000-00805f9b34fb"), 0, 0)
            callback.onCharacteristicRead(successor, model, "MG".toByteArray(), BluetoothGatt.GATT_SUCCESS)
            drainWrites(client)
            assertTrue("Late DIS after deadline must send zero history requests", fresh.none { puffinCmdOf(it) in listOf(22, 34) })
        }
    }

    private fun finishReplacementDiscovery(client: WhoopBleClient, link: BluetoothGatt, callback: android.bluetooth.BluetoothGattCallback) {
        callback.onMtuChanged(link, 247, BluetoothGatt.GATT_SUCCESS)
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        (field(client, "gattOps") as CapturingGattOps).onRssi = {
            main.post { callback.onReadRemoteRssi(link, -55, BluetoothGatt.GATT_SUCCESS) }
        }
        BleTestAccess.invokeMethod(client, "kickServiceDiscovery", arrayOf(BluetoothGatt::class.java, Int::class.java, String::class.java), link, field(client, "connectGeneration"), "synthetic replacement")
        callback.onServicesDiscovered(link, BluetoothGatt.GATT_SUCCESS)
    }

    private fun openPendingManualReplacement(client: WhoopBleClient, gatt: BluetoothGatt,
        fresh: MutableList<ByteArray>, beforeConnected: (BluetoothGatt) -> Unit = {}): BluetoothGatt {
        val callback = field(client, "gattCallback") as android.bluetooth.BluetoothGattCallback
        callback.onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_DISCONNECTED)
        val successor = field(client, "gatt") as BluetoothGatt
        assertNotSame(gatt, successor)
        assertEquals(gatt.device.address, successor.device.address)
        setField(client, "gattOps", CapturingGattOps(fresh))
        beforeConnected(successor)
        callback.onConnectionStateChange(successor, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        finishReplacementDiscovery(client, successor, callback)
        setField(client, "cmdCharacteristic", BluetoothGattCharacteristic(SyntheticStrap.WHOOP5_CMD_CHAR, 0, 0))
        setField(client, "connectedFamily", DeviceFamily.WHOOP5)
        val model = BluetoothGattCharacteristic(UUID.fromString("00002a24-0000-1000-8000-00805f9b34fb"), 0, 0)
        callback.onCharacteristicRead(successor, model, "MG".toByteArray(), BluetoothGatt.GATT_SUCCESS)
        drainWrites(client)
        assertTrue("Replacement must retain its reservation after STATE_CONNECTED", client.capturePriority.reserved.value)
        assertFalse(client.state.value.encryptedBond)
        assertTrue(fresh.none { puffinCmdOf(it) in listOf(22, 34) })
        return successor
    }

    private enum class AckOptIn { NEVER, DURING_PEEK, BEFORE_SYNC }

    @Test fun rcH21_unbondedManualPeekRequiresVerifiedResponseAndCannotArmCaptureOrAck() {
        val ctx = RuntimeEnvironment.getApplication()
        fun verify(ackOptIn: AckOptIn, deadlineFirst: Boolean) {
            val oldWrites = mutableListOf<ByteArray>()
            val (client, old) = captureHistoryClient(oldWrites)
            val experiment = PuffinExperiment.from(ctx)
            experiment.unbondedOffload = true
            NoopPrefs.setHistoryAckEnabled(ctx, ackOptIn == AckOptIn.BEFORE_SYNC)
            setField(client, "linkHasUnsettledHistoryAttempt", true)
            client.syncNow()
            ShadowLooper.runUiThreadTasks()
            val fresh = mutableListOf<ByteArray>()
            val replacement = openPendingManualReplacement(client, old, fresh)
            BleTestAccess.invokeMethod(client, "askUnbondedProbeQuestion", emptyArray())
            drainWrites(client)
            val clock = fresh.single { puffinCmdOf(it) == CommandNumber.GET_CLOCK.rawValue }
            val reply = buildWhoop5CommandResponse(CommandNumber.GET_CLOCK.rawValue, 1, echoedSeq = puffinSeqOf(clock))
            deliverWhoop5Response(client, replacement, SyntheticStrap.corruptPayloadCrc(reply))
            ShadowLooper.runUiThreadTasks()
            assertFalse(client.state.value.historyReady)
            assertTrue(client.capturePriority.reserved.value)
            assertTrue(fresh.none { puffinCmdOf(it) in listOf(22, 34) })
            deliverWhoop5Response(client, replacement, reply)
            ShadowLooper.runUiThreadTasks()
            assertTrue(client.state.value.hrLinked && client.state.value.historyReady)
            assertFalse(client.state.value.encryptedBond)
            if (deadlineFirst) {
                // Exercise the replacement deadline landing after proof but before the delayed connect kick.
                (field(client, "captureReplacementTimeout") as Runnable).run()
            }
            ShadowLooper.idleMainLooper(1500, TimeUnit.MILLISECONDS)
            drainWrites(client)
            assertSame(replacement, field(client, "gatt"))
            assertFalse(client.capturePriority.reserved.value)
            val range = fresh.single { puffinCmdOf(it) == 34 }
            val now = System.currentTimeMillis() / 1000L - 60
            val body = SyntheticStrap.dataRangeBody(43, 900, 40, 0, 1024, 1400, List(4) { now to it.toLong() })
            val seq = puffinSeqOf(range)
            deliverWhoop5Response(client, replacement, buildWhoop5CommandResponse(34, 1, body, seq xor 1))
            drainWrites(client)
            assertTrue(fresh.none { puffinCmdOf(it) == 22 })
            deliverWhoop5Response(client, replacement, buildWhoop5CommandResponse(34, 1, body, seq))
            drainWrites(client)
            assertEquals(listOf(34, 22), fresh.map(::puffinCmdOf).filter { it == 34 || it == 22 })
            val attempt = client.historyOffloadLedger.latestAttempt()!!
            assertEquals("manual", attempt.trigger)
            assertEquals(com.noop.ble.offload.OffloadMode.PEEK, attempt.mode)
            assertTrue(client.state.value.backfilling)
            if (ackOptIn == AckOptIn.DURING_PEEK) NoopPrefs.setHistoryAckEnabled(ctx, true)
            deliverWhoop5Response(client, replacement, recordedEnd())
            deliverWhoop5Response(client, replacement, SyntheticStrapHistory.buildMetadataFrame(
                MetadataType.HISTORY_COMPLETE, 2, now, ByteArray(8)))
            drainUntil(client, "unbonded PEEK completed") { !client.state.value.backfilling }
            ShadowLooper.idleMainLooper(61, TimeUnit.SECONDS) // Past the original replacement deadline.
            drainWrites(client)
            assertSame(replacement, field(client, "gatt"))
            assertTrue(client.state.value.connected)
            assertEquals(1, fresh.count { puffinCmdOf(it) == 22 })
            assertFalse(client.state.value.encryptedBond)
            experiment.ecgEnabled = true
            experiment.imuEnabled = true
            assertEquals("ACK at capture start for $ackOptIn", ackOptIn != AckOptIn.NEVER,
                NoopPrefs.historyAckEnabled(ctx))
            client.claspEcg.start()
            client.imuSession.start(30)
            drainWrites(client)
            assertNull(lease(client).owner)
            assertTrue(fresh.none { puffinCmdOf(it) in ecgStartupOpcodes + listOf(81, 106) })
            assertTrue(oldWrites.none { puffinCmdOf(it) in listOf(34, 22) })
            assertReceiveOnlyWrites(fresh + oldWrites)
        }
        for (ackOptIn in AckOptIn.entries) {
            verify(ackOptIn, deadlineFirst = false)
            verify(ackOptIn, deadlineFirst = true)
        }
    }

    @Test fun k5_tenMinutesOfBatteryReadsRecoverOnlyStalledHrOncePerEpisode() {
        for (charging in listOf(false, true)) {
            val (client, gatt) = captureHistoryClient(mutableListOf())
            val ops = field(client, "gattOps") as CapturingGattOps
            val callback = field(client, "gattCallback") as android.bluetooth.BluetoothGattCallback
            setField(client, "sessionStarted", true)
            ops.onAcceptedWrite = { ch ->
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    callback.onCharacteristicWrite(gatt, ch, BluetoothGatt.GATT_SUCCESS)
                }
            }
            ops.onRssi = {
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    callback.onReadRemoteRssi(gatt, -55, BluetoothGatt.GATT_SUCCESS)
                }
            }
            fun uuid(code: String) = UUID.fromString("0000$code-0000-1000-8000-00805f9b34fb")
            fun standard(service: String, ch: String, flags: Int): BluetoothGattCharacteristic {
                val svc = android.bluetooth.BluetoothGattService(uuid(service), 0)
                val result = BluetoothGattCharacteristic(uuid(ch), flags, 0)
                result.addDescriptor(BluetoothGattDescriptor(uuid("2902"), 0))
                svc.addCharacteristic(result)
                org.robolectric.Shadows.shadowOf(gatt).addDiscoverableService(svc)
                return result
            }
            val hr = standard("180d", "2a37", BluetoothGattCharacteristic.PROPERTY_NOTIFY)
            val battery = standard("180f", "2a19", BluetoothGattCharacteristic.PROPERTY_READ)
            gatt.discoverServices()
            setField(client, "familyEstablished", true)
            @Suppress("UNCHECKED_CAST")
            val state = field(client, "_state") as MutableStateFlow<LiveState>
            state.value = state.value.copy(charging = charging)
            var elapsed = android.os.SystemClock.elapsedRealtime()
            client.assembly.diagnostics.diagnosticElapsedClock = { elapsed }
            call(client, "startKeepAlive")
            ops.onRead = { ch ->
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    callback.onCharacteristicRead(gatt, ch, byteArrayOf(70), BluetoothGatt.GATT_SUCCESS)
                }
            }
            fun tick(validHr: Boolean) {
                elapsed += 30_000
                if (validHr) callback.onCharacteristicChanged(gatt, hr, byteArrayOf(0, 65))
                ShadowLooper.idleMainLooper(30, TimeUnit.SECONDS)
            }
            // RC-H6 T1-2: 5/MG fallback 0x2A19 poll cadence is 15m (30 ticks) discharging / 3m (6 ticks) charging.
            repeat(30) { tick(true) }
            assertEquals(if (charging) 5 else 1, ops.reads.size)
            assertTrue(ops.reads.all { it == battery.uuid })
            assertTrue(ops.descriptors.isEmpty())
            ops.descriptorBusy = true
            repeat(11) { tick(false) }
            assertEquals(listOf(hr.uuid), ops.descriptors)
            ops.descriptorBusy = false
            ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS)
            val descriptor = hr.getDescriptor(uuid("2902"))
            assertEquals(listOf(hr.uuid, hr.uuid), ops.descriptors)
            val old = Shadow.newInstanceOf(BluetoothGatt::class.java)
            callback.onDescriptorWrite(old, descriptor, BluetoothGatt.GATT_SUCCESS)
            assertTrue(field(client, "cccdInFlight") as Boolean)
            callback.onDescriptorWrite(gatt, descriptor, BluetoothGatt.GATT_SUCCESS)
            repeat(9) { tick(false) }
            assertEquals(2, ops.descriptors.size)
            assertEquals(if (charging) 8 else 1, ops.reads.size)
            tick(true)
            repeat(11) { tick(false) }
            assertEquals(listOf(hr.uuid, hr.uuid, hr.uuid), ops.descriptors)
            assertEquals(if (charging) 10 else 2, ops.reads.size)
            // A valid HR can re-arm recovery while an earlier descriptor still owns the queue.
            callback.onCharacteristicChanged(gatt, hr, byteArrayOf(0, 65))
            elapsed += 301_000
            callback.onCharacteristicRead(gatt, battery, byteArrayOf(71), BluetoothGatt.GATT_SUCCESS)
            call(client, "keepAliveFire")
            assertTrue((field(client, "cccdQueue") as java.util.Queue<*>).isEmpty())
            assertEquals(3, ops.descriptors.size)
            callback.onDescriptorWrite(gatt, descriptor, BluetoothGatt.GATT_SUCCESS)
            callback.onCharacteristicChanged(gatt, hr, byteArrayOf(0, 64))
            setField(client, "backfilling", true)
            elapsed += 301_000
            call(client, "keepAliveFire")
            assertEquals(3, ops.descriptors.size)
            call(client, "stopKeepAlive")
        }
    }

    private fun r2StopClient(writes: MutableList<ByteArray>): Pair<WhoopBleClient, BluetoothGatt> {
        val owner = "whoop-5AM000123"
        PuffinExperiment.from(RuntimeEnvironment.getApplication()).persistImuOwner(owner)
        val (client, link) = newConnectedMgClient(writes, owner, memoryHistory = true)
        client.historyOffloadLedger = InMemoryHistoryOffloadLedger()
        setField(client, "registryLinkOwner", owner)
        setField(client, "didBond", true)
        setField(client, "connectHandshakeDone", true)
        @Suppress("UNCHECKED_CAST")
        (field(client, "confirmedNotifyChars") as MutableSet<UUID>).add(SyntheticStrap.WHOOP5_RESPONSE_CHAR)
        sync(client, BackfillTrigger.CONNECT)
        return client to link
    }

    private fun reportSerial(client: WhoopBleClient, link: BluetoothGatt, serial: String) {
        val callback = field(client, "gattCallback") as android.bluetooth.BluetoothGattCallback
        callback.onCharacteristicRead(link, BluetoothGattCharacteristic(
            UUID.fromString("00002a25-0000-1000-8000-00805f9b34fb"), 0, 0), serial.toByteArray(), BluetoothGatt.GATT_SUCCESS)
    }

    @Test fun r2H1_foreignSerialOverridesStaleAddressAtReplay() {
        val writes = mutableListOf<ByteArray>()
        val (client, link) = r2StopClient(writes)
        reportSerial(client, link, "5AM000124")
        drainWrites(client)
        assertTrue("Foreign strap received Stop", imuWrites(writes).isEmpty())
        assertTrue(client.imuSession.blocks)
        assertEquals("whoop-5AM000123", PuffinExperiment.from(RuntimeEnvironment.getApplication()).imuStopOwner)
    }

    @Test fun r2H1_queuedOffsRecheckContradictorySerialAtDispatch() {
        val writes = mutableListOf<ByteArray>()
        val (client, link) = r2StopClient(writes)
        setField(client, "writeInFlight", true)
        reportSerial(client, link, "5AM000123")
        assertEquals(listOf(82, 106), imuWrites(queuedFrames(client)).map(::puffinCmdOf))
        reportSerial(client, link, "5AM000124")
        setField(client, "writeInFlight", false)
        drainWrites(client)
        assertTrue(imuWrites(writes).isEmpty())
        assertTrue(client.imuSession.blocks)
        assertEquals("whoop-5AM000123", PuffinExperiment.from(RuntimeEnvironment.getApplication()).imuStopOwner)
    }

    @Test fun r2H1_contradictionBeforeProofCannotReleaseOwner() {
        val writes = mutableListOf<ByteArray>()
        val (client, link) = r2StopClient(writes)
        reportSerial(client, link, "5AM000123")
        drainWrites(client)
        val offs = imuWrites(writes)
        assertEquals(listOf(82, 106), offs.map(::puffinCmdOf))
        offs.forEach { ack(client, link, it) }
        reportSerial(client, link, "5AM000124")
        ShadowLooper.idleMainLooper(3, TimeUnit.SECONDS)
        assertTrue("Foreign serial released the stored owner", client.imuSession.blocks)
        assertEquals("whoop-5AM000123", PuffinExperiment.from(RuntimeEnvironment.getApplication()).imuStopOwner)
    }

    @Test fun r2M4_disconnectingBeforeIdentityCannotStartAutomaticStop() {
        val writes = mutableListOf<ByteArray>()
        val (client, link) = r2StopClient(writes)
        client.disconnect()
        reportSerial(client, link, "5AM000123")
        drainWrites(client)
        assertTrue("Closing link received Stop", imuWrites(writes).isEmpty())
        assertTrue(client.imuSession.blocks)
    }

    @Test fun r2M4_disconnectingBeforeQuietCannotReleaseOrConsumeConnect() {
        val writes = mutableListOf<ByteArray>()
        val (client, link) = r2StopClient(writes)
        reportSerial(client, link, "5AM000123")
        drainWrites(client)
        val offs = imuWrites(writes)
        assertEquals(listOf(82, 106), offs.map(::puffinCmdOf))
        offs.forEach { ack(client, link, it) }
        client.disconnect()
        ShadowLooper.idleMainLooper(3, TimeUnit.SECONDS)
        drainWrites(client)
        assertTrue("Closing link committed the stop", client.imuSession.blocks)
        assertEquals("whoop-5AM000123", PuffinExperiment.from(RuntimeEnvironment.getApplication()).imuStopOwner)
        assertTrue(writes.none { puffinCmdOf(it) in listOf(34, 22) })
    }

    @Test fun r2M1_missingReplacementRangeLeavesOrdinaryAdmissionAvailable() {
        val heads = com.noop.ble.offload.MgHistoryHead()
        val ring = com.noop.ble.offload.RangeSnapshot(com.noop.protocol.DataRangeReply.MODE_STRUCTURED,
            revision = 1, capacityPages = 128, trimPage = 20, writePage = 80, backlogPages = 60, newestValidity = "VALID")
        heads.remember("device", ring, Coverage.PARTIAL, 11, false)
        assertTrue(heads.claimPartialRetry("device", ring))
        assertFalse(heads.matchesPendingHead(ring, null))
        assertFalse(heads.claimPartialRetry("device", ring))
        assertTrue("Zero history writes spent the next ordinary admission", heads.admit("device", ring, false, true, 13))
    }

    private fun retainedChunk(client: WhoopBleClient, link: BluetoothGatt, writes: MutableList<ByteArray>) {
        sync(client, BackfillTrigger.CONNECT)
        drainWrites(client)
        answerRange(client, link, writes)
        val now = System.currentTimeMillis() / 1000 - 120
        deliverWhoop5Data(client, link, SyntheticStrapHistory.buildR18HistoricalRecord(1, now, 64))
        deliverWhoop5Response(client, link, buildWhoop5HistoryEnd(16, now, 0, 49))
        val job = field(client, "lastBackfillDrainJob") as kotlinx.coroutines.Job
        drainUntil(client, "first chunk durable") { job.isCompleted }
    }

    @Test fun r2M2_completeDiscardingOpenTailAllowsBoundedSameHeadRecovery() =
        verifyDiscardedTailRecovery(interveningStart = false)

    @Test fun r3M2_startDiscardingOpenTailAllowsBoundedSameHeadRecovery() =
        verifyDiscardedTailRecovery(interveningStart = true)

    private fun verifyDiscardedTailRecovery(interveningStart: Boolean) {
        val writes = mutableListOf<ByteArray>()
        val (client, link) = captureHistoryClient(writes)
        retainedChunk(client, link, writes)
        val now = System.currentTimeMillis() / 1000 - 100
        deliverWhoop5Data(client, link, SyntheticStrapHistory.buildR18HistoricalRecord(2, now, 65))
        if (interveningStart) {
            deliverWhoop5Response(client, link, SyntheticStrapHistory.buildMetadataFrame(MetadataType.HISTORY_START, 2, now, ByteArray(8)))
        }
        deliverWhoop5Response(client, link, SyntheticStrapHistory.buildMetadataFrame(MetadataType.HISTORY_COMPLETE, 3, now, ByteArray(8)))
        drainUntil(client, "complete handled") { !client.state.value.backfilling }
        drainWrites(client)
        answerRange(client, link, writes)
        assertEquals(1, client.historyOffloadLedger.latestAttempt()!!.chunkRows.size)
        setField(client, "lastBackfillAtMs", android.os.SystemClock.elapsedRealtime() - 3_600_000)
        sync(client, BackfillTrigger.PERIODIC)
        drainWrites(client)
        answerRange(client, link, writes)
        assertEquals("Lost tail suppressed the next eligible peek", 2, writes.count { puffinCmdOf(it) == 22 })
        deliverWhoop5Data(client, link, SyntheticStrapHistory.buildR18HistoricalRecord(2, now, 65))
        deliverWhoop5Response(client, link, SyntheticStrapHistory.buildMetadataFrame(MetadataType.HISTORY_COMPLETE, 4, now, ByteArray(8)))
        drainUntil(client, "second discarded tail complete") { !client.state.value.backfilling }
        drainWrites(client)
        answerRange(client, link, writes)
        setField(client, "lastBackfillAtMs", android.os.SystemClock.elapsedRealtime() - 3_600_000)
        sync(client, BackfillTrigger.PERIODIC)
        drainWrites(client)
        answerRange(client, link, writes)
        assertEquals("Repeated discarded tail exceeded the accepted retry budget", 2, writes.count { puffinCmdOf(it) == 22 })
        assertReceiveOnlyWrites(writes)
    }

    @Test fun captureCannotReserveAReplacementWithoutWriterAdmission() {
        val (client, _) = newConnectedMgClient(mutableListOf(), memoryHistory = true)
        setField(client, "linkHasUnsettledHistoryAttempt", true)
        client.reconnectForCapture(CaptureScreen.ECG)
        ShadowLooper.runUiThreadTasks()
        assertFalse(client.capturePriority.reserved.value)
    }

    @Test fun r2M3_captureCanTakeOverDuringReplacementHandshake() {
        for (screen in CaptureScreen.entries) {
            val writes = mutableListOf<ByteArray>()
            val (client, old) = captureHistoryClient(writes)
            retainedChunk(client, old, writes)
            call(client, "onBackfillTimeout")
            drainWrites(client)
            answerRange(client, old, writes)
            assertTrue(client.capturePriority.reserved.value)
            val fresh = mutableListOf<ByteArray>()
            fun action() = client.state.value.captureReconnectAction(client.capturePriority.reserved.value,
                runBlocking { client.backgroundHistoryReconnect.first() })
            assertEquals(LiveState.CaptureReconnect.AVAILABLE, action())
            val link = openPendingManualReplacement(client, old, fresh)
            assertFalse(client.state.value.historyCaptureBlocked)
            assertEquals(LiveState.CaptureReconnect.AVAILABLE, action())
            client.reconnectForCapture(screen)
            assertFalse(runBlocking { client.backgroundHistoryReconnect.first() })
            assertTrue("Capture could not supersede reconnect", client.capturePriority.permits(screen, link))
            setField(client, "connectHandshakeDone", true)
            org.robolectric.Shadows.shadowOf(link.device).setBondState(android.bluetooth.BluetoothDevice.BOND_BONDED)
            client.assembly.onStrapEventBond("BLE_BONDED", replayedOffload = false)
            sync(client, BackfillTrigger.CONNECT)
            drainWrites(client)
            assertTrue(client.capturePriority.reserved.value)
            assertTrue(fresh.none { puffinCmdOf(it) in listOf(22, 34) })
        }
    }

    @Test fun r3M3_ecgTakesOverBeforeReplacementConnects() =
        verifyPreconnectCaptureTakeover(CaptureScreen.ECG)

    @Test fun r3M3_imuTakesOverBeforeReplacementConnects() =
        verifyPreconnectCaptureTakeover(CaptureScreen.IMU)

    private fun verifyPreconnectCaptureTakeover(screen: CaptureScreen) {
        val writes = mutableListOf<ByteArray>()
        val (client, old) = captureHistoryClient(writes)
        retainedChunk(client, old, writes)
        call(client, "onBackfillTimeout")
        drainWrites(client)
        answerRange(client, old, writes)
        val oldGeneration = field(client, "connectGeneration")
        val fresh = mutableListOf<ByteArray>()
        val link = openPendingManualReplacement(client, old, fresh) {
            assertEquals(oldGeneration, field(client, "connectGeneration"))
            assertEquals(LiveState.CaptureReconnect.AVAILABLE,
                client.state.value.captureReconnectAction(client.capturePriority.reserved.value,
                    runBlocking { client.backgroundHistoryReconnect.first() }))
            client.reconnectForCapture(screen)
        }
        assertNotEquals(oldGeneration, field(client, "connectGeneration"))
        assertTrue(client.capturePriority.permits(screen, link))
        assertFalse(client.capturePriority.permits(CaptureScreen.entries.single { it != screen }, link))
        setField(client, "connectHandshakeDone", true)
        org.robolectric.Shadows.shadowOf(link.device).setBondState(android.bluetooth.BluetoothDevice.BOND_BONDED)
        client.assembly.onStrapEventBond("BLE_BONDED", replayedOffload = false)
        sync(client, BackfillTrigger.CONNECT)
        drainWrites(client)
        assertTrue(client.capturePriority.reserved.value)
        assertTrue(fresh.none { puffinCmdOf(it) in listOf(22, 34) })
        assertReceiveOnlyWrites(writes + fresh)
    }

    @Test fun r2M5_lateDescriptorFailurePreservesUnusedHrRecovery() {
        val (client, link) = captureHistoryClient(mutableListOf())
        val ops = field(client, "gattOps") as CapturingGattOps
        fun uuid(code: String) = UUID.fromString("0000$code-0000-1000-8000-00805f9b34fb")
        val service = android.bluetooth.BluetoothGattService(uuid("180d"), 0)
        val hr = BluetoothGattCharacteristic(uuid("2a37"), BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)
        val descriptor = BluetoothGattDescriptor(uuid("2902"), 0)
        hr.addDescriptor(descriptor)
        service.addCharacteristic(hr)
        org.robolectric.Shadows.shadowOf(link).addDiscoverableService(service)
        link.discoverServices()
        @Suppress("UNCHECKED_CAST")
        (field(client, "cccdQueue") as java.util.Queue<BluetoothGattCharacteristic>).add(hr)
        BleTestAccess.invokeMethod(client, "drainCccdQueue", arrayOf(BluetoothGatt::class.java), link)
        assertEquals(listOf(hr.uuid), ops.descriptors)
        (field(client, "cccdTimeoutRunnable") as Runnable).run()
        assertNotSame(link, field(client, "gatt"))
        call(client, "recoverStandardHrCccd")
        assertEquals(listOf(hr.uuid), ops.descriptors)
        val generation = field(client, "connectGeneration") as Int
        BleTestAccess.invokeMethod(client, "connectToDevice", arrayOf(android.bluetooth.BluetoothDevice::class.java, Boolean::class.java, Boolean::class.java), link.device, false, true)
        val fresh = field(client, "gatt") as BluetoothGatt
        assertNotSame(link, fresh)
        assertEquals(link.device.address, fresh.device.address)
        val freshOps = CapturingGattOps(mutableListOf())
        setField(client, "gattOps", freshOps)
        val callback = field(client, "gattCallback") as android.bluetooth.BluetoothGattCallback
        callback.onConnectionStateChange(fresh, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        assertEquals(generation + 1, field(client, "connectGeneration"))
        callback.onMtuChanged(fresh, 247, BluetoothGatt.GATT_SUCCESS)
        ShadowLooper.idleMainLooper()
        callback.onServicesDiscovered(fresh, BluetoothGatt.GATT_SUCCESS)
        val freshService = android.bluetooth.BluetoothGattService(uuid("180d"), 0)
        val freshHr = BluetoothGattCharacteristic(hr.uuid, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)
        freshHr.addDescriptor(BluetoothGattDescriptor(uuid("2902"), 0))
        freshService.addCharacteristic(freshHr)
        org.robolectric.Shadows.shadowOf(fresh).addDiscoverableService(freshService)
        fresh.discoverServices()
        callback.onDescriptorWrite(link, descriptor, BluetoothGatt.GATT_FAILURE)
        assertFalse("Stale callback used up HR recovery", field(client, "hrCccdRecovered") as Boolean)
        call(client, "recoverStandardHrCccd")
        callback.onDescriptorWrite(link, descriptor, BluetoothGatt.GATT_SUCCESS)
        call(client, "recoverStandardHrCccd")
        assertEquals(listOf(hr.uuid), ops.descriptors)
        assertEquals(listOf(hr.uuid), freshOps.descriptors)
        assertTrue(field(client, "cccdInFlight") as Boolean)
        assertTrue(field(client, "hrCccdRecovered") as Boolean)
    }

    private fun sync(client: WhoopBleClient, trigger: BackfillTrigger) {
        BleTestAccess.invokeMethod(client, "requestSync", arrayOf(BackfillTrigger::class.java), trigger)
    }

    private fun answerRange(client: WhoopBleClient, link: BluetoothGatt, writes: List<ByteArray>, trim: Long = 40) {
        val now = System.currentTimeMillis() / 1000 - 300
        val body = SyntheticStrap.dataRangeBody(trim + 3, 900, trim, 0, 1024, 1400, List(4) { now to it.toLong() })
        val query = writes.last { puffinCmdOf(it) == 34 }
        deliverWhoop5Response(client, link, buildWhoop5CommandResponse(34, 1, body, puffinSeqOf(query)))
        drainWrites(client)
    }

    @Test fun k5_shortAndFullEndsStayReceiveOnlyThroughEachSyncTrigger() {
        for ((trigger, type) in listOf(BackfillTrigger.CONNECT to 49, BackfillTrigger.PERIODIC to 49,
                BackfillTrigger.MANUAL to 49, BackfillTrigger.CONNECT to 56)) {
            val writes = mutableListOf<ByteArray>()
            val (client, link) = captureHistoryClient(writes)
            val callback = field(client, "gattCallback") as android.bluetooth.BluetoothGattCallback
            callback.onCharacteristicRead(link, BluetoothGattCharacteristic(
                UUID.fromString("00002a26-0000-1000-8000-00805f9b34fb"), 0, 0),
                "50.38.1.0".toByteArray(), BluetoothGatt.GATT_SUCCESS)
            setField(client, "lastBackfillAtMs", android.os.SystemClock.elapsedRealtime() - 3_600_000L)
            sync(client, trigger)
            drainWrites(client)
            answerRange(client, link, writes)
            val now = System.currentTimeMillis() / 1000 - 120
            fun deliver(frame: ByteArray) {
                deliverWhoop5Data(client, link, frame)
                val job = field(client, "lastBackfillDrainJob") as kotlinx.coroutines.Job
                drainUntil(client, "wire frame drained") { job.isCompleted }
            }
            deliver(SyntheticStrapHistory.buildMetadataFrame(MetadataType.HISTORY_START, 0, now, ByteArray(8)))
            val a = SyntheticStrapHistory.buildR18HistoricalRecord(1, now, 63)
            val b = SyntheticStrapHistory.buildR18HistoricalRecord(2, now + 1, 64)
            for (frame in listOf(a, b, a)) {
                deliver(frame)
                deliver(buildWhoop5HistoryEnd(16, now, 0, type))
            }
            deliver(SyntheticStrapHistory.buildR18HistoricalRecord(3, now + 2, 65))
            deliver(buildWhoop5HistoryEnd(17, now + 2, 44, type))
            deliver(SyntheticStrapHistory.buildR18HistoricalRecord(4, now + 3, 66))
            deliver(buildWhoop5HistoryEnd(21, now + 3, 48, type))
            deliver(SyntheticStrapHistory.buildMetadataFrame(MetadataType.HISTORY_COMPLETE, 8, now, ByteArray(8)))
            drainUntil(client, "completed") { !client.state.value.backfilling }
            drainWrites(client)
            answerRange(client, link, writes)
            val attempt = client.historyOffloadLedger.latestAttempt()!!
            assertEquals("50.38.1.0", attempt.firmware)
            assertEquals(com.noop.ble.offload.OffloadEnd.HISTORY_COMPLETE, attempt.end)
            assertEquals(trigger.name.lowercase(), attempt.trigger)
            assertEquals(5, attempt.chunkRows.size)
            assertTrue(attempt.chunkRows.all { it.rawBatchId != null && it.withheldStep == null })
            assertEquals(4, attempt.chunkRows.map { it.rawBatchId }.distinct().size)
            assertEquals(5, attempt.recordsDecoded)
            assertEquals(48L, attempt.chunkRows.last().trim)
            assertNull((field(client, "sync") as HistorySync).lastToldTrim)
            assertEquals(1, writes.count { puffinCmdOf(it) == 22 })
            assertReceiveOnlyWrites(writes)
        }
    }

    @Test fun k5_partialHeadGetsOneReceiveOnlyReplacementAndNoKickOnTheRetiredGatt() {
        for (completes in listOf(false, true)) {
            val writes = mutableListOf<ByteArray>()
            val hrRows = java.util.concurrent.ConcurrentHashMap<Long, Int>()
            val memory = SyntheticStrapHistory.inMemoryWhoopRepository(hrRows)
            val dao = field(memory, "dao") as com.noop.data.WhoopDao
            val repo = com.noop.data.WhoopRepository(object : com.noop.data.WhoopDao by dao {
                override suspend fun latestHrSampleTs(deviceId: String) = hrRows.keys.maxOrNull()
            })
            val (client, old) = captureHistoryClient(writes, repo)
            // The native core commits the rows before answering even a short END. The
            // stand-in reports those writes without calling the Kotlin DAO. Expose the
            // committed HR seconds to the same frontier read used by the range reply.
            val core = client.historyCore
            val bpm = 66
            client.historyCore = object : HistoryCore by core {
                override fun answer(sync: Long, block: Long) = core.answer(sync, block).also { answer ->
                    if (answer.rowsAreStored && (answer.newRows["hr"] ?: 0) > 0) {
                        hrRows.putIfAbsent(checkNotNull(answer.newestSec), bpm)
                    }
                }
            }
            sync(client, BackfillTrigger.CONNECT)
            drainWrites(client)
            answerRange(client, old, writes)
            val now = System.currentTimeMillis() / 1000 - 2000
            fun chunk(g: BluetoothGatt, index: Long, length: Int) {
                deliverWhoop5Data(client, g, SyntheticStrapHistory.buildR18HistoricalRecord(index, now + index, bpm))
                deliverWhoop5Response(client, g, buildWhoop5HistoryEnd(length, now + index, index, 49))
                val job = field(client, "lastBackfillDrainJob") as kotlinx.coroutines.Job
                drainUntil(client, "chunk retained") { job.isCompleted }
            }
            chunk(old, 1, 16)
            assertEquals(mapOf(now + 1 to bpm), hrRows)
            call(client, "onBackfillTimeout")
            drainWrites(client)
            answerRange(client, old, writes)
            drainUntil(client, "durable HR frontier still behind the offered range") { client.state.value.historyPendingSync }
            val first = client.historyOffloadLedger.latestAttempt()!!
            assertEquals(com.noop.ble.offload.OffloadEnd.APP_TIMEOUT, first.end)
            assertTrue(client.capturePriority.reserved.value)
            NoopPrefs.setHistoryAckEnabled(RuntimeEnvironment.getApplication(), true)
            val fresh = mutableListOf<ByteArray>()
            val replacement = verifyPendingManualReplacement(client, old, fresh)
            assertTrue(fresh.none { puffinCmdOf(it) == 22 })
            answerRange(client, replacement, fresh)
            assertEquals(1, fresh.count { puffinCmdOf(it) == 22 })
            assertEquals(OffloadMode.PEEK, client.historyOffloadLedger.latestAttempt()!!.mode)
            val done = SyntheticStrapHistory.buildMetadataFrame(MetadataType.HISTORY_COMPLETE, 9, now, ByteArray(8))
            deliverWhoop5Response(client, old, done)
            assertTrue(client.state.value.backfilling)
            chunk(replacement, if (completes) 2 else 1, if (completes) 21 else 16)
            if (completes) {
                deliverWhoop5Response(client, replacement, done)
                drainUntil(client, "replacement completed") { !client.state.value.backfilling }
            } else call(client, "onBackfillTimeout")
            drainWrites(client)
            answerRange(client, replacement, fresh)
            assertFalse(client.capturePriority.reserved.value)
            assertEquals(1, writes.count { puffinCmdOf(it) == 22 })
            assertEquals(1, fresh.count { puffinCmdOf(it) == 22 })
            assertReceiveOnlyWrites(writes + fresh)
        }
    }

    @Test fun k5_repeatedShortEndWithoutBodyClosesQuietlyWithoutReplacement() {
        val writes = mutableListOf<ByteArray>()
        val (client, gatt) = captureHistoryClient(writes)
        sync(client, BackfillTrigger.CONNECT)
        drainWrites(client)
        answerRange(client, gatt, writes)
        val now = System.currentTimeMillis() / 1000 - 60
        repeat(5) { sequence ->
            deliverWhoop5Response(client, gatt, buildWhoop5HistoryEnd(16, now, 0, 49, sequence))
            val job = field(client, "lastBackfillDrainJob") as kotlinx.coroutines.Job
            drainUntil(client, "repeated END drained") { job.isCompleted }
        }
        ShadowLooper.idleMainLooper(5, TimeUnit.SECONDS)
        drainWrites(client)
        answerRange(client, gatt, writes)
        val attempt = client.historyOffloadLedger.latestAttempt()!!
        assertEquals(com.noop.ble.offload.OffloadEnd.PEEK_REPEAT_LIMIT, attempt.end)
        assertEquals(0, attempt.recordsDecoded)
        assertEquals(1, attempt.chunkRows.size)
        assertNull(attempt.chunkRows.single().rawBatchId)
        assertFalse(client.capturePriority.reserved.value)
        assertReceiveOnlyWrites(writes)
    }

    /** A 4.0 is not asked for its range again when a sync begins. What it said last on this link counts (strap-35). */
    @Test fun aSyncOfA40GoesByTheRangeOfItsLink() {
        val (client, _) = captureHistoryClient(mutableListOf())
        setField(client, "connectedFamily", DeviceFamily.WHOOP4)
        val now = System.currentTimeMillis() / 1000L
        client.assembly.diagnostics.strapOldestTs = now - 5 * 86_400L
        client.assembly.diagnostics.strapNewestTs = now - 86_400L
        beginHistory(client, BackfillTrigger.MANUAL)
        val sync = field(client, "sync") as HistorySync
        assertEquals(now - 5 * 86_400L, sync.oldestUnix)
        assertTrue("it has gone on recording since", checkNotNull(sync.newestUnix) >= now)
    }

    /** The ledger says how a sync went, and holds no reading. The history is asked for without a row in it (BLOCK-1). */
    @Test fun aSyncBeginsAlsoWhenItsRecordCannot() {
        val writes = mutableListOf<ByteArray>()
        val (client, owner) = captureHistoryClient(writes)
        client.historyOffloadLedger = object : com.noop.ble.offload.HistoryOffloadLedger by client.historyOffloadLedger {
            override fun startAttempt(attempt: com.noop.ble.offload.OffloadAttempt): Long = error("no space left")
        }
        sync(client, BackfillTrigger.PERIODIC)
        drainWrites(client)
        answerRange(client, owner, writes)
        assertEquals(1, writes.count { puffinCmdOf(it) == 22 })
        assertReceiveOnlyWrites(writes)
    }

    @Test fun k5_storeFailureAndMovedPostRangeDoNotReplaceTheFencedGatt() {
        for (failed in listOf(false, true)) {
            val writes = mutableListOf<ByteArray>()
            val (client, owner) = captureHistoryClient(writes)
            val core = HistoryCoreStandIn()
            client.historyCore = core
            sync(client, BackfillTrigger.PERIODIC)
            drainWrites(client)
            answerRange(client, owner, writes)
            val now = System.currentTimeMillis() / 1000 - 60
            for (i in 1..2) {
                if (failed && i == 2) core.holds += "rowsNotStored"
                deliverWhoop5Data(client, owner, SyntheticStrapHistory.buildR18HistoricalRecord(i.toLong(), now + i, 66))
                deliverWhoop5Response(client, owner, buildWhoop5HistoryEnd(16, now, 0, 49))
                val job = field(client, "lastBackfillDrainJob") as kotlinx.coroutines.Job
                drainUntil(client, "durability result") { job.isCompleted }
            }
            call(client, "onBackfillTimeout")
            drainWrites(client)
            answerRange(client, owner, writes, trim = if (failed) 40 else 41)
            val end = client.historyOffloadLedger.latestAttempt()!!.end
            assertEquals(if (failed) com.noop.ble.offload.OffloadEnd.STORE_FAILURE else com.noop.ble.offload.OffloadEnd.APP_TIMEOUT, end)
            assertEquals(if (failed) "rowsNotStored" else "shortEnd", (field(client, "sync") as HistorySync).totals.heldBecause)
            assertTrue(client.state.value.historyCaptureBlocked)
            assertFalse(client.capturePriority.reserved.value)
            assertEquals(1, writes.count { puffinCmdOf(it) == 22 })
            assertReceiveOnlyWrites(writes)
        }
    }

    @Test fun k5_persistedStopWaitsForSecureOwnerThenConsumesConnectOnlyOnPositiveProof() {
        for (recordSuffix in listOf("", "#${UUID.randomUUID()}")) for (positive in listOf(false, true)) {
            val prefs = PuffinExperiment.from(RuntimeEnvironment.getApplication())
            val owner = "whoop-5AM000123"
            val record = owner + recordSuffix
            prefs.persistImuOwner(record)
            prefs.imuEnabled = false
            val writes = mutableListOf<ByteArray>()
            val (client, link) = newConnectedMgClient(writes, deviceId = owner, mgAttested = false, memoryHistory = true)
            client.historyOffloadLedger = InMemoryHistoryOffloadLedger()
            client.imuSession.linkChanged(true)
            val callback = field(client, "gattCallback") as android.bluetooth.BluetoothGattCallback
            val serial = BluetoothGattCharacteristic(UUID.fromString("00002a25-0000-1000-8000-00805f9b34fb"), 0, 0)
            fun identity(value: String) = callback.onCharacteristicRead(link, serial, value.toByteArray(), BluetoothGatt.GATT_SUCCESS)
            identity("5AM000123")
            assertTrue(imuWrites(writes).isEmpty())
            identity("5AM000124")
            val channel = BluetoothGattCharacteristic(SyntheticStrap.WHOOP5_RESPONSE_CHAR,
                BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)
            val descriptor = BluetoothGattDescriptor(UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"), 0)
            channel.addDescriptor(descriptor)
            val service = android.bluetooth.BluetoothGattService(WhoopBleClient.WHOOP5_SERVICE, 0)
            val cmd = BluetoothGattCharacteristic(WhoopBleClient.WHOOP5_CMD_WRITE_CHAR,
                BluetoothGattCharacteristic.PROPERTY_WRITE, 0)
            service.addCharacteristic(cmd)
            service.addCharacteristic(channel)
            org.robolectric.Shadows.shadowOf(link).addDiscoverableService(service)
            org.robolectric.Shadows.shadowOf(link.device).setBondState(android.bluetooth.BluetoothDevice.BOND_BONDED)
            link.discoverServices()
            BleTestAccess.invokeMethod(client, "kickServiceDiscovery", arrayOf(BluetoothGatt::class.java, Int::class.java, String::class.java), link, field(client, "connectGeneration"), "fixture discovery")
            callback.onServicesDiscovered(link, BluetoothGatt.GATT_SUCCESS)
            assertTrue(imuWrites(writes).isEmpty())
            callback.onCharacteristicWrite(link, cmd, BluetoothGatt.GATT_SUCCESS)
            assertTrue(field(client, "didBond") as Boolean)
            assertTrue(imuWrites(writes).isEmpty())
            ShadowLooper.idleMainLooper()
            callback.onDescriptorWrite(link, descriptor, BluetoothGatt.GATT_SUCCESS)
            drainWrites(client)
            ShadowLooper.idleMainLooper(2, TimeUnit.SECONDS)
            assertTrue(field(client, "connectHandshakeDone") as Boolean)
            assertTrue(imuWrites(writes).isEmpty())
            @Suppress("UNCHECKED_CAST")
            val state = field(client, "_state") as MutableStateFlow<LiveState>
            state.value = state.value.copy(encryptedBond = false)
            identity("5AM000123")
            assertTrue(imuWrites(writes).isEmpty())
            state.value = state.value.copy(encryptedBond = true)
            identity("5AM000123")
            identity("5AM000123")
            drainWrites(client)
            val off = imuWrites(writes)
            assertEquals(listOf(82, 106), off.map(::puffinCmdOf))
            assertArrayEquals(byteArrayOf(1), off[0].copyOfRange(11, 12))
            assertArrayEquals(byteArrayOf(1, 0), off[1].copyOfRange(11, 13))
            val wrongEcho = (puffinSeqOf(off[0]) + 1) and 255
            deliverWhoop5Response(client, link, buildWhoop5CommandResponse(82, 1, echoedSeq = wrongEcho))
            val stale = Shadow.newInstanceOf(BluetoothGatt::class.java)
            ack(client, stale, off[0])
            ack(client, link, off[1])
            ShadowLooper.idleMainLooper(2100, TimeUnit.MILLISECONDS)
            assertTrue(client.imuSession.blocks)
            assertEquals(record, prefs.imuStopOwner)
            deliverWhoop5Response(client, link, buildWhoop5CommandResponse(82, if (positive) 1 else 0,
                echoedSeq = puffinSeqOf(off[0])))
            ack(client, link, off[1])
            assertTrue(client.imuSession.blocks)
            assertTrue(writes.none { puffinCmdOf(it) in listOf(22,34,81) })
            ShadowLooper.idleMainLooper(if (positive) 2500 else 11000, TimeUnit.MILLISECONDS)
            drainWrites(client)
            if (positive) {
                awaitOwnerClear(client)
                assertNull(prefs.imuStopOwner)
                assertFalse(client.imuSession.blocks)
                answerRange(client, link, writes)
                assertEquals(1, writes.count { puffinCmdOf(it) == 22 })
            } else {
                assertEquals(record, prefs.imuStopOwner)
                assertTrue(client.imuSession.state.value.note.orEmpty().contains("retry"))
                assertTrue(client.imuSession.blocks)
                identity("5AM000123")
                assertEquals(2, imuWrites(writes).size)
                assertTrue(writes.none { puffinCmdOf(it) in listOf(22,34,81) })
                val restart = newConnectedMgClient(mutableListOf(), deviceId = owner).first
                assertTrue(restart.imuSession.blocks)
            }
        }
    }

    @Test fun rcH21_automaticPeeksCompareFreshCorrelatedHeadsAndCountActualHistoryWrites() {
        val writes = mutableListOf<ByteArray>()
        val (client, gatt) = captureHistoryClient(writes)
        val now = System.currentTimeMillis() / 1000 - 100
        fun reply(seq: Int, trim: Long, write: Long = 900L, oldest: Long = now) {
            val body = SyntheticStrap.dataRangeBody(trim + 3, write, trim, 0, 1024, 1400,
                listOf(oldest to 1L, (now + 1) to 2L, (now + 2) to 3L, (now + 3) to 4L))
            deliverWhoop5Response(client, gatt, buildWhoop5CommandResponse(34, 1, body, seq))
            drainWrites(client)
        }
        fun begin(trigger: BackfillTrigger): Int {
            val before = writes.count { puffinCmdOf(it) == 34 }
            // Exercise each scheduler's normal request entry after its independent rate floor.
            setField(client, "lastBackfillAtMs", null)
            when (trigger) {
                BackfillTrigger.FOREGROUND -> client.onForeground()
                BackfillTrigger.MANUAL -> client.syncNow()
                BackfillTrigger.PERIODIC -> BleTestAccess.invokeMethod(client, "triggerPeriodicBackfill", emptyArray())
                else -> BleTestAccess.invokeMethod(client, "requestSync", arrayOf(BackfillTrigger::class.java), trigger)
            }
            ShadowLooper.runUiThreadTasks()
            drainWrites(client)
            assertEquals("fresh 34 for $trigger", before + 1, writes.count { puffinCmdOf(it) == 34 })
            return puffinSeqOf(writes.last { puffinCmdOf(it) == 34 })
        }
        fun finish(trim: Long) {
            deliverWhoop5Data(client, gatt, SyntheticStrapHistory.buildR18HistoricalRecord(trim, now, 65))
            deliverWhoop5Response(client, gatt, buildWhoop5HistoryEnd(17, now, trim, 49))
            deliverWhoop5Response(client, gatt, SyntheticStrapHistory.buildMetadataFrame(
                MetadataType.HISTORY_COMPLETE, 3, now, ByteArray(8)))
            drainUntil(client, "wire COMPLETE") { !client.state.value.backfilling }
            drainWrites(client)
            reply(puffinSeqOf(writes.last { puffinCmdOf(it) == 34 }), trim)
        }
        fun kicks() = writes.count { puffinCmdOf(it) == 22 }
        reply(begin(BackfillTrigger.CONNECT), 40)
        assertEquals(1, kicks())
        finish(40)
        for (trigger in listOf(BackfillTrigger.CONNECT, BackfillTrigger.FOREGROUND, BackfillTrigger.PERIODIC,
                BackfillTrigger.STRAP, BackfillTrigger.AUTO_CONTINUE)) {
            reply(begin(trigger), 40, write = 901)
            assertFalse(client.state.value.backfilling)
            assertEquals("unchanged head after $trigger", 1, kicks())
        }
        val seq = begin(BackfillTrigger.CONNECT)
        reply((seq + 1) and 255, 41)
        ShadowLooper.idleMainLooper(2100, TimeUnit.MILLISECONDS)
        assertFalse(client.state.value.backfilling)
        assertEquals("uncorrelated reply and fallback cannot bypass hold", 1, kicks())
        reply(begin(BackfillTrigger.PERIODIC), 41)
        assertEquals(2, kicks())
        finish(41)
        reply(begin(BackfillTrigger.MANUAL), 41)
        assertEquals(3, kicks())
        BleTestAccess.invokeMethod(client, "onBackfillTimeout", emptyArray())
        client.syncNow()
        ShadowLooper.idleMainLooper(3000, TimeUnit.MILLISECONDS)
        drainWrites(client)
        assertEquals("accepted zero-frame attempt fences retry and manual", 3, kicks())
        assertReceiveOnlyWrites(writes)
    }

    @Test fun rcH21_timeoutBeforeRangeRecoversOnlyOnCorrelatedRangeAndResamplesOnce() {
        val writes = mutableListOf<ByteArray>()
        val (client, gatt) = captureHistoryClient(writes)
        val now = System.currentTimeMillis() / 1000 - 60
        val body = SyntheticStrap.dataRangeBody(43, 900, 40, 0, 1024, 1400,
            List(4) { now to it.toLong() })
        fun complete() {
            deliverWhoop5Response(client, gatt, SyntheticStrapHistory.buildMetadataFrame(
                MetadataType.HISTORY_COMPLETE, 3, now, ByteArray(8)))
            drainUntil(client, "wire COMPLETE") { !client.state.value.backfilling }
            drainWrites(client)
        }
        fun begin(): Int {
            beginHistory(client, BackfillTrigger.CONNECT)
            drainWrites(client)
            return puffinSeqOf(writes.last { puffinCmdOf(it) == 34 })
        }
        fun kicks() = writes.count { puffinCmdOf(it) == 22 }
        begin()
        ShadowLooper.idleMainLooper(2100, TimeUnit.MILLISECONDS)
        drainWrites(client)
        assertEquals(1, kicks())
        complete() // no frames retained, original baseline unknown
        val missing = begin()
        deliverWhoop5Response(client, gatt, buildWhoop5CommandResponse(34, 1, body, (missing + 1) and 255))
        ShadowLooper.idleMainLooper(2100, TimeUnit.MILLISECONDS)
        assertEquals(1, kicks())
        val seq = begin()
        deliverWhoop5Response(client, gatt, buildWhoop5CommandResponse(34, 1, body, seq))
        drainWrites(client)
        assertEquals(2, kicks())
        deliverWhoop5Data(client, gatt, SyntheticStrapHistory.buildR18HistoricalRecord(1, now, 65))
        deliverWhoop5Response(client, gatt, buildWhoop5HistoryEnd(17, now, 40, 49))
        complete()
        val repeat = begin()
        deliverWhoop5Response(client, gatt, buildWhoop5CommandResponse(34, 1, body, repeat))
        drainWrites(client)
        assertEquals(2, kicks())
        assertReceiveOnlyWrites(writes)
    }

    @Test fun rcH21_reconnectReservesReplacementForExplicitEcgOrImuRecord() {
        for (screen in CaptureScreen.entries) {
            val writes = mutableListOf<ByteArray>()
            val (client, original) = captureHistoryClient(writes)
            val prefs = PuffinExperiment.from(RuntimeEnvironment.getApplication())
            prefs.ecgEnabled = true
            prefs.imuEnabled = true
            client.assembly.probes.ecgCaptureStopLatch = EcgCaptureStopLatch(EcgCaptureStopLatch.InMemoryBacking())
            beginHistory(client, BackfillTrigger.CONNECT)
            ShadowLooper.idleMainLooper(2100, TimeUnit.MILLISECONDS)
            drainWrites(client)
            val now = System.currentTimeMillis() / 1000 - 60
            repeat(5) { seq ->
                deliverWhoop5Response(client, original, buildWhoop5HistoryEnd(17, now, 220, 49, seq))
                val drain = field(client, "lastBackfillDrainJob") as kotlinx.coroutines.Job
                drainUntil(client, "peek END retained") { drain.isCompleted }
                ShadowLooper.idleMainLooper(2, TimeUnit.SECONDS)
            }
            ShadowLooper.idleMainLooper(3, TimeUnit.SECONDS)
            assertFalse(client.state.value.backfilling)
            assertFalse("clean peek-repeat-limit must not latch SYNC FENCED", client.state.value.historyCaptureBlocked)
            // Simulate a genuinely unsettled history transfer before testing fenced capture replacement.
            setField(client, "linkHasUnsettledHistoryAttempt", true)
            client.assembly.projection._state.value = client.assembly.projection._state.value.copy(historyCaptureBlocked = true)
            assertTrue(client.state.value.historyCaptureBlocked)
            client.reconnectForCapture(screen)
            assertTrue(client.capturePriority.reserved.value)
            assertFalse(client.capturePriority.permits(screen, original))
            val callback = field(client, "gattCallback") as android.bluetooth.BluetoothGattCallback
            callback.onConnectionStateChange(original, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
            assertTrue(client.state.value.historyCaptureBlocked)
            callback.onConnectionStateChange(original, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_DISCONNECTED)
            val successor = field(client, "gatt") as BluetoothGatt
            assertNotSame(original, successor)
            assertEquals(original.device.address, successor.device.address)
            setField(client, "gattOps", CapturingGattOps(writes))
            callback.onConnectionStateChange(successor, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
            finishReplacementDiscovery(client, successor, callback)
            drainWrites(client)
            assertFalse(client.state.value.encryptedBond)
            if (screen == CaptureScreen.ECG) client.claspEcg.start() else client.imuSession.start(30)
            assertTrue(client.capturePriority.reserved.value)
            setField(client, "cmdCharacteristic", BluetoothGattCharacteristic(SyntheticStrap.WHOOP5_CMD_CHAR, 0, 0))
            setField(client, "connectedFamily", DeviceFamily.WHOOP5)
            setField(client, "disModelNumber", "MG")
            setField(client, "disSerial", "5AM000123")
            setField(client, "connectHandshakeDone", true)
            @Suppress("UNCHECKED_CAST")
            val state = field(client, "_state") as MutableStateFlow<LiveState>
            state.value = state.value.copy(bonded = true, encryptedBond = true)
            deliverWhoop5Response(client, original, SyntheticStrapHistory.buildMetadataFrame(
                MetadataType.HISTORY_COMPLETE, 2, now, ByteArray(8)))
            assertTrue(client.capturePriority.reserved.value)
            beginHistory(client, BackfillTrigger.CONNECT)
            ShadowLooper.idleMainLooper(2100, TimeUnit.MILLISECONDS)
            drainWrites(client)
            assertEquals(1, writes.count { puffinCmdOf(it) == 22 })
            assertTrue(client.capturePriority.reserved.value)
            assertTrue(writes.none { puffinCmdOf(it) in ecgStartupOpcodes || puffinCmdOf(it) in imuOpcodes })
            if (screen == CaptureScreen.ECG) {
                assertEcgStarts(client, writes, nativeStart = true)
                val startCount = writes.size
                client.claspEcg.stop()
                drainUntil(client, "ECG OFFs") {
                    writes.drop(startCount).map(::puffinCmdOf).containsAll(EcgCaptureStopLatch.REQUIRED_OFF_OPCODES)
                }
                writes.drop(startCount).filter { puffinCmdOf(it) in EcgCaptureStopLatch.REQUIRED_OFF_OPCODES }
                    .forEach { ack(client, successor, it) }
                ShadowLooper.idleMainLooper(client.assembly.probes.ecgCaptureStopLatch.quietWindowMs + 1, TimeUnit.MILLISECONDS)
                drainUntil(client, "verified ECG stop on successor") { !client.ecgMayBeRunning }
            } else {
                client.imuSession.start(30)
                drainUntil(client, "explicit IMU Record") { writes.map(::puffinCmdOf).containsAll(listOf(81, 106)) }
                val startCount = writes.size
                client.imuSession.stop()
                drainWrites(client)
                val off = writes.drop(startCount).filter { puffinCmdOf(it) in imuOpcodes }
                assertEquals(2, off.size)
                commitStop(client, successor, off)
            }
            assertNull(lease(client).owner)
            assertFalse(client.capturePriority.reserved.value)
            assertReceiveOnlyWrites(writes)
        }
    }

    @Test fun rcH21_cleanCompleteLetsImuRecordAndVerifyStopOnSameGatt() {
        val writes = mutableListOf<ByteArray>()
        val (client, gatt) = captureHistoryClient(writes)
        PuffinExperiment.from(RuntimeEnvironment.getApplication()).imuEnabled = true
        beginHistory(client, BackfillTrigger.CONNECT)
        ShadowLooper.idleMainLooper(2100, TimeUnit.MILLISECONDS)
        drainWrites(client)
        deliverWhoop5Response(client, gatt, SyntheticStrapHistory.buildMetadataFrame(
            MetadataType.HISTORY_COMPLETE, 2, System.currentTimeMillis() / 1000, ByteArray(8)))
        drainUntil(client, "sole accepted attempt completed") { !client.state.value.backfilling }
        assertFalse(client.state.value.historyCaptureBlocked)
        assertNull(lease(client).owner)
        client.imuSession.start(30)
        drainUntil(client, "same-link IMU Record") { writes.map(::puffinCmdOf).containsAll(listOf(81, 106)) }
        val before = writes.size
        client.imuSession.stop()
        drainWrites(client)
        val off = writes.drop(before).filter { puffinCmdOf(it) in imuOpcodes }
        assertEquals(2, off.size)
        commitStop(client, gatt, off)
        assertReceiveOnlyWrites(writes)
    }

    @Test fun rcH21_reservationClearsOnDismissWrongReplacementAndFailedReplacement() {
        val priority = CapturePriorityReconnect()
        val old = Any()
        val next = Any()
        assertTrue(priority.reserve(CaptureScreen.IMU, "a", old, 10))
        priority.dismiss(CaptureScreen.ECG)
        assertTrue(priority.reserved.value)
        priority.dismiss(CaptureScreen.IMU)
        assertFalse(priority.reserved.value)
        assertTrue(priority.reserve(CaptureScreen.ECG, "a", old, 10))
        assertTrue(priority.disconnected(old))
        priority.connected(next, "b", 11)
        assertFalse(priority.reserved.value)
        assertTrue(priority.reserve(CaptureScreen.ECG, "a", old, 10))
        assertTrue(priority.disconnected(old))
        assertFalse(priority.disconnected(next))
        assertFalse(priority.reserved.value)
    }

    @Test fun rcH21_correlatedStructuredRangeRecoversUnknownOrUndeliveredHead() {
        val heads = com.noop.ble.offload.MgHistoryHead()
        val now = System.currentTimeMillis() / 1000
        fun range(trim: Long = 20, capacity: Long = 1024, write: Long = 200, boundary: Long = now - 100):
            com.noop.ble.offload.RangeSnapshot {
            val body = SyntheticStrap.dataRangeBody(trim + 3, write, trim, 0, capacity, 1400,
                listOf(boundary to 1L, now to 2L, now to 3L, now to 4L))
            val wire = buildWhoop5CommandResponse(34, 1, body, 7)
            val family = DeviceFamily.WHOOP5
            val parsed = com.noop.protocol.DataRangeReply.parse(wire, family, Framing.verifyFrame(wire, family).ok, now)
            return com.noop.ble.offload.RangeSnapshot.from(parsed)!!
        }
        val ring = range()
        assertTrue(ring.isValidStructuredRing())
        for (coverage in listOf(Coverage.EMPTY, Coverage.PARTIAL, Coverage.SAMPLED)) {
            heads.remember("device", null, coverage, link = 1, withheldInAckMode = false)
            assertFalse(heads.admit("device", null, manual = false, peek = true, link = 2))
            assertTrue(heads.admit("device", ring, manual = false, peek = true, link = 2))
            heads.remember("device", ring, coverage, link = 2, withheldInAckMode = false)
            assertFalse(heads.admit("device", ring, manual = false, peek = true, link = 2))
            assertEquals(coverage != Coverage.SAMPLED, heads.admit("device", ring, manual = false, peek = true, link = 3))
        }
        assertFalse(heads.claimPartialRetry("device", ring))
        heads.remember("device", ring, Coverage.STORE_FAILURE, 2, false)
        assertFalse(heads.claimPartialRetry("device", ring))
        heads.remember("device", ring, Coverage.PARTIAL, 2, false)
        assertFalse(heads.claimPartialRetry("device", range(trim = 21)))
        assertFalse(heads.claimPartialRetry("device", ring.copy(newestValidity = "FUTURE")))
        assertTrue(heads.claimPartialRetry("device", ring))
        assertFalse(heads.claimPartialRetry("device", ring))
        assertTrue(heads.admit("device", ring, false, true, 4))
        heads.acceptedKick("device", ring, replacement = true)
        assertFalse(heads.admit("device", ring, false, true, 4))
        assertFalse(heads.admit("device", ring, false, true, 3))
        heads.remember("device", ring, Coverage.SAMPLED, 3, false)
        fun admit(r: com.noop.ble.offload.RangeSnapshot) = heads.admit("device", r, false, true, 3)
        assertFalse(admit(range(write = 210, boundary = now - 50)))
        assertTrue(admit(range(trim = 22)))
        assertTrue(admit(range(capacity = 2048)))
        assertTrue(heads.admit("other", ring, false, true, 3))
        heads.remember("device", ring, Coverage.SAMPLED, 3, withheldInAckMode = true)
        assertFalse(heads.admit("device", ring, false, false, 3))
        assertTrue(heads.admit("device", null, true, false, 3))
    }

    @Test fun rcH21_abandonedReplacementRestoresOrdinaryRecoveryUnlessOwnerDisconnectedOrSwitched() {
        for (manual in listOf(false, true)) for (ending in listOf("cancel", "timeout", "open-failed", "open-threw", "disconnect", "switch")) {
            val writes = mutableListOf<ByteArray>()
            val (client, old) = captureHistoryClient(writes)
            setField(client, "linkHasUnsettledHistoryAttempt", true)
            val callback = field(client, "gattCallback") as android.bluetooth.BluetoothGattCallback
            if (manual) {
                client.syncNow()
                ShadowLooper.runUiThreadTasks()
            } else client.reconnectForCapture(CaptureScreen.ECG)
            assertTrue(client.capturePriority.reserved.value)
            when (ending) {
                "cancel" -> client.cancelCaptureReplacement(if (manual) null else CaptureScreen.ECG)
                "timeout" -> (field(client, "captureReplacementTimeout") as Runnable).run()
                "open-failed", "open-threw" -> {
                    var calls = 0
                    client.assembly.link.platformGatt = { _, _ ->
                        calls++
                        if (ending == "open-threw") throw android.os.DeadObjectException()
                        null
                    }
                    callback.onConnectionStateChange(old, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_DISCONNECTED)
                    assertEquals(1, calls)
                }
                "disconnect" -> client.disconnect()
                "switch" -> client.preferredAddress = "AA:BB:CC:DD:EE:11"
            }
            callback.onConnectionStateChange(old, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_DISCONNECTED)
            assertFalse(client.capturePriority.reserved.value)
            val recover = ending !in listOf("disconnect", "switch")
            assertEquals(ending, recover, field(client, "pendingReconnectRunnable") != null)
            assertEquals(ending, !recover, field(client, "intentionalDisconnect"))
            assertFalse(writes.any { puffinCmdOf(it) in listOf(34, 22) })
            assertReceiveOnlyWrites(writes)
        }
    }

    @Test fun rcH21_missingTokenCoalescesAndInterveningDataOrChangedEndResetsEvidence() {
        val writes = mutableListOf<ByteArray>()
        val (client, gatt) = captureHistoryClient(writes)
        beginHistory(client, BackfillTrigger.CONNECT)
        ShadowLooper.idleMainLooper(2100, TimeUnit.MILLISECONDS)
        drainWrites(client)
        val now = System.currentTimeMillis() / 1000L - 60
        fun receive(frame: ByteArray) {
            val rawType = com.noop.protocol.HistoryMetadata.rawType(frame, DeviceFamily.WHOOP5)
            if (rawType == 49 || rawType == 56) {
                deliverWhoop5Response(client, gatt, frame)
            } else {
                deliverWhoop5Data(client, gatt, frame)
            }
            val job = field(client, "lastBackfillDrainJob") as kotlinx.coroutines.Job
            drainUntil(client, "frame drained") { job.isCompleted }
        }
        receive(SyntheticStrapHistory.buildR18HistoricalRecord(1, now, 64))
        repeat(5) { receive(buildWhoop5HistoryEnd(16, now, 10, 49, it)) }
        val sync = field(client, "sync") as HistorySync
        assertTrue(sync.isRepeatingItsEnd)
        assertEquals(1, sync.totals.blocks)
        receive(buildWhoop5HistoryEnd(16, now + 1, 10, 49, 6))
        assertFalse(sync.isRepeatingItsEnd)
        repeat(4) { receive(buildWhoop5HistoryEnd(16, now + 1, 10, 49, it)) }
        assertTrue(sync.isRepeatingItsEnd)
        receive(SyntheticStrapHistory.buildR18HistoricalRecord(2, now + 2, 65))
        ShadowLooper.idleMainLooper(6, TimeUnit.SECONDS)
        assertFalse(sync.isRepeatingItsEnd)
        assertTrue(client.state.value.backfilling)
        PuffinExperiment.from(RuntimeEnvironment.getApplication()).imuEnabled = true
        client.imuSession.start(30)
        assertFalse(client.imuSession.blocks)
        assertFalse(client.claspEcg.tryAcquireRecordLease())
        assertReceiveOnlyWrites(writes)
    }

    // -------------------------------------------------------------------------
    // MG-F00a: 4-byte WHOOP 5/MG HISTORY_END (limit = 25, trim = 53784)
    // -------------------------------------------------------------------------

    @Test
    fun mgF00a_fourByteWhoop5HistoryEndStoresItsRecordAndTellsTheStrapNothing() = runBlocking {
        val trim = 53_784L
        val endFrame = buildWhoop5HistoryEnd(innerLen = 17, unix = 1_760_000_020L, trim = trim)
        assertEquals(29, endFrame.size)
        assertEquals(25, Framing.payloadLimit(endFrame, DeviceFamily.WHOOP5))

        val token = EndToken.parse(endFrame, DeviceFamily.WHOOP5)
        assertNotNull("Real 50.38.1.0 4-byte WHOOP5 HISTORY_END must parse", token)
        assertEquals(4, token!!.wireTokenBytes)
        assertFalse(token.hasSecondWord)
        assertEquals(trim, token.trim)
        assertEquals(0L, token.secondWord)
        assertArrayEquals(endFrame.copyOfRange(21, 25), token.rawBytes)
        assertFalse("Must never leak CRC32 trailer into token hex", token.hex.length > 8)

        val ledger = InMemoryHistoryOffloadLedger()
        val archive = InMemoryRawChunkArchive()
        // Also with the user's yes: the strap may be told only with eight bytes.
        val sync = syncOf(HistoryCoreStandIn(), "synthetic-mg-01", ledger, tell = { error("nothing may be told") }, rawCopy = archive)
        sync.give(SyntheticStrapHistory.buildMetadataFrame(MetadataType.HISTORY_START, 1, 1_760_000_000L, ByteArray(8)))
        sync.give(SyntheticStrapHistory.buildR18HistoricalRecord(1L, 1_760_000_010L, 64))
        sync.give(endFrame)

        assertFalse("a short END is no failure to store", sync.totals.isStalled)
        assertTrue(sync.totals.hasShortEnd)
        assertEquals("the record is stored", 1, sync.totals.records)
        assertEquals(1, archive.outbox.allBatches().size)
        val row = ledger.latestAttempt()!!.chunkRows.single()
        assertEquals("shortEnd", row.withheldReason)
        assertEquals(trim, row.trim)
    }

    // -------------------------------------------------------------------------
    // MG-F00b: Truly truncated WHOOP 5 HISTORY_END (limit = 24)
    // -------------------------------------------------------------------------

    @Test
    fun mgF00b_afterATruncatedEndNoLaterOneOfThatSyncIsTold() = runBlocking {
        val truncated = buildWhoop5HistoryEnd(innerLen = 16, unix = 1_760_000_020L, trim = 53_784L)
        assertEquals(28, truncated.size)
        assertEquals(24, Framing.payloadLimit(truncated, DeviceFamily.WHOOP5))
        assertNull("Truncated WHOOP5 END (limit=24) must return null", EndToken.parse(truncated, DeviceFamily.WHOOP5))

        val ledger = InMemoryHistoryOffloadLedger()
        val archive = InMemoryRawChunkArchive()
        var acks = 0
        val sync = syncOf(HistoryCoreStandIn(), "synthetic-mg-02", ledger, tell = { acks++; AckDisposition.SENT }, rawCopy = archive)
        sync.give(SyntheticStrapHistory.buildMetadataFrame(MetadataType.HISTORY_START, 1, 1_760_000_000L, ByteArray(8)))
        sync.give(SyntheticStrapHistory.buildR18HistoricalRecord(1L, 1_760_000_010L, 68))
        sync.give(truncated)
        assertFalse(sync.totals.isStalled)
        assertEquals(1, archive.outbox.allBatches().size)
        assertEquals("shortEnd", ledger.latestAttempt()!!.chunkRows.single().withheldReason)

        val full = buildWhoop5HistoryEnd(21, 1_760_000_040L, 54_000L, 49)
        sync.give(SyntheticStrapHistory.buildR18HistoricalRecord(2L, 1_760_000_030L, 69))
        sync.give(full)
        assertEquals(2, archive.outbox.allBatches().size)
        assertEquals("an END stands for the block before it as well", 0, acks)

        assertTrue(sync.beginFor(ledger))
        sync.give(full)
        assertEquals(1, acks)
    }

    // -------------------------------------------------------------------------
    // MG-F00c: 109-byte GET_HELLO + Unified (Hello || DIS 0x2A26) qualification
    // -------------------------------------------------------------------------

    @Test
    fun mgF00c_109ByteHelloRemainsUnknownWhileDis2A26QualifiesFirmwareCleanly() {
        val syntheticSerial = "5SYN000123"
        val syntheticToken = "SYNTHTOKEN99"
        val body109 = ByteArray(109).apply {
            this[0] = 1
            this[1] = 0x52
            this[2] = 0x03
            syntheticSerial.toByteArray().copyInto(this, 14)
            syntheticToken.toByteArray().copyInto(this, 49)
            this[91] = 50; this[92] = 38; this[93] = 1; this[94] = 0
        }

        // 1. HelloDecoder stays strictly honest: 109-byte body is Unknown with zero guessed version or leaked identity.
        val decoded = HelloDecoder.decode(body109)
        assertTrue(decoded is HelloDecoder.Hello.Unknown)
        val unknown = decoded as HelloDecoder.Hello.Unknown
        assertEquals(109, unknown.length)
        assertEquals(28, unknown.hexWindow.length)
        assertFalse(unknown.hexWindow.contains(syntheticSerial))
        assertFalse(unknown.hexWindow.contains(syntheticToken))

        // 2. Unified (Hello || DIS 0x2A26) qualification succeeds cleanly with DIS_0x2A26 provenance.
        val qual = qualifyWhoop5Firmware(hello = unknown, disFirmware = "50.38.1.0")
        assertTrue(qual.qualified)
        assertEquals("50.38.1.0", qual.resolvedFirmware)
        assertEquals(FirmwareQualificationSource.DIS_0x2A26, qual.source)
        assertFalse("helloDecoded must remain strictly false for 109-byte unknown shape", qual.helloDecoded)
        assertNotNull(qual.diagnosticLine)
        assertTrue(qual.diagnosticLine!!.contains("DIS_0x2A26"))
        assertTrue(qual.diagnosticLine!!.contains("50.38.1.0"))
        assertFalse("Must NOT log misleading 'no version decoded' failure once DIS attested", qual.diagnosticLine!!.contains("no version decoded"))
        assertFalse(qual.diagnosticLine!!.contains(syntheticSerial))
        assertFalse(qual.diagnosticLine!!.contains(syntheticToken))

        // 3. FirmwareCapabilityEvidence records DIS provenance while keeping helloDecoded = NO.
        val acc = LinkSessionAccumulator("link-mg-109", 1_760_000_000_000L, deviceId = "AA:11:22:33:44:55", hardwareFamily = "whoop5")
        acc.setHelloUnknownShape(109, unknown.hexWindow)
        acc.setDis(fwRev = "50.38.1.0")
        val obs = FirmwareCapabilityEvidence.observe(acc.snapshot(), HistoryAssessment(), 1_760_000_010_000L, endOfLink = true)
        assertNotNull("DIS 0x2A26 fallback must qualify capability observation even before setFirmware", obs)
        assertEquals("50.38.1.0", obs!!.firmwareVersion)
        assertEquals(LinkIdentity.FW_SOURCE_DIS, obs.fwSource)
        assertEquals(TriState.NO, obs.helloDecoded)

        // 4. Live WhoopBleClient path: DIS 0x2A26 followed by 109-byte GET_HELLO qualifies without "no version decoded".
        val ctx = RuntimeEnvironment.getApplication()
        val client = WhoopBleClient(ctx, bleLooper = Looper.getMainLooper())
        val ledger = InMemoryLinkLedger()
        val caps = InMemoryFirmwareCapabilityStore(ledger)
        client.diagnosticLinkLedger = ledger
        client.assembly.diagnostics.firmwareCapabilityStore = caps
        val gatt = Shadow.newInstanceOf(BluetoothGatt::class.java)
        BluetoothGatt::class.java.getDeclaredField("mDevice").apply { isAccessible = true }
            .set(gatt, BluetoothAdapter.getDefaultAdapter().getRemoteDevice("AA:BB:CC:DD:EE:01"))
        val disFwUuid = UUID.fromString("00002a26-0000-1000-8000-00805f9b34fb")
        val disChar = BluetoothGattCharacteristic(disFwUuid, BluetoothGattCharacteristic.PROPERTY_READ, 0)
        val respChar = BluetoothGattCharacteristic(SyntheticStrap.WHOOP5_RESPONSE_CHAR, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)
        val cb = field(client, "gattCallback") as android.bluetooth.BluetoothGattCallback
        setField(client, "gatt", gatt)
        setField(client, "gattOps", SyntheticStrapGattOps(SyntheticStrap(), gatt, cb, mapOf(respChar.uuid to respChar)))
        client.assembly.linkEvent(LinkInput.DirectConnect(false))
        cb.onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        ShadowLooper.idleMainLooper()
        setField(client, "connectedFamily", DeviceFamily.WHOOP5)

        // Deliver DIS 0x2A26 = "50.38.1.0", then 109-byte GET_HELLO reply.
        cb.onCharacteristicRead(gatt, disChar, "50.38.1.0".toByteArray(Charsets.UTF_8), BluetoothGatt.GATT_SUCCESS)
        val helloFrame = buildWhoop5CommandResponse(CommandNumber.GET_HELLO.rawValue, status = 1, body = body109)
        cb.onCharacteristicChanged(gatt, respChar, helloFrame)
        ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS)

        @Suppress("UNCHECKED_CAST")
        val logs = synchronized(field(client, "logBuffer")!!) { (field(client, "logBuffer") as Collection<String>).joinToString("\n") }
        assertEquals("50.38.1.0", client.state.value.strapFirmware)
        assertTrue("Expected DIS_0x2A26 qualification line in logs:\n$logs", logs.contains("fw gate: qualified via DIS_0x2A26 (50.38.1.0)"))
        assertFalse("Must not log misleading 'no version decoded' once DIS attested:\n$logs", logs.contains("fw gate: no version decoded"))
        assertFalse(logs.contains(syntheticSerial))
        assertFalse(logs.contains(syntheticToken))
    }

    // -------------------------------------------------------------------------
    // MG-F01: Centralized MgCommandGate (forbidden, bounds, recheck, safe stop)
    // -------------------------------------------------------------------------

    @Test
    fun mgF01_commandGateBlocksForbiddenOutOfRangeSwappedRevokedAndAllowsSafeStopAfterOptOut() {
        val baseCtx = MgCommandGate.GateContext(
            deviceId = "synthetic-mg-A",
            connectedFamily = DeviceFamily.WHOOP5,
            isMgAttested = true,
            encryptedBond = true,
            consentArmed = true,
            linkGeneration = 7,
        )
        assertFalse("GateContext.baselineSnapshotPresent must fail closed by default", baseCtx.baselineSnapshotPresent)
        val persistent119 = MgCommandGate.CommandRequest(
            opcode = 119,
            payload = DeviceConfigWriteGate.writePayload(true),
            intent = MgCommandGate.Intent.PERSISTENT_CONFIG_WRITE,
            configKey = DeviceConfigWriteGate.ECG_RAW_DATA_KEY,
        )
        assertFalse("Default GateContext without baselineSnapshotPresent must refuse persistent write", MgCommandGate.evaluateEnqueue(persistent119, baseCtx).allowed)
        assertTrue("Persistent write succeeds when baselineSnapshotPresent=true", MgCommandGate.evaluateEnqueue(persistent119, baseCtx.copy(baselineSnapshotPresent = true)).allowed)

        // 1. Forbidden opcodes unconditionally blocked across ALL intents and consent states.
        val forbidden = CommandSendPolicy.FORBIDDEN.keys + setOf(25, 29, 32, 33, 155, 156, 157, 158, 159)
        for (op in forbidden) {
            for (intent in MgCommandGate.Intent.entries) {
                val decision = MgCommandGate.evaluateEnqueue(
                    MgCommandGate.CommandRequest(op, byteArrayOf(0x01, 0x00), intent),
                    baseCtx,
                )
                assertFalse("Forbidden opcode $op must ALWAYS be denied for $intent", decision.allowed)
            }
        }

        // 2. Out-of-range payloads rejected before enqueueing.
        val badRequests = listOf(
            MgCommandGate.CommandRequest(124, byteArrayOf(0x01, 0x00), MgCommandGate.Intent.NORMAL_CONTROL), // 124=0 refused by HW
            MgCommandGate.CommandRequest(124, byteArrayOf(0x01, 0x03), MgCommandGate.Intent.NORMAL_CONTROL),
            MgCommandGate.CommandRequest(125, byteArrayOf(0x01, 0x02), MgCommandGate.Intent.NORMAL_CONTROL),
            MgCommandGate.CommandRequest(139, byteArrayOf(0x02, 0x01), MgCommandGate.Intent.NORMAL_CONTROL),
            MgCommandGate.CommandRequest(123, byteArrayOf(0x01, 0x00), MgCommandGate.Intent.PERSISTENT_CONFIG_WRITE),
            MgCommandGate.CommandRequest(81, byteArrayOf(0x05), MgCommandGate.Intent.NORMAL_CONTROL),
            MgCommandGate.CommandRequest(106, byteArrayOf(0x01, 0x09), MgCommandGate.Intent.NORMAL_CONTROL),
            MgCommandGate.CommandRequest(119, byteArrayOf(0x01, 0x02), MgCommandGate.Intent.PERSISTENT_CONFIG_WRITE),
            MgCommandGate.CommandRequest(120, byteArrayOf(0x01, 0x02), MgCommandGate.Intent.PERSISTENT_CONFIG_WRITE),
            MgCommandGate.CommandRequest(23, byteArrayOf(0x01, 0x02, 0x03), MgCommandGate.Intent.HISTORY_ACK_23),
            // Direct opcode 23 through NORMAL_CONTROL must always be refused
            MgCommandGate.CommandRequest(23, ByteArray(9) { if (it == 0) 1 else 0x11 }, MgCommandGate.Intent.NORMAL_CONTROL),
        )
        for (req in badRequests) {
            assertFalse("Out-of-range/bad request $req must be denied", MgCommandGate.evaluateEnqueue(req, baseCtx).allowed)
        }

        // 3. Valid ECG START allowed at enqueue, but DENIED at dispatch if device swaps, generation advances, or consent revokes!
        val ecgStart = MgCommandGate.CommandRequest(
            opcode = 124,
            payload = byteArrayOf(0x01, Whoop5Ecg.ControlSignal.START.raw.toByte()),
            intent = MgCommandGate.Intent.NORMAL_CONTROL,
        )
        assertTrue(MgCommandGate.evaluateEnqueue(ecgStart, baseCtx).allowed)
        assertFalse(
            "Device swap must block queued command at dispatch",
            MgCommandGate.evaluateDispatch(ecgStart, baseCtx, baseCtx.copy(deviceId = "synthetic-mg-B")).allowed,
        )
        assertFalse(
            "Link generation change (disconnect/reconnect) must block queued command at dispatch",
            MgCommandGate.evaluateDispatch(ecgStart, baseCtx, baseCtx.copy(linkGeneration = 8)).allowed,
        )
        assertFalse(
            "Consent revocation must block queued start command at dispatch",
            MgCommandGate.evaluateDispatch(ecgStart, baseCtx, baseCtx.copy(consentArmed = false)).allowed,
        )
        assertFalse(
            "Non-MG strap must block MG-only ECG command",
            MgCommandGate.evaluateEnqueue(ecgStart, baseCtx.copy(isMgAttested = false)).allowed,
        )

        // 4. SAFE_STOP_OR_RESTORE MUST stay allowed even after owner toggles opt-out OFF!
        val revokedCtx = baseCtx.copy(consentArmed = false)
        val safeStops = listOf(
            MgCommandGate.CommandRequest(124, byteArrayOf(0x01, Whoop5Ecg.ControlSignal.STOP.raw.toByte()), MgCommandGate.Intent.SAFE_STOP_OR_RESTORE),
            MgCommandGate.CommandRequest(125, byteArrayOf(0x01, 0x00), MgCommandGate.Intent.SAFE_STOP_OR_RESTORE),
            MgCommandGate.CommandRequest(139, byteArrayOf(0x01, 0x00), MgCommandGate.Intent.SAFE_STOP_OR_RESTORE),
            MgCommandGate.CommandRequest(81, byteArrayOf(0x00), MgCommandGate.Intent.SAFE_STOP_OR_RESTORE),
            MgCommandGate.CommandRequest(82, byteArrayOf(0x01), MgCommandGate.Intent.SAFE_STOP_OR_RESTORE),
            MgCommandGate.CommandRequest(106, byteArrayOf(0x01, 0x00), MgCommandGate.Intent.SAFE_STOP_OR_RESTORE),
            MgCommandGate.CommandRequest(
                119,
                byteArrayOf(0x01) + Whoop5Config.payloadBody(DeviceConfigWriteGate.ECG_RAW_DATA_KEY, DeviceConfigWriteGate.DISABLED_VALUE),
                MgCommandGate.Intent.SAFE_STOP_OR_RESTORE,
            ),
            MgCommandGate.CommandRequest(
                120,
                byteArrayOf(0x01) + Whoop5Config.payloadBody(Whoop5Config.enableR22Sequence.first().name, Whoop5Config.FEATURE_FLAG_OFF_VALUE),
                MgCommandGate.Intent.SAFE_STOP_OR_RESTORE,
            ),
        )
        for (req in safeStops) {
            assertTrue("SAFE_STOP_OR_RESTORE must remain reachable after opt-out OFF for op=${req.opcode}", MgCommandGate.evaluateEnqueue(req, revokedCtx).allowed)
            assertTrue("SAFE_STOP_OR_RESTORE must pass dispatch recheck on same link", MgCommandGate.evaluateDispatch(req, revokedCtx, revokedCtx).allowed)
        }
        // Start payload disguised as SAFE_STOP_OR_RESTORE MUST be denied!
        assertFalse(
            "ECG START disguised as SAFE_STOP_OR_RESTORE must be denied",
            MgCommandGate.evaluateEnqueue(ecgStart.copy(intent = MgCommandGate.Intent.SAFE_STOP_OR_RESTORE), revokedCtx).allowed,
        )
    }

    // -------------------------------------------------------------------------
    // MG-F02: ecgMayBeRunning stop latch (STOP_PENDING across stop/disconnect;
    //         clears ONLY after 3 OFF ACKs + quiet window with zero R17 frames)
    // -------------------------------------------------------------------------

    @Test
    fun mgF02_ecgStopLatchRemainsStopPendingAcrossVoidStopAndDisconnectUntilAllThreeOffAcksAndQuietWindow() {
        val backing = EcgCaptureStopLatch.InMemoryBacking()
        val latch = EcgCaptureStopLatch(backing, quietWindowMs = 10_000L)
        val dev = "synthetic-mg-ecg"

        assertEquals(EcgCaptureLifecycleState.IDLE, latch.stateFor(dev))
        assertFalse(latch.mayBeRunning(dev))

        // Start latches RUNNING via synchronous backing write.
        assertTrue(latch.onStartRequested(dev))
        assertEquals(EcgCaptureLifecycleState.RUNNING, latch.stateFor(dev))
        assertTrue(latch.mayBeRunning(dev))

        // Stop transitions to STOP_PENDING (NOT immediately IDLE!).
        val attempt1 = latch.onStopRequested(dev, linkGeneration = 1)
        assertEquals(EcgCaptureLifecycleState.STOP_PENDING, latch.stateFor(dev))
        assertTrue("ecgMayBeRunning must stay true in STOP_PENDING", latch.mayBeRunning(dev))
        assertTrue(latch.onOffCommandDispatched(dev, linkGeneration = 1, stopAttemptId = attempt1, opcode = 124, commandSeq = 10))
        assertTrue(latch.onOffCommandDispatched(dev, linkGeneration = 1, stopAttemptId = attempt1, opcode = 125, commandSeq = 11))
        assertTrue(latch.onOffCommandDispatched(dev, linkGeneration = 1, stopAttemptId = attempt1, opcode = 139, commandSeq = 12))

        // Partial OFF ACKs (2/3) + rejected 3rd ACK cannot clear latch.
        assertFalse(latch.onOffCommandResponse(dev, linkGeneration = 1, opcode = 124, echoedCommandSeq = 10, success = true, nowMs = 1_000L))
        assertFalse(latch.onOffCommandResponse(dev, linkGeneration = 1, opcode = 125, echoedCommandSeq = 11, success = true, nowMs = 1_100L))
        assertFalse(latch.onOffCommandResponse(dev, linkGeneration = 1, opcode = 139, echoedCommandSeq = 12, success = false, nowMs = 1_200L))
        assertEquals(EcgCaptureLifecycleState.STOP_PENDING, latch.evaluateQuietWindow(dev, nowMs = 50_000L))
        assertTrue(latch.mayBeRunning(dev))

        // Disconnect while STOP_PENDING preserves persisted STOP_PENDING for reconnect!
        assertEquals(EcgCaptureLifecycleState.STOP_PENDING, latch.onDisconnected(dev))
        val reconnectedLatch = EcgCaptureStopLatch(backing, quietWindowMs = 10_000L)
        assertEquals(EcgCaptureLifecycleState.STOP_PENDING, reconnectedLatch.stateFor(dev))
        assertTrue("STOP_PENDING must survive disconnect/reconnect", reconnectedLatch.mayBeRunning(dev))

        // Reconnect and send stop again -> receive all 3 OFF ACKs with SUCCESS at t=100_000..100_200.
        val attempt2 = reconnectedLatch.onStopRequested(dev, linkGeneration = 2)
        assertTrue(reconnectedLatch.onOffCommandDispatched(dev, linkGeneration = 2, stopAttemptId = attempt2, opcode = 124, commandSeq = 20))
        assertTrue(reconnectedLatch.onOffCommandDispatched(dev, linkGeneration = 2, stopAttemptId = attempt2, opcode = 125, commandSeq = 21))
        assertTrue(reconnectedLatch.onOffCommandDispatched(dev, linkGeneration = 2, stopAttemptId = attempt2, opcode = 139, commandSeq = 22))
        assertFalse(reconnectedLatch.onOffCommandResponse(dev, linkGeneration = 2, opcode = 124, echoedCommandSeq = 20, success = true, nowMs = 100_000L))
        assertFalse(reconnectedLatch.onOffCommandResponse(dev, linkGeneration = 2, opcode = 125, echoedCommandSeq = 21, success = true, nowMs = 100_100L))
        assertTrue(reconnectedLatch.onOffCommandResponse(dev, linkGeneration = 2, opcode = 139, echoedCommandSeq = 22, success = true, nowMs = 100_200L))

        // Before quiet window elapses -> still STOP_PENDING.
        assertEquals(EcgCaptureLifecycleState.STOP_PENDING, reconnectedLatch.evaluateQuietWindow(dev, nowMs = 109_000L))

        // Incoming R17 frame at t=108_000 extends quiet window anchor to 108_000 + 10_000 = 118_000!
        reconnectedLatch.onR17FrameReceived(dev, nowMs = 108_000L)
        assertEquals(EcgCaptureLifecycleState.STOP_PENDING, reconnectedLatch.evaluateQuietWindow(dev, nowMs = 115_000L))
        assertTrue("Must remain STOP_PENDING while R17 quiet window has not elapsed", reconnectedLatch.mayBeRunning(dev))

        // Once 10_000 ms passes after last R17 with all 3 OFF ACKs -> verified cessation -> IDLE!
        assertEquals(EcgCaptureLifecycleState.IDLE, reconnectedLatch.evaluateQuietWindow(dev, nowMs = 118_000L))
        assertFalse(reconnectedLatch.mayBeRunning(dev))

        // Exercise the GATT notification path with an R17 frame and three sequence-matched OFF ACKs.
        val (client, gatt) = newConnectedMgClient(mutableListOf(), deviceId = "whoop-default", linkGen = 3)
        client.assembly.probes.ecgCaptureStopLatch = EcgCaptureStopLatch(EcgCaptureStopLatch.InMemoryBacking(), quietWindowMs = 200L)
        var fakeElapsed = 1_000L
        client.assembly.diagnostics.diagnosticElapsedClock = { fakeElapsed }
        val attemptClient = client.assembly.probes.ecgCaptureStopLatch.onStopRequested("whoop-default", linkGeneration = 3)
        client.assembly.probes.ecgCaptureStopLatch.onOffCommandDispatched("whoop-default", 3, attemptClient, 124, 31)
        client.assembly.probes.ecgCaptureStopLatch.onOffCommandDispatched("whoop-default", 3, attemptClient, 125, 32)
        client.assembly.probes.ecgCaptureStopLatch.onOffCommandDispatched("whoop-default", 3, attemptClient, 139, 33)
        assertTrue(client.ecgMayBeRunning)

        val cb = field(client, "gattCallback") as android.bluetooth.BluetoothGattCallback
        val dataChar = BluetoothGattCharacteristic(SyntheticStrap.WHOOP5_DATA_CHAR, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)
        cb.onCharacteristicChanged(gatt, dataChar, buildWhoop5R17Frame(seq = 1L))
        for ((op, seqNum) in listOf(124 to 31, 125 to 32, 139 to 33)) {
            fakeElapsed += 10L
            val resp = buildWhoop5CommandResponse(op, status = 1, echoedSeq = seqNum)
            deliverWhoop5Response(client, gatt, resp)
        }
        assertTrue("Still STOP_PENDING immediately after 3rd ACK", client.ecgMayBeRunning)
        fakeElapsed += 250L
        ShadowLooper.idleMainLooper(300, TimeUnit.MILLISECONDS)
        assertFalse("Clears to IDLE after quiet window with zero R17", client.ecgMayBeRunning)
        assertEquals(EcgCaptureLifecycleState.IDLE, client.ecgCaptureLifecycleState.value)
    }

    // -------------------------------------------------------------------------
    // MG-F03: Opcode-120 (SET_CONFIG) error/rejected or non-R22 ACK NEVER ticks r22FlagsAccepted
    // -------------------------------------------------------------------------

    @Test
    fun mgF03_opcode120RejectedOrNonR22ResponseNeverIncrementsR22FlagsAccepted() {
        val okResp = buildWhoop5CommandResponse(CommandNumber.SET_CONFIG.rawValue, status = 0x01)
        val failResp = buildWhoop5CommandResponse(CommandNumber.SET_CONFIG.rawValue, status = 0x00)
        val pendingResp = buildWhoop5CommandResponse(CommandNumber.SET_CONFIG.rawValue, status = 0x02)
        val unsupResp = buildWhoop5CommandResponse(CommandNumber.SET_CONFIG.rawValue, status = 0x03)
        val badCrc = okResp.copyOf().apply { this[lastIndex] = (this[lastIndex].toInt() xor 0xFF).toByte() }
        val otherCmd = buildWhoop5CommandResponse(CommandNumber.SET_DEVICE_CONFIG.rawValue, status = 0x01)

        // Pure predicate checks.
        assertTrue(isAcceptedR22EnableResponse(okResp, enableInFlight = true, disableActive = false))
        assertFalse("Not in flight -> must NOT count", isAcceptedR22EnableResponse(okResp, enableInFlight = false, disableActive = false))
        assertFalse("Disable active -> must NOT count", isAcceptedR22EnableResponse(okResp, enableInFlight = true, disableActive = true))
        assertFalse("FAILURE status -> must NOT count", isAcceptedR22EnableResponse(failResp, enableInFlight = true, disableActive = false))
        assertFalse("PENDING status -> must NOT count", isAcceptedR22EnableResponse(pendingResp, enableInFlight = true, disableActive = false))
        assertFalse("UNSUPPORTED status -> must NOT count", isAcceptedR22EnableResponse(unsupResp, enableInFlight = true, disableActive = false))
        assertFalse("Bad CRC -> must NOT count", isAcceptedR22EnableResponse(badCrc, enableInFlight = true, disableActive = false))
        assertFalse("Other opcode (119) -> must NOT count", isAcceptedR22EnableResponse(otherCmd, enableInFlight = true, disableActive = false))

        // Live noteWhoop5R22Telemetry wiring checks via real enableWhoop5DeepData() dispatch.
        val ctx = RuntimeEnvironment.getApplication()
        NoopPrefs.of(ctx).edit().clear().commit()
        NoopPrefs.setStrapSettingWritesEnabled(ctx, true)
        PuffinExperiment.from(ctx).isDeepDataEnabled = true
        val writes = mutableListOf<ByteArray>()
        val (client, _) = newConnectedMgClient(writes, deviceId = "synthetic-mg-r22-f03")
        // Record read-only baselines for all R22 keys so enableWhoop5DeepData() is admitted.
        client.assembly.commands.mgConfigSnapshotStore.recordBaseline(
            "synthetic-mg-r22-f03",
            Whoop5Config.enableR22Sequence.map {
                MgConfigSnapshotStore.Entry(it.name, sourceOpcode = 128, valueHex = "32")
            },
        )
        val noteR22 = { c: WhoopBleClient, f: ByteArray, r: Boolean -> c.assembly.noteWhoop5R22Telemetry(f, r) }

        // 1. Unrelated SET_CONFIG SUCCESS when no R22 enable is in flight -> 0.
        noteR22(client, okResp, false)
        assertEquals(0, client.state.value.r22FlagsAccepted)

        // 2. Real enableWhoop5DeepData() dispatches all R22 flags; FAILURE + UNSUPPORTED + SUCCESS on exact seqs -> 1!
        client.enableWhoop5DeepData()
        ShadowLooper.idleMainLooper(5, TimeUnit.SECONDS)
        drainWrites(client)
        val dispatchedSeqs = writes.filter { puffinCmdOf(it) == CommandNumber.SET_CONFIG.rawValue }.map { puffinSeqOf(it) }
        assertEquals(Whoop5Config.enableR22Sequence.size, dispatchedSeqs.size)

        noteR22(client, buildWhoop5CommandResponse(CommandNumber.SET_CONFIG.rawValue, status = 0x00, echoedSeq = dispatchedSeqs[0]), false)
        noteR22(client, buildWhoop5CommandResponse(CommandNumber.SET_CONFIG.rawValue, status = 0x03, echoedSeq = dispatchedSeqs[1]), false)
        assertEquals("Rejected responses must NEVER increment r22FlagsAccepted", 0, client.state.value.r22FlagsAccepted)
        noteR22(client, buildWhoop5CommandResponse(CommandNumber.SET_CONFIG.rawValue, status = 0x01, echoedSeq = dispatchedSeqs[2]), false)
        assertEquals("Only explicit SUCCESS on matched seq increments counter", 1, client.state.value.r22FlagsAccepted)

        // 3. Duplicate SUCCESS on already-consumed seq -> stays at 1.
        noteR22(client, buildWhoop5CommandResponse(CommandNumber.SET_CONFIG.rawValue, status = 0x01, echoedSeq = dispatchedSeqs[2]), false)
        assertEquals(1, client.state.value.r22FlagsAccepted)
    }

    // -------------------------------------------------------------------------
    // MG-F05/F06: MgConfigSnapshotStore pre-write guard + exact read-back verification
    // -------------------------------------------------------------------------

    @Test
    fun mgF05F06_configSnapshotStoreRefusesMutationWithoutBaselineAndRequiresExactReadBackRestore() {
        val backing = MgConfigSnapshotStore.InMemoryBacking()
        val store = MgConfigSnapshotStore(backing, clockMs = { 1_760_000_000_000L })
        val dev = "synthetic-mg-cfg"

        // Refuses mutation without prior baseline snapshot.
        assertFalse(store.canMutatePersistentKey(dev, "enable_sig12"))
        assertFalse(store.verifyRestored(dev, mapOf("enable_sig12" to "32")))

        // Record read-only baseline from opcode 128 (GET_FF_VALUE) and 121 (GET_DEVICE_CONFIG_VALUE).
        val snap = store.recordBaseline(
            dev,
            listOf(
                MgConfigSnapshotStore.Entry("enable_sig12", sourceOpcode = 128, valueHex = "32"),
                MgConfigSnapshotStore.Entry(DeviceConfigWriteGate.BROADCAST_HR_KEY, sourceOpcode = 121, valueHex = "30"),
            ),
        )
        assertTrue(snap.verifyIntegrity())
        assertTrue(store.canMutatePersistentKey(dev, "enable_sig12"))
        assertTrue(store.canMutatePersistentKey(dev, DeviceConfigWriteGate.BROADCAST_HR_KEY))
        assertFalse("Unrecorded key must still be refused", store.canMutatePersistentKey(dev, "unrecorded_key"))

        // Recording a post-write mutated value must NOT overwrite the immutable pre-write baseline!
        store.recordBaseline(
            dev,
            listOf(MgConfigSnapshotStore.Entry("enable_sig12", sourceOpcode = 128, valueHex = "31")),
        )
        assertEquals("32", store.loadBaseline(dev)!!.entries["enable_sig12"]!!.valueHex)

        // Blind ACK or mismatched/partial read-back MUST fail verifyRestored.
        val mismatch = store.verifyRestoredDetailed(
            dev,
            mapOf("enable_sig12" to "31", DeviceConfigWriteGate.BROADCAST_HR_KEY to "30"),
        )
        assertFalse(mismatch.restored)
        assertEquals(listOf("enable_sig12"), mismatch.mismatchedKeys)
        assertFalse(store.clearBaselineAfterVerifiedRestore(dev, mapOf("enable_sig12" to "31")))

        val partial = store.verifyRestoredDetailed(dev, mapOf("enable_sig12" to "32"))
        assertFalse(partial.restored)
        assertEquals(listOf(DeviceConfigWriteGate.BROADCAST_HR_KEY), partial.missingKeys)

        // Exact read-back match passes verifyRestored and allows clearing baseline.
        val exactReadBack = mapOf(
            "enable_sig12" to "32",
            DeviceConfigWriteGate.BROADCAST_HR_KEY to "30",
        )
        assertTrue(store.verifyRestored(dev, exactReadBack))
        assertTrue(store.clearBaselineAfterVerifiedRestore(dev, exactReadBack))
        assertNull(store.loadBaseline(dev))
    }

    // -------------------------------------------------------------------------
    // P1 #1: Production WhoopBleClient wiring for MgConfigSnapshotStore
    //        (read-only 121/128 responses -> mutation gate -> read-back restore verification)
    // -------------------------------------------------------------------------

    @Test
    fun p1_1_configSnapshotStoreWiredIntoReadOnlyResponsesMutationGateAndRestoreVerification() {
        val ctx = RuntimeEnvironment.getApplication()
        NoopPrefs.of(ctx).edit().clear().commit()
        NoopPrefs.setStrapSettingWritesEnabled(ctx, true)
        val exp = PuffinExperiment.from(ctx)
        exp.ecgRawData = true
        exp.isDeepDataEnabled = true

        val writes = mutableListOf<ByteArray>()
        val dev = "synthetic-mg-p1-1"
        val (client, gatt) = newConnectedMgClient(writes, deviceId = dev)

        // 1. Empty snapshot store MUST refuse persistent 119 and 120 mutations!
        client.setEcgRawDataGate(true)
        drainWrites(client)
        assertEquals("119 enable must be REFUSED when snapshot store is empty", 0, writes.count { puffinCmdOf(it) == 119 })

        client.enableWhoop5DeepData()
        ShadowLooper.idleMainLooper(5, TimeUnit.SECONDS)
        drainWrites(client)
        assertEquals("120 enable must be REFUSED when snapshot store is empty", 0, writes.count { puffinCmdOf(it) == 120 })

        // 2. Deliver real read-only GET_DEVICE_CONFIG_VALUE(121) response recording baseline '0' (0x30).
        deliverWhoop5Response(
            client,
            gatt,
            buildWhoop5ConfigReadResponse(
                CommandNumber.GET_DEVICE_CONFIG_VALUE.rawValue,
                DeviceConfigWriteGate.ECG_RAW_DATA_KEY,
                DeviceConfigWriteGate.DISABLED_VALUE,
            ),
        )
        assertTrue(client.assembly.commands.mgConfigSnapshotStore.canMutatePersistentKey(dev, DeviceConfigWriteGate.ECG_RAW_DATA_KEY))

        // 3. Now 119 enable SUCCEEDS; post-write read-back '1' must NOT overwrite immutable baseline '30'.
        client.setEcgRawDataGate(true)
        drainWrites(client)
        assertEquals("119 enable admitted once 121 baseline recorded", 1, writes.count { puffinCmdOf(it) == 119 })
        deliverWhoop5Response(
            client,
            gatt,
            buildWhoop5ConfigReadResponse(
                CommandNumber.GET_DEVICE_CONFIG_VALUE.rawValue,
                DeviceConfigWriteGate.ECG_RAW_DATA_KEY,
                DeviceConfigWriteGate.ENABLED_VALUE,
                echoedSeq = verificationGet(client, writes),
            ),
        )
        assertEquals(
            "Immutable pre-write baseline must remain 0x30 after post-write read-back 0x31",
            "30",
            client.assembly.commands.mgConfigSnapshotStore.loadBaseline(dev)!!.entries[DeviceConfigWriteGate.ECG_RAW_DATA_KEY]!!.valueHex,
        )

        // 4. Restore OFF (119='0'): mismatched read-back '1' fails restore verification and keeps baseline!
        client.setEcgRawDataGate(false)
        drainWrites(client)
        deliverWhoop5Response(
            client,
            gatt,
            buildWhoop5ConfigReadResponse(
                CommandNumber.GET_DEVICE_CONFIG_VALUE.rawValue,
                DeviceConfigWriteGate.ECG_RAW_DATA_KEY,
                DeviceConfigWriteGate.ENABLED_VALUE,
                echoedSeq = verificationGet(client, writes),
            ),
        )
        assertNotNull(client.assembly.commands.lastMgRestoreVerification)
        assertFalse("Mismatched read-back must NOT verify restoration", client.assembly.commands.lastMgRestoreVerification!!.restored)
        assertNotNull("Baseline must remain persisted after mismatched read-back", client.assembly.commands.mgConfigSnapshotStore.loadBaseline(dev))

        // 5. Restore OFF again with exact baseline read-back '0' -> verifies and clears baseline!
        client.setEcgRawDataGate(false)
        drainWrites(client)
        deliverWhoop5Response(
            client,
            gatt,
            buildWhoop5ConfigReadResponse(
                CommandNumber.GET_DEVICE_CONFIG_VALUE.rawValue,
                DeviceConfigWriteGate.ECG_RAW_DATA_KEY,
                DeviceConfigWriteGate.DISABLED_VALUE,
                echoedSeq = verificationGet(client, writes),
            ),
        )
        assertTrue("Exact read-back must verify restoration", client.assembly.commands.lastMgRestoreVerification!!.restored)
        assertNull("Baseline cleared only after exact verified read-back", client.assembly.commands.mgConfigSnapshotStore.loadBaseline(dev))

        // 6. Deliver real read-only GET_FF_VALUE(128) responses for R22 keys -> 120 enable is now admitted!
        for (flag in Whoop5Config.enableR22Sequence) {
            deliverWhoop5Response(
                client,
                gatt,
                buildWhoop5ConfigReadResponse(CommandNumber.GET_FF_VALUE.rawValue, flag.name, 0x32),
            )
        }
        client.enableWhoop5DeepData()
        ShadowLooper.idleMainLooper(5, TimeUnit.SECONDS)
        drainWrites(client)
        assertEquals(
            "All R22 120 writes admitted after real 128 baseline responses",
            Whoop5Config.enableR22Sequence.size,
            writes.count { puffinCmdOf(it) == 120 },
        )
    }

    // -------------------------------------------------------------------------
    // P1 #2: SAFE_STOP_OR_RESTORE bypasses legacy blanket opt-out check at :5440
    // -------------------------------------------------------------------------

    @Test
    fun p1_2_safeStopOrRestoreBypassesSettingWritesOptOutWhileEnablingRemainsRefused() {
        val ctx = RuntimeEnvironment.getApplication()
        NoopPrefs.of(ctx).edit().clear().commit()
        NoopPrefs.setStrapSettingWritesEnabled(ctx, true)
        val exp = PuffinExperiment.from(ctx)
        exp.ecgRawData = true
        exp.isDeepDataEnabled = true

        val writes = mutableListOf<ByteArray>()
        val dev = "synthetic-mg-p1-2"
        val (client, gatt) = newConnectedMgClient(writes, deviceId = dev)

        // Seed real baselines via read-only 121/128 responses.
        deliverWhoop5Response(
            client,
            gatt,
            buildWhoop5ConfigReadResponse(
                CommandNumber.GET_DEVICE_CONFIG_VALUE.rawValue,
                DeviceConfigWriteGate.ECG_RAW_DATA_KEY,
                DeviceConfigWriteGate.DISABLED_VALUE,
            ),
        )
        deliverWhoop5Response(
            client,
            gatt,
            buildWhoop5ConfigReadResponse(CommandNumber.GET_FF_VALUE.rawValue, "enable_sig12", 0x32),
        )

        // Flip "Allow writes to strap settings" OFF (and ECG opt-in OFF).
        NoopPrefs.setStrapSettingWritesEnabled(ctx, false)
        exp.ecgRawData = false

        // Enabling / mutating MUST stay REFUSED!
        client.setEcgRawDataGate(true)
        client.enableWhoop5DeepData()
        ShadowLooper.idleMainLooper(5, TimeUnit.SECONDS)
        drainWrites(client)
        assertEquals("Enabling 119 must stay REFUSED with opt-out OFF", 0, writes.count { puffinCmdOf(it) == 119 })
        assertEquals("Enabling 120 must stay REFUSED with opt-out OFF", 0, writes.count { puffinCmdOf(it) == 120 })

        // SAFE_STOP_OR_RESTORE: setEcgRawDataGate(false) MUST be PERMITTED!
        client.setEcgRawDataGate(false)
        drainWrites(client)
        assertEquals("Safe OFF setEcgRawDataGate(false) must bypass opt-out", 1, writes.count { puffinCmdOf(it) == 119 })

        // SAFE_STOP_OR_RESTORE: disableWhoop5DeepData() MUST be PERMITTED!
        client.disableWhoop5DeepData()
        drainWrites(client)
        assertEquals("Safe OFF disableWhoop5DeepData() must bypass opt-out", 1, writes.count { puffinCmdOf(it) == 120 })

        // Verified byte-matched snapshot restore (enable_sig12 -> baseline '2' / 0x32) MUST ALSO be PERMITTED!
        val restorePayload = byteArrayOf(0x01) + Whoop5Config.payloadBody("enable_sig12", 0x32)
        assertTrue("Verified snapshot restore must succeed with opt-out OFF", client.send(CommandNumber.SET_CONFIG, restorePayload, withResponse = true))
        drainWrites(client)
        assertEquals("Verified snapshot restore 120 must reach GATT", 2, writes.count { puffinCmdOf(it) == 120 })

        // Hard safety retained: forbidden opcode (29) and unencrypted bond still refused!
        assertFalse(
            MgCommandGate.evaluateEnqueue(
                MgCommandGate.CommandRequest(29, byteArrayOf(0), MgCommandGate.Intent.SAFE_STOP_OR_RESTORE),
                MgCommandGate.GateContext(dev, DeviceFamily.WHOOP5, isMgAttested = true, encryptedBond = true, consentArmed = true, linkGeneration = 1),
            ).allowed,
        )
        @Suppress("UNCHECKED_CAST")
        val state = field(client, "_state") as MutableStateFlow<LiveState>
        state.value = state.value.copy(encryptedBond = false)
        setField(client, "ecgGateReport", null)
        client.setEcgRawDataGate(false)
        drainWrites(client)
        assertEquals("Safe OFF must still require encryptedBond", 1, writes.count { puffinCmdOf(it) == 119 })
    }

    // -------------------------------------------------------------------------
    // P1 #3: Sequence- & attempt-correlated ECG stop verification (delayed START ACKs)
    // -------------------------------------------------------------------------

    @Test
    fun historyLeaseFencesNativeAndLegacyStartsQueuedGattKickAndRestoresPeriodicSync() {
        val ctx = RuntimeEnvironment.getApplication()
        NoopPrefs.of(ctx).edit().clear().commit()
        PuffinExperiment.from(ctx).ecgEnabled = true
        val writes = mutableListOf<ByteArray>()
        val (client,gatt) = newConnectedMgClient(writes)
        client.assembly.probes.ecgCaptureStopLatch = EcgCaptureStopLatch(EcgCaptureStopLatch.InMemoryBacking(),200)
        client.historyOffloadLedger = InMemoryHistoryOffloadLedger()
        var now = 1000L
        client.assembly.diagnostics.diagnosticElapsedClock = { now }
        setField(client,"connectHandshakeDone",true)
        setField(client,"cccdInFlight",true)
        fun call(name: String) { BleTestAccess.invokeMethod(client, name, emptyArray()) }
        call("beginBackfill")
        assertEquals(true,field(client,"backfilling"))
        client.claspEcg.start()
        assertEquals("History transfer in progress",client.claspEcg.status.value)
        startEcgProbe(client)
        assertFalse(client.ecgMayBeRunning)
        ShadowLooper.idleMainLooper(2100,TimeUnit.MILLISECONDS)
        assertEquals(true,field(client,"historicalKickSent"))
        client.abortBackfill()
        startEcgProbe(client)
        setField(client,"cccdInFlight",false)
        drainWrites(client)
        val history = CommandNumber.SEND_HISTORICAL_DATA.rawValue
        assertFalse(writes.map(::puffinCmdOf).contains(history))
        assertEquals(listOf(139,125,20,124),writes.takeLast(4).map(::puffinCmdOf))
        client.ecgStopCapture()
        drainWrites(client)
        val off = writes.takeLast(3)
        assertEquals(listOf(124,125,139),off.map(::puffinCmdOf))
        setField(client,"lastBackfillAtMs",null)
        call("triggerPeriodicBackfill")
        assertEquals(false,field(client,"backfilling"))
        for (frame in off) deliverWhoop5Response(client,gatt,
            buildWhoop5CommandResponse(puffinCmdOf(frame),status=1,echoedSeq=puffinSeqOf(frame)))
        now += 300
        ShadowLooper.idleMainLooper(300,TimeUnit.MILLISECONDS)
        assertFalse(client.ecgMayBeRunning)
        call("triggerPeriodicBackfill")
        assertEquals(true,field(client,"backfilling"))
        ShadowLooper.idleMainLooper(2100,TimeUnit.MILLISECONDS)
        drainWrites(client)
        assertTrue(writes.map(::puffinCmdOf).contains(history))
    }

    @Test
    fun ignoredAbortAfterDispatchedHistoryBlocksRecordUntilLinkReset() = checkIncompleteHistory(abort = true)

    @Test
    fun timeoutAfterDispatchedHistoryBlocksRecordUntilLinkReset() = checkIncompleteHistory(abort = false)

    @Test
    fun stage4d_cleanAckEnabledHistoryCompleteUnfencesBothEcgStarts() {
        for (nativeStart in listOf(false, true)) {
            checkHistoryComplete(nativeStart, olderKick = false, withChunk = true)
            checkHistoryComplete(nativeStart, olderKick = true, withChunk = true)
        }
    }

    @Test
    fun stage4d_zeroChunkHistoryCompleteUnfencesEcg() {
        for (nativeStart in listOf(false, true)) {
            checkHistoryComplete(nativeStart, olderKick = false, withChunk = false)
        }
    }

    @Test
    fun stage4f_cleanAckDisabledHistoryCompleteUnfencesBothEcgStarts() {
        for (nativeStart in listOf(false, true)) {
            checkHistoryComplete(nativeStart, olderKick = false, withChunk = true, ackEnabled = false)
        }
    }

    private fun drainUntil(client: WhoopBleClient, description: String, done: () -> Boolean) {
        val deadline = System.nanoTime() + hangGuardNs
        while (!done() && System.nanoTime() < deadline) {
            ShadowLooper.runUiThreadTasks()
            drainWrites(client)
            Thread.yield()
        }
        assertTrue(description, done())
    }

    private val ecgStartupOpcodes = listOf(139, 125, 20, 124)

    private fun assertHistoryFencesBothEcgStarts(client: WhoopBleClient, writes: List<ByteArray>) {
        val reason = "Reconnect strap to clear interrupted history sync before starting ECG"
        val toastsBefore = ShadowToast.shownToastCount()
        startEcgProbe(client)
        drainWrites(client)
        assertTrue("Test Centre emitted ECG startup with history outstanding", writes.none { puffinCmdOf(it) in ecgStartupOpcodes })
        assertFalse(client.ecgMayBeRunning)
        assertEquals(toastsBefore + 1, ShadowToast.shownToastCount())
        assertEquals(reason, ShadowToast.getTextOfLatestToast())
        client.claspEcg.start()
        assertEquals(CapturePhase.Idle, client.claspEcg.state.value.phase)
        drainWrites(client)
        assertTrue("Native ECG emitted startup with history outstanding", writes.none { puffinCmdOf(it) in ecgStartupOpcodes })
        assertEquals(toastsBefore + 2, ShadowToast.shownToastCount())
        assertEquals(reason, ShadowToast.getTextOfLatestToast())
        PuffinExperiment.from(RuntimeEnvironment.getApplication()).imuEnabled = true
        client.imuSession.start(30)
        drainWrites(client)
        assertFalse(client.imuSession.blocks)
        assertTrue(writes.none { puffinCmdOf(it) == 81 || puffinCmdOf(it) == 106 })
    }

    private fun reconnectMg(client: WhoopBleClient, gatt: BluetoothGatt, writes: MutableList<ByteArray>) {
        val callback = field(client, "gattCallback") as android.bluetooth.BluetoothGattCallback
        val device = gatt.device
        callback.onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_DISCONNECTED)
        assertFalse(client.state.value.connected)
        val successor = Shadow.newInstanceOf(BluetoothGatt::class.java)
        BluetoothGatt::class.java.getDeclaredField("mDevice").apply { isAccessible = true }.set(successor, device)
        setField(client, "gatt", successor)
        setField(client, "gattOps", CapturingGattOps(writes))
        client.assembly.linkEvent(LinkInput.DirectConnect(false))
        callback.onConnectionStateChange(successor, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        finishReplacementDiscovery(client, successor, callback)
        assertTrue(client.state.value.connected)
        setField(client, "connectedFamily", DeviceFamily.WHOOP5)
        setField(client, "cmdCharacteristic", BluetoothGattCharacteristic(SyntheticStrap.WHOOP5_CMD_CHAR, 0, 0))
        setField(client, "disModelNumber", "MG")
        setField(client, "disSerial", "5AM000123")
        @Suppress("UNCHECKED_CAST")
        val state = field(client, "_state") as MutableStateFlow<LiveState>
        state.value = state.value.copy(bonded = true, encryptedBond = true)
    }

    private fun assertEcgStarts(client: WhoopBleClient, writes: List<ByteArray>, nativeStart: Boolean) {
        if (nativeStart) {
            val ctx = RuntimeEnvironment.getApplication()
            // Use the on-disk journal with a host-side Core opener for native capture.
            setField(client.claspEcg, "archive", com.noop.data.mg.ClaspEcgArchive(ctx, client.claspEcg.index, openCore = {}))
            client.claspEcg.start()
        } else startEcgProbe(client)
        drainUntil(client, "ECG startup reached GATT") { writes.map(::puffinCmdOf).takeLast(4) == ecgStartupOpcodes }
        assertTrue(client.ecgMayBeRunning)
    }

    private fun checkHistoryComplete(nativeStart: Boolean, olderKick: Boolean, withChunk: Boolean, ackEnabled: Boolean = true) {
        val ctx = RuntimeEnvironment.getApplication()
        NoopPrefs.of(ctx).edit().clear().commit()
        NoopPrefs.setHistoryAckEnabled(ctx, ackEnabled)
        PuffinExperiment.from(ctx).ecgEnabled = true
        val writes = mutableListOf<ByteArray>()
        val (client, gatt) = newConnectedMgClient(writes)
        try {
            client.assembly.probes.ecgCaptureStopLatch = EcgCaptureStopLatch(EcgCaptureStopLatch.InMemoryBacking())
            client.historyOffloadLedger = InMemoryHistoryOffloadLedger()
            setField(client, "connectHandshakeDone", true)
            fun frame(type: MetadataType, seq: Int) = SyntheticStrapHistory.buildMetadataFrame(
                type, seq, 1_760_000_020L, byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8))
            val kick = CommandNumber.SEND_HISTORICAL_DATA.rawValue
            BleTestAccess.invokeMethod(client, "beginBackfill", emptyArray())
            ShadowLooper.idleMainLooper(2100, TimeUnit.MILLISECONDS)
            drainWrites(client)
            assertEquals(1, writes.count { puffinCmdOf(it) == kick })
            if (olderKick) {
                BleTestAccess.invokeMethod(client, "onBackfillTimeout", emptyArray())
                ShadowLooper.idleMainLooper(3000, TimeUnit.MILLISECONDS)
                drainWrites(client)
                assertEquals("Unresolved A excludes another accepted opcode 22", 1, writes.count { puffinCmdOf(it) == kick })
            }
            if (withChunk && !olderKick) {
                deliverWhoop5Response(client, gatt, frame(MetadataType.HISTORY_END, 1))
                if (ackEnabled) {
                    drainUntil(client, "accepted positive ACK 23") { writes.any { puffinCmdOf(it) == 23 && it[11] == 1.toByte() } }
                } else {
                    val drain = field(client, "lastBackfillDrainJob") as kotlinx.coroutines.Job
                    drainUntil(client, "ACK-disabled END processed") { drain.isCompleted }
                    assertTrue(writes.none { puffinCmdOf(it) == 23 })
                }
                assertTrue(client.state.value.backfilling)
            }
            deliverWhoop5Response(client, gatt, frame(MetadataType.HISTORY_COMPLETE, 2))
            drainUntil(client, "history completed") { !client.state.value.backfilling }
            writes.clear()
            if (olderKick) {
                assertHistoryFencesBothEcgStarts(client, writes)
                deliverWhoop5Response(client, gatt, buildWhoop5HistoryEnd(17, 1_760_000_030L, 53_884))
                assertHistoryFencesBothEcgStarts(client, writes)
                deliverWhoop5Response(client, gatt, buildWhoop5HistoryEnd(17, 1_760_000_040L, 53_984))
                deliverWhoop5Response(client, gatt, frame(MetadataType.HISTORY_COMPLETE, 2))
                assertHistoryFencesBothEcgStarts(client, writes)
                reconnectMg(client, gatt, writes)
            }
            assertEcgStarts(client, writes, nativeStart)
        } finally {
            retireTestClient(client)
        }
    }

    @Test
    fun stage4e_lateEndAndCompleteFromTimedOutKickADoesNotUnfenceKickB() =
        checkLateCompleteDuringKickB(abortAfterEnd = false)

    @Test
    fun stage4e_lateCompleteAfterEndAndAbortOfKickADoesNotUnfenceKickB() =
        checkLateCompleteDuringKickB(abortAfterEnd = true)

    @Test
    fun stage4f_repeatedEndFromAbortedKickADoesNotUnfenceKickB() {
        for (nativeStart in listOf(false, true)) {
            checkLateCompleteDuringKickB(abortAfterEnd = true, replayEndA = true, nativeStart = nativeStart)
        }
    }

    private fun checkLateCompleteDuringKickB(abortAfterEnd: Boolean, replayEndA: Boolean = false, nativeStart: Boolean = false) {
        val ctx = RuntimeEnvironment.getApplication()
        NoopPrefs.of(ctx).edit().clear().commit()
        NoopPrefs.setHistoryAckEnabled(ctx, false)
        PuffinExperiment.from(ctx).ecgEnabled = true
        val writes = mutableListOf<ByteArray>()
        val (client, gatt) = newConnectedMgClient(writes)
        try {
            client.assembly.probes.ecgCaptureStopLatch = EcgCaptureStopLatch(EcgCaptureStopLatch.InMemoryBacking())
            client.historyOffloadLedger = InMemoryHistoryOffloadLedger()
            setField(client, "connectHandshakeDone", true)
            val kick = CommandNumber.SEND_HISTORICAL_DATA.rawValue
            client.syncNow()
            ShadowLooper.idleMainLooper(2100, TimeUnit.MILLISECONDS)
            drainWrites(client)
            assertEquals(1, writes.count { puffinCmdOf(it) == kick })

            val endA = buildWhoop5HistoryEnd(17, 1_760_000_020L, 53_784)
            if (abortAfterEnd) {
                deliverWhoop5Response(client, gatt, endA)
                val drain = field(client, "lastBackfillDrainJob") as kotlinx.coroutines.Job
                drainUntil(client, "ACK-disabled END processed") { drain.isCompleted }
                assertTrue(client.state.value.backfilling)
                client.abortBackfill()
                assertFalse(client.state.value.backfilling)
                client.syncNow()
            } else {
                BleTestAccess.invokeMethod(client, "onBackfillTimeout", emptyArray())
            }
            ShadowLooper.idleMainLooper(3000, TimeUnit.MILLISECONDS)
            drainWrites(client)
            assertEquals("Unresolved A excludes another accepted opcode 22", 1, writes.count { puffinCmdOf(it) == kick })
            if (!abortAfterEnd) deliverWhoop5Response(client, gatt, endA)
            assertFalse(client.state.value.backfilling)
            val completeA = SyntheticStrapHistory.buildMetadataFrame(MetadataType.HISTORY_COMPLETE, 2, 1_760_000_020L, ByteArray(8))
            deliverWhoop5Response(client, gatt, completeA)
            assertFalse("Late COMPLETE cannot open a competing attempt", client.state.value.backfilling)
            writes.clear()
            assertHistoryFencesBothEcgStarts(client, writes)

            val end = if (replayEndA) endA else buildWhoop5HistoryEnd(17, 1_760_000_030L, 53_884)
            repeat(3) {
                deliverWhoop5Response(client, gatt, end)
                assertHistoryFencesBothEcgStarts(client, writes)
            }
            deliverWhoop5Response(client, gatt, completeA)
            assertHistoryFencesBothEcgStarts(client, writes)
            if (abortAfterEnd) {
                val fresh = mutableListOf<ByteArray>()
                val successor = verifyPendingManualReplacement(client, gatt, fresh)
                ShadowLooper.idleMainLooper(2100, TimeUnit.MILLISECONDS)
                drainWrites(client)
                assertEquals(1, fresh.count { puffinCmdOf(it) == kick })
                deliverWhoop5Response(client, gatt, completeA)
                ShadowLooper.runUiThreadTasks()
                assertTrue("Old GATT COMPLETE must leave the replacement attempt running", client.state.value.backfilling)
                assertFalse(client.claspEcg.tryAcquireRecordLease())
                deliverWhoop5Response(client, successor, completeA)
                drainUntil(client, "replacement history completed") { !client.state.value.backfilling }
                assertEcgStarts(client, fresh, nativeStart)
            } else {
                reconnectMg(client, gatt, writes)
                assertEcgStarts(client, writes, nativeStart)
            }
        } finally {
            retireTestClient(client)
        }
    }

    @Test
    fun stage4c_lateEndFromKickADoesNotUnfenceIncompleteKickB() {
        val ctx = RuntimeEnvironment.getApplication()
        NoopPrefs.of(ctx).edit().clear().commit()
        PuffinExperiment.from(ctx).ecgEnabled = true
        val writes = mutableListOf<ByteArray>()
        val (client, gatt) = newConnectedMgClient(writes)
        client.assembly.probes.ecgCaptureStopLatch = EcgCaptureStopLatch(EcgCaptureStopLatch.InMemoryBacking())
        client.historyOffloadLedger = InMemoryHistoryOffloadLedger()
        val kick = CommandNumber.SEND_HISTORICAL_DATA.rawValue
        setField(client, "connectHandshakeDone", true)
        BleTestAccess.invokeMethod(client, "beginBackfill", emptyArray())
        ShadowLooper.idleMainLooper(2100, TimeUnit.MILLISECONDS)
        drainWrites(client)
        assertEquals(1, writes.count { puffinCmdOf(it) == kick })

        BleTestAccess.invokeMethod(client, "onBackfillTimeout", emptyArray())
        ShadowLooper.idleMainLooper(3000, TimeUnit.MILLISECONDS)
        drainWrites(client)
        assertEquals("Unresolved A excludes another accepted opcode 22", 1, writes.count { puffinCmdOf(it) == kick })
        deliverWhoop5Response(client, gatt, buildWhoop5HistoryEnd(17, 1_760_000_020L, 53_784))
        client.abortBackfill()
        drainWrites(client)
        assertEquals(false, field(client, "backfilling"))
        writes.clear()

        assertHistoryFencesBothEcgStarts(client, writes)
        repeat(2) { deliverWhoop5Response(client, gatt, buildWhoop5HistoryEnd(17, 1_760_000_030L, 53_884)) }
        deliverWhoop5Response(client, gatt, SyntheticStrapHistory.buildMetadataFrame(
            MetadataType.HISTORY_COMPLETE, 2, 1_760_000_030L, ByteArray(8)))
        assertHistoryFencesBothEcgStarts(client, writes)
        reconnectMg(client, gatt, writes)
        assertEcgStarts(client, writes, nativeStart = false)
    }

    @Test fun imuStopsAfterOptOutOnlyWithMatchedOffRepliesAndQuietLink() {
        val ctx = RuntimeEnvironment.getApplication()
        val prefs = PuffinExperiment.from(ctx)
        prefs.imuEnabled = true
        prefs.ecgEnabled = true
        val manager = ctx.getSystemService(android.os.BatteryManager::class.java)
        org.robolectric.Shadows.shadowOf(manager).setIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY,80)
        val writes = mutableListOf<ByteArray>()
        val (client,gatt) = newConnectedMgClient(writes)
        client.imuSession.start(30)
        drainUntil(client,"IMU arm reached GATT") { writes.map(::puffinCmdOf).containsAll(listOf(81,106)) }
        val on = imuWrites(writes)
        assertEquals(listOf(81,106),on.map(::puffinCmdOf))
        prefs.imuEnabled = false
        writes.clear()
        client.imuSession.stop()
        drainWrites(client)
        val off = writes.filter { puffinCmdOf(it) in imuOpcodes }
        assertEquals(listOf(82, 106),off.map(::puffinCmdOf))
        assertEquals(1,off.first()[11].toInt())
        assertEquals(0,off.last()[12].toInt())
        fun reply(f: ByteArray) = deliverWhoop5Response(client,gatt,buildWhoop5CommandResponse(
            puffinCmdOf(f),status=1,echoedSeq=puffinSeqOf(f)))
        on.forEach(::reply)
        ShadowLooper.idleMainLooper(2500,TimeUnit.MILLISECONDS)
        assertTrue(client.imuSession.state.value.pending)
        startEcgProbe(client)
        assertFalse(client.ecgMayBeRunning)
        setField(client,"connectHandshakeDone",true)
        BleTestAccess.invokeMethod(client, "beginBackfill", emptyArray())
        assertEquals(false,field(client,"backfilling"))
        off.forEach(::reply)
        ShadowLooper.idleMainLooper(1000,TimeUnit.MILLISECONDS)
        assertTrue(client.imuSession.state.value.pending)
        ShadowLooper.idleMainLooper(1500,TimeUnit.MILLISECONDS)
        drainUntil(client,"IMU stop receipt persisted") { !client.imuSession.blocks }
        awaitOwnerClear(client)
        assertNull(prefs.imuStopOwner)
    }

    // -------------------------------------------------------------------------
    // MG Wave 3 Stage 4 closure: one IMU owner, verified cessation, bounded stop
    // -------------------------------------------------------------------------

    private val imuOpcodes = listOf(81, 82, 106)
    private fun imuWrites(writes: List<ByteArray>) = writes.filter { puffinCmdOf(it) in imuOpcodes }
    private fun lease(client: WhoopBleClient) = field(client, "transferLease") as CaptureTransferLease
    private fun call(client: WhoopBleClient, name: String) {
        BleTestAccess.invokeMethod(client, name, emptyArray())
    }
    private fun ack(client: WhoopBleClient, gatt: BluetoothGatt, write: ByteArray) = deliverWhoop5Response(client, gatt,
        buildWhoop5CommandResponse(puffinCmdOf(write), status = 1, echoedSeq = puffinSeqOf(write)))

    private fun imuClient(writes: MutableList<ByteArray>): Pair<WhoopBleClient, BluetoothGatt> {
        val ctx = RuntimeEnvironment.getApplication()
        NoopPrefs.of(ctx).edit().clear().commit()
        // Each scenario starts as a process with no interrupted stop behind it.
        PuffinExperiment.from(ctx).apply { imuEnabled = true; ecgEnabled = true; persistImuOwner(null) }
        org.robolectric.Shadows.shadowOf(ctx.getSystemService(android.os.BatteryManager::class.java))
            .setIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY, 80)
        return newConnectedMgClient(writes).also { (client, _) ->
            client.assembly.probes.ecgCaptureStopLatch = EcgCaptureStopLatch(EcgCaptureStopLatch.InMemoryBacking())
            client.historyOffloadLedger = InMemoryHistoryOffloadLedger()
            setField(client, "connectHandshakeDone", true)
        }
    }

    /** A live 100 Hz IMU buffer for strap second [second]. */
    private fun imuPacket(second: Long, type: Int = 51): ByteArray = sealWhoop5Frame(ByteArray(1232).also {
        it[0] = type.toByte()
        putU32Le(it, 7, second)
        it[16] = 100; it[622] = 100
    })

    /** Native capture armed on the wire, then stopped. Returns the ON pair and the OFF pair. */
    private fun nativeStartThenStop(client: WhoopBleClient, writes: MutableList<ByteArray>): Pair<List<ByteArray>, List<ByteArray>> {
        // Start is refused while the previous recording still seals on IO, even after its stop is confirmed.
        drainUntil(client, "previous IMU recording sealed") {
            (field(client.imuSession, "writer") as kotlinx.coroutines.Job?)?.isCompleted != false
        }
        writes.clear()
        client.imuSession.start(30)
        drainUntil(client, "IMU arm reached GATT") { imuWrites(writes).size == 2 }
        val on = imuWrites(writes)
        writes.clear()
        client.imuSession.stop()
        drainWrites(client)
        val off = imuWrites(writes)
        assertEquals(listOf(82, 106), off.map(::puffinCmdOf))
        fun assertWire(frame: ByteArray, opcode: Int, vararg payload: Byte) {
            assertArrayEquals(Framing.puffinCommandFrame(opcode, puffinSeqOf(frame), payload), frame)
        }
        assertWire(on[0], 81, 1)
        assertWire(on[1], 106, 1, 1)
        assertWire(off[0], 82, 1)
        assertWire(off[1], 106, 1, 0)
        return on to off
    }

    @Test fun legacyImuStartFromAWorkerThreadCannotRacePastHistoryOrEcgLease() {
        for (rival in CaptureTransferLease.Owner.entries - CaptureTransferLease.Owner.IMU_SESSION) {
            val writes = mutableListOf<ByteArray>()
            val (client, _) = imuClient(writes)
            val admitted = java.util.concurrent.atomic.AtomicReference<Boolean?>()
            // The workout timer calls from Dispatchers.Default. Its request can only be decided on the BLE looper.
            val worker = thread { admitted.set(client.startGroundTruthImuCapture("workout")) }
            worker.join(300)
            assertTrue("legacy start decided off the BLE looper", worker.isAlive)
            assertNull(lease(client).owner)
            // The rival transfer acquires while the legacy request is still outstanding.
            if (rival == CaptureTransferLease.Owner.HISTORY) call(client, "beginBackfill") else startEcgProbe(client)
            assertEquals(rival, lease(client).owner)
            val deadline = System.nanoTime() + hangGuardNs
            while (worker.isAlive && System.nanoTime() < deadline) { ShadowLooper.runUiThreadTasks(); worker.join(20) }
            assertEquals(false, admitted.get())
            ShadowLooper.idleMainLooper(2100, TimeUnit.MILLISECONDS)
            drainWrites(client)
            assertTrue("legacy IMU reached the wire under $rival", imuWrites(writes).isEmpty())
            assertEquals(rival, lease(client).owner)
            assertFalse(client.imuSession.blocks)
            val rivalOpcode = if (rival == CaptureTransferLease.Owner.HISTORY) CommandNumber.SEND_HISTORICAL_DATA.rawValue else 124
            assertTrue(writes.map(::puffinCmdOf).contains(rivalOpcode))
        }
    }

    @Test fun queuedLegacyImuOnFromAReleasedOwnerIsCancelledAtQueueDrain() {
        for (successor in listOf("ecg", "legacy")) {
            val writes = mutableListOf<ByteArray>()
            val (client, _) = imuClient(writes)
            @Suppress("UNCHECKED_CAST")
            val state = field(client, "_state") as MutableStateFlow<LiveState>
            setField(client, "cccdInFlight", true)
            assertTrue(client.startGroundTruthImuCapture("first"))
            assertEquals(2, (field(client, "writeQueue") as java.util.Queue<*>).size)
            // The encrypted link is lost with the ON pair still queued, so the first owner leaves without a wire stop.
            state.value = state.value.copy(encryptedBond = false)
            client.stopGroundTruthImuCapture("first")
            assertNull(lease(client).owner)
            state.value = state.value.copy(encryptedBond = true)
            if (successor == "ecg") startEcgProbe(client) else assertTrue(client.startGroundTruthImuCapture("second"))
            setField(client, "cccdInFlight", false)
            drainWrites(client)
            val imu = imuWrites(writes).map(::puffinCmdOf)
            if (successor == "ecg") {
                assertTrue("a released owner's ON crossed an ECG capture", imu.isEmpty())
                assertEquals(ecgStartupOpcodes, writes.map(::puffinCmdOf).filter { it in ecgStartupOpcodes })
            } else {
                assertEquals("only the live owner's ON pair may leave the queue", listOf(81, 106), imu)
            }
        }
    }

    @Test fun legacyStopAfterRefusedStartWritesNothingAndLeavesEcgHistoryAndNativeImuUndisturbed() {
        // ECG owns the link.
        var writes = mutableListOf<ByteArray>()
        var client = imuClient(writes).first
        startEcgProbe(client)
        drainWrites(client)
        assertTrue(client.ecgMayBeRunning)
        assertFalse(client.startGroundTruthImuCapture("refused"))
        writes.clear()
        client.stopGroundTruthImuCapture("refused")
        client.finishGroundTruthImuCapture("refused")
        ShadowLooper.idleMainLooper(3000, TimeUnit.MILLISECONDS)
        drainWrites(client)
        assertTrue("stop for a refused start wrote ${writes.map(::puffinCmdOf)}", writes.isEmpty())
        assertTrue(client.ecgMayBeRunning)
        assertEquals(CaptureTransferLease.Owner.ECG, lease(client).owner)

        // History owns the link, its kick still queued.
        writes = mutableListOf()
        client = imuClient(writes).first
        setField(client, "cccdInFlight", true)
        call(client, "beginBackfill")
        assertFalse(client.startGroundTruthImuCapture("refused"))
        client.stopGroundTruthImuCapture("refused")
        assertEquals(true, field(client, "backfilling"))
        assertEquals(CaptureTransferLease.Owner.HISTORY, lease(client).owner)
        setField(client, "cccdInFlight", false)
        ShadowLooper.idleMainLooper(2100, TimeUnit.MILLISECONDS)
        drainWrites(client)
        assertTrue(imuWrites(writes).isEmpty())
        assertTrue(writes.map(::puffinCmdOf).contains(CommandNumber.SEND_HISTORICAL_DATA.rawValue))

        // A native IMU session owns the link.
        writes = mutableListOf()
        client = imuClient(writes).first
        client.imuSession.start(30)
        drainUntil(client, "IMU arm reached GATT") { imuWrites(writes).size == 2 }
        assertFalse(client.startGroundTruthImuCapture("refused"))
        writes.clear()
        client.stopGroundTruthImuCapture("refused")
        drainWrites(client)
        assertTrue(imuWrites(writes).isEmpty())
        assertTrue(client.imuSession.state.value.active)
    }

    @Test fun rejectedLegacyStopLeavesSyntheticRawStreamRunning() {
        val strap = SyntheticStrap(simulateStreams = true)
        strap.enableHeartRate()
        var seq = 0
        fun send(op: Int, vararg body: Byte): Int {
            val frame = Framing.puffinCommandFrame(cmd = op, seq = ++seq, payload = body)
            val reply = strap.onWrite(SyntheticStrap.WHOOP5_CMD_CHAR, frame)
                .filterIsInstance<SyntheticStrap.StrapEvent.Notification>().single().value
            assertEquals(op, puffinCmdOf(reply))
            assertEquals(seq, reply[11].toInt())
            return reply[12].toInt()
        }
        fun ticking() = strap.advance(2000).filterIsInstance<SyntheticStrap.StrapEvent.Notification>()
            .any { it.charUuid == SyntheticStrap.WHOOP5_DATA_CHAR && it.value[8].toInt() == 51 }
        assertEquals(1, send(81, 1))
        assertEquals(1, send(106, 1, 1))
        assertTrue(ticking())
        assertEquals(0, send(81, 0))
        assertTrue(ticking())
        assertEquals(1, send(82, 1))
        assertFalse(ticking())
    }

    private fun assertUnaskedStop(client: WhoopBleClient, writes: List<ByteArray>): List<ByteArray> {
        val off = imuWrites(writes)
        assertEquals(listOf(82, 106), off.map(::puffinCmdOf))
        assertArrayEquals(Framing.puffinCommandFrame(82, puffinSeqOf(off[0]), byteArrayOf(1)), off[0])
        assertArrayEquals(Framing.puffinCommandFrame(106, puffinSeqOf(off[1]), byteArrayOf(1, 0)), off[1])
        assertTrue(client.imuSession.unasked.goesOn.value)
        assertEquals(ImuPhase.IDLE, client.imuSession.latch.phase)
        assertNull(lease(client).owner)
        return off
    }

    @Test fun ownerlessStopReplyCannotCertifyAnOwnedStopAfterWrap() {
        val writes = mutableListOf<ByteArray>()
        val (client, gatt) = imuClient(writes)
        deliverWhoop5Response(client, gatt, imuPacket(1_800_000_051L))
        drainWrites(client)
        val retired = assertUnaskedStop(client, writes).first()
        val prefs = PuffinExperiment.from(RuntimeEnvironment.getApplication())
        assertNull(prefs.imuStopOwner)
        writes.clear()
        client.imuSession.start(30)
        drainUntil(client, "armed") { imuWrites(writes).size == 2 }
        // The allocator increments before taking the low byte. Make its first candidate the old OFF.
        client.assembly.link.seq.set(puffinSeqOf(retired) + 255)
        writes.clear()
        client.imuSession.stop()
        drainWrites(client)
        val off = imuWrites(writes)
        assertEquals(listOf(82, 106), off.map(::puffinCmdOf))
        assertNotEquals(puffinSeqOf(retired), puffinSeqOf(off[0]))
        ack(client, gatt, off[1])
        ack(client, gatt, retired)
        // Give the stale reply a full quiet window before a negative reply can mask a false acceptance.
        ShadowLooper.idleMainLooper(2500, TimeUnit.MILLISECONDS)
        assertEquals(ImuPhase.STOP_PENDING, client.imuSession.latch.phase)
        assertEquals(CaptureTransferLease.Owner.IMU_SESSION, lease(client).owner)
        assertEquals(imuStrap, recordedStrap(prefs))
        deliverWhoop5Response(client, gatt, buildWhoop5CommandResponse(81, 1, echoedSeq = puffinSeqOf(off[0])))
        deliverWhoop5Response(client, gatt, buildWhoop5CommandResponse(82, 0, echoedSeq = puffinSeqOf(off[0])))
        ShadowLooper.idleMainLooper(2500, TimeUnit.MILLISECONDS)
        assertEquals(CaptureTransferLease.Owner.IMU_SESSION, lease(client).owner)
        assertEquals(imuStrap, recordedStrap(PuffinExperiment.from(RuntimeEnvironment.getApplication())))
        ack(client, gatt, off[0])
        ShadowLooper.idleMainLooper(2500, TimeUnit.MILLISECONDS)
        drainUntil(client, "verified current stop") { !client.imuSession.blocks }
        awaitOwnerClear(client)
        assertNull(prefs.imuStopOwner)
        assertNull(lease(client).owner)
    }

    @Test fun pendingNativeSelectionOrdersFrameAttributionAfterCommit() {
        val (client, _) = newConnectedMgClient(mutableListOf(), deviceId = "a")
        val bf = field(client, "sync") as HistorySync
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val observed = CompletableDeferred<List<Any?>>()
        val offered = CompletableDeferred<List<Any?>>()
        val receipt = CompletableDeferred<StrapLiveFrameOwner>()
        val ready = CountDownLatch(2)
        val handoff = CountDownLatch(1)
        fun owners() = listOf(CoreRuntime.readerScope.activeDeviceId, field(client, "deviceId"), bf.deviceId)
        CoreRuntime.resetScopeForTest(started = true, activeId = "a", invoker = {
            if (JSONObject(it).getString("active") == "b") {
                entered.countDown()
                check(release.await(10, TimeUnit.SECONDS))
            }
            """{"ok":true}"""
        })
        try {
            client.setActiveDeviceId("a")
            val switch = thread { client.commitActiveSelection("b", true) }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val frame = thread {
                observed.complete(owners())
                ready.countDown()
                val owner = StrapNativeSession.captureReceiptOwner { field(client, "deviceId") as String }
                val live = StrapNativeSession.offerLive(byteArrayOf(1), 1, true, owner) { _, _ ->
                    handoff.countDown()
                    offered.complete(owners())
                    true
                }
                receipt.complete(live)
            }
            val began = CompletableDeferred<List<Any?>>()
            client.historyCore = object : HistoryCore by HistoryCoreStandIn() {
                override fun begin(sync: Long, whoop5: Boolean, continued: Boolean, offWrist: Boolean): Boolean {
                    handoff.countDown()
                    began.complete(owners())
                    return false
                }
            }
            val ledger = InMemoryHistoryOffloadLedger().also { client.historyOffloadLedger = it }
            val history = thread {
                ready.countDown()
                bf.beginFor(ledger)
            }
            try {
                assertEquals(listOf("a", "a", "a"), runBlocking { kotlinx.coroutines.withTimeout(5_000) { observed.await() } })
                assertTrue(ready.await(5, TimeUnit.SECONDS))
                assertFalse(handoff.await(250, TimeUnit.MILLISECONDS))
            } finally {
                release.countDown()
                switch.join(5_000)
                frame.join(5_000)
                history.join(5_000)
            }
            assertTrue(receipt.isCompleted && began.isCompleted && offered.isCompleted)
            assertEquals(StrapLiveFrameOwner("b", true), runBlocking { receipt.await() })
            assertEquals(listOf("b", "b", "b"), runBlocking { began.await() })
            assertEquals(listOf("b", "b", "b"), runBlocking { offered.await() })
        } finally {
            release.countDown()
            CoreRuntime.resetScopeForTest()
        }
    }

    /** Android makes no row of a live reading any more. What it hands to the core says whose it is, and that is what is held here. */
    private fun withLiveStore(check: (core: LiveStoreStandIn, client: WhoopBleClient, came: (ByteArray) -> Unit) -> Unit) {
        val core = LiveStoreStandIn()
        val client = WhoopBleClient(RuntimeEnvironment.getApplication(), SyntheticStrapHistory.inMemoryWhoopRepository(),
            deviceId = "a", bleLooper = Looper.getMainLooper())
        val gatt = Shadow.newInstanceOf(BluetoothGatt::class.java)
        setField(client, "gatt", gatt)
        setField(client, "sessionStarted", true)
        val hr = BluetoothGattCharacteristic(SyntheticStrap.HR_MEASUREMENT_CHAR, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)
        val callback = field(client, "gattCallback") as android.bluetooth.BluetoothGattCallback
        CoreRuntime.resetScopeForTest()
        com.noop.core.CoreRecord.callSeam = core::answer
        try {
            check(core, client) { callback.onCharacteristicChanged(gatt, hr, it) }
        } finally {
            com.noop.core.CoreRecord.callSeam = null
            CoreRuntime.resetScopeForTest()
        }
    }

    @Test fun queuedGattReceiptRetainsOwnerForStandardHrRrAndContact() = withLiveStore { core, client, came ->
        thread { came(byteArrayOf(0x16, 72, 0, 4)) }.join()
        client.commitActiveSelection("b", true)
        ShadowLooper.runUiThreadTasks()
        runBlocking { client.assembly.flushStandardHr() }
        waitUntil("the reading is at the core") { core.readings().size == 1 }
        assertEquals("the strap that sent it, not the one chosen since", setOf("a"), core.straps())
        val reading = core.readings("a").single()
        assertEquals(72, reading.getInt("bpm"))
        assertEquals(listOf(1_000), reading.getJSONArray("rr").ints())
        assertEquals("supported_detected", reading.getString("contact"))
    }

    @Test fun queuedHistoryReceiptCannotEnterSuccessorAttempt() = runBlocking {
        val (client, gatt) = newConnectedMgClient(mutableListOf(), deviceId = "a")
        val offers = mutableListOf<String>()
        val stand = HistoryCoreStandIn()
        client.historyCore = object : HistoryCore by stand {
            override fun frame(sync: Long, block: Long, frame: ByteArray, basis: com.noop.core.StrapHistoryBasis) =
                stand.frame(sync, block, frame, basis).also { offers += CoreRuntime.readerScope.activeDeviceId }
        }
        val sync = field(client, "sync") as HistorySync
        fun begin() = assertTrue(sync.begin(DeviceFamily.WHOOP5, attemptId = 1L, generation = field(client, "offloadGeneration").let {
            (it as java.util.concurrent.atomic.AtomicInteger).get() }, mayTell = false))
        setField(client, "backfilling", true)
        setField(client, "activeHistoryWriteAccepted", true)
        val record = SyntheticStrapHistory.buildR18HistoricalRecord(1, 1_760_000_010L, 64)
        fun queueRecord() = thread { deliverWhoop5Data(client, gatt, record) }.join()
        suspend fun drain() {
            ShadowLooper.runUiThreadTasks()
            (field(client, "lastBackfillDrainJob") as kotlinx.coroutines.Job?)?.join()
        }
        fun admission() = offers.toList()
        CoreRuntime.resetScopeForTest(started = true, activeId = "a", invoker = { """{"ok":true}""" })
        try {
            begin()
            queueRecord()
            drain()
            assertEquals(listOf("a"), admission())

            offers.clear()
            queueRecord()
            client.commitActiveSelection("b", true)
            begin()
            drain()
            assertEquals(emptyList<String>(), admission())
            queueRecord()
            drain()
            assertEquals(listOf("b"), admission())

            offers.clear()
            queueRecord()
            client.commitActiveSelection("a", true)
            client.commitActiveSelection("b", true)
            begin()
            drain()
            assertEquals("a replacement B writer has a distinct token", emptyList<String>(), admission())
        } finally { CoreRuntime.resetScopeForTest() }
    }

    @Test fun queuedProprietaryReceiptKeepsFallbackOwnerAndCannotOfferIntoReplacementWriter() {
        val (client, gatt) = newConnectedMgClient(mutableListOf(), deviceId = "a")
        CoreRuntime.resetScopeForTest(started = true, activeId = "a", invoker = { """{"ok":true}""" })
        try {
            val receipt = StrapNativeSession.captureReceiptOwner { field(client, "deviceId") as String }
            val frame = buildWhoop5CommandResponse(34, 1)
            thread { deliverWhoop5Response(client, gatt, frame) }.join()
            client.commitActiveSelection("b", true)
            ShadowLooper.runUiThreadTasks()
            val buffered = (field(client, "liveBuffer") as List<*>).single()!!
            assertEquals("a", field(buffered, "deviceId"))

            client.commitActiveSelection("a", true)
            val live = StrapNativeSession.offerLive(frame, 1, true, receipt) { _, _ -> error("stale native offer") }
            assertEquals(StrapLiveFrameOwner("a", false), live)
        } finally { CoreRuntime.resetScopeForTest() }
    }

    @Test fun nativeStartupWriterSurvivesFirstWarmRefusalAndLazyBleAttachment() {
        val context = RuntimeEnvironment.getApplication()
        val app = com.noop.TestBleApplication()
        org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(app, "attachBaseContext",
            org.robolectric.util.ReflectionHelpers.ClassParameter.from(android.content.Context::class.java, context))
        context.getSharedPreferences("noop_startup_cache", 0).edit()
            .putString("active_device_id", "a").putString("whoop_startup_id", "a")
            .putString("source_active_id", "a").putBoolean("active_is_whoop", true).commit()
        val identity = app.startupIdentity
        val startup = identity.whoopStartupDeviceId()
        assertEquals("a", startup)
        var accept = false
        CoreRuntime.resetScopeForTest(started = true, activeId = startup, invoker = { JSONObject().put("ok", accept).toString() })
        try {
            assertTrue(identity.commitWarmResolution(identity.captureGeneration(), "b", true, null))
            assertEquals("b", identity.whoopStartupDeviceId())
            val client = app.ble
            val bf = field(client, "sync") as HistorySync
            fun owners() = listOf(CoreRuntime.readerScope.activeDeviceId, field(client, "deviceId"), bf.deviceId)
            assertEquals(listOf("a", "a", "a"), owners())
            var offers = 0
            val receipt = StrapNativeSession.captureReceiptOwner { field(client, "deviceId") as String }
            val live = StrapNativeSession.offerLive(byteArrayOf(1), 1, true, receipt) { _, _ ->
                offers++
                true
            }
            assertEquals(StrapLiveFrameOwner("a", true), live)
            assertEquals(1, offers)
            accept = true
            CoreRuntime.followDevices("b") { listOf("a", "b") }
            assertEquals(listOf("b", "b", "b"), owners())
        } finally { CoreRuntime.resetScopeForTest() }
    }

    @Test fun standardHrBufferedAcrossSwitchPersistsEachReceiptUnderItsOriginalOwner() = withLiveStore { core, client, came ->
        core.refuses = true
        came(byteArrayOf(0, 61))
        waitUntil("the reading waits") { core.asked.isNotEmpty() && client.waitingReadings().size == 1 }
        client.commitActiveSelection("b", true)
        came(byteArrayOf(0, 72))
        core.refuses = false
        runBlocking { client.assembly.flushStandardHr() }
        waitUntil("both are at the core") { core.readings().size == 2 }
        assertEquals(listOf(61, 72), core.bpm())
        assertEquals(listOf(61), core.bpm("a"))
        assertEquals(listOf(72), core.bpm("b"))
    }

    @Test fun rejectedWriterKeepsBothKotlinOwnersUntilNativeRetrySucceeds() {
        val (client, _) = newConnectedMgClient(mutableListOf(), deviceId = "a")
        val bf = field(client, "sync") as HistorySync
        var accept = false
        CoreRuntime.resetScopeForTest(started = true, activeId = "a", invoker = {
            JSONObject().put("ok", accept).toString()
        })
        try {
            client.setActiveDeviceId("a")
            client.commitActiveSelection("b", true)
            fun receipt(): StrapLiveFrameOwner {
                val owner = StrapNativeSession.captureReceiptOwner { field(client, "deviceId") as String }
                return StrapNativeSession.offerLive(byteArrayOf(1), 1, true, owner) { _, _ -> true }
            }
            assertEquals(StrapLiveFrameOwner("a", true), receipt())
            assertEquals(listOf("a", "a"), listOf(bf.deviceId, CoreRuntime.readerScope.activeDeviceId))
            accept = true
            CoreRuntime.followDevices("a") { listOf("a", "b") }
            assertEquals(StrapLiveFrameOwner("b", true), receipt())
            assertEquals(listOf("b", "b"), listOf(bf.deviceId, CoreRuntime.readerScope.activeDeviceId))
        } finally { CoreRuntime.resetScopeForTest() }
    }

    @Test fun coldRefusalKeepsAttachedWritersOnTheAcceptedOwnerUntilRetry() {
        val writers = com.noop.ActiveSourceWriters()
        var accept = true
        CoreRuntime.resetScopeForTest(started = true, invoker = { JSONObject().put("ok", accept).toString() })
        try {
            val a = StartupDeviceIdentitySnapshot("a", "a", "a", 1, activeIsWhoop = true)
            writers.commit(a)
            accept = false
            writers.commit(a.copy(activeDeviceId = "b", whoopDerivedId = "b", sourceActiveId = "b", generation = 2))
            val (client, _) = newConnectedMgClient(mutableListOf(), deviceId = "b")
            writers.attach(client)
            val bf = field(client, "sync") as HistorySync
            fun owners() = listOf(CoreRuntime.readerScope.activeDeviceId, field(client, "deviceId"), bf.deviceId)
            assertEquals(listOf("a", "a", "a"), owners())
            accept = true
            CoreRuntime.followDevices("a") { listOf("a", "b") }
            assertEquals(listOf("b", "b", "b"), owners())
        } finally { CoreRuntime.resetScopeForTest() }
    }

    @Test fun oldOffloadAttemptCannotOfferIntoAReplacementNativeWriter() = runBlocking {
        val core = HistoryCoreStandIn()
        val offers = core.frames
        val ledger = InMemoryHistoryOffloadLedger()
        val record = SyntheticStrapHistory.buildR18HistoricalRecord(1, 1_760_000_010L, 64)
        CoreRuntime.resetScopeForTest(started = true, activeId = "a", invoker = { """{"ok":true}""" })
        try {
            val bf = syncOf(core, "a", ledger)
            bf.give(record)
            assertEquals(1, offers.size)
            StrapNativeSession.followActive("b") { bf.deviceId = "b" }
            bf.give(record)
            StrapNativeSession.followActive("a") { bf.deviceId = "a" }
            bf.give(record)
            assertEquals(1, offers.size)
            assertTrue(bf.beginFor(ledger))
            bf.give(record)
            assertEquals(2, offers.size)
        } finally { CoreRuntime.resetScopeForTest() }
    }

    @Test fun samePeripheralSwitchCommitsBothKotlinWritersWithNativeSelection() = runBlocking {
        val writes = mutableListOf<Triple<String, Any?, String>>()
        val (client, gatt) = newConnectedMgClient(mutableListOf(), deviceId = "a")
        val address = gatt.device.address
        val a = physicalRow(gatt).copy(status = "active")
        val b = a.copy(id = "b", status = "paired")
        val registry = com.noop.perf.fakeRegistry(mutableMapOf("a" to a, "b" to b))
        val sync = field(client, "sync") as HistorySync
        CoreRuntime.resetScopeForTest(started = true, invoker = {
            val nativeId = JSONObject(it).getString("active")
            if (nativeId.isNotEmpty()) writes += Triple(nativeId, field(client, "deviceId"), sync.deviceId)
            """{"ok":true}"""
        })
        try {
            val activeWriters = com.noop.ActiveSourceWriters()
            activeWriters.attach(client)
            val identity = StartupDeviceIdentityCoordinator(object : StartupIdentityStorage {
                override fun read(): StartupDeviceIdentitySnapshot? = null
                override fun write(snapshot: StartupDeviceIdentitySnapshot) = Unit
            }, onActiveCommitted = activeWriters::commit)
            val reconnects = mutableListOf<String>()
            val sources = SourceCoordinator(null, registry, null, liveSink = { _, _, _ -> },
                startWhoop = { reconnects += "start" }, stopWhoop = { reconnects += "stop" },
                selectWhoopTarget = client::selectWhoopTarget, scope = this)
            assertTrue(identity.commitWarmAndReconcile(identity.captureGeneration(), "a", true, address,
                reconcileIfCurrent = sources::reconcileActiveDeviceIfCurrent))
            sources.connectedPeripheralChanged(address)
            assertEquals(listOf("a", "a"), listOf(field(client, "deviceId"), sync.deviceId))
            assertTrue(identity.applyAuthoritativeActiveAndReconcile("b",
                beforeReconcile = { registry.setActive("b") },
                resolveMetadata = { true to address }, reconcile = sources::reconcileActiveDevice))
            CoreRuntime.followDevices("b") { listOf("a", "b") }
            assertTrue(reconnects.isEmpty())
            assertSame(gatt, field(client, "gatt"))
            assertEquals("b", registry.activeDeviceId())
            assertEquals("b", sources.activeDeviceId.value)
            assertEquals("b", identity.currentActiveDeviceId)
            assertEquals(listOf("a", "b"), writes.map { it.first })
            assertEquals(Triple("b", "a", "a"), writes.last())
            assertEquals("b", CoreRuntime.readerScope.activeDeviceId)
            assertEquals(listOf("b", "b"), listOf(field(client, "deviceId"), sync.deviceId))
        } finally { CoreRuntime.resetScopeForTest() }
    }

    @Test fun attachingAfterColdSelectionUsesCommittedWhoopAndKeepsNonWhoopSamplesSeparate() {
        val writers = com.noop.ActiveSourceWriters()
        val calls = mutableListOf<String>()
        CoreRuntime.resetScopeForTest(started = true, invoker = {
            calls += JSONObject(it).getString("active")
            """{"ok":true}"""
        })
        try {
            val whoop = StartupDeviceIdentitySnapshot("b", "b", "b", 1, activeIsWhoop = true)
            writers.commit(whoop)
            val token = StrapNativeSession.activeSelection
            val (client, _) = newConnectedMgClient(mutableListOf(), deviceId = "a")
            writers.attach(client)
            val sync = field(client, "sync") as HistorySync
            assertSame(token, StrapNativeSession.activeSelection)
            assertEquals(listOf("b", "b"), listOf(field(client, "deviceId"), sync.deviceId))
            writers.commit(whoop.copy(activeDeviceId = "ring", whoopDerivedId = null, sourceActiveId = "ring",
                generation = 2, activeIsWhoop = false))
            assertEquals("ring", CoreRuntime.readerScope.activeDeviceId)
            assertEquals(listOf("b", "ring"), calls)
            assertEquals(listOf("b", "b"), listOf(field(client, "deviceId"), sync.deviceId))
        } finally { CoreRuntime.resetScopeForTest() }
    }

    @Test fun delayedPhysicalLookupCannotDisplaceCommittedSelection() = runBlocking {
        val nativeWriters = mutableListOf<String>()
        CoreRuntime.resetScopeForTest(started = true, invoker = {
            JSONObject(it).getString("active").takeIf(String::isNotEmpty)?.let(nativeWriters::add)
            """{"ok":true}"""
        })
        try {
            val identity = StartupDeviceIdentityCoordinator(object : StartupIdentityStorage {
                override fun read(): StartupDeviceIdentitySnapshot? = null
                override fun write(snapshot: StartupDeviceIdentitySnapshot) = Unit
            }, onActiveCommitted = { StrapNativeSession.followActive(it.activeDeviceId) })
            val (client, gatt) = newConnectedMgClient(mutableListOf(), deviceId = "b")
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val lookup = client.assembly.adoptSourceIdentity(gatt) {
                started.complete(Unit)
                release.await()
                listOf(physicalRow(gatt))
            }
            started.await()
            identity.recordAuthoritativeActive("b", isWhoop = true)
            release.complete(Unit)
            lookup.join()
            ShadowLooper.idleMainLooper()
            CoreRuntime.followDevices("b") { listOf("a", "b") }
            assertEquals(listOf("b"), nativeWriters)
            assertEquals("b", field(client, "deviceId"))
            assertEquals("b", CoreRuntime.readerScopeSnapshot().scope.activeDeviceId)
            assertEquals("b", StrapNativeSession.activeSelection.id)
            assertEquals("b", identity.currentActiveDeviceId)
        } finally { CoreRuntime.resetScopeForTest() }
    }

    @Test fun physicalLookupRequiresTheOriginalGattAndGeneration() = runBlocking {
        for (change in listOf("none", "gatt", "generation")) {
            CoreRuntime.resetScopeForTest(started = true, activeId = "initial", invoker = { """{"ok":true}""" })
            try {
                val (client, gatt) = newConnectedMgClient(mutableListOf(), deviceId = "initial", linkGen = 1)
                val release = CompletableDeferred<Unit>()
                val lookup = client.assembly.adoptSourceIdentity(gatt) {
                    release.await()
                    listOf(physicalRow(gatt))
                }
                when (change) {
                    "gatt" -> setField(client, "gatt", Shadow.newInstanceOf(BluetoothGatt::class.java))
                    "generation" -> setField(client, "connectGeneration", 2)
                }
                release.complete(Unit)
                lookup.join()
                ShadowLooper.idleMainLooper()
                val expected = if (change == "none") "a" else "initial"
                assertEquals(change, expected, field(client, "deviceId"))
                assertEquals(change, expected, CoreRuntime.readerScope.activeDeviceId)
                assertNull(StrapNativeSession.activeSelection.id)
            } finally { CoreRuntime.resetScopeForTest() }
        }
    }

    private fun physicalRow(gatt: BluetoothGatt) = PairedDeviceRow(
        id = "a", brand = "WHOOP", model = "", nickname = null, peripheralId = gatt.device.address,
        sourceKind = "ble", capabilities = "", status = "paired", addedAt = 0, lastSeenAt = 0,
    )

    @Test fun completedManualConfigProbeProtectsWhoop4Export() = assertPrivateProbeExport(DeviceFamily.WHOOP4)

    @Test fun completedManualConfigProbeProtectsWhoop5Export() = assertPrivateProbeExport(DeviceFamily.WHOOP5)

    @Test fun pruningSplitArchiveHeaderWithholdsDetachedConfigAndCorruptFrames() {
        val escaped = mutableListOf<String>()
        for (family in DeviceFamily.entries) {
            fun response(opcode: Int): ByteArray {
                val marker = byteArrayOf(1, 2, 3)
                return if (family == DeviceFamily.WHOOP4) SyntheticStrap.sealWhoop4Response(1, opcode, 1, 0, marker)
                    else buildWhoop5CommandResponse(opcode, 3, marker)
            }
            fun hex(frame: ByteArray) = frame.joinToString("") { "%02x".format(it) }
            val configReplies = listOf(121, 128).map { hex(response(it)) }
            val config = configReplies.first()
            val damaged = configReplies.flatMap { reply ->
                val middle = reply.length / 2
                val badMiddle = reply.replaceRange(middle, middle + 1, "g")
                listOf(
                    "z" + reply.drop(1),
                    badMiddle,
                    reply.dropLast(1) + "g",
                    badMiddle.chunked(2).joinToString("\t"),
                    badMiddle.chunked(6).joinToString(" "),
                    reply.replaceRange(middle, middle + 1, "?"),
                )
            }
            val control = response(34)
            val safe = hex(control)
            control[control.lastIndex] = (control.last().toInt() xor 1).toByte()
            val corrupt = hex(control)
            val malformed = "012345abc"
            val masked = config.replaceRange(10, 12, "••")
            val spaced = config.chunked(2).joinToString(" ")
            val grouped = config.chunked(6).joinToString(" ")
            val spacedControl = safe.chunked(2).joinToString("\t")
            val prose = listOf("ordinary clipped text", "Reconnect attempt 2", "AA batteries low", "Device cache cleared")
            val withheld = configReplies + damaged + listOf(corrupt, masked, malformed, spaced, grouped, "AA zz zz zz")
            val head = (listOf("") + withheld + prose + listOf(safe, spacedControl)).joinToString("\r\n")
            val dir = java.io.File(RuntimeEnvironment.getApplication().filesDir, "clipped-${family.name}")
            val old = com.noop.ble.StrapLogArchive(dir, nowMs = 1, budgetBytes = head.toByteArray().size + 1L, segmentBytes = 1)
            old.append("00:00:01  raw frame (#900 — [seq][result] provenance):\r")
            old.append(head)
            old.append("00:00:02  normal disconnect\n1234abcd\nAA gg gg gg")
            assertFalse(java.io.File(dir, com.noop.ble.StrapLogArchive.fileName(1, 0)).exists())
            assertEquals(head + "\n", java.io.File(dir, com.noop.ble.StrapLogArchive.fileName(1, 1)).readText())
            val exported = com.noop.ble.StrapLogArchive(dir, nowMs = 2).exportText()
            assertTrue("head clipped" in exported)
            val exportedLines = exported.lineSequence().map(String::trim).toSet()
            val retained = prose + listOf(safe, spacedControl, "00:00:02  normal disconnect", "1234abcd", "AA gg gg gg")
            assertEquals("missing ordinary lines or verified controls", emptyList<String>(), retained - exportedLines)
            escaped += withheld.filter(exportedLines::contains)
        }
        assertEquals(emptyList<String>(), escaped)
    }

    @Test fun splitArchivedRawProvenanceFiltersEveryContinuationBeforeExport() {
        val old = com.noop.ble.StrapLogArchive(java.io.File(RuntimeEnvironment.getApplication().filesDir, "strap-log"), nowMs = 1)
        val prefix = "00:00:01  raw frame (#900 — [seq][result] provenance):"
        val withheld = mutableListOf("invalid-continuation")
        val retained = mutableListOf("normal disconnect")
        for (family in DeviceFamily.entries) for (opcode in listOf(121, 128, 34)) {
            val marker = byteArrayOf(1, 2, 3)
            val frame = if (family == DeviceFamily.WHOOP4) SyntheticStrap.sealWhoop4Response(1, opcode, 1, 0, marker)
                else buildWhoop5CommandResponse(opcode, 3, marker)
            val hex = frame.joinToString("") { "%02x".format(it) }
            old.append("$prefix\r\n\t\r\n  $hex")
            if (opcode == 34) retained += hex else withheld += hex
            if (opcode == 34) {
                frame[frame.lastIndex] = (frame.last().toInt() xor 1).toByte()
                val corrupt = frame.joinToString("") { "%02x".format(it) }
                old.append("$prefix\n$corrupt")
                withheld += corrupt
            }
        }
        old.append("$prefix\ninvalid-continuation")
        old.append("$prefix\r\n00:00:02  normal disconnect")
        val exported = newConnectedMgClient(mutableListOf()).first.exportLogText()
        assertTrue("ordinary and verified non-config records", retained.all(exported::contains))
        assertEquals(emptyList<String>(), withheld.filter(exported::contains))
    }

    @Test fun tabDelimitedStandaloneArchiveProbeIsWithheldUntilNextEntry() {
        val old = com.noop.ble.StrapLogArchive(java.io.File(RuntimeEnvironment.getApplication().filesDir, "strap-log"), nowMs = 1)
        old.append("#103\tDEVICE-CONFIG READ PROBE\nprivate-fixture-detail\n00:00:02  normal disconnect")
        val exported = newConnectedMgClient(mutableListOf()).first.exportLogText()
        assertTrue("normal disconnect" in exported)
        assertFalse("standalone probe title", "DEVICE-CONFIG READ PROBE" in exported)
        assertFalse("probe continuation", "private-fixture-detail" in exported)
    }

    @Test fun historicalConfigFramesWithHorizontalWhitespaceNeverReachExport() {
        val old = com.noop.ble.StrapLogArchive(java.io.File(RuntimeEnvironment.getApplication().filesDir, "strap-log"), nowMs = 1)
        val marker = byteArrayOf(0x18, 0x27, 0x36, 0x45, 0x54)
        val frames = mutableListOf<String>()
        val keep = mutableListOf<String>()
        for (family in DeviceFamily.entries) for (opcode in listOf(121, 128, 34)) {
            val frame = if (family == DeviceFamily.WHOOP4) SyntheticStrap.sealWhoop4Response(1, opcode, 1, 0, marker)
                else buildWhoop5CommandResponse(opcode, 3, marker)
            val hex = frame.joinToString("") { "%02x".format(it) }
            for (delimiter in listOf("\t", "   ")) old.append("00:00:01    raw frame (#900 — [seq][result] provenance):$delimiter$hex\r")
            if (opcode == 34) keep += hex else frames += hex
        }
        old.importLegacy(listOf(" GET_FF_VALUE(128) key=fixture\trecord = [orphan fixture]\r"))
        old.append("00:00:02  Device-config read probe (#103):\t\r\n  legacy probe contents\r")
        old.append("00:00:03  normal disconnect\r")
        val exported = newConnectedMgClient(mutableListOf()).first.exportLogText()
        assertTrue(exported.contains("normal disconnect"))
        assertTrue(keep.all(exported::contains))
        assertTrue("raw config frame", frames.none(exported::contains))
        assertFalse(exported.contains("legacy probe contents"))
        assertFalse(exported.contains("orphan fixture"))
    }

    @Test fun upgradedConfigProbeExportProtectsHistoricalRecords() {
        val directory = java.io.File(RuntimeEnvironment.getApplication().filesDir, "strap-log")
        val old = com.noop.ble.StrapLogArchive(directory, nowMs = 1)
        val marker = byteArrayOf(0x18, 0x27, 0x36, 0x45, 0x54)
        val report = com.noop.protocol.DeviceConfigReadProbeReport(DeviceFamily.WHOOP5, emptyList(), emptyList())
        for (opcode in listOf(128, 121)) {
            val step = requireNotNull(report.nextStep())
            assertEquals(opcode, step.opcode)
            report.noteReply(DeviceConfigReadProbe.ValueResponse(3, marker), step)
        }
        old.append("00:00:01  " + redactStrapLogPii("Device-config read probe (#103):\n${report.render()}"))
        val frames = listOf(
            SyntheticStrap.sealWhoop4Response(1, 121, 1, 0, marker),
            buildWhoop5CommandResponse(128, 3, marker),
        )
        for (frame in frames) {
            val hex = frame.joinToString("") { "%02x".format(it) }
            old.append("00:00:02  " + redactStrapLogPii("  raw frame (#900 — [seq][result] provenance): $hex"))
        }
        val otherFrame = buildWhoop5CommandResponse(34, 0).joinToString("") { "%02x".format(it) }
        old.append("00:00:02    raw frame (#900 — [seq][result] provenance): $otherFrame")
        old.importLegacy(listOf(report.render().lineSequence().last { " record=[" in it }))
        old.append("00:00:03  prior session disconnected normally")
        assertPrivateProbeExport(DeviceFamily.WHOOP5, preservedFrame = otherFrame)
    }

    private fun assertPrivateProbeExport(family: DeviceFamily, preservedFrame: String? = null) {
        TestCentre.from(RuntimeEnvironment.getApplication()).activate(TestDomain.CONNECTION)
        val writes = mutableListOf<ByteArray>()
        val (client, gatt) = newConnectedMgClient(writes)
        setField(client, "connectedFamily", family)
        val marker = byteArrayOf(0x18, 0x27, 0x36, 0x45, 0x54)
        val callback = field(client, "gattCallback") as android.bluetooth.BluetoothGattCallback
        (field(client, "gattOps") as CapturingGattOps).onAcceptedWrite = { ch ->
            android.os.Handler(android.os.Looper.getMainLooper()).post { callback.onCharacteristicWrite(gatt, ch, 0) }
        }
        client.probeDeviceConfigValues()
        for (opcode in listOf(128, 121)) {
            ShadowLooper.idleMainLooper()
            if (family == DeviceFamily.WHOOP5) {
                assertEquals(opcode, puffinCmdOf(writes.last()))
                deliverWhoop5Response(client, gatt, buildWhoop5CommandResponse(opcode, 3, marker, echoedSeq = puffinSeqOf(writes.last())))
            } else {
                val ch = BluetoothGattCharacteristic(UUID.fromString("61080003-8d6d-82b8-614a-1c8cb0f8dcc6"), 0, 0)
                val cb = field(client, "gattCallback") as android.bluetooth.BluetoothGattCallback
                cb.onCharacteristicChanged(gatt, ch, SyntheticStrap.sealWhoop4Response(1, opcode, 1, 3, marker))
            }
        }
        ShadowLooper.idleMainLooper(30, TimeUnit.SECONDS)
        val spaced = "18 27 36 45 54"
        assertEquals(2, client.deviceConfigProbe.value.orEmpty().split(spaced).size - 1)
        val exported = client.exportLogText()
        for (opcode in listOf(121, 128)) {
            val outcome = if (family == DeviceFamily.WHOOP5) "unsupported" else "silent"
            val result = if (family == DeviceFamily.WHOOP5) " lastResult=3" else ""
            assertTrue(exported.contains("opcode=$opcode status=$outcome records=1$result"))
        }
        if (preservedFrame != null) {
            assertTrue(exported.contains("prior session disconnected normally"))
            assertTrue(exported.contains(preservedFrame))
        }
        assertFalse("raw #103 record", exported.contains(spaced))
        assertFalse("raw #900 frame", exported.contains("1827364554"))
    }

    @Test fun configReplyLogsExcludeOpaqueRecordsForAllStatuses() {
        val marker = byteArrayOf(0x18, 0x27, 0x36, 0x45, 0x54)
        for (family in listOf(DeviceFamily.WHOOP4, DeviceFamily.WHOOP5)) {
            for (op in listOf(121, 128)) for (status in 0..3) {
                val (client, gatt) = newConnectedMgClient(mutableListOf())
                if (family == DeviceFamily.WHOOP5) {
                    deliverWhoop5Response(client, gatt, buildWhoop5CommandResponse(op, status, marker))
                } else {
                    setField(client, "connectedFamily", family)
                    val ch = BluetoothGattCharacteristic(UUID.fromString("61080003-8d6d-82b8-614a-1c8cb0f8dcc6"), 0, 0)
                    val cb = field(client, "gattCallback") as android.bluetooth.BluetoothGattCallback
                    cb.onCharacteristicChanged(gatt, ch, SyntheticStrap.sealWhoop4Response(1, op, 1, status, marker))
                }
                val lines = (field(client, "logBuffer") as Iterable<*>).joinToString("\n")
                assertFalse("raw record for $family opcode=$op status=$status", lines.contains("1827364554"))
                assertTrue("missing status for $family opcode=$op status=$status", lines.contains("RX opcode=$op result=$status"))
            }
        }
    }

    @Test fun configTxLogsUsePublicKeysForBothFramingFamilies() {
        TestCentre.from(RuntimeEnvironment.getApplication()).activate(TestDomain.CONNECTION)
        for (family in listOf(DeviceFamily.WHOOP4, DeviceFamily.WHOOP5)) {
            val (client, _) = newConnectedMgClient(mutableListOf())
            setField(client, "connectedFamily", family)
            client.probeDeviceConfigValues()
            for ((cmd, key) in listOf(CommandNumber.GET_DEVICE_CONFIG_VALUE to "enable_rfid",
                CommandNumber.GET_FF_VALUE to "enable_sig12")) {
                assertTrue(client.send(cmd, DeviceConfigReadProbe.requestBody(key)))
                val lines = (field(client, "logBuffer") as Iterable<*>).joinToString("\n")
                assertTrue("missing $family TX for $cmd", lines.contains("TX opcode=${cmd.rawValue} key=$key"))
                assertFalse(lines.contains("→ ${cmd.name} payload="))
            }
        }
    }

    @Test fun partialReconLogsOnlyCorrelatedPublicFields() {
        val index = com.noop.data.mg.MgWaveIndexStore(RuntimeEnvironment.getApplication())
        val receipts = mutableListOf<String>()
        val keys = listOf("max_collection_backlog", "cont_collection_mode", "private_fixture")
        val flags = listOf("enable_sig12", "ir_hw_switching")
        var cfg = 0
        var ff = 0
        var generation = 1
        var sequence = 0
        lateinit var recon: MgPassiveRecon
        recon = MgPassiveRecon(kotlinx.coroutines.MainScope(), index, receipts::add,
            { "fixture-recon" to generation }, kotlinx.coroutines.Dispatchers.Main.immediate) { op, payload, allocated ->
            val seq = ++sequence
            allocated(seq)
            fun reply(body: ByteArray) = buildWhoop5CommandResponse(op, 1, body, seq)
            val frame = when (op) {
                115 -> reply(byteArrayOf(1, keys.size.toByte(), 0))
                117 -> reply(byteArrayOf(1, flags.size.toByte(), 0))
                116 -> reply(byteArrayOf(1, cfg.toByte(), 1) + keys[cfg++].toByteArray())
                118 -> reply(byteArrayOf(1, ff.toByte(), 1) + flags[ff++].toByteArray())
                121, 128 -> {
                    val key = requireNotNull(DeviceConfigWriteGate.keyNameInSendPayload(payload))
                    val stale = buildWhoop5ConfigReadResponse(op, key, '9'.code, echoedSeq = seq)
                    generation++
                    recon.response(stale)
                    generation--
                    recon.response(buildWhoop5ConfigReadResponse(op, key, '8'.code, echoedSeq = seq + 1))
                    val value = when (key) {
                        "max_collection_backlog" -> "0.0"
                        "cont_collection_mode", "private_fixture" -> "opaque-fixture"
                        else -> "1"
                    }
                    val echo = if (key == "ir_hw_switching") "wrong-key" else key
                    reply(DeviceConfigReadProbe.requestBody(echo).drop(1).toByteArray() + value.toByteArray())
                }
                else -> return@MgPassiveRecon false
            }
            recon.response(frame)
            true
        }
        recon.start()
        val deadline = System.nanoTime() + hangGuardNs
        while (recon.changes.value == 0 && System.nanoTime() < deadline) {
            ShadowLooper.idleMainLooper()
            Thread.yield()
        }
        assertEquals(listOf(
            "MG recon opcode=121 key=max_collection_backlog status=success value=0.0",
            "MG recon opcode=121 key=cont_collection_mode status=success value=unavailable",
            "MG recon opcode=121 key=<unknown> status=success value=unavailable",
            "MG recon opcode=121 key=enable_raw_data_w_ecg status=success value=1",
            "MG recon opcode=128 key=enable_sig12 status=success value=1",
        ), receipts)
        assertEquals("PARTIAL · 5/6 KEYS", runBlocking { index.summary("fixture-recon").snapshot })
    }

    @Test fun legacyStopHoldsImuLeaseUntilVerified82And106OffRepliesAndQuietWindowOrLinkReset() {
        val writes = mutableListOf<ByteArray>()
        val (client, gatt) = imuClient(writes)
        assertTrue(client.startGroundTruthImuCapture("tc"))
        drainWrites(client)
        val on = imuWrites(writes)
        assertEquals(listOf(81, 106), on.map(::puffinCmdOf))
        assertEquals(listOf(1, 1, 1), listOf(on[0][11], on[1][11], on[1][12]).map { it.toInt() })
        assertEquals(CaptureTransferLease.Owner.IMU_SESSION, lease(client).owner)
        writes.clear()
        client.stopGroundTruthImuCapture("tc")
        drainWrites(client)
        val off = imuWrites(writes)
        assertEquals("legacy stop must use the 82/106 pair", listOf(82, 106), off.map(::puffinCmdOf))
        assertEquals(listOf(1, 1, 0), listOf(off[0][11], off[1][11], off[1][12]).map { it.toInt() })
        assertEquals("Stopping; waiting for strap confirmation", client.groundTruthImuStatus.value.note)

        fun assertStillOwned(why: String) {
            assertTrue(why, client.imuSession.blocks)
            assertEquals(why, CaptureTransferLease.Owner.IMU_SESSION, lease(client).owner)
            startEcgProbe(client)
            assertFalse(why, client.ecgMayBeRunning)
            call(client, "beginBackfill")
            assertEquals(why, false, field(client, "backfilling"))
        }
        // Writes accepted by GATT and replies to the ON pair prove nothing about cessation.
        on.forEach { ack(client, gatt, it) }
        ShadowLooper.idleMainLooper(2500, TimeUnit.MILLISECONDS)
        assertStillOwned("released on accepted writes alone")
        ack(client, gatt, off[0])
        ShadowLooper.idleMainLooper(2500, TimeUnit.MILLISECONDS)
        assertStillOwned("released on one OFF reply")
        ack(client, gatt, off[1])
        ShadowLooper.idleMainLooper(1000, TimeUnit.MILLISECONDS)
        assertStillOwned("released inside the quiet window")
        ShadowLooper.idleMainLooper(1500, TimeUnit.MILLISECONDS)
        drainUntil(client, "legacy IMU stop verified") { !client.imuSession.blocks }
        assertNull(lease(client).owner)
        assertEquals("Stopped; accepting history repair", client.groundTruthImuStatus.value.note)
        assertTrue(writes.none { puffinCmdOf(it) == 81 && it[11].toInt() == 0 })

        // Without replies, only a link reset ends the legacy owner.
        assertTrue(client.startGroundTruthImuCapture("tc2"))
        client.stopGroundTruthImuCapture("tc2")
        drainWrites(client)
        ShadowLooper.idleMainLooper(3000, TimeUnit.MILLISECONDS)
        assertStillOwned("released without any OFF reply")
        reconnectMg(client, gatt, writes)
        assertFalse(client.imuSession.blocks)
        assertNull(lease(client).owner)
        assertEquals("Stopped; link reset", client.groundTruthImuStatus.value.note)
    }

    @Test fun shortCommandResponseWhoseCrcStartsWithOneIsNotOffConfirmation() {
        val writes = mutableListOf<ByteArray>()
        val (client, gatt) = imuClient(writes)
        val (_, off) = nativeStartThenStop(client, writes)
        // A valid envelope that ends after the echoed sequence: byte 12 is the first CRC byte, here 0x01.
        fun statusless(write: ByteArray): ByteArray = (0..0xFFFF).firstNotNullOf { salt ->
            val inner = byteArrayOf(0x24, (salt and 0xFF).toByte(), puffinCmdOf(write).toByte(), puffinSeqOf(write).toByte())
            val frame = ByteArray(16).also { inner.copyInto(it, 8) }
            frame[0] = 0xAA.toByte(); frame[1] = 0x01; frame[2] = 8; frame[4] = (salt ushr 8).toByte(); frame[5] = 0x01
            val header = Crc.crc16Modbus(frame, 0, 6)
            frame[6] = (header and 0xFF).toByte(); frame[7] = ((header ushr 8) and 0xFF).toByte()
            putU32Le(frame, 12, Crc.crc32(frame, 8, 12))
            frame.takeIf { it[12].toInt() == 0x01 }
        }
        for (write in off) {
            val reply = statusless(write)
            val parsed = Framing.parseFrame(reply, DeviceFamily.WHOOP5)
            assertTrue(parsed.ok)
            assertEquals("COMMAND_RESPONSE", parsed.typeName)
            assertEquals(puffinSeqOf(write), parsed.parsed["resp_seq"])
            assertNull(parsed.parsed["result"])
            deliverWhoop5Response(client, gatt, reply)
        }
        ShadowLooper.idleMainLooper(3000, TimeUnit.MILLISECONDS)
        assertTrue("CRC trailer byte accepted as SUCCESS", client.imuSession.state.value.pending)
        assertEquals(ImuPhase.STOP_PENDING, client.imuSession.latch.phase)
        assertEquals(CaptureTransferLease.Owner.IMU_SESSION, lease(client).owner)
        off.forEach { ack(client, gatt, it) }
        ShadowLooper.idleMainLooper(2500, TimeUnit.MILLISECONDS)
        drainUntil(client, "IMU stop receipt persisted") { !client.imuSession.blocks }
    }

    private val imuStrap = "synthetic-mg-live"
    /** The strap named by the crash record on disk, or null with no record. */
    private fun recordedStrap(prefs: PuffinExperiment) = prefs.imuStopOwner?.let(ImuSessionController::strapOf)
    private fun awaitOwnerClear(client: WhoopBleClient) = runBlocking {
        kotlinx.coroutines.withTimeout(10_000) { client.imuSession.ownerClear!!.join() }
    }
    /** Every write of the crash record from here on, in order. */
    private fun recordOwnerWrites(client: WhoopBleClient, prefs: PuffinExperiment): MutableList<String?> {
        val disk = java.util.concurrent.CopyOnWriteArrayList<String?>()
        client.imuSession.persistOwner = { owner -> disk += owner; prefs.persistImuOwner(owner) }
        return disk
    }
    /** A process started on what is on disk now. It must hold the stop and the IMU lease from its first moment. */
    private fun assertRestartFailsClosed(why: String) {
        val restarted = newConnectedMgClient(mutableListOf()).first
        assertEquals(why, ImuPhase.STOP_PENDING, restarted.imuSession.latch.phase)
        assertTrue(why, restarted.imuSession.state.value.pending)
        assertTrue(why, restarted.imuSession.blocks)
        assertEquals(why, CaptureTransferLease.Owner.IMU_SESSION, lease(restarted).owner)
        assertNotNull(why, restarted.imuSession.ownerToken)
        startEcgProbe(restarted)
        assertFalse(why, restarted.ecgMayBeRunning)
    }
    private fun disconnect(client: WhoopBleClient, gatt: BluetoothGatt) =
        (field(client, "gattCallback") as android.bluetooth.BluetoothGattCallback)
            .onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_DISCONNECTED)

    /** Stage 4C case 1. */
    @Test fun lateEvidenceOrLinkChangeBeforeTheQuietWindowNeverTouchesTheCrashRecordAndARestartOwnsTheLink() {
        for (intrusion in listOf("43", "51", "link")) {
            val why = "$intrusion inside the quiet window"
            val writes = mutableListOf<ByteArray>()
            val (client, gatt) = imuClient(writes)
            val prefs = PuffinExperiment.from(RuntimeEnvironment.getApplication())
            val (_, off) = nativeStartThenStop(client, writes)
            val record = prefs.imuStopOwner
            assertEquals(imuStrap, recordedStrap(prefs))
            val disk = recordOwnerWrites(client, prefs)
            off.forEach { ack(client, gatt, it) }
            ShadowLooper.idleMainLooper(1500, TimeUnit.MILLISECONDS)
            if (intrusion != "link") deliverWhoop5Response(client, gatt, imuPacket(1_800_000_050L, intrusion.toInt())) else disconnect(client, gatt)
            // Long enough for the window that the intrusion broke to have elapsed.
            ShadowLooper.idleMainLooper(1500, TimeUnit.MILLISECONDS)

            assertEquals(why, ImuPhase.STOP_PENDING, client.imuSession.latch.phase)
            assertTrue(why, client.imuSession.state.value.pending)
            assertEquals("lease released across $why", CaptureTransferLease.Owner.IMU_SESSION, lease(client).owner)
            assertNull("an erase was scheduled across $why", client.imuSession.ownerClear)
            assertEquals("the crash record was written across $why", emptyList<String?>(), disk.toList())
            assertEquals("crash record lost across $why", record, prefs.imuStopOwner)
            assertRestartFailsClosed("restart after $why")
            if (intrusion != "link") {
                startEcgProbe(client)
                assertFalse(client.ecgMayBeRunning)
                // The same link, quiet again, completes the stop with one erase.
                ShadowLooper.idleMainLooper(1500, TimeUnit.MILLISECONDS)
                drainUntil(client, "IMU stop committed") { !client.imuSession.blocks }
                awaitOwnerClear(client)
                assertEquals(listOf<String?>(null), disk.toList())
                assertNull(prefs.imuStopOwner)
                assertNull(lease(client).owner)
            } else {
                // The session's own link is gone. Any length of wait leaves the record and the lease alone.
                ShadowLooper.idleMainLooper(60, TimeUnit.SECONDS)
                assertEquals(why, emptyList<String?>(), disk.toList())
                assertEquals(why, CaptureTransferLease.Owner.IMU_SESSION, lease(client).owner)
                assertRestartFailsClosed("restart long after $why")
            }
        }
    }

    /** Stage 4C case 2. */
    @Test fun processKillAfterTheStopCommitsAndBeforeItsEraseRunsRestartsStopPendingWithTheLease() {
        val writes = mutableListOf<ByteArray>()
        val (client, gatt) = imuClient(writes)
        val prefs = PuffinExperiment.from(RuntimeEnvironment.getApplication())
        val (_, off) = nativeStartThenStop(client, writes)
        val disk = recordOwnerWrites(client, prefs)
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        client.imuSession.beforeOwnerClear = { entered.countDown(); gate.await(10, TimeUnit.SECONDS) }
        try {
            off.forEach { ack(client, gatt, it) }
            ShadowLooper.idleMainLooper(2500, TimeUnit.MILLISECONDS)
            drainUntil(client, "erase reached its hold") { entered.count == 0L }
            // The stop is final in memory while the record is still whole on disk.
            assertEquals(ImuPhase.IDLE, client.imuSession.latch.phase)
            assertFalse(client.imuSession.blocks)
            assertNull(lease(client).owner)
            assertEquals("Stop confirmed", client.imuSession.state.value.note)
            assertTrue(client.imuSession.ownerClear!!.isActive)
            assertEquals(emptyList<String?>(), disk.toList())
            assertEquals(imuStrap, recordedStrap(prefs))
            // The process dies here.
            assertRestartFailsClosed("kill between the stop commit and its erase")
        } finally { gate.countDown() }
    }

    /** Commits the stop of a native session whose OFF pair is [off], and waits for the looper to release it. */
    private fun commitStop(client: WhoopBleClient, gatt: BluetoothGatt, off: List<ByteArray>) {
        off.forEach { ack(client, gatt, it) }
        ShadowLooper.idleMainLooper(2500, TimeUnit.MILLISECONDS)
        drainUntil(client, "IMU stop committed") { !client.imuSession.blocks }
        assertEquals(ImuPhase.IDLE, client.imuSession.latch.phase)
        assertNull(lease(client).owner)
    }
    private fun awaitSealed(client: WhoopBleClient) =
        drainUntil(client, "earlier recording sealed") { (field(client.imuSession, "writer") as kotlinx.coroutines.Job).isCompleted }

    /** Stage 4D case 3. Both orders in which an earlier stop's removal and a newer session's record can take the lock. */
    @Test fun pausedEraseOfAnEarlierStopNeverErasesANewerSessionRecordInEitherLockOrder() {
        for (order in listOf("newer record first", "earlier removal first")) {
            val writes: MutableList<ByteArray> = java.util.concurrent.CopyOnWriteArrayList()
            val (client, gatt) = imuClient(writes)
            val prefs = PuffinExperiment.from(RuntimeEnvironment.getApplication())
            val (_, off) = nativeStartThenStop(client, writes)
            val first = prefs.imuStopOwner!!
            val disk = java.util.concurrent.CopyOnWriteArrayList<String?>()
            val onQueuedAtRecordWrite = java.util.concurrent.CopyOnWriteArrayList<Int>()
            client.imuSession.persistOwner = { owner ->
                if (owner != null) onQueuedAtRecordWrite += imuWrites(queuedFrames(client) + writes).size
                disk += owner
                prefs.persistImuOwner(owner)
            }
            val entered = CountDownLatch(1)
            val gate = CountDownLatch(1)
            val hold = { entered.countDown(); gate.await(10, TimeUnit.SECONDS); Unit }
            // The earlier removal is held short of the lock in one order, and inside it in the other.
            if (order == "newer record first") client.imuSession.beforeOwnerClearQueues = hold
            else client.imuSession.beforeOwnerClear = hold
            try {
                commitStop(client, gatt, off)
                drainUntil(client, "removal reached its hold") { entered.count == 0L }
                val stale = client.imuSession.ownerClear!!
                assertEquals(first, prefs.imuStopOwner)
                awaitSealed(client)
                writes.clear()
                client.imuSession.start(30)
                if (order == "newer record first") {
                    drainUntil(client, "newer session armed") { imuWrites(writes).size == 2 }
                    val second = prefs.imuStopOwner!!
                    assertNotEquals("two sessions shared one crash record", first, second)
                    assertEquals(listOf<String?>(second), disk.toList())
                    gate.countDown()
                    runBlocking { kotlinx.coroutines.withTimeout(10_000) { stale.join() } }
                    assertEquals("$order: the earlier removal wrote", listOf<String?>(second), disk.toList())
                    assertEquals("$order: newer crash record erased", second, prefs.imuStopOwner)
                } else {
                    // The newer record waits for the lock, and its ON pair waits for the record.
                    ShadowLooper.idleMainLooper(500, TimeUnit.MILLISECONDS)
                    drainWrites(client)
                    assertTrue("$order: ON left ahead of its crash record", imuWrites(writes).isEmpty())
                    assertEquals(emptyList<String?>(), disk.toList())
                    assertEquals(first, prefs.imuStopOwner)
                    assertRestartFailsClosed("restart while the earlier removal held the lock")
                    gate.countDown()
                    runBlocking { kotlinx.coroutines.withTimeout(10_000) { stale.join() } }
                    drainUntil(client, "newer session armed") { imuWrites(writes).size == 2 }
                    val second = prefs.imuStopOwner!!
                    assertNotEquals("two sessions shared one crash record", first, second)
                    assertEquals(listOf(null, second), disk.toList())
                }
                assertEquals("$order: ON queued ahead of its crash record", listOf(0), onQueuedAtRecordWrite.toList())
                assertEquals(listOf(81, 106), imuWrites(writes).map(::puffinCmdOf))
                assertEquals(imuStrap, recordedStrap(prefs))
                assertEquals(ImuPhase.RECORDING, client.imuSession.latch.phase)
                assertRestartFailsClosed("restart with the newer session recording, $order")

                // The newer session's own stop removes its own record.
                val second = prefs.imuStopOwner
                client.imuSession.beforeOwnerClearQueues = {}
                client.imuSession.beforeOwnerClear = {}
                writes.clear()
                client.imuSession.stop()
                drainWrites(client)
                commitStop(client, gatt, imuWrites(writes))
                drainUntil(client, "newer removal scheduled") { client.imuSession.ownerClear !== stale }
                awaitOwnerClear(client)
                assertEquals(second, disk[disk.size - 2])
                assertNull(disk.last())
                assertNull(prefs.imuStopOwner)
            } finally { gate.countDown() }
        }
    }

    /** Every frame still waiting in the client's own command write queue, with a BUSY retry counted. */
    private fun queuedFrames(client: WhoopBleClient): List<ByteArray> =
        ((field(client, "writeQueue") as java.util.Queue<*>).toList() + field(client, "pendingRetry"))
            .filterNotNull().map { field(it, "frame") as ByteArray }
    /** Lets the looper run, then looks for an IMU command in the real write queue and at GATT. */
    private fun assertNoImuCommandQueuedOrSent(client: WhoopBleClient, writes: List<ByteArray>, why: String) {
        ShadowLooper.idleMainLooper(500, TimeUnit.MILLISECONDS)
        ShadowLooper.runUiThreadTasks()
        assertEquals("$why: IMU command in the write queue", emptyList<Int>(), imuWrites(queuedFrames(client)).map(::puffinCmdOf))
        drainWrites(client)
        assertEquals("$why: IMU command at GATT", emptyList<Int>(), imuWrites(writes).map(::puffinCmdOf))
    }
    private class Hold {
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        fun park() { entered.countDown(); gate.await(10, TimeUnit.SECONDS) }
    }

    /**
     * Stage 4E. The removal's read and its write are one step under the lock: held after it has read its own
     * record, it keeps a newer session's save out, and that session's ON pair waits for the save to return.
     */
    @Test fun removalHeldAfterReadingItsOwnRecordKeepsANewerSaveOutAndNoOnIsQueuedUntilThatSaveReturns() {
        val writes: MutableList<ByteArray> = java.util.concurrent.CopyOnWriteArrayList()
        val (client, gatt) = imuClient(writes)
        val prefs = PuffinExperiment.from(RuntimeEnvironment.getApplication())
        val (_, off) = nativeStartThenStop(client, writes)
        val first = prefs.imuStopOwner!!
        val disk = java.util.concurrent.CopyOnWriteArrayList<String?>()
        val sampled = java.util.concurrent.CopyOnWriteArrayList<String?>()
        val afterRead = Hold()
        val beforeSaveWrites = Hold()
        val beforeSaveReturns = Hold()
        client.imuSession.readOwner = { prefs.imuStopOwner.also { sampled += it; afterRead.park() } }
        client.imuSession.persistOwner = { owner ->
            if (owner != null) beforeSaveWrites.park()
            disk += owner
            prefs.persistImuOwner(owner).also { if (owner != null) beforeSaveReturns.park() }
        }
        try {
            commitStop(client, gatt, off)
            drainUntil(client, "removal read its record") { afterRead.entered.count == 0L }
            val stale = client.imuSession.ownerClear!!
            assertEquals(listOf<String?>(first), sampled.toList())
            awaitSealed(client)
            writes.clear()
            // GATT is busy, so a command that is queued stays in the client's write queue to be seen there.
            setField(client, "cccdInFlight", true)
            client.imuSession.start(30)
            drainUntil(client, "newer session reached its save") { field(client.imuSession, "frames") != null }

            // The removal has read its own record and not yet written. The newer save must not get in.
            val pumped = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1500)
            while (System.nanoTime() < pumped && beforeSaveWrites.entered.count != 0L) {
                ShadowLooper.runUiThreadTasks()
                Thread.sleep(10)
            }
            assertEquals("newer save ran between the removal's read and its write", 1L, beforeSaveWrites.entered.count)
            assertEquals(emptyList<String?>(), disk.toList())
            assertEquals(first, prefs.imuStopOwner)
            assertNoImuCommandQueuedOrSent(client, writes, "removal held after its read")
            assertRestartFailsClosed("restart while the removal was held after its read")

            // The removal writes, then the newer save takes the lock and is held before it writes.
            afterRead.gate.countDown()
            runBlocking { kotlinx.coroutines.withTimeout(10_000) { stale.join() } }
            drainUntil(client, "newer save took the lock") { beforeSaveWrites.entered.count == 0L }
            assertEquals(listOf<String?>(null), disk.toList())
            assertNull(prefs.imuStopOwner)
            assertNoImuCommandQueuedOrSent(client, writes, "newer save held before its write")
            // No record and no ON: a process started here has nothing to stop.
            newConnectedMgClient(mutableListOf()).first.let {
                assertEquals(ImuPhase.IDLE, it.imuSession.latch.phase)
                assertNull(lease(it).owner)
            }

            // The record is on disk and the save has not returned.
            beforeSaveWrites.gate.countDown()
            drainUntil(client, "newer record written") { beforeSaveReturns.entered.count == 0L }
            val second = prefs.imuStopOwner!!
            assertNotEquals("two sessions shared one crash record", first, second)
            assertEquals(listOf(null, second), disk.toList())
            assertNoImuCommandQueuedOrSent(client, writes, "newer save written and not yet returned")
            assertRestartFailsClosed("restart with the newer record written and its save not yet returned")

            // The save returns. The ON pair is queued behind the busy GATT, then sent.
            beforeSaveReturns.gate.countDown()
            drainUntil(client, "newer ON pair queued") { imuWrites(queuedFrames(client)).size == 2 }
            assertEquals(listOf(81, 106), imuWrites(queuedFrames(client)).map(::puffinCmdOf))
            assertTrue("ON reached GATT past the busy slot", imuWrites(writes).isEmpty())
            setField(client, "cccdInFlight", false)
            drainUntil(client, "newer session armed") { imuWrites(writes).size == 2 }
            assertEquals(listOf(81, 106), imuWrites(writes).map(::puffinCmdOf))
            assertEquals(ImuPhase.RECORDING, client.imuSession.latch.phase)
            assertEquals(listOf<String?>(first), sampled.toList())
            assertEquals(listOf(null, second), disk.toList())
            assertEquals("newer crash record erased", second, prefs.imuStopOwner)
            assertEquals(imuStrap, recordedStrap(prefs))
            assertRestartFailsClosed("restart with the newer session recording")
        } finally {
            listOf(afterRead, beforeSaveWrites, beforeSaveReturns).forEach { it.gate.countDown() }
        }
    }

    /** Stage 4D. After a stop commits, a live IMU buffer is the idle-lease guard's business and no one else's. */
    @Test fun unexpectedImuPacketAfterACommittedStopAsksForFailSafeOffOnlyWhileTheLeaseIsIdle() {
        // Idle lease, with the committed stop's removal still holding the lock.
        run {
            val writes = mutableListOf<ByteArray>()
            val (client, gatt) = imuClient(writes)
            val prefs = PuffinExperiment.from(RuntimeEnvironment.getApplication())
            val (_, off) = nativeStartThenStop(client, writes)
            val record = prefs.imuStopOwner
            val entered = CountDownLatch(1)
            val gate = CountDownLatch(1)
            client.imuSession.beforeOwnerClear = { entered.countDown(); gate.await(10, TimeUnit.SECONDS) }
            try {
                commitStop(client, gatt, off)
                drainUntil(client, "removal reached its hold") { entered.count == 0L }
                writes.clear()
                deliverWhoop5Response(client, gatt, imuPacket(1_800_000_050L))
                drainWrites(client)
                assertUnaskedStop(client, writes)
                writes.clear()
                deliverWhoop5Response(client, gatt, imuPacket(1_800_000_051L))
                drainWrites(client)
                assertTrue("a second packet duplicated the pending OFF pair", imuWrites(writes).isEmpty())
                assertEquals(ImuPhase.IDLE, client.imuSession.latch.phase)
                assertNull(lease(client).owner)
                assertEquals(record, prefs.imuStopOwner)
                assertRestartFailsClosed("kill before the removal wrote")
            } finally { gate.countDown() }
            awaitOwnerClear(client)
            assertNull(prefs.imuStopOwner)
        }
        // Any lease holder: the same buffer asks for nothing.
        for (holder in CaptureTransferLease.Owner.entries) {
            val writes = mutableListOf<ByteArray>()
            val (client, gatt) = imuClient(writes)
            val prefs = PuffinExperiment.from(RuntimeEnvironment.getApplication())
            val (_, off) = nativeStartThenStop(client, writes)
            commitStop(client, gatt, off)
            awaitOwnerClear(client)
            assertNull(prefs.imuStopOwner)
            awaitSealed(client)
            writes.clear()
            when (holder) {
                CaptureTransferLease.Owner.HISTORY -> call(client, "beginBackfill")
                CaptureTransferLease.Owner.IMU_SESSION -> {
                    client.imuSession.start(30)
                    drainUntil(client, "newer session armed") { imuWrites(writes).size == 2 }
                }
                else -> startEcgProbe(client)
            }
            assertEquals(holder, lease(client).owner)
            deliverWhoop5Response(client, gatt, imuPacket(1_800_000_050L))
            ShadowLooper.idleMainLooper(2100, TimeUnit.MILLISECONDS)
            drainWrites(client)
            assertTrue("fail-safe OFF sent under $holder: ${writes.map(::puffinCmdOf)}", orphanOff(writes).isEmpty())
            assertEquals(holder, lease(client).owner)
        }
    }

    /** Stage 4D. A record written before records carried a session id is a bare strap key. */
    @Test fun bareStrapCrashRecordFromAnEarlierBuildRecoversStopPendingAndItsOwnStopRemovesIt() {
        assertEquals(imuStrap, ImuSessionController.strapOf(imuStrap))
        assertEquals("a#b", ImuSessionController.strapOf("a#b"))
        assertEquals("a#b", ImuSessionController.strapOf("a#b#${java.util.UUID.randomUUID()}"))
        val ctx = RuntimeEnvironment.getApplication()
        imuClient(mutableListOf())
        val prefs = PuffinExperiment.from(ctx)
        assertTrue(prefs.persistImuOwner(imuStrap))
        assertRestartFailsClosed("restart on a bare strap record")
        val writes = mutableListOf<ByteArray>()
        val (client, gatt) = newConnectedMgClient(writes)
        client.assembly.probes.ecgCaptureStopLatch = EcgCaptureStopLatch(EcgCaptureStopLatch.InMemoryBacking())
        client.historyOffloadLedger = InMemoryHistoryOffloadLedger()
        setField(client, "connectHandshakeDone", true)
        assertEquals(ImuPhase.STOP_PENDING, client.imuSession.latch.phase)
        client.imuSession.stop()
        drainWrites(client)
        val off = imuWrites(writes)
        assertEquals(listOf(82, 106), off.map(::puffinCmdOf))
        commitStop(client, gatt, off)
        awaitOwnerClear(client)
        assertNull(prefs.imuStopOwner)
    }

    /** Stage 4C case 4. */
    @Test fun cleanStopErasesTheCrashRecordOnceAfterItsCommitAndARestartIsIdle() {
        val writes = mutableListOf<ByteArray>()
        val (client, gatt) = imuClient(writes)
        val prefs = PuffinExperiment.from(RuntimeEnvironment.getApplication())
        val (_, off) = nativeStartThenStop(client, writes)
        val record = prefs.imuStopOwner
        assertEquals(imuStrap, recordedStrap(prefs))
        val disk = recordOwnerWrites(client, prefs)
        val atErase = java.util.concurrent.atomic.AtomicReference<List<Any?>>()
        client.imuSession.beforeOwnerClear = {
            atErase.set(listOf(client.imuSession.latch.phase, lease(client).owner, prefs.imuStopOwner))
        }
        off.forEach { ack(client, gatt, it) }
        ShadowLooper.idleMainLooper(1500, TimeUnit.MILLISECONDS)
        assertEquals(ImuPhase.STOP_PENDING, client.imuSession.latch.phase)
        assertEquals("the record was written inside the quiet window", emptyList<String?>(), disk.toList())
        ShadowLooper.idleMainLooper(1000, TimeUnit.MILLISECONDS)
        drainUntil(client, "IMU stop committed") { !client.imuSession.blocks }
        assertEquals("Stop confirmed", client.imuSession.state.value.note)
        awaitOwnerClear(client)
        assertEquals("the erase ran ahead of the commit", listOf(ImuPhase.IDLE, null, record), atErase.get())
        assertEquals(listOf<String?>(null), disk.toList())
        assertNull(prefs.imuStopOwner)
        assertNull(lease(client).owner)

        val restarted = newConnectedMgClient(mutableListOf()).first
        assertEquals(ImuPhase.IDLE, restarted.imuSession.latch.phase)
        assertFalse(restarted.imuSession.state.value.pending)
        assertFalse(restarted.imuSession.blocks)
        assertNull(lease(restarted).owner)
        assertNull(restarted.imuSession.ownerToken)
    }

    @Test fun eraseThatTheDiskRefusesLeavesTheCrashRecordSoARestartFailsClosed() {
        val writes = mutableListOf<ByteArray>()
        val (client, gatt) = imuClient(writes)
        val prefs = PuffinExperiment.from(RuntimeEnvironment.getApplication())
        val (_, off) = nativeStartThenStop(client, writes)
        val refused = java.util.concurrent.atomic.AtomicInteger()
        client.imuSession.persistOwner = { refused.incrementAndGet(); false }
        off.forEach { ack(client, gatt, it) }
        ShadowLooper.idleMainLooper(2500, TimeUnit.MILLISECONDS)
        drainUntil(client, "IMU stop committed") { !client.imuSession.blocks }
        awaitOwnerClear(client)
        ShadowLooper.idleMainLooper(60, TimeUnit.SECONDS)
        assertEquals("the refused erase was retried without bound", 1, refused.get())
        assertEquals(imuStrap, recordedStrap(prefs))
        assertRestartFailsClosed("restart after a refused erase")
    }

    @Test fun queuedOffWritesOfAnExpiredStopAttemptAreDroppedWhenARetrySupersedesThem() {
        val writes = mutableListOf<ByteArray>()
        val (client, _) = imuClient(writes)
        client.imuSession.start(30)
        drainUntil(client, "IMU arm reached GATT") { imuWrites(writes).size == 2 }
        writes.clear()
        // A GATT backlog keeps the first attempt's OFF pair queued past its bounded wait.
        setField(client, "cccdInFlight", true)
        client.imuSession.stop()
        ShadowLooper.idleMainLooper(ImuSessionController.STOP_WAIT_MS + 500, TimeUnit.MILLISECONDS)
        assertEquals("Stop not confirmed · tap Stop to retry", client.imuSession.state.value.note)
        client.imuSession.stop()
        val queued = (field(client, "writeQueue") as java.util.Queue<*>).map { field(it!!, "frame") as ByteArray }
        assertEquals(listOf(82, 106, 82, 106), queued.map(::puffinCmdOf))
        setField(client, "cccdInFlight", false)
        drainWrites(client)
        val sent = imuWrites(writes)
        assertEquals("an expired attempt's OFF reached GATT beside its retry", 2, sent.size)
        assertEquals(queued.takeLast(2).map(::puffinSeqOf), sent.map(::puffinSeqOf))
        assertEquals(CaptureTransferLease.Owner.IMU_SESSION, lease(client).owner)
    }

    @Test fun secondRetriedAgainstASaturatedWriterCountsOnceInReceivedDroppedAndLiveHz() {
        val writes = mutableListOf<ByteArray>()
        val (client, gatt) = imuClient(writes)
        client.imuSession.start(30)
        drainUntil(client, "IMU arm reached GATT") { imuWrites(writes).size == 2 }
        val pipe = field(client.imuSession, "frames")
        setField(client.imuSession, "frames", kotlinx.coroutines.channels.Channel<Any>(1).also { it.trySend(Unit) })
        repeat(5) { deliverWhoop5Response(client, gatt, imuPacket(1_800_000_000L)) }
        // With room again, the same second is written from its next retransmit and is still one second.
        setField(client.imuSession, "frames", pipe)
        repeat(2) { deliverWhoop5Response(client, gatt, imuPacket(1_800_000_000L)) }
        ShadowLooper.idleMainLooper(1100, TimeUnit.MILLISECONDS)
        client.imuSession.state.value.let {
            assertEquals("a retried second was counted as new frames", 1, it.received)
            assertEquals(1, it.dropped)
            assertEquals("a retried second inflated live Hz", listOf(100), it.reading.rates)
        }
        assertEquals(setOf(1_800_000_000L), field(client.imuSession, "queued"))
    }

    private fun orphanOff(writes: List<ByteArray>) = writes.filter { puffinCmdOf(it) == 82 || (puffinCmdOf(it) == 106 && it[12].toInt() == 0) }

    /** The end of a real 5/MG connect, from the found services to the last command. */
    private fun finishConnect(client: WhoopBleClient, link: BluetoothGatt) {
        val callback = field(client, "gattCallback") as android.bluetooth.BluetoothGattCallback
        val channel = BluetoothGattCharacteristic(SyntheticStrap.WHOOP5_RESPONSE_CHAR, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)
        val descriptor = BluetoothGattDescriptor(UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"), 0)
        channel.addDescriptor(descriptor)
        val cmd = BluetoothGattCharacteristic(WhoopBleClient.WHOOP5_CMD_WRITE_CHAR, BluetoothGattCharacteristic.PROPERTY_WRITE, 0)
        val service = android.bluetooth.BluetoothGattService(WhoopBleClient.WHOOP5_SERVICE, 0)
        service.addCharacteristic(cmd)
        service.addCharacteristic(channel)
        org.robolectric.Shadows.shadowOf(link).addDiscoverableService(service)
        org.robolectric.Shadows.shadowOf(link.device).setBondState(android.bluetooth.BluetoothDevice.BOND_BONDED)
        link.discoverServices()
        BleTestAccess.invokeMethod(client, "kickServiceDiscovery", arrayOf(BluetoothGatt::class.java, Int::class.java, String::class.java),
            link, field(client, "connectGeneration"), "fixture discovery")
        callback.onServicesDiscovered(link, BluetoothGatt.GATT_SUCCESS)
        callback.onCharacteristicWrite(link, cmd, BluetoothGatt.GATT_SUCCESS)
        ShadowLooper.idleMainLooper()
        callback.onDescriptorWrite(link, descriptor, BluetoothGatt.GATT_SUCCESS)
        drainWrites(client)
        assertTrue(field(client, "connectHandshakeDone") as Boolean)
    }

    /** strap-84b. The case that matters most: no strap has ever been asked to stop a recording that it does not make. */
    @Test fun aCleanConnectAndACleanSyncSendNothingAboutRawData() {
        PuffinExperiment.from(RuntimeEnvironment.getApplication()).persistImuOwner(null)
        val writes = mutableListOf<ByteArray>()
        val (client, link) = newConnectedMgClient(writes, deviceId = "whoop-5AM000123", mgAttested = false, memoryHistory = true)
        client.historyOffloadLedger = InMemoryHistoryOffloadLedger()
        client.imuSession.linkChanged(true)
        finishConnect(client, link)
        ShadowLooper.idleMainLooper(30, TimeUnit.SECONDS)
        drainWrites(client)
        assertTrue("sent ${imuWrites(writes).map(::puffinCmdOf)}", imuWrites(writes).isEmpty())
        val unasked = client.imuSession.unasked
        unasked.record(nowSec() + 30, raw = false)
        unasked.syncOver(complete = true)
        ShadowLooper.idleMainLooper(30, TimeUnit.SECONDS)
        drainWrites(client)
        assertTrue(imuWrites(writes).isEmpty())
        assertFalse(unasked.goesOn.value)
    }

    @Test
    fun rawSyncUsesInjectedWallTimeForFutureSkewAndCaptureEnd() {
        var saved: String? = null
        var wall = 1_000_000L
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob())
        val stop = UnaskedRawStop(scope, kotlinx.coroutines.Dispatchers.Unconfined, { 1 }, { true }, { false },
            RawRecordingWorld(load = { saved }, save = { saved = it }), nowSec = { wall }, send = { _, _, _, _ -> false })
        try {
            stop.captureEnded()
            assertEquals(wall, RawRecordingNote.parse(saved)!!.endSec)
            val raw = HistoryObservation("strap", 5, TimeEvidence.Known(wall + 60), wall * 1000, true)
            stop.observe(raw, "strap", 5)
            stop.observe(raw.copy(time = TimeEvidence.Unknown), "strap", 5)
            stop.observe(raw.copy(source = "other"), "strap", 5)
            stop.syncOver(true, "strap")
            assertFalse("history alone cannot command a stop", stop.goesOn.value)
            stop.record(wall + 3601, raw = true)
            stop.syncOver(true)
            assertFalse(stop.goesOn.value)
            wall++
            stop.record(wall + 3600, raw = true)
            stop.syncOver(true)
            assertEquals(wall + 3600, RawRecordingNote.parse(saved)!!.rawSec)
            assertTrue(stop.goesOn.value)
        } finally {
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }

    @Test
    fun leaseSurvivesRestartUntilTheOwningStrapConfirmsRestoration() {
        val lent = StrapSettingState(said = false).lentToBroadcast("strap").heard(true, 1, "strap")
        val back = StrapSettingState.parse(lent.stored())!!.givenBack("strap")
        assertEquals(false, back.wish)
        assertTrue(back.heard(false, 2, "other").lent)
        assertTrue(back.heard(true, 2, "strap").lent)
        assertFalse(back.heard(false, 2, "strap").lent)
        assertFalse(back.chosenByUser(true).ownsLease("strap"))
        val unknown = StrapSettingState().lentToBroadcast("strap").givenBack("strap")
        assertTrue(unknown.lent)
        assertEquals(null, unknown.wish)
    }

    private fun nowSec() = System.currentTimeMillis() / 1000L

    /** The stop commands that went out since the last call. */
    private fun rawStops(client: WhoopBleClient, writes: MutableList<ByteArray>): List<ByteArray> {
        ShadowLooper.idleMainLooper()
        drainWrites(client)
        return imuWrites(writes).also { writes.clear() }
    }

    @Test fun onlyARawRecordFromAfterTheLastCaptureLeadsToAStop() {
        val writes = mutableListOf<ByteArray>()
        val (client, _) = imuClient(writes)
        val unasked = client.imuSession.unasked
        unasked.captureEnded()
        unasked.record(nowSec() - 3_600, raw = true)
        unasked.syncOver(complete = true)
        assertTrue("a record of a capture that ended", rawStops(client, writes).isEmpty())
        assertFalse(unasked.goesOn.value)

        unasked.record(nowSec() + 60, raw = true)
        unasked.syncOver(complete = false)
        val off = rawStops(client, writes)
        assertEquals(listOf(82, 106), off.map(::puffinCmdOf))
        assertArrayEquals(byteArrayOf(1), off[0].copyOfRange(11, 12))
        assertArrayEquals(byteArrayOf(1, 0), off[1].copyOfRange(11, 13))
        assertTrue(unasked.goesOn.value)
        assertFalse("the stop holds the sync back", client.imuSession.blocks)
        assertNull(lease(client).owner)
    }

    @Test fun aStrapThatGoesOnIsAskedAtEachConnectAndAfterEachSyncUntilOneBringsNoNewRecord() {
        val writes = mutableListOf<ByteArray>()
        val (client, gatt) = imuClient(writes)
        val unasked = client.imuSession.unasked
        fun refuses(off: List<ByteArray>) {
            off.forEach { deliverWhoop5Response(client, gatt, buildWhoop5CommandResponse(puffinCmdOf(it), 0, echoedSeq = puffinSeqOf(it))) }
            ShadowLooper.idleMainLooper(11, TimeUnit.SECONDS)
        }
        deliverWhoop5Response(client, gatt, imuPacket(nowSec()))
        var off = rawStops(client, writes)
        assertEquals("a raw packet on the link", listOf(82, 106), off.map(::puffinCmdOf))
        refuses(off)
        assertTrue(unasked.goesOn.value)
        deliverWhoop5Response(client, gatt, imuPacket(nowSec() + 1))
        assertTrue("one stop for each link, and not for each packet", rawStops(client, writes).isEmpty())

        unasked.connected()
        off = rawStops(client, writes)
        assertEquals("the next connect", listOf(82, 106), off.map(::puffinCmdOf))
        refuses(off)
        unasked.record(nowSec() + 60, raw = true)
        unasked.syncOver(complete = true)
        off = rawStops(client, writes)
        assertEquals("a sync with new raw records", listOf(82, 106), off.map(::puffinCmdOf))
        refuses(off)

        unasked.record(nowSec() - 60, raw = false)
        unasked.syncOver(complete = true)
        assertTrue("a sync that did not come past the last raw record shows nothing", unasked.goesOn.value)
        unasked.record(nowSec() + 120, raw = false)
        unasked.syncOver(complete = true)
        assertFalse("no new one, and the line still stands", unasked.goesOn.value)
        unasked.connected()
        assertTrue(rawStops(client, writes).isEmpty())
    }

    @Test fun aSyncTellsOfEachWholeRecordWithItsOwnTime() = runBlocking {
        val seen = mutableListOf<Pair<Long, Boolean>>()
        val raw = sealWhoop5Frame(ByteArray(1232).also {
            it[0] = 47; it[1] = 21; it[2] = 0x80.toByte()
            for (i in 0..3) it[7 + i] = (1_760_000_012L shr (8 * i)).toByte()
        })
        val broken = raw.copyOf().also { it[60] = (it[60].toInt() xor 0x55).toByte() }
        val bf = syncOf(HistoryCoreStandIn(), recordSeen = { sec, isRaw -> seen += sec to isRaw })
        val frames = receiptChunkFrames()
        listOf(frames[0], frames[1], raw, broken, frames[2]).forEach { bf.give(it) }
        assertEquals(listOf(1_760_000_010L to false, 1_760_000_012L to true, 1_760_000_016L to false), seen)
    }

    @Test fun aCaptureTheUserStartedIsNotStoppedAndItsOwnRefusedStopIsAskedAgain() {
        val writes = mutableListOf<ByteArray>()
        val (client, gatt) = imuClient(writes)
        client.imuSession.start(30)
        drainUntil(client, "IMU arm reached GATT") { imuWrites(writes).size == 2 }
        writes.clear()
        deliverWhoop5Response(client, gatt, imuPacket(nowSec()))
        client.imuSession.unasked.connected()
        client.imuSession.unasked.record(nowSec() + 60, raw = true)
        client.imuSession.unasked.syncOver(complete = true)
        assertTrue("the user's own capture was stopped", rawStops(client, writes).isEmpty())

        client.imuSession.stop()
        drainWrites(client)
        writes.clear()
        ShadowLooper.idleMainLooper(ImuSessionController.STOP_WAIT_MS + 500, TimeUnit.MILLISECONDS)
        assertEquals("Stop not confirmed · tap Stop to retry", client.imuSession.state.value.note)
        ShadowLooper.idleMainLooper(ImuSessionController.STOP_AGAIN_MS, TimeUnit.MILLISECONDS)
        drainWrites(client)
        val again = imuWrites(writes)
        assertEquals(listOf(82, 106), again.map(::puffinCmdOf))
        again.forEach { ack(client, gatt, it) }
        ShadowLooper.idleMainLooper(2500, TimeUnit.MILLISECONDS)
        drainUntil(client, "IMU stop committed") { !client.imuSession.blocks }
    }

    @Test fun crcBadOrUnshapedType43And51AndCorruptedR17NeverTriggerOrphanFailSafeOff() {
        val writes = mutableListOf<ByteArray>()
        val (client, gatt) = imuClient(writes)
        fun crcBad(frame: ByteArray) = frame.copyOf().also { it[40] = (it[40].toInt() xor 0x55).toByte() }
        val unshaped = sealWhoop5Frame(ByteArray(1232).also { it[0] = 51 })
        val impostors = listOf(43, 51).map { type -> crcBad(imuPacket(1_800_000_000L).also { it[8] = type.toByte() }) } +
            listOf(unshaped, unshaped.copyOf().also { it[8] = 43 }, crcBad(buildWhoop5R17Frame()), buildWhoop5R17Frame())
        assertFalse(Framing.parseFrame(impostors[1], DeviceFamily.WHOOP5).ok)
        for (frame in impostors) deliverWhoop5Response(client, gatt, frame)
        drainWrites(client)
        assertTrue("fail-safe OFF sent on unverified evidence: ${writes.map(::puffinCmdOf)}", orphanOff(writes).isEmpty())
        assertTrue((field(client, "writeQueue") as java.util.Queue<*>).isEmpty())
        // A valid buffer that no capture asked for is a recording that goes on, and it is stopped without a lease.
        val orphan = imuPacket(1_800_000_001L)
        assertTrue(Framing.parseFrame(orphan, DeviceFamily.WHOOP5).ok)
        deliverWhoop5Response(client, gatt, orphan)
        drainWrites(client)
        assertEquals(listOf(82, 106), orphanOff(writes).map(::puffinCmdOf))
        assertNull(lease(client).owner)
    }

    @Test fun orphanFailSafeOffIsRefusedAtAdmissionAndDroppedAtQueueDrainWhileEcgOrHistoryHoldsTheLease() {
        fun acquire(client: WhoopBleClient, rival: CaptureTransferLease.Owner) {
            if (rival == CaptureTransferLease.Owner.HISTORY) call(client, "beginBackfill") else startEcgProbe(client)
            assertEquals(rival, lease(client).owner)
        }
        for (rival in CaptureTransferLease.Owner.entries - CaptureTransferLease.Owner.IMU_SESSION) {
            // Admission: the rival already holds the lease when valid orphan evidence arrives.
            var writes = mutableListOf<ByteArray>()
            var (client, gatt) = imuClient(writes)
            try {
                setField(client, "cccdInFlight", true)
                acquire(client, rival)
                val before = (field(client, "writeQueue") as java.util.Queue<*>).size
                deliverWhoop5Response(client, gatt, imuPacket(1_800_000_000L))
                assertEquals("fail-safe OFF admitted under $rival", before, (field(client, "writeQueue") as java.util.Queue<*>).size)
                setField(client, "cccdInFlight", false)
                ShadowLooper.idleMainLooper(2100, TimeUnit.MILLISECONDS)
                drainWrites(client)
                assertTrue("fail-safe OFF reached GATT under $rival", orphanOff(writes).isEmpty())
                assertEquals(rival, lease(client).owner)
            } finally {
                retireTestClient(client)
            }

            // One that was queued before the rival acquires does not leave the queue under it.
            writes = mutableListOf()
            imuClient(writes).let { client = it.first; gatt = it.second }
            try {
                setField(client, "cccdInFlight", true)
                deliverWhoop5Response(client, gatt, imuPacket(1_800_000_000L))
                acquire(client, rival)
                setField(client, "cccdInFlight", false)
                ShadowLooper.idleMainLooper(2100, TimeUnit.MILLISECONDS)
                drainWrites(client)
                assertTrue("queued fail-safe OFF dispatched under $rival: ${writes.map(::puffinCmdOf)}", orphanOff(writes).isEmpty())
                assertEquals(rival, lease(client).owner)
                val rivalOpcode = if (rival == CaptureTransferLease.Owner.HISTORY) CommandNumber.SEND_HISTORICAL_DATA.rawValue else 124
                assertTrue("$rival lost its own writes", writes.map(::puffinCmdOf).contains(rivalOpcode))
            } finally {
                retireTestClient(client)
            }
        }
        // An interrupted history attempt that has released the lease still refuses admission.
        val writes = mutableListOf<ByteArray>()
        val (client, gatt) = imuClient(writes)
        setField(client, "linkHasUnsettledHistoryAttempt", true)
        deliverWhoop5Response(client, gatt, imuPacket(1_800_000_000L))
        drainWrites(client)
        assertTrue(orphanOff(writes).isEmpty())
    }

    private fun donation(): String {
        com.noop.ui.RawDonationRecorder.open("running", listOf(com.noop.ui.RawDonationRecorder.Window(0.0, 600.0)))
        return com.noop.ui.RawDonationRecorder.activeId!!
    }

    @Test fun workoutEndBeforeItsQueuedLegacyStartDrainsWritesNothingAndLeavesNoOwner() {
        val writes = mutableListOf<ByteArray>()
        val (client, _) = imuClient(writes)
        donation()
        // The workout timer calls from Dispatchers.Default and waits for the BLE looper to decide.
        val worker = thread { com.noop.ui.RawDonationRecorder.tick(1.0, client, true) }
        worker.join(300)
        assertTrue("legacy start decided off the BLE looper", worker.isAlive)
        com.noop.ui.RawDonationRecorder.finish(RuntimeEnvironment.getApplication(), client, "whoop5", null)
        assertNull(com.noop.ui.RawDonationRecorder.activeId)
        val deadline = System.nanoTime() + hangGuardNs
        while (worker.isAlive && System.nanoTime() < deadline) { ShadowLooper.runUiThreadTasks(); worker.join(20) }
        assertFalse(worker.isAlive)
        ShadowLooper.idleMainLooper(3000, TimeUnit.MILLISECONDS)
        drainWrites(client)
        assertTrue("a start for an ended workout wrote ${imuWrites(writes).map(::puffinCmdOf)}", imuWrites(writes).isEmpty())
        assertNull("an ended workout's start took the lease", lease(client).owner)
        assertFalse(client.imuSession.blocks)
        assertNull(client.imuSession.ownerToken)
        assertFalse(client.groundTruthImuStatus.value.requested)
        assertEquals(false, field(com.noop.ui.RawDonationRecorder, "armed"))
        // Nothing is left fencing the next capture.
        startEcgProbe(client)
        assertTrue(client.ecgMayBeRunning)
    }

    @Test fun workoutEndOrDiscardStopsALegacyStartTheTimerThreadHasNotYetSeenSucceed() {
        for (ending in listOf("finish", "discard")) {
            val writes = mutableListOf<ByteArray>()
            val (client, gatt) = imuClient(writes)
            val id = donation()
            // The start ran on the BLE looper; the timer thread has not yet recorded that it did.
            assertTrue(client.startGroundTruthImuCapture(id) { com.noop.ui.RawDonationRecorder.activeId == id })
            assertEquals(false, field(com.noop.ui.RawDonationRecorder, "armed"))
            drainWrites(client)
            assertEquals(CaptureTransferLease.Owner.IMU_SESSION, lease(client).owner)
            writes.clear()
            if (ending == "finish") com.noop.ui.RawDonationRecorder.finish(RuntimeEnvironment.getApplication(), client, "whoop5", null)
            else com.noop.ui.RawDonationRecorder.discard(client)
            drainWrites(client)
            val off = imuWrites(writes)
            assertEquals("$ending left the legacy owner running", listOf(82, 106), off.map(::puffinCmdOf))
            assertEquals(listOf(1, 1, 0), listOf(off[0][11], off[1][11], off[1][12]).map { it.toInt() })
            off.forEach { ack(client, gatt, it) }
            ShadowLooper.idleMainLooper(2500, TimeUnit.MILLISECONDS)
            drainUntil(client, "legacy IMU stop verified") { !client.imuSession.blocks }
            assertNull(lease(client).owner)
        }
    }

    @Test fun stopTapsJoinTheAttemptInFlightAndARetryKeepsPartialOffEvidence() {
        val writes = mutableListOf<ByteArray>()
        val (client, gatt) = imuClient(writes)
        val (_, off) = nativeStartThenStop(client, writes)
        PuffinExperiment.from(RuntimeEnvironment.getApplication()).imuEnabled = false
        repeat(4) { client.imuSession.stop() }
        drainWrites(client)
        assertEquals("repeated Stop taps queued more OFF pairs", 2, imuWrites(writes).size)
        ack(client, gatt, off[0])
        // The attempt settles after its bounded wait and says so. Stop stays reachable after opt-out.
        ShadowLooper.idleMainLooper(ImuSessionController.STOP_WAIT_MS + 500, TimeUnit.MILLISECONDS)
        assertEquals("Stop not confirmed · tap Stop to retry", client.imuSession.state.value.note)
        assertTrue(client.imuSession.state.value.pending)
        assertEquals(CaptureTransferLease.Owner.IMU_SESSION, lease(client).owner)
        writes.clear()
        client.imuSession.stop()
        drainWrites(client)
        val retry = imuWrites(writes)
        assertEquals("the retry owes only the unconfirmed opcode", listOf(106), retry.map(::puffinCmdOf))
        assertTrue(puffinSeqOf(retry.single()) != puffinSeqOf(off[1]))
        // The late reply to the first attempt's accepted write still counts with the reply already held.
        ack(client, gatt, off[1])
        ShadowLooper.idleMainLooper(2500, TimeUnit.MILLISECONDS)
        drainUntil(client, "IMU stop receipt persisted") { !client.imuSession.blocks }

        // A link that drops under a pending stop is reported, and so is its return.
        PuffinExperiment.from(RuntimeEnvironment.getApplication()).imuEnabled = true
        nativeStartThenStop(client, writes)
        val callback = field(client, "gattCallback") as android.bluetooth.BluetoothGattCallback
        callback.onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_DISCONNECTED)
        ShadowLooper.idleMainLooper(500, TimeUnit.MILLISECONDS)
        assertEquals("Reconnect recording strap to stop", client.imuSession.state.value.note)
        assertTrue(client.imuSession.state.value.pending)
        client.imuSession.linkChanged(up = true)
        assertEquals("Strap reconnected · tap Stop to confirm", client.imuSession.state.value.note)
        assertEquals(CaptureTransferLease.Owner.IMU_SESSION, lease(client).owner)
    }

    @Test fun retransmittedSecondCountsOnceAndStopClearsLiveFiguresAndRestoresGattPriority() {
        val writes = mutableListOf<ByteArray>()
        val (client, gatt) = imuClient(writes)
        val ops = field(client, "gattOps") as CapturingGattOps
        client.imuSession.start(30)
        drainUntil(client, "IMU arm reached GATT") { imuWrites(writes).size == 2 }
        assertEquals(listOf(BluetoothGatt.CONNECTION_PRIORITY_HIGH), ops.priorities)
        repeat(2) { deliverWhoop5Response(client, gatt, imuPacket(1_800_000_000L)) }
        ShadowLooper.idleMainLooper(1100, TimeUnit.MILLISECONDS)
        client.imuSession.state.value.let {
            assertEquals("a replayed second was counted as new samples", listOf(100), it.reading.rates)
            assertEquals(1, it.received)
        }
        deliverWhoop5Response(client, gatt, imuPacket(1_800_000_001L))
        client.imuSession.stop()
        client.imuSession.state.value.let {
            assertEquals(2, it.received)
            assertEquals(ImuReading.NONE, it.reading)
            assertTrue(it.pending)
        }
        assertEquals(listOf(BluetoothGatt.CONNECTION_PRIORITY_HIGH, BluetoothGatt.CONNECTION_PRIORITY_BALANCED), ops.priorities)
        drainWrites(client)
        imuWrites(writes).takeLast(2).forEach { ack(client, gatt, it) }
        ShadowLooper.idleMainLooper(2500, TimeUnit.MILLISECONDS)
        drainUntil(client, "IMU stop receipt persisted") { !client.imuSession.blocks }
        assertEquals(ImuReading.NONE, client.imuSession.state.value.reading)
        assertEquals(BluetoothGatt.CONNECTION_PRIORITY_BALANCED, ops.priorities.last())
    }

    /** strap-125b, strap-51: only a frame of history says that a sync goes on, and only a record says that something was read. */
    @Test
    fun whatAlsoComesLiveDoesNotKeepASyncGoing() {
        NoopPrefs.of(RuntimeEnvironment.getApplication()).edit().clear().commit()
        val writes = mutableListOf<ByteArray>()
        val (client, gatt) = newConnectedMgClient(writes)
        client.historyOffloadLedger = InMemoryHistoryOffloadLedger()
        setField(client, "connectHandshakeDone", true)
        BleTestAccess.invokeMethod(client, "beginBackfill", emptyArray())
        ShadowLooper.idleMainLooper(2100, TimeUnit.MILLISECONDS)
        drainWrites(client)
        val history = client.assembly.history
        fun counted(frame: ByteArray): Pair<Int, Int> {
            val frames = history.offloadFramesThisSession
            val records = history.recordFramesThisSession
            deliverWhoop5Data(client, gatt, frame)
            return history.offloadFramesThisSession - frames to history.recordFramesThisSession - records
        }
        assertEquals("a START", 1 to 0, counted(SyntheticStrapHistory.buildMetadataFrame(
            MetadataType.HISTORY_START, 1, 1_760_000_000L, ByteArray(8))))
        assertEquals("an event", 0 to 0, counted(SyntheticStrap.sealInner(byteArrayOf(48, 1, 9, 0) + ByteArray(12))))
        assertEquals("the strap's own text", 0 to 0, counted(SyntheticStrap.sealInner(byteArrayOf(50, 1, 2, 0) + ByteArray(12))))
        assertEquals("a record", 1 to 1, counted(SyntheticStrapHistory.buildR18HistoricalRecord(1L, 1_760_000_001L, 61)))
    }

    private fun checkIncompleteHistory(abort: Boolean) {
        val ctx = RuntimeEnvironment.getApplication()
        NoopPrefs.of(ctx).edit().clear().commit()
        PuffinExperiment.from(ctx).ecgEnabled = true
        val writes = mutableListOf<ByteArray>()
        val (client, gatt) = newConnectedMgClient(writes)
        client.assembly.probes.ecgCaptureStopLatch = EcgCaptureStopLatch(EcgCaptureStopLatch.InMemoryBacking())
        client.historyOffloadLedger = InMemoryHistoryOffloadLedger()
        fun call(name: String) {
            BleTestAccess.invokeMethod(client, name, emptyArray())
        }
        setField(client, "connectHandshakeDone", true)
        call("beginBackfill")
        ShadowLooper.idleMainLooper(2100, TimeUnit.MILLISECONDS)
        drainWrites(client)
        assertTrue(writes.map(::puffinCmdOf).contains(CommandNumber.SEND_HISTORICAL_DATA.rawValue))
        deliverWhoop5Response(client, gatt, SyntheticStrapHistory.buildMetadataFrame(
            MetadataType.HISTORY_START, 1, 1_760_000_000L, ByteArray(8)))
        assertTrue((field(client, "offloadFramesThisSession") as Int) > 0)
        if (abort) {
            client.abortBackfill()
            drainWrites(client)
            assertTrue(writes.map(::puffinCmdOf).contains(20)) // The strap never acknowledges the abort.
        } else {
            call("onBackfillTimeout")
        }
        assertEquals(false, field(client, "backfilling"))
        drainWrites(client)
        writes.clear()
        val end = buildWhoop5HistoryEnd(17, 1_760_000_020L, 53_784)
        deliverWhoop5Response(client, gatt, buildWhoop5HistoryEnd(16, 1_760_000_020L, 53_784))
        deliverWhoop5Response(client, Shadow.newInstanceOf(BluetoothGatt::class.java), end)
        deliverWhoop5Response(client, gatt, SyntheticStrapHistory.buildMetadataFrame(
            MetadataType.HISTORY_COMPLETE, 2, 1_760_000_020L, ByteArray(8)))
        assertHistoryFencesBothEcgStarts(client, writes)
        repeat(2) { deliverWhoop5Response(client, gatt, end) }
        deliverWhoop5Response(client, gatt, SyntheticStrapHistory.buildMetadataFrame(
            MetadataType.HISTORY_COMPLETE, 2, 1_760_000_020L, ByteArray(8)))
        assertHistoryFencesBothEcgStarts(client, writes)
        reconnectMg(client, gatt, writes)
        assertEcgStarts(client, writes, nativeStart = false)
    }

    @Test
    fun p1_3_delayedStartAcksCannotSatisfyEcgStopVerification() {
        val ctx = RuntimeEnvironment.getApplication()
        NoopPrefs.of(ctx).edit().clear().commit()
        PuffinExperiment.from(ctx).ecgEnabled = true

        val writes = mutableListOf<ByteArray>()
        val dev = "synthetic-mg-p1-3"
        val (client, gatt) = newConnectedMgClient(writes, deviceId = dev, linkGen = 5)
        client.assembly.probes.ecgCaptureStopLatch = EcgCaptureStopLatch(EcgCaptureStopLatch.InMemoryBacking(), quietWindowMs = 200L)
        var fakeElapsed = 10_000L
        client.assembly.diagnostics.diagnosticElapsedClock = { fakeElapsed }

        // 1. Issue START and record outbound command sequences for 139, 125, 124.
        startEcgProbe(client)
        drainWrites(client)
        val startSeqByOp = writes
            .filter { puffinCmdOf(it) in EcgCaptureStopLatch.REQUIRED_OFF_OPCODES }
            .associate { puffinCmdOf(it) to puffinSeqOf(it) }
        assertEquals(setOf(124, 125, 139), startSeqByOp.keys)
        assertTrue(client.ecgMayBeRunning)

        // 2. Before START ACKs arrive, issue STOP (attempt 1) and record STOP command sequences.
        writes.clear()
        client.ecgStopCapture(reportsResult = false)
        drainWrites(client)
        val stop1SeqByOp = writes
            .filter { puffinCmdOf(it) in EcgCaptureStopLatch.REQUIRED_OFF_OPCODES }
            .associate { puffinCmdOf(it) to puffinSeqOf(it) }
        assertEquals(setOf(124, 125, 139), stop1SeqByOp.keys)
        assertEquals(EcgCaptureLifecycleState.STOP_PENDING, client.ecgCaptureLifecycleState.value)

        // 3. Deliver delayed START SUCCESS replies for 124/125/139 + wait full quiet window!
        for ((op, startSeq) in startSeqByOp) {
            fakeElapsed += 10L
            deliverWhoop5Response(client, gatt, buildWhoop5CommandResponse(op, status = 0x01, echoedSeq = startSeq))
        }
        fakeElapsed += 500L
        ShadowLooper.idleMainLooper(500, TimeUnit.MILLISECONDS)
        assertTrue("Delayed START SUCCESS replies must NEVER clear ecgMayBeRunning", client.ecgMayBeRunning)
        assertEquals(EcgCaptureLifecycleState.STOP_PENDING, client.ecgCaptureLifecycleState.value)

        // 4. Matched STOP 124 returns FAILURE (0x00), 125 & 139 return SUCCESS -> must stay STOP_PENDING!
        fakeElapsed += 10L
        deliverWhoop5Response(client, gatt, buildWhoop5CommandResponse(124, status = 0x00, echoedSeq = stop1SeqByOp[124]!!))
        deliverWhoop5Response(client, gatt, buildWhoop5CommandResponse(125, status = 0x01, echoedSeq = stop1SeqByOp[125]!!))
        deliverWhoop5Response(client, gatt, buildWhoop5CommandResponse(139, status = 0x01, echoedSeq = stop1SeqByOp[139]!!))
        fakeElapsed += 500L
        ShadowLooper.idleMainLooper(500, TimeUnit.MILLISECONDS)
        assertTrue("Failed OFF command must keep STOP_PENDING", client.ecgMayBeRunning)

        // 5. Issue STOP attempt 2 -> older attempt 1 SUCCESS replies must be ignored!
        writes.clear()
        client.ecgStopCapture(reportsResult = false)
        drainWrites(client)
        val stop2SeqByOp = writes
            .filter { puffinCmdOf(it) in EcgCaptureStopLatch.REQUIRED_OFF_OPCODES }
            .associate { puffinCmdOf(it) to puffinSeqOf(it) }
        for ((op, oldSeq) in stop1SeqByOp) {
            fakeElapsed += 10L
            deliverWhoop5Response(client, gatt, buildWhoop5CommandResponse(op, status = 0x01, echoedSeq = oldSeq))
        }
        fakeElapsed += 500L
        ShadowLooper.idleMainLooper(500, TimeUnit.MILLISECONDS)
        assertTrue("Older stop-attempt replies must NOT satisfy attempt 2", client.ecgMayBeRunning)

        // 6. Deliver attempt 2's exact STOP sequences with SUCCESS + wait quiet window -> IDLE!
        for ((op, curSeq) in stop2SeqByOp) {
            fakeElapsed += 10L
            deliverWhoop5Response(client, gatt, buildWhoop5CommandResponse(op, status = 0x01, echoedSeq = curSeq))
        }
        assertTrue("Still STOP_PENDING until quiet window finishes", client.ecgMayBeRunning)
        fakeElapsed += 250L
        ShadowLooper.idleMainLooper(300, TimeUnit.MILLISECONDS)
        assertFalse("Verified attempt-2 sequence-matched OFF ACKs + quiet window clears latch", client.ecgMayBeRunning)
        assertEquals(EcgCaptureLifecycleState.IDLE, client.ecgCaptureLifecycleState.value)
    }

    // -------------------------------------------------------------------------
    // P1 #4: Synchronous commit() persistence before ECG START + fresh-instance reload
    // -------------------------------------------------------------------------

    @Test
    fun p1_4_ecgStartWithholdsAllCommandsWhenSyncCommitFailsAndReloadsAcrossInstances() {
        val ctx = RuntimeEnvironment.getApplication()
        NoopPrefs.of(ctx).edit().clear().commit()
        ctx.getSharedPreferences(PuffinExperiment.PREFS, android.content.Context.MODE_PRIVATE).edit().clear().commit()
        ctx.getSharedPreferences("noopPuffinExperiments", android.content.Context.MODE_PRIVATE).edit().clear().commit()
        PuffinExperiment.from(ctx).ecgEnabled = true

        val writes = mutableListOf<ByteArray>()
        val dev = "synthetic-mg-p1-4"
        val (client, _) = newConnectedMgClient(writes, deviceId = dev)

        // 1. Failing persistence backing -> ZERO START commands leave!
        val failingBacking = EcgCaptureStopLatch.InMemoryBacking(failWrites = true)
        client.assembly.probes.ecgCaptureStopLatch = EcgCaptureStopLatch(failingBacking)
        startEcgProbe(client)
        drainWrites(client)
        assertEquals("Zero ECG START commands may leave when synchronous commit fails", 0, writes.size)
        assertFalse(client.ecgMayBeRunning)

        // 2. Real SharedPrefsBacking synchronous commit() -> survives fresh latch & fresh WhoopBleClient instance!
        val prefs = ctx.getSharedPreferences(PuffinExperiment.PREFS, android.content.Context.MODE_PRIVATE)
        client.assembly.probes.ecgCaptureStopLatch = EcgCaptureStopLatch(EcgCaptureStopLatch.SharedPrefsBacking { prefs })
        startEcgProbe(client)
        drainWrites(client)
        assertTrue("START writes leave once synchronous commit succeeds", writes.isNotEmpty())
        assertTrue(client.ecgMayBeRunning)

        // Fresh instances reload RUNNING immediately without relying on in-memory state.
        val reloadedLatch = EcgCaptureStopLatch(EcgCaptureStopLatch.SharedPrefsBacking { prefs })
        assertEquals(EcgCaptureLifecycleState.RUNNING, reloadedLatch.stateFor(dev))
        assertTrue(reloadedLatch.mayBeRunning(dev))
        val freshClient = WhoopBleClient(ctx, bleLooper = Looper.getMainLooper())
        setField(freshClient, "deviceId", dev)
        assertTrue("Fresh WhoopBleClient must reload persisted RUNNING state", freshClient.ecgMayBeRunning)

        // 3. Persistence failure on STOP / IDLE clear preserves conservative STOP_PENDING so Stop stays offered!
        val flakyBacking = EcgCaptureStopLatch.InMemoryBacking(failWrites = false)
        val flakyLatch = EcgCaptureStopLatch(flakyBacking, quietWindowMs = 100L)
        assertTrue(flakyLatch.onStartRequested(dev))
        flakyBacking.failWrites = true
        val stopAttempt = flakyLatch.onStopRequested(dev, linkGeneration = 1)
        assertEquals(EcgCaptureLifecycleState.STOP_PENDING, flakyLatch.stateFor(dev))
        assertTrue("Stop persistence failure must preserve mayBeRunning=true", flakyLatch.mayBeRunning(dev))
        flakyLatch.onOffCommandDispatched(dev, 1, stopAttempt, 124, 1)
        flakyLatch.onOffCommandDispatched(dev, 1, stopAttempt, 125, 2)
        flakyLatch.onOffCommandDispatched(dev, 1, stopAttempt, 139, 3)
        flakyLatch.onOffCommandResponse(dev, 1, 124, 1, true, 1_000L)
        flakyLatch.onOffCommandResponse(dev, 1, 125, 2, true, 1_000L)
        assertTrue(flakyLatch.onOffCommandResponse(dev, 1, 139, 3, true, 1_000L))
        assertEquals(
            "IDLE persistence failure must conservatively keep STOP_PENDING",
            EcgCaptureLifecycleState.STOP_PENDING,
            flakyLatch.evaluateQuietWindow(dev, 5_000L),
        )
    }

    // -------------------------------------------------------------------------
    // P1 #5: Fence & cancel deferred R22 enable callbacks across disconnect / successor link
    // -------------------------------------------------------------------------

    @Test
    fun p1_5_deferredR22EnableCallbacksAreCancelledAndNeverFireOnSuccessorLink() {
        val ctx = RuntimeEnvironment.getApplication()
        NoopPrefs.of(ctx).edit().clear().commit()
        NoopPrefs.setStrapSettingWritesEnabled(ctx, true)
        PuffinExperiment.from(ctx).isDeepDataEnabled = true

        val writesLink1 = mutableListOf<ByteArray>()
        val (client, _) = newConnectedMgClient(writesLink1, deviceId = "strap-link-1", mac = "AA:BB:CC:DD:EE:11", linkGen = 1)
        client.assembly.commands.mgConfigSnapshotStore.recordBaseline(
            "strap-link-1",
            Whoop5Config.enableR22Sequence.map { MgConfigSnapshotStore.Entry(it.name, sourceOpcode = 128, valueHex = "32") },
        )
        client.assembly.commands.mgConfigSnapshotStore.recordBaseline(
            "strap-link-2",
            Whoop5Config.enableR22Sequence.map { MgConfigSnapshotStore.Entry(it.name, sourceOpcode = 128, valueHex = "32") },
        )

        // Start R22 enable burst on Link 1 (schedules 16 delayed Runnables at 0, 80, 160, ... ms).
        client.enableWhoop5DeepData()
        // Advance only 100 ms so flag 0..1 run on Link 1, leaving flags 2..15 deferred!
        ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS)
        drainWrites(client)
        assertTrue("First flag(s) fired on Link 1", writesLink1.count { puffinCmdOf(it) == 120 } in 1..3)

        // Simulate disconnect/reset of Link 1 -> immediate reconnect to successor Link 2!
        client.assembly.reset()
        val writesLink2 = mutableListOf<ByteArray>()
        val gatt2 = Shadow.newInstanceOf(BluetoothGatt::class.java)
        val device2 = BluetoothAdapter.getDefaultAdapter().getRemoteDevice("AA:BB:CC:DD:EE:22")
        BluetoothGatt::class.java.getDeclaredField("mDevice").apply { isAccessible = true }
            .set(gatt2, device2)
        setField(client, "gatt", gatt2)
        setField(client, "gattOps", CapturingGattOps(writesLink2))
        setField(client, "connectGeneration", 2)
        setField(client, "deviceId", "strap-link-2")
        setField(client, "lastDevice", device2)
        @Suppress("UNCHECKED_CAST")
        val state = field(client, "_state") as MutableStateFlow<LiveState>
        state.value = state.value.copy(connected = true, bonded = true, encryptedBond = true, worn = true)

        // Advance well past the full burst window -> ZERO opcode 120 writes may execute on Link 2!
        ShadowLooper.idleMainLooper(15, TimeUnit.SECONDS)
        drainWrites(client)
        assertEquals("Deferred Link-1 R22 callbacks must NEVER send opcode 120 on successor Link 2", 0, writesLink2.count { puffinCmdOf(it) == 120 })
    }

    // -------------------------------------------------------------------------
    // P2 #6: One-shot rename arm survives deferred dispatch & reports real outcome
    // -------------------------------------------------------------------------

    @Test
    fun p2_6_oneShotRenameArmSurvivesDeferredDispatchAndReportsRealOutcome() {
        val ctx = RuntimeEnvironment.getApplication()
        NoopPrefs.of(ctx).edit().clear().commit()
        NoopPrefs.setStrapSettingWritesEnabled(ctx, true)
        val tc = TestCentre.from(ctx)
        tc.activate(TestDomain.CONNECTION)
        try {
            val writes = mutableListOf<ByteArray>()
            val dev = "synthetic-mg-p2-6"
            val (client, gatt) = newConnectedMgClient(writes, deviceId = dev)

            // Case C: No baseline snapshot -> renameStrap refused, NOT reported as Sent!
            client.renameStrap("NoSnapName")
            drainWrites(client)
            assertEquals(0, writes.count { puffinCmdOf(it) == 140 })
            assertFalse("Refused rename must NOT be reported as Sent", client.state.value.renameStatus.orEmpty().startsWith("Sent"))
            assertEquals(WriteArmingGate.Disarmed, client.assembly.currentWriteArmingGate())

            // Record baseline advertising name via real 141 probe response.
            client.probeAdvertisingName()
            deliverWhoop5Response(
                client,
                gatt,
                buildWhoop5CommandResponse(
                    CommandNumber.GET_ADVERTISING_NAME.rawValue,
                    status = 0x01,
                    body = "WHOOP-ORIG".toByteArray(Charsets.UTF_8),
                    echoedSeq = puffinSeqOf(writes.last()),
                ),
            )
            assertTrue(client.assembly.commands.mgConfigSnapshotStore.canMutatePersistentKey(dev, ADVERTISING_NAME_SNAPSHOT_KEY))

            // Case A: Deferred dispatch (writeInFlight = true) preserves arm until GATT submission!
            setField(client, "writeInFlight", true)
            client.renameStrap("DeferredOk")
            assertFalse("Queued rename must NOT claim Sent before GATT submission", client.state.value.renameStatus.orEmpty().startsWith("Sent"))
            assertTrue("One-shot arm must stay held for queued rename", client.assembly.currentWriteArmingGate() is WriteArmingGate.Armed)
            // One-shot invariant: a second direct 140 send while first is queued MUST be refused!
            assertFalse(
                "One-shot arm must NOT admit a second concurrent 140 write",
                client.send(CommandNumber.SET_ADVERTISING_NAME_5MG, byteArrayOf(0, 0, 'X'.code.toByte(), 0), withResponse = true),
            )
            // Free write slot -> queued rename dispatches to GATT, consumes arm, and updates renameStatus to Sent!
            drainWrites(client)
            assertEquals("Deferred rename must reach GATT once slot frees", 1, writes.count { puffinCmdOf(it) == 140 })
            assertEquals("Arm must be consumed at accepted GATT submission", WriteArmingGate.Disarmed, client.assembly.currentWriteArmingGate())
            assertTrue("Accepted rename reports Sent", client.state.value.renameStatus.orEmpty().startsWith("Sent"))

            // Case B: Deferred dispatch dropped by opt-out revocation -> ZERO GATT write & NOT reported as Sent!
            writes.clear()
            setField(client, "writeInFlight", true)
            client.renameStrap("RevokedMidQueue")
            assertFalse(client.state.value.renameStatus.orEmpty().startsWith("Sent"))
            NoopPrefs.setStrapSettingWritesEnabled(ctx, false)
            drainWrites(client)
            assertEquals("Revoked queued rename must be dropped at dispatch", 0, writes.count { puffinCmdOf(it) == 140 })
            assertEquals(WriteArmingGate.Disarmed, client.assembly.currentWriteArmingGate())
            assertFalse("Dropped rename must NOT be reported as Sent", client.state.value.renameStatus.orEmpty().startsWith("Sent"))
        } finally {
            tc.deactivate(TestDomain.CONNECTION)
        }
    }

    // -------------------------------------------------------------------------
    // P2 #7: Exact sequence-matched R22 acceptance counter + PENDING handling
    // -------------------------------------------------------------------------

    @Test
    fun p2_7_r22AcceptanceCounterMatchesExactSequenceHandlesPendingAndIgnoresDuplicatesAndUnrelated() {
        val ctx = RuntimeEnvironment.getApplication()
        NoopPrefs.of(ctx).edit().clear().commit()
        NoopPrefs.setStrapSettingWritesEnabled(ctx, true)
        PuffinExperiment.from(ctx).isDeepDataEnabled = true

        val writes = mutableListOf<ByteArray>()
        val dev = "synthetic-mg-p2-7"
        val (client, gatt) = newConnectedMgClient(writes, deviceId = dev, linkGen = 4)
        client.assembly.commands.mgConfigSnapshotStore.recordBaseline(
            dev,
            Whoop5Config.enableR22Sequence.map { MgConfigSnapshotStore.Entry(it.name, sourceOpcode = 128, valueHex = "32") },
        )

        client.enableWhoop5DeepData()
        ShadowLooper.idleMainLooper(5, TimeUnit.SECONDS)
        drainWrites(client)
        val seqs = writes.filter { puffinCmdOf(it) == CommandNumber.SET_CONFIG.rawValue }.map { puffinSeqOf(it) }
        assertEquals(Whoop5Config.enableR22Sequence.size, seqs.size)

        // 1. PENDING (0x02) -> does NOT increment and keeps slot open!
        deliverWhoop5Response(client, gatt, buildWhoop5CommandResponse(120, status = 0x02, echoedSeq = seqs[0]))
        assertEquals("PENDING must not increment r22FlagsAccepted", 0, client.state.value.r22FlagsAccepted)
        assertTrue("PENDING must keep enable window open", client.assembly.commands.r22EnableInFlight)

        // 2. Subsequent SUCCESS (0x01) for same seq0 -> increments to 1!
        deliverWhoop5Response(client, gatt, buildWhoop5CommandResponse(120, status = 0x01, echoedSeq = seqs[0]))
        assertEquals("PENDING -> SUCCESS must increment to 1", 1, client.state.value.r22FlagsAccepted)

        // 3. Duplicate SUCCESS (0x01) for same seq0 -> must NOT double-count!
        deliverWhoop5Response(client, gatt, buildWhoop5CommandResponse(120, status = 0x01, echoedSeq = seqs[0]))
        assertEquals("Duplicate SUCCESS on same seq must NOT double-count", 1, client.state.value.r22FlagsAccepted)

        // 4. Unrelated concurrent SET_CONFIG SUCCESS with non-matching sequence -> ignored!
        val unrelatedSeq = (0..255).first { it !in seqs }
        deliverWhoop5Response(client, gatt, buildWhoop5CommandResponse(120, status = 0x01, echoedSeq = unrelatedSeq))
        assertEquals("Unrelated concurrent SET_CONFIG must be ignored", 1, client.state.value.r22FlagsAccepted)

        // 5. FAILURE on seq1 consumes slot without incrementing; SUCCESS on seq2 increments to 2.
        deliverWhoop5Response(client, gatt, buildWhoop5CommandResponse(120, status = 0x00, echoedSeq = seqs[1]))
        assertEquals(1, client.state.value.r22FlagsAccepted)
        deliverWhoop5Response(client, gatt, buildWhoop5CommandResponse(120, status = 0x01, echoedSeq = seqs[2]))
        assertEquals(2, client.state.value.r22FlagsAccepted)
    }

    // -------------------------------------------------------------------------
    // P2 #8: HistoryAck23.positive rejects 4-byte token & sendHistoryAck routes via MgCommandGate
    // -------------------------------------------------------------------------

    @Test
    fun p2_8_historyAck23RejectsFourByteTokenAndSendHistoryAckEnforcesMgCommandGate() = runBlocking {
        // 1. Anything but the eight bytes of an answer makes no acknowledgement.
        val end4 = buildWhoop5HistoryEnd(innerLen = 17, unix = 1_760_000_020L, trim = 53_784L)
        val token4 = checkNotNull(EndToken.parse(end4, DeviceFamily.WHOOP5))
        assertFalse(token4.hasSecondWord)
        assertEquals(4, token4.rawBytes.size)
        val original = HistoryAttemptIdentity(1L, 1, 1, DeviceFamily.WHOOP5)
        fun told(owner: HistoryAttemptIdentity, endData: String?, held: String? = null) =
            com.noop.ble.offload.ToldBlock.of(owner, com.noop.core.StrapBlockAnswer(endData, held))
        assertNull(told(original, token4.hex))
        assertNull(told(original, null, held = "frameMissed"))
        assertNull(told(original, "0102030405060708".uppercase().replace('0', 'G')))

        // 2. sendHistoryAck routes through MgCommandGate at enqueue + dispatch (device swap drops queued ACK 23!).
        val ctx = RuntimeEnvironment.getApplication()
        NoopPrefs.of(ctx).edit().clear().commit()
        NoopPrefs.setHistoryAckEnabled(ctx, true)

        val writes = mutableListOf<ByteArray>()
        val (client, _) = newConnectedMgClient(writes, deviceId = "strap-ack-A", linkGen = 7)
        client.historyOffloadLedger = InMemoryHistoryOffloadLedger()
        val gen = (field(client, "offloadGeneration") as java.util.concurrent.atomic.AtomicInteger).incrementAndGet()
        val attemptId = client.historyOffloadLedger.startAttempt(
            OffloadAttempt(
                deviceKey = "strap-ack-A",
                sessionSeq = gen,
                trigger = "manual",
                family = "whoop5",
                mode = OffloadMode.ACK,
                startedAtMs = 0L,
            ),
        )
        setField(client, "backfilling", true)
        setField(client, "activeOffloadAttemptId", attemptId)
        setField(client, "activeOffloadMode", OffloadMode.ACK)
        setField(client, "offloadAckRevision", NoopPrefs.historyAckRevision())

        val sync = field(client, "sync") as HistorySync
        assertTrue(sync.begin(DeviceFamily.WHOOP5, attemptId = attemptId, generation = gen, mayTell = true))
        val ack8 = HistoryAck23.positive(checkNotNull(told(checkNotNull(sync.activeIdentity), "0102030405060708")))
        assertEquals(9, ack8.bytes.size)

        // Hold queue with writeInFlight=true, swap active deviceId before drain -> MgCommandGate.evaluateDispatch drops ACK!
        setField(client, "writeInFlight", true)
        val deferredAck = async(start = CoroutineStart.UNDISPATCHED) { client.sendHistoryAck(ack8) }
        assertFalse(deferredAck.isCompleted)
        setField(client, "deviceId", "strap-ack-B")
        drainWrites(client)
        assertEquals(
            "Device swap while ACK 23 is queued must be refused by MgCommandGate at dispatch",
            AckDisposition.REFUSED_STALE_ATTEMPT,
            deferredAck.await(),
        )
        assertEquals("Zero opcode-23 frames may hit GATT after device swap", 0, writes.count { puffinCmdOf(it) == 23 })
    }

    // -------------------------------------------------------------------------
    // Stage 4B N1 (P1): Pre-write cached values & pre-disconnect reads must NOT
    //                   falsely prove restoration of another key
    // -------------------------------------------------------------------------

    @Test
    fun stage4c_delayedPreMutationGetCannotClearOtherKeyAndResetInvalidatesEvidence() {
        val ctx = RuntimeEnvironment.getApplication()
        NoopPrefs.of(ctx).edit().clear().commit()
        NoopPrefs.setStrapSettingWritesEnabled(ctx, true)
        val exp = PuffinExperiment.from(ctx)
        exp.ecgRawData = true
        exp.isDeepDataEnabled = true

        val writes = mutableListOf<ByteArray>()
        val dev = "synthetic-mg-n1"
        val (client, gatt) = newConnectedMgClient(writes, deviceId = dev, linkGen = 11)

        val keyA = DeviceConfigWriteGate.ECG_RAW_DATA_KEY
        val keyB = Whoop5Config.enableR22Sequence.first().name

        // 1. Read baseline A='0' (121) and all R22 keys including B='0' (128).
        deliverWhoop5Response(
            client,
            gatt,
            buildWhoop5ConfigReadResponse(
                CommandNumber.GET_DEVICE_CONFIG_VALUE.rawValue,
                keyA,
                DeviceConfigWriteGate.DISABLED_VALUE,
                status = 0x01,
            ),
        )
        for (flag in Whoop5Config.enableR22Sequence) {
            deliverWhoop5Response(
                client,
                gatt,
                buildWhoop5ConfigReadResponse(
                    CommandNumber.GET_FF_VALUE.rawValue,
                    flag.name,
                    DeviceConfigWriteGate.DISABLED_VALUE,
                    status = 0x01,
                ),
            )
        }
        assertTrue(client.assembly.commands.mgConfigSnapshotStore.canMutatePersistentKey(dev, keyA))
        assertTrue(client.assembly.commands.mgConfigSnapshotStore.canMutatePersistentKey(dev, keyB))

        TestCentre.from(ctx).activate(TestDomain.CONNECTION)
        client.probeDeviceConfigValues()
        drainWrites(client)
        assertEquals(128, puffinCmdOf(writes.last()))
        val oldSeq = puffinSeqOf(writes.last())

        // 2. Mutate B (via R22 enable burst) WITHOUT any read-back of B.
        client.enableWhoop5DeepData()
        ShadowLooper.idleMainLooper(5, TimeUnit.SECONDS)
        drainWrites(client)
        assertEquals(
            "R22 enable must dispatch opcode-120 mutations",
            Whoop5Config.enableR22Sequence.size,
            writes.count { puffinCmdOf(it) == CommandNumber.SET_CONFIG.rawValue },
        )

        deliverWhoop5Response(client, gatt, buildWhoop5ConfigReadResponse(128, keyB, 0x30, echoedSeq = oldSeq))
        // 3. Restore A and receive a fresh SUCCESS(1) read-back A='0'.
        client.setEcgRawDataGate(false)
        drainWrites(client)
        deliverWhoop5Response(
            client,
            gatt,
            buildWhoop5ConfigReadResponse(
                CommandNumber.GET_DEVICE_CONFIG_VALUE.rawValue,
                keyA,
                DeviceConfigWriteGate.DISABLED_VALUE,
                echoedSeq = verificationGet(client, writes),
            ),
        )

        // A's fresh restore verification MUST NOT clear B's baseline using stale pre-write B='0'!
        val snapAfterA = client.assembly.commands.mgConfigSnapshotStore.loadBaseline(dev)
        assertNotNull("Snapshot must remain because B has not been freshly re-read since mutation", snapAfterA)
        assertTrue("B's baseline MUST still be retained in MgConfigSnapshotStore", snapAfterA!!.entries.containsKey(keyB))
        assertEquals("30", snapAfterA.entries[keyB]!!.valueHex)
        assertFalse("Verified key A may be cleared per-key while B stays retained", snapAfterA.entries.containsKey(keyA))
        assertFalse("Overall restore verification must be false while B is unverified", client.assembly.commands.lastMgRestoreVerification!!.restored)
        assertTrue(client.assembly.commands.lastMgRestoreVerification!!.missingKeys.contains(keyB))

        val remainingKeys = Whoop5Config.enableR22Sequence.map { it.name }.toSet()
        assertFalse(client.assembly.verifyMgConfigRestoration(remainingKeys).restored)
        assertTrue(client.assembly.commands.mgConfigSnapshotStore.canMutatePersistentKey(dev, keyB))

        fun observeCurrentValues() {
            for (key in remainingKeys) {
                assertTrue(client.send(CommandNumber.GET_FF_VALUE, DeviceConfigReadProbe.requestBody(key)))
                drainWrites(client)
                val seq = puffinSeqOf(writes.last())
                deliverWhoop5Response(client, gatt, buildWhoop5ConfigReadResponse(128, key, 0x30, echoedSeq = seq))
            }
        }
        observeCurrentValues()
        BleTestAccess.invokeMethod(client, "reset", emptyArray())
        assertFalse(client.assembly.verifyMgConfigRestoration(remainingKeys).restored)
        assertEquals(remainingKeys, client.assembly.commands.mgConfigSnapshotStore.loadBaseline(dev)!!.entries.keys)

        setField(client, "connectedFamily", DeviceFamily.WHOOP5)
        setField(client, "connectGeneration", 12)
        client.probeDeviceConfigValues()
        observeCurrentValues()
        assertTrue(client.assembly.verifyMgConfigRestoration(remainingKeys).restored)
        assertNull(client.assembly.commands.mgConfigSnapshotStore.loadBaseline(dev))
    }

    // -------------------------------------------------------------------------
    // Stage 4B N2 (P1): Cancelling R22 run revokes queued & retry GATT writes on
    //                   the same link, hard-drops stale run tokens before GATT,
    //                   and wires opt-out OFF -> ON to immediate cancellation
    // -------------------------------------------------------------------------

    @Test
    fun stage4b_n2_r22CancelRevokesQueuedAndRetryWritesOnSameLinkAndOptOutOffOnCancelsOldRun() {
        val ctx = RuntimeEnvironment.getApplication()
        NoopPrefs.of(ctx).edit().clear().commit()
        NoopPrefs.setStrapSettingWritesEnabled(ctx, true)
        val exp = PuffinExperiment.from(ctx)
        exp.isDeepDataEnabled = true

        val writes = mutableListOf<ByteArray>()
        val dev = "synthetic-mg-n2"
        val (client, _) = newConnectedMgClient(writes, deviceId = dev, linkGen = 9)
        client.assembly.commands.mgConfigSnapshotStore.recordBaseline(
            dev,
            Whoop5Config.enableR22Sequence.map { MgConfigSnapshotStore.Entry(it.name, sourceOpcode = 128, valueHex = "30") },
        )

        // Part A: Same-link queued-write + pendingRetry revocation with BOTH consents still ON!
        setField(client, "writeInFlight", true)
        client.enableWhoop5DeepData()
        ShadowLooper.idleMainLooper(300, TimeUnit.MILLISECONDS)
        @Suppress("UNCHECKED_CAST")
        val queue = field(client, "writeQueue") as java.util.Queue<Any>
        assertTrue("R22 callbacks must have enqueued opcode-120 writes while GATT slot is held", queue.size >= 2)
        assertEquals("No writes may hit GATT while slot is held", 0, writes.size)

        // Move one queued R22 PendingWrite into pendingRetry AND keep a copy to verify dispatch hard-drop too.
        val movedToRetry = queue.poll()
        val staleCopyForDirectDispatchCheck = queue.peek()
        setField(client, "pendingRetry", movedToRetry)

        // Cancel the R22 run while on the SAME link with BOTH consents STILL ON!
        client.cancelR22EnableBurst()
        assertEquals("cancelR22EnableBurst must purge queued R22 writes from writeQueue", 0, queue.size)
        assertNull("cancelR22EnableBurst must purge stale R22 write from pendingRetry", field(client, "pendingRetry"))

        // Release GATT slot and advance past full burst window -> ZERO stale opcode-120 writes reach GATT!
        drainWrites(client)
        ShadowLooper.idleMainLooper(15, TimeUnit.SECONDS)
        drainWrites(client)
        assertEquals("ZERO stale opcode-120 writes may reach GATT after same-link cancel", 0, writes.count { puffinCmdOf(it) == 120 })

        // Even if a stale-token PendingWrite is present at dispatch (e.g. race with a replacement run),
        // BOTH dispatch validation and pre-GATT registration MUST hard-drop it before GATT!
        assertNotNull(staleCopyForDirectDispatchCheck)
        queue.add(staleCopyForDirectDispatchCheck!!)
        drainWrites(client)
        assertEquals("Stale run-token R22 PendingWrite must be hard-dropped before GATT", 0, writes.count { puffinCmdOf(it) == 120 })

        // Part B1: Opt-out OFF -> ON pulse on PuffinExperiment.isDeepDataEnabled immediately cancels old run!
        writes.clear()
        setField(client, "writeInFlight", true)
        client.enableWhoop5DeepData()
        ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS)
        assertTrue("Old R22 run must have queued writes before opt-out", queue.isNotEmpty())
        assertTrue(client.assembly.commands.r22EnableInFlight)

        // Toggle R22 opt-out OFF then immediately back ON before deferred callbacks / queued writes run!
        PuffinExperiment.from(ctx).isDeepDataEnabled = false
        PuffinExperiment.from(ctx).isDeepDataEnabled = true
        assertFalse("Opt-out OFF must immediately cancel active R22 run even if re-enabled right away", client.assembly.commands.r22EnableInFlight)
        assertEquals("Opt-out OFF must immediately purge queued R22 writes", 0, queue.size)

        drainWrites(client)
        ShadowLooper.idleMainLooper(15, TimeUnit.SECONDS)
        drainWrites(client)
        assertEquals("ZERO opcode-120 writes from old run may reach GATT after isDeepDataEnabled OFF->ON", 0, writes.count { puffinCmdOf(it) == 120 })

        // Part B2: Opt-out OFF -> ON pulse on NoopPrefs.setStrapSettingWritesEnabled immediately cancels old run!
        writes.clear()
        setField(client, "writeInFlight", true)
        client.enableWhoop5DeepData()
        ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS)
        assertTrue(queue.isNotEmpty())
        NoopPrefs.setStrapSettingWritesEnabled(ctx, false)
        NoopPrefs.setStrapSettingWritesEnabled(ctx, true)
        assertFalse("Setting-writes opt-out OFF must immediately cancel active R22 run", client.assembly.commands.r22EnableInFlight)
        drainWrites(client)
        ShadowLooper.idleMainLooper(15, TimeUnit.SECONDS)
        drainWrites(client)
        assertEquals("ZERO opcode-120 writes from old run may reach GATT after setting-writes OFF->ON", 0, writes.count { puffinCmdOf(it) == 120 })
    }

    // -------------------------------------------------------------------------
    // Stage 4B N3 (P1): Require explicit SUCCESS (1) on ALL WHOOP5 baseline and
    //                   read-back recording paths (reject PENDING(2) & unknown)
    // -------------------------------------------------------------------------

    @Test
    fun stage4b_n3_nonSuccessReadBacksPendingAndUnknownNeverEstablishOrClearBaselines() {
        val ctx = RuntimeEnvironment.getApplication()
        NoopPrefs.of(ctx).edit().clear().commit()
        NoopPrefs.setStrapSettingWritesEnabled(ctx, true)
        val exp = PuffinExperiment.from(ctx)
        exp.ecgRawData = true
        exp.broadcastHr = true
        exp.isDeepDataEnabled = true

        val writes = mutableListOf<ByteArray>()
        val dev = "synthetic-mg-n3"
        val (client, gatt) = newConnectedMgClient(writes, deviceId = dev, linkGen = 12)

        val ecgKey = DeviceConfigWriteGate.ECG_RAW_DATA_KEY
        val r22Key = com.noop.protocol.R22DisableReport.PROBE_KEY

        // 1. Generic 121/128 capture (:4625) with PENDING(2) and unknown(99) echoing '0'
        //    must NEVER establish baseline presence for MgCommandGate!
        for (badStatus in listOf(0x02, 99, 0x00, 0x03)) {
            deliverWhoop5Response(
                client,
                gatt,
                buildWhoop5ConfigReadResponse(CommandNumber.GET_DEVICE_CONFIG_VALUE.rawValue, ecgKey, DeviceConfigWriteGate.DISABLED_VALUE, status = badStatus),
            )
            deliverWhoop5Response(
                client,
                gatt,
                buildWhoop5ConfigReadResponse(CommandNumber.GET_FF_VALUE.rawValue, r22Key, DeviceConfigWriteGate.DISABLED_VALUE, status = badStatus),
            )
        }
        assertNull("Non-SUCCESS 121/128 responses must NEVER populate MgConfigSnapshotStore", client.assembly.commands.mgConfigSnapshotStore.loadBaseline(dev))
        assertFalse(client.assembly.commands.mgConfigSnapshotStore.canMutatePersistentKey(dev, ecgKey))
        assertFalse(client.assembly.commands.mgConfigSnapshotStore.canMutatePersistentKey(dev, r22Key))

    }

    @Test
    fun stage4c_ecgAndBroadcastWaitForTerminalSuccessBeforeConfirmingOrPersisting() {
        val ctx = RuntimeEnvironment.getApplication()
        NoopPrefs.of(ctx).edit().clear().commit()
        val writes = mutableListOf<ByteArray>()
        val dev = "synthetic-terminal"
        val (client, gatt) = newConnectedMgClient(writes, dev)
        for (key in listOf(DeviceConfigWriteGate.ECG_RAW_DATA_KEY, DeviceConfigWriteGate.BROADCAST_HR_KEY)) {
            deliverWhoop5Response(client, gatt, buildWhoop5ConfigReadResponse(121, key, 0x30))
            val ecg = key == DeviceConfigWriteGate.ECG_RAW_DATA_KEY
            if (ecg) client.setEcgRawDataGate(false) else client.setBroadcastHr(false)
            val seq = verificationGet(client, writes)
            val before = writes.size
            for (code in listOf(2, 99)) {
                deliverWhoop5Response(client, gatt, buildWhoop5ConfigReadResponse(121, key, 0x30, code, seq))
                drainWrites(client)
                if (ecg) {
                    assertEquals(com.noop.protocol.EcgRawDataGateReport.Verdict.PENDING, client.ecgRawDataGate.value!!.verdict)
                } else {
                    val kept = client.assembly.strapSetting(StrapSetting.BROADCAST)
                    assertNull("the strap has said nothing yet", kept.said)
                    assertEquals(false, kept.wish)
                    val report = field(client, "broadcastHrGateReport") as com.noop.protocol.BroadcastHrGateReport
                    assertEquals(com.noop.protocol.BroadcastHrGateReport.Verdict.PENDING, report.verdict)
                }
                assertTrue(client.assembly.commands.mgConfigSnapshotStore.canMutatePersistentKey(dev, key))
                assertEquals(before, writes.size)
            }
            deliverWhoop5Response(client, gatt, buildWhoop5ConfigReadResponse(121, key, 0x30, 1, seq))
            assertNull(client.assembly.commands.mgConfigSnapshotStore.loadBaseline(dev))
            if (ecg) assertEquals(com.noop.protocol.EcgRawDataGateReport.Verdict.CONFIRMED, client.ecgRawDataGate.value!!.verdict)
            else {
                val kept = client.assembly.strapSetting(StrapSetting.BROADCAST)
                assertEquals(false, kept.said)
                assertNull("confirmed, so nothing waits", kept.wish)
            }
        }
    }

    /** The broadcast switches the service on with it, and takes nothing away that was there without it. */
    @Test
    fun theHeartRateServiceGoesBackToWhatItWasWhenTheBroadcastGoesOff() {
        val ctx = RuntimeEnvironment.getApplication()
        val key = DeviceConfigWriteGate.BROADCAST_HR_KEY
        class Case(val name: String, val before: (WhoopBleClient) -> Unit, val withOn: List<Int>, val withOff: List<Int>)
        val cases = listOf(
            Case("the user had switched it off", {
                it.setStandardHrService(false)
                it.assembly.onHrProfileSaid(false)
            }, listOf(1), listOf(0)),
            Case("nobody chose, and the strap had it off", { it.assembly.onHrProfileSaid(false) }, listOf(1), listOf(0)),
            Case("nobody chose, and the strap never said", {}, listOf(1), emptyList()),
            Case("it was on already", { it.assembly.onHrProfileSaid(true) }, emptyList(), emptyList()),
        )
        for (case in cases) {
            NoopPrefs.of(ctx).edit().clear().commit()
            NoopPrefs.setStrapSettingWritesEnabled(ctx, true)
            val writes = mutableListOf<ByteArray>()
            val (client, gatt) = newConnectedMgClient(writes)
            fun service() = writes.filter { puffinCmdOf(it) == 14 }.map { it[11].toInt() }
            fun switchBroadcast(on: Boolean) {
                writes.clear()
                client.setBroadcastHr(on)
                val seq = verificationGet(client, writes)
                assertEquals("${case.name}: not before the strap has confirmed the broadcast", emptyList<Int>(), service())
                deliverWhoop5Response(client, gatt, buildWhoop5ConfigReadResponse(121, key, if (on) 0x31 else 0x30, echoedSeq = seq))
                drainWrites(client)
                assertEquals(case.name, on, client.broadcastSwitch.value.on)
            }
            deliverWhoop5Response(client, gatt, buildWhoop5ConfigReadResponse(121, key, 0x30))
            case.before(client)
            drainWrites(client)

            switchBroadcast(on = true)
            assertEquals(case.name, case.withOn, service())
            client.assembly.onHrProfileSaid(true)
            switchBroadcast(on = false)
            assertEquals(case.name, case.withOff, service())
        }
    }

    /** Off again while the strap is still asked about the "on": the service is not touched. */
    @Test
    fun aBroadcastThatIsTappedOffBeforeItIsConfirmedSwitchesNoServiceOn() {
        val ctx = RuntimeEnvironment.getApplication()
        NoopPrefs.of(ctx).edit().clear().commit()
        NoopPrefs.setStrapSettingWritesEnabled(ctx, true)
        val writes = mutableListOf<ByteArray>()
        val (client, gatt) = newConnectedMgClient(writes)
        val key = DeviceConfigWriteGate.BROADCAST_HR_KEY
        deliverWhoop5Response(client, gatt, buildWhoop5ConfigReadResponse(121, key, 0x30))
        client.setBroadcastHr(true)
        val seq = verificationGet(client, writes)
        client.setBroadcastHr(false)
        deliverWhoop5Response(client, gatt, buildWhoop5ConfigReadResponse(121, key, 0x31, echoedSeq = seq))
        val offSeq = verificationGet(client, writes)
        deliverWhoop5Response(client, gatt, buildWhoop5ConfigReadResponse(121, key, 0x30, echoedSeq = offSeq))
        drainWrites(client)
        assertFalse(client.broadcastSwitch.value.on)
        assertEquals(0, writes.count { puffinCmdOf(it) == 14 })
    }

    @Test
    fun aReadThatTheStrapDoesNotAnswerIsSaidUnderTheSwitch() {
        val ctx = RuntimeEnvironment.getApplication()
        NoopPrefs.of(ctx).edit().clear().commit()
        val writes = mutableListOf<ByteArray>()
        val (client, gatt) = newConnectedMgClient(writes)
        assertEquals("The strap has not said whether this is on.", client.broadcastSwitch.value.note)
        fun read(answer: (seq: Int) -> ByteArray) {
            client.readStrapSharingState()
            drainWrites(client)
            deliverWhoop5Response(client, gatt, answer(puffinSeqOf(writes.last())))
        }
        read { buildWhoop5ConfigReadResponse(121, DeviceConfigWriteGate.BROADCAST_HR_KEY, 0x31, echoedSeq = it) }
        assertEquals(StrapSwitch(on = true), client.broadcastSwitch.value)
        read { buildWhoop5CommandResponse(121, 3, echoedSeq = it) }
        assertEquals("The strap did not say whether this is on now. Shown is what it said before.", client.broadcastSwitch.value.note)
        assertTrue(client.broadcastSwitch.value.on)
    }

    @Test
    fun stage4c_r22ProbeOnlyTerminalSuccessReleasesRemainingWrites() {
        for (terminal in listOf(0, 3, 1)) {
            val writes = mutableListOf<ByteArray>()
            val (client, gatt) = newConnectedMgClient(writes)
            client.disableWhoop5DeepData()
            drainWrites(client)
            val key = com.noop.protocol.R22DisableReport.PROBE_KEY
            deliverWhoop5Response(client, gatt, buildWhoop5CommandResponse(120, 1, echoedSeq = puffinSeqOf(writes.single())))
            drainWrites(client)
            assertEquals(listOf(120, 128), writes.map(::puffinCmdOf))
            val seq = puffinSeqOf(writes.last())
            for (code in listOf(2, 99)) {
                deliverWhoop5Response(client, gatt, buildWhoop5ConfigReadResponse(128, key, 0x30, code, seq))
                drainWrites(client)
                assertEquals(listOf(120, 128), writes.map(::puffinCmdOf))
            }
            deliverWhoop5Response(client, gatt, buildWhoop5ConfigReadResponse(128, key, 0x30, terminal, seq))
            drainWrites(client)
            assertEquals(if (terminal == 1) 2 else 1, writes.count { puffinCmdOf(it) == 120 })
        }
    }

    @Test
    fun stage4c_getAheadOfQueuedMutationCannotConfirmOffOrConsumeItsBaseline() {
        val writes = mutableListOf<ByteArray>()
        val dev = "synthetic-queued-read"
        val (client, gatt) = newConnectedMgClient(writes, dev)
        val key = DeviceConfigWriteGate.BROADCAST_HR_KEY
        deliverWhoop5Response(client, gatt, buildWhoop5ConfigReadResponse(121, key, 0x30))
        setField(client, "writeInFlight", true)
        client.readStrapSharingState()
        client.setBroadcastHr(false)
        setField(client, "writeInFlight", false)
        BleTestAccess.invokeMethod(client, "drainWriteQueue", emptyArray())
        assertEquals(121, puffinCmdOf(writes.single()))
        val early = buildWhoop5ConfigReadResponse(121, key, 0x30, echoedSeq = puffinSeqOf(writes.single()))
        deliverWhoop5Response(client, gatt, early)
        assertTrue(client.assembly.commands.mgConfigSnapshotStore.canMutatePersistentKey(dev, key))
        assertNotNull(field(client, "broadcastHrGateReport"))
        val seq = verificationGet(client, writes)
        assertEquals(listOf(121, 119, 121), writes.map(::puffinCmdOf))
        deliverWhoop5Response(client, gatt, buildWhoop5ConfigReadResponse(121, key, 0x30, echoedSeq = seq))
        assertTrue(client.assembly.commands.lastMgRestoreVerification!!.restored)
    }

    @Test
    fun stage4c_mixedR22BaselinesReportObservedOffWithoutClaimingFullRestoration() {
        val writes = mutableListOf<ByteArray>()
        val dev = "synthetic-mixed-disable"
        val (client, gatt) = newConnectedMgClient(writes, dev)
        val known = com.noop.protocol.R22DisableReport.PROBE_KEY
        deliverWhoop5Response(client, gatt, buildWhoop5ConfigReadResponse(128, known, 0x30))
        client.disableWhoop5DeepData()
        var answered = 0
        while (answered < writes.size) {
            val request = writes[answered++]
            val op = puffinCmdOf(request)
            val seq = puffinSeqOf(request)
            val reply = if (op == 120) buildWhoop5CommandResponse(op, 1, echoedSeq = seq) else {
                assertEquals(128, op)
                val key = DeviceConfigWriteGate.keyNameInSendPayload(request.copyOfRange(11, request.size - 4))!!
                buildWhoop5ConfigReadResponse(op, key, 0x30, echoedSeq = seq)
            }
            deliverWhoop5Response(client, gatt, reply)
            drainWrites(client)
        }
        assertEquals(Whoop5Config.enableR22Sequence.size, writes.count { puffinCmdOf(it) == 120 })
        assertNull(client.assembly.commands.mgConfigSnapshotStore.loadBaseline(dev))
        val verification = client.assembly.commands.lastMgRestoreVerification!!
        assertFalse(verification.restored)
        assertEquals(Whoop5Config.enableR22Sequence.map { it.name }.toSet() - known, verification.missingKeys.toSet())
    }

    @Test
    fun stage4c_busyVerificationGetCannotConfirmUntilGattAcceptsIt() {
        val writes = mutableListOf<ByteArray>()
        val dev = "synthetic-read-busy"
        val (client, gatt) = newConnectedMgClient(writes, dev)
        val key = DeviceConfigWriteGate.ECG_RAW_DATA_KEY
        deliverWhoop5Response(client, gatt, buildWhoop5ConfigReadResponse(121, key, 0x30))
        client.setEcgRawDataGate(false)
        drainWrites(client)
        val ops = field(client, "gattOps") as CapturingGattOps
        ops.accept = false
        ShadowLooper.idleMainLooper(200, TimeUnit.MILLISECONDS)
        assertEquals(121, puffinCmdOf(writes.last()))
        assertNotNull(field(client, "pendingRetry"))
        val reply = buildWhoop5ConfigReadResponse(121, key, 0x30, echoedSeq = puffinSeqOf(writes.last()))
        deliverWhoop5Response(client, gatt, reply)
        assertEquals(com.noop.protocol.EcgRawDataGateReport.Verdict.PENDING, client.ecgRawDataGate.value!!.verdict)
        assertTrue(client.assembly.commands.mgConfigSnapshotStore.canMutatePersistentKey(dev, key))
        ops.accept = true
        ShadowLooper.idleMainLooper(20, TimeUnit.MILLISECONDS)
        deliverWhoop5Response(client, gatt, reply)
        assertTrue(client.assembly.commands.lastMgRestoreVerification!!.restored)
        assertNull(client.assembly.commands.mgConfigSnapshotStore.loadBaseline(dev))
    }

    @Test
    fun stage4c_safeOffWithoutBaselineReportsObservedOffAcrossClientRestart() {
        val backing = MgConfigSnapshotStore.InMemoryBacking()
        val writes = mutableListOf<ByteArray>()
        val dev = "synthetic-off"
        val (client, gatt) = newConnectedMgClient(writes, dev)
        client.assembly.commands.mgConfigSnapshotStore = MgConfigSnapshotStore(backing)
        client.setEcgRawDataGate(false)
        val seq = verificationGet(client, writes)
        assertEquals(listOf(119, 121), writes.map(::puffinCmdOf))
        val key = DeviceConfigWriteGate.ECG_RAW_DATA_KEY
        deliverWhoop5Response(client, gatt, buildWhoop5ConfigReadResponse(121, key, 0x30, echoedSeq = seq))
        assertEquals("0", client.ecgRawDataGate.value!!.storedValue)
        assertFalse(client.assembly.commands.lastMgRestoreVerification?.restored == true)
        assertNull(client.assembly.commands.mgConfigSnapshotStore.loadBaseline(dev))
        val (next, nextGatt) = newConnectedMgClient(mutableListOf(), dev, linkGen = 2)
        next.assembly.commands.mgConfigSnapshotStore = MgConfigSnapshotStore(backing)
        deliverWhoop5Response(next, nextGatt, buildWhoop5ConfigReadResponse(121, key, 0x30))
        assertNull(next.assembly.commands.mgConfigSnapshotStore.loadBaseline(dev))
    }

    @Test
    fun stage4c_advertisingNameRequiresResponseEnvelopeAndMatchingProbeSequence() {
        val writes = mutableListOf<ByteArray>()
        val dev = "synthetic-name"
        val (client, gatt) = newConnectedMgClient(writes, dev)
        client.probeAdvertisingName()
        val seq = puffinSeqOf(writes.single())
        val name = "WHOOP-TEST".toByteArray()
        val event = sealWhoop5Frame(byteArrayOf(48, 1, 141.toByte(), seq.toByte(), 1) + name)
        deliverWhoop5Response(client, gatt, event)
        assertNull(client.assembly.commands.mgConfigSnapshotStore.loadBaseline(dev))
        deliverWhoop5Response(client, gatt, buildWhoop5CommandResponse(141, 1, name, seq xor 1))
        assertNull(client.assembly.commands.mgConfigSnapshotStore.loadBaseline(dev))
        deliverWhoop5Response(client, gatt, buildWhoop5CommandResponse(141, 1, name, seq))
        assertEquals(name.joinToString("") { "%02x".format(it) },
            client.assembly.commands.mgConfigSnapshotStore.loadBaseline(dev)!!.entries[ADVERTISING_NAME_SNAPSHOT_KEY]!!.valueHex)
    }

    @Test
    fun stage4c_partialRemovalReportsFailedAtomicWriteAndRetainsBothKeys() {
        val memory = MgConfigSnapshotStore.InMemoryBacking()
        var fail = false
        val store = MgConfigSnapshotStore(object : MgConfigSnapshotStore.Backing by memory {
            override fun writeJsonAtomic(deviceKey: String, json: String) = !fail && memory.writeJsonAtomic(deviceKey, json)
        })
        val keys = listOf("a", "b")
        store.recordBaseline("dev", keys.map { MgConfigSnapshotStore.Entry(it, 121, "30") })
        fail = true
        val result = store.clearVerifiedKeysAndVerify("dev", mapOf("a" to "30"))
        assertFalse(result.restored)
        assertEquals("snapshot-write-failed", result.reason)
        assertEquals(keys.toSet(), store.loadBaseline("dev")!!.entries.keys)
    }

    @Test
    fun stage4d_completedReadCannotVerifyAfterSequenceWrap() {
        val writes = mutableListOf<ByteArray>()
        val dev = "synthetic-repeated-get"
        val (client, gatt) = newConnectedMgClient(writes, dev)
        val key = DeviceConfigWriteGate.BROADCAST_HR_KEY
        client.readStrapSharingState()
        drainWrites(client)
        val oldSeq = puffinSeqOf(writes.single())
        val oldReply = buildWhoop5ConfigReadResponse(121, key, 0x30, echoedSeq = oldSeq)
        deliverWhoop5Response(client, gatt, oldReply)
        assertTrue(client.assembly.commands.mgConfigSnapshotStore.canMutatePersistentKey(dev, key))

        client.setBroadcastHr(false)
        drainWrites(client)
        assertEquals(119, puffinCmdOf(writes.last()))
        // Put the shared counter one allocation before the completed GET's next 8-bit wrap.
        (field(client, "seq") as java.util.concurrent.atomic.AtomicInteger).set(oldSeq + 255)
        val freshSeq = verificationGet(client, writes)
        deliverWhoop5Response(client, gatt, oldReply)
        assertTrue("a repeated SUCCESS cannot consume the baseline", client.assembly.commands.mgConfigSnapshotStore.canMutatePersistentKey(dev, key))
        assertTrue("a post-write GET needs a distinct wire sequence", freshSeq != oldSeq)
        deliverWhoop5Response(client, gatt, buildWhoop5ConfigReadResponse(121, key, 0x30, echoedSeq = freshSeq))
        assertTrue(client.assembly.commands.lastMgRestoreVerification!!.restored)
        assertNull(client.assembly.commands.mgConfigSnapshotStore.loadBaseline(dev))
    }

    @Test
    fun stage4d_duplicateKeylessReplyCannotConsumeAnotherKeysVerification() {
        val writes = mutableListOf<ByteArray>()
        val (client, gatt) = newConnectedMgClient(writes)
        val ecgKey = DeviceConfigWriteGate.ECG_RAW_DATA_KEY
        deliverWhoop5Response(client, gatt, buildWhoop5ConfigReadResponse(121, ecgKey, 0x30))
        client.setBroadcastHr(false)
        val oldSeq = verificationGet(client, writes)
        val refusal = buildWhoop5CommandResponse(121, 3, echoedSeq = oldSeq)
        deliverWhoop5Response(client, gatt, refusal)

        client.setEcgRawDataGate(false)
        drainWrites(client)
        (field(client, "seq") as java.util.concurrent.atomic.AtomicInteger).set(oldSeq + 255)
        val freshSeq = verificationGet(client, writes)
        deliverWhoop5Response(client, gatt, refusal)
        assertEquals(com.noop.protocol.EcgRawDataGateReport.Verdict.PENDING, client.ecgRawDataGate.value!!.verdict)
        deliverWhoop5Response(client, gatt, buildWhoop5ConfigReadResponse(121, ecgKey, 0x30, echoedSeq = freshSeq))
        assertTrue(client.assembly.commands.lastMgRestoreVerification!!.restored)
    }

    @Test
    fun stage4e_keylessRefusalWithoutAcceptedGetFencesSequenceOnWrap() {
        val writes = mutableListOf<ByteArray>()
        val (client, gatt) = newConnectedMgClient(writes)
        val ops = field(client, "gattOps") as CapturingGattOps
        val ecgKey = DeviceConfigWriteGate.ECG_RAW_DATA_KEY
        deliverWhoop5Response(client, gatt, buildWhoop5ConfigReadResponse(121, ecgKey, 0x30))

        ops.accept = false
        client.readStrapSharingState()
        val oldSeq = puffinSeqOf(writes.single())
        ShadowLooper.idleMainLooper(2, TimeUnit.SECONDS)
        assertNull("the BUSY broadcast GET exhausted its retries", field(client, "pendingRetry"))
        val refusal = buildWhoop5CommandResponse(121, 3, echoedSeq = oldSeq)
        deliverWhoop5Response(client, gatt, refusal)

        ops.accept = true
        client.setEcgRawDataGate(false)
        drainWrites(client)
        (field(client, "seq") as java.util.concurrent.atomic.AtomicInteger).set(oldSeq + 255)
        val freshSeq = verificationGet(client, writes)
        assertTrue("the ECG GET must skip the refused sequence", freshSeq != oldSeq)
        deliverWhoop5Response(client, gatt, refusal)
        assertEquals(com.noop.protocol.EcgRawDataGateReport.Verdict.PENDING, client.ecgRawDataGate.value!!.verdict)
        deliverWhoop5Response(client, gatt, buildWhoop5ConfigReadResponse(121, ecgKey, 0x30, echoedSeq = freshSeq))
        assertTrue(client.assembly.commands.lastMgRestoreVerification!!.restored)
    }

    @Test
    fun stage4f_delayedKeylessRefusalAfterWrapDoesNotAliasNewerGet_121And128() {
        TestCentre.from(RuntimeEnvironment.getApplication()).activate(TestDomain.CONNECTION)
        for (cmd in listOf(CommandNumber.GET_DEVICE_CONFIG_VALUE, CommandNumber.GET_FF_VALUE)) {
            for (status in listOf(0, 3)) {
                val writes = mutableListOf<ByteArray>()
                val (client, gatt) = newConnectedMgClient(writes)
                val ops = field(client, "gattOps") as CapturingGattOps
                fun keyOf(frame: ByteArray) =
                    DeviceConfigWriteGate.keyNameInSendPayload(frame.copyOfRange(11, frame.size - 4))!!
                fun replyTo(frame: ByteArray) = deliverWhoop5Response(client, gatt,
                    buildWhoop5ConfigReadResponse(puffinCmdOf(frame), keyOf(frame), 0x30, echoedSeq = puffinSeqOf(frame)))

                client.probeDeviceConfigValues()
                drainWrites(client)
                // Completing 128 discovery starts a 121 GET; completing 121 starts the next 128 GET.
                if (cmd == CommandNumber.GET_FF_VALUE) {
                    replyTo(writes.single())
                    drainWrites(client)
                }
                val discovery = writes.last()
                val oldKey = if (cmd == CommandNumber.GET_FF_VALUE) Whoop5Config.enableR22Sequence.last().name
                    else DeviceConfigWriteGate.ECG_RAW_DATA_KEY
                ops.accept = false
                assertTrue(client.send(cmd, DeviceConfigReadProbe.requestBody(oldKey)))
                val busy = writes.last()
                assertEquals(cmd.rawValue, puffinCmdOf(busy))
                assertEquals(oldKey, keyOf(busy))
                ShadowLooper.idleMainLooper(2, TimeUnit.SECONDS)
                assertTrue(client.exportLogText().contains("dropping one frame (after"))
                assertNull(field(client, "pendingRetry"))

                ops.accept = true
                val oldSeq = puffinSeqOf(busy)
                (field(client, "seq") as java.util.concurrent.atomic.AtomicInteger).set(oldSeq + 255)
                replyTo(discovery)
                val fresh = writes.last()
                val freshSeq = puffinSeqOf(fresh)
                val freshKey = keyOf(fresh)
                assertEquals(cmd.rawValue, puffinCmdOf(fresh))
                assertTrue(freshKey != oldKey)
                val waiting = (field(client, "probeState") as BleProbeState).active as ActiveBleProbe.DeviceConfig
                assertEquals(freshKey, waiting.awaitingStep!!.key)

                deliverWhoop5Response(client, gatt, buildWhoop5CommandResponse(cmd.rawValue, status, echoedSeq = oldSeq))
                assertEquals("delayed ${cmd.rawValue}/$status consumed $freshKey", waiting,
                    (field(client, "probeState") as BleProbeState).active)
                assertTrue("the fresh GET must skip the BUSY sequence", freshSeq != oldSeq)
                replyTo(fresh)
                val reading = waiting.report.readings.last()
                assertEquals(freshKey, reading.key)
                assertEquals(1, reading.resultCode)
                assertEquals(0x30, reading.value)
            }
        }
    }

    @Test
    fun stage4d_exhaustedReadSequencesKeepTheBaselineUntilLinkReset() {
        val writes = mutableListOf<ByteArray>()
        val dev = "synthetic-exhausted-get"
        val (client, gatt) = newConnectedMgClient(writes, dev)
        val key = DeviceConfigWriteGate.BROADCAST_HR_KEY
        repeat(256) {
            client.readStrapSharingState()
            drainWrites(client)
            val seq = puffinSeqOf(writes.last())
            deliverWhoop5Response(client, gatt, buildWhoop5ConfigReadResponse(121, key, 0x30, echoedSeq = seq))
        }
        assertEquals((0..255).toSet(), writes.map(::puffinSeqOf).toSet())
        client.setBroadcastHr(false)
        drainWrites(client)
        ShadowLooper.idleMainLooper(200, TimeUnit.MILLISECONDS)
        drainWrites(client)
        assertEquals(119, puffinCmdOf(writes.last()))
        deliverWhoop5Response(client, gatt, buildWhoop5ConfigReadResponse(121, key, 0x30, echoedSeq = 1))
        assertFalse(client.assembly.verifyMgConfigRestoration(setOf(key)).restored)
        assertTrue(client.assembly.commands.mgConfigSnapshotStore.canMutatePersistentKey(dev, key))
        ShadowLooper.idleMainLooper(8, TimeUnit.SECONDS)
        BleTestAccess.invokeMethod(client, "reset", emptyArray())
        setField(client, "connectedFamily", DeviceFamily.WHOOP5)
        setField(client, "connectGeneration", 2)
        client.readStrapSharingState()
        drainWrites(client)
        assertEquals(121, puffinCmdOf(writes.last()))
        val seq = puffinSeqOf(writes.last())
        deliverWhoop5Response(client, gatt, buildWhoop5ConfigReadResponse(121, key, 0x30, echoedSeq = seq))
        assertTrue(client.assembly.verifyMgConfigRestoration(setOf(key)).restored)
    }

    @Test
    fun stage4d_queuedDisableWriteCannotAcceptAnAckOrDispatchAfterTimeout() {
        val writes = mutableListOf<ByteArray>()
        val (client, gatt) = newConnectedMgClient(writes)
        setField(client, "writeInFlight", true)
        client.disableWhoop5DeepData()
        val queuedSeq = (field(client, "seq") as java.util.concurrent.atomic.AtomicInteger).get() and 0xff
        deliverWhoop5Response(client, gatt, buildWhoop5CommandResponse(120, 1, echoedSeq = queuedSeq))
        ShadowLooper.idleMainLooper(DEVICE_CONFIG_PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        drainWrites(client)
        assertTrue(client.r22DisableReport.value.orEmpty().contains("write acknowledgement timed out"))
        assertTrue(writes.isEmpty())
    }

    @Test
    fun stage4d_r22TailRequiresMatchingSuccessAndHaltsOnRefusal() {
        for (refusal in listOf(0, 3, 99)) {
            val writes = mutableListOf<ByteArray>()
            val (client, gatt) = newConnectedMgClient(writes)
            client.disableWhoop5DeepData()
            val probeSeq = puffinSeqOf(writes.single())
            deliverWhoop5Response(client, gatt, buildWhoop5CommandResponse(120, 1, echoedSeq = probeSeq))
            drainWrites(client)
            val probeKey = com.noop.protocol.R22DisableReport.PROBE_KEY
            deliverWhoop5Response(client, gatt, buildWhoop5ConfigReadResponse(128, probeKey, 0x30, echoedSeq = puffinSeqOf(writes.last())))
            drainWrites(client)
            val expectedOps = listOf(120, 128, 120)
            assertEquals(expectedOps, writes.map(::puffinCmdOf))
            val tailSeq = puffinSeqOf(writes.last())
            deliverWhoop5Response(client, gatt, buildWhoop5CommandResponse(120, 1, echoedSeq = probeSeq))
            deliverWhoop5Response(client, gatt, buildWhoop5CommandResponse(120, 2, echoedSeq = tailSeq))
            drainWrites(client)
            assertEquals("stale SUCCESS and matching PENDING must leave the tail waiting", expectedOps, writes.map(::puffinCmdOf))
            deliverWhoop5Response(client, gatt, buildWhoop5CommandResponse(120, refusal, echoedSeq = tailSeq))
            assertTrue(client.r22DisableReport.value.orEmpty().contains("($refusal)"))
            deliverWhoop5Response(client, gatt, buildWhoop5CommandResponse(120, 1, echoedSeq = tailSeq))
            ShadowLooper.idleMainLooper(DEVICE_CONFIG_PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            drainWrites(client)
            assertEquals("a refused write ends the run", expectedOps, writes.map(::puffinCmdOf))
        }
    }

    @Test
    fun stage4e_busyDisableFailureCancelsRetry() = verifyBusyDisableRefusal(0)

    @Test
    fun stage4e_busyDisableUnsupportedCancelsRetry() = verifyBusyDisableRefusal(3)

    @Test
    fun stage4f_staleBusyRetryTimerIsInertAfterNewRetryArmed() {
        val writes = mutableListOf<ByteArray>()
        val (client, gatt) = newConnectedMgClient(writes)
        val ops = field(client, "gattOps") as CapturingGattOps
        val drain = { c: WhoopBleClient -> c.assembly.drainWriteQueue() }
        ops.accept = false
        client.disableWhoop5DeepData() // First BUSY, retry due at 12 ms.
        ShadowLooper.idleMainLooper(1, TimeUnit.MILLISECONDS)
        client.readStrapSharingState() // Enqueue drains the held R22 write early; retry now due at 25 ms.
        assertEquals(listOf(120, 120), writes.map(::puffinCmdOf))
        val displaced = field(client, "pendingRetryRunnable") as Runnable

        ops.accept = true
        ShadowLooper.idleMainLooper(11, TimeUnit.MILLISECONDS)
        // The original timer used to win at 12 ms. An ordinary drain here accepts the held write
        // even when that first timer was correctly cancelled. The 25 ms callback is now obsolete.
        drain(client)
        assertEquals(3, writes.size)
        assertTrue(writes.all { it.contentEquals(writes.first()) })
        assertNull(field(client, "pendingRetry"))
        deliverWhoop5Response(client, gatt, buildWhoop5CommandResponse(120, 0, echoedSeq = puffinSeqOf(writes.first())))
        assertTrue(client.r22DisableReport.value.orEmpty().contains("write refused for"))
        assertEquals(ActiveBleProbe.Idle, (field(client, "probeState") as BleProbeState).active)

        ShadowLooper.idleMainLooper(4, TimeUnit.MILLISECONDS)
        ops.accept = false
        setField(client, "writeInFlight", false)
        drain(client) // Second command is BUSY at 16 ms, so its own retry is due at 28 ms.
        assertEquals(listOf(120, 120, 120, 121), writes.map(::puffinCmdOf))
        assertEquals(1, field(client, "writeRetries"))
        assertFalse((field(client, "handler") as android.os.Handler).hasCallbacks(displaced))
        ShadowLooper.idleMainLooper(9, TimeUnit.MILLISECONDS)
        assertEquals("the old deadline must not submit the new GET", 4, writes.size)
        displaced.run() // Even an already-dequeued callback must be inert.
        assertEquals(4, writes.size)
        assertEquals(1, field(client, "writeRetries"))
        assertNotNull(field(client, "pendingRetry"))
        ops.accept = true
        ShadowLooper.idleMainLooper(3, TimeUnit.MILLISECONDS)
        assertEquals(5, writes.size)
        assertArrayEquals(writes[3], writes[4])
        assertNull(field(client, "pendingRetry"))
        assertEquals(0, field(client, "writeRetries"))
    }

    @Test
    fun stage4e_busyDisableAdvancesOnlyAfterAcceptedRetryAndSuccess() {
        val writes = mutableListOf<ByteArray>()
        val (client, gatt) = newConnectedMgClient(writes)
        val ops = field(client, "gattOps") as CapturingGattOps
        ops.accept = false
        client.disableWhoop5DeepData()
        val success = buildWhoop5CommandResponse(120, 1, echoedSeq = puffinSeqOf(writes.single()))
        deliverWhoop5Response(client, gatt, success)
        ops.accept = true
        ShadowLooper.idleMainLooper(20, TimeUnit.MILLISECONDS)
        drainWrites(client)
        assertEquals(listOf(120, 120), writes.map(::puffinCmdOf))
        assertArrayEquals(writes.first(), writes.last())
        deliverWhoop5Response(client, gatt, success)
        assertEquals(listOf(120, 120, 128), writes.map(::puffinCmdOf))
    }

    private fun verifyBusyDisableRefusal(status: Int) {
        val writes = mutableListOf<ByteArray>()
        val (client, gatt) = newConnectedMgClient(writes)
        val ops = field(client, "gattOps") as CapturingGattOps
        ops.accept = false
        client.disableWhoop5DeepData()
        val seq = puffinSeqOf(writes.single())
        assertNotNull(field(client, "pendingRetry"))
        val retry = field(client, "pendingRetryRunnable") as Runnable
        val handler = field(client, "handler") as android.os.Handler
        assertTrue(handler.hasCallbacks(retry))

        deliverWhoop5Response(client, gatt, buildWhoop5CommandResponse(120, status, echoedSeq = seq xor 1))
        deliverWhoop5Response(client, gatt, buildWhoop5CommandResponse(120, 1, echoedSeq = seq))
        assertNotNull("stale refusal and unaccepted SUCCESS must leave the step waiting", field(client, "pendingRetry"))
        ops.accept = true
        deliverWhoop5Response(client, gatt, buildWhoop5CommandResponse(120, status, echoedSeq = seq))
        val report = client.r22DisableReport.value.orEmpty()
        assertFalse(handler.hasCallbacks(retry))
        assertNull(field(client, "pendingRetry"))
        assertTrue(report.contains("($status)") && report.contains("write refused for"))
        assertEquals(ActiveBleProbe.Idle, (field(client, "probeState") as BleProbeState).active)
        ShadowLooper.idleMainLooper(DEVICE_CONFIG_PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        assertEquals("only the first BUSY submission reached GATT", listOf(120), writes.map(::puffinCmdOf))
    }

    @Test
    fun stage4d_r22MixedBaselinesRemainUnverifiedOnRefusalOrTimeout() {
        verifyR22WithMissingRead(missingBaseline = true)
    }

    @Test
    fun stage4d_r22FailedFinalReadRetainsTheProbeBaseline() {
        verifyR22WithMissingRead(missingBaseline = false)
    }

    private fun verifyR22WithMissingRead(missingBaseline: Boolean) {
        for (timeout in listOf(false, true)) {
            val writes = mutableListOf<ByteArray>()
            val dev = "synthetic-mixed-$timeout"
            val (client, gatt) = newConnectedMgClient(writes, dev)
            val keys = Whoop5Config.enableR22Sequence.map { it.name }
            val probe = com.noop.protocol.R22DisableReport.PROBE_KEY
            val unread = if (missingBaseline) keys.last { it != probe } else probe
            val baselineKeys = if (missingBaseline) keys - unread else keys
            for (key in baselineKeys) {
                deliverWhoop5Response(client, gatt, buildWhoop5ConfigReadResponse(128, key, 0x30))
            }
            assertEquals(baselineKeys.toSet(), client.assembly.commands.mgConfigSnapshotStore.loadBaseline(dev)!!.entries.keys)

            client.disableWhoop5DeepData()
            var answered = 0
            val attempted = mutableSetOf<String>()
            while (answered < writes.size) {
                val request = writes[answered++]
                val op = puffinCmdOf(request)
                val seq = puffinSeqOf(request)
                val key = DeviceConfigWriteGate.keyNameInSendPayload(request.copyOfRange(11, request.size - 4))!!
                if (op == 120) {
                    attempted.add(key)
                    deliverWhoop5Response(client, gatt, buildWhoop5CommandResponse(op, 1, echoedSeq = seq))
                } else {
                    assertEquals(128, op)
                    val failFinalRead = key == unread && attempted.size == keys.size
                    if (failFinalRead && timeout) {
                        ShadowLooper.idleMainLooper(DEVICE_CONFIG_PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                    } else {
                        val status = if (failFinalRead) 0 else 1
                        deliverWhoop5Response(client, gatt, buildWhoop5ConfigReadResponse(op, key, 0x30, status, seq))
                    }
                }
                drainWrites(client)
            }
            assertEquals(keys.toSet(), attempted)
            val result = client.assembly.commands.lastMgRestoreVerification!!
            assertFalse(result.restored)
            assertEquals(listOf(unread), result.missingKeys)
            val retained = client.assembly.commands.mgConfigSnapshotStore.loadBaseline(dev)
            if (missingBaseline) assertNull(retained) else assertEquals(setOf(unread), retained!!.entries.keys)
            val log = client.exportLogText()
            assertTrue(log.contains("restoration unverified"))
            assertFalse(log.contains("MG config snapshot: verified exact read-back restoration"))
        }
    }

    private fun r22Client(writes: MutableList<ByteArray>): WhoopBleClient {
        val ctx = RuntimeEnvironment.getApplication()
        NoopPrefs.setStrapSettingWritesEnabled(ctx, true)
        PuffinExperiment.from(ctx).isDeepDataEnabled = true
        val (client, _) = newConnectedMgClient(writes, "race")
        client.assembly.commands.mgConfigSnapshotStore.recordBaseline("race", Whoop5Config.enableR22Sequence.map {
            MgConfigSnapshotStore.Entry(it.name, 128, "30")
        })
        return client
    }

    @Test
    fun stage4c_revocationAfterDequeueBeforeFinalValidationSkipsGattAndRetry() {
        val writes = mutableListOf<ByteArray>()
        val client = r22Client(writes)
        setField(client, "writeInFlight", true)
        client.enableWhoop5DeepData()
        ShadowLooper.idleMainLooper()
        val memory = MgConfigSnapshotStore.InMemoryBacking()
        val dequeued = CountDownLatch(1)
        val revoked = CountDownLatch(1)
        var armed = false
        val store = MgConfigSnapshotStore(object : MgConfigSnapshotStore.Backing by memory {
            override fun readJson(deviceKey: String): String? {
                if (armed) {
                    armed = false
                    dequeued.countDown()
                    check(revoked.await(5, TimeUnit.SECONDS))
                }
                return memory.readJson(deviceKey)
            }
        })
        store.recordBaseline("race", Whoop5Config.enableR22Sequence.map { MgConfigSnapshotStore.Entry(it.name, 128, "30") })
        client.assembly.commands.mgConfigSnapshotStore = store
        armed = true
        val cancel = thread {
            if (dequeued.await(5, TimeUnit.SECONDS)) {
                client.cancelR22EnableBurst()
                revoked.countDown()
            }
        }
        drainWrites(client)
        cancel.join(5000)
        assertEquals(0L, revoked.count)
        ShadowLooper.idleMainLooper(2, TimeUnit.SECONDS)
        assertNull(field(client, "pendingRetry"))
        assertTrue(writes.isEmpty())
    }

    @Test
    fun stage4c_revocationSerializesWithGattSubmissionAndBusyHandoff() {
        val writes = mutableListOf<ByteArray>()
        val client = r22Client(writes)
        val entered = CountDownLatch(1)
        val revoked = CountDownLatch(1)
        val cancel = thread {
            if (entered.await(5, TimeUnit.SECONDS)) {
                client.cancelR22EnableBurst()
                revoked.countDown()
            }
        }
        var revokedDuringBinderCall = false
        val capturing = CapturingGattOps(writes).apply { accept = false }
        setField(client, "gattOps", object : GattOps by capturing {
            override fun writeCharacteristicCompat(ch: BluetoothGattCharacteristic, value: ByteArray, writeType: Int): Boolean {
                entered.countDown()
                // RC-H4 W3 releases r22EnableLock before invoking RealGattOps so no JVM monitor is
                // held across Android GATT binder calls; revocation must complete without blocking
                // on the binder call, and the post-BUSY r22EnableRunToken check must prevent any
                // revoked BUSY write from scheduling a retry or stalling writeInFlight.
                revokedDuringBinderCall = revoked.await(5, TimeUnit.SECONDS)
                return capturing.writeCharacteristicCompat(ch, value, writeType)
            }
        })
        client.enableWhoop5DeepData()
        ShadowLooper.idleMainLooper()
        cancel.join(5000)
        assertFalse(cancel.isAlive)
        assertTrue("Revocation blocked or timed out during lock-free GATT binder call", revokedDuringBinderCall)
        assertNull(field(client, "pendingRetry"))
        assertEquals(false, field(client, "writeInFlight"))
        ShadowLooper.idleMainLooper(2, TimeUnit.SECONDS)
        assertNull(field(client, "pendingRetry"))
        assertEquals(1, writes.size)
    }

    @Test
    fun stage4c_postedPurgePreservesNewerRunsBusyRetry() {
        val writes = mutableListOf<ByteArray>()
        val client = r22Client(writes)
        client.enableWhoop5DeepData()
        thread { client.cancelR22EnableBurst() }.join()
        client.enableWhoop5DeepData()
        val ops = field(client, "gattOps") as CapturingGattOps
        ops.accept = false
        val steps = field(client, "r22EnableScheduledRunnables") as List<*>
        val first = steps.first() as Runnable
        (field(client, "handler") as android.os.Handler).removeCallbacks(first)
        first.run()
        assertNotNull(field(client, "pendingRetry"))
        ShadowLooper.idleMainLooper()
        assertNotNull("Old revocation removed replacement retry", field(client, "pendingRetry"))
        ops.accept = true
        ShadowLooper.idleMainLooper(20, TimeUnit.MILLISECONDS)
        assertEquals(2, writes.size)
        assertArrayEquals(writes.first(), writes.last())
    }

    @Test
    fun stage4c_rawSettingWriteOptOutRevokesQueuedRun() {
        val writes = mutableListOf<ByteArray>()
        val client = r22Client(writes)
        setField(client, "writeInFlight", true)
        client.enableWhoop5DeepData()
        ShadowLooper.idleMainLooper()
        val prefs = NoopPrefs.of(RuntimeEnvironment.getApplication())
        prefs.edit().putBoolean(NoopPrefs.KEY_STRAP_SETTING_WRITES, false).commit()
        assertFalse(client.assembly.commands.r22EnableInFlight)
        prefs.edit().putBoolean(NoopPrefs.KEY_STRAP_SETTING_WRITES, true).commit()
        drainWrites(client)
        assertTrue(writes.isEmpty())
    }

    /**
     * Build 10 V2/V3 Fix 6 regressions:
     * 1. Healthy WHOOP 4 idle-timeout completion (`endRepeats == 0 && !writeStalled && !attemptHeld`)
     *    does NOT latch `linkHasUnsettledHistoryAttempt` (`SYNC FENCED`).
     * 2. WHOOP 5/MG `#78` 0-frame retry fires cleanly when `!activeHistoryWriteAccepted` without
     *    latching `SYNC FENCED`, whereas an accepted opcode-22 Kick A that times out with 0 frames
     *    MUST fence the link (`linkHasUnsettledHistoryAttempt == true`) and emit no overlapping Kick B.
     * 3. `consecutiveAutoContinues` resets to `0` on `PERIODIC` / `MANUAL` triggers, and `attemptHeld == true`
     *    does NOT increment `consecutiveEmptyOffloads`.
     */
    @Test
    fun build10V2Fix6_whoop4TimeoutAndWhoop5ZeroFrameRetryAndContinuationLatches() {
        // 1. Healthy WHOOP 4 idle timeout does NOT latch SYNC FENCED.
        val w4Writes = mutableListOf<ByteArray>()
        val (w4Client, _) = captureHistoryClient(w4Writes)
        setField(w4Client, "connectedFamily", DeviceFamily.WHOOP4)
        setField(w4Client, "activeHistoryWriteAccepted", true)
        setField(w4Client, "backfilling", true)
        BleTestAccess.invokeMethod(w4Client, "exitBackfilling", arrayOf(String::class.java), "timeout")
        assertFalse("healthy WHOOP 4 idle timeout must NOT latch SYNC FENCED", w4Client.state.value.historyCaptureBlocked)
        assertFalse("healthy WHOOP 4 idle timeout must NOT set linkHasUnsettledHistoryAttempt", w4Client.assembly.history.linkHasUnsettledHistoryAttempt)

        // 2a. WHOOP 5/MG #78 0-frame retry fires cleanly when opcode 22 was NOT yet accepted at GATT.
        val w5Writes = mutableListOf<ByteArray>()
        val (w5Client, _) = captureHistoryClient(w5Writes)
        beginHistory(w5Client, BackfillTrigger.CONNECT)
        drainWrites(w5Client)
        assertFalse("opcode 22 not yet accepted at GATT", w5Client.assembly.history.activeHistoryWriteAccepted)
        assertEquals(0, w5Client.assembly.history.offloadFramesThisSession)
        val rangeQueriesBefore = w5Writes.count { puffinCmdOf(it) == 34 }
        call(w5Client, "onBackfillTimeout")
        assertFalse("unaccepted 0-frame retry must NOT latch SYNC FENCED", w5Client.state.value.historyCaptureBlocked)
        assertEquals(1, w5Client.assembly.history.whoop5HistoryAttempts)
        ShadowLooper.idleMainLooper(800, TimeUnit.MILLISECONDS)
        drainWrites(w5Client)
        assertTrue("700ms retry must fire a second GET_DATA_RANGE", w5Writes.count { puffinCmdOf(it) == 34 } > rangeQueriesBefore)
        ShadowLooper.idleMainLooper(2_100, TimeUnit.MILLISECONDS)
        drainWrites(w5Client)
        assertEquals("retry fallback must emit opcode 22 once", 1, w5Writes.count { puffinCmdOf(it) == 22 })
        assertTrue("retried opcode 22 is now accepted at GATT", w5Client.assembly.history.activeHistoryWriteAccepted)

        // 2b. Wave-1 invariant: an accepted opcode-22 Kick A that times out with 0 frames MUST fence
        // the link and NEVER emit an overlapping Kick B on the same link.
        call(w5Client, "onBackfillTimeout")
        assertTrue("accepted 0-frame timeout must latch SYNC FENCED", w5Client.state.value.historyCaptureBlocked)
        assertTrue("accepted 0-frame timeout must set linkHasUnsettledHistoryAttempt", w5Client.assembly.history.linkHasUnsettledHistoryAttempt)
        assertEquals("accepted 0-frame timeout must not increment retry attempts", 1, w5Client.assembly.history.whoop5HistoryAttempts)
        ShadowLooper.idleMainLooper(3_000, TimeUnit.MILLISECONDS)
        drainWrites(w5Client)
        assertEquals("unresolved accepted Kick A excludes overlapping Kick B", 1, w5Writes.count { puffinCmdOf(it) == 22 })

        // 3. consecutiveAutoContinues resets on PERIODIC and MANUAL; attemptHeld does NOT bump consecutiveEmptyOffloads.
        val latchWrites = mutableListOf<ByteArray>()
        val (latchClient, _) = captureHistoryClient(latchWrites)
        setField(latchClient, "consecutiveAutoContinues", 24)
        setField(latchClient, "lastBackfillAtMs", -86_400_000L)
        sync(latchClient, BackfillTrigger.PERIODIC)
        assertEquals("PERIODIC trigger must reset consecutiveAutoContinues to 0", 0, field(latchClient, "consecutiveAutoContinues"))
        BleTestAccess.invokeMethod(latchClient, "exitBackfilling", arrayOf(String::class.java), "HISTORY_COMPLETE")

        setField(latchClient, "consecutiveAutoContinues", 24)
        setField(latchClient, "lastBackfillAtMs", -86_400_000L)
        sync(latchClient, BackfillTrigger.MANUAL)
        assertEquals("MANUAL trigger must reset consecutiveAutoContinues to 0", 0, field(latchClient, "consecutiveAutoContinues"))

        val emptyBefore = latchClient.assembly.diagnostics.consecutiveEmptyOffloads
        latchClient.assembly.history.sync.totals.firstHeldBecause = "frameMissed"
        latchClient.assembly.history.backfilling = true
        BleTestAccess.invokeMethod(latchClient, "exitBackfilling", arrayOf(String::class.java), "timeout")
        assertEquals("held attempt must NOT increment consecutiveEmptyOffloads", emptyBefore, latchClient.assembly.diagnostics.consecutiveEmptyOffloads)
    }
}
