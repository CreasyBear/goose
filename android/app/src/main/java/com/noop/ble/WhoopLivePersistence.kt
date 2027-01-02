package com.noop.ble

import android.os.SystemClock
import com.noop.data.StreamBatch
import com.noop.protocol.DeviceFamily
import com.noop.protocol.StandardHrContact
import com.noop.core.CoreLiveStore
import com.noop.core.LiveRows
import com.noop.core.LiveWaiting
import com.noop.core.StrapFrame
import com.noop.core.StrapReading
import com.noop.core.StrapReadings
import com.noop.data.BatteryProvenance
import com.noop.data.BatteryRow
import com.noop.data.WriteClock
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/** A live frame of the strap as it came, and whose it is. */
internal data class BufferedLiveFrame(val deviceId: String, val family: DeviceFamily, val frame: StrapFrame)

/** A battery level that the strap said by the standard characteristic, whose it is, and its copy on the disk. */
internal data class BufferedBattery(val deviceId: String, val row: BatteryRow, val kept: LiveWaiting.Segment?)

/** The name of a battery level in [LiveWaiting]. It is no call of the core: the row goes the way of all rows. */
private const val BATTERY_LEVEL = "battery"

/** What an earlier start of the app left is offered again after this, and then less and less often. */
internal const val LEFT_AGAIN_MS = 30_000L
internal const val LEFT_AGAIN_MAX_MS = 3_600_000L

/** One of the ways of live readings to the core, and how it gets on. The log says so now and then, and not each time. */
internal class LiveWay(val transport: String) {
    val refusals = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile var lastRefusalLogMs = 0L
    @Volatile var lastRowsLogSec = 0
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

    internal var batteryBankJob: kotlinx.coroutines.Job? = null

    /** Battery levels that the store does not have yet, the oldest first. */
    internal val batteryRows = ArrayList<BufferedBattery>()

    /** Readings of the standard heart-rate service that the core does not have yet, the oldest first. */
    internal val standardReadings = ArrayList<StrapReadings>()

    /**
     * Readings go to the core one batch after the other: it dates a word about skin by what it was told before. Whoever
     * deletes the data of a strap holds this too, so that nothing of it is stored after that ([deletingLiveReadings]).
     */
    internal val storing = Mutex()

    /** What the three buffers hold stands here too, for the next start of the app, and so does [StrapClockState.unnamed]. */
    internal val waiting by lazy {
        LiveWaiting(File(a.context.filesDir, "live-waiting"), a.ioScope, { a.log(it) },
            heldFiles = { com.noop.testcentre.ImuSessionFileStore(a.context).heldFiles("live-waiting") })
    }

    internal val retryPending = java.util.concurrent.atomic.AtomicBoolean(false)

    /** What the strap said last about skin contact on this link. Null until its first reading, and again after the link. */
    @Volatile internal var contactThisLink: StandardHrContact? = null

    // Tests can hold the retiring drain after its COMPLETE reaches the main handler.
    internal var afterHistoryCompletePosted: (suspend () -> Unit)? = null

    /** Ordered queue + generation-safe owner for the serial drain of a sync. */
    internal val backfillDrain = BackfillDrainGate<HistorySync.Ingress>()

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

    /** The strap's own live frames. */
    internal val frames = LiveWay("live-realtime")

    /** The standard heart-rate service. */
    internal val standard = LiveWay("live-standard")

    /** The standard battery characteristic. */
    internal val battery = LiveWay("live-battery")
}

/**
 * A live frame of the strap, also one that comes while a sync runs, and every event of a sync. All of them go this one way:
 * written down as they came, and kept until the core has stored them ([CoreLiveStore]), with what the strap had said on this
 * connection about skin and about its clock, because a frame itself says neither.
 */
internal fun WhoopClientAssembly.ingestLiveFrame(frame: ByteArray, receivedAtSec: Int, ownerId: String) {
    val shouldFlush = synchronized(livePersistence.collectorLock) {
        val buffered = BufferedLiveFrame(projection.waitingStrap ?: ownerId, link.connectedFamily,
            StrapFrame(frame, receivedAtSec, livePersistence.contactThisLink, commands.strapClock.answeredBehindSec?.toInt()))
        CoreLiveStore.keep(buffered.deviceId, buffered.family, buffered.frame, livePersistence.waiting)
        livePersistence.liveBuffer.add(buffered)
        livePersistence.liveBuffer.size >= FLUSH_MAX_FRAMES ||
            (diagnostics.diagnosticElapsedClock() - livePersistence.batchStartedAtMs) >= FLUSH_MAX_INTERVAL_MS
    }
    // The strap may send nothing more, so this one does not wait for the next.
    if (shouldFlush) ioScope.launch { flushLive() } else offerLiveRowsAgain()
}

/** What of [buffer] has an owner, taken out of it. The rest waits for the device list to name its strap. */
private fun <T> WhoopClientAssembly.takeNamed(buffer: ArrayList<T>, strap: (T) -> String): List<T> =
    synchronized(livePersistence.collectorLock) {
        val (unnamed, named) = buffer.partition { isWaitingStrap(strap(it)) }
        buffer.clear()
        buffer.addAll(unnamed)
        named
    }

/** What the core did not store stays, in front of later ones. */
private fun <T> WhoopClientAssembly.putBack(buffer: ArrayList<T>, refused: List<T>) {
    if (refused.isEmpty()) return
    synchronized(livePersistence.collectorLock) { buffer.addAll(0, refused) }
    offerLiveRowsAgain()
}

/** Offers the core every frame it does not have yet. */
internal suspend fun WhoopClientAssembly.flushLive() = livePersistence.storing.withLock {
    synchronized(livePersistence.collectorLock) { livePersistence.batchStartedAtMs = diagnostics.diagnosticElapsedClock() }
    val offered = takeNamed(livePersistence.liveBuffer) { it.deviceId }
    // Two straps have two clocks and may be of two families, so the frames of each are read by themselves.
    val refused = offered.groupBy { it.deviceId to it.family }.filterNot { (strap, own) ->
        offerLive(livePersistence.frames, strap.first, readings = own.size, beats = 0) {
            CoreLiveStore.storeFrames(strap.first, strap.second, own.map { it.frame }, writerAdmission)
        }.also { isStored -> if (isStored) own.forEach { it.frame.kept?.stored() } }
    }.values.flatten()
    putBack(livePersistence.liveBuffer, refused)
}

/**
 * Keeps one reading of the standard heart-rate service (0x2A37) as it came, until the core has it. Nothing is judged here:
 * the core says what is a heart rate and what is a beat ([CoreLiveStore]).
 */
internal fun WhoopClientAssembly.ingestStandardHr(hr: Int, rr: List<Int>, contact: StandardHrContact, recvMs: Long,
                             family: DeviceFamily, ownerId: String) {
    val owner = projection.waitingStrap ?: ownerId
    val shouldFlush = synchronized(livePersistence.collectorLock) {
        val said = livePersistence.contactThisLink
        livePersistence.contactThisLink = contact
        val kept = livePersistence.standardReadings
        val batch = kept.lastOrNull { it.deviceId == owner }?.takeIf { said != null && it.family == family }
            ?: StrapReadings(owner, family, connected = said == null).also { kept += it }
        val reading = StrapReading(recvMs, hr, rr, contact)
        CoreLiveStore.keep(StrapReadings(owner, family, connected = said == null, listOf(reading)), livePersistence.waiting)
        batch.readings += reading
        // A new word about skin does not wait: the core goes by it for the live frames of the strap, which have none.
        said != contact || kept.sumOf { it.readings.size } >= STANDARD_READINGS_PER_FLUSH
    }
    if (shouldFlush) ioScope.launch { flushStandardHr() } else offerLiveRowsAgain()
}

/**
 * Keeps one battery level of the standard characteristic (0x2A19) until the store has it. The strap says a level once, when it
 * changes, so nothing would bring a lost one back.
 */
internal fun WhoopClientAssembly.ingestBattery(pct: Int, receivedAtSec: Long, ownerId: String) {
    val owner = projection.waitingStrap ?: ownerId
    val row = BatteryRow(ts = receivedAtSec, soc = pct.toDouble(), mv = null, source = BatteryProvenance.STD_2A19)
    synchronized(livePersistence.collectorLock) {
        val kept = livePersistence.waiting.add(BATTERY_LEVEL, JSONObject().put("deviceId", owner).put("ts", receivedAtSec).put("pct", pct))
        livePersistence.batteryRows += BufferedBattery(owner, row, kept)
        livePersistence.batteryBankJob = ioScope.launch { flushBattery() }
    }
}

/** Offers the store every battery level it does not have yet. */
internal suspend fun WhoopClientAssembly.flushBattery() = livePersistence.storing.withLock {
    val refused = takeNamed(livePersistence.batteryRows) { it.deviceId }.filterNot { battery ->
        offerLive(livePersistence.battery, battery.deviceId, readings = 1, beats = 0) { storeBattery(battery.deviceId, battery.row) }
            .also { isStored -> if (isStored) battery.kept?.stored() }
    }
    putBack(livePersistence.batteryRows, refused)
}

private suspend fun WhoopClientAssembly.storeBattery(owner: String, row: BatteryRow): LiveRows {
    val new = repository.insert(StreamBatch(battery = listOf(row)), owner, clock = WriteClock.PHONE_RECEIPT).battery
    // The insert has told the pages already.
    return LiveRows(read = mapOf("battery" to new), new = emptyMap())
}

/** The device list has said whose readings were waiting. They go to [owner], with their own times, in front of later ones. */
internal fun WhoopClientAssembly.nameWaitingRows(waiting: String, owner: String) {
    synchronized(livePersistence.collectorLock) {
        livePersistence.liveBuffer.replaceAll { if (it.deviceId == waiting) it.copy(deviceId = owner) else it }
        livePersistence.standardReadings.replaceAll {
            if (it.deviceId == waiting) StrapReadings(owner, it.family, it.connected, it.readings) else it
        }
        livePersistence.batteryRows.replaceAll { if (it.deviceId == waiting) it.copy(deviceId = owner) else it }
    }
    offerLiveRowsAgain()
}

/** What waits in a buffer, new or refused by the store, is offered soon, also when the strap sends nothing more. */
private fun WhoopClientAssembly.offerLiveRowsAgain() {
    if (!livePersistence.retryPending.compareAndSet(false, true)) return
    ioScope.launch {
        delay(FLUSH_MAX_INTERVAL_MS)
        livePersistence.retryPending.set(false)
        flushAllLive()
    }
}

/** Offers everything that waits. */
internal suspend fun WhoopClientAssembly.flushAllLive() {
    flushLive()
    flushStandardHr()
    flushBattery()
}

/** Offers the core every reading it does not have yet. */
internal suspend fun WhoopClientAssembly.flushStandardHr() = livePersistence.storing.withLock {
    val refused = takeNamed(livePersistence.standardReadings) { it.deviceId }.filterNot { batch ->
        offerLive(livePersistence.standard, batch.deviceId, readings = batch.readings.size, beats = batch.beats) {
            CoreLiveStore.store(batch, writerAdmission)
        }.also { isStored -> if (isStored) batch.readings.forEach { it.kept?.stored() } }
    }
    putBack(livePersistence.standardReadings, refused)
}

/** Offers what an earlier start of the app left on the disk, until the core has all of it. */
internal suspend fun WhoopClientAssembly.offerLeftLiveReadings() {
    var again = LEFT_AGAIN_MS
    while (!livePersistence.storing.withLock { livePersistence.waiting.offerLeft { op, args -> storeLeft(op, args) } }) {
        delay(again)
        again = (again * 2).coerceAtMost(LEFT_AGAIN_MAX_MS)
    }
}

/**
 * A strap nobody had named yet is looked up by its address. Any other id goes to the core as it was written, also one that is
 * gone since: every write of the core asks where the rows of that id are now (`DeviceRegistryStore.idNow`).
 */
private suspend fun WhoopClientAssembly.storeLeft(op: String, args: JSONObject): Boolean = com.noop.core.runCatchingCancellable {
    val id = args.getString("deviceId")
    val registry = (context.applicationContext as? com.noop.NoopApplication)?.deviceRegistry
    val owner = if (isWaitingStrap(id)) registry?.let { ownerOfWaitingStrap(id, it.all()) } else id
    if (owner == null) return@runCatchingCancellable false
    when (op) {
        BATTERY_LEVEL ->
            storeBattery(owner, BatteryRow(args.getLong("ts"), args.getDouble("pct"), mv = null, source = BatteryProvenance.STD_2A19))
        CLOCK_READING ->
            if (!tellCoreOfClock(args.getLong("strapSec"), args.getLong("phoneSec"), owner)) return@runCatchingCancellable false
        else -> {
            val rows = CoreLiveStore.storeLeft(op, args.put("deviceId", owner), writerAdmission)
            repository.storedByCore(StreamBatch(), owner, rows.new)
        }
    }
    true
}.getOrElse {
    log("Live readings of an earlier start: the store refused them, ${it.javaClass.simpleName}; they are offered again")
    false
}

/** While storing is locked, collectors can append or name rows but cannot take a batch.
 * Freeze positions, including the length of each growing batch. Equality of readings
 * cannot distinguish a later, identical sample. Never suspend under collectorLock. */
internal suspend fun <T> WhoopClientAssembly.deletingLiveReadings(
    ids: Set<String>, address: String?, erasure: LiveWaiting.Erasure? = null, delete: suspend () -> T,
): T = livePersistence.storing.withLock {
    with(livePersistence) {
        val unnamed = address?.let(::waitingStrapId)
        fun isIts(id: String) = id in ids || id.equals(unnamed, ignoreCase = true)
        val clocks = commands.strapClock.unnamed
        val (before, retire) = synchronized(collectorLock) {
            val frames = liveBuffer.indices.reversed().filter { isIts(liveBuffer[it].deviceId) }
            val readings = standardReadings.indices.reversed().filter { isIts(standardReadings[it].deviceId) }
                .map { it to standardReadings[it].readings.size }
            val levels = batteryRows.indices.reversed().filter { isIts(batteryRows[it].deviceId) }
            val times = clocks.indices.reversed().filter { isIts(clocks[it].waiting) }
            waiting.boundary().second to {
                frames.forEach { liveBuffer.removeAt(it).frame.kept?.stored() }
                levels.forEach { batteryRows.removeAt(it).kept?.stored() }
                times.forEach { clocks.removeAt(it).kept?.stored() }
                for ((index, size) in readings) {
                    val batch = standardReadings[index].readings
                    val old = batch.subList(0, size)
                    old.forEach { it.kept?.stored() }
                    old.clear()
                    if (batch.isEmpty()) standardReadings.removeAt(index)
                }
            }
        }
        val drop = waiting.prepareDrop(before, ::isIts)
        LiveWaiting.Erasure.during(erasure, drop, { synchronized(collectorLock) { retire() } }, delete)
    }
}

/** False when [store] stored nothing. Then the caller still has what it offered, and offers it again. */
private suspend fun WhoopClientAssembly.offerLive(way: LiveWay, deviceId: String, readings: Int, beats: Int,
                                                  store: suspend () -> LiveRows): Boolean {
    try {
        val rows = store()
        // The pages hear of what is new, and the link counts it.
        addBankedLive(repository.storedByCore(StreamBatch(), deviceId, rows.new))
        way.refusals.set(0)
        val nowSec = (System.currentTimeMillis() / 1000L).toInt()
        if (com.noop.analytics.RrEmissionStats.shouldEmitLiveCensus(way.lastRowsLogSec, nowSec)) {
            way.lastRowsLogSec = nowSec
            log(liveRowsLine(way.transport, readings, rows))
        }
        return true
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        // Swallowing this made the log read like success: a store that refuses every reading, and no sign that none landed.
        val runLength = way.refusals.incrementAndGet()
        val nowMs = System.currentTimeMillis()
        if (shouldEmitLiveInsertFailure(way.lastRefusalLogMs, nowMs)) {
            way.lastRefusalLogMs = nowMs
            log(liveInsertFailedLine(
                transport = way.transport,
                throwableName = t.javaClass.simpleName,
                message = t.message,
                hrFrames = readings,
                rrFrames = beats,
                consecutiveFailures = runLength,
            ))
        }
        return false
    }
}

/** What the core made of live readings. One without skin contact is in the first number and in no other. */
internal fun liveRowsLine(transport: String, offered: Int, rows: LiveRows): String {
    fun counts(of: Map<String, Int>) = "hr=${of["hr"] ?: 0} rr=${of["rr"] ?: 0} events=${of["events"] ?: 0}"
    return "live rows transport=$transport offered=$offered read ${counts(rows.read)} new ${counts(rows.new)}"
}

/** Readings of the standard service that make a batch: the strap sends one each second, so this is [FLUSH_MAX_INTERVAL_MS]. */
internal const val STANDARD_READINGS_PER_FLUSH = 5
