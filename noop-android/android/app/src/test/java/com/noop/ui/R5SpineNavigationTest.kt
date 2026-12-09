package com.noop.ui

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import com.noop.ui.biohack.GoosePkTab
import com.noop.widget.GooseWidgetDeepLinks
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * R5-07 discovery spine (DESIGN-SPEC-R5 §7): every `goose://open/` route the widgets, notifications and spec name lands
 * on its page, the dose-due links open Substances on their compound, and a forged or malformed link opens nothing but
 * Today. Also the Momentum doors and Today's evening Sleep door.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class R5SpineNavigationTest {

    /** What GooseRoot does with a link: parse it on the bus, then decode it on the nav side. */
    private fun land(uri: String): GooseRoute? = parseGooseRouteLink(uri)?.let { decodeRoute(it, emptyList()) }

    private fun open(encoded: String) = "goose://open/" + Uri.encode(encoded)

    @Test
    fun everySpineRouteStringOpensItsPage() {
        val expected = mapOf(
            "goals" to GooseRoute.Goals,
            "healthspan" to GooseRoute.Healthspan,
            "sleep_planner" to GooseRoute.SleepPlanner,
            "biohack_lab" to GooseRoute.BiohackLab,
            "settings/wrist-alerts" to GooseRoute.WristAlerts,
            "drilldown\u001Frecovery_detail\u001ED14" to GooseRoute.Drilldown(GooseDrilldownRoute.RecoveryDetail()),
            "body_load_pk\u001FBODY_LOAD_24H" to GooseRoute.BodyLoadPk(GoosePkTab.BODY_LOAD_24H),
            "live_hr_stress" to GooseRoute.LiveHrStress,
            "stress" to GooseRoute.Stress,
            "coach" to GooseRoute.Coach,
            "diagnostics" to GooseRoute.Diagnostics,
            "profile" to GooseRoute.Profile,
            "about" to GooseRoute.About,
        )
        for ((encoded, route) in expected) {
            assertEquals(encoded, route, land(open(encoded)))
            assertEquals("$route encodes to the agreed string", encoded, encodeRoute(route))
        }
    }

    @Test
    fun everyWidgetAndNotificationLinkLandsWhereItSays() {
        assertEquals(GooseRoute.Goals, land(GooseWidgetDeepLinks.goals))
        assertEquals(GooseRoute.Drilldown(GooseDrilldownRoute.RecoveryDetail()), land(GooseWidgetDeepLinks.recovery))
        assertEquals(GooseRoute.LiveHrStress, land(GooseWidgetDeepLinks.liveHr))
        assertEquals(GooseRoute.Stress, land(GooseWidgetDeepLinks.stress))
        assertEquals(GooseRoute.Coach, land(GooseWidgetDeepLinks.coach))
        assertEquals(GooseRoute.BodyLoadPk(GoosePkTab.BODY_LOAD_24H), land(GooseWidgetDeepLinks.substances))
        assertNull("Today stays a shortcut, not a route", parseGooseRouteLink(GooseWidgetDeepLinks.TODAY))
    }

    /** B-01: Doses and Food are docked root tabs, so a link to their default page selects the tab instead of pushing it. */
    @Test
    fun theDefaultDosesAndFoodLinksOpenTheirDockedTabs() {
        assertEquals(GooseRoute.BodyLoadPk(), land("goose://open/doses"))
        assertEquals(GooseRoute.FoodEnergy(), land("goose://open/food"))
        for (uri in listOf("goose://open/doses", "goose://open/food", GooseWidgetDeepLinks.substances)) {
            assertTrue("$uri is linkable", land(uri)?.isLinkable() == true)
        }
        assertEquals(GooseTab.Doses, land(GooseWidgetDeepLinks.substances)?.dockedTab())
        assertEquals(GooseTab.Doses, land("goose://open/doses")?.dockedTab())
        assertEquals(GooseTab.Food, land("goose://open/food")?.dockedTab())
        // A focused or dated page is still pushed over Today, Back arrow and all.
        assertNull(land(GooseWidgetDeepLinks.doseDue("tirzepatide_sc"))?.dockedTab())
        assertNull(GooseRoute.BodyLoadPk(GoosePkTab.MG_OVERLAY_30_90).dockedTab())
        assertNull(GooseRoute.BodyLoadPk(initialEpochDay = 20_795L).dockedTab())
        assertNull(GooseRoute.FoodEnergy(com.noop.ui.nutrition.FoodEnergySegment.ENERGY).dockedTab())
        assertNull(GooseRoute.Goals.dockedTab())
    }

    /** B8: Today's Doses and Food doors select the docked tab instead of pushing a Back-arrow copy over Today. */
    @Test
    fun todaysDosesAndFoodDoorsSelectTheirDockedTabs() {
        val tabs = listOf("app/src/main/java/com/noop/ui/GooseRootTabs.kt", "src/main/java/com/noop/ui/GooseRootTabs.kt")
            .map(::File).first { it.isFile }.readText()
        assertTrue(tabs.contains("onOpenFoodEnergy = { openPage(GooseRoute.FoodEnergy()) }"))
        assertTrue(tabs.contains("onOpenBodyLoadPk = { openPage(GooseRoute.BodyLoadPk()) }"))
        assertTrue(tabs.contains("fun openPage(route: GooseRoute) = route.dockedTab()?.let(onSelectTab) ?: onPush(route)"))
    }

    @Test
    fun aDoseDueLinkOpensSubstancesOnItsCompound() {
        val focused = GooseRoute.BodyLoadPk(GoosePkTab.BODY_LOAD_24H, initialCompoundId = "tirzepatide_sc")
        assertEquals(focused, land(GooseWidgetDeepLinks.doseDue("tirzepatide_sc")))
        assertEquals("the open/ alias the spec names works too", focused, land("goose://open/dose-due/tirzepatide_sc"))
        assertEquals(GooseRoute.BodyLoadPk(GoosePkTab.BODY_LOAD_24H, initialCompoundId = "a b/c"), land(GooseWidgetDeepLinks.doseDue("a b/c")))
        assertNull("no compound, no route", parseGooseRouteLink("goose://shortcut/dose-due/"))
    }

    @Test
    fun forgedOrMalformedLinksNeverCrashAndOpenNothing() {
        val forged = listOf(
            "goose://open/", "goose://open/%", "goose://open/%ZZ%1", "goose://open/hardware_lab", "goose://open/food_day%1F2026-12-03",
            "goose://open/strength_progression%1Fsquat", "goose://open/drilldown%1Fnot_a_drilldown", "goose://open/dose_detail%7C%7C",
            "goose://open/sleep_week%1Fnot-a-day", "goose://open/" + "x".repeat(4096), "goose://open/drilldown%1F%1E%1E%1E",
        )
        for (uri in forged) {
            val route = runCatching { land(uri) }
            assertTrue("$uri must not throw", route.isSuccess)
            assertNull("$uri must open nothing", route.getOrNull())
        }
        for (other in listOf(null, "", "https://example.com/open/goals", "goose://shortcut/nope", "goose://openx/goals")) {
            assertNull(parseGooseRouteLink(other))
        }
    }

    /**
     * A2: a link that decodes is still refused unless it is a page the app links to itself, so a forged day out of
     * range (which LocalDate.ofEpochDay throws on while composing) or a page like Diagnostics never opens.
     */
    @Test
    fun onlyThePagesTheAppLinksToAreLinkable() {
        val refused = listOf(
            "goose://open/sleep_week%1F99999999999999", "goose://open/drilldown%1Fsleep_detail%1E99999999999999",
            "goose://open/diagnostics", "goose://open/settings", "goose://open/live_workout", "goose://open/profile",
            "goose://open/strain_detail%1F99999999999999", "goose://open/dose_detail%7Cd-A%7C99999999999999",
            "goose://open/body_load_pk%1FCALENDAR%1F99999999999999%1F",
            "goose://open/drilldown%1Frecovery_detail%1ED14%1E99999999999999",
        )
        for (uri in refused) {
            val route = land(uri)
            assertTrue("$uri must not be pushed ($route)", route?.isLinkable() != true)
        }
        val emitted = listOf(
            GooseWidgetDeepLinks.goals, GooseWidgetDeepLinks.recovery, GooseWidgetDeepLinks.liveHr, GooseWidgetDeepLinks.stress,
            GooseWidgetDeepLinks.coach, GooseWidgetDeepLinks.substances, GooseWidgetDeepLinks.doseDue("tirzepatide_sc"),
            "goose://open/dose-due/tirzepatide_sc", open("sleep_planner"), open("biohack_lab"), open("settings/wrist-alerts"),
            open("healthspan"),
        )
        for (uri in emitted) assertTrue("$uri is a page the app links to", land(uri)?.isLinkable() == true)
    }

    @Test
    fun theBusHoldsARouteLinkApartFromShortcutsUntilTheStackTakesIt() {
        val bus = GooseDeepLinkBus(SavedStateHandle())
        bus.accept(Intent(Intent.ACTION_VIEW, Uri.parse(GooseWidgetDeepLinks.goals)))
        assertEquals("goals", bus.pendingRoute.value)
        assertNull(bus.pending.value)
        assertTrue(bus.consumeRoute("goals"))
        assertNull(bus.pendingRoute.value)
        assertTrue("taken once", !bus.consumeRoute("goals"))

        bus.accept(Intent(Intent.ACTION_VIEW, Uri.parse(GooseWidgetDeepLinks.TODAY)))
        assertEquals(GooseShortcut.Today, bus.pending.value)
        bus.accept(Intent(Intent.ACTION_MAIN, Uri.parse(GooseWidgetDeepLinks.stress)))
        assertNull("only a VIEW intent is a link", bus.pendingRoute.value)
    }

    @Test
    fun momentumDoorsLandOnTheirPages() {
        assertEquals(GooseRoute.Goals, momentumDestinationRoute("goalJourney", 20_795L))
        assertEquals(GooseRoute.Drilldown(GooseDrilldownRoute.RecoveryDetail()), momentumDestinationRoute("chargeBreakdown", 20_795L))
        assertEquals(GooseRoute.StrainDetail(20_795L), momentumDestinationRoute("plan", 20_795L))
        assertEquals(GooseRoute.LiveWorkout, momentumDestinationRoute("liveSession", 20_795L))
        for (none in listOf("none", null, "somethingNew")) assertNull(momentumDestinationRoute(none, 20_795L))
    }

    @Test
    fun todaysSleepDoorReadsLastNightByDayAndBedByInTheEvening() {
        val zone = java.time.ZoneId.of("Europe/London")
        fun at(day: Int, h: Int, m: Int) = java.time.ZonedDateTime.of(2026, 12, day, h, m, 0, 0, zone)
        val bed = at(8, 22, 40)
        fun open(now: java.time.ZonedDateTime, bedBy: java.time.ZonedDateTime? = bed) = com.noop.ui.today.bedByDoorOpen(now, bedBy)
        assertTrue(!open(at(8, 17, 59)))
        assertTrue(open(at(8, 18, 0)))
        assertTrue(open(at(8, 22, 39)))
        assertTrue("past bed-by the door is Last night again", !open(at(8, 22, 40)))
        assertTrue("01:30 never shows a 22:40 bed-by already gone", !open(at(9, 1, 30)))
        // A bed-by after midnight belongs to the evening before it, and stays open until it passes.
        val late = at(9, 0, 30)
        assertTrue(open(at(8, 23, 50), late))
        assertTrue(open(at(9, 0, 10), late))
        assertTrue(!open(at(9, 0, 31), late))
        assertTrue(!open(at(8, 17, 0), late))
        // A bed-by before 18:00 (a 02:00 wake on a 9 h need) never opens from the evening before, nor that morning.
        val early = at(9, 17, 0)
        assertTrue(!open(at(8, 19, 0), early))
        assertTrue(!open(at(9, 10, 0), early))
        assertTrue("no bed-by, no door", !open(at(8, 19, 0), null))
        assertEquals("Bed by 21:10", com.noop.ui.today.todaySleepDoor(evening = true, bedBy = "21:10"))
        assertEquals("Last night", com.noop.ui.today.todaySleepDoor(evening = false, bedBy = "21:10"))
        assertEquals("no bed-by yet, no evening promise", "Last night", com.noop.ui.today.todaySleepDoor(evening = true, bedBy = null))
    }

    @Test
    fun theRootTabsAreTheDocksTabDoorsAndSleepIsAPushedPage() {
        assertEquals(
            listOf(GooseTab.Today, GooseTab.Doses, GooseTab.Food, GooseTab.Trends, GooseTab.More),
            GooseTab.entries.toList(),
        )
        assertEquals(listOf("Today", "Doses", "Food", "Trends", "More"), GooseDockItem.entries.map { it.label })
        val sleep = GooseRoute.Drilldown(GooseDrilldownRoute.SleepNight(20_795L))
        assertEquals("the Sleep page survives a saved-state round trip", sleep, decodeRoute(encodeRoute(sleep)!!, emptyList()))
    }
}
