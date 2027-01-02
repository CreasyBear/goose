package com.noop.ble

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.noop.ble.offload.AckDisposition
import com.noop.ble.offload.InMemoryHistoryOffloadLedger
import com.noop.ble.offload.NotifyChannel
import com.noop.ble.offload.RawArchiveReceipt
import com.noop.ble.offload.RawArchiveResult
import com.noop.ble.offload.RawChunkArchiveSink
import com.noop.ble.offload.RawOutboxChunkArchive
import com.noop.data.StoreWhoopDao
import com.noop.core.CoreShadowHost
import com.noop.core.StrapNativeSession
import com.noop.data.StreamBatch
import com.noop.data.WhoopRepository
import com.noop.data.raw.InMemoryRawOutbox
import com.noop.protocol.Crc
import com.noop.protocol.DeviceFamily
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Nothing of a block stands in the store twice. The app's own [HistorySync] and store against the packaged core, with a
 * WHOOP MG's record of two beats. A record with one beat, or none, does not show it: only the earlier beats of a record
 * have a time of their own.
 */
@RunWith(AndroidJUnit4::class)
class OneWriterForABlockTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val now = System.currentTimeMillis() / 1000
    /** The strap that the app has selected. The core takes a sync for no other. */
    private lateinit var strap: String

    @Before
    fun theCoreIsOpen() {
        CoreShadowHost.ensureStarted(context, "one-writer")
        assertTrue("the packaged core must open its store", CoreShadowHost.running)
        var id: String? = null
        for (attempt in 0 until 100) {
            id = StrapNativeSession.withFrameWriter { it?.id }
            if (id != null) break
            Thread.sleep(100)
        }
        assertNotNull("a strap is selected", id)
        strap = checkNotNull(id)
    }

    @Test
    fun aBeatOfABlockStandsInTheStoreOnce() {
        blockIsStoredOnce("acknowledgement off", now - 30_000, ackOn = false)
        blockIsStoredOnce("acknowledgement on", now - 29_000, ackOn = true)
        // The END has no second half, so the core holds the block after it has stored the rows.
        blockIsStoredOnce("held by the core", now - 28_000, ackOn = true, token = byteArrayOf())
    }

    /**
     * Regression against the packaged native Swift core (`HistoryCore.Native`):
     * 30 unique v18 records + 55 distinct intact non-event companions + 3 unique valid type-48 events
     * with unproven `UNKNOWN` channel provenance + valid 36-byte padded type-49/subtype-2 END declaring 88
     * -> 88 archived, 85 non-event, 3 unverified events, 0 broken, `frameMissed`, `firstHeldBecause == "frameMissed"`,
     * 0 cursor advance, 0 ACKs; 4 follow-on ENDs with changing END time yield 4 `earlierBlockHeld` results while
     * retaining `firstHeldBecause == "frameMissed"`; repeating across restarts with unproven origin never unlocks ACK 23.
     */
    @Test
    fun mgDeclared88HoldsWithoutProvenHistoricalEvents() {
        val previousStrap = strap
        val holdStrap = "one-writer-mg88-hold-${System.nanoTime()}"
        StrapNativeSession.followActive(holdStrap)
        var boundHoldStrap = false
        for (attempt in 0 until 100) {
            if (StrapNativeSession.withFrameWriter { it?.id } == holdStrap) {
                boundHoldStrap = true
                break
            }
            Thread.sleep(50)
        }
        assertTrue("isolated hold strap must become active writer", boundHoldStrap)
        try {
            val baseUnix = now - 20_000L
            val start = meta(kind = 1, trim = 0L)
            val records30 = (0 until 30).map { i -> record(baseUnix + i * 10L) }
            val companions55 = (0 until 55).map { i -> consoleCompanion(i, baseUnix + i) }
            val events3 = (0 until 3).map { i -> eventFrame(kind = 29 + i, unix = baseUnix + i * 10L, seq = i + 1) }
            val endToken = byteArrayOf(0x11, 0x22, 0x33, 0x44)
            val primaryTrim = baseUnix
            val primaryEnd = paddedEnd36(endUnix = now, declared = 88L, trim = primaryTrim, secondWord = endToken)
            assertEquals("padded MG END must be 36 wire bytes", 36, primaryEnd.size)

            fun runAttempt(
                attemptId: Long,
                followOnEnds: Int,
            ): Triple<HistorySync, InMemoryHistoryOffloadLedger, Pair<List<String>, List<String>>> {
                val told = mutableListOf<String>()
                val lines = mutableListOf<String>()
                val ledger = InMemoryHistoryOffloadLedger()
                val outbox = InMemoryRawOutbox()
                val sync = HistorySync(
                    deviceId = holdStrap,
                    core = { HistoryCore.Native },
                    ledger = { ledger },
                    rawCopy = RawOutboxChunkArchive(outbox),
                    tell = { block -> told += block.endData.joinToString("") { "%02x".format(it) }; AckDisposition.SENT },
                    mayTell = { true },
                    generation = { attemptId.toInt() },
                    storedByCore = { owner, new -> WhoopRepository.from(context).storedByCore(StreamBatch(), owner, new) },
                    log = { lines += it },
                )
                val ledgerId = ledger.startAttempt(
                    com.noop.ble.offload.OffloadAttempt(
                        deviceKey = holdStrap,
                        sessionSeq = attemptId.toInt(),
                        trigger = "manual",
                        family = "whoop5",
                        mode = com.noop.ble.offload.OffloadMode.ACK,
                        startedAtMs = 0L,
                    ),
                )
                assertTrue(sync.begin(DeviceFamily.WHOOP5, attemptId = ledgerId, generation = attemptId.toInt(), mayTell = true))
                val frames = buildList {
                    add(start)
                    addAll(records30)
                    addAll(companions55)
                    addAll(events3)
                    add(primaryEnd)
                    for (retry in 1..followOnEnds) {
                        add(paddedEnd36(endUnix = now + retry * 2L, declared = 88L, trim = primaryTrim, secondWord = endToken))
                    }
                }
                runBlocking {
                    frames.forEach { frame ->
                        sync.bind(frame, channel = NotifyChannel.UNKNOWN)?.let { sync.ingest(it) }
                    }
                }
                sync.linkEnded()
                return Triple(sync, ledger, told to lines)
            }

            // Attempt 1: primary 88-frame block + 4 follow-on ENDs with changing END time and 0 records.
            val (sync1, ledger1, io1) = runAttempt(attemptId = 1L, followOnEnds = 4)
            val (told1, lines1) = io1
            assertEquals("0 calls to tell on held 88-frame block", emptyList<String>(), told1)
            assertNull("0 cursor advance on held 88-frame block", sync1.lastToldTrim)
            assertEquals("88 frames archived in raw copy", 88, sync1.totals.framesInRawCopy)
            assertEquals("firstHeldBecause stays frameMissed after follow-on ENDs", "frameMissed", sync1.totals.firstHeldBecause)
            assertEquals("last heldBecause reflects follow-on earlierBlockHeld", "earlierBlockHeld", sync1.totals.heldBecause)
            val reasons1 = ledger1.latestAttempt()!!.chunkRows.map { it.withheldReason }
            assertEquals(
                listOf("frameMissed", "earlierBlockHeld", "earlierBlockHeld", "earlierBlockHeld", "earlierBlockHeld"),
                reasons1,
            )
            val firstChannelSummary = lines1.first { it.startsWith("Backfill: channel-block ") }
            assertTrue(firstChannelSummary, firstChannelSummary.contains("declared=88 distinctTotal=88 intactNonEvent=85 intactEvents=3"))
            assertTrue(firstChannelSummary, firstChannelSummary.contains("broken=0"))

            // Repeat after restart (fresh HistorySync instances): retry count cannot unlock ACK 23.
            for (restartAttempt in 2L..3L) {
                val (syncN, ledgerN, ioN) = runAttempt(attemptId = restartAttempt, followOnEnds = 0)
                val (toldN, _) = ioN
                assertEquals("restart attempt $restartAttempt must emit 0 ACKs", emptyList<String>(), toldN)
                assertNull("restart attempt $restartAttempt must not advance trim", syncN.lastToldTrim)
                assertEquals("restart attempt $restartAttempt archives all 88 frames", 88, syncN.totals.framesInRawCopy)
                assertEquals("restart attempt $restartAttempt retains frameMissed", "frameMissed", syncN.totals.firstHeldBecause)
                assertEquals(listOf("frameMissed"), ledgerN.latestAttempt()!!.chunkRows.map { it.withheldReason })
            }
        } finally {
            StrapNativeSession.followActive(previousStrap)
            for (attempt in 0 until 100) {
                if (StrapNativeSession.withFrameWriter { it?.id } == previousStrap) break
                Thread.sleep(50)
            }
        }
    }

    /**
     * Build 9 end-to-end JNI regression against the packaged native Swift core (`HistoryCore.Native`):
     * 1. Feed 88 MG frames (30 type-47 + 55 type-50 + 3 type-48 <= newestRecordTime, declared=88) with
     *    `NotifyChannel.UNKNOWN` and `endUnix = T1` -> holds `frameMissed`, 0 ACKs, persists `strap_asked_*`
     *    hold in packaged native SQLite.
     * 2. Replay the exact same 88 frames on `NotifyChannel.W5_DATA_05` (`originCode = 1`) with refreshed
     *    `endUnix = T2 != T1` plus an interleaved live `W5_EVENT_04` DOUBLE_TAP (kind=14), followed by Block 2
     *    -> packaged `HistoryCore.Native` + `HistoryAdmission` + `HistorySync` clear the persisted hold,
     *    archive only historical frames (`88 + 2 = 90`), emit exact ACKs for Block 1 and Block 2, and advance trim.
     */
    @Test
    fun mgDeclared88AcksOnceVerifiedOnDataChannelWithRefreshedEndTime() {
        val previousStrap = strap
        val holdStrap = "one-writer-mg88-b9-ack-${System.nanoTime()}"
        StrapNativeSession.followActive(holdStrap)
        var boundHoldStrap = false
        for (attempt in 0 until 100) {
            if (StrapNativeSession.withFrameWriter { it?.id } == holdStrap) {
                boundHoldStrap = true
                break
            }
            Thread.sleep(50)
        }
        assertTrue("isolated hold strap must become active writer", boundHoldStrap)
        try {
            val baseUnix = now - 20_000L
            val start = meta(kind = 1, trim = 0L)
            val records30 = (0 until 30).map { i -> record(baseUnix + i * 10L) }
            val companions55 = (0 until 55).map { i -> consoleCompanion(i, baseUnix + i) }
            val events3 = (0 until 3).map { i -> eventFrame(kind = 123 - i * 30, unix = baseUnix + i * 10L, seq = i + 1) }
            val liveDoubleTap = eventFrame(kind = 14, unix = now - 5L, seq = 99)

            val block1Trim = baseUnix
            val block1SecondWord = byteArrayOf(0x11, 0x22, 0x33, 0x44)
            val block1EndT1 = paddedEnd36(endUnix = now - 100L, declared = 88L, trim = block1Trim, secondWord = block1SecondWord)
            val block1EndT2 = paddedEnd36(endUnix = now, declared = 88L, trim = block1Trim, secondWord = block1SecondWord)
            val block1TokenHex = (le32(block1Trim) + block1SecondWord).joinToString("") { "%02x".format(it) }

            val block2Trim = baseUnix + 400L
            val block2SecondWord = byteArrayOf(0x55, 0x66, 0x77, 0x18)
            val block2Records = listOf(record(baseUnix + 400L), record(baseUnix + 410L))
            val block2End = paddedEnd36(endUnix = now, declared = 2L, trim = block2Trim, secondWord = block2SecondWord)
            val block2TokenHex = (le32(block2Trim) + block2SecondWord).joinToString("") { "%02x".format(it) }

            fun runAttempt(
                attemptId: Long,
                items: List<Pair<NotifyChannel, ByteArray>>,
            ): Triple<HistorySync, InMemoryHistoryOffloadLedger, Pair<List<String>, List<String>>> {
                val told = mutableListOf<String>()
                val lines = mutableListOf<String>()
                val ledger = InMemoryHistoryOffloadLedger()
                val outbox = InMemoryRawOutbox()
                val sync = HistorySync(
                    deviceId = holdStrap,
                    core = { HistoryCore.Native },
                    ledger = { ledger },
                    rawCopy = RawOutboxChunkArchive(outbox),
                    tell = { block -> told += block.endData.joinToString("") { "%02x".format(it) }; AckDisposition.SENT },
                    mayTell = { true },
                    generation = { attemptId.toInt() },
                    storedByCore = { owner, new -> WhoopRepository.from(context).storedByCore(StreamBatch(), owner, new) },
                    log = { lines += it },
                )
                val ledgerId = ledger.startAttempt(
                    com.noop.ble.offload.OffloadAttempt(
                        deviceKey = holdStrap,
                        sessionSeq = attemptId.toInt(),
                        trigger = "manual",
                        family = "whoop5",
                        mode = com.noop.ble.offload.OffloadMode.ACK,
                        startedAtMs = 0L,
                    ),
                )
                assertTrue(sync.begin(DeviceFamily.WHOOP5, attemptId = ledgerId, generation = attemptId.toInt(), mayTell = true))
                runBlocking {
                    items.forEach { (ch, frame) ->
                        sync.bind(frame, channel = ch)?.let { sync.ingest(it) }
                    }
                }
                sync.linkEnded()
                return Triple(sync, ledger, told to lines)
            }

            // Attempt 1: UNKNOWN origin (endUnix = T1) holds frameMissed and persists strap_asked_* in native SQLite.
            val attempt1Items = (listOf(start) + records30 + companions55 + events3 + listOf(block1EndT1))
                .map { NotifyChannel.UNKNOWN to it }
            val (sync1, ledger1, io1) = runAttempt(attemptId = 1L, items = attempt1Items)
            assertEquals("UNKNOWN origin must emit 0 ACKs", emptyList<String>(), io1.first)
            assertNull("UNKNOWN origin must not advance trim", sync1.lastToldTrim)
            assertEquals("frameMissed", sync1.totals.firstHeldBecause)
            assertEquals(listOf("frameMissed"), ledger1.latestAttempt()!!.chunkRows.map { it.withheldReason })

            // Attempt 2: W5_DATA_05 replay with refreshed endUnix = T2 != T1 + interleaved live W5_EVENT_04 double-tap + Block 2.
            val attempt2Items = buildList {
                add(NotifyChannel.W5_DATA_05 to start)
                records30.forEach { add(NotifyChannel.W5_DATA_05 to it) }
                add(NotifyChannel.W5_EVENT_04 to liveDoubleTap)
                companions55.forEach { add(NotifyChannel.W5_DATA_05 to it) }
                events3.forEach { add(NotifyChannel.W5_DATA_05 to it) }
                add(NotifyChannel.W5_DATA_05 to block1EndT2)
                block2Records.forEach { add(NotifyChannel.W5_DATA_05 to it) }
                add(NotifyChannel.W5_DATA_05 to block2End)
            }
            val (sync2, ledger2, io2) = runAttempt(attemptId = 2L, items = attempt2Items)
            val (told2, lines2) = io2
            assertEquals("verified W5_DATA_05 replay clears persisted hold and passes Block 2", listOf(block1TokenHex, block2TokenHex), told2)
            assertEquals("trim advances through Block 2", block2Trim, sync2.lastToldTrim)
            assertEquals("block frame totals exclude live EVENT_04 (88 + 2 = 90)", 90, sync2.totals.frames)
            assertEquals("rawCopy archives 88 historical frames (excluding live 04) + 2 Block 2 frames", 90, sync2.totals.framesInRawCopy)
            assertNull("no hold after verified replay", sync2.totals.firstHeldBecause)
            assertNull("no heldBecause after verified replay", sync2.totals.heldBecause)
            assertEquals(listOf<String?>(null, null), ledger2.latestAttempt()!!.chunkRows.map { it.withheldReason })
            val block1Telemetry = lines2.first { it.startsWith("Backfill: channel-block ") }
            assertTrue(block1Telemetry, block1Telemetry.contains("W5_EVENT_04:{48=1}"))
            assertTrue(block1Telemetry, block1Telemetry.contains("ackSent=true"))
        } finally {
            StrapNativeSession.followActive(previousStrap)
            for (attempt in 0 until 100) {
                if (StrapNativeSession.withFrameWriter { it?.id } == previousStrap) break
                Thread.sleep(50)
            }
        }
    }

    /**
     * Build 9 Blocker 4 + Blocker 2 packaged JNI (`HistoryCore.Native`) regression on isolated straps:
     * 1. Valid 1,244-byte WHOOP 5/MG type-52 IMU frame (`Whoop5RawImu` shape, countA=100, countB=100) +
     *    1 distinct older intact `W5_DATA_05` type-48 event + END declaring 2 -> 1 ACK cleanly across
     *    `StrandCore`, `HistoryAdmission`, and `HistorySync`.
     * 2. Four intact type-47 records ending at `R` + 1 fresh `W5_DATA_05` event at `R+1` + END declaring 5
     *    with `endUnix = 0xFFFF_FFFF` (`UInt32.max`) -> holds `frameMissed` with 0 ACKs.
     */
    @Test
    fun mgType52ImuPlusOlderData05EventAcksAndMaxEndUnixHolds() {
        val previousStrap = strap
        fun bindIsolatedStrap(id: String) {
            StrapNativeSession.followActive(id)
            var bound = false
            for (attempt in 0 until 100) {
                if (StrapNativeSession.withFrameWriter { it?.id } == id) {
                    bound = true
                    break
                }
                Thread.sleep(50)
            }
            assertTrue("isolated strap $id must become active writer", bound)
        }
        try {
            val baseUnix = now - 20_000L
            val start = meta(kind = 1, trim = 0L)

            // Part 1 (Blocker 4): valid 1,244-byte type-52 IMU + older W5_DATA_05 event + END declaring 2 -> 1 ACK.
            val imuStrap = "one-writer-mg-imu52-${System.nanoTime()}"
            bindIsolatedStrap(imuStrap)
            val imuUnix = baseUnix + 100L
            val imu52 = imu52Frame(unix = imuUnix)
            assertEquals("valid type-52 IMU buffer must be 1244 wire bytes", 1244, imu52.size)
            val olderEvent = eventFrame(kind = 123, unix = imuUnix - 30L, seq = 1)
            val imuTrim = baseUnix + 100L
            val imuSecondWord = byteArrayOf(0x21, 0x32, 0x43, 0x54)
            val imuEnd = paddedEnd36(endUnix = now, declared = 2L, trim = imuTrim, secondWord = imuSecondWord)
            val imuTokenHex = (le32(imuTrim) + imuSecondWord).joinToString("") { "%02x".format(it) }

            val imuTold = mutableListOf<String>()
            val imuLedger = InMemoryHistoryOffloadLedger()
            val imuSync = HistorySync(
                deviceId = imuStrap,
                core = { HistoryCore.Native },
                ledger = { imuLedger },
                rawCopy = RawOutboxChunkArchive(InMemoryRawOutbox()),
                tell = { block -> imuTold += block.endData.joinToString("") { "%02x".format(it) }; AckDisposition.SENT },
                mayTell = { true },
                generation = { 1 },
                storedByCore = { owner, new -> WhoopRepository.from(context).storedByCore(StreamBatch(), owner, new) },
            )
            val imuLedgerId = imuLedger.startAttempt(
                com.noop.ble.offload.OffloadAttempt(
                    deviceKey = imuStrap,
                    sessionSeq = 1,
                    trigger = "manual",
                    family = "whoop5",
                    mode = com.noop.ble.offload.OffloadMode.ACK,
                    startedAtMs = 0L,
                ),
            )
            assertTrue(imuSync.begin(DeviceFamily.WHOOP5, attemptId = imuLedgerId, generation = 1, mayTell = true))
            runBlocking {
                listOf(start, imu52, olderEvent, imuEnd).forEach { frame ->
                    imuSync.bind(frame, channel = NotifyChannel.W5_DATA_05)?.let { imuSync.ingest(it) }
                }
            }
            imuSync.linkEnded()
            assertEquals("mixed type-52 IMU + older W5_DATA_05 event must emit exact 1 ACK", listOf(imuTokenHex), imuTold)
            assertEquals("trim advances on mixed IMU block", imuTrim, imuSync.lastToldTrim)
            assertEquals("block totals count both IMU and event", 2, imuSync.totals.frames)
            assertEquals("rawCopy archives event while native core archives high-rate IMU", 1, imuSync.totals.framesInRawCopy)
            assertNull("no hold on mixed type-52 IMU block", imuSync.totals.firstHeldBecause)
            assertNull("no heldBecause on mixed type-52 IMU block", imuSync.totals.heldBecause)

            // Part 2 (V2 Fix 2): recordless W5_DATA_05 event+console block (0 type-47 records) PASSES cleanly,
            // while an UNKNOWN-origin event with UInt32.max END unix STILL holds with 0 ACKs!
            val recordlessStrap = "one-writer-mg-recordless-${System.nanoTime()}"
            bindIsolatedStrap(recordlessStrap)
            val offWristEv1 = eventFrame(kind = 7, unix = baseUnix + 200L, seq = 1)
            val offWristEv2 = eventFrame(kind = 21, unix = baseUnix + 5_200L, seq = 2)
            val offWristConsole = consoleCompanion(1, baseUnix + 5_201L)
            val recordlessTrim = baseUnix + 5_210L
            val recordlessSecondWord = byteArrayOf(0x41, 0x52, 0x63, 0x74)
            val recordlessEnd = paddedEnd36(endUnix = now, declared = 3L, trim = recordlessTrim, secondWord = recordlessSecondWord)
            val recordlessTokenHex = (le32(recordlessTrim) + recordlessSecondWord).joinToString("") { "%02x".format(it) }

            val recordlessTold = mutableListOf<String>()
            val recordlessLedger = InMemoryHistoryOffloadLedger()
            val recordlessSync = HistorySync(
                deviceId = recordlessStrap,
                core = { HistoryCore.Native },
                ledger = { recordlessLedger },
                rawCopy = RawOutboxChunkArchive(InMemoryRawOutbox()),
                tell = { block -> recordlessTold += block.endData.joinToString("") { "%02x".format(it) }; AckDisposition.SENT },
                mayTell = { true },
                generation = { 1 },
                storedByCore = { owner, new -> WhoopRepository.from(context).storedByCore(StreamBatch(), owner, new) },
            )
            val recordlessLedgerId = recordlessLedger.startAttempt(
                com.noop.ble.offload.OffloadAttempt(
                    deviceKey = recordlessStrap,
                    sessionSeq = 1,
                    trigger = "manual",
                    family = "whoop5",
                    mode = com.noop.ble.offload.OffloadMode.ACK,
                    startedAtMs = 0L,
                ),
            )
            assertTrue(recordlessSync.begin(DeviceFamily.WHOOP5, attemptId = recordlessLedgerId, generation = 1, mayTell = true))
            runBlocking {
                listOf(start, offWristConsole, offWristEv1, offWristEv2, recordlessEnd).forEach { frame ->
                    recordlessSync.bind(frame, channel = NotifyChannel.W5_DATA_05)?.let { recordlessSync.ingest(it) }
                }
            }
            recordlessSync.linkEnded()
            assertEquals("recordless W5_DATA_05 event+console block must ACK", listOf(recordlessTokenHex), recordlessTold)
            assertEquals("trim advances on recordless W5_DATA_05 block", recordlessTrim, recordlessSync.lastToldTrim)
            assertNull("no hold on recordless W5_DATA_05 block", recordlessSync.totals.firstHeldBecause)

            // Control (Blocker 3): 4 records + W5_DATA_05 event at R+1 + UInt32.max END unix -> holds frameMissed, 0 ACKs.
            val maxEndStrap = "one-writer-mg-maxend-${System.nanoTime()}"
            bindIsolatedStrap(maxEndStrap)
            val fourRecords = (1L..4L).map { i -> record(baseUnix + i) }
            val freshEvent = eventFrame(kind = 123, unix = baseUnix + 5L, seq = 2)
            val maxEndTrim = baseUnix + 500L
            val maxEndSecondWord = byteArrayOf(0x31, 0x42, 0x53, 0x64)
            val maxEnd = paddedEnd36(endUnix = 0xFFFF_FFFFL, declared = 5L, trim = maxEndTrim, secondWord = maxEndSecondWord)

            val maxEndTold = mutableListOf<String>()
            val maxEndLedger = InMemoryHistoryOffloadLedger()
            val maxEndSync = HistorySync(
                deviceId = maxEndStrap,
                core = { HistoryCore.Native },
                ledger = { maxEndLedger },
                rawCopy = RawOutboxChunkArchive(InMemoryRawOutbox()),
                tell = { block -> maxEndTold += block.endData.joinToString("") { "%02x".format(it) }; AckDisposition.SENT },
                mayTell = { true },
                generation = { 1 },
                storedByCore = { owner, new -> WhoopRepository.from(context).storedByCore(StreamBatch(), owner, new) },
            )
            val maxEndLedgerId = maxEndLedger.startAttempt(
                com.noop.ble.offload.OffloadAttempt(
                    deviceKey = maxEndStrap,
                    sessionSeq = 1,
                    trigger = "manual",
                    family = "whoop5",
                    mode = com.noop.ble.offload.OffloadMode.ACK,
                    startedAtMs = 0L,
                ),
            )
            assertTrue(maxEndSync.begin(DeviceFamily.WHOOP5, attemptId = maxEndLedgerId, generation = 1, mayTell = true))
            runBlocking {
                (listOf(start) + fourRecords + listOf(freshEvent, maxEnd)).forEach { frame ->
                    maxEndSync.bind(frame, channel = NotifyChannel.W5_DATA_05)?.let { maxEndSync.ingest(it) }
                }
            }
            maxEndSync.linkEnded()
            assertEquals("W5_DATA_05 event + UInt32.max END unix must emit 0 ACKs", emptyList<String>(), maxEndTold)
            assertNull("W5_DATA_05 event + UInt32.max END unix must not advance trim", maxEndSync.lastToldTrim)
            assertEquals("frameMissed", maxEndSync.totals.firstHeldBecause)
        } finally {
            StrapNativeSession.followActive(previousStrap)
            for (attempt in 0 until 100) {
                if (StrapNativeSession.withFrameWriter { it?.id } == previousStrap) break
                Thread.sleep(50)
            }
        }
    }

    /**
     * Build 10 Block 56 packaged JNI (`HistoryCore.Native`) regression on isolated straps:
     * 1. Feed exact Block 56 mix (`9` type-47 + `8` older `W5_DATA_05` type-48 + `33` type-50 +
     *    `2` unfamiliar-routing CRC-valid type-54 on `W5_DATA_05`, declared `52`) against packaged
     *    `HistoryCore.Native` -> `52` archived, `0` broken, `1` ACK emitted, Block 57 passes.
     * 2. Control on a separate isolated strap: same Block 56 mix with 1 corrupted CRC-32 byte in one
     *    type-54 -> `0` ACKs (`frameBroken`).
     */
    @Test
    fun mgBlock56Type54UnfamiliarRoutingAcksOnceCrcValidOnDataChannel() {
        val previousStrap = strap
        fun bindIsolatedStrap(id: String) {
            StrapNativeSession.followActive(id)
            var bound = false
            for (attempt in 0 until 100) {
                if (StrapNativeSession.withFrameWriter { it?.id } == id) {
                    bound = true
                    break
                }
                Thread.sleep(50)
            }
            assertTrue("isolated strap $id must become active writer", bound)
        }
        try {
            val baseUnix = now - 20_000L
            val start = meta(kind = 1, trim = 0L)
            val records9 = (0 until 9).map { i -> record(baseUnix + i * 10L) }
            val events8 = (0 until 8).map { i -> eventFrame(kind = 10 + i, unix = baseUnix + i * 10L, seq = i + 1) }
            val companions33 = (0 until 33).map { i -> consoleCompanion(i, baseUnix + i) }
            val puffin54A = puffinWrapperFrame(type = 54, routing = 0x0102, seq = 1, unix = baseUnix + 5L)
            val puffin54B = puffinWrapperFrame(type = 54, routing = 0x0405, seq = 2, unix = baseUnix + 15L)

            val block56Trim = baseUnix + 560L
            val block56SecondWord = byteArrayOf(0x12, 0x34, 0x56, 0x78)
            val block56End = paddedEnd36(endUnix = now, declared = 52L, trim = block56Trim, secondWord = block56SecondWord)
            val block56TokenHex = (le32(block56Trim) + block56SecondWord).joinToString("") { "%02x".format(it) }

            val block57Trim = baseUnix + 570L
            val block57SecondWord = byteArrayOf(0x21, 0x43, 0x65, 0x77)
            val block57Records = listOf(record(baseUnix + 570L), record(baseUnix + 580L))
            val block57End = paddedEnd36(endUnix = now + 5L, declared = 2L, trim = block57Trim, secondWord = block57SecondWord)
            val block57TokenHex = (le32(block57Trim) + block57SecondWord).joinToString("") { "%02x".format(it) }

            // Positive: Block 56 mix with 2 CRC-valid unfamiliar-routing type-54 on W5_DATA_05 -> 52 archived, 0 broken, 1 ACK, Block 57 passes.
            val holdStrap = "one-writer-mg-b56-puffin54-${System.nanoTime()}"
            bindIsolatedStrap(holdStrap)
            val told = mutableListOf<String>()
            val lines = mutableListOf<String>()
            val ledger = InMemoryHistoryOffloadLedger()
            val sync = HistorySync(
                deviceId = holdStrap,
                core = { HistoryCore.Native },
                ledger = { ledger },
                rawCopy = RawOutboxChunkArchive(InMemoryRawOutbox()),
                tell = { block -> told += block.endData.joinToString("") { "%02x".format(it) }; AckDisposition.SENT },
                mayTell = { true },
                generation = { 1 },
                storedByCore = { owner, new -> WhoopRepository.from(context).storedByCore(StreamBatch(), owner, new) },
                log = { lines += it },
            )
            val ledgerId = ledger.startAttempt(
                com.noop.ble.offload.OffloadAttempt(
                    deviceKey = holdStrap,
                    sessionSeq = 1,
                    trigger = "manual",
                    family = "whoop5",
                    mode = com.noop.ble.offload.OffloadMode.ACK,
                    startedAtMs = 0L,
                ),
            )
            assertTrue(sync.begin(DeviceFamily.WHOOP5, attemptId = ledgerId, generation = 1, mayTell = true))
            val positiveFrames = buildList {
                add(start)
                addAll(records9)
                addAll(events8)
                addAll(companions33)
                add(puffin54A)
                add(puffin54B)
                add(block56End)
                addAll(block57Records)
                add(block57End)
            }
            runBlocking {
                positiveFrames.forEach { frame ->
                    sync.bind(frame, channel = NotifyChannel.W5_DATA_05)?.let { sync.ingest(it) }
                }
            }
            sync.linkEnded()

            assertEquals("Block 56 and Block 57 must each emit 1 ACK", listOf(block56TokenHex, block57TokenHex), told)
            assertEquals("trim advances through Block 57", block57Trim, sync.lastToldTrim)
            assertEquals("52 + 2 = 54 frames archived in raw copy", 54, sync.totals.framesInRawCopy)
            assertNull("no hold on Block 56/57", sync.totals.firstHeldBecause)
            assertNull("no heldBecause on Block 56/57", sync.totals.heldBecause)
            val block56Line = lines.first { it.startsWith("Backfill: channel-block ") }
            assertTrue(block56Line, block56Line.contains("declared=52 distinctTotal=52 intactNonEvent=44 intactEvents=8"))
            assertTrue(block56Line, block56Line.contains("broken=0 hasLost=false ackSent=true"))

            // Control: same Block 56 mix with 1 corrupted CRC-32 byte in type-54 -> 0 ACKs, held with 1 CRC failure.
            val corruptStrap = "one-writer-mg-b56-badcrc-${System.nanoTime()}"
            bindIsolatedStrap(corruptStrap)
            val corruptPuffin54 = puffin54A.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 0x01).toByte() }
            val corruptTold = mutableListOf<String>()
            val corruptLines = mutableListOf<String>()
            val corruptLedger = InMemoryHistoryOffloadLedger()
            val corruptSync = HistorySync(
                deviceId = corruptStrap,
                core = { HistoryCore.Native },
                ledger = { corruptLedger },
                rawCopy = RawOutboxChunkArchive(InMemoryRawOutbox()),
                tell = { block -> corruptTold += block.endData.joinToString("") { "%02x".format(it) }; AckDisposition.SENT },
                mayTell = { true },
                generation = { 1 },
                storedByCore = { owner, new -> WhoopRepository.from(context).storedByCore(StreamBatch(), owner, new) },
                log = { corruptLines += it },
            )
            val corruptLedgerId = corruptLedger.startAttempt(
                com.noop.ble.offload.OffloadAttempt(
                    deviceKey = corruptStrap,
                    sessionSeq = 1,
                    trigger = "manual",
                    family = "whoop5",
                    mode = com.noop.ble.offload.OffloadMode.ACK,
                    startedAtMs = 0L,
                ),
            )
            assertTrue(corruptSync.begin(DeviceFamily.WHOOP5, attemptId = corruptLedgerId, generation = 1, mayTell = true))
            val corruptFrames = buildList {
                add(start)
                addAll(records9)
                addAll(events8)
                addAll(companions33)
                add(corruptPuffin54)
                add(puffin54B)
                add(block56End)
            }
            runBlocking {
                corruptFrames.forEach { frame ->
                    corruptSync.bind(frame, channel = NotifyChannel.W5_DATA_05)?.let { corruptSync.ingest(it) }
                }
            }
            corruptSync.linkEnded()

            assertEquals("corrupted CRC-32 type-54 must emit 0 ACKs", emptyList<String>(), corruptTold)
            assertNull("corrupted CRC-32 type-54 must not advance trim", corruptSync.lastToldTrim)
            assertTrue(
                "corrupted CRC-32 type-54 must hold block (saw ${corruptSync.totals.firstHeldBecause})",
                corruptSync.totals.firstHeldBecause in setOf("frameBroken", "frameMissed"),
            )
            assertEquals(
                "corrupted CRC-32 type-54 must record 1 CRC failure in ledger",
                1,
                corruptLedger.latestAttempt()!!.chunkRows.single().crcRejected,
            )
            val corruptBlockLine = corruptLines.first { it.startsWith("Backfill: channel-block ") }
            assertTrue(corruptBlockLine, corruptBlockLine.contains("broken=1 hasLost=true ackSent=false"))
        } finally {
            StrapNativeSession.followActive(previousStrap)
            for (attempt in 0 until 100) {
                if (StrapNativeSession.withFrameWriter { it?.id } == previousStrap) break
                Thread.sleep(50)
            }
        }
    }

    /**
     * Build 10 V3 Blocker 1 & Blocker 6 packaged JNI (`HistoryCore.Native`) regressions on isolated straps:
     * 1. Blocker 1 (MG type-56 metadata): Block 56 mix (`9` type-47 + `8` `W5_DATA_05` type-48 + `33` type-50 +
     *    `2` unfamiliar-routing CRC-valid type-54 on `W5_DATA_05`) closed by strict-routing WHOOP 5
     *    **type-56 `HISTORY_END`** (declaring `52`) + **type-56 `HISTORY_COMPLETE`** -> `1` ACK, `0` holds!
     * 2. Blocker 6 (External range JNI):
     *    - Genuine external trim (`cap=1024, trimPage=635, writePage=700`, persisted hold `630`, clean disjoint END `640`)
     *      -> clears persisted hold and emits `1` ACK!
     *    - Ring-wrap non-trim (`cap=1024, trimPage=1000, writePage=20`, persisted hold `4`, disjoint END `8`)
     *      -> stays HELD (`0` ACKs)!
     */
    @Test
    fun mgType56MetadataAndExternalRangeTrimWrapSafetyThroughJni() {
        val previousStrap = strap
        fun bindIsolatedStrap(id: String) {
            StrapNativeSession.followActive(id)
            for (attempt in 0 until 100) {
                if (StrapNativeSession.withFrameWriter { it?.id } == id) break
                Thread.sleep(50)
            }
            assertEquals("isolated test strap must become active writer", id, StrapNativeSession.withFrameWriter { it?.id })
        }
        fun structuredRange(trimPage: Long, writePage: Long, capacityPages: Long) =
            com.noop.protocol.DataRangeReply.Result.Structured(
                revision = 1,
                originSeq = 1,
                boundaryPage = 0L,
                readPage = trimPage,
                writePage = writePage,
                trimPage = trimPage,
                wrapState = 0L,
                capacityPages = capacityPages,
                recordEstimate = 65L,
                derivedWord = 0L,
                clocks = List(4) {
                    com.noop.protocol.DataRangeReply.RangeClock(now, 0L, com.noop.protocol.DataRangeReply.ClockValidity.VALID)
                },
                backlogPages = if (writePage >= trimPage) writePage - trimPage else writePage + (capacityPages - trimPage),
                ringFault = null,
                estimatedBacklogMinutes = 2L,
                estimateBasis = com.noop.protocol.DataRangeReply.EstimateBasis.RECORD_ESTIMATE,
                padBytes = 0,
            )

        try {
            val baseUnix = now - 6_000L

            // 1. Blocker 1 JNI parity: Block 56 mix closed by strict-routing WHOOP 5 type-56 END + type-56 COMPLETE.
            val type56Strap = "one-writer-mg-type56-${System.nanoTime()}"
            bindIsolatedStrap(type56Strap)
            val records9 = (1L..9L).map { i -> record(baseUnix + i) }
            val events8 = (1..8).map { i -> eventFrame(kind = 14 + i, unix = baseUnix - 120L + i, seq = i) }
            val companions33 = (1..33).map { i -> consoleCompanion(index = i, unix = baseUnix + 20L + i) }
            val puffin54A = puffinWrapperFrame(type = 54, routing = 0x0102, seq = 1, unix = baseUnix + 70L)
            val puffin54B = puffinWrapperFrame(type = 54, routing = 0x0405, seq = 2, unix = baseUnix + 71L)
            val t56Trim = baseUnix + 900L
            val t56Word = byteArrayOf(0x51, 0x62, 0x73, 0x74)
            val t56TokenHex = (le32(t56Trim) + t56Word).joinToString("") { "%02x".format(it) }
            val t56Start = meta(kind = 1, trim = 0L, packetType = 56)
            val t56End = paddedEnd36(endUnix = now, declared = 52L, trim = t56Trim, secondWord = t56Word, packetType = 56)
            val t56Complete = meta(kind = 3, trim = 0L, packetType = 56)

            val t56Told = mutableListOf<String>()
            val t56Ledger = InMemoryHistoryOffloadLedger()
            val t56Sync = HistorySync(
                deviceId = type56Strap,
                core = { HistoryCore.Native },
                ledger = { t56Ledger },
                rawCopy = RawOutboxChunkArchive(InMemoryRawOutbox()),
                tell = { block -> t56Told += block.endData.joinToString("") { "%02x".format(it) }; AckDisposition.SENT },
                mayTell = { true },
                generation = { 1 },
                storedByCore = { owner, new -> WhoopRepository.from(context).storedByCore(StreamBatch(), owner, new) },
            )
            val t56LedgerId = t56Ledger.startAttempt(
                com.noop.ble.offload.OffloadAttempt(
                    deviceKey = type56Strap,
                    sessionSeq = 1,
                    trigger = "manual",
                    family = "whoop5",
                    mode = com.noop.ble.offload.OffloadMode.ACK,
                    startedAtMs = 0L,
                ),
            )
            assertTrue(t56Sync.begin(DeviceFamily.WHOOP5, attemptId = t56LedgerId, generation = 1, mayTell = true))
            var t56Completed: HistorySync.Completion? = null
            runBlocking {
                (listOf(t56Start) + records9 + events8 + companions33 + listOf(puffin54A, puffin54B, t56End, t56Complete)).forEach { frame ->
                    t56Sync.bind(frame, channel = NotifyChannel.W5_DATA_05)?.let { ingress ->
                        t56Sync.ingest(ingress)?.let { t56Completed = it }
                    }
                }
            }
            t56Sync.linkEnded()
            assertEquals("type-56 END on Block 56 must emit 1 ACK", listOf(t56TokenHex), t56Told)
            assertNotNull("type-56 COMPLETE must close attempt cleanly", t56Completed)
            assertNull("type-56 Block 56 must have 0 holds", t56Sync.totals.firstHeldBecause)

            // 2a. Blocker 6 JNI: genuine external trim (cap=1024, read=635, write=700, held=630, disjoint END=640) -> 1 ACK!
            val extTrimStrap = "one-writer-mg-exttrim-${System.nanoTime()}"
            bindIsolatedStrap(extTrimStrap)
            val start49 = meta(1, 0L)
            val extTold1 = mutableListOf<String>()
            val extLedger = InMemoryHistoryOffloadLedger()
            fun makeSync(id: String, out: MutableList<String>, gen: Int) = HistorySync(
                deviceId = id,
                core = { HistoryCore.Native },
                ledger = { extLedger },
                rawCopy = RawOutboxChunkArchive(InMemoryRawOutbox()),
                tell = { block -> out += block.endData.joinToString("") { "%02x".format(it) }; AckDisposition.SENT },
                mayTell = { true },
                generation = { gen },
                storedByCore = { owner, new -> WhoopRepository.from(context).storedByCore(StreamBatch(), owner, new) },
            )
            // Attempt 1: hold block at trim=630 (1 record, declared=2 -> frameMissed).
            val extSync1 = makeSync(extTrimStrap, extTold1, gen = 1)
            assertTrue(extSync1.begin(DeviceFamily.WHOOP5, attemptId = 1L, generation = 1, mayTell = true))
            runBlocking {
                listOf(
                    start49,
                    record(baseUnix + 100L),
                    paddedEnd36(endUnix = now - 60L, declared = 2L, trim = 630L, secondWord = byteArrayOf(1, 2, 3, 4)),
                ).forEach { frame ->
                    extSync1.bind(frame, channel = NotifyChannel.W5_DATA_05)?.let { extSync1.ingest(it) }
                }
            }
            extSync1.linkEnded()
            assertEquals("short block 630 must hold", emptyList<String>(), extTold1)
            assertEquals("frameMissed", extSync1.totals.firstHeldBecause)

            // Attempt 2: verified GET_DATA_RANGE (cap=1024, trimPage=635, writePage=700) clears hold for clean disjoint END 640!
            val extTold2 = mutableListOf<String>()
            val extSync2 = makeSync(extTrimStrap, extTold2, gen = 2)
            val ext640Word = byteArrayOf(5, 6, 7, 8)
            val ext640Hex = (le32(640L) + ext640Word).joinToString("") { "%02x".format(it) }
            assertTrue(extSync2.begin(DeviceFamily.WHOOP5, attemptId = 2L, generation = 2, mayTell = true))
            extSync2.rangeAtStart = structuredRange(trimPage = 635L, writePage = 700L, capacityPages = 1024L)
            runBlocking {
                listOf(
                    start49,
                    record(baseUnix + 200L),
                    paddedEnd36(endUnix = now, declared = 1L, trim = 640L, secondWord = ext640Word),
                ).forEach { frame ->
                    extSync2.bind(frame, channel = NotifyChannel.W5_DATA_05)?.let { extSync2.ingest(it) }
                }
            }
            extSync2.linkEnded()
            assertEquals("genuine external trim 630->635 clears hold for disjoint END 640", listOf(ext640Hex), extTold2)
            assertNull("external trim clearance must leave no hold", extSync2.totals.firstHeldBecause)

            // 2b. Blocker 6 JNI: ring-wrap non-trim (cap=1024, read=1000, write=20, held=4, disjoint END=8) -> stays HELD (0 ACKs)!
            val wrapStrap = "one-writer-mg-wrap-${System.nanoTime()}"
            bindIsolatedStrap(wrapStrap)
            val wrapTold1 = mutableListOf<String>()
            val wrapSync1 = makeSync(wrapStrap, wrapTold1, gen = 1)
            assertTrue(wrapSync1.begin(DeviceFamily.WHOOP5, attemptId = 3L, generation = 1, mayTell = true))
            runBlocking {
                listOf(
                    start49,
                    record(baseUnix + 300L),
                    paddedEnd36(endUnix = now - 60L, declared = 2L, trim = 4L, secondWord = byteArrayOf(9, 10, 11, 12)),
                ).forEach { frame ->
                    wrapSync1.bind(frame, channel = NotifyChannel.W5_DATA_05)?.let { wrapSync1.ingest(it) }
                }
            }
            wrapSync1.linkEnded()
            assertEquals("short block 4 must hold", emptyList<String>(), wrapTold1)
            assertEquals("frameMissed", wrapSync1.totals.firstHeldBecause)

            val wrapTold2 = mutableListOf<String>()
            val wrapSync2 = makeSync(wrapStrap, wrapTold2, gen = 2)
            assertTrue(wrapSync2.begin(DeviceFamily.WHOOP5, attemptId = 4L, generation = 2, mayTell = true))
            wrapSync2.rangeAtStart = structuredRange(trimPage = 1000L, writePage = 20L, capacityPages = 1024L)
            runBlocking {
                listOf(
                    start49,
                    record(baseUnix + 400L),
                    paddedEnd36(endUnix = now, declared = 1L, trim = 8L, secondWord = byteArrayOf(13, 14, 15, 16)),
                ).forEach { frame ->
                    wrapSync2.bind(frame, channel = NotifyChannel.W5_DATA_05)?.let { wrapSync2.ingest(it) }
                }
            }
            wrapSync2.linkEnded()
            assertEquals("ring-wrap non-trim (read=1000, write=20, held=4, END=8) must stay HELD (0 ACKs)", emptyList<String>(), wrapTold2)
            assertEquals("frameMissed", wrapSync2.totals.firstHeldBecause)
        } finally {
            StrapNativeSession.followActive(previousStrap)
            for (attempt in 0 until 100) {
                if (StrapNativeSession.withFrameWriter { it?.id } == previousStrap) break
                Thread.sleep(50)
            }
        }
    }

    /**
     * Build 12 end-to-end JNI regression against the packaged native Swift core (`HistoryCore.Native`):
     * Reproduces the Build 11 incident signature (`60/60 submitted -> empty clock-refreshed 60/0 END ->
     * restart + fresh correlated structured range -> 62/62 at +4 with DATA_05 events kinds 29 & 110 at
     * zero-based positions 30 & 31 -> two-phase raw confirmation -> ACK B -> ACK C + HISTORY_COMPLETE`),
     * plus negative controls for missing range proof, raw archive failure, mismatched raw receipt digest,
     * and missing prior host ACK submission proof (`AckDisposition.TRANSPORT_DECLINED`).
     */
    @Test
    fun mgCoveredEndThenNextPageAfterRestartThroughJni() {
        val previousStrap = strap
        fun bindIsolatedStrap(id: String) {
            StrapNativeSession.followActive(id)
            for (attempt in 0 until 100) {
                if (StrapNativeSession.withFrameWriter { it?.id } == id) break
                Thread.sleep(50)
            }
            assertEquals("isolated test strap must become active writer", id, StrapNativeSession.withFrameWriter { it?.id })
        }
        fun structuredRange(trimPage: Long, readPage: Long, writePage: Long, capacityPages: Long = 131_072L) =
            com.noop.protocol.DataRangeReply.Result.Structured(
                revision = 1,
                originSeq = 1,
                boundaryPage = 0L,
                readPage = readPage,
                writePage = writePage,
                trimPage = trimPage,
                wrapState = 0L,
                capacityPages = capacityPages,
                recordEstimate = 90L,
                derivedWord = 0L,
                clocks = List(4) {
                    com.noop.protocol.DataRangeReply.RangeClock(now, 0L, com.noop.protocol.DataRangeReply.ClockValidity.VALID)
                },
                backlogPages = if (writePage >= trimPage) writePage - trimPage else writePage + (capacityPages - trimPage),
                ringFault = null,
                estimatedBacklogMinutes = 10L,
                estimateBasis = com.noop.protocol.DataRangeReply.EstimateBasis.RECORD_ESTIMATE,
                padBytes = 0,
            )

        try {
            val baseUnix = now - 12_000L
            val trimA = 14L
            val wordA = byteArrayOf(0x11, 0x22, 0x33, 0x44)
            val hexA = (le32(trimA) + wordA).joinToString("") { "%02x".format(it) }
            val trimB = 18L
            val wordB = byteArrayOf(0x55, 0x66, 0x77, 0x78)
            val hexB = (le32(trimB) + wordB).joinToString("") { "%02x".format(it) }
            val trimC = 22L
            val wordC = byteArrayOf(0x21, 0x32, 0x43, 0x54)
            val hexC = (le32(trimC) + wordC).joinToString("") { "%02x".format(it) }

            val start49 = meta(kind = 1, trim = 0L)
            val complete49 = meta(kind = 3, trim = 0L)
            val recordsA = (0 until 60).map { i -> record(baseUnix + i * 10L) }
            val endA1 = paddedEnd36(endUnix = now - 120L, declared = 60L, trim = trimA, secondWord = wordA, subsec = 0x0100, seq = 1)
            val endAEmptyRefreshed1 = paddedEnd36(endUnix = now - 118L, declared = 60L, trim = trimA, secondWord = wordA, subsec = 0x0100, seq = 2)
            val endAEmptyRefreshed2 = paddedEnd36(endUnix = now - 116L, declared = 60L, trim = trimA, secondWord = wordA, subsec = 0x0100, seq = 3)

            // Block B: 60 distinct type-47 records + 2 DATA_05 type-48 events (kinds 29 & 110) at zero-based positions 30 & 31.
            val blockBBase = baseUnix + 1_000L
            val recordsB = (0 until 60).map { i -> record(blockBBase + i * 10L) }
            val ev29 = eventFrame(kind = 29, unix = blockBBase + 250L, seq = 30)
            val ev110 = eventFrame(kind = 110, unix = blockBBase + 260L, seq = 31)
            val bodyB = recordsB.subList(0, 30) + listOf(ev29, ev110) + recordsB.subList(30, 60)
            assertEquals("Block B body has 62 frames", 62, bodyB.size)
            val endB1 = paddedEnd36(endUnix = now - 60L, declared = 62L, trim = trimB, secondWord = wordB, subsec = 0x0200, seq = 4)
            val endBEmpty = paddedEnd36(endUnix = now - 58L, declared = 62L, trim = trimB, secondWord = wordB, subsec = 0x0200, seq = 5)
            val endBRetry = paddedEnd36(endUnix = now - 20L, declared = 62L, trim = trimB, secondWord = wordB, subsec = 0x0200, seq = 6)

            val recordsC = (0 until 2).map { i -> record(blockBBase + 1_000L + i * 10L) }
            val endC = paddedEnd36(endUnix = now - 10L, declared = 2L, trim = trimC, secondWord = wordC, subsec = 0x0300, seq = 7)

            // 1. Happy path + negative controls (missing range, raw failure, mismatched raw receipt digest) on isolated strap.
            val coveredStrap = "one-writer-mg-covered-${System.nanoTime()}"
            bindIsolatedStrap(coveredStrap)
            val ledger = InMemoryHistoryOffloadLedger()
            fun makeSync(
                id: String,
                gen: Int,
                out: MutableList<String>,
                outLines: MutableList<String>,
                rawSink: RawChunkArchiveSink = RawOutboxChunkArchive(InMemoryRawOutbox()),
                disposition: AckDisposition = AckDisposition.SENT,
            ) = HistorySync(
                deviceId = id,
                core = { HistoryCore.Native },
                ledger = { ledger },
                rawCopy = rawSink,
                tell = { block ->
                    val payload = com.noop.ble.offload.HistoryAck23.positive(block)
                    assertEquals("opcode 23 payload must be [1] + 8-byte token", 9, payload.bytes.size)
                    assertEquals(1.toByte(), payload.bytes[0])
                    out += payload.bytes.joinToString("") { "%02x".format(it) }
                    disposition
                },
                mayTell = { true },
                generation = { gen },
                storedByCore = { owner, new -> WhoopRepository.from(context).storedByCore(StreamBatch(), owner, new) },
                log = { outLines += it },
            )

            // Attempt 1: 60/60 submitted (END A) -> empty clock-refreshed END A (held) -> extra empty A -> full B + empty B (held).
            val told1 = mutableListOf<String>()
            val lines1 = mutableListOf<String>()
            val sync1 = makeSync(coveredStrap, gen = 1, out = told1, outLines = lines1)
            assertTrue(sync1.begin(DeviceFamily.WHOOP5, attemptId = 1L, generation = 1, mayTell = true))
            sync1.rangeAtStart = structuredRange(trimPage = 0L, readPage = 0L, writePage = 90L)
            runBlocking {
                (listOf(start49) + recordsA + listOf(endA1, endAEmptyRefreshed1, endAEmptyRefreshed2, start49) +
                    bodyB + listOf(endB1, endBEmpty)).forEach { frame ->
                    sync1.bind(frame, channel = NotifyChannel.W5_DATA_05)?.let { sync1.ingest(it) }
                }
            }
            sync1.linkEnded()
            assertEquals("Attempt 1 must emit ONLY [1]+A and zero held-block sends", listOf("01$hexA"), told1)
            assertEquals("firstHeldBecause must be frameMissed", "frameMissed", sync1.totals.firstHeldBecause)
            assertEquals("latest heldBecause must be earlierBlockHeld", "earlierBlockHeld", sync1.totals.heldBecause)
            assertTrue("Attempt 1 logs redacted adjacentEndDiag", lines1.any { it.startsWith("Frames: adjacentEnd ") })

            // Attempt 2 (fresh sync, NO fresh correlated range): B must remain withheld!
            val told2 = mutableListOf<String>()
            val lines2 = mutableListOf<String>()
            val sync2 = makeSync(coveredStrap, gen = 2, out = told2, outLines = lines2)
            assertTrue(sync2.begin(DeviceFamily.WHOOP5, attemptId = 2L, generation = 2, mayTell = true))
            runBlocking {
                (listOf(start49) + bodyB + listOf(endBRetry)).forEach { frame ->
                    sync2.bind(frame, channel = NotifyChannel.W5_DATA_05)?.let { sync2.ingest(it) }
                }
            }
            sync2.linkEnded()
            assertEquals("B must be withheld without fresh correlated range", emptyList<String>(), told2)
            assertEquals("frameMissed", sync2.totals.firstHeldBecause)

            // Attempt 3a (fresh correlated range, failing raw archive): B withheld & candidate hold preserved in SQLite!
            val told3a = mutableListOf<String>()
            val lines3a = mutableListOf<String>()
            val failingSink = RawChunkArchiveSink { _, _ -> RawArchiveResult.Failed("disk-full") }
            val sync3a = makeSync(coveredStrap, gen = 3, out = told3a, outLines = lines3a, rawSink = failingSink)
            assertTrue(sync3a.begin(DeviceFamily.WHOOP5, attemptId = 3L, generation = 3, mayTell = true))
            sync3a.rangeAtStart = structuredRange(trimPage = trimA, readPage = trimB, writePage = trimA + 90L)
            runBlocking {
                (listOf(start49) + bodyB + listOf(endBRetry)).forEach { frame ->
                    sync3a.bind(frame, channel = NotifyChannel.W5_DATA_05)?.let { sync3a.ingest(it) }
                }
            }
            sync3a.linkEnded()
            assertEquals("B must be withheld on raw archive failure", emptyList<String>(), told3a)
            assertEquals("rawNotStored", sync3a.totals.firstHeldBecause)

            // Attempt 3b (fresh correlated range, mismatched raw receipt digest): B withheld & candidate hold preserved!
            val told3b = mutableListOf<String>()
            val lines3b = mutableListOf<String>()
            val badDigestSink = RawChunkArchiveSink { meta, frames ->
                RawArchiveResult.Durable(
                    RawArchiveReceipt(
                        batchId = meta.batchId,
                        sha256 = "0".repeat(64),
                        frames = frames.size,
                        bytes = frames.sumOf { it.size },
                    ),
                )
            }
            val sync3b = makeSync(coveredStrap, gen = 4, out = told3b, outLines = lines3b, rawSink = badDigestSink)
            assertTrue(sync3b.begin(DeviceFamily.WHOOP5, attemptId = 4L, generation = 4, mayTell = true))
            sync3b.rangeAtStart = structuredRange(trimPage = trimA, readPage = trimB, writePage = trimA + 90L)
            runBlocking {
                (listOf(start49) + bodyB + listOf(endBRetry)).forEach { frame ->
                    sync3b.bind(frame, channel = NotifyChannel.W5_DATA_05)?.let { sync3b.ingest(it) }
                }
            }
            sync3b.linkEnded()
            assertEquals("B must be withheld on mismatched raw receipt digest", emptyList<String>(), told3b)
            assertEquals("rawNotStored", sync3b.totals.firstHeldBecause)

            // Attempt 4 (fresh correlated range trimPage=A, readPage=B, healthy raw archive):
            // B clears covered candidate hold via JNI two-phase durability -> [1]+B, then C -> [1]+C + COMPLETE!
            val told4 = mutableListOf<String>()
            val lines4 = mutableListOf<String>()
            val sync4 = makeSync(coveredStrap, gen = 5, out = told4, outLines = lines4)
            assertTrue(sync4.begin(DeviceFamily.WHOOP5, attemptId = 5L, generation = 5, mayTell = true))
            sync4.rangeAtStart = structuredRange(trimPage = trimA, readPage = trimB, writePage = trimA + 90L)
            var completed4: HistorySync.Completion? = null
            runBlocking {
                (listOf(start49) + bodyB + listOf(endBRetry, start49) + recordsC + listOf(endC, complete49)).forEach { frame ->
                    sync4.bind(frame, channel = NotifyChannel.W5_DATA_05)?.let { ingress ->
                        sync4.ingest(ingress)?.let { completed4 = it }
                    }
                }
            }
            sync4.linkEnded()
            assertEquals("Attempt 4 must emit precisely [1]+B then [1]+C (no second A)", listOf("01$hexB", "01$hexC"), told4)
            assertNull("Attempt 4 must finish with zero holds", sync4.totals.firstHeldBecause)
            assertNull(sync4.totals.heldBecause)
            assertNotNull("Attempt 4 must complete cleanly", completed4)
            assertFalse("Attempt 4 must not hold back", sync4.totals.holdsBack)

            // Verify zero duplicate HR/RR rows in persisted SQLite across retries!
            val hrRowsB = runBlocking {
                StoreWhoopDao().rawHrSamples(coveredStrap, blockBBase - 5L, blockBBase + 650L, 1_000)
            }
            assertEquals("60 unique HR rows for Block B with zero duplicates", 60, hrRowsB.size)
            assertEquals(60, hrRowsB.map { it.ts }.distinct().size)

            // 2. Negative control: missing prior host ACK submission proof (TRANSPORT_DECLINED on A) -> B stays withheld!
            val declinedStrap = "one-writer-mg-declined-${System.nanoTime()}"
            bindIsolatedStrap(declinedStrap)
            val declTold1 = mutableListOf<String>()
            val declLines1 = mutableListOf<String>()
            val declSync1 = makeSync(
                declinedStrap, gen = 1, out = declTold1, outLines = declLines1,
                disposition = AckDisposition.TRANSPORT_DECLINED,
            )
            assertTrue(declSync1.begin(DeviceFamily.WHOOP5, attemptId = 10L, generation = 1, mayTell = true))
            declSync1.rangeAtStart = structuredRange(trimPage = 0L, readPage = 0L, writePage = 90L)
            runBlocking {
                (listOf(start49) + recordsA + listOf(endA1, endAEmptyRefreshed1)).forEach { frame ->
                    declSync1.bind(frame, channel = NotifyChannel.W5_DATA_05)?.let { declSync1.ingest(it) }
                }
            }
            declSync1.linkEnded()
            assertEquals("declined Attempt 1 still attempted tell for A once", listOf("01$hexA"), declTold1)
            assertEquals("frameMissed", declSync1.totals.firstHeldBecause)

            val declTold2 = mutableListOf<String>()
            val declLines2 = mutableListOf<String>()
            val declSync2 = makeSync(declinedStrap, gen = 2, out = declTold2, outLines = declLines2)
            assertTrue(declSync2.begin(DeviceFamily.WHOOP5, attemptId = 11L, generation = 2, mayTell = true))
            declSync2.rangeAtStart = structuredRange(trimPage = trimA, readPage = trimB, writePage = trimA + 90L)
            runBlocking {
                (listOf(start49) + bodyB + listOf(endBRetry)).forEach { frame ->
                    declSync2.bind(frame, channel = NotifyChannel.W5_DATA_05)?.let { declSync2.ingest(it) }
                }
            }
            declSync2.linkEnded()
            assertEquals("B must remain withheld when prior A was TRANSPORT_DECLINED (no submission proof)", emptyList<String>(), declTold2)
            assertEquals("frameMissed", declSync2.totals.firstHeldBecause)

            // 3. Blocker 2 JNI negative control: Attempt 1 WITHOUT fresh correlated range -> B stays withheld!
            val noPriorRangeStrap = "one-writer-mg-no-prior-range-${System.nanoTime()}"
            bindIsolatedStrap(noPriorRangeStrap)
            val nrTold1 = mutableListOf<String>()
            val nrLines1 = mutableListOf<String>()
            val nrSync1 = makeSync(noPriorRangeStrap, gen = 1, out = nrTold1, outLines = nrLines1)
            assertTrue(nrSync1.begin(DeviceFamily.WHOOP5, attemptId = 20L, generation = 1, mayTell = true))
            // Deliberately omit nrSync1.rangeAtStart in Attempt 1.
            runBlocking {
                (listOf(start49) + recordsA + listOf(endA1, endAEmptyRefreshed1)).forEach { frame ->
                    nrSync1.bind(frame, channel = NotifyChannel.W5_DATA_05)?.let { nrSync1.ingest(it) }
                }
            }
            nrSync1.linkEnded()
            assertEquals("Attempt 1 without priorRange still ACKs A once", listOf("01$hexA"), nrTold1)
            assertEquals("frameMissed", nrSync1.totals.firstHeldBecause)

            val nrTold2 = mutableListOf<String>()
            val nrLines2 = mutableListOf<String>()
            val nrSync2 = makeSync(noPriorRangeStrap, gen = 2, out = nrTold2, outLines = nrLines2)
            assertTrue(nrSync2.begin(DeviceFamily.WHOOP5, attemptId = 21L, generation = 2, mayTell = true))
            nrSync2.rangeAtStart = structuredRange(trimPage = trimA, readPage = trimB, writePage = trimA + 90L)
            runBlocking {
                (listOf(start49) + bodyB + listOf(endBRetry)).forEach { frame ->
                    nrSync2.bind(frame, channel = NotifyChannel.W5_DATA_05)?.let { nrSync2.ingest(it) }
                }
            }
            nrSync2.linkEnded()
            assertEquals("B must remain withheld when Attempt 1 lacked a correlated GET_DATA_RANGE (Blocker 2)", emptyList<String>(), nrTold2)
            assertEquals("frameMissed", nrSync2.totals.firstHeldBecause)

            // 4. Blocker 4 JNI negative control: Kotlin frameLost() between A and empty END propagates strapSyncNoteLoss -> B stays withheld!
            val noteLossStrap = "one-writer-mg-noteloss-${System.nanoTime()}"
            bindIsolatedStrap(noteLossStrap)
            val nlTold1 = mutableListOf<String>()
            val nlLines1 = mutableListOf<String>()
            val nlSync1 = makeSync(noteLossStrap, gen = 1, out = nlTold1, outLines = nlLines1)
            assertTrue(nlSync1.begin(DeviceFamily.WHOOP5, attemptId = 30L, generation = 1, mayTell = true))
            nlSync1.rangeAtStart = structuredRange(trimPage = 0L, readPage = 0L, writePage = 90L)
            runBlocking {
                (listOf(start49) + recordsA + listOf(endA1)).forEach { frame ->
                    nlSync1.bind(frame, channel = NotifyChannel.W5_DATA_05)?.let { nlSync1.ingest(it) }
                }
                // Inject Kotlin handoff/ATT loss BEFORE the clock-refreshed empty END arrives.
                nlSync1.frameLost()
                nlSync1.bind(endAEmptyRefreshed1, channel = NotifyChannel.W5_DATA_05)?.let { nlSync1.ingest(it) }
            }
            nlSync1.linkEnded()
            assertEquals("Attempt 1 emitted A before frameLost", listOf("01$hexA"), nlTold1)
            assertEquals("frameMissed", nlSync1.totals.firstHeldBecause)

            val nlTold2 = mutableListOf<String>()
            val nlLines2 = mutableListOf<String>()
            val nlSync2 = makeSync(noteLossStrap, gen = 2, out = nlTold2, outLines = nlLines2)
            assertTrue(nlSync2.begin(DeviceFamily.WHOOP5, attemptId = 31L, generation = 2, mayTell = true))
            nlSync2.rangeAtStart = structuredRange(trimPage = trimA, readPage = trimB, writePage = trimA + 90L)
            runBlocking {
                (listOf(start49) + bodyB + listOf(endBRetry)).forEach { frame ->
                    nlSync2.bind(frame, channel = NotifyChannel.W5_DATA_05)?.let { nlSync2.ingest(it) }
                }
            }
            nlSync2.linkEnded()
            assertEquals("B must remain withheld when frameLost propagated strapSyncNoteLoss before empty END (Blocker 4)", emptyList<String>(), nlTold2)
            assertEquals("frameMissed", nlSync2.totals.firstHeldBecause)

            // 5. Blocker 6 JNI negative + positive control: ordinary 59/60 hold requires BOTH raw durability AND mayTell before clearing!
            val ordinaryHoldStrap = "one-writer-mg-ordhold-${System.nanoTime()}"
            bindIsolatedStrap(ordinaryHoldStrap)
            val ordTold1 = mutableListOf<String>()
            val ordLines1 = mutableListOf<String>()
            val ordSync1 = makeSync(ordinaryHoldStrap, gen = 1, out = ordTold1, outLines = ordLines1)
            assertTrue(ordSync1.begin(DeviceFamily.WHOOP5, attemptId = 40L, generation = 1, mayTell = true))
            runBlocking {
                (listOf(start49) + recordsA.subList(0, 59) + listOf(endA1)).forEach { frame ->
                    ordSync1.bind(frame, channel = NotifyChannel.W5_DATA_05)?.let { ordSync1.ingest(it) }
                }
            }
            ordSync1.linkEnded()
            assertEquals("short 59/60 block must hold", emptyList<String>(), ordTold1)
            assertEquals("frameMissed", ordSync1.totals.firstHeldBecause)

            // Attempt 2a: exact 60/60 replay with failing raw archive -> 0 ACKs, hold preserved in SQLite!
            val ordTold2a = mutableListOf<String>()
            val ordLines2a = mutableListOf<String>()
            val ordSync2a = makeSync(ordinaryHoldStrap, gen = 2, out = ordTold2a, outLines = ordLines2a, rawSink = failingSink)
            assertTrue(ordSync2a.begin(DeviceFamily.WHOOP5, attemptId = 41L, generation = 2, mayTell = true))
            runBlocking {
                (listOf(start49) + recordsA + listOf(endAEmptyRefreshed1)).forEach { frame ->
                    ordSync2a.bind(frame, channel = NotifyChannel.W5_DATA_05)?.let { ordSync2a.ingest(it) }
                }
            }
            ordSync2a.linkEnded()
            assertEquals("exact replay with failing raw archive must emit 0 ACKs", emptyList<String>(), ordTold2a)
            assertEquals("rawNotStored", ordSync2a.totals.firstHeldBecause)

            // Attempt 2b: exact 60/60 replay in peek mode (mayTell=false) -> 0 ACKs, hold preserved in SQLite!
            val ordTold2b = mutableListOf<String>()
            val ordLines2b = mutableListOf<String>()
            val ordSync2b = HistorySync(
                deviceId = ordinaryHoldStrap,
                core = { HistoryCore.Native },
                ledger = { ledger },
                rawCopy = RawOutboxChunkArchive(InMemoryRawOutbox()),
                tell = { block ->
                    val payload = com.noop.ble.offload.HistoryAck23.positive(block)
                    ordTold2b += payload.bytes.joinToString("") { "%02x".format(it) }
                    AckDisposition.SENT
                },
                mayTell = { false },
                generation = { 3 },
                storedByCore = { owner, new -> WhoopRepository.from(context).storedByCore(StreamBatch(), owner, new) },
                log = { ordLines2b += it },
            )
            assertTrue(ordSync2b.begin(DeviceFamily.WHOOP5, attemptId = 42L, generation = 3, mayTell = false))
            runBlocking {
                (listOf(start49) + recordsA + listOf(endAEmptyRefreshed1)).forEach { frame ->
                    ordSync2b.bind(frame, channel = NotifyChannel.W5_DATA_05)?.let { ordSync2b.ingest(it) }
                }
            }
            ordSync2b.linkEnded()
            assertEquals("exact replay in peek mode must emit 0 ACKs", emptyList<String>(), ordTold2b)

            // Verify hold STILL blocks a disjoint block B (proving neither Attempt 2a nor Attempt 2b cleared the hold!).
            val ordTold2c = mutableListOf<String>()
            val ordLines2c = mutableListOf<String>()
            val ordSync2c = makeSync(ordinaryHoldStrap, gen = 4, out = ordTold2c, outLines = ordLines2c)
            assertTrue(ordSync2c.begin(DeviceFamily.WHOOP5, attemptId = 43L, generation = 4, mayTell = true))
            runBlocking {
                (listOf(start49) + bodyB + listOf(endBRetry)).forEach { frame ->
                    ordSync2c.bind(frame, channel = NotifyChannel.W5_DATA_05)?.let { ordSync2c.ingest(it) }
                }
            }
            ordSync2c.linkEnded()
            assertEquals("disjoint B must still be held after raw-failed & peek replays (Blocker 6)", emptyList<String>(), ordTold2c)
            assertEquals("frameMissed", ordSync2c.totals.firstHeldBecause)

            // Attempt 3: exact 60/60 replay with healthy raw archive + mayTell=true -> clears hold & emits [1]+A!
            val ordTold3 = mutableListOf<String>()
            val ordLines3 = mutableListOf<String>()
            val ordSync3 = makeSync(ordinaryHoldStrap, gen = 5, out = ordTold3, outLines = ordLines3)
            assertTrue(ordSync3.begin(DeviceFamily.WHOOP5, attemptId = 44L, generation = 5, mayTell = true))
            runBlocking {
                (listOf(start49) + recordsA + listOf(endAEmptyRefreshed1)).forEach { frame ->
                    ordSync3.bind(frame, channel = NotifyChannel.W5_DATA_05)?.let { ordSync3.ingest(it) }
                }
            }
            ordSync3.linkEnded()
            assertEquals("exact 60/60 replay clears hold once raw + mayTell succeed", listOf("01$hexA"), ordTold3)
            assertNull("no hold left after verified exact replay", ordSync3.totals.firstHeldBecause)
        } finally {
            StrapNativeSession.followActive(previousStrap)
            for (attempt in 0 until 100) {
                if (StrapNativeSession.withFrameWriter { it?.id } == previousStrap) break
                Thread.sleep(50)
            }
        }
    }

    /**
     * Build 12 V4 end-to-end JNI regression against packaged `libgoose_core.so`:
     * Seeds an ordinary legacy Build-11-style `60/0` persisted hold (no Attempt-1 `priorRange`,
     * no covered-candidate marker) alongside persisted HR rows and `strap_trim`, proves:
     * 1. `StrapNativeSession.hasPersistedHold(legacyStrap)` is `true` and clean `62/62` `B` at `+4` is blocked (`0` ACKs).
     * 2. `StrapNativeSession.clearPersistedHold(legacyStrap)` returns `false` while a sync handle is open.
     * 3. Once sync ends, `StrapNativeSession.clearPersistedHold(legacyStrap)` returns `true`, `hasPersistedHold` becomes `false`,
     *    a second call returns `false`, and all previously stored HR rows stay 100% untouched.
     * 4. A fresh sync then drains clean `62/62` `B` at `+4` and emits `[1]+B` cleanly.
     */
    @Test
    fun manualClearPersistedHoldUnsticksLegacyBuild11HoldThroughJni() {
        val previousStrap = strap
        val legacyStrap = "one-writer-mg-legacy-clear-${System.nanoTime()}"
        StrapNativeSession.followActive(legacyStrap)
        for (attempt in 0 until 100) {
            if (StrapNativeSession.withFrameWriter { it?.id } == legacyStrap) break
            Thread.sleep(50)
        }
        assertEquals("isolated legacy strap must become active writer", legacyStrap, StrapNativeSession.withFrameWriter { it?.id })

        try {
            val baseUnix = now - 14_000L
            val trimA = 14L
            val wordA = byteArrayOf(0x11, 0x22, 0x33, 0x44)
            val hexA = (le32(trimA) + wordA).joinToString("") { "%02x".format(it) }
            val trimB = 18L
            val wordB = byteArrayOf(0x55, 0x66, 0x77, 0x78)
            val hexB = (le32(trimB) + wordB).joinToString("") { "%02x".format(it) }

            val start49 = meta(kind = 1, trim = 0L)
            val complete49 = meta(kind = 3, trim = 0L)
            val recordsA = (0 until 60).map { i -> record(baseUnix + i * 10L) }
            val endA1 = paddedEnd36(endUnix = now - 120L, declared = 60L, trim = trimA, secondWord = wordA, subsec = 0x0100, seq = 1)
            val endAEmptyRefreshed = paddedEnd36(endUnix = now - 118L, declared = 60L, trim = trimA, secondWord = wordA, subsec = 0x0100, seq = 2)

            val blockBBase = baseUnix + 1_000L
            val recordsB = (0 until 60).map { i -> record(blockBBase + i * 10L) }
            val ev29 = eventFrame(kind = 29, unix = blockBBase + 250L, seq = 30)
            val ev110 = eventFrame(kind = 110, unix = blockBBase + 260L, seq = 31)
            val bodyB = recordsB.subList(0, 30) + listOf(ev29, ev110) + recordsB.subList(30, 60)
            val endB = paddedEnd36(endUnix = now - 20L, declared = 62L, trim = trimB, secondWord = wordB, subsec = 0x0200, seq = 3)

            val ledger = InMemoryHistoryOffloadLedger()
            fun makeSync(gen: Int, out: MutableList<String>) = HistorySync(
                deviceId = legacyStrap,
                core = { HistoryCore.Native },
                ledger = { ledger },
                rawCopy = RawOutboxChunkArchive(InMemoryRawOutbox()),
                tell = { block ->
                    val payload = com.noop.ble.offload.HistoryAck23.positive(block)
                    out += payload.bytes.joinToString("") { "%02x".format(it) }
                    AckDisposition.SENT
                },
                mayTell = { true },
                generation = { gen },
                storedByCore = { owner, new -> WhoopRepository.from(context).storedByCore(StreamBatch(), owner, new) },
            )

            // 1. Seed persisted HR rows (Block A 60/60) + legacy ordinary 60/0 hold (no Attempt-1 rangeAtStart).
            val told1 = mutableListOf<String>()
            val sync1 = makeSync(gen = 1, out = told1)
            assertTrue(sync1.begin(DeviceFamily.WHOOP5, attemptId = 1L, generation = 1, mayTell = true))
            runBlocking {
                (listOf(start49) + recordsA + listOf(endA1, endAEmptyRefreshed)).forEach { frame ->
                    sync1.bind(frame, channel = NotifyChannel.W5_DATA_05)?.let { sync1.ingest(it) }
                }
            }
            sync1.linkEnded()
            assertEquals("Block A committed once", listOf("01$hexA"), told1)
            assertEquals("frameMissed", sync1.totals.firstHeldBecause)
            assertTrue("legacy ordinary hold must report hasPersistedHold == true", StrapNativeSession.hasPersistedHold(legacyStrap))
            val hrBeforeClear = runBlocking {
                StoreWhoopDao().rawHrSamples(legacyStrap, baseUnix - 5L, baseUnix + 650L, 1_000)
            }
            assertEquals("60 persisted HR rows exist before clear", 60, hrBeforeClear.size)

            // 2. Clean 62/62 Block B is blocked, and clearPersistedHold refuses while sync handle is open!
            val told2 = mutableListOf<String>()
            val sync2 = makeSync(gen = 2, out = told2)
            assertTrue(sync2.begin(DeviceFamily.WHOOP5, attemptId = 2L, generation = 2, mayTell = true))
            runBlocking {
                (listOf(start49) + bodyB + listOf(endB)).forEach { frame ->
                    sync2.bind(frame, channel = NotifyChannel.W5_DATA_05)?.let { sync2.ingest(it) }
                }
            }
            assertEquals("clean B must be blocked by legacy hold", emptyList<String>(), told2)
            assertEquals("frameMissed", sync2.totals.firstHeldBecause)
            assertFalse(
                "strapClearPersistedHold MUST return false while sync handle is open",
                StrapNativeSession.clearPersistedHold(legacyStrap),
            )
            assertTrue("hold must stay active after refused mid-sync clear", StrapNativeSession.hasPersistedHold(legacyStrap))
            sync2.linkEnded()

            // 3. After sync ends, explicit clearPersistedHold succeeds once, leaves stored HR rows intact, and second call returns false.
            assertTrue("strapClearPersistedHold must return true when idle", StrapNativeSession.clearPersistedHold(legacyStrap))
            assertFalse("hasPersistedHold must be false after clear", StrapNativeSession.hasPersistedHold(legacyStrap))
            assertFalse("second clearPersistedHold must return false", StrapNativeSession.clearPersistedHold(legacyStrap))
            val hrAfterClear = runBlocking {
                StoreWhoopDao().rawHrSamples(legacyStrap, baseUnix - 5L, baseUnix + 650L, 1_000)
            }
            assertEquals("all 60 previously stored HR rows must stay untouched", 60, hrAfterClear.size)

            // 4. Fresh sync drains clean 62/62 Block B at +4 and emits [1]+B cleanly!
            val told3 = mutableListOf<String>()
            val sync3 = makeSync(gen = 3, out = told3)
            assertTrue(sync3.begin(DeviceFamily.WHOOP5, attemptId = 3L, generation = 3, mayTell = true))
            var completed3: HistorySync.Completion? = null
            runBlocking {
                (listOf(start49) + bodyB + listOf(endB, complete49)).forEach { frame ->
                    sync3.bind(frame, channel = NotifyChannel.W5_DATA_05)?.let { ingress ->
                        sync3.ingest(ingress)?.let { completed3 = it }
                    }
                }
            }
            sync3.linkEnded()
            assertEquals("Block B drains cleanly and emits [1]+B after manual clear", listOf("01$hexB"), told3)
            assertNull("no hold on recovered sync", sync3.totals.firstHeldBecause)
            assertNotNull("HISTORY_COMPLETE settles cleanly", completed3)
            val hrBlockB = runBlocking {
                StoreWhoopDao().rawHrSamples(legacyStrap, blockBBase - 5L, blockBBase + 650L, 1_000)
            }
            assertEquals("60 unique HR rows for Block B with zero duplicates", 60, hrBlockB.size)
        } finally {
            StrapNativeSession.followActive(previousStrap)
            for (attempt in 0 until 100) {
                if (StrapNativeSession.withFrameWriter { it?.id } == previousStrap) break
                Thread.sleep(50)
            }
        }
    }

    private fun blockIsStoredOnce(mode: String, from: Long, ackOn: Boolean, token: ByteArray = byteArrayOf(1, 2, 3, 4)) {
        val seconds = listOf(from, from + 10, from + 20)
        val block = listOf(meta(1, 0)) + seconds.map { record(it) } + listOf(meta(2, from, token), meta(3, 0))
        val beats = seconds.flatMap { listOf(it - 1 to 602, it to 613) }
        // The strap hands over the same oldest block at every sync while nothing is told to it.
        repeat(2) {
            val (told, lines) = sync(block, ackOn)
            assertEquals("$mode: each beat once, at its own second", beats, storedBeats(from))
            assertEquals("$mode: each heart rate once", seconds.map { it to 102 }, rates(from))
            assertEquals("$mode: the strap is told with the eight bytes or not at all", if (ackOn && token.size == 4) 1 else 0, told.size)
            assertEquals("$mode: one line for the block, in $lines", 1, lines.count { it.startsWith("Backfill: block 1 ") })
        }
    }

    private fun storedBeats(from: Long) = runBlocking {
        StoreWhoopDao().rawRrIntervals(strap, from - 5, from + 25, 1000)
            .sortedWith(compareBy({ it.ts }, { it.rrMs })).map { it.ts to it.rrMs }
    }

    private fun rates(from: Long) = runBlocking {
        StoreWhoopDao().rawHrSamples(strap, from - 5, from + 25, 1000).map { it.ts to it.bpm }
    }

    /** One sync of [frames], as the app does it. */
    private fun sync(frames: List<ByteArray>, ackOn: Boolean): Pair<List<String>, List<String>> {
        val told = mutableListOf<String>()
        val lines = mutableListOf<String>()
        val sync = HistorySync(
            deviceId = strap, core = { HistoryCore.Native }, ledger = { InMemoryHistoryOffloadLedger() },
            rawCopy = RawOutboxChunkArchive(InMemoryRawOutbox()),
            tell = { block -> told += block.endData.joinToString("") { "%02x".format(it) }; AckDisposition.SENT },
            mayTell = { ackOn }, generation = { 1 },
            storedByCore = { owner, new -> WhoopRepository.from(context).storedByCore(StreamBatch(), owner, new) },
            log = { lines += it },
        )
        assertTrue(sync.begin(DeviceFamily.WHOOP5, attemptId = 1L, generation = 1, mayTell = ackOn))
        runBlocking { frames.forEach { frame -> sync.bind(frame)?.let { sync.ingest(it) } } }
        sync.linkEnded()
        return told to lines
    }

    /** A captured MG record: heart rate 102, beats of 602 and 613 ms. Its time is replaced, and its checksum with it. */
    private fun record(unix: Long): ByteArray {
        val frame = RECORD.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        le32(unix).copyInto(frame, 15)
        le32(Crc.crc32(frame, 8, frame.size - 4)).copyInto(frame, frame.size - 4)
        return frame
    }

    private fun meta(kind: Int, trim: Long, token: ByteArray = byteArrayOf(1, 2, 3, 4), packetType: Int = 49): ByteArray {
        val inner = byteArrayOf(packetType.toByte(), 0, kind.toByte()) + le32(now) + ByteArray(6) + le32(trim) + token
        return sealWhoop5(inner)
    }

    private fun paddedEnd36(
        endUnix: Long,
        declared: Long,
        trim: Long,
        secondWord: ByteArray,
        packetType: Int = 49,
        subsec: Int = 0,
        seq: Int = 0,
    ): ByteArray {
        val subsecBytes = byteArrayOf((subsec and 0xFF).toByte(), ((subsec ushr 8) and 0xFF).toByte())
        val inner = byteArrayOf(packetType.toByte(), (seq and 0xFF).toByte(), 2) +
            le32(endUnix) + subsecBytes + le32(declared) + le32(trim) + secondWord + ByteArray(3)
        return sealWhoop5(inner)
    }

    private fun consoleCompanion(index: Int, unix: Long): ByteArray {
        val inner = ByteArray(24)
        inner[0] = 50
        inner[1] = (index and 0xFF).toByte()
        inner[2] = 2
        le32(unix).copyInto(inner, 4)
        inner[13] = (0x41 + (index % 26)).toByte()
        inner[14] = (index and 0xFF).toByte()
        return sealWhoop5(inner)
    }

    private fun eventFrame(kind: Int, unix: Long, seq: Int): ByteArray {
        val inner = ByteArray(14)
        inner[0] = 48
        inner[1] = (seq and 0xFF).toByte()
        inner[2] = (kind and 0xFF).toByte()
        le32(unix).copyInto(inner, 4)
        inner[8] = (seq and 0xFF).toByte()
        return sealWhoop5(inner)
    }

    private fun imu52Frame(unix: Long): ByteArray {
        val inner = ByteArray(1232)
        inner[0] = 52
        le32(unix).copyInto(inner, 7)
        inner[16] = 100
        inner[622] = 100
        return sealWhoop5(inner)
    }

    private fun puffinWrapperFrame(type: Int, routing: Int, seq: Int, unix: Long): ByteArray {
        val inner = ByteArray(16)
        inner[0] = type.toByte()
        inner[1] = (seq and 0xFF).toByte()
        inner[2] = 0x2A
        le32(unix).copyInto(inner, 4)
        return sealWhoop5(inner, routing = routing)
    }

    private fun sealWhoop5(inner: ByteArray, routing: Int = 0x0100): ByteArray {
        val length = inner.size + 4
        val head = byteArrayOf(
            0xAA.toByte(),
            1,
            length.toByte(),
            (length ushr 8).toByte(),
            (routing and 0xFF).toByte(),
            ((routing ushr 8) and 0xFF).toByte(),
        )
        val check = Crc.crc16Modbus(head)
        return head + byteArrayOf(check.toByte(), (check ushr 8).toByte()) + inner + le32(Crc.crc32(inner))
    }

    private fun le32(value: Long): ByteArray = ByteArray(4) { (value ushr (it * 8)).toByte() }

    private companion object {
        const val RECORD =
            "aa01740001003fb12f1280733d8401b69f266a66460066025a0265020000000000007b0a8d656463ff0012163cf6a439bf2924fd3ed763fe3e3200aa000000000000000000f7000901f10b0007010c020c00000000000000000000000000000000000000000000000100656f1e1e0000009d61a7c00000003e862817"
    }
}
