package com.noop.widget

import android.app.Application
import android.content.Intent
import android.net.Uri
import com.noop.ui.GooseDrilldownRoute
import com.noop.ui.GooseRoute
import com.noop.ui.GooseShortcut
import com.noop.ui.MainActivity
import com.noop.ui.biohack.GoosePkTab
import com.noop.ui.decodeRoute
import com.noop.ui.parseGooseShortcut
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * The widget half of the deep-link contract with the R5 spine: every widget tap is
 * `goose://open/<Uri.encode(encodeRoute(route))>`, and reading it back the way the spine will (strip the
 * prefix, decode, [decodeRoute]) lands on the intended screen with nothing lost in the URI.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class GooseWidgetDeepLinksTest {

    private fun decodeOpen(uri: String): GooseRoute? {
        assertTrue("$uri must use the open contract", uri.startsWith(GooseWidgetDeepLinks.OPEN_PREFIX))
        val viaDecode = Uri.decode(uri.removePrefix(GooseWidgetDeepLinks.OPEN_PREFIX))
        // A parsed Uri's path must agree, so a receiver reading `intent.data.path` gets the same route.
        assertEquals(viaDecode, Uri.parse(uri).path!!.removePrefix("/"))
        return decodeRoute(viaDecode, emptyList())
    }

    @Test
    fun `each widget link decodes to its own destination`() {
        assertEquals(GooseRoute.Drilldown(GooseDrilldownRoute.RecoveryDetail()), decodeOpen(GooseWidgetDeepLinks.recovery))
        assertEquals(GooseRoute.LiveHrStress, decodeOpen(GooseWidgetDeepLinks.liveHr))
        assertEquals(GooseRoute.Stress, decodeOpen(GooseWidgetDeepLinks.stress))
        assertEquals(GooseRoute.Coach, decodeOpen(GooseWidgetDeepLinks.coach))
        assertEquals(GooseRoute.BodyLoadPk(GoosePkTab.BODY_LOAD_24H), decodeOpen(GooseWidgetDeepLinks.substances))
        assertEquals(GooseShortcut.Today, parseGooseShortcut(GooseWidgetDeepLinks.TODAY))
    }

    /** The control-character separators survive as escapes, never raw bytes in the URI. */
    @Test
    fun `separators are percent-encoded`() {
        assertEquals("goose://open/drilldown%1Frecovery_detail%1ED14", GooseWidgetDeepLinks.recovery)
        assertEquals("goose://open/body_load_pk%1FBODY_LOAD_24H", GooseWidgetDeepLinks.substances)
    }

    /** Goals has no route until the spine adds one; the widget emits the agreed string so that route decodes it. */
    @Test
    fun `goals uses the agreed route string`() {
        assertEquals("goose://open/goals", GooseWidgetDeepLinks.goals)
        assertEquals("goals", Uri.decode(GooseWidgetDeepLinks.goals.removePrefix(GooseWidgetDeepLinks.OPEN_PREFIX)))
    }

    @Test
    fun `dose-due shortcut carries the compound id losslessly`() {
        val uri = GooseWidgetDeepLinks.doseDue("tirzepatide_sc")
        assertEquals("goose://shortcut/dose-due/tirzepatide_sc", uri)
        assertEquals("a b/c", Uri.parse(GooseWidgetDeepLinks.doseDue("a b/c")).lastPathSegment)
    }

    @Test
    fun `intent is an explicit view of MainActivity`() {
        val intent = GooseWidgetDeepLinks.intent(RuntimeEnvironment.getApplication(), GooseWidgetDeepLinks.stress)
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals(MainActivity::class.java.name, intent.component?.className)
        assertEquals(GooseWidgetDeepLinks.stress, intent.dataString)
    }

    /** No widget may fall back to opening the bare root: each one taps through its own link. */
    @Test
    fun `every widget taps through its own link`() {
        val dir = listOf("src/main/java/com/noop/widget", "app/src/main/java/com/noop/widget").map(::File).first { it.isDirectory }
        val expected = mapOf(
            "NoopGlanceWidget.kt" to "GooseWidgetDeepLinks.recovery",
            "NoopCompactGlanceWidget.kt" to "GooseWidgetDeepLinks.TODAY",
            "HrGlanceWidget.kt" to "GooseWidgetDeepLinks.liveHr",
            "StressGlanceWidget.kt" to "GooseWidgetDeepLinks.stress",
            "CoachBriefGlanceWidget.kt" to "GooseWidgetDeepLinks.coach",
            "GoalsGlanceWidget.kt" to "GooseWidgetDeepLinks.goals",
        )
        for ((file, link) in expected) {
            val src = File(dir, file).readText()
            assertTrue("$file must tap through $link", src.contains(link))
            assertTrue("$file must not open the bare root", !src.contains("actionStartActivity<MainActivity>()"))
        }
    }
}
