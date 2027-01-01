package com.noop.ui.sleep

import android.app.Application
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseMissing
import com.noop.core.CoreSleepDebt
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.components.GooseNightStageKind
import com.noop.ui.designsystem.components.GooseShown
import com.noop.ui.recovery.RecoveryRead
import com.noop.ui.trends.GooseBaselines
import java.time.LocalDate
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What the page of the nights says for what the core answers. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w412dp-h915dp-mdpi")
class SleepHistoryPageTest {
    @get:Rule val compose = createComposeRule()
    private val today = LocalDate.of(2026, 12, 22)

    private fun held(mean: Double?, nights: Int = 7, needed: Int = 4) = SleepHistoryRead.Held(GooseBaselines.CoreMean(mean, needed = needed), nights)

    private fun ledger(balance: Double) = CoreSleepDebt.Ledger(
        nightCount = 12, onTarget = balance > -30, isDebt = balance < 0, deltas = emptyList(), headline = "", tag = "", read = "", balanceText = "",
        needText = "", tone = "", balanceMin = balance, needMin = 480.0,
    )

    private fun read(nights: List<SleepHistoryRead.Night>, debt: CoreSleepDebt.Answer): SleepHistoryRead {
        val span = SleepHistoryRead.Span(
            asleep = SleepSpan(GooseBaselines.CoreMean(419.0, needed = 4), averaged = 7, importedBeside = 0, leftOut = 0),
            stages = GooseNightStageKind.entries.associateWith { held(80.0) }, performance = held(null, nights = 2),
        )
        return SleepHistoryRead(
            nights = nights, spans = SleepHistoryRead.RANGES.associateWith { span }, needed = 480.0, debt = debt, last = null, usualBed = 23 * 60,
            usualUp = null, nightsWithHours = 5, nightsForUsual = 7, consistency = 84.4, recorded = 85, firstNight = LocalDate.of(2026, 9, 24),
        )
    }

    private val nights = (6 downTo 0).map { SleepHistoryRead.Night(today.minusDays(it.toLong()), asleep = 400.0 + it, performance = 83.0 + it) }

    /** SLEEP-030 and 031: a debt is a length, nothing owed is 0, and without a figure the core's own words say why. */
    @Test fun aSleepDebtIsWhatTheCoreSaysOrWhyThereIsNone() {
        fun answer(ledger: CoreSleepDebt.Ledger?) = CoreSleepDebt.Answer(ledger, 480.0, true, "Too few nights", "")
        assertEquals(GooseShown.Value(GooseFormatter.duration(95.0)), SleepWords.debt(answer(ledger(-95.0))))
        assertEquals(GooseShown.Value(GooseFormatter.duration(0.0)), SleepWords.debt(answer(ledger(40.0))))
        assertNull(SleepWords.debt(answer(null)))
    }

    /** A night that is still arriving is no figure, and neither is a day without one. */
    @Test fun aNightSaysWhatItIs() {
        assertEquals(GooseShown.Value(GooseFormatter.duration(400.0)), SleepWords.shown(nights.last()))
        assertEquals(GooseShown.Missing(GooseMissing.Settling), SleepWords.shown(nights.last().copy(isOpen = true)))
        assertEquals(GooseShown.Missing(GooseMissing.NoSleep), SleepWords.shown(nights.last().copy(asleep = null)))
        assertEquals(GooseShown.Missing(GooseMissing.TooFewNights(2, 4)), SleepWords.average(held(null, nights = 2), GooseFormatter::percent))
    }

    @Test fun aRowOpensItsOwnNight() {
        val opened = mutableListOf<LocalDate>()
        val page = SleepHistoryPageData(today, today, ZoneOffset.UTC, RecoveryRead.Done(read(nights, CoreSleepDebt.Answer(null, 480.0, true, "Too few nights", ""))))
        compose.setContent { GooseTheme { SleepHistoryPage(page, SleepHistoryActions(openNight = { opened += it })) } }
        val list = compose.onNode(hasScrollToNodeAction())
        list.performScrollToNode(hasText("Too few nights"))
        list.performScrollToNode(hasText("23:00"))
        val row = hasText("Sun 20 Dec") and hasClickAction()
        list.performScrollToNode(row)
        compose.onNode(row).performClick()
        assertEquals(listOf(today.minusDays(2)), opened)
    }

    @Test fun aReadThatFailedSaysSoAndIsNotEmpty() {
        var tries = 0
        compose.setContent {
            GooseTheme {
                SleepHistoryPage(SleepHistoryPageData(today, today, ZoneOffset.UTC, RecoveryRead.NotLoaded), SleepHistoryActions(retry = { tries++ }))
            }
        }
        compose.onNodeWithText("The nights did not load").assertIsDisplayed()
        compose.onAllNodesWithText("No sleep found").assertCountEquals(0)
        compose.onAllNodesWithText("Try again").onFirst().performClick()
        assertEquals(1, tries)
    }
}
