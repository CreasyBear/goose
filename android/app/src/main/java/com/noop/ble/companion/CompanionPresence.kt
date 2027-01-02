package com.noop.ble.companion

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

internal interface CompanionDeviceBackend {
    val supported: Boolean

    /** Returns the OS-reported association address strings (preserving original OS casing). */
    fun observedAddress(id: Int): String? = null
    fun associations(): Set<String>
    /** Force-refresh associations from the OS (called on reconcile/enable/disable). */
    fun refreshAssociations(): Set<String> = associations()
    /** Clear any cached association state (called on disable/disassociate). */
    fun invalidateCache() = Unit
    fun startObserving(address: String)
    fun stopObserving(address: String)
    fun disassociate(address: String)
}

internal object UnsupportedCompanionBackend : CompanionDeviceBackend {
    override val supported: Boolean = false
    override fun associations(): Set<String> = emptySet()
    override fun startObserving(address: String) = Unit
    override fun stopObserving(address: String) = Unit
    override fun disassociate(address: String) = Unit
}

/** [ASSOCIATED]: the strap is linked, and the phone does not watch for it, or did not say so. [OBSERVING]: it does. */
enum class CompanionStatus { OFF, UNSUPPORTED, PENDING, ASSOCIATED, OBSERVING, REFUSED }

internal enum class CompanionEnableStep { UNSUPPORTED, NEEDS_CHOOSER, OBSERVING, ASSOCIATED, REFUSED }

internal interface CompanionSwitch {
    var enabled: Boolean
}

/**
 * Explicit state machine (`SM-21`) governing optional, owner-enabled Android CompanionDeviceManager
 * association and presence observation (wo-cdm, #106).
 *
 * Pure Kotlin (zero `android.*` imports). Every emitted log line is a fixed, address-free constant
 * so MAC addresses and OS exception messages never enter app-owned logs.
 */
internal class CompanionPresenceController(
    private val platformSupported: Boolean,
    createBackend: () -> CompanionDeviceBackend,
    private val switch: CompanionSwitch,
    private val onAppeared: (address: String, generation: Long) -> Unit,
    private val log: (String) -> Unit = {},
    private val isAlreadyConnected: () -> Boolean = { false },
    /** The address of the strap in use, or null while nobody knows it. */
    private val strapInUse: () -> String? = { null },
) {
    constructor(
        backend: CompanionDeviceBackend,
        switch: CompanionSwitch,
        onAppeared: (address: String) -> Unit,
        log: (String) -> Unit = {},
        isAlreadyConnected: () -> Boolean = { false },
        strapInUse: () -> String? = { null },
    ) : this(backend.supported, { backend }, switch, { address, _ -> onAppeared(address) }, log, isAlreadyConnected, strapInUse)

    private val backend by lazy(createBackend)
    private val lock = Any()
    private val _suppressedAppearedCount = AtomicLong(0L)
    private val _suppressedDisappearedCount = AtomicLong(0L)

    /** Coalesced counts of redundant CDM presence flaps suppressed while already BLE-connected (T2-3). */
    val suppressedAppearedCount: Long get() = _suppressedAppearedCount.get()
    val suppressedDisappearedCount: Long get() = _suppressedDisappearedCount.get()

    private val _status = MutableStateFlow(
        if (platformSupported) CompanionStatus.OFF else CompanionStatus.UNSUPPORTED,
    )
    val status: StateFlow<CompanionStatus> = _status.asStateFlow()

    /** The straps that the phone took on to watch for, by their addresses. A second linked strap can be among them. */
    private val watched = mutableSetOf<String>()

    /** What the page says while the switch is on. It speaks of the strap in use: that another one is watched is no answer. */
    private fun statusOfStrapInUse(): CompanionStatus {
        val inUse = strapInUse()?.normalizedAddress().orEmpty()
        val isWatched = if (inUse.isEmpty()) watched.isNotEmpty() else inUse in watched
        return if (isWatched) CompanionStatus.OBSERVING else CompanionStatus.ASSOCIATED
    }

    /** Another strap is in use, or its address is known only now. */
    fun strapInUseChanged() = synchronized(lock) {
        if (hasOwnerConsentLocked()) _status.value = statusOfStrapInUse()
    }

    private fun watchLocked(osAddr: String, logs: MutableList<String>) {
        val started = runCatching { backend.startObserving(osAddr) }
        if (started.isSuccess) {
            watched += osAddr.normalizedAddress()
        } else {
            watched -= osAddr.normalizedAddress()
            logs += startFailed(started.exceptionOrNull())
        }
    }

    /** The chooser brought no new link. What the user had switched on before stands. */
    private fun refusedLocked() {
        _status.value = if (switch.enabled) statusOfStrapInUse() else CompanionStatus.REFUSED
    }

    private var pendingTargetAddress: String? = null
    private var pendingToken: Long = 0L

    /** Monotonic token for the active pending chooser request, used to fence stale callbacks. */
    val currentPendingToken: Long
        get() = synchronized(lock) { pendingToken }

    fun isChooserPending(target: String, token: Long): Boolean =
        synchronized(lock) { matchesPendingLocked(target, token) }

    fun isEnabledForGeneration(token: Long): Boolean =
        synchronized(lock) { token == pendingToken && hasOwnerConsentLocked() && switch.enabled }

    /** Reconcile persisted switch state against OS associations on process start. */
    fun reconcile(afterForceStop: Boolean = false) {
        val logs = mutableListOf<String>()
        synchronized(lock) {
            clearPendingLocked()
            if (!switch.enabled) {
                _status.value = if (platformSupported) CompanionStatus.OFF else CompanionStatus.UNSUPPORTED
                return
            }
            if (!backend.supported) {
                switch.enabled = false
                _status.value = CompanionStatus.UNSUPPORTED
                return
            }
            val associated = runCatching { backend.refreshAssociations() }.getOrElse {
                // The phone did not answer. That is not "no association", so the user's choice stands until the next start.
                logs += LOG_ASSOCIATIONS_UNREADABLE
                _status.value = CompanionStatus.ASSOCIATED
                return@synchronized
            }
            if (associated.isEmpty()) {
                switch.enabled = false
                _status.value = CompanionStatus.OFF
                return
            }
            if (afterForceStop) logs += "Companion: re-arming after force stop"
            watched.clear()
            for (osAddr in associated) watchLocked(osAddr, logs)
            _status.value = statusOfStrapInUse()
            if (_status.value == CompanionStatus.OBSERVING) logs += LOG_OBSERVING
        }
        logs.forEach(log)
    }

    /** Owner asks to enable companion presence observation for [target]. */
    fun requestEnable(target: String): CompanionEnableStep {
        val logs = mutableListOf<String>()
        val step = synchronized(lock) {
            if (!backend.supported) {
                clearPendingLocked()
                switch.enabled = false
                _status.value = CompanionStatus.UNSUPPORTED
                return@synchronized CompanionEnableStep.UNSUPPORTED
            }
            if (target.isBlank()) return@synchronized CompanionEnableStep.UNSUPPORTED
            // A phone that does not say what is linked is asked for the link anew. That takes back no earlier choice.
            val associated = runCatching { backend.refreshAssociations() }
            if (associated.isFailure) logs += LOG_ASSOCIATIONS_UNREADABLE
            val osAddr = findAssociatedAddress(associated.getOrNull().orEmpty(), target)
            if (osAddr != null) {
                clearPendingLocked()
                switch.enabled = true
                if (!switch.enabled) {
                    _status.value = CompanionStatus.REFUSED
                    logs += LOG_REFUSED
                    return@synchronized CompanionEnableStep.REFUSED
                }
                watchLocked(osAddr, logs)
                if (osAddr.normalizedAddress() in watched) {
                    _status.value = CompanionStatus.OBSERVING
                    logs += LOG_OBSERVING
                    CompanionEnableStep.OBSERVING
                } else {
                    _status.value = CompanionStatus.ASSOCIATED
                    CompanionEnableStep.ASSOCIATED
                }
            } else {
                pendingToken += 1L
                pendingTargetAddress = target
                _status.value = CompanionStatus.PENDING
                CompanionEnableStep.NEEDS_CHOOSER
            }
        }
        logs.forEach(log)
        return step
    }

    /** Deliver the OS chooser Activity result for a pending [requestEnable] call. */
    fun onChooserResult(target: String, granted: Boolean, token: Long) {
        val logs = mutableListOf<String>()
        synchronized(lock) {
            if (!matchesPendingLocked(target, token)) return
            clearPendingLocked()
            if (!granted) {
                refusedLocked()
                logs += LOG_REFUSED
                return@synchronized
            }
            // The user has just approved [target], so a read that fails does not take that back.
            val associated = runCatching { backend.refreshAssociations() }
            if (associated.isFailure) logs += LOG_ASSOCIATIONS_UNREADABLE
            val osAddr = associated.fold({ findAssociatedAddress(it, target) }, { target })
            if (osAddr == null) {
                refusedLocked()
                logs += LOG_REFUSED
                return@synchronized
            }
            switch.enabled = true
            if (!switch.enabled) {
                _status.value = CompanionStatus.REFUSED
                logs += LOG_REFUSED
                return@synchronized
            }
            watchLocked(osAddr, logs)
            if (osAddr.normalizedAddress() in watched) {
                _status.value = CompanionStatus.OBSERVING
                logs += LOG_OBSERVING
            } else {
                _status.value = CompanionStatus.ASSOCIATED
            }
        }
        logs.forEach(log)
    }

    /** Deliver a chooser setup / IntentSender launch failure for a pending request. */
    fun onChooserFailed(target: String, token: Long) {
        synchronized(lock) {
            if (!matchesPendingLocked(target, token)) return
            clearPendingLocked()
            refusedLocked()
        }
        log(LOG_CHOOSER_FAILED)
    }

    fun refuseEnable() {
        synchronized(lock) {
            if (!platformSupported || hasOwnerConsentLocked()) return
            clearPendingLocked()
            _status.value = CompanionStatus.REFUSED
        }
        log(LOG_REFUSED)
    }

    /** Owner disables companion presence (or archives the strap): flips off first, then tears down OS state. */
    fun disable() {
        val logs = mutableListOf<String>()
        synchronized(lock) {
            watched.clear()
            val needsTeardown = switch.enabled || hasOwnerConsentLocked()
            if (needsTeardown) switch.enabled = false
            clearPendingLocked()
            _status.value = if (platformSupported) CompanionStatus.OFF else CompanionStatus.UNSUPPORTED
            if (!needsTeardown) return
            if (backend.supported) {
                val associated = runCatching { backend.refreshAssociations() }.getOrElse {
                    logs += LOG_STOP_FAILED
                    emptySet()
                }
                for (osAddr in associated) {
                    if (runCatching { backend.stopObserving(osAddr) }.isFailure) {
                        logs += LOG_STOP_FAILED
                    }
                    if (runCatching { backend.disassociate(osAddr) }.isFailure) {
                        logs += LOG_STOP_FAILED
                    }
                }
                backend.invalidateCache()
                if (logs.isEmpty()) logs += LOG_STOPPED
            } else {
                _status.value = CompanionStatus.UNSUPPORTED
            }
        }
        logs.forEach(log)
    }

    fun presenceEvent(id: Int, kind: Int) {
        dispatchBlePresence(id, kind, { associationId ->
            synchronized(lock) {
                if (!hasOwnerConsentLocked() || !switch.enabled) null
                else runCatching { backend.observedAddress(associationId) }.getOrNull()
            }
        }, ::deviceAppeared, ::deviceDisappeared)
    }

    /** System reports an associated strap entered BLE range. */
    fun deviceAppeared(address: String) {
        val generation: Long
        val osAddr = synchronized(lock) {
            if (!hasOwnerConsentLocked() || !switch.enabled || !backend.supported) return
            val associated = runCatching { backend.associations() }.getOrNull() ?: return
            val match = findAssociatedAddress(associated, address) ?: return
            generation = pendingToken
            match
        }
        // T2-3: suppress redundant log spam and BLE actor posts when the link is already connected.
        if (isAlreadyConnected()) {
            _suppressedAppearedCount.incrementAndGet()
            return
        }
        log(LOG_APPEARED)
        onAppeared(osAddr, generation)
    }

    /** System reports that the strap left BLE range. Advisory only. */
    fun deviceDisappeared() {
        val enabled = synchronized(lock) { hasOwnerConsentLocked() && switch.enabled }
        if (!enabled) return
        if (isAlreadyConnected()) {
            _suppressedDisappearedCount.incrementAndGet()
            return
        }
        log(LOG_DISAPPEARED)
    }

    private fun hasOwnerConsentLocked(): Boolean =
        _status.value == CompanionStatus.ASSOCIATED || _status.value == CompanionStatus.OBSERVING

    private fun clearPendingLocked() {
        pendingTargetAddress = null
        pendingToken += 1L
    }

    private fun matchesPendingLocked(target: String, token: Long): Boolean {
        if (_status.value != CompanionStatus.PENDING) return false
        val expected = pendingTargetAddress ?: return false
        if (token != pendingToken) return false
        val normTarget = target.normalizedAddress()
        return normTarget.isNotEmpty() && normTarget == expected.normalizedAddress()
    }

    companion object {
        const val LOG_OBSERVING = "Companion: observing"
        const val LOG_APPEARED = "Companion: appeared"
        const val LOG_DISAPPEARED = "Companion: disappeared"
        const val LOG_REFUSED = "Companion: refused"
        const val LOG_STOPPED = "Companion: stopped"
        const val LOG_START_FAILED = "Companion: start failed"
        const val LOG_ASSOCIATIONS_UNREADABLE = "Companion: the phone did not say which straps are linked; the switch stays as it is"
        const val LOG_STOP_FAILED = "Companion: stop failed"
        const val LOG_CHOOSER_FAILED = "Companion: chooser failed"

        /** Only the kind of the error: its message can name the strap's address. */
        private fun startFailed(error: Throwable?) = "$LOG_START_FAILED (${error?.javaClass?.simpleName})"

        private fun String.normalizedAddress(): String = trim().uppercase(Locale.US)

        private fun findAssociatedAddress(associations: Set<String>, target: String): String? {
            val norm = target.normalizedAddress()
            if (norm.isEmpty()) return null
            return associations.firstOrNull { it.normalizedAddress() == norm }
        }
    }
}
