package com.noop.ble.offload

import com.noop.data.raw.InMemoryRawOutbox
import com.noop.data.raw.RawBatchMeta
import com.noop.data.raw.RawOutboxCodec
import com.noop.data.raw.RawOutboxStore
import com.noop.protocol.toHexLower
import kotlinx.coroutines.CancellationException
import java.security.MessageDigest

/**
 * Durable receipt returned by a [RawChunkArchiveSink] once a chunk's raw BLE frames are safely
 * persisted (fsync/WAL-checkpointed).
 */
data class RawArchiveReceipt(
    val batchId: String,
    val sha256: String,
    val frames: Int,
    val bytes: Int,
) {
    internal fun matches(frameCount: Int, byteCount: Int? = null, expectedSha256: String? = null): Boolean =
        frames == frameCount && bytes > 0 && (byteCount == null || bytes == byteCount) &&
            batchId.isNotBlank() && sha256.length == 64 && sha256.all { it in '0'..'9' || it in 'a'..'f' } &&
            (expectedSha256 == null || sha256.equals(expectedSha256, ignoreCase = true))
}

sealed interface RawArchiveResult {
    data class Durable(val receipt: RawArchiveReceipt) : RawArchiveResult
    data class Failed(val reason: String) : RawArchiveResult
    data object NotConfigured : RawArchiveResult
}

/**
 * Durability seam for archiving every raw BLE frame of a history chunk before cursor advance or
 * ACK 23 (consumed by W3.3 and forward-compatible with W4.5 raw-export provenance).
 */
fun interface RawChunkArchiveSink {
    suspend fun archive(meta: RawBatchMeta, frames: List<ByteArray>): RawArchiveResult

    /**
     * Stamps `syncedAt` (unix seconds) once decoded rows for [batchId] are durably committed to
     * `noop-core.sqlite`, making the raw batch eligible for safe 7-day decoded pruning.
     */
    suspend fun markDecodedDurable(batchId: String, atSec: Long) {}

    companion object {
        /** Fail-closed default: returns [RawArchiveResult.NotConfigured] so non-empty chunks withhold ACK 23. */
        val NotConfigured: RawChunkArchiveSink = RawChunkArchiveSink { _, _ -> RawArchiveResult.NotConfigured }

        /**
         * The batch ID uses the first 8 hex digits of the SHA-256 of concatenated frames.
         * The separate raw archive digest covers the full length-prefixed frame encoding.
         */
        fun contentHashedBatchId(
            deviceId: String,
            trim: Long,
            frames: List<ByteArray>,
        ): Pair<String, String> {
            val packed = RawOutboxCodec.packFrames(frames)
            val sha256 = RawOutboxCodec.sha256Hex(packed)
            return "hist-$deviceId-$trim-${frameDigestPrefix(frames)}" to sha256
        }

        internal fun frameDigestPrefix(frames: List<ByteArray>): String {
            val digest = MessageDigest.getInstance("SHA-256")
            for (frame in frames) digest.update(frame)
            return digest.digest().toHexLower().take(8)
        }
    }
}

/**
 * Production adapter wrapping [RawOutboxStore] with deterministic content-hashed `batchId`
 * (`"hist-$deviceId-$trim-$digest8"`). Accepts a provider lambda so tests replacing
 * `WhoopBleClient.rawOutbox` route through the replacement store cleanly.
 */
class RawOutboxChunkArchive(
    private val storeProvider: () -> RawOutboxStore,
) : RawChunkArchiveSink {

    constructor(store: RawOutboxStore) : this({ store })

    override suspend fun archive(meta: RawBatchMeta, frames: List<ByteArray>): RawArchiveResult {
        return try {
            val resolvedBatchId = "${meta.batchId}-${RawChunkArchiveSink.frameDigestPrefix(frames)}"
            val resolvedMeta = meta.copy(
                batchId = resolvedBatchId,
                frameCount = frames.size,
                byteSize = frames.sumOf { it.size },
            )
            val expectedSha = RawOutboxCodec.sha256Hex(RawOutboxCodec.packFrames(frames))
            val store = storeProvider()
            store.enqueueRawBatch(resolvedMeta, frames)
            // Verify the persisted row matches the proposed full packed-frames digest (SQLite and InMemory both IGNORE conflicts).
            val persisted = store.batchMeta(resolvedBatchId)
            if (persisted == null || expectedSha.isBlank() ||
                !persisted.sha256Hex.equals(expectedSha, ignoreCase = true) || persisted.frameCount != resolvedMeta.frameCount ||
                persisted.byteSize != resolvedMeta.byteSize || persisted.deviceId != resolvedMeta.deviceId ||
                persisted.family != resolvedMeta.family
            ) {
                return RawArchiveResult.Failed("raw-archive-content-conflict")
            }
            RawArchiveResult.Durable(
                RawArchiveReceipt(
                    batchId = persisted.batchId,
                    sha256 = persisted.sha256Hex,
                    frames = persisted.frameCount,
                    bytes = persisted.byteSize,
                ),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (t: Exception) {
            val safeReason = when {
                t.message == "raw-outbox-storage-exhausted" -> "raw-outbox-storage-exhausted"
                t.message.orEmpty().contains("full", ignoreCase = true) ||
                    t.message.orEmpty().contains("no space", ignoreCase = true) -> "raw-outbox-storage-exhausted"
                else -> t.message ?: t.javaClass.simpleName
            }
            RawArchiveResult.Failed(safeReason)
        }
    }

    override suspend fun markDecodedDurable(batchId: String, atSec: Long) {
        val store = storeProvider()
        if (store.batchMeta(batchId)?.syncedAt != null) return
        store.markRawBatchSynced(batchId, atSec)
    }
}

/**
 * Pure JVM in-memory [RawChunkArchiveSink] for direct unit tests exercising committed ACK paths.
 */
class InMemoryRawChunkArchive(
    val outbox: InMemoryRawOutbox = InMemoryRawOutbox(),
) : RawChunkArchiveSink {
    @Volatile
    var failNext: String? = null

    private val delegate = RawOutboxChunkArchive(outbox)

    override suspend fun archive(meta: RawBatchMeta, frames: List<ByteArray>): RawArchiveResult {
        val failure = failNext
        if (failure != null) {
            failNext = null
            return RawArchiveResult.Failed(failure)
        }
        return delegate.archive(meta, frames)
    }

    override suspend fun markDecodedDurable(batchId: String, atSec: Long) {
        delegate.markDecodedDurable(batchId, atSec)
    }
}
