package com.noop.ui.biohack

import com.noop.ui.cutsText
import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyChild
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onChildren
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.pk.DoseUnit
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.width
import com.noop.biohack.pk.Route
import com.noop.data.GoldenSnapshotContract
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.journal.JournalPage
import com.noop.ui.journal.JournalSources
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Three Doses rows that share their width between text and controls: the `Programs` heading (title and count, then
 * `•••` and `Now | Programs`), the first row of `Now` (the bed caption and number, then the same controls) and the
 * on-board rows (dot, name and route chip, the compact line's last dose, amount, chevron). The controls stand on the
 * trailing page edge and every amount on one edge before the chevron; the words are cut only when there is no room,
 * and the bed clock is never cut.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class)
class JournalRowsLayoutTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun lines(): List<JournalPage.ExposureLine> {
        var dir = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir.parentFile != null && !File(dir, "spec/golden-snapshots").isDirectory) dir = dir.parentFile
        val snapshot = GoldenSnapshotContract.decode(File(dir, "spec/golden-snapshots/01_twelve_simultaneous_multi_route.json").readText())
        return JournalPage.exposureLines(JournalSources.fromGolden(snapshot))
    }

    /** Fixture 01 with one row that has nothing left, made by hand: the compact line. */
    private fun linesWithAnUndosedProgramme(): List<JournalPage.ExposureLine> {
        var dir = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir.parentFile != null && !File(dir, "spec/golden-snapshots").isDirectory) dir = dir.parentFile
        val snapshot = GoldenSnapshotContract.decode(File(dir, "spec/golden-snapshots/01_twelve_simultaneous_multi_route.json").readText())
        val src = JournalSources.fromGolden(snapshot)
        val undosed = JournalPage.OnBoardLevel("liraglutide_sc", "mg", 0.0, null, null, null)
        return JournalPage.exposureLines(src.copy(onBoard = src.onBoard + undosed))
    }

    /** The text node's laid-out text; fails when the node has no text layout. */
    private fun SemanticsNodeInteraction.textLayouts(): List<TextLayoutResult> {
        val results = mutableListOf<TextLayoutResult>()
        fetchSemanticsNode().config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(results)
        assertTrue("the node lays out text", results.isNotEmpty())
        return results
    }

    /** Whether any line is cut with an ellipsis. */
    private fun List<TextLayoutResult>.isEllipsized(): Boolean = any { r -> (0 until r.lineCount).any { r.isLineEllipsized(it) } }

    /** Whether the text is wider or taller than the box it was given: a text that never ellipsizes is clipped instead. */
    private fun List<TextLayoutResult>.overflows(): Boolean = any { it.cutsText() }

    private fun showProgramsHeading(fontScale: Float = 1f) {
        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale)) {
                GooseTheme {
                    LazyColumn(Modifier.fillMaxSize()) {
                        // The controls live Doses puts on the heading at its root: `•••` and `Now | Programs`.
                        door2ProgramsHeading(2, end = {
                            DosesHeaderControls(mode = DOOR2_MODE_PROGRAMS, showSettings = true, onSettings = {}, onMode = {})
                        })
                    }
                }
            }
        }
        compose.waitForIdle()
    }

    private fun assertTheHeadingFits() {
        val width = compose.onRoot().getUnclippedBoundsInRoot().right.value
        val controls = compose.onNodeWithTag(DOOR2_MODE_TAG).getUnclippedBoundsInRoot()
        assertEquals("the switch ends on the trailing page edge", width - 16f, controls.right.value, 0.5f)
        val words = compose.onAllNodesWithText("Programs", useUnmergedTree = true)
        assertEquals("the heading's title and the switch's segment", 2, words.fetchSemanticsNodes().size)
        // The title ellipsizes when it is short of room; the switch's segment never wraps and clips instead, so each
        // is asked both.
        for (i in 0 until 2) {
            val layouts = words[i].textLayouts()
            assertFalse("`Programs` is not ellipsized", layouts.isEllipsized())
            assertFalse("`Programs` is not clipped", layouts.overflows())
        }
    }

    @Test @Config(qualifiers = "w360dp-h800dp")
    fun theProgramsHeadingKeepsItsControlsOnTheEdgeAndItsTitleWholeAt360() {
        showProgramsHeading()
        assertTheHeadingFits()
    }

    /**
     * The narrow phone with large text and a count: the controls take 214 dp of the 328, so with 4 dp gaps the title
     * keeps 95 dp beside the count `2` for the 91 dp `Programs` needs.
     */
    @Test @Config(qualifiers = "w360dp-h800dp")
    fun theProgramsHeadingKeepsItsTitleWholeBesideItsCountAt360AndLargeText() {
        showProgramsHeading(fontScale = 1.3f)
        assertTheHeadingFits()
    }

    /**
     * Beside `•••` and the switch the `Programs` heading is a card title set semibold (15 sp, line 20), not a section
     * heading: at 360 dp and 1.3 the title keeps 95.5 dp beside its count for the 91.6 dp it needs, which a 16 sp section
     * heading (97.7 dp) would not. The count is an axis reading (12 sp, Inter 500, tabular).
     */
    @Test @Config(qualifiers = "w360dp-h800dp")
    fun theProgramsHeadingBesideItsControlsIsACardTitleAndItsCountAnAxisReading() {
        showProgramsHeading(fontScale = 1.3f)
        assertTheHeadingFits()
        val styles = compose.onAllNodesWithText("Programs", useUnmergedTree = true).fetchSemanticsNodes().map { node ->
            val results = mutableListOf<TextLayoutResult>()
            node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(results)
            results.single().layoutInput.style
        }
        val title = styles.single { it.fontSize == 15.sp }
        assertEquals(20.sp, title.lineHeight)
        assertEquals(FontWeight.SemiBold, title.fontWeight)
        val count = compose.onNodeWithText("2", useUnmergedTree = true).textLayouts().single().layoutInput.style
        assertEquals(12.sp, count.fontSize)
        assertEquals(FontWeight.Medium, count.fontWeight)
        assertEquals("tnum", count.fontFeatureSettings)
    }

    /**
     * A heading with no controls beside it is the section heading role (16 sp semibold, line 22), as the iPhone's `On
     * board`; its count is an axis reading in secondary ink (was 13 sp in `coreMeta`).
     */
    @Test @Config(qualifiers = "w360dp-h800dp")
    fun headingsUseTheirRoles() {
        val lines = lines()
        var secondary = Color.Unspecified
        compose.setContent {
            GooseTheme {
                secondary = GooseTheme.colors.contentSecondary
                OnBoardDeckPage(lines) {}
            }
        }
        compose.waitForIdle()
        val heading = compose.onNodeWithText("On board", useUnmergedTree = true).textLayouts().single().layoutInput.style
        assertEquals(16.sp, heading.fontSize)
        assertEquals(22.sp, heading.lineHeight)
        assertEquals(FontWeight.SemiBold, heading.fontWeight)
        // The heading counts what is on board (fixture 01's nine), not the deck's lines (ten).
        val onBoard = lines.count { it.onBoard }
        assertEquals(9, onBoard)
        val count = compose.onNodeWithText("$onBoard", useUnmergedTree = true).textLayouts().single().layoutInput.style
        assertEquals(12.sp, count.fontSize)
        assertEquals(16.sp, count.lineHeight)
        assertEquals(FontWeight.Medium, count.fontWeight)
        assertEquals("tnum", count.fontFeatureSettings)
        assertEquals(secondary, count.color)
    }

    @Test @Config(qualifiers = "w412dp-h891dp")
    fun theProgramsHeadingKeepsItsControlsOnTheEdgeAt412() {
        showProgramsHeading()
        assertTheHeadingFits()
    }

    /**
     * Doses' first row as production draws it, on the narrow phone at the largest text: the switch stops growing at
     * 1.3, so the bed caption keeps 106 dp beside `•••` and the switch and takes three lines (`Caffeine` / `at bed ·` /
     * `23:00`). The clock is a measurement and is never cut.
     */
    @Test @Config(qualifiers = "w360dp-h800dp")
    fun theBedCaptionKeepsItsClockWholeAt360AndTheLargestText() {
        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, 2f)) {
                GooseTheme {
                    LazyColumn(Modifier.fillMaxSize()) {
                        dosesNowItems(
                            hero = JournalPage.BedHero("Caffeine", "23:00", "48", "mg"),
                            status = null,
                            dueRows = emptyList(),
                            lines = emptyList(),
                            emptyDay = true,
                            headerControls = {
                                DosesHeaderControls(mode = DOOR2_MODE_NOW, showSettings = true, onSettings = {}, onMode = {})
                            },
                            onDue = {},
                            chart = {},
                            emptyState = {},
                            onOpenCompound = {},
                            onSeeBodyResponse = {},
                        )
                    }
                }
            }
        }
        compose.waitForIdle()
        // The hero's spoken sentence replaces its semantics, so the drawn caption is found in the unmerged tree.
        val caption = compose.onNodeWithText("Caffeine at bed · 23:00", useUnmergedTree = true).textLayouts()
        assertFalse("the bed caption is not ellipsized", caption.isEllipsized())
        assertFalse("the bed caption is not clipped", caption.overflows())
    }

    /** The laid-out value and unit of the numeral tagged [tag], in that order. */
    private fun amountLayouts(tag: String): List<TextLayoutResult> =
        compose.onNodeWithTag(tag, useUnmergedTree = true).onChildren().fetchSemanticsNodes().map { node ->
            val results = mutableListOf<TextLayoutResult>()
            node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(results)
            results.single()
        }

    /**
     * Every row of the deck, full and compact, ends its amount on one edge, with the chevron after it on the row's inset
     * edge: the full row's first line is the compact line's (dot, name, route chip, amount, chevron), as the iPhone's.
     */
    @Test @Config(qualifiers = "w412dp-h891dp")
    fun aCompactLineKeepsItsNameWholeAndItsAmountOnTheEdge() {
        // No golden fixture produces a compact line, so this lays out the deck with two rows cleared to a printed zero.
        val cleared = setOf("bpc157_sc", "oxytocin_nasal")
        val lines = lines().map { if (it.id in cleared) clearedLine(it.id, it.name, it.lastDoseText) else it }
        val compact = lines.filter { it.isCompact }.map { it.id }
        assertEquals("the two cleared rows, in the deck's order", cleared, compact.toSet())
        compose.setContent { GooseTheme { OnBoardDeckPage(lines) {} } }
        compose.waitForIdle()
        assertFalse(
            "`BPC-157` is whole at 412 dp",
            compose.onNodeWithTag("$DOOR2_COMPACT_ENTRY_TAG.bpc157_sc.name", useUnmergedTree = true).textLayouts().isEllipsized(),
        )
        val rights = compact.map { id ->
            val row = compose.onNodeWithTag("$DOOR2_COMPACT_ENTRY_TAG.$id").getUnclippedBoundsInRoot()
            val amount = compose.onNodeWithTag("$DOOR2_COMPACT_ENTRY_TAG.$id.amount", useUnmergedTree = true).getUnclippedBoundsInRoot()
            // Then the 8 dp gap and `GooseRow`'s drawn 18 dp chevron on the row's inset edge.
            assertEquals("$id's amount stops a gap before the drawn chevron", row.right.value - 16f - 18f - 8f, amount.right.value, 0.5f)
            amount.right.value
        }
        // A full row's amount has no tag: it is the one numeral whose value text is the row's amount.
        val tirzepatide = lines.single { it.id == "tirzepatide_sc" }
        assertFalse("tirzepatide keeps its full row", tirzepatide.isCompact)
        val full = compose.onNode(hasAnyChild(hasText(tirzepatide.amountText!!)), useUnmergedTree = true).getUnclippedBoundsInRoot()
        (rights + full.right.value).forEach { assertEquals("every amount ends on the same edge", rights.first(), it, 0.5f) }
        // The chevron is drawn (as `See body response` draws its own), not a `›` glyph.
        assertEquals(0, compose.onAllNodesWithText("›", useUnmergedTree = true).fetchSemanticsNodes().size)
    }

    /**
     * The on-board amounts are compact row values (Inter 600, 18 sp) with the unit style (16 sp) beside them, and every
     * first line is one line, as the iPhone draws it: the chip and the amount are whole, the name ends with an ellipsis
     * where the room is short, and every compact line of fixture 01 (no last dose) is the same 48 dp row at 360 × 1.3.
     */
    @Test @Config(qualifiers = "w360dp-h800dp")
    fun amountsAreCompactRowValuesAndEveryFirstLineIsOneLineAt360AndLargeText() {
        // The compact half needs a compact line to check: the programme with no dose yet (fixture 01's own on-board
        // rows are all above zero, so without it the loop below would check nothing and pass).
        val lines = linesWithAnUndosedProgramme()
        assertEquals("one compact line, the undosed programme", listOf("liraglutide_sc"), lines.filter { it.isCompact }.map { it.id })
        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, 1.3f)) {
                GooseTheme { OnBoardDeckPage(lines) {} }
            }
        }
        compose.waitForIdle()
        for (id in lines.filter { it.isCompact }.map { it.id }) {
            val (value, unit) = amountLayouts("$DOOR2_COMPACT_ENTRY_TAG.$id.amount")
            assertEquals("$id amount size", 18.sp, value.layoutInput.style.fontSize)
            assertEquals("$id amount weight", FontWeight.SemiBold, value.layoutInput.style.fontWeight)
            assertEquals("$id unit size", 16.sp, unit.layoutInput.style.fontSize)
            assertFalse("$id's amount is whole", listOf(value, unit).overflows())
            val name = compose.onNodeWithTag("$DOOR2_COMPACT_ENTRY_TAG.$id.name", useUnmergedTree = true).textLayouts()
            assertTrue("$id's name is one line", name.all { it.lineCount == 1 })
            assertEquals("$id is one 48 dp row", 48f, compose.onNodeWithTag("$DOOR2_COMPACT_ENTRY_TAG.$id").getUnclippedBoundsInRoot().height.value, 0.5f)
        }
        for (line in lines) {
            assertTrue("${line.name} is one line", compose.onNodeWithText(line.name, useUnmergedTree = true).textLayouts().all { it.lineCount == 1 })
        }
    }

    private fun clearedLine(id: String, name: String, last: String? = null) = JournalPage.ExposureLine(
        id = id, name = name, level = GooseFormatter.level(0.0, DoseUnit.MG), meterValue = null, meterPeak = null,
        badge = JournalPage.RouteBadge(Route.ORAL, false), halfLifeText = null, lastDoseEpochSec = null, lastDoseText = last,
        next = null,
    )

    private fun showDeck(lines: List<JournalPage.ExposureLine>, fontScale: Float) {
        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale)) {
                GooseTheme { OnBoardDeckPage(lines) {} }
            }
        }
        compose.waitForIdle()
    }

    /**
     * One row shape whatever the name: at 360 × 1.3 a short name (`Caffeine`, 78.6 dp, whole) and a long one
     * (`Ashwagandha KSM-66`, ellipsized) make rows of one height, and the amount beside the long name is whole and on the
     * same edge as the short one's.
     */
    @Test @Config(qualifiers = "w360dp-h800dp")
    fun aShortAndALongNameMakeRowsOfOneHeightAndTheAmountIsWhole() {
        showDeck(listOf(clearedLine("caffeine", "Caffeine"), clearedLine("ashwagandha", "Ashwagandha KSM-66")), 1.3f)
        val short = compose.onNodeWithTag("$DOOR2_COMPACT_ENTRY_TAG.caffeine").getUnclippedBoundsInRoot()
        val long = compose.onNodeWithTag("$DOOR2_COMPACT_ENTRY_TAG.ashwagandha").getUnclippedBoundsInRoot()
        assertEquals("one row height", short.height.value, long.height.value, 0.5f)
        assertFalse("`Caffeine` is whole", compose.onNodeWithTag("$DOOR2_COMPACT_ENTRY_TAG.caffeine.name", useUnmergedTree = true).textLayouts().isEllipsized())
        assertTrue(
            "`Ashwagandha KSM-66` gives way with an ellipsis on one line",
            compose.onNodeWithTag("$DOOR2_COMPACT_ENTRY_TAG.ashwagandha.name", useUnmergedTree = true).textLayouts().let { it.isEllipsized() && it.all { r -> r.lineCount == 1 } },
        )
        for (id in listOf("caffeine", "ashwagandha")) {
            val tag = "$DOOR2_COMPACT_ENTRY_TAG.$id.amount"
            val amount = compose.onNodeWithTag(tag, useUnmergedTree = true).getUnclippedBoundsInRoot()
            val (value, unit) = amountLayouts(tag)
            // The box holds the value, the 6 dp gap and the unit at their own one-line widths: nothing is cut.
            val density = compose.activity.resources.displayMetrics.density
            val whole = (value.multiParagraph.intrinsics.maxIntrinsicWidth + unit.multiParagraph.intrinsics.maxIntrinsicWidth) / density + 6f
            assertTrue("$id's amount is whole ($whole dp in ${amount.width})", amount.width.value >= whole - 1f)
            assertFalse("$id's amount texts are whole", listOf(value, unit).overflows())
        }
        assertEquals(
            "the amounts share one edge",
            compose.onNodeWithTag("$DOOR2_COMPACT_ENTRY_TAG.caffeine.amount", useUnmergedTree = true).getUnclippedBoundsInRoot().right.value,
            compose.onNodeWithTag("$DOOR2_COMPACT_ENTRY_TAG.ashwagandha.amount", useUnmergedTree = true).getUnclippedBoundsInRoot().right.value,
            0.5f,
        )
    }

    /**
     * The iPhone's `ViewThatFits` for the last dose, decided once per deck: at 360 × 1.0 `Melatonin IR` cannot hold
     * `Last 08:10` on its line, so every compact line with a last dose carries it under the name and the two rows are one
     * height; at 412 × 1.0 both lines hold it and stay 48 dp.
     */
    @Test @Config(qualifiers = "w360dp-h800dp")
    fun aLastDoseTheDeckCannotHoldGoesUnderEveryCompactLine() {
        showDeck(listOf(clearedLine("melatonin_ir", "Melatonin IR", "Last 08:10"), clearedLine("caffeine", "Caffeine", "Last 07:30")), 1f)
        val melatonin = compose.onNodeWithTag("$DOOR2_COMPACT_ENTRY_TAG.melatonin_ir").getUnclippedBoundsInRoot()
        val caffeine = compose.onNodeWithTag("$DOOR2_COMPACT_ENTRY_TAG.caffeine").getUnclippedBoundsInRoot()
        assertEquals("one row height", melatonin.height.value, caffeine.height.value, 0.5f)
        val name = compose.onNodeWithTag("$DOOR2_COMPACT_ENTRY_TAG.caffeine.name", useUnmergedTree = true).getUnclippedBoundsInRoot()
        val last = compose.onNodeWithText("Last 07:30", useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertTrue("the last dose sits under the name", last.top >= name.bottom - 0.5.dp)
    }

    @Test @Config(qualifiers = "w412dp-h891dp")
    fun aLastDoseTheDeckCanHoldStaysOnTheLine() {
        showDeck(listOf(clearedLine("melatonin_ir", "Melatonin IR", "Last 08:10"), clearedLine("caffeine", "Caffeine", "Last 07:30")), 1f)
        for (id in listOf("melatonin_ir", "caffeine")) {
            assertEquals("$id is one 48 dp row", 48f, compose.onNodeWithTag("$DOOR2_COMPACT_ENTRY_TAG.$id").getUnclippedBoundsInRoot().height.value, 0.5f)
        }
    }

    /**
     * TalkBack opens a full on-board row as a tap does: the row's one sentence carries a button role and the click
     * action, labelled with the compound's name as the compact line's is, and performing it opens that compound once.
     */
    @Test @Config(qualifiers = "w412dp-h891dp")
    fun aFullRowOpensItsCompoundFromTalkBack() {
        val lines = lines()
        val tirzepatide = lines.single { it.id == "tirzepatide_sc" }
        assertFalse("tirzepatide keeps its full row", tirzepatide.isCompact)
        val opened = mutableListOf<String>()
        compose.setContent { GooseTheme { OnBoardDeckPage(lines) { opened += it } } }
        compose.waitForIdle()
        val row = compose.onNodeWithContentDescription(tirzepatide.spoken)
        val config = row.fetchSemanticsNode().config
        assertEquals(Role.Button, config.getOrNull(SemanticsProperties.Role))
        assertEquals(tirzepatide.name, config.getOrNull(SemanticsActions.OnClick)?.label)
        row.performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
        assertEquals(listOf("tirzepatide_sc"), opened)
    }
}
