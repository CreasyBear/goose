package com.noop.ui.biohack

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import com.noop.biohack.PkInventoryItem
import com.noop.biohack.PkPreset
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkPresetMode
import com.noop.biohack.pk.PkReconstitutionMath
import com.noop.biohack.pk.UnitFamily
import com.noop.ui.designsystem.GooseGhostButton
import com.noop.ui.designsystem.GooseKeyValueRow
import com.noop.ui.designsystem.GoosePrimaryButton
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseSectionLabel
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseStatusStrip
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTextField
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.GooseUnderlineTabs
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import java.util.UUID

private val SUPPLY_UNIT_PRESETS: List<String> = listOf("doses", "shots", "capsules", "mL")

@Composable
internal fun InlineSupplyAndVialBody(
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
    var activeTab by remember(initialTab) { mutableStateOf(initialTab) }
    val initialCanonical = remember(initialCompoundId, allCompounds) { resolveCanonicalPkCompoundId(initialCompoundId, allCompounds) }
    var selectedSpec by remember(initialCanonical, allCompounds.size) {
        val match = initialCanonical?.let { id -> allCompounds.firstOrNull { it.id.equals(id, ignoreCase = true) } }
            ?: allCompounds.firstOrNull { it.id == PkCompoundCatalog.TIRZEPATIDE_SC.id }
            ?: allCompounds.first()
        mutableStateOf(match)
    }
    val compoundPresets = remember(savedPresets, selectedSpec.id) {
        savedPresets.filter { it.compoundId.equals(selectedSpec.id, ignoreCase = true) }
    }
    val currentInventory = inventoryByCompoundId[selectedSpec.id.lowercase(Locale.US)]

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
        GooseUnderlineTabs(items = PkReconstitutionSheetTab.entries.map { it to it.label }, selected = activeTab, onSelect = { activeTab = it })
        CompoundCatalogSelector(
            allCompounds = allCompounds,
            selectedCompoundId = selectedSpec.id,
            recentCompoundIds = inventoryByCompoundId.keys + savedPresets.map { it.compoundId },
            onSelect = { selectedSpec = it },
        )
        when (activeTab) {
            PkReconstitutionSheetTab.VIAL_U100 -> InlineVialCalculator(
                spec = selectedSpec,
                savedPresets = compoundPresets.filter { it.mode == PkPresetMode.VIAL_RECONSTITUTION },
                onSavePreset = onSavePreset,
                onDeletePreset = onDeletePreset,
                onApplyDose = onApplyPresetDose,
            )
            PkReconstitutionSheetTab.CAPSULE_PEN -> InlineUnitPresetBuilder(
                spec = selectedSpec,
                savedPresets = compoundPresets.filter { it.mode != PkPresetMode.VIAL_RECONSTITUTION },
                onSavePreset = onSavePreset,
                onDeletePreset = onDeletePreset,
                onApplyDose = onApplyPresetDose,
            )
            PkReconstitutionSheetTab.SUPPLY -> InlineSupplyEditor(
                spec = selectedSpec,
                currentInventory = currentInventory,
                onSaveInventory = onSaveInventory,
                onDeleteInventory = onDeleteInventory,
            )
        }
    }
}

@Composable
private fun InlineVialCalculator(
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

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
            GooseTextField(vialMgText, { vialMgText = it; errorText = null }, label = "Vial", suffix = "mg", keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.weight(1f))
            GooseTextField(diluentMlText, { diluentMlText = it; errorText = null }, label = "Diluent", suffix = "mL", keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.weight(1f))
            GooseTextField(targetDoseText, { targetDoseText = it; errorText = null }, label = "Dose", suffix = "mg", keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.weight(1f))
        }
        GooseKeyValueRow(key = "Draw volume (U-100)", value = if (result != null) "${result.formatU100Units()} · ${result.formatDrawMl()}" else "—")
        GooseKeyValueRow(key = "Concentration", value = result?.formatConcentration() ?: "—")
        result?.let { GooseKeyValueRow(key = "Per vial", value = "${it.formatDosesPerVial()} · ${formatTrimmedPlotNumber(it.mgPerTenU100Units)} mg / 10 units") }
        Text(PkReconstitutionMath.ARITHMETIC_DISCLAIMER, style = GooseType.Caption.copy(color = tokens.contentTertiary))
        GooseTextField(labelText, { labelText = it }, label = "Preset label (optional)")
        if (savedPresets.isNotEmpty()) {
            SavedPresetList(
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
        errorText?.let { Text(it, style = GooseType.Caption.copy(color = tokens.signalWarning)) }
        GoosePrimaryButton(
            text = if (result != null) "Save preset (${result.formatU100Units()})" else "Save vial preset",
            onClick = {
                if (result == null) {
                    errorText = "Enter positive finite numbers for vial mg, diluent mL, and target dose."
                    return@GoosePrimaryButton
                }
                val computedLabel = labelText.trim().ifBlank { "${formatPkChipLabel(spec)} ${formatTrimmedPlotNumber(result.targetDoseMg)}mg · ${result.formatU100Units()}" }
                onSavePreset(
                    PkPreset(
                        id = "preset_${UUID.randomUUID().toString().take(8)}", compoundId = spec.id, label = computedLabel,
                        mode = PkPresetMode.VIAL_RECONSTITUTION, vialMg = result.vialTotalMg, diluentMl = result.diluentMl,
                        defaultCountOrDose = result.targetDoseMg, unit = DoseUnit.MG, createdAtEpochSec = Instant.now().epochSecond,
                    ),
                )
                onApplyDose?.invoke(spec.id, DoseQuantity(result.targetDoseMg, DoseUnit.MG), computedLabel)
            },
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun InlineUnitPresetBuilder(
    spec: PkCompoundSpec,
    savedPresets: List<PkPreset>,
    onSavePreset: (PkPreset) -> Unit,
    onDeletePreset: (String) -> Unit,
    onApplyDose: ((compoundId: String, quantity: DoseQuantity, label: String) -> Unit)?,
) {
    val tokens = GooseTheme.tokens
    var mode by remember(spec.id) { mutableStateOf(PkPresetMode.CAPSULE_TABLET) }
    var strengthMgText by remember(spec.id) { mutableStateOf(formatTrimmedPlotNumber(spec.defaultDose.toCanonical().coerceAtLeast(0.5))) }
    var countText by remember(spec.id) { mutableStateOf("1") }
    var displayUnit by remember(spec.id) {
        mutableStateOf(if (spec.defaultDose.unit.family == UnitFamily.MASS) spec.defaultDose.unit else DoseUnit.MG)
    }
    var labelText by remember(spec.id) { mutableStateOf("") }
    var errorText by remember(spec.id) { mutableStateOf<String?>(null) }

    val conv = remember(strengthMgText, countText) {
        PkReconstitutionMath.computeUnitPresetTotalOrNull(strengthMgText.trim().toDoubleOrNull(), countText.trim().toDoubleOrNull())
    }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
        GooseUnderlineTabs(items = listOf(PkPresetMode.CAPSULE_TABLET, PkPresetMode.CLICK_PEN).map { it to it.label }, selected = mode, onSelect = { mode = it })
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
            GooseTextField(strengthMgText, { strengthMgText = it; errorText = null }, label = if (mode == PkPresetMode.CLICK_PEN) "Per click" else "Per unit", suffix = "mg", keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.weight(1f))
            GooseTextField(countText, { countText = it; errorText = null }, label = if (mode == PkPresetMode.CLICK_PEN) "Clicks" else "Count", keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.weight(1f))
        }
        GooseUnderlineTabs(items = listOf(DoseUnit.MCG, DoseUnit.MG, DoseUnit.G).map { it to it.symbol }, selected = displayUnit, onSelect = { displayUnit = it })
        GooseKeyValueRow(key = "Total", value = conv?.formatCompact(displayUnit) ?: "— ${displayUnit.symbol}")
        Text(PkReconstitutionMath.ARITHMETIC_DISCLAIMER, style = GooseType.Caption.copy(color = tokens.contentTertiary))
        GooseTextField(labelText, { labelText = it }, label = "Preset label (optional)")
        if (savedPresets.isNotEmpty()) {
            SavedPresetList(
                presets = savedPresets,
                onSelect = { p ->
                    val str = p.unitStrengthMg ?: p.defaultCountOrDose
                    strengthMgText = formatTrimmedPlotNumber(str)
                    countText = formatTrimmedPlotNumber(p.defaultCountOrDose)
                    labelText = p.label
                    PkReconstitutionMath.computeUnitPresetTotalOrNull(str, p.defaultCountOrDose)?.let { onApplyDose?.invoke(spec.id, it.toCanonicalQuantity(p.unit), p.label) }
                },
                onDelete = onDeletePreset,
            )
        }
        errorText?.let { Text(it, style = GooseType.Caption.copy(color = tokens.signalWarning)) }
        GoosePrimaryButton(
            text = if (conv != null) "Save preset (${conv.formatCompact(displayUnit)})" else "Save unit preset",
            onClick = {
                if (conv == null) {
                    errorText = "Enter positive finite numbers for unit strength and count."
                    return@GoosePrimaryButton
                }
                val unitWord = if (mode == PkPresetMode.CLICK_PEN) "clicks" else "×"
                val computedLabel = labelText.trim().ifBlank { "${formatPkChipLabel(spec)} ${formatTrimmedPlotNumber(conv.unitStrengthMg)}mg $unitWord ${formatTrimmedPlotNumber(conv.count)}" }
                onSavePreset(
                    PkPreset(
                        id = "preset_${UUID.randomUUID().toString().take(8)}", compoundId = spec.id, label = computedLabel,
                        mode = mode, unitStrengthMg = conv.unitStrengthMg, defaultCountOrDose = conv.count,
                        unit = displayUnit, createdAtEpochSec = Instant.now().epochSecond,
                    ),
                )
                onApplyDose?.invoke(spec.id, conv.toCanonicalQuantity(displayUnit), computedLabel)
            },
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun SavedPresetList(
    presets: List<PkPreset>,
    onSelect: (PkPreset) -> Unit,
    onDelete: (String) -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        GooseSectionLabel("Saved presets")
        presets.forEach { preset ->
            key(preset.id) {
                GooseRecordRow(
                    title = preset.label,
                    trailingContent = { GooseTextDoor("Delete", onClick = { onDelete(preset.id) }) },
                    showChevron = false,
                    onClick = { onSelect(preset) },
                )
            }
        }
    }
}

@Composable
private fun InlineSupplyEditor(
    spec: PkCompoundSpec,
    currentInventory: PkInventoryItem?,
    onSaveInventory: (PkInventoryItem) -> Unit,
    onDeleteInventory: (String) -> Unit,
) {
    val tokens = GooseTheme.tokens
    var unitLabel by remember(spec.id, currentInventory?.unitLabel) { mutableStateOf(currentInventory?.unitLabel ?: "doses") }
    var remainingText by remember(spec.id, currentInventory?.remainingAmount) { mutableStateOf(formatTrimmedPlotNumber(currentInventory?.remainingAmount ?: 4.0)) }
    var thresholdText by remember(spec.id, currentInventory?.lowThreshold) { mutableStateOf(formatTrimmedPlotNumber(currentInventory?.lowThreshold ?: 2.0)) }
    var errorText by remember(spec.id) { mutableStateOf<String?>(null) }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
        GooseSectionLabel("Unit")
        GooseUnderlineTabs(items = SUPPLY_UNIT_PRESETS.map { it to it }, selected = unitLabel, onSelect = { unitLabel = it })
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
            GooseTextField(remainingText, { remainingText = it; errorText = null }, label = "Remaining", suffix = unitLabel, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.weight(1f))
            GooseTextField(thresholdText, { thresholdText = it; errorText = null }, label = "Low alert", suffix = unitLabel, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.weight(1f))
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            listOf(4, 8, 30).forEach { addAmt ->
                GooseTextDoor("+$addAmt refill", onClick = {
                    val cur = remainingText.trim().toDoubleOrNull()?.coerceAtLeast(0.0) ?: 0.0
                    remainingText = formatTrimmedPlotNumber(cur + addAmt)
                    errorText = null
                })
            }
        }
        errorText?.let { Text(it, style = GooseType.Caption.copy(color = tokens.signalWarning)) }
        GoosePrimaryButton(
            text = "Save supply counter",
            onClick = {
                val rem = remainingText.trim().toDoubleOrNull()
                val thr = thresholdText.trim().toDoubleOrNull() ?: 0.0
                if (rem == null || !rem.isFinite() || rem < 0.0 || !thr.isFinite() || thr < 0.0) {
                    errorText = "Enter non-negative finite numbers for remaining supply and low threshold."
                    return@GoosePrimaryButton
                }
                onSaveInventory(PkInventoryItem(spec.id, unitLabel.trim().ifBlank { "doses" }, rem, thr, Instant.now().epochSecond))
            },
            modifier = Modifier.fillMaxWidth(),
        )
        if (currentInventory != null) {
            GooseGhostButton(text = "Remove supply counter", onClick = { onDeleteInventory(spec.id) }, modifier = Modifier.fillMaxWidth())
        }
    }
}

@Composable
internal fun SupplyStatusLine(
    item: PkInventoryItem,
    onClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val low = item.isLowSupply
    val text = buildString {
        if (low) append("Low · ")
        append("${formatTrimmedPlotNumber(item.remainingAmount)} ${item.unitLabel} left")
    }
    GooseStatusStrip(
        title = text,
        modifier = modifier,
        dotColor = if (low) tokens.signalWarning else tokens.contentTertiary,
        actionLabel = if (onClick != null) "Supply" else null,
        onAction = onClick,
    )
}
