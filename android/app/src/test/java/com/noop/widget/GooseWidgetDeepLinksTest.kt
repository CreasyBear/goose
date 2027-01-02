package com.noop.widget

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import com.noop.ProcessWriterAdmission
import com.noop.ui.GooseDeepLinkBus
import com.noop.ui.GooseLinkAction
import com.noop.ui.GooseShortcut
import com.noop.ui.MainActivity
import com.noop.ui.biohack.GoosePkTab
import com.noop.ui.parseGooseShortcut
import com.noop.ui.presenter.GooseDockDestination
import com.noop.ui.presenter.GooseRoute
import com.noop.ui.presenter.JournalSegment
import com.noop.ui.presenter.decodeRoute
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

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
        assertEquals(GooseRoute.RecoveryDetail(), decodeOpen(GooseWidgetDeepLinks.recovery))
        assertEquals(GooseRoute.LiveHrStress, decodeOpen(GooseWidgetDeepLinks.liveHr))
        assertEquals(GooseRoute.Stress, decodeOpen(GooseWidgetDeepLinks.stress))
        assertEquals(GooseRoute.BodyLoadPk(GoosePkTab.BODY_LOAD_24H), decodeOpen(GooseWidgetDeepLinks.substances))
        assertEquals(GooseShortcut.Today, parseGooseShortcut(GooseWidgetDeepLinks.TODAY))
    }

    /** The control-character separators survive as escapes, never raw bytes in the URI. */
    @Test
    fun `separators are percent-encoded`() {
        assertEquals("goose://open/drilldown%1Frecovery_detail%1ED14", GooseWidgetDeepLinks.recovery)
        assertEquals("goose://open/body_load_pk%1FBODY_LOAD_24H", GooseWidgetDeepLinks.substances)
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

    @Test fun logOnlyOpensCaptureAndKeepsItsDisplayedGeneration() {
        val app: Application = RuntimeEnvironment.getApplication()
        val intent = GooseWidgetDeepLinks.intent(app, GooseWidgetDeepLinks.LOG_DOSE, 7L)
        assertEquals(GooseShortcut.Dose, parseGooseShortcut(checkNotNull(intent.dataString)))
        assertEquals(7L, intent.getLongExtra("generation", -1L))
        assertEquals(setOf("generation"), intent.extras!!.keySet())
        assertTrue(!intent.filterEquals(GooseWidgetDeepLinks.intent(app, GooseWidgetDeepLinks.LOG_DOSE, 8L)))
    }

    /** No widget may fall back to opening the bare root: each tap intent routes through GooseDeepLinkBus to its own destination. */
    @Test
    fun `every widget taps through its own link`() {
        val app: Application = RuntimeEnvironment.getApplication()
        val scratchDir = Files.createTempDirectory("goose-widget-links").toFile()
        try {
            val admission = ProcessWriterAdmission().apply { openStartupBarrier() }
            val generation = admission.currentGeneration()
            val bus = GooseDeepLinkBus(SavedStateHandle()).apply {
                attach(scratchDir, admission)
                unlocked.value = false
            }

            val widgetLinks = listOf(
                GooseWidgetDeepLinks.recovery to GooseRoute.RecoveryDetail(),
                GooseWidgetDeepLinks.liveHr to GooseRoute.LiveHrStress,
                GooseWidgetDeepLinks.stress to GooseRoute.Stress,
                GooseWidgetDeepLinks.substances to GooseRoute.BodyLoadPk(GoosePkTab.BODY_LOAD_24H),
                GooseWidgetDeepLinks.doseDue("tirzepatide_sc") to
                    GooseRoute.BodyLoadPk(GoosePkTab.BODY_LOAD_24H, initialCompoundId = "tirzepatide_sc"),
            )

            val deliveredRoutes = mutableListOf<GooseLinkAction>()
            for ((uri, expectedRoute) in widgetLinks) {
                // Deliver while locked, then unlock and consume through the real receiving host dispatcher.
                bus.unlocked.value = false
                bus.accept(GooseWidgetDeepLinks.intent(app, uri, generation))
                assertEquals("Queued link must wait while locked ($uri)", 1, bus.pending.value.size)
                bus.unlocked.value = true
                val action = checkNotNull(bus.consume(bus.pending.value.single()))
                if (uri == GooseWidgetDeepLinks.substances) {
                    // The installed Body Load URI now selects Doses in Journal. A specific compound still opens a page.
                    assertEquals(expectedRoute, decodeOpen(uri))
                    assertEquals(GooseLinkAction.DockTarget(GooseDockDestination.journal(JournalSegment.Doses)), action)
                } else {
                    assertTrue("Expected Page action for $uri, got $action", action is GooseLinkAction.Page)
                    assertEquals(expectedRoute, decodeRoute((action as GooseLinkAction.Page).encodedRoute, emptyList()))
                }
                deliveredRoutes += action
            }
            assertEquals("Each widget link must arrive at a distinct route", widgetLinks.size, deliveredRoutes.distinct().size)

            // Compact widget (`TODAY`) and dose-capture shortcut (`LOG_DOSE`) deliver distinct Shortcut actions.
            bus.accept(GooseWidgetDeepLinks.intent(app, GooseWidgetDeepLinks.TODAY, generation))
            assertEquals(GooseLinkAction.Shortcut(GooseShortcut.Today), bus.consume(bus.pending.value.single()))

            bus.accept(GooseWidgetDeepLinks.intent(app, GooseWidgetDeepLinks.LOG_DOSE, generation))
            assertEquals(GooseLinkAction.Shortcut(GooseShortcut.Dose), bus.consume(bus.pending.value.single()))

            // Negative control: pass unsupported, non-Goose, stale-generation, and protected internal routes (`diagnostics`)
            // to the same receiving dispatcher. Non-Goose and stale intents leave the stack untouched; a forged protected
            // `goose://open/diagnostics` URI is downgraded to Today and never reveals `GooseRoute.Diagnostics`.
            bus.accept(GooseWidgetDeepLinks.intent(app, "https://example.invalid/not-goose", generation))
            assertTrue("Non-Goose URI must be ignored without mutating queue", bus.pending.value.isEmpty())

            bus.accept(GooseWidgetDeepLinks.intent(app, GooseWidgetDeepLinks.stress, generation + 99L))
            assertTrue("Mismatched generation intent must be rejected", bus.pending.value.isEmpty())

            bus.accept(GooseWidgetDeepLinks.intent(app, "goose://open/diagnostics", generation))
            val downgraded = bus.consume(bus.pending.value.single())
            assertEquals(
                "Protected route must never be exposed by external widget dispatcher",
                GooseLinkAction.Shortcut(GooseShortcut.Today),
                downgraded,
            )
            assertNull(decodeRoute("unsupported_unknown_route", emptyList()))
        } finally {
            scratchDir.deleteRecursively()
        }
    }
}
