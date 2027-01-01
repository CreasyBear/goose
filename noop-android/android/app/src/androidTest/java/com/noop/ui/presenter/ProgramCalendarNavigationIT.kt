package com.noop.ui.presenter

import android.content.Context
import android.content.ContextWrapper
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.runComposeUiTest
import com.noop.biohack.PkProgram
import com.noop.biohack.ProgramKind
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.TitrationStep
import com.noop.domain.GooseSessionClocks
import com.noop.ui.biohack.SupplyLinks
import com.noop.ui.biohack.SupplyPage
import com.noop.ui.biohack.SupplyPages
import com.noop.ui.designsystem.GooseTheme
import java.time.LocalDate
import java.time.YearMonth
import org.junit.Assert.assertEquals
import org.junit.Test

/** Tap the real Related row and read the resulting marks and slots in a disposable Sample journal. */
@OptIn(ExperimentalTestApi::class)
class ProgramCalendarNavigationIT {
    @Test fun namedProgramOpensItsCalendarAndBackReturnsToDetail() = checkCalendar("course")

    @Test fun standaloneOpensItsScheduleCalendarAndBackReturnsToDetail() = checkCalendar("single")

    @Test fun directJournalCalendarStartsWithAllPrograms() = checkCalendar(null)

    @Test fun missingProgramDoesNotOpenTheStandaloneScheduleWithItsId() =
        checkCalendar(null, fromMissingProgram = true)

    private fun checkCalendar(id: String?, fromMissingProgram: Boolean = false) = SampleCalendarIT().inJournal { app, store ->
        val zone = GooseSessionClocks.current().capture().zone
        val start = LocalDate.of(2026, 12, 12)
        val evening = DoseSchedule(
            "member", ClinicalCatalog.L_THEANINE.id, start.atTime(22, 0).atZone(zone).toEpochSecond(),
            steps = listOf(TitrationStep(0, DoseQuantity(100.0, DoseUnit.MG), 24.0, 30, targetLocalMin = 1320)),
            programId = "course", startDayIso = start.toString(),
        )
        store.upsertProgram(PkProgram("course", "Evening course", ProgramKind.STACK, start.toString(), timezoneId = zone.id))
        store.upsertSchedule(evening)
        store.upsertSchedule(evening.copy(id = "single", compoundId = ClinicalCatalog.CAFFEINE.id, programId = null))
        val before = store.listSchedules()
        val all = SupplyReads.calendar(app, zone, YearMonth.from(start), null).state.details
        val slots = all.slots.filter { it.day == start }
        assertEquals(2, slots.size)
        val from = when {
            fromMissingProgram -> SupplyPage.ProgramCalendar.of("single")
            id == null -> SupplyPage.Calendar.name
            else -> SupplyPage.Program.of(id)
        }
        val trail = mutableStateOf(listOf(from))
        val links = SupplyLinks(
            log = { _, _ -> error("Unexpected log") }, logRecipe = null, program = { _, _ -> error("Unexpected edit") },
            openDay = {}, openDose = { _, _ -> }, openCompound = {},
        )
        runComposeUiTest(effectContext = GooseSessionClocks.element()) {
            setContent {
                val host = LocalContext.current
                val context = remember(host) {
                    object : ContextWrapper(host) { override fun getApplicationContext(): Context = app }
                }
                CompositionLocalProvider(LocalContext provides context) {
                    GooseTheme { SupplyPages(trail.value, { trail.value = it }, links) }
                }
            }
            fun awaitDetail() = waitUntil(10_000) { onAllNodesWithTag("program.dose").fetchSemanticsNodes().isNotEmpty() }
            fun awaitMarks() = waitUntil(10_000) {
                onAllNodesWithContentDescription("Sat 12 Dec, ", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            if (fromMissingProgram) {
                waitUntil(10_000) { onAllNodesWithText("This program is unavailable").fetchSemanticsNodes().isNotEmpty() }
                onNodeWithContentDescription("Program, All programs").assertDoesNotExist()
                onNodeWithContentDescription("Sat 12 Dec, 1 missed").assertDoesNotExist()
                onNodeWithContentDescription("Sat 12 Dec, 2 missed").assertDoesNotExist()
                onNodeWithContentDescription("Program, Unavailable").performClick()
                onNodeWithText("All programs").performClick()
            } else if (id != null) {
                awaitDetail()
                onNode(hasScrollToIndexAction()).performScrollToNode(hasTestTag("program.calendar"))
                onNodeWithTag("program.calendar").performClick()
                awaitMarks()
                val expected = all.programs.single { it.id == id }
                assertEquals(id == "course", expected.isProgram)
                val filter = onNodeWithContentDescription("Program, ${expected.title}")
                filter.assertExists()
                onNodeWithContentDescription("Sat 12 Dec, 1 missed").performClick()
                val slot = slots.single { if (expected.isProgram) it.programId == id else it.scheduleId == id }
                onNode(hasScrollToIndexAction()).performScrollToNode(hasTestTag("dosesCalendar.slot.${slot.slotKey}"))
                onNodeWithTag("dosesCalendar.slot.${slots.single { it != slot }.slotKey}").assertDoesNotExist()
                onNode(hasScrollToIndexAction()).performScrollToIndex(0)
                filter.performClick()
                onNodeWithText("All programs").performClick()
            }
            waitUntil(10_000) { onAllNodesWithContentDescription("Sat 12 Dec, 2 missed").fetchSemanticsNodes().isNotEmpty() }
            onNodeWithContentDescription("Program, All programs").assertExists()
            if (id != null) {
                onNodeWithContentDescription("Sat 12 Dec, 2 missed").assertIsSelected()
                onNodeWithContentDescription("Back").performClick()
                runOnIdle { assertEquals(listOf(from), trail.value) }
                waitUntil(10_000) {
                    onAllNodesWithTag("program.calendar").fetchSemanticsNodes().isNotEmpty() ||
                        onAllNodesWithTag("program.dose").fetchSemanticsNodes().isNotEmpty()
                }
                onNode(hasScrollToIndexAction()).performScrollToNode(hasTestTag("program.calendar"))
                onNodeWithTag("program.calendar").performClick()
                awaitMarks()
                onNodeWithContentDescription("Sat 12 Dec, 1 missed").assertExists()
            }
        }
        assertEquals(before, store.listSchedules())
    }
}
