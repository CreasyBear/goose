package com.noop.data

import com.noop.core.StorageCount
import com.noop.core.StorageFootprintRequest
import com.noop.core.StorageTable
import com.noop.core.StorePort
import com.noop.core.requireStore

/** The native reader measures sampled payload bytes, including physical hot rows and cold blocks once.
 * Unknown keys and unreadable tables have no estimate. The public diagnostic still reports Int bytes. */
internal class StorageFootprint(@Suppress("unused") db: WhoopDatabase) {
    suspend fun byteEstimates(rowCounts: Map<String, Int>, sampleRows: Int = 500): Map<String, Int> {
        val counts = StorageTable.entries.mapNotNull { table ->
            rowCounts[table.name]?.let { StorageCount(key = table, count = it.coerceAtLeast(0)) }
        }
        val reply = StorePort.storageFootprint(StorageFootprintRequest(
            logicalCounts = counts, sampleRows = sampleRows.coerceAtLeast(1),
        )).requireStore()
        return buildMap {
            for (table in reply.value) {
                val bytes = table.bytes ?: continue
                put(table.key.name, bytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            }
        }
    }
}
