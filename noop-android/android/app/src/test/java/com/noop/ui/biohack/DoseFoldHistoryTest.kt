package com.noop.ui.biohack

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.noop.biohack.DoseEvent
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.deletedDose
import com.noop.biohack.format.lateDose
import com.noop.biohack.format.takenSlot
import com.noop.biohack.format.useTimeButton
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.components.GooseWallTime
import com.noop.ui.journal.JournalDoses
import com.noop.ui.recovery.RecoveryRead
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "en-rUS-w360dp-h780dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DoseFoldHistoryTest {
    init { Snapshot.sendApplyNotifications() }
    @get:Rule val compose = createComposeRule()

    private val zone = ZoneId.of("America/Denver")
    private val today = LocalDate.of(2026, 11, 1)
    private val journalDay = today.minusDays(1)
    private val now = today.atTime(21, 0).atZone(zone).toEpochSecond()
    private val choice = GooseWallTime.read(today, 90, zone, now) as GooseWallTime.Twice
    private fun dose(id: String, at: Long) = DoseEvent(
        id, "caffeine", "Caffeine", 100.0, at, 5.0,
        utcOffsetSeconds = zone.rules.getOffset(Instant.ofEpochSecond(at)).totalSeconds,
    )
    private val doses = listOf(dose("a", choice.first), dose("b", choice.second))
    private fun page(id: String) = DoseFacts(
        id = "caffeine", date = journalDay, today = today, zone = zone, now = now,
        day = null, hasFailed = false, doseId = id, deletedId = null,
        reads = DosePageReads(
            all = RecoveryRead.Done(doses), injections = emptyList(), detail = RecoveryRead.NotLoaded,
            openVials = RecoveryRead.NotLoaded, vialInUse = null, hasVial = false, injectedBy = null, sites = null, program = null,
        ),
    )

    @Test fun eachAccessibleHistoryRowOpensItsOwnInstantOnThePreviousJournalDay() {
        val history = page("b")
        assertEquals(doses.reversed(), history.doses)
        val opened = mutableListOf<Pair<String, Long>>()
        compose.setContent {
            GooseTheme(reducedMotion = true) {
                Column {
                    for (dose in history.doses) DoseHistoryRow(dose, zone, today) {
                        history.openHistoryDose(dose) { id, day -> opened.add(id to day) }
                    }
                }
            }
        }
        for ((dose, ordinal) in doses.zip(listOf("first", "second"))) {
            val title = "Sun 1 Nov, 01:30 (the $ordinal time)"
            compose.onNodeWithText(title).assertIsDisplayed().performClick()
            compose.runOnIdle { assertEquals(dose.id to journalDay.toEpochDay(), opened.last()) }
            val detail = page(opened.last().first)
            val selected = requireNotNull(detail.open)
            assertEquals(dose, selected)
            assertEquals(title, detail.time(selected))
        }
        assertEquals(2, opened.size)
    }

    @Test fun calendarLateDoseAndActionsAgreeWithThePicker() {
        for ((dose, ordinal) in doses.zip(listOf("first", "second"))) {
            val at = dose.takenAtEpochSec
            val offset = dose.utcOffsetSeconds
            val amount = JournalDoses.amount(dose)
            val clock = "01:30 (the $ordinal time)"
            val title = "Sun 1 Nov, $clock"
            assertEquals("Use $title", GooseFormatter.useTimeButton(GooseFormatter.doseDateTime(at, zone, today)))
            assertEquals("$clock, 100 mg", GooseFormatter.takenSlot(at, amount, null, zone, offset))
            assertEquals("$clock, due 01:00, 100 mg", GooseFormatter.lateDose(at, at - 1800, amount, zone, offset))
            assertEquals("Deleted 100 mg Caffeine, $title", GooseFormatter.deletedDose(amount, "Caffeine", at, zone, today, offset))
        }
    }

    @Test fun theOtherOffsetsClockIsNotAnotherOccurrenceOfTheSameInstant() {
        // At the later instant the earlier offset reads 02:30. There is no recorded location.
        val travelled = doses.last().copy(utcOffsetSeconds = doses.first().utcOffsetSeconds)
        val at = travelled.takenAtEpochSec
        assertEquals("Sun 1 Nov, 02:30 local time", page(travelled.id).time(travelled))
        assertEquals(
            "02:30, due 02:00, 100 mg",
            GooseFormatter.lateDose(at, at - 1800, JournalDoses.amount(travelled), zone, travelled.utcOffsetSeconds),
        )
    }
}
