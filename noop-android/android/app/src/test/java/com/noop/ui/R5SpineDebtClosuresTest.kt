package com.noop.ui

import android.app.Application
import android.content.ComponentCallbacks2
import com.noop.alarm.SmartAlarmStore
import com.noop.alarm.WindDownStore
import com.noop.biohack.ReferenceRange
import com.noop.core.CoreSleepDebt
import com.noop.location.RoutePoint
import com.noop.location.RoutePointStore
import com.noop.ui.biohack.computeBiomarkerRangeFractions
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.goose.ChartZoneBand
import com.noop.ui.goose.ChartZoneBands
import com.noop.ui.goose.DatasetKey
import com.noop.ui.goose.EpochWindow
import com.noop.ui.goose.TimedDatum
import com.noop.ui.goose.YAxisDomain
import com.noop.ui.sleep.GooseSleepPlannerLogic
import com.noop.ui.strain.GooseWorkoutHrMath
import com.noop.ui.strain.hrZoneBands
import com.noop.ui.strain.liveHrRange
import com.noop.ui.strain.workoutHrSeries
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.Locale

/** R5-07 debt closures on synthetic fixtures: D18, D21, D22, R5-02 B2 and the early-fire readout, and the memory trim. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class R5SpineDebtClosuresTest {
    @get:Rule val tmp = TemporaryFolder()
    private val app: Application get() = RuntimeEnvironment.getApplication()

    // ---- D18: an optimal range wholly outside the standard one has no band, not a fake pace tick ----

    @Test
    fun anOptimalRangeOutsideTheStandardOneDrawsNoBand() {
        val collapsed = computeBiomarkerRangeFractions(15.0, ReferenceRange(min = 10.0, max = 20.0), ReferenceRange(min = 25.0, max = 30.0))
        assertEquals("the optimal edges clamp onto the standard edge", collapsed.optStart, collapsed.optEnd, 0f)
        assertNull("so it is omitted, not drawn as the track's pace tick", collapsed.optimalBand)
        val inside = computeBiomarkerRangeFractions(15.0, ReferenceRange(min = 10.0, max = 20.0), ReferenceRange(min = 12.0, max = 18.0))
        assertEquals(inside.optStart..inside.optEnd, inside.optimalBand)
        assertTrue(inside.optEnd > inside.optStart)
    }

    // ---- D21: heart-rate zone tints behind the trace ----

    @Test
    fun zoneBandsTintAtTheirOwnAlphaOnEachBlackAndRuleTheirEdges() {
        assertEquals(0.16f, ChartZoneBands.fillAlpha(pureOled = false), 0f)
        assertEquals(0.20f, ChartZoneBands.fillAlpha(pureOled = true), 0f)
        assertEquals(0.35f, ChartZoneBands.RULE_ALPHA, 0f)
    }

    @Test
    fun zoneBandsAreClippedToThePlotDomainAndDroppedOutsideIt() {
        val domain = YAxisDomain(100.0, 200.0)
        val spans = ChartZoneBands.spans(
            listOf(
                ChartZoneBand(80.0, 120.0, 1), // straddles the floor: clipped to 100..120
                ChartZoneBand(150.0, 175.0, 3), // inside
                ChartZoneBand(190.0, 230.0, 5), // straddles the ceiling: clipped to 190..200
                ChartZoneBand(40.0, 60.0, 9), // wholly below: dropped
                ChartZoneBand(130.0, 130.0, 2), // no height: dropped
            ),
            domain,
        )
        assertEquals(listOf(1, 3, 5), spans.map { it.first })
        // Fractions from the top: 0 is 200 bpm, 1 is 100 bpm.
        assertEquals(0.8, spans[0].second, 1e-9); assertEquals(1.0, spans[0].third, 1e-9)
        assertEquals(0.25, spans[1].second, 1e-9); assertEquals(0.5, spans[1].third, 1e-9)
        assertEquals(0.0, spans[2].second, 1e-9); assertEquals(0.1, spans[2].third, 1e-9)
        spans.forEach { (_, top, bottom) -> assertTrue(top in 0.0..1.0 && bottom in 0.0..1.0 && top < bottom) }
    }

    @Test
    fun workoutAndLiveHeartRateCarryTheZoneModelsBands() {
        val model = GooseWorkoutHrMath.ZoneModel(maxHr = 190.0)
        val bands = hrZoneBands(model)
        assertEquals(listOf(1, 2, 3, 4, 5), bands.map { it.zone })
        assertEquals(GooseWorkoutHrMath.zoneBands(model).map { it.lowBpm to it.highBpm }, bands.map { it.low to it.high })
        bands.zipWithNext().forEach { (a, b) -> assertEquals("zones meet edge to edge", a.high, b.low, 1e-9) }

        val start = 1_796_000_000L
        val samples = (0L until 1200L).map { TimedDatum(start + it, 120.0 + (it % 300) / 10.0) }
        val series = workoutHrSeries(
            DatasetKey("strap", "workout_hr", "d21", "UTC", 1L), samples, EpochWindow(start, start + 1320L), start + 1200L,
            model, null, emptyList(), ZoneOffset.UTC, GooseDateFormats(is24Hour = true, locale = Locale.US),
        )
        assertEquals("the detail chart tints the same zones", bands, series.zoneBands)
        val domain = requireNotNull(series.explicitYDomain)
        assertTrue("at least one zone lands in the plotted range", ChartZoneBands.spans(series.zoneBands, domain).isNotEmpty())

        val range = requireNotNull(liveHrRange(listOf(131f, 152f, 148f)))
        assertTrue("the live range holds every reading with room", range.start <= 125f && range.endInclusive >= 158f)
        assertEquals(0f, range.start % 10f, 0f)
        assertNull("no readings, no range", liveHrRange(emptyList()))
    }

    // ---- D22: an edited GPS workout keeps its timed route ----

    private val points = listOf(RoutePoint(51.5, -0.12, 1_000L), RoutePoint(51.501, -0.121, 6_000L, 12.0))

    private fun dir(): File = tmp.newFolder()

    @Test
    fun aSportRenameMovesTheRouteToTheNewKey() {
        val d = dir()
        File(d, RoutePointStore.fileName(100L, "Running")).writeText(RoutePointStore.encode(points))
        assertTrue(RoutePointStore.moveIn(d, 100L, "Running", 100L, "Trail Run"))
        assertFalse(File(d, RoutePointStore.fileName(100L, "Running")).exists())
        assertEquals(points, RoutePointStore.decode(File(d, RoutePointStore.fileName(100L, "Trail Run")).readText()))
    }

    @Test
    fun aStartShiftMovesTheRouteAndAStaleFileAtTheNewKeyIsReplaced() {
        val d = dir()
        File(d, RoutePointStore.fileName(100L, "Running")).writeText(RoutePointStore.encode(points))
        File(d, RoutePointStore.fileName(160L, "Running")).writeText("stale\n")
        assertTrue(RoutePointStore.moveIn(d, 100L, "Running", 160L, "Running"))
        assertEquals("the edited row's own route wins its key", points, RoutePointStore.decode(File(d, RoutePointStore.fileName(160L, "Running")).readText()))
        assertEquals(1, d.listFiles()!!.size)
    }

    @Test
    fun noRouteOrNoKeyChangeTouchesNothing() {
        val d = dir()
        File(d, RoutePointStore.fileName(200L, "Cycling")).writeText(RoutePointStore.encode(points))
        assertFalse("a workout without a recorded route", RoutePointStore.moveIn(d, 100L, "Running", 300L, "Running"))
        assertFalse("an edit that keeps start and sport", RoutePointStore.moveIn(d, 200L, "Cycling", 200L, "cycling"))
        assertTrue(File(d, RoutePointStore.fileName(200L, "Cycling")).exists())
        assertFalse(File(d, RoutePointStore.fileName(300L, "Running")).exists())
    }

    @Test
    fun theContextMoveUsesTheStoreTheReadersLoad() {
        RoutePointStore.save(app, 400L, "Running", points)
        assertTrue(RoutePointStore.moveIn(RoutePointStore.dir(app), 400L, "Running", 460L, "Walking"))
        assertNull(RoutePointStore.load(app, 400L, "Running"))
        assertEquals(points, RoutePointStore.load(app, 460L, "Walking"))
    }

    // ---- R5-02 B2: the ledger's tonight reaches the wind-down store from the app, not only from the planner ----

    private fun ledger(needMin: Double, balanceMin: Double) = CoreSleepDebt.Ledger(
        nightCount = 7, onTarget = false, isDebt = balanceMin < 0, deltas = emptyList(), headline = "", tag = "", read = "",
        balanceText = "", needText = "", tone = "", balanceMin = balanceMin, needMin = needMin,
    )

    @Test
    fun theLedgerTonightIsStoredOnceAndClearedWithoutALedger() {
        val store = WindDownStore.from(app)
        store.ledgerTonightMinutes = null
        assertTrue(GooseSleepPlannerLogic.syncLedgerTonight(app, ledger(needMin = 480.0, balanceMin = -45.0)))
        assertEquals("need plus the debt owed", 525, store.ledgerTonightMinutes)
        assertEquals(525, store.tonightMinutes)
        assertFalse("an unchanged ledger writes nothing and reschedules nothing", GooseSleepPlannerLogic.syncLedgerTonight(app, ledger(480.0, -45.0)))
        assertTrue(GooseSleepPlannerLogic.syncLedgerTonight(app, null))
        assertNull(store.ledgerTonightMinutes)
    }

    @Test
    fun todayAndMoreReadTheBedByThePlannerShows() {
        val zone = ZoneId.of("Europe/London")
        val alarm = SmartAlarmStore.from(app)
        alarm.enabled = false
        alarm.targetMinutes = 7 * 60
        alarm.windowMinutes = 30
        WindDownStore.from(app).apply { ledgerTonightMinutes = 8 * 60; tierPercent = 100 }
        val now = ZonedDateTime.of(2026, 12, 8, 19, 0, 0, 0, zone)
        val tonight = GooseSleepPlannerLogic.tonight(app, now.toInstant().toEpochMilli(), zone)
        assertEquals("bed-by is the wake minus tonight's 8 h", ZonedDateTime.of(2026, 12, 8, 23, 0, 0, 0, zone), tonight.bedBy)
        assertEquals(ZonedDateTime.of(2026, 12, 9, 7, 30, 0, 0, zone), tonight.deadline)
        assertFalse(tonight.phoneAlarmOn)
    }

    // ---- R5-02 Round 4 note: a window that already rang is closed ----

    @Test
    fun aWindowWhoseDeadlineRangEarlyIsNoLongerOpen() {
        val zone = ZoneId.of("UTC")
        val at = ZonedDateTime.of(2026, 12, 8, 6, 45, 0, 0, zone)
        val open = requireNotNull(GooseSleepPlannerLogic.openWindowStart(at, 30, emptySet()) { 6 * 60 + 30 })
        val deadlineMs = ZonedDateTime.of(2026, 12, 8, 7, 0, 0, 0, zone).toInstant().toEpochMilli()
        assertTrue("after the smart early fire the planner stops reading `Wake window open · rings by 07:00`", GooseSleepPlannerLogic.rang(open, 30, deadlineMs))
        assertFalse("a fire on another deadline leaves today's window open", GooseSleepPlannerLogic.rang(open, 30, deadlineMs - 86_400_000L))
        assertFalse("nothing fired yet", GooseSleepPlannerLogic.rang(open, 30, 0L))

        // tonight() drops the rung window too: from 06:45 it plans the next morning.
        val alarm = SmartAlarmStore.from(app)
        alarm.enabled = true; alarm.targetMinutes = 6 * 60 + 30; alarm.windowMinutes = 30; alarm.weekdays = emptySet()
        alarm.lastFiredDeadlineMs = deadlineMs
        assertEquals(ZonedDateTime.of(2026, 12, 9, 7, 0, 0, 0, zone), GooseSleepPlannerLogic.tonight(app, at.toInstant().toEpochMilli(), zone).deadline)
        alarm.lastFiredDeadlineMs = 0L
        assertEquals(ZonedDateTime.of(2026, 12, 8, 7, 0, 0, 0, zone), GooseSleepPlannerLogic.tonight(app, at.toInstant().toEpochMilli(), zone).deadline)
        alarm.enabled = false
    }

    // ---- onTrimMemory ----

    @Test
    fun theReadCachesTrimFromRunningLowAndWhenTheUiHides() {
        assertFalse(com.noop.NoopApplication.trimsReadCaches(ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE))
        for (level in listOf(
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW, ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL,
            ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN, ComponentCallbacks2.TRIM_MEMORY_BACKGROUND, ComponentCallbacks2.TRIM_MEMORY_COMPLETE,
        )) assertTrue("level $level trims", com.noop.NoopApplication.trimsReadCaches(level))
    }

    @Test
    fun theApplicationTrimClearsTheSharedCacheEvenBeforeTheRepositoryExists() {
        val shared = com.noop.core.CoreReadCache.shared
        shared.getOrCompute(com.noop.core.CoreReadCache.Key("test", 1L, "UTC", "2026-12-08", "r5-07", "trim")) { "cached" }
        assertTrue(shared.stats().entries > 0)
        val trimmed = object : com.noop.NoopApplication() {}
        trimmed.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
        assertEquals(0, shared.stats().entries)
        val delegate = com.noop.NoopApplication::class.java.getDeclaredField("repository\$delegate").apply { isAccessible = true }
        assertFalse("the trim never builds the repository just to clear it", (delegate.get(trimmed) as Lazy<*>).isInitialized())
    }
}
