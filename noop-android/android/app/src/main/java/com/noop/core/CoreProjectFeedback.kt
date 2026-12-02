package com.noop.core

import org.json.JSONObject

/** Typed roadmap, sharing, suggestion, voting, and issue-report core adapter (`RC-H4 Wave 2`). */
internal object CoreProjectFeedback {
    fun cachedPage(): String? = CoreRuntime.call("project.cached", "{}")

    fun getSharing(): Boolean {
        val answer = CoreRuntime.call("project.sharing", "{}")
        return runCatching { JSONObject(answer ?: "") }.getOrNull()?.optBoolean("on", true) ?: true
    }

    fun setSharing(enabled: Boolean) {
        CoreRuntime.call("project.sharing", JSONObject().put("on", enabled).toString())
    }

    fun counts(): Map<String, Int>? {
        val answer = CoreRuntime.call("project.counts", "{}")
        val root = runCatching { JSONObject(answer ?: "") }.getOrNull()?.optJSONObject("counts") ?: return null
        return root.keys().asSequence().associateWith { root.optInt(it) }
    }

    fun suggest(text: String): Boolean {
        val answer = CoreRuntime.call("project.suggest", JSONObject().put("text", text).toString())
        return runCatching { JSONObject(answer ?: "") }.getOrNull()?.optBoolean("ok") == true
    }

    fun vote(id: String, wants: Boolean): JSONObject? {
        val answer = CoreRuntime.call("project.vote", JSONObject().put("id", id).put("on", wants).toString())
        return runCatching { JSONObject(answer ?: "") }.getOrNull()
    }

    fun reports(): String? = CoreRuntime.call("project.reports", "{}")

    fun submitReport(text: String, wantsThread: Boolean): JSONObject? {
        val answer = CoreRuntime.call(
            "project.report",
            JSONObject().put("text", text).put("thread", wantsThread).toString(),
        )
        return runCatching { JSONObject(answer ?: "") }.getOrNull()
    }

    fun uploadReportLog(code: String, dataBase64: String) {
        CoreRuntime.call(
            "project.reportLog",
            JSONObject().put("code", code).put("data", dataBase64).toString(),
        )
    }

    fun thread(code: String): JSONObject? {
        val answer = CoreRuntime.call("project.thread", JSONObject().put("code", code).toString())
        return runCatching { JSONObject(answer ?: "") }.getOrNull()
    }

    fun reply(code: String, text: String): Boolean {
        val answer = CoreRuntime.call(
            "project.reply",
            JSONObject().put("code", code).put("text", text).toString(),
        )
        return runCatching { JSONObject(answer ?: "") }.getOrNull()?.optBoolean("ok") == true
    }

    fun withdraw(code: String): Boolean {
        val answer = CoreRuntime.call("project.withdraw", JSONObject().put("code", code).toString())
        return runCatching { JSONObject(answer ?: "") }.getOrNull()?.optBoolean("ok") == true
    }
}
