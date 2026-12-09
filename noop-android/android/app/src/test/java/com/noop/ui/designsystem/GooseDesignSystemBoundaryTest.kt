package com.noop.ui.designsystem

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.noop.ui.goose.LocalGooseMajorHeight
import com.noop.ui.goose.STAT_STRIP_BOTTOM_RULE_TAG
import com.noop.ui.goose.STAT_STRIP_TOP_RULE_TAG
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

/**
 * The closed design system's boundary. The legacy component library is gone, and a feature package draws nothing,
 * sizes nothing and formats no date itself: it composes `com.noop.ui.designsystem` primitives. The layout tests pin
 * the geometry those primitives promise (LAYOUT-GRAMMAR 2.3, 2.6, 2.10).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h857dp")
class GooseDesignSystemBoundaryTest {
    init {
        Snapshot.sendApplyNotifications()
    }

    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    // ---- Source boundary --------------------------------------------------------------------------------------

    private fun uiDir(): File {
        val userDir = File(System.getProperty("user.dir") ?: ".")
        val rel = "src/main/java/com/noop/ui"
        return listOf(File(userDir, rel), File(userDir, "app/$rel"), File(userDir, "android/app/$rel"))
            .firstOrNull { it.isDirectory }
            ?: error("com/noop/ui not found from user.dir=$userDir; this guard must not pass by default")
    }

    /** Every name the spine files declare, read from the sources so a new spine widget is fenced the day it is written. */
    private val spine: Set<String> by lazy {
        DesignSystemBoundary.spineSymbols(DesignSystemBoundary.SPINE_FILES.map { name ->
            val f = File(uiDir(), "goose/$name").takeIf { it.isFile } ?: File(uiDir(), "designsystem/$name")
            assertTrue("spine file $name not found; the fence must not pass by default", f.isFile)
            f.readText()
        })
    }

    @Test
    fun theSpineSymbolSetIsReadFromTheSpineFiles() {
        val expected = listOf(
            "GooseStatStrip", "GooseStatCell", "GooseUnderlineTabs", "GooseChoiceChipRow", "GooseConfirmDialog", "GooseLiveStatusPill",
            "GooseSparkline", "GooseTextDoor", "GooseHeroBlock", "GooseTheme", "GooseColors", "GooseType", "GooseSpacing", "GooseShapes",
            "GooseTokens", "GooseScrubbableChart", "GooseScrubStateHolder", "rememberGooseScrubState", "GooseChartHudHeader",
            "GooseRangeStrip", "rememberChartDoseMarks", "GooseDateFormats", "GooseCompoundColors", "LocalGooseMajorHeight",
        )
        assertEquals("spine names the extraction missed", emptyList<String>(), expected.filterNot { it in spine })
        assertTrue("only ${spine.size} spine names found", spine.size >= 80)
        // Model types that live elsewhere in com.noop.ui.goose stay importable by name.
        assertEquals(emptyList<String>(), listOf("GooseMetricKey", "GooseSleepSnapshot", "ChartPoint", "DatasetKey").filter { it in spine })
        val sample = """
            // class CommentedOut
            @Composable
            fun <T> GoosePicker(items: List<T>) { val inner = 1 }
            @Composable internal fun Modifier.gooseGlow(): Modifier = this
            internal data class GooseThing(val x: Int)
            private val Hidden = 1
            val GooseEdge = 16
            fun plainHelper() = "class NotAType"
            object GooseBox { val nested = 1; class Nested }
        """.trimIndent()
        assertEquals(setOf("GoosePicker", "gooseGlow", "GooseThing", "GooseEdge", "GooseBox"), DesignSystemBoundary.spineSymbols(listOf(sample)))
    }

    @Test
    fun theLegacyComponentLibraryIsGone() {
        val ui = uiDir()
        assertTrue("the design system package exists", File(ui, "designsystem").isDirectory)
        assertFalse("com/noop/ui/Components.kt must not exist: one component library only", File(ui, "Components.kt").exists())
    }

    @Test
    fun designSystemGlossaryAndSpineNeverImportFeaturePackages() {
        val ui = uiDir()
        val closedRoots = listOf("designsystem", "glossary", "goose")
        val downwardImport = Regex(
            """^import\s+com\.noop\.ui\.(?:${(FEATURE_PACKAGES + "twin").joinToString("|")})\b.*""",
            RegexOption.MULTILINE,
        )
        val violations = closedRoots.map { File(ui, it) }.filter { it.isDirectory }.flatMap { dir ->
            dir.walkTopDown().filter { it.isFile && it.extension == "kt" }.flatMap { f ->
                val code = DesignSystemBoundary.blankCommentsAndStrings(f.readText())
                downwardImport.findAll(code).map { "${f.relativeTo(ui)}: ${it.value.trim()}" }.toList()
            }.toList()
        }
        assertEquals(
            "Closed designsystem/glossary/goose layers must never depend downward on feature packages:\n${violations.joinToString("\n")}",
            emptyList<String>(),
            violations,
        )
    }

    @Test
    fun featurePackagesComposeOnlyDesignSystemPrimitives() {
        val ui = uiDir()
        val violations = FEATURE_PACKAGES.map { File(ui, it) }.filter { it.isDirectory }.flatMap { dir ->
            dir.walkTopDown().filter { it.isFile && it.extension == "kt" }.flatMap { f ->
                DesignSystemBoundary.violations(f.readText(), spine).map { "${f.relativeTo(ui)}: $it" }
            }.toList()
        }
        assertEquals("feature code reaches past the design system:\n${violations.joinToString("\n")}", emptyList<String>(), violations)
    }

    @Test
    fun monoFamilyAndMonoRolesStayFencedFromAreas() {
        val ui = uiDir()
        val bannedMono = Regex(
            """\b(?:GooseMonoFamily|Mono(?:Metric|Value|ValueStrong|Label|Caption|Tick|LabelSmall|CaptionSmall|Display|Title|Figure|Body|Micro|Hero|HeroLarge))\b|\bFontFamily\.Monospace\b""",
        )
        val fencedDirs = FEATURE_PACKAGES.filterNot { it == "device" } +
            listOf("twin", "glossary", "designsystem", "goose")
        val fencedFiles = fencedDirs.map { File(ui, it) }.filter { it.isDirectory }.flatMap { dir ->
            dir.walkTopDown().filter { it.isFile && it.extension == "kt" && it.name != "GooseTheme.kt" }.toList()
        } + ui.listFiles { f -> f.isFile && f.extension == "kt" }.orEmpty().toList()
        val hits = fencedFiles.flatMap { f ->
            val code = DesignSystemBoundary.blankCommentsAndStrings(f.readText())
            bannedMono.findAll(code).map { "${f.relativeTo(ui)}: ${it.value}" }.toList()
        }
        assertEquals("Mono family/roles and FontFamily.Monospace are fenced outside GooseTheme.kt:\n${hits.joinToString("\n")}", emptyList<String>(), hits)

        // Diagnostics in device/ uses GooseType.DiagnosticsMono; FontFamily.Monospace, GooseMonoFamily, and Mono* stay banned there too.
        val deviceDir = File(ui, "device")
        assertTrue("device package directory exists", deviceDir.isDirectory)
        val deviceHits = deviceDir.walkTopDown().filter { it.isFile && it.extension == "kt" }.flatMap { f ->
            val code = DesignSystemBoundary.blankCommentsAndStrings(f.readText())
            bannedMono.findAll(code).map { "${f.relativeTo(ui)}: ${it.value}" }.toList()
        }.toList()
        assertEquals("device/ must use DiagnosticsMono rather than Mono*/FontFamily.Monospace:\n${deviceHits.joinToString("\n")}", emptyList<String>(), deviceHits)
    }

    @Test
    fun theCheckerCatchesEveryViolationKind() {
        val cases = mapOf(
            "inline sp" to "Text(\"x\", fontSize = 15.sp)",
            "fontSize copy" to "val s = GooseType.Body.copy(fontSize = x)",
            "off-grid dp" to "Modifier.padding(10.dp)",
            "hairline dp" to "Modifier.height(0.5.dp)",
            "Canvas" to "Canvas(Modifier) { }",
            "drawWithCache" to "Modifier.drawWithCache { onDrawBehind { } }",
            "drawBehind" to "Modifier.drawBehind { }",
            "ModalBottomSheet" to "ModalBottomSheet(onDismissRequest = {}) { }",
            "AlertDialog" to "AlertDialog(onDismissRequest = {}, confirmButton = {})",
            "RoundedCornerShape" to "val s = RoundedCornerShape(8.dp)",
            "ofPattern" to "DateTimeFormatter.ofPattern(\"HH:mm\")",
            "SimpleDateFormat" to "SimpleDateFormat(\"HH:mm\")",
            "private card" to "@Composable\nprivate fun SleepSummaryCard(x: Int) { }",
            "row composable" to "@Composable fun DoseRow() { }",
            "geometry class" to "internal data class BiomarkerBulletGeometry(val x: Float)",
            "draw spec object" to "private object StageDrawSpec",
            "badge class" to "class SourceBadge",
            "section card class" to "class StrainSectionCard",
            "sealed section" to "sealed interface StrainSection",
            "data header" to "data class SleepHeader(val title: String)",
            "badge enum" to "enum class SourceBadge { Imported, Edited }",
            "chip enum" to "private enum  class RangeChip { Week, Month }",
            // Reaching round the design system through an import.
            "goose star import" to "import com.noop.ui.goose.*",
            "spine row import" to "import com.noop.ui.goose.GooseHairlineRow",
            "spine theme import" to "import com.noop.ui.goose.GooseTheme",
            "spine chart import" to "import com.noop.ui.goose.GooseChartPrimitives",
            "spine instrument import" to "import com.noop.ui.goose.GooseInstrumentKvRow",
            "spine tick bar import" to "import com.noop.ui.goose.GooseMicroTickBar",
            "spine shell import" to "import com.noop.ui.goose.GoosePageShell",
            // Ready-made spine widgets, by name: found in the spine files or by a widget suffix.
            "spine card import" to "import com.noop.ui.goose.GooseCheckInActionCard",
            "spine chip row import" to "import com.noop.ui.goose.GooseChoiceChipRow",
            "spine dialog import" to "import com.noop.ui.goose.GooseConfirmDialog",
            "spine strip import" to "import com.noop.ui.goose.GooseStatStrip",
            "spine pill import" to "import com.noop.ui.goose.GooseLiveStatusPill",
            "spine stat cell import" to "import com.noop.ui.goose.GooseStatCell",
            "spine tabs import" to "import com.noop.ui.goose.GooseUnderlineTabs",
            "spine sparkline import" to "import com.noop.ui.goose.GooseSparkline",
            "spine text door import" to "import com.noop.ui.goose.GooseTextDoor",
            "spine hero import" to "import com.noop.ui.goose.GooseHeroBlock",
            "spine empty state import" to "import com.noop.ui.goose.GooseEmptyState",
            "spine scrub holder import" to "import com.noop.ui.goose.rememberGooseScrubState",
            "spine colour resolver import" to "import com.noop.ui.goose.GooseColorResolver",
            "spine member import" to "import com.noop.ui.goose.GooseHeader.Slot",
            "spine alias import" to "import com.noop.ui.goose.GooseQuietSlab as Slab",
            "widget outside the spine files" to "import com.noop.ui.goose.FoodPlateDock",
            "sheet outside the spine files" to "import com.noop.ui.goose.GooseIntakeCaptureSheet",
            "plural pills outside spine" to "import com.noop.ui.goose.GooseCoachProviderPills",
            "plural chips outside spine" to "import com.noop.ui.goose.GooseRangeChips",
            "plural cards outside spine" to "import com.noop.ui.goose.GooseSummaryCards",
            "plural rows outside spine" to "import com.noop.ui.goose.GooseMetricRows",
            "stepper outside spine" to "import com.noop.ui.goose.GooseFoodPortionStepper",
            "picker outside spine" to "import com.noop.ui.goose.PkSearchableCompoundPicker",
            "text field outside spine" to "import com.noop.ui.goose.PkMonoTextField",
            "field outside spine" to "import com.noop.ui.goose.GooseSearchField",
            "snackbar outside spine" to "import com.noop.ui.goose.IntakeUndoSnackbar",
            "sparkline outside spine" to "import com.noop.ui.goose.ExerciseInlineSparkline",
            "accordion outside spine" to "import com.noop.ui.goose.PkDoseOptionsAccordion",
            "tray outside spine" to "import com.noop.ui.goose.DoseStagingTray",
            "material star import" to "import androidx.compose.material3.*",
            "material Card" to "import androidx.compose.material3.Card",
            "material ElevatedCard" to "import androidx.compose.material3.ElevatedCard",
            "material Surface" to "import androidx.compose.material3.Surface",
            "material OutlinedTextField" to "import androidx.compose.material3.OutlinedTextField",
            "material TextField" to "import androidx.compose.material3.TextField",
            "material TabRow" to "import androidx.compose.material3.TabRow",
            "material ScrollableTabRow" to "import androidx.compose.material3.ScrollableTabRow",
            "material FilterChip" to "import androidx.compose.material3.FilterChip",
            "material AssistChip" to "import androidx.compose.material3.AssistChip",
            "material sheet import" to "import androidx.compose.material3.ModalBottomSheet",
            "material SnackbarHost" to "import androidx.compose.material3.SnackbarHost",
            "BasicTextField" to "import androidx.compose.foundation.text.BasicTextField",
            // Drawing and shapes.
            "drawWithContent" to "Modifier.drawWithContent { drawContent() }",
            "graphicsLayer" to "Modifier.graphicsLayer { alpha = 0.5f }",
            "border" to "Modifier.border(GooseSpacing.S4, color)",
            "clip" to "Modifier.clip(shape)",
            "shadow" to "Modifier.shadow(GooseSpacing.S4)",
            "CircleShape" to "Modifier.background(color, CircleShape)",
            "CutCornerShape" to "val s = CutCornerShape(GooseSpacing.S4)",
            "GenericShape" to "val s = GenericShape { size, _ -> }",
            "runtime shader" to "val s = RuntimeShader(\"half4 main(float2 p) { return half4(0); }\")",
            "raw path" to "val p = Path()",
            "raw hex color" to "val c = Color(0xFF030406)",
            // Sizes written so the literal matchers used to miss them.
            "float dp" to "Modifier.padding(10f.dp)",
            "decimal float dp" to "Modifier.padding(10.0f.dp)",
            "Dp constructor" to "Modifier.padding(Dp(16f))",
            "float sp" to "Text(\"x\", fontSize = 14f.sp)",
            "em" to "val spacing = 1.2.em",
            "TextStyle fontSize" to "val s = TextStyle(fontSize = size)",
            "merged TextStyle fontSize" to "val s = GooseType.Body.merge(TextStyle(color = c, fontSize = size))",
            // Screen-private UX hidden behind an annotation, a receiver, a type parameter or a lambda.
            "annotated composable" to "@Composable @ReadOnlyComposable fun SleepCard() { }",
            "preview composable" to "@Composable\n@Preview(showBackground = true)\nprivate fun DoseRow() { }",
            "column receiver" to "@Composable\nfun ColumnScope.SleepCard(x: Int) { }",
            "list receiver" to "@Composable private fun LazyListScope.DoseRow() { }",
            "generic composable" to "@Composable fun <T> PickerRow(item: T) { }",
            "inline composable" to "@Composable internal inline fun SleepStrip(content: () -> Unit) { }",
            "composable lambda" to "val SleepCard = @Composable { }",
            "typed composable lambda" to "private val SleepCard: @Composable () -> Unit = { }",
            "spacing multiplication" to "Modifier.height(GooseSpacing.S32 * 9)",
            "spacing division" to "private val Thickness = GooseSpacing.S8 + GooseSpacing.S4 / 2",
            "bespoke picker composable" to "@Composable fun CustomCompoundPicker() { }",
            "bespoke field composable" to "@Composable fun CustomNameField() { }",
            "bespoke stepper composable" to "@Composable fun CustomPortionStepper() { }",
            "bespoke sheet composable" to "@Composable fun UnapprovedRogueSheet() { }",
        ) + listOf("Spec", "Style", "Strip", "Bar", "Track", "Chart", "Header", "Section", "Lane", "Banner", "Gauge", "Dial").flatMap {
            listOf("$it composable" to "@Composable fun Sleep$it() { }", "$it type" to "private class Sleep$it")
        }
        cases.forEach { (kind, snippet) ->
            assertTrue("$kind is not caught in: $snippet", DesignSystemBoundary.violations(snippet, spine).isNotEmpty())
        }
    }

    @Test
    fun theCheckerPassesDesignSystemCodeAndIgnoresCommentsAndStrings() {
        val clean = """
            // A Canvas( in a comment, 10.dp, RoundedCornerShape( and import com.noop.ui.goose.*
            /* @Composable fun OldCard() */
            import androidx.compose.material3.Text
            import com.noop.ui.designsystem.GooseStatStrip
            import com.noop.ui.designsystem.GooseStatCell
            import com.noop.ui.designsystem.rememberGooseScrubState
            import com.noop.ui.goose.GooseMetricKey
            import com.noop.ui.goose.GooseSleepSnapshot
            import com.noop.ui.goose.ChartPoint
            import com.noop.ui.goose.twin.TodayHeroTwinHost
            @Composable
            fun SleepPage(onBack: () -> Unit) {
                val label = "Canvas( 13.sp 10f.dp Dp(3f) CircleShape .clip( ofPattern( DoseRow"
                val barcode = scan.toDp() + 16f.dp
                GoosePageShell(title = "Sleep", subtitle = null, onBack = onBack) {
                    item { GooseSection(title = "Stages", modifier = Modifier.padding(GooseSpacing.S16)) { } }
                }
                Spacer(Modifier.height(16.dp).width(0.dp).padding(48.dp))
            }
            data class SleepNight(val rows: Int)
            enum class StrainSection { Overview, Zones }
            private enum  class SleepTab { Stages, Tracks }
            internal enum class ChartStyle { Line, Bar }
        """.trimIndent()
        assertEquals(emptyList<String>(), DesignSystemBoundary.violations(clean, spine))
    }

    // ---- Layout promises --------------------------------------------------------------------------------------

    private fun show(fontScale: Float = 1f, content: @Composable () -> Unit) {
        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale)) {
                GooseTheme { content() }
            }
        }
        compose.waitForIdle()
    }

    private fun textLayoutOf(text: String): TextLayoutResult {
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(text, useUnmergedTree = true).fetchSemanticsNode().config
            .getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(layouts)
        return layouts.single()
    }

    private fun topOf(tag: String) = compose.onNodeWithTag(tag).getUnclippedBoundsInRoot().top.value
    private fun heightOf(tag: String) = compose.onNodeWithTag(tag).getUnclippedBoundsInRoot().let { (it.bottom - it.top).value }

    @Test
    fun theMajorInstrumentHoldsItsRowsAndHeightEvenWhenEmpty() {
        show {
            CompositionLocalProvider(LocalGooseMajorHeight provides 440.dp) {
                Box(Modifier.testTag("major")) {
                    GooseMajorInstrument(kicker = "Heart rate variability", value = "—", plot = { Spacer(it) })
                }
            }
        }
        assertEquals(440f, heightOf("major"), 0.5f)
        assertEquals(0f, topOf(MAJOR_KICKER_TAG), 0.5f)
        assertEquals(24f, topOf(MAJOR_HEADLINE_TAG), 0.5f)
        assertEquals(88f, topOf(MAJOR_CHOICE_TAG), 0.5f)
        assertEquals(136f, topOf(MAJOR_PLOT_TAG), 0.5f)
        assertEquals(220f, heightOf(MAJOR_PLOT_TAG), 0.5f)
        assertEquals(356f, topOf(MAJOR_READOUT_TAG), 0.5f)
        assertEquals(404f, topOf(MAJOR_SOURCE_TAG), 0.5f)
        val headline = compose.onNodeWithText("—", useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertEquals("headline number sits on the 16 dp edge", 16f, headline.left.value, 0.5f)
    }

    @Test
    fun theMajorInstrumentKeepsItsPlotAtLeast140WhenFilled() {
        show {
            CompositionLocalProvider(LocalGooseMajorHeight provides 400.dp) {
                GooseMajorInstrument(
                    kicker = "Recovery", statusRight = "measured", value = "92", unit = "%", comparison = "usual 70–88",
                    contextLine = "Above your usual range", tabs = { GooseUnderlineTabs(listOf(1 to "7D", 2 to "30D"), 1, {}) },
                    plot = { Spacer(it) }, readout = { GooseTextDoor("Open night ›", onClick = {}) }, source = "Measured · WHOOP 4.0",
                )
            }
        }
        assertTrue(heightOf(MAJOR_PLOT_TAG) >= 140f - 0.5f)
        // Within 1 dp: the tabs' own 0.5 dp hairline rounds to a pixel.
        assertEquals("a filled major keeps the empty one's geometry", 136f, topOf(MAJOR_PLOT_TAG), 1f)
        assertEquals(356f - 40f, topOf(MAJOR_READOUT_TAG), 1f)
    }

    @Test
    fun fiveTabsAtLargeFontScrollInsteadOfClipping() {
        val labels = listOf("Overview", "Recovery", "Strain", "Sleep stages", "Heart rate")
        show(fontScale = 1.3f) {
            GooseUnderlineTabs(items = labels.mapIndexed { i, l -> i to l }, selected = 0, onSelect = {})
        }
        val rootRight = compose.onRoot().getUnclippedBoundsInRoot().right.value
        labels.forEach { label ->
            compose.onNodeWithText(label).performScrollTo()
            val node = compose.onNodeWithText(label, useUnmergedTree = true)
            compose.waitForIdle()
            val bounds = node.getUnclippedBoundsInRoot()
            assertTrue("$label ends at ${bounds.right} past the screen edge $rootRight", bounds.right.value <= rootRight + 0.5f)
            val layouts = mutableListOf<TextLayoutResult>()
            node.fetchSemanticsNode().config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(layouts)
            val layout = layouts.single()
            val paragraph = layout.multiParagraph
            assertFalse("$label is cut short", paragraph.didExceedMaxLines || layout.size.width < paragraph.maxIntrinsicWidth - 0.5f)
        }
    }

    @Test
    fun timedRecordTitlesShareOneEdgeAfterThe52DpTimeColumn() {
        show {
            Column(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge)) {
                GooseRecordRow(title = "Caffeine 100 mg", timeText = "8:00", onClick = {})
                GooseRecordRow(title = "Magnesium 300 mg", timeText = "23:45", leadingDotColor = GooseTheme.tokens.signalSleep, onClick = {})
            }
        }
        listOf("Caffeine 100 mg", "Magnesium 300 mg").forEach { title ->
            val left = compose.onNodeWithText(title, useUnmergedTree = true).getUnclippedBoundsInRoot().left.value
            assertEquals("$title starts at x 68", 68f, left, 0.5f)
        }
        val row = compose.onNodeWithText("8:00", useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertEquals("the time sits on the 16 dp edge", 16f, row.left.value, 0.5f)
    }

    @Test
    fun theStatStripStartsOnThePageEdgeAndBreaksLabelsOnlyBetweenWords() {
        val labels = listOf("Efficiency", "Time asleep", "Resting HR")
        val values = listOf("88%", "3,166 kcal", "53 bpm")
        show(fontScale = 1.3f) {
            GooseStatStrip(labels.mapIndexed { i, label -> GooseStatCell(label = label, value = values[i], onClick = {}) })
        }
        val first = compose.onNodeWithText(labels.first(), useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertEquals("the first label sits on the 16 dp page edge", 16f, first.left.value, 1f)
        labels.forEach { label ->
            val layout = textLayoutOf(label)
            assertFalse("$label is cut short", layout.multiParagraph.didExceedMaxLines)
            for (line in 0 until layout.lineCount) {
                val end = layout.getLineEnd(line)
                assertTrue("$label breaks mid-word at $end", end == label.length || label[end - 1].isWhitespace())
            }
        }
        // A value with a unit beside a chevron wraps at its space; it is never cut to "3,166 k…".
        values.forEach { value ->
            val layout = textLayoutOf(value)
            // Not hasVisualOverflow: it is true for any text narrower than the width it was offered.
            assertFalse("$value is cut short", layout.multiParagraph.didExceedMaxLines || layout.size.height < layout.multiParagraph.height - 0.5f)
            for (line in 0 until layout.lineCount) {
                val end = layout.getLineEnd(line)
                assertTrue("$value breaks mid-word at $end", end == value.length || value[end - 1].isWhitespace())
                assertTrue("$value line $line runs past its box", layout.getLineRight(line) <= layout.size.width + 0.5f)
            }
        }
        compose.onAllNodesWithTag(STAT_STRIP_TOP_RULE_TAG).assertCountEquals(1)
        compose.onAllNodesWithTag(STAT_STRIP_BOTTOM_RULE_TAG).assertCountEquals(1)
    }

    @Test
    fun aStatStripUnderASectionLabelStacksNoSecondRule() {
        val cells = listOf("Efficiency", "Time asleep", "Resting HR").map { GooseStatCell(label = it, value = "88%") }
        show { GooseSection("Summary") { GooseStatStrip(cells, showTopRule = false) } }
        compose.onAllNodesWithTag(STAT_STRIP_TOP_RULE_TAG).assertCountEquals(0)
        compose.onAllNodesWithTag(STAT_STRIP_BOTTOM_RULE_TAG).assertCountEquals(1)
        val header = compose.onNodeWithText("SUMMARY", useUnmergedTree = true).getUnclippedBoundsInRoot()
        val cell = compose.onNodeWithText("Efficiency", useUnmergedTree = true).getUnclippedBoundsInRoot()
        val rule = compose.onNodeWithTag(STAT_STRIP_BOTTOM_RULE_TAG).getUnclippedBoundsInRoot()
        assertTrue("the header leads straight into the cells", header.bottom <= cell.top)
        // The section pads its body and the strip pads itself: the strip pulls out, so the cell is at 16 dp, never 32.
        assertEquals("the section label sits on the 16 dp page edge", 16f, header.left.value, 1f)
        assertEquals("the first cell label sits on the same 16 dp edge inside a section", 16f, cell.left.value, 1f)
        val root = compose.onRoot().getUnclippedBoundsInRoot()
        assertEquals("the strip's rule runs edge to edge", 0f, rule.left.value, 0.5f)
        assertEquals(root.right.value, rule.right.value, 0.5f)
        assertTrue("the strip's one rule closes it, below the cells", rule.top >= cell.bottom)
    }

    private companion object {
        val FEATURE_PACKAGES = listOf("today", "sleep", "recovery", "strain", "trends", "biohack", "nutrition", "device", "healthspan", "goals")
    }
}

/** The rules a feature file must keep. Comments and string literals are blanked first, so prose never trips them. */
internal object DesignSystemBoundary {
    private val gridSteps = setOf(0.0, 4.0, 8.0, 12.0, 16.0, 24.0, 32.0)
    private const val ScreenPrivateSuffix =
        "(?:Row|Card|Panel|Slab|Cell|Tile|Chip|Pill|Badge|Spec|Style|DrawSpec|Geometry|Dialog|Sheet|Strip|Bar|Track|Chart|Header|Section|Lane|Banner|Gauge|Dial|Dock|Button|Buttons|Tabs|Shell|Pills|Chips|Cards|Rows|Stepper|Picker|TextField|Field|Snackbar|Sparkline|Accordion|Tray)"

    /** Legitimate feature-owned screen modals wrapping GooseModalSheet / GooseConfirmDialog. */
    private val FEATURE_MODAL_ALLOWLIST = setOf(
        "DayDoseChooserDialog", "ConciergeCameraDialog", "GooseActionSheet", "WhatsNewSheet",
        "GooseTimePickerDialog", "SleepEditSheet", "GooseAddNapSheet",
        "ManualWorkoutSheet", "StartWorkoutSheet",
        "PasteBiomarkerCsvDialog", "DoseAddNoteSheet", "DoseEditorSheet",
        "NewExperimentDialog", "IntakeCaptureSheet", "GooseJournalConfirmSheet",
        "ConciergeActionReviewSheet", "DietPlanSetupSheet", "FoodCaptureSheet", "FoodSettingsSheet",
        "GooseSettingsLegalSheet", "GooseEcgCaptureSheet", "GooseCrashLogDialog",
    )

    /** The files that hold the visual spine. Everything they declare at top level is closed to feature packages. */
    val SPINE_FILES = listOf(
        "GooseComponents.kt", "GooseTheme.kt", "GooseChartPrimitives.kt", "GooseChartHud.kt", "GooseChartDoseMarks.kt",
        "GooseDates.kt", "GooseCompoundColors.kt",
    )

    // A model class still living in com.noop.ui.goose may be imported by name; the visual spine may not.
    private val gooseImport = Regex("""^import\s+com\.noop\.ui\.goose\.((?:\w+\.)*(?:\w+|\*))""", RegexOption.MULTILINE)
    private val spineName = Regex("""^Goose(?:Components|Theme|Colors|Type|Spacing|Shapes|Chart\w*|PageShell\w*|Hairline\w*|MicroTick\w*|Instrument\w*)""")
    private val widgetName = Regex(
        """(?:Row|Card|Panel|Slab|Cell|Tile|Chip|Pill|Badge|Dialog|Sheet|Strip|Bar|Track|Chart|Header|Section|Lane|Banner|Gauge|Dial|Dock|Button|Buttons|Tabs|Shell|Pills|Chips|Cards|Rows|Stepper|Picker|TextField|Field|Snackbar|Sparkline|Accordion|Tray)$""",
    )
    private val topLevelName = Regex(
        """^(?:(?:public|internal|inline|data|enum|sealed|value|abstract|open|const|fun)\s+)*(?:class|object|interface|val|var|typealias)\s+(?:<[^>]*>\s*)?(?:[\w.<>?, ]+\.)?(\w+)""",
    )
    private val topLevelFun = Regex(
        """^(?:@\w+(?:\([^)]*\))?\s+)*(?:(?:public|internal|inline)\s+)*fun\s+(?:<[^>]*>\s*)?(?:[\w.<>?, ]+\.)?(\w+)\s*\(""",
    )

    /**
     * The importable names [sources] declare at top level: every class, object, interface, typealias and property,
     * and every `@Composable` function. Private declarations are left out; nothing outside the file can import them.
     */
    fun spineSymbols(sources: List<String>): Set<String> = buildSet {
        for (source in sources) {
            var composable = false
            for (line in blankCommentsAndStrings(source).lines()) {
                if (line.isBlank() || line.first().isWhitespace() || line.first() in ")}") continue
                val name = topLevelName.find(line)?.groupValues?.get(1)
                val function = topLevelFun.find(line)?.groupValues?.get(1)
                if (line.startsWith("@Composable")) composable = true
                if (name != null) add(name) else if (function != null && composable) add(function)
                if (!line.startsWith("@") || function != null) composable = false
            }
        }
    }

    private val rules: List<Pair<String, Regex>> = listOf(
        "raw material import" to Regex(
            """^import\s+androidx\.compose\.(?:material3\.(?:\*|(?:Card|ElevatedCard|OutlinedCard|Surface|OutlinedTextField|TextField|TabRow|ScrollableTabRow|PrimaryTabRow|SecondaryTabRow|\w*Chip|ModalBottomSheet|AlertDialog|Snackbar\w*)\b)|foundation\.text\.BasicTextField\b)""",
            RegexOption.MULTILINE,
        ),
        "inline .sp" to Regex("""(?<![\w.])\d+(?:\.\d+)?f?\.sp\b|\bTextStyle\s*\([^)]*\bfontSize\s*=|\.em\b"""),
        "fontSize override" to Regex("""\.copy\([^)]*\bfontSize\s*="""),
        "raw Dp" to Regex("""\bDp\s*\("""),
        "custom drawing" to Regex(
            """\bCanvas\s*\(|\bdrawWithCache\b|\bdrawBehind\b|\bonDrawBehind\b|\bdrawWithContent\b|\bgraphicsLayer\b|\.border\s*\(|\.clip\s*\(|\.shadow\s*\(""",
        ),
        "raw overlay" to Regex("""\bModalBottomSheet\s*\(|\bAlertDialog\s*\("""),
        "raw shape" to Regex("""\b(?:RoundedCornerShape|CircleShape|CutCornerShape|GenericShape)\b"""),
        "runtime shader" to Regex("""\bRuntimeShader\s*\("""),
        "raw path" to Regex("""\bPath\s*\("""),
        "raw hex color" to Regex("""\bColor\s*\(\s*0[xX]"""),
        "raw date pattern" to Regex("""\bofPattern\s*\(|\bSimpleDateFormat\s*\("""),
        "spacing arithmetic" to Regex("""\bGooseSpacing\.\w+\s*[*/]"""),
        // Annotations between @Composable and fun, type parameters, an extension receiver, or a composable lambda.
        "screen-private type" to Regex(
            """(?<!\benum\s{1,8})\b(?:class|object|interface)\s+\w*$ScreenPrivateSuffix\b|\benum\s+class\s+\w*(?:Chip|Pill|Badge|Card)\b""",
        ),
    )
    private val screenPrivateComposableFun = Regex(
        """@Composable(?:\s+@\w+(?:\([^)]*\))?)*\s+(?:(?:private|internal|public|inline)\s+)*fun\s+(?:<[^>]*>\s*)?(?:\w+\.)?(\w*$ScreenPrivateSuffix)\s*\(""",
    )
    private val screenPrivateComposableVal = Regex(
        """\bval\s+(\w*$ScreenPrivateSuffix)\s*(?::\s*@Composable|=\s*@Composable)""",
    )
    private val dpLiteral = Regex("""(?<![\w.])(\d+(?:\.\d+)?)f?\.dp\b""")

    /** [spineSymbols] is what [spineSymbols] read from [SPINE_FILES]. */
    fun violations(source: String, spineSymbols: Set<String>): List<String> {
        val code = blankCommentsAndStrings(source)
        val spineImports = gooseImport.findAll(code).map { it.groupValues[1] }.filter { path ->
            path == "*" || path.split('.').any { it in spineSymbols || spineName.containsMatchIn(it) || widgetName.containsMatchIn(it) }
        }.map { "spine import: $it" }.toList()
        val compFuns = screenPrivateComposableFun.findAll(code).map { it.groupValues[1] }
            .filterNot { it in FEATURE_MODAL_ALLOWLIST }
            .map { "screen-private composable: $it" }
            .toList()
        val compVals = screenPrivateComposableVal.findAll(code).map { it.groupValues[1] }
            .filterNot { it in FEATURE_MODAL_ALLOWLIST }
            .map { "screen-private composable: $it" }
            .toList()
        val found = spineImports + compFuns + compVals + rules.filter { (_, re) -> re.containsMatchIn(code) }.map { (name, re) -> "$name: ${re.find(code)!!.value.trim()}" }
        val offGrid = dpLiteral.findAll(code).map { it.groupValues[1].toDouble() }
            .filterNot { it in gridSteps || (it > 32.0 && it % 8.0 == 0.0) }
            .map { "off-grid .dp: $it" }
        return found + offGrid.toList()
    }

    /** Blanks `//` and block comments and string literals (templates included), keeping everything else in place. */
    fun blankCommentsAndStrings(src: String): String {
        val out = StringBuilder(src.length)
        var i = 0
        while (i < src.length) {
            when {
                src.startsWith("//", i) -> while (i < src.length && src[i] != '\n') i++
                src.startsWith("/*", i) -> { val end = src.indexOf("*/", i + 2); i = if (end < 0) src.length else end + 2 }
                src.startsWith("\"\"\"", i) -> { val end = src.indexOf("\"\"\"", i + 3); i = if (end < 0) src.length else end + 3; out.append("\"\"") }
                src[i] == '"' -> {
                    i++
                    while (i < src.length && src[i] != '"' && src[i] != '\n') { if (src[i] == '\\') i++; i++ }
                    i++
                    out.append("\"\"")
                }
                else -> { out.append(src[i]); i++ }
            }
        }
        return out.toString()
    }
}
