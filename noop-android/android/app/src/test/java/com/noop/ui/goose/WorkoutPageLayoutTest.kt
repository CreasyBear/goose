package com.noop.ui.goose


import com.noop.ui.biohack.WorkoutPkLoadResult
import com.noop.ui.recovery.*
import com.noop.ui.strain.*
import com.noop.ui.strain.GooseWorkoutHrMath
import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import com.noop.data.WorkoutRow
import com.noop.prefs.UnitSystem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.LocalDate
import java.time.ZoneId

/** One session: the heart-rate trace is the major, about three fifths of the first screen (720 x 1500 px at density 280). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h857dp-280dpi")
class WorkoutPageLayoutTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val perth = ZoneId.of("Australia/Perth")
    private val day = LocalDate.of(2026, 12, 5)
    private val start = day.atTime(9, 27).atZone(perth).toEpochSecond()
    private val end = start + 53 * 60L

    private fun workout(avg: Int? = 129, max: Int? = 145) = WorkoutRow(
        deviceId = "strap", startTs = start, endTs = end, sport = "Swimming", source = "strap",
        durationS = 53 * 60.0, avgHr = avg, maxHr = max, strain = 9.7,
    )

    private fun page(w: WorkoutRow, withTrace: Boolean, fontScale: Float = 1f, viewportOverride: androidx.compose.ui.unit.Dp? = null) {
        val samples = if (withTrace) (0..53).map { TimedDatum(start + it * 60L, 110.0 + (it % 20) * 2.0) } else emptyList()
        val breakdown = WorkoutZoneMath.resolveZoneBreakdown(null, samples, EpochWindow(start, end), 190, 60.0)
        val derived = WorkoutDetailDerived(
            maxHr = 190,
            zoneBreakdown = breakdown,
            hrrGeometry = GooseWorkoutHrMath.buildHrrGeometry(start, end, 120L, false, null, null, null),
            datasetKey = DatasetKey("strap", "workout_hr:Swimming", "$start:$end", perth.id, 1L),
        )
        compose.setContent {
            val d = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(d.density, fontScale)) {
                GooseTheme {
                    val sized = if (viewportOverride != null) Modifier.requiredHeight(viewportOverride) else Modifier
                    androidx.compose.foundation.layout.Box(sized) {
                        WorkoutSessionContent(
                            workout = w, workoutDate = day, zone = perth,
                            loaded = WorkoutDetailLoaded(hrSamples = samples), derived = derived, pkLoad = WorkoutPkLoadResult(),
                            distanceUnitSystem = UnitSystem.METRIC, currentRpe = null,
                            canEditOrDelete = true, previousSessions = listOf(w.copy(startTs = start - 86_400L, endTs = end - 86_400L)),
                            onBack = {}, onPreviousSessions = {}, onScrubTimestampChanged = {}, onSelectRpe = {},
                            onOpenExerciseProgression = {}, onOpenDoseDetail = { _, _ -> }, onOpenBodyLoadPk = {}, onEdit = {}, onDelete = {},
                        )
                    }
                }
            }
        }
        compose.waitForIdle()
    }

    /** Every text node's layout, with the screen position of its top, for the L2 and L3 checks. */
    private fun textLayouts(): List<Pair<androidx.compose.ui.semantics.SemanticsNode, androidx.compose.ui.text.TextLayoutResult>> =
        compose.onAllNodes(androidx.compose.ui.test.SemanticsMatcher.keyIsDefined(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult))
            .fetchSemanticsNodes().mapNotNull { node ->
                val out = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
                androidx.compose.ui.semantics.SemanticsConfiguration::class.java.let { node.config }.let { cfg -> if (androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult in cfg) cfg[androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult].action?.invoke(out) }
                out.firstOrNull()?.let { node to it }
            }

    @Test
    fun theHeartRateTraceIsAboutThreeFifthsOfTheFirstScreen() {
        page(workout(), withTrace = true)
        val density = compose.activity.resources.displayMetrics.density
        assertEquals("density 280", 1.75f, density, 0.01f)
        val major = compose.onNodeWithTag(WORKOUT_MAJOR_TAG).fetchSemanticsNode().boundsInRoot
        val screenDp = 1500f / density
        val heightDp = major.height / density
        println("WORKOUT-MAJOR height=${heightDp}dp screen=${screenDp}dp ratio=${heightDp / screenDp}")
        assertTrue("major starts under the 56 dp header, at ${major.top / density}dp", major.top / density in 56f..66f)
        assertTrue("L1: the major is 0.55 to 0.65 of the whole 1500 px first screen, ${heightDp / screenDp}", heightDp / screenDp in 0.55f..0.65f)
        val figures = compose.onNodeWithText("Duration").fetchSemanticsNode().boundsInRoot
        assertTrue("figures sit below the major", figures.top >= major.bottom - 1f)
    }

    private fun assertFirstScreenTextReadable(scale: Float) {
        page(workout(), withTrace = true, fontScale = scale)
        val firstScreen = textLayouts().filter { it.first.boundsInRoot.top < 1500f }
        assertTrue("text is on the first screen", firstScreen.size > 10)
        val cut = firstScreen.filter { (_, layout) -> (0 until layout.lineCount).any { layout.isLineEllipsized(it) } }.map { it.second.layoutInput.text.text }
        assertTrue("L2 at font scale $scale: text cut off: $cut", cut.isEmpty())
        val small = firstScreen.filter { (_, layout) ->
            val size = layout.layoutInput.style.fontSize
            size.isSp && size.value < 12f
        }.map { it.second.layoutInput.text.text }
        assertTrue("L3 at font scale $scale: text under 12 sp: $small", small.isEmpty())
    }

    @Test
    fun noTextIsCutOffOrUnder12spOnTheFirstScreenAtFontScale1() = assertFirstScreenTextReadable(1f)

    @Test
    fun noTextIsCutOffOrUnder12spOnTheFirstScreenAtFontScale1_3() = assertFirstScreenTextReadable(1.3f)

    @Test
    fun workoutMajorChartCaptionStaysCompletelyInsideParentBoundsAt1Point3x() {
        page(workout(), withTrace = true, fontScale = 1.3f)
        val majorBounds = compose.onNodeWithTag(WORKOUT_MAJOR_TAG).fetchSemanticsNode().boundsInRoot
        val readoutSlotBounds = compose.onNodeWithTag("goose_major_readout", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val captionBounds = compose.onNodeWithTag(MAJOR_CHART_READOUT_TAG, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot

        assertTrue("Workout caption ($captionBounds) must stay inside major ($majorBounds) at 1.3x",
            captionBounds.top >= majorBounds.top - 0.5f && captionBounds.bottom <= majorBounds.bottom + 0.5f &&
                captionBounds.left >= majorBounds.left - 0.5f && captionBounds.right <= majorBounds.right + 0.5f)
        assertTrue("Workout caption ($captionBounds) must stay inside readout slot ($readoutSlotBounds) at 1.3x",
            captionBounds.top >= readoutSlotBounds.top - 0.5f && captionBounds.bottom <= readoutSlotBounds.bottom + 0.5f)
        val captionTexts = textLayouts().filter { (n, _) ->
            n.boundsInRoot.top >= readoutSlotBounds.top - 0.5f && n.boundsInRoot.bottom <= readoutSlotBounds.bottom + 0.5f
        }
        assertTrue("Workout readout slot must contain visible caption text at 1.3x", captionTexts.isNotEmpty())
        captionTexts.forEach { (_, layout) ->
            assertFalse("Workout caption '${layout.layoutInput.text.text}' must not overflow height at 1.3x", layout.didOverflowHeight)
        }
    }

    @Test
    fun everyTappableThingIsAtLeast48dp() {
        page(workout(), withTrace = true)
        val density = compose.activity.resources.displayMetrics.density
        val small = compose.onAllNodes(hasClickAction()).fetchSemanticsNodes()
            .filter { it.boundsInRoot.height > 0f && it.boundsInRoot.height / density < 47.5f }
            .map { it.boundsInRoot.height / density }
        assertTrue("L5: taps under 48 dp: $small", small.isEmpty())
    }

    @Test
    fun thePageIsAtMostTwoScreens() {
        // L4: render the page in a tall viewport so every row is composed, then take the major back to its real height.
        page(workout(), withTrace = true, viewportOverride = androidx.compose.ui.unit.Dp(4_000f))
        val density = compose.activity.resources.displayMetrics.density
        val bottomDp = compose.onNodeWithText("Delete activity").fetchSemanticsNode().boundsInRoot.bottom / density
        val tallMajorBounds = compose.onNodeWithTag(WORKOUT_MAJOR_TAG).fetchSemanticsNode().boundsInRoot
        val tallMajor = tallMajorBounds.height / density
        val realMajor = 480f
        val contentDp = bottomDp - tallMajorBounds.top / density - (tallMajor - realMajor) + 32f
        val screens = contentDp / (1500f / density - 56f)
        println("WORKOUT-PAGE content=${contentDp}dp screens=$screens (fixture has no bounce-back, no on-board panel)")
        assertTrue("L4: page is at most two screens, $screens", screens <= 2f)
    }

    @Test
    fun aSessionWithNoHeartRateSaysSoAndIsNotCountedInStrain() {
        page(workout(avg = null, max = null).copy(strain = 0.0), withTrace = false)
        compose.onNodeWithText("No heart rate, not counted in strain").assertExists()
        compose.onNodeWithText("/ 21").assertDoesNotExist()
        assertFalse(GooseWorkoutHrMath.hasHeartRate(null, null))
        assertTrue(GooseWorkoutHrMath.hasHeartRate(129, null))
    }

    @Test
    fun aManualSessionWithNoHeartRateUsesTheGlossaryManualNote() {
        page(workout(avg = null, max = null).copy(source = "manual", strain = 0.0), withTrace = false)
        compose.onNodeWithText(com.noop.ui.designsystem.keepClausesWhole("Manual entry · no heart rate")).assertExists()
        compose.onNodeWithText("/ 21").assertDoesNotExist()
    }

    @Test
    fun aDoseBeforeTheStartIsNeverClampedOntoTheLeftEdge() {
        val window = EpochWindow(start, end + 120L)
        assertEquals(listOf(start + 600L), doseTicksInWindow(listOf(start - 3_000L, start + 600L), window))
        assertEquals(emptyList<Long>(), doseTicksInWindow(listOf(start - 1L, end + 121L), window))
    }

    @Test
    fun theFirstScreenHasNoTruncationAndTheFilesKeepToTheTokens() {
        val dir = listOf("src/main/java/com/noop/ui/strain", "app/src/main/java/com/noop/ui/strain", "noop-android/android/app/src/main/java/com/noop/ui/strain")
            .map { File(it) }.first { it.isDirectory }
        val workouts = File(dir, "WorkoutSessionContent.kt").readText()
        val page = workouts.substringAfter("internal fun WorkoutSessionContent(").substringBefore("internal fun ConfirmWorkoutDelete(")
        assertFalse("nothing on the first screen is set to truncate", page.contains("Ellipsis") || page.contains("maxLines"))
        for (name in listOf("WorkoutDetailScreen.kt", "WorkoutSessionContent.kt", "WorkoutHrSeries.kt", "WorkoutHrMath.kt")) {
            val src = File(dir, name).readText()
            assertFalse("$name has a private date pattern", src.contains("ofPattern") || src.contains("DateTimeFormatter"))
            assertFalse("$name sets a text size inline", Regex("""fontSize\s*=|\b\d+(\.\d+)?\.sp\b""").containsMatchIn(src))
            assertFalse("$name uses a raw spacing value where a token exists",
                Regex("""(padding|spacedBy|Spacer\(Modifier\.(height|width))\([^)]*\b\d+\.dp""").containsMatchIn(src))
        }
    }
}
