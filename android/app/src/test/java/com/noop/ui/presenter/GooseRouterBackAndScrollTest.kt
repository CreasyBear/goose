package com.noop.ui.presenter

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import com.noop.NoopApplication
import com.noop.ProcessWriterAdmission
import com.noop.ui.GooseDeepLinkBus
import com.noop.ui.GooseLinkAction
import com.noop.ui.GooseShortcut
import com.noop.ui.decodeExternalRoute
import com.noop.domain.GooseChartRange
import com.noop.ui.dockDestination
import com.noop.ui.isLinkable
import com.noop.ui.resolveGooseLink
import com.noop.ui.today.GooseSampleSandbox
import com.noop.ui.trends.GooseMetricKey
import com.noop.widget.GooseWidgetDeepLinks
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class GooseRouterBackAndScrollTest {

    /** DOSES-045: a system kill brings back the Log sheet that was open, on its day and compound. */
    @Test
    fun anOpenLogSheetSurvivesASystemKill() {
        val day = LocalDate.of(2026, 11, 24).toEpochDay()
        val saver = GooseRouter.saver { emptyList() }
        fun afterKill(router: GooseRouter): GooseRouter {
            val saved = requireNotNull(with(saver) { androidx.compose.runtime.saveable.SaverScope { true }.save(router) })
            return requireNotNull(saver.restore(saved))
        }
        val router = GooseRouter()
        router.push(GooseRoute.Timeline36h(day))
        router.openCapture(CaptureMode.Dose, day, compoundId = "caffeine")
        val restored = afterKill(router)
        assertEquals(router.modal, restored.modal)
        assertEquals("the pages under it are untouched", GooseRoute.Timeline36h(day), restored.topRoute)

        router.openCapture(
            CaptureMode.Food, day,
            foodRequest = com.noop.ui.capture.FoodCaptureLaunch(mealSlot = "lunch", atEpochSec = 1_764_000_000L),
        )
        assertEquals(router.modal, afterKill(router).modal)
        router.dismissModal()
        assertNull(afterKill(router).modal)
    }

    /** SHELL-021: a night after the app was closed on today, it opens on the new day. A past day it was left on stays. */
    @Test
    fun afterANightAwayTodayIsTheNewDay() {
        val zone = java.time.ZoneId.systemDefault()
        val monday = LocalDate.of(2026, 11, 23)
        fun atNoon(day: LocalDate) = day.atTime(12, 0).atZone(zone).toInstant()
        val saver = GooseRouter.saver { emptyList() }
        fun reopenedNextDay(router: GooseRouter): GooseRouter {
            val saved = com.noop.domain.GooseSessionClocks.withScoped(com.noop.domain.GooseSessionClocks.fixed(atNoon(monday), zone)) {
                requireNotNull(with(saver) { androidx.compose.runtime.saveable.SaverScope { true }.save(router) })
            }
            return com.noop.domain.GooseSessionClocks.withScoped(com.noop.domain.GooseSessionClocks.fixed(atNoon(monday.plusDays(1)), zone)) { requireNotNull(saver.restore(saved)) }
        }
        val onToday = GooseRouter(initialEpochDay = monday.toEpochDay()).apply { openCapture(CaptureMode.Food) }
        val restored = reopenedNextDay(onToday)
        assertEquals(monday.plusDays(1), restored.selectedDate)
        assertEquals("the open sheet logs to the new day too", monday.plusDays(1).toEpochDay(), (restored.modal as GooseModal.Capture).epochDay)
        assertEquals(monday.minusDays(3), reopenedNextDay(GooseRouter(initialEpochDay = monday.minusDays(3).toEpochDay())).selectedDate)
    }

    /** SHARED-033, RECOVERY-037: a page without a day of its own is about the day of the page it was opened from. */
    @Test
    fun aPageOpenedFromAnotherDayStaysOnThatDay() {
        val shared = LocalDate.of(2026, 11, 24)
        val past = shared.minusDays(5)
        val router = GooseRouter(initialEpochDay = shared.toEpochDay())
        router.push(GooseRoute.Health)
        assertEquals("from the root it is the shared day", shared, router.pageDate(router.topEntry?.first))
        router.pop()

        router.push(GooseRoute.RecoveryDetail(anchorEpochDay = past.toEpochDay()))
        router.push(GooseRoute.Health)
        router.push(GooseRoute.LiveHrStress)
        router.push(GooseRoute.Stress)
        assertEquals("three pages deep", past, router.pageDate(router.topEntry?.first))
        router.pop(); router.pop()
        assertEquals("and after Back", past, router.pageDate(router.topEntry?.first))
        assertEquals(shared, router.pageDate(null))
    }

    @Test
    fun backOrderDismissesModalThenPopsStackThenReturnsToTodayAndOnlyExitsAtRootToday() {
        val router = GooseRouter()
        val nov24 = LocalDate.of(2026, 11, 24).toEpochDay()

        // Move to Trends, push deep stack including new Timeline36h & RrOscilloscope, then open Capture modal.
        router.selectDoor(GooseDoor.Trends)
        router.push(GooseRoute.Timeline36h(nov24))
        router.push(GooseRoute.RrOscilloscope(nov24, hourOffset = -1))
        router.openCapture(CaptureMode.Dose, nov24)

        assertTrue(router.shouldInterceptBack())
        // 1. Back dismisses modal first without popping stack.
        assertTrue(router.handleBack())
        assertNull(router.modal)
        assertEquals(2, router.stack.size)

        // 2. Back pops RrOscilloscope -> Timeline36h -> empty stack.
        assertTrue(router.handleBack())
        val restored = GooseRoute.Timeline36h(nov24, hourOffset = -1)
        assertEquals(restored, router.topRoute)
        assertEquals(GooseRoute.RrOscilloscope(nov24, hourOffset = -1), restored.hour(null))
        val newAnchor = LocalDate.ofEpochDay(nov24).atTime(10, 0).toEpochSecond(java.time.ZoneOffset.UTC)
        assertEquals(GooseRoute.RrOscilloscope(nov24, hourOffset = 0, anchorEpochSec = newAnchor), restored.hour(newAnchor))
        assertTrue(router.handleBack())
        assertTrue(router.stack.isEmpty())

        // 3. Back on Trends door returns to Today door.
        assertEquals(GooseDoor.Trends, router.door)
        assertTrue(router.handleBack())
        assertEquals(GooseDoor.Today, router.door)

        // 4. At Today root with empty stack & no modal, Back releases to Android platform (returns false).
        assertFalse(router.shouldInterceptBack())
        assertFalse(router.handleBack())
    }

    @Test
    fun doorSwitchAndRoutePushPreserveHoistedLazyListStatesPerDoor() {
        val router = GooseRouter()
        val todayList = router.listStateFor(GooseDoor.Today)
        val journalDosesList = router.listStateFor(GooseDoor.Journal, JournalSegment.Doses)
        val journalFoodList = router.listStateFor(GooseDoor.Journal, JournalSegment.Food)
        val trendsList = router.listStateFor(GooseDoor.Trends)
        val moreList = router.listStateFor(GooseDoor.More)

        // Hoisted LazyListState instances survive door switches and stacked route pushes.
        router.selectDoor(GooseDoor.Journal)
        router.push(GooseRoute.DoseDetail("dose-1", router.selectedEpochDay))
        router.pop()
        router.selectDoor(GooseDoor.Trends)
        router.selectDoor(GooseDoor.More)
        router.selectDoor(GooseDoor.Today)

        assertSame(todayList, router.listStateFor(GooseDoor.Today))
        assertSame(journalDosesList, router.listStateFor(GooseDoor.Journal, JournalSegment.Doses))
        assertSame(journalFoodList, router.listStateFor(GooseDoor.Journal, JournalSegment.Food))
        assertSame(trendsList, router.listStateFor(GooseDoor.Trends))
        assertSame(moreList, router.listStateFor(GooseDoor.More))

        // Re-tapping an active door clears any pushed stack and bumps reselectSignal.
        router.selectDoor(GooseDoor.Journal)
        router.push(GooseRoute.DoseDetail("dose-2", router.selectedEpochDay))
        val before = router.reselectSignal
        assertFalse(router.selectDoor(GooseDoor.Journal))
        assertTrue(router.stack.isEmpty())
        assertEquals(before + 1, router.reselectSignal)
    }

    @Test
    fun dockPlusOrbOpensConsistentCaptureModalAndSharesCanonicalSelectedDate() {
        val router = GooseRouter()
        val stepped = router.selectedDate.minusDays(2)
        router.selectDate(stepped)

        // Today `+` opens Capture(Dose) on the canonical selectedDate.
        router.openDockCapture(gooseDockCapture(router.dock, hasPushedRoute = false))
        assertEquals(GooseModal.Capture(CaptureMode.Dose, stepped.toEpochDay()), router.modal)
        router.dismissModal()

        // Journal -> Doses `+` opens Capture(Dose) on the exact same date; Food opens Capture(Food).
        router.selectDoor(GooseDoor.Journal)
        router.openDockCapture(gooseDockCapture(router.dock, hasPushedRoute = false))
        assertEquals(GooseModal.Capture(CaptureMode.Dose, stepped.toEpochDay()), router.modal)
        router.dismissModal()

        router.selectJournalSegment(JournalSegment.Food)
        assertEquals(GooseDockCapture.JournalFood, gooseDockCapture(router.dock, hasPushedRoute = false))
        router.openDockCapture(gooseDockCapture(router.dock, hasPushedRoute = false))
        assertEquals(GooseModal.Capture(CaptureMode.Food, stepped.toEpochDay()), router.modal)
    }

    @Test
    fun externalDeepLinksRoundTripAndForgedLinksStayRefused() {
        val linkableRoutes = listOf(
            GooseRoute.RecoveryDetail(),
            GooseRoute.SleepPlanner,
            GooseRoute.BiohackLab,
            GooseRoute.WristAlerts,
            GooseRoute.Stress,
            GooseRoute.LiveHrStress,
            GooseRoute.Healthspan,
            GooseRoute.FoodEnergy(),
            requireNotNull(decodeRoute("food_energy\u001FENERGY", emptyList())),
            GooseRoute.BodyLoadPk(),
        )
        for (route in linkableRoutes) {
            val encoded = requireNotNull(encodeRoute(route))
            assertTrue("$route must round-trip cleanly as external link", route.isLinkable())
            assertEquals(route, decodeExternalRoute(encoded))
            val uri = GooseWidgetDeepLinks.open(route)
            val action = resolveGooseLink(uri)
            if (route.dockDestination() != null) {
                assertEquals(GooseLinkAction.DockTarget(route.dockDestination()!!), action)
            } else {
                assertEquals(GooseLinkAction.Page(encoded), action)
            }
        }

        // Shortcuts + widget links round-trip cleanly through GooseDeepLinkBus.
        val bus = GooseDeepLinkBus(SavedStateHandle())
        bus.accept(Intent(Intent.ACTION_VIEW, Uri.parse("goose://shortcut/dose")))
        bus.accept(Intent(Intent.ACTION_VIEW, Uri.parse(GooseWidgetDeepLinks.recovery)))
        val pending = bus.pending.value
        assertEquals(2, pending.size)
        assertEquals(GooseLinkAction.Shortcut(GooseShortcut.Dose), bus.consume(pending[0]))
        assertEquals(
            GooseLinkAction.Page(encodeRoute(GooseRoute.RecoveryDetail())!!),
            bus.consume(pending[1]),
        )

        // Forged, out-of-range, or dated routes resolve to Today shortcut only (never pushed).
        val todayShortcut = GooseLinkAction.Shortcut(GooseShortcut.Today)
        assertEquals(todayShortcut, resolveGooseLink("goose://open/body_load_pk%1FBODY_LOAD_24H%1F999999999%1F"))
        assertEquals(todayShortcut, resolveGooseLink("goose://open/settings"))
        assertEquals(todayShortcut, resolveGooseLink("goose://open/diagnostics"))
        assertNull(decodeExternalRoute("food_energy\u001FBOGUS"))
    }

    @Test
    fun sampleModeNavigatesAllFourDoorsWithPopulatedFixtureAndZeroLiveWrites(): Unit = runBlocking {
        val admission = ProcessWriterAdmission()
        val sandbox = GooseSampleSandbox(admission)
        val anchor = LocalDate.of(2026, 12, 16)
        sandbox.enter(anchor)

        val router = GooseRouter(initialEpochDay = anchor.toEpochDay())
        // All 4 root doors are open in Sample Mode.
        for (door in GooseDoor.entries) {
            router.selectDoor(door)
            assertEquals(door, router.door)
        }

        // Sample analytical drilldowns & circadian routes push cleanly in Sample Mode.
        val sampleRoutes = listOf(
            GooseRoute.RecoveryDetail(),
            GooseRoute.SleepNight(anchor.toEpochDay()),
            GooseRoute.Timeline36h(anchor.toEpochDay()),
            GooseRoute.RrOscilloscope(anchor.toEpochDay()),
            GooseRoute.MetricHistory(GooseMetricKey.Hrv, GooseChartRange.D30, anchor.toEpochDay()),
            GooseRoute.BodyLoadPk(),
            GooseRoute.FoodEnergy(),
        )
        for (route in sampleRoutes) {
            assertTrue("Expected $route to push in Sample Mode", router.push(route, sampleActive = true))
        }

        // Live-only hardware/prefs/backup routes stay gated in Sample Mode.
        for (blocked in listOf(GooseRoute.Profile, GooseRoute.Settings, GooseRoute.LocalBackupExport, GooseRoute.Devices, GooseRoute.StrapHub)) {
            var blockedNotified = false
            assertFalse(router.push(blocked, sampleActive = true) { blockedNotified = true })
            assertTrue(blockedNotified)
        }

        // Fixture is richly populated across 90 days + workouts + PK + Food with ZERO live DB writes admitted.
        val fixture = sandbox.fixture(anchor)
        assertEquals(90, fixture.days.size)
        assertNotNull(fixture.dayFor(anchor)?.hrv)
        assertTrue(fixture.workouts.isNotEmpty())
        assertTrue(fixture.biohackStore.listAllDoses().isNotEmpty())
        assertFalse(fixture.anchorRecord.foodDay.meals.isEmpty())
        val startDaySec = anchor.atStartOfDay(fixture.zone).toEpochSecond()
        val endDaySec = anchor.plusDays(1).atStartOfDay(fixture.zone).toEpochSecond()
        assertTrue(fixture.heartRateInRange(startDaySec, endDaySec).isNotEmpty())

        var liveExecuted = false
        val result = sandbox.admitLiveWrite { liveExecuted = true; Unit }
        assertTrue(result is ProcessWriterAdmission.AdmissionResult.RejectedSampleMode)
        assertFalse(liveExecuted)
        sandbox.exit()
    }
}
