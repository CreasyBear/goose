package com.noop.ui.goals

import android.app.Application
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnySibling
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.unit.Density
import androidx.compose.material3.Text
import androidx.compose.ui.text.style.TextOverflow
import com.noop.core.CoreGoalEditor
import com.noop.core.CoreGoals
import kotlinx.coroutines.CompletableDeferred
import com.noop.core.CoreLongTermGoals
import com.noop.ui.designsystem.GooseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The Goals page and its editor against synthetic core answers: every tap reaches the core op it names, and each
 * write is followed by a fresh snapshot, so the page never shows a goal the core did not store.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "en-rUS-w360dp-h800dp")
class GoalsScreenTest {
    @get:Rule val compose = createComposeRule()

    private fun page(bridge: FakeGoalsBridge, fontScale: Float = 1f) {
        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale)) {
                GooseTheme { GoalsScreen(bridge = bridge, onBack = {}) }
            }
        }
        compose.waitForIdle()
    }

    /** A lazy row is composed only once scrolled to: bring [text] into the page's window first. */
    private fun shown(text: String): SemanticsNodeInteraction {
        compose.onAllNodes(hasScrollToNodeAction()).onFirst().performScrollToNode(hasText(text))
        return compose.onNodeWithText(text)
    }

    private fun tab(name: String) = compose.onNode(hasText(name) and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab))

    private fun editor(mode: GoalEditorMode, bridge: FakeGoalsBridge, closed: MutableList<Boolean>) {
        compose.setContent { GooseTheme { GoalEditorBody(mode, bridge) { closed += it } } }
        compose.waitForIdle()
    }

    @Test
    fun theAllTabCountsStartedGoalsOnCourseWithoutASlash() {
        page(FakeGoalsBridge())
        compose.onNodeWithText("ON COURSE · ALL").assertExists()
        // Week (on track) and long-term (on track) are on course; today's open check is still to do.
        compose.onNodeWithContentDescription("2").assertExists()
        compose.onNodeWithText("of\u00A03 on\u00A0course", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("1\u00A0to do").assertExists()
        compose.onAllNodesWithText("1\u00A0of\u00A01 on course").assertCountEquals(2)
        compose.onNodeWithText("0\u00A0of\u00A01 on course").assertExists()
        compose.onNodeWithText("Counted on this phone · up to 6 weekly and monthly goals").assertExists()
        compose.onNodeWithText("Tap a horizon to see its goals").assertExists()
        compose.onAllNodesWithText("/", substring = true).assertCountEquals(0)
    }

    @Test
    fun aTabPlotsItsGoalsWithThePaceTickAndPinsOneIntoTheReadout() {
        page(FakeGoalsBridge())
        tab("Week").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("ON COURSE · THIS WEEK").assertExists()
        compose.onNodeWithText("of\u00A01 on\u00A0course", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("Counted on this phone · tick = where you should be by now").assertExists()
        compose.onNodeWithText("Tap a goal to see its pace").assertExists()
        // 2 of 4 against a tick at 0.3 is on track (0.2 ahead of it is under the engine's ahead margin).
        compose.onAllNodesWithText("on track").onFirst().assertExists()
        compose.onAllNodesWithText("Workouts").onFirst().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Workouts · 2\u00A0of\u00A04 · 1\u00A0a\u00A0day · 5 days left").assertExists()
        compose.onNodeWithText("Open ›").performClick()
        compose.waitForIdle()
        shown("2 weeks in a row · best 5").assertExists()
    }

    @Test
    fun behindGoalsComeFirstAndAreNamedInTheContextLine() {
        val bridge = FakeGoalsBridge()
        val p1 = bridge.output!!.period.single()
        val behind = p1.copy(id = "p2", metric = "workingSets", current = 0.0, fraction = 0.0, state = "behind", currentStreak = 0)
        bridge.output = bridge.output!!.copy(period = listOf(p1, behind))
        page(bridge)
        tab("Week").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Working sets behind").assertExists()
        val sets = compose.onAllNodesWithText("Working sets").onFirst().getUnclippedBoundsInRoot()
        val workouts = compose.onAllNodesWithText("Workouts").onFirst().getUnclippedBoundsInRoot()
        assertTrue("the behind goal is plotted above the one on track", sets.top < workouts.top)
    }

    @Test
    fun aDailyCheckTogglesThroughTheCoreAndReReads() {
        val bridge = FakeGoalsBridge()
        page(bridge)
        shown("Drink 2 litres")
        compose.onNode(isToggleable() and hasAnySibling(hasAnyDescendantText("Drink 2 litres"))).performClick()
        compose.waitForIdle()
        assertEquals(listOf("toggle:water:2026-12-08"), bridge.calls)
        assertEquals("the write is followed by a fresh snapshot", 2, bridge.snapshots)
    }

    @Test
    fun aPeriodGoalPausesAndRetargetsThroughTheCore() {
        val bridge = FakeGoalsBridge()
        page(bridge)
        shown("Workouts").performClick()
        shown("2 weeks in a row · best 5").assertExists()
        shown("Reached in 1 of the last 2 weeks.").assertExists()
        compose.onNodeWithText("Pause").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Increase Target").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(listOf("changePeriod:p1:pause", "changePeriod:p1:setTarget:5.0"), bridge.calls)
    }

    @Test
    fun twoQuickTapsStepTheTargetTwiceFromWhatTheCoreStored() {
        val bridge = FakeGoalsBridge()
        page(bridge)
        shown("Workouts").performClick()
        val plus = compose.onNodeWithContentDescription("Increase Target").performScrollTo()
        // Both taps land while the first write is held, before its re-read reaches the stepper.
        val gate = CompletableDeferred<Unit>()
        bridge.writeGate = gate
        plus.performClick()
        plus.performClick()
        compose.waitForIdle()
        gate.complete(Unit)
        compose.waitForIdle()
        assertEquals(listOf("changePeriod:p1:setTarget:5.0", "changePeriod:p1:setTarget:6.0"), bridge.calls)
    }

    @Test
    fun removingAGoalAsksFirst() {
        val bridge = FakeGoalsBridge()
        page(bridge)
        shown("Workouts").performClick()
        compose.onNodeWithText("Delete goal").performScrollTo().performClick()
        compose.waitForIdle()
        assertTrue("nothing is removed before the confirm", bridge.calls.isEmpty())
        compose.onNodeWithText("Delete this goal?").assertExists()
        compose.onAllNodesWithText("Delete goal").onLast().performClick()
        compose.waitForIdle()
        assertEquals(listOf("changePeriod:p1:remove"), bridge.calls)
    }

    @Test
    fun aLongTermGoalOpensItsJourneyAndChangesThroughTheCore() {
        val bridge = FakeGoalsBridge()
        page(bridge)
        shown("Run a 10k").performClick()
        compose.waitForIdle()
        shown("Week 3 of 12").assertExists()
        shown("Set aside").performClick()
        compose.waitForIdle()
        assertEquals(listOf("changeLongTerm:00000000-0000-0000-0000-000000000001:setAside"), bridge.calls)
    }

    @Test
    fun recordsOpenToBadgesAndPastGoals() {
        val bridge = FakeGoalsBridge()
        page(bridge)
        shown("Badges & streaks").performClick()
        shown("Steps · First 10k day").assertExists()
        shown("Badges, streaks and records")
        compose.onAllNodes(isToggleable()).onLast().performClick()
        compose.waitForIdle()
        assertEquals(listOf("motivation:false"), bridge.calls)
        shown("Past goals").performClick()
        shown("Sleep 7 h").assertExists()
    }

    @Test
    fun aFailedWriteShowsTheCoreReason() {
        val bridge = object : GoalsBridgeDelegate(FakeGoalsBridge()) {
            override suspend fun toggleAction(actionId: String, day: String) = CoreGoals.Change(false, "limitReached")
        }
        compose.setContent { GooseTheme { GoalsScreen(bridge = bridge, onBack = {}) } }
        compose.waitForIdle()
        shown("Drink 2 litres")
        compose.onNode(isToggleable() and hasAnySibling(hasAnyDescendantText("Drink 2 litres"))).performClick()
        compose.waitForIdle()
        shown("You have reached your limit of 6 weekly and monthly goals. End one first.").assertExists()
    }

    @Test
    fun withNoGoalsTheMajorOffersTheWayIn() {
        val bridge = FakeGoalsBridge()
        bridge.output = bridge.output!!.copy(period = emptyList(), longTerm = emptyList(), today = emptyList(), daily = emptyList())
        page(bridge)
        compose.onNodeWithText("No goals yet").assertExists()
        // B-05: the no-value headline is a thin `—` text, not a Monument figure.
        compose.onNode(hasText("—") and androidx.compose.ui.test.hasAnyAncestor(androidx.compose.ui.test.hasTestTag(com.noop.ui.designsystem.MAJOR_HEADLINE_TAG)), useUnmergedTree = true).assertExists()
        compose.onNodeWithText("Choose a goal ›").assertExists()
        shown("Set up with questions").assertExists()
    }

    @Test
    fun whileLoadingTheMajorHoldsItsFrameAndNeverShowsZero() {
        val never = CompletableDeferred<CoreGoals.Output?>()
        val bridge = object : GoalsBridgeDelegate(FakeGoalsBridge()) {
            override suspend fun snapshot(): CoreGoals.Output? = never.await()
        }
        compose.setContent { GooseTheme { GoalsScreen(bridge = bridge, onBack = {}) } }
        compose.waitForIdle()
        compose.onNodeWithText("Reading goals…").assertExists()
        compose.onNodeWithContentDescription("0").assertDoesNotExist()
        compose.onNodeWithContentDescription("New goal").assertDoesNotExist()
    }

    @Test
    fun theWholePageFitsA360dpPhoneAt13xWithoutEllipsis() {
        page(FakeGoalsBridge(), fontScale = 1.3f)
        compose.assertNoTextCut()
        tab("Week").performClick()
        compose.waitForIdle()
        compose.onAllNodesWithText("Workouts").onFirst().performClick()
        compose.waitForIdle()
        compose.assertNoTextCut()
        shown("Badges & streaks")
        compose.assertNoTextCut()
    }

    @Test
    fun theCutCheckSeesAnEllipsisAndPassesTextThatFits() {
        compose.setContent {
            GooseTheme {
                androidx.compose.foundation.layout.Column {
                    Text("fits", maxLines = 1)
                    Text("a sentence far too long to fit on one line of a 360 dp phone at any size at all", maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        compose.waitForIdle()
        val failure = runCatching { compose.assertNoTextCut() }.exceptionOrNull()
        assertTrue("the ellipsised line is caught", failure?.message?.contains("far too long") == true)
        assertTrue("the line that fits is not", failure?.message?.contains("[fits") != true)
    }

    @Test
    fun thePlusSheetLeadsWithTheGuidedSetup() {
        val picked = mutableListOf<GoalEditorMode>()
        compose.setContent { GooseTheme { GoalEditorBody(GoalEditorMode.Pick, FakeGoalsBridge(), onPick = { picked += it }, onClose = {}) } }
        compose.waitForIdle()
        val guided = compose.onNodeWithText("Set up with a few questions").getUnclippedBoundsInRoot()
        val catalog = compose.onNodeWithText("From the catalog").getUnclippedBoundsInRoot()
        assertTrue(guided.top < catalog.top)
        compose.onNodeWithText("Weekly goal").performClick()
        compose.onNodeWithText("Set up with a few questions").performClick()
        assertEquals(listOf(GoalEditorMode.NewPeriod("week"), GoalEditorMode.NewCustom), picked)
    }

    // ---- Editor round trips ----------------------------------------------------------------------------------

    @Test
    fun dailyEditorStepsThroughTheCoresValuesAndSaves() {
        val bridge = FakeGoalsBridge()
        val closed = mutableListOf<Boolean>()
        editor(GoalEditorMode.Daily(bridge.output!!.daily.single()), bridge, closed)
        compose.onNodeWithText("8,000 steps").assertExists()
        compose.onNodeWithContentDescription("Increase Target").performClick()
        compose.onNodeWithText("10,000 steps").assertExists()
        compose.onNodeWithContentDescription("Increase Target").assertIsNotEnabled()
        compose.onNodeWithText("Done").performClick()
        compose.waitForIdle()
        assertEquals(listOf("saveDaily:steps:10000.0:true"), bridge.calls)
        assertEquals(listOf(true), closed)
    }

    @Test
    fun dailyEditorTurnsTheSlotOff() {
        val bridge = FakeGoalsBridge()
        val closed = mutableListOf<Boolean>()
        editor(GoalEditorMode.Daily(bridge.output!!.daily.single()), bridge, closed)
        compose.onNodeWithText("Turn this goal off").performClick()
        compose.waitForIdle()
        assertEquals(listOf("turnOffDaily:steps"), bridge.calls)
    }

    @Test
    fun periodEditorAddsTheChosenMetricAtTheChosenTarget() {
        val bridge = FakeGoalsBridge()
        val closed = mutableListOf<Boolean>()
        editor(GoalEditorMode.NewPeriod("week"), bridge, closed)
        compose.onNodeWithText("No distance yet").assertExists()
        compose.onNodeWithText("Workouts").performClick()
        compose.onNodeWithContentDescription("Increase Target").performClick()
        compose.onNodeWithText("Create goal").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(listOf("addPeriod:workouts:week:4.0"), bridge.calls)
        assertEquals(listOf(true), closed)
    }

    @Test
    fun longTermEditorDraftsThenCreatesWhatTheCoreSuggested() {
        val bridge = FakeGoalsBridge()
        val closed = mutableListOf<Boolean>()
        editor(GoalEditorMode.NewLongTerm, bridge, closed)
        compose.onNodeWithText("No VO₂max yet").assertExists()
        compose.onNodeWithText("Run a 10k").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("About 1 km a week").assertExists()
        compose.onNodeWithContentDescription("Increase Target").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Create goal").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(listOf("ltDraft:run10k:suggest", "ltDraft:run10k:none", "ltCreate:run10k:11.0:null:false"), bridge.calls)
        assertEquals("Run a 10k", bridge.lastLtState!!.title)
        assertEquals(listOf(true), closed)
    }

    @Test
    fun onboardingWalksTheCoresStepsAndCommits() {
        val bridge = FakeGoalsBridge()
        val closed = mutableListOf<Boolean>()
        editor(GoalEditorMode.NewCustom, bridge, closed)
        compose.onNodeWithText("A few quick questions.").assertExists()
        compose.onNodeWithText("Next").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Run").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Next").performClick()
        compose.waitForIdle()
        compose.onNode(hasSetTextAction() and hasAnyDescendantText("Goal")).performTextReplacement("10k by spring")
        compose.waitForIdle()
        compose.onNodeWithText("Next").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Next").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Set my goal").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(
            listOf("onboarding:advance", "onboarding:kind:run", "onboarding:advance", "onboarding:advance", "onboarding:advance",
                   "onboarding:commit", "committed:10k by spring:null"),
            bridge.calls,
        )
        assertEquals(listOf(true), closed)
    }

    @Test
    fun editorLoadsAGoalAndSavesTheChangedDraft() {
        val bridge = FakeGoalsBridge()
        val closed = mutableListOf<Boolean>()
        editor(GoalEditorMode.EditCustom("g1"), bridge, closed)
        compose.onNode(hasSetTextAction() and hasAnyDescendantText("To (km)")).performTextReplacement("12")
        compose.waitForIdle()
        compose.onNodeWithText("Done").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(listOf("editor:save:g1:null"), bridge.calls)
        assertEquals("12", bridge.lastEditorDraft!!.target)
        assertEquals(listOf(true), closed)
    }

    // ---- Replace it / Keep both: the core's choice when another goal covers the same ground ----------------------

    private fun catalogCreate(bridge: FakeGoalsBridge, closed: MutableList<Boolean>) {
        editor(GoalEditorMode.NewLongTerm, bridge, closed)
        compose.onNodeWithText("Run a 10k").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Create goal").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("You already track this with “Run 5k”.", substring = true).assertExists()
        assertTrue("nothing closes before the wearer chooses", closed.isEmpty())
    }

    @Test
    fun aCatalogGoalOnTheSameMeasureCanReplaceTheOldOne() {
        val bridge = FakeGoalsBridge().apply { sameMeasure = true }
        val closed = mutableListOf<Boolean>()
        catalogCreate(bridge, closed)
        compose.onNodeWithText("Replace it").performClick()
        compose.waitForIdle()
        assertEquals(listOf("ltCreate:run10k:10.0:null:false", "ltCreate:run10k:10.0:old-id:false"), bridge.calls.filter { it.startsWith("ltCreate") })
        assertEquals(listOf(true), closed)
    }

    @Test
    fun aCatalogGoalOnTheSameMeasureCanBeKeptBesideTheOldOne() {
        val bridge = FakeGoalsBridge().apply { sameMeasure = true }
        val closed = mutableListOf<Boolean>()
        catalogCreate(bridge, closed)
        compose.onNodeWithText("Keep both").performClick()
        compose.waitForIdle()
        assertEquals(listOf("ltCreate:run10k:10.0:null:false", "ltCreate:run10k:10.0:null:true"), bridge.calls.filter { it.startsWith("ltCreate") })
        assertEquals(listOf(true), closed)
    }

    private fun guidedToTheLastStep(bridge: FakeGoalsBridge, closed: MutableList<Boolean>) {
        editor(GoalEditorMode.NewCustom, bridge, closed)
        repeat(2) { compose.onNodeWithText("Next").performScrollTo().performClick(); compose.waitForIdle() }
        compose.onNode(hasSetTextAction() and hasAnyDescendantText("Goal")).performTextReplacement("10k by spring")
        compose.waitForIdle()
        repeat(2) { compose.onNodeWithText("Next").performScrollTo().performClick(); compose.waitForIdle() }
        compose.onNodeWithText("Set my goal").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Replace your existing goal?").assertExists()
        assertTrue("nothing is committed before the wearer chooses", bridge.calls.none { it.startsWith("committed") })
    }

    @Test
    fun aGuidedGoalOfAnActiveKindCanReplaceIt() {
        val bridge = FakeGoalsBridge().apply { limitKind = true }
        val closed = mutableListOf<Boolean>()
        guidedToTheLastStep(bridge, closed)
        compose.onNodeWithText("Replace it").performClick()
        compose.waitForIdle()
        assertEquals("committed:10k by spring:old-id", bridge.calls.last())
        assertEquals(listOf(true), closed)
    }

    @Test
    fun aGuidedGoalOfAnActiveKindCanBeKeptBesideIt() {
        val bridge = FakeGoalsBridge().apply { limitKind = true }
        val closed = mutableListOf<Boolean>()
        guidedToTheLastStep(bridge, closed)
        compose.onNodeWithText("Keep both").performClick()
        compose.waitForIdle()
        assertEquals("committed:10k by spring:null", bridge.calls.last())
        assertEquals(listOf(true), closed)
    }

    private fun editorSave(bridge: FakeGoalsBridge, closed: MutableList<Boolean>) {
        editor(GoalEditorMode.EditCustom("g1"), bridge, closed)
        compose.onNodeWithText("Done").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Replace your existing goal?").assertExists()
        assertTrue("nothing is saved before the wearer chooses", bridge.calls.isEmpty())
    }

    @Test
    fun anEditedGoalOfAnActiveKindCanReplaceIt() {
        val bridge = FakeGoalsBridge().apply { limitKind = true }
        val closed = mutableListOf<Boolean>()
        editorSave(bridge, closed)
        compose.onNodeWithText("Replace it").performClick()
        compose.waitForIdle()
        assertEquals(listOf("editor:save:g1:old-id"), bridge.calls)
        assertEquals(listOf(true), closed)
    }

    @Test
    fun anEditedGoalOfAnActiveKindCanBeKeptBesideIt() {
        val bridge = FakeGoalsBridge().apply { limitKind = true }
        val closed = mutableListOf<Boolean>()
        editorSave(bridge, closed)
        compose.onNodeWithText("Keep both").performClick()
        compose.waitForIdle()
        assertEquals(listOf("editor:save:g1:null"), bridge.calls)
        assertEquals(listOf(true), closed)
    }

    @Test
    fun withNoRoomForAnotherGoalTheGuidedSetupOnlyOffersReplace() {
        val bridge = FakeGoalsBridge().apply { limitKind = true; hasRoom = false }
        val closed = mutableListOf<Boolean>()
        guidedToTheLastStep(bridge, closed)
        compose.onNodeWithText("Keep both").assertDoesNotExist()
        compose.onNodeWithText("Replace it").performClick()
        compose.waitForIdle()
        assertEquals("committed:10k by spring:old-id", bridge.calls.last())
        assertEquals(listOf(true), closed)
    }

    @Test
    fun withNoRoomForAnotherGoalTheEditorOnlyOffersReplace() {
        val bridge = FakeGoalsBridge().apply { limitKind = true; hasRoom = false }
        val closed = mutableListOf<Boolean>()
        editorSave(bridge, closed)
        compose.onNodeWithText("Keep both").assertDoesNotExist()
        compose.onNodeWithText("Replace it").performClick()
        compose.waitForIdle()
        assertEquals(listOf("editor:save:g1:old-id"), bridge.calls)
        assertEquals(listOf(true), closed)
    }

    private val unavailable = object : GoalsBridgeDelegate(FakeGoalsBridge()) {
        override suspend fun catalog(): CoreLongTermGoals.Catalog? = null
        override suspend fun snapshot(): CoreGoals.Output? = null
    }

    @Test
    fun anEditorWhoseLoaderGetsNothingSaysUnavailableInsteadOfLoadingForever() {
        compose.setContent { GooseTheme { GoalEditorBody(GoalEditorMode.NewLongTerm, unavailable) {} } }
        compose.waitForIdle()
        compose.onNodeWithText("Goals are not available right now.").assertExists()
    }

    @Test
    fun anUnavailablePageOffersRetryAndNoEditorThatCouldNotLoad() {
        val calls = mutableListOf<Unit>()
        val counting = object : GoalsBridgeDelegate(unavailable) {
            override suspend fun snapshot(): CoreGoals.Output? { calls += Unit; return null }
        }
        compose.setContent { GooseTheme { GoalsScreen(bridge = counting, onBack = {}) } }
        compose.waitForIdle()
        compose.onNodeWithText("Goals couldn’t load on this phone").assertExists()
        compose.onNodeWithText("Goals unavailable right now").assertExists()
        compose.onNodeWithContentDescription("New goal").assertDoesNotExist()
        compose.onNodeWithText("Retry").performClick()
        compose.waitForIdle()
        assertEquals("Retry reads the core again", 2, calls.size)
    }

    @Test
    fun theReplaceDialogSaysWhatHappensToTheOldGoal() {
        val bridge = FakeGoalsBridge().apply { limitKind = true }
        val closed = mutableListOf<Boolean>()
        editorSave(bridge, closed)
        compose.onNodeWithText("Replace closes your current goal and keeps it, with its history, in Past goals.", substring = true).assertExists()
    }

    @Test
    fun anAnswerThatOmitsHasRoomNeverOffersKeepBoth() {
        val bridge = object : GoalsBridgeDelegate(FakeGoalsBridge().apply { limitKind = true }) {
            override suspend fun editor(id: String, draft: CoreGoalEditor.Draft?, op: String?, to: String?, acknowledging: Boolean, replacing: String?) =
                GoalsFixtures.editor(draft ?: CoreGoalEditor.Draft(title = "Run a 10k", baseline = "5", target = "10"), limitKind = true, hasRoom = null)
        }
        compose.setContent { GooseTheme { GoalEditorBody(GoalEditorMode.EditCustom("g1"), bridge) {} } }
        compose.waitForIdle()
        compose.onNodeWithText("Done").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Replace it").assertExists()
        compose.onNodeWithText("Keep both").assertDoesNotExist()
    }

}

private fun hasAnyDescendantText(text: String) = androidx.compose.ui.test.hasAnyDescendant(hasText(text)).or(hasText(text))

/** Forwards to [inner]; a test overrides the one call it wants to fail. */
open class GoalsBridgeDelegate(private val inner: GoalsBridge) : GoalsBridge by inner
