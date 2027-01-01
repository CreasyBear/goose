package com.noop.biohack

import android.app.Application
import com.noop.core.CoreBiohack
import com.noop.widget.DoseDueLoop
import com.noop.widget.DoseDueState
import com.noop.widget.DoseLoopPrefs
import com.noop.widget.DoseReconcileOutcome
import java.time.Instant
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The core's answer to `biohack.dueGroups` when [slotKeys] are due. */
internal fun dueAnswer(slotKeys: Collection<String>): String = JSONObject()
    .put("dayIso", "2027-01-15").put("dueGroups", JSONArray()).put("scheduleStates", JSONArray())
    .put("dueCount", slotKeys.size).put("overdueCount", 0).put("comingUpCount", 0)
    .put("slots", JSONArray(slotKeys.map {
        JSONObject().put("slotKey", it).put("scheduleId", "s").put("dueAtEpochSec", 1_800_000_000L).put("phase", "DUE")
            .put("stepIndex", 0).put("usableLots", JSONArray())
    }))
    .toString()

/**
 * What the phone does for a snooze (TODAY-079). When one is over is the core's to say, and its tests are `DoseSnoozeTests.swift`: the phone
 * tells it the dose and the time of the tap, hands over what the build before kept, and wakes again.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class, shadows = [com.noop.widget.WidgetLaunchShadow::class])
class DoseReminderSnoozeTest {
    @get:org.junit.Rule val sessionClock = com.noop.domain.SessionClockRule()
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val prefs get() = app.getSharedPreferences("noop_dose_loop", 0)
    private val now = 1_800_003_600L
    private val asked = mutableListOf<Pair<String, JSONObject>>()
    private fun asked(op: String) = asked.filter { it.first == op }.map { it.second }

    @Before
    fun setUp() {
        sessionClock.pin(Instant.ofEpochSecond(now))
        prefs.edit().clear().commit()
        DoseLoopPrefs.setReminders(app, true)
        answer { """{"isSnoozed":true,"untilEpochSec":${now + 840}}""" }
    }

    @After
    fun clear() {
        CoreBiohack.callSeam = null
        prefs.edit().clear().commit()
    }

    private fun answer(core: (String) -> String) {
        CoreBiohack.callSeam = { op, args -> asked += op to JSONObject(args); core(op) }
    }

    private suspend fun pass(alarms: MutableList<Long?> = mutableListOf(), state: suspend () -> DoseDueState = { DoseDueState("2027-01-15") }) =
        DoseDueLoop.reconcileWith(
            app, now * 1_000L, placedProvider = { 0 }, stateLoader = { _, _ -> state() }, alarmScheduler = { _, atMs -> alarms += atMs },
        )

    @Test
    fun `the core is told the dose and the time of the tap, and the pages read again only when something was put off`() = runBlocking {
        val before = BiohackMutationSignal.generation.value
        assertEquals(now + 840, CoreBiohack.snooze("/none.sqlite", MINE, now - 60))
        val sent = asked(CoreBiohack.SNOOZE).single()
        assertEquals(MINE, sent.getString("slotKey"))
        assertEquals(now - 60, sent.getLong("tappedAtEpochSec"))
        assertEquals(now, sent.getLong("nowEpochSec"))
        assertEquals(before + 1, BiohackMutationSignal.generation.value)

        answer { """{"isSnoozed":false}""" }
        assertNull(CoreBiohack.snooze("/none.sqlite", MINE, now))
        assertEquals(before + 1, BiohackMutationSignal.generation.value)
    }

    @Test
    fun `the snoozes of the build before go to the core once`() = runBlocking {
        prefs.edit().putString("snoozes", """{"$MINE":${now + 300}}""").putLong("snoozeUntil", now + 300).commit()
        answer { error("the journal is in use") }
        pass()
        assertTrue("they wait for a pass that can", prefs.contains("snoozes"))

        answer { """{"kept":1}""" }
        repeat(2) { pass() }
        val sent = asked(CoreBiohack.TAKE_OVER_SNOOZES)
        assertEquals("the one that failed, and one more", 2, sent.size)
        assertEquals(now + 300, sent.last().getJSONObject("snoozes").getLong(MINE))
        assertTrue(!prefs.contains("snoozes") && !prefs.contains("snoozeUntil"))
    }

    /** The alarm is used up when it wakes the loop. A read that failed then left no alarm, and no reminder came until the app was opened. */
    @Test
    fun `a pass that cannot read what is due wakes again`() = runBlocking {
        val alarms = mutableListOf<Long?>()
        assertTrue(pass(alarms) { error("no answer") } is DoseReconcileOutcome.FailedStateLoad)
        assertEquals(listOf<Long?>(now * 1_000L + DoseDueLoop.JOURNAL_IN_USE_RETRY_MS), alarms)
    }

    /** The form for one dose has an Undo of its own, and the reminder of the dose comes back by it. */
    @Test
    fun `an Undo of a save from the form is told`() = runBlocking {
        answer { """{"status":"UNDONE","removedCount":1,"removedDoseIds":["d"]}""" }
        val before = BiohackMutationSignal.generation.value
        CoreBiohack.undoStackBatch(dbPath = "/none.sqlite", zone = null, stackCaptureId = "s", nowMs = now * 1_000)
        assertEquals(before + 1, BiohackMutationSignal.generation.value)
    }

    private companion object {
        const val MINE = "sched:mine:2027-01-15"
    }
}
