package com.noop.ui.biohack

import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.pk.DoseUnit
import com.noop.core.CoreBiohack
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import com.noop.biohack.PkCompoundOverride
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.PkCompoundCategory
import com.noop.biohack.pk.PkProvenanceTier
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.Route
import com.noop.ui.designsystem.CoreText
import com.noop.ui.designsystem.GooseCoreStatRow
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseAction
import com.noop.ui.designsystem.components.GooseButtonKind
import com.noop.ui.designsystem.components.GooseCapturePane
import com.noop.ui.designsystem.components.GooseEmptyState
import com.noop.ui.designsystem.components.GooseField
import com.noop.ui.designsystem.components.GooseFieldKind
import com.noop.ui.designsystem.components.GooseListRow
import com.noop.ui.designsystem.components.GooseRowKind
import com.noop.ui.designsystem.components.GooseSection
import com.noop.ui.designsystem.components.GooseSheetButton
import com.noop.ui.designsystem.components.GooseSheetFooter
import com.noop.ui.designsystem.components.GooseText
import com.noop.ui.capture.CompoundSearch
import com.noop.ui.capture.LogDoseUi
import com.noop.ui.capture.formatCompactDecimal
import com.noop.ui.capture.markOf
import java.time.Instant
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.launch

/** What the form of a compound of the wearer's own holds. The core makes its id from [requestId], so the same form saved twice is one compound. */
internal data class NewCompoundForm(
    val requestId: String = "compound_${UUID.randomUUID()}",
    val name: String = "",
    /** Blank when it is not known: the compound then has no curve. */
    val halfLife: String = "",
    val unit: DoseUnit? = null,
    val route: Route? = null,
) {
    private val hours: Double? get() = halfLife.trim().replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }

    private val halfLifeReads: Boolean get() = halfLife.isBlank() || hours != null

    /** The first thing the form still lacks. What a compound may be besides is the core's to say, when it is saved. */
    val problem: String?
        get() = when {
            name.isBlank() -> "Enter a name"
            !halfLifeReads -> "Enter a half-life above zero, or leave it blank"
            unit == null -> "Choose a unit"
            route == null -> "Choose a route"
            else -> null
        }

    /** What the core is asked to add, or null while the form lacks something the core needs for it. */
    val asked: CoreBiohack.NewCompoundArgs?
        get() = if (!halfLifeReads || unit == null || route == null) null
        else CoreBiohack.NewCompoundArgs(requestId = requestId, name = name.trim(), unit = unit.name, route = route.name, halfLifeHours = hours)
}

/** All compounds, by name or by another name of the same one. */
internal fun compoundsPane(ui: LogDoseUi) = GooseCapturePane(
    title = "All compounds",
    back = {
        ui.form.searchQuery = ""
        ui.back()
    },
    content = { CompoundSearch(ui) },
    sections = foundCompounds(ui),
)

/**
 * Every compound that can be logged: the wearer's own first, then the common ones, then the rest of the library, as on the iPhone. One
 * that was deleted stays only for the doses that name it.
 */
internal fun allCompounds(loaded: DoseLoggerLoadedSnapshot): List<PkCompoundSpec> {
    val deleted = loaded.deletedCompoundIds.mapTo(HashSet()) { it.lowercase(Locale.US) }
    return loaded.allCompounds.filter { it.id.lowercase(Locale.US) !in deleted }.sortedBy { spec ->
        when {
            spec.category == PkCompoundCategory.CUSTOM -> 0
            spec.provenance.sourceTier != PkProvenanceTier.DOSEWIKI_CC0 -> 1
            else -> 2
        }
    }
}

/** The rows that a list shows at once, and how many more come with each frame until all of them stand there. */
private const val ROWS_AT_ONCE = 40

/** What the search finds, on its pane and on the sheet as it opens. */
internal fun foundCompounds(ui: LogDoseUi): List<GooseSection> {
    val words = ui.form.searchQuery.trim()
    val all = allCompounds(ui.form.loaded)
    val found = if (words.isEmpty()) all else filterCompoundsForPicker(allCompounds = all, query = words, maxResults = all.size.coerceAtLeast(1))
    val add = GooseSection {
        GooseListRow(title = "Add a compound", kind = GooseRowKind.Link(), inSheet = true, open = {
            ui.newCompound = NewCompoundForm(name = words)
            ui.newCompoundFailure = null
            ui.open("custom")
        })
    }
    if (found.isEmpty()) {
        return listOf(
            GooseSection(above = { GooseEmptyState("No compound by that name", "Add it once, and it can be logged now and found next time.") }) {},
            add,
        )
    }
    return listOf(
        GooseSection {
            // The library has hundreds, and a sheet draws all its rows. They come in over a few frames, so the pane opens at once.
            var shown by remember(words) { mutableIntStateOf(ROWS_AT_ONCE) }
            LaunchedEffect(words, found.size) {
                while (shown < found.size) {
                    withFrameNanos {}
                    shown += ROWS_AT_ONCE
                }
            }
            for (spec in found.take(shown)) key(spec.id) {
                GooseListRow(
                    title = spec.name, mark = markOf(spec), kind = GooseRowKind.Pick(ui.chosen && spec.id.equals(ui.spec.id, ignoreCase = true)),
                    inSheet = true, open = { ui.choose(spec) },
                )
            }
        },
        add,
    )
}

/** Stores a compound of the wearer's own, and only then logs with it. */
internal fun newCompoundPane(ui: LogDoseUi): GooseCapturePane {
    val form = ui.newCompound
    return GooseCapturePane(
        title = "New compound", back = ui::back,
        footer = {
            var saving by remember { mutableStateOf(false) }
            // What Goose will take for the figures that are left open, in the core's words.
            val assumes by produceState<String?>(null, form.asked) { value = form.asked?.let { ui.deck.newCompoundAssumes(it) } }
            GooseSheetFooter(
                lines = listOfNotNull(assumes), problem = ui.newCompoundFailure, working = saving,
                buttons = listOf(
                    GooseSheetButton(
                        GooseAction(form.problem ?: "Add compound", enabled = form.problem == null && !saving) {
                            val asked = form.asked ?: return@GooseAction
                            saving = true
                            ui.scope.launch {
                                ui.newCompoundFailure = ui.deck.addCompound(asked)
                                saving = false
                                if (ui.newCompoundFailure == null) ui.deck.popToRoot()
                            }
                        },
                        GooseButtonKind.Main,
                    ),
                ),
            )
        },
        content = {
            Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S16)) {
                GooseField("Name", form.name, change = { ui.newCompound = form.copy(name = it) }, id = "log.own.name")
                GooseField(
                    "Half-life", form.halfLife, change = { ui.newCompound = form.copy(halfLife = it) }, unit = "h", kind = GooseFieldKind.Number,
                    id = "log.own.halfLife",
                )
                GooseText("With no half-life it is logged without a curve.", GooseType.Detail)
            }
        },
        sections = listOf(
            GooseSection("Unit") {
                for (unit in DoseUnit.entries) {
                    GooseListRow(title = unit.symbol, kind = GooseRowKind.Pick(form.unit == unit), inSheet = true, open = { ui.newCompound = form.copy(unit = unit) })
                }
            },
            GooseSection("Route") {
                for (route in Route.entries) {
                    GooseListRow(
                        title = GooseFormatter.route(route), kind = GooseRowKind.Pick(form.route == route), inSheet = true,
                        open = { ui.newCompound = form.copy(route = route) },
                    )
                }
            },
        ),
    )
}

@Composable
internal fun HalfLifeOverridePane(
    allCompounds: List<PkCompoundSpec>,
    overrides: Map<String, PkCompoundOverride>,
    initialCompoundId: String?,
    onSaveOverride: (PkCompoundOverride) -> Unit,
    onDeleteOverride: (String) -> Unit,
    failures: Int = 0,
) {
    val colors = GooseTheme.colors
    val kineticCompounds = remember(allCompounds) { allCompounds.filter { it.halfLifeHours != null } }
    val canonicalInitialId = remember(initialCompoundId) { resolveCanonicalPkCompoundId(initialCompoundId) }
    var selectedSpec by remember(canonicalInitialId, kineticCompounds.size) {
        val match = canonicalInitialId?.let { id -> kineticCompounds.firstOrNull { it.id.equals(id, ignoreCase = true) } }
            ?: kineticCompounds.firstOrNull { it.compoundId == ClinicalCatalog.CAFFEINE.compoundId }
            ?: kineticCompounds.firstOrNull()
        mutableStateOf(match)
    }
    val spec = selectedSpec ?: return
    val existing = overrides[spec.id] ?: overrides[spec.id.lowercase(Locale.US)]
    var overrideText by remember(spec.id, existing?.overrideHalfLifeHours) {
        // Empty where neither the wearer nor the catalog knows one: an input box is not the place to invent a figure.
        mutableStateOf((existing?.overrideHalfLifeHours ?: spec.halfLifeHours)?.let { formatCompactDecimal(it, 2) }.orEmpty())
    }
    var noteText by remember(spec.id, existing?.note) { mutableStateOf(existing?.note.orEmpty()) }
    var submitted by remember(spec.id, failures) { mutableStateOf(false) }
    var errorText by remember { mutableStateOf<String?>(null) }

    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
        CoreText("Personal half-life", size = 15, color = colors.contentPrimary)
        CoreText(
            text = "Uses your own clearance rate for this compound and marks the curve as custom half-life.",
            size = 12,
            color = colors.contentSecondary,
        )
        CompoundCatalogSelector(
            allCompounds = kineticCompounds,
            selectedCompoundId = spec.id,
            recentCompoundIds = overrides.keys,
            onSelect = { selectedSpec = it; submitted = false; errorText = null },
        )
        val baseCatalog = ClinicalCatalog.findByIdOrAlias(spec.id) ?: spec
        GooseCoreStatRow(listOf("Reference" to formatHalfLifeSummary(baseCatalog)))
        CaptureFormInput(
            value = overrideText,
            onValueChange = { overrideText = it; submitted = false; errorText = null },
            label = "Personal half-life",
            suffix = "h",
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        )
        CaptureFormInput(value = noteText, onValueChange = { noteText = it; submitted = false }, label = "Optional note")
        errorText?.let { CoreText(it, size = 12, color = colors.signalWarning) }
        CapturePrimary(
            text = "Save personal half-life",
            onClick = {
                if (submitted) return@CapturePrimary
                val v = overrideText.trim().toDoubleOrNull()
                if (v == null || !v.isFinite() || v <= 0.05 || v > 1000.0) {
                    errorText = "Enter a finite personal half-life between 0.05 and 1000 hours."
                    return@CapturePrimary
                }
                submitted = true
                onSaveOverride(
                    PkCompoundOverride(
                        compoundId = spec.id,
                        overrideHalfLifeHours = v,
                        note = noteText.trim().ifBlank { "Personal override" },
                        updatedAtEpochSec = Instant.now().epochSecond,
                    ),
                )
            },
            modifier = Modifier.fillMaxWidth(),
        )
        // It goes at once. The notice over the form has the Undo.
        if (existing != null) CaptureSecondary(text = "Reset to reference default", onClick = { onDeleteOverride(spec.id) }, modifier = Modifier.fillMaxWidth())
    }
}
