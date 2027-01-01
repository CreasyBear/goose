package com.noop.ble

import com.noop.ble.offload.EndToken
import com.noop.ble.offload.bankedHighRate
import com.noop.core.HistoryAdmission
import com.noop.core.StrapBlockAnswer
import com.noop.core.StrapFrameKind
import com.noop.core.StrapFrameOrigin
import com.noop.core.StrapHistoryBasis
import com.noop.core.StrapSyncAnswer
import com.noop.protocol.DeviceFamily
import com.noop.protocol.Framing
import com.noop.protocol.HistoryMetadata
import com.noop.protocol.MetadataType
import com.noop.protocol.PacketType

/**
 * The core's part in a sync, for the tests of the link. It judges no record: it takes every frame and answers each END with its own eight
 * bytes, unless [holds] has a reason, or something of the block got lost or came damaged. What the core really does with a block, and that
 * it asks for a damaged one only once more, has its tests in the core (`StrapSyncTests.swift`, `StrapFrameCountTests.swift`).
 */
internal class HistoryCoreStandIn : HistoryCore {
    override var isReady = true
    /** False for a core that does not take the sync. */
    var takesSyncs = true
    /** False for a core that takes no frame any more. */
    var takesFrames = true
    /** Why the next blocks are held, one after another. */
    val holds = ArrayDeque<String>()
    /** Whether a record of this second has a time that can be right. */
    var isPossible: (Long) -> Boolean = { true }
    /** Runs while the phone waits for an answer. */
    var whileWaiting: () -> Unit = {}
    /** Whether something is still to come from the strap when it says that it is done. */
    var holdsBack = false
    /** What it says about a whole sync for the page. */
    var note: String? = null
    /** Forces `stopSync = true` on the next [answer] call for explicit-flag tests. */
    var stopSyncNext = false

    /** Every frame that was handed over, in its order. An empty one is a loss. */
    val frames = mutableListOf<ByteArray>()
    val ended = mutableListOf<Long>()
    /** External ranges forwarded via [setExternalRange] `(readPointer, writePointer, capacity)`. */
    val externalRanges = mutableListOf<Triple<Long, Long, Long>>()

    private var running = 0L
    private var family = DeviceFamily.WHOOP4
    private class StandInHold(
        val endTokenHex: String,
        val declaredFrames: Long,
        val recordAnchors: Set<String>,
    )
    private class Block {
        var frames = 0
        var broken = 0
        var isMissing = false
        var highRate = 0
        var sawStart = false
        val layouts = sortedMapOf<String, Int>()
        val seconds = mutableListOf<Long>()
        val nonEventKeys = HashSet<String>()
        val recordAnchors = HashSet<String>()
        val eventOrigins = HashMap<String, MutableSet<Int>>()
        var declared: Long? = null
        var endUnixSentinel = false
        var endIdentity: ByteArray? = null
        var token: EndToken? = null
    }
    private var open = Block()
    private var hasHeld = false
    private var lastAcceptedEndIdentity: ByteArray? = null
    private val ends = HashMap<Long, Block>()
    private val unresolvedHoldsByFamily = HashMap<DeviceFamily, StandInHold>()
    private val b64 = java.util.Base64.getEncoder()

    override fun begin(sync: Long, whoop5: Boolean, continued: Boolean, offWrist: Boolean): Boolean {
        if (!takesSyncs) return false
        running = sync
        family = if (whoop5) DeviceFamily.WHOOP5 else DeviceFamily.WHOOP4
        open = Block()
        hasHeld = false
        lastAcceptedEndIdentity = null
        return true
    }

    override fun setExternalRange(sync: Long, readPointer: Long, writePointer: Long, capacity: Long): Boolean {
        if (sync != running) return false
        externalRanges += Triple(readPointer, writePointer, capacity)
        return true
    }

    override fun frame(sync: Long, block: Long, frame: ByteArray, basis: StrapHistoryBasis): StrapFrameKind {
        if (sync != running || !takesFrames) return StrapFrameKind.REFUSED
        frames += frame
        val check = Framing.verifyFrame(frame, family)
        val isAdmittedWhoop5Body = !check.ok &&
            family == DeviceFamily.WHOOP5 &&
            basis.originCode == StrapFrameOrigin.DATA_CHANNEL &&
            Framing.isWireValidWhoop5HistoryBodyFrame(frame, family)
        if (!check.ok && !isAdmittedWhoop5Body) {
            if (frame.isEmpty()) open.isMissing = true else {
                open.frames += 1
                open.broken += 1
            }
            return StrapFrameKind.BROKEN
        }
        val whoop5 = family == DeviceFamily.WHOOP5
        return when (HistoryMetadata.subtype(frame, family)) {
            MetadataType.HISTORY_START.rawValue -> {
                open.nonEventKeys.clear()
                open.recordAnchors.clear()
                open.eventOrigins.clear()
                open.sawStart = true
                StrapFrameKind.START
            }
            MetadataType.HISTORY_COMPLETE.rawValue -> StrapFrameKind.COMPLETE
            MetadataType.HISTORY_END.rawValue -> {
                ends[block] = open.also {
                    it.token = EndToken.parse(frame, family)
                    it.declared = HistoryAdmission.declaredWireFrameCount(frame, whoop5)
                    it.endUnixSentinel = HistoryAdmission.hasInvalidSentinelEndUnix(frame, whoop5)
                    it.endIdentity = HistoryAdmission.endIdentityBytes(frame, whoop5)
                }
                check(basis.keptElsewhere == 0) { "the core gets every frame" }
                open = Block()
                StrapFrameKind.END
            }
            else -> StrapFrameKind.RECORD.also {
                val rawType = HistoryMetadata.rawType(frame, family)
                val isEvent = rawType == PacketType.EVENT.rawValue
                val isLiveChannelEvent = isEvent && basis.originCode == StrapFrameOrigin.EVENT_CHANNEL
                if (!isLiveChannelEvent) {
                    open.frames += 1
                    val key = b64.encodeToString(frame)
                    if (isEvent) {
                        open.eventOrigins.getOrPut(key) { HashSet() }.add(basis.originCode)
                    } else {
                        open.nonEventKeys.add(key)
                        if (rawType == PacketType.HISTORICAL_DATA.rawValue ||
                            (whoop5 && rawType == PacketType.HISTORICAL_IMU_DATA_STREAM.rawValue)
                        ) {
                            open.recordAnchors.add(key)
                        }
                    }
                    when {
                        whoop5 && bankedHighRate(frame) -> open.highRate += 1
                        rawType == PacketType.HISTORICAL_DATA.rawValue -> read(frame)
                    }
                }
            }
        }
    }

    private fun read(frame: ByteArray) {
        val (layout, second) = if (family == DeviceFamily.WHOOP5) 9 to 15 else 5 to 11
        val name = "v${frame[layout].toInt() and 0xFF}"
        open.layouts[name] = (open.layouts[name] ?: 0) + 1
        open.seconds += (0..3).sumOf { (frame[second + it].toLong() and 0xFF) shl (8 * it) }
    }

    override fun answer(sync: Long, block: Long): StrapBlockAnswer {
        whileWaiting()
        val read = ends.remove(block) ?: return StrapBlockAnswer.held("unknownBlock")
        val counts = HistoryAdmission.classifyBlockCounts(
            nonEventIntact = read.nonEventKeys.size.toLong(),
            eventOrigins = read.eventOrigins,
            eventTimestamps = emptyMap(),
            newestRecordUnix = null,
            endUnix = null,
            endUnixIsSentinel = read.endUnixSentinel,
        )
        val isRepeatedAccepted = !hasHeld && read.nonEventKeys.isEmpty() && !counts.hasNonLiveEvents &&
            read.broken == 0 && !read.sawStart && lastAcceptedEndIdentity != null &&
            read.endIdentity != null && read.endIdentity!!.contentEquals(lastAcceptedEndIdentity)
        val currentDeclared = if (isRepeatedAccepted) null else read.declared
        val countMismatch = currentDeclared != null &&
            (counts.verifiedIntact != currentDeclared || counts.actualAll != currentDeclared)
        val priorHold = unresolvedHoldsByFamily[family]
        val strayExcused = read.isMissing && currentDeclared != null && read.broken == 0 &&
            !countMismatch && !hasHeld && priorHold == null
        var clearPriorHold = false
        var blockedByPriorHold = false
        if (priorHold != null && !isRepeatedAccepted) {
            val locallyClean = !countMismatch && read.broken == 0 && (!read.isMissing || strayExcused) &&
                !hasHeld && read.token?.hasSecondWord == true
            val coversAnchors = priorHold.recordAnchors.all { it in read.recordAnchors }
            val currentHex = read.token?.hex
            val sameBlock = currentHex != null && currentHex == priorHold.endTokenHex &&
                currentDeclared == priorHold.declaredFrames &&
                counts.verifiedIntact >= priorHold.declaredFrames && coversAnchors
            val supersetCut = currentHex != null && currentHex != priorHold.endTokenHex &&
                priorHold.recordAnchors.isNotEmpty() && coversAnchors &&
                currentDeclared != null && currentDeclared >= priorHold.declaredFrames &&
                counts.verifiedIntact >= priorHold.declaredFrames
            if (locallyClean && (sameBlock || supersetCut)) {
                clearPriorHold = true
            } else {
                blockedByPriorHold = true
            }
        }
        val held = holds.removeFirstOrNull() ?: when {
            read.token?.hasSecondWord != true -> "shortEnd"
            hasHeld -> "earlierBlockHeld"
            read.broken > 0 -> "frameBroken"
            (read.isMissing && !strayExcused) || countMismatch || blockedByPriorHold -> "frameMissed"
            else -> null
        }.also { hasHeld = hasHeld || it != null }
        if (clearPriorHold && held == null) {
            unresolvedHoldsByFamily.remove(family)
        } else if (held != null && (countMismatch || read.broken > 0 || (read.isMissing && !strayExcused)) &&
            currentDeclared != null && read.frames > 0 && read.token != null
        ) {
            val partialAnchors = if (counts.actualAll <= currentDeclared) read.recordAnchors else emptySet()
            if (priorHold == null) {
                unresolvedHoldsByFamily[family] = StandInHold(read.token!!.hex, currentDeclared, HashSet(partialAnchors))
            } else if (partialAnchors.isNotEmpty() &&
                read.token!!.hex == priorHold.endTokenHex && currentDeclared == priorHold.declaredFrames
            ) {
                unresolvedHoldsByFamily[family] = StandInHold(
                    priorHold.endTokenHex,
                    priorHold.declaredFrames,
                    priorHold.recordAnchors + partialAnchors,
                )
            }
        }
        if (held == null && read.endIdentity != null) {
            lastAcceptedEndIdentity = read.endIdentity
        }
        val possible = read.seconds.filter(isPossible)
        val rows = if (possible.isEmpty()) emptyMap() else mapOf("hr" to possible.size, "gravity" to possible.size)
        val leftOut = mapOf("failedCheck" to read.broken, "impossibleDate" to read.seconds.size - possible.size)
        val explicitStopSync = stopSyncNext.also { stopSyncNext = false } || blockedByPriorHold
        return StrapBlockAnswer(
            endData = if (held == null) checkNotNull(read.token).hex else null,
            heldBecause = held,
            frames = read.frames,
            records = possible.size,
            layouts = read.layouts,
            readRows = rows,
            leftOut = leftOut.filterValues { it > 0 },
            oldestSec = possible.minOrNull(),
            newestSec = possible.maxOrNull(),
            newRows = rows,
            highRate = read.highRate,
            isStalled = held == "rowsNotStored" || held == StrapBlockAnswer.NO_ANSWER,
            stopSync = explicitStopSync,
        )
    }

    override fun end(sync: Long): StrapSyncAnswer {
        ended += sync
        return StrapSyncAnswer(holdsBack = holdsBack, note = note)
    }
}

/** One frame, as the queue of the link hands it over. */
internal suspend fun HistorySync.give(frame: ByteArray) { bind(frame)?.let { ingest(it) } }
