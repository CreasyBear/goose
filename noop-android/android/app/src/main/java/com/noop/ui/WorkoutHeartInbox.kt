package com.noop.ui

import com.noop.core.HeartArrival
import java.util.LinkedList
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first

/** One inbox per observing ViewModel. Preserve the display's recent packet window, but keep
 * older workout candidates in arrival order until the core can judge them. Neither RR-only
 * traffic nor a paused workout should fill that backlog. */
internal class WorkoutHeartInbox(private val limit: Int = 86_400) {
    class Packet(
        val arrival: HeartArrival,
        val link: Any,
        val owner: String,
        val session: Any?,
        val ticket: Long,
    ) {
        // RR-only and paused packets still belong to the same live median, but
        // cannot become workout samples or keep an ended link alive.
        val recording: Any? get() = if (ticket != 0L) session else null
    }

    private val recent = ArrayDeque<Packet>()
    // Constant-time append even during a long stall. Cap at a day's worth of 1 Hz candidates.
    private val backlog = LinkedList<Packet>()
    private var offered = 0L
    private val processed = MutableStateFlow(0L)
    private var lost = 0L

    /** Only take snapshots and enqueue here. No core work or sample-list copies on the emitter. */
    @Synchronized fun offer(vm: AppViewModel, arrival: HeartArrival, link: Any) {
        val owner = vm.deviceId
        val workout = vm.activeWorkout.value
        val eligible = workout?.let {
            arrival.bpm != null && arrival.atMs >= it.startMs && it.endedAtMs == null &&
                it.pausedAtMs == null && (it.deviceId == null || it.deviceId == owner)
        } == true
        val ticket = when {
            !eligible -> 0L
            offered - processed.value >= limit -> {
                lost++
                0L
            }
            else -> ++offered
        }
        if (recent.size == 64) {
            val old = recent.removeFirst()
            if (old.recording != null) {
                // The chart may lose old beats under pressure. The workout needs only the rate and contact.
                backlog.addLast(Packet(old.arrival.copy(rr = emptyList()), old.link, old.owner, old.session, old.ticket))
            }
        }
        recent.addLast(Packet(arrival, link, owner, workout?.recordingId, ticket))
    }

    @Synchronized fun next(): Packet? = backlog.pollFirst() ?: recent.removeFirstOrNull()

    @Synchronized fun takeLossCount(): Long = lost.also { lost = 0 }

    fun processed(packet: Packet) {
        if (packet.ticket != 0L) processed.value = packet.ticket
    }

    @Synchronized fun hasPendingRecording(): Boolean = processed.value < offered

    /** Finish closes admission before taking this fence. A paused or ended session admits no more tickets. */
    suspend fun awaitRecording() {
        val through = synchronized(this) { offered }
        processed.first { it >= through }
    }
}
