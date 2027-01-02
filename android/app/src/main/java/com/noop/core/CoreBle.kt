package com.noop.core

import org.json.JSONArray
import org.json.JSONObject

/**
 * The Bluetooth decisions the shared core makes for both apps. The host owns the radio, the scan and the
 * timers; the rule is the core's (`StrapClaim`), so an Android install and an iPhone choose the same strap
 * from the same advertisements.
 */
object CoreBle {

    /** A strap a scan heard: the address the platform reconnects by, the advertised name, the signal. */
    data class Heard(val address: String, val name: String?, val rssi: Int)

    /** What to do with what was heard: [VERDICT_CONNECT] to [address], [VERDICT_ASK] with [choices] to
     *  put in front of the wearer, or [VERDICT_KEEP_LOOKING] to carry on scanning. */
    data class Choice(val verdict: String, val address: String?, val choices: List<Heard>)

    const val VERDICT_CONNECT = "connect"
    const val VERDICT_ASK = "ask"
    const val VERDICT_KEEP_LOOKING = "keepLooking"

    /** How long the host collects advertisements before asking (`StrapClaim.listenMilliseconds`). Held
     *  here as the one number the client posts its timer with; the core's own copy governs the rule. */
    const val LISTEN_MS = 4_000L

    /**
     * The core's verdict for [heard], where [claimed] is the strap the active WHOOP entry already names.
     * Null when this build has no core, which leaves the caller on its old behaviour rather than on a
     * guess made here.
     */
    fun strapChoice(heard: List<Heard>, claimed: String?): Choice? {
        if (!CoreRuntime.available) return null
        val args = JSONObject().put("heard", JSONArray().apply {
            heard.forEach {
                put(JSONObject().put("address", it.address).put("rssi", it.rssi)
                        .apply { if (it.name != null) put("name", it.name) })
            }
        })
        if (claimed != null) args.put("claimed", claimed)
        val answer = CoreRuntime.call("ble.strapChoice", args.toString()) ?: return null
        val o = runCatching { JSONObject(answer) }.getOrNull() ?: return null
        if (o.has("error")) return null
        val list = o.optJSONArray("choices") ?: JSONArray()
        return Choice(
            verdict = o.optString("verdict", VERDICT_KEEP_LOOKING),
            address = if (o.isNull("address")) null else o.optString("address").ifEmpty { null },
            choices = (0 until list.length()).map { i ->
                val c = list.getJSONObject(i)
                Heard(address = c.optString("address"),
                      name = if (c.isNull("name")) null else c.optString("name").ifEmpty { null },
                      rssi = c.optInt("rssi"))
            },
        )
    }

    /** What to do about a strap's clock (`ClockPolicy`). `differenceSec` is the phone's time less the strap's: above zero
     *  the strap is behind. */
    sealed interface ClockAnswer {
        /** The strap has not said its time, so nothing may be set. */
        data class NotRead(val askAgain: Boolean) : ClockAnswer
        data object Leave : ClockAnswer
        data class Set(val differenceSec: Long) : ClockAnswer
        data class AskFirst(val differenceSec: Long, val words: ClockWords) : ClockAnswer
    }

    /** The question as the core words it (`ClockQuestion`). */
    data class ClockWords(val title: String, val body: String, val setLabel: String, val keepLabel: String)

    /**
     * The core's answer for a strap that said [strapSec] when the phone's time was [phoneSec]; [strapSec] is null when
     * it did not say. [deviceId] is the strap that said it, null when nobody knows yet. Null when the core gives no
     * answer, and then the caller sets nothing. Not for the main thread: it reads the store.
     */
    fun clockAnswer(strapSec: Long?, phoneSec: Long, deviceId: String?, timesAsked: Int): ClockAnswer? {
        if (!CoreRuntime.available) return null
        val args = JSONObject().put("now", phoneSec).put("timesAsked", timesAsked)
        if (strapSec != null) args.put("strapClock", strapSec)
        if (deviceId != null) args.put("deviceId", deviceId)
        val answer = CoreRuntime.call("clock.answer", args.toString()) ?: return null
        return parseClockAnswer(answer)
    }

    /** What the page says about a strap that keeps handing over nothing, and a line for the strap log when its newest record is old. */
    data class AboutNothing(val text: String, val line: String?)

    /** [newestSec] is what the strap says its newest record is, null when it did not say. Null when the core gives no answer. */
    fun aboutNothing(nowSec: Long, newestSec: Long?, noFlashCursor: Boolean): AboutNothing? {
        if (!CoreRuntime.available) return null
        val args = JSONObject().put("now", nowSec).put("noFlashCursor", noFlashCursor)
        if (newestSec != null) args.put("newest", newestSec)
        return runCatching {
            val told = JSONObject(checkNotNull(CoreRuntime.call("history.aboutNothing", args.toString())))
            AboutNothing(told.getString("text"), told.optString("line").takeIf { it.isNotEmpty() })
        }.getOrNull()
    }

    /**
     * Tells the core what happened to the strap's alarm and gets back what to do (`CoreStrapAlarm.swift`). Null when the core gives no
     * answer. Then nothing is sent, and the page says that it is not known. It opens no store.
     */
    fun strapAlarm(told: JSONObject): JSONObject? {
        if (!CoreRuntime.available) return null
        val answer = CoreRuntime.call("strapAlarm", told.toString()) ?: return null
        return runCatching { JSONObject(answer) }.getOrNull()?.takeUnless { it.has("error") }
    }

    internal fun parseClockAnswer(json: String): ClockAnswer? = runCatching {
        val o = JSONObject(json)
        when (o.optString("answer")) {
            "notRead" -> ClockAnswer.NotRead(o.optBoolean("askAgain"))
            "leave" -> ClockAnswer.Leave
            "set" -> ClockAnswer.Set(o.getLong("differenceSec"))
            "askFirst" -> o.getJSONObject("question").let {
                ClockAnswer.AskFirst(
                    o.getLong("differenceSec"),
                    ClockWords(it.getString("title"), it.getString("body"), it.getString("setLabel"), it.getString("keepLabel")),
                )
            }
            else -> null
        }
    }.getOrNull()
}
