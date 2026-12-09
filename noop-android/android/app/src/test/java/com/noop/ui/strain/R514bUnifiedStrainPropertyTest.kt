package com.noop.ui.strain

import android.content.Context
import com.noop.analytics.EffortScore
import com.noop.core.CoreMath
import com.noop.prefs.ProfileStore
import com.noop.ui.GooseLogic
import com.noop.ui.StrainTargetBand
import com.noop.ui.goose.EpochWindow
import com.noop.ui.goose.TimedDatum
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File
import java.util.Random

/**
 * R5-14b: the Android half of the unification proof. `NoopCoreCheck` runs the same 1,000 fixed-seed days through the
 * core doors (`math.hrMax`, `math.strain`, `read.dayEffort`'s curve); here every screen's reading of those answers must
 * agree with the day's Strain and the core's HRmax to the printed decimal. Synthetic only.
 */
@RunWith(RobolectricTestRunner::class)
class R514bUnifiedStrainPropertyTest {
    private fun ctx(): Context = RuntimeEnvironment.getApplication()

    @Before
    fun resetPrefs() {
        ctx().getSharedPreferences(ProfileStore.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
    }

    /** 1,000 days of core prefix scores (refused zeros, tail dips, values above the stored day) and stored days. */
    @Test
    fun chronographEndsOnTheDayStrainAndNeverFallsOrPassesIt() {
        val rng = Random(0x5214B)
        repeat(1000) { i ->
            val length = longArrayOf(82_800L, 86_400L, 90_000L)[i % 3]
            val start = 1_741_496_400L + i * 100_000L
            val window = EpochWindow(start, start + length)
            val curve = ((300L until length step 300L) + length).map { t ->
                (start + t) to when (rng.nextInt(10)) {
                    0 -> 0.0
                    else -> (rng.nextInt(9_999) / 100.0)
                }
            }
            val hr = if (i % 25 == 0) emptyList() else (0 until 2 + rng.nextInt(398)).map {
                TimedDatum(start + rng.nextInt(length.toInt()), 40.0 + rng.nextInt(160))
            }
            // The screen's day score: the stored row when there is one (0.0 days included), else the core's day.
            val stored = when (i % 4) {
                0 -> null
                1 -> 0.0
                else -> rng.nextInt(9_999) / 100.0
            }
            val dayStrain = GooseLogic.effortToWhoopStrain(resolveDayEffort(stored, curve.last().second))
            val model = computeCumulativeStrainChronograph(
                curve, hr, window, emptyList(), StrainTargetBand(10.0, 14.0, ""), dayStrain,
            )
            assertEquals(dayStrain, model.finalStrain21)
            if (hr.size < 2) {
                assertTrue("day $i draws no curve without heart rate", model.points.isEmpty())
                return@repeat
            }
            assertEquals("day $i one point per core point", curve.size, model.points.size)
            assertEquals("day $i ends on the day's Strain", dayStrain!!, model.points.last().strain21, 0.0)
            assertEquals(GooseLogic.formatStrainFromEffort(resolveDayEffort(stored, curve.last().second)),
                         GooseLogic.formatStrain(model.points.last().strain21))
            model.points.zipWithNext().forEach { (a, b) -> assertTrue("day $i never falls", b.strain21 >= a.strain21) }
            assertTrue("day $i never passes the day", model.points.all { it.strain21 <= dayStrain })
        }
    }

    /** 1,000 profiles: every surface reads the one resolved HRmax (Settings, Training Load, live and summary zones). */
    @Test
    fun everySurfaceReadsTheOneResolvedHrMax() {
        val rng = Random(0x5214C)
        val profile = ProfileStore.from(ctx())
        repeat(1000) { i ->
            profile.setAge(13 + rng.nextInt(88))
            profile.hrMaxOverride = if (i % 2 == 0) 0 else 120 + rng.nextInt(111)
            val resolved = CoreMath.hrMax(profile.hrMaxOverride, profile.age)
            val expected = if (profile.hrMaxOverride > 0) CoreMath.HrMax(profile.hrMaxOverride, "override")
            else CoreMath.HrMax(Math.round(192.0 - 0.007 * profile.age * profile.age).toInt(), "gellish")
            assertEquals(expected, resolved)
            assertEquals(resolved, profile.hrMaxResolved)                                    // SettingsProfile
            assertEquals(resolved.bpm, profile.hrMax)                                         // StrainDayData, LiveWorkoutScreen
            val live = GooseWorkoutHrMath.zoneModelFor(null, profile.hrMax, 55.0)             // LiveWorkoutScreen
            val summary = GooseWorkoutHrMath.zoneModelFor(effort(resolved), profile.hrMax, 55.0) // WorkoutHrMath
            assertEquals(resolved.bpm.toDouble(), live.maxHr, 0.0)
            assertEquals(live.maxHr, summary.maxHr, 0.0)
            assertEquals(live.scheme, summary.scheme)
            assertEquals(GooseWorkoutHrMath.zoneBands(live), GooseWorkoutHrMath.zoneBands(summary))
        }
        // The Swift goldens (`MaxHeartRate.gellish`) and the no-age default.
        assertEquals(CoreMath.HrMax(186, "gellish"), CoreMath.hrMax(0, 30))
        assertEquals(CoreMath.HrMax(185, "gellish"), CoreMath.hrMax(0, 31))
        assertEquals(CoreMath.HrMax(190, "default"), CoreMath.hrMax(0, 0))
    }

    /**
     * A1/B2: `hrMax` is a memory read. It serves the core's last answer for this setting and age (here set by hand, as
     * `refreshHrMax` sets it off main), and the rule without the measured level for any other setting or age.
     */
    @Test
    fun hrMaxReadsTheCachedCoreAnswerOnlyForItsSettingAndAge() {
        val profile = ProfileStore.from(ctx())
        profile.setAge(35)
        profile.hrMaxOverride = 0
        try {
            ProfileStore.resolvedHrMax.value = (0 to 35) to CoreMath.HrMax(197, "measured")
            assertEquals(CoreMath.HrMax(197, "measured"), profile.hrMaxResolved)
            assertEquals(197, profile.hrMax)
            profile.setAge(36)
            assertEquals(CoreMath.HrMax(183, "gellish"), profile.hrMaxResolved)   // 192 - 0.007 x 36^2 = 182.9
            profile.hrMaxOverride = 190
            assertEquals(CoreMath.HrMax(190, "override"), profile.hrMaxResolved)
            assertEquals(CoreMath.HrMax(190, "override"), profile.refreshHrMax())
            assertEquals((190 to 36) to CoreMath.HrMax(190, "override"), ProfileStore.resolvedHrMax.value)
        } finally {
            ProfileStore.resolvedHrMax.value = null   // process-wide: never leak into sibling tests
        }
    }

    /** D31 B3-R3: an older refresh of the same setting and age that finishes late never overwrites a newer one. */
    @Test
    fun anOlderSameKeyRefreshFinishingLateNeverOverwritesANewerOne() {
        val profile = ProfileStore.from(ctx())
        profile.setAge(35)
        profile.hrMaxOverride = 0
        val key = 0 to 35
        try {
            val older = ProfileStore.nextHrMaxRequest()
            val newer = ProfileStore.nextHrMaxRequest()
            profile.publishHrMax(newer, key, CoreMath.HrMax(197, "measured"))
            profile.publishHrMax(older, key, CoreMath.HrMax(183, "gellish"))
            assertEquals(key to CoreMath.HrMax(197, "measured"), ProfileStore.resolvedHrMax.value)
            // A later request still writes.
            profile.publishHrMax(ProfileStore.nextHrMaxRequest(), key, CoreMath.HrMax(198, "measured"))
            assertEquals(key to CoreMath.HrMax(198, "measured"), ProfileStore.resolvedHrMax.value)
        } finally {
            ProfileStore.resolvedHrMax.value = null
        }
    }

    /** D5: a workout span counts its start second and not its end second, as Swift's `Range<Int>` does. */
    @Test
    fun workoutSpansAreHalfOpenLikeSwift() {
        val samples = (0L until 600L).map { com.noop.data.HrSample("synthetic", it, 108) } // 40 % HRR
        val r = EffortScore.score(samples, maxHR = 180.0, restingHR = 60.0,
                                  lowIntensity = EffortScore.LowIntensity.CountedIn(listOf(120L until 300L)))
        assertEquals(600 - 180, r.uncountedLowIntensity)
    }

    /** No surface keeps a Kotlin HRmax or curve of its own. */
    @Test
    fun noSurfaceKeepsItsOwnHrMaxOrCurveMath() {
        val main = listOf("src/main/java/com/noop", "app/src/main/java/com/noop", "android/app/src/main/java/com/noop")
            .map(::File).first { it.isDirectory }
        for (rel in listOf("ui/device/SettingsProfile.kt", "ui/strain/StrainDayData.kt", "ui/strain/LiveWorkoutScreen.kt",
                           "ui/strain/WorkoutHrMath.kt", "ui/strain/StrainDayCurve.kt", "prefs/ProfileStore.kt")) {
            val src = File(main, rel).readText()
            for (gone in listOf("tanakaHRmax", "inferHrMax", "hrMaxAuto", "observedPeakHrBpm", "effortWeight(", "coerceIn(130, 220)")) {
                assertFalse("$rel must not compute its own $gone", src.contains(gone))
            }
        }
    }

    private fun effort(r: CoreMath.HrMax) = EffortScore.score(emptyList(), maxHR = r.bpm.toDouble(), maxHRSource = r.source,
                                                              restingHR = 55.0)
}
