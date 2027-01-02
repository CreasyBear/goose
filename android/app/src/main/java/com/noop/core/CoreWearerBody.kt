package com.noop.core

import com.noop.prefs.ProfileStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** What the wearer has entered about their body (Swift `BodyDetails`). A detail nobody entered is null, never a stand-in. */
data class WearerBody(
    val weightKg: Double? = null,
    val heightCm: Double? = null,
    val ageYears: Int? = null,
    /** "male", "female" or "nonbinary". */
    val sex: String? = null,
    /** The wearer's own setting. The resolved one is `ProfileStore.hrMax`. */
    val maxHeartRate: Int? = null,
)

/** Whether the core, which works out the scores, has the body of the Profile page. */
sealed interface BodyInCore {
    /** No send has failed since the last one that did not. */
    data object Current : BodyInCore

    /** It does not: the scores go on with what it had before. The Profile page prints [Why.line] under its rows. */
    data class NotYet(val why: Why) : BodyInCore

    enum class Why(val line: String) {
        /** The core gave no answer, such as while its store is not open. The body is sent again when the store is next asked for. */
        NoAnswer("Not in your scores yet. Goose will try again."),
        /** The core could not write it down. It is sent again in the same way. */
        NotSaved("Your scores did not take this and still use what you had before. Goose will try again."),
        /** The core does not take one of the details as it stands. Sending it again will not help. */
        NotAccepted("Your scores did not take this. Check your details."),
    }
}

/**
 * The one body, which the core keeps and scores with. The Profile page holds what was typed and [send]s it; everything else
 * [read]s it here, so no page works with another body than the one behind the scores.
 */
object CoreWearerBody {
    /** Stands in for the native library in a JVM test. */
    @Volatile internal var callSeam: ((op: String, args: String) -> String?)? = null

    private fun call(op: String, args: String): String? =
        callSeam?.invoke(op, args) ?: if (callSeam == null && CoreRuntime.available) CoreRuntime.call(op, args) else null

    /**
     * The body as the core has it. Null when it could not be read, which is not "nothing entered": a caller that needs the
     * body then gives no answer. Blocking (JNI and SQLite): off the main thread only.
     */
    fun read(): WearerBody? = parse(call("read.body", "{}"))

    private val held = MutableStateFlow<BodyInCore>(BodyInCore.Current)

    /** How the last [send] went, whoever asked for it. */
    val inCore: StateFlow<BodyInCore> = held.asStateFlow()

    /** The height an import works BMI out with; 0 when there is none, and then it gives no BMI. */
    suspend fun heightCm(): Double = withContext(Dispatchers.IO) { read()?.heightCm ?: 0.0 }

    /**
     * Hands the core what [profile] holds, whole: what is missing there is cleared here. Sent when the store opens, before
     * every scoring pass and at every change, because the core keeps years and not a birth date; sending the same body again
     * changes nothing. The newest profile always wins: it is read inside the lock.
     *
     * A profile with nothing in it is sent once after anything else: it takes out the stand-ins that older builds scored with, and a
     * last detail that the wearer has just given back. After that it is not sent, so a store restored from another phone keeps the
     * body that came with it.
     *
     * False when the core does not have it, which [inCore] then says with the reason.
     */
    @Synchronized
    fun send(profile: ProfileStore): Boolean {
        val body = profile.entered()
        val isBlank = body == WearerBody()
        if (isBlank && profile.sentBlank) {
            held.value = BodyInCore.Current
            return true
        }
        val answer = runCatchingCancellable { call("write.body", args(body).toString()) }.getOrNull()
        if (parse(answer) == null) {
            held.value = BodyInCore.NotYet(whyNot(answer))
            return false
        }
        if (profile.sentBlank != isBlank) profile.sentBlank = isBlank
        held.value = BodyInCore.Current
        return true
    }

    private fun whyNot(answer: String?): BodyInCore.Why =
        when (answer?.let { runCatching { JSONObject(it).optString("error") }.getOrNull() }) {
            "writeFailed" -> BodyInCore.Why.NotSaved
            "invalid" -> BodyInCore.Why.NotAccepted
            else -> BodyInCore.Why.NoAnswer
        }

    internal fun args(body: WearerBody): JSONObject = JSONObject().apply {
        body.weightKg?.let { put("weightKg", it) }
        body.heightCm?.let { put("heightCm", it) }
        body.ageYears?.let { put("ageYears", it) }
        body.sex?.let { put("sex", it) }
        body.maxHeartRate?.let { put("maxHeartRate", it) }
    }

    internal fun parse(json: String?): WearerBody? {
        val o = json?.let { runCatching { JSONObject(it) }.getOrNull() }?.takeUnless { it.has("error") } ?: return null
        fun <T> field(key: String, read: (String) -> T): T? = if (o.has(key) && !o.isNull(key)) read(key) else null
        return WearerBody(
            weightKg = field("weightKg", o::getDouble), heightCm = field("heightCm", o::getDouble),
            ageYears = field("ageYears", o::getInt), sex = field("sex", o::getString), maxHeartRate = field("maxHeartRate", o::getInt),
        )
    }
}
