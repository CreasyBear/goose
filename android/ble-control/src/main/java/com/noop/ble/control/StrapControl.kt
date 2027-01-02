package com.noop.ble.control

import com.noop.ble.ConnectionServiceAction
import com.noop.ble.ConnectionServiceEvent
import com.noop.ble.ConnectionServiceState
import com.noop.ble.ConnectionServiceStateMachine
import com.noop.ble.StopReason
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf

enum class ServiceStopReason(val label: String) {
    BLUETOOTH_OFF("bluetooth-off"),
    BACKGROUND_DISABLED("background-disabled"),
    USER_DISCONNECT("user-disconnect"),
    FOREGROUND_START_FAILED("foreground-start-failed"),
    SERVICE_DESTROYED("service-destroyed"),
}

data class ServiceLifecycleSnapshot(
    val label: String,
    val isRunning: Boolean,
    val hasLocationType: Boolean,
    val stopReason: ServiceStopReason?,
)

sealed class ServiceInput {
    data class StartRequested(val bgEnabled: Boolean, val btEnabled: Boolean, val workout: Boolean = false) : ServiceInput()
    object WorkoutLocationStarted : ServiceInput()
    object WorkoutLocationStopped : ServiceInput()
    data class BluetoothAdapterStateChanged(val adapterState: Int) : ServiceInput()
    data class BackgroundToggleChanged(val enabled: Boolean) : ServiceInput()
    object UserStopRequested : ServiceInput()
    object ForegroundPromotionFailed : ServiceInput()
    object ServiceDestroyed : ServiceInput()
}

sealed class ServiceDecision {
    object None : ServiceDecision()
    data class PromoteForeground(val includeLocation: Boolean) : ServiceDecision()
    data class StopSelf(val reason: ServiceStopReason, val teardownBluetoothLink: Boolean = false) : ServiceDecision()
    object NotifyBluetoothRadioOn : ServiceDecision()
}

interface ConnectionServiceController {
    val currentState: ServiceLifecycleSnapshot
    fun dispatch(input: ServiceInput): ServiceDecision
}

interface StrapMaintenancePort {
    val completed: StateFlow<Long>
    fun wake()
    fun scoreNow()
    fun start(scope: CoroutineScope, eligibility: Flow<Boolean> = flowOf(true)): Job
}

/**
 * Public control-plane factory exported by `:ble-control` (`RC-H4 Wave 2`).
 *
 * Exposes service lifecycle decisions, strap maintenance scheduling, and read-only operational
 * truth while keeping concrete reducers and maintenance internals module-private.
 */
object StrapControl {
    fun shouldStopForBluetoothState(adapterState: Int): Boolean =
        ConnectionServiceStateMachine.shouldStopForBluetoothState(adapterState)

    fun canStartService(bgEnabled: Boolean, btEnabled: Boolean, workout: Boolean = false): Boolean =
        ConnectionServiceStateMachine.canStart(bgEnabled, btEnabled, workout)

    fun createServiceController(): ConnectionServiceController = DefaultConnectionServiceController()

    fun createMaintenance(
        selectedOwner: () -> String,
        pass: suspend (owner: String, full: Boolean) -> Boolean,
    ): StrapMaintenancePort = StrapMaintenance(selectedOwner, pass)
}

private class DefaultConnectionServiceController : ConnectionServiceController {
    private val lock = Any()
    private var state: ConnectionServiceState = ConnectionServiceState.Stopped

    override val currentState: ServiceLifecycleSnapshot
        get() = synchronized(lock) { state.toSnapshot() }

    override fun dispatch(input: ServiceInput): ServiceDecision = synchronized(lock) {
        val (next, action) = ConnectionServiceStateMachine.reduce(state, input.toInternal())
        state = next
        action.toPublic()
    }
}

private fun ServiceInput.toInternal(): ConnectionServiceEvent = when (this) {
    is ServiceInput.StartRequested -> ConnectionServiceEvent.StartRequested(bgEnabled, btEnabled, workout)
    ServiceInput.WorkoutLocationStarted -> ConnectionServiceEvent.WorkoutLocationStarted
    ServiceInput.WorkoutLocationStopped -> ConnectionServiceEvent.WorkoutLocationStopped
    is ServiceInput.BluetoothAdapterStateChanged -> ConnectionServiceEvent.BluetoothAdapterStateChanged(adapterState)
    is ServiceInput.BackgroundToggleChanged -> ConnectionServiceEvent.BackgroundToggleChanged(enabled)
    ServiceInput.UserStopRequested -> ConnectionServiceEvent.UserStopRequested
    ServiceInput.ForegroundPromotionFailed -> ConnectionServiceEvent.ForegroundPromotionFailed
    ServiceInput.ServiceDestroyed -> ConnectionServiceEvent.ServiceDestroyed
}

private fun StopReason.toPublic(): ServiceStopReason = when (this) {
    StopReason.BLUETOOTH_OFF -> ServiceStopReason.BLUETOOTH_OFF
    StopReason.BACKGROUND_DISABLED -> ServiceStopReason.BACKGROUND_DISABLED
    StopReason.USER_DISCONNECT -> ServiceStopReason.USER_DISCONNECT
    StopReason.FOREGROUND_START_FAILED -> ServiceStopReason.FOREGROUND_START_FAILED
    StopReason.SERVICE_DESTROYED -> ServiceStopReason.SERVICE_DESTROYED
}

private fun ConnectionServiceAction.toPublic(): ServiceDecision = when (this) {
    ConnectionServiceAction.None -> ServiceDecision.None
    is ConnectionServiceAction.PromoteForeground -> ServiceDecision.PromoteForeground(includeLocation)
    is ConnectionServiceAction.StopSelf -> ServiceDecision.StopSelf(reason.toPublic(), teardownBluetoothLink)
    ConnectionServiceAction.NotifyBluetoothRadioOn -> ServiceDecision.NotifyBluetoothRadioOn
}

private fun ConnectionServiceState.toSnapshot(): ServiceLifecycleSnapshot = ServiceLifecycleSnapshot(
    label = label,
    isRunning = isRunning,
    hasLocationType = hasLocationType,
    stopReason = (this as? ConnectionServiceState.Stopping)?.reason?.toPublic(),
)
