package com.noop.ui.designsystem

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.TimeZone

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h857dp")
class GooseCore14PlotInteractionAndSpecTest {

    init {
        Snapshot.sendApplyNotifications()
    }

    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private var measurer: TextMeasurer? = null
    private var density: Density = Density(1f)

    private fun show(content: @Composable () -> Unit) {
        compose.setContent {
            GooseTheme {
                measurer = rememberTextMeasurer()
                density = LocalDensity.current
                content()
            }
        }
        compose.waitForIdle()
    }

    private fun sampleLinearSpec(
        id: String = "linear",
        spoken: String = "Linear plot",
        height: Int = 180,
    ): PlotSpec = PlotSpec(
        mode = PlotSpec.Mode.Line,
        domain = 0L..10_000_000L,
        lanes = listOf(
            PlotSpec.Lane(
                id = "l1",
                signal = Signal.Recovery,
                samples = (0..10).map { i -> PlotSpec.Sample(i * 1_000_000L, 0.2 + (i % 5) * 0.15) },
            ),
        ),
        spoken = spoken,
        id = id,
        height = height.dp,
        axisLabels = false,
    )

    private fun sampleCircularSpec(
        id: String = "circular",
        spoken: String = "Circular plot",
        height: Int = 240,
    ): PlotSpec = PlotSpec(
        mode = PlotSpec.Mode.Circular24h,
        domain = 0L..86_400_000L,
        lanes = listOf(
            PlotSpec.Lane(
                id = "sleep",
                signal = Signal.Sleep,
                samples = listOf(
                    PlotSpec.Sample(0L, 1.0),
                    PlotSpec.Sample(28_800_000L, 1.0),
                ),
            ),
        ),
        spoken = spoken,
        id = id,
        height = height.dp,
        dialConfig = PlotSpec.CircularDialConfig(
            ticks = 96,
            majorEvery = 4,
            ambientGlowSignal = Signal.Recovery,
            ambientGlowAlpha = 0.20f,
            clockLabel = "24H",
        ),
    )

    @Test
    fun verticalDragOnLinearPlotInsideLazyColumnScrollsWithoutTheft() {
        val linearEvents = mutableListOf<Event>()
        lateinit var listState: LazyListState

        show {
            listState = rememberLazyListState()
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxWidth().height(380.dp).testTag("scroll-list-linear"),
            ) {
                item(key = "linear") {
                    GoosePlot(sampleLinearSpec(), {}) { linearEvents.add(it) }
                }
                items(12, key = { "footer-$it" }) { idx ->
                    Box(Modifier.fillMaxWidth().height(64.dp)) {
                        Text("Footer $idx")
                    }
                }
            }
        }

        compose.onNodeWithContentDescription("Linear plot").performTouchInput {
            down(center)
            moveBy(Offset(0f, -260f))
            up()
        }
        compose.waitForIdle()
        assertTrue(
            "Expected LazyColumn to scroll on vertical drag over linear GoosePlot",
            listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 0,
        )
        assertEquals(emptyList<Event>(), linearEvents)
    }

    @Test
    fun verticalDragOnCircularPlotInsideLazyColumnScrollsWithoutTheft() {
        val circularEvents = mutableListOf<Event>()
        lateinit var listState: LazyListState

        show {
            listState = rememberLazyListState()
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxWidth().height(380.dp).testTag("scroll-list-circular"),
            ) {
                item(key = "circular") {
                    GoosePlot(sampleCircularSpec(), {}) { circularEvents.add(it) }
                }
                items(12, key = { "footer-$it" }) { idx ->
                    Box(Modifier.fillMaxWidth().height(64.dp)) {
                        Text("Footer $idx")
                    }
                }
            }
        }

        compose.onNodeWithContentDescription("Circular plot").performTouchInput {
            down(Offset(center.x, height * 0.85f))
            moveBy(Offset(0f, -260f))
            up()
        }
        compose.waitForIdle()
        assertTrue(
            "Expected LazyColumn to scroll on vertical drag over circular GoosePlot",
            listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 0,
        )
        assertEquals(emptyList<Event>(), circularEvents)
    }

    @Test
    fun horizontalDragUpdatesSharedPlotSyncCursorWithoutRecomposition() {
        val eventsA = mutableListOf<Event>()
        val eventsB = mutableListOf<Event>()
        lateinit var syncCursor: PlotSyncCursor
        var parentCompositions = 0

        show {
            parentCompositions++
            syncCursor = rememberPlotSyncCursor()
            Column(Modifier.fillMaxWidth()) {
                GoosePlot(sampleLinearSpec(id = "plot-a", spoken = "Plot A"), {}, syncCursor = syncCursor) {
                    eventsA.add(it)
                }
                GoosePlot(sampleLinearSpec(id = "plot-b", spoken = "Plot B"), {}, syncCursor = syncCursor) {
                    eventsB.add(it)
                }
            }
        }
        val initialCompositions = parentCompositions

        compose.onNodeWithContentDescription("Plot A").performTouchInput {
            down(Offset(width * 0.25f, center.y))
            moveTo(Offset(width * 0.75f, center.y))
        }
        compose.waitForIdle()

        val activeEpoch = syncCursor.cursorEpochMs
        assertNotNull("Expected shared PlotSyncCursor to be updated during scrub", activeEpoch)
        assertEquals(7_500_000L, activeEpoch!!, 250_000L)
        assertEquals("Parent screen must not recompose during 60/120 Hz scrub", initialCompositions, parentCompositions)
        assertTrue(eventsA.any { it.command is Event.Command.Scrub })
        assertTrue(eventsB.isEmpty())

        compose.onNodeWithContentDescription("Plot A").performTouchInput { up() }
        compose.waitForIdle()
        assertNull("Expected shared PlotSyncCursor to clear on pointer release", syncCursor.cursorEpochMs)
    }

    @Test
    fun circularPortholeTapHitsTwinWithoutScrubbingAndOuterRingScrubs() {
        var twinTaps = 0
        val events = mutableListOf<Event>()

        show {
            GoosePlot(
                model = sampleCircularSpec(),
                twin = {
                    Box(
                        Modifier
                            .size(64.dp)
                            .testTag("twin-porthole")
                            .clickable { twinTaps++ },
                    ) { Text("Honk") }
                },
            ) { events.add(it) }
        }

        // (c) Tap inside inner porthole hits twin without firing scrub
        compose.onNodeWithTag("twin-porthole").performClick()
        compose.waitForIdle()
        assertEquals(1, twinTaps)
        assertEquals(emptyList<Event>(), events)

        // Outer ring tangential scrub triggers scrub without hitting twin
        compose.onNodeWithContentDescription("Circular plot").performTouchInput {
            down(Offset(center.x, height * 0.10f))
            moveTo(Offset(center.x + width * 0.22f, height * 0.20f))
            up()
        }
        compose.waitForIdle()
        assertEquals(1, twinTaps)
        assertTrue(events.any { (it.command as? Event.Command.Scrub)?.epochMs != null })
        assertEquals(Event("circular", Event.Command.Scrub(null)), events.last())
    }

    @Test
    fun extensionsMarkersBandsAxisFormatsAndDegenerateBoundsRenderCleanly() {
        val origin = 1_700_000_000_000L
        val spec = PlotSpec(
            mode = PlotSpec.Mode.Line,
            domain = origin..(origin + 12L * 3_600_000L),
            lanes = listOf(
                PlotSpec.Lane(
                    id = "pk",
                    signal = Signal.Caffeine,
                    samples = listOf(
                        PlotSpec.Sample(origin, 0.2),
                        PlotSpec.Sample(origin + 3_600_000L, Double.NaN),
                        PlotSpec.Sample(origin + 7_200_000L, 0.8),
                        PlotSpec.Sample(origin + 43_200_000L, 0.3),
                    ),
                ),
            ),
            gaps = listOf((origin + 14_400_000L)..(origin + 18_000_000L)),
            markers = listOf(
                PlotSpec.VerticalMarker(origin + 1_800_000L, label = "0h", signal = Signal.Neutral, dashed = true, pillAtTop = false),
                PlotSpec.VerticalMarker(origin + 28_800_000L, label = "Bedtime Cutoff", signal = Signal.Sleep, dashed = true, pillAtTop = true),
            ),
            bands = listOf(
                PlotSpec.EnvelopeBand(
                    points = listOf(
                        PlotSpec.BandPoint(origin, 0.1, 0.4),
                        PlotSpec.BandPoint(origin + 7_200_000L, 0.3, 0.7),
                        PlotSpec.BandPoint(origin + 21_600_000L, 0.2, 0.6),
                        PlotSpec.BandPoint(origin + 43_200_000L, 0.1, 0.5),
                    ),
                    signal = Signal.Recovery,
                    alpha = 0.18f,
                ),
            ),
            axisFormat = PlotSpec.AxisFormat.RelativeHours(origin),
            spoken = "Extended plot",
        )

        var modeIndex by mutableIntStateOf(0)
        val formats = listOf(
            PlotSpec.AxisFormat.RelativeHours(origin),
            PlotSpec.AxisFormat.MinutesSeconds,
            PlotSpec.AxisFormat.CalendarDays,
            PlotSpec.AxisFormat.Clock24h,
        )

        show {
            Column {
                GoosePlot(spec.copy(axisFormat = formats[modeIndex]), {}) {}
                // Tiny / degenerate bounds: 0x0 and 1x1 with NaNs and empty domain
                Box(Modifier.requiredSize(0.dp)) {
                    GoosePlot(spec.copy(height = 0.dp, axisLabels = false), {}) {}
                }
                Box(Modifier.requiredSize(1.dp)) {
                    GoosePlot(spec.copy(height = 1.dp, axisLabels = false), {}) {}
                }
                Box(Modifier.requiredSize(1.dp)) {
                    GoosePlot(sampleCircularSpec(height = 1).copy(domain = 10L..0L, axisLabels = false), {}) {}
                }
            }
        }

        // The axis labels are drawn by the composite ruler under the lane: they are laid out, not composed as text.
        assertTrue("+6h" in rulerLabels(spec.copy(axisFormat = formats[0])))

        compose.runOnIdle { modeIndex = 1 }
        compose.waitForIdle()
        assertTrue("0:00" in rulerLabels(spec.copy(axisFormat = formats[1])))

        compose.runOnIdle { modeIndex = 2 }
        compose.waitForIdle()

        compose.runOnIdle { modeIndex = 3 }
        compose.waitForIdle()
    }

    /**
     * The labels GoosePlot's ruler draws for [spec]: the scene the composed plot draws, built with the composition's own
     * text measurer and density, in the zone the translation gave the plot, at a 1000 px plot.
     */
    private fun rulerLabels(spec: PlotSpec): Set<String> {
        val composite = spec.toCompositePlotSpec(preparePlot(spec, 1000))
        assertTrue("an axis-labelled plot keeps its ruler", composite.showsRuler)
        val layout = layoutComposite(composite, 1000f, density.density)
        return density.compositeScene(composite, layout, GooseDarkTokens, measurer!!).rulerLabels.keys
    }

    @Test
    fun linearPlotSlowPressFollowedByVerticalDragScrollsLazyColumnWithoutScrubbing() {
        val listState = LazyListState()
        val linearEvents = mutableListOf<Event>()
        show {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxWidth().height(420.dp),
            ) {
                item(key = "linear-hero") {
                    GoosePlot(sampleLinearSpec(id = "linear-hold", spoken = "Hold linear plot", height = 220), {}) {
                        linearEvents.add(it)
                    }
                }
                items(14, key = { "row-$it" }) { idx ->
                    Box(Modifier.fillMaxWidth().height(64.dp)) {
                        Text("Footer $idx")
                    }
                }
            }
        }

        // Wait >= 250ms before dragging vertically (past the removed 180ms horizontal lock timer).
        compose.onNodeWithContentDescription("Hold linear plot").performTouchInput {
            down(Offset(center.x, height * 0.8f))
            advanceEventTime(260L)
            moveBy(Offset(0f, -260f))
            up()
        }
        compose.waitForIdle()

        assertTrue(
            "Expected LazyColumn to scroll vertically even after >=250ms press on linear GoosePlot",
            listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 0,
        )
        assertEquals(emptyList<Event>(), linearEvents)
    }

    @Test
    fun clock24hAxisFormatsInDeviceLocalTimezoneNotUtc() {
        val perth = ZoneId.of("Australia/Perth")
        val previousTz = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone(perth))
        try {
            // 2026-05-01 00:00..24:00 in Perth (UTC+8) = 2026-04-30 16:00..16:00Z.
            // Midpoint in Perth is 12:00 (whereas in UTC it would be 04:00).
            val originMs = ZonedDateTime.of(2026, 5, 1, 0, 0, 0, 0, perth).toInstant().toEpochMilli()
            val domain = originMs..(originMs + 86_400_000L)
            val spec = PlotSpec(
                mode = PlotSpec.Mode.Line,
                domain = domain,
                lanes = listOf(
                    PlotSpec.Lane(
                        id = "hr",
                        signal = Signal.Recovery,
                        samples = listOf(
                            PlotSpec.Sample(originMs, 58.0),
                            PlotSpec.Sample(originMs + 43_200_000L, 74.0),
                            PlotSpec.Sample(originMs + 86_400_000L, 62.0),
                        ),
                    ),
                ),
                axisFormat = PlotSpec.AxisFormat.Clock24h,
                axisLabels = true,
                spoken = "Perth Clock24h plot",
                id = "perth_clock24h",
            )
            show {
                GoosePlot(spec, {}) {}
            }
            assertEquals(perth, spec.toCompositePlotSpec(preparePlot(spec, 1000)).zone)
            val labels = rulerLabels(spec)
            assertTrue("12:00" in labels)
            assertTrue("04:00" !in labels)
            assertTrue("May 1" in labels)
        } finally {
            TimeZone.setDefault(previousTz)
        }
    }

    private fun assertEquals(expected: Long, actual: Long, tolerance: Long) {
        assertTrue(
            "Expected $actual to be within $tolerance of $expected",
            kotlin.math.abs(actual - expected) <= tolerance,
        )
    }
}
