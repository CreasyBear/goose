package com.noop.ble

import com.noop.core.StrapReadings
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Takes live readings in place of the core and keeps what it was handed. It makes no rows: which number is a heart rate is
 * the core's rule, and `LiveReadingsReachTheStoreTest` asks the packaged core on the emulator.
 */
internal class LiveStoreStandIn {
    @Volatile var refuses = false

    /** What the core was asked, oldest first, also when it refused. */
    val asked = CopyOnWriteArrayList<JSONObject>()
    private val stored = CopyOnWriteArrayList<JSONObject>()

    fun answer(op: String, args: String): String? {
        if (op != "live.storeReadings" && op != "live.storeFrames") return null
        val batch = JSONObject(args)
        asked += batch
        if (refuses) return """{"error":"writeFailed"}"""
        stored += batch
        return """{"readRows":{"hr":1},"newRows":{"hr":1}}"""
    }

    /** The readings that were stored, in the order they came to the core. */
    fun readings(strap: String? = null): List<JSONObject> = all("readings", strap)

    /** The frames that were stored, in the order they came to the core. */
    fun frames(strap: String? = null): List<JSONObject> = all("frames", strap)

    private fun all(kind: String, strap: String?): List<JSONObject> =
        stored.filter { it.has(kind) && (strap == null || it.getString("deviceId") == strap) }
            .flatMap { batch -> batch.getJSONArray(kind).let { of -> List(of.length()) { of.getJSONObject(it) } } }

    fun bpm(strap: String? = null): List<Int> = readings(strap).map { it.getInt("bpm") }
    fun straps(): Set<String> = stored.map { it.getString("deviceId") }.toSet()
}

internal fun JSONArray.ints(): List<Int> = List(length()) { getInt(it) }

/** The readings of the standard service that still wait for the core. */
internal fun WhoopBleClient.waitingReadings(): List<StrapReadings> =
    synchronized(assembly.livePersistence.collectorLock) { assembly.livePersistence.standardReadings.toList() }
