package com.noop.ui.biohack

import androidx.compose.runtime.Composable
import com.noop.biohack.PkInventoryItem
import com.noop.biohack.PkPreset
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkPresetMode
import com.noop.biohack.pk.ScheduleStepKind
import com.noop.ui.capture.PkStackBundleResolver
import com.noop.ui.capture.exactAmountText
import com.noop.ui.designsystem.GooseConfirmModal

/**
 * What Goose asks before something goes that it cannot bring back: a schedule, a compound, a stack, a preset, a count, a
 * note (SHARED-045). Every word of these questions is in this file. [detail] says what goes with it and what stays.
 */
internal data class LossQuestion(val title: String, val detail: String, val confirm: String) {
    val message: String get() = "$detail $CANNOT_UNDO"

    companion object {
        const val CANNOT_UNDO = "This cannot be undone."
        const val DELETE = "Delete"
        const val KEEP = "Keep"
        const val REPLACE = "Replace"
        const val CHANGE = "Change"

        private fun delete(name: String, detail: String) = LossQuestion("Delete $name?", detail, DELETE)

        private fun name(spec: PkCompoundSpec) = formatConsumerCompoundName(spec.id, spec.name)

        /** [compoundName] as the page shows it. */
        fun schedule(compoundName: String) = delete(
            "the ${compoundName.substringBefore(" (")} schedule",
            "Its doses to come go, and so do its missed and skipped days. Logged doses stay.",
        )

        /** A saved stack is kept as one preset for each compound, so deleting such a preset takes the compound out of the stack. */
        fun preset(preset: PkPreset): LossQuestion {
            val (stack, item) = PkStackBundleResolver.savedStackItem(preset)
                ?: return delete(
                    preset.label,
                    if (preset.mode == PkPresetMode.VIAL_RECONSTITUTION) "Vials and logged doses stay. A vial made with it loses its saved dose." else "Vials and logged doses stay.",
                )
            return delete("$item from $stack", "The rest of the stack and logged doses stay.")
        }

        fun supplyCounter(spec: PkCompoundSpec, counter: PkInventoryItem) = delete(
            "the ${name(spec)} supply counter",
            "It says ${exactAmountText(counter.remainingAmount)} ${counter.unitLabel} left. Vials and logged doses stay.",
        )

        fun halfLife(spec: PkCompoundSpec) = delete(
            "your half-life for ${name(spec)}", "Its levels go back to the library's half-life, for past doses too. Logged doses stay.",
        )

        fun replaceStack(stack: String, changed: List<PkStackBundleResolver.Replacement>): LossQuestion {
            if (changed.all { it.removed.isEmpty() }) {
                val names = changed.joinToString(", ") { it.compound }
                return LossQuestion("Replace $stack?", "You already have a stack with this name. Its saved amount for $names goes. Logged doses stay.", REPLACE)
            }
            fun amount(member: PkStackBundleResolver.Member) = member.quantity?.let { GooseFormatter.amount(it.amount, it.unit).text }
            fun describe(members: List<PkStackBundleResolver.Member>) = members.joinToString(", ") { member ->
                listOfNotNull(amount(member), member.route?.let { GooseFormatter.route(it) }).joinToString(" ")
            }
            val changes = changed.joinToString(" ") { change ->
                val name = change.compound
                val old = change.removed
                val new = change.added
                when {
                    old.all { it.route == null && it.quantity == null } -> "The saved amount for $name goes."
                    new.isEmpty() -> "This removes $name (${describe(old)})."
                    old.size == 1 && new.size == 1 && old.single().route != null && new.single().quantity != null &&
                        old.single().quantity?.toCanonical() == new.single().quantity?.toCanonical() -> {
                        "The route for $name (${amount(new.single())}) changes " +
                            "from ${GooseFormatter.route(old.single().route)} to ${GooseFormatter.route(new.single().route)}."
                    }
                    else -> "The saved doses for $name change from ${describe(old)} to ${describe(new)}."
                }
            }
            return LossQuestion("Replace $stack?", "$changes Logged doses stay.", REPLACE)
        }

        fun doseNote(time: String) = delete("the note from $time", "Its mood, strength and words go. The dose stays.")

        /** [entered] is the amount with its unit, as the row shows it. */
        fun answer(question: String, entered: String) = delete("your answer for $question", "You entered $entered.")

        /**
         * Saving [edited] over [saved] when the kind was changed and the form no longer shows part of what was there: the later
         * steps of a titration, the days on and off of a cycle, or the washouts of a trial. Null when nothing hidden goes.
         */
        fun scheduleEdit(saved: DoseSchedule, edited: DoseSchedule, compoundName: String): LossQuestion? {
            val doseSteps = { s: DoseSchedule -> s.steps.count { it.stepKind != ScheduleStepKind.WASHOUT } }
            val hidesSteps = edited.cycleOnDays != null || edited.steps.any { it.stepKind == ScheduleStepKind.WASHOUT }
            val before = doseSteps(saved)
            val on = saved.cycleOnDays
            val off = saved.cycleOffDays
            val gone = listOfNotNull(
                (if (before > 2) "steps 2 to $before" else "step 2").takeIf { hidesSteps && before > 1 },
                "its $on days on and $off days off".takeIf { on != null && off != null && edited.cycleOnDays == null },
                "its washouts".takeIf { doseSteps(saved) < saved.steps.size && doseSteps(edited) == edited.steps.size },
            )
            if (gone.isEmpty()) return null
            return LossQuestion(
                "Change the ${compoundName.substringBefore(" (")} schedule?", "Changing this removes ${gone.joinToString(" and ")}. Logged doses stay.", CHANGE,
            )
        }
    }
}

/** Asks [question] while there is one. Tapping outside keeps the thing, as [LossQuestion.KEEP] does. */
@Composable
internal fun AskBeforeLoss(question: LossQuestion?, onKeep: () -> Unit, onConfirm: () -> Unit) {
    if (question == null) return
    GooseConfirmModal(
        title = question.title, message = question.message, confirmLabel = question.confirm, dismissLabel = LossQuestion.KEEP,
        destructive = true, onConfirm = onConfirm, onDismiss = onKeep,
    )
}
