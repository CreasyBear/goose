package com.noop.data.mg

import com.noop.mgcore.ClaspEcgSessionReducer
import com.noop.mgcore.ClaspEcgSessionReducer.WindowStep
import com.noop.mgcore.ClaspEvent
import com.noop.protocol.LabradorR17
import java.io.IOException

internal fun LabradorR17.event(ms: Long) =
    ClaspEvent.Packet(ms, samples.size, presence, progress.raw, flags.currentStateOne, isTerminal)

internal data class ReadingSlot(val sequence: Long, val packet: LabradorR17?, val offset: Int)
internal data class ClaspReadingWindow(val startMs: Long, val endMs: Long, val terminal: LabradorR17,
                                      val interruptions: Int, val slots: List<ReadingSlot>) {
    fun samples(): List<Int?> = buildList {
        for (slot in slots) {
            repeat(slot.offset-size) { add(null) }
            addAll(slot.packet?.samples.orEmpty())
        }
        repeat(slots.last().offset+100-size) { add(null) }
    }

    companion object {
        fun select(frames: List<Pair<Long,LabradorR17>>): ClaspReadingWindow? {
            val accepted = mutableListOf<Pair<Long,LabradorR17>>()
            var interruptions = 0
            for ((ms, p) in frames) {
                val previous = accepted.lastOrNull()?.second
                if (p.isInvalid && previous != null) return null
                when (ClaspEcgSessionReducer.windowStep(previous?.progress?.raw, p.event(ms))) {
                    WindowStep.CLEAR -> {
                        if (accepted.isNotEmpty()) interruptions++
                        accepted.clear()
                    }
                    WindowStep.RESTART -> accepted.clear()
                    WindowStep.SKIP -> Unit
                    WindowStep.SAMPLE -> if (p.sequence != previous?.sequence || p.progress.raw != previous.progress.raw) {
                        accepted.add(ms to p)
                    }
                    WindowStep.TERMINAL -> {
                        if (p.samples.isNotEmpty() && p.sequence != previous?.sequence) accepted.add(ms to p)
                        if (accepted.isEmpty()) return null
                        val slots = mutableListOf<ReadingSlot>()
                        val first = accepted.first().second
                        for ((_, packet) in accepted) {
                            val ticks = (packet.strapSeconds-first.strapSeconds)*32768 + packet.subseconds-first.subseconds
                            val sampleIndex = (ticks*100 + 16384)/32768
                            if (packet.subseconds !in 0 until 32768 || sampleIndex !in 0..12000L)
                                throw IOException("R17 window exceeds capture time bounds")
                            val prior = slots.lastOrNull()
                            if (prior != null) {
                                val distance = sampleIndex-prior.offset
                                if (distance < prior.packet!!.samples.size)
                                    throw IOException("Discontinuous R17 strap clock")
                                for (i in 1 until distance.toInt()/100)
                                    slots.add(ReadingSlot((prior.sequence+i) and 0xffffffffL,null,prior.offset+100*i))
                            }
                            slots.add(ReadingSlot(packet.sequence,packet,sampleIndex.toInt()))
                        }
                        return ClaspReadingWindow(accepted.first().first, ms, p, interruptions, slots)
                    }
                }
            }
            return null
        }
    }
}
