package com.noop.ui.designsystem

import android.app.Application
import android.provider.Settings
import android.text.format.DateFormat
import androidx.compose.ui.test.junit4.createComposeRule
import com.noop.widget.DoseClock
import java.time.LocalTime
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** SHARED-007, TODAY-026, DOSES-095: with the phone on 12 hour time, pages, widgets and notifications read `21:07`. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class GooseClockOnATwelveHourPhoneTest {
    @get:Rule val compose = createComposeRule()

    @Before fun twelveHourPhone() {
        val app = RuntimeEnvironment.getApplication()
        Settings.System.putString(app.contentResolver, Settings.System.TIME_12_24, "12")
        assertFalse(DateFormat.is24HourFormat(app))
    }

    @Test fun theFormatterEveryPageUsesIsTwentyFourHour() {
        lateinit var dates: GooseDateFormats
        compose.setContent { dates = rememberGooseDateFormats() }
        compose.runOnIdle { assertEquals("21:07", dates.time(LocalTime.of(21, 7))) }
    }

    @Test fun theDosesWidgetAndNotificationsAreTwentyFourHour() {
        assertEquals("21:07", DoseClock.of(ZoneOffset.UTC).time(21L * 3_600 + 7 * 60))
    }
}
