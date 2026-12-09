package com.noop.ui.strain

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import com.noop.data.WorkoutRow
import com.noop.ui.HrZoneSlice
import com.noop.ui.StrainTargetBand
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.PROPORTION_TRACK_TAG
import com.noop.ui.goose.DatasetKey
import com.noop.ui.goose.EpochWindow
import com.noop.ui.goose.TimedDatum
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.LocalDate
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h857dp-280dpi")
class R3StrainWorkoutZonesTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun strainDayLegendIsConciseForLargeFontMarkerPills() {
        val day = LocalDate.of(2026, 12, 5)
        val zone = ZoneId.of("UTC")
        val start = day.atTime(9, 0).atZone(zone).toEpochSecond()
        val end = day.atTime(18, 0).atZone(zone).toEpochSecond()
        val model = computeCumulativeStrainChronograph(
            curve = listOf(start + 300L to 0.0, end to 53.33),
            hrPoints = listOf(TimedDatum(start, 65.0), TimedDatum(end - 1L, 145.0)),
            dayWindow = EpochWindow(start, end),
            workouts = listOf(
                WorkoutRow(
                    deviceId = "strap",
                    startTs = start + 3600L,
                    endTs = start + 5400L,
                    sport = "HIIT",
                    source = "strap",
                    durationS = 1800.0,
                    avgHr = 150,
                    maxHr = 175,
                    strain = 11.2,
                ),
            ),
            target = StrainTargetBand(10.0, 14.0, "10.0–14.0"),
            authoritativeDayStrain0To21 = 11.2,
        )
        val series = strainDaySeries(
            model = model,
            key = DatasetKey("strap", "strain_day", day.toString(), zone.id, 1L),
            date = day,
            zone = zone,
            dates = GooseDateFormats(is24Hour = true),
            workouts = emptyList(),
        )
        assertEquals("Cumulative Strain · target band", series.restLegendText)
    }

    @Test
    fun heartRateZoneRowsShowStaticSubtitleAndAlignTrailingDurationAndBarsToSameRightEdge() {
        val slices = listOf(
            HrZoneSlice(zone = 0, name = "Below zone 1", rangeLabel = "", minutes = 4.0, fraction = 0.25f),
            HrZoneSlice(zone = 1, name = "Warm up", rangeLabel = "50-60% HRR", minutes = 8.0, fraction = 0.50f),
            HrZoneSlice(zone = 2, name = "Fat burn", rangeLabel = "60-70% HRR", minutes = 4.0, fraction = 0.25f),
        )
        compose.setContent {
            GooseTheme {
                HeartRateZones(zones = slices, basis = "Measured against 190 bpm max")
            }
        }
        compose.waitForIdle()

        compose.onNodeWithText("50-60% of reserve · 50%", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("60-70% of reserve · 25%", useUnmergedTree = true).assertExists()

        val tracks = compose.onAllNodesWithTag(PROPORTION_TRACK_TAG, useUnmergedTree = true).fetchSemanticsNodes()
        assertEquals(3, tracks.size)
        val rights = tracks.map { it.boundsInRoot.right }
        assertEquals(rights[0], rights[1], 1f)
        assertEquals(rights[0], rights[2], 1f)

        val d1Right = compose.onNodeWithText("8m", useUnmergedTree = true).getUnclippedBoundsInRoot().right.value
        val fourMinNodes = compose.onAllNodesWithText("4m", useUnmergedTree = true).fetchSemanticsNodes()
        assertEquals(2, fourMinNodes.size)
        val density = compose.activity.resources.displayMetrics.density
        for (node in fourMinNodes) {
            assertEquals(d1Right, node.boundsInRoot.right / density, 1f)
        }
    }
}
