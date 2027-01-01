package com.noop.ui.goose

import android.app.Application
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import com.noop.biohack.logicalDay
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.ui.biohack.filterCompoundsForPicker
import com.noop.ui.capture.boundEditedDoseEpochSec
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.components.GooseDatePicker
import com.noop.ui.designsystem.components.GooseTimeChoice
import com.noop.ui.designsystem.components.GooseTimePicker
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "en-rUS-w360dp-h780dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TodayDoseLoggingTest {
    init { Snapshot.sendApplyNotifications() }
    @get:Rule val ui = createComposeRule()

    @org.junit.Before
    fun use24HourClock() {
        android.provider.Settings.System.putString(
            org.robolectric.RuntimeEnvironment.getApplication().contentResolver,
            android.provider.Settings.System.TIME_12_24,
            "24",
        )
    }

    /** The Date field shows the day in the phone's own date order. */
    private fun fieldDate(day: LocalDate) = GooseDateFormats().dayMonthYear(day)

    @Test fun futureDatedSavedDoseCannotMoveFurtherAheadFromEitherPicker() {
        // An imported future-dated entry can stay put or move back, never move further into the future.
        val now = LocalDate.of(2026, 12, 4).atTime(12, 0).toEpochSecond(ZoneOffset.UTC)
        val initial = LocalDate.of(2090, 12, 4).atTime(7, 40).toEpochSecond(ZoneOffset.UTC)
        val furtherAhead = LocalDate.of(2090, 12, 5).atTime(16, 0).toEpochSecond(ZoneOffset.UTC)
        assertEquals(initial, boundEditedDoseEpochSec(furtherAhead, initial, now))

        val dateChoices = mutableListOf<LocalDate>()
        val timeChoices = mutableListOf<GooseTimeChoice>()
        ui.setContent {
            GooseTheme {
                Column(Modifier.fillMaxSize().background(GooseTheme.tokens.surfaceInstrument)) {
                    GooseDatePicker(
                        label = "Date taken",
                        day = LocalDate.of(2090, 12, 4),
                        opensAt = LocalDate.of(2090, 12, 4),
                        latest = LocalDate.of(2026, 12, 4),
                        choose = { dateChoices += it },
                    )
                    GooseTimePicker(
                        choice = GooseTimeChoice.At(initial),
                        day = LocalDate.of(2090, 12, 4),
                        today = LocalDate.of(2026, 12, 4),
                        zone = ZoneOffset.UTC,
                        now = now,
                        listedUnder = { logicalDay(Instant.ofEpochSecond(it).atZone(ZoneOffset.UTC)) },
                        change = { timeChoices += it },
                        offersNow = false,
                    )
                }
            }
        }
        // Next-day step on a future-dated entry is disabled (`date < nowDate` is false).
        ui.onNodeWithContentDescription("Next day").assertIsNotEnabled()
        // Turning the clock to 16:00 on 2090-12-04 marks the choice Ahead/Unset instead of emitting a further-future epoch.
        ui.onNodeWithContentDescription("16 hours").performSemanticsAction(SemanticsActions.OnClick)
        ui.waitForIdle()
        assertTrue(dateChoices.isEmpty())
        assertTrue(timeChoices.all { it is GooseTimeChoice.Unset })
    }

    @Test fun chooseYesterdayWithinCaptureAndFindCompoundsByTheirEverydayNames() {
        val today = LocalDate.of(2026, 12, 4)
        var selected by mutableStateOf<LocalDate?>(today)
        ui.setContent {
            var day by remember { mutableStateOf<LocalDate?>(today) }
            GooseTheme {
                Column(Modifier.fillMaxSize().background(GooseTheme.tokens.surfaceInstrument)) {
                    GooseDatePicker(
                        label = "Date taken",
                        day = day,
                        opensAt = today,
                        latest = today,
                        choose = {
                            day = it
                            selected = it
                        },
                    )
                }
            }
        }
        // GooseDatePicker configures Locale.UK ("Thursday, 3 December 2026").
        ui.onNodeWithText("3 December 2026", substring = true).performSemanticsAction(SemanticsActions.OnClick)
        ui.waitForIdle()
        assertEquals(LocalDate.of(2026, 12, 3), selected)
        val formattedDate = fieldDate(LocalDate.of(2026, 12, 3))
        assertTrue(formattedDate.contains("3"))
        assertTrue(formattedDate.contains("2026"))
        assertEquals("ethanol", filterCompoundsForPicker(ClinicalCatalog.ALL, "beer").first().id)
        assertEquals("caffeine", filterCompoundsForPicker(ClinicalCatalog.ALL, "espresso").first().id)
    }
}
