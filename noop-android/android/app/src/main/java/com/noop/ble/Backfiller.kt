package com.noop.ble

import com.noop.core.StrapNativeSession
import com.noop.core.StrapActiveSelection
import com.noop.core.StrapFrameWriter
import com.noop.core.StrapReceiptOwner

import android.content.Context
import android.content.SharedPreferences
import com.noop.ble.ledger.LinkDeviceKey
import com.noop.ble.offload.AckDisposition
import com.noop.ble.offload.ChunkCommitter
import com.noop.ble.offload.ChunkCommitResult
import com.noop.ble.offload.CommittedChunk
import com.noop.ble.offload.DurabilityReceipts
import com.noop.ble.offload.DurabilityStep
import com.noop.ble.offload.EndToken
import com.noop.ble.offload.EndTokenLayout
import com.noop.ble.offload.EndTokenLayoutRegistry
import com.noop.ble.offload.ExpectedCountCheck
import com.noop.ble.offload.ExpectedCountVerdict
import com.noop.ble.offload.HistoryAttemptIdentity
import com.noop.ble.offload.HistoryOffloadLedger
import com.noop.ble.offload.ImplausibleTsClassifier
import com.noop.ble.offload.InMemoryHistoryOffloadLedger
import com.noop.ble.offload.OffloadAttempt
import com.noop.ble.offload.OffloadChunkRow
import com.noop.ble.offload.OffloadEnd
import com.noop.ble.offload.OffloadEndTracker
import com.noop.ble.offload.OffloadMode
import com.noop.ble.offload.RawArchiveReceipt
import com.noop.ble.offload.RawArchiveResult
import com.noop.ble.offload.RawChunkArchiveSink
import com.noop.ble.offload.StepResult
import com.noop.ble.offload.WithheldChunk
import com.noop.data.DynAccelDiag
import com.noop.data.InsertCounts
import com.noop.data.StreamBatch
import com.noop.data.WhoopRepository
import com.noop.data.raw.RawBatchMeta
import com.noop.protocol.BadClockDiagnostics
import com.noop.protocol.ChunkClockDiag
import com.noop.protocol.HistoryMetadata
import com.noop.protocol.DecodedHistoricalFrame
import com.noop.protocol.DeviceFamily
import com.noop.protocol.Framing
import com.noop.protocol.HistoricalMeta
import com.noop.protocol.PacketType
import com.noop.protocol.Whoop5Ecg
import com.noop.protocol.classifyHistoricalMeta
import com.noop.protocol.decodeHistoricalFrame
import com.noop.protocol.extractHistoricalStreamsFromDecoded
import com.noop.protocol.isEmptyRecordFrame
import com.noop.protocol.rejectedHistoricalRecordsFromDecoded
import java.io.IOException
import java.util.TreeMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Historical-offload state machine (idle / backfilling).
 *
 * Direct port of the macOS Swift `Backfiller` (Strand/Collect/Backfiller.swift). It consumes the
 * METADATA frames of an offload — HISTORY_START / repeated HISTORY_END / HISTORY_COMPLETE —
 * accumulating the type-47 records between them into chunks and committing each chunk durably.
 *
 * Per-chunk local safe-trim invariant (unchanged from Swift):
 *   decode known -> persist decoded (durable) -> persist the strap_trim cursor -> ack the trim to
 *   the strap (link-layer confirmed write).
 * A chunk is forgotten by the strap only after its decoded rows are locally durable AND the trim
 * cursor is persisted AND the ack write is confirmed. The phone NEVER waits on a server (there is
 * none — Strand is fully on-device).
 *
 * CRITICAL behaviour preserved from Swift: a high-freq-sync offload sends ONE HISTORY_START then
 * REPEATED HISTORY_ENDs (a chunk-close every ~50 records). So we ack EVERY end and keep
 * accumulating afterwards — we snapshot+clear the accumulated frames on each END but leave the
 * chunk OPEN so subsequent records become the next chunk. An END with no accumulated records is
 * still acked (it advances the strap's trim) — that is how the offload progresses.
 *
 * CONCURRENCY: [ingest] is `suspend` and serialised by [mutex] so START/data/END chunk assembly is
 * never reordered, matching the Swift serial-drain task. The owning [WhoopBleClient] feeds frames
 * in arrival order from a single drain coroutine.
 *
 * RAW CAPTURE: the Swift Backfiller optionally persists ALL raw frames (research toggle, default OFF);
 * the Android data layer has no raw-frame outbox table, so that bulk capture is intentionally omitted
 * here — decoded rows are the product of record and are still durably committed before the trim is
 * advanced, exactly as in the Swift default (raw-off) configuration. The ONE exception is the
 * undecodable-record archive (#77 / #91): record frames that fail decode are persisted via
 * [rejectedSink] BEFORE the trim is acked, because the strap frees acked history and those bytes would
 * otherwise be the user's permanently-lost only copy. See the FLAG in the port notes.
 */
class Backfiller(
    private val repository: WhoopRepository,
    /** The device id captured when an offload begins. MUTABLE so a
     *  WHOOP→WHOOP active-device switch re-points it via [WhoopBleClient.setActiveDeviceId] and the
     *  next attempt attributes to the new id; the single-WHOOP path never reassigns it ("my-whoop"). */
    var deviceId: String,
    private val cursorStore: TrimCursorStore,
    /**
     * Confirms one durably committed `HISTORY_END` chunk to the strap via [CommittedChunk].
     * Returns the exact [AckDisposition]; `last_ack_sent` and [lastAckedTrim] advance ONLY on
     * [AckDisposition.SENT].
     */
    private val ackSink: suspend (CommittedChunk) -> AckDisposition = { AckDisposition.REFUSED_GATE_OFF },
    /**
     * Fires after a chunk's decoded rows are durably committed — i.e. real new data just landed.
     * Lets the client schedule on-device scoring right away instead of leaving fresh history
     * invisible until the next 15-min analysis tick. Empty chunks (metadata-only ENDs) don't fire.
     */
    private val onChunkCommitted: (StreamBatch) -> Unit = {},
    /**
     * Per-console-only chunk hook: a chunk arrived with frames but decoded no rows and held no
     * genuine rejects — pure diagnostic/console output.
     */
    private val onConsoleChunk: () -> Unit = {},
    /** Diagnostic sink into the strap log. */
    private val log: (String) -> Unit = {},
    /**
     * Durable archive for HISTORICAL_DATA record frames that FAILED decode, called BEFORE the chunk
     * is acked. Return false ONLY when the archive could not be made durable.
     */
    private val rejectedSink: (frames: List<ByteArray>, trim: Long, family: DeviceFamily) -> Boolean = { _, _, _ -> false },
    /** The (device, wall) clock reference. Defaults to an identity ref (device == wall == now). */
    var clockRef: ClockRef = ClockRef.identityNow(),
    private val connectionActive: () -> Boolean = { false },
    private val connectionLog: (String) -> Unit = {},
    private val ppgHrSubLagInterp: () -> Boolean = { false },
    /** Live UI/export observation of the historical record layout (`hist_version`). */
    private val firmwareLayout: (Int) -> Unit = {},
    /**
     * Durability-first raw BLE frame archive seam (fsync-before-ACK). Defaults to
     * [RawChunkArchiveSink.NotConfigured] (fail-closed for ACK 23 when `frameCount > 0`).
     */
    private val rawArchiveSink: RawChunkArchiveSink = RawChunkArchiveSink.NotConfigured,
    /**
     * Explicit ACK 23 policy gate for [OffloadStateMachine] ([OffloadEvent.AckEvaluated]).
     * Defaults to `{ false }` (peek-only, fail-closed).
     */
    private val ack23Enabled: () -> Boolean = { false },
    /** Offload ledger provider recording every chunk durably before `last_end_seen` and ACK 23. */
    private val offloadLedgerProvider: (() -> HistoryOffloadLedger)? = null,
    /** Optional firmware-specific expected-count layout; production uses [EndTokenLayoutRegistry.EMPTY]. */
    private val endTokenLayout: EndTokenLayout = EndTokenLayoutRegistry.EMPTY,
    /** Monotonic generation fence provider (wired to `WhoopBleClient`'s link/abort generation). */
    private val generationProvider: () -> Int = { 1 },
    /** Wall-clock millisecond provider (injectable for deterministic unit tests). */
    private val wallClockMs: () -> Long = System::currentTimeMillis,
    private val elapsedClockMs: () -> Long = wallClockMs,
    private val scopedCore: Boolean = false,
    private val offerCoreFrame: (ByteArray) -> Unit = {},
    private val confirmDecodedDurability: (String, EndToken, () -> Boolean, List<ByteArray>, Boolean, Boolean) -> Boolean =
        { _, _, _, _, offeredToCore, _ -> !offeredToCore },
) {
    // Test seam at the boundary between receiving a frame and acquiring the transition lock.
    internal var beforeIngestTransition: suspend () -> Unit = {}
    internal class Attempt(
        val identity: HistoryAttemptIdentity,
        val deviceId: String, val deviceKey: String, val ackAtStart: Boolean, val ledger: HistoryOffloadLedger,
        val writer: StrapFrameWriter?, val selection: StrapActiveSelection,
        val nativeHandle: Long?,
    ) {
        var refusedNativeFrame = false
        private var nativeRetired = false

        fun retireNative() {
            if (nativeHandle != null && !nativeRetired) {
                nativeRetired = true
                com.noop.core.StrapNativeSession.offloadEnded(nativeHandle)
            }
        }

        val diagnostics = DecodeDiagnostics()
        val seenRecordKeys = HashSet<Pair<Long, Long>>()
        val shortfalls = HashMap<String, Int>()
        var discardedFrames = 0
    }
    internal class Ingress(
        val frame: ByteArray,
        val owner: Attempt,
        val onHistoricalDecoded: ((DecodedHistoricalFrame) -> Unit)? = null,
    ) {
        fun withHistoricalAccounting(callback: (DecodedHistoricalFrame) -> Unit): Ingress =
            Ingress(frame, owner, callback)
    }
    @Volatile private var active: Attempt? = null
    internal val activeIdentity get() = active?.identity
    internal fun ownsSelection(identity: HistoryAttemptIdentity?): Boolean = active?.let {
        it.identity === identity && it.selection === StrapNativeSession.activeSelection && it.deviceId == deviceId
    } == true

    internal fun bind(
        frame: ByteArray,
        receipt: StrapReceiptOwner = StrapNativeSession.captureReceiptOwner { deviceId },
    ): Ingress? = synchronized(chunkLock) {
        val attempt = active ?: return@synchronized null
        if (attempt.deviceId != receipt.id || (attempt.writer != null && attempt.writer !== receipt.writer) || attempt.selection !== StrapNativeSession.activeSelection) return@synchronized null
        Ingress(frame, attempt)
    }

    private data class ChunkInput(
        val decodedFrames: List<DecodedHistoricalFrame>,
        val frames: List<ByteArray>,
        val index: Int,
        val bytes: Int,
        val offeredToCore: Boolean,
        val clock: ClockRef,
        val oldestUnix: Long?,
        val newestUnix: Long?,
    )

    private val defaultInMemoryLedger: HistoryOffloadLedger by lazy { InMemoryHistoryOffloadLedger() }
    private fun resolveLedger(): HistoryOffloadLedger = offloadLedgerProvider?.invoke() ?: defaultInMemoryLedger

    /**
     * Emit one Connection & Sync test-mode line iff the mode is on. The cheap [connectionActive] gate is
     * checked BEFORE [build] runs, so the line string is never constructed when the mode is off. Diagnostic
     * only - it never changes the offload path. Mirrors the Swift Backfiller.emitConnection.
     */
    private inline fun emitConnection(build: () -> String) {
        if (!connectionActive()) return
        connectionLog(build())
    }

    /**
     * #547 SESSION-RELATIVE gate: the strap's own GET_DATA_RANGE oldest/newest banked-record markers for
     * the CURRENT offload, set by [WhoopBleClient] when the range reply lands. A record dated months outside
     * this window is wandering-clock pollution even if it clears the absolute 2023-11 floor, so the ingest
     * gate rejects it. null (both) until the range is known — the gate then falls back to the absolute floor
     * only, so behaviour is unchanged on the no-range / replay paths. Cleared in [begin]. Volatile because
     * it's written from the BLE callback thread and read in [finishChunk]. Mirrors Swift Backfiller fields.
     */
    @Volatile
    var sessionOldestUnix: Long? = null

    @Volatile
    var sessionNewestUnix: Long? = null

    /**
     * Verified range sampled for the start of this attempt. WHOOP 4 can reuse its link sample.
     * Logged once; reset by [begin] or link teardown. Never authorizes cursor advance or ACK 23.
     */
    @Volatile
    var sessionRangeAtStart: com.noop.protocol.DataRangeReply.Result.Structured? = null
        set(value) {
            if (value != null && field != null) return
            field = value
            if (value != null) {
                val pages = value.backlogPages
                val mins = value.estimatedBacklogMinutes
                val line = when {
                    pages != null && mins != null ->
                        "Backfill: backlog at session start: $pages pages (about $mins min, estimate)"
                    pages != null ->
                        "Backfill: backlog at session start: $pages pages"
                    else ->
                        "Backfill: backlog at session start: unavailable (ringFault=${value.ringFault})"
                }
                log(line)
            }
        }

    private val offloadController = com.noop.ble.offload.HistoryController.create(
        clock = com.noop.ble.clock.LinkClock(elapsedClockMs),
    )

    /** Read-only snapshot of the current offload state for diagnostics and tests. */
    fun currentOffloadState(): com.noop.ble.offload.HistoryOffloadSnapshot = offloadController.offloadSnapshot

    /** True while a historical offload session is active (compatibility getter backed by [offloadController]). */
    val isBackfilling: Boolean
        get() = offloadController.offloadSnapshot.let { !it.isIdle && !it.isComplete }

    /** Serialises the suspend [ingest] calls so chunk boundaries are never crossed concurrently. */
    private val mutex = Mutex()

    /** Guards [chunk] and offload transitions across ingest vs begin/timeout/linkEnded. */
    private val chunkLock = Any()

    /** Buffered single-pass decoded frames for the current open chunk (between START and the next END). */
    private val chunk = ArrayList<DecodedHistoricalFrame>()
    private var bankedByCore = false // protected by chunkLock; captured with each completed chunk

    /** Whether a chunk is currently open and accumulating frames. */
    private val chunkOpen: Boolean
        get() = offloadController.offloadSnapshot.isChunkOpen

    /** Apply a transition only while the originating attempt owns the state. */
    private fun transitionOffloadForSession(
        owner: Attempt,
        event: com.noop.ble.offload.HistoryOffloadInput,
    ): com.noop.ble.offload.HistoryOffloadStepResult? =
        synchronized(chunkLock) {
            if (active !== owner) return@synchronized null
            offloadController.stepOffload(event)
        }

    /** Total reported biometric rows, including native decoder offers on core-banked chunks. */
    var sessionRowsPersisted = 0
        private set
    private var sessionCoreRowsOffered = 0
    private var sessionCoreRrOffered = 0

    internal fun countNativeOffers(rows: Int, rr: Int) {
        sessionCoreRowsOffered += rows
        sessionCoreRrOffered += rr
    }


    internal data class SessionRows(val total: Int, val coreOffered: Int) {
        fun diagnostic() = "coreOffered=$coreOffered insertedByKotlin=${total - coreOffered}"
    }

    internal fun sessionRows(): SessionRows = synchronized(chunkLock) {
        SessionRows(sessionRowsPersisted, sessionCoreRowsOffered)
    }

    /** #1008/#1118 PRE-STORAGE R-R census, accumulated across the session. Twin of the Swift fields.
     *  `offered` is what the decoder handed over; `inserted` is what survived the store's conflict key.
     *  The per-second histogram sums per chunk (a second split across chunks counts in both — an edge
     *  artifact only); `ratio`, built from exact sums over the exact span, is the decisive number. */
    var sessionRrOffered = 0
    var sessionRrInserted = 0
    var sessionRrSumMs = 0
    var sessionRrMinTs: Int? = null
    var sessionRrMaxTs: Int? = null
    val sessionRrHist = mutableListOf(0, 0, 0, 0)
    val sessionRrGapHist = mutableListOf(0, 0, 0, 0, 0, 0, 0, 0)
    val sessionRrFill = mutableListOf(0, 0, 0, 0)

    /** #42: set by [begin] when this session continues an auto-continue burst (#364) that already banked
     *  rows in an earlier session, so a trim=0xFFFFFFFF END here reads as "caught up", not "no history".
     *  Without it, the fresh session's `sessionRowsPersisted` is 0 and the scary "charge to 100%" line
     *  false-fires on the empty tail of a sync that just offloaded real records. */
    var continuedAfterRows = false
        private set
    /** The strap's last wrist event on this link was WRIST_OFF when this session began. Taken once per session so the
     *  no-cursor line and the client's empty-sync verdict read the same wrist state. Mirrors Swift. */
    var strapOffWrist = false
        private set
    /** #57: true the moment ANY chunk's persist (decoded rows / reject archive / raw outbox / trim cursor)
     *  fails this session, backed directly by [offloadState] being [OffloadState.PersistStalled]. While set,
     *  [OffloadStateMachine] structurally refuses [OffloadEvent.ChunkEnded] and never emits ACK 23 or
     *  advances the trim cursor — not even for a subsequent empty/metadata END. A fresh session ([begin])
     *  resets it via [OffloadEvent.AbortOrReset]. */
    val persistStalled: Boolean
        get() = offloadController.offloadSnapshot.isPersistStalled

    /**
     * Moves on a new offload, timeout, or link loss. An END checks it again after suspension so it cannot
     * carry an ACK or session counters over to a later attempt.
     */
    @Volatile private var session = 0
        private set
    var sessionMotionRows = 0
        private set
    /**
     * #727: skin-temp samples banked this session. WHOOP 4.0 carries skin temp (and the raw SpO2 channel)
     * ONLY in its full DSP sleep records; a strap banking HR/RR-only records reports 0 here even on a
     * healthy-looking sync, so surfacing it makes "skin temp never appears" reports self-diagnosing. Mirrors
     * the Swift Backfiller.
     */
    var sessionSkinTempRows = 0
        private set

    /** #2019: this session's v26 optical windows, and what they carried. See [ppgWaveformCensusLine]. */
    var sessionPpgWindows = 0
        private set
    var sessionPpgWithBase = 0
        private set
    var sessionPpgSaturated = 0
        private set
    var sessionPpgBaseMin: Long? = null
        private set
    var sessionPpgBaseMax: Long? = null
        private set
    private val sessionNightKeys = HashSet<Long>()
    val sessionNights: Int get() = sessionNightKeys.size

    /**
     * Logged once per session when the strap reports trim=0xFFFFFFFF — the "no valid flash cursor"
     * sentinel: it has no banked history to offload (a clock/charge state, not a decode bug).
     */
    private var loggedNoCursor = false

    /** #1754: whether THIS session saw the trim=0xFFFFFFFF "no valid flash cursor" sentinel. Exposed so
     *  the empty-offload banner can distinguish the clock/charge state (no cursor — the existing copy is
     *  correct) from a strap that has a valid, advancing flash cursor but banks no sensor records (NOT a
     *  clock problem — points at the sensor front-end or power). Read-only from outside. */
    val sawNoFlashCursor: Boolean get() = loggedNoCursor

    /**
     * #773: logged once per session the first time a HISTORY_END's own timestamp is dated implausibly far
     * in the FUTURE (a corrupt strap RTC). Distinct from #547's per-record drop tally: this fires on the
     * chunk metadata's own clock, the earliest visible tell that the strap's RTC is bogus. Reset in [begin].
     */
    private var loggedFutureRtc = false

    /**
     * The trim cursor of the LAST chunk this Backfiller acked (durably persisted + confirmed to the
     * strap). Survives across sessions on the same connection so the auto-continue gate (#364) can ask
     * "did the offload actually advance the strap's trim this session?" — the spin-detector signal that
     * stops it re-kicking forever when the cursor is frozen. null until the first ack. NOT reset in
     * [begin] (it's a cross-session high-water mark, not a per-session tally). Mirrors Swift
     * `Backfiller.lastAckedTrim`.
     */
    @Volatile
    var lastAckedTrim: Long? = null
        private set

    /**
     * #1992: reject frames still allowed to hex-dump (see [hexDumpAllowance]).
     *
     * Deliberately NOT reset in [begin], for the same reason as [lastAckedTrim]: the thing being
     * protected is the ROLLING LOG, which belongs to the process, not to one offload session. The
     * auto-continue re-kicks up to 24 sessions per connection, so a per-session budget would allow
     * 24 x 24 frames and flood the buffer exactly as before, which is the shape the reporter hit.
     */
    private var rejectHexBudget: Int = REJECT_HEX_DUMP_BUDGET
    /** Reject frames seen this session, so the suppression line can say what it stopped showing. */
    private var rejectFramesSeen: Int = 0
    private var rejectHexSuppressedNoted: Boolean = false

    internal class DecodeDiagnostics {
        val loggedLayoutVersions = HashSet<Int>()
        var chunkIndex = 0
        var spo2Dumped = 0
        val spo2DumpedByVersion = HashMap<Int, Int>()
        var spo2Examined = 0
        var loggedImplausibleClock = false
        var droppedImplausible = 0
        val unhandledPacketTypes = mutableMapOf<String, Int>()
        val dynAccel = DynAccelDiag()
    }

    // Keep the completed attempt's summary readable after COMPLETE or timeout.
    @Volatile private var lastDiagnostics = DecodeDiagnostics()
    val sessionDroppedImplausible get() = lastDiagnostics.droppedImplausible
    val sessionUnhandledPacketTypes get() = lastDiagnostics.unhandledPacketTypes
    val sessionDynAccel get() = lastDiagnostics.dynAccel

    /** Per-attempt offload ledger & classifier tracking (W3.3). */
    var sessionDecodedRecords: Int = 0
        private set
    var sessionFrames: Int = 0
        private set
    var sessionBytes: Int = 0
        private set
    var sessionRawRetained = 0
        private set
    var sessionChunks: Int = 0
        private set
    var sessionAcksSent: Int = 0
        private set
    private var ledgerChunkIdx: Int = 0
    private val endTracker = OffloadEndTracker()
    private var lastProcessedEndTokenHex: String? = null
    private val acceptedEndTokens = HashSet<EndToken>()
    var receivedLocalOnlyEnd = false
        private set
    @Volatile var withheldStep: DurabilityStep? = null
        private set
    @Volatile var withheldReason: String? = null
        private set
    private var blockFurtherAcks = false

    val repeatedPeekEnd: Boolean get() = synchronized(chunkLock) {
        active?.let { it.identity.family == DeviceFamily.WHOOP5 && !it.ackAtStart } == true && !persistStalled && endTracker.lastFrameWasEnd &&
            endTracker.endRepeats >= com.noop.ble.offload.OffloadEndClassifier.STRAP_END_REPEAT_THRESHOLD
    }
    val sessionEndRepeats: Int get() = endTracker.maxEndRepeats
    val sessionTotalFramesSeen: Int get() = endTracker.totalFrames

    fun classifyIdleTimeout(nowMs: Long = elapsedClockMs()): Pair<OffloadEnd, Long?> =
        endTracker.classifyIdleTimeout(nowMs = nowMs, persistStalled = persistStalled)

    fun msSinceLastEnd(nowMs: Long = elapsedClockMs()): Long? = endTracker.msSinceLastEnd(nowMs)

    internal data class SelectedOwner(val id: String, val selection: StrapActiveSelection)

    internal fun selectedOwner() = StrapNativeSession.withFrameWriter { SelectedOwner(deviceId, StrapNativeSession.activeSelection) }

    /**
     * Called by [WhoopBleClient] when the strap signals a historical offload is beginning.
     * chunkOpen starts TRUE: the biometric replay streams records immediately and sends one
     * HISTORY_START then repeated HISTORY_ENDs, so we must accumulate from the outset.
     * Returns true once the attempt belongs to the selected owner. A superseded reservation ends
     * in the ledger before the caller releases its lease.
     */
    @Synchronized
    internal fun begin(
        family: DeviceFamily = DeviceFamily.WHOOP4,
        continuedAfterRows: Boolean = false,
        strapOffWrist: Boolean = false,
        bankedByCore: Boolean = false,
        attemptId: Long = 0L,
        generation: Int = generationProvider(),
        deviceKey: String? = null,
        expectedOwner: SelectedOwner = selectedOwner(),
        attemptAckEnabled: Boolean = ack23Enabled(),
        beginCore: () -> Boolean = { bankedByCore },
    ): Boolean {
        val startSession = session
        val (ownerId, expectedSelection) = expectedOwner
        val key = deviceKey ?: LinkDeviceKey.of(ownerId)
        val ledger = resolveLedger()
        val trigger = if (continuedAfterRows) "auto-continue" else "backfill"
        val sequence = startSession + 1
        val id = if (attemptId > 0) attemptId else ledger.startAttempt(OffloadAttempt(
            deviceKey = key, sessionSeq = sequence, trigger = trigger,
            family = if (family == DeviceFamily.WHOOP5) "whoop5" else "whoop4",
            mode = if (attemptAckEnabled) OffloadMode.ACK else OffloadMode.PEEK, startedAtMs = wallClockMs(),
        ))
        val bound = StrapNativeSession.withFrameWriter { writer ->
            synchronized(chunkLock) {
                if (session != startSession || expectedSelection !== StrapNativeSession.activeSelection || deviceId != ownerId) {
                    return@withFrameWriter false
                }
                resetSessionCounters(continuedAfterRows, strapOffWrist)
                active?.retireNative()
                val handle = offloadController.nextNativeHandle()
                this.bankedByCore = (writer == null || writer.id == ownerId) && beginCore()
                if (this.bankedByCore && scopedCore) {
                    this.bankedByCore = writer != null && com.noop.core.StrapNativeSession.beginAttempt(handle, continuedAfterRows)
                }
                session = sequence
                val attempt = Attempt(
                    HistoryAttemptIdentity(id, generation, session, family), ownerId, key, attemptAckEnabled,
                    ledger, writer, expectedSelection, handle.takeIf { scopedCore && this.bankedByCore },
                )
                chunk.clear()
                // #57: fresh session starts un-stalled by resetting any prior terminal/active state to Idle.
                if (!offloadController.offloadSnapshot.isIdle) {
                    offloadController.stepOffload(com.noop.ble.offload.HistoryOffloadInput.AbortOrReset("new-session"))
                }
                offloadController.stepOffload(
                    com.noop.ble.offload.HistoryOffloadInput.StartSession(
                        session = attempt.identity.session,
                        trigger = trigger,
                    ),
                )
                offloadController.stepOffload(com.noop.ble.offload.HistoryOffloadInput.ChunkOpened)
                lastDiagnostics = attempt.diagnostics
                active = attempt
                true
            }
        }
        if (!bound) {
            ledger.finishAttempt(id, com.noop.ble.offload.OffloadAttemptFinish(
                endedAtMs = wallClockMs(), end = OffloadEnd.ABORTED, recordsDecoded = 0, frames = 0,
                bytes = 0, chunks = 0, summary = "Selection or session changed before history admission",
            ))
        }
        return bound
    }

    private fun resetSessionCounters(continuedAfterRows: Boolean, strapOffWrist: Boolean) {
        this.continuedAfterRows = continuedAfterRows
        this.strapOffWrist = strapOffWrist
        sessionRowsPersisted = 0
        sessionCoreRowsOffered = 0
        sessionCoreRrOffered = 0
        sessionDecodedRecords = 0
        sessionFrames = 0
        sessionBytes = 0
        sessionRawRetained = 0
        sessionChunks = 0
        sessionAcksSent = 0
        ledgerChunkIdx = 0
        endTracker.reset()
        withheldStep = null
        withheldReason = null
        receivedLocalOnlyEnd = false
        lastProcessedEndTokenHex = null
        acceptedEndTokens.clear()
        blockFurtherAcks = false
        sessionPpgWindows = 0
        sessionPpgWithBase = 0
        sessionPpgSaturated = 0
        sessionPpgBaseMin = null
        sessionPpgBaseMax = null
        sessionRrOffered = 0
        sessionRrInserted = 0
        sessionRrSumMs = 0
        sessionRrMinTs = null
        sessionRrMaxTs = null
        for (i in 0 until 4) sessionRrHist[i] = 0
        for (i in 0 until 8) sessionRrGapHist[i] = 0
        for (i in 0 until 4) sessionRrFill[i] = 0
        sessionMotionRows = 0
        sessionSkinTempRows = 0
        sessionNightKeys.clear()
        loggedNoCursor = false
        loggedFutureRtc = false
        // #547: the range markers belong to a connection's GET_DATA_RANGE, which the client re-sets per
        // connect; clear them so a fresh session never reuses a previous strap's window (the client
        // re-publishes them as soon as the range reply arrives).
        sessionOldestUnix = null
        sessionNewestUnix = null
        sessionRangeAtStart = null
    }

    /**
     * Feed one complete (reassembled) BLE frame into the state machine. Suspends while a chunk is
     * persisted so chunk boundaries are never crossed concurrently. Port of Swift `ingest(_:)`.
     */
    suspend fun ingest(frame: ByteArray) {
        val ingress = bind(frame) ?: return
        ingest(ingress) {}
    }

    /** The attempt keeps its original Kotlin owner even if its queued frames outlive a switch. */
    private fun offerAttemptFrame(owner: Attempt, frame: ByteArray): Boolean = StrapNativeSession.withFrameWriter { writer ->
        if (active !== owner || generationProvider() != owner.identity.generation || owner.writer !== writer || owner.deviceId != deviceId || owner.selection !== StrapNativeSession.activeSelection) return@withFrameWriter false
        if (owner.nativeHandle != null) com.noop.core.StrapNativeSession.offerAttemptFrame(owner.nativeHandle, frame)
        else { offerCoreFrame(frame); true }
    }

    internal data class Completion(val attempt: HistoryAttemptIdentity, val discardedFrames: Int)

    internal suspend fun ingest(ingress: Ingress, onBankedOffload: (InsertCounts) -> Unit): Completion? {
        mutex.withLock {
            val frame = ingress.frame
            val owner = ingress.owner
            if (owner !== active) return null
            val family = owner.identity.family
            beforeIngestTransition()
            val rawType = HistoryMetadata.rawType(frame, family)
            if (rawType == PacketType.HISTORICAL_DATA.rawValue) {
                val isHighRate = family == DeviceFamily.WHOOP5 && com.noop.ble.offload.bankedHighRate(frame)
                val shouldOffer = synchronized(chunkLock) {
                    if (active !== owner) return null
                    bankedByCore && isBackfilling && !persistStalled && !isHighRate
                }
                if (shouldOffer && !offerAttemptFrame(owner, frame)) owner.refusedNativeFrame = true
                // RC-H6 T3-1: verify + decode HISTORICAL_DATA ONCE on ioScope (never via Framing.parseFrame)
                // and reuse this DecodedHistoricalFrame across accounting, stream extraction, tallies,
                // Spo2ReTrace, ImplausibleTsClassifier, and rejectedHistoricalRecords.
                val decodedFrame = decodeHistoricalFrame(frame, family, isBankedHighRate = isHighRate)
                ingress.onHistoricalDecoded?.invoke(decodedFrame)
                synchronized(chunkLock) {
                    if (active !== owner) return null
                    if (chunkOpen) {
                        val buffered = offloadController.stepOffload(
                            com.noop.ble.offload.HistoryOffloadInput.FrameBuffered,
                        )
                        if (buffered.accepted) {
                            chunk.add(decodedFrame)
                            endTracker.onDataFrame()
                        }
                    }
                }
                return null
            }
            val parsed = Framing.parseFrame(frame, family)
            val meta = classifyHistoricalMeta(parsed)
            val isHighRate = family == DeviceFamily.WHOOP5 && com.noop.ble.offload.bankedHighRate(frame)
            if (!EndToken.isEndEnvelope(frame, family)) {
                val shouldOffer = synchronized(chunkLock) {
                    if (active !== owner) return null
                    bankedByCore && isBackfilling && !persistStalled && !isHighRate
                }
                if (shouldOffer && !offerAttemptFrame(owner, frame)) owner.refusedNativeFrame = true
            }
            when {
                meta is HistoricalMeta.Start -> synchronized(chunkLock) {
                    if (active !== owner) return null
                    endTracker.onStart()
                    owner.discardedFrames += chunk.size
                    chunk.clear()
                    val cur = offloadController.offloadSnapshot
                    when {
                        cur.isPersistStalled -> {
                            // #57: a mid-session HISTORY_START must never un-stall PersistStalled;
                            // only a fresh session via begin() resets the stall latch.
                        }
                        cur.isIdle -> {
                            if (session == 0) session = 1
                            offloadController.stepOffload(
                                com.noop.ble.offload.HistoryOffloadInput.StartSession(session, "history-start"),
                            )
                            offloadController.stepOffload(com.noop.ble.offload.HistoryOffloadInput.ChunkOpened)
                        }
                        cur.isDrainLeased -> {
                            offloadController.stepOffload(com.noop.ble.offload.HistoryOffloadInput.ChunkOpened)
                        }
                        cur.isPacingNextChunk -> {
                            offloadController.stepOffload(com.noop.ble.offload.HistoryOffloadInput.NextChunkRequested)
                        }
                        cur.isChunkOpen -> {
                            offloadController.clearOpenChunkFrames()
                        }
                        cur.isComplete -> {
                            val priorSession = cur.session ?: session
                            offloadController.stepOffload(
                                com.noop.ble.offload.HistoryOffloadInput.AbortOrReset("restart-on-history-start"),
                            )
                            offloadController.stepOffload(
                                com.noop.ble.offload.HistoryOffloadInput.StartSession(priorSession, "history-start"),
                            )
                            offloadController.stepOffload(com.noop.ble.offload.HistoryOffloadInput.ChunkOpened)
                        }
                        else -> Unit
                    }
                }
                meta is HistoricalMeta.End -> finishChunk(owner, meta.unix, meta.trim, frame, onBankedOffload)
                parsed.ok && EndToken.isEndEnvelope(frame, family) -> {
                    // Checksum-valid but truncated HISTORY_END lacking a complete 4-byte trim_cursor:
                    // retain buffered chunk frames locally and withhold cursor/ACK without falsely
                    // poisoning PersistStalled (P0 #2).
                    val unix = (parsed.parsed["unix"] as? Number)?.toLong()?.and(0xFFFFFFFFL) ?: 0L
                    finishChunk(owner, unix, 0L, frame, onBankedOffload)
                }
                meta is HistoricalMeta.Complete -> synchronized(chunkLock) {
                    if (active !== owner) return null
                    owner.retireNative()
                    endTracker.onComplete()
                    val discarded = owner.discardedFrames + chunk.size
                    chunk.clear()
                    val snap = offloadController.offloadSnapshot
                    if (!snap.isIdle && !snap.isPersistStalled) {
                        val finished = offloadController.stepOffload(
                            com.noop.ble.offload.HistoryOffloadInput.AbortOrReset("history-complete"),
                        )
                        if (finished.accepted) {
                            active = null
                            return Completion(owner.identity, discarded)
                        }
                    }
                }
                else -> synchronized(chunkLock) {
                    if (active !== owner) return null
                    if (chunkOpen) {
                        val buffered = offloadController.stepOffload(
                            com.noop.ble.offload.HistoryOffloadInput.FrameBuffered,
                        )
                        if (buffered.accepted) {
                            chunk.add(
                                DecodedHistoricalFrame(
                                    frame = frame,
                                    rawType = rawType ?: -1,
                                    isBankedHighRate = isHighRate,
                                    check = null,
                                    payloadLimit = frame.size,
                                    histVersion = null,
                                    historicalRecord = null,
                                    v26Record = null,
                                    v16EcgInner = null,
                                    v16EcgParsed = null,
                                    v16IsShapeValid = false,
                                    parsedOther = parsed,
                                ),
                            )
                            endTracker.onDataFrame()
                        }
                    }
                }
            }
        }
        return null
    }

    /**
     * Commit one HISTORY_END chunk in strict durability-first order:
     * decode & tally implausible causes + in-session duplicates -> insert decoded -> archive
     * rejected -> rawArchive.archive -> ledger.appendChunk -> cursor.set(last_end_seen) ->
     * ChunkCommitter.commit -> (if Committed & ACK ON) ackSink(chunk) -> (only on SENT)
     * cursor.set(last_ack_sent) + lastAckedTrim + ledger.markChunkAck(SENT).
     */
    private suspend fun finishChunk(owner: Attempt, unix: Long, trim: Long, endFrame: ByteArray, onBankedOffload: (InsertCounts) -> Unit) {
        val family = owner.identity.family
        val deviceId = owner.deviceId
        val ackAtStart = owner.ackAtStart
        val nowMs = wallClockMs()
        val endToken = EndToken.parse(endFrame, family)?.takeIf { it.trim == trim }
        val peek = family == DeviceFamily.WHOOP5 && !ackAtStart
        val identity = if (peek) HistoryMetadata.endBody(endFrame, family) else endToken?.hex
        val reportFuture = synchronized(chunkLock) {
            (active === owner && trim != 0xFFFFFFFFL && !loggedFutureRtc && isCorruptFutureRtc(unix, nowMs / 1000L)).also {
                if (it) loggedFutureRtc = true
            }
        }
        if (reportFuture) log(futureRtcLine(unix, nowMs / 1000L))
        val input = synchronized(chunkLock) {
            if (active !== owner) return
            if (family == DeviceFamily.WHOOP5 && endToken?.hasSecondWord != true) {
                receivedLocalOnlyEnd = true
                bankedByCore = false
            }
            if (identity != null) {
                endTracker.onEnd(identity, elapsedClockMs())
                if (chunk.isEmpty() && (if (peek) endTracker.endRepeats > 0 else lastProcessedEndTokenHex == identity)) return
            }
            val snap = offloadController.offloadSnapshot
            if (snap.isDrainLeased) {
                offloadController.stepOffload(com.noop.ble.offload.HistoryOffloadInput.ChunkOpened)
            } else if (snap.isPacingNextChunk) {
                offloadController.stepOffload(com.noop.ble.offload.HistoryOffloadInput.NextChunkRequested)
            }
            val ended = offloadController.stepOffload(com.noop.ble.offload.HistoryOffloadInput.ChunkEnded)
            if (!ended.accepted || ended.action != com.noop.ble.offload.HistoryOffloadActionKind.PERSIST_RAW_OUTBOX) {
                return
            }
            val decodedFrames = ArrayList(chunk)
            chunk.clear()
            val frames = ArrayList<ByteArray>(decodedFrames.size)
            var bytes = 0
            for (entry in decodedFrames) {
                frames.add(entry.frame)
                bytes += entry.frame.size
            }
            sessionFrames += frames.size
            sessionBytes += bytes
            sessionChunks += 1
            ChunkInput(decodedFrames, frames, ++ledgerChunkIdx, bytes, bankedByCore, clockRef, sessionOldestUnix, sessionNewestUnix)
        }
        val (decodedFrames, frames, chunkIdx, frameBytes, offeredToCore) = input
        val ledger = owner.ledger
        val activeAttemptId = owner.identity.id
        val expectedCount = endToken?.let {
            endTokenLayout.expectedCount(endFrame, family, Framing.payloadLimit(endFrame, family))
        }
        val chunkRecordKeys = expectedCount?.let { HashSet<Pair<Long, Long>>() }
        val recordsByType = TreeMap<String, Int>()
        val recordsByLayout = TreeMap<String, Int>()
        var crcRejected = 0
        var layoutRejected = 0
        var receivedHistRecords = 0
        var decodedHistRecords = 0
        var implausibleWireMap: Map<String, Int> = emptyMap()
        var duplicatesInSession = 0
        var firstUnix: Long? = null
        var lastUnix: Long? = null
        var rejectedCount = 0
        var rawReceipt: RawArchiveReceipt? = null
        var committed: StreamBatch? = null
        val stepResults = LinkedHashMap<DurabilityStep, StepResult>()

        fun buildChunkRow(withheldStep: String? = null, withheldReason: String? = null): OffloadChunkRow =
            OffloadChunkRow(
                attemptId = activeAttemptId,
                idx = chunkIdx,
                endTokenHex = endToken?.hex.orEmpty(),
                trim = trim,
                secondWord = endToken?.secondWord ?: 0L,
                endUnix = unix,
                frames = frames.size,
                bytes = frameBytes,
                recordsByType = recordsByType,
                recordsByLayout = recordsByLayout,
                crcRejected = crcRejected,
                layoutRejected = layoutRejected,
                implausibleByCause = implausibleWireMap,
                duplicatesInSession = duplicatesInSession,
                expectedCount = expectedCount,
                receivedCount = receivedHistRecords,
                firstUnix = firstUnix,
                lastUnix = lastUnix,
                rawBatchId = rawReceipt?.batchId,
                rawSha256 = rawReceipt?.sha256,
                withheldStep = withheldStep,
                withheldReason = withheldReason,
                ackDisposition = null,
            )

        fun commit(expected: ExpectedCountVerdict = ExpectedCountVerdict.Unavailable): ChunkCommitResult = synchronized(chunkLock) {
            ChunkCommitter.commit(
                owner = owner.identity,
                activeOwner = activeIdentity,
                activeGeneration = generationProvider(),
                chunkIndex = chunkIdx,
                token = endToken,
                frameCount = frames.size,
                rejectedCount = rejectedCount,
                receipts = DurabilityReceipts(stepResults.toMap(), rawReceipt),
                expectedCountVerdict = expected,
            )
        }

        fun hold(step: DurabilityStep, reason: String, rowAlreadyWritten: Boolean = false) {
            synchronized(chunkLock) {
                if (active !== owner) return
                withheldStep = step
                withheldReason = reason
                stepResults[step] = StepResult.Failed(reason)
                check(commit() is WithheldChunk)
                transitionOffloadForSession(owner, com.noop.ble.offload.HistoryOffloadInput.RawOutboxFsyncFailed(reason))
            }
            runCatching {
                if (rowAlreadyWritten) ledger.markChunkWithheld(activeAttemptId, chunkIdx, step.name, reason)
                else ledger.appendChunk(buildChunkRow(step.name, reason))
            }
        }

        val confirmEnd = endToken?.hasSecondWord == true && (family == DeviceFamily.WHOOP4 || (ackAtStart && !receivedLocalOnlyEnd && ack23Enabled()))
        fun receiptOwnerCurrent(writer: StrapFrameWriter?) =
            active === owner && generationProvider() == owner.identity.generation &&
                owner.selection === StrapNativeSession.activeSelection && owner.writer === writer &&
                owner.deviceId == this.deviceId && (family != DeviceFamily.WHOOP5 || ack23Enabled())
        val decodedDurable = try {
            if (confirmEnd && offeredToCore && owner.nativeHandle != null) {
                !owner.refusedNativeFrame && offloadController.confirmCoreEnd(owner.nativeHandle, { receipt ->
                    StrapNativeSession.withFrameWriter { writer ->
                        receiptOwnerCurrent(writer) && com.noop.core.StrapNativeSession.offerAttemptEnd(owner.nativeHandle, receipt, endFrame)
                    }
                }) { attempt, receipt ->
                    StrapNativeSession.awaitReceipt(attempt, receipt, 10_000L) && StrapNativeSession.withFrameWriter(::receiptOwnerCurrent)
                }
            } else !confirmEnd || confirmDecodedDurability(owner.deviceKey, checkNotNull(endToken), {
                (family != DeviceFamily.WHOOP5 || ack23Enabled()) && offerAttemptFrame(owner, endFrame)
            }, frames, offeredToCore, ackAtStart)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
        if (outlived(owner, trim, stored = false)) return
        if (frames.isEmpty()) {
            stepResults[DurabilityStep.DECODED_ROWS] = StepResult.Durable
            stepResults[DurabilityStep.REJECTED_ARCHIVE] = StepResult.NotApplicable
            stepResults[DurabilityStep.RAW_ARCHIVE] = StepResult.NotApplicable
        } else {
            val ref = input.clock
            val wallNowSec = maxOf(ref.wall.toLong(), nowMs / 1000L)
            val dailyDecodedFrames = if (family == DeviceFamily.WHOOP5) {
                decodedFrames.filterNot { it.isBankedHighRate }
            } else {
                decodedFrames
            }
            val decoded = extractHistoricalStreamsFromDecoded(
                dailyDecodedFrames, ref.device, ref.wall, family,
                wallNow = wallNowSec,
                sessionOldestUnix = input.oldestUnix, sessionNewestUnix = input.newestUnix,
                ppgHrSubLagInterp = ppgHrSubLagInterp(),
            )
            val diagnostics = owner.diagnostics
            if (outlived(owner, trim, stored = false)) return
            diagnostics.chunkIndex += 1
            ChunkClockDiag.line(diagnostics.chunkIndex, ref.device, ref.wall, decoded.rr.map { it.ts })
                ?.let { log(it) }

            val layoutsInChunk = LinkedHashMap<Int, Boolean>()   // version -> any record carried a signal
            for (entry in decodedFrames) {
                val ptype = entry.rawType
                val typeName = if (ptype >= 0) Framing.typeName(ptype) else "short"
                recordsByType[typeName] = (recordsByType[typeName] ?: 0) + 1
                if (ptype == PacketType.HISTORICAL_DATA.rawValue) {
                    // Count only unique decodable packets as received for an END-declared count.
                    if (entry.check?.ok != true) {
                        crcRejected++
                        continue
                    }
                    val d = entry.historicalRecord
                    if (d == null) {
                        layoutRejected++
                        continue
                    }
                    decodedHistRecords++
                    val v = d.histVersion
                    val layoutKey = "v$v"
                    recordsByLayout[layoutKey] = (recordsByLayout[layoutKey] ?: 0) + 1
                    layoutsInChunk[v] = (layoutsInChunk[v] ?: false) || d.carriesSignal
                    val recUnix = d.unix
                    val recIdx = d.recordIndex
                    val key = if (recUnix != null && recIdx != null) recUnix to recIdx else null
                    if (key != null && !owner.seenRecordKeys.add(key)) duplicatesInSession++
                    if (key == null || chunkRecordKeys?.add(key) != false) receivedHistRecords++
                    if (recUnix != null && recUnix in com.noop.protocol.MIN_PLAUSIBLE_UNIX..wallNowSec) {
                        firstUnix = minOf(firstUnix ?: recUnix, recUnix)
                        lastUnix = maxOf(lastUnix ?: recUnix, recUnix)
                    }
                }
            }
            val firstLayout = layoutsInChunk.keys.firstOrNull()
            for ((v, carriesSignal) in layoutsInChunk) {
                if (!diagnostics.loggedLayoutVersions.add(v)) continue
                log("Backfill: historical records use layout v$v")
                val support = com.noop.protocol.historicalLayoutSupport(
                    version = v, family = family, hasHeartRate = carriesSignal,
                    hasGravity = false, hasPpgWaveform = false,
                )
                when (support) {
                    com.noop.protocol.HistoricalLayoutSupport.UNMAPPED ->
                        log(
                            "Historical records use firmware layout v$v, which NOOP doesn't decode yet: " +
                                "those records carry no heart rate or motion, so any night made only of them " +
                                "can't be staged from the strap. A strap emitting a mix of layouts still " +
                                "stages the nights it can. Please report this (issue #1992).",
                        )
                    com.noop.protocol.HistoricalLayoutSupport.DECODES_WITHOUT_NAMED_SIGNAL ->
                        log(
                            "Historical records use firmware layout v$v. NOOP decodes it, but these records " +
                                "carry no per-second heart rate and no motion (they hold raw sensor channels " +
                                "nothing scores yet), so any night made only of them can't be staged from the " +
                                "strap. A strap emitting a mix of layouts still stages the nights it can. " +
                                "Please report this (issue #1992).",
                        )
                    com.noop.protocol.HistoricalLayoutSupport.DECODES_INTO_ITS_OWN_STREAM ->
                        log(
                            "Historical records use firmware layout v$v: a flash-banked ECG reading. NOOP " +
                                "stores these records whole and reads nothing from them (issue #752) - no " +
                                "rhythm interpretation, no alerts. Nothing is missing and nothing needs " +
                                "reporting.",
                        )
                    com.noop.protocol.HistoricalLayoutSupport.SUPPORTED -> Unit
                }
                if (v == firstLayout) {
                    synchronized(chunkLock) { if (active === owner) firmwareLayout(v) }
                    emitConnection {
                        com.noop.analytics.ConnectionTrace.firmwareLine(
                            v,
                            support != com.noop.protocol.HistoricalLayoutSupport.UNMAPPED,
                        )
                    }
                }
            }
            if (diagnostics.spo2Dumped < com.noop.analytics.Spo2ReTrace.MAX_SAMPLES &&
                diagnostics.spo2Examined < com.noop.analytics.Spo2ReTrace.MAX_EXAMINED &&
                connectionActive()
            ) {
                for (entry in decodedFrames) {
                    if (diagnostics.spo2Dumped >= com.noop.analytics.Spo2ReTrace.MAX_SAMPLES) break
                    if (diagnostics.spo2Examined >= com.noop.analytics.Spo2ReTrace.MAX_EXAMINED) break
                    diagnostics.spo2Examined++
                    val d = entry.historicalRecord ?: continue
                    val recUnix = d.unix ?: continue
                    val ver = d.histVersion
                    val dumpedForVer = diagnostics.spo2DumpedByVersion[ver] ?: 0
                    if (dumpedForVer >= com.noop.analytics.Spo2ReTrace.MAX_PER_VERSION) continue
                    connectionLog(
                        com.noop.analytics.Spo2ReTrace.recordLine(
                            frame = entry.frame,
                            version = ver,
                            unix = recUnix,
                            red = d.spo2Red,
                            ir = d.spo2Ir,
                            skinRaw = d.skinTempRaw,
                        ),
                    )
                    diagnostics.spo2DumpedByVersion[ver] = dumpedForVer + 1
                    diagnostics.spo2Dumped++
                }
            }
            diagnostics.dynAccel.merge(decoded.dynAccel)
            diagnostics.droppedImplausible += decoded.droppedImplausibleTs
            val implausibleCounts = ImplausibleTsClassifier.tallyDecoded(
                decodedFrames = decodedFrames,
                family = family,
                clockRef = ref,
                sessionOldestUnix = input.oldestUnix,
                sessionNewestUnix = input.newestUnix,
                reportedDroppedCount = decoded.droppedImplausibleTs,
                wallNowUnix = wallNowSec,
            )
            implausibleWireMap = ImplausibleTsClassifier.toWireMap(implausibleCounts)

            if (decoded.droppedImplausibleTs > 0 && !diagnostics.loggedImplausibleClock) {
                diagnostics.loggedImplausibleClock = true
                val span = BadClockDiagnostics.droppedSpanClause(
                    decoded.droppedImplausibleOldestTs,
                    decoded.droppedImplausibleNewestTs,
                    nowMs / 1000L,
                )
                log(
                    "Backfill: WARNING dropped ${decoded.droppedImplausibleTs} record(s) with an " +
                        "implausible timestamp$span (bad strap clock — far-past or future-dated); they are " +
                        "excluded so they can't misdate history.",
                )
            }
            for ((typeName, n) in decoded.unhandledPacketTypes.toSortedMap()) {
                val firstSighting = typeName !in diagnostics.unhandledPacketTypes
                diagnostics.unhandledPacketTypes[typeName] =
                    (diagnostics.unhandledPacketTypes[typeName] ?: 0) + n
                if (firstSighting) {
                    log(
                        "Backfill: the strap sent $n record(s) of packet type $typeName, which this " +
                            "decoder has no rows for — they are being dropped. If $typeName is not a name " +
                            "you recognise, this is a firmware record type NOOP has never mapped: please " +
                            "report it on #891 with the strap model and firmware build.",
                    )
                    decoded.unhandledPacketSamples[typeName]?.let { hex ->
                        log(unmappedTypeDumpLine(typeName, hex))
                    }
                }
            }
            if (decoded.droppedRtcEvents.isNotEmpty()) {
                val nowForRtc = nowMs / 1000L
                for (ev in decoded.droppedRtcEvents) {
                    log(
                        "Backfill: strap reported ${ev.kind} with an implausible own-timestamp " +
                            "${BadClockDiagnostics.isoDay(ev.rawTs)} (${BadClockDiagnostics.hoursOffset(ev.rawTs, nowForRtc)} " +
                            "vs now) — the strap's RTC reset to a wrong base (#324/#928); this is the ground-truth " +
                            "cause of the future-dated banking, not a NOOP decode bug.",
                    )
                }
            }
            val rejected = rejectedHistoricalRecordsFromDecoded(dailyDecodedFrames, family)
            rejectedCount = rejected.size
            if (decoded.isEmpty && rejected.isEmpty()) synchronized(chunkLock) {
                if (active !== owner) return
                onConsoleChunk()
            }
            if (rejected.isNotEmpty()) {
                log(
                    "Backfill: WARNING ${rejected.size} record frame(s) decoded to 0 rows " +
                        "(trim=$trim) — archiving raw bytes before ack (CRC/unmapped layout)",
                )
                rejectFramesSeen += rejected.size
                val allowance = hexDumpAllowance(rejected.size, rejectHexBudget)
                val sample = rejected.take(allowance)
                var emptySkipped = 0
                sample.forEachIndexed { i, f ->
                    if (isEmptyRecordFrame(f)) { emptySkipped++; return@forEachIndexed }
                    val hex = f.joinToString("") { "%02x".format(it) }
                    log("Backfill: rejected frame[$i] ${f.size}B: $hex")
                    rejectHexBudget--
                }
                if (emptySkipped > 0) {
                    log("Backfill: #1007 $emptySkipped/${sample.size} sampled frame(s) all-zero (empty payload) - hex dump skipped")
                }
                if (rejectHexBudget <= 0 && !rejectHexSuppressedNoted) {
                    rejectHexSuppressedNoted = true
                    log(
                        "Backfill: hex dumps capped at $REJECT_HEX_DUMP_BUDGET frame(s) while this connection lasts " +
                            "($rejectFramesSeen reject frame(s) seen so far); the complete records are in the " +
                            "reject archive. Sample is enough to map a layout (#1992)",
                    )
                }
            }

            // 1. Insert decoded rows (DECODED_ROWS)
            try {
                val rrCensus = com.noop.analytics.RrEmissionStats.compute(decoded.rr.map { it.ts.toInt() to it.rrMs })
                // A checksum-valid short END (or 4-byte WHOOP5 END without second_word) closes the local
                // buffer without authorizing an 8-byte core ACK; retain its records via Kotlin storage.
                val countCoreOffers = offeredToCore && decodedDurable && confirmEnd && com.noop.core.CoreRuntime.running
                val counts = if (dailyDecodedFrames.isEmpty()) InsertCounts() else repository.insert(decoded, deviceId, clock = com.noop.data.WriteClock.STRAP_CLOCK_RAW, bankedByCore = countCoreOffers)
                val tracing = connectionActive()
                val trace = synchronized(chunkLock) {
                    if (active !== owner) return
                    committed = decoded
                    val (rows, motion, nights) = chunkTally(counts, decoded.gravity.map { it.ts } + decoded.hr.map { it.ts })
                    if (countCoreOffers) countNativeOffers(rows, counts.rr)
                    sessionRowsPersisted += rows
                    val cleanDecodedInChunk = (decodedHistRecords - decoded.droppedImplausibleTs).coerceAtLeast(0)
                    sessionDecodedRecords += cleanDecodedInChunk
                    for (w in decoded.ppgWaveform) {
                        sessionPpgWindows += 1
                        w.baseCode?.let { b ->
                            sessionPpgWithBase += 1
                            sessionPpgBaseMin = minOf(sessionPpgBaseMin ?: b, b)
                            sessionPpgBaseMax = maxOf(sessionPpgBaseMax ?: b, b)
                        }
                        if (w.samples.any { com.noop.protocol.isSaturatedPpgDelta(it) }) sessionPpgSaturated += 1
                    }
                    sessionRrOffered += rrCensus.intervals
                    sessionRrInserted += counts.rr
                    sessionRrSumMs += rrCensus.sumRrMs
                    if (rrCensus.intervals > 0) {
                        val lo = decoded.rr.minOf { it.ts.toInt() }
                        val hi = decoded.rr.maxOf { it.ts.toInt() }
                        sessionRrMinTs = minOf(sessionRrMinTs ?: lo, lo)
                        sessionRrMaxTs = maxOf(sessionRrMaxTs ?: hi, hi)
                        for (i in 0 until 4) sessionRrHist[i] = sessionRrHist[i] + rrCensus.perSecond[i]
                        for (i in 0 until 8) sessionRrGapHist[i] = sessionRrGapHist[i] + rrCensus.gapHist[i]
                        for (i in 0 until 4) sessionRrFill[i] = sessionRrFill[i] + rrCensus.fill[i]
                    }
                    sessionMotionRows += motion
                    sessionSkinTempRows += counts.skinTemp
                    sessionNightKeys.addAll(nights)
                    onBankedOffload(counts)
                    if (tracing) "offload progress trim=$trim chunkRows=$rows " +
                        "sessionRows=$sessionRowsPersisted sessionMotion=$sessionMotionRows nights=$sessionNights" else null
                }
                if (trace != null) connectionLog(trace)
                stepResults[DurabilityStep.DECODED_ROWS] = StepResult.Durable
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (t: Exception) {
                if (outlived(owner, trim, stored = false)) return
                log("Backfill: failed to persist decoded rows (trim=$trim): $t, holding ack so the strap re-sends this chunk; history won't advance until the write succeeds.")
                hold(DurabilityStep.DECODED_ROWS, "decoded-insert-failed")
                return
            }

            // 2. Archive rejected frames (REJECTED_ARCHIVE)
            if (rejected.isEmpty()) {
                stepResults[DurabilityStep.REJECTED_ARCHIVE] = StepResult.NotApplicable
            } else if (try {
                    rejectedSink(rejected, trim, family)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    false
                }
            ) {
                stepResults[DurabilityStep.REJECTED_ARCHIVE] = StepResult.Durable
            } else {
                hold(DurabilityStep.REJECTED_ARCHIVE, "rejected-archive-failed")
                return
            }

            // 3. Durably archive every raw frame in this chunk with content-hashed batchId (RAW_ARCHIVE)
            val batchId = "hist-$deviceId-$trim"
            val nowSec = nowMs / 1000L
            val allTs = decoded.hr.map { it.ts } + decoded.gravity.map { it.ts } + decoded.rr.map { it.ts }
            val rawMeta = RawBatchMeta(
                batchId = batchId,
                deviceId = deviceId,
                clockRef = ref,
                clockOffsetMs = (ref.wall.toLong() - ref.device.toLong()) * 1000L,
                capturedAt = nowSec,
                startTs = allTs.minOrNull() ?: ref.wall.toLong(),
                endTs = allTs.maxOrNull() ?: ref.wall.toLong(),
                frameCount = frames.size,
                byteSize = frameBytes,
                sha256Hex = "",
                family = if (family == DeviceFamily.WHOOP5) "whoop5" else "whoop4",
            )
            val rawResult = try {
                rawArchiveSink.archive(rawMeta, frames)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (t: Exception) {
                if (outlived(owner, trim, stored = true)) return
                RawArchiveResult.Failed(t.message ?: t.javaClass.simpleName)
            }
            if (outlived(owner, trim, stored = true)) return
            when (rawResult) {
                is RawArchiveResult.Durable -> {
                    if (!rawResult.receipt.matches(frames.size, frameBytes)) {
                        hold(DurabilityStep.RAW_ARCHIVE, "raw-archive-receipt-invalid")
                        return
                    }
                    synchronized(chunkLock) {
                        if (active !== owner) return
                        sessionRawRetained += frames.size
                    }
                    rawReceipt = rawResult.receipt
                    stepResults[DurabilityStep.RAW_ARCHIVE] = StepResult.Durable
                }
                is RawArchiveResult.NotConfigured -> {
                    log("Backfill: raw archive sink not configured (trim=$trim) - holding ack.")
                    hold(DurabilityStep.RAW_ARCHIVE, "raw-archive-not-configured")
                    return
                }
                is RawArchiveResult.Failed -> {
                    log("Backfill: raw archive commit failed (trim=$trim): ${rawResult.reason} - holding ack so the strap re-sends.")
                    val reason = if (rawResult.reason == "raw-archive-content-conflict") rawResult.reason else "raw-outbox-fsync-failed"
                    hold(DurabilityStep.RAW_ARCHIVE, reason)
                    return
                }
            }
        }

        if (!decodedDurable) {
            hold(DurabilityStep.DECODED_ROWS, "core-not-banked")
            publishCommitted(owner, committed)
            return
        }

        // Stamp syncedAt once BOTH decoded rows and raw archive batch are durably committed so
        // safe 7-day decoded pruning can reclaim duplicate raw outbox flash during maintenance.
        rawReceipt?.let { receipt ->
            try {
                rawArchiveSink.markDecodedDurable(receipt.batchId, nowMs / 1000L)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Best-effort: decoded & raw data are already durable.
            }
        }

        val noCursor = synchronized(chunkLock) {
            if (active !== owner) return
            if (trim == 0xFFFFFFFFL && !loggedNoCursor) {
                loggedNoCursor = true
                noCursorLine(sessionRowsPersisted, continuedAfterRows, strapOffWrist)
            } else null
        }
        if (noCursor != null) {
            log(noCursor)
            emitConnection { com.noop.analytics.ConnectionTrace.noCursorLine() }
        }

        if (persistStalled) {
            log("Backfill: persist stalled earlier this session — NOT acking trim=$trim so the strap can't trim past un-stored history. Reconnect once the store is healthy (a backup restore needs an app restart, #57).")
            return
        }

        val priorShortfalls = endToken?.hex?.let(owner.shortfalls::get) ?: 0
        val expectedVerdict = ExpectedCountCheck.evaluate(expectedCount, receivedHistRecords, priorShortfalls)
        val withheldReason = when {
            endToken == null -> "invalid-end-token"
            expectedVerdict is ExpectedCountVerdict.Shortfall ->
                "expected-count-shortfall(${expectedVerdict.received}/${expectedVerdict.expected},attempt=${expectedVerdict.attemptNumber}/${expectedVerdict.budget})"
            expectedVerdict is ExpectedCountVerdict.ShortfallAccepted -> "expected-count-shortfall-accepted"
            else -> null
        }

        // 4. Persist ledger chunk row (LEDGER_ROW) BEFORE cursor write and ACK 23.
        val ledgerOk = try {
            ledger.appendChunk(buildChunkRow(withheldReason = withheldReason))
        } catch (t: Throwable) {
            log("Backfill: failed to append offload ledger chunk (trim=$trim): $t")
            false
        }
        if (outlived(owner, trim, stored = committed != null)) return
        if (!ledgerOk) {
            log("Backfill: offload ledger append failed (trim=$trim) - holding cursor and ack so the strap re-sends.")
            hold(DurabilityStep.LEDGER_ROW, "ledger-append-failed")
            return
        }
        stepResults[DurabilityStep.LEDGER_ROW] = StepResult.Durable
        synchronized(chunkLock) {
            if (active !== owner) return
            if (withheldReason != null) this.withheldReason = withheldReason
            else if (receivedLocalOnlyEnd && this.withheldReason == null) this.withheldReason = "local-only-end"
        }
        if (endToken == null) {
            val withheld = commit() as WithheldChunk
            log("Backfill: short HISTORY_END; records retained locally, no cursor advance or ACK 23 (non-fsync protocol withhold: ${withheld.reason})")
            publishCommitted(owner, committed)
            val withholdStep = transitionOffloadForSession(
                owner,
                com.noop.ble.offload.HistoryOffloadInput.ProtocolWithheld(reason = withheld.reason, hasMoreChunks = true),
            ) ?: return
            if (withholdStep.accepted) {
                transitionOffloadForSession(owner, com.noop.ble.offload.HistoryOffloadInput.NextChunkRequested)
            }
            return
        }

        // 5. Persist `last_end_seen` cursor (END_CURSOR) BEFORE ChunkCommitter.commit and ACK 23.
        // `last_ack_sent` is NEVER written here — it is written ONLY after ackSink returns SENT.
        try {
            cursorStore.set(LAST_END_SEEN_CURSOR, trim)
            stepResults[DurabilityStep.END_CURSOR] = StepResult.Durable
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (t: Exception) {
            if (outlived(owner, trim, stored = committed != null)) return
            log("Backfill: failed to write last_end_seen cursor (trim=$trim): $t, holding ack so the strap re-sends this chunk; history won't advance until the cursor write succeeds.")
            hold(DurabilityStep.END_CURSOR, "cursor-store-failed", rowAlreadyWritten = true)
            return
        }

        if (outlived(owner, trim, stored = committed != null)) return

        if (expectedVerdict is ExpectedCountVerdict.Shortfall) {
            owner.shortfalls[endToken.hex] = priorShortfalls + 1
        }
        val commitOutcome = commit(expectedVerdict)

        if (commitOutcome is WithheldChunk) {
            if (expectedVerdict is ExpectedCountVerdict.Shortfall && commitOutcome.failedStep == null) {
                synchronized(chunkLock) {
                    if (active !== owner) return
                    lastProcessedEndTokenHex = endToken.hex
                }
                // Retryable expected-count shortfall: withhold ACK 23 and leave chunk open for strap resend.
                log("Backfill: withholding ACK for trim=$trim — ${commitOutcome.reason}")
                val fsyncStep = transitionOffloadForSession(owner, com.noop.ble.offload.HistoryOffloadInput.RawOutboxFsyncSucceeded) ?: return
                if (!fsyncStep.accepted) return
                val holdStep = transitionOffloadForSession(
                    owner,
                    com.noop.ble.offload.HistoryOffloadInput.AckEvaluated(ackEnabled = false, hasMoreChunks = true),
                ) ?: return
                if (!holdStep.accepted) return
                transitionOffloadForSession(owner, com.noop.ble.offload.HistoryOffloadInput.NextChunkRequested)
                return
            }
            log("Backfill: chunk withheld (trim=$trim, step=${commitOutcome.failedStep}, reason=${commitOutcome.reason}) — zero ACK 23.")
            if (commitOutcome.failedStep != null) {
                transitionOffloadForSession(owner, com.noop.ble.offload.HistoryOffloadInput.RawOutboxFsyncFailed(commitOutcome.reason))
            } else {
                val withholdStep = transitionOffloadForSession(
                    owner,
                    com.noop.ble.offload.HistoryOffloadInput.ProtocolWithheld(reason = commitOutcome.reason, hasMoreChunks = true),
                ) ?: return
                if (withholdStep.accepted) {
                    transitionOffloadForSession(owner, com.noop.ble.offload.HistoryOffloadInput.NextChunkRequested)
                }
            }
            return
        }

        val committedChunk = commitOutcome as CommittedChunk
        synchronized(chunkLock) {
            if (active !== owner) return
            lastProcessedEndTokenHex = endToken.hex
        }

        val fsyncStep = transitionOffloadForSession(owner, com.noop.ble.offload.HistoryOffloadInput.RawOutboxFsyncSucceeded)
            ?: run { outlived(owner, trim, stored = committed != null); return }
        if (!fsyncStep.accepted) return

        // 4-byte WHOOP 5/MG HISTORY_END frames (hasSecondWord == false) advance `last_end_seen`
        // cleanly and persist all records without stalling, while withholding ACK 23 until 4-byte
        // wire acknowledgement is hardware-confirmed.
        val canAck = synchronized(chunkLock) {
            if (active !== owner) return
            confirmEnd && ackAtStart && !blockFurtherAcks && ack23Enabled() && endToken !in acceptedEndTokens
        }
        val ackStep = transitionOffloadForSession(
            owner,
            com.noop.ble.offload.HistoryOffloadInput.AckEvaluated(ackEnabled = canAck, hasMoreChunks = true),
        ) ?: run { outlived(owner, trim, stored = committed != null); return }
        if (!ackStep.accepted) return

        when (ackStep.action) {
            com.noop.ble.offload.HistoryOffloadActionKind.SEND_ACK23_AND_ADVANCE_COMMITTED -> {
                val disposition = ackSink(committedChunk)
                runCatching { ledger.markChunkAck(activeAttemptId, chunkIdx, disposition) }
                if (disposition == AckDisposition.SENT) {
                    runCatching { cursorStore.set(LAST_ACK_SENT_CURSOR, trim) }
                        .onFailure { log("Backfill: failed to persist last_ack_sent cursor (trim=$trim): $it") }
                }
                synchronized(chunkLock) {
                    if (active !== owner) return
                    if (disposition == AckDisposition.SENT) {
                        acceptedEndTokens.add(endToken)
                        lastAckedTrim = trim
                        sessionAcksSent += 1
                    } else blockFurtherAcks = true
                }
            }
            com.noop.ble.offload.HistoryOffloadActionKind.ADVANCE_PEEK_CURSOR_ONLY -> {
                // Peek-only mode (or 4-byte WHOOP5 END without second_word): local durability + last_end_seen committed; strap untouched.
                if (!endToken.hasSecondWord) {
                    log("Backfill: ${endToken.wireTokenBytes}-byte WHOOP5 HISTORY_END (trim=$trim, wireTokenBytes=${endToken.wireTokenBytes}) — records retained and last_end_seen advanced; receive-only token, withholding ACK 23")
                } else if (ackAtStart && receivedLocalOnlyEnd) {
                    log("Backfill: records retained locally; earlier incomplete END withheld this attempt's acknowledgement")
                } else {
                    log("Backfill: peek mode (history acknowledgement is off, not acking trim=$trim; the strap keeps the chunk)")
                }
            }
            else -> return
        }
        if (outlived(owner, trim, stored = committed != null)) return
        publishCommitted(owner, committed)

        // Transition PacingNextChunk -> ChunkOpen so records following this END accumulate directly
        // into the next chunk (repeated HISTORY_ENDs after a single HISTORY_START).
        transitionOffloadForSession(owner, com.noop.ble.offload.HistoryOffloadInput.NextChunkRequested)
    }

    private fun publishCommitted(owner: Attempt, batch: StreamBatch?) = synchronized(chunkLock) {
        if (active === owner && batch != null && !batch.isEmpty) onChunkCommitted(batch)
    }

    /** An in-flight store write may finish after retirement. Its receipts belong to the original attempt. */
    private fun outlived(owner: Attempt, trim: Long, stored: Boolean): Boolean {
        if (active === owner) return false
        log("Backfill: the offload session ended while chunk trim=$trim was in progress; " +
            (if (stored) "its rows are stored, " else "") +
            "nothing more of it is written and it is not acked, so the strap keeps it to re-send")
        return true
    }

    /** The link ended. An END still in its writes stops at its next resume; the state resets to idle. Mirrors Swift `linkEnded`. */
    fun linkEnded() {
        synchronized(chunkLock) {
            active?.retireNative()
            active = null
            session += 1
            chunk.clear()
            if (!offloadController.offloadSnapshot.isIdle) {
                offloadController.stepOffload(com.noop.ble.offload.HistoryOffloadInput.AbortOrReset("link-ended"))
            }
        }
    }

    /**
     * Called when a backfill watchdog timer fires (strap went silent mid-offload). Clears buffered
     * frames WITHOUT acking — the open chunk was never durably committed. Preserves
     * PersistStalled until the next [begin] so callers reading [persistStalled]
     * right after timeout (e.g. `WhoopBleClient.exitBackfilling`) still observe the stall latch.
     * Port of Swift `timeoutFired()`.
     */
    fun timeoutFired() {
        synchronized(chunkLock) {
            active?.retireNative()
            active = null
            session += 1
            chunk.clear()
            val snap = offloadController.offloadSnapshot
            if (!snap.isIdle && !snap.isPersistStalled) {
                offloadController.stepOffload(com.noop.ble.offload.HistoryOffloadInput.AbortOrReset("timeout"))
            }
        }
    }


    /**
     * #1008/#1118: the session's PRE-STORAGE R-R census. `ratio` is beat-time per second of wall time
     * over the whole session — above 1.0 is physically impossible, and because it is measured on what the
     * DECODER produced it separates an emission/decode defect (ratio already high here) from an ingest one
     * (ratio ~1 here while the stored night still reads high). Null when the session banked no R-R.
     * Twin of Swift `sessionRrEmissionLine`.
     */
    fun sessionRrEmissionLine(): String? {
        val lo = sessionRrMinTs ?: return null
        val hi = sessionRrMaxTs ?: return null
        if (sessionRrOffered <= 0) return null
        val span = maxOf(hi - lo + 1, 1)
        val ratio = sessionRrSumMs / 1000.0 / span
        val r = com.noop.analytics.RrEmissionStats.Result(
            secondsWithRr = sessionRrHist.sum(),
            intervals = sessionRrOffered,
            sumRrMs = sessionRrSumMs,
            spanSec = span,
            ratio = ratio,
            perSecond = sessionRrHist.toList(),
            gapHist = sessionRrGapHist.toList(),
            fill = sessionRrFill.toList(),
        )
        return com.noop.analytics.RrEmissionStats.logLine("historical", sessionRrOffered, sessionRrInserted.takeIf { sessionCoreRrOffered == 0 }, r)
    }

    companion object {
        /**
         * Reject frames one connection may hex-dump (#1992). Three chunks worth at the per-chunk
         * cap: enough distinct records to triangulate field offsets (v25 was mapped from 45, spread
         * across many logs), while leaving room in a 2000-line rolling buffer for the lines that
         * give the dump its context. The complete records are always in the reject archive.
         */
        internal const val REJECT_HEX_DUMP_BUDGET = 24

        /**
         * #891: the dump line for the first frame of an unmapped packet type. Byte-identical to the Swift
         * `Backfiller.unmappedTypeDumpLine`; [hex] is the FULL frame, so the length is derived from it
         * rather than passed separately and able to disagree with the bytes beside it.
         */
        internal fun unmappedTypeDumpLine(typeName: String, hex: String): String {
            var line = "Backfill: unmapped type $typeName first frame ${hex.length / 2}B: $hex"
            // The R16 ECG layout is mapped now (#891), so say what the record HOLDS rather than only
            // carrying its bytes to someone who can map it. This dump is the one channel that reaches a
            // reporter, and 3168 characters of hex cannot answer "did my reading record anything".
            // Counts and flags only, never samples: a banked R16 is a recording of the wearer's heart.
            val raw = hexFrameBytes(hex)
            if (raw != null) {
                val r16 = Whoop5Ecg.r16SummaryLine(raw)
                if (r16 != null) line += " | $r16"
            }
            return line
        }

        /**
         * [hex] as bytes, or null when it is not clean full-byte hex.
         *
         * Local to this dump rather than reaching for an importer helper: the dump must never throw on a
         * malformed sample, and a nil here simply means the line keeps its hex and gains no summary.
         * Swift twin: the `raw` bytes `unmappedTypeDumpLine` already holds, which needs no conversion.
         */
        private fun hexFrameBytes(hex: String): ByteArray? {
            if (hex.length % 2 != 0 || hex.isEmpty()) return null
            val out = ByteArray(hex.length / 2)
            for (i in out.indices) {
                val v = hex.substring(i * 2, i * 2 + 2).toIntOrNull(16) ?: return null
                out[i] = v.toByte()
            }
            return out
        }

        /**
         * How many reject frames this chunk may hex-dump, given what the session has already spent (#1992).
         *
         * The dump is the only channel carrying an unmapped layout's raw bytes to someone who can map it,
         * and it was bounded PER CHUNK with no session budget. On the straps it exists for that defeats
         * itself: a strap rejecting ~25 records per chunk, across many chunks and many sessions per
         * connection, emits 8 long hex lines each time, floods the 2000-line rolling log, and evicts its own
         * earlier dumps along with the context needed to read them. A session budget keeps a usable sample
         * rather than a flood that rolls itself away.
         *
         * Pure, so the arithmetic is testable without constructing a Backfiller (which needs a repository
         * over a 152-method DAO). Swift twin: `hexDumpAllowance`.
         */
        internal fun hexDumpAllowance(rejectedCount: Int, budgetRemaining: Int, perChunkCap: Int = 8): Int =
            maxOf(0, minOf(rejectedCount, perChunkCap, budgetRemaining))

        /** Legacy cursor key migrated once on first read to [LAST_END_SEEN_CURSOR] ONLY. */
        const val STRAP_TRIM_CURSOR = "strap_trim"

        /** Watermark written after local durability on every END (peek or ack). */
        const val LAST_END_SEEN_CURSOR = "last_end_seen"

        /** Watermark written ONLY after `WhoopBleClient.sendHistoryAck` returns `AckDisposition.SENT`. */
        const val LAST_ACK_SENT_CURSOR = "last_ack_sent"

        /**
         * Pure per-chunk persistence tally (#150). [rows] = biometric rows reported (HR, R-R, SpO2,
         * skin-temp, resp, gravity — battery/events/steps are housekeeping, NOT biometric history, so
         * they must not inflate the count; matches the Swift tuple, which has no steps). [motion] =
         * gravity rows (the sleep-critical signal). nights = distinct day-keys (ts / 86400). Summed
         * across a session by [finishChunk] to drive the success summary line.
         */
        fun chunkTally(counts: InsertCounts, timestamps: List<Long>): Triple<Int, Int, Set<Long>> {
            val rows = counts.hr + counts.rr + counts.spo2 + counts.skinTemp + counts.resp + counts.gravity
            return Triple(rows, counts.gravity, timestamps.map { it / 86400L }.toSet())
        }

        /**
         * The one-line session success summary (#150) — the success-side log that never existed. Null
         * when the session decoded nothing, so a console-only / caught-up session stays quiet and the
         * existing empty-banking diagnostics speak instead.
         *
         * It says DECODED, where the Swift twin says persisted, and the two are not interchangeable here:
         * [chunkTally] adds up `InsertCounts`, which on Android is what a batch OFFERED the store, because
         * the shared core is its only writer (CORE-ONLY-PLAN). A row the store already held is counted all
         * the same, so claiming it was persisted would overstate a caught-up resync and, worse, would read
         * healthy while a core that stores nothing is the actual fault.
         */
        fun sessionSummaryLine(rows: Int, motion: Int, skinTemp: Int, nights: Int): String? =
            if (rows <= 0) null
            else "Backfill: session decoded $rows rows ($motion with motion, $skinTemp skin-temp) across $nights UTC day bucket(s)."

        /**
         * The trim=0xFFFFFFFF sentinel line (#783). 0xFFFFFFFF means two different things depending on
         * whether THIS run already banked rows. On the first end of a fresh offload it's the "no valid flash
         * cursor" state (no banked history, a clock/charge problem). But the #364 auto-continuation re-kicks
         * SEND_HISTORICAL after a run that DID persist rows, and the next end then carries 0xFFFFFFFF to mean
         * "caught up, nothing left past the last trim", NOT "no history". Emitting the alarming "fully charge
         * it" line there falsely scared users whose strap had just synced fine. So pick by [rowsPersisted]:
         * > 0 gives a neutral caught-up line; 0 gives the genuine no-history guidance. Pure so a fixture pins both.
         * Twin of the Swift `Backfiller.noCursorLine(rowsPersisted:)`.
         */
        fun noCursorLine(rowsPersisted: Int, continuedAfterRows: Boolean = false, strapOffWrist: Boolean = false): String =
            when {
                rowsPersisted > 0 ->
                    "Backfill: reached the end of available history (trim=0xFFFFFFFF) - caught up after " +
                        "persisting $rowsPersisted row(s) this run. Nothing more to offload."
                // #42: the empty tail of an auto-continue burst (#364) that banked rows in an EARLIER
                // session. The strap synced fine — this pass just confirms we're caught up — so DON'T
                // false-alarm "no banked history / charge to 100%".
                continuedAfterRows ->
                    "Backfill: reached the end of available history (trim=0xFFFFFFFF) - caught up; the " +
                        "strap handed over its banked history earlier this sync. Nothing more to offload."
                // An off-wrist strap's empty offload is not a clock/charge state: say the wrist fact, no charge advice.
                strapOffWrist ->
                    "Backfill: no history to offload (trim=0xFFFFFFFF) and the strap's last wrist event was " +
                        "WRIST_OFF - an off-wrist strap may have nothing new to bank, so this is not read as a " +
                        "clock or charge state."
                else ->
                    "Backfill: strap reported no flash cursor (trim=0xFFFFFFFF) - it has no banked history " +
                        "to offload. This is a clock/charge state on the strap, not a decode problem; fully " +
                        "charge it and reconnect so it starts banking."
            }

        /**
         * #773: how far ahead of the wall clock a HISTORY_END's own timestamp may sit before we call the
         * strap RTC corrupt. The strap RTC and the phone normally agree within seconds; a genuine offload is
         * always dated in the PAST (it's banked history). A timestamp dated days into the FUTURE can only be
         * a corrupt strap clock. Generous (1 day) so ordinary skew or a timezone confusion never trips it.
         * Twin of the Swift `Backfiller.futureRtcToleranceSeconds`.
         */
        const val FUTURE_RTC_TOLERANCE_SECONDS = 86_400L

        /**
         * #773: is this HISTORY_END timestamp an implausible FUTURE date (a corrupt strap RTC)? [endUnix] and
         * [wallNowUnix] are unix seconds in the same wall domain. Pure so a fixture pins the boundary. Twin of
         * the Swift `Backfiller.isCorruptFutureRtc`.
         */
        fun isCorruptFutureRtc(endUnix: Long, wallNowUnix: Long): Boolean =
            endUnix > wallNowUnix + FUTURE_RTC_TOLERANCE_SECONDS

        /**
         * #773: the recovery-hint line for a corrupt future-dated strap RTC. Names the cause plainly (the
         * strap's clock, not a NOOP bug) and gives the fix (charge + reconnect re-syncs the RTC). Byte-
         * identical to the Swift `Backfiller.futureRtcLine`. No em-dash (project rule).
         */
        fun futureRtcLine(endUnix: Long, wallNowUnix: Long): String {
            val aheadDays = maxOf(0L, endUnix - wallNowUnix) / 86_400L
            return "Backfill: the strap reported a record dated about $aheadDays day(s) in the FUTURE - " +
                "its clock (RTC) is corrupt, not a NOOP problem. Those records can't be filed onto the " +
                "right day. Fully charge the strap to 100% and reconnect so it re-syncs its clock; if it " +
                "persists, forget and re-pair the strap."
        }

        /**
         * #1683: how far BEHIND the wall clock the strap's newest stored record may sit before a sync that
         * banked nothing is worth explaining. Two days, not one: a strap left off-wrist overnight is
         * ordinary, and this line only ever accompanies a completed offload that banked nothing anyway.
         */
        const val STALE_RECORD_TOLERANCE_SECONDS = 2 * 86_400L

        /** Is the strap's newest stored record far enough in the past to be worth naming? A null or
         *  non-positive value is not a date and never qualifies. */
        fun isStaleNewestRecord(newestUnix: Long?, wallNowUnix: Long): Boolean =
            newestUnix != null && newestUnix > 0L &&
                newestUnix <= wallNowUnix - STALE_RECORD_TOLERANCE_SECONDS

        /**
         * #1683: the counterpart [futureRtcLine] never had. A strap that stopped banking weeks ago and a
         * strap that is simply caught up produce the SAME "banked no sensor history" line today, so
         * neither the user nor anyone reading their log can tell them apart. #1541 stayed open and vague
         * for exactly that reason.
         *
         * Deliberately states the FACT and lets the condition carry the interpretation. A newest record
         * two weeks old means the strap stopped recording IF it was being worn; if it sat in a drawer, the
         * same number is unremarkable. Asserting a corrupt RTC here would be claiming more than the data
         * supports, which is how this area has misled people before.
         *
         * It also says the part the existing advice omits: NOOP re-sends SET_CLOCK on every connect, so
         * "charge it" alone has already been retried every session. The escalation and the
         * compare-with-the-official-app test are what actually move a stuck case forward.
         *
         * Byte-identical to the Swift twin. No em-dash (project rule).
         */
        fun staleRecordLine(newestUnix: Long, wallNowUnix: Long): String {
            val ageDays = maxOf(0L, wallNowUnix - newestUnix) / 86_400L
            return "Backfill: this sync banked nothing and the strap's newest stored record is about " +
                "$ageDays day(s) old. If you have worn it since then, it has stopped saving history to " +
                "its flash. NOOP already re-sends the clock on every connect, so charging alone may not " +
                "be enough: charge to 100% and reconnect, then use Restart strap in Devices, and if that " +
                "does not help forget and re-pair. If the official WHOOP app is also missing these days, " +
                "the strap is the cause and not NOOP."
        }

        /**
         * #1683: the same honesty as [staleRecordLine], for the message the user actually READS.
         *
         * The standing banner says "fully charge it to 100%, then reconnect, and it should start banking
         * again". It omits the one fact that makes the situation legible - how long the strap has been
         * silent - and it PROMISES a recovery that has already failed every session for weeks, because
         * NOOP re-sends SET_CLOCK on every connect and the charge advice has therefore been retried all
         * along. A banner that keeps promising something that keeps not happening teaches people to
         * distrust the app rather than their strap.
         *
         * Shorter than the log line: a banner is glanced at, not read. Same discipline though - state the
         * age, condition the diagnosis on having worn it, and name the check that says whether NOOP is
         * even involved.
         *
         * Byte-identical to the Swift twin. Not localized, matching the sibling `lastSyncError` copy on
         * both platforms; localizing that surface is its own change. No em-dash (project rule).
         */
        fun staleRecordBanner(newestUnix: Long, wallNowUnix: Long, ackMode: Boolean = true): String {
            val ageDays = maxOf(0L, wallNowUnix - newestUnix) / 86_400L
            val verb = if (ackMode) "Synced" else "Peeked"
            return "$verb, but your strap handed over no stored history, and its newest saved record is " +
                "about $ageDays day(s) old. If you have been wearing it since then, it has stopped saving " +
                "to flash. Charge it to 100% and reconnect; NOOP already re-sets its clock every connect, " +
                "so if that does not help, try Restart strap in Devices, then forget and re-pair. If the " +
                "official WHOOP app is missing these days too, the strap is the cause and not NOOP."
        }

        /** #1754: the banner for an empty offload whose flash cursor is VALID and ADVANCING — the strap
         *  is writing pages but banking no sensor records, so the clock/charge advice does not apply. The
         *  cause points at the sensor front-end or power state, not the RTC. Byte-identical to the Swift
         *  twin (`Backfiller.noSensorRecordsBanner`). No em-dash (project rule). */
        val noSensorRecordsBanner = noSensorRecordsBanner(ackMode = true)

        fun noSensorRecordsBanner(ackMode: Boolean): String {
            val verb = if (ackMode) "Synced" else "Peeked"
            return "$verb, but your strap handed over no sensor records - only its diagnostic output. The " +
                "strap's flash cursor is valid and advancing, so this is not a clock problem; it points " +
                "at the sensor front-end or power state. If this persists across reconnects, please " +
                "share a strap log so the cause can be identified."
        }

        /** #1754: the banner for an empty offload whose flash cursor is the 0xFFFFFFFF sentinel — the
         *  strap has no banked history at all, the clock/charge advice IS correct. Byte-identical to the
         *  Swift twin (`Backfiller.noFlashCursorBanner`). */
        val noFlashCursorBanner = noFlashCursorBanner(ackMode = true)

        fun noFlashCursorBanner(ackMode: Boolean): String {
            val verb = if (ackMode) "Synced" else "Peeked"
            return "$verb, but your strap had no stored history to hand over - only its diagnostic output. " +
                "This usually means its clock has lost sync, so it isn't saving data to flash. Fully " +
                "charge it to 100%, then reconnect, and it should start banking again."
        }
    }
}

/**
 * A (device-epoch, wall-clock) correlation in unix seconds. Android analog of the Swift `ClockRef`.
 * type-47 historical records carry real unix timestamps, so the identity ref (device == wall) makes
 * the offset math a no-op while still decoding correct wall time — the same fallback the Swift
 * Backfiller uses when GET_CLOCK is silent.
 */
data class ClockRef(val device: Int, val wall: Int) {
    companion object {
        fun identityNow(): ClockRef {
            val now = (System.currentTimeMillis() / 1000L).toInt()
            return ClockRef(device = now, wall = now)
        }
    }
}

/**
 * Durable key/value cursor store.
 */
interface TrimCursorStore {
    suspend fun set(name: String, value: Long)
    suspend fun get(name: String): Long?
}

/**
 * Default [TrimCursorStore] backed by a private SharedPreferences file (`noop_backfill_cursors`).
 *
 * One-shot legacy migration: on first read of [Backfiller.LAST_END_SEEN_CURSOR] (or
 * [migrateLegacyStrapTrimIfNeeded]), a legacy `strap_trim` cursor is migrated to
 * `last_end_seen` ONLY — it NEVER seeds `last_ack_sent`.
 */
class PrefsTrimCursorStore(private val prefs: SharedPreferences) : TrimCursorStore {

    /** Production entry point: the app's private cursor prefs file. */
    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences("noop_backfill_cursors", Context.MODE_PRIVATE),
    )

    @Volatile
    private var legacyMigrated = false

    fun migrateLegacyStrapTrimIfNeeded() {
        if (legacyMigrated) return
        synchronized(this) {
            if (legacyMigrated) return
            if (!prefs.contains(Backfiller.LAST_END_SEEN_CURSOR) &&
                prefs.contains(Backfiller.STRAP_TRIM_CURSOR)
            ) {
                val legacyVal = prefs.getLong(Backfiller.STRAP_TRIM_CURSOR, 0L)
                if (!prefs.edit()
                        .putLong(Backfiller.LAST_END_SEEN_CURSOR, legacyVal)
                        .remove(Backfiller.STRAP_TRIM_CURSOR)
                        .commit()
                ) throw IOException("Could not durably migrate the legacy history cursor")
            }
            legacyMigrated = true
        }
    }

    override suspend fun set(name: String, value: Long) {
        if (!prefs.edit().putLong(name, value).commit()) {
            throw IOException("SharedPreferences.commit() returned false for cursor '$name'=$value")
        }
    }

    override suspend fun get(name: String): Long? {
        if (name == Backfiller.LAST_END_SEEN_CURSOR) {
            migrateLegacyStrapTrimIfNeeded()
        }
        return if (prefs.contains(name)) prefs.getLong(name, 0L) else null
    }
}
