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
