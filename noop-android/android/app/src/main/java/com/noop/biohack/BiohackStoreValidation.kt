package com.noop.biohack

import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.DoseSourceKind
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkPresetMode
import com.noop.biohack.pk.UnitFamily
import java.time.Instant
import java.time.ZoneId
import java.util.Locale

internal fun captureOffsetSeconds(
    epochSec: Long,
    zone: ZoneId = ZoneId.systemDefault(),
): Int = zone.rules.getOffset(Instant.ofEpochSecond(epochSec)).totalSeconds

internal fun stampCaptureOffsetIfMissing(
    event: DoseEvent,
    zone: ZoneId = ZoneId.systemDefault(),
): DoseEvent = if (event.utcOffsetSeconds != null) {
    event
} else {
    event.copy(utcOffsetSeconds = captureOffsetSeconds(event.takenAtEpochSec, zone))
}

/**
 * Shared PK persistence validators enforcing strict [UnitFamily], distinct `stepIndex`,
 * finite positive thresholds, and normalized compound-override keys across both
 * [InMemoryBiohackStore] and [CoreBiohackStore] (and vault JSON import).
 */
internal object BiohackStoreValidation {

    fun normalizeCompoundKey(compoundId: String): String = compoundId.trim().lowercase(Locale.US)

    private fun resolveCompoundSpec(
        compoundId: String,
        customCompounds: List<PkCompoundSpec>,
    ): PkCompoundSpec? {
        val norm = normalizeCompoundKey(compoundId)
        if (norm.isEmpty()) return null
        return customCompounds.firstOrNull { spec ->
            spec.id.equals(norm, ignoreCase = true) ||
                spec.aliases.any { it.equals(norm, ignoreCase = true) }
        } ?: ClinicalCatalog.findByIdOrAlias(norm)
    }

    fun validateSchedule(
        schedule: DoseSchedule,
        customCompounds: List<PkCompoundSpec> = emptyList(),
    ): DoseSchedule {
        val stepIndices = schedule.steps.map { it.stepIndex }
        require(stepIndices.distinct().size == stepIndices.size) {
            "DoseSchedule '${schedule.id}' contains duplicate stepIndex values: $stepIndices"
        }
        val families = schedule.steps.map { it.doseQuantity.family }.distinct()
        require(families.size == 1) {
            "DoseSchedule '${schedule.id}' mixes incompatible UnitFamilies across steps: $families"
        }
        val targetSpec = resolveCompoundSpec(schedule.compoundId, customCompounds)
        if (targetSpec != null) {
            val stepFamily = families.single()
            require(stepFamily == targetSpec.unitFamily) {
                "DoseSchedule '${schedule.id}' step UnitFamily ($stepFamily) does not match " +
                    "'${targetSpec.id}' unitFamily (${targetSpec.unitFamily})"
            }
        }
        return schedule.copy(steps = schedule.steps.sortedBy { it.stepIndex })
    }

    fun validateCustomCompound(spec: PkCompoundSpec): PkCompoundSpec {
        if (spec.titrationCadence.isNotEmpty()) {
            val cadenceIndices = spec.titrationCadence.map { it.stepIndex }
            require(cadenceIndices.distinct().size == cadenceIndices.size) {
                "Custom compound '${spec.id}' titrationCadence contains duplicate stepIndex values: $cadenceIndices"
            }
            for (step in spec.titrationCadence) {
                require(step.doseQuantity.family == spec.unitFamily) {
                    "Custom compound '${spec.id}' titration step ${step.stepIndex} UnitFamily " +
                        "(${step.doseQuantity.family}) does not match unitFamily (${spec.unitFamily})"
                }
            }
        }
        spec.bedtimeCautionCanonicalMg?.let {
            require(it.isFinite() && it > 0.0) { "bedtimeCautionCanonicalMg must be finite and > 0" }
        }
        spec.bedtimeHighRiskCanonicalMg?.let {
            require(it.isFinite() && it > 0.0) { "bedtimeHighRiskCanonicalMg must be finite and > 0" }
        }
        spec.clearanceThresholdCanonical?.let {
            require(it.isFinite() && it > 0.0) { "clearanceThresholdCanonical must be finite and > 0" }
        }
        return if (spec.titrationCadence.size > 1) {
            spec.copy(titrationCadence = spec.titrationCadence.sortedBy { it.stepIndex })
        } else {
            spec
        }
    }

    fun validateAndNormalizeOverride(
        override: PkCompoundOverride,
        customCompounds: List<PkCompoundSpec> = emptyList(),
    ): PkCompoundOverride {
        val normId = normalizeCompoundKey(override.compoundId)
        require(normId.isNotEmpty()) { "compoundId must not be blank" }
        val targetSpec = resolveCompoundSpec(normId, customCompounds)
        if (targetSpec != null) {
            require(targetSpec.halfLifeHours != null) {
                "Personal half-life override is only valid for first-order kinetic compounds, " +
                    "not '${targetSpec.id}' (${targetSpec.model::class.simpleName})"
            }
        }
        return override.copy(compoundId = normId)
    }

    /**
     * Resolves an updated [DoseEvent] so editing via UI forms that omit v3 provenance fields
     * never strips `FOOD_LOG_*` or `SCHEDULE` provenance / `externalRefId` deduplication keys.
     */
    fun resolveUpdatedDose(existing: DoseEvent?, incoming: DoseEvent): DoseEvent {
        val base = when {
            existing != null && existing.sourceKind.isFoodDerived -> incoming.copy(
                sourceKind = if (incoming.sourceKind.isFoodDerived) incoming.sourceKind else existing.sourceKind,
                externalRefId = incoming.externalRefId ?: existing.externalRefId,
                userModified = true,
            )
            existing != null && existing.sourceKind == DoseSourceKind.SCHEDULE -> {
                val sameCompound = existing.compoundId.equals(incoming.compoundId, ignoreCase = true)
                if (sameCompound && incoming.sourceKind == DoseSourceKind.MANUAL && incoming.externalRefId == null) {
                    incoming.copy(
                        sourceKind = existing.sourceKind,
                        externalRefId = existing.externalRefId,
                        scheduleId = incoming.scheduleId ?: existing.scheduleId,
                        userModified = true,
                    )
                } else if (sameCompound) {
                    incoming.copy(
                        externalRefId = incoming.externalRefId ?: existing.externalRefId,
                        scheduleId = incoming.scheduleId ?: existing.scheduleId,
                        userModified = true,
                    )
                } else {
                    incoming.copy(userModified = true)
                }
            }
            incoming.sourceKind.isFoodDerived -> incoming.copy(userModified = true)
            else -> incoming
        }
        val preservedOffset = if (
            incoming.utcOffsetSeconds == null &&
            existing != null &&
            existing.utcOffsetSeconds != null &&
            existing.takenAtEpochSec == incoming.takenAtEpochSec
        ) {
            existing.utcOffsetSeconds
        } else {
            base.utcOffsetSeconds
        }
        val preservedRoute = if (
            existing != null &&
            existing.compoundId.equals(incoming.compoundId, ignoreCase = true) &&
            incoming.routeOrigin == DoseRouteOrigin.Omitted
        ) {
            base.withRouteOrigin(existing.routeOrigin)
        } else {
            base
        }
        return preservedRoute.copy(utcOffsetSeconds = preservedOffset, stack = existing?.stack)
    }
}
