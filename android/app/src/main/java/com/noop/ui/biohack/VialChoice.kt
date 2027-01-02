package com.noop.ui.biohack

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.noop.biohack.DueVial
import com.noop.biohack.PkPendingScheduleItem
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.pk.DoseUnit
import com.noop.core.CoreBiohack
import com.noop.ui.designsystem.CoreText
import com.noop.ui.designsystem.GooseCoreNavRow
import com.noop.ui.designsystem.GooseCustomModal
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.today.drawText

/** What the button of a due dose says while more than one vial could give it, in place of Take. */
internal const val CHOOSE_A_VIAL = "Choose a vial"

/** `4 mg left`. */
internal fun CoreBiohack.DueDoseLotWire.leftText(): String = "${GooseFormatter.vialBalance(remainingAmount, unitLabel).text} left"

/** `5 mg/mL`, or `2500 IU/mL`: the strength the core gives. Null when it gives none. */
internal fun CoreBiohack.DueDoseLotWire.strengthText(): String? =
    strength?.let { GooseFormatter.vialMeasure(it.perMl, "${DoseUnit.valueOf(it.unit.name).symbol}/mL").text }

/** The vial's name among [vials]: with what is left in it when two share a name, so the wearer can tell them apart. */
internal fun CoreBiohack.DueDoseLotWire.nameAmong(vials: List<DueVial>): String =
    vialName(label, remainingAmount, unitLabel, vials.map { it.lot.label })

/** The name of the usable vial [lotId] of this dose, or null when it is not one of them. */
internal fun PkPendingScheduleItem.vialNamed(lotId: String): String? = usableVials.firstOrNull { it.lot.lotId == lotId }?.lot?.nameAmong(usableVials)

/** [label], with [left] added when more than one of [labels] reads the same. */
internal fun vialName(label: String, left: Double, unit: String, labels: List<String>): String =
    if (labels.count { it.trim().equals(label.trim(), ignoreCase = true) } > 1) {
        "$label (${GooseFormatter.vialBalance(left, unit).text} left)"
    } else label

/**
 * The vials a due dose could be drawn from, the one to use first on top, then "No vial". [dose] is what the draws are for,
 * `2.5 mg Tirzepatide`. A tap on one is the answer; tapping outside takes nothing. [takes] is false where the dose goes to the
 * tray first.
 */
@Composable
internal fun VialChoice(dose: String, vials: List<DueVial>, onDismiss: () -> Unit, takes: Boolean = true, onPick: (DueVial?) -> Unit) {
    val colors = GooseTheme.colors
    GooseCustomModal(onDismissRequest = onDismiss) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
        ) {
            CoreText(CHOOSE_A_VIAL, role = GooseType.SectionHeading, color = colors.contentPrimary)
            CoreText(if (takes) "For $dose. Picking one takes the dose." else "For $dose.", role = GooseType.Caption, color = colors.contentSecondary)
            vials.forEach { vial ->
                val title = vial.lot.nameAmong(vials)
                GooseCoreNavRow(
                    title = title,
                    subtitle = listOfNotNull(vial.lot.strengthText(), vial.lot.leftText().takeIf { title == vial.lot.label }).joinToString(" · "),
                    valueText = vial.lot.drawText(),
                    onClick = { onPick(vial) },
                )
            }
            GooseCoreNavRow(title = "No vial", subtitle = "No vial goes down", onClick = { onPick(null) })
        }
    }
}
