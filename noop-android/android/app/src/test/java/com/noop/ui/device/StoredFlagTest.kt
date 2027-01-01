package com.noop.ui.device

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.text.BasicText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.noop.ble.PuffinExperiment
import com.noop.prefs.NoopPrefs
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** A switch on a page follows what is stored, also when another page or a sheet changes it while this one is open. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class, qualifiers = "en-rUS-w411dp-h857dp-280dpi")
class StoredFlagTest {
    @get:Rule val ui = createComposeRule()
    private val context: Application get() = RuntimeEnvironment.getApplication()

    @Test fun aSwitchFollowsBothStoresOfSettings() {
        val elsewhere = PuffinExperiment.from(context)
        elsewhere.imuEnabled = false
        NoopPrefs.setRawDataDonationEnabled(context, false)
        val puffin = PuffinExperiment.from(context)
        ui.setContent {
            Column {
                BasicText("capture ${rememberStoredFlag { puffin.imuEnabled }}")
                BasicText("donation ${rememberStoredFlag { NoopPrefs.rawDataDonationEnabled(context) }}")
            }
        }
        ui.onNodeWithText("capture false").assertExists()
        ui.runOnIdle { elsewhere.imuEnabled = true }
        ui.waitForIdle()
        ui.onNodeWithText("capture true").assertExists()
        ui.onNodeWithText("donation false").assertExists()
        ui.runOnIdle { NoopPrefs.setRawDataDonationEnabled(context, true) }
        ui.waitForIdle()
        ui.onNodeWithText("donation true").assertExists()
    }
}
