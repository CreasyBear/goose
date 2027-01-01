package com.noop.biohack.twin

import java.util.Locale
import kotlin.math.abs

enum class ProvenanceRejection {
    DURATION_TOO_SHORT,
    UNVERIFIED_MANUAL_ENTRY,
    FLATLINE_SYNTHETIC_HR,
    VELOCITY_IMPLAUSIBLE,
    SUPPRESSED_LOW_CHARGE,
}

sealed interface WorkoutProvenanceResult {
    data class Verified(val modality: TwinModality, val tierLabel: String) : WorkoutProvenanceResult
    data class Rejected(val reason: ProvenanceRejection) : WorkoutProvenanceResult
}

/**
 * Pure-value workout input projected from `WorkoutRow` + `StoredSailingSession` + optional HR coverage.
 */
data class ArchiveWorkoutInput(
    val sport: String,
    val source: String,
    val startEpochSec: Long,
    val endEpochSec: Long,
    val durationSec: Double,
    val avgHr: Int? = null,
    val maxHr: Int? = null,
    val strain: Double? = null,
    val distanceMeters: Double? = null,
    val hasZonesJson: Boolean = false,
    val hasRoutePolyline: Boolean = false,
    val hrSampleCoverage: Double? = null,
    val hrStdDevBpm: Double? = null,
    val hasSailingTelemetryReport: Boolean = false,
)

/**
 * Multi-factor sensor provenance verifier (`G1..G4`).
 *
 * Crucially never trusts or rejects `source == "manual"` in isolation:
 * - Live BLE strap workouts (`AppViewModel.stopWorkout`) persist `source = "manual"` WITH real
 *   `strain`, `avgHr`, `maxHr`, and optical `hrSampleCoverage >= 0.65` -> **VERIFIED (`TIER_A_OPTICAL_HR`)**.
 * - Hand-typed manual entries (`WorkoutEditing.buildManualRow`) persist `source = "manual"` with
 *   `strain = null, maxHr = null, zonesJSON = null` -> **REJECTED (`UNVERIFIED_MANUAL_ENTRY`)**.
 * - Car-speed GPX spoofing -> **REJECTED (`VELOCITY_IMPLAUSIBLE`)**.
 * - Flatline synthetic HR emulators -> **REJECTED (`FLATLINE_SYNTHETIC_HR`)**.
 * - Red recovery days (`morningChargePct < 33.5`, printed as 33 or less) suppress high-strain modality grind -> **REJECTED (`SUPPRESSED_LOW_CHARGE`)**.
 */
object WorkoutProvenanceVerifier {
    const val MIN_OPTICAL_HR_COVERAGE: Double = 0.65
    const val RED_CHARGE_THRESHOLD_PCT: Double = SchmittHysteresisResolver.LOW_CHARGE_ENTER_PCT
    const val RED_DAY_MAX_STRENGTH_STRAIN: Double = 8.0
    const val BRICK_MAX_TRANSITION_GAP_SEC: Long = 1_800L // 30 min T2 transition

    private val RUNNING_SPORTS = setOf("running", "treadmill run", "trail running")
    private val CYCLING_SPORTS = setOf("cycling", "indoor cycle", "spinning", "mountain biking", "biking")
    private val SWIM_SPORTS = setOf("open-water swim", "pool swim", "swimming")
    private val STRENGTH_SPORTS = setOf(
        "strength",
        "strength training",
        "traditional strength training",
        "functional strength training",
        "strength_training",
        "weight training",
        "weight_training",
        "weightlifting",
        "powerlifting",
        "bodybuilding",
        "calisthenics",
        "crossfit",
    )
    private val EXTERNAL_TRUSTED_GPS_SOURCES = setOf("workout-files", "apple-health", "health-connect", "my-whoop")
    private val RED_DAY_SUPPRESSED_MODALITIES = setOf(
        TwinModality.RUNNING,
        TwinModality.CYCLING,
        TwinModality.TRIATHLON,
        TwinModality.SAILING,
        TwinModality.OTHER_AEROBIC,
    )

    fun classifyModality(sportRaw: String): TwinModality? {
        val norm = sportRaw.trim().lowercase(Locale.US)
        return when {
            norm == "sailing" -> TwinModality.SAILING
            norm == "triathlon" || norm == "multisport" -> TwinModality.TRIATHLON
            norm in RUNNING_SPORTS -> TwinModality.RUNNING
            norm in CYCLING_SPORTS -> TwinModality.CYCLING
            norm in STRENGTH_SPORTS -> TwinModality.STRENGTH
            norm == "meditation" || norm == "breathwork" -> TwinModality.BREATHWORK
            norm in SWIM_SPORTS || norm == "rowing" || norm == "hiking" -> TwinModality.OTHER_AEROBIC
            else -> null
        }
    }

    fun minDurationSecFor(modality: TwinModality): Double = when (modality) {
        TwinModality.SAILING -> 40.0 * 60.0
        TwinModality.CYCLING, TwinModality.TRIATHLON -> 30.0 * 60.0
        TwinModality.RUNNING -> 20.0 * 60.0
        TwinModality.STRENGTH -> 15.0 * 60.0
        TwinModality.BREATHWORK -> 5.0 * 60.0
        TwinModality.OTHER_AEROBIC -> 20.0 * 60.0
    }

    fun verify(
        workout: ArchiveWorkoutInput,
        morningChargePct: Double?,
    ): WorkoutProvenanceResult {
        val modality = classifyModality(workout.sport)
            ?: return WorkoutProvenanceResult.Rejected(ProvenanceRejection.UNVERIFIED_MANUAL_ENTRY)

        if (!workout.durationSec.isFinite() || workout.durationSec < minDurationSecFor(modality)) {
            return WorkoutProvenanceResult.Rejected(ProvenanceRejection.DURATION_TOO_SHORT)
        }

        // Fail closed on non-finite strain or distance metrics
        val validStrain = workout.strain?.takeIf { it.isFinite() && it >= 0.0 }
        if (workout.strain != null && validStrain == null) {
            return WorkoutProvenanceResult.Rejected(ProvenanceRejection.UNVERIFIED_MANUAL_ENTRY)
        }
        val finiteDistance = workout.distanceMeters?.takeIf { it.isFinite() && it > 0.0 }
        if (workout.distanceMeters != null && !workout.distanceMeters.isFinite()) {
            return WorkoutProvenanceResult.Rejected(ProvenanceRejection.VELOCITY_IMPLAUSIBLE)
        }

        // Gate G4: Never reward high-strain workouts on Red (< 34%) recovery days
        val isRedDay = morningChargePct != null && morningChargePct.isFinite() &&
            morningChargePct < RED_CHARGE_THRESHOLD_PCT
        if (isRedDay) {
            val highStrainStrength = modality == TwinModality.STRENGTH &&
                validStrain != null && validStrain >= RED_DAY_MAX_STRENGTH_STRAIN
            if (modality in RED_DAY_SUPPRESSED_MODALITIES || highStrainStrength) {
                return WorkoutProvenanceResult.Rejected(ProvenanceRejection.SUPPRESSED_LOW_CHARGE)
            }
        }

        // Gate G2: GPS / velocity plausibility envelope whenever route & distance are attached
        if (workout.hasRoutePolyline && finiteDistance != null) {
            val speedMps = finiteDistance / workout.durationSec
            val plausible = when (modality) {
                TwinModality.RUNNING -> speedMps in 1.5..7.2
                TwinModality.CYCLING, TwinModality.TRIATHLON -> speedMps in 2.8..17.5
                TwinModality.SAILING -> speedMps in 0.6..16.0
                else -> speedMps <= 20.0
            }
            if (!plausible) {
                return WorkoutProvenanceResult.Rejected(ProvenanceRejection.VELOCITY_IMPLAUSIBLE)
            }
        }

        // Gate G3: Hevy / CoreLiftingImport structured strength provenance
        if (modality == TwinModality.STRENGTH &&
            workout.source.equals("lifting", ignoreCase = true) &&
            workout.durationSec <= 10_800.0
        ) {
            return WorkoutProvenanceResult.Verified(TwinModality.STRENGTH, "TIER_B_HEVY_LIFTING")
        }

        // Gate G1: Cardiac continuity & anti-flatline check
        val hasHrStats = workout.avgHr != null && workout.maxHr != null
        if (workout.durationSec >= 1_200.0) {
            val flatlineStdDev = workout.hrStdDevBpm != null &&
                (!workout.hrStdDevBpm.isFinite() || workout.hrStdDevBpm < 1.5)
            val flatlineRange = hasHrStats && (workout.maxHr!! - workout.avgHr!! < 4)
            if (flatlineRange || flatlineStdDev) {
                return WorkoutProvenanceResult.Rejected(ProvenanceRejection.FLATLINE_SYNTHETIC_HR)
            }
        }

        // If explicit hrSampleCoverage was inspected and fell below 0.65, optical continuity failed
        val coverageSufficientIfMeasured = workout.hrSampleCoverage == null ||
            (workout.hrSampleCoverage.isFinite() && workout.hrSampleCoverage >= MIN_OPTICAL_HR_COVERAGE)

        val hasOpticalTelemetry = coverageSufficientIfMeasured && (
            (validStrain != null && hasHrStats) ||
                workout.hasZonesJson ||
                (workout.hrSampleCoverage != null && workout.hrSampleCoverage >= MIN_OPTICAL_HR_COVERAGE && hasHrStats) ||
                (modality == TwinModality.SAILING && workout.hasSailingTelemetryReport && hasHrStats)
            )

        val hasVerifiedExternalGps = workout.source.lowercase(Locale.US) in EXTERNAL_TRUSTED_GPS_SOURCES &&
            workout.hasRoutePolyline &&
            (finiteDistance ?: 0.0) >= 1_500.0

        return when {
            hasOpticalTelemetry -> WorkoutProvenanceResult.Verified(modality, "TIER_A_OPTICAL_HR")
            hasVerifiedExternalGps -> WorkoutProvenanceResult.Verified(modality, "TIER_B_EXTERNAL_GPS")
            else -> WorkoutProvenanceResult.Rejected(ProvenanceRejection.UNVERIFIED_MANUAL_ENTRY)
        }
    }

    /** Detects verified daily modalities including same-day Cycling + Running brick transitions (`<= 30 min` gap). */
    fun resolveDayModalities(
        workouts: List<ArchiveWorkoutInput>,
        morningChargePct: Double?,
    ): Set<TwinModality> {
        val verifiedRows = workouts.mapNotNull { w ->
            (verify(w, morningChargePct) as? WorkoutProvenanceResult.Verified)?.let { it.modality to w }
        }
        val result = verifiedRows.mapTo(LinkedHashSet()) { it.first }
        val bikes = verifiedRows.filter { it.first == TwinModality.CYCLING }.map { it.second }
        val runs = verifiedRows.filter { it.first == TwinModality.RUNNING }.map { it.second }
        val hasBrickTransition = bikes.any { b ->
            runs.any { r ->
                val gap = minOf(abs(r.startEpochSec - b.endEpochSec), abs(b.startEpochSec - r.endEpochSec))
                gap <= BRICK_MAX_TRANSITION_GAP_SEC
            }
        }
        if (hasBrickTransition) result.add(TwinModality.TRIATHLON)
        return result
    }
}
