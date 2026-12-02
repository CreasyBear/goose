package com.noop.core

import org.json.JSONObject

/** Typed GPX/FIT route export core adapter (`RC-H4 Wave 2`). */
internal object CoreRouteExport {
    val available: Boolean
        get() = CoreRuntime.available

    fun exportRoute(args: JSONObject): Boolean {
        if (!CoreRuntime.available) return false
        val answer = runCatching { CoreRuntime.call("export.route", args.toString()) }.getOrNull() ?: return false
        return runCatching { JSONObject(answer).optBoolean("ok") }.getOrDefault(false)
    }
}
