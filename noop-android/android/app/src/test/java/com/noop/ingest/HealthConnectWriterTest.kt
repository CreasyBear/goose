package com.noop.ingest

import androidx.health.connect.client.records.HeartRateVariabilityRmssdRecord
import androidx.health.connect.client.records.OxygenSaturationRecord
import androidx.health.connect.client.records.RespiratoryRateRecord
import androidx.health.connect.client.records.RestingHeartRateRecord
import com.noop.data.DailyMetric
import com.noop.data.MetricSeriesRow
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.util.concurrent.Executors

/**
 * RC-H4.1a: verifies Health Connect SDK range guards (out-of-range HRV/RHR/Resp/VO2 max
 * skipped individually without failing valid siblings) and PII-safe exception telemetry formatting.
 */
class HealthConnectWriterTest {

    private val zone: ZoneId = ZoneId.of("UTC")
    private val version = 1_795_800_000L

    @Test
    fun `out of range HRV is skipped without failing valid RHR and Resp siblings`() {
        val dayWithHighHrv = DailyMetric(
            deviceId = "my-whoop-noop",
            day = "2026-11-28",
            restingHr = 46,
            avgHrv = 245.5, // above HC SDK cap of 200.0 ms
            respRateBpm = 14.8,
        )
        val dayWithLowHrv = DailyMetric(
            deviceId = "my-whoop-noop",
            day = "2026-11-27",
            restingHr = 48,
            avgHrv = 0.4, // below HC SDK floor of 1.0 ms
            respRateBpm = 15.1,
        )
        val dayWithNonFiniteHrv = DailyMetric(
            deviceId = "my-whoop-noop",
            day = "2026-11-26",
            restingHr = 50,
            avgHrv = Double.NaN,
            respRateBpm = 14.2,
        )

        val records = HealthConnectWriter.buildDailyVitalRecords(
            days = listOf(dayWithHighHrv, dayWithLowHrv, dayWithNonFiniteHrv),
            vitalsAt = emptyMap(),
            version = version,
            zone = zone,
        )

        assertEquals(0, records.count { it is HeartRateVariabilityRmssdRecord })
        assertEquals(3, records.count { it is RestingHeartRateRecord })
        assertEquals(3, records.count { it is RespiratoryRateRecord })
    }

    @Test
    fun `out of range RHR Resp and VO2max are skipped while exact SDK boundary values succeed`() {
        val outOfRange = DailyMetric(
            deviceId = "my-whoop-noop",
            day = "2026-11-25",
            restingHr = 350,
            avgHrv = 81.9,
            respRateBpm = 1005.0,
        )
        val boundariesLow = DailyMetric(
            deviceId = "my-whoop-noop",
            day = "2026-11-26",
            restingHr = 1,
            avgHrv = 1.0,
            respRateBpm = 0.0,
        )
        val boundariesHigh = DailyMetric(
            deviceId = "my-whoop-noop",
            day = "2026-11-27",
            restingHr = 300,
            avgHrv = 200.0,
            respRateBpm = 1000.0,
        )

        val records = HealthConnectWriter.buildDailyVitalRecords(
            days = listOf(outOfRange, boundariesLow, boundariesHigh),
            vitalsAt = emptyMap(),
            version = version,
            zone = zone,
        )
        // outOfRange contributes only HRV (1); the two boundary rows contribute three records each.
        assertEquals(7, records.size)
        assertEquals(3, records.count { it is HeartRateVariabilityRmssdRecord })
        assertEquals(2, records.count { it is RestingHeartRateRecord })
        assertEquals(2, records.count { it is RespiratoryRateRecord })

        val vo2 = HealthConnectWriter.buildVo2MaxRecords(
            rows = listOf(
                MetricSeriesRow("my-whoop-noop", "2026-11-21", "vo2max_est", 105.0),
                MetricSeriesRow("my-whoop-noop", "2026-11-28", "vo2max_est", 52.4),
            ),
            version = version,
            zone = zone,
        )
        assertEquals(1, vo2.size)
    }

    @Test
    fun `stale computed SpO2 never reaches Health Connect writeback`() {
        val stale = DailyMetric("whoop-SYNTH01-noop", "2025-02-10", restingHr = 51, spo2Pct = 95.0)
        val records = HealthConnectWriter.buildDailyVitalRecords(listOf(stale), emptyMap(), version, zone)
        assertEquals(51L, records.filterIsInstance<RestingHeartRateRecord>().single().beatsPerMinute)
        assertEquals(0, records.count { it is OxygenSaturationRecord })
        assertFalse("android.permission.health.WRITE_OXYGEN_SATURATION" in HealthConnectWriter.PERMISSIONS)
    }

    @Test
    fun `formatWritebackFailureDetail reports class and HC SDK frame without leaking raw message`() {
        val err = IllegalArgumentException("secret user value 245.5 ms on 2026-11-28")
        err.stackTrace = arrayOf(
            StackTraceElement("com.noop.ingest.HealthConnectWriter", "writeLocked", "HealthConnectWriter.kt", 210),
            StackTraceElement(
                "androidx.health.connect.client.records.HeartRateVariabilityRmssdRecord",
                "<init>",
                "HeartRateVariabilityRmssdRecord.kt",
                47,
            ),
        )
        val detail = formatWritebackFailureDetail("vitals", err)
        assertEquals(
            "vitals: java.lang.IllegalArgumentException sdkFrame=androidx.health.connect.client.records.HeartRateVariabilityRmssdRecord.<init>:47",
            detail,
        )
        assertFalse("must never leak raw message", detail.contains("secret"))
        assertFalse("must never leak raw metric value", detail.contains("245.5"))

        val noSdkFrame = RuntimeException("sensitive text")
        noSdkFrame.stackTrace = arrayOf(
            StackTraceElement("com.noop.ingest.HealthConnectWriter", "writeLocked", "HealthConnectWriter.kt", 120),
        )
        val unavailable = formatWritebackFailureDetail("setup", noSdkFrame)
        assertEquals("setup: java.lang.RuntimeException sdkFrame=unavailable", unavailable)
        assertFalse(unavailable.contains("sensitive"))
    }

    @Test
    fun `writebackResult statusCode prioritizes permission denied over remote error`() {
        val ok = WritebackResult(0, emptyList())
        assertTrue(ok.ok)
        assertEquals("OK", ok.statusCode)

        val remote = WritebackResult(0, listOf(WritebackFailure.REMOTE_ERROR), failureDetails = listOf("vitals: RemoteException"))
        assertFalse(remote.ok)
        assertEquals("REMOTE_ERROR", remote.statusCode)

        val both = WritebackResult(0, listOf(WritebackFailure.REMOTE_ERROR, WritebackFailure.PERMISSION_DENIED))
        assertEquals("PERMISSION_DENIED", both.statusCode)
    }

    @Test
    fun `write execution hops off caller thread onto Dispatchers IO`() {
        val callerExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "rc-h4-1a-fake-main") }
        val callerDispatcher = callerExecutor.asCoroutineDispatcher()
        try {
            runBlocking(callerDispatcher) {
                val callerThread = Thread.currentThread()
                assertTrue(callerThread.name.startsWith("rc-h4-1a-fake-main"))
                val workerThread = HealthConnectWriter.runWriteOffMain {
                    Thread.currentThread()
                }
                assertNotEquals(
                    "HealthConnectWriter.write must never execute SQLite/JNI ledger work on caller thread",
                    callerThread,
                    workerThread,
                )
                assertFalse(
                    "HealthConnectWriter.write must switch off fake-main onto Dispatchers.IO",
                    workerThread.name.startsWith("rc-h4-1a-fake-main"),
                )
            }
        } finally {
            callerDispatcher.close()
        }
    }
}
