package com.noop.ui.goose


import com.noop.ui.biohack.GoosePkActivityRowModel
import com.noop.ui.biohack.StrainSubstancesBlock
import com.noop.ui.recovery.*
import com.noop.ui.strain.*
import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.unit.Density
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.text.TextLayoutResult
import android.view.ViewGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.testTag
import com.noop.core.CoreRead
import com.noop.data.WorkoutRow
import com.noop.data.NamedWeekRange
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Strain day on a 720 x 1500 px phone at density 280 (411 x 857 dp): the curve is the major, the figures follow it. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h857dp-280dpi")
class StrainPageLayoutTest {
    init {
        Snapshot.sendApplyNotifications()
    }

    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val day = LocalDate.of(2026, 12, 5)
    private val zone = ZoneId.of("UTC")

    private fun at(hour: Int, minute: Int = 0) = day.atTime(hour, minute).atZone(zone).toEpochSecond()

    private fun workout(sport: String, startHour: Int, strain: Double) = WorkoutRow(
        deviceId = "d", startTs = at(startHour), endTs = at(startHour, 50), sport = sport, source = "test",
        durationS = 3000.0, avgHr = 138, maxHr = 171, strain = strain, distanceM = 1800.0,
    )

    private fun profile(sport: String) = SportBounceBackProfile(
        sport = sport, n = 11, neededForEstimate = 3, tier = BounceBackTier.SOLID, tierBadge = "Solid",
        baselineKind = BaselineKind.UNTOUCHED_REST, baselineChargeMean = 62.0, nextMorningChargeMean = 55.0,
        chargeCostPts = -7.0, hrvDeltaMs = -6.0, rhrDeltaBpm = 1.7, daysToBaseline = 2, trajectory = emptyList(),
        chargeCostBadge = "-7 pts", autonomicSummaryLine = "Next-morning Charge: -7 pts vs baseline",
    )

    /** A full day: two sessions, heart rate through the day, steps, burn and a sport profile for each session's sport. */
    private val seededDay = StrainDetailData(
        day = null,
        hrPoints = (0 until 24 * 12).map { CoreRead.HeartPoint(at(0) + it * 300L, 55.0 + (it % 40) * 3.0) },
        provenance = null,
        // The core's day curve (`read.dayEffort`), which the chart draws.
        dayEffort = com.noop.core.CoreWorkoutEffort.DayEffort(
            day.toString(), at(0), at(0) + 86_400L, com.noop.analytics.EffortScore.score(emptyList()), 0,
            curve = (1..24 * 12).map { at(0) + it * 300L to it * 0.2 },
        ),
        steps = CoreRead.Point(day.toString(), 2970.0),
        sportBounceSummary = SportBounceBackSummary(
            BaselineKind.UNTOUCHED_REST, 14, 62.0, listOf(profile("Swimming"), profile("Rowing")),
        ),
    )
    private val seededWorkouts = listOf(workout("Swimming", 9, 9.7), workout("Rowing", 17, 6.1))

    private fun setPage(fontScale: Float = 1f, data: StrainDetailData = StrainDetailData(day = null, hrPoints = emptyList(),
        provenance = null, steps = CoreRead.Point(day.toString(), 2970.0)), workouts: List<WorkoutRow> = emptyList()) = compose.setContent {
        val base = LocalDensity.current
        CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale)) {
            GooseTheme {
                StrainDayContent(
                    selectedDate = day, section = null, onSection = {}, todayDate = day, week = null,
                    range = NamedWeekRange.containing(day, zone), onSelectDate = {}, onOpenSubstancesWeek = {}, onRetry = {},
                    zone = zone, activityConfirmation = {}, workouts = workouts, coreRevision = 1L,
                    data = data,
                    onBack = {}, onStartActivity = {}, onAddPastActivity = {}, onOpenWorkout = {}, onOpenTimeline = {},
                    onOpenDoseDetail = { _, _ -> }, onOpenBodyLoadPk = {}, onOpenProgression = {}, onOpenMuscleProgression = {},
                    onDecideAmbiguousPair = { _, _ -> },
                )
            }
        }
    }

    @Test
    fun theCurveIsTheMajorAtThreeFifthsAndTheEverydayFiguresFollowOnTheFirstScreen() {
        setPage()
        compose.waitForIdle()
        val density = compose.activity.resources.displayMetrics.density
        val screenDp = compose.activity.resources.displayMetrics.heightPixels / density
        val major = compose.onNodeWithTag(STRAIN_MAJOR_TAG).fetchSemanticsNode().boundsInRoot
        val heightDp = major.height / density
        println("STRAIN L1 major: ${heightDp}dp of ${screenDp}dp = ${heightDp / screenDp}, top ${major.top / density}dp")
        assertEquals("a 1500 px screen at density 280", 857f, screenDp, 1f)
        assertTrue("major starts under the 56 dp header, at ${major.top / density}dp", major.top / density in 56f..60f)
        assertTrue("major is 0.55 to 0.65 of the first screen", heightDp / screenDp in 0.55f..0.65f)
        for (label in listOf("Steps", "Calories", "Distance")) {
            val top = compose.onAllNodesWithText(label).fetchSemanticsNodes().first().boundsInRoot.top
            assertTrue("$label sits under the major", top >= major.bottom)
            assertTrue("$label is on the first screen", top / density < screenDp)
        }
        val bodyPx = pageBodyPx()
        val total = major.top + major.height + bodyPx + 32 * density
        println("STRAIN L4 scroll (empty fixture): ${total / compose.activity.resources.displayMetrics.heightPixels} screens")
        assertTrue("at most two screens", total / compose.activity.resources.displayMetrics.heightPixels <= 2f)
    }

    @Test
    fun aSeededDayWithSessionsZonesAndSportsAtMostTwoScreensWithTheDoseListAdded() {
        setPage(data = seededDay, workouts = seededWorkouts)
        compose.waitForIdle()
        val density = compose.activity.resources.displayMetrics.density
        val viewport = compose.activity.resources.displayMetrics.heightPixels.toFloat()
        val major = compose.onNodeWithTag(STRAIN_MAJOR_TAG).fetchSemanticsNode().boundsInRoot
        val total = major.top + major.height + pageBodyPx() + 32 * density
        // The dose list reads the database inside the page, so it cannot be seeded here: measure its panel on its own, four rows (one pager page).
        val doses = (1..4).map {
            GoosePkActivityRowModel("d$it", "caffeine", at(8 + it), "Caffeine", "Logged", "50 mg at bed")
        }
        val doseHeight = measureDosePanel(doses)
        println("STRAIN L4 seeded: page ${total / viewport} screens; dose panel ${doseHeight / density}dp; with doses ${(total + doseHeight) / viewport}")
        assertTrue("at most two screens with a day of data and four dose rows", (total + doseHeight) / viewport <= 2f)
    }

    /** The body under the major, unclipped layout height in px (the list reports its range in item indexes, not pixels). */
    private fun pageBodyPx(): Float = compose.onNodeWithTag(STRAIN_BODY_TAG).fetchSemanticsNode().size.height.toFloat()

    private fun measureDosePanel(rows: List<GoosePkActivityRowModel>): Float {
        compose.activityRule.scenario.onActivity { a ->
            val view = ComposeView(a)
            view.setContent {
                GooseTheme {
                    Box(Modifier.fillMaxWidth().testTag("dose_panel")) {
                        StrainSubstancesBlock(rows, day.toEpochDay(), { _, _ -> }, {})
                    }
                }
            }
            a.addContentView(view, ViewGroup.LayoutParams(a.window.decorView.width, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        compose.waitForIdle()
        return compose.onAllNodesWithTag("dose_panel").fetchSemanticsNodes().last().boundsInRoot.height
    }

    @Test fun tapTargetsTruncationAndTypeSizeAtFontScale1() = checkTapTruncationAndType(1f)

    @Test fun tapTargetsTruncationAndTypeSizeAtFontScale1Point3() = checkTapTruncationAndType(1.3f)

    @Test
    fun strainMajorChartCaptionStaysCompletelyInsideParentBoundsAt1Point3x() {
        setPage(fontScale = 1.3f, data = seededDay, workouts = seededWorkouts)
        compose.waitForIdle()
        val majorBounds = compose.onNodeWithTag(STRAIN_MAJOR_TAG).fetchSemanticsNode().boundsInRoot
        val readoutSlotBounds = compose.onNodeWithTag("goose_major_readout", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val captionBounds = compose.onNodeWithTag(MAJOR_CHART_READOUT_TAG, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot

        assertTrue("Strain caption ($captionBounds) must stay inside major ($majorBounds) at 1.3x",
            captionBounds.top >= majorBounds.top - 0.5f && captionBounds.bottom <= majorBounds.bottom + 0.5f &&
                captionBounds.left >= majorBounds.left - 0.5f && captionBounds.right <= majorBounds.right + 0.5f)
        assertTrue("Strain caption ($captionBounds) must stay inside readout slot ($readoutSlotBounds) at 1.3x",
            captionBounds.top >= readoutSlotBounds.top - 0.5f && captionBounds.bottom <= readoutSlotBounds.bottom + 0.5f)
        val captionTexts = compose.onAllNodes(SemanticsMatcher("caption text") {
            it.config.getOrNull(SemanticsActions.GetTextLayoutResult) != null &&
                it.boundsInRoot.top >= readoutSlotBounds.top - 0.5f &&
                it.boundsInRoot.bottom <= readoutSlotBounds.bottom + 0.5f
        }, useUnmergedTree = true).fetchSemanticsNodes()
        assertTrue("Strain readout slot must contain visible caption text at 1.3x", captionTexts.isNotEmpty())
        captionTexts.forEach { n ->
            val out = mutableListOf<TextLayoutResult>()
            n.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(out)
            out.forEach { layout ->
                assertFalse("Strain caption '${layout.layoutInput.text.text}' must not overflow height at 1.3x", layout.didOverflowHeight)
            }
        }
    }

    private fun checkTapTruncationAndType(scale: Float) {
        run {
            setPage(scale)
            compose.waitForIdle()
            val density = compose.activity.resources.displayMetrics.density
            val screenPx = compose.activity.resources.displayMetrics.heightPixels
            compose.onAllNodes(hasClickAction()).fetchSemanticsNodes().filter { it.boundsInRoot.height > 0f && it.boundsInRoot.bottom < screenPx - 1f }.forEach {
                assertTrue("L5 tap target ${it.boundsInRoot.height / density}dp tall at ${it.boundsInRoot.top / density}dp",
                    it.boundsInRoot.height / density >= 47.5f)
            }
            compose.onAllNodes(SemanticsMatcher("has text layout") {
                it.config.getOrNull(SemanticsActions.GetTextLayoutResult) != null
            }).fetchSemanticsNodes().filter { it.boundsInRoot.top < screenPx }.forEach { node ->
                val results = mutableListOf<TextLayoutResult>()
                node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(results)
                results.forEach {
                    assertFalse("L2 truncated at font scale $scale: ${it.layoutInput.text.text} w=${it.size.width} multi=${it.multiParagraph.width} lines=${it.lineCount} ellipsized=${(0 until it.lineCount).any { l -> it.isLineEllipsized(l) }} ow=${it.didOverflowWidth} oh=${it.didOverflowHeight}", (0 until it.lineCount).any { l -> it.isLineEllipsized(l) })
                    val sp = it.layoutInput.style.fontSize.value
                    val tick = Regex("""\d\d|\d+[ap]""").matches(it.layoutInput.text.text)
                    assertTrue("L3 ${it.layoutInput.text.text} is ${sp}sp", sp >= 12f || (tick && sp >= 11f))
                }
            }
        }
    }

    @Test
    fun theFilesCarryNoInlineTypeSpacingOrDateFormatters() {
        val dir = listOf("src/main/java/com/noop/ui/strain", "app/src/main/java/com/noop/ui/strain", "noop-android/android/app/src/main/java/com/noop/ui/strain")
            .map { File(it) }.first { it.isDirectory }
        for (name in listOf("StrainDayScreen.kt", "StrainDayContent.kt", "StrainDayCurve.kt")) {
            val code = File(dir, name).readLines().filterNot { it.trimStart().startsWith("//") || it.trimStart().startsWith("*") }
            val raw = Regex("""\b\d+(\.\d+)?\.(sp|dp)\b""")
            // Geometry the plot draws (strokes, dots, dashes, hairlines) and the major's clamp are sizes, not spacing.
            val offenders = code.filter { raw.containsMatchIn(it) }
                .filterNot { "toPx()" in it || "Stroke" in it || "StrainMajor" in it }
            assertTrue("$name: $offenders", offenders.isEmpty())
            assertFalse("$name: a private date formatter", code.any { "ofPattern" in it || "DateTimeFormatter" in it })
            assertFalse("$name: set to truncate", code.any { "TextOverflow" in it || "maxLines" in it })
        }
    }
}
