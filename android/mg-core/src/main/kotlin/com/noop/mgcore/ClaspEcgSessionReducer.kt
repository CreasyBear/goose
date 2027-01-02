package com.noop.mgcore

enum class CapturePhase { Idle, Arming, Recording, Stopping, StopPending, Persisting, Completed, Failed }

data class ContactLoss(val fromMs: Long, val untilMs: Long? = null)

data class ClaspSession(val phase: CapturePhase = CapturePhase.Idle, val elapsed: Int = 0,
                        val packets: Int = 0, val samples: Int = 0, val contact: Boolean? = null,
                        val progress: Int? = null, val contactLoss: List<ContactLoss> = emptyList(), val lastPacketMs: Long? = null, val cadenceMs: Long? = null) {
    val losses get() = contactLoss.size
    val blocksHistory get() = phase in setOf(CapturePhase.Arming, CapturePhase.Recording, CapturePhase.Stopping, CapturePhase.StopPending)
    val pill: String? get() = when (phase) {
        CapturePhase.Arming, CapturePhase.Recording -> "ECG · ${elapsed/60}:${(elapsed%60).toString().padStart(2,'0')}"
        CapturePhase.Stopping, CapturePhase.StopPending -> "ECG STOP PENDING"
        else -> null
    }
}

sealed interface ClaspEvent {
    data object Start : ClaspEvent
    data class Packet(val ms: Long, val count: Int, val contact: Boolean, val progress: Int,
                      val stateOne: Boolean = true, val terminal: Boolean = false) : ClaspEvent
    data class Tick(val seconds: Int) : ClaspEvent
    data object Stop : ClaspEvent
    data object AwaitCessation : ClaspEvent
    data object CessationVerified : ClaspEvent
    data class Persisted(val success: Boolean) : ClaspEvent
}

data class ClaspCommand(val opcode: Int, val argument: Int)
object ClaspEcgSessionReducer {
    val startCommands get() = listOf(ClaspCommand(139,1), ClaspCommand(125,1), ClaspCommand(20,0), ClaspCommand(124,2))
    val stopCommands get() = listOf(ClaspCommand(124,1), ClaspCommand(125,0), ClaspCommand(139,0))

    enum class WindowStep { SKIP, CLEAR, RESTART, SAMPLE, TERMINAL }

    fun windowStep(previous: Int?, p: ClaspEvent.Packet): WindowStep = when {
        !p.contact || p.progress !in 1..100 || (previous != null && p.progress < previous) -> WindowStep.CLEAR
        p.terminal && (previous != null || p.count > 0) -> WindowStep.TERMINAL
        previous != null && !p.stateOne -> WindowStep.RESTART
        p.count == 0 -> WindowStep.SKIP
        else -> WindowStep.SAMPLE
    }

    fun reduce(s: ClaspSession, event: ClaspEvent): ClaspSession = when (event) {
        ClaspEvent.Start -> if (!s.blocksHistory && s.phase != CapturePhase.Persisting) ClaspSession(CapturePhase.Arming) else s
        is ClaspEvent.Packet -> if (!s.blocksHistory) s else {
            val step = windowStep(s.progress, event)
            val clear = step == WindowStep.CLEAR || step == WindowStep.RESTART
            val sample = event.count > 0 && step in setOf(WindowStep.SAMPLE, WindowStep.TERMINAL)
            s.copy(phase = when {
                clear && s.phase == CapturePhase.Recording -> CapturePhase.Arming
                sample && s.phase == CapturePhase.Arming -> CapturePhase.Recording
                else -> s.phase
            }, progress = when { clear -> null; sample -> event.progress; else -> s.progress },
                packets = if (clear) 0 else s.packets + if (sample) 1 else 0,
                samples = if (clear) 0 else s.samples + if (sample) event.count else 0,
                contact = event.contact, contactLoss = when {
                    step == WindowStep.CLEAR && s.progress != null -> s.contactLoss + ContactLoss(event.ms)
                    sample && s.contactLoss.lastOrNull()?.let { it.untilMs == null } == true ->
                        s.contactLoss.dropLast(1) + s.contactLoss.last().copy(untilMs = event.ms)
                    else -> s.contactLoss
                }, lastPacketMs = event.ms, cadenceMs = s.lastPacketMs?.let { event.ms-it })
        }
        is ClaspEvent.Tick -> if (s.blocksHistory) s.copy(elapsed = maxOf(s.elapsed,event.seconds)) else s
        ClaspEvent.Stop -> if (s.blocksHistory) s.copy(phase = CapturePhase.Stopping) else s
        ClaspEvent.AwaitCessation -> if (s.phase == CapturePhase.Stopping) s.copy(phase = CapturePhase.StopPending) else s
        ClaspEvent.CessationVerified -> if (s.phase == CapturePhase.StopPending) s.copy(phase = CapturePhase.Persisting) else s
        is ClaspEvent.Persisted -> if (s.phase == CapturePhase.Persisting) s.copy(phase =
            if (event.success) CapturePhase.Completed else CapturePhase.Failed) else s
    }
}
