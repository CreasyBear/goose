package com.noop.ui.biohack

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import com.noop.biohack.UndoableOperation
import com.noop.biohack.format.GooseDraw
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseMissing
import com.noop.biohack.format.GooseReadout
import com.noop.biohack.format.GooseSavedVial
import com.noop.biohack.format.afterMixing
import com.noop.biohack.format.deleteButton
import com.noop.biohack.format.deleted
import com.noop.biohack.format.dosesStillName
import com.noop.biohack.format.drawLabel
import com.noop.biohack.format.enterAtLeast
import com.noop.biohack.format.fullVial
import com.noop.biohack.format.journalNotRead
import com.noop.biohack.format.leftWas
import com.noop.biohack.format.nameTaken
import com.noop.biohack.format.newVial
import com.noop.biohack.format.saveStrengthButton
import com.noop.biohack.format.stepOfProgram
import com.noop.biohack.format.typedNow
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.UnitFamily
import com.noop.core.CoreBiohack
import com.noop.core.CoreDoseRules
import com.noop.core.CoreStoreError
import com.noop.core.StoreFailure
import com.noop.core.isInjected
import com.noop.core.runCatchingCancellable
import com.noop.domain.logicalDayNow
import com.noop.ui.LocalGooseNotices
import com.noop.ui.capture.exactAmountText
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseAction
import com.noop.ui.designsystem.components.GooseButton
import com.noop.ui.designsystem.components.GooseButtonKind
import com.noop.ui.designsystem.components.GooseCapturePage
import com.noop.ui.designsystem.components.GooseCapturePane
import com.noop.ui.designsystem.components.GooseCompoundMark
import com.noop.ui.designsystem.components.GooseEmptyState
import com.noop.ui.designsystem.components.GooseField
import com.noop.ui.designsystem.components.GooseFieldKind
import com.noop.ui.designsystem.components.GooseFieldPair
import com.noop.ui.designsystem.components.GooseFigure
import com.noop.ui.designsystem.components.GooseFigureSize
import com.noop.ui.designsystem.components.GooseListRow
import com.noop.ui.designsystem.components.GooseMonth
import com.noop.ui.designsystem.components.GooseProblemLine
import com.noop.ui.designsystem.components.GooseRowKind
import com.noop.ui.designsystem.components.GooseSection
import com.noop.ui.designsystem.components.GooseSheetButton
import com.noop.ui.designsystem.components.GooseSheetCompare
import com.noop.ui.designsystem.components.GooseSheetFooter
import com.noop.ui.designsystem.components.GooseSheetQuestion
import com.noop.ui.designsystem.components.GooseShown
import com.noop.ui.designsystem.components.GooseSupporting
import com.noop.ui.designsystem.components.GooseText
import com.noop.ui.designsystem.components.GooseTone
import com.noop.ui.presenter.StoredVial
import com.noop.ui.presenter.SupplyReads
import com.noop.ui.presenter.VialTyped
import com.noop.ui.presenter.VialsRead
import com.noop.ui.today.TodayLevels
import java.time.LocalDate
import kotlinx.coroutines.launch

private enum class VialPane { Compound, Unit, Left, Dose, Mixed, UseBy, Name }

private const val FULL_VIAL = "The amount is what the vial held when it was mixed, not what is left. Nothing is saved yet."

/** A typed number above zero, or null. A comma is a decimal point. */
private fun numberOf(text: String): Double? = CoreDoseRules.DoseEntry(text.replace(',', '.'), DoseUnit.MG).quantity?.amount

private fun dayOf(iso: String?): LocalDate? = iso?.let { runCatching { LocalDate.parse(it) }.getOrNull() }

/** A vial's strength is in mg or IU to the mL, whatever unit its amount was typed in. */
private val DoseUnit.ofStrength: DoseUnit
    get() = when (family) {
        UnitFamily.MASS -> DoseUnit.MG
        UnitFamily.VOLUME -> DoseUnit.ML
        UnitFamily.ACTIVITY -> DoseUnit.IU
    }

/** With an amount that cannot be, there is no strength and no draw. */
internal fun drawOf(answer: CoreBiohack.VialDraftAnswer): GooseDraw {
    val holds = answer.leastAmount == null
    return GooseFormatter.draw(
        answer.drawUnits.takeIf { holds }, answer.drawMl.takeIf { holds }, answer.name, answer.strengthPerMl.takeIf { holds }, answer.unit.ofStrength,
    )
}

/**
 * A vial, new or saved: page type 4, a form. Every figure is the core's answer for what is typed (`biohack.vialDraft`), asked again with each
 * change: the draw, the strength, what is left, the doses left, the last day, the name. One save writes the vial and its dose. The twin of
 * `VialForm.swift`.
 *
 * [vial] is null for a new one. [compoundId] is the compound it was opened from. Without one the form asks for it first.
 */
@Composable
internal fun VialForm(vial: StoredVial?, compoundId: String?, read: VialsRead, close: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val notices = LocalGooseNotices.current
    val zone = rememberDeviceZone()
    val today = logicalDayNow(zone)
    val writable = read.canChange(context)
    val opened = remember(vial?.id, compoundId, read.readOnly) {
        if (read.readOnly) CoreBiohack.VialDraft(vialId = vial?.id)
        else CoreBiohack.VialDraft(vialId = vial?.id, compoundId = compoundId, amount = vial?.initialAmount, unit = vial?.unit, diluentMl = vial?.diluentMl)
    }
    var draft by remember(opened) { mutableStateOf(opened) }
    var amount by remember(opened) { mutableStateOf(vial?.initialAmount?.let(::exactAmountText).orEmpty()) }
    var water by remember(opened) { mutableStateOf(vial?.diluentMl?.let(::exactAmountText).orEmpty()) }
    var answered by remember(opened) { mutableStateOf<VialTyped?>(null) }
    var refresh by remember(opened) { mutableStateOf(0) }
    var uncertain by remember(opened) { mutableStateOf(false) }
    var hasFailed by remember { mutableStateOf(false) }
    var pane by remember { mutableStateOf<VialPane?>(null) }
    // What stands in the field of an open pane, until its button takes it.
    var typed by remember { mutableStateOf("") }
    var dose by remember { mutableStateOf(CoreDoseRules.DoseEntry("", DoseUnit.MG)) }
    var month by remember { mutableStateOf<LocalDate?>(null) }
    var search by remember { mutableStateOf("") }
    var asksToClose by remember { mutableStateOf(false) }
    var asksToSave by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    val input = draft
    LaunchedEffect(input, zone, refresh, read.generation) {
        asksToSave = false
        runCatchingCancellable {
            SupplyReads.vialDraft(context, zone, input, read.generation)
        }.fold({ typed ->
            if (typed.draft == draft) answered = typed
            hasFailed = false
        }, {
            answered = null
            hasFailed = true
        })
    }

    val isNew = vial == null
    val isChanged = draft != opened
    val shown = answered
    val now = shown?.now
    val before = shown?.before
    val chosen = now?.compoundId ?: draft.compoundId ?: vial?.compoundId
    val spec = chosen?.let(read::spec)
    val compound = chosen?.let { spec?.name ?: VialLine.UNKNOWN_COMPOUND }
    val mark = chosen?.let { TodayLevels.mark(it, spec) }
    val name = now?.name ?: vial?.label ?: "New vial"
    val draw = now?.let(::drawOf)
    val doseShown: GooseReadout? = now?.let { answer -> answer.doseAmount?.let { GooseFormatter.amount(it, answer.doseUnit) } }
    val isOn = now?.compoundId != null && !working

    // The first thing that Save waits for, in the order of the lines above it.
    val missing: String? = when {
        now == null -> if (isNew && draft.compoundId == null) "Choose a compound" else "Save vial"
        CoreBiohack.VialMissing.Compound in now.missing -> "Choose a compound"
        CoreBiohack.VialMissing.Amount in now.missing -> "Enter the amount"
        now.leastAmount != null -> GooseFormatter.enterAtLeast(now.leastAmount, now.unit)
        now.nameTakenBy != null -> "Enter another name"
        !isNew && !isChanged -> "No changes yet"
        // The figures on the page have to be those of what is typed.
        shown?.draft != draft || uncertain -> "Save vial"
        else -> null
    }
    val showsSavedLines = now != null &&
        CoreBiohack.VialMissing.Compound !in now.missing &&
        CoreBiohack.VialMissing.Amount !in now.missing &&
        now.leastAmount == null &&
        now.nameTakenBy == null &&
        answered?.draft == draft
    val programDetail = run {
        val scheduleId = now?.programScheduleId
        val programId = now?.programId
        val overview = if (scheduleId == null && programId == null) null else shown?.programs?.firstOrNull { one ->
            one.id == (programId ?: scheduleId) || (scheduleId != null && one.doses.any { it.scheduleId == scheduleId })
        }
        val step = overview?.takeIf { it.steps.size > 1 && it.trialParts.isEmpty() && it.doses.size == 1 }?.steps?.firstOrNull { it.isNow }
        if (overview != null && step != null) GooseFormatter.stepOfProgram(step.number, overview.steps.size) else "From its program"
    }
    val full = now?.amount
    val lines: List<String> = if (now == null || full == null || compound == null || draw == null) emptyList() else {
        val isMixed = now.strengthPerMl != null
        GooseFormatter.savedVial(
            GooseSavedVial(
                name = now.name, amount = full, unit = now.unit, compound = compound, waterMilliliters = draft.diluentMl.takeIf { isMixed }, dose = doseShown, draw = draw,
                mixed = dayOf(now.mixedDayIso).takeIf { isMixed }, useBy = dayOf(now.lastDayIso).takeIf { isMixed }, left = now.left ?: full,
            ),
            today,
        )
    }

    fun write(
        title: String?, changes: List<String> = emptyList(), telling: (UndoableOperation) -> List<String> = { emptyList() },
        failure: (Throwable) -> String = ::notSavedWords, work: suspend () -> Unit,
    ) {
        if (working || !read.canChange(context)) return
        asksToSave = false
        working = true
        problem = null
        scope.launch {
            val failed = runCatchingCancellable { work() }.exceptionOrNull()
            if (failed != null) {
                working = false
                problem = failure(failed)
                return@launch
            }
            SupplyNotices.saved("vial", context, notices, zone, title, changes, telling)
            close()
        }
    }

    fun saveFailure(failed: Throwable) = when ((failed as? StoreFailure)?.reason) {
        CoreStoreError.Stale -> {
            answered = null
            refresh++
            "Vial not saved. Check the updated preview and save again."
        }
        CoreStoreError.UnknownCommit -> {
            uncertain = true
            "Save could not be confirmed. Check Supply before trying again."
        }
        else -> notSavedWords(failed)
    }

    fun save() {
        if (shown == null || shown !== answered || shown.draft != draft || uncertain || missing != null) return
        val changed = if (before == null || draw == null) null else GooseFormatter.strengthChanged(drawOf(before), draw)
        write(null, listOfNotNull(changed), failure = ::saveFailure) {
            SupplyReads.saveVial(context, zone, shown)
        }
    }

    // At once. The doses drawn from it still name it and its strength.
    fun delete(vial: StoredVial) = write(
        GooseFormatter.deleted(vial.label), telling = { listOfNotNull(GooseFormatter.dosesStillName(it.counts["loggedDoses"] ?: 0)) },
    ) { check(SupplyReads.deleteVial(context, zone, vial.id)) { "the vial was not there" } }

    val question: GooseSheetQuestion? = when {
        asksToClose -> GooseSheetQuestion(
            title = "Close without saving?", sentences = listOf(if (isNew) "The vial is not saved yet." else "The vial stays as it was."),
            buttons = listOf(
                GooseSheetButton(GooseAction(if (isNew) "Discard vial" else "Discard changes", run = close), GooseButtonKind.Destructive),
                GooseSheetButton(GooseAction("Keep editing") { asksToClose = false }, GooseButtonKind.Main),
            ),
        )
        !writable || !asksToSave || now == null || draw == null -> null
        else -> {
            val buttons = listOf(
                GooseSheetButton(GooseAction(draw.strength?.let { GooseFormatter.saveStrengthButton(it) } ?: "Save vial", run = ::save), GooseButtonKind.Secondary),
                GooseSheetButton(GooseAction("Change amount") { asksToSave = false }, GooseButtonKind.Main),
            )
            fun shown(draw: GooseDraw?): GooseShown = draw?.strength?.let { GooseShown.Value(it) } ?: GooseShown.Missing(GooseMissing.NotRecorded)
            when (now.ask) {
                CoreBiohack.VialAsk.None -> null
                CoreBiohack.VialAsk.AmountIsWhatIsLeft -> GooseSheetQuestion(
                    title = GooseFormatter.fullVialQuestion(GooseFormatter.amount(now.amount, now.unit)), sentences = listOf(FULL_VIAL), saved = lines, buttons = buttons,
                )
                CoreBiohack.VialAsk.FarStrength -> {
                    // The vial itself, before this change, has no name of its own here.
                    val isItself = now.compareVialId == draft.vialId
                    val other = answered?.other?.let(::drawOf)
                    val strength = now.strengthPerMl
                    val was = now.compareStrengthPerMl
                    if (strength == null || was == null) null else GooseSheetQuestion(
                        title = GooseFormatter.strengthQuestion(strength, was, now.unit.ofStrength, now.compareName.takeUnless { isItself }) ?: "Save this strength?",
                        sentences = listOf(FULL_VIAL),
                        compare = listOf(
                            GooseSheetCompare(if (isItself) "Saved before" else now.compareName.orEmpty(), shown(other), other?.detail(doseShown, withStrength = false)),
                            GooseSheetCompare(if (isItself) "Typed now" else GooseFormatter.typedNow(now.name), shown(draw), draw.detail(doseShown, withStrength = false)),
                        ),
                        saved = lines, buttons = buttons,
                    )
                }
            }
        }
    }

    // One field and one button that takes what is typed.
    fun typedPane(
        title: String, label: String, enabled: Boolean, take: () -> Unit, sections: List<GooseSection> = emptyList(), content: @Composable () -> Unit,
    ) = GooseCapturePane(
        title = title, back = { pane = null }, line = name, mark = mark,
        footer = { GooseSheetFooter(lines = emptyList(), buttons = listOf(GooseSheetButton(GooseAction(label, enabled = enabled) { take(); pane = null }, GooseButtonKind.Main))) },
        sections = sections,
    ) { Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S16)) { content() } }

    val shownPane: GooseCapturePane? = when (pane) {
        null -> null
        VialPane.Compound -> {
            val words = search.trim()
            // Every compound that is injected, the user's own first.
            val all = read.compounds.filter { it.id !in read.deleted && it.defaultRoute.isInjected }.distinctBy { it.id }
            val found = if (words.isEmpty()) all else all.filter { one -> one.name.contains(words, ignoreCase = true) || one.aliases.any { it.contains(words, ignoreCase = true) } }
            GooseCapturePane(
                title = "Compound", back = { pane = null }, line = name,
                sections = if (found.isEmpty()) emptyList() else listOf(
                    GooseSection {
                        for (one in found) GooseListRow(
                            title = one.name, kind = GooseRowKind.Pick(one.id == draft.compoundId), mark = TodayLevels.mark(one.id, one), inSheet = true,
                            open = {
                                // What was typed for one compound is never kept for another.
                                if (one.id != draft.compoundId) {
                                    draft = CoreBiohack.VialDraft(compoundId = one.id, name = draft.name, mixedDayIso = draft.mixedDayIso, useWithinDays = draft.useWithinDays)
                                    amount = ""
                                    water = ""
                                }
                                pane = null
                            },
                        )
                    },
                ),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S16)) {
                    GooseField("Search", search, { search = it }, placeholder = "Search compounds", kind = GooseFieldKind.Search, id = "vialForm.search")
                    if (found.isEmpty()) GooseEmptyState("No injected compound by that name", "Add it in All compounds, with an injected route.")
                }
            }
        }
        VialPane.Unit -> {
            val units = rememberDoseUnits(chosen.orEmpty(), CoreDoseRules.DoseEntry(amount.replace(',', '.'), now?.unit ?: DoseUnit.MG))
            GooseCapturePane(
                title = "Unit", back = { pane = null }, line = name, mark = mark,
                sections = listOf(
                    GooseSection {
                        // The vial stays the vial: a typed amount is written in the new unit.
                        for (one in units.filter { it.unit != DoseUnit.ML }) GooseListRow(
                            title = one.unit.symbol, kind = GooseRowKind.Pick(one.unit == now?.unit), inSheet = true,
                            open = {
                                amount = one.amountText
                                draft = draft.copy(unit = one.unit, amount = one.quantity?.amount ?: 0.0, leftByHand = null)
                                pane = null
                            },
                        )
                    },
                ),
                content = null,
            )
        }
        VialPane.Left -> {
            val value = numberOf(typed)
            val isEmpty = typed.trim().replace(',', '.').toDoubleOrNull() == 0.0
            val isTooMuch = (value ?: 0.0) > (now?.amount ?: 0.0)
            typedPane(
                "Left now", if (value == null && !isEmpty) "Enter what is left" else "Use this amount", enabled = (value != null || isEmpty) && !isTooMuch,
                take = { draft = draft.copy(leftByHand = value ?: 0.0) },
            ) {
                GooseField(
                    "Left now", typed, { typed = it }, unit = now?.unit?.symbol, error = if (isTooMuch) "Enter no more than the full vial held" else null,
                    kind = GooseFieldKind.Number, id = "vialForm.left.amount",
                )
                GooseText("Doses already logged do not change.", GooseType.Detail)
            }
        }
        VialPane.Dose -> {
            val plain = dose.copy(amountText = dose.amountText.replace(',', '.'))
            val units = rememberDoseUnits(chosen.orEmpty(), plain)
            typedPane(
                "One dose", if (plain.quantity == null) "Enter the dose" else "Use this dose", enabled = plain.quantity != null,
                take = { draft = draft.copy(dose = plain.quantity?.amount, doseUnit = plain.unit) },
                sections = listOf(
                    GooseSection("Unit") {
                        for (one in units.filter { it.unit != DoseUnit.ML }) GooseListRow(
                            title = one.unit.symbol, kind = GooseRowKind.Pick(one.unit == dose.unit), inSheet = true, open = { dose = one },
                        )
                    },
                ),
            ) {
                GooseField(
                    "One dose", dose.amountText, { dose = dose.copy(amountText = it) }, unit = dose.unit.symbol, kind = GooseFieldKind.Number, id = "vialForm.dose.amount",
                )
                GooseText("It is used only for the draw of this vial.", GooseType.Detail)
            }
        }
        VialPane.Mixed -> {
            val day = dayOf(now?.mixedDayIso) ?: today
            GooseCapturePane(title = "Mixed", back = { pane = null }, line = name, mark = mark) {
                GooseMonth(
                    month = month ?: day, today = today, turn = { month = it }, chosen = day,
                    choose = { picked ->
                        draft = draft.copy(mixedDayIso = picked.toString().takeIf { it != before?.mixedDayIso })
                        pane = null
                    },
                )
            }
        }
        VialPane.UseBy -> {
            val days = typed.trim().toIntOrNull()?.takeIf { it > 0 }
            typedPane(
                "Use by", if (days == null) "Enter the days" else "Use this", enabled = days != null,
                take = { draft = draft.copy(useWithinDays = days.takeIf { it != before?.useWithinDays }) },
            ) {
                GooseField(
                    "Days it is good for", typed, { typed = it }, unit = "days", error = if (typed.isEmpty() || days != null) null else "Enter a whole number above 0",
                    kind = GooseFieldKind.Number, id = "vialForm.days",
                )
                GooseText("The day it was mixed is day 0. It can be used through all of its last day.", GooseType.Detail)
            }
        }
        VialPane.Name -> {
            val trimmed = typed.trim()
            val isLong = trimmed.length > 20
            typedPane(
                "Name", if (trimmed.isEmpty()) "Enter a name" else "Use this name", enabled = trimmed.isNotEmpty() && !isLong,
                take = { draft = draft.copy(name = trimmed.takeIf { it != vial?.label }) },
            ) {
                GooseField(
                    "Name", typed, { typed = it }, error = if (isLong) "20 characters at most" else now?.nameTakenBy?.let { GooseFormatter.nameTaken(it) }, id = "vialForm.name.text",
                )
                GooseText("What is written on the vial. Doses from it show the new name too.", GooseType.Detail)
            }
        }
    }

    GooseCapturePage(
        title = name, dismiss = { if (!working) { if (isChanged) asksToClose = true else close() } },
        footer = {
            if (hasFailed) {
                GooseProblemLine(GooseFormatter.journalNotRead, retry = GooseAction("Try again") {
                    hasFailed = false
                    refresh++
                })
            } else if (writable && (isNew || now != null)) GooseSheetFooter(
                lines = if (showsSavedLines) lines else emptyList(), problem = problem, working = working,
                buttons = listOf(
                    GooseSheetButton(
                        GooseAction(missing ?: "Save vial", enabled = missing == null) { if (now?.ask == CoreBiohack.VialAsk.None) save() else asksToSave = true }, GooseButtonKind.Main,
                    ),
                ),
            )
        },
        settings = settings@{
            if (now == null) {
                if (!hasFailed) GooseListRow(title = "Vial", kind = GooseRowKind.Reading(GooseShown.Loading), inSheet = true)
                return@settings
            }
            if (!writable) {
                if (read.readOnly && vial != null) StoredVialDetails(vial, now, today, doseShown, programDetail)
                return@settings
            }
            // A saved vial keeps the unit it is counted in.
            if (isNew && spec?.unitFamily == UnitFamily.MASS) {
                GooseListRow(title = "Unit", kind = GooseRowKind.Link(now.unit.symbol), inSheet = true, enabled = isOn, open = { pane = VialPane.Unit })
            }
            val fullShown = now.amount?.takeIf { it > 0 }?.let { GooseFormatter.amount(it, now.unit) }
            GooseListRow(
                title = "Left now",
                kind = GooseRowKind.Link(
                    if (isNew && draft.leftByHand == null) GooseFormatter.fullVial(fullShown)
                    else now.left?.let { GooseFormatter.amountLeft(it, now.unit).text } ?: GooseFormatter.noValue,
                ),
                modifier = Modifier.testTag("vialForm.left"),
                detail = now.takeIf { it.leastAmount == null }?.dosesLeft?.let { GooseFormatter.dosesLeft(it, dayOf(now.dosesLeftUseByIso), today) },
                note = now.leftBefore?.let { GooseFormatter.leftWas(it, now.drawn, now.unit) }, inSheet = true, enabled = isOn && fullShown != null,
                open = { typed = now.left?.let(::exactAmountText).orEmpty(); pane = VialPane.Left },
            )
            if (now.doseFrom == CoreBiohack.VialDoseFrom.Program) {
                GooseListRow(title = "One dose", kind = GooseRowKind.Fact(readout = doseShown), detail = programDetail, inSheet = true)
            } else {
                GooseListRow(
                    title = "One dose", kind = GooseRowKind.Link(doseShown?.text ?: "Not set"), modifier = Modifier.testTag("vialForm.dose"),
                    detail = if (doseShown == null) null else "No program. Used only for this draw", inSheet = true, enabled = isOn,
                    open = {
                        dose = CoreDoseRules.DoseEntry(now.doseAmount?.let(::exactAmountText).orEmpty(), now.doseUnit ?: spec?.defaultDose?.unit ?: DoseUnit.MG)
                        pane = VialPane.Dose
                    },
                )
            }
            if (now.strengthPerMl == null && (!isNew || numberOf(amount) != null)) {
                // It is mixed by saving it again with its water.
                GooseListRow(title = "Mixed", kind = GooseRowKind.Fact("Not mixed"), inSheet = true)
            } else {
                GooseListRow(
                    title = "Mixed", kind = GooseRowKind.Link(dayOf(now.mixedDayIso)?.let { GooseFormatter.shortDate(it, today) }), modifier = Modifier.testTag("vialForm.mixed"),
                    inSheet = true, enabled = !working, open = { month = null; pane = VialPane.Mixed },
                )
                GooseListRow(
                    title = "Use by", kind = GooseRowKind.Link(dayOf(now.lastDayIso)?.let { GooseFormatter.shortDate(it, today) }), modifier = Modifier.testTag("vialForm.useBy"),
                    detail = GooseFormatter.afterMixing(now.useWithinDays), inSheet = true, enabled = !working,
                    open = { typed = now.useWithinDays.toString(); pane = VialPane.UseBy },
                )
            }
            GooseListRow(
                title = "Name", kind = GooseRowKind.Link(now.name), modifier = Modifier.testTag("vialForm.name"), inSheet = true, enabled = !working,
                open = { typed = now.name; pane = VialPane.Name },
            )
        },
        modifier = Modifier.testTag("sheet.vial"), question = question, pane = shownPane.takeIf { writable },
        recent = {
            Row(Modifier.semantics(mergeDescendants = true) {}, horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8), verticalAlignment = Alignment.CenterVertically) {
                mark?.let { GooseCompoundMark(it) }
                GooseText(if (isNew) now?.let { GooseFormatter.newVial(it.name, compound) } ?: "New vial" else compound.orEmpty(), GooseType.Detail)
            }
        },
        usual = if (!writable || !isNew || compoundId != null) emptyList() else listOf(
            GooseSection {
                GooseListRow(
                    title = "Compound", kind = GooseRowKind.Link(compound ?: "Choose"), modifier = Modifier.testTag("vialForm.compound"), mark = mark, inSheet = true,
                    open = { pane = VialPane.Compound },
                )
            },
        ),
        figure = if (now == null || now.compoundId == null || draw == null) null else {
            {
                GooseFigure(
                    shown = if (draw.hasDraw) GooseShown.Value(draw.value) else GooseShown.Missing(GooseMissing.NotRecorded), size = GooseFigureSize.Medium,
                    modifier = Modifier.testTag("vialForm.draw"), label = GooseFormatter.drawLabel(doseShown, now.name),
                    supporting = GooseSupporting.Reading(
                        "Strength", draw.strength?.let { GooseShown.Value(it) } ?: GooseShown.Missing(GooseMissing.NotRecorded), if (draw.hasDraw) draw.line else draw.value.text,
                    ),
                )
            }
        },
        fields = fields@{
            if (!writable) {
                draw?.problem?.let { SupplyDotLine(it, GooseTone.Middle) }
                return@fields
            }
            if (!isNew && now == null && !isChanged) return@fields
            Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S16)) {
                GooseFieldPair(
                    first = {
                        GooseField(
                            // Nothing typed is nothing in it, and not what was stored.
                            "In the full vial", amount, { amount = it; draft = draft.copy(amount = numberOf(it) ?: 0.0, leftByHand = null) }, Modifier.testTag("vialForm.amount"),
                            unit = now?.unit?.symbol?.takeIf { isOn }, error = if (amount.isEmpty()) null else now?.let { answer -> answer.leastAmount?.let { GooseFormatter.alreadyDrawn(it, answer.unit) } },
                            kind = GooseFieldKind.Number, enabled = isOn, id = "vialForm.amount",
                        )
                    },
                    second = {
                        GooseField(
                            "Water added", water, { water = it; draft = draft.copy(diluentMl = numberOf(it) ?: 0.0) }, Modifier.testTag("vialForm.water"),
                            unit = DoseUnit.ML.symbol.takeIf { isOn }, kind = GooseFieldKind.Number, enabled = isOn, id = "vialForm.water",
                        )
                    },
                )
                Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                    now?.takeIf { it.leastAmount == null }?.let { GooseFormatter.mixedStrength(it.amount, it.unit, draft.diluentMl) }?.let {
                        GooseText(it, GooseType.Body, color = GooseTheme.tokens.textPrimary)
                    }
                    GooseText("What it held when it was mixed, not what is left", GooseType.Detail)
                }
                // A saved vial beside itself before the change. A new one beside the vial the core names.
                val other = answered?.other
                val strengthLine = when {
                    now == null || draw == null || now.leastAmount != null -> null
                    before != null -> GooseFormatter.strengthChanged(drawOf(before), draw, doseShown)
                    other != null -> GooseFormatter.strengthDiffers(drawOf(other), draw, doseShown)
                    else -> null
                }
                if (strengthLine != null) Column(Modifier.testTag("vialForm.strength"), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                    SupplyDotLine(strengthLine, GooseTone.Middle)
                    if (!isNew) GooseText("Doses already taken do not change", GooseType.Detail)
                }
                draw?.problem?.let { SupplyDotLine(it, GooseTone.Middle) }
            }
        },
        last = if (!writable || vial == null || now == null) null else {
            {
                GooseButton(
                    GooseFormatter.deleteButton(vial.label), GooseButtonKind.Destructive,
                    Modifier.fillMaxWidth().testTag("vialForm.delete"), enabled = !working,
                ) { delete(vial) }
            }
        },
    )
}

/** The saved amounts and dates are facts. Only a successful read can establish that a vial is dry or has no dose. */
@Composable
private fun StoredVialDetails(
    vial: StoredVial, answer: CoreBiohack.VialDraftAnswer, today: LocalDate, dose: GooseReadout?, programDetail: String,
) {
    GooseListRow(title = "In the full vial", kind = GooseRowKind.Fact(readout = GooseFormatter.amount(answer.amount, answer.unit)), inSheet = true)
    vial.diluentMl?.let {
        GooseListRow(title = "Water added", kind = GooseRowKind.Fact(readout = GooseFormatter.amount(it, DoseUnit.ML)), inSheet = true)
    }
    GooseListRow(
        title = "Left now", kind = GooseRowKind.Fact(readout = answer.left?.let { GooseFormatter.amountLeft(it, answer.unit) }),
        detail = answer.dosesLeft?.let { GooseFormatter.dosesLeft(it, dayOf(answer.dosesLeftUseByIso), today) },
        note = VialLine.MAY_BE_OFF.takeIf { vial.note == "mayBeOff" }, inSheet = true,
    )
    GooseListRow(
        title = "One dose", kind = if (dose == null) GooseRowKind.Fact("Not set") else GooseRowKind.Fact(readout = dose),
        detail = programDetail.takeIf { answer.doseFrom == CoreBiohack.VialDoseFrom.Program }, inSheet = true,
    )
    if (answer.strengthPerMl == null) {
        GooseListRow(title = "Mixed", kind = GooseRowKind.Fact("Not mixed"), inSheet = true)
    } else {
        fun date(iso: String?) = dayOf(iso)?.let { GooseFormatter.shortDate(it, today) } ?: GooseFormatter.noValue
        GooseListRow(title = "Mixed", kind = GooseRowKind.Fact(date(answer.mixedDayIso)), inSheet = true)
        GooseListRow(
            title = "Use by", kind = GooseRowKind.Fact(date(answer.lastDayIso)),
            detail = GooseFormatter.afterMixing(answer.useWithinDays), inSheet = true,
        )
    }
    GooseListRow(title = "Name", kind = GooseRowKind.Fact(answer.name), inSheet = true)
}
