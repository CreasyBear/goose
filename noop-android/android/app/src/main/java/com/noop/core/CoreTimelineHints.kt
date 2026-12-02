package com.noop.core

import org.json.JSONObject

/** Typed timeline notice-admission core adapter (`RC-H4 Wave 2`). */
internal object CoreTimelineHints {
    val available: Boolean
        get() = CoreRuntime.available

    fun admit(args: JSONObject): JSONObject? {
        if (!CoreRuntime.available) return null
        return CoreRuntime.call("timeline.admit", args.toString())
            ?.let { runCatching { JSONObject(it) }.getOrNull() }
    }
}
