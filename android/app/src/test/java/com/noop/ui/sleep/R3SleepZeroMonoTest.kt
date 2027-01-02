package com.noop.ui.sleep

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import com.noop.ui.designsystem.components.GOOSE_HEADER_TITLE_TAG
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.noop.core.CoreRead
import com.noop.readmodel.MetricId
import com.noop.ui.MetricHistoryRead
import com.noop.ui.MetricPage
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseText
import com.noop.ui.recovery.RecoveryRead
import com.noop.ui.strain.StrainActions
import com.noop.ui.strain.StrainContent
import com.noop.ui.strain.StrainDay
import com.noop.ui.strain.StrainPage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class R3SleepZeroMonoTest {
    init {
        Snapshot.sendApplyNotifications()
    }

    @get:Rule val compose = createComposeRule()

    @Test
    fun sleepRecoveryStrainTrendsHaveZeroMonoUsages() {
        val anchor = LocalDate.of(2026, 11, 28)
        var fontScale by mutableFloatStateOf(1.0f)
        var numericFigure by mutableStateOf("11.1")
        var activeView by mutableStateOf("sleep")

        val longCopy = "Consistent overnight respiratory rate and sleep onset timing across your 14-night baseline."

        compose.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(baseDensity.density, fontScale)) {
                GooseTheme {
                    when (activeView) {
                        "sleep" -> SleepNightPage(
                            page = SleepPage(
                                day = anchor,
                                today = anchor,
                                now = 1_764_320_000L,
                                zone = ZoneOffset.UTC,
                                read = RecoveryRead.Loading,
                                before = RecoveryRead.Loading,
                                board = RecoveryRead.Loading,
                            ),
                            actions = SleepPageActions(),
                        )
                        "strain" -> StrainContent(
                            page = StrainPage(
                                day = anchor,
                                today = anchor,
                                now = 1_764_320_000L,
                                zone = ZoneOffset.UTC,
                                read = RecoveryRead.Done(
                                    StrainDay(
                                        date = anchor,
                                        row = CoreRead.Day(
                                            day = anchor.toString(),
                                            charge = 82.0,
                                            effort = 60.0,
                                            rest = 88.0,
                                            sleepMinutes = 460.0,
                                            deepMinutes = 95.0,
                                            remMinutes = 110.0,
                                            lightMinutes = 255.0,
                                            efficiency = 0.92,
                                            restingHr = 51,
                                            hrv = 72.0,
                                            respRate = 14.1,
                                            spo2 = 98.0,
                                            skinTempDev = 0.0,
                                            steps = 7_400,
                                        ),
                                        summaries = StrainDay.RANGES.associateWith { emptyList() },
                                    ),
                                ),
                            ),
                            actions = StrainActions(),
                        )
                        "trends" -> MetricPage(
                            read = MetricHistoryRead(
                                metric = MetricId.Hrv,
                                title = "HRV",
                                unit = "ms",
                                date = "Nov 28",
                                through = anchor,
                                canAdvance = false,
                                days = 14,
                                ranges = listOf(7, 14, 30),
                                state = MetricHistoryRead.State.Ready,
                                slots = listOf(
                                    MetricHistoryRead.Slot(anchor, "Nov 28", 72.0, "72", "72 ms", longCopy, false),
                                ),
                            ),
                            send = {},
                        )
                        "typography_probe" -> Column(Modifier.width(320.dp)) {
                            Row {
                                GooseText(
                                    text = numericFigure,
                                    role = GooseType.Value,
                                    digits = true,
                                    modifier = Modifier.testTag("tabular_numeric_slot"),
                                )
                                GooseText(
                                    text = "From your strap · Recovery 82%",
                                    role = GooseType.Body,
                                    modifier = Modifier.testTag("adjacent_prose_slot"),
                                )
                            }
                            GooseText("iiiiii", GooseType.Body, Modifier.testTag("prose_narrow"))
                            GooseText("WWWWWW", GooseType.Body, Modifier.testTag("prose_wide"))
                            GooseText(longCopy, GooseType.Body, Modifier.testTag("long_prose_wrap"))
                        }
                    }
                }
            }
        }
        compose.waitForIdle()

        // Positive 1: Sleep, Strain, and Trends/Recovery mount cleanly with non-monospace typography roles and legible wrapping at 1.6x large type.
        assertNotEquals(FontFamily.Monospace, GooseType.Body.fontFamily)
        assertNotEquals(FontFamily.Monospace, GooseType.RowTitle.fontFamily)
        assertNotEquals(FontFamily.Monospace, GooseType.SectionTitle.fontFamily)
        assertNotEquals(FontFamily.Monospace, GooseType.PageTitle.fontFamily)

        compose.runOnIdle { activeView = "strain" }
        compose.waitForIdle()
        // The header and figure each measure alternatives. Only the placed size reaches the screen.
        val placed = SemanticsMatcher("placed") { it.layoutInfo.isPlaced }
        compose.onNode(hasTestTag(GOOSE_HEADER_TITLE_TAG) and hasText("Strain") and placed).assertIsDisplayed()
        compose.onNode(hasContentDescription("12.6 of 21") and placed).assertIsDisplayed()

        compose.runOnIdle {
            activeView = "trends"
            fontScale = 1.6f
        }
        compose.waitForIdle()
        compose.onNodeWithText("HRV").assertIsDisplayed()
        compose.onNode(hasText(longCopy) and hasAnyAncestor(hasTestTag("metric_history_major"))).assertIsDisplayed()

        // Positive 2 & Negative control: tick a digit change ("11.1" -> "88.8") on the tabular numeric slot while keeping prose unchanged.
        // Surrounding prose preserves proportional glyph metrics (wide "WWWWWW" > narrow "iiiiii") and long copy wraps without ellipsis,
        // while tabular digit ticks keep stable numeric placement without shifting adjacent prose.
        compose.runOnIdle {
            fontScale = 1.6f
            numericFigure = "11.1"
            activeView = "typography_probe"
        }
        compose.waitForIdle()

        val narrowWidth = compose.onNodeWithTag("prose_narrow").fetchSemanticsNode().size.width
        val wideWidth = compose.onNodeWithTag("prose_wide").fetchSemanticsNode().size.width
        assertTrue(
            "Prose role must preserve proportional glyph metrics (wide=$wideWidth vs narrow=$narrowWidth), never monospaced",
            wideWidth > (narrowWidth * 3) / 2,
        )

        val longNode = compose.onNodeWithTag("long_prose_wrap").fetchSemanticsNode()
        val layouts = mutableListOf<TextLayoutResult>()
        longNode.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(layouts)
        val longLayout = requireNotNull(layouts.firstOrNull())
        assertTrue("Long prose copy must wrap across multiple lines at 1.6x", longLayout.lineCount >= 2)
        assertFalse("Long prose copy must not ellipsize at 1.6x", longLayout.isLineEllipsized(longLayout.lineCount - 1))

        val proseLeftBefore = compose.onNodeWithTag("adjacent_prose_slot").fetchSemanticsNode().boundsInRoot.left
        val numWidthBefore = compose.onNodeWithTag("tabular_numeric_slot").fetchSemanticsNode().size.width

        compose.runOnIdle { numericFigure = "88.8" }
        compose.waitForIdle()

        val proseLeftAfter = compose.onNodeWithTag("adjacent_prose_slot").fetchSemanticsNode().boundsInRoot.left
        val numWidthAfter = compose.onNodeWithTag("tabular_numeric_slot").fetchSemanticsNode().size.width
        assertEquals("Tabular numeric slot width must stay stable across '11.1' -> '88.8'", numWidthBefore, numWidthAfter)
        assertTrue("Adjacent prose horizontal placement must not jitter on digit tick", abs(proseLeftAfter - proseLeftBefore) <= 1f)
    }
}
