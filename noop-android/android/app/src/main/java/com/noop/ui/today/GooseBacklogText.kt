package com.noop.ui.today

import com.noop.protocol.DataRangeReply

/**
 * Pure text formatter for the Goose Today active-sync status strip (W3.2).
 *
 * The backlog readout is sampled at connect / attempt start (not live-polled mid-offload), and any
 * minute duration is an explicit estimate derived from `GET_DATA_RANGE`'s record estimate. Never
 * emits `"History synced"`.
 */
object GooseBacklogText {

    fun syncStripDetail(
        chunksReceived: Int,
        readout: DataRangeReply.BacklogReadout?,
    ): String {
        val base = "$chunksReceived chunks received locally"
        if (readout == null) return base
        if (readout.heuristic) return "$base · backlog (heuristic)"
        val pages = readout.backlogPages ?: return base
        val minutes = readout.estimatedMinutes
        return if (minutes != null) {
            "$base · backlog $pages pages (about $minutes min, estimate)"
        } else {
            "$base · backlog $pages pages"
        }
    }
}
