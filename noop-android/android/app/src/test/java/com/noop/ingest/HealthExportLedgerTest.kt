package com.noop.ingest

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/**
 * RC-H4.1a: unit tests for [HealthExportLedger] verifying fingerprint stability, delta selection,
 * 24-hour daily full-write repair cadence, seconds-scale revisions, and core-unavailable fallback.
 */
class HealthExportLedgerTest {

    @Test
    fun `vital fingerprints are deterministic across locales and signed zero`() {
        val prev = Locale.getDefault()
        try {
            Locale.setDefault(Locale.US)
            val usHrv = HealthExportLedger.vitalFingerprint("hrv", "2026-11-28", 1_795_800_000L, 81.9234)
            val usZero = HealthExportLedger.vitalFingerprint("spo2", "2026-11-28", 1_795_800_000L, 0.0)
            Locale.setDefault(Locale.GERMANY)
            val deHrv = HealthExportLedger.vitalFingerprint("hrv", "2026-11-28", 1_795_800_000L, 81.9234)
            val deNegZero = HealthExportLedger.vitalFingerprint("spo2", "2026-11-28", 1_795_800_000L, -0.0)
            assertEquals(usHrv, deHrv)
            assertEquals(usZero, deNegZero)
            assertTrue(usHrv.contains("81.9234"))
        } finally {
            Locale.setDefault(prev)
        }
    }

    @Test
    fun `sleep fingerprint changes when stages change even with identical wake time`() {
        val base = HealthExportPlan.SleepPlan(
            clientId = "noop-sleep-1795800000",
            startSec = 1_795_800_000L,
            endSec = 1_795_825_200L,
            stages = listOf(
                HealthExportPlan.StagePlan(1_795_800_000L, 1_795_810_000L, HealthExportPlan.StageKind.LIGHT),
                HealthExportPlan.StagePlan(1_795_810_000L, 1_795_825_200L, HealthExportPlan.StageKind.DEEP),
            ),
        )
        val same = base.copy()
        val restaged = base.copy(
            stages = listOf(
                HealthExportPlan.StagePlan(1_795_800_000L, 1_795_810_000L, HealthExportPlan.StageKind.LIGHT),
                HealthExportPlan.StagePlan(1_795_810_000L, 1_795_825_200L, HealthExportPlan.StageKind.REM),
            ),
        )
        assertEquals(HealthExportLedger.sleepFingerprint(base), HealthExportLedger.sleepFingerprint(same))
        assertNotEquals(HealthExportLedger.sleepFingerprint(base), HealthExportLedger.sleepFingerprint(restaged))
    }

    @Test
    fun `selectForWrite emits only changed records in delta mode and all records on forceAll or fallback`() {
        val entries = listOf(
            HealthExportLedger.Entry("noop-hrv-2026-11-27", "fp-1"),
            HealthExportLedger.Entry("noop-hrv-2026-11-28", "fp-2"),
        )
        val planned = mapOf(
            "noop-hrv-2026-11-27" to HealthExportLedger.Planned("noop-hrv-2026-11-27", 1_795_700_000L, needsSave = false),
            "noop-hrv-2026-11-28" to HealthExportLedger.Planned("noop-hrv-2026-11-28", 1_795_800_000L, needsSave = true),
        )

        val delta = HealthExportLedger.selectForWrite(entries, planned, fallbackVersionSec = 1_795_900_000L, forceAll = false)
        assertEquals(listOf("noop-hrv-2026-11-28"), delta.map { it.first.id })
        assertEquals(1_795_800_000L, delta.single().second.revision)

        val forced = HealthExportLedger.selectForWrite(entries, planned, fallbackVersionSec = 1_795_900_000L, forceAll = true)
        assertEquals(entries.map { it.id }, forced.map { it.first.id })
        assertEquals(listOf(1_795_700_000L, 1_795_800_000L), forced.map { it.second.revision })

        val fallback = HealthExportLedger.selectForWrite(entries, planned = null, fallbackVersionSec = 1_795_900_000L, forceAll = false)
        assertEquals(entries.map { it.id }, fallback.map { it.first.id })
        assertTrue(fallback.all { it.second.revision == 1_795_900_000L })
    }

    @Test
    fun `fullWriteDue enforces 24 hour daily repair cadence`() {
        val dayMs = HealthExportLedger.FULL_WRITE_INTERVAL_MS
        val t0 = 1_795_800_000_000L
        assertTrue(HealthExportLedger.fullWriteDue(lastFullWriteAtMs = 0L, nowMs = t0))
        assertFalse(HealthExportLedger.fullWriteDue(lastFullWriteAtMs = t0, nowMs = t0 + dayMs - 1L))
        assertTrue(HealthExportLedger.fullWriteDue(lastFullWriteAtMs = t0, nowMs = t0 + dayMs))
        assertTrue(HealthExportLedger.fullWriteDue(lastFullWriteAtMs = t0 + 10_000L, nowMs = t0))
    }

    @Test
    fun `plan commit and invalidate wire JSON payloads and degrade cleanly on null or error`() {
        val seenCalls = mutableListOf<Pair<String, String>>()
        val fakeCore: (String, String) -> String? = { op, args ->
            seenCalls += op to args
            when (op) {
                "health.planExports" -> {
                    val req = JSONObject(args)
                    val floor = req.getLong("versionFloor")
                    val items = req.getJSONArray("items")
                    val versions = JSONArray()
                    for (i in 0 until items.length()) {
                        val id = items.getJSONObject(i).getString("id")
                        versions.put(
                            JSONObject()
                                .put("id", id)
                                .put("revision", floor + i)
                                .put("needsSave", i == 0),
                        )
                    }
                    JSONObject().put("versions", versions).toString()
                }
                "health.commitExports", "health.invalidateExports" -> """{"ok":true}"""
                else -> """{"error":"unknownOp"}"""
            }
        }

        val entries = listOf(
            HealthExportLedger.Entry("noop-hrv-2026-11-28", "fp-a"),
            HealthExportLedger.Entry("noop-rhr-2026-11-28", "fp-b"),
        )
        val planned = HealthExportLedger.plan(entries, versionFloorSec = 1_795_800_000L, callCore = fakeCore)
        assertEquals(2, planned?.size)
        assertEquals(true, planned?.get("noop-hrv-2026-11-28")?.needsSave)
        assertEquals(false, planned?.get("noop-rhr-2026-11-28")?.needsSave)
        assertEquals(1_795_800_000L, planned?.get("noop-hrv-2026-11-28")?.revision)

        assertTrue(HealthExportLedger.commit(listOf(planned!!.getValue("noop-hrv-2026-11-28")), callCore = fakeCore))
        assertTrue(HealthExportLedger.invalidate(listOf("noop-sleep-1795700000"), callCore = fakeCore))
        assertEquals(
            listOf("health.planExports", "health.commitExports", "health.invalidateExports"),
            seenCalls.map { it.first },
        )

        // Core unavailable or error JSON degrades cleanly to null / false.
        assertNull(HealthExportLedger.plan(entries, callCore = { _, _ -> null }))
        assertNull(HealthExportLedger.plan(entries, callCore = { _, _ -> """{"error":"noStore"}""" }))
        assertFalse(HealthExportLedger.commit(listOf(planned.getValue("noop-hrv-2026-11-28")), callCore = { _, _ -> null }))
        assertFalse(HealthExportLedger.invalidate(listOf("noop-sleep-1795700000"), callCore = { _, _ -> """{"error":"noStore"}""" }))
    }
}
