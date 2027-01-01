package com.noop.ui.designsystem

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.SystemClock
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.foundation.Canvas as ComposeCanvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.toArgb
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.res.imageResource
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import com.noop.R
import com.noop.ui.twin.buildOrthonormalBasisColorMatrix
import com.noop.biohack.twin.GooseTwinAtlasLut
import com.noop.biohack.twin.TwinBaseAnim
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Random
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w412dp-h915dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GooseCore14PrimitivesTest {
    @org.junit.Test
    fun pillRulerFlanksAreSymmetricAndOmitOutOfRangeTicks() {
        val model = ScaleSpec(ScaleSpec.Mode.PillRuler, ScaleSpec.Axis.Horizontal, 0, 500, 320, 100,
            id = "dose", label = "Dose", quantum = .25)
        // Raw points for 80 mg with a 25 mg step.
        val center = 320L
        assertEquals(120L, model.rulerLabelAt(center, -2))
        assertEquals(null, model.rulerLabelAt(center, 2))
        assertEquals(520L, model.copy(max = 600).rulerLabelAt(center, 2))
        assertEquals(null, model.rulerLabelAt(0, -2))
        assertEquals(200L, model.rulerLabelAt(0, 2))
    }

    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var root: View

    private fun scene(reduced: Boolean = true, content: Slot) {
        compose.runOnUiThread { WindowCompat.setDecorFitsSystemWindows(compose.activity.window, false) }
        compose.setContent {
            root = LocalView.current
            GooseTheme(reducedMotion = reduced) {
                Box(Modifier.fillMaxSize().background(GooseTheme.colors.surfaceCanvas)) { content() }
            }
        }
    }

    private fun pixels(): Bitmap = compose.runOnIdle {
        assertEquals(1236, root.width)
        assertEquals(2745, root.height)
        Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888).apply { root.draw(Canvas(this)) }
    }

    private fun export(name: String) {
        val dir = System.getenv("GOOSE_CORE14_STORYBOOK_DIR")?.let(::File) ?: return
        check(dir.isDirectory || dir.mkdirs())
        val bitmap = pixels()
        try {
            File(dir, "$name.png").outputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun materialStorybookExercisesControlsAndThemes() {
        val events = mutableListOf<Event>()
        scene { MaterialPlate(events::add) }
        compose.onNodeWithContentDescription("9 hours 56 minutes").assertIsDisplayed()
        compose.onNodeWithContentDescription("Capture").assertWidthIsEqualTo(48.dp).assertHeightIsEqualTo(48.dp)
        compose.onNodeWithText("Remove strap").assertIsDisplayed()
        compose.onNodeWithText("Log meal").assertIsDisplayed().performClick()
        compose.onNodeWithText("Barcode").performClick()
        assertEquals(listOf(Event("log", Event.Command.Activate), Event("barcode", Event.Command.Select("barcode"))), events)
        export("android-c14-k01-surface-type-orb-pill")
    }

    @Test
    fun inputStorybookUpdatesSwitchAndFieldAndShowsFourScales() {
        val events = mutableListOf<Event>()
        scene { InputPlate(events::add) }
        export("android-c14-k02-row-field-scales")
        compose.onNodeWithContentDescription("Haptics").assertIsOn().performClick().assertIsOff()
        compose.onNodeWithText("Volume is required").assertIsDisplayed()
        compose.onNodeWithContentDescription("Amount").assertIsDisplayed().performTextReplacement("125")
        compose.onNodeWithContentDescription("Dose amount 65 mg").assertIsDisplayed()
        compose.onNodeWithContentDescription("Apply").assertIsEnabled()
        compose.onNodeWithContentDescription("Sleep quality 93 %").assertIsDisplayed()
        compose.onNodeWithContentDescription("HRV shift 2.0 ms above baseline").assertIsDisplayed()
        assertTrue(Event("haptics", Event.Command.Select("off")) in events)
        assertTrue(Event("amount", Event.Command.Edit("125")) in events)
    }

    @Test
    fun signalStorybookReservesHeroAndKeepsDockAndStatesReachable() {
        var heroHeight = 0
        scene { SignalPlate { heroHeight = it } }
        assertTrue("Hero measured ${heroHeight / 3f} dp", heroHeight >= 460 * 3)
        compose.onNode(hasText("Today") and isSelected()).assertIsDisplayed()
        compose.onNodeWithText("Retry").assertIsDisplayed()
        val calibration = compose.onNodeWithText("Calibration · Night 2 of 4").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val dock = compose.onNodeWithTag("storybook-dock", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertTrue("Calibration stays above the floating dock", calibration.bottom < dock.top)
        val trace = compose.onNodeWithContentDescription("Signal sparkline").fetchSemanticsNode().boundsInRoot
        val image = pixels()
        try {
            val white = GooseDarkTokens.contentPrimary.toArgb()
            assertTrue("The continuous signal trace has no unpainted columns", (trace.left.toInt() + 8 until trace.right.toInt() - 8).all { x ->
                (trace.top.toInt() until trace.bottom.toInt()).any { y -> image.getPixel(x, y) == white }
            })
        } finally {
            image.recycle()
        }
        compose.onNodeWithContentDescription("Signal level 86 percent").assertIsDisplayed()
        export("android-c14-k03-meter-plot-bar-state")
    }

    @Test
    fun sheetKeepsFooterNodeAndPositionWhileHidingInactivePane() {
        var keys by mutableStateOf(listOf("dose"))
        lateinit var whenMounted: Any
        val events = mutableListOf<Event>()
        scene {
            DosePlate(keys, send = { event ->
                events.add(event)
                when (val command = event.command) {
                    is Event.Command.Push -> keys = keys + command.key
                    Event.Command.Pop -> keys = keys.dropLast(1)
                    else -> Unit
                }
            }, footerMount = { whenMounted = it })
        }
        val footer = compose.onNodeWithTag("dose-footer", useUnmergedTree = true)
        val before = footer.fetchSemanticsNode()
        val initialMount = whenMounted
        compose.onNodeWithText("More options").performClick()
        compose.onNodeWithText("Inventory").assertIsDisplayed()
        compose.onNodeWithText("More options").assertDoesNotExist()
        val after = footer.fetchSemanticsNode()
        assertEquals(before.id, after.id)
        assertEquals(before.boundsInRoot.top, after.boundsInRoot.top, .01f)
        assertSame(initialMount, whenMounted)
        assertEquals(Event("options", Event.Command.Push("options")), events.single())
        val bitmap = pixels()
        val sheetTop = (bitmap.height * .12f).toInt()
        try {
            assertNotEquals("The outgoing rim must be visible above the incoming card",
                bitmap.getPixel(bitmap.width / 2 - 40, sheetTop - 48),
                bitmap.getPixel(bitmap.width / 2 - 40, sheetTop - 15))
        } finally { bitmap.recycle() }
        export("android-c14-k04-dose-peeking-deck")
        compose.onNodeWithContentDescription("Back").performClick()
        assertEquals(before.id, footer.fetchSemanticsNode().id)
        assertSame(initialMount, whenMounted)
    }

    @Test
    fun radialStorybookBlocksUnresolvedAndStaleDst() {
        val events = mutableListOf<Event>()
        var choice by mutableStateOf<String?>(null)
        var missing by mutableStateOf(false)
        scene { RadialPlate(choice, missing) { event ->
            events.add(event)
            when (val command = event.command) {
                is Event.Command.Select -> when (event.id) {
                    "picker" -> choice = command.optionId
                    "missing", "repeated" -> missing = command.optionId == "missing"
                }
                else -> Unit
            }
        } }
        compose.onNodeWithContentDescription("Apply").assertIsNotEnabled()
        export("android-c14-k05-radial-and-widgets")
        compose.onNodeWithText("First UTC−04").performClick()
        compose.onNodeWithContentDescription("Apply").assertIsEnabled().performClick()
        assertTrue(Event("picker", Event.Command.Commit("time")) in events)
        compose.onNodeWithText("Missing hour").performClick()
        compose.onNodeWithContentDescription("Apply").assertIsNotEnabled()
        compose.onNodeWithText("03:00 UTC−04").performClick()
        compose.onNodeWithContentDescription("Apply").assertIsEnabled()
    }

    @Test
    fun surfaceScopeFlattensChildrenAndSheetStartsANewPerimeter() {
        val scopes = mutableListOf<Boolean>()
        var show by mutableStateOf(false)
        scene {
            GooseSurface(Tier.Slab, Wash.None, false) {
                Box(Modifier.fillMaxSize().padding(40.dp)) {
                    val inside = LocalInsideGooseSurface.current
                    SideEffect { scopes.add(inside) }
                    GooseSurface(Tier.Elevated, Wash.Hero(Signal.Warning), false) {
                        Box(Modifier.size(80.dp).testTag("nested"))
                    }
                }
                if (show) {
                    GooseSheet(SheetSpec(SheetSpec.Kind.Drawer, "s", listOf("x"), false, 0.dp, true), {
                        val independent = LocalInsideGooseSurface.current
                        SideEffect { scopes.add(independent) }
                        GooseSurface(Tier.Instrument, Wash.None, false) {
                            Box(Modifier.size(30.dp))
                        }
                    }, {}, send = {})
                }
            }
        }
        compose.onNodeWithTag("nested").assertIsDisplayed()
        val image = pixels()
        try {
            assertEquals("Nested surface inherits the parent fill", image.getPixel(135, 135), image.getPixel(366, 135))
        } finally { image.recycle() }
        assertEquals(listOf(true), scopes)
        compose.runOnIdle { show = true }
        compose.waitForIdle()
        assertTrue("Independent sheet starts a fresh scope", false in scopes)
    }

    @Test
    fun numeralHonorsStyleScaleAndCommaDescentAndOledExtinguishesWash() {
        var type by mutableStateOf(GooseNumeralStyle.DOT_MATRIX)
        var fontScale by mutableFloatStateOf(1f)
        var oled by mutableStateOf(false)
        compose.runOnUiThread { WindowCompat.setDecorFitsSystemWindows(compose.activity.window, false) }
        compose.setContent {
            root = LocalView.current
            CompositionLocalProvider(LocalDensity provides Density(3f, fontScale)) {
                GooseTheme(pureOled = oled, highContrast = true, reducedMotion = true) {
                    Box(Modifier.fillMaxSize().background(GooseTheme.colors.surfaceCanvas)) {
                        GooseSurface(Tier.Slab, Wash.Hero(Signal.Warning), cornerMark = false) {
                            Box(Modifier.fillMaxWidth().height(96.dp).padding(12.dp)) {
                                ProvideGooseNumeralStyle(type) { GooseNumeral("8,241", "steps", GooseType.Focal(44), "8241 steps") }
                            }
                        }
                    }
                }
            }
        }
        val reading = compose.onNodeWithContentDescription("8241 steps")
        reading.assert(SemanticsMatcher.expectValue(GooseRenderedNumeralStyleKey, GooseNumeralStyle.DOT_MATRIX))
        val dots = coreMatrix("8,241", 70f)!!
        assertEquals(listOf(5, 6, 7), dots.dots.filter { it.charIndex == 1 }.map { it.row })
        assertEquals(7.2f, 2 * dots.dotRadiusPx, .001f)
        assertNull(coreMatrix("—", 70f))
        val standard = pixels()
        val readingBounds = reading.fetchSemanticsNode().boundsInRoot
        val matrix = requireNotNull(coreMatrix("8,241", 44f * 3f * .72f))
        // The one unit style beside a number: UnitMedium (Inter 500 16) in secondary ink.
        val unitInk = com.noop.ui.designsystem.resolveGooseTokens(highContrast = true).contentSecondary.toArgb()
        val unitStart = (readingBounds.left + matrix.widthPx + 18).toInt()
        val baseline = readingBounds.top + matrix.pitchPx * 6.5f + matrix.dotRadiusPx
        val unitBottom = (readingBounds.top.toInt() until readingBounds.bottom.toInt()).last { y ->
            (unitStart until readingBounds.right.toInt()).any { x -> standard.getPixel(x, y) == unitInk }
        }
        // Inter's `p` descends 418/2048 em: 9.8 px at 16 sp and density 3, so the last full-ink row is at most 11 px down.
        assertTrue("Unit ink reaches the numeral baseline, allowing for lowercase descent", unitBottom in (baseline.toInt() - 3)..(baseline.toInt() + 12))
        compose.runOnIdle { type = GooseNumeralStyle.TABULAR; oled = true }
        reading.assert(SemanticsMatcher.expectValue(GooseRenderedNumeralStyleKey, GooseNumeralStyle.TABULAR))
        val black = pixels()
        try {
            assertEquals(android.graphics.Color.BLACK, black.getPixel(600, 850))
            assertNotEquals(standard.getPixel(1140, 40), black.getPixel(1140, 40))
            assertEquals(black.getPixel(1140, 40), black.getPixel(1140, 240))
        } finally { standard.recycle(); black.recycle() }
        compose.runOnIdle { type = GooseNumeralStyle.DOT_MATRIX; fontScale = 1.3f }
        reading.assert(SemanticsMatcher.expectValue(GooseRenderedNumeralStyleKey, GooseNumeralStyle.TABULAR))
    }

    @Test
    fun widgetRedactsBeforeBindingAndBitmapProduction() {
        val public = sampleWidget("Sensitive compound", WidgetSpec.Rendering.FullColor)
        val snapshot = public.snapshot!!
        assertEquals(snapshot, public.bind().snapshot)
        assertEquals(listOf("detail"), public.bind().intentIds)
        val raster = renderGooseWidgetBitmap(public, 160f, 100f, Density(3f))!!
        assertEquals(480, raster.width)
        assertEquals(300, raster.height)
        assertEquals(480, raster.density)
        raster.recycle()
        val accented = public.copy(rendering = WidgetSpec.Rendering.Accented)
        val foreground = renderGooseWidgetBitmap(accented, 160f, 100f, Density(3f), WidgetSpec.BitmapLayer.Foreground)!!
        val accent = renderGooseWidgetBitmap(accented, 160f, 100f, Density(3f), WidgetSpec.BitmapLayer.Accent)!!
        try {
            assertFalse(foreground.sameAs(accent))
            assertEquals(0, foreground.getPixel(7, 114))
            assertEquals(0, accent.getPixel(7, 28))
        } finally { foreground.recycle(); accent.recycle() }
        listOf(public.copy(locked = true), public.copy(hideCompounds = true), public.copy(family = WidgetSpec.Family.Gallery)).forEach {
            assertNull(it.bind().snapshot)
            assertTrue(it.bind().intentIds.isEmpty())
            assertNull(renderGooseWidgetBitmap(it, 160f, 100f, Density(3f)))
        }
    }

    @Test
    fun motionClampsProgressAndDebouncesOnlyChangedQuantum() {
        assertEquals(0f, GooseMotion.resolve(Level.L1, false, -4f).progress)
        assertEquals(1f, GooseMotion.resolve(Level.L1, false, 4f).progress)
        assertEquals(0.62f, GooseMotion.resolve(Level.L2, false, 1f).scrim)
        assertEquals(.955f, GooseMotion.resolve(Level.L2_5, false, 1f).scale, .0001f)
        assertEquals(10f, GooseMotion.resolve(Level.L2_5, false, 1f).visiblePeekDp)
        assertEquals(0, GooseMotion.resolve(Level.L2, true, .1f).durationMs)
        assertTrue(GooseMotion.resolve(Level.L2, true, .1f).complete)
        assertFalse(GooseMotion.detent(4, 5, 54, true))
        assertTrue(GooseMotion.detent(4, 5, 55, true))
        assertFalse(GooseMotion.detent(4, 4, 600, true))
        assertFalse(GooseMotion.detent(4, 5, 600, false))
    }

    @Test
    fun brightWashIsBoundedByTheTitleContrastFloor() {
        val colors = GooseDarkTokens
        val fill = colors.surfaceInstrument
        val wash = colors.contentPrimary
        val worst = wash.copy(alpha = .22f).compositeOver(fill)
        assertTrue(contrastRatio(colors.coreTitleTail, worst) < 4.5f)
        val safe = safeWashOpacity(fill, wash, .22f, colors)
        assertTrue(safe in 0f.. .22f)
        assertTrue(contrastRatio(colors.coreTitleTail, wash.copy(alpha = safe).compositeOver(fill)) >= 4.5f)
        assertEquals(.14f, safeWashOpacity(colors.surfaceSlab, colors.signalSleep, .14f, colors), .0001f)
    }

    @Test
    fun segmentedThumbTravelsBetweenNativeHitRegions() {
        var selected by mutableStateOf("alpha")
        scene(reduced = false) {
            Box(Modifier.padding(16.dp)) {
                GoosePill(PillSpec(PillSpec.Kind.Segmented,
                    listOf(action("alpha", "Alpha"), action("beta", "Beta")), selected)) {
                    selected = (it.command as Event.Command.Select).optionId
                }
            }
        }
        val a = compose.onNodeWithText("Alpha")
        val b = compose.onNodeWithText("Beta")
        val from = a.fetchSemanticsNode().boundsInRoot
        val to = b.fetchSemanticsNode().boundsInRoot
        val y = (from.top + 12).toInt()
        val startX = from.center.x.toInt()
        val endX = to.center.x.toInt()
        val middleX = (startX + endX) / 2
        val start = pixels()
        val selectedFill = start.getPixel(startX, y)
        assertNotEquals(selectedFill, start.getPixel(endX, y))
        start.recycle()
        compose.mainClock.autoAdvance = false
        try {
            b.performClick()
            var passedMiddle = false
            repeat(20) {
                compose.mainClock.advanceTimeByFrame()
                val image = pixels()
                try {
                    if (image.getPixel(middleX, y) == selectedFill) passedMiddle = true
                } finally { image.recycle() }
            }
            assertTrue("The elevated thumb crossed the center of the track", passedMiddle)
        } finally { compose.mainClock.autoAdvance = true }
        b.assertIsSelected()
        val end = pixels()
        try {
            assertEquals(selectedFill, end.getPixel(endX, y))
            assertNotEquals(selectedFill, end.getPixel(startX, y))
        } finally { end.recycle() }
    }

    @Test
    fun scaleQuantizesClampsAndResolvesOnlyTheCurrentContext() {
        val ruler = sampleRuler()
        assertEquals(56, scaleAdjust(ruler, 52, 1))
        assertEquals(53, scaleAdjust(ruler.copy(fine = true), 52, 1))
        assertEquals(ruler.max, scaleAdjust(ruler, ruler.max, 1))
        assertEquals(ruler.min + 3, scaleAdjust(ruler.copy(cyclic = true), ruler.max, 1))
        val dial = sampleRadial(true, "first")
        assertNull(dial.resolvedInstant())
        val repeated = sampleRadial(false, "first")
        assertNotNull(repeated.resolvedInstant())
        assertNull(repeated.copy(contextKey = "new-day").resolvedInstant())
        assertNull(repeated.copy(value = repeated.value + 1).resolvedInstant())
    }

    @Test
    fun sheetCommitTracksValidityPreviewCollapsesAndUndoIsConsumedOnce() {
        val events = mutableListOf<Event>()
        var valid by mutableStateOf(false)
        var keyboard by mutableStateOf(0.dp)
        var kind by mutableStateOf(SheetSpec.Kind.Drawer)
        var deadline by mutableLongStateOf(0L)
        var previewHeight = 0
        scene {
            GooseSheet(
                SheetSpec(kind, "session", listOf("main"), true, keyboard, valid,
                    receiptId = "receipt", expiryMs = deadline),
                pane = {},
                footer = {
                    GoosePill(PillSpec(PillSpec.Kind.Primary, listOf(action("commit", "Commit")),
                        command = Event.Command.Commit("session")), send = events::add)
                },
                preview = { Box(Modifier.fillMaxSize().onGloballyPositioned { previewHeight = it.size.height }) },
                send = events::add,
            )
        }
        compose.onNodeWithText("Commit").assertIsNotEnabled()
        assertEquals(112 * 3, previewHeight)
        compose.runOnIdle { valid = true; keyboard = 200.dp }
        compose.onNodeWithText("Commit").assertIsEnabled().performClick()
        assertEquals(32 * 3, previewHeight)
        assertEquals(listOf(Event("commit", Event.Command.Commit("session"))), events)
        compose.runOnIdle { kind = SheetSpec.Kind.Undo; deadline = SystemClock.elapsedRealtime() - 1L }
        compose.onNodeWithText("Undo").assertDoesNotExist()
        compose.runOnIdle { deadline = SystemClock.elapsedRealtime() + 5_000L }
        compose.onNodeWithText("Undo").assertIsDisplayed().performClick()
        compose.onNodeWithText("Undo").assertDoesNotExist()
        assertEquals(Event("session", Event.Command.Undo("receipt")), events.last())
        assertEquals(2, events.size)
    }

    @Test
    fun plotModesAndVernierDispatchOnTheirNativeEntryPoints() {
        val events = mutableListOf<Event>()
        var value by mutableLongStateOf(75)
        scene {
            GooseScreen(ScreenMode.Utility, top = {}, hero = { CoreText("Hidden hero") }, body = {
                PlotSpec.Mode.entries.forEach { mode ->
                    GoosePlot(sampleTrace(60).copy(mode = mode, spoken = mode.name, id = mode.name, axisLabels = false), {}, send = events::add)
                }
                GooseScale(ScaleSpec(ScaleSpec.Mode.VernierBar, ScaleSpec.Axis.Horizontal, 0, 100, value, 1,
                    unit = "%", id = "balance", label = "Balance")) {
                    value = (it.command as Event.Command.Adjust).quantum
                    events.add(it)
                }
            }, dock = {})
        }
        compose.onNodeWithText("Hidden hero").assertDoesNotExist()
        PlotSpec.Mode.entries.forEach { mode -> compose.onNodeWithContentDescription(mode.name).assertIsDisplayed() }
        compose.onNodeWithContentDescription("Line").performTouchInput {
            down(Offset(width * .25f, center.y))
            moveTo(Offset(width * .75f, center.y))
            up()
        }
        assertEquals(Event("Line", Event.Command.Scrub(10_800_000L)), events.first())
        assertEquals(Event("Line", Event.Command.Scrub(null)), events.last())
        compose.onNodeWithContentDescription("Balance 75 %").performSemanticsAction(SemanticsActions.SetProgress) { set ->
            assertTrue(set(.4f))
        }
        assertEquals(Event("balance", Event.Command.Adjust(40)), events.last())
        compose.onNodeWithContentDescription("Balance 40 %").assertIsDisplayed().performTouchInput { click(Offset(width * .75f, center.y)) }
        assertTrue(value in 75L..80L)
    }

    @Test
    fun everyRendererSurvivesTinyBoundsLargeTypeAndDegenerateData() {
        val series = listOf(
            emptyList(), listOf(.5), listOf(Double.NaN), List(10_000) { (it % 17) / 16.0 },
        )
        var case by mutableIntStateOf(0)
        val sizes = listOf(0.dp, 1.dp, 8.dp)
        scene {
            val edge = sizes[case / series.size]
            val values = series[case % series.size]
            val action = Action("matrix", "Test action")
            val lane = PlotSpec.Lane("signal", Signal.Recovery, values.mapIndexed { i, value -> PlotSpec.Sample(i.toLong(), value) })
            val plot = PlotSpec(PlotSpec.Mode.Line, 0L..maxOf(0L, values.lastIndex.toLong()), listOf(lane),
                spoken = "Chart", height = edge)
            val renderers: List<Slot> = listOf(
                { GooseSurface(Tier.Slab, Wash.Hero(Signal.Sleep), true) {} },
                { GooseNumeral("8,241", "steps", Core14Type.Focal(46), "8241 steps") },
                { GooseOrb(OrbSpec(OrbSpec.Kind.State, "ON", action, active = true), send = ignoreEvent) },
                { GoosePill(PillSpec(PillSpec.Kind.Segmented, listOf(action, Action("other", "Other"))), send = ignoreEvent) },
                { GooseRow(RowSpec(RowSpec.Mode.Standard, "Test", accessory = RowSpec.Accessory.Switch(false, action)), {}, {}, send = ignoreEvent) },
                { GooseField(FieldSpec("field", FieldSpec.Kind.Numeric, "", "Amount", "mg"), ignoreEvent) },
                { ScaleSpec.Mode.entries.forEach { mode ->
                    GooseScale(ScaleSpec(mode, ScaleSpec.Axis.Horizontal, 0, 16, 4, 4,
                        id = mode.name, label = mode.name, visualHeight = edge), send = ignoreEvent)
                } },
                { MeterSpec.Mode.entries.forEach { mode ->
                    GooseMeter(MeterSpec(mode, values, 0.0..1.0, Signal.Recovery, mode.name, height = edge))
                } },
                { PlotSpec.Mode.entries.forEach { mode -> GoosePlot(plot.copy(mode = mode), {}, send = ignoreEvent) } },
                { GooseBar(BarMode.Top(action), Core14Type.Title("Sleep", "quality"), {}, {}, send = ignoreEvent) },
                { GooseScreen(ScreenMode.Instrument, {}, {}, {}, {}) },
                { GooseSheet(SheetSpec(SheetSpec.Kind.Drawer, "matrix", listOf("a", "b", "c"), false, edge, true),
                    { GooseNumeral("01:30", null, Core14Type.Focal(32), "Time") }, {}, send = ignoreEvent) },
                { GooseState(StateSpec(StateSpec.Kind.Loading, "Loading"), ignoreEvent) },
            )
            val deviceDensity = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(deviceDensity.density, 2f)) {
                Column {
                    renderers.forEach { renderer -> Box(Modifier.requiredSize(edge)) { renderer() } }
                }
            }
        }
        repeat(sizes.size * series.size) { index ->
            compose.runOnIdle { case = index }
            compose.waitForIdle()
            pixels().recycle()
        }
    }

    @Config(qualifiers = "w360dp-h800dp-xxhdpi")
    @Test
    fun dockKeepsFourWideDoorsAndCaptureOnlyOnEligibleRoots() {
        val doors = BarMode.Destination.entries.map { BarMode.Door(it, action(it.name.lowercase(), it.name)) }
        var selected by mutableStateOf("today")
        var showCapture by mutableStateOf(true)
        scene {
            GooseBar(
                BarMode.Dock(doors, selected, if (showCapture) action("capture", "Capture") else null),
                null,
                {},
                {},
            ) {
                selected = (it.command as Event.Command.Select).optionId
            }
        }
        doors.forEach { door ->
            val bounds = compose.onNodeWithText(door.action.label).getUnclippedBoundsInRoot()
            assertTrue("Dock door ${door.action.id} has only ${bounds.right - bounds.left}", bounds.right - bounds.left >= 68.dp)
        }
        compose.onNodeWithContentDescription("Capture").assertIsDisplayed()
        doors.forEach { door ->
            compose.onNodeWithText(door.action.label).performClick()
            compose.onNodeWithContentDescription("Capture").assertIsDisplayed()
        }
        compose.runOnIdle { showCapture = false }
        compose.onNodeWithContentDescription("Capture").assertDoesNotExist()
    }

    @Test
    fun rowMicroTracksAndDisclosureToggleAndMissingRendersDash() {
        scene {
            Column(Modifier.fillMaxWidth()) {
                GooseRow(
                    RowSpec(
                        mode = RowSpec.Mode.Standard,
                        title = "Missing share",
                        accent = SeriesTint(Signal.Recovery, compoundSlot = 1),
                        microTrack = RowSpec.MicroTrack.Proportion(null, SeriesTint(Signal.Recovery, compoundSlot = 1), RowSpec.ProportionStyle.Led),
                    ),
                    leading = {},
                    trailing = {},
                    send = ignoreEvent,
                )
                GooseRow(
                    RowSpec(
                        mode = RowSpec.Mode.Standard,
                        title = "HRV delta",
                        microTrack = RowSpec.MicroTrack.Delta(4.0, -10.0..10.0, 0.0, SeriesTint(Signal.Strain)),
                    ),
                    leading = {},
                    trailing = {},
                    send = ignoreEvent,
                )
                GooseRow(
                    RowSpec(
                        mode = RowSpec.Mode.Standard,
                        title = "Overlap span",
                        microTrack = RowSpec.MicroTrack.WindowSpan(0.25, 0.75, 0.5, SeriesTint(Signal.Caffeine)),
                        disclosureDetail = "Method: Holm-Bonferroni corrected over 14 paired nights.",
                    ),
                    leading = {},
                    trailing = {},
                    send = ignoreEvent,
                )
                GooseRow(
                    RowSpec(
                        mode = RowSpec.Mode.Compact,
                        title = "Spark trend",
                        accent = SeriesTint(Signal.Sleep),
                        microTrack = RowSpec.MicroTrack.Spark(listOf(1.0, 3.0, 2.0), 1, SeriesTint(Signal.Sleep)),
                    ),
                    leading = {},
                    trailing = {},
                    send = ignoreEvent,
                )
            }
        }
        compose.onNodeWithText("—").assertIsDisplayed()
        compose.onNodeWithText("+4", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithContentDescription("HRV delta 4").assertIsDisplayed()
        val detail = "Method: Holm-Bonferroni corrected over 14 paired nights."
        compose.onNodeWithText(detail).assertDoesNotExist()
        compose.onNode(
            hasText("Overlap span") and SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Collapsed"),
        ).assertIsDisplayed().performClick()
        compose.onNodeWithText(detail).assertIsDisplayed()
        compose.onNode(
            hasText("Overlap span") and SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Expanded"),
        ).assertIsDisplayed()
    }

    @Test
    fun stateSpecCalibrationRendersSegmentedLedsAndArmsAndOmitsWhenMet() {
        var isMet by mutableStateOf(false)
        scene {
            GooseState(
                StateSpec(
                    kind = StateSpec.Kind.Empty,
                    message = "Interferometer",
                    calibration = CalibrationProgressSpec(
                        current = 3,
                        required = 14,
                        isMet = isMet,
                        arms = CalibrationArmsSpec(withCount = 3, withoutCount = 5),
                        labelKind = CalibrationLabelKind.InterferometerNights,
                    ),
                    emptyHint = "Need paired nights",
                ),
                ignoreEvent,
            )
        }
        compose.onNodeWithText("3 / 14 nights").assertIsDisplayed()
        compose.onNodeWithText("With").assertIsDisplayed()
        compose.onNodeWithText("Without").assertIsDisplayed()
        compose.onNodeWithText("3/14").assertIsDisplayed()
        compose.onNodeWithText("5/14").assertIsDisplayed()
        compose.onNodeWithText("Need paired nights").assertIsDisplayed()
        compose.runOnIdle { isMet = true }
        compose.waitForIdle()
        compose.onNodeWithText("3 / 14 nights").assertDoesNotExist()
    }

    @Test
    fun plotFocusRawSamplesScatterAndPhaseBandsRenderAndOrderReadout() {
        val focusedEnvelope = PlotSpec.EnvelopeBand(
            points = listOf(PlotSpec.BandPoint(0L, 0.2, 0.6), PlotSpec.BandPoint(1000L, 0.4, 0.8)),
            signal = Signal.Caffeine,
            alpha = 0.18f,
        )
        val plot = PlotSpec(
            mode = PlotSpec.Mode.Line,
            domain = 0L..1000L,
            lanes = listOf(
                PlotSpec.Lane(
                    id = "peer",
                    signal = Signal.Strain,
                    samples = listOf(PlotSpec.Sample(0L, 0.2), PlotSpec.Sample(1000L, 0.3)),
                    seriesId = "peer",
                    compoundSlot = 0,
                ),
                PlotSpec.Lane(
                    id = "focused",
                    signal = Signal.Caffeine,
                    samples = listOf(PlotSpec.Sample(0L, 0.4), PlotSpec.Sample(1000L, 0.7)),
                    rawSamples = listOf(PlotSpec.Sample(500L, 0.55)),
                    seriesId = "focused",
                    envelope = focusedEnvelope,
                    compoundSlot = 2,
                ),
            ),
            cursor = 500L,
            spoken = "Focused overlay",
            axisFormat = PlotSpec.AxisFormat.Exposure("mg", 0.01),
            focusedSeriesId = "focused",
            phaseBands = listOf(
                PlotSpec.PhaseBand(0L..500L, "On", isCycleOff = false),
                PlotSpec.PhaseBand(500L..1000L, "Off", isCycleOff = true),
            ),
            height = 120.dp,
        )
        val scatter = PlotSpec(
            mode = PlotSpec.Mode.Scatter,
            domain = 0L..1000L,
            lanes = listOf(
                PlotSpec.Lane(
                    id = "scatter",
                    signal = Signal.Recovery,
                    samples = listOf(PlotSpec.Sample(250L, 0.6)),
                    seriesId = "scatter",
                ),
            ),
            spoken = "Dose scatter",
            axisFormat = PlotSpec.AxisFormat.Exposure("mg", 0.1),
            height = 100.dp,
        )
        scene {
            Column(Modifier.fillMaxWidth()) {
                GoosePlot(plot, {}, send = ignoreEvent)
                GoosePlot(scatter, {}, send = ignoreEvent)
            }
        }
        compose.onNodeWithContentDescription("Focused overlay").assertIsDisplayed()
        compose.onNodeWithContentDescription("Dose scatter").assertIsDisplayed()
    }

    @Test
    fun plotClipsUtcPreservesExtremaAndBreaksOffWristGap() {
        val samples = listOf(0L, 1000L, 3000L, 5000L, 7000L, 9000L).map { PlotSpec.Sample(it, it / 10000.0, "strap", "ms") }
        val lane = PlotSpec.Lane("rr", Signal.Recovery, samples.reversed())
        val model = PlotSpec(PlotSpec.Mode.Line, 500L..8000L, listOf(lane), gaps = listOf(2800L..5550L), spoken = "Intervals")
        val prepared = preparePlot(model, 50)
        val trace = prepared.lanes.single()
        assertEquals(500, trace.first().epochMs)
        assertEquals(8000, trace.last().epochMs)
        assertTrue(prepared.inGap(3000))
        assertFalse(prepared.inGap(5600))
        assertTrue(trace.filter { it.epochMs in 2800..5550 }.all { it.value == null })
        assertFalse(preparePlot(model.copy(gaps = listOf(2800L..5300L)), 50).inGap(3000))
        val spike = List(600) { PlotSpec.Sample(it.toLong(), if (it == 339) 1.0 else 0.2) }
        val reduced = preparePlot(model.copy(domain = 0L..599L, gaps = emptyList(), lanes = listOf(lane.copy(samples = spike))), 30).lanes.single()
        assertTrue(reduced.size <= 120)
        assertTrue(spike[339] in reduced)
    }

    @Test
    fun plotPreparationScalesFrom500To4000AtMostNineFold() {
        val samples = List(4000) { PlotSpec.Sample(it.toLong() * 500, sin(it / 13.0)) }.shuffled(Random(14))
        fun model(count: Int) = PlotSpec(
            PlotSpec.Mode.Line, 0L..1_999_500L,
            listOf(PlotSpec.Lane("rr", Signal.Recovery, samples.take(count))), spoken = "Intervals",
        )
        val small = model(500)
        val large = model(4000)
        // The Android compile stubs omit the management module. Robolectric runs on the host JVM.
        val threadType = Class.forName("java.lang.management.ThreadMXBean")
        val factory = Class.forName("java.lang.management.ManagementFactory")
        val thread = factory.getMethod("getThreadMXBean").invoke(null)
        val supportsTiming = threadType.getMethod("isCurrentThreadCpuTimeSupported").invoke(thread) as Boolean
        assertTrue("The host JVM supports isolated thread CPU timing", supportsTiming)
        val enabled = threadType.getMethod("isThreadCpuTimeEnabled").invoke(thread) as Boolean
        if (!enabled) threadType.getMethod("setThreadCpuTimeEnabled", Boolean::class.javaPrimitiveType).invoke(thread, true)
        val timer = threadType.getMethod("getCurrentThreadCpuTime")
        fun cpuTime() = timer.invoke(thread) as Long
        var sink = 0
        fun run(spec: PlotSpec, count: Int): Long {
            val start = cpuTime()
            repeat(count) { sink += preparePlot(spec, 96).lanes.single().size }
            return cpuTime() - start
        }
        // Warm each code path by invocation count as well as by time. Both need to reach
        // optimized JVM code, even when the large batch's per-point work is substantially faster.
        fun warm(spec: PlotSpec): Int {
            var elapsed = 0L
            var lastBatch = 0L
            var batches = 0
            while (elapsed < 120_000_000L || batches < 12) {
                lastBatch = run(spec, 256)
                elapsed += lastBatch
                batches++
            }
            return (6_000_000.0 * 256 / lastBatch.coerceAtLeast(1L)).roundToInt().coerceIn(128, 4096)
        }
        val smallCount = warm(small)
        val largeCount = warm(large)
        fun average(spec: PlotSpec, count: Int) = run(spec, count).toDouble() / count
        val ratios = List(11) { index ->
            if (index % 2 == 0) {
                val baseline = average(small, smallCount)
                average(large, largeCount) / baseline
            } else {
                val candidate = average(large, largeCount)
                candidate / average(small, smallCount)
            }
        }
        val ratio = ratios.sorted()[5]
        assertTrue("Measured CPU times yield a finite ratio", ratio.isFinite() && ratio > 0.0)
        println("Core-14 plot preparation 500 → 4000: ${"%.3f".format(java.util.Locale.ROOT, ratio)}×")
        assertTrue(sink > 0)
        assertTrue("500 → 4000 ratio ${ratio}× exceeds 9×", ratio <= 9)
    }
}

private val ignoreEvent: Send = {}
private fun action(id: String, label: String, enabled: Boolean = true) = Action(id, label, enabled)

/** Rows under one interior rule, so a lone row never draws one: the live [GooseRow]. */
@Composable
private fun RowGroup(models: List<RowSpec>, leading: @Composable (RowSpec) -> Unit = {}, trailing: @Composable (RowSpec) -> Unit = {}, send: Send) {
    Column {
        models.forEachIndexed { index, model ->
            if (index > 0) androidx.compose.foundation.layout.Spacer(Modifier.fillMaxWidth().height(0.5.dp).padding(horizontal = GooseSpacing.PageEdge))
            GooseRow(model, { leading(model) }, { trailing(model) }, send = send)
        }
    }
}

@Composable
private fun Story(title: String, tail: String, compact: Boolean = false, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp).padding(top = 18.dp, bottom = if (compact) 12.dp else 18.dp),
        verticalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 8.dp)) {
        GooseBar(BarMode.Top(), GooseType.Title(title, tail), {}, {}, send = ignoreEvent)
        content()
    }
}

@Composable
private fun Card(
    wash: Wash = Wash.None,
    cornerMark: Boolean = false,
    compact: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    GooseSurface(Tier.Slab, wash, cornerMark) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = if (compact) 8.dp else 12.dp),
            verticalArrangement = Arrangement.spacedBy(if (compact) 5.dp else 7.dp), content = content)
    }
}

@Composable
private fun StoryTitle(lead: String, tail: String, size: Int = 18) {
    GooseNumeral("", null, GooseType.Title(lead, tail, size), listOf(lead, tail).filter(String::isNotBlank).joinToString(" "))
}

@Composable
private fun MaterialPlate(send: Send) {
    Story("Material", "& type") {
        val colors = GooseTheme.colors
        Card(Wash.Active(Signal.Recovery), compact = true) {
            StoryTitle("Surface", "levels", 21)
            Tier.entries.forEach { tier ->
                val color = if (tier == Tier.Instrument) colors.coreField else colors.ground(tier)
                val notation = java.lang.String.format(java.util.Locale.ROOT, "#%06X", color.toArgb() and 0xFFFFFF)
                Row(Modifier.fillMaxWidth().height(25.dp)
                    .background(color, RoundedCornerShape(8.dp)).padding(horizontal = 11.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween) {
                    CoreText(tier.name, size = 13)
                    CoreText(notation, size = 12, color = colors.coreMeta)
                }
            }
        }
        Card(Wash.Active(Signal.Sleep), cornerMark = true, compact = true) {
            StoryTitle("Sleep", "quality", 21)
            GooseNumeral("09:56", null, GooseType.Focal(58), "9 hours 56 minutes")
            GooseMeter(MeterSpec(MeterSpec.Mode.Wave, wave, 0.0..1.0, Signal.Sleep, "Sleep movement", height = 24.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                GooseNumeral("8,241", "steps", GooseType.Focal(29), "8241 steps")
                CoreText("↑ 1,052", size = 13)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                CoreText("Samples · 10:33", size = 12, color = colors.coreMeta)
                CoreText("24,801", size = 12, color = colors.coreMeta, mono = true)
            }
        }
        Card(Wash.Active(Signal.Recovery)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                listOf("<" to "Back", "×" to "Close", "✓" to "Confirm", "−" to "Less", "+" to "Add", "•••" to "More").forEachIndexed { i, (glyph, label) ->
                    GooseOrb(OrbSpec(if (i == 0) OrbSpec.Kind.Navigation else OrbSpec.Kind.Action, glyph, action("orb-$i", label)), send = send)
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                listOf("ON", "OFF", "LIVE").forEach {
                    GooseOrb(OrbSpec(OrbSpec.Kind.State, it, action(it.lowercase(), it, false), active = it != "OFF"), send = send)
                }
                GooseOrb(OrbSpec(OrbSpec.Kind.Capture, "+", action("capture", "Capture")), send = send)
            }
        }
        Card {
            GoosePill(PillSpec(PillSpec.Kind.Segmented, listOf("Search", "Barcode", "OCR", "Macros", "Coach").map { action(it.lowercase(), it) }, "search"), send = send)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                GoosePill(PillSpec(PillSpec.Kind.Chip, listOf(action("caffeine", "Caffeine")), dot = Signal.Caffeine), send = send)
                GoosePill(PillSpec(PillSpec.Kind.Glass, listOf(action("options", "More options"))), send = send)
            }
            GoosePill(PillSpec(PillSpec.Kind.Primary, listOf(action("log", "Log meal"))), send = send)
            GoosePill(PillSpec(PillSpec.Kind.Destructive, listOf(action("remove", "Remove strap"))), send = send)
        }
    }
}

private fun sampleRuler() = ScaleSpec(
    ScaleSpec.Mode.PillRuler, ScaleSpec.Axis.Horizontal, 0, 160, 52, 4, unit = "mg",
    id = "dose", label = "Dose amount", quantum = 1.25,
)

private fun sampleRadial(missing: Boolean, selected: String?, at: Long = if (missing) 150L else 90L): ScaleSpec {
    val day = if (missing) LocalDate.of(2026, 3, 8) else LocalDate.of(2026, 11, 1)
    val rules = ZoneId.of("America/New_York").rules
    val local = day.atStartOfDay().plusMinutes(at)
    val offsets = rules.getValidOffsets(local)
    val zone = "America/New_York"
    val context = "$day·$zone"
    val clock = DateTimeFormatter.ofPattern("HH:mm")
    val choices = when (offsets.size) {
        0 -> rules.getTransition(local)?.let { transition ->
            val before = transition.dateTimeBefore.minusMinutes(1)
            val after = transition.dateTimeAfter
            listOf(
                ScaleSpec.Choice(action("before", "${clock.format(before)} UTC−05"),
                    before.toInstant(transition.offsetBefore).toEpochMilli(), context, at),
                ScaleSpec.Choice(action("after", "${clock.format(after)} UTC−04"),
                    after.toInstant(transition.offsetAfter).toEpochMilli(), context, at),
            )
        }.orEmpty()
        2 -> listOf(
            ScaleSpec.Choice(action("first", "First UTC−04"), local.toInstant(offsets[0]).toEpochMilli(), context, at),
            ScaleSpec.Choice(action("second", "Second UTC−05"), local.toInstant(offsets[1]).toEpochMilli(), context, at),
        )
        else -> emptyList()
    }
    return ScaleSpec(ScaleSpec.Mode.RadialDial, ScaleSpec.Axis.Horizontal, 0, 1439, at, 1, unit = "Minutes",
        choices = choices, selectedChoiceId = selected, contextKey = context, sessionId = "time", id = "picker",
        instantMs = offsets.singleOrNull()?.let { local.toInstant(it).toEpochMilli() },
        label = "Local time", display = clock.format(local))
}

private fun ScaleSpec.applyStoryEvent(event: Event): ScaleSpec = when (val command = event.command) {
    is Event.Command.Adjust -> copy(value = command.quantum)
    is Event.Command.Select -> copy(fine = command.optionId == "fine")
    else -> this
}

private fun ScaleSpec.storyQuantity(): String = java.text.NumberFormat.getNumberInstance().format(value * quantum)

@Composable
private fun InputPlate(send: Send) {
    var checked by remember { mutableStateOf(true) }
    var amount by remember { mutableStateOf("65") }
    var ruler by remember { mutableStateOf(sampleRuler()) }
    Story("Input", "& scale", compact = true) {
        GooseSurface(Tier.Slab, Wash.None, false) {
            RowGroup(listOf(
                RowSpec(RowSpec.Mode.Standard, "Morning alarm", "Weekdays", "07:30",
                    accessory = RowSpec.Accessory.Badge(OrbSpec(OrbSpec.Kind.State, "ON", action("alarm", "Alarm", false), true))),
                RowSpec(RowSpec.Mode.Standard, "Haptics", accessory = RowSpec.Accessory.Switch(checked, action("haptics", "Haptics"))),
                RowSpec(RowSpec.Mode.Compact, "Transport", accessory = RowSpec.Accessory.Value("BLE")),
                RowSpec(RowSpec.Mode.StatColumns, columns = listOf(RowSpec.Stat("Recent", "84 ms"), RowSpec.Stat("Median", "79 ms"), RowSpec.Stat("Shift", "+5 ms"))),
            )) {
                checked = (it.command as Event.Command.Select).optionId == "on"
                send(it)
            }
        }
        Card(compact = true) {
            Row(horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                Box(Modifier.weight(1f)) {
                    GooseField(FieldSpec("amount", FieldSpec.Kind.Numeric, amount, "Amount", "mg")) {
                        amount = (it.command as Event.Command.Edit).text
                        send(it)
                    }
                }
                Box(Modifier.weight(1f)) {
                    GooseField(FieldSpec("volume", FieldSpec.Kind.Numeric, "", "Volume", "mL", "Volume is required"), send)
                }
            }
        }
        Card(Wash.Active(Signal.Caffeine), compact = true) {
            GooseScale(ruler) { event ->
                ruler = ruler.applyStoryEvent(event)
                send(event)
            }
        }
        Card(Wash.Active(Signal.Sleep), compact = true) {
            GooseScale(sampleRadial(false, "first").copy(choices = emptyList(), requiresChoice = false, instantMs = 1L,
                visualHeight = 105.dp), send = send)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(9.dp)) {
            Box(Modifier.weight(1f)) {
                Card(Wash.Active(Signal.Recovery), compact = true) {
                    StoryTitle("Sleep", "quality", 15)
                    GooseScale(ScaleSpec(ScaleSpec.Mode.VernierBar, ScaleSpec.Axis.Vertical, 0, 100, 93, 1,
                        unit = "%", id = "sleep", label = "Sleep quality", visualHeight = 69.dp), send = send)
                }
            }
            Box(Modifier.weight(1f)) {
                Card(Wash.Active(Signal.Strain), compact = true) {
                    StoryTitle("HRV", "shift", 15)
                    Box(Modifier.heightIn(min = 69.dp)) {
                        GooseScale(ScaleSpec(ScaleSpec.Mode.DeltaSpectrum, ScaleSpec.Axis.Horizontal, -3, 3, 2, 1,
                            unit = "ms", display = "2.0", spoken = "HRV shift 2.0 ms above baseline", id = "hrv", label = "HRV shift"), send = send)
                    }
                }
            }
        }
    }
}

private val wave = List(69) { i ->
    (.08 + kotlin.math.abs(sin(i * .21 + sin(i * .53))) * (.15 + .75 * kotlin.math.abs(sin(i * .43)))).coerceAtMost(1.0)
}

private fun sampleTrace(height: Int, pk: Boolean = false): PlotSpec {
    val step = 360_000L
    val points = List(121) {
        val t = it / 120.0
        PlotSpec.Sample(it * step, if (pk) (1 - exp(-24 * (t + .006))) * exp(-2.1 * t) else .67 + sin(it * .31) * .08 + sin(it * 1.2) * .041)
    }
    val secondary = List(121) {
        val t = it / 120.0
        PlotSpec.Sample(it * step, if (pk) .52 * exp(-2.5 * t) else .22 + sin(it * .29 + 1) * .10 + sin(it * 1.2) * .032)
    }
    return PlotSpec(
        PlotSpec.Mode.Line, 0L..43_200_000L,
        listOf(PlotSpec.Lane("primary", if (pk) Signal.Caffeine else Signal.Recovery, points, endpoint = pk),
            PlotSpec.Lane("compare", if (pk) Signal.Neutral else Signal.Sleep, secondary, dashed = pk)),
        quartiles = if (pk) null else .56.. .80,
        gaps = if (pk) emptyList() else listOf(19_800_000L..23_400_000L),
        cursor = 29_160_000L, spoken = if (pk) "Sample caffeine and baseline traces" else "Dual trace with personal range and off-wrist gap",
        height = height.dp,
    )
}

private fun sampleClock() = PlotSpec(
    PlotSpec.Mode.Circular24h, 0L..86_400_000L,
    listOf(
        PlotSpec.Lane("today", Signal.Recovery, listOf(
            PlotSpec.Sample(0, 1.0), PlotSpec.Sample(43_200_000, 1.0), PlotSpec.Sample(48_600_000, null),
            PlotSpec.Sample(54_000_000, 1.0), PlotSpec.Sample(86_400_000, 1.0),
        )),
        PlotSpec.Lane("sleep", Signal.Sleep, listOf(100L, 230L).map { PlotSpec.Sample(it * 100_000, 1.0) }),
    ),
    spoken = "24-hour clock", height = 198.dp, cursor = (10 * 60 + 33) * 60_000L,
    eventEpochMs = listOf(59_400_000, 64_800_000),
)

@Composable
private fun SampleTwin() {
    val atlas = ImageBitmap.imageResource(R.drawable.goose_twin_atlas)
    val colors = GooseTheme.colors
    val palette = remember(colors) {
        ColorFilter.colorMatrix(buildOrthonormalBasisColorMatrix(colors.surfaceInstrument, colors.contentPrimary, colors.signalPkCaffeine))
    }
    val lut = GooseTwinAtlasLut
    val frame = lut.animUvRect(TwinBaseAnim.IDLE_PERCH, 0)
    ComposeCanvas(Modifier.size(60.dp)) {
        val width = size.width.toInt()
        drawImage(
            atlas,
            srcOffset = IntOffset(lut.uvX(frame), lut.uvY(frame)),
            srcSize = IntSize(lut.uvWidth(frame), lut.uvHeight(frame)),
            dstSize = IntSize(width, width),
            filterQuality = FilterQuality.None,
            colorFilter = palette,
        )
    }
}

@Composable
private fun SignalPlate(height: (Int) -> Unit) {
    var selected by remember { mutableStateOf("line") }
    val base = sampleTrace(56)
    val plot = when (selected) {
        "pk" -> sampleTrace(56, pk = true)
        "stage" -> base.copy(mode = PlotSpec.Mode.Stage, lanes = base.lanes.take(1).map { lane ->
            lane.copy(samples = lane.samples.mapIndexed { index, sample -> sample.copy(value = ((index / 12) % 4) / 4.0) })
        })
        "bars" -> base.copy(mode = PlotSpec.Mode.StackedBars, lanes = base.lanes.map { lane ->
            lane.copy(samples = lane.samples.filterIndexed { index, _ -> index % 8 == 0 })
        })
        "dist" -> base.copy(mode = PlotSpec.Mode.Distribution, lanes = base.lanes.take(1).map { lane ->
            lane.copy(samples = lane.samples.filterIndexed { index, _ -> index % 5 == 0 })
        })
        else -> base
    }
    GooseScreen(ScreenMode.Instrument, top = {
        Box(Modifier.padding(top = 18.dp)) {
            GooseBar(BarMode.Top(action("back", "Back")), GooseType.Title("Signal", "& structure", 25), {}, {
                GooseOrb(OrbSpec(OrbSpec.Kind.Action, "•••", action("more", "More")), send = ignoreEvent)
            }, send = ignoreEvent)
        }
    }, hero = {
        Column(Modifier.fillMaxWidth().heightIn(min = 460.dp).onGloballyPositioned { height(it.size.height) },
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Card(Wash.Active(Signal.Strain), cornerMark = true, compact = true) {
                StoryTitle("Circadian", "dial")
                GoosePlot(sampleClock(), {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        SampleTwin()
                        GooseNumeral("10:33", null, GooseType.Focal(28), "10:33")
                    }
                }, send = ignoreEvent)
            }
            Card(Wash.Active(Signal.Recovery), compact = true) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    StoryTitle("Signal", "level")
                    GooseNumeral("86", "%", GooseType.Focal(28), "86 percent")
                }
                GooseMeter(MeterSpec(MeterSpec.Mode.Led, listOf(.86), 0.0..1.0, Signal.Recovery, "Signal level 86 percent", height = 7.dp))
                GooseMeter(MeterSpec(MeterSpec.Mode.Track, listOf(.75), 0.0..1.0, Signal.Sleep, "Track 75 percent", height = 5.dp))
                GooseMeter(MeterSpec(MeterSpec.Mode.Wave, wave, 0.0..1.0, Signal.Strain, "Wave sample", height = 17.dp))
                GooseMeter(MeterSpec(MeterSpec.Mode.Spark, listOf(.28, .28, .51, .26, .26, .86, .10, .58, .33, .67, .33, .33), 0.0..1.0,
                    Signal.Neutral, "Signal sparkline", height = 18.dp))
            }
            Card(compact = true) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    StoryTitle("R-R", "intervals")
                    CoreText("Personal IQR", size = 12, color = GooseTheme.colors.coreMeta)
                }
                GoosePill(PillSpec(PillSpec.Kind.Segmented,
                    listOf("Line", "PK", "Stage", "Bars", "Dist").map { action(it.lowercase(), it) }, selected)) {
                    selected = (it.command as Event.Command.Select).optionId
                }
                GoosePlot(plot, {}, send = ignoreEvent)
            }
        }
    }, body = {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            GooseState(StateSpec(StateSpec.Kind.Empty, "No entries", action("add", "Add")), ignoreEvent)
            GooseState(StateSpec(StateSpec.Kind.ErrorRetry, "Sync failed", action("retry", "Retry")), ignoreEvent)
            GooseState(StateSpec(StateSpec.Kind.Loading, "Loading"), ignoreEvent)
            GooseState(StateSpec(StateSpec.Kind.StatusBanner, "Calibration · Night 2 of 4", status = StateSpec.Status.Calibration), ignoreEvent)
        }
    }, dock = {
        val doors = BarMode.Destination.entries.map { BarMode.Door(it, action(it.name.lowercase(), it.name)) }
        Box(Modifier.testTag("storybook-dock")) {
            GooseBar(BarMode.Dock(doors, "today", action("capture", "Capture")), null, {}, {}, send = ignoreEvent)
        }
    })
}

@Composable
private fun DosePlate(keys: List<String>, send: Send, footerMount: (Any) -> Unit) {
    var ruler by remember { mutableStateOf(sampleRuler()) }
    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        GooseBar(BarMode.Top(), GooseType.Title("Today"), {}, {
            GoosePill(PillSpec(PillSpec.Kind.Chip, listOf(action("strap", "Strap · 86%")), dot = Signal.Recovery), send = ignoreEvent)
        }, send = ignoreEvent)
        Card(Wash.Hero(Signal.Recovery)) {
            Spacer(Modifier.height(86.dp))
        }
    }
    GooseSheet(SheetSpec(
        SheetSpec.Kind.Drawer, "dose", keys, dirty = true, keyboardInset = 0.dp, canCommit = true,
        titles = mapOf("dose" to GooseType.Title("Quick", "dose"), "options" to GooseType.Title("More", "options", 25)),
    ), pane = { key ->
        Card(Wash.Active(Signal.Caffeine)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Row(horizontalArrangement = Arrangement.spacedBy(7.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(7.dp).background(GooseTheme.colors.signalPkCaffeine, RoundedCornerShape(4.dp)))
                    StoryTitle("Caffeine", "Oral", 17)
                }
                GoosePill(PillSpec(PillSpec.Kind.Glass, listOf(action("compare", "Compare baseline").copy(selected = true))), send = send)
            }
            GooseNumeral(ruler.storyQuantity(), "mg", GooseType.Focal(51), "${ruler.storyQuantity()} milligrams")
            GoosePlot(sampleTrace(125, pk = true), {}, send = send)
        }
        GooseScale(ruler) { event ->
            ruler = ruler.applyStoryEvent(event)
            send(event)
        }
        if (key == "dose") {
            GoosePill(PillSpec(PillSpec.Kind.Glass, listOf(action("options", "More options")), command = Event.Command.Push("options")), send = send)
        } else {
            GooseSurface(Tier.Instrument, Wash.None, false) {
                RowGroup(
                    listOf(RowSpec(RowSpec.Mode.Standard, "Inventory", "Concentration & stock"),
                        RowSpec(RowSpec.Mode.Standard, "Taken", "01:30 · Local time")),
                    trailing = {
                        val label = if (it.title == "Inventory") "Supply & Vial" else "Time"
                        GoosePill(PillSpec(PillSpec.Kind.Glass, listOf(action(label.lowercase(), label)),
                            icon = PillSpec.Icon.Clock.takeIf { label == "Time" }), send = send)
                    }, send = send,
                )
            }
            GooseField(FieldSpec("note", FieldSpec.Kind.Text, "", "Note (optional)"), send)
        }
    }, footer = {
        val identity = remember { Any() }
        SideEffect { footerMount(identity) }
        Row(Modifier.fillMaxWidth().testTag("dose-footer"), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                CoreText("Caffeine", size = 13, color = GooseTheme.colors.coreMeta)
                CoreText("${ruler.storyQuantity()} mg · 01:30", size = 15)
            }
            Box(Modifier.weight(.78f)) {
                GoosePill(PillSpec(PillSpec.Kind.Primary, listOf(action("dose-log", "Log")), command = Event.Command.Commit("dose")), send = send)
            }
        }
    }, send = send)
}

private fun sampleWidget(title: String, rendering: WidgetSpec.Rendering) = WidgetSpec(
    WidgetSpec.Family.Medium,
    WidgetSpec.Snapshot(title, "8,241", "steps", "8241 steps · $title", Signal.Recovery,
        meter = MeterSpec(MeterSpec.Mode.Wave, wave, 0.0..1.0, Signal.Recovery, "Activity", height = 22.dp)),
    rendering, locked = false, hideCompounds = false, GooseNumeralStyle.DOT_MATRIX, listOf("detail"),
)

@Composable
private fun RadialPlate(choice: String?, missing: Boolean, send: Send) {
    var minute by remember(missing) { mutableLongStateOf(if (missing) 150L else 90L) }
    var edited by remember(missing) { mutableStateOf(false) }
    var updatedChoice by remember(missing) { mutableStateOf<String?>(null) }
    Story("Time", "picker") {
        GoosePill(PillSpec(PillSpec.Kind.Segmented,
            listOf(action("repeated", "Repeated hour"), action("missing", "Missing hour")),
            if (missing) "missing" else "repeated"), send = send)
        Card(Wash.Active(Signal.Sleep)) {
            StoryTitle(if (missing) "8" else "1", if (missing) "March" else "November", 21)
            CoreText("New York · 2026 · Sample clock change", size = 13, color = GooseTheme.colors.coreMeta)
            CoreText(if (missing) "02:00–02:59 does not occur. Select a valid time." else "01:00–01:59 occurs twice. Select an offset.",
                size = 13, color = GooseTheme.colors.coreMeta)
        }
        Card(Wash.Active(Signal.Sleep)) {
            GooseScale(sampleRadial(missing, if (edited) updatedChoice else choice, minute)) { event ->
                when (val command = event.command) {
                    is Event.Command.Adjust -> {
                        edited = true
                        minute = command.quantum
                        updatedChoice = null
                    }
                    is Event.Command.Select -> updatedChoice = command.optionId
                    else -> Unit
                }
                send(event)
            }
        }
    }
}
