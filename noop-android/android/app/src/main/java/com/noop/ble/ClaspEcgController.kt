package com.noop.ble

import android.content.Context
import android.database.SQLException
import android.os.SystemClock
import com.noop.core.CoreRuntime
import com.noop.core.StrapNativeSession
import com.noop.core.StrapActiveSelection
import com.noop.core.CoreEcg
import com.noop.data.mg.*
import com.noop.mgcore.*
import com.noop.protocol.Whoop5Ecg
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

internal data class ClaspStartDispatch(
    val ownerDeviceId: String,
    val linkGeneration: Int,
    val selectionEpoch: StrapActiveSelection,
    val leaseTicket: Long,
) {
    fun matches(deviceId: String, generation: Int) =
        ownerDeviceId == deviceId && linkGeneration == generation && selectionEpoch === StrapNativeSession.activeSelection
}

internal class ClaspStartSender(
    /** Pure link-state read during acceptance. The legacy bridge uses the bond sampled on the same Main turn. */
    val bondedNow: (() -> Boolean)?,
    /** False guarantees that no START was enqueued. Partial submission preserves Stop evidence. */
    val submit: (ClaspStartDispatch) -> Boolean,
)

/** Transport and UI events run on the injected BLE looper. One IO consumer orders journal writes before commit. */
internal class ClaspEcgController(
    private val context: Context, private val scope: CoroutineScope,
    private val device: () -> String, private val generation: () -> Int,
    private val latch: () -> EcgCaptureStopLatch, private val lease: CaptureTransferLease,
    private val historyTerminationUnconfirmed: () -> Boolean, private val allowed: (Boolean) -> Boolean,
    private val startSender: ClaspStartSender, private val sendStop: (Long) -> Unit,
    val archive: ClaspEcgArchive = ClaspEcgArchive(context,MgWaveIndexStore(context)),
    private val onAcquired: () -> Unit = {},
    private val bleDispatcher: CoroutineDispatcher,
) {
    constructor(
        context: Context, scope: CoroutineScope, device: () -> String, generation: () -> Int,
        latch: () -> EcgCaptureStopLatch, lease: CaptureTransferLease,
        historyTerminationUnconfirmed: () -> Boolean, allowed: (Boolean) -> Boolean,
        sendStart: () -> Unit, sendStop: (Long) -> Unit,
        archive: ClaspEcgArchive = ClaspEcgArchive(context, MgWaveIndexStore(context)), onAcquired: () -> Unit = {},
        bleDispatcher: CoroutineDispatcher,
    ) : this(context, scope, device, generation, latch, lease, historyTerminationUnconfirmed, allowed,
        ClaspStartSender(bondedNow = null) { owner ->
            if (owner.matches(device(), generation())) { sendStart(); true } else false
        }, sendStop, archive, onAcquired, bleDispatcher)

    val index get() = archive.index
    private val model = MutableStateFlow(ClaspSession())
    val state = model.asStateFlow()
    private val live = MutableStateFlow<List<Int>>(emptyList())
    val trace = live.asStateFlow()
    private val message = MutableStateFlow<String?>(null)
    val status = message.asStateFlow()
    @Volatile private var owner: JournalEntry? = null
    private var frames: Channel<ClaspEcgRawJournal.Frame>? = null
    private var admission: CaptureJournalAdmission? = null
    private var sealTask: Job? = null
    private var writer: Job? = null
    private var clock: Job? = null
    private var preparing = false
    private var stopInFlight = false
    private var lastReconnectStop: Int? = null
    private val cleaningUnsent = mutableSetOf<String>()
    private val recovering = mutableSetOf<String>()

    private fun event(event: ClaspEvent) { model.value = ClaspEcgSessionReducer.reduce(model.value,event) }
    val blocksHistory get() = model.value.blocksHistory || latch().mayBeRunning(device())

    fun reflectLatch() {
        scope.launch(bleDispatcher) { reflectLatchOnActor() }
    }

    private fun reflectLatchOnActor() {
        val id = device()
        lease.selectDevice(id)
        if (owner?.device != null && owner?.device != id) {
            sealTask?.cancel()
            sealTask = null
            admission?.seal()
            admission = null
            frames?.close()
            clock?.cancel()
            owner = null
            frames = null
            live.value = emptyList()
            model.value = ClaspSession()
        }
        if (owner == null && !preparing && id !in cleaningUnsent) {
            val persisted = latch().stateFor(id)
            if (persisted.mayBeRunning && (lease.holdsEcg(id) || lease.beginEcg(id))) {
                model.value = ClaspSession(CapturePhase.StopPending)
            } else if (model.value.blocksHistory) model.value = ClaspSession()
        }
    }

    private fun acquireRecordLease(id: String): Long? =
        if (id in cleaningUnsent || historyTerminationUnconfirmed()) null else lease.beginEcgTicket(id)?.also { onAcquired() }

    fun tryAcquireRecordLease() = acquireRecordLease(device()) != null

    fun start() {
        scope.launch(bleDispatcher) {
            if (preparing || device() in recovering || blocksHistory || model.value.phase == CapturePhase.Persisting || !allowed(true)) return@launch
            val selection = StrapNativeSession.activeSelection
            val id = device()
            val ticket = acquireRecordLease(id)
            if (ticket == null) { message.value = "History transfer in progress"; return@launch }
            val entry = JournalEntry(UUID.randomUUID().toString(),id,System.currentTimeMillis())
            val link = generation()
            val began = SystemClock.elapsedRealtime()
            preparing = true
            owner = entry
            event(ClaspEvent.Start)
            message.value = null
            live.value = emptyList()
            val stopLatch = latch()
            var dispatched = false
            try {
                withContext(Dispatchers.IO) { archive.prepare(entry) }
                fun selectedOwner() = StrapNativeSession.activeSelection === selection &&
                    (selection.id == null || selection.id == entry.device) && owner == entry && device() == entry.device
                fun eligibleOwner() = selectedOwner() && generation() == link &&
                    model.value.phase == CapturePhase.Arming && lease.holdsEcg(entry.device, ticket)
                if (!eligibleOwner() || !allowed(true)) return@launch
                val prepared = withContext(Dispatchers.IO) {
                    stopLatch.prepareStart(entry.device, entry.id, ::selectedOwner)
                }
                if (!prepared) { message.value = "Could not arm capture"; return@launch }
                if (!eligibleOwner() || !allowed(true)) return@launch
                val persisted = withContext(Dispatchers.IO) {
                    selectedOwner() && stopLatch.persistDispatchClaim(entry.device, entry.id)
                }
                // Bond and consent are sampled on this same actor turn. The gate may log on refusal.
                if (!persisted) return@launch
                val allowedOnMain = allowed(true)
                val handoff = stopLatch.claimStartForDispatch(entry.device, entry.id) { accept ->
                    synchronized(lease) {
                        CoreRuntime.withReaderScope {
                            if (!allowedOnMain || !eligibleOwner() || startSender.bondedNow?.invoke() == false) return@withReaderScope null
                            accept()
                            ClaspStartDispatch(entry.device, link, selection, ticket)
                        }
                    }
                } ?: return@launch
                try {
                    val pipe = Channel<ClaspEcgRawJournal.Frame>(64)
                    val gate = CaptureJournalAdmission(SystemClock::elapsedRealtime)
                    admission = gate
                    frames = pipe
                    writer = scope.launch(Dispatchers.IO) {
                        try {
                            val journal = archive.journal(entry)
                            for (f in pipe) if (gate.accepts) journal.append(f.receivedMs,f.raw)
                        } catch (e: java.io.IOException) {
                            withContext(bleDispatcher) { if (owner == entry) writerFailed("Journal write failed") }
                        }
                    }
                    preparing = false
                    dispatched = true // A throwing sender may already have submitted part of the burst.
                    if (!startSender.submit(handoff)) {
                        dispatched = false
                        gate.seal()
                        pipe.close()
                        admission = null
                        frames = null
                        return@launch
                    }
                } finally {
                    stopLatch.finishDispatch(entry.device, entry.id, dispatched)
                }
                clock = scope.launch(bleDispatcher) {
                    while (owner == entry && model.value.phase in setOf(CapturePhase.Arming,CapturePhase.Recording)) {
                        event(ClaspEvent.Tick(((SystemClock.elapsedRealtime()-began)/1000).toInt()))
                        if (model.value.elapsed >= 45) { stopOnActor(device(), generation(), persistedOnly = false); break }
                        delay(250)
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (owner == entry) {
                    message.value = e.message ?: "Could not arm capture"
                    if (dispatched && latch().mayBeRunning(entry.device)) { preparing = false; stopOnActor(device(), generation(), persistedOnly = false) }
                }
            } finally {
                preparing = false
                if (!dispatched) {
                    if (owner == entry) {
                        owner = null
                        model.value = ClaspSession()
                    }
                    cleaningUnsent.add(entry.device)
                    var cleared = false
                    try {
                        do {
                            cleared = withContext(Dispatchers.IO) { stopLatch.discardUnsentStart(entry.device, entry.id) }
                            if (!cleared) delay(1_000)
                        } while (!cleared)
                    } finally {
                        withContext(NonCancellable) {
                            try {
                                withContext(Dispatchers.IO) {
                                    if (!cleared) stopLatch.discardUnsentStart(entry.device, entry.id)
                                    index.journalState(entry.id,"empty")
                                }
                            } finally {
                                lease.endEcg(ticket)
                                cleaningUnsent.remove(entry.device)
                                reflectLatchOnActor()
                            }
                        }
                    }
                }
            }
        }
    }

    fun packet(raw: ByteArray, ms: Long) {
        val pipe = frames ?: return
        if (owner?.device != device() || admission?.accepts != true) return
        val packet = Whoop5Ecg.r17FromFrame(raw)?.takeIf { it.packetType == 43 } ?: return
        if (!pipe.trySend(ClaspEcgRawJournal.Frame(System.currentTimeMillis(),raw.copyOf())).isSuccess) {
            writerFailed("Journal queue full")
            return
        }
        val input = packet.event(ms)
        val step = ClaspEcgSessionReducer.windowStep(model.value.progress,input)
        event(input)
        when (step) {
            ClaspEcgSessionReducer.WindowStep.CLEAR, ClaspEcgSessionReducer.WindowStep.RESTART -> live.value = emptyList()
            ClaspEcgSessionReducer.WindowStep.SKIP -> Unit
            else -> live.value = (live.value + packet.samples).takeLast(300)
        }
        if ((packet.isInvalid || step == ClaspEcgSessionReducer.WindowStep.TERMINAL) &&
            model.value.phase in setOf(CapturePhase.Arming,CapturePhase.Recording)) stopOnActor(device(), generation(), persistedOnly = false)
    }

    private fun writerFailed(reason: String) {
        if (frames == null) return
        admission?.seal()
        frames?.close()
        frames = null
        message.value = reason
        if (model.value.phase in setOf(CapturePhase.Arming,CapturePhase.Recording)) stopOnActor(device(), generation(), persistedOnly = false)
    }

    fun sealAfterStop() {
        event(ClaspEvent.Stop)
        event(ClaspEvent.AwaitCessation)
        val gate = admission ?: return
        if (sealTask != null) return
        gate.stop()
        sealTask = scope.launch(bleDispatcher) {
            delay(5_000)
            if (admission === gate) { frames?.close(); frames = null }
        }
    }

    /** Reconnect may retry OFF once for durable evidence on this authenticated MG link. */
    fun retryPendingStopOnReconnect(id: String, link: Int): Boolean {
        if (device() != id || generation() != link || !allowed(false) || preparing || stopInFlight ||
            id in cleaningUnsent ||
            lastReconnectStop == link || !latch().hasPersistedStopPending(id)) return false
        reflectLatchOnActor()
        if (!lease.holdsEcg(id)) return false
        lastReconnectStop = link
        stopOnActor(id, link, persistedOnly = true)
        return true
    }

    fun stop() {
        scope.launch(bleDispatcher) { stopOnActor(device(), generation(), persistedOnly = false) }
    }

    private fun stopOnActor(id: String, link: Int, persistedOnly: Boolean) {
        if (id in cleaningUnsent || device() != id || generation() != link) return
        if (owner == null) reflectLatchOnActor()
        if (!lease.holdsEcg(id) || (!model.value.blocksHistory && !latch().mayBeRunning(id))) return
        sealAfterStop()
        if (preparing || stopInFlight) return
        stopInFlight = true
        scope.launch(bleDispatcher) {
            try {
                val attempt = withContext(Dispatchers.IO) {
                    if (persistedOnly) latch().retryPersistedStop(id, link) else latch().onStopRequested(id, link)
                } ?: return@launch
                if (device() == id && generation() == link && lease.holdsEcg(id) && allowed(false)) sendStop(attempt)
                else message.value = "Reconnect strap to stop"
            } finally { stopInFlight = false }
        }
    }

    fun verified(id: String) {
        if (device() != id) return
        if (model.value.blocksHistory) { event(ClaspEvent.Stop); event(ClaspEvent.AwaitCessation) }
        event(ClaspEvent.CessationVerified)
        lease.endEcg(id)
        sealTask?.cancel()
        sealTask = null
        admission = null
        frames?.close()
        frames = null
        clock?.cancel()
        val closing = writer
        writer = null
        owner = null
        recover(id,closing)
    }

    suspend fun readings() = withContext(Dispatchers.IO) {
        try {
            archive.recoverDeletions()
        } catch (e: java.io.IOException) {
            message.value = "Capture deletion pending"
        }
        com.noop.core.CoreRead.open(context)
        CoreEcg.readings()?.let { archive.visibleReadings(it) }
    }

    suspend fun delete(id: String) {
        try {
            archive.delete(id)
        } catch (e: Exception) {
            if (e !is java.io.IOException && e !is SQLException) throw e
            androidx.core.content.ContextCompat.getMainExecutor(context).execute {
                android.widget.Toast.makeText(context,"Could not finish deleting strip",android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }

    fun recoverOnOpen() {
        scope.launch(bleDispatcher) {
            reflectLatchOnActor()
            if (owner == null && !preparing && !blocksHistory) recover(device(), null)
        }
    }

    private fun recover(id: String, closing: Job?) {
        if (!recovering.add(id)) return
        scope.launch(bleDispatcher) {
            try {
                closing?.join()
                archive.recoverDeletions()
                var saved = false
                for (entry in index.unfinished(id)) {
                    if (owner == entry || latch().mayBeRunning(id)) continue
                    if (device() == id && owner == null && model.value.phase != CapturePhase.Persisting) {
                        model.value = ClaspSession(CapturePhase.Persisting)
                    }
                    try {
                        saved = withContext(Dispatchers.IO) { archive.commit(entry) } || saved
                    } catch (e: java.io.IOException) {
                        if (device() == id) message.value = e.message
                    }
                }
                if (device() == id && owner == null) event(ClaspEvent.Persisted(saved && message.value == null))
            } catch (e: Exception) {
                if (device() == id) { message.value = e.message; event(ClaspEvent.Persisted(false)) }
            } finally { recovering.remove(id) }
        }
    }
}
