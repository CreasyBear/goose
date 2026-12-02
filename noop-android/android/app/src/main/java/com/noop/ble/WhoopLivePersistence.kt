package com.noop.ble

import android.os.SystemClock
import com.noop.data.HrRow
import com.noop.data.InsertCounts
import com.noop.data.RrRow
import com.noop.data.EventEntry
import com.noop.data.StandardHrMapping
import com.noop.data.StreamBatch
import com.noop.data.StreamPersistence
import com.noop.protocol.DeviceFamily
import com.noop.protocol.Streams
import com.noop.protocol.StandardHrContact
import com.noop.protocol.extractStreams
import com.noop.core.CoreDb
import com.noop.core.StrapNativeSession
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** A pre-parsed live frame with the receipt identity needed if the native queue did not accept it. */
internal data class BufferedLiveFrame(
    val deviceId: String,
    val parsed: com.noop.protocol.ParsedFrame,
    val receivedAtSec: Int,
    val offeredToCore: Boolean,
)

/** Standard 0x2A37 HR/RR/contact buffer — the reliable, always-on stream. */
internal class StandardHrRows {
    val hr = ArrayList<HrRow>()
    val rr = ArrayList<RrRow>()
    val contact = ArrayList<EventEntry>()
}

internal class WhoopLivePersistenceState(private val a: WhoopClientAssembly) {
    /**
     * Live-persistence buffers, guarded by [collectorLock] (a plain monitor, NOT a coroutine Mutex,
     * because frames are appended synchronously from the single-threaded GATT callback thread and
     * only the suspend DB insert hops to [ioScope]). [batchStartedAtMs] tracks the flush interval.
     */
    internal val collectorLock = Any()

    internal val liveBuffer = ArrayList<BufferedLiveFrame>()

    internal var batchStartedAtMs = SystemClock.elapsedRealtime()

    /** Last whole-percent `0x2A19` reading banked on the current link (change-only dedup, reset per link). */
    internal var lastBanked2a19Pct: Int? = null

    internal var batteryBankAttempt = 0L

    internal var batteryBankJob: kotlinx.coroutines.Job? = null

    internal val standardRowsByOwner = mutableMapOf<String, StandardHrRows>()

    /** Last standard 0x2A37 contact state recorded per owner (transition-only dedup, matching Swift Collector.swift:321). */
    internal val lastStandardHrContactByOwner = mutableMapOf<String, StandardHrContact>()

    /** Clear per-link standard HR contact dedup cache on disconnect so each new session records its opening state. */
    internal fun clearStandardHrContactCache() {
        synchronized(collectorLock) {
            lastStandardHrContactByOwner.clear()
        }
    }

    // Tests can hold the retiring drain after its COMPLETE reaches the main handler.
    internal var afterHistoryCompletePosted: (suspend () -> Unit)? = null

    /** Ordered queue + generation-safe owner for the serial Backfiller drain. */
    internal val backfillDrain = BackfillDrainGate<Backfiller.Ingress>()

    /** The drain coroutine most recently started, which the next link's drain waits for (see [routeBackfillFrame]). */
    @Volatile internal var lastBackfillDrainJob: kotlinx.coroutines.Job? = null

    /** The last wrist event on the CURRENT link (true = WRIST_ON, false = WRIST_OFF), null until one arrives; cleared
     *  with the link. `worn` survives a disconnect, so an empty offload is excused as off-wrist only by this. */
    @Volatile internal var wristEventThisLink: Boolean? = null

    /** Periodic re-offload + idle-watchdog tokens (handler-posted; cancelled on disconnect). */
    internal val periodicBackfillRunnable = Runnable { a.triggerPeriodicBackfill() }

    /** Wall-clock of the last historical-offload KICK (a [beginBackfill] that actually started), or null
     *  before the first. Feeds [BackfillPolicy.shouldRun] so the automatic periodic/strap floors can space
     *  kicks — the Android side of the Swift `BLEManager.lastBackfillAt`. */
    @Volatile internal var lastBackfillAtMs: Long? = null

    internal val backfillTimeoutRunnable = Runnable { a.onBackfillTimeout() }

    /** Live-stream keep-alive (port of BLEManager.keepAliveTimer): re-arms realtime, polls battery,
     *  and bounces a stalled link. Handler-posted on every connect handshake; cancelled in reset(). */
    internal val keepAliveRunnable = Runnable { a.keepAliveFire() }

    internal var keepAliveTick = 0

    /** True while a Live/Health screen is on-screen and wants the realtime HR stream (ref-counted in
     *  [com.noop.ui.AppViewModel]). One of the two inputs to [wantsRealtime]. */
    @Volatile internal var screenWantsRealtime = false

    /** True while the "Continuous HRV capture" preference wants the realtime stream held open even with
     *  no Live screen visible, so the strap banks dense beat-to-beat R-R 24/7 (better overnight
     *  HRV/recovery/sleep). The second input to [wantsRealtime]. Default off; set by
     *  [setKeepStreamForData]. Mirrors the Swift `keepRealtimeForData`. #927: this is the RAW preference
     *  intent; the effective want is window-gated through [continuousCaptureWantsNow] when "overnight
     *  only" is on, re-derived at every arm site. */
    @Volatile internal var keepStreamForData = false

    /** Derived want: the realtime stream should be armed while EITHER a screen wants it OR the
     *  continuous-capture preference wants it. The keep-alive re-arms it so it can't lapse, and the
     *  post-bond branch arms it on connect. Recomputed inside [reconcileRealtime] and RE-DERIVED at the
     *  post-bond arm sites (#927): a cached value can be a keep-alive tick stale, and a reconnect outside
     *  the overnight window must never arm the stream from it. */
    @Volatile internal var wantsRealtime = false

    /** What we last told the strap (armed = TOGGLE_REALTIME_HR 1). Lets [reconcileRealtime] send the
     *  toggle only on the false↔true edge instead of on every input change. */
    @Volatile internal var realtimeArmed = false

    /** Elapsed realtime of the latest inbound data on this link. */
    @Volatile internal var lastDataAtMs = 0L

    /**
     * #1865: when a LIVE HR sample last arrived — distinct from [lastDataAtMs], which any inbound frame
     * refreshes.
     *
     * That distinction is the whole bug. A 5/MG whose realtime stream has lapsed still answers battery
     * polls and still serves history, so [lastDataAtMs] keeps the link looking perfectly healthy and the
     * stall bounce never fires. Only an HR-specific clock can see "the stream is dead while the link is
     * fine", which is exactly the state reported: bonded, worn, history synced just now, no bpm.
     */
    @Volatile internal var lastLiveHrAtMs = 0L

    /** #1865: one re-arm per stall episode, cleared when live HR resumes. Same shape as
     *  [resubscribedSinceData] — recovering costs one write, repeating it every tick would not. */
    @Volatile internal var realtimeReArmedSinceHr = false

    /** True once we've re-subscribed during the CURRENT quiet episode, so the keep-alive re-subscribes
     *  at most once between data arrivals instead of flooding descriptor writes every 30s tick (#77).
     *  Reset to false in [onInbound] when fresh data lands. */
    @Volatile internal var resubscribedSinceData = false

    @Volatile internal var hrCccdRecovered = false

    /** #1118: last emit of each LIVE R-R census line, unix seconds; 0 = never. See
     *  [com.noop.analytics.RrEmissionStats.shouldEmitLiveCensus] for why these are rate-limited.
     *
     *  Deliberately UNSYNCHRONIZED, unlike the buffers they sit beside. The two flushes can run
     *  concurrently on the io scope, but a 32-bit write is atomic on the JVM so the worst outcome of a
     *  stale read is one duplicate diagnostic line — cheaper than taking `collectorLock` on a path whose
     *  only job is to describe itself. (The Swift twin is @MainActor-isolated and gets the guarantee for
     *  free; the asymmetry is intentional, not an oversight.)
     *
     *  Lifetime, which DIVERGES from the Swift twin and is worth knowing before reading a log:
     *  `WhoopBleClient` is the process-wide lazy singleton on `NoopApplication`, and a device switch
     *  mutates `deviceId` via [setActiveDeviceId] rather than rebuilding the client — so these never
     *  reset for the life of the process, and the 15-minute cadence holds across reconnects. The Swift
     *  side keeps them on `Collector`, which `BLEManager.bootstrapStore()` REBUILDS (a store rebuild
     *  after unlock, among other paths), so an iOS log can carry an extra line after one of those.
     *  Harmless either way — it is a rate-limit on a diagnostic, not a measurement — but a reader
     *  comparing two logs should not have to work out why one has more lines than the other. */
    internal var lastStdRrCensusSec: Int = 0

    internal var lastRealtimeRrCensusSec: Int = 0
}

/**
 * Buffer one complete custom-channel frame and flush on the cadence threshold. Port of
 * `Collector.ingest`: append, then when the buffer hits [FLUSH_MAX_FRAMES] or
 * [FLUSH_MAX_INTERVAL_MS] since the last flush, drain it. Unlike the Swift Collector this does
 * NOT gate on a clock ref — the live realtime decode uses an identity clock (the strap rarely
 * serves GET_CLOCK on this firmware) and REALTIME_DATA's `timestamp` is mapped through it; the
 * historical store, which is the real metric source, carries its own unix ts and needs no clock.
 */
internal fun WhoopClientAssembly.ingestLiveFrame(parsed: com.noop.protocol.ParsedFrame, receivedAtSec: Int, offeredToCore: Boolean) =
    ingestLiveFrame(parsed, receivedAtSec, offeredToCore, StrapNativeSession.withFrameWriter { deviceId })

internal fun WhoopClientAssembly.ingestLiveFrame(
    parsed: com.noop.protocol.ParsedFrame,
    receivedAtSec: Int,
    offeredToCore: Boolean,
    ownerId: String,
) {
    val shouldFlush = synchronized(livePersistence.collectorLock) {
        livePersistence.liveBuffer.add(BufferedLiveFrame(ownerId, parsed, receivedAtSec, offeredToCore))
        livePersistence.liveBuffer.size >= FLUSH_MAX_FRAMES ||
            (diagnostics.diagnosticElapsedClock() - livePersistence.batchStartedAtMs) >= FLUSH_MAX_INTERVAL_MS
    }
    if (shouldFlush) ioScope.launch { flushLive() }
}

/**
 * Decode the buffered live frames and persist them. Snapshot+clear under the lock BEFORE the
 * suspend insert so concurrent ingests accumulate into the next batch (port of Collector.flush).
 */
internal suspend fun WhoopClientAssembly.flushLive() {
    val frames = synchronized(livePersistence.collectorLock) {
        if (livePersistence.liveBuffer.isEmpty()) return
        val snapshot = ArrayList(livePersistence.liveBuffer)
        livePersistence.liveBuffer.clear()
        livePersistence.batchStartedAtMs = diagnostics.diagnosticElapsedClock()
        snapshot
    }
    // REALTIME_DATA carries the strap's OWN timestamp, and we can't trust its absolute value: on a
    // strap whose RTC is invalid (the same bad clock that blocks history banking — #126) it's a
    // bogus uptime counter, not unix time, so an identity clock (device==wall==now) would stamp live
    // HR thousands of days off-today, where the 24h HR trend never finds it (live HR shows fine but
    // the trend reads empty). Live frames are arriving NOW, so anchor the batch's NEWEST realtime
    // timestamp to wall-clock `now` and let earlier samples fall relative to it. That lands live HR
    // on today's timeline whatever the strap's clock says, and is a no-op when the clock is already
    // valid (newest frame ≈ now). The dense, authoritative source is still the type-47 history store.
    val now = (diagnostics.linkClock.wallMs() / 1000L).toInt()
    val parsed = frames.map { it.parsed }   // #47: the dispatcher already decoded these — don't re-parse
    val wallTimes = frames.map { it.receivedAtSec }
    val newestRealtimeTs = parsed.asSequence()
        // The FULL verdict in one condition. `crcOk != false` used to sit beside it and was the
        // loose half: it passed a frame whose CRC32 could not be computed at all, and said nothing
        // about the header checksum or the declared length. `ok` now covers all three, so a frame
        // with a forged timestamp cannot become the anchor this whole batch of live HR is stamped
        // against.
        .filter { it.ok && it.typeName == "REALTIME_DATA" }
        .mapNotNull { (it.parsed["timestamp"] as? Number)?.toInt() }
        .maxOrNull() ?: now
    val streams: Streams = extractStreams(parsed, deviceClockRef = newestRealtimeTs,
        wallClockRef = now, family = link.connectedFamily, frameWallTimes = wallTimes)
    val batch = StreamPersistence.toBatch(streams)
    // #1118: the SECOND live transport. The standard 0x2A37 path above stamps a beat at the second
    // it arrived; this one stamps it from the strap's own record clock. The same beat reaching both
    // lands on two different seconds, which no same-second de-dup can collapse — the signature every
    // affected night prints as `crossSecondOverCount`.
    if (batch.rr.isNotEmpty()) {
        if (com.noop.analytics.RrEmissionStats.shouldEmitLiveCensus(livePersistence.lastRealtimeRrCensusSec, now)) {
            livePersistence.lastRealtimeRrCensusSec = now
            val census = com.noop.analytics.RrEmissionStats.compute(batch.rr.map { it.ts.toInt() to it.rrMs })
            log(com.noop.analytics.RrEmissionStats.logLine("live-realtime", batch.rr.size, null, census))
        }
    }
    val liveClock = if (newestRealtimeTs != now) {
        com.noop.data.WriteClock.STRAP_CLOCK_CORRECTED
    } else {
        com.noop.data.WriteClock.STRAP_CLOCK_RAW
    }
    if (!batch.isEmpty) {
        try {
            var hr = batch.hr.size
            var rr = batch.rr.size
            if (frames.any { !it.offeredToCore }) {
                // The receipt-time handoff, not CoreRuntime.running at flush time, owns each frame.
                for ((owner, missed) in frames.filterNot { it.offeredToCore }.groupBy { it.deviceId }) {
                    val fallback = if (missed.size == frames.size) batch else StreamPersistence.toBatch(
                        extractStreams(missed.map { it.parsed }, newestRealtimeTs, now,
                            link.connectedFamily, missed.map { it.receivedAtSec }),
                    )
                    val stored = CoreDb.withoutUiNotification {
                        repository.insert(fallback, owner, clock = liveClock)
                    }
                    hr += stored.hr - fallback.hr.size
                    rr += stored.rr - fallback.rr.size
                }
            }
            addBankedLive(InsertCounts(hr = hr, rr = rr))
            link.liveInsertFailuresRealtime.set(0)
        } catch (t: Throwable) {
            // Re-buffer at the front so these frames retry on the next cadence (port of Collector).
            synchronized(livePersistence.collectorLock) { livePersistence.liveBuffer.addAll(0, frames) }
            // The #1118 SECOND transport, silent for the same reason the standard path was: the
            // census above reports what was OFFERED, so a store rejecting everything still reads
            // like a healthy stream.
            val runLength = link.liveInsertFailuresRealtime.incrementAndGet()
            val nowMs = System.currentTimeMillis()
            if (shouldEmitLiveInsertFailure(link.lastRealtimeInsertFailureLogMs, nowMs)) {
                link.lastRealtimeInsertFailureLogMs = nowMs
                log(liveInsertFailedLine(
                    transport = "live-realtime",
                    throwableName = t.javaClass.simpleName,
                    message = t.message,
                    hrFrames = batch.hr.size,
                    rrFrames = batch.rr.size,
                    consecutiveFailures = runLength,
                ))
            }
        }
    }
}

/**
 * Buffer one standard 0x2A37 reading, dated by its notification receipt rather than a strap clock.
 * Auto-flushes ~every 30 readings. Port of `Collector.ingestStandardHR`.
 */
internal fun WhoopClientAssembly.ingestStandardHr(hr: Int, rr: List<Int>, contact: StandardHrContact, recvMs: Long,
                             family: DeviceFamily, ownerId: String) {
    val ts = recvMs / 1000L
    val shouldFlush = synchronized(livePersistence.collectorLock) {
        val rows = livePersistence.standardRowsByOwner.getOrPut(ownerId, ::StandardHrRows)
        if (hr in 30..220) rows.hr.add(HrRow(ts, hr, recvMs = recvMs))
        val source = when (family) {
            DeviceFamily.WHOOP5 -> com.noop.protocol.RrSourceChannel.WHOOP5_STANDARD
            DeviceFamily.WHOOP4 -> com.noop.protocol.RrSourceChannel.WHOOP4_STANDARD
        }
        for (r in rr) if (r in 250..3000) rows.rr.add(RrRow(ts, r, source, recvMs = recvMs))
        appendStandardHrContactIfChanged(
            livePersistence.lastStandardHrContactByOwner,
            ownerId,
            ts,
            contact,
            rows.contact,
        )
        standardHrBufferReachedFlushThreshold(
            livePersistence.standardRowsByOwner.values.sumOf { it.hr.size },
            livePersistence.standardRowsByOwner.values.sumOf { it.rr.size },
            livePersistence.standardRowsByOwner.values.sumOf { it.contact.size },
        )
    }
    if (shouldFlush) ioScope.launch { flushStandardHr() }
}

/** Persist the buffered standard HR/RR. Re-buffers on failure. Port of `Collector.flushStandardHR`. */
internal suspend fun WhoopClientAssembly.flushStandardHr() {
    val batches = synchronized(livePersistence.collectorLock) {
        if (livePersistence.standardRowsByOwner.isEmpty()) return
        livePersistence.standardRowsByOwner.toMap().also { livePersistence.standardRowsByOwner.clear() }
    }
    for ((ownerId, rows) in batches) persistStandardHr(ownerId, rows)
}

internal suspend fun WhoopClientAssembly.persistStandardHr(ownerId: String, rows: StandardHrRows) {
    val hr = rows.hr
    val rr = rows.rr
    val contact = rows.contact
    // #1118: census this batch BEFORE it is stored, exactly as the historical path does, so a
    // strap log carries one `ratioRep` per transport. If each transport reports ~1.0 while the
    // stored night reads 2.77, the over-count is the UNION of the transports and no single
    // decoder is at fault — which is the question this instrumentation exists to settle.
    if (rr.isNotEmpty()) {
        val nowSec = (System.currentTimeMillis() / 1000L).toInt()
        if (com.noop.analytics.RrEmissionStats.shouldEmitLiveCensus(livePersistence.lastStdRrCensusSec, nowSec)) {
            livePersistence.lastStdRrCensusSec = nowSec
            val census = com.noop.analytics.RrEmissionStats.compute(rr.map { it.ts.toInt() to it.rrMs })
            // `inserted` is NULL, not echoed from `offered`: the store's conflict key decides that
            // and this census runs before the insert. The line renders `inserted=n/a`.
            log(com.noop.analytics.RrEmissionStats.logLine("live-standard", rr.size, null, census))
        }
    }
    try {
        addBankedLive(
            CoreDb.withoutUiNotification {
                repository.insert(
                    StreamBatch(hr = hr, rr = rr, events = contact),
                    ownerId,
                    clock = com.noop.data.WriteClock.PHONE_RECEIPT,
                )
            },
        )
        link.liveInsertFailuresStd.set(0)
    } catch (t: Throwable) {
        synchronized(livePersistence.collectorLock) {
            val pending = livePersistence.standardRowsByOwner.getOrPut(ownerId, ::StandardHrRows)
            pending.hr.addAll(0, hr)
            pending.rr.addAll(0, rr)
            pending.contact.addAll(0, contact)
        }
        // Swallowing this made the instrumentation above read like success: a store failing every
        // insert produced a log full of `rr emit ... offered=N` and no sign that none of it landed.
        val runLength = link.liveInsertFailuresStd.incrementAndGet()
        val nowMs = System.currentTimeMillis()
        if (shouldEmitLiveInsertFailure(link.lastStdInsertFailureLogMs, nowMs)) {
            link.lastStdInsertFailureLogMs = nowMs
            log(liveInsertFailedLine(
                transport = "live-standard",
                throwableName = t.javaClass.simpleName,
                message = t.message,
                hrFrames = hr.size,
                rrFrames = rr.size,
                consecutiveFailures = runLength,
            ))
        }
    }
}

internal fun appendStandardHrContactIfChanged(
    lastContactByOwner: MutableMap<String, StandardHrContact>,
    ownerId: String,
    ts: Long,
    contact: StandardHrContact,
    out: MutableList<EventEntry>,
): Boolean {
    if (!StandardHrMapping.shouldRecordContact(lastContactByOwner[ownerId], contact)) return false
    lastContactByOwner[ownerId] = contact
    out.add(StandardHrMapping.contactEvent(ts, contact))
    return true
}

internal fun standardHrBufferReachedFlushThreshold(
    hrCount: Int,
    rrCount: Int,
    contactCount: Int,
): Boolean = hrCount + rrCount + contactCount >= 30
