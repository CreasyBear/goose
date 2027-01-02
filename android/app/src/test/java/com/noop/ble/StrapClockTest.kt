package com.noop.ble

import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.os.Looper
import com.noop.ble.gatt.GattOps
import com.noop.ble.link.LinkInput
import com.noop.core.CoreBle
import com.noop.prefs.NoopPrefs
import com.noop.protocol.CommandNumber
import com.noop.protocol.DeviceFamily
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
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
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowLooper

/**
 * The strap's clock is set only after the strap said its time and the core said to set it. The client, its queue and its
 * frames are the app's own; only the radio and the core's answer are the test's. The answers are the core's own JSON, and
 * the core's tests hold what it answers to which clock (`StrapSyncTests`).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class StrapClockTest {
    private val address = "AA:BB:CC:DD:EE:FF"
    private val writes = mutableListOf<ByteArray>()
    private val asked = mutableListOf<Long?>()
    private var answer = """{"answer":"leave"}"""

    private val twoHoursBehind = """{"answer":"askFirst","differenceSec":7200,"question":{"title":"t","body":"b",""" +
        """"setLabel":"s","keepLabel":"k"}}"""

    private fun get(c: WhoopBleClient, name: String) = BleTestAccess.getField<Any?>(c, name)
    private fun set(c: WhoopBleClient, name: String, value: Any?) = BleTestAccess.setField(c, name, value)

    private fun link(family: DeviceFamily, clearPrefs: Boolean = true): WhoopBleClient {
        val ctx = RuntimeEnvironment.getApplication()
        if (clearPrefs) NoopPrefs.of(ctx).edit().clear().commit()
        val c = WhoopBleClient(ctx, bleLooper = Looper.getMainLooper())
        set(c, "gatt", Shadow.newInstanceOf(BluetoothGatt::class.java))
        set(c, "gattOps", Radio(writes))
        set(c, "cmdCharacteristic", BluetoothGattCharacteristic(UUID.randomUUID(), 0, 0))
        set(c, "connectedFamily", family)
        set(c, "lastDevice", BluetoothAdapter.getDefaultAdapter().getRemoteDevice(address))
        @Suppress("UNCHECKED_CAST")
        val state = get(c, "_state") as MutableStateFlow<LiveState>
        c.assembly.linkEvent(LinkInput.DirectConnect(false))
        c.assembly.linkEvent(LinkInput.GattConnected)
        state.value = state.value.copy(connected = true, bonded = true)
        c.assembly.commands.strapClock.askCore = { strapSec, _, _, _ ->
            synchronized(asked) { asked += strapSec }
            CoreBle.parseClockAnswer(answer)
        }
        writes.clear()
        return c
    }

    /**
     * Lets every queued write go out, and what the core's answer leads to on the other thread. The phone confirms each write
     * at once, as Android does: one that is left open for as long as the queue waits ends the link, and the question with it.
     */
    private fun WhoopBleClient.run(seconds: Long = 0) {
        fun settle(looks: Int) = repeat(looks) {
            Thread.sleep(5)
            ShadowLooper.idleMainLooper()
            while (get(this, "writeInFlight") == true) {
                (get(this, "gattCallback") as BluetoothGattCallback).onCharacteristicWrite(
                    get(this, "gatt") as BluetoothGatt, get(this, "expectedWrite") as BluetoothGattCharacteristic,
                    BluetoothGatt.GATT_SUCCESS,
                )
                ShadowLooper.idleMainLooper()
            }
        }
        settle(looks = 20)
        for (second in 1..seconds) {
            ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS)
            settle(looks = 1)
        }
        settle(looks = 20)
    }

    private fun opcodes(c: WhoopBleClient): List<Int> {
        val at = if (get(c, "connectedFamily") == DeviceFamily.WHOOP5) 10 else 6
        return writes.map { it[at].toInt() and 0xFF }
    }

    private fun sets(c: WhoopBleClient) = opcodes(c).count { it == CommandNumber.SET_CLOCK.rawValue }

    /** The strap's answer to GET_CLOCK as a 5/MG sends it, through the app's own frame reader. */
    private fun WhoopBleClient.strapSays(seconds: Long) = assembly.handleFrame(
        SyntheticStrap.sealInner(byteArrayOf(36, 1, 11, 1, 1) + ByteArray(4) { (seconds shr (8 * it)).toByte() }),
    )

    @Test
    fun `nothing sets the clock before the strap has said its time`() {
        val c = link(DeviceFamily.WHOOP5)
        c.assembly.readStrapClock()
        c.run()
        assertEquals(listOf(CommandNumber.GET_CLOCK.rawValue), opcodes(c))
        assertFalse(c.send(CommandNumber.SET_CLOCK, ByteArray(8)))
        c.run()
        assertEquals(0, sets(c))
        assertTrue(asked.isEmpty())
    }

    @Test
    fun `a clock the core says to set is set once, also when the strap does not take it`() {
        val c = link(DeviceFamily.WHOOP5)
        answer = """{"answer":"set","differenceSec":42}"""
        c.assembly.readStrapClock()
        c.strapSays(1_800_000_000L)
        c.run()
        assertEquals(listOf<Long?>(1_800_000_000L), asked)
        assertEquals(1, sets(c))
        // The read after the set still finds it off.
        c.run(seconds = 4)
        c.strapSays(1_800_000_004L)
        c.run()
        assertEquals(2, asked.size)
        assertEquals(1, sets(c))
        assertNull("the strap has not taken it, so the page does not say that it was set",
            lastStrapClockSet(RuntimeEnvironment.getApplication(), address))
    }

    @Test
    fun `a set clock is confirmed by the strap, also on the next link`() {
        val c = link(DeviceFamily.WHOOP5)
        answer = """{"answer":"set","differenceSec":42}"""
        c.assembly.readStrapClock()
        c.strapSays(1_800_000_000L)
        c.run()
        val app = RuntimeEnvironment.getApplication()
        assertEquals("sent, and no more is known", false, lastStrapClockSet(app, address)?.isConfirmed)

        // The link broke before the strap was read again.
        val next = link(DeviceFamily.WHOOP5, clearPrefs = false)
        answer = """{"answer":"leave"}"""
        next.assembly.readStrapClock()
        next.strapSays(1_800_000_100L)
        next.run()
        assertEquals(true, lastStrapClockSet(app, address)?.isConfirmed)
        assertEquals("a set of an earlier version was not confirmed either", false, StrapClockSet.parse("1800000000|42|false")?.isConfirmed)
    }

    @Test
    fun `a strap that stays silent keeps its clock`() {
        val c = link(DeviceFamily.WHOOP5)
        answer = """{"answer":"notRead","askAgain":false}"""
        c.assembly.readStrapClock()
        c.run(seconds = 11)
        assertEquals(listOf<Long?>(null), asked)
        assertEquals(0, sets(c))
        assertNull(c.clockQuestion.value)
    }

    @Test
    fun `more than an hour off waits for the user, and no is kept for the next link`() {
        val c = link(DeviceFamily.WHOOP5)
        answer = twoHoursBehind
        c.assembly.readStrapClock()
        c.strapSays(1_800_000_000L)
        c.run(seconds = 60)
        assertEquals(0, sets(c))
        assertEquals(false, c.clockQuestion.value?.leftSo)
        c.answerClockQuestion(set = false)
        c.run(seconds = 60)
        assertEquals(0, sets(c))
        assertEquals(true, c.clockQuestion.value?.leftSo)

        val next = link(DeviceFamily.WHOOP5, clearPrefs = false)
        next.assembly.readStrapClock()
        next.strapSays(1_800_000_100L)
        next.run()
        assertEquals("not asked again", true, next.clockQuestion.value?.leftSo)
        assertEquals(0, sets(next))
    }

    @Test
    fun `yes sets it after the sync, not during it`() {
        val c = link(DeviceFamily.WHOOP5)
        answer = twoHoursBehind
        c.assembly.readStrapClock()
        c.strapSays(1_800_000_000L)
        c.run()
        set(c, "backfillStarted", true)
        set(c, "backfilling", true)
        c.answerClockQuestion(set = true)
        c.run(seconds = 60)
        assertEquals(0, sets(c))
        set(c, "backfilling", false)
        answer = """{"answer":"leave"}"""
        c.run(seconds = 11)
        assertEquals(1, sets(c))
        assertNull(c.clockQuestion.value)
        assertEquals(true, lastStrapClockSet(RuntimeEnvironment.getApplication(), address)?.byUser)
    }

    /** The alarm waits for this answer, and for nothing longer than the strap needs to give one. */
    @Test
    fun `who waits for the clock hears the strap's own word, or that it has none`() {
        val c = link(DeviceFamily.WHOOP4)
        val heard = mutableListOf<Long?>()
        answer = """{"answer":"leave"}"""
        c.assembly.withStrapClock { heard += it }
        c.run()
        assertEquals("not before the strap has said it", emptyList<Long?>(), heard)
        c.assembly.onStrapClockRead(1_800_000_000L, 1_800_000_000L)
        c.run()
        assertEquals(listOf<Long?>(0L), heard)

        // The phone's own clock went ahead by two hours on the same link.
        answer = twoHoursBehind
        c.assembly.withStrapClock { heard += it }
        c.run()
        assertEquals("not the word from before", listOf<Long?>(0L), heard)
        c.assembly.onStrapClockRead(1_800_000_060L, 1_800_007_260L)
        c.run()
        assertEquals("also a difference that the user left so", listOf<Long?>(0L, 7_200L), heard)
        assertEquals("and no clock is set for it", 0, sets(c))

        val silent = link(DeviceFamily.WHOOP4)
        heard.clear()
        answer = """{"answer":"notRead","askAgain":false}"""
        silent.assembly.readStrapClock()
        silent.run(seconds = 11)
        val asked = opcodes(silent).count { it == CommandNumber.GET_CLOCK.rawValue }
        silent.assembly.withStrapClock { heard += it }
        silent.run(seconds = 11)
        assertEquals("a strap that was silent is asked anew", 2 * asked, opcodes(silent).count { it == CommandNumber.GET_CLOCK.rawValue })
        assertEquals(listOf<Long?>(null), heard)
    }

    /** The command that sets the clock says nothing about what the strap made of it. */
    @Test
    fun `who waits while the clock is set hears what the strap says after it`() {
        val c = link(DeviceFamily.WHOOP5)
        val heard = mutableListOf<Long?>()
        answer = """{"answer":"set","differenceSec":42}"""
        c.assembly.withStrapClock { heard += it }
        c.strapSays(1_800_000_000L)
        c.run()
        assertEquals(1, sets(c))
        c.assembly.withStrapClock { heard += it }
        c.run()
        assertEquals("sent is not taken", emptyList<Long?>(), heard)
        c.run(seconds = 4)
        c.strapSays(1_800_000_004L)
        c.run()
        assertEquals("the strap did not take it", listOf<Long?>(42L, 42L), heard)
    }

    private class Radio(val writes: MutableList<ByteArray>) : GattOps {
        override fun writeCharacteristicCompat(ch: BluetoothGattCharacteristic, value: ByteArray, writeType: Int): Boolean {
            writes += value.copyOf(); return true
        }
        override fun writeDescriptorCompat(descriptor: BluetoothGattDescriptor, value: ByteArray) = true
        override fun readCharacteristicCompat(ch: BluetoothGattCharacteristic) = true
        override fun setCharacteristicNotificationCompat(ch: BluetoothGattCharacteristic, enable: Boolean) = true
        override fun requestMtuCompat(mtu: Int) = true
        override fun readRemoteRssiCompat() = true
        override fun discoverServicesCompat() = true
        override fun requestConnectionPriorityCompat(priority: Int) = true
        override fun setPreferredPhyCompat(txPhy: Int, rxPhy: Int, phyOptions: Int) {}
    }
}
