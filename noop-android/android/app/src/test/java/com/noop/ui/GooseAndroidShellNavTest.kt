package com.noop.ui

import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import com.noop.biohack.format.GooseFormatter
import com.noop.domain.LogicalDay
import com.noop.domain.logicalDay
import com.noop.domain.logicalDayNow
import com.noop.domain.GooseChartRange
import com.noop.domain.LOCAL_BACKUP_FILE_SUFFIX
import com.noop.ui.presenter.GooseDockCapture
import com.noop.ui.presenter.GooseDockDestination
import com.noop.ui.presenter.GooseTab
import com.noop.ui.presenter.JournalSegment
import com.noop.ui.presenter.gooseDockCapture

import android.app.Application
import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Parcel
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.SaverScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.noop.TestBleApplication
import com.noop.core.CoreGoose
import com.noop.data.CoreReadPoint
import com.noop.ui.biohack.GoosePkTab
import com.noop.ui.trends.DOOR3_INSTRUMENT_TAG
import com.noop.ui.trends.GooseMetricKey
import com.noop.ui.trends.GooseMetricSeriesLoader
import com.noop.ui.designsystem.Action
import com.noop.ui.designsystem.BarMode
import com.noop.ui.designsystem.GOOSE_DOCK_CAPTURE_TAG
import com.noop.ui.designsystem.GooseBar
import com.noop.ui.designsystem.GooseDockClearance
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.components.GOOSE_HEADER_DAY_TAG
import com.noop.ui.designsystem.gooseDockClearance
import com.noop.ui.device.GooseSourceId
import com.noop.ui.presenter.CaptureMode
import com.noop.ui.presenter.GooseDoor
import com.noop.ui.presenter.GooseModal
import com.noop.ui.presenter.GooseRoute
import com.noop.ui.presenter.GooseRouter
import com.noop.ui.presenter.namedEpochDay
import com.noop.domain.GooseSessionClocks
import com.noop.ui.presenter.GooseStackEntry
import com.noop.ui.presenter.ROOT_TABS_STATE_KEY
import com.noop.ui.presenter.decodeEntry
import com.noop.ui.presenter.decodeRoute
import com.noop.ui.presenter.encodeEntry
import com.noop.ui.presenter.encodeRoute
import com.noop.ui.presenter.followToday
import com.noop.ui.device.GooseSourceList
import com.noop.ui.device.gooseSources
import com.noop.ui.glossary.GooseGlossaryBoundaryTest
import com.noop.ui.journal.JOURNAL_SEGMENTS_TAG
import com.noop.ui.journal.JournalHost
import com.noop.ui.journal.LocalJournalTabs
import com.noop.widget.GooseWidgetDeepLinks
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.ConcurrentLinkedQueue
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

// The explorer reads each daily series before asking goose.trends for a snapshot. On the JVM
// read.series fails without JNI, which the explorer correctly treats as a failed load.
@Implements(GooseMetricSeriesLoader::class, isInAndroidSdk = false)
class EmptyTrendsDaySeries {
    @Implementation
    suspend fun loadDayPoints(
        context: Context,
        viewModel: AppViewModel,
        metric: GooseMetricKey,
        anchorDate: LocalDate,
        revision: Long,
        zone: ZoneId,
        days: Long,
    ): List<CoreReadPoint> = emptyList()
}

/**
 * R2-02 Android shell (`KS-04`, `KS-12`, `M1` #21/#22/#23): the four-door dock and its contextual capture trigger, the
 * sticky Journal host, atomic deep links and the source rows. Each area carries a control that fails
 * when the thing it guards is broken, so no assertion here passes by default.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h800dp-xhdpi")
class GooseAndroidShellNavTest {
    init {
        // The Compose 1.6 test rule waits for pending global writes before installing its frame clock.
        Snapshot.sendApplyNotifications()
    }

    private val compose = createComposeRule()
    private val viewModels = ViewModelStoreRule()
    private val shellApp = lazy {
        Instrumentation.newApplication(TestBleApplication::class.java, RuntimeEnvironment.getApplication()) as TestBleApplication
    }

    // Robolectric owns the plain Application. The extra app can register its own store host
    // during AppViewModel construction, so terminate it after Compose and the ViewModels.
    private val appLifetime = object : ExternalResource() {
        override fun after() {
            if (shellApp.isInitialized()) shellApp.value.onTerminate()
        }
    }

    @get:Rule val shellRules: RuleChain = RuleChain.outerRule(appLifetime).around(viewModels).around(compose)

    private val doorLabels = listOf("Today", "Journal", "Trends", "More")

    @Test
    fun workoutAnchorUsesTheSessionZoneAcrossTheFourAmBoundary() {
        val instant = java.time.Instant.parse("2026-05-01T02:00:00Z")
        val workout = GooseRoute.Workout("strap", "manual", "Cycling", instant.epochSecond, instant.epochSecond + 900)
        fun anchor(zone: String) = GooseSessionClocks.withScoped(GooseSessionClocks.fixed(instant, ZoneId.of(zone))) {
            workout.namedEpochDay
        }
        assertEquals(LocalDate.of(2026, 4, 30).toEpochDay(), anchor("UTC"))
        assertEquals(LocalDate.of(2026, 5, 1).toEpochDay(), anchor("Australia/Perth"))
    }

    @Test
    fun workoutModalsRestoreOnlyAgainstTheirOwnEntry() {
        val saver = GooseRouter.saver { emptyList() }
        val scope = object : SaverScope { override fun canBeSaved(value: Any) = true }
        val router = GooseRouter()
        fun restored() = checkNotNull(saver.restore(checkNotNull(with(saver) { scope.save(router) })))
        for (modal in listOf(GooseModal.StartWorkout, GooseModal.ManualWorkout)) {
            router.openModal(modal)
            assertEquals(modal, restored().modal)
        }
        router.push(GooseRoute.Workout("strap", "manual", "Cycling", 100L, 200L))
        val edit = GooseModal.EditWorkout(checkNotNull(router.topEntry).first)
        router.openModal(edit)
        assertEquals(edit, restored().modal)
        router.push(GooseRoute.Workout("strap", "manual", "Cycling", 300L, 400L))
        assertNull(restored().modal)
        router.push(GooseRoute.Journal)
        router.openModal(GooseModal.EditWorkout(checkNotNull(router.topEntry).first))
        assertNull(restored().modal)
    }

    // ---- 1. Dock geometry ------------------------------------------------------------------------------------

    private fun door(label: String) = compose.onNode(hasText(label) and hasClickAction())

    /** Each door's clickable width in dp, read from the laid-out semantics node. */
    private fun measuredDoorWidthsDp(): List<Float> = doorLabels.map { label ->
        val node = door(label).fetchSemanticsNode()
        node.size.width / node.layoutInfo.density.density
    }

    private fun doorsUnderFloor(widthsDp: List<Float>): List<Float> =
        widthsDp.filter { it < 68f }

    private fun rootWidthDp(): Float {
        val root = compose.onRoot().fetchSemanticsNode()
        return root.size.width / root.layoutInfo.density.density
    }

    @androidx.compose.runtime.Composable
    private fun CoreDockBar(
        selected: GooseTab,
        captureLabel: String?,
        modifier: Modifier = Modifier,
        onCapture: () -> Unit = {},
    ) {
        val doors = remember {
            GooseDoor.entries.map { door -> BarMode.Door(BarMode.Destination.valueOf(door.name), Action(door.name, door.label)) }
        }
        GooseBar(
            BarMode.Dock(doors, selected.name, captureLabel?.let { Action("capture", it) }),
            null,
            {},
            {},
            modifier = modifier,
        ) { event ->
            if (event.id == "capture") onCapture()
        }
    }

    private fun setDock(tab: GooseTab, captureLabel: String?, fontScale: Float = 1f, onCapture: () -> Unit = {}) {
        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale)) {
                GooseTheme {
                    Box(Modifier.fillMaxSize()) {
                        CoreDockBar(selected = tab, captureLabel = captureLabel, onCapture = onCapture)
                    }
                }
            }
        }
        compose.waitForIdle()
    }

    private fun assertDockMeetsTheFloorAt360dp() {
        assertEquals("the viewport under test is 360 dp wide", 360f, rootWidthDp(), 0.5f)
        val widths = measuredDoorWidthsDp()
        assertEquals("four doors", 4, widths.size)
        assertEquals("no door under 68 dp: $widths", emptyList<Float>(), doorsUnderFloor(widths))
        val doors = doorLabels.map { door(it).fetchSemanticsNode() }
        val density = doors.first().layoutInfo.density
        val capture = compose.onNodeWithTag(GOOSE_DOCK_CAPTURE_TAG).assertHasClickAction().fetchSemanticsNode()
        val captureFloor = with(density) { 48.dp.roundToPx() }
        assertTrue("capture trigger is ${capture.size}", capture.size.width >= captureFloor && capture.size.height >= captureFloor)
        assertEquals("the trigger is exactly 48 dp wide", 48f, capture.size.width / density.density, 0.5f)
        // Left to right (four doors inside the pill, then the capture trigger), nothing overlaps or leaves the viewport.
        val boxes = (doors + capture).map { it.boundsInRoot }
        boxes.zipWithNext().forEach { (a, b) -> assertTrue("$a must end before $b starts", a.right <= b.left + 0.01f) }
        val root = compose.onRoot().fetchSemanticsNode().boundsInRoot
        assertTrue("dock stays inside the viewport", boxes.first().left >= root.left && boxes.last().right <= root.right)
        for (node in doors) {
            assertTrue("a door is at least 48 dp tall", node.size.height >= captureFloor)
            assertTrue("touch bounds cover the door", node.touchBoundsInRoot.width >= node.size.width)
        }
    }

    @Test
    fun at360dpEveryDoorIsAtLeast68dpWideBesideThe48dpCaptureTrigger() {
        setDock(GooseTab.Today, captureLabel = GooseDockCapture.Today.label)
        assertDockMeetsTheFloorAt360dp()
        measuredDoorWidthsDp().forEach { assertEquals(69f, it, 0.5f) }
    }

    @Test
    fun largeFontKeepsEveryDoorAtLeast68dpAndEveryLabelWhole() {
        setDock(GooseTab.Journal, captureLabel = GooseDockCapture.JournalDoses.label, fontScale = 1.3f)
        assertDockMeetsTheFloorAt360dp()
        for (label in doorLabels) {
            val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            compose.onNodeWithText(label).fetchSemanticsNode()
                .config[androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
            val layout = layouts.single()
            assertEquals("$label stays on one line", 1, layout.lineCount)
            assertFalse("$label is not ellipsized", layout.isLineEllipsized(0))
            assertTrue("$label is not clipped", layout.size.width <= layout.layoutInput.constraints.maxWidth)
        }
    }

    /** 420 dpi: 68 dp is 178.5 px and 12 dp is 31.5 px, the density where rounded padding used to shave a door. */
    @Test
    @Config(qualifiers = "w360dp-h800dp-420dpi")
    fun fractionalDensityRoundingNeverShavesADoorUnder68dp() {
        setDock(GooseTab.Today, captureLabel = GooseDockCapture.Today.label)
        assertEquals(2.625f, compose.onRoot().fetchSemanticsNode().layoutInfo.density.density, 0.001f)
        assertDockMeetsTheFloorAt360dp()
    }

    // ---- 2. Contextual capture trigger -----------------------------------------------------------------------

    private val focusable = SemanticsMatcher.keyIsDefined(SemanticsProperties.Focused)

    @Test
    fun captureTriggerIsOnAllFourRootTabsAndGoneUnderAPushedPage() {
        for (segment in JournalSegment.entries) {
            assertEquals(GooseDockCapture.Today, gooseDockCapture(GooseDockDestination(GooseTab.Today, segment), false))
            assertEquals(GooseDockCapture.Today, gooseDockCapture(GooseDockDestination(GooseTab.Trends, segment), false))
            assertEquals(GooseDockCapture.Today, gooseDockCapture(GooseDockDestination(GooseTab.More, segment), false))
            for (tab in GooseTab.entries) assertNull("$tab under a pushed page", gooseDockCapture(GooseDockDestination(tab, segment), true))
        }
        assertEquals(GooseDockCapture.JournalDoses, gooseDockCapture(GooseDockDestination.journal(JournalSegment.Doses), false))
        assertEquals(GooseDockCapture.JournalFood, gooseDockCapture(GooseDockDestination.journal(JournalSegment.Food), false))

        var destination by mutableStateOf(GooseDockDestination())
        var pushed by mutableStateOf(false)
        val fired = mutableListOf<GooseDockCapture>()
        compose.setContent {
            GooseTheme {
                val capture = gooseDockCapture(destination, hasPushedRoute = pushed)
                CoreDockBar(
                    selected = destination.tab,
                    captureLabel = capture?.label,
                    onCapture = { capture?.let(fired::add) },
                )
            }
        }
        fun show(next: GooseDockDestination, underPushedPage: Boolean = false) {
            destination = next
            pushed = underPushedPage
            compose.waitForIdle()
        }
        val present = listOf(
            GooseDockDestination(GooseTab.Today) to GooseDockCapture.Today,
            GooseDockDestination.journal(JournalSegment.Doses) to GooseDockCapture.JournalDoses,
            GooseDockDestination.journal(JournalSegment.Food) to GooseDockCapture.JournalFood,
            GooseDockDestination(GooseTab.Trends) to GooseDockCapture.Today,
            GooseDockDestination(GooseTab.More) to GooseDockCapture.Today,
        )
        for ((where, capture) in present) {
            show(where)
            compose.onNodeWithTag(GOOSE_DOCK_CAPTURE_TAG).assertIsDisplayed().assertHasClickAction()
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.ContentDescription, listOf(capture.label)))
            compose.onAllNodes(focusable).assertCountEquals(5)
            compose.onNodeWithTag(GOOSE_DOCK_CAPTURE_TAG).performClick()
            assertEquals(capture, fired.last())
        }
        assertEquals(5, fired.size)
        val absent = listOf(
            GooseDockDestination(GooseTab.Today) to true,
            GooseDockDestination.journal(JournalSegment.Food) to true,
            GooseDockDestination(GooseTab.Trends) to true,
            GooseDockDestination(GooseTab.More) to true,
        )
        for ((where, underPushedPage) in absent) {
            show(where, underPushedPage)
            compose.onNodeWithTag(GOOSE_DOCK_CAPTURE_TAG).assertDoesNotExist()
            // Not hidden or disabled: nothing is composed, so nothing can take focus or a tap. Only the four doors remain.
            compose.onAllNodes(focusable).assertCountEquals(4)
            GooseDockCapture.entries.forEach { compose.onAllNodes(SemanticsMatcher.expectValue(SemanticsProperties.ContentDescription, listOf(it.label))).assertCountEquals(0) }
        }
        assertEquals("no capture fired while absent", 5, fired.size)
    }

    /** Negative control: a broken dock that leaks the capture trigger under a pushed page is caught by the same absence checks. */
    @Test
    fun negativeControl_aTriggerLeftUnderAPushedPageFailsTheAbsenceCheck() {
        compose.setContent {
            GooseTheme {
                Row(Modifier.fillMaxWidth()) {
                    doorLabels.forEach { label ->
                        Box(Modifier.weight(1f).heightIn(min = 48.dp).clickable {}) { Text(label) }
                    }
                    Box(Modifier.size(48.dp).testTag(GOOSE_DOCK_CAPTURE_TAG).clickable {})
                }
            }
        }
        compose.waitForIdle()
        assertThrows(AssertionError::class.java) { compose.onNodeWithTag(GOOSE_DOCK_CAPTURE_TAG).assertDoesNotExist() }
        assertThrows(AssertionError::class.java) { compose.onAllNodes(focusable).assertCountEquals(4) }
    }

    // ---- 3. Atomic deep links, legacy alias, recreation ------------------------------------------------------

    private val journalDoses = GooseDockDestination(GooseTab.Journal, JournalSegment.Doses)
    private val journalFood = GooseDockDestination(GooseTab.Journal, JournalSegment.Food)
    private val today = GooseLinkAction.Shortcut(GooseShortcut.Today)

    private fun view(uri: String) = Intent(Intent.ACTION_VIEW, Uri.parse(uri))
    private fun open(encoded: String) = "goose://open/" + Uri.encode(encoded)

    @Test
    fun dosesAndFoodLinksCarryTheTabAndSegmentAsOneValue() {
        assertEquals(GooseLinkAction.DockTarget(journalDoses), resolveGooseLink("goose://open/doses"))
        assertEquals(GooseLinkAction.DockTarget(journalFood), resolveGooseLink("goose://open/food"))
        // The widget's encoded default route is the same docked page, not a pushed copy.
        assertEquals(GooseLinkAction.DockTarget(journalDoses), resolveGooseLink(GooseWidgetDeepLinks.substances))
        assertEquals(GooseLinkAction.DockTarget(journalFood), resolveGooseLink(open("food_energy\u001FLOG")))
        // A non-default Food page and a compound dose link are pushed pages, compound escaping intact.
        val energyRoute = requireNotNull(decodeRoute("food_energy\u001FENERGY", emptyList()))
        assertEquals(
            GooseLinkAction.Page(encodeRoute(energyRoute)!!),
            resolveGooseLink(open("food_energy\u001FENERGY")),
        )
        val compound = GooseRoute.BodyLoadPk(GoosePkTab.BODY_LOAD_24H, initialCompoundId = "a b/c")
        assertEquals(GooseLinkAction.Page(encodeRoute(compound)!!), resolveGooseLink(GooseWidgetDeepLinks.doseDue("a b/c")))
        assertEquals(compound, decodeRoute((resolveGooseLink(GooseWidgetDeepLinks.doseDue("a b/c")) as GooseLinkAction.Page).encodedRoute, emptyList()))
        // The capture shortcuts stay capture shortcuts: they open a sheet over Today, not the Journal tab.
        assertEquals(GooseLinkAction.Shortcut(GooseShortcut.Food), resolveGooseLink("goose://shortcut/food"))
        assertEquals(GooseLinkAction.Shortcut(GooseShortcut.Dose), resolveGooseLink("goose://shortcut/dose"))
        assertNull("not a Goose link", resolveGooseLink("https://example.com/open/food"))
        assertNull(resolveGooseLink(null))
        // Every action survives its saved form unchanged.
        val actions = listOf(
            GooseLinkAction.DockTarget(journalDoses), GooseLinkAction.DockTarget(journalFood), today,
            GooseLinkAction.Shortcut(GooseShortcut.Ecg), GooseLinkAction.Page(encodeRoute(compound)!!),
        )
        for (action in actions) assertEquals(action, GooseLinkAction.decode(action.encode()))
        assertEquals("Journal/Food", journalFood.encode())
    }

    @Test
    fun theLegacyJournalRouteStaysBehavioursAndIsNeverTheJournalTab() {
        // Internal: the saved key `journal` still decodes to the behaviours page and encodes back to itself.
        assertEquals(GooseRoute.Journal, decodeRoute("journal", emptyList()))
        assertEquals("journal", encodeRoute(GooseRoute.Journal))
        assertNull("the legacy alias must not be hijacked by the docked tab", GooseRoute.Journal.dockDestination())
        val entry = decodeEntry(encodeEntry(GooseStackEntry(7L, GooseRoute.Journal))!!, emptyList())
        assertEquals("a saved stack entry restores as Behaviours", GooseStackEntry(7L, GooseRoute.Journal), entry)
        // External: the behaviours page was never a linkable page, and the Journal tab does not make it one.
        assertEquals(today, resolveGooseLink("goose://open/journal"))
    }

    @Test
    fun forgedDatedDiagnosticAndInvalidLinksOpenTodayOnly() {
        val forged = listOf(
            "goose://open/body_load_pk%1FBODY_LOAD_24H%1F99999999999999%1F", // a dated Doses page
            "goose://open/body_load_pk%1FBODY_LOAD_24H%1F20795%1F",
            "goose://open/drilldown%1Frecovery_detail%1ED14%1E99999999999999",
            "goose://open/sleep_week%1F99999999999999", "goose://open/dose_detail%7Cd-A%7C99999999999999",
            "goose://open/diagnostics", "goose://open/settings", "goose://open/profile", "goose://open/live_workout",
            "goose://open/", "goose://open/%ZZ%1", "goose://open/not_a_route", "goose://open/" + "x".repeat(4096),
            "goose://open/Journal/Food", "goose://open/dock:Journal/Food",
        )
        for (uri in forged) {
            val action = resolveGooseLink(uri)
            assertTrue("$uri must open Today only, got $action", action == null || action == today)
        }
        // The same dated page is a real route inside the app; only the outside door is shut.
        val dated = GooseRoute.BodyLoadPk(GoosePkTab.BODY_LOAD_24H, initialEpochDay = 20_795L)
        assertEquals(dated, decodeRoute(encodeRoute(dated)!!, emptyList()))
        assertFalse(dated.isLinkable())
        assertNull(dated.dockDestination())
        // A half-known or tampered saved destination is refused whole, never completed with a guess.
        for (bad in listOf("Journal", "Journal/", "/Food", "Journal/Dinner", "Doses/Food", "Journal/Food/x", "", null)) {
            assertNull("$bad", GooseDockDestination.decode(bad))
        }
        assertNull(GooseLinkAction.decode("dock:Journal"))
        assertNull(GooseLinkAction.decode("page:"))
        assertNull(GooseLinkAction.decode("Journal/Food"))
    }

    /** Links whose route name is real but whose fields are missing, wrong, not numbers or too many. */
    private val malformedLinks = listOf(
        "goose://open/food_energy%1FBOGUS", // not a segment
        "goose://open/body_load_pk%1FBODY_LOAD_24H%1Fnotaday", // the day is not a number
        "goose://open/food_energy", "goose://open/food_energy%1F", "goose://open/food_energy%1Flog",
        "goose://open/food_energy%1FLOG%1F", "goose://open/food_energy%1FLOG%1Fextra", "goose://open/food_energy%1FENERGY%1Fextra",
        "goose://open/body_load_pk", "goose://open/body_load_pk%1FBOGUS", "goose://open/body_load_pk%1Fbody_load_24h",
        "goose://open/body_load_pk%1FBODY_LOAD_24H%1F", "goose://open/body_load_pk%1FBODY_LOAD_24H%1F%1F",
        "goose://open/body_load_pk%1FBODY_LOAD_24H%1F12abc%1Fcaffeine", "goose://open/body_load_pk%1FBODY_LOAD_24H%1F1e3%1F",
        "goose://open/body_load_pk%1FBODY_LOAD_24H%1F%1Fcaffeine%1Fextra",
        "goose://open/goals%1Fextra", "goose://open/stress%1F", "goose://open/coach%1F1", "goose://open/healthspan%1Fx%1Fy",
        "goose://open/%20goals", "goose://open/Goals",
        "goose://open/drilldown%1Frecovery_detail", "goose://open/drilldown%1Frecovery_detail%1EBOGUS",
        "goose://open/drilldown%1Frecovery_detail%1Ed14", "goose://open/drilldown%1Frecovery_detail%1ED14%1E",
        "goose://open/drilldown%1Frecovery_detail%1ED14%1Enotaday", "goose://open/drilldown%1Frecovery_detail%1ED14%1E%1Eextra",
        "goose://open/doses%1Fextra", "goose://open/food%1FLOG", "goose://open/doses/", "goose://open/Food",
        "goose://shortcut/dose-due/a%1Fb", "goose://open/dose-due/a%1Fb", // a field separator smuggled into the compound
    )

    @Test
    fun aMalformedOutsideLinkOpensTodayAloneAndNeverSelectsJournal() {
        // Finding 18: both of these used to resolve to the Journal tab because the lenient decoder filled the gaps in.
        assertEquals(today, resolveGooseLink("goose://open/food_energy%1FBOGUS"))
        assertEquals(today, resolveGooseLink("goose://open/body_load_pk%1FBODY_LOAD_24H%1Fnotaday"))
        for (uri in malformedLinks) assertEquals("$uri must open Today alone", today, resolveGooseLink(uri))
        // Queued, a malformed link is the bare Today shortcut: no tab, no segment, no page.
        val bus = GooseDeepLinkBus(SavedStateHandle())
        bus.accept(view("goose://open/food_energy%1FBOGUS"))
        assertEquals(listOf(today.encode()), bus.pending.value)

        // The exact links the app emits and the spec names still land where they did.
        assertEquals(GooseLinkAction.DockTarget(journalFood), resolveGooseLink(open("food_energy\u001FLOG")))
        assertEquals(GooseLinkAction.DockTarget(journalDoses), resolveGooseLink(open("body_load_pk\u001FBODY_LOAD_24H")))
        assertEquals(GooseLinkAction.DockTarget(journalDoses), resolveGooseLink("goose://open/doses"))
        assertEquals(GooseLinkAction.DockTarget(journalFood), resolveGooseLink("goose://open/food"))
        assertEquals(GooseLinkAction.Page("food_energy\u001FENERGY"), resolveGooseLink(open("food_energy\u001FENERGY")))
        assertEquals(GooseLinkAction.Page("body_load_pk\u001FCALENDAR"), resolveGooseLink(open("body_load_pk\u001FCALENDAR")))
        assertEquals(
            GooseLinkAction.Page("body_load_pk\u001FBODY_LOAD_24H\u001F\u001Fcaffeine"),
            resolveGooseLink("goose://open/dose-due/caffeine"),
        )
        val linkable = listOf(
            GooseRoute.SleepPlanner, GooseRoute.BiohackLab, GooseRoute.WristAlerts, GooseRoute.Stress,
            GooseRoute.LiveHrStress, GooseRoute.Healthspan, GooseRoute.RecoveryDetail(),
        )
        for (route in linkable) {
            val encoded = encodeRoute(route)!!
            assertEquals("$route", GooseLinkAction.Page(encoded), resolveGooseLink(open(encoded)))
            assertEquals(route, decodeExternalRoute(encoded))
        }
        val widgetLinks = with(GooseWidgetDeepLinks) { listOf(recovery, liveHr, stress, substances, doseDue("tirzepatide_sc")) }
        for (uri in widgetLinks) assertTrue("$uri must still land on its page", resolveGooseLink(uri).let { it != null && it != today })
        for (shortcut in GooseShortcut.entries) {
            assertEquals(GooseLinkAction.Shortcut(shortcut), resolveGooseLink("goose://shortcut/${shortcut.name.lowercase()}"))
        }
    }

    /** Negative control: the lenient decoder alone accepts the malformed links, so the strict check is what refuses them. */
    @Test
    fun negativeControl_theLenientDecoderAloneWouldSelectJournalForAMalformedLink() {
        val bogusSegment = "food_energy\u001FBOGUS"
        val badDay = "body_load_pk\u001FBODY_LOAD_24H\u001Fnotaday"
        assertEquals(journalFood, decodeRoute(bogusSegment, emptyList())?.takeIf { it.isLinkable() }?.dockDestination())
        assertEquals(journalDoses, decodeRoute(badDay, emptyList())?.takeIf { it.isLinkable() }?.dockDestination())
        assertNull(decodeExternalRoute(bogusSegment))
        assertNull(decodeExternalRoute(badDay))
        // Every malformed link above names a route the lenient decoder can read or is not a route at all; none is exact.
        for (uri in malformedLinks) {
            val raw = parseGooseRouteLink(uri)
            assertNull("$uri", raw?.let(::decodeExternalRoute))
        }
        // The saved-stack decoder keeps its leniency: a stack saved by an older build still restores.
        assertEquals(GooseRoute.FoodEnergy(), decodeRoute("food_energy", emptyList()))
    }

    @Test
    fun twoLinksWaitInOrderAndEachIsTakenExactlyOnce() {
        val bus = GooseDeepLinkBus(SavedStateHandle())
        bus.accept(view("goose://shortcut/food"))
        bus.accept(view("goose://open/doses"))
        val food = GooseLinkAction.Shortcut(GooseShortcut.Food).encode()
        val doses = GooseLinkAction.DockTarget(journalDoses).encode()
        assertEquals(listOf(food, doses), bus.pending.value)
        assertNull("the second link cannot jump the queue", bus.consume(doses))
        assertEquals(listOf(food, doses), bus.pending.value)
        assertEquals(GooseLinkAction.Shortcut(GooseShortcut.Food), bus.consume(food))
        assertNull("taken once", bus.consume(food))
        assertEquals(GooseLinkAction.DockTarget(journalDoses), bus.consume(doses))
        assertNull(bus.consume(doses))
        assertTrue(bus.pending.value.isEmpty())
        // The same link tapped twice while it waits is one request; a different one in between is not merged away.
        bus.accept(view("goose://open/food"))
        bus.accept(view("goose://open/food"))
        assertEquals(1, bus.pending.value.size)
        bus.accept(view("goose://open/doses"))
        bus.accept(view("goose://open/food"))
        assertEquals(3, bus.pending.value.size)
        // A flood keeps the newest few and drops the oldest; a non-VIEW intent and a non-link are ignored.
        listOf("goals", "stress", "coach", "sleep_planner", "biohack_lab").forEach { bus.accept(view(open(it))) }
        assertEquals(GooseDeepLinkBus.MAX_PENDING, bus.pending.value.size)
        assertEquals(GooseLinkAction.Page("biohack_lab").encode(), bus.pending.value.last())
        val before = bus.pending.value
        bus.accept(Intent(Intent.ACTION_MAIN, Uri.parse("goose://open/food")))
        bus.accept(view("https://example.com"))
        bus.accept(null)
        assertEquals(before, bus.pending.value)
    }

    @Test
    fun aPendingFoodLinkSurvivesProcessRecreationWithItsSegment() {
        val first = SavedStateHandle()
        val bus = GooseDeepLinkBus(first)
        bus.accept(view("goose://open/food"))
        bus.accept(view("goose://open/doses"))
        // Process death: the handle's saved bundle goes through a parcel and a new handle and bus are built from it.
        val parcel = Parcel.obtain()
        parcel.writeBundle(first.savedStateProvider().saveState())
        parcel.setDataPosition(0)
        val restoredBundle: Bundle = requireNotNull(parcel.readBundle(javaClass.classLoader))
        parcel.recycle()
        val restored = GooseDeepLinkBus(SavedStateHandle.createHandle(restoredBundle, null))
        assertEquals(bus.pending.value, restored.pending.value)
        val foodToken = restored.pending.value.first()
        assertEquals("Food, not Doses, and Journal with it", GooseLinkAction.DockTarget(journalFood), restored.consume(foodToken))
        assertEquals(GooseLinkAction.DockTarget(journalDoses), restored.consume(restored.pending.value.first()))
        assertTrue(restored.pending.value.isEmpty())
    }

    /** A stand-in Journal page with a day stepped by hand, saved the way a real page saves its own. */
    @Composable
    private fun SteppedPage(segment: JournalSegment) {
        var day by rememberSaveable { mutableIntStateOf(0) }
        Column {
            // Each Journal page places the shared tabs inside its own header.
            LocalJournalTabs.current?.invoke()
            Text("${segment.label} day $day")
            Text("Earlier ${segment.label}", Modifier.clickable { day -= 1 })
        }
    }

    /** The stand-in shell's dock saver: the destination as its own encoded string (`Today/Doses`). */
    private val dockDestinationSaver: Saver<GooseDockDestination, String> = Saver(
        save = { it.encode() },
        restore = { GooseDockDestination.decode(it) ?: GooseDockDestination() },
    )

    @Test
    fun journalKeepsItsSegmentAndEachPagesDayAcrossSwitchPushAndRecreation() {
        var pushed by mutableStateOf(false)
        var dockSeen = GooseDockDestination()
        var selectDock: (GooseDockDestination) -> Unit = {}
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            GooseTheme {
                var dock by rememberSaveable(stateSaver = dockDestinationSaver) { mutableStateOf(GooseDockDestination()) }
                dockSeen = dock
                selectDock = { dock = it }
                // The shell keeps the root tabs under one saved-state key while a page is pushed over them.
                val rootState = rememberSaveableStateHolder()
                if (pushed) {
                    Text("Pushed page")
                } else {
                    rootState.SaveableStateProvider(ROOT_TABS_STATE_KEY) {
                        if (dock.tab == GooseTab.Journal) {
                            JournalHost(dock.journalSegment, { dock = GooseDockDestination.journal(it) }, onActiveDayChanged = { _, _ -> }) { segment, _ -> SteppedPage(segment) }
                        } else {
                            Text("Root ${dock.tab.label}")
                        }
                    }
                }
            }
        }
        compose.onNodeWithText("Root Today").assertIsDisplayed()
        // The Food link lands on Journal and Food in one step.
        compose.runOnIdle { selectDock((resolveGooseLink("goose://open/food") as GooseLinkAction.DockTarget).destination) }
        segmentDoor(JournalSegment.Food).assertIsSelected()
        segmentDoor(JournalSegment.Doses).assertIsNotSelected()
        compose.onNodeWithText("Food day 0").assertIsDisplayed()
        repeat(2) { compose.onNodeWithText("Earlier Food").performClick() }
        compose.onNodeWithText("Food day -2").assertIsDisplayed()

        // Segment switch and back: each page still has the day it was stepped to.
        segmentDoor(JournalSegment.Doses).performClick()
        compose.onNodeWithText("Doses day 0").assertIsDisplayed()
        compose.onNodeWithText("Earlier Doses").performClick()
        segmentDoor(JournalSegment.Food).performClick()
        compose.onNodeWithText("Food day -2").assertIsDisplayed()
        assertEquals(journalFood, dockSeen)

        // Push a page over Journal and come back.
        pushed = true
        compose.onNodeWithText("Pushed page").assertIsDisplayed()
        compose.onNodeWithText("Food day -2").assertDoesNotExist()
        pushed = false
        compose.onNodeWithText("Food day -2").assertIsDisplayed()
        segmentDoor(JournalSegment.Food).assertIsSelected()

        // Rotation or process recreation: the exact tab and segment, and both pages' days.
        restoration.emulateSavedInstanceStateRestore()
        assertEquals(journalFood, dockSeen)
        segmentDoor(JournalSegment.Food).assertIsSelected()
        compose.onNodeWithText("Food day -2").assertIsDisplayed()
        segmentDoor(JournalSegment.Doses).performClick()
        compose.onNodeWithText("Doses day -1").assertIsDisplayed()
        assertEquals(journalDoses, dockSeen)
        // A tap on the lit segment changes nothing.
        segmentDoor(JournalSegment.Doses).performClick()
        compose.onNodeWithText("Doses day -1").assertIsDisplayed()
    }

    /** Negative control: a host that drops the per-segment saved state loses the stepped day on a switch. */
    @Test
    fun negativeControl_aHostWithoutPerSegmentStateLosesTheDayOnASwitch() {
        var segment by mutableStateOf(JournalSegment.Food)
        compose.setContent { GooseTheme { if (segment == JournalSegment.Food) SteppedPage(JournalSegment.Food) else SteppedPage(JournalSegment.Doses) } }
        repeat(2) { compose.onNodeWithText("Earlier Food").performClick() }
        compose.onNodeWithText("Food day -2").assertIsDisplayed()
        segment = JournalSegment.Doses
        compose.onNodeWithText("Doses day 0").assertIsDisplayed()
        segment = JournalSegment.Food
        compose.onNodeWithText("Food day 0").assertIsDisplayed()
        compose.onAllNodesWithText("Food day -2").assertCountEquals(0)
    }

    @Test
    @Config(shadows = [EmptyTrendsDaySeries::class])
    fun rootTrendsOpensEachExactHistoryWindowOnTheSelectedDay() {
        val viewModel = appViewModel()
        val day = LocalDate.of(2026, 12, 14)
        // Both the instrument and the summary rows can request the snapshot on IO.
        val requests = ConcurrentLinkedQueue<JSONObject>()
        val previous = CoreGoose.callSeam
        CoreGoose.callSeam = { op, args ->
            if (op == CoreGoose.TRENDS) {
                requests.add(JSONObject(args))
                """{"endDayIso":"$day","series":[],"summaries":[],"overlays":[],"spo2Lanes":null,
                    "spo2Summary":null,"biomarkerDeltas":[],"similarDayMatches":[]}"""
            } else previous?.invoke(op, args)
        }
        try {
            assertTrendsHistoryWindows(viewModel, day)
            assertTrue(requests.isNotEmpty())
            requests.forEach { request ->
                assertEquals(day.toString(), request.getString("endDayIso"))
                assertEquals(0, request.getJSONArray("days").length())
            }
        } finally {
            CoreGoose.callSeam = previous
        }
    }

    private fun assertTrendsHistoryWindows(viewModel: AppViewModel, day: LocalDate) {
        val router = GooseRouter(initialDoor = GooseDoor.Trends, initialEpochDay = day.toEpochDay())
        compose.setContent {
            GooseTheme {
                val saveable = rememberSaveableStateHolder()
                GooseRootDoors(
                    router = router,
                    viewModel = viewModel,
                    saveableStateHolder = saveable,
                    today = day,
                    sampleActive = false,
                    hideBottomDock = false,
                    strapChrome = StrapStatusChrome(),
                    onClosedInSample = {},
                    onEnterSample = {},
                    onExitSample = {},
                    onOpenDoseMark = {},
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
        val instrument = hasAnyAncestor(hasTestTag(DOOR3_INSTRUMENT_TAG))
        fun windowPill(days: Int) = hasTestTag("goose_compact_switch.door3_window_$days") and
            hasText("${days}d") and hasClickAction() and instrument
        // Each window has its own analysis. The list leaves composition while that analysis loads.
        fun awaitWindow(days: Int) {
            val pill = windowPill(days)
            compose.waitUntil(10_000L) {
                compose.onNodeWithText("These days did not load").assertDoesNotExist()
                compose.onAllNodes(pill and isSelected()).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNode(pill).assertIsDisplayed().assertIsSelected()
        }
        awaitWindow(21)
        // The HRV metric row under the instrument opens the metric's history over the window on screen.
        val hrvRow = hasText(GooseMetricKey.Hrv.shortLabel) and hasClickAction() and !instrument
        val trendsList = compose.onNode(hasScrollToIndexAction())
        fun openSummary() {
            trendsList.performScrollToNode(hrvRow)
            // The row's own click action: scrolled to the list's end it sits under the dock, where a touch lands on the dock.
            compose.onNode(hrvRow).performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        }
        openSummary()
        trendsList.performScrollToIndex(0)
        compose.onNode(windowPill(90)).assertIsDisplayed().assertIsNotSelected().performClick()
        awaitWindow(90)
        openSummary()
        compose.runOnIdle {
            assertEquals(
                listOf(GooseChartRange.D21, GooseChartRange.D90).map {
                    GooseRoute.MetricHistory(GooseMetricKey.Hrv, it, day.toEpochDay())
                },
                router.stack.map { it.second },
            )
        }
    }

    // ---- Journal capture day (finding 16) ---------------------------------------------------------------------

    private fun appViewModel(): AppViewModel {
        val app = shellApp.value
        return ViewModelProvider(viewModels.newStore(), object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST") override fun <T : ViewModel> create(modelClass: Class<T>): T = AppViewModel(app) as T
        })[AppViewModel::class.java]
    }

    private fun segmentDoor(segment: JournalSegment) =
        compose.onNode(hasText(segment.label) and hasClickAction() and hasAnyAncestor(hasTestTag(JOURNAL_SEGMENTS_TAG)))

    /**
     * The real root tabs (the real dock, the real Journal host and the real Doses and Food pages) with what the shell
     * owns around them: the app's day, the saved tab and segment, a page pushed over the tabs, and the capture
     * requests the dock's `+` hands up. Every assertion compares a request's day with the day on the page's header.
     */
    @Test
    fun theJournalDockCaptureLogsToTheDayOnTheVisiblePage() {
        // The logical day turns at LogicalDay.DEFAULT_ROLLOVER_HOUR, which is 04:00 on Android; 02:00 is still the old day.
        // The shell starts on the day that ends at the turn and rolls over later in the test.
        val zone = ZoneId.systemDefault()
        val newToday = logicalDayNow(zone)
        val turn = ZonedDateTime.of(newToday, LocalTime.of(LogicalDay.DEFAULT_ROLLOVER_HOUR, 0), zone)
        val twoAm = ZonedDateTime.of(newToday, LocalTime.of(2, 0), zone)
        val oldToday = logicalDay(turn.minusMinutes(1))
        assertEquals(newToday, logicalDay(turn))
        assertEquals(newToday.minusDays(1), oldToday)
        assertEquals("02:00 has not rolled the day over", oldToday, logicalDay(twoAm))

        val viewModel = appViewModel()
        var appDay by mutableStateOf(oldToday.toEpochDay())
        var pushed by mutableStateOf(false)
        val requests = mutableListOf<Pair<CaptureMode, Long>>()
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            GooseTheme {
                val router = rememberSaveable(saver = GooseRouter.saver { emptyList() }) {
                    GooseRouter(initialDoor = GooseDoor.Journal, initialEpochDay = appDay)
                }
                var lastSeenAppDay by rememberSaveable { androidx.compose.runtime.mutableLongStateOf(appDay) }
                androidx.compose.runtime.LaunchedEffect(appDay) {
                    if (lastSeenAppDay != appDay) {
                        lastSeenAppDay = appDay
                        router.selectDate(LocalDate.ofEpochDay(appDay))
                    }
                }
                androidx.compose.runtime.LaunchedEffect(router.modal) {
                    val cap = router.modal as? GooseModal.Capture ?: return@LaunchedEffect
                    requests += cap.mode to cap.epochDay
                    router.dismissModal()
                }
                // The shell keeps the root tabs under one saved-state key while a page is pushed over them.
                val rootState = rememberSaveableStateHolder()
                if (pushed) {
                    Text("Pushed page")
                } else {
                    rootState.SaveableStateProvider(ROOT_TABS_STATE_KEY) {
                        GooseRootDoors(
                            router = router,
                            viewModel = viewModel,
                            saveableStateHolder = rootState,
                            today = newToday,
                            sampleActive = false,
                            hideBottomDock = false,
                            strapChrome = StrapStatusChrome(),
                            onClosedInSample = {},
                            onEnterSample = {},
                            onExitSample = {},
                            onOpenDoseMark = {},
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
            }
        }
        fun stepBack() = compose.onNode(hasContentDescription("Previous day")).performClick()
        /** Presses the dock's `+` and checks the request against the day the visible page shows in its header. */
        fun assertCaptureLogsTo(capture: GooseDockCapture, day: LocalDate, why: String) {
            compose.waitForIdle()
            // The header speaks the full date. The dock adds it only when logging for a past day.
            val spokenDay = GooseFormatter.longDate(day)
            val spokenCapture = if (day == newToday) capture.label else "${capture.label}, $spokenDay"
            compose.onNode(hasTestTag("date.label") and hasAnyAncestor(hasTestTag(GOOSE_HEADER_DAY_TAG)))
                .assertIsDisplayed()
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.ContentDescription, listOf(spokenDay)))
            compose.onNodeWithTag(GOOSE_DOCK_CAPTURE_TAG)
                .assertIsDisplayed()
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.ContentDescription, listOf(spokenCapture)))
                .performClick()
            compose.waitForIdle()
            val expectedMode = if (capture == GooseDockCapture.JournalFood) CaptureMode.Food else CaptureMode.Dose
            assertEquals(why, expectedMode to day.toEpochDay(), requests.last())
        }
        val yesterday = oldToday.minusDays(1)

        // Doses on the app's day, then stepped to yesterday: the request follows the page, not the app's day.
        assertCaptureLogsTo(GooseDockCapture.JournalDoses, oldToday, "Doses, not stepped")
        stepBack()
        assertCaptureLogsTo(GooseDockCapture.JournalDoses, yesterday, "Doses stepped to yesterday")
        assertEquals("the app's day did not move", oldToday.toEpochDay(), appDay)

        // Canonical shared selectedDate: Food inherits Doses' stepped yesterday, then stepping back moves both to -2.
        segmentDoor(JournalSegment.Food).performClick()
        assertCaptureLogsTo(GooseDockCapture.JournalFood, yesterday, "Food shares Doses' stepped yesterday")
        stepBack()
        assertCaptureLogsTo(GooseDockCapture.JournalFood, oldToday.minusDays(2), "Food stepped to -2")

        // Segment switch back: Doses is also on -2 (zero Dec 16 vs Dec 17 date silo) and so is its capture.
        segmentDoor(JournalSegment.Doses).performClick()
        assertCaptureLogsTo(GooseDockCapture.JournalDoses, oldToday.minusDays(2), "Doses shares -2 after segment switch")

        // A page pushed over Journal and closed again.
        pushed = true
        compose.onNodeWithText("Pushed page").assertIsDisplayed()
        compose.onNodeWithTag(GOOSE_DOCK_CAPTURE_TAG).assertDoesNotExist()
        pushed = false
        assertCaptureLogsTo(GooseDockCapture.JournalDoses, oldToday.minusDays(2), "Doses after push and back")

        // Rotation or process recreation, for the segment in view and the one behind it.
        restoration.emulateSavedInstanceStateRestore()
        assertCaptureLogsTo(GooseDockCapture.JournalDoses, oldToday.minusDays(2), "Doses after recreation")
        segmentDoor(JournalSegment.Food).performClick()
        assertCaptureLogsTo(GooseDockCapture.JournalFood, oldToday.minusDays(2), "Food after recreation")

        // Resumed at 02:00: the logical day is the same one, so nothing moves and the stepped page keeps its day.
        appDay = followToday(appDay, oldToday.toEpochDay(), logicalDay(twoAm).toEpochDay())
        assertEquals(oldToday.toEpochDay(), appDay)
        assertCaptureLogsTo(GooseDockCapture.JournalFood, oldToday.minusDays(2), "Food at 02:00, before the rollover")

        // Resumed after the rollover: the shell was on the old today, so it follows to the new one, and so do both
        // pages. The capture goes where the page went, never to a day the page no longer shows.
        appDay = followToday(appDay, oldToday.toEpochDay(), logicalDay(turn).toEpochDay())
        assertEquals(newToday.toEpochDay(), appDay)
        assertCaptureLogsTo(GooseDockCapture.JournalFood, newToday, "Food after the rollover")
        segmentDoor(JournalSegment.Doses).performClick()
        assertCaptureLogsTo(GooseDockCapture.JournalDoses, newToday, "Doses after the rollover")
        // Stepping still leads the capture after the rollover.
        stepBack()
        assertCaptureLogsTo(GooseDockCapture.JournalDoses, newToday.minusDays(1), "Doses stepped back after the rollover")

        // Canonical shared selectedDate keeps Journal requests synced with active day.
        assertEquals(
            listOf(0L, -1L, -1L, -2L, -2L, -2L, -2L, -2L, -2L, 1L, 1L, 0L),
            requests.map { it.second - oldToday.toEpochDay() },
        )
    }

    @Test
    fun journalStaysOutsideTheFullScreenLandscapeProfile() {
        val day = 20_795L
        val journal = GooseLandscapeStateMachine.evaluate(GooseLandscapeContext(true, GooseTab.Journal, null, day))
        assertFalse(journal.fullScreenDailyProfileActive)
        assertFalse(journal.hideBottomNavigationDock)
        assertFalse(journal.hideTopBarAndDateHeader)
        assertFalse(journal.hideSystemBars)
        assertFalse(journal.renderRootLandscapeOverlay)
        assertEquals(GooseLandscapeTriggerOrigin.NONE, journal.origin)
        // Back from Journal returns to Today in either orientation; Today is the only root with the profile.
        assertTrue(journal.shouldInterceptRootBack(hasBackStack = false, selectedTab = GooseTab.Journal))
        assertTrue(journal.shouldMutateNavOnRootBack(hasBackStack = false, selectedTab = GooseTab.Journal))
        assertTrue(GooseLandscapeStateMachine.evaluate(GooseLandscapeContext(true, GooseTab.Today, null, day)).fullScreenDailyProfileActive)
    }

    // ---- Predictive back, slim top bar and dock clearance ---------------------------------------------------

    @Test
    fun aBackGestureReportsProgressThenOnlyACompletedOnePops() {
        val router = GooseRouter(initialDoor = GooseDoor.Trends)
        router.push(GooseRoute.Stress)
        router.push(GooseRoute.SleepPlanner)
        assertEquals(listOf(GooseRoute.Stress, GooseRoute.SleepPlanner), router.stack.map { it.second })

        val progress = mutableListOf<Float>()
        var dispatcher: androidx.activity.OnBackPressedDispatcher? = null
        compose.setContent {
            dispatcher = androidx.activity.compose.LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
            GoosePredictiveBack(
                enabled = router.stack.isNotEmpty() || router.door != GooseDoor.Today,
                onProgress = { progress += it },
                onBack = {
                    if (!router.pop()) router.selectDoor(GooseDoor.Today)
                },
            )
        }
        fun event(p: Float) = androidx.activity.BackEventCompat(0f, 400f, p, androidx.activity.BackEventCompat.EDGE_LEFT)
        val back = requireNotNull(dispatcher)

        // Dragged in, then cancelled before completion: progress resets and BOTH pushed pages remain on the stack.
        compose.runOnIdle {
            back.dispatchOnBackStarted(event(0f))
            back.dispatchOnBackProgressed(event(0.3f))
            back.dispatchOnBackProgressed(event(0.7f))
        }
        compose.runOnIdle { assertEquals(listOf(0f, 0.3f, 0.7f), progress) }
        compose.runOnIdle { back.dispatchOnBackCancelled() }
        compose.runOnIdle {
            assertEquals("a cancelled gesture must retain both pushed pages", listOf(GooseRoute.Stress, GooseRoute.SleepPlanner), router.stack.map { it.second })
            assertEquals("the page settles back", 0f, progress.last())
        }

        // Completed predictive Back pops precisely the top page (`SleepPlanner`), leaving `Stress`.
        progress.clear()
        compose.runOnIdle {
            back.dispatchOnBackStarted(event(0f))
            back.dispatchOnBackProgressed(event(0.9f))
            back.onBackPressed()
        }
        compose.runOnIdle {
            assertEquals(listOf(GooseRoute.Stress), router.stack.map { it.second })
            assertTrue(0.9f in progress)
            assertEquals(0f, progress.last())
        }

        // Next plain Back pops `Stress` back to Trends root, and one more returns from Trends to Today root.
        compose.runOnIdle { back.onBackPressed() }
        compose.runOnIdle {
            assertTrue(router.stack.isEmpty())
            assertEquals(GooseDoor.Trends, router.door)
        }
        compose.runOnIdle { back.onBackPressed() }
        compose.runOnIdle {
            assertEquals(GooseDoor.Today, router.door)
            assertFalse("at Today root with empty stack, Back belongs to the system", back.hasEnabledCallbacks())
        }

        // Negative control: repeating completion with no page left to pop leaves Today root stable and mutates no unrelated tab.
        val journalSegmentBefore = router.journalSegment
        compose.runOnIdle { back.onBackPressed() }
        compose.runOnIdle {
            assertTrue(router.stack.isEmpty())
            assertEquals(GooseDoor.Today, router.door)
            assertEquals(journalSegmentBefore, router.journalSegment)
        }
    }

    private var dockedPageClearance by mutableStateOf<Modifier>(Modifier)
    private var dockedPageFontScale by mutableStateOf(1f)

    private fun setDockedPage() {
        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, dockedPageFontScale)) {
                GooseTheme {
                    Box(Modifier.fillMaxSize()) {
                        Column(Modifier.fillMaxSize().then(dockedPageClearance)) {
                            Box(Modifier.weight(1f))
                            Text("Last row", Modifier.testTag("last_row"))
                        }
                        CoreDockBar(
                            selected = GooseTab.Journal,
                            captureLabel = GooseDockCapture.JournalFood.label,
                            modifier = Modifier.align(androidx.compose.ui.Alignment.BottomCenter),
                        )
                    }
                }
            }
        }
        compose.waitForIdle()
    }

    private fun lastRowClearsTheDock(): Boolean {
        val lastRow = compose.onNodeWithTag("last_row").fetchSemanticsNode().boundsInRoot
        val dockTop = (doorLabels.map { door(it).fetchSemanticsNode().boundsInRoot.top } +
            compose.onNodeWithTag(GOOSE_DOCK_CAPTURE_TAG).fetchSemanticsNode().boundsInRoot.top).min()
        return lastRow.bottom <= dockTop
    }

    @Test
    fun aDockedPagesLastRowSits128dpUpAndClearOfTheDockAtAnyFontScale() {
        assertEquals(128.dp, com.noop.ui.designsystem.GooseSpacing.DockClearance)
        assertEquals(128.dp, GooseDockClearance)
        dockedPageClearance = Modifier.gooseDockClearance(asTab = true)
        setDockedPage()
        for (fontScale in listOf(1f, 1.3f, 2f)) {
            dockedPageFontScale = fontScale
            compose.waitForIdle()
            val root = compose.onRoot().fetchSemanticsNode()
            val lastRow = compose.onNodeWithTag("last_row").fetchSemanticsNode().boundsInRoot
            // Stage E: the scroll end clears the dock by the token's 128 dp plus one 8 dp step (136 dp, never < 132 dp).
            assertEquals(136.dp, com.noop.ui.designsystem.GooseScrollDockClearance)
            val clearancePx = with(root.layoutInfo.density) { com.noop.ui.designsystem.GooseScrollDockClearance.toPx() }
            assertEquals("the page ends 136 dp above the bottom edge at $fontScale", clearancePx, root.boundsInRoot.bottom - lastRow.bottom, 1f)
            assertTrue("last row is under the dock at font scale $fontScale", lastRowClearsTheDock())
        }
    }

    /** Negative control: a docked page that reserves nothing puts its last row under the dock, and the check sees it. */
    @Test
    fun negativeControl_aDockedPageWithNoClearanceIsCaught() {
        setDockedPage()
        assertFalse(lastRowClearsTheDock())
    }

    // ---- 4. The source rows ----------------------------------------------------------------------------------

    @Test
    fun sourceRowsAreSharedOrderedAndNeverDead() {
        val all = gooseSources({}, {}, {}, {})
        assertEquals(GooseSourceId.entries.toList(), all.map { it.id })
        assertEquals(listOf("Health Connect", "WHOOP Strap", "Import archive", "Try Sample Data"), all.map { it.title })
        assertTrue(all[0].scope.endsWith("30 days"))
        assertTrue(all[1].scope.startsWith("Bluetooth"))
        assertEquals("WHOOP or Goose backup", all[2].scope)
        // A surface with no action for a source gets no row for it; an injected status replaces the scope line.
        assertEquals(listOf(GooseSourceId.WhoopStrap), gooseSources(null, {}, null, null).map { it.id })
        assertEquals(emptyList<GooseSourceId>(), gooseSources(null, null, null, null).map { it.id })
        assertEquals("Connected · 82%", gooseSources(null, {}, null, null, strapStatus = "Connected · 82%").single().scope)
        assertEquals("Synced 07:12", gooseSources({}, null, null, null, healthConnectStatus = "Synced 07:12").single().scope)
    }

    /** `GooseGlossaryBoundaryTest`'s own in-memory predicate, invoked directly without scraping test source files. */
    private val glossaryBannedPredicate: (String) -> List<String> = run {
        val companion = GooseGlossaryBoundaryTest::class.java.getDeclaredField("Companion").apply { isAccessible = true }.get(null)
        val method = companion.javaClass.getDeclaredMethod("bannedTokensIn", String::class.java).apply { isAccessible = true }
        return@run { text: String ->
            @Suppress("UNCHECKED_CAST")
            method.invoke(companion, text) as List<String>
        }
    }

    /** The glossary boundary's own rule: pipeline strings in any letter case, the rest as exact whole words. */
    private fun bannedGlossaryTokensIn(text: String): List<String> = glossaryBannedPredicate(text)

    /** What source-row copy may not say: a banned glossary token, or the donor app's name in any letter case. */
    private fun sourceCopyViolations(text: String): List<String> =
        bannedGlossaryTokensIn(text) + listOfNotNull("noop".takeIf { text.contains(it, ignoreCase = true) })

    @Test
    fun everySourceRowAsShownCarriesNoBannedGlossaryToken() {
        var hcStatus by mutableStateOf("Health Connect not installed")
        var strapStatus by mutableStateOf("Connected · 84%")
        val actionsFired = mutableListOf<GooseSourceId>()

        compose.setContent {
            GooseTheme {
                GooseSourceList(
                    gooseSources(
                        onOpenHealthConnect = { actionsFired += GooseSourceId.HealthConnect },
                        onOpenStrap = { actionsFired += GooseSourceId.WhoopStrap },
                        onImportArchive = { actionsFired += GooseSourceId.ImportArchive },
                        onTrySampleData = { actionsFired += GooseSourceId.SampleData },
                        healthConnectStatus = hcStatus,
                        strapStatus = strapStatus,
                    ),
                )
            }
        }
        compose.waitForIdle()

        // Positive: mount all four source rows with one unavailable and one authorised provider;
        // each row displays its exact user-visible source name, status, and action without banned tokens.
        for (title in listOf("Health Connect", "WHOOP Strap", "Import archive", "Try Sample Data")) {
            compose.onNodeWithText(title).assertIsDisplayed()
        }
        compose.onNodeWithText("Health Connect not installed").assertIsDisplayed()
        compose.onNodeWithText("Connected · 84%").assertIsDisplayed()
        compose.onNodeWithText("WHOOP or Goose backup").assertIsDisplayed()
        compose.onNodeWithText("WHOOP Strap").performClick()
        assertEquals(listOf(GooseSourceId.WhoopStrap), actionsFired)

        val renderedTexts = compose.onAllNodes(
            SemanticsMatcher.keyIsDefined(SemanticsProperties.Text),
            useUnmergedTree = true,
        ).fetchSemanticsNodes().flatMap { it.config[SemanticsProperties.Text].map { s -> s.text } }
        for (text in renderedTexts) {
            assertEquals("\"$text\"", emptyList<String>(), sourceCopyViolations(text))
        }
        assertEquals(".noopbak", LOCAL_BACKUP_FILE_SUFFIX)

        // Negative control: swap only the two provider statuses; visible states follow their identities without leaking internal tokens.
        hcStatus = "Synced 08:15"
        strapStatus = "Not connected"
        compose.waitForIdle()
        compose.onNodeWithText("Synced 08:15").assertIsDisplayed()
        compose.onNodeWithText("Not connected").assertIsDisplayed()
        compose.onAllNodesWithText("Connected · 84%").assertCountEquals(0)
        val swappedTexts = compose.onAllNodes(
            SemanticsMatcher.keyIsDefined(SemanticsProperties.Text),
            useUnmergedTree = true,
        ).fetchSemanticsNodes().flatMap { it.config[SemanticsProperties.Text].map { s -> s.text } }
        for (text in swappedTexts) {
            assertEquals("\"$text\"", emptyList<String>(), sourceCopyViolations(text))
        }
    }

    /** Negative control: the composed copy finding 19 caught, and its near misses, all trip the same rule. */
    @Test
    fun negativeControl_theFileSuffixInSourceCopyIsCaught() {
        assertEquals(listOf(".noopbak"), bannedGlossaryTokensIn("WHOOP or $LOCAL_BACKUP_FILE_SUFFIX"))
        assertEquals(listOf(".noopbak", "noop"), sourceCopyViolations("WHOOP or $LOCAL_BACKUP_FILE_SUFFIX"))
        assertEquals(listOf(".noopbak", "noop"), sourceCopyViolations("WHOOP or .NOOPBAK"))
        assertEquals(listOf("WHOOP CSV"), sourceCopyViolations("Whoop csv or backup"))
        assertEquals(listOf("NOOP", "noop"), sourceCopyViolations("Made by NOOP"))
        // The glossary rule lets the donor name through in other cases; source rows refuse it in every case.
        assertEquals(emptyList<String>(), bannedGlossaryTokensIn("Noop archive"))
        assertEquals(listOf("noop"), sourceCopyViolations("Noop archive"))
        assertEquals(emptyList<String>(), sourceCopyViolations("WHOOP or Goose backup"))
    }
}
