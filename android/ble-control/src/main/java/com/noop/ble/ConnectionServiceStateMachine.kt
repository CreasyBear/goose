package com.noop.ble

import android.bluetooth.BluetoothAdapter

/** Explicit reason why the connection foreground service is stopping (`SM-04`). Module-internal in `:ble-control`. */
internal enum class StopReason(val label: String) {
    BLUETOOTH_OFF("bluetooth-off"),
    BACKGROUND_DISABLED("background-disabled"),
    USER_DISCONNECT("user-disconnect"),
    FOREGROUND_START_FAILED("foreground-start-failed"),
    SERVICE_DESTROYED("service-destroyed"),
}

internal sealed class ConnectionServiceState(val label: String) {
    object Stopped : ConnectionServiceState("stopped")
    object RunningConnectedDevice : ConnectionServiceState("running-connected-device")
    object RunningConnectedDeviceAndLocation : ConnectionServiceState("running-connected-device-and-location")
    data class Stopping(val reason: StopReason) : ConnectionServiceState("stopping(${reason.label})")

    val isRunning: Boolean
        get() = this is RunningConnectedDevice || this is RunningConnectedDeviceAndLocation

    val hasLocationType: Boolean
        get() = this is RunningConnectedDeviceAndLocation
}

internal sealed class ConnectionServiceEvent {
    data class StartRequested(val bgEnabled: Boolean, val btEnabled: Boolean, val workout: Boolean = false) : ConnectionServiceEvent()
    object WorkoutLocationStarted : ConnectionServiceEvent()
    object WorkoutLocationStopped : ConnectionServiceEvent()
    data class BluetoothAdapterStateChanged(val adapterState: Int) : ConnectionServiceEvent()
    data class BackgroundToggleChanged(val enabled: Boolean) : ConnectionServiceEvent()
    object UserStopRequested : ConnectionServiceEvent()
    object ForegroundPromotionFailed : ConnectionServiceEvent()
    object ServiceDestroyed : ConnectionServiceEvent()
}

internal sealed class ConnectionServiceAction {
    object None : ConnectionServiceAction()
    data class PromoteForeground(val includeLocation: Boolean) : ConnectionServiceAction()
    data class StopSelf(val reason: StopReason, val teardownBluetoothLink: Boolean = false) : ConnectionServiceAction()
    object NotifyBluetoothRadioOn : ConnectionServiceAction()
}

internal object ConnectionServiceStateMachine {

    fun shouldStopForBluetoothState(adapterState: Int): Boolean =
        adapterState == BluetoothAdapter.STATE_TURNING_OFF ||
            adapterState == BluetoothAdapter.STATE_OFF

    /** The service holds two things: the strap's link, which needs Bluetooth, and a GPS [workout]'s route, which does not. */
    fun canStart(bgEnabled: Boolean, btEnabled: Boolean, workout: Boolean = false): Boolean = bgEnabled && (btEnabled || workout)

    fun reduce(
        state: ConnectionServiceState,
        event: ConnectionServiceEvent,
    ): Pair<ConnectionServiceState, ConnectionServiceAction> = when (event) {
        is ConnectionServiceEvent.StartRequested -> when {
            !event.btEnabled && !event.workout ->
                ConnectionServiceState.Stopping(StopReason.BLUETOOTH_OFF) to
                    ConnectionServiceAction.StopSelf(StopReason.BLUETOOTH_OFF, teardownBluetoothLink = true)
            !event.bgEnabled ->
                ConnectionServiceState.Stopping(StopReason.BACKGROUND_DISABLED) to
                    ConnectionServiceAction.StopSelf(StopReason.BACKGROUND_DISABLED, teardownBluetoothLink = false)
            state is ConnectionServiceState.RunningConnectedDeviceAndLocation ->
                ConnectionServiceState.RunningConnectedDeviceAndLocation to
                    ConnectionServiceAction.PromoteForeground(includeLocation = true)
            else ->
                ConnectionServiceState.RunningConnectedDevice to
                    ConnectionServiceAction.PromoteForeground(includeLocation = false)
        }

        is ConnectionServiceEvent.WorkoutLocationStarted -> when (state) {
            is ConnectionServiceState.RunningConnectedDevice ->
                ConnectionServiceState.RunningConnectedDeviceAndLocation to
                    ConnectionServiceAction.PromoteForeground(includeLocation = true)
            is ConnectionServiceState.RunningConnectedDeviceAndLocation ->
                state to ConnectionServiceAction.None
            is ConnectionServiceState.Stopped, is ConnectionServiceState.Stopping ->
                state to ConnectionServiceAction.None
        }

        is ConnectionServiceEvent.WorkoutLocationStopped -> when (state) {
            is ConnectionServiceState.RunningConnectedDeviceAndLocation ->
                ConnectionServiceState.RunningConnectedDevice to
                    ConnectionServiceAction.PromoteForeground(includeLocation = false)
            is ConnectionServiceState.RunningConnectedDevice ->
                state to ConnectionServiceAction.None
            is ConnectionServiceState.Stopped, is ConnectionServiceState.Stopping ->
                state to ConnectionServiceAction.None
        }

        is ConnectionServiceEvent.BluetoothAdapterStateChanged -> when {
            // A route is being recorded: the link goes (the radio observer takes it down), the service stays for the route.
            shouldStopForBluetoothState(event.adapterState) && state.hasLocationType ->
                state to ConnectionServiceAction.None
            shouldStopForBluetoothState(event.adapterState) ->
                ConnectionServiceState.Stopping(StopReason.BLUETOOTH_OFF) to
                    ConnectionServiceAction.StopSelf(StopReason.BLUETOOTH_OFF, teardownBluetoothLink = true)
            event.adapterState == BluetoothAdapter.STATE_ON ->
                state to ConnectionServiceAction.NotifyBluetoothRadioOn
            else ->
                state to ConnectionServiceAction.None
        }

        is ConnectionServiceEvent.BackgroundToggleChanged -> when {
            !event.enabled && state.isRunning ->
                ConnectionServiceState.Stopping(StopReason.BACKGROUND_DISABLED) to
                    ConnectionServiceAction.StopSelf(StopReason.BACKGROUND_DISABLED, teardownBluetoothLink = false)
            else ->
                state to ConnectionServiceAction.None
        }

        is ConnectionServiceEvent.UserStopRequested ->
            ConnectionServiceState.Stopping(StopReason.USER_DISCONNECT) to
                ConnectionServiceAction.StopSelf(StopReason.USER_DISCONNECT, teardownBluetoothLink = true)

        is ConnectionServiceEvent.ForegroundPromotionFailed ->
            ConnectionServiceState.Stopping(StopReason.FOREGROUND_START_FAILED) to
                ConnectionServiceAction.StopSelf(StopReason.FOREGROUND_START_FAILED, teardownBluetoothLink = false)

        is ConnectionServiceEvent.ServiceDestroyed ->
            ConnectionServiceState.Stopped to ConnectionServiceAction.None
    }
}
