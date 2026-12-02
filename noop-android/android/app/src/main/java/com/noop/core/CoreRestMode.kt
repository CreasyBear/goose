package com.noop.core

import org.json.JSONObject

/** Typed Rest Mode core RPC adapter (`RC-H4 Wave 2`). */
internal object CoreRestMode {
    private val ALLOWED_OPS = setOf("restMode.latest", "restMode.close", "restMode.sync")

    fun latest(deviceToken: String): String? =
        CoreRuntime.restModeCall("restMode.latest", JSONObject().put("deviceToken", deviceToken))

    fun close(deviceToken: String): String? =
        CoreRuntime.restModeCall("restMode.close", JSONObject().put("deviceToken", deviceToken))

    fun sync(payload: JSONObject): String? =
        CoreRuntime.restModeCall("restMode.sync", payload)

    internal fun dispatch(op: String, args: JSONObject): String? {
        require(op in ALLOWED_OPS) { "Unsupported rest-mode op: $op" }
        return CoreRuntime.restModeCall(op, args)
    }
}
