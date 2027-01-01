package com.noop.ble.offload

import java.io.File

/**
 * The files into which Goose put high-rate records until 24 December 2026. The core keeps them now (`RawHistoryArchive.keepHighRate`), and
 * nothing writes or reads here any more. What is left goes when it is seven days old.
 */
internal class HighRateChunkArchive private constructor() {
    companion object {
        const val DIRECTORY_NAME = "banked-high-rate"
        const val DEFAULT_MAX_AGE_MS: Long = 7L * 86_400_000L
        const val DEFAULT_MAX_BYTES: Long = 64L * 1024L * 1024L

        data class PruneResult(
            val deletedFiles: Int,
            val reclaimedBytes: Long,
            val remainingBytes: Long,
        )

        /**
         * Enforces a bounded 7-day / 64 MiB LRU retention cap on `files/banked-high-rate/`.
         *
         * 1. Deletes `.frames` and `.index` sidecar files older than [maxAgeMs] relative to [nowMs].
         * 2. Removes orphaned `.index` files whose referenced `.frames` file is no longer present.
         * 3. While total remaining bytes exceed [maxBytes], evicts oldest-modified sidecar files
         *    (LRU) together with any `.index` files referencing an evicted `.frames` file.
         */
        fun prune(
            root: File,
            nowMs: Long,
            maxAgeMs: Long = DEFAULT_MAX_AGE_MS,
            maxBytes: Long = DEFAULT_MAX_BYTES,
        ): PruneResult {
            if (!root.exists() || !root.isDirectory) return PruneResult(0, 0L, 0L)
            val safeMaxAgeMs = maxAgeMs.coerceAtLeast(0L)
            val safeMaxBytes = maxBytes.coerceAtLeast(0L)
            val cutoffMs = nowMs - safeMaxAgeMs
            var deleted = 0
            var reclaimed = 0L

            fun isManagedSidecar(file: File): Boolean =
                file.isFile && (file.name.endsWith(".frames") || file.name.endsWith(".index"))

            fun deleteFile(file: File): Long {
                if (!file.exists()) return 0L
                val len = file.length().coerceAtLeast(0L)
                if (file.delete()) {
                    deleted++
                    reclaimed += len
                    return len
                }
                return 0L
            }

            fun readReferencedHash(indexFile: File): String = runCatching {
                indexFile.bufferedReader().use { it.readLine()?.trim().orEmpty() }
            }.getOrDefault("")

            fun sweepOrphanIndexes() {
                val files = root.listFiles()?.filter { it.isFile && it.name.endsWith(".index") } ?: return
                for (indexFile in files) {
                    val hash = readReferencedHash(indexFile)
                    if (hash.isBlank() || !File(root, "$hash.frames").isFile) {
                        deleteFile(indexFile)
                    }
                }
            }

            // 1. Age-based eviction (> maxAgeMs)
            val initial = root.listFiles()?.filter(::isManagedSidecar).orEmpty()
            for (file in initial) {
                if (file.lastModified() < cutoffMs) {
                    deleteFile(file)
                }
            }
            sweepOrphanIndexes()

            // 2. Size-based LRU eviction (> maxBytes, oldest-used .frames + referencing .index unit first)
            val remaining = root.listFiles()?.filter(::isManagedSidecar).orEmpty()
            var totalBytes = remaining.sumOf { it.length().coerceAtLeast(0L) }
            if (totalBytes > safeMaxBytes) {
                val indexesByHash = HashMap<String, MutableList<File>>()
                for (file in remaining) {
                    if (file.name.endsWith(".index")) {
                        val hash = readReferencedHash(file)
                        if (hash.isNotEmpty()) indexesByHash.getOrPut(hash) { ArrayList() }.add(file)
                    }
                }
                val units = remaining
                    .filter { it.name.endsWith(".frames") }
                    .map { framesFile ->
                        val hash = framesFile.name.removeSuffix(".frames")
                        val refs = indexesByHash[hash].orEmpty()
                        val lastUsedMs = maxOf(
                            framesFile.lastModified(),
                            refs.maxOfOrNull { it.lastModified() } ?: Long.MIN_VALUE,
                        )
                        Triple(framesFile, refs, lastUsedMs)
                    }
                    .sortedWith(compareBy<Triple<File, List<File>, Long>> { it.third }.thenBy { it.first.name })

                for ((framesFile, refs, _) in units) {
                    if (totalBytes <= safeMaxBytes) break
                    for (indexFile in refs) {
                        totalBytes = (totalBytes - deleteFile(indexFile)).coerceAtLeast(0L)
                    }
                    totalBytes = (totalBytes - deleteFile(framesFile)).coerceAtLeast(0L)
                }
                sweepOrphanIndexes()
            }

            val finalRemainingBytes = root.listFiles()?.filter(::isManagedSidecar)
                ?.sumOf { it.length().coerceAtLeast(0L) } ?: 0L
            return PruneResult(
                deletedFiles = deleted,
                reclaimedBytes = reclaimed,
                remainingBytes = finalRemainingBytes,
            )
        }
    }
}

/**
 * WHOOP 5/MG banked high-rate bodies: packet type 52 (the historical IMU stream) and the type 47 v20/v21
 * optical and IMU records. The core keeps them, and they are not in the raw copy. Twin of Swift `isHighRateHistoryFrame`.
 */
internal fun bankedHighRate(frame: ByteArray) = frame.size >= 10 && when (frame[8].toInt()) {
    52 -> true
    47 -> frame[9].toInt() == 20 || frame[9].toInt() == 21
    else -> false
}
