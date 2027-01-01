package com.noop.ui

import com.noop.ui.presenter.GooseDockDestination
import com.noop.ui.presenter.GooseTab
import com.noop.ui.presenter.JournalSegment

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import com.noop.ui.biohack.GoosePkTab
import com.noop.ui.presenter.GooseRoute
import com.noop.ui.presenter.decodeRoute
import com.noop.ui.presenter.encodeRoute
import com.noop.widget.GooseWidgetDeepLinks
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
class SpineNavigationTest {

    /** What GooseRoot does with a link: parse it on the bus, then decode it on the nav side. */
    private fun land(uri: String): GooseRoute? = parseGooseRouteLink(uri)?.let { decodeRoute(it, emptyList()) }

    private fun open(encoded: String) = "goose://open/" + Uri.encode(encoded)

    @Test
    fun everySpineRouteStringOpensItsPage() {
        val expected = mapOf(
            "healthspan" to GooseRoute.Healthspan,
            "sleep_planner" to GooseRoute.SleepPlanner,
            "biohack_lab" to GooseRoute.BiohackLab,
            "settings/wrist-alerts" to GooseRoute.WristAlerts,
            "drilldown\u001Frecovery_detail\u001ED14" to GooseRoute.RecoveryDetail(),
            "body_load_pk\u001FBODY_LOAD_24H" to GooseRoute.BodyLoadPk(GoosePkTab.BODY_LOAD_24H),
            "live_hr_stress" to GooseRoute.LiveHrStress,
            "stress" to GooseRoute.Stress,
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
        assertEquals(GooseRoute.RecoveryDetail(), land(GooseWidgetDeepLinks.recovery))
        assertEquals(GooseRoute.LiveHrStress, land(GooseWidgetDeepLinks.liveHr))
        assertEquals(GooseRoute.Stress, land(GooseWidgetDeepLinks.stress))
        assertEquals(GooseRoute.BodyLoadPk(GoosePkTab.BODY_LOAD_24H), land(GooseWidgetDeepLinks.substances))
        assertNull("Today stays a shortcut, not a route", parseGooseRouteLink(GooseWidgetDeepLinks.TODAY))
    }

    /** KS-04: Doses and Food are the Journal tab's two segments, so a link to their default page selects the tab and segment together. */
    @Test
    fun theDefaultDosesAndFoodLinksOpenTheirJournalSegment() {
        assertEquals(GooseRoute.BodyLoadPk(), land("goose://open/doses"))
        assertEquals(GooseRoute.FoodEnergy(), land("goose://open/food"))
        for (uri in listOf("goose://open/doses", "goose://open/food", GooseWidgetDeepLinks.substances)) {
            assertTrue("$uri is linkable", land(uri)?.isLinkable() == true)
        }
        val doses = GooseDockDestination(GooseTab.Journal, JournalSegment.Doses)
        val food = GooseDockDestination(GooseTab.Journal, JournalSegment.Food)
        assertEquals(doses, land(GooseWidgetDeepLinks.substances)?.dockDestination())
        assertEquals(doses, land("goose://open/doses")?.dockDestination())
        assertEquals(food, land("goose://open/food")?.dockDestination())
        // A focused or dated page is still pushed over Today, Back arrow and all.
        assertNull(land(GooseWidgetDeepLinks.doseDue("tirzepatide_sc"))?.dockDestination())
        assertNull(GooseRoute.BodyLoadPk(GoosePkTab.MG_OVERLAY_30_90).dockDestination())
        assertNull(GooseRoute.BodyLoadPk(initialEpochDay = 20_795L).dockDestination())
        assertNull(decodeRoute("food_energy\u001FENERGY", emptyList())?.dockDestination())
        assertNull(
            GooseRoute.FoodEnergy(
                com.noop.ui.presenter.LogicalDay("2026-12-03"),
                com.noop.ui.presenter.FoodChild.LOG,
            ).dockDestination(),
        )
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
            GooseWidgetDeepLinks.recovery, GooseWidgetDeepLinks.liveHr, GooseWidgetDeepLinks.stress,
            GooseWidgetDeepLinks.substances, GooseWidgetDeepLinks.doseDue("tirzepatide_sc"),
            "goose://open/dose-due/tirzepatide_sc", open("sleep_planner"), open("biohack_lab"), open("settings/wrist-alerts"),
            open("healthspan"),
        )
        for (uri in emitted) assertTrue("$uri is a page the app links to", land(uri)?.isLinkable() == true)
    }

    @Test
    fun theBusHoldsEachLinkInOrderUntilTheShellTakesItOnce() {
        val bus = GooseDeepLinkBus(SavedStateHandle())
        bus.accept(Intent(Intent.ACTION_VIEW, Uri.parse(GooseWidgetDeepLinks.stress)))
        val stress = GooseLinkAction.Page("stress").encode()
        assertEquals(listOf(stress), bus.pending.value)
        assertEquals(GooseLinkAction.Page("stress"), bus.consume(stress))
        assertTrue(bus.pending.value.isEmpty())
        assertNull("taken once", bus.consume(stress))

        bus.accept(Intent(Intent.ACTION_VIEW, Uri.parse(GooseWidgetDeepLinks.TODAY)))
        assertEquals(listOf(GooseLinkAction.Shortcut(GooseShortcut.Today).encode()), bus.pending.value)
        bus.accept(Intent(Intent.ACTION_MAIN, Uri.parse(GooseWidgetDeepLinks.stress)))
        assertEquals("only a VIEW intent is a link", 1, bus.pending.value.size)
    }

    @Test
    fun theRootTabsAreTheDocksTabDoorsAndSleepIsAPushedPage() {
        assertEquals(
            listOf(GooseTab.Today, GooseTab.Journal, GooseTab.Trends, GooseTab.More),
            GooseTab.entries.toList(),
        )
        assertEquals(listOf("Today", "Journal", "Trends", "More"), GooseTab.entries.map { it.label })
        assertEquals(listOf("Doses", "Food", "Behaviours"), JournalSegment.entries.map { it.label })
        val sleep = GooseRoute.SleepNight(20_795L)
        assertEquals("the Sleep page survives a saved-state round trip", sleep, decodeRoute(encodeRoute(sleep)!!, emptyList()))
    }
}
