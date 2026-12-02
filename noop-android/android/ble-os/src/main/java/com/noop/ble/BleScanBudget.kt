package com.noop.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.noop.ble.clock.LinkClock

/**
 * Process-wide BLE scan-start rate limiter (4 starts per rolling 30 s window) in `:ble-os`.
 *
 * Shared across WHOOP, Oura, Standard HR, FTMS, and Huami consumers while marshaling every
 * deferred callback (`allowed`, `register`, `denied`) onto the requesting [BudgetedScan]'s own
 * caller [Handler]/[Looper] regardless of initialization order (RC-H4 W2 fix for W1 M1).
 */
internal class BleScanBudget(
    private val clock: LinkClock = LinkClock(SystemClock::elapsedRealtime),
) {
    private class Request(
        val ownerHandler: Handler,
        val allowed: () -> Boolean,
        val denied: () -> Unit,
        val deadlineMs: Long,
        val register: () -> Unit,
    )

    private val starts = ArrayDeque<Long>()
    private val waiting = linkedMapOf<BudgetedScan, Request>()
    private var scheduledHandler: Handler? = null
    private var scheduledWake: Runnable? = null

    fun submit(
        owner: BudgetedScan,
        ownerHandler: Handler,
        allowed: () -> Boolean,
        denied: () -> Unit,
        deadlineMs: Long,
        register: () -> Unit,
    ) {
        val request = Request(ownerHandler, allowed, denied, deadlineMs, register)
        var immediateOutcome = 0 // 0 = queued, 1 = expired (denied), 2 = admitted (register)
        synchronized(this) {
            val removed = waiting.remove(owner)
            val immediate = waiting.isEmpty() && delayUntilSlot() == 0L
            if (immediate) {
                if (removed != null) cancelWake()
                val time = clock.elapsedMillis()
                if (time >= request.deadlineMs) {
                    immediateOutcome = 1
                } else {
                    starts.addLast(time)
                    immediateOutcome = 2
                }
            } else {
                if (removed != null && scheduledHandler?.looper === removed.ownerHandler.looper) {
                    cancelWake()
                }
                waiting[owner] = request
                scheduleNextWake()
            }
        }
        // Release the process-wide BleScanBudget monitor BEFORE invoking caller/scanner callbacks
        // (RC-H4 W3 fix for W2 M1) and marshal onto ownerHandler if called off the owner's looper.
        if (immediateOutcome == 0) return
        val callback = if (immediateOutcome == 1) request.denied else request.register
        if (Looper.myLooper() === ownerHandler.looper) {
            callback()
        } else {
            ownerHandler.post(callback)
        }
    }

    @Synchronized fun cancel(owner: BudgetedScan) {
        val removed = waiting.remove(owner) ?: return
        if (waiting.isEmpty()) {
            cancelWake()
        } else if (scheduledHandler?.looper === removed.ownerHandler.looper) {
            cancelWake()
            scheduleNextWake()
        }
    }

    fun radioOff() {
        val invalidated: List<Request>
        synchronized(this) {
            starts.clear()
            invalidated = waiting.values.toList()
            waiting.clear()
            cancelWake()
        }
        val currentLooper = Looper.myLooper()
        for (request in invalidated) {
            if (currentLooper === request.ownerHandler.looper) {
                request.denied()
            } else {
                request.ownerHandler.post { request.denied() }
            }
        }
    }

    private fun delayUntilSlot(): Long {
        val time = clock.elapsedMillis()
        while (starts.isNotEmpty() && time - starts.first() >= 30_000L) starts.removeFirst()
        return if (starts.size == 4) starts.first() + 30_000L - time else 0L
    }

    private fun cancelWake() {
        val handler = scheduledHandler
        val wake = scheduledWake
        if (handler != null && wake != null) {
            handler.removeCallbacks(wake)
        }
        scheduledHandler = null
        scheduledWake = null
    }

    private fun scheduleNextWake() {
        if (waiting.isEmpty() || scheduledWake != null) return
        val headHandler = waiting.values.first().ownerHandler
        val delay = delayUntilSlot()
        val wake = Runnable { drainOn(headHandler) }
        scheduledHandler = headHandler
        scheduledWake = wake
        if (!headHandler.postDelayed(wake, delay)) {
            scheduledHandler = null
            scheduledWake = null
        }
    }

    private fun drainOn(callerHandler: Handler) {
        while (true) {
            val nextRequest: Request = synchronized(this) {
                if (scheduledHandler === callerHandler) {
                    scheduledHandler = null
                    scheduledWake = null
                }
                if (waiting.isEmpty()) return
                if (delayUntilSlot() > 0L) {
                    scheduleNextWake()
                    return
                }
                val headEntry = waiting.entries.first()
                if (headEntry.value.ownerHandler.looper !== callerHandler.looper) {
                    // Hand off to the next waiting consumer's own looper so callbacks never cross threads.
                    scheduleNextWake()
                    return
                }
                waiting.remove(headEntry.key)!!
            }
            // Execute caller predicates and callbacks strictly on callerHandler's looper outside the lock,
            // taking the lock only to record the start timestamp or reschedule.
            if (nextRequest.allowed()) {
                val expired: Boolean
                synchronized(this) {
                    val time = clock.elapsedMillis()
                    expired = time >= nextRequest.deadlineMs
                    if (!expired) starts.addLast(time)
                }
                if (expired) nextRequest.denied() else nextRequest.register()
            } else {
                nextRequest.denied()
            }
        }
    }

    companion object {
        private var application: Context? = null
        private var shared: BleScanBudget? = null

        @Synchronized fun forApplication(context: Context): BleScanBudget {
            val app = context.applicationContext
            if (application !== app || shared == null) {
                shared = BleScanBudget()
                application = app
            }
            return shared!!
        }

        @Synchronized fun sharedOrNull(context: Context): BleScanBudget? {
            val app = context.applicationContext
            return if (application === app) shared else null
        }
    }
}

/**
 * Public scan-permit handle exported by `:ble-os`.
 *
 * Each handle is bound to its owning consumer's [Looper] while sharing the process-wide
 * 4-starts/30s rolling budget across all BLE transports.
 */
class BudgetedScan internal constructor(
    private val budget: BleScanBudget,
    private val callbackHandler: Handler,
) {
    fun cancel() = budget.cancel(this)

    fun start(
        allowed: () -> Boolean,
        denied: () -> Unit,
        deadlineMs: Long = Long.MAX_VALUE,
        register: () -> Unit,
    ) = budget.submit(this, callbackHandler, allowed, denied, deadlineMs, register)

    companion object {
        fun forApplication(context: Context, looper: Looper): BudgetedScan =
            BudgetedScan(BleScanBudget.forApplication(context), Handler(looper))

        fun radioOff(context: Context) {
            BleScanBudget.sharedOrNull(context)?.radioOff()
        }
    }
}

@SuppressLint("MissingPermission")
fun BudgetedScan.startPeripheral(
    context: Context,
    adapter: BluetoothAdapter,
    finish: () -> Unit,
    log: (String) -> Unit,
    register: () -> Unit,
) = start({ context.hasDeferredScanPermission() && adapter.isEnabled }, finish) {
    try {
        register()
    } catch (e: SecurityException) {
        finish()
        log("Scan permission unavailable")
    } catch (e: IllegalStateException) {
        finish()
        log("Bluetooth unavailable")
    }
}

fun Context.hasDeferredScanPermission(): Boolean {
    fun granted(permission: String) =
        checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    return if (Build.VERSION.SDK_INT >= 31) {
        granted(Manifest.permission.BLUETOOTH_SCAN) && granted(Manifest.permission.BLUETOOTH_CONNECT)
    } else {
        granted(Manifest.permission.ACCESS_FINE_LOCATION)
    }
}
