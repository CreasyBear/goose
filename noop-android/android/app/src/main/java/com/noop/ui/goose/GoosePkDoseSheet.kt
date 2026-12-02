package com.noop.ui.goose

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.noop.biohack.DoseEvent
import com.noop.biohack.PkCompoundOverride
import com.noop.biohack.PkInventoryItem
import com.noop.biohack.PkPreset
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.FedState
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkPresetMode
import com.noop.biohack.pk.PkReconstitutionMath
import com.noop.biohack.pk.TitrationStep
import com.noop.biohack.pk.UnitFamily
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import java.util.UUID

internal enum class PkSheetMode(val label: String) {
    LOG_DOSE("LOG DOSE"),
    SCHEDULE("SCHEDULE"),
    CUSTOM("CUSTOM"),
    HALF_LIFE_OVERRIDE("t½ OVERRIDE"),
}

internal fun PkSheetMode.toDoseLoggerMode(
    supplyTab: PkReconstitutionSheetTab? = null,
): GooseDoseLoggerMode = when {
    supplyTab != null -> GooseDoseLoggerMode.SUPPLY_AND_VIAL
    this == PkSheetMode.LOG_DOSE -> GooseDoseLoggerMode.STACK_AND_CABINET
    this == PkSheetMode.SCHEDULE -> GooseDoseLoggerMode.SCHEDULE
    this == PkSheetMode.CUSTOM -> GooseDoseLoggerMode.CUSTOM
    this == PkSheetMode.HALF_LIFE_OVERRIDE -> GooseDoseLoggerMode.HALF_LIFE_OVERRIDE
    else -> GooseDoseLoggerMode.STACK_AND_CABINET
}

/**
 * Full-screen Dose & Stack Logger dialog (`GoosePkDoseSheet`), replacing the legacy cramped
 * `ModalBottomSheet` while keeping source/parameter compatibility for `GoosePkScreen` and
 * `GoosePkDoseDetailScreen` and delegating directly to [GooseDoseLoggerScreen].
 */
@Composable
internal fun GoosePkDoseSheet(
    selectedDate: LocalDate,
    zone: ZoneId,
    allCompounds: List<PkCompoundSpec>,
    overrides: Map<String, PkCompoundOverride>,
    scheduledSuggestions: List<PkScheduledDoseSuggestion>,
    initialMode: PkSheetMode = PkSheetMode.LOG_DOSE,
    initialCompoundId: String? = null,
    editingDose: DoseEvent? = null,
    recentCompoundIds: Set<String> = emptySet(),
    savedPresets: List<PkPreset> = emptyList(),
    inventoryByCompoundId: Map<String, PkInventoryItem> = emptyMap(),
    initialSupplyTab: PkReconstitutionSheetTab? = null,
    onOpenReconstitutionSheet: ((compoundId: String, tab: PkReconstitutionSheetTab) -> Unit)? = null,
    onCommittedReceipt: ((UndoableCommitReceipt) -> Unit)? = null,
    onDismiss: () -> Unit,
    onSaveDose: (DoseEvent) -> Unit,
    onDeleteDose: (String) -> Unit,
    onSaveSchedule: (DoseSchedule) -> Unit,
    onSaveCustomCompound: (PkCompoundSpec) -> Unit,
    onSaveOverride: (PkCompoundOverride) -> Unit,
    onDeleteOverride: (String) -> Unit,
) {
    val mappedMode = remember(initialMode, initialSupplyTab) {
        initialMode.toDoseLoggerMode(initialSupplyTab)
    }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        GooseDoseLoggerScreen(
            selectedDate = selectedDate,
            onDismiss = onDismiss,
            onCommitted = { receipt ->
                onCommittedReceipt?.invoke(receipt)
                onDismiss()
            },
            zone = zone,
            initialMode = mappedMode,
            initialSupplyTab = initialSupplyTab ?: PkReconstitutionSheetTab.VIAL_U100,
            initialCompoundId = initialCompoundId,
            editingDose = editingDose,
            onDirectSaveEditedDose = onSaveDose,
            onDirectDeleteEditedDose = onDeleteDose,
            onDirectSaveSchedule = onSaveSchedule,
            onDirectSaveCustomCompound = onSaveCustomCompound,
            onDirectSaveOverride = onSaveOverride,
            onDirectDeleteOverride = onDeleteOverride,
            showTopChrome = true,
        )
    }
}

/**
 * Progressive-disclosure secondary options accordion (`PkDoseOptionsAccordion`) keeping Gastric
 * State, Dose Unrecorded, Note, and optional personal `t½` override collapsed until requested.
 */
@Composable
internal fun PkDoseOptionsAccordion(
    expanded: Boolean,
    onToggle: () -> Unit,
    doseUnknown: Boolean,
    onDoseUnknownChange: (Boolean) -> Unit,
    fedState: FedState,
    onFedStateChange: (FedState) -> Unit,
    noteText: String,
    onNoteChange: (String) -> Unit,
    hasHalfLife: Boolean = false,
    overrideHalfLifeText: String = "",
    onOverrideHalfLifeChange: ((String) -> Unit)? = null,
) {
    val tokens = GooseTheme.tokens
    val summary = buildList {
        if (fedState != FedState.AUTO) add(fedState.label)
        if (doseUnknown) add("Unrecorded")
        if (noteText.isNotBlank()) add("Note")
        if (overrideHalfLifeText.isNotBlank()) add("t½")
    }.joinToString(" · ").ifEmpty { "Gastric state · Note" }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(GooseShapes.Card)
            .background(tokens.surfaceInstrument)
            .border(0.5.dp, tokens.borderHairline, GooseShapes.Card)
            .padding(horizontal = 12.dp, vertical = 8.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 34.dp)
                .goosePressable(pressedScale = 0.99f, role = Role.Button, onClick = onToggle),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "OPTIONS · $summary",
                style = GooseType.MonoLabel.copy(color = tokens.contentSecondary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(end = 8.dp),
            )
            Text(
                text = if (expanded) "HIDE ▾" else "SHOW ▸",
                style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                maxLines = 1,
            )
        }
        if (expanded) {
            Spacer(Modifier.height(8.dp))
            GooseHairlineDivider()
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "Dose unrecorded",
                    style = GooseType.Body.copy(color = tokens.contentPrimary),
                )
                Switch(
                    checked = doseUnknown,
                    onCheckedChange = onDoseUnknownChange,
                )
            }
            Spacer(Modifier.height(8.dp))
            Text(
                text = "GASTRIC STATE (MEAL LAG)",
                style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
            )
            Spacer(Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                FedState.entries.forEach { fs ->
                    PkSmallOptionChip(
                        label = fs.label,
                        selected = fedState == fs,
                        onClick = { onFedStateChange(fs) },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            PkMonoTextField(
                value = noteText,
                onValueChange = onNoteChange,
                label = "Optional note",
                numeric = false,
                modifier = Modifier.fillMaxWidth(),
            )
            if (hasHalfLife && onOverrideHalfLifeChange != null) {
                Spacer(Modifier.height(8.dp))
                PkMonoTextField(
                    value = overrideHalfLifeText,
                    onValueChange = onOverrideHalfLifeChange,
                    label = "Personal t½ override (h, optional)",
                    numeric = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

private data class EditableTitrationRow(
    val amountText: String,
    val durationDaysText: String,
)

@Composable
internal fun PkScheduleBuilderPanel(
    selectedDate: LocalDate,
    zone: ZoneId,
    allCompounds: List<PkCompoundSpec>,
    initialCompoundId: String?,
    recentCompoundIds: Set<String>,
    onSaveSchedule: (DoseSchedule) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val prioritized = remember(allCompounds) {
        val glp1 = allCompounds.filter { it.titrationCadence.isNotEmpty() }
        val others = allCompounds.filter { it.titrationCadence.isEmpty() }
        glp1 + others
    }
    val canonicalInitialId = remember(initialCompoundId, prioritized) {
        resolveCanonicalPkCompoundId(initialCompoundId, prioritized)
    }
    var selectedSpec by remember(canonicalInitialId, prioritized.size) {
        val match = canonicalInitialId?.let { id ->
            prioritized.firstOrNull { it.id.equals(id, ignoreCase = true) }
        } ?: prioritized.first()
        mutableStateOf(match)
    }
    var weeklyCadence by remember(selectedSpec.id) {
        val defaultInterval = selectedSpec.titrationCadence.firstOrNull()?.intervalHours ?: 168.0
        mutableStateOf(defaultInterval >= 72.0)
    }
    val stepRows = remember(selectedSpec.id) {
        mutableStateListOf<EditableTitrationRow>().apply {
            if (selectedSpec.titrationCadence.isNotEmpty()) {
                selectedSpec.titrationCadence.forEach { st ->
                    add(EditableTitrationRow(formatCompactDecimal(st.doseQuantity.amount, 2), st.durationDays.toString()))
                }
            } else {
                add(EditableTitrationRow(formatCompactDecimal(selectedSpec.defaultDose.amount, 2), "28"))
            }
        }
    }
    var submitted by remember(selectedSpec.id) { mutableStateOf(false) }
    var errorText by remember { mutableStateOf<String?>(null) }

    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = "RECURRING CADENCE & TITRATION SCHEDULE",
            style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = "Reference cadence — follow prescriber instructions. Schedules never fabricate logged doses; confirm each dose explicitly.",
            style = GooseType.Caption.copy(color = tokens.contentSecondary),
        )
        Spacer(Modifier.height(10.dp))

        PkSearchableCompoundPicker(
            allCompounds = prioritized,
            selectedCompoundId = selectedSpec.id,
            recentCompoundIds = recentCompoundIds,
            onSelect = { spec ->
                selectedSpec = spec
                errorText = null
            },
        )

        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PkSmallOptionChip(
                label = "WEEKLY (168h)",
                selected = weeklyCadence,
                onClick = { weeklyCadence = true },
                modifier = Modifier.weight(1f),
            )
            PkSmallOptionChip(
                label = "DAILY (24h)",
                selected = !weeklyCadence,
                onClick = { weeklyCadence = false },
                modifier = Modifier.weight(1f),
            )
        }

        Spacer(Modifier.height(10.dp))
        stepRows.forEachIndexed { idx, row ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "S${idx + 1}",
                    style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                )
                PkMonoTextField(
                    value = row.amountText,
                    onValueChange = { stepRows[idx] = row.copy(amountText = it); submitted = false },
                    label = selectedSpec.defaultDose.unit.symbol,
                    numeric = true,
                    modifier = Modifier.weight(1f),
                )
                PkMonoTextField(
                    value = row.durationDaysText,
                    onValueChange = { stepRows[idx] = row.copy(durationDaysText = it); submitted = false },
                    label = "Days",
                    numeric = true,
                    modifier = Modifier.weight(1f),
                )
                if (stepRows.size > 1) {
                    PkSmallOptionChip(
                        label = "×",
                        selected = false,
                        onClick = { stepRows.removeAt(idx); submitted = false },
                    )
                }
            }
            Spacer(Modifier.height(6.dp))
        }

        PkSmallOptionChip(
            label = "+ ADD TITRATION STEP",
            selected = false,
            onClick = {
                val lastAmt = stepRows.lastOrNull()?.amountText ?: formatCompactDecimal(selectedSpec.defaultDose.amount, 2)
                stepRows.add(EditableTitrationRow(lastAmt, "28"))
                submitted = false
            },
            modifier = Modifier.fillMaxWidth(),
        )

        if (errorText != null) {
            Spacer(Modifier.height(6.dp))
            Text(text = errorText!!, style = GooseType.Caption.copy(color = tokens.signalWarning))
        }

        Spacer(Modifier.height(14.dp))
        GoosePrimaryButton(
            text = "Save Recurring Schedule",
            onClick = {
                if (submitted) return@GoosePrimaryButton
                val intervalHours = if (weeklyCadence) 168.0 else 24.0
                val builtSteps = mutableListOf<TitrationStep>()
                for ((idx, row) in stepRows.withIndex()) {
                    val amt = row.amountText.trim().toDoubleOrNull()
                    val days = row.durationDaysText.trim().toIntOrNull()
                    if (amt == null || !amt.isFinite() || amt <= 0.0 || days == null || days <= 0) {
                        errorText = "Step ${idx + 1}: enter valid positive dose and duration days."
                        return@GoosePrimaryButton
                    }
                    val qty = DoseQuantity(amt, selectedSpec.defaultDose.unit)
                    val cadenceTxt = if (weeklyCadence) "weekly" else "daily"
                    builtSteps.add(
                        TitrationStep(
                            stepIndex = idx,
                            doseQuantity = qty,
                            intervalHours = intervalHours,
                            durationDays = days,
                            label = "${qty.formatCompact()} $cadenceTxt",
                        ),
                    )
                }
                submitted = true
                val startEpoch = selectedDate.atTime(8, 0).atZone(zone).toEpochSecond()
                onSaveSchedule(
                    DoseSchedule(
                        id = "sched_${selectedSpec.id}_${UUID.randomUUID().toString().take(6)}",
                        compoundId = selectedSpec.id,
                        startEpochSec = startEpoch,
                        active = true,
                        steps = builtSteps,
                        route = selectedSpec.defaultRoute,
                        formulation = selectedSpec.defaultFormulation,
                        note = "Reference cadence — follow prescriber instructions.",
                    ),
                )
            },
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
internal fun PkCustomCompoundPanel(
    onSaveCustomCompound: (PkCompoundSpec) -> Unit,
) {
    val tokens = GooseTheme.tokens
    var nameText by remember { mutableStateOf("") }
    var unitFamily by remember { mutableStateOf(UnitFamily.MASS) }
    var defaultUnit by remember(unitFamily) { mutableStateOf(allowedUnitsForFamily(unitFamily).first()) }
    var defaultAmountText by remember { mutableStateOf("100") }
    var modelChoice by remember { mutableStateOf(CustomCompoundModelChoice.BATEMAN_1COMP) }
    var tmaxText by remember { mutableStateOf("1.0") }
    var halfLifeText by remember { mutableStateOf("4.0") }
    var bioText by remember { mutableStateOf("1.0") }
    var biomarkerKeyText by remember { mutableStateOf("") }
    var submitted by remember { mutableStateOf(false) }

    val validation = remember(
        nameText, unitFamily, defaultUnit, defaultAmountText,
        modelChoice, tmaxText, halfLifeText, bioText, biomarkerKeyText,
    ) {
        validateCustomCompoundDraft(
            name = nameText,
            unitFamily = unitFamily,
            defaultUnit = defaultUnit,
            defaultAmountText = defaultAmountText,
            modelChoice = modelChoice,
            tmaxHoursText = tmaxText,
            halfLifeHoursText = halfLifeText,
            bioavailabilityText = bioText,
            linkedBiomarkerKey = biomarkerKeyText,
        )
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = "CREATE CUSTOM COMPOUND (USER_CUSTOM)",
            style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
        )
        Spacer(Modifier.height(8.dp))

        PkMonoTextField(
            value = nameText,
            onValueChange = { nameText = it; submitted = false },
            label = "Compound name",
            numeric = false,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(10.dp))

        Text(text = "UNIT FAMILY", style = GooseType.MonoLabel.copy(color = tokens.contentTertiary))
        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
            UnitFamily.entries.forEach { fam ->
                PkSmallOptionChip(
                    label = fam.name,
                    selected = unitFamily == fam,
                    onClick = { unitFamily = fam; submitted = false },
                    modifier = Modifier.weight(1f),
                )
            }
        }

        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            PkMonoTextField(
                value = defaultAmountText,
                onValueChange = { defaultAmountText = it; submitted = false },
                label = "Default (${defaultUnit.symbol})",
                numeric = true,
                modifier = Modifier.weight(1f),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                allowedUnitsForFamily(unitFamily).forEach { u ->
                    PkSmallOptionChip(label = u.symbol, selected = defaultUnit == u, onClick = { defaultUnit = u; submitted = false })
                }
            }
        }

        Spacer(Modifier.height(10.dp))
        Text(text = "KINETIC MODEL", style = GooseType.MonoLabel.copy(color = tokens.contentTertiary))
        Spacer(Modifier.height(6.dp))
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            CustomCompoundModelChoice.entries.forEach { choice ->
                PkSmallOptionChip(
                    label = choice.label,
                    selected = modelChoice == choice,
                    onClick = { modelChoice = choice; submitted = false },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        if (modelChoice == CustomCompoundModelChoice.BATEMAN_1COMP) {
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PkMonoTextField(tmaxText, { tmaxText = it; submitted = false }, "Tmax (h)", numeric = true, modifier = Modifier.weight(1f))
                PkMonoTextField(halfLifeText, { halfLifeText = it; submitted = false }, "t½ (h)", numeric = true, modifier = Modifier.weight(1f))
                PkMonoTextField(bioText, { bioText = it; submitted = false }, "F (0..1)", numeric = true, modifier = Modifier.weight(1f))
            }
        } else if (modelChoice == CustomCompoundModelChoice.TISSUE_STORE) {
            Spacer(Modifier.height(10.dp))
            PkMonoTextField(
                value = biomarkerKeyText,
                onValueChange = { biomarkerKeyText = it; submitted = false },
                label = "Linked biomarker key (optional)",
                numeric = false,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        Spacer(Modifier.height(8.dp))
        if (validation.solverSummary != null) {
            Text(
                text = validation.solverSummary,
                style = GooseType.MonoCaption.copy(color = tokens.signalLabActive),
            )
        } else if (validation.error != null) {
            Text(
                text = validation.error,
                style = GooseType.MonoCaption.copy(color = tokens.signalWarning),
            )
        }

        Spacer(Modifier.height(14.dp))
        GoosePrimaryButton(
            text = "Save Custom Compound",
            enabled = validation.isValid && validation.spec != null && !submitted,
            onClick = {
                if (submitted) return@GoosePrimaryButton
                val built = validation.spec ?: return@GoosePrimaryButton
                submitted = true
                onSaveCustomCompound(built)
            },
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
internal fun PkHalfLifeOverridePanel(
    allCompounds: List<PkCompoundSpec>,
    overrides: Map<String, PkCompoundOverride>,
    initialCompoundId: String?,
    onSaveOverride: (PkCompoundOverride) -> Unit,
    onDeleteOverride: (String) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val kineticCompounds = remember(allCompounds) {
        allCompounds.filter { it.halfLifeHours != null }
    }
    val canonicalInitialId = remember(initialCompoundId) {
        resolveCanonicalPkCompoundId(initialCompoundId)
    }
    var selectedSpec by remember(canonicalInitialId, kineticCompounds.size) {
        val match = canonicalInitialId?.let { id ->
            kineticCompounds.firstOrNull { it.id.equals(id, ignoreCase = true) }
        } ?: kineticCompounds.firstOrNull { it.id == PkCompoundCatalog.CAFFEINE.id }
            ?: kineticCompounds.firstOrNull()
        mutableStateOf(match)
    }
    val spec = selectedSpec ?: return
    val existing = overrides[spec.id] ?: overrides[spec.id.lowercase(Locale.US)]
    var overrideText by remember(spec.id, existing?.overrideHalfLifeHours) {
        mutableStateOf(formatCompactDecimal(existing?.overrideHalfLifeHours ?: spec.halfLifeHours ?: 5.5, 2))
    }
    var noteText by remember(spec.id, existing?.note) {
        mutableStateOf(existing?.note.orEmpty())
    }
    var submitted by remember(spec.id) { mutableStateOf(false) }
    var errorText by remember { mutableStateOf<String?>(null) }

    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = "PERSONAL HALF-LIFE OVERRIDE (USER_OVERRIDE)",
            style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = "Personal override tagged explicitly on charts and ledger — never fabricated via CYP multipliers.",
            style = GooseType.Caption.copy(color = tokens.contentSecondary),
        )
        Spacer(Modifier.height(10.dp))

        LazyRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            itemsIndexed(
                items = kineticCompounds,
                key = { idx, c -> "pk_ov_${c.id}_$idx" },
            ) { idx, c ->
                PkFilterChip(
                    label = formatPkChipLabel(c),
                    selected = c.id == spec.id,
                    dotColor = resolvePkSeriesColor(pkSeriesColorRoleFor(c.id, idx), tokens),
                    onClick = {
                        selectedSpec = c
                        submitted = false
                        errorText = null
                    },
                )
            }
        }

        Spacer(Modifier.height(10.dp))
        val baseCatalog = PkCompoundCatalog.findByIdOrAlias(spec.id) ?: spec
        Text(
            text = "Population reference: ${formatHalfLifeSummary(baseCatalog)}",
            style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
        )
        Spacer(Modifier.height(8.dp))

        PkMonoTextField(
            value = overrideText,
            onValueChange = {
                overrideText = it
                submitted = false
                errorText = null
            },
            label = "Personal t½ (hours)",
            numeric = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(8.dp))
        PkMonoTextField(
            value = noteText,
            onValueChange = { noteText = it; submitted = false },
            label = "Optional rationale note",
            numeric = false,
            modifier = Modifier.fillMaxWidth(),
        )

        if (errorText != null) {
            Spacer(Modifier.height(6.dp))
            Text(text = errorText!!, style = GooseType.Caption.copy(color = tokens.signalWarning))
        }

        Spacer(Modifier.height(14.dp))
        GoosePrimaryButton(
            text = "Save Personal Override",
            onClick = {
                if (submitted) return@GoosePrimaryButton
                val v = overrideText.trim().toDoubleOrNull()
                if (v == null || !v.isFinite() || v <= 0.05 || v > 1000.0) {
                    errorText = "Enter a finite personal half-life between 0.05 and 1000 hours."
                    return@GoosePrimaryButton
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

        if (existing != null) {
            Spacer(Modifier.height(8.dp))
            PkSmallOptionChip(
                label = "RESET TO POPULATION DEFAULT",
                selected = false,
                onClick = { onDeleteOverride(spec.id) },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/**
 * Compact searchable compound picker backed by a virtualized [LazyRow].
 * Defaults to Tier 1 clinical + recently logged/selected compounds when the search query is blank,
 * and matches across the full catalog (including `dose.wiki` CC0 aliases) when typing.
 */
@Composable
internal fun PkSearchableCompoundPicker(
    allCompounds: List<PkCompoundSpec>,
    selectedCompoundId: String,
    recentCompoundIds: Set<String>,
    onSelect: (PkCompoundSpec) -> Unit,
) {
    val tokens = GooseTheme.tokens
    var query by remember { mutableStateOf("") }
    val visibleCompounds = remember(allCompounds, query, recentCompoundIds, selectedCompoundId) {
        filterCompoundsForPicker(
            allCompounds = allCompounds,
            query = query,
            recentlyLoggedIds = recentCompoundIds,
            selectedCompoundId = selectedCompoundId,
        )
    }

    PkMonoTextField(
        value = query,
        onValueChange = { query = it },
        label = "Search ${allCompounds.size} compounds (name or alias)",
        numeric = false,
        modifier = Modifier.fillMaxWidth(),
    )
    Spacer(Modifier.height(6.dp))
    if (visibleCompounds.isEmpty()) {
        Text(
            text = "No matching compounds for \"$query\".",
            style = GooseType.Caption.copy(color = tokens.contentSecondary),
        )
    } else {
        LazyRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            itemsIndexed(
                items = visibleCompounds,
                key = { idx, spec -> "pk_pick_${spec.id}_$idx" },
            ) { idx, spec ->
                PkFilterChip(
                    label = formatPkChipLabel(spec),
                    selected = spec.id == selectedCompoundId,
                    dotColor = resolvePkSeriesColor(pkSeriesColorRoleFor(spec.id, idx), tokens),
                    onClick = { onSelect(spec) },
                )
            }
        }
    }
}

@Composable
internal fun PkSmallOptionChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    Box(
        modifier = modifier
            .heightIn(min = 38.dp)
            .clip(GooseShapes.Control)
            .background(if (selected) tokens.surfaceElevated else tokens.surfaceInstrument)
            .border(
                0.5.dp,
                if (selected) tokens.contentPrimary else tokens.borderHairline,
                GooseShapes.Control,
            )
            .goosePressable(pressedScale = 0.96f, role = Role.Button, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = GooseType.MonoLabel.copy(
                color = if (selected) tokens.contentPrimary else tokens.contentSecondary,
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun PkMonoTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    numeric: Boolean,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label, style = GooseType.MonoCaption) },
        singleLine = true,
        textStyle = GooseType.MonoValue.copy(color = tokens.contentPrimary),
        keyboardOptions = if (numeric) KeyboardOptions(keyboardType = KeyboardType.Decimal) else KeyboardOptions.Default,
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = tokens.contentPrimary,
            unfocusedBorderColor = tokens.borderGridRule,
            focusedContainerColor = tokens.surfaceInstrument,
            unfocusedContainerColor = tokens.surfaceInstrument,
            focusedTextColor = tokens.contentPrimary,
            unfocusedTextColor = tokens.contentPrimary,
        ),
        modifier = modifier,
    )
}

internal fun resolvePresetDoseQuantity(preset: PkPreset): DoseQuantity =
    when (preset.mode) {
        PkPresetMode.VIAL_RECONSTITUTION -> DoseQuantity(preset.defaultCountOrDose, DoseUnit.MG)
        PkPresetMode.CAPSULE_TABLET,
        PkPresetMode.CLICK_PEN,
        -> {
            val strength = preset.unitStrengthMg
            val conv = if (strength != null) {
                PkReconstitutionMath.computeUnitPresetTotalOrNull(strength, preset.defaultCountOrDose)
            } else null
            if (conv != null && preset.unit.family == UnitFamily.MASS) {
                conv.toCanonicalQuantity(preset.unit)
            } else {
                DoseQuantity(preset.defaultCountOrDose, preset.unit)
            }
        }
    }
