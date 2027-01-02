package com.noop.ble

import com.noop.ble.offload.EndToken
import com.noop.ble.offload.bankedHighRate
import com.noop.core.AdjacentEndDiagnostics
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
import java.security.MessageDigest

/**
 * The core's part in a sync, for the tests of the link. It judges no record: it takes every frame and answers each END with its own eight
 * bytes, unless [holds] has a reason, or something of the block got lost or came damaged. Also faithfully simulates Lane 1's
 * covered-candidate hold creation, ordered host ACK submission proof, and two-phase candidate raw-durability confirmation.
 */
internal class HistoryCoreStandIn : HistoryCore {
    data class SubmittedAckCall(
        val sync: Long,
        val block: Long,
        val endDataHex: String,
        val digest: String,
        val rawDurable: Boolean,
        val timeoutMs: Long,
    )

    data class ConfirmCandidateCall(
        val sync: Long,
        val block: Long,
        val endDataHex: String,
        val digest: String,
        val frameCount: Int,
        val byteSize: Long,
        val rawSha256: String,
        val timeoutMs: Long,
    )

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
    /** Opt-in: persist ordinary zero-arrival holds (`declared > 0, frames == 0`) without a covered candidate. */
    var persistZeroArrivalHolds = false
    /** Optional test hook to override Phase 2 (`confirmCandidateRawDurable`) verdict (e.g. simulate mismatch/refusal). */
    var phase2Override: ((ConfirmCandidateCall, StrapBlockAnswer) -> StrapBlockAnswer)? = null

    /** Every frame that was handed over, in its order. An empty one is a loss. */
    val frames = mutableListOf<ByteArray>()
    val ended = mutableListOf<Long>()
    /** External ranges forwarded via [setExternalRange] `(readPointer, writePointer, capacity)`. */
    val externalRanges = mutableListOf<Triple<Long, Long, Long>>()
    /** Ordered host ACK submission calls received via [recordHostAckSubmitted]. */
    val submittedHostAcks = mutableListOf<SubmittedAckCall>()
    /** Ordered synchronous loss notifications received via [noteLoss]. */
    val notedLosses = mutableListOf<Pair<Long, Long>>()
    /** Phase 2 hold-clearance raw-durability confirmation calls received via [confirmCandidateRawDurable]. */
    val confirmCandidateCalls = mutableListOf<ConfirmCandidateCall>()

    val hasPersistedHold: Boolean
        get() = unresolvedHoldsByFamily[family] != null

    val hasCoveredCandidateHold: Boolean
        get() = unresolvedHoldsByFamily[family]?.coveredCandidate != null

    private var running = 0L
    private var syncActive = false
    private var family = DeviceFamily.WHOOP4
    private var freshExternalRangeForAttempt: Triple<Long, Long, Long>? = null
    private var blocksAnsweredInAttempt = 0
    private var latestReceiptDigest: String? = null

    private data class EndShape(
        val tokenHex: String,
        val trimPage: Long,
        val declared: Long,
        val unix: Long,
        val subsec: Int,
        val frameLength: Int,
        val packetType: Int,
        val headerRouting: Int,
        val trailingPad: ByteArray,
    ) {
        fun isClockOnlyChangeFrom(prior: EndShape): Boolean {
            if (tokenHex != prior.tokenHex || trimPage != prior.trimPage || declared != prior.declared) return false
            if (declared <= 0L || unix !in 1L..0xFFFF_FFFEL || prior.unix !in 1L..0xFFFF_FFFEL) return false
            if (subsec == 0xFFFF || prior.subsec == 0xFFFF) return false
            if (frameLength != prior.frameLength || packetType != prior.packetType || headerRouting != prior.headerRouting) return false
            if (!trailingPad.contentEquals(prior.trailingPad)) return false
            return unix != prior.unix || subsec != prior.subsec
        }
    }

    private class StandInCoveredReceipt(
        val sync: Long,
        val block: Long,
        val digest: String,
        val endShape: EndShape,
        val priorRange: Triple<Long, Long, Long>?,
        var hostSubmitted: Boolean = false,
    )

    private data class StandInCoveredCandidate(
        val attemptSync: Long,
        val receiptDigest: String,
        val endTokenHex: String,
        val trimPage: Long,
        val declared: Long,
        val hostSubmitted: Boolean,
        val priorRange: Triple<Long, Long, Long>?,
    )

    private class StandInHold(
        val endTokenHex: String,
        val declaredFrames: Long,
        val recordAnchors: Set<String>,
        val coveredCandidate: StandInCoveredCandidate? = null,
    )

    private class PendingCandidate(
        val sync: Long,
        val block: Long,
        val tokenHex: String,
        val trimPage: Long,
        val digest: String,
        val expectedHostRawFrameCount: Int,
        val expectedHostRawByteSize: Long,
        val endIdentity: ByteArray?,
        val endShape: EndShape?,
        val freshRange: Triple<Long, Long, Long>?,
        val baseAnswer: StrapBlockAnswer,
    )

    private class Block {
        var frames = 0
        var broken = 0
        var isMissing = false
        var highRate = 0
        var sawStart = false
        val rawFrames = mutableListOf<ByteArray>()
        val layouts = sortedMapOf<String, Int>()
        val seconds = mutableListOf<Long>()
        val nonEventKeys = HashSet<String>()
        val recordAnchors = HashSet<String>()
        val eventOrigins = HashMap<String, MutableSet<Int>>()
        var declared: Long? = null
        var endUnix: Long? = null
        var endSubsec: Int? = null
        var endUnixSentinel = false
        var endIdentity: ByteArray? = null
        var endShape: EndShape? = null
        var token: EndToken? = null
    }

    private var open = Block()
    private var hasHeld = false
    private var lastAcceptedEndIdentity: ByteArray? = null
    private var lastCoveredReceipt: StandInCoveredReceipt? = null
    private var pendingCandidate: PendingCandidate? = null
    private val ends = HashMap<Long, Block>()
    private val unresolvedHoldsByFamily = HashMap<DeviceFamily, StandInHold>()
    private val b64 = java.util.Base64.getEncoder()

    override fun begin(sync: Long, whoop5: Boolean, continued: Boolean, offWrist: Boolean): Boolean {
        if (!takesSyncs) return false
        running = sync
        syncActive = true
        family = if (whoop5) DeviceFamily.WHOOP5 else DeviceFamily.WHOOP4
        open = Block()
        hasHeld = false
        lastAcceptedEndIdentity = null
        lastCoveredReceipt = null
        pendingCandidate = null
        freshExternalRangeForAttempt = null
        blocksAnsweredInAttempt = 0
        return true
    }

    override fun setExternalRange(sync: Long, readPointer: Long, writePointer: Long, capacity: Long): Boolean {
        if (sync != running) return false
        externalRanges += Triple(readPointer, writePointer, capacity)
        freshExternalRangeForAttempt = if (readPointer >= 0L && writePointer >= 0L && capacity > 0L &&
            readPointer < capacity && writePointer < capacity
        ) {
            Triple(readPointer, writePointer, capacity)
        } else {
            null
        }
        return true
    }

    override fun recordHostAckSubmitted(
        sync: Long,
        block: Long,
        endData: ByteArray,
        digest: String,
        rawDurable: Boolean,
        timeoutMs: Long,
    ): Boolean {
        val hex = endData.joinToString("") { "%02x".format(it) }
        submittedHostAcks += SubmittedAckCall(sync, block, hex, digest, rawDurable, timeoutMs)
        val covered = lastCoveredReceipt ?: return false
        if (sync != running || hasHeld || pendingCandidate != null || !rawDurable || endData.size != 8) return false
        if (open.frames > 0 || open.broken > 0 || open.isMissing || open.sawStart) return false
        if (covered.sync != sync || covered.block != block || covered.endShape.tokenHex != hex || covered.digest != digest) {
            return false
        }
        covered.hostSubmitted = true
        return true
    }

    override fun noteLoss(sync: Long, block: Long, timeoutMs: Long): Boolean {
        notedLosses += sync to block
        if (sync != running || block < 0L) return false
        open.isMissing = true
        lastCoveredReceipt = null
        pendingCandidate = null
        return true
    }

    override fun frame(sync: Long, block: Long, frame: ByteArray, basis: StrapHistoryBasis): StrapFrameKind {
        if (sync != running || !takesFrames || pendingCandidate != null) return StrapFrameKind.REFUSED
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
                open.rawFrames += frame
            }
            lastCoveredReceipt = null
            return StrapFrameKind.BROKEN
        }
        val whoop5 = family == DeviceFamily.WHOOP5
        return when (HistoryMetadata.subtype(frame, family)) {
            MetadataType.HISTORY_START.rawValue -> {
                open.nonEventKeys.clear()
                open.recordAnchors.clear()
                open.eventOrigins.clear()
                open.sawStart = true
                lastCoveredReceipt = null
                StrapFrameKind.START
            }
            MetadataType.HISTORY_COMPLETE.rawValue -> {
                lastCoveredReceipt = null
                StrapFrameKind.COMPLETE
            }
            MetadataType.HISTORY_END.rawValue -> {
                ends[block] = open.also {
                    val tok = EndToken.parse(frame, family)
                    it.token = tok
                    it.declared = HistoryAdmission.declaredWireFrameCount(frame, whoop5)
                    it.endUnix = HistoryAdmission.endUnix(frame, whoop5)
                    it.endSubsec = HistoryAdmission.endSubsec(frame, whoop5)
                    it.endUnixSentinel = HistoryAdmission.hasInvalidSentinelEndUnix(frame, whoop5)
                    it.endIdentity = HistoryAdmission.endIdentityBytes(frame, whoop5)
                    it.endShape = parseWhoop5EndShape(frame, tok, it.declared, it.endUnix, it.endSubsec)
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
                    lastCoveredReceipt = null
                    open.frames += 1
                    open.rawFrames += frame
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

    private fun parseWhoop5EndShape(
        frame: ByteArray,
        token: EndToken?,
        declared: Long?,
        unix: Long?,
        subsec: Int?,
    ): EndShape? {
        if (family != DeviceFamily.WHOOP5) return null
        if (token == null || !token.hasSecondWord || declared == null || declared <= 0L) return null
        if (unix == null || unix !in 1L..0xFFFF_FFFEL || subsec == null || subsec == 0xFFFF) return null
        if (frame.size < 33) return null
        val payloadLimit = frame.size - 4
        if (payloadLimit < 29) return null
        val routing = (frame[4].toInt() and 0xFF) or ((frame[5].toInt() and 0xFF) shl 8)
        val packetType = frame[8].toInt() and 0xFF
        val subtype = frame[10].toInt() and 0xFF
        if (subtype != MetadataType.HISTORY_END.rawValue) return null
        val trailingPad = frame.copyOfRange(29, payloadLimit)
        return EndShape(
            tokenHex = token.hex,
            trimPage = token.trim,
            declared = declared,
            unix = unix,
            subsec = subsec,
            frameLength = frame.size,
            packetType = packetType,
            headerRouting = routing,
            trailingPad = trailingPad,
        )
    }

    private fun blockDigest(rawFrames: List<ByteArray>, endBytes: ByteArray): String {
        val md = MessageDigest.getInstance("SHA-256")
        for (f in rawFrames) {
            md.update(b64.encode(f))
            md.update(','.code.toByte())
        }
        return md.digest(b64.encode(endBytes)).joinToString("") { "%02x".format(it) }
    }

    private fun read(frame: ByteArray) {
        val (layout, second) = if (family == DeviceFamily.WHOOP5) 9 to 15 else 5 to 11
        val name = "v${frame[layout].toInt() and 0xFF}"
        open.layouts[name] = (open.layouts[name] ?: 0) + 1
        open.seconds += (0..3).sumOf { (frame[second + it].toLong() and 0xFF) shl (8 * it) }
    }

    private fun candidateRangeAllows(
        candidate: StandInCoveredCandidate,
        freshRange: Triple<Long, Long, Long>?,
        incomingTrim: Long?,
    ): Boolean {
        if (freshRange == null || incomingTrim == null) return false
        val (readPtr, writePtr, cap) = freshRange
        if (cap <= 0L || readPtr !in 0L until cap || writePtr !in 0L until cap) return false
        if (readPtr != candidate.trimPage) return false
        val backlog = (writePtr - readPtr + cap) % cap
        if (backlog <= 0L || backlog >= cap / 2L) return false
        val incomingDist = (incomingTrim - readPtr + cap) % cap
        if (incomingDist !in 1L..backlog) return false
        val prior = candidate.priorRange ?: return false
        val (pRead, pWrite, pCap) = prior
        if (pCap != cap || pRead !in 0L until cap || pWrite !in 0L until cap) return false
        val aDist = (candidate.trimPage - pRead + cap) % cap
        val priorWDist = (pWrite - pRead + cap) % cap
        val freshWDist = (writePtr - pRead + cap) % cap
        if (aDist + backlog >= cap || freshWDist != aDist + backlog || freshWDist < priorWDist) return false
        return true
    }

    override fun answer(sync: Long, block: Long): StrapBlockAnswer {
        whileWaiting()
        val read = ends.remove(block) ?: return StrapBlockAnswer.held("unknownBlock")
        val isFirstBlockOfAttempt = blocksAnsweredInAttempt == 0
        blocksAnsweredInAttempt += 1
        val priorCovered = lastCoveredReceipt
        lastCoveredReceipt = null

        val counts = HistoryAdmission.classifyBlockCounts(
            nonEventIntact = read.nonEventKeys.size.toLong(),
            eventOrigins = read.eventOrigins,
            eventTimestamps = emptyMap(),
            newestRecordUnix = null,
            endUnix = read.endUnix,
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

        var adjacentDiag: AdjacentEndDiagnostics? = null
        var proposedCandidate: StandInCoveredCandidate? = null
        if (!isRepeatedAccepted && family == DeviceFamily.WHOOP5 && priorCovered != null && read.endShape != null) {
            val clockOnly = read.endShape!!.isClockOnlyChangeFrom(priorCovered.endShape)
            val emptyClean = read.frames == 0 && read.broken == 0 && !read.isMissing && !read.sawStart
            val receiptMatches = latestReceiptDigest != null && latestReceiptDigest == priorCovered.digest
            adjacentDiag = AdjacentEndDiagnostics(
                fullTokenEqual = read.endShape!!.tokenHex == priorCovered.endShape.tokenHex,
                secondsEqual = read.endShape!!.unix == priorCovered.endShape.unix,
                subsecondEqual = read.endShape!!.subsec == priorCovered.endShape.subsec,
                declarationEqual = read.endShape!!.declared == priorCovered.endShape.declared,
                startSinceAccepted = read.sawStart,
                bodySinceAccepted = read.frames > 0,
                lossSinceAccepted = read.isMissing || read.broken > 0,
                receiptMatched = receiptMatches,
                hostSubmitted = priorCovered.hostSubmitted,
                rangeEligible = false,
            )
            if (priorHold == null && emptyClean && clockOnly && priorCovered.hostSubmitted &&
                priorCovered.priorRange != null && receiptMatches
            ) {
                proposedCandidate = StandInCoveredCandidate(
                    attemptSync = sync,
                    receiptDigest = priorCovered.digest,
                    endTokenHex = priorCovered.endShape.tokenHex,
                    trimPage = priorCovered.endShape.trimPage,
                    declared = priorCovered.endShape.declared,
                    hostSubmitted = true,
                    priorRange = priorCovered.priorRange,
                )
            }
        }

        var clearPriorHold = false
        var clearViaCandidatePhase1 = false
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
            val candidate = priorHold.coveredCandidate
            val candidateReceiptOk = candidate != null &&
                latestReceiptDigest != null &&
                latestReceiptDigest == candidate.receiptDigest
            val candidateRangeOk = candidate != null &&
                candidateRangeAllows(candidate, freshExternalRangeForAttempt, read.token?.trim)
            val candidateClearOk = family == DeviceFamily.WHOOP5 &&
                isFirstBlockOfAttempt &&
                candidate != null &&
                sync != candidate.attemptSync &&
                priorHold.recordAnchors.isEmpty() &&
                candidate.hostSubmitted &&
                candidateReceiptOk &&
                candidateRangeOk &&
                locallyClean &&
                currentDeclared != null && currentDeclared > 0L &&
                read.frames > 0 &&
                !read.endUnixSentinel &&
                read.endUnix != null &&
                read.endSubsec != null &&
                read.endSubsec != 0xFFFF
            if (candidate != null) {
                adjacentDiag = AdjacentEndDiagnostics(
                    fullTokenEqual = currentHex == candidate.endTokenHex,
                    secondsEqual = false,
                    subsecondEqual = false,
                    declarationEqual = currentDeclared == candidate.declared,
                    startSinceAccepted = read.sawStart,
                    bodySinceAccepted = read.frames > 0,
                    lossSinceAccepted = read.isMissing || read.broken > 0,
                    receiptMatched = candidateReceiptOk,
                    hostSubmitted = candidate.hostSubmitted,
                    rangeEligible = candidateRangeOk,
                )
            }
            when {
                locallyClean && (sameBlock || supersetCut) -> clearPriorHold = true
                candidateClearOk -> clearViaCandidatePhase1 = true
                else -> blockedByPriorHold = true
            }
        }

        val possible = read.seconds.filter(isPossible)
        val rows = if (possible.isEmpty()) emptyMap() else mapOf("hr" to possible.size, "gravity" to possible.size)
        val leftOut = mapOf("failedCheck" to read.broken, "impossibleDate" to read.seconds.size - possible.size)

        val forcedHold = holds.removeFirstOrNull()
        // Blocker 6 (V4 parity): generalized Phase 1/2 hold clearance for ALL persisted holds
        // (covered-candidate recovery AND ordinary exact-replay / superset clearances).
        if (forcedHold == null && (clearPriorHold || clearViaCandidatePhase1) && read.token != null &&
            (!clearViaCandidatePhase1 || freshExternalRangeForAttempt != null)
        ) {
            val tok = read.token!!
            val digest = blockDigest(read.rawFrames, tok.rawBytes)
            val hostRawFrames = read.rawFrames.filter { !(family == DeviceFamily.WHOOP5 && bankedHighRate(it)) }
            val expectedHostRawCount = hostRawFrames.size
            val expectedHostRawBytes = hostRawFrames.sumOf { it.size.toLong() }
            val baseAnswer = StrapBlockAnswer(
                endData = null,
                heldBecause = "rawNotStored",
                frames = read.frames,
                records = possible.size,
                layouts = read.layouts,
                readRows = rows,
                leftOut = leftOut.filterValues { it > 0 },
                oldestSec = possible.minOrNull(),
                newestSec = possible.maxOrNull(),
                newRows = rows,
                highRate = read.highRate,
                isStalled = false,
                stopSync = false,
                pendingHostRawConfirm = true,
                pendingEndData = tok.hex,
                pendingReceiptDigest = digest,
                adjacentEndDiag = adjacentDiag,
            )
            pendingCandidate = PendingCandidate(
                sync = sync,
                block = block,
                tokenHex = tok.hex,
                trimPage = tok.trim,
                digest = digest,
                expectedHostRawFrameCount = expectedHostRawCount,
                expectedHostRawByteSize = expectedHostRawBytes,
                endIdentity = read.endIdentity,
                endShape = read.endShape,
                freshRange = freshExternalRangeForAttempt,
                baseAnswer = baseAnswer,
            )
            return baseAnswer
        }

        val held = forcedHold ?: when {
            read.token?.hasSecondWord != true -> "shortEnd"
            hasHeld -> "earlierBlockHeld"
            read.broken > 0 -> "frameBroken"
            (read.isMissing && !strayExcused) || countMismatch || blockedByPriorHold -> "frameMissed"
            else -> null
        }.also { hasHeld = hasHeld || it != null }

        if (clearPriorHold && held == null) {
            unresolvedHoldsByFamily.remove(family)
        } else if (held != null && (countMismatch || read.broken > 0 || (read.isMissing && !strayExcused)) &&
            currentDeclared != null && read.token != null &&
            (read.frames > 0 || proposedCandidate != null || persistZeroArrivalHolds)
        ) {
            val partialAnchors = if (counts.actualAll <= currentDeclared) read.recordAnchors else emptySet()
            if (priorHold == null) {
                unresolvedHoldsByFamily[family] = StandInHold(
                    endTokenHex = read.token!!.hex,
                    declaredFrames = currentDeclared,
                    recordAnchors = HashSet(partialAnchors),
                    coveredCandidate = proposedCandidate,
                )
            } else if (partialAnchors.isNotEmpty() &&
                read.token!!.hex == priorHold.endTokenHex && currentDeclared == priorHold.declaredFrames
            ) {
                unresolvedHoldsByFamily[family] = StandInHold(
                    endTokenHex = priorHold.endTokenHex,
                    declaredFrames = priorHold.declaredFrames,
                    recordAnchors = priorHold.recordAnchors + partialAnchors,
                    coveredCandidate = null,
                )
            }
        }
        if (held == null && read.token != null) {
            if (read.endIdentity != null) lastAcceptedEndIdentity = read.endIdentity
            if (!isRepeatedAccepted && read.frames > 0) {
                val digest = blockDigest(read.rawFrames, read.token!!.rawBytes)
                latestReceiptDigest = digest
                val priorRange = freshExternalRangeForAttempt
                if (priorRange != null) {
                    read.endShape?.let { shape ->
                        lastCoveredReceipt = StandInCoveredReceipt(
                            sync = sync,
                            block = block,
                            digest = digest,
                            endShape = shape,
                            priorRange = priorRange,
                            hostSubmitted = false,
                        )
                    }
                }
            }
        }
        val explicitStopSync = stopSyncNext.also { stopSyncNext = false } || blockedByPriorHold || proposedCandidate != null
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
            adjacentEndDiag = adjacentDiag,
        )
    }

    override fun confirmCandidateRawDurable(
        sync: Long,
        block: Long,
        endData: ByteArray,
        digest: String,
        frameCount: Int,
        byteSize: Long,
        rawSha256: String,
        timeoutMs: Long,
    ): StrapBlockAnswer {
        val hex = endData.joinToString("") { "%02x".format(it) }
        val call = ConfirmCandidateCall(sync, block, hex, digest, frameCount, byteSize, rawSha256, timeoutMs)
        confirmCandidateCalls += call
        val pending = pendingCandidate
        pendingCandidate = null
        if (pending == null) {
            hasHeld = true
            return StrapBlockAnswer.held("unknownBlock")
        }
        val validSha = (pending.expectedHostRawFrameCount == 0 && pending.expectedHostRawByteSize == 0L && rawSha256.isEmpty()) ||
            (rawSha256.length == 64 && rawSha256.all { it in '0'..'9' || it in 'a'..'f' })
        val valid = !hasHeld &&
            sync == running &&
            pending.sync == sync &&
            pending.block == block &&
            endData.size == 8 &&
            hex == pending.tokenHex &&
            digest == pending.digest &&
            frameCount == pending.expectedHostRawFrameCount &&
            byteSize == pending.expectedHostRawByteSize &&
            validSha
        val computed = if (valid) {
            pending.baseAnswer.copy(
                endData = pending.tokenHex,
                heldBecause = null,
                pendingHostRawConfirm = false,
                pendingEndData = null,
                pendingReceiptDigest = null,
            )
        } else {
            hasHeld = true
            pending.baseAnswer.copy(
                endData = null,
                heldBecause = "rawNotStored",
                pendingHostRawConfirm = false,
                pendingEndData = null,
                pendingReceiptDigest = null,
            )
        }
        val finalAnswer = phase2Override?.invoke(call, computed) ?: computed
        if (finalAnswer.endData == pending.tokenHex && finalAnswer.heldBecause == null && !finalAnswer.isStalled && !finalAnswer.pendingHostRawConfirm) {
            unresolvedHoldsByFamily.remove(family)
            latestReceiptDigest = pending.digest
            if (pending.endIdentity != null) lastAcceptedEndIdentity = pending.endIdentity
            val priorRange = pending.freshRange
            if (priorRange != null) {
                pending.endShape?.let { shape ->
                    lastCoveredReceipt = StandInCoveredReceipt(
                        sync = sync,
                        block = block,
                        digest = pending.digest,
                        endShape = shape,
                        priorRange = priorRange,
                        hostSubmitted = false,
                    )
                }
            }
        } else {
            hasHeld = true
        }
        return finalAnswer
    }

    override fun end(sync: Long): StrapSyncAnswer {
        ended += sync
        if (sync == running) syncActive = false
        return StrapSyncAnswer(holdsBack = holdsBack, note = note)
    }

    override fun hasPersistedHold(deviceId: String): Boolean =
        deviceId.isNotBlank() && unresolvedHoldsByFamily.isNotEmpty()

    override fun clearPersistedHold(deviceId: String): Boolean {
        if (deviceId.isBlank() || syncActive || unresolvedHoldsByFamily.isEmpty()) return false
        unresolvedHoldsByFamily.clear()
        pendingCandidate = null
        return true
    }
}

/** One frame, as the queue of the link hands it over. */
internal suspend fun HistorySync.give(frame: ByteArray) { bind(frame)?.let { ingest(it) } }
