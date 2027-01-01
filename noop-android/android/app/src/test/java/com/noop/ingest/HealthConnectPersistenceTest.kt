package com.noop.ingest

import com.noop.data.StoreWhoopDao
import com.noop.data.DailyMetric
import com.noop.data.DeviceRow
import com.noop.data.SleepSession
import com.noop.data.WhoopDao
import com.noop.data.WhoopRepository
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException

class HealthConnectPersistenceTest {
    @Test
    fun sparseFileImportSurvivesAndFailedWakeDayRetriesWithoutAdvancingToken() = runBlocking {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { db ->
            db.exec("CREATE TABLE dailyMetric (deviceId TEXT, day TEXT, totalSleepMin REAL, restingHr INTEGER, avgHrv REAL, " +
                "spo2Pct REAL, respRateBpm REAL, exerciseCount INTEGER, PRIMARY KEY (deviceId, day))")
            db.exec("CREATE TABLE sleepSession (deviceId TEXT, startTs INTEGER, endTs INTEGER, stagesJSON TEXT, " +
                "PRIMARY KEY (deviceId, startTs))")
            val fileDay = "2026-06-10"
            val gapDay = "2026-06-11"
            val computedDay = "2026-06-12"
            db.exec("INSERT INTO dailyMetric (deviceId, day, avgHrv) VALUES ('my-whoop', '$fileDay', 91), " +
                "('whoop-sibling-noop', '$fileDay', 49), ('whoop-sibling-noop', '$computedDay', 50), " +
                "('my-whoop', '2020-01-01', 80)")
            db.exec("INSERT INTO sleepSession (deviceId, startTs, endTs) VALUES ('my-whoop', 10, 20)")
            db.exec("CREATE TRIGGER interrupt_sleep BEFORE INSERT ON sleepSession WHEN NEW.startTs = 50 " +
                "BEGIN SELECT RAISE(ABORT, 'interrupted'); END")
            val repo = WhoopRepository(SqliteWakeDayDao(db))
            val rows = listOf(DailyMetric("my-whoop", fileDay, avgHrv = 35.0),
                              DailyMetric("my-whoop", gapDay, avgHrv = 77.0, totalSleepMin = 6.0),
                              DailyMetric("my-whoop", computedDay, avgHrv = 55.0))
            val sessions = mapOf(fileDay to listOf(SleepSession("my-whoop", 11, 21)),
                gapDay to listOf(SleepSession("my-whoop", 30, 40), SleepSession("my-whoop", 50, 60)),
                computedDay to listOf(SleepSession("my-whoop", 70, 80)))
            var token = "previous"
            suspend fun sync() = HealthConnectImporter.withCommittedChangesToken("next", { token = it }) {
                HealthConnectImporter.saveWakeDays(repo, rows, sessions, mutableListOf())
            }

            try {
                sync()
                fail("Expected interruption at the second session")
            } catch (e: SQLException) {
                assertTrue(e.message.orEmpty().contains("interrupted"))
            }
            assertEquals("previous", token)
            assertEquals(listOf(91L), db.longs("SELECT avgHrv FROM dailyMetric WHERE deviceId = 'my-whoop' AND day = '$fileDay'"))
            assertEquals(emptyList<Long>(), db.longs("SELECT avgHrv FROM dailyMetric WHERE day = '$gapDay'"))
            assertEquals(listOf(10L), db.longs("SELECT startTs FROM sleepSession ORDER BY startTs"))

            db.exec("DROP TRIGGER interrupt_sleep")
            sync()
            sync() // replay is idempotent
            assertEquals("next", token)
            assertEquals(listOf(91L, 77L), db.longs("SELECT avgHrv FROM dailyMetric WHERE deviceId = 'my-whoop' AND day >= '$fileDay' ORDER BY day"))
            assertEquals(listOf(10L, 30L, 50L), db.longs("SELECT startTs FROM sleepSession ORDER BY startTs"))
        }
    }

    private class SqliteWakeDayDao(private val db: Connection) : WhoopDao by StoreWhoopDao() {
        override suspend fun device(id: String): DeviceRow? = null
        override suspend fun upsertDevice(device: DeviceRow) = Unit
        override suspend fun dailyMetricDeviceIds(): List<String> =
            db.prepareStatement("SELECT DISTINCT deviceId FROM dailyMetric").use { stmt ->
                stmt.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
            }

        override suspend fun dailyMetricDays(deviceId: String, days: List<String>): List<String> {
            if (days.isEmpty()) return emptyList()
            val sql = "SELECT day FROM dailyMetric WHERE deviceId = ? AND day IN (${days.joinToString { "?" }})"
            val args = listOf(deviceId) + days
            return db.prepareStatement(sql).use { stmt ->
                args.forEachIndexed { i, value -> stmt.setObject(i + 1, value) }
                stmt.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
            }
        }

        override suspend fun commitHealthConnectWakeDay(metric: DailyMetric, sessions: List<SleepSession>): Boolean {
            db.autoCommit = false
            try {
                val inserted = db.prepareStatement(
                    "INSERT INTO dailyMetric (deviceId, day, avgHrv, totalSleepMin) VALUES (?, ?, ?, ?) " +
                        "ON CONFLICT(deviceId, day) DO NOTHING"
                ).use { stmt ->
                    listOf(metric.deviceId, metric.day, metric.avgHrv, metric.totalSleepMin)
                        .forEachIndexed { i, value -> stmt.setObject(i + 1, value) }
                    stmt.executeUpdate() == 1
                }
                if (inserted) db.prepareStatement(
                    "INSERT INTO sleepSession (deviceId, startTs, endTs, stagesJSON) VALUES (?, ?, ?, ?) " +
                        "ON CONFLICT(deviceId, startTs) DO NOTHING"
                ).use { stmt ->
                    for (session in sessions) {
                        listOf(session.deviceId, session.startTs, session.endTs, session.stagesJSON)
                            .forEachIndexed { i, value -> stmt.setObject(i + 1, value) }
                        stmt.executeUpdate()
                    }
                }
                db.commit()
                return inserted
            } catch (e: SQLException) {
                db.rollback()
                throw e
            } finally {
                db.autoCommit = true
            }
        }
    }

    private fun Connection.exec(sql: String) { createStatement().use { it.execute(sql) } }

    private fun Connection.longs(sql: String): List<Long> = createStatement().use { stmt ->
        stmt.executeQuery(sql).use { rows -> buildList { while (rows.next()) add(rows.getLong(1)) } }
    }
}
