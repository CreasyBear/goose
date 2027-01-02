package com.noop.ble

import com.noop.core.StrapActiveSelection
import com.noop.protocol.DeviceFamily
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal enum class CaptureScreen { ECG, IMU }

/** Reserves one physical replacement for either an explicit manual sync or an owner-operated capture. */
internal class CapturePriorityReconnect {
    sealed interface Purpose {
        data class Capture(val screen: CaptureScreen) : Purpose
        data class Recovery(val trigger: BackfillTrigger, val owner: String, val selection: StrapActiveSelection,
                            val generation: Int, val family: DeviceFamily, val requireMg: Boolean, val peek: Boolean, val continues: Int) : Purpose
        data class Manual(val family: DeviceFamily, val requireMg: Boolean) : Purpose
    }
    private data class Request(val purpose: Purpose, val address: String, val old: Any, val generation: Int)
    private var request: Request? = null
    private var oldClosed = false
    private var replacement: Any? = null
    private val active = MutableStateFlow(false)
    val reserved = active.asStateFlow()

    private val recovering = MutableStateFlow(false)
    val backgroundRecovery = recovering.asStateFlow()

    fun reserve(screen: CaptureScreen, address: String, old: Any, generation: Int) =
        reserve(Purpose.Capture(screen), address, old, generation)

    fun reserveManual(family: DeviceFamily, requireMg: Boolean, address: String, old: Any, generation: Int) =
        reserve(Purpose.Manual(family, requireMg), address, old, generation)

    fun reserveRecovery(purpose: Purpose.Recovery, address: String, old: Any) =
        reserve(purpose, address, old, purpose.generation)

    /**
     * Atomically consumes a pending [Purpose.Recovery] bound to [handle] unless [shouldKeepWaiting]
     * returns true (for example, when MG variant attestation via DIS has not landed yet on a valid
     * replacement link before the replacement deadline).
     */
    @Synchronized fun takeRecovery(
        handle: Any?,
        shouldKeepWaiting: (Purpose.Recovery) -> Boolean = { false },
    ): Purpose.Recovery? {
        val recovery = request?.purpose as? Purpose.Recovery ?: return null
        if (replacement == null || handle !== replacement) return null
        if (shouldKeepWaiting(recovery)) return null
        clear()
        return recovery
    }

    @Synchronized fun transferToManual(family: DeviceFamily, requireMg: Boolean): Boolean {
        val current = request ?: return false
        if (current.purpose !is Purpose.Recovery) return false
        request = current.copy(purpose = Purpose.Manual(family, requireMg))
        recovering.value = false
        return true
    }

    @Synchronized private fun reserve(purpose: Purpose, address: String, old: Any, generation: Int): Boolean {
        if (request != null) return false
        request = Request(purpose, address, old, generation)
        recovering.value = purpose is Purpose.Recovery
        active.value = true
        return true
    }

    @Synchronized fun transferToCapture(screen: CaptureScreen, generation: Int): Boolean {
        val current = request ?: return false
        if (current.purpose is Purpose.Capture || (current.generation != generation && replacement == null)) return false
        request = current.copy(purpose = Purpose.Capture(screen))
        recovering.value = false
        return true
    }

    @Synchronized fun disconnected(handle: Any?): Boolean {
        val r = request ?: return false
        if (handle === r.old && !oldClosed) {
            oldClosed = true
            return true
        }
        clear()
        return false
    }

    @Synchronized fun connected(handle: Any, address: String?, generation: Int) {
        val r = request ?: return
        if (oldClosed && handle !== r.old && generation != r.generation && address == r.address) replacement = handle
        else clear()
    }

    @Synchronized fun permits(screen: CaptureScreen, handle: Any?) =
        request == null || ((request?.purpose as? Purpose.Capture)?.screen == screen && replacement != null && replacement === handle)

    @Synchronized fun takeManual(handle: Any?, family: DeviceFamily, isMg: Boolean): Boolean {
        val pending = request?.purpose as? Purpose.Manual ?: return false
        if (handle == null || replacement !== handle || pending.family != family || (pending.requireMg && !isMg)) return false
        clear()
        return true
    }

    @Synchronized fun selectionChanged(address: String?) {
        val selected = request ?: return
        if (!selected.address.equals(address, ignoreCase = true)) clear()
    }

    @Synchronized fun cancel(screen: CaptureScreen?): Any? {
        val current = request ?: return null
        if (screen != null && screen != (current.purpose as? Purpose.Capture)?.screen) return null
        clear()
        return current.old
    }

    fun dismiss(screen: CaptureScreen) { cancel(screen) }
    @Synchronized fun clear() {
        request = null
        oldClosed = false
        replacement = null
        recovering.value = false
        active.value = false
    }
}
