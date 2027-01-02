package com.noop.ui.today

import android.app.Application
import androidx.compose.runtime.saveable.SaverScope
import com.noop.analytics.BaselineState
import com.noop.analytics.BaselineStatus
import com.noop.core.CoreHeartZones
import com.noop.core.CoreRead
import com.noop.core.CoreWorkoutEffort
import com.noop.data.WorkoutRow
import com.noop.ui.presenter.CaptureMode
import com.noop.ui.presenter.GooseModal
import com.noop.ui.presenter.GooseRouter
import com.noop.ui.presenter.workoutHistoryTarget
import com.noop.ui.recovery.VitalDeviationSignals
import com.noop.ui.strain.ActivityEntry
import com.noop.ui.strain.GooseSession
import com.noop.ui.strain.WorkoutRead
import com.noop.ui.strain.heartRateCaption
import com.noop.ui.strain.zoneRows
import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import com.noop.domain.GooseLogic
import com.noop.ui.strain.StrainDay
import com.noop.ui.trends.GooseMetricKey
import com.noop.biohack.format.GooseFormatter
import com.noop.ui.designsystem.components.GooseDayLineReading
import com.noop.ui.designsystem.components.GooseShown
import com.noop.ui.trends.GooseMetricSeriesLoader
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Sample mode stores its strain seed on the scale the app stores (the 0 to 100 Effort), so every screen that reads the
 * sample through its stored fields converts it back to the same 0 to 21 strain: the anchor day is `12.6` everywhere.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SampleStrainScaleTest {
    private val anchor = LocalDate.of(2026, 12, 15)
    private val fixture by lazy { buildSampleFixture(anchor, ZoneId.of("UTC")) }
    private val record by lazy { requireNotNull(fixture.dayFor(anchor)) }

    @Test
    fun theAnchorSeedIsTwelvePointSixOnTheStrainScale() {
        assertEquals(12.6, record.effort, 1e-9)
    }

    @Test
    fun theSampleDayStoresItsStrainAsTheZeroToOneHundredEffort() {
        assertEquals("the stored DailyMetric holds Effort", 60.0, record.toDailyMetric().strain!!, 1e-6)
        assertEquals("the sample's core day holds Effort", 60.0, record.toCoreDay().effort!!, 1e-6)
    }

    @Test
    fun todaysStrainRowReadsTwelvePointSixOnTheSampleAnchor() {
        val day = record.toCoreDay()
        val golden = TodayTestDay.golden("00_zero_compounds")
        val strain = TodayMetrics.rows(TodayGolden.facts(golden, TodayGolden.snapshot(golden).copy(day = day))).single { it.kind == TodayMetricKind.Strain }
        assertEquals(GooseShown.Value(GooseFormatter.strain(12.6)), strain.shown)
        assertEquals("12.6", (strain.shown as GooseShown.Value).readout.text)
        assertEquals(12.6, strain.track.marker!!, 1e-9)
    }

    @Test
    fun theStrainDayAndTheTwinConvertTheSampleCoreDayToTwelvePointSix() {
        // The Strain day prints `StrainDay.strain`; the twin takes `effortToWhoopStrain(day.effort)`. Both read the same stored Effort the sample now writes.
        val stored = record.toCoreDay().effort
        assertEquals("12.6", GooseFormatter.strain(StrainDay(anchor, row = record.toCoreDay()).strain!!).text)
        assertEquals(12.6, GooseLogic.effortToWhoopStrain(stored)!!, 1e-9)
        assertEquals("12.6", GooseLogic.formatStrainFromEffort(record.toDailyMetric().strain))
    }

    @Test
    fun trendsKeepsReadingTheSampleSeedOnTheStrainScale() {
        val point = GooseMetricSeriesLoader.sampleMetricPoints(fixture, GooseMetricKey.Strain, anchor, anchor).single()
        assertEquals("12.6", GooseMetricKey.Strain.formatValue(point.value))
    }

    private val perth = ZoneId.of("Australia/Perth")
    private val start = LocalDate.of(2026, 12, 19).atTime(17, 0).atZone(perth).toEpochSecond()

    @Test
    fun cyclingSavedPeakDoesNotRequireReadingsForAnAverage() {
        val sunday = LocalDate.of(2026, 12, 13).atTime(17, 0).atZone(perth).toEpochSecond()
        val row = WorkoutRow("my-whoop", sunday, sunday + 3600, "Cycling", "whoop", maxHr = 164)
        val heart = CoreRead.parseWorkoutHeartRate(
            JSONObject().put("percent", 0).put("percentNeeded", 70).put("missing", "no_readings").put("peakBpm", 164),
        )
        val saved = WorkoutRead(GooseSession(row, null), heart)
        assertFalse(saved.hasReadings)
        assertEquals("Peak 164 bpm", saved.heartRateCaption(perth))
        assertEquals("No readings on this phone to calculate an average heart rate.", saved.heartRateNote)
        assertEquals("No heart rate readings on this phone for this session.", saved.noReadingsNote)

        val empty = saved.copy(session = GooseSession(row.copy(maxHr = null), null), heartRate = heart.copy(peakBpm = null))
        assertNull(empty.heartRateCaption(perth))
        assertEquals("No heart rate readings on this phone for this session.", empty.heartRateNote)
        val partial = saved.copy(heartRate = heart.copy(percent = 60, missing = "too_little_of_the_session"))
        assertEquals("Peak 164 bpm", partial.heartRateCaption(perth))
        assertEquals("Heart rate covers 60% of the minutes. An average needs 70%.", partial.heartRateNote)
        assertNull(partial.noReadingsNote)
        val longRide = saved.copy(
            session = GooseSession(row.copy(endTs = sunday + 7200), null),
            beats = listOf(GooseDayLineReading(sunday, 130.0)),
        )
        assertNull(longRide.noReadingsNote)
        assertEquals("Not enough readings to calculate an average heart rate.", longRide.heartRateNote)
    }

    @Test
    fun cyclingCaptionUsesCoreCoverageAndPeakTimeWithoutInferringFromTheChart() {
        val row = WorkoutRow("my-whoop", start, start + 2400, "Cycling", "whoop", durationS = 2400.0)
        val wire = JSONObject().put("percent", 100).put("percentNeeded", 70)
            .put("peakBpm", 162).put("peakAt", start + 1860).put("averageBpm", 137).put("averageSource", "measured")
        val heart = CoreRead.parseWorkoutHeartRate(wire)
        assertEquals(CoreRead.WorkoutAverageSource.Measured, heart.averageSource)
        val ride = WorkoutRead(GooseSession(row, null), heart)
        assertNull(ride.heartRateNote)
        assertEquals("Peak 162 bpm at 17:31, average 137 bpm", ride.heartRateCaption(perth))
        val sparse = JSONObject().put("percent", 60).put("percentNeeded", 70).put("missing", "too_little_of_the_session")
        assertNull(ride.copy(heartRate = CoreRead.parseWorkoutHeartRate(sparse)).heartRateCaption(perth))
        val imported = CoreRead.parseWorkoutHeartRate(sparse.put("missing", JSONObject.NULL).put("averageBpm", 145).put("averageSource", "stored"))
        assertEquals("Average 145 bpm", ride.copy(heartRate = imported).heartRateCaption(perth))
        val stored = ride.copy(heartRate = imported.copy(percent = 0, peakBpm = 162))
        assertFalse(stored.hasReadings)
        assertNull(stored.heartRateNote)
        assertEquals("Peak 162 bpm, average 145 bpm", stored.heartRateCaption(perth))
        assertEquals("Peak 162 bpm, average 137 bpm", ride.copy(heartRate = heart.copy(peakAt = row.endTs)).heartRateCaption(perth))
    }

    @Test
    fun cyclingPrefersMatchingMeasuredSecondsAndKeepsMissingImportZonesUnknown() {
        val bands = listOf(122 to 135, 136 to 149, 150 to 162, 163 to 176, 177 to 190).mapIndexed { i, (first, last) ->
            CoreHeartZones.Zone(i + 1, first.toDouble(), last + 1.0, 0.5 + i / 10.0, 0.6 + i / 10.0, first, last)
        }
        val zones = CoreHeartZones.Zones(bands, restingHr = 54.0, maxHr = 190.0)
        val score = CoreWorkoutEffort.parseEffortResult(
            JSONObject("""{"zoneScheme":"hrr50","hrMax":190,"restingHR":54,"creditedSeconds":2400,"zoneSeconds":[480,420,900,600,0,0]}"""),
        )
        val row = WorkoutRow("my-whoop", start, start + 2700, "Cycling", "whoop", durationS = 2400.0, zonesJSON = """{"z4":22.5,"z5":0}""")
        val ride = GooseSession(row, null)
        val measured = ride.zoneRows(score, zones)
        assertEquals(listOf(0L, 0L, 600L, 900L, 420L, 480L), measured.map { it.seconds })
        assertEquals("163 to 176 bpm", measured.single { it.number == 4 }.beats)
        val imported = ride.zoneRows(null, zones)
        assertEquals(listOf(5, 4, 0), imported.map { it.number })
        assertEquals(listOf(0L, 540L, 1860L), imported.map { it.seconds })
        assertEquals("As the other app counted it", imported.single { it.number == 4 }.beats)
        assertEquals(imported, ride.zoneRows(score, zones.copy(restingHr = 60.0)))
        assertEquals(imported, ride.zoneRows(score.copy(creditedSeconds = 2300), zones))
        assertEquals(imported, ride.zoneRows(score.copy(zoneScheme = "hrr40"), zones))
        assertEquals(emptyList<Any>(), GooseSession(row.copy(source = "manual"), null).zoneRows(null, zones))
    }

    @Test
    fun restoringAndClosingActivityKeepsOnlyItsOwnWorkoutEntry() {
        val row = WorkoutRow("strap", start, start + 2400, "Cycling", "manual")
        val saver = GooseRouter.saver { listOf(row) }
        fun reopen(router: GooseRouter) = requireNotNull(saver.restore(requireNotNull(with(saver) { SaverScope { true }.save(router) })))
        val router = GooseRouter()
        router.push(workoutHistoryTarget(row))
        val id = requireNotNull(router.topEntry).first
        router.openModal(GooseModal.EditWorkout(id))
        val restored = reopen(router)
        assertEquals(GooseModal.EditWorkout(id), restored.modal)
        val changed = row.copy(sport = "Running")
        restored.replaceWorkoutEntry(id, changed)
        restored.dismissModal()
        assertEquals(workoutHistoryTarget(changed), restored.topRoute)
        assertNull(reopen(restored).modal)
        router.openModal(GooseModal.EditWorkout(id + 1))
        assertNull(reopen(router).modal)
        for (modal in listOf(GooseModal.StartWorkout, GooseModal.ManualWorkout, GooseModal.Capture(CaptureMode.Activity, anchor.toEpochDay()))) {
            router.openModal(modal)
            assertEquals(modal, reopen(router).modal)
        }
        val draft = ActivityEntry.of(row).copy(felt = 7, note = "hills")
        val saved = with(ActivityEntry.saver) { SaverScope { true }.save(draft) }
        assertEquals(draft, ActivityEntry.saver.restore(requireNotNull(saved)))
    }

    @Test
    fun aSingleNightCannotSupplyAPersonalComparison() {
        val early = BaselineState(54.0, 1.0, 1, 0, BaselineStatus.CALIBRATING)
        assertEquals("Building baseline", VitalDeviationSignals.buildRhrLane(63, early).deltaText)
        assertEquals("Building baseline", VitalDeviationSignals.buildHrvLane(90.0, early).deltaText)
        assertEquals("Building baseline", VitalDeviationSignals.buildRespLane(14.0, early).deltaText)
        val stale = early.copy(nValid = 30, status = BaselineStatus.STALE)
        assertEquals("Building baseline", VitalDeviationSignals.buildRhrLane(63, stale).deltaText)
        assertEquals("+9 bpm vs base", VitalDeviationSignals.buildRhrLane(63, stale.copy(status = BaselineStatus.TRUSTED)).deltaText)
    }
}
