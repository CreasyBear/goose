package com.noop.ui.today

import android.app.Application
import com.noop.domain.GooseLogic
import com.noop.ui.journal.strainWeekWorkoutStrain
import com.noop.ui.strain.peakWorkoutEffort
import com.noop.ui.strain.workoutHistory
import com.noop.ui.trends.GooseMetricKey
import com.noop.ui.trends.GooseMetricSeriesLoader
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Sample workouts store their strain as the 0–100 Effort `WorkoutRow.strain` holds, so every workout surface converts
 * it back once and reads the seed's own 0–21 value. The anchor's session seed is 12.6 × 0.82 = 10.332 ("10.3").
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SampleWorkoutStrainScaleTest {
    private val anchor = LocalDate.of(2026, 12, 15)
    private val zone = ZoneId.of("UTC")
    private val fixture by lazy { buildSampleFixture(anchor, zone) }
    private val record by lazy { requireNotNull(fixture.dayFor(anchor)) }
    private val workout by lazy { record.workouts.single() }
    private val seed by lazy { (record.effort * 0.82).coerceIn(6.5, 16.2) }

    @Test
    fun theSessionIsStoredAsEffort() {
        assertEquals(10.332, seed, 1e-9)
        assertEquals(GooseLogic.whoopStrainToStoredEffort(seed), workout.strain!!, 1e-9)
        assertEquals(49.2, workout.strain!!, 1e-9)
    }

    @Test
    fun workoutDetailTodaysRowsTheDayClockAndTheStrainDayReadTheSeed() {
        // Workout Detail, Today's activity rows, the Day Clock and the Strain day's session line all print
        // GooseLogic.formatSessionStrain.
        assertEquals(seed, GooseLogic.resolveSessionStrain21(workout)!!, 1e-9)
        assertEquals("10.3", GooseLogic.formatSessionStrain(workout))
        // The Strain day's peak-session stat (StrainDayData: formatStrainFromEffort(peakWorkoutEffort(...))).
        assertEquals("10.3", GooseLogic.formatStrainFromEffort(peakWorkoutEffort(record.workouts)))
    }

    @Test
    fun theStrainWeekReadsTheSeed() {
        assertEquals("10.3", strainWeekWorkoutStrain(workout))
    }

    @Test
    fun trendsPeakStrainReadsTheSeedInSampleAsLiveDoes() {
        val sample = GooseMetricSeriesLoader.sampleMetricPoints(fixture, GooseMetricKey.PeakStrain, anchor, anchor).single()
        assertEquals(seed, sample.value, 1e-9)
        // The live path (workoutHistory over the stored rows) gives the same number for the same rows.
        val iso = anchor.toString()
        val live = workoutHistory(GooseMetricKey.PeakStrain, record.workouts, emptyList(), iso, iso, zone).single()
        assertEquals(sample.value, live.value, 1e-9)
    }
}
