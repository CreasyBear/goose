package com.noop.ui.capture

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.noop.biohack.DoseEvent
import com.noop.biohack.format.GooseDoseAction
import com.noop.biohack.format.GooseDraw
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseMissing
import com.noop.biohack.format.GooseReadout
import com.noop.biohack.format.GooseReadoutPart
import com.noop.biohack.format.GooseSavedDose
import com.noop.biohack.format.button
import com.noop.biohack.format.canBeUsed
import com.noop.biohack.format.closeWithoutLogging
import com.noop.biohack.format.closedOn
import com.noop.biohack.format.compoundRepeated
import com.noop.biohack.format.count
import com.noop.biohack.format.discardButton
import com.noop.biohack.format.doseNumber
import com.noop.biohack.format.expiredWithLeft
import com.noop.biohack.format.vialExpired
import com.noop.biohack.format.fillsDue
import com.noop.biohack.format.forDose
import com.noop.biohack.format.hasExpired
import com.noop.biohack.format.hasTooLittle
import com.noop.biohack.format.levelTitle
import com.noop.biohack.format.levelTitleAt
import com.noop.biohack.format.listedUnder
import com.noop.biohack.format.logsWithNoVial
import com.noop.biohack.format.mixedRow
import com.noop.biohack.format.noteAndMore
import com.noop.biohack.format.readout
import com.noop.biohack.format.removedDose
import com.noop.biohack.format.routeAndVial
import com.noop.biohack.format.sameDose
import com.noop.biohack.format.savedLines
import com.noop.biohack.format.savesRecipe
import com.noop.biohack.format.searchCompounds
import com.noop.biohack.format.severalFarAbove
import com.noop.biohack.format.siteLastUsed
import com.noop.biohack.format.siteNext
import com.noop.biohack.format.takenFromExpired
import com.noop.biohack.format.takenQuestion
import com.noop.biohack.format.takenTogether
import com.noop.biohack.format.tooLittleLeft
import com.noop.biohack.format.tookFromButton
import com.noop.biohack.format.useTimeButton
import com.noop.biohack.format.usualRoute
import com.noop.biohack.format.vialListed
import com.noop.biohack.isBeforeLogicalDayRollover
import com.noop.biohack.logicalDay
import com.noop.biohack.logicalDayNow
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.FedState
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkDoseInput
import com.noop.biohack.pk.Route
import com.noop.core.takesSite
import com.noop.domain.GooseSessionClocks
import com.noop.ui.biohack.AskAboutLargeAmounts
import com.noop.ui.biohack.AskBeforeLoss
import com.noop.ui.biohack.BindModelClock
import com.noop.ui.biohack.CAPTURE_TAKEN_ROW_TAG
import com.noop.ui.biohack.CHOOSE_A_VIAL
import com.noop.ui.biohack.CaptureAction
import com.noop.ui.biohack.CaptureInput
import com.noop.ui.biohack.DoseDeckActions
import com.noop.ui.biohack.DoseDeckResources
import com.noop.ui.biohack.DoseLoggerController
import com.noop.ui.biohack.DoseWriteState
import com.noop.ui.biohack.GooseDoseLoggerMode
import com.noop.ui.biohack.IntakeStagingReducer
import com.noop.ui.biohack.LossQuestion
import com.noop.ui.biohack.NewCompoundForm
import com.noop.ui.biohack.PkReconstitutionSheetTab
import com.noop.ui.biohack.SITE_NOT_USED
import com.noop.ui.biohack.SITE_REST_DAYS
import com.noop.ui.biohack.StagedIntakeItem
import com.noop.ui.biohack.UndoableCommitReceipt
import com.noop.ui.biohack.compoundsPane
import com.noop.ui.biohack.allCompounds
import com.noop.ui.biohack.foundCompounds
import com.noop.ui.biohack.newCompoundPane
import com.noop.ui.biohack.resolveCanonicalPkCompoundId
import com.noop.ui.biohack.siteRows
import com.noop.ui.designsystem.Action
import com.noop.ui.designsystem.CAPTURE_LOG_TAG
import com.noop.ui.designsystem.Core14Type
import com.noop.ui.designsystem.CoreText
import com.noop.ui.designsystem.Event
import com.noop.ui.designsystem.GooseCompoundColors
import com.noop.ui.designsystem.GoosePeekingSheetDeck
import com.noop.ui.designsystem.GoosePill
import com.noop.ui.designsystem.GooseRow
import com.noop.ui.designsystem.GooseScale
import com.noop.ui.designsystem.GooseSheet
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseState
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.LocalSheetCommitPolicy
import com.noop.ui.designsystem.PillSpec
import com.noop.ui.designsystem.RowSpec
import com.noop.ui.designsystem.ScaleSpec
import com.noop.ui.designsystem.SheetCommitPolicy
import com.noop.ui.designsystem.SheetSpec
import com.noop.ui.designsystem.Signal
import com.noop.ui.designsystem.StateSpec
import com.noop.ui.designsystem.Wash
import com.noop.ui.designsystem.components.FirstThatFits
import com.noop.ui.designsystem.components.GooseAction
import com.noop.ui.designsystem.components.GooseButton
import com.noop.ui.designsystem.components.GooseButtonKind
import com.noop.ui.designsystem.components.GooseCapturePage
import com.noop.ui.designsystem.components.GooseCapturePane
import com.noop.ui.designsystem.components.GooseChoice
import com.noop.ui.designsystem.components.GooseChoiceOption
import com.noop.ui.designsystem.components.GooseField
import com.noop.ui.designsystem.components.GooseFieldKind
import com.noop.ui.designsystem.components.GooseFigure
import com.noop.ui.designsystem.components.GooseFigureSize
import com.noop.ui.designsystem.components.GooseForecast
import com.noop.ui.designsystem.components.GooseIcon
import com.noop.ui.designsystem.components.GooseListRow
import com.noop.ui.designsystem.components.GooseMark
import com.noop.ui.designsystem.components.GooseMenu
import com.noop.ui.designsystem.components.GooseMenuRow
import com.noop.ui.designsystem.components.GooseNoteDot
import com.noop.ui.designsystem.components.GooseOption
import com.noop.ui.designsystem.components.GooseRowKind
import com.noop.ui.designsystem.components.GooseRuler
import com.noop.ui.designsystem.components.GooseSection
import com.noop.ui.designsystem.components.GooseSectionHeader
import com.noop.ui.designsystem.components.GooseSheetButton
import com.noop.ui.designsystem.components.GooseSheetCompare
import com.noop.ui.designsystem.components.GooseSheetFooter
import com.noop.ui.designsystem.components.GooseSheetQuestion
import com.noop.ui.designsystem.components.GooseShown
import com.noop.ui.designsystem.components.GooseSupporting
import com.noop.ui.designsystem.components.GooseText
import com.noop.ui.designsystem.components.GooseTimeChoice
import com.noop.ui.designsystem.components.GooseTimePicker
import com.noop.ui.designsystem.components.GooseTone
import com.noop.ui.designsystem.components.GooseTonePlace
import com.noop.ui.designsystem.components.edgeToEdge
import com.noop.ui.designsystem.components.gooseMenuAnchor
import com.noop.ui.designsystem.formatSpacetimeClockHm
import com.noop.ui.FoodCapturePage
import com.noop.ui.presenter.CaptureDeckController
import com.noop.ui.presenter.CaptureMode
import com.noop.ui.presenter.DoseVial
import com.noop.ui.presenter.RefusedVial
import com.noop.ui.presenter.SavingDose
import com.noop.ui.presenter.rememberCaptureDeckPresenter
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * The capture sheet: a dose, a meal or an activity. Log dose is [LogDosePage], Food is [FoodCaptureDeckPage] over [FoodCapturePage],
 * and [activity] is the page of an activity, which gets the switch between the kinds and keeps its own entry. Dose and food share one
 * entry ([CaptureDeckController]), so a change of kind keeps what was typed and staged in the shared tray.
 */
@Composable
internal fun GooseCaptureDeck(
    selectedDate: LocalDate,
    initialMode: CaptureMode = CaptureMode.Dose,
    initialFoodMode: FoodCaptureEntryMode = FoodCaptureEntryMode.Main,
    initialMealSlot: String? = null,
    initialAtEpochSec: Long? = null,
    initialVoiceStart: Boolean = false,
    initialCompoundId: String? = null,
    missed: com.noop.ui.presenter.MissedDose? = null,
    initialDoseSpec: PkCompoundSpec? = null,
    initialDoseMode: GooseDoseLoggerMode = GooseDoseLoggerMode.STACK_AND_CABINET,
    initialSupplyTab: PkReconstitutionSheetTab = PkReconstitutionSheetTab.VIAL_U100,
    editingDose: DoseEvent? = null,
    editingSchedule: com.noop.biohack.pk.DoseSchedule? = null,
    writeState: DoseWriteState = DoseWriteState.Ready,
    editActions: DoseDeckActions = DoseDeckActions(),
    isSample: Boolean = false,
    zone: ZoneId = GooseSessionClocks.current().zone,
    onDismiss: () -> Unit,
    onCommitted: (UndoableCommitReceipt) -> Unit,
    activity: @Composable (kinds: @Composable () -> Unit) -> Unit = {},
) {
    val deck = rememberCaptureDeckPresenter(
        selectedDate,
        initialMode,
        initialFoodMode,
        initialMealSlot = initialMealSlot,
        initialAtEpochSec = initialAtEpochSec,
        initialVoiceStart = initialVoiceStart,
        initialCompoundId = initialCompoundId,
        missed = missed,
        initialDoseSpec = initialDoseSpec,
        initialDoseMode = initialDoseMode,
        initialSupplyTab = initialSupplyTab,
        editingDose = editingDose,
        editingSchedule = editingSchedule,
        writeState = writeState,
        editActions = editActions,
        isSample = isSample,
        zone = zone,
        onDismiss = onDismiss,
        onCommitted = onCommitted,
    )

    if (deck.activeMode == CaptureMode.Dose) {
        LogDosePage(deck)
        return
    }
    if (deck.activeMode == CaptureMode.Activity) {
        activity { Kinds(deck) }
        return
    }

    if (deck.path.isEmpty()) {
        FoodCaptureDeckPage(deck)
        return
    }

    val stackKeys = listOf(deck.rootKey) + deck.path
    GooseSheet(
        model = SheetSpec(
            kind = SheetSpec.Kind.Drawer,
            sessionId = deck.sessionId,
            stackKeys = stackKeys,
            dirty = deck.items.isNotEmpty(),
            keyboardInset = 0.dp,
            canCommit = deck.canCommit,
            titles = mapOf(
                "food" to Core14Type.Title("Log", "meal"),
                "time" to Core14Type.Title("Taken", "time"),
                "tray" to Core14Type.Title("Capture", "tray"),
                "discard" to Core14Type.Title("Discard", "draft?"),
            ),
        ),
        pane = { activeKey ->
            CaptureDeckPane(deck, activeKey)
        },
        footer = {
            CaptureDeckFooter(deck)
        },
        send = { event ->
            when (event.command) {
                Event.Command.Pop -> if (deck.path.isNotEmpty()) deck.pop() else deck.selectFoodMode(FoodCaptureEntryMode.Main)
                Event.Command.Dismiss -> deck.requestLeave()
                else -> Unit
            }
        },
    )
}

@Composable
private fun FoodCaptureDeckPage(deck: CaptureDeckController) {
    CaptureOptionPrompt(deck.savedWithOption) { receipt ->
        deck.clearSavedOption()
        deck.onCommitted(receipt)
    }
    CaptureSaveRecovery(deck.partialCapture) { deck.retryPartialCapture() }
    GooseCapturePage(
        title = "Log meal",
        dismiss = { deck.requestLeave() },
        footer = {
            CompositionLocalProvider(
                LocalSheetCommitPolicy provides SheetCommitPolicy(deck.sessionId, deck.canCommit),
            ) {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                    // One compound twice in one save is said in words before the tap.
                    IntakeStagingReducer.sameCompoundLines(deck.itemsToSave).forEach { CoreText(it) }
                    CaptureDeckFooter(deck)
                }
            }
        },
        settings = {
            deck.timeBlock?.let { CoreText(it, size = 12, color = GooseTheme.tokens.contentSecondary) }
            deck.statusError?.let {
                GooseState(StateSpec(StateSpec.Kind.StatusBanner, it, status = StateSpec.Status.Warning)) {}
            }
            FoodCapturePage(
                state = deck.foodState,
                send = deck::sendFood,
            )
            CaptureTakenTrigger(BindModelClock().time(Instant.ofEpochSecond(deck.takenAtEpochSec).atZone(deck.zone).toLocalTime())) {
                deck.push("time")
            }
        },
        kinds = { Kinds(deck) },
    )
}

@Composable
private fun CaptureDeckPane(
    deck: CaptureDeckController,
    activeKey: String,
) {
    CaptureOptionPrompt(deck.savedWithOption) { receipt ->
        deck.clearSavedOption()
        deck.onCommitted(receipt)
    }
    CaptureSaveRecovery(deck.partialCapture) { deck.retryPartialCapture() }

    val showsDoseProblem = activeKey == "tray" || activeKey == deck.rootKey
    (deck.statusError ?: deck.doseProblem?.takeIf { showsDoseProblem && deck.hasUnstagedDose }
        ?: deck.saveRefusal?.takeIf { showsDoseProblem })?.let {
        GooseState(StateSpec(StateSpec.Kind.StatusBanner, it, status = StateSpec.Status.Warning)) {}
    }

    when (activeKey) {
        "time" -> CaptureTakenWheel(deck.selectedDate, deck.zone, deck.takenAtEpochSec, deck::pop) { next ->
            deck.syncTakenAt(next)
            deck.pop()
        }
        "tray" -> {
            deck.items.forEach { item ->
                val chipLabel = when (item) {
                    is StagedIntakeItem.Dose -> item.formatChipText()
                    is StagedIntakeItem.Food -> item.formatChipText()
                }
                GooseRow(RowSpec(RowSpec.Mode.Standard, title = chipLabel), {}, {
                    CaptureAction("remove-${item.key}", "−") { deck.stepTrayItem(item.key, -1) }
                }) {}
            }
            if (deck.items.filterIsInstance<StagedIntakeItem.Dose>().size > 1) {
                CaptureInput("stack-name", "Save as a stack (optional)", deck.doseController.saveStackName) {
                    deck.doseController.saveStackName = it
                    deck.doseController.saveStackExpanded = it.isNotBlank()
                }
            }
        }
        "discard" -> {
            CoreText("Discard the staged intake?")
            CaptureAction("keep", "Keep editing") { deck.keepDraft() }
            CaptureAction("discard", "Discard draft", PillSpec.Kind.Destructive) { deck.discardDraft() }
        }
    }
}

@Composable
private fun CaptureTakenTrigger(words: String, open: () -> Unit) {
    GoosePill(
        PillSpec(PillSpec.Kind.Glass, listOf(Action("taken", words)), icon = PillSpec.Icon.Clock),
        Modifier.testTag(CAPTURE_TAKEN_ROW_TAG),
    ) { open() }
}

@Composable
private fun CaptureTakenWheel(day: LocalDate, zone: ZoneId, current: Long, cancel: () -> Unit, apply: (Long) -> Unit) {
    val local = remember(current, zone) { Instant.ofEpochSecond(current).atZone(zone) }
    var minute by rememberSaveable(day, zone) { mutableLongStateOf(local.hour * 60L + local.minute) }
    var choice by rememberSaveable(day, zone, minute) { mutableStateOf<String?>(null) }
    val picked = resolveCaptureTimeState(day, LocalTime.ofSecondOfDay(minute * 60), zone, logical = true)
    val contextKey = "$day:$zone:$minute"
    val choices = when (picked) {
        is CaptureTimeState.Repeated -> listOf(
            ScaleSpec.Choice(Action("first", "First UTC${picked.earlierOffset}"), picked.earlierInstant.toEpochMilli(), contextKey),
            ScaleSpec.Choice(Action("second", "Second UTC${picked.laterOffset}"), picked.laterInstant.toEpochMilli(), contextKey),
        )
        is CaptureTimeState.Gap -> listOf(
            ScaleSpec.Choice(Action("before", "Before gap"), picked.gapStartInstant.minusSeconds(60).toEpochMilli(), contextKey),
            ScaleSpec.Choice(Action("after", "After gap"), picked.gapStartInstant.toEpochMilli(), contextKey),
        )
        else -> emptyList()
    }
    val resolved = choices.firstOrNull { it.action.id == choice }?.epochMs ?: picked.resolvedInstant?.toEpochMilli()
    val earlyMorningNote =
        if (isBeforeLogicalDayRollover(minute.toInt())) " · early AM (${day.plusDays(1)})" else ""
    CoreText("$day$earlyMorningNote · $zone")
    GooseScale(
        ScaleSpec(
            mode = ScaleSpec.Mode.RadialDial,
            axis = ScaleSpec.Axis.Horizontal,
            min = 0,
            max = 1439,
            value = minute,
            step = 1,
            unit = "Minutes",
            choices = choices,
            id = "dose-time",
            label = "Taken time",
            selectedChoiceId = choice,
            instantMs = resolved,
            cyclic = true,
            display = com.noop.domain.GooseClockText.of((minute / 60).toInt(), (minute % 60).toInt()),
            contextKey = contextKey,
        ),
    ) {
        when (val command = it.command) {
            Event.Command.Dismiss -> cancel()
            is Event.Command.Adjust -> minute = command.quantum
            is Event.Command.Select -> choice = command.optionId
            is Event.Command.Commit -> resolved?.let { value -> apply(value / 1000) }
            else -> Unit
        }
    }
}

/** The footer of Food and Activity. A dose that waits in the tray is saved with the meal, in the same tap. */
@Composable
internal fun CaptureDeckFooter(deck: CaptureDeckController) {
    if (deck.items.isEmpty()) return
    var stackLoss by remember(deck.sessionId) { mutableStateOf<LossQuestion?>(null) }
    AskBeforeLoss(stackLoss, onKeep = { stackLoss = null }) {
        stackLoss = null
        deck.commit()
    }
    val saving = deck.itemsToSave
    AskAboutLargeAmounts(
        deck.doseController.largeAmounts, saves = null, logLabel = IntakeStagingReducer.formatPrimaryCtaLabel(saving),
        onLog = deck::logLargeAmounts, onChange = deck::changeLargeAmounts,
    )
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CaptureAction("tray", "TRAY · ${deck.items.size}") { deck.push("tray") }
        Box(Modifier.weight(1f).heightIn(min = GooseSpacing.coreCTA)) {
            val at = formatSpacetimeClockHm(deck.stagingState.stagedAtEpochSec ?: deck.takenAtEpochSec, deck.zone)
            val label = if (deck.busy) "Logging…" else IntakeStagingReducer.formatPrimaryCtaLabel(saving) + " · $at"
            val action = Action(deck.sessionId, label, deck.canCommit && deck.path.lastOrNull() !in setOf("discard", "time"))
            GoosePill(
                PillSpec(PillSpec.Kind.Primary, listOf(action), command = Event.Command.Commit(deck.sessionId), singleLine = false),
                Modifier.testTag(CAPTURE_LOG_TAG).heightIn(min = GooseSpacing.coreCTA),
            ) {
                val loss = deck.stackLoss
                if (loss != null) stackLoss = loss else deck.commit()
            }
        }
    }
}

// ---- Log dose: page type 4, a capture sheet. The twin of `QuickLogSheet.swift`. ----

/** Your usual doses, on the sheet as it opens. */
private const val USUAL_LIMIT = 4

/** The recent ones beside the compound that is being set. */
private const val RECENT_LIMIT = 3

/** The last draw that was on the sheet, to say what a change of the vial does to it. "No vial" in between hides nothing. */
private class ShownDraws {
    data class Key(val compoundId: String, val amount: String, val unit: DoseUnit, val unknown: Boolean, val lotId: String?, val draw: GooseDraw)

    private var before: Key? = null
    private var last: GooseDraw? = null
    var was by mutableStateOf<GooseDraw?>(null)
        private set

    fun follow(now: Key) {
        val then = before
        if (then == now) return
        before = now
        val shown = now.draw.takeIf { it.hasDraw }
        if (then != null && then.compoundId == now.compoundId && then.amount == now.amount && then.unit == now.unit && then.unknown == now.unknown) {
            if (then.lotId != now.lotId) was = last
            last = shown ?: last
        } else {
            // Another dose has another draw, and nobody has to be told.
            was = null
            last = shown
        }
    }
}

/** The dose before its unit was changed. It is said for as long as nothing else changes. */
private data class SameDose(val was: GooseReadout, val amount: String, val unit: DoseUnit)

/** What the Log sheet shows of [deck], and what is open on it. Nothing here is saved. */
@Stable
internal class LogDoseUi(val deck: CaptureDeckController, val scope: CoroutineScope) {
    val form: DoseLoggerController get() = deck.doseController
    val log get() = deck.log
    val zone: ZoneId get() = deck.zone
    val nowSec: Long get() = GooseSessionClocks.current().nowSec()

    /** The day that began at 04:00. */
    val today: LocalDate get() = logicalDayNow(zone)
    val chosen: Boolean get() = form.compoundChosen
    val spec: PkCompoundSpec get() = form.selectedSpec
    val name: String get() = form.journalName?.ifBlank { null } ?: spec.name
    val frozen: Boolean get() = deck.busy || deck.partialCapture != null

    /** Only an injection has a site and a vial, and only once the route is known. */
    val isInjected: Boolean get() = chosen && !log.asksRoute && form.route.takesSite
    val quantity: DoseQuantity? get() = if (form.doseUnknown) null else deck.form.parsedAmount?.let { DoseQuantity(it, form.unit) }

    /** The amount as typed, with its unit. "Amount not recorded" while there is none. */
    val readout: GooseReadout
        get() = deck.editingDose?.journalQuantity?.readout
            ?: GooseFormatter.amount(if (form.doseUnknown) null else form.amountText, form.unit)

    /** Above every pane: `For 0.25 mg Semaglutide (SC Weekly)`. */
    val paneLine: String? get() = if (chosen) GooseFormatter.forDose(readout, name) else null
    val paneMark: GooseMark? get() = if (chosen) markOf(spec) else null

    var isTyping by mutableStateOf(false)
    var refusesDigits by mutableStateOf(false)
    var showsUnits by mutableStateOf(false)
    var figureFrame by mutableStateOf(IntRect.Zero)

    /** The amount that sets the ruler's steps. The ruler itself does not change it, so its ticks stay under the finger. */
    var rulerBase by mutableStateOf<Double?>(null)

    /** A vial that was tapped and cannot give the dose. The card at the top of the pane is about it. */
    var refusedVialId by mutableStateOf<String?>(null)
    var picked by mutableStateOf<GooseTimeChoice?>(null)
    var recipeName by mutableStateOf("")
    var newCompound by mutableStateOf(NewCompoundForm())
    var newCompoundFailure by mutableStateOf<String?>(null)
    var asksIfTaken by mutableStateOf<RefusedVial?>(null)
    var stackLoss by mutableStateOf<LossQuestion?>(null)

    fun open(pane: String) {
        isTyping = false
        refusedVialId = null
        picked = null
        deck.push(pane)
    }

    fun back() = deck.pop()

    /** Back at the figure with the keyboard open. */
    fun changeAmount() {
        refusedVialId = null
        deck.popToRoot()
        isTyping = true
    }

    fun choose(next: PkCompoundSpec) {
        deck.chooseCompound(next)
        form.searchQuery = ""
        rulerBase = null
        deck.popToRoot()
    }

    fun take(usual: DoseEvent) {
        deck.takeUsual(usual)
        form.searchQuery = ""
        rulerBase = usual.doseAmount
    }

    /** Why the vial of the dose on the form cannot give it. */
    val vialRefusal: DoseVial?
        get() {
            if (!isInjected || form.selectedLotId == null || deck.formTakenFromVial || form.doseUnknown) return null
            deck.formVial?.let { return it.takeIf { vial -> vial.refusal != null } }
            return null
        }

    fun offsetAt(moment: Long) = deck.editingDose?.takeIf { it.takenAtEpochSec == moment }?.utcOffsetSeconds

    fun takenTime(moment: Long) = GooseFormatter.doseDateTime(moment, zone, today, offsetAt(moment))

    /** When the doses are taken, in the words of the row and of the pane. */
    fun takenRow(): Pair<String, String?> {
        val listed = listedUnder?.let { GooseFormatter.listedUnder(it, today) }
        return when {
            deck.timeUnset -> "Choose a time" to null
            deck.takenIsNow -> "Now" to listed
            else -> takenTime(deck.takenAtEpochSec) to listed
        }
    }

    /** The day the doses are listed under, when their date is another one: from 00:00 to 04:00 it is still the day before. */
    val listedUnder: LocalDate?
        get() = Instant.ofEpochSecond(deck.takenAtEpochSec).atZone(zone).let { at -> logicalDay(at).takeIf { it != at.toLocalDate() } }
}

/** The compound's mark: a grey ring without a curve, and nothing until it was logged once. */
internal fun markOf(spec: PkCompoundSpec): GooseMark {
    if (!DoseForecast.isDrawn(spec)) return GooseMark.NoCurve
    val places = GooseCompoundColors.places
    return (places[GooseCompoundColors.canonicalKey(spec.id)] ?: places[spec.id])?.let(GooseMark::Place) ?: GooseMark.NeverLogged
}

private val StagedIntakeItem.Dose.name: String get() = enteredName ?: compoundSpec.name
internal val StagedIntakeItem.Dose.readout: GooseReadout
    get() = when {
        journalQuantity != null -> journalQuantity.times(count).readout
        doseUnknown -> GooseFormatter.amount(null as Double?, null)
        else -> GooseFormatter.amount(totalQuantity.amount, totalQuantity.unit)
    }

/** The numeric staging form has no field for a saved worded amount. An edit keeps it from the original. */
internal fun SavingDose.summary(editing: DoseEvent?, asksRoute: Boolean): GooseSavedDose {
    val route = dose.route.takeUnless { editing != null && asksRoute }
    return GooseSavedDose(
        editing?.journalQuantity?.readout ?: dose.readout, dose.name, route,
        dose.injectionSite.takeIf { route?.takesSite == true }, draw.takeIf { route?.takesSite == true }, vialExpired,
    )
}

/** What is saved with a dose and is not the default, in the words of the core (Swift `PendingDoseCommit.alsoSaved`). */
internal fun alsoSaved(spec: PkCompoundSpec, formulation: Formulation, fed: FedState, halfLifeHours: Double?, note: String): List<String> = listOfNotNull(
    if (formulation == spec.defaultFormulation) null else if (formulation == Formulation.IMMEDIATE_RELEASE) "immediate release" else "extended release",
    when (fed) {
        FedState.AUTO -> null
        FedState.FED -> "with food"
        FedState.FASTED -> "on an empty stomach"
    },
    halfLifeHours?.let { "half-life ${exactAmountText(it)} h for this dose" },
    if (note.isBlank()) null else "with a note",
)

/** Everything that the button stores, as it stands above it and in a question whose button saves. */
private fun savedLines(ui: LogDoseUi): List<String> {
    val deck = ui.deck
    val doses = deck.savingDoses()
    val saved = GooseFormatter.savedSentence(
        doses.map { it.summary(deck.editingDose, deck.log.asksRoute) },
        takenAt = deck.takenAtEpochSec.takeUnless { deck.takenIsNow }, zone = ui.zone, today = ui.today,
        loggedOffsetSec = ui.offsetAt(deck.takenAtEpochSec),
    )
    val more = doses.mapNotNull { (dose, _, _) ->
        alsoSaved(dose.compoundSpec, dose.formulation, dose.fedState, dose.overrideHalfLifeHours, dose.note)
            .takeIf { it.isNotEmpty() }?.let { "${dose.name}: ${it.joinToString(", ")}" }
    }
    val listed = ui.listedUnder?.let { GooseFormatter.savedLines(saved, it, ui.today) } ?: saved
    // A meal that waits beside the doses goes with the same tap.
    val foods = deck.items.filterIsInstance<StagedIntakeItem.Food>().map { it.formatChipText() }
    return listed + more + foods + repeats(doses.map { it.dose }) + dueLines(ui) + listOfNotNull(deck.newRecipeName?.let(GooseFormatter::savesRecipe))
}

/** Each due dose that the core counts one of these as, and each one of the same compound that stays due. */
private fun dueLines(ui: LogDoseUi): List<String> = ui.log.dueSlots.map { slot ->
    val compound = ui.form.loaded.allCompounds.firstOrNull { it.id.equals(slot.compoundId, ignoreCase = true) }?.name ?: ui.name
    GooseFormatter.fillsDue(
        GooseFormatter.amount(slot.amount, DoseUnit.valueOf(slot.unit.name)), compound, slot.dueAtEpochSec, slot.filledBy != null, ui.zone,
        // The day of the dose, so a dose that was due on it has no date.
        Instant.ofEpochSecond(ui.deck.takenAtEpochSec).atZone(ui.zone).toLocalDate(),
    )
}

/** A compound that is in the save more than once, with the amounts and their sum. Amounts that do not add up, such as mg and mL, have none. */
private fun repeats(doses: List<StagedIntakeItem.Dose>): List<String> =
    doses.groupBy { it.compoundSpec.id.lowercase(Locale.US) }.values.filter { it.size > 1 }.map { same ->
        val adds = same.none { it.doseUnknown || it.journalQuantity != null } && same.map { it.totalQuantity.family }.toSet().size == 1
        val total = if (adds) same.map { it.totalQuantity }.reduce(DoseQuantity::plus) else null
        GooseFormatter.compoundRepeated(same.first().name, same.map { it.readout }, total?.let { GooseFormatter.amount(it.amount, it.unit) })
    }

/**
 * Everything needed to log one dose, or a stack of them, on one sheet. The draw, what a vial still gives, the level and what is
 * usual are the core's; this page shows them and works none of them out. An edit of a dose has the same rows, without the kinds,
 * the recent ones and the preview.
 */
@Composable
internal fun LogDosePage(deck: CaptureDeckController) {
    val scope = rememberCoroutineScope()
    val ui = remember(deck) { LogDoseUi(deck, scope) }
    val draws = remember(deck) { ShownDraws() }
    var sameDose by remember(deck) { mutableStateOf<SameDose?>(null) }
    val form = deck.doseController
    val editing = deck.editingDose != null
    val draw = deck.formDraw
    LaunchedEffect(form.selectedSpec.id, form.amountText, form.unit, form.doseUnknown, form.selectedLotId, draw, deck.drawIsCurrent) {
        if (deck.drawIsCurrent) draws.follow(ShownDraws.Key(form.selectedSpec.id, form.amountText, form.unit, form.doseUnknown, form.selectedLotId, draw))
    }
    CaptureOptionPrompt(deck.savedWithOption) { receipt ->
        deck.clearSavedOption()
        deck.onCommitted(receipt)
    }
    val forecast = rememberForecast(ui)
    val sameNow = sameDose?.takeIf { it.amount == form.amountText && it.unit == form.unit }
    GooseCapturePage(
        title = if (editing) "Edit dose" else "Log",
        dismiss = { if (deck.path.lastOrNull() != "discard") close(ui) },
        footer = { LogDoseFooter(ui) },
        settings = { if (ui.chosen) LogDoseRows(ui) },
        name = ui.name.takeIf { ui.chosen },
        question = question(ui),
        // The question about a form stands under that form, so what was typed is still there after "Keep editing".
        pane = deck.path.lastOrNull { it != "discard" || !deck.log.isFormTyped }?.takeUnless { it == "discard" }?.let { logDosePane(ui, it) },
        kinds = if (editing) null else ({ Kinds(deck) }),
        stack = if (editing) emptyList() else stackSections(ui),
        recent = if (editing) null else ({ Recent(ui) }),
        usual = if (editing) emptyList() else usualSections(ui),
        figure = if (!ui.chosen) null else ({
            Figure(ui, forecast, draw, sameNow, draws.was) { unit ->
                val was = ui.readout
                val had = ui.quantity != null && !deck.log.asksUnit
                scope.launch {
                    deck.chooseUnit(unit)
                    ui.rulerBase = deck.form.parsedAmount
                    sameDose = if (had && deck.form.parsedAmount != null) SameDose(was, form.amountText, form.unit) else null
                }
            }
        }),
        preview = if (!ui.chosen || editing && (!form.doseUnknown || deck.editingDose?.journalQuantity != null)) null else ({ Preview(ui, forecast) }),
        ruler = if (!ui.chosen || form.doseUnknown || deck.log.asksUnit || deck.editingDose?.journalQuantity != null) null else ({ Ruler(ui) }),
        last = if (!editing) null else ({ LastOfEdit(deck) }),
    )
}

/** Every way of closing comes here. Something that was typed is never dropped without a yes. */
private fun close(ui: LogDoseUi) {
    ui.isTyping = false
    ui.deck.requestLeave()
}

@Composable
private fun Kinds(deck: CaptureDeckController) {
    GooseChoice(
        options = listOf(
            GooseChoiceOption(CaptureMode.Dose.name, "Dose", !deck.busy),
            GooseChoiceOption(CaptureMode.Food.name, "Food", !deck.busy),
            GooseChoiceOption(CaptureMode.Activity.name, "Activity", !deck.busy),
        ),
        selected = deck.activeMode.name,
        select = { id -> CaptureMode.entries.firstOrNull { it.name == id }?.let(deck::selectMode) },
    )
}

@Composable
private fun LastOfEdit(deck: CaptureDeckController) {
    val dose = deck.editingDose ?: return
    Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
        if ((deck.writeState as? DoseWriteState.Failed)?.canDeleteJournalOnly == true) {
            deck.editActions.journalOnly?.let { GooseButton("Delete journal entry only", GooseButtonKind.Destructive, enabled = !deck.busy) { it() } }
        }
        GooseButton("Delete dose", GooseButtonKind.Destructive, enabled = !deck.busy) { deck.editActions.deleteDose(dose.id) }
    }
}

// ---- The stack and what is offered ----

private fun stackSections(ui: LogDoseUi): List<GooseSection> {
    val deck = ui.deck
    val rows = deck.stackRows
    if (rows.isEmpty()) return emptyList()
    val count = rows.count { !it.isRemoved } + if (ui.chosen) 1 else 0
    val recipe = deck.newRecipeName
    val save = if (rows.all { it.isRemoved }) null else {
        GooseAction(recipe ?: "Save as recipe", spoken = recipe?.let(GooseFormatter::savesRecipe) ?: "Save as recipe", enabled = !ui.frozen) {
            ui.recipeName = recipe.orEmpty()
            ui.open("recipe-name")
        }
    }
    return listOf(
        GooseSection("In this stack", count = count, action = save) {
            for (row in rows) key(row.dose.key) { if (row.isRemoved) RemovedRow(ui, row.dose) else StagedRow(ui, row.dose) }
            if (ui.chosen) {
                val isFilled = ui.quantity != null
                GooseListRow(
                    title = ui.name, detail = GooseFormatter.doseNumber(count, setBelow = true), mark = markOf(ui.spec),
                    kind = if (isFilled) GooseRowKind.Reading(GooseShown.Value(ui.readout)) else GooseRowKind.Fact(), inSheet = true,
                    action = GooseAction("Take out", spoken = "Take ${GooseFormatter.dose(ui.readout, ui.name)} out of the stack", enabled = !ui.frozen) {
                        deck.takeOutForm()
                        ui.rulerBase = null
                    },
                    actionIcon = GooseIcon.Close,
                )
            }
            if (count > 0) TakenRow(ui, count)
        },
    )
}

@Composable
private fun RemovedRow(ui: LogDoseUi, dose: StagedIntakeItem.Dose) {
    GooseListRow(
        title = GooseFormatter.removedDose(dose.readout, dose.name), kind = GooseRowKind.Fact(), inSheet = true, isRemoved = true,
        action = GooseAction("Put back", enabled = !ui.frozen) { ui.deck.putBack(dose.key) },
    )
}

/** An injection has its site, its vial and its draw in the list, so a wrong vial is seen here and not only above the button. */
@Composable
private fun StagedRow(ui: LogDoseUi, dose: StagedIntakeItem.Dose) {
    val facts = ui.log.staged[dose.key]
    val problem = ui.deck.problemOf(dose.key)
    val injected = dose.route.takesSite && problem == null
    GooseListRow(
        title = dose.name, mark = markOf(dose.compoundSpec),
        detail = if (injected) GooseFormatter.site(dose.injectionSite) ?: "Not recorded" else null,
        note = when {
            !injected -> null
            dose.lotId == null && dose.key in ui.log.vialsExpired -> "No vial. Every open vial has expired"
            else -> facts?.draw?.let { if (it.hasDraw) it.short else it.label } ?: "No vial, no draw"
        },
        kind = if (dose.doseUnknown && dose.journalQuantity == null) {
            GooseRowKind.Fact(GooseFormatter.amountNotRecorded)
        } else GooseRowKind.Reading(GooseShown.Value(dose.readout)),
        inSheet = true, problem = problem,
        action = GooseAction("Take out", spoken = "Take ${GooseFormatter.dose(dose.readout, dose.name)} out of the stack", enabled = !ui.frozen) { ui.deck.takeOut(dose.key) },
        actionIcon = GooseIcon.Close,
    )
}

/** Before anything is chosen: search. Afterwards the compound that is being set, and the ones that are recent. */
@Composable
private fun Recent(ui: LogDoseUi) {
    val rows = ui.deck.stackRows
    Column(Modifier.fillMaxWidth()) {
        if (rows.isNotEmpty()) GooseSectionHeader(GooseFormatter.doseNumber(rows.count { !it.isRemoved } + 1))
        if (ui.chosen) Options(ui) else CompoundSearch(ui)
    }
}

@Composable
internal fun CompoundSearch(ui: LogDoseUi) {
    GooseField(
        label = GooseFormatter.searchCompounds(allCompounds(ui.form.loaded).size), text = ui.form.searchQuery, change = { ui.form.searchQuery = it },
        placeholder = "Search compounds", kind = GooseFieldKind.Search, enabled = !ui.frozen, id = "log.search",
    )
}

private fun usuals(ui: LogDoseUi): List<DoseEvent> {
    // A compound already in the stack is not offered again: a second dose of it is chosen by hand.
    val staged = ui.deck.items.filterIsInstance<StagedIntakeItem.Dose>().mapTo(HashSet()) { it.compoundSpec.id.lowercase(Locale.US) }
    return ui.log.usuals.filter { (compoundOf(ui, it)?.id ?: it.compoundId).lowercase(Locale.US) !in staged }
}

private fun compoundOf(ui: LogDoseUi, dose: DoseEvent): PkCompoundSpec? {
    val all = ui.form.loaded.allCompounds
    val id = resolveCanonicalPkCompoundId(dose.compoundId, all) ?: dose.compoundId
    return all.firstOrNull { it.id.equals(id, ignoreCase = true) }
}

/** As many as stand on one line at the wearer's text size, and always "All". */
@Composable
private fun Options(ui: LogDoseUi) {
    val others = usuals(ui).filter { compoundOf(ui, it)?.id?.equals(ui.spec.id, ignoreCase = true) == false }.take(RECENT_LIMIT - 1)
    val current: @Composable () -> Unit = { GooseOption(ui.name, chosen = true, press = {}, enabled = !ui.frozen) }
    val all: @Composable () -> Unit = { GooseOption("All", chosen = false, press = { ui.open("compounds") }, enabled = !ui.frozen) }
    val stacked: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
            current()
            all()
        }
    }
    val forms: List<@Composable () -> Unit> = (others.size downTo 0).map { count ->
        @Composable {
            Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                current()
                for (usual in others.take(count)) {
                    GooseOption(compoundOf(ui, usual)?.name ?: usual.compoundName, chosen = false, press = { ui.take(usual) }, enabled = !ui.frozen)
                }
                all()
            }
        }
    }
    FirstThatFits(Modifier.fillMaxWidth(), forms + stacked)
}

private fun usualSections(ui: LogDoseUi): List<GooseSection> {
    if (ui.chosen) return emptyList()
    if (ui.form.searchQuery.isNotBlank()) return foundCompounds(ui)
    val usuals = usuals(ui).take(USUAL_LIMIT)
    val recipes = ui.log.recipes
    val everything = GooseSection {
        GooseListRow(
            title = "All compounds", kind = GooseRowKind.Link(GooseFormatter.count(allCompounds(ui.form.loaded).size)), inSheet = true,
            open = { ui.open("compounds") },
        )
        GooseListRow(
            title = "Recipes", kind = GooseRowKind.Link(if (recipes.isEmpty()) "None" else GooseFormatter.count(recipes.size)), inSheet = true,
            open = { ui.open("recipes") },
        )
    }
    if (usuals.isEmpty()) return listOf(everything)
    return listOf(
        GooseSection("Your usual doses") {
            for (usual in usuals) key(usual.id) {
                val compound = compoundOf(ui, usual)
                GooseListRow(
                    title = compound?.name ?: usual.compoundName, detail = GooseFormatter.routeAndVial(usual.route, ui.log.usualVials[usual.id]),
                    mark = compound?.let(::markOf), kind = GooseRowKind.Link(readout = GooseFormatter.amount(usual.doseAmount, usual.doseUnit)), inSheet = true,
                    open = { ui.take(usual) },
                )
            }
        },
        everything,
    )
}

// ---- The figure, the preview and the ruler ----

@Composable
private fun Figure(ui: LogDoseUi, forecast: DoseForecast?, draw: GooseDraw, sameDose: SameDose?, was: GooseDraw?, pickUnit: (DoseUnit) -> Unit) {
    val form = ui.form
    val deck = ui.deck
    val ownWords = deck.editingDose?.journalQuantity != null
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
        Box {
            FigureKeyboard(ui)
            GooseFigure(
                shown = shownAmount(ui), size = GooseFigureSize.Medium,
                modifier = Modifier.gooseMenuAnchor { ui.figureFrame = it }.testTag("log.figure"),
                supporting = supporting(ui, forecast, draw),
                unitMenu = if (form.doseUnknown || ownWords) null else unitAction(ui),
                edit = GooseAction("Amount", spoken = "Change the amount", enabled = !ui.frozen && !form.doseUnknown && !ownWords) { ui.isTyping = true },
            )
        }
        if (ui.showsUnits) UnitMenu(ui, pickUnit)
        if (ui.refusesDigits) Look(GooseFormatter.tooManyDigits)
        if (!form.doseUnknown && !ownWords && form.amountText.isNotBlank() && ui.quantity == null && !ui.isTyping) Look("Enter a number above 0")
        if (sameDose != null) GooseText(GooseFormatter.sameDose(sameDose.was, drawKept = draw.hasDraw), GooseType.Detail, color = GooseTheme.tokens.textPrimary)
        val vial = deck.formVial
        val lastDay = vial?.lastDay
        if (ui.isInjected && deck.formTakenFromVial && vial?.refusal == "expiredLot" && lastDay != null) {
            Look(GooseFormatter.takenFromExpired(vial.name, lastDay, ui.today))
        } else if (ui.isInjected && !form.doseUnknown && deck.drawIsCurrent) {
            was?.let { GooseFormatter.drawChanged(it, draw, ui.readout) }?.let { Look(it) }
        }
        if (ui.isInjected) draw.problem?.let { Look(it) }
        val usual = ui.log.usual
        if (!form.doseUnknown && form.amountText.isBlank() && usual != null && !ownWords) {
            Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S12), verticalAlignment = Alignment.CenterVertically) {
                GooseOption(
                    GooseFormatter.amount(usual.quantity.amount, usual.quantity.unit).text, chosen = false,
                    press = {
                        deck.takeAmount(usual.quantity)
                        ui.rulerBase = usual.quantity.amount
                    },
                    enabled = !ui.frozen,
                )
                GooseText(if (usual.isOwn) "Your usual dose" else "Usual in Goose", GooseType.Detail)
            }
        }
    }
}

@Composable
private fun Look(words: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8), modifier = Modifier.semantics(mergeDescendants = true) {}) {
        GooseNoteDot(GooseTone.Middle)
        GooseText(words, GooseType.Body, Modifier.alignByBaseline(), color = GooseTheme.tokens.textPrimary)
    }
}

private fun shownAmount(ui: LogDoseUi): GooseShown {
    val form = ui.form
    if (ui.deck.editingDose?.journalQuantity != null) return GooseShown.Value(ui.readout)
    if (form.doseUnknown || form.amountText.isBlank()) return GooseShown.Missing(GooseMissing.NotRecorded)
    // Nobody said in which unit yet, so none stands beside the number.
    if (ui.log.asksUnit) return GooseShown.Value(GooseReadout(ui.readout.parts.map { GooseReadoutPart(it.number) }))
    return GooseShown.Value(ui.readout)
}

private fun unitAction(ui: LogDoseUi): GooseAction {
    val asks = ui.log.asksUnit
    return GooseAction(
        if (asks) "Choose a unit" else ui.form.unit.symbol, spoken = "Unit, ${if (asks) "not chosen" else ui.form.unit.symbol}", enabled = !ui.frozen,
    ) {
        ui.isTyping = false
        ui.showsUnits = true
    }
}

/** Only the units that measure the compound, or its vial. Each says what the amount becomes in it. */
@Composable
private fun UnitMenu(ui: LogDoseUi, pickUnit: (DoseUnit) -> Unit) {
    val form = ui.form
    val quantity = if (ui.log.asksUnit) null else ui.quantity
    val units = ui.log.units.ifEmpty { listOf(form.unit) }
    val rows = units.map { unit ->
        val same = quantity?.takeIf { it.family == unit.family }?.convertTo(unit)?.let { GooseFormatter.amount(it.amount, unit).parts.first().number }
        GooseMenuRow(
            unit.name, unit.symbol, trailing = if (quantity == null) null else same ?: "Clears the amount",
            chosen = !ui.log.asksUnit && !form.doseUnknown && unit == form.unit,
        )
    } + GooseMenuRow("none", GooseFormatter.amountNotRecorded, detail = "Saves the dose with no number", chosen = form.doseUnknown)
    GooseMenu(
        rows, ui.figureFrame,
        select = { id ->
            val unit = DoseUnit.entries.firstOrNull { it.name == id }
            if (unit == null) ui.deck.leaveOutAmount() else if (ui.log.asksUnit || unit != form.unit) pickUnit(unit)
        },
        dismiss = { ui.showsUnits = false },
    )
}

/** The keyboard of a figure that is typed into. Nobody sees this field: what is typed stands in the figure. */
@Composable
private fun FigureKeyboard(ui: LogDoseUi) {
    val focus = remember { FocusRequester() }
    val manager = LocalFocusManager.current
    val text = ui.form.amountText
    var hadFocus by remember { mutableStateOf(false) }
    LaunchedEffect(ui.isTyping) { if (ui.isTyping) focus.requestFocus() else if (hadFocus) manager.clearFocus() }
    BasicTextField(
        value = TextFieldValue(text, TextRange(text.length)),
        onValueChange = { typed ->
            if (typed.text == text) return@BasicTextField
            // A change with too many digits is refused, so what stood there stays.
            val takes = GooseFormatter.takesDigits(typed.text, text)
            ui.refusesDigits = !takes
            if (takes) {
                ui.form.amountText = typed.text
                ui.rulerBase = ui.deck.form.parsedAmount
            }
        },
        modifier = Modifier.size(FigureFieldSize).alpha(FIGURE_FIELD_ALPHA).focusRequester(focus)
            .onFocusChanged {
                if (hadFocus && !it.isFocused) ui.isTyping = false
                hadFocus = it.isFocused
            }
            .semantics { contentDescription = "Amount" }.testTag("log.amount"),
        enabled = !ui.frozen,
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { ui.isTyping = false }),
    )
}

private val FigureFieldSize = 1.dp
private const val FIGURE_FIELD_ALPHA = 0.02f

/** For an injection always the draw: a level there could be read as an amount to draw. For anything else the level at bed. */
private fun supporting(ui: LogDoseUi, forecast: DoseForecast?, draw: GooseDraw): GooseSupporting? {
    if (ui.isInjected) return GooseSupporting.Draw(draw)
    if (ui.log.asksRoute || ui.form.doseUnknown || ui.deck.editingDose != null) return null
    if (!DoseForecast.isDrawn(ui.spec)) return GooseSupporting.Reading("Level at bed", GooseShown.Missing(GooseMissing.NoCurve))
    val bed = forecast?.bed ?: return null
    val level = forecast.atBed ?: return null
    val limit = forecast.limitOf(ui.spec)
    return GooseSupporting.Reading(
        if (isBedAssumed(ui)) GooseFormatter.levelTitleAt(bed, ui.zone) else GooseFormatter.levelTitle(bed, atBed = true, zone = ui.zone),
        GooseShown.Value(level), limit?.first, tone = limit?.second ?: GooseTone.None, toneAt = GooseTonePlace.Line,
    )
}

/** Nobody set a bedtime and too few nights are known for a usual one. The page then says "at 23:00", and the plot has no beam for bed. */
private fun isBedAssumed(ui: LogDoseUi): Boolean = ui.log.preview?.bedAssumed != null

/** The compound with the wearer's own half-life, where they gave one. */
private fun modelled(ui: LogDoseUi): PkCompoundSpec = LiveDosePreviewMath.effectiveBedtimeSpec(ui.spec, ui.form.loaded.overrides)

@Composable
private fun rememberForecast(ui: LogDoseUi): DoseForecast? {
    val form = ui.form
    val deck = ui.deck
    val quantity = ui.quantity
    val loaded = form.loaded
    val taken = if (deck.takenIsNow) ui.nowSec / 60L * 60L else deck.takenAtEpochSec
    val staged = deck.items
    // The bedtime of the day the dose is taken on. The one that was read with the sheet is of the sheet's day.
    val bed = ui.log.preview?.bedEpochSec
        ?: loaded.plannedBedtimeEpochSec?.takeIf { logicalDay(Instant.ofEpochSecond(taken).atZone(ui.zone)) == deck.selectedDate }
    val ready = ui.chosen && quantity != null && !ui.log.asksUnit && !ui.log.asksRoute && !deck.timeUnset && deck.editingDose == null &&
        // Without the strength of its vial nobody can say what a volume holds.
        quantity.family == ui.spec.unitFamily
    return remember(ready, form.selectedSpec, quantity, form.route, form.formulation, form.fedState, taken, staged, loaded, bed) {
        if (!ready || quantity == null) return@remember null
        val spec = modelled(ui)
        val existing = loaded.lookbackDoses.filter { dose ->
            (resolveCanonicalPkCompoundId(dose.compoundId, loaded.allCompounds) ?: dose.compoundId).equals(spec.id, ignoreCase = true) && !dose.doseUnknown
        }.mapNotNull { dose ->
            // A volume counts as what it held, by the strength of its own vial.
            val held = dose.heldMg?.let { DoseQuantity(it, DoseUnit.MG) } ?: DoseQuantity(dose.doseAmount, dose.doseUnit)
            if (held.family != spec.unitFamily) return@mapNotNull null
            PkDoseInput(dose.id, spec.id, held, dose.takenAtEpochSec, dose.route, dose.formulation, dose.fedState, false, dose.overrideHalfLifeHours)
        }
        // Doses of the same save are in the body too.
        val beside = staged.filterIsInstance<StagedIntakeItem.Dose>()
            .filter { it.compoundSpec.id.equals(spec.id, ignoreCase = true) && !it.doseUnknown && it.journalQuantity == null && it.quantity.family == spec.unitFamily }
            .map { PkDoseInput(it.key, spec.id, it.totalQuantity, taken, it.route, it.formulation, it.fedState, false, it.overrideHalfLifeHours) }
        DoseForecast.of(
            spec, existing + beside, PkDoseInput("preview", spec.id, quantity, taken, form.route, form.formulation, form.fedState),
            loaded.mealEpochsSec, bed, loaded.bodyContext,
        )
    }
}

@Composable
private fun Preview(ui: LogDoseUi, forecast: DoseForecast?) {
    if (ui.form.doseUnknown) {
        Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S16)) {
            Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                GooseText(GooseFormatter.amountNotRecorded, GooseType.RowTitle)
                GooseText("The dose is listed with its time. It adds no level, and it is never counted as zero.", GooseType.Body)
            }
            GooseButton("Enter an amount", GooseButtonKind.Secondary, enabled = !ui.frozen) {
                if (ui.deck.form.parsedAmount == null) ui.form.amountText = ""
                ui.form.doseUnknown = false
                ui.isTyping = true
            }
        }
        return
    }
    if (!DoseForecast.isDrawn(ui.spec)) {
        GooseText("There is no curve for this compound.", GooseType.Body)
        return
    }
    if (forecast == null) return
    val facts = ui.log.preview
    Column(Modifier.testTag("log.preview"), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
        edgeToEdge {
            GooseForecast(
                mark = markOf(ui.spec), measure = forecast.measure, without = forecast.without, with = forecast.with, start = forecast.start,
                end = forecast.end, zone = ui.zone, now = ui.nowSec, low = forecast.low, high = forecast.high, bed = forecast.bed.takeIf { !isBedAssumed(ui) }, byDay = forecast.byDay,
                line = forecast.line(ui.zone, ui.today), height = forecast.height(inStack = ui.deck.stackRows.isNotEmpty()),
            )
        }
        // What the curve rests on that nobody told Goose, and what it could not count. In the core's words.
        listOfNotNull(
            facts?.leftOut, forecast.bed?.takeIf { isBedAssumed(ui) }?.let { GooseFormatter.assumesBedtime(it, ui.zone) }, facts?.weightAssumed,
            ui.spec.estimateNote,
        )
            .forEach { GooseText(it, GooseType.Detail) }
    }
}

@Composable
private fun Ruler(ui: LogDoseUi) {
    val form = ui.form
    val usual = ui.log.usual?.quantity?.takeIf { it.family == form.unit.family }?.convertTo(form.unit)?.amount
    val step = rulerStep(ui.rulerBase ?: ui.deck.form.parsedAmount ?: usual ?: 1.0)
    GooseRuler(
        value = ui.deck.form.parsedAmount, tick = step / 5, buttonStep = step, range = (step / 5)..(step * 400), unit = form.unit.symbol,
        format = { GooseFormatter.amount(it, form.unit) }, modifier = Modifier.testTag("log.ruler"), enabled = !ui.frozen, spoken = "Amount",
    ) { next ->
        // The base is the amount the ruler started from, so its ticks do not change under the finger.
        if (ui.rulerBase == null) ui.rulerBase = ui.deck.form.parsedAmount ?: usual
        ui.isTyping = false
        form.amountText = exactAmountText(next)
    }
}

// ---- The rows ----

@Composable
private fun LogDoseRows(ui: LogDoseUi) {
    val form = ui.form
    val asks = ui.log.asksRoute
    val on = !ui.frozen && ui.deck.editingDose?.journalQuantity == null
    GooseListRow(
        title = "Route", detail = if (asks) GooseFormatter.usualRoute(ui.spec.defaultRoute) else null,
        kind = GooseRowKind.Link(if (asks) "Choose" else GooseFormatter.route(form.route)), inSheet = true, enabled = on, open = { ui.open("route") },
    )
    if (ui.isInjected) {
        GooseListRow(
            title = "Site", detail = siteDetail(ui),
            detailTone = if (siteRows(ui.log.sites, ui.today).any { it.code == form.selectedSiteCode && it.isResting }) GooseTone.Middle else GooseTone.None,
            kind = GooseRowKind.Link(GooseFormatter.site(form.selectedSiteCode) ?: "Not recorded"),
            inSheet = true, enabled = on, open = { ui.open("site") }, modifier = Modifier.testTag("capture.site"),
        )
        val (state, tone) = vialDetail(ui)
        GooseListRow(
            title = "Vial", detail = state, detailTone = tone, note = supplyNote(ui.deck.formVial?.note), kind = GooseRowKind.Link(vialWords(ui)),
            inSheet = true, enabled = on, open = { ui.open("vial") }, modifier = Modifier.testTag("capture.vial"),
        )
    }
    if (ui.deck.stackRows.isEmpty()) TakenRow(ui, 1)
    GooseListRow(
        title = "Note and more",
        kind = GooseRowKind.Link(
            GooseFormatter.noteAndMore(alsoSaved(ui.spec, form.formulation, form.fedState, ui.deck.form.overrideHalfLifeHours, form.noteText)),
        ),
        inSheet = true, enabled = !ui.frozen, open = { ui.open("options") },
    )
}

/** One row for all the doses of the save. */
@Composable
private fun TakenRow(ui: LogDoseUi, doses: Int) {
    val (words, detail) = ui.takenRow()
    GooseListRow(
        title = "Taken", detail = detail, kind = GooseRowKind.Link(GooseFormatter.takenTogether(words, doses)), inSheet = true, enabled = !ui.frozen,
        open = { ui.open("time") }, modifier = Modifier.testTag(CAPTURE_TAKEN_ROW_TAG),
    )
}

private fun siteDetail(ui: LogDoseUi): String? {
    val sites = ui.log.sites
    val site = ui.form.selectedSiteCode ?: return GooseFormatter.siteNext(sites?.suggested)
    if (sites == null) return null
    return sites.lastUsed[site]?.let { GooseFormatter.siteLastUsed(it, ui.today) } ?: SITE_NOT_USED
}

/** What a count cannot follow, beside that count. */
internal fun supplyNote(note: String?): String? = when (note) {
    "mayBeOff" -> "A dose with no known amount is not counted"
    "cannotFollow" -> "Doses take nothing off this count"
    else -> null
}

/** With several vials that can give the dose and none picked it asks: "No vial" is the wearer's own choice. */
private fun vialWords(ui: LogDoseUi): String = when {
    ui.form.selectedLotId != null -> ui.deck.formVial?.name ?: ui.form.selectedLotName ?: "Vial not found"
    ui.deck.asksWhichVial -> CHOOSE_A_VIAL
    else -> "No vial"
}

/** `Expired, use by Mon 14 Dec, 0.75 mg left` */
private fun expired(vial: DoseVial, today: LocalDate): String? {
    val unit = vial.unit ?: return null
    return vial.lastDay?.let { GooseFormatter.expiredWithLeft(it, GooseFormatter.amountLeft(vial.left, unit), today) }
}

/** It has the dot of what is wrong with the vial, and none while it can give the dose. */
private fun vialDetail(ui: LogDoseUi): Pair<String?, GooseTone> {
    val vials = ui.log.vials.all
    if (ui.form.selectedLotId != null) {
        if (ui.form.doseUnknown) return "Kept on the record, not drawn down" to GooseTone.None
        val vial = ui.deck.formVial ?: return null to GooseTone.None
        ui.vialRefusal?.let {
            return (if (it.refusal == "expiredLot") GooseFormatter.hasExpired(it.name) else GooseFormatter.tooLittleLeft(it.name)) to GooseTone.Low
        }
        if (vial.refusal == "expiredLot") expired(vial, ui.today)?.let { return it to GooseTone.Low }
        return (vial.closed?.let { GooseFormatter.closedOn(it, ui.today) }
            ?: vial.dosesLeft?.let { GooseFormatter.dosesLeft(it, vial.countedTo, ui.today) }) to GooseTone.None
    }
    val usable = vials.count { it.canGive && it.closed == null }
    if (usable > 0) return GooseFormatter.canBeUsed(usable) to GooseTone.None
    // Why there is none, by the vial that ran out last.
    val gone = vials.filter { it.refusal == "expiredLot" && it.lastDay != null }.maxByOrNull { it.lastDay!! }
    return gone?.lastDay?.let { GooseFormatter.vialExpired(gone.name, it, ui.today) } to GooseTone.Low
}

// ---- The panes ----

/** Each pane names its dose under its title, has one job, and takes the place of the sheet's middle and of its buttons. Nothing is saved from one. */
private fun logDosePane(ui: LogDoseUi, key: String): GooseCapturePane? = when (key) {
    "compounds" -> compoundsPane(ui)
    "custom" -> newCompoundPane(ui)
    "recipes" -> recipesPane(ui)
    "recipe-name" -> recipeNamePane(ui)
    "route" -> routePane(ui)
    "site" -> sitePane(ui)
    "vial" -> vialPane(ui)
    "time" -> takenPane(ui)
    "options" -> morePane(ui)
    "release" -> releasePane(ui)
    "food-state" -> foodPane(ui)
    "supply" -> resourcePane(ui, key, "Add vial")
    "schedule" -> resourcePane(ui, key, "Dose schedule")
    "half-life" -> resourcePane(ui, key, "Half-life")
    else -> null
}

private fun row(
    title: String, chosen: Boolean, detail: String? = null, note: String? = null, detailTone: GooseTone = GooseTone.None, pick: () -> Unit,
): @Composable () -> Unit = {
    GooseListRow(title = title, detail = detail, detailTone = detailTone, note = note, kind = GooseRowKind.Pick(chosen), inSheet = true, open = pick)
}

private fun choices(ui: LogDoseUi, title: String, rows: List<@Composable () -> Unit>, words: String? = null) = GooseCapturePane(
    title = title, back = ui::back, line = ui.paneLine, mark = ui.paneMark, content = words?.let { { GooseText(it, GooseType.Detail) } },
    sections = listOf(GooseSection { for (each in rows) each() }),
)

private fun routePane(ui: LogDoseUi): GooseCapturePane {
    val asks = ui.log.asksRoute
    val usual = if (asks) ui.spec.defaultRoute else null
    return choices(
        ui, "Route",
        (listOfNotNull(usual) + Route.entries.filter { it != usual }).map { route ->
            row(GooseFormatter.route(route), chosen = !asks && route == ui.form.route, detail = if (route == usual) "Usual in Goose" else null) {
                ui.deck.pickRoute(route)
                ui.back()
            }
        },
    )
}

private fun sitePane(ui: LogDoseUi): GooseCapturePane {
    val sites = ui.log.sites
    val rows = siteRows(sites, ui.today).map { site ->
        row(
            GooseFormatter.site(site.code) ?: site.code, chosen = ui.form.selectedSiteCode == site.code, detail = site.detail.ifEmpty { null },
            detailTone = if (site.isResting) GooseTone.Middle else GooseTone.None,
        ) {
            ui.form.selectSite(site.code, if (site.code == sites?.suggested) "acceptedSuggestion" else "userPicked")
            ui.back()
        }
    }
    val none = row("Not recorded", chosen = ui.form.selectedSiteCode == null, detail = "The dose is saved without a site") {
        ui.form.clearSite()
        ui.back()
    }
    return choices(ui, "Site", rows + none, words = "Longest rested first, all injections counted. A site rests for $SITE_REST_DAYS days.")
}

private fun vialPane(ui: LogDoseUi): GooseCapturePane {
    val form = ui.form
    val deck = ui.deck
    val vials = ui.log.vials.all
    val today = ui.today
    // The wearer's choice, or none, for this one dose.
    fun pick(vial: DoseVial?) {
        deck.pickVial(vial)
        // A time was asked for only because the dose came from an expired vial.
        if (deck.timeUnset && deck.selectedDate == today && form.slot == null) deck.takeNow()
        ui.refusedVialId = null
        ui.back()
    }
    // The record has to be able to say what happened. "Now" would say that the dose is still to be taken, so the time is set by hand.
    fun pickTaken(vial: DoseVial) {
        val asksTime = vial.refusal == "expiredLot" && deck.takenIsNow
        deck.pickVial(vial, taken = true)
        ui.refusedVialId = null
        ui.back()
        if (asksTime) {
            deck.askForTime()
            ui.open("time")
        }
    }
    val rows = vials.map { vial ->
        val detail = when (vial.refusal) {
            "expiredLot" -> expired(vial, today)
            "lotTooSmall" -> vial.unit?.let { GooseFormatter.hasTooLittle(GooseFormatter.amountLeft(vial.left, it, form.unit)) }
            // With no amount there is no draw, and the vial still goes on the record.
            else -> vial.draw?.detail ?: vial.withoutDraw().detail(null)
        }
        val left = vial.dosesLeft
        val note = when {
            !vial.canGive -> null
            vial.closed != null -> GooseFormatter.closedOn(vial.closed, today)
            left != null -> GooseFormatter.mixedRow(vial.mixed, left, vial.countedTo, today)
            else -> vial.mixed?.let { GooseFormatter.vialListed(ui.name, it, today) }
        }
        row(
            vial.name, chosen = vial.id == form.selectedLotId, detail = detail, note = note,
            detailTone = if (vial.refusal == null) GooseTone.None else GooseTone.Low,
        ) {
            when {
                vial.canGive -> pick(vial)
                vial.id == form.selectedLotId && deck.formTakenFromVial -> ui.back()
                else -> ui.refusedVialId = vial.id
            }
        }
    }
    val none = row(
        "No vial", chosen = form.selectedLotId == null && (form.lotTouched || vials.none { it.canGive }), detail = GooseFormatter.logsWithNoVial(ui.readout),
    ) { pick(null) }
    val refused = ui.refusedVialId?.let { id -> vials.firstOrNull { it.id == id } } ?: ui.vialRefusal
    // The vial the dose has already, when that one can give it, else the one to use first.
    val good = vials.filter { it.canGive && it.id != refused?.id }
    val other = good.firstOrNull { it.id == form.selectedLotId } ?: good.firstOrNull()
    return GooseCapturePane(
        title = "Vial", back = ui::back, line = ui.paneLine, mark = ui.paneMark,
        action = GooseAction("Add vial") { ui.open("supply") }, actionIcon = GooseIcon.Plus,
        card = refused?.let { vial ->
            {
                VialRefusalCard(
                    vial, ui.readout, ui.quantity, today, other, otherIsPicked = other != null && other.id == form.selectedLotId,
                    useOther = { other?.let(::pick) }, useNone = { pick(null) }, changeAmount = ui::changeAmount, taken = { pickTaken(vial) },
                )
            }
        },
        content = null,
        sections = listOf(
            GooseSection {
                for (each in rows) each()
                none()
            },
        ),
    )
}

private fun takenPane(ui: LogDoseUi): GooseCapturePane {
    val deck = ui.deck
    val isExpired = deck.formTakenFromVial && deck.formVial?.refusal == "expiredLot"
    val choice = when {
        deck.timeUnset -> null
        deck.takenIsNow -> GooseTimeChoice.Now
        else -> GooseTimeChoice.At(deck.takenAtEpochSec)
    }
    val start = choice ?: GooseTimeChoice.Unset("Set a time")
    val shown = ui.picked ?: start
    fun use(set: () -> Unit) {
        set()
        ui.picked = null
        ui.back()
    }
    val button = when (shown) {
        GooseTimeChoice.Now -> GooseAction("Use now") { use(deck::takeNow) }
        is GooseTimeChoice.At -> GooseAction(GooseFormatter.useTimeButton(ui.takenTime(shown.moment))) { use { deck.syncTakenAt(shown.moment) } }
        is GooseTimeChoice.Unset -> GooseAction(shown.asks, enabled = false) {}
    }
    return GooseCapturePane(
        title = "Taken", back = ui::back, line = ui.paneLine, mark = ui.paneMark,
        footer = { GooseSheetFooter(lines = emptyList(), buttons = listOf(GooseSheetButton(button, GooseButtonKind.Main))) },
        content = {
            val moment = (shown as? GooseTimeChoice.At)?.moment
            // Why the vial of the dose cannot have given it at that time. One that is expired or too empty then has its own way forward, on its pane.
            val problem by produceState<String?>(null, moment) { value = moment?.let { deck.vialProblemAt(it) } }
            GooseTimePicker(
                choice = start, day = deck.selectedDate, today = ui.today, zone = ui.zone, now = ui.nowSec,
                listedUnder = { logicalDay(Instant.ofEpochSecond(it).atZone(ui.zone)) }, change = { ui.picked = it }, problem = problem,
                offersNow = deck.selectedDate == ui.today && !isExpired && deck.editingDose == null, savesWith = "Log",
                formatMoment = ui::takenTime,
            )
        },
    )
}

private fun morePane(ui: LogDoseUi): GooseCapturePane = GooseCapturePane(
    title = "Note and more", back = ui::back, line = ui.paneLine, mark = ui.paneMark,
    content = {
        GooseField("Note", ui.form.noteText, change = { ui.form.noteText = it }, kind = GooseFieldKind.Sentence, id = "log.note")
    },
    sections = if (ui.deck.editingDose?.journalQuantity != null) emptyList() else listOf(
        GooseSection {
            GooseListRow(title = "Release", kind = GooseRowKind.Link(words(ui.form.formulation)), inSheet = true, open = { ui.open("release") })
            GooseListRow(title = "With food", kind = GooseRowKind.Link(words(ui.form.fedState)), inSheet = true, open = { ui.open("food-state") })
        },
    ),
)

private fun releasePane(ui: LogDoseUi) = choices(
    ui, "Release",
    Formulation.entries.map { form ->
        row(words(form), chosen = ui.form.formulation == form) {
            ui.form.formulation = form
            ui.back()
        }
    },
)

private fun foodPane(ui: LogDoseUi) = choices(
    ui, "With food",
    listOf(FedState.AUTO, FedState.FED, FedState.FASTED).map { state ->
        row(words(state), chosen = ui.form.fedState == state, detail = if (state == FedState.AUTO) "By the meals you logged around it" else null) {
            ui.form.fedState = state
            ui.back()
        }
    },
)

/** As the line above the button says it. */
private fun words(form: Formulation): String = if (form == Formulation.IMMEDIATE_RELEASE) "Immediate release" else "Extended release"

private fun words(state: FedState): String = when (state) {
    FedState.AUTO -> "From your meals"
    FedState.FED -> "With food"
    FedState.FASTED -> "On an empty stomach"
}

/** The forms of a vial, a program and a half-life. They are pages of their own later, and until then they open here as they are. */
private fun resourcePane(ui: LogDoseUi, key: String, title: String): GooseCapturePane {
    val deck = ui.deck
    return GooseCapturePane(
        title = title, back = deck::leaveForm, line = ui.name.takeIf { ui.chosen }, mark = ui.paneMark,
        content = {
            CompositionLocalProvider(LocalSheetCommitPolicy provides SheetCommitPolicy(deck.sessionId, deck.canCommit)) {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
                    DoseDeckResources(
                        key = key, controller = deck.doseController, date = deck.selectedDate, zone = deck.zone, actions = deck.editActions,
                        answerReminders = deck.answerReminders, editingSchedule = deck.editingSchedule, pop = deck::pop,
                        leaveForm = deck::leaveForm, onLossQuestion = { deck.log.programLossQuestion = it },
                        onEdited = { deck.log.isFormTyped = it },
                    )
                }
            }
        },
    )
}

// ---- The footer and the questions ----

@Composable
private fun LogDoseFooter(ui: LogDoseUi) {
    val deck = ui.deck
    val form = ui.form
    val whole = ui.chosen && deck.asks == null && deck.doseProblem == null && deck.validDose
    val doses = deck.savingDoses()
    val isStack = deck.stackRows.any { !it.isRemoved }
    // While the core reads the draw of a new amount, the lines that stand here are the old ones and the button is off.
    val current = deck.drawIsCurrent
    val lines = remember(deck) { mutableStateOf<List<String>>(emptyList()) }
    val now = when {
        !(whole || isStack && !ui.chosen) || deck.trayWaits || deck.timeUnset || deck.timeBlock != null -> emptyList()
        current && doses.all { it.dose.lotId == null || it.draw != null } -> savedLines(ui)
        else -> lines.value
    }
    SideEffect { lines.value = now }
    val add = if (deck.editingDose != null || !ui.chosen) null else {
        GooseSheetButton(
            GooseAction(if (isStack) "Add another" else "Add to stack", enabled = whole && !ui.frozen) {
                ui.isTyping = false
                deck.stageDoseItem()
                ui.rulerBase = null
            },
            GooseButtonKind.Secondary,
        )
    }
    GooseSheetFooter(
        lines = if (deck.partialCapture == null) now else emptyList(),
        buttons = listOfNotNull(add, GooseSheetButton(mainAction(ui, current), GooseButtonKind.Main)),
        modifier = Modifier.testTag(CAPTURE_LOG_TAG),
        problem = (deck.writeState as? DoseWriteState.Failed)?.reason ?: deck.statusError ?: deck.partialCapture?.receipt?.summaryLabel,
        retry = deck.partialCapture?.let { partial ->
            GooseAction("Undo") {
                ui.scope.launch { if (captureIsCompensated(partial.receipt.undo(enforceWindow = false))) deck.retryPartialCapture() }
            }
        },
        working = deck.busy,
    )
}

/** What the button does, or while it is off the first thing that is missing. */
private fun mainAction(ui: LogDoseUi, current: Boolean): GooseAction {
    val deck = ui.deck
    val form = ui.form
    fun off(words: String) = GooseAction(words.removeSuffix("."), enabled = false) {}
    val waiting = deck.items.firstOrNull { deck.log.staged[it.key]?.asksVial == true }
    val rowProblem = deck.items.firstNotNullOfOrNull { item ->
        deck.problemOf(item.key)?.let { why -> "${(item as? StagedIntakeItem.Dose)?.name}: $why" }
    }
    val refused = deck.log.refusedVial
    val isStack = deck.stackRows.any { !it.isRemoved }
    val foods = deck.items.any { it is StagedIntakeItem.Food }
    // The way forward of a vial that cannot give the dose is on its pane, so the button opens it.
    if (!ui.frozen && ui.chosen && deck.asks == null && ui.vialRefusal != null) return GooseAction(CHOOSE_A_VIAL) { ui.open("vial") }
    // A dose of the stack goes on the form again, because only the form has the pane.
    if (!ui.frozen && waiting != null && (!ui.chosen || deck.asks == null)) {
        return GooseAction(CHOOSE_A_VIAL) { if (deck.setAgain(waiting.key)) ui.open("vial") }
    }
    if (ui.chosen || !isStack && !foods) deck.asks?.let { return off(it) }
    if (rowProblem != null) return off(rowProblem)
    if (deck.timeUnset) return off("Choose a time")
    deck.timeBlock?.let { return off(it) }
    if (ui.chosen) deck.doseProblem?.let { return off(it) }
    if (!ui.frozen && refused != null) {
        return GooseAction("Check a vial") {
            ui.isTyping = false
            ui.asksIfTaken = refused
        }
    }
    deck.saveRefusal?.let { return off(it) }
    val label = when {
        deck.editingDose != null -> "Save dose"
        foods -> IntakeStagingReducer.formatPrimaryCtaLabel(deck.itemsToSave)
        else -> logLabel(ui)
    }
    return GooseAction(label, enabled = deck.canCommit && current && form.largeAmounts.isEmpty()) {
        ui.isTyping = false
        val loss = deck.stackLoss
        if (loss != null) ui.stackLoss = loss else deck.commit()
    }
}

private fun logLabel(ui: LogDoseUi): String {
    val doses = ui.deck.savingDoses()
    return if (doses.size == 1) GooseFormatter.button(GooseDoseAction.Log, doses.single().dose.readout) else GooseFormatter.button(GooseDoseAction.Log, doses.size)
}

/** What the sheet asks before it goes on. Each takes the place of the footer, and the safe answer is the main button. */
@Composable
private fun question(ui: LogDoseUi): GooseSheetQuestion? {
    val deck = ui.deck
    val large = ui.form.largeAmounts
    val one = large.singleOrNull()
    val usualDraw by produceState<GooseDraw?>(null, one) { value = one?.takeIf { it.onForm }?.let { deck.drawFor(it.usual) } }
    val keep = "Keep editing"
    fun pair(other: GooseAction, kind: GooseButtonKind, main: GooseAction) =
        listOf(GooseSheetButton(other, kind), GooseSheetButton(main, GooseButtonKind.Main))
    if (deck.path.lastOrNull() == "discard" && deck.log.leavesForm != null) {
        val isProgram = "schedule" in deck.path
        return GooseSheetQuestion(
            title = if (isProgram) deck.log.programLossQuestion else "Discard this vial?", sentences = listOf("It is not saved yet."),
            buttons = pair(GooseAction("Discard") { deck.discardDraft() }, GooseButtonKind.Destructive, GooseAction(keep) { deck.keepDraft() }),
        )
    }
    if (deck.path.lastOrNull() == "discard") {
        val doses = maxOf(1, deck.savingDoses().size)
        val vials = deck.savingDoses().filter { it.dose.lotId != null }.mapNotNull { it.draw?.vial }.distinct()
        return GooseSheetQuestion(
            title = if (deck.editingDose != null) "Close without saving?" else "Close without logging?",
            sentences = listOf(
                if (deck.editingDose != null) "$keep leaves everything as you typed it. Discard drops your changes. The saved dose has not changed."
                else GooseFormatter.closeWithoutLogging(doses, vials),
            ),
            buttons = pair(
                GooseAction(if (deck.editingDose != null) "Discard changes" else GooseFormatter.discardButton(doses)) { deck.discardDraft() },
                GooseButtonKind.Destructive, GooseAction(keep) { deck.keepDraft() },
            ),
        )
    }
    if (large.isNotEmpty()) {
        val titles = large.map { GooseFormatter.timesUsual(GooseFormatter.amount(it.typed.amount, it.typed.unit), it.times) }
        val typedDraw = deck.formDraw.takeIf { one?.onForm == true && it.hasDraw }
        return GooseSheetQuestion(
            title = titles.singleOrNull() ?: GooseFormatter.severalFarAbove(large.size),
            sentences = (if (large.size > 1) titles else emptyList()) + "Nothing is logged yet.",
            compare = if (one == null) emptyList() else listOf(
                GooseSheetCompare("Usual", GooseShown.Value(GooseFormatter.amount(one.usual.amount, one.usual.unit)), usualDraw?.takeIf { it.hasDraw }?.sentence),
                GooseSheetCompare("Typed now", GooseShown.Value(GooseFormatter.amount(one.typed.amount, one.typed.unit)), typedDraw?.sentence),
            ),
            saved = savedLines(ui),
            buttons = pair(
                GooseAction(if (deck.editingDose != null) "Save dose" else logLabel(ui)) { deck.logLargeAmounts() }, GooseButtonKind.Secondary,
                GooseAction("Change amount") {
                    ui.form.largeAmounts = emptyList()
                    if (large.any { it.onForm }) ui.changeAmount()
                },
            ),
        )
    }
    ui.stackLoss?.let { loss ->
        return GooseSheetQuestion(
            title = loss.title, sentences = listOf(loss.message), saved = savedLines(ui),
            buttons = pair(
                GooseAction(loss.confirm) {
                    ui.stackLoss = null
                    deck.commit()
                },
                GooseButtonKind.Destructive, GooseAction(keep) { ui.stackLoss = null },
            ),
        )
    }
    ui.asksIfTaken?.let { vial ->
        return GooseSheetQuestion(
            title = GooseFormatter.takenQuestion(vial.name),
            sentences = listOf(vial.why, "The count of a vial is Goose's estimate. Nothing is logged yet."),
            buttons = pair(
                GooseAction(GooseFormatter.tookFromButton(vial.name)) {
                    ui.asksIfTaken = null
                    deck.confirmTaken(vial.lotId)
                },
                GooseButtonKind.Secondary, GooseAction(keep) { ui.asksIfTaken = null },
            ),
        )
    }
    return null
}
