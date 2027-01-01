package com.noop.ble.offload

import com.noop.core.CoreRuntime
import com.noop.data.raw.RawBatchMeta
import com.noop.data.raw.RawOutboxStore
import com.noop.protocol.toHexLower
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

/**
 * Gives the raw copy of the strap's blocks to the core once more. Every block that the strap was told about stands in that
 * copy for seven days ([RawOutboxStore.DECODED_AUTO_PRUNE_AGE_SECONDS]), or shorter on a phone that is almost full. So what
 * a sync got wrong can be made good.
 *
 * The core reads each block by the rules of a sync, at the time it came (`history.importFrames`). It leaves alone what it
 * has, so this may stop at any point and begin again. The copy stays as it is, and no strap is told anything. High-rate
 * records are not in this copy: the core keeps them apart.
 *
 * Not for blocks that Kotlin stored before 23 December 2026: it dated some beats a second late, and the
 * core would set the right one beside each of them. Those rows have to be repaired first.
 */
internal class RawCopyReadBack(
    private val outbox: RawOutboxStore,
    private val admit: suspend (suspend () -> Unit) -> Boolean = { block -> block(); true },
    private val core: (op: String, args: String) -> String? = CoreRuntime::call,
) {
    /** Counts only. It goes into the strap log. */
    data class Result(
        /** The blocks that the core read, and their frames. */
        val blocks: Int = 0,
        val frames: Int = 0,
        /** What the store did not have. */
        val newRows: Map<String, Int> = emptyMap(),
        /** What became no row and went into the archive now, by reason. */
        val leftOut: Map<String, Int> = emptyMap(),
        /** Blocks whose bytes are not what was written. */
        val damaged: Int = 0,
        /** Why it ended before the last block, or null. */
        val stopped: String? = null,
    ) {
        fun line(): String = "Raw copy: $blocks blocks read back, $frames frames, " +
            (newRows.entries.sortedBy { it.key }.joinToString { "${it.value} new ${it.key}" }.ifEmpty { "nothing new" }) +
            leftOut.entries.sortedBy { it.key }.joinToString("") { ", left out ${it.key} ${it.value}" } +
            (if (damaged > 0) ", $damaged damaged" else "") + (stopped?.let { ", stopped: $it" }.orEmpty())

        internal fun plus(answer: JSONObject) = copy(
            blocks = blocks + answer.optInt("blocks"),
            frames = frames + answer.optInt("frames"),
            newRows = newRows.plusCounts(answer.optJSONObject("newRows")),
            leftOut = leftOut.plusCounts(answer.optJSONObject("leftOut")?.optJSONObject("counts")),
            stopped = answer.optString("stopped").ifEmpty { answer.optString("error") }.ifEmpty { null },
        )

        private fun Map<String, Int>.plusCounts(more: JSONObject?): Map<String, Int> {
            val sum = toMutableMap()
            more?.keys()?.forEach { sum[it] = (sum[it] ?: 0) + more.getInt(it) }
            return sum
        }
    }

    suspend fun readBack(): Result {
        val blocks = outbox.allBatches()
        var result = Result()
        var next = 0
        while (next < blocks.size && result.stopped == null) {
            val strap = blocks[next]
            val asked = JSONArray()
            var bytes = 0
            while (next < blocks.size && asked.length() < BLOCKS_PER_CALL && bytes < BYTES_PER_CALL &&
                blocks[next].deviceId == strap.deviceId && blocks[next].family == strap.family
            ) {
                val block = blocks[next++]
                val frames = try {
                    outbox.rawFrames(block.batchId)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    result = result.copy(damaged = result.damaged + 1)
                    continue
                }
                // None: the copy was thinned out meanwhile.
                if (frames.isEmpty()) continue
                bytes += block.byteSize
                asked.put(asJson(block, frames))
            }
            if (asked.length() == 0) continue
            val args = JSONObject().put("deviceId", strap.deviceId).put("family", strap.family).put("blocks", asked).toString()
            var answer: String? = null
            val admitted = admit { answer = core("history.importFrames", args) }
            val reply = answer
            result = when {
                !admitted -> result.copy(stopped = "notAdmitted")
                reply == null -> result.copy(stopped = "noAnswer")
                else -> try {
                    val parsed = JSONObject(reply)
                    if (!parsed.has("error") && !parsed.has("stopped") &&
                        (!parsed.has("blocks") || !parsed.has("frames"))) result.copy(stopped = "malformed")
                    else result.plus(parsed)
                } catch (_: org.json.JSONException) {
                    result.copy(stopped = "malformed")
                }
            }
        }
        return result
    }

    /**
     * Without a clock. The pair that stands beside a block is not the strap's answer: Kotlin never had one, and a build
     * before 23 December 2026 wrote down a guess. So a record keeps the time it says.
     */
    private fun asJson(block: RawBatchMeta, frames: List<ByteArray>): JSONObject = JSONObject()
        .put("frames", JSONArray(frames.map { it.toHexLower() }))
        .put("readAtSec", block.capturedAt)

    private companion object {
        /** The core reads the strap's archive once for each call, and everybody else who writes waits for one call. */
        const val BLOCKS_PER_CALL = 100
        const val BYTES_PER_CALL = 1_000_000
    }
}
