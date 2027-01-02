package com.noop.ui

import com.noop.domain.GooseSessionClocks

import android.app.Application
import android.content.Context
import android.graphics.Insets
import android.view.View
import android.view.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.health.connect.client.HealthConnectClient
import com.noop.biohack.PkPendingScheduleItem
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.PkDoseInput
import com.noop.core.CoreRead
import com.noop.ui.designsystem.CAPTURE_LOG_TAG
import com.noop.ui.biohack.CAPTURE_TAKEN_ROW_TAG
import com.noop.ui.biohack.createDoseEventForSpec
import com.noop.ui.designsystem.GooseBentoPair
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.PlotSpec
import com.noop.ui.designsystem.ScaleSpec
import com.noop.ui.designsystem.Signal
import com.noop.ui.designsystem.TODAY_VITAL_GRID_V2_TAG
import com.noop.ui.StrapStatusChrome
import com.noop.ui.capture.GooseCaptureDeck
import com.noop.ui.presenter.CaptureMode
import com.noop.ui.presenter.Timeline36hEvent
import com.noop.ui.presenter.Timeline36hUiModel
import com.noop.ui.today.GooseCalibrationStatus
import com.noop.ui.capture.LiveDosePreviewMath
import com.noop.ui.instruments.Timeline36hScreen
import com.noop.ui.today.buildCircadian36hWindow
import com.noop.ui.today.buildTimeline36hModel
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import com.noop.core.CoreFood
import com.noop.ui.biohack.UndoableCommitReceipt
import com.noop.ui.capture.resolveDefaultCaptureEpochSec
import java.util.concurrent.CopyOnWriteArrayList
import org.json.JSONObject
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowDialog
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h800dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GooseAndroidHeroCaptureTest {
    @org.junit.Before fun installFakeBiohackSeam() { com.noop.biohack.FakeCoreBiohackSeam.install() }
    @org.junit.After fun tearDownFakeBiohackSeam() { com.noop.biohack.FakeCoreBiohackSeam.uninstall() }
    @get:Rule val compose = createComposeRule()

    private val caffeine = ClinicalCatalog.CAFFEINE
    private val anchor = Instant.parse("2026-11-20T14:20:00Z").epochSecond

    /** The live preview the capture sheet draws: a caffeine curve with a peak and a decay, on the baseline's grid. */
    @Test
    fun livePreviewHasPeakAndDecayOnTheBaselinesGrid() {
        val zone = ZoneOffset.UTC
        val preview = LiveDosePreviewMath.compute(
            caffeine, caffeine.defaultDose, anchor,
            existingDoses = listOf(createDoseEventForSpec("morning", caffeine, caffeine.defaultDose, anchor - 18_000)),
            zone = zone,
        )
        assertTrue(hasPeakAndDecay(preview.combinedCurvePoints))
        assertFalse(hasPeakAndDecay(List(preview.combinedCurvePoints.size) { 50f }))
        assertEquals(preview.baselineCurvePoints.size, preview.combinedCurvePoints.size)
    }

    @Test
    fun timelineUsesTheWholeWindowWithSleepOnlyNadirAndResettableCutoff() {
        val start = anchor - 28_800
        val window = buildCircadian36hWindow(
            anchor,
            listOf(CoreRead.HeartPoint(start + 300, 54.0), CoreRead.HeartPoint(anchor - 300, 42.0)),
            listOf(night(listOf(CoreRead.Night.Stage("deep", start, start + 3_600)))),
            lowest = CoreRead.LowestHeartRate(54.0, start + 300),
        )
        val bed = anchor + 28_800
        compose.setContent {
            GooseTheme {
                val model = buildTimeline36hModel(
                    window, listOf(PkDoseInput("draft", caffeine.id, caffeine.defaultDose, anchor - 600)),
                    emptyList(), bed, ZoneOffset.UTC, GooseTheme.tokens,
                )
                assertEquals(anchor - 86_400, model.windowStartEpochSec)
                assertEquals(129_600L, model.windowDurationSec)
                assertEquals(54, model.nadirBpm)
                assertEquals(42f, model.hrSamples.last().second)
                assertTrue(hasPeakAndDecay(model.pkTrajectories.single().normalizedSamples.toList()))
                val events = mutableListOf<Timeline36hEvent>()
                val defaultCut = model.windowStartEpochSec + 30L * 3_600L
                val rule = ScaleSpec(
                    mode = ScaleSpec.Mode.PillRuler,
                    axis = ScaleSpec.Axis.Horizontal,
                    min = model.windowStartEpochSec + 20L * 3_600L,
                    max = model.windowStartEpochSec + 34L * 3_600L,
                    value = defaultCut,
                    step = 300L,
                    id = "cutoff",
                    label = "Bedtime cutoff",
                )
                Timeline36hScreen(
                    model = Timeline36hUiModel(
                        isLoading = false,
                        selectedDate = LocalDate.of(2026, 11, 19),
                        model = model,
                        hrPlot = null,
                        sleepPlot = null,
                        pkPlot = null,
                        cutoffRule = rule,
                        cutoffSlice = null,
                        cutoffEpochSec = defaultCut,
                        defaultCutoffEpochSec = defaultCut,
                        cutoffDrawerExpanded = true,
                        evidence = emptyList(),
                        strapChrome = StrapStatusChrome(),
                        provenanceNote = null,
                    ),
                    onEvent = { events += it },
                )
            }
        }
        compose.onNode(hasContentDescription("36h Timeline")).assertIsDisplayed()
        compose.onNodeWithText("Bedtime cutoff").performScrollTo().assertIsDisplayed()
    }

    @Test
    @Config(shadows = [CaptureMealCore::class, CaptureUnavailableHealthConnect::class])
    fun oneStagedFoodCommitsFromTheRealSheetWithTheKeyboardUp() = captureMeal("Apple")

    @Test
    @Config(shadows = [CaptureMealCore::class, CaptureUnavailableHealthConnect::class])
    fun twoStagedFoodsCommitFromTheSameBottomAction() = captureMeal("Apple", "Carrot")

    /**
     * The capture deck reads `GooseSessionClocks`, never the host clock, so "now" is pinned here: 12:30 UTC on a day after
     * the (past) capture day, whose default time is now's wall-clock minute on that day. A host clock inside
     * `00:00–04:00` UTC used to put that minute on the previous biological day and fail the day-key check; with the
     * clock injected the test is the same at any hour and in any TZ.
     */
    private fun captureMeal(vararg foods: String) {
        GooseSessionClocks.withScoped(GooseSessionClocks.fixed(Instant.parse("2026-01-15T12:30:00Z"))) {
            captureMealAtPinnedClock(*foods)
        }
    }

    private fun captureMealAtPinnedClock(vararg foods: String) {
        CaptureMealCore.entries.clear()
        val zone = ZoneOffset.UTC
        val date = LocalDate.of(2025, 11, 20)
        val beforeOpen = GooseSessionClocks.current().now()
        lateinit var captureView: View
        val receipts = CopyOnWriteArrayList<UndoableCommitReceipt>()
        compose.setContent {
            captureView = LocalView.current
            GooseTheme {
                GooseCaptureDeck(
                    selectedDate = date,
                    initialMode = CaptureMode.Food,
                    onDismiss = {},
                    onCommitted = { receipts += it },
                    zone = zone,
                )
            }
        }

        val log = compose.onNodeWithTag(CAPTURE_LOG_TAG)
        log.assertDoesNotExist()
        compose.onNode(hasContentDescription("Search foods")).performClick()
        compose.waitForIdle()
        val search = compose.onNode(hasSetTextAction())
        foods.forEachIndexed { index, food ->
            search.performTextReplacement(food)
            compose.waitUntil(timeoutMillis = 10_000) {
                compose.onAllNodes(hasText(food) and !hasSetTextAction()).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNode(hasContentDescription("Add $food")).performClick()
            compose.onNodeWithText("TRAY · " + (index + 1)).assertIsDisplayed()
            log.assertIsDisplayed().assertIsNotEnabled().assertHeightIsEqualTo(52.dp)
        }
        compose.onNodeWithTag(CAPTURE_TAKEN_ROW_TAG).performScrollTo().performClick()
        log.assertIsNotEnabled()
        compose.onNode(hasContentDescription("Decrease")).performClick()
        val afterOpen = GooseSessionClocks.current().now()
        compose.onNode(hasContentDescription("Apply")).assertIsEnabled().performClick()
        log.assertIsEnabled()

        val beforeIme = log.getUnclippedBoundsInRoot()
        search.performClick()
        compose.runOnIdle {
            val heightPx = (240 * captureView.resources.displayMetrics.density).toInt()
            val imeInsets = WindowInsets.Builder()
                .setInsets(WindowInsets.Type.ime(), Insets.of(0, 0, 0, heightPx))
                .setVisible(WindowInsets.Type.ime(), true)
                .build()
            captureView.dispatchApplyWindowInsets(imeInsets)
        }
        val aboveIme = log.assertIsDisplayed().assertIsEnabled().assertHeightIsEqualTo(52.dp).getUnclippedBoundsInRoot()
        assertEquals(beforeIme.bottom - 240.dp, aboveIme.bottom)
        compose.onAllNodesWithTag(CAPTURE_LOG_TAG).assertCountEquals(1)
        log.performClick()
        compose.waitUntil(timeoutMillis = 10_000) { receipts.isNotEmpty() }
        val receipt = receipts.single()
        val rows = CaptureMealCore.entries.toList()
        assertEquals(foods.toList(), rows.map { it.name })
        assertEquals(rows.map { it.id }, receipt.insertedFoodIds)
        fun pickedMinute(instant: Instant): Long {
            val local = resolveDefaultCaptureEpochSec(date, instant, zone)
            val wallTime = Instant.ofEpochSecond(local).atZone(zone).toLocalTime().minusMinutes(1).withSecond(0).withNano(0)
            return date.atTime(wallTime).atZone(zone).toEpochSecond()
        }
        val expectedTime = pickedMinute(beforeOpen)
        val latestTime = pickedMinute(afterOpen)
        val loggedAt = rows.map { it.loggedAt }.distinct().single()
        assertTrue(loggedAt in expectedTime..latestTime)
        assertEquals(GooseSessionClocks.fixed(Instant.ofEpochSecond(loggedAt), zone).capture().logicalDay.toString(), receipt.dayKey)
    }

    private fun numberStyle(value: String): androidx.compose.ui.text.TextStyle {
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(value, useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { read -> assertTrue(read(layouts)) }
        return layouts.single().layoutInput.style
    }

    private fun night(stages: List<CoreRead.Night.Stage>): CoreRead.Night =
        CoreRead.Night(anchor - 28_800, anchor - 25_200, null, null, null, false, stages = stages)

    private fun hasPeakAndDecay(values: List<Float>): Boolean {
        if (values.size < 3) return false
        val peak = values.maxOrNull() ?: return false
        val peakIndex = values.indexOf(peak)
        return peakIndex in 1 until values.lastIndex && peak > values.first() && peak > values.last()
    }
}


/** Swift food RPC boundary for the offline JVM. The sheet, staging reducer and commit executor run unchanged. */
@Implements(CoreFood::class, isInAndroidSdk = false)
class CaptureMealCore {
    @Implementation
    @Suppress("UNUSED_PARAMETER")
    fun searchWithCombo(query: String, limit: Int): CoreFood.SearchResult =
        CoreFood.SearchResult(
            listOf(CoreFood.item(JSONObject().put("id", "fixture:$query").put("source", "fixture").put("name", query)
                .put("servingG", 100).put("per100g", JSONObject().put("energy_kcal", 50)))),
        )

    @Implementation
    @Suppress("UNUSED_PARAMETER")
    fun logCart(
        lines: List<CoreFood.CartLine>,
        atEpoch: Long,
        meal: String?,
        origin: String,
        photoId: String?,
    ): List<CoreFood.Entry> = lines.mapIndexed { index, line ->
        CoreFood.Entry(
            id = "food-$index",
            loggedAt = atEpoch,
            day = Instant.ofEpochSecond(atEpoch).atZone(ZoneOffset.UTC).toLocalDate().toString(),
            meal = meal,
            foodId = line.item.id,
            name = line.item.name,
            brand = null,
            grams = line.grams,
            portionLabel = line.portionLabel,
            totals = line.item.scaled(line.grams),
            per100g = line.item.per100g,
            origin = origin,
            healthId = null,
        )
    }.also(entries::addAll)

    @Implementation
    fun day(day: String): CoreFood.Day {
        val rows = entries.filter { it.day == day }
        val meals = if (rows.isEmpty()) emptyList() else listOf(CoreFood.Meal("meal", rows.first().loggedAt, rows, emptyMap()))
        return CoreFood.Day(day, meals, emptyMap(), null, null)
    }

    companion object {
        val entries = CopyOnWriteArrayList<CoreFood.Entry>()
    }
}

/** The emulator fixture has no Health Connect service. */
@Implements(HealthConnectClient.Companion::class, isInAndroidSdk = false)
class CaptureUnavailableHealthConnect {
    @Implementation
    @Suppress("UNUSED_PARAMETER")
    fun getSdkStatus(context: Context, providerPackageName: String): Int = HealthConnectClient.SDK_UNAVAILABLE
}
