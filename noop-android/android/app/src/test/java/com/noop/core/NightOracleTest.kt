package com.noop.core

import com.noop.biohack.BiohackJsonCodec
import com.noop.domain.GooseSessionClocks
import com.noop.ui.recovery.GooseSpo2Data
import com.noop.biohack.resolveTodayRow
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.sql.DriverManager
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime

class NightOracleTest {
    @Test fun projectNightStore() {
        val dir = System.getenv("NOOP_NIGHT_ORACLE_DIR")
        assumeTrue("run through scripts/compare-night", dir != null)
        val root = File(requireNotNull(dir))
        val scenario = JSONObject(File(root, "scenario.json").readText())
        val wire = JSONObject(File(root, "wire.json").readText())
        val zone = ZoneId.of(scenario.getString("zone"))
        fun date(epoch: Long) = Instant.ofEpochSecond(epoch).atZone(zone).toLocalDate().toString()
        fun json(vararg fields: Pair<String, Any?>) = JSONObject().apply {
            for ((key, value) in fields) put(key, value ?: JSONObject.NULL)
        }
        val db = File(root, "night.sqlite").toURI().rawPath
        DriverManager.getConnection("jdbc:sqlite:file:$db?mode=ro").use { conn ->
            val active = conn.createStatement().use { statement ->
                statement.executeQuery("SELECT id FROM pairedDevice WHERE status = 'active'").use {
                    check(it.next()) { "no active pairing" }
                    it.getString(1).also { _ -> check(!it.next()) { "multiple active pairings" } }
                }
            }
            val hc = conn.prepareStatement("SELECT day, value FROM metricSeries WHERE deviceId = ? AND key = ?").use { query ->
                query.setString(1, GooseSpo2Data.HC_DEVICE_ID)
                query.setString(2, GooseSpo2Data.SPO2_KEY)
                query.executeQuery().use { rows -> buildMap { while (rows.next()) put(rows.getString(1), rows.getDouble(2)) } }
            }
            val doses = conn.createStatement().use { statement ->
                statement.executeQuery("SELECT payload FROM dose_logs").use { rows ->
                    buildList { while (rows.next()) add(BiohackJsonCodec.decodeDose(rows.getString(1))) }
                }
            }
            val rows = requireNotNull(CoreDailyRows.parse(wire.getString("rows"), active))
            val nights = CoreRead.parseNights(wire.getString("nights")).associateBy { date(it.endTs) }
            val blocks = requireNotNull(CoreSleepSessions.parse(wire.getString("blocks"), active))
                .associateBy { it.startTsAdjusted ?: it.startTs }
            fun source(key: String, day: String) = wire.getJSONObject("sources").getJSONObject(key)
                .optString(day).takeIf(String::isNotEmpty)
            fun metric(value: Double?, source: String?) = json("value" to value, "source" to source)
            val days = JSONObject()
            for (row in rows) {
                val key = row.day
                val night = nights[key]
                val spo2 = GooseSpo2Data.resolveDaySpo2(key, row, hc)
                val spo2Source = when (spo2) {
                    is GooseSpo2Data.ResolvedDaySpo2.HealthConnect -> GooseSpo2Data.HC_DEVICE_ID
                    is GooseSpo2Data.ResolvedDaySpo2.Absent -> null
                    else -> source("spo2", key)
                }
                days.put(key, json(
                    "sleep" to json("minutes" to row.totalSleepMin, "startTs" to night?.startTs, "endTs" to night?.endTs,
                        "source" to night?.let { blocks[it.startTs]?.deviceId }, "nightRef" to night?.nightRef?.toJson()),
                    "hrv" to metric(row.avgHrv, source("hrv", key)), "strain" to metric(row.strain, source("strain", key)),
                    "charge" to metric(row.recovery, source("recovery", key)), "spo2" to metric(spo2.spo2Pct, spo2Source),
                ))
            }
            val probes = scenario.getJSONObject("rollover")
            val today = JSONObject()
            for (probe in probes.keys()) {
                val now = ZonedDateTime.parse(probes.getString(probe)).withZoneSameInstant(zone)
                val selected = resolveTodayRow(rows, GooseSessionClocks.fixed(now.toInstant(), now.zone).capture().logicalDay.toString(), now.toLocalDate().toString())
                today.put(probe, json("day" to selected?.day, "source" to active))
            }
            val doseRows = JSONObject()
            for (dose in doses) {
                doseRows.put(dose.id, json("mg" to dose.doseMg, "compound" to dose.compoundId, "takenAt" to dose.takenAtEpochSec))
            }
            // No "doseControl": the Kotlin control-night selector (`buildWithoutCompoundOutcomes`) was never called by
            // the app and is deleted; `scripts/compare-night` no longer asks Android for that key.
            File(root, "android.json").writeText(json("today" to today, "days" to days, "doses" to doseRows).toString())
        }
    }
}
