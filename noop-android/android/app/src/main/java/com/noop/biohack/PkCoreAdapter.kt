package com.noop.biohack

import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.PkDoseInput
import com.noop.core.CorePk
import com.noop.core.CorePkUnavailable
import kotlin.math.abs

/**
 * Pure `:app` bridge adapter for caffeine bedtime assessments backed by Swift `CorePk` (`pk.caffeineAtBedtime`).
 *
 * Kept distinct from `:biohack-core`'s [Pharmacokinetics] (which retains shared data types, catalogue defaults, and
 * meal-timing contracts) so the two modules never collide on a duplicate JVM class name.
 */
object PkCoreAdapter {

    /**
     * Evaluates residual caffeine at [bedtimeEpochSec] via Swift `Pharmacokinetics.assessCaffeineAtBedtime`
     * (legacy instantaneous 5.5 h decay), used by check-in sentence parsing (`JournalCheckIn`, `ConciergeRouterIo`).
     */
    fun assessCaffeineAtBedtime(
        doses: List<DoseEvent>,
        bedtimeEpochSec: Long,
    ): CaffeineBedtimeAssessment {
        val inputs = toCaffeineInputs(doses, bedtimeEpochSec, overrideHalfLifeHours = null)
        val ans = CorePk.caffeineAtBedtime(
            doses = inputs,
            bedtimeEpochSec = bedtimeEpochSec,
            bateman = false,
        )
        return requireNotNull(ans.assessment) {
            "pk.caffeineAtBedtime(instantaneous) returned null assessment"
        }.base
    }

    /**
     * Safe variant for keystroke-driven sentence parsing: returns `null` when the native library is unloaded on a
     * device ([CorePkUnavailable]), never fabricating fallback numbers.
     */
    fun assessCaffeineAtBedtimeOrNull(
        doses: List<DoseEvent>,
        bedtimeEpochSec: Long,
    ): CaffeineBedtimeAssessment? = try {
        assessCaffeineAtBedtime(doses, bedtimeEpochSec)
    } catch (_: CorePkUnavailable) {
        null
    }

    /**
     * Evaluates Bateman oral-absorption caffeine residual at [bedtimeEpochSec] via Swift
     * `Pharmacokinetics.assessCaffeineAtBedtimeBateman`.
     *
     * Returns `null` when caffeine doses were logged but none could be solved (e.g. every dose was in mL of unknown
     * vial strength or in a non-mass unit); returns a zero-residual `LOW` assessment when [doses] contains no caffeine.
     */
    fun assessCaffeineAtBedtimeBateman(
        doses: List<DoseEvent>,
        bedtimeEpochSec: Long,
        mealEpochsSec: List<Long> = emptyList(),
        overrideHalfLifeHours: Double? = null,
    ): CaffeineBatemanAssessment? = assessCaffeineAtBedtimeBatemanFull(
        doses = doses,
        bedtimeEpochSec = bedtimeEpochSec,
        mealEpochsSec = mealEpochsSec,
        overrideHalfLifeHours = overrideHalfLifeHours,
    ).assessment

    /** Full answer including [CorePk.CaffeineAtBedtime.dosesLeftOutText] when unusable doses were excluded. */
    fun assessCaffeineAtBedtimeBatemanFull(
        doses: List<DoseEvent>,
        bedtimeEpochSec: Long,
        mealEpochsSec: List<Long> = emptyList(),
        overrideHalfLifeHours: Double? = null,
    ): CorePk.CaffeineAtBedtime {
        val inputs = toCaffeineInputs(doses, bedtimeEpochSec, overrideHalfLifeHours)
        return CorePk.caffeineAtBedtime(
            doses = inputs,
            bedtimeEpochSec = bedtimeEpochSec,
            mealEpochsSec = mealEpochsSec,
            overrideHalfLifeHours = overrideHalfLifeHours,
            bateman = true,
        )
    }

    /** True-zero Bateman assessment at [bedtimeEpochSec] when a day has no caffeine doses. */
    fun zeroCaffeineAtBedtime(bedtimeEpochSec: Long): CaffeineBedtimeAssessment =
        requireNotNull(assessCaffeineAtBedtimeBateman(emptyList(), bedtimeEpochSec)) {
            "empty caffeine assessment must return 0 mg LOW"
        }.base

    private fun toCaffeineInputs(
        doses: List<DoseEvent>,
        bedtimeEpochSec: Long,
        overrideHalfLifeHours: Double?,
    ): List<PkDoseInput> = doses
        .asSequence()
        .filter { ev ->
            ev.takenAtEpochSec <= bedtimeEpochSec &&
                (ev.compoundId.equals(ClinicalCatalog.CAFFEINE.id, ignoreCase = true) ||
                    ClinicalCatalog.findByIdOrAlias(ev.compoundId)?.id == ClinicalCatalog.CAFFEINE.id)
        }
        .map { ev ->
            val explicitOverride = ev.overrideHalfLifeHours
                ?: ev.halfLifeHours.takeIf { it > 0.0 && abs(it - Pharmacokinetics.CAFFEINE_HALF_LIFE_HOURS) > 1e-6 }
            ev.toPkDoseInput().copy(
                compoundId = ClinicalCatalog.CAFFEINE.id,
                overrideHalfLifeHours = overrideHalfLifeHours ?: explicitOverride,
            )
        }
        .toList()
}
