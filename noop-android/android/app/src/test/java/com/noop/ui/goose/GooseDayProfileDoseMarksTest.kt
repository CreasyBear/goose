package com.noop.ui.goose

import com.noop.domain.DatasetKey
import com.noop.ui.designsystem.GooseTheme


import com.noop.ui.daytimeline.DayClockProfile
import com.noop.ui.daytimeline.PreparedUnifiedDayProfile
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.down
import androidx.compose.ui.test.moveBy
import androidx.compose.ui.test.up
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import com.noop.biohack.pk.ClinicalCatalog
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import com.noop.ui.designsystem.CompositeMetrics
import com.noop.ui.designsystem.GoosePlotHeight
import com.noop.ui.designsystem.GoosePlotSideInset
import com.noop.ui.daytimeline.OnBoardModel
import com.noop.ui.daytimeline.UNIFIED_PLOT_TAG

/** Dose marks, call-outs and the scrub readout now live on the existing 24 h day chart's lower rail. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GooseDayProfileDoseMarksTest {
    init { Snapshot.sendApplyNotifications() }

    @get:Rule val compose = createComposeRule()

    private val f = PkDisplayFixture()
    private val opened = mutableListOf<String>()
    private lateinit var view: View

    private fun preparedWithDoses(): PreparedUnifiedDayProfile {
        f.dose(ClinicalCatalog.CAFFEINE, f.at(8), amount = 80.0, id = "A")
        f.dose(ClinicalCatalog.CAFFEINE, f.at(14), amount = 80.0, id = "B")
        f.dose(ClinicalCatalog.L_THEANINE, f.at(14), id = "C")
        f.dose(ClinicalCatalog.ETHANOL, f.at(19), id = "W")
        return runBlocking { f.profile(f.snapshot()) }
    }

    private fun show(prepared: PreparedUnifiedDayProfile, fullScreenLandscape: Boolean = false) {
        compose.setContent {
            view = LocalView.current
            GooseTheme {
                Box(Modifier.fillMaxWidth().padding(16.dp)) {
                    DayClockProfile(
                        prepared = prepared,
                        datasetKey = DatasetKey("core", "day", "2026-12-01", "UTC", 1L),
                        title = "Day",
                        kicker = "DAY",
                        restValue = "70 bpm",
                        restTag = "24H MEAN",
                        restLegend = null,
                        fullScreenLandscape = fullScreenLandscape,
                        onOpenDose = { opened += it },
                    )
                }
            }
        }
    }

    /** The plot is drawn GoosePlot's side inset (whole pixels) in from each edge of the tagged node; the rest is the day. */
    private fun xFor(model: OnBoardModel, epoch: Long, width: Float, density: Float): Float {
        val inset = Math.round(GoosePlotSideInset.value * density).toFloat()
        return inset + model.fractionOf(epoch) * (width - 2 * inset)
    }

    private fun tapRailAt(model: OnBoardModel, epoch: Long) {
        val mark = model.marks.first { it.epochSec == epoch }
        compose.onNodeWithContentDescription("at ${mark.timeText}", substring = true).performClick()
    }

    @Test fun theChartCarriesTheOnBoardModelWithOneMarkPerDose() {
        val prepared = preparedWithDoses()
        assertNotNull(prepared.onBoard)
        val model = prepared.onBoard!!
        assertEquals(listOf("A", "B", "C", "W"), model.marks.map { it.doseId }.sorted())
        assertTrue(prepared.hasLowerRail)
    }

    @Test fun compactStripReadsAsAStripAndClearsItsReadoutWhenTheFingerLifts() {
        val prepared = preparedWithDoses()
        compose.setContent {
            GooseTheme {
                Box(Modifier.fillMaxWidth().padding(16.dp)) {
                    DayClockProfile(
                        prepared = prepared,
                        datasetKey = DatasetKey("core", "day", "2026-12-01", "UTC", 1L),
                        title = "24 hours", kicker = "", restValue = "70 bpm", restTag = "24H MEAN", restLegend = null,
                        compact = true, nowEpochSec = f.at(12),
                    )
                }
            }
        }
        val plot = compose.onNodeWithTag(UNIFIED_PLOT_TAG)
        // The compact lane and the hour ruler under it (no dose lane: the strip opens no dose).
        plot.assertHeightIsEqualTo(GoosePlotHeight.Compact.dp + CompositeMetrics.Ruler)
        compose.onNodeWithText("24H MEAN 70 bpm", substring = true).assertExists()
        plot.performTouchInput { down(center); moveBy(Offset(density * 60f, 0f)) }
        compose.onNodeWithText("24H MEAN 70 bpm", substring = true).assertDoesNotExist()
        plot.performTouchInput { up() }
        compose.onNodeWithText("24H MEAN 70 bpm", substring = true).assertExists()
    }

    @Test fun tappingASingleMarkInTheRailOpensThatDose() {
        val prepared = preparedWithDoses()
        show(prepared)
        tapRailAt(prepared.onBoard!!, f.at(8))
        compose.runOnIdle { assertEquals(listOf("A"), opened) }
    }

    @Test fun twoDosesAtTheSameMinuteOfferAChoiceAndEachOpensItsOwnId() {
        val prepared = preparedWithDoses()
        val model = prepared.onBoard!!
        show(prepared)
        tapRailAt(model, f.at(14))
        compose.onNodeWithText("Open which dose?").assertIsDisplayed()
        val theanine = model.marks.first { it.doseId == "C" }.label
        compose.onNode(hasText(theanine) and hasAnyAncestor(isDialog())).performClick()
        compose.runOnIdle { assertEquals(listOf("C"), opened) }
        tapRailAt(model, f.at(14))
        compose.onNode(hasText("80 mg · 14:00") and hasAnyAncestor(isDialog())).performClick()
        compose.runOnIdle { assertEquals(listOf("C", "B"), opened) }
    }

    @Test fun everyMarkHasAnAccessibleOpenAction() {
        val prepared = preparedWithDoses()
        show(prepared)
        val actions = compose.onNodeWithTag(UNIFIED_PLOT_TAG).fetchSemanticsNode().config[SemanticsActions.CustomActions]
        assertEquals(4, actions.count { it.label.startsWith("Open ") })
        val theanine = prepared.onBoard!!.marks.first { it.doseId == "C" }.label
        actions.first { it.label.startsWith("Open $theanine") }.action()
        compose.runOnIdle { assertEquals(listOf("C"), opened) }
    }

    @Test fun idleChartShowsPeakAndClearByCalloutsPerCompound() {
        show(preparedWithDoses())
        compose.onAllNodesWithText("Peak", substring = true).onFirst().assertIsDisplayed()
        compose.onAllNodesWithText("Clear by", substring = true).onFirst().assertIsDisplayed()
        capture("day-chart-idle")
    }

    @Test fun scrubbingReadsEveryCompoundWithUnitsAndEstimate() {
        val prepared = preparedWithDoses()
        val model = prepared.onBoard!!
        show(prepared)
        compose.onNodeWithTag(UNIFIED_PLOT_TAG).performTouchInput {
            click(Offset(xFor(model, f.at(19, 45), width.toFloat(), density), 40f * density))
        }
        compose.onAllNodesWithText("mg est.", substring = true).onFirst().assertIsDisplayed()
        compose.onAllNodesWithText("g/dL est.", substring = true).onFirst().assertIsDisplayed()
        capture("day-chart-scrub")
    }

    @Config(qualifiers = "w891dp-h411dp")
    @Test fun landscapeChartStillOpensDoses() {
        val prepared = preparedWithDoses()
        show(prepared, fullScreenLandscape = true)
        tapRailAt(prepared.onBoard!!, f.at(19))
        compose.runOnIdle { assertEquals(listOf("W"), opened) }
        capture("day-chart-landscape")
    }

    /** Writes a screenshot when NOOP_S2_SHOTS names a directory (evidence only, never compared). */
    private fun capture(name: String) {
        val dir = System.getenv("NOOP_S2_SHOTS") ?: return
        val image = compose.runOnIdle {
            Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }
        }
        File(dir).mkdirs()
        File(dir, "$name.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
        assertTrue(image.width > 0)
    }
}
