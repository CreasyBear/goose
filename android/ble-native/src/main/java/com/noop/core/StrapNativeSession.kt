package com.noop.core

/**
 * Identity token for an active application strap selection epoch.
 *
 * Distinct instances are minted on every authoritative selection commit, even when re-selecting
 * the same device ID, so reference equality (`===`) detects interleaved switches.
 */
class StrapActiveSelection internal constructor(val id: String?)

/** Identity token for the active native frame writer; a store reopen or writer switch mints a new token. */
class StrapFrameWriter internal constructor(val id: String)

data class StrapReceiptOwner(val id: String, val writer: StrapFrameWriter?)

data class StrapLiveFrameOwner(val deviceId: String, val offeredToCore: Boolean)

/**
 * Wire integer provenance codes for inbound BLE frames crossing JNI into Swift `FrameOrigin`.
 * Fail-closed default is [UNKNOWN] (`0`), which never grants historical event credit.
 */
object StrapFrameOrigin {
    const val UNKNOWN = 0
    const val DATA_CHANNEL = 1
    const val EVENT_CHANNEL = 2
    const val COMMAND_CHANNEL = 3
    const val AUX_CHANNEL = 4
}

/**
 * What the records of one history block are judged by: whether their time can be right, and what it becomes. Two
 * readers see each block, Kotlin's and the core's. A record that only one of them refuses is either stored on a wrong
 * day or kept nowhere, so the core gets the values Kotlin uses, with the block's END. Twin of Swift `HistoryBasis`.
 */
@Deprecated("Legacy frame fixture surface")
data class StrapHistoryBasis(
    /** What the strap said its clock was, and the phone's time then; null when it has not said. A guess is no answer. */
    val clockDevice: Long?,
    val clockWall: Long?,
    /** The strap's own oldest and newest record, when it has said. */
    val oldestUnix: Long?,
    val newestUnix: Long?,
    /** The time now. No record can be younger. */
    val nowUnix: Long,
    /**
     * How many frames Kotlin has kept for itself since the last START or END and not given to the core: none. Null when nobody
     * counted them, and then the core cannot say whether every frame of the block came.
     */
    val keptElsewhere: Int? = null,
    /** Wire provenance code ([StrapFrameOrigin]) for stand-in test readers sharing the 4-arg interface. */
    val originCode: Int = StrapFrameOrigin.UNKNOWN,
)

/**
 * Public scoped native strap-session surface exported by `:ble-native` (`RC-H4 Wave 2`).
 *
 * Supplies writer selection, live frame ingress, and scoped history attempt begin/frame/end/await/close
 * operations to `:ble-offload`, `:ble-control`, and `:app` BLE adapters without exposing raw JNI calls.
 */
object StrapNativeSession {
    val running: Boolean
        get() = CoreShadow.running

    val activeSelection: StrapActiveSelection
        get() = CoreShadow.activeSelection

    fun followActive(activeId: String, publishSampleIds: () -> Unit = {}) =
        CoreShadow.followActive(activeId, publishSampleIds)

    fun attributeSource(id: String, selection: StrapActiveSelection, updateBle: () -> Unit): Boolean =
        CoreShadow.attributeSource(id, selection, updateBle)

    fun family(whoop5: Boolean) = CoreShadow.family(whoop5)

    fun clock(device: Long, wall: Long) = CoreShadow.clock(device, wall)

    fun <T> withFrameWriter(block: (StrapFrameWriter?) -> T): T =
        CoreShadow.withFrameWriter(block)

    fun captureReceiptOwner(readOwner: () -> String): StrapReceiptOwner =
        CoreShadow.captureReceiptOwner(readOwner)

    fun offerLive(
        frame: ByteArray,
        receivedAtSec: Long,
        eligible: Boolean,
        receipt: StrapReceiptOwner,
        send: ((ByteArray, Long) -> Boolean)? = null,
    ): StrapLiveFrameOwner = if (send != null) {
        CoreShadow.offerLive(frame, receivedAtSec, eligible, receipt, send)
    } else {
        CoreShadow.offerLive(frame, receivedAtSec, eligible, receipt)
    }

    fun liveFrame(frame: ByteArray, receivedAtSec: Long): Boolean =
        CoreShadow.liveFrame(frame, receivedAtSec)

    fun offloadBegin(continuedAfterRows: Boolean): Boolean =
        CoreShadow.offloadBegin(continuedAfterRows)

    fun offloadFrame(frame: ByteArray) = CoreShadow.offloadFrame(frame)

    /** Starts sync [sync]. The core takes every frame of it, stores the rows, and archives what becomes no row. */
    fun syncBegin(sync: Long, whoop5: Boolean, continued: Boolean, offWrist: Boolean): Boolean =
        CoreShadow.syncBegin(sync, whoop5, continued, offWrist)

    /**
     * Supplies verified attempt-scoped `GET_DATA_RANGE` ring state (`readPointer`, `writePointer`,
     * `capacity`) to native `ShadowSession` / `Backfiller`. Pass `readPointer < 0` to clear.
     */
    fun setExternalRange(sync: Long, readPointer: Long, writePointer: Long, capacity: Long): Boolean =
        CoreShadow.setExternalRange(sync, readPointer, writePointer, capacity)

    /**
     * Hands over any history frame. [block] counts the blocks of the sync; [basis] is what an END is judged by. An empty
     * [frame] says that something came from the strap just here and became no frame.
     */
    @Deprecated("Use HistoryAdmission.receive for a live attempt")
    fun syncFrame(
        sync: Long,
        block: Long,
        frame: ByteArray,
        basis: StrapHistoryBasis,
        originCode: Int = StrapFrameOrigin.UNKNOWN,
    ): StrapFrameKind = CoreShadow.syncFrame(sync, block, frame, basis, originCode)

    /** Waits for what became of [block]. Never on the main thread. */
    @Deprecated("Use HistoryAdmission.finish for a live attempt")
    fun syncAnswer(sync: Long, block: Long, timeoutMs: Long): StrapBlockAnswer =
        CoreShadow.syncAnswer(sync, block, timeoutMs)

    /**
     * Reports ordered host confirmation that BOTH raw-archive durability (`rawDurable == true`) AND
     * BLE ACK submission (`SENT`) succeeded for `(sync, block, endData, digest)`.
     */
    fun recordHostAckSubmitted(
        sync: Long,
        block: Long,
        endData: ByteArray,
        digest: String,
        rawDurable: Boolean,
        timeoutMs: Long = 5_000L,
    ): Boolean = CoreShadow.recordHostAckSubmitted(sync, block, endData, digest, rawDurable, timeoutMs)

    /**
     * Synchronously propagates a Kotlin-side loss event into native `ShadowSession` / `Backfiller`
     * before any subsequent frame or END on [sync].
     */
    fun noteLoss(
        sync: Long,
        block: Long,
        timeoutMs: Long = 5_000L,
    ): Boolean = CoreShadow.syncNoteLoss(sync, block, timeoutMs)

    /**
     * Phase 2 of two-phase covered-candidate hold clearance: confirms provisional host raw-archive
     * durability and returns the committed `StrapBlockAnswer`. Never on the main thread.
     */
    @Deprecated("Use HistoryAdmission.confirmCandidateRawDurable for a live attempt")
    fun confirmCandidateRawDurable(
        sync: Long,
        block: Long,
        endData: ByteArray,
        digest: String,
        frameCount: Int,
        byteSize: Long,
        rawSha256: String,
        timeoutMs: Long = 10_000L,
    ): StrapBlockAnswer = CoreShadow.confirmCandidateRawDurable(
        sync, block, endData, digest, frameCount, byteSize, rawSha256, timeoutMs,
    )

    /** A live grant can only come from the writer which opened and received this attempt. */
    fun beginHistory(sync: Long, source: String, generation: Int, whoop5: Boolean,
                     continued: Boolean, offWrist: Boolean): HistoryAdmission? = withFrameWriter { writer ->
        if (writer == null || writer.id != source || !CoreShadow.syncBegin(sync, whoop5, continued, offWrist)) null
        else HistoryAdmission(sync, writer, activeSelection, generation, whoop5)
    }

    fun syncEnd(sync: Long) = CoreShadow.syncEnd(sync)

    /** Ends sync [sync] and waits for what became of all of it. Never on the main thread. */
    fun syncEnd(sync: Long, timeoutMs: Long): StrapSyncAnswer = CoreShadow.syncEnd(sync, timeoutMs)

    /** Returns `true` iff a persisted `strap_asked_*` sync hold exists for [deviceId]. Never on main thread. */
    fun hasPersistedHold(deviceId: String): Boolean = CoreShadow.hasPersistedHold(deviceId)

    /**
     * Explicitly clears a persisted `strap_asked_*` sync hold for [deviceId] after user confirmation.
     * Fails closed (`false`) when a sync is active, store is latched, or [deviceId] is blank.
     */
    fun clearPersistedHold(deviceId: String): Boolean = CoreShadow.clearPersistedHold(deviceId)

    fun flush() = CoreShadow.flush()

    fun resetTally() = CoreShadow.resetTally()
}

/**
 * Owned by one HistorySync ingestion queue.
 * Enforces both bridge handoff integrity (`answer.frames == count`) and the strap's declared wire count
 * from `HISTORY_END` against actual intact frames received, latching holdback on any loss, damage, or mismatch.
 */
class HistoryAdmission internal constructor(
    private val handle: Long,
    private val writer: StrapFrameWriter,
    private val selection: StrapActiveSelection,
    private val generation: Int,
    private val whoop5: Boolean,
) {
    private val bytes = java.security.MessageDigest.getInstance("SHA-256")
    private val encoder = java.util.Base64.getEncoder()
    private var sequence = 1L
    private var count = 0
    private var brokenCount = 0
    private val pieceIntactNonEvent = HashSet<String>()
    private val pieceEventOrigins = HashMap<String, MutableSet<Int>>()
    private val pieceEventTimestamps = HashMap<String, Long?>()
    private val pieceEventNormalizedKeys = HashMap<String, String>()
    private val pieceLiveEventKeys = HashSet<String>()
    private var pieceNewestRecordUnix: Long? = null
    private var declaredWireFrames: Long? = null
    private var pieceEndUnix: Long? = null
    private var pieceEndUnixSentinel = false
    private var endIdentity: ByteArray? = null
    private var lastAcceptedEndIdentity: ByteArray? = null
    private var sawStartSinceLastEnd = false
    private class PendingCandidateState(
        val block: Long,
        val expectedEnd: String,
        val digest: String,
        val endIdentity: ByteArray?,
    )

    private var pendingCandidate: PendingCandidateState? = null
    private var closed = false
    private var held = false

    private fun current() = StrapNativeSession.withFrameWriter {
        it === writer && StrapNativeSession.activeSelection === selection
    }

    private fun resetPiece() {
        bytes.reset()
        closed = false
        count = 0
        brokenCount = 0
        pieceIntactNonEvent.clear()
        pieceEventOrigins.clear()
        pieceEventTimestamps.clear()
        pieceEventNormalizedKeys.clear()
        pieceLiveEventKeys.clear()
        pieceNewestRecordUnix = null
        declaredWireFrames = null
        pieceEndUnix = null
        pieceEndUnixSentinel = false
        endIdentity = null
        sawStartSinceLastEnd = false
    }

    /** Forwards verified attempt-scoped `GET_DATA_RANGE` ring state to the native session, or clears with `readPointer < 0`. */
    fun setExternalRange(readPointer: Long, writePointer: Long, capacity: Long): Boolean {
        if (!current()) return false
        return CoreShadow.setExternalRange(handle, readPointer, writePointer, capacity)
    }

    fun receive(
        block: Long,
        frame: ByteArray,
        oldest: Long?,
        newest: Long?,
        now: Long,
        originCode: Int = StrapFrameOrigin.UNKNOWN,
    ): StrapFrameKind {
        if (closed || pendingCandidate != null || block != sequence || !current()) {
            held = true
            return StrapFrameKind.REFUSED
        }
        val kind = CoreShadow.syncFrame(handle, block, frame, StrapHistoryBasis(null, null, oldest, newest, now, 0), originCode)
        if (kind == StrapFrameKind.REFUSED) held = true
        // Empty frame is a stray-byte loss marker from Reassembler: StrandCore's Backfiller does not
        // append it to chunk/digest/broken and decides whether to excuse it on a complete verified block
        // or hold as frameMissed. Do NOT pollute bytes/count/brokenCount/held here — defer to CoreShadow.syncAnswer.
        if (frame.isEmpty()) return kind
        when (kind) {
            StrapFrameKind.START -> {
                pieceIntactNonEvent.clear()
                pieceEventOrigins.clear()
                pieceEventTimestamps.clear()
                pieceEventNormalizedKeys.clear()
                pieceLiveEventKeys.clear()
                pieceNewestRecordUnix = null
                sawStartSinceLastEnd = true
            }
            StrapFrameKind.RECORD -> {
                val unfamiliarUnadmittedRouting = whoop5 &&
                    frame.size >= WHOOP5_MINIMUM_FRAME_BYTES &&
                    hasUnfamiliarWhoop5Routing(frame) &&
                    !isWireValidWhoop5HistoryBodyFrame(frame, whoop5 = true, originCode = originCode)
                if (unfamiliarUnadmittedRouting) {
                    bytes.update(encoder.encode(frame))
                    bytes.update(','.code.toByte())
                    count++
                    brokenCount++
                    held = true
                } else {
                    val isEvent = isEventFrame(frame, whoop5)
                    val isLiveChannelEvent = isEvent && originCode == StrapFrameOrigin.EVENT_CHANNEL
                    if (isLiveChannelEvent) {
                        // Intact EVENT_CHANNEL (2) type-48 frames are live-channel traffic: Backfiller records
                        // only their normalized event key for cross-channel duplicate detection without adding to
                        // chunk, answer.frames, or HistoryBlockReceipt digest.
                        pieceLiveEventKeys.add(eventKey(frame, whoop5))
                    } else {
                        val encoded = encoder.encode(frame)
                        bytes.update(encoded)
                        bytes.update(','.code.toByte())
                        count++
                        val key = String(encoded, Charsets.US_ASCII)
                        if (isEvent) {
                            pieceEventOrigins.getOrPut(key) { HashSet() }.add(originCode)
                            if (!pieceEventTimestamps.containsKey(key)) {
                                pieceEventTimestamps[key] = eventUnix(frame, whoop5)
                            }
                            if (!pieceEventNormalizedKeys.containsKey(key)) {
                                pieceEventNormalizedKeys[key] = eventKey(frame, whoop5)
                            }
                        } else {
                            pieceIntactNonEvent.add(key)
                            recordUnix(frame, whoop5)?.let { recUnix ->
                                val prev = pieceNewestRecordUnix
                                if (prev == null || recUnix > prev) pieceNewestRecordUnix = recUnix
                            }
                        }
                    }
                }
            }
            StrapFrameKind.BROKEN -> {
                bytes.update(encoder.encode(frame))
                bytes.update(','.code.toByte())
                count++
                brokenCount++
                held = true
            }
            StrapFrameKind.END -> {
                closed = true
                declaredWireFrames = declaredWireFrameCount(frame, whoop5)
                pieceEndUnix = endUnix(frame, whoop5)
                pieceEndUnixSentinel = hasInvalidSentinelEndUnix(frame, whoop5)
                endIdentity = endIdentityBytes(frame, whoop5)
            }
            else -> Unit
        }
        return kind
    }

    fun finish(block: Long, timeoutMs: Long, expectedEnd: String?): HistoryOutcome {
        if (!closed || pendingCandidate != null || sequence != block || !current()) {
            held = true
            return HistoryOutcome(StrapBlockAnswer.held(StrapBlockAnswer.SYNC_OVER), null)
        }
        val answer = CoreShadow.syncAnswer(handle, block, timeoutMs)
        val counts = classifyBlockCounts(
            nonEventIntact = pieceIntactNonEvent.size.toLong(),
            eventOrigins = pieceEventOrigins,
            eventTimestamps = pieceEventTimestamps,
            newestRecordUnix = pieceNewestRecordUnix,
            endUnix = pieceEndUnix,
            liveChannelEventKeys = pieceLiveEventKeys,
            eventNormalizedKeys = pieceEventNormalizedKeys,
            endUnixIsSentinel = pieceEndUnixSentinel,
        )
        val isRepeatedEnd = !held && pieceIntactNonEvent.isEmpty() && !counts.hasNonLiveEvents &&
            brokenCount == 0 && !sawStartSinceLastEnd &&
            lastAcceptedEndIdentity != null && endIdentity != null &&
            endIdentity!!.contentEquals(lastAcceptedEndIdentity)
        val declared = if (isRepeatedEnd) null else declaredWireFrames
        val wireCountMismatch = declared != null && (counts.verifiedIntact != declared || counts.actualAll != declared)
        val brokenInBlock = brokenCount > 0
        if (answer.pendingHostRawConfirm) {
            val pendingHex = answer.pendingEndData
            val validPendingHex = pendingHex != null && pendingHex == expectedEnd &&
                pendingHex.matches(Regex("[0-9a-f]{16}"))
            val computedDigest = if (validPendingHex) {
                val endBytes = pendingHex!!.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
                bytes.digest(encoder.encode(endBytes)).joinToString("") { "%02x".format(it) }
            } else {
                null
            }
            val phase1Ok = !held &&
                answer.endData == null &&
                validPendingHex &&
                computedDigest != null &&
                answer.pendingReceiptDigest == computedDigest &&
                !answer.isStalled &&
                answer.neverCame == 0 &&
                !brokenInBlock &&
                answer.frames == count &&
                !wireCountMismatch &&
                current()
            if (phase1Ok) {
                // Hold pending state for Phase 2 confirmation WITHOUT minting HistoryGrant or advancing sequence.
                pendingCandidate = PendingCandidateState(
                    block = block,
                    expectedEnd = pendingHex!!,
                    digest = computedDigest!!,
                    endIdentity = endIdentity,
                )
                return HistoryOutcome(answer, null)
            }
            held = true
            val reason = when {
                brokenInBlock -> "frameBroken"
                wireCountMismatch || answer.neverCame != 0 -> "frameMissed"
                else -> answer.heldBecause ?: StrapBlockAnswer.SYNC_OVER
            }
            val failAnswer = answer.copy(
                endData = null,
                heldBecause = reason,
                pendingHostRawConfirm = false,
                pendingEndData = null,
                pendingReceiptDigest = null,
            )
            resetPiece()
            sequence++
            return HistoryOutcome(failAnswer, null)
        }
        val token = answer.endData
        if (token == null || token != expectedEnd || !token.matches(Regex("[0-9a-f]{16}")) ||
            answer.isStalled || answer.heldBecause != null || answer.neverCame != 0 ||
            brokenInBlock || answer.frames != count || wireCountMismatch || !current()
        ) {
            held = true
        }
        val effectiveAnswer = if (held && answer.heldBecause == null) {
            val reason = when {
                brokenInBlock -> "frameBroken"
                wireCountMismatch || answer.neverCame != 0 -> "frameMissed"
                else -> StrapBlockAnswer.SYNC_OVER
            }
            answer.copy(endData = null, heldBecause = reason)
        } else {
            answer
        }
        val grant = if (held || token == null) null else {
            lastAcceptedEndIdentity = endIdentity
            val end = token.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            val digest = bytes.digest(encoder.encode(end)).joinToString("") { "%02x".format(it) }
            HistoryGrant(handle, sequence, writer.id, generation, digest, token)
        }
        resetPiece()
        sequence++
        return HistoryOutcome(effectiveAnswer, grant)
    }

    /**
     * Phase 2 of two-phase covered-candidate hold clearance: confirms verified host raw-archive
     * durability to Swift, re-verifies the returned Phase 2 `StrapBlockAnswer`, and only then
     * mints `HistoryGrant` and advances `sequence`. Strictly one-shot and fail-closed.
     */
    fun confirmCandidateRawDurable(
        block: Long,
        endData: ByteArray,
        digest: String,
        frameCount: Int,
        byteSize: Long,
        rawSha256: String,
        timeoutMs: Long = 10_000L,
    ): HistoryOutcome {
        val pending = pendingCandidate
        pendingCandidate = null
        if (pending == null || pending.block != block || sequence != block || held || !current()) {
            held = true
            resetPiece()
            if (sequence == block) sequence++
            return HistoryOutcome(StrapBlockAnswer.held(StrapBlockAnswer.SYNC_OVER), null)
        }
        val expectedHex = endData.joinToString("") { "%02x".format(it) }
        val validInputs = endData.size == 8 &&
            expectedHex == pending.expectedEnd &&
            digest == pending.digest &&
            frameCount >= 0 &&
            byteSize >= 0L
        if (!validInputs) {
            held = true
            resetPiece()
            sequence++
            return HistoryOutcome(StrapBlockAnswer.held("rawNotStored"), null)
        }
        val phase2 = CoreShadow.confirmCandidateRawDurable(
            sync = handle,
            block = block,
            endData = endData,
            digest = digest,
            frameCount = frameCount,
            byteSize = byteSize,
            rawSha256 = rawSha256,
            timeoutMs = timeoutMs,
        )
        val token = phase2.endData
        val phase2Ok = !held &&
            !phase2.pendingHostRawConfirm &&
            token != null &&
            token == pending.expectedEnd &&
            token.matches(Regex("[0-9a-f]{16}")) &&
            phase2.heldBecause == null &&
            !phase2.isStalled &&
            phase2.neverCame == 0 &&
            phase2.frames == count &&
            current()
        val effectiveAnswer = if (phase2Ok) {
            phase2
        } else {
            held = true
            phase2.copy(
                endData = null,
                heldBecause = phase2.heldBecause ?: "rawNotStored",
                pendingHostRawConfirm = false,
                pendingEndData = null,
                pendingReceiptDigest = null,
            )
        }
        val grant = if (!phase2Ok || token == null) null else {
            lastAcceptedEndIdentity = pending.endIdentity
            HistoryGrant(handle, sequence, writer.id, generation, pending.digest, token)
        }
        resetPiece()
        sequence++
        return HistoryOutcome(effectiveAnswer, grant)
    }

    /** Abandons a Phase 1 pending candidate clearance without calling Swift, latching holdback fail-closed. */
    fun abandonPendingCandidate(block: Long) {
        val pending = pendingCandidate ?: return
        pendingCandidate = null
        held = true
        resetPiece()
        if (pending.block == block && sequence == block) {
            sequence++
        }
    }

    /**
     * Latches admission holdback and synchronously propagates a Kotlin-side loss event into native
     * `ShadowSession` / `Backfiller` before any subsequent frame or END on this attempt.
     */
    fun noteLoss(
        block: Long,
        timeoutMs: Long = 5_000L,
    ): Boolean {
        held = true
        pendingCandidate = null
        if (!current()) return false
        return CoreShadow.syncNoteLoss(handle, block, timeoutMs)
    }

    /**
     * Reports ordered host confirmation that BOTH raw-archive durability (`rawDurable == true`) AND
     * BLE ACK submission (`SENT`) succeeded for the just-authorized block [block].
     */
    fun recordHostAckSubmitted(
        block: Long,
        endData: ByteArray,
        digest: String,
        rawDurable: Boolean,
        timeoutMs: Long = 5_000L,
    ): Boolean {
        if (held || pendingCandidate != null || !current()) return false
        if (block <= 0L || block != sequence - 1L) return false
        return CoreShadow.recordHostAckSubmitted(handle, block, endData, digest, rawDurable, timeoutMs)
    }

    data class BlockFrameCounts(
        val verifiedIntact: Long,
        val actualAll: Long,
        val verifiedEvents: Int,
        val hasNonLiveEvents: Boolean,
    )

    companion object {
        val STRICT_ROUTING_REQUIRED_TYPES: Set<Int> = setOf(
            35, 36, 37, 38, // commands and responses
            40, 41, 43, 51, // live HR, steps, raw data, motion
            49, 56,         // METADATA / PUFFIN_METADATA (START / END / COMPLETE)
        )
        val PUFFIN_HISTORY_WRAPPER_TYPES: Set<Int> = setOf(53, 54, 55)
        private const val WHOOP5_MINIMUM_FRAME_BYTES = 13
        private const val WHOOP5_RAW_IMU_BUFFER_LENGTH = 1244
        private const val WHOOP5_RAW_IMU_SAMPLE_COUNT = 100
        private const val WHOOP5_RAW_IMU_TS_OFFSET = 15
        private const val WHOOP5_RAW_IMU_COUNT_A_OFFSET = 24
        private const val WHOOP5_RAW_IMU_COUNT_B_OFFSET = 630

        private fun crc16Modbus(data: ByteArray, from: Int, to: Int): Int {
            var crc = 0xFFFF
            var i = from
            while (i < to) {
                crc = crc xor (data[i].toInt() and 0xFF)
                repeat(8) {
                    crc = if ((crc and 1) == 1) (crc ushr 1) xor 0xA001 else (crc ushr 1)
                }
                i++
            }
            return crc and 0xFFFF
        }

        private fun crc32(data: ByteArray, from: Int, to: Int): Long {
            val checksum = java.util.zip.CRC32()
            checksum.update(data, from, to - from)
            return checksum.value
        }

        private fun hasUnfamiliarWhoop5Routing(frame: ByteArray): Boolean {
            if (frame.size < 6) return false
            val routing = readU16Le(frame, 4)
            return routing != 0 && routing != 1 && routing != 0x0100
        }

        /**
         * Returns `true` IFF [frame] is a wire-valid WHOOP 5/MG Format 1 non-control, non-metadata
         * historical body frame (covering `47`, `48`, `50`, `52`, `53`, `54`, `55`, and any future
         * CRC-valid auxiliary wrapper — strictly EXCLUDING [STRICT_ROUTING_REQUIRED_TYPES]) arriving
         * strictly on [StrapFrameOrigin.DATA_CHANNEL]:
         * - [whoop5] == `true` and [originCode] == [StrapFrameOrigin.DATA_CHANNEL],
         * - SOF == `0xAA`, Format == `0x01`, exact declared length >= 13 bytes,
         * - inner packet type `frame[8]` is NOT in [STRICT_ROUTING_REQUIRED_TYPES],
         * - CRC-16-Modbus header checksum matches `frame[6..7]`,
         * - zlib CRC-32 payload checksum over `frame[8 until total - 4]` matches trailer.
         *
         * Mirrors `Framing.isWireValidWhoop5HistoryBodyFrame` and Lane 1 `StrandCore` parity without
         * weakening routing enforcement for WHOOP 4, non-`DATA_CHANNEL` origins, commands/live/metadata
         * (`49`/`56`), or any CRC/length error.
         */
        fun isWireValidWhoop5HistoryBodyFrame(
            frame: ByteArray,
            whoop5: Boolean,
            originCode: Int,
        ): Boolean {
            if (!whoop5 || originCode != StrapFrameOrigin.DATA_CHANNEL) return false
            if (frame.size < WHOOP5_MINIMUM_FRAME_BYTES ||
                frame[0] != 0xAA.toByte() ||
                frame[1] != 0x01.toByte()
            ) return false
            val declaredLength = readU16Le(frame, 2)
            val total = declaredLength + 8
            if (total < WHOOP5_MINIMUM_FRAME_BYTES || total != frame.size) return false
            val rawType = frame[8].toInt() and 0xFF
            if (rawType in STRICT_ROUTING_REQUIRED_TYPES) return false
            if (crc16Modbus(frame, 0, 6) != readU16Le(frame, 6)) return false
            val payloadEnd = total - 4
            return crc32(frame, 8, payloadEnd) == readU32Le(frame, payloadEnd)
        }

        /**
         * Returns `true` IFF [frame] satisfies [isWireValidWhoop5HistoryBodyFrame] AND its inner
         * packet type is in [PUFFIN_HISTORY_WRAPPER_TYPES] (`{53, 54, 55}`).
         */
        fun isWireValidPuffinHistoryWrapper(
            frame: ByteArray,
            whoop5: Boolean,
            originCode: Int,
        ): Boolean = isWireValidWhoop5HistoryBodyFrame(frame, whoop5, originCode) &&
            (frame[8].toInt() and 0xFF) in PUFFIN_HISTORY_WRAPPER_TYPES

        private fun payloadLimit(frame: ByteArray, whoop5: Boolean): Int {
            val trailerLimit = (frame.size - 4).coerceAtLeast(0)
            val declaredLimit = if (whoop5) {
                if (frame.size >= 4) {
                    (((frame[2].toInt() and 0xFF) or ((frame[3].toInt() and 0xFF) shl 8)) + 4)
                } else 0
            } else {
                if (frame.size >= 3) {
                    (frame[1].toInt() and 0xFF) or ((frame[2].toInt() and 0xFF) shl 8)
                } else 0
            }
            return minOf(trailerLimit, declaredLimit.coerceAtLeast(0))
        }

        private fun readU16Le(frame: ByteArray, offset: Int): Int =
            (frame[offset].toInt() and 0xFF) or ((frame[offset + 1].toInt() and 0xFF) shl 8)

        private fun readU32Le(frame: ByteArray, offset: Int): Long =
            (frame[offset].toLong() and 0xFFL) or
                ((frame[offset + 1].toLong() and 0xFFL) shl 8) or
                ((frame[offset + 2].toLong() and 0xFFL) shl 16) or
                ((frame[offset + 3].toLong() and 0xFFL) shl 24)

        /**
         * Classifies distinct intact type-48 EVENT frames for declared-count enforcement (Build 10 V3 contract).
         *
         * - Pure `EVENT_CHANNEL (2)` events (`W4_EVENT_04` / `W5_EVENT_04` only) are live-channel traffic and
         *   are excluded from both [BlockFrameCounts.verifiedIntact] and [BlockFrameCounts.actualAll].
         * - Every intact `DATA_CHANNEL (1)` event (`W4_DATA_05` / `W5_DATA_05`, including recordless off-wrist
         *   blocks, post-record charging events, and caught-up live-mirrored events) receives `1:1` credit in
         *   both [BlockFrameCounts.verifiedIntact] and [BlockFrameCounts.actualAll] UNLESS either mixed with an
         *   unverified channel (`UNKNOWN`, `COMMAND_CHANNEL`, `AUX_CHANNEL`) OR `HISTORY_END` carries an invalid
         *   sentinel clock ([endUnixIsSentinel] == `true`, i.e. raw `0` or `0xFFFF_FFFF` / `UInt32.max`).
         * - Every `UNKNOWN (0)`, `COMMAND_CHANNEL (3)`, or `AUX_CHANNEL (4)` type-48 event fails closed:
         *   `0` credit in [BlockFrameCounts.verifiedIntact] and `+1` in [BlockFrameCounts.actualAll].
         */
        fun classifyBlockCounts(
            nonEventIntact: Long,
            eventOrigins: Map<String, Set<Int>>,
            eventTimestamps: Map<String, Long?>,
            newestRecordUnix: Long?,
            endUnix: Long?,
            liveChannelEventKeys: Set<String> = emptySet(),
            eventNormalizedKeys: Map<String, String> = emptyMap(),
            endUnixIsSentinel: Boolean = false,
        ): BlockFrameCounts {
            var verifiedEvents = 0
            var allNonLiveEvents = 0
            var hasNonLiveEvents = false
            for ((_, origins) in eventOrigins) {
                if (origins.isEmpty()) continue
                val onlyLiveEventChannel = origins.size == 1 && origins.first() == StrapFrameOrigin.EVENT_CHANNEL
                if (onlyLiveEventChannel) continue
                hasNonLiveEvents = true
                allNonLiveEvents += 1
                val hasUnverifiedOrigin = origins.any {
                    it != StrapFrameOrigin.DATA_CHANNEL && it != StrapFrameOrigin.EVENT_CHANNEL
                }
                if (!endUnixIsSentinel && !hasUnverifiedOrigin && StrapFrameOrigin.DATA_CHANNEL in origins) {
                    verifiedEvents += 1
                }
            }
            return BlockFrameCounts(
                verifiedIntact = nonEventIntact + verifiedEvents,
                actualAll = nonEventIntact + allNonLiveEvents,
                verifiedEvents = verifiedEvents,
                hasNonLiveEvents = hasNonLiveEvents,
            )
        }

        /**
         * Normalized key for an intact type-48 EVENT frame: payload bytes excluding framing header,
         * type byte, outer transport `seq` byte, and 4-byte CRC32 trailer. Mirrors Lane 1 `Backfiller`
         * so cross-channel duplicates between `EVENT_04` and `DATA_05` are caught even when `seq` differs.
         */
        fun eventKey(frame: ByteArray, whoop5: Boolean): String {
            val payloadStart = if (whoop5) 10 else 6
            val limit = payloadLimit(frame, whoop5)
            val slice = if (payloadStart < limit) frame.copyOfRange(payloadStart, limit) else frame
            return java.util.Base64.getEncoder().encodeToString(slice)
        }

        /**
         * Declared frame count embedded in a verified `HISTORY_END` wire frame
         * (little-endian uint32 at byte 17 on WHOOP 5/MG and byte 13 on WHOOP 4).
         * Returns null when absent, truncated before the CRC32 trailer, or zero.
         */
        fun declaredWireFrameCount(endFrame: ByteArray, whoop5: Boolean): Long? {
            val start = if (whoop5) 17 else 13
            if (payloadLimit(endFrame, whoop5) < start + 4) return null
            val value = readU32Le(endFrame, start)
            return if (value > 0L) value else null
        }

        /**
         * Strap unix timestamp embedded in a verified `HISTORY_END` wire frame
         * (little-endian uint32 at byte 11 on WHOOP 5/MG and byte 7 on WHOOP 4).
         */
        fun endUnix(endFrame: ByteArray, whoop5: Boolean): Long? {
            val start = if (whoop5) 11 else 7
            if (payloadLimit(endFrame, whoop5) < start + 4) return null
            return readU32Le(endFrame, start).takeIf { it in 1L..0xFFFF_FFFEL }
        }

        /**
         * True when a verified `HISTORY_END` carries an explicit timestamp field whose raw uint32
         * value is an invalid clock sentinel (`0` or `0xFFFF_FFFF` / `UInt32.max`).
         */
        fun hasInvalidSentinelEndUnix(endFrame: ByteArray, whoop5: Boolean): Boolean {
            val start = if (whoop5) 11 else 7
            if (payloadLimit(endFrame, whoop5) < start + 4) return false
            val raw = readU32Le(endFrame, start)
            return raw == 0L || raw == 0xFFFF_FFFFL
        }

        /**
         * Strap event timestamp embedded in a verified type-48 `EVENT` wire frame
         * (little-endian uint32 at byte 12 on WHOOP 5/MG and byte 8 on WHOOP 4).
         */
        fun eventUnix(frame: ByteArray, whoop5: Boolean): Long? {
            if (!isEventFrame(frame, whoop5)) return null
            val start = if (whoop5) 12 else 8
            if (payloadLimit(frame, whoop5) < start + 4) return null
            return readU32Le(frame, start).takeIf { it in 1L..0xFFFF_FFFEL }
        }

        /**
         * Strap record unix timestamp embedded in a verified historical record frame:
         * - Type-47 `HISTORICAL_DATA`: little-endian uint32 at byte 15 (WHOOP 5/MG) or byte 11 (WHOOP 4).
         * - Type-52 `HISTORICAL_IMU_DATA_STREAM` (WHOOP 5/MG only): exact 1,244-byte `Whoop5RawImu` shape
         *   (`countA@24 == 100`, `countB@630 == 100`, payload limit >= 1,240), `baseTs` u32 LE at byte 15.
         * Rejects `0` and `0xFFFF_FFFF` (`UInt32.max`) as invalid clock sentinels.
         */
        fun recordUnix(frame: ByteArray, whoop5: Boolean): Long? {
            val kindOffset = if (whoop5) 8 else 4
            if (frame.size <= kindOffset) return null
            return when (frame[kindOffset].toInt() and 0xFF) {
                47 -> {
                    val start = if (whoop5) 15 else 11
                    if (payloadLimit(frame, whoop5) < start + 4) null
                    else readU32Le(frame, start).takeIf { it in 1L..0xFFFF_FFFEL }
                }
                52 -> {
                    if (!whoop5 || frame.size != WHOOP5_RAW_IMU_BUFFER_LENGTH) return null
                    if (payloadLimit(frame, whoop5 = true) < WHOOP5_RAW_IMU_BUFFER_LENGTH - 4) return null
                    if (readU16Le(frame, WHOOP5_RAW_IMU_COUNT_A_OFFSET) != WHOOP5_RAW_IMU_SAMPLE_COUNT ||
                        readU16Le(frame, WHOOP5_RAW_IMU_COUNT_B_OFFSET) != WHOOP5_RAW_IMU_SAMPLE_COUNT
                    ) return null
                    readU32Le(frame, WHOOP5_RAW_IMU_TS_OFFSET).takeIf { it in 1L..0xFFFF_FFFEL }
                }
                else -> null
            }
        }

        private fun isEventFrame(frame: ByteArray, whoop5: Boolean): Boolean {
            val kindOffset = if (whoop5) 8 else 4
            return frame.size > kindOffset && (frame[kindOffset].toInt() and 0xFF) == 48
        }

        /**
         * Strap subsecond word embedded in a verified `HISTORY_END` wire frame
         * (little-endian uint16 at byte 15 on WHOOP 5/MG and byte 11 on WHOOP 4).
         */
        fun endSubsec(endFrame: ByteArray, whoop5: Boolean): Int? {
            val start = if (whoop5) 15 else 11
            if (payloadLimit(endFrame, whoop5) < start + 2) return null
            return readU16Le(endFrame, start)
        }

        /**
         * Identity slice of `HISTORY_END` (unix + subsec + declared count + 8-byte token, 18 bytes,
         * excluding outer transport seq and trailing padding) to detect exact repeated ENDs.
         */
        fun endIdentityBytes(endFrame: ByteArray, whoop5: Boolean): ByteArray? {
            val start = if (whoop5) 11 else 7
            val end = if (whoop5) 29 else 25
            if (payloadLimit(endFrame, whoop5) < end) return null
            return endFrame.copyOfRange(start, end)
        }
    }
}
