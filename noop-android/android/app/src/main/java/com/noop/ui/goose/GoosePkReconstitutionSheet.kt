package com.noop.ui.goose

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.noop.biohack.PkInventoryItem
import com.noop.biohack.PkPreset
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkOverlapNote
import com.noop.biohack.pk.PkOverlapNotes
import com.noop.biohack.pk.PkPresetMode
import com.noop.biohack.pk.PkReconstitutionMath
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import java.util.UUID

internal enum class PkReconstitutionSheetTab(val label: String) {
    VIAL_U100("VIAL + U-100"),
    CAPSULE_PEN("CAPSULE / PEN"),
    SUPPLY("SUPPLY"),
}

private val SUPPLY_UNIT_PRESETS: List<String> = listOf("doses", "shots", "capsules", "mL")

/**
 * Clean Braun/Leica full-screen dialog & inline panels for Vial Reconstitution (`mg/mL` + `U-100 units`),
 * Capsule/Tablet/Click-Pen presets, and tracking remaining supply / refill thresholds.
 *
 * Strictly arithmetic unit conversion — zero medical or dosing advice.
 */
@Composable
internal fun GoosePkReconstitutionSheet(
    allCompounds: List<PkCompoundSpec>,
    savedPresets: List<PkPreset>,
    inventoryByCompoundId: Map<String, PkInventoryItem>,
    initialCompoundId: String? = null,
    initialTab: PkReconstitutionSheetTab = PkReconstitutionSheetTab.VIAL_U100,
    onDismiss: () -> Unit,
    onSavePreset: (PkPreset) -> Unit,
    onDeletePreset: (String) -> Unit,
    onApplyPresetDose: ((compoundId: String, quantity: DoseQuantity, label: String) -> Unit)? = null,
    onSaveInventory: (PkInventoryItem) -> Unit,
    onDeleteInventory: (String) -> Unit,
) {
    RegisterGooseLandscapeBlocker(GooseLandscapeBlocker.DOSE_LOGGER)
    val tokens = GooseTheme.tokens
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(tokens.surfaceInstrument)
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding(),
        ) {
            GooseSubpageHeader(
                title = "Presets, Vial & Supply",
                subtitle = "ARITHMETIC CONVERSION & INVENTORY",
                onBack = onDismiss,
                instrumentMode = true,
            )
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 12.dp),
            ) {
                PkInlineSupplyAndVialSection(
                    allCompounds = allCompounds,
                    savedPresets = savedPresets,
                    inventoryByCompoundId = inventoryByCompoundId,
                    initialCompoundId = initialCompoundId,
                    initialTab = initialTab,
                    onSavePreset = onSavePreset,
                    onDeletePreset = onDeletePreset,
                    onApplyPresetDose = onApplyPresetDose,
                    onSaveInventory = onSaveInventory,
                    onDeleteInventory = onDeleteInventory,
                )
            }
        }
    }
}

@Composable
internal fun PkInlineSupplyAndVialSection(
    allCompounds: List<PkCompoundSpec>,
    savedPresets: List<PkPreset>,
    inventoryByCompoundId: Map<String, PkInventoryItem>,
    initialCompoundId: String? = null,
    initialTab: PkReconstitutionSheetTab = PkReconstitutionSheetTab.VIAL_U100,
    onSavePreset: (PkPreset) -> Unit,
    onDeletePreset: (String) -> Unit,
    onApplyPresetDose: ((compoundId: String, quantity: DoseQuantity, label: String) -> Unit)? = null,
    onSaveInventory: (PkInventoryItem) -> Unit,
    onDeleteInventory: (String) -> Unit,
) {
    val tokens = GooseTheme.tokens
    var activeTab by remember(initialTab) { mutableStateOf(initialTab) }
    val initialCanonical = remember(initialCompoundId, allCompounds) {
        resolveCanonicalPkCompoundId(initialCompoundId, allCompounds)
    }
    var selectedSpec by remember(initialCanonical, allCompounds.size) {
        val match = initialCanonical?.let { id ->
            allCompounds.firstOrNull { it.id.equals(id, ignoreCase = true) }
        } ?: allCompounds.firstOrNull { it.id == PkCompoundCatalog.TIRZEPATIDE_SC.id }
            ?: allCompounds.first()
        mutableStateOf(match)
    }

    val compoundPresets = remember(savedPresets, selectedSpec.id) {
        savedPresets.filter { it.compoundId.equals(selectedSpec.id, ignoreCase = true) }
    }
    val currentInventory = inventoryByCompoundId[selectedSpec.id.lowercase(Locale.US)]

    PkReconstitutionTabRow(selected = activeTab, onSelect = { activeTab = it })
    Spacer(Modifier.height(12.dp))

    Text(
        text = "COMPOUND",
        style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
    )
    Spacer(Modifier.height(6.dp))
    PkSearchableCompoundPicker(
        allCompounds = allCompounds,
        selectedCompoundId = selectedSpec.id,
        recentCompoundIds = inventoryByCompoundId.keys + savedPresets.map { it.compoundId },
        onSelect = { selectedSpec = it },
    )
    Spacer(Modifier.height(12.dp))

    when (activeTab) {
        PkReconstitutionSheetTab.VIAL_U100 -> PkInlineVialReconstitutionPanel(
            spec = selectedSpec,
            savedPresets = compoundPresets.filter { it.mode == PkPresetMode.VIAL_RECONSTITUTION },
            onSavePreset = onSavePreset,
            onDeletePreset = onDeletePreset,
            onApplyDose = onApplyPresetDose,
        )
        PkReconstitutionSheetTab.CAPSULE_PEN -> PkReconstitutionUnitSection(
            spec = selectedSpec,
            savedPresets = compoundPresets.filter { it.mode != PkPresetMode.VIAL_RECONSTITUTION },
            onSavePreset = onSavePreset,
            onDeletePreset = onDeletePreset,
            onApplyDose = onApplyPresetDose,
        )
        PkReconstitutionSheetTab.SUPPLY -> PkInlineSupplyEditorPanel(
            spec = selectedSpec,
            currentInventory = currentInventory,
            onSaveInventory = onSaveInventory,
            onDeleteInventory = onDeleteInventory,
        )
    }
}

@Composable
private fun PkReconstitutionTabRow(
    selected: PkReconstitutionSheetTab,
    onSelect: (PkReconstitutionSheetTab) -> Unit,
) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        PkReconstitutionSheetTab.entries.forEach { tab ->
            val active = tab == selected
            Box(
                modifier = Modifier
                    .heightIn(min = 36.dp)
                    .clip(GooseShapes.Control)
                    .background(if (active) tokens.surfaceElevated else tokens.surfaceInstrument)
                    .border(
                        0.5.dp,
                        if (active) tokens.contentPrimary else tokens.borderHairline,
                        GooseShapes.Control,
                    )
                    .goosePressable(pressedScale = 0.96f, role = Role.Tab) { onSelect(tab) }
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = tab.label,
                    style = GooseType.MonoLabel.copy(
                        color = if (active) tokens.contentPrimary else tokens.contentSecondary,
                    ),
                )
            }
        }
    }
}

@Composable
internal fun PkInlineVialReconstitutionPanel(
    spec: PkCompoundSpec,
    savedPresets: List<PkPreset>,
    onSavePreset: (PkPreset) -> Unit,
    onDeletePreset: (String) -> Unit,
    onApplyDose: ((compoundId: String, quantity: DoseQuantity, label: String) -> Unit)?,
) {
    val tokens = GooseTheme.tokens
    var vialMgText by remember(spec.id) { mutableStateOf("10") }
    var diluentMlText by remember(spec.id) { mutableStateOf("2.0") }
    var targetDoseText by remember(spec.id) { mutableStateOf(formatTrimmedPlotNumber(spec.defaultDose.toCanonical().coerceAtLeast(0.5))) }
    var labelText by remember(spec.id) { mutableStateOf("") }
    var errorText by remember(spec.id) { mutableStateOf<String?>(null) }

    val result = remember(vialMgText, diluentMlText, targetDoseText) {
        PkReconstitutionMath.computeVialReconstitutionOrNull(
            vialTotalMg = vialMgText.trim().toDoubleOrNull(),
            diluentMl = diluentMlText.trim().toDoubleOrNull(),
            targetDoseMg = targetDoseText.trim().toDoubleOrNull(),
        )
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        PkMonoTextField(
            value = vialMgText,
            onValueChange = { vialMgText = it; errorText = null },
            label = "Vial (mg)",
            numeric = true,
            modifier = Modifier.weight(1f),
        )
        PkMonoTextField(
            value = diluentMlText,
            onValueChange = { diluentMlText = it; errorText = null },
            label = "Diluent (mL)",
            numeric = true,
            modifier = Modifier.weight(1f),
        )
        PkMonoTextField(
            value = targetDoseText,
            onValueChange = { targetDoseText = it; errorText = null },
            label = "Dose (mg)",
            numeric = true,
            modifier = Modifier.weight(1f),
        )
    }

    Spacer(Modifier.height(10.dp))
    PkVialLiveReadoutCard(result = result)

    Spacer(Modifier.height(10.dp))
    PkMonoTextField(
        value = labelText,
        onValueChange = { labelText = it },
        label = "Preset label (optional)",
        numeric = false,
        modifier = Modifier.fillMaxWidth(),
    )

    if (savedPresets.isNotEmpty()) {
        Spacer(Modifier.height(10.dp))
        PkSavedPresetChipsRow(
            presets = savedPresets,
            onSelect = { p ->
                p.vialMg?.let { vialMgText = formatTrimmedPlotNumber(it) }
                p.diluentMl?.let { diluentMlText = formatTrimmedPlotNumber(it) }
                targetDoseText = formatTrimmedPlotNumber(p.defaultCountOrDose)
                labelText = p.label
                onApplyDose?.invoke(spec.id, DoseQuantity(p.defaultCountOrDose, DoseUnit.MG), p.label)
            },
            onDelete = onDeletePreset,
        )
    }

    if (errorText != null) {
        Spacer(Modifier.height(6.dp))
        Text(text = errorText!!, style = GooseType.Caption.copy(color = tokens.signalWarning))
    }

    Spacer(Modifier.height(14.dp))
    GoosePrimaryButton(
        text = if (result != null) {
            "Save Preset (${result.formatU100Units()})"
        } else {
            "Save Vial Preset"
        },
        onClick = {
            if (result == null) {
                errorText = "Enter positive finite numbers for vial mg, diluent mL, and target dose."
                return@GoosePrimaryButton
            }
            val computedLabel = labelText.trim().ifBlank {
                "${formatPkChipLabel(spec)} ${formatTrimmedPlotNumber(result.targetDoseMg)}mg · ${result.formatU100Units()}"
            }
            val preset = PkPreset(
                id = "preset_${UUID.randomUUID().toString().take(8)}",
                compoundId = spec.id,
                label = computedLabel,
                mode = PkPresetMode.VIAL_RECONSTITUTION,
                vialMg = result.vialTotalMg,
                diluentMl = result.diluentMl,
                defaultCountOrDose = result.targetDoseMg,
                unit = DoseUnit.MG,
                createdAtEpochSec = Instant.now().epochSecond,
            )
            onSavePreset(preset)
            onApplyDose?.invoke(spec.id, DoseQuantity(result.targetDoseMg, DoseUnit.MG), computedLabel)
        },
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun PkVialLiveReadoutCard(result: com.noop.biohack.pk.VialReconstitutionResult?) {
    val tokens = GooseTheme.tokens
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(GooseShapes.Card)
            .background(tokens.surfaceInstrument)
            .border(0.5.dp, tokens.borderGridRule, GooseShapes.Card)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "DRAW VOLUME (U-100)",
                style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
            )
            Text(
                text = result?.formatConcentration() ?: "— mg/mL",
                style = GooseType.MonoCaption.copy(color = tokens.signalLabActive),
            )
        }
        Text(
            text = if (result != null) "${result.formatU100Units()} · ${result.formatDrawMl()}" else "— units · — mL",
            style = GooseType.MonoMetric.copy(color = tokens.contentPrimary),
        )
        if (result != null) {
            Text(
                text = "${result.formatDosesPerVial()} · ${formatTrimmedPlotNumber(result.mgPerTenU100Units)} mg / 10 units",
                style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
            )
        }
        Text(
            text = PkReconstitutionMath.ARITHMETIC_DISCLAIMER,
            style = GooseType.Caption.copy(color = tokens.contentTertiary),
        )
    }
}

@Composable
private fun PkReconstitutionUnitSection(
    spec: PkCompoundSpec,
    savedPresets: List<PkPreset>,
    onSavePreset: (PkPreset) -> Unit,
    onDeletePreset: (String) -> Unit,
    onApplyDose: ((compoundId: String, quantity: DoseQuantity, label: String) -> Unit)?,
) {
    val tokens = GooseTheme.tokens
    var mode by remember(spec.id) { mutableStateOf(PkPresetMode.CAPSULE_TABLET) }
    var strengthMgText by remember(spec.id) {
        mutableStateOf(formatTrimmedPlotNumber(spec.defaultDose.toCanonical().coerceAtLeast(0.5)))
    }
    var countText by remember(spec.id) { mutableStateOf("1") }
    var displayUnit by remember(spec.id) {
        val defaultMassUnit = if (spec.defaultDose.unit.family == com.noop.biohack.pk.UnitFamily.MASS) {
            spec.defaultDose.unit
        } else {
            DoseUnit.MG
        }
        mutableStateOf(defaultMassUnit)
    }
    var labelText by remember(spec.id) { mutableStateOf("") }
    var errorText by remember(spec.id) { mutableStateOf<String?>(null) }

    val conv = remember(strengthMgText, countText) {
        PkReconstitutionMath.computeUnitPresetTotalOrNull(
            unitStrengthMg = strengthMgText.trim().toDoubleOrNull(),
            count = countText.trim().toDoubleOrNull(),
        )
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        listOf(PkPresetMode.CAPSULE_TABLET, PkPresetMode.CLICK_PEN).forEach { m ->
            PkSmallOptionChip(
                label = m.label,
                selected = mode == m,
                onClick = { mode = m },
                modifier = Modifier.weight(1f),
            )
        }
    }

    Spacer(Modifier.height(10.dp))
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        PkMonoTextField(
            value = strengthMgText,
            onValueChange = { strengthMgText = it; errorText = null },
            label = if (mode == PkPresetMode.CLICK_PEN) "mg / click" else "mg / unit",
            numeric = true,
            modifier = Modifier.weight(1f),
        )
        PkMonoTextField(
            value = countText,
            onValueChange = { countText = it; errorText = null },
            label = if (mode == PkPresetMode.CLICK_PEN) "Clicks" else "Count",
            numeric = true,
            modifier = Modifier.weight(1f),
        )
    }

    Spacer(Modifier.height(8.dp))
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        listOf(DoseUnit.MCG, DoseUnit.MG, DoseUnit.G).forEach { u ->
            PkSmallOptionChip(
                label = u.symbol,
                selected = displayUnit == u,
                onClick = { displayUnit = u },
                modifier = Modifier.weight(1f),
            )
        }
    }

    Spacer(Modifier.height(10.dp))
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(GooseShapes.Card)
            .background(tokens.surfaceInstrument)
            .border(0.5.dp, tokens.borderGridRule, GooseShapes.Card)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = "CANONICAL TOTAL",
            style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
        )
        Text(
            text = conv?.formatCompact(displayUnit) ?: "— ${displayUnit.symbol}",
            style = GooseType.MonoMetric.copy(color = tokens.contentPrimary),
        )
        Text(
            text = PkReconstitutionMath.ARITHMETIC_DISCLAIMER,
            style = GooseType.Caption.copy(color = tokens.contentTertiary),
        )
    }

    Spacer(Modifier.height(10.dp))
    PkMonoTextField(
        value = labelText,
        onValueChange = { labelText = it },
        label = "Preset label (optional)",
        numeric = false,
        modifier = Modifier.fillMaxWidth(),
    )

    if (savedPresets.isNotEmpty()) {
        Spacer(Modifier.height(10.dp))
        PkSavedPresetChipsRow(
            presets = savedPresets,
            onSelect = { p ->
                val str = p.unitStrengthMg ?: p.defaultCountOrDose
                val cnt = p.defaultCountOrDose
                strengthMgText = formatTrimmedPlotNumber(str)
                countText = formatTrimmedPlotNumber(cnt)
                labelText = p.label
                val total = PkReconstitutionMath.computeUnitPresetTotalOrNull(str, cnt)
                if (total != null) {
                    onApplyDose?.invoke(spec.id, total.toCanonicalQuantity(p.unit), p.label)
                }
            },
            onDelete = onDeletePreset,
        )
    }

    if (errorText != null) {
        Spacer(Modifier.height(6.dp))
        Text(text = errorText!!, style = GooseType.Caption.copy(color = tokens.signalWarning))
    }

    Spacer(Modifier.height(14.dp))
    GoosePrimaryButton(
        text = if (conv != null) "Save Preset (${conv.formatCompact(displayUnit)})" else "Save Unit Preset",
        onClick = {
            if (conv == null) {
                errorText = "Enter positive finite numbers for unit strength and count."
                return@GoosePrimaryButton
            }
            val unitWord = if (mode == PkPresetMode.CLICK_PEN) "clicks" else "×"
            val computedLabel = labelText.trim().ifBlank {
                "${formatPkChipLabel(spec)} ${formatTrimmedPlotNumber(conv.unitStrengthMg)}mg $unitWord ${formatTrimmedPlotNumber(conv.count)}"
            }
            val preset = PkPreset(
                id = "preset_${UUID.randomUUID().toString().take(8)}",
                compoundId = spec.id,
                label = computedLabel,
                mode = mode,
                unitStrengthMg = conv.unitStrengthMg,
                defaultCountOrDose = conv.count,
                unit = displayUnit,
                createdAtEpochSec = Instant.now().epochSecond,
            )
            onSavePreset(preset)
            onApplyDose?.invoke(spec.id, conv.toCanonicalQuantity(displayUnit), computedLabel)
        },
        modifier = Modifier.fillMaxWidth(),
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PkSavedPresetChipsRow(
    presets: List<PkPreset>,
    onSelect: (PkPreset) -> Unit,
    onDelete: (String) -> Unit,
) {
    val tokens = GooseTheme.tokens
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = "SAVED PRESETS",
            style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
        )
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            presets.forEach { preset ->
                Row(
                    modifier = Modifier
                        .clip(GooseShapes.Control)
                        .background(tokens.surfaceInstrument)
                        .border(0.5.dp, tokens.borderGridRule, GooseShapes.Control)
                        .padding(start = 10.dp, end = 6.dp, top = 5.dp, bottom = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = preset.label,
                        style = GooseType.MonoCaption.copy(color = tokens.contentPrimary),
                        modifier = Modifier.goosePressable(pressedScale = 0.96f, role = Role.Button) {
                            onSelect(preset)
                        },
                    )
                    Text(
                        text = "×",
                        style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
                        modifier = Modifier
                            .goosePressable(pressedScale = 0.9f, role = Role.Button) { onDelete(preset.id) }
                            .padding(horizontal = 2.dp),
                    )
                }
            }
        }
    }
}

@Composable
internal fun PkInlineSupplyEditorPanel(
    spec: PkCompoundSpec,
    currentInventory: PkInventoryItem?,
    onSaveInventory: (PkInventoryItem) -> Unit,
    onDeleteInventory: (String) -> Unit,
) {
    val tokens = GooseTheme.tokens
    var unitLabel by remember(spec.id, currentInventory?.unitLabel) {
        mutableStateOf(currentInventory?.unitLabel ?: "doses")
    }
    var remainingText by remember(spec.id, currentInventory?.remainingAmount) {
        mutableStateOf(formatTrimmedPlotNumber(currentInventory?.remainingAmount ?: 4.0))
    }
    var thresholdText by remember(spec.id, currentInventory?.lowThreshold) {
        mutableStateOf(formatTrimmedPlotNumber(currentInventory?.lowThreshold ?: 2.0))
    }
    var errorText by remember(spec.id) { mutableStateOf<String?>(null) }

    Text(
        text = "UNIT LABEL",
        style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
    )
    Spacer(Modifier.height(6.dp))
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        SUPPLY_UNIT_PRESETS.forEach { u ->
            PkSmallOptionChip(
                label = u,
                selected = unitLabel.equals(u, ignoreCase = true),
                onClick = { unitLabel = u },
                modifier = Modifier.weight(1f),
            )
        }
    }

    Spacer(Modifier.height(10.dp))
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        PkMonoTextField(
            value = remainingText,
            onValueChange = { remainingText = it; errorText = null },
            label = "Remaining ($unitLabel)",
            numeric = true,
            modifier = Modifier.weight(1f),
        )
        PkMonoTextField(
            value = thresholdText,
            onValueChange = { thresholdText = it; errorText = null },
            label = "Low alert <= ",
            numeric = true,
            modifier = Modifier.weight(1f),
        )
    }

    Spacer(Modifier.height(8.dp))
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        listOf(4, 8, 30).forEach { addAmt ->
            PkSmallOptionChip(
                label = "+$addAmt refill",
                selected = false,
                onClick = {
                    val cur = remainingText.trim().toDoubleOrNull()?.coerceAtLeast(0.0) ?: 0.0
                    remainingText = formatTrimmedPlotNumber(cur + addAmt)
                    errorText = null
                },
                modifier = Modifier.weight(1f),
            )
        }
    }

    if (errorText != null) {
        Spacer(Modifier.height(6.dp))
        Text(text = errorText!!, style = GooseType.Caption.copy(color = tokens.signalWarning))
    }

    Spacer(Modifier.height(14.dp))
    GoosePrimaryButton(
        text = "Save Supply Counter",
        onClick = {
            val rem = remainingText.trim().toDoubleOrNull()
            val thr = thresholdText.trim().toDoubleOrNull() ?: 0.0
            if (rem == null || !rem.isFinite() || rem < 0.0 || !thr.isFinite() || thr < 0.0) {
                errorText = "Enter non-negative finite numbers for remaining supply and low threshold."
                return@GoosePrimaryButton
            }
            onSaveInventory(
                PkInventoryItem(
                    compoundId = spec.id,
                    unitLabel = unitLabel.trim().ifBlank { "doses" },
                    remainingAmount = rem,
                    lowThreshold = thr,
                    updatedAtEpochSec = Instant.now().epochSecond,
                ),
            )
        },
        modifier = Modifier.fillMaxWidth(),
    )

    if (currentInventory != null) {
        Spacer(Modifier.height(8.dp))
        GooseGhostButton(
            text = "Remove Supply Counter",
            onClick = { onDeleteInventory(spec.id) },
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/**
 * Subtle amber low-supply badge (or calm remaining counter) for `GoosePkScreen` & `GoosePkDoseSheet`.
 */
@Composable
internal fun GoosePkSupplyBadge(
    item: PkInventoryItem,
    onClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val low = item.isLowSupply
    val tint = if (low) tokens.signalWarning else tokens.contentSecondary
    val bg = if (low) tokens.signalWarning.copy(alpha = 0.14f) else tokens.surfaceElevated
    val border = if (low) tokens.signalWarning.copy(alpha = 0.65f) else tokens.borderGridRule
    val text = buildString {
        if (low) append("LOW · ")
        append("${formatTrimmedPlotNumber(item.remainingAmount)} ${item.unitLabel} left")
    }
    Box(
        modifier = modifier
            .clip(GooseShapes.Subtle)
            .background(bg)
            .border(0.5.dp, border, GooseShapes.Subtle)
            .then(
                if (onClick != null) Modifier.goosePressable(pressedScale = 0.96f, role = Role.Button, onClick = onClick)
                else Modifier,
            )
            .padding(horizontal = 7.dp, vertical = 3.dp),
    ) {
        Text(
            text = text,
            style = GooseType.MonoLabel.copy(color = tint),
            maxLines = 1,
        )
    }
}

/**
 * Observational active-window overlap notes strip rendered on `GoosePkScreen` and
 * `GoosePkDoseDetailScreen` when [PkOverlapNotes.findOverlaps] is non-empty.
 * Strictly factual FDA/clinical label timing notes — zero medical/prescriptive advice.
 */
@Composable
internal fun GoosePkOverlapNotesStrip(
    notes: List<PkOverlapNote>,
    zone: ZoneId,
    modifier: Modifier = Modifier,
) {
    if (notes.isEmpty()) return
    val tokens = GooseTheme.tokens
    GooseInstrumentPanel(
        title = "ACTIVE WINDOW NOTES",
        trailing = "OBSERVATIONAL",
        modifier = modifier,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            notes.forEachIndexed { idx, note ->
                PkOverlapNoteItemRow(note = note, zone = zone)
                if (idx < notes.lastIndex) {
                    GooseHairlineDivider()
                }
            }
            Text(
                text = PkOverlapNotes.OBSERVATIONAL_FOOTER,
                style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
            )
        }
    }
}

@Composable
private fun PkOverlapNoteItemRow(
    note: PkOverlapNote,
    zone: ZoneId,
) {
    val tokens = GooseTheme.tokens
    val span = "${formatEpochHm(note.overlapStartEpochSec, zone)}–${formatEpochHm(note.overlapEndEpochSec, zone)}"
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Box(
            modifier = Modifier
                .padding(top = 5.dp)
                .size(5.dp)
                .clip(CircleShape)
                .background(tokens.signalWarning),
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = note.headline,
                    style = GooseType.MonoCaption.copy(color = tokens.contentPrimary),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(end = 8.dp),
                )
                Text(
                    text = span,
                    style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                    maxLines = 1,
                )
            }
            Text(
                text = note.detail,
                style = GooseType.Caption.copy(color = tokens.contentSecondary),
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
