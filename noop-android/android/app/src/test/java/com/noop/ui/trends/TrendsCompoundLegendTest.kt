package com.noop.ui.trends

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.noop.ui.designsystem.GooseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs

/** The compound legend: one scrolling row of full-height chips on the Trends instrument, wrapping rows elsewhere. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h800dp-420dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TrendsCompoundLegendTest {
    @get:Rule val compose = createComposeRule()

    private val ids = (1..8).map { "legend_compound_$it" }

    private fun show(singleRow: Boolean, hidden: () -> Set<String>, onToggle: (String) -> Unit) {
        compose.setContent {
            GooseTheme {
                TrendsCompoundLegend(
                    compounds = ids,
                    singleRow = singleRow,
                    selected = { it !in hidden() },
                    onToggle = onToggle,
                )
            }
        }
        compose.waitForIdle()
    }

    /** Unclipped, in dp: a chip scrolled past the row's edge keeps its true place and size. */
    private fun bounds(id: String) = compose.onNodeWithTag("door3_compound_$id").getUnclippedBoundsInRoot()

    @Test
    fun aSingleRowListsEveryCompoundOnOneLineAndEveryChipStillToggles() {
        var hidden by mutableStateOf(emptySet<String>())
        show(singleRow = true, hidden = { hidden }) { id -> hidden = if (id in hidden) hidden - id else hidden + id }
        val frames = ids.map(::bounds)
        assertEquals("every compound is listed", ids.size, frames.size)
        frames.forEach { frame ->
            assertTrue("one row: every chip starts at the first chip's top, ${frame.top} vs ${frames.first().top}", abs((frame.top - frames.first().top).value) < 0.5f)
            assertTrue("each chip is a full touch target, ${frame.bottom - frame.top}", (frame.bottom - frame.top).value >= 47.9f)
        }
        assertTrue("the row runs past the 360 dp width, so it scrolls", frames.last().right.value > 360f)
        val last = ids.last()
        compose.onNodeWithTag("door3_compound_$last").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(setOf(last), hidden)
        compose.onNodeWithTag("door3_compound_$last").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(emptySet<String>(), hidden)
    }

    @Test
    fun theDefaultStillWrapsOntoAsManyRowsAsItNeeds() {
        show(singleRow = false, hidden = { emptySet() }) {}
        val frames = ids.map(::bounds)
        assertTrue("eight chips wrap at 360 dp", frames.map { it.top.value }.distinct().size > 1)
        assertTrue("no chip leaves the width", frames.all { it.right.value <= 360.5f })
    }
}
