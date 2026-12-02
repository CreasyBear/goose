package com.noop.core

import org.json.JSONObject

/** Typed raw-donation core adapter (`RC-H4 Wave 2`). */
internal object CoreRawDonation {
    fun plan(sport: String, expectedSeconds: Double): String? =
        CoreRuntime.call(
            "donation.plan",
            JSONObject().put("sport", sport).put("expected", expectedSeconds).toString(),
        )

    fun record(
        id: String,
        sport: String,
        seconds: Int,
        bytes: Int,
        family: String,
        firmware: String?,
    ): String? = CoreRuntime.call(
        "donation.record",
        JSONObject()
            .put("id", id)
            .put("sport", sport)
            .put("seconds", seconds)
            .put("bytes", bytes)
            .put("family", family)
            .put("firmware", firmware ?: JSONObject.NULL)
            .toString(),
    )

    fun settings(): String? = CoreRuntime.call("donation.settings", "{}")

    fun pending(): String? = CoreRuntime.call("donation.pending", "{}")

    fun setSport(sport: String, enabled: Boolean): String? =
        CoreRuntime.call("donation.setSport", JSONObject().put("sport", sport).put("on", enabled).toString())

    fun keepCopy(enabled: Boolean): String? =
        CoreRuntime.call("donation.keepCopy", JSONObject().put("on", enabled).toString())

    fun send(id: String, payloadBase64: String, appVersion: String): Boolean {
        val answer = CoreRuntime.call(
            "donation.send",
            JSONObject()
                .put("id", id)
                .put("payload", payloadBase64)
                .put("appVersion", appVersion)
                .toString(),
        )
        return runCatching { JSONObject(answer ?: "") }.getOrNull()?.optBoolean("ok") == true
    }

    fun forget(id: String): String? =
        CoreRuntime.call("donation.forget", JSONObject().put("id", id).toString())
}
