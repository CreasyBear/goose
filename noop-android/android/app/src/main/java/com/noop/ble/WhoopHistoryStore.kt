package com.noop.ble

import android.bluetooth.BluetoothGatt
import android.content.Context
import android.os.SystemClock
import com.noop.ble.offload.MgHistoryHead
import com.noop.ble.offload.RangeSnapshot
import com.noop.data.InsertCounts
import com.noop.data.StreamBatch
import com.noop.protocol.CommandNumber
import com.noop.protocol.DeviceFamily
import com.noop.core.CoreRuntime
import com.noop.core.CoreShadowHost
import com.noop.core.CoreAnalysis
import com.noop.core.StrapNativeSession
import com.noop.core.StrapActiveSelection
import com.noop.ingest.HealthConnectWriter
import com.noop.prefs.HrvWindow
import com.noop.prefs.NoopPrefs
import com.noop.prefs.ProfileStore
import com.noop.prefs.UnitPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import com.noop.ble.control.StrapOperationalTruth

// A kick and its positive ACKs belong to one attempt. END can repeat and cannot settle it.
internal data class PartialRetry(val owner: String, val selection: StrapActiveSelection, val generation: Int, val range: RangeSnapshot)

private const val STOP_SYNC_CLOSE_DELAY_MS = 3_000L

internal class WhoopHistoryStoreState(private val a: WhoopClientAssembly) {
    /**
     * Durability-first local raw BLE frame outbox (issue #65, fsync-before-ACK). Lazily opened so
     * tests that instantiate [WhoopBleClient] without offloading history do not touch SQLite; tests
     * may replace [rawOutbox] to verify strict commit-before-ACK ordering and failure holds.
     */
    internal val defaultRawOutbox by lazy { com.noop.data.raw.SqliteRawOutbox(a.context) }

    @Volatile

    internal var rawOutboxOverride: com.noop.data.raw.RawOutboxStore? = null



    internal var rawOutbox: com.noop.data.raw.RawOutboxStore
        get() = rawOutboxOverride ?: defaultRawOutbox
        set(value) { rawOutboxOverride = value }

    // ── Dedicated History Offload Ledger (`noop_history_offload.db` v1, W3.3 #64, RC-H6 T3-2) ──
    internal val defaultHistoryOffloadLedgerLazy = lazy {
        com.noop.ble.offload.SqliteHistoryOffloadLedger(a.context, asyncWrites = true)
    }

    internal val defaultHistoryOffloadLedger by defaultHistoryOffloadLedgerLazy

    @Volatile
    internal var historyOffloadLedgerOverride: com.noop.ble.offload.HistoryOffloadLedger? = null

    internal var historyOffloadLedger: com.noop.ble.offload.HistoryOffloadLedger
        get() = historyOffloadLedgerOverride ?: defaultHistoryOffloadLedger
        set(value) { historyOffloadLedgerOverride = value }

    internal val _historyOffloadRevision = MutableStateFlow(0L)

    val historyOffloadRevision: StateFlow<Long> = _historyOffloadRevision.asStateFlow()

    @Volatile internal var offloadAckRevision = 0

    /** Monotonic fence bumped on user abort, disconnect, link loss, or shutdown to kill stale ACK 23s. */
    internal val offloadGeneration = AtomicInteger(1)

    @Volatile internal var activeOffloadAttemptId: Long = 0L

    /** What the syncs ask. A test gives its own answers here, before the first sync. */
    internal var core: HistoryCore = HistoryCore.Native

    /** The sync of the strap's history. Its answers about a block are the only thing that [sendHistoryAck] ever sends. */
    internal val sync = HistorySync(
        deviceId = a.deviceId,
        core = { core },
        ledger = { historyOffloadLedger },
        rawCopy = com.noop.ble.offload.RawOutboxChunkArchive { rawOutbox },
        tell = { told -> a.sendHistoryAck(com.noop.ble.offload.HistoryAck23.positive(told)) },
        mayTell = { a.historyAckAllowedForAttempt() },
        generation = { offloadGeneration.get() },
        isSampleMode = { a.isSampleMode },
        admitLive = { block -> admitLive(block) },
        storedByCore = { owner, new -> a.repository.storedByCore(StreamBatch(), owner, new) },
        noteScoresDue = { owner ->
            // Kept apart from the scores that are due already, so that a pass that runs meanwhile cannot settle it.
            try {
                NoopPrefs.markSensorIntentInFlightSync(a.context, "pre_commit_intent", owner)
                runCatching { (a.context.applicationContext as? com.noop.NoopApplication)?.refreshScoringPendingState() }
                true
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
        },
        scoresAreDue = { owner, reason ->
            NoopPrefs.markSensorIntentCommittedSync(a.context, owner, reason)
            runCatching { (a.context.applicationContext as? com.noop.NoopApplication)?.refreshScoringPendingState() }
        },
        onBlockStored = { a.onHistoryBlockStored() },
        onTextBlock = { consoleChunksThisSession.incrementAndGet() },
        onLayout = { v -> a.projection._state.update { it.copy(historyLayoutVersion = v) } },
        observed = { observation ->
            val session = a.capture.imuSession
            if (!session.blocks) session.unasked.observe(observation, session.deviceKey, offloadGeneration.get())
        },
        noted = { text -> a.projection._state.update { it.copy(historyNote = text) } },
        background = { work -> a.ioScope.launch { work() } },
        log = { s -> a.log(s) },
        isTracing = { a.decoder.testCentre.active(com.noop.testcentre.TestDomain.CONNECTION) },
        trace = { s -> a.log(s, com.noop.testcentre.TestDomain.CONNECTION) },
        wallClockMs = { com.noop.domain.GooseSessionClocks.current().nowMs() },
        elapsedClockMs = { a.diagnostics.diagnosticElapsedClock() },
        strapNowSec = {
            a.commands.strapClock.knownBehindSec?.let { behind ->
                (com.noop.domain.GooseSessionClocks.current().nowMs() / 1000L) - behind
            }
        },
        firmwareVersion = { a.diagnostics.activeOffloadFirmware ?: a.projection._state.value.strapFirmware },
    )

    /** How often this link has waited for the core to open its store before it asked for history. */
    internal var waitsForCore = 0

    /** Runs [block] with the app's one lock for writers. False when nothing may be written, such as in Sample mode. */
    internal suspend fun admitLive(block: suspend () -> Unit): Boolean {
        val admission = a.writerAdmission
        if (admission == null) {
            block()
            return true
        }
        return admission.admit(com.noop.ProcessWriterAdmission.Kind.LIVE_MUTATION, block = block) is
            com.noop.ProcessWriterAdmission.AdmissionResult.Executed
    }

    /** True while a historical offload is in progress (offload frames route to [sync]). */
    @Volatile
    internal var backfilling = false

    /** Chunks acked this offload session — feeds LiveState.syncChunksThisSession (throttled). Only
     *  touched on the serial backfill drain coroutine + the begin/exit lifecycle. */
    internal var ackedChunksThisSession = 0

    /** #77 family: per-session chunk tallies to tell an EMPTY completed sync (strap handed over only
     *  console/diagnostic output — not banking to flash) from a clean one. Reset at session start. */
    internal var decodedChunksThisSession = 0

    internal val consoleChunksThisSession = AtomicInteger(0)

    internal var consoleFramesThisSession = 0

    /** #617 bond-loop detector: tracks consecutive bond-then-quick-timeout cycles on a WHOOP 4. When it
     *  trips, the client surfaces the existing re-pair guide ([LiveState.reconnectGuide]) instead of
     *  looping silently. Reset on a user-initiated disconnect; the streak is otherwise broken naturally by
     *  any healthy (non-quick-timeout) disconnect. Twin of macOS BLEManager.postBondLoop. */
    internal val postBondLoop = PostBondTimeoutLoopDetector()

    /** Status-147 (0x93) establishment-timeout streak: the strap advertises but never answers
     *  `connectGatt`, so every attempt dies ~30s in without reaching STATE_CONNECTED. Distinct from every
     *  detector above — no link ever comes up, so no bond/pairing logic runs and none of the re-pair
     *  guides apply; the fix is a strap charge-kick / radio toggle / phone restart, which
     *  ESTABLISH_TIMEOUT_HINT_TEXT walks through. Reset on STATE_CONNECTED (the strap answered) and on a
     *  user teardown/release. Android-only (147 is an Android 14+ stack code; no CoreBluetooth analogue). */
    internal val establishTimeout = EstablishTimeoutTracker()

    /** Monotonic per-connection token, bumped on every connect. The #711 bond-loop stabilization check
     *  captures it and clears the re-pair guide only if it is UNCHANGED when the check fires, i.e. the SAME
     *  continuous connection survived (a reconnect/loop cycle bumps it, so the device address staying equal
     *  across cycles can't fool it). Twin of macOS BLEManager.connectGeneration. */
    @Volatile internal var connectGeneration = 0

    /** Elapsed realtime when the bond was acknowledged this connection, to
     *  measure how soon a drop follows the bond (the #617 bond-loop tell). null until bonded; cleared on
     *  disconnect after the detector reads it. Twin of macOS BLEManager.bondedAt. */
    internal var bondedAtMs: Long? = null

    // Connection & Sync test mode (Test Centre) - diagnostic-only counters, twins of the macOS
    // BLEManager fields. They change NO connect / bond / offload behaviour; every emit site that reads
    // them is gated behind testCentre.active(CONNECTION) BEFORE any string is built.
    /** Elapsed realtime when the current connect attempt began, to measure connect latency at onConnectionStateChange
     *  CONNECTED. null between attempts; set when connect() kicks the radio. */
    internal var connectAttemptStartedAtMs: Long? = null

    /**
     * #2332: the most recent link RSSI and the elapsed realtime it was read, both scoped to the CURRENT link.
     *
     * The epitaph's end status names range as the leading suspect on every supervision timeout, and
     * before this the log had nothing to say about range at the moment of the drop: RSSI was read once,
     * [RSSI_READ_DELAY_MS] after connect, and never again. A field report with 21 disconnects carried 11
     * readings, none of them near a death.
     *
     * Cleared on teardown alongside [linkUpSinceMs], and for the same reason: a reading carried over from
     * the PREVIOUS link would put a number on this link's drop that was never measured on it, which is
     * the failure mode the epitaph exists to prevent rather than commit. The pair travels to
     * [ConnectionReadout.linkEpitaph] together so the age is always printed with the value.
     *
     * Diagnostic only — nothing reads these to make a decision.
     */
    @Volatile
    /** #2397: how many RSSI readings this link produced, and their worst and total, so the epitaph can
     *  report a SHAPE rather than a point. #2332 added the ~60s periodic read and kept only the latest
     *  value, so a link that took 200 readings reported one of them: a field log showed 467 reads across
     *  three links and two epitaphs naming two numbers. Last alone cannot separate "marginal all along"
     *  from "walked out of range", which is the question a supervision timeout raises.
     *
     *  Free: these are fed by readings the ~60s read ALREADY takes. No extra radio work, no new timer.
     *
     *  Plain, not @Volatile, for the reason the frame counters below carry: `+=` is not atomic whatever
     *  it is annotated with, and an approximate count still answers the question. The stash above is
     *  volatile because a torn read there would misattribute ONE reading to the wrong link; being one
     *  reading out in a mean of two hundred changes nothing a reader would act on. */
    internal var rssiReads = 0

    internal var rssiWorstDbm: Int? = null

    internal var rssiSumDbm = 0

    internal var lastRssiDbm: Int? = null

    /** Wall time (ms) [lastRssiDbm] was read. Meaningless unless [lastRssiDbm] is non-null; the two are
     *  written together under the GATT callback and cleared together on teardown. */
    @Volatile
    internal var lastRssiAtMs: Long = 0L

    /**
     * Wall time (ms) this link reached STATE_CONNECTED, or null while down. Read only to LOG how long a
     * connection was held before it dropped.
     *
     * Why it is worth a field: reaching STATE_CONNECTED zeroes [failedReconnectAttempts], and that
     * counter is the ONLY input to [scanModeForReconnectAttempts]. So a strap that connects and drops
     * repeatedly — edge of range, phone in another room — never accumulates a streak and every rescan
     * stays on the battery-hungry SCAN_MODE_LOW_LATENCY, which the PR #588 backoff was meant to escape.
     * The #982 guard covers the never-bonded variant of that loop; a bonded-but-short-lived link is not
     * covered. Printing the hold time makes the pattern readable in an ordinary strap log: a run of
     * drops that all say `attempt 1` with a short `held` is that bug, with no instrumentation needed.
     *
     * Diagnostic only — nothing reads this to make a decision.
     */
    @Volatile
    internal var linkUpSinceMs: Long? = null

    /** Count of INVOLUNTARY reconnects this run, surfaced as the reconnect-churn count. Reset by an
     *  intentional disconnect. */
    internal var connReconnectCount = 0

    /** The last live frame TYPE name seen while the Connection test mode is ON, so it emits one frame-timing
     *  line per genuine type transition (never per frame - the raw flood repeats one type). Test-only: it is
     *  read AND written exclusively inside the mode gate, so the live hot path is untouched when the mode is
     *  off. The Swift side instead reuses LiveState.lastFrameType (a production field the Live console readout
     *  maintains anyway); Android has no such field, so this mirrors the emit while staying zero-cost off. */
    // #1151 detailed-capture: frame timing is accumulated per-type over a rolling window and flushed as ONE
    // summary line, instead of a line per frame-TYPE transition (which was ~a third of a real capture, so the
    // noise crowded actionable offload/reconnect/re-score history out of the 8MB rolling buffer). Test-only
    // state, touched only inside the CONNECTION-domain gate.
    internal val connFrameCounts = LinkedHashMap<String, Int>()

    internal var connFrameWindowStartMs = 0L

    /** Frames of history in this sync ([historyTypes]). Zero at a timeout means that the strap never answered the request
     *  at all (5/MG retry trigger, #78 fork). */
    internal var offloadFramesThisSession = 0

    /** Those of them that are records, and not the START or END around them. Without one, nothing was read. */
    internal var recordFramesThisSession = 0

    /** Wall time (ms) this offload burst began, for the #1007 throughput line. Stamped by
     *  [enterBackfilling] and NEVER cleared, so it holds the PREVIOUS burst's start between bursts - both
     *  readers pair it with `backfilling`, which is only true when [enterBackfilling] has re-stamped it.
     *  Read in [exitBackfilling] for a classified exit, and in [reset] for a burst a disconnect cut short -
     *  the same two paths that already own [offloadFramesThisSession], so this adds no new thread. */
    internal var backfillStartedAtMs = 0L

    /** When the open pages were last told of new history, or the sync began. */
    @Volatile internal var pagesToldAtMs = 0L

    /** #174 deep-packet cooldown: wall time (ms) of the most recent offload frame OR HISTORY_COMPLETE.
     *  A type-0x2F arriving just after a backfill ends (backfilling already flipped false) is a TRAILING
     *  historical frame, not the live R22 stream, so it must not be counted as a "live deep packet".
     *  0 = no offload reference yet this session. Mirrors macOS BLEManager.lastOffloadFrameAt. */
    internal var lastOffloadFrameAtMs = 0L

    /** One-shot per session: SEND_HISTORICAL_DATA already fired (gate + fail-open can both call). */
    internal var historicalKickSent = false

    internal val backgroundHistoryReconnect get() = capturePriority.backgroundRecovery

    internal var pendingPartialRetry: PartialRetry? = null

    internal var activeRecovery: CapturePriorityReconnect.Purpose.Recovery? = null

    internal var activePartialRetry: PartialRetry? = null

    internal var historySampleOwner: String? = null

    internal var historySelection: StrapActiveSelection? = null

    internal val sampledHeads = MgHistoryHead()

    internal val historyRecordTypes = setOf(47, 52)

    internal val historyMetadataTypes = setOf(49, 56)

    /**
     * The packet types that come only when history was asked for: records, and what opens and closes a block. They alone say that a sync
     * goes on. An event and the strap's own text also come live, so they say nothing about it (strap-125b).
     */
    internal val historyTypes = historyRecordTypes + historyMetadataTypes

    internal val endDiagnostic = HistoryEndDiagnostic()

    internal val logUnexpectedMetadata: (ByteArray) -> Unit = { frame ->
        endDiagnostic.inspect(frame, a.link.connectedFamily)?.let { a.log(it) }
    }

    internal var historyTrigger = BackfillTrigger.CONNECT

    internal val capturePriority = CapturePriorityReconnect()

    internal val unconfirmedHistoryAttemptTokens = ArrayDeque<Long>()

    internal var activeHistoryWriteAccepted = false

    // END and COMPLETE carry no attempt ID. Only a link reset rules out replies from an interrupted attempt.
    internal var linkHasUnsettledHistoryAttempt: Boolean = false

    /** 5/MG zero-frame retries used this CONNECTION (max 2 — then the 900s periodic timer owns it). */
    internal var whoop5HistoryAttempts = 0

    /** One-shot debounce: a post-backfill scoring pass is already scheduled/running. */
    internal val analyzeAfterBackfillScheduled = java.util.concurrent.atomic.AtomicBoolean(false)

    internal val analyzeAfterBackfillPending = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Originating device owner captured when a chunk commits so debounce cannot settle a different device (`2B`). */
    @Volatile internal var pendingPostBackfillOwner: String? = null

    /** Guards the once-per-connect initial offload kick (Swift `backfillStarted`). */
    internal var backfillStarted = false

    // #520 DIS identity — read ONCE per connection, post-handshake, 5/MG only. Serial and hardware
    // revision are immutable, so they are never re-polled (unlike the battery). Reset on disconnect.
    internal var disRead = false

    /** DIS strings that have landed non-empty on this link. Cleared with [disRead]. */
    internal val disLanded = HashSet<UUID>()

    /**
     * Re-arm the idle watchdog. Called on every offload frame during backfill; if the strap goes
     * silent the timer fires and we exit the session. Port of `armBackfillTimeout`.
     */
    internal var peekEndQuiet: Runnable? = null

}

/**
 * Seed the last-sync display from the ACTIVE strap's own stamp — PR #556's intent, correctly attributed.
 *
 * Resolved against the registry's active row, exactly as the strap-log header resolves firmware and
 * last-sync. NOT against `NoopPrefs.lastDevice`, which records the last strap to BOND: on a two-strap
 * install that is whichever was worn most recently, not the one the screens are scoped to, so seeding
 * from it would put one strap's sync time on the other's Today screen.
 *
 * Pre-split stamps are never evidence of an ACK. Attribute them to peek only, never another strap's sync.
 */
internal fun WhoopClientAssembly.seedLastSyncFromActiveStrap() {
    val registry = (context.applicationContext as? com.noop.NoopApplication)?.deviceRegistry ?: return
    val expectedDevice = deviceId
    ioScope.launch {
        // A list that cannot be read does not say that there was no sync, so it is read again.
        var again = STAMP_RETRY_MS
        var read = com.noop.core.runCatchingCancellable { registry.all() }.getOrNull()
        while (read == null) {
            delay(again)
            if (deviceId != expectedDevice || disposed) return@launch
            again = (again * 2).coerceAtMost(STAMP_RETRY_MAX_MS)
            read = com.noop.core.runCatchingCancellable { registry.all() }.getOrNull()
        }
        val rows = read
        val address = (rows.firstOrNull { it.id == expectedDevice } ?: rows.singleOrNull())?.peripheralId
        runCatching { NoopPrefs.migrateLegacyHistorySyncFor(context, address, rows.size) }
        val sync = runCatching { NoopPrefs.lastSyncAtFor(context, address) }.getOrDefault(0L).takeIf { it > 0L }
        val peek = runCatching { NoopPrefs.lastPeekAtFor(context, address) }.getOrDefault(0L).takeIf { it > 0L }
        projection._state.update { st ->
            if (deviceId != expectedDevice) st
            else st.copy(lastSyncAt = st.lastSyncAt ?: sync, lastPeekAt = st.lastPeekAt ?: peek, syncStampsRead = true)
        }
    }
}

private const val STAMP_RETRY_MS = 2_000L
/** Until it is read, a day page can only say that there was no sync, so it is not left for minutes. */
private const val STAMP_RETRY_MAX_MS = 15_000L

/** Read-only seam for Strap Hub UI and W2.5. */
internal fun WhoopClientAssembly.historyOffloadLedgerReader(): com.noop.ble.offload.HistoryOffloadLedgerReader = history.historyOffloadLedger

/** Deterministic redacted JSON export (`goose-offload-ledger-v1`). Flushes queued writes first. */
internal fun WhoopClientAssembly.exportHistoryOffloadLedgerJson(): String {
    history.historyOffloadLedger.flush()
    return history.historyOffloadLedger.exportRedactedJson()
}

internal fun WhoopClientAssembly.bumpOffloadGeneration(): Int {
    val next = history.offloadGeneration.incrementAndGet()
    for (write in commands.writeQueue) {
        if (write.ackOwner != null && write.ackOwner?.generation != next) {
            write.ackResult?.complete(com.noop.ble.offload.AckDisposition.REFUSED_STALE_ATTEMPT)
        }
    }
    return next
}

/**
 * Did this strap's advertised name change since its last link? The name is the wearer's own text, so
 * only a one-way hash of it is kept (per device key, in private prefs) and only the yes/no reaches the row.
 */
internal fun WhoopClientAssembly.noteAdvertisedName(session: com.noop.ble.ledger.LinkSessionAccumulator, advertisedName: String?) {
    val name = advertisedName?.takeIf { it.isNotBlank() } ?: return
    runCatching {
        val prefs = context.getSharedPreferences(LINK_IDENTITY_PREFS, android.content.Context.MODE_PRIVATE)
        val hash = com.noop.ble.ledger.LinkDeviceKey.nameHash(name)
        prefs.getString(session.deviceKey, null)?.let { session.setAdvertisedNameChanged(it != hash) }
        prefs.edit().putString(session.deviceKey, hash).apply()
    }
}

/** Select the reported firmware; defer comparing sources until the link's final value is known. */
internal fun WhoopClientAssembly.recordDiagnosticFirmware(firmwareVersion: String, source: String) {
    val session = diagnostics.activeLinkSession ?: return
    session.setFirmware(firmwareVersion, source)
    session.setHardwareFamily(diagnosticFamilyTag(link.connectedFamily))
}

/** Checkpoint identity as independently arriving DIS and hello readings settle. */
internal fun WhoopClientAssembly.persistDiagnosticLinkIdentity(session: com.noop.ble.ledger.LinkSessionAccumulator? = diagnostics.activeLinkSession) {
    if (session == null) return
    // Snapshot on the same writer as packet checkpoints; an earlier snapshot could overwrite newer counts.
    diagnosticWrite { session.snapshotIfOpen()?.let { diagnostics.diagnosticLinkLedger.upsert(it) } }
    diagnostics._linkIdentityRevision.update { it + 1 }
}

internal fun WhoopClientAssembly.closeSupersededDiagnosticLink() {
    val session = synchronized(diagnostics.diagnosticLinkLock) {
        diagnostics.activeLinkSession.also { diagnostics.activeLinkSession = null }
    }
    session?.let { closeDiagnosticLinkSession(it, "superseded") }
}

/** Ledger write 3 of 3, and the one capability observation that counts the link. */
internal fun WhoopClientAssembly.finalizeDiagnosticLinkSession(status: Int) {
    val session = synchronized(diagnostics.diagnosticLinkLock) {
        val s = diagnostics.activeLinkSession
        diagnostics.activeLinkSession = null
        s
    } ?: return
    // A hello the stack accepted and the strap never completed. handleDisconnect counts it as a
    // refusal after this row is closed, so it is recorded here, on the same condition.
    if (link.clientHelloWriteAtMs != null && !isInsufficientAuthStatus(status) &&
        countsAsBondRefusal(false, true, link.didBond, link.connectedFamily)
    ) {
        session.setBondRefusal(com.noop.ble.ledger.LinkIdentity.BOND_REFUSAL_HELLO_UNANSWERED)
    }
    closeDiagnosticLinkSession(session, when {
        link.intentionalDisconnect -> "intentional"
        session.snapshot().bondState == "BOND_REFUSED" && status == BluetoothGatt.GATT_SUCCESS -> "bond-refused"
        else -> "status=$status"
    })
}

internal fun WhoopClientAssembly.closeDiagnosticLinkSession(session: com.noop.ble.ledger.LinkSessionAccumulator, reason: String) {
    val armedBeforeClose = session.currentlyArmedStreams()
    synchronized(diagnostics.diagnosticLinkLock) {
        diagnostics.lastArmedStreamsByDevice = session.deviceKey to armedBeforeClose
    }
    // Start anchor plus monotonic time since: never before the start, never before the last frame.
    val closeElapsedMs = diagnostics.diagnosticElapsedClock()
    val endedAtMs = session.receiptWallMs(closeElapsedMs)
    val finalized = session.finish(endedAtMs = endedAtMs, disconnectReason = reason, endedElapsedMs = closeElapsedMs)
    val observation = session.capabilityObservation(endedAtMs, endOfLink = true)
    diagnosticWrite {
        val store = diagnostics.firmwareCapabilityStore
        if (store is com.noop.ble.ledger.SqliteFirmwareCapabilityStore) {
            store.finishLink(finalized, observation)
        } else {
            diagnostics.diagnosticLinkLedger.upsert(finalized)
            observation?.let { store.recordObservation(it) }
        }
    }
}

/** The core has stored a block with readings. */
internal fun WhoopClientAssembly.onHistoryBlockStored() {
    val chunkOwner = history.historySampleOwner ?: deviceId
    history.pendingPostBackfillOwner = chunkOwner
    noteScore(chunkOwner, com.noop.ble.control.StrapOperationalTruth.Scoring.BACKLOG)
    history.decodedChunksThisSession += 1   // invoked once per non-empty decoded chunk (#77 family tally)
    if (history.decodedChunksThisSession == 1 || history.decodedChunksThisSession % 10 == 0) {
        val isPeek = diagnostics.activeOffloadMode == com.noop.ble.offload.OffloadMode.PEEK
        projection._state.update {
            it.copy(
                decodedChunksThisSession = history.decodedChunksThisSession,
                syncChunksThisSession = if (isPeek) history.decodedChunksThisSession else history.ackedChunksThisSession,
            )
        }
    }
    tellPagesOfNewHistory(isOver = false)
    schedulePostBackfillAnalysis()
}

/** A long sync stores a block every second or two, and each time the open pages read everything again. */
private const val PAGES_HEAR_OF_HISTORY_EVERY_MS = 60_000L

/**
 * The open pages read the store again when a sync brought something new: at most once a minute while it runs, and once when it
 * is over. They do not wait for the scores, which come later and can fail (strap-52).
 */
private fun WhoopClientAssembly.tellPagesOfNewHistory(isOver: Boolean) {
    if (history.sync.totals.rows <= 0) return
    val nowMs = diagnostics.diagnosticElapsedClock()
    if (!isOver && nowMs - history.pagesToldAtMs < PAGES_HEAR_OF_HISTORY_EVERY_MS) return
    history.pagesToldAtMs = nowMs
    CoreRuntime.noteDataChanged()
}

/**
 * Stores once more what the raw copy of the last seven days has and the store has not
 * ([com.noop.ble.offload.RawCopyReadBack]), and scores the days it changed. No page asks for it yet.
 */
internal suspend fun WhoopClientAssembly.readRawCopyBack(): com.noop.ble.offload.RawCopyReadBack.Result =
    withContext(Dispatchers.IO) {
        CoreShadowHost.ensureStarted(context, deviceId, followActive = false)
        val result = com.noop.ble.offload.RawCopyReadBack(history.rawOutbox, history::admitLive).readBack()
        log(result.line())
        if (result.newRows.isNotEmpty()) {
            NoopPrefs.markSensorIntentCommittedSync(context, deviceId, "raw_copy_read_back")
            schedulePostBackfillAnalysis()
        }
        result
    }

private const val SCORING_WAIT_POLL_MS = 500L

internal fun WhoopClientAssembly.schedulePostBackfillAnalysis() {
    if (!history.analyzeAfterBackfillScheduled.compareAndSet(false, true)) {
        // A later chunk arrived while the debounce or scoring pass was already active. Remember it:
        // sleep-critical gravity commonly trails HR, and dropping this signal is how a partial first
        // pass could become the final answer until the 15-minute backstop.
        history.analyzeAfterBackfillPending.set(true)
        return
    }
    // The debounce is part of the calculation lifecycle. Publish this before waiting so Sleep never
    // flashes a final "not detected" verdict between HISTORY_COMPLETE and the scoring pass starting.
    projection._state.update { it.copy(analyzingHistory = true) }
    val queuedOwner = history.pendingPostBackfillOwner ?: history.historySampleOwner ?: deviceId
    val appAtQueue = context.applicationContext as? com.noop.NoopApplication
    val capturedAdmissionGen = appAtQueue?.writerAdmission?.currentGeneration()
    ioScope.launch {
        try {
            delay(POST_BACKFILL_ANALYZE_DELAY_MS) // let trailing chunks of the same session land
            // Not before the strap has handed over everything, however long that takes. The core knows when that is.
            while (CoreRuntime.scoringWaits()) delay(SCORING_WAIT_POLL_MS)
            // Every chunk that landed during the wait is already in the pass that starts now.
            history.analyzeAfterBackfillPending.set(false)
            // 2B: scope pass strictly to the originating chunk owner; if device switched away, do NOT settle another device's debt.
            val scoreOwner = queuedOwner
            val scoreEpoch = StrapNativeSession.activeSelection
            fun currentOwner() = scoreOwner == deviceId && scoreEpoch === StrapNativeSession.activeSelection
            val app = context.applicationContext as? com.noop.NoopApplication
            if (app?.writerAdmission?.isSampleMode == true || isSampleMode) return@launch
            if (CoreRuntime.available) {
                val profileStore = ProfileStore.from(context)
                CoreShadowHost.ensureStarted(context, scoreOwner, followActive = false)
                if (!CoreRuntime.flushAndAwaitQueuedEvents() || !currentOwner()) return@launch
                log("re-score: trigger=post-offload native=true")
                com.noop.core.runCatchingCancellable {
                    // 2B + 2D: snapshot (scoreOwner, storeGen, dirtyGen) AND settle debt inside the admission lease!
                    val runPassInsideLease: suspend () -> Pair<Boolean, Boolean> = {
                        val snapshotStoreGen = NoopPrefs.scoringStoreGeneration(context)
                        val targetDirtyGen = NoopPrefs.lastDirtySensorGeneration(context, scoreOwner)
                        val committed = CoreAnalysis.analyzeAndWait(scoreOwner,
                            profileStore,
                            effortBanister = NoopPrefs.banisterEffort(context),
                            sleepStagerV2 = puffinExperiment.experimentalSleepV2,
                            motionAwareWake = puffinExperiment.motionAwareWake,
                            deepHrvWindow = UnitPrefs.hrvWindow(context) == HrvWindow.DEEP_SLEEP,
                            dayCycleMode = NoopPrefs.dayCycleMode(context).persistedValue,
                            healthspan = com.noop.core.CoreFeatures.healthspan(context),
                            rhythmAge = com.noop.core.CoreFeatures.rhythmAge(context),
                            extras = CoreAnalysis.extras(
                                context,
                                profileStore, rawMutation = true,
                                spo2CandidateDisplay = NoopPrefs.spo2CandidateDisplay(context),
                                afterOffload = true,
                            ),
                        )
                        CoreRuntime.flushPassLog { line -> log(line) }
                        if (committed && currentOwner()) {
                            var settlementFailed = false
                            val cleared = if (targetDirtyGen > 0L) {
                                try {
                                    NoopPrefs.markSensorGenerationScoredSync(
                                        context = context,
                                        scoredUpToGeneration = targetDirtyGen,
                                        deviceId = scoreOwner,
                                        expectedStoreGeneration = snapshotStoreGen,
                                    )
                                } catch (ce: kotlinx.coroutines.CancellationException) {
                                    throw ce
                                } catch (_: Exception) {
                                    settlementFailed = true
                                    false
                                }
                            } else {
                                NoopPrefs.scoringStoreGeneration(context) == snapshotStoreGen &&
                                    !NoopPrefs.hasPendingScoringDebt(context, scoreOwner)
                            }
                            val fullyCleared = !settlementFailed && cleared && !NoopPrefs.hasPendingScoringDebt(context, scoreOwner)
                            app?.refreshScoringPendingState()
                            (!settlementFailed) to fullyCleared
                        } else {
                            NoopPrefs.markScoringDeferredSync(context, "deferred_post_offload", scoreOwner)
                            app?.refreshScoringPendingState()
                            false to false
                        }
                    }
                    val (committed, debtCleared) = if (app != null) {
                        when (val res = app.writerAdmission.admit(
                            kind = com.noop.ProcessWriterAdmission.Kind.SCORING,
                            expectedGeneration = capturedAdmissionGen,
                            block = runPassInsideLease,
                        )) {
                            is com.noop.ProcessWriterAdmission.AdmissionResult.Executed -> res.value
                            else -> {
                                try {
                                    NoopPrefs.markScoringDeferredSync(context, "admission_rejected", scoreOwner)
                                    app.refreshScoringPendingState()
                                } catch (_: Exception) {
                                    // Dirty generation remains > scored.
                                }
                                false to false
                            }
                        }
                    } else {
                        runPassInsideLease()
                    }
                    if (committed && currentOwner()) {
                        // 2B: keep BACKLOG whenever a newer chunk arrived during analysis!
                        val truth = if (debtCleared) {
                            com.noop.ble.control.StrapOperationalTruth.Scoring.CURRENT
                        } else {
                            com.noop.ble.control.StrapOperationalTruth.Scoring.BACKLOG
                        }
                        noteScore(scoreOwner, truth)
                        try {
                            NoopPrefs.of(context).edit()
                                .putLong("score.lastPassAt", System.currentTimeMillis() / 1000).apply()
                        } catch (_: Exception) {
                            // Best-effort in minimal mock-context unit tests.
                        }
                        CoreAnalysis.today()?.let { log("Core shadow analysis: $it") }
                        log("Backfill: post-sync SwiftCore scoring pass done (debtCleared=$debtCleared)")
                    } else {
                        log("Backfill: SwiftCore scoring pass did not commit; watermark retained")
                    }
                }.onFailure { err ->
                    try {
                        NoopPrefs.markScoringDeferredSync(context, "failed_post_offload", scoreOwner)
                        app?.refreshScoringPendingState()
                    } catch (_: Exception) {
                        // Dirty generation remains > scored.
                    }
                    log("Backfill: post-sync SwiftCore scoring failed: ${err.message}")
                }
            } else {
                try {
                    NoopPrefs.markScoringDeferredSync(context, "core_unavailable", scoreOwner)
                    app?.refreshScoringPendingState()
                } catch (_: Exception) {
                    // Dirty generation remains > scored.
                }
                log("Backfill: SwiftCore unavailable; scoring skipped")
            }
            // Keep the opt-in Health Connect writeback fresh in background-only operation too.
            if (NoopPrefs.hcWriteback(context) && !isSampleMode && app?.writerAdmission?.isSampleMode != true) {
                // #660: log the count AND any PII-safe failure categories (the writer also persists
                // the outcome to prefs, so Data Sources surfaces a failing background share).
                runCatching { HealthConnectWriter.write(context, repository, deviceId) }
                    .onSuccess { r ->
                        val suffix = buildString {
                            if (r.dailyFullWrite) append(" (daily full write)")
                            if (!r.corePlanUsed) append(" (no core plan)")
                            if (!r.ok) {
                                val detail = if (r.failureDetails.isNotEmpty()) r.failureDetails.joinToString("; ")
                                else r.failures.joinToString()
                                append(" (failed: $detail)")
                            }
                        }
                        log("HC writeback: ${r.written} record(s)$suffix")
                    }
            }
        } finally {
            val retryAlreadyQueued = history.analyzeAfterBackfillPending.getAndSet(false)
            if (!retryAlreadyQueued) projection._state.update { it.copy(analyzingHistory = false) }
            history.analyzeAfterBackfillScheduled.set(false)
            // If anything landed after this pass was scheduled, run once more after the same quiet
            // grace. The complete analysis fingerprint makes a duplicate retry cheap, while a trailing
            // gravity/RR/sleep-state chunk now gets the decisive sleep-detection pass immediately.
            // Check pending again after releasing the scheduled latch so a chunk racing this finally
            // block cannot strand its retry signal.
            if (retryAlreadyQueued || history.analyzeAfterBackfillPending.getAndSet(false)) {
                schedulePostBackfillAnalysis()
            }
        }
    }
}

/** `, held 24s` for the drop log, or an empty string if we never reached STATE_CONNECTED. */
internal fun WhoopClientAssembly.heldForLogSuffix(): String {
    val since = history.linkUpSinceMs ?: return ""
    return ", held ${(diagnostics.diagnosticElapsedClock() - since) / 1000}s"
}

/** Flush the accumulated frame-timing counts as ONE summary line and reset the window. No-op when
 *  nothing has accumulated (capture off, or already flushed). Called on the 60s boundary AND on
 *  disconnect — the latter so the frames RIGHT BEFORE a drop are recorded rather than stranded in an
 *  un-flushed window, and so the next connection's window can't span the (possibly hours-long) quiet
 *  gap and report a misleading windowSec. */
internal fun WhoopClientAssembly.flushFrameTimingSummary() {
    if (history.connFrameCounts.isEmpty()) return
    val elapsedSec = ((diagnostics.diagnosticElapsedClock() - history.connFrameWindowStartMs).coerceAtLeast(0L)) / 1000L
    log(formatFrameTimingSummary(history.connFrameCounts, elapsedSec), com.noop.testcentre.TestDomain.CONNECTION)
    history.connFrameCounts.clear()
    history.connFrameWindowStartMs = 0L
}

/**
 * Start a historical-offload session: tell the state machine to begin, flip the routing flag,
 * kick the strap with SEND_HISTORICAL_DATA, and arm the idle watchdog. Port of `beginBackfill`.
 *
 * Payload MUST be [0x00], NOT empty: verified on-device that this strap serves type-47 only with
 * [0x00] (the Mac ground-truth offload uses [0x00] too). Plain offload — the strap streams
 * HISTORY_START -> type-47 records -> HISTORY_END (acked) ... -> HISTORY_COMPLETE.
 */
internal fun WhoopClientAssembly.beginBackfill() = beginBackfill(BackfillTrigger.MANUAL)

private const val CORE_WAIT_MS = 5_000L
private const val CORE_WAITS_PER_LINK = 12

internal fun WhoopClientAssembly.beginBackfill(trigger: BackfillTrigger) = beginBackfill(trigger, null)

internal fun WhoopClientAssembly.beginBackfill(trigger: BackfillTrigger, retry: PartialRetry?,
        recovery: CapturePriorityReconnect.Purpose.Recovery? = null) {
    if (isSampleMode) {
        log("Backfill: $trigger skipped while Sample mode is active")
        return
    }
    // Only the core can store history, and at the start of the app it may still be opening its store.
    if (!history.core.isReady) {
        val isAskedAgain = history.waitsForCore < CORE_WAITS_PER_LINK
        log("Backfill: $trigger, but the core has no store open" + if (isAskedAgain) "; asked again in ${CORE_WAIT_MS / 1000} s" else "")
        if (isAskedAgain) {
            history.waitsForCore += 1
            runOnThisLink(CORE_WAIT_MS) { beginBackfill(trigger, retry, recovery) }
        }
        return
    }
    history.waitsForCore = 0
    if (aliasInFlight(deviceId) || capture.claspEcg.blocksHistory || capture.imuSession.blocks || projection.transferLease.owner != null || history.capturePriority.reserved.value) {
        log("Backfill: $trigger deferred by active capture, transfer or replacement")
        return
    }
    if (history.linkHasUnsettledHistoryAttempt) {
        val ordinary = trigger == BackfillTrigger.PERIODIC || trigger == BackfillTrigger.FOREGROUND || trigger == BackfillTrigger.STRAP
        if (ordinary && history.historySelection === StrapNativeSession.activeSelection && history.historySampleOwner == deviceId &&
            diagnostics.activeOffloadMode == com.noop.ble.offload.OffloadMode.PEEK &&
            history.sampledHeads.alreadySampled(diagnostics.activeOffloadDeviceKey, RangeSnapshot.from(diagnostics.lastStructuredRange))) {
            livePersistence.lastBackfillAtMs = diagnostics.diagnosticElapsedClock()
            log("Backfill: $trigger deduplicated for sampled MG head")
        } else {
            val accepted = replaceFencedLink(null, null, trigger)
            log("Backfill: $trigger fenced replacement accepted=$accepted")
        }
        return
    }
    if (history.unconfirmedHistoryAttemptTokens.isNotEmpty()) {
        log("Backfill: $trigger deferred by unconfirmed history attempt")
        return
    }
    if (!link.connectHandshakeDone) {
        link.backfillDeferralsThisLink += 1
        // familyEstablished is read BEFORE connectedFamily on purpose: the happens-before it carries
        // is what makes the family read safe, and connectedFamily otherwise holds a default or the
        // previous link's value. Same ordering rule as batterySource(familyEstablished, family).
        val established = link.familyEstablished
        log(backfillDeferredLine(
            family = if (established) link.connectedFamily.name else null,
            didBond = link.didBond,
            helloEverWrittenThisLink = link.helloWrittenThisLink,
            explicitBondRequestedThisLink = link.explicitBondRequestedThisLink,
            deferralsThisLink = link.backfillDeferralsThisLink,
            msSinceConnect = if (link.connectedAtMs > 0L) diagnostics.diagnosticElapsedClock() - link.connectedAtMs else -1L,
            // #1802: name the unbonded-offload probe when the structural-unreachable case applies.
            // The probe is the one action that exists for this state, and without this hint the
            // diagnostic reads as hopeless when it is not.
            unbondedProbeOptedIn = puffinExperiment.unbondedOffload,
            unbondedProbeRetired = unbondedProbeRetired(
                previouslyRefused = unbondedOffloadPreviouslyRefused(link.lastDeviceAddress),
                silentLinksSoFar = link.unbondedProbeSilentLinks,
                inconclusiveLinksSoFar = link.unbondedProbeInconclusiveLinks,
            ),
        ))
        return
    }
    if (history.backfilling) return
    val sampleOwner = history.sync.selectedOwner()
    val gen = bumpOffloadGeneration()
    if (!projection.transferLease.beginHistory(gen)) {
        log("Backfill: $trigger refused by transfer lease")
        return
    }
    completePendingPostAttemptRange(rangeAfter = null, allowAutoContinue = false)
    val startedAtMs = diagnostics.diagnosticWallClock()
    if (!diagnostics.offloadOrphansClosed) {
        diagnostics.offloadOrphansClosed = true
        runCatching { history.historyOffloadLedger.enqueueCloseOrphans(startedAtMs) }
    }
    val ackRevision = NoopPrefs.historyAckRevision()
    // A command answered on the verified unbonded path proves read access only.
    val unbondedHistory = !projection._state.value.encryptedBond && link.unbondedProbeEvidence == UnbondedProbeEvidence.ANSWERS_COMMANDS
    val mode = if (retry == null && recovery?.peek != true && !unbondedHistory && historyAckAllowed()) com.noop.ble.offload.OffloadMode.ACK else com.noop.ble.offload.OffloadMode.PEEK
    val devKey = com.noop.ble.ledger.LinkDeviceKey.of(link.lastDeviceAddress ?: deviceId)
    val initialRangeBefore = if (link.connectedFamily == DeviceFamily.WHOOP4 && projection._state.value.backlogAtConnect?.heuristic == false) {
        com.noop.ble.offload.RangeSnapshot.from(diagnostics.lastStructuredRange)
    } else {
        null
    }
    val fw = projection._state.value.strapFirmware ?: diagnostics.activeLinkSession?.snapshot()?.firmwareVersion
    val fwSrc = diagnostics.activeLinkSession?.snapshot()?.fwSource
    val linkId = diagnostics.activeLinkSession?.linkId
    val attemptId = runCatching {
        history.historyOffloadLedger.startAttempt(
            com.noop.ble.offload.OffloadAttempt(
                deviceKey = devKey,
                linkId = linkId,
                sessionSeq = gen,
                trigger = trigger.name.lowercase(),
                family = if (link.connectedFamily == DeviceFamily.WHOOP5) "whoop5" else "whoop4",
                firmware = fw,
                fwSource = fwSrc,
                mode = mode,
                startedAtMs = startedAtMs,
                rangeBefore = initialRangeBefore,
                backlogPagesBefore = initialRangeBefore?.takeIf { it.isValidStructuredRing() }?.backlogPages,
                estMinBefore = initialRangeBefore?.takeIf { it.isValidStructuredRing() }?.estMin,
            ),
        )
    }.getOrDefault(0L).takeIf { it > 0L } ?: com.noop.ble.offload.HistoryController.nextNativeHandle().also {
        // The ledger says how a sync went, and holds no reading. So the history is asked for without a row in it.
        log("Backfill: the record of this sync could not be begun. The history is asked for all the same.")
    }
    val ackEnabled = mode == com.noop.ble.offload.OffloadMode.ACK &&
        ackRevision == NoopPrefs.historyAckRevision() && historyAckAllowed()
    var bound = false
    try {
        bound = history.sync.begin(
            family = link.connectedFamily,
            attemptId = attemptId,
            generation = gen,
            mayTell = ackEnabled,
            continuedAfterRows = diagnostics.consecutiveAutoContinues > 0,
            strapOffWrist = livePersistence.wristEventThisLink == false,
            expected = sampleOwner,
        )
    } catch (e: android.database.SQLException) {
        diagnostics.offloadOrphansClosed = false
        log("Backfill: history ledger unavailable during admission: ${e.message}")
    } finally {
        if (!bound) {
            projection.transferLease.endHistory()
            history._historyOffloadRevision.update { it + 1L }
        }
    }
    if (!bound) {
        log("Backfill: $trigger retired before history admission")
        return
    }
    history.activeRecovery = recovery
    history.activePartialRetry = retry
    history.historySampleOwner = sampleOwner.id
    history.historySelection = sampleOwner.selection
    history.historyTrigger = trigger
    history.endDiagnostic.reset()
    history.activeOffloadAttemptId = attemptId
    history.activeHistoryWriteAccepted = false
    history.offloadAckRevision = ackRevision
    diagnostics.activeOffloadMode = mode
    diagnostics.activeOffloadStartedAtMs = startedAtMs
    diagnostics.activeOffloadRangeBefore = initialRangeBefore
    diagnostics.activeOffloadDeviceKey = devKey
    diagnostics.activeOffloadFirmware = fw
    history._historyOffloadRevision.update { it + 1L }

    // A WHOOP 4 is not asked for its range again now, so what it said last on this link counts. It has gone on recording since, so
    // everything up to now can be its own. A record from long before its oldest one cannot: its time is wrong.
    if (link.connectedFamily == DeviceFamily.WHOOP4) {
        history.sync.oldestUnix = diagnostics.strapOldestTs
        history.sync.newestUnix = diagnostics.strapNewestTs?.let { maxOf(it, startedAtMs / 1000L) }
    }
    // Use the verified link sample strictly for WHOOP 4 backlog display (never as external-trim range authority).
    if (link.connectedFamily == DeviceFamily.WHOOP4 && projection._state.value.backlogAtConnect?.heuristic == false) {
        history.sync.observeLinkCachedRangeAtStart(diagnostics.lastStructuredRange)
    }
    history.backfilling = true
    livePersistence.lastBackfillAtMs = diagnostics.diagnosticElapsedClock()   // the BackfillPolicy floor is measured from the last KICK
    history.ackedChunksThisSession = 0
    history.decodedChunksThisSession = 0
    history.consoleChunksThisSession.set(0)
    history.consoleFramesThisSession = 0
    history.offloadFramesThisSession = 0
    history.recordFramesThisSession = 0
    history.backfillStartedAtMs = diagnostics.diagnosticElapsedClock()
    history.pagesToldAtMs = history.backfillStartedAtMs
    history.historicalKickSent = false
    projection._state.update {
        it.copy(backfilling = true, peekingHistory = mode == com.noop.ble.offload.OffloadMode.PEEK, historyNote = null,
            syncChunksThisSession = 0, decodedChunksThisSession = 0)
    }
    val repairDevice = deviceId
    if (link.connectedFamily == DeviceFamily.WHOOP5) projection.imuHistoryRepair.checkPriority(repairDevice) {
        if (history.backfilling && gen == history.offloadGeneration.get() && deviceId == repairDevice) {
            deviceCommands.repairNeedsHigh = true
            refreshConnectionPriority()
        }
    }
    refreshConnectionPriority()   // #477: escalate to HIGH for the offload burst (faster sync). No-op unless enabled.
    applyPreferredPhy()           // #533: prefer LE 2M for the burst (halves air-time). No-op unless enabled.
    // Opt-in raw capture (research aid): pref read fresh per session, like the probes gate.
    // Normally already open from the connect hook; this covers a capture switched on mid-session.
    if (link.connectedFamily == DeviceFamily.WHOOP5 && PuffinExperiment.from(context).isCaptureEnabled) {
        startWhoop5BackfillCapture()
        // Give the offload a FULL line budget. Since the capture was hoisted out of the `backfilling`
        // gate it also records the live flood, and on a link that stays up overnight that flood can
        // exhaust the 40k cap before the morning sync — pausing capture at exactly the moment the
        // offload arrives, and losing the material this feature exists to collect. The line cap is a
        // runaway guard, not a quota the live stream is entitled to spend, so the offload gets it
        // back. The BYTE cap still bounds the file and is untouched.
        captureArchive.captureLines = 0
    }
    if (link.connectedFamily == DeviceFamily.WHOOP5) {
        // Goose parity, hardware-validated (#78 fork): query the strap's stored range first and
        // fire the transfer on its SUCCESS response (PENDING precedes it). FAIL-OPEN: real
        // hardware sometimes swallows the first GET_DATA_RANGE entirely, so a 2s fallback fires
        // the first transfer. A prior no-progress sample requires a fresh head. WHOOP4 keeps its
        // proven blind-fire path untouched.
        diagnostics.offloadRangeBeforeSeq = null
        diagnostics.offloadRangeBeforeGeneration = gen
        sendCommand(CommandNumber.GET_DATA_RANGE, byteArrayOf(), withResponse = true, historyTicket = gen)
        handler.postDelayed({
            if (history.backfilling && gen == history.offloadGeneration.get() && !history.historicalKickSent) {
                log("Backfill: GET_DATA_RANGE unanswered — checking history eligibility")
                sendHistoricalKick()
            }
        }, DATA_RANGE_GATE_MS)
    } else {
        diagnostics.offloadRangeBeforeSeq = null
        diagnostics.offloadRangeBeforeGeneration = null
        sendHistoricalKick()
    }
    armBackfillTimeout()
    log("Backfill: session started — trigger=$trigger attempt=$attemptId")
}

internal fun WhoopClientAssembly.abortRetiredHistoryKick(ticket: Int?): Boolean {
    if (!history.backfilling || ticket != history.offloadGeneration.get() || history.sync.ownsSelection(history.sync.activeIdentity)) return false
    if (commands.pendingRetry?.let { it.cmd == CommandNumber.SEND_HISTORICAL_DATA && it.historyTicket == ticket } == true) {
        commands.pendingRetry = null
        commands.writeRetries = 0
    }
    history.sync.linkEnded()
    exitBackfilling("selection-retired")
    return true
}

/** Fire SEND_HISTORICAL_DATA exactly once per backfill session (gate + fallback can both call). */
internal fun WhoopClientAssembly.sendHistoricalKick() {
    if (history.historicalKickSent || !history.backfilling || abortRetiredHistoryKick(history.offloadGeneration.get())) return
    if (history.activeRecovery?.let { !recoveryMatches(it) || (link.connectedFamily == DeviceFamily.WHOOP5 &&
            diagnostics.activeOffloadRangeBefore?.isValidStructuredRing() != true) } == true) {
        history.sync.linkEnded()
        exitBackfilling("recovery-unverified")
        return
    }
    val retry = history.activePartialRetry
    if (retry != null && (!eligibleReplacement(retry) ||
            !history.sampledHeads.matchesPendingHead(retry.range, diagnostics.activeOffloadRangeBefore))) {
        history.sync.linkEnded()
        exitBackfilling("sampled-head")
        return
    }
    if (link.connectedFamily == DeviceFamily.WHOOP5 &&
        !history.sampledHeads.admit(diagnostics.activeOffloadDeviceKey, diagnostics.activeOffloadRangeBefore,
            manual = history.historyTrigger == BackfillTrigger.MANUAL,
            peek = diagnostics.activeOffloadMode == com.noop.ble.offload.OffloadMode.PEEK, link = history.connectGeneration)) {
        history.sync.linkEnded()
        exitBackfilling("sampled-head")
        return
    }
    history.historicalKickSent = true
    diagnostics.activeLinkSession?.recordHistoryRequested()
    sendCommand(CommandNumber.SEND_HISTORICAL_DATA, byteArrayOf(0), true, historyTicket = history.offloadGeneration.get())
}

/**
 * The single gated entry point for every historical-offload kick. Runs only when connected +
 * bonded and NOT already mid-backfill, then through [BackfillPolicy] (the Swift parity gate, now
 * ported — see Strand/BLE/BackfillPolicy.swift): the caller passes the [BackfillTrigger] so the
 * AUTOMATIC periodic/strap kicks are floored, empty-streak-backed-off, and skipped on an untrusted
 * clock, while manual/connect/foreground run at the 90s event floor. Previously the fixed 900s timer
 * was the only coarse limit, so a not-banking strap was re-offloaded every 15 min forever.
 *
 * #266: clockUntrusted is recomputed HERE from the live [strapNewestTs] and wall clock on every call
 * (never cached) — a strap that stays connected with a self-correcting RTC is re-evaluated on the very
 * next sync attempt of any kind, not just at the next disconnect/reconnect. Twin of the Swift
 * `BLEManager.requestSync`, which recomputes inline the same way.
 */
internal fun WhoopClientAssembly.requestSync(trigger: BackfillTrigger) = requestSync(trigger, null, null)

internal fun WhoopClientAssembly.requestSync(trigger: BackfillTrigger, recovery: CapturePriorityReconnect.Purpose.Recovery?, retry: PartialRetry?) {
    if (!link.linkOpenForTransfers || runReadyReplacement()) return
    val s = projection._state.value
    if (!canRequestSync(s.connected, s.linkEstablished, history.backfilling)) return
    val clockUntrusted = isFutureDatedNewest(diagnostics.strapNewestTs, System.currentTimeMillis() / 1000L)
    if (!historyController.shouldRunBackfill(
            trigger = trigger,
            nowSeconds = diagnostics.diagnosticElapsedClock() / 1000.0,
            lastBackfillAtSeconds = livePersistence.lastBackfillAtMs?.let { it / 1000.0 },
            // #battery: back off on EITHER a console-only streak (clock-lost, [emptySyncTracker]) OR a
            // plain empty-offload streak incl. idle-timeout stalls ([consecutiveEmptyOffloads]); the
            // latter is what stops the 15-min radio poll spinning on a caught-up strap.
            emptyStreak = maxOf(historyController.consecutiveEmptySyncs, diagnostics.consecutiveEmptyOffloads),
            clockUntrusted = clockUntrusted,
        )
    ) {
        // #1683: the empty streak only stretches the floor for the AUTOMATIC triggers (PERIODIC and
        // STRAP). Naming it on a CONNECT/FOREGROUND skip - which uses the flat event floor and is not
        // backed off at all - reads as though the streak caused the skip. It misled a reader of a real
        // capture, so the line now names the streak only where the streak is actually doing something.
        val streakGatesThisTrigger =
            trigger == BackfillTrigger.PERIODIC || trigger == BackfillTrigger.STRAP
        log(
            "Backfill: skipped ($trigger) - policy floor not met" +
                // BOTH the streak and the future-dated clock gate PERIODIC/STRAP only; CONNECT and
                // FOREGROUND use the flat event floor. Naming either on those triggers reads as a
                // cause, which is how this line misled a reader of a real capture.
                (if (streakGatesThisTrigger)
                    " (empty streak ${historyController.consecutiveEmptySyncs}" +
                        "${if (clockUntrusted) ", newest record future-dated" else ""})"
                else ""),
        )
        return
    }
    val pendingOwner = capture.imuSession.pendingOwner
    if (trigger == BackfillTrigger.CONNECT && pendingOwner != null) {
        capture.deferredImuConnect = pendingOwner to history.connectGeneration
        log("Backfill: CONNECT deferred for the selected IMU Stop")
        return
    }
    if (trigger != BackfillTrigger.AUTO_CONTINUE && recovery == null) {
        diagnostics.consecutiveAutoContinues = 0
    }
    beginBackfill(trigger, retry, recovery)
}

/**
 * Public "Sync now" entry point for a user-initiated manual offload (Live screen button, #93).
 *
 * A settled link uses [requestSync] directly. A fenced link reserves the manual request until a
 * replacement for the same strap is verified and ready for history. Posted to
 * the main looper because [beginBackfill] arms handler-scoped timers — the UI may call from any
 * thread, and every other timer/GATT path is pinned to this handler (see connectGatt(..., handler)).
 */
internal fun WhoopClientAssembly.syncNow() {
    handler.post {
        if (history.linkHasUnsettledHistoryAttempt && (aliasInFlight(deviceId) || capture.claspEcg.blocksHistory ||
                capture.imuSession.blocks || projection.transferLease.owner != null)) {
            log("Backfill: MANUAL deferred by active capture or transfer")
            return@post
        }
        if (history.capturePriority.transferToManual(link.connectedFamily, whoop5Variant().isMG)) {
            history.pendingPartialRetry = null
            runReadyReplacement()
        } else if (history.linkHasUnsettledHistoryAttempt) {
            replaceFencedLink(screen = null)
        } else requestSync(BackfillTrigger.MANUAL)
    }
}

/**
 * Refreshes [LiveState.hasPersistedSyncHold] off the main thread for the active strap's canonical
 * `deviceId` (exact same key passed to `strapSyncBegin`). Always publishes `false` in Sample Data
 * mode or when no strap ID is bound.
 */
internal fun WhoopClientAssembly.refreshPersistedSyncHold() {
    val ownerId = history.sync.deviceId.takeIf { it.isNotBlank() } ?: deviceId
    if (isSampleMode || ownerId.isBlank()) {
        projection._state.update { if (it.hasPersistedSyncHold) it.copy(hasPersistedSyncHold = false) else it }
        return
    }
    ioScope.launch {
        val held = if (isSampleMode) false else com.noop.core.runCatchingCancellable {
            history.core.hasPersistedHold(ownerId)
        }.getOrDefault(false)
        projection._state.update { st ->
            val currentOwner = history.sync.deviceId.takeIf { it.isNotBlank() } ?: deviceId
            if (isSampleMode || currentOwner != ownerId) {
                if (st.hasPersistedSyncHold) st.copy(hasPersistedSyncHold = false) else st
            } else if (st.hasPersistedSyncHold != held) {
                st.copy(hasPersistedSyncHold = held)
            } else {
                st
            }
        }
    }
}

/**
 * Explicit, opt-in, user-confirmed recovery action: clears a persisted `strap_asked_*` sync hold
 * (leaving all stored biometric/dose data untouched) so an already-stuck phone can resume draining.
 *
 * Refuses fail-closed (`false`) while a sync/backfill is active, in Sample Data mode, or without a
 * bound `deviceId`. Never runs automatically.
 */
internal suspend fun WhoopClientAssembly.clearStuckSyncHold(): Boolean {
    if (isSampleMode || history.backfilling || history.sync.isRunning) return false
    val ownerId = history.sync.deviceId.takeIf { it.isNotBlank() } ?: deviceId
    if (ownerId.isBlank()) return false
    val cleared = withContext(Dispatchers.IO) {
        if (isSampleMode || history.backfilling || history.sync.isRunning) false
        else com.noop.core.runCatchingCancellable { history.core.clearPersistedHold(ownerId) }.getOrDefault(false)
    }
    if (!cleared) {
        refreshPersistedSyncHold()
        return false
    }
    withContext(bleDispatcher) {
        history.unconfirmedHistoryAttemptTokens.clear()
        history.linkHasUnsettledHistoryAttempt = false
        history.pendingPartialRetry = null
        projection._state.update { st ->
            st.copy(
                hasPersistedSyncHold = false,
                historyCaptureBlocked = false,
                lastSyncError = if (st.lastSyncError == SYNC_NOT_WHOLE) null else st.lastSyncError,
            )
        }
        log("Backfill: manual_sync_hold_cleared")
    }
    return true
}

/**
 * App-active entry point (#267): call when NOOP comes to the foreground so opening the app pulls a
 * reasonably fresh sync instead of relying on the 900s periodic timer or an incidental reconnect.
 * Forwards to the SAME gated [requestSync] every other trigger uses — floored at the 90s event floor
 * and never empty-streak/clock-suppressed (see [BackfillPolicy.shouldRun]'s `.FOREGROUND` case) — so
 * it's a safe, cheap no-op no matter how often the caller invokes it.
 */
internal fun WhoopClientAssembly.onForeground() {
    handler.post { requestSync(BackfillTrigger.FOREGROUND) }
}

/** Periodic-timer callback: re-runs the type-47 offload (the primary metric sync). */
internal fun WhoopClientAssembly.triggerPeriodicBackfill() {
    requestSync(BackfillTrigger.PERIODIC)
    // Re-arm regardless so the cadence continues for the life of the connection. #477: the delay is
    // battery-adaptive (stretched when low), read fresh at each re-arm.
    handler.postDelayed(livePersistence.periodicBackfillRunnable, nextBackfillDelayMs())
}

internal fun WhoopClientAssembly.startBackfillTimer() {
    handler.removeCallbacks(livePersistence.periodicBackfillRunnable)
    handler.postDelayed(livePersistence.periodicBackfillRunnable, nextBackfillDelayMs())
}

internal fun WhoopClientAssembly.stopBackfillTimer() {
    handler.removeCallbacks(livePersistence.periodicBackfillRunnable)
}

/**
 * Feed an offload frame to [HistorySync] preserving exact arrival order. Frames are appended
 * synchronously (callback order) and drained sequentially by a single coroutine, so START/data/
 * END chunk assembly is never reordered. Port of `routeBackfillFrame` + the serial drain task.
 */
internal fun WhoopClientAssembly.routeBackfillFrame(ingress: HistorySync.Ingress) {
    val lease = livePersistence.backfillDrain.enqueue(ingress) ?: return
    val link = diagnostics.activeLinkSession
    val generation = history.connectGeneration
    val onBankedOffload: (InsertCounts) -> Unit = { addBankedOffload(link, it) }
    // Single-flight across links: a previous link's drain can still be suspended in an ingest (a chunk's END in
    // its store write) after [BackfillDrainGate.reset] handed this link a fresh lease. Waiting for it keeps the
    // sync from running two ingests at once; its stale lease then polls nothing and it ends. Adapted from
    // ayiskakov/noop (W06-008); the Swift twin is `BackfillDrain`.
    val previous = livePersistence.lastBackfillDrainJob
    livePersistence.lastBackfillDrainJob = ioScope.launch {
        previous?.join()
        var ownsDrain = true
        // A throw from ingest() must NEVER leave the drain stuck owned (that would wedge the
        // offload — every later frame returns early and the queue never drains). finally guarantees
        // the lease is released even if a chunk handler throws. (#77/#91 hardening.)
        try {
            while (true) {
                val f = livePersistence.backfillDrain.pollOrRelease(lease)
                if (f == null) {
                    ownsDrain = false
                    break
                }
                val completed = try {
                    history.sync.ingest(f, onBankedOffload)
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (t: Throwable) {
                    // It is noted there: nothing more of this sync is acknowledged.
                    log("Backfill: drain error (${t.message}) — skipping frame, offload continues without acknowledging")
                    null
                }
                // The strap said that it is done.
                if (completed != null) {
                    handler.post {
                        if (completed.attempt.generation == history.offloadGeneration.get() && completed.attempt.id == history.activeOffloadAttemptId &&
                            history.connectGeneration == generation && diagnostics.activeLinkSession === link
                        ) {
                            exitBackfilling("HISTORY_COMPLETE", completed.framesBehind)
                        }
                    }
                    livePersistence.afterHistoryCompletePosted?.invoke()
                } else if (history.sync.totals.stopSyncRequested) {
                    // Core signaled stopSync (repeated identical held copy brought nothing new):
                    // close cleanly after a brief quiet grace instead of burning 60 extra seconds idle.
                    handler.post {
                        if (history.backfilling && history.connectGeneration == generation &&
                            history.sync.totals.stopSyncRequested
                        ) {
                            handler.removeCallbacks(livePersistence.backfillTimeoutRunnable)
                            handler.postDelayed(livePersistence.backfillTimeoutRunnable, STOP_SYNC_CLOSE_DELAY_MS)
                        }
                    }
                }
            }
        } finally {
            if (ownsDrain) livePersistence.backfillDrain.release(lease)
        }
    }
}

internal fun WhoopClientAssembly.cancelPeekEndQuiet() {
    history.peekEndQuiet?.let(handler::removeCallbacks)
    history.peekEndQuiet = null
}

internal fun WhoopClientAssembly.armPeekEndQuiet() {
    val generation = history.offloadGeneration.get()
    val link = history.connectGeneration
    val quiet = object : Runnable {
        override fun run() {
            if (this !== history.peekEndQuiet || generation != history.offloadGeneration.get() ||
                link != history.connectGeneration || !history.backfilling) return
            val drain = livePersistence.lastBackfillDrainJob
            if (drain != null && !drain.isCompleted) {
                drain.invokeOnCompletion { handler.post(this) }
            } else if (history.sync.isRunning && history.sync.isRepeatingItsEnd) {
                history.sync.linkEnded()
                exitBackfilling("peek-repeat-limit")
            }
        }
    }
    history.peekEndQuiet = quiet
    handler.postDelayed(quiet, 5_000L)
}

internal fun WhoopClientAssembly.armBackfillTimeout() {
    cancelPeekEndQuiet()
    handler.removeCallbacks(livePersistence.backfillTimeoutRunnable)
    handler.postDelayed(livePersistence.backfillTimeoutRunnable, BACKFILL_IDLE_TIMEOUT_MS)
}

internal fun WhoopClientAssembly.onBackfillTimeout() {
    diagnostics.activeLinkSession?.recordGap()
    if (history.offloadFramesThisSession == 0) diagnostics.activeLinkSession?.recordHistoryRequestTimedOut()
    // 5/MG: a session that timed out with ZERO offload frames before GATT accepted opcode 22
    // means the history request never reached the strap. Retry once with a clean teardown; after
    // 2 attempts the 900s periodic timer owns it. Once opcode 22 was accepted at GATT, Kick A is
    // unresolved on the strap (late END/COMPLETE can still arrive) and MUST fence the link rather
    // than emitting an overlapping Kick B on the same link. (#78 / Wave-1 invariant)
    if (link.connectedFamily == DeviceFamily.WHOOP5 && history.offloadFramesThisSession == 0 &&
        !history.activeHistoryWriteAccepted && history.whoop5HistoryAttempts < 2 && historyLinkUp(projection._state.value)
    ) {
        history.whoop5HistoryAttempts++
        history.sync.timeoutFired()
        exitBackfilling("timeout")
        log("Backfill: no history frames arrived — retrying request (attempt ${history.whoop5HistoryAttempts + 1})")
        // Bounded mid-attempt retry (whoop5HistoryAttempts < 2): AUTO_CONTINUE so the 90s event floor
        // can't suppress it — it's continuing THIS connect's offload, not a fresh periodic kick.
        val retryGeneration = history.offloadGeneration.get()
        handler.postDelayed({
            if (retryGeneration == history.offloadGeneration.get()) requestSync(BackfillTrigger.AUTO_CONTINUE)
        }, WHOOP5_HISTORY_RETRY_DELAY_MS)
        return
    }
    history.sync.timeoutFired()
    exitBackfilling("timeout")
}

/**
 * Stop an offload that is part-way through, at the user's request.
 *
 * NOOP has been able to START a drain since day one (SEND_HISTORICAL_DATA) with no way to stop it:
 * a session ran to HISTORY_COMPLETE, the backfill timeout, or a dropped link.
 *
 * NOTHING IS LOST. The strap frees banked records when we ack a HISTORY_END, so acked records are
 * persisted and unacked ones stay in flash and re-offload next sync. A stop, not a trim.
 *
 * The local teardown does NOT depend on the strap honouring opcode 20 — [exitBackfilling] runs
 * either way, the same path the timeout and disconnect already use — so a firmware that ignores
 * the abort degrades to today's behaviour rather than wedging the UI in "Syncing". Deliberate: the
 * opcode is confirmed in use on WHOOP 4.0 by OpenStrap Edge, and is NOT hardware-confirmed here on
 * either family. Twin of Swift `BLEManager.abortBackfill()`.
 */
internal fun WhoopClientAssembly.sendBestEffortAbortHistorical(why: String) {
    // Fence attempt generation FIRST so no queued or in-flight ACK 23 can fire after abort.
    bumpOffloadGeneration()
    if (history.backfilling && link.gatt != null && capture.cmdCharacteristic != null) {
        runCatching {
            send(CommandNumber.ABORT_HISTORICAL_TRANSMITS, byteArrayOf(0), withResponse = true)
        }
        log("Abort sync ($why): ABORT_HISTORICAL_TRANSMITS (20) best-effort sent; unacked records stay on the strap")
    }
}

internal fun WhoopClientAssembly.abortBackfill() {
    if (dispatchGattCallback { abortBackfill() }) return
    if (!canAbortSync(history.backfilling)) {
        log("Abort sync ignored — no offload in flight")
        return
    }
    sendBestEffortAbortHistorical("user")
    history.sync.linkEnded()
    exitBackfilling("aborted by user")
}

/**
 * Cleanly closes an active backfill attempt and releases `projection.transferLease` BEFORE
 * requesting fenced link replacement when all 256 opcode-23 sequence slots on [linkGeneration]
 * are occupied or quarantined. Preserves prior `trimAdvanced` progress without calling `frameLost()`.
 */
internal fun WhoopClientAssembly.onAckSequenceSpaceExhausted(linkGeneration: Int): Boolean {
    if (history.connectGeneration != linkGeneration) return false
    history.linkHasUnsettledHistoryAttempt = true
    if (history.backfilling) {
        history.sync.linkEnded()
        exitBackfilling("ack-seq-exhausted")
    } else {
        projection.transferLease.endHistory()
        projection._state.update { it.copy(historyCaptureBlocked = true) }
    }
    val replaced = replaceFencedLink(null, null, BackfillTrigger.AUTO_CONTINUE)
    log(
        "Backfill: all 256 opcode-23 sequence slots exhausted on gen=$linkGeneration — " +
            "backfill closed & lease released; replaceFencedLink accepted=$replaced",
    )
    return replaced
}

internal fun WhoopClientAssembly.rememberHistoryObservation(settled: Boolean = false, discardedFrames: Int = 0) {
    if (!history.activeHistoryWriteAccepted || link.connectedFamily != DeviceFamily.WHOOP5) return
    val withheld = diagnostics.activeOffloadMode == com.noop.ble.offload.OffloadMode.ACK && history.sync.totals.hasShortEnd
    if (withheld || discardedFrames > 0 || diagnostics.activeOffloadMode == com.noop.ble.offload.OffloadMode.PEEK) {
        history.sampledHeads.remember(diagnostics.activeOffloadDeviceKey, diagnostics.activeOffloadRangeBefore,
            coverage = when {
                history.sync.totals.isStalled -> MgHistoryHead.Coverage.STORE_FAILURE
                discardedFrames > 0 -> MgHistoryHead.Coverage.DISCARDED_TAIL
                history.sync.totals.frames == 0 -> MgHistoryHead.Coverage.EMPTY
                settled -> MgHistoryHead.Coverage.SAMPLED
                else -> MgHistoryHead.Coverage.PARTIAL
            }, link = history.connectGeneration, withheldInAckMode = withheld)
    }
}

/** Tear down the backfill session. Port of `exitBackfilling`. Does NOT auto-start live HR. */
internal fun WhoopClientAssembly.exitBackfilling(reason: String) = exitBackfilling(reason, 0)

internal fun WhoopClientAssembly.exitBackfilling(reason: String, discardedFrames: Int) {
    if (!history.backfilling) return
    history.backfilling = false
    val totals = history.sync.totals
    val attemptHeld = totals.heldBecause != null || totals.firstHeldBecause != null || totals.isStalled
    val settledPeekRepeatLimit = reason == "peek-repeat-limit" && !totals.isStalled
    val settledHealthyWhoop4Timeout = reason == "timeout" &&
        link.connectedFamily == DeviceFamily.WHOOP4 &&
        history.sync.endRepeats == 0 &&
        !projection._state.value.writeStalled &&
        !attemptHeld
    if (reason == "HISTORY_COMPLETE" || settledPeekRepeatLimit || settledHealthyWhoop4Timeout) {
        if (history.activeHistoryWriteAccepted && !history.linkHasUnsettledHistoryAttempt &&
            history.unconfirmedHistoryAttemptTokens.singleOrNull() == history.activeOffloadAttemptId) {
            history.unconfirmedHistoryAttemptTokens.removeFirst()
        }
    } else if (history.activeHistoryWriteAccepted) {
        history.linkHasUnsettledHistoryAttempt = true
    }
    rememberHistoryObservation(settled = reason == "HISTORY_COMPLETE" || reason == "peek-repeat-limit", discardedFrames = discardedFrames)
    projection._state.update { it.copy(historyCaptureBlocked = history.linkHasUnsettledHistoryAttempt) }
    projection.transferLease.endHistory()
    capture.imuSession.unasked.syncOver(complete = reason == "HISTORY_COMPLETE", device = capture.imuSession.deviceKey)
    bumpOffloadGeneration()
    refreshConnectionPriority()   // #477: offload done — drop back to idle priority. No-op unless enabled.
    // #533: offload done — hand the PHY back to 1M too, so the 2M preference is BOUNDED to the burst
    // exactly like the priority escalation above. A PHY PERSISTS once negotiated, so without this a link
    // that went 2M for the sync stayed 2M for the WHOLE connection — including the overnight window —
    // which is not what the toggle's copy promises ("while your strap hands over its stored history"),
    // and left 2M's range trade-off in force long after the transfer it was for.
    // Guarded here rather than inside releasePreferredPhy: that method cannot check the flag, because
    // setFastLinkPhy's on→off edge calls it AFTER the flag is already false. So the default path still
    // issues ZERO BLE ops.
    if (shouldRelease2mPhyOnOffloadExit(deviceCommands.fastLinkPhyEnabled, link.negotiatedTxPhy, link.negotiatedRxPhy)) {
        releasePreferredPhy()
    }
    // #1007: what the burst actually achieved. Emitted unconditionally (one line per offload, not per
    // frame) so an ordinary exported strap log carries it — behind the test-mode gate it would need a
    // reporter to find Test Centre first, which is the friction that left #477/#533 unvalidated.
    val offloadElapsedMs =
        if (history.backfillStartedAtMs > 0L) diagnostics.diagnosticElapsedClock() - history.backfillStartedAtMs else -1L
    log("Backfill: ${offloadThroughputLine(history.offloadFramesThisSession, offloadElapsedMs)} ($reason)")
    // Fork (DX23876): commit what this link queued, so the core has banked it before anything reads the
    // store. Plan D-5 also logged the core's tally beside the Kotlin counters here, as evidence for the
    // switch to the core. That comparison was removed on 2026-11-15 (CORE-ONLY-PLAN): there is one store
    // now and the core is its only writer, so the Kotlin counters are what a batch OFFERED and the core's
    // tally is what was new in the store. Printing them side by side as two "banked" numbers made every
    // second the live stream had already stored read as history the core had lost (a tester's log on
    // 2026-11-14 showed hr=27 against hr=1976, with gravity, which the live stream never writes, equal on
    // both sides). The core's own accounting is still there for the on-device replay test (CoreAnalysis.tally).
    if (!isSampleMode) com.noop.core.StrapNativeSession.flush()
    tellPagesOfNewHistory(isOver = true)
    // #174: a backfill just ended. Start (or extend) the deep-packet cooldown from this instant so
    // any type-0x2F records the strap flushes in the seconds after the session aren't miscounted as
    // the live R22 stream — they're the offload's tail.
    history.lastOffloadFrameAtMs = diagnostics.diagnosticElapsedClock()
    // Record an honest sync outcome so a cloud-free user can tell sync is working (or stuck):
    // HISTORY_COMPLETE stamps lastSyncAt + clears any error; an idle-watchdog timeout surfaces a
    // non-silent error. A plain disconnect mid-sync leaves both as-is (not a failure — the next
    // connect re-offloads). The freshly-published count is preserved as the progress read. (PR #85)
    val nowSec = System.currentTimeMillis() / 1000L
    // #77 / #214 family: a sync that COMPLETED but banked NO sensor records ⇒ the strap isn't
    // saving to flash (its RTC lost sync). Surface the actionable fix instead of a silent "synced".
    // The signal had ONE shape — console-only across ≥3 chunks — so a NEAR-EMPTY completion
    // (metadata-only ENDs, zero rows persisted, FEWER than 3 console frames) slipped through to the
    // silent branch (#214). Broaden it: a HISTORY_COMPLETE that decoded nothing AND persisted ZERO
    // sensor rows is ALSO "banked nothing", regardless of console-frame count. The #126 guard is
    // unchanged — the banner still only fires once SUSTAINED — so a genuinely caught-up strap that
    // banked rows on an earlier cycle won't trip it.
    // #1146: snapshot THIS completed session's persisted-row verdict ONCE (frontier advanced iff a new
    // sensor row landed), from the same read `classifyCompletedOffload` sees. The auto-continue decision
    // below gates on this snapshot — never a fresh read that a
    // re-kicked session / trailing frames could have mutated across the main-looper↔BLE-thread boundary.
    val rowsThisSession = totals.rows
    val persistedSensorRows = rowsThisSession > 0
    val consoleChunks = history.consoleChunksThisSession.get()
    val (bankedSensorRecords, bankedNothingRaw) = classifyCompletedOffload(
        decodedChunks = history.decodedChunksThisSession,
        consoleChunks = consoleChunks,
        rowsPersisted = rowsThisSession,
    )
    // #42: the empty tail of an auto-continue burst (consecutiveAutoContinues > 0) isn't a "banked
    // nothing" sync — an EARLIER session in the same burst handed over real rows and this pass just
    // confirms we're caught up. Don't surface the "charge to 100%" framing, and don't count it toward
    // the sustained-empty streak (the productive session already cleared it).
    val productiveBurstTail = diagnostics.consecutiveAutoContinues > 0
    // An empty offload from a strap whose last wrist event was WRIST_OFF is not a clock or charge state. Read from
    // the sync's snapshot, the one the core's no-cursor line used, so the line and the banner cannot disagree. It is
    // excused only from raising the banner: one the streak already holds keeps its branch. Mirrors Swift.
    val strapOffWrist = totals.strapOffWrist
    // #126: only escalate to the clock-lost banner once emptiness is SUSTAINED. A banking cycle (any
    // decoded records / rows persisted) clears the streak, so a single transient empty cycle on a
    // healthy strap stays silent. Track on every completed sync so banking cycles reset it.
    // A sync that held something back does not say that the strap has nothing. The iPhone goes by the same.
    val isWhole = !totals.holdsBack
    val sustainedEmpty = if (reason == "HISTORY_COMPLETE" && !productiveBurstTail && isWhole)
        historyController.recordCompletedSync(
            bankedSensorRecords = bankedSensorRecords,
            consoleOnly = bankedNothingRaw,
            strapOffWrist = strapOffWrist,
        ) else false
    val bankedNothing = reason == "HISTORY_COMPLETE" && bankedNothingRaw && !productiveBurstTail && isWhole &&
        (!strapOffWrist || sustainedEmpty)
    if (reason == "HISTORY_COMPLETE" && bankedNothingRaw && strapOffWrist && !productiveBurstTail) {
        log("Backfill: completed with no sensor history while the strap's last wrist event was WRIST_OFF; " +
            "not counted as an empty sync (consecutive empty syncs stay ${historyController.consecutiveEmptySyncs}).")
    }
    // What the core says about a strap that hands over nothing: three texts, by how old its newest record is and whether it has a place in
    // its memory to go on from. The newest record is asked about for a 4.0 alone, on both phones.
    val aboutNothing = if (bankedNothing) com.noop.core.CoreBle.aboutNothing(
        nowSec = nowSec,
        newestSec = diagnostics.strapNewestTs.takeIf { link.connectedFamily == DeviceFamily.WHOOP4 },
        noFlashCursor = totals.noFlashCursor,
    ) else null
    if (bankedNothing) {
        val detail = if (consoleChunks >= 3)
            "console-only across $consoleChunks chunks"
        else "metadata-only, 0 sensor rows persisted"
        log(
            "Backfill: completed but the strap banked no sensor history ($detail); " +
                "consecutive empty syncs = ${historyController.consecutiveEmptySyncs}.",
        )
        aboutNothing?.line?.let(::log)
    }
    // #battery: maintain the empty-offload backoff counter (see [consecutiveEmptyOffloads]). A 0-row
    // session — clean HISTORY_COMPLETE-empty OR an idle-timeout STALL — means there was nothing new to
    // fetch, so let BackfillPolicy stretch the next PERIODIC/STRAP poll instead of re-spinning the radio
    // in 15 min. Any banked rows reset it; a productive auto-continue tail (an earlier session in the
    // burst already banked) neither counts nor resets.
    diagnostics.consecutiveEmptyOffloads = when {
        reason == "sampled-head" -> diagnostics.consecutiveEmptyOffloads
        attemptHeld -> diagnostics.consecutiveEmptyOffloads
        totals.rows > 0 -> 0
        productiveBurstTail -> diagnostics.consecutiveEmptyOffloads
        else -> diagnostics.consecutiveEmptyOffloads + 1
    }
    // #324/#928: a strap whose newest banked record is dated in the FUTURE (RTC relatched ahead) is
    // future-dated regardless of HOW this offload ended — a deep future-dated backlog TIMES OUT as
    // readily as it completes (the reporter's #324 session ended on timeout, not HISTORY_COMPLETE).
    // Compute the banner once so BOTH outcomes name the real cause instead of "strap went quiet".
    val attemptMode = diagnostics.activeOffloadMode
    val isAckMode = attemptMode == com.noop.ble.offload.OffloadMode.ACK
    val endedAtMs = diagnostics.diagnosticWallClock()
    val elapsedNow = diagnostics.diagnosticElapsedClock()
    val (timeoutEnd, timeoutMsSinceEnd) = history.sync.classifyIdleTimeout(elapsedNow)
    val offloadEnd = when (reason) {
        "HISTORY_COMPLETE" ->
            if (totals.isStalled) com.noop.ble.offload.OffloadEnd.STORE_FAILURE
            else com.noop.ble.offload.OffloadEnd.HISTORY_COMPLETE
        "peek-repeat-limit" -> com.noop.ble.offload.OffloadEnd.PEEK_REPEAT_LIMIT
        "sampled-head" -> com.noop.ble.offload.OffloadEnd.HEAD_DEFERRED
        "timeout" -> timeoutEnd
        "link_lost" -> com.noop.ble.offload.OffloadEnd.LINK_LOST
        else -> com.noop.ble.offload.OffloadEnd.ABORTED
    }
    val msSinceLastEnd = if (reason == "timeout") timeoutMsSinceEnd else history.sync.msSinceLastEnd(elapsedNow)

    val futureRecordsBanner = futureDatedRecordsBanner(diagnostics.strapNewestTs, nowSec)
    if (futureRecordsBanner != null) {
        val aheadH = ((diagnostics.strapNewestTs ?: 0L) - nowSec) / 3600
        log("Backfill: the strap's newest banked record is ${aheadH}h AHEAD of the wall clock (#324/#928); the page says so, and nothing is imported from this range.")
    }
    // W3.3: stamp lastSyncAt ONLY on mode == ACK && end == history_complete; stamp lastPeekAt on peek sessions.
    val stampSyncComplete = isAckMode && offloadEnd == com.noop.ble.offload.OffloadEnd.HISTORY_COMPLETE &&
        historyAckAllowedForAttempt() && totals.told == totals.blocks && !totals.holdsBack
    val isWhoop5 = link.connectedFamily == DeviceFamily.WHOOP5
    // A START, an event or a line of text is no history (strap-51).
    val bankedThisOffload = history.recordFramesThisSession > 0 || totals.rows > 0
    val stampPeek = !isAckMode && (
        offloadEnd == com.noop.ble.offload.OffloadEnd.HISTORY_COMPLETE ||
            offloadEnd == com.noop.ble.offload.OffloadEnd.PEEK_REPEAT_LIMIT ||
            // A strap that sent nothing was not read.
            (bankedThisOffload && offloadEnd == com.noop.ble.offload.OffloadEnd.STRAP_ENDED) ||
            (bankedThisOffload && offloadEnd == com.noop.ble.offload.OffloadEnd.APP_TIMEOUT) ||
            (offloadEnd == com.noop.ble.offload.OffloadEnd.STORE_FAILURE && history.decodedChunksThisSession > 0)
        )
    val isStamped = when {
        stampSyncComplete -> NoopPrefs.setLastSyncAtFor(context, link.lastDeviceAddress, nowSec)
        stampPeek -> NoopPrefs.setLastPeekAtFor(context, link.lastDeviceAddress, nowSec)
        else -> true
    }
    if (!isStamped) log("Backfill: the phone could not write when this strap was read; after a restart the pages show the time before it")
    runCatching {
        val p = NoopPrefs.of(context).edit()
        val okKey = writeHealthPrefKey(link.lastDeviceAddress, "lastWriteOkAt")
        val stalledKey = writeHealthPrefKey(link.lastDeviceAddress, "lastWriteStalledAt")
        if (totals.rows > 0 && okKey != null) p.putLong(okKey, nowSec)
        if (totals.isStalled && stalledKey != null) p.putLong(stalledKey, nowSec)
        p.apply()
    }
    val subscriptionsComplete = linkController.countsTowardEmptyStreak(
        confirmedNotifyChars = commands.confirmedNotifyChars.size,
        totalNotifyChars = WHOOP5_NOTIFY_CHARS.size,
    )
    if (reason == "timeout" && isWhoop5 && !bankedThisOffload && !subscriptionsComplete) {
        log(linkController.emptyOffloadNotChargedLine(
            confirmedNotifyChars = commands.confirmedNotifyChars.size,
            totalNotifyChars = WHOOP5_NOTIFY_CHARS.size,
        ))
    } else if (reason == "timeout" && isWhoop5) {
        val crossed = historyController.recordWhoop5Offload(bankedRecords = bankedThisOffload)
        if (crossed) {
            log("Backfill: the WHOOP 5/MG sent no history ${historyController.whoop5ConsecutiveEmpty} times in a row; the page says so, and the syncs come less often.")
        }
    } else if (reason == "HISTORY_COMPLETE" && isWhoop5 && bankedSensorRecords) {
        historyController.resetWhoop5EmptyOffload()
    }
    val sessionChunksVisible = if (isAckMode) history.ackedChunksThisSession else history.decodedChunksThisSession
    projection._state.update { when (reason) {
        "HISTORY_COMPLETE" -> it.copy(
            backfilling = false,
            syncChunksThisSession = sessionChunksVisible,
            decodedChunksThisSession = history.decodedChunksThisSession,
            lastSyncAt = if (stampSyncComplete) nowSec else it.lastSyncAt,
            lastPeekAt = if (stampPeek) nowSec else it.lastPeekAt,
            lastSyncError = when {
                totals.cannotStore -> SYNC_NOT_STORED
                attemptHeld -> futureRecordsBanner ?: SYNC_NOT_WHOLE
                bankedNothing && sustainedEmpty -> aboutNothing?.text
                bankedNothing -> null
                else -> futureRecordsBanner ?: SYNC_NOT_WHOLE.takeUnless { isWhole }
            },
            sustainedEmptyOffload = sustainedEmpty,
        )
        "timeout", "peek-repeat-limit" -> it.copy(
            backfilling = false,
            syncChunksThisSession = sessionChunksVisible,
            decodedChunksThisSession = history.decodedChunksThisSession,
            lastPeekAt = if (stampPeek) nowSec else it.lastPeekAt,
            lastSyncError = when {
                totals.cannotStore -> SYNC_NOT_STORED
                attemptHeld -> futureRecordsBanner ?: SYNC_NOT_WHOLE
                isWhoop5 -> whoop5NoHistoryLine(
                    reason == "timeout" && !bankedThisOffload && historyController.whoop5HistoryEmpty)
                else -> timeoutSyncError(
                    futureRecordsBanner,
                    offloadBankedAnything(
                        chunks = sessionChunksVisible,
                        rows = rowsThisSession,
                        deepPackets = it.deepPacketsThisSession,
                    ),
                )
            },
        )
        else -> it.copy(
            backfilling = false,
            syncChunksThisSession = sessionChunksVisible,
            decodedChunksThisSession = history.decodedChunksThisSession,
            lastSyncError = if (totals.cannotStore) SYNC_NOT_STORED else it.lastSyncError,
        )
    } }
    cancelPeekEndQuiet()
    handler.removeCallbacks(livePersistence.backfillTimeoutRunnable)
    livePersistence.backfillDrain.reset()
    closeWhoop5BackfillCapture(flushSummary = true)
    log("Backfill: session ended — reason=$reason" + sessionEndedOutcome(reason, persistedSensorRows) +
        " trigger=${history.historyTrigger} attempt=${history.activeOffloadAttemptId} records=${totals.records} rows=${totals.rows}" +
        " blocks=${totals.blocks} told=${totals.told} rawCopy=${totals.framesInRawCopy} repeats=${history.sync.endRepeats}" +
        " behindLastEnd=$discardedFrames heldBecause=${totals.heldBecause} firstHeldBecause=${totals.firstHeldBecause}")
    refreshPersistedSyncHold()

    // W3.3: compute auto-continue trigger BEFORE post-attempt range probe so any follow-up pass
    // runs cleanly AFTER range_after settles (avoiding overlapping GET_DATA_RANGE wire replies).
    // Use THIS attempt's actual submissions (`totals.told` / `totals.lastToldTrim`) so a prior
    // link's retained `sync.lastToldTrim` can never masquerade as progress after disconnect resets
    // `diagnostics.lastSessionEndTrim`.
    val currentTrim = totals.lastToldTrim
    val trimAdvanced = totals.told > 0 && currentTrim != null && currentTrim != diagnostics.lastSessionEndTrim
    if (currentTrim != null) diagnostics.lastSessionEndTrim = currentTrim
    val range = diagnostics.activeOffloadRangeBefore
    val selection = history.historySelection
    val partial = if (selection != null && selection === StrapNativeSession.activeSelection && range != null && whoop5Variant().isMG && history.activeHistoryWriteAccepted &&
        history.historySampleOwner == deviceId && totals.frames > 0 && !totals.isStalled &&
        (!isAckMode || totals.hasShortEnd) && offloadEnd.allowsPartialRetry
        && livePersistence.lastBackfillDrainJob?.isCompleted != false
    ) PartialRetry(deviceId, selection, history.connectGeneration, range) else null
    val triggerAutoContinue: (RangeSnapshot?) -> Unit = { after ->
        if (partial != null && partial.selection === StrapNativeSession.activeSelection && deviceId == partial.owner && history.connectGeneration == partial.generation &&
            history.linkHasUnsettledHistoryAttempt && projection._state.value.encryptedBond && !history.capturePriority.reserved.value &&
            projection.transferLease.owner == null && !isFutureDatedNewest(diagnostics.strapNewestTs, System.currentTimeMillis() / 1000) &&
            (after == null || history.sampledHeads.matchesPendingHead(partial.range, after)) &&
            history.sampledHeads.claimPartialRetry(diagnostics.activeOffloadDeviceKey, partial.range)) {
            replaceFencedLink(null, partial)
        }
        if (isAckMode && historyAckAllowedForAttempt() && (reason == "timeout" || reason == "HISTORY_COMPLETE")) {
            maybeAutoContinueBackfill(
                trimAdvanced = trimAdvanced,
                persistedSensorRows = persistedSensorRows,
                historyComplete = reason == "HISTORY_COMPLETE",
                attemptHeld = attemptHeld,
            )
        }
    }

    // W3.3: finalize offload ledger row — issue ONE bounded (2 s) read-only GET_DATA_RANGE (34)
    // for range_after if link is still usable, the attempt moved records/acks, and was not aborted/link-lost.
    val finishedAttemptId = history.activeOffloadAttemptId
    history.activeOffloadAttemptId = 0L
    val finishedRangeBefore = diagnostics.activeOffloadRangeBefore
    diagnostics.activeOffloadRangeBefore = null
    diagnostics.offloadRangeBeforeSeq = null
    diagnostics.offloadRangeBeforeGeneration = null
    var deferredAutoContinue = false
    if (finishedAttemptId > 0L) {
        val connPrioLabel = if (link.connectionPriorityEnabled) "HIGH" else "BALANCED"
        val phyLabel = offloadPhyLabel(link.negotiatedTxPhy, link.negotiatedRxPhy, deviceCommands.fastLinkPhyEnabled)
        val recordsDecoded = totals.records
        val acksSent = history.ackedChunksThisSession
        val canQueryPostRange = projection._state.value.connected &&
            link.gatt != null &&
            capture.cmdCharacteristic != null &&
            !link.intentionalDisconnect &&
            (recordsDecoded > 0 || acksSent > 0) &&
            offloadEnd != com.noop.ble.offload.OffloadEnd.HEAD_DEFERRED &&
            offloadEnd != com.noop.ble.offload.OffloadEnd.ABORTED &&
            offloadEnd != com.noop.ble.offload.OffloadEnd.LINK_LOST
        if (canQueryPostRange) {
            deferredAutoContinue = true
            lateinit var pending: PendingPostAttemptRange
            val timeoutTask = Runnable {
                completePendingPostAttemptRange(rangeAfter = null, expected = pending)
            }
            pending = PendingPostAttemptRange(
                attemptId = finishedAttemptId,
                deviceKey = diagnostics.activeOffloadDeviceKey,
                firmware = diagnostics.activeOffloadFirmware ?: projection._state.value.strapFirmware,
                mode = attemptMode,
                end = offloadEnd,
                startedAtMs = diagnostics.activeOffloadStartedAtMs,
                endedAtMs = endedAtMs,
                rangeBefore = finishedRangeBefore,
                recordsDecoded = totals.records,
                frames = maxOf(history.offloadFramesThisSession, totals.frames),
                bytes = totals.bytes,
                chunks = totals.blocks,
                endRepeats = history.sync.endRepeats,
                msSinceLastEnd = msSinceLastEnd,
                acksSent = history.ackedChunksThisSession,
                liveHrSeen = diagnostics.liveHrSeenThisLink,
                connPriority = connPrioLabel,
                phy = phyLabel,
                timeoutRunnable = timeoutTask,
                onComplete = triggerAutoContinue,
            )
            diagnostics.pendingPostAttemptRange = pending
            handler.postDelayed(timeoutTask, POST_ATTEMPT_DATA_RANGE_TIMEOUT_MS)
            runCatching {
                sendCommand(CommandNumber.GET_DATA_RANGE, byteArrayOf(), withResponse = true) { pending.originSeq = it }
            }
        } else {
            finalizeOffloadAttempt(
                attemptId = finishedAttemptId,
                deviceKey = diagnostics.activeOffloadDeviceKey,
                firmware = diagnostics.activeOffloadFirmware ?: projection._state.value.strapFirmware,
                mode = attemptMode,
                end = offloadEnd,
                startedAtMs = diagnostics.activeOffloadStartedAtMs,
                endedAtMs = endedAtMs,
                rangeBefore = finishedRangeBefore,
                rangeAfter = null,
                recordsDecoded = totals.records,
                frames = maxOf(history.offloadFramesThisSession, totals.frames),
                bytes = totals.bytes,
                chunks = totals.blocks,
                endRepeats = history.sync.endRepeats,
                msSinceLastEnd = msSinceLastEnd,
                acksSent = history.ackedChunksThisSession,
                liveHrSeen = diagnostics.liveHrSeenThisLink,
                connPriority = connPrioLabel,
                phy = phyLabel,
            )
        }
    }
    // Downstream export also treats a WHOOP 4 idle timeout with persisted rows as successful: that
    // firmware routinely finishes productive offloads without emitting HISTORY_COMPLETE.
    // Held or stalled attempts are excluded so an incomplete/held transfer never fires the success hook.
    if (isAckMode && historyAckAllowedForAttempt() &&
        shouldNotifySuccessfulOffload(reason, persistedSensorRows, attemptHeld = attemptHeld)
    ) {
        runCatching { successfulOffloadSink() }
    }
    // Existing inactivity/stress/nap hooks retain their stricter HISTORY_COMPLETE semantics.
    if (reason == "HISTORY_COMPLETE") {
        maybeBuzzInactivity()
        // L3 stress check-in (v5): same read-only hook — fire the StressOnsetDetector over the live
        // R-R buffer. Self-gates on the BiofeedbackPrefs master/auto toggles (inert when off).
        maybeNudgeStress()
        // On-device short-nap detection (PR #569 reimpl): same read-only hook — judge the freshly
        // offloaded daytime window and queue a confident nap for review. Self-gates on NapPrefs (OFF
        // by default); never auto-writes a sleep session.
        maybeDetectNaps()
    }
    // The core's lines about the whole sync say what was new. #990: the Connection readout shows the all-time number beside them.
    if (totals.rows > 0) decoder.testCentre.noteDrainedRows(totals.rows)

    // Connection test mode: the offload OUTCOME the readout's lastOffloadResult id binds. Gated
    // zero-cost (the CONNECTION bool is read before any string is built). Diagnostic only - it reads
    // the same per-session tallies the summary above does. A timeout/idle-cap exit is a STALL; a
    // HISTORY_COMPLETE with rows is a clean complete; with none it is an empty cycle. Twin of macOS.
    if (decoder.testCentre.active(com.noop.testcentre.TestDomain.CONNECTION)) {
        val rows = totals.rows
        val result = when {
            // #1466: an idle timeout that banked rows is a productive end, not a stall. Only rows=0 is
            // a genuine stall; calling both "stalled" made a healthy night read as a failure.
            reason == "timeout" && rows > 0 -> "idle-timeout after rows=$rows"
            reason == "timeout" -> "stalled (idle timeout, rows=0)"
            reason == "HISTORY_COMPLETE" && rows > 0 -> "complete rows=$rows nights=${totals.nights}"
            reason == "HISTORY_COMPLETE" -> "empty (console only, no sensor records)"
            else -> "$reason rows=$rows"
        }
        log("offload result=$result", com.noop.testcentre.TestDomain.CONNECTION)
    }

    // #547 RE-POLLUTION: this session's ingest gate dropped bad-clock records, so the strap has a
    // wandering clock and may have banked similar garbage on an OLDER build whose gate was weaker. Arm a
    // heal re-run so the next analyze tick purges any such pollution — not gated behind the one-shot done
    // flag. Pure prefs set (no engine handle here); AppViewModel honours it on the next analyze tick.
    if (totals.impossible > 0) {
        NoopPrefs.setTsHealPending(context, true)
    }

    if (!deferredAutoContinue) {
        triggerAutoContinue(null)
    }
    // Somebody asked for a score meanwhile, such as after an edit. A sync with new records asks by itself.
    if (CoreRuntime.takeScoringPutOff()) schedulePostBackfillAnalysis()
}

internal fun WhoopClientAssembly.completePendingPostAttemptRange(
    rangeAfter: com.noop.ble.offload.RangeSnapshot?,
    allowAutoContinue: Boolean = true,
    expected: PendingPostAttemptRange? = null,
) {
    val cur = diagnostics.pendingPostAttemptRange ?: return
    if (expected != null && cur !== expected) return
    if (cur.completed) return
    cur.completed = true
    diagnostics.pendingPostAttemptRange = null
    val pending = cur
    handler.removeCallbacks(pending.timeoutRunnable)
    finalizeOffloadAttempt(
        attemptId = pending.attemptId,
        deviceKey = pending.deviceKey,
        firmware = pending.firmware,
        mode = pending.mode,
        end = pending.end,
        startedAtMs = pending.startedAtMs,
        endedAtMs = pending.endedAtMs,
        rangeBefore = pending.rangeBefore,
        rangeAfter = rangeAfter,
        recordsDecoded = pending.recordsDecoded,
        frames = pending.frames,
        bytes = pending.bytes,
        chunks = pending.chunks,
        endRepeats = pending.endRepeats,
        msSinceLastEnd = pending.msSinceLastEnd,
        acksSent = pending.acksSent,
        liveHrSeen = pending.liveHrSeen,
        connPriority = pending.connPriority,
        phy = pending.phy,
    )
    if (allowAutoContinue && !link.intentionalDisconnect && projection._state.value.connected && !history.backfilling) {
        pending.onComplete?.invoke(rangeAfter)
    }
}

internal fun WhoopClientAssembly.finalizeOffloadAttempt(
    attemptId: Long,
    deviceKey: String,
    firmware: String?,
    mode: com.noop.ble.offload.OffloadMode,
    end: com.noop.ble.offload.OffloadEnd,
    startedAtMs: Long,
    endedAtMs: Long,
    rangeBefore: com.noop.ble.offload.RangeSnapshot?,
    rangeAfter: com.noop.ble.offload.RangeSnapshot?,
    recordsDecoded: Int,
    frames: Int,
    bytes: Int,
    chunks: Int,
    endRepeats: Int,
    msSinceLastEnd: Long?,
    acksSent: Int,
    liveHrSeen: Boolean,
    connPriority: String?,
    phy: String?,
) {
    val summary = com.noop.ble.offload.OffloadSummary.format(
        mode = mode,
        recordsDecoded = recordsDecoded,
        acksSent = acksSent,
        rangeBefore = rangeBefore,
        rangeAfter = rangeAfter,
    )
    val elapsedMs = (endedAtMs - startedAtMs).coerceAtLeast(0L)
    val rate = if (elapsedMs > 0L) recordsDecoded * 1000.0 / elapsedMs else null
    val ledger = history.historyOffloadLedger
    // RC-H6 T3-2: run all offload-ledger finalization reads/writes + passive raw-outbox checkpoint
    // in strict FIFO order on the ledger's single-thread IO executor (zero SQLite on goose-ble-gatt).
    // What fails here is not hidden: the ledger tries the whole block again, and until then it does not let a page read it. A
    // second run changes nothing that the first one wrote.
    fun finish() {
        val last = ledger.recentAttempts(limit = 5, deviceKey = deviceKey)
        // Saved already, and with it the verdict that this sync counted for.
        if (last.any { it.id == attemptId && it.end != null }) return
        val previous = last.firstOrNull { it.id != attemptId && it.end != null }
        // If `previous` captured a valid `rangeAfter` AFTER its own ACKs settled, Goose sent 0 ACKs
        // between `previous.rangeAfter` and `this.rangeBefore`. Only when falling back to
        // `previous.rangeBefore` did `previous.acksSent` occur after the baseline snapshot.
        val prevHasValidAfter = previous?.rangeAfter?.isValidStructuredRing() == true
        val acksSinceBaseline = if (prevHasValidAfter) 0 else (previous?.acksSent ?: 0)
        val externalDelta = com.noop.ble.offload.ExternalTrimDetector.detectDeltaPages(
            previousRangeAfter = previous?.rangeAfter,
            previousRangeBefore = previous?.rangeBefore,
            currentRangeBefore = rangeBefore,
            acksSentSincePrevious = acksSinceBaseline,
        )
        ledger.finishAttempt(
            attemptId,
            com.noop.ble.offload.OffloadAttemptFinish(
                endedAtMs = endedAtMs,
                end = end,
                rangeAfter = rangeAfter,
                recordsDecoded = recordsDecoded,
                frames = frames,
                bytes = bytes,
                chunks = chunks,
                endRepeats = endRepeats,
                msSinceLastEnd = msSinceLastEnd,
                acksSent = acksSent,
                recordsPerSec = rate,
                connPriority = connPriority,
                phy = phy,
                externalTrimDeltaPages = externalDelta,
                summary = summary,
            ),
        )
        runCatching { history.rawOutbox.checkpointPassive() }
        val prevLatch = ledger.historyServedLatch(deviceKey)
        val nextLatch = com.noop.ble.offload.HistoryServedLatch.evaluate(
            previous = prevLatch,
            deviceKey = deviceKey,
            firmware = firmware ?: "unknown",
            attemptEndedAtMs = endedAtMs,
            end = end,
            recordsDecoded = recordsDecoded,
            backlogPagesBefore = rangeBefore?.takeIf { it.isValidStructuredRing() }?.backlogPages,
            liveHrSeen = liveHrSeen,
            rangeBeforeStructured = rangeBefore?.isValidStructuredRing() == true,
        )
        ledger.upsertHistoryServedLatch(nextLatch)
    }
    runCatching {
        ledger.enqueueOrdered {
            // The pages read again also when the disk refused it: they say then that it is not known, and not that the sync still runs.
            try { finish() } finally { history._historyOffloadRevision.update { it + 1L } }
        }
    }
        .onFailure { log("Backfill: the record of this sync was not written: ${it.javaClass.simpleName}") }
    log("Backfill: $summary")
}

/**
 * #364 / #25: evaluate (and, if warranted, fire) an immediate back-to-back backfill after a 60s
 * idle-cap exit OR a HISTORY_COMPLETE. The "more backlog remains" test needs our persisted data
 * frontier (max HR ts) from the repository, so it reads on [ioScope] then re-kicks back on the main
 * looper via [requestSync] (the SAME gated path the auto-kick + periodic timer use — it re-checks
 * connected/bonded/not-backfilling, so this can't double-start). On the else (caught-up, under-cap)
 * path it instead clears [consecutiveAutoContinues] (#25). The decision is the pure [shouldAutoContinue]
 * so it stays unit-testable.
 * [trimAdvanced] is the spin-detector signal computed in [exitBackfilling] (passed in because that
 * method has already advanced [lastSessionEndTrim] past the comparison point). The re-kick uses
 * [BackfillTrigger.AUTO_CONTINUE], one of the un-floored triggers in [BackfillPolicy.shouldRun], so the
 * 15-min periodic floor can't suppress an in-progress backlog drain. Mirrors Swift `maybeAutoContinueBackfill`.
 */
internal fun WhoopClientAssembly.maybeAutoContinueBackfill(trimAdvanced: Boolean, persistedSensorRows: Boolean) =
    maybeAutoContinueBackfill(trimAdvanced, persistedSensorRows, historyComplete = false)

internal fun WhoopClientAssembly.maybeAutoContinueBackfill(
    trimAdvanced: Boolean,
    persistedSensorRows: Boolean,
    historyComplete: Boolean,
    attemptHeld: Boolean = false,
) {
    val s = projection._state.value
    if (!historyLinkUp(s)) return
    val newest = diagnostics.strapNewestTs
    val count = diagnostics.consecutiveAutoContinues
    val attemptGeneration = history.offloadGeneration.get()
    val owner = history.historySampleOwner ?: deviceId.takeUnless { history.linkHasUnsettledHistoryAttempt } ?: return
    val selection = history.historySelection ?: StrapNativeSession.activeSelection.takeUnless { history.linkHasUnsettledHistoryAttempt } ?: return
    val link = history.connectGeneration
    fun current() = deviceId == owner && StrapNativeSession.activeSelection === selection &&
        history.connectGeneration == link && attemptGeneration == history.offloadGeneration.get()
    ioScope.launch {
        val frontier = runCatching { repository.latestHrSampleTs(owner) }.getOrNull()
        val wallNow = System.currentTimeMillis() / 1000L   // #928: real wall clock, at decision time
        // #1164: publish whether the strap has banked records newer than our local frontier, so the
        // Today Rest card can show "Pending sync" instead of a provisional number. Same behind check
        // the auto-continue predicate uses (5-min gap). Caught-up (or unknown) → false.
        // #1164 + #928/#1012 + #1144: the bare gap is not enough. Both traps that
        // `shouldAutoContinue` guards against latch this flag TRUE forever, which would pin
        // Rest to "Pending sync" and never show a score — strictly worse than the
        // provisional number this exists to hide.
        //  - a strap whose clock is set in the FUTURE reads ahead of ANY frontier, so the
        //    gap never closes (there is a user-facing banner for exactly that state);
        //  - a PHANTOM gap (a timestamp the strap will not actually offload, a console-only
        //    tail, a dup re-offload) advertises newer data while banking no new rows, so the
        //    frontier cannot advance and the gap stays open. `persistedSensorRows` is the
        //    same evidence #1144 added to the auto-continue predicate for this exact latch;
        //    a caught-up strap is already false via the gap, so gating on it only bites the
        //    phantom case.
        val pending = postOffloadPendingSync(
            newestUnix = newest,
            frontierUnix = frontier,
            wallNowUnix = wallNow,
            persistedSensorRows = persistedSensorRows,
            attemptHeld = attemptHeld,
            thresholdSec = AUTO_CONTINUE_BEHIND_GAP_SECONDS,
        )
        withContext(bleDispatcher) {
            if (!current()) return@withContext
            if (projection._state.value.historyPendingSync != pending) {
                // #2012: say WHY, on the flip only (see the connect site).
                log(
                    PendingSyncDiagnostic.line(
                        pending = pending,
                        site = PendingSyncDiagnostic.SITE_POST_OFFLOAD,
                        newestUnix = newest,
                        frontierUnix = frontier,
                        // Only meaningful with a newest to test; the formatter ignores it without one.
                        futureDated = newest != null && isFutureDatedNewest(newest, wallNow),
                        persistedRows = persistedSensorRows,
                        thresholdSec = AUTO_CONTINUE_BEHIND_GAP_SECONDS,
                        attemptHeld = attemptHeld,
                    ),
                )
                projection._state.value = projection._state.value.copy(historyPendingSync = pending)
            }
        }
        // #266: local only — NOT cached on the instance. A future-dated newest (#1012) makes the
        // AUTOMATIC periodic/strap kicks near-useless for THIS decision; [requestSync] recomputes its
        // own verdict fresh from [strapNewestTs] on every call, so a stale value here can't leak forward.
        val clockUntrusted = isFutureDatedNewest(newest, wallNow)
        val stillConnected = historyLinkUp(projection._state.value)
        if (!shouldAutoContinue(
                stillConnected = stillConnected,
                strapNewestTs = newest,
                ourFrontierTs = frontier,
                wallNowUnix = wallNow,
                lastTrimAdvanced = trimAdvanced,
                consecutiveCount = count,
                persistedSensorRows = persistedSensorRows,
                historyComplete = historyComplete,
            )
        ) {
            // #1012: name the stop honestly when the future-clock gate is what ended the chain —
            // without this line the log just goes quiet after one pass and a strap-log export can't
            // tell "caught up" from "future-dated range refused". Fires ONLY when 2b would otherwise
            // have continued (still connected, rows banked, trim advanced, under the cap), so a
            // frozen-trim / cap / disconnect stop is never misattributed to the clock. Twin of the
            // Swift maybeAutoContinueBackfill line.
            if (stillConnected && persistedSensorRows && trimAdvanced &&
                count < MAX_AUTO_CONTINUES && clockUntrusted   // just set above from isFutureDatedNewest(newest, wallNow)
            ) {
                val aheadH = ((newest ?: wallNow) - wallNow) / 3600L
                log(
                    "Backfill: not auto-continuing (#1012) - the strap-reported newest banked record " +
                        "reads ${aheadH}h AHEAD of the wall clock, so the range is future-dated and " +
                        "the strap clock is likely wrong (#928). Stopping after one pass instead of " +
                        "chasing future-dated ranges; the periodic sync keeps draining across connects.",
                )
            }
            // No re-kick. THIS is the real "we're done draining" signal (#25): clear the streak so the
            // NEXT deep backlog (e.g. after the app's been off again) gets a fresh budget of re-kicks.
            // Reset here — NOT unconditionally on every HISTORY_COMPLETE — so a strap that slices one
            // offload into many completions can't keep resetting the cap and spin forever. EXCEPTION: if
            // we stopped because the per-connection CAP is hit, leave the streak at/over the cap so it
            // STAYS engaged for the rest of this connection (the 900s floor takes over); zeroing it here
            // would immediately re-arm the cap and let a runaway strap spin again.
            if (count < MAX_AUTO_CONTINUES) {
                handler.post { if (current()) diagnostics.consecutiveAutoContinues = 0 }
            }
            return@launch
        }
        handler.post {
            // Re-check on the main looper: a real backfill may already have re-started (periodic) in
            // the gap. requestSync's own gate handles that, but skip the log/counter churn if so.
            if (history.backfilling || !current() || !historyAckAllowedForAttempt()) return@post
            val nextCount = count + 1
            log(
                "Backfill: auto-continuing (#364/#451) — the trim advanced and the strap is still " +
                    "handing over real records (frontier ${frontier ?: "?"}, strap-reported newest " +
                    "${newest ?: "?"}); re-kicking offload $nextCount/$MAX_AUTO_CONTINUES " +
                    "without waiting the 15-min floor.",
            )
            if (history.linkHasUnsettledHistoryAttempt) {
                if (!replaceFencedLink(null, null, BackfillTrigger.AUTO_CONTINUE, continues = nextCount)) {
                    log("Backfill: fenced auto-continuation refused")
                }
            } else {
                diagnostics.consecutiveAutoContinues = nextCount
                requestSync(BackfillTrigger.AUTO_CONTINUE)
            }
        }
    }
}
