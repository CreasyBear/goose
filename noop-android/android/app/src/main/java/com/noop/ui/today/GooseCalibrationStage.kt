package com.noop.ui.today

import com.noop.analytics.Baselines
import com.noop.biohack.twin.TwinStateId
import com.noop.ui.twin.TwinStateReadout

/**
 * Where the personal baseline stands, from the count of valid nights and the nights since the last one. The Kotlin
 * twin of `GooseAppState/Calibration/GooseCalibrationStage.swift`: same stages, same thresholds, same words. Every
 * threshold is [Baselines]' own constant, so the stage cannot drift from the scorer it describes.
 */
enum class GooseCalibrationStage {
    DAY0_EMPTY,
    SEEDING,
    PROVISIONAL,
    REFINING,
    CALIBRATED,
    STALE,
    ;

    /** True only with a usable baseline (`BaselineState.usable`): never while empty, seeding or stale. */
    val canShowRecoveryPct: Boolean
        get() = this == PROVISIONAL || this == REFINING || this == CALIBRATED

    companion object {
        /** Valid nights before a baseline is usable and Recovery may be shown. */
        const val SEED_NIGHTS: Int = Baselines.minNightsSeed

        /** Valid nights before the baseline leaves its fast early adaptation. */
        const val REFINE_NIGHTS: Int = Baselines.earlyAdaptNights

        /** Valid nights before the baseline is fully trusted. */
        const val TRUST_NIGHTS: Int = Baselines.minNightsTrust

        /** Days a nightly vital may be carried forward and still read as the latest. */
        const val VITAL_CARRY_DAYS: Int = Baselines.vitalCarryDays

        /** Nights without a valid one after which a usable baseline is stale. */
        const val STALE_NIGHTS: Int = Baselines.staleDays

        /** `Baselines.computeStatus` with its provisional band split at [REFINE_NIGHTS] and zero nights named. */
        fun resolve(validNights: Int, nightsSinceUpdate: Int = 0): GooseCalibrationStage {
            val nights = maxOf(0, validNights)
            return when {
                nightsSinceUpdate > STALE_NIGHTS && nights >= SEED_NIGHTS -> STALE
                nights == 0 -> DAY0_EMPTY
                nights < SEED_NIGHTS -> SEEDING
                nights < REFINE_NIGHTS -> PROVISIONAL
                nights < TRUST_NIGHTS -> REFINING
                else -> CALIBRATED
            }
        }
    }
}

/** A stage with the two counts it was resolved from, and the words for it. Negative counts are read as zero. */
class GooseCalibrationStatus(validNights: Int, nightsSinceUpdate: Int = 0) {
    val validNights: Int = maxOf(0, validNights)
    val nightsSinceUpdate: Int = maxOf(0, nightsSinceUpdate)
    val stage: GooseCalibrationStage = GooseCalibrationStage.resolve(this.validNights, this.nightsSinceUpdate)

    val canShowRecoveryPct: Boolean
        get() = stage.canShowRecoveryPct

    /** True while a vital from the last valid night may still be shown as the latest reading. */
    val canCarryVitals: Boolean
        get() = validNights > 0 && nightsSinceUpdate <= GooseCalibrationStage.VITAL_CARRY_DAYS

    /** Valid nights still needed before Recovery is shown. */
    val nightsUntilRecovery: Int
        get() = maxOf(0, GooseCalibrationStage.SEED_NIGHTS - validNights)

    /** One factual line, for example `Night 2 of 4 · Calibrating HRV & RHR`. */
    val progressDescriptor: String
        get() = when (stage) {
            GooseCalibrationStage.DAY0_EMPTY -> "No nights yet · Recovery needs ${GooseCalibrationStage.SEED_NIGHTS} nights"
            GooseCalibrationStage.SEEDING -> "Night $validNights of ${GooseCalibrationStage.SEED_NIGHTS} · Calibrating HRV & RHR"
            GooseCalibrationStage.PROVISIONAL -> "Night $validNights of ${GooseCalibrationStage.TRUST_NIGHTS} · Provisional baseline"
            GooseCalibrationStage.REFINING -> "Night $validNights of ${GooseCalibrationStage.TRUST_NIGHTS} · Refining baseline"
            GooseCalibrationStage.CALIBRATED -> "Baseline calibrated · $validNights nights"
            GooseCalibrationStage.STALE -> "Baseline stale · No valid night in $nightsSinceUpdate nights"
        }

    /** A scored Recovery for display: null until the baseline is usable, whatever the scorer handed over. */
    fun displayedRecoveryPct(scored: Double?): Double? = if (canShowRecoveryPct && scored != null && scored.isFinite()) scored else null

    /**
     * The twin's one-line readout: a past day, the calibration state while Recovery is withheld, or the live `SM-25`
     * state.
     */
    fun twinReadout(
        isPastDay: Boolean,
        liveState: TwinStateId,
        signals: TwinStateReadout.Signals = TwinStateReadout.Signals(),
    ): TwinStateReadout = when {
        isPastDay -> TwinStateReadout.pastDay(signals)
        stage == GooseCalibrationStage.DAY0_EMPTY -> TwinStateReadout.day0Empty
        stage == GooseCalibrationStage.SEEDING -> TwinStateReadout.calibrating(validNights, GooseCalibrationStage.SEED_NIGHTS)
        stage == GooseCalibrationStage.STALE -> TwinStateReadout.stale(nightsSinceUpdate)
        else -> TwinStateReadout.live(liveState, signals)
    }

    override fun equals(other: Any?): Boolean =
        other is GooseCalibrationStatus && other.validNights == validNights && other.nightsSinceUpdate == nightsSinceUpdate

    override fun hashCode(): Int = 31 * validNights + nightsSinceUpdate

    override fun toString(): String = "GooseCalibrationStatus(validNights=$validNights, nightsSinceUpdate=$nightsSinceUpdate, stage=$stage)"
}
