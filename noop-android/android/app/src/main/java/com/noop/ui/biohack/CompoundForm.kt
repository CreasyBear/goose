package com.noop.ui.biohack

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import com.noop.biohack.BiohackStore
import com.noop.biohack.UndoableOperation
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseMissing
import com.noop.biohack.format.deleteButton
import com.noop.biohack.format.deleted
import com.noop.biohack.format.halfLifeRange
import com.noop.biohack.format.nameTaken
import com.noop.biohack.format.savedNotice
import com.noop.biohack.format.wentWith
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.PkCompoundCategory
import com.noop.biohack.PkCompoundOverride
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.Route
import com.noop.core.CoreBiohack
import com.noop.core.CoreDoseRules
import com.noop.core.runCatchingCancellable
import com.noop.data.JournalStore
import com.noop.domain.GooseSessionClocks
import com.noop.ui.LocalGooseNotices
import com.noop.ui.capture.exactAmountText
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseAction
import com.noop.ui.designsystem.components.GooseButton
import com.noop.ui.designsystem.components.GooseButtonKind
import com.noop.ui.designsystem.components.GooseCapturePage
import com.noop.ui.designsystem.components.GooseCapturePane
import com.noop.ui.designsystem.components.GooseField
import com.noop.ui.designsystem.components.GooseFieldKind
import com.noop.ui.designsystem.components.GooseListRow
import com.noop.ui.designsystem.components.GooseMark
import com.noop.ui.designsystem.components.GooseRowKind
import com.noop.ui.designsystem.components.GooseSection
import com.noop.ui.designsystem.components.GooseSheetButton
import com.noop.ui.designsystem.components.GooseSheetFooter
import com.noop.ui.designsystem.components.GooseSheetQuestion
import com.noop.ui.designsystem.components.GooseShown
import com.noop.ui.designsystem.components.GooseText
import com.noop.ui.presenter.CompoundsRead
import com.noop.core.CoreGoose
import com.noop.ui.today.TodayLevels
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

// The two sheets of the library: a compound that is there, and a new one. The twins are in `CompoundForm.swift`.

private enum class CompoundPane { Dose, Route, HalfLife, Unit }

private fun closeQuestion(sentence: String, discard: String, close: () -> Unit, keep: () -> Unit) = GooseSheetQuestion(
    title = "Close without saving?", sentences = listOf(sentence),
    buttons = listOf(
        GooseSheetButton(GooseAction(discard, run = close), GooseButtonKind.Destructive), GooseSheetButton(GooseAction("Keep editing", run = keep), GooseButtonKind.Main),
    ),
)

private fun routePane(name: String?, mark: GooseMark?, chosen: Route?, back: () -> Unit, choose: (Route) -> Unit) = GooseCapturePane(
    title = "Route", back = back, line = name, mark = mark,
    sections = listOf(
        GooseSection {
            for (route in Route.entries) GooseListRow(
                title = GooseFormatter.route(route), kind = GooseRowKind.Pick(route == chosen), inSheet = true, open = { choose(route); back() },
            )
        },
    ),
    content = null,
)

/**
 * What Goose knows of a compound: its usual dose, how it is taken, its half-life and where that is from. The half-life can be the user's
 * own for any compound with a curve. One that the user added can be changed and deleted. A compound of Goose's own has no Delete.
 */
@Composable
internal fun CompoundSheet(spec: PkCompoundSpec, read: CompoundsRead, log: () -> Unit, openDoses: () -> Unit, close: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val notices = LocalGooseNotices.current
    val zone = rememberDeviceZone()
    val key = TodayLevels.canonical(spec.id)
    val isOwn = spec.category == PkCompoundCategory.CUSTOM
    val halfLife = read.halfLife(spec)
    val hasOwnHalfLife = key in read.overrides
    val mark = TodayLevels.mark(spec.id, spec)
    val openedUsual = remember(spec) {
        CoreDoseRules.DoseEntry(if (spec.defaultDose.amount > 0) exactAmountText(spec.defaultDose.amount) else "", spec.defaultDose.unit)
    }
    val openedHours = halfLife?.let(::exactAmountText).orEmpty()
    var name by remember(spec) { mutableStateOf(spec.name) }
    var usual by remember(spec) { mutableStateOf(openedUsual) }
    var route by remember(spec) { mutableStateOf(spec.defaultRoute) }
    var hours by remember(spec, openedHours) { mutableStateOf(openedHours) }
    var pane by remember { mutableStateOf<CompoundPane?>(null) }
    var asksToClose by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }

    val plain = usual.copy(amountText = usual.amountText.replace(',', '.'))
    val dose: DoseQuantity? = plain.quantity
    val usualIsWrong = usual.amountText.isNotBlank() && dose == null
    val typedName = name.trim()
    val typedHours = hours.trim().replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() && it > 0 }
    val isChanged = isOwn && (typedName != spec.name || usual != openedUsual || route != spec.defaultRoute)
    val missing = when {
        typedName.isEmpty() -> "Enter a name"
        usualIsWrong -> "Enter the usual dose"
        else -> null
    }

    fun write(
        kind: String, title: String? = null, telling: (UndoableOperation) -> List<String> = { emptyList() }, work: (BiohackStore) -> Unit,
    ) {
        if (working) return
        working = true
        problem = null
        scope.launch {
            val failed = runCatchingCancellable { JournalStore.mutateBiohackStore(context, work) }.exceptionOrNull()
            if (failed != null) {
                working = false
                problem = notSavedWords(failed)
                return@launch
            }
            SupplyNotices.saved(kind, context, notices, zone, title, telling = telling)
            close()
        }
    }

    // Its id stays, so every dose, program and vial still names it.
    fun save() = write("compound") { it.upsertCustomCompound(spec.copy(name = typedName, defaultRoute = route, defaultDose = dose ?: DoseQuantity(0.0, usual.unit))) }

    // At once, with its programs and its vials. The notice says what went and how many doses stay.
    fun delete() = write("compound", GooseFormatter.deleted(spec.name), telling = { operation ->
        listOfNotNull(GooseFormatter.wentWith(operation.counts["programs"] ?: 0, read.vials[key].orEmpty(), operation.counts["loggedDoses"] ?: 0))
    }) { check(it.deleteCustomCompound(spec.id)) { "the compound was not there" } }

    fun saveHalfLife(typed: Double) = write("halfLife") {
        it.upsertCompoundOverride(PkCompoundOverride(compoundId = spec.id, overrideHalfLifeHours = typed, note = "", updatedAtEpochSec = GooseSessionClocks.current().nowSec()))
    }

    fun clearHalfLife() = write("halfLife", GooseFormatter.savedNotice(spec.name)) { it.deleteCompoundOverride(spec.id) }

    val shownPane = when (pane) {
        null, CompoundPane.Unit -> null
        CompoundPane.Route -> routePane(spec.name, mark, route, { pane = null }) { route = it }
        CompoundPane.Dose -> {
            // A unit of another kind would leave its doses, programs and vials with a compound that cannot be measured.
            val units = rememberDoseUnits(spec.id, plain)
            GooseCapturePane(
                title = "Usual dose", back = { pane = null }, line = spec.name, mark = mark,
                sections = listOf(
                    GooseSection("Unit") {
                        for (unit in units) GooseListRow(title = unit.unit.symbol, kind = GooseRowKind.Pick(unit.unit == usual.unit), inSheet = true, open = { usual = unit })
                    },
                ),
            ) {
                GooseField(
                    "Usual dose", usual.amountText, { usual = usual.copy(amountText = it) }, unit = usual.unit.symbol, error = if (usualIsWrong) "Enter a number above 0" else null,
                    kind = GooseFieldKind.Number, id = "compound.usual.amount",
                )
            }
        }
        CompoundPane.HalfLife -> GooseCapturePane(
            title = "Half-life", back = { hours = openedHours; problem = null; pane = null }, line = spec.name, mark = mark,
            footer = {
                GooseSheetFooter(
                    lines = listOf("Every level of it is drawn again, also of doses already logged"), problem = problem, working = working,
                    buttons = listOfNotNull(
                        if (!hasOwnHalfLife) null else GooseSheetButton(GooseAction(if (isOwn) "Use the first one" else "Use Goose's", run = ::clearHalfLife), GooseButtonKind.Secondary),
                        GooseSheetButton(
                            GooseAction(
                                if (typedHours == null) "Enter the half-life" else if (hours == openedHours) "No changes yet" else "Save half-life",
                                enabled = typedHours != null && hours != openedHours,
                            ) { typedHours?.let(::saveHalfLife) },
                            GooseButtonKind.Main,
                        ),
                    ),
                )
            },
            sections = if (!hasOwnHalfLife) emptyList() else listOf(
                GooseSection {
                    val first = spec.halfLifeHours
                    GooseListRow(
                        title = if (isOwn) "As you added it" else "In Goose", inSheet = true,
                        kind = GooseRowKind.Reading(if (first == null) GooseShown.Missing(GooseMissing.NotRecorded) else GooseShown.Value(GooseFormatter.halfLife(first))),
                    )
                },
            ),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S16)) {
                GooseField(
                    "Hours until half is gone", hours, { hours = it }, Modifier.testTag("compound.halfLife.hours"), unit = "h",
                    error = if (hours.isEmpty() || typedHours != null) null else "Enter a number above 0", kind = GooseFieldKind.Number, id = "compound.halfLife.hours",
                )
                if (typedHours != null) GooseText(GooseFormatter.halfLife(typedHours), GooseType.Body)
            }
        }
    }

    GooseCapturePage(
        title = spec.name, dismiss = { if (!working) { if (isChanged || pane == CompoundPane.HalfLife && hours != openedHours) asksToClose = true else close() } },
        footer = {
            GooseSheetFooter(
                lines = if (isChanged) listOf("Doses already logged do not change") else emptyList(), problem = problem, working = working,
                buttons = listOf(
                    if (isChanged) GooseSheetButton(GooseAction(missing ?: "Save compound", enabled = missing == null, run = ::save), GooseButtonKind.Main)
                    else GooseSheetButton(GooseAction("Log dose", spoken = "Log ${spec.name}", run = log), GooseButtonKind.Main),
                ),
            )
        },
        settings = {
            val shown = dose?.let { GooseFormatter.amount(it.amount, it.unit) }
            GooseListRow(
                title = "Usual dose", kind = if (isOwn) GooseRowKind.Link(shown?.text ?: "Not set") else GooseRowKind.Fact(if (shown == null) "Not set" else "", shown),
                modifier = Modifier.testTag("compound.usual"), detail = if (isOwn || shown == null) null else "Usual in Goose", inSheet = true,
                open = if (isOwn) { { pane = CompoundPane.Dose } } else null,
            )
            GooseListRow(
                title = "Route", kind = if (isOwn) GooseRowKind.Link(GooseFormatter.route(route)) else GooseRowKind.Fact(GooseFormatter.route(route)),
                detail = if (isOwn) null else "Usual in Goose", inSheet = true, open = if (isOwn) { { pane = CompoundPane.Route } } else null,
            )
            if (halfLife == null) {
                GooseListRow(title = "Half-life", kind = GooseRowKind.Reading(GooseShown.Missing(GooseMissing.NoCurve)), inSheet = true)
            } else {
                val range = spec.provenance.halfLifeRangeHours?.takeIf { halfLife in it && it.start < it.endInclusive }
                GooseListRow(
                    title = "Half-life", kind = GooseRowKind.Link(GooseFormatter.halfLife(halfLife).text), modifier = Modifier.testTag("compound.halfLife"),
                    detail = if (hasOwnHalfLife) "Yours" else range?.let { GooseFormatter.halfLifeRange(it.start, it.endInclusive) }, inSheet = true,
                    open = { pane = CompoundPane.HalfLife },
                )
            }
            if (spec.provenance.citation.isNotBlank()) {
                GooseListRow(title = "Where this came from", kind = GooseRowKind.Fact(), detail = spec.provenance.citation, inSheet = true)
            }
            if (key in read.lastTaken) GooseListRow(title = "Its doses", kind = GooseRowKind.Link(), inSheet = true, open = openDoses)
        },
        modifier = Modifier.testTag("sheet.compound"),
        question = if (asksToClose) closeQuestion("The compound stays as it was.", "Discard changes", close) { asksToClose = false } else null,
        pane = shownPane,
        fields = if (!isOwn) null else { { GooseField("Name", name, { name = it }, Modifier.testTag("compound.name"), id = "compound.name") } },
        last = if (!isOwn) null else {
            {
                GooseButton(GooseFormatter.deleteButton(spec.name), GooseButtonKind.Destructive, Modifier.testTag("compound.delete"), enabled = !working, press = ::delete)
            }
        },
    )
}

/** A compound of the user's own. Nothing is filled in: no dose, no unit, no route and no half-life (LIBRARY-045). */
@Composable
internal fun NewCompoundSheet(searched: String, open: (compoundId: String) -> Unit, close: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val notices = LocalGooseNotices.current
    val zone = rememberDeviceZone()
    var form by remember { mutableStateOf(NewCompoundForm(name = searched)) }
    var usual by remember { mutableStateOf("") }
    var pane by remember { mutableStateOf<CompoundPane?>(null) }
    var asksToClose by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    // There is one of that name already: its id and its name.
    var known by remember { mutableStateOf<Pair<String, String>?>(null) }

    val dose = form.unit?.let { CoreDoseRules.DoseEntry(usual.replace(',', '.'), it).quantity }
    val usualIsWrong = usual.isNotBlank() && dose == null
    val asked = form.asked?.copy(usualAmount = dose?.amount)
    val missing = form.problem ?: if (usualIsWrong) "Enter a usual dose above zero, or leave it blank" else null
    val assumes by produceState<String?>(null, asked) { value = asked?.let { runCatchingCancellable { CoreGoose.newCompoundAssumes(it) }.getOrNull() } }
    val name = form.name.ifBlank { null }
    val isTyped = form.name.isNotEmpty() || form.halfLife.isNotEmpty() || usual.isNotEmpty() || form.unit != null || form.route != null

    fun save(new: CoreBiohack.NewCompoundArgs) {
        if (working) return
        working = true
        problem = null
        scope.launch {
            val answer = runCatchingCancellable { withContext(Dispatchers.IO) { JournalStore.biohackStoreOrShut(context).addCompound(new) } }
            working = false
            val given = answer.getOrElse { problem = notSavedWords(it); return@launch }
            JournalStore.noteDoseJournalChanged()
            if (given.status == "exists") {
                val there = JSONObject(given.compoundJson)
                known = there.getString("id") to there.getString("name")
            } else {
                SupplyNotices.saved("compound", context, notices, zone)
                close()
            }
        }
    }

    GooseCapturePage(
        title = "New compound", dismiss = { if (!working) { if (isTyped) asksToClose = true else close() } },
        footer = {
            GooseSheetFooter(
                lines = listOfNotNull(assumes), problem = known?.let { GooseFormatter.nameTaken(it.second) } ?: problem, working = working,
                retry = known?.let { (id, title) -> GooseAction("Open", spoken = "Open $title") { open(id) } },
                buttons = listOf(GooseSheetButton(GooseAction(missing ?: "Add compound", enabled = missing == null && asked != null) { asked?.let(::save) }, GooseButtonKind.Main)),
            )
        },
        settings = {
            GooseListRow(title = "Unit", kind = GooseRowKind.Link(form.unit?.symbol ?: "Choose"), inSheet = true, open = { pane = CompoundPane.Unit })
            GooseListRow(title = "Route", kind = GooseRowKind.Link(form.route?.let { GooseFormatter.route(it) } ?: "Choose"), inSheet = true, open = { pane = CompoundPane.Route })
            GooseListRow(
                title = "Usual dose", kind = GooseRowKind.Link(dose?.let { GooseFormatter.amount(it.amount, it.unit).text } ?: "Not set"), inSheet = true,
                open = { pane = if (form.unit == null) CompoundPane.Unit else CompoundPane.Dose },
            )
        },
        modifier = Modifier.testTag("sheet.newCompound"),
        question = if (asksToClose) closeQuestion("The compound is not saved yet.", "Discard compound", close) { asksToClose = false } else null,
        pane = when (pane) {
            null, CompoundPane.HalfLife -> null
            CompoundPane.Route -> routePane(name, null, form.route, { pane = null }) { form = form.copy(route = it) }
            CompoundPane.Unit -> GooseCapturePane(
                title = "Unit", back = { pane = null }, line = name,
                sections = listOf(
                    GooseSection {
                        for (unit in DoseUnit.entries) GooseListRow(
                            title = unit.symbol, kind = GooseRowKind.Pick(unit == form.unit), inSheet = true,
                            open = {
                                // An amount typed in one unit is never read in another.
                                val was = form.unit
                                form = form.copy(unit = unit)
                                pane = null
                                if (was != null && was != unit && usual.isNotBlank()) {
                                    val typed = CoreDoseRules.DoseEntry(usual.replace(',', '.'), was)
                                    usual = ""
                                    scope.launch { usual = CoreDoseRules.changeUnit(typed, unit).amountText }
                                }
                            },
                        )
                    },
                ),
                content = null,
            )
            CompoundPane.Dose -> GooseCapturePane(title = "Usual dose", back = { pane = null }, line = name) {
                Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S16)) {
                    GooseField(
                        "Usual dose", usual, { usual = it }, unit = form.unit?.symbol, error = if (usualIsWrong) "Enter a number above 0" else null,
                        kind = GooseFieldKind.Number, id = "compound.new.usual",
                    )
                    GooseText("It is offered when you log it, and never filled in.", GooseType.Detail)
                }
            }
        },
        fields = {
            Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S16)) {
                GooseField("Name", form.name, { form = form.copy(name = it); known = null }, Modifier.testTag("compound.new.name"), id = "compound.new.name")
                GooseField("Half-life", form.halfLife, { form = form.copy(halfLife = it) }, unit = "h", kind = GooseFieldKind.Number, id = "compound.new.halfLife")
                GooseText("With no half-life it is logged without a curve.", GooseType.Detail)
            }
        },
    )
}
