package com.noop.data

enum class TsStorageSource(val wireTag: String) {
    PHONE_RECEIPT("phone-receipt"),
    STRAP_CLOCK_CORRECTED("strap-clock-corrected"),
    STRAP_CLOCK_RAW("strap-clock-raw"),
    IMPORTED("imported"),
    UNKNOWN_LEGACY("unknown-legacy"),
    ;

    companion object {
        val VALID_TAGS: Set<String> = entries.mapTo(LinkedHashSet()) { it.wireTag }

        fun fromWireTag(tag: String?): TsStorageSource? =
            if (tag == null) null else entries.firstOrNull { it.wireTag == tag }
    }
}

enum class WriteClock(val source: TsStorageSource) {
    PHONE_RECEIPT(TsStorageSource.PHONE_RECEIPT),
    STRAP_CLOCK_CORRECTED(TsStorageSource.STRAP_CLOCK_CORRECTED),
    STRAP_CLOCK_RAW(TsStorageSource.STRAP_CLOCK_RAW),
    IMPORTED(TsStorageSource.IMPORTED),
    ;

    val wireTag: String get() = source.wireTag

    internal fun wireTag(clockAdjusted: Boolean): String =
        if (this == STRAP_CLOCK_RAW && clockAdjusted) STRAP_CLOCK_CORRECTED.wireTag else wireTag

    companion object {
        val VALID_TAGS: Set<String> = entries.mapTo(LinkedHashSet()) { it.wireTag }
    }
}

fun validateWriteClockReceiveTimes(clock: WriteClock, count: Int, recvMs: List<Long?>?) {
    if (count == 0) return
    if (recvMs != null && recvMs.size != count) {
        throw IllegalArgumentException("recvMs length (${recvMs.size}) != rows size ($count)")
    }
    if (clock == WriteClock.PHONE_RECEIPT) {
        if (recvMs == null) {
            throw IllegalArgumentException("phone-receipt requires non-null positive recv_ms for every row")
        }
        for (i in 0 until count) {
            val ms = recvMs[i]
                ?: throw IllegalArgumentException("phone-receipt requires non-null recv_ms at index $i")
            if (ms <= 0L) {
                throw IllegalArgumentException("phone-receipt requires positive recv_ms at index $i, got $ms")
            }
        }
    } else if (recvMs != null) {
        for (i in 0 until count) {
            val ms = recvMs[i]
            if (ms != null && ms <= 0L) {
                throw IllegalArgumentException("recv_ms must be positive at index $i when supplied, got $ms")
            }
        }
    }
}
