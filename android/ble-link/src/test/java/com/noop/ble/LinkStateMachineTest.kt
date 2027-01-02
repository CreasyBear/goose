package com.noop.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class LinkStateMachineTest {

    private fun fixture(name: String): String =
        checkNotNull(javaClass.getResourceAsStream("/linkstate/$name.json")) { "missing fixture $name" }
            .readBytes().toString(Charsets.UTF_8)

    private val scenarios: Map<String, List<LinkEvent>> = mapOf(
        "connect" to listOf(LinkEvent.ScanStarted, LinkEvent.ConnectRequested, LinkEvent.GattConnected, LinkEvent.BondRequested,
            LinkEvent.OsBondState(true), LinkEvent.EncryptedResult(true), LinkEvent.DataFlowing),
        "bond-refusal" to listOf(LinkEvent.ScanStarted, LinkEvent.ConnectRequested, LinkEvent.GattConnected, LinkEvent.BondRequested,
            LinkEvent.BondRefused, LinkEvent.DataFlowing),
        "silent-history" to listOf(LinkEvent.ScanStarted, LinkEvent.ConnectRequested, LinkEvent.GattConnected, LinkEvent.BondRequested,
            LinkEvent.OsBondState(true), LinkEvent.EncryptedResult(true), LinkEvent.DataFlowing, LinkEvent.DataStalled, LinkEvent.DataFlowing),
        "reconnect" to listOf(LinkEvent.ScanStarted, LinkEvent.ConnectRequested, LinkEvent.GattConnected, LinkEvent.Disconnected("link-loss"),
            LinkEvent.ScanStarted, LinkEvent.ConnectRequested, LinkEvent.GattConnected, LinkEvent.BondRequested, LinkEvent.EncryptedResult(true),
            LinkEvent.OsBondState(true), LinkEvent.DataFlowing),
    )

    @Test fun ledgerEqualsCommittedFixture() {
        for ((name, events) in scenarios)
            assertEquals(name, fixture(name), LinkStateMachine.toJson(LinkStateMachine.run(events)))
    }

    private fun finalState(vararg e: LinkEvent) = LinkStateMachine.run(e.toList()).last()
    private val toBonding = arrayOf(LinkEvent.ScanStarted, LinkEvent.ConnectRequested, LinkEvent.GattConnected, LinkEvent.BondRequested)

    @Test fun firstStandingProbeRunsAfterDetachThenSharesTheSalvageFloor() {
        var link = Link()
        fun accept(event: LinkEvent) {
            val (next, refused) = LinkStateMachine.step(link, event)
            assertNull(refused)
            link = next
        }
        accept(LinkEvent.DirectConnect(false))
        accept(LinkEvent.GattConnected)
        accept(LinkEvent.Pause(100))
        assertNotNull(LinkStateMachine.step(link, LinkEvent.Probe(101, true)).second)
        accept(LinkEvent.Disconnected("refused"))
        accept(LinkEvent.Probe(102, true))
        assertNotNull(LinkStateMachine.step(link, LinkEvent.Probe(103, false)).second)
        accept(LinkEvent.Probe(102 + com.noop.ble.link.LinkController.BOND_LOOP_SALVAGE_FLOOR_MS, false))
        accept(LinkEvent.Resume)
        assertNull(link.pauseAt)
    }

    @Test fun unbondedProbeOpensHistoryOnceWithoutPairing() {
        val connected = Link(LinkState.ConnectedUnbonded)
        assertNotNull(LinkStateMachine.step(connected, LinkEvent.HandshakeReady()).second)
        val ready = LinkStateMachine.step(connected, LinkEvent.HandshakeReady(receiveOnly = true)).first
        assertEquals(true, ready.handshakeReady)
        assertEquals(false, ready.osBonded)
        assertEquals(false, ready.encryptedOk)
        assertNotNull(LinkStateMachine.step(ready, LinkEvent.HandshakeReady(receiveOnly = true)).second)
    }

    @Test fun osBondAloneIsNotBondedEncrypted() {
        assertEquals("bonding", finalState(*toBonding, LinkEvent.OsBondState(true)).to)
    }

    @Test fun encryptedSuccessAloneIsNotBondedEncrypted() {
        assertEquals("bonding", finalState(*toBonding, LinkEvent.EncryptedResult(true)).to)
        // Even from connected-unbonded, before any bond request.
        assertEquals("connected-unbonded",
            finalState(LinkEvent.ScanStarted, LinkEvent.ConnectRequested, LinkEvent.GattConnected, LinkEvent.EncryptedResult(true)).to)
    }

    @Test fun bothInEitherOrderReachBondedEncrypted() {
        assertEquals("bonded-encrypted", finalState(*toBonding, LinkEvent.OsBondState(true), LinkEvent.EncryptedResult(true)).to)
        assertEquals("bonded-encrypted", finalState(*toBonding, LinkEvent.EncryptedResult(true), LinkEvent.OsBondState(true)).to)
    }

    @Test fun encryptedFailureWithdrawsEarlierSuccess() {
        assertEquals("bonding", finalState(*toBonding, LinkEvent.EncryptedResult(true), LinkEvent.EncryptedResult(false), LinkEvent.OsBondState(true)).to)
    }

    @Test fun lostBondNeverCountsOnReconnect() {
        // flags clear on down; a bond state alone after reconnect cannot ride on the old encrypted success.
        val last = finalState(*toBonding, LinkEvent.OsBondState(true), LinkEvent.EncryptedResult(true), LinkEvent.Disconnected("x"),
            LinkEvent.ScanStarted, LinkEvent.ConnectRequested, LinkEvent.GattConnected, LinkEvent.BondRequested, LinkEvent.OsBondState(true))
        assertEquals("bonding", last.to)
    }

    @Test fun illegalTransitionsAreRefusedAndLeaveStateUnchanged() {
        val illegal = listOf(
            Link(LinkState.Scanning) to LinkEvent.GattConnected,
            Link(LinkState.Connecting) to LinkEvent.BondRequested,
            Link(LinkState.ConnectedUnbonded) to LinkEvent.DataFlowing,
            Link(LinkState.Bonding) to LinkEvent.DataFlowing,
            Link(LinkState.BondedEncrypted) to LinkEvent.DataStalled,
            Link(LinkState.Streaming) to LinkEvent.ScanStarted,
            Link(LinkState.Degraded) to LinkEvent.ConnectRequested,
            Link(LinkState.Down("x")) to LinkEvent.GattConnected,
            Link(LinkState.Down("x")) to LinkEvent.Disconnected("y"),
            Link(LinkState.Streaming) to LinkEvent.OsBondState(true),
            Link(LinkState.Streaming) to LinkEvent.BondRefused,
        )
        for ((link, ev) in illegal) {
            val (next, why) = LinkStateMachine.step(link, ev)
            assertNotNull("${link.state.label} + ${ev.label}", why)
            assertEquals(link, next)
        }
    }

    @Test fun disconnectFromAnyLiveStateGoesDownWithReason() {
        for (s in listOf(LinkState.Scanning, LinkState.Connecting, LinkState.ConnectedUnbonded, LinkState.Bonding,
            LinkState.BondedEncrypted, LinkState.Streaming, LinkState.Degraded)) {
            val (next, why) = LinkStateMachine.step(Link(s), LinkEvent.Disconnected("r"))
            assertNull(why)
            assertEquals("down(r)", next.state.label)
        }
    }

    private val kinds: List<Pair<String, LinkEvent>> = listOf(
        "scan" to LinkEvent.ScanStarted, "connect" to LinkEvent.ConnectRequested, "gatt" to LinkEvent.GattConnected,
        "bondreq" to LinkEvent.BondRequested, "os+" to LinkEvent.OsBondState(true), "os-" to LinkEvent.OsBondState(false),
        "enc+" to LinkEvent.EncryptedResult(true), "enc-" to LinkEvent.EncryptedResult(false),
        "refused" to LinkEvent.BondRefused, "flowing" to LinkEvent.DataFlowing, "stalled" to LinkEvent.DataStalled,
        "disc" to LinkEvent.Disconnected("x"),
    )

    // Expected per state, in `kinds` order: a next-state label, or "!reason" for a refusal (state unchanged).
    private fun row(vararg e: String) = e.toList()
    private val table: List<Triple<Link, String, List<String>>> = listOf(
        Triple(Link(LinkState.Down("idle")), "down(idle)", row("scanning", "!connect-needs-scanning", "!gatt-connected-needs-connecting",
            "!bond-needs-connected-unbonded", "!bond-state-needs-unbonded-or-bonding", "!bond-state-needs-unbonded-or-bonding",
            "!encrypted-result-needs-unbonded-or-bonding", "!encrypted-result-needs-unbonded-or-bonding", "!bond-refused-needs-pre-bond",
            "!data-needs-bonded-encrypted", "!stall-needs-streaming", "!already-down")),
        Triple(Link(LinkState.Scanning), "scanning", row("!scan-needs-down", "connecting", "!gatt-connected-needs-connecting",
            "!bond-needs-connected-unbonded", "!bond-state-needs-unbonded-or-bonding", "!bond-state-needs-unbonded-or-bonding",
            "!encrypted-result-needs-unbonded-or-bonding", "!encrypted-result-needs-unbonded-or-bonding", "!bond-refused-needs-pre-bond",
            "!data-needs-bonded-encrypted", "!stall-needs-streaming", "down(x)")),
        Triple(Link(LinkState.Connecting), "connecting", row("!scan-needs-down", "!connect-needs-scanning", "connected-unbonded",
            "!bond-needs-connected-unbonded", "!bond-state-needs-unbonded-or-bonding", "!bond-state-needs-unbonded-or-bonding",
            "!encrypted-result-needs-unbonded-or-bonding", "!encrypted-result-needs-unbonded-or-bonding", "down(bond-refused)",
            "!data-needs-bonded-encrypted", "!stall-needs-streaming", "down(x)")),
        Triple(Link(LinkState.ConnectedUnbonded), "connected-unbonded", row("!scan-needs-down", "!connect-needs-scanning",
            "!gatt-connected-needs-connecting", "bonding", "bonding", "connected-unbonded", "connected-unbonded", "connected-unbonded",
            "down(bond-refused)", "!data-needs-bonded-encrypted", "!stall-needs-streaming", "down(x)")),
        Triple(Link(LinkState.Bonding), "bonding", row("!scan-needs-down", "!connect-needs-scanning", "!gatt-connected-needs-connecting",
            "!bond-needs-connected-unbonded", "bonding", "bonding", "bonding", "bonding", "down(bond-refused)",
            "!data-needs-bonded-encrypted", "!stall-needs-streaming", "down(x)")),
        Triple(Link(LinkState.BondedEncrypted, true, true), "bonded-encrypted", row("!scan-needs-down", "!connect-needs-scanning",
            "!gatt-connected-needs-connecting", "!bond-needs-connected-unbonded", "!bond-state-already-held", "bonding",
            "!encrypted-result-already-held", "bonding", "!bond-refused-needs-pre-bond", "streaming", "!stall-needs-streaming", "down(x)")),
        Triple(Link(LinkState.Streaming, true, true), "streaming", row("!scan-needs-down", "!connect-needs-scanning",
            "!gatt-connected-needs-connecting", "!bond-needs-connected-unbonded", "!bond-state-already-held", "bonding",
            "!encrypted-result-already-held", "bonding", "!bond-refused-needs-pre-bond", "!data-needs-bonded-encrypted", "degraded", "down(x)")),
        Triple(Link(LinkState.Degraded, true, true), "degraded", row("!scan-needs-down", "!connect-needs-scanning",
            "!gatt-connected-needs-connecting", "!bond-needs-connected-unbonded", "!bond-state-already-held", "bonding",
            "!encrypted-result-already-held", "bonding", "!bond-refused-needs-pre-bond", "streaming", "!stall-needs-streaming", "down(x)")),
    )

    @Test fun everyStateAndEventPairLandsOrIsRefusedAsTabulated() {
        for ((link, name, expected) in table) {
            assertEquals(name, link.state.label)
            assertEquals(kinds.size, expected.size)
            kinds.forEachIndexed { i, (kind, event) ->
                val (next, why) = LinkStateMachine.step(link, event)
                val want = expected[i]
                val got = if (why != null) "!$why" else next.state.label
                assertEquals("$name + $kind", want, got)
                if (why != null) assertEquals("$name + $kind leaves the link unchanged", link, next)
            }
        }
    }

    @Test fun lostBondOrFailedEncryptionWithdrawsOnlyThatFact() {
        val (lostBond, _) = LinkStateMachine.step(Link(LinkState.Streaming, true, true), LinkEvent.OsBondState(false))
        assertEquals(Link(LinkState.Bonding, false, true), lostBond)
        val (lostEnc, _) = LinkStateMachine.step(Link(LinkState.Streaming, true, true), LinkEvent.EncryptedResult(false))
        assertEquals(Link(LinkState.Bonding, true, false), lostEnc)
        // The withdrawn fact must be supplied again before bonded-encrypted returns.
        assertEquals("bonding", LinkStateMachine.step(lostBond, LinkEvent.EncryptedResult(true)).first.state.label)
        assertEquals("bonded-encrypted", LinkStateMachine.step(lostBond, LinkEvent.OsBondState(true)).first.state.label)
    }
}
