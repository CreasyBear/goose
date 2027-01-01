package com.noop.ble

import com.noop.ble.clock.LinkClock
import com.noop.ble.link.LinkController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UnbondedProbeStateMachineTest {

    @Test
    fun `initial state is clean and reset clears all per-link flags`() {
        val s0 = UnbondedProbeState()
        assertFalse(s0.startedThisLink)
        assertFalse(s0.skipLogged)
        assertEquals(0, s0.deferrals)
        assertFalse(s0.subscribing)
        assertEquals(0, s0.subscribedCount)
        assertFalse(s0.awaitingReply)
        assertEquals(0L, s0.askedAtMs)
        assertEquals(ProbeEvidence.NONE, s0.evidence)

        val mutated = listOf(
            UnbondedProbeEvent.MarkSkipLogged,
            UnbondedProbeEvent.DeferredForDis,
            UnbondedProbeEvent.Started,
            UnbondedProbeEvent.BeginSubscribing,
            UnbondedProbeEvent.SubscribedOne,
            UnbondedProbeEvent.QuestionAsked(12_345L),
            UnbondedProbeEvent.FrameObserved(ProbeEvidence.ANSWERS_COMMANDS),
        ).fold(s0, UnbondedProbeStateMachine::step)

        assertTrue(mutated.startedThisLink)
        assertTrue(mutated.skipLogged)
        assertEquals(1, mutated.deferrals)
        assertFalse(mutated.subscribing)
        assertEquals(1, mutated.subscribedCount)
        assertTrue(mutated.awaitingReply)
        assertEquals(12_345L, mutated.askedAtMs)
        assertEquals(ProbeEvidence.ANSWERS_COMMANDS, mutated.evidence)

        assertEquals(s0, UnbondedProbeStateMachine.step(mutated, UnbondedProbeEvent.Reset))
    }

    @Test
    fun `evidence is monotonic and never downgraded by trailing notifications`() {
        val asked = listOf(
            UnbondedProbeEvent.Started,
            UnbondedProbeEvent.BeginSubscribing,
            UnbondedProbeEvent.SubscribedOne,
            UnbondedProbeEvent.SubscribedOne,
            UnbondedProbeEvent.QuestionAsked(5_000L),
        ).fold(UnbondedProbeState(), UnbondedProbeStateMachine::step)

        assertEquals(2, asked.subscribedCount)
        assertTrue(asked.awaitingReply)

        val afterCmd = UnbondedProbeStateMachine.step(
            asked,
            UnbondedProbeEvent.FrameObserved(ProbeEvidence.ANSWERS_COMMANDS),
        )
        assertEquals(ProbeEvidence.ANSWERS_COMMANDS, afterCmd.evidence)

        val afterTrailingRt = UnbondedProbeStateMachine.step(
            afterCmd,
            UnbondedProbeEvent.FrameObserved(ProbeEvidence.SERVES_NOTIFICATIONS),
        )
        assertEquals(
            "Stronger COMMAND_RESPONSE evidence must never be overwritten by trailing notifications",
            ProbeEvidence.ANSWERS_COMMANDS,
            afterTrailingRt.evidence,
        )

        val concluded = UnbondedProbeStateMachine.step(afterTrailingRt, UnbondedProbeEvent.Conclude)
        assertFalse(concluded.awaitingReply)
        assertEquals(ProbeEvidence.ANSWERS_COMMANDS, concluded.evidence)
    }

    @Test
    fun `frame observation is ignored before QuestionAsked and after Conclude`() {
        val beforeAsk = UnbondedProbeStateMachine.step(
            UnbondedProbeState(),
            UnbondedProbeEvent.FrameObserved(ProbeEvidence.ANSWERS_COMMANDS),
        )
        assertEquals(ProbeEvidence.NONE, beforeAsk.evidence)

        val askedThenRefused = listOf(
            UnbondedProbeEvent.BeginSubscribing,
            UnbondedProbeEvent.QuestionAsked(1_000L),
            UnbondedProbeEvent.SubscribeRefused,
        ).fold(UnbondedProbeState(), UnbondedProbeStateMachine::step)

        assertFalse(askedThenRefused.subscribing)
        assertFalse(askedThenRefused.awaitingReply)

        val afterRefusal = UnbondedProbeStateMachine.step(
            askedThenRefused,
            UnbondedProbeEvent.FrameObserved(ProbeEvidence.ANSWERS_COMMANDS),
        )
        assertEquals(ProbeEvidence.NONE, afterRefusal.evidence)
    }

    @Test
    fun `controller exposes immutable probe snapshots across transitions`() {
        val controller = LinkController.create(LinkClock { 1_000L })
        val snap1 = controller.dispatchProbe(LinkController.ProbeInput.BeginSubscribing)
        controller.dispatchProbe(LinkController.ProbeInput.SubscribedOne)
        val snap2 = controller.dispatchProbe(LinkController.ProbeInput.QuestionAsked(2_000L))
        val snap3 = controller.dispatchProbe(
            LinkController.ProbeInput.FrameObserved(LinkController.LinkProbeEvidence.ANSWERS_COMMANDS),
        )

        assertTrue(snap1.subscribing)
        assertEquals(0, snap1.subscribedCount)
        assertEquals(1, snap2.subscribedCount)
        assertTrue(snap2.awaitingReply)
        assertEquals(LinkController.LinkProbeEvidence.ANSWERS_COMMANDS, snap3.evidence)

        val reset = controller.dispatchProbe(LinkController.ProbeInput.Reset)
        assertFalse(reset.startedThisLink)
        assertFalse(reset.subscribing)
        assertFalse(reset.awaitingReply)
        assertEquals(LinkController.LinkProbeEvidence.NONE, reset.evidence)
    }
}
