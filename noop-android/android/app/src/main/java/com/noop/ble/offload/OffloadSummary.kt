package com.noop.ble.offload

/**
 * Mode of an offload attempt: [PEEK] (ACK 23 off, strap memory untouched) or [ACK] (owner-opted-in
 * opcode 23 drain).
 */
enum class OffloadMode(val wireName: String) {
    PEEK("peek"),
    ACK("ack"),
    ;

    companion object {
        fun fromWireName(name: String?): OffloadMode =
            entries.firstOrNull { it.wireName == name } ?: PEEK
    }
}

/**
 * Pure summary line formatter for historical offload attempts.
 *
 * Exact Peek Mode contract (never emits `"History synced"`):
 * - Both structured & equal:
 *   `peek: acknowledgement off, N records decoded, backlog P pages (about T min) before and after`
 * - Both structured & different:
 *   `peek: acknowledgement off, N records decoded, backlog P pages (about T min) before, Q pages (about U min) after`
 * - Minute estimate omitted when null (`P pages`).
 * - Either range unavailable/heuristic/ring-faulted:
 *   `peek: acknowledgement off, N records decoded, backlog unavailable`
 */
object OffloadSummary {

    fun format(
        mode: OffloadMode,
        recordsDecoded: Int,
        acksSent: Int,
        rangeBefore: RangeSnapshot?,
        rangeAfter: RangeSnapshot?,
    ): String {
        val safeRecords = recordsDecoded.coerceAtLeast(0)
        val safeAcks = acksSent.coerceAtLeast(0)
        val p = rangeBefore?.takeIf { it.isValidStructuredRing() }?.backlogPages
        val t = rangeBefore?.takeIf { it.isValidStructuredRing() }?.estMin
        val q = rangeAfter?.takeIf { it.isValidStructuredRing() }?.backlogPages
        val u = rangeAfter?.takeIf { it.isValidStructuredRing() }?.estMin

        return when (mode) {
            OffloadMode.PEEK -> formatPeek(safeRecords, p, t, q, u)
            OffloadMode.ACK -> formatAck(safeRecords, safeAcks, p, t, q, u)
        }
    }

    fun formatPeek(
        recordsDecoded: Int,
        backlogPagesBefore: Long?,
        estMinBefore: Long?,
        backlogPagesAfter: Long?,
        estMinAfter: Long?,
    ): String {
        val n = recordsDecoded.coerceAtLeast(0)
        if (backlogPagesBefore == null || backlogPagesBefore < 0L ||
            backlogPagesAfter == null || backlogPagesAfter < 0L
        ) {
            return "peek: acknowledgement off, $n records decoded, backlog unavailable"
        }
        val beforeStr = formatBacklog(backlogPagesBefore, estMinBefore)
        val afterStr = formatBacklog(backlogPagesAfter, estMinAfter)
        return if (backlogPagesBefore == backlogPagesAfter && estMinBefore == estMinAfter) {
            "peek: acknowledgement off, $n records decoded, backlog $beforeStr before and after"
        } else {
            "peek: acknowledgement off, $n records decoded, backlog $beforeStr before, $afterStr after"
        }
    }

    fun formatAck(
        recordsDecoded: Int,
        acksSent: Int,
        backlogPagesBefore: Long?,
        estMinBefore: Long?,
        backlogPagesAfter: Long?,
        estMinAfter: Long?,
    ): String {
        val n = recordsDecoded.coerceAtLeast(0)
        val a = acksSent.coerceAtLeast(0)
        if (backlogPagesBefore == null || backlogPagesBefore < 0L ||
            backlogPagesAfter == null || backlogPagesAfter < 0L
        ) {
            return "ack: $n records decoded, $a acks sent, backlog unavailable"
        }
        val beforeStr = formatBacklog(backlogPagesBefore, estMinBefore)
        val afterStr = formatBacklog(backlogPagesAfter, estMinAfter)
        return if (backlogPagesBefore == backlogPagesAfter && estMinBefore == estMinAfter) {
            "ack: $n records decoded, $a acks sent, backlog $beforeStr before and after"
        } else {
            "ack: $n records decoded, $a acks sent, backlog $beforeStr before, $afterStr after"
        }
    }

    private fun formatBacklog(pages: Long, estMin: Long?): String =
        if (estMin != null && estMin >= 0L) "$pages pages (about $estMin min)" else "$pages pages"
}
