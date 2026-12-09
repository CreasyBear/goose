package com.noop.ui.biohack

import android.Manifest
import android.app.Application
import com.noop.widget.DoseLoopPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/**
 * B2, never ambush: reminders stay off until the wearer answers once on their first schedule; the answer is stored
 * either way, and only a yes on Android 13+ asks for the notification permission.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class DoseReminderAnswerTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()

    @Before
    fun unanswered() {
        app.getSharedPreferences("noop_dose_loop", 0).edit().clear().commit()
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    @Test
    fun `unset means off and unasked`() {
        assertNull(DoseLoopPrefs.remindersAnswer(app))
        assertFalse(DoseLoopPrefs.reminders(app))
        assertTrue("names hidden is the default", DoseLoopPrefs.hideCompoundNames(app))
    }

    @Test
    fun `a no is stored and asks for nothing`() {
        assertFalse(saveDoseReminderAnswer(app, remind = false))
        assertEquals(false, DoseLoopPrefs.remindersAnswer(app))
    }

    @Test
    fun `a yes is stored and asks for the permission only on Android 13 and up`() {
        assertTrue(saveDoseReminderAnswer(app, remind = true, sdk = 33))
        assertEquals(true, DoseLoopPrefs.remindersAnswer(app))
        assertFalse(saveDoseReminderAnswer(app, remind = true, sdk = 32))
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertFalse("already granted", saveDoseReminderAnswer(app, remind = true, sdk = 34))
    }

    /** The pref key keeps its R5-04 name so existing installs keep their choice; only the accessor was renamed. */
    @Test
    fun `hide compound names keeps its stored key`() {
        app.getSharedPreferences("noop_dose_loop", 0).edit().putBoolean("hideNamesOnLockScreen", false).commit()
        assertFalse(DoseLoopPrefs.hideCompoundNames(app))
    }

    /** The schedule sheet asks only while unanswered, with the row on, and answers before it saves. */
    @Test
    fun `the first schedule asks once`() {
        val src = listOf("src/main/java/com/noop/ui/biohack", "app/src/main/java/com/noop/ui/biohack").map(::File).first { it.isDirectory }
        val builder = File(src, "DoseScheduleBuilder.kt").readText()
        assertTrue(builder.contains("DoseLoopPrefs.remindersAnswer(context) == null"))
        assertTrue(builder.contains("var remindMe by remember { mutableStateOf(true) }"))
        assertTrue(builder.indexOf("onAnswerReminders(remindMe)") in 0 until builder.indexOf("onSaveSchedule(\n"))
    }

    /**
     * D25: the permission launcher is the logger's, held above the mode switch, so a grant that returns after Save has
     * moved the logger off SCHEDULE still reaches its callback (and reconciles) instead of an unregistered launcher.
     */
    @Test
    fun `the reminder answer is held above the logger's mode switch`() {
        val src = listOf("src/main/java/com/noop/ui/biohack", "app/src/main/java/com/noop/ui/biohack").map(::File).first { it.isDirectory }
        val builder = File(src, "DoseScheduleBuilder.kt").readText()
        val logger = File(src, "DoseLoggerScreen.kt").readText()
        assertFalse("the schedule builder no longer owns a launcher", builder.contains("rememberDoseReminderAnswer("))
        val held = logger.indexOf("val answerReminders = rememberDoseReminderAnswer()")
        val modeSwitch = logger.indexOf("GooseDoseLoggerMode.SCHEDULE -> ")
        assertTrue("the logger holds it before any mode branch", held in 0 until modeSwitch)
        assertTrue(logger.contains("onAnswerReminders = answerReminders,"))
    }
}
