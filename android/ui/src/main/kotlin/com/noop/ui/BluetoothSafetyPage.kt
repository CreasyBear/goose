package com.noop.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseText

enum class BluetoothControl { Writes, History, FastLink, Repair, Broadcast, Service, Probe, Pair, Unbonded, Retry, DeepData, RawEcg }

data class BluetoothGate(
    val control: BluetoothControl,
    val group: String,
    val title: String,
    val detail: String,
    val checked: Boolean,
    val enabled: Boolean = true,
    val target: Boolean = !checked,
)

data class BluetoothSafetyPageIntent(val control: BluetoothControl, val enabled: Boolean)

@Composable
fun BluetoothSafetyPage(read: DiagnosticsRead, send: (BluetoothSafetyPageIntent) -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
        if (read.sample) {
            GooseText("Locked in Sample", GooseType.Body)
            return@Column
        }
        GooseText("Everything here is off until you turn it on. Goose never sends a command that restarts, erases, resets or updates the strap.", GooseType.Body)
        read.gates.groupBy { it.group }.forEach { (title, gates) ->
            FoodSectionHeader(title, null, null, null)
            gates.forEach { gate ->
                FoodToggleRow(gate.title, gate.detail, gate.checked, gate.enabled) {
                    send(BluetoothSafetyPageIntent(gate.control, gate.target))
                }
                FoodDivider()
            }
        }
    }
}
