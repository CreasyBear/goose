package com.noop.ble.gatt

import android.annotation.SuppressLint
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.os.Build

/**
 * Production [GattOps]: a straight delegate to a live [BluetoothGatt]. The TIRAMISU+/legacy branch
 * for the value-bearing write/descriptor calls lives here (one place) so the client call sites read
 * uniformly. Module-internal in `:ble-gatt` (`RC-H4 Wave 2`).
 */
@SuppressLint("MissingPermission")
internal class RealGattOps(private val gatt: BluetoothGatt) : GattOps {

    @Volatile
    override var lastWriteStatus: Int? = null
        private set

    override fun writeCharacteristicCompat(
        ch: BluetoothGattCharacteristic,
        value: ByteArray,
        writeType: Int,
    ): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val status = gatt.writeCharacteristic(ch, value, writeType)
            lastWriteStatus = status
            status == BluetoothGatt.GATT_SUCCESS
        } else {
            lastWriteStatus = null
            @Suppress("DEPRECATION")
            run {
                ch.writeType = writeType
                ch.value = value
                gatt.writeCharacteristic(ch)
            }
        }

    override fun writeDescriptorCompat(
        descriptor: BluetoothGattDescriptor,
        value: ByteArray,
    ): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeDescriptor(descriptor, value) == BluetoothGatt.GATT_SUCCESS
        } else {
            @Suppress("DEPRECATION")
            run {
                descriptor.value = value
                gatt.writeDescriptor(descriptor)
            }
        }

    override fun readCharacteristicCompat(ch: BluetoothGattCharacteristic): Boolean =
        gatt.readCharacteristic(ch)

    override fun setCharacteristicNotificationCompat(
        ch: BluetoothGattCharacteristic,
        enable: Boolean,
    ): Boolean = gatt.setCharacteristicNotification(ch, enable)

    override fun requestMtuCompat(mtu: Int): Boolean = gatt.requestMtu(mtu)
    override fun readRemoteRssiCompat(): Boolean = gatt.readRemoteRssi()
    override fun discoverServicesCompat(): Boolean = gatt.discoverServices()
    override fun requestConnectionPriorityCompat(priority: Int): Boolean = gatt.requestConnectionPriority(priority)
    override fun setPreferredPhyCompat(txPhy: Int, rxPhy: Int, phyOptions: Int) =
        gatt.setPreferredPhy(txPhy, rxPhy, phyOptions)
}
