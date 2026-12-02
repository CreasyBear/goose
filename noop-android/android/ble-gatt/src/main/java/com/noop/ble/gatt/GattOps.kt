package com.noop.ble.gatt

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor

/**
 * Thin injectable indirection over the raw [BluetoothGatt] operations the BLE client calls.
 *
 * Production wires [platformGattOps] (delegating to module-internal [RealGattOps]). Unit tests
 * inject synthetic or fault-injecting fakes without referencing concrete Android GATT transport.
 */
interface GattOps {
    /** Raw Android 13+ write status from the most recent write attempt, or null pre-API 33 / in fakes. */
    val lastWriteStatus: Int? get() = null

    fun writeCharacteristicCompat(
        ch: BluetoothGattCharacteristic,
        value: ByteArray,
        writeType: Int,
    ): Boolean

    fun writeDescriptorCompat(
        descriptor: BluetoothGattDescriptor,
        value: ByteArray,
    ): Boolean

    fun readCharacteristicCompat(ch: BluetoothGattCharacteristic): Boolean
    fun setCharacteristicNotificationCompat(ch: BluetoothGattCharacteristic, enable: Boolean): Boolean
    fun requestMtuCompat(mtu: Int): Boolean
    fun readRemoteRssiCompat(): Boolean
    fun discoverServicesCompat(): Boolean
    fun requestConnectionPriorityCompat(priority: Int): Boolean
    fun setPreferredPhyCompat(txPhy: Int, rxPhy: Int, phyOptions: Int)
}

/** Default production [GattOps] factory exported by `:ble-gatt`. */
fun platformGattOps(gatt: BluetoothGatt): GattOps = RealGattOps(gatt)
