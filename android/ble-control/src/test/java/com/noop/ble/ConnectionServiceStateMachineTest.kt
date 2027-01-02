package com.noop.ble

import android.bluetooth.BluetoothAdapter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM unit tests for [ConnectionServiceStateMachine] (`SM-04`: Foreground Service &
 * Bluetooth radio lifecycle).
 */
class ConnectionServiceStateMachineTest {

    @Test
    fun bluetoothTurningOffAndOffForceStopFromEveryStateWithoutARoute() {
        val allStates = listOf(
            ConnectionServiceState.Stopped,
            ConnectionServiceState.RunningConnectedDevice,
            ConnectionServiceState.Stopping(StopReason.USER_DISCONNECT),
        )
        val stopAdapterStates = listOf(
            BluetoothAdapter.STATE_TURNING_OFF,
            BluetoothAdapter.STATE_OFF,
        )

        for (state in allStates) {
            for (adapterState in stopAdapterStates) {
                val (next, action) = ConnectionServiceStateMachine.reduce(
                    state,
                    ConnectionServiceEvent.BluetoothAdapterStateChanged(adapterState),
                )
                assertEquals(
                    "state=${state.label} adapter=$adapterState must stop for BLUETOOTH_OFF",
                    ConnectionServiceState.Stopping(StopReason.BLUETOOTH_OFF),
                    next,
                )
                assertEquals(
                    ConnectionServiceAction.StopSelf(StopReason.BLUETOOTH_OFF, teardownBluetoothLink = true),
                    action,
                )
                assertFalse(next.isRunning)
            }
        }
    }

    @Test
    fun aGpsWorkoutKeepsItsRouteWithoutBluetooth() {
        // Started while Bluetooth is off.
        assertTrue(ConnectionServiceStateMachine.canStart(bgEnabled = true, btEnabled = false, workout = true))
        val (started, promote) = ConnectionServiceStateMachine.reduce(
            ConnectionServiceState.Stopped,
            ConnectionServiceEvent.StartRequested(bgEnabled = true, btEnabled = false, workout = true),
        )
        assertEquals(ConnectionServiceState.RunningConnectedDevice, started)
        assertEquals(ConnectionServiceAction.PromoteForeground(includeLocation = false), promote)
        val (tracking, _) = ConnectionServiceStateMachine.reduce(started, ConnectionServiceEvent.WorkoutLocationStarted)
        assertTrue(tracking.hasLocationType)

        // Bluetooth goes off half way: the route goes on, and once the workout is over the radio stops the service again.
        for (off in listOf(BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF)) {
            assertEquals(
                tracking to ConnectionServiceAction.None,
                ConnectionServiceStateMachine.reduce(tracking, ConnectionServiceEvent.BluetoothAdapterStateChanged(off)),
            )
        }
        val (after, _) = ConnectionServiceStateMachine.reduce(tracking, ConnectionServiceEvent.WorkoutLocationStopped)
        val (stopped, _) = ConnectionServiceStateMachine.reduce(
            after,
            ConnectionServiceEvent.BluetoothAdapterStateChanged(BluetoothAdapter.STATE_OFF),
        )
        assertEquals(ConnectionServiceState.Stopping(StopReason.BLUETOOTH_OFF), stopped)
    }

    @Test
    fun bluetoothOnNotifiesRadioOnAndOtherStatesNoOp() {
        val (nextOn, actionOn) = ConnectionServiceStateMachine.reduce(
            ConnectionServiceState.RunningConnectedDevice,
            ConnectionServiceEvent.BluetoothAdapterStateChanged(BluetoothAdapter.STATE_ON),
        )
        assertEquals(ConnectionServiceState.RunningConnectedDevice, nextOn)
        assertEquals(ConnectionServiceAction.NotifyBluetoothRadioOn, actionOn)

        for (ignored in listOf(BluetoothAdapter.STATE_TURNING_ON, BluetoothAdapter.ERROR)) {
            val (next, action) = ConnectionServiceStateMachine.reduce(
                ConnectionServiceState.RunningConnectedDevice,
                ConnectionServiceEvent.BluetoothAdapterStateChanged(ignored),
            )
            assertEquals(ConnectionServiceState.RunningConnectedDevice, next)
            assertEquals(ConnectionServiceAction.None, action)
        }
    }

    @Test
    fun startRequestedRefusesWhenBluetoothOffOrBackgroundDisabled() {
        assertFalse(ConnectionServiceStateMachine.canStart(bgEnabled = true, btEnabled = false))
        assertFalse(ConnectionServiceStateMachine.canStart(bgEnabled = false, btEnabled = true))
        assertFalse(ConnectionServiceStateMachine.canStart(bgEnabled = false, btEnabled = false))
        assertTrue(ConnectionServiceStateMachine.canStart(bgEnabled = true, btEnabled = true))

        val (btOffState, btOffAction) = ConnectionServiceStateMachine.reduce(
            ConnectionServiceState.Stopped,
            ConnectionServiceEvent.StartRequested(bgEnabled = true, btEnabled = false),
        )
        assertEquals(ConnectionServiceState.Stopping(StopReason.BLUETOOTH_OFF), btOffState)
        assertEquals(
            ConnectionServiceAction.StopSelf(StopReason.BLUETOOTH_OFF, teardownBluetoothLink = true),
            btOffAction,
        )

        val (bgOffState, bgOffAction) = ConnectionServiceStateMachine.reduce(
            ConnectionServiceState.Stopped,
            ConnectionServiceEvent.StartRequested(bgEnabled = false, btEnabled = true),
        )
        assertEquals(ConnectionServiceState.Stopping(StopReason.BACKGROUND_DISABLED), bgOffState)
        assertEquals(
            ConnectionServiceAction.StopSelf(StopReason.BACKGROUND_DISABLED, teardownBluetoothLink = false),
            bgOffAction,
        )
    }

    @Test
    fun workoutLocationStrictlyPromotesAndDemotesForegroundServiceType() {
        // Start into connectedDevice-only.
        val (s1, a1) = ConnectionServiceStateMachine.reduce(
            ConnectionServiceState.Stopped,
            ConnectionServiceEvent.StartRequested(bgEnabled = true, btEnabled = true),
        )
        assertEquals(ConnectionServiceState.RunningConnectedDevice, s1)
        assertEquals(ConnectionServiceAction.PromoteForeground(includeLocation = false), a1)
        assertTrue(s1.isRunning)
        assertFalse(s1.hasLocationType)

        // Workout GPS starts -> add location type.
        val (s2, a2) = ConnectionServiceStateMachine.reduce(s1, ConnectionServiceEvent.WorkoutLocationStarted)
        assertEquals(ConnectionServiceState.RunningConnectedDeviceAndLocation, s2)
        assertEquals(ConnectionServiceAction.PromoteForeground(includeLocation = true), a2)
        assertTrue(s2.hasLocationType)

        // Duplicate start while already tracking location -> idempotent no-op.
        val (s2Dup, a2Dup) = ConnectionServiceStateMachine.reduce(s2, ConnectionServiceEvent.WorkoutLocationStarted)
        assertEquals(ConnectionServiceState.RunningConnectedDeviceAndLocation, s2Dup)
        assertEquals(ConnectionServiceAction.None, a2Dup)

        // Repeat StartRequested while workout location is active preserves location type.
        val (s2Restart, a2Restart) = ConnectionServiceStateMachine.reduce(
            s2,
            ConnectionServiceEvent.StartRequested(bgEnabled = true, btEnabled = true),
        )
        assertEquals(ConnectionServiceState.RunningConnectedDeviceAndLocation, s2Restart)
        assertEquals(ConnectionServiceAction.PromoteForeground(includeLocation = true), a2Restart)

        // Workout GPS ends -> strictly drop location type back to connectedDevice-only.
        val (s3, a3) = ConnectionServiceStateMachine.reduce(s2, ConnectionServiceEvent.WorkoutLocationStopped)
        assertEquals(ConnectionServiceState.RunningConnectedDevice, s3)
        assertEquals(ConnectionServiceAction.PromoteForeground(includeLocation = false), a3)
        assertFalse(s3.hasLocationType)

        // Duplicate stop while not tracking location -> idempotent no-op.
        val (s3Dup, a3Dup) = ConnectionServiceStateMachine.reduce(s3, ConnectionServiceEvent.WorkoutLocationStopped)
        assertEquals(ConnectionServiceState.RunningConnectedDevice, s3Dup)
        assertEquals(ConnectionServiceAction.None, a3Dup)
    }

    @Test
    fun workoutLocationEventsNeverPromoteStoppedOrStoppingService() {
        for (state in listOf(
            ConnectionServiceState.Stopped,
            ConnectionServiceState.Stopping(StopReason.BLUETOOTH_OFF),
        )) {
            assertEquals(
                state to ConnectionServiceAction.None,
                ConnectionServiceStateMachine.reduce(state, ConnectionServiceEvent.WorkoutLocationStarted),
            )
            assertEquals(
                state to ConnectionServiceAction.None,
                ConnectionServiceStateMachine.reduce(state, ConnectionServiceEvent.WorkoutLocationStopped),
            )
        }
    }

    @Test
    fun backgroundToggleOffAndUserStopAndDestroyFollowLifecycle() {
        val (sBgOff, aBgOff) = ConnectionServiceStateMachine.reduce(
            ConnectionServiceState.RunningConnectedDevice,
            ConnectionServiceEvent.BackgroundToggleChanged(enabled = false),
        )
        assertEquals(ConnectionServiceState.Stopping(StopReason.BACKGROUND_DISABLED), sBgOff)
        assertEquals(
            ConnectionServiceAction.StopSelf(StopReason.BACKGROUND_DISABLED, teardownBluetoothLink = false),
            aBgOff,
        )

        val (sBgOffStopped, aBgOffStopped) = ConnectionServiceStateMachine.reduce(
            ConnectionServiceState.Stopped,
            ConnectionServiceEvent.BackgroundToggleChanged(enabled = false),
        )
        assertEquals(ConnectionServiceState.Stopped, sBgOffStopped)
        assertEquals(ConnectionServiceAction.None, aBgOffStopped)

        val (sUserStop, aUserStop) = ConnectionServiceStateMachine.reduce(
            ConnectionServiceState.RunningConnectedDeviceAndLocation,
            ConnectionServiceEvent.UserStopRequested,
        )
        assertEquals(ConnectionServiceState.Stopping(StopReason.USER_DISCONNECT), sUserStop)
        assertEquals(
            ConnectionServiceAction.StopSelf(StopReason.USER_DISCONNECT, teardownBluetoothLink = true),
            aUserStop,
        )

        val (sDestroyed, aDestroyed) = ConnectionServiceStateMachine.reduce(
            sUserStop,
            ConnectionServiceEvent.ServiceDestroyed,
        )
        assertEquals(ConnectionServiceState.Stopped, sDestroyed)
        assertEquals(ConnectionServiceAction.None, aDestroyed)
    }
}
