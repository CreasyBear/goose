package com.noop.ui.biohack

import android.os.Looper
import com.noop.NoopApplication
import com.noop.TestBleApplication
import com.noop.biohack.BiologicalDayWindow
import com.noop.biohack.PkSnapshotLoader
import com.noop.data.loadExperimentsDayOffMain
import com.noop.domain.logicalDayNow
import com.noop.biohack.pk.PkCaffeineOnBoard
import com.noop.ui.designsystem.GooseDarkTokens
import com.noop.ui.journal.JournalFormat
import com.noop.ui.journal.JournalPage
import com.noop.ui.journal.JournalSources
import com.noop.ui.presenter.JournalPresenter
import com.noop.ui.today.GooseSampleSandbox
import com.noop.ui.today.SamplePkTelemetrySource
import com.noop.ui.today.TodayDialLogic
import com.noop.ui.today.TodayTimeStreamEngine
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import kotlinx.coroutines.sync.Mutex

/**
 * In Sample Mode Today has no Core answer and its dial prints the caffeine at bed from its Kotlin fallback. The Doses
 * headline must print that same number, not go blank.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestBleApplication::class)
class DosesSampleHeadlineTest {
    private lateinit var app: NoopApplication

    @Before fun setUp() {
        app = RuntimeEnvironment.getApplication() as NoopApplication
    }

    @After fun tearDown() {
        runBlocking {
            val admission = NoopApplication.writerAdmissionOrNull(app)
            if (admission?.isSampleMode == true) admission.exitSampleMode()
            runCatching { Shadows.shadowOf(Looper.getMainLooper()).idle() }
        }
    }

    @Test
    fun inSampleModeTheDosesHeadlineIsTodaysOwnNumber() = runBlocking {
        val admission = requireNotNull(NoopApplication.writerAdmissionOrNull(app))
        val zone = ZoneId.systemDefault()
        val day = logicalDayNow(zone)
        admission.enterSampleMode(day)
        // A 15:00 coffee: enough left at bed for both doors to print a number.
        requireNotNull(
            admission.logSampleDose(
                compoundId = "caffeine", label = "Caffeine", amountMg = 200.0,
                takenAtEpochSec = day.atTime(15, 0).atZone(zone).toEpochSecond(),
            ),
        )

        val model = JournalPresenter.loadDosesDay(app, day, zone, GoosePkTab.BODY_LOAD_24H)
        val hero = JournalPage.bedHero(JournalSources.fromLive(model, zone))

        // Today in Sample Mode (`loadTodaySecondaryEnrichments`): the sample snapshot, then the fallback projection
        // (`TodayPresenter`), whose `baselineBedtimeCaffeineMg` the on-board line prints as `number(mg, 0)` from 0.5 mg.
        val fixture = GooseSampleSandbox.fixtureFor(app, day, zone)
        val pk = PkSnapshotLoader(fixture.biohackStore, SamplePkTelemetrySource(fixture), Dispatchers.Unconfined).load24hSnapshot(day, zone)
        val window = BiologicalDayWindow.of(day, zone)
        val today = TodayTimeStreamEngine.computeProjection(
            window = window,
            zone = zone,
            caffeine = PkCaffeineOnBoard.specIn(pk.allCompounds),
            nowEpochSec = window.startEpochSec,
            plannedBedtimeEpochSec = pk.plannedBedtimeEpochSec,
            activeDoses = pk.todayDoses.map { it.toPkDoseInput() },
            historyDoses = pk.doseInputsByCompoundId.values.flatten(),
            mealEpochsSec = pk.mealEpochsSec,
            measuredHr = emptyList(),
            mainNight = null,
            nadirEpochSec = null,
            nadirBpm = null,
            tokens = GooseDarkTokens,
        )
        val todayPrints = today.baselineBedtimeCaffeineMg.takeIf { it >= 0.5 }?.let { TodayDialLogic.number(it, 0) }
        assertNotNull("Today prints a number at bed for this sample day", todayPrints)
        assertEquals("Doses prints Today's number", todayPrints, hero?.amount)
        assertEquals("at Today's bedtime", JournalFormat.clock(today.bedtimeEpochSec, zone), hero?.bedClock)
    }

    /** TRENDS-029, LAB-014: a trial sets a day's dose against the night after it, which is filed under the next day. */
    @Test
    fun aTrialReadsTheNightAfterTheDaysDose() = runBlocking {
        val admission = requireNotNull(NoopApplication.writerAdmissionOrNull(app))
        val zone = ZoneId.systemDefault()
        val day = logicalDayNow(zone)
        admission.enterSampleMode(day)
        val after = requireNotNull(GooseSampleSandbox.fixtureFor(app, day, zone).dayFor(day)).hrv
        assertEquals(after, loadExperimentsDayOffMain(app, day.minusDays(1), zone, Mutex()).todayPrimaryMetricValue)
        assertNull("tonight has not been slept yet", loadExperimentsDayOffMain(app, day, zone, Mutex()).todayPrimaryMetricValue)
    }

    @Test
    fun onlyThePageThatPrintsTheHeadlineReadsTodaysDay() = runBlocking {
        val admission = requireNotNull(NoopApplication.writerAdmissionOrNull(app))
        val zone = ZoneId.systemDefault()
        val day = logicalDayNow(zone)
        admission.enterSampleMode(day)
        requireNotNull(
            admission.logSampleDose(
                compoundId = "caffeine", label = "Caffeine", amountMg = 200.0,
                takenAtEpochSec = day.atTime(15, 0).atZone(zone).toEpochSecond(),
            ),
        )
        assertNotNull("Now reads it", JournalPresenter.loadDosesDay(app, day, zone, GoosePkTab.BODY_LOAD_24H).todayCore)
        for (tab in GoosePkTab.entries.filter { it != GoosePkTab.BODY_LOAD_24H }) {
            assertNull("$tab never shows the headline, so it never reads it", JournalPresenter.loadDosesDay(app, day, zone, tab).todayCore)
        }
    }
}
