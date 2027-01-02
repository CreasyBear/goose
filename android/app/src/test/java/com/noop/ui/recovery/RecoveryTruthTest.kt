package com.noop.ui.recovery

import com.noop.analytics.ChargeReason
import com.noop.analytics.IllnessSignalEngine
import com.noop.biohack.format.GooseMissing
import com.noop.biohack.format.GooseTemperatureUnit
import com.noop.core.CoreRead
import com.noop.data.DailyMetric
import com.noop.prefs.TemperatureUnit
import com.noop.ui.designsystem.components.GooseShown
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the Recovery page says about one day, from the values it is given. */
class RecoveryTruthTest {
    private val day = RecoveryPageFixture.date

    // RECOVERY-001, SHARED-027: the band is the core's.
    @Test
    fun theWordIsTheBandTheCoreGave() {
        for ((charge, word) in listOf(82.0 to "High", 66.0 to "Middle", 20.0 to "Low")) {
            assertEquals(word, RecoveryWords.band(RecoveryPageFixture.day(listOf(charge))).first)
        }
        val three = RecoveryPageFixture.day(listOf(66.6), nights = 3)
        assertNull("three nights carry no score", three.score)
        assertEquals(GooseMissing.TooFewNights(3, 4), RecoveryPageFixture.reasonOf(RecoveryWords.score(three)))
    }

    /** A watch's nights are not counted, so for somebody with only a watch it comes before "No nights yet". */
    @Test
    fun aNightThatOnlyAWatchMeasuredSaysSo() {
        val watch = RecoveryPageFixture.day(listOf(null), nights = 0).copy(scored = mapOf(day to RecoveryPageFixture.reason(ChargeReason.WATCH_ONLY)))
        assertEquals(GooseMissing.WatchOnly, RecoveryPageFixture.reasonOf(RecoveryWords.score(watch)))
    }

    // RECOVERY-005
    @Test
    fun whileLastNightSettlesTheFigureIsEmptyAndTheLastScoreHasItsOwnDate() {
        val open = RecoveryPageFixture.day(listOf(null, 71.6, null, 58.0), settled = false)
        assertEquals(GooseMissing.Settling, RecoveryPageFixture.reasonOf(RecoveryWords.score(open)))
        assertEquals(day.minusDays(2) to 71.6, RecoveryWords.lastScore(open))
        assertEquals("the open night has no column of its own", 0.0, RecoveryWords.nights(open, 7).last().height, 0.0)
    }

    // RECOVERY-011
    @Test
    fun thePageSaysHowSureTheScoreIsAndHowManyNightsItRestsOn() {
        assertEquals("Solid confidence, 28 baseline nights", recoveryHowSure(RecoveryRead.Done(RecoveryPageFixture.scoring)))
        assertNull("nothing while it is read", recoveryHowSure(RecoveryRead.Loading))
        assertEquals("Not loaded", recoveryHowSure(RecoveryRead.NotLoaded))
    }

    // RECOVERY-015
    @Test
    fun aNightWithoutAScoreSaysWhyAndIsNoZero() {
        val scores = listOf(67.0, null, 66.0, 67.0, 72.0, null, 82.0)
        val sparse = RecoveryPageFixture.day(scores).copy(
            scored = mapOf(day.minusDays(1) to RecoveryPageFixture.reason(ChargeReason.HRV_MISSING, day.minusDays(1))),
        )
        val nights = RecoveryWords.nights(sparse, 7)
        assertEquals(scores.map { it != null }, nights.map { it.shown is GooseShown.Value })
        assertEquals(GooseMissing.NoSleep, RecoveryPageFixture.reasonOf(nights[1].shown))
        assertEquals(GooseMissing.TooFewCleanBeats, RecoveryPageFixture.reasonOf(nights[5].shown))
        assertEquals(day, nights.last().day)
    }

    // RECOVERY-013, SHARED-037
    @Test
    fun thePageSaysWhoseScoreItIs() {
        fun source(row: CoreRead.Day) = RecoveryWords.source(RecoveryPageFixture.day().copy(row = row))
        val row = RecoveryPageFixture.row(82.0)
        assertEquals("From your strap", source(row))
        assertEquals("Imported from WHOOP", source(row.copy(chargeSource = "imported")))
        assertEquals("From Oura", source(row.copy(chargeSource = "otherDevice", chargeDevice = "Oura")))
        assertNull("a day without a score has nothing to name", source(row.copy(charge = null)))
    }

    // RECOVERY-017, RECOVERY-018, RECOVERY-022
    @Test
    fun aContributorShowsItsNumberItsPointsAndWhatIsUsual() {
        fun words(part: RecoveryPart, unit: GooseTemperatureUnit = GooseTemperatureUnit.Celsius) =
            RecoveryPartWords(part, RecoveryPageFixture.day(), RecoveryPageFixture.scoring, unit)
        val hrv = words(RecoveryPart.Hrv)
        assertEquals("Usual 66 to 86 ms. +12 vs 7 days", hrv.note)
        assertEquals(16.0, hrv.points!!, 0.0)
        assertEquals(91.0, hrv.track.marker!!, 0.0)
        assertEquals("7h 40m of 8h needed", RecoveryPartWords(RecoveryPart.Sleep, slept(), RecoveryPageFixture.scoring, GooseTemperatureUnit.Celsius).note)
        assertEquals("Too few nights, 2 of 4", words(RecoveryPart.Breathing).note)
        assertNull("no points where the core gave none", words(RecoveryPart.Skin).points)
        assertEquals("Usual \u22120.2 to +0.2 °C. Difference from baseline", words(RecoveryPart.Skin).note)
        assertTrue(words(RecoveryPart.Skin, GooseTemperatureUnit.Fahrenheit).note.contains("°F"))
    }

    private fun slept() = RecoveryPageFixture.day().copy(
        night = CoreRead.NightOfDay(
            night = null, nightBefore = null,
            figures = CoreRead.NightFigures(
                dayIso = day.toString(), asleepMinutes = 460.0, deepMinutes = null, remMinutes = null, lightMinutes = null, awakeMinutes = null,
                restingHr = 53, hrv = 91.0, lowestHeartRate = null, hasHours = false, source = "imported",
            ),
        ),
    )

    // RECOVERY-019
    @Test
    fun aMissingContributorSaysWhyAndHasNoPoints() {
        val none = RecoveryPageFixture.day().copy(row = RecoveryPageFixture.row(82.0).copy(respRate = null))
        val words = RecoveryPartWords(RecoveryPart.Breathing, none, RecoveryPageFixture.scoring, GooseTemperatureUnit.Celsius)
        assertEquals(GooseMissing.NotMeasured, RecoveryPageFixture.reasonOf(words.shown))
        assertNull(words.points)
        assertNull(words.track.marker)
    }

    // RECOVERY-024
    @Test
    fun withNoNightThePageSaysSoAndNeverCallsItAFailure() {
        val none = RecoveryPageFixture.day(listOf(71.0, null)).copy(row = null)
        assertEquals(GooseMissing.NoSleep, RecoveryPageFixture.reasonOf(RecoveryWords.score(none)))
        assertTrue(RecoveryWords.hasNoNight(none))
        assertFalse(RecoveryWords.hasNoNight(RecoveryPageFixture.day()))
    }

    // RECOVERY-048
    @Test
    fun aComparisonWithTooFewNightsSaysHowManyThereAre() {
        val few = RecoveryPageFixture.day(listOf(70.0, 71.0, 82.0), leftOut = setOf(day.minusDays(1).toString()))
        assertEquals(GooseMissing.TooFewNights(1, 4), RecoveryPageFixture.reasonOf(RecoveryWords.against7Days(82.0, few)))
    }

    @Test
    fun theVitalsInRangeAreThoseWithAReadingAndARange() {
        // HRV 91 is favorable above 66–86. Breathing has no range yet, so it is not counted.
        val day = RecoveryPageFixture.day()
        assertEquals("4 of 4 vitals in range or better", RecoveryWords.vitalsInRange(day, RecoveryPageFixture.scoring))
        val adverse = day.copy(row = requireNotNull(day.row).copy(hrv = 65.0))
        assertEquals("3 of 4 vitals in range", RecoveryWords.vitalsInRange(adverse, RecoveryPageFixture.scoring))
        assertNull(RecoveryWords.vitalsInRange(RecoveryPageFixture.day(), RecoveryScoring()))
    }

    // RECOVERY-021
    @Test
    fun thePageHasOneSetOfVitals() {
        val merged = DailyMetric(deviceId = "synthetic", day = day.toString(), restingHr = 58, avgHrv = 41.0, respRateBpm = null)
        val row = withCoreVitals(listOf(merged), RecoveryPageFixture.row(70.0).copy(hrv = 70.0, restingHr = 51, respRate = 14.0)).single()
        assertEquals(51, row.restingHr)
        assertEquals(70.0, row.avgHrv!!, 0.0)
        assertEquals(14.0, row.respRateBpm!!, 0.0)
    }

    // RECOVERY-028, RECOVERY-036
    @Test
    fun restAndSickDaysAreLeftOutOfThePersonalRanges() {
        // Twenty ordinary nights, then four with a low HRV, then a night like those four.
        val usual = (24L downTo 5L).map { DailyMetric(deviceId = "synthetic", day = day.minusDays(it).toString(), avgHrv = 70.0 + (it % 3)) }
        val ill = (4L downTo 1L).map { DailyMetric(deviceId = "synthetic", day = day.minusDays(it).toString(), avgHrv = 55.0) }
        val days = usual + ill + DailyMetric(deviceId = "synthetic", day = day.toString(), avgHrv = 55.0)
        fun z(excludedDays: Set<String>) = GooseDeviationRadarMath.evaluate(day, days, temp = TemperatureUnit.CELSIUS, excludedDays = excludedDays)
            .lanes.first { it.key == "hrv" }.zIllnessward!!
        assertTrue("the ill nights pulled the usual range down to themselves", z(ill.mapTo(HashSet()) { it.day }) > z(emptySet()))
    }

    // RECOVERY-031
    @Test
    fun aSickTagThatIsNotStoredGoesBackAndSaysSo() = runBlocking {
        val before = RadarJournalFlags(sick = false, alcohol = true)
        val failed = pressSickTag(before, write = { false }, read = { error("nothing was stored, so nothing is read") })
        assertEquals(before, failed.flags)
        assertEquals(SICK_TAG_NOT_SAVED, failed.note)
        val saved = pressSickTag(before, write = { true }, read = { before.copy(sick = true) })
        assertTrue(saved.flags.sick)
        assertNull(saved.note)
    }

    // RECOVERY-041
    @Test
    fun aNewUserIsToldWhatAFirstScoreNeeds() {
        val none = RecoveryPageFixture.day(listOf(null), nights = 0).copy(row = null)
        assertEquals(GooseMissing.NoNights, RecoveryPageFixture.reasonOf(RecoveryWords.score(none)))
        val one = RecoveryPageFixture.day(listOf(71.0, null)).copy(row = null)
        assertEquals("a single night without sleep is not a new user", GooseMissing.NoSleep, RecoveryPageFixture.reasonOf(RecoveryWords.score(one)))
    }

    // RECOVERY-042
    @Test
    fun aSignOfIllnessIsSaidInWords() {
        fun summary(level: IllnessSignalEngine.Level?) =
            GooseDeviationRadarMath.formatRangeSummary(GooseDeviationRadarMath.StatusTier.MULTI_SIGNAL_WATCH, "headline", 4, 3, level)
        assertEquals("Signs of illness · 3 of 4 vitals outside usual range", summary(IllnessSignalEngine.Level.RAISED))
        assertEquals("3 of 4 vitals outside usual range", summary(IllnessSignalEngine.Level.MILD))
    }
}
