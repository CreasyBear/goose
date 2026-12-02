package com.noop.ble.gatt

import android.bluetooth.BluetoothGatt
import android.os.Handler
import android.os.SystemClock
import com.noop.ble.clock.LinkClock
import java.util.UUID

/**
 * Callback-bearing GATT operation kinds serialized by [GattQueue].
 */
enum class GattOpKind {
    MTU,
    DISCOVERY,
    READ,
    BATTERY,
    RSSI,
    LOCAL_WRITE,
}

/**
 * Public GATT operation queue contract exported by `:ble-gatt` (`RC-H4 Wave 2`).
 *
 * Enforces single-active callback-bearing operation admission, bounded MTU settle/timeout
 * ordering, silent-read suppression, and generation-scoped retirement. Concrete implementation
 * [GattOperationQueue] is module-internal.
 */
interface GattQueue {
    val activeKind: GattOpKind?
    val callbackHandler: Handler

    fun selectOwner(id: String?, address: String)
    fun allowsRead(uuid: UUID? = null): Boolean
    fun defer(key: Any, action: () -> Unit): Boolean
    fun submit(
        gatt: BluetoothGatt,
        generation: Int,
        kind: GattOpKind,
        attribute: Any?,
        timeoutMs: Long,
        operation: () -> Boolean,
    ): Boolean

    fun negotiateMtu(gatt: BluetoothGatt, generation: Int, operation: () -> Boolean)
    fun mtuResult(gatt: BluetoothGatt, generation: Int, adequate: Boolean)
    fun complete(gatt: BluetoothGatt, generation: Int, kind: GattOpKind, attribute: Any? = null): Boolean
    fun wake()
    fun reset()

    companion object {
        const val TIMEOUT_MS = 12_000L
        const val MTU_SETTLE_MS = 1_500L
        const val MTU_TIMEOUT_MS = 20_000L
        const val BUSY_WINDOW_MS = 30_000L

        fun create(
            handler: Handler,
            writeOrDescriptorActive: () -> Boolean,
            retire: (BluetoothGatt, Int) -> Unit,
            clock: LinkClock = LinkClock(SystemClock::elapsedRealtime),
            onOptionalReadTimeout: (BluetoothGatt, Int, GattOpKind) -> Unit = { _, _, _ -> },
        ): GattQueue = GattOperationQueue(handler, writeOrDescriptorActive, retire, clock, onOptionalReadTimeout)
    }
}
