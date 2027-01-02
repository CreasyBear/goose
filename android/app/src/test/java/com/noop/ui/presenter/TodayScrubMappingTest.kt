package com.noop.ui.presenter

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.view.View
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import com.noop.biohack.BiologicalDayWindow
import com.noop.core.CoreRead
import com.noop.ui.StrapStatusChrome
import com.noop.ui.cutsText
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseTokens
import com.noop.ui.designsystem.ScaleSpec
import com.noop.ui.designsystem.SpacetimeSeamModel
import com.noop.ui.designsystem.SpacetimePkTrajectory
import com.noop.ui.designsystem.field.PkFieldMilestone
import com.noop.ui.designsystem.field.PkMilestoneKind
import com.noop.ui.designsystem.formatSpacetimeClockHm
import com.noop.ui.instruments.Timeline36hScreen
import com.noop.ui.today.Circadian36hWindow
import com.noop.ui.today.buildCircadian36hWindow
import com.noop.ui.today.buildTimeline36hModel
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TodayScrubMappingTest {
    init {
        Snapshot.sendApplyNotifications()
    }

    @get:Rule
    val compose = createComposeRule()
    private lateinit var root: View
    private lateinit var colors: GooseTokens

    private val zone = ZoneId.of("Europe/Berlin")
    private val day = LocalDate.of(2026, 4, 29)
    private val window = BiologicalDayWindow.of(day, zone)
    private val nowEpochSec = day.atTime(14, 5, 30).atZone(zone).toEpochSecond()
    private val milestone = PkFieldMilestone(
        id = "m_peak",
        kind = PkMilestoneKind.CAFFEINE_PEAK,
        epochSec = day.atTime(16, 0).atZone(zone).toEpochSecond(),
        xFraction = 0.505f,
        label = "Peak",
    )

    private fun mountTimelineHero(
        circadianWindow: Circadian36hWindow,
        tracks: List<SpacetimePkTrajectory>? = null,
        fontScale: Float = 1f,
        cursor: () -> Long? = { null },
    ): SpacetimeSeamModel {
        var seam: SpacetimeSeamModel? = null
        compose.setContent {
            GooseTheme {
                root = LocalView.current
                colors = GooseTheme.tokens
                val built = buildTimeline36hModel(
                    window = circadianWindow,
                    doses = emptyList(),
                    mealEpochsSec = emptyList(),
                    plannedBedtimeEpochSec = day.atTime(23, 0).atZone(zone).toEpochSecond(),
                    zone = zone,
                    tokens = GooseTheme.tokens,
                ).let { if (tracks == null) it else it.copy(pkTrajectories = tracks) }
                seam = built
                val defaultCut = built.windowStartEpochSec + 30L * 3_600L
                val rule = ScaleSpec(
                    mode = ScaleSpec.Mode.PillRuler,
                    axis = ScaleSpec.Axis.Horizontal,
                    min = built.windowStartEpochSec + 20L * 3_600L,
                    max = built.windowStartEpochSec + 34L * 3_600L,
                    value = defaultCut,
                    step = 300L,
                    id = "cutoff",
                    label = "Bedtime cutoff",
                )
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                    val model = Timeline36hUiModel(
                        isLoading = false,
                        selectedDate = day,
                        model = built,
                        hrPlot = null,
                        sleepPlot = null,
                        pkPlot = null,
                        cutoffRule = rule,
                        cutoffSlice = null,
                        cutoffEpochSec = defaultCut,
                        defaultCutoffEpochSec = defaultCut,
                        cutoffDrawerExpanded = false,
                        evidence = emptyList(),
                        strapChrome = StrapStatusChrome(),
                        provenanceNote = null,
                    )
                    val selected = cursor()
                    key(selected) {
                        Timeline36hScreen(model = model, onEvent = {}, initialSelectedEpochSec = selected)
                    }
                }
            }
        }
        compose.waitForIdle()
        return checkNotNull(seam)
    }

    @Test
    @Config(qualifiers = "w360dp-h800dp-xxhdpi")
    fun timelineReadoutLeavesTheGapAndUnrecordedTailBlank() {
        val now = day.atTime(21, 0).atZone(zone).toEpochSecond()
        val gap = now - 7 * 3600 // 14:00–16:00
        val points = (now - 13 * 3600 until now - 3600 step 60L)
            .filterNot { it in gap until gap + 7200 }
            .map { CoreRead.HeartPoint(it, if (it < now - 7200) 60.0 else 90.0) }
        val selected = mutableStateOf<Long?>(null)
        val caffeine = SpacetimePkTrajectory("caffeine", "Caffeine", null, Color.White, floatArrayOf(1f), doubleArrayOf(89.2))
        mountTimelineHero(buildCircadian36hWindow(now, points, emptyList(), hrGrainSec = 60L), listOf(caffeine)) { selected.value }
        compose.onNodeWithText("Caffeine 89.2 mg @ 21:00").assertExists()
        compose.onNodeWithText("— bpm").assertExists()
        fun read(at: Long, expected: String) {
            compose.runOnIdle { selected.value = at }
            compose.onNodeWithContentDescription("Time ${formatSpacetimeClockHm(at, zone)}").assertExists()
            compose.onNodeWithText("$expected bpm").assertExists()
        }
        read(gap - 1, "60")
        read(gap, "—")
        read(gap + 61 * 60, "—")
        read(gap + 7199, "—")
        read(gap + 7200, "60")
        read(now - 7380, "60") // 18:57, omitted by the plot stride
        read(now - 7200, "90")
        read(now - 3601, "90")
        read(now - 3600, "—")
        read(now + 60, "—")
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasTestTag("spacetime_scale_1h"))
        compose.onNodeWithContentDescription("90 bpm peak heart rate", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    fun timelineReadoutStopsAtNowEvenInsideARecordedBucket() {
        val selected = mutableStateOf<Long?>(null)
        val point = CoreRead.HeartPoint(nowEpochSec - 30L, 72.0)
        mountTimelineHero(buildCircadian36hWindow(nowEpochSec, listOf(point), emptyList())) { selected.value }
        compose.onNodeWithText("72 bpm").assertExists()
        compose.runOnIdle { selected.value = nowEpochSec + 1 }
        compose.onNodeWithText("— bpm").assertExists()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "w360dp-h1200dp-xxhdpi")
    fun timelineStageLabelsClearThePlotAndScrubAtDefaultSize() = checkStageLabels(1f)

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "w360dp-h1200dp-xxhdpi")
    fun timelineStageLabelsClearThePlotAndScrubAtDoubleSize() = checkStageLabels(2f)

    private fun checkStageLabels(scale: Float) {
        val now = day.atTime(21, 0).atZone(zone).toEpochSecond()
        val middle = now - 6 * 3600
        val points = (-2..2).map { CoreRead.HeartPoint(middle + it * 300, 72.0) }
        // A flat, uniquely coloured trace marks the full time axis. With no sleep spans,
        // the four stage colours to its left belong exclusively to the four labels.
        val track = SpacetimePkTrajectory("caffeine", "Caffeine", null, Color.Green,
            floatArrayOf(1f, 1f), doubleArrayOf(89.2, 89.2))
        mountTimelineHero(buildCircadian36hWindow(now, points, emptyList()), listOf(track), scale)
        val plot = compose.onNodeWithContentDescription("36-hour timeline", substring = true)
        val box = plot.fetchSemanticsNode().boundsInRoot
        val bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
        compose.runOnIdle { root.draw(Canvas(bitmap)) }
        val width = box.width.toInt()
        val pixels = IntArray(width * box.height.toInt())
        bitmap.getPixels(pixels, 0, width, box.left.toInt(), box.top.toInt(), width, box.height.toInt())
        bitmap.recycle()
        fun ink(color: Color, xs: IntRange = 0 until width): Rect {
            val bounds = Rect()
            val target = color.toArgb()
            for (i in pixels.indices) {
                if (pixels[i] != target || i % width !in xs) continue
                val x = i % width
                val y = i / width
                bounds.union(x, y, x + 1, y + 1)
            }
            assertFalse("No $color ink at $scale in $xs", bounds.isEmpty)
            return bounds
        }
        val axis = ink(Color.Green)
        val heading = ink(colors.sigSleep, axis.left until width)
        val labels = listOf(colors.stageAwake, colors.sigOxygen, colors.sigSleep, colors.stageDeep)
            .map { ink(it, 0 until axis.left) }
        assertTrue("Stage labels meet the plot at $scale: $labels, $axis", labels.all { it.right < axis.left })
        (listOf(heading) + labels + axis).zipWithNext { above, below ->
            assertTrue("Overlap at $scale: $above and $below", above.bottom < below.top)
        }
        plot.performTouchInput { click(Offset(axis.exactCenterX(), center.y)) }
        compose.onNodeWithText("72 bpm").assertExists()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "w360dp-h800dp-xxhdpi")
    fun phoneTimelineShowsTheWholeCaffeineClockAndCompoundKey() = checkTimelineLabels(fontScale = 1f)

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "w360dp-h800dp-xxhdpi")
    fun largeTypeTimelineShowsTheWholeCaffeineClockAndCompoundKey() = checkTimelineLabels(fontScale = 1.3f)

    private fun checkTimelineLabels(fontScale: Float) {
        val tracks = listOf("Caffeine", "Rhodiola rosea", "Ashwagandha").map { name ->
            SpacetimePkTrajectory(name.lowercase(), name, null, Color.White, floatArrayOf(1f), doubleArrayOf(89.2))
        }
        val now = day.atTime(21, 0).atZone(zone).toEpochSecond()
        mountTimelineHero(buildCircadian36hWindow(now, emptyList(), emptyList()), tracks, fontScale)
        val labels = listOf("Caffeine 89.2 mg @ 21:00") + tracks.map { "${it.shortName} · mg" }
        for (label in labels) {
            val layouts = mutableListOf<TextLayoutResult>()
            compose.onNodeWithText(label, useUnmergedTree = true).performScrollTo().assertIsDisplayed()
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { read -> assertTrue(read(layouts)) }
            val layout = layouts.single()
            assertEquals(label, 1, layout.lineCount)
            // A short line can have a paragraph as wide as the available space. Check the line itself.
            assertFalse("$label at $fontScale in ${layout.size} under ${layout.layoutInput.constraints}", layout.cutsText())
        }
    }

    @Test
    fun withoutAScrubTodayShowsTheLiveClock() {
        val (scrubbedEpoch, focus) = resolveTodayHeroScrubFocus(null, window, zone, listOf(milestone))
        assertNull(scrubbedEpoch)
        assertFalse(focus.active)
        assertNull(focus.snappedMilestone)

        val liveWindow = buildCircadian36hWindow(
            anchorEpochSec = nowEpochSec,
            rawHrPoints = emptyList(),
            rawNights = emptyList(),
            measuredCutoffEpochSec = nowEpochSec,
        )
        val seam = mountTimelineHero(liveWindow)
        assertEquals("14:05", seam.nowClockLabel)
        compose.onNodeWithContentDescription("Time 14:05").assertExists()
    }

    @Test
    fun withoutAScrubAPastDayShowsItsWakeClock() {
        val bedTs = day.minusDays(1).atTime(23, 15).atZone(zone).toEpochSecond()
        val wakeTs = day.atTime(7, 12).atZone(zone).toEpochSecond()
        val night = CoreRead.Night(
            startTs = bedTs,
            endTs = wakeTs,
            efficiency = 0.9,
            restingHr = 50,
            hrv = 70.0,
            edited = false,
            stages = listOf(CoreRead.Night.Stage("light", bedTs, wakeTs)),
            dayIso = day.toString(),
        )
        val pastWindow = buildCircadian36hWindow(
            anchorEpochSec = nowEpochSec,
            rawHrPoints = emptyList(),
            rawNights = listOf(night),
            isHistorical = true,
            measuredCutoffEpochSec = nowEpochSec,
        )
        val seam = mountTimelineHero(pastWindow)
        assertEquals("07:12", seam.wakeClockLabel)
    }

    @Test
    fun withoutAScrubAPastDayWithNoWakeLeavesWakeClockAbsent() {
        val pastWithoutWake = buildCircadian36hWindow(
            anchorEpochSec = nowEpochSec,
            rawHrPoints = emptyList(),
            rawNights = emptyList(),
            isHistorical = true,
            measuredCutoffEpochSec = nowEpochSec,
        )
        val seam = mountTimelineHero(pastWithoutWake)
        assertNull(seam.wakeClockLabel)
        val (scrubbedEpoch, focus) = resolveTodayHeroScrubFocus(null, window, zone, listOf(milestone))
        assertNull(scrubbedEpoch)
        assertFalse(focus.active)
    }

    @Test
    fun aScrubDrivesEveryReadoutAsThePresenterDoes() {
        val second = 16 * 3_600
        val (epoch, focus) = resolveTodayHeroScrubFocus(second, window, zone, listOf(milestone))
        assertEquals(day.atTime(16, 0).atZone(zone).toEpochSecond(), epoch)
        assertEquals("16:00", formatSpacetimeClockHm(epoch!!, zone))
        assertTrue(focus.active)
        assertEquals(1f, focus.strength, 0f)
        assertEquals(milestone, focus.snappedMilestone)
    }

    @Test
    fun theSmallHoursAndOutOfRangeSecondsClampToWindow() {
        val (earlyEpoch, earlyFocus) = resolveTodayHeroScrubFocus(2 * 3_600 + 15 * 60, window, zone, listOf(milestone))
        assertEquals(day.plusDays(1).atTime(2, 15).atZone(zone).toEpochSecond(), earlyEpoch)
        assertEquals("02:15", formatSpacetimeClockHm(earlyEpoch!!, zone))
        assertTrue(earlyFocus.active)

        val (clampedEpoch, clampedFocus) = resolveTodayHeroScrubFocus(90_000, window, zone, listOf(milestone))
        assertEquals(window.epochOfClock(86_399, zone), clampedEpoch)
        assertEquals("23:59", formatSpacetimeClockHm(clampedEpoch!!, zone))
        assertTrue(clampedFocus.active)

        val (negativeEpoch, negativeFocus) = resolveTodayHeroScrubFocus(-60, window, zone, listOf(milestone))
        assertEquals(window.epochOfClock(0, zone), negativeEpoch)
        assertEquals("00:00", formatSpacetimeClockHm(negativeEpoch!!, zone))
        assertTrue(negativeFocus.active)
    }

    @Test
    fun theSameInputsAndSecondGiveTheSameReading() {
        assertEquals(
            resolveTodayHeroScrubFocus(33_000, window, zone, listOf(milestone)),
            resolveTodayHeroScrubFocus(33_000, BiologicalDayWindow.of(day, zone), zone, listOf(milestone.copy())),
        )
    }
}
