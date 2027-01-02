package com.noop.push

import com.noop.core.AppendLimit
import com.noop.core.AppendPayload
import com.noop.core.DeviceId
import com.noop.core.CoreStoreError
import com.noop.core.PushDeviceSummary
import com.noop.core.PushDevicesReply
import com.noop.core.Result
import com.noop.core.PushDevicesRequest
import com.noop.core.PushPageRequest
import com.noop.core.PushRecordRequest
import com.noop.core.PushWindowRequest
import com.noop.core.RowId
import com.noop.core.SnapshotLimit
import com.noop.core.StorePort
import com.noop.core.StrictJsonObject
import com.noop.core.requireStore
import org.json.JSONObject

internal object PushDeviceDiscovery {
    suspend fun discover(
        query: suspend (PushDevicesRequest) -> Result<PushDevicesReply, CoreStoreError> = { StorePort.pushDevices(it) },
    ): Result<List<PushDeviceSummary>, CoreStoreError> =
        discover(com.noop.core.PushCapabilities(append = true, mutable = true), query)

    suspend fun discover(
        capabilities: com.noop.core.PushCapabilities,
        query: suspend (PushDevicesRequest) -> Result<PushDevicesReply, CoreStoreError>,
    ): Result<List<PushDeviceSummary>, CoreStoreError> = query(PushDevicesRequest(capabilities)).map { reply ->
        reply.value.filter { it.deviceId.value.isNotBlank() }.distinctBy { it.deviceId }.sortedBy { it.deviceId.value }
    }
}

/** StorePort checks the byte budget in the same snapshot as the read. The external protocol
 * still owns natural key order, cursor fingerprints and batch encoding. */
class PushDao internal constructor(private val port: StorePort) : PushSnapshotSource {
    override suspend fun knownDeviceIds(capabilities: PushCapabilities): List<String> {
        val supported = com.noop.core.PushCapabilities(
            append = capabilities.appendTables.isNotEmpty(),
            mutable = capabilities.mutableTables.isNotEmpty(),
        )
        return PushDeviceDiscovery.discover(supported, port::pushDevices).requireStore().map { it.deviceId.value }
    }

    override suspend fun appendRecordAt(table: PushAppendTable, deviceId: String, rowId: Long): PushAppendRecord? {
        val request = PushRecordRequest(com.noop.core.PushAppendTable.valueOf(table.name), DeviceId(deviceId), RowId(rowId))
        val row = port.pushRecord(request).requireStore().value ?: return null
        if (row.rowId.value != rowId) throw PushProtocolException("Unexpected push record")
        return row.record(table)
    }

    override suspend fun appendRows(
        table: PushAppendTable,
        deviceId: String,
        afterRowId: Long,
        limit: Int,
    ): List<PushAppendRecord> {
        require(limit in 1..PushProtocol.MAX_RECORDS + 1)
        val request = PushPageRequest(
            com.noop.core.PushAppendTable.valueOf(table.name), DeviceId(deviceId), RowId(afterRowId), AppendLimit(limit),
        )
        val rows = port.pushPage(request).requireStore().value
        if (rows.size > limit) throw PushProtocolException("Oversized push page")
        var cursor = afterRowId
        return rows.map { row ->
            if (row.rowId.value <= cursor) throw PushProtocolException("Non-advancing push cursor")
            cursor = row.rowId.value
            row.record(table)
        }
    }

    override suspend fun mutableRows(
        table: PushMutableTable,
        deviceId: String,
        window: PushWindow,
        limit: Int,
    ): List<PushMutableRecord> {
        require(limit in 1..PushProtocol.MAX_MUTABLE_SNAPSHOT_RECORDS + 1)
        val bounds = when (table) {
            PushMutableTable.DAILY_METRIC, PushMutableTable.JOURNAL ->
                com.noop.core.PushWindow(fromDay = window.fromDay, toDay = window.toDay)
            PushMutableTable.SLEEP_SESSION, PushMutableTable.WORKOUT ->
                com.noop.core.PushWindow(startTsInclusive = window.startTsInclusive, endTsExclusive = window.endTsExclusive)
        }
        val request = PushWindowRequest(
            com.noop.core.PushMutableTable.valueOf(table.name), DeviceId(deviceId), bounds, SnapshotLimit(limit),
        )
        val rows = port.pushWindow(request).requireStore().value
        if (rows.size > limit) throw PushProtocolException("Oversized push window")
        return rows.map { PushMutableRecord(naturalKey(table, it.key), fields(it.data)) }
    }

    private fun AppendPayload.record(table: PushAppendTable) = PushAppendRecord(rowId.value, naturalKey(table, key), fields(data))

    // Object member order from the transport is immaterial. The external cursor uses registry order.
    private fun naturalKey(table: PushTable, raw: String): Map<String, Any?> {
        val values = fields(raw)
        val order = when (table) {
            PushAppendTable.RR_INTERVAL -> listOf("ts", "rrMs", "seq")
            PushAppendTable.EVENT -> listOf("ts", "kind")
            PushMutableTable.WORKOUT -> listOf("startTs", "sport")
            PushMutableTable.JOURNAL -> listOf("day", "question")
            else -> return values
        }
        if (values.keys != order.toSet()) throw PushProtocolException("Invalid push key")
        return order.associateWith(values::get)
    }

    private fun fields(raw: String): Map<String, Any?> {
        val obj = StrictJsonObject.parse(raw) ?: throw PushProtocolException("Invalid push object")
        return obj.keys().asSequence().associateWith { name ->
            when (val value = obj.get(name)) {
                JSONObject.NULL -> null
                is Boolean, is String, is Long -> value
                else -> StrictJsonObject.finiteDouble(value) ?: throw PushProtocolException("Invalid push value")
            }
        }
    }
}
