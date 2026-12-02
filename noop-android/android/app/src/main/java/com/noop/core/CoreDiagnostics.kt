package com.noop.core

import org.json.JSONObject

/** Typed diagnostics core adapter (`RC-H4 Wave 2`). */
internal object CoreDiagnostics {
    val available: Boolean
        get() = CoreRuntime.available

    fun skinTempBackfill(): String? =
        CoreRuntime.call("diagnostics.skinTempBackfill", "{}")
            ?.let { runCatching { JSONObject(it).getString("line") }.getOrNull() }
}
