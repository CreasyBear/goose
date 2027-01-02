package com.noop.ble

import com.noop.ble.link.LinkController

/**
 * Pure link state machine (`SM-01` / `wo-link-state`). Module-internal in `:ble-link` (`RC-H4 Wave 2`).
 * No clock, no BLE, no I/O.
 */
internal sealed class LinkState(val label: String) {
    object Scanning : LinkState("scanning")
    object Connecting : LinkState("connecting")
    object ConnectedUnbonded : LinkState("connected-unbonded")
    object Bonding : LinkState("bonding")
    object BondedEncrypted : LinkState("bonded-encrypted")
    object Streaming : LinkState("streaming")
    object Degraded : LinkState("degraded")
    data class Down(val reason: String) : LinkState("down($reason)")
}

internal sealed class LinkEvent(val label: String) {
    object ScanStarted : LinkEvent("scan-started")
    object ConnectRequested : LinkEvent("connect-requested")
    data class DirectConnect(val standing: Boolean) : LinkEvent(if (standing) "standing-connect" else "direct-connect")
    object GattConnected : LinkEvent("gatt-connected")
    object BondRequested : LinkEvent("bond-requested")
    data class OsBondState(val bonded: Boolean) : LinkEvent("os-bond-state(${if (bonded) "bonded" else "none"})")
    data class EncryptedResult(val success: Boolean, val protocolAcknowledged: Boolean = false) :
        LinkEvent("encrypted-result(${if (success) "success" else "failure"})")
    data class HandshakeReady(val receiveOnly: Boolean = false) :
        LinkEvent(if (receiveOnly) "probe-ready" else "handshake-ready")
    object BondRefused : LinkEvent("bond-refused")
    data class Pause(val elapsedMs: Long) : LinkEvent("pause")
    object Resume : LinkEvent("resume")
    data class Probe(val elapsedMs: Long, val standing: Boolean) :
        LinkEvent(if (standing) "standing-probe" else "foreground-probe")
    object DataFlowing : LinkEvent("data-flowing")
    object DataStalled : LinkEvent("data-stalled")
    data class Disconnected(val reason: String) : LinkEvent("disconnected($reason)")
}

internal data class Link(
    val state: LinkState = LinkState.Down("idle"),
    val osBonded: Boolean = false,
    val encryptedOk: Boolean = false,
    val protocolAcknowledged: Boolean = false,
    val handshakeReady: Boolean = false,
    val pauseAt: Long? = null,
    val lastProbeAt: Long? = null,
)

internal data class LedgerEntry(val seq: Int, val event: String, val from: String, val to: String, val refused: String?)

internal object LinkStateMachine {

    fun step(link: Link, event: LinkEvent): Pair<Link, String?> {
        val s = link.state
        fun go(next: LinkState, bonded: Boolean = link.osBonded, enc: Boolean = link.encryptedOk) =
            (if (next is LinkState.Down) Link(next, pauseAt = link.pauseAt, lastProbeAt = link.lastProbeAt)
            else link.copy(state = next, osBonded = bonded, encryptedOk = enc)) to null
        fun refuse(why: String) = link to why
        return when (event) {
            is LinkEvent.ScanStarted ->
                if (s is LinkState.Down) go(LinkState.Scanning, false, false) else refuse("scan-needs-down")
            is LinkEvent.ConnectRequested ->
                if (s is LinkState.Scanning) go(LinkState.Connecting) else refuse("connect-needs-scanning")
            is LinkEvent.DirectConnect ->
                if (s is LinkState.Down) go(LinkState.Connecting, false, false) else refuse("direct-connect-needs-down")
            is LinkEvent.GattConnected ->
                if (s is LinkState.Connecting) go(LinkState.ConnectedUnbonded) else refuse("gatt-connected-needs-connecting")
            is LinkEvent.BondRequested ->
                if (s is LinkState.ConnectedUnbonded) go(LinkState.Bonding) else refuse("bond-needs-connected-unbonded")
            is LinkEvent.OsBondState -> when {
                holdsBond(s) ->
                    if (event.bonded) refuse("bond-state-already-held") else go(LinkState.Bonding, bonded = false)
                s !is LinkState.ConnectedUnbonded && s !is LinkState.Bonding -> refuse("bond-state-needs-unbonded-or-bonding")
                else -> settle(link, event.bonded, link.encryptedOk)
            }
            is LinkEvent.EncryptedResult -> {
                val withProtocol = link.copy(protocolAcknowledged = link.protocolAcknowledged || event.protocolAcknowledged)
                when {
                    holdsBond(s) && event.success && withProtocol == link -> refuse("encrypted-result-already-held")
                    holdsBond(s) -> withProtocol.copy(
                        state = if (event.success) s else LinkState.Bonding,
                        encryptedOk = event.success,
                    ) to null
                    s !is LinkState.ConnectedUnbonded && s !is LinkState.Bonding -> refuse("encrypted-result-needs-unbonded-or-bonding")
                    !event.success -> withProtocol.copy(encryptedOk = false) to null
                    else -> settle(withProtocol, link.osBonded, true)
                }
            }
            is LinkEvent.HandshakeReady -> when {
                link.handshakeReady -> refuse("already-ready")
                s is LinkState.Down || s is LinkState.Scanning || s is LinkState.Connecting -> refuse("needs-connected")
                !event.receiveOnly && !link.protocolAcknowledged -> refuse("needs-protocol-ack")
                else -> link.copy(handshakeReady = true) to null
            }
            is LinkEvent.BondRefused ->
                if (s is LinkState.Connecting || s is LinkState.ConnectedUnbonded || s is LinkState.Bonding) {
                    go(LinkState.Down("bond-refused"), false, false)
                } else {
                    refuse("bond-refused-needs-pre-bond")
                }
            is LinkEvent.Pause -> if (link.pauseAt != null) refuse("already-paused")
            else link.copy(pauseAt = event.elapsedMs) to null
            LinkEvent.Resume -> link.copy(pauseAt = null, lastProbeAt = null) to null
            is LinkEvent.Probe -> {
                val pause = link.pauseAt
                val anchor = link.lastProbeAt ?: if (event.standing) null else pause
                when {
                    pause == null || s !is LinkState.Down -> refuse("probe-needs-paused-down")
                    anchor != null && event.elapsedMs - anchor < LinkController.BOND_LOOP_SALVAGE_FLOOR_MS -> refuse("probe-floor")
                    else -> link.copy(lastProbeAt = event.elapsedMs) to null
                }
            }
            is LinkEvent.DataFlowing -> when (s) {
                is LinkState.BondedEncrypted, is LinkState.Degraded -> go(LinkState.Streaming)
                else -> refuse("data-needs-bonded-encrypted")
            }
            is LinkEvent.DataStalled ->
                if (s is LinkState.Streaming) go(LinkState.Degraded) else refuse("stall-needs-streaming")
            is LinkEvent.Disconnected ->
                if (s is LinkState.Down) refuse("already-down") else go(LinkState.Down(event.reason), false, false)
        }
    }

    private fun holdsBond(s: LinkState) = s is LinkState.BondedEncrypted || s is LinkState.Streaming || s is LinkState.Degraded

    private fun settle(link: Link, bonded: Boolean, enc: Boolean): Pair<Link, String?> {
        val s = link.state
        val next = if (bonded && enc) LinkState.BondedEncrypted else if (bonded) LinkState.Bonding else s
        return link.copy(state = next, osBonded = bonded, encryptedOk = enc) to null
    }

    fun run(events: List<LinkEvent>): List<LedgerEntry> {
        var link = Link()
        return events.mapIndexed { i, e ->
            val (next, refusal) = step(link, e)
            LedgerEntry(i + 1, e.label, link.state.label, next.state.label, refusal).also { link = next }
        }
    }

    fun toJson(ledger: List<LedgerEntry>): String =
        ledger.joinToString(",\n", "[\n", "\n]\n") {
            "  {\"seq\":${it.seq},\"event\":\"${it.event}\",\"from\":\"${it.from}\",\"to\":\"${it.to}\",\"refused\":" +
                (it.refused?.let { r -> "\"$r\"" } ?: "null") + "}"
        }
}
