package com.noop.alarm

/**
 * What woke the user this morning, persisted per strap by [SmartAlarmReceiver] and read by the Sleep night page.
 * [riseBpm] is set only when the watcher moved the alarm earlier on live HR, so the line never says "woken early"
 * without it. [rearmedAfterBoot] is set when a restart re-armed the deadline and nothing moved it after (B6): the
 * watcher was not running, so the line must not blame "no lighter phase".
 */
data class WakeReadback(
    val firedAtMs: Long,
    val deadlineMs: Long,
    val riseBpm: Int?,
    val motionConfirmed: Boolean,
    val liveHr: Boolean,
    val rearmedAfterBoot: Boolean = false,
) {
    /** One line per case; the restart case is checked first because it explains every other deadline line. */
    fun line(clock: (Long) -> String): String = when {
        rearmedAfterBoot && riseBpm == null ->
            "Alarm at deadline ${clock(deadlineMs)} · phone restarted overnight, smart wake paused"
        riseBpm != null -> "Woken ${clock(firedAtMs)} · HR rising +$riseBpm bpm over trough" +
            (if (motionConfirmed) " · moving" else "") + " · deadline ${clock(deadlineMs)}"
        liveHr -> "Alarm at deadline ${clock(deadlineMs)} · no lighter phase seen in live HR"
        else -> "Alarm at deadline ${clock(deadlineMs)} · live HR not available"
    }

    internal fun encode(): String = "$firedAtMs;$deadlineMs;${riseBpm ?: ""};$motionConfirmed;$liveHr;$rearmedAfterBoot"

    internal companion object {
        /** Reads both the 5-field record written before B6 and the 6-field one written now. */
        fun decode(raw: String?): WakeReadback? {
            val p = raw?.split(';')?.takeIf { it.size == 5 || it.size == 6 } ?: return null
            val firedAt = p[0].toLongOrNull() ?: return null
            val deadline = p[1].toLongOrNull() ?: return null
            return WakeReadback(firedAt, deadline, p[2].toIntOrNull(), p[3].toBoolean(), p[4].toBoolean(), p.getOrNull(5).toBoolean())
        }
    }
}

/**
 * The per-strap answer to "what does the strap have armed" (read-back 67), or its honest capability state.
 * Only an arm sent to [activeDeviceId] is judged; [com.noop.analytics.AlarmReadback] refuses cross-strap or stale
 * pairs, and those say nothing rather than a wrong verdict. The 5/MG is not asked for 67 at all, so it says so.
 */
internal fun strapAlarmReadbackLine(
    isWhoop5: Boolean,
    activeDeviceId: String?,
    sentEpoch: Long,
    sentDeviceId: String?,
    sentAt: Long,
    reportedEpoch: Long,
    reportedDeviceId: String?,
    reportedAt: Long,
    clock: (Long) -> String,
): String? {
    if (isWhoop5) return "This strap does not answer an alarm read-back. The phone alarm is the check."
    if (sentEpoch <= 0L || activeDeviceId == null || sentDeviceId != activeDeviceId) return null
    val verdict = com.noop.analytics.AlarmReadback.verdict(
        sentEpoch, reportedEpoch, sentDeviceId, reportedDeviceId, sentAt = sentAt, reportedAt = reportedAt,
    )
    return when (verdict) {
        com.noop.analytics.AlarmReadback.Verdict.MATCHES -> "Strap reports ${clock(reportedEpoch * 1000L)} armed"
        com.noop.analytics.AlarmReadback.Verdict.MISMATCH ->
            "Strap reports ${clock(reportedEpoch * 1000L)}, not the ${clock(sentEpoch * 1000L)} sent"
        else -> "No read-back from this strap for the last alarm yet"
    }
}
