package com.noop.ble.control

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Coalescing, single-flight strap maintenance loop. Module-internal in `:ble-control` (`RC-H4 Wave 2`).
 */
internal class StrapMaintenance(
    private val selectedOwner: () -> String,
    private val pass: suspend (owner: String, full: Boolean) -> Boolean,
) : StrapMaintenancePort {
    private val fullRequests = mutableMapOf<String, Any>()
    private val wakes = Channel<Unit>(Channel.CONFLATED)
    private val mutex = Mutex()
    private val ticks = MutableStateFlow(0L)
    override val completed: StateFlow<Long> = ticks.asStateFlow()

    override fun wake() {
        wakes.trySend(Unit)
    }

    override fun scoreNow() {
        synchronized(fullRequests) { fullRequests[selectedOwner()] = Any() }
        wake()
    }

    override fun start(scope: CoroutineScope, eligibility: Flow<Boolean>): Job = scope.launch(Dispatchers.IO) {
        eligibility.distinctUntilChanged().collectLatest { eligible ->
            if (eligible) runPasses()
        }
    }

    private suspend fun runPasses() = coroutineScope {
        withTimeoutOrNull(6_000L) { wakes.receive() }
        while (isActive) {
            val newRequest = mutex.withLock {
                val owner = selectedOwner()
                val request = synchronized(fullRequests) { fullRequests[owner] }
                try {
                    if (pass(owner, request != null) && request != null) {
                        synchronized(fullRequests) {
                            if (fullRequests[owner] === request) fullRequests.remove(owner)
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    Log.w("StrapMaintenance", "Maintenance pass failed", failure)
                }
                wakes.tryReceive()
                ticks.value++
                synchronized(fullRequests) {
                    val pending = fullRequests[selectedOwner()]
                    pending != null && pending !== request
                }
            }
            if (!newRequest) withTimeoutOrNull(15 * 60_000L) { wakes.receive() }
        }
    }
}
