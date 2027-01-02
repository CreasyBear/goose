package com.noop.ui.biohack

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.biohack.BiohackMutationSignal
import com.noop.biohack.format.GooseDoseAction
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseMissing
import com.noop.biohack.format.button
import com.noop.biohack.format.count
import com.noop.biohack.format.refusal
import com.noop.biohack.format.running
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.Route
import com.noop.core.CoreBiohack
import com.noop.data.JournalStore
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseAction
import com.noop.ui.designsystem.components.GooseButton
import com.noop.ui.designsystem.components.GooseButtonKind
import com.noop.ui.designsystem.components.GooseCard
import com.noop.ui.designsystem.components.GooseEmptyState
import com.noop.ui.designsystem.components.GooseHeader
import com.noop.ui.designsystem.components.GooseHeaderTrailing
import com.noop.ui.designsystem.components.GooseIcon
import com.noop.ui.designsystem.components.GooseLibraryGroup
import com.noop.ui.designsystem.components.GooseLibraryPage
import com.noop.ui.designsystem.components.GooseListRow
import com.noop.ui.designsystem.components.GooseRowKind
import com.noop.ui.designsystem.components.GooseSection
import com.noop.ui.designsystem.components.GooseSheetButton
import com.noop.ui.designsystem.components.GooseShown
import com.noop.ui.designsystem.components.GooseText
import com.noop.ui.presenter.Recipe
import com.noop.ui.presenter.RecipesRead
import com.noop.ui.presenter.SupplyReads
import com.noop.ui.recovery.RecoveryRead
import com.noop.ui.recovery.valueOrNull
import com.noop.ui.today.TodayLevels

/** One dose row inside a loaded recipe section. */
private data class RecipeRow(val recipeId: String, val dose: CoreBiohack.RecipeDoseWire) {
    val id: String get() = "$recipeId#${dose.index}"
}

/** Why a dose cannot be logged as it stands, or null. */
internal fun recipeProblem(dose: CoreBiohack.RecipeDoseWire, read: RecipesRead): String? = when {
    read.isGone(dose) -> "It is not in your library any more"
    dose.problem == CoreBiohack.RecipeProblemWire.unitDoesNotFit -> GooseFormatter.refusal("unitMismatch")
    dose.problem == CoreBiohack.RecipeProblemWire.onlyVialExpired -> GooseFormatter.refusal("expiredLot")
    else -> null
}

/**
 * The recipes: page type 5. Each is a section with its doses, as the core finds them today, and one button that opens the Log sheet with
 * them. Nothing is saved from this page but a change of a recipe itself. The twin of `RecipesPage.swift`.
 *
 * [logDose] opens the Log sheet with nothing in it, and [logRecipe] with the doses of that recipe. Without the second the button is not there.
 */
@Composable
internal fun RecipesPage(
    back: () -> Unit,
    logDose: () -> Unit,
    logRecipe: ((recipeId: String) -> Unit)?,
    openCompound: (String) -> Unit,
    openCompounds: () -> Unit,
    openPrograms: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val zone = rememberDeviceZone()
    val doses by BiohackMutationSignal.generation.collectAsStateWithLifecycle()
    val journal by JournalStore.coreDataRevisions.collectAsStateWithLifecycle()
    var tries by remember { mutableIntStateOf(0) }
    val readState = remember { mutableStateOf<RecoveryRead<RecipesRead>>(RecoveryRead.Loading) }
    LaunchedEffect(zone, doses, journal, tries) {
        readState.value = RecoveryRead.of { SupplyReads.recipes(context, zone) }
    }

    val currentRead: RecoveryRead<RecipesRead> = readState.value
    RecipesPageBody(
        loadedRead = currentRead.valueOrNull(),
        hasFailed = currentRead is RecoveryRead.NotLoaded,
        retry = {
            readState.value = RecoveryRead.Loading
            tries++
        },
        back = back,
        logDose = logDose,
        logRecipe = logRecipe,
        openCompound = openCompound,
        openCompounds = openCompounds,
        openPrograms = openPrograms,
    )
}

@Composable
private fun RecipesPageBody(
    loadedRead: RecipesRead?,
    hasFailed: Boolean,
    retry: () -> Unit,
    back: () -> Unit,
    logDose: () -> Unit,
    logRecipe: ((recipeId: String) -> Unit)?,
    openCompound: (String) -> Unit,
    openCompounds: () -> Unit,
    openPrograms: (() -> Unit)?,
) {
    if (loadedRead == null) {
        RecipesPageUnloaded(
            hasFailed = hasFailed,
            retry = retry,
            back = back,
            logDose = logDose,
            openCompounds = openCompounds,
            openPrograms = openPrograms,
        )
    } else {
        RecipesPageLoaded(
            read = loadedRead,
            back = back,
            logDose = logDose,
            logRecipe = logRecipe,
            openCompound = openCompound,
            openCompounds = openCompounds,
            openPrograms = openPrograms,
        )
    }
}

@Composable
private fun RecipesPageUnloaded(
    hasFailed: Boolean,
    retry: () -> Unit,
    back: () -> Unit,
    logDose: () -> Unit,
    openCompounds: () -> Unit,
    openPrograms: (() -> Unit)?,
) {
    GooseLibraryPage(
        header = GooseHeader(
            title = "Recipes", back = GooseAction("Back", run = back),
            trailing = GooseHeaderTrailing.Action(GooseAction("New recipe", run = logDose), GooseIcon.Plus),
        ),
        groups = listOf(GooseLibraryGroup("Recipes", items = listOf("waiting"))),
        key = { it }, modifier = Modifier.testTag("sheet.stackRecipes"),
        card = if (!hasFailed) null else {
            {
                GooseCard(
                    title = "Your recipes did not load", lines = listOf("Goose could not read the recipes from the phone."),
                    buttons = listOf(GooseSheetButton(GooseAction("Try again", run = retry), GooseButtonKind.Main)),
                )
            }
        },
        empty = null,
        related = listOf(
            GooseSection("Related") {
                if (openPrograms != null) {
                    GooseListRow(
                        title = "Programs", kind = GooseRowKind.Link(null),
                        modifier = Modifier.testTag("stackRecipes.programs"), open = openPrograms,
                    )
                }
                GooseListRow(
                    title = "All compounds", kind = GooseRowKind.Link(null),
                    modifier = Modifier.testTag("stackRecipes.compounds"), open = openCompounds,
                )
            },
        ),
    ) {
        GooseListRow(title = "Recipes", kind = GooseRowKind.Reading(if (hasFailed) GooseShown.Missing(GooseMissing.NotLoaded) else GooseShown.Loading))
    }
}

@Composable
private fun RecipesPageLoaded(
    read: RecipesRead,
    back: () -> Unit,
    logDose: () -> Unit,
    logRecipe: ((recipeId: String) -> Unit)?,
    openCompound: (String) -> Unit,
    openCompounds: () -> Unit,
    openPrograms: (() -> Unit)?,
) {
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    val recipeList: List<Recipe> = read.recipes
    GooseLibraryPage(
        header = GooseHeader(
            title = "Recipes", back = GooseAction("Back", run = back),
            trailing = GooseHeaderTrailing.Action(GooseAction("New recipe", run = logDose), GooseIcon.Plus),
        ),
        groups = recipeList.map { recipe ->
            GooseLibraryGroup(
                title = recipe.stored.name, count = recipe.doses.size,
                action = GooseAction("Edit", spoken = "Edit ${recipe.stored.name}") { editing = recipe.stored.id }, opensPage = true,
                items = recipe.doses.map { RecipeRow(recipe.stored.id, it) }, note = logRecipe?.let { log -> { LogButton(recipe) { log(recipe.stored.id) } } },
            )
        },
        key = { it.id }, modifier = Modifier.testTag("sheet.stackRecipes"),
        card = null,
        empty = {
            GooseEmptyState(
                "No recipes", "Put two doses in a stack and tap Save as recipe. It is then listed here.", Modifier.testTag("stackRecipes.empty"),
                button = GooseAction("Log dose", run = logDose),
            )
        },
        related = listOfNotNull(
            if (recipeList.isEmpty()) null
            else GooseSection("Make another", above = { GooseText("Log two or more doses together, then choose Save as recipe.", GooseType.Body) }) {},
            GooseSection("Related") {
                if (openPrograms != null) {
                    GooseListRow(
                        title = "Programs",
                        kind = GooseRowKind.Link(if (read.programsRunning == 0) "None" else GooseFormatter.running(read.programsRunning)),
                        modifier = Modifier.testTag("stackRecipes.programs"), open = openPrograms,
                    )
                }
                GooseListRow(
                    title = "All compounds", kind = GooseRowKind.Link(GooseFormatter.count(read.offered)),
                    modifier = Modifier.testTag("stackRecipes.compounds"), open = openCompounds,
                )
            },
        ),
    ) { row ->
        RecipeDoseRow(row, read, openCompound)
    }

    val editingId: String? = editing
    if (editingId != null) {
        val recipe = recipeList.firstOrNull { it.stored.id == editingId }
        if (recipe != null) {
            val taken = recipeList.filter { it.stored.id != recipe.stored.id }.map { it.stored.name }
            RecipeForm(recipe, read, taken = taken) { editing = null }
        }
    }
}

@Composable
private fun RecipeDoseRow(row: RecipeRow, recipes: RecipesRead, openCompound: (String) -> Unit) {
    val dose = row.dose
    val spec = recipes.spec(dose.compoundId)
    GooseListRow(
        title = spec?.name ?: dose.compoundName ?: VialLine.UNKNOWN_COMPOUND,
        kind = GooseRowKind.Value(GooseShown.Value(GooseFormatter.amount(dose.amount, DoseUnit.valueOf(dose.unit.name)))),
        modifier = Modifier.testTag("stackRecipes.dose.${row.id}"), detail = GooseFormatter.route(Route.valueOf(dose.route)),
        note = recipeProblem(dose, recipes), mark = TodayLevels.mark(dose.compoundId, spec), open = { openCompound(dose.compoundId) },
    )
}

/** It opens the Log sheet, where each injection still asks for its vial and its site, and where the save is. */
@Composable
private fun LogButton(recipe: Recipe, log: () -> Unit) = Column(
    Modifier.fillMaxWidth().padding(top = GooseSpacing.S8), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
    horizontalAlignment = Alignment.CenterHorizontally,
) {
    val label = GooseFormatter.button(GooseDoseAction.Log, recipe.doses.size)
    GooseButton(
        label, GooseButtonKind.Secondary, Modifier.fillMaxWidth().testTag("stackRecipes.row.${recipe.stored.id}"), spoken = "$label, ${recipe.stored.name}",
        press = log,
    )
    GooseText("Opens the Log sheet with these doses. Nothing is saved before you log them there.", GooseType.Detail)
}
