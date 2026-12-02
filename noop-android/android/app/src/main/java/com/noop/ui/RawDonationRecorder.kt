package com.noop.ui

import android.content.Context
import com.noop.ble.WhoopBleClient
import com.noop.core.CoreRawDonation
import com.noop.testcentre.ImuSessionFileStore
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/**
 * Records the donation windows during a workout. The Android twin of `RawDonationRecorder` on Apple,
 * and like it, it decides nothing: the window plan, the package and the upload all come from the core.
 *
 * - It does not arm itself. `begin` asks the core for a plan and gets null for a sport nobody ticked.
 * - It does not send. A finished recording becomes a pending donation and waits for a press.
 * - It stops when the strap is gone, rather than waiting through a dropout with the producer armed.
 *
 * What nobody has measured yet: whether a 100 Hz raw stream during a workout disturbs live heart rate
 * or the history offload. The page says so, and that is why nothing is ticked by default.
 */
object RawDonationRecorder {
    internal data class Window(val start: Double, val duration: Double)

    @Volatile private var windows: List<Window> = emptyList()
    /** The donation being recorded. The workout timer reads it on a worker thread; the workout ends on main. */
    private val active = AtomicReference<String?>()
    internal val activeId get() = active.get()
    private var sport: String = ""
    private var recordingSince: Long = 0
    private var recordedMs: Long = 0
    @Volatile private var armed = false

    /** Called when a workout starts. Returns quietly when this sport was not ticked. */
    fun begin(sport: String, expectedSeconds: Double = 2700.0) {
        val answer = CoreRawDonation.plan(sport, expectedSeconds)
        val array = runCatching { JSONArray(answer ?: "null") }.getOrNull()
        if (array == null || array.length() == 0) {
            reset()
            return
        }
        open(sport, (0 until array.length()).mapNotNull { index ->
            val row = array.optJSONObject(index) ?: return@mapNotNull null
            Window(row.optDouble("start"), row.optDouble("duration"))
        })
    }

    internal fun open(sport: String, plan: List<Window>) {
        reset()
        windows = plan
        this.sport = sport
        active.set("donation-" + UUID.randomUUID().toString().take(8))
    }

    /** One second of the workout. Opens and closes the windows against the strap. */
    fun tick(elapsedSeconds: Double, ble: WhoopBleClient, strapConnected: Boolean) {
        val id = active.get() ?: return
        val wants = strapConnected && windows.any {
            elapsedSeconds >= it.start && elapsedSeconds < it.start + it.duration
        }
        if (wants && !armed) {
            // The start is decided on the BLE looper. A workout that ended first is refused there, and one
            // that ends after it is stopped by `finish`, so this thread only records what it still owns.
            if (!ble.startGroundTruthImuCapture(id) { active.get() == id } || active.get() != id) return
            recordingSince = System.currentTimeMillis()
            armed = true
        } else if (!wants && armed) {
            close(ble, id)
        }
    }

    /** Called when the workout ends. Leaves a pending donation when a window actually recorded. */
    fun finish(context: Context, ble: WhoopBleClient, family: String, firmware: String?) {
        // The donation ends before anything else, which refuses a start still queued for the BLE looper. The
        // stop is sent whether or not the timer thread has seen its start succeed: a start that never took
        // the lease owns nothing, and its stop writes nothing.
        val id = active.getAndSet(null) ?: return reset()
        close(ble, id)
        val seconds = (recordedMs / 1000L).toInt()
        if (seconds >= 30) {
            val store = ImuSessionFileStore(context)
            val payload = payload(store, id)
            CoreRawDonation.record(id, sport, seconds, payload.size, family, firmware)
            // The bytes stay on the phone until the wearer presses send on the donation page.
            RawDonationCapture.payloadProvider = { wanted ->
                if (wanted == id) payload(ImuSessionFileStore(context), id) else ByteArray(0)
            }
        }
        reset()
    }

    /** Called when the workout is discarded. Ends the donation and stops its capture, keeping nothing. */
    fun discard(ble: WhoopBleClient) {
        active.getAndSet(null)?.let { close(ble, it) }
        reset()
    }

    private fun payload(store: ImuSessionFileStore, id: String): ByteArray {
        val segments = runCatching { store.exportSegments(id, 0L, Long.MAX_VALUE / 2) }.getOrDefault(emptyList())
        var out = ByteArray(0)
        segments.forEach { out += it.data }
        return out
    }

    private fun close(ble: WhoopBleClient, id: String) {
        if (recordingSince > 0) recordedMs += System.currentTimeMillis() - recordingSince
        recordingSince = 0
        armed = false
        ble.stopGroundTruthImuCapture(id)
    }

    private fun reset() {
        windows = emptyList()
        active.set(null)
        sport = ""
        recordingSince = 0
        recordedMs = 0
        armed = false
    }
}

internal object RawDonationCapture {
    @Volatile var payloadProvider: ((String) -> ByteArray)? = null

    fun payloadBase64(id: String): String {
        val bytes = payloadProvider?.invoke(id) ?: ByteArray(0)
        return android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
    }
}
