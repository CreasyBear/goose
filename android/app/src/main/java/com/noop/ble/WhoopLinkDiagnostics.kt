package com.noop.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothGatt
import android.os.SystemClock
import com.noop.ble.offload.RangeSnapshot
import com.noop.protocol.Whoop5RawImu
import com.noop.protocol.DeviceFamily
import com.noop.protocol.Framing
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import com.noop.ble.clock.LinkClock

internal data class PendingPostAttemptRange(
    val attemptId: Long,
    val deviceKey: String,
    val firmware: String?,
    val mode: com.noop.ble.offload.OffloadMode,
    val end: com.noop.ble.offload.OffloadEnd,
    val startedAtMs: Long,
    val endedAtMs: Long,
    val rangeBefore: com.noop.ble.offload.RangeSnapshot?,
    val recordsDecoded: Int,
    val frames: Int,
    val bytes: Int,
    val chunks: Int,
    val endRepeats: Int,
    val msSinceLastEnd: Long?,
    val acksSent: Int,
    val liveHrSeen: Boolean,
    val connPriority: String?,
    val phy: String?,
    val timeoutRunnable: Runnable,
    val onComplete: ((RangeSnapshot?) -> Unit)? = null,
    var completed: Boolean = false,
    var originSeq: Int? = null,
)

internal class WhoopLinkDiagnosticsState(private val a: WhoopClientAssembly) {
    @Volatile internal var activeOffloadMode: com.noop.ble.offload.OffloadMode = com.noop.ble.offload.OffloadMode.PEEK

    @Volatile internal var activeOffloadStartedAtMs: Long = 0L

    @Volatile internal var activeOffloadRangeBefore: com.noop.ble.offload.RangeSnapshot? = null

    internal var offloadRangeBeforeSeq: Int? = null

    internal var offloadRangeBeforeGeneration: Int? = null

    @Volatile internal var activeOffloadDeviceKey: String = ""

    @Volatile internal var activeOffloadFirmware: String? = null

    @Volatile internal var offloadOrphansClosed: Boolean = false

    @Volatile internal var liveHrSeenThisLink: Boolean = false

    @Volatile internal var pendingPostAttemptRange: PendingPostAttemptRange? = null

    // ── MG link ledger + firmware capability (one file, noop_link_ledger.db), RTT clock offset & ts_source provenance (#89-#97) ──
    internal val defaultDiagnosticLinkLedger by lazy { com.noop.ble.ledger.SqliteLinkLedger(a.context) }

    @Volatile internal var diagnosticLinkLedgerOverride: com.noop.ble.ledger.LinkLedgerStore? = null

    internal var diagnosticLinkLedger: com.noop.ble.ledger.LinkLedgerStore
        get() = diagnosticLinkLedgerOverride ?: defaultDiagnosticLinkLedger
        set(value) { diagnosticLinkLedgerOverride = value }

    internal val defaultFirmwareCapabilityStore by lazy {
        com.noop.ble.ledger.SqliteFirmwareCapabilityStore(defaultDiagnosticLinkLedger)
    }

    @Volatile internal var firmwareCapabilityStoreOverride: com.noop.ble.ledger.FirmwareCapabilityStore? = null

    internal var firmwareCapabilityStore: com.noop.ble.ledger.FirmwareCapabilityStore
        get() = firmwareCapabilityStoreOverride ?: defaultFirmwareCapabilityStore
        set(value) { firmwareCapabilityStoreOverride = value }

    internal val liveProvenanceRing = com.noop.ble.ledger.LiveProvenanceRing()

    internal val diagnosticLinkLock = Any()

    internal var diagnosticLinkSeq = 0L

    @Volatile internal var activeLinkSession: com.noop.ble.ledger.LinkSessionAccumulator? = null

    // Published after a stack-accepted edge. Binder ingress samples it before dispatching to Main.
    @Volatile internal var streamAcceptanceEpoch = 0L

    /** In-memory per-device streams armed at close of the immediately prior link (#104); cleared on process death. */
    internal var lastArmedStreamsByDevice: Pair<String, Set<com.noop.ble.ledger.ArmStream>>? = null

    /**
     * The two clocks the link ledger stamps with, injectable for tests. A link is anchored once at open
     * (wall, monotonic); every later time on it is that wall anchor plus monotonic time since, so a
     * wall-clock step mid-link cannot reorder or displace it.
     */
    internal var diagnosticWallClock: () -> Long = System::currentTimeMillis

    internal var diagnosticElapsedClock: () -> Long = android.os.SystemClock::elapsedRealtime

    internal var linkClock: com.noop.ble.ledger.LinkClock = object : com.noop.ble.ledger.LinkClock {
        override fun wallMs(): Long = diagnosticWallClock()
        override fun monoMs(): Long = diagnosticElapsedClock()
    }

    /** Injectable wall + monotonic clock for post-SET_CLOCK RTT (#95) and tumbling R-R windows (#96). */

    /** Longest an open link's packet inventory goes without a checkpoint while frames arrive. */
    internal var diagnosticInventoryCheckpointMs: Long = com.noop.ble.ledger.PacketInventory.CHECKPOINT_INTERVAL_MS

    internal val _linkIdentityRevision = MutableStateFlow(0L)

    internal val linkIdentityRevision: StateFlow<Long> = _linkIdentityRevision.asStateFlow()

    /**
     * GATT callbacks are serialized on the handler. Hand immutable snapshots to one off-thread
     * writer in lifecycle order.
     */
    internal val diagnosticWriter = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "noop-link-ledger").apply { isDaemon = true }
    }

    internal var diagnosticOrphansClosed = false // writer-thread only

    /**
     * #1303: the strap's DIS serial, once read (5.0/MG only — a 4.0 does not expose one).
     *
     * KNOWN ASYMMETRY with the Swift twin, which adopts inline in BLEManager and uses its closure only
     * to notify. Here the adoption itself lives in the observer (AppViewModel owns the registry handle
     * and a scope; SourceCoordinator is inert on the WHOOP path by design), so a connect that completes
     * before any observer is wired emits into a null callback and does not adopt. It is deferred, not
     * lost: DIS is read on every connect, so the next one with an observer alive adopts. Worth knowing
     * when reading a capture where iOS shows the adoption line and Android does not.
     */
    var onSerial: ((String) -> Unit)? = null

    /**
     * Origin-bound serial callback (W6.2 N2). Receives both the strap's serial and the [WhoopBleClient.SerialOrigin]
     * captured synchronously on the BLE callback thread from the connection that delivered it.
     */
    var onSerialWithOrigin: ((String, WhoopBleClient.SerialOrigin) -> Unit)? = null

    /**
     * #1193: the WHOOP 4.0 strap serial from `GET_HELLO_HARVARD`, once it has been seen TWICE.
     *
     * The 5/MG adopts its DIS serial on first read, because `0x2A25` is a spec-defined field that means
     * one thing. The 4.0 offset is not that: it was read off a single capture, so "the 9-char alnum run at
     * offset 14" is a strong inference rather than a documented field. If that run turned out to be
     * per-session rather than per-strap, adopting it immediately would mint a NEW id on every connect and
     * migrate the history each time — strictly worse than the duplicate row this exists to prevent.
     *
     * So a value must repeat before it is trusted. Two hellos carrying the same run cannot both be a fresh
     * per-session token, which is the only failure mode that would do real damage. The cost is that a 4.0
     * adopts one connect later than a 5/MG; the benefit is that the destructive failure cannot happen at
     * all. Deliberately NOT cleared on disconnect — the two sightings are meant to span connects.
     *
     * The withholding rule itself lives in [com.noop.protocol.RepeatedSerialGate], beside the decoder,
     * where it is unit tested; the gate holds the confirmed value, so nothing here needs to store it. The
     * Swift twin DOES keep a field, because its adoption reads a property where this side passes the
     * value into [onSerial] directly - the shapes differ, the behaviour does not.
     */
    internal val harvardSerialGate = com.noop.protocol.RepeatedSerialGate()

    internal var disSerial: String? = null

    internal var disHwRev: String? = null

    /** DIS 0x2A24, the strap's own model number — the authoritative variant signal (#520). */
    internal var disModelNumber: String? = null

    /** #364 auto-continue: consecutive immediate re-kicks after a 60s idle-cap OR HISTORY_COMPLETE exit on
     *  THIS connection. Bounded by [MAX_AUTO_CONTINUES] so a pathological strap can't pin the radio. Reset
     *  to 0 once [shouldAutoContinue] proves we're caught up (its else path, under the cap) and on
     *  disconnect — NOT unconditionally on every HISTORY_COMPLETE, so a strap that slices one offload into
     *  many completions can't reset the cap each slice (#25). Main-looper only. Mirrors Swift
     *  `consecutiveAutoContinues`. */
    internal var consecutiveAutoContinues = 0

    /** #battery: consecutive offload sessions that handed over ZERO sensor rows — whether a clean
     *  HISTORY_COMPLETE-empty OR an idle-timeout STALL (`result=stalled … rows=0`). Feeds BackfillPolicy's
     *  exponential backoff so the 15-min periodic poll STOPS spinning the radio on a strap that keeps
     *  returning nothing (a real battery drain: a capture showed ~6 empty stalls/hour at the 15-min floor
     *  with no backoff, because only HISTORY_COMPLETE fed [emptySyncTracker]). SEPARATE from that tracker —
     *  which stays console-only-specific for the clock-lost banner — so counting stalls here can never
     *  falsely fire that banner. Any banked rows reset it; the productive auto-continue tail doesn't count.
     *  Main-looper only. */
    internal var consecutiveEmptyOffloads = 0

    /** #364 spin-detector: the trim cursor as of the END of the PREVIOUS backfill session this
     *  connection. [exitBackfilling] compares THIS attempt's [HistorySync.Totals.lastToldTrim] against
     *  this to decide whether the just-ended session advanced the strap's trim (progress) or froze
     *  (stop re-kicking). null until the first session ends; reset on disconnect. Mirrors Swift
     *  `lastSessionEndTrim`. */
    internal var lastSessionEndTrim: Long? = null

    /** The time of the strap's newest record (GET_DATA_RANGE), refreshed at each connect. It is no reading of its clock. */
    @Volatile
    internal var strapNewestTs: Long? = null

    /** The time of its oldest record, from the same reply. Null when that did not say it. */
    @Volatile
    internal var strapOldestTs: Long? = null

    /** Ledger writes the disk refused, oldest first. The writer's thread owns it; [diagnosticWritesWaiting] is for readers. */
    internal val waitingWrites = ArrayDeque<() -> Unit>()

    @Volatile
    internal var diagnosticWritesWaiting = false

    /** W3.2/W3.3 seam: last verified structured `GET_DATA_RANGE` reply on this link; cleared in [reset]. */
    @Volatile
    internal var lastStructuredRange: com.noop.protocol.DataRangeReply.Result.Structured? = null
}

private const val DIAGNOSTIC_RETRY_MS = 30_000L

/** Past this many the oldest waiting write is let go, so one that can never succeed does not hold up the rest. */
private const val DIAGNOSTIC_WRITES_KEPT = 64

/** Writes to the link ledger, in order. One the disk refuses waits, with all after it, and is tried again. */
internal fun WhoopClientAssembly.diagnosticWrite(block: () -> Unit) {
    if (diagnostics.diagnosticWriter.isShutdown) return
    runCatching {
        diagnostics.diagnosticWriter.execute {
            diagnostics.waitingWrites.addLast(block)
            drainDiagnosticWrites()
        }
    }
}

/** On the writer's thread only. */
private fun WhoopClientAssembly.drainDiagnosticWrites() {
    val waiting = diagnostics.waitingWrites
    while (waiting.isNotEmpty()) {
        val failure = runCatching(waiting.first()).exceptionOrNull()
        if (failure != null) {
            log("Link ledger write failed: ${failure.javaClass.simpleName}")
            if (waiting.size <= DIAGNOSTIC_WRITES_KEPT) {
                diagnostics.diagnosticWritesWaiting = true
                handler.postDelayed({
                    runCatching { diagnostics.diagnosticWriter.execute { drainDiagnosticWrites() } }
                }, DIAGNOSTIC_RETRY_MS)
                return
            }
        }
        waiting.removeFirst()
    }
    diagnostics.diagnosticWritesWaiting = false
}

/** Blocks until every write queued so far has run: for a reader that wants the rows on disk, and for tests. */
internal fun WhoopClientAssembly.awaitDiagnosticWrites() {
    runCatching { diagnostics.diagnosticWriter.submit {}.get(10, java.util.concurrent.TimeUnit.SECONDS) }
}

internal fun WhoopClientAssembly.activeLinkLedgerSnapshot(): com.noop.ble.ledger.LinkLedgerRecord? =
    diagnostics.activeLinkSession?.snapshot()

/**
 * #100 / #104 / #105: one verified framed packet, counted once on the link it arrived on, by its
 * raw type byte, and fed to the stream-arm observer. Receive-only: reads offsets, sends nothing,
 * keeps no payload byte. The row is checkpointed at most once per [diagnosticInventoryCheckpointMs],
 * at once for a first unknown type, or when an open `#104` observation window closes.
 */
internal fun WhoopClientAssembly.notePacketInventory(
    frame: ByteArray,
    rxElapsedMs: Long,
    firstFragmentElapsedMs: Long = rxElapsedMs,
    replayedOffload: Boolean = false,
    firstFragmentAcceptanceEpoch: Long = diagnostics.streamAcceptanceEpoch,
    familyOverride: DeviceFamily? = null,
) {
    val session = diagnostics.activeLinkSession ?: return
    val family = familyOverride ?: link.connectedFamily
    val tag = Framing.frameTag(frame, family) ?: return
    val eligibleImu = when (tag.type) {
        43, 51 -> family == DeviceFamily.WHOOP5 &&
            com.noop.protocol.Whoop5RawImu.hasShape(frame) &&
            (tag.type != 43 || (frame[9].toInt() and 0xFF) != 17)
        else -> false
    }
    val due = session.recordFramedPacket(
        type = tag.type,
        stream = tag.stream,
        rxWallMs = session.receiptWallMs(rxElapsedMs),
        rxElapsedMs = rxElapsedMs,
        checkpointIntervalMs = diagnostics.diagnosticInventoryCheckpointMs,
        firstFragmentElapsedMs = firstFragmentElapsedMs,
        replayedOffload = replayedOffload,
        firstFragmentAcceptanceEpoch = firstFragmentAcceptanceEpoch,
        eligibleImu = eligibleImu,
    )
    if (due && session.checkpointQueued.compareAndSet(false, true)) {
        diagnosticWrite {
            session.checkpointQueued.set(false)
            // Snapshot on the writer: it carries every frame counted up to now, and a link that has
            // ended since is skipped, because its closing row is already queued behind this write.
            session.snapshotIfOpen()?.let { diagnostics.diagnosticLinkLedger.upsert(it) }
        }
    }
}

/**
 * #104 / #105: record one GATT stack-accepted stream arm/disarm write on the current link and
 * queue one coalesced asynchronous ledger checkpoint. Fire-and-forget sink: never blocks GATT
 * and never feeds back into any send decision.
 */
internal fun WhoopClientAssembly.noteStreamRequestAccepted(
    session: com.noop.ble.ledger.LinkSessionAccumulator,
    req: com.noop.ble.ledger.StreamRequest,
    elapsedMs: Long,
    acceptanceEpoch: Long,
) {
    if (!session.recordStreamRequestAccepted(req, session.receiptWallMs(elapsedMs), elapsedMs, acceptanceEpoch)) return
    if (session.checkpointQueued.compareAndSet(false, true)) {
        diagnosticWrite {
            session.checkpointQueued.set(false)
            session.snapshotIfOpen()?.let { diagnostics.diagnosticLinkLedger.upsert(it) }
        }
    }
}

/** The selected strap's latest persisted link, even if it was last worn before many newer links. Null: it never had one.
 *  Throws when the ledger cannot be read, because that is not "no link", and while the last link's own row could not be
 *  written: what stands there then is an older one. */
internal fun WhoopClientAssembly.selectedStrapLastLink(address: String?): com.noop.ble.ledger.LinkLedgerRecord? {
    val key = address?.takeIf { it.isNotBlank() }?.let { com.noop.ble.ledger.LinkDeviceKey.of(it) } ?: return null
    awaitDiagnosticWrites()
    check(!diagnostics.diagnosticWritesWaiting) { "The last link is not written yet" }
    return diagnostics.diagnosticLinkLedger.latestForDevice(key)
}

/**
 * The redacted link-ledger JSON for sharing: every persisted link, with the live link's row as it
 * stands now. Fails closed (throws) if any identifier pattern survives. Reads SQLite and waits for
 * queued writes: call off the main thread.
 */
internal fun WhoopClientAssembly.exportLinkLedgerJson(): String {
    awaitDiagnosticWrites()
    val live = diagnostics.activeLinkSession?.snapshot()
    val stored = diagnostics.diagnosticLinkLedger.all()
    val rows = if (live == null) stored else stored.filter { it.linkId != live.linkId } + live
    return com.noop.ble.ledger.LinkLedgerExport.toRedactedJson(rows)
}

/**
 * The link identity to show: the live link's own row while one is up, else the newest persisted one.
 * Reads SQLite and waits for queued writes, so call it off the main thread. Null when no link has
 * ever been recorded. Throws when the ledger cannot be read, or when the last link's row could not be
 * written yet: then the newest row in it is an older link.
 */
internal fun WhoopClientAssembly.linkIdentitySnapshot(): WhoopBleClient.LinkIdentitySnapshot? {
    awaitDiagnosticWrites()   // a link that has just ended is read after its closing row is written
    val live = diagnostics.activeLinkSession?.snapshot()
    check(live != null || !diagnostics.diagnosticWritesWaiting) { "The last link is not written yet" }
    val recent = diagnostics.diagnosticLinkLedger.recent(IDENTITY_CHANGE_LOOKBACK)
    val row = live ?: recent.firstOrNull() ?: return null
    val fw = row.firmwareVersion
    return WhoopBleClient.LinkIdentitySnapshot(
        row = row,
        capability = if (fw.isNullOrBlank()) null else diagnostics.firmwareCapabilityStore.find(row.deviceKey, row.fwSource, fw),
        firmwareChange = recent.firstOrNull { it.deviceKey == row.deviceKey && it.firmwareChangedFrom != null },
    )
}

/** Battery mode derivation needs the current snapshot, not a stale, still-open process-death row. */
internal fun WhoopClientAssembly.recentLinkLedgerRecords(limit: Int = 500): List<com.noop.ble.ledger.LinkLedgerRecord> = runCatching {
    awaitDiagnosticWrites()
    val active = diagnostics.activeLinkSession?.snapshot()
    val persisted = diagnostics.diagnosticLinkLedger.recent(limit).mapNotNull {
        when {
            it.linkId == active?.linkId -> null
            it.endedAtMs != null -> it
            else -> it.copy(endedAtMs = it.packetInventory.lastReceiptAtOrAfter(it.startedAtMs))
        }
    }
    if (active == null) persisted else listOf(active) + persisted
}.getOrDefault(emptyList())

internal fun WhoopClientAssembly.lastClockOffsetMeasurement(): com.noop.ble.ledger.ClockOffsetMeasurement? =
    diagnostics.activeLinkSession?.clockOffsetTracker?.lastMeasurement()

internal fun WhoopClientAssembly.lastLiveBiometricObservation(): com.noop.ble.ledger.LiveBiometricObservation? =
    diagnostics.liveProvenanceRing.latest()

internal fun WhoopClientAssembly.liveProvenanceHistory(): List<com.noop.ble.ledger.LiveBiometricObservation> =
    diagnostics.liveProvenanceRing.snapshot()

internal fun WhoopClientAssembly.diagnosticFamilyTag(family: DeviceFamily): String = when (family) {
    DeviceFamily.WHOOP5 -> "whoop5"
    DeviceFamily.WHOOP4 -> "whoop4"
}

/** Ledger write 1 of 3: the row exists from the moment the link does, so a process death leaves it behind. */
internal fun WhoopClientAssembly.startDiagnosticLinkSession(address: String?, bondState: Int?, advertisedName: String?) {
    synchronized(livePersistence.collectorLock) { livePersistence.lastBanked2a19Pct = null }
    val nowMs = diagnostics.diagnosticWallClock()
    val nowElapsedMs = diagnostics.diagnosticElapsedClock()
    val devId = address?.takeIf { it.isNotBlank() } ?: link.lastDeviceAddress ?: deviceId
    val initialBond = if (bondState != null) bondStateName(bondState) else "BOND_NONE"
    closeSupersededDiagnosticLink()
    val session = synchronized(diagnostics.diagnosticLinkLock) {
        diagnostics.diagnosticLinkSeq += 1L
        val devKey = com.noop.ble.ledger.LinkDeviceKey.of(devId)
        val prevArmed = diagnostics.lastArmedStreamsByDevice?.takeIf { it.first == devKey }?.second ?: emptySet()
        com.noop.ble.ledger.LinkSessionAccumulator(
            linkId = "link-${diagnostics.diagnosticLinkSeq}-$nowMs",
            startedAtMs = nowMs,
            deviceId = devId,
            hardwareFamily = "unknown",
            initialBondState = initialBond,
            startedElapsedMs = nowElapsedMs,
            previouslyArmedStreams = prevArmed,
        ).also { diagnostics.activeLinkSession = it }
    }
    noteAdvertisedName(session, advertisedName)
    val started = session.snapshot()
    diagnosticWrite {
        if (!diagnostics.diagnosticOrphansClosed) {
            diagnostics.diagnosticLinkLedger.closeOrphans()
            diagnostics.diagnosticOrphansClosed = true
        }
        diagnostics.diagnosticLinkLedger.upsert(started)
    }
}

@SuppressLint("MissingPermission")
internal fun WhoopClientAssembly.captureSerialOrigin(g: BluetoothGatt?): WhoopBleClient.SerialOrigin? {
    val link = target.whoopTarget.link ?: return null
    if (g !== link.gatt) return null
    return link.origin.takeIf { it.peripheralAddress.equals(g.device.address, ignoreCase = true) }
}

internal fun WhoopClientAssembly.dispatchSerialForOrigin(serial: String, origin: WhoopBleClient.SerialOrigin?) {
    val callback = diagnostics.onSerialWithOrigin
    if (callback != null) {
        if (origin != null) callback(serial, origin)
    } else {
        diagnostics.onSerial?.invoke(serial)
    }
}

/**
 * A 4.0 hello serial arrived. Adopt only on the SECOND sighting of the same value, then hand it to the
 * SAME [onSerial] the 5/MG DIS read uses, so both families share one adoption path (#1193).
 */
internal fun WhoopClientAssembly.noteHarvardSerial(serial: String, g: BluetoothGatt?) {
    // Do NOT advance the gate without a listener. The gate confirms EXACTLY ONCE, so a confirmation
    // delivered to a null [onSerial] is not deferred, it is lost for the lifetime of the process —
    // every later sighting returns null because the value is already confirmed. And "no listener" is
    // an ordinary state here, not a defensive hypothetical: [onSerial] is wired by AppViewModel, which
    // is UI-scoped, while this client also runs under WhoopConnectionService with no UI alive. The
    // 5/MG path survives the same hazard only because it re-offers its DIS serial on every connect.
    if (diagnostics.onSerialWithOrigin == null && diagnostics.onSerial == null) return
    val origin = captureSerialOrigin(g)
    if (diagnostics.onSerialWithOrigin != null && origin == null) return
    val confirmed = diagnostics.harvardSerialGate.offer(serial) ?: return
    dispatchSerialForOrigin(confirmed, origin)
}
