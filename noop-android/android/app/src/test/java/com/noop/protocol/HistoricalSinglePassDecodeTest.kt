package com.noop.protocol

import com.noop.ble.Backfiller
import com.noop.ble.ClockRef
import com.noop.ble.SyntheticStrapHistory
import com.noop.ble.TrimCursorStore
import com.noop.ble.canSkipGattParseForHistoricalOffload
import com.noop.ble.offload.AckDisposition
import com.noop.ble.offload.ImplausibleTsCause
import com.noop.ble.offload.ImplausibleTsClassifier
import com.noop.ble.offload.InMemoryHistoryOffloadLedger
import com.noop.ble.offload.InMemoryRawChunkArchive
import com.noop.ble.offload.OffloadAttempt
import com.noop.ble.offload.OffloadMode
import com.noop.ble.offload.bankedHighRate
import com.noop.data.WhoopDao
import com.noop.data.WhoopRepository
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger

/**
 * RC-H6 T3-1 parity & fast-path unit tests:
 * 1. Single-pass [decodeHistoricalChunkFrames] + [extractHistoricalStreamsFromDecoded] +
 *    [rejectedHistoricalRecordsFromDecoded] + [ImplausibleTsClassifier.tallyDecoded] produce
 *    bit/value-identical outputs compared to the reference multi-pass functions across WHOOP 4 & 5.
 * 2. [canSkipGattParseForHistoricalOffload] skips `Framing.parseFrame` on `goose-ble-gatt` ONLY
 *    for routine offload `HISTORICAL_DATA` (47) frames while keeping live/non-historical frames
 *    and active diagnostic/capture/probe paths on the normal parse path.
 * 3. [Backfiller] single-pass chunk commit preserves layout/duplicate/CRC/reject/implausible
 *    tallies and invokes deferred historical accounting exactly once per `HISTORICAL_DATA` frame.
 */
class HistoricalSinglePassDecodeTest {

    private fun ByteArray.putU16LE(off: Int, v: Int) {
        this[off] = (v and 0xFF).toByte()
        this[off + 1] = ((v shr 8) and 0xFF).toByte()
    }

    private fun ByteArray.putU32LE(off: Int, v: Long) {
        this[off] = (v and 0xFF).toByte()
        this[off + 1] = ((v shr 8) and 0xFF).toByte()
        this[off + 2] = ((v shr 16) and 0xFF).toByte()
        this[off + 3] = ((v shr 24) and 0xFF).toByte()
    }

    private fun ByteArray.putF32LE(off: Int, v: Float) {
        putU32LE(off, v.toRawBits().toLong() and 0xFFFF_FFFFL)
    }

    private fun sealWhoop4(frame: ByteArray): ByteArray {
        frame[0] = 0xAA.toByte()
        val length = frame.size - 4
        frame.putU16LE(1, length)
        frame[3] = Crc.crc8(frame, 1, 3).toByte()
        frame.putU32LE(length, Crc.crc32(frame, 4, length))
        return frame
    }

    private fun sealWhoop5(frame: ByteArray): ByteArray {
        frame[0] = 0xAA.toByte()
        frame[1] = 0x01
        val declLen = frame.size - 8
        frame.putU16LE(2, declLen)
        frame.putU16LE(6, Crc.crc16Modbus(frame, 0, 6))
        val payloadEnd = frame.size - 4
        frame.putU32LE(payloadEnd, Crc.crc32(frame, 8, payloadEnd))
        return frame
    }

    private fun buildWhoop4V24(unix: Long, hr: Int, rr: Int = 812): ByteArray {
        val f = ByteArray(90)
        f[4] = PacketType.HISTORICAL_DATA.rawValue.toByte()
        f[5] = 24
        f.putU32LE(11, unix)
        f[21] = hr.toByte()
        f[22] = 1
        f.putU16LE(23, rr)
        f.putF32LE(40, 0.0f)
        f.putF32LE(44, 0.0f)
        f.putF32LE(48, 1.0f)
        f.putU16LE(68, 12_345)
        f.putU16LE(70, 23_456)
        f.putU16LE(72, 3420)
        f.putU16LE(80, 1450)
        return sealWhoop4(f)
    }

    private fun buildWhoop4V25(unix: Long): ByteArray {
        val f = ByteArray(84)
        f[4] = PacketType.HISTORICAL_DATA.rawValue.toByte()
        f[5] = 25
        f.putU32LE(11, unix)
        f.putU16LE(73, 0)
        f.putU16LE(75, 0)
        f.putU16LE(77, 16384) // +1.0 g
        return sealWhoop4(f)
    }

    private fun buildWhoop5V26(unix: Long): ByteArray {
        val f = ByteArray(84)
        f[8] = PacketType.HISTORICAL_DATA.rawValue.toByte()
        f[9] = 26
        f.putU32LE(15, unix)
        f.putU16LE(21, 3)
        f.putU32LE(23, 378_000L)
        for (i in 0 until 24) {
            f.putU16LE(27 + i * 2, (i - 12) * 10)
        }
        return sealWhoop5(f)
    }

    private fun buildWhoop5Unmapped(version: Int, unix: Long): ByteArray {
        val f = ByteArray(48)
        f[8] = PacketType.HISTORICAL_DATA.rawValue.toByte()
        f[9] = version.toByte()
        f.putU32LE(15, unix)
        return sealWhoop5(f)
    }

    private fun buildWhoop5Event(eventNum: Int, unix: Long): ByteArray {
        val f = ByteArray(36)
        f[8] = PacketType.EVENT.rawValue.toByte()
        f[10] = eventNum.toByte()
        f.putU32LE(12, unix)
        if (eventNum == EventNumber.BATTERY_LEVEL.rawValue) {
            f.putU16LE(21, 825)   // 82.5%
            f.putU16LE(25, 4080)  // 4080 mV
            f[29] = 1             // charging
        }
        return sealWhoop5(f)
    }

    @Test
    fun singlePassWhoop5MatchesReferenceExtractionRejectedAndImplausibleTallies() {
        val nowSec = 1_760_010_000L
        val v18Good1 = SyntheticStrapHistory.buildR18HistoricalRecord(100L, nowSec - 120L, 64)
        val v18Good2 = SyntheticStrapHistory.buildR18HistoricalRecord(101L, nowSec - 119L, 66)
        val v18Future = SyntheticStrapHistory.buildR18HistoricalRecord(102L, nowSec + 500_000L, 68)
        val v18LostRtc = SyntheticStrapHistory.buildR18HistoricalRecord(103L, 1_000L, 70)
        val v18Corrupt = SyntheticStrapHistory.buildR18HistoricalRecord(104L, nowSec - 110L, 72).also {
            it[it.size - 1] = (it[it.size - 1].toInt() xor 0xFF).toByte()
        }
        val v26Good = buildWhoop5V26(nowSec - 100L)
        val v26Corrupt = buildWhoop5V26(nowSec - 99L).also {
            it[it.size - 1] = (it[it.size - 1].toInt() xor 0x55).toByte()
        }
        val v16BadShape = buildWhoop5Unmapped(Whoop5Ecg.R16_REVISION, nowSec - 95L)
        val v99Unmapped = buildWhoop5Unmapped(99, nowSec - 90L)
        val battEvent = buildWhoop5Event(EventNumber.BATTERY_LEVEL.rawValue, nowSec - 80L)
        val unknownType = ByteArray(20).apply {
            this[8] = 52 // HISTORICAL_IMU_DATA_STREAM (unhandled)
            sealWhoop5(this)
        }
        val frames = listOf(
            v18Good1, v18Good2, v18Future, v18LostRtc, v18Corrupt,
            v26Good, v26Corrupt, v16BadShape, v99Unmapped, battEvent, unknownType,
        )

        val decodedFrames = decodeHistoricalChunkFrames(frames, DeviceFamily.WHOOP5) { bankedHighRate(it) }
        val refBatch = extractHistoricalStreams(
            rawFrames = frames,
            deviceClockRef = nowSec.toInt(),
            wallClockRef = nowSec.toInt(),
            family = DeviceFamily.WHOOP5,
            wallNow = nowSec,
        )
        val singlePassBatch = extractHistoricalStreamsFromDecoded(
            decodedFrames = decodedFrames,
            deviceClockRef = nowSec.toInt(),
            wallClockRef = nowSec.toInt(),
            family = DeviceFamily.WHOOP5,
            wallNow = nowSec,
        )

        assertEquals(refBatch.hr, singlePassBatch.hr)
        assertEquals(refBatch.rr, singlePassBatch.rr)
        assertEquals(refBatch.events, singlePassBatch.events)
        assertEquals(refBatch.battery, singlePassBatch.battery)
        assertEquals(refBatch.spo2, singlePassBatch.spo2)
        assertEquals(refBatch.skinTemp, singlePassBatch.skinTemp)
        assertEquals(refBatch.resp, singlePassBatch.resp)
        assertEquals(refBatch.gravity, singlePassBatch.gravity)
        assertEquals(refBatch.steps, singlePassBatch.steps)
        assertEquals(refBatch.sleepState, singlePassBatch.sleepState)
        assertEquals(refBatch.ppgHr, singlePassBatch.ppgHr)
        assertEquals(refBatch.ppgWaveform, singlePassBatch.ppgWaveform)
        assertEquals(refBatch.ecgWaveform, singlePassBatch.ecgWaveform)
        assertEquals(refBatch.v18Aux, singlePassBatch.v18Aux)
        assertEquals(refBatch.unhandledPacketTypes, singlePassBatch.unhandledPacketTypes)
        assertEquals(refBatch.unhandledPacketSamples, singlePassBatch.unhandledPacketSamples)
        assertEquals(refBatch.droppedImplausibleTs, singlePassBatch.droppedImplausibleTs)
        assertEquals(refBatch.droppedImplausibleOldestTs, singlePassBatch.droppedImplausibleOldestTs)
        assertEquals(refBatch.droppedImplausibleNewestTs, singlePassBatch.droppedImplausibleNewestTs)
        assertEquals(refBatch.droppedRtcEvents, singlePassBatch.droppedRtcEvents)
        assertEquals(refBatch.dynAccel, singlePassBatch.dynAccel)

        val refRejected = rejectedHistoricalRecords(frames, DeviceFamily.WHOOP5)
        val singlePassRejected = rejectedHistoricalRecordsFromDecoded(decodedFrames, DeviceFamily.WHOOP5)
        assertEquals(refRejected.size, singlePassRejected.size)
        for (i in refRejected.indices) {
            assertTrue("rejected[$i] must match byte-for-byte", refRejected[i].contentEquals(singlePassRejected[i]))
        }
        // Corrupt v18, corrupt v26, malformed-shape v16, unmapped v99 -> 4 rejected
        assertEquals(4, singlePassRejected.size)

        val clockRef = ClockRef(nowSec.toInt(), nowSec.toInt())
        val refImplausible = ImplausibleTsClassifier.tally(
            frames = frames,
            family = DeviceFamily.WHOOP5,
            clockRef = clockRef,
            sessionOldestUnix = null,
            sessionNewestUnix = null,
            reportedDroppedCount = refBatch.droppedImplausibleTs,
            wallNowUnix = nowSec,
        )
        val singlePassImplausible = ImplausibleTsClassifier.tallyDecoded(
            decodedFrames = decodedFrames,
            family = DeviceFamily.WHOOP5,
            clockRef = clockRef,
            sessionOldestUnix = null,
            sessionNewestUnix = null,
            reportedDroppedCount = singlePassBatch.droppedImplausibleTs,
            wallNowUnix = nowSec,
        )
        assertEquals(refImplausible, singlePassImplausible)
        assertEquals(1, singlePassImplausible[ImplausibleTsCause.FUTURE])
        assertEquals(1, singlePassImplausible[ImplausibleTsCause.LOST_RTC])
    }

    @Test
    fun singlePassWhoop4MatchesReferenceExtractionAndRejectedRecords() {
        val nowSec = 1_760_010_000L
        val v24 = buildWhoop4V24(nowSec - 60L, 58)
        val v25 = buildWhoop4V25(nowSec - 59L)
        val corruptV24 = buildWhoop4V24(nowSec - 58L, 60).also {
            it[it.size - 1] = (it[it.size - 1].toInt() xor 0xFF).toByte()
        }
        val frames = listOf(v24, v25, corruptV24)
        val decodedFrames = decodeHistoricalChunkFrames(frames, DeviceFamily.WHOOP4)

        val refBatch = extractHistoricalStreams(frames, nowSec.toInt(), nowSec.toInt(), DeviceFamily.WHOOP4, wallNow = nowSec)
        val singlePassBatch = extractHistoricalStreamsFromDecoded(decodedFrames, nowSec.toInt(), nowSec.toInt(), DeviceFamily.WHOOP4, wallNow = nowSec)

        assertEquals(refBatch.hr, singlePassBatch.hr)
        assertEquals(refBatch.rr, singlePassBatch.rr)
        assertEquals(refBatch.spo2, singlePassBatch.spo2)
        assertEquals(refBatch.skinTemp, singlePassBatch.skinTemp)
        assertEquals(refBatch.resp, singlePassBatch.resp)
        assertEquals(refBatch.gravity, singlePassBatch.gravity)
        assertEquals(1, singlePassBatch.hr.size)
        assertEquals(2, singlePassBatch.gravity.size)

        val refRej = rejectedHistoricalRecords(frames, DeviceFamily.WHOOP4)
        val singleRej = rejectedHistoricalRecordsFromDecoded(decodedFrames, DeviceFamily.WHOOP4)
        assertEquals(1, singleRej.size)
        assertTrue(refRej.single().contentEquals(singleRej.single()))
    }

    @Test
    fun gattParseFastPathSkipsOnlyRoutineOffloadHistoricalDataFrames() {
        val histFrame = SyntheticStrapHistory.buildR18HistoricalRecord(1L, 1_760_000_010L, 62)
        assertTrue(
            "Routine offload HISTORICAL_DATA (47) should bypass goose-ble-gatt parseFrame",
            canSkipGattParseForHistoricalOffload(
                offloadFrame = true,
                rawType = PacketType.HISTORICAL_DATA.rawValue,
                connectedFamily = DeviceFamily.WHOOP5,
                frame = histFrame,
                captureActive = false,
                unbondedProbeAwaitingReply = false,
                ecgProbeListening = false,
                ecgStopPending = false,
                connectionTestActive = false,
            ),
        )
        // Non-offload HISTORICAL_DATA must stay on normal path
        assertFalse(
            canSkipGattParseForHistoricalOffload(
                offloadFrame = false,
                rawType = PacketType.HISTORICAL_DATA.rawValue,
                connectedFamily = DeviceFamily.WHOOP5,
                frame = histFrame,
                captureActive = false,
                unbondedProbeAwaitingReply = false,
                ecgProbeListening = false,
                ecgStopPending = false,
                connectionTestActive = false,
            ),
        )
        // Live/control packet types must NEVER skip Framing.parseFrame
        for (nonHist in listOf(
            PacketType.EVENT.rawValue,
            PacketType.METADATA.rawValue,
            PuffinPacketType.PUFFIN_METADATA,
            PacketType.COMMAND_RESPONSE.rawValue,
            PuffinPacketType.PUFFIN_COMMAND_RESPONSE,
            PacketType.REALTIME_DATA.rawValue,
            PacketType.CONSOLE_LOGS.rawValue,
        )) {
            assertFalse(
                "Type $nonHist must remain on full Framing.parseFrame path",
                canSkipGattParseForHistoricalOffload(
                    offloadFrame = true,
                    rawType = nonHist,
                    connectedFamily = DeviceFamily.WHOOP5,
                    frame = histFrame,
                    captureActive = false,
                    unbondedProbeAwaitingReply = false,
                    ecgProbeListening = false,
                    ecgStopPending = false,
                    connectionTestActive = false,
                ),
            )
        }
        // Active capture / probe / connection test mode falls back to normal path
        assertFalse(
            canSkipGattParseForHistoricalOffload(
                offloadFrame = true,
                rawType = PacketType.HISTORICAL_DATA.rawValue,
                connectedFamily = DeviceFamily.WHOOP5,
                frame = histFrame,
                captureActive = true,
                unbondedProbeAwaitingReply = false,
                ecgProbeListening = false,
                ecgStopPending = false,
                connectionTestActive = false,
            ),
        )
        assertFalse(
            canSkipGattParseForHistoricalOffload(
                offloadFrame = true,
                rawType = PacketType.HISTORICAL_DATA.rawValue,
                connectedFamily = DeviceFamily.WHOOP5,
                frame = histFrame,
                captureActive = false,
                unbondedProbeAwaitingReply = false,
                ecgProbeListening = false,
                ecgStopPending = false,
                connectionTestActive = true,
            ),
        )
    }

    @Test
    fun backfillerSinglePassPreservesTalliesDuplicatesRejectsAndDeferredAccounting() = runBlocking {
        val nowSec = 1_760_000_200L
        val ledger = InMemoryHistoryOffloadLedger()
        val archive = InMemoryRawChunkArchive()
        val cursors = HashMap<String, Long>()
        val rejectedArchived = ArrayList<ByteArray>()
        val backfiller = Backfiller(
            repository = SyntheticStrapHistory.inMemoryWhoopRepository(),
            deviceId = "SYNTH-T31",
            cursorStore = object : TrimCursorStore {
                override suspend fun get(name: String): Long? = cursors[name]
                override suspend fun set(name: String, value: Long) { cursors[name] = value }
            },
            ackSink = { AckDisposition.SENT },
            rejectedSink = { frames, _, _ ->
                rejectedArchived.addAll(frames)
                true
            },
            rawArchiveSink = archive,
            ack23Enabled = { true },
            offloadLedgerProvider = { ledger },
            wallClockMs = { nowSec * 1000L },
        )
        val attemptId = ledger.startAttempt(
            OffloadAttempt(
                deviceKey = "dev_t31",
                sessionSeq = 1,
                trigger = "manual",
                family = "whoop5",
                mode = OffloadMode.ACK,
                startedAtMs = nowSec * 1000L,
            ),
        )
        assertTrue(backfiller.begin(family = DeviceFamily.WHOOP5, attemptId = attemptId, generation = 1))

        val r1 = SyntheticStrapHistory.buildR18HistoricalRecord(1L, nowSec - 30L, 61)
        val r1Dup = SyntheticStrapHistory.buildR18HistoricalRecord(1L, nowSec - 30L, 61)
        val r2Corrupt = SyntheticStrapHistory.buildR18HistoricalRecord(2L, nowSec - 20L, 63).also {
            it[it.size - 1] = (it[it.size - 1].toInt() xor 0xFF).toByte()
        }
        val r3Unmapped = buildWhoop5Unmapped(99, nowSec - 10L)
        val endTok = SyntheticStrapHistory.buildNonDerivableToken(1010L)

        var accountingOkCount = 0
        var accountingBadCount = 0
        fun feedWithAccounting(frame: ByteArray) = runBlocking {
            val ingress = backfiller.bind(frame)!!
            val wrapped = if (HistoryMetadata.rawType(frame, DeviceFamily.WHOOP5) == PacketType.HISTORICAL_DATA.rawValue) {
                ingress.withHistoricalAccounting { df ->
                    if (df.check?.ok == true) accountingOkCount++ else accountingBadCount++
                }
            } else {
                ingress
            }
            backfiller.ingest(wrapped) {}
        }

        feedWithAccounting(SyntheticStrapHistory.buildMetadataFrame(MetadataType.HISTORY_START, 1, nowSec - 40L, ByteArray(8)))
        feedWithAccounting(r1)
        feedWithAccounting(r1Dup)
        feedWithAccounting(r2Corrupt)
        feedWithAccounting(r3Unmapped)
        feedWithAccounting(SyntheticStrapHistory.buildMetadataFrame(MetadataType.HISTORY_END, 2, nowSec - 5L, endTok))

        assertEquals("3 valid-CRC HISTORICAL_DATA frames accounted once each", 3, accountingOkCount)
        assertEquals("1 corrupt-CRC HISTORICAL_DATA frame accounted once", 1, accountingBadCount)
        assertEquals("corrupt + unmapped frames archived before ACK", 2, rejectedArchived.size)

        val attempt = ledger.attemptWithChunks(attemptId)
        assertNotNull(attempt)
        val chunkRow = attempt!!.chunkRows.single()
        assertEquals(mapOf("HISTORICAL_DATA" to 4), chunkRow.recordsByType)
        assertEquals(mapOf("v18" to 2), chunkRow.recordsByLayout)
        assertEquals(1, chunkRow.crcRejected)
        assertEquals(1, chunkRow.layoutRejected)
        assertEquals(1, chunkRow.duplicatesInSession)
        assertEquals(2, chunkRow.receivedCount)
        assertEquals(AckDisposition.SENT.wireName, chunkRow.ackDisposition)
    }

    @Test
    fun backfillerExcludesWhoop5Type52ImuFramesFromDailyExtractionAndRepoInsert() = runBlocking {
        // RC-H6 R1 M1 regression test: WHOOP 5/MG type-52 (HISTORICAL_IMU_DATA_STREAM) frames must
        // carry isBankedHighRate = true in Backfiller.ingest so they never leak into dailyDecodedFrames,
        // never trigger #891 unhandledPacketTypes warnings/hex dumps, and skip repository.insert on
        // homogeneous type-52 chunks.
        val nowSec = 1_760_000_500L
        val daoInsertCalls = AtomicInteger(0)
        val spyDao = Proxy.newProxyInstance(
            WhoopDao::class.java.classLoader,
            arrayOf(WhoopDao::class.java),
        ) { _, method, args ->
            if (method.name.startsWith("insert")) {
                daoInsertCalls.incrementAndGet()
                val list = args?.get(0) as? List<*> ?: emptyList<Any>()
                List(list.size) { 1L }
            } else {
                when (method.returnType) {
                    Boolean::class.javaPrimitiveType -> false
                    Int::class.javaPrimitiveType -> 0
                    Long::class.javaPrimitiveType -> 0L
                    Double::class.javaPrimitiveType -> 0.0
                    Float::class.javaPrimitiveType -> 0f
                    List::class.java -> emptyList<Any>()
                    else -> null
                }
            }
        } as WhoopDao

        val logs = ArrayList<String>()
        val ledger = InMemoryHistoryOffloadLedger()
        val archive = InMemoryRawChunkArchive()
        val cursors = HashMap<String, Long>()
        val backfiller = Backfiller(
            repository = WhoopRepository(spyDao),
            deviceId = "SYNTH-T52",
            cursorStore = object : TrimCursorStore {
                override suspend fun get(name: String): Long? = cursors[name]
                override suspend fun set(name: String, value: Long) { cursors[name] = value }
            },
            ackSink = { AckDisposition.SENT },
            log = { logs.add(it) },
            rejectedSink = { _, _, _ -> true },
            rawArchiveSink = archive,
            ack23Enabled = { true },
            offloadLedgerProvider = { ledger },
            wallClockMs = { nowSec * 1000L },
        )
        val attemptId = ledger.startAttempt(
            OffloadAttempt(
                deviceKey = "dev_t52",
                sessionSeq = 1,
                trigger = "manual",
                family = "whoop5",
                mode = OffloadMode.ACK,
                startedAtMs = nowSec * 1000L,
            ),
        )
        assertTrue(backfiller.begin(family = DeviceFamily.WHOOP5, attemptId = attemptId, generation = 1))

        val type52Frame = ByteArray(1244).apply {
            this[8] = 52 // HISTORICAL_IMU_DATA_STREAM
            this[9] = 1
            putU32LE(15, nowSec - 10L)
            sealWhoop5(this)
        }
        assertTrue("Fixture must be recognized as bankedHighRate", bankedHighRate(type52Frame))

        val endTok = SyntheticStrapHistory.buildNonDerivableToken(2020L)
        backfiller.ingest(SyntheticStrapHistory.buildMetadataFrame(MetadataType.HISTORY_START, 1, nowSec - 20L, ByteArray(8)))
        backfiller.ingest(type52Frame)
        backfiller.ingest(SyntheticStrapHistory.buildMetadataFrame(MetadataType.HISTORY_END, 2, nowSec - 5L, endTok))

        assertTrue(
            "Type-52 banked IMU frame must NOT leak into sessionUnhandledPacketTypes, got ${backfiller.sessionUnhandledPacketTypes}",
            backfiller.sessionUnhandledPacketTypes.isEmpty(),
        )
        assertTrue(
            "Type-52 banked IMU frame must NOT emit #891 unhandled packet warnings",
            logs.none { it.contains("HISTORICAL_IMU_DATA_STREAM") || it.contains("#891") },
        )
        assertEquals(
            "Homogeneous type-52 chunk must skip daily repository.insert completely",
            0,
            daoInsertCalls.get(),
        )
        val chunkRow = ledger.attemptWithChunks(attemptId)!!.chunkRows.single()
        assertEquals(mapOf("HISTORICAL_IMU_DATA_STREAM" to 1), chunkRow.recordsByType)
        assertEquals(1, chunkRow.frames)
    }

    @Test
    fun singlePassRecordMatchesLegacyDecodeHistoricalMapFieldByField() {
        // RC-H6 R1 L4: independently cross-check single-pass DecodedHistoricalRecord against the
        // legacy map decoder decodeHistorical(frame, family) across WHOOP 5 & WHOOP 4 layouts.
        val nowSec = 1_760_020_000L

        // WHOOP 5 v18 with high-bit record_index (> 2^31) and full auxiliary fields
        val v18 = SyntheticStrapHistory.buildR18HistoricalRecord(0x8000_0042L, nowSec, 67)
        val v18Map = requireNotNull(decodeHistorical(v18, DeviceFamily.WHOOP5))
        val v18Single = requireNotNull(decodeHistoricalFrame(v18, DeviceFamily.WHOOP5).historicalRecord)
        assertEquals(v18Map["hist_version"], v18Single.histVersion)
        assertEquals(v18Map["unix"], v18Single.unix)
        assertEquals(v18Map["record_index"], v18Single.recordIndex)
        assertEquals(v18Map["heart_rate"], v18Single.heartRate)
        assertEquals(v18Map["rr_count"], v18Single.rrCount)
        assertEquals(v18Map["rr_intervals"], v18Single.rrIntervals)
        assertEquals(v18Map["rr_source_channel"], v18Single.rrSourceChannel)
        assertEquals(v18Map["gravity_x"], v18Single.gravityX)
        assertEquals(v18Map["gravity_y"], v18Single.gravityY)
        assertEquals(v18Map["gravity_z"], v18Single.gravityZ)
        assertEquals(v18Map["skin_temp_raw"], v18Single.skinTempRaw)
        assertEquals(v18Map["step_motion_counter"], v18Single.stepMotionCounter)
        assertEquals(v18Map["sleep_state"], v18Single.sleepState)
        assertEquals(v18Map["sleep_state_byte"], v18Single.sleepStateByte)

        // WHOOP 5 v20 & v21 (header fields match decodeHistorical; carriesSignal == false)
        for (ver in listOf(20, 21)) {
            val f = ByteArray(1244).apply {
                this[8] = PacketType.HISTORICAL_DATA.rawValue.toByte()
                this[9] = ver.toByte()
                this[10] = if (ver == 20) 0x81.toByte() else 0x80.toByte()
                putU32LE(11, 0x9000_0001L + ver)
                putU32LE(15, nowSec + ver)
                sealWhoop5(this)
            }
            val map = requireNotNull(decodeHistorical(f, DeviceFamily.WHOOP5))
            val single = requireNotNull(decodeHistoricalFrame(f, DeviceFamily.WHOOP5).historicalRecord)
            assertEquals(map["hist_version"], single.histVersion)
            assertEquals(map["record_index"], single.recordIndex)
            assertEquals(map["unix"], single.unix)
            assertFalse(single.carriesSignal)
        }

        // WHOOP 5 v16 valid R16 ECG record (exact 1572-byte inner payload)
        val r16Frame = ByteArray(8 + Whoop5Ecg.R16_INNER_LENGTH + 4).apply {
            this[8] = PacketType.HISTORICAL_DATA.rawValue.toByte()
            this[9] = Whoop5Ecg.R16_REVISION.toByte()
            putU32LE(8 + 3, 77L)        // sequence
            putU32LE(8 + 7, nowSec + 5) // strapSeconds
            putU16LE(8 + 24, 500)       // sampleCount <= R16_MAX_SAMPLES
            sealWhoop5(this)
        }
        val r16Map = requireNotNull(decodeHistorical(r16Frame, DeviceFamily.WHOOP5))
        val r16Decoded = decodeHistoricalFrame(r16Frame, DeviceFamily.WHOOP5)
        assertTrue(r16Decoded.v16IsShapeValid)
        assertNotNull(r16Decoded.v16EcgParsed)
        assertEquals(r16Map["hist_version"], r16Decoded.historicalRecord!!.histVersion)
        assertEquals(r16Map["unix"], r16Decoded.historicalRecord!!.unix)

        // WHOOP 4 v24, v25, v5, valid fallback (v31), and invalid fallback (v31 with zero gravity)
        val w4v24 = buildWhoop4V24(nowSec, 62, rr = 850)
        val w4v25 = buildWhoop4V25(nowSec + 1)
        val w4v5 = ByteArray(40).apply {
            this[4] = PacketType.HISTORICAL_DATA.rawValue.toByte()
            this[5] = 5
            putU32LE(11, nowSec + 2)
            this[21] = 74
            this[22] = 1
            putU16LE(23, 790)
            sealWhoop4(this)
        }
        val w4FallbackValid = buildWhoop4V24(nowSec + 3, 68, rr = 820).apply {
            this[5] = 31 // unmapped -> v24 fallback with valid ~1g gravity & physiological HR
            sealWhoop4(this)
        }
        val w4FallbackInvalid = ByteArray(90).apply {
            this[4] = PacketType.HISTORICAL_DATA.rawValue.toByte()
            this[5] = 31 // unmapped with 0g gravity & 0 HR -> rejected by fallback gate
            putU32LE(11, nowSec + 4)
            sealWhoop4(this)
        }
        for (frame in listOf(w4v24, w4v25, w4v5, w4FallbackValid)) {
            val map = requireNotNull(decodeHistorical(frame, DeviceFamily.WHOOP4))
            val single = requireNotNull(decodeHistoricalFrame(frame, DeviceFamily.WHOOP4).historicalRecord)
            assertEquals(map["hist_version"], single.histVersion)
            assertEquals(map["unix"], single.unix)
            assertEquals(map["heart_rate"], single.heartRate)
            assertEquals(map["rr_intervals"], single.rrIntervals)
            assertEquals(map["spo2_red"], single.spo2Red)
            assertEquals(map["spo2_ir"], single.spo2Ir)
            assertEquals(map["skin_temp_raw"], single.skinTempRaw)
            assertEquals(map["resp_rate_raw"], single.respRateRaw)
            assertEquals(map["gravity_x"], single.gravityX)
            assertEquals(map["gravity_y"], single.gravityY)
            assertEquals(map["gravity_z"], single.gravityZ)
        }
        assertNull(decodeHistorical(w4FallbackInvalid, DeviceFamily.WHOOP4))
        assertNull(decodeHistoricalFrame(w4FallbackInvalid, DeviceFamily.WHOOP4).historicalRecord)
    }
}
