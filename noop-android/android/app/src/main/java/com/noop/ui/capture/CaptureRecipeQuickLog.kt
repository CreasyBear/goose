package com.noop.ui.capture

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import com.noop.ui.designsystem.GooseDot
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import com.noop.biohack.PkPreset
import com.noop.biohack.StackRecipe
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.compoundGone
import com.noop.biohack.format.refusal
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSourceKind
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.KineticModel
import com.noop.biohack.pk.PkCompoundCategory
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkProvenance
import com.noop.biohack.pk.PkProvenanceTier
import com.noop.biohack.pk.Route
import com.noop.core.CoreBiohack
import com.noop.core.runCatchingCancellable
import com.noop.ui.biohack.StagedIntakeItem
import com.noop.ui.biohack.isInjectableOrVialCompound
import com.noop.ui.designsystem.Core14Type
import com.noop.ui.designsystem.CoreText
import com.noop.ui.designsystem.GooseCompoundColors
import com.noop.ui.designsystem.GooseCoreActionPill
import com.noop.ui.designsystem.GoosePeekingSheetDeck
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseSurface
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.Signal
import com.noop.ui.designsystem.Tier
import com.noop.ui.designsystem.Wash
import com.noop.ui.designsystem.components.GooseAction
import com.noop.ui.designsystem.components.GooseButtonKind
import com.noop.ui.designsystem.components.GooseCapturePane
import com.noop.ui.designsystem.components.GooseEmptyState
import com.noop.ui.designsystem.components.GooseField
import com.noop.ui.designsystem.components.GooseListRow
import com.noop.ui.designsystem.components.GooseRowKind
import com.noop.ui.designsystem.components.GooseSection
import com.noop.ui.designsystem.components.GooseSheetButton
import com.noop.ui.designsystem.components.GooseSheetFooter
import com.noop.ui.designsystem.components.GooseText
import com.noop.ui.presenter.CaptureDeckController
import java.util.Locale
import kotlinx.coroutines.launch

/**
 * The doses that one tap on a recipe puts in the stack. None is left out: [problems] has the words for one that cannot be saved, and
 * [vialsExpired] the injections whose every open vial has expired, all by the dose's key.
 */
internal data class RecipeDoses(val doses: List<StagedIntakeItem.Dose>, val problems: Map<String, String>, val vialsExpired: Set<String>)

/**
 * The core's answer for a recipe (`biohack.recipeDoses`) as the doses of the stack, all stamped with the recipe so the store logs them
 * as one stack. Whether an item can be logged is the core's to say. It calls gone a compound it has no name for, and the app's own
 * library has names for more, so that is asked first.
 */
internal fun stagedRecipeDoses(
    recipe: CoreBiohack.StackRecipeWire,
    answer: CoreBiohack.RecipeDosesResponse,
    compounds: List<PkCompoundSpec>,
    deleted: Set<String>,
    presets: List<PkPreset>,
    slotPrefix: String,
): RecipeDoses {
    val stamp = StackRecipe(recipe.name, recipe.signature)
    val problems = mutableMapOf<String, String>()
    val expired = mutableSetOf<String>()
    val doses = answer.doses.map { item ->
        val key = "dose:recipe:${recipe.id}:${item.index}:$slotPrefix"
        val unit = DoseUnit.valueOf(item.unit.name)
        val route = Route.valueOf(item.route)
        val formulation = Formulation.valueOf(item.formulation)
        val known = compounds.firstOrNull { it.id.equals(item.compoundId, ignoreCase = true) }
        val isGone = known == null || deleted.any { it.equals(known.id, ignoreCase = true) }
        when {
            isGone -> problems[key] = GooseFormatter.compoundGone()
            item.problem == CoreBiohack.RecipeProblemWire.unitDoesNotFit ||
                item.problem == CoreBiohack.RecipeProblemWire.compoundGone && unit.family != known?.unitFamily ->
                problems[key] = GooseFormatter.refusal("unitMismatch")
            item.problem == CoreBiohack.RecipeProblemWire.onlyVialExpired -> expired += key
        }
        val spec = known ?: goneCompound(item, route, formulation, unit)
        StagedIntakeItem.Dose(
            key = key,
            compoundSpec = spec,
            label = spec.name,
            quantity = DoseQuantity(item.amount, unit),
            route = route,
            formulation = formulation,
            sourceKind = DoseSourceKind.MANUAL,
            isInjectableOrVial = isInjectableOrVialCompound(spec, presets),
            stackRecipe = stamp,
            presetId = item.presetId,
        )
    }
    return RecipeDoses(doses, problems, expired)
}

/** A compound that nobody knows any more, so that its row can still say what it was. Its problem keeps the stack from being saved. */
private fun goneCompound(item: CoreBiohack.RecipeDoseWire, route: Route, formulation: Formulation, unit: DoseUnit): PkCompoundSpec {
    val why = GooseFormatter.compoundGone()
    return PkCompoundSpec(
        id = item.compoundId, name = item.compoundName?.ifBlank { null } ?: recipeDisplayName(item.compoundId), category = PkCompoundCategory.CUSTOM,
        defaultRoute = route, defaultFormulation = formulation, unitFamily = unit.family, defaultDose = DoseQuantity(0.0, unit),
        model = KineticModel.HomeostaticIntake(refusalReason = why), provenance = PkProvenance(PkProvenanceTier.USER_CUSTOM, why), qualitativeNotes = "",
    )
}

/** The saved stacks. One tap puts the whole recipe in the stack. */
internal fun recipesPane(ui: LogDoseUi): GooseCapturePane {
    val recipes = ui.log.recipes
    return GooseCapturePane(
        title = "Recipes", back = ui::back,
        content = if (recipes.isNotEmpty()) null else {
            { GooseEmptyState("No recipes", "Put two doses in a stack and tap Save as recipe. It is then listed here.") }
        },
        sections = if (recipes.isEmpty()) emptyList() else listOf(
            GooseSection {
                for (recipe in recipes) key(recipe.id) {
                    GooseListRow(
                        title = recipe.name, kind = GooseRowKind.Link(GooseFormatter.compounds(recipe.items.size)), inSheet = true,
                        open = {
                            ui.scope.launch { stageRecipe(ui.deck, recipe) }
                            ui.deck.popToRoot()
                        },
                    )
                }
            },
        ),
    )
}

/** The name is asked for here, and the recipe is stored by the button that logs its doses. */
internal fun recipeNamePane(ui: LogDoseUi): GooseCapturePane {
    val name = ui.recipeName.trim()
    return GooseCapturePane(
        title = "Save as recipe", back = ui::back,
        footer = {
            GooseSheetFooter(
                lines = emptyList(),
                buttons = listOf(
                    GooseSheetButton(
                        GooseAction(if (name.isEmpty()) "Enter a name" else "Use this name", enabled = name.isNotEmpty()) {
                            ui.deck.nameRecipe(name)
                            ui.back()
                        },
                        GooseButtonKind.Main,
                    ),
                ),
            )
        },
        content = {
            Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                GooseField("Name", ui.recipeName, change = { ui.recipeName = it }, id = "log.recipeName")
                GooseText("It is saved with these doses, in the same tap.", GooseType.Detail)
            }
        },
    )
}

/**
 * Puts the doses of [recipe] in the stack, each at the core's own reading of it. An injection takes the one open vial that can give
 * it. With several its row asks which. One that cannot be saved has a row that says why, and nothing is saved while it is there.
 */
internal suspend fun stageRecipe(deck: CaptureDeckController, recipe: CoreBiohack.StackRecipeWire) {
    val loaded = deck.doseController.loaded
    // One slot per sheet, so a second tap on the same recipe never stages it twice.
    val answered = runCatchingCancellable { deck.recipeDoses(recipe.id) }.getOrNull()
        ?: return deck.say("Could not read ${recipe.name}, so nothing was added. Try again.")
    val (doses, problems, expired) =
        stagedRecipeDoses(recipe, answered, loaded.allCompounds, loaded.deletedCompoundIds, loaded.savedPresets, deck.sessionId)
    val isAlone = deck.items.none { it is StagedIntakeItem.Dose }
    val unread = mutableListOf<String>()
    for (dose in doses) {
        if (deck.stackRows.any { it.dose.key == dose.key }) continue
        val why = problems[dose.key]
        if (why != null) {
            deck.stageUnsaveable(dose, why)
            continue
        }
        val vials = runCatchingCancellable { deck.usableVials(dose) }.getOrNull()
        if (vials == null) {
            unread += dose.compoundSpec.name
            continue
        }
        val only = vials.singleOrNull()
        deck.stageDoseItem(dose.copy(lotId = only?.lot?.lotId, presetId = only?.lot?.presetId ?: dose.presetId))
        if (dose.key in expired) deck.log.vialsExpired += dose.key
    }
    // The recipe names the stack only when the stack is nothing else.
    if (isAlone && deck.items.any { it is StagedIntakeItem.Dose }) {
        deck.nameRecipe(recipe.name)
        deck.log.loadedRecipe = recipe.name
    }
    deck.say(if (unread.isEmpty()) null else "Could not read the vials for ${unread.joinToString(", ")}, so it was not added. Try again.")
}

private fun recipeDisplayName(compoundId: String): String = when (compoundId.lowercase(Locale.US)) {
    "caffeine" -> "Caffeine"
    "l_theanine" -> "L-Theanine"
    "creatine_monohydrate", "creatine" -> "Creatine"
    "semaglutide_oral" -> "Semaglutide oral"
    "vitamin_d3" -> "Vitamin D3"
    else -> compoundId.replace('_', ' ').replaceFirstChar { it.uppercase(Locale.US) }
}

private fun recipeRouteLabel(item: CoreBiohack.StackRecipeItemWire): String {
    val route = when (item.route.uppercase(Locale.US)) {
        "ORAL" -> "Oral"
        "SUBCUTANEOUS", "SC" -> "SC"
        "INTRAMUSCULAR", "IM" -> "IM"
        else -> item.route.lowercase(Locale.US).replaceFirstChar { it.uppercase(Locale.US) }
    }
    val form = when (item.formulation.uppercase(Locale.US)) {
        "IMMEDIATE_RELEASE", "IR" -> "Immediate Release"
        "EXTENDED_RELEASE", "EXTENDED_BIMODAL", "ER" -> "Extended Release"
        else -> item.formulation.replace('_', ' ').lowercase(Locale.US).replaceFirstChar { it.uppercase(Locale.US) }
    }
    return "$route · $form"
}

/**
 * Core-21 `GoosePeekingSheetDeck` view for **S14 · Stack recipes** displaying an overdue scheduled recipe
 * (e.g. 5-item `Morning Stack (Overdue)`) with its clinical separation guard.
 */
@Composable
internal fun StackRecipeSheetDeck(
    recipe: CoreBiohack.StackRecipeWire,
    scheduledLabel: String,
    overdueCount: Int = recipe.items.size,
    clinicalGuardTitle: String? = "Oral and injected doses stay separate",
    clinicalGuardBody: String? = "Oral items cannot satisfy an injected schedule slot.",
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val overdueWord = if (overdueCount == 1) "item is" else "items are"
    GoosePeekingSheetDeck(
        eyebrow = "STACK RECIPES",
        title = Core14Type.Title(recipe.name, "", sizeSp = 22),
        onDismiss = onDismiss,
        modifier = modifier,
        wash = Wash.Active(Signal.Caffeine),
        footer = {
            GooseCoreActionPill(
                label = "Done",
                solid = true,
                onClick = onDismiss,
                modifier = Modifier.fillMaxWidth(),
            )
        },
    ) {
        GooseSurface(
            tier = Tier.Slab,
            wash = Wash.Active(Signal.Caffeine),
            cornerMark = false,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(GooseSpacing.S16),
                verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CoreText(
                        recipe.name,
                        role = GooseType.CardTitle,
                        color = tokens.contentPrimary,
                        weight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f),
                    )
                    CoreText(
                        "$overdueCount overdue",
                        role = GooseType.AxisTabular,
                        color = tokens.sigCaffeine,
                        weight = FontWeight.SemiBold,
                    )
                }
                CoreText(scheduledLabel, role = GooseType.Caption, color = tokens.contentSecondary)
                CoreText(
                    "All ${recipe.items.size} $overdueWord still unconfirmed for this scheduled stack.",
                    role = GooseType.Caption,
                    color = tokens.coreInkTertiary,
                    modifier = Modifier.padding(top = GooseSpacing.S4),
                )
            }
        }
        GooseSurface(
            tier = Tier.Slab,
            wash = Wash.None,
            cornerMark = false,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(GooseSpacing.S16),
                verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CoreText("Recipe contents", role = GooseType.CardTitle, color = tokens.contentPrimary, weight = FontWeight.SemiBold)
                    CoreText(
                        "${recipe.items.size} ${if (recipe.items.size == 1) "item" else "items"}",
                        role = GooseType.DiagnosticsMono,
                        color = tokens.coreInkTertiary,
                    )
                }
                recipe.items.forEachIndexed { idx, item ->
                    if (idx > 0) {
                        Box(Modifier.fillMaxWidth().height(GooseSpacing.SurfaceHairlineWidth).background(tokens.coreDivider))
                    }
                    val dotColor = GooseCompoundColors.forCompound(item.compoundId, tokens)
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = GooseSpacing.S4),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
                    ) {
                        GooseDot(dotColor, size = GooseSpacing.S8)
                        CoreText(
                            recipeDisplayName(item.compoundId),
                            role = GooseType.AxisTabular,
                            color = tokens.contentPrimary,
                            weight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f),
                        )
                        CoreText(
                            recipeRouteLabel(item),
                            role = GooseType.DiagnosticsMono,
                            color = tokens.coreInkTertiary,
                        )
                    }
                }
            }
        }
        if (clinicalGuardTitle != null) {
            GooseSurface(
                tier = Tier.Slab,
                wash = Wash.Active(Signal.Sema),
                cornerMark = false,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(GooseSpacing.S16),
                    verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
                ) {
                    CoreText(clinicalGuardTitle, role = GooseType.CardTitle, color = tokens.contentPrimary, weight = FontWeight.SemiBold)
                    if (!clinicalGuardBody.isNullOrBlank()) {
                        CoreText(clinicalGuardBody, role = GooseType.Caption, color = tokens.contentSecondary)
                    }
                }
            }
        }
    }
}
