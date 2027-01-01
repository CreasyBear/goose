package com.noop.core

import android.content.Context
import android.os.Looper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.noop.biohack.format.GooseStrapAlarm.State
import com.noop.ble.StrapAlarmSaid
import com.noop.ble.strapWakes
import com.noop.prefs.NoopPrefs
import java.time.LocalDate
import java.time.ZoneId
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** The words that Kotlin and the packaged core use with each other about the strap's alarm, with no strap. */
@RunWith(AndroidJUnit4::class)
class StrapAlarmCallTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val zone = ZoneId.of("Australia/Perth")
    private val evening = LocalDate.of(2026, 6, 17).atTime(22, 0).atZone(zone).toEpochSecond()
    private var note: JSONObject? = null

    @After fun leaveNoAlarm() = NoopPrefs.setSmartAlarmEnabled(context, false)

    private fun say(what: String, wakes: JSONArray, vararg more: Pair<String, Any>): JSONObject {
        val told = JSONObject().put("say", what).put("strapId", "aa:bb").put("now", evening).put("zone", zone.id).put("kind", "whoop4")
            .put("isReachable", true).put("wakes", wakes)
        note?.let { told.put("alarm", it) }
        for ((name, value) in more) told.put(name, value)
        val answer = checkNotNull(CoreBle.strapAlarm(told)) { "the core did not take: $told" }
        note = answer.getJSONObject("alarm")
        assertNotEquals("a word that Kotlin does not know: $answer", State.NotKnown, StrapAlarmSaid.of(answer, isReachable = true).alarm.state)
        return answer
    }

    @Test fun anAlarmFromTheSettingsIsSetAndClearedStepByStep() {
        assertTrue("not on the main thread", Looper.myLooper() != Looper.getMainLooper())
        CoreShadowHost.ensureStarted(context, "strap-alarm-call")
        assertTrue("the test APK must include the shared core", CoreRuntime.available)
        NoopPrefs.setSmartAlarmMinutes(context, 420)
        NoopPrefs.setSmartAlarmDayOverrides(context, mapOf(5 to 390))   // 18 June 2026 is a Thursday
        NoopPrefs.setSmartAlarmEnabled(context, true)
        fun wakesFor(strap: String?) = JSONArray(strapWakes(context).values.map { it.put("strapId", strap) })
        val wakes = wakesFor("aa:bb")
        val halfPastSix = evening + 8 * 3_600 + 1_800
        fun holds(sec: Long) = "0101" + (0..3).joinToString("") { "%02x".format((sec shr (8 * it)) and 0xFF) } + "0000040020"

        val waits = say("linked", wakesFor(null))
        assertEquals("without a strap it is sent to none", "wait" to true, waits.getString("step") to waits.getBoolean("isOneWithoutStrap"))
        assertEquals(State.ForNoStrapYet, StrapAlarmSaid.of(waits, isReachable = true).alarm.state)
        assertEquals("readClock", say("tap", wakes).getString("step"))
        assertEquals("readAlarm", say("clock", wakes, "strapClock" to evening).getString("step"))
        say("held", wakes, "body" to "0100000000000000040020", "isAccepted" to false).let {
            assertEquals("setAlarm" to halfPastSix, it.getString("step") to it.getLong("stepSec"))
        }
        assertEquals("readAlarm", say("sent", wakes).getString("step"))
        val there = say("held", wakes, "body" to holds(halfPastSix), "isAccepted" to false)
        assertEquals(State.Set(halfPastSix), StrapAlarmSaid.of(there, isReachable = true).alarm.state)
        assertEquals("cleared here, because it is for another strap", "readAlarm", say("tap", wakesFor("cc:dd")).getString("step"))
        say("notSent", wakes)

        val none = JSONArray()
        assertEquals("readAlarm", say("tap", none).getString("step"))
        assertEquals("clearAlarm", say("held", none, "body" to holds(halfPastSix), "isAccepted" to false).getString("step"))
        assertEquals("readAlarm", say("notSent", none).let { say("tap", none) }.getString("step"))
        for (event in listOf("look", "ask", "linked", "allow", "strapSet", "strapCleared", "silent")) say(event, none)
        for (event in listOf("setResult", "clearResult")) say(event, none, "isAccepted" to true)
        assertEquals("wait", say("forgotten", none).getString("step"))
    }

    /** What 0.2.x sent to a 5.0 or MG without a question, and the user has the alarm off now. */
    @Test fun aStrapThatCannotSayWhatItHoldsIsClearedOnlyAfterTheYes() {
        CoreShadowHost.ensureStarted(context, "strap-alarm-call")
        val none = JSONArray()
        val mg = "kind" to "whoop5"
        val before = "before" to JSONObject().put("alarmSec", evening + 9 * 3_600).put("atSec", evening - 60)
        val seven = evening + 9 * 3_600
        fun heard(answer: JSONObject) = answer.getString("step") to StrapAlarmSaid.of(answer, isReachable = true).alarm.state
        assertEquals("wait" to State.ClearQuestion(seven), heard(say("tap", none, mg, before)))
        assertEquals("wait" to State.LeftOnStrap(seven), heard(say("leave", none, mg)))
        assertEquals("a yes is still taken after a no", "clearAlarm", say("allow", none, mg).getString("step"))
    }
}
