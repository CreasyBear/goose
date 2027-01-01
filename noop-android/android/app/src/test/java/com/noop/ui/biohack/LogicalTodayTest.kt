package com.noop.ui.biohack

import android.app.Application
import android.content.Intent
import androidx.compose.ui.test.junit4.createComposeRule
import java.time.Instant
import java.time.LocalDate
import java.util.TimeZone
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** TODAY-014, TODAY-015: the day the shell is on turns over while the app stays open. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LogicalTodayTest {
    @get:org.junit.Rule val sessionClock = com.noop.domain.SessionClockRule()
    @get:Rule val compose = createComposeRule()
    private val phoneZone = TimeZone.getDefault()
    private val ninth = LocalDate.of(2026, 3, 9).toEpochDay()

    @Before fun utc() = TimeZone.setDefault(TimeZone.getTimeZone("UTC"))

    @After fun restore() {
        TimeZone.setDefault(phoneZone)
    }

    @Test fun fourInTheMorningMovesTheDayWithNobodyTouchingTheApp() {
        sessionClock.pin(Instant.parse("2026-03-10T03:59:30Z"))
        var today = 0L
        val moves = mutableListOf<Pair<Long, Long>>()
        compose.setContent { today = rememberLogicalToday { held, now -> if (held != now) moves += held to now } }
        compose.runOnIdle { assertEquals(ninth, today) }

        sessionClock.pin(Instant.parse("2026-03-10T04:00:00Z"))
        compose.mainClock.advanceTimeBy(61_000)
        compose.runOnIdle {
            assertEquals(ninth + 1, today)
            assertEquals(listOf(ninth to ninth + 1), moves)
        }
    }

    @Test fun aNewTimeZoneMovesTheDayAtOnce() {
        sessionClock.pin(Instant.parse("2026-03-10T02:00:00Z"))
        var today = 0L
        compose.setContent { today = rememberLogicalToday { _, _ -> } }
        compose.runOnIdle { assertEquals(ninth, today) }

        TimeZone.setDefault(TimeZone.getTimeZone("Australia/Perth")) // 10:00 on the 10th
        RuntimeEnvironment.getApplication().sendBroadcast(Intent(Intent.ACTION_TIMEZONE_CHANGED))
        shadowOf(android.os.Looper.getMainLooper()).idle()
        compose.runOnIdle { assertEquals(ninth + 1, today) }
    }
}
