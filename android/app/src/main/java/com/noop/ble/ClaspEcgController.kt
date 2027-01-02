package com.noop.ble

import android.content.Context
import android.database.SQLException
import android.os.SystemClock
import com.noop.core.CoreRuntime
import com.noop.core.StrapNativeSession
import com.noop.core.StrapActiveSelection
import com.noop.core.CoreEcg
import com.noop.core.runCatchingCancellable
import com.noop.data.mg.*
import com.noop.mgcore.*
import com.noop.protocol.Whoop5Ecg
import kotlinx.coroutines.*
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
    private val consent: () -> Boolean = { true },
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
    private data class Recording(val handoff: ClaspStartDispatch, val queue: ClaspJournalQueue, val writer: Job)
    private var recording: Recording? = null
    private var displayedDevice: String? = null
    private var sealTask: Job? = null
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
        if (displayedDevice != null && displayedDevice != id) {
            sealTask?.cancel()
            sealTask = null
            recording?.queue?.close()
            clock?.cancel()
            owner = null
            message.value = null
            live.value = emptyList()
            model.value = ClaspSession()
        }
        displayedDevice = id
        if (owner == null && !preparing && id !in cleaningUnsent) {
            val persisted = latch().stateFor(id)
            if (persisted.mayBeRunning && (lease.holdsEcg(id) || lease.beginEcg(id))) {
                model.value = ClaspSession(CapturePhase.StopPending)
            } else if (model.value.blocksHistory) model.value = ClaspSession()
        }
    }

    private fun acquireRecordLease(id: String): Long? =
        if (id in cleaningUnsent || historyTerminationUnconfirmed()) null else lease.beginEcgTicket(id)?.also { onAcquired() }

    private fun whatHasTheStrap(id: String) = when {
        id in cleaningUnsent -> "The last start is still being undone. Try again in a moment."
        lease.owner == CaptureTransferLease.Owner.IMU_SESSION -> "Motion recording in progress"
        else -> "History transfer in progress"
    }

    fun tryAcquireRecordLease() = acquireRecordLease(device()) != null

    fun start() {
        scope.launch(bleDispatcher) {
            if (preparing || device() in recovering || blocksHistory || model.value.phase == CapturePhase.Persisting || !allowed(true)) return@launch
            if (recording?.writer?.isCompleted == false) {
                message.value = "Finishing the previous ECG recording"
                return@launch
            }
            val selection = StrapNativeSession.activeSelection
            val id = device()
            val ticket = acquireRecordLease(id)
            if (ticket == null) { message.value = whatHasTheStrap(id); return@launch }
            val entry = JournalEntry(UUID.randomUUID().toString(),id,System.currentTimeMillis())
            val link = generation()
            val began = SystemClock.elapsedRealtime()
            preparing = true
            displayedDevice = id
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
                    val queue = ClaspJournalQueue(entry, CaptureJournalAdmission(SystemClock::elapsedRealtime))
                    // Register the cancellation drain before START can admit its first frame.
                    val writer = scope.launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
                        archive.write(queue)
                        queue.failure?.let { reason ->
                            withContext(bleDispatcher) {
                                if (recording?.queue === queue && owner == entry && device() == entry.device) writerFailed(reason)
                            }
                        }
                    }
                    // Registration runs undispatched. Never send START without a reserved FIFO.
                    if (!queue.accepts) {
                        message.value = queue.failure
                        return@launch
                    }
                    recording = Recording(handoff, queue, writer)
                    preparing = false
                    dispatched = true // A throwing sender may already have submitted part of the burst.
                    if (!startSender.submit(handoff)) {
                        dispatched = false
                        queue.close()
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
        val capture = recording ?: return
        val queue = capture.queue
        if (owner != queue.entry || !queue.accepts) return
        if (!capture.writer.isActive || !capture.handoff.matches(device(), generation()) ||
            !lease.holdsEcg(queue.entry.device, capture.handoff.leaseTicket)) {
            queue.close()
            return
        }
        if (!consent()) {
            queue.close()
            if (model.value.phase in setOf(CapturePhase.Arming, CapturePhase.Recording))
                stopOnActor(device(), generation(), persistedOnly = false)
            return
        }
        val packet = Whoop5Ecg.r17FromFrame(raw)?.takeIf { it.packetType == 43 } ?: return
        if (!queue.offer(System.currentTimeMillis(), raw)) {
            queue.failure?.let(::writerFailed)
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
        if (step == ClaspEcgSessionReducer.WindowStep.TERMINAL) queue.close()
        if ((packet.isInvalid || step == ClaspEcgSessionReducer.WindowStep.TERMINAL) &&
            model.value.phase in setOf(CapturePhase.Arming,CapturePhase.Recording)) stopOnActor(device(), generation(), persistedOnly = false)
    }

    private fun writerFailed(reason: String) {
        message.value = reason
        if (model.value.phase in setOf(CapturePhase.Arming,CapturePhase.Recording)) stopOnActor(device(), generation(), persistedOnly = false)
    }

    fun sealAfterStop() {
        event(ClaspEvent.Stop)
        event(ClaspEvent.AwaitCessation)
        val queue = recording?.queue?.takeIf { it.entry == owner && it.accepts } ?: return
        if (sealTask != null) return
        queue.stop()
        sealTask = scope.launch(bleDispatcher) {
            delay(5_000)
            queue.close()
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
        if (displayedDevice != id) reflectLatchOnActor()
        if (model.value.blocksHistory) { event(ClaspEvent.Stop); event(ClaspEvent.AwaitCessation) }
        event(ClaspEvent.CessationVerified)
        lease.endEcg(id)
        sealTask?.cancel()
        sealTask = null
        recording?.queue?.close()
        clock?.cancel()
        val recorded = owner?.id
        owner = null
        recover(id,recorded)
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

    /** Deletes a strip at once. Its Undo ([com.noop.core.CoreUndo]), or null when it could not be deleted, which this says itself. */
    suspend fun delete(id: String): com.noop.biohack.UndoableOperation? {
        try {
            archive.delete(id)
            // The newest of its kind is this one.
            return com.noop.core.runCatchingCancellable {
                com.noop.core.CoreUndo.all().firstOrNull { it.kind == "recording.deleted" }
            }.getOrNull()
        } catch (e: Exception) {
            if (e !is java.io.IOException && e !is SQLException) throw e
            androidx.core.content.ContextCompat.getMainExecutor(context).execute {
                android.widget.Toast.makeText(context,"Could not finish deleting strip",android.widget.Toast.LENGTH_LONG).show()
            }
            return null
        }
    }

    fun recoverOnOpen() {
        scope.launch(bleDispatcher) {
            reflectLatchOnActor()
            if (owner == null && !preparing && !blocksHistory) recover(device(), null)
        }
        scope.launch(Dispatchers.IO) { runCatchingCancellable { archive.compareAll() } }
    }

    /** [recorded] is the strip of the capture that just ended. What becomes of an earlier one says nothing about it. */
    private fun recover(id: String, recorded: String?) {
        if (!recovering.add(id)) return
        val closing = recording?.takeIf { it.queue.entry.device == id }
        scope.launch(bleDispatcher) {
            try {
                closing?.writer?.join()
                if (recording === closing) recording = null
                archive.recoverDeletions()
                var saved = false
                var isFoundAgain = false
                var hasEarlierFailed = false
                // Only what broke this capture, or fails now, speaks against the strip: the message on the page can be
                // that of an earlier try.
                var failure = closing?.queue?.failure
                for (entry in index.unfinished(id)) {
                    if (owner == entry || latch().mayBeRunning(id)) continue
                    // Verification can resume a refused write. An ingress failure (e.g. the
                    // size limit) still cannot be repaired by replaying the accepted prefix.
                    if (closing != null && entry.id == closing.queue.entry.id && closing.queue.failure != null) {
                        if (closing.queue.ingressFailure != null) continue
                        failure = null
                    }
                    if (device() == id && owner == null && model.value.phase != CapturePhase.Persisting) {
                        model.value = ClaspSession(CapturePhase.Persisting)
                    }
                    val isEarlier = recorded != null && entry.id != recorded
                    try {
                        val isSaved = withContext(Dispatchers.IO) { archive.commit(entry) }
                        if (!isEarlier) saved = isSaved || saved
                        isFoundAgain = (isSaved && entry.isFoundAgain) || isFoundAgain
                    } catch (e: java.io.IOException) {
                        if (isEarlier) hasEarlierFailed = true else if (failure == null) failure = e.message ?: "Could not save strip"
                    }
                }
                if (device() == id && owner == null) {
                    if (saved || failure != null || hasEarlierFailed) message.value = when {
                        failure != null -> failure
                        hasEarlierFailed -> "An earlier strip could not be saved. Its recording is still on this phone."
                        isFoundAgain -> "A strip that was not saved was found again and is saved now."
                        else -> null
                    }
                    event(ClaspEvent.Persisted(saved && failure == null))
                }
            } catch (e: Exception) {
                if (device() == id && owner == null) { message.value = e.message; event(ClaspEvent.Persisted(false)) }
            } finally { recovering.remove(id) }
        }
    }
}
