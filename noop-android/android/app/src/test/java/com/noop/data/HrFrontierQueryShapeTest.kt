package com.noop.data

import com.noop.core.CoreHydratedStore
import java.sql.Connection
import java.util.Properties
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * #908: behavioral verification of [WhoopDao.latestHrSampleTs] and [WhoopRepository.latestHrSampleTsUnion]
 * across the two HR sensor tables (`hrSample` and `ppgHrSample`) on disposable in-memory SQLite storage.
 */
class HrFrontierQueryShapeTest {

    private lateinit var sqlite: Connection
    private lateinit var dao: StoreWhoopDao
    private lateinit var repo: WhoopRepository

    @Before
    fun setUp() {
        sqlite = org.sqlite.JDBC().connect("jdbc:sqlite::memory:", Properties()).apply {
            createStatement().use { st ->
                st.execute(
                    "CREATE TABLE hrSample (" +
                        "deviceId TEXT NOT NULL, ts INTEGER NOT NULL, bpm INTEGER NOT NULL, " +
                        "PRIMARY KEY (deviceId, ts))",
                )
                st.execute(
                    "CREATE TABLE ppgHrSample (" +
                        "deviceId TEXT NOT NULL, ts INTEGER NOT NULL, bpm REAL NOT NULL, conf REAL NOT NULL, " +
                        "PRIMARY KEY (deviceId, ts))",
                )
            }
        }
        CoreHydratedStore.rpcOverride = { op, argsJson ->
            val args = JSONObject(argsJson)
            if (op == "store.meta" && args.optString("kind") == "latestHrTs") {
                val deviceId = args.getString("deviceId")
                val latest = sqlite.prepareStatement(
                    "SELECT MAX(m) FROM (" +
                        "SELECT (SELECT MAX(ts) FROM hrSample WHERE deviceId = ?) AS m " +
                        "UNION ALL " +
                        "SELECT (SELECT MAX(ts) FROM ppgHrSample WHERE deviceId = ?) AS m" +
                        ")",
                ).use { ps ->
                    ps.setString(1, deviceId)
                    ps.setString(2, deviceId)
                    ps.executeQuery().use { rs ->
                        if (rs.next()) {
                            val v = rs.getLong(1)
                            if (rs.wasNull()) null else v
                        } else {
                            null
                        }
                    }
                }
                JSONObject().put("value", latest ?: JSONObject.NULL).toString()
            } else {
                null
            }
        }
        dao = StoreWhoopDao()
        repo = WhoopRepository(dao)
    }

    @After
    fun tearDown() {
        CoreHydratedStore.rpcOverride = null
        sqlite.close()
    }

    private fun insertHr(deviceId: String, ts: Long, bpm: Int = 64) {
        sqlite.prepareStatement("INSERT INTO hrSample(deviceId, ts, bpm) VALUES (?, ?, ?)").use { ps ->
            ps.setString(1, deviceId)
            ps.setLong(2, ts)
            ps.setInt(3, bpm)
            ps.executeUpdate()
        }
    }

    private fun insertPpgHr(deviceId: String, ts: Long, bpm: Double = 64.0) {
        sqlite.prepareStatement("INSERT INTO ppgHrSample(deviceId, ts, bpm, conf) VALUES (?, ?, ?, 0.95)").use { ps ->
            ps.setString(1, deviceId)
            ps.setLong(2, ts)
            ps.setDouble(3, bpm)
            ps.executeUpdate()
        }
    }

    @Test
    fun latestHrSampleTsKeepsThePerArmMaxShape() = runBlocking {
        // Seed merged sensor history (`whoop-active` + canonical `my-whoop`) with distinct latest timestamps
        // in each arm, plus a much later row belonging to an unrelated device.
        insertHr("whoop-active", 1_500L)
        insertPpgHr("my-whoop", 2_200L)
        insertHr("unrelated-device", 9_999L)
        insertPpgHr("unrelated-device", 10_500L)

        // Positive: the public HR frontier returns the greater stored timestamp for the requested union across both arms.
        assertEquals(2_200L, repo.latestHrSampleTsUnion("whoop-active"))

        // Negative control: remove only the winning `ppgHrSample` row; the remaining `hrSample` arm becomes the frontier.
        sqlite.prepareStatement("DELETE FROM ppgHrSample WHERE deviceId = ? AND ts = ?").use { ps ->
            ps.setString(1, "my-whoop")
            ps.setLong(2, 2_200L)
            ps.executeUpdate()
        }
        assertEquals(1_500L, repo.latestHrSampleTsUnion("whoop-active"))
    }

    @Test
    fun bothArmsAreAliasedForRoomsCompileTimeVerifier() = runBlocking {
        val device = "strap-arm-test"

        // Both arms empty -> null.
        assertNull(dao.latestHrSampleTs(device))
        assertNull(repo.latestHrSampleTs(device))

        // Negative / single-arm isolation 1: only `hrSample` populated (`ppgHrSample` empty yields absence without shadowing).
        insertHr(device, 1_100L)
        assertEquals(1_100L, dao.latestHrSampleTs(device))

        // Both arms populated with `ppgHrSample` winning (`1_800 > 1_100`).
        insertPpgHr(device, 1_800L)
        assertEquals(1_800L, dao.latestHrSampleTs(device))

        // Both arms populated with `hrSample` winning (`2_400 > 1_800`).
        insertHr(device, 2_400L)
        assertEquals(2_400L, dao.latestHrSampleTs(device))
        assertEquals(2_400L, repo.latestHrSampleTs(device))

        // Single-arm isolation 2: clear `hrSample` completely; `ppgHrSample` alone still resolves `1_800L`.
        sqlite.prepareStatement("DELETE FROM hrSample WHERE deviceId = ?").use { ps ->
            ps.setString(1, device)
            ps.executeUpdate()
        }
        assertEquals(1_800L, dao.latestHrSampleTs(device))
    }
}
