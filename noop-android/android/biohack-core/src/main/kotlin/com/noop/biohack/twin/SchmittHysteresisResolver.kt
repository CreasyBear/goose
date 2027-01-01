package com.noop.biohack.twin

/**
 * Pure asymmetric Schmitt-trigger, dwell-lock, and solar-backdrop hysteresis resolver.
 *
 * Prevents visual jitter when biometric readings oscillate near physiological thresholds
 * (e.g., live HR bouncing `151 <-> 152 bpm`, Charge rescoring `33.8% <-> 34.1%`, or Bateman
 * caffeine crossing `28.0 mg` near bedtime).
 */
object SchmittHysteresisResolver {
    const val HONK_DURATION_MS: Long = 750L
    const val HONK_REFRACTORY_MS: Long = 750L

    const val Z4_ENTER_SUSTAIN_MS: Long = 8_000L
    const val Z4_EXIT_SUSTAIN_MS: Long = 15_000L
    const val Z4_EXIT_DELTA_BPM: Int = 6
    const val OPTICAL_RELOCK_MS: Long = 10_000L

    const val WIRED_CAFF_ENTER_MG: Double = 28.0
    const val WIRED_CAFF_EXIT_MG: Double = 22.0
    const val PEAK_CAFF_ENTER_MG: Double = 85.0
    const val PEAK_CAFF_EXIT_MG: Double = 65.0
    const val ESPRESSO_PROP_ENTER_MG: Double = 65.0
    const val ESPRESSO_PROP_EXIT_MG: Double = 45.0

    /**
     * The core's bands of Recovery (Swift `RecoveryScorer.bandYellowFrom` and `bandGreenFrom`), and Kotlin's one copy of
     * them, for where the goose and the pages run without the core: the lowest scores that print as 34 and as 67.
     */
    const val LOW_CHARGE_ENTER_PCT: Double = 33.5
    const val LOW_CHARGE_EXIT_PCT: Double = 36.0
    const val GREEN_CHARGE_ENTER_PCT: Double = 66.5
    const val GREEN_CHARGE_EXIT_PCT: Double = 64.0

    const val MEAL_ENTER_MAX_SEC: Long = 3_600L // 60 min
    const val MEAL_EXIT_MIN_SEC: Long = 4_500L  // 75 min

    const val BREATH_LINGER_MAX_SEC: Long = 300L // 5 min post-session calm hover

    const val IDLE_PERCH_STILL_MS: Long = 14_000L
    const val IDLE_BLINK_BURST_MS: Long = 1_500L
    const val IDLE_CYCLE_MS: Long = IDLE_PERCH_STILL_MS + IDLE_BLINK_BURST_MS

    /** High-activating Schmitt trigger: latches ON at `>= enterAtOrAbove`, clears ON at `<= exitAtOrBelow`. */
    fun schmittHigh(
        prev: Boolean,
        value: Double,
        enterAtOrAbove: Double,
        exitAtOrBelow: Double,
    ): Boolean {
        require(exitAtOrBelow < enterAtOrAbove) {
            "Schmitt deadband requires exitAtOrBelow ($exitAtOrBelow) < enterAtOrAbove ($enterAtOrAbove)"
        }
        if (!value.isFinite()) return false
        return if (prev) value > exitAtOrBelow else value >= enterAtOrAbove
    }

    /** Low-activating Schmitt trigger: latches ON at `< enterBelow`, clears ON at `>= exitAtOrAbove`. */
    fun schmittLow(
        prev: Boolean,
        value: Double?,
        enterBelow: Double,
        exitAtOrAbove: Double,
    ): Boolean {
        require(enterBelow < exitAtOrAbove) {
            "Schmitt low deadband requires enterBelow ($enterBelow) < exitAtOrAbove ($exitAtOrAbove)"
        }
        if (value == null || !value.isFinite()) return false
        return if (prev) value < exitAtOrAbove else value < enterBelow
    }

    /** Post-meal elapsed-seconds latch: enters at `0..3599s` (`< 60m`), holds until `>= 4500s` (`75m`). */
    fun schmittMealElapsed(prev: Boolean, elapsedSec: Long?): Boolean = when {
        elapsedSec == null || elapsedSec < 0L -> false
        prev -> elapsedSec < MEAL_EXIT_MIN_SEC
        else -> elapsedSec < MEAL_ENTER_MAX_SEC
    }

    /**
     * Wrap-aware pre-bed / nocturnal window used to trigger [TwinStateId.BATEMAN_WIRED_EYE].
     * Active whenever [inSleepWindow] is true, OR from `min(22:00, plannedBed - 60m)` (clamped to evening
     * `>= 20:00` for early bedtimes in `18:00..20:59`) through `05:29` (`329` min). Cleared cleanly at
     * morning wake (`>= 05:30` outside sleep).
     */
    fun isInNightPreBedWindow(
        localMinuteOfDay: Int,
        plannedBedtimeMinuteOfDay: Int,
        inSleepWindow: Boolean,
    ): Boolean {
        if (inSleepWindow) return true
        val effectiveStart = when (plannedBedtimeMinuteOfDay) {
            in 1080..1259 -> 20 * 60 // 18:00..20:59 early sleepers -> clamp pre-bed start to 20:00 (1200)
            in 1260..1379 -> plannedBedtimeMinuteOfDay - 60 // 21:00..22:59 -> plannedBed - 60m (20:00..21:59)
            else -> 22 * 60 // 23:00+ or after midnight -> default 22:00 (1320)
        }
        return localMinuteOfDay >= effectiveStart || localMinuteOfDay < 330
    }

    fun minDwellMs(state: TwinStateId): Long = state.minDwellMs

    fun explicitPriority(state: TwinStateId): Int = state.priority

    /**
     * Enforces minimum dwell locks on relaxation to lower-priority states while permitting
     * immediate upward preemption by higher-priority states (`P0..P7`).
     */
    fun resolveDwellLockedState(
        current: TwinStateId,
        rawTarget: TwinStateId,
        stateEnteredAtMs: Long,
        nowMs: Long,
    ): TwinStateId {
        if (rawTarget == current) return current
        val preemptsUpward = explicitPriority(rawTarget) < explicitPriority(current)
        if (preemptsUpward) return rawTarget
        val dwellElapsed = if (nowMs >= stateEnteredAtMs) nowMs - stateEnteredAtMs else Long.MAX_VALUE
        return if (dwellElapsed >= minDwellMs(current)) rawTarget else current
    }

    /**
     * Resolves the `96x96` porthole backdrop with a 15-minute solar deadband across
     * Dawn (`05:15..07:59`), Day (`08:00..17:29`), Dusk (`17:30..20:29`), and Night (`20:30..05:14`).
     */
    fun resolveBackdropWithHysteresis(
        prev: TwinBackdropId,
        localMinuteOfDay: Int,
        sailingStateActive: Boolean,
        sleepOrRestActive: Boolean,
    ): TwinBackdropId {
        if (sailingStateActive && !sleepOrRestActive) return TwinBackdropId.OPEN_WATER_REGATTA
        if (sleepOrRestActive) return TwinBackdropId.NIGHT_CAMPFIRE_COVE
        return when (prev) {
            TwinBackdropId.DAWN_COVE ->
                if (localMinuteOfDay in 300..494) TwinBackdropId.DAWN_COVE else nominalSolarBackdrop(localMinuteOfDay)
            TwinBackdropId.DAY_COVE ->
                if (localMinuteOfDay in 465..1064) TwinBackdropId.DAY_COVE else nominalSolarBackdrop(localMinuteOfDay)
            TwinBackdropId.DUSK_COVE ->
                if (localMinuteOfDay in 1035..1244) TwinBackdropId.DUSK_COVE else nominalSolarBackdrop(localMinuteOfDay)
            TwinBackdropId.NIGHT_CAMPFIRE_COVE ->
                if (localMinuteOfDay >= 1215 || localMinuteOfDay <= 329) {
                    TwinBackdropId.NIGHT_CAMPFIRE_COVE
                } else {
                    nominalSolarBackdrop(localMinuteOfDay)
                }
            TwinBackdropId.OPEN_WATER_REGATTA -> nominalSolarBackdrop(localMinuteOfDay)
        }
    }

    fun nominalSolarBackdrop(localMinuteOfDay: Int): TwinBackdropId = when (localMinuteOfDay) {
        in 315..479 -> TwinBackdropId.DAWN_COVE
        in 480..1049 -> TwinBackdropId.DAY_COVE
        in 1050..1229 -> TwinBackdropId.DUSK_COVE
        else -> TwinBackdropId.NIGHT_CAMPFIRE_COVE
    }
}
