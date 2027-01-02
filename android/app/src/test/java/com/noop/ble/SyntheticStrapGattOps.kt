package com.noop.ble

import com.noop.ble.gatt.GattOps

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.os.Handler
import android.os.Looper
import java.util.UUID

/**
 * Fake [GattOps] backed by a [SyntheticStrap] (wo-sim-core). The client's writes go to the strap; what the
 * strap answers is delivered, on the main looper, to the client's real `BluetoothGattCallback`:
 * write completions via `onCharacteristicWrite`, CCCD writes via `onDescriptorWrite`, 0x2A37 via
 * `onCharacteristicChanged`. Once the client enables notifications on 0x2A37 the strap ticks every
 * [SyntheticStrap.TICK_MS] of the main looper's clock, so a Robolectric test advances it with
 * `ShadowLooper.idleMainLooper`. Nothing leaves the JVM.
 *
 * [characteristics] must hold every characteristic the client will write or subscribe, keyed by uuid.
 */
internal class SyntheticStrapGattOps(
    val strap: SyntheticStrap,
    private val gatt: BluetoothGatt,
    private val callback: BluetoothGattCallback,
    private val characteristics: Map<UUID, BluetoothGattCharacteristic>,
    looper: Looper = Looper.getMainLooper(),
) : GattOps {

    private val handler = Handler(looper)
    private var stopped = false

    init {
        // An attached synthetic peripheral reports the connection-event MTU independently of requestMtu.
        handler.post { if (!stopped) callback.onMtuChanged(gatt, 247, BluetoothGatt.GATT_SUCCESS) }
    }

    val writes = mutableListOf<ByteArray>()
    val writesWithType = mutableListOf<Pair<ByteArray, Int>>()
    var refuseWrite: ((ByteArray) -> Boolean)? = null
    var completeNoResponseWrites = true

    /** What a characteristic read does. Unscripted reads are accepted and never answered. */
    sealed class Read {
        class Value(val text: String) : Read()
        class Fail(val status: Int) : Read()
        /** The stack turns the read away: `readCharacteristic` returns false. */
        object Rejected : Read()
        object Silent : Read()
    }
    var reads: Map<UUID, Read> = emptyMap()
    /** Every read the client asked for, in order, accepted or not. */
    val readAttempts = mutableListOf<UUID>()

    /** Characteristics whose CCCD write is accepted and never completed; the test delivers it by hand. */
    var withheldDescriptors: Set<UUID> = emptySet()
    val descriptorWrites = mutableListOf<UUID>()
    val descriptorWriteValues = mutableListOf<Pair<UUID, List<Byte>>>()
    val notificationChanges = mutableListOf<Pair<UUID, Boolean>>()

    private fun deliver(events: List<SyntheticStrap.StrapEvent>) {
        if (stopped) return
        for (e in events) when (e) {
            is SyntheticStrap.StrapEvent.WriteCompleted ->
                callback.onCharacteristicWrite(gatt, characteristics.getValue(e.charUuid), e.status)
            is SyntheticStrap.StrapEvent.Notification ->
                callback.onCharacteristicChanged(gatt, characteristics.getValue(e.charUuid), e.value)
        }
    }

    private var tickScheduled = false

    private val tick = object : Runnable {
        override fun run() {
            if (stopped) return
            deliver(strap.advance(SyntheticStrap.TICK_MS))
            if (!stopped) handler.postDelayed(this, SyntheticStrap.TICK_MS)
        }
    }

    /** Stop the repeating tick and suppress further automatic deliveries (for multi-link tests). */
    fun stop() {
        stopped = true
        handler.removeCallbacks(tick)
    }

    private fun ensureTickScheduled() {
        if (!stopped && !tickScheduled) {
            tickScheduled = true
            handler.postDelayed(tick, SyntheticStrap.TICK_MS)
        }
    }

    override fun writeCharacteristicCompat(ch: BluetoothGattCharacteristic, value: ByteArray, writeType: Int): Boolean {
        if (refuseWrite?.invoke(value) == true) return false
        val copy = value.copyOf()
        writes += copy
        writesWithType += copy to writeType
        val baseMs = strap.currentTimeMs
        val scripted = strap.onWrite(ch.uuid, value)
        val events = if (completeNoResponseWrites || writeType != BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE) {
            scripted
        } else {
            scripted.filterNot { it is SyntheticStrap.StrapEvent.WriteCompleted }
        }
        val (immediate, delayed) = events.partition { it.atMs <= baseMs }
        if (immediate.isNotEmpty()) handler.post { deliver(immediate) }
        for (e in delayed) {
            val delayMs = (e.atMs - baseMs).coerceAtLeast(1L)
            handler.postDelayed({ deliver(listOf(e)) }, delayMs)
        }
        if (strap.historyModel?.nextDueMs() != null) {
            ensureTickScheduled()
        }
        return true
    }

    override fun writeDescriptorCompat(descriptor: BluetoothGattDescriptor, value: ByteArray): Boolean {
        if (descriptor.characteristic.uuid == SyntheticStrap.HR_MEASUREMENT_CHAR &&
            value.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
        ) {
            strap.enableHeartRate()
            ensureTickScheduled()
        }
        descriptorWrites += descriptor.characteristic.uuid
        descriptorWriteValues += descriptor.characteristic.uuid to value.toList()
        if (descriptor.characteristic.uuid in withheldDescriptors) return true
        handler.post { callback.onDescriptorWrite(gatt, descriptor, BluetoothGatt.GATT_SUCCESS) }
        return true
    }

    override fun readCharacteristicCompat(ch: BluetoothGattCharacteristic): Boolean {
        readAttempts += ch.uuid
        when (val r = reads[ch.uuid]) {
            null, Read.Silent -> Unit
            Read.Rejected -> return false
            is Read.Value -> handler.post { callback.onCharacteristicRead(gatt, ch, r.text.toByteArray(), BluetoothGatt.GATT_SUCCESS) }
            is Read.Fail -> handler.post { callback.onCharacteristicRead(gatt, ch, ByteArray(0), r.status) }
        }
        return true
    }
    override fun setCharacteristicNotificationCompat(ch: BluetoothGattCharacteristic, enable: Boolean): Boolean {
        notificationChanges += ch.uuid to enable
        return true
    }
    override fun requestMtuCompat(mtu: Int) = handler.postDelayed({
        if (!stopped) callback.onMtuChanged(gatt, mtu, BluetoothGatt.GATT_SUCCESS)
    }, 16_000L)
    override fun readRemoteRssiCompat() = handler.post { callback.onReadRemoteRssi(gatt, -55, BluetoothGatt.GATT_SUCCESS) }
    override fun discoverServicesCompat() = handler.post { callback.onServicesDiscovered(gatt, BluetoothGatt.GATT_SUCCESS) }
    override fun requestConnectionPriorityCompat(priority: Int) = true
    override fun setPreferredPhyCompat(txPhy: Int, rxPhy: Int, phyOptions: Int) {}
}
