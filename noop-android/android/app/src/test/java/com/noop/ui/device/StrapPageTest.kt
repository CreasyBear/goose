package com.noop.ui.device

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.noop.analytics.BatteryEstimator
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.tellStrap
import com.noop.biohack.format.tellStrapButton
import com.noop.biohack.format.tellStrapNotOffered
import com.noop.biohack.format.tellStrapNow
import com.noop.biohack.format.tellStrapQuestion
import com.noop.ble.StrapClockSet
import com.noop.core.CoreUserInputs
import com.noop.data.GoldenFixtureBoot
import com.noop.prefs.NoopPrefs
import com.noop.prefs.StrapMemoryChoice
import com.noop.sample.NOT_IN_SAMPLE
import com.noop.sample.SampleContext
import com.noop.ui.designsystem.GooseTheme
import java.io.IOException
import java.util.concurrent.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** What the Strap page works out for itself: the charge since it was charged, the strap-memory opt-in, and the words for the strap's clock. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class, qualifiers = "en-rUS-w411dp-h857dp-280dpi")
class StrapPageTest {
    init {
        Snapshot.sendApplyNotifications()
    }

    @get:Rule val ui = createComposeRule()

    private val context: Application get() = RuntimeEnvironment.getApplication()
    private var priorOffered: Boolean = true

    @Before fun resetPrefs() {
        priorOffered = NoopPrefs.historyAckOffered
        NoopPrefs.historyAckOffered = true
        GoldenFixtureBoot.processNameOverride = null
        NoopPrefs.of(context).edit().clear().commit()
    }

    @After fun restoreState() {
        GoldenFixtureBoot.processNameOverride = null
        NoopPrefs.historyAckOffered = priorOffered
        NoopPrefs.of(context).edit().clear().commit()
    }
    private val hour = 3_600L
    private fun battery(vararg charges: Pair<Long, Double>) =
        StrapBattery.of(charges.map { StrapCharge(it.first, it.second) }, BatteryEstimator.ratedLifeHoursWhoop5,
            now = charges.maxOfOrNull { it.first } ?: 0L, isCharging = false)

    @Test fun correctionsWinAndFutureAndStaleMeasurementsCannotPredictCharge() {
        val charges = listOf(StrapCharge(0, 25.0), StrapCharge(hour, 55.0), StrapCharge(hour, 60.0),
            StrapCharge(hour, 101.0), StrapCharge(hour * 2, 99.0))
        val fresh = StrapBattery.of(charges, 108.0, now = hour, isCharging = false)!!
        assertEquals(60.0, fresh.level, 0.0)
        assertEquals(StrapBattery.Charged(hour, 25.0), fresh.charged)
        assertNotNull(fresh.estimate)
        val stale = StrapBattery.of(charges, 108.0, now = 16 * 24 * hour, isCharging = false)!!
        assertNull(stale.estimate)
        assertNull(stale.line.series.estimatedFrom)
        assertNull(StrapBattery.of(charges.drop(1), 108.0, now = 0, isCharging = false))
    }

    @Test fun theChargeBeginsWhereItLastWentDown() {
        val battery = battery(0L to 30.0, 10 * hour to 22.0, 11 * hour to 60.0, 12 * hour to 100.0, 36 * hour to 90.0)
        assertNotNull(battery)
        assertEquals(StrapBattery.Charged(12 * hour, from = 22.0), battery!!.charged)
        assertEquals(36 * hour, battery.readAt)
        assertEquals(12 * hour, battery.line.start)
    }

    @Test fun nothingIsSaidOfAChargeNobodySaw() {
        assertNull(battery())
        assertNull(battery(0L to 80.0, hour to 79.0)!!.charged)
        assertEquals(StrapBattery.Charged(0L, from = null), battery(0L to 100.0, hour to 99.0)!!.charged)
    }

    @Test fun theLineGoesOnAfterNowAndNeverPastEmpty() {
        val battery = battery(0L to 100.0, 24 * hour to 90.0)!!
        val now = 24 * hour
        val line = battery.line
        assertEquals(now, line.series.estimatedFrom)
        assertTrue(line.end > now)
        assertTrue(line.series.readings.all { it.value!! >= 0 })
        assertTrue(line.value(line.end - hour)!! < 90.0)
        val charging = StrapBattery.of(listOf(StrapCharge(0, 100.0), StrapCharge(now, 90.0)),
            BatteryEstimator.ratedLifeHoursWhoop5, now, isCharging = true)!!.line
        assertNull(charging.series.estimatedFrom)
        assertEquals(2, charging.series.readings.size)
    }

    @Test fun theClockIsInStepOnlyWhenTheStrapSaidSo() {
        assertEquals("Not in step", clockWords(asks = true, set = null, link = null))
        assertEquals("Not known", clockWords(asks = false, set = StrapClockSet(atSec = 1, differenceSec = 40, byUser = false), link = null))
    }

    @Test fun aWriteThatTheStoreStoppedDidNotGoThrough() = runBlocking {
        assertTrue(wentThrough { })
        assertFalse(wentThrough { throw IOException("synthetic") })
        assertFalse(wentThrough { throw CoreUserInputs.RestartRequired() })
    }

    @Test fun aPageThatIsClosedStopsTheWrite() {
        assertThrows(CancellationException::class.java) { runBlocking { wentThrough { throw CancellationException("closed") } } }
    }

    @Test fun strapMemoryPromptDefaultsToNoAndUpdatesNoopPrefsCleanlyAcrossStrapHubAndSetup() {
        assertTrue(NoopPrefs.historyAckOffered)
        assertEquals(StrapMemoryChoice.NOT_ASKED, NoopPrefs.strapMemoryChoice(context))
        assertFalse(NoopPrefs.historyAckEnabled(context))

        ui.setContent {
            var asks by remember { mutableStateOf(false) }
            GooseTheme {
                GooseQuestionOver(
                    question = if (asks) {
                        historyAckQuestion(answer = { NoopPrefs.setHistoryAckEnabled(context, it) }) { asks = false }
                    } else null,
                ) {
                    Column {
                        if (rememberStrapMemoryChoice() == StrapMemoryChoice.NOT_ASKED) {
                            StrapMemoryPromptCard()
                        }
                        TellStrapSettingRow { asks = true }
                    }
                }
            }
        }
        ui.waitForIdle()

        // Rendering the unanswered prompt keeps preference NOT_ASKED / false and never shows the dead-end unoffered line.
        ui.onNodeWithTag(STRAP_MEMORY_CARD_TAG).assertExists()
        ui.onNodeWithText(GooseFormatter.tellStrapQuestion()).assertExists()
        ui.onNodeWithText(GooseFormatter.tellStrapNotOffered()).assertDoesNotExist()
        ui.onNodeWithText(GooseFormatter.tellStrapNow(on = false)).assertExists()
        assertEquals(StrapMemoryChoice.NOT_ASKED, NoopPrefs.strapMemoryChoice(context))
        assertFalse(NoopPrefs.historyAckEnabled(context))

        // Choosing default No ("Leave off") persists OFF (false) and dismisses the prompt card.
        ui.onNodeWithText(GooseFormatter.tellStrapButton(on = false)).performClick()
        ui.waitForIdle()
        assertEquals(StrapMemoryChoice.OFF, NoopPrefs.strapMemoryChoice(context))
        assertFalse(NoopPrefs.historyAckEnabled(context))
        ui.onNodeWithTag(STRAP_MEMORY_CARD_TAG).assertDoesNotExist()
        ui.onNode(isToggleable()).assertIsOff()

        // Tapping the Strap Hub / Setup toggle ON asks for confirmation first; "Leave off" keeps it OFF.
        ui.onNode(isToggleable()).performClick()
        ui.mainClock.advanceTimeBy(400L)
        ui.waitForIdle()
        assertFalse("confirmation gate holds ACK off until confirmed", NoopPrefs.historyAckEnabled(context))
        ui.onNodeWithText(GooseFormatter.tellStrapButton(on = false)).performClick()
        ui.waitForIdle()
        assertFalse(NoopPrefs.historyAckEnabled(context))

        // Confirming "Turn on" persists ON (true) and updates the visible detail copy; tapping again turns OFF at once.
        ui.onNode(isToggleable()).performClick()
        ui.mainClock.advanceTimeBy(400L)
        ui.waitForIdle()
        ui.onNodeWithText(GooseFormatter.tellStrapButton(on = true)).performClick()
        ui.waitForIdle()
        assertEquals(StrapMemoryChoice.ON, NoopPrefs.strapMemoryChoice(context))
        assertTrue(NoopPrefs.historyAckEnabled(context))
        ui.onNode(isToggleable()).assertIsOn()
        ui.onNodeWithText(GooseFormatter.tellStrapNow(on = true)).assertExists()

        ui.onNode(isToggleable()).performClick()
        ui.waitForIdle()
        assertEquals(StrapMemoryChoice.OFF, NoopPrefs.strapMemoryChoice(context))
        assertFalse(NoopPrefs.historyAckEnabled(context))
        ui.onNode(isToggleable()).assertIsOff()
    }

    @Test fun sampleModeFencesStrapHubToggleAndForgetConfirmationWarnsAboutStrapAlarm() {
        val question = forgetQuestion(name = "WHOOP 5.0", forget = {}, close = {})
        assertTrue(question.sentences.contains(FORGET_STRAP_ALARM_WARNING))

        NoopPrefs.setHistoryAckEnabled(context, true)
        assertTrue(NoopPrefs.historyAckEnabled(context))

        GoldenFixtureBoot.processNameOverride = "com.noop" + SampleContext.PROCESS_SUFFIX
        ui.setContent {
            GooseTheme {
                Column {
                    StrapMemoryPromptCard()
                    TellStrapSettingRow {}
                }
            }
        }
        ui.waitForIdle()
        ui.onNodeWithText(GooseFormatter.tellStrap()).assertExists()
        ui.onNodeWithText(NOT_IN_SAMPLE).assertExists()
        ui.onNodeWithText(GooseFormatter.tellStrapButton(on = false)).performClick()
        ui.waitForIdle()

        GoldenFixtureBoot.processNameOverride = null
        assertTrue("Sample mode UI tap must leave live preference untouched", NoopPrefs.historyAckEnabled(context))
    }
}
