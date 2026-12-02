package com.noop.biohack.twin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkoutProvenanceVerifierTest {

    @Test
    fun liveBleWorkoutWithManualSourcePassesWhileUnverifiedManualFormFails() {
        // AppViewModel.stopWorkout() shape: source="manual" WITH strain + avgHr + maxHr
        val liveBleRun = ArchiveWorkoutInput(
            sport = "Running",
            source = "manual",
            startEpochSec = 1_800_000_000L,
            endEpochSec = 1_800_002_400L,
            durationSec = 2_400.0,
            avgHr = 152,
            maxHr = 176,
            strain = 12.4,
            hrSampleCoverage = 0.91,
        )
        assertEquals(
            WorkoutProvenanceResult.Verified(TwinModality.RUNNING, "TIER_A_OPTICAL_HR"),
            WorkoutProvenanceVerifier.verify(liveBleRun, morningChargePct = 78.0),
        )

        // WorkoutEditing.buildManualRow() shape: source="manual" WITHOUT strain/maxHr/zones
        val unverifiedManualRun = ArchiveWorkoutInput(
            sport = "Running",
            source = "manual",
            startEpochSec = 1_800_000_000L,
            endEpochSec = 1_800_002_400L,
            durationSec = 2_400.0,
            avgHr = 152,
            maxHr = null,
            strain = null,
            hasZonesJson = false,
            hrSampleCoverage = null,
        )
        assertEquals(
            WorkoutProvenanceResult.Rejected(ProvenanceRejection.UNVERIFIED_MANUAL_ENTRY),
            WorkoutProvenanceVerifier.verify(unverifiedManualRun, morningChargePct = 78.0),
        )

        // Explicit sparse optical HR coverage (< 0.65) fails even if strain is populated
        val sparseCoverageRun = liveBleRun.copy(hrSampleCoverage = 0.42)
        assertEquals(
            WorkoutProvenanceResult.Rejected(ProvenanceRejection.UNVERIFIED_MANUAL_ENTRY),
            WorkoutProvenanceVerifier.verify(sparseCoverageRun, morningChargePct = 78.0),
        )
    }

    @Test
    fun carSpeedGpxSpoofingRejectedByVelocityEnvelope() {
        val carSpoofRun = ArchiveWorkoutInput(
            sport = "Running",
            source = "workout-files",
            startEpochSec = 1_800_000_000L,
            endEpochSec = 1_800_001_800L,
            durationSec = 1_800.0,
            avgHr = 148,
            maxHr = 166,
            strain = 10.5,
            distanceMeters = 45_000.0, // 25.0 m/s = 90 km/h car commute!
            hasRoutePolyline = true,
        )
        assertEquals(
            WorkoutProvenanceResult.Rejected(ProvenanceRejection.VELOCITY_IMPLAUSIBLE),
            WorkoutProvenanceVerifier.verify(carSpoofRun, morningChargePct = 80.0),
        )

        val validRunGps = carSpoofRun.copy(distanceMeters = 6_000.0) // 3.33 m/s = 5:00/km
        assertEquals(
            WorkoutProvenanceResult.Verified(TwinModality.RUNNING, "TIER_A_OPTICAL_HR"),
            WorkoutProvenanceVerifier.verify(validRunGps, morningChargePct = 80.0),
        )
    }

    @Test
    fun syntheticFlatlineHrGeneratorRejected() {
        val flatlineCycle = ArchiveWorkoutInput(
            sport = "Cycling",
            source = "manual",
            startEpochSec = 1_800_000_000L,
            endEpochSec = 1_800_003_600L,
            durationSec = 3_600.0,
            avgHr = 145,
            maxHr = 146, // dynamicRange = 1 < 4
            hrStdDevBpm = 0.4,
            strain = 11.0,
        )
        assertEquals(
            WorkoutProvenanceResult.Rejected(ProvenanceRejection.FLATLINE_SYNTHETIC_HR),
            WorkoutProvenanceVerifier.verify(flatlineCycle, morningChargePct = 75.0),
        )
    }

    @Test
    fun hevyLiftingSourcePassesWithoutRequiringHighEdwardsHr() {
        val canonicalStrengthSports = listOf(
            "Strength Training",
            "Traditional Strength Training",
            "Functional Strength Training",
            "strength_training",
            "Weight Training",
            "weight_training",
            "Strength",
        )
        for (sport in canonicalStrengthSports) {
            val hevyLift = ArchiveWorkoutInput(
                sport = sport,
                source = "lifting",
                startEpochSec = 1_800_000_000L,
                endEpochSec = 1_800_002_700L,
                durationSec = 2_700.0,
                avgHr = null,
                maxHr = null,
                strain = null,
            )
            assertEquals(
                "Expected Hevy lifting sport '$sport' to verify",
                WorkoutProvenanceResult.Verified(TwinModality.STRENGTH, "TIER_B_HEVY_LIFTING"),
                WorkoutProvenanceVerifier.verify(hevyLift, morningChargePct = 70.0),
            )
        }
    }

    @Test
    fun nonFiniteDistanceAndStrainFailClosedWithoutBypassingGpsOrOpticalGuards() {
        val infGpsRun = ArchiveWorkoutInput(
            sport = "Running",
            source = "workout-files",
            startEpochSec = 1_800_000_000L,
            endEpochSec = 1_800_002_400L,
            durationSec = 2_400.0,
            distanceMeters = Double.POSITIVE_INFINITY,
            hasRoutePolyline = true,
        )
        assertEquals(
            WorkoutProvenanceResult.Rejected(ProvenanceRejection.VELOCITY_IMPLAUSIBLE),
            WorkoutProvenanceVerifier.verify(infGpsRun, morningChargePct = 80.0),
        )
        assertEquals(
            WorkoutProvenanceResult.Rejected(ProvenanceRejection.VELOCITY_IMPLAUSIBLE),
            WorkoutProvenanceVerifier.verify(infGpsRun.copy(distanceMeters = Double.NaN), morningChargePct = 80.0),
        )

        val nanStrainRun = ArchiveWorkoutInput(
            sport = "Running",
            source = "manual",
            startEpochSec = 1_800_000_000L,
            endEpochSec = 1_800_002_400L,
            durationSec = 2_400.0,
            avgHr = 150,
            maxHr = 175,
            strain = Double.NaN,
        )
        assertEquals(
            WorkoutProvenanceResult.Rejected(ProvenanceRejection.UNVERIFIED_MANUAL_ENTRY),
            WorkoutProvenanceVerifier.verify(nanStrainRun, morningChargePct = 80.0),
        )
        assertEquals(
            WorkoutProvenanceResult.Rejected(ProvenanceRejection.UNVERIFIED_MANUAL_ENTRY),
            WorkoutProvenanceVerifier.verify(nanStrainRun.copy(strain = Double.POSITIVE_INFINITY), morningChargePct = 80.0),
        )
    }

    @Test
    fun redChargeBelow34SuppressesHighStrainModalitiesIncludingOtherAerobicAndHeavyStrength() {
        val redDayRun = ArchiveWorkoutInput(
            sport = "Running",
            source = "my-whoop",
            startEpochSec = 1_800_000_000L,
            endEpochSec = 1_800_003_600L,
            durationSec = 3_600.0,
            avgHr = 158,
            maxHr = 180,
            strain = 15.2,
            hasZonesJson = true,
        )
        assertEquals(
            WorkoutProvenanceResult.Rejected(ProvenanceRejection.SUPPRESSED_LOW_CHARGE),
            WorkoutProvenanceVerifier.verify(redDayRun, morningChargePct = 28.0),
        )
        assertEquals(
            WorkoutProvenanceResult.Verified(TwinModality.RUNNING, "TIER_A_OPTICAL_HR"),
            WorkoutProvenanceVerifier.verify(redDayRun, morningChargePct = 34.0),
        )

        // OTHER_AEROBIC (Rowing / Swimming / Hiking) suppressed on Red days
        val redDayRow = redDayRun.copy(sport = "Rowing")
        assertEquals(
            WorkoutProvenanceResult.Rejected(ProvenanceRejection.SUPPRESSED_LOW_CHARGE),
            WorkoutProvenanceVerifier.verify(redDayRow, morningChargePct = 28.0),
        )

        // High-strain Strength Training (>= 8.0 strain) suppressed on Red days
        val redDayHeavyLift = redDayRun.copy(sport = "Strength Training", strain = 12.4)
        assertEquals(
            WorkoutProvenanceResult.Rejected(ProvenanceRejection.SUPPRESSED_LOW_CHARGE),
            WorkoutProvenanceVerifier.verify(redDayHeavyLift, morningChargePct = 28.0),
        )
    }

    @Test
    fun sameDayBikePlusRunWithin30MinGapDetectsTriathlonBrick() {
        val bike = ArchiveWorkoutInput(
            sport = "Cycling",
            source = "my-whoop",
            startEpochSec = 1_800_000_000L,
            endEpochSec = 1_800_003_600L,
            durationSec = 3_600.0,
            avgHr = 144,
            maxHr = 168,
            strain = 12.1,
            hasZonesJson = true,
        )
        val brickRun = ArchiveWorkoutInput(
            sport = "Running",
            source = "my-whoop",
            startEpochSec = 1_800_004_680L, // 18 min T2 transition
            endEpochSec = 1_800_006_780L,
            durationSec = 2_100.0,
            avgHr = 156,
            maxHr = 178,
            strain = 11.4,
            hasZonesJson = true,
        )
        val modalities = WorkoutProvenanceVerifier.resolveDayModalities(listOf(bike, brickRun), morningChargePct = 82.0)
        assertTrue(TwinModality.CYCLING in modalities)
        assertTrue(TwinModality.RUNNING in modalities)
        assertTrue(TwinModality.TRIATHLON in modalities)

        // 45 min gap does NOT count as a triathlon brick
        val lateRun = brickRun.copy(startEpochSec = 1_800_006_300L, endEpochSec = 1_800_008_400L)
        val separateModalities = WorkoutProvenanceVerifier.resolveDayModalities(listOf(bike, lateRun), morningChargePct = 82.0)
        assertFalse(TwinModality.TRIATHLON in separateModalities)
    }
}
