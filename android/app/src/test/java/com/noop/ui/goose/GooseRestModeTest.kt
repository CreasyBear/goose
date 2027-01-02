package com.noop.ui.goose

import com.noop.ui.recovery.*
import com.noop.ui.strain.*
import com.noop.ui.recovery.GooseRestMode
import android.content.ContextWrapper
import android.content.res.Resources
import android.app.Application
import android.app.NotificationManager
import com.noop.notif.IllnessAlertNotifier
import com.noop.prefs.NoopPrefs
import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class GooseRestModeTest {
    private val app get() = RuntimeEnvironment.getApplication() as Application
    private val prefs get() = NoopPrefs.of(app)

    @Test fun manualAndBoundedWindowsSurviveReopenAndExpireAtBoundary() {
        GooseRestMode(prefs).set(RestWindow(100))
        assertTrue(GooseRestMode(prefs).read()!!.active(10000))
        GooseRestMode(prefs).set(RestWindow(100, 200))
        assertTrue(GooseRestMode(prefs).read()!!.active(199))
        assertFalse(GooseRestMode(prefs).read()!!.active(200))
        GooseRestMode(prefs).set(null)
        assertFalse(prefs.contains(GooseRestMode.KEY))
    }

    @Test fun malformedOrUnsupportedValuesAreOff() {
        for (bad in listOf("x", """{"version":1,"activatedAtEpochMs":1} trailing""",
            """{"version":1,"activatedAtEpochMs":1,"activatedAtEpochMs":2}""",
            """{"version":1,activatedAtEpochMs:1}""", """{"version":1,"activatedAtEpochMs":1,}""", """{"version":2,"activatedAtEpochMs":1}""",
            """{"version":1,"activatedAtEpochMs":"1"}""", """{"version":1,"activatedAtEpochMs":2,"expiresAtEpochMs":1}""")) {
            prefs.edit().putString(GooseRestMode.KEY, bad).commit()
            assertNull(GooseRestMode(prefs).read())
        }
        prefs.edit().putBoolean(GooseRestMode.KEY, true).commit()
        assertNull(GooseRestMode(prefs).read())
    }

    @Test fun startupUsesNativeWindowAndDisableClosesItWithoutLocalState() {
        com.noop.core.CoreRuntime.resetScopeForTest(started = true, activeId = "fixture")
        try {
            var closed = false
            val mode = GooseRestMode(prefs, available = { true }) { op, args ->
                if (op == "restMode.latest") {
                    org.json.JSONObject().put("version", 1).put("startDay", "2025-01-01")
                        .put("activatedAtEpochMs", 1000L).put("deviceToken", args.getString("deviceToken"))
                        .apply { if (closed) put("expiresAtEpochMs", 5000L) }.toString()
                } else {
                    assertEquals("restMode.close", op)
                    assertEquals(1, args.length())
                    assertEquals(64, args.getString("deviceToken").length)
                    closed = true
                    """{"ok":true}"""
                }
            }
            for (bad in listOf(true, "{", """{"version":1,"activatedAtEpochMs":42}""")) {
                val edit = prefs.edit()
                if (bad is Boolean) edit.putBoolean(GooseRestMode.KEY, bad) else edit.putString(GooseRestMode.KEY, bad.toString())
                edit.commit()
                assertTrue(mode.sync(null, adoptLegacy = true))
                assertEquals(RestWindow(1000L), mode.read())
                assertFalse(closed)
            }
            prefs.edit().remove(GooseRestMode.KEY).commit()
            assertTrue(mode.sync(null))
            assertTrue(closed)
            assertFalse(mode.read()!!.active(System.currentTimeMillis()))
            // RECOVERY-029: the period that has ended still covers its own days.
            assertEquals(RestWindow(1000L, 5000L), mode.read())
        } finally { com.noop.core.CoreRuntime.resetScopeForTest() }
    }

    @Test fun syncingFutureRecordCachesCurrentlyActiveNativeWindow() {
        com.noop.core.CoreRuntime.resetScopeForTest(started = true, activeId = "fixture")
        try {
            val now = System.currentTimeMillis()
            val mode = GooseRestMode(prefs, available = { true }) { op, args ->
                when (op) {
                    "restMode.sync" -> """{"ok":true}"""
                    "restMode.latest" -> org.json.JSONObject().put("deviceToken", args.getString("deviceToken"))
                        .put("version", 1).put("activatedAtEpochMs", now - 1000).put("startDay", LocalDate.now().toString()).toString()
                    else -> error("Unexpected operation")
                }
            }
            assertTrue(mode.sync(RestWindow(now + 172_800_000)))
            assertEquals(RestWindow(now - 1000), mode.read())
        } finally { com.noop.core.CoreRuntime.resetScopeForTest() }
    }

    @Test fun disableAfterClockRollbackNeverTargetsTheFuturePreference() {
        com.noop.core.CoreRuntime.resetScopeForTest(started = true, activeId = "fixture")
        try {
            val calls = mutableListOf<String>()
            val mode = GooseRestMode(prefs, available = { true }) { op, args ->
                calls.add(op)
                assertEquals(setOf("deviceToken"), args.keys().asSequence().toSet())
                """{"ok":true}"""
            }
            val now = System.currentTimeMillis()
            val future = now + 2 * 86_400_000
            for (expiry in listOf(null, future + 1000)) {
                mode.set(RestWindow(future, expiry))
                assertFalse(mode.read()!!.active(now))
                assertTrue(mode.sync(null))
                assertNull(mode.read())
            }
            assertEquals(listOf("restMode.close", "restMode.latest", "restMode.close", "restMode.latest"), calls)
        } finally { com.noop.core.CoreRuntime.resetScopeForTest() }
    }

    @Test fun mutedRaiseRecordsTransitionAndDayWithoutPosting() {
        GooseRestMode(prefs).set(RestWindow(1))
        IllnessAlertNotifier.onEvaluated(app, null)
        IllnessAlertNotifier.onEvaluated(app, "Synthetic signal")
        assertEquals(true, NoopPrefs.illnessWasRaised(app))
        assertEquals(LocalDate.now().toString(), NoopPrefs.illnessLastNotifiedDay(app))
        assertTrue(app.getSystemService(NotificationManager::class.java).activeNotifications.isEmpty())
        GooseRestMode(prefs).set(null)
        IllnessAlertNotifier.onEvaluated(app, null)
        assertEquals(false, NoopPrefs.illnessWasRaised(app))
        IllnessAlertNotifier.onEvaluated(app, "Synthetic signal")
        assertTrue(app.getSystemService(NotificationManager::class.java).activeNotifications.isEmpty())
    }

    @Test fun osDisabledDuringRestModeUpdatesEdgeButDoesNotConsumeDay() {
        // The offline JVM variant has platform resources only. Supply the single app string this notification uses.
        val testResources = object : Resources(app.assets, app.resources.displayMetrics, app.resources.configuration) {
            override fun getString(id: Int): String =
                if (id == com.noop.R.string.illness_alert_title) "Sample alert" else super.getString(id)
        }
        val context = object : ContextWrapper(app) {
            override fun getResources(): Resources = testResources
        }
        val manager = app.getSystemService(NotificationManager::class.java)
        val shadow = org.robolectric.Shadows.shadowOf(manager)
        shadow.setNotificationsEnabled(false)
        GooseRestMode(prefs).set(RestWindow(1))
        IllnessAlertNotifier.onEvaluated(context, null)
        IllnessAlertNotifier.onEvaluated(context, "Sample")
        assertEquals(true, NoopPrefs.illnessWasRaised(app))
        assertNull(NoopPrefs.illnessLastNotifiedDay(app))
        shadow.setNotificationsEnabled(true)
        GooseRestMode(prefs).set(null)
        IllnessAlertNotifier.onEvaluated(context, null)
        IllnessAlertNotifier.onEvaluated(context, "Sample")
        assertEquals(LocalDate.now().toString(), NoopPrefs.illnessLastNotifiedDay(app))
        assertEquals(1, manager.activeNotifications.size)
    }
}
