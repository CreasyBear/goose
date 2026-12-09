package com.noop.ui.biohack

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import com.noop.biohack.DoseEvent
import com.noop.biohack.Pk24hSnapshot
import com.noop.biohack.PkInventoryItem
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.pk.PkCurveResult
import com.noop.biohack.pk.PkEngine
import com.noop.data.NamedWeekRange
import com.noop.ui.HapticPrefs
import com.noop.ui.designsystem.GooseCompoundColors
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.designsystem.GooseKeyValueRow
import com.noop.ui.designsystem.PkWaterfallLaneModel
import com.noop.ui.designsystem.GooseMajorInstrument
import com.noop.ui.designsystem.GoosePlotHeight
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseStatCell
import com.noop.ui.designsystem.GooseStatStrip
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseTokens
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.rememberGooseDateFormats
import com.noop.ui.designsystem.GooseVerticalWaterfallChart
import com.noop.ui.designsystem.GooseWaterfallStateHolder
import com.noop.ui.designsystem.PkVerticalWaterfallModel
import com.noop.ui.designsystem.PkWaterfallMoveEffect
import com.noop.ui.designsystem.PkWaterfallMoveEvent
import com.noop.ui.designsystem.field.FieldFocusState
import com.noop.ui.designsystem.field.PkFieldBuilder
import com.noop.ui.designsystem.field.PkFieldMilestone
import com.noop.ui.designsystem.field.PkFieldSeries
import com.noop.ui.designsystem.field.PkMilestoneKind
import com.noop.ui.designsystem.field.SpectralField
import com.noop.ui.glossary.GooseGlossary
import com.noop.ui.formatDayLabel
import com.noop.ui.goose.goosePressable
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal fun LazyListScope.substancesDayItems(
    activeDate: LocalDate,
    isToday: Boolean,
    zone: ZoneId,
    dates: GooseDateFormats,
    uiState: SubstancesUiState,
    snap24h: Pk24hSnapshot?,
    sortedTodayDoses: List<DoseEvent>,
    carriedEntries: List<PkCarriedEntry>,
    lowSupplyItems: List<PkInventoryItem>,
    scheduledSuggestions: List<PkScheduledDoseSuggestion>,
    onOpenDoseDetail: ((doseId: String, epochDay: Long) -> Unit)?,
    onOpenWeek: ((LocalDate) -> Unit)?,
    onOpenPage: (GoosePkTab, LocalDate) -> Unit,
    onOpenSheet: (PkSheetRequest) -> Unit,
    onConfirmScheduled: (PkScheduledDoseSuggestion) -> Unit,
) {
    if (snap24h != null) {
        item(key = "pk_entries_section", contentType = "entries") {
            val tokens = GooseTheme.tokens
            GooseSection(
                title = "Entries",
                trailingDoor = "Presets",
                onTrailingClick = { onOpenSheet(PkSheetRequest(mode = PkSheetMode.LOG_DOSE, supplyTab = PkReconstitutionSheetTab.VIAL_U100)) },
            ) {
                if (sortedTodayDoses.isEmpty() && carriedEntries.isEmpty()) {
                    Text("No entries on ${formatDayLabel(activeDate)}.", style = GooseType.Body.copy(color = tokens.contentSecondary))
                }
                sortedTodayDoses.forEach { dose ->
                    val srcLabel = com.noop.ui.glossary.GooseSourceLabel.doseSourceLabel(dose.sourceKind, dose.userModified)
                    val meta = buildList {
                        if (dose.journalQuantity == null) add(dose.route.label)
                        if (srcLabel != null) add(srcLabel)
                        val note = dose.note.trim()
                        if (note.isNotEmpty() && !note.equals(srcLabel, ignoreCase = true)) add(note)
                    }.joinToString(" · ").ifEmpty { null }
                    val cid = resolveCanonicalPkCompoundId(dose.compoundId, snap24h.allCompounds) ?: dose.compoundId
                    GooseRecordRow(
                        title = formatConsumerDoseTitle(dose),
                        subtitle = meta,
                        timeText = dates.time(dose.takenAtEpochSec, zone),
                        leadingDotColor = GooseCompoundColors.forCompound(cid, tokens),
                        showChevron = onOpenDoseDetail != null,
                        onClick = {
                            if (onOpenDoseDetail != null) onOpenDoseDetail(dose.id, activeDate.toEpochDay())
                            else onOpenSheet(PkSheetRequest(mode = PkSheetMode.LOG_DOSE, editingDose = dose))
                        },
                    )
                }
                carriedEntries.forEach { carried ->
                    GooseRecordRow(
                        title = carried.name,
                        subtitle = carried.subtitle,
                        leadingDotColor = GooseCompoundColors.forCompound(carried.dose.compoundId, tokens),
                        trailingText = carried.amount,
                        showChevron = onOpenDoseDetail != null,
                        onClick = onOpenDoseDetail?.let { open -> { open(carried.dose.id, carried.shotDay.toEpochDay()) } },
                    )
                }
            }
        }
    }
    if (lowSupplyItems.isNotEmpty()) {
        item(key = "pk_low_supply_day", contentType = "pk_low_supply") {
            LowSupplyBlock(lowSupplyItems, snap24h?.allCompounds ?: PkCompoundCatalog.ALL) { cid ->
                onOpenSheet(PkSheetRequest(mode = PkSheetMode.LOG_DOSE, compoundId = cid, supplyTab = PkReconstitutionSheetTab.SUPPLY))
            }
        }
    }
    if (scheduledSuggestions.isNotEmpty() && snap24h != null && isToday) {
        item(key = "pk_24h_sched_day", contentType = "pk_sched_banner") {
            ScheduledSuggestionsBlock(scheduledSuggestions, onConfirmScheduled)
        }
    }
    val onsetWaterfall = uiState.waterfall
    if (snap24h != null && onsetWaterfall != null) {
        val levels = GoosePkVerticalWaterfallMath.sleepOnsetLevels(onsetWaterfall, zone)
        val lowestHr = pkLowestHrRowText(snap24h)
        val lastMeal = snap24h.nocturnalNadir.lastMealEpochSec?.let { ts ->
            dates.time(ts, zone) + (snap24h.nocturnalNadir.mealTimingSource?.label?.let { " · $it" } ?: "")
        }
        if (levels.isNotEmpty() || lowestHr != null || lastMeal != null) {
            item(key = "pk_sleep_onset", contentType = "pk_day_rows") {
                GooseSection(
                    title = if (onsetWaterfall.bedtimeIsMeasured) "At sleep onset" else "At planned bedtime",
                    trailingDoor = onsetWaterfall.bedtimeEpochSec?.let { dates.time(it, zone) },
                ) {
                    levels.forEach { (lane, level) -> GooseKeyValueRow(key = lane.compoundName, value = level) }
                    lowestHr?.let { GooseKeyValueRow(key = "Lowest overnight HR", value = it) }
                    lastMeal?.let { GooseKeyValueRow(key = "Last meal", value = it, showRule = false) }
                }
            }
        }
    }
    if (uiState.overlapNotes.isNotEmpty()) {
        item(key = "pk_24h_overlap_notes", contentType = "pk_overlap_notes") {
            GooseSection(title = "Notes") {
                uiState.overlapNotes.forEach { note ->
                    val span = dates.time(note.overlapStartEpochSec, zone) + "–" + dates.time(note.overlapEndEpochSec, zone)
                    GooseRecordRow(
                        title = note.compoundIds.joinToString(" + ") { id ->
                            formatConsumerCompoundName(id, snap24h?.allCompounds?.firstOrNull { it.id == id }?.name ?: id)
                        }.ifEmpty { note.headline },
                        trailingText = span,
                        showChevron = false,
                    )
                }
            }
        }
    }
    item(key = "pk_day_more_rows", contentType = "pk_day_rows") {
        val week = NamedWeekRange.containing(activeDate, zone)
        val monthStart = YearMonth.from(activeDate).atDay(1)
        val monthEnd = YearMonth.from(activeDate).atEndOfMonth()
        fun entriesBetween(from: LocalDate, to: LocalDate) = uiState.allDoses.count {
            Instant.ofEpochSecond(it.takenAtEpochSec).atZone(zone).toLocalDate() in from..to
        }
        val compoundCount = uiState.allDoses.map {
            resolveCanonicalPkCompoundId(it.compoundId, snap24h?.allCompounds ?: PkCompoundCatalog.ALL) ?: it.compoundId
        }.distinct().size.toString()
        GooseStatStrip(
            listOfNotNull(
                onOpenWeek?.let { GooseStatCell("Week", entriesBetween(week.monday, week.monday.plusDays(6L)).toString(), "entries", onClick = { it(activeDate) }) },
                GooseStatCell("30–90 days", entriesBetween(activeDate.minusDays(29L), activeDate).toString(), "entries", onClick = { onOpenPage(GoosePkTab.MG_OVERLAY_30_90, activeDate) }),
                GooseStatCell("Calendar", entriesBetween(monthStart, monthEnd).toString(), "this month", onClick = { onOpenPage(GoosePkTab.CALENDAR, activeDate) }),
                GooseStatCell("Library", compoundCount, "compounds", onClick = { onOpenPage(GoosePkTab.LEDGER_SCHEDULES, activeDate) }),
            ),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SubstancesDayMajor(
    loading: Boolean,
    model: PkVerticalWaterfallModel?,
    snapshot: Pk24hSnapshot?,
    selectedIds: Set<String>,
    onToggle: (String?) -> Unit,
    holder: GooseWaterfallStateHolder,
    zone: ZoneId,
    nextScheduled: PkScheduledDoseSuggestion?,
    showEstimateDetails: Boolean,
    onToggleEstimateDetails: () -> Unit,
    onOpenDose: ((String) -> Unit)?,
) {
    val tokens = GooseTheme.tokens
    val context = LocalContext.current
    val hapticsEnabled = remember(context) { HapticPrefs.enabled(context, HapticPrefs.LIVE_SESSION) }

    if (loading || model == null || snapshot == null) {
        GooseMajorInstrument(
            kicker = GooseGlossary.ON_BOARD,
            value = "—",
            plot = { mod ->
                Box(mod, contentAlignment = Alignment.CenterStart) {
                    Text("Loading curves…", style = GooseType.Caption.copy(color = tokens.contentTertiary))
                }
            },
        )
        return
    }

    val doses = snapshot.todayDoses
    val bedHeadline = GoosePkVerticalWaterfallMath.bedtimeHeadlineRounded(model)
    val entryCount = "${doses.size} ${if (doses.size == 1) "entry" else "entries"}"
    val hasUnrecorded = doses.any { it.doseUnknown } || snapshot.curvesByCompoundId.values.any { it.hasUnknownPkDose() }
    val caveat = model.disclaimer
    val fontScale = LocalDensity.current.fontScale.coerceAtLeast(1f)
    // Scale plot headroom linearly with fontSize scale so evening ticks (e.g. 8:00 PM) and Meal callouts never drop at 1.3x.
    val targetPlotDp = (400f * fontScale).coerceIn(400f, 520f)
    val fittedModel = remember(model, zone, targetPlotDp) {
        GoosePkVerticalWaterfallMath.fitModelToMajorViewport(model, zone, targetPlotHeightDp = targetPlotDp)
    }
    val fieldSeries = remember(snapshot, model, tokens) {
        buildSubstancesDayFieldSeries(snapshot = snapshot, model = model, tokens = tokens)
    }
    val fieldFocus = remember(snapshot.day) { mutableStateOf(FieldFocusState()) }
    val dates = rememberGooseDateFormats()
    val onBoardCount = remember(snapshot, model, model?.nowEpochSec) {
        countActiveOnBoardCompounds(snapshot, model, model?.nowEpochSec)
    }

    GooseMajorInstrument(
        kicker = bedHeadline?.first?.let { "$it at bedtime" } ?: GooseGlossary.ON_BOARD,
        value = bedHeadline?.second ?: doses.size.toString(),
        unit = if (bedHeadline != null) "est." else null,
        allowIntrinsicPlotHeight = true,
        contextLine = "$entryCount · $onBoardCount on board",
        plot = { plotMod ->
            Column(modifier = plotMod) {
                nextScheduled?.let { sched ->
                    Text(
                        text = "Next: ${formatConsumerCompoundName(sched.compoundId, sched.compoundName)} ${sched.quantity.formatCompact()} · ${sched.dueLabel}",
                        style = GooseType.Caption.copy(color = tokens.contentSecondary),
                        maxLines = 2,
                    )
                    Spacer(Modifier.height(GooseSpacing.S8))
                }
                if (fieldSeries.channels.isNotEmpty()) {
                    val spanSec = (fieldSeries.windowEndEpochSec - fieldSeries.windowStartEpochSec)
                        .coerceAtLeast(1L).toFloat()
                    val nowFraction = model.nowEpochSec
                        ?.takeIf { it in fieldSeries.windowStartEpochSec..fieldSeries.windowEndEpochSec }
                        ?.let { ((it - fieldSeries.windowStartEpochSec) / spanSec).coerceIn(0f, 1f) }
                        ?: -1f
                    val bedtimeFraction = model.bedtimeEpochSec
                        ?.takeIf { it in fieldSeries.windowStartEpochSec..fieldSeries.windowEndEpochSec }
                        ?.let { ((it - fieldSeries.windowStartEpochSec) / spanSec).coerceIn(0f, 1f) }
                        ?: -1f

                    Column(modifier = Modifier.fillMaxWidth()) {
                        SpectralField(
                            series = fieldSeries,
                            focus = fieldFocus,
                            nowFraction = nowFraction,
                            bedtimeFraction = bedtimeFraction,
                            modifier = Modifier.fillMaxWidth().height(GoosePlotHeight.Compact.dp),
                            onFocusChange = { fieldFocus.value = it },
                        )
                        Spacer(Modifier.height(GooseSpacing.S4))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = dates.time(fieldSeries.windowStartEpochSec, zone),
                                style = GooseType.Coordinate,
                                color = tokens.contentTertiary,
                                maxLines = 1,
                                modifier = Modifier.weight(1f),
                            )
                            val rightLabel = model.bedtimeEpochSec
                                ?.takeIf { it in (fieldSeries.windowStartEpochSec + 10_800L)..fieldSeries.windowEndEpochSec }
                                ?.let { "${if (model.bedtimeIsMeasured) "Sleep" else "Bedtime"} ${dates.time(it, zone)}" }
                                ?: dates.time(fieldSeries.windowEndEpochSec, zone)
                            Text(
                                text = rightLabel,
                                style = GooseType.Coordinate,
                                color = tokens.contentTertiary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    Spacer(Modifier.height(GooseSpacing.S8))
                }
                if (!fittedModel.isEmpty) {
                    GooseVerticalWaterfallChart(
                        model = fittedModel,
                        zone = zone,
                        holder = holder,
                        modifier = Modifier.fillMaxWidth(),
                        selectedCompoundIds = selectedIds,
                        onPreviewMove = { doseId, epoch ->
                            GoosePkVerticalWaterfallMath.previewMovedDose(fittedModel, snapshot, doseId, epoch, zone, Instant.now().epochSecond)
                        },
                        moveBoundsForDose = { doseId ->
                            snapshot.todayDoses.firstOrNull { it.id == doseId }?.let { GoosePkVerticalWaterfallMath.resolveMoveBounds(fittedModel, it, zone) }
                        },
                        hapticsEnabled = hapticsEnabled,
                        showModelLegend = false,
                        overlaid = true,
                        readoutBelow = true,
                        onOpenDose = onOpenDose,
                    )
                } else if (fieldSeries.channels.isEmpty()) {
                    Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.CenterStart) {
                        Text("No active compounds on board.", style = GooseType.Body.copy(color = tokens.contentSecondary))
                    }
                }
            }
        },
        readout = if (model.lanes.isNotEmpty()) {
            {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                    verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                ) {
                    model.lanes.forEach { lane ->
                        val dimmed = selectedIds.isNotEmpty() && lane.compoundId !in selectedIds
                        Row(
                            // Text-height rows: Compose widens a small pressable's hit bounds to 48 dp without adding layout height.
                            modifier = Modifier.goosePressable(pressedScale = 0.97f, role = Role.Button) {
                                onToggle(if (selectedIds == setOf(lane.compoundId)) null else lane.compoundId)
                            },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = formatPkChipLabel(lane.compoundId, lane.compoundName) + lanePeakLabel(lane)?.let { " peak\u00A0$it" }.orEmpty(),
                                style = GooseType.Caption,
                                color = if (dimmed) tokens.contentTertiary else GooseCompoundColors.forCompound(lane.compoundId, tokens),
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
        } else null,
        source = if (!model.isEmpty) pkWaterfallFootnote(caveat.takeIf { showEstimateDetails }, hasUnrecorded) else null,
        modifier = if (caveat != null) Modifier.goosePressable(role = Role.Button, onClick = onToggleEstimateDetails) else Modifier,
    )
}

@Composable
internal fun SubstancesWaterfallMovePrompt(
    moveHolder: GooseWaterfallStateHolder,
    snap24h: Pk24hSnapshot?,
    zone: ZoneId,
    dates: GooseDateFormats,
    onCommitMove: (updatedDose: DoseEvent, hm: String, compoundName: String) -> Unit,
) {
    val preview = moveHolder.preview ?: return
    if (moveHolder.move.isDragging || preview.previewEpochSec != moveHolder.move.previewEpochSec) return
    val tokens = GooseTheme.tokens
    val previewHm = dates.time(preview.previewEpochSec, zone)
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("${preview.lane.compoundName} · $previewHm", style = GooseType.Caption.copy(color = tokens.contentPrimary))
        Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
            GooseTextDoor("Reset", onClick = { moveHolder.dispatch(PkWaterfallMoveEvent.Reset) })
            GooseTextDoor("Save", onClick = {
                val effect = moveHolder.dispatch(PkWaterfallMoveEvent.ConfirmSave(Instant.now().epochSecond, preview.canCommit))
                if (effect is PkWaterfallMoveEffect.CommitDoseTime) {
                    val dose = snap24h?.todayDoses?.firstOrNull { it.id == effect.doseId } ?: return@GooseTextDoor
                    val hm = dates.time(effect.newEpochSec, zone)
                    val updated = dose.copy(takenAtEpochSec = effect.newEpochSec, utcOffsetSeconds = zone.rules.getOffset(Instant.ofEpochSecond(effect.newEpochSec)).totalSeconds)
                    onCommitMove(updated, hm, preview.lane.compoundName)
                }
            })
        }
    }
}

@Composable
internal fun SubstancesUndoFooter(
    receipt: UndoableCommitReceipt,
    onUndone: () -> Unit,
    onExpired: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var undoing by remember(receipt.receiptId) { mutableStateOf(false) }
    Box(modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8)) {
        IntakeUndoHost(
            receipt = receipt,
            undoInFlight = undoing,
            onUndo = {
                if (undoing) return@IntakeUndoHost
                undoing = true
                scope.launch {
                    val outcome = try {
                        if (receipt.needsFinish) receipt.finish() else receipt.undo()
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Exception) {
                        null
                    }
                    if (outcome is IntakeUndoResult.Undone || outcome is IntakeUndoResult.Recovered) {
                        onUndone()
                    } else if (outcome !is IntakeUndoResult.Failed) {
                        onExpired()
                    }
                    undoing = false
                }
            },
            onExpired = onExpired,
        )
    }
}

private const val DAY_FIELD_WINDOW_SEC: Long = 86_400L

/**
 * Builds the unified 24-hour [PkFieldSeries] from [Pk24hSnapshot] using [PkFieldBuilder.buildDayWindowSeries],
 * keeping long-acting depots and fast clearers on a single normalized shared axis.
 */
/**
 * Counts compounds that are genuinely on board at [nowEpochSec]: at least one already-taken dose
 * (`takenAtEpochSec <= nowEpochSec`) and an active level `> 0` evaluated strictly from taken doses
 * (never future scheduled doses later in the day).
 */
internal fun countActiveOnBoardCompounds(
    snapshot: Pk24hSnapshot?,
    model: PkVerticalWaterfallModel?,
    nowEpochSec: Long?,
): Int {
    if (snapshot == null) return 0
    val evalNow = nowEpochSec ?: return model?.lanes?.size ?: 0
    val specsById = snapshot.allCompounds.associateBy { it.id }
    return snapshot.curvesByCompoundId.count { (cid, curve) ->
        val spec = specsById[cid] ?: return@count false
        val allInputs = snapshot.doseInputsByCompoundId[cid].orEmpty().ifEmpty {
            snapshot.todayDoses
                .filter {
                    (resolveCanonicalPkCompoundId(it.compoundId, snapshot.allCompounds) ?: it.compoundId)
                        .equals(cid, ignoreCase = true)
                }
                .map { it.toPkDoseInput() }
        }
        val takenDoses = allInputs.filter {
            !it.doseUnknown && it.takenAtEpochSec <= evalNow && it.quantity.toCanonical() > 0.0
        }
        if (takenDoses.isEmpty()) return@count false
        when (curve) {
            is PkCurveResult.SystemicMassCurve -> {
                val evaluated = PkEngine.evaluateCurve(
                    compound = spec,
                    doses = takenDoses,
                    startEpochSec = evalNow,
                    endEpochSec = evalNow + 60L,
                    stepSec = 60L,
                    bodyContext = snapshot.bodyContext,
                    mealEpochsSec = snapshot.mealEpochsSec,
                ) as? PkCurveResult.SystemicMassCurve ?: return@count false
                (evaluated.points.firstOrNull()?.centralCanonical ?: 0.0) > 1e-4
            }
            is PkCurveResult.EthanolBacCurve -> {
                val evaluated = PkEngine.evaluateCurve(
                    compound = spec,
                    doses = takenDoses,
                    startEpochSec = evalNow,
                    endEpochSec = evalNow + 60L,
                    stepSec = 60L,
                    bodyContext = snapshot.bodyContext,
                    mealEpochsSec = snapshot.mealEpochsSec,
                ) as? PkCurveResult.EthanolBacCurve ?: return@count false
                (evaluated.points.firstOrNull()?.let { maxOf(it.zeroOrderGdL, it.michaelisMentenGdL) } ?: 0.0) > 1e-4
            }
            is PkCurveResult.PhaseEnvelopeCurve -> {
                (GoosePkLuminanceMath.samplePkCurveAt(curve, evalNow)?.nominal ?: 0.0) > 0.0
            }
            else -> false
        }
    }
}

internal fun buildSubstancesDayFieldSeries(
    snapshot: Pk24hSnapshot,
    model: PkVerticalWaterfallModel,
    tokens: GooseTokens,
): PkFieldSeries {
    val windowStart = snapshot.windowStartEpochSec
    val windowEnd = windowStart + DAY_FIELD_WINDOW_SEC
    val inputs = (snapshot.todayDoses + snapshot.lookbackDoses)
        .distinctBy { it.id }
        .filter { it.takenAtEpochSec <= windowEnd }
        .map { it.toPkDoseInput() }

    val milestones = buildList {
        model.bedtimeEpochSec?.takeIf { it in windowStart..windowEnd }?.let { bedSec ->
            add(
                PkFieldMilestone(
                    id = "bedtime_$bedSec",
                    kind = PkMilestoneKind.BEDTIME,
                    epochSec = bedSec,
                    xFraction = ((bedSec - windowStart).toFloat() / DAY_FIELD_WINDOW_SEC).coerceIn(0f, 1f),
                    label = if (model.bedtimeIsMeasured) "Sleep onset" else "Bedtime",
                    color = tokens.lineBedtime,
                ),
            )
        }
    }

    val hrPoints = model.measuredHr.filter { it.first in windowStart..windowEnd }
    val normalizedHr = if (hrPoints.size >= 2) {
        val minHr = hrPoints.minOf { it.second }
        val maxHr = hrPoints.maxOf { it.second }
        val span = (maxHr - minHr).coerceAtLeast(10.0)
        hrPoints.map { (ts, bpm) ->
            ((ts - windowStart).toFloat() / DAY_FIELD_WINDOW_SEC).coerceIn(0f, 1f) to
                ((bpm - minHr) / span).toFloat().coerceIn(0f, 1f)
        }
    } else {
        emptyList()
    }

    return PkFieldBuilder.buildDayWindowSeries(
        windowStartEpochSec = windowStart,
        doses = inputs,
        mealEpochsSec = snapshot.mealEpochsSec,
        historyDoses = inputs,
        tokens = tokens,
        milestones = milestones,
        measuredHr = normalizedHr,
    )
}

/**
 * A lane's own peak over the day, its highest nominal level in the lane's unit: the same quantity the mini-chart calls
 * `Peak`, never the plot ceiling in [PkWaterfallLaneModel.scaleChipLabel] (A-05). Null when the lane never rises.
 */
internal fun lanePeakLabel(lane: PkWaterfallLaneModel): String? {
    val peak = lane.nominal.filter { it.isFinite() }.maxOrNull()?.takeIf { it > 0.0 } ?: return null
    return when (lane.unitLabel) {
        "% phase" -> "${kotlin.math.round(peak).toInt()}%"
        "g/dL" -> formatPlotYTick(peak, lane.unitLabel)
        else -> "${formatPlotYTick(peak, lane.unitLabel)} ${lane.unitLabel}"
    }.replace(' ', '\u00A0')
}
