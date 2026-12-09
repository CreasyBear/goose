package com.noop.ui.biohack

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckBox
import androidx.compose.material.icons.rounded.CheckBoxOutlineBlank
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.isSpecified
import com.noop.biohack.DoseEvent
import com.noop.biohack.PkInventoryItem
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSourceKind
import com.noop.biohack.pk.FedState
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkReconstitutionMath
import com.noop.biohack.pk.Route
import com.noop.ui.designsystem.GooseCompoundColors
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.designsystem.GooseGhostButton
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GooseKeyValueRow
import com.noop.ui.designsystem.GoosePrimaryButton
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSearchField
import com.noop.ui.designsystem.GooseSectionLabel
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseStatusStrip
import com.noop.ui.designsystem.GooseStepperRow
import com.noop.ui.designsystem.GooseSwitchRow
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTextField
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.GooseUnderlineTabs
import com.noop.ui.glossary.GooseSourceLabel
import com.noop.ui.today.LiveDosePreviewMath
import com.noop.ui.today.LiveDosePreviewSummary
import com.noop.ui.today.PkLastDoseMemoryResolver
import com.noop.ui.today.PkStackBundle
import com.noop.ui.today.formatCompactDecimal
import com.noop.ui.today.resolveDefaultCaptureEpochSec
import com.noop.ui.today.resolveStepperPreviewQuantity
import com.noop.ui.today.stepCaptureEpochSec
import com.noop.ui.today.stepEditedDoseEpochSec
import com.noop.ui.logicalDay
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlin.math.roundToInt

private const val DOSE_RECENT_ROWS = 6
internal const val DOSE_CAPTURE_MAJOR_TAG = "dose_capture_major"
private val COMMON_ROUTES: List<Route> = listOf(Route.ORAL, Route.SUBLINGUAL, Route.BUCCAL, Route.SUBCUTANEOUS, Route.INTRAMUSCULAR)

@Composable
internal fun DoseCompoundSearchAndCabinetBlock(
    controller: DoseLoggerController,
    stagedKeys: Set<String>,
    onSelectSpec: (PkCompoundSpec) -> Unit,
    onLogCabinet: (IntakeCabinetDoseOption) -> Unit,
    minHeight: Dp = Dp.Unspecified,
    dayKey: String = "",
    onLogDue: (StagedIntakeItem.Dose) -> Unit = {},
) {
    val ld = controller.loaded
    val trimmed = controller.searchQuery.trim()
    val matches = remember(ld.allCompounds, trimmed, ld.recentCompoundIds, controller.selectedSpec.id) {
        filterCompoundsForPicker(ld.allCompounds, trimmed, ld.recentCompoundIds, controller.selectedSpec.id, maxResults = 40)
    }
    val (clinicalMatches, refMatches) = remember(matches) { splitLedgerCompounds(matches) }
    val cabinetOptions = remember(ld.allCompounds, ld.savedPresets, ld.recentCompoundIds, ld.inventoryByCompoundId, ld.lastDoseMemory) {
        buildMyCabinetDoseOptionsWithMemory(
            allCompounds = ld.allCompounds,
            savedPresets = ld.savedPresets.filterNot { it.label.startsWith("Stack:", true) },
            recentCompoundIds = ld.recentCompoundIds,
            inventoryByCompoundId = ld.inventoryByCompoundId,
            lastDoseMemory = ld.lastDoseMemory,
            maxItems = DOSE_RECENT_ROWS,
        )
    }
    Column(
        Modifier.fillMaxWidth().testTag(DOSE_CAPTURE_MAJOR_TAG)
            .then(if (minHeight.isSpecified) Modifier.heightIn(min = minHeight) else Modifier),
    ) {
        GooseSearchField(
            query = controller.searchQuery,
            onQueryChange = {
                controller.searchQuery = it
                controller.journalName = null
            },
            placeholder = "Search compounds",
            onClear = { controller.searchQuery = ""; controller.journalName = null },
        )
        if (trimmed.isNotEmpty()) {
            listOf(Triple("Clinical and custom", clinicalMatches, true), Triple("Reference", refMatches, false))
                .filter { it.second.isNotEmpty() }
                .forEach { (title, specs, alias) ->
                    GooseSectionLabel(title, trailing = "${specs.size}", modifier = Modifier.padding(top = GooseSpacing.S16))
                    specs.forEach { spec ->
                        key(spec.id) {
                            GooseRecordRow(
                                title = if (alias && spec.matchesDoseAlias(trimmed) && !spec.name.equals(trimmed, true))
                                    "$trimmed · ${formatPkChipLabel(spec)}" else formatPkChipLabel(spec),
                                subtitle = spec.defaultRoute.label,
                                leadingDotColor = GooseCompoundColors.forCompound(spec.id),
                                showChevron = false,
                                onClick = { onSelectSpec(spec) },
                            )
                        }
                    }
                }
            GooseRecordRow(title = "Use this name", subtitle = trimmed, subtitleMaxLines = Int.MAX_VALUE, onClick = { controller.journalName = trimmed })
        } else {
            val dueNow = remember(ld.dueSchedules) { filterDueSchedules(ld.dueSchedules) }
            if (dueNow.isNotEmpty()) GooseSectionLabel("Scheduled", modifier = Modifier.padding(top = GooseSpacing.S16))
            dueNow.forEach { sug ->
                val spec = ld.allCompounds.firstOrNull { it.id.equals(sug.compoundId, true) } ?: return@forEach
                val slotKey = "sched:${sug.scheduleId}:$dayKey"
                val due = StagedIntakeItem.Dose(
                    key = "dose:$slotKey", compoundSpec = spec, label = formatPkChipLabel(spec), quantity = sug.quantity,
                    route = sug.route, formulation = sug.formulation, note = sug.stepLabel, scheduleId = sug.scheduleId,
                    scheduleSlotKey = slotKey, sourceKind = DoseSourceKind.SCHEDULE, isInjectableOrVial = isInjectableOrVialCompound(spec, ld.savedPresets),
                )
                GooseRecordRow(
                    title = "${formatConsumerCompoundName(sug.compoundId, sug.compoundName)} · ${sug.quantity.formatCompact()}",
                    subtitle = sug.dueLabel,
                    leadingDotColor = GooseCompoundColors.forCompound(sug.compoundId),
                    trailingText = if (due.key in stagedKeys) "Added" else "Log",
                    trailingColor = GooseTheme.tokens.contentDoor,
                    showChevron = false,
                    onClick = if (controller.submitting) null else ({ onLogDue(due) }),
                )
            }
            GooseSectionLabel("Recent", modifier = Modifier.padding(top = GooseSpacing.S16))
            cabinetOptions.forEach { option ->
                key(option.key) {
                    val qty = option.stagedDose.quantity.formatCompact()
                    GooseRecordRow(
                        title = option.label,
                        subtitle = option.subtitle.removePrefix(qty).removePrefix(" · ").takeIf { it.isNotBlank() },
                        leadingDotColor = GooseCompoundColors.forCompound(option.spec.id),
                        trailingText = if (option.key in stagedKeys) "Added" else qty,
                        showChevron = false,
                        onClick = if (controller.submitting) null else ({ onLogCabinet(option) }),
                    )
                }
            }
        }
    }
}

@Composable
internal fun DoseStepperBlock(
    controller: DoseLoggerController,
    selectedDate: LocalDate,
    zone: ZoneId,
    effectiveTakenAtEpochSec: Long,
    showTimeStrip: Boolean,
    editingDose: DoseEvent?,
    isSharedTray: Boolean,
    onTakenAtChange: (Long) -> Unit,
    onStageToTray: (StagedIntakeItem.Dose) -> Unit,
    onLogSingleImmediate: (StagedIntakeItem.Dose) -> Unit,
    onSaveEditedDose: (DoseEvent) -> Unit,
    onDeleteEditedDose: (String) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val dates = BindModelClock()
    val spec = controller.selectedSpec
    val ld = controller.loaded
    val inventoryItem = ld.inventoryByCompoundId[spec.id.lowercase(Locale.US)]
    val (parsedAmt, effectiveQty) = resolveStepperPreviewQuantity(controller.amountText, controller.unit)
    val overrideHl = controller.overrideHalfLifeText.trim().toDoubleOrNull()?.takeIf { it.isFinite() && it in 0.05..1_000.0 }
    val injectable = isInjectableOrVialCompound(spec, ld.savedPresets)
    val bedtimeSec = ld.measuredOnsetEpochSec ?: ld.plannedBedtimeEpochSec

    val preview = remember(
        spec, effectiveQty, effectiveTakenAtEpochSec, editingDose?.id, controller.route, controller.formulation,
        controller.fedState, controller.doseUnknown, overrideHl, ld.todayDoses, ld.plannedBedtimeEpochSec,
        ld.savedPresets, ld.overrides, ld.lookbackDoses, ld.measuredOnsetEpochSec, ld.lastMealEpochSec,
        inventoryItem, controller.inlineVialExpanded, controller.inlineVialMgText, controller.inlineDiluentMlText,
    ) {
        LiveDosePreviewMath.compute(
            spec = spec, quantity = effectiveQty, takenAtEpochSec = effectiveTakenAtEpochSec,
            route = controller.route, formulation = controller.formulation, fedState = controller.fedState,
            doseUnknown = controller.doseUnknown, overrideHalfLifeHours = overrideHl,
            existingDoses = ld.todayDoses.filterNot { it.id == editingDose?.id },
            plannedBedtimeEpochSec = ld.plannedBedtimeEpochSec, bodyContext = ld.bodyContext,
            mealEpochsSec = ld.mealEpochsSec, overrides = ld.overrides,
            lookbackDoses = ld.lookbackDoses.filterNot { it.id == editingDose?.id },
            measuredOnsetEpochSec = ld.measuredOnsetEpochSec, lastMealEpochSec = ld.lastMealEpochSec,
            savedPresets = ld.savedPresets, inventoryItem = inventoryItem, editing = editingDose != null,
            vialMgOverride = if (controller.inlineVialExpanded) controller.inlineVialMgText.toDoubleOrNull() else null,
            diluentMlOverride = if (controller.inlineDiluentMlText.isNotEmpty() && controller.inlineVialExpanded) controller.inlineDiluentMlText.toDoubleOrNull() else null,
            zone = zone,
            dates = dates,
        )
    }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
        Text(text = formatConsumerCompoundName(spec.id, spec.name), style = GooseType.RowTitle.copy(color = tokens.contentPrimary))
        if (!controller.doseUnknown) {
            val haptics = LocalHapticFeedback.current
            val smartStep = remember(spec.id, controller.unit) { PkLastDoseMemoryResolver.resolveSmartDoseStep(spec, controller.unit) }
            GooseStepperRow(
                title = "Amount",
                subtitle = controller.route.label,
                valueText = "${controller.amountText.ifBlank { "0" }} ${controller.unit.symbol}",
                onDecrement = {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    val cur = parsedAmt ?: spec.defaultDose.amount
                    controller.amountText = formatCompactDecimal((cur - smartStep).coerceAtLeast(smartStep * 0.25), 2)
                },
                onIncrement = {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    controller.amountText = formatCompactDecimal((parsedAmt ?: 0.0) + smartStep, 2)
                },
            )
            GooseTextField(
                value = controller.amountText,
                onValueChange = { controller.amountText = it; controller.statusNotice = null },
                label = "Dose",
                suffix = controller.unit.symbol,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
            )
        }
        if (showTimeStrip) {
            DoseQuickTimeControls(effectiveTakenAtEpochSec, selectedDate, zone, onTakenAtChange, acrossMidnight = editingDose != null)
        }
        LiveDosePreviewBlock(
            preview = preview,
            bedtimeEpochSec = bedtimeSec,
            dates = dates,
            zone = zone,
            injectable = injectable,
            inlineVialExpanded = controller.inlineVialExpanded,
            vialMgText = controller.inlineVialMgText,
            diluentMlText = controller.inlineDiluentMlText,
            onToggleVialMath = { controller.inlineVialExpanded = !controller.inlineVialExpanded },
            onVialMgChange = { controller.inlineVialMgText = it },
            onDiluentMlChange = { controller.inlineDiluentMlText = it },
        )
        DoseOptionsBlock(controller, spec, parsedAmt, inventoryItem)
        DoseStepperActions(controller, editingDose, parsedAmt, overrideHl, injectable, isSharedTray, onStageToTray, onLogSingleImmediate, onSaveEditedDose, onDeleteEditedDose)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DoseOptionsBlock(
    controller: DoseLoggerController,
    spec: PkCompoundSpec,
    parsedAmt: Double?,
    inventoryItem: PkInventoryItem?,
) {
    val summary = "${controller.route.label} · ${controller.unit.symbol}"
    Column(Modifier.fillMaxWidth()) {
        GooseHairlineDivider()
        GooseRecordRow(
            title = "Options",
            trailingText = summary,
            showChevron = false,
            expanded = controller.optionsExpanded,
            onClick = { controller.optionsExpanded = !controller.optionsExpanded },
        )
        if (!controller.optionsExpanded) {
            return@Column
        }
        val allowedUnits = allowedUnitsForFamily(spec.unitFamily)
        if (allowedUnits.size > 1) {
            GooseSectionLabel("Unit")
            GooseUnderlineTabs(items = allowedUnits.map { it to it.symbol }, selected = controller.unit, onSelect = { controller.unit = it })
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
            listOf(0.5 to "0.5×", 1.0 to "1×", 1.5 to "1.5×", 2.0 to "2×").forEach { (mult, lbl) ->
                val target = spec.defaultDose.amount * mult
                GooseTextDoor(lbl, onClick = {
                    controller.unit = spec.defaultDose.unit
                    controller.amountText = formatCompactDecimal(target, 2)
                })
            }
        }
        val routes = (listOf(spec.defaultRoute) + COMMON_ROUTES).distinct()
        GooseSectionLabel("Route")
        GooseUnderlineTabs(items = routes.map { it to it.label }, selected = controller.route, onSelect = { controller.route = it })
        GooseSectionLabel("Taken with food")
        GooseUnderlineTabs(items = FedState.entries.map { it to it.label }, selected = controller.fedState, onSelect = { controller.fedState = it })
        GooseSwitchRow(title = "Amount not recorded", subtitle = null, checked = controller.doseUnknown, onCheckedChange = { controller.doseUnknown = it })
        GooseTextField(value = controller.noteText, onValueChange = { controller.noteText = it }, label = "Note")
        if (spec.halfLifeHours != null) {
            Spacer(Modifier.height(GooseSpacing.S8))
            GooseTextField(
                value = controller.overrideHalfLifeText,
                onValueChange = { controller.overrideHalfLifeText = it },
                label = "Personal half-life",
                suffix = "h",
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
            )
        }
        GooseRecordRow(
            title = "How this is modelled",
            trailingText = GooseSourceLabel.pkFooterLabel(spec.provenance.sourceTier.name),
            showChevron = false,
            expanded = controller.methodWorkingExpanded,
            onClick = { controller.methodWorkingExpanded = !controller.methodWorkingExpanded },
        )
        if (controller.methodWorkingExpanded) {
            GooseKeyValueRow(key = "Clearance", value = formatHalfLifeSummary(spec).removePrefix("Half-life "))
            GooseKeyValueRow(key = "Timing", value = formatPeakTimingSummary(spec))
            GooseSourceLabel.pkFooterLabel(spec.provenance.sourceTier.name)?.let { GooseKeyValueRow(key = "Source", value = it) }
        }
        GooseRecordRow(
            title = "Supply",
            trailingText = inventoryItem?.let { "${formatCompactDecimal(it.remainingAmount, 1)} ${it.unitLabel} left" },
            onClick = {
                controller.supplyTab = PkReconstitutionSheetTab.SUPPLY
                controller.mode = GooseDoseLoggerMode.SUPPLY_AND_VIAL
            },
        )
    }
}

@Composable
private fun DoseQuickTimeControls(
    epochSec: Long,
    selectedDate: LocalDate,
    zone: ZoneId,
    onChange: (Long) -> Unit,
    acrossMidnight: Boolean = false,
) {
    val captureDate = logicalDay(Instant.ofEpochSecond(epochSec).atZone(zone))
    val step: (Long) -> Long = { delta ->
        if (acrossMidnight) stepEditedDoseEpochSec(epochSec, delta, Instant.now().epochSecond)
        else stepCaptureEpochSec(epochSec, delta, captureDate, zone)
    }
    Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
        DoseDateTimeFields(epochSec, zone, acrossMidnight, onChange)
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            GooseTextDoor("Now", { onChange(resolveDefaultCaptureEpochSec(selectedDate, Instant.now(), zone)) })
            GooseTextDoor("−15 min", { onChange(step(-900L)) })
            GooseTextDoor("−30 min", { onChange(step(-1_800L)) })
            GooseTextDoor("−1 hour", { onChange(step(-3_600L)) })
            GooseTextDoor("+15 min", { onChange(step(+900L)) })
        }
    }
}

@Composable
internal fun LiveDosePreviewBlock(
    preview: LiveDosePreviewSummary,
    bedtimeEpochSec: Long?,
    dates: GooseDateFormats,
    zone: ZoneId,
    injectable: Boolean,
    inlineVialExpanded: Boolean,
    vialMgText: String,
    diluentMlText: String,
    onToggleVialMath: () -> Unit,
    onVialMgChange: (String) -> Unit,
    onDiluentMlChange: (String) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val peakHuman = preview.peakEpochSec?.let { "Peaks around ${dates.time(it, zone)}" } ?: preview.peakLabel
    val primaryLine = buildList {
        peakHuman?.let(::add)
        preview.ethanolClearedByLabel?.let(::add)
        if (preview.creatineProjectedPct != null) {
            add("Saturation ${preview.creatineCurrentPct?.toInt() ?: 0}% → ${preview.creatineProjectedPct.toInt()}%")
        }
        preview.inventoryPreviewLabel?.let(::add)
    }.joinToString(" · ")

    val bedtimeWarning = if (preview.exceedsCaffeineWiredThreshold && preview.bedtimeResidualMg != null && bedtimeEpochSec != null) {
        val bedTime = dates.time(bedtimeEpochSec, zone)
        val residual = "${preview.bedtimeResidualMg.roundToInt()}\u00A0mg"
        val threshold = "${LiveDosePreviewMath.CAFFEINE_WIRED_THRESHOLD_MG.roundToInt()}\u00A0mg"
        "All caffeine at bedtime ($bedTime): $residual, above $threshold"
    } else preview.bedtimeWarningLabel?.replace(" mg", "\u00A0mg")

    if (primaryLine.isEmpty() && bedtimeWarning == null && !injectable && preview.u100SummaryLabel == null) return

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
        if (primaryLine.isNotEmpty()) {
            Text(text = primaryLine, style = GooseType.TabularSmall.copy(color = tokens.contentSecondary))
        }
        bedtimeWarning?.let { warn ->
            GooseStatusStrip(
                title = warn,
                dotColor = if (preview.exceedsCaffeineWiredThreshold) tokens.signalWarning else tokens.contentTertiary,
                detailMaxLines = 2,
            )
        }
        preview.ethanolDisclaimer?.let { disc ->
            Text(text = disc, style = GooseType.Caption.copy(color = tokens.contentTertiary))
        }
        if (injectable) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = preview.u100SummaryLabel ?: "Vial U-100 syringe conversion",
                    style = GooseType.Caption.copy(color = tokens.contentPrimary),
                    modifier = Modifier.weight(1f),
                )
                GooseTextDoor(if (inlineVialExpanded) "Hide vial" else "Vial maths", onToggleVialMath)
            }
            if (inlineVialExpanded) {
                Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8), modifier = Modifier.fillMaxWidth()) {
                    GooseTextField(vialMgText, onVialMgChange, label = "Vial", suffix = "mg", keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.weight(1f))
                    GooseTextField(diluentMlText, onDiluentMlChange, label = "Diluent", suffix = "mL", keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.weight(1f))
                }
            }
            Text(text = preview.u100Disclaimer ?: PkReconstitutionMath.ARITHMETIC_DISCLAIMER, style = GooseType.Caption.copy(color = tokens.contentTertiary))
        }
    }
}

@Composable
internal fun DoseStepperActions(
    controller: DoseLoggerController,
    editingDose: DoseEvent?,
    parsedAmt: Double?,
    overrideHl: Double?,
    injectable: Boolean,
    isSharedTray: Boolean,
    onStageToTray: (StagedIntakeItem.Dose) -> Unit,
    onLogSingleImmediate: (StagedIntakeItem.Dose) -> Unit,
    onSaveEditedDose: (DoseEvent) -> Unit,
    onDeleteEditedDose: (String) -> Unit,
) {
    val spec = controller.selectedSpec
    val valid = controller.doseUnknown || (parsedAmt != null && parsedAmt > 0.0)
    val qty = DoseQuantity(if (controller.doseUnknown) 0.0 else (parsedAmt ?: 0.0), controller.unit)

    fun buildStaged(): StagedIntakeItem.Dose = StagedIntakeItem.Dose(
        key = "dose:manual:${spec.id}:${controller.route.name}",
        occurrenceId = controller.immediateOccurrenceId,
        compoundSpec = spec,
        label = controller.selectedAlias ?: formatPkChipLabel(spec),
        enteredName = controller.selectedAlias,
        quantity = qty,
        route = controller.route,
        formulation = controller.formulation,
        fedState = controller.fedState,
        doseUnknown = controller.doseUnknown,
        note = controller.noteText,
        overrideHalfLifeHours = overrideHl,
        isInjectableOrVial = injectable,
    )

    if (editingDose != null) {
        GoosePrimaryButton(
            text = "Save dose changes",
            enabled = valid && !controller.submitting,
            onClick = {
                if (!valid) return@GoosePrimaryButton
                val sameSpec = resolveCanonicalPkCompoundId(editingDose.compoundId).equals(spec.id, true)
                val updated = createDoseEventForSpec(
                    id = editingDose.id, spec = spec, quantity = qty, takenAtEpochSec = controller.takenAtEpochSec,
                    route = controller.route, formulation = controller.formulation, fedState = controller.fedState,
                    scheduleId = if (sameSpec) editingDose.scheduleId else null, doseUnknown = controller.doseUnknown,
                    note = controller.noteText, overrideHalfLifeHours = overrideHl ?: if (sameSpec) editingDose.overrideHalfLifeHours else null,
                )
                onSaveEditedDose(updated.copy(compoundName = if (sameSpec) editingDose.compoundName else updated.compoundName))
            },
            modifier = Modifier.fillMaxWidth(),
        )
        GooseGhostButton(text = "Delete logged dose", onClick = { onDeleteEditedDose(editingDose.id) }, modifier = Modifier.fillMaxWidth())
    } else {
        val amtTag = if (controller.doseUnknown) " · unrecorded" else " · ${qty.formatCompact()}"
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            GoosePrimaryButton(
                text = "${if (isSharedTray) "Add" else "Log"} ${formatPkChipLabel(spec)}$amtTag",
                enabled = valid && !controller.submitting,
                onClick = { if (valid) (if (isSharedTray) onStageToTray else onLogSingleImmediate)(buildStaged()) },
                modifier = Modifier.fillMaxWidth(),
            )
            if (!isSharedTray) {
                GooseTextDoor("Add to a stack of several", onClick = if (valid && !controller.submitting) ({ onStageToTray(buildStaged()) }) else null)
            }
        }
    }
}

@Composable
internal fun DoseStackBundle(
    bundle: PkStackBundle,
    unchecked: Set<String>,
    submitting: Boolean,
    onUncheckedChange: (Set<String>) -> Unit,
    onLog: (List<StagedIntakeItem.Dose>) -> Unit,
    onStage: (List<StagedIntakeItem.Dose>) -> Unit,
) {
    val tokens = GooseTheme.tokens
    var open by rememberSaveable(bundle.title) { mutableStateOf(false) }
    val remaining = bundle.items.filter { !it.takenToday && it.itemKey !in unchecked }.map { it.stagedDose }
    val pending = bundle.items.count { !it.takenToday }
    Column(Modifier.fillMaxWidth()) {
        GooseRecordRow(
            title = bundle.title,
            subtitle = bundle.subtitle,
            trailingText = when {
                bundle.isComplete -> "Logged"
                remaining.size < pending -> "Log ${remaining.size} of $pending"
                else -> "${bundle.takenCount}/${bundle.totalCount}"
            },
            showChevron = false,
            onClick = if (remaining.isEmpty() || submitting) null else ({ onLog(remaining) }),
        )
        GooseRecordRow("Members", trailingText = "${bundle.items.size}", showChevron = false, expanded = open, onClick = { open = !open })
        if (open) {
            for (item in bundle.items) {
                val checked = item.takenToday || item.itemKey !in unchecked
                GooseRecordRow(
                    title = item.displayLabel,
                    subtitle = if (item.takenToday) "Logged today" else item.timingNote,
                    trailingContent = {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                            Text(item.quantity.formatCompact(), style = GooseType.TabularSmall.copy(color = tokens.contentPrimary))
                            Icon(
                                if (checked) Icons.Rounded.CheckBox else Icons.Rounded.CheckBoxOutlineBlank,
                                contentDescription = null,
                                tint = if (checked) tokens.signalLabActive else tokens.contentTertiary,
                            )
                        }
                    },
                    showChevron = false,
                    modifier = Modifier.toggleable(
                        value = checked,
                        enabled = !item.takenToday && !submitting,
                        role = Role.Checkbox,
                        onValueChange = { onUncheckedChange(if (item.itemKey in unchecked) unchecked - item.itemKey else unchecked + item.itemKey) },
                    ),
                )
            }
            if (remaining.isNotEmpty() && !submitting) {
                GooseRecordRow("Add ${remaining.size} to a stack of several", showChevron = false, onClick = { onStage(remaining) })
            }
        }
    }
}

@Composable
internal fun StackPresetNameInput(
    stagingState: IntakeStagingState,
    saveStackExpanded: Boolean,
    saveStackName: String,
    onToggleSaveStack: () -> Unit,
    onSaveStackNameChange: (String) -> Unit,
) {
    val doses = stagingState.stagedItems.filterIsInstance<StagedIntakeItem.Dose>()
    if (doses.size >= 2 && doses.none { it.journalQuantity != null }) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            GooseTextDoor(if (saveStackExpanded) "Hide stack name" else "Save as a named stack", onToggleSaveStack)
        }
        if (saveStackExpanded) {
            GooseTextField(value = saveStackName, onValueChange = onSaveStackNameChange, label = "Stack name")
        }
    }
}

/** Excludes upcoming future schedules ("Next in …") so only genuinely due doses appear under Scheduled. */
internal fun filterDueSchedules(
    dueSchedules: List<PkScheduledDoseSuggestion>,
): List<PkScheduledDoseSuggestion> =
    dueSchedules.filter { it.isDue && !it.dueLabel.trim().startsWith("Next ", ignoreCase = true) }
