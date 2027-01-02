package com.noop.ble

import com.noop.ble.offload.AckDisposition
import com.noop.ble.offload.EndToken
import com.noop.ble.offload.EventObservePhase
import com.noop.ble.offload.HistoryAttemptIdentity
import com.noop.ble.offload.HistoryChannelTelemetry
import com.noop.ble.offload.HistoryController
import com.noop.ble.offload.HistoryOffloadLedger
import com.noop.ble.offload.NotifyChannel
import com.noop.ble.offload.OffloadAttemptFinish
import com.noop.ble.offload.OffloadChunkRow
import com.noop.ble.offload.OffloadEnd
import com.noop.ble.offload.OffloadEndClassifier
import com.noop.ble.offload.OffloadEndTracker
import com.noop.ble.offload.RawArchiveReceipt
import com.noop.ble.offload.RawArchiveResult
import com.noop.ble.offload.RawChunkArchiveSink
import com.noop.ble.offload.ToldBlock
import com.noop.ble.offload.bankedHighRate
import com.noop.core.CoreRuntime
import com.noop.core.HistoryAdmission
import com.noop.core.StrapActiveSelection
import com.noop.core.StrapBlockAnswer
import com.noop.core.StrapFrameKind
import com.noop.core.StrapFrameOrigin
import com.noop.core.StrapFrameWriter
import com.noop.core.StrapHistoryBasis
import com.noop.core.StrapNativeSession
import com.noop.core.StrapReceiptOwner
import com.noop.core.StrapSyncAnswer
import com.noop.core.runCatchingCancellable
import com.noop.data.InsertCounts
import com.noop.data.raw.RawBatchMeta
import com.noop.data.raw.RawOutboxCodec
import com.noop.protocol.DataRangeReply
import com.noop.protocol.DeviceFamily
import com.noop.protocol.Framing
import com.noop.protocol.HistoryMetadata
import com.noop.protocol.PacketType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** What a sync asks of the core. A test gives its own answers here. */
internal sealed interface TimeEvidence {
    data class Known(val strapSecond: Long) : TimeEvidence
    object Unknown : TimeEvidence
}

internal data class HistoryObservation(
    val source: String, val generation: Int, val time: TimeEvidence, val arrivalMs: Long, val raw: Boolean,
)

internal interface HistoryCore {
    /** False while the core has no store open. Nobody could store anything then, so no sync is begun. */
    val isReady: Boolean

    fun begin(sync: Long, whoop5: Boolean, continued: Boolean, offWrist: Boolean): Boolean
    fun setExternalRange(sync: Long, readPointer: Long, writePointer: Long, capacity: Long): Boolean = false
    fun frame(sync: Long, block: Long, frame: ByteArray, basis: StrapHistoryBasis): StrapFrameKind

    /** Waits for what became of [block]. */
    fun answer(sync: Long, block: Long): StrapBlockAnswer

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
    ): Boolean = false

    /**
     * Synchronously propagates a Kotlin-side stream/handoff/ATT loss event to the core in arrival
     * order BEFORE any subsequent frame or END on [sync].
     */
    fun noteLoss(
        sync: Long,
        block: Long,
        timeoutMs: Long = 5_000L,
    ): Boolean = false

    /**
     * Phase 2 of two-phase hold clearance: confirms verified provisional host raw-archive durability
     * and returns the committed `StrapBlockAnswer`.
     */
    fun confirmCandidateRawDurable(
        sync: Long,
        block: Long,
        endData: ByteArray,
        digest: String,
        frameCount: Int,
        byteSize: Long,
        rawSha256: String,
        timeoutMs: Long = 10_000L,
    ): StrapBlockAnswer = StrapBlockAnswer.held("rawNotStored")

    /** Ends the sync and waits for what became of all of it. */
    fun end(sync: Long): StrapSyncAnswer

    /** True iff a persisted `strap_asked_*` sync hold exists for [deviceId]. Never on main thread. */
    fun hasPersistedHold(deviceId: String): Boolean = false

    /** Explicitly clears a persisted `strap_asked_*` sync hold for [deviceId]; fails closed if active. */
    fun clearPersistedHold(deviceId: String): Boolean = false

    object Native : HistoryCore {
        private const val WAIT_MS = 10_000L
        override val isReady get() = CoreRuntime.running
        override fun begin(sync: Long, whoop5: Boolean, continued: Boolean, offWrist: Boolean) =
            StrapNativeSession.syncBegin(sync, whoop5, continued, offWrist)
        override fun setExternalRange(sync: Long, readPointer: Long, writePointer: Long, capacity: Long) =
            StrapNativeSession.setExternalRange(sync, readPointer, writePointer, capacity)
        override fun frame(sync: Long, block: Long, frame: ByteArray, basis: StrapHistoryBasis) =
            StrapNativeSession.syncFrame(sync, block, frame, basis, basis.originCode)
        override fun answer(sync: Long, block: Long) = StrapNativeSession.syncAnswer(sync, block, WAIT_MS)
        override fun recordHostAckSubmitted(
            sync: Long,
            block: Long,
            endData: ByteArray,
            digest: String,
            rawDurable: Boolean,
            timeoutMs: Long,
        ) = StrapNativeSession.recordHostAckSubmitted(sync, block, endData, digest, rawDurable, timeoutMs)
        override fun noteLoss(
            sync: Long,
            block: Long,
            timeoutMs: Long,
        ) = StrapNativeSession.noteLoss(sync, block, timeoutMs)
        @Suppress("DEPRECATION")
        override fun confirmCandidateRawDurable(
            sync: Long,
            block: Long,
            endData: ByteArray,
            digest: String,
            frameCount: Int,
            byteSize: Long,
            rawSha256: String,
            timeoutMs: Long,
        ) = StrapNativeSession.confirmCandidateRawDurable(
            sync, block, endData, digest, frameCount, byteSize, rawSha256, timeoutMs,
        )
        override fun end(sync: Long) = StrapNativeSession.syncEnd(sync, WAIT_MS)
        override fun hasPersistedHold(deviceId: String) =
            isReady && StrapNativeSession.hasPersistedHold(deviceId)
        override fun clearPersistedHold(deviceId: String) =
            isReady && StrapNativeSession.clearPersistedHold(deviceId)
    }
}

/**
 * A sync of the strap's history, as far as the phone has a part in it.
 *
 * The core reads every frame, stores the rows, keeps what becomes no row, and says of each block whether the strap may be told that it
 * arrived. Here is the rest: whose sync it is, the frames in the order they came, the wait for the answer, and the bytes passed on.
 *
 * **Nothing here judges a record.** The strap is told with the eight bytes of the core's answer and with nothing else ([ToldBlock]).
 * Telling it frees the block, and every one before it. Kotlin can only refuse to send them: acknowledgement is off, the sync is not this
 * one any more, or a frame got lost before the core had it.
 *
 * Every non-empty raw copy (`block.forRawCopy`) MUST produce a verified durable receipt before any trim grant is accepted;
 * any raw archive failure invalidates the grant and latches `owner.hasLost` across all later ENDs (including repeats).
 * High-rate records are archived by the core and verified by its answer; genuinely empty metadata-only blocks may advance
 * only while the chain is intact (`!owner.hasLost`).
 *
 * [ingest] takes one frame at a time, in the order of the one queue that feeds it. [begin], [linkEnded] and [timeoutFired] come from the
 * link's thread, also in the middle of a block. What was asked for an earlier sync then changes nothing any more ([outlived]).
 */
internal class HistorySync(
    /** Whose history the next sync brings. A sync that runs keeps its own. */
    @Volatile var deviceId: String,
    private val core: () -> HistoryCore,
    /** How each sync went, for the strap page. It holds no reading, so nothing waits for it. */
    private val ledger: () -> HistoryOffloadLedger,
    private val rawCopy: RawChunkArchiveSink,
    /** Sends the bytes to the strap. */
    private val tell: suspend (ToldBlock) -> AckDisposition,
    /** Whether the user lets Goose acknowledge history, asked again for each block. */
    private val mayTell: () -> Boolean,
    /** Moves when a sync is stopped or the link goes. */
    private val generation: () -> Int,
    private val isSampleMode: () -> Boolean = { false },
    /** Runs its block with the app's one lock for writers. False when nothing may be written. */
    private val admitLive: suspend (suspend () -> Unit) -> Boolean = { block -> block(); true },
    /** Tells the open pages of new rows, and gives the counts in the app's own shape. */
    private val storedByCore: (deviceId: String, new: Map<String, Int>) -> InsertCounts,
    /** Notes before a block is stored that scores will be due, so that a phone that dies in between makes them. False when it could not. */
    private val noteScoresDue: (deviceId: String) -> Boolean = { true },
    /** The block is stored, or will not be. */
    private val scoresAreDue: (deviceId: String, reason: String) -> Unit = { _, _ -> },
    /** A block had readings. */
    private val onBlockStored: () -> Unit = {},
    /** A block had only the strap's own text. */
    private val onTextBlock: () -> Unit = {},
    /** The layout of the strap's records. */
    private val onLayout: (Int) -> Unit = {},
    /** Every whole record of a 5/MG's history as it comes: its second by the strap's clock, and whether it is a raw one. */
    private val recordSeen: (sec: Long, raw: Boolean) -> Unit = { _, _ -> },
    /** What the page says about a sync when it is over, however it ended ([StrapSyncAnswer.note]). */
    private val observed: (HistoryObservation) -> Unit = {},
    private val noted: (String) -> Unit = {},
    /** For what may wait, such as the core's last words about a sync that was cut off. */
    private val background: (() -> Unit) -> Unit = { it() },
    private val log: (String) -> Unit = {},
    /** The lines of the Connection test, and whether it runs. */
    private val isTracing: () -> Boolean = { false },
    private val trace: (String) -> Unit = {},
    private val wallClockMs: () -> Long = System::currentTimeMillis,
    private val elapsedClockMs: () -> Long = wallClockMs,
    private val strapNowSec: () -> Long? = { null },
    private val firmwareVersion: () -> String? = { null },
) {
    internal class Attempt(
        val identity: HistoryAttemptIdentity,
        val deviceId: String,
        val mayTell: Boolean,
        val ledger: HistoryOffloadLedger,
        val writer: StrapFrameWriter?,
        val selection: StrapActiveSelection,
        /** The number of this sync in the core. */
        val handle: Long,
        val reader: HistoryCore,
        val admission: com.noop.core.HistoryAdmission?,
    ) {
        /** The block of the core's sync that is open. Only [ingest] touches it. */
        var block = 1L
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        var grant: com.noop.core.HistoryGrant? = null
        /** What came since the last END: how many frames and bytes, how many of each type, and the frames for the raw copy. */
        var came = 0
        var bytes = 0
        val types = HashMap<String, Int>()
        val frames = ArrayList<ByteArray>()
        val pieceIntactNonEvent = HashSet<String>()
        var pieceBrokenCount = 0
        val pieceChannelTypeCounts = HashMap<NotifyChannel, MutableMap<Int, Int>>()
        val pieceDistinctEvents = LinkedHashMap<String, HistoryChannelTelemetry.ObservedBlockEvent>()
        val pieceEventChannels = HashMap<String, MutableSet<NotifyChannel>>()
        val pieceEventOrigins = HashMap<String, MutableSet<Int>>()
        val pieceEventTimestamps = HashMap<String, Long?>()
        val pieceEventNormalizedKeys = HashMap<String, String>()
        val pieceLiveEventKeys = HashSet<String>()
        val pieceRecord47Anchors = HashSet<String>()
        var pieceNewestRecord47Unix: Long? = null
        var pieceNewestRecordUnix: Long? = null
        var pieceFramePosition = 0
        var sawStartSinceLastEnd = false
        var sawNonEventSinceLastEnd = false
        var endCountInAttempt = 0
        var lastAcceptedEndIdentity: ByteArray? = null

        /** The core took a frame no more, and its sync is over with that. */
        @Volatile var isRefused = false

        /** A frame came from the strap and is nowhere but there. An END stands for all before it, so none of this sync is told any more. */
        @Volatile var hasLost = false

        /**
         * Blocker 4: loss detected on Kotlin's side (handoff exception, failed ATT write completion,
         * score-debt failure, etc.) awaiting ordered synchronous propagation to Swift via `noteLoss`
         * before any subsequent frame or END reaches `Backfiller`.
         */
        val pendingCoreLossNote = java.util.concurrent.atomic.AtomicBoolean(false)

        fun noteKotlinLoss() {
            hasLost = true
            pendingCoreLossNote.set(true)
        }

        private val hasEnded = java.util.concurrent.atomic.AtomicBoolean(false)

        /** True for the first who asks: the core's sync is ended once. */
        fun endsNow() = hasEnded.compareAndSet(false, true)
    }

    /** One frame and the sync it belongs to. That stays so when the frame outlives the sync in the queue. */
    internal class Ingress(
        val frame: ByteArray,
        val owner: Attempt,
        val onRecordTaken: (() -> Unit)? = null,
        val arrivalMs: Long = 0L,
        val channel: NotifyChannel = NotifyChannel.UNKNOWN,
    ) {
        fun withAccounting(callback: () -> Unit) = Ingress(frame, owner, callback, arrivalMs, channel)
    }

    /** What the end of a sync reads. Counts of records and rows are the core's. */
    internal class Totals {
        /** Rows of the blocks that the strap was told about, and new rows of the others: a look brings the same oldest block every time. */
        var rows = 0
        var motionRows = 0
        var records = 0
        /** Records whose time cannot be right. */
        var impossible = 0
        var frames = 0
        var bytes = 0
        var blocks = 0
        /** Blocks that the strap was told about. */
        var told = 0
        /** The strap's cursor of the last block submitted in THIS attempt (reset on every [begin]). */
        var lastToldTrim: Long? = null
        var framesInRawCopy = 0
        /** Days with new rows, and whether the strap has no place in its memory to go on from. Known when the strap said that it is done. */
        var nights = 0
        var noFlashCursor = false
        /** Something could not be written, or nobody knows what became of it. */
        var isStalled = false
        /** The core said that something could not be written. */
        var cannotStore = false
        /** An END came without the eight bytes that tell the strap. */
        var hasShortEnd = false
        /** The strap said that it is done, and something of this sync is still to come from it. */
        var holdsBack = false
        /** Why the last block was not told, by the core's own word. */
        var heldBecause: String? = null
        /** Why the first held block in this sync was not told, preserved across later `earlierBlockHeld` ENDs. */
        var firstHeldBecause: String? = null
        /** True when the core requested stopping retries on a held block (`stopSync`). */
        var stopSyncRequested = false
        var continuedAfterRows = false
        /** The strap's last word about the wrist was "off" when this sync began. */
        var strapOffWrist = false
    }

    /** It stays readable after the sync, until the next one begins. */
    @Volatile var totals = Totals()
        private set

    internal data class SelectedOwner(val id: String, val selection: StrapActiveSelection)

    /** The strap said that it is done. [framesBehind]: what came behind the last END. */
    internal data class Completion(val attempt: HistoryAttemptIdentity, val framesBehind: Int)

    /** One frame at a time. */
    private val mutex = Mutex()

    /** Guards [active], [totals], [tracker], and what an attempt has gathered. */
    private val lock = Any()
    @Volatile private var active: Attempt? = null
    private var session = 0
    private val tracker = OffloadEndTracker()
    private val previousFirstBlocks = HashMap<String, HistoryChannelTelemetry.FirstBlockFingerprint>()
    private var hasLoggedUnrecorded = false

    /** The strap's cursor of the last block that it was told about. It outlasts the sync: the next one asks whether it moved. */
    @Volatile var lastToldTrim: Long? = null
        private set

    val isRunning: Boolean get() = active != null
    val activeIdentity: HistoryAttemptIdentity? get() = active?.identity
    val endRepeats: Int get() = synchronized(lock) { tracker.maxEndRepeats }

    fun ownsSelection(identity: HistoryAttemptIdentity?): Boolean = active?.let {
        it.identity === identity && it.selection === StrapNativeSession.activeSelection && it.deviceId == deviceId
    } == true

    fun permitsTrim(identity: HistoryAttemptIdentity?): Boolean = active?.let {
        it.identity === identity && !it.hasLost && !it.isRefused && ownsSelection(identity) &&
            StrapNativeSession.withFrameWriter { writer -> it.writer === writer }
    } == true

    fun selectedOwner(): SelectedOwner =
        StrapNativeSession.withFrameWriter { SelectedOwner(deviceId, StrapNativeSession.activeSelection) }

    // MARK: - What the strap says it holds

    /** The strap's own oldest and newest record, when it has said. The core judges a record's time by them. */
    @Volatile var oldestUnix: Long? = null
    @Volatile var newestUnix: Long? = null

    @Volatile private var cachedRangeAtStartOnly: DataRangeReply.Result.Structured? = null
    @Volatile private var externalRangeForwardedForAttempt = false

    /**
     * What the strap had to hand over when the sync began. The first answer counts.
     * Assigning a fresh correlated `GET_DATA_RANGE` `SUCCESS(1)` reply forwards `trimPage` (never
     * `readPage`), `writePage`, and `capacityPages` via `setExternalRange`.
     */
    @Volatile var rangeAtStart: DataRangeReply.Result.Structured? = null
        get() = field ?: cachedRangeAtStartOnly
        set(value) {
            if (value == null) {
                field = null
                cachedRangeAtStartOnly = null
                externalRangeForwardedForAttempt = false
                return
            }
            if (field != null) return
            field = value
            cachedRangeAtStartOnly = null
            if (!externalRangeForwardedForAttempt) {
                externalRangeForwardedForAttempt = true
                pushExternalRangeToActive(value)
            }
            logBacklogAtStart(value)
        }

    /**
     * Blocker 9: forwards a fresh correlated `GET_DATA_RANGE` `SUCCESS(1)` reply that arrived
     * AFTER the 2-second fallback kick (and before `B`'s END closes) directly to native
     * `setExternalRange(trimPage, writePage, capacity)` WITHOUT setting `rangeAtStart` or
     * backdating pre-range telemetry. Only the first correlated range per attempt is forwarded.
     */
    fun recordLateCorrelatedExternalRange(value: DataRangeReply.Result.Structured) {
        synchronized(lock) {
            if (active == null || externalRangeForwardedForAttempt) return
            externalRangeForwardedForAttempt = true
        }
        pushExternalRangeToActive(value)
    }

    /**
     * Records a link-cached range strictly for start-of-attempt backlog display/telemetry (WHOOP 4)
     * WITHOUT forwarding it to native `setExternalRange`. Cached ranges never hold trim authority.
     */
    fun observeLinkCachedRangeAtStart(value: DataRangeReply.Result.Structured?) {
        if (value == null || rangeAtStart != null) return
        cachedRangeAtStartOnly = value
        logBacklogAtStart(value)
    }

    private fun logBacklogAtStart(value: DataRangeReply.Result.Structured) {
        val pages = value.backlogPages
        val minutes = value.estimatedBacklogMinutes
        log("Backfill: backlog at session start: " + when {
            pages != null && minutes != null -> "$pages pages (about $minutes min, estimate)"
            pages != null -> "$pages pages"
            else -> "unavailable (ringFault=${value.ringFault})"
        })
    }

    /**
     * Forwards verified attempt-scoped `GET_DATA_RANGE` ring state (`trimPage` as read pointer,
     * `writePage`, `capacityPages`) into native `ShadowSession` / `Backfiller`, or clears with
     * `(-1, -1, -1)` when no verified unfaulted structured range is present for the active attempt.
     */
    private fun pushExternalRangeToActive(range: DataRangeReply.Result.Structured?) {
        val owner = synchronized(lock) { active } ?: return
        val valid = range != null && range.ringFault == null &&
            range.capacityPages > 0L &&
            range.trimPage in 0L until range.capacityPages &&
            range.writePage in 0L until range.capacityPages
        val readPtr = if (valid) range!!.trimPage else -1L
        val writePtr = if (valid) range!!.writePage else -1L
        val capacity = if (valid) range!!.capacityPages else -1L
        StrapNativeSession.withFrameWriter { writer ->
            if (!isCurrent(owner, writer)) return@withFrameWriter
            if (owner.admission != null) {
                owner.admission.setExternalRange(readPtr, writePtr, capacity)
            } else {
                owner.reader.setExternalRange(owner.handle, readPtr, writePtr, capacity)
            }
        }
    }

    // MARK: - Begin and end

    /**
     * Begins a sync for the strap that [expected] names. False when the strap or its store changed meanwhile, and when the core does not
     * take it: then nobody could store anything.
     */
    @Synchronized
    fun begin(
        family: DeviceFamily,
        attemptId: Long,
        generation: Int,
        mayTell: Boolean,
        continuedAfterRows: Boolean = false,
        strapOffWrist: Boolean = false,
        expected: SelectedOwner = selectedOwner(),
    ): Boolean {
        if (isSampleMode()) {
            log("Backfill: session blocked — Sample mode active")
            return false
        }
        letGo()
        val ledger = ledger()
        val isBegun = StrapNativeSession.withFrameWriter { writer ->
            if (expected.selection !== StrapNativeSession.activeSelection || deviceId != expected.id) return@withFrameWriter false
            val handle = HistoryController.nextNativeHandle()
            val reader = core()
            if (writer != null && writer.id != expected.id) return@withFrameWriter false
            val whoop5 = family == DeviceFamily.WHOOP5
            val admission = if (reader === HistoryCore.Native) StrapNativeSession.beginHistory(
                handle, expected.id, generation, whoop5, continuedAfterRows, strapOffWrist,
            ) else null
            val opened = if (reader === HistoryCore.Native) admission != null
                else reader.begin(handle, whoop5, continuedAfterRows, strapOffWrist)
            if (!opened) {
                log("Backfill: the core did not take this sync, so nothing is asked of the strap")
                return@withFrameWriter false
            }
            synchronized(lock) {
                session += 1
                totals = Totals().also {
                    it.continuedAfterRows = continuedAfterRows
                    it.strapOffWrist = strapOffWrist
                }
                tracker.reset()
                hasLoggedUnrecorded = false
                oldestUnix = null
                newestUnix = null
                rangeAtStart = null
                active = Attempt(
                    HistoryAttemptIdentity(attemptId, generation, session, family), expected.id, mayTell, ledger, writer, expected.selection, handle, reader, admission,
                )
            }
            if (admission != null) {
                admission.setExternalRange(-1L, -1L, -1L)
            } else {
                reader.setExternalRange(handle, -1L, -1L, -1L)
            }
            true
        }
        if (!isBegun) {
            ledger.finishAttempt(attemptId, OffloadAttemptFinish(
                endedAtMs = wallClockMs(), end = OffloadEnd.ABORTED, recordsDecoded = 0, frames = 0,
                bytes = 0, chunks = 0, summary = "Selection or session changed before history admission",
            ))
        }
        return isBegun
    }

    /** The link ended, or the user stopped the sync. A block that waits for the core's answer is not told any more. */
    fun linkEnded() = letGo()

    /** The strap fell silent. The block that is open has no END, so the strap has it. */
    fun timeoutFired() = letGo()

    private fun letGo() {
        val owner = synchronized(lock) { active.also { active = null } } ?: return
        endInBackground(owner)
    }

    /** The core's lines about a sync go into the strap log also when it was cut off. */
    private fun endInBackground(owner: Attempt) {
        if (owner.endsNow()) background { runCatchingCancellable { owner.reader.end(owner.handle) }.getOrNull()?.let(::pass) }
    }

    private fun pass(answer: StrapSyncAnswer) {
        answer.log.forEach(log)
        answer.note?.let(noted)
    }

    /** How a sync ended that fell silent, and how long ago the strap last closed a block. */
    fun classifyIdleTimeout(nowMs: Long = elapsedClockMs()): Pair<OffloadEnd, Long?> =
        synchronized(lock) { tracker.classifyIdleTimeout(nowMs = nowMs, persistStalled = totals.isStalled) }

    fun msSinceLastEnd(nowMs: Long = elapsedClockMs()): Long? = synchronized(lock) { tracker.msSinceLastEnd(nowMs) }

    /** An MG that is not told repeats its END and then falls silent. That ends a look. */
    val isRepeatingItsEnd: Boolean get() = synchronized(lock) {
        active?.let { it.identity.family == DeviceFamily.WHOOP5 && !it.mayTell } == true && !totals.isStalled && tracker.lastFrameWasEnd &&
            tracker.endRepeats >= OffloadEndClassifier.STRAP_END_REPEAT_THRESHOLD
    }

    // MARK: - The frames

    /**
     * Takes ownership of the complete [frame]. Reassembler already copied it out of the reusable
     * receive buffer. The queue, core and raw copy must see the same bytes, even for a damaged frame.
     * Null when no sync runs, or when the frame came from another strap. An empty frame says that
     * something came from the strap just here and became no frame. The core knows whether its block has all its frames.
     */
    fun bind(
        frame: ByteArray,
        receipt: StrapReceiptOwner = StrapNativeSession.captureReceiptOwner { deviceId },
        channel: NotifyChannel = NotifyChannel.UNKNOWN,
    ): Ingress? {
        val owner = active ?: return null
        if (owner.deviceId != receipt.id || (owner.writer != null && owner.writer !== receipt.writer) ||
            owner.selection !== StrapNativeSession.activeSelection
        ) return null
        return Ingress(frame, owner, arrivalMs = wallClockMs(), channel = channel)
    }

    /** A frame of the sync could not even be handed over, so nobody has it but the strap. */
    fun frameLost() {
        active?.noteKotlinLoss()
    }

    /**
     * Blocker 4: synchronously propagates any pending Kotlin-side loss to Swift on the serialized
     * ingest queue strictly BEFORE any subsequent frame or `HISTORY_END` can reach `Backfiller`.
     */
    private fun flushPendingCoreLoss(owner: Attempt) {
        if (!owner.pendingCoreLossNote.getAndSet(false)) return
        StrapNativeSession.withFrameWriter { writer ->
            if (!isCurrent(owner, writer)) return@withFrameWriter
            if (owner.admission != null) {
                owner.admission.noteLoss(owner.block, NOTE_LOSS_TIMEOUT_MS)
            } else {
                owner.reader.noteLoss(owner.handle, owner.block, NOTE_LOSS_TIMEOUT_MS)
            }
        }
    }

    /**
     * Takes one frame of the sync. Whatever throws in here, nobody can say then whether the frame was stored, so the sync goes on without
     * telling the strap anything more, and the caller gets the error.
     */
    suspend fun ingest(ingress: Ingress, onStored: (InsertCounts) -> Unit = {}): Completion? = mutex.withLock {
        try {
            take(ingress, onStored)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            ingress.owner.noteKotlinLoss()
            throw failure
        }
    }

    private suspend fun take(ingress: Ingress, onStored: (InsertCounts) -> Unit): Completion? {
        val frame = ingress.frame
        val owner = ingress.owner
        if (owner !== active) return null
        if (isSampleMode()) {
            abortForSample(owner)
            return null
        }
        flushPendingCoreLoss(owner)
        if (frame.isEmpty()) {
            // Defer stray-byte excuse decisions to StrandCore (Backfiller / StrapFrameCount):
            // latch owner.hasLost only on REFUSED, handover failure, broken frames, or core held verdicts.
            if (give(owner, frame, ingress.channel.originCode) == StrapFrameKind.REFUSED) {
                owner.hasLost = true
            }
            return null
        }
        val family = owner.identity.family
        if (HistoryMetadata.isEnd(frame, family) && Framing.verifyFrame(frame, family).ok) {
            finishBlock(owner, frame, ingress.channel.originCode, onStored)
            return null
        }
        val kind = give(owner, frame, ingress.channel.originCode)
        when {
            // A core that takes nothing any more does not say it either.
            kind == StrapFrameKind.COMPLETE || (kind == StrapFrameKind.REFUSED && HistoryMetadata.isComplete(frame, family)) ->
                return complete(owner)
            kind == StrapFrameKind.START -> synchronized(lock) {
                owner.pieceIntactNonEvent.clear()
                owner.pieceBrokenCount = 0
                owner.pieceChannelTypeCounts.clear()
                owner.pieceDistinctEvents.clear()
                owner.pieceEventChannels.clear()
                owner.pieceEventOrigins.clear()
                owner.pieceEventTimestamps.clear()
                owner.pieceEventNormalizedKeys.clear()
                owner.pieceLiveEventKeys.clear()
                owner.pieceRecord47Anchors.clear()
                owner.pieceNewestRecord47Unix = null
                owner.pieceNewestRecordUnix = null
                owner.pieceFramePosition = 0
                owner.sawStartSinceLastEnd = true
                owner.sawNonEventSinceLastEnd = false
                tracker.onStart()
            }
            else -> {
                if (kind == StrapFrameKind.BROKEN) {
                    owner.hasLost = true
                    synchronized(lock) { owner.pieceBrokenCount += 1 }
                }
                // Only an intact record counts as high-rate, whatever a broken one says it is.
                val isHighRate = kind == StrapFrameKind.RECORD && family == DeviceFamily.WHOOP5 && bankedHighRate(frame)
                val isIntact = kind == StrapFrameKind.RECORD
                val rawType = HistoryMetadata.rawType(frame, family)
                val isEvent = isIntact && rawType == PacketType.EVENT.rawValue
                if (rawType == PacketType.EVENT.rawValue) {
                    val phase = synchronized(lock) {
                        when {
                            owner.sawStartSinceLastEnd || owner.sawNonEventSinceLastEnd -> EventObservePhase.IN_BLOCK
                            owner.endCountInAttempt > 0 -> EventObservePhase.POST_END
                            else -> EventObservePhase.PRE_START
                        }
                    }
                    log(HistoryChannelTelemetry.formatEventObservation(phase, ingress.channel, frame, family, strapNowSec()))
                }
                gather(owner, frame, ingress.channel, isHighRate, isIntact, isEvent)
                if (isIntact) seen(ingress, isHighRate) else ingress.onRecordTaken?.invoke()
            }
        }
        return null
    }

    private fun gather(
        owner: Attempt,
        frame: ByteArray,
        channel: NotifyChannel,
        isHighRate: Boolean,
        isIntact: Boolean,
        isEvent: Boolean,
    ) = synchronized(lock) {
        if (active !== owner) return@synchronized
        val family = owner.identity.family
        val whoop5 = family == DeviceFamily.WHOOP5
        val rawType = HistoryMetadata.rawType(frame, family)
        val position = owner.pieceFramePosition
        owner.pieceFramePosition += 1
        val rawTypeKey = rawType ?: -1
        val channelCounts = owner.pieceChannelTypeCounts.getOrPut(channel) { HashMap() }
        channelCounts[rawTypeKey] = (channelCounts[rawTypeKey] ?: 0) + 1
        val isLiveChannelEvent = isEvent && channel.originCode == StrapFrameOrigin.EVENT_CHANNEL
        if (isLiveChannelEvent) {
            // Intact EVENT_CHANNEL (2) type-48 frames are live-channel traffic: log in telemetry and record
            // normalized key for cross-channel duplicate detection WITHOUT incrementing owner.came, owner.bytes,
            // owner.digest, owner.frames (forRawCopy), or tracker.onDataFrame() — matching Lane 1 Backfiller.
            val meta = HistoryChannelTelemetry.parseEventMeta(frame, family)
            if (meta.intact) {
                val frameSha = HistoryChannelTelemetry.sha256Key(frame)
                val normalizedKey = HistoryAdmission.eventKey(frame, whoop5)
                owner.pieceLiveEventKeys.add(normalizedKey)
                owner.pieceEventChannels.getOrPut(normalizedKey) { HashSet() }.add(channel)
                if (!owner.pieceDistinctEvents.containsKey(frameSha)) {
                    owner.pieceDistinctEvents[frameSha] = HistoryChannelTelemetry.ObservedBlockEvent(
                        position = position,
                        channel = channel,
                        kind = meta.kind ?: -1,
                        eventUnix = meta.eventUnix,
                        frameSha256 = frameSha,
                    )
                }
            }
            return@synchronized
        }
        // Same ordered Base64 components and END token as HistoryBlockReceipt.
        val encoded = java.util.Base64.getEncoder().encode(frame)
        owner.digest.update(encoded)
        owner.digest.update(','.code.toByte())
        owner.came += 1
        owner.bytes += frame.size
        val type = rawType?.let(Framing::typeName) ?: "short"
        owner.types[type] = (owner.types[type] ?: 0) + 1
        if (isIntact && !isEvent) {
            owner.sawNonEventSinceLastEnd = true
            owner.pieceIntactNonEvent.add(String(encoded, Charsets.US_ASCII))
            if (rawType == PacketType.HISTORICAL_DATA.rawValue) {
                owner.pieceRecord47Anchors.add(HistoryChannelTelemetry.sha256Key(frame))
                HistoryChannelTelemetry.parseRecord47Unix(frame, family)?.let { recUnix ->
                    val prevNewest = owner.pieceNewestRecord47Unix
                    if (prevNewest == null || recUnix > prevNewest) {
                        owner.pieceNewestRecord47Unix = recUnix
                    }
                }
            }
            HistoryAdmission.recordUnix(frame, whoop5)?.let { recUnix ->
                val prevNewest = owner.pieceNewestRecordUnix
                if (prevNewest == null || recUnix > prevNewest) {
                    owner.pieceNewestRecordUnix = recUnix
                }
            }
        } else if (isEvent) {
            // Decouple admitted-frame origin accounting from strict NotifyChannel telemetry parsing:
            // an intact unfamiliar-routing W5_DATA_05 type-48 event already passed native/wire admission
            // and must still be credited with its channel origin independently of telemetry verification.
            val frameSha = HistoryChannelTelemetry.sha256Key(frame)
            val normalizedKey = HistoryAdmission.eventKey(frame, whoop5)
            val meta = HistoryChannelTelemetry.parseEventMeta(frame, family)
            val eventUnix = meta.eventUnix ?: HistoryAdmission.eventUnix(frame, whoop5)
            owner.pieceEventChannels.getOrPut(normalizedKey) { HashSet() }.add(channel)
            owner.pieceEventOrigins.getOrPut(frameSha) { HashSet() }.add(channel.originCode)
            if (!owner.pieceEventTimestamps.containsKey(frameSha)) {
                owner.pieceEventTimestamps[frameSha] = eventUnix
            }
            if (!owner.pieceEventNormalizedKeys.containsKey(frameSha)) {
                owner.pieceEventNormalizedKeys[frameSha] = normalizedKey
            }
            if (!owner.pieceDistinctEvents.containsKey(frameSha)) {
                owner.pieceDistinctEvents[frameSha] = HistoryChannelTelemetry.ObservedBlockEvent(
                    position = position,
                    channel = channel,
                    kind = meta.kind ?: -1,
                    eventUnix = eventUnix,
                    frameSha256 = frameSha,
                )
            }
        }
        if (!isHighRate) owner.frames += frame
        tracker.onDataFrame()
    }

    /** What only counts or watches. A record is not lost by it. */
    private fun seen(ingress: Ingress, isHighRate: Boolean) {
        runCatchingCancellable {
            val frame = ingress.frame
            val family = ingress.owner.identity.family
            if (family == DeviceFamily.WHOOP5) {
                val type = HistoryMetadata.rawType(frame, family)
                val sec = if (type == PacketType.HISTORICAL_DATA.rawValue && Framing.payloadLimit(frame, family) >= 19 &&
                    (Framing.verifyFrame(frame, family).ok ||
                        (ingress.channel == NotifyChannel.W5_DATA_05 && Framing.isWireValidWhoop5HistoryBodyFrame(frame, family)))
                )
                    (0..3).sumOf { (frame[15 + it].toLong() and 255) shl (it * 8) } else null
                val evidence = sec?.takeIf { it in 1L..0xffff_fffeL }?.let { TimeEvidence.Known(it) } ?: TimeEvidence.Unknown
                if (evidence is TimeEvidence.Known) recordSeen(evidence.strapSecond, isHighRate)
                if (type == 47 || type == 52) observed(HistoryObservation(ingress.owner.deviceId,
                    ingress.owner.identity.generation, evidence, ingress.arrivalMs, isHighRate))
            }
            ingress.onRecordTaken?.invoke()
        }
    }

    private fun isCurrent(owner: Attempt, writer: StrapFrameWriter?) =
        !isSampleMode() && active === owner && generation() == owner.identity.generation && owner.writer === writer &&
            owner.deviceId == deviceId && owner.selection === StrapNativeSession.activeSelection

    /** Hands [frame] to the core, as long as the sync is still that of this link, this strap and this store. */
    private fun give(owner: Attempt, frame: ByteArray, originCode: Int = StrapFrameOrigin.UNKNOWN): StrapFrameKind {
        val kind = StrapNativeSession.withFrameWriter { writer ->
            if (owner.isRefused || !isCurrent(owner, writer)) StrapFrameKind.REFUSED
            // The strap's clock is not in it: the core has that from `CoreBle.clockAnswer`. And it gets every frame, so none is kept here.
            else if (owner.admission != null)
                owner.admission.receive(owner.block, frame, oldestUnix, newestUnix, wallClockMs() / 1000L, originCode)
            else owner.reader.frame(owner.handle, owner.block, frame, StrapHistoryBasis(
                clockDevice = null, clockWall = null, oldestUnix, newestUnix, nowUnix = wallClockMs() / 1000L,
                keptElsewhere = 0, originCode = originCode,
            ))
        }
        if (kind == StrapFrameKind.REFUSED) owner.isRefused = true
        return kind
    }

    // MARK: - A block

    private class Block(
        val came: Int,
        val bytes: Int,
        val types: Map<String, Int>,
        /** All of them but high-rate records and live-channel EVENT_04 type-48 frames. */
        val forRawCopy: List<ByteArray>,
        /** The strap says its last END once more, and nothing came in between. */
        val isRepeated: Boolean,
        val index: Int,
        val endSeq: Int,
        val isFirstEnd: Boolean,
        val nonEventIntact: Long,
        val intactNonEventKeys: Set<String>,
        val brokenCount: Int,
        val hasBroken: Boolean,
        val sawStartSinceLastEnd: Boolean,
        val channelTypeCounts: Map<NotifyChannel, Map<Int, Int>>,
        val distinctEvents: List<HistoryChannelTelemetry.ObservedBlockEvent>,
        val eventOrigins: Map<String, Set<Int>>,
        val eventTimestamps: Map<String, Long?>,
        val eventNormalizedKeys: Map<String, String>,
        val liveEventKeys: Set<String>,
        val crossChannelDuplicateEvents: Int,
        val record47Anchors: Set<String>,
        val newestRecord47Unix: Long?,
        val newestRecordUnix: Long?,
    )

    private suspend fun finishBlock(owner: Attempt, end: ByteArray, endOriginCode: Int, onStored: (InsertCounts) -> Unit) {
        val family = owner.identity.family
        val whoop5 = family == DeviceFamily.WHOOP5
        val token = EndToken.parse(end, family)
        val endId = HistoryAdmission.endIdentityBytes(end, whoop5)
        // Track the full END body (subtype + unix + pad + declared count + token, excluding varying seq) so any
        // changed timestamp, declared count, or token resets repeat coalescing, while identical PEEK/short-END
        // resends coalesce cleanly. Declared-count waiving stays strictly gated on `isRepeatedAcceptedEnd` below.
        val name = HistoryMetadata.endBody(end, family).takeIf { it.isNotEmpty() } ?: token?.hex
        val block = synchronized(lock) {
            if (active !== owner) return
            if (name != null) tracker.onEnd(name, elapsedClockMs())
            val isRepeated = owner.came == 0 && tracker.endRepeats > 0
            if (!isRepeated) totals.blocks += 1
            owner.endCountInAttempt += 1
            val endSeq = owner.endCountInAttempt
            val isFirstEnd = endSeq == 1
            val nonEventIntact = owner.pieceIntactNonEvent.size.toLong()
            val intactNonEventKeys = HashSet(owner.pieceIntactNonEvent)
            val brokenCount = owner.pieceBrokenCount
            val hasBroken = brokenCount > 0
            val channelTypeCounts = owner.pieceChannelTypeCounts.mapValues { (_, counts) -> HashMap(counts) }
            val distinctEvents = ArrayList(owner.pieceDistinctEvents.values)
            val eventOrigins = owner.pieceEventOrigins.mapValues { (_, origins) -> HashSet(origins) }
            val eventTimestamps = HashMap(owner.pieceEventTimestamps)
            val eventNormalizedKeys = HashMap(owner.pieceEventNormalizedKeys)
            val liveEventKeys = HashSet(owner.pieceLiveEventKeys)
            val crossChannelDuplicateEvents = owner.pieceEventChannels.values.count { it.size > 1 }
            val record47Anchors = HashSet(owner.pieceRecord47Anchors)
            val newestRecord47Unix = owner.pieceNewestRecord47Unix
            val newestRecordUnix = owner.pieceNewestRecordUnix
            Block(
                came = owner.came,
                bytes = owner.bytes,
                types = HashMap(owner.types),
                forRawCopy = ArrayList(owner.frames),
                isRepeated = isRepeated,
                index = totals.blocks,
                endSeq = endSeq,
                isFirstEnd = isFirstEnd,
                nonEventIntact = nonEventIntact,
                intactNonEventKeys = intactNonEventKeys,
                brokenCount = brokenCount,
                hasBroken = hasBroken,
                sawStartSinceLastEnd = owner.sawStartSinceLastEnd,
                channelTypeCounts = channelTypeCounts,
                distinctEvents = distinctEvents,
                eventOrigins = eventOrigins,
                eventTimestamps = eventTimestamps,
                eventNormalizedKeys = eventNormalizedKeys,
                liveEventKeys = liveEventKeys,
                crossChannelDuplicateEvents = crossChannelDuplicateEvents,
                record47Anchors = record47Anchors,
                newestRecord47Unix = newestRecord47Unix,
                newestRecordUnix = newestRecordUnix,
            ).also {
                owner.came = 0
                owner.bytes = 0
                owner.types.clear()
                owner.frames.clear()
                owner.pieceIntactNonEvent.clear()
                owner.pieceBrokenCount = 0
                owner.pieceChannelTypeCounts.clear()
                owner.pieceDistinctEvents.clear()
                owner.pieceEventChannels.clear()
                owner.pieceEventOrigins.clear()
                owner.pieceEventTimestamps.clear()
                owner.pieceEventNormalizedKeys.clear()
                owner.pieceLiveEventKeys.clear()
                owner.pieceRecord47Anchors.clear()
                owner.pieceNewestRecord47Unix = null
                owner.pieceNewestRecordUnix = null
                owner.pieceFramePosition = 0
                owner.sawStartSinceLastEnd = false
                owner.sawNonEventSinceLastEnd = false
            }
        }
        val sequence = owner.block
        val digest = owner.digest.digest(java.util.Base64.getEncoder().encode(token?.rawBytes ?: byteArrayOf())).joinToString("") { "%02x".format(it) }
        owner.grant = null
        var answer = StrapBlockAnswer.held(StrapBlockAnswer.SYNC_OVER)
        var rawReceipt: RawArchiveReceipt? = null
        var rawFailed = false
        var wireCountMismatch = false
        var isRepeatedAcceptedEnd = false
        val blockCounts = HistoryAdmission.classifyBlockCounts(
            nonEventIntact = block.nonEventIntact,
            eventOrigins = block.eventOrigins,
            eventTimestamps = block.eventTimestamps,
            newestRecordUnix = block.newestRecordUnix,
            endUnix = HistoryAdmission.endUnix(end, whoop5),
            liveChannelEventKeys = block.liveEventKeys,
            eventNormalizedKeys = block.eventNormalizedKeys,
            endUnixIsSentinel = HistoryAdmission.hasInvalidSentinelEndUnix(end, whoop5),
        )
        val isAdmitted = admitLive {
            if (isSampleMode() || active !== owner) return@admitLive
            if (block.came > 0 && !runCatchingCancellable { noteScoresDue(owner.deviceId) }.getOrDefault(false)) {
                owner.noteKotlinLoss()
                log("Backfill: it could not be noted that scores are due, so the strap is told nothing more in this sync and sends the block again.")
            }
            flushPendingCoreLoss(owner)
            answer = ask(owner, end, endOriginCode, token)
            answer.log.forEach(log)
            val phase1Diag = answer.adjacentEndDiag
            phase1Diag?.let { log(it.redactedLogLine) }
            if (block.came > 0) runCatchingCancellable {
                scoresAreDue(owner.deviceId, if (answer.rowsAreStored) "chunk_committed" else "sink_aborted")
            }
            if (active !== owner) {
                if (answer.pendingHostRawConfirm) owner.admission?.abandonPendingCandidate(sequence)
                return@admitLive
            }
            rawReceipt = keepRawCopy(owner, block, token, answer)
            if (block.forRawCopy.isNotEmpty() && rawReceipt == null) {
                rawFailed = true
                owner.grant = null
                owner.hasLost = true
            }
            isRepeatedAcceptedEnd = !owner.hasLost && block.nonEventIntact == 0L && !blockCounts.hasNonLiveEvents &&
                !block.hasBroken && !block.sawStartSinceLastEnd && owner.lastAcceptedEndIdentity != null &&
                endId != null && endId.contentEquals(owner.lastAcceptedEndIdentity)
            val currentDeclared = if (isRepeatedAcceptedEnd) null else HistoryAdmission.declaredWireFrameCount(end, whoop5)
            wireCountMismatch = currentDeclared != null &&
                (blockCounts.verifiedIntact != currentDeclared || blockCounts.actualAll != currentDeclared)
            if (answer.pendingHostRawConfirm) {
                val receipt = rawReceipt
                val expectedRawCount = block.forRawCopy.size
                val expectedRawBytes = block.forRawCopy.sumOf { it.size.toLong() }
                val rawSha256 = if (expectedRawCount == 0) {
                    ""
                } else {
                    receipt?.sha256?.lowercase(java.util.Locale.US)
                }
                val rawProofValid = if (expectedRawCount == 0) {
                    expectedRawBytes == 0L && rawSha256 == ""
                } else {
                    receipt != null &&
                        receipt.frames == expectedRawCount &&
                        receipt.bytes.toLong() == expectedRawBytes &&
                        rawSha256 != null &&
                        rawSha256.length == 64 &&
                        rawSha256.all { it in '0'..'9' || it in 'a'..'f' }
                }
                val mayConfirmPhase2 = active === owner &&
                    !isSampleMode() &&
                    owner.mayTell &&
                    mayTell() &&
                    !owner.hasLost &&
                    !rawFailed &&
                    !answer.isStalled &&
                    answer.neverCame == 0 &&
                    answer.endData == null &&
                    !wireCountMismatch &&
                    !block.hasBroken &&
                    answer.frames == block.came &&
                    token != null &&
                    token.hasSecondWord &&
                    answer.pendingEndData == token.hex &&
                    answer.pendingReceiptDigest == digest &&
                    rawProofValid
                if (mayConfirmPhase2) {
                    val phase2 = confirmCandidateRaw(
                        owner = owner,
                        sequence = sequence,
                        token = token!!,
                        digest = digest,
                        frameCount = expectedRawCount,
                        byteSize = expectedRawBytes,
                        rawSha256 = rawSha256!!,
                    )
                    phase2.log.forEach(log)
                    val phase2Diag = phase2.adjacentEndDiag
                    if (phase2Diag != null && phase2Diag != phase1Diag) {
                        log(phase2Diag.redactedLogLine)
                    }
                    answer = if (phase2.pendingHostRawConfirm) {
                        owner.grant = null
                        owner.hasLost = true
                        phase2.copy(
                            endData = null,
                            heldBecause = phase2.heldBecause ?: RAW_NOT_STORED,
                            pendingHostRawConfirm = false,
                            pendingEndData = null,
                            pendingReceiptDigest = null,
                        )
                    } else {
                        phase2
                    }
                } else {
                    owner.admission?.abandonPendingCandidate(sequence)
                    owner.grant = null
                    owner.hasLost = true
                    val heldReason = when {
                        rawFailed -> RAW_NOT_STORED
                        wireCountMismatch -> FRAME_MISSED
                        else -> answer.heldBecause ?: RAW_NOT_STORED
                    }
                    answer = answer.copy(
                        endData = null,
                        heldBecause = heldReason,
                        isStalled = answer.isStalled || rawFailed,
                        pendingHostRawConfirm = false,
                        pendingEndData = null,
                        pendingReceiptDigest = null,
                    )
                }
            }
            val recordedAnswer = when {
                rawFailed && answer.heldBecause == null ->
                    answer.copy(endData = null, heldBecause = RAW_NOT_STORED, isStalled = true)
                (wireCountMismatch || answer.neverCame != 0) && answer.heldBecause == null ->
                    answer.copy(endData = null, heldBecause = FRAME_MISSED)
                else -> answer
            }
            if (!block.isRepeated) record(owner, block, end, token, recordedAnswer, rawReceipt)
        }
        if (!isAdmitted || isSampleMode()) return abortForSample(owner)
        if (outlived(owner, token)) return
        if (rawFailed || answer.pendingHostRawConfirm || answer.heldBecause != null || answer.isStalled ||
            answer.neverCame != 0 || token?.hasSecondWord != true || answer.endData != token.hex ||
            answer.frames != block.came || wireCountMismatch
        ) {
            owner.grant = null
            owner.hasLost = true
        }
        val effectiveAnswer = when {
            rawFailed && answer.heldBecause == null ->
                answer.copy(endData = null, heldBecause = RAW_NOT_STORED, isStalled = true)
            (wireCountMismatch || answer.neverCame != 0) && answer.heldBecause == null ->
                answer.copy(endData = null, heldBecause = FRAME_MISSED)
            else -> answer
        }
        val grant = owner.grant
        val rawBarrierSatisfied = block.forRawCopy.isEmpty() || rawReceipt != null
        if (owner.admission != null && effectiveAnswer.endData != null &&
            (grant == null || grant.digest != digest)) {
            owner.grant = null
            owner.hasLost = true
        }
        val told = when {
            !owner.mayTell || !mayTell() || owner.hasLost || !rawBarrierSatisfied || token == null -> null
            grant != null -> ToldBlock.admitted(owner.identity, token, grant, owner.deviceId, owner.handle, sequence, digest)
            owner.reader !== HistoryCore.Native -> ToldBlock.of(owner.identity, effectiveAnswer)
            else -> null
        }
        if (!owner.hasLost && effectiveAnswer.endData != null && endId != null) {
            owner.lastAcceptedEndIdentity = endId
        }
        val counts = count(owner, block, token, effectiveAnswer, willBeTold = told != null)
        val disposition = told?.let { tell(it) }
        if (disposition == AckDisposition.SENT && token != null && rawBarrierSatisfied && !owner.hasLost) {
            // Ordered host proof: strictly after raw durability AND BLE ACK submission == SENT,
            // and strictly before the next frame is fed on the serialized queue.
            StrapNativeSession.withFrameWriter { writer ->
                if (isCurrent(owner, writer)) {
                    if (owner.admission != null) {
                        owner.admission.recordHostAckSubmitted(
                            block = sequence,
                            endData = token.rawBytes,
                            digest = digest,
                            rawDurable = true,
                            timeoutMs = HOST_ACK_SUBMITTED_TIMEOUT_MS,
                        )
                    } else {
                        owner.reader.recordHostAckSubmitted(
                            sync = owner.handle,
                            block = sequence,
                            endData = token.rawBytes,
                            digest = digest,
                            rawDurable = true,
                            timeoutMs = HOST_ACK_SUBMITTED_TIMEOUT_MS,
                        )
                    }
                }
            }
        }
        if (disposition != null) admitLive { runCatchingCancellable { owner.ledger.markChunkAck(owner.identity.id, block.index, disposition) } }
        if (disposition == AckDisposition.SENT) synchronized(lock) {
            if (active !== owner) return
            lastToldTrim = token?.trim
            totals.lastToldTrim = token?.trim
            if (!block.isRepeated) totals.told += 1
        }
        val telemetryDeclared = HistoryAdmission.declaredWireFrameCount(end, whoop5)
        val overHourExcludedEvents = block.distinctEvents.count {
            HistoryChannelTelemetry.isOverHourExcluded(it.eventUnix, block.newestRecord47Unix)
        }
        val comparison = if (block.isFirstEnd) {
            val fingerprint = HistoryChannelTelemetry.FirstBlockFingerprint(
                endIdentitySha256 = endId?.let(HistoryChannelTelemetry::sha256Bytes),
                tokenSha256 = token?.rawBytes?.let(HistoryChannelTelemetry::sha256Bytes),
                recordAnchorSha256Set = block.record47Anchors,
                orderedEvents = block.distinctEvents.map {
                    HistoryChannelTelemetry.EventFingerprint(
                        position = it.position,
                        channel = it.channel,
                        kind = it.kind,
                        frameSha256 = it.frameSha256,
                    )
                },
            )
            synchronized(lock) {
                val prev = previousFirstBlocks[owner.deviceId]
                previousFirstBlocks[owner.deviceId] = fingerprint
                HistoryChannelTelemetry.compareFirstBlocks(prev, fingerprint)
            }
        } else {
            HistoryChannelTelemetry.CrossAttemptComparison(
                comparedToPrevAttempt = false,
                sameEndIdentity = false,
                sameToken = false,
                sameRecordAnchors = false,
                sameEventBytesAndPositions = false,
                newEventsComparedToPrev = emptyList(),
            )
        }
        log(HistoryChannelTelemetry.formatBlockSummary(
            family = family,
            firmware = firmwareVersion(),
            blockIndex = block.index,
            endSeq = block.endSeq,
            isFirstEnd = block.isFirstEnd,
            repeatedEnd = block.isRepeated,
            channelTypeCounts = block.channelTypeCounts,
            declared = telemetryDeclared,
            distinctTotal = block.nonEventIntact.toInt() + block.distinctEvents.size,
            intactNonEvent = block.nonEventIntact,
            intactEvents = block.distinctEvents.size,
            overHourExcludedEvents = overHourExcludedEvents,
            crossChannelDuplicateEvents = block.crossChannelDuplicateEvents,
            broken = block.brokenCount,
            hasLost = owner.hasLost,
            ackSent = disposition == AckDisposition.SENT,
            distinctEvents = block.distinctEvents,
            newestRecord47Unix = block.newestRecord47Unix,
            strapNowSec = strapNowSec(),
            comparison = comparison,
        ))
        if (block.isRepeated) return
        log(line(owner, block, token, effectiveAnswer, disposition))
        if (outlived(owner, token)) return
        onStored(counts)
        if (active !== owner) return
        if (effectiveAnswer.rowsAreStored && effectiveAnswer.readRows.isNotEmpty()) onBlockStored()
        else if (effectiveAnswer.wasRead && block.came > 0 && effectiveAnswer.leftOut.isEmpty() && effectiveAnswer.highRate == 0) onTextBlock()
    }

    /** Gives the END to the core and waits for what became of the block. */
    private fun ask(owner: Attempt, end: ByteArray, endOriginCode: Int, token: EndToken?): StrapBlockAnswer = try {
        val number = owner.block
        if (give(owner, end, endOriginCode) != StrapFrameKind.END) {
            owner.isRefused = true
            StrapBlockAnswer.held(StrapBlockAnswer.FRAME_REFUSED).copy(isStalled = true)
        } else {
            owner.block = number + 1
            val reader = owner.reader
            val answer = if (owner.admission != null) {
                val outcome = owner.admission.finish(number, 10_000L, token?.hex)
                owner.grant = outcome.grant
                outcome.findings
            } else reader.answer(owner.handle, number)
            if (StrapNativeSession.withFrameWriter { isCurrent(owner, it) }) answer else StrapBlockAnswer.held(StrapBlockAnswer.SYNC_OVER)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        StrapBlockAnswer.held(StrapBlockAnswer.NO_ANSWER).copy(isStalled = true)
    }

    /** Phase 2 of two-phase covered-candidate hold clearance: confirms verified raw durability to the core. */
    private fun confirmCandidateRaw(
        owner: Attempt,
        sequence: Long,
        token: EndToken,
        digest: String,
        frameCount: Int,
        byteSize: Long,
        rawSha256: String,
    ): StrapBlockAnswer = try {
        val answer = if (owner.admission != null) {
            val outcome = owner.admission.confirmCandidateRawDurable(
                block = sequence,
                endData = token.rawBytes,
                digest = digest,
                frameCount = frameCount,
                byteSize = byteSize,
                rawSha256 = rawSha256,
                timeoutMs = CANDIDATE_CONFIRM_TIMEOUT_MS,
            )
            owner.grant = outcome.grant
            outcome.findings
        } else {
            owner.reader.confirmCandidateRawDurable(
                sync = owner.handle,
                block = sequence,
                endData = token.rawBytes,
                digest = digest,
                frameCount = frameCount,
                byteSize = byteSize,
                rawSha256 = rawSha256,
                timeoutMs = CANDIDATE_CONFIRM_TIMEOUT_MS,
            )
        }
        if (StrapNativeSession.withFrameWriter { isCurrent(owner, it) }) answer else {
            owner.grant = null
            StrapBlockAnswer.held(StrapBlockAnswer.SYNC_OVER)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        owner.grant = null
        StrapBlockAnswer.held(RAW_NOT_STORED).copy(isStalled = true)
    }

    /** Durable raw copy of the block. Every non-empty `block.forRawCopy` MUST produce a verified receipt before ACK. */
    private suspend fun keepRawCopy(owner: Attempt, block: Block, token: EndToken?, answer: StrapBlockAnswer): RawArchiveReceipt? {
        if (block.forRawCopy.isEmpty()) return null
        val bytes = block.forRawCopy.sumOf { it.size }
        val expectedSha = RawOutboxCodec.sha256Hex(RawOutboxCodec.packFrames(block.forRawCopy))
        val nowSec = wallClockMs() / 1000L
        val result = runCatchingCancellable {
            rawCopy.archive(RawBatchMeta(
                batchId = "hist-${owner.deviceId}-${token?.trim ?: 0L}",
                deviceId = owner.deviceId,
                clockRef = ClockRef(nowSec.toInt(), nowSec.toInt()),
                clockOffsetMs = 0L,
                capturedAt = nowSec,
                startTs = answer.oldestSec ?: nowSec,
                endTs = answer.newestSec ?: nowSec,
                frameCount = block.forRawCopy.size,
                byteSize = bytes,
                sha256Hex = "",
                family = if (owner.identity.family == DeviceFamily.WHOOP5) "whoop5" else "whoop4",
            ), block.forRawCopy)
        }.getOrElse { RawArchiveResult.Failed(it.javaClass.simpleName) }
        val receipt = (result as? RawArchiveResult.Durable)?.receipt?.takeIf {
            it.matches(block.forRawCopy.size, bytes, expectedSha)
        }
        if (receipt == null) {
            val why = (result as? RawArchiveResult.Failed)?.reason ?: "no receipt"
            log("Backfill: the raw copy of a block could not be written ($why) — holding acknowledgement for this block and the rest of this sync so the strap keeps it.")
            return null
        }
        synchronized(lock) { if (active === owner) totals.framesInRawCopy += block.forRawCopy.size }
        // It can be thinned out after seven days, now that the rows are stored.
        if (answer.rowsAreStored) runCatchingCancellable { rawCopy.markDecodedDurable(receipt.batchId, nowSec) }
        return receipt
    }

    private fun record(
        owner: Attempt, block: Block, end: ByteArray, token: EndToken?, answer: StrapBlockAnswer, copy: RawArchiveReceipt?,
    ) {
        val family = owner.identity.family
        val row = OffloadChunkRow(
            attemptId = owner.identity.id,
            idx = block.index,
            endTokenHex = token?.hex.orEmpty(),
            trim = token?.trim ?: 0L,
            secondWord = token?.secondWord ?: 0L,
            endUnix = (Framing.parseFrame(end, family).parsed["unix"] as? Number)?.toLong()?.and(0xFFFFFFFFL) ?: 0L,
            frames = block.came,
            bytes = block.bytes,
            recordsByType = block.types,
            recordsByLayout = answer.layouts,
            crcRejected = answer.leftOut["failedCheck"] ?: 0,
            layoutRejected = answer.leftOut["unknownType"] ?: 0,
            implausibleByCause = answer.leftOut[IMPOSSIBLE]?.let { mapOf("unclassified" to it) }.orEmpty(),
            receivedCount = answer.layouts.values.sum(),
            firstUnix = answer.oldestSec,
            lastUnix = answer.newestSec,
            rawBatchId = copy?.batchId,
            rawSha256 = copy?.sha256,
            withheldReason = answer.heldBecause,
        )
        val isRecorded = runCatchingCancellable { owner.ledger.appendChunk(row) }.getOrDefault(false)
        if (!isRecorded && !hasLoggedUnrecorded) {
            hasLoggedUnrecorded = true
            log("Backfill: the record of this sync could not be written. The history itself is stored and goes on.")
        }
    }

    /** Adds the block to [totals], and gives the counts of its new rows. */
    private fun count(owner: Attempt, block: Block, token: EndToken?, answer: StrapBlockAnswer, willBeTold: Boolean): InsertCounts {
        val new = storedByCore(owner.deviceId, answer.newRows)
        val rows = if (willBeTold) answer.readRows else answer.newRows
        synchronized(lock) {
            if (active !== owner) return new
            totals.frames += block.came
            totals.bytes += block.bytes
            totals.records += answer.records
            totals.rows += READINGS.sumOf { rows[it] ?: 0 }
            totals.motionRows += rows["gravity"] ?: 0
            totals.impossible += answer.leftOut[IMPOSSIBLE] ?: 0
            totals.isStalled = totals.isStalled || answer.isStalled
            totals.cannotStore = totals.cannotStore || answer.isStalled
            totals.hasShortEnd = totals.hasShortEnd || token?.hasSecondWord != true
            totals.firstHeldBecause = totals.firstHeldBecause ?: answer.heldBecause
            totals.heldBecause = answer.heldBecause ?: totals.heldBecause
            if (answer.stopSync) {
                totals.stopSyncRequested = true
            }
        }
        answer.firstLayout?.let(onLayout)
        if (isTracing()) {
            answer.firstLayout?.let { trace(com.noop.analytics.ConnectionTrace.firmwareLine(it, answer.records > 0)) }
            trace("offload progress trim=${token?.trim} sessionRows=${totals.rows} sessionMotion=${totals.motionRows}")
        }
        // The core does not count new steps. They stand in the same record as the movement and are new when that is.
        return new.copy(steps = if ((answer.newRows["gravity"] ?: 0) > 0) answer.readRows["steps"] ?: 0 else 0)
    }

    /** One line for each block. Counts only. */
    private fun line(owner: Attempt, block: Block, token: EndToken?, answer: StrapBlockAnswer, disposition: AckDisposition?): String {
        val fate = when {
            disposition == AckDisposition.SENT -> "submitted to Bluetooth; trim unconfirmed"
            disposition != null -> "the strap was not told (${disposition.wireName})"
            answer.heldBecause != null -> "held (${answer.heldBecause})"
            owner.hasLost -> "not told, because something of this sync got lost"
            else -> "not told, because acknowledgement is off. The strap keeps it"
        }
        return "Backfill: block ${block.index} (trim=${token?.trim ?: "unknown"}) frames=${block.came} records=${answer.records} " +
            "new=${answer.newRows.toSortedMap()} leftOut=${answer.leftOut.toSortedMap()} highRate=${answer.highRate}: $fate"
    }

    private fun complete(owner: Attempt): Completion? {
        val answer = if (owner.endsNow()) owner.reader.end(owner.handle) else null
        answer?.let(::pass)
        return synchronized(lock) {
            if (active !== owner) return@synchronized null
            tracker.onComplete()
            if (answer != null) {
                // The strap can end the sync with a block open. The core has stored its rows, and no answer about a block has them.
                totals.rows = maxOf(totals.rows, READINGS.sumOf { answer.newRows[it] ?: 0 })
                totals.nights = answer.nights
                totals.noFlashCursor = answer.noFlashCursor
                totals.isStalled = totals.isStalled || answer.isStalled
                totals.cannotStore = totals.cannotStore || answer.isStalled
            }
            totals.holdsBack = answer?.holdsBack != false || owner.hasLost || owner.isRefused
            active = null
            Completion(owner.identity, owner.frames.size)
        }
    }

    private fun abortForSample(owner: Attempt) {
        synchronized(lock) {
            if (active !== owner) return
            active = null
        }
        endInBackground(owner)
        log("Backfill: chunk skipped — Sample mode active")
    }

    /** A block can still be with the core when its sync is over. What it stored belongs to that sync, and nothing more of it is done. */
    private fun outlived(owner: Attempt, token: EndToken?): Boolean {
        if (active === owner) return false
        log("Backfill: the sync ended while a block was being stored (trim=${token?.trim ?: "unknown"}). The strap is not told, and sends it again.")
        return true
    }

    private companion object {
        /** What counts as a reading. Events, battery levels and steps come along with them. */
        val READINGS = listOf("hr", "rr", "spo2", "skinTemp", "resp", "gravity")
        const val IMPOSSIBLE = "impossibleDate"
        const val RAW_NOT_STORED = "rawNotStored"
        const val FRAME_MISSED = "frameMissed"
        const val HOST_ACK_SUBMITTED_TIMEOUT_MS = 5_000L
        const val NOTE_LOSS_TIMEOUT_MS = 5_000L
        const val CANDIDATE_CONFIRM_TIMEOUT_MS = 10_000L
    }
}

/** The strap's clock and the phone's at one moment, in seconds. A raw copy says it for its frames; both are the phone's, because the core dates them. */
data class ClockRef(val device: Int, val wall: Int)
