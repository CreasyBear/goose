package com.noop.ble

import android.content.Context
import android.os.BatteryManager
import android.os.SystemClock
import android.util.Log
import com.noop.data.mg.*
import com.noop.mgcore.*
import com.noop.protocol.DeviceFamily
import com.noop.protocol.Framing
import com.noop.protocol.Whoop5RawImu
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal data class ImuDisplay(val active: Boolean = false, val pending: Boolean = false, val elapsed: Long = 0,
    val received: Int = 0, val dropped: Int = 0, val reading: ImuReading = ImuReading.NONE,
    val note: String? = null,
    /** The recording is open and its start went out: a marker has a place to go. */
    val canMark: Boolean = false)

/**
 * The single owner of the strap's 100 Hz IMU producer. A native session and the legacy Test Centre or
 * donation capture take the same lease, send ON (81/106) and OFF (82/106) under its owner token, and leave only
 * through the same verified stop. Every entry point runs on the BLE main looper.
 *
 * Each native session has its own crash record, on disk before its ON pair and through RECORDING and
 * STOP_PENDING. It is removed only after its stop has committed, and only while it is still the record on disk.
 *
 * [fence] is true while no ECG capture or history transfer excludes IMU. [nativeLink] and [legacyLink] are
 * the link each kind of capture needs. [changed] follows every change of activity.
 */
internal class ImuSessionController(context: Context, private val scope: CoroutineScope, index: MgWaveIndexStore,
    private val prefs: PuffinExperiment, private val lease: CaptureTransferLease,
    private val device: () -> String, private val link: () -> Int, private val fence: () -> Boolean,
    private val nativeLink: () -> Boolean, private val legacyLink: () -> Boolean, private val strapPct: () -> Int?,
    private val changed: () -> Unit, private val legacyStatus: (Boolean, String) -> Unit,
    private val onStopLink: (String, () -> Boolean) -> Boolean,
    private val onStopConfirmed: (String, Int) -> Unit = { _, _ -> },
    private val onAcquired: () -> Unit = {},
    private val rawWorld: RawRecordingWorld = RawRecordingWorld(),
    private val bleDispatcher: CoroutineDispatcher,
    private val send: (Long, Long, Int, ByteArray) -> Boolean) {
    val archive = ImuArchive({ File(context.filesDir,"imu-capture") },index)
    private val recovery = scope.async(Dispatchers.IO) {
        // A failure stays with its own recording. What fails for all of them fails each later call by itself, not this gate.
        try {
            archive.recover()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.w("ImuSession","IMU archive recovery did not run",e)
        }
        Unit
    }
    private val battery = context.getSystemService(BatteryManager::class.java)
    private val freeSpace = { context.filesDir.usableSpace }
    val deviceKey get() = device()
    val changes = MutableStateFlow(0)
    /** The crash record of the native session that owns the producer, from its start until its release. */
    private var record: String? = prefs.imuStopOwner?.takeIf { it.isNotBlank() }
    private val display = MutableStateFlow(ImuDisplay(pending=record != null))
    val state = display.asStateFlow()
    val blocks get() = owner == device() && (latch.imuMayBeRunning || display.value.pending)
    val canDispatchStart get() = display.value.active && !display.value.pending && owner == device() &&
        runLink == link() && fence() && if (legacy != null) legacyLink() else prefs.imuEnabled && nativeLink()
    val latch = ImuCaptureStopLatch(record != null)
    @Volatile private var owner: String? = record?.let(::strapOf)
    /** The recording that none of the captures here asked for. */
    val unasked = UnaskedRawStop(scope, bleDispatcher, link, free = { owner != device() },
        carries = { legacyLink() && fence() && lease.owner == null }, world = rawWorld,
        nowSec = { com.noop.domain.GooseSessionClocks.current().nowSec() }, send = send)
    // A stop recovered from a crash owns the link from the first moment, before any transfer can ask.
    private var token: Long? = owner?.takeIf { it == device() }?.let(lease::beginImu)
    val ownerToken get() = token
    private var legacy: String? = null
    private var runLink = 0
    private var began = 0L
    private var session: String? = null
    private var ticker: Job? = null
    private var replayGeneration: Int? = null
    val pendingOwner get() = owner?.takeIf { it == device() && record != null && display.value.pending }

    /** On the BLE looper after publication. A restored token cannot authorize earlier queued writes. */
    fun onDeviceSelected(selected: String) {
        if (selected != device()) return
        val restored = lease.selectForImu(selected, owner, token)
        if (restored != token) {
            stopPoll?.cancel()
            stopPoll = null
            stopAttempt++
            token = restored
        }
        if (owner != null && owner != selected && display.value.active) stopOnActor("Capture interrupted")
    }

    fun secureLinkReady() {
        val strap = pendingOwner ?: return
        if (strap != device() || record != readOwner() || !nativeLink() || replayGeneration == link()) return
        onDeviceSelected(strap)
        if (token == null) return
        replayGeneration = link()
        stopOnActor("Confirming pending stop")
    }

    private var stopPoll: Job? = null
    /** The next ask, while the strap has not confirmed the last one. A tap on Stop comes before it. */
    private var stopAgain: Job? = null
    private var preparing = false
    private var writer: Job? = null
    @Volatile private var partial = false
    private val markers = mutableSetOf<Job>()
    private var instrument = ImuInstrument(0)
    private val received = AtomicInteger()
    private val dropped = AtomicInteger()
    private val seen = ConcurrentHashMap.newKeySet<Long>()
    private val queued = ConcurrentHashMap.newKeySet<Long>()
    private data class Frame(val second: Long, val wall: Long, val arrival: Long, val columns: ShortArray)
    @Volatile private var frames: Channel<Frame>? = null
    /**
     * Every write and removal of the crash record takes its turn under this lock, and a removal reads the
     * record on disk under it first. A new session's record and an earlier stop's removal never interleave.
     */
    private val ownerIoMutex = Mutex()
    internal var readOwner: () -> String? = { prefs.imuStopOwner }
    internal var persistOwner: (String?) -> Boolean = prefs::persistImuOwner
    /** Runs before a removal asks for [ownerIoMutex]. Tests delay the removal here. */
    internal var beforeOwnerClearQueues: () -> Unit = {}
    /** Runs under [ownerIoMutex] ahead of the removal's read. Tests hold the lock here. */
    internal var beforeOwnerClear: () -> Unit = {}
    /** The removal that followed the latest committed native stop. Completes whether it wrote or stood down. */
    @Volatile internal var ownerClear: Job? = null
        private set
    internal fun producerBelongsTo(device: String) = owner == device

    internal suspend fun migrateVerifiedIdentity(
        old: String, new: String, moveMarker: Boolean = true, moveProducer: Boolean = true,
    ): Boolean = ownerIoMutex.withLock {
        val persisted = readOwner()
        val migrated = persisted?.takeIf { moveMarker && strapOf(it) == old }?.let { new + it.removePrefix(old) }
        if (migrated != null && !persistOwner(migrated)) return@withLock false
        if (!moveProducer || owner != old) return@withLock true
        withContext(bleDispatcher) {
            if (owner == old) {
                owner = new
                record = record?.let { new + it.removePrefix(old) }
            }
        }
        true
    }

    private suspend fun saveOwner(written: String) =
        withContext(Dispatchers.IO) { ownerIoMutex.withLock { persistOwner(written) } }
    /**
     * Runs only after [expectedRecord]'s stop has committed. It removes the record on disk only while that record
     * is still [expectedRecord], so it never removes a newer session's. Until it writes, a process that dies
     * restarts in STOP_PENDING holding the lease.
     */
    private fun clearOwnerIfMatching(expectedRecord: String) {
        ownerClear = scope.launch(Dispatchers.IO) {
            beforeOwnerClearQueues()
            ownerIoMutex.withLock {
                beforeOwnerClear()
                if (readOwner() == expectedRecord && !persistOwner(null))
                    Log.w("ImuSession","IMU stop record not erased; next launch reopens the stop")
            }
        }
    }
    /** Stamps the OFF writes of one stop attempt. A later attempt retires those still queued. */
    private var stopAttempt = 0L
    private fun show(note: String) = display.update { it.copy(note=note) }
    private fun linked(strap: String) = strap == device() && if (legacy != null) legacyLink() else nativeLink() && onStopLink(strap) { true }
    private fun write(op: Int, body: ByteArray, attempt: Long = 0) = token?.let { send(it,attempt,op,body) } == true

    suspend fun entries() : List<ImuEntry> { recovery.await(); return archive.list(device()) }

    private fun acquire(consent: Boolean, linkReady: Boolean): Long? =
        // There is one durable producer record. Keep a suspended strap's record until Stop commits.
        if (owner != null || preparing || writer?.isCompleted == false || !consent || !linkReady || !fence()) null
        else lease.beginImu(device())?.also { onAcquired() }

    fun start(minutes: Int) {
        require(minutes in ImuSafety.minutes)
        scope.launch(bleDispatcher) {
            val held = acquire(prefs.imuEnabled,nativeLink()) ?: run { show("Capture unavailable on this link"); return@launch }
            val id = UUID.randomUUID().toString()
            val strap = device()
            val written = "$strap$RECORD_SEPARATOR$id"
            runLink = link(); owner = strap; token = held; legacy = null; session = id; preparing = true; partial = false
            record = written
            began = SystemClock.elapsedRealtime()
            instrument = ImuInstrument(began); received.set(0); dropped.set(0); seen.clear(); queued.clear()
            latch.arm()
            display.value = ImuDisplay(active=true)
            changed()
            try {
                recovery.await()
                val reason = safety(0,minutes)
                if (reason != null) { clearUnarmed(strap,reason); return@launch }
                val payload = archive.open(id,strap,System.currentTimeMillis())
                val pipe = Channel<Frame>(32)
                frames = pipe
                writer = scope.launch(Dispatchers.IO) {
                    var failed = false
                    try {
                        payload.use {
                            for (frame in pipe) {
                                it.append(frame.second,frame.wall,frame.columns)
                                instrument.frame(frame.arrival,frame.second,frame.columns)
                            }
                        }
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        failed = true
                        withContext(bleDispatcher) { stopOnActor("Recording interrupted") }
                    } finally {
                        pipe.close()
                        withContext(bleDispatcher) { markers.toList().joinAll(); markers.clear() }
                        try { archive.seal(id,dropped.get(),failed || partial) }
                        catch (e: Exception) {
                            if (e is CancellationException) throw e
                            show("Seal failed · reopen to recover")
                        }
                        changes.update { it+1 }
                    }
                }
                if (!canDispatchStart) { clearUnarmed(strap,"Start cancelled"); return@launch }
                check(saveOwner(written))
                preparing = false
                if (!canDispatchStart || !write(81,byteArrayOf(1)) || !write(106,byteArrayOf(1,1))) {
                    stopOnActor("Start interrupted"); return@launch
                }
                latch.recording()
                display.update { it.copy(canMark=true) }
                ticker = scope.launch(bleDispatcher) {
                    var savedDrops = 0
                    while (isActive && display.value.active && !display.value.pending) {
                        val now = SystemClock.elapsedRealtime()
                        val elapsed = (now-began)/1000
                        display.update { it.copy(elapsed=elapsed,received=received.get(),dropped=dropped.get(),reading=instrument.read(now)) }
                        val cause = try {
                            val losses = dropped.get()
                            if (losses != savedDrops) {
                                archive.checkpoint(id,losses)
                                savedDrops = losses
                            }
                            if (!canDispatchStart) "Capture interrupted" else safety(elapsed,minutes)
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            "Recording interrupted"
                        }
                        if (cause != null) { stopOnActor(cause); break }
                        delay(1000)
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                preparing = false
                if (prefs.imuStopOwner == written) stopOnActor("Capture interrupted") else clearUnarmed(strap,"Could not open recording")
            } finally { preparing = false }
        }
    }

    /**
     * Test Centre and donation capture. True while [id] owns the lease with its ON pair queued on this link.
     * The same id on a new link re-arms the producer under the lease it never gave up.
     */
    fun startLegacy(id: String, wanted: () -> Boolean = { true }): Boolean {
        val strap = device()
        // A caller that ended while this request waited for the looper takes no lease and writes nothing.
        if (!wanted()) return false
        if (legacy == id && owner == strap && latch.phase == ImuPhase.RECORDING) {
            if (!lease.holdsImu(strap, token)) return false
            if (runLink == link()) return true
            if (!legacyLink() || !fence()) return false
            runLink = link()
        } else {
            val held = acquire(true,legacyLink()) ?: return false
            runLink = link(); owner = strap; token = held; legacy = id
            latch.arm()
            display.value = ImuDisplay(active=true,note="Test Centre capture")
            changed()
        }
        // Opcode 106 alone acknowledges without starting the producer, so the pair goes in this order.
        if (!canDispatchStart || !write(81,byteArrayOf(1))) {
            if (latch.phase == ImuPhase.ARMING) clearUnarmed(strap,"Start refused") else stopOnActor("Start interrupted")
            return false
        }
        if (!write(106,byteArrayOf(1,1))) { stopOnActor("Start interrupted"); return false }
        if (latch.phase == ImuPhase.ARMING) latch.recording()
        legacyStatus(true,"IMU requested; waiting for packets")
        return true
    }

    /** A caller whose start never took the lease owns nothing here, so its stop writes nothing. */
    fun stopLegacy(id: String) { if (legacy == id) stopOnActor("Stopping; waiting for strap confirmation") }

    private suspend fun safety(elapsed: Long, minutes: Int) = withContext(Dispatchers.IO) {
        ImuSafety.reason(elapsed,minutes,strapPct(),battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY),freeSpace())
    }
    private fun clearUnarmed(strap: String, reason: String) {
        frames?.close(); frames = null
        latch.cancelBeforeWire(); release(strap,reason)
    }
    /** The only exit from ownership. The lease, the owner and the live figures leave together. */
    private fun release(strap: String, note: String) {
        lease.endImu(strap,token); owner = null; token = null; session = null; record = null
        if (legacy != null) legacyStatus(false,note)
        legacy = null
        unasked.captureEnded()
        display.update { it.copy(active=false,pending=false,reading=ImuReading.NONE,note=note,canMark=false) }
        changed()
    }

    fun packet(raw: ByteArray, now: Long) {
        if (raw.size != Whoop5RawImu.bufferLength || raw[8].toInt() !in setOf(43,51) || !Whoop5RawImu.hasShape(raw)) return
        unasked.packet((0..3).sumOf { (raw[15+it].toLong() and 255) shl (it*8) }, now)
        if (!blocks || owner != device()) return
        latch.packet(link(), now)
        val pipe = frames ?: return
        val columns = Whoop5RawImu.rawColumns(raw) ?: return
        val second = (0..3).sumOf { (raw[15+it].toLong() and 255) shl (it*8) }
        // A retransmitted strap second is neither new samples nor a new row. One the full writer turned
        // away may still be written from a retransmit, and is counted as received and as dropped once.
        val fresh = seen.add(second)
        if (fresh) { received.incrementAndGet(); instrument.received(now) }
        if (!queued.add(second)) return
        if (!pipe.trySend(Frame(second,System.currentTimeMillis(),now,columns)).isSuccess) {
            queued.remove(second)
            if (fresh) dropped.incrementAndGet()
        }
    }

    fun marker(kind: Manoeuvre) {
        scope.launch(bleDispatcher) {
            val id = session
            if (id == null || !display.value.canMark || !display.value.active || display.value.pending) {
                show("Marker was not saved")
                return@launch
            }
            val elapsed = SystemClock.elapsedRealtime() - began
            val job = scope.launch(bleDispatcher) {
                try { archive.mark(id, elapsed, kind); show("${kind.name} marked") }
                catch (e: Exception) { if (e is CancellationException) throw e; show("Marker was not saved") }
            }
            markers.removeAll { it.isCompleted }
            markers.add(job)
        }
    }

    /**
     * Each attempt waits [STOP_WAIT_MS] for both OFF replies and a quiet link. Taps during that wait join the
     * attempt in flight. A later attempt keeps the replies already held and sends only what is still owed.
     */
    fun stop(reason: String = "Stop requested") {
        scope.launch(bleDispatcher) { stopOnActor(reason) }
    }

    private fun stopOnActor(reason: String = "Stop requested") {
        val strap = owner ?: return
        if (strap == device()) onDeviceSelected(strap)
        partial = partial || reason == "Capture interrupted" || reason == "Recording interrupted"
        if (display.value.pending && stopPoll?.isActive == true) { show("Stop in progress"); return }
        latch.pending()
        display.update { it.copy(active=false,pending=true,note=reason,received=received.get(),dropped=dropped.get(),
            reading=ImuReading.NONE) }
        if (legacy != null) legacyStatus(false,reason)
        frames?.close(); frames = null
        changed()
        if (preparing) return
        ticker?.cancel()
        if (!linked(strap)) { linkLost(strap); return }
        if (token == null) { show("Transfer in progress · retry Stop"); return }
        val generation = link()
        val held = token
        val attempt = ++stopAttempt
        stopAgain?.cancel()
        for (op in latch.stop(generation)) write(op,if (op == 82) byteArrayOf(1) else byteArrayOf(1,0),attempt)
        stopPoll = scope.launch(bleDispatcher) {
            val deadline = SystemClock.elapsedRealtime()+STOP_WAIT_MS
            fun current() = owner == strap && token == held
            while (isActive && current() && linked(strap) && link() == generation && SystemClock.elapsedRealtime() < deadline) {
                delay(250)
                if (!current() || !linked(strap) || link() != generation) break
                val receipt = latch.verified(generation,SystemClock.elapsedRealtime()) ?: continue
                // Cessation commits here, on the looper, with the crash record untouched. Nothing before
                // this line erases it, and nothing after this line can take the commit back.
                val confirmed = if (legacy != null) latch.commit(receipt) else onStopLink(strap) { latch.commit(receipt) }
                if (!confirmed) continue
                val committed = record
                release(strap,if (legacy == null) "Stop confirmed" else "Stopped; accepting history repair")
                if (committed != null) {
                    clearOwnerIfMatching(committed)
                    onStopConfirmed(strap, generation)
                }
                return@launch
            }
            if (!current() || !display.value.pending) return@launch
            if (!linked(strap) || link() != generation) { linkLost(strap); return@launch }
            // A strap can refuse several times before it stops, and until it has, the capture holds the sync back.
            show("Stop not confirmed · tap Stop to retry")
            rawWorld.log("Raw recording: the strap did not confirm the stop. It is asked again in ${STOP_AGAIN_MS / 60_000} min")
            stopAgain = scope.launch(bleDispatcher) {
                delay(STOP_AGAIN_MS)
                if (current() && display.value.pending && linked(strap) && link() == generation) stopOnActor("Asking the strap again to stop")
            }
        }
    }
    /** A legacy capture holds no crash record, and its producer does not outlive the link that carried it. */
    private fun linkLost(strap: String) {
        if (legacy == null) { show("Reconnect recording strap to stop"); return }
        latch.abandon(); release(strap,"Stopped; link reset")
    }
    /** The client reports each link reset and each new link. */
    fun linkChanged(up: Boolean) {
        stopPoll?.cancel()
        stopPoll = null
        stopAttempt++
        val strap = owner ?: return
        when {
            !display.value.pending -> if (legacy != null && !up) legacyStatus(true,"Link lost; capture re-arms on reconnect")
            // Another strap than the one that records has come: that says nothing about the stop.
            legacy != null || !up || strap != device() -> linkLost(strap)
            else -> show("Strap reconnected · tap Stop to confirm")
        }
    }

    /**
     * Queue-drain recheck for every IMU write. Token 0 carries no authority. An OFF from a stop attempt that a retry replaced is dropped.
     */
    fun mayDispatch(writeToken: Long, attempt: Long, off: Boolean) = when {
        writeToken == 0L -> false
        writeToken == UnaskedRawStop.TOKEN -> off && unasked.mayDispatch(attempt)
        writeToken != token || owner?.let { it == device() && lease.holdsImu(it,writeToken) } != true -> false
        attempt != 0L -> attempt == stopAttempt && owner?.let(::linked) == true
        else -> off || canDispatchStart
    }
    fun accepted(writeToken: Long, gen: Int, op: Int, seq: Int) {
        if (writeToken == UnaskedRawStop.TOKEN) unasked.accepted(gen,op,seq)
        else if (writeToken == token && owner == device()) latch.dispatched(gen,op,seq)
    }
    fun reply(frame: ByteArray, now: Long) {
        // The status byte must lie inside the CRC-excluded payload. A short envelope has none, and the byte at
        // its offset is the first byte of the CRC trailer.
        if (Framing.payloadLimit(frame,DeviceFamily.WHOOP5) <= 12) return
        val op = frame[10].toInt() and 255
        val seq = frame[11].toInt() and 255
        unasked.reply(op,seq,frame[12].toInt() and 255,now)
        if (!display.value.pending || owner?.let(::linked) != true) return
        latch.reply(link(),op,seq,frame[12].toInt()==1,now)
    }

    companion object {
        const val STOP_WAIT_MS = 10_000L
        const val STOP_AGAIN_MS = 60_000L
        private const val RECORD_SEPARATOR = '#'
        private const val SESSION_ID_LENGTH = 36
        /** The strap a crash record names. A record from before records carried a session id is the strap. */
        internal fun strapOf(record: String): String {
            val cut = record.length-SESSION_ID_LENGTH-1
            val session = record.takeLast(SESSION_ID_LENGTH)
            val suffixed = cut > 0 && record[cut] == RECORD_SEPARATOR &&
                runCatching { UUID.fromString(session).toString() == session }.getOrDefault(false)
            return if (suffixed) record.substring(0,cut) else record
        }
    }
}
