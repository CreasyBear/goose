package com.noop.ui.device

import android.app.Application
import com.noop.prefs.NoopPrefs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** B5: the Strap Hub battery forecast follows the stored pref live; B8: a refused ECG write says why. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class StrapHubBatteryAndEcgTest {

    @Test fun theForecastShowsTheStoredPrefWhenBatteryAlertsComeOnAfterStart() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        NoopPrefs.setPredictiveBatteryAlerts(ctx, true)
        val alerts = MutableStateFlow(false)
        val forecast = batteryForecastFlow(ctx, alerts)
        assertEquals(BatteryForecastState(enabled = false, checked = false), forecast.first())
        // Battery alerts turned on after the screen started: the switch shows the stored forecast, not a stale seed.
        alerts.value = true
        assertEquals(BatteryForecastState(enabled = true, checked = true), forecast.first())
        NoopPrefs.setPredictiveBatteryAlerts(ctx, false)
        assertEquals(BatteryForecastState(enabled = true, checked = false), forecast.first())
    }

    @Test fun aRefusedEcgWriteSaysWhyInPlainWordsAndAWriteThatWentOutSaysNothing() {
        val marker = "===== current app session ====="
        val writing = "10:00:00  ECG gate (#891): writing enable_raw_data_w_ecg='1' via SET_DEVICE_CONFIG_VALUE(119) on an attested MG; the ack — read-back follows."
        assertEquals("Not sent: connect and bond the strap first",
            ecgNotSentReason(listOf(marker, "10:00:01  ECG gate (#891): connect and bond a 5/MG strap first — ignored.")))
        assertEquals("Not sent: ECG raw data is off in Experimental settings",
            ecgNotSentReason(listOf(marker, "10:00:01  ECG gate (#891): the experiment is off — enable it in Settings → Experimental first.")))
        assertEquals("Not sent: the strap's current settings have not been saved yet, so nothing could be undone",
            ecgNotSentReason(listOf(marker, writing, "10:00:01  send(SET_DEVICE_CONFIG) refused by MgCommandGate at enqueue — baseline-snapshot-missing:119")))
        assertEquals("Not sent: turn on Strap setting writes in Diagnostics",
            ecgNotSentReason(listOf(marker, writing, "10:00:01  drainWriteQueue: dropped SET_DEVICE_CONFIG at dispatch — consent-not-armed:119")))
        assertNull(ecgNotSentReason(listOf(marker, writing)))
        assertNull("an earlier run's refusal is not this session's",
            ecgNotSentReason(listOf("09:00:01  ECG gate (#891): connect and bond a 5/MG strap first — ignored.", marker)))
    }

    @Test fun aBroadcastHrRefusalNeverShowsUnderTheEcgRow() {
        val marker = "===== current app session ====="
        // The ECG write went out; later a Broadcast HR 119 write was refused at the gate.
        val lines = listOf(marker,
            "10:00:00  ECG gate (#891): writing enable_raw_data_w_ecg='1' via SET_DEVICE_CONFIG_VALUE(119); read-back follows.",
            "10:05:00  Broadcast HR: write whoop_live_hr_in_adv_ind_pkt=1 via SET_DEVICE_CONFIG_VALUE(119)",
            "10:05:01  send(SET_DEVICE_CONFIG) refused by MgCommandGate at enqueue — consent-not-armed:119")
        assertNull(ecgNotSentReason(lines))
    }

    @Test fun noGateCodeReachesThePerson() {
        for (code in listOf("baseline-snapshot-missing:119", "consent-not-armed:119", "persistent-consent-not-armed:119",
            "encrypted-bond-required:119", "stale-link-generation:3->4", "something-new:119")) {
            val words = ecgRefusalWords(code)
            assertFalse("$code leaked as $words", Regex("""[a-z]+-[a-z]+|:\d""").containsMatchIn(words))
        }
    }
}
