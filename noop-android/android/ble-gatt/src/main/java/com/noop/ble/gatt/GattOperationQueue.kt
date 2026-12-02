package com.noop.ble.gatt

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.SystemClock
import com.noop.ble.clock.LinkClock
import java.util.IdentityHashMap
import java.util.UUID

/** One callback-bearing operation owns the controller until completion or link retirement. */
internal class GattOperationQueue(
    private val handler: Handler,
    private val writeOrDescriptorActive: () -> Boolean,
    private val retire: (BluetoothGatt, Int) -> Unit,
    private val clock: LinkClock = LinkClock(SystemClock::elapsedRealtime),
    private val onOptionalReadTimeout: (BluetoothGatt, Int, GattOpKind) -> Unit = { _, _, _ -> },
) : GattQueue {
    companion object {
        const val TIMEOUT_MS = GattQueue.TIMEOUT_MS
        const val MTU_SETTLE_MS = GattQueue.MTU_SETTLE_MS
        const val MTU_TIMEOUT_MS = GattQueue.MTU_TIMEOUT_MS
        const val BUSY_WINDOW_MS = GattQueue.BUSY_WINDOW_MS
    }

    private var owner: Pair<String?, String>? = null
    private val silentReads = mutableMapOf<UUID?, Int>()

    override fun selectOwner(id: String?, address: String) {
        val next = id to address
        if (owner != next) {
            owner = next
            silentReads.clear()
        }
    }

    /** A null characteristic identifies the link RSSI poll. */
    override fun allowsRead(uuid: UUID?) = silentReads.getOrDefault(uuid, 0) < 2

    private class Request(
        val gatt: BluetoothGatt,
        val generation: Int,
        val kind: GattOpKind,
        val attribute: Any?,
    ) {
        val optionalRead = kind == GattOpKind.READ || kind == GattOpKind.BATTERY || kind == GattOpKind.RSSI
        /** T2-2: Periodic optional polls (`BATTERY` / `RSSI`) must never tear down a healthy GATT link
         *  on timeout — releasing the slot + incrementing [silentReads] keeps live streaming intact. */
        val nonFatalOptionalPoll = kind == GattOpKind.BATTERY || kind == GattOpKind.RSSI
        val pollKey = (attribute as? BluetoothGattCharacteristic)?.uuid
    }

    private var active: Request? = null
    override val activeKind: GattOpKind? get() = active?.kind
    private val waiting = linkedMapOf<Any, () -> Unit>()
    private var drainingKey: Any? = null
    private val arrivals = MtuCallbackHandler(handler.looper, clock)
    override val callbackHandler: Handler get() = arrivals

    private val retireActive = object : Runnable {
        override fun run() {
            val request = active ?: return
            val submittedAt = arrivals.submittedAt
            if (submittedAt != null && arrivals.hasQueuedCallbackThrough(submittedAt.elapsedMs + MTU_TIMEOUT_MS)) {
                handler.post(this)
                return
            }
            if (request.optionalRead) {
                silentReads[request.pollKey] = silentReads.getOrDefault(request.pollKey, 0) + 1
            }
            if (request.nonFatalOptionalPoll) {
                release()
                onOptionalReadTimeout(request.gatt, request.generation, request.kind)
                return
            }
            retire(request.gatt, request.generation)
        }
    }

    private val drain = Runnable {
        while (active == null && !writeOrDescriptorActive() && waiting.isNotEmpty()) {
            val key = waiting.keys.first()
            drainingKey = key
            try {
                waiting.remove(key)!!.invoke()
            } finally {
                drainingKey = null
            }
        }
    }

    override fun defer(key: Any, action: () -> Unit): Boolean {
        if (active == null && !writeOrDescriptorActive()) {
            if (waiting.isEmpty() || key == drainingKey) return false
            if (waiting.keys.first() == key) {
                waiting.remove(key)
                return false
            }
        }
        waiting.putIfAbsent(key, action)
        if (active == null && !writeOrDescriptorActive()) wake()
        return true
    }

    override fun submit(
        gatt: BluetoothGatt,
        generation: Int,
        kind: GattOpKind,
        attribute: Any?,
        timeoutMs: Long,
        operation: () -> Boolean,
    ): Boolean {
        check(active == null)
        val request = Request(gatt, generation, kind, attribute)
        active = request
        return submitActive(request, timeoutMs, operation)
    }

    private fun submitActive(request: Request, timeoutMs: Long, operation: () -> Boolean): Boolean {
        var accepted = false
        try {
            accepted = operation()
            return accepted
        } finally {
            if (active === request) {
                if (accepted) {
                    val submittedAt = arrivals.submittedAt
                    val delay = if (submittedAt == null) timeoutMs
                    else timeoutMs - (clock.elapsedMillis() - submittedAt.elapsedMs)
                    handler.postDelayed(retireActive, delay)
                } else {
                    release()
                }
            }
        }
    }

    private var delayedMtuRequest: Runnable? = null

    override fun negotiateMtu(gatt: BluetoothGatt, generation: Int, operation: () -> Boolean) {
        check(active == null)
        val request = Request(gatt, generation, GattOpKind.MTU, null)
        active = request
        val issue = Runnable {
            delayedMtuRequest = null
            arrivals.submit { submitActive(request, MTU_TIMEOUT_MS + 1, operation) }
        }
        delayedMtuRequest = issue
        handler.postDelayed(issue, MTU_SETTLE_MS)
    }

    override fun mtuResult(gatt: BluetoothGatt, generation: Int, adequate: Boolean) {
        val request = active ?: return
        if (request.kind != GattOpKind.MTU || request.gatt !== gatt || request.generation != generation) return
        val submittedAt = arrivals.submittedAt
        if (submittedAt == null) {
            if (adequate) release()
            return
        }
        val arrival = arrivals.currentArrival()
        if (arrival.sequence <= submittedAt.sequence) return
        if (arrival.elapsedMs - submittedAt.elapsedMs > MTU_TIMEOUT_MS) {
            handler.removeCallbacks(retireActive)
            retireActive.run()
            return
        }
        release()
    }

    override fun complete(gatt: BluetoothGatt, generation: Int, kind: GattOpKind, attribute: Any?): Boolean {
        val request = active ?: return false
        if (gatt !== request.gatt || generation != request.generation || kind != request.kind ||
            attribute !== request.attribute
        ) return false
        if (request.optionalRead) silentReads.remove(request.pollKey)
        release()
        return true
    }

    override fun wake() {
        if (waiting.isNotEmpty()) handler.post(drain)
    }

    private fun release() {
        delayedMtuRequest?.let(handler::removeCallbacks)
        delayedMtuRequest = null
        if (active?.kind == GattOpKind.MTU) arrivals.finish()
        handler.removeCallbacks(retireActive)
        active = null
        wake()
    }

    override fun reset() {
        waiting.clear()
        handler.removeCallbacks(drain)
        release()
    }
}

/** Records the framework's enqueue order on the binder thread, before actor timers can run.
 *  Only an issued MTU needs per-message receipts. Other traffic uses ordinary Handler delivery. */
private class MtuCallbackHandler(
    looper: Looper,
    private val clock: LinkClock,
) : Handler(looper) {
    data class Arrival(val sequence: Long, val elapsedMs: Long)

    private val beforeSubmission = Arrival(0, 0)
    private val queued = IdentityHashMap<Message, Arrival>()
    private var sequence = 0L
    private var delivering: Arrival? = null
    var submittedAt: Arrival? = null
        private set

    private fun stamp() = Arrival(++sequence, clock.elapsedMillis())

    fun submit(operation: () -> Unit) {
        synchronized(this) {
            submittedAt = stamp()
        }
        operation()
    }

    @Synchronized override fun sendMessageAtTime(msg: Message, uptimeMillis: Long): Boolean {
        if (submittedAt == null) return super.sendMessageAtTime(msg, uptimeMillis)
        queued[msg] = stamp()
        return super.sendMessageAtTime(msg, uptimeMillis).also { if (!it) queued.remove(msg) }
    }

    override fun dispatchMessage(msg: Message) {
        val previous = delivering
        delivering = synchronized(this) { queued.remove(msg) } ?: beforeSubmission
        try {
            super.dispatchMessage(msg)
        } finally {
            delivering = previous
        }
    }

    @Synchronized fun currentArrival() = delivering ?: stamp()
    @Synchronized fun hasQueuedCallbackThrough(deadlineMs: Long) = queued.values.any { it.elapsedMs <= deadlineMs }

    @Synchronized fun finish() {
        submittedAt = null
        queued.clear()
    }
}
