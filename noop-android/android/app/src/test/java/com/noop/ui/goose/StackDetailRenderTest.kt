package com.noop.ui.goose


import com.noop.ui.designsystem.buildNamedWeek
import com.noop.ui.today.PkStackBundleResolver
import com.noop.ui.today.stackRecipe
import com.noop.ui.biohack.*
import com.noop.ui.recovery.*
import com.noop.ui.strain.*
import android.app.Application
import androidx.compose.foundation.verticalScroll
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import com.noop.biohack.DoseEvent
import com.noop.biohack.DoseStack
import com.noop.biohack.StackRecipe
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import com.noop.ui.goose.GooseRealisticFixture
import com.noop.core.CoreRead
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.time.ZoneOffset
import com.noop.ui.today.renderTodayDayActivities

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "en-rUS-w412dp-h891dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StackDetailRenderTest {
    init { Snapshot.sendApplyNotifications() }
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()
    private val fixture = GooseRealisticFixture
    private val date = fixture.selected
    private val end = date.plusDays(1)
    private val breakfast = fixture.doses.filter { d -> Instant.ofEpochSecond(d.takenAtEpochSec).atZone(fixture.zone).toLocalDate() == date &&
        fixture.stack.any { it.id == d.compoundId } }
    private val time = breakfast.first().takenAtEpochSec
    private val stack = DoseStack(StackRecipe("Morning stack", "fixture"), 2, listOf("a", "b"))
    private val a = breakfast.first().copy(id = "a", stack = stack)
    private val b = breakfast.last().copy(id = "b", stack = stack)
    private val older = StackVisit(stack.copy(recipe = stack.recipe.copy(signature = "earlier"), version = 1, memberIds = listOf("old")), time - 42L * 86400)
    private val earlierVisits = listOf(2, 4, 9, 13, 16, 22, 26).map { offset ->
        StackVisit(stack.copy(memberIds = listOf("a-$offset", "b-$offset")), time - offset * 86400L)
    }
    private val measuredNights = fixture.nights.associate {
        Instant.ofEpochSecond(it.endTs).atZone(fixture.zone).toLocalDate() to requireNotNull(it.restingHr)
    }
    private val leadIn = listOf(56, 54, 53, 54, 55, 57, 56, 54, 55, 56).mapIndexed { index, bpm ->
        measuredNights.keys.min().minusDays(index + 1L) to bpm
    }
    private val data = StackDetail(StackVisit(stack, time), listOf(StackMember(a, a), StackMember(b, b)),
        listOf(StackVisit(stack, time)) + earlierVisits + older,
        measuredNights + leadIn)

    private fun click(label: String) = ui.onNodeWithText(label).performScrollTo().performSemanticsAction(SemanticsActions.OnClick)

    @Test fun exactMemberAndOlderStackOpenFromTheDatedLog() {
        var openedDose: Pair<String, Long>? = null
        var openedStack = ""
        ui.setContent { GooseTheme { StackDetailContent(data, ZoneOffset.UTC, {}, { openedStack = it }, { id, day -> openedDose = id to day }) } }
        ui.onNodeWithText("WITH STACK").assertExists()
        ui.onNodeWithText("8").assertExists()
        ui.onNodeWithText("22").assertExists()
        val scroll = ui.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange)).fetchSemanticsNode()
        org.junit.Assert.assertTrue(scroll.config[SemanticsProperties.VerticalScrollAxisRange].maxValue() <= scroll.boundsInRoot.height)
        ui.onNodeWithText(ModelClock.formats.dayMonth(end)).assertExists()
        snap("stack-members")
        val chart = ui.onNodeWithContentDescription("Night resting HR, AVG", substring = true)
        chart.performTouchInput { click(Offset(width - 43f, centerY)) }
        click("Open entries ›")
        click(formatDoseWhen(time, fixture.zone))
        click(formatConsumerDoseTitle(b))
        assertEquals("b" to date.toEpochDay(), openedDose)
        click("90 nights")
        ui.onNodeWithText("90 nights").assertExists()
        click("Stack log")
        snap("stack-log")
        repeat(2) { ui.onNodeWithContentDescription("Next Entries").performSemanticsAction(SemanticsActions.OnClick) }
        click(formatDoseWhen(older.epoch, ZoneOffset.UTC))
        assertEquals("old", openedStack)
    }

    @Test fun stackRowLogsOnOneTapAndMembersCanBeUntickedAndStaged() {
        val catalog = com.noop.biohack.pk.PkCompoundCatalog
        val components = listOf(catalog.CAFFEINE, catalog.L_THEANINE).map {
            com.noop.biohack.StackCompound(it.id, it.name, it.defaultDose.amount, 4.0, "Morning")
        }
        val bundle = PkStackBundleResolver.resolveBundles(components, emptyList(), emptyList(), listOf(catalog.CAFFEINE, catalog.L_THEANINE)).single()
        val unchecked = mutableStateOf(emptySet<String>())
        var logged = emptyList<StagedIntakeItem.Dose>()
        var staged = emptyList<StagedIntakeItem.Dose>()
        ui.setContent {
            GooseTheme {
                androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier.verticalScroll(androidx.compose.foundation.rememberScrollState())) {
                    DoseStackBundle(bundle, unchecked.value, false, { unchecked.value = it }, { logged = it }, { staged = it })
                }
            }
        }
        click(bundle.title)
        assertEquals(2, logged.size)
        click("Members")
        click(bundle.items.first().displayLabel)
        ui.onNodeWithText("Log 1 of 2").assertExists()
        click("Add 1 to a stack of several")
        assertEquals(listOf(bundle.items.last().compoundSpec.id), staged.map { it.compoundSpec.id })
        click(bundle.title)
        assertEquals(listOf(bundle.items.last().compoundSpec.id), logged.map { it.compoundSpec.id })
        assertEquals(bundle.title, logged.single().stackRecipe!!.name)
    }

    @Test fun deletionLeavesTheSurvivingMemberAndUnavailableNightReadable() {
        val partial = data.copy(members = listOf(StackMember(a, null), StackMember(b, b)), nightRhr = null)
        var selected = ""
        ui.setContent { GooseTheme { StackDetailContent(partial, ZoneOffset.UTC, {}, {}, { id, _ -> selected = id }) } }
        ui.onNodeWithText("Removed from journal").assertExists()
        ui.onNodeWithText("Unavailable", ignoreCase = true).assertExists()
        click(formatConsumerDoseTitle(b))
        assertEquals("b", selected)
    }

    @Test fun todayGroupsOnlyExplicitMembersAtATiedTimeAndStaysQuietWithNoEntries() {
        fun row(d: DoseEvent) = GoosePkActivityRowModel(d.id, d.compoundId, d.takenAtEpochSec,
            formatConsumerDoseTitle(d), formatEpochHm(d.takenAtEpochSec, fixture.zone), "", stack = d.stack)
        val solo = a.copy(id = "solo", doseAmount = 40.0, stack = null)
        val rows = mutableStateOf(listOf(row(a), row(b), row(solo)))
        val selected = mutableListOf<String>()
        ui.setContent { GooseTheme { LazyColumn {
            renderTodayDayActivities(
                isToday = false, dayWorkouts = emptyList(), todayPkActivities = rows.value, pendingSchedules = emptyList(),
                onStartActivity = {}, onAddPastActivity = {}, onOpenWorkout = {}, onOpenDose = { selected += it },
                onConfirmScheduleItem = {}, onConfirmScheduleStack = {}, onOpenStack = { selected += it },
            )
        } } }
        ui.onNodeWithText("Morning stack").performSemanticsAction(SemanticsActions.OnClick)
        // The amount of a dose sits in the value column; the stack row carries its item count instead.
        ui.onNodeWithText("2 items").assertExists()
        ui.onNodeWithText(formatConsumerDoseTitle(solo).substringAfterLast(" · ")).performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(listOf("a", "solo"), selected)
        ui.runOnIdle { rows.value = emptyList() }
        ui.onNodeWithText("Morning stack").assertDoesNotExist()
        ui.onNodeWithText("dose", substring = true, ignoreCase = true).assertDoesNotExist()
        ui.onNodeWithText("food", substring = true, ignoreCase = true).assertDoesNotExist()
    }

    @Test fun wearableOnlyStrainDayShowsItsWorkoutAndNoStackOrFoodPrompt() {
        val week = buildNamedWeek(fixture.range, fixture.today, fixture.effort, fixture.workouts, emptyList(), fixture.nights)
        val effort = fixture.effort.single { it.day == date.toString() }.value
        val metrics = StrainDetailData(CoreRead.parseDay("""{"day":"$date","effort":$effort}"""), fixture.heartRate(date), null)
        ui.setContent { GooseTheme {
            StrainDayContent(selectedDate = date, todayDate = fixture.today, range = fixture.range, zone = fixture.zone,
                week = week, section = null, onSection = {}, onSelectDate = {}, onOpenSubstancesWeek = {}, onRetry = {},
                activityConfirmation = {}, workouts = fixture.workouts, coreRevision = 1, data = metrics, onBack = {},
                onStartActivity = {}, onAddPastActivity = {}, onOpenWorkout = {}, onOpenTimeline = {},
                onOpenDoseDetail = { _, _ -> }, onOpenBodyLoadPk = {}, onOpenProgression = {},
                onOpenMuscleProgression = {}, onDecideAmbiguousPair = { _, _ -> })
        } }
        ui.onNodeWithText("Ride", ignoreCase = true).assertExists()
        listOf("dose", "food", "stack", "Substances week").forEach {
            ui.onNodeWithText(it, substring = true, ignoreCase = true).assertDoesNotExist()
        }
        snap("wearable-only")
    }

    private fun snap(name: String) {
        val dir = System.getenv("S5_SCREENS") ?: return
        ui.runOnIdle {
            val view = ui.activity.window.decorView
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(android.graphics.Canvas(bitmap))
            File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }
}
