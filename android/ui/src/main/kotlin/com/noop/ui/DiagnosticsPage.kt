package com.noop.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseText

data class DiagnosticsRead(
    val sample: Boolean,
    val link: String = "Not connected",
    val battery: String? = null,
    val synced: String? = null,
    val bond: String? = null,
    val archive: Boolean = false,
    val gates: List<BluetoothGate> = emptyList(),
    val motionAllowed: Boolean = false,
    val motionRefusal: String? = "Unavailable",
    val canStop: Boolean = false,
    val rateHz: Int? = null,
    val note: String? = null,
)

enum class DiagnosticsPageIntent { Strap, Archive, Motion, Bluetooth, Sensors, System }

@Composable
fun DiagnosticsPage(read: DiagnosticsRead, send: (DiagnosticsPageIntent) -> Unit) {
    Column(Modifier.fillMaxWidth().testTag("diagnostics"), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
        if (read.sample) {
            GooseText("Strap controls and logs are unavailable in Sample.", GooseType.Body)
            return@Column
        }
        FoodSectionHeader("Connection", null, null, null)
        FoodNavigableRow("Strap", read.bond, read.link) { send(DiagnosticsPageIntent.Strap) }
        FoodDivider()
        GooseText(read.synced ?: "Last full sync · Not known", GooseType.RowTitle)
        FoodDivider()
        GooseText("Battery · ${read.battery ?: "Not known"}", GooseType.RowTitle)
        FoodSectionHeader("Readings", null, null, null)
        FoodNavigableRow("ECG recordings", "Saved on this phone", null, read.archive) {
            send(DiagnosticsPageIntent.Archive)
        }
        FoodDivider()
        FoodNavigableRow("Sensors", "MG capabilities and live traces", null) { send(DiagnosticsPageIntent.Sensors) }
        FoodSectionHeader("Logs", null, null, null)
        FoodNavigableRow("System and logs", "Review a redacted report before sharing", null) { send(DiagnosticsPageIntent.System) }
        FoodSectionHeader("For testing", null, null, null)
        FoodNavigableRow("Motion recording", "Movement and turning", read.note) { send(DiagnosticsPageIntent.Motion) }
        FoodDivider()
        FoodNavigableRow("Advanced Bluetooth", "What Goose may do on the strap", null) { send(DiagnosticsPageIntent.Bluetooth) }
    }
}
