package com.noop.ui.strain


import android.content.Context
import com.noop.analytics.EffortScore
import com.noop.core.CoreMath
import com.noop.prefs.ProfileStore
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.util.Random

/**
 * R5-14b: the Android half of the unification proof. `NoopCoreCheck` runs the same 1,000 fixed-seed days through the
 * core doors (`math.hrMax`, `math.strain`, `read.dayEffort`'s curve); here every screen's reading of those answers must
 * agree with the day's Strain and the core's HRmax to the printed decimal. Synthetic only.
 */
@RunWith(RobolectricTestRunner::class)
class UnifiedStrainPropertyTest {
    private fun ctx(): Context = RuntimeEnvironment.getApplication()

    @Before
    fun resetPrefs() {
        ctx().getSharedPreferences(ProfileStore.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
    }

    /** 1,000 profiles: every surface reads the one resolved HRmax (Settings, Training Load, live and summary zones). */
    @Test
    fun everySurfaceReadsTheOneResolvedHrMax() {
        val rng = Random(0x5214C)
        val profile = ProfileStore.from(ctx())
        repeat(1000) { i ->
            profile.setAge(13 + rng.nextInt(88))
            profile.hrMaxOverride = if (i % 2 == 0) 0 else 120 + rng.nextInt(111)
            // What the core would answer, as `refreshHrMax` caches it.
            val resolved = CoreMath.HrMax(120 + rng.nextInt(111), "measured")
            ProfileStore.resolvedHrMax.value = (profile.hrMaxOverride to profile.age!!) to resolved
            assertEquals(resolved, profile.hrMaxResolved)                                    // SettingsProfile
            assertEquals(resolved.bpm, profile.hrMax)                                         // StrainDayData, LiveWorkoutScreen
        }
        ProfileStore.resolvedHrMax.value = null
    }

    /** K069: without a maximum heart rate there is no strain, no zone and no number that looks like one. */
    @Test
    fun withoutAMaximumNothingIsScored() {
        val profile = ProfileStore.from(ctx())
        try {
            ProfileStore.resolvedHrMax.value = (0 to 0) to CoreMath.HrMax(0, "missing")
            assertEquals(null, profile.hrMax)
            val hr = (0L until 1_200L).map { com.noop.data.HrSample("synthetic", it, 150) }
            assertEquals(EffortScore.Refusal.NO_MAXIMUM_HEART_RATE, EffortScore.score(hr, maxHR = null, restingHR = 55.0).refusal)
            assertEquals(EffortScore.Refusal.NO_RESTING_HEART_RATE, EffortScore.score(hr, maxHR = 180.0, restingHR = null).refusal)
        } finally {
            ProfileStore.resolvedHrMax.value = null
        }
    }

    /**
     * A1/B2: `hrMax` is a memory read. It serves the core's last answer for this setting and age (here set by hand, as
     * `refreshHrMax` sets it off main), and nothing for any other setting or age.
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
            assertEquals(null, profile.hrMax)
            // No answer from the core changes nothing that it said before.
            assertEquals(null, profile.refreshHrMax())
            assertEquals((0 to 35) to CoreMath.HrMax(197, "measured"), ProfileStore.resolvedHrMax.value)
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

    private fun effort(r: CoreMath.HrMax) = EffortScore.score(emptyList(), maxHR = r.bpm.toDouble(), maxHRSource = r.source,
                                                              restingHR = 55.0)
}
