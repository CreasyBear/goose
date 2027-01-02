package com.noop.ble

import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothGatt
import android.os.Looper
import com.noop.core.CoreBle.ClockAnswer
import com.noop.core.CoreRecord
import com.noop.core.CoreRuntime
import com.noop.core.StrapNativeSession
import com.noop.data.PairedDeviceRow
import com.noop.protocol.DeviceFamily
import com.noop.protocol.StandardHrContact
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowLooper

/** With two straps, nothing of one is filed under the other. The client's own rows and receipts; the device list is the test's. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class StrapIdentityTest {
    private val address = "AA:BB:CC:DD:EE:FF"

    private val core = LiveStoreStandIn()

    @Before fun takeReadings() { CoreRecord.callSeam = core::answer }

    @After fun tearDown() {
        CoreRecord.callSeam = null
        CoreRuntime.resetScopeForTest()
    }

    private fun entry(id: String, at: String?) = PairedDeviceRow(
        id = id, brand = "WHOOP", model = "", nickname = null, peripheralId = at,
        sourceKind = "ble", capabilities = "", status = "paired", addedAt = 0, lastSeenAt = 0,
    )

    /** The strap at [address] is on the link while the user's active strap is "b". */
    private fun client(): Pair<WhoopBleClient, BluetoothGatt> {
        CoreRuntime.resetScopeForTest(started = true, invoker = { """{"ok":true}""" })
        StrapNativeSession.followActive("b")
        val c = WhoopBleClient(RuntimeEnvironment.getApplication(), deviceId = "b", bleLooper = Looper.getMainLooper())
        val gatt = Shadow.newInstanceOf(BluetoothGatt::class.java)
        BluetoothGatt::class.java.getDeclaredField("mDevice").apply { isAccessible = true }
            .set(gatt, BluetoothAdapter.getDefaultAdapter().getRemoteDevice(address))
        BleTestAccess.setField(c, "gatt", gatt)
        BleTestAccess.setField(c, "connectedFamily", DeviceFamily.WHOOP5)
        @Suppress("UNCHECKED_CAST")
        val state = BleTestAccess.getField<Any?>(c, "_state") as MutableStateFlow<LiveState>
        state.value = state.value.copy(connected = true)
        return c to gatt
    }

    private fun WhoopBleClient.beat(bpm: Int, atSec: Long) = assembly.ingestStandardHr(
        bpm, emptyList(), StandardHrContact.UNSUPPORTED, atSec * 1_000, DeviceFamily.WHOOP5, assembly.captureReceiptOwner().id,
    )

    /** The readings the core was given, by the strap they are filed under, once all of them are there. */
    private suspend fun WhoopBleClient.stored(): Map<String, List<Int>> {
        assembly.flushStandardHr()
        return core.straps().associateWith { core.bpm(it) }
    }

    @Test
    fun `another strap on the link keeps its own readings, though the user chose b`() = runBlocking {
        val (c, gatt) = client()
        c.assembly.adoptSourceIdentity(gatt) { listOf(entry("a", address), entry("b", "11:22:33:44:55:66")) }.join()
        ShadowLooper.idleMainLooper()
        c.beat(61, 1_760_000_000L)
        assertEquals(mapOf("a" to listOf(61)), c.stored())
        assertEquals("the choice stands", "b", StrapNativeSession.activeSelection.id)
        assertEquals("a", c.assembly.captureReceiptOwner().id)
    }

    @Test
    fun `readings wait while the device list cannot be read, and go to their strap once it can`() = runBlocking {
        val (c, gatt) = client()
        val opened = CompletableDeferred<Unit>()
        val lookup = c.assembly.adoptSourceIdentity(gatt) {
            opened.await()
            listOf(entry("a", address), entry("b", null))
        }
        c.beat(61, 1_760_000_000L)
        c.assembly.flushStandardHr()
        assertTrue("held", isWaitingStrap(c.waitingReadings().single().deviceId))
        assertTrue("not stored under b", core.asked.isEmpty())
        opened.complete(Unit)
        lookup.join()
        ShadowLooper.idleMainLooper()
        c.beat(62, 1_760_000_001L)
        assertEquals(mapOf("a" to listOf(61, 62)), c.stored())
    }

    /**
     * A strap that ran empty says its old time once, because Goose sets the clock right after (strap-21). The core keeps no reading
     * without its strap. So it hears this one again when the device list has said which strap it was, also after its link.
     */
    @Test
    fun `what a strap says about its clock before it has a name is told again under its name`() = runBlocking {
        for (isLinkOver in listOf(false, true)) {
            val (c, gatt) = client()
            val told = CopyOnWriteArrayList<Triple<Long?, Long, String?>>()
            c.assembly.commands.strapClock.askCore = { strapSec, phoneSec, strap, _ ->
                told += Triple(strapSec, phoneSec, strap)
                ClockAnswer.Leave
            }
            fun says(strapSec: Long, phoneSec: Long) {
                c.assembly.commands.strapClock.awaited = Any()
                c.assembly.onStrapClockRead(strapSec, phoneSec)
            }
            val opened = CompletableDeferred<Unit>()
            val lookup = c.assembly.adoptSourceIdentity(gatt) {
                opened.await()
                listOf(entry("a", address), entry("b", null))
            }
            says(50_000L, 1_760_000_000L)
            waitUntil("the core says what to do about the clock") { told.size == 1 }
            assertEquals("nobody guesses", Triple(50_000L, 1_760_000_000L, null), told.single())
            if (isLinkOver) c.assembly.teardownAfterGattFailure()
            opened.complete(Unit)
            lookup.join()
            waitUntil("the core has it with its strap") { told.size == 2 }
            assertEquals("as it was heard", Triple(50_000L, 1_760_000_000L, "a"), told.last())
            if (isLinkOver) continue
            says(1_760_000_004L, 1_760_000_004L)
            waitUntil("the clock is read again after it was set") { told.size == 3 }
            assertEquals(Triple(1_760_000_004L, 1_760_000_004L, "a"), told.last())
        }
    }

    /** Its history is stored under the id in use, so that is where its clock belongs. */
    @Test
    fun `the clock of a strap that is not in the list goes where its history goes`() = runBlocking {
        val (c, gatt) = client()
        val told = CopyOnWriteArrayList<String?>()
        c.assembly.commands.strapClock.askCore = { _, _, strap, _ ->
            told += strap
            ClockAnswer.Leave
        }
        c.assembly.adoptSourceIdentity(gatt) { listOf(entry("b", null)) }.join()
        ShadowLooper.idleMainLooper()
        c.assembly.commands.strapClock.awaited = Any()
        c.assembly.onStrapClockRead(50_000L, 1_760_000_000L)
        waitUntil("the core is asked") { told.isNotEmpty() }
        assertEquals(listOf<String?>(c.assembly.captureReceiptOwner().id), told)
    }

    @Test
    fun `one strap with two entries is the one the user chose`() = runBlocking {
        val (c, gatt) = client()
        c.selectWhoopTarget("b", address, repointSamples = false)
        c.assembly.adoptSourceIdentity(gatt) { listOf(entry("a", address), entry("b", address)) }.join()
        ShadowLooper.idleMainLooper()
        c.beat(61, 1_760_000_000L)
        assertEquals(mapOf("b" to listOf(61)), c.stored())
    }
}
