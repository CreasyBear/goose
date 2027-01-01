package com.noop.ui.designsystem

import android.app.Application
import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The marks the composite engine shares with iOS (`CartesianPlotMarksTests.swift`): the stacked-bar reticle, the zero
 * bar, the lane caption ink, the hatch spans and the endpoint ring.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class)
class CartesianPlotMarksTest {
    private val frame = LaneFrame(0, 0f, 100f)
    private val projection = CartesianProjection(0L..2_000L, 0f, 200f)
    private val y = { value: Double -> laneY(value, 0.0..100.0, frame) }

    private fun series(id: String, values: List<Double?>, slot: Color? = null) =
        CompositeLaneSpec.Series(id, Signal.Recovery, values.mapIndexed { i, v -> PlotSpec.Sample(i * 1_000L, v) }, colorOverride = slot)

    private fun stack(vararg series: CompositeLaneSpec.Series) =
        CompositeLaneSpec("exposure", CompositeLaneSpec.Kind.StackedBars, "Exposure", series.toList(), values = 0.0..100.0)

    private fun CompositeLaneSpec.reticlesAt(cursor: Long) =
        CartesianNeedle.reticles(this, series.map { it.samples }, cursor, projection.domain, emptyList())

    @Test
    fun aStackedBarsReticleSitsOnTheTopOfTheStack() {
        val lane = stack(series("a", listOf(10.0, 30.0, 5.0)), series("b", listOf(20.0, 50.0, 0.0)))
        assertEquals(listOf(CartesianNeedle.Reticle(1_000L, 80.0, 1)), lane.reticlesAt(1_000L))
        // Between bars the nearer bar is read.
        assertEquals(listOf(CartesianNeedle.Reticle(1_000L, 80.0, 1)), lane.reticlesAt(1_400L))
        // A zero share does not top the stack: the last positive segment does.
        assertEquals(listOf(CartesianNeedle.Reticle(2_000L, 5.0, 0)), lane.reticlesAt(2_000L))
    }

    @Test
    fun aDayWithEveryShareAtZeroRestsItsReticleOnZero() {
        val lane = stack(series("a", listOf(0.0, 0.0, 0.0)), series("b", listOf(0.0, 0.0, 0.0)))
        assertEquals(listOf(CartesianNeedle.Reticle(1_000L, 0.0, 1)), lane.reticlesAt(1_000L))
    }

    @Test
    fun aStackReticleIsRingedInItsSegmentsPaint() {
        val slot = Color(0xFF2FD69F)
        val lane = stack(series("a", listOf(10.0, 30.0, 5.0)), series("b", listOf(20.0, 50.0, 0.0), slot))
        val reticle = lane.reticlesAt(1_000L).single()
        assertEquals(slot, CartesianNeedle.ringColor(lane, reticle.series, GooseDarkTokens))
    }

    @Test
    fun aLineLaneRingsItsFirstSeriesUnlessAskedToRingEverySeries() {
        val line = CompositeLaneSpec("hr", CompositeLaneSpec.Kind.Line, "HR",
            listOf(series("a", listOf(60.0, 62.0, 64.0)), series("b", listOf(50.0, 52.0, 54.0))), values = 0.0..100.0)
        assertEquals(listOf(CartesianNeedle.Reticle(1_000L, 62.0, 0)), line.reticlesAt(1_000L))
        assertEquals(
            listOf(CartesianNeedle.Reticle(1_000L, 62.0, 0), CartesianNeedle.Reticle(1_000L, 52.0, 1)),
            line.copy(reticleEverySeries = true).reticlesAt(1_000L),
        )
        // Nothing is read inside a gap, and a stage lane is never ringed.
        assertTrue(CartesianNeedle.reticles(line, line.series.map { it.samples }, 1_000L, projection.domain, listOf(500L..1_500L)).isEmpty())
        assertTrue(line.copy(kind = CompositeLaneSpec.Kind.StageBlocks).reticlesAt(1_000L).isEmpty())
    }

    @Test
    fun aZeroBarDrawsNothingAndItsNeighboursKeepTheirWidth() {
        val rects = barRects(
            listOf(series("a", listOf(10.0, 30.0, 5.0)).samples, series("b", listOf(20.0, 0.0, 40.0)).samples),
            barWidth = 48f, stacked = true, x = projection::x, y = y,
        )
        assertEquals(3, rects[0].size)
        assertEquals(2, rects[1].size)
        assertTrue(rects.flatten().all { kotlin.math.abs(it.width - 48f) < 1e-3f })
        // Day 2's segment of `b` stacks on `a`'s 5: from 5 to 45.
        assertEquals(y(45.0), rects[1][1].top, 1e-4f)
        assertEquals(y(5.0), rects[1][1].bottom, 1e-4f)
        // Unstacked bars all stand on zero.
        val plain = barRects(listOf(series("a", listOf(10.0, 30.0)).samples, series("b", listOf(20.0, 50.0)).samples), 48f, false, projection::x, y)
        assertEquals(y(0.0), plain[1][0].bottom, 1e-4f)
    }

    @Test
    fun aLaneCaptionTakesItsOwnInkElseTheLoneSeriesHueElseTheMetaGrey() {
        val lone = CompositeLaneSpec("hr", CompositeLaneSpec.Kind.Line, "HR", listOf(series("a", listOf(1.0))))
        assertEquals(GooseDarkTokens.signal(Signal.Recovery), lone.captionInk(GooseDarkTokens))
        val ink = Color(0xFF5F89EC)
        assertEquals(ink, lone.copy(captionColor = ink).captionInk(GooseDarkTokens))
        val pair = lone.copy(series = listOf(series("a", listOf(1.0)), series("b", listOf(2.0))))
        assertEquals(GooseDarkTokens.coreMeta, pair.captionInk(GooseDarkTokens))
        assertEquals(ink, pair.copy(captionColor = ink).captionInk(GooseDarkTokens))
    }

    @Test
    fun hatchSpansCoverEveryGapAndThePrimarysMissingRunsOnly() {
        val lane = CompositeLaneSpec("hr", CompositeLaneSpec.Kind.Line, "HR",
            listOf(series("a", listOf(1.0, null, 3.0)), series("b", listOf(null, null, null))))
        assertEquals(listOf(0L..2_000L), hatchSpans(lane, projection.domain, emptyList()))
        assertEquals(listOf(0L..2_000L), hatchSpans(lane, projection.domain, listOf(1_500L..1_800L)))
    }

    @Test
    fun anEndpointRingsTheLastFiniteReadingInTheDomainOutsideEveryGap() {
        val line = series("a", listOf(1.0, 2.0, Double.NaN)).copy(endpoint = true)
        assertEquals(1_000L, endpointOf(line, projection.domain, emptyList())?.epochMs)
        assertEquals(0L, endpointOf(line, projection.domain, listOf(500L..1_500L))?.epochMs)
        assertNull(endpointOf(line.copy(endpoint = false), projection.domain, emptyList()))
    }
}
