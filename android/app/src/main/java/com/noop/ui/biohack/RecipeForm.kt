package com.noop.ui.biohack

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.deleteButton
import com.noop.biohack.format.deleted
import com.noop.biohack.format.removedDose
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.Route
import com.noop.core.CoreDoseRules
import com.noop.core.runCatchingCancellable
import com.noop.ui.LocalGooseNotices
import com.noop.ui.capture.exactAmountText
import com.noop.ui.designsystem.components.GooseAction
import com.noop.ui.designsystem.components.GooseButton
import com.noop.ui.designsystem.components.GooseButtonKind
import com.noop.ui.designsystem.components.GooseCapturePage
import com.noop.ui.designsystem.components.GooseCapturePane
import com.noop.ui.designsystem.components.GooseField
import com.noop.ui.designsystem.components.GooseFieldKind
import com.noop.ui.designsystem.components.GooseListRow
import com.noop.ui.designsystem.components.GooseRowKind
import com.noop.ui.designsystem.components.GooseSection
import com.noop.ui.designsystem.components.GooseSheetButton
import com.noop.ui.designsystem.components.GooseSheetFooter
import com.noop.ui.designsystem.components.GooseSheetQuestion
import com.noop.ui.presenter.Recipe
import com.noop.ui.presenter.RecipesRead
import com.noop.ui.presenter.SupplyReads
import com.noop.ui.today.TodayLevels
import kotlinx.coroutines.launch

private data class RecipeItem(
    val index: Int, val compoundId: String, val name: String, val entry: CoreDoseRules.DoseEntry, val route: Route,
    /** Taken out, and still there to be put back until the sheet closes. */
    val isOut: Boolean = false,
) {
    /** A decimal comma is a number. */
    val plain: CoreDoseRules.DoseEntry get() = entry.copy(amountText = entry.amountText.replace(',', '.'))
    val quantity: DoseQuantity? get() = plain.quantity
    val readout get() = GooseFormatter.amount(entry.amountText, entry.unit)
}

private const val STACKS_STAY = "Stacks already logged stay"

/**
 * A recipe, changed or deleted: page type 4, a form. Its name, then one row for each dose, each with its pane. A stack that was logged
 * from it keeps what was logged. The twin of `RecipeForm.swift`.
 */
@Composable
internal fun RecipeForm(recipe: Recipe, read: RecipesRead, taken: List<String>, close: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val notices = LocalGooseNotices.current
    val zone = rememberDeviceZone()
    val stored = recipe.stored
    val original = remember(stored.id) {
        recipe.doses.map { dose ->
            RecipeItem(
                dose.index, dose.compoundId, read.spec(dose.compoundId)?.name ?: dose.compoundName ?: VialLine.UNKNOWN_COMPOUND,
                CoreDoseRules.DoseEntry(exactAmountText(dose.amount), DoseUnit.valueOf(dose.unit.name)), Route.valueOf(dose.route),
            )
        }
    }
    var name by remember(stored.id) { mutableStateOf(stored.name) }
    var items by remember(stored.id) { mutableStateOf(original) }
    var open by remember { mutableStateOf<Int?>(null) }
    var asksToClose by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }

    val typedName = name.trim()
    val isTaken = taken.any { it.equals(typedName, ignoreCase = true) }
    val isChanged = typedName != stored.name || items != original
    val kept = items.filter { !it.isOut }
    // What Save waits for.
    val missing = when {
        typedName.isEmpty() -> "Enter a name"
        isTaken -> "Enter another name"
        kept.isEmpty() -> "Keep at least one dose"
        else -> kept.firstOrNull { it.quantity == null }?.let { "Enter the dose of ${it.name}" }
    }

    fun change(index: Int, edit: (RecipeItem) -> RecipeItem) {
        items = items.map { if (it.index == index) edit(it) else it }
    }

    fun write(title: String?, changes: List<String>, work: suspend () -> Boolean) {
        if (working) return
        working = true
        problem = null
        scope.launch {
            val failed = runCatchingCancellable { check(work()) { "the recipe was not there" } }.exceptionOrNull()
            if (failed != null) {
                working = false
                problem = notSavedWords(failed)
                return@launch
            }
            SupplyNotices.saved("recipe", context, notices, zone, title, changes)
            close()
        }
    }

    // What the form does not show stays as it is stored: how a dose is released, its preset, its place in time, the recipe's own label.
    fun save() = write(null, emptyList()) {
        SupplyReads.saveRecipe(context, zone, stored.id, typedName, kept.mapNotNull { item ->
            val quantity = item.quantity ?: return@mapNotNull null
            stored.items.getOrNull(item.index)?.copy(doseAmount = quantity.amount, doseUnit = quantity.unit.name, route = item.route.name)
        })
    }

    // At once, with its Undo. The stacks that were logged from it stay.
    fun delete() = write(GooseFormatter.deleted(stored.name), listOf(STACKS_STAY)) { SupplyReads.deleteRecipe(context, zone, stored.id) }

    GooseCapturePage(
        title = stored.name, dismiss = { if (!working) { if (isChanged) asksToClose = true else close() } },
        footer = {
            GooseSheetFooter(
                lines = if (isChanged) listOf("$STACKS_STAY as they are") else emptyList(), problem = problem, working = working,
                buttons = listOf(
                    GooseSheetButton(
                        GooseAction(missing ?: if (isChanged) "Save recipe" else "No changes yet", enabled = missing == null && isChanged, run = ::save), GooseButtonKind.Main,
                    ),
                ),
            )
        },
        settings = {
            for (item in items) {
                if (item.isOut) {
                    GooseListRow(
                        title = GooseFormatter.removedDose(item.readout, item.name), kind = GooseRowKind.Fact(), inSheet = true,
                        action = GooseAction("Put back", spoken = "Put back ${item.name}") { change(item.index) { it.copy(isOut = false) } },
                    )
                } else {
                    GooseListRow(
                        title = item.name, kind = GooseRowKind.Link(if (item.quantity == null) "Enter an amount" else item.readout.text),
                        modifier = Modifier.testTag("recipe.dose.${item.index}"), detail = GooseFormatter.route(item.route),
                        mark = TodayLevels.mark(item.compoundId, read.spec(item.compoundId)), inSheet = true, open = { open = item.index },
                    )
                }
            }
        },
        modifier = Modifier.testTag("sheet.recipe"),
        question = if (!asksToClose) null else GooseSheetQuestion(
            title = "Close without saving?", sentences = listOf("The recipe stays as it was."),
            buttons = listOf(
                GooseSheetButton(GooseAction("Discard changes", run = close), GooseButtonKind.Destructive),
                GooseSheetButton(GooseAction("Keep editing") { asksToClose = false }, GooseButtonKind.Main),
            ),
        ),
        pane = items.firstOrNull { it.index == open }?.let { item ->
            dosePane(item, read, units = rememberDoseUnits(item.compoundId, item.plain), change = { edit -> change(item.index, edit) }) { open = null }
        },
        fields = {
            GooseField(
                "Name", name, { name = it }, Modifier.testTag("recipe.name"), error = if (isTaken) "Another recipe has this name" else null, id = "recipe.name",
            )
        },
        last = {
            GooseButton(GooseFormatter.deleteButton(stored.name), GooseButtonKind.Destructive, Modifier.testTag("recipe.delete"), enabled = !working, press = ::delete)
        },
    )
}

private fun dosePane(
    item: RecipeItem, read: RecipesRead, units: List<CoreDoseRules.DoseEntry>, change: ((RecipeItem) -> RecipeItem) -> Unit, back: () -> Unit,
) = GooseCapturePane(
    title = "Dose", back = back, line = item.name, mark = TodayLevels.mark(item.compoundId, read.spec(item.compoundId)),
    footer = {
        GooseSheetFooter(
            lines = emptyList(),
            buttons = listOf(
                GooseSheetButton(
                    GooseAction("Take out of the recipe", spoken = "Take ${item.name} out of the recipe") {
                        change { it.copy(isOut = true) }
                        back()
                    },
                    GooseButtonKind.Secondary,
                ),
            ),
        )
    },
    sections = listOf(
        GooseSection("Unit") {
            for (unit in units) GooseListRow(
                title = unit.unit.symbol, kind = GooseRowKind.Pick(unit.unit == item.entry.unit), inSheet = true, open = { change { it.copy(entry = unit) } },
            )
        },
        GooseSection("Route") {
            for (route in Route.entries) GooseListRow(
                title = GooseFormatter.route(route), kind = GooseRowKind.Pick(route == item.route), inSheet = true, open = { change { it.copy(route = route) } },
            )
        },
    ),
) {
    GooseField(
        "Amount", item.entry.amountText, { typed -> change { it.copy(entry = it.entry.copy(amountText = typed)) } }, unit = item.entry.unit.symbol,
        error = if (item.quantity == null) "Enter a number above 0" else null, kind = GooseFieldKind.Number, id = "recipe.amount.${item.index}",
    )
}
