package com.noop.ble.offload

import android.app.Application
import com.noop.ble.Backfiller
import com.noop.ble.HistoryScenario
import com.noop.ble.SyntheticStrap
import com.noop.ble.SyntheticStrapHistory
import com.noop.ble.TrimCursorStore
import com.noop.ble.WhoopBleClient
import com.noop.ble.ledger.LinkDeviceKey
import com.noop.ble.ledger.LinkLedgerRedactor
import com.noop.data.WhoopRepository
import com.noop.protocol.DataRangeReply
import com.noop.protocol.DeviceFamily
import com.noop.protocol.MetadataType
import com.noop.protocol.PacketType
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Deterministic scenario ledger fixture parity tests (`complete`, `peek`, `store_failure`,
 * `crc_bad_chunk`, `implausible_rtc`, `empty_history`) plus double-replay parity on the
 * committed multi-chunk WHOOP 5 transcript (`transcript_multichunk.json`) (W3.3 #64).
 *
 * All inputs are 100% synthetic with zero personal data, serials, or real MAC addresses.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class HistoryOffloadScenarioFixturesTest {

    private val deviceId = "SYNTH-0001"
    private val deviceKey = LinkDeviceKey.of(deviceId)
    private val firmware = "50.41.1.0"
    private val fwSource = "hello"

    private class MapTrimCursorStore : TrimCursorStore {
        private val map = HashMap<String, Long>()
        override suspend fun get(name: String): Long? = map[name]
        override suspend fun set(name: String, value: Long) {
            map[name] = value
        }
    }

    private fun testRepo(): WhoopRepository = SyntheticStrapHistory.inMemoryWhoopRepository()

    private fun loadFixture(name: String): String =
        checkNotNull(javaClass.getResourceAsStream("/offload/$name.json")) {
            "missing offload fixture /offload/$name.json"
        }.bufferedReader().use { it.readText().trimEnd() }

    private fun assertMatchesFixture(name: String, actual: String) {
        assertEquals(loadFixture(name), actual)
    }

    private fun snapshot(
        trim: Long,
        write: Long,
        capacity: Long = 131_072L,
        estMin: Long? = null,
    ): RangeSnapshot {
        val backlog = if (write >= trim) write - trim else (capacity - trim) + write
        return RangeSnapshot(
            parseMode = DataRangeReply.MODE_STRUCTURED,
            revision = 1,
            readPage = trim,
            writePage = write,
            trimPage = trim,
            wrapState = 0L,
            capacityPages = capacity,
            recordEstimate = backlog,
            backlogPages = backlog,
            estMin = estMin ?: (backlog * 2L),
            ringFault = null,
            newestUnix = 1_760_000_000L,
            newestValidity = "VALID",
        )
    }

    private fun buildCompleteJson(): String = runBlocking {
        val scenario = HistoryScenario(
            initialTrimPage = 1_000L,
            initialWritePage = 1_024L,
            pagesPerChunk = 10L,
            recordsPerChunk = 5,
            completeFloorPages = 6L,
            baseUnix = 1_760_000_000L,
        )
        val sim = SyntheticStrapHistory(scenario)
        val ledger = InMemoryHistoryOffloadLedger()
        val archive = InMemoryRawChunkArchive()
        val cursors = MapTrimCursorStore()
        var nowMs = 1_800_000_000_000L
        val pendingAcks = ArrayDeque<ByteArray>()

        val backfiller = Backfiller(
            repository = testRepo(),
            deviceId = deviceId,
            cursorStore = cursors,
            ackSink = { chunk ->
                pendingAcks.addLast(HistoryAck23.positive(chunk).bytes)
                AckDisposition.SENT
            },
            rawArchiveSink = archive,
            ack23Enabled = { true },
            offloadLedgerProvider = { ledger },
            wallClockMs = { nowMs },
        )

        val rangeBefore = snapshot(trim = sim.trimPage, write = sim.writePage)
        val attemptId = ledger.startAttempt(
            OffloadAttempt(
                deviceKey = deviceKey,
                linkId = "synth-complete-1",
                sessionSeq = 1,
                trigger = "manual",
                family = "whoop5",
                firmware = firmware,
                fwSource = fwSource,
                mode = OffloadMode.ACK,
                startedAtMs = nowMs,
                rangeBefore = rangeBefore,
            ),
        )
        backfiller.begin(family = DeviceFamily.WHOOP5, attemptId = attemptId, generation = 1)

        var events = sim.onSendHistorical(hostSeq = 1, nowMs = nowMs)
        var seq = 2
        while (events.isNotEmpty()) {
            val nextEvents = ArrayList<SyntheticStrap.StrapEvent>()
            for (ev in events) {
                if (ev is SyntheticStrap.StrapEvent.Notification && ev.charUuid == SyntheticStrap.WHOOP5_DATA_CHAR) {
                    nowMs += 250L
                    backfiller.ingest(ev.value)
                    while (pendingAcks.isNotEmpty()) {
                        val ackBytes = pendingAcks.removeFirst()
                        nextEvents += sim.onHistoryAck(hostSeq = seq++, payload = ackBytes, nowMs = nowMs)
                    }
                }
            }
            events = nextEvents
        }

        val rangeAfter = snapshot(trim = sim.trimPage, write = sim.writePage)
        nowMs += 500L
        val latch = HistoryServedLatch.evaluate(
            previous = null,
            deviceKey = deviceKey,
            firmware = firmware,
            end = OffloadEnd.HISTORY_COMPLETE,
            recordsDecoded = backfiller.sessionDecodedRecords,
            backlogPagesBefore = rangeBefore.backlogPages,
            rangeBeforeStructured = true,
            liveHrSeen = true,
            attemptEndedAtMs = nowMs,
        )
        ledger.upsertHistoryServedLatch(latch)
        ledger.finishAttempt(
            attemptId,
            OffloadAttemptFinish(
                endedAtMs = nowMs,
                end = OffloadEnd.HISTORY_COMPLETE,
                rangeAfter = rangeAfter,
                recordsDecoded = backfiller.sessionDecodedRecords,
                frames = backfiller.sessionFrames,
                bytes = backfiller.sessionBytes,
                chunks = backfiller.sessionChunks,
                endRepeats = backfiller.sessionEndRepeats,
                msSinceLastEnd = backfiller.msSinceLastEnd(nowMs),
                acksSent = backfiller.sessionAcksSent,
                recordsPerSec = 2.0,
                connPriority = "HIGH",
                phy = "LE_2M",
                summary = OffloadSummary.format(
                    mode = OffloadMode.ACK,
                    recordsDecoded = backfiller.sessionDecodedRecords,
                    acksSent = backfiller.sessionAcksSent,
                    rangeBefore = rangeBefore,
                    rangeAfter = rangeAfter,
                ),
            ),
        )
        ledger.exportRedactedJson()
    }

    private fun buildPeekJson(): String = runBlocking {
        val scenario = HistoryScenario(
            initialTrimPage = 1_000L,
            initialWritePage = 1_030L,
            pagesPerChunk = 10L,
            recordsPerChunk = 5,
            completeFloorPages = 6L,
            maxEndResends = 4,
            endRetryIntervalMs = 2_000L,
            baseUnix = 1_760_000_000L,
        )
        val sim = SyntheticStrapHistory(scenario)
        val ledger = InMemoryHistoryOffloadLedger()
        val archive = InMemoryRawChunkArchive()
        val cursors = MapTrimCursorStore()
        var nowMs = 1_800_000_100_000L

        val backfiller = Backfiller(
            repository = testRepo(),
            deviceId = deviceId,
            cursorStore = cursors,
            ackSink = { error("peek mode must never invoke ackSink") },
            rawArchiveSink = archive,
            ack23Enabled = { false },
            offloadLedgerProvider = { ledger },
            wallClockMs = { nowMs },
        )

        val rangeBefore = snapshot(trim = sim.trimPage, write = sim.writePage)
        val attemptId = ledger.startAttempt(
            OffloadAttempt(
                deviceKey = deviceKey,
                linkId = "synth-peek-1",
                sessionSeq = 1,
                trigger = "manual",
                family = "whoop5",
                firmware = firmware,
                fwSource = fwSource,
                mode = OffloadMode.PEEK,
                startedAtMs = nowMs,
                rangeBefore = rangeBefore,
            ),
        )
        backfiller.begin(family = DeviceFamily.WHOOP5, attemptId = attemptId, generation = 1)

        for (ev in sim.onSendHistorical(hostSeq = 1, nowMs = nowMs)) {
            if (ev is SyntheticStrap.StrapEvent.Notification && ev.charUuid == SyntheticStrap.WHOOP5_DATA_CHAR) {
                nowMs += 200L
                backfiller.ingest(ev.value)
            }
        }
        repeat(5) {
            val due = sim.nextDueMs() ?: return@repeat
            nowMs = due
            for (ev in sim.onTick(due)) {
                if (ev is SyntheticStrap.StrapEvent.Notification && ev.charUuid == SyntheticStrap.WHOOP5_DATA_CHAR) {
                    backfiller.ingest(ev.value)
                }
            }
        }
        nowMs += 60_000L
        val (end, msSinceEnd) = backfiller.classifyIdleTimeout(nowMs)
        val rangeAfter = snapshot(trim = sim.trimPage, write = sim.writePage)
        val latch = HistoryServedLatch.evaluate(
            previous = null,
            deviceKey = deviceKey,
            firmware = firmware,
            end = end,
            recordsDecoded = backfiller.sessionDecodedRecords,
            backlogPagesBefore = rangeBefore.backlogPages,
            rangeBeforeStructured = true,
            liveHrSeen = true,
            attemptEndedAtMs = nowMs,
        )
        ledger.upsertHistoryServedLatch(latch)
        ledger.finishAttempt(
            attemptId,
            OffloadAttemptFinish(
                endedAtMs = nowMs,
                end = end,
                rangeAfter = rangeAfter,
                recordsDecoded = backfiller.sessionDecodedRecords,
                frames = backfiller.sessionFrames,
                bytes = backfiller.sessionBytes,
                chunks = backfiller.sessionChunks,
                endRepeats = backfiller.sessionEndRepeats,
                msSinceLastEnd = msSinceEnd,
                acksSent = backfiller.sessionAcksSent,
                recordsPerSec = 0.07,
                connPriority = "BALANCED",
                phy = "LE_1M",
                summary = OffloadSummary.format(
                    mode = OffloadMode.PEEK,
                    recordsDecoded = backfiller.sessionDecodedRecords,
                    acksSent = backfiller.sessionAcksSent,
                    rangeBefore = rangeBefore,
                    rangeAfter = rangeAfter,
                ),
            ),
        )
        ledger.exportRedactedJson()
    }

    private fun buildStoreFailureJson(): String = runBlocking {
        val scenario = HistoryScenario(
            initialTrimPage = 1_000L,
            initialWritePage = 1_020L,
            pagesPerChunk = 10L,
            recordsPerChunk = 4,
            baseUnix = 1_760_000_000L,
        )
        val sim = SyntheticStrapHistory(scenario)
        val ledger = InMemoryHistoryOffloadLedger()
        val failingArchive = RawChunkArchiveSink { _, _ -> RawArchiveResult.Failed("disk-full") }
        val cursors = MapTrimCursorStore()
        var nowMs = 1_800_000_200_000L

        val backfiller = Backfiller(
            repository = testRepo(),
            deviceId = deviceId,
            cursorStore = cursors,
            ackSink = { error("store failure must withhold ACK 23") },
            rawArchiveSink = failingArchive,
            ack23Enabled = { true },
            offloadLedgerProvider = { ledger },
            wallClockMs = { nowMs },
        )

        val rangeBefore = snapshot(trim = sim.trimPage, write = sim.writePage)
        val attemptId = ledger.startAttempt(
            OffloadAttempt(
                deviceKey = deviceKey,
                linkId = "synth-store-fail-1",
                sessionSeq = 1,
                trigger = "manual",
                family = "whoop5",
                firmware = firmware,
                fwSource = fwSource,
                mode = OffloadMode.ACK,
                startedAtMs = nowMs,
                rangeBefore = rangeBefore,
            ),
        )
        backfiller.begin(family = DeviceFamily.WHOOP5, attemptId = attemptId, generation = 1)

        for (ev in sim.onSendHistorical(hostSeq = 1, nowMs = nowMs)) {
            if (ev is SyntheticStrap.StrapEvent.Notification && ev.charUuid == SyntheticStrap.WHOOP5_DATA_CHAR) {
                nowMs += 200L
                backfiller.ingest(ev.value)
            }
        }
        nowMs += 500L
        val rangeAfter = snapshot(trim = sim.trimPage, write = sim.writePage)
        ledger.finishAttempt(
            attemptId,
            OffloadAttemptFinish(
                endedAtMs = nowMs,
                end = OffloadEnd.STORE_FAILURE,
                rangeAfter = rangeAfter,
                recordsDecoded = backfiller.sessionDecodedRecords,
                frames = backfiller.sessionFrames,
                bytes = backfiller.sessionBytes,
                chunks = backfiller.sessionChunks,
                endRepeats = backfiller.sessionEndRepeats,
                msSinceLastEnd = backfiller.msSinceLastEnd(nowMs),
                acksSent = 0,
                summary = OffloadSummary.format(
                    mode = OffloadMode.ACK,
                    recordsDecoded = backfiller.sessionDecodedRecords,
                    acksSent = 0,
                    rangeBefore = rangeBefore,
                    rangeAfter = rangeAfter,
                ),
            ),
        )
        ledger.exportRedactedJson()
    }

    private fun buildCrcBadChunkJson(): String = runBlocking {
        val scenario = HistoryScenario(
            initialTrimPage = 1_000L,
            initialWritePage = 1_020L,
            pagesPerChunk = 10L,
            recordsPerChunk = 5,
            crcBadAt = setOf(2),
            baseUnix = 1_760_000_000L,
        )
        val sim = SyntheticStrapHistory(scenario)
        val ledger = InMemoryHistoryOffloadLedger()
        val archive = InMemoryRawChunkArchive()
        val cursors = MapTrimCursorStore()
        var nowMs = 1_800_000_300_000L

        val backfiller = Backfiller(
            repository = testRepo(),
            deviceId = deviceId,
            cursorStore = cursors,
            ackSink = { error("peek mode must never invoke ackSink") },
            rejectedSink = { frames, trim, _ ->
                com.noop.ble.RawHistoryArchive(org.robolectric.RuntimeEnvironment.getApplication())
                    .append(frames, trim, DeviceFamily.WHOOP5).written
            },
            rawArchiveSink = archive,
            ack23Enabled = { false },
            offloadLedgerProvider = { ledger },
            wallClockMs = { nowMs },
        )

        val rangeBefore = snapshot(trim = sim.trimPage, write = sim.writePage)
        val attemptId = ledger.startAttempt(
            OffloadAttempt(
                deviceKey = deviceKey,
                linkId = "synth-crc-bad-1",
                sessionSeq = 1,
                trigger = "manual",
                family = "whoop5",
                firmware = firmware,
                fwSource = fwSource,
                mode = OffloadMode.PEEK,
                startedAtMs = nowMs,
                rangeBefore = rangeBefore,
            ),
        )
        backfiller.begin(family = DeviceFamily.WHOOP5, attemptId = attemptId, generation = 1)

        for (ev in sim.onSendHistorical(hostSeq = 1, nowMs = nowMs)) {
            if (ev is SyntheticStrap.StrapEvent.Notification && ev.charUuid == SyntheticStrap.WHOOP5_DATA_CHAR) {
                nowMs += 200L
                backfiller.ingest(ev.value)
            }
        }
        nowMs += 60_000L
        val (end, msSinceEnd) = backfiller.classifyIdleTimeout(nowMs)
        val rangeAfter = snapshot(trim = sim.trimPage, write = sim.writePage)
        ledger.finishAttempt(
            attemptId,
            OffloadAttemptFinish(
                endedAtMs = nowMs,
                end = end,
                rangeAfter = rangeAfter,
                recordsDecoded = backfiller.sessionDecodedRecords,
                frames = backfiller.sessionFrames,
                bytes = backfiller.sessionBytes,
                chunks = backfiller.sessionChunks,
                endRepeats = backfiller.sessionEndRepeats,
                msSinceLastEnd = msSinceEnd,
                acksSent = 0,
                summary = OffloadSummary.format(
                    mode = OffloadMode.PEEK,
                    recordsDecoded = backfiller.sessionDecodedRecords,
                    acksSent = 0,
                    rangeBefore = rangeBefore,
                    rangeAfter = rangeAfter,
                ),
            ),
        )
        ledger.exportRedactedJson()
    }

    private fun buildImplausibleRtcJson(): String = runBlocking {
        val scenario = HistoryScenario(
            initialTrimPage = 1_000L,
            initialWritePage = 1_020L,
            pagesPerChunk = 10L,
            recordsPerChunk = 5,
            implausibleRtcAt = mapOf(1 to 100L, 3 to 500L),
            baseUnix = 1_760_000_000L,
        )
        val sim = SyntheticStrapHistory(scenario)
        val ledger = InMemoryHistoryOffloadLedger()
        val archive = InMemoryRawChunkArchive()
        val cursors = MapTrimCursorStore()
        var nowMs = 1_800_000_400_000L

        val backfiller = Backfiller(
            repository = testRepo(),
            deviceId = deviceId,
            cursorStore = cursors,
            ackSink = { error("peek mode must never invoke ackSink") },
            rawArchiveSink = archive,
            ack23Enabled = { false },
            offloadLedgerProvider = { ledger },
            wallClockMs = { nowMs },
        )

        val rangeBefore = snapshot(trim = sim.trimPage, write = sim.writePage)
        val attemptId = ledger.startAttempt(
            OffloadAttempt(
                deviceKey = deviceKey,
                linkId = "synth-implausible-rtc-1",
                sessionSeq = 1,
                trigger = "manual",
                family = "whoop5",
                firmware = firmware,
                fwSource = fwSource,
                mode = OffloadMode.PEEK,
                startedAtMs = nowMs,
                rangeBefore = rangeBefore,
            ),
        )
        backfiller.begin(family = DeviceFamily.WHOOP5, attemptId = attemptId, generation = 1)

        for (ev in sim.onSendHistorical(hostSeq = 1, nowMs = nowMs)) {
            if (ev is SyntheticStrap.StrapEvent.Notification && ev.charUuid == SyntheticStrap.WHOOP5_DATA_CHAR) {
                nowMs += 200L
                backfiller.ingest(ev.value)
            }
        }
        nowMs += 60_000L
        val (end, msSinceEnd) = backfiller.classifyIdleTimeout(nowMs)
        val rangeAfter = snapshot(trim = sim.trimPage, write = sim.writePage)
        ledger.finishAttempt(
            attemptId,
            OffloadAttemptFinish(
                endedAtMs = nowMs,
                end = end,
                rangeAfter = rangeAfter,
                recordsDecoded = backfiller.sessionDecodedRecords,
                frames = backfiller.sessionFrames,
                bytes = backfiller.sessionBytes,
                chunks = backfiller.sessionChunks,
                endRepeats = backfiller.sessionEndRepeats,
                msSinceLastEnd = msSinceEnd,
                acksSent = 0,
                summary = OffloadSummary.format(
                    mode = OffloadMode.PEEK,
                    recordsDecoded = backfiller.sessionDecodedRecords,
                    acksSent = 0,
                    rangeBefore = rangeBefore,
                    rangeAfter = rangeAfter,
                ),
            ),
        )
        ledger.exportRedactedJson()
    }

    private fun buildEmptyHistoryJson(): String = runBlocking {
        val scenario = HistoryScenario(
            initialTrimPage = 1_000L,
            initialWritePage = 1_004L,
            pagesPerChunk = 10L,
            recordsPerChunk = 5,
            completeFloorPages = 6L,
            baseUnix = 1_760_000_000L,
        )
        val sim = SyntheticStrapHistory(scenario)
        val ledger = InMemoryHistoryOffloadLedger()
        val archive = InMemoryRawChunkArchive()
        val cursors = MapTrimCursorStore()
        var nowMs = 1_800_000_500_000L

        val backfiller = Backfiller(
            repository = testRepo(),
            deviceId = deviceId,
            cursorStore = cursors,
            ackSink = { error("empty history must never invoke ackSink") },
            rawArchiveSink = archive,
            ack23Enabled = { false },
            offloadLedgerProvider = { ledger },
            wallClockMs = { nowMs },
        )

        val rangeBefore = snapshot(trim = sim.trimPage, write = sim.writePage)
        val attemptId = ledger.startAttempt(
            OffloadAttempt(
                deviceKey = deviceKey,
                linkId = "synth-empty-history-1",
                sessionSeq = 1,
                trigger = "manual",
                family = "whoop5",
                firmware = firmware,
                fwSource = fwSource,
                mode = OffloadMode.PEEK,
                startedAtMs = nowMs,
                rangeBefore = rangeBefore,
            ),
        )
        backfiller.begin(family = DeviceFamily.WHOOP5, attemptId = attemptId, generation = 1)

        for (ev in sim.onSendHistorical(hostSeq = 1, nowMs = nowMs)) {
            if (ev is SyntheticStrap.StrapEvent.Notification && ev.charUuid == SyntheticStrap.WHOOP5_DATA_CHAR) {
                nowMs += 200L
                backfiller.ingest(ev.value)
            }
        }
        nowMs += 300L
        val rangeAfter = snapshot(trim = sim.trimPage, write = sim.writePage)
        ledger.finishAttempt(
            attemptId,
            OffloadAttemptFinish(
                endedAtMs = nowMs,
                end = OffloadEnd.HISTORY_COMPLETE,
                rangeAfter = rangeAfter,
                recordsDecoded = backfiller.sessionDecodedRecords,
                frames = backfiller.sessionFrames,
                bytes = backfiller.sessionBytes,
                chunks = backfiller.sessionChunks,
                endRepeats = backfiller.sessionEndRepeats,
                msSinceLastEnd = backfiller.msSinceLastEnd(nowMs),
                acksSent = 0,
                summary = OffloadSummary.format(
                    mode = OffloadMode.PEEK,
                    recordsDecoded = backfiller.sessionDecodedRecords,
                    acksSent = 0,
                    rangeBefore = rangeBefore,
                    rangeAfter = rangeAfter,
                ),
            ),
        )
        ledger.exportRedactedJson()
    }

    private fun buildMultiChunkTranscriptJson(): String {
        val scenario = HistoryScenario(
            initialTrimPage = 2_000L,
            initialWritePage = 2_024L,
            pagesPerChunk = 10L,
            recordsPerChunk = 5,
            completeFloorPages = 6L,
            baseUnix = 1_760_010_000L,
        )
        val sim = SyntheticStrapHistory(scenario)
        val collected = ArrayList<Pair<String, ByteArray>>()
        var nowMs = 1_800_001_000_000L

        fun classifyKind(frame: ByteArray): String {
            return when (com.noop.protocol.classifyHistoricalMeta(com.noop.protocol.Framing.parseFrame(frame, DeviceFamily.WHOOP5))) {
                is com.noop.protocol.HistoricalMeta.Start -> "start"
                is com.noop.protocol.HistoricalMeta.End -> "end"
                is com.noop.protocol.HistoricalMeta.Complete -> "complete"
                is com.noop.protocol.HistoricalMeta.Other -> {
                    val type = frame[8].toInt() and 0xFF
                    if (type == PacketType.HISTORICAL_DATA.rawValue) "data" else "other"
                }
            }
        }

        var events = sim.onSendHistorical(hostSeq = 1, nowMs = nowMs)
        var seq = 2
        while (events.isNotEmpty()) {
            val next = ArrayList<SyntheticStrap.StrapEvent>()
            for (ev in events) {
                if (ev is SyntheticStrap.StrapEvent.Notification && ev.charUuid == SyntheticStrap.WHOOP5_DATA_CHAR) {
                    val kind = classifyKind(ev.value)
                    collected += kind to ev.value
                    if (kind == "end") {
                        val token = checkNotNull(EndToken.parse(ev.value, DeviceFamily.WHOOP5))
                        nowMs += 200L
                        next += sim.onHistoryAck(
                            hostSeq = seq++,
                            payload = byteArrayOf(0x01) + token.rawBytes,
                            nowMs = nowMs,
                        )
                    }
                }
            }
            events = next
        }

        val root = JSONObject().apply {
            put("format", "goose-offload-transcript-v1")
            put("family", "WHOOP_5")
            put("device_id", deviceId)
            put("frame_count", collected.size)
            put(
                "frames",
                JSONArray().apply {
                    for ((kind, bytes) in collected) {
                        put(
                            JSONObject().apply {
                                put("kind", kind)
                                put("hex", bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) })
                            },
                        )
                    }
                },
            )
        }
        return root.toString(2)
    }

    private fun hexToBytes(hex: String): ByteArray {
        check(hex.length % 2 == 0)
        return ByteArray(hex.length / 2) { i ->
            hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    private fun replayTranscript(
        transcriptJson: String,
        archive: InMemoryRawChunkArchive,
        repository: WhoopRepository,
    ): String = runBlocking {
        val root = JSONObject(transcriptJson)
        val family = if (root.getString("family") == "WHOOP_5") DeviceFamily.WHOOP5 else DeviceFamily.WHOOP4
        val framesJson = root.getJSONArray("frames")
        val ledger = InMemoryHistoryOffloadLedger()
        val cursors = MapTrimCursorStore()
        var nowMs = 1_800_002_000_000L

        val backfiller = Backfiller(
            repository = repository,
            deviceId = deviceId,
            cursorStore = cursors,
            ackSink = { AckDisposition.SENT },
            rawArchiveSink = archive,
            ack23Enabled = { true },
            offloadLedgerProvider = { ledger },
            wallClockMs = { nowMs },
        )
        val rangeBefore = snapshot(trim = 2_000L, write = 2_024L)
        val attemptId = ledger.startAttempt(
            OffloadAttempt(
                deviceKey = deviceKey,
                linkId = "transcript-replay-1",
                sessionSeq = 1,
                trigger = "replay",
                family = "whoop5",
                firmware = firmware,
                fwSource = fwSource,
                mode = OffloadMode.ACK,
                startedAtMs = nowMs,
                rangeBefore = rangeBefore,
            ),
        )
        backfiller.begin(family = family, attemptId = attemptId, generation = 1)
        for (i in 0 until framesJson.length()) {
            val frameObj = framesJson.getJSONObject(i)
            nowMs += 100L
            backfiller.ingest(hexToBytes(frameObj.getString("hex")))
        }
        val rangeAfter = snapshot(trim = 2_020L, write = 2_024L)
        ledger.finishAttempt(
            attemptId,
            OffloadAttemptFinish(
                endedAtMs = nowMs,
                end = OffloadEnd.HISTORY_COMPLETE,
                rangeAfter = rangeAfter,
                recordsDecoded = backfiller.sessionDecodedRecords,
                frames = backfiller.sessionFrames,
                bytes = backfiller.sessionBytes,
                chunks = backfiller.sessionChunks,
                endRepeats = backfiller.sessionEndRepeats,
                msSinceLastEnd = backfiller.msSinceLastEnd(nowMs),
                acksSent = backfiller.sessionAcksSent,
                summary = OffloadSummary.format(
                    mode = OffloadMode.ACK,
                    recordsDecoded = backfiller.sessionDecodedRecords,
                    acksSent = backfiller.sessionAcksSent,
                    rangeBefore = rangeBefore,
                    rangeAfter = rangeAfter,
                ),
            ),
        )
        ledger.exportRedactedJson()
    }

    @Test
    fun completeScenarioMatchesCommittedFixtureByteForByte() {
        val actual = buildCompleteJson()
        assertMatchesFixture("complete", actual)
        assertTrue(LinkLedgerRedactor.findPiiLeaks(actual).isEmpty())
        val attempt = JSONObject(actual).getJSONArray("attempts").getJSONObject(0)
        assertEquals("ack", attempt.getString("mode"))
        assertEquals("history_complete", attempt.getString("end"))
        assertEquals(2, attempt.getInt("acks_sent"))
        assertEquals(24, attempt.getInt("backlog_pages_before"))
        assertEquals(4, attempt.getInt("backlog_pages_after"))
        assertEquals("unavailable", attempt.getJSONArray("chunk_rows").getJSONObject(0).getString("expected_count"))
    }

    @Test
    fun peekScenarioMatchesCommittedFixtureByteForByte() {
        val actual = buildPeekJson()
        assertMatchesFixture("peek", actual)
        assertTrue(LinkLedgerRedactor.findPiiLeaks(actual).isEmpty())
        assertFalse("peek ledger must never say History synced", actual.contains("History synced", ignoreCase = true))
        val attempt = JSONObject(actual).getJSONArray("attempts").getJSONObject(0)
        assertEquals("peek", attempt.getString("mode"))
        assertEquals("strap_ended", attempt.getString("end"))
        assertEquals(0, attempt.getInt("acks_sent"))
        assertEquals(4, attempt.getInt("end_repeats"))
        assertEquals(30, attempt.getInt("backlog_pages_before"))
        assertEquals(30, attempt.getInt("backlog_pages_after"))
        assertTrue(attempt.getString("summary").startsWith("peek: acknowledgement off, "))
        assertTrue(attempt.getString("summary").endsWith("before and after"))
    }

    @Test
    fun storeFailureScenarioMatchesCommittedFixtureByteForByte() {
        val actual = buildStoreFailureJson()
        assertMatchesFixture("store_failure", actual)
        assertTrue(LinkLedgerRedactor.findPiiLeaks(actual).isEmpty())
        val attempt = JSONObject(actual).getJSONArray("attempts").getJSONObject(0)
        assertEquals("store_failure", attempt.getString("end"))
        assertEquals(0, attempt.getInt("acks_sent"))
        val chunk0 = attempt.getJSONArray("chunk_rows").getJSONObject(0)
        assertEquals("RAW_ARCHIVE", chunk0.getString("withheld_step"))
        assertTrue(chunk0.isNull("ack_disposition"))
    }

    @Test
    fun crcBadChunkScenarioMatchesCommittedFixtureByteForByte() {
        val actual = buildCrcBadChunkJson()
        assertMatchesFixture("crc_bad_chunk", actual)
        assertTrue(LinkLedgerRedactor.findPiiLeaks(actual).isEmpty())
        val attempt = JSONObject(actual).getJSONArray("attempts").getJSONObject(0)
        assertEquals(0, attempt.getInt("acks_sent"))
        val chunk0 = attempt.getJSONArray("chunk_rows").getJSONObject(0)
        assertEquals(1, chunk0.getInt("crc_rejected"))
        assertTrue(attempt.getInt("records_decoded") > 0)
    }

    @Test
    fun implausibleRtcScenarioMatchesCommittedFixtureByteForByte() {
        val actual = buildImplausibleRtcJson()
        assertMatchesFixture("implausible_rtc", actual)
        assertTrue(LinkLedgerRedactor.findPiiLeaks(actual).isEmpty())
        val attempt = JSONObject(actual).getJSONArray("attempts").getJSONObject(0)
        assertEquals(0, attempt.getInt("acks_sent"))
        val chunk0 = attempt.getJSONArray("chunk_rows").getJSONObject(0)
        assertEquals(2, chunk0.getJSONObject("implausible_by_cause").getInt("lost_rtc"))
    }

    @Test
    fun emptyHistoryScenarioMatchesCommittedFixtureByteForByte() {
        val actual = buildEmptyHistoryJson()
        assertMatchesFixture("empty_history", actual)
        assertTrue(LinkLedgerRedactor.findPiiLeaks(actual).isEmpty())
        val attempt = JSONObject(actual).getJSONArray("attempts").getJSONObject(0)
        assertEquals("history_complete", attempt.getString("end"))
        assertEquals(0, attempt.getInt("records_decoded"))
        assertEquals(0, attempt.getInt("chunks"))
        assertEquals(0, attempt.getInt("acks_sent"))
    }

    @Test
    fun multiChunkTranscriptReplaysTwiceToByteIdenticalRows() {
        val generated = buildMultiChunkTranscriptJson()
        val committed = loadFixture("transcript_multichunk")
        assertEquals(generated, committed)
        assertTrue(LinkLedgerRedactor.findPiiLeaks(committed).isEmpty())

        val rows = linkedMapOf<Long, Int>()
        val repository = SyntheticStrapHistory.inMemoryWhoopRepository(hrByTs = rows)
        val sharedArchive = InMemoryRawChunkArchive()
        val firstJson = replayTranscript(committed, sharedArchive, repository)
        val firstRows = rows.toMap()
        val secondJson = replayTranscript(committed, sharedArchive, repository)
        assertEquals(10, firstRows.size)
        assertEquals(firstRows, rows)

        assertEquals("replaying the multi-chunk transcript twice must yield byte-identical ledger JSON", firstJson, secondJson)
        assertTrue(LinkLedgerRedactor.findPiiLeaks(firstJson).isEmpty())

        val attempt = JSONObject(firstJson).getJSONArray("attempts").getJSONObject(0)
        assertEquals(2, attempt.getInt("chunks"))
        assertEquals(2, attempt.getInt("acks_sent"))
        assertEquals(10, attempt.getInt("records_decoded"))
        assertEquals("content-hashed batchId must deduplicate identical replay to 2 batches total", 2, runBlocking { sharedArchive.outbox.allBatches() }.size)
        assertTrue("durably decoded chunks are marked synced once committed", runBlocking { sharedArchive.outbox.pendingRawBatches(100) }.isEmpty())
        val chunk0 = attempt.getJSONArray("chunk_rows").getJSONObject(0)
        val chunk1 = attempt.getJSONArray("chunk_rows").getJSONObject(1)
        assertNotNull(chunk0.optString("raw_batch_id", null))
        assertNotNull(chunk1.optString("raw_batch_id", null))
        assertFalse(chunk0.getString("raw_batch_id") == chunk1.getString("raw_batch_id"))
        assertEquals("unavailable", chunk0.getString("expected_count"))
        assertEquals("unavailable", chunk1.getString("expected_count"))
    }
}
