package com.noop.ui.goose


import com.noop.ui.designsystem.GooseTheme


import com.noop.ui.biohack.*
import com.noop.ui.recovery.*
import com.noop.ui.strain.*
import android.app.Application
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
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
import java.time.Instant
import java.time.ZoneOffset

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
        // The visit's own logged date & time (never rollover wake date).
        ui.onNodeWithText("As logged · ${formatDoseWhen(time, ZoneOffset.UTC)}").assertExists()
        snap("stack-members")
        val chart = ui.onNodeWithContentDescription("Night resting heart rate in bpm", substring = true)
        chart.performTouchInput { click(Offset(width - 1f, centerY)) }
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

    @Test fun deletionLeavesTheSurvivingMemberAndUnavailableNightReadable() {
        val partial = data.copy(members = listOf(StackMember(a, null), StackMember(b, b)), nightRhr = null)
        var selected = ""
        ui.setContent { GooseTheme { StackDetailContent(partial, ZoneOffset.UTC, {}, {}, { id, _ -> selected = id }) } }
        ui.onNodeWithText("Removed from journal").assertExists()
        ui.onNodeWithText("Unavailable", ignoreCase = true).assertExists()
        click(formatConsumerDoseTitle(b))
        assertEquals("b", selected)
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
