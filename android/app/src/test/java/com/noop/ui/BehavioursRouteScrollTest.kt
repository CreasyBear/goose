package com.noop.ui

import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.lifecycle.ViewModelProvider
import com.noop.BehaviourImpactRouteHost
import com.noop.BehavioursHostDispatcher
import com.noop.BehavioursRouteHost
import com.noop.TestBleApplication
import com.noop.TrialsRouteHost
import com.noop.corebridge.BehavioursAdapter
import com.noop.readmodel.BehaviourImpactIntent
import com.noop.readmodel.BehaviourImpactState
import com.noop.readmodel.PageAction
import com.noop.ui.designsystem.GOOSE_DOCK_CAPTURE_TAG
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.journal.JOURNAL_SEGMENTS_TAG
import com.noop.ui.presenter.GooseDoor
import com.noop.ui.presenter.GooseRoute
import com.noop.ui.presenter.GooseRouter
import com.noop.ui.presenter.JournalSegment
import com.noop.ui.presenter.ROOT_TABS_STATE_KEY
import java.time.LocalDate
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

/** Exercise the production lazy pages and their children together on a short phone. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = TestBleApplication::class, qualifiers = "w360dp-h480dp-xhdpi")
class BehavioursRouteScrollTest {
    init { Snapshot.sendApplyNotifications() }

    private val compose = createComposeRule()
    private val viewModels = ViewModelStoreRule()
    private val bindings = object : ExternalResource() {
        override fun after() {
            BehavioursHostDispatcher.onBehaviours = null
            BehavioursHostDispatcher.onBehaviourImpact = null
            BehavioursHostDispatcher.onTrials = null
            BehavioursAdapter.resetForTest()
        }
    }
    @get:Rule val rules: RuleChain = RuleChain.outerRule(bindings).around(viewModels).around(compose)

    private var dosesOpens = 0
    private lateinit var dispatcher: OnBackPressedDispatcher
    private val router = GooseRouter(initialDoor = GooseDoor.Journal, initialJournalSegment = JournalSegment.Behaviours)

    private fun open(route: GooseRoute? = null) {
        val app = RuntimeEnvironment.getApplication()
        val vm = ViewModelProvider(
            viewModels.newStore(), ViewModelProvider.AndroidViewModelFactory(app),
        )[AppViewModel::class.java]
        if (route != null) router.push(route)
        compose.setContent {
            GooseTheme {
                val holder = rememberSaveableStateHolder()
                val back: () -> Unit = { router.pop(holder) }
                dispatcher = checkNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
                GoosePredictiveBack(enabled = router.shouldInterceptBack(), onProgress = {}) {
                    router.handleBack(holder)
                }
                when (val current = router.topRoute) {
                    null -> holder.SaveableStateProvider(ROOT_TABS_STATE_KEY) {
                        GooseRootDoors(
                            router = router, viewModel = vm, saveableStateHolder = holder, today = router.selectedDate,
                            sampleActive = false, hideBottomDock = false, strapChrome = StrapStatusChrome(),
                            onClosedInSample = {}, onEnterSample = {}, onExitSample = {}, onOpenDoseMark = {},
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                    GooseRoute.Journal -> BehavioursRouteHost(
                        selectedDate = router.selectedDate, viewModel = vm, onBack = back,
                        onOpenImpactDetail = { _, _, _ -> }, onOpenTrials = {}, onOpenTimeline = { _, _, _ -> },
                        onSelectSegment = router::selectJournalSegment,
                    )
                    is GooseRoute.JournalEvidence -> BehaviourImpactRouteHost(
                        route = current, pageDate = router.selectedDate, viewModel = vm, onBack = back,
                        onOpenDay = {}, onCohortChanged = {}, onOpenTrials = {},
                    )
                    GooseRoute.BiohackLab -> TrialsRouteHost(
                        selectedDate = router.selectedDate, viewModel = vm, onBack = back,
                        onOpenBloodwork = {}, onOpenDoses = { dosesOpens++ }, onOpenFoodEnergy = {}, onOpenFoodCapture = {},
                    )
                    else -> error("Unexpected route $current")
                }
            }
        }
    }

    private fun awaitCheckIn() {
        compose.onNodeWithTag("journal.behaviours.page").assertIsDisplayed()
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodes(hasTestTag("journal.behaviours.addQuestion")).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun reach(control: SemanticsMatcher) {
        val vertical = SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange)
        compose.onAllNodes(vertical).assertCountEquals(1)
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(control)
        compose.onNode(control).performScrollTo().assertIsDisplayed().assertHasClickAction()
        val range = compose.onNode(vertical).fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        assertTrue("The host list must move", range.value() > 0f)
    }

    private fun link(tag: String) = (hasTestTag(tag) or hasAnyAncestor(hasTestTag(tag))) and hasClickAction()

    private fun assertSingleBack() {
        compose.onAllNodes(hasContentDescription("Back") and hasClickAction()).assertCountEquals(1)
        compose.onNodeWithTag("header.back").assertIsDisplayed().assertHasClickAction()
    }

    private fun goBack(system: Boolean = false) {
        assertSingleBack()
        if (system) compose.runOnIdle { dispatcher.onBackPressed() }
        else compose.onNodeWithTag("header.back").performClick()
        compose.runOnIdle { assertNull(router.topRoute) }
        compose.onNodeWithTag("header.back").assertDoesNotExist()
    }

    private val anchor = LocalDate.of(2026, 12, 22)
    private val breakfast = "Did you eat breakfast?"

    private fun openWithAnswers(history: Boolean, excludedDay: LocalDate? = null) {
        router.selectDate(anchor)
        BehavioursAdapter.runtimeAvailableOverride = { true }
        BehavioursAdapter.runtimeCallOverride = { operation, raw ->
            val args = JSONObject(raw)
            when (operation) {
                "journal.day", "journal.impactDays" -> {
                    val from = args.getString("from")
                    val to = args.getString("to")
                    val rows = JSONArray()
                    fun answer(daysAgo: Int, question: String, yes: Boolean) {
                        val day = anchor.minusDays(daysAgo.toLong()).toString()
                        if (day in from..to) rows.put(JSONObject().put("day", day)
                            .put("question", question).put("answeredYes", yes))
                    }
                    answer(0, breakfast, true)
                    answer(0, "Did you get daylight before noon?", true)
                    answer(0, "Late meal, after 20:00", false)
                    answer(32, "Daily note", true)
                    if (history) for (i in 1..22) answer(4 * i, breakfast, i <= 12)
                    JSONObject().put("day", anchor.toString()).put("from", from).put("to", to)
                        .put("entries", rows).toString()
                }
                "read.daysLeftOut" -> JSONArray(listOfNotNull(excludedDay?.toString())).toString()
                "read.series" -> {
                    // Same-day HRV and second-day sleep cover every answer. Only the
                    // following wakes can enter the comparison, even with fewer readings.
                    val offsets = when (args.getString("metric")) {
                        "hrv" -> ((1..4) + (13..18)).map { 4 * it - 1 } + (1..22).map { 4 * it }
                        "sleepMinutes" -> (1..14).map { 4 * it - 1 } + (1..22).map { 4 * it - 2 }
                        "charge" -> (1..22).map { 4 * it - 1 }
                        else -> null
                    }
                    offsets?.let {
                        val points = if (history) it + (1..22).map { i -> 4 * i + 1 } + (90..99) else listOf(0)
                        JSONArray(points.map { ago -> JSONObject()
                            .put("day", anchor.minusDays(ago.toLong()).toString()).put("value", 60 + ago) }).toString()
                    }
                }
                "biohack.behaviourRead", "biohack.doseRead.window" -> """{"journalRevision":0,"payloadsJson":[]}"""
                else -> null
            }
        }
        open()
        awaitCheckIn()
    }

    private fun awaitSpoken(label: String) {
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasContentDescription(label), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun preview(title: String, subtitle: String) {
        awaitSpoken("$title: $subtitle")
        compose.onNode(hasText(title) and hasText(subtitle) and hasClickAction()).assertExists()
    }

    // The lazy viewport extends underneath the floating dock. Bring the whole control into
    // the unobscured region before injecting a touch, even when it is in a tall list item.
    private fun journalTap(target: SemanticsMatcher, beforeTap: () -> Unit = {}) {
        val node = compose.onNode(target and hasClickAction()).performScrollTo().assertIsDisplayed()
        val viewport = compose.onNode(hasScrollToNodeAction()).fetchSemanticsNode().boundsInRoot
        val dock = compose.onNodeWithTag(GOOSE_DOCK_CAPTURE_TAG).fetchSemanticsNode().boundsInRoot
        val center = (viewport.top + dock.top) / 2f
        val original = node.fetchSemanticsNode().boundsInRoot
        compose.runOnIdle { router.journalBehavioursListState.dispatchRawDelta(original.center.y - center) }
        val visible = node.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue("target=$target before=$original after=$visible list=$viewport dock=$dock",
            visible.top >= viewport.top && visible.bottom <= dock.top && visible.height > 0)
        beforeTap()
        node.performTouchInput { click() }
    }

    private fun openOutcome(title: String, wire: String) {
        journalTap(hasText(title))
        compose.runOnIdle {
            val route = router.topRoute
            assertTrue("Tap on $title reached $route, door=${router.door}, modal=${router.modal}", route is GooseRoute.JournalEvidence)
            route as GooseRoute.JournalEvidence
            assertEquals(wire, route.outcome)
            assertEquals(anchor.toEpochDay(), route.anchorEpochDay)
        }
        compose.onNodeWithTag("journal.impact.page").assertIsDisplayed()
    }

    @Test fun threeAnswersTodayAreOneJournalDayAndNoFollowingNights() {
        openWithAnswers(history = false)
        compose.onNode(hasContentDescription("3 of ", substring = true) and
            hasContentDescription(" answered", substring = true), useUnmergedTree = true).assertExists()
        preview("HRV", "0 yes, 0 no · 0 of 10")
        compose.onNode(hasText("1 day with answers")).assertExists()
        preview("Sleep", "0 yes, 0 no · 0 of 10")
        openOutcome("HRV", "HRV (ms)")
        awaitSpoken("With breakfast: 0 of 10 nights. 10 more are needed")
        awaitSpoken("Without: 0 of 10 nights. 10 more are needed")
        assertExclusionRule("Nights without a reading and days marked for rest or illness are left out.")
    }

    @Test fun impactKeepsTheRestOrIllnessCountSeparateFromTheImportRule() {
        openWithAnswers(history = true, excludedDay = anchor.minusDays(3))
        preview("Sleep", "11 yes, 2 no · 2 of 10 · Next day")
        openOutcome("Sleep", "Sleep (min)")
        awaitSpoken("With breakfast: 11 of 10 nights. Enough")
        assertExclusionRule("1 night was left out for rest or illness. Nights without a reading are also excluded.")
    }

    @Test fun impactExclusionRuleWrapsWithoutClippingAt200PercentFontScale() {
        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale = 2f)) {
                GooseTheme {
                    BehaviourImpactPage(
                        state = BehaviourImpactState(
                            generation = 1L,
                            sourceRevision = 1L,
                            dayISO = anchor.toString(),
                            zoneID = "Australia/Perth",
                            source = "Sleep (min)",
                            missingReasons = emptyList(),
                            questionId = breakfast,
                            exposed = 10,
                            comparison = 2,
                            effect = null,
                            confidence = null,
                            excluded = 2,
                            adjustedP = null,
                            lower = null,
                            upper = null,
                            disclosure = "building",
                            trialEligible = false,
                        ),
                        send = {},
                    )
                }
            }
        }
        val rule = "2 nights were left out for rest or illness. Nights without a reading are also excluded. " +
            "Imported answers without a known behaviour date stay in Journal and do not count in this comparison."
        compose.onNode(hasText(rule)).performScrollTo().assertIsDisplayed()
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNode(hasText(rule), useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { read -> assertTrue(read(layouts)) }
        val layout = layouts.single()
        assertEquals(2f, layout.layoutInput.density.fontScale, 0f)
        assertTrue(layout.lineCount > 1)
        assertFalse(layout.cutsText())
        assertWholeWordsAtScale("With breakfast", fontScale = 2f)
        val breakfastLayout = assertWholeWordsAtScale("Breakfast", fontScale = 2f)
        assertEquals(1, breakfastLayout.lineCount)
    }

    @Test fun rankedImpactKeepsObservedDatesAndRelatedBehaviourWholeAt200PercentFontScale() {
        val intents = mutableListOf<BehaviourImpactIntent>()
        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale = 2f)) {
                GooseTheme {
                    BehaviourImpactPage(
                        state = BehaviourImpactState(
                            generation = 1L,
                            sourceRevision = 1L,
                            dayISO = anchor.toString(),
                            zoneID = "Australia/Perth",
                            source = "HRV (ms)",
                            missingReasons = emptyList(),
                            questionId = breakfast,
                            exposed = 11,
                            comparison = 10,
                            effect = -0.6,
                            confidence = 0.95,
                            excluded = 2,
                            adjustedP = 1.0,
                            lower = -8.0,
                            upper = 4.5,
                            disclosure = "no_clear_difference",
                            trialEligible = true,
                        ),
                        send = intents::add,
                    )
                }
            }
        }
        assertWholeWordsAtScale(
            label = "No clear difference",
            fontScale = 2f,
            scope = hasAnyAncestor(hasTestTag("journal.impact.rankedWell")),
        )
        assertWholeWordsAtScale("Observed dates", fontScale = 2f)
        compose.onNode(hasText("Observed dates") and hasClickAction())
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        assertEquals(PageAction.compare, intents.single().action)
        assertEquals("timeline", intents.single().draftId)
        assertWholeWordsAtScale("Comparison", fontScale = 2f)
        assertWholeWordsAtScale("Open $anchor on journal \u203A", fontScale = 2f)
        assertWholeWordsAtScale("With breakfast", fontScale = 2f)
        assertWholeWordsAtScale("11 of 10 nights", fontScale = 2f)
        assertWholeWordsAtScale("Without", fontScale = 2f)
        assertWholeWordsAtScale("10 of 10 nights", fontScale = 2f)
        assertWholeWordsAtScale("Behaviours", fontScale = 2f)
        assertWholeWordsAtScale(anchor.toString(), fontScale = 2f)
        assertWholeWordsAtScale("Change the behaviour", fontScale = 2f)
        val breakfastLayout = assertWholeWordsAtScale("Breakfast", fontScale = 2f)
        assertEquals(1, breakfastLayout.lineCount)
        compose.onNode(hasText("Change the behaviour") and hasClickAction())
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        assertEquals(PageAction.selectItem, intents.last().action)
        assertEquals("change_behaviour", intents.last().entityId)
    }

    private fun assertWholeWordsAtScale(
        label: String,
        fontScale: Float,
        scope: SemanticsMatcher? = null,
    ): TextLayoutResult {
        val matcher = if (scope != null) scope and hasText(label) else hasText(label)
        val node = compose.onNode(matcher, useUnmergedTree = true).performScrollTo().assertIsDisplayed()
        val layouts = mutableListOf<TextLayoutResult>()
        node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { read -> assertTrue(read(layouts)) }
        val layout = layouts.single()
        assertEquals(fontScale, layout.layoutInput.density.fontScale, 0f)
        assertFalse("$label clipped or overflowed: size=${layout.size}", layout.cutsText())
        val drawn = layout.layoutInput.text.text
        val lines = (0 until layout.lineCount).map { line ->
            drawn.substring(layout.getLineStart(line), layout.getLineEnd(line, visibleEnd = true))
                .replace('\u00A0', ' ')
                .replace("\u2060", "")
        }
        assertEquals("$label broke mid-word across lines: $lines", label, lines.joinToString(" "))
        return layout
    }

    private fun assertExclusionRule(nights: String) {
        val rule = "$nights Imported answers without a known behaviour date stay in Journal and do not count in this comparison."
        compose.onNode(hasText(rule)).performScrollTo().assertIsDisplayed()
    }

    @Test fun previewsUseEachMeasuredOutcomeAndTheSelectedBehaviour() {
        openWithAnswers(history = true)
        preview("HRV", "4 yes, 6 no · 4 of 10 · Next day")
        preview("Sleep", "12 yes, 2 no · 2 of 10 · Next day")
        preview("Recovery", "12 yes, 10 no · Open comparison · Next day")
        preview("Resting heart rate", "Comparison unavailable")
        openOutcome("Sleep", "Sleep (min)")
        compose.runOnIdle {
            val route = router.topRoute as GooseRoute.JournalEvidence
            assertEquals(breakfast, route.canonical)
            assertEquals("Sleep (min)", route.outcome)
            assertEquals(anchor.toEpochDay(), route.anchorEpochDay)
        }
        awaitSpoken("With breakfast: 12 of 10 nights. Enough")
        awaitSpoken("Without: 2 of 10 nights. 8 more are needed")
        compose.onNode(hasText("The day after the answer")).assertExists()
        goBack()
        awaitCheckIn()
        journalTap(hasText("Change ▾"))
        journalTap(hasText("Daylight before noon"))
        preview("Sleep", "0 yes, 0 no · 0 of 10")
        openOutcome("Resting heart rate", "Resting HR")
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasText("Comparison unavailable")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNode(hasText("Nights so far")).assertDoesNotExist()
        compose.onNode(hasText("Which day counts")).assertDoesNotExist()
    }

    @Test fun pushedBehavioursReachesOpenInJournalAndReturns() {
        open(GooseRoute.Journal)
        awaitCheckIn()
        reach(hasText("Open in Journal") and hasClickAction())
        goBack()
        compose.onNodeWithTag(JOURNAL_SEGMENTS_TAG).assertIsDisplayed()
    }

    private data class Position(val item: Any, val index: Int, val offset: Int)

    private fun position() = compose.runOnIdle {
        val list = router.journalBehavioursListState
        val first = list.layoutInfo.visibleItemsInfo.first { it.index == list.firstVisibleItemIndex }
        Position(first.key, first.index, list.firstVisibleItemScrollOffset)
    }

    private fun openImpactFromJournalEnd(): Position {
        awaitCheckIn()
        reach(link("behaviours.trials"))
        compose.runOnIdle { assertTrue(router.journalBehavioursListState.canScrollBackward) }
        val impact = compose.onNode(link("behaviours.impact")).performScrollTo().assertIsDisplayed()
        val before = position()
        impact.performClick()
        compose.onNodeWithTag("journal.impact.page").assertIsDisplayed()
        assertSingleBack()
        val question = compose.runOnIdle { (router.topRoute as GooseRoute.JournalEvidence).canonical }
        val title = hasTestTag("header.title") and hasText(behaviourImpactTitle(question))
        assertTrue(compose.onAllNodes(title).fetchSemanticsNodes().any { it.boundsInRoot.height > 0f })
        reach(hasText("Change the behaviour") and hasClickAction())
        return before
    }

    private fun assertRestored(before: Position, linkTag: String = "behaviours.impact") {
        // Do not scroll to the link here. A short loading card can still scroll a few pixels
        // after it has already thrown away the offset within the full list of questions.
        awaitCheckIn()
        compose.runOnIdle { assertTrue(router.journalBehavioursListState.canScrollBackward) }
        assertEquals(before, position())
        compose.onNode(link(linkTag)).assertIsDisplayed()
    }

    @Test fun journalBehavioursOpensImpactAndReturnsToItsList() {
        router.selectJournalSegment(JournalSegment.Doses)
        open()
        compose.onNode(hasText("Behaviours") and link(JOURNAL_SEGMENTS_TAG)).assertIsDisplayed().performClick()
        val before = openImpactFromJournalEnd()
        goBack()
        assertRestored(before)
    }

    @Test fun systemBackRestoresTheSameBehaviourItemAndOffset() {
        open()
        val before = openImpactFromJournalEnd()
        goBack(system = true)
        assertRestored(before)
    }

    @Test fun changeTheBehaviourReturnsToTheSameJournalPosition() {
        open()
        val before = openImpactFromJournalEnd()
        compose.onNode(hasText("Change the behaviour") and hasClickAction()).performClick()
        compose.runOnIdle { assertNull(router.topRoute) }
        assertRestored(before)
    }

    @Test fun journalHasOneTrialsLinkAndSystemBackRestoresItsPosition() {
        open()
        awaitCheckIn()
        val trials = link("behaviours.trials")
        reach(trials)
        compose.onNodeWithTag("journal.behaviours.related.trials").assertDoesNotExist()
        compose.onAllNodes(hasText("Trials") and hasClickAction()).assertCountEquals(1)
        lateinit var before: Position
        journalTap(trials) { before = position() }
        compose.runOnIdle { assertEquals(GooseRoute.BiohackLab, router.topRoute) }
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasTestTag("biohack.trials.page")).fetchSemanticsNodes().any { it.boundsInRoot.height > 0 }
        }
        compose.onNodeWithTag("biohack.trials.page").assertIsDisplayed()
        assertSingleBack()
        reach(hostDoses())
        compose.onNodeWithTag("biohack.trials.newTrial").assertIsDisplayed().performClick()
        compose.onNodeWithTag("biohack.trials.setupCard").assertIsDisplayed()
        goBack(system = true)
        assertRestored(before, "behaviours.trials")
    }

    @Test fun differentJournalDayDoesNotInheritTheImpactPosition() {
        open()
        openImpactFromJournalEnd()
        compose.runOnIdle {
            router.journalActiveDays = router.journalActiveDays.with(JournalSegment.Behaviours, router.selectedEpochDay - 1)
        }
        goBack()
        awaitCheckIn()
        val after = position()
        assertEquals(0, after.index)
        assertEquals(0, after.offset)
    }

    @Test fun differentStoreGenerationDoesNotInheritTheImpactPosition() {
        open()
        openImpactFromJournalEnd()
        compose.runOnIdle {
            val admission = (RuntimeEnvironment.getApplication() as TestBleApplication).writerAdmission
            admission.publishStoreGeneration(admission.currentGeneration() + 1)
        }
        goBack(system = true)
        awaitCheckIn()
        val after = position()
        assertEquals(0, after.index)
        assertEquals(0, after.offset)
    }

    // The child also has a Doses link. The host's final row follows the food summary and blood markers.
    private fun hostDoses() = hasText("Doses") and hasClickAction() and !hasAnyAncestor(hasTestTag("biohack.trials.page"))

    @Test fun moreOpensTrialsReachesTheHostDosesLinkAndReturns() {
        router.selectDoor(GooseDoor.More)
        open()
        val trials = link("more.trials")
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(trials)
        compose.onNode(trials).performScrollTo().assertIsDisplayed().performClick()
        assertSingleBack()
        val newTrial = compose.onNodeWithTag("biohack.trials.newTrial").assertIsDisplayed().assertHasClickAction()
        newTrial.performClick()
        compose.onNodeWithTag("biohack.trials.setupCard").assertIsDisplayed()
        newTrial.performClick()
        compose.onNodeWithTag("biohack.trials.setupCard").assertDoesNotExist()
        reach(hostDoses())
        newTrial.assertIsDisplayed()
        compose.onNode(hostDoses()).performClick()
        compose.runOnIdle { assertEquals(1, dosesOpens) }
        goBack()
        compose.onNodeWithTag("screen.more").assertIsDisplayed()
    }
}
