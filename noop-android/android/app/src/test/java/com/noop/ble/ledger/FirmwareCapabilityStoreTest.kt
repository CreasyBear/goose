package com.noop.ble.ledger

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID

/**
 * [SqliteFirmwareCapabilityStore] and [InMemoryFirmwareCapabilityStore], each beside the link ledger it
 * shares a database with: tri-state merge, same-source `firmware_changed` written once on the link row,
 * one link count per link, device isolation by key, and the evidence rules (#97).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class FirmwareCapabilityStoreTest {

    private val macA = "AA:11:22:33:44:FF"
    private val macB = "AA:55:66:77:88:FF"   // same first and last octet as macA: the same display mask

    private fun runAgainstBoth(block: (LinkLedgerStore, FirmwareCapabilityStore) -> Unit) {
        val sqlite = SqliteLinkLedger(RuntimeEnvironment.getApplication(), "test_caps_${UUID.randomUUID()}.db")
        try {
            block(sqlite, SqliteFirmwareCapabilityStore(sqlite))
        } finally {
            sqlite.close()
        }
        val memory = InMemoryLinkLedger()
        block(memory, InMemoryFirmwareCapabilityStore(memory))
    }

    /** One link as the client drives it: row at start, firmware seen mid-link, row and count at the end. */
    private fun link(
        ledger: LinkLedgerStore,
        caps: FirmwareCapabilityStore,
        id: String,
        startedAtMs: Long,
        mac: String = macA,
        firmware: String? = null,
        source: String = LinkIdentity.FW_SOURCE_HELLO,
        during: (LinkSessionAccumulator) -> Unit = {},
    ): LinkLedgerRecord {
        val acc = LinkSessionAccumulator(id, startedAtMs, deviceId = mac, hardwareFamily = "whoop5")
        ledger.upsert(acc.snapshot())
        if (firmware != null) {
            if (source == LinkIdentity.FW_SOURCE_HELLO) acc.setHelloDecoded(107, 0L)
            acc.setFirmware(firmware, source)
            caps.recordObservation(acc.capabilityObservation(startedAtMs + 1_000L, endOfLink = false)!!)
                .previousFirmwareVersion?.let { acc.setFirmwareChangedFrom(it) }
        }
        during(acc)
        // The end-of-link row is snapshotted like the client's: it may not carry the change itself.
        val ended = ledger.upsert(acc.finish(startedAtMs + 60_000L, "intentional").copy(firmwareChangedFrom = null))
        acc.capabilityObservation(startedAtMs + 60_000L, endOfLink = true)?.let { caps.recordObservation(it) }
        return ended
    }

    private fun liveHr(acc: LinkSessionAccumulator, packets: Int = 30) = acc.recordPacketType("STD_HR_2A37", packets)

    @Test
    fun firmwareAToBIsRecordedOnceOnTheLinkRowKeepsRowAAndCountsEachLinkOnce() = runAgainstBoth { ledger, caps ->
        val key = LinkDeviceKey.of(macA)
        val first = link(ledger, caps, "link-1", 1_800_000_000_000L, firmware = "50.41.1.0")
        assertNull("the first firmware ever seen is not a change", first.firmwareChangedFrom)
        assertEquals(1, caps.find(key, "hello", "50.41.1.0")!!.observedLinkCount)

        val same = link(ledger, caps, "link-2", 1_800_000_100_000L, firmware = "50.41.1.0")
        assertNull(same.firmwareChangedFrom)
        assertEquals(2, caps.find(key, "hello", "50.41.1.0")!!.observedLinkCount)

        val upgraded = link(ledger, caps, "link-3", 1_800_000_200_000L, firmware = "50.42.0.0")
        assertEquals("the disconnect upsert must not erase the change", "50.41.1.0", upgraded.firmwareChangedFrom)
        assertEquals("50.41.1.0", ledger.findById("link-3")!!.firmwareChangedFrom)
        // Row A is kept as it was; row B is new and has been seen on exactly one link.
        assertEquals(2, caps.find(key, "hello", "50.41.1.0")!!.observedLinkCount)
        assertEquals(1, caps.find(key, "hello", "50.42.0.0")!!.observedLinkCount)
        assertEquals("50.42.0.0", caps.latestForDevice(key)!!.firmwareVersion)
        assertEquals(listOf("50.41.1.0", "50.42.0.0"), caps.allForDevice(key).map { it.firmwareVersion })

        // The next link on B changes nothing, and the earlier link's record still stands.
        assertNull(link(ledger, caps, "link-4", 1_800_000_300_000L, firmware = "50.42.0.0").firmwareChangedFrom)
        assertEquals("50.41.1.0", ledger.findById("link-3")!!.firmwareChangedFrom)
        assertEquals(2, caps.find(key, "hello", "50.42.0.0")!!.observedLinkCount)
    }

    @Test
    fun aRepeatedFirmwareReplyOnOneLinkNeitherCountsTwiceNorRewritesTheChange() = runAgainstBoth { ledger, caps ->
        val key = LinkDeviceKey.of(macA)
        link(ledger, caps, "link-1", 1_000_000L, firmware = "50.41.1.0")
        val acc = LinkSessionAccumulator("link-2", 2_000_000L, deviceId = macA, hardwareFamily = "whoop5")
        ledger.upsert(acc.snapshot())
        acc.setHelloDecoded(107, 0L)
        acc.setFirmware("50.42.0.0", LinkIdentity.FW_SOURCE_HELLO)
        val firstReply = caps.recordObservation(acc.capabilityObservation(2_001_000L, endOfLink = false)!!)
        val secondReply = caps.recordObservation(acc.capabilityObservation(2_002_000L, endOfLink = false)!!)
        assertEquals("50.41.1.0", firstReply.previousFirmwareVersion)
        assertTrue(firstReply.firmwareChanged)
        assertNull("the same firmware again is not a second change", secondReply.previousFirmwareVersion)
        assertEquals(0, caps.find(key, "hello", "50.42.0.0")!!.observedLinkCount)   // counted at the end only
        caps.recordObservation(acc.capabilityObservation(2_060_000L, endOfLink = true)!!)
        assertEquals(1, caps.find(key, "hello", "50.42.0.0")!!.observedLinkCount)
        assertEquals("50.41.1.0", ledger.findById("link-2")!!.firmwareChangedFrom)
    }

    @Test
    fun aHelloVersionAndADisStringAreNeverComparedWithEachOther() = runAgainstBoth { ledger, caps ->
        val key = LinkDeviceKey.of(macA)
        link(ledger, caps, "bonded", 1_000_000L, firmware = "50.41.1.0", source = LinkIdentity.FW_SOURCE_HELLO)
        // An unbonded link on the same firmware only gets the DIS string, in DIS's own format.
        val unbonded = link(ledger, caps, "unbonded", 2_000_000L, firmware = "5.41.1", source = LinkIdentity.FW_SOURCE_DIS)
        assertNull("different sources never fake a change", unbonded.firmwareChangedFrom)
        assertNull(link(ledger, caps, "bonded-again", 3_000_000L, firmware = "50.41.1.0").firmwareChangedFrom)
        assertEquals(setOf("hello", "dis"), caps.allForDevice(key).map { it.fwSource }.toSet())
        // Within DIS, a change is a change.
        assertEquals("5.41.1", link(ledger, caps, "unbonded-2", 4_000_000L, firmware = "5.42.0", source = "dis").firmwareChangedFrom)
        assertEquals("5.42.0", caps.latestForDevice(key, "dis")!!.firmwareVersion)
        assertEquals("50.41.1.0", caps.latestForDevice(key, "hello")!!.firmwareVersion)
    }

    @Test
    fun twoStrapsBehindOneDisplayMaskStayApart() = runAgainstBoth { ledger, caps ->
        link(ledger, caps, "a-1", 1_000_000L, mac = macA, firmware = "50.41.1.0")
        val other = link(ledger, caps, "b-1", 2_000_000L, mac = macB, firmware = "50.42.0.0")
        assertEquals(LinkLedgerRedactor.redact(macA), LinkLedgerRedactor.redact(macB))
        assertNull("another strap's firmware is not this strap's change", other.firmwareChangedFrom)
        assertEquals(listOf("50.41.1.0"), caps.allForDevice(LinkDeviceKey.of(macA)).map { it.firmwareVersion })
        assertEquals(listOf("50.42.0.0"), caps.allForDevice(LinkDeviceKey.of(macB)).map { it.firmwareVersion })
        assertEquals(2, caps.all().size)
    }

    @Test
    fun anOlderObservationArrivingLateIsNotAChangeAndDoesNotBecomeLatest() = runAgainstBoth { _, caps ->
        val key = LinkDeviceKey.of(macA)
        fun obs(fw: String, at: Long) = FirmwareCapabilityObservation(
            deviceKey = key, redactedDeviceId = macA, fwSource = "hello", firmwareVersion = fw,
            hardwareFamily = "whoop5", observedAtMs = at, linkId = "link-$at",
        )
        caps.recordObservation(obs("50.42.0.0", 2_000L))
        val late = caps.recordObservation(obs("50.41.1.0", 1_000L))
        assertNull(late.previousFirmwareVersion)
        assertEquals("50.42.0.0", caps.latestForDevice(key)!!.firmwareVersion)
        assertEquals("AA:XX:XX:XX:XX:FF", late.record.redactedDeviceId)
    }

    @Test
    fun lastDecisiveAnswerWinsAndUnknownNeverOverwrites() = runAgainstBoth { _, caps ->
        val key = LinkDeviceKey.of(macA)
        fun obs(at: Long, history: TriState, line: String?) = FirmwareCapabilityObservation(
            deviceKey = key, redactedDeviceId = macA, fwSource = "hello", firmwareVersion = "50.41.1.0",
            hardwareFamily = "whoop5", observedAtMs = at, historyServed = history,
            evidence = if (line == null) emptyMap() else mapOf(FirmwareCapabilityEvidence.HISTORY to line),
        )
        fun row() = caps.find(key, "hello", "50.41.1.0")!!
        caps.recordObservation(obs(1_000L, TriState.YES, "9 history rows banked · link-1"))
        assertEquals(TriState.YES, row().historyServed)
        caps.recordObservation(obs(2_000L, TriState.UNKNOWN, null))
        assertEquals("an unassessed link leaves the answer alone", TriState.YES, row().historyServed)
        assertEquals("9 history rows banked · link-1", row().evidence[FirmwareCapabilityEvidence.HISTORY])
        // Served on one link, withheld on a later one: the regression must be visible, not OR-ed away.
        caps.recordObservation(obs(3_000L, TriState.NO, "history requested, no reply frames, live HR flowing · link-3"))
        assertEquals(TriState.NO, row().historyServed)
        assertTrue(row().evidence.getValue(FirmwareCapabilityEvidence.HISTORY).endsWith("link-3"))
        caps.recordObservation(obs(4_000L, TriState.UNKNOWN, null))
        assertEquals(TriState.NO, row().historyServed)
        assertEquals("nothing observes certificate events", TriState.UNKNOWN, row().certificateEventsSeen)
        assertEquals(1_000L, row().firstSeenAtMs)
        assertEquals(4_000L, row().lastSeenAtMs)
    }

    @Test
    fun historyIsNoOnlyOnAssessedSilenceWhileLiveHrFlows() {
        fun verdict(endOfLink: Boolean = true, setup: (LinkSessionAccumulator) -> Unit): FirmwareCapabilityObservation {
            val acc = LinkSessionAccumulator("link-h", 1_000L, deviceId = macA, hardwareFamily = "whoop5")
            acc.setHelloDecoded(107, 0L)
            acc.setFirmware("50.41.1.0", LinkIdentity.FW_SOURCE_HELLO)
            setup(acc)
            return acc.capabilityObservation(61_000L, endOfLink)!!
        }
        val silent = verdict { liveHr(it); it.recordHistoryRequested(); it.recordHistoryRequestTimedOut() }
        assertEquals(TriState.NO, silent.historyServed)
        assertEquals(TriState.YES, silent.liveHrServed)
        assertEquals("history requested, no reply frames, live HR flowing · link-h", silent.evidence[FirmwareCapabilityEvidence.HISTORY])

        // Every unassessed case stays unknown.
        assertEquals("never asked", TriState.UNKNOWN, verdict { liveHr(it) }.historyServed)
        assertEquals("asked, link ended before the window ran out", TriState.UNKNOWN,
            verdict { liveHr(it); it.recordHistoryRequested() }.historyServed)
        assertEquals("answered with zero rows is caught up, not withheld", TriState.UNKNOWN,
            verdict { liveHr(it); it.recordHistoryRequested(); it.recordHistoryReplyFrame(); it.recordHistoryRequestTimedOut() }.historyServed)
        assertEquals("a dead link proves nothing about history", TriState.UNKNOWN,
            verdict { it.recordHistoryRequested(); it.recordHistoryRequestTimedOut() }.historyServed)
        assertEquals("mid-link, silence is not yet assessed", TriState.UNKNOWN,
            verdict(endOfLink = false) { liveHr(it); it.recordHistoryRequested(); it.recordHistoryRequestTimedOut() }.historyServed)
        val served = verdict { liveHr(it); it.recordHistoryRequested(); it.recordHistoryReplyFrame(); it.recordHistoryServed(42) }
        assertEquals(TriState.YES, served.historyServed)
    }

    @Test
    fun helloBondAndClockVerdictsFollowTheEvidenceRules() {
        fun acc() = LinkSessionAccumulator("link-v", 1_000L, deviceId = macA, hardwareFamily = "whoop5")
        // Unknown-shape hello: firmware can only have come from DIS, and helloDecoded is a recorded no.
        val unknownShape = acc().also {
            it.setHelloUnknownShape(109, "01520300000080a44b6b00000000")
            it.setFirmware("50.41.1.0", LinkIdentity.FW_SOURCE_DIS)
            it.setBondRefusal(LinkIdentity.BOND_REFUSAL_SMP_AUTH)
        }.capabilityObservation(2_000L, endOfLink = true)!!
        assertEquals(TriState.NO, unknownShape.helloDecoded)
        assertEquals("109-byte hello body, shape not decoded · link-v", unknownShape.evidence[FirmwareCapabilityEvidence.HELLO])
        assertEquals(TriState.NO, unknownShape.encryptedBond)
        assertEquals(TriState.UNKNOWN, unknownShape.clockReadback)
        assertEquals(TriState.UNKNOWN, unknownShape.liveHrServed)
        assertEquals("dis", unknownShape.fwSource)

        // Pending only: nothing is known about the hello.
        val pending = acc().also { it.setHelloPending(); it.setFirmware("50.41.1.0", "dis") }
            .capabilityObservation(2_000L, endOfLink = true)!!
        assertEquals(TriState.UNKNOWN, pending.helloDecoded)
        assertEquals(TriState.UNKNOWN, pending.encryptedBond)

        val bonded = acc().also {
            it.setHelloDecoded(107, 0L)
            it.setFirmware("50.41.1.0", "hello")
            it.setBondState("BOND_BONDED_ENCRYPTED")
            it.recordClockMeasurement(ClockOffsetCalculator.compute(1_000L, 1_200L, 1_100L, postSetClock = true))
        }.capabilityObservation(2_000L, endOfLink = true)!!
        assertEquals(TriState.YES, bonded.helloDecoded)
        assertEquals(TriState.YES, bonded.encryptedBond)
        assertEquals(TriState.YES, bonded.clockReadback)

        // No firmware, no observation: there is no capability row to key.
        assertNull(acc().capabilityObservation(2_000L, endOfLink = true))
    }

    @Test
    fun helloStateTransitionsHoldTheirInvariants() {
        val acc = LinkSessionAccumulator("link-s", 1_000L, deviceId = macA, hardwareFamily = "whoop5")
        acc.setHelloPending()
        acc.snapshot().let {
            assertEquals("pending", it.helloState)
            assertNull("pending sets no shape", it.helloShapeBytes)
            assertNull(it.helloHexWindow)
            assertNull(it.firmwareVersion)
        }
        acc.setHelloUnknownShape(109, "0152")
        assertEquals("unknown_shape", acc.snapshot().helloState)
        acc.setHelloPending()
        assertEquals("pending never replaces evidence", "unknown_shape", acc.snapshot().helloState)
        acc.setHelloDecoded(107, 7L)
        acc.setFirmware("50.41.1.0", LinkIdentity.FW_SOURCE_HELLO)
        // Decoded is terminal: a later pending or unknown reply cannot downgrade it or its firmware.
        acc.setHelloPending()
        acc.setHelloUnknownShape(109, "0152")
        acc.setFirmware("9.9.9", LinkIdentity.FW_SOURCE_DIS)
        acc.snapshot().let {
            assertEquals("decoded", it.helloState)
            assertEquals(107, it.helloShapeBytes)
            assertEquals(7L, it.helloPrepBits)
            assertNull(it.helloHexWindow)
            assertEquals("50.41.1.0", it.firmwareVersion)
            assertEquals("hello", it.fwSource)
        }
        acc.setFirmwareChangedFrom("50.40.0.0")
        acc.setFirmwareChangedFrom("1.0.0.0")
        assertEquals("50.40.0.0", acc.snapshot().firmwareChangedFrom)
        acc.setBondRefusal(LinkIdentity.BOND_REFUSAL_HELLO_UNANSWERED)
        acc.setBondRefusal(LinkIdentity.BOND_REFUSAL_SMP_AUTH)
        assertEquals("hello_unanswered", acc.snapshot().bondRefusal)
        acc.setDis(serial = "5AM1234567", hwRev = "WS50_r03", model = "ambiguous")
        assertEquals("5AM", acc.snapshot().disSerialPrefix)
    }

    @Test
    fun capabilityRowsSurviveTheLinkPrune() = runAgainstBoth { ledger, caps ->
        link(ledger, caps, "old-link", 1_000_000L, firmware = "50.41.1.0")
        val stored = ledger.findById("old-link")!!
        ledger.recordExportReceipts(listOf(stored.toExportReceipt(exportedAtMs = 2_000_000L, exportId = "exp-cap")))
        // Everything in linkLedger is exported and far past both the age cap and the record cap.
        val pruned = ledger.pruneOldRecords(nowMs = 1_000_000L + 200L * 86_400_000L, maxRecords = 0, maxAgeMs = 90L * 86_400_000L)
        assertEquals(1, pruned)
        assertEquals(0, ledger.count())
        assertEquals("capability rows are per firmware and are kept", 1, caps.all().size)
        assertNotNull(caps.latestForDevice(LinkDeviceKey.of(macA)))
    }

    @Test
    fun exportIsV2RedactedDeterministicAndCarriesNoDeviceKey() = runAgainstBoth { ledger, caps ->
        link(ledger, caps, "link-1", 1_800_000_000_000L, firmware = "50.41.1.0") {
            liveHr(it); it.setBondState("BOND_BONDED_ENCRYPTED")
        }
        val json = caps.exportRedactedJson()
        assertTrue(json.contains("\"format\": \"goose-firmware-capabilities-v2\""))
        assertTrue(json.contains("\"schema_version\": 2"))
        assertTrue(json.contains("\"redacted_device_id\": \"AA:XX:XX:XX:XX:FF\""))
        assertTrue(json.contains("\"live_hr_served\": \"yes\""))
        assertTrue(json.contains("\"history_served\": \"unknown\""))
        assertTrue(json.contains("\"certificate_events_seen\": \"unknown\""))
        assertTrue(json.contains("\"fw_source\": \"hello\""))
        assertFalse(json.contains(macA))
        assertFalse("the device key never leaves the device", json.contains("dev_"))
        assertTrue(LinkLedgerRedactor.findPiiLeaks(json).isEmpty())
        assertEquals(json, caps.exportRedactedJson())
    }

    @Test
    fun sqliteRowsPersistAcrossReopenInTheLedgerFile() {
        val ctx = RuntimeEnvironment.getApplication()
        val dbName = "test_caps_reopen_${UUID.randomUUID()}.db"
        val first = SqliteLinkLedger(ctx, dbName)
        link(first, SqliteFirmwareCapabilityStore(first), "link-1", 1_000_000L, firmware = "50.41.1.0") { liveHr(it) }
        val saved = SqliteFirmwareCapabilityStore(first).all()
        first.close()

        val reopened = SqliteLinkLedger(ctx, dbName)
        try {
            val caps = SqliteFirmwareCapabilityStore(reopened)
            assertEquals(saved, caps.all())
            assertEquals(1, caps.all().single().observedLinkCount)
            // One file holds both tables.
            assertEquals(1, reopened.count())
            assertFalse(ctx.getDatabasePath(LinkLedgerDb.LEGACY_CAPABILITY_DB_NAME).exists())
        } finally {
            reopened.close()
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun aBlankFirmwareIsRefused() {
        InMemoryFirmwareCapabilityStore().recordObservation(
            FirmwareCapabilityObservation(
                deviceKey = "dev_x", redactedDeviceId = macA, fwSource = "hello", firmwareVersion = "  ",
                hardwareFamily = "whoop5", observedAtMs = 1L,
            ),
        )
    }
}
