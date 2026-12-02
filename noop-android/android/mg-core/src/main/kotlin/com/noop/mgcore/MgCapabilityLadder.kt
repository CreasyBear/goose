package com.noop.mgcore

import java.security.MessageDigest

data class ConfigRead(val opcode: Int, val key: String, val value: String)
data class RangeSample(val second: Long, val writePage: Long, val capacity: Long)
data class CapabilityRow(val name: String, val verdict: String, val canStart: Boolean, val canReturn: Boolean)

object MgCapabilityLadder {
    val readOpcodes get() = setOf(115,116,117,118,121,128)
    fun snapshot(rows: List<ConfigRead>): String? {
        require(rows.all { it.opcode in readOpcodes })
        if (rows.isEmpty()) return null
        val digest = MessageDigest.getInstance("SHA-256")
        val ordered = rows.sortedWith(compareBy(ConfigRead::opcode, ConfigRead::key, ConfigRead::value))
        for (row in ordered) for (field in listOf(row.opcode.toString(), row.key, row.value)) {
            val bytes = field.toByteArray(Charsets.UTF_8)
            digest.update(java.nio.ByteBuffer.allocate(4).putInt(bytes.size).array())
            digest.update(bytes)
        }
        val prefix = digest.digest().take(6).joinToString("") { "%02x".format(it) }
        val keys = rows.filter { it.opcode !in setOf(115,117) }
            .distinctBy { (it.opcode in setOf(118,128)) to it.key }.size
        return "SNAPSHOT · $keys KEYS · $prefix"
    }

    fun partial(completed: Int, expected: Int?) = "PARTIAL · $completed/${expected ?: "?"} KEYS"

    fun pagesPerHour(first: RangeSample, last: RangeSample): Double? {
        if (last.second <= first.second || first.capacity <= 0 || first.capacity != last.capacity ||
            first.writePage !in 0 until first.capacity || last.writePage !in 0 until last.capacity) return null
        val pages = (last.writePage-first.writePage+first.capacity)%first.capacity
        return 3600.0*pages/(last.second-first.second)
    }

    fun rows(snapshot: String?, consent: Boolean, connectedMg: Boolean, mayRun: Boolean, imuActive: Boolean = false) = listOf(
        CapabilityRow("0  Passive Recon", snapshot ?: "No read-back", connectedMg, true),
        CapabilityRow("1  Clasp ECG", if (mayRun) "Session active" else "R17 · 100 Hz", consent && connectedMg && !mayRun && !imuActive, true),
        CapabilityRow("2  IMU Sessions", if (imuActive) "Session active" else "6 axes · 100 Hz", connectedMg && !mayRun && !imuActive, imuActive))
}
