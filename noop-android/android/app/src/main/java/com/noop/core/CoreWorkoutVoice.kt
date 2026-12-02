package com.noop.core

import org.json.JSONObject

/** Typed workout voice & auto-pause core adapter (`RC-H4 Wave 2`). */
internal object CoreWorkoutVoice {
    val available: Boolean
        get() = CoreRuntime.available

    fun begin(args: JSONObject) {
        if (!CoreRuntime.available) return
        CoreRuntime.call("workout.voice.begin", args.toString())
    }

    fun tick(args: JSONObject): JSONObject? {
        if (!CoreRuntime.available) return null
        return CoreRuntime.call("workout.voice.tick", args.toString())
            ?.let { runCatching { JSONObject(it) }.getOrNull() }
    }

    fun autoPauseAction(args: JSONObject): String? {
        if (!CoreRuntime.available) return null
        return CoreRuntime.call("workout.voice.autoPause", args.toString())
            ?.let { runCatching { JSONObject(it).optString("action").ifEmpty { null } }.getOrNull() }
    }

    fun sportInfo(sport: String): JSONObject? =
        CoreRuntime.call("workout.voice.sport", JSONObject().put("sport", sport).toString())
            ?.let { runCatching { JSONObject(it) }.getOrNull() }
}
