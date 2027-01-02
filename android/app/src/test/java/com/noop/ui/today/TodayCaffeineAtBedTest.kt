package com.noop.ui.today

import android.app.Application
import com.noop.biohack.BiologicalDayWindow
import com.noop.biohack.DoseEvent
import com.noop.biohack.InMemoryBiohackStore
import com.noop.biohack.Pk24hSnapshot
import com.noop.biohack.PkNocturnalNadirContext
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseMissing
import com.noop.biohack.format.againstLimit
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.MultiCompoundYAxisMode
import com.noop.biohack.pk.PkBodyContext
import com.noop.biohack.pk.PkCaffeineOnBoard
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.PkDoseInput
import com.noop.biohack.pk.PkMultiCompoundChartData
import com.noop.core.CoreGooseWire
import com.noop.core.Float32Samples
import com.noop.ui.designsystem.components.GooseShown
import com.noop.ui.designsystem.components.GooseTone
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The at-bed caffeine both doors print: where the number comes from, and the one rule that decides whether it is
 * said at all.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TodayCaffeineAtBedTest {

    private val zone: ZoneId = ZoneId.of("UTC")
    private val day: LocalDate = LocalDate.of(2026, 3, 8)
    private val window = BiologicalDayWindow.of(day, zone)
    private val plannedBedtime = day.atTime(23, 0).atZone(zone).toEpochSecond()

    private fun snapshot(doses: List<PkDoseInput>): Pk24hSnapshot = Pk24hSnapshot(
        day = day,
        windowStartEpochSec = window.startEpochSec,
        windowEndEpochSec = window.endEpochSec,
        bodyContext = PkBodyContext(),
        mealEpochsSec = emptyList(),
        allCompounds = ClinicalCatalog.ALL,
        overrides = emptyMap(),
        activeSchedules = emptyList(),
        todayDoses = emptyList(),
        lookbackDoses = emptyList(),
        curvesByCompoundId = emptyMap(),
        multiCompoundChart = PkMultiCompoundChartData(MultiCompoundYAxisMode.NORMALIZED_PCT_OF_PEAK, emptyList()),
        caffeineBedtime = null,
        nocturnalNadir = PkNocturnalNadirContext(null, null, null, null, null, null, null),
        doseInputsByCompoundId = mapOf(ClinicalCatalog.CAFFEINE.id to doses),
        plannedBedtimeEpochSec = plannedBedtime,
    )

    private fun coreAnswer(mgAtBed: Double, bedtimeEpochSec: Long) = TodayCoreBase(
        core = CoreGooseWire.CoreTodaySnapshot(
            dayIso = day.toString(),
            windowStartEpochSec = window.startEpochSec,
            windowEndEpochSec = window.endEpochSec,
            nowEpochSec = window.startEpochSec,
            bedtimeEpochSec = bedtimeEpochSec,
            channels = listOf(
                CoreGooseWire.CoreTodaySnapshot.Channel(
                    compoundId = "caffeine", slot = 3, weight = 1f, peakInHistoryCanonical = 120.0,
                    samples = Float32Samples(floatArrayOf(0.5f, 0.25f)),
                    rawCanonicalSamples = Float32Samples(floatArrayOf(60f, 30f)),
                ),
            ),
            milestones = emptyList(),
            sleepArc = null,
            caffeineActiveNowMg = 60.0,
            caffeineAtBedtimeMg = mgAtBed,
            momentumStreakDays = 0,
            momentumMetToday = false,
            momentumMetLast7 = 0,
            dueCheckIns = emptyList(),
            twinLevel = 0,
            twinLifetimeXp = 0L,
            twinUnlockedGearMask = 0L,
            landmarkTiers = emptyList(),
        ),
        doses = emptyList(),
        mealEpochsSec = emptyList(),
    )

    /** With a Core answer the number and the clock are the Core's, and the day's channels come with them. */
    @Test
    fun theCoresAnswerIsTheNumberAndTheClock() {
        val atBed = TodayCaffeineAtBed.forDay(day, zone, snapshot(emptyList()), coreAnswer(47.0, plannedBedtime), isSample = false)
        assertNotNull(atBed)
        assertEquals(47.0, requireNotNull(atBed).mgAtBed, 0.0)
        assertEquals(plannedBedtime, atBed.bedtimeEpochSec)
        assertEquals(listOf(60f, 30f), atBed.channels.single().rawCanonicalSamples)
        assertTrue(atBed.showsLine)
    }

    /**
     * In Sample Mode, the Kotlin function at the day's resolved bedtime: a 200 mg coffee at 15:00 leaves
     * `PkCaffeineOnBoard.atEpochMg` at 23:00.
     */
    @Test
    fun withNoCoreAnswerBothDoorsFallBackToTheSameKotlinNumber() {
        val coffee = PkDoseInput(
            id = "c0", compoundId = ClinicalCatalog.CAFFEINE.id, quantity = DoseQuantity(200.0, DoseUnit.MG),
            takenAtEpochSec = day.atTime(15, 0).atZone(zone).toEpochSecond(),
        )
        val pk = snapshot(listOf(coffee))
        val atBed = requireNotNull(TodayCaffeineAtBed.forDay(day, zone, pk, core = null, isSample = true))

        val expected = TodayTimeStreamEngine.evaluateCaffeineAtEpochMg(
            doses = listOf(coffee),
            mealEpochsSec = emptyList(),
            evalEpochSec = plannedBedtime,
            caffeine = PkCaffeineOnBoard.specIn(ClinicalCatalog.ALL),
        )
        assertEquals(expected, atBed.mgAtBed, 0.0)
        assertEquals(plannedBedtime, atBed.bedtimeEpochSec)
        assertEquals(window.startEpochSec, atBed.windowStartEpochSec)
        assertTrue("200 mg at 15:00 still shows at bed", atBed.showsLine)
        // No Core answer means no day streams; the chart draws its own empty state rather than an empty plot.
        assertTrue(atBed.channels.isEmpty())
    }

    /**
     * The one rule, on both phones: the clause is drawn when at least half a milligram remains at bedtime, and only
     * then. A dose logged today is not a reason of its own - that half printed `0 mg at bed` and was removed.
     */
    @Test
    fun theLineIsShownFromHalfAMilligramAndNotBelowIt() {
        for ((mg, shown) in listOf(0.0 to false, 0.49 to false, 0.5 to true, 47.0 to true, Double.NaN to false)) {
            val atBed = TodayAtBed(mg, plannedBedtime, window.startEpochSec, window.endEpochSec, emptyList())
            assertEquals("$mg mg at bed", shown, atBed.showsLine)
        }
    }

    /**
     * Today's row prints the core's amount with the side of the limit it is on. It says "Not logged" only when none was taken: a rest too
     * small for the old pages' line is still an amount here, and no answer from the core is "Not loaded", never a second engine's number.
     */
    @Test
    fun todaysRowIsTheCoresAmountAndNeverAZeroThatNobodyTook() {
        fun row(mg: Double, now: Double = 60.0, core: TodayCoreBase? = coreAnswer(mg, plannedBedtime).let { it.copy(core = it.core.copy(caffeineActiveNowMg = now)) }) =
            TodayMetrics.rows(TodayGolden.facts(golden, TodayGolden.snapshot(golden).copy(todayCore = core))).single { it.kind == TodayMetricKind.CaffeineAtBed }
        val limit = TodayLevels.limit(ClinicalCatalog.CAFFEINE)!!
        for ((mg, isAbove) in listOf(0.2 to false, limit to false, limit + 1 to true)) {
            val row = row(mg)
            assertEquals(GooseShown.Value(GooseFormatter.level(mg, DoseUnit.MG)), row.shown)
            assertEquals(GooseFormatter.againstLimit(GooseFormatter.amount(limit, DoseUnit.MG), isAbove), row.note)
            assertEquals(if (isAbove) GooseTone.Middle else GooseTone.None, row.noteTone)
        }
        assertEquals(GooseShown.Missing(GooseMissing.NotLogged), row(0.0, now = 0.0).shown)
        assertEquals(GooseShown.Missing(GooseMissing.NotLoaded), row(Double.NaN).shown)
        assertEquals(GooseShown.Missing(GooseMissing.NotLoaded), row(0.0, core = null).shown)
    }

    private val golden = TodayTestDay.golden("00_zero_compounds")

    /**
     * A failed live call shows no numbers. With no Core answer and no sample session there is no at-bed answer at
     * all, so the Doses hero is not drawn: the alternative is a second engine's milligrams under a
     * deck and a chart that are already empty.
     */
    @Test
    fun inLiveWithNoCoreAnswerThereIsNoNumberAndNoBedClock() {
        val coffee = PkDoseInput(
            id = "c0", compoundId = ClinicalCatalog.CAFFEINE.id, quantity = DoseQuantity(200.0, DoseUnit.MG),
            takenAtEpochSec = day.atTime(15, 0).atZone(zone).toEpochSecond(),
        )
        val pk = snapshot(listOf(coffee))
        assertNull(TodayCaffeineAtBed.forDay(day, zone, pk, core = null, isSample = false))
        // The same day in Sample Mode still answers, so the rule costs the sample page nothing.
        assertNotNull(TodayCaffeineAtBed.forDay(day, zone, pk, core = null, isSample = true))
        // And a Core answer is used whichever mode asked for it.
        assertEquals(
            47.0,
            requireNotNull(TodayCaffeineAtBed.forDay(day, zone, pk, coreAnswer(47.0, plannedBedtime), isSample = false)).mgAtBed,
            0.0,
        )
    }

    /** The floor itself, named once, is the half milligram both phones use. */
    @Test
    fun theFloorIsHalfAMilligram() {
        assertEquals(0.5, TodayCaffeineAtBed.CAFFEINE_CARRYOVER_MIN_MG, 0.0)
        assertFalse(TodayAtBed(0.4999, plannedBedtime, 0L, 0L, emptyList()).showsLine)
    }

    /**
     * A curve is a share of its highest level of the last eight days, so the core gets every dose that was read and not only those that
     * still count for the level: the iPhone sends them all. Without the coffee of six days before, today's stood at 92% here and at 83% there.
     */
    @Test
    fun theCoreGetsEveryDoseThatWasRead() {
        fun coffee(id: String, daysAgo: Long, mg: Double) =
            DoseEvent(id, ClinicalCatalog.CAFFEINE.id, "Caffeine", mg, day.minusDays(daysAgo).atTime(18, 0).atZone(zone).toEpochSecond(), 5.0)
        val doses = listOf(coffee("old", 6, 200.0), coffee("broken", 1, Double.POSITIVE_INFINITY), coffee("new", 0, 90.0))
        val read = snapshot(listOf(doses.last().toPkDoseInput())).copy(todayDoses = listOf(doses.last()), lookbackDoses = doses)
        assertEquals(listOf("old", "new"), selectTodayCoreDoses(read, InMemoryBiohackStore(), day, zone).river.map { it.id })
    }
}
