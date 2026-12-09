package com.noop.ui.today

import com.noop.biohack.BiohackStore
import com.noop.biohack.BiohackStoreValidation
import com.noop.biohack.DoseEvent
import com.noop.biohack.PkCompoundOverride
import com.noop.biohack.PkInventoryItem
import com.noop.biohack.PkPreset
import com.noop.biohack.StackCompound
import com.noop.biohack.StackRecipe
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.FedState
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.KineticModel
import com.noop.biohack.pk.PkBodyContext
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.pk.PkCompoundCategory
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkCurveResult
import com.noop.biohack.pk.PkDoseInput
import com.noop.biohack.pk.PkEngine
import com.noop.biohack.pk.PkEthanolModel
import com.noop.biohack.pk.PkPresetMode
import com.noop.biohack.pk.PkProvenance
import com.noop.biohack.pk.PkProvenanceTier
import com.noop.biohack.pk.PkReconstitutionMath
import com.noop.biohack.pk.Route
import com.noop.biohack.pk.UnitFamily
import com.noop.biohack.pk.VialReconstitutionResult
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.biohack.StagedIntakeItem
import com.noop.ui.biohack.createDoseEventForSpec
import com.noop.ui.biohack.formatPkChipLabel
import com.noop.ui.biohack.isInjectableOrVialCompound
import com.noop.ui.biohack.pkBedtimeFigure
import com.noop.ui.biohack.resolveCanonicalPkCompoundId
import com.noop.ui.biohack.resolvePresetDoseQuantity
import java.time.ZoneId
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToInt

data class PkStackItemStatus(
    val itemKey: String,
    val compoundSpec: PkCompoundSpec,
    val displayLabel: String,
    val quantity: DoseQuantity,
    val route: Route,
    val formulation: Formulation,
    val timingNote: String,
    val takenToday: Boolean,
    val stagedDose: StagedIntakeItem.Dose,
)

data class PkStackBundle(
    val bundleId: String,
    val title: String,
    val subtitle: String,
    val items: List<PkStackItemStatus>,
    val isCustomUserStack: Boolean = false,
) {
    val totalCount: Int get() = items.size
    val takenCount: Int get() = items.count { it.takenToday }
    val remainingItemsToStage: List<StagedIntakeItem.Dose> get() = items.filterNot { it.takenToday }.map { it.stagedDose }
    val progressFraction: Float get() = if (totalCount <= 0) 0f else (takenCount.toFloat() / totalCount.toFloat()).coerceIn(0f, 1f)
    val isComplete: Boolean get() = totalCount > 0 && takenCount >= totalCount
}

internal fun stackRecipe(name: String, doses: List<StagedIntakeItem.Dose>): StackRecipe {
    val members = doses.map { dose ->
        listOf(dose.compoundSpec.id, dose.totalQuantity.amount.toString(), dose.quantity.unit.name,
            dose.route.name, dose.formulation.name, dose.journalQuantity?.times(dose.count)?.toString().orEmpty(),
            dose.doseUnknown.toString()).joinToString("") { "${it.length}:$it" }
    }.sorted().joinToString("\n")
    return StackRecipe(name.trim().replace('|', '-'), UUID.nameUUIDFromBytes(members.toByteArray()).toString())
}

object PkStackBundleResolver {
    private const val CUSTOM_STACK_PREFIX = "Stack:"
    private val BUILTIN_ORDER = listOf("Morning Stack", "Workout / Daytime", "Pre-Sleep Stack", "Daily Stack")

    fun parseStackGroupAndNote(rawTimingLabel: String): Pair<String, String> {
        val trimmed = rawTimingLabel.trim()
        if (trimmed.startsWith(CUSTOM_STACK_PREFIX, true)) {
            val rest = trimmed.substring(CUSTOM_STACK_PREFIX.length).trim()
            val name = rest.substringBefore('|').trim().ifEmpty { "Custom Stack" }
            val note = rest.substringAfter('|', "").trim().ifEmpty { name }
            return name to note
        }
        val lower = trimmed.lowercase(Locale.US)
        val group = when {
            (lower.contains("pre-bed") && !lower.contains("am")) || lower.contains("pre-sleep") ||
                lower.contains("bedtime") || lower.contains("evening") || lower.contains("night") -> "Pre-Sleep Stack"
            lower.contains("post-session") || lower.contains("workout") || lower.contains("training") -> "Workout / Daytime"
            lower.contains("am") || lower.contains("morning") || lower.contains("before 2 pm") ||
                lower.contains("with meal") || lower.contains("breakfast") -> "Morning Stack"
            else -> "Daily Stack"
        }
        return group to trimmed.ifEmpty { group }
    }

    internal fun resolveSpecForStackCompound(sc: StackCompound, allCompounds: List<PkCompoundSpec>): PkCompoundSpec {
        val cid = resolveCanonicalPkCompoundId(sc.id, allCompounds) ?: resolveCanonicalPkCompoundId(sc.name, allCompounds)
        cid?.let { id -> allCompounds.firstOrNull { it.id.equals(id, true) } }?.let { return it }
        return PkCompoundSpec(
            id = sc.id.trim().lowercase(Locale.US), name = sc.name, category = PkCompoundCategory.SUPPLEMENT_NOOTROPIC,
            defaultRoute = Route.ORAL, defaultFormulation = Formulation.IMMEDIATE_RELEASE, unitFamily = UnitFamily.MASS,
            defaultDose = DoseQuantity(sc.defaultDoseMg.coerceAtLeast(1.0), DoseUnit.MG),
            model = KineticModel.HomeostaticIntake(null, refusalReason = "User stack entry without clinical plasma curve."),
            provenance = PkProvenance(PkProvenanceTier.USER_CUSTOM, "User stack entry"), qualitativeNotes = sc.timingLabel,
        )
    }

    internal fun resolveStackQuantity(sc: StackCompound, spec: PkCompoundSpec): DoseQuantity {
        val raw = sc.defaultDoseMg.takeIf { it.isFinite() && it > 0.0 }
        return when (spec.unitFamily) {
            UnitFamily.MASS -> when {
                raw == null -> spec.defaultDose
                raw >= 1_000.0 && spec.defaultDose.unit == DoseUnit.G -> DoseQuantity(raw / 1_000.0, DoseUnit.G)
                else -> DoseQuantity(raw, DoseUnit.MG)
            }
            UnitFamily.ACTIVITY -> DoseQuantity(raw ?: spec.defaultDose.amount, DoseUnit.IU)
            UnitFamily.VOLUME -> DoseQuantity(raw ?: spec.defaultDose.amount, DoseUnit.ML)
        }
    }

    fun resolveBundles(
        stackItems: List<StackCompound>,
        savedPresets: List<PkPreset>,
        todayDoses: List<DoseEvent>,
        allCompounds: List<PkCompoundSpec>,
        lastDoseMemory: Map<String, PkLastDoseMemory> = emptyMap(),
    ): List<PkStackBundle> {
        val takenIds = todayDoses.mapNotNullTo(HashSet()) { d ->
            (resolveCanonicalPkCompoundId(d.compoundId, allCompounds) ?: d.compoundId).lowercase(Locale.US)
        }
        val byStack = LinkedHashMap<String, MutableList<PkStackItemStatus>>()
        for (sc in stackItems) {
            if (!sc.active) continue
            val (stackName, note) = parseStackGroupAndNote(sc.timingLabel)
            val spec = resolveSpecForStackCompound(sc, allCompounds)
            val mem = lastDoseMemory[spec.id.lowercase(Locale.US)]
            val qty = resolveStackQuantity(sc, spec)
            val route = mem?.route ?: spec.defaultRoute
            val form = mem?.formulation ?: spec.defaultFormulation
            val key = "dose:stack:${stackName.lowercase(Locale.US).replace(' ', '_')}:${spec.id}"
            val list = byStack.getOrPut(stackName) { mutableListOf() }
            if (list.any { it.compoundSpec.id.equals(spec.id, true) }) continue
            val staged = StagedIntakeItem.Dose(
                key = key, compoundSpec = spec, label = formatPkChipLabel(spec), quantity = qty,
                route = route, formulation = form, note = note, isInjectableOrVial = isInjectableOrVialCompound(spec, savedPresets),
            )
            list.add(PkStackItemStatus(key, spec, formatPkChipLabel(spec), qty, route, form, note, spec.id.lowercase(Locale.US) in takenIds, staged))
        }
        for (preset in savedPresets) {
            if (!preset.label.trim().startsWith(CUSTOM_STACK_PREFIX, true)) continue
            val (stackName, itemLabel) = parseStackGroupAndNote(preset.label)
            val cid = resolveCanonicalPkCompoundId(preset.compoundId, allCompounds) ?: preset.compoundId
            val spec = allCompounds.firstOrNull { it.id.equals(cid, true) } ?: continue
            val list = byStack.getOrPut(stackName) { mutableListOf() }
            if (list.any { it.compoundSpec.id.equals(spec.id, true) }) continue
            val qty = resolvePresetDoseQuantity(preset)
            val key = "dose:stack_preset:${preset.id}"
            val staged = StagedIntakeItem.Dose(
                key = key, compoundSpec = spec, label = formatPkChipLabel(spec), quantity = qty,
                note = itemLabel, isInjectableOrVial = isInjectableOrVialCompound(spec, savedPresets),
            )
            list.add(PkStackItemStatus(key, spec, formatPkChipLabel(spec), qty, spec.defaultRoute, spec.defaultFormulation, itemLabel, spec.id.lowercase(Locale.US) in takenIds, staged))
        }
        val ordered = byStack.keys.sortedWith { a, b ->
            val ia = BUILTIN_ORDER.indexOfFirst { it.equals(a, true) }
            val ib = BUILTIN_ORDER.indexOfFirst { it.equals(b, true) }
            when { ia >= 0 && ib >= 0 -> ia.compareTo(ib); ia >= 0 -> -1; ib >= 0 -> 1; else -> a.lowercase(Locale.US).compareTo(b.lowercase(Locale.US)) }
        }
        return ordered.mapNotNull { name ->
            val list = byStack[name]?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val isCustom = BUILTIN_ORDER.none { it.equals(name, true) }
            val sub = list.joinToString(" · ") { "${it.displayLabel} ${it.quantity.formatCompact()}" }
            val recipe = stackRecipe(name, list.map { it.stagedDose })
            val named = list.map { it.copy(stagedDose = it.stagedDose.copy(stackRecipe = recipe)) }
            PkStackBundle("bundle_${name.lowercase(Locale.US).replace(Regex("[^a-z0-9]+"), "_")}", name, sub, named, isCustom)
        }
    }

    fun saveCustomStackFromStagedDoses(
        stackName: String,
        stagedDoses: List<StagedIntakeItem.Dose>,
        store: BiohackStore,
        nowEpochSec: Long = System.currentTimeMillis() / 1_000L,
    ): Int {
        val cleanName = stackName.trim().replace('|', '-').ifEmpty { return 0 }
        val isBuiltIn = BUILTIN_ORDER.any { it.equals(cleanName, true) }
        var count = 0
        for (dose in stagedDoses) {
            val spec = dose.compoundSpec
            val totalQty = dose.totalQuantity
            val scalarAmount = if (spec.unitFamily == UnitFamily.MASS) totalQty.toCanonical() else totalQty.amount
            if (!scalarAmount.isFinite() || scalarAmount <= 0.0) continue
            val slug = cleanName.lowercase(Locale.US).replace(Regex("[^a-z0-9]+"), "_")
            if (isBuiltIn) {
                store.upsertStackCompound(StackCompound(spec.id, spec.name, scalarAmount, spec.halfLifeHours ?: 6.0, "$CUSTOM_STACK_PREFIX $cleanName | ${dose.route.label}", true))
            } else {
                store.upsertPreset(PkPreset("preset_stack_${slug}_${spec.id.lowercase(Locale.US)}", spec.id, "$CUSTOM_STACK_PREFIX $cleanName | ${formatPkChipLabel(spec)}", PkPresetMode.CAPSULE_TABLET, defaultCountOrDose = totalQty.amount, unit = totalQty.unit, createdAtEpochSec = nowEpochSec))
            }
            count++
        }
        return count
    }
}

data class PkLastDoseMemory(
    val compoundId: String,
    val quantity: DoseQuantity,
    val route: Route,
    val formulation: Formulation,
    val fedState: FedState,
    val lastTakenAtEpochSec: Long,
)

object PkLastDoseMemoryResolver {
    fun resolveMap(recentDoses: List<DoseEvent>, allCompounds: List<PkCompoundSpec>): Map<String, PkLastDoseMemory> {
        val out = LinkedHashMap<String, PkLastDoseMemory>()
        for (dose in recentDoses.sortedByDescending { it.takenAtEpochSec }) {
            if (dose.doseUnknown || dose.doseAmount <= 0.0 || !dose.doseAmount.isFinite()) continue
            val cid = (resolveCanonicalPkCompoundId(dose.compoundId, allCompounds) ?: dose.compoundId).lowercase(Locale.US)
            if (out.containsKey(cid)) continue
            val spec = allCompounds.firstOrNull { it.id.equals(cid, true) }
            if (spec != null && dose.doseUnit.family != spec.unitFamily) continue
            out[cid] = PkLastDoseMemory(spec?.id ?: cid, DoseQuantity(dose.doseAmount, dose.doseUnit), dose.route, dose.formulation, dose.fedState, dose.takenAtEpochSec)
        }
        return out
    }

    fun resolveDefaultForSpec(spec: PkCompoundSpec, memoryByCompoundId: Map<String, PkLastDoseMemory>): PkLastDoseMemory =
        memoryByCompoundId[spec.id.lowercase(Locale.US)] ?: PkLastDoseMemory(spec.id, spec.defaultDose, spec.defaultRoute, spec.defaultFormulation, FedState.AUTO, 0L)

    fun resolveSmartDoseStep(spec: PkCompoundSpec, unit: DoseUnit): Double = when (unit) {
        DoseUnit.G -> when { spec.id == PkCompoundCatalog.ETHANOL.id -> 7.0; spec.defaultDose.amount >= 3.0 -> 1.0; else -> 0.5 }
        DoseUnit.MG -> when {
            spec.category == PkCompoundCategory.GLP1_INCRETIN && spec.defaultRoute != Route.ORAL -> 0.25
            spec.defaultDose.amount < 2.0 -> 0.25; spec.defaultDose.amount <= 15.0 -> 1.0
            spec.defaultDose.amount <= 120.0 -> 25.0; spec.defaultDose.amount <= 400.0 -> 50.0; else -> 100.0
        }
        DoseUnit.MCG -> if (spec.defaultDose.amount >= 200.0) 50.0 else 25.0
        DoseUnit.IU -> if (spec.defaultDose.amount >= 1_000.0) 500.0 else 100.0
        DoseUnit.ML -> 0.1
    }
}

data class LiveDosePreviewSummary(
    val compoundId: String, val peakEpochSec: Long?, val peakLabel: String?, val bedtimeResidualMg: Double?,
    val exceedsCaffeineWiredThreshold: Boolean, val bedtimeWarningLabel: String?, val ethanolClearedByEpochSec: Long?,
    val ethanolClearedByLabel: String?, val ethanolDisclaimer: String?, val creatineCurrentPct: Double?,
    val creatineProjectedPct: Double?, val creatineDeltaPct: Double?, val u100Reconstitution: VialReconstitutionResult?,
    val u100SummaryLabel: String?, val u100Disclaimer: String?, val inventoryBefore: Double?, val inventoryAfter: Double?,
    val inventoryUnitLabel: String?, val inventoryPreviewLabel: String?, val isLowSupplyAfterCommit: Boolean,
)

object LiveDosePreviewMath {
    const val CAFFEINE_WIRED_THRESHOLD_MG: Double = 28.0

    internal fun effectiveBedtimeSpec(spec: PkCompoundSpec, overrides: Map<String, PkCompoundOverride>): PkCompoundSpec {
        val ov = overrides[spec.id.lowercase(Locale.US)] ?: return spec
        if (spec.halfLifeHours == null) return spec
        return spec.withUserOverrideHalfLife(ov.overrideHalfLifeHours, ov.note.ifBlank { "Personal half-life override supplied by wearer." })
    }

    fun compute(
        spec: PkCompoundSpec, quantity: DoseQuantity, takenAtEpochSec: Long, route: Route = spec.defaultRoute,
        formulation: Formulation = spec.defaultFormulation, fedState: FedState = FedState.AUTO, doseUnknown: Boolean = false,
        overrideHalfLifeHours: Double? = null, existingDoses: List<DoseEvent> = emptyList(), plannedBedtimeEpochSec: Long? = null,
        bodyContext: PkBodyContext = PkBodyContext(), mealEpochsSec: List<Long> = emptyList(),
        overrides: Map<String, PkCompoundOverride> = emptyMap(), lookbackDoses: List<DoseEvent>? = null,
        measuredOnsetEpochSec: Long? = null, lastMealEpochSec: Long? = null, savedPresets: List<PkPreset> = emptyList(),
        inventoryItem: PkInventoryItem? = null, vialMgOverride: Double? = null, diluentMlOverride: Double? = null,
        zone: ZoneId = ZoneId.systemDefault(), editing: Boolean = false,
        dates: GooseDateFormats = GooseDateFormats(is24Hour = true),
    ): LiveDosePreviewSummary {
        val effectiveSpec = effectiveBedtimeSpec(spec, overrides)
        val bedtimeSec = measuredOnsetEpochSec ?: plannedBedtimeEpochSec
        val mergedMeals = (mealEpochsSec + listOfNotNull(lastMealEpochSec)).distinct().sorted()
        val compoundPresets = savedPresets.filter { it.compoundId.equals(effectiveSpec.id, true) }
        var u100Result: VialReconstitutionResult? = null; var u100Summary: String? = null; var u100Disc: String? = null
        val hasPositiveAmount = quantity.family == effectiveSpec.unitFamily && quantity.amount.isFinite() && quantity.amount > 0.0
        if (!doseUnknown && hasPositiveAmount && quantity.family == UnitFamily.MASS && isInjectableOrVialCompound(effectiveSpec, compoundPresets)) {
            val matchingVial = compoundPresets.firstOrNull { it.mode == PkPresetMode.VIAL_RECONSTITUTION && it.vialMg != null && it.diluentMl != null }
            val calc = PkReconstitutionMath.computeVialReconstitutionOrNull(vialMgOverride ?: matchingVial?.vialMg, diluentMlOverride ?: matchingVial?.diluentMl, quantity.toCanonical())
            if (calc != null) {
                u100Result = calc
                u100Summary = "Draw ${calc.formatDrawMl()} (${calc.formatU100Units()}) · ${calc.formatConcentration()}"
                u100Disc = PkReconstitutionMath.ARITHMETIC_DISCLAIMER
            }
        }
        var invBefore: Double? = null; var invAfter: Double? = null; var invUnit: String? = null; var invLabel: String? = null; var invLowAfter = false
        if (inventoryItem != null && (doseUnknown || hasPositiveAmount)) {
            val safeQty = if (hasPositiveAmount) quantity else effectiveSpec.defaultDose
            val previewEv = createDoseEventForSpec(
                id = "preview_inv",
                spec = effectiveSpec,
                quantity = safeQty,
                takenAtEpochSec = takenAtEpochSec,
                route = route,
                formulation = formulation,
                fedState = fedState,
                doseUnknown = doseUnknown,
                overrideHalfLifeHours = overrideHalfLifeHours,
            )
            val dec = BiohackStoreValidation.computeInventoryDecrement(previewEv, inventoryItem, compoundPresets)
            val nextRem = if (editing) inventoryItem.remainingAmount else (inventoryItem.remainingAmount - dec).coerceAtLeast(0.0)
            invBefore = inventoryItem.remainingAmount; invAfter = nextRem; invUnit = inventoryItem.unitLabel
            val balance = "${formatCompactDecimal(nextRem)} ${inventoryItem.unitLabel} left"
            invLabel = if (editing) balance else "${formatCompactDecimal(inventoryItem.remainingAmount)} → $balance"
            invLowAfter = inventoryItem.lowThreshold > 0.0 && nextRem <= inventoryItem.lowThreshold
        }
        if (doseUnknown || quantity.family != effectiveSpec.unitFamily || !quantity.amount.isFinite() || quantity.amount <= 0.0) {
            return LiveDosePreviewSummary(effectiveSpec.id, null, null, null, false, null, null, null, null, null, null, null, u100Result, u100Summary, u100Disc, invBefore, invAfter, invUnit, invLabel, invLowAfter)
        }
        val priorInputs = (lookbackDoses ?: existingDoses).mapNotNull { d ->
            val cid = resolveCanonicalPkCompoundId(d.compoundId) ?: d.compoundId
            if (!cid.equals(effectiveSpec.id, true) || (!d.doseUnknown && d.doseUnit.family != effectiveSpec.unitFamily)) return@mapNotNull null
            PkDoseInput(d.id, effectiveSpec.id, DoseQuantity(d.doseAmount.coerceAtLeast(0.0), d.doseUnit), d.takenAtEpochSec, d.route, d.formulation, d.fedState, d.doseUnknown, d.overrideHalfLifeHours)
        }
        val previewInput = PkDoseInput("preview_dose", effectiveSpec.id, quantity, takenAtEpochSec, route, formulation, fedState, false, overrideHalfLifeHours)
        val combined = priorInputs + previewInput
        val horizonH = if ((effectiveSpec.halfLifeHours ?: 0.0) >= 24.0) 72L else 24L
        val endSec = maxOf(takenAtEpochSec + horizonH * 3_600L, bedtimeSec ?: (takenAtEpochSec + 16L * 3_600L))
        val stepSec = if (horizonH > 24L) 900L else 300L
        val curve = PkEngine.evaluateCurve(effectiveSpec, combined, takenAtEpochSec, endSec, stepSec, bodyContext, mergedMeals)

        var peakAt: Long? = null; var peakLabel: String? = null; var bedtimeResidual: Double? = null; var exceedsWired = false; var bedtimeWarn: String? = null
        var ethClearAt: Long? = null; var ethClearLabel: String? = null; var ethDisc: String? = null; var crBefore: Double? = null; var crAfter: Double? = null; var crDelta: Double? = null

        when (curve) {
            is PkCurveResult.SystemicMassCurve -> {
                val ownCurve = PkEngine.evaluateCurve(effectiveSpec, listOf(previewInput), takenAtEpochSec, endSec, stepSec, bodyContext, mergedMeals) as? PkCurveResult.SystemicMassCurve
                val peakPt = (ownCurve ?: curve).points.maxByOrNull { it.centralCanonical }
                if (peakPt != null && peakPt.centralCanonical > 0.0) {
                    val pTs = peakPt.epochSec
                    peakAt = pTs
                    val deltaMin = ((pTs - takenAtEpochSec) / 60L).coerceAtLeast(0L)
                    val deltaTag = if (deltaMin >= 120L) "+${deltaMin / 60L}h" else "+${deltaMin}m"
                    val pTime = dates.time(pTs, zone)
                    peakLabel = "Peak $pTime ($deltaTag)"
                }
                if (bedtimeSec != null && bedtimeSec >= takenAtEpochSec && effectiveSpec.unitFamily == UnitFamily.MASS) {
                    val bedCurve = PkEngine.evaluateCurve(effectiveSpec, combined, bedtimeSec, bedtimeSec, 60L, bodyContext, mergedMeals) as? PkCurveResult.SystemicMassCurve
                    val bedPoint = bedCurve?.points?.firstOrNull()
                    val residualMg = bedPoint?.centralCanonical
                    if (bedPoint != null && residualMg != null && residualMg.isFinite()) {
                        bedtimeResidual = residualMg
                        if (effectiveSpec.id.equals(PkCompoundCatalog.CAFFEINE.id, true) && residualMg > CAFFEINE_WIRED_THRESHOLD_MG) {
                            exceedsWired = true
                            val figure = pkBedtimeFigure(bedPoint.centralLowCanonical ?: residualMg, residualMg, bedPoint.centralHighCanonical ?: residualMg, bedCurve.displayUnit, bedCurve.isRibbonCollapsed)
                            val bedTime = dates.time(bedtimeSec, zone)
                            bedtimeWarn = "All caffeine at bed ($bedTime): ${figure.nominal}, over the ${CAFFEINE_WIRED_THRESHOLD_MG.roundToInt()} mg sleep threshold"
                        }
                    }
                }
            }
            is PkCurveResult.EthanolBacCurve -> {
                ethClearAt = curve.clearedByEpochSec
                ethClearLabel = ethClearAt?.let { "Cleared by ${dates.time(it, zone)}" }
                ethDisc = PkEthanolModel.EPISTEMIC_DISCLAIMER
            }
            is PkCurveResult.SaturationTimeline -> {
                val startWin = (priorInputs.minOfOrNull { it.takenAtEpochSec } ?: takenAtEpochSec) - 28L * 86_400L
                val beforeC = PkEngine.evaluateCurve(effectiveSpec, priorInputs, startWin, takenAtEpochSec, bodyContext = bodyContext) as? PkCurveResult.SaturationTimeline
                val afterC = PkEngine.evaluateCurve(effectiveSpec, combined, startWin, takenAtEpochSec + 86_400L, bodyContext = bodyContext) as? PkCurveResult.SaturationTimeline
                crBefore = beforeC?.currentSaturationPct ?: 0.0
                crAfter = afterC?.currentSaturationPct ?: curve.currentSaturationPct
                crDelta = (crAfter - crBefore).coerceAtLeast(0.0)
            }
            is PkCurveResult.PhaseEnvelopeCurve -> {
                val pSec = curve.peakStartNominalEpochSec ?: curve.points.maxByOrNull { it.centralCanonical }?.epochSec
                if (pSec != null) {
                    peakAt = pSec
                    val pTime = dates.time(pSec, zone)
                    peakLabel = "Peak window ~$pTime"
                }
            }
            is PkCurveResult.NonKinetic -> Unit
        }
        return LiveDosePreviewSummary(effectiveSpec.id, peakAt, peakLabel, bedtimeResidual, exceedsWired, bedtimeWarn, ethClearAt, ethClearLabel, ethDisc, crBefore, crAfter, crDelta, u100Result, u100Summary, u100Disc, invBefore, invAfter, invUnit, invLabel, invLowAfter)
    }
}
