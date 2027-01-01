package com.noop.ui.capture

import com.noop.biohack.BiohackStore
import com.noop.biohack.BiohackStoreValidation
import com.noop.biohack.DoseEvent
import com.noop.biohack.PkCompoundOverride
import com.noop.biohack.PkInventoryItem
import com.noop.biohack.PkPreset
import com.noop.biohack.SaidRefusal
import com.noop.biohack.StackCompound
import com.noop.biohack.StackRecipe
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.FedState
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.PkBodyContext
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.PkCompoundCategory
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkCurveResult
import com.noop.biohack.pk.PkDoseInput
import com.noop.biohack.pk.PkEngine
import com.noop.biohack.pk.PkEthanolModel
import com.noop.biohack.pk.PkPresetMode
import com.noop.biohack.pk.PkReconstitutionMath
import com.noop.biohack.pk.Route
import com.noop.biohack.pk.UnitFamily
import com.noop.biohack.pk.VialReconstitutionResult
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.biohack.StagedIntakeItem
import com.noop.ui.biohack.createDoseEventForSpec
import com.noop.ui.biohack.formatConsumerCompoundName
import com.noop.ui.biohack.formatPkChipLabel
import com.noop.ui.biohack.pkBedtimeFigure
import com.noop.ui.biohack.resolveCanonicalPkCompoundId
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToInt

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

    /**
     * The amount [sc] was saved with, or null when it has none: the usual dose is not what the wearer saved. A mass is kept in
     * mg, any other amount in the compound's own unit.
     */
    internal fun resolveStackQuantity(sc: StackCompound, spec: PkCompoundSpec): DoseQuantity? {
        val raw = sc.defaultDoseMg.takeIf { it.isFinite() && it > 0.0 } ?: return null
        return when (spec.unitFamily) {
            UnitFamily.MASS -> if (raw >= 1_000.0 && spec.defaultDose.unit == DoseUnit.G) DoseQuantity(raw / 1_000.0, DoseUnit.G) else DoseQuantity(raw, DoseUnit.MG)
            UnitFamily.ACTIVITY -> DoseQuantity(raw, DoseUnit.IU)
            UnitFamily.VOLUME -> DoseQuantity(raw, DoseUnit.ML)
        }
    }

    /** The stack a preset belongs to and the preset's own name in it, or null for a preset that stands alone. */
    fun savedStackItem(preset: PkPreset): Pair<String, String>? =
        preset.label.trim().takeIf { it.startsWith(CUSTOM_STACK_PREFIX, true) }?.substring(CUSTOM_STACK_PREFIX.length)?.trim()?.let { rest ->
            val name = rest.substringBefore('|').trim().ifEmpty { "Custom Stack" }
            name to rest.substringAfter('|', "").trim().ifEmpty { name }
        }

    private fun cleanStackName(name: String): String = name.trim().replace('|', '-')

    private fun stackPresetId(cleanName: String, spec: PkCompoundSpec): String =
        "preset_stack_${cleanName.lowercase(Locale.US).replace(Regex("[^a-z0-9]+"), "_")}_${spec.id.lowercase(Locale.US)}"

    /**
     * The presets of [spec] in the stack [cleanName]. The name in the label says which stack a preset is in ([savedStackItem]), as it does
     * for the core's own rows. The id is only a row: the ids of `A-B` and `A B` start the same.
     */
    private fun presetsOf(cleanName: String, spec: PkCompoundSpec, saved: List<PkPreset>): List<PkPreset> {
        val compound = BiohackStoreValidation.normalizeCompoundKey(spec.id)
        return saved.filter {
            BiohackStoreValidation.normalizeCompoundKey(it.compoundId) == compound && savedStackItem(it)?.first.equals(cleanName, ignoreCase = true)
        }
    }

    /** What a save of a stack with a name of its own does to the presets: [writes] first, and only then [deletes]. */
    private class PresetChange(val writes: List<PkPreset>, val deletes: List<PkPreset>)

    /**
     * A dose that the stack has at this amount keeps its preset. Every other dose gets a new one, in a row that no preset has, and never
     * the row of another dose: so a save that stops half way has taken nothing, and the same save again ends it.
     */
    private fun presetChange(cleanName: String, doses: List<StagedIntakeItem.Dose>, saved: List<PkPreset>, nowEpochSec: Long): PresetChange {
        val rows = saved.mapTo(HashSet()) { it.id }
        val writes = ArrayList<PkPreset>()
        val deletes = ArrayList<PkPreset>()
        for (sameCompound in doses.groupBy { BiohackStoreValidation.normalizeCompoundKey(it.compoundSpec.id) }.values) {
            val spec = sameCompound.first().compoundSpec
            val label = "$CUSTOM_STACK_PREFIX $cleanName | ${formatPkChipLabel(spec)}"
            val left = presetsOf(cleanName, spec, saved).toMutableList()
            for (dose in sameCompound) {
                val amount = dose.totalQuantity
                val held = left.firstOrNull { it.defaultCountOrDose == amount.amount && it.unit == amount.unit }
                if (held != null) {
                    left.remove(held)
                    if (held.label != label) writes += held.copy(label = label)
                } else {
                    val base = stackPresetId(cleanName, spec)
                    val row = generateSequence(1) { it + 1 }.map { if (it == 1) base else "$base#$it" }.first(rows::add)
                    writes += PkPreset(row, spec.id, label, PkPresetMode.CAPSULE_TABLET, defaultCountOrDose = amount.amount, unit = amount.unit, createdAtEpochSec = nowEpochSec)
                }
            }
            deletes += left
        }
        return PresetChange(writes, deletes)
    }

    /** The stack a saved row is in, as the core reads it (`StackCompound.stackName`): the name after `Stack:`, or an older row's whole label. */
    private fun stackOfRow(row: StackCompound): String {
        val label = row.timingLabel.trim()
        return if (label.startsWith(CUSTOM_STACK_PREFIX, true)) label.substring(CUSTOM_STACK_PREFIX.length).substringBefore('|').trim() else label
    }

    /** A dose of a stack is saved only with an amount. */
    private fun stackScalar(dose: StagedIntakeItem.Dose): Double? =
        (if (dose.compoundSpec.unitFamily == UnitFamily.MASS) dose.totalQuantity.toCanonical() else dose.totalQuantity.amount)
            .takeIf { !dose.doseUnknown && it.isFinite() && it > 0.0 }

    /**
     * Why [stagedDoses] cannot be a stack, or null when they can. A stack is saved whole or not at all, and each of its doses needs an
     * amount, as in the core's recipes (`StackRecipeRecord`). Asked before the doses are logged, and again before a stack is written.
     */
    fun amountMissing(stagedDoses: List<StagedIntakeItem.Dose>): String? = stagedDoses.firstOrNull { stackScalar(it) == null }?.let {
        "A stack needs an amount for every dose, and ${formatConsumerCompoundName(it.compoundSpec.id, it.enteredName ?: it.compoundSpec.name)} has none."
    }

    internal data class Member(val quantity: DoseQuantity?, val route: Route?)
    internal data class Replacement(
        val compound: String,
        val removed: List<Member> = emptyList(),
        val added: List<Member> = emptyList(),
    )

    /** An older timing label names the stack alone. It records no route, even if the compound has a default. */
    internal fun savedRoute(row: StackCompound): Route? {
        val label = row.timingLabel.trim()
        if (!label.startsWith(CUSTOM_STACK_PREFIX, true)) return null
        val token = label.substringAfter('|', "").trim()
        return Route.entries.firstOrNull { it.label.equals(token, true) || it.name.equals(token, true) }
    }

    /** Compounds whose saved doses would be replaced, including a change of route at the same amount. */
    fun amountsReplaced(
        stackName: String, stagedDoses: List<StagedIntakeItem.Dose>, stackItems: List<StackCompound>, savedPresets: List<PkPreset>,
    ): List<String> = replacements(stackName, stagedDoses, stackItems, savedPresets).map { it.compound }.distinct()

    internal fun replacements(
        stackName: String, stagedDoses: List<StagedIntakeItem.Dose>, stackItems: List<StackCompound>, savedPresets: List<PkPreset>,
    ): List<Replacement> {
        val cleanName = cleanStackName(stackName).ifEmpty { return emptyList() }
        if (amountMissing(stagedDoses) != null) return emptyList()
        if (BUILTIN_ORDER.none { it.equals(cleanName, true) }) {
            val gone = presetChange(cleanName, stagedDoses, savedPresets, nowEpochSec = 0L).deletes
                .mapTo(HashSet()) { BiohackStoreValidation.normalizeCompoundKey(it.compoundId) }
            return stagedDoses.map { it.compoundSpec }.filter { BiohackStoreValidation.normalizeCompoundKey(it.id) in gone }
                .map { formatPkChipLabel(it) }.distinct().map { Replacement(it) }
        }
        return stagedDoses.groupBy { it.compoundSpec.id.lowercase(Locale.US) }.values.mapNotNull { doses ->
            val spec = doses.first().compoundSpec
            val saved = stackItems.filter { it.id.equals(spec.id, true) && stackOfRow(it).equals(cleanName, true) }
            val left = doses.toMutableList()
            // Consume each occurrence once. Match recorded routes before legacy rows
            // so a route-less row cannot take the only exact match.
            val removed = saved.sortedBy { savedRoute(it) == null }.mapNotNull { row ->
                val route = savedRoute(row)
                val index = left.indexOfFirst { stackScalar(it) == row.defaultDoseMg && (route == null || it.route == route) }
                if (index < 0) Member(resolveStackQuantity(row, spec), route)
                else {
                    left.removeAt(index)
                    null
                }
            }
            if (removed.isEmpty()) null else Replacement(
                formatPkChipLabel(spec), removed, left.map { Member(it.totalQuantity, it.route) },
            )
        }
    }

    /**
     * Saves the doses as the stack [stackName], a row for each, and answers how many it saved. They take the place of those that this
     * stack had of the same compounds, and of no other stack's. Refused before anything is written when a dose has no amount
     * ([amountMissing]). A built-in stack is one write. A stack with a name of its own is one preset for each dose, written one by one
     * ([presetChange]): the core has no call that takes them together.
     */
    fun saveCustomStackFromStagedDoses(
        stackName: String,
        stagedDoses: List<StagedIntakeItem.Dose>,
        store: BiohackStore,
        nowEpochSec: Long = com.noop.domain.GooseSessionClocks.current().nowSec(),
    ): Int {
        val cleanName = cleanStackName(stackName).ifEmpty { return 0 }
        amountMissing(stagedDoses)?.let { throw SaidRefusal(it) }
        if (stagedDoses.isEmpty()) return 0
        if (BUILTIN_ORDER.any { it.equals(cleanName, true) }) {
            store.upsertStackCompounds(stagedDoses.map { dose ->
                val spec = dose.compoundSpec
                StackCompound(spec.id, spec.name, stackScalar(dose)!!, spec.halfLifeHours ?: 0.0, "$CUSTOM_STACK_PREFIX $cleanName | ${dose.route.label}", true)
            })
            return stagedDoses.size
        }
        val change = presetChange(cleanName, stagedDoses, store.listPresets(), nowEpochSec)
        change.writes.forEach(store::upsertPreset)
        change.deletes.forEach { store.deletePreset(it.id) }
        return stagedDoses.size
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
            val recordedRoute = dose.recordedRoute ?: continue
            val cid = (resolveCanonicalPkCompoundId(dose.compoundId, allCompounds) ?: dose.compoundId).lowercase(Locale.US)
            if (out.containsKey(cid)) continue
            val spec = allCompounds.firstOrNull { it.id.equals(cid, true) }
            if (spec != null && dose.doseUnit.family != spec.unitFamily) continue
            out[cid] = PkLastDoseMemory(spec?.id ?: cid, DoseQuantity(dose.doseAmount, dose.doseUnit), recordedRoute, dose.formulation, dose.fedState, dose.takenAtEpochSec)
        }
        return out
    }

    fun resolveDefaultForSpec(spec: PkCompoundSpec, memoryByCompoundId: Map<String, PkLastDoseMemory>): PkLastDoseMemory =
        memoryByCompoundId[spec.id.lowercase(Locale.US)] ?: PkLastDoseMemory(spec.id, spec.defaultDose, spec.defaultRoute, spec.defaultFormulation, FedState.AUTO, 0L)

    fun resolveSmartDoseStep(spec: PkCompoundSpec, unit: DoseUnit): Double = when (unit) {
        DoseUnit.G -> when { spec.id == ClinicalCatalog.ETHANOL.id -> 7.0; spec.defaultDose.amount >= 3.0 -> 1.0; else -> 0.5 }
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
