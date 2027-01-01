package com.noop.ui.biohack

import com.noop.ui.biohack.createDoseEventForSpec
import android.app.Application
import android.provider.Settings
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import com.noop.biohack.InMemoryBiohackStore
import com.noop.biohack.PkNocturnalSleepRaw
import com.noop.biohack.PkSnapshotLoader
import com.noop.biohack.PkTelemetrySource
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.PkBodyContext
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.Route
import com.noop.core.CoreRead
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.presenter.DosesCurveSeries
import com.noop.ui.presenter.DosesUiModel
import com.noop.ui.journal.JournalPage
import com.noop.ui.journal.JournalSources
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h891dp")
class BiohackFieldAndD07UiTest {
    init {
        // The Compose 1.6 test rule waits for pending global writes before installing its frame clock.
        Snapshot.sendApplyNotifications()
    }

    @get:Rule
    val compose = createComposeRule()

    private class StubTelemetry(
        private val meals: List<Long> = emptyList(),
    ) : PkTelemetrySource {
        override fun readBodyContext(): PkBodyContext = PkBodyContext(weightKg = 75.0, sex = "male")
        override fun readMealEpochsForDays(dayKeys: List<String>): List<Long> = meals
        override fun readDailySeries(metric: CoreRead.Metric, fromDayIso: String, toDayIso: String): Map<String, Double> = emptyMap()
        override fun readNocturnalSleepAndHr(day: LocalDate, zone: ZoneId): PkNocturnalSleepRaw? = null
    }

    @Before
    fun use12HourClockForEveningTickCheck() {
        Settings.System.putString(
            RuntimeEnvironment.getApplication().contentResolver,
            Settings.System.TIME_12_24,
            "12",
        )
    }

    @After
    fun restoreClock() {
        ModelClock.formats = GooseDateFormats(locale = Locale.UK)
        Snapshot.sendApplyNotifications()
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
    }

    @Test
    fun doseLoggerHidesNextIn7DaysFromScheduledSection() {
        // The Scheduled section shows what the live due filter keeps: due now, never a "Next in …" schedule.
        val dueSchedules = listOf(
            PkScheduledDoseSuggestion(
                scheduleId = "due_1",
                compoundId = "caffeine",
                compoundName = "Caffeine",
                stepIndex = 0,
                stepLabel = "Morning",
                quantity = DoseQuantity(95.0, DoseUnit.MG),
                route = Route.ORAL,
                formulation = Formulation.IMMEDIATE_RELEASE,
                intervalHours = 24.0,
                dueLabel = "Due now",
                isDue = true,
            ),
            PkScheduledDoseSuggestion(
                scheduleId = "future_7d",
                compoundId = ClinicalCatalog.SEMAGLUTIDE_SC.id,
                compoundName = "Semaglutide",
                stepIndex = 0,
                stepLabel = "Weekly",
                quantity = DoseQuantity(0.5, DoseUnit.MG),
                route = Route.SUBCUTANEOUS,
                formulation = Formulation.IMMEDIATE_RELEASE,
                intervalHours = 168.0,
                dueLabel = "Next in 7 days",
                isDue = false,
            ),
        )
        val shown = filterDueSchedules(dueSchedules)
        assertEquals(listOf("due_1"), shown.map { it.scheduleId })
        assertTrue(shown.none { it.dueLabel == "Next in 7 days" })
    }

    @Test
    fun substancesDayMajorRetainsEveningMealCalloutAt130PercentFontScale(): Unit = runBlocking {
        ModelClock.formats = GooseDateFormats(locale = Locale.US)
        val zone = ZoneOffset.UTC
        val day = LocalDate.of(2026, 12, 5)
        val meal1915 = day.atTime(19, 15).atZone(zone).toEpochSecond()
        val store = InMemoryBiohackStore()
        store.logDose(
            createDoseEventForSpec(
                id = "caf-d07",
                spec = ClinicalCatalog.CAFFEINE,
                quantity = DoseQuantity(95.0, DoseUnit.MG),
                takenAtEpochSec = day.atTime(8, 0).atZone(zone).toEpochSecond(),
            ),
        )
        store.logDose(
            createDoseEventForSpec(
                id = "caf-d07-2",
                spec = ClinicalCatalog.CAFFEINE,
                quantity = DoseQuantity(60.0, DoseUnit.MG),
                takenAtEpochSec = day.atTime(14, 0).atZone(zone).toEpochSecond(),
            ),
        )
        val loader = PkSnapshotLoader(store, StubTelemetry(meals = listOf(meal1915)), Dispatchers.Unconfined)
        val snapshot = loader.load24hSnapshot(day, zone, stepSec = 900L)
        val model = DosesUiModel(
            loading = false,
            selectedDate = day,
            isToday = true,
            snapshot24h = snapshot,
            tracks = listOf(
                DosesCurveSeries(
                    compoundId = ClinicalCatalog.CAFFEINE.id,
                    label = "Caffeine",
                    unitLabel = "mg",
                    peakCanonical = 110.0,
                    activeNowCanonical = 80.0,
                    remainingOneHourFraction = 0.88f,
                    halfLifeHours = 5.7,
                    startEpochSec = snapshot.windowStartEpochSec,
                    stepSec = 900L,
                    normalizedSamples = listOf(0.2f, 0.9f, 0.5f),
                    centralSamples = listOf(20f, 95f, 50f),
                    totalSamples = listOf(20f, 95f, 50f),
                ),
            ),
            todayDoses = snapshot.todayDoses,
            mealEpochsSec = listOf(meal1915),
            bedtimeEpochSec = day.atTime(23, 0).atZone(zone).toEpochSecond(),
            nowEpochSec = day.atTime(18, 0).atZone(zone).toEpochSecond(),
        )

        val dates = GooseDateFormats(locale = Locale.US)
        val src = JournalSources.fromLive(model, zone)

        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, 1.3f)) {
                GooseTheme {
                    LazyColumn(Modifier.fillMaxSize()) {
                        // The page's first row leads with the bed headline; the chart card follows it.
                        item { DosesBedHero(JournalPage.BedHero("Caffeine", "23:00", "41", "mg")) }
                        item {
                            DosesActiveLoad(
                                src = src,
                                day = model.selectedDate,
                                past = !model.isToday,
                                range = JournalPage.LoadRange.Week,
                                onRange = {},
                                chips = if (model.tracks.size > 1) model.tracks.map { it.compoundId to it.label } else emptyList(),
                                selectedCompoundIds = emptySet(),
                                onToggleCompound = {},
                                meals = model.mealEpochsSec.take(4).map { dates.time(it, zone) },
                            )
                        }
                    }
                }
            }
        }

        compose.onNodeWithTag(DOSES_HERO_TAG).assertExists()
        compose.onNodeWithTag(DOSES_SPAN_TAG).assertExists()
        compose.onNodeWithContentDescription("Caffeine at bed, 23:00: 41 mg, estimated").assertExists()
        // The sentence replaces the hero's own semantics, so the drawn caption is found in the unmerged tree.
        compose.onNodeWithText("Caffeine at bed · 23:00", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("Meals · 19:15").assertExists()
        // The caption is an axis reading, as the iPhone's: Inter 500 with tabular figures (a caption is Inter 400 and
        // proportional), and its clock is never split across lines.
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText("Caffeine at bed · 23:00", useUnmergedTree = true).fetchSemanticsNode()
            .config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts)
        val caption = layouts.single()
        assertEquals(FontWeight.Medium, caption.layoutInput.style.fontWeight)
        assertEquals("tnum", caption.layoutInput.style.fontFeatureSettings)
        val clock = caption.layoutInput.text.text.indexOf("23:00")
        assertTrue("the caption prints its clock", clock >= 0)
        assertEquals("the clock sits on one line", caption.getLineForOffset(clock), caption.getLineForOffset(clock + "23:00".length - 1))
    }
}
