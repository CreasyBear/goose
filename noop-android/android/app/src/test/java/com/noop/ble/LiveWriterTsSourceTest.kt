package com.noop.ble

import android.os.Looper
import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import com.noop.ble.ledger.LinkClock
import com.noop.data.CoreWhoopDao
import com.noop.data.HrSample
import com.noop.data.RrInterval
import com.noop.data.WhoopDao
import com.noop.data.WhoopRepository
import com.noop.data.WriteClock
import com.noop.data.validateWriteClockReceiveTimes
import com.noop.protocol.Crc
import com.noop.protocol.DeviceFamily
import com.noop.protocol.PacketType
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowLooper
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.sql.Connection
import java.sql.Types
import java.util.Properties

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class LiveWriterTsSourceTest {
    private lateinit var db: Connection
    private lateinit var repo: WhoopRepository

    @Before
    fun openStore() {
        db = org.sqlite.JDBC().connect("jdbc:sqlite::memory:", Properties())
        exec(
            "CREATE TABLE hrSample (" +
                "deviceId TEXT NOT NULL, ts INTEGER NOT NULL, bpm INTEGER NOT NULL, " +
                "synced INTEGER NOT NULL DEFAULT 0, " +
                "ts_source TEXT NOT NULL DEFAULT 'unknown-legacy' " +
                "CHECK (ts_source IN ('phone-receipt','strap-clock-corrected','strap-clock-raw','imported','unknown-legacy')), " +
                "recv_ms INTEGER " +
                "CHECK (recv_ms IS NULL OR (typeof(recv_ms) = 'integer' AND recv_ms > 0)) " +
                "CHECK (recv_ms IS NOT NULL OR ts_source <> 'phone-receipt') " +
                "CHECK (recv_ms IS NULL OR ts_source <> 'unknown-legacy'), " +
                "PRIMARY KEY (deviceId, ts))",
        )
        exec(
            "CREATE TABLE hrSampleAlt (" +
                "deviceId TEXT NOT NULL, ts INTEGER NOT NULL, " +
                "ts_source TEXT NOT NULL CHECK (ts_source IN ('phone-receipt','strap-clock-corrected','strap-clock-raw','imported')), " +
                "bpm INTEGER NOT NULL, " +
                "recv_ms INTEGER " +
                "CHECK (recv_ms IS NULL OR (typeof(recv_ms) = 'integer' AND recv_ms > 0)) " +
                "CHECK (recv_ms IS NOT NULL OR ts_source <> 'phone-receipt'), " +
                "PRIMARY KEY (deviceId, ts, ts_source))",
        )
        exec(
            "CREATE TABLE rrInterval (" +
                "deviceId TEXT NOT NULL, ts INTEGER NOT NULL, rrMs INTEGER NOT NULL, " +
                "seq INTEGER NOT NULL DEFAULT 0, synced INTEGER NOT NULL DEFAULT 0, " +
                "ord INTEGER, srcChannel INTEGER, tsSuspect INTEGER, transport INTEGER, " +
                "ts_source TEXT NOT NULL DEFAULT 'unknown-legacy' " +
                "CHECK (ts_source IN ('phone-receipt','strap-clock-corrected','strap-clock-raw','imported','unknown-legacy')), " +
                "recv_ms INTEGER " +
                "CHECK (recv_ms IS NULL OR (typeof(recv_ms) = 'integer' AND recv_ms > 0)) " +
                "CHECK (recv_ms IS NOT NULL OR ts_source <> 'phone-receipt') " +
                "CHECK (recv_ms IS NULL OR ts_source <> 'unknown-legacy'), " +
                "PRIMARY KEY (deviceId, ts, rrMs, seq))",
        )

        val dao = Proxy.newProxyInstance(WhoopDao::class.java.classLoader, arrayOf(WhoopDao::class.java)) { _, method, a ->
            val args = a ?: emptyArray()
            when (method.name) {
                "insertHr" -> synchronized(db) {
                    @Suppress("UNCHECKED_CAST")
                    val rows = args[0] as List<HrSample>
                    val clock = args[1] as WriteClock
                    @Suppress("UNCHECKED_CAST")
                    val recvMs = args[2] as List<Long?>?
                    validateWriteClockReceiveTimes(clock, rows.size, recvMs)
                    val adjusted = args[3] as BooleanArray?
                    rows.mapIndexed { idx, row ->
                        val source = clock.wireTag(adjusted?.get(idx) == true)
                        val receipt = recvMs?.get(idx)
                        val changed = execPrepared(
                            CoreWhoopDao.SQL_INSERT_HR,
                            listOf(row.deviceId, row.ts, row.bpm, row.synced, source, receipt),
                        )
                        val primaryId = if (changed == 0) -1L else lastRowId()
                        execPrepared(CoreWhoopDao.SQL_INSERT_HR_ALT,
                            listOf(row.deviceId, row.ts, source, row.bpm, receipt, row.deviceId, row.ts, source))
                        primaryId
                    }
                }
                "insertRr" -> synchronized(db) {
                    @Suppress("UNCHECKED_CAST")
                    val rows = args[0] as List<RrInterval>
                    val clock = args[1] as WriteClock
                    @Suppress("UNCHECKED_CAST")
                    val recvMs = args[2] as List<Long?>?
                    validateWriteClockReceiveTimes(clock, rows.size, recvMs)
                    val adjusted = args[3] as BooleanArray?
                    rows.mapIndexed { idx, r ->
                        val changed = execPrepared(
                            CoreWhoopDao.SQL_INSERT_RR,
                            listOf(
                                r.deviceId, r.ts, r.rrMs, r.seq, r.synced, r.ord, r.srcChannel, r.tsSuspect,
                                clock.wireTag(adjusted?.get(idx) == true), recvMs?.get(idx),
                            ),
                        )
                        if (changed == 0) -1L else lastRowId()
                    }
                }
                "insertEvents" -> {
                    @Suppress("UNCHECKED_CAST")
                    List((args[0] as List<*>).size) { 1L }
                }
                "promoteWhoop5RrSource", "promoteWhoop4HistoricalRr", "flagWhoop5RrFill", "flagWhoop5RrSentinel" -> Unit
                else -> throw AssertionError("unexpected DAO call ${method.name}")
            }
        } as WhoopDao
        repo = WhoopRepository(
            dao,
            object : WhoopRepository.Transactor {
                override suspend fun <R> run(block: suspend () -> R): R = block()
            },
        )
    }

    @After
    fun closeStore() {
        db.close()
    }

    @Test
    fun sixtySecondsOfStandardHrWithRrPersistsAllPhoneReceiptWithExactRecvMs() = runBlocking {
        val client = WhoopBleClient(RuntimeEnvironment.getApplication(), repository = repo, bleLooper = Looper.getMainLooper())
        val gatt = Shadow.newInstanceOf(BluetoothGatt::class.java)
        BluetoothGatt::class.java.getDeclaredField("mDevice").apply { isAccessible = true }
            .set(gatt, BluetoothAdapter.getDefaultAdapter().getRemoteDevice("AA:BB:CC:DD:EE:FF"))

        val hr = BluetoothGattCharacteristic(SyntheticStrap.HR_MEASUREMENT_CHAR, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)

        // Inject a deterministic boundary-straddling clock (every tick lands at .997 ms of its second).
        val baseWallMs = 1_736_500_000_997L
        var wallMs = baseWallMs
        var monoMs = 10_000L
        val expectedRecvMs = LinkedHashSet<Long>()
        client.linkClock = object : LinkClock {
            override fun wallMs(): Long = wallMs
            override fun monoMs(): Long = monoMs
        }

        val strap = SyntheticStrap(restingHr = 60, rrRatio = 1.0).apply { enableHeartRate() }
        val callback = field(client, "gattCallback") as android.bluetooth.BluetoothGattCallback

        set(client, "gatt", gatt)
        set(client, "connectedFamily", DeviceFamily.WHOOP5)
        set(client, "sessionStarted", true)

        // Advance virtual time 1 second at a time across 60 seconds, moving linkClock cleanly per second.
        for (sec in 0 until 60) {
            wallMs = baseWallMs + sec * 1000L
            monoMs = 10_000L + sec * 1000L
            expectedRecvMs += wallMs
            val event = strap.advance(1_000L).single() as SyntheticStrap.StrapEvent.Notification
            assertEquals(hr.uuid, event.charUuid)
            callback.onCharacteristicChanged(gatt, hr, event.value)
        }

        // Drain all async cadence flushes launched on ioScope, then flush any remaining tail rows.
        val ioScope = field(client, "ioScope") as kotlinx.coroutines.CoroutineScope
        ioScope.coroutineContext[kotlinx.coroutines.Job]?.children?.toList()?.forEach { it.join() }
        flushStandardHr(client)
        ioScope.coroutineContext[kotlinx.coroutines.Job]?.children?.toList()?.forEach { it.join() }

        synchronized(db) {
            val hrRows = ArrayList<Triple<Long, String, Long?>>()
            db.createStatement().use { st ->
                st.executeQuery("SELECT ts, ts_source, recv_ms FROM hrSample ORDER BY ts ASC").use { rs ->
                    while (rs.next()) {
                        hrRows += Triple(rs.getLong(1), rs.getString(2), rs.getObject(3)?.let { (it as Number).toLong() })
                    }
                }
            }
            assertEquals("Expected 60 HR rows from 60 s SyntheticStrap run", 60, hrRows.size)
            for ((ts, source, recvMs) in hrRows) {
                assertEquals("phone-receipt", source)
                assertTrue("Expected non-null positive recv_ms", recvMs != null && recvMs > 0L)
                assertEquals("HR ts must derive from single recv_ms read (no straddle)", recvMs!! / 1000L, ts)
                assertTrue("recv_ms $recvMs must match an injected tick", expectedRecvMs.contains(recvMs))
            }

            val rrRows = ArrayList<Triple<Long, String, Long?>>()
            db.createStatement().use { st ->
                st.executeQuery("SELECT ts, ts_source, recv_ms, rrMs FROM rrInterval ORDER BY ts ASC").use { rs ->
                    while (rs.next()) {
                        assertEquals("WHOOP5 standard R-R is already milliseconds", 1000, rs.getInt(4))
                        rrRows += Triple(rs.getLong(1), rs.getString(2), rs.getObject(3)?.let { (it as Number).toLong() })
                    }
                }
            }
            assertEquals("Expected one R-R per generated second", 60, rrRows.size)
            assertEquals(expectedRecvMs, rrRows.mapNotNull { it.third }.toSet())
            for ((ts, source, recvMs) in rrRows) {
                assertEquals("phone-receipt", source)
                assertTrue("Expected non-null positive recv_ms on R-R row", recvMs != null && recvMs > 0L)
                assertTrue("R-R recv_ms $recvMs must match an injected tick", expectedRecvMs.contains(recvMs))
                assertEquals(recvMs!! / 1000L, ts)
            }

            // Zero rows without ts_source in either table.
            for (table in listOf("hrSample", "rrInterval")) {
                db.createStatement().use { st ->
                    st.executeQuery("SELECT COUNT(*) FROM $table WHERE ts_source IS NULL OR ts_source = ''").use { rs ->
                        assertTrue(rs.next())
                        assertEquals(0, rs.getInt(1))
                    }
                }
            }
        }
    }

    @Test
    fun realtimeType40FramesTagStrapClockCorrectedOrRawWithNullRecvMs() = runBlocking {
        val client = WhoopBleClient(RuntimeEnvironment.getApplication(), repository = repo, bleLooper = Looper.getMainLooper())
        set(client, "connectedFamily", DeviceFamily.WHOOP4)
        val wallSec = 1_736_600_000
        client.linkClock = object : LinkClock {
            override fun wallMs(): Long = wallSec.toLong() * 1000L
            override fun monoMs(): Long = 50_000L
        }

        // Case 1: Drifted strap timestamp (differs from wallSec) -> strap-clock-corrected, recv_ms NULL.
        val driftedFrame = realtimeWhoop4Frame(timestampSec = wallSec - 120, bpm = 68, rrMs = listOf(850))
        ingestLiveFrame(client, driftedFrame, wallSec)
        flushLive(client)

        synchronized(db) {
            db.createStatement().use { st ->
                st.executeQuery("SELECT ts, bpm, ts_source, recv_ms FROM hrSample WHERE ts = $wallSec").use { rs ->
                    assertTrue("Expected drifted type-40 HR row anchored to wallSec", rs.next())
                    assertEquals(68, rs.getInt(2))
                    assertEquals("strap-clock-corrected", rs.getString(3))
                    assertNull(rs.getObject(4))
                }
                st.executeQuery("SELECT rrMs, ts_source, recv_ms FROM rrInterval WHERE ts = $wallSec").use { rs ->
                    assertTrue("Expected drifted type-40 RR row anchored to wallSec", rs.next())
                    assertEquals(850, rs.getInt(1))
                    assertEquals("strap-clock-corrected", rs.getString(2))
                    assertNull(rs.getObject(3))
                }
            }
        }

        // Case 2: Matching strap timestamp (equals wallSec2) -> strap-clock-raw, recv_ms NULL.
        val wallSec2 = wallSec + 10
        client.linkClock = object : LinkClock {
            override fun wallMs(): Long = wallSec2.toLong() * 1000L
            override fun monoMs(): Long = 60_000L
        }
        val rawFrame = realtimeWhoop4Frame(timestampSec = wallSec2, bpm = 71, rrMs = listOf(840))
        ingestLiveFrame(client, rawFrame, wallSec2)
        flushLive(client)

        synchronized(db) {
            db.createStatement().use { st ->
                st.executeQuery("SELECT ts, bpm, ts_source, recv_ms FROM hrSample WHERE ts = $wallSec2").use { rs ->
                    assertTrue("Expected exact-clock type-40 HR row", rs.next())
                    assertEquals(71, rs.getInt(2))
                    assertEquals("strap-clock-raw", rs.getString(3))
                    assertNull(rs.getObject(4))
                }
                st.executeQuery("SELECT rrMs, ts_source, recv_ms FROM rrInterval WHERE ts = $wallSec2").use { rs ->
                    assertTrue("Expected exact-clock type-40 RR row", rs.next())
                    assertEquals(840, rs.getInt(1))
                    assertEquals("strap-clock-raw", rs.getString(2))
                    assertNull(rs.getObject(3))
                }
            }
        }
    }

    @Test
    fun rrOnlyNotificationRetainsReceiptAcrossGattHandlerHandoff() = runBlocking {
        val client = WhoopBleClient(RuntimeEnvironment.getApplication(), repository = repo, bleLooper = Looper.getMainLooper())
        set(client, "connectedFamily", DeviceFamily.WHOOP5)
        val exactMs = 1_736_700_001_997L
        var wallMs = exactMs
        client.linkClock = object : LinkClock {
            override fun wallMs(): Long = wallMs
            override fun monoMs(): Long = 70_000L
        }

        // 0x2A37 payload: flags=0x10 (8-bit HR + RR present), hr=0 (off-wrist/rejected), rr=850 ms (WHOOP5 raw ms).
        val packet = byteArrayOf(0x10, 0x00, (850 and 0xFF).toByte(), ((850 ushr 8) and 0xFF).toByte())
        val gatt = Shadow.newInstanceOf(BluetoothGatt::class.java)
        set(client, "gatt", gatt)
        val hr = BluetoothGattCharacteristic(SyntheticStrap.HR_MEASUREMENT_CHAR, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)
        val callback = field(client, "gattCallback") as android.bluetooth.BluetoothGattCallback
        Thread { callback.onCharacteristicChanged(gatt, hr, packet) }.apply { start(); join() }
        wallMs = exactMs + 10
        ShadowLooper.runUiThreadTasks()
        flushStandardHr(client)

        synchronized(db) {
            db.createStatement().use { st ->
                st.executeQuery("SELECT COUNT(*) FROM hrSample").use { rs ->
                    assertTrue(rs.next())
                    assertEquals(0, rs.getInt(1))
                }
                st.executeQuery("SELECT ts, rrMs, ts_source, recv_ms FROM rrInterval").use { rs ->
                    assertTrue("Expected RR-only packet to persist RR row", rs.next())
                    assertEquals(exactMs / 1000L, rs.getLong(1))
                    assertEquals(850, rs.getInt(2))
                    assertEquals("phone-receipt", rs.getString(3))
                    assertEquals(exactMs, rs.getLong(4))
                }
            }
        }
    }

    @Test
    fun standardHrSourceAndHuamiHrSourcePropagateRecvMsAndPreserveAcrossRetry() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val capturedStd = ArrayList<com.noop.data.StreamBatch>()
        var failFirst = true
        val stdSource = StandardHrSource(
            context = app,
            deviceId = "polar-h10",
            liveSink = { _, _ -> },
            persist = { batch, dev, done ->
                capturedStd += batch
                if (failFirst) {
                    failFirst = false
                    done(Result.failure(RuntimeException("simulated transient write failure")))
                } else {
                    val counts = runBlocking { repo.insert(batch, dev, clock = WriteClock.PHONE_RECEIPT) }
                    done(Result.success(counts))
                }
            },
        )
        val stdEnqueue = StandardHrSource::class.java.getDeclaredMethod(
            "enqueue", Int::class.javaPrimitiveType, List::class.java, com.noop.protocol.StandardHrContact::class.java,
            Long::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        val stdFlush = StandardHrSource::class.java.getDeclaredMethod(
            "flush", StandardHrFlushReason::class.java,
        ).apply { isAccessible = true }

        val received = System.currentTimeMillis()
        stdEnqueue.invoke(stdSource, 72, listOf(830), com.noop.protocol.StandardHrContact.SUPPORTED_DETECTED, received)
        stdFlush.invoke(stdSource, StandardHrFlushReason.CADENCE) // fails and re-buffers
        stdFlush.invoke(stdSource, StandardHrFlushReason.CADENCE) // retries with exact original recvMs

        assertEquals(2, capturedStd.size)
        val firstRecvMs = capturedStd[0].hr.single().recvMs
        val retryRecvMs = capturedStd[1].hr.single().recvMs
        assertEquals(received, firstRecvMs)
        assertEquals("StandardHrSource retry must preserve original recvMs", firstRecvMs, retryRecvMs)
        assertEquals(firstRecvMs!! / 1000L, capturedStd[1].hr.single().ts)
        assertEquals(firstRecvMs, capturedStd[1].rr.single().recvMs)

        val huamiBatches = ArrayList<com.noop.data.StreamBatch>()
        val huamiSource = HuamiHrSource(
            context = app,
            deviceId = "huami-band",
            liveSink = {},
            persist = { batch, dev ->
                huamiBatches += batch
                runBlocking { repo.insert(batch, dev, clock = WriteClock.PHONE_RECEIPT) }
            },
        )
        HuamiHrSource::class.java.getDeclaredMethod("enqueue", Int::class.javaPrimitiveType, Long::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(huamiSource, 64, received)
        HuamiHrSource::class.java.getDeclaredMethod("flush")
            .apply { isAccessible = true }.invoke(huamiSource)

        val huamiRow = huamiBatches.single().hr.single()
        assertEquals(received, huamiRow.recvMs)
        assertEquals(huamiRow.recvMs!! / 1000L, huamiRow.ts)

        synchronized(db) {
            db.createStatement().use { st ->
                st.executeQuery("SELECT ts_source, recv_ms FROM hrSample WHERE deviceId = 'polar-h10'").use { rs ->
                    assertTrue(rs.next())
                    assertEquals("phone-receipt", rs.getString(1))
                    assertEquals(firstRecvMs, rs.getLong(2))
                }
                st.executeQuery("SELECT ts_source, recv_ms FROM hrSample WHERE deviceId = 'huami-band'").use { rs ->
                    assertTrue(rs.next())
                    assertEquals("phone-receipt", rs.getString(1))
                    assertEquals(huamiRow.recvMs!!, rs.getLong(2))
                }
            }
        }
    }

    @Test
    fun ouraArrivalHrAndRingAnchoredIbiKeepTheirOwnClocks() {
        val gen = com.noop.oura.OuraRingGen.GEN3
        val receipt = 1_736_711_060_997L
        val driver = com.noop.oura.OuraDriver(ringGen = gen, authKey = null, nowMsProvider = { receipt })
        val ringTimestamp = 100L
        val ringEpoch = 1_736_711_000L
        assertTrue(driver.adoptSyncTimeAnchor(ringTimestamp, ringEpoch))
        val source = OuraLiveSource(
            context = RuntimeEnvironment.getApplication(), deviceId = "oura", ringGen = gen,
            liveSink = { _, _ -> }, authKey = { null },
            persist = { batch, device, clock -> runBlocking { repo.insert(batch, device, clock) } },
        )
        OuraLiveSource::class.java.getDeclaredField("driver").apply { isAccessible = true }.set(source, driver)
        val events = listOf(
            com.noop.oura.OuraEvent.Hr(com.noop.oura.OuraHR(ringTimestamp, 68, 880)),
            com.noop.oura.OuraEvent.Ibi(com.noop.oura.OuraIBI(ringTimestamp, 880)),
        )
        OuraLiveSource::class.java.getDeclaredMethod("emit", List::class.java, Long::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(source, events, receipt)
        OuraLiveSource::class.java.getDeclaredMethod("flush").apply { isAccessible = true }.invoke(source)
        db.createStatement().use { st ->
            st.executeQuery("SELECT ts, bpm, ts_source, recv_ms FROM hrSample").use { rs ->
                assertTrue(rs.next())
                assertEquals(receipt / 1000, rs.getLong(1))
                assertEquals(68, rs.getInt(2))
                assertEquals("phone-receipt", rs.getString(3))
                assertEquals(receipt, rs.getLong(4))
                assertTrue(!rs.next())
            }
            st.executeQuery("SELECT ts, rrMs, ts_source, recv_ms FROM rrInterval").use { rs ->
                assertTrue(rs.next())
                assertEquals(ringEpoch, rs.getLong(1))
                assertEquals(880, rs.getInt(2))
                assertEquals("strap-clock-corrected", rs.getString(3))
                assertNull(rs.getObject(4))
                assertTrue(!rs.next())
            }
        }
    }

    private fun realtimeWhoop4Frame(timestampSec: Int, bpm: Int, rrMs: List<Int>): ByteArray {
        val innerBuf = ByteBuffer.allocate(10 + rrMs.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        innerBuf.put(PacketType.REALTIME_DATA.rawValue.toByte()) // frame@4
        innerBuf.put(1) // frame@5 seq
        innerBuf.putInt(timestampSec) // frame@6 u32 timestamp
        innerBuf.putShort(0) // frame@10 u16 subseconds
        innerBuf.put(bpm.toByte()) // frame@12 u8 heart_rate
        innerBuf.put(rrMs.size.toByte()) // frame@13 u8 rr_count
        for (rr in rrMs) innerBuf.putShort(rr.toShort()) // frame@14.. u16 LE
        val inner = innerBuf.array()
        val length = inner.size + 4
        val lenLo = (length and 0xFF).toByte()
        val lenHi = ((length ushr 8) and 0xFF).toByte()
        val headerCrc = Crc.crc8(byteArrayOf(lenLo, lenHi)).toByte()
        val trailer = Crc.crc32(inner)
        val frame = ByteArray(1 + 2 + 1 + inner.size + 4)
        var i = 0
        frame[i++] = 0xAA.toByte()
        frame[i++] = lenLo
        frame[i++] = lenHi
        frame[i++] = headerCrc
        System.arraycopy(inner, 0, frame, i, inner.size)
        i += inner.size
        frame[i++] = (trailer and 0xFFL).toByte()
        frame[i++] = ((trailer ushr 8) and 0xFFL).toByte()
        frame[i++] = ((trailer ushr 16) and 0xFFL).toByte()
        frame[i] = ((trailer ushr 24) and 0xFFL).toByte()
        return frame
    }

    private fun field(client: WhoopBleClient, name: String) =
        BleTestAccess.getField<Any?>(client, name)

    private fun set(client: WhoopBleClient, name: String, value: Any?) =
        BleTestAccess.setField(client, name, value)

    private fun ingestLiveFrame(client: WhoopBleClient, frame: ByteArray, receivedAtSec: Int) {
        set(client, "batchStartedAtMs", System.currentTimeMillis())
        val parsed = com.noop.protocol.Framing.parseFrame(frame, DeviceFamily.WHOOP4)
        assertTrue("Expected valid synthetic type-40 frame", parsed.ok)
        BleTestAccess.invokeMethod(client, "ingestLiveFrame", arrayOf(com.noop.protocol.ParsedFrame::class.java, Int::class.javaPrimitiveType!!, Boolean::class.javaPrimitiveType!!), parsed, receivedAtSec, false)
    }

    private suspend fun flushStandardHr(client: WhoopBleClient) {
        client.assembly.flushStandardHr()
    }

    private suspend fun flushLive(client: WhoopBleClient) {
        client.assembly.flushLive()
    }

    private fun exec(sql: String) {
        db.createStatement().use { it.execute(sql) }
    }

    private fun execPrepared(sql: String, args: List<Any?>): Int =
        db.prepareStatement(sql).use { ps ->
            args.forEachIndexed { idx, value ->
                val p = idx + 1
                when (value) {
                    null -> ps.setNull(p, Types.NULL)
                    is String -> ps.setString(p, value)
                    is Int -> ps.setInt(p, value)
                    is Long -> ps.setLong(p, value)
                    else -> ps.setObject(p, value)
                }
            }
            ps.executeUpdate()
        }

    private fun lastRowId(): Long =
        db.createStatement().use { st ->
            st.executeQuery("SELECT last_insert_rowid()").use { rs ->
                if (rs.next()) rs.getLong(1) else -1L
            }
        }
}
