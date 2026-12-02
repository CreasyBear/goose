package com.noop.ble.offload

/**
 * Terminal classification of one historical offload attempt.
 */
enum class OffloadEnd(val wireName: String) {
    HISTORY_COMPLETE("history_complete"),
    STRAP_ENDED("strap_ended"),
    PEEK_REPEAT_LIMIT("peek_repeat_limit"),
    HEAD_DEFERRED("head_deferred"),
    APP_TIMEOUT("app_timeout"),
    ABORTED("aborted"),
    STORE_FAILURE("store_failure"),
    LINK_LOST("link_lost"),
    NO_START("no_start"),
    ORPHANED("orphaned"),
    ;

    val allowsPartialRetry get() = this == APP_TIMEOUT || this == STRAP_ENDED || this == PEEK_REPEAT_LIMIT

    companion object {
        fun fromWireName(name: String?): OffloadEnd? =
            entries.firstOrNull { it.wireName == name }
    }
}

/**
 * Pure classifier separating strap-ended attempts (END resent 4+ times with no intervening data
 * frames, then silent) from genuine app idle timeouts (60 s idle) and silent no-start attempts.
 */
object OffloadEndClassifier {
    /** Strap resends the same END token up to 4 times (5 total ENDs) before abandoning the attempt. */
    const val STRAP_END_REPEAT_THRESHOLD = 4

    fun classifyTimeout(
        totalFrames: Int,
        lastFrameWasEnd: Boolean,
        endRepeats: Int,
        persistStalled: Boolean = false,
    ): OffloadEnd = when {
        persistStalled -> OffloadEnd.STORE_FAILURE
        totalFrames <= 0 -> OffloadEnd.NO_START
        lastFrameWasEnd && endRepeats >= STRAP_END_REPEAT_THRESHOLD -> OffloadEnd.STRAP_ENDED
        else -> OffloadEnd.APP_TIMEOUT
    }
}

/**
 * Per-attempt stateful tracker of consecutive END identities and elapsed time since last END.
 */
class OffloadEndTracker {
    var totalFrames: Int = 0
        private set
    var lastFrameWasEnd: Boolean = false
        private set
    var endRepeats: Int = 0
        private set
    var maxEndRepeats: Int = 0
        private set
    var lastEndAtMs: Long? = null
        private set

    private var lastEndIdentity: String? = null
    private var framesSinceLastEnd: Int = 0

    fun reset() {
        totalFrames = 0
        lastFrameWasEnd = false
        endRepeats = 0
        maxEndRepeats = 0
        lastEndAtMs = null
        lastEndIdentity = null
        framesSinceLastEnd = 0
    }

    fun onStart() {
        totalFrames++
        lastFrameWasEnd = false
        framesSinceLastEnd++
    }

    fun onDataFrame() {
        totalFrames++
        lastFrameWasEnd = false
        framesSinceLastEnd++
    }

    fun onEnd(identity: String, nowMs: Long) {
        totalFrames++
        if (lastEndIdentity != null && lastEndIdentity == identity && framesSinceLastEnd == 0) {
            endRepeats++
        } else {
            endRepeats = 0
        }
        if (endRepeats > maxEndRepeats) {
            maxEndRepeats = endRepeats
        }
        lastEndIdentity = identity
        framesSinceLastEnd = 0
        lastFrameWasEnd = true
        lastEndAtMs = nowMs
    }

    fun onComplete() {
        totalFrames++
        lastFrameWasEnd = false
    }

    fun msSinceLastEnd(nowMs: Long): Long? =
        lastEndAtMs?.let { (nowMs - it).coerceAtLeast(0L) }

    fun classifyIdleTimeout(nowMs: Long, persistStalled: Boolean): Pair<OffloadEnd, Long?> {
        val end = OffloadEndClassifier.classifyTimeout(
            totalFrames = totalFrames,
            lastFrameWasEnd = lastFrameWasEnd,
            endRepeats = endRepeats,
            persistStalled = persistStalled,
        )
        return end to msSinceLastEnd(nowMs)
    }
}
