package com.noop.ui.goose

import com.noop.ui.recovery.*
import com.noop.ui.strain.*
import com.noop.core.CoreTraining
import com.noop.core.CoreTrainingReports
import com.noop.core.CoreTrainingSession
import com.noop.data.WorkoutRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset

class GooseStrengthProgressionModelsTest {

    private fun fixture(name: String): String =
        javaClass.getResource("/training/$name.json")!!.readText()

    @Test
    fun firstSessionEmitsZeroFakePrsWhileSecondSessionEarnsPrsAndExcludesWarmups() {
        val detail = CoreTrainingSession.parse(fixture("session-strength"))!!
        val strengthReport = CoreTrainingReports.parseStrength(fixture("strength"))!!

        // 1. First-ever session (no earlier sessions in history): ZERO PRs!
        val firstSessionDetail = detail.copy(startTs = 1790000000L, endTs = 1790003600L)
        val firstLedger = StrengthSessionHighlightResolver.compute(
            detail = firstSessionDetail,
            strengthReport = strengthReport,
            zone = ZoneOffset.UTC,
        )
        assertTrue("First-time exercise log must emit zero PRs", firstLedger.earnedPrs.isEmpty())
        assertNull(firstLedger.prBannerHeadline)

        // 2. Session at 1793016000 (after bench-1 at 1792400400 with 78kg x 8 @8 = 104kg e1RM,
        //    and if we filter out same-day bench-0 by testing against bench-1..bench-4):
        val priorOnlyReport = strengthReport.copy(
            recentSessions = strengthReport.recentSessions.filter { it.id != "bench-0" },
        )
        // Also inject a giant 150kg warmup set to prove warmups NEVER trigger HEAVIEST or NEW e1RM!
        val benchEx = detail.groups[0][0]
        val warmupSpikeSet = CoreTrainingSession.Set(
            index = 0,
            type = "warmup",
            isWorking = false,
            weightKg = 150.0,
            reps = 5,
            leftReps = null,
            rightReps = null,
            durationS = null,
            distanceM = null,
            rpe = null,
            e1rmKg = 175.0,
            bodyweightLoadKg = null,
        )
        val detailWithHeavyWarmup = detail.copy(
            groups = listOf(
                listOf(
                    benchEx.copy(sets = listOf(warmupSpikeSet) + benchEx.sets.drop(1)),
                    detail.groups[0][1],
                ),
            ),
        )

        val earnedLedger = StrengthSessionHighlightResolver.compute(
            detail = detailWithHeavyWarmup,
            strengthReport = priorOnlyReport,
            zone = ZoneOffset.UTC,
        )
        // Bench press working set is 80 kg x 8 @8 (106.67 kg e1RM) vs prior 78 kg x 8 @8 (104.0 kg e1RM)
        // Pull-up has 0 earlier sessions -> 0 PRs on Pull-up!
        assertTrue(earnedLedger.earnedPrs.isNotEmpty())
        assertTrue(earnedLedger.earnedPrs.all { it.exerciseTitle == "Bench press" })
        val e1rmPr = earnedLedger.earnedPrs.first { it.kind == PrKind.NEW_E1RM }
        assertEquals(106.666, e1rmPr.valueKg, 0.05)
        assertEquals(2.666, e1rmPr.deltaKg, 0.05)
        val heavyPr = earnedLedger.earnedPrs.first { it.kind == PrKind.HEAVIEST_SET }
        assertEquals(80.0, heavyPr.valueKg, 0.01) // 80kg working set, NOT 150kg warmup!
        assertEquals(2.0, heavyPr.deltaKg, 0.01)

        val benchRow = earnedLedger.rows.first { it.title == "Bench press" }
        assertEquals("+2 kg", benchRow.vsPreviousText)
        assertTrue(benchRow.transcriptSegments.first().isWarmup)
        assertTrue(benchRow.transcriptSegments.first().text.startsWith("W "))
        assertTrue(benchRow.transcriptSegments[1].text.contains("80×8 @8"))
        assertEquals(5, benchRow.sparklineValues.size)
    }

    @Test
    fun progressionChartModelHonorsVolumeFlagAndUnclearTheilSenSlope() {
        val strength = CoreTrainingReports.parseStrength(fixture("strength"))!!
        val e1rmChart = ExerciseProgressionChartModel.fromReport(strength)
        assertFalse(e1rmChart.isVolume)
        assertEquals("ESTIMATED 1RM · KG", e1rmChart.metricHeading)
        assertEquals(5, e1rmChart.points.size)
        assertTrue(e1rmChart.trendSlopeHeader.contains("+2.7 kg/wk"))

        // Unclear slope (IQR spans 0) must NOT emit a fake slope number
        val unclearExercise = strength.exercise.copy(
            isVolume = true,
            trend = strength.exercise.trend!!.copy(unclear = true, slopePerWeek = 0.4),
        )
        val volumeUnclearChart = ExerciseProgressionChartModel.fromReport(
            strength.copy(exercise = unclearExercise),
        )
        assertTrue(volumeUnclearChart.isVolume)
        assertEquals("SESSION VOLUME · KG", volumeUnclearChart.metricHeading)
        assertEquals("No clear slope yet (IQR spans 0)", volumeUnclearChart.trendSlopeHeader)
    }

    @Test
    fun muscleFreshnessResolverClassifiesThresholdsRecencyAndNeverInventsUnmappedAnatomy() {
        val strength = CoreTrainingReports.parseStrength(fixture("strength"))!!
        // bench-0 was at 1793005200 (2026-10-26). Check 1 day later on 2026-10-27 (1793091600):
        val nowTs = 1793091600L
        val snapshot = CoreTraining.Snapshot(
            exercises = listOf(CoreTraining.Exercise("bench", "Bench press", "chest")),
            routines = emptyList(),
            week = emptyList(),
            sessions = listOf(
                CoreTraining.Session("bench-0", "Push day", 1793005200L, 3600.0, 1, 640.0, 1, emptyList()),
            ),
            hasDraft = false,
            activity = emptyList(),
            muscles = CoreTraining.MuscleAnalytics(
                balance = emptyList(),
                balanceCoverage = CoreTraining.Coverage(1, 1, 1),
                personalBaseline = false,
                fatigue = listOf(
                    CoreTraining.Fatigue(
                        muscleId = "chest",
                        relative = 0.73,
                        tauHours = 72.0,
                        personal = true,
                        evidence = listOf(CoreTraining.Evidence("Bench press", "bench-0")),
                    ),
                    CoreTraining.Fatigue(
                        muscleId = "triceps",
                        relative = 0.34,
                        tauHours = 72.0,
                        personal = false,
                        evidence = listOf(CoreTraining.Evidence("Bench press", "bench-0")),
                    ),
                    CoreTraining.Fatigue(
                        muscleId = "lats",
                        relative = 0.12,
                        tauHours = 72.0,
                        personal = false,
                        evidence = emptyList(),
                    ),
                ),
                fatigueCoverage = CoreTraining.Coverage(1, 1, 1),
                strength = emptyList(),
                strengthCoverage = CoreTraining.Coverage(1, 1, 1),
            ),
            weeklyTonnes = listOf(0.64),
            fourWeekChange = 12,
        )

        val resolved = MuscleFreshnessResolver.resolve(
            strengthReport = strength,
            snapshot = snapshot,
            nowEpochSec = nowTs,
            zone = ZoneOffset.UTC,
        )
        // Only trained muscles (chest, triceps, lats) appear — untrained calves/shins/neck are NOT invented!
        assertEquals(setOf("chest", "triceps", "lats"), resolved.items.map { it.muscleId }.toSet())

        val chest = resolved.items.first { it.muscleId == "chest" }
        assertEquals(MuscleFreshnessState.RECOVERING, chest.state)
        assertEquals("1d ago", chest.recencyLabel)
        assertTrue(chest.personalTau)

        val triceps = resolved.items.first { it.muscleId == "triceps" }
        assertEquals(MuscleFreshnessState.SETTLING, triceps.state)
        assertEquals("1d ago", triceps.recencyLabel)

        val lats = resolved.items.first { it.muscleId == "lats" }
        assertEquals(MuscleFreshnessState.FRESH, lats.state)

        // Unmapped sets surface honestly without inventing muscle chips
        val unmappedStrength = strength.copy(
            muscles = strength.muscles.map { it.copy(primarySets = 0, secondarySets = 0, stimulus = 0.0, fatigue = null) },
            unattributedSets = 6,
        )
        val unmappedResolved = MuscleFreshnessResolver.resolve(
            strengthReport = unmappedStrength,
            snapshot = null,
            nowEpochSec = nowTs,
            zone = ZoneOffset.UTC,
        )
        assertTrue("Zero mapped anatomy must emit zero muscle items", unmappedResolved.items.isEmpty())
        assertEquals(6, unmappedResolved.unattributedSets)
    }

    @Test
    fun unilateralTimedTranscriptsAssistedExclusionAndActivityPrCounterBehaveHonesty() {
        val nativeDetail = CoreTrainingSession.parse(fixture("session-native"))!!
        val allSets = nativeDetail.groups.flatten().flatMap { it.sets }
        val seg0 = StrengthSessionHighlightResolver.formatSetSegment(allSets[0])
        val seg1 = StrengthSessionHighlightResolver.formatSetSegment(allSets[1])
        assertTrue("Unilateral L/R formatted cleanly: ${seg0.text}", seg0.text.contains("10/12 L/R"))
        assertTrue("Timed/distance set formatted cleanly: ${seg1.text}", seg1.text.contains("75s"))

        // Assisted bodyweight exercise never triggers heaviest/e1RM PRs
        val strengthReport = CoreTrainingReports.parseStrength(fixture("strength"))!!
        val assistedDetail = CoreTrainingSession.parse(fixture("session-strength"))!!.let { d ->
            val assistedEx = d.groups[0][0].copy(kind = "assistedBodyweight")
            d.copy(groups = listOf(listOf(assistedEx)))
        }
        val assistedLedger = StrengthSessionHighlightResolver.compute(
            detail = assistedDetail,
            strengthReport = strengthReport.copy(recentSessions = strengthReport.recentSessions.filter { it.id != "bench-0" }),
            zone = ZoneOffset.UTC,
        )
        assertTrue("Assisted movements must not emit heaviest/e1RM PRs", assistedLedger.earnedPrs.isEmpty())

        // Workout PR counter requires >= 1 earlier session
        val bench0Workout = WorkoutRow(
            deviceId = "my-whoop",
            startTs = 1793005200L,
            endTs = 1793008800L,
            sport = "Strength Training",
            source = "lifting",
        )
        assertEquals(1, StrengthSessionHighlightResolver.countEarnedRecordsForWorkout(bench0Workout, strengthReport))

        val earliestWorkout = WorkoutRow(
            deviceId = "my-whoop",
            startTs = 1790586000L,
            endTs = 1790589600L,
            sport = "Strength Training",
            source = "lifting",
        )
        assertEquals(0, StrengthSessionHighlightResolver.countEarnedRecordsForWorkout(earliestWorkout, strengthReport))
    }

    @Test
    fun r2_h1_foldsSubMusclesToHevyGroupsNormalizesRawStimulusAndResolvesSessionTitleEvidence() {
        val baseStrength = CoreTrainingReports.parseStrength(fixture("strength"))!!
        // Session "Push day" at 1793005200 (2026-10-26); evaluate 1 day later at 1793091600 (2026-10-27)
        val nowTs = 1793091600L
        val multiSetShouldersStrength = baseStrength.copy(
            sessions = 1,
            muscles = baseStrength.muscles.map { m ->
                when (m.id) {
                    "shoulders" -> m.copy(primarySets = 6, secondarySets = 0, stimulus = 4.1, usualStimulus = 4.1, fatigue = 2.8)
                    "chest" -> m.copy(primarySets = 0, secondarySets = 0, stimulus = 0.0, fatigue = null)
                    "triceps" -> m.copy(primarySets = 0, secondarySets = 2, stimulus = 0.68, usualStimulus = 0.68, fatigue = 0.50)
                    else -> m.copy(primarySets = 0, secondarySets = 0, stimulus = 0.0, fatigue = null)
                }
            },
            recentSessions = listOf(
                CoreTrainingReports.LoggedSession(
                    id = "ohp-session-1",
                    title = "Push day",
                    startTs = 1793005200L,
                    durationS = 3600.0,
                    source = "noop_native",
                    exercises = listOf(
                        CoreTrainingReports.LoggedExercise(
                            title = "Overhead Press",
                            sets = List(6) {
                                CoreTrainingReports.LoggedSet("normal", true, 60.0, 8, 8.0, null, null)
                            },
                        ),
                    ),
                ),
            ),
        )

        // CoreTraining.swift serializes TrainingMuscleCatalog sub-IDs ("front_delts", "side_delts", "tibialis")
        // AND serializes Evidence.session as sessionTitle ("Push day"), NOT sessionId ("ohp-session-1")!
        val snapshotWithSubMuscles = CoreTraining.Snapshot(
            exercises = emptyList(),
            routines = emptyList(),
            week = emptyList(),
            sessions = listOf(
                CoreTraining.Session("ohp-session-1", "Push day", 1793005200L, 3600.0, 6, 2880.0, 1, emptyList()),
            ),
            hasDraft = false,
            activity = emptyList(),
            muscles = CoreTraining.MuscleAnalytics(
                balance = emptyList(),
                balanceCoverage = CoreTraining.Coverage(6, 6, 6),
                personalBaseline = true,
                fatigue = listOf(
                    CoreTraining.Fatigue(
                        muscleId = "front_delts",
                        relative = 0.68,
                        tauHours = 72.0,
                        personal = true,
                        evidence = listOf(CoreTraining.Evidence(exercise = "Overhead Press", session = "Push day")),
                    ),
                    CoreTraining.Fatigue(
                        muscleId = "side_delts",
                        relative = 0.41,
                        tauHours = 72.0,
                        personal = false,
                        evidence = listOf(CoreTraining.Evidence(exercise = "Overhead Press", session = "Push day")),
                    ),
                    CoreTraining.Fatigue(
                        muscleId = "triceps",
                        relative = 0.60,
                        tauHours = 72.0,
                        personal = false,
                        evidence = emptyList(), // Missing evidence must not say "Fresh" while RECOVERING!
                    ),
                ),
                fatigueCoverage = CoreTraining.Coverage(6, 6, 6),
                strength = emptyList(),
                strengthCoverage = CoreTraining.Coverage(6, 6, 6),
            ),
        )

        val resolved = MuscleFreshnessResolver.resolve(
            strengthReport = multiSetShouldersStrength,
            snapshot = snapshotWithSubMuscles,
            nowEpochSec = nowTs,
            zone = ZoneOffset.UTC,
        )
        // Sub-muscles ("front_delts", "side_delts") must fold cleanly into "shoulders" (valid HevyMuscleGroup ID)
        assertEquals(setOf("shoulders", "triceps"), resolved.items.map { it.muscleId }.toSet())
        val shoulders = resolved.items.first { it.muscleId == "shoulders" }
        assertEquals(6, shoulders.weeklySets)
        assertEquals(MuscleFreshnessState.RECOVERING, shoulders.state)
        assertEquals(0.68, shoulders.fatigue, 1e-6)
        assertTrue(shoulders.personalTau)
        assertEquals("1d ago", shoulders.recencyLabel)

        val triceps = resolved.items.first { it.muscleId == "triceps" }
        assertEquals(MuscleFreshnessState.RECOVERING, triceps.state)
        assertFalse("Recovering muscle without timestamp must never claim Fresh recency", triceps.recencyLabel == "Fresh")

        // When snapshot == null, raw 6-set residual stimulus 5 days later (0.77 out of 4.1 session stimulus = 0.19)
        // must normalize to ~0.19 (FRESH), NOT lock at 0.77 >= 0.55 (RECOVERING)!
        val fiveDaysLaterStrength = multiSetShouldersStrength.copy(
            muscles = multiSetShouldersStrength.muscles.map { m ->
                if (m.id == "shoulders") m.copy(fatigue = 0.77) else m.copy(primarySets = 0, secondarySets = 0, stimulus = 0.0, fatigue = null)
            },
        )
        val normalizedNoSnap = MuscleFreshnessResolver.resolve(
            strengthReport = fiveDaysLaterStrength,
            snapshot = null,
            nowEpochSec = 1793005200L + 5 * 86_400L,
            zone = ZoneOffset.UTC,
        )
        val normShoulders = normalizedNoSnap.items.single()
        assertEquals("shoulders", normShoulders.muscleId)
        assertEquals(MuscleFreshnessState.FRESH, normShoulders.state)
        assertTrue("Expected normalized fatigue < 0.25, got ${normShoulders.fatigue}", normShoulders.fatigue < 0.25)
    }

    @Test
    fun r2_m3_and_m2_highDpiScrubHitTestingAndFutureTimestampFilter() {
        // M-3: On a 3.5x high-DPI phone (width = 1080px, 36.dp = 126px, actual plotW = 954px),
        // tapping directly on the rightmost dot (touchX = 954px) must select index 4 (xFraction = 1.0f),
        // NOT index 3 (xFraction = 0.90f) as raw 36px gutter math would!
        val densePoints = listOf(
            ExerciseProgressionChartModel.ProgressionPoint(0.00f, 80.0, "2026-09-01", 100L),
            ExerciseProgressionChartModel.ProgressionPoint(0.50f, 85.0, "2026-09-15", 200L),
            ExerciseProgressionChartModel.ProgressionPoint(0.80f, 90.0, "2026-10-01", 300L),
            ExerciseProgressionChartModel.ProgressionPoint(0.90f, 92.5, "2026-10-15", 400L),
            ExerciseProgressionChartModel.ProgressionPoint(1.00f, 95.0, "2026-10-25", 500L),
        )
        val density = 3.5f
        val rightGutterPx = 36f * density // 126f
        val hitRightmost = ExerciseProgressionChartModel.resolveNearestPointIndex(
            points = densePoints,
            touchXPx = 1080f - rightGutterPx, // 954f = exact x of rightmost session dot
            widthPx = 1080f,
            rightGutterPx = rightGutterPx,
        )
        assertEquals(4, hitRightmost)

        // M-2: Sessions logged AFTER nowEpochSec must never leak into recency as "Today"
        val strength = CoreTrainingReports.parseStrength(fixture("strength"))!!
        // Evaluate at bench-1 + 2 days (1792400400 + 2*86400 = 1792573200), BEFORE bench-0 (1793005200)
        val pastEvalSec = 1792400400L + 2 * 86_400L
        val snapshotWithFuture = CoreTraining.Snapshot(
            exercises = listOf(CoreTraining.Exercise("bench", "Bench press", "chest")),
            routines = emptyList(),
            week = emptyList(),
            sessions = listOf(
                CoreTraining.Session("bench-0", "Push day", 1793005200L, 3600.0, 1, 640.0, 1, emptyList()),
                CoreTraining.Session("bench-1", "Push day", 1792400400L, 3600.0, 1, 624.0, 1, emptyList()),
            ),
            hasDraft = false,
            activity = emptyList(),
            muscles = CoreTraining.MuscleAnalytics(
                balance = emptyList(),
                balanceCoverage = CoreTraining.Coverage(1, 1, 1),
                personalBaseline = false,
                fatigue = emptyList(),
                fatigueCoverage = CoreTraining.Coverage(1, 1, 1),
                strength = emptyList(),
                strengthCoverage = CoreTraining.Coverage(1, 1, 1),
            ),
        )
        val pastResolved = MuscleFreshnessResolver.resolve(
            strengthReport = strength,
            snapshot = snapshotWithFuture,
            nowEpochSec = pastEvalSec,
            zone = ZoneOffset.UTC,
        )
        val pastChest = pastResolved.items.first { it.muscleId == "chest" }
        assertEquals("2d ago", pastChest.recencyLabel)
    }
}
