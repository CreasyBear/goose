package com.noop.ui.goose

import android.os.Looper
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.noop.NoopApplication
import com.noop.TestBleApplication
import com.noop.data.JournalStore
import com.noop.readmodel.DietPlanState
import com.noop.readmodel.FoodDayIntent
import com.noop.readmodel.FoodDayState
import com.noop.readmodel.FoodEnergyState
import com.noop.readmodel.FoodMealSummary
import com.noop.readmodel.FoodSettingsState
import com.noop.readmodel.FoodWeekState
import com.noop.readmodel.PageAction
import com.noop.ui.DietPlanPage
import com.noop.ui.FoodDayPage
import com.noop.ui.FoodEnergyPage
import com.noop.ui.FoodSettingsPage
import com.noop.ui.FoodWeekPage
import com.noop.ui.cutsText
import com.noop.ui.designsystem.Action
import com.noop.ui.designsystem.BarMode
import com.noop.ui.designsystem.Core14Type
import com.noop.ui.designsystem.GOOSE_COMPACT_SWITCH_SEGMENT_TAG
import com.noop.ui.designsystem.GOOSE_DATE_STEPPER_TAG
import com.noop.ui.designsystem.GooseBadgeTag
import com.noop.ui.designsystem.GooseBar
import com.noop.ui.designsystem.GooseCompactSwitch
import com.noop.ui.designsystem.GooseDateStepper
import com.noop.ui.designsystem.GooseOrb
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseStrapWording
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.OrbSpec
import com.noop.ui.designsystem.Signal
import com.noop.ui.designsystem.components.GooseText
import com.noop.ui.designsystem.gooseDateStepperLabel
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

private const val TEST_FOOD_HEADER_CONTROLS_TAG = "food_header_controls"
private const val TEST_FOOD_SEGMENT_TAG = "food_segment_switch"
private const val TEST_JOURNAL_TOP_TABS_TAG = "journal_top_tabs"

internal enum class SyntheticFoodChild(val label: String) {
    LOG("Log"),
    ENERGY("Energy"),
    PLAN("Plan"),
}

internal enum class SyntheticJournalTab(val label: String) {
    DOSES("Doses"),
    FOOD("Food"),
    BEHAVIOURS("Behaviours"),
}

/**
 * Rebinds the synthetic Journal date stepper and header switch directly onto [FoodDayPage],
 * [FoodEnergyPage], [DietPlanPage], [FoodWeekPage], and [FoodSettingsPage] (`DC-P3FBW-536`).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = TestBleApplication::class, qualifiers = "en-rUS-w412dp-h915dp")
class FoodDateBarTest {
    companion object {
        @JvmStatic
        @org.junit.AfterClass
        fun tearDownFakeBiohackSeam() {
            com.noop.biohack.FakeCoreBiohackSeam.uninstall()
        }
    }

    init { Snapshot.sendApplyNotifications() }
    @org.junit.Before fun installFakeBiohackSeam() { com.noop.biohack.FakeCoreBiohackSeam.install() }
    @get:Rule val ui = createComposeRule()

    private val zone: ZoneId = ZoneId.systemDefault()
    private val today: LocalDate = com.noop.domain.logicalDayNow(zone)
    private val picked = mutableListOf<LocalDate>()
    private val segments = mutableListOf<SyntheticFoodChild>()
    private val foodDayIntents = mutableListOf<FoodDayIntent>()
    private var hub = 0

    private fun defaultMealsFor(day: LocalDate): List<FoodMealSummary> {
        val iso = day.toString()
        val epoch = day.atTime(8, 30).atZone(zone).toEpochSecond()
        return when (day) {
            today.minusDays(2) -> listOf(
                FoodMealSummary(id = "meal:$iso:skyr", title = "Skyr", epochSec = epoch, kcal = 160.0, proteinG = 22.0, slot = "breakfast"),
            )
            today.minusDays(1) -> listOf(
                FoodMealSummary(id = "meal:$iso:oats", title = "Oats", epochSec = epoch, kcal = 310.0, proteinG = 12.0, slot = "breakfast"),
            )
            else -> listOf(
                FoodMealSummary(id = "meal:$iso:bowl", title = "Salmon Bowl", epochSec = epoch, kcal = 540.0, proteinG = 42.0, slot = "lunch"),
            )
        }
    }

    private fun showFoodTab(day: LocalDate, fontScale: Float = 1f, includeJournalTabs: Boolean = false) =
        showFood(day, asTab = true, fontScale = fontScale, includeJournalTabs = includeJournalTabs)

    private fun showFood(
        day: LocalDate,
        asTab: Boolean,
        fontScale: Float = 1f,
        includeJournalTabs: Boolean = false,
    ) {
        val words = if (asTab) GooseStrapWording("Synced · 82%", Signal.Recovery) else null
        ui.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale)) {
                GooseTheme {
                    SyntheticJournalFoodShell(
                        initialDay = day,
                        today = today,
                        zone = zone,
                        asTab = asTab,
                        includeJournalTabs = includeJournalTabs,
                        strap = { words },
                        onSelectDate = { picked += it },
                        onSegmentChanged = { segments += it },
                        onOpenStrapHub = { hub++ },
                        onFoodDayIntent = { foodDayIntents += it },
                        seedMealsForDay = ::defaultMealsFor,
                    )
                }
            }
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        ui.waitForIdle()
    }

    @After fun leaveSampleMode() {
        picked.clear()
        segments.clear()
        foodDayIntents.clear()
        hub = 0
        runBlocking {
            val admission = NoopApplication.writerAdmissionOrNull(RuntimeEnvironment.getApplication())
            if (admission?.isSampleMode == true) admission.exitSampleMode()
            runCatching { Shadows.shadowOf(Looper.getMainLooper()).idle() }
        }
    }

    private fun inBar(description: String): SemanticsNodeInteraction =
        ui.onNode(hasContentDescription(description) and hasAnyAncestor(hasTestTag(GOOSE_DATE_STEPPER_TAG)))

    private fun settingsOrb(): SemanticsNodeInteraction =
        ui.onNode(hasContentDescription("Settings") and hasAnyAncestor(hasTestTag(TEST_FOOD_HEADER_CONTROLS_TAG)))

    private fun segmentTab(segment: SyntheticFoodChild): SemanticsNodeInteraction =
        ui.onNode(hasTestTag("$GOOSE_COMPACT_SWITCH_SEGMENT_TAG.seg_${segment.name}") and hasAnyAncestor(hasTestTag(TEST_FOOD_HEADER_CONTROLS_TAG)))

    private fun journalTopTab(tab: SyntheticJournalTab): SemanticsNodeInteraction =
        ui.onNode(hasTestTag("$GOOSE_COMPACT_SWITCH_SEGMENT_TAG.jtab_${tab.name}") and hasAnyAncestor(hasTestTag(TEST_JOURNAL_TOP_TABS_TAG)))

    private fun layoutOf(text: String): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        ui.onNode(hasText(text) and hasAnyAncestor(hasTestTag(TEST_FOOD_SEGMENT_TAG)), useUnmergedTree = true).fetchSemanticsNode()
            .config[SemanticsActions.GetTextLayoutResult].action!!.invoke(results)
        return results.single()
    }

    @Test fun asJournalsTabFoodsDayLeadsWithTheDateBarAndItStepsTheDay() {
        val day = today.minusDays(2)
        showFoodTab(day)
        ui.onNodeWithTag(GOOSE_DATE_STEPPER_TAG).assertExists()
        ui.onNode(hasText(gooseDateStepperLabel(day)) and hasTestTag("date.label")).assertExists()
        ui.onNodeWithTag("food_day_page").assertExists()
        ui.onAllNodesWithContentDescription("Back").assertCountEquals(0)
        ui.onAllNodesWithContentDescription("Previous day").assertCountEquals(1)
        ui.onAllNodesWithContentDescription("Next day").assertCountEquals(1)

        inBar("Previous day").performClick()
        ui.waitForIdle()
        assertEquals(listOf(day.minusDays(1)), picked)
        ui.onNode(hasText(gooseDateStepperLabel(day.minusDays(1))) and hasTestTag("date.label")).assertExists()

        inBar("Next day").performClick()
        ui.waitForIdle()
        assertEquals(day, picked.last())

        ui.onNodeWithTag("date.today").performClick()
        ui.waitForIdle()
        assertEquals(today, picked.last())
        ui.onNode(hasText(gooseDateStepperLabel(today)) and hasTestTag("date.label")).assertExists()
        ui.onAllNodesWithTag("date.today").assertCountEquals(0)
        inBar("Next day").assertIsNotEnabled()
    }

    /**
     * DC-P3FBW-536: Step back on the synthetic Journal date stepper bound to [FoodDayPage],
     * switch tabs (`Doses` -> `Behaviours` -> `Food` AND `Energy` -> `Log`), then repeat and undo
     * on the selected past day without mutating adjacent days or losing the selected day.
     */
    @Test fun stepBackSwitchTabsThenRepeatAndUndoOnSelectedDay() {
        val startDay = today.minusDays(1) // Oats 310 kcal
        val selectedPastDay = today.minusDays(2) // Skyr 160 kcal
        showFoodTab(startDay, includeJournalTabs = true)

        ui.onNodeWithText("Oats").assertExists()
        ui.onNodeWithContentDescription("310 kcal").assertExists()

        // 1. Step back to today - 2
        inBar("Previous day").performClick()
        ui.waitForIdle()
        assertEquals(listOf(selectedPastDay), picked)
        ui.onNode(hasText(gooseDateStepperLabel(selectedPastDay)) and hasTestTag("date.label")).assertExists()
        ui.onNodeWithText("Skyr").assertExists()
        ui.onNodeWithContentDescription("160 kcal").assertExists()

        // 2. Switch across Journal tabs (Doses -> Behaviours -> Food) and Food sub-tabs (Energy -> Log)
        journalTopTab(SyntheticJournalTab.DOSES).performClick()
        ui.waitForIdle()
        journalTopTab(SyntheticJournalTab.BEHAVIOURS).performClick()
        ui.waitForIdle()
        journalTopTab(SyntheticJournalTab.FOOD).performClick()
        ui.waitForIdle()

        ui.onNode(hasText("Energy") and hasAnyAncestor(hasTestTag(TEST_FOOD_SEGMENT_TAG))).performClick()
        ui.waitForIdle()
        ui.onNodeWithTag("food_energy_page").assertExists()
        ui.onNode(hasText("Log") and hasAnyAncestor(hasTestTag(TEST_FOOD_SEGMENT_TAG))).performClick()
        ui.waitForIdle()

        // Selected day and its Skyr meal remain pinned to today - 2
        ui.onNode(hasText(gooseDateStepperLabel(selectedPastDay)) and hasTestTag("date.label")).assertExists()
        ui.onNodeWithText("Skyr").assertExists()
        ui.onNodeWithContentDescription("160 kcal").assertExists()

        // 3. Repeat meal on selectedPastDay
        ui.onNodeWithTag("food_day_repeat_cta").performScrollTo().performClick()
        ui.waitForIdle()
        val repeatIntent = foodDayIntents.last()
        assertEquals(PageAction.confirm, repeatIntent.action)
        assertEquals(selectedPastDay.toString(), repeatIntent.dayISO)
        assertTrue(repeatIntent.operationId?.startsWith("repeat:") == true)
        ui.onNodeWithContentDescription("320 kcal").assertExists()
        ui.onNodeWithText("Can be undone").performScrollTo().assertExists()

        // 4. Undo repeat on selectedPastDay
        ui.onNodeWithText("Undo").performScrollTo().performClick()
        ui.waitForIdle()
        val undoIntent = foodDayIntents.last()
        assertEquals(PageAction.undo, undoIntent.action)
        assertEquals(selectedPastDay.toString(), undoIntent.dayISO)
        ui.onNodeWithContentDescription("160 kcal").assertExists()
        ui.onAllNodesWithText("Can be undone").assertCountEquals(0)

        // Adjacent startDay (today - 1) remained untouched at 310 kcal
        inBar("Next day").performClick()
        ui.waitForIdle()
        ui.onNodeWithContentDescription("310 kcal").assertExists()
    }

    @Test fun theBarRunsPageEdgeToPageEdgeAndTheHeaderSwitchEndsOnTheEdge() {
        showFoodTab(today.minusDays(1))
        val width = ui.onRoot().getUnclippedBoundsInRoot().right
        assertEquals(412f, width.value, 0.5f)
        val bar = ui.onNodeWithTag(GOOSE_DATE_STEPPER_TAG).getUnclippedBoundsInRoot()
        val prev = inBar("Previous day").getUnclippedBoundsInRoot()
        val strap = ui.onNodeWithTag("today.strap").getUnclippedBoundsInRoot()
        assertEquals(16f, prev.left.value, 0.5f)
        assertEquals((width - 16.dp).value, strap.right.value, 0.5f)
        val controls = ui.onNodeWithTag(TEST_FOOD_HEADER_CONTROLS_TAG).getUnclippedBoundsInRoot()
        val settings = settingsOrb().getUnclippedBoundsInRoot()
        val switch = ui.onNodeWithTag(TEST_FOOD_SEGMENT_TAG).getUnclippedBoundsInRoot()
        assertTrue("the header row follows the date bar", controls.top >= bar.bottom - 0.5.dp)
        assertEquals("the switch ends on the page edge", (width - 16.dp).value, switch.right.value, 0.5f)
        assertTrue("`•••` sits before the switch, was ${settings.right} vs ${switch.left}", settings.right <= switch.left + 0.5.dp)
        assertEquals("one 48 dp row", 48f, (controls.bottom - controls.top).value, 0.5f)
    }

    @Test fun theSegmentSwitchIsTheHeaderRowAndItSwitchesTheSegment() {
        showFoodTab(today)
        segmentTab(SyntheticFoodChild.LOG).assertIsSelected()
        ui.onNode(hasText("Energy") and hasAnyAncestor(hasTestTag(TEST_FOOD_SEGMENT_TAG))).performClick()
        ui.waitForIdle()
        assertEquals(listOf(SyntheticFoodChild.ENERGY), segments)
        segmentTab(SyntheticFoodChild.ENERGY).assertIsSelected()
        ui.onNodeWithTag("food_energy_page").assertExists()

        ui.onNode(hasText("Plan") and hasAnyAncestor(hasTestTag(TEST_FOOD_SEGMENT_TAG))).performClick()
        ui.waitForIdle()
        assertEquals(SyntheticFoodChild.PLAN, segments.last())
        segmentTab(SyntheticFoodChild.PLAN).assertIsSelected()
        ui.onNodeWithTag("diet_plan_page").assertExists()
        ui.onAllNodesWithTag(TEST_FOOD_SEGMENT_TAG).assertCountEquals(1)
    }

    @Config(qualifiers = "en-rUS-w360dp-h800dp")
    @Test fun atFontScale1Point3At360TheHeaderRowIsOneRow() {
        showFoodTab(today, fontScale = 1.3f)
        val width = ui.onRoot().getUnclippedBoundsInRoot().right
        assertEquals(360f, width.value, 0.5f)
        val controls = ui.onNodeWithTag(TEST_FOOD_HEADER_CONTROLS_TAG).getUnclippedBoundsInRoot()
        assertTrue("one row, was ${controls.bottom - controls.top}", (controls.bottom - controls.top).value <= 48.5f)
        val settings = settingsOrb().getUnclippedBoundsInRoot()
        val switch = ui.onNodeWithTag(TEST_FOOD_SEGMENT_TAG).getUnclippedBoundsInRoot()
        assertTrue("`•••` stays inside the page edge", settings.left >= 16.dp - 0.5.dp)
        assertEquals("the switch ends on the page edge", (width - 16.dp).value, switch.right.value, 0.5f)
        assertEquals("`•••` and the switch share the row", settings.top.value, switch.top.value, 0.5f)
        for (segment in SyntheticFoodChild.entries) {
            val layout = layoutOf(segment.label)
            assertFalse("${segment.label} is whole", layout.cutsText())
            val labelWidth = with(ui.density) { layout.size.width.toDp() }
            val segmentBounds = segmentTab(segment).getUnclippedBoundsInRoot()
            assertTrue(
                "${segment.label}: segment ${segmentBounds.right - segmentBounds.left} holds label $labelWidth",
                segmentBounds.right - segmentBounds.left >= labelWidth,
            )
        }
    }

    @Test fun pushedFoodLeadsWithTheBackBarThenTheDateBarThenTheHeader() {
        showFood(today.minusDays(1), asTab = false)
        val back = ui.onNodeWithContentDescription("Back").getUnclippedBoundsInRoot()
        val bar = ui.onNodeWithTag(GOOSE_DATE_STEPPER_TAG).getUnclippedBoundsInRoot()
        val controls = ui.onNodeWithTag(TEST_FOOD_HEADER_CONTROLS_TAG).getUnclippedBoundsInRoot()
        assertTrue("the date bar follows the Back bar", bar.top >= back.bottom - 0.5.dp)
        assertTrue("the header row follows the date bar", controls.top >= bar.bottom - 0.5.dp)
        ui.onNode(hasText(gooseDateStepperLabel(today.minusDays(1))) and hasTestTag("date.label")).assertExists()
        ui.onNode(hasContentDescription("Food")).assertExists()
        ui.onAllNodesWithContentDescription("Previous day").assertCountEquals(1)
        inBar("Previous day").performClick()
        ui.waitForIdle()
        assertEquals(listOf(today.minusDays(2)), picked)
        ui.onAllNodesWithTag("today.strap").assertCountEquals(0)
        settingsOrb().assertHasClickAction()
        segmentTab(SyntheticFoodChild.LOG).assertIsSelected()
        ui.onNode(hasText("Energy") and hasAnyAncestor(hasTestTag(TEST_FOOD_SEGMENT_TAG))).performClick()
        ui.waitForIdle()
        assertEquals(listOf(SyntheticFoodChild.ENERGY), segments)
    }

    private val foodSettingsSheet = SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, "Sync & import Food & nutrition")

    @Test fun settingsIsOneTapFromTheRootAndOpensFoodSettings() {
        showFoodTab(today)
        settingsOrb().assertHasClickAction()
        assertEquals(0, ui.onAllNodes(foodSettingsSheet).fetchSemanticsNodes().size)
        settingsOrb().performClick()
        ui.waitForIdle()
        assertTrue("Food settings opened", ui.onAllNodes(foodSettingsSheet).fetchSemanticsNodes().isNotEmpty())
        ui.onNodeWithTag("food_settings_page").assertExists()
    }

    @Test fun inSampleModeSettingsSaysWhyAndOpensNoSheet() {
        val admission = requireNotNull(NoopApplication.writerAdmissionOrNull(RuntimeEnvironment.getApplication()))
        runBlocking { admission.enterSampleMode(today) }
        showFoodTab(today)
        val why = "Sample Mode: food settings stay read-only."
        assertEquals(0, ui.onAllNodesWithText(why, substring = true).fetchSemanticsNodes().size)
        settingsOrb().performClick()
        ui.waitForIdle()
        assertTrue("the tap says why", ui.onAllNodesWithText(why, substring = true).fetchSemanticsNodes().isNotEmpty())
        assertEquals("and opens no sheet", 0, ui.onAllNodes(foodSettingsSheet).fetchSemanticsNodes().size)
    }

    @Test fun theStrapPillOpensTheStrapHub() {
        showFoodTab(today)
        ui.onNodeWithContentDescription("Strap, Synced · 82%").assertExists()
        ui.onNodeWithTag("today.strap").performClick()
        ui.waitForIdle()
        assertEquals(1, hub)
    }

    @Test fun theDateOpensTheWeekWhichKeepsItsBarBackAndWeekOrbs() {
        showFoodTab(today.minusDays(3))
        ui.onNodeWithTag("date.label").performClick()
        ui.waitForIdle()
        ui.onAllNodesWithTag(GOOSE_DATE_STEPPER_TAG).assertCountEquals(0)
        ui.onNodeWithContentDescription("Back").assertExists()
        ui.onNodeWithContentDescription("Previous week").assertHasClickAction()
        ui.onNodeWithContentDescription("Next week").assertExists()
        ui.onNodeWithTag("food_week_page").assertExists()
        ui.onNodeWithContentDescription("Back").performClick()
        ui.waitForIdle()
        ui.onNodeWithTag(GOOSE_DATE_STEPPER_TAG).assertExists()
        ui.onAllNodesWithContentDescription("Previous week").assertCountEquals(0)
    }
}

@Composable
private fun SyntheticJournalFoodShell(
    initialDay: LocalDate,
    today: LocalDate,
    zone: ZoneId,
    asTab: Boolean,
    includeJournalTabs: Boolean,
    strap: () -> GooseStrapWording?,
    onSelectDate: (LocalDate) -> Unit,
    onSegmentChanged: (SyntheticFoodChild) -> Unit,
    onOpenStrapHub: () -> Unit,
    onFoodDayIntent: (FoodDayIntent) -> Unit,
    seedMealsForDay: (LocalDate) -> List<FoodMealSummary>,
) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    var activeDate by remember(initialDay) { mutableStateOf(initialDay) }
    var journalTab by remember { mutableStateOf(SyntheticJournalTab.FOOD) }
    var child by remember { mutableStateOf(SyntheticFoodChild.LOG) }
    var weekOpen by remember { mutableStateOf(false) }
    var settingsOpen by remember { mutableStateOf(false) }
    var statusNotice by remember { mutableStateOf<String?>(null) }

    val mealsByDay = remember { mutableStateMapOf<String, List<FoodMealSummary>>() }
    val undoSnapshotsByToken = remember { mutableStateMapOf<String, List<FoodMealSummary>>() }
    val undoTokensByDay = remember { mutableStateMapOf<String, List<String>>() }

    val activeIso = activeDate.toString()
    val currentMeals = mealsByDay.getOrPut(activeIso) { seedMealsForDay(activeDate) }
    val currentUndoTokens = undoTokensByDay[activeIso].orEmpty()
    val isSample = JournalStore.isSampleMode(context)

    fun selectDay(next: LocalDate) {
        if (next != activeDate) {
            activeDate = next
            statusNotice = null
            onSelectDate(next)
        }
    }

    Box(modifier = Modifier.fillMaxSize().background(tokens.page)) {
        Column(modifier = Modifier.fillMaxSize()) {
            if (!asTab || weekOpen) {
                GooseBar(
                    mode = BarMode.Top(back = Action("food_back", "Back")),
                    title = Core14Type.Title(if (weekOpen) "Food week" else "Food", ""),
                    leading = {},
                    trailing = {},
                    send = { if (weekOpen) weekOpen = false },
                )
            }

            if (includeJournalTabs && !weekOpen) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
                    horizontalArrangement = Arrangement.Center,
                ) {
                    GooseCompactSwitch(
                        options = SyntheticJournalTab.entries.map { Action("jtab_${it.name}", it.label) },
                        selectedId = "jtab_${journalTab.name}",
                        modifier = Modifier.testTag(TEST_JOURNAL_TOP_TABS_TAG),
                    ) { id ->
                        SyntheticJournalTab.entries.firstOrNull { "jtab_${it.name}" == id }?.let { journalTab = it }
                    }
                }
            }

            if (!weekOpen) {
                GooseDateStepper(
                    day = activeDate,
                    isToday = !activeDate.isBefore(today),
                    strap = strap,
                    onPrev = { selectDay(activeDate.minusDays(1)) },
                    onNext = { if (activeDate.isBefore(today)) selectDay(activeDate.plusDays(1)) },
                    onChooseDate = { weekOpen = true },
                    onToday = { selectDay(today) },
                    onStrap = onOpenStrapHub,
                    modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge),
                )

                val fontScale = LocalDensity.current.fontScale
                BoxWithConstraints(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge),
                ) {
                    val showWeekPill = maxWidth >= 352.dp && fontScale <= 1.15f
                    Row(
                        modifier = Modifier.fillMaxWidth().height(48.dp).testTag(TEST_FOOD_HEADER_CONTROLS_TAG),
                        horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S4, Alignment.End),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (showWeekPill) {
                            GooseBadgeTag(
                                text = "Week ›",
                                textColor = tokens.contentPrimary,
                                fillColor = tokens.coreRecess,
                                rimColor = tokens.borderGraticuleFaint,
                                onClick = { weekOpen = true },
                            )
                            Spacer(Modifier.weight(1f))
                        }
                        GooseOrb(OrbSpec(OrbSpec.Kind.Action, "•••", Action("food_settings_orb", "Settings"))) {
                            if (JournalStore.isSampleMode(context)) {
                                statusNotice = "Sample Mode: food settings stay read-only."
                            } else {
                                settingsOpen = true
                            }
                        }
                        GooseCompactSwitch(
                            options = SyntheticFoodChild.entries.map { Action("seg_${it.name}", it.label) },
                            selectedId = "seg_${child.name}",
                            modifier = Modifier.testTag(TEST_FOOD_SEGMENT_TAG),
                        ) { id ->
                            SyntheticFoodChild.entries.firstOrNull { "seg_${it.name}" == id }?.let {
                                child = it
                                onSegmentChanged(it)
                            }
                        }
                    }
                }
            }

            statusNotice?.let { msg ->
                GooseText(
                    text = msg,
                    role = com.noop.ui.designsystem.GooseType.Detail,
                    color = tokens.textSecondary,
                    modifier = Modifier.padding(horizontal = GooseSpacing.PageMargin, vertical = GooseSpacing.S4),
                )
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(rememberScrollState()),
            ) {
                when {
                    weekOpen -> {
                        val monday = activeDate.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
                        val days = (0L..6L).map { monday.plusDays(it).toString() }
                        val kcal = days.map { iso ->
                            if (LocalDate.parse(iso).isAfter(today)) null
                            else (mealsByDay[iso] ?: seedMealsForDay(LocalDate.parse(iso))).sumOf { it.kcal }
                        }
                        FoodWeekPage(
                            state = FoodWeekState(
                                generation = 1L,
                                sourceRevision = 1L,
                                dayISO = activeIso,
                                zoneID = zone.id,
                                source = if (isSample) "sample" else "core",
                                missingReasons = emptyList(),
                                days = days,
                                kcal = kcal,
                                measuredDays = kcal.count { it != null },
                                meanKcal = kcal.filterNotNull().takeIf { it.isNotEmpty() }?.average(),
                                burnKcal = days.map { if (LocalDate.parse(it).isAfter(today)) null else 2180.0 },
                                targetsKcal = days.map { 2200.0 },
                                complete = days.map { false },
                            ),
                            send = { weekIntent ->
                                val selectedIso = weekIntent.dayISO
                                if (weekIntent.action == PageAction.selectDay && selectedIso != null) {
                                    val next = LocalDate.parse(selectedIso)
                                    selectDay(next)
                                    if (weekIntent.entityId != "prev_week" && weekIntent.entityId != "next_week") {
                                        weekOpen = false
                                    }
                                }
                            },
                        )
                    }
                    journalTab != SyntheticJournalTab.FOOD -> {
                        GooseText(
                            text = "${journalTab.label} · $activeIso",
                            role = com.noop.ui.designsystem.GooseType.SectionTitle,
                            color = tokens.textPrimary,
                            modifier = Modifier.padding(GooseSpacing.PageMargin),
                        )
                    }
                    child == SyntheticFoodChild.ENERGY -> {
                        val totalEaten = currentMeals.sumOf { it.kcal }.takeIf { it > 0.0 }
                        FoodEnergyPage(
                            state = FoodEnergyState(
                                generation = 1L,
                                sourceRevision = 1L,
                                dayISO = activeIso,
                                zoneID = zone.id,
                                source = if (isSample) "sample" else "core",
                                missingReasons = emptyList(),
                                consumedKcal = totalEaten,
                                expendedKcal = 2180.0,
                                balanceKcal = totalEaten?.minus(2180.0),
                                rate = 1.5,
                                measuredKcal = 2180.0,
                                predictedKcal = null,
                                coverage = 1.0,
                                assumptions = emptyList(),
                                bands = emptyList(),
                            ),
                            send = {},
                        )
                    }
                    child == SyntheticFoodChild.PLAN -> {
                        DietPlanPage(
                            state = DietPlanState(
                                generation = 1L,
                                sourceRevision = 1L,
                                dayISO = activeIso,
                                zoneID = zone.id,
                                source = if (isSample) "sample" else "none",
                                missingReasons = listOf("no_active_plan"),
                                revision = 1L,
                                targetKcal = null,
                                changePending = false,
                                advice = emptyList(),
                                trainingGoals = emptyList(),
                                weighInsKg = emptyList(),
                                weeklyChangeKg = null,
                            ),
                            send = {},
                        )
                    }
                    else -> {
                        val totalEaten = currentMeals.sumOf { it.kcal }.takeIf { currentMeals.isNotEmpty() }
                        val totalProtein = currentMeals.mapNotNull { it.proteinG }.takeIf { it.isNotEmpty() }?.sum()
                        FoodDayPage(
                            state = FoodDayState(
                                generation = 1L,
                                sourceRevision = 1L,
                                dayISO = activeIso,
                                zoneID = zone.id,
                                source = if (isSample) "sample" else "core",
                                missingReasons = if (currentMeals.isEmpty()) listOf("no_meals") else emptyList(),
                                mealIds = currentMeals.map { it.id },
                                energyKcal = totalEaten,
                                proteinG = totalProtein,
                                goalKcal = 2200.0,
                                mealTimesSec = currentMeals.map { it.epochSec },
                                fedState = listOf(0.0, 0.4),
                                traceEpochSec = listOf(
                                    activeDate.atTime(6, 0).atZone(zone).toEpochSecond(),
                                    activeDate.atTime(20, 0).atZone(zone).toEpochSecond(),
                                ),
                                eatenKcal = listOf(0.0, totalEaten ?: 0.0),
                                burnedKcal = listOf(0.0, 2180.0),
                                complete = false,
                                undoTokens = currentUndoTokens,
                                meals = currentMeals,
                            ),
                            send = { intent ->
                                onFoodDayIntent(intent)
                                val targetIso = intent.dayISO ?: activeIso
                                when {
                                    intent.action == PageAction.selectWindow && intent.entityId == "week" -> {
                                        weekOpen = true
                                    }
                                    intent.action == PageAction.confirm && intent.operationId?.startsWith("repeat:") == true -> {
                                        val before = mealsByDay[targetIso].orEmpty()
                                        val src = before.firstOrNull { it.id == intent.entityId } ?: before.firstOrNull()
                                        if (src != null) {
                                            val token = "undo:$targetIso:${before.size}"
                                            undoSnapshotsByToken[token] = before
                                            mealsByDay[targetIso] = before + src.copy(
                                                id = "${src.id}:repeat:${before.size}",
                                                epochSec = src.epochSec + 3_600L,
                                            )
                                            undoTokensByDay[targetIso] = undoTokensByDay[targetIso].orEmpty() + token
                                        }
                                    }
                                    intent.action == PageAction.undo -> {
                                        val token = intent.operationId ?: intent.entityId
                                        val previous = token?.let { undoSnapshotsByToken.remove(it) }
                                        if (previous != null && token != null) {
                                            mealsByDay[targetIso] = previous
                                            undoTokensByDay[targetIso] = undoTokensByDay[targetIso].orEmpty().filterNot { it == token }
                                        }
                                    }
                                }
                            },
                        )
                    }
                }
            }
        }

        if (settingsOpen) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(tokens.sheet)
                    .semantics { paneTitle = "Sync & import Food & nutrition" },
            ) {
                FoodSettingsPage(
                    state = FoodSettingsState(
                        generation = 1L,
                        sourceRevision = 1L,
                        dayISO = activeIso,
                        zoneID = zone.id,
                        source = "host_prefs",
                        missingReasons = emptyList(),
                        consent = false,
                        metric = true,
                        revision = 1L,
                        packCounts = listOf(14800),
                        countries = listOf("DE"),
                        pinnedNutrients = listOf("fiber_g", "epa_g", "sat_fat_g", "salt_g"),
                        online = false,
                        estimates = false,
                        writeBack = false,
                    ),
                    send = {},
                )
            }
        }
    }
}
