package com.noop.ble

import android.app.Application
import com.noop.ble.offload.AckDisposition
import com.noop.ble.offload.HistoryOffloadLedger
import com.noop.ble.offload.InMemoryHistoryOffloadLedger
import com.noop.ble.offload.InMemoryRawChunkArchive
import com.noop.ble.offload.NotifyChannel
import com.noop.ble.offload.OffloadAttempt
import com.noop.ble.offload.OffloadMode
import com.noop.ble.offload.RawArchiveResult
import com.noop.ble.offload.RawChunkArchiveSink
import com.noop.core.StrapBlockAnswer
import com.noop.data.InsertCounts
import com.noop.protocol.Crc
import com.noop.protocol.DeviceFamily
import com.noop.protocol.Framing
import com.noop.protocol.MetadataType
import com.noop.protocol.toHexLower
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * What Kotlin has to keep to in a sync. The strap is told with the bytes of the core's answer or not at all, and what goes wrong beside
 * the core holds nothing back, but for a frame that nobody has.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class HistorySyncTest {
    private val core = HistoryCoreStandIn()
    private val rawCopy = InMemoryRawChunkArchive()
    private val inMemory = InMemoryHistoryOffloadLedger()
    private var ledger: HistoryOffloadLedger = inMemory
    private val told = mutableListOf<String>()
    private val lines = mutableListOf<String>()
    private var disposition = AckDisposition.SENT
    private var mayTell = true
    private var generation = 1
    private val seconds = mutableListOf<Pair<Long, Boolean>>()
    private val notes = mutableListOf<String>()

    private val sync = HistorySync(
        deviceId = "strap",
        core = { core },
        ledger = { ledger },
        rawCopy = rawCopy,
        tell = { block -> told += block.endData.toHexLower(); disposition },
        mayTell = { mayTell },
        generation = { generation },
        storedByCore = { _, new -> InsertCounts(hr = new["hr"] ?: 0, gravity = new["gravity"] ?: 0) },
        recordSeen = { sec, raw -> seconds += sec to raw },
        noted = { notes += it },
        log = { lines += it },
        wallClockMs = { 1_760_001_000_000L },
    )

    private fun begin(mayTell: Boolean = true): Boolean {
        val id = inMemory.startAttempt(OffloadAttempt(deviceKey = "strap", sessionSeq = generation, trigger = "manual", family = "whoop5",
            mode = if (mayTell) OffloadMode.ACK else OffloadMode.PEEK, startedAtMs = 0L))
        return sync.begin(DeviceFamily.WHOOP5, attemptId = id, generation = generation, mayTell = mayTell)
    }

    private fun give(vararg frames: ByteArray): HistorySync.Completion? = runBlocking {
        frames.map { frame -> sync.bind(frame)?.let { sync.ingest(it) } }.lastOrNull()
    }

    private fun record(second: Long) = SyntheticStrapHistory.buildR18HistoricalRecord(second, 1_760_000_000L + second, 62)
    private fun token(trim: Long) = SyntheticStrapHistory.buildNonDerivableToken(trim)
    private fun metadata(type: MetadataType, token: ByteArray = ByteArray(8)) =
        SyntheticStrapHistory.buildMetadataFrame(type, 1, 1_760_000_100L, token)
    private fun end(trim: Long, says: Int = 0): ByteArray {
        val frame = metadata(MetadataType.HISTORY_END, token(trim))
        if (says != 0) {
            for (i in 0..3) frame[17 + i] = ((says ushr (8 * i)) and 0xFF).toByte()
            val crc = Crc.crc32(frame, 8, frame.size - 4)
            for (i in 0..3) frame[frame.size - 4 + i] = ((crc ushr (8 * i)) and 0xFFL).toByte()
        }
        return frame
    }
    private fun hex(vararg trims: Long) = trims.map { token(it).toHexLower() }

    private fun highRate(second: Long) = SyntheticStrap.sealInner(ByteArray(1_232).apply {
        this[0] = 47; this[1] = 21; this[2] = 0x80.toByte()
        for (at in 0..3) { this[3 + at] = (second ushr (8 * at)).toByte(); this[7 + at] = ((1_760_000_000L + second) ushr (8 * at)).toByte() }
        this[16] = 100; this[622] = 100
    })

    @Test
    fun theStrapIsToldWithTheBytesOfTheAnswer() {
        assertTrue(begin())
        give(metadata(MetadataType.HISTORY_START), record(1), record(2), end(10), record(3), end(11))
        assertEquals(hex(10, 11), told)
        assertEquals(2, sync.totals.blocks)
        assertEquals(2, sync.totals.told)
        assertEquals(3, sync.totals.records)
        assertEquals(6, sync.totals.rows)
        assertEquals(token(11).toHexLower(), told.last())
        assertNotNull(sync.lastToldTrim)
        assertEquals(6, core.frames.size)
        assertEquals(listOf(1L, 2L, 3L).map { 1_760_000_000L + it to false }, seconds)
    }

    @Test
    fun withoutTheUsersYesTheStrapIsNotTold() {
        assertTrue(begin(mayTell = false))
        give(record(1), end(10))
        assertTrue(begin())
        mayTell = false
        give(record(2), end(11))
        assertEquals(emptyList<String>(), told)
        assertEquals("the rows are stored all the same", 2, sync.totals.rows)
        assertNull(sync.lastToldTrim)
    }

    /** An END stands for every block before it on the ring, so nothing behind a held block is told in that sync. */
    @Test
    fun aBlockThatTheCoreHoldsIsNotTold() {
        core.holds += listOf("frameMissed", "earlierBlockHeld")
        assertTrue(begin())
        give(record(1), end(10), record(2), end(11), record(3), end(12))
        assertEquals(emptyList<String>(), told)
        assertEquals("earlierBlockHeld", sync.totals.heldBecause)
        assertEquals("frameMissed", sync.totals.firstHeldBecause)
        assertFalse("nothing failed to be written", sync.totals.isStalled)
        assertEquals(listOf("frameMissed", "earlierBlockHeld", null), inMemory.latestAttempt()!!.chunkRows.map { it.withheldReason })
        assertTrue(begin())
        give(record(3), end(12))
        assertEquals("the next sync may tell an unheld block", hex(12), told)
    }

    /** Telling the strap frees the block, so only an intact END closes one. A broken one goes to the core with the other frames. */
    @Test
    fun aBrokenEndClosesNoBlock() {
        val whole = end(10)
        assertTrue(begin())
        give(record(1), whole.copyOf().also { it[6] = (it[6].toInt() xor 0xFF).toByte() }, whole + byteArrayOf(0), whole.copyOf(whole.size - 1))
        assertEquals(0, sync.totals.blocks)
        assertEquals(4, core.frames.size)
        assertEquals(emptyList<String>(), told)
    }

    @Test
    fun withoutAnAnswerNothingIsTold() {
        core.holds += StrapBlockAnswer.NO_ANSWER
        assertTrue(begin())
        give(record(1), end(10))
        assertEquals(emptyList<String>(), told)
        assertTrue(sync.totals.isStalled)
    }

    /** An END stands for every frame before it as well. */
    @Test
    fun afterAFrameThatNobodyHasNothingMoreIsToldInThatSync() {
        assertTrue(begin())
        give(record(1), end(10))
        sync.frameLost()
        give(record(2), end(11), record(3), end(12))
        assertEquals(hex(10), told)
        assertTrue(begin())
        give(record(2), end(11))
        assertEquals("the next sync brings it again", hex(10, 11), told)
    }

    /** The core keeps them, and says so by its answer. A day of them is 290 MB, so they are not in the raw copy too. */
    @Test
    fun aHighRateRecordGoesToTheCoreAndNotIntoTheRawCopy() {
        assertTrue(begin())
        give(metadata(MetadataType.HISTORY_START), record(1), highRate(2), end(10), highRate(3), end(11))
        assertEquals(hex(10, 11), told)
        assertEquals(6, core.frames.size)
        assertEquals("the block has all of them", listOf(2, 1), inMemory.latestAttempt()!!.chunkRows.map { it.frames })
        assertEquals("the copy has the other one", 1, sync.totals.framesInRawCopy)
        assertTrue("a recording that nobody asked for is seen by them", 1_760_000_002L to true in seconds)
        core.holds += "notArchived"
        give(highRate(4), end(12))
        assertEquals("the core could not write it, so the strap keeps it", hex(10, 11), told)
    }

    /** Diagnostic ledger write failure alone does not withhold ACK when raw and core writes succeed. */
    @Test
    fun aDiagnosticLedgerFailureAloneDoesNotWithholdAck() {
        ledger = object : HistoryOffloadLedger by inMemory {
            override fun appendChunk(chunk: com.noop.ble.offload.OffloadChunkRow): Boolean = throw java.io.IOException("disk full")
        }
        assertTrue(begin())
        give(record(1), end(10), record(2), end(11))
        assertEquals(hex(10, 11), told)
        assertEquals(2, sync.totals.framesInRawCopy)
        assertFalse(sync.totals.isStalled)
        assertEquals("said once", 1, lines.count { "record of this sync could not be written" in it })
    }

    /**
     * B1 (Gate 2 Blocker #2): Disk-full raw archive failure MUST withhold ACK (0 trims sent) and latch
     * holdback across repeated ENDs, later non-empty blocks, and later empty metadata-only ENDs.
     */
    @Test
    fun aDiskFullRawArchiveFailureWithholdsAckAndLatchesAcrossLaterAndRepeatedEnds() {
        rawCopy.failNext = "disk full"
        assertTrue(begin())
        give(record(1), end(10), end(10), record(2), end(11), end(12))
        assertEquals("zero trims sent after raw disk-full failure", emptyList<String>(), told)
        assertTrue(sync.totals.isStalled)
        assertEquals("rawNotStored", sync.totals.heldBecause)
        assertEquals("rawNotStored", inMemory.latestAttempt()!!.chunkRows.first().withheldReason)
        assertEquals(1, sync.totals.framesInRawCopy)

        // Fresh sync after disk recovers acknowledges cleanly once the raw receipt is durable.
        assertTrue(begin())
        give(record(1), end(10))
        assertEquals(hex(10), told)
    }

    /** Raw archive content conflict MUST invalidate the grant and latch holdback across repeats and later blocks. */
    @Test
    fun aRawArchiveContentConflictWithholdsAckAndLatches() {
        var conflictNext = true
        val conflictArchive = RawChunkArchiveSink { meta, frames ->
            if (conflictNext) {
                conflictNext = false
                RawArchiveResult.Failed("raw-archive-content-conflict")
            } else {
                rawCopy.archive(meta, frames)
            }
        }
        val conflictSync = HistorySync(
            deviceId = "strap",
            core = { core },
            ledger = { ledger },
            rawCopy = conflictArchive,
            tell = { block -> told += block.endData.toHexLower(); disposition },
            mayTell = { mayTell },
            generation = { generation },
            storedByCore = { _, new -> InsertCounts(hr = new["hr"] ?: 0, gravity = new["gravity"] ?: 0) },
            wallClockMs = { 1_760_001_000_000L },
        )
        val id = inMemory.startAttempt(OffloadAttempt(deviceKey = "strap", sessionSeq = generation, trigger = "manual",
            family = "whoop5", mode = OffloadMode.ACK, startedAtMs = 0L))
        assertTrue(conflictSync.begin(DeviceFamily.WHOOP5, attemptId = id, generation = generation, mayTell = true))
        runBlocking {
            listOf(record(1), end(10), end(10), record(2), end(11)).forEach { frame ->
                conflictSync.bind(frame)?.let { conflictSync.ingest(it) }
            }
        }
        assertEquals("zero trims sent on raw content conflict and subsequent blocks", emptyList<String>(), told)
        assertTrue(conflictSync.totals.isStalled)
        assertEquals("rawNotStored", conflictSync.totals.heldBecause)
    }

    /** Genuinely empty metadata-only blocks may advance ONLY while the chain is intact. */
    @Test
    fun anEmptyMetadataOnlyBlockAdvancesOnlyWhileChainIsIntact() {
        assertTrue(begin())
        give(end(10))
        assertEquals(hex(10), told)

        told.clear()
        rawCopy.failNext = "disk full"
        assertTrue(begin())
        give(record(1), end(11), end(12))
        assertEquals("empty END behind failed raw block must not advance trim", emptyList<String>(), told)
    }

    /** B1 (Gate 2 Blocker #1): Declared wire count mismatch (short or excess) withholds ACK until complete replay. */
    @Test
    fun aDeclaredWireCountMismatchHoldsShortAndExcessBlocksUntilCompleteReplay() {
        // Short count (1 frame received, 2 declared) holds on first block and repeated loss.
        assertTrue(begin())
        give(metadata(MetadataType.HISTORY_START), record(1), end(10, says = 2), record(2), end(11, says = 1))
        assertEquals("short first block holds itself and later blocks", emptyList<String>(), told)
        assertEquals("frameMissed", sync.totals.firstHeldBecause)
        assertEquals("earlierBlockHeld", sync.totals.heldBecause)

        assertTrue(begin())
        give(metadata(MetadataType.HISTORY_START), record(1), end(10, says = 2))
        assertEquals("repeated short block still emits zero trims", emptyList<String>(), told)

        // Excess frames (3 frames received, 2 declared) also holds with zero trims.
        assertTrue(begin())
        give(metadata(MetadataType.HISTORY_START), record(1), record(2), record(3), end(10, says = 2))
        assertEquals("excess frames must hold with zero trims", emptyList<String>(), told)

        // Verified complete replay (2 intact records matching says = 2) advances cleanly.
        assertTrue(begin())
        give(metadata(MetadataType.HISTORY_START), record(1), record(2), end(10, says = 2))
        assertEquals(hex(10), told)
    }

    @Test
    fun aSyncThatEndsWhileTheCoreStoresIsNotTold() {
        core.whileWaiting = { sync.linkEnded() }
        assertTrue(begin())
        give(record(1), end(10))
        assertEquals(emptyList<String>(), told)
        assertFalse(sync.isRunning)
        assertEquals("the core's sync is ended once", 1, core.ended.size)
        core.whileWaiting = { generation += 1 }
        assertTrue(begin())
        give(record(1), end(10))
        assertEquals(emptyList<String>(), told)
    }

    /** The strap did not hear the answer, so it is told again. That is no new block. */
    @Test
    fun anEndThatTheStrapRepeatsIsToldAgainAndCountedOnce() {
        assertTrue(begin())
        give(record(1), end(10), end(10), end(10))
        assertEquals(hex(10, 10, 10), told)
        assertEquals(1, sync.totals.blocks)
        assertEquals(1, sync.totals.told)
        assertEquals(1, inMemory.latestAttempt()!!.chunkRows.size)
        assertEquals(2, sync.endRepeats)
    }

    @Test
    fun aStrapThatIsNotToldAndRepeatsItsEndHasEndedTheLook() {
        assertTrue(begin(mayTell = false))
        give(record(1), end(10), end(10), end(10), end(10))
        assertFalse(sync.isRepeatingItsEnd)
        give(end(10))
        assertTrue(sync.isRepeatingItsEnd)
    }

    @Test
    fun whenTheStrapIsDoneTheSyncIsOverAndTheCoreSaysWhetherItIsWhole() {
        for (isWhole in listOf(true, false)) {
            core.holdsBack = !isWhole
            assertTrue(begin())
            val done = give(record(1), end(10), record(2), metadata(MetadataType.HISTORY_COMPLETE))
            assertEquals(1, done?.framesBehind)
            assertEquals(!isWhole, sync.totals.holdsBack)
            assertFalse(sync.isRunning)
            assertNull("a frame that comes later belongs to nobody", sync.bind(record(3)))
        }
    }

    /** An MG that is not told never says that it is done, so a sync that is cut off has to say it too. */
    @Test
    fun whatTheCoreSaysForThePageComesHoweverTheSyncEnds() {
        core.note = "12 older ones were deleted."
        assertTrue(begin())
        sync.timeoutFired()
        assertTrue(begin())
        give(metadata(MetadataType.HISTORY_COMPLETE))
        assertEquals(List(2) { "12 older ones were deleted." }, notes)
    }

    /** Then the core does not say it either that the strap is done. */
    @Test
    fun aCoreThatTakesNothingAnyMoreEndsWithTheStrapAndIsNotWhole() {
        assertTrue(begin())
        give(record(1))
        core.takesFrames = false
        assertNotNull(give(record(2), end(10), metadata(MetadataType.HISTORY_COMPLETE)))
        assertEquals(emptyList<String>(), told)
        assertTrue(sync.totals.isStalled)
        assertTrue(sync.totals.holdsBack)
    }

    @Test
    fun aSyncThatTheCoreDoesNotTakeIsNotBegun() {
        core.takesSyncs = false
        assertFalse(begin())
        assertFalse(sync.isRunning)
        assertNull(sync.bind(record(1)))
        core.takesSyncs = true
        val before = sync.selectedOwner()
        sync.deviceId = "another"
        assertFalse(sync.begin(DeviceFamily.WHOOP5, attemptId = 1L, generation = 1, mayTell = true, expected = before))
    }

    /** A frame carries its sync with it, also when it comes out of the queue after the next one began. */
    @Test
    fun aFrameOfTheSyncBeforeGoesNowhere() = runBlocking {
        assertTrue(begin())
        val late = checkNotNull(sync.bind(record(1)))
        assertTrue(begin())
        assertNull(sync.ingest(late))
        assertEquals(0, core.frames.size)
    }

    @Test
    fun anAcknowledgementThatDidNotGoOutIsNotCounted() {
        disposition = AckDisposition.TRANSPORT_DECLINED
        assertTrue(begin())
        give(record(1), end(10))
        assertEquals(0, sync.totals.told)
        assertNull(sync.lastToldTrim)
        assertEquals("transport_declined", inMemory.latestAttempt()!!.chunkRows.single().ackDisposition)
    }

    /**
     * R1 counterexamples across BOTH WHOOP 4 and WHOOP 5/MG through the real `tell` send callback and
     * durable raw copy archive:
     *  1. 4 intact historical records + 1 live type-48 event 1s newer (zero stray, zero corrupt) vs says = 5 -> 0 ACK.
     *  2. Repeated incomplete loss (4+1 twice) -> 0 ACK.
     *  3. Changed END (same trim token with changed says or unix, both while held and right after an accepted END) -> 0 ACK.
     *  4. Later clean END (different trim token + 5 disjoint clean records) while prior hold is active -> 0 ACK.
     *  5. Verified complete replay of all 5 historical records -> clears hold, persists raw copy, emits exact ACK.
     */
    @Test
    fun r1CounterexamplesHoldForBothWhoop4AndWhoop5UntilCompleteReplay() {
        fun putU32Le(dst: ByteArray, off: Int, v: Long) {
            for (i in 0..3) dst[off + i] = ((v ushr (8 * i)) and 0xFFL).toByte()
        }
        fun sealWhoop4(inner: ByteArray): ByteArray {
            val len = inner.size + 4
            val out = ByteArray(inner.size + 8)
            out[0] = 0xAA.toByte()
            out[1] = (len and 0xFF).toByte()
            out[2] = ((len ushr 8) and 0xFF).toByte()
            out[3] = Crc.crc8(byteArrayOf(out[1], out[2])).toByte()
            inner.copyInto(out, 4)
            putU32Le(out, len, Crc.crc32(inner))
            return out
        }
        fun makeStart(family: DeviceFamily): ByteArray = if (family == DeviceFamily.WHOOP5) {
            metadata(MetadataType.HISTORY_START)
        } else {
            sealWhoop4(byteArrayOf(49, 0, MetadataType.HISTORY_START.rawValue.toByte(), 0))
        }
        fun makeRecord(second: Long, family: DeviceFamily): ByteArray = if (family == DeviceFamily.WHOOP5) {
            record(second)
        } else {
            val inner = ByteArray(76)
            inner[0] = 47
            inner[1] = 25
            putU32Le(inner, 3, second)
            putU32Le(inner, 7, 1_760_000_000L + second)
            inner[74] = 64
            sealWhoop4(inner)
        }
        fun makeLiveEvent(second: Long, family: DeviceFamily): ByteArray {
            val eventUnix = 1_760_000_000L + second
            return if (family == DeviceFamily.WHOOP5) {
                val inner = ByteArray(12)
                inner[0] = 48
                inner[1] = 1
                inner[2] = 10
                inner[3] = 0
                putU32Le(inner, 4, eventUnix)
                SyntheticStrap.sealInner(inner)
            } else {
                val inner = ByteArray(12)
                inner[0] = 48
                inner[1] = 1
                inner[2] = 10
                inner[3] = 0
                putU32Le(inner, 4, eventUnix)
                sealWhoop4(inner)
            }
        }
        fun makeEnd(trim: Long, says: Int, unix: Long, family: DeviceFamily): ByteArray {
            val tok = token(trim)
            return if (family == DeviceFamily.WHOOP5) {
                val frame = SyntheticStrapHistory.buildMetadataFrame(MetadataType.HISTORY_END, 1, unix, tok)
                putU32Le(frame, 17, says.toLong())
                putU32Le(frame, frame.size - 4, Crc.crc32(frame, 8, frame.size - 4))
                frame
            } else {
                val inner = ByteArray(21)
                inner[0] = 49
                inner[1] = 1
                inner[2] = MetadataType.HISTORY_END.rawValue.toByte()
                putU32Le(inner, 3, unix)
                putU32Le(inner, 9, says.toLong())
                tok.copyInto(inner, destinationOffset = 13)
                sealWhoop4(inner)
            }
        }

        for (family in listOf(DeviceFamily.WHOOP4, DeviceFamily.WHOOP5)) {
            val familySync = HistorySync(
                deviceId = if (family == DeviceFamily.WHOOP5) "r1-w5" else "r1-w4",
                core = { core },
                ledger = { ledger },
                rawCopy = rawCopy,
                tell = { block -> told += block.endData.toHexLower(); disposition },
                mayTell = { true },
                generation = { generation },
                storedByCore = { _, new -> InsertCounts(hr = new["hr"] ?: 0, gravity = new["gravity"] ?: 0) },
                wallClockMs = { 1_760_001_000_000L },
            )
            told.clear()
            fun beginFamily(): Boolean {
                val id = inMemory.startAttempt(OffloadAttempt(
                    deviceKey = familySync.deviceId,
                    sessionSeq = generation,
                    trigger = "manual",
                    family = if (family == DeviceFamily.WHOOP5) "whoop5" else "whoop4",
                    mode = OffloadMode.ACK,
                    startedAtMs = 0L,
                ))
                return familySync.begin(family, attemptId = id, generation = generation, mayTell = true)
            }
            fun feed(vararg frames: ByteArray) = runBlocking {
                frames.forEach { f -> familySync.bind(f)?.let { familySync.ingest(it) } }
            }

            val end10 = makeEnd(trim = 10L, says = 5, unix = 1_760_000_100L, family = family)
            val fourRecords = (1L..4L).map { makeRecord(it, family) }
            val liveEvent1sNewer = makeLiveEvent(5L, family)

            // 1. 4 intact records + 1 live type-48 event 1s newer (zero stray, zero corrupt) vs says = 5 -> 0 ACK.
            assertTrue(beginFamily())
            feed(makeStart(family), *fourRecords.toTypedArray(), liveEvent1sNewer, end10)
            assertEquals("$family: 4+1 live event must emit 0 ACK", emptyList<String>(), told)
            assertEquals("$family: 4+1 live event held reason", "frameMissed", familySync.totals.heldBecause)
            assertNull("$family: 0 cursor advance on 4+1", familySync.lastToldTrim)

            // 2. Repeated incomplete 4+1 loss -> 0 ACK.
            assertTrue(beginFamily())
            feed(makeStart(family), *fourRecords.toTypedArray(), liveEvent1sNewer, end10)
            assertEquals("$family: repeated 4+1 must emit 0 ACK", emptyList<String>(), told)
            assertEquals("frameMissed", familySync.totals.heldBecause)

            // 3a. Changed END while hold is active (same trim token, weakened count=4 or changed unix) -> 0 ACK.
            assertTrue(beginFamily())
            feed(makeStart(family), *fourRecords.toTypedArray(), makeEnd(trim = 10L, says = 4, unix = 1_760_000_100L, family = family))
            assertEquals("$family: changed count END must emit 0 ACK", emptyList<String>(), told)
            assertTrue(beginFamily())
            feed(makeStart(family), *fourRecords.toTypedArray(), makeEnd(trim = 10L, says = 5, unix = 1_760_000_160L, family = family))
            assertEquals("$family: changed unix END must emit 0 ACK", emptyList<String>(), told)

            // 4. Later clean END (different trim token 11 + 5 disjoint clean records) while hold on 10 is active -> 0 ACK.
            val laterFive = (21L..25L).map { makeRecord(it, family) }
            assertTrue(beginFamily())
            feed(makeStart(family), *laterFive.toTypedArray(), makeEnd(trim = 11L, says = 5, unix = 1_760_000_200L, family = family))
            assertEquals("$family: later clean END must not clear prior hold", emptyList<String>(), told)
            assertEquals("frameMissed", familySync.totals.heldBecause)
            assertNull("$family: 0 cursor advance on later clean END", familySync.lastToldTrim)

            // 5. Verified complete replay of all 5 historical records for trim 10 -> clears hold, persists raw copy, emits exact ACK.
            val completeFive = (1L..5L).map { makeRecord(it, family) }
            assertTrue(beginFamily())
            feed(makeStart(family), *completeFive.toTypedArray(), end10)
            assertEquals("$family: verified 5-record replay emits exact ACK", hex(10L), told)
            assertEquals(10L, familySync.lastToldTrim)
            assertEquals(5, familySync.totals.framesInRawCopy)

            // 3b. Changed END right after an accepted END in the same session (same trim token, changed count or unix) -> NOT waived as repeat!
            feed(makeEnd(trim = 10L, says = 6, unix = 1_760_000_100L, family = family))
            assertEquals("$family: changed count repeat must emit 0 extra ACK", hex(10L), told)
            assertEquals("frameMissed", familySync.totals.heldBecause)

            val freshSync = HistorySync(
                deviceId = "${familySync.deviceId}-repeat-unix",
                core = { core },
                ledger = { ledger },
                rawCopy = rawCopy,
                tell = { block -> told += block.endData.toHexLower(); disposition },
                mayTell = { true },
                generation = { generation },
                storedByCore = { _, new -> InsertCounts(hr = new["hr"] ?: 0, gravity = new["gravity"] ?: 0) },
                wallClockMs = { 1_760_001_000_000L },
            )
            val freshAttemptId = inMemory.startAttempt(OffloadAttempt(
                deviceKey = freshSync.deviceId,
                sessionSeq = generation,
                trigger = "manual",
                family = if (family == DeviceFamily.WHOOP5) "whoop5" else "whoop4",
                mode = OffloadMode.ACK,
                startedAtMs = 0L,
            ))
            assertTrue(freshSync.begin(family, attemptId = freshAttemptId, generation = generation, mayTell = true))
            runBlocking {
                listOf(
                    makeStart(family),
                    *completeFive.toTypedArray(),
                    end10,
                    makeEnd(trim = 10L, says = 5, unix = 1_760_000_160L, family = family),
                ).forEach { f -> freshSync.bind(f)?.let { freshSync.ingest(it) } }
            }
            assertEquals("$family: changed unix repeat must emit 0 extra ACK", hex(10L, 10L), told)
            assertEquals("frameMissed", freshSync.totals.heldBecause)
        }
    }

    /**
     * Build 8 Commit 1B/1C regression:
     * - Observed MG 88-frame shape (30 v18 records + 55 non-event companions + 3 type-48 events on W5_DATA_05,
     *   declared=88) across 2 attempts, with Attempt 2 interleaving a deliberate DOUBLE_TAP (kind 14) on W5_EVENT_04.
     * - Verifies `firstHeldBecause == "frameMissed"` survives 4 follow-on `earlierBlockHeld` ENDs.
     * - Verifies exact per-channel counts, age buckets, numeric event kinds, and cross-attempt equality flags.
     * - Strictly verifies redaction: zero token hex, zero raw payload hex, zero 10-digit unix timestamps, zero device IDs.
     */
    @Test
    fun mg88FrameShapePreservesFirstHeldReasonAndEmitsRedactedChannelTelemetry() {
        fun putU32Le(dst: ByteArray, off: Int, v: Long) {
            for (i in 0..3) dst[off + i] = ((v ushr (8 * i)) and 0xFFL).toByte()
        }
        fun consoleCompanion(index: Int): ByteArray {
            val inner = ByteArray(24)
            inner[0] = 50 // CONSOLE_LOGS (non-event companion)
            inner[1] = (index and 0xFF).toByte()
            inner[2] = 2
            putU32Le(inner, 4, 1_760_000_000L + index)
            inner[13] = (0x41 + (index % 26)).toByte()
            inner[14] = (index and 0xFF).toByte()
            return SyntheticStrap.sealInner(inner)
        }
        fun whoop5Event(kind: Int, eventUnix: Long, markerByte: Int): ByteArray {
            val inner = ByteArray(16)
            inner[0] = 48 // EVENT
            inner[1] = (markerByte and 0xFF).toByte()
            inner[2] = (kind and 0xFF).toByte()
            inner[3] = 0
            putU32Le(inner, 4, eventUnix)
            // Distinctive payload hex ("cafebabe") that MUST NEVER leak into telemetry logs.
            inner[8] = 0xCA.toByte()
            inner[9] = 0xFE.toByte()
            inner[10] = 0xBA.toByte()
            inner[11] = 0xBE.toByte()
            inner[12] = (markerByte and 0xFF).toByte()
            return SyntheticStrap.sealInner(inner)
        }
        fun paddedEnd(trim: Long, declared: Int, unix: Long): ByteArray {
            val tok = token(trim)
            val inner = ByteArray(24)
            inner[0] = 49 // METADATA
            inner[1] = 1
            inner[2] = MetadataType.HISTORY_END.rawValue.toByte()
            putU32Le(inner, 3, unix)
            putU32Le(inner, 9, declared.toLong())
            tok.copyInto(inner, destinationOffset = 13)
            // Bytes 21..23 remain 0x00 -> 11 available tokenBytes (36-byte padded-token END).
            return SyntheticStrap.sealInner(inner)
        }

        val strapNow = 1_760_005_000L
        val probeLines = mutableListOf<String>()
        val probeTold = mutableListOf<String>()
        val probeCore = HistoryCoreStandIn()
        val probeSync = HistorySync(
            deviceId = "mg-secret-device-id",
            core = { probeCore },
            ledger = { ledger },
            rawCopy = rawCopy,
            tell = { block -> probeTold += block.endData.toHexLower(); AckDisposition.SENT },
            mayTell = { true },
            generation = { generation },
            storedByCore = { _, new -> InsertCounts(hr = new["hr"] ?: 0, gravity = new["gravity"] ?: 0) },
            log = { probeLines += it },
            wallClockMs = { strapNow * 1000L },
            strapNowSec = { strapNow },
            firmwareVersion = { "50.41.1.0" },
        )

        fun beginProbe(): Boolean {
            val id = inMemory.startAttempt(OffloadAttempt(
                deviceKey = "mg-secret-device-id",
                sessionSeq = generation,
                trigger = "manual",
                family = "whoop5",
                mode = OffloadMode.ACK,
                startedAtMs = 0L,
            ))
            return probeSync.begin(DeviceFamily.WHOOP5, attemptId = id, generation = generation, mayTell = true)
        }
        fun feedChannel(channel: NotifyChannel, vararg frames: ByteArray) = runBlocking {
            frames.forEach { frame -> probeSync.bind(frame, channel = channel)?.let { probeSync.ingest(it) } }
        }

        val records30 = (1L..30L).map { record(it) } // newest record unix = 1_760_000_030L
        val companions55 = (1..55).map { consoleCompanion(it) }
        val repeatedEvents3 = listOf(
            whoop5Event(kind = 29, eventUnix = 1_760_000_010L, markerByte = 1),
            whoop5Event(kind = 33, eventUnix = 1_760_000_020L, markerByte = 2),
            whoop5Event(kind = 35, eventUnix = 1_760_000_030L, markerByte = 3),
        )
        val block1End = paddedEnd(trim = 42L, declared = 88, unix = 1_760_000_100L)
        assertEquals(36, block1End.size)

        // Attempt 1: 30 records + 55 companions + 3 type-48 events on W5_DATA_05, followed by 4 empty follow-on ENDs.
        probeCore.holds += listOf("frameMissed", "earlierBlockHeld", "earlierBlockHeld", "earlierBlockHeld", "earlierBlockHeld")
        assertTrue(beginProbe())
        feedChannel(NotifyChannel.W5_DATA_05, metadata(MetadataType.HISTORY_START))
        feedChannel(NotifyChannel.W5_DATA_05, *records30.toTypedArray())
        feedChannel(NotifyChannel.W5_DATA_05, *companions55.toTypedArray())
        feedChannel(NotifyChannel.W5_DATA_05, *repeatedEvents3.toTypedArray())
        feedChannel(NotifyChannel.W5_DATA_05, block1End)
        for (retryIdx in 1..4) {
            feedChannel(NotifyChannel.W5_DATA_05, paddedEnd(trim = 42L, declared = 88, unix = 1_760_000_100L + retryIdx * 2L))
        }

        assertEquals("0 ACKs on held 88-frame block", emptyList<String>(), probeTold)
        assertEquals("frameMissed", probeSync.totals.firstHeldBecause)
        assertEquals("earlierBlockHeld", probeSync.totals.heldBecause)

        val attempt1Blocks = probeLines.filter { it.startsWith("Backfill: channel-block ") }
        assertEquals(5, attempt1Blocks.size)
        val attempt1First = attempt1Blocks.first()
        assertTrue(attempt1First, attempt1First.contains("family=whoop5 firmware=50.41.1.0 blockIndex=1 endSeq=1 isFirstEnd=true repeatedEnd=false"))
        assertTrue(attempt1First, attempt1First.contains("channels={W5_DATA_05:{47=30,48=3,50=55}}"))
        assertTrue(attempt1First, attempt1First.contains("declared=88 distinctTotal=88 intactNonEvent=85 intactEvents=3"))
        assertTrue(attempt1First, attempt1First.contains("overHourExcludedEvents=0 crossChannelDuplicateEvents=0 broken=0 hasLost=true ackSent=false"))
        assertTrue(attempt1First, attempt1First.contains("kind=29@W5_DATA_05#pos=85/vsRec47=<=0s/vsStrap=>3600s"))
        assertTrue(attempt1First, attempt1First.contains("kind=33@W5_DATA_05#pos=86/vsRec47=<=0s/vsStrap=>3600s"))
        assertTrue(attempt1First, attempt1First.contains("kind=35@W5_DATA_05#pos=87/vsRec47=<=0s/vsStrap=>3600s"))
        assertTrue(attempt1First, attempt1First.contains("comparedToPrevAttempt=false"))
        assertTrue(attempt1Blocks[1], attempt1Blocks[1].contains("isFirstEnd=false"))
        assertTrue(attempt1Blocks[1], attempt1Blocks[1].contains("comparedToPrevAttempt=false"))

        // Attempt 2: identical block 1 on W5_DATA_05 plus a deliberate live DOUBLE_TAP (kind=14) interleaved on W5_EVENT_04.
        val doubleTap = whoop5Event(kind = 14, eventUnix = strapNow - 5L, markerByte = 99)
        probeLines.clear()
        probeCore.holds += "frameMissed"
        assertTrue(beginProbe())
        feedChannel(NotifyChannel.W5_DATA_05, metadata(MetadataType.HISTORY_START))
        feedChannel(NotifyChannel.W5_DATA_05, *records30.toTypedArray())
        feedChannel(NotifyChannel.W5_DATA_05, *companions55.toTypedArray())
        feedChannel(NotifyChannel.W5_DATA_05, *repeatedEvents3.toTypedArray())
        feedChannel(NotifyChannel.W5_EVENT_04, doubleTap)
        feedChannel(NotifyChannel.W5_DATA_05, block1End)

        assertEquals(emptyList<String>(), probeTold)
        assertEquals("frameMissed", probeSync.totals.firstHeldBecause)

        val attempt2First = probeLines.single { it.startsWith("Backfill: channel-block ") }
        assertTrue(attempt2First, attempt2First.contains("channels={W5_DATA_05:{47=30,48=3,50=55},W5_EVENT_04:{48=1}}"))
        assertTrue(attempt2First, attempt2First.contains("declared=88 distinctTotal=89 intactNonEvent=85 intactEvents=4"))
        assertTrue(attempt2First, attempt2First.contains("overHourExcludedEvents=1 crossChannelDuplicateEvents=0 broken=0 hasLost=true ackSent=false"))
        assertTrue(attempt2First, attempt2First.contains("kind=14@W5_EVENT_04#pos=88/vsRec47=>3600s/vsStrap=<=10s"))
        assertTrue(attempt2First, attempt2First.contains("comparedToPrevAttempt=true sameEndIdentity=true sameToken=true sameRecordAnchors=true sameEventBytesAndPositions=false newEventsComparedToPrev=1 newEvents=[14@W5_EVENT_04]"))

        val eventObs = probeLines.filter { it.startsWith("Backfill: channel-event ") }
        assertTrue(eventObs.any { it.contains("phase=IN_BLOCK channel=W5_EVENT_04 kind=14 intact=true ageVsStrap=<=10s") })

        // Strict privacy & redaction assertions across EVERY telemetry line.
        val tokenHex = token(42L).toHexLower()
        val unixTenDigitRegex = Regex("\\b1[0-9]{9}\\b")
        val telemetryLines = probeLines.filter { it.startsWith("Backfill: channel-") }
        assertTrue(telemetryLines.isNotEmpty())
        for (line in telemetryLines) {
            assertFalse("token hex leaked in: $line", line.contains(tokenHex, ignoreCase = true))
            assertFalse("raw payload hex leaked in: $line", line.contains("cafebabe", ignoreCase = true))
            assertFalse("10-digit unix timestamp leaked in: $line", unixTenDigitRegex.containsMatchIn(line))
            assertFalse("device id leaked in: $line", line.contains("mg-secret-device-id", ignoreCase = true))
        }
    }

    @Test
    fun heldAttemptDoesNotNotifySuccessHookOrDismissBacklogAsPhantomGap() {
        // Permissive success hook excludes held attempts on both HISTORY_COMPLETE and timeout.
        assertFalse(shouldNotifySuccessfulOffload("HISTORY_COMPLETE", bankedRows = true, attemptHeld = true))
        assertFalse(shouldNotifySuccessfulOffload("timeout", bankedRows = true, attemptHeld = true))
        assertTrue(shouldNotifySuccessfulOffload("timeout", bankedRows = true, attemptHeld = false))

        // Held attempt with 0 newly banked rows keeps a real backlog gap visible (NOT a phantom gap).
        val newest = 1_760_005_000L
        val frontier = 1_760_000_000L
        val wallNow = 1_760_005_100L
        assertTrue(
            postOffloadPendingSync(
                newestUnix = newest,
                frontierUnix = frontier,
                wallNowUnix = wallNow,
                persistedSensorRows = false,
                attemptHeld = true,
            ),
        )
        assertFalse(
            postOffloadPendingSync(
                newestUnix = newest,
                frontierUnix = frontier,
                wallNowUnix = wallNow,
                persistedSensorRows = false,
                attemptHeld = false,
            ),
        )
        val heldDiag = PendingSyncDiagnostic.line(
            pending = true,
            site = PendingSyncDiagnostic.SITE_POST_OFFLOAD,
            newestUnix = newest,
            frontierUnix = frontier,
            futureDated = false,
            persistedRows = false,
            thresholdSec = AUTO_CONTINUE_BEHIND_GAP_SECONDS,
            attemptHeld = true,
        )
        assertTrue(heldDiag, heldDiag.contains("pending-sync ON (post-offload): block held"))
        assertFalse(heldDiag, heldDiag.contains("phantom gap"))
    }

    /**
     * Build 9 positive MG 88-frame regression across a held retry with refreshed `endUnix`:
     * - Attempt 1 arrives with UNKNOWN origin (`endUnix = T1`) -> holds `frameMissed`, 0 ACKs, latches hold.
     * - Weakened `declared = 87` on the same token STILL holds with 0 ACKs.
     * - Attempt 2 delivers the exact same 88-frame block on `W5_DATA_05` with refreshed `endUnix = T2 != T1`
     *   and the same 8-byte token -> clears hold, sends 1 ACK with the exact 8-byte token, and Block 2 passes.
     */
    @Test
    fun mg88BlockClearsHeldRetryWithRefreshedEndUnixOnDataChannelAndAdvancesNextBlock() {
        fun putU32Le(dst: ByteArray, off: Int, v: Long) {
            for (i in 0..3) dst[off + i] = ((v ushr (8 * i)) and 0xFFL).toByte()
        }
        fun consoleCompanion(index: Int): ByteArray {
            val inner = ByteArray(24)
            inner[0] = 50
            inner[1] = (index and 0xFF).toByte()
            inner[2] = 2
            putU32Le(inner, 4, 1_760_000_000L + index)
            inner[13] = (0x41 + (index % 26)).toByte()
            inner[14] = (index and 0xFF).toByte()
            return SyntheticStrap.sealInner(inner)
        }
        fun whoop5Event(kind: Int, eventUnix: Long, seq: Int): ByteArray {
            val inner = ByteArray(16)
            inner[0] = 48
            inner[1] = (seq and 0xFF).toByte()
            inner[2] = (kind and 0xFF).toByte()
            putU32Le(inner, 4, eventUnix)
            inner[12] = (seq and 0xFF).toByte()
            return SyntheticStrap.sealInner(inner)
        }
        fun paddedEnd(trim: Long, declared: Int, unix: Long): ByteArray {
            val tok = token(trim)
            val inner = ByteArray(24)
            inner[0] = 49
            inner[1] = 1
            inner[2] = MetadataType.HISTORY_END.rawValue.toByte()
            putU32Le(inner, 3, unix)
            putU32Le(inner, 9, declared.toLong())
            tok.copyInto(inner, destinationOffset = 13)
            return SyntheticStrap.sealInner(inner)
        }

        val strapNow = 1_760_005_000L
        val b9Told = mutableListOf<String>()
        val b9Core = HistoryCoreStandIn()
        val b9Raw = InMemoryRawChunkArchive()
        val b9Sync = HistorySync(
            deviceId = "mg-b9-retry",
            core = { b9Core },
            ledger = { ledger },
            rawCopy = b9Raw,
            tell = { block -> b9Told += block.endData.toHexLower(); AckDisposition.SENT },
            mayTell = { true },
            generation = { generation },
            storedByCore = { _, new -> InsertCounts(hr = new["hr"] ?: 0, gravity = new["gravity"] ?: 0) },
            wallClockMs = { strapNow * 1000L },
            strapNowSec = { strapNow },
            firmwareVersion = { "50.38.1.0" },
        )
        fun beginB9(): Boolean {
            val id = inMemory.startAttempt(OffloadAttempt(
                deviceKey = "mg-b9-retry",
                sessionSeq = generation,
                trigger = "manual",
                family = "whoop5",
                mode = OffloadMode.ACK,
                startedAtMs = 0L,
            ))
            return b9Sync.begin(DeviceFamily.WHOOP5, attemptId = id, generation = generation, mayTell = true)
        }
        fun feed(channel: NotifyChannel, vararg frames: ByteArray) = runBlocking {
            frames.forEach { frame -> b9Sync.bind(frame, channel = channel)?.let { b9Sync.ingest(it) } }
        }

        val records30 = (1L..30L).map { record(it) } // newest = 1_760_000_030L
        val companions55 = (1..55).map { consoleCompanion(it) }
        val events3 = listOf(
            whoop5Event(kind = 123, eventUnix = 1_760_000_010L, seq = 1),
            whoop5Event(kind = 3, eventUnix = 1_760_000_020L, seq = 2),
            whoop5Event(kind = 63, eventUnix = 1_760_000_030L, seq = 3),
        )
        val endT1 = paddedEnd(trim = 42L, declared = 88, unix = 1_760_000_100L)
        val endT2 = paddedEnd(trim = 42L, declared = 88, unix = 1_760_000_190L) // refreshed endUnix != T1

        // Attempt 1: UNKNOWN origin holds frameMissed with 0 ACKs and latches UnresolvedDeclaredHold.
        assertTrue(beginB9())
        feed(NotifyChannel.UNKNOWN, metadata(MetadataType.HISTORY_START), *records30.toTypedArray(), *companions55.toTypedArray(), *events3.toTypedArray(), endT1)
        assertEquals("UNKNOWN origin must emit 0 ACKs", emptyList<String>(), b9Told)
        assertEquals("frameMissed", b9Sync.totals.firstHeldBecause)
        assertNull(b9Sync.lastToldTrim)

        // Control: weakened declared=87 on the same token must NOT clear the prior declared=88 hold.
        assertTrue(beginB9())
        feed(
            NotifyChannel.W5_DATA_05,
            metadata(MetadataType.HISTORY_START),
            *records30.dropLast(1).toTypedArray(),
            *companions55.toTypedArray(),
            *events3.toTypedArray(),
            paddedEnd(trim = 42L, declared = 87, unix = 1_760_000_150L),
        )
        assertEquals("weakened declared=87 must not clear hold", emptyList<String>(), b9Told)
        assertEquals("frameMissed", b9Sync.totals.firstHeldBecause)

        // Attempt 2: verified W5_DATA_05 replay with refreshed endUnix=T2 and same 8-byte token clears hold,
        // sends exact 1 ACK, and Block 2 advances cleanly.
        assertTrue(beginB9())
        feed(NotifyChannel.W5_DATA_05, metadata(MetadataType.HISTORY_START), *records30.toTypedArray(), *companions55.toTypedArray(), *events3.toTypedArray(), endT2)
        assertEquals("verified W5_DATA_05 retry with refreshed endUnix emits exact ACK", hex(42L), b9Told)
        assertEquals(42L, b9Sync.lastToldTrim)
        assertEquals(88, b9Sync.totals.framesInRawCopy)
        assertNull(b9Sync.totals.firstHeldBecause)

        val block2Records = listOf(record(101L), record(102L))
        feed(NotifyChannel.W5_DATA_05, *block2Records.toTypedArray(), paddedEnd(trim = 43L, declared = 2, unix = 1_760_000_250L))
        assertEquals("Block 2 passes after hold clears", hex(42L, 43L), b9Told)
        assertEquals(43L, b9Sync.lastToldTrim)
        assertEquals(90, b9Sync.totals.framesInRawCopy)
    }

    /**
     * Build 9 interleaved live `W5_EVENT_04` double-tap, raw-archive failure, and PEEK controls:
     * - Complete 88-frame `W5_DATA_05` block + live `W5_EVENT_04` DOUBLE_TAP (kind 14) -> 0 false excess,
     *   1 ACK sent, rawCopy archives 88 historical frames (excluding live 04 event), telemetry logs `W5_EVENT_04`.
     * - 87-frame `W5_DATA_05` block (1 missing record) + 1 `W5_EVENT_04` event (even with historical timestamp)
     *   -> holds `frameMissed`, 0 ACKs.
     * - Raw archive failure OR PEEK mode on complete 88-frame `W5_DATA_05` block -> 0 ACKs.
     */
    @Test
    fun interleavedLiveEvent04DoesNotCauseFalseExcessOrFillMissingRecordDeficit() {
        fun putU32Le(dst: ByteArray, off: Int, v: Long) {
            for (i in 0..3) dst[off + i] = ((v ushr (8 * i)) and 0xFFL).toByte()
        }
        fun consoleCompanion(index: Int): ByteArray {
            val inner = ByteArray(24)
            inner[0] = 50
            inner[1] = (index and 0xFF).toByte()
            inner[2] = 2
            putU32Le(inner, 4, 1_760_000_000L + index)
            inner[13] = (0x41 + (index % 26)).toByte()
            inner[14] = (index and 0xFF).toByte()
            return SyntheticStrap.sealInner(inner)
        }
        fun whoop5Event(kind: Int, eventUnix: Long, seq: Int): ByteArray {
            val inner = ByteArray(16)
            inner[0] = 48
            inner[1] = (seq and 0xFF).toByte()
            inner[2] = (kind and 0xFF).toByte()
            putU32Le(inner, 4, eventUnix)
            inner[12] = (seq and 0xFF).toByte()
            return SyntheticStrap.sealInner(inner)
        }
        fun paddedEnd(trim: Long, declared: Int, unix: Long): ByteArray {
            val tok = token(trim)
            val inner = ByteArray(24)
            inner[0] = 49
            inner[1] = 1
            inner[2] = MetadataType.HISTORY_END.rawValue.toByte()
            putU32Le(inner, 3, unix)
            putU32Le(inner, 9, declared.toLong())
            tok.copyInto(inner, destinationOffset = 13)
            return SyntheticStrap.sealInner(inner)
        }

        val strapNow = 1_760_005_000L
        val records30 = (1L..30L).map { record(it) }
        val companions55 = (1..55).map { consoleCompanion(it) }
        val events3 = listOf(
            whoop5Event(kind = 123, eventUnix = 1_760_000_010L, seq = 1),
            whoop5Event(kind = 3, eventUnix = 1_760_000_020L, seq = 2),
            whoop5Event(kind = 63, eventUnix = 1_760_000_030L, seq = 3),
        )
        val doubleTapLive = whoop5Event(kind = 14, eventUnix = strapNow - 5L, seq = 99)
        val event04HistoricalTs = whoop5Event(kind = 14, eventUnix = 1_760_000_015L, seq = 98)
        val end88 = paddedEnd(trim = 52L, declared = 88, unix = 1_760_000_120L)

        fun makeSync(
            device: String,
            archive: InMemoryRawChunkArchive = InMemoryRawChunkArchive(),
            allowAck: Boolean = true,
            outTold: MutableList<String>,
            outLines: MutableList<String>,
        ): HistorySync = HistorySync(
            deviceId = device,
            core = { HistoryCoreStandIn() },
            ledger = { ledger },
            rawCopy = archive,
            tell = { block -> outTold += block.endData.toHexLower(); AckDisposition.SENT },
            mayTell = { allowAck },
            generation = { generation },
            storedByCore = { _, new -> InsertCounts(hr = new["hr"] ?: 0, gravity = new["gravity"] ?: 0) },
            log = { outLines += it },
            wallClockMs = { strapNow * 1000L },
            strapNowSec = { strapNow },
            firmwareVersion = { "50.38.1.0" },
        )

        fun start(s: HistorySync, allowAck: Boolean = true) {
            val id = inMemory.startAttempt(OffloadAttempt(
                deviceKey = s.deviceId,
                sessionSeq = generation,
                trigger = "manual",
                family = "whoop5",
                mode = if (allowAck) OffloadMode.ACK else OffloadMode.PEEK,
                startedAtMs = 0L,
            ))
            assertTrue(s.begin(DeviceFamily.WHOOP5, attemptId = id, generation = generation, mayTell = allowAck))
        }

        // 1. Complete 88-frame W5_DATA_05 block + interleaved live W5_EVENT_04 double-tap -> 1 ACK, 88 rawCopy frames, telemetry logged.
        val told1 = mutableListOf<String>()
        val lines1 = mutableListOf<String>()
        val archive1 = InMemoryRawChunkArchive()
        val sync1 = makeSync("mg-live04-ok", archive1, allowAck = true, outTold = told1, outLines = lines1)
        start(sync1)
        runBlocking {
            sync1.bind(metadata(MetadataType.HISTORY_START), channel = NotifyChannel.W5_DATA_05)?.let { sync1.ingest(it) }
            records30.forEach { f -> sync1.bind(f, channel = NotifyChannel.W5_DATA_05)?.let { sync1.ingest(it) } }
            sync1.bind(doubleTapLive, channel = NotifyChannel.W5_EVENT_04)?.let { sync1.ingest(it) }
            companions55.forEach { f -> sync1.bind(f, channel = NotifyChannel.W5_DATA_05)?.let { sync1.ingest(it) } }
            events3.forEach { f -> sync1.bind(f, channel = NotifyChannel.W5_DATA_05)?.let { sync1.ingest(it) } }
            sync1.bind(end88, channel = NotifyChannel.W5_DATA_05)?.let { sync1.ingest(it) }
        }
        assertEquals("complete 88-frame DATA_05 + live EVENT_04 emits 1 ACK", hex(52L), told1)
        assertEquals("block.came excludes intact live EVENT_04 (matches native Backfiller answer.frames == 88)", 88, sync1.totals.frames)
        assertEquals("rawCopy archives only the 88 historical frames", 88, sync1.totals.framesInRawCopy)
        assertNull(sync1.totals.firstHeldBecause)
        val summary1 = lines1.single { it.startsWith("Backfill: channel-block ") }
        assertTrue(summary1, summary1.contains("W5_EVENT_04:{48=1}"))
        assertTrue(summary1, summary1.contains("kind=14@W5_EVENT_04"))
        assertTrue(summary1, summary1.contains("ackSent=true"))
        assertTrue(lines1.any { it.startsWith("Backfill: channel-event ") && it.contains("channel=W5_EVENT_04 kind=14") })

        // 2. 87-frame W5_DATA_05 block (1 missing record) + 1 W5_EVENT_04 event (even historical timestamp!) -> holds frameMissed, 0 ACKs.
        val told2 = mutableListOf<String>()
        val lines2 = mutableListOf<String>()
        val sync2 = makeSync("mg-live04-deficit", outTold = told2, outLines = lines2)
        start(sync2)
        runBlocking {
            sync2.bind(metadata(MetadataType.HISTORY_START), channel = NotifyChannel.W5_DATA_05)?.let { sync2.ingest(it) }
            records30.dropLast(1).forEach { f -> sync2.bind(f, channel = NotifyChannel.W5_DATA_05)?.let { sync2.ingest(it) } }
            companions55.forEach { f -> sync2.bind(f, channel = NotifyChannel.W5_DATA_05)?.let { sync2.ingest(it) } }
            events3.forEach { f -> sync2.bind(f, channel = NotifyChannel.W5_DATA_05)?.let { sync2.ingest(it) } }
            sync2.bind(event04HistoricalTs, channel = NotifyChannel.W5_EVENT_04)?.let { sync2.ingest(it) }
            sync2.bind(end88, channel = NotifyChannel.W5_DATA_05)?.let { sync2.ingest(it) }
        }
        assertEquals("EVENT_04 cannot fill missing record deficit", emptyList<String>(), told2)
        assertEquals("frameMissed", sync2.totals.firstHeldBecause)

        // 3. Raw archive failure on complete 88-frame W5_DATA_05 block -> 0 ACKs, rawNotStored.
        val told3 = mutableListOf<String>()
        val archive3 = InMemoryRawChunkArchive().apply { failNext = "disk full" }
        val sync3 = makeSync("mg-raw-fail", archive3, allowAck = true, outTold = told3, outLines = mutableListOf())
        start(sync3)
        runBlocking {
            (listOf(metadata(MetadataType.HISTORY_START)) + records30 + companions55 + events3 + listOf(end88))
                .forEach { f -> sync3.bind(f, channel = NotifyChannel.W5_DATA_05)?.let { sync3.ingest(it) } }
        }
        assertEquals("raw archive failure emits 0 ACKs", emptyList<String>(), told3)
        assertEquals("rawNotStored", sync3.totals.firstHeldBecause)

        // 4. PEEK mode on complete 88-frame W5_DATA_05 block -> 0 ACKs.
        val told4 = mutableListOf<String>()
        val sync4 = makeSync("mg-peek-mode", allowAck = false, outTold = told4, outLines = mutableListOf())
        start(sync4, allowAck = false)
        runBlocking {
            (listOf(metadata(MetadataType.HISTORY_START)) + records30 + companions55 + events3 + listOf(end88))
                .forEach { f -> sync4.bind(f, channel = NotifyChannel.W5_DATA_05)?.let { sync4.ingest(it) } }
        }
        assertEquals("PEEK mode emits 0 ACKs on complete 88-frame block", emptyList<String>(), told4)
        assertEquals(88, sync4.totals.framesInRawCopy)
    }

    /**
     * Build 9 R1 event classification controls preserved across BOTH WHOOP 4 and WHOOP 5/MG:
     * 1. 4 records + 1 fresh DATA_05 event (`newestRecord + 1s`, `endUnix == newestRecord + 2s`) vs `declared = 5` -> holds `frameMissed`, 0 ACKs.
     * 2. 4 records + 1 UNKNOWN-origin event (even `<= newestRecordTime`) vs `declared = 5` -> holds `frameMissed`, 0 ACKs.
     * 3. Cross-channel duplicate (same type-48 bytes on EVENT_04 and DATA_05) -> holds `frameMissed`, 0 ACKs.
     * 4. COMMAND_CHANNEL (03) event (even `<= newestRecordTime`) vs `declared = 5` -> holds `frameMissed`, 0 ACKs.
     * 5. Trailing historical DATA_05 event (`eventTime = newestRecord + 10s`, `endUnix = eventTime + 120s`) -> PASSES, 1 ACK!
     */
    @Test
    fun build9EventClassificationControlsHoldForBothWhoop4AndWhoop5() {
        fun putU32Le(dst: ByteArray, off: Int, v: Long) {
            for (i in 0..3) dst[off + i] = ((v ushr (8 * i)) and 0xFFL).toByte()
        }
        fun sealWhoop4(inner: ByteArray): ByteArray {
            val len = inner.size + 4
            val out = ByteArray(inner.size + 8)
            out[0] = 0xAA.toByte()
            out[1] = (len and 0xFF).toByte()
            out[2] = ((len ushr 8) and 0xFF).toByte()
            out[3] = Crc.crc8(byteArrayOf(out[1], out[2])).toByte()
            inner.copyInto(out, 4)
            putU32Le(out, len, Crc.crc32(inner))
            return out
        }
        fun makeStart(family: DeviceFamily): ByteArray = if (family == DeviceFamily.WHOOP5) {
            metadata(MetadataType.HISTORY_START)
        } else {
            sealWhoop4(byteArrayOf(49, 0, MetadataType.HISTORY_START.rawValue.toByte(), 0))
        }
        fun makeRecord(second: Long, family: DeviceFamily): ByteArray = if (family == DeviceFamily.WHOOP5) {
            record(second)
        } else {
            val inner = ByteArray(76)
            inner[0] = 47
            inner[1] = 25
            putU32Le(inner, 3, second)
            putU32Le(inner, 7, 1_760_000_000L + second)
            inner[74] = 64
            sealWhoop4(inner)
        }
        fun makeEvent(eventUnix: Long, family: DeviceFamily, seq: Int = 1): ByteArray {
            val inner = ByteArray(12)
            inner[0] = 48
            inner[1] = (seq and 0xFF).toByte()
            inner[2] = 10
            putU32Le(inner, 4, eventUnix)
            return if (family == DeviceFamily.WHOOP5) SyntheticStrap.sealInner(inner) else sealWhoop4(inner)
        }
        fun makeEnd(trim: Long, says: Int, unix: Long, family: DeviceFamily): ByteArray {
            val tok = token(trim)
            return if (family == DeviceFamily.WHOOP5) {
                val frame = SyntheticStrapHistory.buildMetadataFrame(MetadataType.HISTORY_END, 1, unix, tok)
                putU32Le(frame, 17, says.toLong())
                putU32Le(frame, frame.size - 4, Crc.crc32(frame, 8, frame.size - 4))
                frame
            } else {
                val inner = ByteArray(21)
                inner[0] = 49
                inner[1] = 1
                inner[2] = MetadataType.HISTORY_END.rawValue.toByte()
                putU32Le(inner, 3, unix)
                putU32Le(inner, 9, says.toLong())
                tok.copyInto(inner, destinationOffset = 13)
                sealWhoop4(inner)
            }
        }

        for (family in listOf(DeviceFamily.WHOOP4, DeviceFamily.WHOOP5)) {
            val dataCh = if (family == DeviceFamily.WHOOP5) NotifyChannel.W5_DATA_05 else NotifyChannel.W4_DATA_05
            val eventCh = if (family == DeviceFamily.WHOOP5) NotifyChannel.W5_EVENT_04 else NotifyChannel.W4_EVENT_04
            val cmdCh = if (family == DeviceFamily.WHOOP5) NotifyChannel.W5_CMD_03 else NotifyChannel.W4_CMD_03
            val fourRecords = (1L..4L).map { makeRecord(it, family) } // newest = 1_760_000_004L
            val newestRec = 1_760_000_004L

            fun runCase(label: String, items: List<Pair<NotifyChannel, ByteArray>>): Pair<List<String>, HistorySync.Totals> {
                val caseTold = mutableListOf<String>()
                val caseSync = HistorySync(
                    deviceId = "b9-$family-$label",
                    core = { HistoryCoreStandIn() },
                    ledger = { ledger },
                    rawCopy = InMemoryRawChunkArchive(),
                    tell = { block -> caseTold += block.endData.toHexLower(); AckDisposition.SENT },
                    mayTell = { true },
                    generation = { generation },
                    storedByCore = { _, new -> InsertCounts(hr = new["hr"] ?: 0, gravity = new["gravity"] ?: 0) },
                    wallClockMs = { 1_760_001_000_000L },
                )
                val id = inMemory.startAttempt(OffloadAttempt(
                    deviceKey = caseSync.deviceId,
                    sessionSeq = generation,
                    trigger = "manual",
                    family = if (family == DeviceFamily.WHOOP5) "whoop5" else "whoop4",
                    mode = OffloadMode.ACK,
                    startedAtMs = 0L,
                ))
                assertTrue(caseSync.begin(family, attemptId = id, generation = generation, mayTell = true))
                runBlocking {
                    items.forEach { (ch, f) -> caseSync.bind(f, channel = ch)?.let { caseSync.ingest(it) } }
                }
                return caseTold to caseSync.totals
            }

            // 1. Build 10 V2 Fix 2: fresh DATA_05 event (newestRecord + 1s, endUnix == newestRecord + 2s) credits 1:1 -> PASSES!
            val (freshTold, freshTotals) = runCase(
                "fresh",
                listOf(dataCh to makeStart(family)) +
                    fourRecords.map { dataCh to it } +
                    listOf(
                        dataCh to makeEvent(newestRec + 1L, family, seq = 1),
                        dataCh to makeEnd(trim = 61L, says = 5, unix = newestRec + 2L, family = family),
                    ),
            )
            assertEquals("$family: fresh DATA_05 event credits 1:1 and ACKs", hex(61L), freshTold)
            assertNull("$family: fresh DATA_05 event must not hold", freshTotals.firstHeldBecause)

            // 2. UNKNOWN-origin event (even <= newestRecord) vs declared=5 -> STILL holds frameMissed, 0 ACKs.
            val (unkTold, unkTotals) = runCase(
                "unknown",
                listOf(dataCh to makeStart(family)) +
                    fourRecords.map { dataCh to it } +
                    listOf(
                        NotifyChannel.UNKNOWN to makeEvent(newestRec - 1L, family, seq = 2),
                        dataCh to makeEnd(trim = 62L, says = 5, unix = newestRec + 200L, family = family),
                    ),
            )
            assertEquals("$family: UNKNOWN-origin event must emit 0 ACKs", emptyList<String>(), unkTold)
            assertEquals("$family: UNKNOWN-origin event held reason", "frameMissed", unkTotals.firstHeldBecause)
            assertFalse("$family: count-held block must NOT set totals.isStalled", unkTotals.isStalled)

            // 3. Caught-up live-mirrored event (EVENT_04 + DATA_05, differing seq bytes): DATA_05 credits 1:1, EVENT_04 excluded -> PASSES!
            val dupEventOn04 = makeEvent(newestRec - 1L, family, seq = 3)
            val dupEventOn05 = makeEvent(newestRec - 1L, family, seq = 42)
            val (dupTold, dupTotals) = runCase(
                "dup",
                listOf(dataCh to makeStart(family)) +
                    fourRecords.map { dataCh to it } +
                    listOf(
                        eventCh to dupEventOn04,
                        dataCh to dupEventOn05,
                        dataCh to makeEnd(trim = 63L, says = 5, unix = newestRec + 200L, family = family),
                    ),
            )
            assertEquals("$family: caught-up mirrored DATA_05 event must ACK", hex(63L), dupTold)
            assertNull("$family: caught-up mirrored DATA_05 event must not hold", dupTotals.firstHeldBecause)

            // 4. COMMAND_CHANNEL (03) event (even <= newestRecord) vs declared=5 -> STILL holds frameMissed, 0 ACKs.
            val (cmdTold, cmdTotals) = runCase(
                "cmd",
                listOf(dataCh to makeStart(family)) +
                    fourRecords.map { dataCh to it } +
                    listOf(
                        cmdCh to makeEvent(newestRec - 1L, family, seq = 4),
                        dataCh to makeEnd(trim = 64L, says = 5, unix = newestRec + 200L, family = family),
                    ),
            )
            assertEquals("$family: COMMAND_CHANNEL event must emit 0 ACKs", emptyList<String>(), cmdTold)
            assertEquals("$family: COMMAND_CHANNEL event held reason", "frameMissed", cmdTotals.firstHeldBecause)

            // 5. Off-wrist charging DATA_05 events (+120s and +5000s after newest record) -> PASS!
            val (offWristTold, offWristTotals) = runCase(
                "off-wrist-charging",
                listOf(dataCh to makeStart(family)) +
                    fourRecords.map { dataCh to it } +
                    listOf(
                        dataCh to makeEvent(newestRec + 120L, family, seq = 5),
                        dataCh to makeEvent(newestRec + 5_000L, family, seq = 6),
                        dataCh to makeEnd(trim = 65L, says = 6, unix = newestRec + 5_020L, family = family),
                    ),
            )
            assertEquals("$family: off-wrist +120s/+5000s DATA_05 events must ACK", hex(65L), offWristTold)
            assertNull("$family: off-wrist +120s/+5000s DATA_05 events must not hold", offWristTotals.firstHeldBecause)

            // 6. Recordless block (0 type-47 records: only DATA_05 events + console companion) -> PASSES!
            val consoleFrame = if (family == DeviceFamily.WHOOP5) {
                SyntheticStrap.sealInner(ByteArray(16).apply { this[0] = 50; this[1] = 1 })
            } else {
                sealWhoop4(ByteArray(12).apply { this[0] = 50; this[1] = 1 })
            }
            val (recordlessTold, recordlessTotals) = runCase(
                "recordless-events",
                listOf(
                    dataCh to makeStart(family),
                    dataCh to consoleFrame,
                    dataCh to makeEvent(newestRec + 10L, family, seq = 10),
                    dataCh to makeEvent(newestRec + 20L, family, seq = 11),
                    dataCh to makeEnd(trim = 66L, says = 3, unix = newestRec + 30L, family = family),
                ),
            )
            assertEquals("$family: recordless DATA_05 event+console block must ACK", hex(66L), recordlessTold)
            assertNull("$family: recordless DATA_05 block must not hold", recordlessTotals.firstHeldBecause)

            // 6b. Blocker 3: DATA_05 event with UInt32.max or 0 sentinel END unix holds frameMissed (0 ACKs)!
            for ((label, sentinelUnix) in listOf("max-end-data05" to 0xFFFF_FFFFL, "zero-end-data05" to 0L)) {
                val (sentinelTold, sentinelTotals) = runCase(
                    label,
                    listOf(dataCh to makeStart(family)) +
                        fourRecords.map { dataCh to it } +
                        listOf(
                            dataCh to makeEvent(newestRec + 1L, family, seq = 12),
                            dataCh to makeEnd(trim = 68L, says = 5, unix = sentinelUnix, family = family),
                        ),
                )
                assertEquals("$family: $label must emit 0 ACKs", emptyList<String>(), sentinelTold)
                assertEquals("$family: $label held reason", "frameMissed", sentinelTotals.firstHeldBecause)
            }

            // 7. Blocker 4 (WHOOP 5/MG): valid 1,244-byte type-52 IMU frame + 1 distinct older DATA_05 event + END declaring 2 -> 1 ACK!
            if (family == DeviceFamily.WHOOP5) {
                val imuUnix = 1_760_000_500L
                val validImu52 = SyntheticStrap.sealInner(ByteArray(1232).apply {
                    this[0] = 52
                    putU32Le(this, 7, imuUnix)
                    this[16] = 100
                    this[622] = 100
                })
                assertEquals(1244, validImu52.size)
                val (imuTold, imuTotals) = runCase(
                    "imu52-plus-event",
                    listOf(
                        dataCh to makeStart(family),
                        dataCh to validImu52,
                        dataCh to makeEvent(imuUnix - 30L, family, seq = 7),
                        dataCh to makeEnd(trim = 67L, says = 2, unix = imuUnix + 100L, family = family),
                    ),
                )
                assertEquals("WHOOP5 type-52 IMU + older DATA_05 event must ACK", hex(67L), imuTold)
                assertNull("WHOOP5 type-52 IMU + older DATA_05 event must not hold", imuTotals.firstHeldBecause)
                assertEquals("block frames count both IMU and event", 2, imuTotals.frames)
                assertEquals("rawCopy holds event while core archives high-rate IMU", 1, imuTotals.framesInRawCopy)
            }
        }
    }

    /**
     * Build 10 Block 56 hardware-shape regression + Puffin wrapper (`53`/`54`/`55`) controls + per-attempt
     * trim tracking across retries:
     * - Exact Block 56 mix (`9` type-47 + `8` older `W5_DATA_05` type-48 + `33` type-50 + `2` unfamiliar-routing
     *   CRC-valid type-54, declared `52`): holds on `UNKNOWN` origin (`endUnix = T1`), then clears hold on
     *   `W5_DATA_05` replay with refreshed `endUnix = T2 != T1` (`verifiedIntact == 52`, `broken == 0`,
     *   `rawCopy == 52`, `1` ACK emitted), and Block 57 passes.
     * - Types `53` and `55` unfamiliar-routing CRC-valid wrappers on `W5_DATA_05` pass.
     * - Negative controls: bad CRC-32 on type-54, bad CRC-16 on type-54, unfamiliar-routing type-54 on
     *   `W5_EVENT_04` or `UNKNOWN`, unfamiliar-routing `HISTORY_END` (49), and unfamiliar-routing type-47
     *   ALL hold with `0` ACKs.
     * - Per-attempt submission tracking: starting a new attempt with `0` ACKs leaves `totals.told == 0`
     *   and `totals.lastToldTrim == null` (no stale prior submission leaking into auto-continue).
     */
    @Test
    fun mgBlock56PuffinWrappersUnfamiliarRoutingAckAndControls() {
        fun putU32Le(dst: ByteArray, off: Int, v: Long) {
            for (i in 0..3) dst[off + i] = ((v ushr (8 * i)) and 0xFFL).toByte()
        }
        fun sealWhoop5WithRouting(inner: ByteArray, routing: Int): ByteArray {
            val declLen = inner.size + 4
            val out = ByteArray(inner.size + 12)
            out[0] = 0xAA.toByte()
            out[1] = 0x01
            out[2] = (declLen and 0xFF).toByte()
            out[3] = ((declLen ushr 8) and 0xFF).toByte()
            out[4] = (routing and 0xFF).toByte()
            out[5] = ((routing ushr 8) and 0xFF).toByte()
            val c16 = Crc.crc16Modbus(out, 0, 6)
            out[6] = (c16 and 0xFF).toByte()
            out[7] = ((c16 ushr 8) and 0xFF).toByte()
            inner.copyInto(out, 8)
            putU32Le(out, 8 + inner.size, Crc.crc32(out, 8, 8 + inner.size))
            return out
        }
        fun consoleCompanion(index: Int): ByteArray {
            val inner = ByteArray(24)
            inner[0] = 50
            inner[1] = (index and 0xFF).toByte()
            inner[2] = 2
            putU32Le(inner, 4, 1_760_000_000L + index)
            inner[13] = (0x41 + (index % 26)).toByte()
            inner[14] = (index and 0xFF).toByte()
            return SyntheticStrap.sealInner(inner)
        }
        fun whoop5Event(kind: Int, eventUnix: Long, seq: Int): ByteArray {
            val inner = ByteArray(16)
            inner[0] = 48
            inner[1] = (seq and 0xFF).toByte()
            inner[2] = (kind and 0xFF).toByte()
            putU32Le(inner, 4, eventUnix)
            inner[12] = (seq and 0xFF).toByte()
            return SyntheticStrap.sealInner(inner)
        }
        fun puffinWrapper(type: Int, routing: Int, seq: Int): ByteArray =
            sealWhoop5WithRouting(
                inner = ByteArray(16).apply {
                    this[0] = type.toByte()
                    this[1] = (seq and 0xFF).toByte()
                    this[2] = 0x2A
                    putU32Le(this, 4, 1_760_000_000L + seq)
                },
                routing = routing,
            )
        fun paddedEnd(trim: Long, declared: Int, unix: Long, routing: Int = 0x0100): ByteArray {
            val tok = token(trim)
            val inner = ByteArray(24)
            inner[0] = 49
            inner[1] = 1
            inner[2] = MetadataType.HISTORY_END.rawValue.toByte()
            putU32Le(inner, 3, unix)
            putU32Le(inner, 9, declared.toLong())
            tok.copyInto(inner, destinationOffset = 13)
            return sealWhoop5WithRouting(inner, routing)
        }

        val strapNow = 1_760_005_000L
        val records9 = (1L..9L).map { record(it) } // newest = 1_760_000_009L
        val events8 = (1..8).map { i -> whoop5Event(kind = 10 + i, eventUnix = 1_760_000_000L + i, seq = i) }
        val companions33 = (1..33).map { consoleCompanion(it) }
        val puffin54A = puffinWrapper(type = 54, routing = 0x0102, seq = 1)
        val puffin54B = puffinWrapper(type = 54, routing = 0x0405, seq = 2)
        val end56T1 = paddedEnd(trim = 56L, declared = 52, unix = 1_760_000_100L)
        val end56T2 = paddedEnd(trim = 56L, declared = 52, unix = 1_760_000_210L)

        // Strict Framing.verifyFrame still rejects unfamiliar routing on type 54 while isWireValidPuffinHistoryWrapper accepts it.
        assertFalse(com.noop.protocol.Framing.verifyFrame(puffin54A, DeviceFamily.WHOOP5).ok)
        assertEquals(
            com.noop.protocol.FrameRejectReason.INVALID_ROUTING,
            com.noop.protocol.Framing.verifyFrame(puffin54A, DeviceFamily.WHOOP5).reason,
        )
        assertTrue(com.noop.protocol.Framing.isWireValidPuffinHistoryWrapper(puffin54A, DeviceFamily.WHOOP5))

        val b10Told = mutableListOf<String>()
        val b10Lines = mutableListOf<String>()
        val b10Sync = HistorySync(
            deviceId = "mg-b10-block56",
            core = { HistoryCoreStandIn() },
            ledger = { ledger },
            rawCopy = InMemoryRawChunkArchive(),
            tell = { block -> b10Told += block.endData.toHexLower(); AckDisposition.SENT },
            mayTell = { true },
            generation = { generation },
            storedByCore = { _, new -> InsertCounts(hr = new["hr"] ?: 0, gravity = new["gravity"] ?: 0) },
            log = { b10Lines += it },
            wallClockMs = { strapNow * 1000L },
            strapNowSec = { strapNow },
            firmwareVersion = { "50.38.1.0" },
        )
        fun beginSync(s: HistorySync): Boolean {
            val id = inMemory.startAttempt(OffloadAttempt(
                deviceKey = s.deviceId,
                sessionSeq = generation,
                trigger = "manual",
                family = "whoop5",
                mode = OffloadMode.ACK,
                startedAtMs = 0L,
            ))
            return s.begin(DeviceFamily.WHOOP5, attemptId = id, generation = generation, mayTell = true)
        }

        // Attempt 1 on UNKNOWN origin -> holds (0 ACKs) and latches UnresolvedDeclaredHold.
        assertTrue(beginSync(b10Sync))
        runBlocking {
            (listOf(metadata(MetadataType.HISTORY_START)) + records9 + events8 + companions33 + listOf(puffin54A, puffin54B, end56T1))
                .forEach { f -> b10Sync.bind(f, channel = NotifyChannel.UNKNOWN)?.let { b10Sync.ingest(it) } }
        }
        assertEquals("UNKNOWN origin must emit 0 ACKs", emptyList<String>(), b10Told)
        assertEquals("frameBroken", b10Sync.totals.firstHeldBecause)
        assertNull(b10Sync.totals.lastToldTrim)

        // Attempt 2 on W5_DATA_05 with refreshed endUnix=T2 -> clears hold, archives all 52 frames, emits 1 ACK, Block 57 passes.
        assertTrue(beginSync(b10Sync))
        runBlocking {
            (listOf(metadata(MetadataType.HISTORY_START)) + records9 + events8 + companions33 + listOf(puffin54A, puffin54B, end56T2))
                .forEach { f -> b10Sync.bind(f, channel = NotifyChannel.W5_DATA_05)?.let { b10Sync.ingest(it) } }
        }
        assertEquals("Block 56 W5_DATA_05 replay must emit 1 ACK", hex(56L), b10Told)
        assertEquals(56L, b10Sync.lastToldTrim)
        assertEquals(56L, b10Sync.totals.lastToldTrim)
        assertEquals(1, b10Sync.totals.told)
        assertEquals(52, b10Sync.totals.frames)
        assertEquals(52, b10Sync.totals.framesInRawCopy)
        assertNull(b10Sync.totals.firstHeldBecause)
        val block56Telemetry = b10Lines.last { it.startsWith("Backfill: channel-block ") }
        assertTrue(block56Telemetry, block56Telemetry.contains("declared=52 distinctTotal=52 intactNonEvent=44 intactEvents=8"))
        assertTrue(block56Telemetry, block56Telemetry.contains("broken=0 hasLost=false ackSent=true"))

        // Block 57 passes cleanly right after Block 56.
        runBlocking {
            listOf(record(101L), record(102L), paddedEnd(trim = 57L, declared = 2, unix = 1_760_000_260L))
                .forEach { f -> b10Sync.bind(f, channel = NotifyChannel.W5_DATA_05)?.let { b10Sync.ingest(it) } }
        }
        assertEquals("Block 57 passes after Block 56 clears", hex(56L, 57L), b10Told)
        assertEquals(57L, b10Sync.totals.lastToldTrim)
        assertEquals(2, b10Sync.totals.told)

        // Bonus Fix check: starting a new attempt with 0 ACKs resets totals.lastToldTrim to null (no stale trim leak).
        assertTrue(beginSync(b10Sync))
        assertEquals(0, b10Sync.totals.told)
        assertNull("new attempt with 0 ACKs must have null totals.lastToldTrim", b10Sync.totals.lastToldTrim)

        // Helper for isolated single-block cases.
        fun runSingleCase(label: String, items: List<Pair<NotifyChannel, ByteArray>>): Pair<List<String>, HistorySync.Totals> {
            val caseTold = mutableListOf<String>()
            val caseSync = HistorySync(
                deviceId = "mg-b10-$label",
                core = { HistoryCoreStandIn() },
                ledger = { ledger },
                rawCopy = InMemoryRawChunkArchive(),
                tell = { block -> caseTold += block.endData.toHexLower(); AckDisposition.SENT },
                mayTell = { true },
                generation = { generation },
                storedByCore = { _, new -> InsertCounts(hr = new["hr"] ?: 0, gravity = new["gravity"] ?: 0) },
                wallClockMs = { strapNow * 1000L },
            )
            assertTrue(beginSync(caseSync))
            runBlocking {
                items.forEach { (ch, f) -> caseSync.bind(f, channel = ch)?.let { caseSync.ingest(it) } }
            }
            return caseTold to caseSync.totals
        }

        // Positive: Puffin wrappers 53, 55 AND unknown future wrapper type 60 with unfamiliar routing on W5_DATA_05 pass.
        val (w535560Told, w535560Totals) = runSingleCase(
            "wrappers-53-55-60",
            listOf(
                NotifyChannel.W5_DATA_05 to metadata(MetadataType.HISTORY_START),
                NotifyChannel.W5_DATA_05 to record(1L),
                NotifyChannel.W5_DATA_05 to puffinWrapper(type = 53, routing = 0x0102, seq = 10),
                NotifyChannel.W5_DATA_05 to puffinWrapper(type = 55, routing = 0x0405, seq = 11),
                NotifyChannel.W5_DATA_05 to puffinWrapper(type = 60, routing = 0x0708, seq = 12),
                NotifyChannel.W5_DATA_05 to paddedEnd(trim = 70L, declared = 4, unix = 1_760_000_200L),
            ),
        )
        assertEquals("types 53, 55, and unknown 60 on W5_DATA_05 must ACK", hex(70L), w535560Told)
        assertNull(w535560Totals.firstHeldBecause)
        assertEquals(4, w535560Totals.framesInRawCopy)

        // Positive (Fix 3): stray-byte empty frame excused by core on a complete verified block does NOT prematurely latch owner.hasLost.
        val (strayTold, strayTotals) = runSingleCase(
            "stray-excused-complete",
            listOf(
                NotifyChannel.W5_DATA_05 to metadata(MetadataType.HISTORY_START),
                NotifyChannel.W5_DATA_05 to ByteArray(0),
                NotifyChannel.W5_DATA_05 to record(1L),
                NotifyChannel.W5_DATA_05 to record(2L),
                NotifyChannel.W5_DATA_05 to paddedEnd(trim = 79L, declared = 2, unix = 1_760_000_200L),
            ),
        )
        assertEquals("stray byte excused by core on complete verified block must ACK", hex(79L), strayTold)
        assertNull(strayTotals.firstHeldBecause)

        // Positive (Fix 4): console-byte drift across retries does NOT veto a hold once record anchors & declared count match!
        val driftTold = mutableListOf<String>()
        val driftCore = HistoryCoreStandIn()
        val driftSyncShared = HistorySync(
            deviceId = "mg-b10-console-drift-2",
            core = { driftCore },
            ledger = { ledger },
            rawCopy = InMemoryRawChunkArchive(),
            tell = { block -> driftTold += block.endData.toHexLower(); AckDisposition.SENT },
            mayTell = { true },
            generation = { generation },
            storedByCore = { _, new -> InsertCounts(hr = new["hr"] ?: 0, gravity = new["gravity"] ?: 0) },
            wallClockMs = { strapNow * 1000L },
        )
        assertTrue(beginSync(driftSyncShared))
        runBlocking {
            listOf(
                metadata(MetadataType.HISTORY_START),
                record(1L),
                consoleCompanion(1),
                paddedEnd(trim = 80L, declared = 3, unix = 1_760_000_100L),
            ).forEach { f -> driftSyncShared.bind(f, channel = NotifyChannel.W5_DATA_05)?.let { driftSyncShared.ingest(it) } }
        }
        assertEquals(emptyList<String>(), driftTold)
        assertTrue(beginSync(driftSyncShared))
        runBlocking {
            listOf(
                metadata(MetadataType.HISTORY_START),
                record(1L),
                consoleCompanion(99), // different console bytes than Attempt 1
                consoleCompanion(100),
                paddedEnd(trim = 80L, declared = 3, unix = 1_760_000_200L),
            ).forEach { f -> driftSyncShared.bind(f, channel = NotifyChannel.W5_DATA_05)?.let { driftSyncShared.ingest(it) } }
        }
        assertEquals("console byte drift must NOT veto replay with matching record anchors", hex(80L), driftTold)

        // Negative 1: bad CRC-32 on type-54 -> holds frameBroken, 0 ACKs.
        val badCrc32Puffin = puffin54A.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 0xFF).toByte() }
        val (badCrc32Told, badCrc32Totals) = runSingleCase(
            "bad-crc32-54",
            listOf(
                NotifyChannel.W5_DATA_05 to metadata(MetadataType.HISTORY_START),
                NotifyChannel.W5_DATA_05 to record(1L),
                NotifyChannel.W5_DATA_05 to badCrc32Puffin,
                NotifyChannel.W5_DATA_05 to paddedEnd(trim = 71L, declared = 2, unix = 1_760_000_200L),
            ),
        )
        assertEquals(emptyList<String>(), badCrc32Told)
        assertEquals("frameBroken", badCrc32Totals.firstHeldBecause)

        // Negative 2: bad CRC-16 on type-54 -> holds frameBroken, 0 ACKs.
        val badCrc16Puffin = puffin54A.copyOf().also { it[6] = (it[6].toInt() xor 0xFF).toByte() }
        val (badCrc16Told, badCrc16Totals) = runSingleCase(
            "bad-crc16-54",
            listOf(
                NotifyChannel.W5_DATA_05 to metadata(MetadataType.HISTORY_START),
                NotifyChannel.W5_DATA_05 to record(1L),
                NotifyChannel.W5_DATA_05 to badCrc16Puffin,
                NotifyChannel.W5_DATA_05 to paddedEnd(trim = 72L, declared = 2, unix = 1_760_000_200L),
            ),
        )
        assertEquals(emptyList<String>(), badCrc16Told)
        assertEquals("frameBroken", badCrc16Totals.firstHeldBecause)

        // Negative 3: unfamiliar-routing type-54 on W5_EVENT_04 -> holds frameBroken, 0 ACKs.
        val (ev04Told, ev04Totals) = runSingleCase(
            "event04-54",
            listOf(
                NotifyChannel.W5_DATA_05 to metadata(MetadataType.HISTORY_START),
                NotifyChannel.W5_DATA_05 to record(1L),
                NotifyChannel.W5_EVENT_04 to puffin54A,
                NotifyChannel.W5_DATA_05 to paddedEnd(trim = 73L, declared = 2, unix = 1_760_000_200L),
            ),
        )
        assertEquals(emptyList<String>(), ev04Told)
        assertEquals("frameBroken", ev04Totals.firstHeldBecause)

        // Negative 4: unfamiliar-routing type-54 on UNKNOWN -> holds frameBroken, 0 ACKs.
        val (unk54Told, unk54Totals) = runSingleCase(
            "unknown-54",
            listOf(
                NotifyChannel.W5_DATA_05 to metadata(MetadataType.HISTORY_START),
                NotifyChannel.W5_DATA_05 to record(1L),
                NotifyChannel.UNKNOWN to puffin54A,
                NotifyChannel.W5_DATA_05 to paddedEnd(trim = 74L, declared = 2, unix = 1_760_000_200L),
            ),
        )
        assertEquals(emptyList<String>(), unk54Told)
        assertEquals("frameBroken", unk54Totals.firstHeldBecause)

        // Negative 5: unfamiliar-routing HISTORY_END (type 49 AND MG alias type 56) -> rejected, closes 0 blocks, 0 ACKs.
        val badRoutingEnd49 = paddedEnd(trim = 75L, declared = 1, unix = 1_760_000_200L, routing = 0x0102)
        val (badEnd49Told, badEnd49Totals) = runSingleCase(
            "bad-routing-end49",
            listOf(
                NotifyChannel.W5_DATA_05 to metadata(MetadataType.HISTORY_START),
                NotifyChannel.W5_DATA_05 to record(1L),
                NotifyChannel.W5_DATA_05 to badRoutingEnd49,
            ),
        )
        assertEquals(emptyList<String>(), badEnd49Told)
        assertEquals(0, badEnd49Totals.blocks)

        val badRoutingEnd56 = sealWhoop5WithRouting(
            inner = ByteArray(24).apply {
                this[0] = 56
                this[1] = 1
                this[2] = MetadataType.HISTORY_END.rawValue.toByte()
                putU32Le(this, 3, 1_760_000_200L)
                putU32Le(this, 9, 1L)
                token(76L).copyInto(this, destinationOffset = 13)
            },
            routing = 0x0102,
        )
        val (badEnd56Told, badEnd56Totals) = runSingleCase(
            "bad-routing-end56",
            listOf(
                NotifyChannel.W5_DATA_05 to metadata(MetadataType.HISTORY_START),
                NotifyChannel.W5_DATA_05 to record(1L),
                NotifyChannel.W5_DATA_05 to badRoutingEnd56,
            ),
        )
        assertEquals(emptyList<String>(), badEnd56Told)
        assertEquals(0, badEnd56Totals.blocks)
    }

    /**
     * Build 10 V3 Blocker 4 & Blocker 9 regressions:
     * 1. Blocker 4: CRC-valid unfamiliar-routing (`0x0102`) `W5_DATA_05` type-48 event + console frame +
     *    `declared = 2` credits the event's channel origin independently of strict telemetry parsing
     *    and emits 1 ACK (`verifiedIntact == 2`, `firstHeldBecause == null`).
     * 2. Blocker 9: `HistorySync` drives `totals.stopSyncRequested` directly from `answer.stopSync`
     *    even with empty `answer.log`, and does NOT trigger on log substring when `answer.stopSync == false`.
     */
    @Test
    fun unfamiliarRoutingData05EventCreditsOriginAndExplicitStopSyncDrivesQuietExit() = runBlocking {
        fun putU32Le(dst: ByteArray, off: Int, v: Long) {
            for (i in 0..3) dst[off + i] = ((v ushr (8 * i)) and 0xFFL).toByte()
        }
        fun sealWhoop5WithRouting(inner: ByteArray, routing: Int): ByteArray {
            val length = inner.size + 4
            val head = byteArrayOf(
                0xAA.toByte(),
                1,
                (length and 0xFF).toByte(),
                ((length ushr 8) and 0xFF).toByte(),
                (routing and 0xFF).toByte(),
                ((routing ushr 8) and 0xFF).toByte(),
            )
            val crc16 = com.noop.protocol.Crc.crc16Modbus(head, 0, 6)
            val body = ByteArray(8 + inner.size + 4)
            head.copyInto(body, 0)
            body[6] = (crc16 and 0xFF).toByte()
            body[7] = ((crc16 ushr 8) and 0xFF).toByte()
            inner.copyInto(body, 8)
            val crc32 = com.noop.protocol.Crc.crc32(body, 8, 8 + inner.size)
            putU32Le(body, 8 + inner.size, crc32)
            return body
        }

        // 1. Blocker 4: unfamiliar-routing 0x0102 W5_DATA_05 type-48 event + console + declared=2 -> 1 ACK.
        val unfamiliarEvent = sealWhoop5WithRouting(
            inner = ByteArray(14).apply {
                this[0] = 48
                this[1] = 1
                this[2] = 14
                putU32Le(this, 4, 1_760_000_050L)
            },
            routing = 0x0102,
        )
        assertFalse("strict verifyFrame rejects unfamiliar routing 0x0102", Framing.verifyFrame(unfamiliarEvent, DeviceFamily.WHOOP5).ok)
        assertTrue(
            "wire-valid W5 history body check accepts CRC-valid type-48 with routing 0x0102",
            Framing.isWireValidWhoop5HistoryBodyFrame(unfamiliarEvent, DeviceFamily.WHOOP5),
        )
        val consoleFrame = SyntheticStrap.sealInner(ByteArray(16).apply { this[0] = 50; this[1] = 2 })
        val end2 = SyntheticStrap.sealInner(ByteArray(24).apply {
            this[0] = 49
            this[1] = 1
            this[2] = MetadataType.HISTORY_END.rawValue.toByte()
            putU32Le(this, 3, 1_760_000_200L)
            putU32Le(this, 9, 2L)
            token(90L).copyInto(this, 13)
        })

        val b4Told = mutableListOf<String>()
        val b4Sync = HistorySync(
            deviceId = "strap-b4",
            core = { HistoryCoreStandIn() },
            ledger = { InMemoryHistoryOffloadLedger() },
            rawCopy = InMemoryRawChunkArchive(),
            tell = { block -> b4Told += block.endData.joinToString("") { "%02x".format(it) }; AckDisposition.SENT },
            mayTell = { true },
            generation = { 1 },
            storedByCore = { _, _ -> InsertCounts() },
        )
        assertTrue(b4Sync.begin(DeviceFamily.WHOOP5, attemptId = 1L, generation = 1, mayTell = true))
        for (frame in listOf(metadata(MetadataType.HISTORY_START), unfamiliarEvent, consoleFrame, end2)) {
            b4Sync.bind(frame, channel = NotifyChannel.W5_DATA_05)?.let { b4Sync.ingest(it) }
        }
        assertEquals("unfamiliar-routing W5_DATA_05 event + console must ACK once", hex(90L), b4Told)
        assertEquals(2, b4Sync.totals.frames)
        assertNull("must not hold unfamiliar-routing W5_DATA_05 event", b4Sync.totals.firstHeldBecause)

        // 2. Blocker 9: explicit answer.stopSync=true sets stopSyncRequested with empty log;
        //    answer.stopSync=false with log substring alone does NOT set stopSyncRequested.
        suspend fun runStopSyncCase(stopFlag: Boolean, logLines: List<String>): Boolean {
            val standIn = HistoryCoreStandIn()
            val customCore = object : HistoryCore by standIn {
                override fun answer(sync: Long, block: Long): StrapBlockAnswer =
                    standIn.answer(sync, block).copy(
                        endData = null,
                        heldBecause = "frameMissed",
                        stopSync = stopFlag,
                        log = logLines,
                    )
            }
            val sync = HistorySync(
                deviceId = "strap-b9-$stopFlag",
                core = { customCore },
                ledger = { InMemoryHistoryOffloadLedger() },
                rawCopy = InMemoryRawChunkArchive(),
                tell = { AckDisposition.SENT },
                mayTell = { true },
                generation = { 1 },
                storedByCore = { _, _ -> InsertCounts() },
            )
            assertTrue(sync.begin(DeviceFamily.WHOOP5, attemptId = 1L, generation = 1, mayTell = true))
            val end1 = SyntheticStrap.sealInner(ByteArray(24).apply {
                this[0] = 49
                this[1] = 1
                this[2] = MetadataType.HISTORY_END.rawValue.toByte()
                putU32Le(this, 3, 1_760_000_200L)
                putU32Le(this, 9, 1L)
                token(91L).copyInto(this, 13)
            })
            for (frame in listOf(metadata(MetadataType.HISTORY_START), record(1L), end1)) {
                sync.bind(frame, channel = NotifyChannel.W5_DATA_05)?.let { sync.ingest(it) }
            }
            return sync.totals.stopSyncRequested
        }

        assertTrue(
            "explicit answer.stopSync=true with empty log must set stopSyncRequested",
            runStopSyncCase(stopFlag = true, logLines = emptyList()),
        )
        assertFalse(
            "log substring alone without answer.stopSync=true must not set stopSyncRequested",
            runStopSyncCase(stopFlag = false, logLines = listOf("Stopping sync retries")),
        )
    }

    private fun buildPaddedEnd36(
        trim: Long,
        declared: Long,
        unix: Long,
        subsec: Int = 0x0100,
        seq: Int = 1,
        secondWord: ByteArray = token(trim).copyOfRange(4, 8),
    ): ByteArray {
        fun putU32Le(dst: ByteArray, off: Int, v: Long) {
            for (i in 0..3) dst[off + i] = ((v ushr (8 * i)) and 0xFFL).toByte()
        }
        val inner = ByteArray(24).apply {
            this[0] = 49
            this[1] = (seq and 0xFF).toByte()
            this[2] = MetadataType.HISTORY_END.rawValue.toByte()
            putU32Le(this, 3, unix)
            this[7] = (subsec and 0xFF).toByte()
            this[8] = ((subsec ushr 8) and 0xFF).toByte()
            putU32Le(this, 9, declared)
            putU32Le(this, 13, trim)
            secondWord.copyInto(this, 17)
        }
        return SyntheticStrap.sealInner(inner)
    }

    private fun buildData05Event(kind: Int, unix: Long, seq: Int): ByteArray {
        val inner = ByteArray(14).apply {
            this[0] = 48
            this[1] = (seq and 0xFF).toByte()
            this[2] = (kind and 0xFF).toByte()
            for (i in 0..3) this[4 + i] = ((unix ushr (8 * i)) and 0xFFL).toByte()
            this[8] = (seq and 0xFF).toByte()
        }
        return SyntheticStrap.sealInner(inner)
    }

    private fun buildStructuredRange(
        trimPage: Long,
        readPage: Long = trimPage + 4L,
        writePage: Long = trimPage + 90L,
        capacityPages: Long = 131_072L,
    ) = com.noop.protocol.DataRangeReply.Result.Structured(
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
            com.noop.protocol.DataRangeReply.RangeClock(
                1_760_000_500L, 0L, com.noop.protocol.DataRangeReply.ClockValidity.VALID,
            )
        },
        backlogPages = if (writePage >= trimPage) writePage - trimPage else writePage + (capacityPages - trimPage),
        ringFault = null,
        estimatedBacklogMinutes = 10L,
        estimateBasis = com.noop.protocol.DataRangeReply.EstimateBasis.RECORD_ESTIMATE,
        padBytes = 0,
    )

    private fun buildIncidentBlockB(baseSecond: Long, endUnix: Long, trim: Long = 18L): List<ByteArray> = buildList {
        add(metadata(MetadataType.HISTORY_START))
        for (i in 0 until 30) add(record(baseSecond + i))
        add(buildData05Event(kind = 29, unix = 1_760_000_000L + baseSecond + 25L, seq = 30))
        add(buildData05Event(kind = 110, unix = 1_760_000_000L + baseSecond + 26L, seq = 31))
        for (i in 30 until 60) add(record(baseSecond + i))
        add(buildPaddedEnd36(trim = trim, declared = 62L, unix = endUnix, subsec = 0x0200, seq = 2))
    }

    /**
     * Build 12 red-before-green:
     * Two-phase covered-candidate recovery happy path:
     * Attempt 1: 60/60 submitted (END A) -> ordered `recordHostAckSubmitted` -> immediate clock-refreshed
     * empty END A -> held `frameMissed`, 0 extra `tell`, redacted `adjacentEndDiag` logged; later END -> `earlierBlockHeld`.
     * Attempt 2: fresh correlated structured range (`trimPage=14`, NOT `readPage=18`) -> 62/62 block B
     * (60 type-47 + 2 DATA_05 events at pos 30/31 kinds 29/110) -> Phase 1 -> raw archive -> Phase 2 ->
     * `tell` `SENT` -> `recordHostAckSubmitted` -> Block C + `HISTORY_COMPLETE`!
     */
    @Test
    fun coveredCandidateTwoPhaseRecoveryHappyPathAndOrderedSubmission() = runBlocking {
        val blockA = listOf(metadata(MetadataType.HISTORY_START)) +
            (1L..60L).map { record(it) } +
            listOf(buildPaddedEnd36(trim = 14L, declared = 60L, unix = 1_760_000_200L, subsec = 0x0100, seq = 1))
        val emptyRefreshedA = buildPaddedEnd36(trim = 14L, declared = 60L, unix = 1_760_000_202L, subsec = 0x0100, seq = 2)
        val emptyRefreshedA2 = buildPaddedEnd36(trim = 14L, declared = 60L, unix = 1_760_000_204L, subsec = 0x0100, seq = 3)

        assertTrue(begin())
        sync.rangeAtStart = buildStructuredRange(trimPage = 0L, readPage = 0L, writePage = 90L)
        for (f in blockA + listOf(emptyRefreshedA, emptyRefreshedA2)) {
            sync.bind(f, channel = NotifyChannel.W5_DATA_05)?.let { sync.ingest(it) }
        }
        assertEquals("only A is told in Attempt 1 (zero extra tell on held empty ENDs)", hex(14L), told)
        assertEquals("firstHeldBecause preserved as frameMissed", "frameMissed", sync.totals.firstHeldBecause)
        assertEquals("latest heldBecause reflects follow-on earlierBlockHeld", "earlierBlockHeld", sync.totals.heldBecause)
        assertTrue("covered candidate stopSync requested", sync.totals.stopSyncRequested)
        assertTrue("covered candidate hold persisted", core.hasCoveredCandidateHold)
        assertEquals("exactly 1 ordered recordHostAckSubmitted call for A", 1, core.submittedHostAcks.size)
        assertEquals(token(14L).toHexLower(), core.submittedHostAcks.single().endDataHex)
        assertTrue(core.submittedHostAcks.single().rawDurable)
        assertEquals(1L, core.submittedHostAcks.single().block)
        assertTrue("redacted adjacentEndDiag logged", lines.any { it.startsWith("Frames: adjacentEnd ") })

        // Attempt 2: fresh correlated range (`trimPage=14`, `readPage=18`, `writePage=104`, `cap=131072`) -> B recovers via 2-phase!
        told.clear()
        generation += 1
        assertTrue(begin())
        sync.rangeAtStart = buildStructuredRange(trimPage = 14L, readPage = 18L, writePage = 104L, capacityPages = 131_072L)
        assertEquals(
            "setExternalRange MUST forward trimPage (14), never readPage (18)",
            Triple(14L, 104L, 131_072L),
            core.externalRanges.last(),
        )
        val blockB = buildIncidentBlockB(baseSecond = 101L, endUnix = 1_760_000_300L, trim = 18L)
        val blockC = listOf(
            metadata(MetadataType.HISTORY_START),
            record(201L),
            record(202L),
            buildPaddedEnd36(trim = 22L, declared = 2L, unix = 1_760_000_320L, subsec = 0x0300, seq = 3),
            metadata(MetadataType.HISTORY_COMPLETE),
        )
        var completion: HistorySync.Completion? = null
        for (f in blockB + blockC) {
            sync.bind(f, channel = NotifyChannel.W5_DATA_05)?.let { ingress ->
                sync.ingest(ingress)?.let { completion = it }
            }
        }
        assertEquals("B and C acknowledged cleanly (no second A)", hex(18L, 22L), told)
        assertEquals("Phase 2 confirmCandidateRawDurable called exactly once for B", 1, core.confirmCandidateCalls.size)
        val phase2Call = core.confirmCandidateCalls.single()
        assertEquals(1L, phase2Call.block)
        assertEquals(token(18L).toHexLower(), phase2Call.endDataHex)
        assertEquals(62, phase2Call.frameCount)
        assertTrue(phase2Call.byteSize > 0L)
        assertEquals(64, phase2Call.rawSha256.length)
        assertEquals("recordHostAckSubmitted called for A, B, and C", listOf(14L, 18L, 22L).map { token(it).toHexLower() }, core.submittedHostAcks.map { it.endDataHex })
        assertFalse("persisted hold cleared after Phase 2 commit", core.hasPersistedHold)
        assertNull("no hold on recovered attempt", sync.totals.firstHeldBecause)
        assertNull(sync.totals.heldBecause)
        assertNotNull("HISTORY_COMPLETE settles cleanly", completion)
    }

    /**
     * Build 12 red-before-green:
     * Raw archive failure during Phase 1 -> Phase 2 `confirmCandidateRawDurable` is NEVER called,
     * `tell` is NEVER called, `recordHostAckSubmitted` is NEVER called, and the older covered-candidate
     * hold remains untouched so a subsequent attempt after storage recovers succeeds cleanly.
     */
    @Test
    fun coveredCandidateRawArchiveFailurePreservesHoldAndNeverCallsPhase2OrTell() = runBlocking {
        val blockA = listOf(metadata(MetadataType.HISTORY_START)) +
            (1L..60L).map { record(it) } +
            listOf(buildPaddedEnd36(trim = 14L, declared = 60L, unix = 1_760_000_200L, subsec = 0x0100, seq = 1))
        val emptyRefreshedA = buildPaddedEnd36(trim = 14L, declared = 60L, unix = 1_760_000_202L, subsec = 0x0100, seq = 2)

        assertTrue(begin())
        sync.rangeAtStart = buildStructuredRange(trimPage = 0L, readPage = 0L, writePage = 90L)
        for (f in blockA + listOf(emptyRefreshedA)) {
            sync.bind(f, channel = NotifyChannel.W5_DATA_05)?.let { sync.ingest(it) }
        }
        assertEquals(hex(14L), told)
        assertTrue(core.hasCoveredCandidateHold)

        // Attempt 2: raw archive fails on B -> Phase 2 NEVER called, 0 tells, hold preserved!
        told.clear()
        generation += 1
        rawCopy.failNext = "disk full"
        assertTrue(begin())
        sync.rangeAtStart = buildStructuredRange(trimPage = 14L, readPage = 18L, writePage = 104L)
        val blockB = buildIncidentBlockB(baseSecond = 101L, endUnix = 1_760_000_300L, trim = 18L)
        for (f in blockB) {
            sync.bind(f, channel = NotifyChannel.W5_DATA_05)?.let { sync.ingest(it) }
        }
        assertEquals("0 tells on raw archive failure", emptyList<String>(), told)
        assertEquals("Phase 2 confirmCandidateRawDurable MUST NOT be called when raw archive fails", 0, core.confirmCandidateCalls.size)
        assertEquals("no host submission recorded for failed Attempt 2", 1, core.submittedHostAcks.size)
        assertEquals("rawNotStored", sync.totals.firstHeldBecause)
        assertTrue(sync.totals.isStalled)
        assertTrue("older covered-candidate hold MUST remain untouched", core.hasCoveredCandidateHold)

        // Attempt 3: storage recovers -> fresh correlated range + B now succeeds cleanly!
        generation += 1
        assertTrue(begin())
        sync.rangeAtStart = buildStructuredRange(trimPage = 14L, readPage = 18L, writePage = 104L)
        for (f in blockB) {
            sync.bind(f, channel = NotifyChannel.W5_DATA_05)?.let { sync.ingest(it) }
        }
        assertEquals("B recovers once raw archive succeeds", hex(18L), told)
        assertEquals(1, core.confirmCandidateCalls.size)
        assertFalse(core.hasPersistedHold)
    }

    /**
     * Build 12 red-before-green:
     * `AckDisposition.TRANSPORT_DECLINED`, `REFUSED_GATE_OFF`, `REFUSED_STALE_ATTEMPT`, and peek mode
     * (`mayTell == false`) MUST NEVER call `recordHostAckSubmitted`, MUST NEVER promote an empty END
     * into a covered candidate, and MUST NEVER invoke Phase 2 `confirmCandidateRawDurable`.
     */
    @Test
    fun declinedFailedAndPeekModeNeverCallRecordHostAckSubmittedOrClearCandidate() = runBlocking {
        val blockA = listOf(metadata(MetadataType.HISTORY_START)) +
            (1L..60L).map { record(it) } +
            listOf(buildPaddedEnd36(trim = 14L, declared = 60L, unix = 1_760_000_200L, subsec = 0x0100, seq = 1))
        val emptyRefreshedA = buildPaddedEnd36(trim = 14L, declared = 60L, unix = 1_760_000_202L, subsec = 0x0100, seq = 2)

        // 1. Declined / failed dispositions never call recordHostAckSubmitted and never create a covered candidate.
        for (badDisposition in listOf(
            AckDisposition.TRANSPORT_DECLINED,
            AckDisposition.REFUSED_GATE_OFF,
            AckDisposition.REFUSED_STALE_ATTEMPT,
        )) {
            val localCore = HistoryCoreStandIn().apply { persistZeroArrivalHolds = true }
            val localTold = mutableListOf<String>()
            val localSync = HistorySync(
                deviceId = "strap-${badDisposition.wireName}",
                core = { localCore },
                ledger = { InMemoryHistoryOffloadLedger() },
                rawCopy = InMemoryRawChunkArchive(),
                tell = { block -> localTold += block.endData.toHexLower(); badDisposition },
                mayTell = { true },
                generation = { 1 },
                storedByCore = { _, _ -> InsertCounts() },
                wallClockMs = { 1_760_001_000_000L },
            )
            assertTrue(localSync.begin(DeviceFamily.WHOOP5, attemptId = 1L, generation = 1, mayTell = true))
            localSync.rangeAtStart = buildStructuredRange(trimPage = 0L, readPage = 0L, writePage = 90L)
            for (f in blockA + listOf(emptyRefreshedA)) {
                localSync.bind(f, channel = NotifyChannel.W5_DATA_05)?.let { localSync.ingest(it) }
            }
            assertEquals("tell attempted once for A", hex(14L), localTold)
            assertEquals("$badDisposition must NEVER call recordHostAckSubmitted", 0, localCore.submittedHostAcks.size)
            assertFalse("$badDisposition must NEVER create a covered candidate", localCore.hasCoveredCandidateHold)
            assertTrue("ordinary zero-arrival hold persisted instead", localCore.hasPersistedHold)
        }

        // 2. Peek mode (mayTell == false) never calls recordHostAckSubmitted AND never calls Phase 2 confirmCandidateRawDurable.
        val peekCore = HistoryCoreStandIn()
        val peekTold = mutableListOf<String>()
        var allowAck = false
        val peekSync = HistorySync(
            deviceId = "strap-peek",
            core = { peekCore },
            ledger = { InMemoryHistoryOffloadLedger() },
            rawCopy = InMemoryRawChunkArchive(),
            tell = { block -> peekTold += block.endData.toHexLower(); AckDisposition.SENT },
            mayTell = { allowAck },
            generation = { 1 },
            storedByCore = { _, _ -> InsertCounts() },
            wallClockMs = { 1_760_001_000_000L },
        )
        assertTrue(peekSync.begin(DeviceFamily.WHOOP5, attemptId = 1L, generation = 1, mayTell = false))
        peekSync.rangeAtStart = buildStructuredRange(trimPage = 0L, readPage = 0L, writePage = 90L)
        for (f in blockA + listOf(emptyRefreshedA)) {
            peekSync.bind(f, channel = NotifyChannel.W5_DATA_05)?.let { peekSync.ingest(it) }
        }
        assertEquals("peek mode never calls tell", emptyList<String>(), peekTold)
        assertEquals("peek mode never calls recordHostAckSubmitted", 0, peekCore.submittedHostAcks.size)
        assertFalse("peek mode never creates covered candidate", peekCore.hasCoveredCandidateHold)

        // Seed a valid covered candidate in ACK mode, then enter Attempt 2 in peek mode -> MUST NOT clear hold!
        allowAck = true
        assertTrue(peekSync.begin(DeviceFamily.WHOOP5, attemptId = 2L, generation = 1, mayTell = true))
        peekSync.rangeAtStart = buildStructuredRange(trimPage = 0L, readPage = 0L, writePage = 90L)
        for (f in blockA + listOf(emptyRefreshedA)) {
            peekSync.bind(f, channel = NotifyChannel.W5_DATA_05)?.let { peekSync.ingest(it) }
        }
        assertTrue("ACK mode creates valid covered candidate", peekCore.hasCoveredCandidateHold)

        peekTold.clear()
        allowAck = false
        assertTrue(peekSync.begin(DeviceFamily.WHOOP5, attemptId = 3L, generation = 1, mayTell = false))
        peekSync.rangeAtStart = buildStructuredRange(trimPage = 14L, readPage = 18L, writePage = 104L)
        val blockB = buildIncidentBlockB(baseSecond = 101L, endUnix = 1_760_000_300L, trim = 18L)
        for (f in blockB) {
            peekSync.bind(f, channel = NotifyChannel.W5_DATA_05)?.let { peekSync.ingest(it) }
        }
        assertEquals("peek mode must NOT call tell on candidate recovery", emptyList<String>(), peekTold)
        assertEquals("peek mode must NOT call Phase 2 confirmCandidateRawDurable", 0, peekCore.confirmCandidateCalls.size)
        assertTrue("peek mode preserves covered-candidate hold untouched", peekCore.hasCoveredCandidateHold)
    }

    /**
     * Build 12 red-before-green:
     * Phase 2 mismatch/refusal mints NO grant, emits 0 tells, preserves `firstHeldBecause` vs
     * `heldBecause`, keeps subsecond-only changes non-waived, preserves outer-seq exact repeats,
     * and ensures `observeLinkCachedRangeAtStart` NEVER forwards a cached range to `setExternalRange`.
     */
    @Test
    fun coveredCandidatePhase2RefusalMismatchSubsecondAndCachedRangeGuards() = runBlocking {
        val blockA = listOf(metadata(MetadataType.HISTORY_START)) +
            (1L..60L).map { record(it) } +
            listOf(buildPaddedEnd36(trim = 14L, declared = 60L, unix = 1_760_000_200L, subsec = 0x0100, seq = 1))
        // Subsecond-only change (unix unchanged, subsec 0x0100 -> 0x0101): MUST hold frameMissed (never waived!)
        // and create a covered candidate.
        val subsecOnlyA = buildPaddedEnd36(trim = 14L, declared = 60L, unix = 1_760_000_200L, subsec = 0x0101, seq = 2)

        assertTrue(begin())
        sync.rangeAtStart = buildStructuredRange(trimPage = 0L, readPage = 0L, writePage = 90L)
        for (f in blockA + listOf(subsecOnlyA)) {
            sync.bind(f, channel = NotifyChannel.W5_DATA_05)?.let { sync.ingest(it) }
        }
        assertEquals("subsecond-only empty END emits 0 extra tell", hex(14L), told)
        assertEquals("frameMissed", sync.totals.firstHeldBecause)
        assertTrue("subsecond-only clock refresh creates covered candidate", core.hasCoveredCandidateHold)

        // Attempt 2a: Phase 2 returns refusal ("earlierBlockHeld") -> 0 tells, hold preserved, firstHeldBecause preserved!
        told.clear()
        generation += 1
        core.phase2Override = { _, ans -> ans.copy(endData = null, heldBecause = "earlierBlockHeld") }
        assertTrue(begin())
        sync.rangeAtStart = buildStructuredRange(trimPage = 14L, readPage = 18L, writePage = 104L)
        val blockB = buildIncidentBlockB(baseSecond = 101L, endUnix = 1_760_000_300L, trim = 18L)
        val emptyFollowOnB = buildPaddedEnd36(trim = 18L, declared = 62L, unix = 1_760_000_302L, subsec = 0x0200, seq = 3)
        for (f in blockB + listOf(emptyFollowOnB)) {
            sync.bind(f, channel = NotifyChannel.W5_DATA_05)?.let { sync.ingest(it) }
        }
        assertEquals("Phase 2 refusal emits 0 tells", emptyList<String>(), told)
        assertEquals(1, core.confirmCandidateCalls.size)
        assertEquals("firstHeldBecause records Phase 2 refusal", "earlierBlockHeld", sync.totals.firstHeldBecause)
        assertTrue("hold preserved on Phase 2 refusal", core.hasCoveredCandidateHold)

        // Attempt 2b: Phase 2 returns mismatched endData token -> rejected fail-closed, 0 tells!
        generation += 1
        core.phase2Override = { _, ans -> ans.copy(endData = token(99L).toHexLower(), heldBecause = null) }
        assertTrue(begin())
        sync.rangeAtStart = buildStructuredRange(trimPage = 14L, readPage = 18L, writePage = 104L)
        for (f in blockB) {
            sync.bind(f, channel = NotifyChannel.W5_DATA_05)?.let { sync.ingest(it) }
        }
        assertEquals("Phase 2 token mismatch emits 0 tells", emptyList<String>(), told)
        assertEquals("no host submission on mismatched Phase 2", 1, core.submittedHostAcks.size)
        assertTrue("hold preserved on Phase 2 token mismatch", core.hasCoveredCandidateHold)

        // Attempt 3: Cached range observation NEVER calls setExternalRange!
        core.phase2Override = null
        core.externalRanges.clear()
        generation += 1
        assertTrue(begin())
        sync.observeLinkCachedRangeAtStart(buildStructuredRange(trimPage = 14L, readPage = 18L, writePage = 104L))
        assertEquals(
            "observeLinkCachedRangeAtStart must NOT call setExternalRange (only begin's -1 clear)",
            listOf(Triple(-1L, -1L, -1L)),
            core.externalRanges,
        )
        assertEquals(90L, sync.rangeAtStart?.backlogPages)
        for (f in blockB) {
            sync.bind(f, channel = NotifyChannel.W5_DATA_05)?.let { sync.ingest(it) }
        }
        assertEquals("cached-only range must NOT unlock candidate recovery", emptyList<String>(), told)
        assertEquals("frameMissed", sync.totals.firstHeldBecause)

        // Exact repeat with outer seq change only (unix & subsec unchanged) still succeeds on a clean sync!
        val seqCore = HistoryCoreStandIn()
        val seqTold = mutableListOf<String>()
        val seqSync = HistorySync(
            deviceId = "strap-seq-repeat",
            core = { seqCore },
            ledger = { InMemoryHistoryOffloadLedger() },
            rawCopy = InMemoryRawChunkArchive(),
            tell = { block -> seqTold += block.endData.toHexLower(); AckDisposition.SENT },
            mayTell = { true },
            generation = { 1 },
            storedByCore = { _, _ -> InsertCounts() },
            wallClockMs = { 1_760_001_000_000L },
        )
        assertTrue(seqSync.begin(DeviceFamily.WHOOP5, attemptId = 1L, generation = 1, mayTell = true))
        val endSeq1 = buildPaddedEnd36(trim = 30L, declared = 1L, unix = 1_760_000_400L, subsec = 0x0055, seq = 1)
        val endSeq7 = buildPaddedEnd36(trim = 30L, declared = 1L, unix = 1_760_000_400L, subsec = 0x0055, seq = 7)
        for (f in listOf(metadata(MetadataType.HISTORY_START), record(300L), endSeq1, endSeq7)) {
            seqSync.bind(f, channel = NotifyChannel.W5_DATA_05)?.let { seqSync.ingest(it) }
        }
        assertEquals("outer-seq-only repeat retains exact-repeat behavior", hex(30L, 30L), seqTold)
        assertNull(seqSync.totals.firstHeldBecause)
    }

    /**
     * Build 12 V2 Blocker 2 regression:
     * When Attempt 1 has NO fresh correlated `GET_DATA_RANGE` snapshot before Block A commits,
     * a clock-changed empty END degrades fail-closed to an ordinary hold (never a covered candidate)
     * and keeps successor B withheld on retry.
     */
    @Test
    fun coveredCandidateMissingAttempt1RangeDegradesToOrdinaryHold() = runBlocking {
        core.persistZeroArrivalHolds = true
        val blockA = listOf(metadata(MetadataType.HISTORY_START)) +
            (1L..60L).map { record(it) } +
            listOf(buildPaddedEnd36(trim = 14L, declared = 60L, unix = 1_760_000_200L, subsec = 0x0100, seq = 1))
        val emptyRefreshedA = buildPaddedEnd36(trim = 14L, declared = 60L, unix = 1_760_000_202L, subsec = 0x0100, seq = 2)

        assertTrue(begin())
        // Deliberately NO sync.rangeAtStart in Attempt 1.
        for (f in blockA + listOf(emptyRefreshedA)) {
            sync.bind(f, channel = NotifyChannel.W5_DATA_05)?.let { sync.ingest(it) }
        }
        assertEquals("A is submitted normally", hex(14L), told)
        assertEquals("frameMissed", sync.totals.firstHeldBecause)
        assertTrue("ordinary zero-arrival hold persisted", core.hasPersistedHold)
        assertFalse("missing Attempt-1 priorRange MUST NOT create a covered candidate", core.hasCoveredCandidateHold)

        told.clear()
        generation += 1
        assertTrue(begin())
        sync.rangeAtStart = buildStructuredRange(trimPage = 14L, readPage = 18L, writePage = 104L)
        val blockB = buildIncidentBlockB(baseSecond = 101L, endUnix = 1_760_000_300L, trim = 18L)
        for (f in blockB) {
            sync.bind(f, channel = NotifyChannel.W5_DATA_05)?.let { sync.ingest(it) }
        }
        assertEquals("B must remain withheld without Attempt-1 priorRange", emptyList<String>(), told)
        assertEquals("Phase 2 must not be invoked", 0, core.confirmCandidateCalls.size)
        assertEquals("frameMissed", sync.totals.firstHeldBecause)
    }

    /**
     * Build 12 V2 Blocker 4 regression:
     * A Kotlin-detected handoff/ATT loss (`frameLost()`) arriving AFTER A's submission callback
     * and BEFORE a clock-refreshed empty END propagates `noteLoss` synchronously on the ordered
     * sync stream before the empty END reaches the core, clearing `lastCoveredReceipt` so NO
     * covered candidate is persisted and B stays held.
     */
    @Test
    fun kotlinFrameLostBetweenAAndEmptyEndPropagatesNoteLossAndBlocksCandidate() = runBlocking {
        core.persistZeroArrivalHolds = true
        val blockA = listOf(metadata(MetadataType.HISTORY_START)) +
            (1L..60L).map { record(it) } +
            listOf(buildPaddedEnd36(trim = 14L, declared = 60L, unix = 1_760_000_200L, subsec = 0x0100, seq = 1))
        val emptyRefreshedA = buildPaddedEnd36(trim = 14L, declared = 60L, unix = 1_760_000_202L, subsec = 0x0100, seq = 2)

        assertTrue(begin())
        sync.rangeAtStart = buildStructuredRange(trimPage = 0L, readPage = 0L, writePage = 90L)
        for (f in blockA) {
            sync.bind(f, channel = NotifyChannel.W5_DATA_05)?.let { sync.ingest(it) }
        }
        assertEquals("A submitted before loss", hex(14L), told)
        assertEquals(1, core.submittedHostAcks.size)

        // Inject failed history handoff / failed ATT completion before the empty END arrives.
        sync.frameLost()
        sync.bind(emptyRefreshedA, channel = NotifyChannel.W5_DATA_05)?.let { sync.ingest(it) }

        assertEquals("noteLoss MUST propagate synchronously before the empty END", 1, core.notedLosses.size)
        assertFalse("loss between A and empty END MUST prevent covered-candidate creation", core.hasCoveredCandidateHold)
        assertTrue("ordinary hold persisted instead", core.hasPersistedHold)

        told.clear()
        generation += 1
        assertTrue(begin())
        sync.rangeAtStart = buildStructuredRange(trimPage = 14L, readPage = 18L, writePage = 104L)
        val blockB = buildIncidentBlockB(baseSecond = 101L, endUnix = 1_760_000_300L, trim = 18L)
        for (f in blockB) {
            sync.bind(f, channel = NotifyChannel.W5_DATA_05)?.let { sync.ingest(it) }
        }
        assertEquals("B must remain withheld after intervening Kotlin/ATT loss", emptyList<String>(), told)
        assertEquals(0, core.confirmCandidateCalls.size)
        assertEquals("frameMissed", sync.totals.firstHeldBecause)
    }

    /**
     * Build 12 V2 Blocker 6 regression:
     * Generalized two-phase hold clearance applies to ordinary exact-replay holds (e.g. short 59/60):
     * - Failing `keepRawCopy` during complete 60/60 replay NEVER invokes Phase 2, emits 0 tells,
     *   and preserves the persisted hold intact.
     * - Peek mode (`mayTell == false`) during complete 60/60 replay NEVER invokes Phase 2, emits 0
     *   tells, and preserves the persisted hold intact.
     * - Only when both `keepRawCopy` succeeds AND `mayTell == true` does Phase 2 clear the hold.
     */
    @Test
    fun ordinaryExactReplayHoldClearanceRequiresRawDurabilityAndMayTell() = runBlocking {
        val records59 = (1L..59L).map { record(it) }
        val records60 = (1L..60L).map { record(it) }
        val endA1 = buildPaddedEnd36(trim = 14L, declared = 60L, unix = 1_760_000_200L, subsec = 0x0100, seq = 1)
        val endA2 = buildPaddedEnd36(trim = 14L, declared = 60L, unix = 1_760_000_260L, subsec = 0x0100, seq = 2)

        // Attempt 1: short 59/60 block persists an ordinary hold.
        assertTrue(begin())
        for (f in listOf(metadata(MetadataType.HISTORY_START)) + records59 + listOf(endA1)) {
            sync.bind(f, channel = NotifyChannel.W5_DATA_05)?.let { sync.ingest(it) }
        }
        assertEquals(emptyList<String>(), told)
        assertEquals("frameMissed", sync.totals.firstHeldBecause)
        assertTrue("ordinary hold persisted", core.hasPersistedHold)
        assertFalse("not a covered candidate", core.hasCoveredCandidateHold)

        // Attempt 2a: exact 60/60 replay with failing raw archive -> Phase 2 NEVER called, hold preserved!
        generation += 1
        rawCopy.failNext = "disk full"
        assertTrue(begin())
        for (f in listOf(metadata(MetadataType.HISTORY_START)) + records60 + listOf(endA2)) {
            sync.bind(f, channel = NotifyChannel.W5_DATA_05)?.let { sync.ingest(it) }
        }
        assertEquals("0 tells when raw archive fails on exact replay", emptyList<String>(), told)
        assertEquals("Phase 2 MUST NOT run when raw archive fails", 0, core.confirmCandidateCalls.size)
        assertEquals("rawNotStored", sync.totals.firstHeldBecause)
        assertTrue("ordinary hold MUST stay intact after raw failure", core.hasPersistedHold)

        // Attempt 2b: exact 60/60 replay in peek mode -> Phase 2 NEVER called, hold preserved!
        generation += 1
        mayTell = false
        assertTrue(begin(mayTell = false))
        for (f in listOf(metadata(MetadataType.HISTORY_START)) + records60 + listOf(endA2)) {
            sync.bind(f, channel = NotifyChannel.W5_DATA_05)?.let { sync.ingest(it) }
        }
        assertEquals("0 tells in peek mode on exact replay", emptyList<String>(), told)
        assertEquals("Phase 2 MUST NOT run in peek mode", 0, core.confirmCandidateCalls.size)
        assertTrue("ordinary hold MUST stay intact in peek mode", core.hasPersistedHold)

        // Attempt 3: exact 60/60 replay with healthy raw archive + mayTell=true -> Phase 2 clears hold & ACKs!
        generation += 1
        mayTell = true
        assertTrue(begin(mayTell = true))
        for (f in listOf(metadata(MetadataType.HISTORY_START)) + records60 + listOf(endA2)) {
            sync.bind(f, channel = NotifyChannel.W5_DATA_05)?.let { sync.ingest(it) }
        }
        assertEquals("complete 60/60 replay ACKs once raw + mayTell succeed", hex(14L), told)
        assertEquals("Phase 2 called exactly once", 1, core.confirmCandidateCalls.size)
        assertEquals(60, core.confirmCandidateCalls.single().frameCount)
        assertFalse("ordinary hold cleared after Phase 2 commit", core.hasPersistedHold)
    }

    /**
     * Build 12 V4 opt-in manual hold-clear contract:
     * - Legacy `60/0` hold without Attempt-1 `priorRange` is detected via `hasPersistedHold`.
     * - `clearPersistedHold` refuses (`false`) while a sync attempt is active (`sync.isRunning`).
     * - Once the sync ends, `clearPersistedHold` returns `true`, clears the hold (second call
     *   returns `false`), leaves previously banked rows untouched, and allows successor `B` to drain.
     */
    @Test
    fun manualClearPersistedHoldRefusesMidSyncAndUnsticksAfterEnd() = runBlocking {
        core.persistZeroArrivalHolds = true
        val blockA = listOf(metadata(MetadataType.HISTORY_START)) +
            (1L..60L).map { record(it) } +
            listOf(buildPaddedEnd36(trim = 14L, declared = 60L, unix = 1_760_000_200L, subsec = 0x0100, seq = 1))
        val emptyRefreshedA = buildPaddedEnd36(trim = 14L, declared = 60L, unix = 1_760_000_202L, subsec = 0x0100, seq = 2)

        // Attempt 1 without Attempt-1 range -> A banks 60 records, empty refreshed A persists ordinary hold.
        assertTrue(begin())
        for (f in blockA + listOf(emptyRefreshedA)) {
            sync.bind(f, channel = NotifyChannel.W5_DATA_05)?.let { sync.ingest(it) }
        }
        assertEquals("Block A committed", hex(14L), told)
        assertEquals("frameMissed", sync.totals.firstHeldBecause)
        assertTrue("persisted hold detected", core.hasPersistedHold("strap"))
        assertFalse("must refuse clearPersistedHold while sync is active", core.clearPersistedHold("strap"))
        assertTrue("hold remains active after refused mid-sync clear", core.hasPersistedHold("strap"))
        sync.linkEnded()

        // Attempt 2: clean 62/62 successor B is blocked by legacy ordinary hold.
        told.clear()
        generation += 1
        assertTrue(begin())
        sync.rangeAtStart = buildStructuredRange(trimPage = 14L, readPage = 18L, writePage = 104L)
        val blockB = buildIncidentBlockB(baseSecond = 101L, endUnix = 1_760_000_300L, trim = 18L)
        for (f in blockB) {
            sync.bind(f, channel = NotifyChannel.W5_DATA_05)?.let { sync.ingest(it) }
        }
        assertEquals("B blocked by legacy hold before manual clear", emptyList<String>(), told)
        assertEquals("frameMissed", sync.totals.firstHeldBecause)
        assertFalse("refuse mid-sync clear during Attempt 2", core.clearPersistedHold("strap"))
        sync.linkEnded()

        // Idle after sync ended: explicit manual clear succeeds once, then idempotently returns false.
        assertTrue("explicit clear succeeds when idle", core.clearPersistedHold("strap"))
        assertFalse("persisted hold is now gone", core.hasPersistedHold("strap"))
        assertFalse("second clear returns false (no hold left)", core.clearPersistedHold("strap"))

        // Attempt 3: clean 62/62 successor B drains and ACKs cleanly.
        generation += 1
        assertTrue(begin())
        sync.rangeAtStart = buildStructuredRange(trimPage = 14L, readPage = 18L, writePage = 104L)
        for (f in blockB) {
            sync.bind(f, channel = NotifyChannel.W5_DATA_05)?.let { sync.ingest(it) }
        }
        assertEquals("B drains cleanly after explicit hold clear", hex(18L), told)
        assertNull(sync.totals.firstHeldBecause)
    }
}
