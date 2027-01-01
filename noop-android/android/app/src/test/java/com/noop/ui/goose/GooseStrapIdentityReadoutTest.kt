package com.noop.ui.goose

import com.noop.domain.GooseLogic
import com.noop.domain.StrapIdentityCell


import com.noop.ble.LiveState
import com.noop.ble.ledger.FirmwareCapabilityRecord
import com.noop.ble.ledger.LinkIdentity
import com.noop.ble.ledger.LinkLedgerRecord
import com.noop.ble.ledger.TriState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId

/** The Strap Hub IDENTITY panel's copy: attested or `Unresolved`, never assumed, never a bare dash. */
class GooseStrapIdentityReadoutTest {

    private val utc = ZoneId.of("UTC")
    private val nov12 = 1_794_441_600_000L   // 2026-11-12 00:00 UTC

    private fun row(
        variant: String = "MG",
        firmware: String? = "50.42.0.0",
        fwSource: String = LinkIdentity.FW_SOURCE_HELLO,
        bondState: String = "BOND_BONDED_ENCRYPTED",
        endedAtMs: Long? = nov12 + 3_600_000L,
    ) = LinkLedgerRecord(
        linkId = "link-1", startedAtMs = nov12, endedAtMs = endedAtMs, redactedDeviceId = "AA:XX:XX:XX:XX:FF",
        firmwareVersion = firmware, hardwareFamily = "whoop5", bondState = bondState, fwSource = fwSource,
        disState = LinkIdentity.DIS_COMPLETE, disReadBond = LinkIdentity.DIS_READ_BONDED,
        disModel = "MG", disHwRev = "WS50_r03", disFwRev = "50.42.0.0", disSerialPrefix = "5AM", variant = variant,
    )

    private fun capability(history: TriState = TriState.UNKNOWN, hello: TriState = TriState.YES, liveHr: TriState = TriState.YES) =
        FirmwareCapabilityRecord(
            deviceKey = "dev_00000000000000aa", fwSource = "hello", firmwareVersion = "50.42.0.0",
            redactedDeviceId = "AA:XX:XX:XX:XX:FF", hardwareFamily = "whoop5", firstSeenAtMs = nov12, lastSeenAtMs = nov12,
            helloShapeBytes = 109, liveHrServed = liveHr, historyServed = history, helloDecoded = hello,
        )

    private val connected = LiveState(connected = true, bonded = true, encryptedBond = true)
    private val offline = LiveState()

    private fun read(row: LinkLedgerRecord?, cap: FirmwareCapabilityRecord? = null, live: LiveState = connected, change: LinkLedgerRecord? = row?.takeIf { it.firmwareChangedFrom != null }) =
        GooseLogic.strapIdentityReadout(row, cap, live, change, utc)

    @Test
    fun anAttestedMgReadsAsOneWithItsSourceTaggedFirmwareAndSerialPrefixOnly() {
        val r = read(row())
        assertEquals(StrapIdentityCell("WHOOP MG", "Attested by strap"), r.model)
        assertEquals("WS50_r03", r.hardware.value)
        assertEquals(StrapIdentityCell("50.42.0.0", "Hello"), r.firmware)
        assertEquals(StrapIdentityCell("5AM…", "Prefix only"), r.serial)
        assertEquals(StrapIdentityCell("Paired", "Encrypted bond"), r.pairing)
        assertTrue(r.notes.isEmpty())
        assertNull("a live link has no last-seen line", r.lastSeen)
    }

    @Test
    fun anUnresolvedVariantIsNeverCalledAnMg() {
        val ambiguous = read(row(variant = LinkIdentity.VARIANT_UNRESOLVED).copy(disModel = "ambiguous"))
        assertEquals("Unresolved", ambiguous.model.value)
        assertEquals("Model ambiguous", ambiguous.model.sub)
        assertFalse(ambiguous.model.value.contains("MG"))
        // No link at all: still stated, still not an MG.
        val none = read(null, live = offline)
        assertEquals(StrapIdentityCell("Unresolved", "No link recorded"), none.model)
        assertEquals("Not read on this link", none.hardware.value)
        assertEquals("Not read on this link", none.firmware.value)
        assertEquals("Not read on this link", none.serial.value)
        assertEquals("Not paired", none.pairing.value)
        assertNull(none.lastSeen)
        assertEquals("WHOOP 5.0", read(row(variant = "5.0")).model.value)
        assertEquals("WHOOP 4.0", read(row(variant = LinkIdentity.VARIANT_UNRESOLVED).copy(hardwareFamily = "whoop4")).model.value)
    }

    @Test
    fun unreadAndDeclinedAreDifferentStatesAndNeitherIsADash() {
        val unread = read(LinkLedgerRecord("l", nov12, redactedDeviceId = "AA:XX:XX:XX:XX:FF"))
        val declined = read(LinkLedgerRecord("l", nov12, redactedDeviceId = "AA:XX:XX:XX:XX:FF", disState = LinkIdentity.DIS_REFUSED))
        for (cell in listOf(unread.hardware, unread.firmware, unread.serial)) assertEquals("Not read on this link", cell.value)
        for (cell in listOf(declined.hardware, declined.firmware, declined.serial)) assertEquals("Strap declined the read", cell.value)
        for (r in listOf(unread, declined)) {
            for (cell in listOf(r.model, r.hardware, r.firmware, r.serial, r.pairing)) assertFalse(cell.value, cell.value.contains("—"))
        }
    }

    @Test
    fun firmwareCarriesItsSourceAndDisIsNotPassedOffAsTheHello() {
        assertEquals(StrapIdentityCell("50.42.0.0", "DIS"), read(row(fwSource = LinkIdentity.FW_SOURCE_DIS)).firmware)
        assertEquals(StrapIdentityCell("50.42.0.0", "Hello"), read(row()).firmware)
    }

    @Test
    fun pairingStatesAreFactual() {
        fun pairing(refusal: String?) = read(row(bondState = "BOND_REFUSED").copy(bondRefusal = refusal)).pairing
        assertEquals(StrapIdentityCell("Not paired", "Live HR only — strap declined pairing"), pairing(LinkIdentity.BOND_REFUSAL_SMP_AUTH))
        assertEquals(StrapIdentityCell("Not paired", "Live HR only — hello unanswered"), pairing(LinkIdentity.BOND_REFUSAL_HELLO_UNANSWERED))
        assertEquals(StrapIdentityCell("Not paired", "No encrypted bond on this link"), read(row(bondState = "BOND_NONE")).pairing)
    }

    @Test
    fun disconnectedShowsTheLastPersistedLinkWithWhenItWasSeen() {
        val r = read(row(), live = offline)
        assertEquals("Last seen Nov 12 01:00", r.lastSeen)
        assertEquals("WHOOP MG", r.model.value)
        assertEquals(StrapIdentityCell("50.42.0.0", "Hello"), r.firmware)
        // A row a dead process left open still has a time: when it started.
        assertEquals("Last seen Nov 12 00:00", read(row(endedAtMs = null), live = offline).lastSeen)
    }

    @Test
    fun theFirmwareChangeLineIsDurableAndTheCapabilityNoteIsFactual() {
        val changedOn = row().copy(linkId = "link-change", firmwareChangedFrom = "50.41.1.0")
        // Read on the link the change happened on...
        assertEquals(listOf("Firmware changed 50.41.1.0 → 50.42.0.0 · Nov 12"), read(changedOn).notes)
        // ...and still there on a later link whose own row carries no change, connected or not.
        val later = row().copy(linkId = "link-later", startedAtMs = nov12 + 5 * 86_400_000L)
        assertEquals(listOf("Firmware changed 50.41.1.0 → 50.42.0.0 · Nov 12"), read(later, change = changedOn).notes)
        assertEquals(listOf("Firmware changed 50.41.1.0 → 50.42.0.0 · Nov 12"), read(later, live = offline, change = changedOn).notes)

        val withheld = read(later, capability(history = TriState.NO), change = changedOn)
        assertEquals(
            listOf("History not served while live HR flows", "Firmware changed 50.41.1.0 → 50.42.0.0 · Nov 12"),
            withheld.notes,
        )
        assertTrue("never more than two lines", withheld.notes.size <= 2)
        // History `no` without live HR is not the claim; an undecoded hello is said plainly.
        assertTrue(read(row(), capability(history = TriState.NO, liveHr = TriState.UNKNOWN)).notes.isEmpty())
        assertEquals(
            listOf("Hello not decoded (109-byte body) — firmware read from DIS"),
            read(row(fwSource = "dis"), capability(hello = TriState.NO)).notes,
        )
        assertTrue(read(row(), capability()).notes.isEmpty())
    }
}
