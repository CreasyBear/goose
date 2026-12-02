package com.noop.update

import org.json.JSONArray
import org.json.JSONObject

/**
 * "Check for updates": a single call to the project's PUBLIC releases API (GitHub) that reads the latest
 * version and compares it to the installed one. Nothing about the user is sent, and it never installs
 * anything.
 *
 * TWO callers share this, and the distinction matters to anyone auditing what the app does on its own:
 *  - the Settings button, which runs only when tapped;
 *  - [UpdateWatch], the #1659 daily check, which runs at most once a day after onboarding and the Terms
 *    gate. It is ON by default and switching it off in Settings stops the request entirely.
 *
 * This header previously said the read happened ONLY on a tap. That stopped being true the moment the
 * automatic caller was added, and a false claim here is worse than none: it is the file someone opens to
 * answer "does this app poll?". Documented for real in docs/PRIVACY_SECURITY.md §1.1c.
 *
 * (Android already holds INTERNET for the opt-in AI Coach, so this adds no new capability.)
 */
object UpdateCheck {

    sealed interface Result {
        data class UpToDate(val version: String) : Result
        data class Available(val version: String, val url: String, val notes: String) : Result
        object Failed : Result
    }

    /** wo-net-update: no request is made. Always [Result.Failed]; the releases API is never contacted. */
    suspend fun check(currentVersion: String): Result = Result.Failed

    /**
     * The newest published release in a GitHub releases list ([body], newest first as the API returns it)
     * that carries an `.apk` asset; drafts and pre-releases are skipped. Null when none qualifies or the
     * body is not a list. Pure + unit-tested.
     */
    fun latestWithApk(body: String): JSONObject? {
        val releases = runCatching { JSONArray(body) }.getOrNull() ?: return null
        for (i in 0 until releases.length()) {
            val release = releases.optJSONObject(i) ?: continue
            if (release.optBoolean("draft") || release.optBoolean("prerelease")) continue
            val assets = release.optJSONArray("assets") ?: continue
            val hasApk = (0 until assets.length()).any {
                assets.optJSONObject(it)?.optString("name").orEmpty().endsWith(".apk", ignoreCase = true)
            }
            if (hasApk) return release
        }
        return null
    }

    /**
     * True iff [latest] is a strictly newer version than [current]. Compares dot-separated numeric
     * segments left to right — so `1.40 > 1.39` and `1.9 < 1.10`, both of which a plain string compare
     * gets WRONG. Tolerant of a leading "v" and any non-numeric suffix (e.g. the demo flavour's
     * "1.39-demo", or build metadata). Pure + unit-tested.
     */
    fun isNewer(latest: String, current: String): Boolean {
        val a = segments(latest)
        val b = segments(current)
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    private fun segments(s: String): List<Int> =
        s.trim().removePrefix("v").removePrefix("V")
            .takeWhile { it.isDigit() || it == '.' }   // stop at "-demo" / build metadata
            .split(".")
            .mapNotNull { it.toIntOrNull() }

    /** Turn a GitHub release body into a short, readable "what's new" for an inline preview: drop the
     *  "Downloads"/footer boilerplate, strip the heaviest markdown markers, and cap the length. */
    fun cleanNotes(body: String): String {
        var s = body.substringBefore("Downloads")
        for (marker in listOf("**", "## ", "# ")) s = s.replace(marker, "")
        s = s.trim()
        return if (s.length > 700) s.take(700).trim() + "…" else s
    }
}
