package com.noop.ui.biohack

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import com.noop.biohack.PkCompoundOverride
import com.noop.biohack.pk.FedState
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.UnitFamily
import com.noop.ui.designsystem.GooseGhostButton
import com.noop.ui.designsystem.GooseKeyValueRow
import com.noop.ui.designsystem.GoosePrimaryButton
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSectionLabel
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseSwitchRow
import com.noop.ui.designsystem.GooseTextField
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.GooseUnderlineTabs
import com.noop.ui.today.formatCompactDecimal
import java.time.Instant
import java.util.Locale

@Composable
internal fun CustomCompoundBuilder(
    onSaveCustomCompound: (PkCompoundSpec) -> Unit,
) {
    val tokens = GooseTheme.tokens
    var nameText by remember { mutableStateOf("") }
    var unitFamily by remember { mutableStateOf(UnitFamily.MASS) }
    var defaultUnit by remember(unitFamily) { mutableStateOf(allowedUnitsForFamily(unitFamily).first()) }
    var defaultAmountText by remember { mutableStateOf("100") }
    var modelChoice by remember { mutableStateOf(CustomCompoundModelChoice.BATEMAN_1COMP) }
    var peakHoursText by remember { mutableStateOf("1.0") }
    var halfLifeText by remember { mutableStateOf("4.0") }
    var bioText by remember { mutableStateOf("1.0") }
    var biomarkerKeyText by remember { mutableStateOf("") }
    var submitted by remember { mutableStateOf(false) }

    val validation = remember(
        nameText, unitFamily, defaultUnit, defaultAmountText,
        modelChoice, peakHoursText, halfLifeText, bioText, biomarkerKeyText,
    ) {
        validateCustomCompoundDraft(
            name = nameText,
            unitFamily = unitFamily,
            defaultUnit = defaultUnit,
            defaultAmountText = defaultAmountText,
            modelChoice = modelChoice,
            tmaxHoursText = peakHoursText,
            halfLifeHoursText = halfLifeText,
            bioavailabilityText = bioText,
            linkedBiomarkerKey = biomarkerKeyText,
        )
    }

    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
        Text("Create custom compound", style = GooseType.RowTitle.copy(color = tokens.contentPrimary))
        GooseTextField(
            value = nameText,
            onValueChange = { nameText = it; submitted = false },
            label = "Compound name",
        )
        GooseSectionLabel("Unit family")
        GooseUnderlineTabs(
            items = UnitFamily.entries.map { it to it.name.lowercase(Locale.US).replaceFirstChar { ch -> ch.titlecase(Locale.US) } },
            selected = unitFamily,
            onSelect = { unitFamily = it; submitted = false },
        )

        val units = allowedUnitsForFamily(unitFamily)
        if (units.size > 1) {
            GooseUnderlineTabs(items = units.map { it to it.symbol }, selected = defaultUnit, onSelect = { defaultUnit = it; submitted = false })
        }
        GooseTextField(
            value = defaultAmountText,
            onValueChange = { defaultAmountText = it; submitted = false },
            label = "Default dose",
            suffix = defaultUnit.symbol,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        )

        GooseSectionLabel("Model")
        GooseUnderlineTabs(
            items = CustomCompoundModelChoice.entries.map { it to it.label },
            selected = modelChoice,
            onSelect = { modelChoice = it; submitted = false },
        )

        if (modelChoice == CustomCompoundModelChoice.BATEMAN_1COMP) {
            Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8), verticalAlignment = Alignment.CenterVertically) {
                GooseTextField(peakHoursText, { peakHoursText = it; submitted = false }, label = "Peak time", suffix = "h", keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.weight(1f))
                GooseTextField(halfLifeText, { halfLifeText = it; submitted = false }, label = "Half-life", suffix = "h", keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.weight(1f))
                GooseTextField(bioText, { bioText = it; submitted = false }, label = "Fraction", keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.weight(1f))
            }
        } else if (modelChoice == CustomCompoundModelChoice.TISSUE_STORE) {
            GooseTextField(biomarkerKeyText, { biomarkerKeyText = it; submitted = false }, label = "Linked biomarker key (optional)")
        }

        if (validation.solverSummary != null) {
            Text(validation.solverSummary, style = GooseType.Caption.copy(color = tokens.signalLabActive))
        } else if (validation.error != null) {
            Text(validation.error, style = GooseType.Caption.copy(color = tokens.signalWarning))
        }

        GoosePrimaryButton(
            text = "Save custom compound",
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
internal fun HalfLifeOverrideEditor(
    allCompounds: List<PkCompoundSpec>,
    overrides: Map<String, PkCompoundOverride>,
    initialCompoundId: String?,
    onSaveOverride: (PkCompoundOverride) -> Unit,
    onDeleteOverride: (String) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val kineticCompounds = remember(allCompounds) { allCompounds.filter { it.halfLifeHours != null } }
    val canonicalInitialId = remember(initialCompoundId) { resolveCanonicalPkCompoundId(initialCompoundId) }
    var selectedSpec by remember(canonicalInitialId, kineticCompounds.size) {
        val match = canonicalInitialId?.let { id -> kineticCompounds.firstOrNull { it.id.equals(id, ignoreCase = true) } }
            ?: kineticCompounds.firstOrNull { it.id == PkCompoundCatalog.CAFFEINE.id }
            ?: kineticCompounds.firstOrNull()
        mutableStateOf(match)
    }
    val spec = selectedSpec ?: return
    val existing = overrides[spec.id] ?: overrides[spec.id.lowercase(Locale.US)]
    var overrideText by remember(spec.id, existing?.overrideHalfLifeHours) {
        mutableStateOf(formatCompactDecimal(existing?.overrideHalfLifeHours ?: spec.halfLifeHours ?: 5.5, 2))
    }
    var noteText by remember(spec.id, existing?.note) { mutableStateOf(existing?.note.orEmpty()) }
    var submitted by remember(spec.id) { mutableStateOf(false) }
    var errorText by remember { mutableStateOf<String?>(null) }

    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
        Text("Personal half-life", style = GooseType.RowTitle.copy(color = tokens.contentPrimary))
        Text(
            text = "Uses your own clearance rate for this compound and marks the curve as custom half-life.",
            style = GooseType.Caption.copy(color = tokens.contentSecondary),
        )
        CompoundCatalogSelector(
            allCompounds = kineticCompounds,
            selectedCompoundId = spec.id,
            recentCompoundIds = overrides.keys,
            onSelect = { selectedSpec = it; submitted = false; errorText = null },
        )
        val baseCatalog = PkCompoundCatalog.findByIdOrAlias(spec.id) ?: spec
        GooseKeyValueRow(key = "Reference", value = formatHalfLifeSummary(baseCatalog))
        GooseTextField(
            value = overrideText,
            onValueChange = { overrideText = it; submitted = false; errorText = null },
            label = "Personal half-life",
            suffix = "h",
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        )
        GooseTextField(value = noteText, onValueChange = { noteText = it; submitted = false }, label = "Optional note")
        errorText?.let { Text(it, style = GooseType.Caption.copy(color = tokens.signalWarning)) }
        GoosePrimaryButton(
            text = "Save personal half-life",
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
            GooseGhostButton(text = "Reset to reference default", onClick = { onDeleteOverride(spec.id) }, modifier = Modifier.fillMaxWidth())
        }
    }
}
