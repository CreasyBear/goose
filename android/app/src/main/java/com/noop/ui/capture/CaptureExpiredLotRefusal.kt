package com.noop.ui.capture

import androidx.compose.runtime.Composable
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseReadout
import com.noop.biohack.format.hasExpired
import com.noop.biohack.format.keepVialButton
import com.noop.biohack.format.leftIn
import com.noop.biohack.format.notDrawnFrom
import com.noop.biohack.format.tookFromButton
import com.noop.biohack.format.tooLittleLeft
import com.noop.biohack.format.useBy
import com.noop.biohack.format.useVialButton
import com.noop.biohack.pk.DoseQuantity
import com.noop.ui.designsystem.components.GooseAction
import com.noop.ui.designsystem.components.GooseButtonKind
import com.noop.ui.designsystem.components.GooseCard
import com.noop.ui.designsystem.components.GooseCompareRow
import com.noop.ui.designsystem.components.GooseSheetButton
import com.noop.ui.designsystem.components.GooseSheetCompare
import com.noop.ui.designsystem.components.GooseShown
import com.noop.ui.presenter.DoseVial
import java.time.LocalDate

internal object CaptureLotSanitizer {
    /** Strips internal ID tokens (`lot_bpc_expired_0rem`) into calm, human-readable lot labels. */
    fun humanLotName(rawLotId: String?, compoundName: String, isExpired: Boolean): String {
        val cleaned = rawLotId
            ?.takeIf { it.isNotBlank() && !it.startsWith("lot_", ignoreCase = true) && '_' !in it }
            ?.trim()
        if (cleaned != null) return cleaned
        return if (isExpired) "$compoundName · expired lot" else "$compoundName · active lot"
    }
}

/**
 * The card at the top of the Vial pane: which vial cannot give the dose, why, and the way forward by name. Every number in it is
 * in the unit the wearer typed: a step from µg to mg in the head goes wrong by a thousand.
 *
 * [other] is a vial that can give the dose, and [otherIsPicked] is true when the dose has that one already. [words] says a reason
 * that is neither its last day nor what is left in it. [quantity] is null for an amount that is not recorded.
 */
@Composable
internal fun VialRefusalCard(
    vial: DoseVial,
    dose: GooseReadout,
    quantity: DoseQuantity?,
    today: LocalDate,
    other: DoseVial?,
    otherIsPicked: Boolean,
    useOther: () -> Unit,
    useNone: () -> Unit,
    changeAmount: () -> Unit,
    taken: () -> Unit,
    words: String? = null,
) {
    val forward = GooseSheetButton(
        when {
            other == null -> GooseAction("Log with no vial") { useNone() }
            otherIsPicked -> GooseAction(GooseFormatter.keepVialButton(other.name)) { useOther() }
            else -> GooseAction(GooseFormatter.useVialButton(other.name)) { useOther() }
        },
        GooseButtonKind.Main,
    )
    val alreadyTaken = if (!vial.asksIfTaken) emptyList() else {
        listOf(GooseSheetButton(GooseAction(GooseFormatter.tookFromButton(vial.name)) { taken() }, GooseButtonKind.Quiet))
    }
    val unit = vial.unit
    when {
        vial.refusal == "expiredLot" -> GooseCard(
            title = GooseFormatter.hasExpired(vial.name), lines = listOfNotNull(vial.lastDay?.let { GooseFormatter.notDrawnFrom(it, today) }),
            buttons = alreadyTaken + forward,
        )
        vial.refusal == "lotTooSmall" && unit != null -> GooseCard(
            title = GooseFormatter.tooLittleLeft(vial.name),
            buttons = alreadyTaken + GooseSheetButton(GooseAction("Change amount") { changeAmount() }, GooseButtonKind.Secondary) + forward,
        ) {
            GooseCompareRow(
                listOf(
                    GooseSheetCompare(
                        GooseFormatter.leftIn(vial.name), GooseShown.Value(GooseFormatter.amountLeft(vial.left, unit, quantity?.unit)),
                        line = vial.lastDay?.let { GooseFormatter.useBy(it, today) },
                    ),
                    GooseSheetCompare(
                        "This dose needs", GooseShown.Value(dose),
                        line = quantity?.let { GooseFormatter.moreThanLeft(it.amount, it.unit, vial.left, unit) },
                    ),
                ),
            )
        }
        else -> GooseCard(title = words ?: GooseFormatter.tooLittleLeft(vial.name), buttons = alreadyTaken + forward)
    }
}
