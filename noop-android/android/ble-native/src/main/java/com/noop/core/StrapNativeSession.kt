package com.noop.core

/**
 * Identity token for an active application strap selection epoch.
 *
 * Distinct instances are minted on every authoritative selection commit, even when re-selecting
 * the same device ID, so reference equality (`===`) detects interleaved switches.
 */
class StrapActiveSelection internal constructor(val id: String?)

/** Identity token for the active native frame writer; a store reopen or writer switch mints a new token. */
class StrapFrameWriter internal constructor(val id: String)

data class StrapReceiptOwner(val id: String, val writer: StrapFrameWriter?)

data class StrapLiveFrameOwner(val deviceId: String, val offeredToCore: Boolean)

/**
 * Public scoped native strap-session surface exported by `:ble-native` (`RC-H4 Wave 2`).
 *
 * Supplies writer selection, live frame ingress, and scoped history attempt begin/frame/end/await/close
 * operations to `:ble-offload`, `:ble-control`, and `:app` BLE adapters without exposing raw JNI calls.
 */
object StrapNativeSession {
    val running: Boolean
        get() = CoreShadow.running

    val activeSelection: StrapActiveSelection
        get() = CoreShadow.activeSelection

    fun followActive(activeId: String, publishSampleIds: () -> Unit = {}) =
        CoreShadow.followActive(activeId, publishSampleIds)

    fun attributeSource(id: String, selection: StrapActiveSelection, updateBle: () -> Unit): Boolean =
        CoreShadow.attributeSource(id, selection, updateBle)

    fun family(whoop5: Boolean) = CoreShadow.family(whoop5)

    fun clock(device: Long, wall: Long) = CoreShadow.clock(device, wall)

    fun <T> withFrameWriter(block: (StrapFrameWriter?) -> T): T =
        CoreShadow.withFrameWriter(block)

    fun captureReceiptOwner(readOwner: () -> String): StrapReceiptOwner =
        CoreShadow.captureReceiptOwner(readOwner)

    fun offerLive(
        frame: ByteArray,
        receivedAtSec: Long,
        eligible: Boolean,
        receipt: StrapReceiptOwner,
        send: ((ByteArray, Long) -> Boolean)? = null,
    ): StrapLiveFrameOwner = if (send != null) {
        CoreShadow.offerLive(frame, receivedAtSec, eligible, receipt, send)
    } else {
        CoreShadow.offerLive(frame, receivedAtSec, eligible, receipt)
    }

    fun liveFrame(frame: ByteArray, receivedAtSec: Long): Boolean =
        CoreShadow.liveFrame(frame, receivedAtSec)

    fun offloadBegin(continuedAfterRows: Boolean): Boolean =
        CoreShadow.offloadBegin(continuedAfterRows)

    fun offloadFrame(frame: ByteArray) = CoreShadow.offloadFrame(frame)

    fun beginAttempt(attempt: Long, continued: Boolean): Boolean =
        CoreShadow.beginAttempt(attempt, continued)

    fun offerAttemptFrame(attempt: Long, frame: ByteArray): Boolean =
        CoreShadow.offerAttemptFrame(attempt, frame)

    fun offerAttemptEnd(attempt: Long, receipt: Long, frame: ByteArray): Boolean =
        CoreShadow.offerAttemptEnd(attempt, receipt, frame)

    fun awaitReceipt(attempt: Long, receipt: Long, timeoutMs: Long): Boolean =
        CoreShadow.awaitReceipt(attempt, receipt, timeoutMs)

    fun offloadEnded(attempt: Long) = CoreShadow.offloadEnded(attempt)

    fun flush() = CoreShadow.flush()

    fun resetTally() = CoreShadow.resetTally()
}
