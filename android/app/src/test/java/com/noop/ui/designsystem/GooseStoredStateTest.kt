package com.noop.ui.designsystem

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.os.PowerManager
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import com.noop.prefs.NoopPrefs
import com.noop.prefs.TemperatureUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/**
 * The stored temperature unit is on the first frame (no flash of the other unit), and Battery Saver is held in state
 * that its broadcast updates, so no composition makes a binder call for either.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class GooseStoredStateTest {
    init {
        Snapshot.sendApplyNotifications()
    }

    @get:Rule val compose = createComposeRule()

    private val app: Context get() = ApplicationProvider.getApplicationContext()

    @org.junit.Before
    fun drainBefore() {
        compose.mainClock.autoAdvance = true
        Snapshot.sendApplyNotifications()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    @After
    fun tearDown() {
        compose.mainClock.autoAdvance = true
        NoopPrefs.setTemperatureUnit(app, null)
        Shadows.shadowOf(app.getSystemService(Context.POWER_SERVICE) as PowerManager).setIsPowerSaveMode(false)
        Snapshot.sendApplyNotifications()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun theFirstFrameShowsTheStoredUnit() {
        NoopPrefs.setTemperatureUnit(app, TemperatureUnit.FAHRENHEIT)
        val seen = mutableListOf<TemperatureUnit>()
        compose.mainClock.autoAdvance = false
        try {
            compose.setContent {
                val unit = rememberStoredTemperatureUnit()
                SideEffect { seen += unit }
            }
            compose.mainClock.advanceTimeBy(100L)
            compose.waitForIdle()
            assertEquals("the first composition already has the stored unit", TemperatureUnit.FAHRENHEIT, seen.first())
            assertTrue("and it never shows the other one", seen.all { it == TemperatureUnit.FAHRENHEIT })
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.waitForIdle()
        Snapshot.sendApplyNotifications()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun batterySaverFollowsItsBroadcast() {
        val power = Shadows.shadowOf(app.getSystemService(Context.POWER_SERVICE) as PowerManager)
        power.setIsPowerSaveMode(false)
        var saver: Boolean? = null
        compose.setContent {
            // Read during composition so the broadcast's write recomposes this content; record it after.
            val on = rememberBatterySaverOn().value
            SideEffect { saver = on }
        }
        compose.waitForIdle()
        assertFalse(requireNotNull(saver))

        power.setIsPowerSaveMode(true)
        compose.runOnIdle { app.sendBroadcast(Intent(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)) }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        compose.waitForIdle()
        assertTrue("Battery Saver on reaches the state", requireNotNull(saver))

        power.setIsPowerSaveMode(false)
        compose.runOnIdle { app.sendBroadcast(Intent(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)) }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        compose.waitForIdle()
        assertFalse("and off again", requireNotNull(saver))
    }
}
